package ai.sol.next.core.net

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ProviderUsageReceiptTest {
    private fun Receipt.event(value:String)=update(Json.parseToJsonElement(value).jsonObject)
    private fun client(server:MockWebServer,protocol:String="openai")=SolMeshClient(
        routerBaseUrl="",deepseekBaseUrl="",worldDirectUrl="",worldPublicUrl="",publicEngineUrl="",
        hedgedRacingEnabledProvider={false},transientRetryBaseDelayMs=0,
        primaryRouteSnapshotProvider={SolMeshClient.PrimaryRouteSnapshot(server.url("/v1").toString(),
            "fixture-only","fixture-model",protocol=protocol,suppressCloudFallback=true)})
    private fun jsonBody(usage:String?)=MockResponse().setHeader("Content-Type","application/json").setBody(
        """{"choices":[{"message":{"content":"A provider answer"}}]${usage?.let{",\"usage\":$it"}.orEmpty()}}""")

    @Test fun openAiCacheExtensionsDoNotChangeInclusivePromptSemantics() {
        for(protocol in listOf(UsageProtocol.AUTO,UsageProtocol.OPENAI)) {
            val r=Receipt(protocol)
            r.event("""{"usage":{"prompt_tokens":1000,"completion_tokens":10,"cache_read_input_tokens":800,"cache_creation_input_tokens":100}}""")
            assertEquals(1000L,r.input);assertEquals(10L,r.output);assertEquals(1010L,r.total)
            assertEquals(800L,r.read);assertEquals(100L,r.written)
        }
    }
    @Test fun responseProtocolInputRemainsInclusiveWhenGatewayAddsAnthropicNames() {
        val r=Receipt(UsageProtocol.OPENAI)
        r.event("""{"type":"response.completed","response":{"usage":{"input_tokens":1000,"output_tokens":10,"cache_read_input_tokens":800}}}""")
        assertEquals(1000L,r.input);assertEquals(1010L,r.total)
    }
    @Test fun nativeAnthropicAddsCacheExactlyOnceAcrossCumulativeEvents() {
        val r=Receipt(UsageProtocol.ANTHROPIC)
        r.event("""{"type":"message_start","message":{"usage":{"input_tokens":20,"output_tokens":0,"cache_read_input_tokens":80,"cache_creation_input_tokens":10}}}""")
        repeat(5){r.event("""{"type":"message_delta","usage":{"output_tokens":12}}""")}
        assertEquals(110L,r.input);assertEquals(12L,r.output);assertEquals(122L,r.total)
    }
    @Test fun deepseekHitAndMissFallbackReplacesEarlierCumulativeSnapshot() {
        val r=Receipt(UsageProtocol.OPENAI)
        r.event("""{"usage":{"prompt_cache_hit_tokens":20,"prompt_cache_miss_tokens":5,"completion_tokens":1}}""")
        r.event("""{"usage":{"prompt_cache_hit_tokens":40,"prompt_cache_miss_tokens":10,"completion_tokens":3}}""")
        assertEquals(50L,r.input);assertEquals(53L,r.total)
        r.event("""{"usage":{"prompt_tokens":60,"completion_tokens":4,"prompt_cache_hit_tokens":40,"prompt_cache_miss_tokens":10}}""")
        assertEquals(60L,r.input);assertEquals(64L,r.total)
    }
    @Test fun providerZeroAndMissingUsageStayDistinctWithoutATurnScope()=runBlocking {
        MockWebServer().use {server->
            val mesh=client(server)
            server.enqueue(jsonBody("""{"prompt_tokens":0,"completion_tokens":0,"total_tokens":0}"""))
            val zero=mesh.streamChat(messages=listOf(SolMeshClient.ChatMessage("user","This is a synthetic long request. ".repeat(300))))
            assertEquals(0L,zero.providerInputTokens);assertEquals(0L,zero.providerOutputTokens);assertEquals(0L,zero.providerTotalTokens)
            // Compatibility counters keep their existing estimation policy. They are explicitly labelled.
            assertTrue(zero.usageEstimated)
            server.enqueue(jsonBody(null))
            val missing=mesh.streamChat(messages=listOf(SolMeshClient.ChatMessage("user","Test")))
            assertNull(missing.providerInputTokens);assertNull(missing.providerOutputTokens);assertNull(missing.providerTotalTokens)
            assertTrue(missing.usageEstimated)
        }
    }
    @Test fun wireOpenAiExtensionsKeepTaskAndCompletionTotalsAligned()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(jsonBody("""{"prompt_tokens":1000,"completion_tokens":10,"cache_read_input_tokens":800,"cache_creation_input_tokens":100}"""))
            val turn=UUID.randomUUID().toString()
            val completion=withContext(LiveUsage.scope(turn)) {client(server).streamChat(messages=listOf(SolMeshClient.ChatMessage("user","Check")))}
            val display=LiveUsage.snapshots.value.getValue(turn)
            assertEquals(1000L,completion.providerInputTokens);assertEquals(1010L,completion.providerTotalTokens)
            assertEquals(1000L,display.input);assertEquals(1010L,display.total)
            assertEquals(800L,display.cacheRead);assertEquals(80.0,display.cachePercent!!,0.0)
            assertFalse(completion.usageEstimated)
        }
    }
    @Test fun repeatedFinalReceiptsAreNeverSummedWithinOneResponse()=runBlocking {
        MockWebServer().use {server->
            val content="""{"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}"""
            val receipt="""{"choices":[],"usage":{"prompt_tokens":40,"completion_tokens":2,"total_tokens":42}}"""
            val frames=listOf(content,receipt,receipt,receipt,"[DONE]").joinToString(""){"data: $it\n\n"}
            server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(frames))
            val turn=UUID.randomUUID().toString()
            val c=withContext(LiveUsage.scope(turn)){client(server).streamChat(messages=listOf(SolMeshClient.ChatMessage("user","Check")))}
            assertEquals(42L,c.providerTotalTokens);assertEquals(42L,LiveUsage.snapshots.value.getValue(turn).total)
            assertEquals(1,LiveUsage.snapshots.value.getValue(turn).requests)
        }
    }
}
