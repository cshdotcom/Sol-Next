// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/** Only bridge the CLI's own top-level custom apply_patch. The CLI still parses
 * the patch, applies its permission policy and performs all filesystem edits. */
internal object ChatPatch {
    const val NAME = "apply_patch"

    fun declared(tool: JsonObject): Boolean {
        if (tool["type"] != JsonPrimitive("custom") || tool["name"] != JsonPrimitive(NAME) ||
            tool["namespace"] !in listOf(null, JsonNull)) return false
        val format = tool["format"] ?: return true
        return format is JsonObject && format["type"] == JsonPrimitive("grammar") &&
            format["syntax"] == JsonPrimitive("lark")
    }

    val schema = buildJsonObject {
        put("type", "function")
        put("name", NAME)
        put("description", "Edit files with a single patch string in input. No shell command or Markdown fences. " +
            "Use *** Add File: path with + lines, *** Delete File: path, or *** Update File: path with @@ hunks, " +
            "space-prefixed context, - removals and + additions. Example:\n*** Begin Patch\n*** Add File: hello.txt\n+hello\n*** End Patch")
        put("parameters", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", buildJsonArray { add(JsonPrimitive("input")) })
            put("properties", buildJsonObject {
                put("input", buildJsonObject { put("type", "string") })
            })
        })
    }

    fun input(arguments: String, id: String, request: JsonObject): String {
        require(id.isNotBlank() && (request["input"] as? JsonArray).orEmpty().none {
            (it as? JsonObject)?.get("call_id") == JsonPrimitive(id)
        })
        val obj = Json.parseToJsonElement(arguments) as JsonObject
        val input = obj["input"] as? JsonPrimitive
        require(obj.size == 1 && input != null && input.isString)
        // The JSON decoder otherwise silently keeps the last duplicate key.
        var quoted = false
        var escaped = false
        var fields = 0
        for (ch in arguments) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                ch == ':' && !quoted -> fields++
            }
        }
        require(fields == 1)
        val patch = input.content
        require('\u0000' !in patch)
        val lines = patch.removeSuffix("\n").lineSequence().iterator()
        require(lines.hasNext() && lines.next() == "*** Begin Patch")
        require(lines.hasNext())
        val first = lines.next()
        require(listOf("*** Add File: ", "*** Update File: ", "*** Delete File: ").any {
            first.startsWith(it) && first.substring(it.length).isNotBlank()
        })
        while (lines.hasNext()) {
            val line = lines.next()
            require(line != "*** Begin Patch")
            if (line == "*** End Patch") {
                require(!lines.hasNext())
                return patch
            }
        }
        error("Incomplete patch")
    }
}
