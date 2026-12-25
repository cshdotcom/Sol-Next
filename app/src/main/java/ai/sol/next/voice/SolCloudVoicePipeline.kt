/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.sol.next.core.json.SseTextDeltaDecoder
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Pure-JVM building blocks of the Universal Voice Pipeline (no Android dependencies, fully unit-testable):
 *  - [encodePcm16ToWav]: in-memory 16 kHz mono PCM16 -> RIFF/WAVE.
 *  - [SolEnergyVad]: adaptive-noise-floor energy VAD with hysteresis + rising-noise recovery + soft commit.
 *  - [SolCloudAsrClient]: BYOK cloud speech-to-text via OpenAI-compatible `/audio/transcriptions`
 *    with automatic fallback to multimodal `input_audio` in `/chat/completions`, plus optional
 *    cloud TTS (`/audio/speech`) for phones that ship no system TTS engine.
 *  - [SolVoiceTiers]: 3-tier cascade planning, zero-key preflight, locale cascade, and actionable error copy.
 */

/** Encodes raw little-endian PCM16 samples into a canonical 44-byte-header WAV file. */
fun encodePcm16ToWav(pcm: ByteArray, sampleRate: Int = 16_000, channels: Int = 1): ByteArray {
    val dataLen = pcm.size - (pcm.size % 2)
    val byteRate = sampleRate * channels * 2
    val out = ByteArray(44 + dataLen)
    fun ascii(at: Int, s: String) = s.forEachIndexed { i, c -> out[at + i] = c.code.toByte() }
    fun le32(at: Int, v: Int) {
        out[at] = (v and 0xFF).toByte()
        out[at + 1] = ((v shr 8) and 0xFF).toByte()
        out[at + 2] = ((v shr 16) and 0xFF).toByte()
        out[at + 3] = ((v shr 24) and 0xFF).toByte()
    }
    fun le16(at: Int, v: Int) {
        out[at] = (v and 0xFF).toByte()
        out[at + 1] = ((v shr 8) and 0xFF).toByte()
    }
    ascii(0, "RIFF")
    le32(4, 36 + dataLen)
    ascii(8, "WAVE")
    ascii(12, "fmt ")
    le32(16, 16) // PCM fmt chunk size
    le16(20, 1) // AudioFormat = PCM
    le16(22, channels)
    le32(24, sampleRate)
    le32(28, byteRate)
    le16(32, channels * 2) // block align
    le16(34, 16) // bits per sample
    ascii(36, "data")
    le32(40, dataLen)
    System.arraycopy(pcm, 0, out, 44, dataLen)
    return out
}

/** Unscaled RMS (0..1) of little-endian PCM16 audio. */
fun pcm16Rms(pcm: ByteArray, length: Int = pcm.size): Float {
    val len = length.coerceAtMost(pcm.size)
    val samples = len / 2
    if (samples <= 0) return 0f
    var sumSq = 0.0
    var i = 0
    while (i + 1 < len) {
        val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
        sumSq += s * s
        i += 2
    }
    return sqrt(sumSq / samples).toFloat()
}

/** Unscaled RMS (0..1) of signed PCM16 [ShortArray] samples. */
fun pcm16Rms(pcm: ShortArray, count: Int = pcm.size): Float {
    val samples = count.coerceIn(0, pcm.size)
    if (samples <= 0) return 0f
    var sumSq = 0.0
    for (i in 0 until samples) {
        val s = pcm[i].toDouble() / 32768.0
        sumSq += s * s
    }
    return sqrt(sumSq / samples).toFloat()
}

/** Maps raw RMS to a lively 0..1 waveform amplitude for the Voice Orb. */
fun rmsToAmplitude(rms: Float): Float = (rms * 5.2f).coerceIn(0f, 1f)

/**
 * Adaptive energy VAD. Feed one RMS value per audio frame (default 20 ms).
 * - Speech starts after [minSpeechMs] of consecutive frames above `max(minSpeechRms, noiseFloor * 3)`.
 * - Once speech was detected:
 *   - Slow asymmetric floor tracking continues during low-energy segments so a slight ambient noise rise
 *     (AC, traffic, fan) never locks the recording open for the full 30 s cap.
 *   - Hysteresis prevents single noisy frames hovering near the silence boundary from resetting silence.
 *   - [shouldCommit] flips true after [silenceCommitMs] of trailing silence OR a soft pause after
 *     [softMaxUtteranceMs] of post-speech recording.
 */
