/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-dependency Real-Time Acoustic Voice Activity Detector delegating directly to [SolAcousticVad].
 *
 * Replaces the legacy bundled ONNX VAD weights with pure-Kotlin DSP (`< 10 KB`, zero native handles,
 * zero cold-start latency) featuring adaptive EWMA noise-floor tracking, voice-band energy ratio,
 * zero-crossing rate gating, and full-duplex Barge-In detection for Live Voice and AI Phone Calls.
 */
class SolLocalNeuralVad(context: Context) {

    data class VadStep(
        val speechDetected: Boolean,
        val endpointCommitted: Boolean,
        val bargeInTriggered: Boolean = false,
        val normalizedRms: Float = 0f,
    )

    @Suppress("UNUSED_PRIVATE_PROPERTY")
    private val appContext = context.applicationContext

    /** Pure-Kotlin DSP requires zero model loading — warm-up completes instantaneously. */
    suspend fun warmUp(
        threshold: Float = DEFAULT_THRESHOLD,
        minSilenceDuration: Float = DEFAULT_MIN_SILENCE_SEC,
        minSpeechDuration: Float = DEFAULT_MIN_SPEECH_SEC,
    ): Boolean = withContext(Dispatchers.Default) {
        !sharedShutdownRequested
    }

    fun openSession(
        threshold: Float = DEFAULT_THRESHOLD,
        minSilenceDuration: Float = DEFAULT_MIN_SILENCE_SEC,
        minSpeechDuration: Float = DEFAULT_MIN_SPEECH_SEC,
    ): Session? {
        if (sharedShutdownRequested) return null
        val hangoverMs = (minSilenceDuration * 1_000f).toInt().coerceIn(120, 2_500)
        val minSpeechMs = (minSpeechDuration * 1_000f).toInt().coerceIn(40, 800)
        val snrDb = (5.0f + threshold.coerceIn(0.15f, 0.85f) * 6.0f)
        val vad = SolAcousticVad(
            sampleRate = SAMPLE_RATE,
            frameMs = SolAcousticVad.DEFAULT_FRAME_MS,
            silenceHangoverMs = hangoverMs,
            minSpeechMs = minSpeechMs,
            speechSnrDb = snrDb,
        )
        return Session(vad)
    }

    suspend fun warmCheck(): Boolean = withContext(Dispatchers.Default) {
        isAvailable(appContext)
    }

    fun shutdown() {
        sharedShutdownRequested = true
    }

    class Session internal constructor(
        private val vad: SolAcousticVad,
    ) : AutoCloseable {
        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val frameSize = WINDOW_SAMPLES
        private val pending = FloatArray(frameSize * 4)
        private val frameBuf = FloatArray(frameSize)
        private var pendingCount = 0

        @Volatile var lastFrameResult: SolAcousticVad.VadFrameResult? = null
            private set

        /** Feeds normalized float PCM (`-1f..1f`, 16 kHz) in any chunk size and runs 20 ms DSP VAD frames. */
        fun acceptFloats(
            samples: FloatArray,
            count: Int = samples.size,
            assistantSpeaking: Boolean = false,
        ): VadStep {
            val n = count.coerceIn(0, samples.size)
            if (closed.get() || n == 0) return VadStep(speechDetected = false, endpointCommitted = false)
            return synchronized(lock) {
                if (closed.get()) return@synchronized VadStep(false, false)
                var off = 0
                var committed = false
                var bargeIn = false
                var latest: SolAcousticVad.VadFrameResult? = lastFrameResult
                while (off < n) {
                    val space = pending.size - pendingCount
                    val take = minOf(space, n - off)
                    System.arraycopy(samples, off, pending, pendingCount, take)
                    pendingCount += take
                    off += take
                    while (pendingCount >= frameSize) {
                        System.arraycopy(pending, 0, frameBuf, 0, frameSize)
                        val remaining = pendingCount - frameSize
                        if (remaining > 0) {
                            System.arraycopy(pending, frameSize, pending, 0, remaining)
                        }
                        pendingCount = remaining
                        val res = vad.processFloatFrame(frameBuf, frameSize, assistantSpeaking = assistantSpeaking)
                        latest = res
                        if (res.endpointCommitted) committed = true
                        if (res.bargeInTriggered) bargeIn = true
                    }
                }
                lastFrameResult = latest
                VadStep(
                    speechDetected = latest?.isSpeech ?: vad.inSpeech,
                    endpointCommitted = committed,
                    bargeInTriggered = bargeIn,
                    normalizedRms = latest?.normalizedRms ?: 0f,
                )
            }
        }

        /** Convenience wrapper for 16-bit signed little-endian mono 16 kHz PCM shorts. */
        fun acceptPcm16(
            pcm: ShortArray,
            count: Int = pcm.size,
            assistantSpeaking: Boolean = false,
        ): VadStep {
            val n = count.coerceIn(0, pcm.size)
            if (n == 0 || closed.get()) return VadStep(false, false)
            val floats = FloatArray(n) { i -> pcm[i] / 32768f }
            return acceptFloats(floats, n, assistantSpeaking = assistantSpeaking)
        }

        fun reset() {
            synchronized(lock) {
                if (closed.get()) return
                pendingCount = 0
                lastFrameResult = null
                vad.reset()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(lock) {
                pendingCount = 0
                lastFrameResult = null
                vad.reset()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = SolAcousticVad.DEFAULT_SAMPLE_RATE
        const val WINDOW_SAMPLES = SolAcousticVad.DEFAULT_FRAME_SAMPLES // 320 samples (20 ms @ 16 kHz)
        const val DEFAULT_THRESHOLD = 0.45f
        const val DEFAULT_MIN_SILENCE_SEC = 0.45f
        const val DEFAULT_MIN_SPEECH_SEC = 0.10f

        @Volatile var sharedActiveProvider: String = "dsp"
            private set
        @Volatile var sharedActiveEngine: String = "sol-acoustic-vad"
            private set
        @Volatile private var sharedShutdownRequested = false

        /** Pure zero-dependency acoustic DSP VAD is always available on every Android device. */
        fun isAvailable(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = !sharedShutdownRequested
    }
}
