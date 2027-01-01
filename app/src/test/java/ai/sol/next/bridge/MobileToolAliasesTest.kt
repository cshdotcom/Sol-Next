// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class MobileToolAliasesTest {
    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun fn(name: String) = """{"type":"function","name":"$name"}"""
    private fun ns(group: String, vararg names: String) =
        """{"type":"namespace","name":"$group","tools":[${names.joinToString { fn(it) }}]}"""
    private fun request(vararg tools: String) = parse("""{"stream":true,"tools":[${tools.joinToString()}]}""")
    private fun call(name: String, group: String? = null) = buildJsonObject {
        put("type", "function_call")
        put("call_id", "c1")
        put("name", name)
        put("arguments", "{}")
        if (group != null) put("namespace", group)
    }

    @Test fun chatAndNativeFollowTheActualPhoneCatalogAndOtherDeclaredNamespaces() {
        fun names(tools: JsonArray) = tools.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        val phone = SolEmbeddedAgentRuntime.buildMcpToolsList(true, true, true)
        val android = AndroidComputerUsePlugin.rpc(parse("""{"id":1,"method":"tools/list"}"""), true, { false }, null)
        val plugin = parse(checkNotNull(android)).getValue("result").jsonObject.getValue("tools").jsonArray
        for ((group, tools) in mapOf(
            "mcp__sol_bridge" to names(phone),
            "mcp__android_computer_use" to names(plugin),
            "mcp__cua_repl" to listOf("js", "js_reset"),
            "collaboration" to listOf("spawn_agent", "followup_task"),
            "message_user" to listOf("request_user_input_async"),
            "goals" to listOf("get_goal", "update_goal"),
            "mcp__calendar" to listOf("list_events", "read_event"),
        )) {
            for (flat in listOf(false, true)) {
                val req = if (flat) request(*tools.map { fn("${group}__$it") }.toTypedArray())
                    else request(ns(group, *tools.toTypedArray()))
                val catalog = SolEmbeddedAgentRuntime.toolCatalog(req)
                val native = NativeScreenResponse.forStream(req)
                for (leaf in tools) {
                    val full = "${group}__$leaf"
                    for (spelling in listOf(leaf, full)) {
                        val target = SolEmbeddedAgentRuntime.resolveWireTool(catalog, spelling)
                        assertEquals(full, catalog.getValue(full), target)
                        assertEquals(full, if (flat) call(full) else call(leaf, group), native.repair(call(spelling)))
                    }
                }
            }
        }
    }

    @Test fun directFunctionsWinAndMissingOrAmbiguousLeavesNeverSelectAPlugin() {
        val one = ns("mcp__one", "inspect")
        val other = ns("mcp__two", "inspect")
        val item = call("inspect")
        for (req in listOf(request(), request(one, one), request(one, other), request(other, one),
                request(fn("unknown__inspect")), request(fn("mcp__one__nested__inspect")))) {
            assertNull(SolEmbeddedAgentRuntime.resolveWireTool(SolEmbeddedAgentRuntime.toolCatalog(req), "inspect"))
            assertSame(item, NativeScreenResponse.forStream(req).repair(item))
        }
        val direct = request(one, fn("inspect"))
        val catalog = SolEmbeddedAgentRuntime.toolCatalog(direct)
        assertEquals(catalog.getValue("inspect"), SolEmbeddedAgentRuntime.resolveWireTool(catalog, "inspect"))
        assertSame(item, NativeScreenResponse.forStream(direct).repair(item))
        val native = NativeScreenResponse.forStream(request(one, other))
        assertEquals(call("inspect", "mcp__one"), native.repair(call("mcp__one__inspect")))
        val scoped = call("inspect", "mcp__other")
        assertSame(scoped, native.repair(scoped))
    }

    @Test fun reservedShortNamesCannotCrossServersEvenWhenOnlyThePluginIsAvailable() {
        val leaves = listOf("sol_web_search", "sol_device_shell", "sol_vscreen_exec", "observe", "follow", "act",
            "js", "spawn_agent", "request_user_input", "create_goal", "exec_command", "apply_patch", "update_plan")
        val req = request(ns("mcp__other", *leaves.toTypedArray()))
        val catalog = SolEmbeddedAgentRuntime.toolCatalog(req)
        val native = NativeScreenResponse.forStream(req)
        for (leaf in leaves) {
            val item = call(leaf)
            assertNull(leaf, SolEmbeddedAgentRuntime.resolveWireTool(catalog, leaf))
            assertSame(leaf, item, native.repair(item))
            assertEquals("mcp__other", SolEmbeddedAgentRuntime.resolveWireTool(catalog, "mcp__other__$leaf")?.group)
        }
    }

    @Test fun nativeCustomAndNonFunctionDeclarationsBlockConflictsWithoutBeingRewritten() {
        val group = ns("mcp__calendar", "read_event")
        for (name in listOf("read_event", "mcp__calendar__read_event")) {
            val item = call(name)
            for (type in listOf("custom", "web_search")) {
                val other = """{"type":"$type","name":"$name"}"""
                for (req in listOf(request(other, group), request(group, other))) {
                    assertSame(item, NativeScreenResponse.forStream(req).repair(item))
                }
            }
            val custom = JsonObject(item + ("type" to JsonPrimitive("custom_tool_call")))
            assertSame(custom, NativeScreenResponse.forStream(request(group)).repair(custom))
        }
    }

    @Test fun bufferedProvidersRestoreTheSameDeclaredCallBeforeReturningIt() {
        val req = request(ns("mcp__sol_bridge", "sol_termux_status"))
        val chat = parse("""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
            {"type":"function","id":"c1","function":{"name":"sol_termux_status","arguments":"{}"}}
        ]}}]}""")
        ChatCompletionValidation.requireComplete(chat, req)
        val raw = """{"id":"resp_1","status":"completed","output":[${call("sol_termux_status")}]}"""
        val native = checkNotNull(NativeJsonResponse.adapt(Buffer().writeUtf8(raw), req)).readUtf8()
        for (stream in listOf(native, SolEmbeddedAgentRuntime.buildResponsesSseFromChat(chat, req))) {
            val done = stream.lineSequence().filter { it.startsWith("data:") }.map { parse(it.substringAfter("data:")) }
                .single { it["type"] == JsonPrimitive("response.output_item.done") }
            val item = done.getValue("item").jsonObject
            for ((key, value) in call("sol_termux_status", "mcp__sol_bridge")) assertEquals(key, value, item[key])
        }
    }
}
