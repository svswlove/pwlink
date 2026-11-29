// 职责：安卓同步通道的双模式 TLS——配对模式只钉电脑证书指纹，同步模式再加客户端证书做 mTLS。
// 设计初心：局域网里没有域名，主机名校验形同虚设。这里把「信任」收成一件事：
//          对端证书的 SHA-256 必须等于二维码/配对时记下的那一串，逐字节比。
//          客户端证书用内存 KeyStore 装载，JVM 单测与真机走同一套代码，不强依赖 AndroidKeyStore。
// 数据源与口径：证书 PEM 来自 AndroidSyncState；指纹口径为证书 DER 的 SHA-256（小写 hex）。
// 上下游调用关系：被 SyncHttp 与 SyncClient 使用；依赖 core/sync/SyncProtocol 的 sha256Hex。

package com.pwgraph.android.core.sync

import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** 强钉指纹的信任管理器：链上一张证书的指纹不对，握手就不成立。 */
class PinnedTrustManager(private val expectedSha256: String) : X509TrustManager {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("本客户端不校验服务端以外的证书")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain == null || chain.isEmpty()) throw CertificateException("电脑没有出示证书")
        val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
            .joinToString("") { "%02x".format(it) }
        if (!got.equals(expectedSha256.trim(), ignoreCase = true)) {
            throw CertificateException("电脑证书指纹不符：拿到 ${got.take(16)}…，期望 ${expectedSha256.take(16)}…")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

object SyncTls {

    /** 只放行局域网私网地址与回环；证书已经钉死，主机名只是第二道形式检查。 */
    val lanOnlyHostnameVerifier = HostnameVerifier { host, _ ->
        host == "127.0.0.1" || host == "localhost" || isPrivateHost(host)
    }

    fun isPrivateHost(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it < 0 || it > 255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 192 && nums[1] == 168) ||
            nums[0] == 127
    }

    /**
     * 构造 TLS 上下文。
     *
     * @param pcCertSha256 必须匹配的电脑证书指纹（小写 hex）
     * @param clientCertPem / clientKeyPem 给 null 就是配对模式（单向 TLS）
     */
    fun buildContext(pcCertSha256: String,
                     clientCertPem: String? = null,
                     clientKeyPem: String? = null): SSLContext {
        val trust: Array<TrustManager> = arrayOf(PinnedTrustManager(pcCertSha256))
        val keys: Array<KeyManager>? = if (clientCertPem != null && clientKeyPem != null) {
            arrayOf(buildKeyManager(clientCertPem, clientKeyPem))
        } else null
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(keys, trust, SecureRandom())
        return ctx
    }

    /** 把 PEM 证书与私钥装进内存 KeyStore，得到一个只服务于本次连接的 KeyManager。 */
    fun buildKeyManager(certPem: String, keyPem: String): KeyManager {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(
                AndroidSyncState.derFromPem(certPem))) as X509Certificate
        val privateKey = SelfSignedCert.loadPrivateKey(keyPem)
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        val password = CharArray(16) { ('a' + (it % 26)) }
        store.setKeyEntry("client", privateKey, password, arrayOf(cert))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(store, password)
        return kmf.keyManagers[0]
    }

    /** 强制 TLS 1.3 的 socket 工厂：服务端本来就只开 1.3，客户端跟着钉死，不留降级空间。 */
    fun forceTls13(ctx: SSLContext): SSLSocketFactory = object : SSLSocketFactory() {
        private val inner = ctx.socketFactory

        private fun tune(s: Socket): Socket {
            if (s is SSLSocket) s.enabledProtocols = arrayOf("TLSv1.3")
            return s
        }

        override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            tune(inner.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket =
            tune(inner.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress,
                                  localPort: Int): Socket =
            tune(inner.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress, port: Int): Socket =
            tune(inner.createSocket(host, port))
        override fun createSocket(address: java.net.InetAddress, port: Int,
                                  localAddress: java.net.InetAddress, localPort: Int): Socket =
            tune(inner.createSocket(address, port, localAddress, localPort))
    }

    fun applyTo(conn: HttpsURLConnection, ctx: SSLContext) {
        conn.sslSocketFactory = forceTls13(ctx)
        conn.hostnameVerifier = lanOnlyHostnameVerifier
    }

    /** 单独握一次手，把对方证书 PEM 拿回来——配对时要把电脑证书存下来给以后的 mTLS 用。 */
    fun fetchPeerCertPem(host: String, port: Int, ctx: SSLContext,
                         timeoutMs: Int = 4000): String {
        val raw = java.net.Socket()
        raw.connect(java.net.InetSocketAddress(host, port), timeoutMs)
        val socket = forceTls13(ctx).createSocket(raw, host, port, true) as SSLSocket
        try {
            socket.soTimeout = timeoutMs
            socket.startHandshake()
            val cert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: throw CertificateException("电脑没有出示证书")
            return java.util.Base64.getEncoder().encodeToString(cert.encoded)
                .chunked(64).joinToString("\n", prefix = "-----BEGIN CERTIFICATE-----\n",
                    postfix = "\n-----END CERTIFICATE-----\n")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
