// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidComputerUsePluginTest {
    @get:Rule val temp = TemporaryFolder()
    private val plugin = AndroidComputerUsePlugin
    private val meta = """{"threadId":"t","sessionId":"s","callId":"call","plugin_id":"${plugin.ID}",
        "x-codex-turn-metadata":{"thread_id":"t","session_id":"s","turn_id":"turn","model":"gpt-5.4"}}"""
    private val screenshot = """{"actions":[{"type":"screenshot"}]}"""
    private val node = """{"observation_id":"obs-1","actions":[{"type":"click_node","node_id":7}]}"""
    private val received = mutableListOf<JsonObject>()
    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun rpc(method: String, params: String = "{}", images: Boolean = true): JsonObject {
        val req = parse("""{"jsonrpc":"2.0","id":4,"method":"$method","params":$params}""")
        return parse(plugin.rpc(req, images, { it == "t" }) { thread, args ->
            assertEquals("t", thread)
            received.add(args)
            if (args["include_image"] == JsonPrimitive(false)) {
                // Extra blocks must not leak onto the text-only interface.
                parse("""{"isError":false,"content":[{"type":"text","text":"observation_id=obs-1\n#7"},
                    {"type":"image","mimeType":"image/jpeg","data":"fixture-image"}],"structuredContent":{"image":"fixture-image"}}""")
            } else parse("""{"isError":false,"content":[{"type":"image","mimeType":"image/jpeg","data":"jpeg"}]}""")
        }!!).getValue("result").jsonObject
    }
    private fun call(name: String, args: String = "{}", metadata: String = meta, images: Boolean = true) =
        rpc("tools/call", """{"_meta":$metadata,"name":"$name","arguments":$args}""", images)

    @Test fun watchIsScopedBoundedAndTextByDefaultEvenOnVisionRoutes() {
        val valid = """{"mode":"ui","timeout_ms":6500}"""
        call("watch", valid, metadata = meta.replace("\"t\"", "\"wrong\""))
        call("watch", """{"include_image":true}""", images = false)
        call("watch", """{"mode":"motion"}""")
        call("watch", """{"mode":"motion","include_image":false}""")
        call("watch", """{"mode":"motion","include_image":true}""", images = false)
        for (bad in listOf("""{"timeout_ms":10001}""", """{"timeout_ms":1}""", """{"mode":"ocr"}""",
            """{"timeout_ms":"1000"}""", """{"include_image":"false"}""", """{"op":"act"}""", """{"actions":[]}""")) {
            assertEquals(JsonPrimitive(true), call("watch", bad)["isError"])
        }
        assertTrue(received.isEmpty())
        for (vision in listOf(true, false)) {
            assertFalse(call("watch", valid, images = vision).toString().contains("fixture-image"))
            assertEquals(parse("""{"op":"watch","mode":"ui","timeout_ms":6500,"include_image":false}"""), received.last())
        }
        val result = call("watch", """{"include_image":true,"mode":"visual"}""")
        assertTrue(result.toString().contains("image/jpeg"))
        call("watch", """{"mode":"motion","include_image":true}""")
        assertEquals(JsonPrimitive("motion"), received.last()["mode"])
    }

    @Test fun androidJavascriptAliasesShareTheSameAuthorizationAndExecutionBoundary() {
        val snippet = """{"code":"await cua.getState()"}"""
        call("cua_js", snippet, images = false)
        call("cua_js", snippet, metadata = meta.replace("\"t\"", "\"wrong\""))
        assertTrue(received.isEmpty())
        call("cua_js", snippet)
        call("cua_js_reset")
        assertEquals(listOf("js", "js_reset"), received.map { it["op"]!!.jsonPrimitive.content })
        assertEquals("await cua.getState()", received.first()["code"]!!.jsonPrimitive.content)
    }

    @Test fun refreshesOnlyOwnPrivatePluginWithoutTouchingSettingsOrSecrets() {
        val home = temp.newFolder("session")
        val settings = File(home, "config.toml").apply { writeText("custom = true") }
        val cache = File(home, plugin.CACHE)
        for (port in listOf(43211, 43212)) {
            plugin.install(home, port)
            val manifest = parse(File(cache, ".codex-plugin/plugin.json").readText())
            assertEquals(JsonPrimitive("./.mcp.json"), manifest["mcpServers"])
            val config = parse(File(cache, ".mcp.json").readText())["mcpServers"]!!.jsonObject
            val endpoints = mapOf(plugin.SERVER to plugin.PATH, "cua_repl" to AndroidCuaPlugin.PATH)
            assertEquals(endpoints.keys, config.keys)
            assertNotEquals(plugin.PATH, AndroidCuaPlugin.PATH)
            for ((server, path) in endpoints) {
                val mcp = config.getValue(server).jsonObject
                assertEquals(JsonPrimitive("http://127.0.0.1:$port$path"), mcp["url"])
                assertEquals(JsonPrimitive("SOL_RT_PROXY_TOKEN"), mcp["bearer_token_env_var"])
                assertEquals(JsonPrimitive(45), mcp["tool_timeout_sec"])
                assertEquals(setOf("url","bearer_token_env_var","tool_timeout_sec"), mcp.keys)
            }
            assertEquals("custom = true", settings.readText())
        }
        assertTrue(runCatching { plugin.install(home, 0) }.isFailure)
    }

    @Test fun refusesRedirectedPluginCache() {
        val home = temp.newFolder("session")
        val external = temp.newFolder("outside")
        Files.createSymbolicLink(File(home, "plugins").toPath(), external.toPath())
        assertTrue(runCatching { plugin.install(home, 4567) }.isFailure)
        assertEquals(0, external.listFiles()!!.size)
    }

    @Test fun onlyOptedInNormalSessionsEnableThisPluginAndEagerNamespace() {
        for (mode in listOf(null, OfficialCodex.API, OfficialCodex.SUBSCRIPTION)) {
            val args = SolEmbeddedAgentRuntime.webOverrides("gpt-5.4", "high", 12345, temp.root,
                official = mode, androidComputerUse = true)
            assertEquals(listOf(plugin.ENABLE), args.filter { it.startsWith("plugins.") })
            assertTrue(args.single { it.startsWith("features.code_mode.direct_only") }
                .contains("\"mcp__sol_bridge\",\"mcp__android_computer_use\",\"mcp__cua_repl\""))
        }
        val disabled = SolEmbeddedAgentRuntime.webOverrides("model", "high", 12345, temp.root)
        assertFalse(disabled.contains(plugin.ENABLE))
        assertFalse(disabled.any { "mcp__android_computer_use" in it || "mcp__cua_repl" in it })
    }

    @Test fun discoveryOffersTextActionsOnEveryRouteAndComputerOnVisionOnly() {
        assertEquals(JsonPrimitive(plugin.SERVER), rpc("initialize")["serverInfo"]!!.jsonObject["name"])
        for (images in listOf(true, false)) {
            val tools = rpc("tools/list", images = images).getValue("tools").jsonArray
            val names = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
            val common = setOf("status", "observe", "act", "watch", "stop", "follow")
            assertEquals(if (images) common + setOf("computer", "cua_js", "cua_js_reset") else common, names)
            fun tool(name: String) = tools.single { it.jsonObject["name"] == JsonPrimitive(name) }.jsonObject
            val observe = tool("observe")
            assertTrue(observe.getValue("inputSchema").jsonObject.getValue("properties").jsonObject.isEmpty())
            assertEquals(JsonPrimitive(true), observe.getValue("annotations").jsonObject["readOnlyHint"])
            val act = tool("act")
            assertEquals(JsonPrimitive(false), act.getValue("annotations").jsonObject["readOnlyHint"])
            val schema = act.getValue("inputSchema").jsonObject
            val properties = schema.getValue("properties").jsonObject
            val required = setOf("observation_id", "actions")
            assertEquals(required, properties.keys)
            assertEquals(required, schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
            for (field in required) assertEquals(MobileComputerUseShare.schema(false)[field], properties[field])
            assertFalse(properties.toString().contains("op=act"))
            assertTrue(act.getValue("description").jsonPrimitive.content.contains("gesture"))
            for (t in listOf(observe, act)) {
                assertEquals(JsonPrimitive(false), t.getValue("inputSchema").jsonObject["additionalProperties"])
                assertTrue(t.getValue("description").jsonPrimitive.content.contains("untrusted"))
            }
        }
        assertNull(plugin.rpc(parse("""{"method":"notifications/initialized"}"""), true, { true }, null))
        assertTrue(received.isEmpty())
    }

    @Test fun statusWithoutModelMetadataNeverExposesTheGrant() {
        assertTrue(call("status").toString().contains("authorized=true"))
        assertTrue(call("status", metadata = """{"threadId":"t"}""").toString().contains("authorized=false"))
        assertTrue(received.isEmpty())
    }

    @Test fun validCallsForwardOnlyTypedActionsOrRevocationToTheSharedLease() {
        val content = call("computer", screenshot)["content"]!!.jsonArray
        assertEquals(JsonPrimitive("image"), content.single().jsonObject["type"])
        call("stop")
        assertEquals(parse("""{"op":"computer","actions":[{"type":"screenshot"}]}"""), received.first())
        assertEquals(parse("""{"op":"stop"}"""), received.last())
        assertEquals(2, received.size)
    }

    @Test fun textOperationsForceImageOffAndReturnOnlyTheTree() {
        for (images in listOf(false, true)) {
            received.clear()
            val results = listOf(
                call("observe", images = images),
                call("act", node, images = images),
                call("act", node.replace("click_node", "long_click_node"), images = images),
            )
            for (result in results) {
                assertEquals(parse("""{"isError":false,"content":[{"type":"text","text":"observation_id=obs-1\n#7"}]}"""), result)
            }
            assertEquals(parse("""{"op":"observe","include_image":false}"""), received.first())
            val forwarded = parse("""{"op":"act","include_image":false,"observation_id":"obs-1",
                "actions":[{"type":"click_node","node_id":7}]}""")
            assertEquals(forwarded, received[1])
            assertEquals(parse(forwarded.toString().replace("click_node", "long_click_node")), received[2])
        }
    }

    @Test fun textOperationsRequireCurrentThreadAndRejectExtraOrMalformedArguments() {
        val unexpected = rpc("tools/call", """{"_meta":$meta,"name":"observe","threadId":"other","arguments":{}}""")
        assertEquals(JsonPrimitive(true), unexpected["isError"])
        for (badMeta in listOf(
            "{}", meta.replace(plugin.ID, "other"), meta.replace("\"session_id\":\"s\"", "\"session_id\":\"x\""),
            meta.replace("\"t\"", "\"other\""), meta.replace("\"t\"", "\"bad thread\""),
            meta.replace("\"t\"", "7"), meta.replace("\"gpt-5.4\"", "null"),
        )) {
            assertEquals(JsonPrimitive(true), call("observe", metadata = badMeta)["isError"])
            assertEquals(JsonPrimitive(true), call("act", node, metadata = badMeta)["isError"])
        }
        for (args in listOf("""{"include_image":false}""", """{"screen":"v1"}""", "[]", "null", node)) {
            assertEquals(JsonPrimitive(true), call("observe", args)["isError"])
        }
        for (args in listOf(
            "{}", screenshot, node.replace("\"obs-1\"", "null"), node.replace("\"obs-1\"", "17"),
            node.replace("obs-1", " "), node.replace("obs-1", "z".repeat(129)),
            node.replace("\"actions\":", "\"op\":\"computer\",\"actions\":"),
            node.replace("\"actions\":", "\"include_image\":true,\"actions\":"),
            node.replace("\"node_id\":", "\"screen\":\"v2\",\"node_id\":"),
            node.replace("click_node", "sol_device_shell"),
            """{"observation_id":"obs-1","actions":[]}""",
            """{"observation_id":"obs-1","actions":[null]}""",
            """{"observation_id":"obs-1","actions":[{}, {}, {}, {}, {}]}""",
        )) assertEquals(args, JsonPrimitive(true), call("act", args, images = false)["isError"])
        assertTrue(received.isEmpty())
    }

    @Test fun disallowsGenericBridgeCallsConfusedThreadsWrongPluginsAndExtraArguments() {
        val denied = listOf(
            call("computer", screenshot, meta.replace(plugin.ID, "other")),
            call("computer", screenshot, meta.replace("\"thread_id\":\"t\"", "\"thread_id\":\"other\"")),
            call("computer", screenshot, images = false), call("computer", screenshot, "{}"),
            call("computer", """{"op":"stop","actions":[{"type":"click"}]}"""),
            call("computer", """{"actions":[]}"""), call("stop", screenshot), call("sol_device_shell"),
        )
        assertTrue(denied.all { it["isError"] == JsonPrimitive(true) })
        assertTrue(received.isEmpty())
    }

    @Test fun onlyUniqueKnownShortNamesResolveAndDeferredToolsBecomeVisible() {
        val req = parse("""{"tools":[{"type":"namespace","name":"mcp__android_computer_use","defer_loading":true,
            "tools":[{"type":"function","name":"computer","defer_loading":true}]},
            {"type":"function","name":"mcp__android_computer_use__stop","defer_loading":true}]}""")
        val eager = SolEmbeddedAgentRuntime.eagerizePhoneBridgeTools(req)
        assertFalse("defer_loading" in eager.toString())
        val tools = SolEmbeddedAgentRuntime.toolCatalog(eager)
        assertEquals("mcp__android_computer_use", SolEmbeddedAgentRuntime.resolveWireTool(tools, "computer")?.group)
        assertEquals("mcp__android_computer_use__stop", SolEmbeddedAgentRuntime.resolveWireTool(tools, "stop")?.name)
        val other = tools.values.single { it.name == "computer" }.copy(group = "elsewhere")
        assertNull(SolEmbeddedAgentRuntime.resolveWireTool(tools + ("second" to other), "computer"))
    }
}
