// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.SolEmbeddedAgentRuntime.Companion.WireTool
import kotlinx.serialization.json.*

/** Filter before sending and check the whole restored batch before publishing any call. */
internal object ChatToolConstraints {
    private fun WireTool.matches(call: JsonObject): Boolean =
        call["type"] == JsonPrimitive(if (custom) "custom_tool_call" else "function_call") &&
            call["name"] == JsonPrimitive(name) && (call["namespace"] ?: JsonNull) == JsonPrimitive(group)

    fun validate(request: JsonObject, calls: List<JsonObject>) {
        if (calls.size > 1) require(request["parallel_tool_calls"] != JsonPrimitive(false))
        when (val choice = request["tool_choice"]) {
            null, JsonNull, JsonPrimitive("auto") -> return
            JsonPrimitive("none") -> require(calls.isEmpty())
            JsonPrimitive("required") -> require(calls.isNotEmpty())
            is JsonObject -> {
                val catalog = SolEmbeddedAgentRuntime.toolCatalog(request)
                val allowed = allowedWires(choice, catalog)
                val selected = allowed ?: setOf(namedWire(choice, catalog))
                if (allowed == null || choice["mode"] == JsonPrimitive("required")) require(calls.isNotEmpty())
                require(calls.all { call -> selected.any { catalog.getValue(it).matches(call) } })
            }
            else -> error("Invalid tool choice")
        }
    }

    /** Keep the full catalog for historical receipts. Only advertise the current allowed set. */
    fun allowedWires(choice: JsonObject?, catalog: Map<String, WireTool>): Set<String>? {
        if (choice?.get("type") != JsonPrimitive("allowed_tools")) return null
        require(choice.keys.all { it in setOf("type", "mode", "tools") })
        require(choice["mode"] in listOf(JsonPrimitive("auto"), JsonPrimitive("required")))
        val tools = requireNotNull(choice["tools"] as? JsonArray)
        require(tools.isNotEmpty() && tools.size <= catalog.size)
        val names = tools.mapTo(linkedSetOf()) { namedWire(requireNotNull(it as? JsonObject), catalog) }
        require(names.size == tools.size)
        return names
    }

    /** A qualified name must select the same function, even when another group has the same leaf. */
    fun namedWire(choice: JsonObject, catalog: Map<String, WireTool>): String {
        val custom = when (choice["type"]) {
            JsonPrimitive("custom") -> true
            JsonPrimitive("function") -> false
            else -> throw IllegalArgumentException("Unsupported tool kind")
        }
        val name = requireNotNull((choice["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content)
        val ns = choice["namespace"]?.takeUnless { it is JsonNull }
        if (ns == null && name in catalog) {
            require(catalog.getValue(name).custom == custom)
            return name
        }
        return requireNotNull(catalog.entries.singleOrNull { (_, tool) ->
            tool.custom == custom && tool.name == name && (ns == null || ns == JsonPrimitive(tool.group))
        }).key
    }
}
