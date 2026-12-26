/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Multi-mode Web Search & Resilient Clean-Content Fetch Engine for Sol Next Android:
 * 1. **Multi-Provider Resilience Cascade**: Automatically cascades across the active provider,
 *    Cloud DeepSeek Search (`/v1/tools/search`), any other configured BYOK search providers,
 *    and built-in zero-key multi-engine HTML search (Bing / DuckDuckGo / Sogou / Baidu / Wikipedia)
 *    with URL normalization and deduplication whenever a provider fails or returns 0 hits.
 * 2. **User-Configurable BYOK Search APIs**: DeepSeek, Bocha (博查), Tavily, Serper (Google),
 *    Brave Search, Exa, or any custom SearXNG endpoint (keys hardware-encrypted at rest).
 * 3. **Resilient Clean-Content Fetch (`fetch` & `fetchMarkdown`)**: Preserves structured
 *    price/table/schedule text up to [MAX_FETCH_CHARS] and falls back automatically from direct
 *    SSRF-safe HTTP to Cloud `/v1/tools/fetch` on HTTP 403/429/5xx or empty JS shells.
 */
class SolSearchEngine private constructor(
    private val storeFile: File,
    private val cloudBaseUrlProvider: () -> String,
    private val cloudSessionTokenProvider: () -> String,
    private val customHttp: OkHttpClient?,
    private val customFetchHttp: OkHttpClient?,
    private val allowLoopbackForTests: Boolean,
    private val builtInSearchOverride: (suspend (String, Int) -> List<SearchHit>)?,
) {

    constructor(
        context: Context,
        cloudBaseUrlProvider: () -> String = { "" },
        cloudSessionTokenProvider: () -> String = { "" },
    ) : this(
        storeFile = File(File(context.applicationContext.filesDir, "config"), "search_v1.enc"),
        cloudBaseUrlProvider = cloudBaseUrlProvider,
        cloudSessionTokenProvider = cloudSessionTokenProvider,
        customHttp = null,
        customFetchHttp = null,
        allowLoopbackForTests = false,
        builtInSearchOverride = null,
    )

    @Serializable
    data class SearchProviderConfig(
        val id: String,
        val name: String,
        val kind: String, // builtin | deepseek | tavily | serper | brave | exa | bocha | searxng | custom
        val endpointUrl: String = "",
        val apiKey: String = "",
        val builtIn: Boolean = false,
    )

    @Serializable
    data class SearchConfigBlob(
        val activeProviderId: String = "builtin_instant",
        val providers: List<SearchProviderConfig> = defaultProviders(),
    )

    @Serializable
    data class SearchHit(
        val title: String,
        val url: String,
        val snippet: String,
        val source: String = "",
    )

    @Serializable
    data class SearchResponse(
        val ok: Boolean,
        val query: String,
        val providerName: String,
        val elapsedMs: Long,
        val hits: List<SearchHit> = emptyList(),
        val error: String = "",
    )

    @Serializable
    data class FetchResponse(
        val ok: Boolean,
        val url: String,
        val title: String = "",
        val content: String = "",
        val providerName: String = "",
        val elapsedMs: Long = 0L,
        val error: String = "",
    )

    @Serializable
    data class PublicProviderView(
        val id: String,
        val name: String,
        val kind: String,
        val endpointUrl: String,
        val hasKey: Boolean,
        val builtIn: Boolean,
        val active: Boolean,
    )

    @Serializable
    data class PublicConfigView(
        val activeProviderId: String,
        val providers: List<PublicProviderView>,
    )

    private data class CascadeAttempt(
        val key: String,
        val label: String,
        val isPrimary: Boolean,
        val run: suspend () -> List<SearchHit>,
    )

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-search-v1-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http by lazy {
        customHttp ?: SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
    }
    private val fetchHttp by lazy {
        customFetchHttp ?: SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(32, TimeUnit.SECONDS)
            .callTimeout(36, TimeUnit.SECONDS)
            .build()
    }
    private val directFetchHttp by lazy {
        if (allowLoopbackForTests) {
            fetchHttp.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        } else {
            buildSsrfSafeDirectClient(fetchHttp)
        }
    }

    fun isCloudSearchAvailable(): Boolean {
        val base = runCatching { cloudBaseUrlProvider().trim() }.getOrDefault("")
        val tok = runCatching { cloudSessionTokenProvider().trim() }.getOrDefault("")
        return (base.startsWith("https://") || base.startsWith("http://")) && tok.isNotBlank()
    }

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<SearchConfigBlob> = _config.asStateFlow()

    fun activeProvider(): SearchProviderConfig {
        val st = _config.value
        return st.providers.firstOrNull { it.id == st.activeProviderId } ?: defaultProviders().first()
    }

    fun selectProvider(id: String) {
        mutate { cur ->
            if (cur.providers.any { it.id == id }) cur.copy(activeProviderId = id) else cur
        }
    }

    fun updateProvider(id: String, endpointUrl: String, apiKey: String, activate: Boolean = true) {
        mutate { cur ->
            val list = cur.providers.map { p ->
                if (p.id != id) p
                else p.copy(
                    endpointUrl = endpointUrl.trim().ifBlank { p.endpointUrl },
                    apiKey = apiKey.trim().ifBlank { p.apiKey },
                )
            }
            cur.copy(
                activeProviderId = if (activate) id else cur.activeProviderId,
                providers = list,
            )
        }
    }

    fun snapshotJson(): String {
        val st = _config.value
        val view = PublicConfigView(
            activeProviderId = st.activeProviderId,
            providers = st.providers.map { p ->
                PublicProviderView(
                    id = p.id,
                    name = p.name,
                    kind = p.kind,
                    endpointUrl = p.endpointUrl,
                    hasKey = p.apiKey.isNotBlank(),
                    builtIn = p.builtIn,
                    active = p.id == st.activeProviderId,
                )
            },
        )
        return json.encodeToString(view)
    }

    suspend fun search(query: String, maxResults: Int = DEFAULT_SEARCH_RESULTS): SearchResponse =
        withContext(Dispatchers.IO) {
            val t0 = System.nanoTime()
            val q = query.trim()
            if (q.isBlank()) {
                return@withContext SearchResponse(false, q, "", 0L, error = "搜索词不能为空")
            }
            val limit = maxResults.coerceIn(1, MAX_SEARCH_RESULTS)
            val snapshot = _config.value
            val active = activeProvider()
            val attempts = buildSearchCascade(snapshot, active, q, limit)

            var lastError = ""
            for (attempt in attempts) {
                val rawHits = try {
                    attempt.run()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    if (lastError.isBlank()) lastError = e.message.orEmpty()
                    emptyList()
                }
                val deduped = deduplicateHits(rawHits).take(limit)
                if (deduped.isNotEmpty()) {
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val label = if (attempt.isPrimary) attempt.label else "${attempt.label} (fallback)"
                    return@withContext SearchResponse(
                        ok = true,
                        query = q,
                        providerName = label,
                        elapsedMs = ms,
                        hits = deduped,
                        error = "",
                    )
                }
            }

            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            SearchResponse(
                ok = false,
                query = q,
                providerName = active.name,
                elapsedMs = ms,
                hits = emptyList(),
                error = lastError.ifBlank { "未检索到公开结果，可尝试更换关键词或切换搜索接口。" },
            )
        }

    private fun isProviderConfigured(p: SearchProviderConfig): Boolean = when (p.kind) {
        "builtin" -> false
        "searxng" -> p.endpointUrl.isNotBlank()
        "deepseek", "tavily", "serper", "brave", "bocha", "exa" -> p.apiKey.isNotBlank()
        else -> false
    }

    private fun buildSearchCascade(
        snapshot: SearchConfigBlob,
        active: SearchProviderConfig,
        query: String,
        limit: Int,
    ): List<CascadeAttempt> {
        val attempts = mutableListOf<CascadeAttempt>()
        val seenKeys = HashSet<String>()

        fun addAttempt(key: String, label: String, isPrimary: Boolean, run: suspend () -> List<SearchHit>) {
            if (seenKeys.add(key)) {
                attempts += CascadeAttempt(key, label, isPrimary, run)
            }
        }

        fun addCloudAttempt(isPrimary: Boolean) {
            if (!isCloudSearchAvailable()) return
            addAttempt("cloud_deepseek", "DeepSeek Search", isPrimary) {
                val base = cloudBaseUrlProvider().trim().trimEnd('/')
                val token = cloudSessionTokenProvider().trim()
                searchDeepSeek(
                    query = query,
                    endpoint = "$base/v1/tools/search",
                    bearerToken = token,
                    limit = limit,
                    sourceLabel = "DeepSeek Search",
                )
            }
        }

        fun addByokAttempt(p: SearchProviderConfig, isPrimary: Boolean) {
            if (!isProviderConfigured(p)) return
            addAttempt("provider:${p.id}", p.name, isPrimary) {
                executeConfiguredProvider(p, query, limit)
            }
        }

        // 1. Active provider first.
        if (active.kind == "builtin") {
            addCloudAttempt(isPrimary = true)
        } else if (isProviderConfigured(active)) {
            addByokAttempt(active, isPrimary = true)
        }

        // 2. Cloud DeepSeek Search (when signed in and not already attempted).
        addCloudAttempt(isPrimary = attempts.isEmpty())

        // 3. Any other configured BYOK search provider with credentials.
        for (p in snapshot.providers) {
            if (p.id == active.id || p.kind == "builtin") continue
            addByokAttempt(p, isPrimary = false)
        }

        // 4. Built-in zero-key multi-engine HTML search fallback.
        addAttempt("builtin_html", "Sol Built-in", isPrimary = active.kind == "builtin" && attempts.isEmpty()) {
            val override = builtInSearchOverride
            if (override != null) override(query, limit) else searchBuiltIn(query, limit)
        }
        return attempts
    }

    private suspend fun executeConfiguredProvider(
        provider: SearchProviderConfig,
        query: String,
        limit: Int,
    ): List<SearchHit> = when (provider.kind) {
        "deepseek" -> searchDeepSeek(
            query = query,
            endpoint = provider.endpointUrl.ifBlank { "https://api.deepseek.com/v1/tools/search" },
            bearerToken = provider.apiKey,
            limit = limit,
            sourceLabel = "DeepSeek",
        )
        "tavily" -> searchTavily(query, provider, limit)
        "serper" -> searchSerper(query, provider, limit)
        "brave" -> searchBrave(query, provider, limit)
        "bocha" -> searchBocha(query, provider, limit)
        "exa" -> searchExa(query, provider, limit)
        "searxng" -> searchSearxng(query, provider, limit)
        else -> emptyList()
    }

    private suspend fun executeCancellable(client: OkHttpClient, req: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { _, _, _ -> runCatching { response.close() } }
                        } else {
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    private fun resolveCloudOrDeepSeekFetchEndpoint(): Triple<String, String, String>? {
        val active = activeProvider()
        if (active.kind == "deepseek" && active.apiKey.isNotBlank()) {
            val base = active.endpointUrl
                .trim()
                .removeSuffix("/v1/tools/search")
                .trimEnd('/')
                .ifBlank { "https://api.deepseek.com" }
            return Triple("$base/v1/tools/fetch", active.apiKey, "DeepSeek Fetch")
        }
        if (isCloudSearchAvailable()) {
            val base = cloudBaseUrlProvider().trim().trimEnd('/')
            return Triple("$base/v1/tools/fetch", cloudSessionTokenProvider().trim(), "DeepSeek Fetch")
        }
        val otherDeepSeek = _config.value.providers.firstOrNull { it.kind == "deepseek" && it.apiKey.isNotBlank() }
        if (otherDeepSeek != null) {
            val base = otherDeepSeek.endpointUrl
                .trim()
                .removeSuffix("/v1/tools/search")
                .trimEnd('/')
                .ifBlank { "https://api.deepseek.com" }
            return Triple("$base/v1/tools/fetch", otherDeepSeek.apiKey, "DeepSeek Fetch")
        }
        return null
    }

    /**
     * Fetches clean Markdown page content via BYOK DeepSeek Fetch API or the authenticated
     * Sol Cloud Fetch Proxy (`POST /v1/tools/fetch`). Returns `ok = false` if unavailable so
     * callers can gracefully fall back to local SSRF-safe HTML excerpting.
     */
    suspend fun fetchMarkdown(url: String): FetchResponse = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) {
            return@withContext FetchResponse(false, cleanUrl, error = "链接不能为空")
        }
        val (endpoint, bearer, label) = resolveCloudOrDeepSeekFetchEndpoint()
            ?: return@withContext FetchResponse(false, cleanUrl, error = "云端网页读取未启用")
        val body = buildJsonObject { put("url", cleanUrl) }.toString()
        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            executeCancellable(fetchHttp, req).use { resp ->
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                if (!resp.isSuccessful) {
                    return@withContext FetchResponse(false, cleanUrl, providerName = label, elapsedMs = ms, error = "Fetch HTTP ${resp.code}")
                }
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val content = (obj["content"] ?: obj["markdown"] ?: obj["text"])
                    ?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(MAX_FETCH_CHARS)
                FetchResponse(
                    ok = content.isNotBlank(),
                    url = cleanUrl,
                    title = title,
                    content = content,
                    providerName = label,
                    elapsedMs = ms,
                    error = if (content.isBlank()) "网页未返回有效正文" else "",
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            FetchResponse(false, cleanUrl, providerName = label, elapsedMs = ms, error = e.message ?: "云端网页读取失败")
        }
    }

    /**
     * Resilient clean-content webpage fetcher:
     *  1. Performs an SSRF-safe direct HTTP GET with standard mobile headers and bounded body read,
     *     preserving structured price/table/schedule text up to [MAX_FETCH_CHARS].
     *  2. If direct HTTP receives HTTP 403/429/5xx, fails at the network layer, or returns an empty
     *     JavaScript shell (`< 250` readable chars with `<script>`/`__NEXT_DATA__`/`captcha`/`enable javascript`),
     *     and Cloud/DeepSeek `/v1/tools/fetch` is available, automatically falls back to `/v1/tools/fetch`.
     */
    suspend fun fetch(url: String): FetchResponse = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) {
            return@withContext FetchResponse(false, cleanUrl, error = "链接不能为空")
        }
        val initialUri = runCatching { URI(cleanUrl) }.getOrNull()
            ?: return@withContext FetchResponse(false, cleanUrl, error = "无效的网页链接")
        val initialScheme = initialUri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val initialHost = initialUri.host?.lowercase(Locale.ROOT).orEmpty()
        if ((initialScheme != "http" && initialScheme != "https") || initialHost.isBlank()) {
            return@withContext FetchResponse(false, cleanUrl, error = "仅支持 http/https 网页链接")
        }
        if (!allowLoopbackForTests && (!initialUri.rawUserInfo.isNullOrEmpty() || !SolDeepResearchEngine.isAllowedPublicHostName(initialHost))) {
            return@withContext FetchResponse(false, cleanUrl, error = "安全拦截：仅允许读取公开的 http/https 网页链接")
        }

        var currentUrl = cleanUrl
        var directTitle = ""
        var directError = ""
        var shouldFallbackToCloud = false

        for (hop in 0..MAX_FETCH_REDIRECTS) {
            val parsed = runCatching { URI(currentUrl) }.getOrNull()
            val scheme = parsed?.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = parsed?.host?.lowercase(Locale.ROOT).orEmpty()
            if (parsed == null || (scheme != "http" && scheme != "https") || host.isBlank()) {
                directError = "重定向目标链接无效"
                break
            }
            if (!allowLoopbackForTests && (!parsed.rawUserInfo.isNullOrEmpty() || !SolDeepResearchEngine.isAllowedPublicHostName(host))) {
                return@withContext FetchResponse(
                    ok = false,
                    url = cleanUrl,
                    providerName = "Direct HTTP",
                    elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    error = "安全拦截：重定向目标不在允许的公网域名范围内",
                )
            }
            val httpUrl = currentUrl.toHttpUrlOrNull()
            if (httpUrl == null) {
                directError = "无法解析目标链接"
                break
            }
            val req = Request.Builder()
                .url(httpUrl)
                .get()
                .header("User-Agent", MOBILE_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.5")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7")
                .build()

            var nextRedirect: String? = null
            var directSuccess: FetchResponse? = null
            try {
                executeCancellable(directFetchHttp, req).use { resp ->
                    if (resp.code in REDIRECT_STATUS_CODES) {
                        if (hop >= MAX_FETCH_REDIRECTS) {
                            directError = "重定向次数过多"
                        } else {
                            val loc = resp.header("Location")?.trim().orEmpty()
                            val resolved = if (loc.isNotBlank()) runCatching { parsed.resolve(loc).toString() }.getOrNull() else null
                            if (resolved != null) {
                                nextRedirect = resolved
                            } else {
                                directError = "重定向缺少有效的 Location 头"
                            }
                        }
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        directError = "Direct HTTP ${resp.code}"
                        if (resp.code == 403 || resp.code == 429 || resp.code in 500..599) {
                            shouldFallbackToCloud = true
                        }
                        return@use
                    }
                    val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (ct.isNotBlank() &&
                        !ct.contains("text/") &&
                        !ct.contains("html") &&
                        !ct.contains("xml") &&
                        !ct.contains("json")
                    ) {
                        directError = "不支持直接解析的内容类型: $ct"
                        return@use
                    }
                    val rawBody = readBoundedText(resp, MAX_DIRECT_FETCH_BYTES)
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val isPlainOrData = ct.contains("text/plain") || ct.contains("application/json") || ct.contains("text/markdown")
                    if (isPlainOrData) {
                        val trimmed = rawBody.trim().take(MAX_FETCH_CHARS)
                        if (trimmed.isNotBlank()) {
                            directSuccess = FetchResponse(
                                ok = true,
                                url = currentUrl,
                                title = "",
                                content = trimmed,
                                providerName = "Direct HTTP",
                                elapsedMs = ms,
                            )
                        } else {
                            directError = "网页未返回有效正文"
                            shouldFallbackToCloud = true
                        }
                        return@use
                    }

                    directTitle = extractHtmlTitle(rawBody)
                    val extracted = extractStructuredReadableText(rawBody)
                    if (extracted.isNotBlank() && !isLikelyJsShell(rawBody, extracted)) {
                        directSuccess = FetchResponse(
                            ok = true,
                            url = currentUrl,
                            title = directTitle,
                            content = extracted.take(MAX_FETCH_CHARS),
                            providerName = "Direct HTTP",
                            elapsedMs = ms,
                        )
                    } else {
                        directError = "页面需要 JavaScript 渲染或未返回有效正文"
                        shouldFallbackToCloud = true
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                directError = e.message ?: "直连网页失败"
                shouldFallbackToCloud = true
            }

            directSuccess?.let { return@withContext it }
            val redirectTarget = nextRedirect
            if (redirectTarget != null) {
                currentUrl = redirectTarget
                continue
            }
            break
        }

        if (shouldFallbackToCloud && resolveCloudOrDeepSeekFetchEndpoint() != null) {
            val cloudResp = fetchMarkdown(cleanUrl)
            if (cloudResp.ok && cloudResp.content.isNotBlank()) {
                val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                return@withContext cloudResp.copy(
                    content = cloudResp.content.take(MAX_FETCH_CHARS),
                    elapsedMs = totalMs,
                )
            }
        }

        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        FetchResponse(
            ok = false,
            url = cleanUrl,
            title = directTitle,
            content = "",
            providerName = "Direct HTTP",
            elapsedMs = totalMs,
            error = directError.ifBlank { "网页未返回有效正文" },
        )
    }

    private suspend fun searchDeepSeek(
        query: String,
        endpoint: String,
        bearerToken: String,
        limit: Int,
        sourceLabel: String,
    ): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("count", limit.coerceIn(1, MAX_SEARCH_RESULTS))
        }.toString()
        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("$sourceLabel HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val summary = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val snippet = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val bestText = summary.ifBlank { snippet }.take(MAX_DEEPSEEK_SNIPPET_CHARS)
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, bestText, sourceLabel)
                } else null
            }.orEmpty()
        }
    }

    /**
     * Zero-key built-in multi-engine HTML search cascade:
     * Bing RSS / Bing HTML / DuckDuckGo HTML / Sogou Mobile / Baidu Mobile / Wikipedia OpenSearch,
     * merging and deduplicating hits by normalized URL so sparse or rate-limited engines never stall lookups.
     */
    private suspend fun searchBuiltIn(query: String, limit: Int): List<SearchHit> {
        val accumulated = mutableListOf<SearchHit>()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val isCjk = containsCjk(query)
        val enoughThreshold = minOf(limit, 4)

        suspend fun runWebEngine(url: String, parser: (String, Int) -> List<SearchHit>) {
            if (deduplicateHits(accumulated).size >= enoughThreshold) return
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .get()
                    .build()
                executeCancellable(http, req).use { resp ->
                    if (resp.isSuccessful) {
                        val body = readBoundedText(resp, MAX_DIRECT_FETCH_BYTES)
                        accumulated += parser(body, limit)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Cascade cleanly to the next built-in engine.
            }
        }

        if (isCjk) {
            runWebEngine("https://cn.bing.com/search?q=$encoded&format=rss", ::parseBingRss)
            runWebEngine("https://cn.bing.com/search?q=$encoded&setlang=zh-CN", ::parseBingHtml)
            runWebEngine("https://m.sogou.com/web/searchList.jsp?keyword=$encoded", ::parseSogouMobileHtml)
            runWebEngine("https://m.baidu.com/s?word=$encoded", ::parseBaiduMobileHtml)
            runWebEngine("https://html.duckduckgo.com/html/?q=$encoded", ::parseDuckDuckGoHtml)
        } else {
            runWebEngine("https://html.duckduckgo.com/html/?q=$encoded", ::parseDuckDuckGoHtml)
            runWebEngine("https://cn.bing.com/search?q=$encoded&format=rss", ::parseBingRss)
            runWebEngine("https://www.bing.com/search?q=$encoded", ::parseBingHtml)
        }

        // Wikipedia API fallback for factual queries when web engines returned very few results.
        if (deduplicateHits(accumulated).size < 2) {
            val lang = if (isCjk) "zh" else "en"
            try {
                val req = Request.Builder()
                    .url("https://$lang.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=4&format=json")
                    .header("User-Agent", "SolNext/0.3")
                    .get()
                    .build()
                executeCancellable(http, req).use { resp ->
                    if (resp.isSuccessful) {
                        val arr = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonArray
                        val titles = arr.getOrNull(1)?.jsonArray ?: return@use
                        val descs = arr.getOrNull(2)?.jsonArray
                        val urls = arr.getOrNull(3)?.jsonArray
                        for (i in titles.indices) {
                            val t = titles[i].jsonPrimitive.contentOrNull.orEmpty()
                            val d = descs?.getOrNull(i)?.jsonPrimitive?.contentOrNull.orEmpty()
                            val u = urls?.getOrNull(i)?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (t.isNotBlank() && u.startsWith("http")) {
                                accumulated += SearchHit(title = t, url = u, snippet = d.take(MAX_SNIPPET_CHARS), source = "Wikipedia")
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Ignore Wikipedia failure if other engines already tried.
            }
        }
        return deduplicateHits(accumulated).take(limit)
    }

    private suspend fun searchTavily(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("api_key", cfg.apiKey)
            put("query", query)
            put("max_results", limit)
            put("search_depth", "basic")
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://api.tavily.com/search" })
            .post(body.toRequestBody(jsonMedia))
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Tavily HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, c.take(MAX_SNIPPET_CHARS), "Tavily")
                } else null
            }.orEmpty()
        }
    }

    private suspend fun searchSerper(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("q", query)
            put("num", limit)
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://google.serper.dev/search" })
            .header("X-API-KEY", cfg.apiKey)
            .post(body.toRequestBody(jsonMedia))
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Serper HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["organic"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["link"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val s = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, s.take(MAX_SNIPPET_CHARS), "Serper")
                } else null
            }.orEmpty()
        }
    }

    private suspend fun searchBrave(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val base = cfg.endpointUrl.ifBlank { "https://api.search.brave.com/res/v1/web/search" }
        val req = Request.Builder()
            .url("$base?q=$enc&count=$limit")
            .header("X-Subscription-Token", cfg.apiKey)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Brave HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["web"]?.jsonObject?.get("results")?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val d = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, stripHtml(d).take(MAX_SNIPPET_CHARS), "Brave")
                } else null
            }.orEmpty()
        }
    }

    private suspend fun searchBocha(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("count", limit)
            put("summary", true)
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://api.bochaai.com/v1/web-search" })
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .post(body.toRequestBody(jsonMedia))
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Bocha HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val arr = obj["data"]?.jsonObject?.get("webPages")?.jsonObject?.get("value")?.jsonArray ?: return@use emptyList()
            arr.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val summary = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val snippet = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val best = summary.ifBlank { snippet }
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, best.take(MAX_SNIPPET_CHARS), "博查")
                } else null
            }
        }
    }

    private suspend fun searchExa(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("numResults", limit)
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://api.exa.ai/search" })
            .header("x-api-key", cfg.apiKey)
            .post(body.toRequestBody(jsonMedia))
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Exa HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val s = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, s.take(MAX_SNIPPET_CHARS), "Exa")
                } else null
            }.orEmpty()
        }
    }

    private suspend fun searchSearxng(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val base = cfg.endpointUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/search?q=$enc&format=json")
            .apply { if (cfg.apiKey.isNotBlank()) header("Authorization", "Bearer ${cfg.apiKey}") }
            .get()
            .build()
        return executeCancellable(http, req).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("SearXNG HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.take(limit)?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, c.take(MAX_SNIPPET_CHARS), "SearXNG")
                } else null
            }.orEmpty()
        }
    }

    private fun mutate(transform: (SearchConfigBlob) -> SearchConfigBlob) {
        synchronized(lock) {
            val next = transform(_config.value)
            _config.value = next
            runCatching {
                storeFile.parentFile?.mkdirs()
                val enc = cipher.encryptStringToBase64(json.encodeToString(next))
                storeFile.writeText(enc)
            }
        }
    }

    private fun loadConfig(): SearchConfigBlob = runCatching {
        if (!storeFile.exists()) return@runCatching SearchConfigBlob()
        val dec = cipher.decryptStringFromBase64(storeFile.readText())
        if (dec.isBlank()) {
            SearchConfigBlob()
        } else {
            val loaded = json.decodeFromString<SearchConfigBlob>(dec)
            val existingIds = loaded.providers.mapTo(HashSet()) { it.id }
            val missingDefaults = defaultProviders().filter { it.id !in existingIds }
            if (missingDefaults.isEmpty()) loaded else loaded.copy(providers = loaded.providers + missingDefaults)
        }
    }.getOrDefault(SearchConfigBlob())

    companion object {
        const val DEFAULT_SEARCH_RESULTS = 8
        const val MAX_SEARCH_RESULTS = 12
        const val MAX_SNIPPET_CHARS = 500
        const val MAX_DEEPSEEK_SNIPPET_CHARS = 1_200
        const val MAX_FETCH_CHARS = 18_000
        private const val MAX_DIRECT_FETCH_BYTES = 512 * 1024
        private const val MAX_FETCH_REDIRECTS = 3
        internal const val JS_SHELL_MIN_READABLE_CHARS = 250

        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        private val TRACKING_QUERY_PARAMS = setOf(
            "fbclid", "gclid", "msclkid", "yclid",
            "mc_cid", "mc_eid", "spm", "scm", "igshid", "si",
            "ved", "ei", "oq", "aqs", "gs_lcrp", "sxsrf",
            "_ga", "_gl",
        )

        private val STRIP_NON_CONTENT_REGEX = Regex(
            """<(script|style|noscript|svg|template)\b[^>]*>.*?</\1>|<!--.*?-->""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val CELL_BOUNDARY_REGEX = Regex("""</t[dh]>""", RegexOption.IGNORE_CASE)
        private val BLOCK_BOUNDARY_REGEX = Regex(
            """</(?:tr|p|div|li|h[1-6]|section|article|header|footer|main|aside|blockquote|dt|dd|table|thead|tbody)>|<br\s*/?>|<hr\s*/?>""",
            RegexOption.IGNORE_CASE,
        )
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val TITLE_TAG_REGEX = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val NUMERIC_ENTITY_REGEX = Regex("""&#(\d+);""")
        private val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")

        private val DDG_LINK_REGEX = Regex(
            """<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val DDG_SNIPPET_REGEX = Regex(
            """class="result__snippet"[^>]*>(.*?)</(?:a|div)>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val BING_RSS_ITEM_REGEX = Regex("""<item>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        private val XML_TITLE_REGEX = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
        private val XML_LINK_REGEX = Regex("""<link>(.*?)</link>""", RegexOption.DOT_MATCHES_ALL)
        private val XML_DESC_REGEX = Regex("""<description>(.*?)</description>""", RegexOption.DOT_MATCHES_ALL)

        private val BING_ALGO_REGEX = Regex(
            """<li[^>]+class="[^"]*b_algo[^"]*"[^>]*>(.*?)</li>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val H2_LINK_REGEX = Regex(
            """<h2[^>]*>.*?<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>.*?</h2>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val P_TAG_REGEX = Regex("""<p[^>]*>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        private val SOGOU_BLOCK_REGEX = Regex(
            """<div[^>]+class="[^"]*(?:vrResult|result|rb)[^"]*"[^>]*>(.*?)(?=<div[^>]+class="[^"]*(?:vrResult|result|rb)|</body|$)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val GENERIC_ANCHOR_REGEX = Regex(
            """<a[^>]+href="(https?://[^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val BAIDU_BLOCK_REGEX = Regex(
            """<div[^>]+class="[^"]*\bc-result\b[^"]*"[^>]*data-log="([^"]+)"[^>]*>(.*?)(?=<div[^>]+class="[^"]*\bc-result\b|</body|$)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val BAIDU_MU_URL_REGEX = Regex(""""mu"\s*:\s*"(https?://[^"]+)"""")
        private val HEADING_REGEX = Regex(
            """<(?:h[1-4]|span[^>]+class="[^"]*c-title[^"]*")[^>]*>(.*?)</(?:h[1-4]|span)>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        internal fun createForTest(
            storeFile: File,
            cloudBaseUrlProvider: () -> String = { "" },
            cloudSessionTokenProvider: () -> String = { "" },
            httpClient: OkHttpClient? = null,
            fetchHttpClient: OkHttpClient? = null,
            allowLoopbackForTests: Boolean = true,
            builtInSearchOverride: (suspend (String, Int) -> List<SearchHit>)? = null,
        ): SolSearchEngine = SolSearchEngine(
            storeFile = storeFile,
            cloudBaseUrlProvider = cloudBaseUrlProvider,
            cloudSessionTokenProvider = cloudSessionTokenProvider,
            customHttp = httpClient,
            customFetchHttp = fetchHttpClient,
            allowLoopbackForTests = allowLoopbackForTests,
            builtInSearchOverride = builtInSearchOverride,
        )

        internal fun containsCjk(text: String): Boolean =
            text.any { ch -> ch.code in 0x3400..0x9FFF || ch.code in 0xF900..0xFAFF }

        internal fun normalizeUrlForDedup(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed.lowercase(Locale.ROOT).trimEnd('/')
            val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "http" && scheme != "https") return trimmed.lowercase(Locale.ROOT)
            val rawHost = parsed.host?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
            if (rawHost.isEmpty()) return trimmed.lowercase(Locale.ROOT)
            val host = if (rawHost.startsWith("www.") && rawHost.count { it == '.' } >= 2) {
                rawHost.removePrefix("www.")
            } else {
                rawHost
            }
            val portPart = when {
                parsed.port <= 0 -> ""
                (scheme == "http" && parsed.port == 80) || (scheme == "https" && parsed.port == 443) -> ""
                else -> ":${parsed.port}"
            }
            val rawPath = parsed.rawPath.orEmpty().ifEmpty { "/" }
            val normPath = if (rawPath.length > 1) rawPath.trimEnd('/') else rawPath
            val normQuery = parsed.rawQuery?.takeIf { it.isNotBlank() }?.let { q ->
                q.split('&')
                    .asSequence()
                    .filter { it.isNotBlank() }
                    .filterNot { part ->
                        val k = part.substringBefore('=').lowercase(Locale.ROOT)
                        k.startsWith("utm_") || k in TRACKING_QUERY_PARAMS
                    }
                    .sorted()
                    .joinToString("&")
            }.orEmpty()
            return buildString {
                append("https://")
                append(host)
                append(portPart)
                append(normPath)
                if (normQuery.isNotEmpty()) {
                    append('?')
                    append(normQuery)
                }
            }
        }

        internal fun deduplicateHits(hits: List<SearchHit>): List<SearchHit> {
            val out = ArrayList<SearchHit>(hits.size)
            val indexByKey = HashMap<String, Int>(hits.size)
            for (hit in hits) {
                val url = hit.url.trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue
                val key = normalizeUrlForDedup(url)
                if (key.isEmpty()) continue
                val existingIdx = indexByKey[key]
                if (existingIdx == null) {
                    indexByKey[key] = out.size
                    out += hit.copy(
                        title = hit.title.trim().ifBlank { url },
                        url = url,
                        snippet = hit.snippet.trim(),
                    )
                } else {
                    val cur = out[existingIdx]
                    val incomingSnip = hit.snippet.trim()
                    if (cur.snippet.length < 40 && incomingSnip.length > cur.snippet.length) {
                        out[existingIdx] = cur.copy(snippet = incomingSnip)
                    }
                }
            }
            return out
        }

        internal fun extractHtmlTitle(html: String): String {
            val raw = TITLE_TAG_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            return stripHtml(raw).take(240)
        }

        /**
         * Converts HTML into clean, readable plain text while preserving table columns (` | `) and
         * row/block line breaks so prices, flight/train schedules, and product specs remain intact.
         */
        internal fun extractStructuredReadableText(html: String): String {
            if (html.isBlank()) return ""
            val stripped = STRIP_NON_CONTENT_REGEX.replace(html, " ")
            val withCells = CELL_BOUNDARY_REGEX.replace(stripped, " | ")
            val withBlocks = BLOCK_BOUNDARY_REGEX.replace(withCells, "\n")
            val plain = unescapeHtml(HTML_TAG_REGEX.replace(withBlocks, " "))
            val lines = plain.split('\n')
            val out = StringBuilder(minOf(plain.length, MAX_FETCH_CHARS + 512))
            var blankRun = 0
            for (rawLine in lines) {
                val normalized = rawLine
                    .replace(Regex("""[ \t\r\u00A0]+"""), " ")
                    .replace(Regex("""\s*\|\s*"""), " | ")
                    .trim()
                    .removePrefix("|")
                    .removeSuffix("|")
                    .trim()
                if (normalized.isEmpty()) {
                    if (out.isNotEmpty() && blankRun == 0) {
                        out.append('\n')
                        blankRun++
                    }
                } else {
                    if (out.isNotEmpty() && out.last() != '\n') {
                        out.append('\n')
                    }
                    out.append(normalized)
                    blankRun = 0
                    if (out.length >= MAX_FETCH_CHARS) break
                }
            }
            return out.toString().trim().take(MAX_FETCH_CHARS)
        }

        /**
         * Returns true when direct HTTP HTML appears to be an empty client-rendered JS shell or
         * interstitial (`< 250` readable chars combined with `<script>`, hydration JSON, or
         * JavaScript/verification markers).
         */
        internal fun isLikelyJsShell(rawHtml: String, extractedText: String): Boolean {
            val cleanLen = extractedText.trim().length
            if (cleanLen >= JS_SHELL_MIN_READABLE_CHARS) return false
            if (cleanLen == 0) return true
            val lower = rawHtml.lowercase(Locale.ROOT)
            return lower.contains("<script") ||
                lower.contains("__next_data__") ||
                lower.contains("__nuxt__") ||
                lower.contains("window.__initial_state__") ||
                lower.contains("captcha") ||
                lower.contains("enable javascript") ||
                lower.contains("javascript is required") ||
                lower.contains("请开启javascript") ||
                lower.contains("cf-browser-verification") ||
                lower.contains("challenge-platform")
        }

        internal fun parseDuckDuckGoHtml(html: String, limit: Int): List<SearchHit> {
            val links = DDG_LINK_REGEX.findAll(html).toList()
            val snips = DDG_SNIPPET_REGEX.findAll(html).map { stripHtml(it.groupValues[1]) }.toList()
            val hits = ArrayList<SearchHit>(minOf(links.size, limit))
            links.take(limit).forEachIndexed { idx, m ->
                val rawHref = unescapeHtml(m.groupValues[1])
                val cleanUrl = extractDdgRealUrl(rawHref)
                val title = stripHtml(m.groupValues[2])
                val snip = snips.getOrElse(idx) { "" }.take(MAX_SNIPPET_CHARS)
                if (title.isNotBlank() && (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://"))) {
                    hits += SearchHit(title = title, url = cleanUrl, snippet = snip, source = "DuckDuckGo")
                }
            }
            return hits
        }

        internal fun parseBingRss(xml: String, limit: Int): List<SearchHit> {
            val hits = mutableListOf<SearchHit>()
            BING_RSS_ITEM_REGEX.findAll(xml).take(limit).forEach { m ->
                val block = m.groupValues[1]
                val title = stripHtml(stripCdata(XML_TITLE_REGEX.find(block)?.groupValues?.get(1).orEmpty()))
                val url = unescapeHtml(stripCdata(XML_LINK_REGEX.find(block)?.groupValues?.get(1).orEmpty())).trim()
                val snip = stripHtml(stripCdata(XML_DESC_REGEX.find(block)?.groupValues?.get(1).orEmpty())).take(MAX_SNIPPET_CHARS)
                if (title.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    hits += SearchHit(title = title, url = url, snippet = snip, source = "Bing")
                }
            }
            return hits
        }

        internal fun parseBingHtml(html: String, limit: Int): List<SearchHit> {
            val hits = mutableListOf<SearchHit>()
            BING_ALGO_REGEX.findAll(html).take(limit).forEach { m ->
                val block = m.groupValues[1]
                val anchor = H2_LINK_REGEX.find(block) ?: return@forEach
                val url = unescapeHtml(anchor.groupValues[1]).trim()
                val title = stripHtml(anchor.groupValues[2])
                val snip = P_TAG_REGEX.find(block)?.groupValues?.get(1)?.let { stripHtml(it) }.orEmpty().take(MAX_SNIPPET_CHARS)
                if (title.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    hits += SearchHit(title = title, url = url, snippet = snip, source = "Bing")
                }
            }
            return hits
        }

        internal fun parseSogouMobileHtml(html: String, limit: Int): List<SearchHit> {
            val hits = mutableListOf<SearchHit>()
            SOGOU_BLOCK_REGEX.findAll(html).take(limit * 2).forEach { m ->
                if (hits.size >= limit) return@forEach
                val block = m.groupValues[1].take(4_000)
                val anchor = GENERIC_ANCHOR_REGEX.find(block) ?: return@forEach
                val rawHref = unescapeHtml(anchor.groupValues[1]).trim()
                val url = extractQueryTargetUrl(rawHref, "url") ?: rawHref
                val title = stripHtml(anchor.groupValues[2])
                val fullText = stripHtml(block)
                val snip = fullText.removePrefix(title).trim().take(MAX_SNIPPET_CHARS)
                if (title.isNotBlank() &&
                    (url.startsWith("http://") || url.startsWith("https://")) &&
                    !url.contains("sogou.com/web/searchList")
                ) {
                    hits += SearchHit(title = title, url = url, snippet = snip, source = "搜狗")
                }
            }
            return hits
        }

        internal fun parseBaiduMobileHtml(html: String, limit: Int): List<SearchHit> {
            val hits = mutableListOf<SearchHit>()
            BAIDU_BLOCK_REGEX.findAll(html).take(limit * 2).forEach { m ->
                if (hits.size >= limit) return@forEach
                val dataLog = unescapeHtml(m.groupValues[1])
                val block = m.groupValues[2].take(4_000)
                val url = BAIDU_MU_URL_REGEX.find(dataLog)?.groupValues?.get(1)?.trim().orEmpty()
                if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEach
                val title = HEADING_REGEX.find(block)?.groupValues?.get(1)?.let { stripHtml(it) }.orEmpty()
                val fullText = stripHtml(block)
                val snip = fullText.removePrefix(title).trim().take(MAX_SNIPPET_CHARS)
                if (title.isNotBlank()) {
                    hits += SearchHit(title = title, url = url, snippet = snip, source = "百度")
                }
            }
            return hits
        }

        private fun extractDdgRealUrl(href: String): String {
            extractQueryTargetUrl(href, "uddg")?.let { return it }
            return if (href.startsWith("//")) "https:$href" else href
        }

        private fun extractQueryTargetUrl(href: String, param: String): String? {
            val match = Regex("""[?&]$param=([^&]+)""").find(href)?.groupValues?.get(1) ?: return null
            val decoded = runCatching { URLDecoder.decode(match, "UTF-8") }.getOrNull()?.trim() ?: return null
            return decoded.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }

        private fun stripCdata(s: String): String =
            s.trim().removePrefix("<![CDATA[").removeSuffix("]]>").trim()

        private fun stripHtml(s: String): String =
            unescapeHtml(HTML_TAG_REGEX.replace(s, " ")).replace(Regex("\\s+"), " ").trim()

        internal fun unescapeHtml(s: String): String {
            var out = s
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&yen;", "¥")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&middot;", "·")
                .replace("&copy;", "©")
            if (out.contains("&#")) {
                out = NUMERIC_ENTITY_REGEX.replace(out) { m ->
                    val cp = m.groupValues[1].toIntOrNull()
                    if (cp != null && cp in 0x20..0x10FFFF && Character.isValidCodePoint(cp)) {
                        String(Character.toChars(cp))
                    } else {
                        m.value
                    }
                }
                out = HEX_ENTITY_REGEX.replace(out) { m ->
                    val cp = m.groupValues[1].toIntOrNull(16)
                    if (cp != null && cp in 0x20..0x10FFFF && Character.isValidCodePoint(cp)) {
                        String(Character.toChars(cp))
                    } else {
                        m.value
                    }
                }
            }
            return out
        }

        private fun readBoundedText(resp: Response, maxBytes: Int): String {
            val body = resp.body ?: return ""
            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val out = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buf = ByteArray(8192)
                var remaining = maxBytes
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
            return out.toString(charset.name())
        }

        private fun buildSsrfSafeDirectClient(base: OkHttpClient): OkHttpClient {
            val delegateDns = base.dns
            val pinnedValidatingDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (!SolDeepResearchEngine.isAllowedPublicHostName(hostname)) {
                        throw UnknownHostException("SSRF blocked host: $hostname")
                    }
                    val resolved = delegateDns.lookup(hostname)
                    if (resolved.isEmpty() || resolved.any { !SolBrowserSafetyGuard.isSafePublicAddress(it) }) {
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

        fun defaultProviders(): List<SearchProviderConfig> = listOf(
            SearchProviderConfig(
                id = "builtin_instant",
                name = "内置云端搜索（DeepSeek 引擎 · 开箱即用）",
                kind = "builtin",
                builtIn = true,
            ),
            SearchProviderConfig(
                id = "search_deepseek",
                name = "DeepSeek 官方搜索 API",
                kind = "deepseek",
                endpointUrl = "https://api.deepseek.com/v1/tools/search",
            ),
            SearchProviderConfig(
                id = "search_bocha",
                name = "博查搜索 (Bocha)",
                kind = "bocha",
                endpointUrl = "https://api.bochaai.com/v1/web-search",
            ),
            SearchProviderConfig(
                id = "search_tavily",
                name = "Tavily AI Search",
                kind = "tavily",
                endpointUrl = "https://api.tavily.com/search",
            ),
            SearchProviderConfig(
                id = "search_serper",
                name = "Serper (Google)",
                kind = "serper",
                endpointUrl = "https://google.serper.dev/search",
            ),
            SearchProviderConfig(
                id = "search_brave",
                name = "Brave Search",
                kind = "brave",
                endpointUrl = "https://api.search.brave.com/res/v1/web/search",
            ),
            SearchProviderConfig(
                id = "search_exa",
                name = "Exa Semantic Search",
                kind = "exa",
                endpointUrl = "https://api.exa.ai/search",
            ),
            SearchProviderConfig(
                id = "search_searxng",
                name = "自定义 SearXNG",
                kind = "searxng",
                endpointUrl = "",
            ),
        )
    }
}
