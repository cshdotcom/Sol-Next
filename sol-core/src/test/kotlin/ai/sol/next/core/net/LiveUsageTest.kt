package ai.sol.next.core.net

import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LiveUsageTest {
    private var nanos=0L
    private val book=UsageBook {nanos}
    private fun read(id:String="t")=book.flow.value.getValue(id)
    private fun LiveRequest.event(text:String)=observe(Json.parseToJsonElement(text).jsonObject)

    @Test fun overlappingRequestsUseUnionTimeAndWeightedRatio() {
        val a=book.begin("t")
        a.event("""{"usage":{"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":90}}}""")
        a.event("""{"usage":{"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":90}}}""")
        nanos=1_000_000_000
        val b=book.begin("t")
        b.event("""{"response":{"usage":{"input_tokens":900,"output_tokens":40,"input_tokens_details":{"cached_tokens":110}}}}""")
        nanos=2_000_000_000;a.finish(true)
        assertNull(read().tokensPerSecond)
        nanos=3_000_000_000;b.finish(true);b.finish(false)
        assertEquals(1060L,read().total)
        assertEquals(200L,read().cacheRead)
        assertEquals(20.0,read().cachePercent!!,0.000001)
        assertEquals(20.0,read().tokensPerSecond!!,0.000001)
        assertNull(read().savedTokens)
        assertFalse(read().incomplete)
    }

    @Test fun completedIdleGapDoesNotReduceRateOrReopenOldReceipts() {
        val a=book.begin("t")
        a.event("""{"usage":{"input_tokens":15,"cached_input_tokens":3,"output_tokens":10}}""")
        nanos=1_000_000_000L;a.finish(true)
        a.event("""{"usage":{"input_tokens":999999}}""")
        nanos=1_000_000_000_000L
        val b=book.begin("t")
        b.event("""{"usage":{"input_tokens":5,"cached_input_tokens":0,"output_tokens":20}}""")
        nanos+=1_000_000_000L;b.finish(true)
        assertEquals(50L,read().total);assertEquals(15.0,read().tokensPerSecond!!,1e-8)
    }
    @Test fun lateUsageAndBillingAreSeparateFromExactUtf8Bytes() {
        val a=book.begin("t")
        a.output("汉A🙂")
        nanos=500_000_000L;book.publish()
        assertEquals(8.0,read().bytesPerSecond!!,0.0)
        assertNull(read().output);assertNull(read().cacheRead)
        nanos=1_500_000_000L;book.publish()
        assertEquals(0.0,read().bytesPerSecond!!,0.0)
        a.event("""{"usage":{"prompt_tokens":20,"prompt_cache_hit_tokens":0,"completion_tokens":0}}""")
        a.finish(true)
        assertEquals(0L,read().cacheRead);assertEquals(0.0,read().cachePercent!!,0.0)
        assertEquals(0L,read().output);assertEquals(20L,read().total)
    }
    @Test fun anthropicCacheReadWriteAndCumulativeUpdates() {
        val a=book.begin("t")
        a.event("""{"type":"message_start","message":{"usage":{"input_tokens":40,"output_tokens":1,"cache_read_input_tokens":30,"cache_creation_input_tokens":10}}}""")
        a.event("""{"type":"message_delta","usage":{"output_tokens":10}}""")
        a.finish(true)
        assertEquals(80L,read().input);assertEquals(90L,read().total)
        assertEquals(10L,read().cacheWrite);assertEquals(37.5,read().cachePercent!!,0.0)
    }
    @Test fun geminiIncludesThoughtsAndDoesNotDoubleCountCachedInput() {
        val a=book.begin("t")
        a.event("""{"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":70,"candidatesTokenCount":12,"thoughtsTokenCount":8,"totalTokenCount":120}}""")
        a.finish(true)
        assertEquals(20L,read().output);assertEquals(120L,read().total);assertEquals(70L,read().cacheRead)
    }
    @Test fun missingReceiptDoesNotBecomeZeroOrManufactureAHitRate() {
        val a=book.begin("t")
        a.event("""{"usage":{"prompt_tokens":10,"completion_tokens":4,"prompt_tokens_details":{"cached_tokens":28}}}""")
        a.finish(true)
        assertNull(read().cacheRead);assertNull(read().cachePercent)
        val b=book.begin("t");b.output("abc");b.finish(false)
        assertNull(read().total);assertNull(read().output);assertTrue(read().incomplete)
        assertEquals(1,read().reported);assertEquals(2,read().requests)
    }
    @Test fun noSharedCountersForConcurrentTurns()=runBlocking {
        assertNull(LiveUsage.begin())
        withContext(LiveUsage.scope("alpha-test")){
            val main=LiveUsage.begin()!!
            withContext(LiveUsage.scope("beta-test")) {
                LiveUsage.begin()!!.apply { output("你好");finish(false) }
            }
            main.output("X");main.finish(true)
        }
        assertEquals(1L,LiveUsage.snapshots.value["alpha-test"]!!.bytes)
        assertEquals(6L,LiveUsage.snapshots.value["beta-test"]!!.bytes)
    }
    @Test fun publicTokenizerReferenceAndDifferencesAreSeparateFromCache() {
        val a=LocalEncoding.load("o200k_base")
        val b=LocalEncoding.load("cl100k_base")
        assertEquals(6L,a.count("Москва 客服 🧾"));assertEquals(10L,b.count("Москва 客服 🧾"))
        assertEquals(4L,a.count("你好，世界！"));assertEquals(7L,b.count("你好，世界！"))
        val raw=" A".repeat(800);val prefix=raw.take(600)
        val chat=SolMeshClient.ChatMessage("assistant",prefix,measuredSource=TextBaseline.of(raw,prefix))
        assertNull(TextEconomy.check("unknown-vendor",listOf(chat)))
        assertNull(TextEconomy.check("gpt-4o",listOf(chat.copy(content="different"))))
        val pair=TextEconomy.check("gpt-4o",listOf(chat))!!.invoke()!!
        assertEquals(800L to 300L,pair)
        val req=book.begin("t")
        req.event("""{"usage":{"prompt_tokens":421,"completion_tokens":10,"prompt_cache_hit_tokens":210}}""")
        req.finish(true)
        req.measured(pair.first,pair.second)
        req.measured(pair.first,pair.second)
        assertEquals(500L,read().savedTokens);assertEquals(62.5,read().savedPercent!!,0.0)
        assertEquals(431L,read().total);assertEquals(210L,read().cacheRead)
    }
}
