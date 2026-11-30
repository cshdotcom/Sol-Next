/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next

import ai.sol.next.kernel.SolNativeKernel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class SolHiResAudioDspTest {

    private fun genStereoSine(
        sampleRate: Int,
        freqHz: Double,
        frames: Int,
        ampL: Double,
        ampR: Double,
    ): FloatArray {
        val out = FloatArray(frames * 2)
        val sr = sampleRate.toDouble()
        for (n in 0 until frames) {
            val s = sin(2.0 * PI * freqHz * n / sr)
            out[n * 2] = (ampL * s).toFloat()
            out[n * 2 + 1] = (ampR * s).toFloat()
        }
        return out
    }

    private fun rmsChannel(interleaved: FloatArray, ch: Int, skipFrames: Int): Double {
        val frames = interleaved.size / 2
        var acc = 0.0
        var count = 0
        for (f in skipFrames until frames) {
            val s = interleaved[f * 2 + ch].toDouble()
            acc += s * s
            count++
        }
        return sqrt(acc / count.coerceAtLeast(1))
    }

    private fun measureThdNDb(samples: FloatArray, sampleRate: Int, freqHz: Double): Double {
        val n = samples.size
        val sr = sampleRate.toDouble()
        var sumCos = 0.0
        var sumSin = 0.0
        for (i in 0 until n) {
            val ph = 2.0 * PI * freqHz * i / sr
            val x = samples[i].toDouble()
            sumCos += x * cos(ph)
            sumSin += x * sin(ph)
        }
        val aCos = 2.0 * sumCos / n
        val aSin = 2.0 * sumSin / n
        var sigPow = 0.0
        var errPow = 0.0
        for (i in 0 until n) {
            val ph = 2.0 * PI * freqHz * i / sr
            val fund = aCos * cos(ph) + aSin * sin(ph)
            val err = samples[i].toDouble() - fund
            sigPow += fund * fund
            errPow += err * err
        }
        return 10.0 * log10(errPow.coerceAtLeast(1e-30) / sigPow.coerceAtLeast(1e-30))
    }

    private fun processAllBlocks(handle: Long, pcm: FloatArray, blockFrames: Int = 1024): SolNativeKernel.AudioDspTelemetry {
        val totalFrames = pcm.size / 2
        val block = FloatArray(blockFrames * 2)
        var last = SolNativeKernel.AudioDspTelemetry(0f, 0f, -70f, 0f, 0f, FloatArray(32))
        var offset = 0
        while (offset < totalFrames) {
            val n = minOf(blockFrames, totalFrames - offset)
            pcm.copyInto(block, 0, offset * 2, (offset + n) * 2)
            last = SolNativeKernel.processAudioBlockInPlace(handle, block, n)
            block.copyInto(pcm, offset * 2, 0, n * 2)
            offset += n
        }
        return last
    }

    @Test
    fun handleLifecycleIsIdempotentAndSupportsAllHiResSampleRates() {
        val handles = listOf(44_100, 48_000, 96_000, 192_000).map { sr ->
            val h = SolNativeKernel.createAudioDsp(sr)
            assertTrue("Expected positive DSP handle for $sr Hz, got $h", h > 0L)
            h
        }
        assertEquals(4, handles.distinct().size)

        val h0 = handles[0]
        SolNativeKernel.destroyAudioDsp(h0)
        // Double destroy and stale-handle processing are safe no-ops
        SolNativeKernel.destroyAudioDsp(h0)
        val staleBuf = genStereoSine(44_100, 1000.0, 256, 0.5, 0.5)
        val staleTel = SolNativeKernel.processAudioBlockInPlace(h0, staleBuf, 256)
        assertEquals(0f, staleTel.peakL, 1e-6f)
        assertEquals(32, staleTel.spectrumBins32.size)

        handles.drop(1).forEach { SolNativeKernel.destroyAudioDsp(it) }
    }

    @Test
    fun flatEqPasses1kHzSineVirtuallyBitTransparentAt48kAnd192k() {
        val cases = listOf(48_000 to 4_800, 192_000 to 9_600)
        for ((sr, measureFrames) in cases) {
            val h = SolNativeKernel.createAudioDsp(sr)
            try {
                SolNativeKernel.configureAudioDsp(
                    handle = h,
                    eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_FLAT,
                    crossfeed = 0f,
                    stereoWidth = 1f,
                    balance = 0f,
                    lufsNormEnabled = false,
                    targetLufs = -14f,
                    limiterEnabled = true,
                    ditherBits = 24,
                )
                val pcm = genStereoSine(sr, 1000.0, measureFrames + 2048, 0.5, 0.5)
                processAllBlocks(h, pcm)
                val start = 1024
                val left = FloatArray(measureFrames) { i -> pcm[(start + i) * 2] }
                val right = FloatArray(measureFrames) { i -> pcm[(start + i) * 2 + 1] }
                val thdL = measureThdNDb(left, sr, 1000.0)
                val thdR = measureThdNDb(right, sr, 1000.0)
                assertTrue(
                    "Expected THD+N < -100 dB at $sr Hz, got L=$thdL dB R=$thdR dB",
                    thdL < -100.0 && thdR < -100.0,
                )
            } finally {
                SolNativeKernel.destroyAudioDsp(h)
            }
        }
    }

    @Test
    fun parametricEqBoosts62_5HzBy12dBWhileLeaving4kHzFlat() {
        val sr = 48_000
        val frames = 48_000
        val skip = 24_000
        val hFlat = SolNativeKernel.createAudioDsp(sr)
        val hBoost = SolNativeKernel.createAudioDsp(sr)
        try {
            SolNativeKernel.configureAudioDsp(hFlat, SolNativeKernel.AUDIO_EQ_PRESET_FLAT)
            val gains = FloatArray(10)
            gains[1] = 12f // 62.5 Hz peaking band
            SolNativeKernel.configureAudioDsp(hBoost, gains)

            val lowFlat = genStereoSine(sr, 62.5, frames, 0.0625, 0.0625)
            val lowBoost = lowFlat.copyOf()
            processAllBlocks(hFlat, lowFlat)
            processAllBlocks(hBoost, lowBoost)
            val delta62 = 20.0 * log10(rmsChannel(lowBoost, 0, skip) / rmsChannel(lowFlat, 0, skip))

            val hFlat2 = SolNativeKernel.createAudioDsp(sr)
            val hBoost2 = SolNativeKernel.createAudioDsp(sr)
            try {
                SolNativeKernel.configureAudioDsp(hFlat2, SolNativeKernel.AUDIO_EQ_PRESET_FLAT)
                SolNativeKernel.configureAudioDsp(hBoost2, gains)
                val hiFlat = genStereoSine(sr, 4000.0, frames, 0.0625, 0.0625)
                val hiBoost = hiFlat.copyOf()
                processAllBlocks(hFlat2, hiFlat)
                processAllBlocks(hBoost2, hiBoost)
                val delta4k = 20.0 * log10(rmsChannel(hiBoost, 0, skip) / rmsChannel(hiFlat, 0, skip))

                assertTrue("Expected +12 dB (±0.5 dB) at 62.5 Hz, got $delta62 dB", abs(delta62 - 12.0) <= 0.5)
                assertTrue("Expected 0 dB (±0.5 dB) at 4 kHz, got $delta4k dB", abs(delta4k) <= 0.5)
            } finally {
                SolNativeKernel.destroyAudioDsp(hFlat2)
                SolNativeKernel.destroyAudioDsp(hBoost2)
            }
        } finally {
            SolNativeKernel.destroyAudioDsp(hFlat)
            SolNativeKernel.destroyAudioDsp(hBoost)
        }
    }

    @Test
    fun truePeakLimiterClampsPlus18dBOverdriveBelowMinus0_25dBFS() {
        val sr = 48_000
        val h = SolNativeKernel.createAudioDsp(sr)
        try {
            SolNativeKernel.configureAudioDsp(
                handle = h,
                eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_BASS_DEEP,
                limiterEnabled = true,
                ditherBits = 24,
            )
            val amp = 10.0.pow(18.0 / 20.0)
            val pcm = genStereoSine(sr, 1000.0, 8192, amp, amp)
            val tel = processAllBlocks(h, pcm)

            val maxAllowed = 10.0.pow(-0.25 / 20.0).toFloat()
            for (s in pcm) {
                assertTrue("Non-finite output sample under +18 dB overdrive", s.isFinite())
                assertTrue("Sample $s exceeded -0.25 dBFS ($maxAllowed)", abs(s) <= maxAllowed && abs(s) <= 1.0f)
            }
            assertTrue("Expected active limiter gain reduction < -14 dB, got ${tel.limiterGrDb}", tel.limiterGrDb < -14f)
        } finally {
            SolNativeKernel.destroyAudioDsp(h)
        }
    }

    @Test
    fun bs2bCrossfeedAndBalanceAndWidthBehaveAccurately() {
        val sr = 48_000
        val h = SolNativeKernel.createAudioDsp(sr)
        try {
            // BS2B low-frequency controlled L->R bleed
            SolNativeKernel.configureAudioDsp(
                handle = h,
                eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_FLAT,
                crossfeed = 1.0f,
                stereoWidth = 1.0f,
                balance = 0.0f,
                limiterEnabled = false,
                ditherBits = 0,
            )
            val lowL = genStereoSine(sr, 200.0, 12_288, 0.5, 0.0)
            processAllBlocks(h, lowL)
            val lowRatio = rmsChannel(lowL, 1, 4096) / rmsChannel(lowL, 0, 4096)
            assertTrue("Expected BS2B 200 Hz bleed ratio in 0.35..0.75, got $lowRatio", lowRatio in 0.35..0.75)

            // High-frequency separation preserved
            val hHi = SolNativeKernel.createAudioDsp(sr)
            try {
                SolNativeKernel.configureAudioDsp(
                    handle = hHi,
                    eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_FLAT,
                    crossfeed = 1.0f,
                    limiterEnabled = false,
                    ditherBits = 0,
                )
                val hiL = genStereoSine(sr, 6000.0, 12_288, 0.5, 0.0)
                processAllBlocks(hHi, hiL)
                val hiRatio = rmsChannel(hiL, 1, 4096) / rmsChannel(hiL, 0, 4096)
                assertTrue("Expected high-freq stereo separation < 0.12 at 6 kHz, got $hiRatio", hiRatio < 0.12)
            } finally {
                SolNativeKernel.destroyAudioDsp(hHi)
            }

            // Full Left balance mutes Right
            SolNativeKernel.configureAudioDsp(
                handle = h,
                eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_FLAT,
                crossfeed = 0f,
                stereoWidth = 1f,
                balance = -1f,
                limiterEnabled = false,
                ditherBits = 0,
            )
            val balBuf = genStereoSine(sr, 1000.0, 1024, 0.5, 0.5)
            val balTel = SolNativeKernel.processAudioBlockInPlace(h, balBuf, 1024)
            assertTrue("Expected L active & R muted on balance=-1", balTel.peakL > 0.45f && balTel.peakR < 1e-5f)
        } finally {
            SolNativeKernel.destroyAudioDsp(h)
        }
    }

    @Test
    fun lufsMeterAndFftSpectrumReportAccurateAudiophileMetrics() {
        val sr = 48_000
        val h = SolNativeKernel.createAudioDsp(sr)
        try {
            SolNativeKernel.configureAudioDsp(
                handle = h,
                eqGainsDb = SolNativeKernel.AUDIO_EQ_PRESET_FLAT,
                limiterEnabled = false,
                ditherBits = 0,
            )
            val pcm = genStereoSine(sr, 1000.0, 48_000, 1.0, 1.0)
            val tel = processAllBlocks(h, pcm)
            assertTrue(
                "Expected ~-3.0 LUFS (±0.8 dB) on 0 dBFS 1 kHz stereo sine, got ${tel.lufsMomentary}",
                abs(tel.lufsMomentary - (-3.0f)) <= 0.8f,
            )
            // Pure sine crest factor is ~3.01 dB
            assertTrue(
                "Expected dynamic range ~3.0 dB on pure sine, got ${tel.dynamicRangeDb}",
                abs(tel.dynamicRangeDb - 3.01f) <= 0.5f,
            )
            assertEquals(32, tel.spectrumBins32.size)
            val peakStreamBin = tel.spectrumBins32.indices.maxByOrNull { tel.spectrumBins32[it] } ?: -1
            assertTrue("Expected 1 kHz stream spectrum peak around bin 18, got $peakStreamBin", abs(peakStreamBin - 18) <= 1)
        } finally {
            SolNativeKernel.destroyAudioDsp(h)
        }

        // Direct 32-bin FFT detector on 1 kHz & 8 kHz tones
        val tone1k = FloatArray(1024) { n -> sin(2.0 * PI * 1000.0 * n / sr).toFloat() }
        val bins1k = SolNativeKernel.computeAudioSpectrum32(tone1k)
        val peak1k = bins1k.indices.maxByOrNull { bins1k[it] } ?: -1
        assertTrue("Expected 1 kHz FFT peak around bin 18 (>0.85), got bin $peak1k (${bins1k[peak1k]})", abs(peak1k - 18) <= 1 && bins1k[peak1k] > 0.85f)

        val tone8k = FloatArray(1024) { n -> sin(2.0 * PI * 8000.0 * n / sr).toFloat() }
        val bins8k = SolNativeKernel.computeAudioSpectrum32(tone8k)
        val peak8k = bins8k.indices.maxByOrNull { bins8k[it] } ?: -1
        assertTrue("Expected 8 kHz FFT peak around bin 27 (>0.85), got bin $peak8k (${bins8k[peak8k]})", abs(peak8k - 27) <= 1 && bins8k[peak8k] > 0.85f)
    }
}
