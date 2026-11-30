// 职责：新版（X25519）救援密钥的密封盒原语——生成密钥对、用公钥封装主钥匙、用私钥解封、
//      解析/生成 .key 文本，以及容器头 kf_entries 清单的解析、序列化与投影。
// 设计初心：对称包裹（拿 .key 里的随机数当 AES 钥匙）换主密码时非插 U 盘重包不可；
//          改成公钥密封后库里只留公钥，换钥匙时用公钥重封即可，私钥永远只在 U 盘里。
//          参数按 HPKE/ECIES 惯例绑定双方公钥，并把明文头里的 salt/check 绑进 AAD，
//          防止密封盒被跨库、跨世代整体搬运重放。桌面端 keyfile_crypto.py 是唯一口径，
//          这里逐字节对齐它，任何一处差异都会让两端的 .key 互不开。
// 数据源与口径：容器头 kf_entries 每项 {"pub","wrap","created_at"}；加密区 meta 另存 label。
//              密封盒定长 92 字节 = eph_pub(32) || nonce(12) || ct+tag(48)。
// 上下游调用关系：被 VaultRepository（解锁/自愈/清单）与 KeyfileCryptoTest（黄金向量）调用。
// 实现约束：minSdk 26 没有 JCA 的 X25519（要 API 33+），只能用 BouncyCastle 轻量 API；
//          Base64 一律用 java.util.Base64——android.util.Base64.DEFAULT 会在 76 字符插换行，
//          那会让 .key 文本和明文头 JSON 与桌面端不再逐字相同。

package com.pwgraph.android.core.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 密钥文件或密封盒不合法；code 与桌面端 KeyfileError.code 同名，便于上层映射成同款提示。 */
class KeyfileException(val code: String, message: String) : IllegalArgumentException(message)

/** 一条救援密钥登记记录。label 是「U 盘藏在哪」这类物理运维情报，只存加密区，不进明文头。 */
data class KfEntry(
    val pub: String,
    val wrap: String,
    val createdAt: String,
    val label: String,
)

object KeyfileCrypto {
    const val KEYFILE_V2_PREFIX = "pwlink-kf-v2:"
    const val BOX_LEN = 92
    const val KF_MAX = 5
    const val KEY_LEN = 32
    const val NONCE_LEN = 12
    const val LABEL_MAX = 40

    private val KDF_SALT = "PWLink-kf-v2".toByteArray(Charsets.US_ASCII)
    private val KDF_INFO_PREFIX = "wrap|".toByteArray(Charsets.US_ASCII)
    private val AAD_PREFIX = "PWLink-kf-v2|".toByteArray(Charsets.US_ASCII)
    private val ZERO32 = ByteArray(32)
    private val B64_RE = Regex("^[A-Za-z0-9+/]+={0,2}$")
    private val json = Json { ignoreUnknownKeys = true }
    private val secureRandom = SecureRandom()

    private fun check32(raw: ByteArray?, what: String): ByteArray {
        if (raw == null || raw.size != KEY_LEN) throw KeyfileException("bad_length", "${what}必须是 32 字节")
        return raw
    }

    /** 生成 (私钥 32B, 公钥 32B)。私钥只写进 .key 文件，绝不进库。 */
    fun generateKeypair(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(KEY_LEN).also { secureRandom.nextBytes(it) }
        return priv to pubFromPriv(priv)
    }

    /** 从私钥算公钥。解锁时用它算出 derived_pub，在 kf_entries 里精确匹配，不做盲试。 */
    fun pubFromPriv(privRaw: ByteArray): ByteArray {
        check32(privRaw, "私钥")
        return X25519PrivateKeyParameters(privRaw, 0).generatePublicKey().encoded
    }

