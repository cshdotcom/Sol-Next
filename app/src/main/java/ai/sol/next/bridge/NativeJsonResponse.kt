// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** Some Responses relays ignore stream=true. Codex still expects SSE on that request.
 * Validate the entire document before sending the first byte, especially tool calls.
 * Never infer completion from EOF, text or a prefix of the output array. */
internal object NativeJsonResponse {
    private const val MAX_DOCUMENT = 12L * 1024 * 1024
    private val bom = "\uFEFF".encodeUtf8()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.finished() {
        check((this["error"] ?: JsonNull) == JsonNull && (this["incomplete_details"] ?: JsonNull) == JsonNull)
        check("status" !in this || string("status") == "completed")
    }

    private fun checkTool(item: JsonObject, request: JsonObject, calls: MutableSet<String>) {
        val call = checkNotNull(item.string("call_id"))
        check(call.isNotBlank() && calls.add(call))
        val name = checkNotNull(item.string("name"))
        val namespace = item.string("namespace")
        check(namespace != null || (item["namespace"] ?: JsonNull) == JsonNull)
        val tools = request["tools"] as? JsonArray ?: error("missing tools")
        val custom = item.string("type") == "custom_tool_call"
        val kind = if (custom) "custom" else "function"
        fun matches(tool: JsonObject) = tool.string("name") == name && tool.string("type") == kind
        // An explicit "functions" namespace is the CLI's top-level spelling.
        val flat = namespace.isNullOrEmpty() || namespace == "functions"
        val group = if (flat && tools.any { it is JsonObject && matches(it) }) tools else {
            val parent = tools.filterIsInstance<JsonObject>().single {
                it.string("type") == "namespace" && it.string("name") == (if (flat) "functions" else namespace)
            }
            parent.getValue("tools") as JsonArray
        }
        val schema = group.filterIsInstance<JsonObject>().single(::matches)
        if (custom) {
            check(item.string("input") != null)
        } else {
            val args = Json.parseToJsonElement(checkNotNull(item.string("arguments"))) as JsonObject
            val required = (schema["parameters"] as? JsonObject)?.get("required") as? JsonArray
            required?.forEach { check(it.jsonPrimitive.content in args) }
        }
    }

    /** Non-JSON streams stay unconsumed on the streaming path, including split UTF-8. */
    fun adapt(source: BufferedSource, request: JsonObject): Buffer? {
        if (request["stream"] != JsonPrimitive(true)) return null
        var offset = if (source.rangeEquals(0L, bom)) bom.size.toLong() else 0L
        while (offset <= 64 && source.request(offset + 1)) {
            when (source.buffer[offset].toInt()) {
                9, 10, 13, 32 -> offset++
                123 -> break
                else -> return null
            }
        }
        if (offset > 64 || source.buffer.size <= offset) return null
        check(!source.request(MAX_DOCUMENT + 1))
        val text = source.readByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        val root = Json.parseToJsonElement(text) as JsonObject
        root.finished()
        val response = when (root["type"]) {
            null -> root
            JsonPrimitive("response.completed") -> root.getValue("response") as JsonObject
            else -> error("unexpected document")
        }
        response.finished()
        check(response.string("status") == "completed")
        check("object" !in response || response.string("object") == "response")
        val id = checkNotNull(response.string("id"))
        check(id.isNotBlank() && id.length <= 512)
        val output = response.getValue("output") as JsonArray
        val repair = NativeScreenResponse.forStream(request)
        val ids = mutableSetOf<String>()
        val calls = mutableSetOf<String>()
        var visible = false
        val items = output.map { entry ->
            val item = repair.repair(entry as JsonObject)
            item.finished()
            item.string("id")?.let { check(it.isNotBlank() && ids.add(it)) }
            when (item.string("type")) {
                "message" -> {
                    check(item.string("role") == "assistant")
                    for (part in item.getValue("content") as JsonArray) {
                        val content = part as JsonObject
                        val field = when (content.string("type")) {
                            "output_text" -> "text"
                            "refusal" -> "refusal"
                            else -> error("unexpected message")
                        }
                        if (checkNotNull(content.string(field)).isNotBlank()) visible = true
                    }
                }
                "function_call", "custom_tool_call" -> checkTool(item, request, calls)
                "reasoning" -> Unit
                else -> error("unexpected output item")
            }
            item
        }
        check(visible || calls.isNotEmpty())
        check(calls.size <= 1 || request["parallel_tool_calls"] != JsonPrimitive(false))
        val wire = Buffer()
        fun emit(kind: String, fields: JsonObjectBuilder.() -> Unit) {
            val data = buildJsonObject { put("type", kind); fields() }
            wire.writeUtf8("event: ").writeUtf8(kind).writeUtf8("\ndata: ")
                .writeUtf8(Json.encodeToString(JsonObject.serializer(), data)).writeUtf8("\n\n")
        }
        emit("response.created") {
            put("response", buildJsonObject { put("id", id); put("status", "in_progress") })
        }
        items.forEachIndexed { index, item ->
            emit("response.output_item.done") { put("output_index", index); put("item", item) }
        }
        emit("response.completed") {
            put("response", JsonObject(response + ("output" to JsonArray(items))))
        }
        return wire
    }
}
