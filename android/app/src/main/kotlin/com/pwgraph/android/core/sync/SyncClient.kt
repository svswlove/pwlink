// 职责：安卓端的同步协议状态机——配对、解锁握手、四条路由分支、上传/裁决/下发/落盘/回执。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.KeyfileCrypto
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.VaultRepository
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64

data class QrPayload(
    val ips: List<String>,
    val port: Int,
    val pcCertSha256: String,
    val pairToken: String,
) {
    companion object {
        fun parse(text: String): QrPayload {
            val obj = try {
                kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject
                    ?: throw SyncRemoteException("bad_qr", "二维码内容不是 JSON 对象")
            } catch (e: SyncRemoteException) {
                throw e
            } catch (e: Exception) {
                throw SyncRemoteException("bad_qr", "二维码内容不是合法 JSON：${e.message}")
            }
            val ips = (obj["i"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
            val port = (obj["p"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val fpB64 = (obj["f"] as? JsonPrimitive)?.content ?: ""
            val token = (obj["t"] as? JsonPrimitive)?.content ?: ""
            if (port !in 1..65535 || fpB64.isEmpty()) {
                throw SyncRemoteException("bad_qr", "二维码里缺少端口或证书指纹")
            }
            val raw = try {
                base64UrlDecode(fpB64)
            } catch (e: Exception) {
                throw SyncRemoteException("bad_qr", "二维码证书指纹编码无效：${e.message}")
            }
            if (raw.size != 32) {
                throw SyncRemoteException("bad_qr", "二维码证书指纹长度无效")
            }
            return QrPayload(ips.ifEmpty { listOf("127.0.0.1") }, port, SyncProtocol.bytesToHex(raw), token)
        }

        private fun base64UrlDecode(s: String): ByteArray {
            var t = s.replace('-', '+').replace('_', '/')
            while (t.length % 4 != 0) t += "="
            return Base64.getDecoder().decode(t)
        }
    }
}

interface SyncCallbacks {
    fun onSasGenerated(sasCode: String, pcDeviceSummary: String) {}
    fun onStageChanged(stage: String, detail: String) {}
    fun onRequireNewMasterPassword(headerParams: Map<String, String>): String? = null
}

data class PairResult(val sas: String, val pcDeviceId: String, val endpoint: SyncEndpoint)

internal fun hasKfEntries(raw: String?): Boolean =
    KeyfileCrypto.parseEntries(raw).isNotEmpty()

internal fun kfCapabilityBlocked(hasKf: Boolean, pcCapabilities: List<String>): Boolean =
    hasKf && "kf_v2" !in pcCapabilities

data class SyncResult(
    val route: String,
    val syncId: String = "",
    val digest: String = "",
    val accounts: Int = 0,
    val conflicts: Int = 0,
    val biometricInvalidated: Boolean = false,
)

class SyncClient(
    private val repo: VaultRepository,
    private val state: AndroidSyncState,
    private val dbFile: File,
    private val snapshotDir: File,
    private val biometricEnrolledProvider: () -> Boolean = { false },
) {

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    private fun resetCancel() {
        cancelled = false
    }

    private fun checkCancelled() {
        if (cancelled) throw SyncRemoteException("cancelled", "已取消本次同步")
    }

    // ------------------------------------------------------------------
    // 配对
    // ------------------------------------------------------------------

    fun pair(qr: QrPayload, callbacks: SyncCallbacks,
             timeoutMs: Long = 120_000): PairResult {
        resetCancel()
        val masterKey = requireKey()
        try {
            return pairWithKey(qr, callbacks, masterKey, timeoutMs)
        } finally {
            masterKey.fill(0)
        }
    }

    private fun pairWithKey(qr: QrPayload, callbacks: SyncCallbacks,
                            masterKey: ByteArray, timeoutMs: Long): PairResult {
        val ident = state.ensureTlsIdentity()
        val ctx = SyncTls.buildContext(qr.pcCertSha256)

        val endpoint = pickEndpoint(qr, ctx)
        val http = SyncHttp(endpoint, ctx, connectTimeoutMs = 4000, readTimeoutMs = 15_000)

        val phoneEntropy = VaultCrypto.randomBytes(32)
        callbacks.onStageChanged("pairing", "正在向电脑申请配对")
        val hello = http.postJsonObject("/pair/hello", buildJsonObject {
            put("protocol_version", SyncProtocol.PROTOCOL_VERSION)
            put("phone_device_id", state.ensureDeviceId())
            put("phone_cert_pem", ident.certPem)
            put("pair_token", qr.pairToken)
            put("phone_entropy", SyncProtocol.bytesToHex(phoneEntropy))
        })
        val sas = hello["sas"]?.jsonPrimitive?.content ?: ""
        val serverEntropyHex = hello["server_entropy"]?.jsonPrimitive?.content ?: ""
        val pcDeviceId = hello["pc_device_id"]?.jsonPrimitive?.content ?: ""
        val helloCertPem = hello["pc_cert_pem"]?.jsonPrimitive?.content ?: ""
        if (helloCertPem.isNotEmpty()) {
            val pcDer = AndroidSyncState.derFromPem(helloCertPem)
            if (!SyncProtocol.sha256Hex(pcDer).equals(qr.pcCertSha256, ignoreCase = true)) {
                throw SyncRemoteException("pc_cert_mismatch", "电脑配对响应里的证书指纹与二维码不符")
            }
            val expectedSas = SyncProtocol.computeSas(pcDer, ident.certDer, qr.pairToken)
            if (!SyncProtocol.constantTimeEquals(
                    sas.toByteArray(Charsets.UTF_8), expectedSas.toByteArray(Charsets.UTF_8))
            ) {
                throw SyncRemoteException("sas_mismatch", "本地计算的 6 位配对码与电脑不一致")
            }
        }
        callbacks.onSasGenerated(sas, "电脑 ${pcDeviceId.take(8)}")

        val deadline = System.currentTimeMillis() + timeoutMs
        var approved = false
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val st = http.postJsonShortObject("/pair/status")
            if (st["rejected"]?.jsonPrimitive?.booleanOrNull == true) {
                throw SyncRemoteException("rejected", "电脑端拒绝了这次配对")
            }
            if (st["approved"]?.jsonPrimitive?.booleanOrNull == true) {
                approved = true
                break
            }
            Thread.sleep(150)
        }
        if (!approved) throw SyncRemoteException("pair_timeout", "电脑端迟迟没有核对配对码")

        callbacks.onStageChanged("pairing", "正在完成密钥交换")
        val finish = http.postJsonObject("/pair/finish", buildJsonObject {
            put("phone_device_id", state.ensureDeviceId())
        })
        val pcCertPem = finish["pc_cert_pem"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
            ?: helloCertPem.takeIf { it.isNotEmpty() }
            ?: runCatching { SyncTls.fetchPeerCertPem(endpoint.host, endpoint.port, ctx) }.getOrElse { "" }
        if (pcCertPem.isEmpty()) {
            throw SyncRemoteException("no_peer_cert", "没能取到电脑证书，重新扫一次码")
        }
        val pcCertSha = runCatching {
            SyncProtocol.sha256Hex(AndroidSyncState.derFromPem(pcCertPem))
        }.getOrElse { "" }
        if (!pcCertSha.equals(qr.pcCertSha256, ignoreCase = true)) {
            throw SyncRemoteException("pc_cert_mismatch", "取回的电脑证书指纹与二维码不符")
        }

        val pairKey = SyncProtocol.derivePairKey(
            phoneEntropy, SyncProtocol.hexToBytes(serverEntropyHex), qr.pairToken)
        try {
            state.wrapPairKey(masterKey, pairKey)
        } finally {
            pairKey.fill(0)
        }
        state.setPeer(pcDeviceId, pcCertPem)
        state.saveState(state.loadState().copy(
            lastIp = endpoint.host, lastPort = endpoint.port, coldRestorePending = false))
        callbacks.onStageChanged("paired", "配对完成")
        return PairResult(sas, pcDeviceId, endpoint)
    }

    // ------------------------------------------------------------------
    // 同步
    // ------------------------------------------------------------------

    fun sync(callbacks: SyncCallbacks, maxWaitMs: Long = 180_000,
             endpoints: List<SyncEndpoint>? = null): SyncResult {
        resetCancel()
        val masterKey = requireKey()
        var pairKeyRef: ByteArray? = null
        try {
            val pairKey = state.unwrapPairKey(masterKey)
                ?: throw SyncRemoteException("no_pair_key", "本机配对密钥解不开，重新配对一次")
            pairKeyRef = pairKey
            return syncWithKeys(callbacks, masterKey, pairKey, maxWaitMs, endpoints)
        } finally {
            masterKey.fill(0)
            pairKeyRef?.fill(0)
        }
    }

    private fun syncWithKeys(callbacks: SyncCallbacks, masterKey: ByteArray, pairKey: ByteArray,
                             maxWaitMs: Long, endpoints: List<SyncEndpoint>?): SyncResult {
        val peerSha = state.peerCertSha256()
            ?: throw SyncRemoteException("not_paired", "还没有配对过电脑")
        val ident = state.ensureTlsIdentity()
        val ctx = SyncTls.buildContext(peerSha, ident.certPem, ident.keyPem)

        val candidates = candidatesFor(endpoints)
        var lastErr: Throwable? = null
        for ((idx, ep) in candidates.withIndex()) {
            checkCancelled()
            if (candidates.size > 1) {
                callbacks.onStageChanged("connecting",
                    "正在连接 ${ep.host}:${ep.port}" + if (idx > 0) "（第 ${idx + 1} 个地址）" else "")
            }
            try {
                val res = syncAt(ep, ctx, callbacks, masterKey, pairKey, ident, peerSha, maxWaitMs)
                runCatching {
                    state.saveState(state.loadState().copy(lastIp = ep.host, lastPort = ep.port))
                }
                return res
            } catch (e: ConnectFailure) {
                lastErr = e.cause ?: e
            }
        }
        throw (lastErr as? Exception)
            ?: SyncRemoteException("unreachable", "电脑的每个地址都连不上")
    }

    private class ConnectFailure(cause: Throwable?) :
        Exception(cause?.message ?: "连接失败", cause)

    private fun candidatesFor(endpoints: List<SyncEndpoint>?): List<SyncEndpoint> {
        val out = mutableListOf<SyncEndpoint>()
        val last = state.loadState()
        if (last.lastIp.isNotEmpty() && last.lastPort > 0) {
            out.add(SyncEndpoint(last.lastIp, last.lastPort))
        }
        endpoints?.forEach { ep ->
            if (out.none { it.host == ep.host && it.port == ep.port }) out.add(ep)
        }
        if (out.isEmpty()) throw SyncRemoteException("unknown_endpoint", "不知道电脑在哪，先扫一次码")
        return out
    }

    private fun syncAt(ep: SyncEndpoint, ctx: javax.net.ssl.SSLContext,
                       callbacks: SyncCallbacks, masterKey: ByteArray, pairKey: ByteArray,
                       ident: LocalTlsIdentity, peerSha: String, maxWaitMs: Long): SyncResult {
        val http = SyncHttp(ep, ctx)

        callbacks.onStageChanged("handshake", "正在与电脑建立加密连接")
        val noncePhone = SyncProtocol.newNonce()
        val hello = try {
            http.postJsonObject("/sync/hello", buildJsonObject {
                put("nonce_phone", noncePhone)
            })
        } catch (e: java.io.IOException) {
            throw ConnectFailure(e)
        } catch (e: javax.net.ssl.SSLException) {
            throw ConnectFailure(e)
        }
        val noncePc = hello["nonce_pc"]?.jsonPrimitive?.content ?: ""
        val pcSha = hello["pc_cert_sha256"]?.jsonPrimitive?.content ?: peerSha
        if (!pcSha.equals(peerSha, ignoreCase = true)) {
            throw SyncRemoteException("pc_cert_mismatch", "电脑握手返回的证书指纹与配对记录不符")
        }

        val myVault = localVaultIdentity(masterKey)
        val sessionCtx = SyncProtocol.sessionCtx(pcSha, ident.certSha256, noncePc, noncePhone)
        val auth = http.postJsonObject("/sync/auth", buildJsonObject {
            put("mac", SyncProtocol.unlockMac(pairKey, sessionCtx, myVault.vaultId))
            put("epoch_mac", SyncProtocol.epochMac(masterKey, sessionCtx, myVault.vaultId,
                myVault.keyEpoch, myVault.keyId))
            put("state", buildJsonObject {
                put("protocol_version", SyncProtocol.PROTOCOL_VERSION)
                put("vault_id", myVault.vaultId)
                put("key_epoch", myVault.keyEpoch)
                put("key_id", myVault.keyId)
                put("vault_rev", myVault.vaultRev)
                put("digest", myVault.digest)
                put("last_sync_id", state.loadState().lastSyncId)
                put("is_empty", myVault.isEmpty)
                put("container", buildJsonObject {
                    put("salt", myVault.salt)
                    put("kdf_n", myVault.kdfN)
                    put("check", myVault.check)
                })
                put("capabilities", buildJsonArray { add("kf_v2") })
                put("has_kf", myVault.hasKf)
            })
        })
        val pcVaultId = (auth["pc_state"] as? JsonObject)
            ?.get("vault_id")?.jsonPrimitive?.content ?: ""
        val wantPcMac = SyncProtocol.unlockMac(pairKey, sessionCtx, pcVaultId)
        val gotPcMac = auth["mac_pc"]?.jsonPrimitive?.content ?: ""
        if (!SyncProtocol.constantTimeEquals(
                gotPcMac.toByteArray(Charsets.UTF_8), wantPcMac.toByteArray(Charsets.UTF_8))
        ) {
            throw SyncRemoteException("auth_failed", "电脑的解锁证明不匹配，可能连到了伪装的服务")
        }

        val pcCaps = ((auth["pc_state"] as? JsonObject)?.get("capabilities") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
        if (kfCapabilityBlocked(myVault.hasKf, pcCaps)) {
            throw SyncRemoteException(
                "peer_too_old", "电脑端版本过旧，不支持新版救援密钥，请先升级电脑端再同步")
        }

        var route = auth["route"]?.jsonPrimitive?.content ?: ""
        when (route) {
            "in_sync" -> {
                callbacks.onStageChanged("done", "两端已经一致")
                return SyncResult("in_sync", accounts = myVault.accounts)
            }
            "key_generation_decision_required", "cross_vault_decision_required" -> {
                callbacks.onStageChanged("waiting_decision",
                    if (route == "key_generation_decision_required") "两端主密码不在同一代"
                    else "两端不是同一个密码库")
                route = awaitDecision(http, maxWaitMs)
            }
            "commit_pending" -> {
                callbacks.onStageChanged("apply", "手机已落盘，补交回执")
                return ackOnly(http, callbacks, myVault.digest, myVault.accounts)
            }
            "resend_staged" -> {
                callbacks.onStageChanged("download", "重发上次没送到的暂存包")
                return downloadApplyAck(http, callbacks, masterKey, null)
            }
            "init_from_pc" -> {
                callbacks.onStageChanged("download", "手机是空库，接收电脑主库")
                return initWithPc(http, callbacks, masterKey)
            }
        }

        callbacks.onStageChanged("upload", "上传本机数据")
        var plan = http.postJsonObject("/sync/upload", myVault.snapshot)
        if ((plan["route"] as? JsonPrimitive)?.content == "conflict") {
            val count = (plan["conflicts"] as? JsonArray)?.size ?: 0
            callbacks.onStageChanged("waiting_conflicts", "$count 条冲突待裁决")
            plan = awaitChoices(http, callbacks, maxWaitMs)
        }

        val meta = SyncPlanMeta.from(plan)
        callbacks.onStageChanged("download", "接收合并结果")
        return downloadApplyAck(http, callbacks, masterKey, meta)
    }

    // ------------------------------------------------------------------
    // 分支实现
    // ------------------------------------------------------------------

    private fun awaitDecision(http: SyncHttp, maxWaitMs: Long): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val st = http.postJsonShortObject("/sync/pending")
            val decision = st["decision"]
            if (decision == null || decision is JsonNull) {
                return st["route"]?.jsonPrimitive?.content ?: "merge"
            }
            Thread.sleep(200)
        }
        throw SyncRemoteException("pc_timeout", "电脑端迟迟没有做出裁决")
    }

    private fun awaitChoices(http: SyncHttp, callbacks: SyncCallbacks,
                             maxWaitMs: Long): JsonObject {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val st = http.postJsonShortObject("/sync/pending")
            val choices = st["choices"] as? JsonObject
            if (choices != null && choices.isNotEmpty()) {
                callbacks.onStageChanged("apply", "裁决已下，正在生成合并结果")
                return http.postJsonObject("/sync/resolve", buildJsonObject { put("choices", choices) })
            }
            Thread.sleep(200)
        }
        throw SyncRemoteException("pc_timeout", "电脑端迟迟没有完成冲突裁决")
    }

    private fun initWithPc(http: SyncHttp, callbacks: SyncCallbacks,
                           masterKey: ByteArray): SyncResult {
        val blob = http.getBytes("/sync/init_container", readTimeout = 60_000)
        val header = containerHeader(blob)
        val password = callbacks.onRequireNewMasterPassword(header)
            ?: throw SyncRemoteException("cancelled", "用户取消了首次接管")
        val newKey = deriveKeyOrFail(header, password)
        if (!newKey.contentEquals(masterKey) && state.hasPairKey() && state.unwrapPairKey(masterKey) == null) {
            newKey.fill(0)
            throw SyncRemoteException("rekey_failed", "本地配对密钥已失效，请重新扫码配对")
        }
        val bioEnrolledBefore = biometricEnrolledProvider()
        val outcome = SyncApply.install(repo, dbFile, blob, "", newKey, snapshotDir)
        if (!newKey.contentEquals(masterKey) && !state.rewrapPairKeyAfterRekey(masterKey, newKey)) {
            newKey.fill(0)
            throw SyncRemoteException("rekey_failed", "同步配对已失效，下次同步需重新扫码")
        }
        newKey.fill(0)
        val target = stagedMeta(http)?.get("target_sync_id")?.jsonPrimitive?.content ?: ""
        return ackAndRecord(http, callbacks, target, outcome.digest,
            doneDetail = "已接管电脑主库", biometricInvalidated = outcome.keyChanged && bioEnrolledBefore)
    }

    private fun ackOnly(http: SyncHttp, callbacks: SyncCallbacks,
                        appliedDigest: String, accounts: Int): SyncResult {
        val target = stagedMeta(http)?.get("target_sync_id")?.jsonPrimitive?.content ?: ""
        return ackAndRecord(http, callbacks, target, appliedDigest,
            doneDetail = "同步完成", accountsOverride = accounts)
    }

    private fun downloadApplyAck(http: SyncHttp, callbacks: SyncCallbacks,
                                 masterKey: ByteArray, knownMeta: SyncPlanMeta?): SyncResult {
        val meta = knownMeta ?: SyncPlanMeta.from(stagedMeta(http) ?: JsonObject(emptyMap()))
        callbacks.onStageChanged("download", "下载合并结果")
        val blob = http.getBytes("/sync/container", readTimeout = 60_000)
        val gotSha = SyncProtocol.sha256Hex(blob)
        if (meta.containerSha256.isNotEmpty() && gotSha != meta.containerSha256) {
            throw SyncRemoteException("container_corrupt", "下载到的容器与声明的哈希不一致")
        }

        var newKey = masterKey
        var derivedOwned = false
        if (meta.requirePeerRekey) {
            val header = containerHeader(blob)
            var attempts = 0
            while (true) {
                val password = callbacks.onRequireNewMasterPassword(header)
                    ?: throw SyncRemoteException("cancelled", "用户取消了输入新主密码")
                attempts++
                val derived = try {
                    deriveKeyOrFail(header, password)
                } catch (_: Exception) {
                    if (attempts >= 3) throw SyncRemoteException("bad_password", "新主密码试了三次都没对上")
                    continue
                }
                newKey = derived
                derivedOwned = true
                break
            }
        }

        try {
            // 换钥落盘前先确认当前 pair_key 能用旧主密钥解开，避免先换掉库再因 rekey 失败把两端卡死
            if (!newKey.contentEquals(masterKey) && state.hasPairKey() && state.unwrapPairKey(masterKey) == null) {
                throw SyncRemoteException("rekey_failed", "本地配对密钥已失效，下次同步需重新扫码")
            }
            callbacks.onStageChanged("apply", "校验并落盘")
            val bioEnrolledBefore = biometricEnrolledProvider()
            val outcome = SyncApply.install(repo, dbFile, blob, meta.expectedDigest, newKey, snapshotDir)
            if (!newKey.contentEquals(masterKey) && !state.rewrapPairKeyAfterRekey(masterKey, newKey)) {
                throw SyncRemoteException("rekey_failed", "同步配对已失效，下次同步需重新扫码")
            }
            return ackAndRecord(http, callbacks, meta.targetSyncId, outcome.digest,
                doneDetail = "同步完成", biometricInvalidated = outcome.keyChanged && bioEnrolledBefore,
                recordBeforeAck = true)
        } finally {
            if (derivedOwned) newKey.fill(0)
        }
    }

    private fun ackAndRecord(
        http: SyncHttp,
        callbacks: SyncCallbacks,
        targetSyncId: String,
        appliedDigest: String,
        doneDetail: String,
        biometricInvalidated: Boolean = false,
        accountsOverride: Int? = null,
        recordBeforeAck: Boolean = false,
    ): SyncResult {
        val cur = state.loadState()
        if (recordBeforeAck) {
            state.recordSynced(targetSyncId, 0, cur.lastIp, cur.lastPort)
        }
        callbacks.onStageChanged("ack", "回执给电脑")
        val res = http.postJsonObject("/sync/ack", buildJsonObject {
            put("target_sync_id", targetSyncId)
            put("applied_digest", appliedDigest)
        })
        val finalSyncId = res["sync_id"]?.jsonPrimitive?.content ?: targetSyncId
        if (!recordBeforeAck || finalSyncId != targetSyncId) {
            state.recordSynced(finalSyncId, 0, cur.lastIp, cur.lastPort)
        }
        callbacks.onStageChanged("done", doneDetail)
        val count = accountsOverride ?: repo.inspectSession { s -> count(s) }
        return SyncResult("done", syncId = finalSyncId, digest = appliedDigest,
            accounts = count, biometricInvalidated = biometricInvalidated)
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private data class LocalVault(
        val vaultId: String, val keyEpoch: String, val keyId: String, val vaultRev: Int,
        val digest: String, val isEmpty: Boolean, val accounts: Int,
        val salt: String, val kdfN: String, val check: String, val hasKf: Boolean,
        val snapshot: JsonObject,
    )

    private fun localVaultIdentity(key: ByteArray): LocalVault = repo.inspectSession { s ->
        val (snapshot, view) = SyncSnapshot.buildWithView(s, key)
        fun meta(name: String): String =
            s.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: ""
        LocalVault(
            vaultId = view.vaultId.ifEmpty { meta("vault_id") },
            keyEpoch = view.keyEpoch.ifEmpty { meta("key_epoch").ifEmpty { "1" } },
            keyId = view.keyId.ifEmpty { meta("key_id") },
            vaultRev = view.vaultRev,
            digest = SyncProtocol.logicalDigest(view),
            isEmpty = view.accounts.isEmpty() && view.identities.isEmpty() &&
                view.links.isEmpty() && view.categories.isEmpty(),
            accounts = view.accounts.size,
            salt = meta("salt"),
            kdfN = meta("kdf_n"),
            check = meta("check"),
            hasKf = hasKfEntries(meta("kf_entries")),
            snapshot = snapshot,
        )
    }

    private fun stagedMeta(http: SyncHttp): JsonObject? =
        http.postJsonShortObject("/sync/pending")["staged"] as? JsonObject

    private fun pickEndpoint(qr: QrPayload, ctx: javax.net.ssl.SSLContext): SyncEndpoint {
        val hosts = qr.ips.ifEmpty { listOf("127.0.0.1") }
        return SyncProbe.findFirstReachable(hosts, qr.port, ctx)
            ?: SyncEndpoint(hosts.first(), qr.port)
    }

    private fun containerHeader(blob: ByteArray): Map<String, String> =
        VaultCrypto.parsePwv1Bytes(blob).headerMeta.filterKeys {
            it == "salt" || it == "kdf_n" || it == "check"
        }

    private fun deriveKeyOrFail(header: Map<String, String>, password: String): ByteArray {
        val salt = header["salt"] ?: throw SyncRemoteException("bad_header", "容器头缺少 salt")
        val check = header["check"] ?: throw SyncRemoteException("bad_header", "容器头缺少 check")
        val n = VaultCrypto.parseKdfN(header["kdf_n"])
        for (cand in VaultCrypto.unlockCandidates(password)) {
            val key = VaultCrypto.deriveKey(cand, salt, n)
            if (runCatching { VaultCrypto.decryptField(key, check) }.getOrNull() == "vault-ok") {
                return key
            }
            key.fill(0)
        }
        throw SyncRemoteException("bad_password", "这个密码打不开容器的校验串")
    }

    private fun requireKey(): ByteArray =
        repo.currentKeyCopy() ?: throw SyncRemoteException("locked", "本机密码库处于锁定状态")

    private fun count(session: com.pwgraph.android.core.storage.SqlSession): Int =
        session.queryOne("SELECT COUNT(*) AS c FROM accounts")?.getInt("c") ?: 0
}
