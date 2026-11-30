/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next

import ai.sol.next.kernel.SolNativeKernel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

class SolSenseVoiceFrontendTest {

    private fun genSine16k(freqHz: Double, samples: Int, amp: Float): FloatArray =
        FloatArray(samples) { n ->
            (amp * sin(2.0 * PI * freqHz * n / 16_000.0)).toFloat()
        }

    private fun genSpeechHarmonicBurst(samples: Int, amp: Float): FloatArray {
        val freqs = doubleArrayOf(350.0, 700.0, 1050.0, 1750.0, 2450.0)
        val amps = doubleArrayOf(0.40, 0.30, 0.16, 0.09, 0.05)
        return FloatArray(samples) { n ->
            val t = n / 16_000.0
            var v = 0.0
            for (i in freqs.indices) {
                v += amps[i] * sin(2.0 * PI * freqs[i] * t)
            }
            (v * amp).toFloat()
        }
    }

    private fun genWhiteNoise(samples: Int, amp: Float, seed: Long): FloatArray {
        var x = seed
        return FloatArray(samples) {
            x = x xor (x ushr 12)
            x = x xor (x shl 25)
            x = x xor (x ushr 27)
            val u = ((x * 0x2545F4914F6CDD1DL) ushr 40).toFloat() / (1 shl 24).toFloat()
            (u * 2f - 1f) * amp
        }
    }

    private fun expectedKaldiMelBin(freqHz: Double): Int {
        fun hzToMel(f: Double): Double = 1127.0 * ln(1.0 + f / 700.0)
        val melLow = hzToMel(20.0)
        val melHigh = hzToMel(8000.0)
        val melDelta = (melHigh - melLow) / 81.0
        return ((hzToMel(freqHz) - melLow) / melDelta - 1.0).roundToInt()
    }

    @Test
    fun oneSecondAudioProducesExact17x560LfrWithLeftPaddingAndRightClamping() {
        val pcm = genSine16k(1000.0, 16_000, 0.25f)
        val lfr = SolNativeKernel.extractSenseVoiceLfr560(pcm)
        assertEquals("1.0s audio must produce ceil(98/6)=17 frames x 560 = 9520 floats", 9520, lfr.size)
        assertTrue("All LFR features must be finite", lfr.all { it.isFinite() })

        // Frame 0 left-padding: slots 0, 1, 2, 3 all replicate fbank[0]
        for (slot in 1..3) {
            for (m in 0 until 80) {
                assertEquals(
                    "LFR frame 0 slot $slot bin $m should match slot 0",
                    lfr[m],
                    lfr[slot * 80 + m],
                    1e-6f,
                )
            }
        }

        // Last LFR frame (i = 16 -> basePos = 96 -> slots 4, 5, 6 clamped to fbank[97])
        val lastBase = 16 * 560
        for (slot in 5..6) {
            for (m in 0 until 80) {
                assertEquals(
                    "Last LFR frame slot $slot bin $m should clamp to slot 4",
                    lfr[lastBase + 4 * 80 + m],
                    lfr[lastBase + slot * 80 + m],
                    1e-6f,
                )
            }
        }

        // Too-short audio (< 400 samples) safely returns empty array
        assertEquals(0, SolNativeKernel.extractSenseVoiceLfr560(FloatArray(399)).size)
    }

    @Test
    fun melFilterbankSeparates1kHzAnd4kHzSinePeaksOnKaldiMelScale() {
        val exp1k = expectedKaldiMelBin(1000.0) // bin 27
        val exp4k = expectedKaldiMelBin(4000.0) // bin 60

        val lfr1k = SolNativeKernel.extractSenseVoiceLfr560(genSine16k(1000.0, 4000, 0.4f))
        val lfr4k = SolNativeKernel.extractSenseVoiceLfr560(genSine16k(4000.0, 4000, 0.4f))
        assertTrue(lfr1k.size >= 2 * 560)
        assertTrue(lfr4k.size >= 2 * 560)

        // Inspect middle LFR frame 1, slot 3 (clean interior fbank frame)
        val off = 560 + 3 * 80
        val peak1k = (0 until 80).maxByOrNull { m -> lfr1k[off + m] } ?: -1
        val peak4k = (0 until 80).maxByOrNull { m -> lfr4k[off + m] } ?: -1

        assertTrue("1 kHz peak Mel bin expected ~$exp1k, got $peak1k", abs(peak1k - exp1k) <= 1)
        assertTrue("4 kHz peak Mel bin expected ~$exp4k, got $peak4k", abs(peak4k - exp4k) <= 1)
        assertTrue("4 kHz peak ($peak4k) must sit far above 1 kHz peak ($peak1k)", peak4k > peak1k + 25)
        assertTrue("1 kHz peak must dominate distant Mel bins", lfr1k[off + peak1k] > lfr1k[off + 70] + 10f)
        assertTrue("4 kHz peak must dominate distant Mel bins", lfr4k[off + peak4k] > lfr4k[off + 10] + 10f)
    }

