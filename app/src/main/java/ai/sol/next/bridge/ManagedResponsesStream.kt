// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.json.SseJsonDeltaFastPath
import ai.sol.next.auth.ManagedFailureSignal
import ai.sol.next.auth.ManagedFailureStage
import ai.sol.next.auth.SolModelServiceProtocol as Service
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** The plan tool is registered by the desktop App Server only. A screen step or
 * background worker has no UI for this metadata and keeps its original wire format. */
internal fun desktopReplyPhase(request: JsonObject?, hasTools: Boolean): String? {
    val tools = request?.get("tools") as? JsonArray ?: return null
    val interactive = tools.any {
        it is JsonObject && it["type"] == JsonPrimitive("function") && it["name"] == JsonPrimitive("update_plan")
    }
    if (!interactive) return null
    return if (hasTools) "commentary" else "final_answer"
}

/**
 * Chat SSE -> Responses SSE. Transport ownership stays with the caller.
 * Text is flushed immediately. Calls become visible only after validating the entire batch
 * and its terminal [DONE] marker. Managed requests also require authoritative usage.
 */
internal object ManagedResponsesStream {
    // A token may come with several hundred bytes of routing / SSE envelope. A
    // long reasoning turn can exceed 8 MiB on the wire with little actual text.
    internal const val MAX_WIRE_BYTES = 64L * 1024 * 1024
    private const val MAX_CONTENT_CHARS = 8 * 1024 * 1024
    private const val PROGRESS_NANOS = 15_000_000_000L
    private const val MAX_EVENT = 2L * 1024 * 1024
    private val lineEndings = "\r\n".encodeUtf8()
    private val heartbeats = setOf("ping", "keepalive", "keep-alive", "heartbeat")
    private const val MAX_CALLS = 128
    private const val FAILURE = "模型响应未完成，请先核对任务状态。"
    private val identifier = Regex("[A-Za-z0-9_-]{1,128}")
    private val byokCallIdPattern = Regex("[A-Za-z0-9_.:/+@-]{1,192}")

