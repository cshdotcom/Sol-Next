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
 * Zero-dependency Real-Time Acoustic Speech Denoiser & Spectral Noise Gate delegating directly to [SolAcousticVad].
 *
 * Applies a 100 Hz high-pass filter (stripping wind, handling, and AC/engine rumble) paired with a
 * click-free adaptive spectral noise gate — zero model weights, zero native memory overhead, `< 0.2 ms` per frame.
 */
class SolLocalNeuralDenoiser(context: Context) {

    @Suppress("UNUSED_PRIVATE_PROPERTY")
    private val appContext = context.applicationContext

    suspend fun warmUp(): Boolean = withContext(Dispatchers.Default) {
        !sharedShutdownRequested
    }

    fun openSession(): Session? {
        if (sharedShutdownRequested) return null
        return Session(SolAcousticVad(sampleRate = SAMPLE_RATE))
    }

    fun shutdown() {
        sharedShutdownRequested = true
    }

    class Session internal constructor(
        private val dsp: SolAcousticVad,
    ) : AutoCloseable {
        private val lock = Any()
        private val closed = AtomicBoolean(false)

        /** Applies high-pass + smooth adaptive spectral noise gating to 16-bit mono 16 kHz PCM shorts. */
        fun denoisePcm16(pcm: ShortArray, count: Int = pcm.size): ShortArray {
            val n = count.coerceIn(0, pcm.size)
            if (n == 0 || closed.get()) return pcm.copyOf(n)
            return synchronized(lock) {
                if (closed.get()) return@synchronized pcm.copyOf(n)
                dsp.denoisePcm16(pcm, n)
            }
        }

        fun reset() {
            synchronized(lock) {
                if (closed.get()) return
                dsp.reset()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(lock) {
                dsp.reset()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = SolAcousticVad.DEFAULT_SAMPLE_RATE

        @Volatile var sharedActiveProvider: String = "dsp"
            private set
        @Volatile private var sharedShutdownRequested = false

        /** Zero-dependency DSP spectral noise gate is always available on every device. */
        fun isAvailable(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = !sharedShutdownRequested
    }
}