class SolEnergyVad(
    private val frameMs: Int = 20,
    private val silenceCommitMs: Int = 1_300,
    private val minSpeechMs: Int = 160,
    private val minSpeechRms: Float = 0.018f,
    private val minSilenceRms: Float = 0.010f,
    /** Leading frames used only to measure the room's noise floor (no speech detection). */
    private val calibrationFrames: Int = 8,
    /** After this much post-speech duration, a brief dip below speech peak triggers a soft commit. */
    private val softMaxUtteranceMs: Int = 12_000,
    initialNoiseFloor: Float? = null,
) {
    private val calibrated = initialNoiseFloor?.takeIf { it.isFinite() && it > 0f }
    var noiseFloor: Float = calibrated?.coerceIn(0.0005f, 0.08f) ?: 0.006f
        private set
    var speechDetected: Boolean = false
        private set
    /** Index (0-based) of the first frame of the detected speech run, or -1. */
    var speechStartFrame: Int = -1
        private set
    var shouldCommit: Boolean = false
        private set
    var trailingSilenceMs: Int = 0
        private set
    var frames: Int = 0
        private set

    private var speechRun = 0
    private var calibrationMin = Float.MAX_VALUE
    private var peakSpeechRms = 0f
    private var postSpeechMs = 0
    private var softDipMs = 0

    fun accept(rms: Float): Boolean {
        val idx = frames++
        if (calibrated == null && idx < calibrationFrames) {
            // Min (not mean) over the first ~160 ms: robust even if the user starts talking immediately.
            calibrationMin = minOf(calibrationMin, rms)
            if (idx == calibrationFrames - 1) noiseFloor = calibrationMin.coerceIn(0.0005f, 0.03f)
            return false
        }
        val speechThreshold = maxOf(minSpeechRms, noiseFloor * 3f)
        val silenceThreshold = maxOf(minSilenceRms, noiseFloor * 2f)
        val isLoud = rms >= speechThreshold
        if (!speechDetected) {
            if (isLoud) {
                speechRun++
                if (speechRun * frameMs >= minSpeechMs) {
                    speechDetected = true
                    speechStartFrame = idx - speechRun + 1
                    peakSpeechRms = maxOf(rms, speechThreshold)
                }
            } else {
                speechRun = 0
                // Track ambient noise (fast down, slow up) only while nobody is speaking.
                noiseFloor = if (rms < noiseFloor) noiseFloor * 0.7f + rms * 0.3f else noiseFloor * 0.95f + rms * 0.05f
                noiseFloor = noiseFloor.coerceIn(0.0005f, 0.08f)
            }
        } else {
            postSpeechMs += frameMs
            peakSpeechRms = maxOf(rms, peakSpeechRms * 0.999f)
            val reenterSpeechThreshold = maxOf(speechThreshold, silenceThreshold * 1.25f)

            // Slow asymmetric floor tracking whenever energy is clearly below active speech,
            // preventing a rising ambient noise floor from locking up end-of-speech detection.
            val belowSpeechEnvelope = rms < speechThreshold || rms < peakSpeechRms * 0.35f
            if (belowSpeechEnvelope) {
                val maxAdaptedFloor = (peakSpeechRms * 0.45f).coerceIn(0.005f, 0.08f)
                noiseFloor = if (rms < noiseFloor) {
                    (noiseFloor * 0.85f + rms * 0.15f).coerceIn(0.0005f, 0.08f)
                } else {
                    (noiseFloor * 0.975f + rms * 0.025f).coerceAtMost(maxAdaptedFloor).coerceIn(0.0005f, 0.08f)
                }
            }

            val updatedSilence = maxOf(minSilenceRms, noiseFloor * 2f)
            if (rms < updatedSilence) {
                trailingSilenceMs += frameMs
                if (trailingSilenceMs >= silenceCommitMs) shouldCommit = true
            } else if (trailingSilenceMs > 0) {
                // Hysteresis: require clear speech energy to cancel an active silence countdown.
                if (rms >= reenterSpeechThreshold) {
                    trailingSilenceMs = 0
                }
            }

            // Soft utterance commit after prolonged speech when energy dips below peak.
            if (!shouldCommit && postSpeechMs >= softMaxUtteranceMs) {
                if (rms < maxOf(updatedSilence * 1.35f, peakSpeechRms * 0.35f)) {
                    softDipMs += frameMs
                    if (softDipMs >= 400) shouldCommit = true
                } else {
                    softDipMs = 0
                }
            }
        }
        return shouldCommit
    }

    /** Elapsed milliseconds of audio fed so far. */
    val elapsedMs: Int get() = frames * frameMs
}

/** Audio-thread owned. Only a confirmed interruption transfers this buffer to the next capture. */
internal class LiveVoicePreRoll {
    private val frames = Array(12) { ShortArray(320) }
    private var next = 0
    private var count = 0

    fun push(frame: ShortArray) {
        require(frame.size == 320)
        frame.copyInto(frames[next])
        next = (next + 1) % frames.size
        count = minOf(count + 1, frames.size)
    }

    fun read(out: ShortArray): Boolean {
        if (count == 0) return false
        frames[(next + frames.size - count) % frames.size].copyInto(out)
        count--
        return true
    }

    fun clear() { count = 0 }
}

