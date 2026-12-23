/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor

/**
 * Supercharged Hybrid Speech Recognition Bridge combining:
 * 1. **Priority 1 — On-Device SenseVoice-Small Pro (`SolSenseVoiceOnDeviceEngine`)**:
 *    Self-developed Rust 2024 Kaldi 80-bin Log-Mel + LFR(m=7,n=6) + CMVN frontend, INT8 ONNX Runtime
 *    inference, live pseudo-streaming partials (~650 ms trailing 8 s window), post-CTC hotword biasing
 *    ([SolAsrHotwordCorrector]), and real-time multimodal emotion → 3D StarPet empathy sync.
 * 2. **Priority 2 — 6 SOTA BYOK Cloud ASR Providers (`SolCloudAsrEngine`)**:
 *    Groq Whisper v3 Turbo, OpenAI GPT-4o Transcribe, Aliyun FunASR, Deepgram Nova-3, Doubao Streaming,
 *    and Custom OpenAI-Compat / SiliconFlow SenseVoice, upgraded with [SolAsrHotwordCorrector].
 * 3. **Priority 3 — Zero-Config Android Native `SpeechRecognizer` (`SYSTEM_NATIVE`)**:
 *    Seamless out-of-the-box fallback when neither the on-device model nor a cloud key is active.
 */
class SolLocalNeuralAsr(context: Context) {

    data class StreamStep(
        val text: String,
        val isEndpoint: Boolean,
    )

    private val appContext = context.applicationContext
    private val cloudEngine = SolCloudAsrEngine()
    private val onDeviceEngineLazy = lazy { SolSenseVoiceOnDeviceEngine(appContext) }
    private val onDeviceEngine: SolSenseVoiceOnDeviceEngine get() = onDeviceEngineLazy.value

    /** Most recent multimodal SenseVoice-Small Pro result (language, emotion, audio event, RTF). */
    @Volatile var lastSenseVoiceResult: SenseVoiceResult? = null
        private set

    val isReady: Boolean get() = isPcmTranscriptionReady(appContext)
    val isOnDeviceProReady: Boolean get() = SolSenseVoiceModelManager.isReady(appContext)
    val isOnDeviceProLoaded: Boolean get() = onDeviceEngineLazy.isInitialized() && onDeviceEngine.isLoaded

    /**
     * Releases the ~239 MB on-device ONNX Runtime session cleanly under background memory pressure;
     * transparently lazy-reloads on the next voice turn.
     */
    fun releaseIdleOnDeviceEngine() {
        if (onDeviceEngineLazy.isInitialized() && onDeviceEngine.isLoaded) {
            runCatching { onDeviceEngine.close() }
        }
    }

    val activeProvider: String
        get() {
            if (SolSenseVoiceModelManager.isReady(appContext)) return PROVIDER_SENSEVOICE_ONDEVICE_PRO
            val cfg = SolCloudAsrEngine.resolveActiveAsrConfig(appContext)
            return if (cfg.configured) cfg.provider.id else SolAsrProvider.SYSTEM_NATIVE.id
        }

    suspend fun warmUp(): Boolean = withContext(Dispatchers.Default) {
        if (SolSenseVoiceModelManager.isReady(appContext)) {
            val loaded = runCatching { onDeviceEngine.warmUp() }.getOrDefault(false)
            if (loaded) return@withContext true
        }
        // Only claim PCM transcription readiness when a real direct-PCM backend is configured
        // (SenseVoice ONNX or BYOK Cloud PCM ASR); Android's SpeechRecognizer cannot transcribe raw PCM.
        SolCloudAsrEngine.hasCloudAsrConfigured(appContext)
    }

    /**
     * Opens a new acoustic-VAD buffered ASR session supporting live pseudo-streaming partials
     * via [SolSenseVoiceOnDeviceEngine] when installed, plus full-context ITN final decoding
     * and seamless fallback to [SolCloudAsrEngine].
     */
    fun openSession(autoTranscribeOnEndpoint: Boolean = true): StreamSession? =
        StreamSession(autoTranscribeOnEndpoint = autoTranscribeOnEndpoint)

