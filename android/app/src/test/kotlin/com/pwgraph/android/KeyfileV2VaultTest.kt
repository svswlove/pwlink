// 职责：验证新版（X25519）救援密钥在仓储层的三件事——明文头只投影不留备注名、
//      锁定态能用 .key 文件解锁、解锁后能自愈（重封过期密封盒 / 补回被旧端抹掉的头字段）。
// 设计初心：加密原语在 KeyfileCryptoTest 里已逐字节对齐桌面端，这里要盯的是「挂载与刷盘」这一段：
//          投影写错会把备注名泄进明文头，自愈写错则用户改完主密码后 U 盘里的文件成了废纸，
//          而且这两种错都不会当场报错，只会在最需要找回的时候才暴露。
// 数据源与口径：临时目录 + 虚拟样例数据（禁止真实账号），规则与桌面端 vault_db._heal_kf_locked 一致。
// 上下游调用关系：依赖 KeyfileCrypto、VaultCrypto、VaultRepository 与 JdbcSqliteEngine；被 testDebugUnitTest 收集。
// 换钥匙回调：本类不涉及同步配对，changeMasterPassword / resetMasterByKeyfile 统一传 { _, _ -> true } 放行。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.KeyfileCrypto
import com.pwgraph.android.core.crypto.KfEntry
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class KeyfileV2VaultTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val master = "{{SECRET_fakm2bzp}}"
    private val accountPassword = "{{SECRET_8t6rccdn}}"

    private fun newRepo(): Pair<VaultRepository, File> {
        val dbFile = File(tmpFolder.newFolder(), "vault.db")
        return VaultRepository(dbFile, JdbcSqliteEngine()) to dbFile
    }

    private fun metaOf(repo: VaultRepository, key: String): String? = repo.inspectSession { s ->
        s.queryOne("SELECT value FROM meta WHERE key=?", listOf(key))?.getStringOrNull("value")
    }

    private fun headerOf(dbFile: File): Map<String, String> =
        VaultCrypto.parsePwv1Bytes(dbFile.readBytes()).headerMeta

    /** 登记一把 v2 救援密钥：直接写加密区 meta，再借一次偏好写入触发刷盘（与桌面端 add_kf_entry 同形）。 */
    private fun installEntry(repo: VaultRepository, label: String): Pair<ByteArray, String> {
        val (priv, pub) = KeyfileCrypto.generateKeypair()
        val key = repo.currentKeyCopy()!!
        try {
            val salt = metaOf(repo, "salt").orEmpty()
            val check = metaOf(repo, "check").orEmpty()
            val box = KeyfileCrypto.sealMasterKey(key, pub, salt, check)
            val entry = KfEntry(
                pub = Base64.getEncoder().encodeToString(pub),
                wrap = Base64.getEncoder().encodeToString(box),
                createdAt = System.currentTimeMillis().toString(),
                label = label,
            )
            repo.inspectSession { s ->
                s.execute(
                    "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_entries', ?)",
                    listOf(KeyfileCrypto.serializeEntries(listOf(entry))),
                )
                s.execute(
                    "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_sealed_salt', ?)",
                    listOf(salt),
                )
                // 密封盒的 AAD 同时绑了 salt 与 check：两个标记都要写，否则解锁会当成过期重封
                s.execute(
                    "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_sealed_check', ?)",
                    listOf(check),
                )
            }
            // 任何写路径都会刷盘；这里用改名触发，不改密钥、不动内容
            repo.updatePreferences(name = "救援密钥测试库")
        } finally {
            key.fill(0)
        }
        return priv to KeyfileCrypto.formatKeyfileV2(priv)
    }

    @Test
    fun publicHeaderKeepsProjectionAndEncryptedAreaKeepsLabel() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        val (_, keyfileText) = installEntry(repo, "书房抽屉")

        val header = headerOf(dbFile)
        val projected = header["kf_entries"]
        assertFalse("明文头里不能出现备注名", projected.isNullOrEmpty())
        assertFalse(projected!!.contains("label"))
        assertFalse(projected.contains("书房抽屉"))
        // 投影必须与桌面端 sort_keys+separators 同形：键序 created_at/pub/wrap、无空格
        assertTrue(projected.startsWith("[{\"created_at\":\""))

        val stored = metaOf(repo, "kf_entries").orEmpty()
        assertTrue("加密区保留完整条目（含备注名）", stored.contains("书房抽屉"))
        assertEquals(1, repo.listKfEntries().size)
        assertEquals("书房抽屉", repo.listKfEntries()[0].label)

        // 锁定态就能用这份 .key 打开：解出主钥匙后与库里的 check 对得上
        repo.closeVault()
        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        val accId = try {
            reopened.unlockWithKeyfile(keyfileText)
            reopened.saveAccount(
                AccountDraft(platform = "GitHub", username = "v2_user", password = accountPassword),
            )
        } catch (e: Exception) {
            throw AssertionError("v2 密钥文件应当能解锁：$e", e)
        }
        assertEquals(accountPassword, reopened.revealPassword(accId))
        reopened.closeVault()
    }

    @Test
    fun unlockHealsStaleSealAndKeepsKeyfileWorking() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        val (_, keyfileText) = installEntry(repo, "办公室")
        val salt = metaOf(repo, "salt").orEmpty()
        val wrapBefore = repo.listKfEntries()[0].wrap

        // 模拟「改了主密码却没重封」：密封盒用的 salt 与当前 salt 不一致
        repo.inspectSession { s ->
            s.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_sealed_salt', ?)",
                listOf("stale-generation"),
            )
        }
        // 直接改内存 meta 不会自己刷盘，静默关库就丢了：再借一次改名强制写盘
        repo.updatePreferences(name = "救援密钥测试库-改")
        assertEquals("构造前提：盘上确实落后一代", "stale-generation", metaOf(repo, "kf_sealed_salt"))
        repo.closeVault()

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        reopened.unlockWithMasterPassword(master)
        assertEquals("自愈后密封盒标记必须对齐当前 salt", salt, metaOf(reopened, "kf_sealed_salt"))
        val wrapAfter = reopened.listKfEntries()[0].wrap
        assertNotEquals("自愈必须用当前主钥匙重封", wrapBefore, wrapAfter)
        assertEquals("备注名在重封时不能丢", "办公室", reopened.listKfEntries()[0].label)
        reopened.closeVault()

        // 重封后的盒子必须真的能用这把私钥解开
        val byKeyfile = VaultRepository(dbFile, JdbcSqliteEngine())
        byKeyfile.unlockWithKeyfile(keyfileText)
        byKeyfile.closeVault()
    }

    @Test
    fun masterPasswordChangeResealsV2Keyfile() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        val (_, keyfileText) = installEntry(repo, "家里抽屉")
        val wrapBefore = repo.listKfEntries()[0].wrap

        // 本类不涉及同步配对，回调直接放行
        repo.changeMasterPassword(master, "{{SECRET_4fn7mzqk}}") { _, _ -> true }
        // 换钥匙必须顺手重封：两个标记对齐新 salt/check，密封盒也要真的变了
        assertEquals(metaOf(repo, "salt"), metaOf(repo, "kf_sealed_salt"))
        assertEquals(metaOf(repo, "check"), metaOf(repo, "kf_sealed_check"))
        assertNotEquals("换钥匙后必须用新主钥匙重封", wrapBefore, repo.listKfEntries()[0].wrap)
        assertEquals("重封不能丢备注名", "家里抽屉", repo.listKfEntries()[0].label)
        repo.closeVault()

        // 用户改完密码、同步前忘密：U 盘里那把 v2 密钥必须还能开库
        val byKeyfile = VaultRepository(dbFile, JdbcSqliteEngine())
        byKeyfile.unlockWithKeyfile(keyfileText)
        byKeyfile.closeVault()
        val byNewMaster = VaultRepository(dbFile, JdbcSqliteEngine())
        byNewMaster.unlockWithMasterPassword("{{SECRET_4fn7mzqk}}")
        byNewMaster.closeVault()
    }

    @Test
    fun changedCheckAloneTriggersReseal() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        val (_, keyfileText) = installEntry(repo, "车载")
        val wrapBefore = repo.listKfEntries()[0].wrap
        val check = metaOf(repo, "check").orEmpty()

        // 盐没变、check 变了：AAD 已变，密封盒其实已经解不开，只比盐值会漏判
        repo.inspectSession { s ->
            s.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_sealed_check', ?)",
                listOf("stale-check"),
            )
        }
        repo.updatePreferences(name = "车载测试库")
        repo.closeVault()

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        reopened.unlockWithMasterPassword(master)
        assertEquals(check, metaOf(reopened, "kf_sealed_check"))
        assertNotEquals("check 变了也必须重封", wrapBefore, reopened.listKfEntries()[0].wrap)
        reopened.closeVault()

        val byKeyfile = VaultRepository(dbFile, JdbcSqliteEngine())
        byKeyfile.unlockWithKeyfile(keyfileText)
        byKeyfile.closeVault()
    }

    @Test
    fun droppedEntriesTriggerResealAndCleanup() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        val (_, keyfileText) = installEntry(repo, "好的那把")
        val good = repo.listKfEntries()[0]
        // 手拼原始数组：serializeEntries 会先丢掉非法条目，这里要的就是「带坏条目的原文」
        val brokenPub = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val rawWithBroken = "[{\"created_at\":\"${good.createdAt}\",\"label\":\"${good.label}\"," +
            "\"pub\":\"${good.pub}\",\"wrap\":\"${good.wrap}\"}," +
            "{\"created_at\":\"1\",\"label\":\"坏\",\"pub\":\"$brokenPub\",\"wrap\":\"AAAA\"}]"
        repo.inspectSession { s ->
            s.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_entries', ?)",
                listOf(rawWithBroken),
            )
        }
        repo.updatePreferences(name = "丢弃测试库")
        assertEquals("构造前提：原始数组确实有两条", 2, KeyfileCrypto.rawEntryCount(metaOf(repo, "kf_entries")))
        repo.closeVault()

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        reopened.unlockWithMasterPassword(master)
        assertEquals("丢弃后只剩一条有效条目", 1, reopened.listKfEntries().size)
        assertNotEquals("发现丢弃就要重封", good.wrap, reopened.listKfEntries()[0].wrap)
        reopened.closeVault()

        val byKeyfile = VaultRepository(dbFile, JdbcSqliteEngine())
        byKeyfile.unlockWithKeyfile(keyfileText)
        byKeyfile.closeVault()
    }

    @Test
    fun emptyListLeavesNoOrphanMetaAfterRekey() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        installEntry(repo, "将被清空")
        // 模拟清单被删空：只留一个空数组，两个标记还在
        repo.inspectSession { s ->
            s.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_entries', ?)",
                listOf("[]"),
            )
        }
        repo.updatePreferences(name = "清空测试库")
        repo.changeMasterPassword(master, "{{SECRET_g2k9vt5a}}") { _, _ -> true }

        assertNull(metaOf(repo, "kf_entries"))
        assertNull(metaOf(repo, "kf_sealed_salt"))
        assertNull(metaOf(repo, "kf_sealed_check"))
        assertFalse("明文头也不能留空数组", headerOf(dbFile).containsKey("kf_entries"))
        repo.closeVault()
    }

    @Test
    fun replacingContainerReportsKeyIdentityChange() {
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val ownBlob = repo.backupPwv1Bytes()
        val ownKey = repo.currentKeyCopy()!!
        assertFalse("同一把钥匙整包覆盖不该算换钥匙", repo.replaceWithPwv1Bytes(ownBlob, ownKey))

        // 另一份库：salt 与主钥匙都不同（等价于电脑删掉一把救援密钥后换盐重建）
        val otherFile = File(tmpFolder.newFolder(), "other.db")
        val other = VaultRepository(otherFile, JdbcSqliteEngine())
        other.initNewVault("{{SECRET_otherpw}}")
        val otherBlob = other.backupPwv1Bytes()
        val otherKey = other.currentKeyCopy()!!
        assertTrue("盐变了必须报换钥匙", repo.replaceWithPwv1Bytes(otherBlob, otherKey))
        assertEquals(other.currentKeyIdentity().first, repo.currentKeyIdentity().first)
        assertEquals(otherKey.toList(), repo.currentKeyCopy()!!.toList())
        other.closeVault()
        repo.closeVault()
    }

    @Test
    fun missingHeaderEntriesAreWrittenBackOnUnlock() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault(master)
        installEntry(repo, "保险柜")
        val key = repo.currentKeyCopy()!!
        val raw = dbFile.readBytes()
        val parts = VaultCrypto.parsePwv1Bytes(raw)
        val sqlite = VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
        repo.closeVault()
        // 模拟旧版客户端：它不认识 kf_entries，把整个键从明文头抹掉
        dbFile.writeBytes(VaultCrypto.buildPwv1Bytes(parts.headerMeta - "kf_entries", sqlite, key))
        key.fill(0)
        assertFalse("构造前提：盘上的头确实没有 kf_entries", headerOf(dbFile).containsKey("kf_entries"))

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        reopened.unlockWithMasterPassword(master)
        val healed = headerOf(dbFile)
        assertTrue("解锁后必须把明文头补回来", healed.containsKey("kf_entries"))
        assertFalse("补回来的仍是投影，不带备注名", healed["kf_entries"]!!.contains("保险柜"))
        assertEquals(1, reopened.listKfEntries().size)
        reopened.closeVault()
    }

    @Test
    fun resetWithV2KeyfilePointsToDesktop() {
        // 手机端不支持用新版密钥重置主密码（那是电脑端的职责）。
        // 但拿到 v2 文本时不能报成含糊的「密钥不对」——用户会一直换 U 盘试。
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val (priv, _) = KeyfileCrypto.generateKeypair()
        val text = KeyfileCrypto.formatKeyfileV2(priv)
        val err = try {
            repo.resetMasterByKeyfile(text, "{{SECRET_pt9k2hsx}}") { _, _ -> true }
            null
        } catch (e: UnsupportedOperationException) {
            e
        }
        assertTrue("v2 文件应被明确拦下", err != null)
        assertTrue("文案要指向电脑端", err!!.message!!.contains("电脑端"))
        repo.closeVault()
    }
}
