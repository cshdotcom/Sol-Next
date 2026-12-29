// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AndroidCuaPluginTest {
    private val plugin = AndroidCuaPlugin
    private val meta = """{"threadId":"t","sessionId":"s","callId":"call","plugin_id":"${AndroidComputerUsePlugin.ID}",
        "x-codex-turn-metadata":{"thread_id":"t","session_id":"s","turn_id":"turn","model":"vision"}}"""
    private val code = """{"code":"await cua.getState()"}"""
    private val received = mutableListOf<JsonObject>()
    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val reply = parse("""{"isError":false,"content":[{"type":"image","mimeType":"image/jpeg","data":"jpeg"}]}""")
    private fun request(method: String, params: String = "{}") =
        parse("""{"jsonrpc":"2.0","id":5,"method":"$method","params":$params}""")

    private fun rpc(method: String, params: String = "{}", images: Boolean = true): JsonObject {
        val raw = plugin.rpc(request(method, params), images, { it == "t" }) { thread, args ->
            assertEquals("t", thread)
            received.add(args)
            reply
        }
        val response = parse(raw!!)
        assertEquals(JsonPrimitive(5), response["id"])
        return response.getValue("result").jsonObject
    }

    private fun call(name: String, args: String = "{}", metadata: String = meta, images: Boolean = true) =
        rpc("tools/call", """{"name":"$name","arguments":$args,"_meta":$metadata}""", images)

    @Test fun discoveryOnlyExposesTwoClosedSchemasOnImageRoutes() {
        assertEquals("cua_repl", plugin.SERVER)
        assertEquals("/mcp/cua-repl", plugin.PATH)
        assertEquals(JsonPrimitive(plugin.SERVER), rpc("initialize")["serverInfo"]!!.jsonObject["name"])
        assertTrue(rpc("tools/list", images = false).getValue("tools").jsonArray.isEmpty())
        val tools = rpc("tools/list").getValue("tools").jsonArray.associate {
            it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject.getValue("inputSchema").jsonObject
        }
        assertEquals(setOf("js", "js_reset"), tools.keys)
        assertTrue(tools.values.all { it["additionalProperties"] == JsonPrimitive(false) })
        val js = tools.getValue("js")
        assertEquals(setOf("code", "timeout_ms", "title"), js.getValue("properties").jsonObject.keys)
        assertEquals(JsonArray(listOf(JsonPrimitive("code"))), js["required"])
        assertTrue(tools.getValue("js_reset").getValue("properties").jsonObject.isEmpty())
        assertNull(plugin.rpc(request("notifications/initialized"), true, { true }, null))
        assertNull(plugin.rpc(parse("""{"method":"tools/call"}"""), true, { true }, null))
        assertEquals(JsonPrimitive(-32601), parse(plugin.rpc(request("shell"), true, { true }, null)!!)
            .getValue("error").jsonObject["code"])
        assertTrue(received.isEmpty())
    }

    @Test fun authorizedSandboxGetsOnlyValidatedOperationsAndCappedTimeout() {
        assertEquals(reply, call("js", code))
        assertEquals(reply, call("js", """{"code":"nodeRepl.write(1)","title":"Checking","timeout_ms":1}"""))
        assertEquals(reply, call("js", """{"code":"await cua.getState()","timeout_ms":300000}"""))
        assertEquals(reply, call("js_reset"))
        assertEquals(reply, rpc("tools/call", """{"name":"js_reset","_meta":$meta}"""))
        val normal = parse("""{"op":"js","code":"await cua.getState()","timeout_ms":15000}""")
        val short = parse("""{"op":"js","code":"nodeRepl.write(1)","timeout_ms":1}""")
        val reset = parse("""{"op":"js_reset"}""")
        assertEquals(listOf(normal, short, normal, reset, reset), received)
    }

    @Test fun requiresAnAuthorizedVisionTurnForBothScriptAndReset() {
        val wrongThread = meta.replace("\"t\"", "\"other\"")
        val invalid = listOf("{}", wrongThread,
            meta.replace(AndroidComputerUsePlugin.ID, "other"),
            meta.replace("\"thread_id\":\"t\"", "\"thread_id\":\"different\""),
            meta.replace("\"session_id\":\"s\"", "\"session_id\":\"different\""),
            meta.replace("\"vision\"", "null"))
        for ((name, args) in listOf("js" to code, "js_reset" to "{}")) {
            for (metadata in invalid) assertEquals(JsonPrimitive(true), call(name, args, metadata)["isError"])
            assertEquals(JsonPrimitive(true), call(name, args, images = false)["isError"])
            val req = request("tools/call", """{"name":"$name","arguments":$args,"_meta":$meta}""")
            val missing = parse(plugin.rpc(req, true, { true }, null)!!)
            assertEquals(JsonPrimitive(true), missing.getValue("result").jsonObject["isError"])
        }
        assertTrue(received.isEmpty())
    }

    @Test fun rejectsMalformedExtraAndOversizedArgumentsBeforeExecution() {
        val invalid = listOf("null", "[]", "{}", """{"code":" "}""", """{"code":42}""",
            """{"code":"x","op":"stop"}""", """{"code":"x","title":false}""",
            """{"code":"x","title":"${"x".repeat(257)}"}""",
            """{"code":"${"x".repeat(16385)}"}""", """{"code":"${"屏".repeat(6000)}"}""")
        for (args in invalid) assertEquals(JsonPrimitive(true), call("js", args)["isError"])
        for (bad in listOf("0", "-1", "1.5", "false", "null", "\"15\"", "[]")) {
            assertEquals(JsonPrimitive(true), call("js", """{"code":"x","timeout_ms":$bad}""")["isError"])
        }
        assertEquals(JsonPrimitive(true), call("js_reset", code)["isError"])
        assertEquals(JsonPrimitive(true), call("computer", code)["isError"])
        assertEquals(JsonPrimitive(true), rpc("tools/call",
            """{"name":"js","arguments":$code,"_meta":$meta,"op":"shell"}""")["isError"])
        assertTrue(received.isEmpty())
        assertEquals(reply, call("js", """{"code":"${"x".repeat(16384)}"}"""))
    }
}
