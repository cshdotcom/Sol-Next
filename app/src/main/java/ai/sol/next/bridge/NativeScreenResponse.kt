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
internal class NativeScreenResponse private constructor(private val aliases: Map<String, Target>) {
    private data class Target(val name: String, val group: String?)

    companion object {
        private const val GROUP = "mcp__sol_bridge"
        private const val ANDROID_GROUP = NativeComputerUseProtocol.ANDROID_GROUP
        private const val MAX_EVENT = 256L * 1024
        private val functionCall = "function_call".encodeUtf8()
        private val escaped = "\\u".encodeUtf8()
        private val repairEvents = listOf("response.output_item.added", "response.output_item.done", "response.completed")
            .map { "\"$it\"".encodeUtf8() }
        private val endings = "\r\n".encodeUtf8()
        private val separators = charArrayOf('\r', '\n')
        private val screenTools = mapOf(
            GROUP to setOf("sol_vscreen_exec", "sol_task_bridge", MobileScreenSteps.TOOL,
                MobileFrameApproval.TOOL, MobileComputerUseShare.TOOL, "computer"),
            ANDROID_GROUP to setOf("computer", "status", "stop", "watch"),
        )

        fun forRequest(request: JsonObject): NativeScreenResponse? {
            val tools = request["tools"] as? JsonArray ?: return null
            val seen = mutableSetOf<String>()
            val candidates = mutableMapOf<String, Target>()
            // Never guess an ambiguous short name. A fully qualified reply may still
            // uniquely identify one group while both old and new servers are loaded.
            fun registerAlias(alias: String, target: Target?) {
                if (!seen.add(alias)) candidates.remove(alias)
                else if (target != null) candidates[alias] = target
            }
            fun register(tool: JsonObject, group: String?) {
                val name = tool.string("name") ?: return
                val short = name.substringAfterLast("__")
                if (screenTools.values.none { short in it }) return
                val qualified = if (group == null) name else "${group}__$short"
                val server = group ?: name.removeSuffix("__$short")
                val valid = tool.string("type") == "function" && short in screenTools[server].orEmpty() &&
                    (name == "${server}__$short" || group != null && name == short)
                val target = if (valid) Target(name, group) else null
                registerAlias(short, target)
                if (qualified != short) registerAlias(qualified, target)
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
        val target = aliases[name] ?: return item
        if (target.group == null && name == target.name) return item
        val fields = item.toMutableMap()
        fields["name"] = JsonPrimitive(target.name)
        target.group?.let { fields["namespace"] = JsonPrimitive(it) }
        return JsonObject(fields)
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
        // "response.function_call_arguments.delta" also contains function_call.
        // An escaped event type still requires the original JSON checks.
        if (repairEvents.none { frame.indexOf(it) >= 0 } && frame.indexOf(escaped) < 0) return null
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
                var start = 0
                while (start < body.length) {
                    val end = body.indexOfAny(separators, start).let { if (it < 0) body.length else it }
                    var next = end
                    if (body.getOrNull(next) == '\r') next++
                    if (body.getOrNull(next) == '\n') next++
                    if (!body.startsWith("data:", start)) append(body, start, next)
                    else if (!wroteData) {
                        append("data: ").append(mapped).append(body, end, next)
                        wroteData = true
                    }
                    start = next
                }
            }.toByteArray()
        } catch (_: Exception) {
            null // Malformed events retain the provider's bytes and native CLI semantics.
        }
    }

    /** Flush the first event immediately, then drain each read before waiting for more.
     * Oversized frames bypass JSON parsing until the next blank line. */
    fun forward(source: BufferedSource, out: OutputStream) {
        val chunk = Buffer()
        val frame = Buffer()
        var bypass = false
        var lineBytes = 0L
        var afterCr = false
        var first = true
        while (source.read(chunk, 8192L) > 0) {
            var dirty = false
            // A CR terminates a line without waiting for the next read. A split
            // optional LF belongs to that line even when it has already been sent.
            if (afterCr && chunk[0] == 10.toByte()) {
                if (frame.size == 0L) {
                    chunk.writeTo(out, 1L)
                    dirty = true
                } else frame.write(chunk, 1L)
            }
            afterCr = false
            while (chunk.size > 0) {
                val separator = chunk.indexOfElement(endings)
                var count = if (separator < 0) chunk.size else separator + 1
                val end = separator == 0L && lineBytes == 0L
                if (separator < 0) lineBytes += count else {
                    lineBytes = 0L
                    if (chunk[separator] == 13.toByte()) {
                        if (count == chunk.size) afterCr = true
                        else if (chunk[count] == 10.toByte()) count++
                    }
                }
                frame.write(chunk, count)
                if (frame.size > MAX_EVENT) bypass = true
                if (!end && !bypass) continue
                val mapped = if (bypass) null else replacement(frame)
                if (mapped == null) frame.writeTo(out) else {
                    out.write(mapped)
                    frame.clear()
                }
                if (end) bypass = false
                if (first) {
                    out.flush()
                    first = false
                } else dirty = true
            }
            if (dirty) out.flush()
        }
        if (frame.size > 0) {
            frame.writeTo(out)
            out.flush()
        }
    }
}
