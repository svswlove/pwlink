// 职责：真实 Kotlin 客户端直连真实 Python 桌面服务端的跨语言集成测试（M5-B 全量）。
// 设计初心：协议两边各写一份，单看一端全绿毫无意义。这里拉起真正的桌面服务
//          （真 TLS、真库、真落盘），用真正的安卓客户端代码连过去跑完整闭环；
//          「人在电脑上点按钮」这一步通过服务端进程的 stdin 命令驱动。
// 数据源与口径：临时目录 + 一次性测试密码；服务端脚本 tools/sync_test_server.py。
// 上下游调用关系：依赖 core/sync/SyncClient 全套；需要环境里有 Python 与 cryptography。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.core.sync.AndroidSyncState
import com.pwgraph.android.core.sync.QrPayload
import com.pwgraph.android.core.sync.SyncApply
import com.pwgraph.android.core.sync.SyncCallbacks
import com.pwgraph.android.core.sync.SyncClient
import com.pwgraph.android.core.sync.SyncEndpoint
import com.pwgraph.android.core.sync.SyncRemoteException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement

/** 把桌面服务端拉成一个可用的子进程。 */
class PyServer(val workDir: File, val password: String, accounts: Int = 0) : AutoCloseable {

    private val process: Process
    private val reader: BufferedReader
    val port: Int
    val stateDir: File
    val dbPath: File

    init {
        val python = System.getenv("PWGRAPH_PYTHON")?.takeIf { it.isNotBlank() } ?: "python"
        val script = locateScript()
        check(script.isFile) { "找不到服务端脚本：$script" }
        stateDir = File(workDir, "pc_state")
        dbPath = File(workDir, "pc_vault.db")
        val pb = ProcessBuilder(listOf(python, script.absolutePath,
            "--db", dbPath.absolutePath,
            "--password", password,
            "--state-dir", stateDir.absolutePath,
            "--accounts", accounts.toString()))
        pb.directory(workDir)
        // 管道用 UTF-8：CI 的 Windows runner 控制台默认 cp1252，Python 不显式设会把中文输出写崩
        pb.environment()["PYTHONIOENCODING"] = "utf-8"
        pb.environment()["PYTHONUTF8"] = "1"
        // 服务端崩了要看得见：stderr 落到文件，测试失败时能倒查
        pb.redirectError(File(System.getProperty("java.io.tmpdir"), "pwgraph_pc_stderr.log"))
        process = pb.start()
        reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        val first = reader.readLine() ?: ""
        check(first.startsWith("READY")) { "服务端启动失败：$first" }
        port = first.split(" ")[1].toInt()
    }

    private fun locateScript(): File {
        val candidates = listOf(
            File("../tools/sync_test_server.py"),
            File("../../tools/sync_test_server.py"),
            File("tools/sync_test_server.py"),
        )
        return candidates.firstOrNull { it.isFile }?.absoluteFile
            ?: File("../../tools/sync_test_server.py").absoluteFile
    }

    fun send(cmd: String): String {
        process.outputStream.write((cmd + "\n").toByteArray(Charsets.UTF_8))
        process.outputStream.flush()
        return reader.readLine() ?: "ERR eof"
    }

    fun qr(): QrPayload {
        val raw = send("QR")
        check(raw.startsWith("OK")) { raw }
        val obj = Json.parseToJsonElement(raw.substringAfter("OK ")).jsonObject
        val token = obj["pair_token"]?.jsonPrimitive?.content ?: ""
        val fp = obj["pc_cert_sha256"]?.jsonPrimitive?.content ?: ""
        return QrPayload(listOf("127.0.0.1"), port, fp, token)
    }

    fun accounts(): Int = send("ACCOUNTS").substringAfter("OK ").trim().toIntOrNull() ?: -1

    fun state(): JsonObject =
        Json.parseToJsonElement(send("STATE").substringAfter("OK ")).jsonObject

    fun conflicts(): JsonArray =
        (state()["conflicts"] as? JsonArray) ?: JsonArray(emptyList())

    fun hasDecision(): Boolean {
        val d = state()["decision"]
        return d != null && d !is kotlinx.serialization.json.JsonNull
    }

    /** 切到同步模式，返回实际端口（会尽量复用配对时的端口）。 */
    fun startSync(): Int {
        val raw = send("START SYNC")
        check(raw.startsWith("OK")) { raw }
        return raw.split(" ").getOrNull(1)?.toIntOrNull() ?: port
    }

