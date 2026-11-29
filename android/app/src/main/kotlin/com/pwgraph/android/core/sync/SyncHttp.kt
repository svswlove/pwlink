// 职责：安卓端的极简 HTTPS 客户端——只做同步协议要用的两件事（POST JSON、GET 二进制），
//      外加「按地址列表挨个短超时试连」的探测。
// 设计初心：不引第三方 HTTP 库。HttpsURLConnection 在 JVM 与真机上行为一致，装得下这点需求；
//          多引一个库就多一份审计面，也多一次「测试环境能跑、真机上不行」的机会。
//          超时分成两档：建连短（3 秒，为了多 IP 快切），读长（人工裁决可能要等）。
// 数据源与口径：全程 TLS 1.3；错误码与桌面 /sync/* 响应的 error 字段一致。
// 上下游调用关系：被 SyncClient 使用；依赖 SyncTls 构造好的 SSLContext。

package com.pwgraph.android.core.sync

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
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

    fun postJson(path: String, body: ByteArray): ByteArray =
        exchange("POST", path, body, readTimeoutMs)

    /** 人工裁决期间轮询用：读超时短，由外层循环控制总等待时间。 */
    fun postJsonShort(path: String, body: ByteArray = "{}".toByteArray()): ByteArray =
        exchange("POST", path, body, minOf(readTimeoutMs, 5_000))

    fun getBytes(path: String, readTimeout: Int = readTimeoutMs): ByteArray =
        exchange("GET", path, null, readTimeout)

    private fun exchange(method: String, path: String, body: ByteArray?, readTimeout: Int): ByteArray {
        val url = URL("https://${endpoint.host}:${endpoint.port}$path")
        val conn = url.openConnection() as HttpsURLConnection
        SyncTls.applyTo(conn, ctx)
        conn.requestMethod = method
        // 服务端是「一条连接一把钥匙」的设计：客户端不得复用到对端的第二条连接上。
        // 每次都明确关连接，宁可多一次握手，也不要让对端卡在 409 busy。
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
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(text)
                .let { it as? kotlinx.serialization.json.JsonObject }
            val code = obj?.get("error")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            val msg = obj?.get("message")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            (code ?: "http_$status") to (msg ?: "")
        } catch (_: Exception) {
            // 非 JSON 的错误体（例如并发保护直接回的 “server busy”）也要带出原文，
            // 否则真机/CI 上只能看到一句空的异常
            val raw = data.toString(Charsets.UTF_8).trim().take(120)
            "http_$status" to raw
        }
    }
}

object SyncProbe {

    /**
     * 按顺序试连，第一个能完成 TLS 握手并回话的地址胜出。
     * 虚拟网卡、已失效的旧地址会在这里被自然跳过——不靠猜，靠试。
     */
    fun findFirstReachable(hosts: List<String>, port: Int, ctx: SSLContext,
                           connectTimeoutMs: Int = 3000): SyncEndpoint? {
        for (host in hosts.distinct()) {
            val ep = SyncEndpoint(host, port)
            try {
                val http = SyncHttp(ep, ctx, connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = 3000)
                http.getBytes("/sync/ping", readTimeout = 3000)
                return ep
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }
}
