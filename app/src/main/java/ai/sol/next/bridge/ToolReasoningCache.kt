// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import kotlinx.serialization.json.*

/** Provider-only continuation data. One cache per native turn or private Web proxy, never persisted. */
internal class ToolReasoningCache(
    private val maxCalls: Int = 128,
    private val maxChars: Int = 2 * 1024 * 1024,
) {
    private data class Key(val owner: String, val endpoint: String, val model: String, val id: String)
    private val values = LinkedHashMap<Key, String>(16, .75f, true)
    private val anthropicThinking = LinkedHashMap<Key, List<JsonObject>>(16, .75f, true)
    private val geminiSignatures = LinkedHashMap<Key, String>(16, .75f, true)
    private var chars = 0
    private var thinkingChars = 0

    inner class Route(private val owner: String, private val endpoint: String, private val model: String) {
        private val deepSeek = SolProviderGateway.isDeepSeekFamilyTarget(model, endpoint)
        private fun key(id: String) = Key(owner, endpoint, model, id)

        fun remember(ids: List<String>, field: JsonElement?) = synchronized(values) {
            val text = (field as? JsonPrimitive)?.takeIf { it.isString }?.content
            for (id in ids) {
                if (id.isBlank() || id.length > 512) continue
                val key = key(id)
                chars -= values.remove(key)?.length ?: 0
                // Never clip a provider value. An oversized or absent field uses the missing-value rule.
                if (text == null || text.length > maxChars) continue
                values[key] = text
                chars += text.length
                while (values.size > maxCalls || chars > maxChars) {
                    val oldest = values.entries.iterator().next()
                    chars -= oldest.value.length
                    values.remove(oldest.key)
                }
            }
        }

        fun rememberAnthropicThinking(ids: List<String>, blocks: List<JsonObject>) = synchronized(anthropicThinking) {
            if (blocks.isEmpty()) return@synchronized
            val size = blocks.sumOf { it.toString().length }
            if (size > maxChars) return@synchronized
            for (id in ids) {
                if (id.isBlank() || id.length > 512) continue
                val key = key(id)
                thinkingChars -= anthropicThinking.remove(key)?.sumOf { it.toString().length } ?: 0
                anthropicThinking[key] = blocks
                thinkingChars += size
                while (anthropicThinking.size > maxCalls || thinkingChars > maxChars) {
                    val oldest = anthropicThinking.entries.iterator().next()
                    thinkingChars -= oldest.value.sumOf { it.toString().length }
                    anthropicThinking.remove(oldest.key)
                }
            }
        }

        fun restoreAnthropicThinking(ids: List<String>): List<JsonObject>? = synchronized(anthropicThinking) {
            ids.firstNotNullOfOrNull { id ->
                if (id.isBlank() || id.length > 512) null else anthropicThinking[key(id)]
            }
        }

        fun rememberGeminiSignature(id: String, signature: String?) = synchronized(geminiSignatures) {
            if (id.isBlank() || id.length > 512 || signature.isNullOrBlank() || signature.length > maxChars) return@synchronized
            val key = key(id)
            geminiSignatures[key] = signature
            while (geminiSignatures.size > maxCalls) {
                val oldest = geminiSignatures.entries.iterator().next()
                geminiSignatures.remove(oldest.key)
            }
        }

        fun geminiSignature(id: String): String? = synchronized(geminiSignatures) {
            if (id.isBlank() || id.length > 512) null else geminiSignatures[key(id)]
        }

        fun restore(messages: List<JsonObject>): JsonArray {
            val lastUser = messages.indexOfLast { it["role"]?.jsonPrimitive?.contentOrNull == "user" }
            return JsonArray(messages.mapIndexed { index, msg ->
                if (index <= lastUser || msg["role"]?.jsonPrimitive?.contentOrNull != "assistant")
                    return@mapIndexed msg
                val calls = msg["tool_calls"] as? JsonArray ?: return@mapIndexed msg
                if (calls.isEmpty()) return@mapIndexed msg
                val text = synchronized(values) {
                    calls.firstNotNullOfOrNull { call ->
                        (call as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.let { values[key(it)] }
                    }
                } ?: if (deepSeek) "" else return@mapIndexed msg
                buildJsonObject {
                    msg.forEach { (name, value) -> put(name, value) }
                    if (msg["content"] == JsonNull) put("content", "")
                    put("reasoning_content", text)
                }
            })
        }
    }
}
