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
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("搜索 2026 最新 AI 手机发布"))
        assertTrue(SolDeepResearchEngine.shouldAutoWebSearch("latest DeepSeek release news"))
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
