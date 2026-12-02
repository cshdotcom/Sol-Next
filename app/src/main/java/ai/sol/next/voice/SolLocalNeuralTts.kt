/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-ONNX TTS Bridge powering PCM synthesis (e.g. carrier AI Phone Call uplink pipes) and shared
 * voice preset/preview coordination across [SolVoiceTts] and [ai.sol.next.os.SolVoiceSpeaker].
 *
 * - **Default mode**: Uses Android built-in `TextToSpeech.synthesizeToFile(...)` to render crisp
 *   local ZH/EN system voices into PCM chunks with ZERO bundled model assets and ZERO cloud cost.
 * - **Optional BYOK Cloud TTS**: When `cloudTtsEnabled == true` in [SolRealtimeVoicePrefs], fetches
 *   PCM/WAV from `/v1/audio/speech` and seamlessly falls back to Android built-in `TextToSpeech` on failure.
 */
class SolLocalNeuralTts(context: Context) {

    private val appContext = context.applicationContext
    private val activeUtteranceIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var instanceClosed = false

    val isReady: Boolean get() = sharedSysTtsReady
    val activeProvider: String
        get() {
            val cfg = runCatching {
                (appContext as? ai.sol.next.SolNextApp)?.realtimeVoicePrefs?.state?.value
            }.getOrNull()
            return if (cfg?.hasCloudTtsConfigured == true) "cloud-tts" else "system-tts"
        }
    val numSpeakers: Int get() = VOICE_PRESETS.size

    /** Returns the user's live preferred voice preset ID from [ai.sol.next.settings.SolSettingsStore]. */
    fun currentPreferredSid(): Int = resolvePreferredSid(appContext)

    /** Lazily binds the shared Android `TextToSpeech` instance off the Main thread. */
    suspend fun warmUp(): Boolean = withContext(Dispatchers.Default) {
        ensureSystemTts() != null
    }

    /**
     * Synthesizes [text] into PCM float chunks `(samples, sampleRate)` via a double-buffered clause pipeline.
     * Primarily used by [ai.sol.next.calls.SolLocalNeuralCallSession] to feed carrier call uplink pipes.
     *
     * Priority:
     * 1. Optional BYOK Cloud TTS (`/v1/audio/speech`, PCM 24 kHz) ONLY when `cloudTtsEnabled == true`.
     * 2. Android built-in `TextToSpeech.synthesizeToFile(...)` (default, 0 MB bundled assets!).
     */
    fun synthesizeStream(
        text: String,
        sid: Int = USE_PREFERRED_SID,
        speed: Float = DEFAULT_SPEED,
        onChunk: (FloatArray, Int) -> Boolean,
    ): Boolean {
        if (instanceClosed) return false
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val preferredSid = if (sid >= 0) normalizeVoiceSid(sid) else currentPreferredSid()
        val rtCfg = runCatching {
            (appContext as? ai.sol.next.SolNextApp)?.realtimeVoicePrefs?.state?.value
        }.getOrNull()
        // Respect the user's configured speech rate slider when caller uses default speed.
        val configuredRate = rtCfg?.ttsSpeechRate
        val effectiveSpeed = if (
            configuredRate != null && kotlin.math.abs(speed - DEFAULT_SPEED) < 1e-3f
        ) {
            configuredRate.coerceIn(0.55f, 1.8f)
        } else {
            resolveEffectiveSpeed(speed, preferredSid, numSpeakers = 1)
        }
        val configuredPitch = (rtCfg?.ttsPitch ?: SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH).coerceIn(0.6f, 1.6f)
        val sentences = splitIntoClauses(clean)
        if (sentences.isEmpty()) return false

        return runPipelinedSynthesis(
            clauses = sentences,
            synthesizeClause = { clause ->
                if (instanceClosed) return@runPipelinedSynthesis null
                if (rtCfg != null && rtCfg.hasCloudTtsConfigured) {
                    val cloudChunk = synthesizeClauseViaCloudPcm(clause, rtCfg, preferredSid, effectiveSpeed)
                    if (cloudChunk != null) return@runPipelinedSynthesis cloudChunk
                }
                synthesizeClauseViaSystemTts(clause, preferredSid, effectiveSpeed, configuredPitch)
            },
            onChunk = onChunk,
        )
    }

