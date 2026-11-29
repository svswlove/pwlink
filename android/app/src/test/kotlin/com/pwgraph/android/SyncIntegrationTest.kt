// 职责：真实 Kotlin 客户端直连真实 Python 桌面服务端的跨语言集成测试。
// 设计初心：协议是两边各写一份的，单看你这一端全绿毫无意义。这里拉起真正的桌面服务
//          （真 TLS、真库、真落盘），用真正的安卓客户端代码连过去跑完整闭环；
//          「人在电脑上点按钮」这一步则通过服务端进程的 stdin 命令驱动。
// 数据源与口径：临时目录 + 一次性测试密码；服务端脚本 tools/sync_test_server.py。
// 上下游调用关系：依赖 core/sync/SyncClient 全套；需要环境里有 Python 与 cryptography。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.core.sync.AndroidSyncState
import com.pwgraph.android.core.sync.QrPayload
import com.pwgraph.android.core.sync.SyncCallbacks
import com.pwgraph.android.core.sync.SyncClient
import com.pwgraph.android.core.sync.SyncRemoteException
import com.pwgraph.android.core.sync.SyncTls
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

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
        val cmd = listOf(python, script.absolutePath,
            "--db", dbPath.absolutePath,
            "--password", password,
            "--state-dir", stateDir.absolutePath,
            "--accounts", accounts.toString())
        val pb = ProcessBuilder(cmd)
        pb.directory(workDir)
        pb.redirectErrorStream(false)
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

    fun state(): kotlinx.serialization.json.JsonObject =
        Json.parseToJsonElement(send("STATE").substringAfter("OK ")).jsonObject

    /** 切到同步模式；返回实际监听的端口（尽量复用原端口，变了就让手机改跟）。 */
    fun startSync(): Int {
        val raw = send("START SYNC")
        check(raw.startsWith("OK")) { raw }
        return raw.split(" ").getOrNull(1)?.toIntOrNull() ?: port
    }
    fun approve() = send("APPROVE")
    fun decide(cmd: String) = send(cmd)
    fun resolve(json: String) = send("RESOLVE $json")
    fun changePassword(newPw: String) = send("CHANGE PASSWORD $newPw")

    override fun close() {
        try {
            send("STOP")
        } catch (_: Exception) {
        }
        process.destroy()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        fun pythonAvailable(): Boolean = try {
            val python = System.getenv("PWGRAPH_PYTHON")?.takeIf { it.isNotBlank() } ?: "python"
            val p = ProcessBuilder(python, "-c", "import cryptography").start()
            p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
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

    private class Phone(val repo: VaultRepository, val state: AndroidSyncState,
                        val client: SyncClient, val dbFile: File)

    private fun newPhone(dirName: String, password: String): Phone {
        val dir = tmp.newFolder(dirName)
        val dbFile = File(dir, "vault.db")
        val stateDir = File(dir, "sync_state")
        val repo = VaultRepository(dbFile, JdbcSqliteEngine()) { "aabbccddeeff0011" }
        repo.initNewVault(password, name = "手机库", pwMode = "words", pwGroups = 4)
        val state = AndroidSyncState(stateDir)
        val client = SyncClient(repo, state, dbFile, File(dir, "snapshots"))
        return Phone(repo, state, client, dbFile)
    }

    private class Recorder : SyncCallbacks {
        var sas: String = ""
        var stages = mutableListOf<String>()
        var newPassword: String? = null
        override fun onSasGenerated(sasCode: String, pcDeviceSummary: String) {
            sas = sasCode
            progress("sas=$sasCode")
        }
        override fun onStageChanged(stage: String, detail: String) {
            stages.add(stage)
            progress("stage=$stage $detail")
        }
        override fun onRequireNewMasterPassword(headerParams: Map<String, String>): String? {
            progress("require_password")
            return newPassword
        }
    }

    companion object {
        private val progressFile = File(System.getProperty("java.io.tmpdir"), "pwgraph-sync-progress.log")
        @Synchronized
        fun progress(msg: String) {
            runCatching { progressFile.appendText(msg + "\n") }
        }
        fun resetProgress() {
            runCatching { progressFile.writeText("") }
        }
    }

    private fun approveWhenReady(pc: PyServer) {
        // 手机可能还没把 /pair/hello 发出去，重试到服务端真的有待确认为止
        val deadline = System.currentTimeMillis() + 8_000
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            last = pc.send("APPROVE")
            if (last.startsWith("OK")) return
            Thread.sleep(100)
        }
        throw AssertionError("电脑端始终没有出现待确认的配对，最后一次回复：$last")
    }

    @Test
    fun pairThenInitThenRegularSync() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc1"), pcPassword, accounts = 2).use { pc ->
            val phone = newPhone("phone1", phonePassword)
            val cb = Recorder()
            resetProgress()
            progress("server ready port=${pc.port}")
            val qr = pc.qr()
            progress("qr ok")

            // pair() 会阻塞等电脑端批准，所以它得在另一个线程里跑
            val pairFuture = java.util.concurrent.CompletableFuture<Any>()
            Thread {
                try {
                    pairFuture.complete(phone.client.pair(qr, cb, timeoutMs = 15_000))
                } catch (e: Throwable) {
                    pairFuture.completeExceptionally(e)
                }
            }.start()

            // 先等手机真的把核对码发过来，再点「允许」
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline && cb.sas.isEmpty()) Thread.sleep(50)
            assertTrue("手机应该先拿到 6 位核对码", cb.sas.length == 6)
            approveWhenReady(pc)
            progress("approve sent, waiting pair")
            pairFuture.get(30, java.util.concurrent.TimeUnit.SECONDS)
            progress("pair done")

            // 手机空库 → 由电脑单向初始化（需要电脑主密码）
            val syncPort = pc.startSync()
            val phoneState = phone.state.loadState()
            phone.state.saveState(phoneState.copy(lastIp = "127.0.0.1", lastPort = syncPort))
            cb.newPassword = pcPassword
            progress("start sync")
            val init = phone.client.sync(cb)
            progress("init done ${init.route}")
            assertEquals("done", init.route)
            assertEquals("接管后应该有电脑那两个账号", 2, init.accounts)

            // 手机新增一条 → 常规同步
            phone.repo.saveAccount(com.pwgraph.android.core.model.AccountDraft(
                platform = "知乎", username = "zhihu-user", password = "zh-pass"))
            progress("sync1 begin")
            val sync1 = phone.client.sync(Recorder())
            progress("sync1 done ${sync1.route}")
            assertEquals("done", sync1.route)
            assertEquals("电脑应该收到手机上那条", 3, pc.accounts())

            // 再同步一次应该直接说两端一致
            val sync2 = phone.client.sync(Recorder())
            assertEquals("in_sync", sync2.route)
        }
    }

    @Test
    fun wrongFingerprintIsRejected() {
        assumeTrue("环境里没有 Python 或 cryptography，跳过跨语言联调", PyServer.pythonAvailable())
        PyServer(tmp.newFolder("pc2"), pcPassword, accounts = 0).use { pc ->
            val phone = newPhone("phone2", phonePassword)
            val good = pc.qr()
            val bad = good.copy(pcCertSha256 = "0".repeat(64))
            try {
                phone.client.pair(bad, Recorder())
                throw AssertionError("指纹不对却连上了")
            } catch (e: Exception) {
                val text = (e.message ?: "") + (e.cause?.message ?: "")
                assertTrue("应该是证书指纹或握手失败：${e::class.simpleName} $text",
                    e is SyncRemoteException || e is javax.net.ssl.SSLException ||
                        e is java.io.IOException || text.contains("证书"))
            }
        }
    }
}
