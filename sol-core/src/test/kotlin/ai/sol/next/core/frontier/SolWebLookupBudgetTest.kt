package ai.sol.next.core.frontier

import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import ai.sol.next.core.net.SolMeshClient
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class SolWebLookupBudgetTest {
    @Test
    fun priorAutomaticSearchLeavesOnlyTwoDistinctFollowUps() {
        val budget = SolWebLookupBudget(
            initialSearchAlreadyDone = true,
            initialSearchQuery = "Hotel Chongqing 2026-12-26",
        )

        assertEquals(SolWebLookupBudget.Claim.DUPLICATE, budget.claimSearch("hotel-chongqing 2026 12 26"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("佳宇英皇 OTA 报价"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("hotel official availability"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimSearch("携程 同程 实时房价"))
    }

    @Test
    fun failedInitialSearchStillConsumesOneSearchCall() {
        val budget = SolWebLookupBudget(initialSearchAlreadyDone = true)

        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("different OTA query"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("official hotel rates"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimSearch("third follow-up"))
    }

    @Test
    fun expiredTurnRejectsSearchAndFetchImmediately() {
        val budget = SolWebLookupBudget(maxDurationMs = 0L)

        assertEquals(SolWebLookupBudget.Claim.TIME_LIMIT_REACHED, budget.claimSearch("hotel rates"))
        assertEquals(SolWebLookupBudget.Claim.TIME_LIMIT_REACHED, budget.claimFetch("https://example.com/room"))
        assertEquals(0L, budget.remainingMillis())
    }

    @Test
    fun pageReadsAreDeduplicatedAndCapped() {
        val budget = SolWebLookupBudget(maxFetchCalls = 2)

        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimFetch("https://example.com/room?date=2026-12-26&utm_source=search"))
        assertEquals(SolWebLookupBudget.Claim.DUPLICATE, budget.claimFetch("http://www.EXAMPLE.com/room/?utm_campaign=travel&date=2026-12-26#details"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimFetch("https://example.com/terms"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimFetch("https://example.com/reviews"))
    }

    @Test
    fun productiveTaskCanContinuePastBothOldCapsButStillHasFiniteLimits() = runTest {
        val budget = SolWebLookupBudget.forTask(initialSearchAlreadyDone = true, initialSearchQuery = "first")
        assertFalse(budget.search("FIRST!") { error("automatic query replayed") }.first)
        repeat(11) { i -> assertTrue(budget.search("new $i") { true to "source $i" }.first) }
        val denied = budget.search("one more") { error("exceeded the search limit") }
        assertFalse(denied.first)
        assertTrue(denied.second.contains("继续其他"))
        repeat(16) { i -> assertTrue(budget.fetch("https://example.com/$i") { true to "page $i" }.first) }
        assertFalse(budget.fetch("https://example.com/extra") { error("exceeded the fetch limit") }.first)
    }

    @Test
    fun blankOrFailedResultsDoNotBuyMoreAttemptsAndDoNotDisableIndependentWork() = runTest {
        val budget = SolWebLookupBudget.forTask()
        assertTrue(budget.search("initial") { true to "result" }.first)
        repeat(3) { i -> budget.search("query $i") { if (i == 1) true to " " else false to "blocked" } }
        val denied = budget.search("different") { error("retried without progress") }
        assertFalse(denied.first)
        assertTrue(denied.second.contains("连续"))
        assertTrue(budget.fetch("https://example.com") { true to "body" }.first)
        assertFalse(budget.search("...") { error("empty query reached provider") }.first)
        assertFalse(budget.fetch("invalid") { error("invalid URL reached provider") }.first)
    }

    @Test
    fun idleTimeIsFreeAndOverlappingNetworkIntervalsAreCountedOnce() = runTest {
        var now = 0L
        val budget = SolWebLookupBudget(adaptive = true, nanoTime = { now * 1_000_000L })
        now = 700_000L
        val searchStarted = CompletableDeferred<Unit>()
        val endSearch = CompletableDeferred<Unit>()
        val search = async {
            budget.search("shared query") {
                searchStarted.complete(Unit)
                endSearch.await()
                true to "found"
            }
        }
        searchStarted.await()
        now += 8_000L
        assertFalse(budget.search("Shared-Query") { error("duplicate in flight") }.first)
        assertTrue(budget.fetch("https://example.com/other") {
            now += 3_000L
            endSearch.complete(Unit)
            assertTrue(search.await().first)
            now += 5_000L
            true to "body"
        }.first)
        now += 400_000L
        assertEquals(104_000L, budget.remainingMillis())
        assertTrue(budget.search("next") { now += 1_000L; true to "ok" }.first)
        assertEquals(103_000L, budget.remainingMillis())
    }

    @Test
    fun exceptionsAndCancellationStopTheClockWithoutReplayingTheRequest() = runTest {
        var now = 0L
        val budget = SolWebLookupBudget(adaptive = true, nanoTime = { now * 1_000_000L })
        val started = CompletableDeferred<Unit>()
        val job = async {
            budget.fetch("https://example.com/a") {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        now += 500L
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        now += 300_000L
        assertFalse(budget.fetch("https://example.com/a?utm_source=again") { error("cancelled request replayed") }.first)
        val failure = runCatching {
            budget.search("uncertain") { now += 300L; error("disconnected") }
        }.exceptionOrNull()
        assertEquals("disconnected", failure?.message)
        now += 300_000L
        assertFalse(budget.search("uncertain") { error("ambiguous request replayed") }.first)
        assertEquals(119_200L, budget.remainingMillis())
        assertTrue(budget.search("unrelated") { true to "ok" }.first)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun exhaustingActiveTimeStopsOnlyWebWork() = runTest {
        val budget = SolWebLookupBudget(
            maxDurationMs = 100L,
            adaptive = true,
            nanoTime = { testScheduler.currentTime * 1_000_000L },
        )
        delay(250)
        val result = budget.search("slow") {
            delay(200)
            error("request must time out")
        }
        assertFalse(result.first)
        assertTrue(result.second.contains("继续其他"))
        assertEquals(0L, budget.remainingMillis())
        assertFalse(budget.fetch("https://example.com") { error("started after timeout") }.first)
    }

    @Test
    fun workbenchRunsIndependentStepsAfterSearchFailuresAndCarriesReceiptsForward() = runBlocking {
        val workspace = Files.createTempDirectory("sol-lookup-workbench").toFile()
        val server = MockWebServer()
        var step = 0
        fun reply(delta: String) {
            val data = """data: {"choices":[{"delta":$delta}]}""" + "\n\ndata: [DONE]\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(data))
        }
        fun tool(name: String, args: String) {
            step++
            reply("""{"tool_calls":[{"index":0,"id":"w$step","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]}""")
        }
        repeat(8) { tool("workbench_web", """{"op":"search","query":"query $it"}""") }
        repeat(5) { tool("workbench_web", """{"op":"fetch","url":"https://example.com/$it"}""") }
        tool("workbench_plan", """{"steps":["review evidence"]}""")
        reply("""{"content":"Finished independent steps."}""")
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            var searches = 0
            var pages = 0
            val result = SolWorkbenchCliEngine(
                workspaceRoot = workspace,
                meshProvider = { mesh },
                webSearchResultPort = { query, _ ->
                    if (++searches <= 4) true to "found $query" else false to "blocked"
                },
                webFetchResultPort = { url -> pages++; true to "page $url" },
            ).runChatSession("查找多组资料，核实网页，再更新进度", "test", emptyList())
            assertEquals(7, searches)
            assertEquals(5, pages)
            assertEquals(listOf("review evidence"), result.planSteps)
            assertTrue(result.toolLogs.any { it.contains("继续其他") })
            assertEquals("Finished independent steps.", result.reply)
            assertEquals(step + 1, server.requestCount)
            val last = (0..step).map { server.takeRequest() }.last().body.readUtf8()
            assertTrue(last.contains("found query 3"))
            assertTrue(last.contains("page https://example.com/4"))
        } finally {
            server.shutdown()
            workspace.deleteRecursively()
        }
    }
}
