/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import ai.sol.next.core.net.SolMeshClient.ChatMessage
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SolMeshRoutedEffortTest {
    private val history = listOf(
        ChatMessage("user", "Find the item"),
        ChatMessage("assistant", "I found two candidates"),
        ChatMessage("user", "Check the details"),
    )

    private fun reply(protocol: String): MockResponse {
        val frames = when (protocol) {
            SolProviderGateway.PROTO_ANTHROPIC -> listOf(
                """{"type":"message_start","message":{"usage":{"input_tokens":11}}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                """{"type":"message_stop"}""",
            )
            SolProviderGateway.PROTO_GEMINI -> listOf(
                """{"candidates":[{"content":{"parts":[{"text":"Hi"}]},"finishReason":"STOP"}]}""",
            )
            SolProviderGateway.PROTO_OPENAI_RESPONSES -> listOf(
                """{"type":"response.output_text.delta","delta":"Hi"}""",
                """{"type":"response.completed","response":{"status":"completed","output_text":"Hi"}}""",
            )
            else -> listOf("""{"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}""", "[DONE]")
        }
        return MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frames.joinToString("") { "data: $it\n\n" })
    }

    private suspend fun MockWebServer.body(
        model: String,
        effort: String,
        protocol: String = SolProviderGateway.PROTO_OPENAI,
        routed: Boolean = true,
        messages: List<ChatMessage> = history,
    ): JsonObject {
        enqueue(reply(protocol))
        val snapshot = SolMeshClient.PrimaryRouteSnapshot(
            url("/v1").toString(), "test-only", model, protocol, suppressCloudFallback = true,
        )
        val client = SolMeshClient(
            routerBaseUrl = "", deepseekBaseUrl = "", worldPublicUrl = "", publicEngineUrl = "",
            primaryRouteSnapshotProvider = { snapshot }, hedgedRacingEnabledProvider = { false },
            transientRetryBaseDelayMs = 0,
        )
        if (routed) {
            client.streamChat(messages = messages, reasoningEffort = effort, effortAlreadyRouted = true)
        } else {
            client.streamChat(messages = messages, reasoningEffort = effort)
        }
        return Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
    }

    @Test fun taskContinuationKeepsItsLevelWhileChatKeepsFastContinuation() = runBlocking {
        MockWebServer().use { server ->
            fun effort(body: JsonObject) = body.getValue("reasoning_effort").jsonPrimitive.content
            assertEquals("medium", effort(server.body("deepseek-flash", "high", routed = false)))
            assertEquals("high", effort(server.body("deepseek-flash", "high")))
            assertEquals("medium", effort(server.body("deepseek-flash", "medium")))
            assertEquals("low", effort(server.body("deepseek-flash", "low")))
            assertEquals("none", effort(server.body("deepseek-flash", "off")))
            assertFalse("reasoning_effort" in server.body("gpt-4o", "high"))
        }
    }

    @Test fun nativeProtocolsKeepRoutedEffortOnFollowUps() = runBlocking {
        MockWebServer().use { server ->
            val responses = server.body("gpt-5", "high", SolProviderGateway.PROTO_OPENAI_RESPONSES)
            assertEquals("high", responses.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
            val gemini = server.body("gemini-2.5-flash", "max", SolProviderGateway.PROTO_GEMINI)
            val config = gemini.getValue("generationConfig").jsonObject.getValue("thinkingConfig").jsonObject
            assertEquals(16_384, config.getValue("thinkingBudget").jsonPrimitive.int)
            val claude = server.body("claude-sonnet-4-5", "high", SolProviderGateway.PROTO_ANTHROPIC)
            assertEquals(6_144, claude.getValue("thinking").jsonObject.getValue("budget_tokens").jsonPrimitive.int)
            assertTrue(claude.getValue("max_tokens").jsonPrimitive.int > 6_144)
        }
    }

    @Test fun routedEffortCannotOverrideUnsignedAnthropicToolHistory() = runBlocking {
        MockWebServer().use { server ->
            val messages = listOf(
                history.first(),
                ChatMessage("assistant", toolCalls = listOf(SolMeshClient.ToolCall("testid001", "observe", "{}"))),
                ChatMessage("tool", "ready", toolCallId = "testid001"),
            )
            val claude = server.body("claude-sonnet-4-5", "high", SolProviderGateway.PROTO_ANTHROPIC, messages = messages)
            assertFalse("thinking" in claude)
        }
    }

    @Test fun routedEffortStillRespectsRejectedProviderOption() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("unsupported reasoning_effort"))
            val first = server.body("deepseek-flash", "high")
            assertEquals("high", first.getValue("reasoning_effort").jsonPrimitive.content)
            assertEquals(2, server.requestCount)
            val retry = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertFalse("reasoning_effort" in retry)
        }
    }

    @Test fun routedConcreteEffortIgnoresBothAdaptiveUpgradesAndDowngrades() {
        for (level in listOf("none", "low", "medium", "high", "max")) {
            for (failures in listOf(0, 2)) {
                val plan = SolAnyModelMasterEngine.resolveWireThinking(
                    "", "deepseek-flash", level, turnIndex = 8, consecutiveFailures = failures,
                    isComplexSynthesis = failures > 0, effortAlreadyRouted = true,
                )
                assertEquals(level, plan.effectiveLevel)
                assertEquals(SolAnyModelMasterEngine.recommendedTimeoutMs(level), plan.recommendedTimeoutMs)
            }
        }
    }
}