    /** User-imported speech stays on-device. Never use the normal cloud fallback here. */
    internal suspend fun transcribeDeviceOnly(pcm16: ShortArray, language: String): String {
        check(isOnDeviceProReady) { "SenseVoice model not installed" }
        val id = SolSenseVoiceOnDeviceEngine.languageIdForCode(language)
        val result = onDeviceEngine.transcribeAsync(pcm16 = pcm16, languageId = id, withItn = true)
        return cleanDecodedText(result.text)
    }

    /** Transcribes a PCM16 WAV file on disk via On-Device SenseVoice Pro or [SolCloudAsrEngine]. */
    fun transcribeWavFileForTest(wavPath: String): String {
        val file = File(wavPath)
        require(file.isFile) { "WAV file not found: $wavPath" }
        val pcm16 = parseWavPcm16Mono16k(file.readBytes())
        require(pcm16.isNotEmpty()) { "WAV file contained no readable PCM16 audio: $wavPath" }
        return transcribePcm16(pcm16)
    }

    /**
     * Directly transcribes 16 kHz mono PCM16 samples:
     * - Priority 1: On-Device SenseVoice-Small Pro (`withItn = true`) + Hotwords + Real-Time Emotion → 3D Pet Empathy Sync.
     * - Priority 2: Configured BYOK Cloud ASR provider + [SolAsrHotwordCorrector] boosting.
     */
    fun transcribePcm16(pcm16: ShortArray): String = transcribePcm16(pcm16, allowCloudFallback = true)