    fun approve() = send("APPROVE")
    fun resolve(json: String) = send("RESOLVE $json")
    fun setPassword(user: String, pw: String) = send("SETPASS $user $pw")
    fun changePassword(newPw: String) = send("CHANGE PASSWORD $newPw")
    fun lock() = send("LOCK")

    /** 电脑端墓碑表里的 entity_uid 列表。 */
    fun tombstoneUids(): List<String> {
        val raw = send("TOMBSTONES")
        check(raw.startsWith("OK")) { raw }
        return Json.parseToJsonElement(raw.substringAfter("OK ")).jsonArray
            .mapNotNull { (it as? JsonObject)?.get("uid")?.jsonPrimitive?.content }
    }

    /** 电脑端账号的明文密码；账号不存在返回 null。 */
    fun shownPassword(username: String): String? {
        val raw = send("SHOW $username")
        if (!raw.startsWith("OK")) return null
        val pw = Json.parseToJsonElement(raw.substringAfter("OK ")).jsonObject["password"]
        return (pw as? JsonPrimitive)?.content
    }

    fun deleteAccount(username: String) = send("DELETE $username")

    override fun close() {
        try {
            send("STOP")
        } catch (_: Exception) {
        }
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        fun pythonAvailable(): Boolean = try {
            val python = System.getenv("PWGRAPH_PYTHON")?.takeIf { it.isNotBlank() } ?: "python"
            val p = ProcessBuilder(python, "-c", "import cryptography").start()
            p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0
        } catch (_: Exception) {
            false
        }
    }
}

class SyncIntegrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pcPassword = "pc-master-pass"
    private val phonePassword = "phone-master-pass"

    class Phone(val repo: VaultRepository, val state: AndroidSyncState,
                val client: SyncClient, val dbFile: File, val dir: File)

    private fun newPhone(dirName: String, password: String = phonePassword): Phone {
        val dir = tmp.newFolder(dirName)
        val dbFile = File(dir, "vault.db")
        val repo = VaultRepository(dbFile, JdbcSqliteEngine()) { "aabbccddeeff0011" }
        repo.initNewVault(password, name = "手机库", pwMode = "words", pwGroups = 4)
        val state = AndroidSyncState(File(dir, "sync_state"))
        val client = SyncClient(repo, state, dbFile, File(dir, "snapshots"))
        return Phone(repo, state, client, dbFile, dir)
    }

    class Recorder : SyncCallbacks {
        var sas: String = ""
        var stages = mutableListOf<String>()
        var newPassword: String? = null
        var passwordRequests = 0
        override fun onSasGenerated(sasCode: String, pcDeviceSummary: String) {
            sas = sasCode
        }
        override fun onStageChanged(stage: String, detail: String) {
            stages.add(stage)
        }
        override fun onRequireNewMasterPassword(headerParams: Map<String, String>): String? {
            passwordRequests++
            return newPassword
        }
    }

    // ---------------- 公共流程 ----------------

    private fun approveWhenReady(pc: PyServer) {
        val deadline = System.currentTimeMillis() + 20_000
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            last = pc.approve()
            if (last.startsWith("OK")) return
            Thread.sleep(100)
        }
        throw AssertionError("电脑端始终没有出现待确认的配对，最后回复：$last")
    }

    private fun pairPhone(pc: PyServer, phone: Phone, cb: Recorder = Recorder()): Recorder {
        val qr = pc.qr()
        val fut = CompletableFuture<Any>()
        Thread {
            try {
                fut.complete(phone.client.pair(qr, cb, timeoutMs = 25_000))
            } catch (e: Throwable) {
                fut.completeExceptionally(e)
            }
        }.start()
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline && cb.sas.isEmpty()) Thread.sleep(50)
        assertTrue("手机应该先拿到 6 位核对码", cb.sas.length == 6)
        approveWhenReady(pc)
        fut.get(40, TimeUnit.SECONDS)
        return cb
    }

    /** 配对完成后切同步模式并让手机接管电脑主库。 */
    private fun initPhone(pc: PyServer, phone: Phone): Recorder {
        val port = pc.startSync()
        phone.state.saveState(phone.state.loadState().copy(lastIp = "127.0.0.1", lastPort = port))
        val cb = Recorder().apply { newPassword = pcPassword }
        val r = phone.client.sync(cb)
        assertEquals("done", r.route)
        return Recorder()
    }

    private fun phoneAccountId(phone: Phone, username: String): Long? =
        phone.repo.inspectSession { s ->
            s.queryOne("SELECT id FROM accounts WHERE username=?", listOf(username))
                ?.getLongOrNull("id")
        }

    private fun setPhonePassword(phone: Phone, username: String, newPw: String) {
        val id = phoneAccountId(phone, username) ?: error("手机上没有 $username")
        phone.repo.saveAccount(AccountDraft(id = id, platform = "平台0",
            username = username, password = newPw))
    }

    private fun runAsync(block: () -> Any): CompletableFuture<Any> {
        val fut = CompletableFuture<Any>()
        Thread {
            try {
                fut.complete(block())
            } catch (e: Throwable) {
                fut.completeExceptionally(e)
            }
        }.start()
        return fut
    }

    private fun awaitConflicts(pc: PyServer, timeoutMs: Long = 40_000): JsonArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val c = pc.conflicts()
            if (c.isNotEmpty()) return c
            Thread.sleep(100)
        }
        throw AssertionError("电脑端始终没有出现待裁决冲突")
    }

    private fun awaitDecision(pc: PyServer, timeoutMs: Long = 40_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pc.hasDecision()) return
            Thread.sleep(100)
        }
        throw AssertionError("电脑端始终没有出现裁决请求")
    }

    private fun everyFile(root: File, visit: (File) -> Unit) {
        root.walkTopDown().filter { it.isFile }.forEach(visit)
    }

    private fun shaOf(file: File): String =
        if (!file.isFile) "missing"
        else MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    /** 等电脑端抬出世代裁决就替它点掉（重连时可能走暂存包复用、不再弹裁决）。 */
    private fun decideUnlessFinished(pc: PyServer, fut: CompletableFuture<Any>,
                                     timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pc.hasDecision()) {
                pc.send("DECIDE generation pc")
                return
            }
            if (fut.isDone) return
            Thread.sleep(100)
        }
    }

    // ---------------- 1. 配对与安全闸门 ----------------

    @Test
    fun recoveredEndpointIsPersisted() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc_m5c"), pcPassword, accounts = 1).use { pc ->
            val phone = newPhone("phone_m5c")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 模拟「记忆里的地址已经失效、靠 mDNS 找回来」：先存一个死端口，
            // 再把真实地址当成候选传进来（与 PwGraphViewModel 传 extra 的方式一致）
            val goodPort = pc.port
            phone.state.saveState(phone.state.loadState().copy(lastIp = "127.0.0.1", lastPort = 1))
            val r = phone.client.sync(Recorder(),
                endpoints = listOf(SyncEndpoint("127.0.0.1", goodPort)))
            assertTrue("应该靠候选地址同步成功：${r.route}", r.route == "in_sync" || r.route == "done")

            val st = phone.state.loadState()
            assertEquals("同步成功后要把实际用上的端口记下来", goodPort, st.lastPort)
            assertEquals("127.0.0.1", st.lastIp)
        }
    }

    @Test
    fun pairThenInitThenRegularSync() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc1"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone1")
            pairPhone(pc, phone)
            initPhone(pc, phone)
            assertEquals(2, phone.repo.inspectSession { s ->
                s.queryOne("SELECT COUNT(*) AS c FROM accounts")!!.getInt("c") })

            phone.repo.saveAccount(AccountDraft(
                platform = "知乎", username = "zhihu-user", password = "zh-pass"))
            assertEquals("done", phone.client.sync(Recorder()).route)
            assertEquals("电脑应该收到手机上那条", 3, pc.accounts())
            assertEquals("in_sync", phone.client.sync(Recorder()).route)
        }
    }

    @Test
    fun wrongFingerprintIsRejected() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc2"), pcPassword).use { pc ->
            val phone = newPhone("phone2")
            val good = pc.qr()
            // 只改最后一个字符，模拟「二维码被人换了一个字节」
            val flipped = if (good.pcCertSha256.last() == '0') "1" else "0"
            val bad = good.copy(pcCertSha256 = good.pcCertSha256.dropLast(1) + flipped)
            try {
                phone.client.pair(bad, Recorder(), timeoutMs = 5_000)
                throw AssertionError("指纹不对却连上了")
            } catch (e: Throwable) {
                val text = (e.message ?: "") + (e.cause?.message ?: "")
                assertTrue("应该是证书指纹或握手失败：${e::class.simpleName} $text",
                    e is SyncRemoteException || e is javax.net.ssl.SSLException ||
                        e is java.io.IOException || text.contains("证书"))
            }
        }
    }

    @Test
    fun unpairedPhoneIsRejectedAtTls() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc3"), pcPassword, accounts = 1).use { pc ->
            // 让「已配对」的状态存在，但用的是另一台手机的证书
            val paired = newPhone("phone3a")
            pairPhone(pc, paired)
            pc.startSync()

            val stranger = newPhone("phone3b")
            // 把自己伪装成已配对：拷一份对端记录与配对密钥过去
            val peerPem = paired.state.peerCertPem()
            stranger.state.setPeer("deadbeefdeadbeef", peerPem)
            stranger.state.saveState(stranger.state.loadState()
                .copy(lastIp = "127.0.0.1", lastPort = pc.port))
            val masterKey = stranger.repo.currentKeyCopy()!!
            stranger.state.wrapPairKey(masterKey, ByteArray(32) { 7 })

            var rejected = false
            try {
                stranger.client.sync(Recorder(), maxWaitMs = 10_000)
            } catch (_: Throwable) {
                rejected = true
            }
            assertTrue("没配对过的手机证书必须在 TLS 握手层被顶回去", rejected)
        }
    }

    @Test
    fun lockedDesktopIsRejected() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc4"), pcPassword, accounts = 1).use { pc ->
            val phone = newPhone("phone4")
            pairPhone(pc, phone)
            val port = pc.startSync()
            phone.state.saveState(phone.state.loadState()
                .copy(lastIp = "127.0.0.1", lastPort = port))
            pc.lock()                 // 电脑锁库：内存里没有解封态密钥
            var code = ""
            try {
                phone.client.sync(Recorder(), maxWaitMs = 10_000)
            } catch (e: SyncRemoteException) {
                code = e.code
            } catch (_: Throwable) {
                code = "other"
            }
            assertTrue("锁库态必须在握手阶段被拒，实际：$code", code.isNotEmpty())
        }
    }

    // ---------------- 2. 冲突裁决闭环 ----------------

    @Test
    fun conflictResolvedByDesktop() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc5"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone5")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 两端改同一个账号的密码 → 字段冲突
            pc.setPassword("user0", "pc-changed")
            setPhonePassword(phone, "user0", "phone-changed")

            val fut = runAsync { phone.client.sync(Recorder(), maxWaitMs = 90_000) }
            val conflicts = awaitConflicts(pc)
            assertTrue("应该有冲突", conflicts.isNotEmpty())
            pc.resolve((0 until conflicts.size).joinToString(",", "{", "}") { "\"$it\":\"local\"" })
            val result = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", result.route)

            // 电脑端已提交、双基线轮换
            val st = pc.state()
            assertNotNull(st["staged"])
            assertEquals("done", st["stage"]?.jsonPrimitive?.content)

            // 立刻再同步一次应返回一致
            assertEquals("in_sync", phone.client.sync(Recorder()).route)
        }
    }

    // ---------------- 3. 两类断线恢复 ----------------

    @Test
    fun resendStagedWhenContainerNeverArrives() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc6"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone6")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 手机新增一条，但这一次「上传完就走，不下容器」
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-6",
                password = "zh-pass"))
            val staged = uploadOnly(phone)
            assertTrue("应该已生成暂存包", staged.isNotEmpty())

            // 重连：应直接复用同一份暂存包，不重算计划
            val result = phone.client.sync(Recorder(), maxWaitMs = 60_000)
            assertEquals("done", result.route)
            assertEquals("复用的应该是同一份暂存包", staged, result.syncId)
            assertEquals(3, pc.accounts())
        }
    }

    /** 只发到 /sync/upload 为止，模拟「容器传到一半断了」。 */
    private fun uploadOnly(phone: Phone): String {
        val masterKey = phone.repo.currentKeyCopy()!!
        val peerSha = phone.state.peerCertSha256()!!
        val ident = phone.state.ensureTlsIdentity()
        val ctx = com.pwgraph.android.core.sync.SyncTls.buildContext(
            peerSha, ident.certPem, ident.keyPem)
        val endpoint = com.pwgraph.android.core.sync.SyncEndpoint(
            phone.state.loadState().lastIp, phone.state.loadState().lastPort)
        val http = com.pwgraph.android.core.sync.SyncHttp(endpoint, ctx)
        val noncePhone = com.pwgraph.android.core.sync.SyncProtocol.newNonce()
        val hello = Json.parseToJsonElement(http.postJson("/sync/hello",
            """{"nonce_phone":"$noncePhone"}""".toByteArray()).toString(Charsets.UTF_8)).jsonObject
        val noncePc = hello["nonce_pc"]!!.jsonPrimitive.content
        val pcSha = hello["pc_cert_sha256"]?.jsonPrimitive?.content ?: peerSha
        val identity = localIdentity(phone)
        val sessionCtx = com.pwgraph.android.core.sync.SyncProtocol.sessionCtx(
            pcSha, ident.certSha256, noncePc, noncePhone)
        val pairKey = phone.state.unwrapPairKey(masterKey)!!
        fun metaVal(name: String): String = phone.repo.inspectSession { x ->
            x.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: "" }
        val mac = com.pwgraph.android.core.sync.SyncProtocol.unlockMac(
            pairKey, sessionCtx, identity.first)
        val epochMac = com.pwgraph.android.core.sync.SyncProtocol.epochMac(
            masterKey, sessionCtx, identity.first,
            metaVal("key_epoch").ifEmpty { "1" }, metaVal("key_id"))
        http.postJson("/sync/auth",
            """{"mac":"$mac","epoch_mac":"$epochMac","state":${identity.second}}"""
                .toByteArray())
        val snapshot = phone.repo.inspectSession { s ->
            com.pwgraph.android.core.sync.SyncSnapshot.buildFrom(s, masterKey) }
        val plan = Json.parseToJsonElement(http.postJson("/sync/upload",
            snapshot.toString().toByteArray()).toString(Charsets.UTF_8)).jsonObject
        return plan["target_sync_id"]?.jsonPrimitive?.content ?: ""
    }

    private fun localIdentity(phone: Phone): Pair<String, String> {
        val masterKey = phone.repo.currentKeyCopy()!!
        val snapshot = phone.repo.inspectSession { s ->
            com.pwgraph.android.core.sync.SyncSnapshot.buildFrom(s, masterKey) }
        val vaultId = snapshot["vault_id"]!!.jsonPrimitive.content
        fun metaOf(name: String): String = phone.repo.inspectSession { x ->
            x.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: "" }
        val state = """{"protocol_version":1,"vault_id":"$vaultId",
            "key_epoch":"${snapshot["key_epoch"]!!.jsonPrimitive.content}",
            "key_id":"${snapshot["key_id"]!!.jsonPrimitive.content}",
            "vault_rev":${snapshot["vault_rev"]!!.jsonPrimitive.content},
            "digest":"${com.pwgraph.android.core.sync.SyncSnapshot.digestOf(snapshot)}",
            "last_sync_id":"${phone.state.loadState().lastSyncId}",
            "is_empty":false,
            "container":{"salt":"${metaOf("salt")}","kdf_n":"${metaOf("kdf_n")}",
                         "check":"${metaOf("check")}"}}"""
        return vaultId to state
    }

    // ---------------- 4. 跨世代 ----------------

    @Test
    fun pcChangesPasswordAndWins() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc7"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone7")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            pc.changePassword("pc-new-pass")      // 电脑升到下一代
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-7",
                password = "zh-pass"))

            // 回调里提前备好新密码：真走到「换密码」那一步时会被直接取走
            val cb = Recorder().apply { newPassword = "pc-new-pass" }
            val fut = runAsync { phone.client.sync(cb, maxWaitMs = 90_000) }
            awaitDecision(pc)
            pc.send("DECIDE generation pc")
            val first = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", first.route)
            assertTrue("跨世代应真的问过一次新密码", cb.passwordRequests >= 1)

            // 换完密码后，用新密码再同步一次必须直接成功
            val second = phone.client.sync(Recorder(), maxWaitMs = 90_000)
            assertEquals("in_sync", second.route)
        }
    }

    @Test
    fun phoneChangesPasswordAndWins() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc8"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone8")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 手机本地改密：世代 +1，配对密钥跟着重封装
            val beforeKey = phone.repo.currentKeyCopy()!!
            var pairRewrapped = false
            phone.repo.changeMasterPassword(pcPassword, "phone-new-pass") { oldKey, newKey ->
                // 真实接线：生产里由 ViewModel 把同一个函数交给仓储层
                phone.state.rewrapPairKeyAfterRekey(oldKey, newKey).also { pairRewrapped = it }
            }
            val masterKey = phone.repo.currentKeyCopy()!!
            // 本地改密的联动：配对密钥必须跟着用新主密钥重封装
            assertTrue("配对密钥必须被重封", pairRewrapped)
            assertTrue("改密后配对密钥应能用新主密钥解开",
                phone.state.unwrapPairKey(masterKey) != null)
            // 旧主密钥必须再也解不开
            assertEquals(null, phone.state.unwrapPairKey(beforeKey))

            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-8",
                password = "zh-pass"))
            val fut = runAsync { phone.client.sync(Recorder(), maxWaitMs = 90_000) }
            awaitDecision(pc)
            pc.send("DECIDE generation phone phone-new-pass")
            val result = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", result.route)
            // 电脑应已跟随到手机那一代
            assertEquals("2", pc.state()["key_epoch"]?.jsonPrimitive?.content)
        }
    }

    // ---------------- 5. 跨库 / 冷备 / 自愈 / 零明文 ----------------

    @Test
    fun crossVaultMerge() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc9"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone9")
            // 配对前手机就已经有数据 → 双非空、vault_id 不同
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-9",
                password = "zh-pass"))
            pairPhone(pc, phone)
            val port = pc.startSync()
            phone.state.saveState(phone.state.loadState()
                .copy(lastIp = "127.0.0.1", lastPort = port))

            val mergeCb = Recorder().apply { newPassword = pcPassword }
            val fut = runAsync { phone.client.sync(mergeCb, maxWaitMs = 90_000) }
            awaitDecision(pc)
            pc.send("DECIDE cross_vault merge")
            val result = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", result.route)
            assertEquals("合并后应该是 2+1 条", 3, pc.accounts())
        }
    }

    @Test
    fun coldRestoreFallsBackToNoBase() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc10"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone10")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 冷备恢复态：清掉基线号
            phone.state.markColdRestorePending()
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-10",
                password = "zh-pass"))

            val fut = runAsync { phone.client.sync(Recorder(), maxWaitMs = 90_000) }
            // 无基线模式会把「只有一边有」的项全部标成待确认
            val conflicts = awaitConflicts(pc)
            assertTrue(conflicts.isNotEmpty())
            pc.resolve((0 until conflicts.size).joinToString(",", "{", "}") { "\"$it\":\"keep\"" })
            val result = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", result.route)
        }
    }

    @Test
    fun crashBetweenSwapAndCursorSelfHeals() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc11"), pcPassword, accounts = 1).use { pc ->
            val phone = newPhone("phone11")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            // 让电脑生成并暂存一份新库，手机只做「落盘」，故意不写游标、不 ACK
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-11",
                password = "zh-pass"))
            val masterKey = phone.repo.currentKeyCopy()!!
            val peerSha = phone.state.peerCertSha256()!!
            val ident = phone.state.ensureTlsIdentity()
            val ctx = com.pwgraph.android.core.sync.SyncTls.buildContext(
                peerSha, ident.certPem, ident.keyPem)
            val endpoint = com.pwgraph.android.core.sync.SyncEndpoint("127.0.0.1",
                phone.state.loadState().lastPort)
            val http = com.pwgraph.android.core.sync.SyncHttp(endpoint, ctx)
            val noncePhone = com.pwgraph.android.core.sync.SyncProtocol.newNonce()
            val hello = Json.parseToJsonElement(http.postJson("/sync/hello",
                """{"nonce_phone":"$noncePhone"}""".toByteArray()).toString(Charsets.UTF_8)).jsonObject
            val sessionCtx = com.pwgraph.android.core.sync.SyncProtocol.sessionCtx(
                hello["pc_cert_sha256"]!!.jsonPrimitive.content, ident.certSha256,
                hello["nonce_pc"]!!.jsonPrimitive.content, noncePhone)
            val (vaultId, stateJson) = localIdentity(phone)
            val pairKey = phone.state.unwrapPairKey(masterKey)!!
            fun metaVal2(name: String): String = phone.repo.inspectSession { x ->
                x.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                    ?.getStringOrNull("value") ?: "" }
            val mac2 = com.pwgraph.android.core.sync.SyncProtocol.unlockMac(
                pairKey, sessionCtx, vaultId)
            val epochMac2 = com.pwgraph.android.core.sync.SyncProtocol.epochMac(
                masterKey, sessionCtx, vaultId,
                metaVal2("key_epoch").ifEmpty { "1" }, metaVal2("key_id"))
            http.postJson("/sync/auth",
                """{"mac":"$mac2","epoch_mac":"$epochMac2","state":$stateJson}""".toByteArray())
            val snapshot = phone.repo.inspectSession { s ->
                com.pwgraph.android.core.sync.SyncSnapshot.buildFrom(s, masterKey) }
            val plan = Json.parseToJsonElement(http.postJson("/sync/upload",
                snapshot.toString().toByteArray()).toString(Charsets.UTF_8)).jsonObject
            val blob = http.getBytes("/sync/container", readTimeout = 60_000)
            val expected = plan["expected_digest"]!!.jsonPrimitive.content

            val beforeSyncId = phone.state.loadState().lastSyncId
            SyncApply.install(phone.repo, phone.dbFile, blob, expected, masterKey,
                File(phone.dir, "snapshots"))
            // 这里「进程被杀」：游标没写，库外的 last_sync_id 还是旧的
            assertEquals(beforeSyncId, phone.state.loadState().lastSyncId)

            val healed = SyncApply.selfHeal(phone.repo, phone.state)
            assertTrue("开库时应该自动把库外游标对齐到库里那个", healed)
            assertNotEquals(beforeSyncId, phone.state.loadState().lastSyncId)
        }
    }

    @Test
    fun noPlaintextResidueOnDisk() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        val plain = "ZZZPLAIN-MARKER-9f2a"
        PyServer(tmp.newFolder("pc12"), pcPassword, accounts = 1).use { pc ->
            val phone = newPhone("phone12")
            pairPhone(pc, phone)
            initPhone(pc, phone)
            phone.repo.saveAccount(AccountDraft(platform = "Sensitive",
                username = "marker-user", password = plain))
            phone.client.sync(Recorder())
            phone.client.sync(Recorder())

            val hits = mutableListOf<String>()
            everyFile(phone.dir) { f ->
                if (f.extension == "db" && f.name == "vault.db") return@everyFile  // 加密库本身
                runCatching {
                    if (f.readBytes().toString(Charsets.ISO_8859_1).contains(plain)) {
                        hits.add(f.absolutePath)
                    }
                }
            }
            assertEquals("这些文件里出现了明文密码：$hits", 0, hits.size)
        }
    }
    // ---------------- 6. 删改裁决：保留修改版→撤销墓碑 ----------------

    @Test
    fun keepModifiedRevokesTombstone() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc13"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone13")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            val uid = phone.repo.inspectSession { s ->
                s.queryOne("SELECT uid FROM accounts WHERE username='user0'")!!
                    .getStringOrNull("uid")!!
            }
            assertEquals("初始化后电脑端应该有这条", "pw-0", pc.shownPassword("user0"))

            // 手机删、电脑改 → 删改冲突
            phone.repo.deleteAccount(phoneAccountId(phone, "user0")!!)
            pc.setPassword("user0", "pc-modified-13")

            val fut = runAsync { phone.client.sync(Recorder(), maxWaitMs = 90_000) }
            val conflicts = awaitConflicts(pc)
            val choices = (0 until conflicts.size).joinToString(",", "{", "}") { i ->
                val kind = (conflicts[i] as JsonObject)["kind"]?.jsonPrimitive?.content ?: ""
                val pick = if (kind == "delete_modify") "keep_modified" else "keep"
                "\"$i\":\"$pick\""
            }
            assertTrue("应该出现删改冲突：$choices", choices.contains("keep_modified"))
            pc.resolve(choices)
            val result = fut.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", result.route)

            // 双端墓碑都已撤销
            assertEquals("手机上不该再有这条墓碑", 0, phone.repo.inspectSession { s ->
                s.queryOne("SELECT COUNT(*) AS c FROM tombstones WHERE entity_uid=?", listOf(uid))!!
                    .getInt("c")
            })
            assertFalse("电脑端墓碑里不该再有这条：${pc.tombstoneUids()}",
                uid in pc.tombstoneUids())

            // 账号回到手机，且保留的是改过的那份
            val back = phoneAccountId(phone, "user0")
            assertNotNull("账号应该被保留下来", back)
            assertEquals("pc-modified-13", phone.repo.revealPassword(back!!))

            // 紧接着再同步一次：不能被重新删掉
            assertEquals("in_sync", phone.client.sync(Recorder(), maxWaitMs = 60_000).route)
            assertNotNull(phoneAccountId(phone, "user0"))
            assertEquals(2, pc.accounts())
        }
    }

    // ---------------- 7. 跨世代 rekey：取消与输错都不留痕 ----------------

    @Test
    fun rekeyCancelAndWrongPasswordLeaveNoTrace() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        val newPcPassword = "pc-new-pass-2"
        PyServer(tmp.newFolder("pc14"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone14")
            pairPhone(pc, phone)
            initPhone(pc, phone)

            pc.changePassword(newPcPassword)
            phone.repo.saveAccount(AccountDraft(platform = "知乎", username = "zhihu-14",
                password = "zh-pass"))

            val stateFile = File(phone.dir, "sync_state/sync_state.json")
            val dbBefore = shaOf(phone.dbFile)
            val pairBefore = shaOf(phone.state.pairKeyFile)
            val stateBefore = shaOf(stateFile)
            val snapDir = File(phone.dir, "snapshots")
            val snapsBefore = snapDir.listFiles()?.size ?: 0

            fun assertUntouched(why: String) {
                assertEquals("$why：正式库不能被改", dbBefore, shaOf(phone.dbFile))
                assertEquals("$why：配对密钥不能被改", pairBefore, shaOf(phone.state.pairKeyFile))
                assertEquals("$why：游标不能被改", stateBefore, shaOf(stateFile))
                assertEquals("$why：不能留下半截快照", snapsBefore,
                    snapDir.listFiles()?.size ?: 0)
                val leftovers = phone.dir.walkTopDown().filter {
                    it.isFile && (it.name.endsWith(".incoming") || it.name.endsWith(".tmp"))
                }.toList()
                assertEquals("$why：临时文件没清干净：$leftovers", 0, leftovers.size)
            }

            // ① 用户取消输新密码
            val cancelled = Recorder()          // newPassword 留空 = 回调返回 null = 取消
            val fut = runAsync { phone.client.sync(cancelled, maxWaitMs = 90_000) }
            awaitDecision(pc)
            pc.send("DECIDE generation pc")
            val err = runCatching { fut.get(120, TimeUnit.SECONDS) }.exceptionOrNull()
            assertNotNull("取消应该把这次同步中止", err)
            val cause = err!!.cause ?: err
            val code = (cause as? SyncRemoteException)?.code ?: ""
            assertTrue("取消路径应该以 cancelled 结束，实际：$code ${cause.message}",
                code == "cancelled" || (cause.message ?: "").contains("取消"))
            assertUntouched("取消之后")

            // 电脑端不能已经提交，且暂存包留着供重试
            val st = pc.state()
            assertNotEquals("电脑端不能把取消的那次提交掉", "done",
                st["stage"]?.jsonPrimitive?.content)
            assertNotNull("暂存包应留着供重试", st["staged"])

            // ② 连输三次错密码
            val wrong = Recorder().apply { newPassword = "definitely-wrong" }
            val fut2 = runAsync { phone.client.sync(wrong, maxWaitMs = 90_000) }
            decideUnlessFinished(pc, fut2)
            val err2 = runCatching { fut2.get(120, TimeUnit.SECONDS) }.exceptionOrNull()
            assertNotNull("输错密码应该失败", err2)
            assertEquals("应该给用户三次机会", 3, wrong.passwordRequests)
            assertUntouched("输错密码之后")
            assertNotEquals("电脑端仍然不能提交", "done",
                pc.state()["stage"]?.jsonPrimitive?.content)

            // ③ 输对之后重试能跑通，而且还能继续同步
            val ok = Recorder().apply { newPassword = newPcPassword }
            val fut3 = runAsync { phone.client.sync(ok, maxWaitMs = 90_000) }
            decideUnlessFinished(pc, fut3)
            val done = fut3.get(120, TimeUnit.SECONDS) as
                com.pwgraph.android.core.sync.SyncResult
            assertEquals("done", done.route)
            assertEquals("done", pc.state()["stage"]?.jsonPrimitive?.content)
            assertEquals("in_sync", phone.client.sync(Recorder(), maxWaitMs = 90_000).route)
        }
    }
}
