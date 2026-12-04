// 职责：手机端「密码泄露在线体检」的纯逻辑——SHA-1 分组、HIBP Pwned Passwords 前缀桶查询、响应解析、三态归类。
// 设计初心：明文密码与完整哈希绝不离开设备，只发 SHA-1 前 5 位；任何「没查成」（超时 / HTTP 错 / 响应超长 / 空体）
//           都必须单独成一堆报出来，绝不能并进「未发现」——那等于把已泄露的密码显示成安全。
// 数据源与口径：https://api.pwnedpasswords.com/range/{前5位}，请求头带 Add-Padding: true（服务端会混入 count=0 的填充行），
//           与桌面端 breach_check.py 逐条对齐；响应里不含账号、网址、明文密码。
// 上下游调用关系：被 PwGraphViewModel.startBreachScan 调用；纯解析部分由 BreachCheckTest 覆盖。

package com.pwgraph.android.core.breach

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** HIBP 前缀桶接口：免费、无 API Key、不限速，但对缺少 User-Agent 的请求直接回 403。 */
const val HIBP_RANGE_URL = "https://api.pwnedpasswords.com/range/"
const val HIBP_USER_AGENT = "PWLink-Android"

/** 单桶超时：宁可判「没查成」让用户重试，也不许拖住整轮扫描。 */
const val BREACH_TIMEOUT_MS = 5_000

/** 并发上限与批次抖动：压住 Cloudflare 挑战概率，同时打散流量特征。 */
const val BREACH_CONCURRENCY = 3

/** 单次响应读取上限（带 padding 后约 800~1000 行、几十 KB；512 KB 是防恶意响应的硬顶）。 */
const val BREACH_MAX_BODY_BYTES = 512 * 1024

/**
 * 一个正常的桶响应至少这么多行。
 *
 * 开着 Add-Padding 时官方稳定返回 800~1000 行；公共 Wi-Fi 登录页、防火墙或代理劫持常回
 * HTTP 200 + 一小段 HTML，只靠「非空、不超限」拦不住它。行数不够一律当「没查成」，
 * 绝不能让它白白落进「未发现」那堆——那等于把已泄露的密码报成安全。
 */
const val BREACH_MIN_RANGE_LINES = 100

const val BREACH_STATUS_IDLE = "idle"
const val BREACH_STATUS_RUNNING = "running"
const val BREACH_STATUS_DONE = "done"
const val BREACH_STATUS_CANCELLED = "cancelled"

private const val HEX = "0123456789ABCDEF"

/** 密码 → 大写 40 位 SHA-1 十六进制串。只在本机内存里算，算完只取前 5 位出网。 */
fun sha1Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(40)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
    }
    return sb.toString()
}

/** 拆成 HIBP 要的形态：5 位前缀（发出去）+ 35 位后缀（留在本地比对）。 */
fun splitSha1(password: String): Pair<String, String> {
    val hex = sha1Hex(password)
    return hex.substring(0, 5) to hex.substring(5)
}

/**
 * 把 (账号 id, 明文) 聚成 {明文: [账号 id]}：同一密码只查一次，命中后天然就是「连坐清单」。
 * 明文只在这个 map 的键上停留，扫描结束即随状态一起丢弃，不落盘、不进日志。
 */
fun groupPasswords(pairs: List<Pair<Long, String>>): Map<String, List<Long>> {
    val groups = LinkedHashMap<String, MutableList<Long>>()
    for ((id, plain) in pairs) {
        if (plain.isEmpty()) continue
        groups.getOrPut(plain) { mutableListOf() }.add(id)
    }
    groups.values.forEach { it.sort() }
    return groups
}

/** 一个待查桶：前缀 + 落在该桶里的若干 (后缀, 账号 id 列表)。 */
data class BreachBucket(val prefix: String, val entries: List<Pair<String, List<Long>>>)

/** {明文: [id]} → 按 5 位前缀分桶。不同密码撞同一前缀（极少数）时并进同一桶，一次请求覆盖。 */
fun buildBuckets(groups: Map<String, List<Long>>): List<BreachBucket> {
    val map = LinkedHashMap<String, MutableList<Pair<String, List<Long>>>>()
    for ((plain, ids) in groups) {
        val (prefix, suffix) = splitSha1(plain)
        map.getOrPut(prefix) { mutableListOf() }.add(suffix to ids)
    }
    return map.map { (prefix, entries) -> BreachBucket(prefix, entries) }
}

/**
 * 解析 SUFFIX:COUNT 文本。开着 Add-Padding 时响应里混有 count=0 的随机填充行，必须丢掉；
 * 坏行直接跳过，不让一条脏数据毁掉整桶结果。
 */
fun parseRangeBody(text: String): Map<String, Int> {
    val out = HashMap<String, Int>()
    for (line in text.lineSequence()) {
        val idx = line.indexOf(':')
        if (idx <= 0) continue
        val suffix = line.substring(0, idx).trim().uppercase()
        val countText = line.substring(idx + 1).trim()
        if (suffix.isEmpty() || countText.isEmpty()) continue
        // 超大次数（超过 32 位整数）不能丢：丢了就等于把已泄露报成未发现，
        // 统一归成 Int.MAX_VALUE——语义仍为「命中且次数极多」。
        val count = countText.toIntOrNull()
            ?: countText.toLongOrNull()?.let { Int.MAX_VALUE }
            ?: continue
        if (count > 0) out[suffix] = count
    }
    return out
}