    fun transcribePcm16(pcm16: ShortArray, allowCloudFallback: Boolean): String {
        if (pcm16.isEmpty()) return ""
        val asrConfig = SolCloudAsrEngine.resolveActiveAsrConfig(appContext)

        // Priority 1: Strongest On-Device Supercharged SenseVoice-Small Pro
        if (SolSenseVoiceModelManager.isReady(appContext)) {
            val langCode = resolvePreferredLanguageCode(asrConfig)
            val langId = SolSenseVoiceOnDeviceEngine.languageIdForCode(langCode)
            val sv = runCatching {
                onDeviceEngine.transcribe(
                    pcm16 = pcm16,
                    languageId = langId,
                    withItn = true,
                )
            }.onFailure { err ->
                Log.w(TAG, "On-device SenseVoice Pro transcription failed: ${err.message}")
            }.getOrNull()
            if (sv != null) {
                lastSenseVoiceResult = sv
                if (sv.text.isNotBlank()) {
                    syncEmotionToStarPet(sv)
                    return cleanDecodedText(sv.text)
                }
            }
        }

        if (!allowCloudFallback) return ""

        // Priority 2: 6 Cloud BYOK SOTA ASR providers (strictly blocked in LOCAL_ONLY mode!)
        val app = appContext as? ai.sol.next.SolNextApp
        if (app?.realtimeVoicePrefs?.state?.value?.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return ""
        val llmBase = app?.settings?.customApiBaseUrl?.value.orEmpty()
        val llmKey = app?.settings?.customApiKey?.value.orEmpty()
        val llmModel = app?.settings?.customModelId?.value.orEmpty()
        val outcome = cloudEngine.transcribeAuto(
            pcm16 = pcm16,
            sampleRate = SAMPLE_RATE,
            config = asrConfig,
            fallbackLlmBaseUrl = llmBase,
            fallbackLlmApiKey = llmKey,
            fallbackLlmModel = llmModel,
        )
        return when (val r = outcome.result) {
            is SolAsrResult.Text -> {
                val boosted = runCatching {
                    SolAsrHotwordCorrector.correct(text = r.text, context = appContext)
                }.getOrDefault(r.text)
                cleanDecodedText(boosted)
            }
            is SolAsrResult.Failure -> {
                if (!outcome.shouldFallbackToSystem) {
                    Log.w(TAG, "Cloud ASR (${outcome.provider.id}) failed: ${r.kind}/${r.detail}")
                }
                ""
            }
        }
    }

    fun shutdown() {
        if (onDeviceEngineLazy.isInitialized()) {
            runCatching { onDeviceEngine.shutdown() }
        }
    }

    private fun resolvePreferredLanguageCode(asrConfig: VoiceAsrConfig = SolCloudAsrEngine.resolveActiveAsrConfig(appContext)): String {
        if (asrConfig.configured && asrConfig.language.isNotBlank()) {
            return asrConfig.language
        }
        val app = appContext as? ai.sol.next.SolNextApp
        val prefLang = runCatching { app?.realtimeVoicePrefs?.state?.value?.asrLanguage }.getOrNull()
        return prefLang?.takeIf { it.isNotBlank() } ?: asrConfig.language
    }

    private fun syncEmotionToStarPet(sv: SenseVoiceResult) {
        val emotionTag = when {
            sv.emotion.isNotBlank() && !sv.emotion.equals("NEUTRAL", ignoreCase = true) -> sv.emotion
            sv.audioEvent.equals("Laughter", ignoreCase = true) || sv.audioEvent.equals("Crying", ignoreCase = true) -> sv.audioEvent
            else -> return
        }
        runCatching {
            (appContext as? ai.sol.next.SolNextApp)?.starPet?.petEmotionFromAsr(emotionTag)
        }
    }

    inner class StreamSession internal constructor(
        private val autoTranscribeOnEndpoint: Boolean = true,
    ) : AutoCloseable {
        private val sessionLock = Any()
        private val closed = AtomicBoolean(false)
        private val vad = SolAcousticVad(
            sampleRate = SAMPLE_RATE,
            frameMs = SolAcousticVad.DEFAULT_FRAME_MS,
            silenceHangoverMs = SolAcousticVad.DEFAULT_SILENCE_HANGOVER_MS,
        )
        private var buffer = ShortArray(SAMPLE_RATE * 4)
        private var bufferedCount = 0
        private var sawSpeech = false
        private var speechStartSample = -1
        private var transcribedForCurrentSegment = false
        private var lastPartialMs = 0L
        @Volatile private var lastText = ""

        fun feedPcm16(pcm: ShortArray, count: Int = pcm.size): StreamStep {
            val n = count.coerceIn(0, pcm.size)
            if (n == 0 || closed.get()) return StreamStep(lastText, isEndpoint = false)
            var audioToTranscribe: ShortArray? = null
            var partialSnapshot: ShortArray? = null
            var endpointHit = false
            synchronized(sessionLock) {
                if (closed.get()) return StreamStep(lastText, isEndpoint = false)
                val prevBuffered = bufferedCount
                appendLocked(pcm, n)
                var off = 0
                val frameStep = SolAcousticVad.DEFAULT_FRAME_SAMPLES
                while (off < n) {
                    val take = minOf(frameStep, n - off)
                    val slice = if (off == 0 && take == n && pcm.size == n) pcm else pcm.copyOfRange(off, off + take)
                    val res = vad.processFrame(slice, take)
                    if (res.isSpeech) {
                        if (!sawSpeech) {
                            sawSpeech = true
                            speechStartSample = (prevBuffered + off).coerceAtLeast(0)
                        }
                    }
                    if (res.endpointCommitted) endpointHit = true
                    off += take
                }
                if (endpointHit && sawSpeech && autoTranscribeOnEndpoint && !transcribedForCurrentSegment && bufferedCount >= MIN_TRANSCRIBE_SAMPLES) {
                    transcribedForCurrentSegment = true
                    audioToTranscribe = buffer.copyOf(bufferedCount)
                } else if (
                    sawSpeech &&
                    !endpointHit &&
                    !transcribedForCurrentSegment &&
                    bufferedCount >= PARTIAL_MIN_SAMPLES &&
                    SolSenseVoiceModelManager.isReady(appContext)
                ) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastPartialMs >= PARTIAL_INTERVAL_MS) {
                        lastPartialMs = nowMs
                        val maxWindowStart = (bufferedCount - PARTIAL_MAX_WINDOW_SAMPLES).coerceAtLeast(0)
                        val speechBase = if (speechStartSample > PARTIAL_PRE_ROLL_SAMPLES &&
                            (bufferedCount - (speechStartSample - PARTIAL_PRE_ROLL_SAMPLES)) >= PARTIAL_MIN_SAMPLES
                        ) {
                            speechStartSample - PARTIAL_PRE_ROLL_SAMPLES
                        } else {
                            0
                        }
                        val windowStart = maxOf(maxWindowStart, speechBase)
                        partialSnapshot = buffer.copyOfRange(windowStart, bufferedCount)
                    }
                }
            }
            if (audioToTranscribe != null) {
                // Full-context ITN pass + real-time Emotion -> 3D Pet Empathy Sync
                val text = runCatching { transcribePcm16(audioToTranscribe!!) }.getOrDefault("")
                synchronized(sessionLock) {
                    if (!closed.get() && text.isNotEmpty()) {
                        lastText = text
                    }
                }
            } else if (partialSnapshot != null) {
                // Supercharge #4: Live pseudo-streaming partial hypothesis outside sessionLock (~650 ms cadence)
                val langId = SolSenseVoiceOnDeviceEngine.languageIdForCode(resolvePreferredLanguageCode())
                val partialRes = runCatching {
                    onDeviceEngine.transcribePartial(
                        pcm16 = partialSnapshot!!,
                        languageId = langId,
                        withItn = false,
                        minIntervalMs = 0L,
                        maxWindowSec = PARTIAL_MAX_WINDOW_SEC,
                        force = true,
                    )
                }.getOrNull()
                val partialText = partialRes?.text?.let(::cleanDecodedText).orEmpty()
                if (partialText.isNotBlank()) {
                    synchronized(sessionLock) {
                        if (!closed.get() && !transcribedForCurrentSegment) {
                            lastText = partialText
                        }
                    }
                }
            }
            return StreamStep(text = lastText, isEndpoint = endpointHit)
        }

