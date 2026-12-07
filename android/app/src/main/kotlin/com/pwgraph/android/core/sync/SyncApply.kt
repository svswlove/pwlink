// 职责：把电脑下发的加密容器落到本机——严格按「校验→快照→临时文件→关闭→原子替换→重开」的顺序，
//      外加上次崩溃后的自愈对齐。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.KeyChangeRules
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.SqlEngine
import com.pwgraph.android.core.storage.VaultRepository
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SyncApplyError(message: String) : IOException(message)

data class InstallOutcome(val digest: String, val keyChanged: Boolean)

object SyncApply {

    fun verifyContainer(blob: ByteArray, key: ByteArray, engine: SqlEngine): String {
        val parts = try {
            VaultCrypto.parsePwv1Bytes(blob)
        } catch (e: Exception) {
            throw SyncApplyError("下发的容器格式不对：${e.message}")
        }
        val sqliteBytes = try {
            VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
        } catch (e: Exception) {
            throw SyncApplyError("这个密码打不开下发的容器")
        }
        val session = engine.openFromBytes(sqliteBytes)
        try {
            val (_, view) = SyncSnapshot.buildWithView(session, key)
            return SyncProtocol.logicalDigest(view)
        } finally {
            try {
                session.close()
            } catch (_: Exception) {
            }
        }
    }

    fun install(repo: VaultRepository, dbFile: File, blob: ByteArray,
                expectedDigest: String, newKey: ByteArray,
                snapshotDir: File, keepSnapshots: Int = 5): InstallOutcome {
        val before = repo.currentKeyIdentity()
        val digest = verifyContainer(blob, newKey, repo.sqlEngineRef())
        if (expectedDigest.isNotEmpty() && digest != expectedDigest) {
            throw SyncApplyError(
                "下发容器落地后的摘要 ${digest.take(12)}… 与电脑声明的 ${expectedDigest.take(12)}… 不一致")
        }

        var snapFile: File? = null
        if (dbFile.isFile) {
            snapshotDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val snap = File(snapshotDir, "before-sync-$stamp-${SyncProtocol.newUid().take(4)}.db")
            dbFile.copyTo(snap, overwrite = true)
            fsync(snap)
            snapFile = snap
            pruneSnapshots(snapshotDir, keepSnapshots)
        }

        val tmp = File(dbFile.parentFile, dbFile.name + ".incoming")
        try {
            writeAndFsync(tmp, blob)
            repo.closeVault()
            var ok = tmp.renameTo(dbFile)
            if (!ok) {
                val bak = File(dbFile.parentFile, dbFile.name + ".swapbak")
                if (dbFile.isFile) dbFile.renameTo(bak)
                ok = tmp.renameTo(dbFile)
                if (ok) {
                    bak.delete()
                } else {
                    if (bak.isFile) bak.renameTo(dbFile)
                    else if (snapFile?.isFile == true) snapFile.copyTo(dbFile, overwrite = true)
                    runCatching { repo.openVault(newKey) }
                    throw SyncApplyError("替换正式库失败（文件可能被占用）")
                }
            }
            // 清掉可能残留的 SQLite WAL/SHM 旁路文件，避免新库读到旧事务日志
            File(dbFile.parentFile, dbFile.name + "-wal").delete()
            File(dbFile.parentFile, dbFile.name + "-shm").delete()
            fsyncDir(dbFile.parentFile)
            repo.openVault(newKey)
            val after = repo.currentKeyIdentity()
            val keyChanged = KeyChangeRules.keyIdentityChanged(
                before.first, before.second, after.first, after.second)
            return InstallOutcome(digest = digest, keyChanged = keyChanged)
        } finally {
            tmp.delete()
        }
    }

    fun selfHeal(repo: VaultRepository, state: AndroidSyncState): Boolean {
        val current = state.loadState()
        if (current.coldRestorePending) return false
        if (!repo.isUnlocked()) return false
        val dbSyncId = try {
            repo.inspectSession { s ->
                s.queryOne("SELECT value FROM meta WHERE key='last_sync_id'")
                    ?.getStringOrNull("value") ?: ""
            }
        } catch (_: Exception) {
            ""
        }
        if (dbSyncId.isNotEmpty() && dbSyncId != current.lastSyncId) {
            state.saveState(current.copy(lastSyncId = dbSyncId))
            return true
        }
        return false
    }

    private fun writeAndFsync(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    private fun fsync(file: File) {
        try {
            FileOutputStream(file, true).use { it.fd.sync() }
        } catch (_: Exception) {
        }
    }

    private fun fsyncDir(dir: File?) {
        if (dir == null) return
        try {
            dir.listFiles()
        } catch (_: Exception) {
        }
    }

    private fun pruneSnapshots(dir: File, keep: Int) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("before-sync-") }
            ?.sortedByDescending { it.name } ?: return
        files.drop(keep).forEach { it.delete() }
    }
}
