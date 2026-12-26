// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolSearchEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun storeFile(name: String = "search_v1.enc"): File =
        File(temp.root, name)

    @Test
    fun livePriceFastPathRecognizesHotelPriceQueriesAcrossLanguages() {
        assertTrue(SolSearchEngine.isLivePriceQuery("東京のホテル料金"))
        assertTrue(SolSearchEngine.isLivePriceQuery("서울 호텔 요금"))
        assertTrue(SolSearchEngine.isLivePriceQuery("tarif hôtel Paris"))
        assertTrue(SolSearchEngine.isLivePriceQuery("precio del hotel"))
    }

    @Test fun normalizeUrlAndDeduplicateHitsCollapsesTrackingVariantsAndUpgradesShortSnippet() {
        val raw = listOf(
            SolSearchEngine.SearchHit(
                title = "北京到上海机票特价",
                url = "http://www.example.com/flights/bjs-sha/?utm_source=bing&date=2026-12-26#prices",
                snippet = "特价机票",
                source = "Bing",
            ),
            SolSearchEngine.SearchHit(
                title = "北京到上海机票特价（重复）",
                url = "https://example.com/flights/bjs-sha?date=2026-12-26&fbclid=abc123",
                snippet = "国航 CA1501 08:30 首都T3 -> 10:50 虹桥T2，经济舱含税低至 ¥680，多班次实时余票对比。",
                source = "搜狗",
            ),
            SolSearchEngine.SearchHit(
                title = "次日航班查询",
                url = "https://example.com/flights/bjs-sha?date=2026-12-27",
                snippet = "12月27日北京至上海航班最低 ¥720。",
                source = "Bing",
            ),
            SolSearchEngine.SearchHit(
                title = "无效协议应忽略",
                url = "javascript:void(0)",
                snippet = "ignored",
                source = "Bad",
            ),
        )
        val deduped = SolSearchEngine.deduplicateHits(raw)
        assertEquals(2, deduped.size)
        assertEquals("北京到上海机票特价", deduped[0].title)
        assertTrue(deduped[0].snippet.contains("¥680"))
        assertEquals("https://example.com/flights/bjs-sha?date=2026-12-27", deduped[1].url)
    }

    @Test fun searchCascadesAcrossFailingAndEmptyProvidersAndRespectsDepthUpToTwelve() = runBlocking {
        MockWebServer().use { server ->
            val paths = mutableListOf<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    paths += path
                    return when {
                        path.startsWith("/tavily") -> MockResponse().setResponseCode(429).setBody("""{"error":"rate limit"}""")
                        path.startsWith("/v1/tools/search") -> MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                        path.startsWith("/serper") -> {
                            val longSnippet = "北京南至上海虹桥 G1 次 07:00-11:28 二等座 ¥662 一等座 ¥1060 商务座 ¥2318；".repeat(10)
                            val items = (1..12).joinToString(",") { idx ->
                                """{"title":"班次 $idx","link":"https://tickets.example.test/train/$idx?utm_source=serper","snippet":"$longSnippet"}"""
                            }
                            // Append a duplicate of item 1 with different tracking query to verify dedup.
                            val dup = """,{"title":"重复班次","link":"http://www.tickets.example.test/train/1?fbclid=dup","snippet":"short"}"""
                            MockResponse().setResponseCode(200).setBody("""{"organic":[$items$dup]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()

            val base = server.url("").toString().trimEnd('/')
            val engine = SolSearchEngine.createForTest(
                storeFile = storeFile("cascade.enc"),
                cloudBaseUrlProvider = { base },
                cloudSessionTokenProvider = { "session-token" },
                httpClient = OkHttpClient(),
                builtInSearchOverride = { _, _ ->
                    listOf(SolSearchEngine.SearchHit("BuiltIn", "https://fallback.example.test", "should not reach"))
                },
            )
            // Configure Tavily (active, will 429) and Serper (backup BYOK, will succeed with 12 hits).
            engine.updateProvider("search_serper", "$base/serper", "serper-key", activate = false)
            engine.updateProvider("search_tavily", "$base/tavily", "tavily-key", activate = true)

            val resp = engine.search("北京到上海高铁票价", maxResults = 12)
            assertTrue(resp.ok)
            assertEquals(12, resp.hits.size)
            assertTrue(resp.providerName.contains("Serper"))
            assertTrue(resp.providerName.contains("fallback"))
            // Preserves fuller snippets (> 450 chars, bounded cleanly at MAX_SNIPPET_CHARS = 500).
            assertEquals(SolSearchEngine.MAX_SNIPPET_CHARS, resp.hits.first().snippet.length)
            assertEquals(listOf("/tavily", "/v1/tools/search", "/serper"), paths)
        }
    }

    @Test fun searchFallsBackToBuiltInWhenAllApiProvidersReturnZeroHits() = runBlocking {
        MockWebServer().use { server ->
            val builtInQueries = mutableListOf<String>()
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))
            server.start()
            val base = server.url("").toString().trimEnd('/')
            val engine = SolSearchEngine.createForTest(
                storeFile = storeFile("builtin_fallback.enc"),
                cloudBaseUrlProvider = { base },
                cloudSessionTokenProvider = { "tok" },
                httpClient = OkHttpClient(),
                builtInSearchOverride = { q, limit ->
                    builtInQueries += q
                    assertTrue(q == "上海酒店今日价格" || q == "上海 酒店预订 房型 携程")
                    assertTrue(limit > SolSearchEngine.DEFAULT_SEARCH_RESULTS)
                    listOf(
                        SolSearchEngine.SearchHit("外滩酒店实时报价", "https://hotel.example.test/1", "上海外滩 大床房 ¥498/晚 含双早", "Bing"),
                        SolSearchEngine.SearchHit("外滩酒店实时报价(重复)", "http://www.hotel.example.test/1?utm_medium=cpc", "短", "搜狗"),
                    )
                },
            )
            val resp = engine.search("上海酒店今日价格")
            assertTrue(resp.ok)
            assertEquals(2, builtInQueries.size)
            assertTrue(builtInQueries.last().contains("预订"))
            assertEquals(1, resp.hits.size)
            assertEquals("外滩酒店实时报价", resp.hits.single().title)
            assertTrue(resp.providerName.contains("Sol Built-in") || resp.providerName.contains("多来源"))
        }
    }

    @Test fun structuredPriceTableExtractionPreservesNumbersAndRowAlignment() {
        val html = """
            <html>
              <head>
                <title>北京到上海高铁时刻与票价</title>
                <style>table { width: 100%; }</style>
              </head>
              <body>
                <script>window.__BOOT__ = { secret: 1 };</script>
                <h1>北京南 -> 上海虹桥 实时票价</h1>
                <table>
                  <thead>
                    <tr><th>车次</th><th>出发</th><th>到达</th><th>二等座</th><th>一等座</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>G1</td><td>07:00</td><td>11:28</td><td>&yen;662.00</td><td>&yen;1,060.00</td></tr>
                    <tr><td>G11</td><td>08:00</td><td>12:28</td><td>&#165;553.50</td><td>&#xA5;933.00</td></tr>
                  </tbody>
                </table>
              </body>
            </html>
        """.trimIndent()
        val text = SolSearchEngine.extractStructuredReadableText(html)
        assertEquals("北京到上海高铁时刻与票价", SolSearchEngine.extractHtmlTitle(html))
        assertFalse(text.contains("__BOOT__"))
        assertFalse(text.contains("width: 100%"))
        assertTrue(text.contains("车次 | 出发 | 到达 | 二等座 | 一等座"))
        assertTrue(text.contains("G1 | 07:00 | 11:28 | ¥662.00 | ¥1,060.00"))
        assertTrue(text.contains("G11 | 08:00 | 12:28 | ¥553.50 | ¥933.00"))
    }

    @Test fun jsShellDetectionFlagsEmptyClientShellsAndAllowsRichContent() {
        val nextJsShell = """
            <html><body>
              <div id="__next">Loading...</div>
              <script id="__NEXT_DATA__" type="application/json">{"props":{}}</script>
              <noscript>Please enable JavaScript to view prices.</noscript>
            </body></html>
        """.trimIndent()
        val shellText = SolSearchEngine.extractStructuredReadableText(nextJsShell)
        assertTrue(SolSearchEngine.isLikelyJsShell(nextJsShell, shellText))

        val captchaPage = """
            <html><body><script src="/challenge.js"></script><p>Security verification captcha required.</p></body></html>
        """.trimIndent()
        assertTrue(SolSearchEngine.isLikelyJsShell(captchaPage, SolSearchEngine.extractStructuredReadableText(captchaPage)))

        val richPage = "<html><body><script>analytics();</script><p>" + "航班 CA1501 北京首都至上海虹桥 08:30-10:50 经济舱 ¥680 含税。".repeat(12) + "</p></body></html>"
        assertFalse(SolSearchEngine.isLikelyJsShell(richPage, SolSearchEngine.extractStructuredReadableText(richPage)))
    }

    @Test fun missingSearchSnippetDoesNotStealTheNextPropertyPrice() {
        val hits = SolSearchEngine.parseDuckDuckGoHtml("""
            <a class="result__a" href="https://first.example.test/">上海一号酒店</a>
            <a class="result__a" href="https://second.example.test/">上海二号酒店</a>
            <a class="result__snippet">每晚 ¥420</a>
        """.trimIndent(), limit = 2)
        assertEquals("", hits.first().snippet)
        assertEquals("每晚 ¥420", hits.last().snippet)
    }

    @Test fun shortStaticHotelQuoteIsValidReadableContent() {
        val quotePage = """
            <html><body><h1>重庆佳宇英皇酒店</h1>
            <p>2026-12-26 入住，2026-12-27 离店，标准大床房 ¥468/晚，含早餐，不可取消。</p>
            </body></html>
        """.trimIndent()
        val text = SolSearchEngine.extractStructuredReadableText(quotePage)
        assertFalse(text.contains("JavaScript", ignoreCase = true))
        assertTrue(text.contains("¥468/晚"))
        assertFalse(SolSearchEngine.isLikelyJsShell(quotePage, text))
    }

    @Test fun fetchPreservesDirectPriceTablesAndStopsOnAccessBlocksButFallsBackForPlainJsShell() = runBlocking {
        MockWebServer().use { server ->
            val requestedPaths = mutableListOf<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requestedPaths += path
                    return when (path) {
                        "/prices" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/html; charset=utf-8")
                            .setBody(
                                """
                                <html><head><title>航班报价表</title></head><body>
                                  <table>
                                    <tr><th>航班</th><th>起飞</th><th>价格</th></tr>
                                    <tr><td>CA1501</td><td>08:30</td><td>&yen;680</td></tr>
                                    <tr><td>MU5102</td><td>09:00</td><td>&yen;710</td></tr>
                                  </table>
                                </body></html>
                                """.trimIndent(),
                            )
                        "/blocked" -> MockResponse().setResponseCode(403).setBody("Forbidden")
                        "/rate-limited" -> MockResponse().setResponseCode(429).setBody("Too many requests")
                        "/challenge" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/html; charset=utf-8")
                            .setBody("<html><body>Checking your browser<script>challenge</script></body></html>")
                        "/spa" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/html; charset=utf-8")
                            .setBody("""<html><body><div id="__next"></div><script id="__NEXT_DATA__">{}</script></body></html>""")
                        "/v1/tools/fetch" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"title":"云端渲染价格","content":"| 航班 | 价格 |\n| --- | --- |\n| CA1501 | ¥680 |"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()

            val base = server.url("").toString().trimEnd('/')
            val engine = SolSearchEngine.createForTest(
                storeFile = storeFile("fetch.enc"),
                cloudBaseUrlProvider = { base },
                cloudSessionTokenProvider = { "cloud-token" },
                fetchHttpClient = OkHttpClient(),
                allowLoopbackForTests = true,
            )

            // 1. Direct static HTML succeeds without hitting cloud /v1/tools/fetch.
            val direct = engine.fetch("$base/prices")
            assertTrue(direct.ok)
            assertEquals("Direct HTTP", direct.providerName)
            assertEquals("航班报价表", direct.title)
            assertTrue(direct.content.contains("CA1501 | 08:30 | ¥680"))
            assertTrue(direct.content.contains("MU5102 | 09:00 | ¥710"))
            assertEquals(listOf("/prices"), requestedPaths)

            // 2. HTTP access blocks stop immediately and never re-fetch the same URL through cloud.
            val from403 = engine.fetch("$base/blocked")
            assertFalse(from403.ok)
            assertTrue(from403.error.contains("403"))
            assertEquals(listOf("/prices", "/blocked"), requestedPaths)

            val from429 = engine.fetch("$base/rate-limited")
            assertFalse(from429.ok)
            assertTrue(from429.error.contains("429"))
            assertEquals(listOf("/prices", "/blocked", "/rate-limited"), requestedPaths)

            // A human-verification page also stops without a cloud re-fetch.
            val fromChallenge = engine.fetch("$base/challenge")
            assertFalse(fromChallenge.ok)
            assertEquals(listOf("/prices", "/blocked", "/rate-limited", "/challenge"), requestedPaths)

            // 3. Empty JS shell (< 250 readable chars + __NEXT_DATA__) automatically falls back to cloud /v1/tools/fetch.
            val fromSpa = engine.fetch("$base/spa")
            assertTrue(fromSpa.ok)
            assertEquals("DeepSeek Fetch", fromSpa.providerName)
            assertEquals("云端渲染价格", fromSpa.title)
            assertTrue(fromSpa.content.contains("¥680"))
            assertEquals(1, requestedPaths.count { it == "/v1/tools/fetch" })
        }
    }

    @Test fun humanVerificationPageMarkersAreRecognizedCaseInsensitively() {
        assertTrue(SolSearchEngine.isHumanVerificationPage("<title>CAPTCHA</title>"))
        assertTrue(SolSearchEngine.isHumanVerificationPage("正在进行人机验证"))
        assertTrue(SolSearchEngine.isHumanVerificationPage("Access Denied"))
        assertFalse(SolSearchEngine.isHumanVerificationPage("<title>Hotel prices</title>"))
    }

    @Test fun builtInHtmlParsersExtractBingSogouBaiduAndDuckDuckGoResults() {
        val bingHtml = """
            <li class="b_algo"><h2><a href="https://flights.example.test/ca1501">CA1501 航班动态</a></h2>
            <div class="b_caption"><p>北京首都 08:30 起飞，上海虹桥 10:50 到达，准点率 94%。</p></div></li>
        """.trimIndent()
        val bingHits = SolSearchEngine.parseBingHtml(bingHtml, 6)
        assertEquals(1, bingHits.size)
        assertEquals("CA1501 航班动态", bingHits.single().title)
        assertTrue(bingHits.single().snippet.contains("08:30"))

        val baiduHtml = """
            <div class="c-result" data-log="{&quot;mu&quot;:&quot;https://train.example.test/g1&quot;}">
              <h3 class="c-title">G1次高铁时刻表与二等座票价</h3>
              <p>北京南站 07:00 发车，11:28 到达上海虹桥，票价 ¥662。</p>
            </div>
        """.trimIndent()
        val baiduHits = SolSearchEngine.parseBaiduMobileHtml(baiduHtml, 6)
        assertEquals(1, baiduHits.size)
        assertEquals("https://train.example.test/g1", baiduHits.single().url)
        assertTrue(baiduHits.single().snippet.contains("¥662"))

        val sogouHtml = """
            <html><body>
            <div class="vrResult">
              <div><a class="resultLink" href="https://hotel.example.test/shanghai">上海外滩酒店比价</a></div>
              <p>今日含早特惠价 ¥498 起，支持免费取消。</p>
            </div>
            </body></html>
        """.trimIndent()
        val sogouHits = SolSearchEngine.parseSogouMobileHtml(sogouHtml, 6)
        assertEquals(1, sogouHits.size)
        assertEquals("https://hotel.example.test/shanghai", sogouHits.single().url)
        assertTrue(sogouHits.single().snippet.contains("¥498"))
    }

    @Test fun normalizeUrlForDedupPreservesSemanticQueryParamsAndStripsOnlyTrackingParams() {
        val bosToSea = "https://example.org/flights?from=BOS&to=SEA"
        val laxToSea = "https://example.org/flights?from=LAX&to=SEA"
        assertNotEquals(
            "Semantic query params from/to must remain distinct",
            SolSearchEngine.normalizeUrlForDedup(bosToSea),
            SolSearchEngine.normalizeUrlForDedup(laxToSea),
        )

        val raw = listOf(
            SolSearchEngine.SearchHit("BOS -> SEA", bosToSea, "Boston to Seattle flights", "Bing"),
            SolSearchEngine.SearchHit("LAX -> SEA", laxToSea, "Los Angeles to Seattle flights", "Bing"),
            SolSearchEngine.SearchHit(
                "BOS -> SEA (tracked dup)",
                "https://www.example.org/flights?to=SEA&from=BOS&utm_source=ads&fbclid=xyz&_ga=1.2.3&gclid=abc",
                "short",
                "Google",
            ),
            SolSearchEngine.SearchHit("GitHub main", "https://example.org/repo?ref=main", "main branch", "Bing"),
            SolSearchEngine.SearchHit("GitHub v2", "https://example.org/repo?ref=v2", "v2 branch", "Bing"),
            SolSearchEngine.SearchHit("Page 1", "https://example.org/list?page=1&source=official", "page 1", "Bing"),
            SolSearchEngine.SearchHit("Page 2", "https://example.org/list?page=2&source=mirror", "page 2", "Bing"),
        )
        val deduped = SolSearchEngine.deduplicateHits(raw)
        assertEquals(6, deduped.size)
        assertTrue(deduped.any { it.url == bosToSea })
        assertTrue(deduped.any { it.url == laxToSea })
        assertTrue(deduped.any { it.url.contains("ref=main") })
        assertTrue(deduped.any { it.url.contains("ref=v2") })
        assertTrue(deduped.any { it.url.contains("page=1&source=official") })
        assertTrue(deduped.any { it.url.contains("page=2&source=mirror") })
    }
}
