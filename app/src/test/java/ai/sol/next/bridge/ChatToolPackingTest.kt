// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class ChatToolPackingTest {
    private fun doc(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val request = doc("""{"tools":[{"type":"namespace","name":"phone","tools":[
        {"type":"function","name":"inspect","strict":true,"parameters":{"type":"object","required":["op"],"properties":{"op":{"type":"string","enum":["read"]}},"additionalProperties":false}},
        {"type":"function","name":"status"}]}],"input":"hello"}""")
    private fun chat(req: JsonObject = request) =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "model", "none")
    private val fn = "phone__inspect"
    private val valid = """{"op":"read"}"""
    private val dispatch = "codex_call_tool"
    private fun pack(name: String, raw: String) = buildJsonObject {
        put("name", name); put("arguments_json", raw)
    }.toString()

    @Test fun narrowNegotiationDoesNotReplayAcceptedOrAmbiguousRequests() {
        fun rejection(msg: String) =
            """{"error":{"type":"invalid_request_error","param":"tools","message":"$msg"}}"""
        val hit = rejection("Too many tools. Maximum 1 tools allowed.")
        assertTrue(ChatToolPacking.rejected(400,hit))
        assertTrue(ChatToolPacking.rejected(422,rejection("Invalid 'tools': array too long. Expected an array with maximum length 64.")))
        for (code in listOf(401,403,404,409,429,500,502,503))
            assertFalse(ChatToolPacking.rejected(code,hit))
        for (bad in listOf(hit.replace("too many","already accepted too many",true),
            hit.replace("Too many","Too many tools were executed. Too many"),
            hit.replace("Too many","Too many tokens. Too many"),
            hit.replace("invalid_request_error","quota"), hit.replace("tools\"","messages\""),
            hit.replace("\"param\"", "\"accepted\":true,\"param\""),
            hit.replace("\"error\"", "\"usage\":{},\"error\""),
            hit.replace("\"error\"", "\"sent\":true,\"error\""),
            "Too many tools", hit+hit)) assertFalse(bad, ChatToolPacking.rejected(400,bad))
        assertFalse(ChatToolPacking.canAdjustParameter(rejection("Too many tools. parallel_tool_calls")))
        assertFalse(ChatToolPacking.canAdjustParameter("""{"error":{"accepted":true,"message":"parallel_tool_calls"}}"""))
        assertTrue(ChatToolPacking.canAdjustParameter("""{"error":{"code":"unsupported_parameter","param":"parallel_tool_calls"}}"""))
    }

    @Test fun explicitParameterRejectionsMayMentionAcceptanceUsageOrOutputLimits() {
        for (plain in listOf(
            "stream_options is not accepted by this model",
            "stream_options does not support usage",
            "max_tokens exceeds the limit for output tokens",
            "unsupported stream_options.include_usage",
            "reasoning_content must be passed back",
        )) assertTrue(plain, ChatToolPacking.canAdjustParameter(plain, 400))
        assertTrue(ChatToolPacking.canAdjustParameter(
            """{"error":{"message":"Streaming is not supported for this model."}}""", 400))
        for (status in listOf(400, 422)) {
            val limit = """{"status":$status,"error":{"param":"tools","message":"Too many tools."}}"""
            assertTrue(ChatToolPacking.rejected(status, limit))
            assertFalse(ChatToolPacking.canAdjustParameter(limit, status))
            for ((param, message) in listOf(
                "stream_options" to "stream_options is not accepted by this model",
                "stream_options" to "This model does not support usage",
                "stream_options.include_usage" to "stream_options does not support usage reporting",
                "max_tokens" to "max_tokens exceeds the maximum number of output tokens",
                "max_completion_tokens" to "The maximum is 4096 output tokens",
            )) {
                val raw = """{"status":$status,"error":{"code":"unsupported_parameter","param":"$param","message":"$message"}}"""
                assertTrue(raw, ChatToolPacking.canAdjustParameter(raw, status))
            }
            assertTrue(ChatToolPacking.canAdjustParameter(
                """{"status":$status,"message":"stream_options is not accepted by this model"}""", status))
        }
    }

    @Test fun progressBillingAndAmbiguousFailuresStillPreventParameterRetries() {
        val msg = "stream_options is not accepted by this model"
        val raw = """{"status":400,"error":{"param":"stream_options","message":"$msg"}}"""
        for (bad in listOf(
            raw.replace("400", "422"), raw.replace("400", "\"400\""), raw.replace("400", "200"),
            raw.replace(msg, "stream_options was accepted by this model"),
            raw.replace(msg, "stream_options is not accepted. Request already executed."),
            raw.replace(msg, "stream_options does not support usage. Output received."),
            raw.replace(msg, "stream_options does not support usage. Retry later."),
            raw.replace(msg, "stream_options does not support usage. Service charged."),
            raw.replace(msg, "stream_options does not support usage. Billing unavailable."),
            raw.replace(msg, "stream_options does not support usage. Request sent."),
            raw.replace(msg, "stream_options may have run"),
            """{"error":{"message":"invalid model"},"request_id":"stream_options"}""",
            """{"error":{"message":"Invalid max_tokens. Generated 43 output tokens."}}""",
            raw.replace("\"param\"", "\"usage\":{\"output_tokens\":1},\"param\""),
            raw.replace("\"error\"", "\"usage\":{},\"error\""),
            raw.replace("\"error\"", "\"output\":[],\"error\""),
            raw.replace("\"error\"", "\"accepted\":true,\"error\""),
            raw.replace("\"error\"", "\"sent\":true,\"error\""),
            raw.replace("\"error\"", "\"detail\":{\"usage\":{}},\"error\""),
            raw.replace("\"error\"", "\"status\":400,\"error\""),
            raw.replace("\"param\"", "\"code\":\"billing_error\",\"param\""),
        )) assertFalse(bad, ChatToolPacking.canAdjustParameter(bad, 400))
        val limit = raw.replace("stream_options", "tools").replace("tools is not accepted by this model", "Too many tools")
        assertFalse(ChatToolPacking.rejected(422, limit))
        assertFalse(ChatToolPacking.rejected(400, limit.replace("400", "\"400\"")))
        assertFalse(ChatToolPacking.rejected(400, limit.replace("\"error\"", "\"usage\":{},\"error\"")))
    }

    @Test fun explicitHttpNoRetryHeadersOverrideParameterNegotiation() {
        val req = Request.Builder().url("https://relay.invalid/v1/chat/completions").build()
        for ((key, value) in listOf("Retry-After" to "0", "x-should-retry" to "false")) {
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(400).message("Bad Request").header(key, value).build()
            assertFalse(ResponsesRelayPolicy.canNegotiate(response))
        }
    }

    @Test fun wrapperCannotExecuteTextOrExpandAccess() {
        val packed = checkNotNull(ChatToolPacking.create(chat()))
        assertEquals(1,packed.request.getValue("tools").jsonArray.size)
        assertEquals(fn to valid,packed.unwrap(dispatch,pack(fn,valid)))
        for (args in listOf(pack("inspect",valid),pack("other",valid),pack(dispatch,valid),
            pack(fn,"{}"),pack(fn,"[]"),pack(fn,"""{"op":"delete","extra":1}"""),
            pack(fn,"""{"op":"read","op":"read"}"""),pack(fn,"""{"op":"read","extra":true}"""),
            """{"name":"phone__inspect","name":"phone__status","arguments_json":"{}"}""")) {
            assertTrue(runCatching { packed.unwrap(dispatch,args) }.isFailure)
        }
        assertTrue(runCatching { packed.unwrap(fn,valid) }.isFailure)
        val plain = doc("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":${JsonPrimitive(pack(fn,valid))}}}]}""")
        assertEquals(plain,packed.restore(plain))
        val forced = JsonObject(request + doc("""{"tool_choice":{"type":"function","namespace":"phone","name":"inspect"}}"""))
        val selected = checkNotNull(ChatToolPacking.create(chat(forced)))
        assertTrue(runCatching { selected.unwrap(dispatch,pack("phone__status","{}")) }.isFailure)
        assertEquals(JsonPrimitive("required"),selected.request["tool_choice"])
        assertNull(ChatToolPacking.create(chat(JsonObject(request+("tool_choice" to JsonPrimitive("none"))))))
    }

    @Test fun preservesIdsAndExactResultHistoryInBothDirections() {
        val packed = checkNotNull(ChatToolPacking.create(chat()))
        val reply = doc("""{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant",
            "tool_calls":[{"id":"call1","type":"function","function":{"name":"$dispatch","arguments":${JsonPrimitive(pack(fn,valid))}}}]}}]}""")
        val restored = packed.restore(reply)
        ChatCompletionValidation.requireComplete(restored,request)
        val result = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(restored,request)
        assertTrue("\"namespace\":\"phone\"" in result && "\"call_id\":\"call1\"" in result)
        assertFalse(dispatch in result)
        val req = JsonObject(request + doc("""{"input":[{"role":"user","content":"inspect"},
            {"type":"function_call","namespace":"phone","name":"inspect","call_id":"call1","arguments":${JsonPrimitive(valid)}},
            {"type":"function_call_output","call_id":"call1","output":"receipt-1"}]}"""))
        val msgs = checkNotNull(ChatToolPacking.create(chat(req))).request.getValue("messages").jsonArray
        assertEquals(JsonPrimitive("receipt-1"),msgs.last().jsonObject["content"])
        assertEquals(JsonPrimitive("call1"),msgs.last().jsonObject["tool_call_id"])
        val f = msgs[msgs.size-2].jsonObject.getValue("tool_calls").jsonArray.single().jsonObject.getValue("function").jsonObject
        assertEquals(JsonPrimitive(dispatch),f["name"])
        assertEquals(JsonPrimitive(pack(fn,valid)),f["arguments"])
    }
}
