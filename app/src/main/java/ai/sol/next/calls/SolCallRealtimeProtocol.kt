/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.calls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import kotlin.math.abs

data class VolcRealtimeConfig(
    val systemPrompt: String = "",
    val speaker: String = DEFAULT_SPEAKER,
    val model: String = MODEL,
    val enablePhoneDtmf: Boolean = false,
    val protocol: CallVoiceProtocol = CallVoiceProtocol.VOLC_DUPLEX,
) {
    init {
        require(systemPrompt.length <= MAX_PROMPT_CHARS) { "Realtime system prompt is too long" }
        require(speaker.isNotBlank() && speaker.length <= 128) { "Invalid realtime speaker" }
        require(model.isNotBlank() && model.length <= 128 && model.all { it.code in 33..126 }) { "Invalid realtime model" }
    }

    companion object {
        const val MODEL = "1.2.6.1"
        const val DEFAULT_SPEAKER = "zh_female_vv_jupiter_bigtts"
        private const val MAX_PROMPT_CHARS = 16_384
    }
}

/** Volcengine Seeduplex 3.0 JSON WebSocket text protocol with Base64 PCM. */
object VolcRealtimeProtocol {
    const val ENDPOINT = "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue"
    const val RESOURCE = "volc.speech.dialog"
    const val LEGACY_APP_KEY = "PlgvMymc7f3tQnJ6" // Fixed public protocol identifier, not a user secret.
    const val INPUT_RATE = 16_000
    const val OUTPUT_RATE = 24_000
    const val CHUNK_BYTES = 640 // 20 ms of 16 kHz mono s16le.
    const val MAX_INPUT_BYTES = 5 * CHUNK_BYTES
    const val MAX_FRAME_CHARS = 72 * 1024
    private const val MAX_OUTPUT_BYTES = OUTPUT_RATE * 2

    const val SESSION_CREATED = "session.created"
    const val SESSION_UPDATED = "session.updated"
    const val FUNCTION_CALL = "response.function_call_arguments.done"
    const val DTMF_FUNCTION = "send_dtmf"
    const val MAX_DTMF_DIGITS = 32
    const val MAX_FUNCTION_CALLS = 128
    const val MAX_FUNCTION_BATCH = 8
    const val MAX_FUNCTION_ARGUMENT_CHARS = 256
    const val MAX_TOOL_RESULT_CHARS = 2048
    const val SESSION_CLOSED = "session.closed"
    const val INPUT_AUDIO_COMMITTED = "input_audio_buffer.committed"
    const val USER_STARTED = "conversation.item.input_audio_transcription.started"
    const val USER_DELTA = "conversation.item.input_audio_transcription.delta"
    const val USER_COMPLETED = "conversation.item.input_audio_transcription.completed"
    const val USER_FAILED = "conversation.item.input_audio_transcription.failed"
    const val TEXT_DELTA = "response.output_text.delta"
    const val TEXT_DONE = "response.output_text.done"
    const val AUDIO_STARTED = "response.output_audio.started"
    const val AUDIO_DELTA = "response.output_audio.delta"
    const val AUDIO_DONE = "response.output_audio.done"
    const val CANCELED = "response.canceled"
    const val ERROR = "error"

    fun create(eventId: String, config: VolcRealtimeConfig): String = message("session.create", eventId) {
        putJsonObject("session") {
            put("model", config.model)
            if (config.systemPrompt.isNotBlank()) put("instructions", config.systemPrompt)
            putJsonObject("audio") {
                putJsonObject("input") {
                    putJsonObject("format") {
                        put("type", "pcm")
                        put("rate", INPUT_RATE)
                    }
                }
                putJsonObject("output") {
                    putJsonObject("format") {
                        put("type", "pcm_s16le")
                        put("rate", OUTPUT_RATE)
                    }
                    put("voice", config.speaker)
                }
            }
        }
    }

