// 职责：实现 RFC 6238 TOTP 动态口令计算与 otpauth://totp/... URI / Base32 密钥解析。
// 设计初心：纯 Kotlin 离线实现，不依赖任何第三方 TOTP 库与网络时间服务。
// 数据源与口径：参数范围（SHA1/SHA256/SHA512、6~8 位、1~300 秒周期）与桌面端 security.py 完全对齐。
// 上下游调用关系：被 VaultRepository（详情/验证器批量算码）与验证器界面调用，覆盖 RFC 6238 向量单测。

package com.pwgraph.android.core.crypto

import com.pwgraph.android.core.model.TotpCodeResult
import com.pwgraph.android.core.model.TotpMeta
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor
import kotlin.math.pow

object TotpEngine {

    fun parseTotpSecret(raw: String?): TotpMeta {
        val s = (raw ?: "").trim()
        if (s.isEmpty()) {
            throw IllegalArgumentException("TOTP 密钥不能为空")
        }

        var digits = 6
        var period = 30
        var algorithm = "SHA1"
        var issuer = ""
        var label = ""
        var secretB32: String

        if (s.lowercase().startsWith("otpauth://")) {
            val uri = try {
                URI(s)
            } catch (e: Exception) {
                throw IllegalArgumentException("otpauth URI 格式无效", e)
            }
            if (!uri.host.equals("totp", ignoreCase = true)) {
                throw IllegalArgumentException("目前仅支持 otpauth://totp/ 类型动态口令")
            }
            val queryParams = parseQuery(uri.rawQuery ?: "")
            secretB32 = (queryParams["secret"] ?: "").trim()
            val rawPath = (uri.rawPath ?: "").trimStart('/')
            label = percentDecode(rawPath)
            issuer = (queryParams["issuer"] ?: "").trim()
            if (queryParams.containsKey("digits")) {
                digits = queryParams["digits"]?.toIntOrNull()
                    ?: throw IllegalArgumentException("TOTP digits 参数无效")
            }
            if (queryParams.containsKey("period")) {
                period = queryParams["period"]?.toIntOrNull()
                    ?: throw IllegalArgumentException("TOTP period 参数无效")
            }
            if (queryParams.containsKey("algorithm")) {
                algorithm = (queryParams["algorithm"] ?: "SHA1").trim().uppercase()
            }
        } else {
            secretB32 = s
        }

        val clean = secretB32.replace(Regex("[\\s\\-]+"), "").uppercase()
        if (clean.isEmpty()) {
            throw IllegalArgumentException("TOTP Base32 密钥为空")
        }
        val keyBytes = decodeBase32(clean)
        if (keyBytes.size < 8) {
            throw IllegalArgumentException("TOTP 密钥长度过短")
        }
        if (digits !in 6..8) {
            throw IllegalArgumentException("TOTP 位数仅支持 6~8 位")
        }
        if (period <= 0 || period > 300) {
            throw IllegalArgumentException("TOTP 周期必须在 1~300 秒之间")
        }
        if (algorithm !in setOf("SHA1", "SHA256", "SHA512")) {
            throw IllegalArgumentException("TOTP 算法仅支持 SHA1/SHA256/SHA512")
        }

        return TotpMeta(
            secret = clean,
            keyBytes = keyBytes,
            digits = digits,
            period = period,
            algorithm = algorithm,
            issuer = issuer,
            label = label,
        )
    }

    fun generateTotp(
        rawSecret: String,
        nowSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): TotpCodeResult = generateTotpFromMeta(parseTotpSecret(rawSecret), nowSeconds)

    fun generateTotpFromMeta(
        meta: TotpMeta,
        nowSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): TotpCodeResult {
        val period = meta.period
        val counter = floor(nowSeconds / period.toDouble()).toLong()
        val remRaw = period - (nowSeconds.toLong() % period)
        val remaining = if (remRaw <= 0) period else remRaw.toInt()

        val jcaAlgo = when (meta.algorithm) {
            "SHA256" -> "HmacSHA256"
            "SHA512" -> "HmacSHA512"
            else -> "HmacSHA1"
        }
        val msg = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance(jcaAlgo)
        mac.init(SecretKeySpec(meta.keyBytes, jcaAlgo))
        val digest = mac.doFinal(msg)
        val offset = digest.last().toInt() and 0x0F
        val codeInt = ((digest[offset].toInt() and 0x7F) shl 24) or
            ((digest[offset + 1].toInt() and 0xFF) shl 16) or
            ((digest[offset + 2].toInt() and 0xFF) shl 8) or
            (digest[offset + 3].toInt() and 0xFF)
        val mod = 10.0.pow(meta.digits).toInt()
        val code = (codeInt % mod).toString().padStart(meta.digits, '0')
        return TotpCodeResult(
            code = code,
            remaining = remaining,
            period = period,
            digits = meta.digits,
            algorithm = meta.algorithm,
        )
    }

    private fun percentDecode(raw: String): String {
        if ('%' !in raw) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(utf8)
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val map = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val rawK = if (idx >= 0) pair.substring(0, idx) else pair
            val rawV = if (idx >= 0) pair.substring(idx + 1) else ""
            val k = URLDecoder.decode(rawK, Charsets.UTF_8.name())
            val v = URLDecoder.decode(rawV, Charsets.UTF_8.name())
            if (!map.containsKey(k)) {
                map[k] = v
            }
        }
        return map
    }

    private fun decodeBase32(input: String): ByteArray {
        val noPad = input.trimEnd('=')
        if (noPad.isEmpty()) return ByteArray(0)
        if ((noPad.length % 8) in setOf(1, 3, 6)) {
            throw IllegalArgumentException("TOTP 密钥不是合法的 Base32 编码")
        }
        val out = ByteArrayOutputStream()
        var buffer = 0
        var bitsLeft = 0
        for (ch in noPad) {
            val val5 = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in '2'..'7' -> (ch - '2') + 26
                else -> throw IllegalArgumentException("TOTP 密钥不是合法的 Base32 编码")
            }
            buffer = (buffer shl 5) or val5
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.write((buffer shr bitsLeft) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
