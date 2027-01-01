// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ComputerUseTransportTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val request = obj("""{"stream":true,"store":false,"input":"inspect","tools":[
        {"type":"namespace","name":"mcp__sol_bridge","tools":[
        {"type":"function","name":"sol_vscreen_share"},{"type":"function","name":"computer"}]}]}""")
    private val call = """{"type":"computer_call","call_id":"c1","status":"completed","actions":[{"type":"screenshot"}]}"""
    private fun event(item: String) =
        """data: {"type":"response.completed","response":{"id":"r1","status":"completed","output":[$item]}}""" + "\n\n"
    private val done = event("""{"type":"message","content":[]}""")
    private val image = "data:image/jpeg;base64,/9j/2Q=="
    private val sent = mutableListOf<JsonObject>()
    private var actions = 0
    private fun exchange(
        vararg responses: Pair<Int,String>,
        model: String = "gpt-test",
        strict: Boolean = false,
        input: JsonObject = request,
        protocol: String = "openai_responses",
        current: () -> Boolean = { true },
    ): String {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://example.invalid/v1", "", model, protocol)
        val out = ByteArrayOutputStream()
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        assertTrue(session.forward(input, route, out, false, nativeComputerCall = {
            assertEquals("screenshot", it.single().jsonObject["type"]!!.jsonPrimitive.content)
            actions++
            image
        }, shareCurrent = current, strictComputer = strict) { http ->
            val (status, body) = responses[sent.size]
            sent += obj(Buffer().also { http.body!!.writeTo(it) }.readUtf8())
            Response.Builder().request(http).protocol(Protocol.HTTP_1_1).code(status)
                .message("test").header("Content-Type", if (status == 200) "text/event-stream" else "application/json")
                .body(body.toResponseBody()).build()
        })
        return out.toString("UTF-8")
    }

    @Test fun disabledOrPinnedToolCannotTriggerTheLocalComputerCallback() {
        val pinned = """{"type":"function","name":"status"}"""
        val tools = JsonArray(request.getValue("tools").jsonArray + obj(pinned))
        for (choice in listOf(JsonPrimitive("none"), obj(pinned))) {
            sent.clear()
            val input = JsonObject(request + mapOf("tools" to tools, "tool_choice" to choice))
            exchange(200 to event(call), 200 to done, input = input)
            assertEquals(0, actions)
            assertEquals(tools, sent.single()["tools"])
        }
    }

    @Test fun nativeScreenTurnDoesNotReintroduceRemovedMcpFunctions() {
        val stale = """{"type":"function_call","name":"sol_vscreen_share","call_id":"old","arguments":"{}"}"""
        val wire = exchange(200 to event(stale))
        assertFalse(wire.contains("sol_vscreen_share"))
        assertTrue(wire.contains("response.failed"))
        assertEquals(0, actions)
        assertEquals(1, sent.size)
    }

    @Test fun strictRejectionCannotFallBackToMcp() {
        val wire = exchange(400 to "unsupported tool computer", strict = true)
        assertTrue(wire.startsWith("HTTP/1.1 400"))
        assertEquals(0, actions)
        assertEquals(1, sent.size)
    }

    @Test fun missingRelayPathAfterComputerInputDoesNotReplayTheOperation() {
        val reject = """{"error":{"code":"unsupported_endpoint","message":"Responses API is not supported"}}"""
        val wire = exchange(200 to event(call), 502 to reject, protocol = "newapi")
        assertTrue(wire.contains("未自动重试"))
        assertEquals(1, actions)
        assertEquals(2, sent.size)
    }

    @Test fun strictComputerDoesNotNegotiateChatOnRelayFailure() {
        val wire = exchange(500 to """{"error":{"code":"unsupported_endpoint"}}""", protocol = "newapi", strict = true)
        assertTrue(wire.startsWith("HTTP/1.1 500"))
        assertEquals(0, actions)
        assertEquals(1, sent.size)
    }

    @Test fun strictNeverAcceptsTextInsteadOfFirstScreenshot() {
        assertTrue(exchange(200 to done, strict = true).startsWith("HTTP/1.1 400"))
        assertEquals(0, actions)
    }

    @Test fun strictRequiresRealComputerFirstAndContinuesWithImage() {
        assertTrue(exchange(200 to event(call), 200 to done, strict = true).endsWith(done))
        assertEquals("required", sent.first()["tool_choice"]!!.jsonPrimitive.content)
        assertEquals("auto", sent.last()["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(1, actions)
        assertTrue(sent.last().toString().contains("computer_call_output"))
    }

    @Test fun consumesIntermediateCallAndOnlySendsFinalEventToCli() {
        val wire = exchange(200 to event(call), 200 to done)
        assertTrue(wire.endsWith(done))
        assertFalse(wire.contains("computer_call"))
        assertEquals(1, actions)
        assertEquals(2, sent.size)
        assertEquals(obj("""{"type":"computer"}"""), sent.first()["tools"]!!.jsonArray.single())
        val result = sent.last()["input"]!!.jsonArray.last().jsonObject
        assertEquals(JsonPrimitive("c1"), result["call_id"])
        assertEquals(JsonPrimitive(image), result["output"]!!.jsonObject["image_url"])
    }

    @Test fun deepSeekDoesNotLoseTheFunctionAdapter() {
        assertTrue(exchange(200 to done, model = "deepseek-flash").endsWith(done))
        assertEquals(request["tools"], sent.single()["tools"])
    }

    @Test fun explicitRejectionBeforeActionRestoresTheOriginalTools() {
        assertTrue(exchange(400 to "unsupported tool computer", 200 to done).endsWith(done))
        assertEquals(request["tools"], sent.last()["tools"])
        assertEquals(0, actions)
    }

    @Test fun stoppedShareNeverSendsAnotherScreenshot() {
        val wire = exchange(200 to event(call), current = { actions == 0 })
        assertEquals(1, actions)
        assertEquals(1, sent.size)
        assertTrue(wire.startsWith("HTTP/1.1 400"))
    }

    @Test fun routeChangeWhileReceivingComputerCallPreventsActionAndContinuation() {
        val wire = exchange(200 to event(call), current = { sent.isEmpty() })
        assertEquals(0, actions)
        assertEquals(1, sent.size)
        assertTrue(wire.startsWith("HTTP/1.1 400"))
    }

    @Test fun duplicateCallIsNotDispatchedAgain() {
        assertTrue(exchange(200 to event(call), 200 to event(call)).startsWith("HTTP/1.1 400"))
        assertEquals(1, actions)
        assertEquals(2, sent.size)
    }

    @Test fun noFallbackOrRetryAfterInput() {
        val wire = exchange(200 to event(call), 422 to "unsupported computer")
        assertEquals(1, actions)
        assertEquals(2, sent.size)
        assertTrue(wire.startsWith("HTTP/1.1 400"))
    }

    @Test fun pendingApprovalStopsBeforeInput() {
        val pending = call.dropLast(1) + ""","pending_safety_checks":[{"id":"s"}]}"""
        assertTrue(exchange(200 to event(pending)).contains("人工确认"))
        assertEquals(0, actions)
    }

    private fun rpc(name: String, args: String, images: Boolean = true, thread: String = "abc"): JsonObject {
        val raw = """{"id":1,"method":"tools/call","params":{"name":"$name","arguments":$args,
            "_meta":{"threadId":"$thread","sessionId":"sess","callId":"c","x-codex-turn-metadata":
            {"thread_id":"abc","session_id":"sess","turn_id":"turn"}}}}"""
        val body = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(raw, Json, null,
            computerUse = { id, params ->
                assertEquals("abc", id)
                actions++
                params
            }, sharedScreenImage = images) { _,_,_,_ -> error("unexpected generic dispatch") }
        return obj(body!!).getValue("result").jsonObject
    }

    @Test fun mcpRequiresTrustedThreadAndImageRouteForComputerActions() {
        val args = """{"actions":[{"type":"screenshot"}]}"""
        assertEquals(JsonPrimitive("computer"), rpc("computer", args)["op"])
        assertEquals(JsonPrimitive(true), rpc("computer", args, images = false)["isError"])
        assertEquals(JsonPrimitive(true), rpc("computer", args, thread = "other")["isError"])
        assertEquals(JsonPrimitive(true), rpc("sol_vscreen_share", """{"op":"computer"}""")["isError"])
        assertEquals(JsonPrimitive("observe"), rpc("sol_vscreen_share", """{"op":"observe"}""", false)["op"])
        assertEquals(2, actions)
    }

    @Test fun metadataMustIdentifyOnlyOneChat() {
        fun thread(header: String?, body: String = "{}") =
            SolEmbeddedAgentRuntime.codexThreadIdFromResponsesMetadata(header, obj(body))
        val body = """{"client_metadata":{"x-codex-turn-metadata":"{\"thread_id\":\"abc\"}"}}"""
        val header = """{"thread_id":"abc"}"""
        assertEquals("abc", thread(header, body))
        assertEquals("abc", thread(null, body))
        assertEquals("abc", thread(header))
        assertNull(thread("""{"thread_id":"other"}""", body))
        assertNull(thread("""{"threadId":"abc","thread_id":"other"}"""))
        assertNull(thread("""{"thread_id":" abc"}""", body))
        assertNull(thread("malformed", body))
        assertNull(thread(null, """{"input":"thread_id=abc"}"""))
    }

    @Test fun unqualifiedForeignComputerFunctionDoesNotGetReplaced() {
        val conflicting = JsonObject(request + ("tools" to JsonArray(
            request.getValue("tools").jsonArray + obj("""{"type":"function","name":"computer"}""")
        )))
        assertNull(NativeComputerUseProtocol.requestWithComputer(conflicting))
    }

    @Test fun toolsListKeepsScreenControlOutOfStepOnlyAndTextOnlyRoutes() {
        fun list(images: Boolean, pinned: Boolean): Set<String> {
            val raw = """{"id":1,"method":"tools/list"}"""
            val result = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(raw, Json, null,
                computerUse = { _, _ -> error("list only") }, sharedScreenImage = images,
                stepOnly = pinned) { _,_,_,_ -> error("unexpected generic dispatch") }
            return obj(result!!).getValue("result").jsonObject.getValue("tools").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
        }
        assertTrue("computer" in list(true, false))
        assertTrue("sol_vscreen_share" in list(false, false))
        assertFalse("computer" in list(false, false))
        assertEquals(setOf(MobileScreenSteps.TOOL), list(true, true))
    }
}
