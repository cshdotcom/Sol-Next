// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.OutputStream
import kotlinx.serialization.json.*

/** Native requests use the same flattened names and filtered catalog as Chat. */
internal object ProviderToolPolicy {
    private fun named(choice: JsonObject): String {
        require(choice["type"] == JsonPrimitive("function"))
        return choice.getValue("function").jsonObject.string("name").also { require(it.isNotBlank()) }
    }

    fun anthropicChoice(chat: JsonObject): JsonObject? {
        val single = chat["parallel_tool_calls"] == JsonPrimitive(false)
        val choice = chat["tool_choice"]
        val type = when (choice) {
            null, JsonNull, JsonPrimitive("auto") -> if (single) "auto" else return null
            JsonPrimitive("none") -> "none"
            JsonPrimitive("required") -> "any"
            is JsonObject -> "tool"
            else -> error("Invalid tool choice")
        }
        return buildJsonObject {
            put("type", type)
            if (choice is JsonObject) put("name", named(choice))
            if (single && type != "none") put("disable_parallel_tool_use", true)
        }
    }

    // Extended thinking is incompatible with forced tool use in the Messages API.
    fun allowsAnthropicThinking(choice: JsonObject?): Boolean =
        choice?.get("type") != JsonPrimitive("tool") && choice?.get("type") != JsonPrimitive("any")

    fun geminiConfig(chat: JsonObject): JsonObject? {
        val choice = chat["tool_choice"]
        val mode = when (choice) {
            null, JsonNull, JsonPrimitive("auto") -> return null
            JsonPrimitive("none") -> "NONE"
            JsonPrimitive("required"), is JsonObject -> "ANY"
            else -> error("Invalid tool choice")
        }
        // Gemini has no disable_parallel_tool_use. The original request is still
        // checked against the entire response batch before a call can be published.
        return buildJsonObject {
            putJsonObject("functionCallingConfig") {
                put("mode", mode)
                if (choice is JsonObject) putJsonArray("allowedFunctionNames") { add(named(choice)) }
            }
        }
    }

    fun missingAnthropicResult(id: String): JsonObject = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", id)
        put("is_error", true)
        put("content", "Tool result unavailable. Execution status is unknown. Check the current state before retrying.")
    }

    private fun JsonObject.string(key: String): String =
        requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content)

    private fun JsonObject.optionalString(key: String): String? =
        if (get(key) == null || get(key) is JsonNull) null else string(key)

    /** A relay may answer a streaming request with one buffered Messages response. */
    fun forwardAnthropicJson(
        body: JsonObject,
        out: OutputStream,
        model: String,
        request: JsonObject,
        delivery: ManagedResponsesStream.Delivery,
        replay: ToolReasoningCache.Route,
    ) = ManagedResponsesStream.forwardNative(out, model, request, delivery, replay) { writer ->
        check((body["error"] ?: JsonNull) == JsonNull)
        check("type" !in body || body["type"] == JsonPrimitive("message"))
        check("role" !in body || body["role"] == JsonPrimitive("assistant"))
        val blocks = body.getValue("content").jsonArray
        val hasTools = blocks.any { it.jsonObject["type"] == JsonPrimitive("tool_use") }
        if (hasTools) check(body["stop_reason"] == JsonPrimitive("tool_use"))
        else if ("stop_reason" in body) check(body.string("stop_reason") in setOf("end_turn", "stop_sequence", "max_tokens"))
        val ids = mutableListOf<String>()
        val signed = mutableListOf<JsonObject>()
        for (element in blocks) {
            val block = element.jsonObject
            when (block.string("type")) {
                "text" -> writer.text(block.string("text"))
                "tool_use" -> {
                    val id = block.string("id")
                    val index = writer.toolStart(id, block.string("name"))
                    // Only the common validator may infer {} for a parameterless tool.
                    block["input"]?.let { writer.toolArguments(index, it.jsonObject.toString()) }
                    ids += id
                }
                "thinking" -> if (!block.optionalString("signature").isNullOrBlank()) {
                    signed += JsonObject(block.filterKeys { it == "type" || it == "thinking" || it == "signature" })
                }
                "redacted_thinking" -> if (!block.optionalString("data").isNullOrEmpty()) {
                    signed += JsonObject(block.filterKeys { it == "type" || it == "data" })
                }
                else -> error("Unexpected Anthropic content block")
            }
        }
        val usage = body["usage"] as? JsonObject
        fun count(key: String) = (usage?.get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
        val cached = count("cache_read_input_tokens")
        val input = count("input_tokens")?.let { it.toLong() + (cached ?: 0) + (count("cache_creation_input_tokens") ?: 0) }
        writer.finish(input, count("output_tokens")?.toLong(), cached, null)
        // finish validates every ID, argument, declaration and tool selection before publishing.
        if (ids.isNotEmpty()) replay.rememberAnthropicThinking(ids, signed)
    }
}