private val HIBP_LINE = Regex("^[0-9A-Fa-f]{35}:\\d+$")

/**
 * 统计响应里有多少条合法行；只要出现一条非空的不合法行，返回 -1 表示整份响应不可信。
 *
 * 不能只看「行数够多」：捕获门户、企业代理拦截页、WAF 挑战页带着内联 CSS/JS，
 * 轻松超过几百行。必须逐行硬校验 `35位Hex:数字`，才挡得住 HTTP 200 的脏页。
 * 空行跳过（末尾换行是常态），必须校验的是每一条非空行。
 */
fun countRangeLines(text: String): Int {
    var n = 0
    for (raw in text.lineSequence()) {
        val line = raw.trimEnd('\r').trim()
        if (line.isEmpty()) continue
        if (!HIBP_LINE.matches(line)) return -1
        n++
    }
    return n
}

/** 读满 cap 字节就停；超限返回 null（调用方判失败），绝不悄悄截断。 */
private fun readCapped(input: InputStream, cap: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val chunk = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        total += n
        if (total > cap) return null
        out.write(chunk, 0, n)
    }
    return out.toByteArray()
}

/**
 * 查一个前缀桶，返回 {后缀: 泄露次数}；任何异常返回 null 表示「这一次没查成」。
 *
 * 刻意不打印、不把 URL 拼进异常消息：Java 的 HttpURLConnection 异常与堆栈都可能带完整请求地址，
 * 一旦落进 logcat 或崩溃报告，`/range/XXXXX` 这串就等于泄露了密码前缀。
 */
fun queryHibpPrefix(prefix: String, timeoutMs: Int = BREACH_TIMEOUT_MS): Map<String, Int>? {
    if (prefix.isEmpty()) return null
    var conn: HttpURLConnection? = null
    return try {
        conn = (URL(HIBP_RANGE_URL + prefix).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", HIBP_USER_AGENT)
            setRequestProperty("Add-Padding", "true")
        }
        if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
        val raw = conn.inputStream.use { readCapped(it, BREACH_MAX_BODY_BYTES) } ?: return null
        val body = String(raw, Charsets.UTF_8)
        // 先验形状：任何一条非空行不合格式，或合法行不够多，一律判「没查成」
        if (countRangeLines(body) < BREACH_MIN_RANGE_LINES) return null
        val parsed = parseRangeBody(body)
        // 开着 Add-Padding 时每个桶应有 800~1000 行，解不出东西只能是异常，当失败处理。
        if (parsed.isEmpty()) null else parsed
    } catch (_: Throwable) {
        // 超时 / 403 / 503 / TLS / DNS 一律算「没查成」，由调用方计数。
        null
    } finally {
        runCatching { conn?.disconnect() }
    }
}

/** 命中组：只带泄露次数与账号 id，不带明文、不带哈希、不带前缀。 */
data class BreachHit(val count: Int, val accountIds: List<Long>)

/** 一轮扫描的内存态。锁库即整体丢弃，连「上次检测时间」都不留。 */
data class BreachScanState(
    val scanId: String = "",
    val status: String = BREACH_STATUS_IDLE,
    val total: Int = 0,
    val totalGroups: Int = 0,
    val checkedGroups: Int = 0,
    val hitCount: Int = 0,
    val cleanCount: Int = 0,
    val failedCount: Int = 0,
    val hits: List<BreachHit> = emptyList(),
    val failedAccountIds: List<Long> = emptyList(),
) {
    /** 进度百分比（按桶算），供进度条用。 */
    val progress: Float
        get() = if (totalGroups <= 0) 0f else (checkedGroups.toFloat() / totalGroups).coerceIn(0f, 1f)
}

/** 把一批「解密失败 / 读不出来」的账号并入「没查成」那一堆，绝不静默蒸发。 */
fun BreachScanState.addFailed(ids: List<Long>): BreachScanState =
    if (ids.isEmpty()) {
        this
    } else {
        copy(failedCount = failedCount + ids.size, failedAccountIds = failedAccountIds + ids)
    }

/**
 * 把一桶的查询结果并进状态：命中 / 未发现 / 没查成 三堆分开计数。
 *
 * `found == null` 表示这一桶没查成（超时 / HTTP 错 / 响应超长）——桶里所有账号都归「未检测」，
 * 绝不能当成未泄露，否则就是拿「没查」冒充「安全」。
 */
fun absorbBucket(state: BreachScanState, bucket: BreachBucket, found: Map<String, Int>?): BreachScanState {
    var hitCount = state.hitCount
    var cleanCount = state.cleanCount
    var failedCount = state.failedCount
    val hits = state.hits.toMutableList()
    val failed = state.failedAccountIds.toMutableList()
    for ((suffix, ids) in bucket.entries) {
        if (found == null) {
            failedCount += ids.size
            failed.addAll(ids)
            continue
        }
        val count = found[suffix] ?: 0
        if (count > 0) {
            hitCount += ids.size
            hits.add(BreachHit(count, ids))
        } else {
            cleanCount += ids.size
        }
    }
    return state.copy(
        checkedGroups = state.checkedGroups + 1,
        hitCount = hitCount,
        cleanCount = cleanCount,
        failedCount = failedCount,
        hits = hits,
        failedAccountIds = failed,
    )
}
