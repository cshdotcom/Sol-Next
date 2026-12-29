// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.json.SseJsonDeltaFastPath
import java.io.OutputStream
import java.util.UUID
import kotlinx.serialization.json.*
import okio.BufferedSource

/** Pull native events on the HTTP reader thread. The Chat bridge owns delivery and tool validation. */
internal object MobileProviderStream {
    private const val MAX_ANTHROPIC_BYTES = 8L * 1024 * 1024
    private const val MAX_EVENT = 2L * 1024 * 1024

    fun forward(
        gemini: Boolean,
        source: BufferedSource,
        out: OutputStream,
        model: String,
        request: JsonObject,
        delivery: ManagedResponsesStream.Delivery,
        replay: ToolReasoningCache.Route? = null,
    ) {
        ManagedResponsesStream.forwardNative(out, model, request, delivery, replay) { writer ->
            val adapter = if (gemini) Gemini(source, writer) else Anthropic(source, replay, writer)
            adapter.consume()
        }
    }

    // A relay may ignore alt=sse. Apply the same STOP, tool, usage and safety
    // validation to its one JSON object. Never resend a successful HTTP request.
    fun forwardGeminiJson(
        body: JsonObject,
        out: OutputStream,
        model: String,
        request: JsonObject,
        delivery: ManagedResponsesStream.Delivery,
        replay: ToolReasoningCache.Route? = null,
    ) = ManagedResponsesStream.forwardNative(out, model, request, delivery, replay) { writer ->
        check((body["error"] ?: JsonNull) == JsonNull)
        Gemini(okio.Buffer(), writer).accept(null, body)
    }

    private fun JsonObject.string(key: String): String? = when (val value = get(key)) {
        null, JsonNull -> null
        else -> value.jsonPrimitive.also { check(it.isString) }.content
    }

    private fun JsonObject.count(key: String): Int? {
        val value = get(key)?.jsonPrimitive ?: return null
        check(!value.isString)
        return value.int.also { check(it >= 0) }
    }

    private fun usage(input: Long?, output: Long?, cached: Int?, reasoning: Int? = null): JsonObject? {
        if (input == null || output == null) return null
        check(input + output <= Int.MAX_VALUE)
        return buildJsonObject {
            put("prompt_tokens", input)
            put("completion_tokens", output)
            put("total_tokens", input + output)
            if (cached != null) putJsonObject("prompt_tokens_details") { put("cached_tokens", cached) }
            if (reasoning != null) putJsonObject("completion_tokens_details") { put("reasoning_tokens", reasoning) }
        }
    }

    private abstract class Adapter(
        private val source: BufferedSource,
        protected val writer: ManagedResponsesStream.NativeTurn,
        private val maxBytes: Long = MAX_ANTHROPIC_BYTES,
    ) {
        private var remaining = maxBytes
        private var afterCr = false
        private var done = false
        private val eventData = SseEventData()
        protected var calls = 0
            private set

        fun consume() { while (!done) nextEvent() }

        // A clean EOF may delimit a final, complete text-only Gemini STOP JSON object.
        // Never infer tool completion, accept a partial object, or recover on a socket error.
        protected open fun textEnd(body: JsonObject) = false

        private fun dispatch(event: String?, eof: Boolean) {
            if (!eventData.isEmpty()) {
                val from = eventData.offset
                val rawEvent = eventData.take()
                if (eof || !acceptFast(event, rawEvent, from)) {
                    val body = Json.parseToJsonElement(rawEvent.substring(from)).jsonObject
                    check((body["error"] ?: JsonNull) == JsonNull)
                    if (eof) check(calls == 0 && textEnd(body))
                    accept(event, body)
                }
            } else check(event == null || event == "ping")
            if (eof) check(done)
            if (!done) {
                if (!ManagedResponsesStream.hasCompleteBufferedEvent(source)) writer.drainBufferedText()
                // Only real provider frames can refresh the local stream. Do not echo thoughts.
                writer.progressIfIdle()
            }
        }

        // Bound the native input too, including discarded thoughts, signatures and comments.
        private fun nextEvent() {
            var size = 0L
            var event: String? = null
            while (true) {
                val followedCrLf = afterCr && source.request(1) && source.buffer[0] == 10.toByte()
                if (followedCrLf) {
                    source.skip(1)
                    remaining--
                    size++
                }
                check(remaining > 0 && size < MAX_EVENT)
                val length = ManagedResponsesStream.lineLength(source, minOf(remaining, MAX_EVENT - size))
                if (length < 0) {
                    if (source.buffer.size > 0) {
                        val line = source.buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
                        check(line.startsWith("data:"))
                        eventData.append(line)
                    }
                    dispatch(event, eof = true)
                    return
                }
                afterCr = source.buffer[length] == 13.toByte()
                val raw = eventData.readLine(source, length)
                val line = if (remaining == maxBytes) raw.removePrefix("\uFEFF") else raw
                size += length + 1
                remaining -= length + 1
                when {
                    line.isEmpty() -> {
                        // With CRLF framing a final bare CR is an incomplete
                        // delimiter. Never publish an action on that boundary.
                        // A CR-only stream does not need this lookahead.
                        if (followedCrLf && afterCr && calls > 0)
                            check(source.request(1) && source.buffer[0] == 10.toByte())
                        dispatch(event, eof = false)
                        return
                    }
                    line.startsWith("data:") -> eventData.append(line)
                    line.startsWith("event:") -> {
                        check(event == null)
                        event = line.substring(6).trim()
                    }
                    line.startsWith(':') || line.startsWith("id:") || line.startsWith("retry:") -> Unit
                    else -> error("frame")
                }
            }
        }

        protected abstract fun accept(event: String?, body: JsonObject)

        protected abstract fun acceptFast(event: String?, raw: String, from: Int): Boolean

        protected fun text(part: String) {
            if (part.isNotEmpty()) writer.text(part)
        }

        protected fun toolStart(id: String, name: String, signature: String? = null): Int {
            check(writer.toolCount < 128)
            calls++
            return writer.toolStart(id, name, signature)
        }

        protected fun finish(input: Long?, output: Long?, cached: Int?, reasoning: Int? = null) {
            writer.finish(input, output, cached, reasoning)
            done = true
        }
    }

