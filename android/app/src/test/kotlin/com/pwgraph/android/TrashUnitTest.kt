// 职责：验证 Android 端回收站——删除先落快照、可恢复、恢复后绑定关系仍在、重复恢复被拒绝、清空生效、重开库仍在。
// 设计初心：回收站一旦出错就是「误删救不回来」，所以每条路径都要在纯内存 JVM 环境里真实跑一遍。
// 数据源与口径：与桌面端 vault_db.py 的 trash 表与 payload 结构完全一致（两端共用同一个加密容器）。
// 上下游调用关系：依赖 VaultRepository 与 JdbcSqliteEngine。

package com.pwgraph.android

import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TrashUnitTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val master = "MasterTest!2026"
    private val pwOne = "TrashPwOne!2026"
    private val pwTwo = "TrashPwTwo!2026"

    private fun openRepo(name: String): VaultRepository {
        val dbFile = File(tmpFolder.newFolder(), name)
        val repo = VaultRepository(dbFile, JdbcSqliteEngine())
        repo.initNewVault(master, name = "测试库", pwMode = "words", pwGroups = 4)
        return repo
    }

    @Test
    fun deleteAccountSnapshotsThenRestoresWithLinks() {
        val repo = openRepo("trash-account.db")
        val accId = repo.saveAccount(
            AccountDraft(platform = "演示站甲", username = "u1", password = pwOne, category = "测试"),
        )
        val identId = repo.saveIdentity(IdentityDraft(kind = "email", value = "demo@example.com", label = "演示邮箱"))
        repo.link(accId, identId)

        repo.deleteAccount(accId)
        assertEquals(0, repo.buildGraphAndAudit().accounts.size)

        val trash = repo.listTrash()
        assertEquals(1, trash.size)
        assertEquals("account", trash[0].entity)
        assertEquals("演示站甲", trash[0].label)

        val newId = repo.restoreTrash(trash[0].id)
        assertTrue(newId > 0)

        val snap = repo.buildGraphAndAudit()
        assertEquals(1, snap.accounts.size)
        assertEquals("演示站甲", snap.accounts[0].platform)
        // 绑定的身份还在，说明 links 随着快照一起回来了
        assertEquals(1, snap.links.size)
        assertEquals(pwOne, repo.revealPassword(newId))
        assertTrue(repo.listTrash().isEmpty())
        repo.closeVault()
    }

    @Test
    fun deleteAccountKeepsPasswordHistoryInSnapshot() {
        val repo = openRepo("trash-history.db")
        val accId = repo.saveAccount(
            AccountDraft(platform = "演示站乙", username = "u2", password = pwOne),
        )
        repo.updateAccountCredential(
            CredentialUpdateRequest(
                accountId = accId,
                kind = "password",
                newPassword = pwTwo,
                saveOldToHistory = true,
            ),
        )
        assertEquals(pwTwo, repo.revealPassword(accId))

        repo.deleteAccount(accId)
        val trash = repo.listTrash()
        assertEquals(1, trash.size)
        val newId = repo.restoreTrash(trash[0].id)

        assertEquals(pwTwo, repo.revealPassword(newId))
        // 历史里那条旧密码也要一起回来
        val hist = repo.getHistory(newId)
        assertNotNull(hist)
        assertEquals(1, hist!!.size)
        repo.closeVault()
    }

    @Test
    fun deleteIdentitySnapshotsAndRestoresLinks() {
        val repo = openRepo("trash-identity.db")
        val accId = repo.saveAccount(
            AccountDraft(platform = "演示站丙", username = "u3", password = pwOne),
        )
        val identId = repo.saveIdentity(IdentityDraft(kind = "phone", value = "13800000000", label = "演示手机"))
        repo.link(accId, identId)

        repo.deleteIdentity(identId)
        val trash = repo.listTrash()
        assertEquals(1, trash.size)
        assertEquals("identity", trash[0].entity)
        assertEquals("13800000000", trash[0].label)

        val newIdentId = repo.restoreTrash(trash[0].id)
        assertTrue(newIdentId > 0)
        val snap = repo.buildGraphAndAudit()
        assertEquals(1, snap.identities.size)
        // 账号还在，绑定关系也应当恢复
        assertEquals(1, snap.links.size)
        repo.closeVault()
    }

    @Test
    fun restoreTwiceIsRejected() {
        val repo = openRepo("trash-twice.db")
        val accId = repo.saveAccount(
            AccountDraft(platform = "演示站丁", username = "u4", password = pwOne),
        )
        repo.deleteAccount(accId)
        val trashId = repo.listTrash()[0].id
        repo.restoreTrash(trashId)

        // 同一条记录已从回收站移除，再恢复必然失败
        var failed = false
        try {
            repo.restoreTrash(trashId)
        } catch (e: Exception) {
            failed = true
        }
        assertTrue("重复恢复必须被拒绝", failed)
        assertEquals(1, repo.buildGraphAndAudit().accounts.size)
        repo.closeVault()
    }

    @Test
    fun purgingOneEntryAndClearingAll() {
        val repo = openRepo("trash-purge.db")
        val a1 = repo.saveAccount(AccountDraft(platform = "演示站戊", username = "u5", password = pwOne))
        val a2 = repo.saveAccount(AccountDraft(platform = "演示站己", username = "u6", password = pwOne))
        repo.deleteAccount(a1)
        repo.deleteAccount(a2)
        assertEquals(2, repo.listTrash().size)

        val first = repo.listTrash()[0]
        repo.purgeTrash(first.id)
        assertEquals(1, repo.listTrash().size)

        repo.purgeTrash(null)
        assertTrue(repo.listTrash().isEmpty())
        assertEquals(0, repo.buildGraphAndAudit().accounts.size)
        repo.closeVault()
    }

    @Test
    fun rekeyKeepsTrashSnapshotUsable() {
        val repo = openRepo("trash-rekey.db")
        val accId = repo.saveAccount(AccountDraft(platform = "演示站辛", username = "u8", password = pwOne))
        repo.deleteAccount(accId)
        val tid = repo.listTrash()[0].id

        // 换主密码：库内所有密文都要跟着换钥匙，回收站里的快照不能变成解不开的废数据
        repo.changeMasterPassword(master, "MasterTest!2027") { _, _ -> true }

        val newId = repo.restoreTrash(tid)
        assertEquals(pwOne, repo.revealPassword(newId))
        repo.closeVault()
    }

    @Test
    fun trashSurvivesReopen() {
        val dbFile = File(tmpFolder.newFolder(), "trash-reopen.db")
        val repo = VaultRepository(dbFile, JdbcSqliteEngine())
        repo.initNewVault(master, name = "测试库", pwMode = "words", pwGroups = 4)
        val accId = repo.saveAccount(AccountDraft(platform = "演示站庚", username = "u7", password = pwOne))
        repo.deleteAccount(accId)
        repo.closeVault()

        // 重新打开：回收站条目应当还在（它跟库一起加密落盘）
        val repo2 = VaultRepository(dbFile, JdbcSqliteEngine())
        repo2.unlockWithMasterPassword(master)
        assertEquals(1, repo2.listTrash().size)
        repo2.closeVault()
    }
}
