// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/**
 * Avoid pre-filling unrelated development tools for an explicitly view-only phone
 * turn on Chat Completions. Keep the original phone schemas, consent and stop tools.
 * This is a request-local optimization, never an authorization decision.
 */
internal object MobileInspectionTools {
    private val open = Regex("""^(?:请)?(?:帮我)?在(?:手机|手机虚拟屏|虚拟屏)上(?:打开|进入|启动)\s*[\p{L}\p{N} ._-]{1,48}[，,。]""")
    private val viewOnly = Regex("""(?:^|[，,。 ])(?:仅|只)(?:查看|看|读)(?:[，,]不(?:要)?[\p{L}\p{N} ]{1,18})?[。！! ]?$""")
    private val otherWork = Regex("""[/？?:;\n；]|如何|怎么|程序|然后|并且|同时|另[一外]|再打开|并打开|代理|智能体|命令|脚本|代码|文件|搜索|联网|浏览器|生成|发送|提交|分享|支付|下单|修改|删除|保存|下载|安装|工具|终端|教程|插件|并行|web|cli|mcp""", RegexOption.IGNORE_CASE)
    private val unrelated = setOf(
        "multi_agent_v1__spawn_agent", "multi_agent_v1__send_input", "multi_agent_v1__resume_agent",
        "multi_agent_v1__wait_agent", "multi_agent_v1__close_agent", "list_agent_models",
        "goals__create_goal", "goals__get_goal", "goals__update_goal",
        "exec_command", "write_stdin", "apply_patch", "view_image",
        "mcp__sol_bridge__sol_generate_image", "mcp__sol_bridge__sol_generate_video",
        "mcp__sol_bridge__sol_miniapp_save", "mcp__sol_bridge__sol_termux_exec",
        "mcp__sol_bridge__sol_termux_status", "mcp__sol_bridge__sol_web_search",
        "mcp__sol_bridge__sol_web_fetch",
        // If opening an app is part of the task, a system query is not an
        // equivalent observation. Do not invite off-screen shortcuts or a
        // second, unrelated execution environment on the next model turn.
        "mcp__sol_bridge__sol_system_admin", "mcp__sol_bridge__sol_device_shell",
        "mcp__sol_bridge__sol_os_action", "mcp__sol_bridge__sol_browser",
        "mcp__sol_bridge__sol_jit_skill", "mcp__sol_bridge__sol_hyper_context",
        "list_mcp_resource_templates", "list_mcp_resources", "read_mcp_resource",
    )

    private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun inspection(request: JsonObject): Boolean {
        fun supplied(key: String) = request[key]?.let { it !is JsonNull } == true
        if (supplied("previous_response_id") || supplied("conversation") ||
            (supplied("tool_choice") && request.str("tool_choice") != "auto")) return false
        val input = request["input"] as? JsonArray ?: return false
        val index = input.indexOfLast(ChatAttachments::isUserTurn)
        if (index < 0) return false
        val user = input[index] as JsonObject
        if (user.str("role") != "user") return false
        // The composer can frame a single text part with a newline. Normalize
        // the matcher only, retaining the exact text and every part on the wire.
        val text = when (val content = user["content"]) {
            is JsonArray -> {
                val part = content.singleOrNull() as? JsonObject ?: return false
                if (part.str("type") !in setOf("input_text", "text")) return false
                part.str("text")
            }
            else -> user.str("content")
        }?.trim() ?: return false
        if (text.length > 160 || otherWork.containsMatchIn(text)) return false
        val prefix = open.find(text) ?: return false
        val rest = text.substring(prefix.range.last + 1)
        if (!viewOnly.containsMatchIn(rest) || "打开" in rest || "进入" in rest || "启动应用" in rest) return false
        // A loose media part, a non-phone tool, or an incomplete call restores the full catalog.
        val pending = mutableSetOf<String>()
        for (i in index + 1 until input.size) {
            val item = input[i] as? JsonObject ?: return false
            when (item.str("type")) {
                "reasoning" -> Unit
                "function_call" -> {
                    val raw = item.str("name") ?: return false
                    val name = when (val group = item.str("namespace")) {
                        null -> raw
                        "mcp__sol_bridge", "mcp__android_computer_use" -> group + "__" + raw
                        else -> return false
                    }
                    if (!name.startsWith("mcp__sol_bridge__sol_vscreen_") &&
                        !name.startsWith("mcp__android_computer_use__") &&
                        name != "mcp__sol_bridge__sol_task_bridge") return false
                    if (!pending.add(item.str("call_id") ?: return false)) return false
                }
                "function_call_output" -> if (!pending.remove(item.str("call_id") ?: return false)) return false
                else -> return false
            }
        }
        return pending.isEmpty()
    }

    fun forRequest(request: JsonObject, chat: JsonObject): JsonObject {
        val tools = chat["tools"] as? JsonArray ?: return chat
        if (!inspection(request)) return chat
        var phone = false
        val kept = tools.filter {
            val tool = it as? JsonObject ?: return chat
            if (tool.str("type") != "function") return chat
            val name = (tool["function"] as? JsonObject)?.str("name") ?: return chat
            if (name == "mcp__sol_bridge__sol_vscreen_exec") phone = true
            name !in unrelated
        }
        if (!phone || kept.size == tools.size) return chat
        return JsonObject(chat + ("tools" to JsonArray(kept)))
    }
}