    @Test
    fun cmvnAppliesExactAffineTransformAndHandlesInvalidLengthsSafely() {
        val pcm = genSpeechHarmonicBurst(16_000, 0.2f)
        val raw = SolNativeKernel.extractSenseVoiceLfr560(pcm)
        val negMean = FloatArray(560) { j -> -8.0f + j * 0.015f }
        val invStd = FloatArray(560) { j -> 0.12f + (j % 17) * 0.01f }

        val norm = SolNativeKernel.extractSenseVoiceLfr560(pcm, negMean, invStd)
        assertEquals(raw.size, norm.size)
        for (i in raw.indices) {
            val j = i % 560
            val expected = (raw[i] + negMean[j]) * invStd[j]
            assertEquals("CMVN mismatch at $i", expected, norm[i], 1e-5f)
        }

        // Mismatched CMVN arrays safely fall back to unnormalized LFR
        val ignored = SolNativeKernel.extractSenseVoiceLfr560(pcm, FloatArray(10), FloatArray(10))
        assertArrayEquals(raw, ignored, 1e-6f)
    }

    @Test
    fun nonFiniteInputSamplesAreSanitizedWithoutNaNPropagation() {
        val pcm = genSine16k(1000.0, 2000, 0.25f)
        pcm[10] = Float.NaN
        pcm[500] = Float.POSITIVE_INFINITY
        pcm[1200] = Float.NEGATIVE_INFINITY
        val lfr = SolNativeKernel.extractSenseVoiceLfr560(pcm)
        assertTrue(lfr.isNotEmpty())
        assertTrue("Non-finite inputs must be sanitized to finite LFR outputs", lfr.all { it.isFinite() })
    }