        /** Flushes any buffered speech through full-context ITN decoding + emotion sync and closes cleanly. */
        fun finish(@Suppress("UNUSED_PARAMETER") trailingSilenceMs: Int = LIVE_TAIL_SILENCE_MS): String {
            val audioSnapshot: ShortArray?
            synchronized(sessionLock) {
                if (closed.get()) return lastText
                audioSnapshot = if (!transcribedForCurrentSegment && bufferedCount >= MIN_TRANSCRIBE_SAMPLES) {
                    transcribedForCurrentSegment = true
                    buffer.copyOf(bufferedCount)
                } else {
                    null
                }
            }
            if (audioSnapshot != null) {
                val decoded = runCatching { transcribePcm16(audioSnapshot) }.getOrDefault("")
                if (decoded.isNotEmpty()) lastText = decoded
            }
            close()
            return lastText
        }

        fun reset() {
            synchronized(sessionLock) {
                if (closed.get()) return
                bufferedCount = 0
                sawSpeech = false
                speechStartSample = -1
                transcribedForCurrentSegment = false
                lastPartialMs = 0L
                lastText = ""
                vad.reset()
            }
            if (onDeviceEngineLazy.isInitialized()) {
                onDeviceEngine.resetPartialThrottle()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(sessionLock) {
                bufferedCount = 0
                sawSpeech = false
                speechStartSample = -1
                transcribedForCurrentSegment = false
                lastPartialMs = 0L
                vad.reset()
            }
        }

        private fun appendLocked(pcm: ShortArray, count: Int) {
            val maxAllowed = MAX_BUFFER_SAMPLES - bufferedCount
            if (maxAllowed <= 0) return
            val take = minOf(count, maxAllowed)
            val needed = bufferedCount + take
            if (needed > buffer.size) {
                val newCap = maxOf(buffer.size * 2, needed).coerceAtMost(MAX_BUFFER_SAMPLES)
                buffer = buffer.copyOf(newCap)
            }
            System.arraycopy(pcm, 0, buffer, bufferedCount, take)
            bufferedCount += take
        }
    }

