// 职责：提供与桌面端 vault_db.py 完全同口径的「凭据历史信封」编解码与 2FA 备用验证码粘贴解析器。
// 设计初心：把跨端共享的两个纯逻辑契约（password_history 信封前缀、custom_fields 保留名）收敛到一处，
//           避免 VaultRepository 与 UI 各自实现一套解析而在连字符粘连、自动等分等边界上分叉。
// 数据源与口径：常量、正则与切分顺序 1:1 复刻 vault_db.py（HISTORY_ENVELOPE_PREFIX / RECOVERY_CODES_FIELD_LABEL /
//           encode_history_entry / decode_history_entry / normalize_recovery_codes_list / parse_recovery_codes）。
// 上下游调用关系：被 VaultRepository（保存、读取、导入导出）与 VaultScreen（粘贴预览）共同调用；零 android.* 依赖。

package com.pwgraph.android.core.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** password_history 中邮箱/手机历史条目的明信封前缀；带此前缀才解包，否则按纯密码对待。 */
const val HISTORY_ENVELOPE_PREFIX = "\u001fpwg_hist_v1:"

/** custom_fields_enc 内用于存放备用验证码 JSON 数组的保留标签，普通自定义字段绝不能占用。 */
const val RECOVERY_CODES_FIELD_LABEL = "__pwg_recovery_codes__"

/** password_history 解密后的语义条目：kind 为 password / email / phone。 */
data class DecodedHistoryEntry(
    val kind: String,
    val value: String,
    val label: String = "",
)

/** 备用验证码解析结果：codes 为清洗去重后的列表，autoChunk 为自动等分推断出的位宽（0 表示未触发）。 */
data class RecoveryCodesParseResult(
    val codes: List<String>,
    val autoChunk: Int,
)

// 属性一律不给默认值：配合 encodeDefaults 才能稳定输出 {"kind":..,"value":..,"label":..} 三键齐全，
// 与 Python json.dumps(..., separators=(",", ":")) 逐字节一致。
@Serializable
private data class HistoryEnvelopePayload(
    val kind: String,
    val value: String,
    val label: String,
)

object RecoveryCodes {
    private val compactJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val LINE_PREFIX_RE = Regex("^(?:\\d{1,2}[.)、:：\\]]|[-•*·●▪])\\s*")
    private val ALNUM_RE = Regex("^[A-Za-z0-9]+$")
    private val TWO_GROUP_LINE_RE = Regex("^([A-Za-z0-9]{3,6})\\s+([A-Za-z0-9]{3,6})$")
    private val HYPHEN_PAIR_PATTERNS = listOf(
        Regex("[A-Za-z0-9]{4}-[A-Za-z0-9]{4}"),
        Regex("[A-Za-z0-9]{5}-[A-Za-z0-9]{5}"),
    )
    private val TOKEN_SPLIT_RE = Regex("[,;|，；\\s]+")
    private val EDGE_PUNCT_RE = Regex("^[^A-Za-z0-9]+|[^A-Za-z0-9]+$")
    private val NON_ALNUM_RE = Regex("[^A-Za-z0-9]")

    /** 将历史条目编码为可写入 password_enc 的明文载荷；密码保持原样，邮箱/手机加信封前缀。 */
    fun encodeHistoryEntry(kind: String, value: String, label: String = ""): String {
        val k = kind.trim().lowercase().let {
            if (it in VALID_KINDS) it else "password"
        }
        if (k == "password") return value
        val payload = HistoryEnvelopePayload(k, value.trim(), label.trim())
        return HISTORY_ENVELOPE_PREFIX + compactJson.encodeToString(payload)
    }

    /** 解析 password_history 解密后的明文：兼容无前缀的旧密码与信封封装的邮箱/手机历史。 */
    fun decodeHistoryEntry(plain: String): DecodedHistoryEntry {
        if (plain.startsWith(HISTORY_ENVELOPE_PREFIX)) {
            try {
                val obj = compactJson.decodeFromString<HistoryEnvelopePayload>(
                    plain.substring(HISTORY_ENVELOPE_PREFIX.length),
                )
                val k = obj.kind.trim().lowercase()
                if (k in VALID_KINDS) {
                    return DecodedHistoryEntry(kind = k, value = obj.value, label = obj.label)
                }
            } catch (_: Exception) {
                // 落到下方回退分支：损坏信封按纯密码对待
            }
        }
        return DecodedHistoryEntry(kind = "password", value = plain, label = "")
    }

