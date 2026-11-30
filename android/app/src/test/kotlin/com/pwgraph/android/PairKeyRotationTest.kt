// 职责：验证「本机换了主钥匙」时库外配对密钥被正确重封——改密、用救援密钥重置、未配对、
//      旧封装已解不开四种情形。
// 设计初心：pair_key.enc 是用主密钥封装的，但它不在库里、也不随库同步。电脑端删救援密钥会换
//          盐换主钥匙，手机端本地改密同样会；漏掉重封就表现为「下次同步报本机配对密钥解不开，
//          只能重扫」。Keystore 与界面跑不进 JVM 单测，所以把联动口放在仓储/状态层，在这里直接钉死。
// 数据源与口径：AndroidSyncState.onMasterPasswordChanged 的封装口径与桌面 sync_state.py 一致；
//             回调顺序要求「新库落盘成功之后、旧钥匙释放之前」。
// 上下游调用关系：被测的是 VaultRepository.changeMasterPassword / resetMasterByKeyfile 的回调参数、
//                AndroidSyncState.rewrapPairKeyAfterRekey；被 testDebugUnitTest 收集。

package com.pwgraph.android

import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.core.sync.AndroidSyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PairKeyRotationTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val master = "{{SECRET_mp7xsw4k}}"
    private val newMaster = "{{SECRET_n3v9qtdb}}"

    private fun newRepo(): Pair<VaultRepository, File> {
        val dbFile = File(tmpFolder.newFolder(), "vault.db")
        return VaultRepository(dbFile, JdbcSqliteEngine()) to dbFile
    }

    private fun newState(): AndroidSyncState =
        AndroidSyncState(File(tmpFolder.newFolder(), "sync"))

    private fun fakePairKey(): ByteArray = ByteArray(32) { (it * 7 + 3).toByte() }

    @Test
    fun localPasswordChangeRewrapsPairKeyWithNewKey() {
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val state = newState()
        val pairKey = fakePairKey()
        val oldKey = repo.currentKeyCopy()!!
        state.wrapPairKey(oldKey, pairKey)

        var callbackOk = false
        val changed = repo.changeMasterPassword(master, newMaster) { o, n ->
            state.rewrapPairKeyAfterRekey(o, n).also { callbackOk = it }
        }
        assertTrue(callbackOk)
        assertTrue("改密本身要成功", changed >= 0)

        // 用新主钥匙必须能解出原配对密钥；旧钥匙已经解不开（这正是漏封时的症状）
        val newKey = repo.currentKeyCopy()!!
        assertEquals(pairKey.toList(), state.unwrapPairKey(newKey)!!.toList())
        assertTrue(state.hasPairKey())
        repo.closeVault()
    }

    @Test
    fun resetByKeyfileAlsoRewrapsPairKey() {
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val keyfile = repo.createAndSaveKeyfile()
        val state = newState()
        val pairKey = fakePairKey()
        state.wrapPairKey(repo.currentKeyCopy()!!, pairKey)

        var callbackOk = false
        repo.resetMasterByKeyfile(keyfile, newMaster) { o, n ->
            state.rewrapPairKeyAfterRekey(o, n).also { callbackOk = it }
        }
        assertTrue(callbackOk)

        val newKey = repo.currentKeyCopy()!!
        assertEquals(pairKey.toList(), state.unwrapPairKey(newKey)!!.toList())
        assertTrue(state.hasPairKey())
        repo.closeVault()
    }

    @Test
    fun unpairedVaultChangeLeavesNoEmptyFile() {
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val state = newState()
        var callbackOk = false

        // 未配对：回调必须返回成功，但不能凭空造一个打不开的 pair_key.enc
        repo.changeMasterPassword(master, newMaster) { o, n ->
            state.rewrapPairKeyAfterRekey(o, n).also { callbackOk = it }
        }
        assertTrue(callbackOk)
        assertFalse(state.hasPairKey())
        assertFalse(File(state.pairKeyFile.path).exists())
        repo.closeVault()
    }

    @Test
    fun unreadableOldWrapReturnsFalseAndClearsPairKey() {
        val (repo, _) = newRepo()
        repo.initNewVault(master)
        val state = newState()
        // 用一把与本库无关的钥匙封装：改密时自然解不开（模拟中途换过库/旧封装损坏）
        state.wrapPairKey(ByteArray(32) { 9 }, fakePairKey())
        assertTrue(state.hasPairKey())

        var callbackOk = true
        // 改密本身不能因配对密钥坏掉而失败
        repo.changeMasterPassword(master, newMaster) { o, n ->
            state.rewrapPairKeyAfterRekey(o, n).also { callbackOk = it }
        }
        assertFalse("旧封装解不开必须返回 false", callbackOk)
        assertFalse("坏封装要当场清掉，不留含糊错误", state.hasPairKey())
        assertFalse(File(state.pairKeyFile.path).exists())
        repo.closeVault()
    }
}
