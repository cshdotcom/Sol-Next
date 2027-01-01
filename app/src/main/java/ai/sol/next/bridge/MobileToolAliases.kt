// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.SolEmbeddedAgentRuntime.Companion.WireTool

/** Match only declarations in this request. Never infer a server from a model's spelling. */
internal object MobileToolAliases {
    private const val BRIDGE = "mcp__sol_bridge"
    private const val ANDROID = NativeComputerUseProtocol.ANDROID_GROUP
    private val collaboration = setOf("collaboration", "multi_agent_v1")
    private val flatGroups = collaboration + setOf("goals", "message_user")
    private val local = setOf(
        ChatPatch.NAME, "exec_command", "write_stdin", "shell", "shell_command", "view_image",
        "update_plan", "request_permissions", "list_mcp_resources", "list_mcp_resource_templates",
        "read_mcp_resource", "tool_search", "web_search", "image_generation", "code_mode",
    )

    // A plugin can still use its advertised full name, even if its leaf happens to
    // match a CLI or phone command. It must never receive that command by shorthand.
    private fun ownsShortName(group: String, leaf: String): Boolean = when (leaf) {
        "computer" -> group == BRIDGE || group == ANDROID
        "status", "stop", "observe", "act", "watch", "follow", "cua_js", "cua_js_reset" -> group == ANDROID
        "js", "js_reset" -> group == "mcp__cua_repl"
        "request_user_input", "request_user_input_async", "send_message_to_user_async" -> group == "message_user"
        "spawn_agent", "wait_agent", "send_input", "resume_agent", "close_agent", "list_agents",
        "list_agent_models", "send_message", "followup_task", "interrupt_agent", "stop_agent" -> group in collaboration
        "create_goal", "get_goal", "update_goal" -> group == "goals"
        in local -> false
        else -> !leaf.startsWith("sol_") || group == BRIDGE
    }

    /** Include conflicting declarations even if they cannot receive an alias themselves.
     * Only established flat MCP and CLI prefixes may be split without a namespace. */
    inline fun aliases(group: String?, name: String, emit: (alias: String, allowed: Boolean) -> Unit) {
        if (group == null) emit(name, false) else emit("${group}__$name", true)
        val leaf = name.substringAfterLast("__")
        if (leaf.isBlank() || group == null && leaf == name) return
        val owner = group ?: name.substringBeforeLast("__")
        val qualified = when {
            group == null -> owner in flatGroups || owner.startsWith("mcp__") &&
                owner.length > 5 && "__" !in owner.substring(5)
            name == leaf -> true
            name == "${group}__$leaf" -> {
                emit(name, true)
                true
            }
            else -> false
        }
        emit(leaf, qualified && ownsShortName(owner, leaf))
    }

    fun resolve(catalog: Map<String, WireTool>, name: String): WireTool? {
        catalog[name]?.let { return it }
        var seen = false
        var match: WireTool? = null
        for (tool in catalog.values) {
            aliases(tool.group, tool.name) { alias, allowed ->
                if (alias == name) {
                    if (seen) return null
                    seen = true
                    if (allowed && !tool.custom) match = tool
                }
            }
        }
        return match
    }
}
