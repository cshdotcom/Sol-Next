/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * **Sol Next v9.5.0 — Scriptable Multi-Tab Batch Browser Contract (`browser_agent`)**
 *
 * Replicates Antigravity's ultra-fast browser execution model directly on Android:
 *  1. **Protocol-First HTTP Fast-Path (`HTTP_FETCH`)**: static pages, docs, RSS, JSON APIs bypass
 *     WebView completely (`< 150ms`, zero rendering overhead).
 *  2. **Atomic Batch DOM Execution (`batch`)**: executes `open -> wait_selector -> fill -> click ->
 *     dom_snapshot` inside ONE single LLM tool call instead of 5-6 screenshot round-trips.
 *  3. **Compact Numbered DOM Snapshots**: emits `[0] <input>`, `[1] <button>`, `[2] <a>` + main text
 *     (`~90%` fewer tokens than raw HTML or repeated full-screen PNGs).
 *  4. **Fail-Closed SSRF, CAPTCHA & Payment Guard (`SolBrowserSafetyGuard`)**: immediately halts on
 *     private IPs, `file://`/`javascript:`, CAPTCHA/Turnstile challenges, or payment/password gates.
 */
interface SolHyperBrowserPort {
    suspend fun executeBatch(request: BrowserBatchRequest): BrowserBatchResult
    suspend fun listTabs(): List<BrowserTabInfo> = emptyList()
    suspend fun closeTab(tabId: String): Boolean = false
}

enum class BrowserStepOp {
    OPEN,
    DOM_SNAPSHOT,
    FILL,
    CLICK,
    EVAL_JS,
    EXTRACT_LINKS,
    EXTRACT_TABLES,
    WAIT_SELECTOR,
    HTTP_FETCH,
    BACK,
}

@Serializable
data class BrowserStep(
    val op: String,
    val url: String = "",
    val selector: String = "",
    val label: String = "",
    val value: String = "",
    val index: Int? = null,
    val script: String = "",
    val timeoutMs: Long = 10_000L,
    val maxItems: Int = 30,
)

@Serializable
data class BrowserBatchRequest(
    val tabId: String = "default",
    val steps: List<BrowserStep>,
    val desktopUa: Boolean = false,
    val timeoutMs: Long = 25_000L,
)

@Serializable
data class BrowserBlocker(
    val kind: String, // SSRF_BLOCKED | CAPTCHA_DETECTED | PAYMENT_SENSITIVE | RATE_LIMITED | AUTH_REQUIRED
    val reason: String,
)

@Serializable
data class BrowserTabInfo(
    val tabId: String,
    val url: String,
    val title: String,
    val lastUsedMs: Long,
)

@Serializable
data class BrowserBatchResult(
    val ok: Boolean,
    val tabId: String,
    val finalUrl: String = "",
    val title: String = "",
    val domSummary: String = "",
    val extractedJson: String = "",
    val blocker: BrowserBlocker? = null,
    val elapsedMs: Long = 0L,
    val stepLogs: List<String> = emptyList(),
    val usedHttpFastPath: Boolean = false,
) {
    fun toCompactToolOutput(maxChars: Int = 3_600): String = buildString {
        val mode = if (usedHttpFastPath) "HTTP直连" else "WebView批处理"
        append("[Browser/$mode tab=$tabId ${elapsedMs}ms] ")
        if (blocker != null) {
            append("BLOCKED(${blocker.kind}): ${blocker.reason}\n")
        } else if (ok) {
            append("✓ 成功")
            if (title.isNotBlank()) append(" · $title")
            if (finalUrl.isNotBlank()) append(" ($finalUrl)")
            append("\n")
        } else {
            append("✗ 未完全成功\n")
        }
        if (stepLogs.isNotEmpty()) {
            append("步骤: ").append(stepLogs.joinToString(" -> ")).append("\n")
        }
        if (extractedJson.isNotBlank()) {
            append("提取数据:\n").append(extractedJson.take(1_400)).append("\n")
        }
        if (domSummary.isNotBlank()) {
            append("页面摘要:\n").append(domSummary.take(maxChars))
        }
    }.trim().take(maxChars + 400)
}