    /**
     * ECDH 共享密钥。按 RFC 7748 拒绝全零结果：对端传了低阶点时 BC 不报错而是回全零，
     * 不显式拒绝的话 KDF 会照常派生出「一把谁都算得出来」的钥匙。
     */
    fun sharedSecret(privRaw: ByteArray, pubRaw: ByteArray): ByteArray {
        check32(privRaw, "私钥")
        check32(pubRaw, "公钥")
        val out = ByteArray(KEY_LEN)
        try {
            X25519PrivateKeyParameters(privRaw, 0)
                .generateSecret(X25519PublicKeyParameters(pubRaw, 0), out, 0)
        } catch (e: RuntimeException) {
            // BC 对不同低阶点的表现不一致：有的直接拒绝，有的回全零。统一成同一个错误码。
            throw KeyfileException("low_order_point", "公钥不合法（低阶点）")
        }
        if (out.contentEquals(ZERO32)) {
            throw KeyfileException("low_order_point", "公钥不合法（低阶点）")
        }
        return out
    }

    /** K = HKDF-SHA256(ikm = shared, salt = "PWLink-kf-v2", info = "wrap|" + eph_pub + pub)。 */
    fun deriveWrapKey(shared: ByteArray, ephPub: ByteArray, pubRaw: ByteArray): ByteArray {
        val info = KDF_INFO_PREFIX + ephPub + pubRaw
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(shared, KDF_SALT, info))
        val out = ByteArray(KEY_LEN)
        hkdf.generateBytes(out, 0, out.size)
        return out
    }

    /**
     * AAD 绑定明文头里的 salt 与 check（Base64 文本按 UTF-8 直接拼，不解码），外加双方公钥：
     * 跨库或跨世代搬运密封盒会解不开。拼错一个字节，桌面端生成的盒子这里就解不开。
     */
    fun buildAad(salt: String, check: String, ephPub: ByteArray, pubRaw: ByteArray): ByteArray =
        AAD_PREFIX + salt.toByteArray(Charsets.UTF_8) + "|".toByteArray(Charsets.US_ASCII) +
            check.toByteArray(Charsets.UTF_8) + "|".toByteArray(Charsets.US_ASCII) + ephPub + pubRaw

    /** 用公钥把 32 字节主钥匙封成 92 字节密封盒。ephPriv / nonce 仅供测试向量注入。 */
    fun sealMasterKey(
        masterKey: ByteArray,
        pubRaw: ByteArray,
        salt: String,
        check: String,
        ephPriv: ByteArray? = null,
        nonce: ByteArray? = null,
    ): ByteArray {
        val mk = check32(masterKey, "主钥匙")
        check32(pubRaw, "公钥")
        // 复制一份再用：调用方传进来的临时私钥不能由我们抹掉，而本地这份用完必须清
        val eph = (ephPriv ?: ByteArray(KEY_LEN).also { secureRandom.nextBytes(it) }).copyOf()
        check32(eph, "临时私钥")
        val nonceBytes = nonce ?: ByteArray(NONCE_LEN).also { secureRandom.nextBytes(it) }
        if (nonceBytes.size != NONCE_LEN) throw KeyfileException("bad_length", "nonce 必须是 12 字节")
        var shared: ByteArray? = null
        var key: ByteArray? = null
        try {
            val ephPub = pubFromPriv(eph)
            shared = sharedSecret(eph, pubRaw)
            key = deriveWrapKey(shared, ephPub, pubRaw)
            val aad = buildAad(salt, check, ephPub, pubRaw)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonceBytes))
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(mk)
            return ephPub + nonceBytes + ct
        } finally {
            // 临时私钥、共享密钥、HKDF 结果都是可直接开库的秘密：用完立即抹掉，不等 GC
            eph.fill(0)
            shared?.fill(0)
            key?.fill(0)
        }
    }

    /** 用私钥解封，返回 32 字节主钥匙；任何不合法都抛 KeyfileException。 */
    fun unsealMasterKey(box: ByteArray?, privRaw: ByteArray, salt: String, check: String): ByteArray {
        if (box == null || box.size != BOX_LEN) throw KeyfileException("bad_box", "密封盒长度不对")
        val ephPub = box.copyOfRange(0, 32)
        val nonce = box.copyOfRange(32, 44)
        val ct = box.copyOfRange(44, BOX_LEN)
        val pubRaw = pubFromPriv(privRaw)
        var shared: ByteArray? = null
        var key: ByteArray? = null
        try {
            shared = sharedSecret(privRaw, ephPub)
            key = deriveWrapKey(shared, ephPub, pubRaw)
            val aad = buildAad(salt, check, ephPub, pubRaw)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct)
        } catch (e: Exception) {
            throw KeyfileException("seal_mismatch", "密封盒解不开（密钥不对或库已被改动）")
        } finally {
            shared?.fill(0)
            key?.fill(0)
        }
    }

    /** 生成 .key 文本：固定前缀 + 标准 Base64（无换行）。 */
    fun formatKeyfileV2(privRaw: ByteArray): String =
        KEYFILE_V2_PREFIX + Base64.getEncoder().encodeToString(check32(privRaw, "私钥"))

    /**
     * 解析 .key 文本，返回 (版本, 32 字节原始密钥)。
     *
     * 两种形态：带 "pwlink-kf-v2:" 前缀的是新版 X25519 私钥；无前缀的裸 Base64 是旧版
     * 对称钥匙。BOM 与 CRLF 都来自 Windows 记事本另存，必须容忍——用户不会为了打开备份
     * 先学一遍编辑器设置。
     */
    fun parseKeyfile(text: String?): Pair<String, ByteArray> {
        var raw = text ?: ""
        while (raw.startsWith('\uFEFF')) raw = raw.substring(1)
        raw = raw.trim()
        if (raw.isEmpty()) throw KeyfileException("empty", "密钥文件是空的")
        var version = "v1"
        var body = raw
        if (raw.startsWith(KEYFILE_V2_PREFIX)) {
            version = "v2"
            body = raw.substring(KEYFILE_V2_PREFIX.length).trim()
        }
        body = body.filterNot { it.isWhitespace() }
        if (body.isEmpty() || !B64_RE.matches(body)) {
            throw KeyfileException("bad_format", "密钥文件不是合法的 Base64")
        }
        val decoded = try {
            Base64.getDecoder().decode(body)
        } catch (e: Exception) {
            throw KeyfileException("bad_format", "密钥文件不是合法的 Base64")
        }
        if (decoded.size != KEY_LEN) throw KeyfileException("bad_length", "密钥文件长度不对（应为 32 字节）")
        return version to decoded
    }

    // ---------------------------------------------------------------- kf_entries 清单
    // 加密区存完整条目（含 label）；容器明文头只投影 pub / wrap / created_at。

    private fun b64LenOk(text: String, want: Int): Boolean = try {
        Base64.getDecoder().decode(text).size == want
    } catch (e: Exception) {
        false
    }

    /**
     * 校验并归一化一条登记记录；不合法返回 null。
     * 宁可丢掉一条坏记录，也不能让整份清单解析失败——那等于整库解不开。
     */
    private fun normalizeEntry(pub: String, wrap: String, createdAt: String, label: String): KfEntry? {
        val p = pub.trim()
        val w = wrap.trim()
        if (!b64LenOk(p, KEY_LEN) || !b64LenOk(w, BOX_LEN)) return null
        val created = createdAt.trim().takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } } ?: "0"
        return KfEntry(pub = p, wrap = w, createdAt = created, label = takeCodePoints(label.trim(), LABEL_MAX))
    }

    /** 解析 kf_entries（JSON 数组文本）；非法条目静默剔除，重复公钥只留第一条。 */
    fun parseEntries(raw: String?): List<KfEntry> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val items = try {
            json.parseToJsonElement(text).jsonArray
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<KfEntry>(items.size)
        val seen = HashSet<String>()
        for (item in items) {
            val obj = item as? JsonObject ?: continue
            fun str(key: String): String = (obj[key] as? JsonPrimitive)?.content ?: ""
            val entry = normalizeEntry(str("pub"), str("wrap"), str("created_at"), str("label")) ?: continue
            if (!seen.add(entry.pub)) continue
            out.add(entry)
        }
        return out
    }

    /** 序列化成稳定字符串：键序固定、无多余空白，方便两端逐字比对。 */
    fun serializeEntries(entries: List<KfEntry>): String = entriesJson(normalizeAll(entries), withLabel = true)

    /** 只保留 pub / wrap / created_at 的投影，供容器明文头使用（label 不进明文头）。 */
    fun projectEntries(entries: List<KfEntry>): String = entriesJson(normalizeAll(entries), withLabel = false)

    /** 明文头里那段 JSON 文本 → 投影文本；用于判断盘上的头是否落后或被旧端抹过。 */
    fun projectEntries(raw: String?): String = projectEntries(parseEntries(raw))

    /** 原始数组条数（不是合法条目数）。用它与有效条数对照，发现「有条目被解析丢弃」。 */
    fun rawEntryCount(raw: String?): Int {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0
        return try {
            json.parseToJsonElement(text).jsonArray.size
        } catch (e: Exception) {
            0
        }
    }

    /**
     * 明文头投影的语义比较：逐项比 (pub, wrap, created_at)，不比原始字符串。
     * 另一端可能把 "/" 转义成 "\/"（Base64 里 "/" 很常见），字符串一比就会每轮同步
     * 都误判「头落后」而重写整个容器；比字段则不受转义风格影响。
     */
    fun headerProjectionEquals(a: List<KfEntry>, b: List<KfEntry>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].pub != b[i].pub || a[i].wrap != b[i].wrap || a[i].createdAt != b[i].createdAt) {
                return false
            }
        }
        return true
    }

    /** 用私钥算出公钥后精确匹配；不做盲试，才能把「没登记」和「盒子坏了」分开报。 */
    fun findByPub(entries: List<KfEntry>, privRaw: ByteArray): KfEntry? {
        val pub = Base64.getEncoder().encodeToString(pubFromPriv(privRaw))
        return entries.firstOrNull { it.pub == pub }
    }

    fun findByPub(rawEntries: String?, privRaw: ByteArray): KfEntry? = findByPub(parseEntries(rawEntries), privRaw)

    private fun normalizeAll(entries: List<KfEntry>): List<KfEntry> {
        val out = ArrayList<KfEntry>(entries.size)
        val seen = HashSet<String>()
        for (e in entries) {
            val entry = normalizeEntry(e.pub, e.wrap, e.createdAt, e.label) ?: continue
            if (!seen.add(entry.pub)) continue
            out.add(entry)
        }
        return out
    }

    // 手写 JSON 而不是走 kotlinx 序列化：Python 的 json.dumps(sort_keys=True, separators=(",",":"))
    // 对控制字符用 \u00xx（小写），转义表也只覆盖这几种；只有逐字复刻才能让两端头文本完全相同。
    private fun entriesJson(entries: List<KfEntry>, withLabel: Boolean): String {
        val sb = StringBuilder("[")
        for ((i, e) in entries.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"created_at\":").append(jsonString(e.createdAt))
            if (withLabel) sb.append(",\"label\":").append(jsonString(e.label))
            sb.append(",\"pub\":").append(jsonString(e.pub))
            sb.append(",\"wrap\":").append(jsonString(e.wrap))
            sb.append('}')
        }
        return sb.append(']').toString()
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u").append("%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    /** 按码点截断，避免把 emoji 的代理对切成半个字符（桌面端 Python 切片同样按码点）。 */
    private fun takeCodePoints(s: String, max: Int): String {
        if (s.length <= max) return s
        var i = 0
        var count = 0
        while (i < s.length && count < max) {
            i += Character.charCount(s.codePointAt(i))
            count++
        }
        return s.substring(0, i)
    }
}
