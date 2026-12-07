// 职责：安卓同步通道的双模式 TLS——配对模式只钉电脑证书指纹，同步模式再加客户端证书做 mTLS。

package com.pwgraph.android.core.sync

import java.io.ByteArrayInputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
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
        val got = SyncProtocol.sha256Hex(chain[0].encoded)
        if (!got.equals(expectedSha256.trim(), ignoreCase = true)) {
            throw CertificateException("电脑证书指纹不符：拿到 ${got.take(16)}…，期望 ${expectedSha256.take(16)}…")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

object SyncTls {

    /** 只放行局域网私网地址、IPv6 本地/ULA 地址与回环。 */
    val lanOnlyHostnameVerifier = HostnameVerifier { host, _ ->
        host == "127.0.0.1" || host == "localhost" || host == "::1" || isPrivateHost(host)
    }

    fun isPrivateHost(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (clean.isEmpty()) return false
        val parts = clean.split(".")
        if (parts.size == 4) {
            val nums = parts.map { it.toIntOrNull() ?: return false }
            if (nums.any { it < 0 || it > 255 }) return false
            return nums[0] == 10 ||
                (nums[0] == 172 && nums[1] in 16..31) ||
                (nums[0] == 192 && nums[1] == 168) ||
                nums[0] == 127
        }
        // IPv6 字面量（含冒号才解析，避免触发 DNS）
        if (!clean.contains(':')) return false
        return try {
            val addr = InetAddress.getByName(clean)
            if (addr is Inet6Address) {
                val b0 = addr.address[0].toInt() and 0xFF
                val isUla = (b0 and 0xFE) == 0xFC
                addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || isUla
            } else {
                isPrivateHost(addr.hostAddress ?: "")
            }
        } catch (_: Exception) {
            false
        }
    }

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
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            tune(inner.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket =
            tune(inner.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int,
                                  localAddress: InetAddress, localPort: Int): Socket =
            tune(inner.createSocket(address, port, localAddress, localPort))
    }

    fun applyTo(conn: HttpsURLConnection, ctx: SSLContext, factory: SSLSocketFactory = forceTls13(ctx)) {
        conn.sslSocketFactory = factory
        conn.hostnameVerifier = lanOnlyHostnameVerifier
    }

    fun fetchPeerCertPem(host: String, port: Int, ctx: SSLContext,
                         timeoutMs: Int = 4000): String {
        val raw = Socket()
        raw.connect(java.net.InetSocketAddress(host, port), timeoutMs)
        val socket = forceTls13(ctx).createSocket(raw, host, port, true) as SSLSocket
        try {
            socket.soTimeout = timeoutMs
            socket.startHandshake()
            val cert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: throw CertificateException("电脑没有出示证书")
            return AndroidSyncState.pemFromDer(cert.encoded, "CERTIFICATE")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