    private val anthropicPlan = SseJsonDeltaFastPath.compile(
        listOf("type", "index", "delta.type", "delta.text", "error", "delta.error", "delta.thinking", "delta.signature"),
    )
    private val geminiPlan = SseJsonDeltaFastPath.compile(listOf(
        "candidates.0.content.parts.0.text", "candidates.0.content.parts.1", "candidates.1",
        "candidates.0.finishReason", "candidates.0.content.parts.0.functionCall",
        "candidates.0.content.parts.0.thought", "usageMetadata", "error", "candidates.0.index",
        "candidates.0.error", "candidates.0.content.role", "promptFeedback", "responseId",
        "candidates.0.content.parts.0.thoughtSignature", "candidates.0.content.parts.0.thought_signature",
    ))

    private class Anthropic(
        source: BufferedSource,
        private val replay: ToolReasoningCache.Route? = null,
        writer: ManagedResponsesStream.NativeTurn,
    ) : Adapter(source, writer) {
        private val fields = SseJsonDeltaFastPath.Cursor(anthropicPlan)
        private var started = false
        private var stopped = false
        private var index = 0
        private var block: String? = null
        private var initialInput: JsonObject? = null
        private var fragmented = false
        private var counts = JsonObject(emptyMap())
        private var thinkingText: StringBuilder? = null
        private var thinkingSignature: StringBuilder? = null
        private val signedThinkingBlocks = mutableListOf<JsonObject>()
        private val toolCallIds = mutableListOf<String>()
        private var activeTool = -1

        override fun acceptFast(event: String?, raw: String, from: Int): Boolean {
            if (!started || stopped || (block != "text" && block != "thinking") ||
                (event != null && event != "message" && event != "content_block_delta")) return false
            if (!fields.scan(raw, from) || fields[0].string != "content_block_delta" || fields[1].isString ||
                fields[1].scalar?.toIntOrNull() != index || fields[4].present || fields[5].present) return false
            when (fields[2].string) {
                "text_delta" -> {
                    if (block != "text") return false
                    text(fields[3].string ?: return false)
                }
                "thinking_delta" -> {
                    if (block != "thinking") return false
                    val part = fields[6].string ?: return false
                    thinkingText?.append(part)
                }
                "signature_delta" -> {
                    if (block != "thinking") return false
                    val part = fields[7].string ?: return false
                    thinkingSignature?.append(part)
                }
                else -> return false
            }
            return true
        }

        override fun accept(event: String?, body: JsonObject) {
            val type = checkNotNull(body.string("type"))
            check(event == null || event == "message" || event == type)
            if (type == "ping") return
            if (type == "message_start") {
                check(!started)
                val message = body.getValue("message").jsonObject
                message.string("role")?.let { check(it == "assistant") }
                // Use cumulative output_tokens from message_delta, never the initial estimate.
                message["usage"]?.jsonObject?.let { counts = JsonObject(it - "output_tokens") }
                started = true
                return
            }
            check(started && (!stopped || type == "message_stop"))
            when (type) {
                "content_block_start" -> {
                    check(block == null && body.count("index") == index)
                    val part = body.getValue("content_block").jsonObject
                    block = part.string("type")
                    when (block) {
                        "text" -> text(part.string("text").orEmpty())
                        "tool_use" -> {
                            // The empty input at block start is a placeholder for partial_json.
                            initialInput = part["input"]?.jsonObject
                            fragmented = false
                            val id = checkNotNull(part.string("id"))
                            toolCallIds += id
                            activeTool = toolStart(id, checkNotNull(part.string("name")))
                        }
                        "thinking" -> {
                            if (replay != null) {
                                thinkingText = StringBuilder(part.string("thinking").orEmpty())
                                thinkingSignature = StringBuilder(part.string("signature").orEmpty())
                            }
                        }
                        "redacted_thinking" -> {
                            if (replay != null) {
                                part.string("data")?.takeIf { it.isNotEmpty() }?.let { data ->
                                    signedThinkingBlocks += buildJsonObject {
                                        put("type", "redacted_thinking")
                                        put("data", data)
                                    }
                                }
                            }
                        }
                        else -> error("block")
                    }
                }
                "content_block_delta" -> {
                    check(body.count("index") == index)
                    val delta = body.getValue("delta").jsonObject
                    when (delta.string("type")) {
                        "text_delta" -> {
                            check(block == "text")
                            text(checkNotNull(delta.string("text")))
                        }
                        "input_json_delta" -> {
                            check(block == "tool_use" && initialInput.isNullOrEmpty())
                            val fragment = checkNotNull(delta.string("partial_json"))
                            if (fragment.isNotEmpty()) {
                                fragmented = true
                                writer.toolArguments(activeTool, fragment)
                            }
                        }
                        "thinking_delta" -> {
                            check(block == "thinking")
                            if (replay != null) delta.string("thinking")?.let { thinkingText?.append(it) }
                        }
                        "signature_delta" -> {
                            check(block == "thinking")
                            if (replay != null) delta.string("signature")?.let { thinkingSignature?.append(it) }
                        }
                        "citations_delta" -> check(block == "text")
                        else -> error("delta")
                    }
                }
                "content_block_stop" -> {
                    check(block != null && body.count("index") == index)
                    if (block == "tool_use" && !fragmented) {
                        writer.toolArguments(activeTool, (initialInput ?: JsonObject(emptyMap())).toString())
                    }
                    if (block == "thinking" && replay != null) {
                        val sig = thinkingSignature?.toString().orEmpty()
                        val thought = thinkingText?.toString().orEmpty()
                        if (sig.isNotBlank()) {
                            signedThinkingBlocks += buildJsonObject {
                                put("type", "thinking")
                                put("thinking", thought)
                                put("signature", sig)
                            }
                        }
                        thinkingText = null
                        thinkingSignature = null
                    }
                    initialInput = null
                    block = null
                    index++
                }
                "message_delta" -> {
                    check(block == null)
                    body["usage"]?.jsonObject?.let { counts = JsonObject(counts + it) }
                    body.getValue("delta").jsonObject.string("stop_reason")?.let { reason ->
                        check(if (calls == 0) reason in setOf("end_turn", "stop_sequence", "max_tokens") else reason == "tool_use")
                        stopped = true
                    }
                }
                "message_stop" -> {
                    check(stopped && block == null)
                    if (replay != null && toolCallIds.isNotEmpty() && signedThinkingBlocks.isNotEmpty()) {
                        replay.rememberAnthropicThinking(toolCallIds, signedThinkingBlocks.toList())
                    }
                    val cached = counts.count("cache_read_input_tokens")
                    val input = counts.count("input_tokens")?.let {
                        it.toLong() + (cached ?: 0) + (counts.count("cache_creation_input_tokens") ?: 0)
                    }
                    finish(input, counts.count("output_tokens")?.toLong(), cached)
                }
                else -> error("event")
            }
        }
    }