    /** 清洗并去重保序备用验证码列表（单条 ≤64 字符，最多 200 条）。 */
    fun normalizeList(rawCodes: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (item in rawCodes) {
            val s = item.trim().take(64)
            if (s.isEmpty() || out.contains(s)) continue
            out.add(s)
            if (out.size >= 200) break
        }
        return out.toList()
    }

    /** 从粘贴文本解析备用验证码列表：支持编号行、空格对、连字符粘连与无分隔符按位切分。 */
    fun parse(rawText: String, chunkLen: Int = 0): RecoveryCodesParseResult {
        val text = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (text.isEmpty()) return RecoveryCodesParseResult(emptyList(), 0)

        if (chunkLen > 0) {
            val w = chunkLen.coerceIn(4, 32)
            val stripped = NON_ALNUM_RE.replace(text, "")
            val parts = ArrayList<String>()
            var i = 0
            while (i < stripped.length) {
                val end = minOf(i + w, stripped.length)
                if (end > i) parts.add(stripped.substring(i, end))
                i += w
            }
            return RecoveryCodesParseResult(normalizeList(parts), w)
        }

        val tokens = ArrayList<String>()
        for (rawLine in text.split("\n")) {
            val line = LINE_PREFIX_RE.replace(rawLine.trim(), "").trim()
            if (line.isEmpty()) continue
            // 去掉常见中文、标点、空白后仍不足 4 个字母数字，则视作纯说明文字跳过
            val alnumOnly = NON_ALNUM_RE.replace(line, "")
            if (alnumOnly.length < 4) continue
            // Google 常见的「1234 5678」整行保留为单条（归一化中间单空格）
            val mTwo = TWO_GROUP_LINE_RE.matchEntire(line)
            if (mTwo != null) {
                val g = mTwo.groupValues
                tokens.add("${g[1]} ${g[2]}")
                continue
            }
            for (seg in TOKEN_SPLIT_RE.split(line)) {
                var tok = EDGE_PUNCT_RE.replace(seg.trim(), "")
                tok = LINE_PREFIX_RE.replace(tok, "")
                if (tok.isEmpty()) continue
                val alnumTok = NON_ALNUM_RE.replace(tok, "")
                if (alnumTok.length < 4) continue
                tokens.add(tok)
            }
        }

        var autoChunk = 0
        if (tokens.size == 1 && tokens[0].length >= 16) {
            val single = tokens[0]
            // 只处理「成对连字符组被粘连」的情形（如 abcd-1234 紧跟 efgh-5678 中间没有分隔符），
            // 单条多段连字符恢复码整体保留为一条，绝不拆散。
            for (pairRe in HYPHEN_PAIR_PATTERNS) {
                val hyphParts = pairRe.findAll(single).map { it.value }.toList()
                if (hyphParts.size >= 2 && hyphParts.joinToString("") == single) {
                    tokens.clear()
                    tokens.addAll(hyphParts)
                    break
                }
            }
            if (tokens.size == 1 && ALNUM_RE.matchEntire(single) != null) {
                val totalLen = single.length
                for (k in AUTO_CHUNK_CANDIDATES) {
                    if (totalLen % k == 0 && totalLen / k in 2..32) {
                        tokens.clear()
                        var i = 0
                        while (i < totalLen) {
                            val end = minOf(i + k, totalLen)
                            tokens.add(single.substring(i, end))
                            i += k
                        }
                        autoChunk = k
                        break
                    }
                }
            }
        }

        return RecoveryCodesParseResult(normalizeList(tokens), autoChunk)
    }

    private val VALID_KINDS = setOf("password", "email", "phone")
    private val AUTO_CHUNK_CANDIDATES = listOf(8, 10, 6, 12, 9, 7)
}
