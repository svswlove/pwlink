// 职责：实现与桌面版字节级一致的 PWGRAPH_VAULT_V1 容器格式解析/封装、scrypt 密钥派生、AES-256-GCM 加解密与口令 NFC 规范化。
// 设计初心：零 android.* 依赖，确保 Android 真机与 JVM 跨端互通测试使用完全同一套密码学实现。
// 数据源与口径：密码学原语与白名单严格对齐桌面端 security.py 与 vault_db.py。
// 上下游调用关系：被 VaultRepository、KeystoreQuickUnlock、SafSyncManager 与单元测试调用。

package com.pwgraph.android.core.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.generators.SCrypt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class Pwv1Parts(
    val headerMeta: Map<String, String>,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Pwv1Parts) return false
        return headerMeta == other.headerMeta &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = headerMeta.hashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }
}

object VaultCrypto {
    val PWV1_MAGIC: ByteArray = "PWGRAPH_VAULT_V1".toByteArray(Charsets.US_ASCII)
    val SQLITE_MAGIC: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    const val MAX_HEADER_BYTES = 1024 * 1024
    const val SCRYPT_N = 1 shl 14 // 16384，兼容老库默认值
    const val SCRYPT_N_STRONG = 1 shl 16 // 65536，新库/改密默认参数
    const val SCRYPT_R = 8
    const val SCRYPT_P = 1
    const val KEY_LEN = 32
    const val GCM_NONCE_LEN = 12
    const val GCM_TAG_BITS = 128

    // PWV1 公开头严格白名单：仅允许锁定态解锁与登录页必需的最小参数
    val PUBLIC_HEADER_META_KEYS: Set<String> = linkedSetOf(
        "salt",
        "kdf_n",
        "check",
        "qsalt",
        "wrap",
        "qver",
        "qenv",
        "fwrap",
        // 这把密钥包的是第几代钥匙（key_epoch）。与当前世代不同 = 它打不开现在的库，只对旧备份有效。
        // 库不记历史、密钥文件保留在原位永不删除，换过钥匙之后靠这个世代号把「它只对旧备份有效」标出来。
        "fwrap_key_epoch",
        // 当前这把主钥匙的出生时间（毫秒字符串）：手上有多个旧备份时，不输密码就能比对出该用哪把 U 盘密钥。
        "key_created_at",
        // 密钥文件自己的生成时间（毫秒字符串），同样需要跨端保留：手机保存容器时不能把它抹掉。
        "fwrap_created_at",
        // 新版（X25519）救援密钥清单。明文头只投影 pub/wrap/created_at，备注名只留加密区。
        // 放公开头是为了锁定态就能确认「手上这份 .key 是不是本库登记的」，不用先输主密码。
        "kf_entries",
        "boot_lock",
        "last_boot",
        "pw_mode",
        "pw_groups",
        "name",
        "hint_text",
    )

    // 仅允许存于加密 SQLite meta 表内、严禁写入公开容器头的内部字段
    val PRIVATE_META_KEYS: Set<String> = linkedSetOf(
        "vault_rev",
        "vault_updated_at",
        "vault_edit_id",
        "vault_edit_history",
        "cat_uncat_index",
        "privacy_mask_config",
        // 跨端同步：库级身份与同步游标，随库走但不进公开头
        "vault_id",
        "key_epoch",
        "key_id",
        "last_sync_id",
        "last_applied_plan_id",
    )

    val DEPRECATED_META_KEYS: Set<String> = linkedSetOf("hint", "hint_positions")

