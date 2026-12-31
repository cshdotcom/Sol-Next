// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.SolEmbeddedAgentRuntime.Companion.WireTool
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Enforce the original Responses constraints on the whole restored batch, before any tool is published. */
internal object ChatToolConstraints {
    fun validate(request: JsonObject, calls: List<JsonObject>) {
        if (calls.size > 1) require(request["parallel_tool_calls"] != JsonPrimitive(false))
        when (val choice = request["tool_choice"]) {
            null, JsonNull -> return
            is JsonPrimitive -> if (choice.isString) when (choice.content) {
                "none" -> require(calls.isEmpty())
                "required" -> require(calls.isNotEmpty())
            }
            is JsonObject -> {
                if (choice["type"] != JsonPrimitive("function")) return
                require(calls.isNotEmpty())
                val catalog = SolEmbeddedAgentRuntime.toolCatalog(request)
                val selected = catalog.getValue(namedWire(choice, catalog))
                for (call in calls) {
                    require(call["type"] == JsonPrimitive("function_call"))
                    require(call["name"] == JsonPrimitive(selected.name))
                    require((call["namespace"] ?: JsonNull) == JsonPrimitive(selected.group))
                }
            }
            else -> return
        }
    }

    /** A flattened alias and the original unambiguous name must select the same exact function. */
    fun namedWire(choice: JsonObject, catalog: Map<String, WireTool>): String {
        val name = requireNotNull((choice["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content)
        val ns = choice["namespace"]?.takeUnless { it is JsonNull }
        if (ns == null && name in catalog) {
            require(!catalog.getValue(name).customPatch)
            return name
        }
        return requireNotNull(catalog.entries.singleOrNull { (_, tool) ->
            !tool.customPatch && tool.name == name && (ns == null || ns == JsonPrimitive(tool.group))
        }).key
    }
}
