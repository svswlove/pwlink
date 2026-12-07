// 职责：pwgraph 安卓端的同步协议原语——与桌面 sync_protocol.py 逐字节一致的哈希、HKDF、
//      封装、解锁证明、以及「逻辑视图规范化 JSON + 摘要」。
// 数据源与口径：算法口径以桌面 sync_protocol.py / sync_merge.py 为准，不另立标准；
//              加密原语用系统 JCE（AES/GCM/NoPadding、HmacSHA256），不引入 BouncyCastle。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.VaultCrypto
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object SyncProtocol {

    const val PROTOCOL_VERSION = 1

    private val INFO_PAIR = "pwgraph-pair-v1".toByteArray(Charsets.UTF_8)
    private val INFO_SAS = "pwgraph-sas-v1".toByteArray(Charsets.UTF_8)
    private val INFO_EPOCH = "pwgraph-sync-auth-v1".toByteArray(Charsets.UTF_8)
    private val INFO_PAIRKEY_WRAP = "pwgraph-pairkey-wrap-v1".toByteArray(Charsets.UTF_8)
    private val INFO_BASE_WRAP = "pwgraph-base-wrap-v1".toByteArray(Charsets.UTF_8)

    private val SALT_SAS = "pwgraph-sas".toByteArray(Charsets.UTF_8)
    private val SALT_PAIRKEY = "pwgraph-pairkey".toByteArray(Charsets.UTF_8)
    private val SALT_BASE = "pwgraph-base".toByteArray(Charsets.UTF_8)
    private val SALT_EPOCH = "pwgraph-sync-epoch".toByteArray(Charsets.UTF_8)

    private val LABEL_UNLOCK = "unlock-v1".toByteArray(Charsets.UTF_8)
    private val LABEL_EPOCH = "epoch-v1".toByteArray(Charsets.UTF_8)

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )

    val ACCOUNT_FIELDS = listOf(
        "platform", "username", "url", "category", "note", "pinned",
        "password_fp", "totp_fp", "custom_fields_fp",
    )
    val IDENTITY_FIELDS = listOf("kind", "value", "label", "ownership", "owner_note", "note")
    val LINK_FIELDS = listOf("account_uid", "identity_uid", "relation")
    val CATEGORY_FIELDS = listOf("name", "sort_order")
    val HISTORY_FIELDS = listOf("account_uid", "password_fp")

    // ------------------------------------------------------------------
    // 原语与编码
    // ------------------------------------------------------------------

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        require(hex.length % 2 == 0) { "十六进制长度必须是偶数" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: throw IllegalArgumentException("非法十六进制字符")
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: throw IllegalArgumentException("非法十六进制字符")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun sha256Hex(bytes: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(plain)
    }

    fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, cipherText: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(cipherText)
    }

    fun aesGcmEncryptAad(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    fun aesGcmDecryptAad(key: ByteArray, nonce: ByteArray, cipherText: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(cipherText)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    // ------------------------------------------------------------------
    // 协议派生
    // ------------------------------------------------------------------

    fun computeSas(pcCertDer: ByteArray, phoneCertDer: ByteArray, pairToken: String): String {
        val ikm = pcCertDer + phoneCertDer + pairToken.toByteArray(Charsets.UTF_8)
        val okm = hkdf(ikm, SALT_SAS, INFO_SAS, 8)
        val num = ((okm[0].toInt() and 0xFF) shl 24) or
            ((okm[1].toInt() and 0xFF) shl 16) or
            ((okm[2].toInt() and 0xFF) shl 8) or
            (okm[3].toInt() and 0xFF)
        return "%06d".format((num.toLong() and 0xFFFFFFFFL) % 1000000L)
    }

    fun derivePairKey(phoneEntropy: ByteArray, serverEntropy: ByteArray, pairToken: String): ByteArray {
        require(phoneEntropy.isNotEmpty() && serverEntropy.isNotEmpty()) { "配对熵不能为空" }
        return hkdf(phoneEntropy + serverEntropy, pairToken.toByteArray(Charsets.UTF_8), INFO_PAIR)
    }

    fun pairKeyWrapKey(masterKey: ByteArray): ByteArray = hkdf(masterKey, SALT_PAIRKEY, INFO_PAIRKEY_WRAP)

    fun baseWrapKey(masterKey: ByteArray): ByteArray = hkdf(masterKey, SALT_BASE, INFO_BASE_WRAP)

    fun epochSubkey(masterKey: ByteArray): ByteArray = hkdf(masterKey, SALT_EPOCH, INFO_EPOCH)

    fun sessionCtx(pcCertSha: String, phoneCertSha: String,
                   noncePc: String, noncePhone: String): ByteArray {
        require(pcCertSha.isNotEmpty() && phoneCertSha.isNotEmpty() &&
            noncePc.isNotEmpty() && noncePhone.isNotEmpty()) { "会话上下文缺少必要成分" }
        return "$pcCertSha|$phoneCertSha|$noncePc|$noncePhone".toByteArray(Charsets.UTF_8)
    }

    fun unlockMac(pairKey: ByteArray, ctx: ByteArray, vaultId: String): String {
        val sep = "|".toByteArray(Charsets.UTF_8)
        val msg = LABEL_UNLOCK + sep + ctx + sep + vaultId.toByteArray(Charsets.UTF_8)
        return bytesToHex(hmacSha256(pairKey, msg))
    }

    fun epochMac(masterKey: ByteArray, ctx: ByteArray, vaultId: String,
                 keyEpoch: String, keyId: String): String {
        val sep = "|".toByteArray(Charsets.UTF_8)
        val msg = LABEL_EPOCH + sep + ctx + sep + vaultId.toByteArray(Charsets.UTF_8) +
            sep + keyEpoch.toByteArray(Charsets.UTF_8) + sep + keyId.toByteArray(Charsets.UTF_8)
        return bytesToHex(hmacSha256(epochSubkey(masterKey), msg))
    }

    fun fieldFp(plain: String?): String =
        if (plain.isNullOrEmpty()) "" else sha256Hex(plain.toByteArray(Charsets.UTF_8)).take(16)

    fun newUid(): String = VaultCrypto.randomHex(8)

    fun newNonce(): String = VaultCrypto.randomHex(16)

    // ------------------------------------------------------------------
    // 规范化 JSON 与逻辑摘要（单 StringBuilder 流式输出，逐字节对齐 Python json.dumps）
    // ------------------------------------------------------------------

    private fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (i in s.indices) {
            val ch = s[i]
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    val code = ch.code
                    sb.append("\\u00").append(HEX_CHARS[code ushr 4]).append(HEX_CHARS[code and 0x0F])
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length + 2)
        appendJsonString(sb, s)
        return sb.toString()
    }

    private fun sortRows(rows: List<Array<String>>): List<Array<String>> =
        rows.sortedWith { a, b ->
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                val c = a[i].compareTo(b[i])
                if (c != 0) return@sortedWith c
            }
            a.size - b.size
        }

    private fun appendBlock(sb: StringBuilder, name: String, rows: List<Array<String>>) {
        sb.append('"').append(name).append("\":[")
        val sorted = sortRows(rows)
        for (rIdx in sorted.indices) {
            if (rIdx > 0) sb.append(',')
            val row = sorted[rIdx]
            sb.append('[')
            for (cIdx in row.indices) {
                if (cIdx > 0) sb.append(',')
                appendJsonString(sb, row[cIdx])
            }
            sb.append(']')
        }
        sb.append(']')
    }

    fun canonicalJson(view: LogicalView): String {
        val est = 128 + (view.accounts.size * 160) + (view.identities.size * 80) +
            (view.links.size * 64) + (view.categories.size * 48) + (view.history.size * 64)
        val sb = StringBuilder(est)
        sb.append('{')
        appendBlock(sb, "accounts", view.accounts.map { a ->
            arrayOf(a.uid, a.platform, a.username, a.url, a.category, a.note, a.pinned,
                a.password_fp, a.totp_fp, a.custom_fields_fp)
        })
        sb.append(',')
        appendBlock(sb, "identities", view.identities.map { i ->
            arrayOf(i.uid, i.kind, i.value, i.label, i.ownership, i.owner_note, i.note)
        })
        sb.append(',')
        appendBlock(sb, "links", view.links.map { l ->
            arrayOf(l.uid, l.account_uid, l.identity_uid, l.relation)
        })
        sb.append(',')
        appendBlock(sb, "categories", view.categories.map { c ->
            arrayOf(c.uid, c.name, c.sort_order)
        })
        sb.append(',')
        appendBlock(sb, "history", view.history.map { h ->
            arrayOf(h.uid, h.account_uid, h.password_fp)
        })
        sb.append('}')
        return sb.toString()
    }

    fun logicalDigest(view: LogicalView): String =
        sha256Hex(canonicalJson(view).toByteArray(Charsets.UTF_8))
}

