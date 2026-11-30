// 职责：安卓端的同步协议状态机——配对、解锁握手、四条路由分支、上传/裁决/下发/落盘/回执。
// 设计初心：把「需要人参与」的三个点抽成回调（核对码、阶段变化、跨世代要新密码），
//          其余全部自动。回调之外不弹任何东西，这样同一份代码既能给 Compose 页面用，
//          也能给 JVM 集成测试用桩函数驱动。
//          明文快照只在内存里活一次，既不落盘也不进日志。
// 数据源与口径：与桌面 sync_protocol.py / sync_server.py 的每一处判定对齐；
//              超时策略：建连 3–4 秒（多地址快切），普通请求 20 秒，人工裁决靠轮询等。
// 上下游调用关系：被 M5-C 的 Compose 页面与 SyncIntegrationTest 调用；
//                落盘交给 SyncApply，证书交给 SyncTls，快照交给 SyncSnapshot。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.KeyfileCrypto
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.VaultRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64

/** 二维码扫到的东西。格式：{"i":["ip"],"p":port,"f":"base64url 指纹","t":"配对码"} */
data class QrPayload(
    val ips: List<String>,
    val port: Int,
    val pcCertSha256: String,
    val pairToken: String,
) {
    companion object {
        fun parse(text: String): QrPayload {
            val obj = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw SyncRemoteException("bad_qr", "二维码内容不是合法 JSON：${e.message}")
            }
            val ips = (obj["i"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
            val port = (obj["p"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val fpB64 = (obj["f"] as? JsonPrimitive)?.content ?: ""
            val token = (obj["t"] as? JsonPrimitive)?.content ?: ""
            if (port <= 0 || fpB64.isEmpty()) {
                throw SyncRemoteException("bad_qr", "二维码里缺少端口或证书指纹")
            }
            val raw = base64UrlDecode(fpB64)
            val sha = raw.joinToString("") { "%02x".format(it) }
            return QrPayload(ips.ifEmpty { listOf("127.0.0.1") }, port, sha, token)
        }

        private fun base64UrlDecode(s: String): ByteArray {
            var t = s.replace('-', '+').replace('_', '/')
            while (t.length % 4 != 0) t += "="
            return Base64.getDecoder().decode(t)
        }
    }
}

/** 需要人参与的三处，页面与测试桩各自实现。 */
interface SyncCallbacks {
    /** 手机屏幕上的 6 位数字；电脑端要核对同一串。 */
    fun onSasGenerated(sasCode: String, pcDeviceSummary: String) {}

    /** 阶段变化，供界面画进度条。 */
    fun onStageChanged(stage: String, detail: String) {}

    /**
     * 跨世代且电脑密码胜出：需要用户在手机上输入电脑的新主密码。
     * 返回 null 表示用户取消——此时本地零改动，同步中止。
     */
    fun onRequireNewMasterPassword(headerParams: Map<String, String>): String? = null
}

data class PairResult(val sas: String, val pcDeviceId: String, val endpoint: SyncEndpoint)

/**
 * 本机是否登记了新版救援密钥：解析后条目数 > 0。
 * 字符串 "[]"、空串、坏 JSON 都必须判假——拿原文非空当「有清单」会让旧电脑被无故拦住。
 */
internal fun hasKfEntries(raw: String?): Boolean =
    KeyfileCrypto.parseEntries(raw).isNotEmpty()

/**
 * 单向能力位护栏：本机有清单，而电脑没声明 kf_v2 → 中止同步。
 * 旧电脑会用不含 kf_entries 的容器直接覆盖手机，把清单静默抹掉；宁可不同步也不允许这种损坏。
 */
internal fun kfCapabilityBlocked(hasKf: Boolean, pcCapabilities: List<String>): Boolean =
    hasKf && "kf_v2" !in pcCapabilities

data class SyncResult(
    val route: String,
    val syncId: String = "",
    val digest: String = "",
    val accounts: Int = 0,
    val conflicts: Int = 0,
    /**
     * 本次落盘把库换成了新钥匙（salt/key_epoch 变）且本机原本有指纹/PIN 绑定：
     * Keystore 里那条旧包装已解不开新库，调用方必须清掉绑定并提示重新开启。
     */
    val biometricInvalidated: Boolean = false,
)

class SyncClient(
    private val repo: VaultRepository,
    private val state: AndroidSyncState,
    private val dbFile: File,
    private val snapshotDir: File,
    /** 本机当前是否有生物识别或 PIN 绑定；由界面注入，核心层不碰 Keystore。 */
    private val biometricEnrolledProvider: () -> Boolean = { false },
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 随时可取消。轮询总时长不设死限，但每一次等待都要能被用户或界面打断——
     * 否则 Wi-Fi 静默断了，界面会一直卡在「等待电脑裁决」上。
     */
    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    /** 一次取消不能把这个实例永久废掉：重新发起时先复位。 */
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
            // 主密钥是 currentKeyCopy() 的副本，用完立即抹掉，不等 GC
            masterKey.fill(0)
        }
    }

    private fun pairWithKey(qr: QrPayload, callbacks: SyncCallbacks,
                            masterKey: ByteArray, timeoutMs: Long): PairResult {
        val ident = state.ensureTlsIdentity()
        val ctx = SyncTls.buildContext(qr.pcCertSha256)          // 配对是单向 TLS

        val endpoint = pickEndpoint(qr, ctx)
        val http = SyncHttp(endpoint, ctx, connectTimeoutMs = 4000, readTimeoutMs = 15_000)

        val phoneEntropy = VaultCrypto.randomBytes(32)
        callbacks.onStageChanged("pairing", "正在向电脑申请配对")
        val helloRaw = http.postJson("/pair/hello", buildJsonObject {
            put("protocol_version", SyncProtocol.PROTOCOL_VERSION)
            put("phone_device_id", state.ensureDeviceId())
            put("phone_cert_pem", ident.certPem)
            put("pair_token", qr.pairToken)
            put("phone_entropy", phoneEntropy.joinToString("") { "%02x".format(it) })
        }.toString().toByteArray())
        val hello = json.parseToJsonElement(helloRaw.toString(Charsets.UTF_8)).jsonObject
        val sas = hello["sas"]?.jsonPrimitive?.content ?: ""
        val serverEntropyHex = hello["server_entropy"]?.jsonPrimitive?.content ?: ""
        val pcDeviceId = hello["pc_device_id"]?.jsonPrimitive?.content ?: ""
        callbacks.onSasGenerated(sas, "电脑 ${pcDeviceId.take(8)}")

        // 等电脑端的人核对完这 6 位数字；超时就是配对失败，不留半截状态
        val deadline = System.currentTimeMillis() + timeoutMs
        var approved = false
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val st = json.parseToJsonElement(
                http.postJsonShort("/pair/status").toString(Charsets.UTF_8)).jsonObject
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
        http.postJson("/pair/finish", "{}".toByteArray())
        val pairKey = SyncProtocol.derivePairKey(
            phoneEntropy, hexToBytes(serverEntropyHex), qr.pairToken)
        state.wrapPairKey(masterKey, pairKey)
        // 把电脑证书存下来：以后 mTLS 只信任这一张
        val pcCertPem = runCatching {
            SyncTls.fetchPeerCertPem(endpoint.host, endpoint.port, ctx)
        }.getOrElse { "" }
        if (pcCertPem.isEmpty()) {
            throw SyncRemoteException("no_peer_cert", "没能取到电脑证书，重新扫一次码")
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

    /**
     * 按「候选地址」依次试连：直连上次成功地址 → mDNS 发现的地址 → 手动／USB。
     * 某一个连不上就换下一个；已经连上（握手完成）之后的错误不再换地址——
     * 那时候问题不在网络，换地址只会把真错误掩盖掉。
     */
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
            // 两个密钥都是内存里的副本：无论成功失败，退出前都抹掉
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
                // 记住这次真正用上的地址：靠 mDNS 找回来的场景下，记忆里的旧地址多半已经失效，
                // 不刷新的话每轮同步都要先白连一次。
                runCatching {
                    state.saveState(state.loadState().copy(lastIp = ep.host, lastPort = ep.port))
                }
                return res
            } catch (e: ConnectFailure) {
                lastErr = e.cause ?: e          // 只是连不上，换下一个地址
            }
        }
        throw (lastErr as? Exception)
            ?: SyncRemoteException("unreachable", "电脑的每个地址都连不上")
    }

    /** 连不上（建连/握手阶段的错误）——只有这一类才值得换地址重试。 */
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
            json.parseToJsonElement(
                http.postJson("/sync/hello", buildJsonObject {
                    put("nonce_phone", noncePhone)
                }.toString().toByteArray()).toString(Charsets.UTF_8)).jsonObject
        } catch (e: java.io.IOException) {
            throw ConnectFailure(e)            // 建连/握手失败：换下一个候选地址
        } catch (e: javax.net.ssl.SSLException) {
            throw ConnectFailure(e)
        }
        val noncePc = hello["nonce_pc"]?.jsonPrimitive?.content ?: ""
        val pcSha = hello["pc_cert_sha256"]?.jsonPrimitive?.content ?: peerSha

        val myVault = localVaultIdentity()
        val sessionCtx = SyncProtocol.sessionCtx(pcSha, ident.certSha256, noncePc, noncePhone)
        val authRaw = http.postJson("/sync/auth", buildJsonObject {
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
                // 能力位：声明本端认识新版救援密钥清单 kf_entries。旧端没有这一项，
                // 电脑端会因此拦下同步，而不是让旧端把明文头里的清单静默抹掉。
                put("capabilities", buildJsonArray { add("kf_v2") })
                // 本库是否登记了救援密钥：只报「有没有」，清单本身不上网（它就在明文头里）
                put("has_kf", myVault.hasKf)
            })
        }.toString().toByteArray())
        val auth = json.parseToJsonElement(authRaw.toString(Charsets.UTF_8)).jsonObject
        // 电脑也要证明它有同一把配对密钥（防伪装服务端）
        val pcVaultId = (auth["pc_state"] as? JsonObject)
            ?.get("vault_id")?.jsonPrimitive?.content ?: ""
        val wantPcMac = SyncProtocol.unlockMac(pairKey, sessionCtx, pcVaultId)
        val gotPcMac = auth["mac_pc"]?.jsonPrimitive?.content ?: ""
        if (gotPcMac != wantPcMac) {
            throw SyncRemoteException("auth_failed", "电脑的解锁证明不匹配，可能连到了伪装的服务")
        }

        // 单向护栏：旧电脑（1.3.1 及之前）没有能力位校验，它会拿不含 kf_entries 的容器
        // 直接覆盖手机，把救援密钥清单静默抹掉。本机有清单、对端却不认识 → 宁可不让他同步。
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
            "key_generation_decision_required" -> {
                callbacks.onStageChanged("waiting_decision", "两端主密码不在同一代")
                route = awaitDecision(http, maxWaitMs)
            }
            "cross_vault_decision_required" -> {
                callbacks.onStageChanged("waiting_decision", "两端不是同一个密码库")
                route = awaitDecision(http, maxWaitMs)
            }
            "commit_pending" -> {
                callbacks.onStageChanged("apply", "手机已落盘，补交回执")
                return ackOnly(http, callbacks)
            }
            "resend_staged" -> {
                callbacks.onStageChanged("download", "重发上次没送到的暂存包")
                return downloadApplyAck(http, callbacks, masterKey, null, maxWaitMs)
            }
            "init_from_pc" -> {
                callbacks.onStageChanged("download", "手机是空库，接收电脑主库")
                return initWithPc(http, callbacks, masterKey, maxWaitMs)
            }
        }

        callbacks.onStageChanged("upload", "上传本机数据")
        val snapshot = repo.inspectSession { s -> SyncSnapshot.buildFrom(s, masterKey) }
        var plan = json.parseToJsonElement(
            http.postJson("/sync/upload", snapshot.toString().toByteArray())
                .toString(Charsets.UTF_8)).jsonObject

        if ((plan["route"] as? JsonPrimitive)?.content == "conflict") {
            val count = (plan["conflicts"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0
            callbacks.onStageChanged("waiting_conflicts", "$count 条冲突待裁决")
            plan = awaitChoices(http, callbacks, maxWaitMs)
        }

        val meta = SyncPlanMeta.from(plan)
        callbacks.onStageChanged("download", "接收合并结果")
        return downloadApplyAck(http, callbacks, masterKey, meta, maxWaitMs)
    }

    // ------------------------------------------------------------------
    // 分支实现
    // ------------------------------------------------------------------

    private fun awaitDecision(http: SyncHttp, maxWaitMs: Long): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val st = json.parseToJsonElement(
                http.postJsonShort("/sync/pending").toString(Charsets.UTF_8)).jsonObject
            val decision = st["decision"]
            if (decision == null || decision is kotlinx.serialization.json.JsonNull) {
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
            val st = json.parseToJsonElement(
                http.postJsonShort("/sync/pending").toString(Charsets.UTF_8)).jsonObject
            val choices = st["choices"] as? JsonObject
            if (choices != null && choices.isNotEmpty()) {
                callbacks.onStageChanged("apply", "裁决已下，正在生成合并结果")
                return json.parseToJsonElement(
                    http.postJson("/sync/resolve",
                        buildJsonObject { put("choices", choices) }.toString().toByteArray())
                        .toString(Charsets.UTF_8)).jsonObject
            }
            Thread.sleep(200)
        }
        throw SyncRemoteException("pc_timeout", "电脑端迟迟没有完成冲突裁决")
    }

    private fun initWithPc(http: SyncHttp, callbacks: SyncCallbacks,
                           masterKey: ByteArray, maxWaitMs: Long): SyncResult {
        val blob = http.getBytes("/sync/init_container", readTimeout = 60_000)
        // 首次接管要用电脑的主密码，用户在下发弹窗里输一次
        val header = containerHeader(blob)
        val password = callbacks.onRequireNewMasterPassword(header)
            ?: throw SyncRemoteException("cancelled", "用户取消了首次接管")
        val newKey = deriveKeyOrFail(header, password)
        // 绑定状态要在落盘前读：界面状态要等同步返回后才刷新，落盘后读到的可能已是新库的
        val bioEnrolledBefore = biometricEnrolledProvider()
        val outcome = SyncApply.install(repo, dbFile, blob, "", newKey, snapshotDir)
        val digest = outcome.digest
        if (newKey != masterKey && !state.rewrapPairKeyAfterRekey(masterKey, newKey)) {
            // 旧封装解不开：rewrap 已经把坏文件清掉，这里只把话说清楚
            throw SyncRemoteException("rekey_failed", "同步配对已失效，下次同步需重新扫码")
        }
        val staged = stagedMeta(http)
        val target = staged?.get("target_sync_id")?.jsonPrimitive?.content ?: ""
        val ack = json.parseToJsonElement(http.postJson("/sync/ack", buildJsonObject {
            put("target_sync_id", target)
            put("applied_digest", digest)
        }.toString().toByteArray()).toString(Charsets.UTF_8)).jsonObject
        // 基线号以电脑回执为准：它是下一次同步找基线的唯一依据
        val syncId = ack["sync_id"]?.jsonPrimitive?.content ?: target
        state.recordSynced(syncId, 0, state.loadState().lastIp, state.loadState().lastPort)
        callbacks.onStageChanged("done", "已接管电脑主库")
        return SyncResult("done", syncId = syncId, digest = digest,
            accounts = repo.inspectSession { s -> count(s) },
            biometricInvalidated = outcome.keyChanged && bioEnrolledBefore)
    }

    private fun ackOnly(http: SyncHttp, callbacks: SyncCallbacks): SyncResult {
        val staged = stagedMeta(http)
        val target = staged?.get("target_sync_id")?.jsonPrimitive?.content ?: ""
        val applied = repo.inspectSession { s ->
            SyncSnapshot.digestOf(SyncSnapshot.buildFrom(s, requireKey()))
        }
        val res = json.parseToJsonElement(http.postJson("/sync/ack", buildJsonObject {
            put("target_sync_id", target)
            put("applied_digest", applied)
        }.toString().toByteArray()).toString(Charsets.UTF_8)).jsonObject
        val syncId = res["sync_id"]?.jsonPrimitive?.content ?: target
        state.recordSynced(syncId, 0, state.loadState().lastIp, state.loadState().lastPort)
        callbacks.onStageChanged("done", "同步完成")
        return SyncResult("done", syncId = syncId, digest = applied,
            accounts = repo.inspectSession { s -> count(s) })
    }

    private fun downloadApplyAck(http: SyncHttp, callbacks: SyncCallbacks,
                                 masterKey: ByteArray, knownMeta: SyncPlanMeta?,
                                 maxWaitMs: Long): SyncResult {
        val meta = knownMeta ?: SyncPlanMeta.from(stagedMeta(http) ?: JsonObject(emptyMap()))
        callbacks.onStageChanged("download", "下载合并结果")
        val blob = http.getBytes("/sync/container", readTimeout = 60_000)
        val gotSha = SyncProtocol.sha256Hex(blob)
        if (meta.containerSha256.isNotEmpty() && gotSha != meta.containerSha256) {
            throw SyncRemoteException("container_corrupt", "下载到的容器与声明的哈希不一致")
        }

        var newKey = masterKey
        if (meta.requirePeerRekey) {
            // 跨世代且电脑密码胜出：要用电脑的新主密码才能打开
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
                break
            }
        }

        callbacks.onStageChanged("apply", "校验并落盘")
        val bioEnrolledBefore = biometricEnrolledProvider()
        val outcome = SyncApply.install(repo, dbFile, blob, meta.expectedDigest, newKey, snapshotDir)
        val digest = outcome.digest
        if (newKey != masterKey && !state.rewrapPairKeyAfterRekey(masterKey, newKey)) {
            throw SyncRemoteException("rekey_failed", "同步配对已失效，下次同步需重新扫码")
        }
        state.recordSynced(meta.targetSyncId, 0,
            state.loadState().lastIp, state.loadState().lastPort)   // ⑦ 游标
        callbacks.onStageChanged("ack", "回执给电脑")
        http.postJson("/sync/ack", buildJsonObject {
            put("target_sync_id", meta.targetSyncId)
            put("applied_digest", digest)
        }.toString().toByteArray())            // ⑧ 最后才 ACK
        callbacks.onStageChanged("done", "同步完成")
        return SyncResult("done", syncId = meta.targetSyncId, digest = digest,
            accounts = repo.inspectSession { s -> count(s) },
            biometricInvalidated = outcome.keyChanged && bioEnrolledBefore)
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private data class LocalVault(
        val vaultId: String, val keyEpoch: String, val keyId: String, val vaultRev: Int,
        val digest: String, val isEmpty: Boolean, val accounts: Int,
        val salt: String, val kdfN: String, val check: String, val hasKf: Boolean,
    )

    private fun localVaultIdentity(): LocalVault {
        val key = requireKey()
        val snapshot = repo.inspectSession { s -> SyncSnapshot.buildFrom(s, key) }
        fun meta(name: String): String = repo.inspectSession { s ->
            s.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: ""
        }
        val accounts = (snapshot["accounts"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        val identities = (snapshot["identities"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        val links = (snapshot["links"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        val categories = (snapshot["categories"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        return LocalVault(
            vaultId = meta("vault_id"),
            keyEpoch = meta("key_epoch").ifEmpty { "1" },
            keyId = meta("key_id"),
            vaultRev = meta("vault_rev").toIntOrNull() ?: 0,
            digest = SyncSnapshot.digestOf(snapshot),
            isEmpty = accounts + identities + links + categories == 0,
            accounts = accounts,
            salt = meta("salt"),
            kdfN = meta("kdf_n"),
            check = meta("check"),
            hasKf = hasKfEntries(meta("kf_entries")),
        )
    }

    private fun stagedMeta(http: SyncHttp): JsonObject? {
        val st = json.parseToJsonElement(
            http.postJsonShort("/sync/pending").toString(Charsets.UTF_8)).jsonObject
        return st["staged"] as? JsonObject
    }

    private fun pickEndpoint(qr: QrPayload, ctx: javax.net.ssl.SSLContext): SyncEndpoint {
        val hosts = qr.ips.ifEmpty { listOf("127.0.0.1") }
        return SyncProbe.findFirstReachable(hosts, qr.port, ctx)
            ?: SyncEndpoint(hosts.first(), qr.port)      // 探测失败也返回第一个，让真正的请求给出错误
    }

    private fun containerHeader(blob: ByteArray): Map<String, String> {
        val parts = VaultCrypto.parsePwv1Bytes(blob)
        return parts.headerMeta.filterKeys {
            it == "salt" || it == "kdf_n" || it == "check"
        }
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
        }
        throw SyncRemoteException("bad_password", "这个密码打不开容器的校验串")
    }

    private fun requireKey(): ByteArray =
        repo.currentKeyCopy() ?: throw SyncRemoteException("locked", "本机密码库处于锁定状态")

    private fun hexToBytes(s: String): ByteArray =
        if (s.isEmpty()) ByteArray(0) else s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun count(session: com.pwgraph.android.core.storage.SqlSession): Int =
        session.queryOne("SELECT COUNT(*) AS c FROM accounts")?.getInt("c") ?: 0
}