/** Ordered tiers of the universal 4-tier voice cascade. */
enum class SolVoiceTier(val level: Int) {
    REALTIME_S2S(1),
    CLOUD_ASR(2),
    LOCAL_NEURAL_ASR(3),
    SYSTEM_RECOGNIZER(4),
}

object SolVoiceTiers {
    /**
     * Builds the 4-tier cascade in priority order:
     *  1. `REALTIME_S2S` (Seeduplex 3.0 or OpenAI Realtime)
     *  2. `CLOUD_ASR` (BYOK Cloud ASR: Groq / OpenAI / Aliyun FunASR / Deepgram / Doubao / Custom)
     *  3. `LOCAL_NEURAL_ASR` (optional bridged acoustic-VAD + cloud ASR stream tier)
     *  4. `SYSTEM_RECOGNIZER` (zero-config Android native `SpeechRecognizer` fallback)
     */
    fun plan(
        hasRealtimeCredentials: Boolean,
        openAiRealtimeEligible: Boolean,
        hasCloudApiKey: Boolean,
        hasLocalNeuralAsr: Boolean = true,
    ): List<SolVoiceTier> =
        buildList {
            if (hasRealtimeCredentials || openAiRealtimeEligible) add(SolVoiceTier.REALTIME_S2S)
            if (hasCloudApiKey) add(SolVoiceTier.CLOUD_ASR)
            if (hasLocalNeuralAsr) add(SolVoiceTier.LOCAL_NEURAL_ASR)
            add(SolVoiceTier.SYSTEM_RECOGNIZER)
        }

    /**
     * Preflight check before touching the microphone or system recognizer:
     * if neither a realtime voice target nor any configured model API exists (Public Zero-Key APK),
     * fail fast with an actionable "去配置 API" card instead of hanging for 4s or popping Google's sheet.
     */
    fun shouldBlockZeroKeyPreflight(hasRealtimeTarget: Boolean, hasConfiguredModelApi: Boolean): Boolean =
        !hasRealtimeTarget && !hasConfiguredModelApi

    /**
     * Ordered `EXTRA_LANGUAGE` fallback cascade for Tier-3 `SpeechRecognizer` when `ERROR_LANGUAGE_NOT_SUPPORTED` (12)
     * or `ERROR_LANGUAGE_UNAVAILABLE` (13) occurs. `null` means omit `EXTRA_LANGUAGE` and let the OEM recognizer choose.
     */
    fun recognizerLocaleCascade(
        defaultTag: String = Locale.getDefault().toLanguageTag(),
        preferredTag: String? = null,
    ): List<String?> {
        val out = ArrayList<String?>(5)
        val seen = HashSet<String>()
        fun addTag(raw: String?) {
            val tag = raw?.trim().orEmpty()
            if (tag.isNotEmpty() && tag != "und" && seen.add(tag.lowercase(Locale.ROOT))) {
                out.add(tag)
            }
        }
        if (!preferredTag.isNullOrBlank()) {
            addTag(preferredTag)
            addTag(defaultTag)
            addTag(Locale.SIMPLIFIED_CHINESE.toLanguageTag())
            addTag(Locale.US.toLanguageTag())
        } else {
            addTag(Locale.SIMPLIFIED_CHINESE.toLanguageTag())
            addTag(defaultTag)
            addTag(Locale.US.toLanguageTag())
        }
        out.add(null)
        return out
    }

    /** Guard against delayed recognizer failures popping the modal OEM voice sheet after user navigated away. */
    fun canAutoLaunchVoiceSheet(
        active: Boolean,
        inForeground: Boolean,
        elapsedSinceStartMs: Long,
        maxAutoSheetAgeMs: Long = 3_500L,
    ): Boolean = active && inForeground && elapsedSinceStartMs in 0..maxAutoSheetAgeMs

    /** True when the BYOK settings point at the official OpenAI API (enables OpenAI Realtime S2S). */
    fun isOpenAiRealtimeEligible(baseUrl: String, apiKey: String): Boolean {
        val key = apiKey.trim()
        if (!key.startsWith("sk-") || key.length < 20) return false
        return SolCloudAsrClient.hostOf(baseUrl) == "api.openai.com"
    }

    /** Android `SpeechRecognizer.ERROR_*` codes -> clear Chinese copy (literal ints keep this JVM-testable). */
    fun describeRecognizerError(code: Int): String = when (code) {
        1, 2 -> "系统语音识别网络超时或不可用" // NETWORK_TIMEOUT / NETWORK
        3 -> "麦克风录音失败，可能被其他应用占用" // AUDIO
        4 -> "系统语音识别服务端出错" // SERVER
        5 -> "系统语音识别客户端出错" // CLIENT
        6 -> "没有听到声音" // SPEECH_TIMEOUT
        7 -> "没听清，请再说一次" // NO_MATCH
        8 -> "系统语音识别正忙，请稍后重试" // RECOGNIZER_BUSY
        9 -> "缺少麦克风录音权限" // INSUFFICIENT_PERMISSIONS
        10 -> "系统语音识别请求过于频繁" // TOO_MANY_REQUESTS
        11 -> "系统语音识别服务已断开" // SERVER_DISCONNECTED
        12, 13 -> "系统语音识别不支持中文，请安装中文语音包" // LANGUAGE_NOT_SUPPORTED / UNAVAILABLE
        14 -> "端侧语音识别暂不可用" // CANNOT_CHECK_SUPPORT
        else -> "系统语音识别出错（$code）"
    }

