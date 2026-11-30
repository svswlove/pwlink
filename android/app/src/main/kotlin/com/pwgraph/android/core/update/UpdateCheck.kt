// 职责：手机端「当前版本 + 检查更新」的全部逻辑——版本号解析与比较、GitHub Releases 响应解析、HTTP 查询。
// 设计初心：版本比较是「要不要提示更新」的唯一判据，必须与桌面端 version.py / app.py 同口径，
//           所以规则照抄那边（含末尾 0 归一、预发布排序、+build 忽略、解析失败一律判「不更新」不拿 0 兜底）。
// 数据源与口径：GitHub Releases API 的 tag（形如 v1.4.0 / v1.4.0-rc1 / v1.4.0+win64）；只读，不含任何库内数据。
// 上下游调用关系：被 ui/tools/ToolsAndSettingsScreen 的「关于」卡片调用；纯解析部分被 VersionRulesTest 覆盖。

package com.pwgraph.android.core.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

/** 查询地址与允许跳转的发布页前缀：写死在这里，避免任何一层被参数篡改成别的域名。 */
const val RELEASES_API_URL = "https://api.github.com/repos/svswlove/pwlink/releases/latest"

private const val RELEASE_URL_PREFIX = "https://github.com/svswlove/pwlink/"
private const val USER_AGENT = "PWLink-Android"
private const val TIMEOUT_MS = 5_000
private const val CACHE_MS = 60_000L

/** 检查结果。字段与桌面端 /api/update_check 一一对应，前端不必分支处理状态码。 */
data class UpdateResult(
    val current: String,
    val latest: String = "",
    val latestTag: String = "",
    val hasUpdate: Boolean = false,
    val url: String = "",
    val error: String = "",
)

/** 版本号解析与比较：与桌面端 version.py 语义逐条对齐，改动前先看那边的 tests/test_version.py。 */
object VersionRules {
    // 严格形态：可选前导 v/V，数字段，可选 -预发布，可选 +构建元数据
    private val VER_RE = Regex("^[vV]?(\\d+(?:\\.\\d+)*)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")
    private val PRE_TOKEN_RE = Regex("\\d+|[A-Za-z]+")

    /** 可比较的版本键：数字段、是否正式版、预发布段（kind=0 数字 / kind=1 字母）。 */
    data class Key(val nums: List<Int>, val isRelease: Boolean, val pre: List<Pair<Int, String>>)

    /** 解析版本串；非法串返回 null（绝不当成 0）。 */
    fun parse(text: String?): Key? {
        val raw = text?.trim().orEmpty()
        val m = VER_RE.matchEntire(raw) ?: return null
        val nums = m.groupValues[1].split(".").map { it.toIntOrNull() ?: return null }.toMutableList()
        // 末尾 0 忽略：1.4 == 1.4.0
        while (nums.size > 1 && nums.last() == 0) nums.removeAt(nums.size - 1)
        val pre = m.groupValues[2]
        if (pre.isEmpty()) return Key(nums.toList(), true, emptyList())
        val parts = PRE_TOKEN_RE.findAll(pre).map { tok ->
            val s = tok.value
            if (s[0].isDigit()) 0 to s else 1 to s.lowercase()
        }.toList()
        return Key(nums.toList(), false, parts)
    }

    /** candidate 是否严格新于 current；任一边解析不了都返回 false（不提示更新）。 */
    fun isNewer(candidate: String?, current: String?): Boolean {
        val c = parse(current) ?: return false
        val n = parse(candidate) ?: return false
        return compare(n, c) > 0
    }

    private fun compare(a: Key, b: Key): Int {
        // 数字段从前往后逐位比，短的一方如果前缀相同则算更旧（对应 Python 元组比较）
        val common = minOf(a.nums.size, b.nums.size)
        for (i in 0 until common) {
            val d = a.nums[i].compareTo(b.nums[i])
            if (d != 0) return d
        }
        if (a.nums.size != b.nums.size) return a.nums.size.compareTo(b.nums.size)
        // 同号时预发布排在前
        if (a.isRelease != b.isRelease) return if (a.isRelease) 1 else -1
        val pc = minOf(a.pre.size, b.pre.size)
        for (i in 0 until pc) {
            val (ka, va) = a.pre[i]
            val (kb, vb) = b.pre[i]
            val dk = ka.compareTo(kb)
            if (dk != 0) return dk
            val d = if (ka == 0) va.toLong().compareTo(vb.toLong()) else va.compareTo(vb)
            if (d != 0) return d
        }
        return a.pre.size.compareTo(b.pre.size)
    }
}

private val JSON = Json { ignoreUnknownKeys = true }

private fun errorResult(current: String, reason: String) =
    UpdateResult(current = current, error = "检查失败：$reason")

/** 取 JSON 字符串字段；数字也当文本用（与桌面端 _as_str 一致），布尔 / null / 对象一律当空。 */
private fun textField(obj: JsonObject, name: String): String {
    val el: JsonElement = obj[name] ?: return ""
    if (el is JsonNull || el !is JsonPrimitive) return ""
    val text = el.content
    if (!el.isString && (text == "true" || text == "false")) return ""
    return text.trim()
}

/** 把 GitHub Releases API 的响应体解析成界面要的字段（纯函数：不联网、不抛异常）。 */
fun parseLatestRelease(body: String, current: String): UpdateResult {
    val root = try {
        JSON.parseToJsonElement(body)
    } catch (_: Exception) {
        return errorResult(current, "返回内容不是合法 JSON")
    }
    if (root !is JsonObject) return errorResult(current, "响应格式异常")
    val tag = textField(root, "tag_name")
    if (tag.isEmpty()) return errorResult(current, "发布信息缺少版本号")
    val latest = if (tag.first() == 'v' || tag.first() == 'V') tag.substring(1) else tag
    var url = textField(root, "html_url")
    // 链接只认本仓库 Releases：上游若返回别处地址，宁可不给可点链接
    if (!url.startsWith(RELEASE_URL_PREFIX)) url = ""
    return UpdateResult(
        current = current,
        latest = latest,
        latestTag = tag,
        hasUpdate = VersionRules.isNewer(latest, current),
        url = url,
        error = "",
    )
}

private var cacheAt = 0L
private var cachePayload: UpdateResult? = null

/**
 * 查询最新发布版本：断网 / 超时 / HTTP 错 / JSON 坏一律折成 error 字段，绝不抛给界面。
 * 带 60 秒缓存——未登录 GitHub 每小时只有 60 次额度，连点按钮不该被算成刷接口。
 */
@Synchronized
fun fetchLatestRelease(current: String, timeoutMs: Int = TIMEOUT_MS, useCache: Boolean = true): UpdateResult {
    val now = System.currentTimeMillis()
    if (useCache) {
        val cached = cachePayload
        if (cached != null && now - cacheAt < CACHE_MS) return cached
    }
    val res = fetchUncached(current, timeoutMs)
    if (res.error.isEmpty()) {
        cacheAt = now
        cachePayload = res
    }
    return res
}

private fun fetchUncached(current: String, timeoutMs: Int): UpdateResult {
    var conn: HttpURLConnection? = null
    return try {
        conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "$USER_AGENT/$current")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) return errorResult(current, "GitHub 返回 HTTP $code")
        val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        parseLatestRelease(body, current)
    } catch (_: java.net.SocketTimeoutException) {
        errorResult(current, "网络不可用或超时")
    } catch (_: java.io.IOException) {
        errorResult(current, "网络不可用或超时")
    } catch (_: Exception) {
        errorResult(current, "网络请求异常")
    } finally {
        conn?.disconnect()
    }
}