    companion object {
        private const val TAG = "SolLocalNeuralAsr"
        const val PROVIDER_SENSEVOICE_ONDEVICE_PRO = "sensevoice_ondevice_pro"
        const val SAMPLE_RATE = 16_000
        internal const val LIVE_TAIL_SILENCE_MS = 420
        internal const val OFFLINE_TAIL_SILENCE_MS = 640
        private const val MIN_TRANSCRIBE_SAMPLES = SAMPLE_RATE / 5 // 200 ms minimum
        private const val PARTIAL_MIN_SAMPLES = SAMPLE_RATE / 2 // 500 ms minimum before first partial
        private const val PARTIAL_PRE_ROLL_SAMPLES = SAMPLE_RATE * 3 / 10 // 300 ms pre-roll
        private const val PARTIAL_MAX_WINDOW_SEC = 8.0f
        private const val PARTIAL_MAX_WINDOW_SAMPLES = SAMPLE_RATE * 8 // 8 s trailing pseudo-streaming window
        private const val PARTIAL_INTERVAL_MS = 650L
        private const val MAX_BUFFER_SAMPLES = SAMPLE_RATE * 45 // 45 s safety cap

        private val CJK_SPACE_CJK = Regex("""([\u4E00-\u9FFF\u3400-\u4DBF])\s+(?=[\u4E00-\u9FFF\u3400-\u4DBF])""")
        private val SPACE_BEFORE_PUNCT = Regex("""\s+([，。！？；：、,.!?;:])""")
        private val SPACE_AFTER_FULLWIDTH_PUNCT = Regex("""([，。！？；：、])\s+""")

        /**
         * True ONLY when real raw-PCM transcription is ready (downloaded On-Device SenseVoice ONNX
         * OR a configured BYOK Cloud PCM ASR provider). Never returns true merely because Android's
         * mic-bound `SpeechRecognizer` exists, since it cannot transcribe raw PCM buffers.
         */
        fun isPcmTranscriptionReady(context: Context): Boolean =
            SolSenseVoiceModelManager.isReady(context) || SolCloudAsrEngine.hasCloudAsrConfigured(context)

        /** True when On-Device SenseVoice-Small Pro or a configured BYOK direct-PCM Cloud ASR is ready. */
        fun isAvailable(context: Context): Boolean = isPcmTranscriptionReady(context)

        /** True when the verified On-Device SenseVoice-Small Pro INT8 model is installed on disk. */
        fun isOnDeviceProReady(context: Context): Boolean = SolSenseVoiceModelManager.isReady(context)

        /** True when direct PCM cloud transcription (without mic-bound SpeechRecognizer) is configured. */
        fun hasDirectCloudAsr(context: Context): Boolean = SolCloudAsrEngine.hasCloudAsrConfigured(context)

        /**
         * Normalizes bilingual ZH+EN+Punctuation transcript spacing: removes stray spaces between CJK
         * characters and before punctuation while preserving natural spacing around English words.
         */
        internal fun cleanDecodedText(raw: String): String {
            if (raw.isBlank()) return ""
            var s = raw
                .replace('\u2581', ' ')
                .replace(Regex("""\s+"""), " ")
                .trim()
            s = CJK_SPACE_CJK.replace(s, "$1")
            s = SPACE_BEFORE_PUNCT.replace(s, "$1")
            s = SPACE_AFTER_FULLWIDTH_PUNCT.replace(s, "$1")
            return s.trim()
        }

        fun transcribeWavFileForTest(context: Context, wavPath: String): String {
            val asr = SolLocalNeuralAsr(context)
            return try {
                asr.transcribeWavFileForTest(wavPath)
            } finally {
                runCatching { asr.shutdown() }
            }
        }

        /**
         * Pure-JVM PCM16 RIFF/WAVE reader that handles arbitrary extra chunks (`LIST`/`JUNK`/`fact`),
         * downmixes multi-channel audio to mono, and linearly resamples to 16 kHz if needed.
         */
        internal fun parseWavPcm16Mono16k(wav: ByteArray): ShortArray {
            val (mono, sampleRate) = parseWavPcm16MonoWithRate(wav)
            if (mono.isEmpty() || sampleRate <= 0) return ShortArray(0)
            if (sampleRate == SAMPLE_RATE) return mono
            val outLen = ((mono.size.toLong() * SAMPLE_RATE) / sampleRate).toInt().coerceAtLeast(1)
            val resampled = ShortArray(outLen)
            val ratio = sampleRate.toDouble() / SAMPLE_RATE.toDouble()
            for (i in 0 until outLen) {
                val srcPos = i * ratio
                val i0 = floor(srcPos).toInt().coerceIn(0, mono.size - 1)
                val i1 = (i0 + 1).coerceAtMost(mono.size - 1)
                val frac = srcPos - i0
                val sample = mono[i0] * (1.0 - frac) + mono[i1] * frac
                resampled[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return resampled
        }

        /** Parses any canonical PCM16 RIFF/WAVE payload to mono shorts while returning its native sample rate. */
        internal fun parseWavPcm16MonoWithRate(wav: ByteArray): Pair<ShortArray, Int> {
            if (wav.size < 44) return ShortArray(0) to 0
            if (String(wav, 0, 4, Charsets.US_ASCII) != "RIFF") return ShortArray(0) to 0
            if (String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") return ShortArray(0) to 0

            val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            var audioFormat = 1
            var channels = 1
            var sampleRate = SAMPLE_RATE
            var bitsPerSample = 16
            var dataOffset = -1
            var dataSize = 0

            var pos = 12
            while (pos + 8 <= wav.size) {
                val id = String(wav, pos, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(pos + 4)
                val bodyStart = pos + 8
                if (chunkSize < 0 || bodyStart > wav.size) break
                val safeSize = minOf(chunkSize, wav.size - bodyStart)
                when (id) {
                    "fmt " -> if (safeSize >= 16) {
                        audioFormat = bb.getShort(bodyStart).toInt() and 0xFFFF
                        channels = (bb.getShort(bodyStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                        sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(1)
                        bitsPerSample = bb.getShort(bodyStart + 14).toInt() and 0xFFFF
                    }
                    "data" -> {
                        dataOffset = bodyStart
                        dataSize = safeSize
                        break
                    }
                }
                val nextPos = bodyStart.toLong() + chunkSize.toLong() + (chunkSize and 1).toLong()
                if (nextPos <= pos.toLong() || nextPos > wav.size.toLong()) break
                pos = nextPos.toInt()
            }

            if (dataOffset < 0 || audioFormat != 1 || bitsPerSample != 16) return ShortArray(0) to 0
            val bytesPerFrame = channels * 2
            val frameCount = dataSize / bytesPerFrame
            if (frameCount <= 0) return ShortArray(0) to 0

            val mono = ShortArray(frameCount)
            var idx = dataOffset
            for (f in 0 until frameCount) {
                var sum = 0
                for (c in 0 until channels) {
                    sum += bb.getShort(idx).toInt()
                    idx += 2
                }
                mono[f] = (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return mono to sampleRate
        }
    }
}

/**
 * Lightweight SoC & voice runtime telemetry helper.
 */
object SolNeuralExecutionProvider {
    const val PROVIDER_ONDEVICE_PRO = SolLocalNeuralAsr.PROVIDER_SENSEVOICE_ONDEVICE_PRO
    const val PROVIDER_DSP = "dsp"
    const val PROVIDER_CLOUD = "cloud"
    const val PROVIDER_SYSTEM = "system"

    fun socLabel(): String = runCatching {
        val mfr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.orEmpty() else ""
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else Build.HARDWARE.orEmpty()
        listOf(mfr, model).filter { it.isNotBlank() && it != "unknown" }.joinToString(" ").ifBlank { Build.HARDWARE.orEmpty() }
    }.getOrDefault("")
}