/** Fail-closed URL, SSRF, CAPTCHA/Turnstile, and sensitive-page guard for `browser_agent`. */
object SolBrowserSafetyGuard {
    private val CAPTCHA_REGEX = Regex(
        "(recaptcha|hcaptcha|cf-turnstile|challenges\\.cloudflare\\.com|geetest|请进行安全验证|拖动滑块完成拼图|滑块验证|请按顺序点击|verify you are human|are you a robot|security verification|vercel security checkpoint)",
        RegexOption.IGNORE_CASE,
    )
    private val PAYMENT_REGEX = Regex(
        "(输入支付密码|确认支付|指纹支付|收银台|credit card number|cvv|cardholder|complete payment)",
        RegexOption.IGNORE_CASE,
    )
    private val RATE_LIMIT_REGEX = Regex(
        "(rate limit reached|too many requests|http 429|操作过于频繁|账户目前受到限制)",
        RegexOption.IGNORE_CASE,
    )

    private val NUMERIC_IPV4_LITERAL_REGEX = Regex("""^(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+)){0,3}$""", RegexOption.IGNORE_CASE)

    fun validateUrl(rawUrl: String): BrowserBlocker? {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) return BrowserBlocker("INVALID_URL", "URL 为空")
        val uri = runCatching { URI(clean) }.getOrNull()
            ?: return BrowserBlocker("INVALID_URL", "无法解析 URL：$clean")
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") {
            return BrowserBlocker("SSRF_BLOCKED", "安全策略仅允许 http/https 协议，已拦截：$scheme")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return BrowserBlocker("SSRF_BLOCKED", "安全策略禁止 URL 中携带凭据/userinfo：${uri.rawAuthority.orEmpty()}")
        }
        val rawHost = uri.host?.trim().orEmpty()
        if (rawHost.isEmpty()) return BrowserBlocker("INVALID_URL", "URL 缺少主机名")
        // Strip IPv6 brackets `[...]` and any `%zone` scope identifier before inspection!
        val host = rawHost
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (host.isEmpty()) return BrowserBlocker("INVALID_URL", "URL 缺少主机名")
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal") ||
            host == "metadata.google.internal" || host == "metadata.goog" || host == "instance-data" ||
            host == "0.0.0.0" || host == "::1" || host == "::" ||
            host.startsWith("127.") || host.startsWith("169.254.") ||
            SolMeshClient.isPrivateHost(host) ||
            isBlockedIpLiteral(host)
        ) {
            return BrowserBlocker("SSRF_BLOCKED", "安全策略禁止浏览器工具访问内网/环回地址：$rawHost")
        }
        return null
    }

    /**
     * Authoritative resolved-IP SSRF verifier (used for both literal checks and DNS-pinning against
     * DNS rebinding): returns `true` ONLY for globally routable public IPv4/IPv6 addresses.
     */
    fun isSafePublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return false
        }
        val b = addr.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false
            if (b0 == 169 && b1 == 254) return false // Link-local & cloud metadata 169.254.169.254
            if (b0 == 172 && b1 in 16..31) return false // RFC1918
            if (b0 == 192 && b1 == 168) return false // RFC1918
            if (b0 == 100 && b1 in 64..127) return false // CGNAT 100.64.0.0/10
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // Benchmark/testing 198.18.0.0/15
            return true
        }
        if (b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            // IPv6 ULA fc00::/7 (fc00..fdff), Link-Local fe80::/10, Site-Local fec0::/10, Multicast ff00::/8
            if ((b0 and 0xFE) == 0xFC) return false
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false
            if (b0 == 0xFF) return false
            // 6to4 prefix 2002::/16 encodes an IPv4 address in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                val embedded = runCatching { InetAddress.getByAddress(b.copyOfRange(2, 6)) }.getOrNull()
                    ?: return false
                return isSafePublicAddress(embedded)
            }
            // IPv4-mapped (::ffff:a.b.c.d) or IPv4-compatible (::a.b.c.d)
            val prefixZero10 = (0 until 10).all { b[it] == 0.toByte() }
            val isMapped = prefixZero10 && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
            val isCompat = prefixZero10 && b[10] == 0.toByte() && b[11] == 0.toByte()
            if (isMapped || isCompat) {
                val v4 = runCatching { InetAddress.getByAddress(b.copyOfRange(12, 16)) }.getOrNull()
                    ?: return false
                return isSafePublicAddress(v4)
            }
            return true
        }
        return false
    }

    /**
     * Pure-literal (zero DNS) IPv4/IPv6 SSRF classifier blocking loopback (`::1`, `127/8`),
     * unspecified (`::`, `0/8`), IPv4-mapped IPv6 (`::ffff:127.0.0.1`, `::ffff:10.0.0.1`, `::ffff:7f00:1`),
     * IPv6 ULA (`fc00::/7`), IPv6 link-local (`fe80::/10`), multicast, private RFC1918, CGNAT (`100.64/10`),
     * 6to4 private embeddings (`2002::/16`), and obfuscated decimal/hex single-integer IPv4 addresses.
     */
    internal fun isBlockedIpLiteral(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%').lowercase(Locale.ROOT)
        if (clean.isEmpty()) return true
        // Block obfuscated single-integer / hex / octal IPv4 literals (e.g. `2130706433`, `0x7f000001`, `0177.0.0.1`)
        if (NUMERIC_IPV4_LITERAL_REGEX.matches(clean)) {
            val parts = clean.split('.')
            if (parts.size != 4 || parts.any { it.startsWith("0x") || (it.length > 1 && it.startsWith("0")) }) {
                return true
            }
        }
        val isIpLiteral = clean.contains(':') || clean.all { it.isDigit() || it == '.' }
        if (!isIpLiteral) return false
        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return true
        return !isSafePublicAddress(addr)
    }

    fun inspectPageContent(url: String, title: String, bodyText: String): BrowserBlocker? {
        val sample = "$url $title ${bodyText.take(2_500)}"
        CAPTCHA_REGEX.find(sample)?.let { m ->
            return BrowserBlocker("CAPTCHA_DETECTED", "检测到人机验证/滑块门禁（${m.value}），已安全暂停并交由用户人工处理")
        }
        PAYMENT_REGEX.find(sample)?.let { m ->
            return BrowserBlocker("PAYMENT_SENSITIVE", "检测到支付/密码敏感页面（${m.value}），已按安全策略暂停交由用户亲自确认")
        }
        RATE_LIMIT_REGEX.find(sample)?.let { m ->
            return BrowserBlocker("RATE_LIMITED", "目标站点触发访问频控（${m.value}），已礼貌停止重试")
        }
        return null
    }
}

