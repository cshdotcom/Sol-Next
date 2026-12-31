// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MobileInspectionToolsTest {
    private val ask = "在虚拟屏上打开值班表，切换到周视图，告诉我今天值班的是谁。只查看。"
    private fun message(text: String) = buildJsonObject {
        put("role", "user")
        putJsonArray("content") { addJsonObject { put("type", "input_text"); put("text", text) } }
    }
    private fun request(vararg input: JsonObject) = buildJsonObject {
        put("tool_choice", "auto")
        put("input", JsonArray(input.toList()))
    }
    private val exec = "mcp__sol_bridge__sol_vscreen_exec"
    private val names = listOf(exec, "mcp__sol_bridge__sol_vscreen_skydive", "mcp__android_computer_use__stop",
        "request_user_input_async", "mcp__other__unrecognized", "multi_agent_v1__spawn_agent", "exec_command")
    private fun catalog(list: List<String>) = buildJsonObject {
        put("messages", JsonArray(emptyList()))
        putJsonArray("tools") {
            for (name in list) addJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", name); put("description", "preserve")
                    putJsonObject("parameters") { put("type", "object") }
                }
            }
        }
    }
    private val full = catalog(names)
    private val user = message(ask)
    private fun call(name: String) = buildJsonObject {
        put("type", "function_call"); put("name", name); put("call_id", "q")
    }
    private val output = buildJsonObject { put("type", "function_call_output"); put("call_id", "q"); put("output", ask) }

    @Test fun keepPhoneSchemasConsentCancellationAndExtensionsIntact() {
        val scoped = JsonObject(call("sol_vscreen_exec") + ("namespace" to JsonPrimitive("mcp__sol_bridge")))
        for (turn in listOf(request(user), request(user, scoped, output), request(user, call(exec), output),
                request(user, call(exec), output, call(names[1]), output))) {
            assertEquals(catalog(names.dropLast(2)), MobileInspectionTools.forRequest(turn, full))
        }
        assertEquals(catalog(names), full)
    }
    @Test fun noSubstringTriggerOrScopeLeakAcrossTurns() {
        for (text in listOf("请翻译" + ask, ask.replace("只查看。", ""), ask + "然后生成日报。",
                ask + "发给另一个代理。", "请打开设置", ask + "并打开通讯录", ask + "同时执行脚本",
                ask + "帮我写个程序", "在手机上打开日历，问题怎么解决？只查看。", "在手机上打开设置，打开图库，只查看。")) {
            assertSame(full, MobileInspectionTools.forRequest(request(message(text)), full))
        }
        for (turn in listOf(request(user, message("继续")), request(user, call("other"),output),
            request(user, output), request(user, call(exec)), request(output), request(user, message("停")))) {
            assertSame(full, MobileInspectionTools.forRequest(turn, full))
        }
    }
    @Test fun attachmentsMixedOrFlatAndExplicitOverrideKeepFullCatalog() {
        val image = buildJsonObject { put("type", "input_image"); put("image_url", "data:...") }
        val mixed = JsonObject(user + ("content" to JsonArray(user.getValue("content").jsonArray + image)))
        for (turn in listOf(request(mixed), request(user, image),
            JsonObject(request(user) + ("tool_choice" to JsonPrimitive("required"))),
            JsonObject(request(user) + ("previous_response_id" to JsonPrimitive("previous"))))) {
            assertSame(full, MobileInspectionTools.forRequest(turn, full))
        }
    }
    @Test fun explicitNegativeConstraintInPlainTextIsKeptVerbatim() {
        val prompt = "在手机上打开播放器，切换到收藏，告诉我有几首。只查看，不播放音乐。"
        val r = request(buildJsonObject { put("role", "user"); put("content",prompt) })
        val chat = JsonObject(full + ("messages" to r.getValue("input")))
        val got = MobileInspectionTools.forRequest(r, chat)
        assertSame(chat["messages"], got["messages"])
        assertEquals(names.size-2,got.getValue("tools").jsonArray.size)
    }

    @Test fun composerFramingDoesNotSuppressInspectionOrChangeTheWireText() {
        for (text in listOf("\n$ask", "$ask\n", "\n$ask\r\n", "在手机上打开时钟，切换到秒表，告诉我读数。只查看，不启动计时。\n")) {
            val r = JsonObject(request(message(text)) + ("previous_response_id" to JsonNull))
            val input = r.getValue("input")
            val chat = JsonObject(full + ("messages" to input))
            val out = MobileInspectionTools.forRequest(r,chat)
            assertSame(input, out["messages"])
            assertEquals(names.size - 2, out.getValue("tools").jsonArray.size)
        }
    }

    @Test fun openingTheAppRequiresVisualObservationEvenIfASystemQueryCouldAnswer() {
        val display = catalog(listOf(exec, "mcp__android_computer_use__observe", "mcp__android_computer_use__stop"))
        val both = catalog(listOf(exec, "mcp__android_computer_use__observe", "mcp__android_computer_use__stop",
            "mcp__sol_bridge__sol_system_admin", "mcp__sol_bridge__sol_device_shell", "mcp__sol_bridge__sol_browser"))
        val open = message("在手机上打开设置，查看电池页面，告诉我当前电量百分比。只查看，不改设置。")
        for (turn in listOf(request(open), request(open, call(exec), output))) {
            assertEquals(display, MobileInspectionTools.forRequest(turn, both))
        }
        assertSame(both, MobileInspectionTools.forRequest(request(message("告诉我当前电量百分比。")),both))
    }

    @Test fun neverAddOrSubstituteUnregisteredTools() {
        val other = catalog(names.drop(1))
        assertSame(other, MobileInspectionTools.forRequest(request(user), other))
    }
}
