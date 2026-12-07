// 职责：pwgraph 安卓端的「库外端侧状态」——本机标识、长期自签证书、封装配对密钥、
//      同步游标与冷备标记。与加密库文件物理隔离，绝不随库下发，也绝不进导出包。

package com.pwgraph.android.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

data class LocalTlsIdentity(
    val certPem: String,
    val keyPem: String,
    val certDer: ByteArray,
    val certSha256: String,
)

data class SyncLocalState(
    val lastSyncId: String = "",
    val lastSyncRev: Int = 0,
    val lastIp: String = "",
    val lastPort: Int = 0,
    val coldRestorePending: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("last_sync_id", lastSyncId)
        put("last_sync_rev", lastSyncRev)
        put("last_ip", lastIp)
        put("last_port", lastPort)
        put("cold_restore_pending", coldRestorePending)
    }
}

class AndroidSyncState(private val rootDir: File) {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val rng = SecureRandom()

    val certFile = File(rootDir, "tls_cert.pem")
    val keyFile = File(rootDir, "tls_key.pem")
    val pairKeyFile = File(rootDir, "pair_key.enc")
    private val deviceFile = File(rootDir, "device.json")
    private val stateFile = File(rootDir, "sync_state.json")

    // ------------------------------------------------------------------
    // 本机标识
    // ------------------------------------------------------------------

    fun ensureDeviceId(): String {
        val data = readJson(deviceFile)
        val existing = data["device_id"]?.jsonPrimitive?.contentOrNullSafe()
        if (!existing.isNullOrEmpty()) return existing
        val id = SyncProtocol.newUid()
        writeJson(deviceFile, buildJsonObject {
            put("device_id", id)
            data["peer"]?.let { put("peer", it) }
        })
        return id
    }

    fun peerDeviceId(): String =
        readJson(deviceFile)["peer"]?.jsonObject?.get("device_id")?.jsonPrimitive
            ?.contentOrNullSafe() ?: ""

    fun peerCertPem(): String =
        readJson(deviceFile)["peer"]?.jsonObject?.get("cert_pem")?.jsonPrimitive
            ?.contentOrNullSafe() ?: ""

    fun peerCertSha256(): String? {
        val pem = peerCertPem()
        if (pem.isEmpty() || !pem.contains("BEGIN CERTIFICATE")) return null
        return try {
            SyncProtocol.sha256Hex(derFromPem(pem))
        } catch (_: Exception) {
            null
        }
    }

    fun setPeer(peerDeviceId: String, peerCertPem: String) {
        val data = readJson(deviceFile)
        writeJson(deviceFile, buildJsonObject {
            put("device_id", data["device_id"]?.jsonPrimitive?.contentOrNullSafe()
                ?: SyncProtocol.newUid())
            put("peer", buildJsonObject {
                put("device_id", peerDeviceId)
                put("cert_pem", peerCertPem)
                put("paired_at", Instant.now().toString())
            })
        })
    }

    fun clearPeer() {
        val data = readJson(deviceFile)
        writeJson(deviceFile, buildJsonObject {
            put("device_id", data["device_id"]?.jsonPrimitive?.contentOrNullSafe()
                ?: SyncProtocol.newUid())
        })
    }

    // ------------------------------------------------------------------
    // 长期自签证书
    // ------------------------------------------------------------------

    fun ensureTlsIdentity(): LocalTlsIdentity {
        if (certFile.isFile && keyFile.isFile) {
            try {
                val certPem = certFile.readText(Charsets.US_ASCII)
                val keyPem = keyFile.readText(Charsets.US_ASCII)
                val der = derFromPem(certPem)
                return LocalTlsIdentity(certPem, keyPem, der, SyncProtocol.sha256Hex(der))
            } catch (_: Exception) {
            }
        }
        rootDir.mkdirs()
        val (certPem, keyPem, der) = SelfSignedCert.create()
        writeAtomic(keyFile, keyPem.toByteArray(Charsets.US_ASCII))
        runCatching { keyFile.setReadable(false, false); keyFile.setReadable(true, true) }
        writeAtomic(certFile, certPem.toByteArray(Charsets.US_ASCII))
        return LocalTlsIdentity(certPem, keyPem, der, SyncProtocol.sha256Hex(der))
    }

    // ------------------------------------------------------------------
    // 配对密钥封装
    // ------------------------------------------------------------------