/** Parses LLM JSON `steps` array cleanly into typed [BrowserStep] list. */
object SolBrowserStepParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseSteps(rawJson: String): List<BrowserStep> {
        val clean = rawJson.trim()
        if (clean.isEmpty()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(clean).jsonArray
            arr.mapNotNull { el ->
                val o: JsonObject = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val op = o["op"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (op.isEmpty()) return@mapNotNull null
                BrowserStep(
                    op = op,
                    url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    selector = o["selector"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    label = o["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    value = o["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    index = o["index"]?.jsonPrimitive?.intOrNull,
                    script = o["script"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    timeoutMs = (o["timeout_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 10_000L).coerceIn(500L, 25_000L),
                    maxItems = (o["max_items"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(1, 80),
                )
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Protocol-First pure-JVM HTTP Fast Fetcher (`< 150ms` static page / JSON / docs reader).
 * Works on both Android AND host JVM unit tests (also serves as graceful fallback when WebView is unavailable).
 */
class SolFastHttpBrowserPort(
    private val allowLoopbackForTests: Boolean = false,
) : SolHyperBrowserPort {
    companion object {
        private const val MAX_REDIRECT_HOPS = 5
        private const val MAX_RESPONSE_BODY_BYTES = 2 * 1024 * 1024 // 2 MiB hard stream cap against OOM
    }

    private class SsrfBlockedException(message: String) : IOException(message)

    // Disable automatic redirects AND pin DNS validation so EVERY hop & resolved IP is SSRF-verified
    // (blocks DNS rebinding to 127.0.0.1 / 169.254.169.254 / RFC1918 / IPv6 ULA!).
    private val client = SolSharedHttp.baseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (!allowLoopbackForTests) {
                dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            val bracketed = if (':' in hostname && !hostname.startsWith("[")) "[$hostname]" else hostname
                            SolBrowserSafetyGuard.validateUrl("http://$bracketed/")?.let { blocked ->
                                throw SsrfBlockedException(blocked.reason)
                            }
                            val resolved = Dns.SYSTEM.lookup(hostname)
                            if (resolved.isEmpty() || resolved.any { !SolBrowserSafetyGuard.isSafePublicAddress(it) }) {
                                throw SsrfBlockedException("安全策略拦截内网/保留 IP DNS 解析：$hostname")
                            }
                            return resolved
                        }
                    },
                )
            }
        }
        .build()

    private fun readBoundedBodyUtf8(body: okhttp3.ResponseBody?): String {
        if (body == null) return ""
        return body.byteStream().use { stream ->
            val out = ByteArrayOutputStream(minOf(65_536, MAX_RESPONSE_BODY_BYTES))
            val buf = ByteArray(8_192)
            var total = 0
            while (total < MAX_RESPONSE_BODY_BYTES) {
                val want = minOf(buf.size, MAX_RESPONSE_BODY_BYTES - total)
                val n = stream.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private val titleRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val stripBlockRegex = Regex("""<(script|style|noscript|svg)[^>]*>[\s\S]*?</\1>""", RegexOption.IGNORE_CASE)
    private val tagRegex = Regex("""<[^>]+>""")
    private val linkRegex = Regex("""<a\s+[^>]*href=["']([^"'#]+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    override suspend fun executeBatch(request: BrowserBatchRequest): BrowserBatchResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val logs = mutableListOf<String>()
        var url = request.steps.firstOrNull { it.url.isNotBlank() }?.url.orEmpty()
        if (url.isBlank()) {
            return@withContext BrowserBatchResult(
                ok = false,
                tabId = request.tabId,
                elapsedMs = elapsedMs(t0),
                stepLogs = listOf("missing_url"),
            )
        }
        if (!allowLoopbackForTests) {
            SolBrowserSafetyGuard.validateUrl(url)?.let { blocked ->
                return@withContext BrowserBatchResult(
                    ok = false,
                    tabId = request.tabId,
                    finalUrl = url,
                    blocker = blocked,
                    elapsedMs = elapsedMs(t0),
                    stepLogs = listOf("blocked:${blocked.kind}"),
                    usedHttpFastPath = true,
                )
            }
        }

        val ua = if (request.desktopUa) {
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        } else {
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        }

        try {
            var currentUrl = url
            var hops = 0
            while (hops <= MAX_REDIRECT_HOPS) {
                val req = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "text/html,application/json,application/xml;q=0.9,*/*;q=0.8")
                    .build()

                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    url = resp.request.url.toString()
                    logs += "http_fetch($code)"

                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val location = resp.header("Location")?.trim().orEmpty()
                        if (location.isBlank() || hops >= MAX_REDIRECT_HOPS) {
                            return@withContext BrowserBatchResult(
                                ok = false,
                                tabId = request.tabId,
                                finalUrl = url,
                                domSummary = if (hops >= MAX_REDIRECT_HOPS) "重定向次数过多（>$MAX_REDIRECT_HOPS）" else "空重定向目标",
                                elapsedMs = elapsedMs(t0),
                                stepLogs = logs + "redirect_limit",
                                usedHttpFastPath = true,
                            )
                        }
                        val nextUrl = runCatching { URI(currentUrl).resolve(location).toString() }.getOrNull().orEmpty()
                        if (nextUrl.isBlank()) {
                            return@withContext BrowserBatchResult(
                                ok = false,
                                tabId = request.tabId,
                                finalUrl = url,
                                blocker = BrowserBlocker("INVALID_URL", "无效重定向地址：$location"),
                                elapsedMs = elapsedMs(t0),
                                stepLogs = logs + "blocked:INVALID_URL",
                                usedHttpFastPath = true,
                            )
                        }
                        if (!allowLoopbackForTests) {
                            SolBrowserSafetyGuard.validateUrl(nextUrl)?.let { blocked ->
                                return@withContext BrowserBatchResult(
                                    ok = false,
                                    tabId = request.tabId,
                                    finalUrl = nextUrl,
                                    blocker = blocked,
                                    elapsedMs = elapsedMs(t0),
                                    stepLogs = logs + "redirect_blocked:${blocked.kind}",
                                    usedHttpFastPath = true,
                                )
                            }
                        }
                        currentUrl = nextUrl
                        hops++
                        return@use
                    }

                    if (code == 429) {
                        return@withContext BrowserBatchResult(
                            ok = false,
                            tabId = request.tabId,
                            finalUrl = url,
                            blocker = BrowserBlocker("RATE_LIMITED", "HTTP 429 请求过于频繁"),
                            elapsedMs = elapsedMs(t0),
                            stepLogs = logs,
                            usedHttpFastPath = true,
                        )
                    }
                    val body = readBoundedBodyUtf8(resp.body).take(350_000)
                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    val title = titleRegex.find(body)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities)?.trim().orEmpty()
                    val cleaned = if (contentType.contains("json") || contentType.contains("text/plain")) {
                        body.take(4_000)
                    } else {
                        cleanHtmlToText(body).take(4_000)
                    }
                    SolBrowserSafetyGuard.inspectPageContent(url, title, cleaned)?.let { blocker ->
                        return@withContext BrowserBatchResult(
                            ok = false,
                            tabId = request.tabId,
                            finalUrl = url,
                            title = title,
                            blocker = blocker,
                            elapsedMs = elapsedMs(t0),
                            stepLogs = logs + "blocked:${blocker.kind}",
                            usedHttpFastPath = true,
                        )
                    }

                    val wantsLinks = request.steps.any { it.op.equals("extract_links", ignoreCase = true) }
                    val extracted = if (wantsLinks) {
                        val maxLinks = request.steps.firstOrNull { it.op.equals("extract_links", ignoreCase = true) }?.maxItems ?: 25
                        extractLinks(body, maxLinks)
                    } else ""

                    return@withContext BrowserBatchResult(
                        ok = code in 200..399,
                        tabId = request.tabId,
                        finalUrl = url,
                        title = title,
                        domSummary = cleaned,
                        extractedJson = extracted,
                        elapsedMs = elapsedMs(t0),
                        stepLogs = logs,
                        usedHttpFastPath = true,
                    )
                }
            }
            BrowserBatchResult(
                ok = false,
                tabId = request.tabId,
                finalUrl = url,
                domSummary = "重定向次数过多（>$MAX_REDIRECT_HOPS）",
                elapsedMs = elapsedMs(t0),
                stepLogs = logs + "redirect_limit",
                usedHttpFastPath = true,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val ssrfErr = (err as? SsrfBlockedException) ?: (err.cause as? SsrfBlockedException)
            if (ssrfErr != null) {
                BrowserBatchResult(
                    ok = false,
                    tabId = request.tabId,
                    finalUrl = url,
                    blocker = BrowserBlocker("SSRF_BLOCKED", ssrfErr.message ?: "安全策略拦截内网请求"),
                    elapsedMs = elapsedMs(t0),
                    stepLogs = logs + "blocked:SSRF_BLOCKED",
                    usedHttpFastPath = true,
                )
            } else {
                BrowserBatchResult(
                    ok = false,
                    tabId = request.tabId,
                    finalUrl = url,
                    domSummary = "请求失败：${err.message.orEmpty().take(180)}",
                    elapsedMs = elapsedMs(t0),
                    stepLogs = logs + "error",
                    usedHttpFastPath = true,
                )
            }
        }
    }

    private fun cleanHtmlToText(html: String): String {
        val noBlocks = stripBlockRegex.replace(html, " ")
        val noTags = tagRegex.replace(noBlocks, "\n")
        return decodeHtmlEntities(noTags)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
    }

    private fun extractLinks(html: String, maxLinks: Int): String {
        val seen = LinkedHashSet<String>()
        val items = mutableListOf<String>()
        for (m in linkRegex.findAll(html)) {
            if (items.size >= maxLinks) break
            val href = m.groupValues[1].trim()
            val label = decodeHtmlEntities(tagRegex.replace(m.groupValues[2], " ")).replace(Regex("\\s+"), " ").trim()
            if (href.isNotEmpty() && label.isNotEmpty() && seen.add(href)) {
                items += "- [${label.take(60)}]($href)"
            }
        }
        return items.joinToString("\n")
    }

    private fun decodeHtmlEntities(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
}

/** Shared compact JavaScript snippets executed inside Android WebView for 1-shot DOM batching. */
object SolBrowserJsLibrary {
    val DOM_SNAPSHOT_JS: String = """
        (function(){
          try {
            var els = Array.from(document.querySelectorAll('a,button,input,textarea,select,[role="button"],[contenteditable="true"]'));
            var items = [];
            var idx = 0;
            var refs = [], pageUrl = location.href;
            function signature(el) {
              return [el.type,el.name,el.href,el.getAttribute('aria-label'),el.getAttribute('placeholder'),el.innerText].join('|');
            }
            window.__solHyperResolve = function(i) {
              var p = refs[i];
              return p && p[0].isConnected && pageUrl === location.href && signature(p[0]) === p[1] ? p[0] : null;
            };
            for (var i = 0; i < els.length && items.length < 48; i++) {
              var el = els[i];
              var r = el.getBoundingClientRect();
              if (r.width < 2 || r.height < 2) continue;
              if (el.type === 'password' || el.disabled || /password|one-time-code|cc-number|cc-csc|otp/i.test(el.autocomplete||'')) continue;
              var tag = el.tagName.toLowerCase();
              var txt = (el.innerText || el.getAttribute('placeholder') || el.getAttribute('aria-label') || '').replace(/\s+/g,' ').trim().slice(0, 64);
              var href = tag === 'a' ? (el.getAttribute('href') || '').slice(0, 90) : '';
              if (!txt && !href && tag !== 'input' && tag !== 'textarea') continue;
              refs[idx] = [el,signature(el)];
              el.setAttribute('data-sol-idx', String(idx));
              items.push('[' + idx + '] <' + tag + (el.type ? ':' + el.type : '') + '> ' + txt + (href ? ' -> ' + href : ''));
              idx++;
            }
            var bodyText = (document.body && document.body.innerText ? document.body.innerText : '').replace(/\n{3,}/g, '\n\n').trim().slice(0, 2400);
            var captcha = !!(document.querySelector('iframe[src*="recaptcha"],iframe[src*="hcaptcha"],iframe[src*="turnstile"],.cf-turnstile,.g-recaptcha'));
            return JSON.stringify({ title: document.title || '', url: location.href || '', captcha: captcha, interactive: items.join('\n'), text: bodyText });
          } catch (e) {
            return JSON.stringify({ error: String(e) });
          }
        })();
    """.trimIndent()

    fun buildFillJs(selector: String, label: String, index: Int?, value: String): String {
        val escSel = jsEscape(selector)
        val escLbl = jsEscape(label)
        val escVal = jsEscape(value)
        val idxVal = index?.toString() ?: "null"
        return """
            (function(){
              var el = null;
              if ($idxVal !== null) {
                el = window.__solHyperResolve && window.__solHyperResolve($idxVal);
                if (!el) return JSON.stringify({ok:false,reason:'stale_ref'});
              }
              if (!el && "$escSel") el = document.querySelector("$escSel");
              if (!el && "$escLbl") {
                var q = "$escLbl".toLowerCase();
                el = Array.from(document.querySelectorAll('input,textarea,[contenteditable="true"]')).find(function(n){
                  var s = ((n.placeholder||'') + ' ' + (n.getAttribute('aria-label')||'') + ' ' + (n.name||'')).toLowerCase();
                  return s.indexOf(q) >= 0;
                });
              }
              if (el && (el.disabled || el.type==='password' || el.matches('[aria-disabled=true]') ||
                    !el.getClientRects().length || getComputedStyle(el).visibility!=='visible')) el = null;
              if (!el) return JSON.stringify({ ok: false, reason: 'input_not_found' });
              el.focus();
              if (el.isContentEditable) {
                el.innerText = "$escVal";
              } else {
                var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                if (setter && setter.set) setter.set.call(el, "$escVal"); else el.value = "$escVal";
              }
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              return JSON.stringify({ ok: true, tag: el.tagName.toLowerCase() });
            })();
        """.trimIndent()
    }

    fun buildClickJs(selector: String, label: String, index: Int?): String {
        val escSel = jsEscape(selector)
        val escLbl = jsEscape(label)
        val idxVal = index?.toString() ?: "null"
        return """
            (function(){
              var el = null;
              if ($idxVal !== null) {
                el = window.__solHyperResolve && window.__solHyperResolve($idxVal);
                if (!el) return JSON.stringify({ok:false,reason:'stale_ref'});
              }
              if (!el && "$escSel") el = document.querySelector("$escSel");
              if (!el && "$escLbl") {
                var q = "$escLbl".toLowerCase();
                el = Array.from(document.querySelectorAll('button,a,[role="button"],input[type="submit"]')).find(function(n){
                  var s = ((n.innerText||'') + ' ' + (n.value||'') + ' ' + (n.getAttribute('aria-label')||'')).toLowerCase();
                  return s.indexOf(q) >= 0;
                });
              }
              if (el && (el.disabled || el.type==='password' || el.matches('[aria-disabled=true]') ||
                    !el.getClientRects().length || getComputedStyle(el).visibility!=='visible')) el = null;
              if (!el) return JSON.stringify({ ok: false, reason: 'element_not_found' });
              el.scrollIntoView({ block: 'center' });
              el.click();
              return JSON.stringify({ ok: true, text: (el.innerText || el.value || '').trim().slice(0, 40) });
            })();
        """.trimIndent()
    }

    fun buildExtractLinksJs(maxItems: Int): String = """
        (function(){
          var out = [];
          var seen = {};
          var links = document.querySelectorAll('a[href]');
          for (var i = 0; i < links.length && out.length < ${maxItems.coerceIn(1, 80)}; i++) {
            var a = links[i];
            var href = a.href || '';
            var text = (a.innerText || '').replace(/\s+/g,' ').trim().slice(0, 80);
            if (!href || !text || seen[href]) continue;
            seen[href] = true;
            out.push({ text: text, href: href });
          }
          return JSON.stringify(out);
        })();
    """.trimIndent()

    fun buildExtractTablesJs(maxItems: Int): String = """
        (function(){
          var tables = Array.from(document.querySelectorAll('table')).slice(0, 5);
          var out = tables.map(function(t){
            return Array.from(t.querySelectorAll('tr')).slice(0, ${maxItems.coerceIn(1, 50)}).map(function(tr){
              return Array.from(tr.querySelectorAll('th,td')).map(function(c){ return (c.innerText||'').replace(/\s+/g,' ').trim().slice(0, 60); });
            });
          });
          return JSON.stringify(out);
        })();
    """.trimIndent()

    private fun jsEscape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "")
}