    /** NO_MATCH / SPEECH_TIMEOUT are benign "didn't hear you" outcomes, not hard failures. */
    fun isBenignRecognizerError(code: Int): Boolean = code == 6 || code == 7

    /** ERROR_LANGUAGE_NOT_SUPPORTED (12) / ERROR_LANGUAGE_UNAVAILABLE (13) / ERROR_CANNOT_CHECK_SUPPORT (14). */
    fun isLocaleRecognizerError(code: Int): Boolean = code == 12 || code == 13 || code == 14

    /** Why the whole cascade could not produce a working voice turn. */
    enum class Failure { NO_RECOGNIZER, ASR_AUTH, ASR_RATE_LIMITED, NETWORK, MIC_UNAVAILABLE, RECOGNIZER_ERROR }

    data class ErrorCopy(val statusPrompt: String, val errorMessage: String, val needsApiKeyConfig: Boolean)

    /**
     * Human, actionable error copy for the Screen-1 glass card. [providerHost] is the BYOK LLM host
     * (used to explain text-only providers like DeepSeek), [detail] an optional low-level reason.
     */
    fun errorCopy(failure: Failure, hasCloudApiKey: Boolean, providerHost: String = "", detail: String = ""): ErrorCopy = when (failure) {
        Failure.NO_RECOGNIZER -> if (!hasCloudApiKey) {
            ErrorCopy(NO_RECOGNIZER_PROMPT, NO_RECOGNIZER_MESSAGE, needsApiKeyConfig = true)
        } else {
            val who = providerHost.ifBlank { "当前模型" }
            ErrorCopy(
                "当前模型只支持文字 · 添加语音识别 Key 即可语音对话",
                "$who 不提供语音识别接口，且这台手机没有系统语音识别服务。在「设置」添加一个语音识别 Key（如硅基流动、OpenAI 或 Groq），或安装系统语音服务（讯飞 / 搜狗 / 小爱 / Google），即可直接语音对话。",
                needsApiKeyConfig = true,
            )
        }
        Failure.ASR_AUTH -> ErrorCopy(
            "语音识别 API Key 无效 · 请检查设置",
            "云端语音识别返回鉴权失败（${detail.ifBlank { "401/403" }}）。请在「设置」检查 API Key 和接口地址是否正确、是否有余额。",
            needsApiKeyConfig = true,
        )
        Failure.ASR_RATE_LIMITED -> ErrorCopy(
            "请求过于频繁 · 请稍后重试",
            "云端语音识别触发限流（429），请稍等几秒后轻点重试。",
            needsApiKeyConfig = false,
        )
        Failure.NETWORK -> ErrorCopy(
            "网络连接失败 · 检查网络后重试",
            "无法连接语音服务${if (detail.isNotBlank()) "（$detail）" else ""}，请检查网络或代理设置后轻点重试。" +
                if (!hasCloudApiKey) " 也可以在「设置」配置云端 API Key 使用云端语音识别。" else "",
            needsApiKeyConfig = !hasCloudApiKey,
        )
        Failure.MIC_UNAVAILABLE -> ErrorCopy(
            "麦克风无法使用 · 可能被其他应用占用",
            "无法启动麦克风录音${if (detail.isNotBlank()) "（$detail）" else ""}。请关闭正在通话、录音或使用麦克风的应用后轻点重试。",
            needsApiKeyConfig = false,
        )
        Failure.RECOGNIZER_ERROR -> ErrorCopy(
            "语音识别出错 · 轻点重试",
            detail.ifBlank { "系统语音识别暂时不可用。" } + if (!hasCloudApiKey) " 配置任意云端 API Key 可获得更稳定的云端语音识别。" else "",
            needsApiKeyConfig = !hasCloudApiKey,
        )
    }

    const val ZERO_KEY_PROMPT = "请先配置模型 API Key"
    const val ZERO_KEY_MESSAGE =
        "还没有配置云端模型 API Key，暂时无法开始语音对话。轻点下方「去配置 API」填入任意云端 Key（如 DeepSeek、SiliconFlow、OpenAI 或 Gemini）即可立即使用。"
    const val NO_RECOGNIZER_PROMPT = "这台手机没有系统语音识别 · 配置 API Key 即可语音对话"
    const val NO_RECOGNIZER_MESSAGE =
        "未检测到可用的语音识别服务。请在「设置」填入任意支持语音的云端 API Key（推荐 SiliconFlow、OpenAI、Groq 或 Gemini），即可在所有手机上直接语音对话。"
}