    @Test
    fun acousticVadRejectsNoiseDetectsHarmonicSpeechAndTriggersBargeIn() {
        val h1 = SolNativeKernel.createAcousticVad(16_000)
        val h2 = SolNativeKernel.createAcousticVad(16_000)
        assertTrue("Expected positive distinct VAD handles", h1 > 0L && h2 > 0L && h1 != h2)

        try {
            val frameLen = 320 // 20 ms @ 16 kHz

            // 1. 25 frames of low-level white noise -> rejected
            val noise = genWhiteNoise(frameLen * 25, 0.012f, 0x123456789ABCDEF0L)
            for (f in 0 until 25) {
                val m = SolNativeKernel.analyzeVadFrame(
                    h1,
                    noise.copyOfRange(f * frameLen, (f + 1) * frameLen),
                    isPlaybackActive = false,
                )
                assertFalse("White noise frame $f must not trigger speech: $m", m.isSpeech)
                assertFalse("White noise must not trigger barge-in: $m", m.bargeIn)
                assertTrue("White noise speechProb should stay low: $m", m.speechProb < 0.35f)
            }

            // White noise during playback must also not trigger barge-in
            val noiseDuringPlayback = SolNativeKernel.analyzeVadFrame(
                h1,
                noise.copyOfRange(0, frameLen),
                isPlaybackActive = true,
            )
            assertFalse(noiseDuringPlayback.isSpeech)
            assertFalse(noiseDuringPlayback.bargeIn)

            // 2. Out-of-band 60 Hz hum & 6 kHz tone on fresh handle -> rejected
            val hum60 = genSine16k(60.0, frameLen, 0.15f)
            val tone6k = genSine16k(6000.0, frameLen, 0.15f)
            repeat(5) {
                val mHum = SolNativeKernel.analyzeVadFrame(h2, hum60, false)
                assertFalse("60 Hz hum should be rejected as non-speech: $mHum", mHum.isSpeech)
            }
            repeat(5) {
                val mHi = SolNativeKernel.analyzeVadFrame(h2, tone6k, false)
                assertFalse("6 kHz whistle should be rejected as non-speech: $mHi", mHi.isSpeech)
            }

            // 3. 300-2500 Hz harmonic speech burst (playback OFF) -> isSpeech=true, bargeIn=false
            val speech = genSpeechHarmonicBurst(frameLen * 10, 0.20f)
            var speechMetrics = SolNativeKernel.VadFrameMetrics(false, 0f, 0f, false, -20f)
            for (f in 0 until 5) {
                speechMetrics = SolNativeKernel.analyzeVadFrame(
                    h1,
                    speech.copyOfRange(f * frameLen, (f + 1) * frameLen),
                    isPlaybackActive = false,
                )
            }
            assertTrue("Expected speech burst detection: $speechMetrics", speechMetrics.isSpeech)
            assertTrue("Expected high speechProb (>0.75): $speechMetrics", speechMetrics.speechProb > 0.75f)
            assertTrue("Expected SNR > 10 dB: $speechMetrics", speechMetrics.snrDb > 10f)
            assertFalse("bargeIn must remain false when playback is inactive", speechMetrics.bargeIn)

            // 4. Continued speech burst with playback ON -> bargeIn=true
            var bargeInFired = false
            for (f in 5 until 10) {
                val m = SolNativeKernel.analyzeVadFrame(
                    h1,
                    speech.copyOfRange(f * frameLen, (f + 1) * frameLen),
                    isPlaybackActive = true,
                )
                if (m.bargeIn) bargeInFired = true
            }
            assertTrue("Expected bargeIn=true when user interrupts active playback", bargeInFired)

            // 5. Trailing silence exits hangover back to isSpeech=false
            val silence = FloatArray(frameLen)
            var endMetrics = speechMetrics
            repeat(15) {
                endMetrics = SolNativeKernel.analyzeVadFrame(h1, silence, isPlaybackActive = false)
            }
            assertFalse("Silence after speech should eventually exit hangover: $endMetrics", endMetrics.isSpeech)
        } finally {
            SolNativeKernel.destroyAcousticVad(h1)
            SolNativeKernel.destroyAcousticVad(h1) // idempotent double destroy
            SolNativeKernel.destroyAcousticVad(h2)
        }

        // Stale/zero handle returns safe empty metrics
        val stale = SolNativeKernel.analyzeVadFrame(h1, genSpeechHarmonicBurst(320, 0.2f), true)
        assertFalse(stale.isSpeech)
        assertFalse(stale.bargeIn)
        assertEquals(0f, stale.speechProb, 1e-6f)
    }

    @Test
    fun ctcGreedyCollapseAndLogitsDecodingWorkCleanly() {
        val collapsed = SolNativeKernel.ctcGreedyCollapse(
            intArrayOf(0, 5, 5, 0, 5, 0, 0, 12, 12, 7, 0, 7, 0),
            blankId = 0,
        )
        assertArrayEquals(intArrayOf(5, 5, 12, 7, 7), collapsed)
        assertEquals(0, SolNativeKernel.ctcGreedyCollapse(intArrayOf(0, 0, 0), 0).size)

        val logits = floatArrayOf(
            0.1f, 0.2f, 9.0f, 0.0f, -1.0f, // 2
            0.0f, 0.1f, 8.5f, 0.2f, 0.0f,  // 2 (dup)
            5.0f, 0.1f, 0.2f, 0.0f, 0.0f,  // 0 (blank)
            0.1f, 0.0f, 7.2f, 0.5f, 0.1f,  // 2 (emitted after blank)
        )
        assertArrayEquals(
            intArrayOf(2, 2),
            SolNativeKernel.ctcGreedyDecodeLogits(logits, numFrames = 4, vocabSize = 5, blankId = 0),
        )
    }
}
