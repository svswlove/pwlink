// 职责：pwgraph 安卓端的同步协议原语——与桌面 sync_protocol.py 逐字节一致的哈希、HKDF、
//      封装、解锁证明、以及「逻辑视图规范化 JSON + 摘要」。
// 设计初心：跨语言实现最容易出错的不是算法，是「字符串怎么转义、空值算空串、元组怎么排序」。
//          这些差异不报错，只让两端摘要永远对不上。所以本文件把规范化 JSON 的拼装规则
//          写成显式代码，并由黄金向量（golden_vectors.json）逐字节锁住。
// 数据源与口径：算法口径以桌面 sync_protocol.py / sync_merge.py 为准，不另立标准；
//              加密原语用系统 JCE（AES/GCM/NoPadding、HmacSHA256），不引入 BouncyCastle。
// 上下游调用关系：被 SyncGoldenVectorTest 逐条校验；M5-B 的传输层与落盘层都从这里取算法。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.VaultCrypto
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object SyncProtocol {

    const val PROTOCOL_VERSION = 1

    // HKDF 用途标签：与桌面侧一字不差，换标签就是换协议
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

    /** 账号字段的固定顺序：摘要按它取元组，顺序变了摘要就全变。 */
    val ACCOUNT_FIELDS = listOf(
        "platform", "username", "url", "category", "note", "pinned",
        "password_fp", "totp_fp", "custom_fields_fp",
    )
    val IDENTITY_FIELDS = listOf("kind", "value", "label", "ownership", "owner_note", "note")
    val LINK_FIELDS = listOf("account_uid", "identity_uid", "relation")
    val CATEGORY_FIELDS = listOf("name", "sort_order")
    val HISTORY_FIELDS = listOf("account_uid", "password_fp")

    // ------------------------------------------------------------------
    // 原语
    // ------------------------------------------------------------------

    /** RFC 5869 HKDF-SHA256。桌面用 cryptography 的 HKDF，参数口径完全一致。 */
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
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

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

    /** 6 位人工核对码：材料顺序固定为「电脑证书 → 手机证书 → 配对码」。 */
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
        val msg = LABEL_UNLOCK + "|".toByteArray(Charsets.UTF_8) + ctx +
            "|".toByteArray(Charsets.UTF_8) + vaultId.toByteArray(Charsets.UTF_8)
        return hmacSha256(pairKey, msg).joinToString("") { "%02x".format(it) }
    }

    fun epochMac(masterKey: ByteArray, ctx: ByteArray, vaultId: String,
                 keyEpoch: String, keyId: String): String {
        val msg = LABEL_EPOCH + "|".toByteArray(Charsets.UTF_8) + ctx +
            "|".toByteArray(Charsets.UTF_8) + vaultId.toByteArray(Charsets.UTF_8) +
            "|".toByteArray(Charsets.UTF_8) + keyEpoch.toByteArray(Charsets.UTF_8) +
            "|".toByteArray(Charsets.UTF_8) + keyId.toByteArray(Charsets.UTF_8)
        return hmacSha256(epochSubkey(masterKey), msg).joinToString("") { "%02x".format(it) }
    }

    /** 敏感值指纹：sha256 前 16 位。与桌面 `_fp` 一致。 */
    fun fieldFp(plain: String?): String =
        if (plain.isNullOrEmpty()) "" else sha256Hex(plain.toByteArray(Charsets.UTF_8)).take(16)

    /** 新的跨端稳定标识：16 位小写 hex，来自 SecureRandom。 */
    fun newUid(): String = VaultCrypto.randomHex(8)

    /** 会话随机数：32 位 hex，每次连接都换。 */
    fun newNonce(): String = VaultCrypto.randomHex(16)

    // ------------------------------------------------------------------
    // 规范化 JSON 与逻辑摘要
    // ------------------------------------------------------------------

    /**
     * 按 Python `json.dumps(ensure_ascii=False, separators=(",", ":"))` 的规则转义。
     *
     * 只转义这几个：双引号、反斜杠、换行/回车/制表/退格/换页，以及所有 0x20 以下的控制字符
     * （用 \u00xx 小写十六进制）。中文、emoji、0x7F 都原样输出——与 Python 行为一致。
     */
    fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else ->
                    if (ch.code < 0x20) {
                        sb.append("\\u").append(String.format("%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun rowJson(values: List<String>): String =
        values.joinToString(",", prefix = "[", postfix = "]") { jsonEscape(it) }

    /** 元组比较：逐元素按字符串比，前一个相同再比下一个——与 Python `sorted` 对 tuple 的行为一致。 */
    private fun sortRows(rows: List<List<String>>): List<List<String>> =
        rows.sortedWith { a, b ->
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                val c = a[i].compareTo(b[i])
                if (c != 0) return@sortedWith c
            }
            a.size - b.size
        }

    fun canonicalJson(view: LogicalView): String {
        val accounts = sortRows(view.accounts.map { a ->
            listOf(a.uid) + ACCOUNT_FIELDS.map { f -> a.field(f) }
        })
        val identities = sortRows(view.identities.map { i ->
            listOf(i.uid) + IDENTITY_FIELDS.map { f -> i.field(f) }
        })
        val links = sortRows(view.links.map { l ->
            listOf(l.uid) + LINK_FIELDS.map { f -> l.field(f) }
        })
        val categories = sortRows(view.categories.map { c ->
            listOf(c.uid) + CATEGORY_FIELDS.map { f -> c.field(f) }
        })
        val history = sortRows(view.history.map { h ->
            listOf(h.uid) + HISTORY_FIELDS.map { f -> h.field(f) }
        })

        fun block(name: String, rows: List<List<String>>): String =
            "\"$name\":[" + rows.joinToString(",") { rowJson(it) } + "]"

        return "{" + listOf(
            block("accounts", accounts),
            block("identities", identities),
            block("links", links),
            block("categories", categories),
            block("history", history),
        ).joinToString(",") + "}"
    }

    fun logicalDigest(view: LogicalView): String =
        sha256Hex(canonicalJson(view).toByteArray(Charsets.UTF_8))
}

// ---------------------------------------------------------------------------
// 逻辑视图：与桌面 sync_merge.View 同形，只装摘要需要的东西（密文位只有指纹）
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
    // 参数叫 fieldName 而不是 name：叫 name 会遮蔽属性，`"name" -> name` 会把参数自己返回回去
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