/** Result of a cloud speech-to-text attempt. */
sealed interface SolAsrResult {
    data class Text(val text: String, val via: String) : SolAsrResult
    data class Failure(val kind: Kind, val detail: String = "") : SolAsrResult

    enum class Kind { AUTH, RATE_LIMITED, NETWORK, UNSUPPORTED, EMPTY }
}

/** One retry per transcription, without multiplying attempts across fallback models. */
internal inline fun retryVoiceAsr(
    isCancelled: () -> Boolean = { false },
    request: () -> SolAsrResult,
): SolAsrResult {
    repeat(2) { attempt ->
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            return SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "cancelled")
        }
        val result = try {
            request()
        } catch (error: IOException) {
            SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, error.javaClass.simpleName)
        }
        if (attempt == 1 || result !is SolAsrResult.Failure || result.kind != SolAsrResult.Kind.NETWORK ||
            isCancelled() || Thread.currentThread().isInterrupted) return result
    }
    error("No ASR response")
}

/** Only the voice turn may retry a private upload. In particular a 503 with Retry-After: 0
 * must not silently replay the same audio within a single OkHttp call. */
internal fun Request.singleVoiceUpload(): Request {
    val source = body ?: return this
    if (source.isOneShot()) return this
    return newBuilder().method(method, object : RequestBody() {
        override fun isOneShot() = true
        override fun contentType() = source.contentType()
        override fun contentLength() = source.contentLength()
        override fun writeTo(sink: okio.BufferedSink) = source.writeTo(sink)
    }).build()
}

internal fun executeAsrRequest(
    http: OkHttpClient,
    req: Request,
    via: String,
    streaming: ((Sequence<String>) -> String?)? = null,
    onCall: ((okhttp3.Call) -> Unit)? = null,
    isCancelled: () -> Boolean = { false },
    parse: (String) -> String?,
): SolAsrResult = retryVoiceAsr(isCancelled = isCancelled) {
    if (isCancelled()) return@retryVoiceAsr SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "cancelled")
    val call = http.newCall(req.singleVoiceUpload())
    onCall?.invoke(call)
    if (isCancelled()) {
        call.cancel()
        return@retryVoiceAsr SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "cancelled")
    }
    call.execute().use { response ->
        val code = response.code
        when {
            code == 401 || code == 403 -> SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "http_$code")
            code == 429 -> SolAsrResult.Failure(SolAsrResult.Kind.RATE_LIMITED, "http_429")
            code == 408 || (code in 500..599 && code != 501) -> SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "http_$code")
            !response.isSuccessful -> SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "http_$code")
            else -> {
                val body = response.body
                val sse = streaming != null && response.header("Content-Type").orEmpty().startsWith("text/event-stream", true)
                var truncated = sse
                val text = if (sse && body != null) {
                    val source = body.source()
                    var streamedChars = 0L
                    var exceededLimit = false
                    val boundedLines = generateSequence {
                        val line = source.readUtf8Line() ?: return@generateSequence null
                        streamedChars += line.length + 1L
                        if (streamedChars > MAX_ASR_RESPONSE_BYTES) {
                            exceededLimit = true
                            null
                        } else line
                    }
                    val decoded = streaming(boundedLines)
                    if (exceededLimit) null else decoded
                } else {
                    val rawBytes = body?.let { readResponseBodyAtMost(it.source(), MAX_ASR_RESPONSE_BYTES) }
                    if (body != null && rawBytes == null) {
                        return@use SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "response_too_large")
                    }
                    val raw = rawBytes?.toString(Charsets.UTF_8).orEmpty().trim()
                    truncated = raw.isEmpty() || (raw.startsWith('{') && !raw.endsWith('}')) ||
                        (streaming != null && (raw.startsWith("data:") || raw.contains("\ndata:")))
                    if (raw.isEmpty()) null else parse(raw)
                }?.trim()
                when {
                    text == null && truncated -> SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "incomplete_response")
                    text == null -> SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "unparseable")
                    text.isEmpty() -> SolAsrResult.Failure(SolAsrResult.Kind.EMPTY, "empty")
                    else -> SolAsrResult.Text(SolCloudAsrClient.cleanTranscript(text), via)
                }
            }
        }
    }
}

/** Reads a network response incrementally and rejects it before an unbounded allocation can occur. */
internal fun readResponseBodyAtMost(source: BufferedSource, maxBytes: Int): ByteArray? {
    require(maxBytes >= 0)
    val sink = Buffer()
    while (true) {
        val remainingPlusOne = maxBytes.toLong() + 1L - sink.size
        if (remainingPlusOne <= 0L) return null
        val read = source.read(sink, minOf(8_192L, remainingPlusOne))
        if (read == -1L) break
        if (sink.size > maxBytes) return null
    }
    return sink.readByteArray()
}

