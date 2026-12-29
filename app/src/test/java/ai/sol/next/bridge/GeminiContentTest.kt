// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class GeminiContentTest {
    private val base = "https://generativelanguage.googleapis.com/v1beta"
    private val model = "gemini-3-flash-preview"
    private val cache = ToolReasoningCache()
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val history = obj("""{"input":[
        {"role":"user","content":"check both"},
        {"type":"function_call","call_id":"a","name":"check","arguments":"{\"title\":\"ok\"}"},
        {"type":"function_call","call_id":"b","name":"check","arguments":"{\"title\":\"ok\"}"},
        {"type":"function_call_output","call_id":"b","output":"second"},
        {"type":"function_call_output","call_id":"a","output":"first"}],
        "tools":[{"type":"function","name":"check","parameters":{"type":"object","properties":{
            "title":{"type":"string","title":"Heading"},"default":{"type":"boolean"},
            "items":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/Thing"}}},
            "required":["title"],"${'$'}defs":{"Thing":{"type":"string"}},"additionalProperties":false}}]}""")

    @Test fun nativeReplyAndNextRequestRoundTripOnlyTheOriginalSignature() {
        val route = cache.Route("private-thread", base, model)
        val data = obj("""{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
            {"functionCall":{"name":"check","id":"a","args":{"title":"ok"}},"thoughtSignature":"private-sig"},
            {"functionCall":{"name":"check","id":"b","args":{"title":"ok"}}}]}}]}""")
        val out = ByteArrayOutputStream()
        MobileProviderStream.forwardGeminiJson(data, out, model, history,
            ManagedResponsesStream.Delivery { true }, route)
        assertTrue(out.toString().contains("response.completed"))
        assertFalse(out.toString().contains("private-sig"))
        val chat = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(history, model, "medium")
        val wire = GeminiContent.translate(chat, route, true)
        val call = wire.contents[1].jsonObject.getValue("parts").jsonArray
        assertEquals(JsonPrimitive("private-sig"), call[0].jsonObject["thoughtSignature"])
        assertFalse("thoughtSignature" in call[1].jsonObject)
        val feedback = wire.contents[2].jsonObject.getValue("parts").jsonArray
        val responses = feedback.map { it.jsonObject.getValue("functionResponse").jsonObject }
        assertEquals(listOf("a","b"), responses.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf("first","second"), responses.map { it.getValue("response").jsonObject.getValue("result").jsonPrimitive.content })
        val decl = wire.declarations.single().jsonObject
        assertFalse("parameters" in decl)
        assertEquals(history.getValue("tools").jsonArray[0].jsonObject["parameters"], decl["parametersJsonSchema"])
        val legacy = GeminiContent.translate(chat, route, false).declarations.single().jsonObject
        val fields = legacy.getValue("parameters").jsonObject.getValue("properties").jsonObject
        assertTrue("default" in fields && "title" in fields)
        assertFalse("title" in fields.getValue("title").jsonObject)
    }

    @Test fun compatibleJsonReplayDoesNotExposePrivateStateOrSignSiblings() {
        val route = cache.Route("thread-1", "$base/openai", model)
        val response = obj("""{"choices":[{"message":{"role":"assistant","tool_calls":[
          {"id":"a","function":{"name":"check","arguments":"{\"title\":\"ok\"}"},"extra_content":{"google":{"thought_signature":"opaque"}}},
          {"id":"b","function":{"name":"check","arguments":"{\"title\":\"ok\"}"}}]}}],"usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":14}}""")
        val sse = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(response, history, route)
        assertFalse(sse.contains("opaque"))
        assertTrue(sse.contains("\"output_tokens\":7"))
        fun chat(r: ToolReasoningCache.Route) =
            SolEmbeddedAgentRuntime.translateResponsesRequestToChat(history, model, "high", r)
        val signed = chat(route).getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray
        assertTrue(signed[0].toString().contains("\"thought_signature\":\"opaque\""))
        assertFalse(signed[1].toString().contains("extra_content"))
        assertFalse(chat(cache.Route("thread-2", "$base/openai", model)).toString().contains("opaque"))
        assertFalse(chat(cache.Route("thread-1", "https://relay.invalid/v1", model)).toString().contains("opaque"))
        route.rememberGeminiSignature("a", null)
        assertNull(route.geminiSignature("a"))
    }

    @Test fun signatureCacheHasTotalBudgetAndNoStaleReplacement() {
        val route = ToolReasoningCache(maxChars=8).Route("owner", base, model)
        route.rememberGeminiSignature("a", "abcd")
        route.rememberGeminiSignature("b", "xyz12")
        assertNull(route.geminiSignature("a"))
        assertEquals("xyz12", route.geminiSignature("b"))
        route.rememberGeminiSignature("b", "wayTooLarge")
        assertNull(route.geminiSignature("b"))
    }

    @Test fun officialEndpointsAndThinkingSettingsMatchSelectedProtocolAndModel() {
        for (root in listOf(base, "$base/openai/", "$base/openai/chat/completions",
            "https://generativelanguage.googleapis.com", "https://generativelanguage.googleapis.com/openai")) {
            assertEquals("$base/openai", AiStudioInference.chatBase(root))
            assertEquals(base, AiStudioInference.nativeBase(root))
        }
        assertEquals("https://relay.invalid/v1", AiStudioInference.chatBase("https://relay.invalid/v1/"))
        fun level(id: String, requested: String) =
            SolEmbeddedAgentRuntime.buildGeminiThinkingConfig(id, requested)!!.getValue("thinkingLevel").jsonPrimitive.content
        assertEquals("high", level("models/gemini-3-pro-preview", "medium"))
        assertEquals("medium", level("gemini-3.1-pro-preview", "medium"))
        assertEquals("minimal", level(model, "none"))
        assertEquals("low", level("gemini-3.8-flash", "minimal"))
        assertEquals("high", level("gemini-4-carbon", "xhigh"))
        assertEquals("xhigh", level("gemini-4-neon", "xhigh"))
        assertEquals("minimal", level("gemini-helium", "none"))
        assertEquals("high", AiStudioInference.effort("models/gemini-2.5-flash", "xhigh"))
        assertEquals("minimal", AiStudioInference.effort("gemini-2.5-pro", "none"))
        assertFalse(AiStudioInference.rejectsThinking("thinking: missing thought_signature"))
        assertTrue(AiStudioInference.rejectsThinking("unknown field thinking_level"))
        assertFalse(AiStudioInference.rejection("invalid thoughtSignature token-secret")!!.contains("token-secret"))
    }
}