// ---------------------------------------------------------------------------
// 逻辑视图
// ---------------------------------------------------------------------------

class LogicalAccount(
    val uid: String,
    var platform: String = "",
    var username: String = "",
    var url: String = "",
    var category: String = "",
    var note: String = "",
    var pinned: String = "",
    var password_fp: String = "",
    var totp_fp: String = "",
    var custom_fields_fp: String = "",
) {
    fun field(name: String): String = when (name) {
        "platform" -> platform
        "username" -> username
        "url" -> url
        "category" -> category
        "note" -> note
        "pinned" -> pinned
        "password_fp" -> password_fp
        "totp_fp" -> totp_fp
        "custom_fields_fp" -> custom_fields_fp
        else -> ""
    }
}

class LogicalIdentity(
    val uid: String,
    var kind: String = "",
    var value: String = "",
    var label: String = "",
    var ownership: String = "self",
    var owner_note: String = "",
    var note: String = "",
) {
    fun field(name: String): String = when (name) {
        "kind" -> kind
        "value" -> value
        "label" -> label
        "ownership" -> ownership
        "owner_note" -> owner_note
        "note" -> note
        else -> ""
    }
}

class LogicalLink(
    val uid: String,
    var account_uid: String = "",
    var identity_uid: String = "",
    var relation: String = "bound",
) {
    fun field(name: String): String = when (name) {
        "account_uid" -> account_uid
        "identity_uid" -> identity_uid
        "relation" -> relation
        else -> ""
    }
}

class LogicalCategory(
    val uid: String,
    var name: String = "",
    var sort_order: String = "",
) {
    fun field(fieldName: String): String = when (fieldName) {
        "name" -> this.name
        "sort_order" -> sort_order
        else -> ""
    }
}

class LogicalHistory(
    val uid: String,
    var account_uid: String = "",
    var password_fp: String = "",
) {
    fun field(name: String): String = when (name) {
        "account_uid" -> account_uid
        "password_fp" -> password_fp
        else -> ""
    }
}

class LogicalView(
    var vaultId: String = "",
    var keyEpoch: String = "",
    var keyId: String = "",
    var vaultRev: Int = 0,
) {
    val accounts = mutableListOf<LogicalAccount>()
    val identities = mutableListOf<LogicalIdentity>()
    val links = mutableListOf<LogicalLink>()
    val categories = mutableListOf<LogicalCategory>()
    val history = mutableListOf<LogicalHistory>()
}
