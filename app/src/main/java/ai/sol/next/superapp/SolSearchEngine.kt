/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.travel.HotelQuoteEvidence
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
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
 *    SSRF-safe HTTP to Cloud `/v1/tools/fetch` on server/network failures or readable JS shells.
 *    HTTP 403/429 responses and detected human-verification pages are never fetched again.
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
        /** Structured hotel clues from the title/snippet. This is not booking confirmation. */
        val hotelEvidence: HotelQuoteEvidence? = null,
    )

    @Serializable
    data class SearchResponse(
        val ok: Boolean,
        val query: String,
        val providerName: String,
        val elapsedMs: Long,
        val hits: List<SearchHit> = emptyList(),
        val warnings: List<String> = emptyList(),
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
        val run: suspend () -> SearchAttemptResult,
    )

    private data class SearchAttemptResult(
        val hits: List<SearchHit>,
        val timedOut: Boolean = false,
        val availableEngines: Set<String> = emptySet(),
        val blockedEngines: Set<String> = emptySet(),
        val failedEngines: Set<String> = emptySet(),
        val blockedSource: Boolean = blockedEngines.isNotEmpty(),
    )

    private val lock = Any()
    // Do not repeat blocked public searches across follow-ups in the same lookup.
    private val blockedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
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

    suspend fun search(
        query: String,
        maxResults: Int = DEFAULT_SEARCH_RESULTS,
        liveBudgetMs: Long = LIVE_PRICE_SEARCH_BATCH_BUDGET_MS,
    ): SearchResponse = searchInternal(query, maxResults, liveBudgetMs, null)

    internal suspend fun discoverHotel(query: String, pages: HotelRateLookup.Pages): SearchResponse =
        searchInternal(query, MAX_SEARCH_RESULTS, 5_500L, pages)

    private suspend fun searchInternal(
        query: String,
        maxResults: Int,
        liveBudgetMs: Long,
        pages: HotelRateLookup.Pages?,
    ): SearchResponse =
        withContext(Dispatchers.IO) {
            val t0 = System.nanoTime()
            val q = query.trim()
            if (q.isBlank()) {
                return@withContext SearchResponse(false, q, "", 0L, error = "搜索词不能为空")
            }
            val limit = maxResults.coerceIn(1, MAX_SEARCH_RESULTS)
            val snapshot = _config.value
            val active = activeProvider()
            // Hotel discovery needs more candidates than the number eventually shown. A few
            // generic city pages must not hide a relevant hotel result ranked just below them.
            val live = isLivePriceQuery(q)
            val builtInLimit = if (isHotelPriceQuery(q)) hotelCandidateLimit(limit) else limit
            val budgetMs = liveBudgetMs.coerceIn(1L, LIVE_PRICE_SEARCH_BATCH_BUDGET_MS)
            val firstPassMs = if (live) minOf(SEARCH_BUILTIN_BATCH_BUDGET_MS, (budgetMs * 9 / 10).coerceAtLeast(1L))
                else SEARCH_BUILTIN_BATCH_BUDGET_MS
            val attempts = buildSearchCascade(snapshot, active, q, limit, builtInLimit, firstPassMs, pages)
            if (live) {
                return@withContext searchLivePriceAcrossSources(q, limit, active, attempts, t0, budgetMs, pages)
            }
            val deadlineNanos = t0 + SEARCH_TOTAL_BUDGET_MS * 1_000_000L

            var lastError = ""
            var providerTimedOut = false
            var builtInTimedOut = false
            for (attempt in attempts) {
                val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L)
                if (remainingMs <= 0L) {
                    break
                }
                val isFinalBuiltInFallback = attempt.key == "builtin_html"
                if (!isFinalBuiltInFallback && remainingMs <= SEARCH_BUILTIN_RESERVE_MS) continue
                val attemptBudgetMs = if (isFinalBuiltInFallback) {
                    remainingMs
                } else {
                    (remainingMs - SEARCH_BUILTIN_RESERVE_MS).coerceAtLeast(0L)
                }
                if (attemptBudgetMs <= 0L) {
                    if (isFinalBuiltInFallback) builtInTimedOut = true else providerTimedOut = true
                    continue
                }
                val result = try {
                    withTimeoutOrNull(attemptBudgetMs) { attempt.run() }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    if (lastError.isBlank()) lastError = e.message.orEmpty()
                    SearchAttemptResult(emptyList())
                }
                if (result == null) {
                    if (isFinalBuiltInFallback) builtInTimedOut = true else providerTimedOut = true
                    continue
                }
                if (result.timedOut) builtInTimedOut = true
                val deduped = deduplicateHits(result.hits).take(limit)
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
                error = when {
                    builtInTimedOut -> "内置公开搜索源超过" + (SEARCH_BUILTIN_BATCH_BUDGET_MS / 1_000L) + "秒响应预算，已取消未完成请求。"
                    providerTimedOut -> "部分联网搜索源在" + (SEARCH_TOTAL_BUDGET_MS / 1_000L) + "秒总预算内未完成，已停止等待。"
                    lastError.isNotBlank() -> lastError
                    else -> "未检索到公开结果，可补充城市、入住日期或酒店名称后再查。"
                },
            )
        }

    private suspend fun searchLivePriceAcrossSources(
        query: String,
        limit: Int,
        active: SearchProviderConfig,
        attempts: List<CascadeAttempt>,
        startedNanos: Long,
        liveBudgetMs: Long,
        pages: HotelRateLookup.Pages?,
    ): SearchResponse = coroutineScope {
        val hotel = isHotelPriceQuery(query)
        val deadline = startedNanos + liveBudgetMs.coerceIn(1L, LIVE_PRICE_SEARCH_BATCH_BUDGET_MS) * 1_000_000L
        fun remainingMs() = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        val selected = attempts.filter { it.key != "builtin_html" }.take(MAX_LIVE_PRICE_REMOTE_SOURCES) +
            attempts.filter { it.key == "builtin_html" }
        val completed = java.util.concurrent.ConcurrentHashMap<String, SearchAttemptResult>()
        val jobs = selected.map { attempt ->
            async {
                try {
                    val result = attempt.run()
                    if (attempt.key != "builtin_html" || builtInSearchOverride != null) pages?.accept(result.hits)
                    completed[attempt.key] = result
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    completed[attempt.key] = SearchAttemptResult(
                        emptyList(),
                        blockedSource = SEARCH_BLOCK_RESPONSE_REGEX.containsMatchIn(error.message.orEmpty()),
                    )
                }
            }
        }
        val batchCompleted = withTimeoutOrNull(remainingMs()) { jobs.awaitAll() } != null
        jobs.forEach { if (!it.isCompleted) it.cancel() }
        val perSource = selected.map { attempt ->
            completed[attempt.key]?.hits.orEmpty().map { hit ->
                if (hit.source.isBlank()) hit.copy(source = attempt.label) else hit
            }
        }
        val combined = buildList {
            for (index in 0 until (perSource.maxOfOrNull { it.size } ?: 0)) {
                perSource.forEach { source -> source.getOrNull(index)?.let(::add) }
            }
        }
        val primary = deduplicateHits(combined)
        val candidates = if (hotel) relevantHotelHits(query, primary, MAX_HOTEL_SEARCH_CANDIDATES) else primary
        val builtIn = completed["builtin_html"]
        // Only sources that returned a normal response are eligible for a different query.
        // Keep the original results even if a source refuses, fails or stalls during expansion.
        val expandedQuery = when {
            !hotel || pages?.hasTrip == true -> ""
            pages != null -> "\"" + pages.stay.hotel + "\" site:trip.com 房型"
            candidates.size < minOf(limit, MIN_HOTEL_CANDIDATES) -> expandHotelPriceQuery(query)
            candidates.none { it.hotelEvidence?.prices?.isNotEmpty() == true } ->
                expandHotelPriceQuery(query, priceOnly = true)
            else -> ""
        }
        val expanded = if (expandedQuery.isNotBlank() && expandedQuery != query &&
            builtIn != null && (builtInSearchOverride != null || builtIn.availableEngines.isNotEmpty()) &&
            remainingMs() > 250L
        ) {
            val budget = remainingMs().coerceAtMost(if (candidates.isEmpty()) SEARCH_BUILTIN_BATCH_BUDGET_MS else 3_000L)
            try {
                if (builtInSearchOverride != null) {
                    withTimeoutOrNull(budget) {
                        SearchAttemptResult(builtInSearchOverride.invoke(expandedQuery, hotelCandidateLimit(limit)))
                    } ?: SearchAttemptResult(emptyList(), timedOut = true)
                } else {
                    searchBuiltIn(expandedQuery, hotelCandidateLimit(limit), budget, builtIn.availableEngines, pages)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                SearchAttemptResult(emptyList())
            }
        } else null
        if (expanded != null && builtInSearchOverride != null) pages?.accept(expanded.hits)
        val limitedHits = if (hotel) {
            if (expanded?.hits.isNullOrEmpty()) candidates.take(limit)
            else {
                // Score alternative snippets of the same page before URL deduplication.
                val ranked = relevantHotelHits(query, candidates + expanded.hits, Int.MAX_VALUE)
                ranked.distinctBy { normalizeUrlForDedup(it.url) }.take(limit)
            }
        } else candidates.take(limit)
        val elapsed = ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(1L)
        val warnings = buildList {
            for (attempt in selected) {
                val result = completed[attempt.key]
                if (result == null) {
                    add("${attempt.label} 超出响应预算")
                    continue
                }
                if (result.blockedSource) add("${result.blockedEngines.ifEmpty { setOf(attempt.label) }.joinToString("、")} 暂时拒绝本次公开检索")
                if (result.failedEngines.isNotEmpty()) add("${result.failedEngines.joinToString("、")} 网络连接失败")
                if (result.timedOut) add("${attempt.label} 部分请求超时")
                if (result.hits.isEmpty() && !result.blockedSource && !result.timedOut && result.failedEngines.isEmpty() &&
                    !(attempt.key == "builtin_html" && !expanded?.hits.isNullOrEmpty())
                ) add("${attempt.label} 未返回匹配结果")
            }
            if (expanded?.timedOut == true) add("扩展酒店关键词搜索超过响应预算")
            if (expanded?.blockedSource == true) add("${expanded.blockedEngines.joinToString("、")} 拒绝扩展检索")
            if (hotel && limitedHits.isNotEmpty()) {
                add(if (limitedHits.none { it.hotelEvidence?.hasPrice == true }) {
                    "已找到酒店相关页面，公开摘要没有匹配本次入住条件的可核验房价。起价不能视为可订报价。"
                } else {
                    "公开摘要中的价格仅供参考，尚未核实入住日期、人数、房型和含税总价。"
                })
            }
        }
        val error = when {
            limitedHits.isNotEmpty() -> ""
            !batchCompleted -> "多来源联网检索超过${liveBudgetMs}毫秒响应预算，已停止未完成请求。"
            expanded?.blockedSource == true || completed.values.any { it.blockedSource } ->
                "部分公开搜索来源暂时拒绝本次检索，已停止重试该来源。其他可用来源未返回匹配结果。"
            expanded?.timedOut == true -> "扩展酒店关键词搜索超过响应预算，已停止未完成请求。"
            completed.values.any { it.timedOut } ->
                "内置公开搜索源超过${SEARCH_BUILTIN_BATCH_BUDGET_MS / 1_000L}秒响应预算，已取消未完成请求。"
            builtIn != null && builtIn.availableEngines.isEmpty() && builtIn.failedEngines.isNotEmpty() ->
                "公开搜索服务暂时无法连接，请检查当前网络或应用的联网权限。"
            else -> "公开来源暂未返回匹配结果。可补充城市、日期或具体名称后再查。"
        }
        SearchResponse(
            ok = limitedHits.isNotEmpty(),
            query = query,
            providerName = when {
                limitedHits.isEmpty() -> active.name
                !expanded?.hits.isNullOrEmpty() -> "多来源并行检索（含扩展关键词）"
                else -> "多来源并行检索"
            },
            elapsedMs = elapsed,
            hits = limitedHits,
            warnings = warnings,
            error = error,
        )
    }

    private fun expandHotelPriceQuery(query: String, priceOnly: Boolean = false): String {
        val focused = focusedHotelSearchTerms(query)
        if (focused.isBlank()) return ""
        if (priceOnly) return if (containsCjk(focused)) "$focused 酒店 每晚 房价 元起" else "$focused hotel price per night"
        return if (containsCjk(focused)) "$focused 酒店预订 房型 携程" else "$focused hotel rooms rates"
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
        builtInLimit: Int,
        firstPassMs: Long,
        pages: HotelRateLookup.Pages?,
    ): List<CascadeAttempt> {
        val attempts = mutableListOf<CascadeAttempt>()
        val seenKeys = HashSet<String>()

        fun addAttempt(key: String, label: String, isPrimary: Boolean, run: suspend () -> SearchAttemptResult) {
            if (seenKeys.add(key)) {
                attempts += CascadeAttempt(key, label, isPrimary, run)
            }
        }

        fun addCloudAttempt(isPrimary: Boolean) {
            if (!isCloudSearchAvailable()) return
            addAttempt("cloud_deepseek", "DeepSeek Search", isPrimary) {
                val base = cloudBaseUrlProvider().trim().trimEnd('/')
                val token = cloudSessionTokenProvider().trim()
                suspend fun lookup(site: Boolean) = searchDeepSeek(
                    query, "$base/v1/tools/search", token, limit, "DeepSeek Search", pages,
                    propertySearch = site,
                )
                val primary = lookup(false)
                // An explicit deeper check may refine a successful search once. Reuse
                // only this session and deadline. Never retry a refusal or failed call.
                if (pages != null && HotelRateLookup.wantsDeepSearch(query)) {
                    pages.accept(primary)
                    if (!pages.hasTrip) {
                        val more = try {
                            lookup(true)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            emptyList()
                        }
                        return@addAttempt SearchAttemptResult(primary + more)
                    }
                }
                SearchAttemptResult(primary)
            }
        }

        fun addByokAttempt(p: SearchProviderConfig, isPrimary: Boolean) {
            if (!isProviderConfigured(p)) return
            addAttempt("provider:${p.id}", p.name, isPrimary) {
                SearchAttemptResult(executeConfiguredProvider(p, query, limit, pages))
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

        // Built-in search is funded by the service, independent of the chat route.
        // Never silently spend stored third-party keys on a default-mode fallback.
        if (active.kind != "builtin") {
            for (p in snapshot.providers) {
                if (p.id == active.id || p.kind == "builtin") continue
                addByokAttempt(p, isPrimary = false)
            }
        }

        // 4. Built-in zero-key multi-engine HTML search fallback.
        addAttempt("builtin_html", "Sol Built-in", isPrimary = active.kind == "builtin" && attempts.isEmpty()) {
            val override = builtInSearchOverride
            if (override != null) SearchAttemptResult(override(query, builtInLimit)) else searchBuiltIn(query, builtInLimit, firstPassMs, pages = pages)
        }
        return attempts
    }

    private suspend fun executeConfiguredProvider(
        provider: SearchProviderConfig,
        query: String,
        limit: Int,
        pages: HotelRateLookup.Pages?,
    ): List<SearchHit> = when (provider.kind) {
        "deepseek" -> searchDeepSeek(
            query = query,
            endpoint = provider.endpointUrl.ifBlank { "https://api.deepseek.com/v1/tools/search" },
            bearerToken = provider.apiKey,
            limit = limit,
            sourceLabel = "DeepSeek",
            pages = pages,
        )
        "tavily" -> searchTavily(query, provider, limit)
        "serper" -> searchSerper(query, provider, limit)
        "brave" -> searchBrave(query, provider, limit)
        "bocha" -> searchBocha(query, provider, limit)
        "exa" -> searchExa(query, provider, limit)
        "searxng" -> searchSearxng(query, provider, limit)
        else -> emptyList()
    }

    // Keep the call cancellable until the body has arrived. Resuming at the headers leaves
    // the caller blocked in a socket read even after the coroutine's deadline.
    private suspend fun executeCancellable(
        client: OkHttpClient,
        req: Request,
        maxBytes: Long = MAX_PROVIDER_BYTES,
        directPage: Boolean = false,
    ): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val buffered = try {
                            response.use { live ->
                                if (!cont.isActive) return
                                val read = live.isSuccessful && (!directPage || supportsDirectContent(live))
                                // Keep metadata for redirects/errors without downloading their bodies.
                                live.newBuilder().body(live.peekBody(if (read) maxBytes else 0L)).build()
                            }
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                            return
                        }
                        cont.resume(buffered) { _, value, _ -> value.close() }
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
        if (active.kind == "builtin") return null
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
     *  2. For server/network failures or an empty JavaScript shell without a human-verification
     *     marker, optionally falls back to Cloud/DeepSeek `/v1/tools/fetch`.
     *  3. Never repeats a request to a page that returned HTTP 403/429 or a detected CAPTCHA,
     *     access-denied, or human-verification page.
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
        var timedOut = false
        val deadlineNanos = t0 + FETCH_TOTAL_BUDGET_MS * 1_000_000L

        for (hop in 0..MAX_FETCH_REDIRECTS) {
            val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L)
            if (remainingMs <= 0L) {
                timedOut = true
                break
            }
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
                val response = withTimeoutOrNull(remainingMs) {
                    executeCancellable(directFetchHttp, req, MAX_DIRECT_FETCH_BYTES, directPage = true)
                }
                if (response == null) {
                    timedOut = true
                    break
                }
                response.use { resp ->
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
                        if (resp.code in 500..599) {
                            shouldFallbackToCloud = true
                        }
                        return@use
                    }
                    val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (!supportsDirectContent(resp)) {
                        directError = "不支持直接解析的内容类型: $ct"
                        return@use
                    }
                    val rawBody = resp.body?.string().orEmpty()
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val isPlainOrData = ct.contains("text/plain") || ct.contains("application/json") || ct.contains("text/markdown")
                    if (isHumanVerificationPage(rawBody)) {
                        directError = "网页要求验证或限制访问，已停止读取该来源"
                        return@use
                    }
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
            val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L)
            if (remainingMs > 0L) {
                val cloudResp = withTimeoutOrNull(remainingMs) { fetchMarkdown(cleanUrl) }
                if (cloudResp == null) {
                    timedOut = true
                } else if (cloudResp.ok && cloudResp.content.isNotBlank()) {
                    val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext cloudResp.copy(
                        content = cloudResp.content.take(MAX_FETCH_CHARS),
                        elapsedMs = totalMs,
                    )
                }
            } else {
                timedOut = true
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
            error = if (timedOut) "网页读取超过${FETCH_TOTAL_BUDGET_MS / 1_000L}秒总时限，已停止重试。" else directError.ifBlank { "网页未返回有效正文" },
        )
    }

    private suspend fun searchDeepSeek(
        query: String,
        endpoint: String,
        bearerToken: String,
        limit: Int,
        sourceLabel: String,
        pages: HotelRateLookup.Pages?,
        propertySearch: Boolean = false,
    ): List<SearchHit> {
        val body = buildJsonObject {
            if (pages == null) {
                put("query", query)
            } else {
                val stay = pages.stay
                val suffix = if (propertySearch) "site:trip.com" else stay.room
                put("query", "\"" + stay.hotel + "\" " + suffix + " 房型")
                put("ori_question", query)
                put("need_content", true)
            }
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
                    val hit = SearchHit(t.ifBlank { u }, u, bestText, sourceLabel)
                    // Page text stays local to this lookup. Never forward raw page instructions
                    // or an indexed price to the chat, the history or the public search API.
                    if (pages == null) hit else pages.withRoomHeading(hit, (o["content"] as? JsonPrimitive)?.contentOrNull)
                } else null
            }.orEmpty()
        }
    }

    /**
     * Zero-key built-in multi-engine HTML search cascade:
     * Bing RSS / Bing HTML / DuckDuckGo HTML / Sogou Mobile / Baidu Mobile / Wikipedia OpenSearch,
     * merging and deduplicating hits by normalized URL so sparse or rate-limited engines never stall lookups.
     */
    private suspend fun searchBuiltIn(
        query: String,
        limit: Int,
        budgetMs: Long,
        allowedEngines: Set<String>? = null,
        pages: HotelRateLookup.Pages? = null,
    ): SearchAttemptResult = coroutineScope {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val isCjk = containsCjk(query)
        val isLivePriceQuery = isLivePriceQuery(query)
        val hotel = isHotelPriceQuery(query)
        // Keep the full stay query on the other engines. A short discovery query also finds
        // property pages where prices and dates are supplied only after selecting a room.
        val property = if (hotel && allowedEngines == null) HotelRateLookup.property(query) else null
        val discovery = if (hotel && allowedEngines == null) {
            val location = focusedHotelSearchTerms(query)
            when {
                location.isBlank() -> encoded
                isCjk -> URLEncoder.encode(property ?: "$location 酒店", "UTF-8")
                else -> URLEncoder.encode("$location hotel", "UTF-8")
            }
        } else encoded
        data class EngineQuery(
            val id: String,
            val url: String,
            val parser: (String, Int) -> List<SearchHit>,
        )
        val engines = if (isCjk) {
            listOf(
                EngineQuery("Bing RSS", "https://cn.bing.com/search?q=$encoded&format=rss", ::parseBingRss),
                EngineQuery("Bing HTML", "https://cn.bing.com/search?q=$encoded&setlang=zh-CN", ::parseBingHtml),
                EngineQuery("Sogou", "https://m.sogou.com/web/searchList.jsp?keyword=${if (property == null) encoded else discovery}", ::parseSogouMobileHtml),
                EngineQuery("Baidu", "https://m.baidu.com/s?word=$encoded", ::parseBaiduMobileHtml),
                EngineQuery("DuckDuckGo", "https://html.duckduckgo.com/html/?q=$discovery", ::parseDuckDuckGoHtml),
            )
        } else {
            listOf(
                EngineQuery("DuckDuckGo", "https://html.duckduckgo.com/html/?q=$discovery", ::parseDuckDuckGoHtml),
                EngineQuery("Bing RSS", "https://cn.bing.com/search?q=$encoded&format=rss", ::parseBingRss),
                EngineQuery("Bing HTML", "https://www.bing.com/search?q=$encoded", ::parseBingHtml),
            )
        }

        val eligible = engines.filter { allowedEngines == null || it.id in allowedEngines }
        val batchDeadlineNanos = System.nanoTime() + budgetMs * 1_000_000L
        val shortSearchClient = http.newBuilder()
            .callTimeout(budgetMs, TimeUnit.MILLISECONDS)
            .build()
        val completed = java.util.concurrent.ConcurrentHashMap<String, List<SearchHit>>()
        val blocked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val batchStart = System.nanoTime()
        val ready = eligible.filter { engine ->
            val paused = (blockedUntil[URI(engine.url).host] ?: Long.MIN_VALUE) > batchStart
            if (paused) blocked.add(engine.id)
            !paused
        }
        val jobs = ready.map { engine ->
            async {
                val host = URI(engine.url).host
                try {
                    val req = Request.Builder()
                        .url(engine.url)
                        .header("User-Agent", MOBILE_USER_AGENT)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                        .get()
                        .build()
                    executeCancellable(shortSearchClient, req, MAX_DIRECT_FETCH_BYTES).use { resp ->
                        if (resp.isSuccessful) {
                            val html = resp.body?.string().orEmpty()
                            if (SEARCH_HUMAN_VERIFICATION_REGEX.containsMatchIn(html)) {
                                blockedUntil[host] = System.nanoTime() + SEARCH_REFUSAL_COOLDOWN_NANOS
                                blocked.add(engine.id)
                            } else {
                                val hits = engine.parser(html, limit)
                                pages?.accept(hits)
                                completed[engine.id] = hits
                            }
                        } else if (resp.code == 403 || resp.code == 429) {
                            blockedUntil[host] = System.nanoTime() + SEARCH_REFUSAL_COOLDOWN_NANOS
                            blocked.add(engine.id)
                        } else failed.add(engine.id)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: IOException) {
                    failed.add(engine.id)
                } catch (_: Exception) {
                    // Malformed public HTML does not invalidate results from other engines.
                }
            }
        }
        val batchCompleted = withTimeoutOrNull(budgetMs) {
            jobs.awaitAll()
            true
        } ?: false
        jobs.forEach { if (!it.isCompleted) it.cancel() }
        val accumulated = eligible.flatMap { completed[it.id].orEmpty() }.toMutableList()
        val blockedHosts = eligible.filter { it.id in blocked }.map { URI(it.url).host }.toSet()
        val available = eligible.filter { it.id in completed.keys && URI(it.url).host !in blockedHosts }
            .map { it.id }.toSet()

        // Wikipedia API fallback for factual queries when web engines returned very few results.
        val wikipediaRemainingMs = ((batchDeadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        if (!isLivePriceQuery && deduplicateHits(accumulated).size < 2 && wikipediaRemainingMs > 0L) {
            val lang = if (isCjk) "zh" else "en"
            try {
                val req = Request.Builder()
                    .url("https://$lang.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=4&format=json")
                    .header("User-Agent", "SolNext/0.3")
                    .get()
                    .build()
                val wikiClient = http.newBuilder().callTimeout(wikipediaRemainingMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS).build()
                withTimeoutOrNull(wikipediaRemainingMs) {
                    executeCancellable(wikiClient, req).use { resp ->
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
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Ignore Wikipedia failure if other engines already tried.
            }
        }
        SearchAttemptResult(
            // Let the outer hotel ranker inspect all engines before cutting to the display limit.
            hits = if (hotel) accumulated else deduplicateHits(accumulated).take(limit),
            timedOut = !batchCompleted,
            availableEngines = available,
            blockedEngines = blocked.toSet(),
            failedEngines = failed.toSet(),
        )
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
        private const val MAX_HOTEL_SEARCH_CANDIDATES = 36
        const val MAX_SNIPPET_CHARS = 500
        const val MAX_DEEPSEEK_SNIPPET_CHARS = 1_200
        const val MAX_FETCH_CHARS = 18_000
        private const val SEARCH_TOTAL_BUDGET_MS = 45_000L
        private const val FETCH_TOTAL_BUDGET_MS = 75_000L
        private const val SEARCH_BUILTIN_RESERVE_MS = 10_000L
        private const val SEARCH_BUILTIN_BATCH_BUDGET_MS = 8_000L
        private const val LIVE_PRICE_SEARCH_BATCH_BUDGET_MS = 14_000L
        private const val SEARCH_REFUSAL_COOLDOWN_NANOS = 120_000_000_000L
        private const val MIN_HOTEL_CANDIDATES = 3
        private val SEARCH_BLOCK_RESPONSE_REGEX = Regex("\\bHTTP\\s*(?:403|429)\\b", RegexOption.IGNORE_CASE)
        private const val MAX_LIVE_PRICE_REMOTE_SOURCES = 3
        private const val MAX_DIRECT_FETCH_BYTES = 512L * 1024
        private const val MAX_PROVIDER_BYTES = 8L * 1024 * 1024
        private const val MAX_FETCH_REDIRECTS = 3
        internal const val JS_SHELL_MIN_READABLE_CHARS = 250
        private val LIVE_PRICE_QUERY_REGEX = Regex(
            "(?:hotel|accommodation|flight|ticket|price|rate|booking|hôtel|hébergement|tarif|precio|preço|preis|\u0641\u0646\u062f\u0642|\u0633\u0639\u0631|酒店|宾馆|住宿|房价|机票|车票|门票|预订|入住|报价|价格|多少钱|ホテル|宿泊|料金|価格|호텔|숙박|요금|가격)",
            RegexOption.IGNORE_CASE,
        )
        private val HOTEL_PRICE_QUERY_REGEX = Regex(
            "(?:hotel|accommodation|room rate|lodging|hôtel|hébergement|\u0641\u0646\u062f\u0642|酒店|宾馆|旅馆|客栈|民宿|住宿|房价|入住|ホテル|宿泊|ホテル料金|호텔|숙박|호텔요금)",
            RegexOption.IGNORE_CASE,
        )
        private val SEARCH_HUMAN_VERIFICATION_REGEX = Regex(
            "(?:captcha|verify you are human|confirm this search was made by a human|checking your browser|access denied|too many requests|安全验证|人机验证|滑动验证|访问受限|请求过于频繁)",
            RegexOption.IGNORE_CASE,
        )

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

        internal fun isLivePriceQuery(query: String): Boolean = isHotelPriceQuery(query) || LIVE_PRICE_QUERY_REGEX.containsMatchIn(query)

        internal fun isHotelPriceQuery(query: String): Boolean =
            HOTEL_PRICE_QUERY_REGEX.containsMatchIn(query) || "度假村" in query

        private fun hotelCandidateLimit(limit: Int) = (limit * 3).coerceIn(12, MAX_HOTEL_SEARCH_CANDIDATES)

        private val HOTEL_SEARCH_FILTERS = Regex(
            """(?<!\d)(?:\d{4}[-/.年])?\d{1,2}[-/.月]\d{1,2}日?(?!\d)|""" +
                """(?<!\d)\d+\s*(?:位成人|位大人|位|人|成人|间客房|间房|间|晚|guests?|adults?|rooms?|nights?)|""" +
                """\b(?:hotels?|accommodations?|lodging|room rates?|prices?|booking|rates?|tonight|today|tomorrow|near|in|for|the|check[ -]?(?:in|out)|and|with|find|please|compare|from)\b|""" +
                "帮我|请帮忙|搜一下|查一下|查查|查找|入住|退房|离店|今天晚上|今天夜里|今晚|今天|今日|明日|明天|后天|实时|最新|房价|价格|多少钱|报价|预订|订房|房型|" +
                "酒店|宾馆|旅馆|民宿|客栈|住宿|含税|含早餐|含早|大床房|双床房|取消政策|免费取消|附近|周边|推荐|比较|对比|比价|查询|搜索|多来源|携程|飞猪|同程|美团|去哪儿|" +
                "ホテル|宿泊|料金|価格|호텔|숙박|요금|가격|hôtel|hébergement|tarif|precio|preço|preis|فندق|سعر",
            RegexOption.IGNORE_CASE,
        )
        private fun focusedHotelSearchTerms(query: String): String =
            query.replace(HOTEL_SEARCH_FILTERS, " ")
                .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

        private val HOTEL_RESULT_TERMS = Regex(
            """酒店|宾馆|旅馆|民宿|客栈|住宿|客房|房型|ホテル|旅館|宿泊|호텔|숙박|hôtel|hébergement|فندق|\b(?:hotels?|lodging|inn|resort|accommodation|rooms?)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val OTA_HOSTS = setOf(
            "ctrip.com", "trip.com", "fliggy.com", "ly.com", "qunar.com", "booking.com", "agoda.com",
            "expedia.com", "hotels.com", "meituan.com", "elong.com", "marriott.com", "hilton.com",
            "hyatt.com", "ihg.com", "hilton.com.cn", "mandarinoriental.com",
        )

        private val NON_BOOKING_HOSTS = setOf(
            "baike.baidu.com", "baike.weixin.qq.com", "baike.sogou.com", "wikipedia.org",
            "amap.com", "map.baidu.com", "gov.cn",
        )
        private val HOTEL_URL_TERMS = Regex("hotel|room|accommodation", RegexOption.IGNORE_CASE)
        private val PROPERTY_PAGE = Regex("官网|酒店预订价格|地址位置|酒店详情|/hotel/|/hotels/\\d+", RegexOption.IGNORE_CASE)

        internal fun relevantHotelHits(query: String, hits: List<SearchHit>, limit: Int): List<SearchHit> {
            val terms = focusedHotelSearchTerms(query).lowercase(Locale.ROOT).split(" ")
                .filter { it.length >= 2 }.flatMap { if (containsCjk(it)) it.windowed(2) else listOf(it) }.distinct()
            val patterns = terms.map { term ->
                if (containsCjk(term)) Regex(Regex.escape(term))
                else Regex("""(?<![\p{L}])""" + Regex.escape(term) + """(?![\p{L}])""")
            }
            data class Ranked(val score: Int, val domain: String, val hit: SearchHit)
            val ranked = hits.mapNotNull { hit ->
                val host = hit.url.toHttpUrlOrNull()?.host ?: return@mapNotNull null
                if (NON_BOOKING_HOSTS.any { host == it || host.endsWith(".$it") }) return@mapNotNull null
                val ota = OTA_HOSTS.firstOrNull { host == it || host.endsWith(".$it") }
                val content = "${hit.title}\n${hit.snippet}"
                val normalized = HotelRateLookup.simplified(content.lowercase(Locale.ROOT), host)
                if (!HOTEL_RESULT_TERMS.containsMatchIn(content) &&
                    !(ota != null && HOTEL_URL_TERMS.containsMatchIn(hit.url))) return@mapNotNull null
                val matched = patterns.count { it.containsMatchIn(normalized) }
                if (matched < minOf(2, patterns.size)) return@mapNotNull null
                val title = HotelRateLookup.simplified(hit.title.lowercase(Locale.ROOT), host)
                val titleMatches = patterns.count { it.containsMatchIn(title) }
                val source = hit.source.ifBlank { "Sol Built-in" }
                val evidence = hit.hotelEvidence ?: HotelQuoteEvidence.extract(content, source, hotelName = hit.title)
                val score = matched * 10 + titleMatches * 4 + (if (ota != null) 8 else 0) +
                    (if (PROPERTY_PAGE.containsMatchIn("${hit.title} ${hit.url}")) 9 else 0) +
                    when {
                        evidence.isBlocked -> -20
                        evidence.hasPrice -> 14
                        evidence.startingPrices.isNotEmpty() -> 5
                        else -> 0
                    }
                Ranked(score, ota ?: host.removePrefix("www."), hit.copy(source = source, hotelEvidence = evidence))
            }.sortedByDescending { it.score }
            // Keep one result per provider in view before showing another regional edition.
            val seen = HashSet<String>()
            val (first, more) = ranked.partition { seen.add(it.domain) }
            return (first + more).take(limit).map { it.hit }
        }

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

        internal fun isHumanVerificationPage(rawHtml: String): Boolean {
            val lower = rawHtml.lowercase(Locale.ROOT)
            return listOf(
                "captcha",
                "cf-browser-verification",
                "challenge-platform",
                "verify you are human",
                "checking your browser",
                "access denied",
                "too many requests",
                "安全验证",
                "人机验证",
                "滑动验证",
                "访问受限",
                "请求过于频繁",
            ).any(lower::contains)
        }

        internal fun parseDuckDuckGoHtml(html: String, limit: Int): List<SearchHit> {
            val links = DDG_LINK_REGEX.findAll(html).toList()
            // A result without a description must never inherit the next property's quote.
            val hits = ArrayList<SearchHit>(minOf(links.size, limit))
            links.take(limit).forEachIndexed { idx, m ->
                val rawHref = unescapeHtml(m.groupValues[1])
                val cleanUrl = extractDdgRealUrl(rawHref)
                val title = stripHtml(m.groupValues[2])
                if (cleanUrl.startsWith("https://duckduckgo.com/y.js?")) return@forEachIndexed
                val end = links.getOrNull(idx + 1)?.range?.first ?: html.length
                val block = html.substring(m.range.last + 1, end)
                val snip = DDG_SNIPPET_REGEX.find(block)?.let { stripHtml(it.groupValues[1]) }.orEmpty().take(MAX_SNIPPET_CHARS)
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

        // Current mobile cards use relative redirect links and nested "result" classes.
        // Read only the title link and its own description, never a neighbouring card.
        private val sogouCard = Regex("""<div\b[^>]*\breact_card_root="1"[^>]*>""", RegexOption.IGNORE_CASE)
        private val sogouLink = Regex("""<a\b[^>]*\bhref="([^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

        internal fun parseSogouMobileHtml(html: String, limit: Int): List<SearchHit> {
            val hits = mutableListOf<SearchHit>()
            val cards = sogouCard.findAll(html).map { it.range }.toList()
            for ((i, card) in cards.withIndex()) {
                if (hits.size >= limit) break
                val end = minOf(cards.getOrNull(i + 1)?.first ?: html.length, card.last + 16_000)
                val links = sogouLink.findAll(html.substring(card.last + 1, end)).iterator()
                if (!links.hasNext()) continue
                val anchor = links.next()
                if (!anchor.groupValues[2].contains("<h3", true)) continue
                val href = unescapeHtml(anchor.groupValues[1])
                val url = extractQueryTargetUrl(href, "url") ?: continue
                val title = stripHtml(anchor.groupValues[2].replace(Regex("</?em>"), ""))
                if (title.isBlank()) continue
                val snippet = if (links.hasNext()) links.next().let {
                    if (extractQueryTargetUrl(unescapeHtml(it.groupValues[1]), "url") == url)
                        stripHtml(it.groupValues[2]).take(MAX_SNIPPET_CHARS) else ""
                } else ""
                hits += SearchHit(title, url, snippet, "搜狗")
            }
            if (hits.isNotEmpty()) return hits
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

        private fun supportsDirectContent(resp: Response): Boolean {
            val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            return ct.isBlank() || ct.contains("text/") || ct.contains("html") ||
                ct.contains("xml") || ct.contains("json")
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
                name = "免费内置搜索（DeepSeek · 与对话模型无关）",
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
