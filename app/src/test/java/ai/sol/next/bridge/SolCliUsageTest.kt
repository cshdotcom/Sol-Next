package ai.sol.next.bridge

import ai.sol.next.core.net.LiveUsage
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SolCliUsageTest {
    private fun event(json:String) = Json.parseToJsonElement(json).jsonObject

    @Test fun adaptersCarryProviderCacheWithoutTreatingUnknownAsZero() {
        fun translated(raw:String):JsonObject {
            val sse=SolEmbeddedAgentRuntime.translatedSse("ok",emptyList(),event(raw))
            val completed=sse.lineSequence().last { it.startsWith("data: ") }
            return event(completed.removePrefix("data: "))["response"]!!.jsonObject["usage"]!!.jsonObject
        }
        listOf(
            """{"usage":{"prompt_tokens":14,"completion_tokens":7,"prompt_tokens_details":{"cached_tokens":10}}}""",
            """{"usage":{"input_tokens":2,"cache_creation_input_tokens":2,"cache_read_input_tokens":10,"output_tokens":7}}""",
            """{"usageMetadata":{"promptTokenCount":14,"cachedContentTokenCount":10,"candidatesTokenCount":5,"thoughtsTokenCount":2}}"""
        ).forEach {
            val stats=translated(it)
            assertEquals(14,stats["input_tokens"]!!.jsonPrimitive.int)
            assertEquals(7,stats["output_tokens"]!!.jsonPrimitive.int)
            assertEquals(10,stats["input_tokens_details"]!!.jsonObject["cached_tokens"]!!.jsonPrimitive.int)
        }
        assertNull(translated("""{"usage":{"prompt_tokens":14,"completion_tokens":7}}""")["input_tokens_details"])
    }
    @Test fun finalReceiptAndAgentFragmentsCountOnce() {
        val receipts = mutableListOf<JsonObject>()
        val output = mutableListOf<String>()
        val closed = mutableListOf<Boolean>()
        val cli = SolCliUsage({ receipts+=it }, { output+=it }, { closed+=it })
        cli.event(event("""{"type":"item.completed","item":{"type":"command_execution","text":"not an answer"}}"""))
        cli.event(event("""{"type":"item.completed","item":{"type":"agent_message","text":"你好"}}"""))
        val receipt = event("""{"type":"turn.completed","usage":{"input_tokens":14,"cached_input_tokens":10,"output_tokens":7}}""")
        repeat(2) { cli.event(receipt) }
        cli.close(true)
        cli.close(false)
        assertEquals(listOf("你好"), output)
        assertEquals(receipt["usage"], receipts.single()["usage"])
        assertEquals(listOf(true), closed)
    }

    @Test fun syntheticZeroUnknownAndCancellationCloseWithoutFabricatingStats() {
        val closed = mutableListOf<Boolean>()
        fun fresh()=SolCliUsage({fail("no receipt expected")},{fail("no text expected")},{closed+=it})
        val zero = fresh()
        zero.event(event("""{"type":"turn.completed","usage":{"input_tokens":0,"output_tokens":0}}"""))
        zero.close(true)
        val cancelled = fresh()
        cancelled.close(false)
        cancelled.event(event("""{"type":"turn.completed","usage":{"input_tokens":12,"output_tokens":5}}"""))
        val failed = fresh()
        failed.event(event("""{"type":"turn.failed"}"""))
        failed.close(true)
        assertEquals(listOf(true,false,false), closed)
    }

    @Test fun detachedWorkersUseTheirCapturedTurnAndIgnoreTheCurrentlyVisibleTurn() = runBlocking {
        val ids = List(2) { UUID.randomUUID().toString() }
        val pool = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val contexts = ids.map { withContext(LiveUsage.scope(it)) { LiveUsage.capture() } }
            assertNull(LiveUsage.begin())
            withContext(LiveUsage.scope(ids[1])) {
                listOf(0,1,0).map { i -> pool.async(contexts[i]) {
                    val cli = checkNotNull(SolCliUsage.begin())
                    cli.event(event("""{"type":"item.completed","item":{"type":"agent_message","text":"你"}}"""))
                    cli.event(event("""{"type":"turn.completed","usage":{"input_tokens":${10+i},"cached_input_tokens":2,"output_tokens":3}}"""))
                    cli.close(true)
                }}.awaitAll()
            }
            val first = checkNotNull(LiveUsage.snapshots.value[ids[0]])
            val second = checkNotNull(LiveUsage.snapshots.value[ids[1]])
            assertEquals(2,first.requests)
            assertEquals(1,second.requests)
            assertEquals(20L,first.input)
            assertEquals(11L,second.input)
            assertEquals(4L,first.cacheRead)
            assertEquals(3L,second.bytes)
            assertEquals(6L,first.bytes)
            assertEquals(0,first.active+second.active)
            assertNull(LiveUsage.begin())
        } finally { pool.cancel() }
    }

    @Test fun replayedCompletedItemContributesBytesOnlyOnce() {
        val output=mutableListOf<String>()
        val cli=SolCliUsage({},{output+=it},{})
        cli.event(event("""{"type":"thread.started","thread_id":"parent"}"""))
        cli.event(event("""{"type":"turn.started","turn_id":"round"}"""))
        val item=event("""{"type":"item.completed","item":{"id":"item_7","type":"agent_message","text":"你好"}}""")
        repeat(3){cli.event(item)}
        cli.event(event("""{"type":"item.completed","thread_id":"parent","turn_id":"round","item":{"id":"item_7","type":"agent_message","text":"你好"}}"""))
        assertEquals(listOf("你好"),output)
    }

    @Test fun distinctItemsWithIdenticalTextRemainDistinct() {
        val output=mutableListOf<String>()
        val cli=SolCliUsage({},{output+=it},{})
        for(id in listOf("first","second"))cli.event(event("""{"type":"item.completed","item":{"id":"$id","type":"agent_message","text":"完成"}}"""))
        assertEquals(listOf("完成","完成"),output)
    }

    @Test fun missingItemIdentityDoesNotGuessDeduplicationFromText() {
        val output=mutableListOf<String>()
        val cli=SolCliUsage({},{output+=it},{})
        repeat(2){cli.event(event("""{"type":"item.completed","item":{"type":"agent_message","text":"继续"}}"""))}
        assertEquals(listOf("继续","继续"),output)
    }

    @Test fun workerItemIdsAreScopedToTheirThreadAndAgent() {
        val output=mutableListOf<String>()
        val cli=SolCliUsage({},{output+=it},{})
        for(thread in listOf("worker_a","worker_b"))repeat(2) {
            cli.event(event("""{"type":"item.completed","thread_id":"$thread","item":{"id":"item_0","type":"agent_message","text":"$thread"}}"""))
        }
        for(agent in listOf("a","b"))repeat(2) {
            cli.event(event("""{"type":"item.completed","thread_id":"shared","agent_id":"$agent","item":{"id":"item_0","type":"agent_message","text":"$agent"}}"""))
        }
        assertEquals(listOf("worker_a","worker_b","a","b"),output)
    }

    @Test fun inputDetailsAndExplicitCachePartsSurviveAdapter() {
        for(raw in listOf(
            """{"usage":{"input_tokens":14,"output_tokens":7,"input_tokens_details":{"cached_tokens":10}}}""",
            """{"usage":{"prompt_cache_hit_tokens":10,"prompt_cache_miss_tokens":4,"completion_tokens":7}}"""
        )) {
            val sse=SolEmbeddedAgentRuntime.translatedSse("ok",emptyList(),event(raw))
            val completed=event(sse.lineSequence().last {it.startsWith("data: ")}.removePrefix("data: "))
            val usage=completed["response"]!!.jsonObject["usage"]!!.jsonObject
            assertEquals(14,usage["input_tokens"]!!.jsonPrimitive.int)
            assertEquals(7,usage["output_tokens"]!!.jsonPrimitive.int)
            assertEquals(10,usage["input_tokens_details"]!!.jsonObject["cached_tokens"]!!.jsonPrimitive.int)
        }
    }

    @Test fun overflowingCacheComponentsCannotWrapIntoAReportedPositiveCount() {
        val raw=event("""{"usage":{"input_tokens":2000000000,"cache_read_input_tokens":2000000000,"cache_creation_input_tokens":2000000000,"output_tokens":7}}""")
        val sse=SolEmbeddedAgentRuntime.translatedSse("ok",emptyList(),raw)
        val completed=event(sse.lineSequence().last {it.startsWith("data: ")}.removePrefix("data: "))
        val usage=completed["response"]!!.jsonObject["usage"]!!.jsonObject
        assertEquals(0,usage["input_tokens"]!!.jsonPrimitive.int)
        assertEquals(0,usage["output_tokens"]!!.jsonPrimitive.int)
    }

    @Test fun capturedOwnerSurvivesBlockingToolBoundary() = runBlocking {
        val id=UUID.randomUUID().toString()
        val captured=withContext(LiveUsage.scope(id)){LiveUsage.capture()}
        withContext(Dispatchers.IO) {
            runBlocking(Dispatchers.IO+captured) {
                val request=checkNotNull(LiveUsage.begin())
                request.observe(event("""{"usage":{"input_tokens":13,"output_tokens":2}}"""))
                request.finish(true)
            }
        }
        val stats=checkNotNull(LiveUsage.snapshots.value[id])
        assertEquals(1,stats.requests)
        assertEquals(15L,stats.total)
        assertEquals(0,stats.active)
        assertNull(LiveUsage.begin())
    }
}
