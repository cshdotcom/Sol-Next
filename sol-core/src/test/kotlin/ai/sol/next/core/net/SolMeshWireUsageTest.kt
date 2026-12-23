package ai.sol.next.core.net

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SolMeshWireUsageTest {
    private fun sse(vararg frames:String) = MockResponse().setHeader("Content-Type","text/event-stream")
        .setBody(frames.joinToString(""){"data: $it\n\n"})
    private fun client(server:MockWebServer, protocol:String="openai") =
        SolMeshClient(routerBaseUrl="",deepseekBaseUrl="",worldDirectUrl="",worldPublicUrl="",
            publicEngineUrl="",hedgedRacingEnabledProvider={false},transientRetryBaseDelayMs=0,
            primaryRouteSnapshotProvider={SolMeshClient.PrimaryRouteSnapshot(server.url("/v1").toString(),
                "test-only","fixture-model",protocol=protocol,suppressCloudFallback=true)})
    private suspend fun request(server:MockWebServer, protocol:String):LiveStats {
        val turn=UUID.randomUUID().toString()
        val client=client(server,protocol)
        withContext(LiveUsage.scope(turn)) {
            client.streamChat(messages=listOf(SolMeshClient.ChatMessage("user","check")))
        }
        return checkNotNull(LiveUsage.snapshots.value[turn])
    }

    @Test fun usageOnlyTrailerAndRejectedOptionAreIndependentPhysicalAttempts() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("unsupported stream_options.include_usage"))
            server.enqueue(sse("""{"choices":[{"delta":{"reasoning_content":"R","content":"好"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":4,"total_tokens":15}}""","[DONE]"))
            val stats=request(server,"openai")
            assertEquals(2,stats.requests);assertEquals(0,stats.active);assertEquals(1,stats.reported)
            assertEquals(4L,stats.bytes)
            val first=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val second=Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertTrue(first.getValue("stream_options").jsonObject.getValue("include_usage").jsonPrimitive.boolean)
            assertFalse("stream_options" in second)
            assertTrue(second.getValue("stream").jsonPrimitive.boolean)
        }
    }

    @Test fun hotTextAndHiddenReasoningRemainSeparateAndMeteredAcrossProtocols() = runBlocking {
        MockWebServer().use { server ->
            val fixtures = listOf(
                SolProviderGateway.PROTO_OPENAI to sse(
                    """{"choices":[{"delta":{"content":null,"reasoning_content":"R"}}]}""",
                    """{"choices":[{"delta":{"content":"好"},"finish_reason":null}],"usage":null}""",
                    """{"choices":[{"delta":{},"finish_reason":"stop"}]}""", "[DONE]"),
                SolProviderGateway.PROTO_OPENAI_RESPONSES to sse(
                    """{"type":"response.reasoning_summary_text.delta","output_index":0,"summary_index":0,"delta":"R"}""",
                    """{"type":"response.output_text.delta","output_index":1,"content_index":0,"delta":"好"}""",
                    """{"type":"response.reasoning_summary_text.done","output_index":0,"summary_index":0,"text":"R"}""",
                    """{"type":"response.completed","response":{"status":"completed","output_text":"好"}}"""),
                SolProviderGateway.PROTO_ANTHROPIC to sse(
                    """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"R"}}""",
                    """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"好"}}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""", """{"type":"message_stop"}"""),
                SolProviderGateway.PROTO_GEMINI to sse(
                    """{"candidates":[{"content":{"parts":[{"text":"R","thought":true}]}}]}""",
                    """{"candidates":[{"content":{"parts":[{"text":"好"}]}}]}""",
                    """{"candidates":[{"finishReason":"STOP"}]}"""),
            )
            for ((protocol, response) in fixtures) {
                server.enqueue(response)
                val turn = UUID.randomUUID().toString()
                val streamed = StringBuilder()
                val result = withContext(LiveUsage.scope(turn)) {
                    client(server, protocol).streamChat(messages = listOf(SolMeshClient.ChatMessage("user", "check")),
                        onToken = { streamed.append(it) })
                }
                assertEquals(protocol, "好", streamed.toString())
                assertEquals(protocol, "R", result.reasoningContent)
                assertEquals(protocol, 4L, checkNotNull(LiveUsage.snapshots.value[turn]).bytes)
                assertEquals(protocol, "identity", server.takeRequest().getHeader("Accept-Encoding"))
            }
        }
    }

    @Test fun completedResponseDoesNotRepeatTextOrToolJson() {
        val parts=mutableListOf<String>()
        val collector=SolMeshClient.ResponseUsageDeltas { parts+=it }
        listOf("""{"type":"response.output_text.delta","output_index":0,"delta":"hello"}""",
            """{"type":"response.output_text.done","output_index":0,"text":"hello"}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{"}""",
            """{"type":"response.function_call_arguments.done","output_index":1,"arguments":"{}"}""",
            """{"type":"response.completed","response":{"output":[{"type":"message","content":[{"text":"hello"}]},{"type":"function_call","arguments":"{}"}],"output_text":"hello"}}"""
        ).forEach {collector.accept(Json.parseToJsonElement(it).jsonObject)}
        assertEquals("hello{}",parts.joinToString(""))
    }

    @Test fun nativeAdaptersAndNonStreamingRepliesExposeRealMeasurements() = runBlocking {
        MockWebServer().use { server ->
            val fixtures=listOf(
                SolProviderGateway.PROTO_ANTHROPIC to sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":11,"output_tokens":0}}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}""",
                    """{"type":"message_stop"}"""),
                SolProviderGateway.PROTO_GEMINI to sse(
                    """{"candidates":[{"content":{"parts":[{"text":"Hi"}]},"finishReason":"STOP"}]}""",
                    """{"usageMetadata":{"promptTokenCount":11,"candidatesTokenCount":4,"totalTokenCount":15}}"""),
                SolProviderGateway.PROTO_OPENAI_RESPONSES to sse(
                    """{"type":"response.output_text.delta","delta":"Hi"}""",
                    """{"type":"response.completed","response":{"status":"completed","output_text":"Hi","usage":{"input_tokens":11,"output_tokens":4,"total_tokens":15}}}"""),
                "openai" to MockResponse().setHeader("Content-Type","application/json").setBody(
                    """{"choices":[{"message":{"content":"Hi"}}],"usage":{"prompt_tokens":11,"completion_tokens":4,"total_tokens":15}}""")
            )
            for((protocol,response) in fixtures) {
                server.enqueue(response)
                val stats=request(server,protocol)
                assertEquals(protocol,1,stats.requests)
                assertEquals(protocol,0,stats.active)
                assertEquals(protocol,1,stats.reported)
                assertEquals(protocol,2L,stats.bytes)
                assertEquals(protocol,11L,stats.input)
                assertEquals(protocol,4L,stats.output)
            }
        }
    }

    @Test fun truncatedAfterVisibleOutputDoesNotRetryOrEstimateUsage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse("""{"choices":[{"delta":{"content":"partial"}}]}"""))
            val turn=UUID.randomUUID().toString()
            val streamed=StringBuilder()
            val result=runCatching {
                withContext(LiveUsage.scope(turn)) {
                    client(server).streamChat(messages=listOf(SolMeshClient.ChatMessage("user","check")),
                        onToken={streamed.append(it)})
                }
            }
            assertTrue(result.isFailure)
            assertEquals(1,server.requestCount)
            val stats=checkNotNull(LiveUsage.snapshots.value[turn])
            assertEquals(0,stats.active)
            assertEquals(7L,stats.bytes)
            assertEquals("partial",streamed.toString())
            assertTrue(stats.incomplete)
            assertNull(stats.total)
            assertNull(stats.output)
        }
    }

    @Test fun cancellationClosesTheTrackedSocketAttempt() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val turn=UUID.randomUUID().toString()
            val job=launch(Dispatchers.IO + LiveUsage.scope(turn)) {
                client(server).streamChat(messages=listOf(SolMeshClient.ChatMessage("user","check")))
            }
            assertNotNull(server.takeRequest(5,java.util.concurrent.TimeUnit.SECONDS))
            withTimeout(5000L) { job.cancelAndJoin() }
            val stats=checkNotNull(LiveUsage.snapshots.value[turn])
            assertEquals(1,stats.requests)
            assertEquals(0,stats.active)
            assertTrue(stats.incomplete)
            assertNull(stats.input)
        }
    }

    @Test fun transientRetryKeepsBothRequestsButOnlyActualUsage()=runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
            server.enqueue(sse("""{"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":19,"completion_tokens":1,"total_tokens":20}}""","[DONE]"))
            val stats=request(server,"openai")
            assertEquals(2,server.requestCount)
            assertEquals(2,stats.requests)
            assertEquals(1,stats.reported)
            assertEquals(0,stats.active)
            assertEquals(2L,stats.bytes)
            assertTrue(stats.incomplete)
        }
    }

    @Test fun voiceRetryBudgetCountsFailoverOnceAndDoesNotChangeTextChat() = runBlocking {
        for (routeCount in listOf(1, 3)) MockWebServer().use { server ->
            fun queueFailuresThenSuccess() {
                server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
                server.enqueue(MockResponse().setResponseCode(502).setBody("bad gateway"))
                server.enqueue(sse("""{"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}""", "[DONE]"))
            }
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "", transientRetryBaseDelayMs = 0,
                hybridRouteChainProvider = { _, _ -> List(routeCount) { index ->
                    SolMeshClient.PrimaryRouteSnapshot(server.url("/v1").toString(), "test-only", "fixture-$index",
                        protocol = "openai", suppressCloudFallback = true)
                } })
            val streamed = StringBuilder()
            queueFailuresThenSuccess()
            val result = runCatching {
                withContext(SolMeshClient.VoiceRetryBudget) {
                    mesh.quickChat("", "check", onToken = { streamed.append(it) })
                }
            }
            assertTrue(result.isFailure)
            assertEquals(2, server.requestCount)
            assertEquals("", streamed.toString())
            assertEquals("OK", mesh.quickChat("", "next"))
            queueFailuresThenSuccess()
            assertEquals("OK", mesh.quickChat("", "ordinary text"))
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun absentUsageNeverTurnsAnEstimateIntoAReceipt()=runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type","application/json")
                .setBody("""{"choices":[{"message":{"content":"hello"}}]}"""))
            val stats=request(server,"openai")
            assertEquals(0,stats.reported)
            assertEquals(5L,stats.bytes)
            assertNull(stats.input)
            assertNull(stats.output)
            assertNull(stats.total)
            assertNull(stats.cacheRead)
        }
    }
}
