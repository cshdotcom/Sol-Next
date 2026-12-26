/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.frontier

import ai.sol.next.core.travel.HotelQuoteEvidence
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Autonomous Multi-Hop Web Deep Research & Real-Time Brave Search Engine.
 *
 * Performs headless, zero-UI web retrieval directly from the phone:
 *  1. Official Brave Search REST API (`X-Subscription-Token` from encrypted native vault) with
 *     2.5s bounded timeout + staggered domestic direct fallback (`cn.bing.com` -> DuckDuckGo) and
 *     adaptive reachability cooldown so BOTH China direct and global networks return fast hits.
 *  2. Query Decomposition & Parallel Retrieval + bounded cancellable page excerpting.
 *  3. Cited Synthesis: Compiles live search context or full Markdown research reports with `[1]..[N]` citations.
 */
class SolDeepResearchEngine(
    private val mesh: SolMeshClient,
    private val httpClient: OkHttpClient = defaultHttp,
    private val searchEndpointOverride: String? = null,
    private val braveApiKeyProvider: () -> String = { "" },
    private val braveEndpointOverride: String? = null,
    private val domesticFallbackEndpointsOverride: List<String>? = null,
    private val braveTimeoutMs: Long = DEFAULT_BRAVE_TIMEOUT_MS,
    private val domesticProbeDelayMs: Long = DEFAULT_DOMESTIC_PROBE_DELAY_MS,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val primarySearchProvider: (suspend (query: String, maxResults: Int) -> List<WebSource>)? = null,
    private val primaryFetchProvider: (suspend (url: String) -> String?)? = null,
) {
    data class WebSource(
        val index: Int,
        val title: String,
        val url: String,
        val snippet: String,
        val excerpt: String = "",
        val source: String = "",
        val providerName: String = "",
        val hotelEvidence: HotelQuoteEvidence? = null,
    )

    data class ResearchReport(
        val query: String,
        val plannedQueries: List<String>,
        val sources: List<WebSource>,
        val markdownReport: String,
        val totalMs: Long,
    )

    private val braveConsecutiveFailures = AtomicInteger(0)
    private val braveCooldownUntilMs = AtomicLong(0L)

    /** Resets Brave Search reachability cooldown (e.g. on Wi-Fi <-> 5G / VPN switch). */
    fun resetBraveCooldown() {
        braveConsecutiveFailures.set(0)
        braveCooldownUntilMs.set(0L)
    }

    internal fun isBraveCoolingDown(): Boolean = nowMsProvider() < braveCooldownUntilMs.get()

    suspend fun runResearch(
        query: String,
        depth: String = "deep",
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        onProgress: (String) -> Unit = {},
    ): ResearchReport = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val cleanQuery = query.trim()
        val maxQueries = if (depth.equals("fast", true)) 2 else 4
        val maxPagesToRead = if (depth.equals("fast", true)) 3 else 5

        onProgress("🔍 第 1 步：拆解多维深度检索子问题…")
        val planned = planSubQueries(cleanQuery, maxQueries, modelAlias)

        onProgress("🌐 第 2 步：并发检索 ${planned.size} 组实时网页来源…")
        val rawHits = coroutineScope {
            planned.map { q ->
                async { fetchSearchResultsSuspend(q, maxResults = 5) }
            }.awaitAll().flatten()
        }.distinctBy { canonicalUrlKey(it.url) }.take(8)

        onProgress("📖 第 3 步：抓取并精读前 ${minOf(rawHits.size, maxPagesToRead)} 篇核心正文…")
        val enriched = coroutineScope {
            rawHits.mapIndexed { idx, src ->
                async {
                    val body = if (idx < maxPagesToRead) {
                        withTimeoutOrNull(PAGE_EXCERPT_TIMEOUT_MS) {
                            fetchCleanPageExcerptSuspend(src.url)
                        }.orEmpty()
                    } else ""
                    src.copy(index = idx + 1, excerpt = body)
                }
            }.awaitAll()
        }

        onProgress("✍️ 第 4 步：综合全部来源撰写带引用的深度研报…")
        val dossier = buildString {
            append("研究主题：").append(cleanQuery).append("\n")
            append("检索子问题：").append(planned.joinToString(" / ")).append("\n\n")
            if (enriched.isEmpty()) {
                append("（提示：当前网络环境下实时搜索引擎未返回外部网页，请结合你掌握的最新前沿知识给出详尽、客观的深度研究分析，并明确标注建议核实项。）\n")
            } else {
                append("【检索到的实时网络来源】\n")
                enriched.forEach { s ->
                    append("[").append(s.index).append("] ").append(s.title).append(" (").append(s.url).append(")\n")
                    if (s.snippet.isNotBlank()) append("摘要：").append(s.snippet).append('\n')
                    if (s.excerpt.isNotBlank()) append("正文摘录：").append(s.excerpt.take(1_000)).append('\n')
                    append('\n')
                }
            }
        }

        val synth = try {
            mesh.chatDirect(
                modelAlias = modelAlias,
                messages = listOf(
                    SolMeshClient.ChatMessage(
                        "system",
                        "你是顶级深度研究分析师（Deep Research Agent）。请基于给定实时网页资料撰写一份详实、客观、结构清晰的中文 Markdown 深度研报：先给核心结论，再分主题深入剖析、做表格对比，正文关键数据处用 [1][2] 标注来源，文末列出参考来源清单。",
                    ),
                    SolMeshClient.ChatMessage("user", dossier),
                ),
                maxTokens = 2_000,
                reasoningEffort = if (depth.equals("fast", true)) "low" else "high",
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        val reportMd = buildString {
            val llmText = synth?.text?.trim().orEmpty()
            if (llmText.isNotBlank()) {
                append(llmText)
            } else {
                append("## 深度研究资料汇总：").append(cleanQuery).append("\n\n")
                enriched.forEach { s ->
                    append("- [").append(s.index).append("] **").append(s.title).append("** — ").append(s.snippet.ifBlank { s.excerpt.take(160) })
                        .append(" (").append(s.url).append(")\n")
                }
            }
            if (enriched.isNotEmpty() && !llmText.contains(enriched.first().url)) {
                append("\n\n### 参考来源\n")
                enriched.forEach { s ->
                    append("[").append(s.index).append("] [").append(s.title.take(64)).append("](").append(s.url).append(")\n")
                }
            }
        }.trim()

        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        onProgress("✓ 深度研究完成（检索 ${enriched.size} 篇来源 · ${totalMs}ms）")
        ResearchReport(
            query = cleanQuery,
            plannedQueries = planned,
            sources = enriched,
            markdownReport = reportMd,
            totalMs = totalMs,
        )
    }

    private suspend fun planSubQueries(query: String, maxQueries: Int, modelAlias: String): List<String> {
        val resp = try {
            mesh.chatDirect(
                modelAlias = modelAlias,
                messages = listOf(
                    SolMeshClient.ChatMessage(
                        "system",
                        "请把用户的研究主题拆解为 $maxQueries 条最精准的网页搜索关键词（每行一条，不要编号、不要解释）。",
                    ),
                    SolMeshClient.ChatMessage("user", query),
                ),
                maxTokens = 180,
                reasoningEffort = "none",
            )?.text.orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }

        val parsed = resp.lineSequence()
            .map { it.trim().replace(Regex("""^[\d.\-•*)\s]+"""), "").trim() }
            .filter { it.length >= 2 }
            .distinct()
            .take(maxQueries)
            .toList()
        return if (parsed.isNotEmpty()) parsed else listOf(query)
    }

    /** Fast single-hop live web search (used for real-time Chat grounding and quick agent lookups). */
    suspend fun quickWebSearch(query: String, maxResults: Int = 5): List<WebSource> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyList()
        fetchSearchResultsSuspend(clean, maxResults = maxResults.coerceIn(1, 10))
    }

    private fun buildFallbackEndpoints(encodedQuery: String): List<String> {
        val explicit = searchEndpointOverride?.trim().orEmpty()
        if (explicit.isNotEmpty()) return listOf(explicit.replace("{query}", encodedQuery))
        val overrideList = domesticFallbackEndpointsOverride
        if (overrideList != null) return overrideList.map { it.replace("{query}", encodedQuery) }
        // cn.bing.com works directly in Mainland China without VPN if Brave API is DNS-blocked; DuckDuckGo as secondary.
        return listOf(
            "https://cn.bing.com/search?q=$encodedQuery",
            "https://html.duckduckgo.com/html/?q=$encodedQuery",
        )
    }

    private fun recordBraveResult(succeeded: Boolean, transportFailed: Boolean) {
        if (succeeded) {
            braveConsecutiveFailures.set(0)
            braveCooldownUntilMs.set(0L)
        } else if (transportFailed) {
            val fails = braveConsecutiveFailures.incrementAndGet()
            if (fails >= BRAVE_COOLDOWN_TRIP_THRESHOLD) {
                braveCooldownUntilMs.set(nowMsProvider() + BRAVE_COOLDOWN_MS)
            }
        }
    }

    /**
     * Cancellable, ultra-low-latency search orchestrator:
     * - Prefers official Brave Search API (`<= 2.5s` bounded timeout).
     * - If Brave fails fast OR stalls past [domesticProbeDelayMs] (default 1.6s, or 0ms when Brave is in
     *   China-direct cooldown), races domestic direct fallback (`cn.bing.com`) cleanly so both global and
     *   China direct networks receive rich snippets without blowing latency budgets!
     */
    internal suspend fun fetchSearchResultsSuspend(query: String, maxResults: Int = 5): List<WebSource> = coroutineScope {
        val count = maxResults.coerceIn(1, 10)
        val noTestOverrides = searchEndpointOverride.isNullOrBlank() &&
            braveEndpointOverride.isNullOrBlank() &&
            domesticFallbackEndpointsOverride == null
        if (noTestOverrides && primarySearchProvider != null) {
            val primaryHits = try {
                primarySearchProvider.invoke(query, count).take(count)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (primaryHits.isNotEmpty()) {
                return@coroutineScope primaryHits
            }
        }
        val enc = URLEncoder.encode(query, "UTF-8")
        val braveKey = runCatching { braveApiKeyProvider().trim() }.getOrDefault("")
        val hasBrave = braveKey.isNotEmpty() && searchEndpointOverride.isNullOrBlank()
        val canFallback = searchEndpointOverride != null ||
            domesticFallbackEndpointsOverride != null ||
            braveEndpointOverride.isNullOrBlank()

        if (!hasBrave) {
            return@coroutineScope fetchFallbackSearchSuspend(buildFallbackEndpoints(enc), count)
        }
        if (!canFallback) {
            // Dedicated unit-test mode with braveEndpointOverride only (never hits live internet).
            return@coroutineScope fetchBraveSearchApiSuspend(query, braveKey, count).hits
        }

        val cooling = isBraveCoolingDown()
        val braveJob = async { fetchBraveSearchApiSuspend(query, braveKey, count) }

        if (!cooling) {
            val probeDelay = domesticProbeDelayMs.coerceIn(150L, braveTimeoutMs)
            val earlyBrave = withTimeoutOrNull(probeDelay) { braveJob.await() }
            if (earlyBrave != null && earlyBrave.hits.isNotEmpty()) {
                return@coroutineScope earlyBrave.hits
            }
        }

        // Brave either failed early, stalled past probeDelay, or is in China-direct cooldown:
        // launch domestic direct fallback in parallel while giving in-flight Brave up to remaining 2.5s budget.
        val fallbackEndpoints = buildFallbackEndpoints(enc)
        val domesticJob = async { fetchFallbackSearchSuspend(fallbackEndpoints, count) }

        val remainingBraveMs = (braveTimeoutMs - if (cooling) 0L else domesticProbeDelayMs).coerceAtLeast(300L)
        val braveRes = if (braveJob.isCompleted) {
            try {
                braveJob.await()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else {
            withTimeoutOrNull(remainingBraveMs) { braveJob.await() }
        }
        if (braveRes != null && braveRes.hits.isNotEmpty()) {
            domesticJob.cancel()
            return@coroutineScope braveRes.hits
        }
        braveJob.cancel()
        domesticJob.await()
    }

    private data class BraveFetchOutcome(
        val hits: List<WebSource>,
        val transportFailed: Boolean = false,
    )

    private fun braveClient(): OkHttpClient {
        if (httpClient !== defaultHttp) return httpClient
        if (braveTimeoutMs == DEFAULT_BRAVE_TIMEOUT_MS) return braveFastHttp
        val safe = braveTimeoutMs.coerceIn(300L, 10_000L)
        return SolSharedHttp.newBuilder()
            .connectTimeout(minOf(safe, 2_000L), TimeUnit.MILLISECONDS)
            .readTimeout(safe, TimeUnit.MILLISECONDS)
            .callTimeout(safe, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    private fun fallbackClient(): OkHttpClient =
        if (httpClient === defaultHttp) fastSearchHttp else httpClient

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { runCatching { response.close() } }
                        } else {
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    private suspend fun fetchBraveSearchApiSuspend(
        query: String,
        apiKey: String,
        maxResults: Int = 5,
    ): BraveFetchOutcome {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val count = maxResults.coerceIn(1, 10)
            val url = if (!braveEndpointOverride.isNullOrBlank()) {
                braveEndpointOverride.replace("{query}", enc).replace("{count}", count.toString())
            } else {
                "https://api.search.brave.com/res/v1/web/search?q=$enc&count=$count&text_decorations=false"
            }
            val httpUrl = url.toHttpUrlOrNull() ?: return BraveFetchOutcome(emptyList(), transportFailed = false)
            val safeKey = sanitizeHeaderValue(apiKey)
            if (safeKey.isEmpty()) return BraveFetchOutcome(emptyList(), transportFailed = false)
            val req = Request.Builder()
                .url(httpUrl)
                .get()
                .header("Accept", "application/json")
                .header("X-Subscription-Token", safeKey)
                .build()
            val outcome = withTimeoutOrNull(braveTimeoutMs.coerceIn(300L, 15_000L)) {
                executeCancellable(braveClient(), req).use { resp ->
                    if (!resp.isSuccessful) {
                        val isServerOrLimit = resp.code == 429 || resp.code >= 500
                        return@use BraveFetchOutcome(emptyList(), transportFailed = isServerOrLimit)
                    }
                    val body = resp.body?.string().orEmpty()
                    BraveFetchOutcome(parseBraveJson(body, maxResults = count), transportFailed = false)
                }
            }
            if (outcome == null) {
                recordBraveResult(succeeded = false, transportFailed = true)
                BraveFetchOutcome(emptyList(), transportFailed = true)
            } else {
                recordBraveResult(succeeded = outcome.hits.isNotEmpty(), transportFailed = outcome.transportFailed)
                outcome
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            recordBraveResult(succeeded = false, transportFailed = true)
            BraveFetchOutcome(emptyList(), transportFailed = true)
        }
    }

    private suspend fun fetchFallbackSearchSuspend(endpoints: List<String>, maxResults: Int): List<WebSource> {
        val client = fallbackClient()
        for (url in endpoints) {
            val parsed = try {
                val httpUrl = url.toHttpUrlOrNull() ?: continue
                val req = Request.Builder()
                    .url(httpUrl)
                    .get()
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .build()
                executeCancellable(client, req).use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val html = readBoundedText(resp, maxBytes = 256 * 1024)
                    parseSearchHtml(html)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (parsed.isNotEmpty()) return parsed.take(maxResults)
        }
        return emptyList()
    }

    /**
     * Public bounded webpage text reader with strict SSRF protection for Sol Workbench:
     *  - Disables automatic HTTP/HTTPS redirects (`followRedirects(false)`, `followSslRedirects(false)`),
     *  - Manually follows at most [MAX_SAFE_REDIRECTS] (3) hops while re-validating every hop's scheme/host,
     *  - Pins DNS resolution through a custom [Dns] validator so the exact [InetAddress] connected by OkHttp
     *    is verified non-private (blocking DNS rebinding, loopback, link-local, site-local, CGNAT, and IPv6 ULA).
     */
    suspend fun fetchPageExcerpt(url: String): String = withContext(Dispatchers.IO) {
        val baseClient = if (httpClient === defaultHttp) safePageExcerptHttp else buildSsrfSafePageClient(httpClient)
        var currentUrl = url.trim()
        val initialParsed = runCatching { URI(currentUrl) }.getOrNull()
        val initialScheme = initialParsed?.scheme?.lowercase().orEmpty()
        val initialHost = initialParsed?.host?.lowercase().orEmpty()
        if ((initialScheme == "https" || initialScheme == "http") &&
            initialParsed?.rawUserInfo.isNullOrEmpty() &&
            isAllowedPublicHostName(initialHost) &&
            searchEndpointOverride.isNullOrBlank() &&
            primaryFetchProvider != null
        ) {
            val cloudMd = try {
                primaryFetchProvider.invoke(currentUrl)?.trim().orEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ""
            }
            if (cloudMd.isNotBlank()) return@withContext cloudMd.take(8_000)
        }
        for (hop in 0..MAX_SAFE_REDIRECTS) {
            val parsed = runCatching { URI(currentUrl) }.getOrNull() ?: return@withContext ""
            val scheme = parsed.scheme?.lowercase().orEmpty()
            val host = parsed.host?.lowercase().orEmpty()
            if (scheme != "https" && scheme != "http") return@withContext ""
            if (!isAllowedPublicHostName(host)) return@withContext ""
            val httpUrl = currentUrl.toHttpUrlOrNull() ?: return@withContext ""
            val req = runCatching {
                Request.Builder()
                    .url(httpUrl)
                    .get()
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("Accept", "text/html, text/plain;q=0.9, */*;q=0.1")
                    .build()
            }.getOrNull() ?: return@withContext ""
            val nextUrlOrResult = try {
                executeCancellable(baseClient, req).use { resp ->
                    if (resp.code in REDIRECT_STATUS_CODES) {
                        if (hop >= MAX_SAFE_REDIRECTS) return@use null to ""
                        val loc = resp.header("Location")?.trim().orEmpty()
                        if (loc.isBlank()) return@use null to ""
                        val resolved = runCatching { parsed.resolve(loc).toString() }.getOrNull()
                            ?: return@use null to ""
                        return@use resolved to null
                    }
                    if (!resp.isSuccessful) return@use null to ""
                    val ct = resp.header("Content-Type").orEmpty().lowercase()
                    if (ct.isNotBlank() && !ct.contains("text/") && !ct.contains("html") && !ct.contains("xml") && !ct.contains("json")) {
                        return@use null to ""
                    }
                    val html = readBoundedText(resp, maxBytes = 128 * 1024)
                    null to stripHtmlToCleanText(html).take(1_400)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null to ""
            }
            val redirectTarget = nextUrlOrResult.first
            if (redirectTarget != null) {
                currentUrl = redirectTarget
                continue
            }
            return@withContext nextUrlOrResult.second.orEmpty()
        }
        ""
    }

    private fun isAllowedTestLoopbackUrl(url: String): Boolean {
        val overrideUrl = searchEndpointOverride?.trim().orEmpty()
        if (overrideUrl.isEmpty()) return false
        val overrideUri = runCatching { URI(overrideUrl.replace("{query}", "q")) }.getOrNull() ?: return false
        val targetUri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val oHost = overrideUri.host?.lowercase().orEmpty()
        val tHost = targetUri.host?.lowercase().orEmpty()
        if (oHost != "localhost" && oHost != "127.0.0.1") return false
        return oHost == tHost && overrideUri.port == targetUri.port
    }

    private suspend fun fetchCleanPageExcerptSuspend(url: String): String {
        val cleanUrl = url.trim()
        if (!isAllowedTestLoopbackUrl(cleanUrl)) {
            return fetchPageExcerpt(cleanUrl)
        }
        return try {
            val httpUrl = cleanUrl.toHttpUrlOrNull() ?: return ""
            val req = Request.Builder()
                .url(httpUrl)
                .get()
                .header("User-Agent", MOBILE_USER_AGENT)
                .header("Accept", "text/html, text/plain;q=0.9, */*;q=0.1")
                .build()
            val client = if (httpClient === defaultHttp) pageExcerptHttp else httpClient
            executeCancellable(client, req).use { resp ->
                if (!resp.isSuccessful) return@use ""
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.isNotBlank() && !ct.contains("text/") && !ct.contains("html") && !ct.contains("xml") && !ct.contains("json")) {
                    return@use ""
                }
                val html = readBoundedText(resp, maxBytes = 128 * 1024)
                stripHtmlToCleanText(html).take(1_400)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }

    internal fun fetchSearchResults(query: String, maxResults: Int = 5): List<WebSource> {
        val braveKey = runCatching { braveApiKeyProvider().trim() }.getOrDefault("")
        if (braveKey.isNotEmpty() && searchEndpointOverride.isNullOrBlank()) {
            val braveHits = fetchBraveSearchApi(query, braveKey, maxResults)
            if (braveHits.isNotEmpty()) return braveHits
        }
        val enc = URLEncoder.encode(query, "UTF-8")
        val endpoints = buildFallbackEndpoints(enc)
        val fastFallbackHttp = fallbackClient()
        for (url in endpoints) {
            val parsed = runCatching {
                val httpUrl = url.toHttpUrlOrNull() ?: return@runCatching emptyList()
                val req = Request.Builder()
                    .url(httpUrl)
                    .get()
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .build()
                fastFallbackHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val html = readBoundedText(resp, maxBytes = 256 * 1024)
                    parseSearchHtml(html)
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed.take(maxResults)
        }
        return emptyList()
    }

    internal fun fetchBraveSearchApi(query: String, apiKey: String, maxResults: Int = 5): List<WebSource> = runCatching {
        val enc = URLEncoder.encode(query, "UTF-8")
        val count = maxResults.coerceIn(1, 10)
        val url = if (!braveEndpointOverride.isNullOrBlank()) {
            braveEndpointOverride.replace("{query}", enc).replace("{count}", count.toString())
        } else {
            "https://api.search.brave.com/res/v1/web/search?q=$enc&count=$count&text_decorations=false"
        }
        val httpUrl = url.toHttpUrlOrNull() ?: return@runCatching emptyList()
        val safeKey = sanitizeHeaderValue(apiKey)
        if (safeKey.isEmpty()) return@runCatching emptyList()
        val req = Request.Builder()
            .url(httpUrl)
            .get()
            .header("Accept", "application/json")
            .header("X-Subscription-Token", safeKey)
            .build()
        braveClient().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = readBoundedText(resp, maxBytes = 256 * 1024)
            parseBraveJson(body, maxResults = count)
        }
    }.getOrDefault(emptyList())

    internal fun fetchCleanPageExcerpt(url: String): String = runCatching {
        val allowTestLoopback = isAllowedTestLoopbackUrl(url)
        val baseClient = if (allowTestLoopback) {
            if (httpClient === defaultHttp) pageExcerptHttp else httpClient
        } else {
            if (httpClient === defaultHttp) safePageExcerptHttp else buildSsrfSafePageClient(httpClient)
        }
        var currentUrl = url.trim()
        for (hop in 0..MAX_SAFE_REDIRECTS) {
            val parsed = runCatching { URI(currentUrl) }.getOrNull() ?: return@runCatching ""
            val scheme = parsed.scheme?.lowercase().orEmpty()
            val host = parsed.host?.lowercase().orEmpty()
            if (scheme != "https" && scheme != "http") return@runCatching ""
            if (!allowTestLoopback && (!parsed.rawUserInfo.isNullOrEmpty() || !isAllowedPublicHostName(host))) {
                return@runCatching ""
            }
            val httpUrl = currentUrl.toHttpUrlOrNull() ?: return@runCatching ""
            val req = Request.Builder()
                .url(httpUrl)
                .get()
                .header("User-Agent", MOBILE_USER_AGENT)
                .build()
            val nextOrResult = baseClient.newCall(req).execute().use { resp ->
                if (resp.code in REDIRECT_STATUS_CODES) {
                    if (hop >= MAX_SAFE_REDIRECTS) return@use null to ""
                    val loc = resp.header("Location")?.trim().orEmpty()
                    if (loc.isBlank()) return@use null to ""
                    val resolved = runCatching { parsed.resolve(loc).toString() }.getOrNull()
                        ?: return@use null to ""
                    return@use resolved to null
                }
                if (!resp.isSuccessful) return@use null to ""
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.isNotBlank() && !ct.contains("text/") && !ct.contains("html") && !ct.contains("xml") && !ct.contains("json")) {
                    return@use null to ""
                }
                val html = readBoundedText(resp, maxBytes = 128 * 1024)
                null to stripHtmlToCleanText(html).take(1_400)
            }
            val redirectTarget = nextOrResult.first
            if (redirectTarget != null) {
                currentUrl = redirectTarget
                continue
            }
            return@runCatching nextOrResult.second.orEmpty()
        }
        ""
    }.getOrDefault("")

    private fun readBoundedText(resp: Response, maxBytes: Int): String {
        val body = resp.body ?: return ""
        val baos = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        body.byteStream().use { inp ->
            while (total < maxBytes) {
                val want = minOf(buf.size, maxBytes - total)
                val n = inp.read(buf, 0, want)
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
        }
        val charset = runCatching { body.contentType()?.charset(Charsets.UTF_8) }.getOrNull() ?: Charsets.UTF_8
        return String(baos.toByteArray(), charset)
    }

    companion object {
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
        private const val DEFAULT_BRAVE_TIMEOUT_MS = 2_500L
        private const val DEFAULT_DOMESTIC_PROBE_DELAY_MS = 1_600L
        private const val PAGE_EXCERPT_TIMEOUT_MS = 4_500L
        private const val MAX_SAFE_REDIRECTS = 3
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val BRAVE_COOLDOWN_TRIP_THRESHOLD = 2
        private const val BRAVE_COOLDOWN_MS = 90_000L

        internal fun sanitizeHeaderValue(raw: String): String =
            raw.filter { ch -> ch == '\t' || ch in '\u0020'..'\u007E' }.trim()

        fun isAllowedPublicHostName(host: String): Boolean {
            val h = host.trim()
                .removePrefix("[")
                .removeSuffix("]")
                .substringBefore('%')
                .lowercase()
                .trimEnd('.')
            if (h.isBlank()) return false
            if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "::" || h == "0.0.0.0") return false
            if (h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return false
            if (h == "metadata.google.internal" || h == "metadata.goog" || h == "instance-data") return false
            if (SolMeshClient.isPrivateHost(h)) return false
            if (ai.sol.next.core.hyper.SolBrowserSafetyGuard.isBlockedIpLiteral(h)) return false
            return true
        }

        internal fun isSafePublicAddress(addr: InetAddress): Boolean =
            ai.sol.next.core.hyper.SolBrowserSafetyGuard.isSafePublicAddress(addr)

        private fun buildSsrfSafePageClient(base: OkHttpClient): OkHttpClient {
            val delegateDns = base.dns
            val pinnedValidatingDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (!isAllowedPublicHostName(hostname)) {
                        throw UnknownHostException("SSRF blocked host: $hostname")
                    }
                    val resolved = delegateDns.lookup(hostname)
                    if (resolved.isEmpty() || resolved.any { !isSafePublicAddress(it) }) {
                        throw UnknownHostException("SSRF blocked private/reserved address for: $hostname")
                    }
                    return resolved
                }
            }
            return base.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(pinnedValidatingDns)
                .build()
        }

        private val defaultHttp: OkHttpClient by lazy {
            SolSharedHttp.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private val braveFastHttp: OkHttpClient by lazy {
            SolSharedHttp.newBuilder()
                .connectTimeout(1_800, TimeUnit.MILLISECONDS)
                .readTimeout(2_200, TimeUnit.MILLISECONDS)
                .callTimeout(DEFAULT_BRAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        private val fastSearchHttp: OkHttpClient by lazy {
            SolSharedHttp.newBuilder()
                .connectTimeout(2_500, TimeUnit.MILLISECONDS)
                .readTimeout(3_000, TimeUnit.MILLISECONDS)
                .callTimeout(3_800, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        private val pageExcerptHttp: OkHttpClient by lazy {
            SolSharedHttp.newBuilder()
                .connectTimeout(2_500, TimeUnit.MILLISECONDS)
                .readTimeout(3_500, TimeUnit.MILLISECONDS)
                .callTimeout(4_500, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        private val safePageExcerptHttp: OkHttpClient by lazy {
            buildSsrfSafePageClient(
                SolSharedHttp.newBuilder()
                    .connectTimeout(2_500, TimeUnit.MILLISECONDS)
                    .readTimeout(3_500, TimeUnit.MILLISECONDS)
                    .callTimeout(4_500, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }

        private val BING_ALGO_BLOCK_REGEX = Regex(
            """<li\b[^>]*class=["'][^"']*\bb_algo\b[^"']*["'][^>]*>([\s\S]{20,5000}?)</li>""",
            RegexOption.IGNORE_CASE,
        )
        private val DDG_RESULT_BLOCK_REGEX = Regex(
            """<a\b[^>]*class=["'][^"']*result__a[^"']*["'][^>]*href=["']([^"'\s<>]{10,500})["'][^>]*>([\s\S]{2,260}?)</a>(?:[\s\S]{0,600}?class=["'][^"']*result__snippet[^"']*["'][^>]*>([\s\S]{4,600}?)</(?:a|div|span)>)?""",
            RegexOption.IGNORE_CASE,
        )
        private val PARAGRAPH_REGEX = Regex("""<p\b[^>]*>([\s\S]{8,800}?)</p>""", RegexOption.IGNORE_CASE)
        private val ANCHOR_REGEX = Regex(
            """<a\b[^>]*href=["'](https?://[^"'\s<>]{10,400})["'][^>]*>([\s\S]{2,240}?)</a>""",
            RegexOption.IGNORE_CASE,
        )
        private val SCRIPT_STYLE_REGEX = Regex("""<(?:script|style|noscript|svg|header|footer|nav)\b[^>]*>[\s\S]*?</(?:script|style|noscript|svg|header|footer|nav)>""", RegexOption.IGNORE_CASE)
        private val TAG_REGEX = Regex("""<[^>]+>""")
        private val NUM_ENTITY_REGEX = Regex("""&#(x?[0-9a-fA-F]+);""")

        private val braveJson = Json { ignoreUnknownKeys = true; isLenient = true }

        private val REALTIME_SEARCH_HINTS = listOf(
            "搜索", "搜一下", "查一下", "联网", "网上查", "最新", "今天", "今日", "现在", "实时",
            "酒店", "宾馆", "住宿", "房价", "预订", "入住", "机票", "车票", "门票",
            "新闻", "天气", "股价", "市值", "汇率", "金价", "油价", "比特币", "btc", "eth",
            "比分", "赛程", "发布", "官网", "多少钱", "价格", "排名", "排行", "热搜", "2025", "2026",
            "hotel", "accommodation", "flight", "ticket", "booking", "search", "latest", "news", "weather", "price", "stock", "release", "today", "current",
            "ホテル", "宿泊", "料金", "価格", "ホテル", "ホテル料金", "hotel", "hôtel", "hébergement", "tarif", "precio", "preço", "preis", "호텔", "숙박", "요금", "가격", "فندق", "سعر",
        )

        /** Heuristic gate deciding whether a chat prompt benefits from automatic real-time Brave web grounding. */
        fun shouldAutoWebSearch(userText: String): Boolean {
            val clean = userText.trim()
            if (clean.length < 3 || clean.length > 260) return false
            val lower = clean.lowercase()
            return REALTIME_SEARCH_HINTS.any { it in lower }
        }

        /** Parses official Brave Search REST API JSON (`web.results[]`) into structured [WebSource] entries. */
        fun parseBraveJson(rawJson: String, maxResults: Int = 5): List<WebSource> = runCatching {
            val root = braveJson.parseToJsonElement(rawJson) as? JsonObject ?: return@runCatching emptyList()
            val web = root["web"] as? JsonObject ?: return@runCatching emptyList()
            val results = web["results"] as? JsonArray ?: return@runCatching emptyList()
            val out = mutableListOf<WebSource>()
            val seen = HashSet<String>()
            for (el in results) {
                val obj = el as? JsonObject ?: continue
                val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val desc = (obj["description"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val extra = (obj["extra_snippets"] as? JsonArray)
                    ?.firstOrNull()
                    ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                    .orEmpty()
                val combinedSnippet = desc.ifBlank { extra }
                if (url.startsWith("http") && title.isNotEmpty() && seen.add(canonicalUrlKey(url))) {
                    out += WebSource(
                        index = out.size + 1,
                        title = stripHtmlToCleanText(title).take(120),
                        url = url,
                        snippet = stripHtmlToCleanText(combinedSnippet).take(260),
                    )
                }
                if (out.size >= maxResults) break
            }
            out
        }.getOrDefault(emptyList())

        fun formatQuickSearchContext(sources: List<WebSource>): String {
            if (sources.isEmpty()) return ""
            return buildString {
                append("【内置实时联网搜索结果 · 已完成首轮联网检索】\n")
                sources.forEachIndexed { idx, s ->
                    val cleanTitle = s.title.replace('\n', ' ').replace('\r', ' ').trim().take(120)
                    val cleanSnippet = s.snippet.replace('\n', ' ').replace('\r', ' ').trim().take(260)
                    append("[").append(idx + 1).append("] ").append(cleanTitle).append(" — ").append(s.url.trim()).append('\n')
                    if (s.source.isNotBlank()) append("搜索来源：").append(s.source.trim()).append('\n')
                    if (s.providerName.isNotBlank()) append("检索渠道：").append(s.providerName.trim()).append('\n')
                    if (cleanSnippet.isNotBlank()) append("摘要：").append(cleanSnippet).append('\n')
                    s.hotelEvidence?.let { evidence ->
                        append("公开报价线索（尚未验证可订）：").append(evidence.summary()).append('\n')
                        append("线索观察时间：").append(java.time.Instant.ofEpochMilli(evidence.observedAtEpochMs)).append('\n')
                    }
                }
                append("请优先参考以上最新实时搜索结果准确回答，并在关键事实处自然附带简明来源链接（如 [1]）。")
            }
        }

        internal fun unwrapSearchRedirectUrl(rawHref: String): String {
            var href = rawHref.replace("&amp;", "&").trim()
            if (href.startsWith("//")) href = "https:$href"
            // Unwrap DuckDuckGo uddg redirect links
            if ("uddg=" in href) {
                val encoded = href.substringAfter("uddg=").substringBefore("&")
                runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
                    ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    ?.let { href = it }
            }
            // Unwrap Bing China `cn.bing.com/ck/a?...&u=a1<base64url>` redirect links!
            if (href.contains("bing.com/ck/a", ignoreCase = true) && ("&u=a1" in href || "?u=a1" in href)) {
                val rawU = Regex("""[?&]u=a1([A-Za-z0-9_-]+)""").find(href)?.groupValues?.get(1).orEmpty()
                if (rawU.length >= 8) {
                    val decoded = runCatching {
                        val padded = rawU + "=".repeat((4 - rawU.length % 4) % 4)
                        String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
                    }.getOrNull()
                    if (decoded != null && (decoded.startsWith("http://", true) || decoded.startsWith("https://", true))) {
                        href = decoded
                    }
                }
            }
            return href
        }

        internal fun canonicalUrlKey(rawUrl: String): String = runCatching {
            val u = URI(rawUrl.trim())
            val host = u.host?.lowercase().orEmpty()
            val path = (u.path ?: "").trimEnd('/')
            val query = u.rawQuery?.split('&')
                ?.filter { p -> p.isNotBlank() && !p.startsWith("utm_", true) && !p.startsWith("fbclid=", true) }
                ?.joinToString("&")
                .orEmpty()
            if (host.isBlank()) rawUrl.trim().substringBefore('#')
            else "$host$path${if (query.isNotEmpty()) "?$query" else ""}"
        }.getOrDefault(rawUrl.trim().substringBefore('#'))

        private fun isIgnoredSearchChromeUrl(href: String): Boolean {
            val lower = href.lowercase()
            return !lower.startsWith("http://") && !lower.startsWith("https://") ||
                lower.contains("duckduckgo.com") ||
                lower.contains("bing.com/ck/") ||
                lower.contains("bing.com/aclick") ||
                lower.contains("microsoft.com/privacy") ||
                lower.contains("go.microsoft.com") ||
                lower.contains("beian.miit.gov.cn")
        }

        /** Cleanly extracts candidate `(title, url, snippet)` results from Bing China, DuckDuckGo, or generic HTML search pages. */
        fun parseSearchHtml(html: String): List<WebSource> {
            val out = mutableListOf<WebSource>()
            val seen = HashSet<String>()

            // 1. Structured Bing China (`<li class="b_algo">`) extraction with real snippets + `ck/a` URL unwrapping!
            BING_ALGO_BLOCK_REGEX.findAll(html).forEach { block ->
                val body = block.groupValues[1]
                val anchor = ANCHOR_REGEX.find(body) ?: return@forEach
                val href = unwrapSearchRedirectUrl(anchor.groupValues[1])
                if (isIgnoredSearchChromeUrl(href)) return@forEach
                val title = stripHtmlToCleanText(anchor.groupValues[2]).trim()
                if (title.length < 4) return@forEach
                val snippet = PARAGRAPH_REGEX.find(body)?.groupValues?.get(1)
                    ?.let { stripHtmlToCleanText(it).take(240) }
                    .orEmpty()
                if (seen.add(canonicalUrlKey(href))) {
                    out += WebSource(
                        index = out.size + 1,
                        title = title.take(120),
                        url = href,
                        snippet = snippet,
                    )
                }
                if (out.size >= 8) return out
            }
            if (out.isNotEmpty()) return out

            // 2. Structured DuckDuckGo HTML extraction (`result__a` + `result__snippet`)
            DDG_RESULT_BLOCK_REGEX.findAll(html).forEach { m ->
                val href = unwrapSearchRedirectUrl(m.groupValues[1])
                if (isIgnoredSearchChromeUrl(href)) return@forEach
                val title = stripHtmlToCleanText(m.groupValues[2]).trim()
                if (title.length < 4) return@forEach
                val snippet = stripHtmlToCleanText(m.groupValues[3]).take(240)
                if (seen.add(canonicalUrlKey(href))) {
                    out += WebSource(
                        index = out.size + 1,
                        title = title.take(120),
                        url = href,
                        snippet = snippet,
                    )
                }
                if (out.size >= 8) return out
            }
            if (out.isNotEmpty()) return out

            // 3. Generic anchor fallback (for custom search HTML templates & simple test pages)
            ANCHOR_REGEX.findAll(html).forEach { m ->
                val href = unwrapSearchRedirectUrl(m.groupValues[1])
                if (isIgnoredSearchChromeUrl(href)) return@forEach
                val title = stripHtmlToCleanText(m.groupValues[2]).trim()
                if (title.length >= 6 && seen.add(canonicalUrlKey(href))) {
                    val afterWindow = html.substring(m.range.last + 1, minOf(html.length, m.range.last + 500))
                    val snippet = PARAGRAPH_REGEX.find(afterWindow)?.groupValues?.get(1)
                        ?.let { stripHtmlToCleanText(it).take(220) }
                        .orEmpty()
                    out += WebSource(index = out.size + 1, title = title.take(100), url = href, snippet = snippet)
                }
                if (out.size >= 8) return out
            }
            return out
        }

        fun stripHtmlToCleanText(html: String): String {
            val noScripts = SCRIPT_STYLE_REGEX.replace(html, " ")
            val noTags = TAG_REGEX.replace(noScripts, " ")
            val namedDecoded = noTags
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&hellip;", "…")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
            val decoded = NUM_ENTITY_REGEX.replace(namedDecoded) { m ->
                val raw = m.groupValues[1]
                val cp = if (raw.startsWith("x", true)) raw.substring(1).toIntOrNull(16) else raw.toIntOrNull(10)
                if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
            }
            return decoded
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}
