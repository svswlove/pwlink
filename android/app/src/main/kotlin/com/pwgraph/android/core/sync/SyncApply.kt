// 职责：把电脑下发的加密容器落到本机——严格按「校验→快照→临时文件→关闭→原子替换→重开」的顺序，
//      外加上次崩溃后的自愈对齐。
// 设计初心：文件替换一旦半截，用户的密码本就废了。所以这里每一步都先做完再走下一步：
//          摘要不对就不碰正式库；快照先落盘且 fsync；临时文件写完 fsync 再改名；
//          改名之前先关掉库连接（Windows 上占用的文件改名会失败）。
// 数据源与口径：摘要口径与桌面 logical_digest 一致（SyncProtocol.logicalDigest）。
// 上下游调用关系：被 SyncClient 调用；依赖 VaultRepository 与 AndroidSyncState。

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

/** 一次落盘的结果：校验后的摘要 + 本库钥匙是否换了（salt / key_epoch 任一变）。 */
data class InstallOutcome(val digest: String, val keyChanged: Boolean)

object SyncApply {

    /** 解开下发容器、核对摘要。不动任何文件。 */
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
            val snapshot = SyncSnapshot.buildFrom(session, key)
            return SyncSnapshot.digestOf(snapshot)
        } finally {
            try {
                session.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 把容器装进正式库。返回实际落地摘要与「钥匙是否变了」。
     *
     * 调用前必须已完成：① 密文 SHA-256 校验；② 若需要 rekey，用户已输对密码并算好 newKey。
     * 本函数负责 ③~⑤，⑥⑦ 由调用方在返回后做（它们不属「替换库」这件事）。
     */
    fun install(repo: VaultRepository, dbFile: File, blob: ByteArray,
                expectedDigest: String, newKey: ByteArray,
                snapshotDir: File, keepSnapshots: Int = 5): InstallOutcome {
        // 落盘前先记钥匙身份：电脑删掉一把救援密钥时会换盐、派生全新主钥匙，
        // 手机 Keystore 里那条旧绑定必须因此失效，否则用户验过指纹却解不开新库。
        val before = repo.currentKeyIdentity()
        val digest = verifyContainer(blob, newKey, repo.sqlEngineRef())
        if (expectedDigest.isNotEmpty() && digest != expectedDigest) {
            throw SyncApplyError(
                "下发容器落地后的摘要 ${digest.take(12)}… 与电脑声明的 ${expectedDigest.take(12)}… 不一致")
        }

        // ④ 先把现行正式库存成滚动快照
        if (dbFile.isFile) {
            snapshotDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val snap = File(snapshotDir, "before-sync-$stamp-${SyncProtocol.newUid().take(4)}.db")
            dbFile.copyTo(snap, overwrite = true)
            fsync(snap)
            pruneSnapshots(snapshotDir, keepSnapshots)
        }

        // ⑤ 写临时文件并 fsync → 关连接 → 原子改名 → 重开
        val tmp = File(dbFile.parentFile, dbFile.name + ".incoming")
        writeAndFsync(tmp, blob)
        repo.closeVault()
        var ok = tmp.renameTo(dbFile)
        if (!ok) {
            dbFile.delete()
            ok = tmp.renameTo(dbFile)
        }
        if (!ok) {
            tmp.delete()
            repo.openVault(newKey)      // 失败也要把库重新打开，不能把用户关在门外
            throw SyncApplyError("替换正式库失败（文件可能被占用）")
        }
        fsyncDir(dbFile.parentFile)
        repo.openVault(newKey)
        val after = repo.currentKeyIdentity()
        val keyChanged = KeyChangeRules.keyIdentityChanged(
            before.first, before.second, after.first, after.second)
        return InstallOutcome(digest = digest, keyChanged = keyChanged)
    }

    /**
     * 崩溃自愈：上次在「库已换新」与「写 sync_state」之间被杀，库里的基线号会比库外状态新。
     * 以库里那个为准回写，别让下一次同步拿着旧基线去算，白白判成冲突。
     */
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
        // 目录项刷盘在 JVM 上没有可移植入口；文件本身已 fsync，这里尽力而为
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