    private val secureRandom = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }
    private val aesGcmCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { secureRandom.nextBytes(it) }

    fun randomHex(byteLen: Int): String = bytesToHex(randomBytes(byteLen))

    fun parseKdfN(raw: String?): Int {
        val v = raw?.trim()?.toIntOrNull() ?: return SCRYPT_N
        if (v < SCRYPT_N || v > (1 shl 20) || (v and (v - 1)) != 0) {
            return SCRYPT_N
        }
        return v
    }

    fun normalizePassword(raw: String?): String {
        val text = raw ?: ""
        return Normalizer.normalize(text, Normalizer.Form.NFC)
    }

    fun passwordCandidates(raw: String?): List<String> {
        val src = raw ?: ""
        val norm = normalizePassword(src)
        return if (norm == src) listOf(norm) else listOf(norm, src)
    }

    fun unlockCandidates(raw: String?): List<String> {
        val text = raw ?: ""
        val out = ArrayList<String>(4)
        for (base in listOf(text, text.trim())) {
            for (cand in passwordCandidates(base)) {
                if (cand !in out) out.add(cand)
            }
        }
        return out
    }

    fun deriveKey(password: String, saltB64: String, n: Int? = null): ByteArray {
        val effN = if (n != null) parseKdfN(n.toString()) else SCRYPT_N
        val salt = Base64.getDecoder().decode(saltB64)
        val pwBytes = password.toByteArray(Charsets.UTF_8)
        return try {
            SCrypt.generate(
                pwBytes,
                salt,
                effN,
                SCRYPT_R,
                SCRYPT_P,
                KEY_LEN,
            )
        } finally {
            pwBytes.fill(0)
        }
    }

    fun encryptAesGcm(
        key: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray? = null,
    ): Pair<ByteArray, ByteArray> {
        require(key.size == KEY_LEN) { "AES-256 key must be 32 bytes" }
        val nonce = randomBytes(GCM_NONCE_LEN)
        val cipher = aesGcmCipher.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad != null) {
            cipher.updateAAD(aad)
        }
        val ct = cipher.doFinal(plaintext)
        return nonce to ct
    }

    fun decryptAesGcm(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray? = null,
    ): ByteArray {
        require(key.size == KEY_LEN) { "AES-256 key must be 32 bytes" }
        require(nonce.size == GCM_NONCE_LEN) { "GCM nonce must be 12 bytes" }
        val cipher = aesGcmCipher.get()!!
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad != null) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(ciphertext)
    }

    fun encryptField(key: ByteArray, text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val plainBytes = text.toByteArray(Charsets.UTF_8)
        return try {
            val (nonce, ct) = encryptAesGcm(key, plainBytes, aad = null)
            val combined = ByteArray(nonce.size + ct.size)
            System.arraycopy(nonce, 0, combined, 0, nonce.size)
            System.arraycopy(ct, 0, combined, nonce.size, ct.size)
            Base64.getEncoder().encodeToString(combined)
        } finally {
            plainBytes.fill(0)
        }
    }

    fun decryptField(key: ByteArray, blob: String?): String {
        if (blob.isNullOrEmpty()) return ""
        val raw = Base64.getDecoder().decode(blob)
        if (raw.size < 13) {
            throw IllegalArgumentException("invalid ciphertext")
        }
        val nonce = raw.copyOfRange(0, GCM_NONCE_LEN)
        val ct = raw.copyOfRange(GCM_NONCE_LEN, raw.size)
        val plain = decryptAesGcm(key, nonce, ct, aad = null)
        return try {
            String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    fun isPwv1(raw: ByteArray): Boolean {
        if (raw.size < PWV1_MAGIC.size) return false
        for (i in PWV1_MAGIC.indices) {
            if (raw[i] != PWV1_MAGIC[i]) return false
        }
        return true
    }

    fun isLegacySqlite(raw: ByteArray): Boolean {
        if (raw.size < SQLITE_MAGIC.size) return false
        for (i in SQLITE_MAGIC.indices) {
            if (raw[i] != SQLITE_MAGIC[i]) return false
        }
        return true
    }

    fun normalizeSqliteBytes(sqliteBytes: ByteArray): ByteArray {
        if (sqliteBytes.size >= 20 && isLegacySqlite(sqliteBytes) &&
            sqliteBytes[18] == 2.toByte() && sqliteBytes[19] == 2.toByte()
        ) {
            val copy = sqliteBytes.copyOf()
            copy[18] = 1
            copy[19] = 1
            return copy
        }
        return sqliteBytes
    }

    fun parsePwv1Bytes(raw: ByteArray): Pwv1Parts {
        val hdrOff = PWV1_MAGIC.size
        if (raw.size < hdrOff + 4 + 12 + 16 || !isPwv1(raw)) {
            throw IllegalArgumentException("密码库容器头无效")
        }
        val hdrLenLong = ByteBuffer.wrap(raw, hdrOff, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (hdrLenLong <= 0L || hdrLenLong > MAX_HEADER_BYTES.toLong()) {
            throw IllegalArgumentException("密码库容器头长度越界")
        }
        val hdrLen = hdrLenLong.toInt()
        val bodyOff = hdrOff + 4 + hdrLen
        if (bodyOff + 12 + 16 > raw.size) {
            throw IllegalArgumentException("密码库容器头长度越界")
        }
        val hdrText = String(raw, hdrOff + 4, hdrLen, Charsets.UTF_8)
        val rootObj: JsonObject = try {
            json.parseToJsonElement(hdrText).jsonObject
        } catch (e: Exception) {
            throw IllegalArgumentException("密码库容器元数据无效", e)
        }
        val metaEl = rootObj["meta"] as? JsonObject
            ?: throw IllegalArgumentException("密码库容器元数据无效")
        val meta = linkedMapOf<String, String>()
        for ((k, v) in metaEl) {
            if (v is JsonPrimitive && v.content != "null") {
                // Keep exact string/number representation
                meta[k] = v.content
            } else if (v !is kotlinx.serialization.json.JsonNull) {
                meta[k] = v.toString()
            }
        }
        val nonce = raw.copyOfRange(bodyOff, bodyOff + GCM_NONCE_LEN)
        val ct = raw.copyOfRange(bodyOff + GCM_NONCE_LEN, raw.size)
        return Pwv1Parts(meta, nonce, ct)
    }

    fun buildPwv1Bytes(headerMeta: Map<String, String>, sqliteBytes: ByteArray, key: ByteArray): ByteArray {
        val hdrObj = buildJsonObject {
            put("format", 1)
            put(
                "meta",
                buildJsonObject {
                    for ((k, v) in headerMeta) {
                        if (k in PUBLIC_HEADER_META_KEYS) {
                            put(k, v)
                        }
                    }
                },
            )
        }
        val hdrBytes = hdrObj.toString().toByteArray(Charsets.UTF_8)
        if (hdrBytes.size > MAX_HEADER_BYTES) {
            throw IllegalArgumentException("密码库元数据头过大")
        }
        val normalizedSqlite = normalizeSqliteBytes(sqliteBytes)
        val (nonce, ct) = try {
            encryptAesGcm(key, normalizedSqlite, aad = PWV1_MAGIC)
        } finally {
            if (normalizedSqlite !== sqliteBytes) normalizedSqlite.fill(0)
        }
        val out = ByteArray(PWV1_MAGIC.size + 4 + hdrBytes.size + nonce.size + ct.size)
        var pos = 0
        System.arraycopy(PWV1_MAGIC, 0, out, pos, PWV1_MAGIC.size)
        pos += PWV1_MAGIC.size
        ByteBuffer.wrap(out, pos, 4).order(ByteOrder.BIG_ENDIAN).putInt(hdrBytes.size)
        pos += 4
        System.arraycopy(hdrBytes, 0, out, pos, hdrBytes.size)
        pos += hdrBytes.size
        System.arraycopy(nonce, 0, out, pos, nonce.size)
        pos += nonce.size
        System.arraycopy(ct, 0, out, pos, ct.size)
        return out
    }

    fun decryptPwv1Payload(key: ByteArray, nonce: ByteArray, ct: ByteArray): ByteArray {
        val plain = decryptAesGcm(key, nonce, ct, aad = PWV1_MAGIC)
        val normalized = normalizeSqliteBytes(plain)
        if (normalized !== plain) plain.fill(0)
        return normalized
    }

    fun verifyMasterPasswordForHeader(
        headerMeta: Map<String, String>,
        password: String,
    ): ByteArray? {
        val salt = headerMeta["salt"] ?: return null
        val check = headerMeta["check"] ?: return null
        if (salt.isEmpty() || check.isEmpty()) return null
        val kdfN = parseKdfN(headerMeta["kdf_n"])
        for (cand in unlockCandidates(password)) {
            var key: ByteArray? = null
            try {
                key = deriveKey(cand, salt, kdfN)
                if (decryptField(key, check) == "vault-ok") {
                    val matched = key
                    key = null
                    return matched
                }
            } catch (_: Exception) {
            } finally {
                key?.fill(0)
            }
        }
        return null
    }

    /**
     * 用密钥文件解出它包裹的那把主钥匙：fwrap 包的就是它生成时那一代钥匙。
     *
     * 库不记历史、不沿链解密：改过主密码后密钥文件自然只对旧备份有效，
     * 用它对 check 校验必然失败，由调用方按「密钥不对或已作废」处理。
     */
    fun verifyKeyfileForHeader(
        headerMeta: Map<String, String>,
        keyfileB64: String,
    ): ByteArray? {
        val fwrap = headerMeta["fwrap"] ?: return null
        val check = headerMeta["check"] ?: return null
        val kfBytes = try {
            Base64.getDecoder().decode(keyfileB64.trim())
        } catch (_: Exception) {
            return null
        }
        try {
            if (kfBytes.size != KEY_LEN) return null
            val mk = try {
                Base64.getDecoder().decode(decryptField(kfBytes, fwrap))
            } catch (_: Exception) {
                return null
            }
            if (mk.size != KEY_LEN) {
                mk.fill(0)
                return null
            }
            return try {
                if (decryptField(mk, check) == "vault-ok") {
                    mk
                } else {
                    mk.fill(0)
                    null
                }
            } catch (_: Exception) {
                mk.fill(0)
                null
            }
        } finally {
            kfBytes.fill(0)
        }
    }

    fun createKeyfileWrap(masterKey: ByteArray): Pair<String, String> {
        val kfBytes = randomBytes(KEY_LEN)
        return try {
            val kfB64 = Base64.getEncoder().encodeToString(kfBytes)
            val mkB64 = Base64.getEncoder().encodeToString(masterKey)
            val fwrap = encryptField(kfBytes, mkB64)
                ?: throw IllegalStateException("fwrap encryption failed")
            kfB64 to fwrap
        } finally {
            kfBytes.fill(0)
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}
