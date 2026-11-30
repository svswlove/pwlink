// 职责：验证 U 盘救援密钥的生命周期——密钥文件保留在原位永不删除，换过钥匙之后靠世代号
//       （fwrap_key_epoch vs key_epoch）标出「它只对旧备份有效」，重新生成或重置才回到当代。
// 设计初心：库不记历史、不沿链解密。历史的库就用历史的密码去解，时间只是帮用户想起那是哪一把；
//          这条契约一旦写错，用户会在最需要找回的时候才发现密钥打不开，所以全部在 JVM 单测里直接查库断言。
// 数据源与口径：临时目录 + 虚拟样例数据（禁止真实账号），规则与桌面端 vault_db.py reencrypt_all 一致。
// 上下游调用关系：依赖 VaultCrypto、VaultRepository 与 JdbcSqliteEngine；被 testDebugUnitTest 收集。
// 换钥匙回调：本类不涉及同步配对，所有 changeMasterPassword / resetMasterByKeyfile 统一传 { _, _ -> true } 放行。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class KeyfileLifecycleTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private fun newRepo(name: String = "vault.db"): Pair<VaultRepository, File> {
        val dbFile = File(tmpFolder.newFolder(), name)
        return VaultRepository(dbFile, JdbcSqliteEngine()) to dbFile
    }

    private fun metaOf(repo: VaultRepository, key: String): String? = repo.inspectSession { s ->
        s.queryOne("SELECT value FROM meta WHERE key=?", listOf(key))?.getStringOrNull("value")
    }

    private fun stale(repo: VaultRepository): String =
        repo.getPreferences()["keyfile_stale"].orEmpty()

    @Test
    fun masterChangeKeepsKeyfileButMarksItStaleAndOldFileCannotOpenVault() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault("MasterTest!2026", name = "密钥生命周期库")
        val accId = repo.saveAccount(
            AccountDraft(platform = "GitHub", username = "life_user", password = "{{SECRET_5qmvcecm}}"),
        )
        val keyfile = repo.createAndSaveKeyfile()
        // 刚生成：包的就是当前这一代钥匙，不落后
        assertEquals("0", stale(repo))
        assertEquals("1", metaOf(repo, "key_epoch"))
        assertEquals("1", metaOf(repo, "fwrap_key_epoch"))
        assertTrue(metaOf(repo, "fwrap_created_at")!!.toLong() > 0L)

        // 本类不涉及同步配对，回调直接放行
        repo.changeMasterPassword("MasterTest!2026", "MasterTest!2027") { _, _ -> true }
        // 密钥文件仍在（永不删除），但世代号落后了
        assertFalse(metaOf(repo, "fwrap").isNullOrEmpty())
        assertEquals("2", metaOf(repo, "key_epoch"))
        assertEquals("1", metaOf(repo, "fwrap_key_epoch"))
        assertEquals("1", stale(repo))
        // 密钥文件的时间与世代号都在公开头里：手机保存容器不能把它们抹掉
        val header = VaultCrypto.parsePwv1Bytes(dbFile.readBytes()).headerMeta
        assertEquals("1", header["fwrap_key_epoch"])
        assertEquals(metaOf(repo, "fwrap_created_at"), header["fwrap_created_at"])

        // 落后一代的密钥也重置不了当前库：它根本解不开现在的库
        try {
            repo.resetMasterByKeyfile(keyfile, "ResetMaster!2026") { _, _ -> true }
            fail("落后一代的密钥文件不能用来重置当前库")
        } catch (_: SecurityException) {
        }
        repo.closeVault()

        // 新进程只拿旧密钥开库：解出的旧钥匙对 check 校验失败
        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        try {
            reopened.unlockWithKeyfile(keyfile)
            fail("换过钥匙后旧密钥文件必须打不开现在的库")
        } catch (_: SecurityException) {
        }
        // 历史的库就用历史的密码去解：当前库用新主密码照常能开
        reopened.unlockWithMasterPassword("MasterTest!2027")
        assertEquals("{{SECRET_5qmvcecm}}", reopened.revealPassword(accId))
        reopened.closeVault()
    }

    @Test
    fun resetByKeyfileRepacksAndReturnsToCurrentEpoch() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault("MasterTest!2026")
        val accId = repo.saveAccount(
            AccountDraft(platform = "GitLab", username = "reset_user", password = "{{SECRET_5qmvcecm}}"),
        )
        val keyfile = repo.createAndSaveKeyfile()

        repo.resetMasterByKeyfile(keyfile, "ResetMaster!2026") { _, _ -> true }
        // 用同一把密钥重包 fwrap：世代号必须写成换钥匙后的新值，不能停在旧值
        assertEquals("2", metaOf(repo, "key_epoch"))
        assertEquals("2", metaOf(repo, "fwrap_key_epoch"))
        assertEquals("0", stale(repo))
        assertFalse(metaOf(repo, "fwrap").isNullOrEmpty())
        repo.closeVault()

        val reopened = VaultRepository(dbFile, JdbcSqliteEngine())
        reopened.unlockWithKeyfile(keyfile)
        assertEquals("{{SECRET_5qmvcecm}}", reopened.revealPassword(accId))
        reopened.closeVault()

        val byPassword = VaultRepository(dbFile, JdbcSqliteEngine())
        byPassword.unlockWithMasterPassword("ResetMaster!2026")
        byPassword.closeVault()
    }

    @Test
    fun regeneratingKeyfileClearsStaleAndInvalidatesOldFile() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault("MasterTest!2026")
        val oldKeyfile = repo.createAndSaveKeyfile()
        repo.changeMasterPassword("MasterTest!2026", "MasterTest!2027") { _, _ -> true }
        assertEquals("1", stale(repo))

        val newKeyfile = repo.createAndSaveKeyfile()
        assertEquals("0", stale(repo))
        assertEquals(metaOf(repo, "key_epoch"), metaOf(repo, "fwrap_key_epoch"))
        repo.closeVault()

        val byNew = VaultRepository(dbFile, JdbcSqliteEngine())
        byNew.unlockWithKeyfile(newKeyfile)
        byNew.closeVault()

        // 旧文件不删、还在原处，但只对旧备份有效：打开现在的库必然失败
        val again = VaultRepository(dbFile, JdbcSqliteEngine())
        try {
            again.unlockWithKeyfile(oldKeyfile)
            fail("重新生成密钥文件后旧文件必须打不开当前库")
        } catch (_: SecurityException) {
        }
        again.closeVault()
    }

    @Test
    fun reencryptDeletingFwrapDropsEpochAndTimestamps() {
        val (repo, _) = newRepo()
        repo.initNewVault("MasterTest!2026")
        repo.createAndSaveKeyfile()
        repo.changeMasterPassword("MasterTest!2026", "MasterTest!2027") { _, _ -> true }

        // 换钥匙同时要求删 fwrap（停用密钥文件）：世代号与生成时间不能留残
        val oldKey = repo.currentKeyCopy()!!
        val newSalt = Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
        val newKey = VaultCrypto.deriveKey("GenTwo!2026pass", newSalt, VaultCrypto.SCRYPT_N_STRONG)
        val newCheck = VaultCrypto.encryptField(newKey, "vault-ok")!!
        repo.inspectSession { s ->
            repo.reencryptAllInternal(
                s = s,
                oldKey = oldKey,
                newKey = newKey,
                metaUpdates = linkedMapOf(
                    "salt" to newSalt,
                    "kdf_n" to VaultCrypto.SCRYPT_N_STRONG.toString(),
                    "check" to newCheck,
                ),
                deleteMetaKeys = listOf("fwrap", "qsalt", "wrap", "qver", "qenv"),
            )
        }
        assertNull(metaOf(repo, "fwrap"))
        assertNull(metaOf(repo, "fwrap_created_at"))
        assertNull(metaOf(repo, "fwrap_key_epoch"))
        assertEquals("0", stale(repo))
        repo.closeVault()
    }

    @Test
    fun disableKeyfileDropsEpochAndTimestamps() {
        val (repo, _) = newRepo()
        repo.initNewVault("MasterTest!2026")
        repo.createAndSaveKeyfile()
        repo.changeMasterPassword("MasterTest!2026", "MasterTest!2027") { _, _ -> true }

        repo.disableKeyfile()
        assertNull(metaOf(repo, "fwrap"))
        assertNull(metaOf(repo, "fwrap_created_at"))
        assertNull(metaOf(repo, "fwrap_key_epoch"))
        assertEquals("0", stale(repo))
        repo.closeVault()
    }

    @Test
    fun keyCreatedAtStampedPublicAndRefreshedOnKeyChange() {
        val (repo, dbFile) = newRepo()
        repo.initNewVault("MasterTest!2026")
        val first = metaOf(repo, "key_created_at")
        assertFalse(first.isNullOrEmpty())
        assertTrue(first!!.toLong() > 0L)
        // 时间与世代号都在公开头白名单里，手机保存容器不能把它们抹掉；链条字段已撤掉
        assertTrue("key_created_at" in VaultCrypto.PUBLIC_HEADER_META_KEYS)
        assertTrue("fwrap_created_at" in VaultCrypto.PUBLIC_HEADER_META_KEYS)
        assertTrue("fwrap_key_epoch" in VaultCrypto.PUBLIC_HEADER_META_KEYS)
        assertFalse("kf_chain" in VaultCrypto.PUBLIC_HEADER_META_KEYS)

        Thread.sleep(20L)
        repo.changeMasterPassword("MasterTest!2026", "MasterTest!2027") { _, _ -> true }
        val second = metaOf(repo, "key_created_at")!!
        assertTrue(second.toLong() > first.toLong())
        // 不输密码就能从公开头读到钥匙时间
        val header = VaultCrypto.parsePwv1Bytes(dbFile.readBytes()).headerMeta
        assertEquals(second, header["key_created_at"])

        // 密钥文件名带本地时间，多个旧备份并排也能分辨
        assertTrue(Regex("^pwgraph-key-\\d{4}-\\d{2}-\\d{2}-\\d{4}\\.key$").matches(repo.keyfileFileName()))
        repo.closeVault()
    }
}
