// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolSearchEngineBudgetTest {
    @get:Rule val temp = TemporaryFolder()

    private fun response(chain: Interceptor.Chain): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("no local fixture hits".toResponseBody("text/plain; charset=utf-8".toMediaType()))
            .build()

    @Test
    fun builtInSearchStartsThreeEnginesConcurrentlyWithLocalResponses() = runBlocking {
        val allEntered = CountDownLatch(3)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val peakActive = AtomicInteger()
        val hosts = Collections.synchronizedSet(mutableSetOf<String>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            hosts += chain.request().url.host
            val current = active.incrementAndGet()
            peakActive.updateAndGet { previous -> maxOf(previous, current) }
            allEntered.countDown()
            try {
                check(release.await(3, TimeUnit.SECONDS)) { "local response gate was not released" }
            } finally {
                active.decrementAndGet()
            }
            response(chain)
        }.build()
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "parallel.enc"),
            httpClient = client,
        )
        val search = async { engine.search("hotel") }

        try {
            val allStarted = withContext(Dispatchers.IO) { allEntered.await(2, TimeUnit.SECONDS) }
            assertTrue("all three built-in providers should be in flight together", allStarted)
            assertEquals(setOf("html.duckduckgo.com", "cn.bing.com", "www.bing.com"), hosts.toSet())
            assertEquals(3, peakActive.get())
            release.countDown()
            val result = withTimeout(5_000L) { search.await() }
            assertFalse(result.ok)
        } finally {
            release.countDown()
            search.cancelAndJoin()
        }
    }

    @Test
    fun livePriceSearchReportsItsEightSecondBuiltInTimeoutAndCancelsLocalCalls() = runBlocking {
        val allEntered = CountDownLatch(3)
        val release = CountDownLatch(1)
        val calls = Collections.synchronizedList(mutableListOf<Call>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.call()
            allEntered.countDown()
            release.await(20, TimeUnit.SECONDS)
            response(chain)
        }.build()
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "timeout.enc"),
            httpClient = client,
        )
        val search = async { engine.search("hotel") }

        try {
            val allStarted = withContext(Dispatchers.IO) { allEntered.await(2, TimeUnit.SECONDS) }
            assertTrue("local engine calls should start before the batch deadline", allStarted)
            val result = withTimeout(9_500L) { search.await() }
            assertFalse(result.ok)
            assertTrue(
                "timeout should be identified in the search result: ${result.error}",
                result.error.contains("超过8秒响应预算"),
            )
            assertTrue("unfinished OkHttp calls should be cancelled at the batch deadline", calls.all { it.isCanceled() })
        } finally {
            release.countDown()
            search.cancelAndJoin()
        }
    }

    @Test
    fun livePriceSearchCombinesIndependentConfiguredSourcesAndBuiltInSearch() = runBlocking {
        MockWebServer().use { server ->
            val requestedPaths = Collections.synchronizedList(mutableListOf<String>())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requestedPaths += path.substringBefore('?')
                    return when {
                        path.startsWith("/tavily") -> MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"results":[{"title":"重庆佳宇英皇酒店 OTA Alpha","url":"https://alpha.example.test/hotel","content":"重庆佳宇英皇酒店 今晚 ¥420"}]}""")
                        path.startsWith("/serper") -> MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"organic":[{"title":"重庆佳宇英皇酒店 OTA Beta","link":"https://beta.example.test/hotel","snippet":"重庆佳宇英皇酒店 今晚 ¥455"}]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val base = server.url("").toString().trimEnd('/')
            val engine = SolSearchEngine.createForTest(
                storeFile = File(temp.root, "live-price.enc"),
                httpClient = OkHttpClient(),
                builtInSearchOverride = { _, _ ->
                    listOf(SolSearchEngine.SearchHit(
                        "重庆佳宇英皇酒店 OTA Gamma", "https://gamma.example.test/hotel", "重庆佳宇英皇酒店 今晚 ¥438", "Public Search",
                    ))
                },
            )
            engine.updateProvider("search_serper", "$base/serper", "serper-test-key", activate = false)
            engine.updateProvider("search_tavily", "$base/tavily", "tavily-test-key", activate = true)

            val result = withTimeout(5_000L) { engine.search("重庆佳宇英皇酒店 今晚房价") }

            assertTrue(result.ok)
            assertEquals("多来源并行检索", result.providerName)
            assertEquals(3, result.hits.size)
            assertTrue(result.hits.any { it.url.startsWith("https://alpha.example.test") })
            assertTrue(result.hits.any { it.url.startsWith("https://beta.example.test") })
            assertTrue(result.hits.any { it.url.startsWith("https://gamma.example.test") })
            assertEquals(setOf("/tavily", "/serper"), requestedPaths.toSet())
        }
    }

    @Test
    fun hotelLiveSearchAnnotatesEachPublicResultWithUnverifiedQuoteClues() = runBlocking {
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "hotel-evidence.enc"),
            builtInSearchOverride = { _, _ ->
                listOf(
                    SolSearchEngine.SearchHit(
                        "重庆佳宇英皇酒店",
                        "https://hotel.example.test/room",
                        "2026-12-26 入住 2026-12-27 离店 大床房 2人 ¥468/晚 含早餐",
                        "Public Search",
                    ),
                )
            },
        )

        val result = withTimeout(5_000L) { engine.search("重庆佳宇英皇酒店 房价") }

        assertTrue(result.ok)
        val evidence = result.hits.single().hotelEvidence
        assertTrue(evidence != null)
        assertTrue(evidence!!.prices.contains("¥468"))
        assertTrue(evidence.dates.contains("2026-12-26"))
        assertTrue(evidence.dates.contains("2026-12-27"))
    }

    @Test
    fun hotelSearchFiltersGenericCityPagesBeforeApplyingTheVisibleResultLimit() = runBlocking {
        val query = "北京王府井附近酒店 2026-12-28 入住 2026-12-29 退房 2位 1间 房价"
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "hotel-relevance.enc"),
            builtInSearchOverride = { receivedQuery, limit ->
                if (receivedQuery != query) {
                    assertTrue("expanded query retains location", receivedQuery.startsWith("北京王府井 "))
                }
                assertTrue("hotel search fetches extra candidates before filtering", limit > 8)
                listOf(
                    SolSearchEngine.SearchHit("北京市_百度百科", "https://baike.baidu.com/item/beijing", "北京市概况"),
                    SolSearchEngine.SearchHit("Beijing government portal", "https://www.beijing.gov.cn/", "北京政务信息"),
                    SolSearchEngine.SearchHit("北京市地图", "https://map.example.test/beijing", "北京地图"),
                    SolSearchEngine.SearchHit("北京旅游资讯", "https://news.example.test/beijing", "北京市旅游信息"),
                    SolSearchEngine.SearchHit("北京景点介绍", "https://visit.example.test/beijing", "北京旅行攻略"),
                    SolSearchEngine.SearchHit("北京交通", "https://transport.example.test/beijing", "北京交通路线"),
                    SolSearchEngine.SearchHit("北京天气", "https://weather.example.test/beijing", "北京天气"),
                    SolSearchEngine.SearchHit("北京市服务", "https://services.example.test/beijing", "北京服务入口"),
                    SolSearchEngine.SearchHit(
                        "北京王府井精选酒店",
                        "https://hotel.example.test/wangfujing",
                        "王府井附近客房 ¥580/晚，公开摘要价格需再次核对",
                        "Public Search",
                    ),
                )
            },
        )
        val result = withTimeout(5_000L) { engine.search(query) }
        assertTrue(result.ok)
        assertEquals(1, result.hits.size)
        assertEquals("北京王府井精选酒店", result.hits.single().title)
        assertTrue(result.hits.single().hotelEvidence?.hasPrice == true)
    }

    @Test
    fun hotelLiveSearchExpandsTheQueryWhenExactConversationalSearchReturnsNothing() = runBlocking {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "hotel-expanded-query.enc"),
            builtInSearchOverride = { query, _ ->
                queries += query
                if ("携程" in query && "房型" in query) {
                    listOf(SolSearchEngine.SearchHit(
                        "重庆佳宇英皇酒店",
                        "https://hotel.example.test/expanded-room",
                        "公开页面列出房型，需在预订页确认日期价格",
                        "Public Search",
                    ))
                } else {
                    emptyList()
                }
            },
        )

        val result = withTimeout(5_000L) { engine.search("重庆佳宇英皇酒店 今晚房价") }

        assertTrue(result.ok)
        assertEquals(2, queries.size)
        assertTrue(queries.first().contains("重庆佳宇英皇酒店 今晚房价"))
        assertTrue(queries.last().contains("携程"))
        assertTrue(queries.last().contains("房型"))
        assertEquals("重庆佳宇英皇酒店", result.hits.single().hotelEvidence?.hotelName)
    }

    @Test
    fun blockedEngineDoesNotPreventAnotherEngineFindingThePropertyOnExpansion() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            requests += url.host
            val body = when {
                url.host == "m.baidu.com" -> "<title>人机验证</title>"
                url.host == "html.duckduckgo.com" && "房型" in url.queryParameter("q").orEmpty() ->
                    """<a class="result__a" href="https://example.test/rooms">北京王府井酒店</a>
                       <a class="result__snippet">每晚 ¥580 起，含早餐</a>"""
                else -> "<html>无结果</html>"
            }
            response(chain).newBuilder().body(body.toResponseBody()).build()
        }.build()
        val engine = SolSearchEngine.createForTest(File(temp.root, "partial.enc"), httpClient = client)
        val res = engine.search("北京王府井酒店 2026-12-28 入住 2位成人 1间")
        assertTrue(res.error, res.ok)
        assertEquals(1, requests.count { it == "m.baidu.com" })
        assertEquals(2, requests.count { it == "html.duckduckgo.com" })
        assertTrue(res.warnings.any { "Baidu" in it })
        assertTrue(res.warnings.any { "起价" in it })
        assertEquals(listOf("¥580"), res.hits.single().hotelEvidence!!.startingPrices)
    }

    @Test
    fun lateEngineSurvivesFullBingCandidateListEvenWithOneVisibleSlot() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when {
                url.queryParameter("format") == "rss" -> (1..36).joinToString("") {
                    "<item><title>北京市百科 $it</title><link>https://example.test/city/$it</link></item>"
                }
                url.host == "html.duckduckgo.com" -> {
                    assertTrue(url.queryParameter("q").orEmpty().startsWith("北京王府井 酒店"))
                    """<a class="result__a" href="https://example.test/hotel">北京王府井希尔顿酒店</a>"""
                }
                else -> ""
            }
            response(chain).newBuilder().body(body.toResponseBody()).build()
        }.build()
        val engine = SolSearchEngine.createForTest(File(temp.root, "late.enc"), httpClient = client)
        val res = engine.search("北京王府井附近酒店 2026-12-28 入住 2位成人 1间", 1)
        assertEquals("北京王府井希尔顿酒店", res.hits.single().title)
    }

    @Test
    fun voiceDeadlineReturnsGoodResultsWhenOtherSourcesStall() = runBlocking {
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.host != "html.duckduckgo.com") release.await(4, TimeUnit.SECONDS)
            val body = """<a class="result__a" href="https://example.test/hotel">上海外滩酒店</a>"""
            response(chain).newBuilder().body(body.toResponseBody()).build()
        }.build()
        val engine = SolSearchEngine.createForTest(File(temp.root, "slow.enc"), httpClient = client)
        try {
            val res = withTimeout(2_000L) { engine.search("上海酒店", 3, liveBudgetMs = 750L) }
            assertTrue(res.error, res.ok)
            assertEquals("上海外滩酒店", res.hits.single().title)
            assertTrue(res.warnings.any { "超时" in it })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun blockedPublicSearchSourcesAreNotRetriedWithExpandedHotelKeywords() = runBlocking {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .body("captcha".toResponseBody("text/html; charset=utf-8".toMediaType()))
                .build()
        }.build()
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "hotel-blocked-source.enc"),
            httpClient = client,
        )

        val result = withTimeout(5_000L) { engine.search("上海酒店 2026-12-30 房价") }

        assertFalse(result.ok)
        assertEquals("a refused search endpoint is not queried again", 5, requests.get())
        assertFalse(engine.search("上海外滩酒店 房价").ok)
        assertEquals("a changed query must not retry refused endpoints during cooldown", 5, requests.get())
        assertTrue("unexpected blocked-search message: ${result.error}", result.error.contains("已停止重试该来源"))
    }

    @Test
    fun livePriceResultsAreInterleavedAcrossIndependentSourcesBeforeLimit() = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    val results = (1..8).joinToString(",") { index ->
                        when {
                            path.startsWith("/tavily") -> """{"title":"重庆酒店 Tavily $index","url":"https://tavily-$index.example.test/r","content":"重庆酒店 ¥$index"}"""
                            path.startsWith("/serper") -> """{"title":"重庆酒店 Serper $index","link":"https://serper-$index.example.test/r","snippet":"重庆酒店 ¥$index"}"""
                            else -> ""
                        }
                    }
                    return when {
                        path.startsWith("/tavily") -> MockResponse().setBody("""{"results":[$results]}""")
                        path.startsWith("/serper") -> MockResponse().setBody("""{"organic":[$results]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val base = server.url("").toString().trimEnd('/')
            val engine = SolSearchEngine.createForTest(
                storeFile = File(temp.root, "interleaved-price.enc"),
                builtInSearchOverride = { _, _ ->
                    (1..8).map { index ->
                        SolSearchEngine.SearchHit("重庆酒店 Public $index", "https://public-$index.example.test/r", "重庆酒店 ¥$index", "Public Search")
                    }
                },
            )
            engine.updateProvider("search_serper", "$base/serper", "serper-test-key", activate = false)
            engine.updateProvider("search_tavily", "$base/tavily", "tavily-test-key", activate = true)

            val result = withTimeout(5_000L) { engine.search("重庆酒店房价 多来源") }

            assertTrue(result.ok)
            assertEquals(8, result.hits.size)
            assertTrue(result.hits.any { it.source == "Tavily" })
            assertTrue(result.hits.any { it.source == "Serper" })
            assertTrue(result.hits.any { it.source == "Public Search" })
        }
    }

    @Test
    fun missingPriceTriggersOneTargetedSearchAndKeepsTheBetterSnippet() = runBlocking {
        val queries = mutableListOf<String>()
        val engine = SolSearchEngine.createForTest(
            File(temp.root, "missing-price.enc"),
            builtInSearchOverride = { query, _ ->
                queries += query
                if ("每晚" in query) listOf(
                    SolSearchEngine.SearchHit("重庆佳宇英皇酒店", "https://a.example.test/p", "房型 每晚 ¥399 起"),
                ) else listOf("a", "b", "c").map {
                    SolSearchEngine.SearchHit("重庆佳宇英皇酒店", "https://$it.example.test/p", "酒店设施和旅行资讯".repeat(10))
                }
            },
        )
        val result = engine.search("重庆佳宇英皇酒店 今晚房价")
        assertEquals(2, queries.size)
        assertTrue(queries.last().contains("重庆佳宇英皇"))
        assertTrue(queries.last().contains("每晚"))
        assertEquals(3, result.hits.size)
        assertEquals(listOf("¥399"), result.hits.first().hotelEvidence!!.startingPrices)
    }

    @Test
    fun networkFailureIsNotReportedAsNoHotelsFound() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { throw java.net.UnknownHostException() }.build()
        val engine = SolSearchEngine.createForTest(File(temp.root, "unavailable.enc"), httpClient = client)
        val res = engine.search("重庆佳宇英皇酒店")
        assertFalse(res.ok)
        assertTrue(res.error, "网络" in res.error)
        assertTrue(res.warnings.any { "DuckDuckGo" in it })
    }

    @Test
    fun callerCancellationPropagatesThroughBuiltInSearchOverride() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val engine = SolSearchEngine.createForTest(
            storeFile = File(temp.root, "cancel.enc"),
            builtInSearchOverride = { _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            },
        )
        val search = async { engine.search("hotel") }

        withTimeout(2_000L) { entered.await() }
        search.cancelAndJoin()

        assertTrue(search.isCancelled)
    }
}
