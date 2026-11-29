// 职责：验证安卓本地库已补齐跨端同步所需的数据契约——稳定 uid、跨端外键、墓碑表、
//      库级身份（vault_id / key_epoch / key_id）与 vault_rev 递增。
// 设计初心：这些字段一旦漏写，单机用起来毫无异常，只有在真同步那一刻才炸，而且炸得很难看
//          （账号两边各多一条、删除被对方复活）。所以全部在 JVM 单测里直接查库断言。
// 数据源与口径：临时目录 + 虚拟数据（禁止真实账号）；schema 口径以桌面 vault_db.py 为准。
// 上下游调用关系：依赖 VaultRepository 与 JdbcSqliteEngine；被 testDebugUnitTest 收集。

package com.pwgraph.android

import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SyncIdentityUnitTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val master = "pc-master-9f2a"

    private fun newRepo(deviceId: String = "aabbccddeeff0011"): VaultRepository {
        val dbFile = File(tmpFolder.newFolder(), "vault.db")
        val repo = VaultRepository(dbFile, JdbcSqliteEngine()) { deviceId }
        repo.initNewVault(master, name = "同步测试库", pwMode = "words", pwGroups = 4)
        return repo
    }

    private fun VaultRepository.metaOf(key: String): String? = inspectSession { s ->
        s.queryOne("SELECT value FROM meta WHERE key=?", listOf(key))?.getStringOrNull("value")
    }

    @Test
    fun newVaultCarriesSyncIdentity() {
        val repo = newRepo()
        val vaultId = repo.metaOf("vault_id")
        val keyEpoch = repo.metaOf("key_epoch")
        val keyId = repo.metaOf("key_id")
        assertNotNull("新库必须有 vault_id", vaultId)
        assertEquals(16, vaultId!!.length)
        assertEquals("1", keyEpoch)
        assertEquals(16, keyId!!.length)
        assertNotEquals(vaultId, keyId)
        repo.closeVault()
    }

    @Test
    fun accountAndIdentityGetStableUidAndForeignKeysBackfilled() {
        val repo = newRepo()
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123", category = "开发"))
        val iid = repo.saveIdentity(IdentityDraft(kind = "email", value = "u1@example.com"))
        repo.link(aid, iid)

        val snap = repo.inspectSession { s ->
            mapOf(
                "account_uid" to s.queryOne("SELECT uid FROM accounts WHERE id=?", listOf(aid))
                    ?.getStringOrNull("uid"),
                "identity_uid" to s.queryOne("SELECT uid FROM identities WHERE id=?", listOf(iid))
                    ?.getStringOrNull("uid"),
                "link_acc" to s.queryOne(
                    "SELECT account_uid FROM links WHERE account_id=? AND identity_id=?",
                    listOf(aid, iid))?.getStringOrNull("account_uid"),
                "link_idn" to s.queryOne(
                    "SELECT identity_uid FROM links WHERE account_id=? AND identity_id=?",
                    listOf(aid, iid))?.getStringOrNull("identity_uid"),
            )
        }
        val accUid = snap["account_uid"]
        assertNotNull(accUid)
        assertEquals(16, accUid!!.length)
        assertTrue("uid 必须是小写 hex", Regex("^[0-9a-f]{16}$").matches(accUid))
        assertEquals(accUid, snap["link_acc"])
        assertEquals(snap["identity_uid"], snap["link_idn"])
        assertNotEquals(accUid, snap["identity_uid"])
        repo.closeVault()
    }

    @Test
    fun passwordHistoryCarriesAccountUid() {
        val repo = newRepo()
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123"))
        repo.saveAccount(AccountDraft(id = aid, platform = "GitHub", username = "u1",
            password = "{{SECRET_6q2zxw7v}}"))

        val row = repo.inspectSession { s ->
            s.queryOne("SELECT account_uid, uid FROM password_history WHERE account_id=?",
                listOf(aid))
        }
        assertNotNull("改密码应留下历史", row)
        assertNotNull("历史的 account_uid 必须回填", row!!.getStringOrNull("account_uid"))
        assertNotNull("历史行本身也要有 uid", row.getStringOrNull("uid"))
        assertEquals(16, row.getString("uid").length)
        repo.closeVault()
    }

    @Test
    fun deletingAccountWritesTombstone() {
        val repo = newRepo(deviceId = "1122334455667788")
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123"))
        val uid = repo.inspectSession { s ->
            s.queryOne("SELECT uid FROM accounts WHERE id=?", listOf(aid))!!.getString("uid")
        }
        repo.deleteAccount(aid)

        val tomb = repo.inspectSession { s ->
            s.queryOne("SELECT * FROM tombstones WHERE entity_type='account' AND entity_uid=?",
                listOf(uid))
        }
        assertNotNull("删除账号必须写墓碑", tomb)
        assertEquals("1122334455667788", tomb!!.getStringOrNull("deleted_by"))
        assertTrue("墓碑要带当时那一版", tomb.getInt("deleted_rev") >= 0)
        assertTrue("确认前不该有确认时间", tomb.isNull("acked_at"))
        repo.closeVault()
    }

    @Test
    fun deletingCategoryWritesTombstone() {
        val repo = newRepo()
        repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123", category = "临时组"))
        val catUid = repo.inspectSession { s ->
            s.queryOne("SELECT uid FROM categories WHERE name=?", listOf("临时组"))!!
                .getString("uid")
        }
        repo.deleteCategory("临时组")
        val tomb = repo.inspectSession { s ->
            s.queryOne("SELECT * FROM tombstones WHERE entity_type='category' AND entity_uid=?",
                listOf(catUid))
        }
        assertNotNull("删除分组必须写墓碑", tomb)
        repo.closeVault()
    }

    @Test
    fun vaultRevIncreasesOnEveryWrite() {
        val repo = newRepo()
        val revs = mutableListOf<Int>()
        fun rev() = repo.metaOf("vault_rev")!!.toInt()

        revs.add(rev())
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123"))
        revs.add(rev())
        repo.saveAccount(AccountDraft(id = aid, platform = "GitHub", username = "u1",
            password = "{{SECRET_6q2zxw7v}}"))
        revs.add(rev())
        repo.deleteAccount(aid)
        revs.add(rev())

        for (i in 1 until revs.size) {
            assertTrue("第 $i 次写入后 vault_rev 必须递增：$revs", revs[i] > revs[i - 1])
        }
        repo.closeVault()
    }

    @Test
    fun uidIsStableAcrossReopen() {
        val dbFile = File(tmpFolder.newFolder(), "vault.db")
        val repo = VaultRepository(dbFile, JdbcSqliteEngine()) { "aabbccddeeff0011" }
        repo.initNewVault(master, name = "重开测试", pwMode = "words", pwGroups = 4)
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "SamePassword#123"))
        val before = repo.inspectSession { s ->
            s.queryOne("SELECT uid FROM accounts WHERE id=?", listOf(aid))!!.getString("uid")
        }
        repo.closeVault()

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine()) { "aabbccddeeff0011" }
        reopened.unlockWithMasterPassword(master)
        val after = reopened.inspectSession { s ->
            s.queryOne("SELECT uid FROM accounts WHERE id=?", listOf(aid))!!.getString("uid")
        }
        assertEquals("重开库不能重新发 uid，否则两端会判成两条不同的记录", before, after)
        reopened.closeVault()
    }

    @Test
    fun noFifteenRowHistoryTruncation() {
        val repo = newRepo()
        val aid = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1",
            password = "pw-00"))
        for (i in 1..20) {
            repo.saveAccount(AccountDraft(id = aid, platform = "GitHub", username = "u1",
                password = "pw-%02d".format(i)))
        }
        val count = repo.inspectSession { s ->
            s.queryOne("SELECT COUNT(*) AS c FROM password_history WHERE account_id=?",
                listOf(aid))!!.getInt("c")
        }
        assertEquals("库内不许按 15 条截断，否则两端摘要永远对不上", 20, count)
        repo.closeVault()
    }
}
