// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/** An explicitly declared free-form input is a single string, never an executable message.
 * Grammar tools need their own validator. apply_patch stays on its dedicated parser. */
internal object ChatCustomText {
    fun supported(tool: JsonObject): Boolean {
        if (tool["type"] != JsonPrimitive("custom") || tool["name"] == JsonPrimitive(ChatPatch.NAME)) return false
        val format = tool["format"] ?: return true
        return format is JsonObject && format.keys == setOf("type") && format["type"] == JsonPrimitive("text")
    }

    fun schema(tool: JsonObject) = buildJsonObject {
        put("type", "function")
        put("name", tool.getValue("name"))
        tool["description"]?.let { put("description", it) }
        put("parameters", ChatPatch.schema.getValue("parameters"))
    }

    fun input(raw: String, id: String, request: JsonObject): String {
        require(id.isNotBlank() && (request["input"] as? JsonArray).orEmpty().none {
            (it as? JsonObject)?.get("call_id") == JsonPrimitive(id)
        })
        val obj = ChatCompletionValidation.requireArguments(raw)
        require(obj.keys == setOf("input"))
        return requireNotNull((obj["input"] as? JsonPrimitive)?.takeIf { it.isString && '\u0000' !in it.content }?.content)
    }
}