    fun hasPairKey(): Boolean = pairKeyFile.isFile

    fun wrapPairKey(masterKey: ByteArray, pairKey: ByteArray) {
        require(pairKey.size == 32) { "配对密钥长度必须是 32 字节" }
        val wrapKey = SyncProtocol.pairKeyWrapKey(masterKey)
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val ct = SyncProtocol.aesGcmEncrypt(wrapKey, nonce, pairKey)
        writeAtomic(pairKeyFile, Base64.getEncoder().encode(nonce + ct))
        runCatching { pairKeyFile.setReadable(false, false); pairKeyFile.setReadable(true, true) }
    }

    fun unwrapPairKey(masterKey: ByteArray): ByteArray? {
        if (!pairKeyFile.isFile) return null
        val blob = try {
            Base64.getDecoder().decode(pairKeyFile.readBytes())
        } catch (_: Exception) {
            return null
        }
        if (blob.size < 13) return null
        return try {
            SyncProtocol.aesGcmDecrypt(
                SyncProtocol.pairKeyWrapKey(masterKey),
                blob.copyOfRange(0, 12),
                blob.copyOfRange(12, blob.size),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun clearPairKey() {
        pairKeyFile.delete()
    }

    fun onMasterPasswordChanged(oldMasterKey: ByteArray, newMasterKey: ByteArray): Boolean {
        val pairKey = unwrapPairKey(oldMasterKey) ?: return false
        wrapPairKey(newMasterKey, pairKey)
        return true
    }

    fun rewrapPairKeyAfterRekey(oldMasterKey: ByteArray, newMasterKey: ByteArray): Boolean {
        if (!hasPairKey()) return true
        if (onMasterPasswordChanged(oldMasterKey, newMasterKey)) return true
        clearPairKey()
        return false
    }

    // ------------------------------------------------------------------
    // 同步游标
    // ------------------------------------------------------------------

    fun loadState(): SyncLocalState {
        val o = readJson(stateFile)
        fun str(k: String) = o[k]?.jsonPrimitive?.contentOrNullSafe() ?: ""
        fun int(k: String) = str(k).toIntOrNull() ?: 0
        val cold = o["cold_restore_pending"]?.jsonPrimitive?.booleanOrNull ?: false
        return SyncLocalState(str("last_sync_id"), int("last_sync_rev"),
            str("last_ip"), int("last_port"), cold)
    }

    fun saveState(state: SyncLocalState) {
        writeJson(stateFile, state.toJson())
    }

    fun markColdRestorePending() {
        val cur = loadState()
        saveState(cur.copy(lastSyncId = "", lastSyncRev = 0, coldRestorePending = true))
    }

    fun recordSynced(syncId: String, rev: Int, ip: String, port: Int) {
        saveState(SyncLocalState(syncId, rev, ip, port, false))
    }

    fun describe(): Map<String, String> = mapOf(
        "device_id" to ensureDeviceId(),
        "has_cert" to certFile.isFile.toString(),
        "has_pair_key" to hasPairKey().toString(),
        "paired" to peerDeviceId().isNotEmpty().toString(),
        "peer_device_id" to peerDeviceId(),
        "last_sync_id" to loadState().lastSyncId,
        "cold_restore_pending" to loadState().coldRestorePending.toString(),
    )

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private fun readJson(file: File): JsonObject =
        if (!file.isFile) JsonObject(emptyMap())
        else runCatching { json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject }
            .getOrElse { JsonObject(emptyMap()) }

    private fun writeJson(file: File, obj: JsonObject) {
        writeAtomic(file, obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        (file.parentFile ?: rootDir).mkdirs()
        val tmp = File(file.parentFile ?: rootDir, "${file.name}.${SyncProtocol.newUid().take(6)}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                val bak = File(file.parentFile ?: rootDir, "${file.name}.bak")
                if (file.isFile) file.renameTo(bak)
                if (tmp.renameTo(file)) {
                    bak.delete()
                } else {
                    if (bak.isFile) bak.renameTo(file)
                    FileOutputStream(file).use { out ->
                        out.write(bytes)
                        out.flush()
                        out.fd.sync()
                    }
                }
            }
        } finally {
            tmp.delete()
        }
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? =
        runCatching { content }.getOrNull()

    companion object {
        fun derFromPem(pem: String): ByteArray {
            val body = pem.lineSequence()
                .filter { !it.startsWith("-----") && it.isNotBlank() }
                .joinToString("")
            return Base64.getDecoder().decode(body)
        }

        fun pemFromDer(der: ByteArray, label: String): String {
            val b64 = Base64.getEncoder().encodeToString(der)
            val sb = StringBuilder()
            sb.append("-----BEGIN ").append(label).append("-----\n")
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + 64, b64.length)
                sb.append(b64, i, end).append('\n')
                i = end
            }
            sb.append("-----END ").append(label).append("-----\n")
            return sb.toString()
        }
    }
}

object SelfSignedCert {

    const val COMMON_NAME = "pwgraph-sync"
    private const val DAYS = 3650
    private val UTC_CUTOFF_2050 = Instant.parse("2050-01-01T00:00:00Z")

    fun create(): Triple<String, String, ByteArray> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val pair = kpg.generateKeyPair()
        val privateKey = pair.private

        val spki = pair.public.encoded
        val now = Instant.now()
        val notBefore = now.minusSeconds(86400)
        val notAfter = now.plusSeconds(DAYS * 86400L)

        val sigAlg = seq(oid("1.2.840.10045.4.3.2"))
        val name = seq(set(seq(oid("2.5.4.3"), utf8(COMMON_NAME))))
        val validity = seq(asn1Time(notBefore), asn1Time(notAfter))
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)

        val basicConstraints = seq(
            oid("2.5.29.19"),
            tlv(0x01, byteArrayOf(0xFF.toByte())),
            tlv(0x04, seq(tlv(0x01, byteArrayOf(0xFF.toByte())))),
        )

        val tbs = seq(
            tlv(0xA0, integer(BigInteger.valueOf(2))),
            integer(serial),
            sigAlg,
            name,
            validity,
            name,
            spki,
            tlv(0xA3, seq(basicConstraints)),
        )

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(tbs)
        val signature = sig.sign()

        val cert = seq(tbs, sigAlg, tlv(0x03, byteArrayOf(0x00) + signature))

        val keyPem = AndroidSyncState.pemFromDer(privateKey.encoded, "PRIVATE KEY")
        val certPem = AndroidSyncState.pemFromDer(cert, "CERTIFICATE")
        return Triple(certPem, keyPem, cert)
    }

