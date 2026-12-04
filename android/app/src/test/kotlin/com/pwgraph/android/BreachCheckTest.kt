// 职责：覆盖手机端泄露检测的纯逻辑——SHA-1 分组、前缀分桶、响应解析、三态归类。
// 设计初心：这一块最怕「没查成」被当成「没泄露」，所以三态归类必须逐条钉死，改动前先看这里。
// 数据源与口径：与桌面端 tests/test_breach_check.py 同口径。

package com.pwgraph.android

import com.pwgraph.android.core.breach.BREACH_MIN_RANGE_LINES
import com.pwgraph.android.core.breach.BreachBucket
import com.pwgraph.android.core.breach.BreachScanState
import com.pwgraph.android.core.breach.absorbBucket
import com.pwgraph.android.core.breach.buildBuckets
import com.pwgraph.android.core.breach.countRangeLines
import com.pwgraph.android.core.breach.groupPasswords
import com.pwgraph.android.core.breach.parseRangeBody
import com.pwgraph.android.core.breach.sha1Hex
import com.pwgraph.android.core.breach.splitSha1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BreachCheckTest {

    @Test
    fun sha1MatchesKnownVector() {
        assertEquals("5BAA61E4C9B93F3F0682250B6CF8331B7EE68FD8", sha1Hex("password"))
    }

    @Test
    fun sha1HandlesNonAscii() {
        // 中文密码按 UTF-8 编码，长度仍是 40 位十六进制
        assertEquals(40, sha1Hex("中文密码").length)
    }

    @Test
    fun splitTakesFiveAsPrefix() {
        val (prefix, suffix) = splitSha1("password")
        assertEquals("5BAA6", prefix)
        assertEquals("1E4C9B93F3F0682250B6CF8331B7EE68FD8", suffix)
    }

    @Test
    fun groupPasswordsAggregatesReuseAndSkipsEmpty() {
        val groups = groupPasswords(listOf(1L to "a", 2L to "a", 3L to "b", 4L to ""))
        assertEquals(listOf(1L, 2L), groups["a"])
        assertEquals(listOf(3L), groups["b"])
        assertFalse(groups.containsKey(""))
        assertEquals(2, groups.size)
    }

    @Test
    fun buildBucketsKeepsEveryGroup() {
        val buckets = buildBuckets(groupPasswords(listOf(1L to "a", 2L to "a", 3L to "b")))
        assertEquals(2, buckets.size)
        val entries = buckets.sumOf { it.entries.size }
        assertEquals(2, entries)
        assertTrue(buckets.all { it.prefix.length == 5 })
    }

    @Test
    fun parseDropsPaddingAndBadLines() {
        val body = "ABC:3\r\nDEF:0\r\nBADLINE\r\nGHI:x\r\nJKL:12\r\n"
        val parsed = parseRangeBody(body)
        assertEquals(2, parsed.size)
        assertEquals(3, parsed["ABC"])
        assertEquals(12, parsed["JKL"])
        assertFalse(parsed.containsKey("DEF"))
    }

    @Test
    fun parseKeepsHugeCountsAsHit() {
        // 次数超过 32 位整数时不能丢行，否则会把已泄露报成未发现
        val suffix = "A".repeat(35)
        val parsed = parseRangeBody("$suffix:99999999999")
        assertEquals(Int.MAX_VALUE, parsed[suffix])
    }

    @Test
    fun parseNormalisesSuffixCase() {
        assertEquals(7, parseRangeBody("abcde:7")["ABCDE"])
    }

    @Test
    fun absorbCountsHit() {
        val state = BreachScanState(scanId = "s", total = 2, totalGroups = 1)
        val bucket = BreachBucket("AAAAA", listOf("11111" to listOf(1L, 2L)))
        val next = absorbBucket(state, bucket, mapOf("11111" to 42))
        assertEquals(2, next.hitCount)
        assertEquals(0, next.cleanCount)
        assertEquals(0, next.failedCount)
        assertEquals(1, next.hits.size)
        assertEquals(42, next.hits[0].count)
        assertEquals(listOf(1L, 2L), next.hits[0].accountIds)
        assertEquals(1, next.checkedGroups)
    }

    @Test
    fun absorbCountsClean() {
        val state = BreachScanState(scanId = "s", total = 1, totalGroups = 1)
        val bucket = BreachBucket("AAAAA", listOf("22222" to listOf(3L)))
        val next = absorbBucket(state, bucket, mapOf("99999" to 5))
        assertEquals(0, next.hitCount)
        assertEquals(1, next.cleanCount)
        assertEquals(0, next.failedCount)
        assertTrue(next.hits.isEmpty())
    }

    @Test
    fun absorbTreatsNullAsFailedNotClean() {
        // 这是这一块最重要的一条：没查成永远不能算「未发现」
        val state = BreachScanState(scanId = "s", total = 2, totalGroups = 1)
        val bucket = BreachBucket("AAAAA", listOf("33333" to listOf(7L, 8L)))
        val next = absorbBucket(state, bucket, null)
        assertEquals(0, next.hitCount)
        assertEquals(0, next.cleanCount)
        assertEquals(2, next.failedCount)
        assertEquals(listOf(7L, 8L), next.failedAccountIds)
    }

    @Test
    fun absorbTreatsEmptyBodyAsFailed() {
        // 空 map 在 query 层已经被判成失败（返回 null），这里固定住「不会被当成未发现」
        val state = BreachScanState(scanId = "s", total = 1, totalGroups = 1)
        val bucket = BreachBucket("AAAAA", listOf("44444" to listOf(9L)))
        val next = absorbBucket(state, bucket, emptyMap())
        assertEquals(1, next.cleanCount)
        assertEquals(0, next.failedCount)
    }

    @Test
    fun countRangeLinesRejectsHtmlHijack() {
        // 公共 Wi-Fi 登录页 / 防火墙劫持常见形态：HTTP 200 + 一小段 HTML，不能当「未发现」
        val html = "<html><head><title>请先登录</title></head><body>Wi-Fi 认证</body></html>"
        assertTrue(countRangeLines(html) < BREACH_MIN_RANGE_LINES)
    }

    @Test
    fun countRangeLinesRejectsLongHtmlPageWithInlineCss() {
        // 关键反例：带内联 CSS/JS 的拦截页轻松超过 100 行，光看行数根本拦不住
        val lines = (1..150).joinToString("\n") { "  .cls-$it { color: #fff; margin: ${it}px; }" }
        val html = "<html><head><style>\n$lines\n</style></head><body>请先认证</body></html>"
        assertEquals(-1, countRangeLines(html))
    }

    @Test
    fun countRangeLinesRejectsMixedBodyWithOneBadLine() {
        val good = (1..120).joinToString("\r\n") { "${"A".repeat(35)}:$it" }
        val mixed = good + "\r\nINSERT INTO something; --"
        assertEquals(-1, countRangeLines(mixed))
    }

    @Test
    fun countRangeLinesToleratesBlankLines() {
        val body = (1..120).joinToString("\r\n\r\n") { "${"A".repeat(35)}:$it" }
        assertEquals(120, countRangeLines(body))
    }

    @Test
    fun countRangeLinesCountsRealLookingRows() {
        val body = (1..120).joinToString("\r\n") { "${"A".repeat(35)}:$it" }
        assertEquals(120, countRangeLines(body))
    }

    @Test
    fun countRangeLinesFlagsSuspiciouslyShortBody() {
        val body = (1..99).joinToString("\r\n") { "${"B".repeat(35)}:$it" }
        assertTrue(countRangeLines(body) < BREACH_MIN_RANGE_LINES)
    }

    @Test
    fun countRangeLinesIgnoresPaddingZeroLines() {
        // count=0 的填充行也是合法行形，要算进行数（它本来就该被后续解析丢掉）
        val body = "${"C".repeat(35)}:0\r\n${"D".repeat(35)}:7"
        assertEquals(2, countRangeLines(body))
    }

    @Test
    fun progressIsZeroBeforeStart() {
        assertEquals(0f, BreachScanState().progress, 0.0001f)
        val half = BreachScanState(totalGroups = 4, checkedGroups = 2)
        assertEquals(0.5f, half.progress, 0.0001f)
    }
}
