/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Multi-mode Web Search & Clean-Markdown Fetch Engine for Sol Next Android:
 * 1. **Cloud DeepSeek Search & Fetch Proxy (`builtin_instant` when signed in)**: Automatically uses
 *    Sol's authenticated VPS proxy to DeepSeek Search (`/v1/tools/search`) and Fetch (`/v1/tools/fetch`)
 *    without embedding any upstream API key in the client binary, falling back seamlessly to zero-key
 *    local search when signed out or offline.
 * 2. **User-Configurable BYOK Search APIs**: DeepSeek, Bocha (博查), Tavily, Serper (Google),
 *    Brave Search, Exa, or any custom SearXNG endpoint (keys hardware-encrypted at rest).
 */
class SolSearchEngine(
    context: Context,
    private val cloudBaseUrlProvider: () -> String = { "" },
    private val cloudSessionTokenProvider: () -> String = { "" },
) {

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

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-search-v1-aes")
    private val storeFile = File(File(context.applicationContext.filesDir, "config"), "search_v1.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
    }
    private val fetchHttp by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(32, TimeUnit.SECONDS)
            .callTimeout(36, TimeUnit.SECONDS)
            .build()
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

    suspend fun search(query: String, maxResults: Int = 6): SearchResponse = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val q = query.trim()
        if (q.isBlank()) {
            return@withContext SearchResponse(false, q, "", 0L, error = "搜索词不能为空")
        }
        val provider = activeProvider()
        var effectiveProviderName = provider.name
        val res = runCatching {
            when (provider.kind) {
                "deepseek" -> if (provider.apiKey.isNotBlank()) {
                    searchDeepSeek(
                        query = q,
                        endpoint = provider.endpointUrl.ifBlank { "https://api.deepseek.com/v1/tools/search" },
                        bearerToken = provider.apiKey,
                        limit = maxResults,
                        sourceLabel = "DeepSeek",
                    )
                } else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "tavily" -> if (provider.apiKey.isNotBlank()) searchTavily(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "serper" -> if (provider.apiKey.isNotBlank()) searchSerper(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "brave" -> if (provider.apiKey.isNotBlank()) searchBrave(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "bocha" -> if (provider.apiKey.isNotBlank()) searchBocha(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "exa" -> if (provider.apiKey.isNotBlank()) searchExa(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                "searxng" -> if (provider.endpointUrl.isNotBlank()) searchSearxng(q, provider, maxResults) else {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
                else -> {
                    searchCloudOrBuiltIn(q, maxResults).also { (name, _) -> effectiveProviderName = name }.second
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            // Automatic fallback to zero-key built-in search if external provider fails
            val fallback = try {
                searchBuiltIn(q, maxResults)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!fallback.isNullOrEmpty()) {
                effectiveProviderName = "Sol Built-in (fallback)"
                fallback
            } else {
                val ms = (System.nanoTime() - t0) / 1_000_000L
                return@withContext SearchResponse(false, q, provider.name, ms, error = e.message ?: "搜索请求失败")
            }
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        SearchResponse(
            ok = res.isNotEmpty(),
            query = q,
            providerName = effectiveProviderName,
            elapsedMs = ms,
            hits = res.take(maxResults),
            error = if (res.isEmpty()) "未检索到公开结果，可尝试更换关键词或切换搜索接口。" else "",
        )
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
        val provider = activeProvider()
        val (endpoint, bearer, label) = when {
            provider.kind == "deepseek" && provider.apiKey.isNotBlank() -> {
                val base = provider.endpointUrl
                    .trim()
                    .removeSuffix("/v1/tools/search")
                    .trimEnd('/')
                    .ifBlank { "https://api.deepseek.com" }
                Triple("$base/v1/tools/fetch", provider.apiKey, "DeepSeek Fetch")
            }
            isCloudSearchAvailable() -> {
                val base = cloudBaseUrlProvider().trim().trimEnd('/')
                Triple("$base/v1/tools/fetch", cloudSessionTokenProvider().trim(), "DeepSeek Fetch")
            }
            else -> {
                return@withContext FetchResponse(false, cleanUrl, error = "云端网页读取未启用")
            }
        }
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
                    ?.jsonPrimitive?.contentOrNull.orEmpty().trim()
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

    private suspend fun searchCloudOrBuiltIn(query: String, limit: Int): Pair<String, List<SearchHit>> {
        if (isCloudSearchAvailable()) {
            val base = cloudBaseUrlProvider().trim().trimEnd('/')
            val token = cloudSessionTokenProvider().trim()
            val cloudHits = try {
                searchDeepSeek(
                    query = query,
                    endpoint = "$base/v1/tools/search",
                    bearerToken = token,
                    limit = limit,
                    sourceLabel = "DeepSeek Search",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!cloudHits.isNullOrEmpty()) {
                return "DeepSeek Search" to cloudHits
            }
        }
        return "Sol Built-in" to searchBuiltIn(query, limit)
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
            put("count", limit.coerceIn(1, 10))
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
                val bestText = summary.ifBlank { snippet }.take(1_200)
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    SearchHit(t.ifBlank { u }, u, bestText, sourceLabel)
                } else null
            }.orEmpty()
        }
    }

    /** Zero-key built-in search: DuckDuckGo HTML + Wikipedia OpenSearch fallback. */
    private fun searchBuiltIn(query: String, limit: Int): List<SearchHit> {
        val hits = mutableListOf<SearchHit>()
        val encoded = URLEncoder.encode(query, "UTF-8")

        // 1. DuckDuckGo HTML lightweight endpoint (no API key, works globally)
        runCatching {
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val html = resp.body?.string().orEmpty()
                    val linkRe = Regex("""<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    val snipRe = Regex("""class="result__snippet"[^>]*>(.*?)</(?:a|div)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    val links = linkRe.findAll(html).toList()
                    val snips = snipRe.findAll(html).map { stripHtml(it.groupValues[1]) }.toList()
                    links.take(limit).forEachIndexed { idx, m ->
                        val rawHref = unescapeHtml(m.groupValues[1])
                        val cleanUrl = extractDdgRealUrl(rawHref)
                        val title = stripHtml(m.groupValues[2])
                        val snip = snips.getOrElse(idx) { "" }
                        if (title.isNotBlank() && cleanUrl.startsWith("http")) {
                            hits += SearchHit(title = title, url = cleanUrl, snippet = snip, source = "内置搜索")
                        }
                    }
                }
            }
        }

        // 2. Bing RSS / Web fallback if DDG is blocked on local network
        if (hits.isEmpty()) {
            runCatching {
                val req = Request.Builder()
                    .url("https://cn.bing.com/search?q=$encoded&format=rss")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val xml = resp.body?.string().orEmpty()
                        val itemRe = Regex("""<item>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
                        val tRe = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
                        val lRe = Regex("""<link>(.*?)</link>""", RegexOption.DOT_MATCHES_ALL)
                        val dRe = Regex("""<description>(.*?)</description>""", RegexOption.DOT_MATCHES_ALL)
                        itemRe.findAll(xml).take(limit).forEach { m ->
                            val block = m.groupValues[1]
                            val title = stripHtml(tRe.find(block)?.groupValues?.get(1).orEmpty())
                            val url = unescapeHtml(lRe.find(block)?.groupValues?.get(1).orEmpty()).trim()
                            val snip = stripHtml(dRe.find(block)?.groupValues?.get(1).orEmpty())
                            if (title.isNotBlank() && url.startsWith("http")) {
                                hits += SearchHit(title = title, url = url, snippet = snip, source = "内置搜索")
                            }
                        }
                    }
                }
            }
        }

        // 3. Wikipedia API fallback for factual queries
        if (hits.size < 2) {
            val lang = if (query.any { it.code > 0x2E80 }) "zh" else "en"
            runCatching {
                val req = Request.Builder()
                    .url("https://$lang.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=4&format=json")
                    .header("User-Agent", "SolNext/0.3")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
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
                                hits += SearchHit(title = t, url = u, snippet = d, source = "Wikipedia")
                            }
                        }
                    }
                }
            }
        }
        return hits.distinctBy { it.url }.take(limit)
    }

    private fun searchTavily(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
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
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Tavily HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, c.take(260), "Tavily") else null
            }.orEmpty()
        }
    }

    private fun searchSerper(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("q", query)
            put("num", limit)
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://google.serper.dev/search" })
            .header("X-API-KEY", cfg.apiKey)
            .post(body.toRequestBody(jsonMedia))
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Serper HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["organic"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["link"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val s = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, s.take(260), "Serper") else null
            }.orEmpty()
        }
    }

    private fun searchBrave(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val base = cfg.endpointUrl.ifBlank { "https://api.search.brave.com/res/v1/web/search" }
        val req = Request.Builder()
            .url("$base?q=$enc&count=$limit")
            .header("X-Subscription-Token", cfg.apiKey)
            .header("Accept", "application/json")
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Brave HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["web"]?.jsonObject?.get("results")?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val d = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, stripHtml(d).take(260), "Brave") else null
            }.orEmpty()
        }
    }

    private fun searchBocha(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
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
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Bocha HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val arr = obj["data"]?.jsonObject?.get("webPages")?.jsonObject?.get("value")?.jsonArray ?: return@use emptyList()
            arr.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val s = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, s.take(260), "博查") else null
            }
        }
    }

    private fun searchExa(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("numResults", limit)
        }.toString()
        val req = Request.Builder()
            .url(cfg.endpointUrl.ifBlank { "https://api.exa.ai/search" })
            .header("x-api-key", cfg.apiKey)
            .post(body.toRequestBody(jsonMedia))
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Exa HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val s = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, s.take(260), "Exa") else null
            }.orEmpty()
        }
    }

    private fun searchSearxng(query: String, cfg: SearchProviderConfig, limit: Int): List<SearchHit> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val base = cfg.endpointUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/search?q=$enc&format=json")
            .apply { if (cfg.apiKey.isNotBlank()) header("Authorization", "Bearer ${cfg.apiKey}") }
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("SearXNG HTTP ${resp.code}")
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["results"]?.jsonArray?.take(limit)?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val t = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (u.isNotBlank()) SearchHit(t.ifBlank { u }, u, c.take(260), "SearXNG") else null
            }.orEmpty()
        }
    }

    private fun extractDdgRealUrl(href: String): String {
        val uddg = Regex("""[?&]uddg=([^&]+)""").find(href)?.groupValues?.get(1)
        if (!uddg.isNullOrBlank()) {
            return runCatching { java.net.URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(href)
        }
        return if (href.startsWith("//")) "https:$href" else href
    }

    private fun stripHtml(s: String): String =
        unescapeHtml(s.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")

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
