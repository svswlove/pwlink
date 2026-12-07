// 职责：实现 Android 安全剪贴板控制器，标记敏感内容（EXTRA_IS_SENSITIVE）并在到期或锁库时按 SHA-256 摘要精准清空（支持 ttlSeconds <= 0 仅锁库清空）。
// 设计初心：避免密码与 2FA 验证码在 Android 13+ 剪贴板悬浮预览泄露，同时确保清理时不误删用户后续复制的其他文本。
// 数据源与口径：仅在内存持有最近一次敏感文本的 SHA-256 摘要与倒计时到期时间戳。
// 上下游调用关系：被 PwGraphViewModel 与 MainActivity 调用。

package com.pwgraph.android.platform

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import com.pwgraph.android.core.crypto.VaultCrypto

class SecureClipboardController(context: Context) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val lock = Any()
    private var expectedSha256: String = ""
    private var clearAtMs: Long = 0L
    private var pendingClear: Boolean = false

    fun copySensitive(label: String, text: String, ttlSeconds: Int = 60): Int {
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            clip.description.extras = extras
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            clip.description.extras = extras
        }
        // ttlSeconds <= 0 表示只保留系统防历史/防预览标记和锁库清空，不启动定时倒计时（用于密码生成器）
        val effTtl = if (ttlSeconds <= 0) 0 else ttlSeconds.coerceIn(5, 300)
        synchronized(lock) {
            clipboard.setPrimaryClip(clip)
            expectedSha256 = if (text.isNotEmpty()) VaultCrypto.sha256Hex(text) else ""
            clearAtMs = if (text.isNotEmpty() && effTtl > 0) System.currentTimeMillis() + effTtl * 1000L else 0L
            pendingClear = false
        }
        return effTtl
    }

    fun remainingSeconds(): Int = synchronized(lock) {
        if (expectedSha256.isEmpty() || clearAtMs <= 0L) return 0
        val leftMs = clearAtMs - System.currentTimeMillis()
        if (leftMs <= 0L) 0 else ((leftMs + 999L) / 1000L).toInt()
    }

    fun retryPendingClearIfNeeded(): Boolean {
        val shouldRetry = synchronized(lock) { pendingClear && expectedSha256.isNotEmpty() }
        return if (shouldRetry) clearIfMatched() else false
    }

    fun clearIfMatched(): Boolean = synchronized(lock) {
        val targetHash = expectedSha256
        if (targetHash.isEmpty()) return@synchronized false
        return@synchronized try {
            val hasClip = try {
                clipboard.hasPrimaryClip()
            } catch (_: Exception) {
                true
            }
            if (!hasClip) {
                expectedSha256 = ""
                clearAtMs = 0L
                pendingClear = false
                return@synchronized false
            }
            val clip = clipboard.primaryClip
            if (clip == null) {
                // Android 10+ 在无窗口焦点时 primaryClip 返回 null；保留哈希待回到前台立即补清
                pendingClear = true
                clearAtMs = 0L
                return@synchronized false
            }
            expectedSha256 = ""
            clearAtMs = 0L
            pendingClear = false
            val curText = if (clip.itemCount > 0) {
                clip.getItemAt(0).text?.toString().orEmpty()
            } else {
                ""
            }
            if (curText.isNotEmpty() && VaultCrypto.sha256Hex(curText) == targetHash) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    clipboard.clearPrimaryClip()
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                }
                true
            } else {
                false
            }
        } catch (_: Exception) {
            pendingClear = true
            clearAtMs = 0L
            false
        }
    }
}