internal const val MAX_ASR_RESPONSE_BYTES = 1_048_576
internal const val MAX_TTS_RESPONSE_BYTES = 8 * 1_048_576

/**
 * BYOK cloud speech-to-text (and optional TTS) over any OpenAI-compatible endpoint.
 * Strategy: `/audio/transcriptions` (Whisper / gpt-4o-mini-transcribe / SenseVoice / Groq) ->
 * multimodal `input_audio` WAV in `/chat/completions` (Gemini OpenAI endpoint, GPT-4o-audio, Qwen-Omni).
 */
class SolCloudAsrClient(
    http: OkHttpClient = defaultHttp,
) {
    private val client = http
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun transcribe(
        wav: ByteArray,
        baseUrl: String,
        apiKey: String,
        chatModel: String = "",
        preferredModel: String = "",
    ): SolAsrResult {
        val base = normalizeBaseUrl(baseUrl)
        val key = apiKey.trim()
        if (base.isEmpty() || key.isEmpty()) return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "missing_key")
        var lastFailure: SolAsrResult.Failure = SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED)
        val models = (listOf(preferredModel.trim()).filter { it.isNotEmpty() } + transcriptionModelsFor(base)).distinct()
        for (model in models) {
            when (val r = transcribeViaAudioApi(wav, base, key, model)) {
                is SolAsrResult.Text -> return r
                is SolAsrResult.Failure -> {
                    if (r.kind != SolAsrResult.Kind.UNSUPPORTED) return r
                    lastFailure = r
                    // Endpoint missing entirely -> no point in trying other transcription models.
                    if (r.detail == "http_404" || r.detail == "http_405") break
                }
            }
        }
        val audioChatModel = audioChatModelFor(base, chatModel)
        if (audioChatModel.isNotBlank()) {
            when (val r = transcribeViaChatAudio(wav, base, key, audioChatModel)) {
                is SolAsrResult.Text -> return r
                is SolAsrResult.Failure -> {
                    if (r.kind != SolAsrResult.Kind.UNSUPPORTED || lastFailure.kind == SolAsrResult.Kind.UNSUPPORTED) lastFailure = r
                }
            }
        }
        return lastFailure
    }

    internal fun transcribeViaAudioApi(wav: ByteArray, base: String, key: String, model: String): SolAsrResult {
        val url = "$base/audio/transcriptions".toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val safeKey = sanitizeHeaderToken(key)
        if (safeKey.isEmpty()) return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "invalid_key")
        val req = runCatching {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "voice.wav", wav.toRequestBody(WAV))
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", "json")
                .apply { if (model.contains("whisper", true) || model.contains("transcribe", true)) addFormDataPart("prompt", ZH_PROMPT) }
                .build()
            Request.Builder().url(url)
                .header("Authorization", "Bearer $safeKey")
                .post(body)
                .build()
        }.getOrElse { err ->
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
        }
        return execute(req, "audio/transcriptions:$model") { raw -> parseTranscriptionText(raw) }
    }

    internal fun transcribeViaChatAudio(wav: ByteArray, base: String, key: String, model: String): SolAsrResult {
        val url = "$base/chat/completions".toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val safeKey = sanitizeHeaderToken(key)
        if (safeKey.isEmpty()) return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "invalid_key")
        val streaming = hostOf(base).contains("dashscope") // Qwen-Omni only answers in stream mode.
        val payload = buildJsonObject {
            put("model", model)
            put("temperature", 0)
            if (streaming) {
                put("stream", true)
                putJsonArray("modalities") { add("text") }
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "input_audio")
                            putJsonObject("input_audio") {
                                put("data", if (streaming) "data:;base64," + b64(wav) else b64(wav))
                                put("format", "wav")
                            }
                        }
                        addJsonObject {
                            put("type", "text")
                            put("text", TRANSCRIBE_INSTRUCTION)
                        }
                    }
                }
            }
        }.toString()
        val req = runCatching {
            Request.Builder().url(url)
                .header("Authorization", "Bearer $safeKey")
                .apply { if (streaming) header("Accept-Encoding", "identity") }
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
        }.getOrElse { err ->
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
        }
        return executeAsrRequest(client, req, "chat/input_audio:$model", streaming = ::parseChatStream, parse = ::parseChatText)
    }

    /** Optional cloud TTS for phones without any system TTS engine. Returns raw PCM16 24 kHz mono, or null. */
    fun synthesizePcm24k(text: String, baseUrl: String, apiKey: String, onCall: ((okhttp3.Call) -> Unit)? = null): ByteArray? {
        val base = normalizeBaseUrl(baseUrl)
        val url = "$base/audio/speech".toHttpUrlOrNull() ?: return null
        val safeKey = sanitizeHeaderToken(apiKey)
        if (safeKey.isEmpty()) return null
        val host = hostOf(base)
        val (model, voice) = when {
            host == "api.openai.com" -> "gpt-4o-mini-tts" to "alloy"
            host.contains("siliconflow") -> "FunAudioLLM/CosyVoice2-0.5B" to "FunAudioLLM/CosyVoice2-0.5B:anna"
            else -> return null
        }
        val payload = buildJsonObject {
            put("model", model)
            put("voice", voice)
            put("input", text)
            put("response_format", "pcm")
            if (host.contains("siliconflow")) put("sample_rate", 24_000)
        }.toString()
        return runCatching {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $safeKey")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            client.newCall(req).also { onCall?.invoke(it) }.execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()?.takeIf { it.size >= 2 }?.let { if (it.size % 2 == 0) it else it.copyOf(it.size - 1) }
            }
        }.getOrNull()
    }

    private fun execute(req: Request, via: String, parse: (String) -> String?): SolAsrResult =
        executeAsrRequest(client, req, via, parse = parse)

    internal fun parseTranscriptionText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("{")) return trimmed // response_format=text relays
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        return (obj["text"] as? JsonPrimitive)?.content
            ?: ((obj["data"] as? JsonObject)?.get("text") as? JsonPrimitive)?.content
    }

    private fun parseChatStream(lines: Sequence<String>): String? {
        val sb = StringBuilder()
        val decoder = SseTextDeltaDecoder(SseTextDeltaDecoder.Protocol.CHAT)
        for (line in lines) {
            val start = line.indexOfFirst { !it.isWhitespace() }
            if (start < 0 || !line.startsWith("data:", start)) continue
            var offset = start + 5
            while (offset < line.length && line[offset].isWhitespace()) offset++
            if (offset == line.length) continue
            if (line.startsWith("[DONE]", offset) && line.substring(offset).trimEnd() == "[DONE]") return sb.toString()
            if (decoder.decode(line, offset)) {
                decoder.text?.let(sb::append)
                continue
            }
            val obj = runCatching { json.parseToJsonElement(line.substring(offset)) as? JsonObject }.getOrNull() ?: return null
            if (obj["error"] is JsonObject) return null
            val delta = ((obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
            (delta?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(sb::append)
        }
        return null // A truncated stream is never a command, even if some complete clauses arrived.
    }

    internal fun parseChatText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("data:") || trimmed.contains("\ndata:")) {
            return parseChatStream(trimmed.lineSequence())
        }
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val msg = ((obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject ?: return null
        return when (val c = msg["content"]) {
            is JsonPrimitive -> c.content
            is JsonArray -> c.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.content }.joinToString("")
            else -> null
        }
    }

    companion object {
        private val WAV = "audio/wav".toMediaType()
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val ZH_PROMPT = "以下是普通话的句子，使用简体中文。"
        internal const val TRANSCRIBE_INSTRUCTION =
            "请把这段语音逐字转写成文字（中文请用简体）。只输出转写文本本身，不要回答问题、不要解释、不要加引号。若没有可辨识的语音，输出空。"

        /** Single shared base OkHttpClient for all voice HTTP & WebSocket clients (shared ConnectionPool & Dispatcher). */
        internal val sharedVoiceHttp: OkHttpClient by lazy {
            val dispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }
            OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .socketFactory(SolSharedHttp.lowLatencySocketFactory)
                .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val defaultHttp: OkHttpClient by lazy {
            sharedVoiceHttp.newBuilder()
                .callTimeout(40, TimeUnit.SECONDS)
                .build()
        }

        private val TEXT_ONLY_HOSTS = setOf(
            "api.anthropic.com",
            "api.deepseek.com",
            "api.moonshot.cn",
            "api.moonshot.ai",
            "open.bigmodel.cn",
            "ark.cn-beijing.volces.com",
            "api.x.ai",
            "api.mistral.ai",
            "openrouter.ai",
            "api.perplexity.ai",
            "api.cohere.com",
            "api.minimax.chat",
            "api.lingyiwanwu.com",
            "api.baichuan-ai.com",
        )

        private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        /** Strips control characters, whitespace, and non-ASCII runes so OkHttp headers never throw IllegalArgumentException. */
        fun sanitizeHeaderToken(raw: String): String = buildString(raw.length) {
            for (ch in raw.trim()) {
                if (ch.code in 0x21..0x7E) append(ch)
            }
        }

        fun normalizeBaseUrl(raw: String): String {
            var s = raw.trim().trimEnd('/')
            for (suffix in listOf("/chat/completions", "/audio/transcriptions", "/audio/speech")) {
                if (s.endsWith(suffix, ignoreCase = true)) s = s.dropLast(suffix.length).trimEnd('/')
            }
            return s
        }

        fun hostOf(baseUrl: String): String =
            runCatching { URI(normalizeBaseUrl(baseUrl)).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")

        /**
         * Enforces HTTPS for dedicated ASR endpoints; cleartext HTTP is only permitted for
         * loopback (`localhost`, `127.0.0.1`, `::1`) and private RFC1918 LAN addresses.
         */
        fun isAllowedAsrUrl(rawUrl: String): Boolean {
            val normalized = normalizeBaseUrl(rawUrl)
            if (normalized.isEmpty()) return false
            val uri = runCatching { URI(normalized) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return false
            return when (scheme) {
                "https" -> true
                "http" -> isPrivateOrLoopbackHost(host)
                else -> false
            }
        }

        private fun isPrivateOrLoopbackHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
            if (host.startsWith("10.") || host.startsWith("192.168.")) return true
            if (host.startsWith("172.")) {
                val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }

        /** True when [host] is a known text-only LLM provider that has no speech-to-text endpoint. */
        fun isKnownTextOnlyHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            if (h.isEmpty()) return false
            if (h in TEXT_ONLY_HOSTS) return true
            return h.endsWith(".deepseek.com") ||
                h.endsWith(".anthropic.com") ||
                h.endsWith(".moonshot.cn") ||
                h.endsWith(".moonshot.ai") ||
                h.endsWith(".bigmodel.cn") ||
                h.endsWith(".volces.com") ||
                h.endsWith(".x.ai") ||
                h.endsWith(".mistral.ai")
        }

        /** Strict allowlist of cloud hosts known to support `/audio/transcriptions` or `input_audio`. */
        fun isAudioCapableHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h == "api.openai.com" ||
                h.contains("siliconflow") ||
                h.contains("groq") ||
                h.contains("generativelanguage.googleapis.com") ||
                h.contains("dashscope")
        }

        /** Speech-to-text models to try on `/audio/transcriptions`, best first. Empty = endpoint has none. */
        fun transcriptionModelsFor(baseUrl: String): List<String> {
            val host = hostOf(baseUrl)
            return when {
                host == "api.openai.com" -> listOf("gpt-4o-mini-transcribe", "whisper-1")
                host.contains("siliconflow") -> listOf("FunAudioLLM/SenseVoiceSmall", "TeleAI/TeleSpeechASR")
                host.contains("groq") -> listOf("whisper-large-v3-turbo", "whisper-large-v3")
                host.contains("generativelanguage.googleapis.com") -> emptyList()
                host.contains("dashscope") -> emptyList()
                isKnownTextOnlyHost(host) -> emptyList()
                else -> listOf("whisper-1", "gpt-4o-mini-transcribe")
            }
        }

        /**
         * True when the provider should be used for Tier-2 cloud ASR.
         * - For auto-probing the user's BYOK LLM key (`isDedicatedAsr = false`), only allowlisted audio-capable
         *   providers (OpenAI, SiliconFlow, Groq, Gemini, DashScope-Omni) return `true`, so text-only providers
         *   like DeepSeek / Anthropic / Kimi / GLM / Volcengine Ark / xAI / Mistral / random relays NEVER waste
         *   2–5s uploading WAVs to non-existent endpoints!
         * - For an explicitly configured dedicated ASR key (`isDedicatedAsr = true`), any non-text-only custom relay is allowed.
         */
        fun supportsCloudAsr(baseUrl: String, userModel: String, isDedicatedAsr: Boolean = false): Boolean {
            val host = hostOf(baseUrl)
            if (host.isEmpty()) return false
            if (isKnownTextOnlyHost(host)) return false
            if (isDedicatedAsr) return true
            return isAudioCapableHost(host)
        }

        /** Multimodal chat model that accepts `input_audio`, or blank when the provider has none. */
        fun audioChatModelFor(baseUrl: String, userModel: String): String {
            val host = hostOf(baseUrl)
            val m = userModel.trim()
            return when {
                host.contains("generativelanguage.googleapis.com") -> m.takeIf { it.contains("gemini", true) } ?: "gemini-2.5-flash"
                host == "api.openai.com" -> "gpt-4o-audio-preview"
                host.contains("dashscope") -> m.takeIf { it.contains("omni", true) } ?: "qwen-omni-turbo"
                host.contains("siliconflow") || host.contains("groq") -> ""
                isKnownTextOnlyHost(host) -> ""
                else -> m
            }
        }

        /** Strips quotes / trailing punctuation that chat-based transcription sometimes adds. */
        fun cleanTranscript(raw: String): String = raw.trim()
            .removeSurrounding("\"").removeSurrounding("“", "”").removeSurrounding("「", "」")
            .replace(Regex("""^(?:转写(?:结果|文本)?[:：]\s*)"""), "")
            .replace(Regex("""<\|[^|>]*\|>"""), "") // SenseVoice emotion / event tags
            .trim()
    }
}