    /** Distinguishes upstream SSE schema/format failures from real TCP disconnects while remaining an IOException. */
    internal class StreamFormatException(
        message: String,
        override val managedStage: ManagedFailureStage = ManagedFailureStage.RESPONSE,
    ) : IOException(message), ManagedFailureSignal
    private val header = (
        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    internal fun contextChanged(responseId: String): ByteArray = ("event: response.failed\n" +
        """data: {"type":"response.failed","response":{"id":"$responseId","status":"failed","error":{"code":"stream_context_changed","message":"本次回复已中断，请核对当前进度后继续。"}}}""" +
        "\n\n").toByteArray()

    // OkHttp's callback and the cancelling CLI thread can outlive one another.
    // Reserve the wire before the first byte, never while waiting for a valid
    // frame. A cancellation revokes further writes without blocking on socket IO.
    internal class Delivery(val nowNanos: () -> Long, private val current: () -> Boolean) {
        constructor(current: () -> Boolean = { true }) : this(System::nanoTime, current)
        private enum class State { WAITING, STREAMING, REVOKED, CLOSED }
        private val state = AtomicReference(State.WAITING)
        @Volatile var completed = false
            private set

        fun markCompleted() { completed = true }

        fun begin() {
            check(current() && state.compareAndSet(State.WAITING, State.STREAMING))
        }

        fun checkWriting() {
            if (!current()) state.compareAndSet(State.STREAMING, State.REVOKED)
            check(state.get() == State.STREAMING)
        }

        // No content can be released from REVOKED. Only the original writer may
        // emit a fixed control event, and never after the outer caller closed it.
        fun claimRevocation(): Boolean = state.compareAndSet(State.REVOKED, State.CLOSED)

        // Returns true only to the winner of the still-uncommitted HTTP reply.
        fun claimError(): Boolean = state.getAndSet(State.CLOSED) == State.WAITING
    }

    @Throws(IOException::class)
    fun forward(source: BufferedSource, out: OutputStream, model: String) =
        forward(source, out, model, null)

    /** Supply the original Responses request to map flattened and hashed MCP tool names. */
    @Throws(IOException::class)
    fun forward(source: BufferedSource, out: OutputStream, model: String, request: JsonObject?,
                delivery: Delivery = Delivery()) =
        transfer(source, Turn(out, model, request, delivery, managed = true))

    /** A user-supplied Chat endpoint may resolve an alias or omit streamed usage. */
    @Throws(IOException::class)
    internal fun forwardChat(
        source: BufferedSource,
        out: OutputStream,
        model: String,
        request: JsonObject,
        delivery: Delivery,
        replay: ToolReasoningCache.Route? = null,
        packing: ChatToolPacking? = null,
        visibleTools: Set<String>? = null,
    ) = transfer(source, Turn(out, model, request, delivery, managed = false, replay = replay,
        packing = packing, visibleTools = visibleTools))

    /** Provider-native adapters write validated events directly, skipping synthetic Chat SSE. */
    internal fun forwardNative(
        out: OutputStream,
        model: String,
        request: JsonObject,
        delivery: Delivery,
        replay: ToolReasoningCache.Route?,
        consume: (NativeTurn) -> Unit,
    ) {
        val turn = Turn(out, model, request, delivery, managed = false, replay = replay)
        val writer = NativeTurn(
            textSink = turn::nativeText,
            startTool = turn::nativeToolStart,
            toolArgs = turn::nativeToolArguments,
            drainText = turn::drainBufferedText,
            progressSink = turn::progressIfIdle,
            truncatedSink = turn::truncated,
            finishSink = turn::nativeFinish,
            callCount = turn::nativeCallCount,
            isTerminal = { turn.terminal },
        )
        try {
            consume(writer)
            check(turn.terminal)
        } catch (io: IOException) {
            if (!turn.committed) {
                throw sanitized(io)
            }
            turn.fail(io)
        } catch (_: Exception) {
            if (!turn.committed) throw StreamFormatException(FAILURE)
            turn.fail()
        }
    }

    internal class NativeTurn internal constructor(
        private val textSink: (String) -> Unit,
        private val startTool: (String, String, String?) -> Int,
        private val toolArgs: (Int, String) -> Unit,
        private val drainText: (BufferedSource?) -> Unit,
        private val progressSink: () -> Unit,
        private val truncatedSink: () -> Nothing,
        private val finishSink: (Long?, Long?, Int?, Int?) -> Unit,
        private val callCount: () -> Int,
        private val isTerminal: () -> Boolean,
    ) {
        fun text(fragment: String) = textSink(fragment)
        fun toolStart(id: String, name: String, signature: String? = null) = startTool(id, name, signature)
        fun toolArguments(index: Int, fragment: String) = toolArgs(index, fragment)
        fun drainBufferedText(source: BufferedSource? = null) = drainText(source)
        fun progressIfIdle() = progressSink()
        fun truncated(): Nothing = truncatedSink()
        fun finish(input: Long?, output: Long?, cached: Int?, reasoning: Int?) =
            finishSink(input, output, cached, reasoning)
        val toolCount get() = callCount()
        val terminal get() = isTerminal()
    }

    /** Check the first available delimiter only, avoiding a full buffer scan on CRLF streams. */
    internal fun hasCompleteBufferedEvent(source: BufferedSource): Boolean {
        val buffer = source.buffer
        var start = 0L
        while (start < buffer.size) {
            val end = buffer.indexOfElement(lineEndings, start)
            if (end < 0 || end + 1 >= buffer.size) return false
            start = end + 1
            // A CRLF pair is one line ending, not an event boundary. Never request
            // another network byte to decide whether to flush already parsed text.
            if (buffer[end] == 13.toByte() && buffer[start] == 10.toByte()) start++
            if (start < buffer.size && (buffer[start] == 10.toByte() || buffer[start] == 13.toByte())) return true
        }
        return false
    }

    /** Scan the bytes that are already buffered before asking Okio for more.
     * A CR terminates the line immediately. Consume an optional LF on the next
     * iteration, so a CR-only sender never blocks on lookahead for a new frame. */
    internal fun lineLength(source: BufferedSource, limit: Long): Long {
        var start = 0L
        while (true) {
            val size = source.buffer.size
            if (size > start) {
                val end = source.buffer.indexOfElement(lineEndings, start)
                if (end >= 0) {
                    check(end < limit)
                    return end
                }
                check(size < limit)
                start = size
            }
            if (!source.request(start + 1)) return -1L
        }
    }

    private fun sanitized(io: IOException): IOException = when (io) {
        is java.net.SocketTimeoutException -> java.net.SocketTimeoutException(FAILURE)
        is StreamFormatException -> StreamFormatException(FAILURE)
        else -> IOException(FAILURE)
    }

    private fun transfer(source: BufferedSource, stream: Turn) {
        try {
            stream.read(source)
        } catch (io: IOException) {
            // Preserve genuine transport IO failures separately from protocol/schema errors, without leaking raw causes.
            if (!stream.committed) {
                if (io is StreamFormatException) throw stream.safeFailure()
                throw sanitized(io)
            }
            stream.fail(io)
        } catch (_: Exception) {
            // Never reflect JSON parser exceptions, input snippets or upstream error messages.
            if (!stream.committed) throw stream.safeFailure()
            stream.fail()
        }
    }

    private fun id(prefix: String) = prefix + UUID.randomUUID().toString().replace("-", "")

    /** Copy plain UTF-8 runs directly and preserve the existing JSON control escapes. */
    private fun okio.Buffer.writeEscaped(value: String) {
        var start = 0
        for (i in value.indices) {
            val c = value[i]
            if (c > '\u001F' && c != '"' && c != '\\') continue
            if (i > start) writeUtf8(value, start, i)
            when (c) {
                '"' -> writeUtf8("\\\"")
                '\\' -> writeUtf8("\\\\")
                '\b' -> writeUtf8("\\b")
                '\u000C' -> writeUtf8("\\f")
                '\n' -> writeUtf8("\\n")
                '\r' -> writeUtf8("\\r")
                '\t' -> writeUtf8("\\t")
                else -> writeUtf8("\\u").writeUtf8(c.code.toString(16).padStart(4, '0'))
            }
            start = i + 1
        }
        if (value.length > start) writeUtf8(value, start, value.length)
    }

    private fun JsonObject.string(key: String): String? = when (val value = this[key]) {
        null, JsonNull -> null
        else -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("type")
    }

    private fun JsonObject.count(key: String): Int? {
        val value = get(key) ?: return null
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
            ?: error("count")
    }

    private fun JsonObject.optionalObject(key: String): JsonObject? = when (val value = get(key)) {
        null, JsonNull -> null
        else -> value as? JsonObject ?: error("object")
    }

    private fun usage(raw: JsonObject, managed: Boolean, studio: Boolean): JsonObject {
        val input = checkNotNull(raw.count("prompt_tokens"))
        val reported = checkNotNull(raw.count("completion_tokens"))
        if (managed) check(input > 0 && reported > 0)
        check(input <= Int.MAX_VALUE - reported)
        val total = raw.count("total_tokens") ?: (input + reported)
        // AI Studio can include thinking in the total but only visible tokens
        // in completion_tokens. Keep the provider total without double-counting
        // reasoning or guessing how the unitemized tokens were spent.
        check(total == input + reported || studio && total > input + reported)
        val output = total - input
        val hit = raw.optionalObject("prompt_tokens_details")?.count("cached_tokens")
        val alternate = raw.count("prompt_cache_hit_tokens")
        check(hit == null || alternate == null || hit == alternate)
        val cached = hit ?: alternate
        val reasoning = raw.optionalObject("completion_tokens_details")?.count("reasoning_tokens")
        check(cached == null || cached <= input)
        check(reasoning == null || reasoning <= output)
        return buildJsonObject {
            put("input_tokens", input)
            put("output_tokens", output)
            put("total_tokens", input + output)
            if (cached != null) put("input_tokens_details", buildJsonObject { put("cached_tokens", cached) })
            if (reasoning != null) put("output_tokens_details", buildJsonObject { put("reasoning_tokens", reasoning) })
        }
    }

    private class Call(val callId: String) {
        val name = StringBuilder()
        val arguments = StringBuilder()
        var geminiSignature: String? = null
        val itemId = id("fc_")
    }

    private val chatTextPaths = listOf(
        "object", "model", "id", "error", "choices.0", "choices.1", "choices.0.index",
        "choices.0.error", "choices.0.finish_reason", "choices.0.delta.role",
        "choices.0.delta.content", "choices.0.delta.tool_calls", "choices.0.delta.error", "usage",
        "choices.0.delta.reasoning_content", "choices.0.delta.reasoning",
    )
    private val chatTextPlan = SseJsonDeltaFastPath.compile(chatTextPaths)

    private class Turn(
        private val out: OutputStream,
        private val model: String,
        private val request: JsonObject?,
        private val delivery: Delivery,
        private val managed: Boolean,
        private val replay: ToolReasoningCache.Route? = null,
        private val packing: ChatToolPacking? = null,
        private val visibleTools: Set<String>? = null,
    ) {
        var committed = false
            private set
        var terminal = false
            private set
        private val responseId = id("resp_")
        private val messageId = id("msg_")
        private val text = StringBuilder()
        private val pendingText = StringBuilder()
        private val calls = mutableListOf<Call>()
        private var upstreamId: String? = null
        private var upstreamModel: String? = null
        private val managedModel = if (managed) ManagedChatRoute.wireModel(model) else null
        private val studio = !managed && replay?.googleStudio == true
        private var finish: String? = null
        private var failureCode = "stream_interrupted"
        private var failureMessage = FAILURE
        fun safeFailure(): StreamFormatException {
            val stage = if (managed) ManagedFailureStage.entries.firstOrNull { it.streamCode == failureCode } else null
            return StreamFormatException(failureMessage, stage ?: ManagedFailureStage.RESPONSE)
        }

        private fun missingEnd() {
            if (!managed) return
            failureCode = "completion_truncated"
            failureMessage = if (calls.isEmpty()) {
                "模型回复在结束标记前中断。请核对已收到的内容后继续，未自动重发。"
            } else {
                "工具调用在结束标记前中断，本批工具未交给 CLI 执行。请核对之前的任务进度后继续。"
            }
        }

        private inline fun <T> checkedTools(block: () -> T): T {
            if (!managed) return block()
            return try {
                block()
            } catch (io: IOException) {
                throw io
            } catch (_: Exception) {
                interrupted(ManagedFailureStage.INVALID_TOOLS)
            }
        }
        private fun interrupted(stage: ManagedFailureStage): Nothing =
            interrupted(checkNotNull(stage.streamCode), checkNotNull(stage.hint))

        private fun interrupted(code: String, hint: String): Nothing {
            failureCode = code
            failureMessage = hint
            throw StreamFormatException(FAILURE)
        }
        private var tokens: JsonObject? = null
        private var reasoning: StringBuilder? = null
        private var reasoningTooLong = false
        private var remainingChars = MAX_CONTENT_CHARS
        private var lastFlush = delivery.nowNanos()

        private fun reserve(chars: Int) {
            check(chars <= remainingChars)
            remainingChars -= chars
        }

        private fun rememberReasoning(part: String?) {
            if (replay == null || reasoningTooLong || part == null) return
            // Match the replay cache's limit. An oversized continuation must
            // never turn into a truncated thought or a retained partial value.
            if ((reasoning?.length ?: 0) + part.length > MAX_EVENT) {
                reasoningTooLong = true
                reasoning = null
            } else {
                reasoning = (reasoning ?: StringBuilder()).append(part)
            }
        }

        private val fields = SseJsonDeltaFastPath.Cursor(chatTextPlan)
        private val eventBuffer = okio.Buffer()
        private val deltaPrefix = ("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"item_id\":\"" +
            messageId + "\",\"output_index\":0,\"content_index\":0,\"delta\":\"").encodeUtf8()

        private fun acceptChatTextFast(raw: String, from: Int): Boolean {
            if (terminal || finish != null || tokens != null || calls.isNotEmpty() || !fields.scan(raw, from)) return false
            val objectType = fields[0]
            val providerModel = fields[1]
            val providerId = fields[2]
            if (!fields[3].absentOrNull || !fields[4].present || fields[5].present ||
                !fields[7].absentOrNull || !fields[8].absentOrNull || !fields[10].stringOrNull ||
                !fields[11].absentOrNull || !fields[12].absentOrNull || !fields[13].absentOrNull ||
                !fields[14].stringOrNull || !fields[15].stringOrNull) return false
            if (fields[6].present && (fields[6].isString || fields[6].scalar != "0")) return false
            val role = fields[9]
            if (!role.present && !fields[10].present && !fields[14].present && !fields[15].present) return false
            if (!role.absentOrNull && role.string != "assistant" && (managed || role.string != "")) return false
            if (!objectType.absentOrNull && objectType.string != "chat.completion.chunk" &&
                (managed || (objectType.string != "" && objectType.string != "chat.completion"))) return false
            if (!providerModel.stringOrNull || !providerId.stringOrNull) return false
            val modelValue = providerModel.string
            val idValue = providerId.string
            if (managed) {
                if (modelValue != null && (modelValue != managedModel ||
                        (upstreamModel != null && upstreamModel != modelValue))) return false
                if (idValue != null && (idValue.isBlank() || idValue.length > 160 ||
                        (upstreamId != null && upstreamId != idValue))) return false
            } else if (!idValue.isNullOrBlank() && idValue.length > 256) return false
            if (!modelValue.isNullOrBlank()) upstreamModel = modelValue
            if (!idValue.isNullOrBlank()) upstreamId = idValue
            rememberReasoning(fields[14].string ?: fields[15].string)
            val fragment = fields[10].string
            // Match the AST branch: a private reasoning frame must not commit the HTTP response.
            if (fragment.isNullOrEmpty() && role.string.isNullOrEmpty()) return true
            begin()
            if (!fragment.isNullOrEmpty()) writeText(fragment)
            return true
        }

        fun nativeCallCount() = calls.size

        fun drainBufferedText(source: BufferedSource?) {
            // Reasoning, control and tool frames often have no pending display text.
            if (pendingText.isNotEmpty() && (source == null || !hasCompleteBufferedEvent(source))) {
                flushPendingText(true)
            }
        }

        fun nativeText(fragment: String) {
            if (fragment.isEmpty()) return
            begin()
            writeText(fragment)
        }

        fun nativeToolStart(callId: String, name: String, signature: String?): Int {
            check(!terminal && calls.size < MAX_CALLS && identifier.matches(name))
            check((if (managed) identifier else byokCallIdPattern).matches(callId))
            check(calls.none { it.callId == callId })
            begin()
            calls.add(Call(callId).also { it.name.append(name); it.geminiSignature = signature })
            return calls.lastIndex
        }

        fun nativeToolArguments(index: Int, fragment: String) {
            check(index in calls.indices)
            reserve(fragment.length)
            calls[index].arguments.append(fragment)
            check(calls[index].arguments.length <= MAX_EVENT)
        }

        fun nativeFinish(input: Long?, output: Long?, cached: Int?, reasoningTokens: Int?) {
            check(!terminal && (text.isNotEmpty() || calls.isNotEmpty()))
            if (input != null && output != null) {
                check(input in 0..Int.MAX_VALUE.toLong() && output in 0..Int.MAX_VALUE.toLong())
                check(input + output <= Int.MAX_VALUE)
                check(cached == null || cached >= 0 && cached <= input)
                check(reasoningTokens == null || reasoningTokens >= 0 && reasoningTokens <= output)
                tokens = buildJsonObject {
                    put("input_tokens", input.toInt())
                    put("output_tokens", output.toInt())
                    put("total_tokens", (input + output).toInt())
                    if (cached != null) put("input_tokens_details", buildJsonObject { put("cached_tokens", cached) })
                    if (reasoningTokens != null) put("output_tokens_details", buildJsonObject { put("reasoning_tokens", reasoningTokens) })
                }
            }
            finish = if (calls.isEmpty()) "stop" else "tool_calls"
            complete()
        }

        private fun emit(type: String, body: JsonObjectBuilder.() -> Unit) {
            val payload = buildJsonObject {
                put("type", type)
                body()
            }
            // Serialize the entire tree in one pass. Nested toString() calls copy the full reply at every level.
            val encoded = Json.encodeToString(JsonObject.serializer(), payload)
            delivery.checkWriting()
            eventBuffer.writeUtf8("event: ").writeUtf8(type).writeUtf8("\ndata: ")
                .writeUtf8(encoded).writeUtf8("\n\n")
            sendEvent(terminalEvent = type == "response.completed" || type == "response.failed")
        }

        // Avoid a second full string plus a contiguous byte array for every completed
        // message and tool item. Clear on failure so no partial frame can be replayed.
        private var wireBroken = false
        private inline fun writeDownstream(block: () -> Unit) {
            try {
                block()
            } catch (failure: Exception) {
                // Once a frame may be partial, appending another event would corrupt it.
                wireBroken = true
                throw failure
            }
        }

        private fun sendEvent(terminalEvent: Boolean = false) {
            try {
                delivery.checkWriting()
                writeDownstream {
                    if (out is LoopbackReply) out.writeStreamEvent(eventBuffer, terminalEvent)
                    else eventBuffer.writeTo(out)
                }
            } finally {
                eventBuffer.clear()
            }
        }

        private fun flush() {
            delivery.checkWriting()
            writeDownstream { out.flush() }
            lastFlush = delivery.nowNanos()
        }

        // Run on the reader only. No timer can write past cancellation, compete
        // with a tool batch or manufacture progress on a dead upstream socket.
        fun progressIfIdle() {
            if (delivery.nowNanos() - lastFlush < PROGRESS_NANOS) return
            if (!committed) {
                begin()
                return
            }
            if (pendingText.isNotEmpty()) {
                flushPendingText(true)
                return
            }
            emit("response.in_progress") {
                put("response", buildJsonObject {
                    put("id", responseId)
                    put("model", model)
                    put("status", "in_progress")
                })
            }
            flush()
        }

        private fun begin() {
            if (committed) return
            // Even a partially written header is irrevocable. Never let the outer proxy resend it.
            fun commit() {
                delivery.begin()
                committed = true
            }
            if (out is LoopbackReply) out.startStream(header, responseId, ::commit)
            else {
                commit()
                writeDownstream { out.write(header) }
            }
            emit("response.created") {
                put("response", buildJsonObject {
                    put("id", responseId)
                    put("model", model)
                    put("status", "in_progress")
                })
            }
            flush()
        }

        fun truncated(): Nothing = interrupted(
            "output_limit", "模型达到输出上限，回复尚未完成。请核对当前进度后分段继续。"
        )

        fun fail(io: IOException? = null) {
            if (terminal || wireBroken) return
            terminal = true
            if (io is java.net.SocketTimeoutException) {
                failureCode = "upstream_timeout"
                failureMessage = "等待模型继续返回内容超时。已保留收到的文字，请核对任务进度。未自动重发。"
            } else if (io != null && io !is StreamFormatException) {
                failureCode = "upstream_disconnected"
                failureMessage = "模型连接在结束标记前中断。请核对任务进度，未自动重发。"
            }
            try {
                flushPendingText(false)
                emit("response.failed") {
                    put("response", buildJsonObject {
                        put("id", responseId)
                        put("status", "failed")
                        put("error", buildJsonObject {
                            put("code", failureCode)
                            put("message", failureMessage)
                        })
                    })
                }
                if (out !is LoopbackReply) writeDownstream { out.flush() }
            } catch (_: Exception) {
                if (wireBroken || !delivery.claimRevocation()) return
                // A live CLI would otherwise get bare EOF if sharing or model consent
                // changed after response.created. This ID is generated here, never upstream.
                try {
                    if (out is LoopbackReply) out.finishStream()
                    else { out.write(contextChanged(responseId)); out.flush() }
                } catch (_: IOException) {
                    // The CLI has already disconnected. Never attempt another envelope.
                }
            }
        }

        private fun acceptFrame(data: SseEventData, event: String) {
            if (data.isEmpty()) {
                check(event != "done")
                return
            }
            val from = data.offset
            val raw = data.take()
            if (event in heartbeats) {
                // A ping must not swallow a provider error, a call, or accounting.
                val payload = raw.substring(from).trim()
                if (payload.isEmpty() || payload in heartbeats) return
                val body = Json.parseToJsonElement(payload) as JsonObject
                check(body.keys.all { it == "type" || it == "timestamp" || it == "time" })
                body.string("type")?.let { check(it in heartbeats) }
                return
            }
            if (event != "done" && acceptChatTextFast(raw, from)) return
            val payload = raw.substring(from).trim()
            when {
                payload == "[DONE]" -> complete()
                event == "done" -> error("terminal")
                payload.isEmpty() -> Unit
                else -> accept(Json.parseToJsonElement(payload) as JsonObject)
            }
        }

        fun read(source: BufferedSource) {
            var remaining = MAX_WIRE_BYTES
            var first = true
            var afterCr = false
            var eventSize = 0L
            var event = ""
            val data = SseEventData()
            while (remaining > 0) {
                if (afterCr && source.request(1) && source.buffer[0] == 10.toByte()) {
                    source.skip(1)
                    remaining--
                }
                val size = lineLength(source, minOf(remaining, MAX_EVENT - eventSize))
                if (size < 0) {
                    // Only a clean EOF can delimit a final text-only event. Tool
                    // batches still need a blank-line-terminated [DONE], and a
                    // managed reply must always carry both [DONE] and final usage.
                    missingEnd()
                    check(calls.isEmpty())
                    if (source.buffer.size > 0) {
                        val line = source.buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
                        check(line.startsWith("data:"))
                        data.append(line)
                    }
                    if (!data.isEmpty() || event.isNotEmpty()) acceptFrame(data, event)
                    if (!terminal) {
                        check(!managed && calls.isEmpty() && finish != null && text.isNotEmpty())
                        complete()
                    }
                    return
                }
                afterCr = source.buffer[size] == 13.toByte()
                eventSize += size + 1
                remaining -= size + 1
                val decoded = data.readLine(source, size)
                val line = if (first) decoded.removePrefix("\uFEFF") else decoded
                first = false
                when {
                    line.isEmpty() -> {
                        acceptFrame(data, event)
                        if (terminal) return
                        eventSize = 0L
                        event = ""
                        drainBufferedText(source)
                        progressIfIdle()
                    }
                    line.startsWith("data:") -> data.append(line)
                    line == "data" -> data.append("data:")
                    line.startsWith("event:") -> {
                        val name = line.substring(6).trim()
                        check(event.isEmpty() || event == name)
                        check(name.isEmpty() || name == "message" || name == "chat.completion.chunk" ||
                            name in heartbeats || name == "done" || (!managed && name == "delta"))
                        event = name
                    }
                    line.startsWith(':') || line.startsWith("id:") || line.startsWith("retry:") -> Unit
                    else -> error("frame")
                }
            }
            error("limit")
        }

        private fun accept(event: JsonObject) {
            if (managed && event["error"] is JsonObject) {
                // Use only known static categories. Never forward provider details.
                when ((event["error"] as JsonObject).string("code")) {
                    "completion_failed" -> interrupted(ManagedFailureStage.FAILED)
                    "completion_timeout" -> interrupted(ManagedFailureStage.TIMED_OUT)
                    "completion_truncated" -> interrupted(ManagedFailureStage.TRUNCATED)
                }
            }
            check((event["error"] ?: JsonNull) == JsonNull)
            event.string("object")?.let {
                check(it == "chat.completion.chunk" || (!managed && (it.isEmpty() || it == "chat.completion")))
            }
            // Keep provider aliases local and reject a splice between different streams.
            event.string("model")?.let { value ->
                if (managed) {
                    check(value == managedModel)
                    check(value.isNotBlank() && (upstreamModel == null || upstreamModel == value))
                    upstreamModel = value
                } else if (value.isNotBlank()) {
                    upstreamModel = value
                }
            }
            event.string("id")?.let { value ->
                if (managed) {
                    check(value.isNotBlank() && value.length <= 160 && (upstreamId == null || upstreamId == value))
                    upstreamId = value
                } else if (value.isNotBlank()) {
                    check(value.length <= 256)
                    upstreamId = value
                }
            }
            val counts = event.optionalObject("usage")?.takeUnless { !managed && it.isEmpty() }
            val choicesElem = event["choices"]
            val choices = when {
                choicesElem is JsonArray -> choicesElem
                !managed && (choicesElem == null || choicesElem is JsonNull) &&
                    (counts != null || event.string("type").orEmpty() in heartbeats) -> JsonArray(emptyList())
                else -> error("choices")
            }
            if (choices.isEmpty()) {
                // Azure / OneAPI / NewAPI / OpenRouter frequently emit leading empty-choices metadata frames.
                if (!managed && finish == null && (counts == null || studio)) return
                check(finish != null)
                // Some Chat endpoints still send the empty usage trailer even
                // when token accounting was not requested or is unavailable.
                if (!managed && counts == null) return
                acceptUsage(checkNotNull(counts))
                return
            }
            if (finish != null) {
                if (!managed && counts != null && choices.size == 1) {
                    val trailer = choices.single() as JsonObject
                    check((trailer.count("index") ?: 0) == 0 && (trailer["error"] ?: JsonNull) == JsonNull)
                    check(trailer.string("finish_reason").let { it.isNullOrEmpty() || it == finish })
                    check((trailer["message"] ?: JsonNull) == JsonNull)
                    trailer.optionalObject("delta")?.let { delta ->
                        check(delta.all { (key, value) ->
                            value == JsonNull || key in setOf("content", "role", "reasoning_content", "reasoning") &&
                                value == JsonPrimitive("") || key == "tool_calls" && value is JsonArray && value.isEmpty()
                        })
                    }
                    acceptUsage(counts)
                    return
                }
                error("after_finish")
            }
            val choice = if (managed || choices.size == 1) {
                choices.single() as JsonObject
            } else {
                choices.mapNotNull { it as? JsonObject }.firstOrNull { (it.count("index") ?: 0) == 0 }
                    ?: choices.first() as JsonObject
            }
            check((choice.count("index") ?: 0) == 0 && (choice["error"] ?: JsonNull) == JsonNull)
            val delta = if (managed) choice["delta"] as JsonObject
                else choice.optionalObject("delta") ?: JsonObject(emptyMap())
            check((delta["error"] ?: JsonNull) == JsonNull)
            val role = delta.string("role")?.takeIf { managed || it.isNotEmpty() }
            check(role == null || role == "assistant")
            val fragment = delta.string("content")
            if (replay != null) rememberReasoning(delta.string("reasoning_content") ?: delta.string("reasoning"))
            val parts = checkedTools {
                val value = delta["tool_calls"]
                if (value == null || value == JsonNull) return@checkedTools null
                check(value is JsonArray && value.size <= MAX_CALLS)
                // Parallel calls may first appear out of order in one chunk.
                // Stable sorting preserves continuation order for the same index.
                // appendCall still rejects any gap, missing index or ID conflict.
                // On custom endpoints preserve wire order when any ownership
                // is implicit. Only explicit indices can safely reorder a batch.
                val ordered = if (value.size > 1 && (managed || value.all { it is JsonObject && "index" in it })) {
                    value.sortedBy { checkNotNull((it as JsonObject).count("index")) }
                } else value
                for (part in ordered) appendCall(part as JsonObject)
                value
            }
            finish = choice.string("finish_reason")?.takeIf { managed || it.isNotEmpty() }
            // Some Gemini Chat relays pass through the native enum spelling.
            // An uppercase STOP is text-only here.
            if (!managed && model.contains("gemini", ignoreCase = true)) {
                when (finish) {
                    "FINISH_REASON_UNSPECIFIED" -> finish = null
                    "STOP" -> if (calls.isEmpty()) finish = "stop"
                    "MAX_TOKENS" -> truncated()
                }
            }
            when (finish) {
                "length" -> interrupted(ManagedFailureStage.OUTPUT_LIMIT)
                "content_filter" -> interrupted(ManagedFailureStage.FILTERED)
            }
            val validFinish = when {
                finish == null -> true
                // AI Studio's Chat SSE can terminate a tool delta with lower-case
                // stop. Still require [DONE] and validate the entire batch.
                calls.isNotEmpty() -> finish == "tool_calls" || studio && finish == "stop"
                managed -> finish == "stop"
                else -> finish in setOf("stop", "end_turn", "stop_sequence")
            }
            if (managed && (calls.isNotEmpty() || finish == "tool_calls")) {
                checkedTools { check(validFinish) }
            } else check(validFinish)
            // Several Chat gateways attach running estimates to each token. Only
            // final usage is attributable to this turn.
            if (counts != null && (managed || finish != null)) {
                check(finish != null)
                acceptUsage(counts)
            }
            // Sanitized hidden reasoning may produce empty deltas. Wait for a useful
            // first frame, never expose provider reasoning or unknown fields.
            if (role == null && fragment.isNullOrEmpty() && parts.isNullOrEmpty() && finish == null) return
            if (finish != null) check(text.isNotEmpty() || !fragment.isNullOrEmpty() || calls.isNotEmpty())
            begin()
            if (!fragment.isNullOrEmpty()) writeText(fragment)
        }

        private fun acceptUsage(counts: JsonObject) {
            // Some providers send the same final counts both on the stop
            // chunk and in an empty choices trailer. Never sum or overwrite.
            val finalUsage = usage(counts, managed, studio)
            check(tokens == null || tokens == finalUsage)
            tokens = finalUsage
        }

        private fun appendCall(part: JsonObject) {
            ChatCompletionValidation.requireToolFragment(part)
            flushPendingText(true)
            val callId = part.string("id")?.takeIf { managed || it.isNotEmpty() }
            val index = part.count("index") ?: if (!managed) {
                // An unindexed argument must have exactly one possible owner.
                // IDs on continuations refer to the same call, never a new one.
                if (callId == null) {
                    check(calls.size == 1)
                    0
                } else calls.indexOfFirst { it.callId == callId }.takeIf { it >= 0 } ?: calls.size
            } else {
                error("index")
            }
            check(index < MAX_CALLS && index <= calls.size)
            part.string("type")?.takeIf { managed || it.isNotEmpty() }?.let { check(it == "function") }
            if (index == calls.size) {
                val idRegex = if (managed) identifier else byokCallIdPattern
                check(callId != null && idRegex.matches(callId) && calls.none { it.callId == callId })
                calls.add(Call(callId))
            } else {
                // Some Chat endpoints repeat the same id (or empty string on BYOK) on argument fragments.
                check(callId == null || !managed && calls[index].callId == callId)
            }
            val call = calls[index]
            if (studio) {
                val google = part.optionalObject("extra_content")?.optionalObject("google")
                google?.string("thought_signature")?.takeIf { it.isNotBlank() }?.let { sig ->
                    check(call.geminiSignature == null || call.geminiSignature == sig)
                    if (call.geminiSignature == null) reserve(sig.length)
                    call.geminiSignature = sig
                }
            }
            val fn = if (managed) part["function"] as JsonObject else part.optionalObject("function") ?: return
            ChatCompletionValidation.requireToolFragment(fn)
            fn.string("name")?.let { call.name.append(it) }
            fn.string("arguments")?.let {
                reserve(it.length)
                call.arguments.append(it)
            }
            check(call.name.length <= 64 && call.arguments.length <= MAX_EVENT)
        }

        fun flushPendingText(flush: Boolean) {
            if (pendingText.isEmpty()) return
            val fragment = pendingText.toString()
            pendingText.setLength(0)
            eventBuffer.write(deltaPrefix).writeEscaped(fragment)
            eventBuffer.writeUtf8("\"}\n\n")
            sendEvent()
            if (flush) flush()
        }

        private fun writeText(fragment: String) {
            reserve(fragment.length)
            val first = text.isEmpty()
            if (first) {
                emit("response.output_item.added") {
                    put("output_index", 0)
                    put("item", buildJsonObject {
                        put("type", "message")
                        put("id", messageId)
                        put("role", "assistant")
                        put("status", "in_progress")
                        put("content", JsonArray(emptyList()))
                    })
                }
            }
            text.append(fragment)
            pendingText.append(fragment)
            // The first token remains visible immediately. Subsequent tokens are
            // drained/coalesced by read() from the already buffered source.
            if (first || pendingText.length >= 1024) flushPendingText(true)
        }

        private fun finishText(hasTools: Boolean): JsonObject {
            val full = text.toString()
            emit("response.output_text.done") {
                put("item_id", messageId)
                put("output_index", 0)
                put("content_index", 0)
                put("text", full)
            }
            return buildJsonObject {
                put("type", "message")
                put("id", messageId)
                // Tool calls may arrive after text. Do not hold the first delta to infer a phase.
                desktopReplyPhase(request, hasTools)?.let { put("phase", it) }
                put("role", "assistant")
                put("status", "completed")
                put("content", JsonArray(listOf(buildJsonObject {
                    put("type", "output_text")
                    put("text", full)
                })))
            }
        }

        private fun complete() {
            if (managed && finish == null) {
                missingEnd()
                throw safeFailure()
            }
            check(committed && !terminal && finish != null)
            flushPendingText(true)
            if (managed && tokens == null) {
                interrupted(ManagedFailureStage.MISSING_USAGE)
            }
            // Legacy streams can omit the model. A newly selected alias must be confirmed
            // before publishing any tool calls, even when the usage frame omits its model.
            if (managed && managedModel != Service.MODEL) check(upstreamModel == managedModel)
            val tools = checkedTools {
                val batch = validatedTools()
                if (request != null) ChatToolConstraints.validate(request, batch)
                batch
            }
            publish(tools)
        }

        private fun validatedTools(): List<JsonObject> {
            val catalog = if (request != null && calls.isNotEmpty()) SolEmbeddedAgentRuntime.toolCatalog(request) else null
            return calls.map { call ->
                val packed = packing?.unwrap(call.name.toString(), call.arguments.toString())
                val name = packed?.first ?: call.name.toString()
                val rawArguments = packed?.second ?: call.arguments.toString()
                check(identifier.matches(name))
                val tool = catalog?.let { checkNotNull(SolEmbeddedAgentRuntime.resolveWireTool(it, name)) }
                if (visibleTools != null) check(catalog?.any { (key, entry) -> entry === tool && key in visibleTools } == true)
                if (name == ChatPatch.NAME) checkNotNull(tool)
                val parameters = tool?.schema?.optionalObject("parameters")
                val arguments = if (!managed && rawArguments.isBlank()) {
                    // Only infer {} for explicitly parameterless tools. A lost
                    // fragment for a parameterized tool must not invoke defaults.
                    check(parameters == null || parameters.keys.all { it in setOf("type", "properties", "required", "additionalProperties") } &&
                        parameters.optionalObject("properties").isNullOrEmpty())
                    "{}"
                } else rawArguments
                val parsed = ChatCompletionValidation.requireArguments(arguments)
                parameters?.get("required")?.let { required ->
                    for (key in required as JsonArray) {
                        check(key is JsonPrimitive && key.isString && key.content in parsed)
                    }
                }
                val patch = if (tool?.custom == true)
                    tool.customInput(arguments, call.callId, checkNotNull(request)) else null
                buildJsonObject {
                    put("type", if (patch == null) "function_call" else "custom_tool_call")
                    put("id", call.itemId)
                    put("call_id", call.callId)
                    put("name", tool?.name ?: name)
                    tool?.group?.let { put("namespace", it) }
                    if (patch == null) put("arguments", arguments) else put("input", patch)
                    put("status", "completed")
                }
            }
        }

        private fun publish(tools: List<JsonObject>) {
            // Never cache partial or rejected batches. A missing field must clear
            // stale continuation data if the provider reuses a call identifier.
            if (replay != null && tools.isNotEmpty()) {
                delivery.checkWriting()
                replay.remember(calls.map { it.callId }, reasoning?.let { JsonPrimitive(it.toString()) })
                if (studio || calls.any { it.geminiSignature != null }) {
                    for (call in calls) replay.rememberGeminiSignature(call.callId, call.geminiSignature)
                }
            }
            val items = mutableListOf<JsonObject>()
            fun done(item: JsonObject) {
                emit("response.output_item.done") {
                    put("output_index", items.size)
                    put("item", item)
                }
                items.add(item)
            }
            if (text.isNotEmpty()) done(finishText(tools.isNotEmpty()))
            for (item in tools) {
                val custom = item["type"] == JsonPrimitive("custom_tool_call")
                val field = if (custom) "input" else "arguments"
                val topic = if (custom) "custom_tool_call_input" else "function_call_arguments"
                val start = JsonObject(item + mapOf(
                    field to JsonPrimitive(""),
                    "status" to JsonPrimitive("in_progress"),
                ))
                emit("response.output_item.added") {
                    put("output_index", items.size)
                    put("item", start)
                }
                emit("response.$topic.delta") {
                    put("item_id", item.getValue("id"))
                    put("output_index", items.size)
                    put("delta", item.getValue(field))
                }
                emit("response.$topic.done") {
                    put("item_id", item.getValue("id"))
                    put("output_index", items.size)
                    put(field, item.getValue(field))
                }
                done(item)
            }
            emit("response.completed") {
                put("response", buildJsonObject {
                    put("id", responseId)
                    put("model", model)
                    put("status", "completed")
                    put("output", JsonArray(items))
                    tokens?.let { put("usage", it) }
                })
            }
            // sendEvent already checked this terminal frame. Once written, finish
            // flushing that same frame even if the grant changes during the write.
            terminal = true
            if (out !is LoopbackReply) writeDownstream { out.flush() }
            delivery.markCompleted()
        }
    }
}
