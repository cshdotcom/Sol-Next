// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import java.io.OutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** Restore only unambiguous function calls advertised in this Responses request. */
internal class NativeScreenResponse private constructor(
    private val aliases: Map<String, Target>,
    private val allowed: Set<Target>? = null,
) {
    private data class Target(val name: String, val group: String?, val custom: Boolean = false) {
        // The CLI routes both spellings to its top-level function namespace.
        fun canonical() = if (group == "functions" || group == "") copy(group = null) else this
    }
    private class ToolChoiceViolation : IllegalArgumentException("Disallowed native tool call")

    companion object {
        private const val MAX_EVENT = 256L * 1024
        private const val MAX_NATIVE_EVENT = 12L * 1024 * 1024
        private val functionCall = "function_call".encodeUtf8()
        private val customCall = "custom_tool_call".encodeUtf8()
        private val escaped = "\\u".encodeUtf8()
        private val repairEvents = listOf("response.output_item.added", "response.output_item.done", "response.completed")
            .map { "\"$it\"".encodeUtf8() }
        private val endings = "\r\n".encodeUtf8()
        private val separators = charArrayOf('\r', '\n')

        fun forStream(request: JsonObject) = forRequest(request) ?: NativeScreenResponse(emptyMap())

        fun forRequest(request: JsonObject, enforceCatalog: Boolean = false): NativeScreenResponse? {
            val tools = (request["tools"] as? JsonArray).orEmpty()
            val choice = request["tool_choice"]
            val declared = if (enforceCatalog) mutableListOf<Target>() else when (choice) {
                null, JsonNull, JsonPrimitive("auto"), JsonPrimitive("required") -> null
                else -> mutableListOf<Target>()
            }
            val seen = mutableSetOf<String>()
            val candidates = mutableMapOf<String, Target>()
            // Never guess an ambiguous short name. A fully qualified reply may still
            // uniquely identify one group while both old and new servers are loaded.
            fun registerAlias(alias: String, target: Target?) {
                if (!seen.add(alias)) candidates.remove(alias)
                else if (target != null) candidates[alias] = target
            }
            fun register(tool: JsonObject, group: String?) {
                val name = tool.string("name")?.takeIf { it.isNotBlank() } ?: return
                // Custom tools and exact top-level names still reserve their spelling.
                val kind = tool.string("type")
                val local = (tool["namespace"] ?: JsonNull) == JsonNull
                val target = if (kind == "function" && local) Target(name, group) else null
                if (target != null) declared?.add(target)
                else if (kind == "custom" && local) declared?.add(Target(name, group, custom = true))
                MobileToolAliases.aliases(group, name) { alias, allowed ->
                    registerAlias(alias, if (allowed) target else null)
                }
            }
            for (entry in tools) {
                val tool = entry as? JsonObject ?: continue
                register(tool, null)
                if (tool.string("type") != "namespace") continue
                val group = tool.string("name")?.takeIf { it.isNotBlank() } ?: continue
                for (child in (tool["tools"] as? JsonArray).orEmpty()) {
                    if (child is JsonObject) register(child, group)
                }
            }
            if (candidates.isEmpty() && declared == null) return null
            val allowed = declared?.let {
                when (choice) {
                    null, JsonNull, JsonPrimitive("auto"), JsonPrimitive("required") -> it.map { t -> t.canonical() }.toSet()
                    else -> selected(choice as? JsonObject, it, candidates)
                }
            }
            return NativeScreenResponse(candidates, allowed)
        }

        // Resolve choices against the whole native catalog, including custom grammars.
        // Filtering declarations before building aliases could make a duplicate leaf look unique.
        private fun selected(
            choice: JsonObject?, declared: List<Target>, aliases: Map<String, Target>,
        ): Set<Target> {
            if (choice == null) return emptySet() // "none" or an invalid choice
            val entries = if (choice.string("type") == "allowed_tools") {
                if (choice.keys.any { it !in setOf("type", "mode", "tools") }) return emptySet()
                if (choice.string("mode") !in listOf("auto", "required")) return emptySet()
                choice["tools"] as? JsonArray ?: return emptySet()
            } else listOf(choice)
            val selected = mutableSetOf<Target>()
            for (entry in entries) {
                val spec = entry as? JsonObject ?: return emptySet()
                val custom = when (spec.string("type")) {
                    "function" -> false
                    "custom" -> true
                    null -> return emptySet()
                    else -> continue // Hosted tools are never aliases for local functions.
                }
                val name = spec.string("name") ?: return emptySet()
                val group = spec.string("namespace")
                if (group == null && (spec["namespace"] ?: JsonNull) != JsonNull) return emptySet()
                val exact = Target(name, group, custom).canonical()
                val matches = when {
                    group != null || declared.any { it.canonical().group == null && it.name == name } ->
                        declared.filter { it.canonical() == exact }
                    else -> declared.filter { it.custom == custom &&
                        (it.name == name || it.group != null && "${it.group}__${it.name}" == name) }
                }
                val target = matches.singleOrNull()?.canonical() ?: return emptySet()
                // A shorthand in a choice must not authorize a reserved or shadowed name.
                if (!custom && group == null && target.group != null && aliases[name]?.canonical() != target)
                    return emptySet()
                if (!selected.add(target)) return emptySet()
            }
            return selected
        }

        private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    internal fun repair(item: JsonObject): JsonObject {
        val mapped = restore(item)
        if (allowed == null) return mapped
        val custom = when (mapped.string("type")) {
            "function_call" -> false
            "custom_tool_call" -> true
            else -> return mapped
        }
        val name = mapped.string("name") ?: throw ToolChoiceViolation()
        val group = mapped.string("namespace")
        if (group == null && (mapped["namespace"] ?: JsonNull) != JsonNull ||
            Target(name, group, custom).canonical() !in allowed) throw ToolChoiceViolation()
        return mapped
    }

    private fun restore(item: JsonObject): JsonObject {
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
        if (frame.indexOf(functionCall) < 0 &&
            (allowed == null || frame.indexOf(customCall) < 0 && frame.indexOf(escaped) < 0)) return null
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
            // The CLI dispatches on the JSON type even when the SSE event label differs.
            val mapped = rewrite(event) ?: return null
            if (!kind.isNullOrEmpty() && kind != "message" && kind != event.string("type")) {
                if (allowed != null) throw ToolChoiceViolation()
                return null
            }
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
        } catch (e: ToolChoiceViolation) {
            throw e
        } catch (_: Exception) {
            null // Malformed events retain the provider's bytes and native CLI semantics.
        }
    }

    private fun prepare(frame: Buffer, terminal: Terminal?, out: OutputStream): Boolean {
        val mapped = try { replacement(frame) } catch (_: ToolChoiceViolation) {
            (terminal ?: Terminal(out)).fail(invalidTool = true)
            return false
        }
        if (mapped != null) {
            frame.clear()
            frame.write(mapped)
        }
        return true
    }

    /** Stream completion is independent of tool declarations. A continuation must
     * carry the same response id if an upstream response.created established one. */
    private class Terminal(private val out: OutputStream) {
        private var responseId: String? = null
        private val reply = out as? LoopbackReply
        private var registered = false

        private fun register(socket: LoopbackReply) {
            if (registered) return
            // The caller has already flushed the HTTP header. Register only
            // the SSE body so cancellation can discard unsent whole frames.
            val id = responseId?.takeIf { safeId.matches(it) } ?: "resp_${java.util.UUID.randomUUID()}"
            socket.startStream(ByteArray(0), id) {}
            registered = true
        }

        fun stopIfCancelled(): Boolean {
            val socket = reply ?: return false
            val lease = socket.inference ?: return false
            if (!lease.job.isCancelled) return false
            // finishStream suppresses the failure only for an explicit interrupt.
            register(socket)
            socket.finishStream()
            return true
        }

        fun write(frame: Buffer, end: Boolean): Boolean {
            if (reply == null) {
                frame.writeTo(out)
                if (end) out.flush()
            } else {
                register(reply)
                if (stopIfCancelled()) return false
                try {
                    reply.writeStreamEvent(frame, end)
                } catch (e: IllegalStateException) {
                    if (stopIfCancelled()) return false
                    throw e
                }
            }
            return true
        }

        enum class State { MORE, END, INVALID }

        var completed = false
            private set

        fun inspect(frame: Buffer): State {
            // Deltas (by far the common case) stay on the byte path.
            if (markers.none { frame.indexOf(it) >= 0 }) return State.MORE
            val raw = try {
                frame.clone().readByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            } catch (_: java.nio.charset.CharacterCodingException) {
                return State.INVALID
            }
            val data = raw.lineSequence().filter { it.startsWith("data:") }
                .joinToString("\n") { it.substring(5).removePrefix(" ") }
            if (data.trim() == "[DONE]") return State.INVALID
            val event = try { Json.parseToJsonElement(data) as? JsonObject }
                catch (_: IllegalArgumentException) { null } ?: return State.MORE
            val type = event.string("type")
            if (type !in terminalTypes && type != "response.created") return State.MORE
            // The CLI ignores the entire event on a top-level type mismatch.
            // Never close on a terminal its ResponsesStreamEvent cannot decode.
            if (stringFields.any { key ->
                    (event[key] ?: JsonNull) != JsonNull && event.string(key) == null
                } || indexFields.any { key ->
                    val field = event[key] ?: return@any false
                    field != JsonNull && (field !is JsonPrimitive || field.isString || field.content.toLongOrNull() == null)
                }) return State.INVALID
            if (raw.lineSequence().filter { it.startsWith("event:") }
                    .map { it.substring(6).trim() }.any { it.isNotEmpty() && it != "message" && it != type })
                return State.INVALID
            if (type == "error" || type == "response.cancelled") return State.INVALID
            val response = event["response"] as? JsonObject ?: return State.INVALID
            val id = response.string("id")?.takeIf { it.isNotBlank() && it.length <= 512 }
            if ((event["response_id"] ?: JsonNull) != JsonNull && event.string("response_id") != id)
                return State.INVALID
            if (responseId != null && id != null && id != responseId) return State.INVALID
            if (type == "response.created") {
                if (id != null) responseId = id
                return State.MORE
            }
            if (type == "response.completed" && (id == null ||
                    "status" in event && event.string("status") != "completed" ||
                    "status" in response && response.string("status") != "completed" ||
                    (event["error"] ?: JsonNull) != JsonNull || (response["error"] ?: JsonNull) != JsonNull ||
                    (event["incomplete_details"] ?: JsonNull) != JsonNull ||
                    (response["incomplete_details"] ?: JsonNull) != JsonNull)) return State.INVALID
            completed = type == "response.completed"
            return State.END
        }

        fun fail(timeout: Boolean = false, invalidTool: Boolean = false) {
            if (stopIfCancelled()) return
            val (code, message) = when {
                invalidTool -> "invalid_tool_choice" to "已拦截本轮不允许的工具调用。"
                timeout -> "upstream_timeout" to "等待模型回复超时。"
                else -> "upstream_disconnected" to "模型未返回有效的结束标记。"
            }
            val failure = buildJsonObject {
                put("type", "response.failed")
                put("response", buildJsonObject {
                    responseId?.let { put("id", it) }
                    put("status", "failed")
                    put("error", buildJsonObject {
                        put("code", code)
                        put("message", message + "请核对任务进度，未自动重发。")
                    })
                })
            }
            write(Buffer().writeUtf8("event: response.failed\ndata: " + failure + "\n\n"), true)
        }

        companion object {
            private val safeId = Regex("[A-Za-z0-9_.:-]{1,512}")
            private val stringFields = listOf("item_id", "call_id", "delta", "text", "response_id")
            private val indexFields = listOf("summary_index", "content_index")
            private val terminalTypes = setOf("response.completed", "response.failed", "response.incomplete",
                "response.cancelled", "error")
            private val markers = (terminalTypes + listOf("response.created", "[DONE]", "\\u")).map { it.encodeUtf8() }
        }
    }

    /** Flush the first event immediately, then drain each read before waiting for more.
     * Namespace-only forwarding can bypass oversized events. Guarded streams
     * retain at most one bounded frame until its blank line or clean EOF. */
    fun forward(
        source: BufferedSource, out: OutputStream, requireTerminal: Boolean = false,
        onCompleted: (() -> Unit)? = null,
    ) {
        val terminal = if (requireTerminal) Terminal(out) else null
        val chunk = Buffer()
        val frame = Buffer()
        var bypass = false
        var lineBytes = 0L
        var afterCr = false
        var first = true
        while (true) {
            if (terminal?.stopIfCancelled() == true) return
            // Catch only upstream reads. A failed downstream write must leave immediately.
            val countRead = try { source.read(chunk, 8192L) } catch (e: IOException) {
                if (terminal == null) throw e
                terminal.fail(e is java.net.SocketTimeoutException)
                return
            }
            if (terminal?.stopIfCancelled() == true) return
            if (countRead <= 0) break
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
                // Do not expose the prefix of a pending tool frame: appending an
                // error after a partial frame could itself dispatch that tool.
                if ((terminal != null || allowed != null) && frame.size > MAX_NATIVE_EVENT)
                    return (terminal ?: Terminal(out)).fail()
                if (frame.size > MAX_EVENT && terminal == null && allowed == null) bypass = true
                if (!end && !bypass) continue
                val state = terminal?.inspect(frame)
                if (terminal?.stopIfCancelled() == true) return
                if (state == Terminal.State.INVALID) return terminal.fail()
                if ((allowed != null || !bypass && frame.size <= MAX_EVENT && aliases.isNotEmpty()) &&
                    !prepare(frame, terminal, out)) return
                val last = state == Terminal.State.END
                if (last && afterCr) frame.writeByte(10)
                if (terminal == null) frame.writeTo(out)
                else if (!terminal.write(frame, last)) return
                else if (last) {
                    if (terminal.completed) onCompleted?.invoke()
                    return
                }
                if (end) bypass = false
                if (first) {
                    if (terminal?.stopIfCancelled() == true) return
                    out.flush()
                    first = false
                } else dirty = true
            }
            if (dirty) {
                if (terminal?.stopIfCancelled() == true) return
                out.flush()
            }
        }
        // Only clean EOF can repair a missing blank line, and only for an
        // actual terminal event. Never infer completion from text, tools or [DONE].
        if (terminal != null && terminal.inspect(frame) != Terminal.State.END) return terminal.fail()
        if (frame.size > 0) {
            if ((allowed != null || terminal != null && aliases.isNotEmpty() && frame.size <= MAX_EVENT) &&
                !prepare(frame, terminal, out)) return
            if (terminal != null) {
                if (terminal.write(frame.writeUtf8("\n\n"), true) && terminal.completed) onCompleted?.invoke()
            }
            else {
                frame.writeTo(out)
                out.flush()
            }
        }
    }
}
