// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/** Translate the CLI chat history once. Retain all tool names, schema references and response IDs. */
internal class GeminiContent private constructor(
    val system: String,
    val contents: JsonArray,
    val declarations: JsonArray,
) {
    companion object {
        fun translate(chatReq: JsonObject, replay: ToolReasoningCache.Route, studio: Boolean): GeminiContent {
            val msgs = chatReq["messages"]?.jsonArray.orEmpty()
            val sysText = msgs.filter { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system" }
                .mapNotNull { it.jsonObject["content"]?.jsonPrimitive?.contentOrNull }
                .joinToString("\n\n")
            val turns = mutableListOf<Pair<String, MutableList<JsonObject>>>()
            val callNameById = HashMap<String, String>()

            fun appendPart(role: String, part: JsonObject) {
                val last = turns.lastOrNull()
                if (last != null && last.first == role) {
                    last.second += part
                } else {
                    turns += role to mutableListOf(part)
                }
            }

            // In a parallel turn Gemini expects all responses together in call order.
            // A screenshot from the first tool must not interrupt that sequence.
            val responses = mutableListOf<Pair<String, JsonObject>>()
            val images = mutableListOf<JsonObject>()
            val order = linkedMapOf<String, Int>()
            fun flushResponses() {
                responses.sortedBy { order[it.first] ?: Int.MAX_VALUE }.forEach { appendPart("user", it.second) }
                images.forEach { appendPart("user", it) }
                responses.clear()
                images.clear()
            }
            for (m in msgs) {
                val obj = m.jsonObject
                val role = obj["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (role == "system") continue
                val gRole = if (role == "assistant") "model" else "user"
                if (role == "tool") {
                    val callId = obj["tool_call_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val toolName = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                        ?: callNameById[callId]
                        ?: "tool"
                    val contentEl = obj["content"]
                    val textPayload: String
                    val toolImageParts = mutableListOf<JsonObject>()
                    if (contentEl is JsonArray) {
                        val converted = SolEmbeddedAgentRuntime.providerImageBlocks(contentEl, gemini = true)
                        val textBuf = StringBuilder()
                        for (partEl in converted) {
                            val po = partEl.jsonObject
                            val txt = po["text"]?.jsonPrimitive?.contentOrNull
                            if (txt != null) {
                                if (textBuf.isNotEmpty()) textBuf.append('\n')
                                textBuf.append(txt)
                            } else if ("inlineData" in po) {
                                toolImageParts += po
                            }
                        }
                        textPayload = textBuf.toString().ifBlank { "ok" }
                    } else {
                        textPayload = (contentEl as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "ok" }
                    }
                    val parsedResp = runCatching { Json.parseToJsonElement(textPayload) as? JsonObject }.getOrNull()
                        ?: buildJsonObject { put("result", textPayload) }
                    responses.add(callId to buildJsonObject {
                        put("functionResponse", buildJsonObject {
                            if (callId.isNotBlank()) put("id", callId)
                            put("name", toolName)
                            put("response", parsedResp)
                        })
                    })
                    images.addAll(toolImageParts)
                } else {
                    flushResponses()
                    val content = obj["content"]
                    if (content is JsonArray) {
                        SolEmbeddedAgentRuntime.providerImageBlocks(content, gemini = true).forEach { appendPart(gRole, it.jsonObject) }
                    } else {
                        val txt = (content as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (txt.isNotBlank()) appendPart(gRole, buildJsonObject { put("text", txt) })
                    }
                    obj["tool_calls"]?.jsonArray?.forEach { tc ->
                        val tco = tc.jsonObject
                        val fn = tco["function"]?.jsonObject ?: return@forEach
                        val id = tco["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val name = fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (id.isNotBlank() && name.isNotBlank()) callNameById[id] = name
                        val argObj = runCatching {
                            Json.parseToJsonElement(fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}").jsonObject
                        }.getOrDefault(buildJsonObject {})
                        if (id.isNotBlank()) order[id] = order.size
                        val thoughtSig = if (id.isNotBlank()) replay.geminiSignature(id) else null
                        appendPart("model", buildJsonObject {
                            put("functionCall", buildJsonObject {
                                if (id.isNotBlank()) put("id", id)
                                put("name", name)
                                put("args", argObj)
                            })
                            if (!thoughtSig.isNullOrBlank()) {
                                put("thoughtSignature", thoughtSig)
                            }
                        })
                    }
                }
            }
            flushResponses()
            if (turns.isEmpty() || turns.first().first != "user") {
                turns.add(0, "user" to mutableListOf(buildJsonObject { put("text", "继续") }))
            }
            val contents = buildJsonArray {
                for ((role, parts) in turns) {
                    add(buildJsonObject {
                        put("role", role)
                        put("parts", buildJsonArray { parts.forEach { add(it) } })
                    })
                }
            }
            val decls = buildJsonArray {
                chatReq["tools"]?.jsonArray?.forEach { t ->
                    val fn = t.jsonObject["function"]?.jsonObject ?: return@forEach
                    add(buildJsonObject {
                        put("name", fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        put("description", fn["description"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        val schema = fn["parameters"] as? JsonObject ?: buildJsonObject { put("type", "object") }
                        if (studio) put("parametersJsonSchema", schema)
                        else put("parameters", legacySchema(schema))
                    })
                }
            }
            return GeminiContent(sysText, contents, decls)
        }

        // These are schema keywords, not reserved names for the user's parameters.
        private val unsupported = setOf("additionalProperties", "\$schema", "\$id", "\$defs", "strict", "default",
            "title", "examples", "exclusiveMinimum", "exclusiveMaximum")
        private fun legacySchema(value: JsonElement): JsonElement = when (value) {
            is JsonArray -> JsonArray(value.map(::legacySchema))
            is JsonObject -> buildJsonObject {
                for ((key, child) in value) {
                    if (key in unsupported) continue
                    if (key == "properties" && child is JsonObject)
                        put(key, JsonObject(child.mapValues { legacySchema(it.value) }))
                    else put(key, legacySchema(child))
                }
            }
            else -> value
        }
    }
}
