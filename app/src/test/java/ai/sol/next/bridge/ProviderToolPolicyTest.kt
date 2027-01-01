// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProviderToolPolicyTest {
    private fun doc(text: String) = Json.parseToJsonElement(text).jsonObject
    private val request = doc("""
        {"input":"hello","tools":[{"type":"namespace","name":"phone","tools":[
          {"type":"function","name":"read","parameters":{"type":"object","required":["target"]}},
          {"type":"function","name":"clock"}]}]}
    """)
    private fun options(fields: String) = JsonObject(request + doc(fields))
    private val named = options("""{"tool_choice":{"type":"function","namespace":"phone","name":"read"},"parallel_tool_calls":false}""")
    private val single = options("""{"parallel_tool_calls":false}""")
    private val required = options("""{"tool_choice":"required"}""")
    private val none = options("""{"tool_choice":"none","parallel_tool_calls":false}""")
    private fun chat(req: JsonObject) = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "alias", "none")

    @Test fun nativeSelectionsUseWireNamesAndPreserveDefaultBehavior() {
        val forced = chat(named)
        val anthropic = ProviderToolPolicy.anthropicChoice(forced)
        assertEquals(doc("""{"type":"tool","name":"phone__read","disable_parallel_tool_use":true}"""), anthropic)
        assertFalse(ProviderToolPolicy.allowsAnthropicThinking(anthropic))
        assertEquals(doc("""{"functionCallingConfig":{"mode":"ANY","allowedFunctionNames":["phone__read"]}}"""),
            ProviderToolPolicy.geminiConfig(forced))
        assertEquals(2, forced.getValue("tools").jsonArray.size)
        assertNull(ProviderToolPolicy.anthropicChoice(chat(request)))
        assertNull(ProviderToolPolicy.geminiConfig(chat(request)))
        val auto = ProviderToolPolicy.anthropicChoice(chat(single))
        assertEquals(doc("""{"type":"auto","disable_parallel_tool_use":true}"""), auto)
        assertTrue(ProviderToolPolicy.allowsAnthropicThinking(auto))
        assertNull(ProviderToolPolicy.geminiConfig(chat(single)))
        val any = ProviderToolPolicy.anthropicChoice(chat(required))
        assertEquals(doc("""{"type":"any"}"""), any)
        assertFalse(ProviderToolPolicy.allowsAnthropicThinking(any))
        assertEquals(doc("""{"functionCallingConfig":{"mode":"ANY"}}"""), ProviderToolPolicy.geminiConfig(chat(required)))
        assertEquals(doc("""{"type":"none"}"""), ProviderToolPolicy.anthropicChoice(chat(none)))
        assertEquals(doc("""{"functionCallingConfig":{"mode":"NONE"}}"""), ProviderToolPolicy.geminiConfig(chat(none)))
    }

    @Test fun missingReceiptCannotBeReportedAsSuccess() {
        val missing = ProviderToolPolicy.missingAnthropicResult("r1")
        assertEquals(JsonPrimitive("tool_result"), missing["type"])
        assertEquals(JsonPrimitive("r1"), missing["tool_use_id"])
        assertEquals(JsonPrimitive(true), missing["is_error"])
        assertTrue("unknown" in missing.getValue("content").jsonPrimitive.content)
    }

    private val read = """{"type":"tool_use","id":"r1","name":"phone__read","input":{"target":"screen"}}"""
    private val clock = """{"type":"tool_use","id":"r2","name":"phone__clock","input":{}}"""
    private val thought = """{"type":"thinking","signature":"private-signature","thinking":"private-reasoning"}"""
    private fun message(blocks: String, stop: String = "tool_use") = doc("""
        {"type":"message","role":"assistant","stop_reason":"$stop","content":[$thought,$blocks],
         "usage":{"input_tokens":7,"cache_read_input_tokens":4,"cache_creation_input_tokens":2,"output_tokens":6}}
    """)

    @Test fun bufferedAnthropicPreservesEveryCallAndCachesOnlyProviderContinuationData() {
        val out = ByteArrayOutputStream()
        val delivery = ManagedResponsesStream.Delivery()
        val replay = ToolReasoningCache().Route("owner", "https://example.invalid", "claude")
        ProviderToolPolicy.forwardAnthropicJson(message("$read,$clock"), out, "claude", required, delivery, replay)
        assertTrue(delivery.completed)
        val wire = out.toString("UTF-8")
        assertFalse("private-" in wire)
        val done = wire.lineSequence().filter { it.startsWith("data: ") }.map { doc(it.removePrefix("data: ")) }
            .single { it["type"] == JsonPrimitive("response.completed") }.getValue("response").jsonObject
        val items = done.getValue("output").jsonArray.map { it.jsonObject }
        assertEquals(listOf("r1", "r2"), items.map { it.getValue("call_id").jsonPrimitive.content })
        assertEquals(listOf("read", "clock"), items.map { it.getValue("name").jsonPrimitive.content })
        assertTrue(items.all { it["namespace"] == JsonPrimitive("phone") })
        assertEquals(JsonPrimitive("""{"target":"screen"}"""), items[0]["arguments"])
        assertEquals(JsonPrimitive("{}"), items[1]["arguments"])
        assertEquals(JsonPrimitive(19), done.getValue("usage").jsonObject["total_tokens"])
        for (id in listOf("r1", "r2")) assertEquals(listOf(doc(thought)), replay.restoreAnthropicThinking(listOf(id)))
    }

    @Test fun bufferedAnthropicSkipsNullOrMissingSignaturesWithoutLosingTextOrActions() {
        val metadata = """{"type":"thinking","thinking":"private-note","signature":null},
            {"type":"thinking","thinking":"private-unsigned"},{"type":"redacted_thinking","data":null},
            {"type":"redacted_thinking"},{"type":"text","text":"visible"}"""
        for (withTool in listOf(false, true)) {
            val out = ByteArrayOutputStream()
            val delivery = ManagedResponsesStream.Delivery()
            val replay = ToolReasoningCache().Route("owner", "https://example.invalid", "claude")
            val previous = listOf(doc(thought))
            replay.rememberAnthropicThinking(listOf("r1", "r2"), previous)
            val blocks = if (withTool) "$metadata,$clock" else metadata
            val stop = if (withTool) "tool_use" else "end_turn"
            val body = doc("""{"type":"message","role":"assistant","stop_reason":"$stop","content":[$blocks]}""")
            ProviderToolPolicy.forwardAnthropicJson(body, out, "claude", request, delivery, replay)
            val wire = out.toString("UTF-8")
            assertTrue(delivery.completed && "visible" in wire)
            assertEquals(withTool, "function_call" in wire)
            assertFalse("private-" in wire || "signature" in wire || "redacted_thinking" in wire)
            assertEquals(previous, replay.restoreAnthropicThinking(listOf("r1")))
            assertEquals(if (withTool) null else previous, replay.restoreAnthropicThinking(listOf("r2")))
        }
    }

    @Test fun bufferedAnthropicRejectsWholeInvalidBatchBeforePublishingOrCachingCalls() {
        fun reject(req: JsonObject, body: JsonObject) {
            val out = ByteArrayOutputStream()
            val delivery = ManagedResponsesStream.Delivery()
            val replay = ToolReasoningCache().Route("owner", "https://example.invalid", "claude")
            val previous = listOf(doc(thought.replace("private-signature", "private-previous")))
            replay.rememberAnthropicThinking(listOf("r1"), previous)
            try {
                ProviderToolPolicy.forwardAnthropicJson(body, out, "claude", req, delivery, replay)
            } catch (_: ManagedResponsesStream.StreamFormatException) {
                // Before the first frame the caller owns delivery of the error.
            }
            val wire = out.toString("UTF-8")
            assertFalse(delivery.completed)
            assertFalse("function_call" in wire || "response.completed" in wire || "private-" in wire)
            assertEquals(previous, replay.restoreAnthropicThinking(listOf("r1")))
            assertNull(replay.restoreAnthropicThinking(listOf("r2")))
        }
        reject(request, message("$read,$clock", "max_tokens"))
        reject(request, JsonObject(message(read) - "stop_reason"))
        reject(request, message("$read,$read"))
        reject(request, message("$read," + clock.replace("phone__clock", "missing")))
        reject(request, message("$clock," + read.replace("target", "wrong")))
        reject(request, message("$read," + clock.replace("{}", "[]")))
        reject(request, message("$read," + clock.replace(""""id":"r2",""", "")))
        reject(single, message("$read,$clock"))
        reject(single, doc("""{"type":"message","stop_reason":"tool_use","content":[$read,$clock]}"""))
        reject(named, message(clock))
        reject(none, message(read))
        reject(required, message("""{"type":"text","text":"finished"}""", "end_turn"))
    }

    @Test fun geminiRejectsParallelBatchWhenOnlyOneCallWasAllowed() {
        val out = ByteArrayOutputStream()
        val delivery = ManagedResponsesStream.Delivery()
        val body = doc("""{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
            {"functionCall":{"id":"a","name":"phone__clock","args":{}}},
            {"functionCall":{"id":"b","name":"phone__clock","args":{}}}]}}]}""")
        MobileProviderStream.forwardGeminiJson(body, out, "gemini", single, delivery)
        assertFalse(delivery.completed)
        assertFalse("function_call" in out.toString("UTF-8"))
        assertTrue("response.failed" in out.toString("UTF-8"))
    }
}
