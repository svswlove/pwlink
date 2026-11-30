// 职责：pwgraph 安卓端的「库外端侧状态」——本机标识、长期自签证书、封装配对密钥、
//      同步游标与冷备标记。与加密库文件物理隔离，绝不随库下发，也绝不进导出包。
// 设计初心：这几样东西一样都不能进加密库：整库下发会把手机身份覆盖成电脑的；导出备份一旦
//          带上配对密钥与私钥，等于把配对关系送人。证书自己用 JCE + 手写 DER 签，
//          不引 BouncyCastle——省一个依赖，也避开「addProvider 覆盖系统 BC」那个坑。
// 数据源与口径：全部落在应用私有目录；密钥派生与封装标签以桌面 sync_protocol.py / sync_state.py 为准。
// 上下游调用关系：被 M5-B 的传输层与落盘层调用；依赖 core/sync/SyncProtocol.kt 的 HKDF 与 AES-GCM。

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

/** 本机长期身份（证书 + 私钥）。私钥只在应用私有目录，不进日志、不进任何报文。 */
data class LocalTlsIdentity(
    val certPem: String,
    val keyPem: String,
    val certDer: ByteArray,
    val certSha256: String,
)

/** 同步游标。`coldRestorePending` 为真时，下一次同步强制走无基线全量对照。 */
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
            SyncProtocol.sha256Hex(AndroidSyncState.derFromPem(pem))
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
                // 文件坏了就重签一张：配对关系会失效，但比带着坏证书跑强
            }
        }
        rootDir.mkdirs()
        val (certPem, keyPem, der) = SelfSignedCert.create()
        keyFile.writeText(keyPem, Charsets.US_ASCII)
        runCatching { keyFile.setReadable(false, false); keyFile.setReadable(true, true) }
        certFile.writeText(certPem, Charsets.US_ASCII)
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
        rootDir.mkdirs()
        pairKeyFile.writeBytes(Base64.getEncoder().encode(nonce + ct))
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
            null // 主密码换过却没走出联动，封装就解不开了——这正是要暴露的状态
        }
    }

    fun clearPairKey() {
        pairKeyFile.delete()
    }

    /**
     * 改主密码联动：用新主密钥重封装配对密钥。
     *
     * 顺序是「先解出、再写新」；解不出就说明旧封装已经失效，这时直接返回 false，
     * 让上层提示重新配对，而不是静默留下一个打不开的封装文件。
     * 生物识别绑定由调用方在校验后作废（Keystore 里那把钥匙与新主密钥无关，必须重绑）。
     */
    fun onMasterPasswordChanged(oldMasterKey: ByteArray, newMasterKey: ByteArray): Boolean {
        val pairKey = unwrapPairKey(oldMasterKey) ?: return false
        wrapPairKey(newMasterKey, pairKey)
        return true
    }

    /**
     * 本地换钥匙后的统一联动：重封库外配对密钥；旧封装已解不开就清掉。
     *
     * 留一个打不开的 pair_key.enc 只会让下一次同步报「本机配对密钥解不开」这种含糊错误，
     * 不如当场清掉并返回 false，由调用方明确提示「下次同步需重新扫码」。
     * 未配对（没有 pair_key.enc）直接当真：不产生空文件，也不打扰用户。
     */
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

    /** 导入冷备成功后调用：保留配对关系，但强制下一次同步走无基线全量对照。 */
    fun markColdRestorePending() {
        val cur = loadState()
        saveState(cur.copy(lastSyncId = "", lastSyncRev = 0, coldRestorePending = true))
    }

    /** 同步成功后调用：清掉冷备标记并推进游标。 */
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
        rootDir.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(obj.toString(), Charsets.UTF_8)
                tmp.delete()
            }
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

/**
 * 自签 X.509 证书（ECDSA P-256 + SHA256）。手写 DER 编码，不依赖 BouncyCastle。
 *
 * 为什么不用 bcpkix：安卓系统自带一个老版本 BC，应用再 `Security.addProvider` 会覆盖它，
 * 影响整机进程里其他加密调用。这点活量不值得冒那个风险。
 */
object SelfSignedCert {

    const val COMMON_NAME = "pwgraph-sync"
    private const val DAYS = 3650

    fun create(): Triple<String, String, ByteArray> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val pair = kpg.generateKeyPair()
        val privateKey = pair.private

        val spki = pair.public.encoded          // 已经是 DER 的 SubjectPublicKeyInfo
        val now = Instant.now()
        val notBefore = now.minusSeconds(86400)
        val notAfter = now.plusSeconds(DAYS * 86400L)

        val sigAlg = seq(oid("1.2.840.10045.4.3.2"))   // ecdsa-with-SHA256

        val name = seq(set(seq(oid("2.5.4.3"), utf8(COMMON_NAME))))
        val validity = seq(utcTime(notBefore), utcTime(notAfter))
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)

        val basicConstraints = seq(
            oid("2.5.29.19"),
            tlv(0x01, byteArrayOf(0xFF.toByte())),      // critical = TRUE
            tlv(0x04, seq(tlv(0x01, byteArrayOf(0xFF.toByte())))),  // extnValue: SEQUENCE{ cA TRUE }
        )

        val tbs = seq(
            tlv(0xA0, integer(BigInteger.valueOf(2))),   // version v3
            integer(serial),
            sigAlg,
            name,
            validity,
            name,
            spki,
            tlv(0xA3, seq(basicConstraints)),            // extensions [3] EXPLICIT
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

    // ---- 极简 DER 编码器：只够编证书用 ----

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

    private fun utcTime(t: Instant): ByteArray {
        val text = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
            .withZone(ZoneOffset.UTC).format(t)
        return tlv(0x17, text.toByteArray(Charsets.US_ASCII))
    }
}
