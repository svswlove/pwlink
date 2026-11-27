// 职责：实现基于 Android SAF（Storage Access Framework）的物理离线云盘同步文件（pwgraph-sync.db）新鲜度检查、手动推拉、冲突检测、本机滚动历史快照及 .db/.json/.key 导入导出。
// 设计初心：不申请网络权限，直接复用系统文件选择器授权本地文件夹/网盘同步端落盘文件；覆盖前严格在应用私有目录保留最多 5 份回滚快照。
// 数据源与口径：同步修订血缘对齐桌面端 vault_db.py（in_sync / local_newer / cloud_newer / diverged）。
// 上下游调用关系：被 PwGraphViewModel 与设置/门禁界面调用，下游依赖 VaultRepository 与 VaultCrypto。

package com.pwgraph.android.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.model.SyncRelation
import com.pwgraph.android.core.model.SyncStatusInfo
import com.pwgraph.android.core.storage.SqlEngine
import com.pwgraph.android.core.storage.VaultRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Serializable
private data class SyncConfigRecord(
    val treeUri: String = "",
    val fileUri: String = "",
    val label: String = "",
)

data class SyncHistoryEntry(
    val fileName: String,
    val file: File,
    val sizeBytes: Long,
    val modifiedAt: String,
)

class SafSyncManager(
    private val context: Context,
    private val sqlEngine: SqlEngine,
) {
    private val configFile = File(context.noBackupFilesDir, "sync_config.json")
    private val historyDir = File(context.noBackupFilesDir, ".sync_history")
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val SYNC_FILENAME = "pwgraph-sync.db"
        const val MAX_HISTORY_FILES = 5
    }

    fun getVaultFile(): File = File(context.filesDir, "vault.db")

    fun bindSyncFileUri(uri: Uri): SyncConfigRecordSummary {
        takePersistablePermission(uri, read = true, write = true)
        val label = resolveDisplayName(uri) ?: SYNC_FILENAME
        saveConfig(SyncConfigRecord(fileUri = uri.toString(), label = label))
        return SyncConfigRecordSummary(label = label, uri = uri.toString())
    }

    fun bindSyncDirectoryUri(treeUri: Uri): SyncConfigRecordSummary {
        takePersistablePermission(treeUri, read = true, write = true)
        val dir = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalArgumentException("无法访问所选同步目录")
        val target = dir.findFile(SYNC_FILENAME)
            ?: dir.createFile("application/octet-stream", SYNC_FILENAME)
            ?: throw IllegalStateException("无法在同步目录创建 $SYNC_FILENAME")
        val label = "${dir.name ?: "同步目录"}/$SYNC_FILENAME"
        saveConfig(SyncConfigRecord(treeUri = treeUri.toString(), fileUri = target.uri.toString(), label = label))
        return SyncConfigRecordSummary(label = label, uri = target.uri.toString())
    }

    fun clearSyncTarget() {
        if (configFile.exists()) configFile.delete()
    }

    fun checkSyncStatus(repo: VaultRepository, key: ByteArray): SyncStatusInfo {
        val local = repo.inspectLocalSummary()
        val cfg = loadConfig()
        val histCount = listHistorySnapshots().size
        if (cfg.fileUri.isEmpty()) {
            return SyncStatusInfo(
                targetLabel = "",
                targetUri = "",
                relation = SyncRelation.UNCONFIGURED,
                needsBackup = false,
                local = local,
                cloud = null,
                historyCount = histCount,
            )
        }
        val uri = Uri.parse(cfg.fileUri)
        val raw = try {
            readBytesFromUri(uri)
        } catch (e: Exception) {
            return SyncStatusInfo(
                targetLabel = cfg.label,
                targetUri = cfg.fileUri,
                relation = SyncRelation.CLOUD_MISSING,
                needsBackup = true,
                local = local,
                cloud = null,
                historyCount = histCount,
                errorMessage = e.message ?: "无法读取同步文件",
            )
        }
        if (raw.isEmpty()) {
            return SyncStatusInfo(
                targetLabel = cfg.label,
                targetUri = cfg.fileUri,
                relation = SyncRelation.CLOUD_MISSING,
                needsBackup = true,
                local = local,
                cloud = null,
                historyCount = histCount,
            )
        }
        return try {
            val (cloudSum, matched) = VaultRepository.inspectPwv1Bytes(raw, key = key, sqlEngine = sqlEngine)
            matched.fill(0)
            val rel = VaultRepository.compareFreshness(local, cloudSum)
            val needsBackup = rel in setOf(SyncRelation.LOCAL_NEWER, SyncRelation.CLOUD_MISSING, SyncRelation.DIVERGED)
            SyncStatusInfo(
                targetLabel = cfg.label,
                targetUri = cfg.fileUri,
                relation = rel,
                needsBackup = needsBackup,
                local = local,
                cloud = cloudSum,
                cloudFileSize = raw.size.toLong(),
                historyCount = histCount,
            )
        } catch (_: SecurityException) {
            SyncStatusInfo(
                targetLabel = cfg.label,
                targetUri = cfg.fileUri,
                relation = SyncRelation.CLOUD_DIFFERENT_KEY,
                needsBackup = true,
                local = local,
                cloud = null,
                cloudFileSize = raw.size.toLong(),
                historyCount = histCount,
            )
        } catch (e: Exception) {
            SyncStatusInfo(
                targetLabel = cfg.label,
                targetUri = cfg.fileUri,
                relation = SyncRelation.CLOUD_CORRUPTED,
                needsBackup = true,
                local = local,
                cloud = null,
                cloudFileSize = raw.size.toLong(),
                historyCount = histCount,
                errorMessage = e.message ?: "远端同步文件损坏",
            )
        }
    }

    fun pushToSyncTarget(repo: VaultRepository, key: ByteArray, force: Boolean = false): SyncStatusInfo {
        repo.ensureRevision()
        val st = checkSyncStatus(repo, key)
        if (st.relation == SyncRelation.UNCONFIGURED) {
            throw IllegalStateException("请先选择同步目标文件或目录")
        }
        if (st.relation == SyncRelation.IN_SYNC && !force) {
            return st
        }
        if (st.relation in setOf(
                SyncRelation.CLOUD_NEWER,
                SyncRelation.DIVERGED,
                SyncRelation.CLOUD_DIFFERENT_KEY,
                SyncRelation.CLOUD_CORRUPTED,
            ) && !force
        ) {
            throw SyncConflictException(st.relation, st)
        }

        val uri = Uri.parse(st.targetUri)
        val existing = try {
            readBytesFromUri(uri)
        } catch (_: Exception) {
            ByteArray(0)
        }
        if (existing.isNotEmpty()) {
            archiveHistorySnapshot(existing, prefix = "pwgraph")
        }
        val blob = repo.backupPwv1Bytes()
        writeBytesToUri(uri, blob)
        return checkSyncStatus(repo, key)
    }

    fun pullFromSyncTarget(
        repo: VaultRepository,
        key: ByteArray,
        cloudPassword: String? = null,
        force: Boolean = false,
    ): Pair<SyncStatusInfo, ByteArray> {
        val cfg = loadConfig()
        if (cfg.fileUri.isEmpty()) {
            throw IllegalStateException("请先选择同步目标文件或目录")
        }
        val uri = Uri.parse(cfg.fileUri)
        val raw = readBytesFromUri(uri)
        if (raw.isEmpty()) {
            throw IllegalStateException("远端同步文件为空")
        }
        val (cloudSum, restoredKey) = VaultRepository.inspectPwv1Bytes(
            raw = raw,
            key = key,
            password = cloudPassword?.takeIf { it.isNotEmpty() },
            sqlEngine = sqlEngine,
        )
        val local = repo.inspectLocalSummary()
        val rel = VaultRepository.compareFreshness(local, cloudSum)
        if (rel == SyncRelation.IN_SYNC && !force) {
            val st = checkSyncStatus(repo, key)
            return st to restoredKey
        }
        if (rel in setOf(SyncRelation.LOCAL_NEWER, SyncRelation.DIVERGED) && !force) {
            restoredKey.fill(0)
            val st = checkSyncStatus(repo, key)
            throw SyncConflictException(rel, st)
        }
        archiveHistorySnapshot(repo.backupPwv1Bytes(), prefix = "before-restore")
        repo.replaceWithPwv1Bytes(raw, restoredKey)
        return checkSyncStatus(repo, restoredKey) to restoredKey
    }

    fun importEncryptedDbFromUri(uri: Uri) {
        val bytes = readBytesFromUri(uri)
        if (bytes.isEmpty()) throw IllegalArgumentException("所选文件为空")
        if (!VaultCrypto.isPwv1(bytes) && !VaultCrypto.isLegacySqlite(bytes)) {
            throw IllegalArgumentException("不是有效的 pwgraph 密码库文件")
        }
        if (VaultCrypto.isPwv1(bytes)) {
            VaultCrypto.parsePwv1Bytes(bytes)
        }
        val vaultFile = getVaultFile()
        if (vaultFile.exists() && vaultFile.length() > 0L) {
            archiveHistorySnapshot(vaultFile.readBytes(), prefix = "before-import")
        }
        val parent = vaultFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "vault_import_${VaultCrypto.randomHex(6)}.swap")
        try {
            tmp.writeBytes(bytes)
            if (vaultFile.exists()) vaultFile.delete()
            if (!tmp.renameTo(vaultFile)) {
                tmp.copyTo(vaultFile, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun restoreHistorySnapshot(repo: VaultRepository, key: ByteArray, snapshotFile: File): ByteArray {
        val raw = snapshotFile.readBytes()
        val (_, restoredKey) = VaultRepository.inspectPwv1Bytes(raw, key = key, sqlEngine = sqlEngine)
        archiveHistorySnapshot(repo.backupPwv1Bytes(), prefix = "before-rollback")
        repo.replaceWithPwv1Bytes(raw, restoredKey)
        return restoredKey
    }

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

    fun readBytesFromUri(uri: Uri): ByteArray {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            while (true) {
                val n = input.read(tmp)
                if (n <= 0) break
                buf.write(tmp, 0, n)
            }
            return buf.toByteArray()
        } ?: throw IllegalStateException("无法打开所选文件")
    }

    fun writeBytesToUri(uri: Uri, bytes: ByteArray) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: throw IllegalStateException("无法写入目标文件（请检查 SAF 写入授权）")
    }

    fun readTextFromUri(uri: Uri): String = String(readBytesFromUri(uri), Charsets.UTF_8)

    fun writeTextToUri(uri: Uri, text: String) = writeBytesToUri(uri, text.toByteArray(Charsets.UTF_8))

    private fun archiveHistorySnapshot(blob: ByteArray, prefix: String) {
        if (!historyDir.exists() && !historyDir.mkdirs()) {
            throw IllegalStateException("无法创建本机历史快照目录")
        }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        var target = File(historyDir, "$prefix-$stamp.db")
        if (target.exists()) {
            target = File(historyDir, "$prefix-$stamp-${VaultCrypto.randomHex(2)}.db")
        }
        target.writeBytes(blob)
        val entries = historyDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".db") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .orEmpty()
        for (old in entries.drop(MAX_HISTORY_FILES)) {
            old.delete()
        }
    }

    private fun takePersistablePermission(uri: Uri, read: Boolean, write: Boolean) {
        var flags = 0
        if (read) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (write) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
        }
    }

    private fun resolveDisplayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun loadConfig(): SyncConfigRecord {
        if (!configFile.isFile) return SyncConfigRecord()
        return try {
            json.decodeFromString<SyncConfigRecord>(configFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            SyncConfigRecord()
        }
    }

    private fun saveConfig(record: SyncConfigRecord) {
        val parent = configFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        configFile.writeText(json.encodeToString(record), Charsets.UTF_8)
    }
}

data class SyncConfigRecordSummary(
    val label: String,
    val uri: String,
)

class SyncConflictException(
    val relation: SyncRelation,
    val status: SyncStatusInfo,
) : IllegalStateException("同步版本存在冲突: $relation")
