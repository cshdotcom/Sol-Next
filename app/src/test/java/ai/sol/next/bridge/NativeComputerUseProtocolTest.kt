// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeComputerUseProtocolTest {
    private val protocol = NativeComputerUseProtocol
    private val tool = """{"type":"function","name":"mcp__sol_bridge__sol_vscreen_share"}"""
    private val screenshot = """{"type":"screenshot"}"""
    private val call = """{"type":"computer_call","status":"completed","call_id":"call1","actions":[$screenshot]}"""
    private val image = "data:image/jpeg;base64,/9j/2Q=="
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun completed(items: String, status: String = "completed", id: String = "\"r1\"") =
        requireNotNull(protocol.completed((
            "data: {\"type\":\"response.created\"}\r\n\r\n" +
            "event: response.completed\r\ndata: {\"type\":\"response.completed\",\r\n" +
            "data: \"response\":{\"status\":\"$status\",\"id\":$id,\"output\":[$items]}}\r\n\r\n" +
            "data: [DONE]\r\n\r\n"
        ).toByteArray()))

    @Test fun strictFirstTurnRetainsContextAndAllowsOnlyTheBuiltInComputer() {
        val context = obj("""{"model":"vision","input":[{"role":"user","content":"inspect"}],
            "instructions":"preserve me","safety_identifier":"caller","previous_response_id":"prior",
            "reasoning":{"effort":"low"},"store":false,"stream":false,"parallel_tool_calls":true}""")
        val mixed = obj("""{"tools":[$tool,{"type":"web_search"},{"type":"function","name":"computer"},
            {"type":"namespace","name":"mcp__cua_repl","tools":[{"type":"function","name":"js"}]}]}""")
        for (request in listOf(context, JsonObject(context + mixed))) {
            val strict = requireNotNull(protocol.strictRequest(request))
            for ((key, value) in context) {
                if (key !in setOf("instructions", "parallel_tool_calls")) assertEquals(value, strict[key])
            }
            val instructions = strict.getValue("instructions").jsonPrimitive.content
            assertTrue(instructions.startsWith("preserve me"))
            assertTrue(instructions.contains("screenshot"))
            assertTrue(instructions.contains("file links"))
            assertEquals(JsonPrimitive(false), strict["parallel_tool_calls"])
            assertEquals(JsonPrimitive("required"), strict["tool_choice"])
            assertEquals(obj("""{"type":"computer"}"""), strict.getValue("tools").jsonArray.single())
            val next = protocol.continuation(strict, completed(call), listOf("call1" to image))
            assertEquals(JsonPrimitive("auto"), next["tool_choice"])
            assertEquals(JsonPrimitive(false), next["stream"])
            assertEquals(strict["tools"], next["tools"])
            assertEquals(strict["instructions"], next["instructions"])
            assertEquals(strict["safety_identifier"], next["safety_identifier"])
        }
    }

    @Test fun strictModeNeverOverridesPinnedFunctionsOrForbiddenTools() {
        for (choice in listOf("\"none\"", "\"$android\"", tool, function("computer"),
            """{"type":"allowed_tools","tools":[$tool]}""",
            """{"type":"computer","name":"other"}""", """{"type":"web_search"}""")) {
            assertNull(protocol.strictRequest(obj("""{"tool_choice":$choice}""")))
        }
        assertNull(protocol.strictRequest(obj("""{"instructions":["do not discard"]}""")))
        for (choice in listOf("\"auto\"", "\"required\"", """{"type":"computer"}""")) {
            val request = obj("""{"store":true,"stream":true,"input":"inspect","tool_choice":$choice}""")
            val strict = requireNotNull(protocol.strictRequest(request))
            val next = protocol.continuation(strict, completed(call), listOf("call1" to image))
            assertEquals(JsonPrimitive("auto"), next["tool_choice"])
            assertEquals(JsonPrimitive(true), next["stream"])
            assertEquals(JsonPrimitive("r1"), next["previous_response_id"])
        }
    }

    private fun response(items: String = call) =
        """{"id":"r","object":"response","status":"completed","error":null,"output":[$items]}"""
    private fun event(body: String) = """{"type":"response.completed","response":$body}"""
    private fun strictCompleted(raw: String) = protocol.completed(raw.toByteArray(), strict = true)

    @Test fun completeJsonAndSseSupportTheSameNativeCallAndTerminalMessage() {
        val body = response()
        val done = event(body)
        val expected = completed(call, id = "\"r\"")
        for (raw in listOf(body, "\uFEFF \r\n$body", done, "data: $done\n\n",
            "event: response.completed\r\ndata: $done\r\n\r\ndata: [DONE]\r\n\r\n: keep-alive\r\n\r\n")) {
            assertEquals(expected, strictCompleted(raw))
            assertEquals(expected, protocol.completed(raw.toByteArray()))
        }
        val final = requireNotNull(strictCompleted(response("""{"type":"message","role":"assistant"}""")))
        assertFalse(final.invalidComputerCall)
        assertTrue(final.calls.isEmpty())
        val pending = response(call.dropLast(1) + ""","pending_safety_checks":[{"id":"manual"}]}""")
        assertTrue(requireNotNull(strictCompleted(pending)).requiresSafetyApproval)
        assertTrue(requireNotNull(strictCompleted(pending)).calls.isEmpty())
    }

    @Test fun missingOrContradictoryCompletionCannotBeExecuted() {
        val ok = response()
        val action = "data: ${event(ok)}\n\n"
        val done = "data: [DONE]\n\n"
        val fail = "data: {\"type\":\"response.failed\"}\n\n"
        for (body in listOf(
            ok.replaceFirst("\"completed\"", "\"in_progress\""),
            ok.replaceFirst("\"status\":\"completed\",", ""),
            ok.replace("\"error\":null", "\"error\":{}"),
            ok.replace("\"error\":null", "\"incomplete_details\":{}"),
            ok.replace("\"response\"", "\"chat.completion\""),
            response("""{"type":"function_call","name":"foreign"}"""),
            response(call.replace(screenshot, "null")),
            response(call.replace(screenshot, "{}")),
            response(call.replace("\"call1\"", "1")),
            response("$call,$call"),
        )) {
            for (raw in listOf(body, "data: ${event(body)}\n\n")) {
                val parsed = strictCompleted(raw)
                assertTrue(parsed == null || parsed.invalidComputerCall && parsed.calls.isEmpty())
            }
        }
        for (raw in listOf(action + fail, fail + action, action + action, action + done + fail,
            action + done + action, done + action, action + "event: response.incomplete\n\n",
            "event: response.failed\n$action", "event: response.failed\nevent: response.completed\n$action",
            "data: broken\n\n$action", action + "data: {bad\n\n", ok + ok)) {
            val parsed = strictCompleted(raw)
            assertTrue(parsed == null || parsed.invalidComputerCall && parsed.calls.isEmpty())
        }
    }

    @Test fun onlyReplacesSharedBridgeToolsAndKeepsOtherNamespaces() {
        val other = """{"type":"namespace","name":"other","tools":[{"name":"computer"}]}"""
        val group = """{"type":"namespace","name":"mcp__sol_bridge","tools":[{"name":"sol_vscreen_share"},{"name":"computer"},{"name":"keep"}]}"""
        val raw = obj("""{"tools":[$other,$group,{"type":"computer"}],"instructions":"existing"}""")
        val converted = requireNotNull(protocol.requestWithComputer(raw))
        val tools = converted.getValue("tools").jsonArray
        assertEquals(3, tools.size)
        assertEquals(obj(other), tools[0])
        assertEquals(obj("""{"name":"keep"}"""), tools[1].jsonObject.getValue("tools").jsonArray.single())
        assertEquals(obj("""{"type":"computer"}"""), tools.last())
        assertEquals(JsonPrimitive(false), converted["parallel_tool_calls"])
        assertTrue(converted.getValue("instructions").jsonPrimitive.content.startsWith("existing"))
        assertNull(protocol.requestWithComputer(converted))
        assertTrue(raw.toString().contains("sol_vscreen_share"))
    }

    @Test fun flatToolAndPinnedFunctionChoices() {
        val raw = obj("""{"tools":[$tool,{"type":"function","name":"mcp__sol_bridge__computer"}]}""")
        val converted = requireNotNull(protocol.requestWithComputer(raw))
        assertEquals(obj("""{"type":"computer"}"""), converted.getValue("tools").jsonArray.single())
        assertNull(protocol.requestWithComputer(obj("""{"tools":[$tool],"tool_choice":$tool}""")))
        assertNull(protocol.requestWithComputer(obj("""{"tools":[$tool],"tool_choice":{"type":"allowed_tools","tools":[$tool]}}""")))
        assertNull(protocol.requestWithComputer(obj("""{"tools":[{"type":"function","name":"computer"}]}""")))
    }

    private val android = "mcp__android_computer_use"
    private fun function(name: String) = """{"type":"function","name":"$name"}"""
    private fun namespace(group: String, vararg names: String) =
        """{"type":"namespace","name":"$group","tools":[${names.joinToString { function(it) }}]}"""

    @Test fun nativeReplacementKeepsDedicatedStatusAndStopAndForeignFunctions() {
        val legacy = namespace("mcp__sol_bridge", "sol_vscreen_share", "computer", "keep")
        val foreign = namespace("mcp__other", "computer", "status")
        val group = namespace(android, "status", "computer", "stop")
        val raw = obj("""{"tools":[$legacy,$group,$foreign]}""")
        val updated = requireNotNull(protocol.requestWithComputer(raw))
        assertEquals(listOf(
            obj(namespace("mcp__sol_bridge", "keep")),
            obj(namespace(android, "status", "stop")),
            obj(foreign),
            obj("""{"type":"computer"}"""),
        ), updated.getValue("tools").jsonArray.toList())
        assertNull(protocol.requestWithComputer(updated))
    }

    @Test fun dedicatedComputerWithoutLegacyToolsSupportsFlatAndGroupedDeclarations() {
        val group = namespace(android, "computer")
        val flat = function("${android}__computer")
        val status = function("${android}__status")
        val stop = function("${android}__stop")
        for (declaration in listOf(group, flat)) {
            val raw = obj("""{"tools":[$status,$declaration,$stop],"tool_choice":"auto"}""")
            val updated = requireNotNull(protocol.requestWithComputer(raw))
            assertEquals(listOf(obj(status), obj(stop), obj("""{"type":"computer"}""")),
                updated.getValue("tools").jsonArray.toList())
            assertEquals(raw["tool_choice"], updated["tool_choice"])
            for (choice in listOf(
                status, JsonPrimitive("none").toString(), flat, JsonPrimitive("${android}__computer").toString(), function("computer"),
                """{"type":"function","namespace":"$android","name":"computer"}""",
                """{"type":"function","function":{"name":"${android}__computer"}}""",
                """{"type":"allowed_tools","tools":[$flat]}""",
            )) assertNull(protocol.requestWithComputer(obj("""{"tools":[$declaration],"tool_choice":$choice}""")))
        }
    }

    @Test fun declarationsWithoutAndroidControlCannotEnableNativeActions() {
        for (tools in listOf(
            namespace(android, "status", "stop", "sol_vscreen_share"),
            namespace("unrelated", "computer"),
            function("mcp__other__computer"),
            namespace(android, "computer").replace("function", "custom"),
            namespace(android, "computer") + "," + function("computer"),
        )) assertNull(protocol.requestWithComputer(obj("""{"tools":[$tools]}""")))
    }

    @Test fun neverExecutesMixedOrUnconfirmedCalls() {
        val pending = completed(call.dropLast(1) + ""","pending_safety_checks":[{"id":"s"}]}""")
        assertTrue(pending.requiresSafetyApproval)
        assertTrue(pending.calls.isEmpty())
        val mixed = """{"type":"function_call","name":"another"}"""
        for (invalid in listOf(
            completed("$mixed,$call"), completed("$call,$mixed"), completed("$call,$call"),
            completed(call, status = "incomplete"), completed(call, id = "13"),
            completed(call.replace("completed", "in_progress")),
            completed(call.replace("\"call1\"", "42")),
            completed(call.replace(screenshot, "")),
            completed(call.replace(screenshot, List(5) { screenshot }.joinToString())),
            completed(call.dropLast(1) + ""","pending_safety_checks":{}}"""),
        )) {
            assertTrue(invalid.invalidComputerCall)
            assertTrue(invalid.calls.isEmpty())
        }
        assertTrue(completed(mixed).calls.isEmpty())
        assertFalse(completed(mixed).invalidComputerCall)
        assertNull(protocol.completed("data: {\"type\":\"response.output_item.done\",\"item\":$call}\n\n".toByteArray()))
    }

    @Test fun incompleteConflictingOrMalformedStreamsCannotTriggerAnAction() {
        val done = """data: {"type":"response.completed","response":{"id":"r","output":[$call]}}""" + "\n\n"
        val failure = "data: {\"type\":\"response.failed\"}\n\n"
        assertNull(protocol.completed((failure + done).toByteArray()))
        assertNull(protocol.completed((done + failure).toByteArray()))
        assertNull(protocol.completed(("data: [DONE]\n\n" + done).toByteArray()))
        assertTrue(requireNotNull(protocol.completed((done + done).toByteArray())).invalidComputerCall)
        assertTrue(requireNotNull(protocol.completed(("event: error\n" + done).toByteArray())).invalidComputerCall)
        assertEquals("call1", protocol.completed(("\uFEFF" + done).toByteArray())?.calls?.single()?.callId)
    }

    @Test fun explicitUnsupportedToolErrorsMayDowngradeBeforeDispatch() {
        val body = """{"error":{"message":"Invalid value: 'computer'. Supported values are: 'function'."}}""".toByteArray()
        assertTrue(protocol.rejectedComputerTool(400, body))
        assertTrue(protocol.rejectedComputerTool(422, "Unsupported tool: computer".toByteArray()))
        assertFalse(protocol.rejectedComputerTool(400, "Unknown field: reasoning".toByteArray()))
        assertFalse(protocol.rejectedComputerTool(403, body))
        assertFalse(protocol.rejectedComputerTool(500, body))
    }

    @Test fun statelessContinuationsKeepPriorImagesAndAllReasoningAcrossTurns() {
        val reasoning = """{"type":"reasoning","encrypted_content":"opaque","summary":[]}"""
        val first = completed("$reasoning,$call")
        val secondCall = call.replace("call1", "call2")
        val second = completed(secondCall, id = "\"r2\"")
        val request = obj("""{"store":false,"input":"inspect","tools":[{"type":"computer"}]}""")
        val one = protocol.continuation(request, first, listOf("call1" to image))
        val two = protocol.continuation(one, second, listOf("call2" to image))
        assertFalse(two.containsKey("previous_response_id"))
        assertEquals(request["tools"], two["tools"])
        assertEquals(JsonPrimitive(false), two["store"])
        assertEquals(JsonPrimitive(true), two["stream"])
        val input = two.getValue("input").jsonArray
        assertEquals(6, input.size)
        assertEquals(obj("""{"role":"user","content":"inspect"}"""), input[0])
        assertEquals(obj(reasoning), input[1])
        assertEquals(obj(call), input[2])
        assertEquals(obj(secondCall), input[4])
        for ((index, id) in listOf(3 to "call1", 5 to "call2")) {
            val result = input[index].jsonObject
            assertEquals(JsonPrimitive("computer_call_output"), result["type"])
            assertEquals(JsonPrimitive(id), result["call_id"])
            assertEquals(obj("""{"type":"computer_screenshot","image_url":"$image","detail":"original"}"""), result["output"])
        }
    }

    @Test fun storedContinuationUsesNewResponseIdAndRequiresMatchingOutput() {
        val completed = completed(call.dropLast(1) + ""","pending_safety_checks":[]}""")
        val request = obj("""{"store":true,"conversation":"conversation1","input":"inspect"}""")
        val next = protocol.continuation(request, completed, listOf("call1" to image))
        assertEquals(JsonPrimitive("r1"), next["previous_response_id"])
        assertFalse(next.containsKey("conversation"))
        assertEquals(1, next.getValue("input").jsonArray.size)
        assertThrows(IllegalArgumentException::class.java) {
            protocol.continuation(request, completed, listOf("other" to image))
        }
    }
}
