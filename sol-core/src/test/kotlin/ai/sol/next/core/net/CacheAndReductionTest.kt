package ai.sol.next.core.net

import ai.sol.next.core.net.SolMeshClient.ChatMessage
import ai.sol.next.core.net.SolMeshClient.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CacheAndReductionTest {
    private val book = UsageBook { 1_000_000_000L }
    private fun reported(input: Int, read: Int?, output: Int = 10) {
        val r = book.begin("turn")
        val cache = read?.let { ",\"prompt_cache_hit_tokens\":" + it }.orEmpty()
        r.observe(Json.parseToJsonElement("{\"prompt_tokens\":" + input +
            ",\"completion_tokens\":" + output + cache + "}").jsonObject)
        r.finish(true)
    }
    private fun stats() = book.flow.value.getValue("turn")

    @Test fun countsReusedRequestsAndActualTokenShareSeparately() {
        repeat(9) { reported(100, 10) }
        reported(100, 0)
        val s = stats()
        assertEquals(90.0, s.cacheRequestPercent!!, .0001)
        assertEquals(9.0, s.cachePercent!!, .0001)
        assertEquals(1100L, s.total)
        assertEquals(1010L, s.uncachedInputAndOutput)
        assertEquals(9, s.cacheHitRequests)
        assertEquals(10, s.cacheEligibleRequests)
    }

    @Test fun reportedSubsetSurvivesMissingReceiptWithoutManufacturingTotals() {
        reported(1000, 800)
        reported(60, null)
        book.begin("turn").finish(false)
        val s = stats()
        assertEquals(1080L, s.reportedTotal)
        assertEquals(2, s.totalSampleRequests)
        assertEquals(1, s.cacheSampleRequests)
        assertEquals(80.0, s.cacheSamplePercent!!, .00001)
        assertEquals(100.0, s.cacheRequestPercent!!, .00001)
        assertNull(s.uncachedInputAndOutput)
        assertNull(s.cachePercent)
        assertNull(s.total)
        assertTrue(s.incomplete)
    }

    @Test fun zeroCacheIsNotMissingAndInvalidReceiptsCannotInflateRates() {
        reported(100, 0)
        reported(25, 26)
        reported(0, 0, 0)
        val s = stats()
        assertEquals(2, s.cacheSampleRequests)
        assertEquals(1, s.cacheEligibleRequests)
        assertEquals(0.0, s.cacheRequestPercent!!, 0.0)
        assertEquals(0.0, s.cacheSamplePercent!!, 0.0)
        assertNull(s.cachePercent)
        assertNull(s.uncachedInputAndOutput)
    }

    @Test fun oneThousandInputWithEightHundredCachedIsTwoHundredAndTenFresh() {
        reported(1000,800)
        assertEquals(210L, stats().uncachedInputAndOutput)
        assertEquals(1010L, stats().total)
        assertNull(stats().savedTokens)
    }

    @Test fun replayAndLateAccountingDoNotCrossEditedReplies() {
        val old = book.begin("turn")
        book.reset("turn")
        reported(100,80)
        old.measured(1000,500)
        old.finish(true)
        assertEquals(1,stats().requests)
        assertNull(stats().savedTokens)
        assertEquals(110L,stats().total)
    }

    @Test fun sameStringsInNonMatchingCallsAreNeverCompacted() {
        val sample = " UI".repeat(650)
        fun step(id:String, name:String="os_read_screen", args:String="{}") = listOf(
            ChatMessage("assistant", toolCalls=listOf(ToolCall(id,name,args))),
            ChatMessage("tool",sample,toolCallId=id))
        val messages=step("a")+step("b")+step("c")
        val wire=TextEconomy.compactObservations(messages)
        assertEquals(messages.size,wire.size)
        assertSame(messages[1],wire[1])
        assertTrue(wire[3].content.length<60)
        assertEquals("b",wire[3].toolCallId)
        assertEquals("c",wire[5].toolCallId)
        assertEquals(sample,messages[3].content)
        assertEquals(sample,TextEconomy.compactObservations(messages.drop(2))[1].content)
        val reduction=TextEconomy.plan("openai/gpt-5.1",wire)!!.invoke()
        assertTrue(reduction.tokens!!.let { it.first-it.second>1000 })
        assertNull(reduction.reference)
        for (no in listOf(step("a")+step("b",args="{\"region\":1}"),step("a")+step("b","os_see_screen"),
            step("a")+ChatMessage("user",sample)+step("b"),step("a","os_click")+step("b","os_click"),
            step("a")+step("b").map { if(it.role=="tool")it.copy(imageBase64Png="img") else it })) {
            assertSame(no,TextEconomy.compactObservations(no))
        }
    }

    @Test fun unknownTokenizerOnlyContributesAReferenceAndCharacters() {
        val whole = " A".repeat(800)
        val sent = whole.take(600)
        val m = ChatMessage("assistant",sent,measuredSource=TextBaseline.of(whole,sent))
        val request=book.begin("turn")
        val ref=TextEconomy.plan("vendor-alias",listOf(m))!!.invoke()
        request.recordReduction(ref)
        request.finish(true)
        assertNull(stats().savedTokens)
        assertNull(stats().savedPercent)
        assertEquals(500L,stats().referenceSavedTokens)
        assertEquals(1000L,stats().savedCharacters)
    }

    @Test fun unchangedFragmentsBelongInTheDenominator() {
        for ((before,after) in listOf(800 to 300,1000 to 1000)) {
            val full=" A".repeat(before)
            val sent=" A".repeat(after)
            val m=ChatMessage("assistant",sent,measuredSource=TextBaseline.of(full,sent))
            val request=book.begin("turn")
            val reduction=TextEconomy.plan("gpt-5.1",listOf(m))!!.invoke()
            request.finish(true)
            request.recordReduction(reduction)
            request.recordReduction(reduction)
        }
        assertEquals(500L,stats().savedTokens)
        assertEquals(50000.0/1800.0,stats().savedPercent!!,.00001)
    }
}
