/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Built-in zero-config Free Cloud Voice client (`https://api.solnext.app/v1/voice`).
 *
 * Provides instant, zero-API-key, zero-model-download cloud speech recognition and natural neural
 * voice synthesis out of the box on every Android device (China & global), with:
 * - HTTP/2 connection pre-warming on voice session start
 * - Fast bounded timeouts + independent ASR/TTS circuit breakers so offline devices fall back
 *   immediately to local SenseVoice / Android built-in SpeechRecognizer & TextToSpeech
 * - Client-side LRU cache for repeated short confirmations & greetings (0 ms latency)
 * - Instant per-call cancellation for sub-50 ms barge-in
 */
class SolFreeCloudVoiceClient(
    baseUrl: String = DEFAULT_BASE_URL,
    private val asrHttp: OkHttpClient = defaultAsrHttp,
    private val ttsHttp: OkHttpClient = defaultTtsHttp,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val normalizedBase = baseUrl.trim().trimEnd('/')
    val healthUrl: String = "$normalizedBase/health"
    val asrUrl: String = "$normalizedBase/audio/transcriptions"
    val ttsUrl: String = "$normalizedBase/audio/speech"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val lastWarmMs = AtomicLong(0L)

    // Independent circuit breakers for ASR and TTS
    private val asrConsecutiveFailures = AtomicInteger(0)
    private val asrCooldownUntilMs = AtomicLong(0L)
    private val ttsConsecutiveFailures = AtomicInteger(0)
    private val ttsCooldownUntilMs = AtomicLong(0L)

    // Lightweight client-side LRU cache for short TTS phrases (<= 48 chars)
    private val ttsCacheLock = Any()
    private val ttsCache = object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > MAX_CLIENT_TTS_CACHE_ENTRIES
    }

    fun isAsrCoolingDown(): Boolean = clockMs() < asrCooldownUntilMs.get()

    fun isTtsCoolingDown(): Boolean = clockMs() < ttsCooldownUntilMs.get()

    fun resetAsrBreaker() {
        asrConsecutiveFailures.set(0)
        asrCooldownUntilMs.set(0L)
    }

    fun resetTtsBreaker() {
        ttsConsecutiveFailures.set(0)
        ttsCooldownUntilMs.set(0L)
    }

    fun resetCircuitBreakers() {
        resetAsrBreaker()
        resetTtsBreaker()
    }

    /** Pre-warms TCP + TLS 1.3 + HTTP/2 connection pool to the free cloud voice gateway (throttled to 45 s). */
    fun warmConnection() {
        val now = clockMs()
        val prev = lastWarmMs.get()
        if (now - prev < WARM_INTERVAL_MS) return
        if (!lastWarmMs.compareAndSet(prev, now)) return
        val parsed = healthUrl.toHttpUrlOrNull() ?: return
        runCatching {
            val req = Request.Builder()
                .url(parsed)
                .header(CLIENT_HEADER_NAME, CLIENT_HEADER_VALUE)
                .get()
                .build()
            asrHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = readBoundedBody(resp, MAX_HEALTH_RESPONSE_BYTES)?.toString(Charsets.UTF_8).orEmpty()
                    val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                    val ok = (obj?.get("ok") as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
                    // Only reset the ASR circuit breaker on verified gateway health; TTS upstream recovers independently.
                    if (ok) resetAsrBreaker()
                }
            }
        }
    }

    /** Transcribes raw 16 kHz mono PCM16 little-endian bytes via built-in Free Cloud ASR. */
    fun transcribePcm16(
        pcm16Le: ByteArray,
        sampleRate: Int = 16_000,
        language: String = "auto",
    ): SolAsrResult {
        if (pcm16Le.size < 320) {
            return SolAsrResult.Failure(SolAsrResult.Kind.EMPTY, "too_short")
        }
        val wav = encodePcm16ToWav(pcm16Le, sampleRate = sampleRate)
        return transcribeWav(wav, language = language)
    }

    /** Transcribes canonical WAV audio bytes via built-in Free Cloud ASR (`POST /audio/transcriptions`). */
    fun transcribeWav(
        wav: ByteArray,
        language: String = "auto",
        endpointOverride: String = "",
        onCall: ((Call) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): SolAsrResult {
        if (wav.size <= 44) {
            return SolAsrResult.Failure(SolAsrResult.Kind.EMPTY, "empty_wav")
        }
        val targetUrl = endpointOverride.trim().ifBlank { asrUrl }
        if (endpointOverride.isBlank() && isAsrCoolingDown()) {
            return SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "cooldown")
        }
        val parsedUrl = targetUrl.toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(language)
        val req = runCatching {
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "voice.wav", wav.toRequestBody(WAV_MEDIA_TYPE))
                .addFormDataPart("model", DEFAULT_ASR_MODEL)
                .addFormDataPart("response_format", "json")
            if (cleanLang.isNotEmpty() && cleanLang != "auto") {
                form.addFormDataPart("language", cleanLang)
            }
            Request.Builder()
                .url(parsedUrl)
                .header(CLIENT_HEADER_NAME, CLIENT_HEADER_VALUE)
                .post(form.build())
                .build()
        }.getOrElse { err ->
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
        }

        val result = executeAsrRequest(asrHttp, req, "sol_free_cloud", onCall = onCall, isCancelled = isCancelled) { raw -> parseTextJson(raw) }
        when (result) {
            is SolAsrResult.Text -> {
                asrConsecutiveFailures.set(0)
                asrCooldownUntilMs.set(0L)
            }
            is SolAsrResult.Failure -> {
                if (result.kind == SolAsrResult.Kind.EMPTY) {
                    asrConsecutiveFailures.set(0)
                } else if (result.kind == SolAsrResult.Kind.NETWORK || result.kind == SolAsrResult.Kind.RATE_LIMITED) {
                    if (endpointOverride.isBlank() && asrConsecutiveFailures.incrementAndGet() >= CIRCUIT_BREAKER_THRESHOLD) {
                        asrCooldownUntilMs.set(clockMs() + CIRCUIT_BREAKER_COOLDOWN_MS)
                    }
                }
            }
        }
        return result
    }

    /**
     * Synthesizes natural neural speech MP3 via built-in Free Cloud TTS (`POST /audio/speech`).
     * Returns `null` on cancellation, timeout, or network/server unavailability so the caller
     * falls back immediately to Android built-in `TextToSpeech`.
     */
    fun synthesizeSpeech(
        text: String,
        sid: Int = SolLocalNeuralTts.SID_ZH_FEMALE_CLEAR,
        speed: Float = SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE,
        onCall: ((Call) -> Unit)? = null,
        endpointOverride: String = "",
    ): ByteArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val targetUrl = endpointOverride.trim().ifBlank { ttsUrl }
        if (endpointOverride.isBlank() && isTtsCoolingDown()) return null
        val parsedUrl = targetUrl.toHttpUrlOrNull() ?: return null

        val normSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
        val clampedSpeed = speed.coerceIn(0.6f, 1.6f)
        val speedBucket = ((clampedSpeed * 20f).toInt())
        val cacheKey = if (endpointOverride.isBlank() && clean.length <= MAX_CACHEABLE_TEXT_CHARS) {
            "$normSid|$speedBucket|$clean"
        } else {
            null
        }
        if (cacheKey != null) {
            synchronized(ttsCacheLock) { ttsCache[cacheKey] }?.let { return it }
        }

        val payload = buildJsonObject {
            put("model", DEFAULT_TTS_MODEL)
            put("voice", "sid:$normSid")
            put("input", clean.take(MAX_TTS_INPUT_CHARS))
            put("response_format", "mp3")
            put("speed", clampedSpeed.toDouble())
        }.toString()

        val req = Request.Builder()
            .url(parsedUrl)
            .header(CLIENT_HEADER_NAME, CLIENT_HEADER_VALUE)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        var activeCall: Call? = null
        return try {
            val call = ttsHttp.newCall(req)
            activeCall = call
            onCall?.invoke(call)
            if (call.isCanceled()) return null
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (endpointOverride.isBlank() && (resp.code >= 500 || resp.code == 429)) {
                        tripTtsFailure()
                    }
                    return null
                }
                val bytes = readBoundedBody(resp, MAX_TTS_RESPONSE_BYTES)?.takeIf { it.size >= 128 } ?: return null
                ttsConsecutiveFailures.set(0)
                ttsCooldownUntilMs.set(0L)
                if (cacheKey != null && bytes.size <= MAX_CACHEABLE_AUDIO_BYTES) {
                    synchronized(ttsCacheLock) { ttsCache[cacheKey] = bytes }
                }
                bytes
            }
        } catch (_: IOException) {
            if (activeCall?.isCanceled() != true && endpointOverride.isBlank()) {
                tripTtsFailure()
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBoundedBody(resp: okhttp3.Response, maxBytes: Int): ByteArray? {
        val source = resp.body?.source() ?: return null
        if (source.request(maxBytes.toLong() + 1L)) return null
        return source.readByteArray()
    }

    private fun tripTtsFailure() {
        if (ttsConsecutiveFailures.incrementAndGet() >= CIRCUIT_BREAKER_THRESHOLD) {
            ttsCooldownUntilMs.set(clockMs() + CIRCUIT_BREAKER_COOLDOWN_MS)
        }
    }

    private fun parseTextJson(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("{")) return trimmed
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        return (obj["text"] as? JsonPrimitive)?.content
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.solnext.app/v1/voice"
        const val DEFAULT_ASR_URL = "$DEFAULT_BASE_URL/audio/transcriptions"
        const val DEFAULT_TTS_URL = "$DEFAULT_BASE_URL/audio/speech"
        const val DEFAULT_ASR_MODEL = "sensevoice-small"
        const val DEFAULT_TTS_MODEL = "sol-neural-tts"
        const val CLIENT_HEADER_NAME = "X-Sol-Client"
        const val CLIENT_HEADER_VALUE = "codex-go/0.3.8"

        private const val WARM_INTERVAL_MS = 45_000L
        private const val CIRCUIT_BREAKER_THRESHOLD = 2
        private const val CIRCUIT_BREAKER_COOLDOWN_MS = 25_000L
        private const val MAX_CLIENT_TTS_CACHE_ENTRIES = 24
        private const val MAX_CACHEABLE_TEXT_CHARS = 48
        private const val MAX_CACHEABLE_AUDIO_BYTES = 192 * 1024
        private const val MAX_TTS_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_HEALTH_RESPONSE_BYTES = 16 * 1024
        const val MAX_TTS_INPUT_CHARS = 600

        /** Splits arbitrarily long TTS text into sentence-aligned chunks <= [maxChars] without dropping tail text. */
        internal fun splitForSynthesis(text: String, maxChars: Int = MAX_TTS_INPUT_CHARS): List<String> {
            val clean = text.trim()
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= maxChars) return listOf(clean)
            val sentences = SolVoiceTts.splitIntoSentences(clean)
            val out = ArrayList<String>()
            val cur = StringBuilder()
            for (s in sentences) {
                if (s.length > maxChars) {
                    if (cur.isNotEmpty()) {
                        out += cur.toString().trim()
                        cur.clear()
                    }
                    var off = 0
                    while (off < s.length) {
                        out += s.substring(off, minOf(off + maxChars, s.length))
                        off += maxChars
                    }
                } else if (cur.length + s.length > maxChars) {
                    if (cur.isNotEmpty()) out += cur.toString().trim()
                    cur.clear()
                    cur.append(s)
                } else {
                    cur.append(s)
                }
            }
            if (cur.isNotEmpty()) out += cur.toString().trim()
            return out.filter { it.isNotEmpty() }
        }

        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Tight interactive ASR budget so weak mobile links fail over quickly instead of hanging 24s.
        private val defaultAsrHttp: OkHttpClient by lazy {
            SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5_500, TimeUnit.MILLISECONDS)
                .callTimeout(6_500, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val defaultTtsHttp: OkHttpClient by lazy {
            SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4_500, TimeUnit.MILLISECONDS)
                .callTimeout(5_500, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }
    }
}

