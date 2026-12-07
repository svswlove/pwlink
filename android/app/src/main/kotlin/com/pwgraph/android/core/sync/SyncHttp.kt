// 职责：安卓端的极简 HTTPS 客户端——只做同步协议要用的两件事（POST JSON、GET 二进制），
//      外加「按地址列表并发探测最快可达地址」。

package com.pwgraph.android.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

data class SyncEndpoint(val host: String, val port: Int) {
    override fun toString(): String = "$host:$port"
}

/** 服务端明确拒绝；code 与响应里的 error 字段一致。 */
class SyncRemoteException(
    val code: String,
    override val message: String = "",
    val httpStatus: Int = 0,
) : IOException("$code: $message")

class SyncHttp(
    private val endpoint: SyncEndpoint,
    private val ctx: SSLContext,
    private val connectTimeoutMs: Int = 4000,
    private val readTimeoutMs: Int = 20_000,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val socketFactory = SyncTls.forceTls13(ctx)

    fun postJson(path: String, body: ByteArray): ByteArray =
        exchange("POST", path, body, readTimeoutMs)

    fun postJsonObject(path: String, payload: JsonObject = JsonObject(emptyMap())): JsonObject =
        parseObj(postJson(path, payload.toString().toByteArray(Charsets.UTF_8)))

    fun postJsonShort(path: String, body: ByteArray = "{}".toByteArray()): ByteArray =
        exchange("POST", path, body, minOf(readTimeoutMs, 5_000))

    fun postJsonShortObject(path: String, payload: JsonObject = JsonObject(emptyMap())): JsonObject =
        parseObj(postJsonShort(path, payload.toString().toByteArray(Charsets.UTF_8)))

    fun getBytes(path: String, readTimeout: Int = readTimeoutMs): ByteArray =
        exchange("GET", path, null, readTimeout)

    private fun parseObj(raw: ByteArray): JsonObject =
        if (raw.isEmpty()) JsonObject(emptyMap())
        else json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject

    private fun urlHost(): String {
        val clean = endpoint.host.trim().removePrefix("[").removeSuffix("]")
        return if (clean.contains(':')) "[$clean]" else clean
    }

    private fun exchange(method: String, path: String, body: ByteArray?, readTimeout: Int): ByteArray {
        val url = URL("https://${urlHost()}:${endpoint.port}$path")
        val conn = url.openConnection() as HttpsURLConnection
        SyncTls.applyTo(conn, ctx, socketFactory)
        conn.requestMethod = method
        conn.setRequestProperty("Connection", "close")
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeout
        conn.instanceFollowRedirects = false
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val status = try {
            conn.responseCode
        } catch (e: IOException) {
            conn.disconnect()
            throw e
        }
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val data = try {
            stream?.readBytes() ?: ByteArray(0)
        } finally {
            conn.disconnect()
        }
        if (status !in 200..299) {
            val (code, message) = parseError(data, status)
            throw SyncRemoteException(code, message, status)
        }
        return data
    }

    private fun parseError(data: ByteArray, status: Int): Pair<String, String> {
        if (data.isEmpty()) return "http_$status" to ""
        return try {
            val text = data.toString(Charsets.UTF_8)
            val obj = json.parseToJsonElement(text) as? JsonObject
            val code = (obj?.get("error") as? JsonPrimitive)?.content
            val msg = (obj?.get("message") as? JsonPrimitive)?.content
            (code ?: "http_$status") to (msg ?: "")
        } catch (_: Exception) {
            val raw = data.toString(Charsets.UTF_8).trim().take(120)
            "http_$status" to raw
        }
    }
}

object SyncProbe {

    /** 并发探测候选地址，首个完成 TLS 握手并回话的地址立即胜出，避免死 IP 串行累加超时。 */
    fun findFirstReachable(hosts: List<String>, port: Int, ctx: SSLContext,
                           connectTimeoutMs: Int = 3000): SyncEndpoint? {
        val unique = hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return null
        if (unique.size == 1) {
            val ep = SyncEndpoint(unique[0], port)
            return try {
                SyncHttp(ep, ctx, connectTimeoutMs, 3000).getBytes("/sync/ping", 3000)
                ep
            } catch (_: Exception) {
                null
            }
        }
        val winner = AtomicReference<SyncEndpoint?>(null)
        val remaining = AtomicInteger(unique.size)
        val done = CountDownLatch(1)
        val threads = unique.map { host ->
            Thread {
                try {
                    val ep = SyncEndpoint(host, port)
                    SyncHttp(ep, ctx, connectTimeoutMs, 3000).getBytes("/sync/ping", 3000)
                    if (winner.compareAndSet(null, ep)) done.countDown()
                } catch (_: Exception) {
                } finally {
                    if (remaining.decrementAndGet() == 0) done.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        done.await(connectTimeoutMs + 500L, TimeUnit.MILLISECONDS)
        threads.forEach { if (winner.get() != null) it.interrupt() }
        return winner.get()
    }
}
