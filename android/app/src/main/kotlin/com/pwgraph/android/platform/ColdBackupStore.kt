// 职责：安卓端的「单个加密库文件」冷备导出／导入，以及本机滚动快照（最多 5 份）。
// 设计初心：局域网直连同步上线后，手机与电脑之间不再需要一个共享的 db 文件当传输介质，
//          SAF 那套「绑目录 → 推送覆盖／拉取恢复 → in_sync/local_newer/cloud_newer/diverged」
//          状态机整个退场。留下来的只有两个手动动作：把库拷出去留一份、把库拷回来。
//          冷备与同步状态必须物理隔离——只拷加密库本体，绝不带 pair_key.enc、证书私钥、
//          sync_state.json；导入后配对关系原样保留，只是把基线号清掉，强制下次做全量对照。
// 数据源与口径：库文件在应用私有 filesDir/vault.db；快照在 filesDir/vault_history。
// 上下游调用关系：被 PwGraphViewModel 调用；替换库走 VaultRepository.replaceWithPwv1Bytes。

package com.pwgraph.android.platform

import android.content.Context
import android.net.Uri
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.SqlEngine
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.core.sync.AndroidSyncState
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 冷备导入的结果：让界面能说清「换进来多大一份、下次同步会怎么走」。 */
data class ColdImportResult(
    val bytes: Int,
    val snapshotName: String,
)

/** 本机滚动快照条目（回滚列表用）。 */
data class SyncHistoryEntry(
    val fileName: String,
    val file: File,
    val sizeBytes: Long,
    val modifiedAt: String,
)

class ColdBackupStore(
    private val context: Context,
    private val sqlEngine: SqlEngine,
) {

    companion object {
        private const val MAX_HISTORY_FILES = 5
    }

    private val historyDir = File(context.filesDir, "vault_history")

    /** 正式库文件（同步落盘与冷备导入替换的都是这一个）。 */
    fun getVaultFile(): File = File(context.filesDir, "vault.db")

    // ------------------------------------------------------------------
    // 导出
    // ------------------------------------------------------------------

    /** 只导出 PWV1 加密容器本体：库外端侧状态（配对密钥、证书、游标）不在其中。 */
    fun exportEncryptedBytes(repo: VaultRepository): ByteArray = repo.backupPwv1Bytes()

    fun writeBytesToUri(uri: Uri, bytes: ByteArray) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: throw IllegalStateException("无法写入目标文件（请重新选择保存位置）")
    }

    fun readBytesFromUri(uri: Uri, maxBytes: Int = Int.MAX_VALUE): ByteArray {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(tmp)
                if (n <= 0) break
                total += n
                if (total > maxBytes.toLong()) {
                    throw IllegalArgumentException("所选文件过大（超出上限 ${maxBytes / 1024} KB）")
                }
                buf.write(tmp, 0, n)
            }
            return buf.toByteArray()
        } ?: throw IllegalStateException("无法打开所选文件")
    }

    // ------------------------------------------------------------------
    // 导入
    // ------------------------------------------------------------------

    /**
     * 冷备导入。顺序不可换：
     * ① 校验是合法 PWV1 容器（坏文件绝不覆盖现有库）；
     * ② 先把现行库存成快照（导入错了还能回滚）；
     * ③ 关库 → 写临时文件 → 原子改名；
     * ④ 保留库外配对凭据（本类完全不碰那个目录，天然成立）；
     * ⑤ 把游标置为「冷备恢复待对照」并清空基线号——下次连电脑走无基线全量对照。
     */
    fun importFromUri(uri: Uri, repo: VaultRepository, syncState: AndroidSyncState): ColdImportResult {
        val bytes = readBytesFromUri(uri)
        if (bytes.isEmpty()) throw IllegalArgumentException("所选文件是空的")
        if (!VaultCrypto.isPwv1(bytes)) throw IllegalArgumentException("这不是 pwgraph 的加密库文件（.db）")
        VaultCrypto.parsePwv1Bytes(bytes)          // 容器结构不合法会在这里抛

        val snapshotName = archiveHistorySnapshot(repo.backupPwv1Bytes(), prefix = "before-import")
        val vaultFile = getVaultFile()
        val parent = vaultFile.parentFile ?: throw IllegalStateException("库目录不存在")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("无法创建库目录")

        val tmp = File(parent, "vault_import_${VaultCrypto.randomHex(6)}.swap")
        repo.closeVault()                          // 改名前必须先放掉文件句柄
        try {
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(vaultFile)) {
                tmp.copyTo(vaultFile, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }

        // 库外状态：清基线、标冷备，保留 last_ip/last_port 与配对凭据
        val cur = syncState.loadState()
        syncState.saveState(cur.copy(lastSyncId = "", lastSyncRev = 0, coldRestorePending = true))
        return ColdImportResult(bytes = bytes.size, snapshotName = snapshotName)
    }

    // ------------------------------------------------------------------
    // 本机滚动快照
    // ------------------------------------------------------------------

    fun listHistorySnapshots(): List<SyncHistoryEntry> {
        if (!historyDir.isDirectory) return emptyList()
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        return historyDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".db") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                val dt = LocalDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(f.lastModified()),
                    java.time.ZoneId.systemDefault(),
                ).format(fmt)
                SyncHistoryEntry(f.name, f, f.length(), dt)
            }
            .orEmpty()
    }

    fun restoreHistorySnapshot(repo: VaultRepository, key: ByteArray, snapshotFile: File): ByteArray {
        val raw = snapshotFile.readBytes()
        val (_, restoredKey) = VaultRepository.inspectPwv1Bytes(raw, key = key, sqlEngine = sqlEngine)
        archiveHistorySnapshot(repo.backupPwv1Bytes(), prefix = "before-rollback")
        repo.replaceWithPwv1Bytes(raw, restoredKey)
        return restoredKey
    }

    private fun archiveHistorySnapshot(blob: ByteArray, prefix: String): String {
        if (!historyDir.exists() && !historyDir.mkdirs()) {
            throw IllegalStateException("无法创建本机历史快照目录")
        }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        var target = File(historyDir, "$prefix-$stamp.db")
        if (target.exists()) {
            target = File(historyDir, "$prefix-$stamp-${VaultCrypto.randomHex(2)}.db")
        }
        val tmp = File(historyDir, "${target.name}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(blob)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        val entries = historyDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".db") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .orEmpty()
        for (old in entries.drop(MAX_HISTORY_FILES)) {
            old.delete()
        }
        return target.name
    }
}