    fun loadPrivateKey(keyPem: String): PrivateKey {
        val der = AndroidSyncState.derFromPem(keyPem)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(tag)
        out.write(length(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun length(n: Int): ByteArray {
        if (n < 0x80) return byteArrayOf(n.toByte())
        var v = n
        val bytes = mutableListOf<Int>()
        while (v > 0) { bytes.add(0, v and 0xFF); v = v shr 8 }
        return byteArrayOf((0x80 or bytes.size).toByte()) + bytes.map { it.toByte() }.toByteArray()
    }

    private fun seq(vararg parts: ByteArray): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return tlv(0x30, body.toByteArray())
    }

    private fun set(vararg parts: ByteArray): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return tlv(0x31, body.toByteArray())
    }

    private fun integer(v: BigInteger): ByteArray = tlv(0x02, v.toByteArray())

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split(".").map { it.toInt() }
        val out = java.io.ByteArrayOutputStream()
        out.write(parts[0] * 40 + parts[1])
        for (p in parts.drop(2)) {
            if (p < 128) {
                out.write(p)
            } else {
                val tmp = mutableListOf<Int>()
                var v = p
                tmp.add(v and 0x7F)
                v = v shr 7
                while (v > 0) { tmp.add((v and 0x7F) or 0x80); v = v shr 7 }
                for (b in tmp.reversed()) out.write(b)
            }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utf8(s: String): ByteArray = tlv(0x0C, s.toByteArray(Charsets.UTF_8))

    /** RFC 5280 §4.1.2.5: 2050 年前用 UTCTime(0x17)，2050 年及以后用 GeneralizedTime(0x18)。 */
    private fun asn1Time(t: Instant): ByteArray {
        val useGen = !t.isBefore(UTC_CUTOFF_2050)
        val pattern = if (useGen) "yyyyMMddHHmmss'Z'" else "yyMMddHHmmss'Z'"
        val tag = if (useGen) 0x18 else 0x17
        val text = DateTimeFormatter.ofPattern(pattern).withZone(ZoneOffset.UTC).format(t)
        return tlv(tag, text.toByteArray(Charsets.US_ASCII))
    }
}
