// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ResponsesChatOptionsTest {
    private fun doc(text: String) = Json.parseToJsonElement(text).jsonObject
    private val options = doc("""
        {"input":"hello","tools":[{"type":"namespace","name":"phone","tools":[
          {"type":"function","name":"read","strict":true,"parameters":{"type":"object","required":["target"]}},
          {"type":"function","name":"write"}]}],
         "tool_choice":{"type":"function","namespace":"phone","name":"read"},"parallel_tool_calls":false,
         "text":{"format":{"type":"json_schema","name":"result","schema":{"type":"object"},"strict":true}},
         "temperature":0.2,"top_p":0.9}
    """)
    private fun translate(req: JsonObject) =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "ywd/z-ai/glm-5.3-flash", "none")

    @Test fun structuredOutputAndNamedToolsSurviveBothDirections() {
        val chat = translate(options)
        assertEquals(doc("""{"type":"function","function":{"name":"phone__read"}}"""), chat["tool_choice"])
        assertEquals(JsonPrimitive(false), chat["parallel_tool_calls"])
        assertEquals(JsonPrimitive(true), chat.getValue("tools").jsonArray.first().jsonObject.getValue("function").jsonObject["strict"])
        assertEquals(doc("""{"type":"json_schema","json_schema":{"name":"result","schema":{"type":"object"},"strict":true}}"""),
            chat["response_format"])
        assertEquals(JsonPrimitive(0.2), chat["temperature"])
        assertEquals(JsonPrimitive(0.9), chat["top_p"])
        val plain = translate(JsonObject(options + doc("""{"text":{"format":{"type":"json_object"}}}""")))
        assertEquals(doc("""{"type":"json_object"}"""), plain["response_format"])
        for (choice in listOf("none","auto","required")) {
            val original = JsonObject(options + ("tool_choice" to JsonPrimitive(choice)))
            assertEquals(JsonPrimitive(choice), translate(original)["tool_choice"])
        }
        val invalid = JsonObject(options + doc("""{"tool_choice":{"type":"function","name":"absent"}}"""))
        assertTrue(runCatching { translate(invalid) }.isFailure)
    }

    @Test fun rejectsWrongToolsAndPartialArgumentsBeforeGeneratingBufferedEvents() {
        fun call(name: String, args: String, id: String) = buildJsonObject {
            put("id", id)
            put("type", "function")
            put("function", buildJsonObject { put("name", name); put("arguments", args) })
        }
        val read = call("phone__read", """{"target":"window"}""", "r")
        val write = call("phone__write", "{}", "w")
        fun translateReply(req: JsonObject, vararg calls: JsonObject): String {
            val reply = doc("""{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":${JsonArray(calls.toList())}}}]}""")
            ChatCompletionValidation.requireComplete(reply, req)
            return SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply, req)
        }
        assertTrue(translateReply(options, read).contains("response.completed"))
        assertTrue(runCatching { translateReply(options, write) }.isFailure)
        val any = JsonObject(options - "tool_choice")
        assertTrue(runCatching { translateReply(any, read, write) }.isFailure)
        assertTrue(runCatching { translateReply(any, call("phone__read", "{}", "a")) }.isFailure)
        assertTrue(runCatching { translateReply(any, call("unregistered", "{}", "a")) }.isFailure)
        assertTrue(runCatching { translateReply(JsonObject(any + ("tool_choice" to JsonPrimitive("none"))), read) }.isFailure)
    }
}