    fun audio(eventId: String, bytes: ByteArray, count: Int): String = message("input_audio_buffer.append", eventId) {
        put("audio", Base64.getEncoder().encodeToString(if (bytes.size == count) bytes else bytes.copyOf(count)))
    }

    fun enablePhoneTools(eventId: String): String = message("session.update", eventId) {
        putJsonObject("session") {
            put("tools", phoneTools())
        }
    }

    fun phoneTools() = JsonArray(
        listOf(
            buildJsonObject {
                put("type", "function")
                put("name", DTMF_FUNCTION)
                put("description", "在电话语音菜单明确要求按键时，发送真正的电话DTMF按键；说出数字不能代替按键。仅按本次任务和听到的菜单选择，不猜测密码或验证码。等待工具结果，失败时不得声称按键成功。")
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("digits") {
                            put("type", "string")
                            put("pattern", "^[0-9*#]{1,32}$")
                            put("minLength", 1)
                            put("maxLength", MAX_DTMF_DIGITS)
                            put("description", "按顺序发送的电话按键，只能含0-9、*、#，最多32个。")
                        }
                    }
                    put("required", JsonArray(listOf(JsonPrimitive("digits"))))
                    put("additionalProperties", false)
                }
            },
        ),
    )

    fun toolResults(eventId: String, results: List<Pair<String, JsonObject>>): String =
        message("conversation.item.create", eventId) {
            put(
                "items",
                JsonArray(
                    results.map { (callId, result) ->
                        buildJsonObject {
                            put("call_id", callId)
                            put("role", "tool")
                            put(
                                "content",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("type", "input_text")
                                            put("text", result.toString())
                                        },
                                    ),
                                ),
                            )
                        }
                    },
                ),
            )
        }

    fun validCallId(id: String): Boolean = id.length in 1..128 && id.all { it in '!'..'~' }

    fun validDtmfArguments(arguments: JsonObject): Boolean {
        val digits = arguments.string("digits") ?: return false
        return arguments.keys == setOf("digits") && digits.length in 1..MAX_DTMF_DIGITS &&
            digits.all { it in '0'..'9' || it == '*' || it == '#' }
    }

    fun greeting(eventId: String, text: String): String = message("speech_text_buffer.commit", eventId) {
        put("text", text)
    }

    fun mute(eventId: String, muted: Boolean): String =
        message(if (muted) "input_audio_mute.commit" else "input_audio_unmute.commit", eventId)

    fun close(eventId: String): String = message("session.close", eventId)

    private fun message(
        type: String,
        eventId: String,
        payload: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): String = buildJsonObject {
        put("type", type)
        put("event_id", eventId)
        payload()
    }.toString()

    fun parse(text: String): JsonObject? {
        if (text.length > MAX_FRAME_CHARS) return null
        return try {
            (Json.parseToJsonElement(text) as? JsonObject)?.takeIf { !it.string("type").isNullOrBlank() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun pcm(frame: JsonObject): ByteArray? {
        val base64 = frame.string("delta") ?: return null
        if (base64.length > (MAX_OUTPUT_BYTES + 2) / 3 * 4) return null
        return try {
            Base64.getDecoder().decode(base64).takeIf { it.size <= MAX_OUTPUT_BYTES && it.size % 2 == 0 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun errorCode(frame: JsonObject): Long? {
        val error = frame["error"] as? JsonObject
        return (error?.get("code") as? JsonPrimitive)?.content?.toLongOrNull()
            ?: (error?.get("status_code") as? JsonPrimitive)?.content?.toLongOrNull()
            ?: (frame["code"] as? JsonPrimitive)?.content?.toLongOrNull()
    }
}

/** OpenAI GA Realtime WebSocket protocol adapter (16 kHz -> 24 kHz linear resampler). */
object OpenAiCallProtocol {
    const val ENDPOINT = "wss://api.openai.com/v1/realtime"
    const val MODEL = "gpt-realtime"
    const val VOICE = "marin"

    fun configure(config: VolcRealtimeConfig) = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            put("type", "realtime")
            put("instructions", config.systemPrompt)
            val format = buildJsonObject { put("type", "audio/pcm"); put("rate", 24000) }
            putJsonObject("audio") {
                putJsonObject("input") {
                    put("format", format)
                    putJsonObject("transcription") { put("model", "gpt-4o-mini-transcribe") }
                    putJsonObject("turn_detection") {
                        put("type", "server_vad")
                        put("prefix_padding_ms", 300)
                        put("silence_duration_ms", if (config.enablePhoneDtmf) 650 else 950)
                    }
                }
                putJsonObject("output") { put("format", format); put("voice", config.speaker) }
            }
            if (config.enablePhoneDtmf) put("tools", VolcRealtimeProtocol.phoneTools())
        }
    }.toString()

    fun errorKind(error: JsonObject?): VolcRealtimeException.Kind = when (with(VolcRealtimeProtocol) { error?.string("code") }) {
        "invalid_api_key", "insufficient_permissions" -> VolcRealtimeException.Kind.AUTH
        "rate_limit_exceeded", "insufficient_quota" -> VolcRealtimeException.Kind.RATE_LIMITED
        else -> VolcRealtimeException.Kind.PROVIDER
    }

    fun truncate(itemId: String, index: Int, playedMs: Int) = buildJsonObject {
        put("type", "conversation.item.truncate")
        put("item_id", itemId)
        put("content_index", index)
        put("audio_end_ms", playedMs)
    }.toString()

    fun greeting(text: String) = buildJsonObject {
        put("type", "response.create")
        putJsonObject("response") {
            put("instructions", "Speak this greeting verbatim: $text")
            put("tool_choice", "none")
        }
    }.toString()

    fun toolResult(id: String, result: JsonObject) = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", result.toString())
        }
    }.toString()
}

/** Stateful linear interpolation: 3 output samples (24 kHz) per 2 input samples (16 kHz). */
class CallPcm16To24 {
    private var previous = 0
    private var first: Int? = null

    fun convert(bytes: ByteArray, count: Int): ByteArray {
        val safeCount = minOf(count.coerceAtLeast(0), bytes.size) and -2
        val pairs = (safeCount / 2 + if (first == null) 0 else 1) / 2
        val output = ByteArray(pairs * 6)
        var offset = 0
        fun write(value: Int) {
            output[offset++] = value.toByte()
            output[offset++] = (value shr 8).toByte()
        }
        for (i in 0 until safeCount step 2) {
            val sample = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
            val a = first
            if (a == null) {
                first = sample
            } else {
                write((previous * 2 + a) / 3)
                write(a)
                write((a + 2 * sample) / 3)
                previous = sample
                first = null
            }
        }
        return output
    }
}

interface CallRealtimeSession {
    val events: Flow<VolcRealtimeEvent>
    val inputSampleRate: Int get() = VolcRealtimeClient.INPUT_SAMPLE_RATE
    val inputChunkBytes: Int get() = VolcRealtimeClient.INPUT_CHUNK_BYTES
    val playbackTruncation: CallPlaybackTruncation? get() = null
    fun sendPcm16(bytes: ByteArray, byteCount: Int = bytes.size): Boolean
    fun sendGreeting(text: String): Boolean
    fun setMuted(muted: Boolean): Boolean
    fun sendToolResult(callId: String, result: JsonObject): Boolean
    fun close()
}

class CallPlaybackTruncation internal constructor(
    private val truncate: (itemId: String, contentIndex: Int, playedMs: Int) -> Boolean,
) {
    private data class Part(val itemId: String, val index: Int, var frames: Long = 0, var complete: Boolean = false)
    private val parts = mutableListOf<Part>()
    internal val hasAudio get() = parts.isNotEmpty()

    internal fun observe(event: VolcRealtimeEvent) {
        when (event) {
            is VolcRealtimeEvent.Audio -> {
                val id = event.itemId ?: return
                val last = parts.lastOrNull()
                val part = if (last?.itemId == id && last.index == event.contentIndex) last
                else Part(id, event.contentIndex).also(parts::add)
                part.frames += event.pcm.size / 2
            }
            VolcRealtimeEvent.AssistantAudioEnded -> parts.lastOrNull()?.complete = true
            else -> Unit
        }
    }

    internal fun interrupt(playedFrames: Long): Boolean {
        var remaining = playedFrames.coerceAtLeast(0L)
        val sent = parts.all { part ->
            val heard = minOf(remaining, part.frames)
            remaining -= heard
            (part.complete && heard == part.frames) || truncate(part.itemId, part.index, (heard / 24L).toInt())
        }
        parts.clear()
        return sent
    }
}

object CallFarewellPolicy {
    private const val THANKS = "谢谢(?:你|您)?(?:啊|了)?|多谢|辛苦了"
    private const val COURTESY = "好(?:的|吧|啊)?|行(?:吧|啊)?|嗯{1,3}|那(?:好吧?)?|$THANKS"
    private const val CLOSING_CONTEXT = "(?:那)?就(?:先)?这样吧|(?:我这边|我)?没(?:有)?别的事了|不打扰了|(?:改天|回头)再聊"
    private const val GOODBYE = "(?:再见|拜拜)(?:啊|啦|了)?"
    private const val SELF_HANGUP = "(?:我(?:们|这边)?)(?:就)?(?:先)?挂(?:断)?(?:电话)?了(?:啊|啦|吧)?"
    private const val REQUEST_HANGUP = "(?:(?:麻烦|请)(?:你|您)?(?:帮我)?(?:先)?(?:挂断(?:电话)?(?:吧|了|一下)?|挂(?:一下)?电话(?:吧|了)?)|" +
        "(?:你|您)(?:可以|先)?挂(?:断)?(?:电话)?(?:了|吧|了吧)|" +
        "(?:可以|请)(?:直接)?结束(?:这次)?通话(?:了|吧)?|" +
        "(?:可以|请)(?:直接)?挂断(?:电话)?(?:了|吧)?|挂(?:断)?电话吧|挂断吧|可以挂了)"

    private val splitClause = Regex("[,，、。.!！；;]+")
    private val spaces = Regex("[ \\t\\r\\n　]+")
    private val closing = Regex("(?:$COURTESY){0,4}(?:(?:$GOODBYE){1,2}|$SELF_HANGUP|$REQUEST_HANGUP)(?:$THANKS)?")
    private val beforeClosing = Regex("(?:$COURTESY)|(?:$CLOSING_CONTEXT)")
    private val afterClosing = Regex(THANKS)
    private val quoteOrQuestion = "?？\"'“”‘’「」『』《》〈〉＂＇"
    private val reportedSpeech = Regex(
        "例如|比如|举例|示例|假如|假设|假设说|引用|原话|(?:的|这)句(?:话)?|" +
            "(?:可以|可|建议|不妨|就|应该|请|要|试着|用来)(?:先|直接|跟\\S{1,8}|对\\S{1,8}|这么|这样)?(?:说|回答|回复|念)|" +
            "(?:他说|她说|对方说|他当时说|她当时说|转述|复述)[：:]?",
    )
    private val settledEnding = Regex(
        "(?:那|好|行)?(?:我们)?(?:就(?:先)?这样|先这样|(?:就|先)(?:到这里|聊到这里|说到这里))(?:吧|了)?|" +
            "(?:那)?(?:我)?(?:就)?(?:先)?不打扰(?:您|你)?了|祝您(?:顺利|生活愉快)",
    )

    fun isAssistantClosing(text: String): Boolean {
        if (isExplicitCallerFarewell(text)) return true
        if (text.length !in 1..180 || text.any { it in quoteOrQuestion }) return false
        val normalized = text.replace(spaces, "")
        if (reportedSpeech.containsMatchIn(normalized)) return false
        val ending = normalized.split(splitClause).lastOrNull(String::isNotEmpty) ?: return false
        return settledEnding.matches(ending)
    }

    fun isExplicitCallerFarewell(text: String): Boolean {
        if (text.length !in 1..100 || text.any { it in quoteOrQuestion }) return false
        val clauses = text.split(splitClause).map { it.replace(spaces, "") }.filter(String::isNotEmpty)
        if (clauses.size !in 1..8) return false
        var foundClosing = false
        for (clause in clauses) {
            when {
                closing.matches(clause) -> foundClosing = true
                !foundClosing && beforeClosing.matches(clause) -> Unit
                foundClosing && afterClosing.matches(clause) -> Unit
                else -> return false
            }
        }
        return foundClosing
    }
}

internal data class CallFarewellFence(val epoch: Long, val dataBytes: Long, val explicit: Boolean) {
    fun reached(
        playedEpoch: Long,
        acceptedBytes: Long,
        primeFrames: Long,
        playedFrames: Long,
        fresh: Boolean,
        routed: Boolean,
    ): Boolean = fresh && routed && playedEpoch == epoch && acceptedBytes == dataBytes &&
        dataBytes > 0L && dataBytes % 2L == 0L && primeFrames > 0L &&
        playedFrames >= primeFrames && playedFrames - primeFrames >= dataBytes / 2L
}

internal class CallFarewellPlayback {
    private var epoch = 0L
    private var totalBytes = 0L
    private var haveCallerTurn = false
    private var explicit = false
    private var responseStartBytes: Long? = null
    private var audioEnded = false
    private var goodbyeSpoken = false

    val hasPlaybackSinceFlush: Boolean get() = totalBytes > 0L

    fun afterPairedFlush() {
        epoch += 2
        totalBytes = 0
        cancelCandidate()
    }

    fun callerFinal(text: String, complete: Boolean) {
        cancelCandidate()
        haveCallerTurn = complete && text.isNotBlank()
        explicit = haveCallerTurn && CallFarewellPolicy.isExplicitCallerFarewell(text)
    }

    fun audioStarted() {
        if (responseStartBytes != null) cancelCandidate()
        if (haveCallerTurn) responseStartBytes = totalBytes
    }

    fun audio(bytes: Int) {
        totalBytes += bytes
    }

    fun audioEnded() {
        audioEnded = responseStartBytes?.let { totalBytes > it } == true
    }

    fun assistantFinal(text: String) {
        if (haveCallerTurn && CallFarewellPolicy.isAssistantClosing(text)) goodbyeSpoken = true
        else cancelCandidate()
    }

    fun takeFence(): CallFarewellFence? {
        if (!haveCallerTurn || !audioEnded || !goodbyeSpoken) return null
        val fence = CallFarewellFence(epoch, totalBytes, explicit)
        cancelCandidate()
        return fence
    }

    fun cancelCandidate() {
        haveCallerTurn = false
        explicit = false
        responseStartBytes = null
        audioEnded = false
        goodbyeSpoken = false
    }
}

internal class CallInputPacer(
    frameBytes: Int = VolcRealtimeClient.INPUT_CHUNK_BYTES,
    sampleRate: Int = VolcRealtimeClient.INPUT_SAMPLE_RATE,
    private val nowNanos: () -> Long = System::nanoTime,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) {
    init {
        require(frameBytes > 0 && frameBytes % 2 == 0) { "Input frame must contain whole PCM16 samples" }
        require(sampleRate > 0) { "Input sample rate must be positive" }
    }

    private val frameNanos = frameBytes.toLong() / 2 * 1_000_000_000L / sampleRate
    private val rebaseLagNanos = frameNanos / 2
    private var nextFrameNanos: Long? = null

    suspend fun send(accept: () -> Boolean): Boolean {
        currentCoroutineContext().ensureActive()
        nextFrameNanos?.let { deadline ->
            while (true) {
                val remaining = deadline - nowNanos()
                if (remaining <= 0) break
                sleepMs((remaining + NANOS_PER_MS - 1) / NANOS_PER_MS)
                currentCoroutineContext().ensureActive()
            }
        }
        currentCoroutineContext().ensureActive()
        val started = nowNanos()
        val planned = nextFrameNanos ?: started
        val slot = if (started - planned >= rebaseLagNanos) started else planned
        val accepted = accept()
        if (accepted) {
            val finished = nowNanos()
            nextFrameNanos = if (finished - slot >= frameNanos) finished + frameNanos else slot + frameNanos
        }
        return accepted
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

internal data class CallDtmfResult(val status: String, val sentDigits: Int, val requestedDigits: Int) {
    companion object {
        fun rejected(status: String, requestedDigits: Int = 0) = CallDtmfResult(status, 0, requestedDigits)
    }
}

internal class CallDtmfBudget(private val maxRequests: Int = 24, private val maxDigits: Int = 96) {
    private var requests = 0
    private var digits = 0

    fun reserve(count: Int): Boolean {
        if (count !in 1..CallDtmfExecutor.MAX_DIGITS || requests >= maxRequests || count > maxDigits - digits) return false
        requests++
        digits += count
        return true
    }
}

internal class CallDtmfExecutor(private val onBusyChanged: () -> Unit = {}) {
    private val lock = Mutex()
    @Volatile private var active: Sequence? = null
    val busy: Boolean get() = active != null

    fun invalidate() {
        active?.let { sequence ->
            if (!runCatching(sequence.stillOwned).getOrDefault(false)) {
                sequence.invalidated = true
                sequence.stopTone()
            }
        }
    }

    fun cancelPending() {
        active?.let { sequence ->
            sequence.invalidated = true
            sequence.stopTone()
        }
    }

    suspend fun send(
        digits: String,
        stillOwned: () -> Boolean,
        play: (Char) -> Unit,
        stop: () -> Unit,
        budget: CallDtmfBudget? = null,
    ): CallDtmfResult {
        if (!validDigits(digits)) return CallDtmfResult.rejected("invalid_digits")
        if (!lock.tryLock()) return CallDtmfResult.rejected("busy", digits.length)
        val sequence = Sequence(stillOwned, stop)
        var sent = 0
        var completed = false
        try {
            currentCoroutineContext().ensureActive()
            if (!stillOwned()) return CallDtmfResult.rejected("unavailable", digits.length)
            if (budget?.reserve(digits.length) == false) return CallDtmfResult.rejected("budget_exceeded", digits.length)
            active = sequence
            onBusyChanged()
            for ((index, digit) in digits.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (sequence.invalidated || !stillOwned()) break
                sequence.toneStarted = true
                play(digit)
                sent++
                try {
                    delay(TONE_MS)
                } finally {
                    sequence.stopTone()
                }
                if (sequence.stopFailed || sequence.invalidated || !stillOwned()) break
                if (index == digits.lastIndex) completed = true
                if (index != digits.lastIndex) delay(GAP_MS)
            }
            return CallDtmfResult(
                when {
                    sequence.stopFailed -> if (sent > 0) "partial" else "failed"
                    completed -> "submitted"
                    sent > 0 -> "partial"
                    else -> "unavailable"
                },
                sent,
                digits.length,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return CallDtmfResult(if (sent > 0) "partial" else "failed", sent, digits.length)
        } finally {
            sequence.stopTone()
            active = null
            lock.unlock()
            onBusyChanged()
        }
    }

    private class Sequence(val stillOwned: () -> Boolean, val stop: () -> Unit) {
        @Volatile var invalidated = false
        @Volatile var toneStarted = false
        @Volatile var stopFailed = false
        @Synchronized
        fun stopTone() {
            if (!toneStarted) return
            toneStarted = false
            if (runCatching(stop).isFailure) stopFailed = true
        }
    }

    companion object {
        const val MAX_DIGITS = 32
        const val TONE_MS = 150L
        const val GAP_MS = 100L
        fun validDigits(digits: String): Boolean = digits.length in 1..MAX_DIGITS &&
            digits.all { it in '0'..'9' || it == '*' || it == '#' }
    }
}

@Serializable
data class CallAudioReport(
    val speechStarts: Long,
    val completeTranscripts: Long,
    val lastObservedTurn: Turn,
    val receivedAudioBytes: Long,
    val pipeWrittenBytes: Long,
    val deviceAcceptedBytes: Long?,
) {
    @Serializable
    enum class Turn { NONE, SPEECH_DETECTED, TRANSCRIPT_RECEIVED, REPLY_AUDIO_RECEIVED }
}

internal class CallMediaCounters(private val measureInputSignal: Boolean = true) {
    private var inputFramesAccepted = 0L
    private var inputBytesAccepted = 0L
    private var inputPeakMax = 0L
    private var userSpeakingEvents = 0L
    private var completeUserTranscripts = 0L
    private var assistantAudioBytes = 0L
    private var playbackWrittenBytes = 0L
    private var playbackMaxQueuedBytes = 0L
    private var playbackRejectedPackets = 0L
    private var playbackShellAcceptedBytes = -1L
    private var lastObservedTurn = CallAudioReport.Turn.NONE

    fun inputAccepted(frame: ByteArray) {
        if (!measureInputSignal) return
        var peak = 0
        var offset = 0
        while (offset + 1 < frame.size) {
            val sample = (frame[offset].toInt() and 0xff) or (frame[offset + 1].toInt() shl 8)
            peak = maxOf(peak, abs(sample))
            offset += 2
        }
        synchronized(this) {
            inputFramesAccepted++
            inputBytesAccepted += frame.size
            inputPeakMax = maxOf(inputPeakMax, peak.toLong())
        }
    }

    @Synchronized fun outputWritten(bytes: Int) { playbackWrittenBytes += bytes }
    @Synchronized fun outputQueued(bytes: Int) { playbackMaxQueuedBytes = maxOf(playbackMaxQueuedBytes, bytes.toLong()) }
    @Synchronized fun outputRejected() { playbackRejectedPackets++ }
    @Synchronized fun outputShellAccepted(bytes: Long) { playbackShellAcceptedBytes = maxOf(playbackShellAcceptedBytes, bytes) }

    @Synchronized
    fun eventReceived(event: VolcRealtimeEvent) {
        when (event) {
            VolcRealtimeEvent.UserSpeaking -> {
                userSpeakingEvents++
                lastObservedTurn = CallAudioReport.Turn.SPEECH_DETECTED
            }
            is VolcRealtimeEvent.UserTranscript -> {
                if (event.isFinal && event.isCompleteFinal) {
                    completeUserTranscripts++
                    if (event.isCurrentTurn) lastObservedTurn = CallAudioReport.Turn.TRANSCRIPT_RECEIVED
                }
            }
            is VolcRealtimeEvent.Audio -> {
                assistantAudioBytes += event.pcm.size
                if (event.pcm.isNotEmpty() && lastObservedTurn == CallAudioReport.Turn.TRANSCRIPT_RECEIVED) {
                    lastObservedTurn = CallAudioReport.Turn.REPLY_AUDIO_RECEIVED
                }
            }
            else -> Unit
        }
    }

    @Synchronized
    fun recordReport(): CallAudioReport? {
        if (lastObservedTurn == CallAudioReport.Turn.NONE && assistantAudioBytes == 0L && playbackShellAcceptedBytes < 0L) return null
        return CallAudioReport(
            speechStarts = userSpeakingEvents,
            completeTranscripts = completeUserTranscripts,
            lastObservedTurn = lastObservedTurn,
            receivedAudioBytes = assistantAudioBytes,
            pipeWrittenBytes = playbackWrittenBytes,
            deviceAcceptedBytes = playbackShellAcceptedBytes.takeIf { it >= 0L },
        )
    }
}