/** Shared singleton pointing at the official zero-config Free Cloud Voice gateway (`api.solnext.app`). */
object SolFreeCloudVoice {
    const val BASE_URL = SolFreeCloudVoiceClient.DEFAULT_BASE_URL
    const val ASR_URL = SolFreeCloudVoiceClient.DEFAULT_ASR_URL
    const val TTS_URL = SolFreeCloudVoiceClient.DEFAULT_TTS_URL

    private val client: SolFreeCloudVoiceClient by lazy { SolFreeCloudVoiceClient() }

    fun isAsrCoolingDown(): Boolean = client.isAsrCoolingDown()

    fun isTtsCoolingDown(): Boolean = client.isTtsCoolingDown()

    fun resetCircuitBreakers() = client.resetCircuitBreakers()

    fun warmConnection() = client.warmConnection()

    fun transcribePcm16(
        pcm16Le: ByteArray,
        sampleRate: Int = 16_000,
        language: String = "auto",
    ): SolAsrResult = client.transcribePcm16(pcm16Le, sampleRate = sampleRate, language = language)

    fun transcribeWav(
        wav: ByteArray,
        language: String = "auto",
        endpointOverride: String = "",
        onCall: ((Call) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): SolAsrResult = client.transcribeWav(
        wav,
        language = language,
        endpointOverride = endpointOverride,
        onCall = onCall,
        isCancelled = isCancelled,
    )

    fun synthesizeSpeech(
        text: String,
        sid: Int = SolLocalNeuralTts.SID_ZH_FEMALE_CLEAR,
        speed: Float = SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE,
        onCall: ((Call) -> Unit)? = null,
        endpointOverride: String = "",
    ): ByteArray? = client.synthesizeSpeech(
        text = text,
        sid = sid,
        speed = speed,
        onCall = onCall,
        endpointOverride = endpointOverride,
    )
}
