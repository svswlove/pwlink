// 职责：钉住手机端「检查更新」的纯逻辑——版本比较语义与 Releases 响应解析，全程不联网。
// 设计初心：用例与桌面端 tests/test_version.py 逐条对应；两端口径一旦分叉，同一个版本号会一端提示更新一端不提示，
//           所以这边故意把同样的边界都跑一遍（末尾 0、预发布排序、+build、非法串不拿 0 兜底）。
// 数据源与口径：被测代码 android/app/src/main/kotlin/com/pwgraph/android/core/update/UpdateCheck.kt。
// 上下游调用关系：被 :app:testDebugUnitTest 收集；网络分支不进单测（fetchLatestRelease 的 HTTP 部分）。

package com.pwgraph.android

import com.pwgraph.android.core.update.VersionRules
import com.pwgraph.android.core.update.parseLatestRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionRulesTest {
    private val cases = listOf(
        Triple("1.3.2", "1.3.1", true),
        Triple("1.3.1", "1.3.2", false),
        Triple("1.3.10", "1.3.1", true),
        Triple("1.3.1", "1.3.10", false),
        Triple("v1.3.1", "1.3.1", false),
        Triple("1.3.1", "V1.3.1", false),
        Triple("1.3.1-rc", "1.3.1", false), // 预发布比同号正式版旧
        Triple("1.3.1", "1.3.1-rc", true),
        Triple("1.4", "1.4.0", false), // 末尾 0 不算差异
        Triple("1.4.0", "1.4", false),
        Triple("", "", false),
        Triple("", "1.0", false),
        Triple("abc", "1.0", false),
        Triple("1.0", "abc", false), // 解析不了的串不提示更新
        Triple("1.3.2-rc1", "1.3.1", true),
        Triple("1.3.2-rc2", "1.3.2-rc1", true),
        Triple("1.3.2-rc1", "1.3.2-rc10", false),
        Triple("1.3.2-beta", "1.3.2-rc1", false), // beta 排在 rc 前
        Triple("v1.3.2+win64", "1.3.1", true), // +build 元数据忽略
        Triple("1.3.2+win64", "1.3.2", false),
    )

    @Test
    fun isNewer_matches_desktop_semantics() {
        for ((candidate, current, expected) in cases) {
            assertEquals("isNewer($candidate, $current)", expected, VersionRules.isNewer(candidate, current))
        }
    }

    @Test
    fun parse_normalizes_prefix_and_trailing_zeros() {
        assertEquals(VersionRules.parse("1.3.1"), VersionRules.parse("v1.3.1"))
        assertEquals(VersionRules.parse("1.4.0"), VersionRules.parse("1.4"))
        assertTrue(VersionRules.parse("1.3.1-rc")!!.isRelease.not())
        assertEquals(
            "1.3.10 应大于 1.3.1",
            true,
            VersionRules.isNewer("1.3.10", "1.3.1"),
        )
    }

    @Test
    fun parse_rejects_garbage_without_raising() {
        assertNull(VersionRules.parse(""))
        assertNull(VersionRules.parse(null))
        assertNull(VersionRules.parse("nightly"))
        assertNull(VersionRules.parse("1.x.3")) // 非数字段直接判无效，不用 0 冒充
        assertNull(VersionRules.parse("abc"))
    }

    @Test
    fun parse_accepts_current_app_version_shape() {
        // 打包脚本注入的版本名可能是 1.4.0 / ci-63（分支构建）两种形态：前者必须能比，后者判无效即可
        assertNotNull(VersionRules.parse("1.4.0"))
        assertNull(VersionRules.parse("ci-63"))
    }
}

class ReleasePayloadTest {
    private val goodBody = """
        {"tag_name":"v1.3.2","html_url":"https://github.com/svswlove/pwlink/releases/tag/v1.3.2","extra":1}
    """.trimIndent()

    @Test
    fun parses_normal_body() {
        val out = parseLatestRelease(goodBody, "1.3.1")
        assertEquals("1.3.1", out.current)
        assertEquals("1.3.2", out.latest)
        assertEquals("v1.3.2", out.latestTag)
        assertTrue(out.hasUpdate)
        assertEquals("https://github.com/svswlove/pwlink/releases/tag/v1.3.2", out.url)
        assertEquals("", out.error)
    }

    @Test
    fun same_version_reports_no_update() {
        val out = parseLatestRelease(goodBody, "1.3.2")
        assertFalse(out.hasUpdate)
        assertEquals("", out.error)
    }

    @Test
    fun fixed_future_version_always_newer() {
        // 999 远高于任何真实版本，避免发版上调后这条断言失去意义
        val out = parseLatestRelease("""{"tag_name":"v999.0.0"}""", "1.4.0")
        assertTrue(out.hasUpdate)
    }

    @Test
    fun foreign_url_is_dropped() {
        val out = parseLatestRelease("""{"tag_name":"v1.3.2","html_url":"https://example.com/x"}""", "1.3.1")
        assertEquals("1.3.2", out.latest)
        assertEquals("", out.url)
        assertEquals("", out.error)
    }

    @Test
    fun bad_bodies_fold_into_error() {
        val bad = listOf(
            """{"html_url":"https://example.com"}""", // 缺 tag_name
            """{"tag_name":""}""",
            """{"tag_name":null}""",
            """[]""",
            """"v1.3.2"""",
            "not json at all",
        )
        for (body in bad) {
            val out = parseLatestRelease(body, "1.3.1")
            assertEquals(body, "1.3.1", out.current)
            assertEquals(body, "", out.latest)
            assertEquals(body, "", out.latestTag)
            assertFalse(body, out.hasUpdate)
            assertEquals(body, "", out.url)
            assertTrue(body, out.error.startsWith("检查失败："))
        }
    }
}
