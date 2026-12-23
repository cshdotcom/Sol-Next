// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.OutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** Repair only virtual-screen calls that this request advertised unambiguously. */
internal class NativeScreenResponse private constructor(private val namespaced: Map<String, Boolean>) {
    companion object {
        private const val GROUP = "mcp__sol_bridge"
        private const val PREFIX = "mcp__sol_bridge__"
        private const val MAX_EVENT = 256L * 1024
        private val functionCall = "function_call".encodeUtf8()
        private val screenTools = setOf("sol_vscreen_exec", "sol_task_bridge", MobileScreenSteps.TOOL, MobileFrameApproval.TOOL)

        fun forRequest(request: JsonObject): NativeScreenResponse? {
            val tools = request["tools"] as? JsonArray ?: return null
            val seen = mutableSetOf<String>()
            val candidates = mutableMapOf<String, Boolean>()
            fun register(tool: JsonObject, group: String?) {
                val name = tool.string("name") ?: return
                val short = name.substringAfterLast("__")
                if (short !in screenTools) return
                // A second declaration (including a top-level, custom or foreign tool)
                // blocks guessing even if its schema would not be used by Chat.
                if (!seen.add(short)) {
                    candidates.remove(short)
                    return
                }
                if (tool.string("type") != "function") return
                if (group == GROUP && name == short) candidates[short] = true
                if (group == null && name == PREFIX + short) candidates[short] = false
            }
            for (entry in tools) {
                val tool = entry as? JsonObject ?: continue
                register(tool, null)
                if (tool.string("type") != "namespace") continue
                val group = tool.string("name") ?: ""
                for (child in (tool["tools"] as? JsonArray).orEmpty()) {
                    if (child is JsonObject) register(child, group)
                }
            }
            return if (candidates.isEmpty()) null else NativeScreenResponse(candidates)
        }

        private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun repair(item: JsonObject): JsonObject {
        if (item.string("type") != "function_call" || (item["namespace"] ?: JsonNull) != JsonNull) return item
        val name = item.string("name") ?: return item
        val short = name.removePrefix(PREFIX)
        val grouped = namespaced[short] ?: return item
        return when {
            grouped -> JsonObject(item + mapOf("name" to JsonPrimitive(short), "namespace" to JsonPrimitive(GROUP)))
            name == short -> JsonObject(item + ("name" to JsonPrimitive(PREFIX + short)))
            else -> item
        }
    }

    private fun rewrite(event: JsonObject): JsonObject? {
        return when (event.string("type")) {
            "response.output_item.added", "response.output_item.done" -> {
                val item = event["item"] as? JsonObject ?: return null
                val mapped = repair(item)
                if (mapped === item) null else JsonObject(event + ("item" to mapped))
            }
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: return null
                val output = response["output"] as? JsonArray ?: return null
                val mapped = output.map { if (it is JsonObject) repair(it) else it }
                if (mapped.indices.all { mapped[it] === output[it] }) return null
                JsonObject(event + ("response" to JsonObject(response + ("output" to JsonArray(mapped)))))
            }
            else -> null
        }
    }

    private fun replacement(frame: Buffer): ByteArray? {
        // Leave text, reasoning, argument deltas and keepalives on the byte path.
        if (frame.indexOf(functionCall) < 0) return null
        return try {
            val raw = frame.snapshot().toByteArray().decodeToString(throwOnInvalidSequence = true)
            val body = raw.removePrefix("\uFEFF")
            val data = body.lineSequence().filter { it.startsWith("data:") }
                .joinToString("\n") { it.substring(5).removePrefix(" ") }
            val event = Json.parseToJsonElement(data) as? JsonObject ?: return null
            val kind = body.lineSequence().lastOrNull { it.startsWith("event:") }?.substring(6)?.trim()
            if (!kind.isNullOrEmpty() && kind != "message" && kind != event.string("type")) return null
            val mapped = rewrite(event) ?: return null
            var wroteData = false
            buildString {
                if (body !== raw) append('\uFEFF')
                for (line in body.splitToSequence('\n')) {
                    if (!line.startsWith("data:")) append(line).append('\n')
                    else if (!wroteData) {
                        append("data: ").append(mapped)
                        if (line.endsWith('\r')) append('\r')
                        append('\n')
                        wroteData = true
                    }
                }
                setLength(length - 1)
            }.toByteArray()
        } catch (_: Exception) {
            null // Malformed events retain the provider's bytes and native CLI semantics.
        }
    }

    /** Flush each complete SSE frame immediately. Oversized frames bypass JSON parsing until
     * the next blank line. The limit applies to one frame, never to a turn or its duration. */
    fun forward(source: BufferedSource, out: OutputStream) {
        val chunk = Buffer()
        val frame = Buffer()
        var bypass = false
        var lineBytes = 0L
        var startsWithCr = false
        while (source.read(chunk, 8192L) > 0) {
            while (chunk.size > 0) {
                val lf = chunk.indexOf(10.toByte())
                val count = if (lf < 0) chunk.size else lf + 1
                if (lineBytes == 0L) startsWithCr = chunk[0] == 13.toByte()
                lineBytes += count
                val end = lf >= 0 && (lineBytes == 1L || lineBytes == 2L && startsWithCr)
                if (lf >= 0) lineBytes = 0L
                frame.write(chunk, count)
                if (frame.size > MAX_EVENT) bypass = true
                if (!end && !bypass) continue
                val mapped = if (bypass) null else replacement(frame)
                if (mapped == null) frame.writeTo(out) else {
                    out.write(mapped)
                    frame.clear()
                }
                if (end) bypass = false
                out.flush()
            }
        }
        if (frame.size > 0) {
            frame.writeTo(out)
            out.flush()
        }
    }
}
