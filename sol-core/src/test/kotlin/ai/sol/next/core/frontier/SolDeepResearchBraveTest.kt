package ai.sol.next.core.frontier

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolDeepResearchBraveTest {
    @Test
    fun quickSearchContextKeepsProviderAndHotelQuoteProvenance() {
        val evidence = ai.sol.next.core.travel.HotelQuoteEvidence.extract(
            "2026-12-26 2026-12-27 大床房 2人 ¥468/晚",
            source = "Bing",
            hotelName = "重庆佳宇英皇酒店",
        )
        val context = SolDeepResearchEngine.formatQuickSearchContext(
            listOf(
                SolDeepResearchEngine.WebSource(
                    index = 1,
                    title = "重庆佳宇英皇酒店",
                    url = "https://hotel.example.test/rooms",
                    snippet = "Room rates vary by date.",
                    source = "Bing",
                    providerName = "Sol Built-in",
                    hotelEvidence = evidence,
                ),
            ),
        )

        assertTrue(context.contains("搜索来源：Bing"))
        assertTrue(context.contains("检索渠道：Sol Built-in"))
        assertTrue(context.contains("公开报价线索（尚未验证可订）"))
        assertTrue(context.contains("2026-12-26"))
        assertTrue(context.contains("观察时间"))
    }


    @Test
    fun parsesBraveSearchJsonAndSendsSubscriptionTokenHeader() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "web": {
                        "results": [
                          {
                            "title": "Sol Next Official Release",
                            "url": "https://github.com/chongyangzhang92-hub/Sol-Next",
                            "description": "Android <b>AI Agent</b> with built-in realtime voice."
                          },
                          {
                            "title": "Brave Search API Docs",
                            "url": "https://brave.com/search/api/",
                            "description": "Fast independent web search index."
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )
        server.start()
        try {
            val engine = SolDeepResearchEngine(
                mesh = SolMeshClient(routerBaseUrl = "", deepseekApiKey = ""),
                braveApiKeyProvider = { "BSA_TEST_TOKEN_911" },
                braveEndpointOverride = server.url("/res/v1/web/search?q={query}&count={count}").toString(),
            )
            val hits = engine.quickWebSearch("Sol Next latest", maxResults = 5)
            assertEquals(2, hits.size)
            assertEquals("Sol Next Official Release", hits[0].title)
            assertEquals("Android AI Agent with built-in realtime voice.", hits[0].snippet)
            val req = server.takeRequest()
            assertEquals("BSA_TEST_TOKEN_911", req.getHeader("X-Subscription-Token"))
            assertEquals("application/json", req.getHeader("Accept"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun shouldAutoWebSearchDetectsRealtimeQueriesAccurately() {
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("查一下今天上海天气"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("佳宇英皇酒店哪个软件便宜"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("重庆住宿房价"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("搜索 2026 最新 AI 手机发布"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("latest DeepSeek release news"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("東京のホテル料金を調べて"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("서울 호텔 요금 비교"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("tarif hôtel Paris"))
        assertFalse(SolDeepResearchEngine.shouldAutoWebSearch("你好"))
        assertFalse(SolDeepResearchEngine.shouldAutoWebSearch("帮我写一段 Kotlin 排序函数"))
    }

    @Test
    fun primaryCloudSearchAndFetchRespectSsrfGuard() = runBlocking {
        var fetchCalls = 0
        val engine = SolDeepResearchEngine(
            mesh = SolMeshClient(routerBaseUrl = "", deepseekApiKey = ""),
            primarySearchProvider = { query, maxResults ->
                listOf(
                    SolDeepResearchEngine.WebSource(
                        index = 1,
                        title = "DeepSeek Cloud Result ($maxResults)",
                        url = "https://example.com/q",
                        snippet = "Structured markdown for $query",
                    ),
                )
            },
            primaryFetchProvider = { targetUrl ->
                fetchCalls++
                "# Fetched $targetUrl"
            },
        )
        val hits = engine.quickWebSearch("global test", maxResults = 4)
        assertEquals(1, hits.size)
        assertEquals("DeepSeek Cloud Result (4)", hits[0].title)

        // Private / loopback / metadata targets MUST be blocked BEFORE invoking primaryFetchProvider
        assertEquals("", engine.fetchPageExcerpt("http://127.0.0.1:8080/secret"))
        assertEquals("", engine.fetchPageExcerpt("http://169.254.169.254/latest/meta-data/"))
        assertEquals("", engine.fetchPageExcerpt("http://user:pass@example.com/private"))
        assertEquals(0, fetchCalls)

        // Valid public URL delegates cleanly to primaryFetchProvider
        val md = engine.fetchPageExcerpt("https://example.com/docs")
        assertEquals("# Fetched https://example.com/docs", md)
        assertEquals(1, fetchCalls)
    }

    @Test
    fun primaryFetchProviderRespectsCoroutineCancellationPromptly() = runBlocking {
        val engine = SolDeepResearchEngine(
            mesh = SolMeshClient(routerBaseUrl = "", deepseekApiKey = ""),
            primaryFetchProvider = { _ ->
                kotlinx.coroutines.delay(30_000L)
                "# Too Late"
            },
        )
        val t0 = System.nanoTime()
        val result = kotlinx.coroutines.withTimeoutOrNull(250L) {
            engine.fetchPageExcerpt("https://example.com/slow")
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(null, result)
        assertTrue("Cancellation should return promptly, took ${elapsedMs}ms", elapsedMs < 1_500L)
    }
}