    private class Gemini(
        source: BufferedSource,
        writer: ManagedResponsesStream.NativeTurn,
    ) : Adapter(source, writer, ManagedResponsesStream.MAX_WIRE_BYTES) {
        private val fields = SseJsonDeltaFastPath.Cursor(geminiPlan)
        private var responseId: String? = null
        private var pendingUsage: JsonObject? = null

        override fun textEnd(body: JsonObject): Boolean {
            val candidate = body["candidates"]?.jsonArray?.singleOrNull()?.jsonObject ?: return false
            return candidate.string("finishReason") == "STOP" &&
                candidate["content"]?.jsonObject?.get("parts")?.jsonArray.orEmpty().all {
                    val part = it.jsonObject
                    "functionCall" !in part && "function_call" !in part
                }
        }

        override fun acceptFast(event: String?, raw: String, from: Int): Boolean {
            if ((event != null && event != "message") || !fields.scan(raw, from)) return false
            val fragment = fields[0].string ?: return false
            if (fields[1].present || fields[2].present || fields[3].present || fields[4].present ||
                fields[6].present || fields[7].present || fields[11].present || fields[13].present || fields[14].present) return false
            val thought = fields[5]
            if (thought.isString || (thought.present && thought.scalar != "true" && thought.scalar != "false")) return false
            val candidateIndex = fields[8]
            if (candidateIndex.present && (candidateIndex.isString || candidateIndex.scalar != "0")) return false
            if (!fields[9].absentOrNull || (!fields[10].absentOrNull && fields[10].string != "model")) return false
            if (!fields[12].absentOrNull) {
                val id = fields[12].string ?: return false
                if (responseId != null && responseId != id) return false
                responseId = id
            }
            if (fragment.isNotEmpty()) pendingUsage = null
            if (thought.scalar != "true") text(fragment)
            return true
        }

        public override fun accept(event: String?, body: JsonObject) {
            check(event == null || event == "message")
            check(body["promptFeedback"]?.jsonObject?.string("blockReason") == null)
            body.string("responseId")?.let {
                check(responseId == null || responseId == it)
                responseId = it
            }
            val candidates = body["candidates"]?.jsonArray
            if (candidates.isNullOrEmpty()) {
                check("usageMetadata" in body || "promptFeedback" in body)
                // A usage-only frame can precede a separate STOP. It never
                // authorizes completion and is stale if generation continues.
                (body["usageMetadata"] as? JsonObject)?.let { pendingUsage = it }
                return
            }
            val candidate = candidates.single().jsonObject
            check((candidate.count("index") ?: 0) == 0 && (candidate["error"] ?: JsonNull) == JsonNull)
            val content = candidate["content"]?.jsonObject
            content?.string("role")?.let { check(it == "model") }
            for (element in content?.get("parts")?.jsonArray.orEmpty()) {
                val part = element.jsonObject
                val partSig = part.string("thoughtSignature")?.takeIf { it.isNotBlank() }
                    ?: part.string("thought_signature")?.takeIf { it.isNotBlank() }
                if (!part.string("text").isNullOrEmpty() || "functionCall" in part) pendingUsage = null
                val thought = part["thought"]?.jsonPrimitive
                if (thought != null) {
                    check(!thought.isString)
                    if (thought.boolean) continue
                }
                part.string("text")?.let { text(it) }
                part["functionCall"]?.jsonObject?.let { call ->
                    // This route requests complete functionCall objects, never partial arguments.
                    check("partialArgs" !in call && "willContinue" !in call)
                    val id = call.string("id") ?: "call_${UUID.randomUUID()}"
                    // A signature belongs to this exact part. In a parallel
                    // batch only the first call normally has one.
                    val toolIndex = toolStart(id, checkNotNull(call.string("name")), partSig)
                    writer.toolArguments(toolIndex, call["args"]?.jsonObject?.toString() ?: "{}")
                }
            }
            val reason = candidate.string("finishReason")?.takeIf { it.isNotEmpty() } ?: return
            if (reason == "FINISH_REASON_UNSPECIFIED") return
            if (reason == "MAX_TOKENS") writer.truncated()
            check(reason == "STOP")
            val counts = (body["usageMetadata"] as? JsonObject) ?: pendingUsage
            val thoughts = counts?.count("thoughtsTokenCount")
            val input = counts?.count("promptTokenCount")?.let {
                it.toLong() + (counts.count("toolUsePromptTokenCount") ?: 0)
            }
            val output = counts?.count("candidatesTokenCount")?.let { it.toLong() + (thoughts ?: 0) }
            finish(input, output, counts?.count("cachedContentTokenCount"), thoughts)
        }
    }
}