    /** Test helper: synthesizes [text] into a canonical RIFF/WAVE file on disk and returns metrics. */
    fun synthesizeToWavFileForTest(
        text: String,
        outPath: String,
        sid: Int = DEFAULT_SID,
        speed: Float = DEFAULT_SPEED,
    ): String {
        val t0 = SystemClock.elapsedRealtime()
        val pcmOut = ByteArrayOutputStream(DEFAULT_SAMPLE_RATE * 2 * 4)
        var outSr = DEFAULT_SAMPLE_RATE
        var totalSamples = 0
        var chunks = 0
        val ok = synthesizeStream(text, sid = sid, speed = speed) { samples, sr ->
            outSr = sr
            chunks++
            totalSamples += samples.size
            val s16 = floatPcmToPcm16(samples)
            val bytes = ByteArray(s16.size * 2)
            for (i in s16.indices) {
                val v = s16[i].toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            pcmOut.write(bytes)
            true
        }
        val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        require(ok && totalSamples > 0) { "System/Cloud TTS produced empty audio" }
        val wav = encodePcm16ToWav(pcmOut.toByteArray(), sampleRate = outSr, channels = 1)
        val outFile = File(outPath)
        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { it.write(wav) }
        val audioDurationSec = totalSamples.toDouble() / outSr.toDouble()
        val rtf = if (audioDurationSec > 0.0) (elapsedMs / 1000.0) / audioDurationSec else 0.0
        return String.format(
            Locale.US,
            "OK|sr=%d|samples=%d|chunks=%d|ms=%d|audio_sec=%.2f|rtf=%.3f|path=%s",
            outSr, totalSamples, chunks, elapsedMs, audioDurationSec, rtf, outFile.absolutePath,
        )
    }

    /**
     * Stops active synthesis for THIS instance and immediately unblocks any waiting file-synthesis
     * latches without destroying the process-shared [sharedSysTts] singleton used by other sessions.
     */
    fun shutdown() {
        instanceClosed = true
        val hadActive = activeUtteranceIds.isNotEmpty()
        val toRelease = activeUtteranceIds.toList()
        activeUtteranceIds.clear()
        toRelease.forEach { uttId -> completeFileWaiter(uttId, ok = false) }
        if (hadActive) {
            runCatching { sharedSysTts?.stop() }
        }
    }

    private fun synthesizeClauseViaCloudPcm(
        clause: String,
        cfg: SolRealtimeVoiceConfig,
        sid: Int,
        speed: Float,
    ): SynthChunk? {
        val pcmBytes = SolVoiceTts.fetchCloudTtsAudioBytes(
            text = clause.take(360),
            cfg = cfg,
            sid = sid,
            speed = speed,
            responseFormat = "pcm",
        ) ?: return null

        // Some relays return a WAV container even when pcm was requested; parse either cleanly!
        if (pcmBytes.size >= 44 && String(pcmBytes, 0, 4, Charsets.US_ASCII) == "RIFF") {
            val (mono, sr) = SolLocalNeuralAsr.parseWavPcm16MonoWithRate(pcmBytes)
            if (mono.isEmpty() || sr <= 0) return null
            val floats = FloatArray(mono.size) { i -> mono[i] / 32768f }
            applyMicroRamp(floats, sr)
            return SynthChunk(floats, sr)
        }
        val count = pcmBytes.size / 2
        val floats = FloatArray(count) { i ->
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt() shl 8
            ((hi or lo).toShort()) / 32768f
        }
        applyMicroRamp(floats, DEFAULT_SAMPLE_RATE)
        return SynthChunk(floats, DEFAULT_SAMPLE_RATE)
    }

    private fun synthesizeClauseViaSystemTts(
        clause: String,
        sid: Int,
        speed: Float,
        basePitch: Float = SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH,
    ): SynthChunk? {
        if (instanceClosed) return null
        val engine = ensureSystemTts() ?: return null
        val tmpFile = runCatching {
            File.createTempFile("sol_sys_tts_", ".wav", appContext.cacheDir)
        }.getOrNull() ?: return null
        val uttId = "sol_file_tts_${System.nanoTime()}"
        val latch = CountDownLatch(1)
        val success = AtomicBoolean(false)
        fileSynthWaiters[uttId] = latch to success
        activeUtteranceIds.add(uttId)
        try {
            if (instanceClosed) return null
            synchronized(synthCallLock) {
                if (instanceClosed) return null
                val preferEnglish = isEnglishVoiceSid(sid) && !containsCjk(clause)
                val targetLocale = if (preferEnglish) Locale.US else Locale.SIMPLIFIED_CHINESE
                val selected = SolVoiceTts.selectBestLocalVoiceWithGender(
                    engine = engine,
                    targetLocale = targetLocale,
                    preferMale = sid == SID_ZH_MALE_CALM,
                )
                val appliedVoiceOk = selected.voice != null &&
                    runCatching { engine.setVoice(selected.voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
                if (!appliedVoiceOk) {
                    runCatching { engine.setLanguage(targetLocale) }
                }
                val effectiveGender = if (appliedVoiceOk) selected.gender else SolVoiceTts.VoiceGender.UNKNOWN
                val (rateAdj, pitchAdj) = SolVoiceTts.resolvePresetProsody(sid, effectiveGender)
                runCatching { engine.setSpeechRate((speed * rateAdj).coerceIn(0.55f, 1.8f)) }
                runCatching { engine.setPitch((basePitch * pitchAdj).coerceIn(0.50f, 1.6f)) }
                val rc = runCatching {
                    engine.synthesizeToFile(clause, Bundle(), tmpFile, uttId)
                }.getOrDefault(TextToSpeech.ERROR)
                if (rc != TextToSpeech.SUCCESS) {
                    fileSynthWaiters.remove(uttId)
                    return null
                }
            }
            val finished = runCatching { latch.await(FILE_SYNTH_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished || !success.get() || instanceClosed || !tmpFile.isFile || tmpFile.length() < 44L) {
                return null
            }
            val wavBytes = runCatching { tmpFile.readBytes() }.getOrNull() ?: return null
            val (mono, sr) = SolLocalNeuralAsr.parseWavPcm16MonoWithRate(wavBytes)
            if (mono.isEmpty() || sr <= 0) return null
            val floats = FloatArray(mono.size) { i -> mono[i] / 32768f }
            applyMicroRamp(floats, sr)
            return SynthChunk(floats, sr)
        } catch (t: Throwable) {
            Log.w(TAG, "System TTS file synthesis failed: ${t.message}")
            return null
        } finally {
            activeUtteranceIds.remove(uttId)
            fileSynthWaiters.remove(uttId)
            runCatching { tmpFile.delete() }
        }
    }

    private fun ensureSystemTts(): TextToSpeech? {
        if (sharedSysTtsReady && sharedSysTts != null) return sharedSysTts
        if (isMainThread()) return sharedSysTts
        return synchronized(engineLock) {
            if (sharedSysTtsReady && sharedSysTts != null) return@synchronized sharedSysTts
            val readyLatch = CountDownLatch(1)
            val initOk = AtomicBoolean(false)
            val createdRef = AtomicReference<TextToSpeech?>(null)
            val main = Handler(Looper.getMainLooper())
            main.post {
                val instance = runCatching {
                    TextToSpeech(appContext) { status ->
                        initOk.set(status == TextToSpeech.SUCCESS)
                        readyLatch.countDown()
                    }
                }.onFailure {
                    Log.w(TAG, "System TextToSpeech bind failed: ${it.message}")
                    readyLatch.countDown()
                }.getOrNull()
                createdRef.set(instance)
            }
            val bound = runCatching { readyLatch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            val engine = createdRef.get()
            if (bound && initOk.get() && engine != null) {
                runCatching {
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) = completeFileWaiter(utteranceId, ok = true)
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = completeFileWaiter(utteranceId, ok = false)
                        override fun onError(utteranceId: String?, errorCode: Int) = completeFileWaiter(utteranceId, ok = false)
                        override fun onStop(utteranceId: String?, interrupted: Boolean) = completeFileWaiter(utteranceId, ok = false)
                    })
                }
                sharedSysTts = engine
                sharedSysTtsReady = true
                engine
            } else {
                runCatching { engine?.shutdown() }
                null
            }
        }
    }

    internal data class SynthChunk(val samples: FloatArray, val sampleRate: Int)

    private sealed interface QueueItem {
        data class Chunk(val chunk: SynthChunk) : QueueItem
        data object End : QueueItem
    }

    companion object {
        private const val TAG = "SolLocalNeuralTts"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val INIT_TIMEOUT_MS = 5_000L
        private const val FILE_SYNTH_TIMEOUT_MS = 8_000L
        private const val PREFETCH_BUFFER_CAPACITY = 2
        private const val MICRO_RAMP_MS = 3

        // Shared voice preset speaker IDs (kept 100% compatible with SolSettingsStore & Settings UI)
        const val SID_EN_MAPLE = 0
        const val SID_EN_SOL = 1
        const val SID_EN_VALE = 2
        const val SID_ZH_FEMALE_CLEAR = 3
        const val SID_ZH_FEMALE_WARM = 5
        const val SID_ZH_MALE_CALM = 58

        const val USE_PREFERRED_SID = -1
        const val DEFAULT_SID = SID_ZH_FEMALE_CLEAR
        const val DEFAULT_SPEED = 1.12f
        const val DEFAULT_SAMPLE_RATE = 24_000

        data class VoicePreset(
            val sid: Int,
            val labelZh: String,
            val labelEn: String,
            val isEnglish: Boolean = false,
        )

        val VOICE_PRESETS: List<VoicePreset> = listOf(
            VoicePreset(SID_ZH_FEMALE_CLEAR, "自然女声", "Clear Female", isEnglish = false),
            VoicePreset(SID_ZH_FEMALE_WARM, "温柔女声", "Warm Female", isEnglish = false),
            VoicePreset(SID_ZH_MALE_CALM, "沉稳男声", "Calm Male", isEnglish = false),
            VoicePreset(SID_EN_SOL, "英文 Sol", "English Sol", isEnglish = true),
        )

        val VALID_VOICE_SIDS: Set<Int> = setOf(
            SID_ZH_FEMALE_CLEAR,
            SID_ZH_FEMALE_WARM,
            SID_ZH_MALE_CALM,
            SID_EN_SOL,
        )

        const val PREVIEW_TEXT_ZH = "你好，我是 Sol Next，很高兴为你服务。"
        const val PREVIEW_TEXT_EN = "Hello, I am Sol Next, glad to help you today."

        private const val SETTINGS_PREFS_NAME = "sol_next_zero_config_settings"
        private const val SETTINGS_KEY_NEURAL_VOICE_SID = "neural_voice_sid_v1"

        private val activePreviewStopper = AtomicReference<(() -> Unit)?>(null)
        private val engineLock = Any()
        private val synthCallLock = Any()
        private val fileSynthWaiters = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicBoolean>>()
        @Volatile private var sharedSysTts: TextToSpeech? = null
        @Volatile private var sharedSysTtsReady = false

        private val pipelineExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "sol-tts-prefetch").apply { isDaemon = true }
        }

        private fun completeFileWaiter(utteranceId: String?, ok: Boolean) {
            if (utteranceId == null) return
            val waiter = fileSynthWaiters.remove(utteranceId) ?: return
            waiter.second.set(ok)
            waiter.first.countDown()
        }

        /** Android built-in TextToSpeech (plus optional BYOK Cloud TTS) is available with zero bundled ONNX assets. */
        fun isAvailable(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

        fun normalizeVoiceSid(sid: Int): Int = if (sid in VALID_VOICE_SIDS) sid else DEFAULT_SID

        fun isEnglishVoiceSid(sid: Int): Boolean = sid in SID_EN_MAPLE..SID_EN_VALE

        fun previewSampleText(sid: Int): String =
            if (isEnglishVoiceSid(normalizeVoiceSid(sid))) PREVIEW_TEXT_EN else PREVIEW_TEXT_ZH

        fun resolvePreferredSid(context: Context): Int {
            val fromSettings = runCatching {
                (context.applicationContext as? ai.sol.next.SolNextApp)?.settings?.neuralVoiceSid?.value
            }.getOrNull()
            if (fromSettings != null) return normalizeVoiceSid(fromSettings)
            val fromPrefs = runCatching {
                context.applicationContext
                    .getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                    .getInt(SETTINGS_KEY_NEURAL_VOICE_SID, DEFAULT_SID)
            }.getOrDefault(DEFAULT_SID)
            return normalizeVoiceSid(fromPrefs)
        }

        internal fun resolveEffectiveSid(
            requestedSid: Int,
            preferredSid: Int,
            numSpeakers: Int,
        ): Int {
            val chosen = if (requestedSid >= 0) requestedSid else normalizeVoiceSid(preferredSid)
            val maxSpeaker = (numSpeakers - 1).coerceAtLeast(0)
            return chosen.coerceIn(0, maxSpeaker)
        }

        internal fun resolveEffectiveSpeed(
            requestedSpeed: Float,
            presetSid: Int,
            numSpeakers: Int,
        ): Float {
            if (numSpeakers <= 1 && kotlin.math.abs(requestedSpeed - DEFAULT_SPEED) < 1e-3f) {
                return when (normalizeVoiceSid(presetSid)) {
                    SID_ZH_FEMALE_WARM -> 1.00f
                    SID_ZH_MALE_CALM -> 1.22f
                    SID_EN_SOL -> 1.14f
                    else -> DEFAULT_SPEED
                }
            }
            return requestedSpeed.coerceIn(0.6f, 2.0f)
        }

        internal fun claimPreviewSlot(stopper: () -> Unit) {
            val prev = activePreviewStopper.getAndSet(stopper)
            if (prev != null && prev !== stopper) {
                runCatching { prev() }
            }
        }

        internal fun releasePreviewSlot(stopper: () -> Unit) {
            activePreviewStopper.compareAndSet(stopper, null)
        }

        internal fun stopActivePreview() {
            val prev = activePreviewStopper.getAndSet(null)
            if (prev != null) runCatching { prev() }
        }

        fun synthesizeToWavFileForTest(
            context: Context,
            text: String,
            outPath: String,
            sid: Int = DEFAULT_SID,
            speed: Float = DEFAULT_SPEED,
        ): String = SolLocalNeuralTts(context).synthesizeToWavFileForTest(text, outPath, sid, speed)

        internal fun containsCjk(text: String): Boolean =
            text.any { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }

        private fun isMainThread(): Boolean = runCatching {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() == main
        }.getOrDefault(false)

        /**
         * Double-buffered producer-consumer synthesis pipeline (`capacity = 2`):
         * while clause `N` is being played in [onChunk], clause `N+1` synthesizes concurrently in the background.
         */
        internal fun runPipelinedSynthesis(
            clauses: List<String>,
            synthesizeClause: (String) -> SynthChunk?,
            onChunk: (FloatArray, Int) -> Boolean,
        ): Boolean {
            if (clauses.isEmpty()) return false
            if (clauses.size == 1) {
                val chunk = synthesizeClause(clauses[0]) ?: return false
                if (chunk.samples.isEmpty()) return false
                runCatching { onChunk(chunk.samples, chunk.sampleRate) }
                return true
            }

            val queue = ArrayBlockingQueue<QueueItem>(PREFETCH_BUFFER_CAPACITY)
            val aborted = AtomicBoolean(false)
            val producerDone = AtomicBoolean(false)
            val future = pipelineExecutor.submit {
                try {
                    for (clause in clauses) {
                        if (aborted.get() || Thread.currentThread().isInterrupted) break
                        val chunk = synthesizeClause(clause) ?: continue
                        if (chunk.samples.isEmpty()) continue
                        val item = QueueItem.Chunk(chunk)
                        while (!aborted.get() && !Thread.currentThread().isInterrupted) {
                            if (queue.offer(item, 20L, TimeUnit.MILLISECONDS)) break
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    try {
                        while (!aborted.get() && !Thread.currentThread().isInterrupted) {
                            if (queue.offer(QueueItem.End, 20L, TimeUnit.MILLISECONDS)) break
                        }
                        if (aborted.get()) {
                            queue.clear()
                            queue.offer(QueueItem.End)
                        } else if (Thread.currentThread().isInterrupted) {
                            queue.offer(QueueItem.End)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        queue.offer(QueueItem.End)
                    } finally {
                        producerDone.set(true)
                    }
                }
            }

            var emittedAny = false
            try {
                while (true) {
                    val item = queue.poll(50L, TimeUnit.MILLISECONDS)
                    if (item == null) {
                        if ((producerDone.get() || future.isDone) && queue.isEmpty()) break
                        continue
                    }
                    when (item) {
                        QueueItem.End -> break
                        is QueueItem.Chunk -> {
                            emittedAny = true
                            val keepGoing = runCatching {
                                onChunk(item.chunk.samples, item.chunk.sampleRate)
                            }.getOrDefault(false)
                            if (!keepGoing) {
                                aborted.set(true)
                                queue.clear()
                                future.cancel(true)
                                break
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                aborted.set(true)
                queue.clear()
                future.cancel(true)
            } finally {
                aborted.set(true)
                queue.clear()
            }
            return emittedAny
        }

        /** Applies a 3 ms linear fade-in/fade-out micro-ramp in-place to eliminate click/pop artifacts. */
        internal fun applyMicroRamp(samples: FloatArray, sampleRate: Int = DEFAULT_SAMPLE_RATE): FloatArray {
            val n = samples.size
            if (n < 4 || sampleRate <= 0) return samples
            val ramp = ((sampleRate.toLong() * MICRO_RAMP_MS) / 1000L).toInt().coerceIn(1, n / 2)
            for (i in 0 until ramp) {
                val gain = i.toFloat() / ramp.toFloat()
                samples[i] *= gain
                samples[n - 1 - i] *= gain
            }
            return samples
        }

        fun recommendedWriteShorts(sampleRate: Int): Int =
            ((sampleRate.coerceAtLeast(8_000) * 40L) / 1000L).toInt().coerceIn(256, 1_024)

        fun recommendedTailDrainMs(sampleRate: Int, bufferBytes: Int): Long {
            val sr = sampleRate.coerceAtLeast(8_000)
            val bufMs = if (bufferBytes > 0) (bufferBytes.toLong() * 1000L) / (sr.toLong() * 2L) else 90L
            val minMs = if (sr <= 12_000) 180L else 60L
            val maxMs = if (sr <= 12_000) 420L else 240L
            return (bufMs + 40L).coerceIn(minMs, maxMs)
        }

        private fun isAsciiTokenChar(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.'

        internal fun splitIntoClauses(text: String): List<String> {
            val raw = text.trim()
            if (raw.isEmpty()) return emptyList()
            val out = mutableListOf<String>()
            val buf = StringBuilder()
            for (idx in raw.indices) {
                val ch = raw[idx]
                buf.append(ch)
                val isFirst = out.isEmpty()
                val nextIsAsciiToken = idx + 1 < raw.length && isAsciiTokenChar(raw[idx + 1]) && isAsciiTokenChar(ch)
                val isHardStop = ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '\n'
                val isSoftStop = (ch == '，' || ch == ',' || ch == '；' || ch == ';' || ch == '：' || ch == ':') &&
                    buf.length >= if (isFirst) 4 else 10
                val softLimit = if (isFirst) 12 else 30
                val hardLimit = if (isFirst) 18 else 42
                val softLengthCut = buf.length >= softLimit && !nextIsAsciiToken
                val hardLengthCut = buf.length >= hardLimit
                if (isHardStop || isSoftStop || softLengthCut || hardLengthCut) {
                    val piece = buf.toString().trim()
                    if (piece.isNotEmpty()) out += piece
                    buf.clear()
                }
            }
            val tail = buf.toString().trim()
            if (tail.isNotEmpty()) out += tail
            return out
        }

        internal fun floatPcmToPcm16(samples: FloatArray, out: ShortArray = ShortArray(samples.size)): ShortArray {
            val n = minOf(samples.size, out.size)
            for (i in 0 until n) {
                val clamped = samples[i].coerceIn(-1f, 1f)
                out[i] = (clamped * 32767f).toInt().toShort()
            }
            return out
        }
    }
}
