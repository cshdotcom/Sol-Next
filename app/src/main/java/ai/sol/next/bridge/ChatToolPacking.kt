// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/**
 * Some services accept only one function, or a short list. One real function
 * carries a typed selection and a JSON argument string. Its name is never
 * registered on the phone. Only original, validated CLI calls leave this layer.
 */
internal class ChatToolPacking private constructor(
    val request: JsonObject,
    private val allowed: Map<String, JsonObject>,
) {
    fun unwrap(name: String, arguments: String): Pair<String, String> {
        require(name == DISPATCH)
        val envelope = ChatCompletionValidation.requireArguments(arguments)
        require(envelope.keys == setOf("name", "arguments_json"))
        val selected = envelope.text("name")
        require(selected in allowed)
        val raw = envelope.text("arguments_json")
        PackedToolArguments.validate(allowed.getValue(selected), ChatCompletionValidation.requireArguments(raw))
        return selected to raw
    }

    fun restore(reply: JsonObject): JsonObject {
        // Validate the outer protocol before discarding any wrapper fields.
        ChatCompletionValidation.requireComplete(reply)
        val choice = reply.getValue("choices").jsonArray.single().jsonObject
        val message = choice.getValue("message").jsonObject
        val calls = message["tool_calls"] as? JsonArray ?: return reply
        if (calls.isEmpty()) return reply
        val restored = calls.map { item ->
            val call = item.jsonObject
            val fn = call.getValue("function").jsonObject
            val (name, args) = unwrap(fn.text("name"), fn.text("arguments"))
            call.with("function", fn.with("name", JsonPrimitive(name)).with("arguments", JsonPrimitive(args)))
        }
        return reply.with("choices", JsonArray(listOf(choice.with("message", message.with("tool_calls", JsonArray(restored))))))
    }

    companion object {
        private const val DISPATCH = "codex_call_tool"
        private fun JsonObject.text(key: String) =
            requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content)
        private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))

        private val count = Regex(
            """(?:too many (?:function )?tools\b|(?:maximum|max(?:imum)? number of|at most|no more than|up to|limited to)\s*:?\s*\d+\s+(?:tools|functions)\b|(?:expected an array with |at most |maximum (?:allowed )?(?:length|size)(?: is| of)? )\d+ (?:items|elements)|tools.{0,32}(?:too long|too many items|maximum (?:array )?(?:length|size)|at most \d+))"""
        )

        fun canAdjustParameter(raw: String, status: Int? = null): Boolean =
            ModelParameterError.decode(raw, status, chat = true) != null

        fun rejected(status: Int, raw: String): Boolean {
            if (status != 400 && status != 422 || raw.length !in 2..16_384) return false
            val root = ModelParameterError.errorBody(raw, status) ?: return false
            if (root.keys.any { it !in setOf("error", "request_id") }) return false
            val error = root["error"] as? JsonObject ?: return false
            if (error.keys.any { it !in setOf("type", "code", "message", "param", "request_id") }) return false
            if (error["param"] != JsonPrimitive("tools")) return false
            if (listOf("type","code").any { key ->
                val v = error[key]
                v != null && v !is JsonNull && v !in listOf(JsonPrimitive("invalid_request_error"),
                    JsonPrimitive("array_above_max_length"),JsonPrimitive("too_many_tools"),JsonPrimitive("validation_error"))
            }) return false
            val msg = (error["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase() ?: return false
            if (ModelParameterError.possibleWork.containsMatchIn(msg) || "token" in msg) return false
            return count.containsMatchIn(msg)
        }

        fun wireNames(chat: JsonObject): Set<String> =
            (chat["tools"] as? JsonArray).orEmpty().mapTo(hashSetOf()) { it.jsonObject.getValue("function").jsonObject.text("name") }

        fun create(chat: JsonObject): ChatToolPacking? {
            val tools = chat["tools"] as? JsonArray ?: return null
            if (tools.size < 2 || chat["tool_choice"] == JsonPrimitive("none")) return null
            val functions = linkedMapOf<String, JsonObject>()
            val named = (chat["tool_choice"] as? JsonObject)?.get("function")?.jsonObject?.text("name")
            for (tool in tools) {
                val fn = tool.jsonObject["function"] as? JsonObject ?: return null
                val name = fn.text("name")
                if (name == DISPATCH) return null
                if (named != null && named != name) continue
                if (functions.put(name,fn) != null) return null
            }
            if (functions.isEmpty()) return null
            val catalog = JsonArray(functions.values.toList())
            val fn = buildJsonObject {
                put("name", DISPATCH)
                put("description", "Choose exactly one declared function. Pass its exact name and its JSON object arguments encoded as a string. Catalog: "+catalog)
                putJsonObject("parameters") {
                    put("type","object")
                    put("additionalProperties",false)
                    putJsonArray("required") { add("name"); add("arguments_json") }
                    putJsonObject("properties") {
                        putJsonObject("name") { put("type","string"); put("enum",JsonArray(functions.keys.map { JsonPrimitive(it) })) }
                        putJsonObject("arguments_json") { put("type","string") }
                    }
                }
            }
            val dispatch = buildJsonObject { put("type","function"); put("function",fn) }
            val history = chat.getValue("messages").jsonArray.map { item ->
                val message = item.jsonObject
                when (message["role"]) {
                    JsonPrimitive("assistant") -> {
                        val calls = message["tool_calls"] as? JsonArray ?: return@map message
                        message.with("tool_calls", JsonArray(calls.map {
                            val call = it.jsonObject
                            val original = call.getValue("function").jsonObject
                            val args = buildJsonObject {
                                put("name",original.text("name"))
                                put("arguments_json",original.text("arguments"))
                            }
                            call.with("function",original.with("name",JsonPrimitive(DISPATCH)).with("arguments",JsonPrimitive(args.toString())))
                        }))
                    }
                    JsonPrimitive("tool") -> if ("name" in message) message.with("name",JsonPrimitive(DISPATCH)) else message
                    else -> message
                }
            }
            val packed = chat.with("tools",JsonArray(listOf(dispatch))).with("messages",JsonArray(history))
            return ChatToolPacking(if (named == null) packed else packed.with("tool_choice",JsonPrimitive("required")),functions)
        }
    }
}
