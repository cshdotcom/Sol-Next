// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Shared Chat validation before publishing calls or caching a tool result. */
internal object ChatCompletionValidation {
    // Same wire limits and BYOK identifiers as ManagedResponsesStream.
    private val callId = Regex("[A-Za-z0-9_.:/+@-]{1,192}")
    private val functionName = Regex("[A-Za-z0-9_-]{1,64}")
    private val textFields = listOf("text", "input_text", "output_text")
    private val textStops = setOf("stop", "end_turn", "stop_sequence", "STOP")
    private val literal = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

    fun requireComplete(reply: JsonObject, request: JsonObject? = null, visibleTools: Set<String>? = null) {
        reply.requireSuccess()
        require("object" !in reply || reply["object"] == JsonPrimitive("chat.completion"))
        val choice = requireNotNull((reply["choices"] as? JsonArray)?.singleOrNull() as? JsonObject)
        choice.requireSuccess()
        require("index" !in choice || choice["index"] == JsonPrimitive(0))
        require(choice.value("delta") == null)
        val message = requireNotNull(choice["message"] as? JsonObject)
        message.requireSuccess()
        require("role" !in message || message["role"] == JsonPrimitive("assistant"))
        require(message.value("function_call") == null)
        require(message.value("refusal") == null || message.string("refusal").isEmpty())

        val text = visibleText(message.value("content"))
        val calls = message.value("tool_calls")?.let { requireNotNull(it as? JsonArray) }
        if (calls == null || calls.isEmpty()) {
            // Some compatible gateways omit finish_reason from complete text-only JSON.
            require(text && ("finish_reason" !in choice || choice.string("finish_reason") in textStops))
            return
        }
        require(choice["finish_reason"] == JsonPrimitive("tool_calls") && calls.size <= 128)
        val catalog = request?.let { SolEmbeddedAgentRuntime.toolCatalog(it) }
        val ids = hashSetOf<String>()
        calls.forEachIndexed { index, item ->
            val call = requireNotNull(item as? JsonObject)
            call.requireSuccess()
            require("index" !in call || call["index"] == JsonPrimitive(index))
            val id = call.string("id")
            require(callId.matches(id) && ids.add(id))
            val function = requireNotNull(call["function"] as? JsonObject)
            function.requireSuccess()
            val name = function.string("name")
            require(functionName.matches(name))
            if ("type" in call || name == ChatPatch.NAME) require(call["type"] == JsonPrimitive("function"))
            val arguments = requireArguments(function.string("arguments"))
            if (catalog != null) {
                val tool = requireNotNull(SolEmbeddedAgentRuntime.resolveWireTool(catalog, name))
                if (visibleTools != null) require(catalog.any { (key, entry) -> entry === tool && key in visibleTools })
                val schema = tool.schema["parameters"] as? JsonObject
                val required = schema?.get("required") as? JsonArray ?: return@forEachIndexed
                for (key in required) require(key is JsonPrimitive && key.isString && key.content in arguments)
            }
        }
    }

    private fun JsonObject.value(key: String): JsonElement? = get(key)?.takeUnless { it is JsonNull }

    private fun JsonObject.string(key: String): String =
        requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content)

    fun requireToolFragment(part: JsonObject) = part.requireSuccess(streaming = true)

    private fun JsonObject.requireSuccess(streaming: Boolean = false) {
        require(value("error") == null && value("incomplete_details") == null)
        require("status" !in this || this["status"] == JsonPrimitive("completed") ||
            streaming && this["status"] == JsonPrimitive("in_progress"))
    }

    private fun visibleText(content: JsonElement?): Boolean = when (content) {
        null -> false
        is JsonPrimitive -> {
            require(content.isString)
            content.content.isNotBlank()
        }
        is JsonArray -> {
            var visible = false
            for (item in content) {
                val part = requireNotNull(item as? JsonObject)
                part.requireSuccess()
                require("type" !in part || part.string("type") in textFields)
                val field = requireNotNull(textFields.singleOrNull { part.value(it) != null })
                if (part.string(field).isNotBlank()) visible = true
            }
            visible
        }
        else -> throw IllegalArgumentException("Invalid chat content")
    }

    internal fun requireArguments(raw: String): JsonObject {
        require(raw.length in 2..2 * 1024 * 1024)
        // JsonObject keeps the last duplicate key. Compare the original member count
        // with the decoded tree so even an escaped duplicate cannot change an action.
        var fields = 0
        var depth = 0
        var quoted = false
        var escaped = false
        for (ch in raw) {
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                quoted -> require(ch >= ' ')
                ch == ':' -> fields++
                ch == '[' || ch == '{' -> require(++depth <= 96)
                ch == ']' || ch == '}' -> require(--depth >= 0)
            }
        }
        require(!quoted && depth == 0)
        val args = try {
            Json.parseToJsonElement(raw)
        } catch (_: IllegalArgumentException) {
            // Parser exceptions may include the original prompt or tool arguments.
            throw IllegalArgumentException("Invalid chat tool arguments")
        }
        require(args is JsonObject && memberCount(args) == fields)
        return args
    }

    private fun memberCount(element: JsonElement): Int = when (element) {
        is JsonObject -> element.size + element.values.sumOf(::memberCount)
        is JsonArray -> element.sumOf(::memberCount)
        is JsonPrimitive -> {
            require(element.isString || literal.matches(element.content))
            0
        }
    }
}
