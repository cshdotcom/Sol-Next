/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure zero-dependency Kotlin real-time DSP Voice Activity Detector (VAD), spectral noise gate,
 * and full-duplex Barge-In detector (`20 ms` frame @ 16 kHz, `< 10 KB`, zero model weights).
 *
 * Signal processing pipeline per frame:
 * 1. DC offset removal so MEMS microphone bias never skews energy or zero-crossings.
 * 2. Voice-band bandpass filter (`250 Hz – 3400 Hz`) computing `voiceBandRatio = bandEnergy / totalEnergy`
 *    to separate human vocal formants from low-frequency fan/engine/AC rumble (`< 200 Hz`) and high-frequency hiss.
 * 3. Zero-Crossing Rate (`ZCR`) gate rejecting high-frequency static/white noise (`ZCR > 0.65`).
 * 4. Adaptive asymmetric EWMA background noise floor (`noiseFloor`) with initial min-calibration and
 *    rising-ambient-noise recovery so noisy environments never lock utterances open.
 * 5. Hysteresis state machine emitting crisp [VadEvent.SPEECH_START], [VadEvent.SPEECH_ACTIVE],
 *    [VadEvent.SPEECH_END] (configurable hangover, default `450 ms`), and elevated-threshold [VadEvent.BARGE_IN]
 *    when the assistant is speaking.
 */
class SolAcousticVad(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    private val frameMs: Int = DEFAULT_FRAME_MS,
    private val silenceHangoverMs: Int = DEFAULT_SILENCE_HANGOVER_MS,
    private val minSpeechMs: Int = DEFAULT_MIN_SPEECH_MS,
    private val bargeInFrames: Int = DEFAULT_BARGE_IN_FRAMES,
    private val speechSnrDb: Float = DEFAULT_SPEECH_SNR_DB,
    private val minSpeechRms: Float = DEFAULT_MIN_SPEECH_RMS,
    private val bargeInMinRms: Float = DEFAULT_BARGE_IN_MIN_RMS,
    private val calibrationFrames: Int = DEFAULT_CALIBRATION_FRAMES,
) {
    enum class VadEvent {
        SILENCE,
        SPEECH_START,
        SPEECH_ACTIVE,
        SPEECH_END,
        BARGE_IN,
    }

    data class VadFrameResult(
        val event: VadEvent,
        val isSpeech: Boolean,
        val speechProbability: Float,
        val normalizedRms: Float,
        val rawRms: Float,
        val logEnergyDb: Float,
        val noiseFloor: Float,
        val zcr: Float,
        val voiceBandRatio: Float,
        val bargeInTriggered: Boolean,
        val endpointCommitted: Boolean,
        val trailingSilenceMs: Int,
        val speechDurationMs: Int,
    )

    // Precomputed 1st-order voice-band bandpass coefficients (250 Hz HP -> 3400 Hz LP)
    private val hpAlpha: Float = computeHighPassAlpha(VOICE_BAND_LOW_HZ, sampleRate)
    private val lpBeta: Float = computeLowPassBeta(VOICE_BAND_HIGH_HZ, sampleRate)
    // Gentle 100 Hz high-pass for denoiser noise gate (strips wind / handling / AC rumble)
    private val denoiseHpAlpha: Float = computeHighPassAlpha(DENOISE_HP_HZ, sampleRate)

    private var hpPrevIn = 0f
    private var hpPrevOut = 0f
    private var lpPrevOut = 0f

    private var denoiseHpPrevIn = 0f
    private var denoiseHpPrevOut = 0f
    private var denoiseGateGain = 1f

    var noiseFloor: Float = INITIAL_NOISE_FLOOR
        private set
    var inSpeech: Boolean = false
        private set
    var totalFrames: Int = 0
        private set
    var speechStartFrame: Int = -1
        private set
    var trailingSilenceMs: Int = 0
        private set
    var speechDurationMs: Int = 0
        private set

    private var calibrationMin = Float.MAX_VALUE
    private var onsetSpeechMs = 0
    private var bargeInRun = 0
    private var peakSpeechRms = 0f

    val elapsedMs: Int get() = totalFrames * frameMs

    /** Resets all stateful VAD / filter accumulators between utterances or turns. */
    fun reset() {
        hpPrevIn = 0f
        hpPrevOut = 0f
        lpPrevOut = 0f
        denoiseHpPrevIn = 0f
        denoiseHpPrevOut = 0f
        denoiseGateGain = 1f
        noiseFloor = INITIAL_NOISE_FLOOR
        inSpeech = false
        totalFrames = 0
        speechStartFrame = -1
        trailingSilenceMs = 0
        speechDurationMs = 0
        calibrationMin = Float.MAX_VALUE
        onsetSpeechMs = 0
        bargeInRun = 0
        peakSpeechRms = 0f
    }

    /** Processes one 16-bit mono PCM frame and emits VAD state, normalized RMS (`0..1`), and Barge-In trigger. */
    fun processFrame(
        pcm16: ShortArray,
        count: Int = pcm16.size,
        assistantSpeaking: Boolean = false,
    ): VadFrameResult {
        val n = count.coerceIn(0, pcm16.size)
        if (n == 0) {
            return VadFrameResult(
                event = VadEvent.SILENCE,
                isSpeech = false,
                speechProbability = 0f,
                normalizedRms = 0f,
                rawRms = 0f,
                logEnergyDb = -100f,
                noiseFloor = noiseFloor,
                zcr = 0f,
                voiceBandRatio = 0f,
                bargeInTriggered = false,
                endpointCommitted = false,
                trailingSilenceMs = trailingSilenceMs,
                speechDurationMs = speechDurationMs,
            )
        }
        val floats = FloatArray(n) { i -> pcm16[i] / 32768f }
        return processFloatFrame(floats, n, assistantSpeaking)
    }

    /** Processes little-endian PCM16 byte frames (e.g. direct `AudioRecord` / call bridge buffers). */
    fun processPcm16Bytes(
        pcmBytes: ByteArray,
        byteCount: Int = pcmBytes.size,
        assistantSpeaking: Boolean = false,
    ): VadFrameResult {
        val safeBytes = byteCount.coerceIn(0, pcmBytes.size)
        val samples = safeBytes / 2
        if (samples <= 0) return processFloatFrame(FloatArray(0), 0, assistantSpeaking)
        val floats = FloatArray(samples)
        var i = 0
        var s = 0
        while (i + 1 < safeBytes && s < samples) {
            val v = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort()
            floats[s++] = v / 32768f
            i += 2
        }
        return processFloatFrame(floats, samples, assistantSpeaking)
    }

    /** Processes normalized mono float PCM (`-1f..1f`) frame. */
    fun processFloatFrame(
        samples: FloatArray,
        count: Int = samples.size,
        assistantSpeaking: Boolean = false,
    ): VadFrameResult {
        val n = count.coerceIn(0, samples.size)
        if (n == 0) {
            return VadFrameResult(
                event = VadEvent.SILENCE,
                isSpeech = false,
                speechProbability = 0f,
                normalizedRms = 0f,
                rawRms = 0f,
                logEnergyDb = -100f,
                noiseFloor = noiseFloor,
                zcr = 0f,
                voiceBandRatio = 0f,
                bargeInTriggered = false,
                endpointCommitted = false,
                trailingSilenceMs = trailingSilenceMs,
                speechDurationMs = speechDurationMs,
            )
        }

        val frameIdx = totalFrames++
        val actualFrameMs = ((n.toLong() * 1_000L) / sampleRate.coerceAtLeast(8_000)).toInt().coerceAtLeast(1)

        // 1. Mean removal (DC offset suppression)
        var meanSum = 0.0
        for (i in 0 until n) meanSum += samples[i]
        val dc = (meanSum / n).toFloat()

        // 2. Total energy, voice-band energy (250 Hz - 3400 Hz), and Zero-Crossing Rate (ZCR)
        var totalEnergy = 0.0
        var bandEnergy = 0.0
        var crossings = 0
        var prevCentered = samples[0] - dc

        for (i in 0 until n) {
            val x = samples[i] - dc
            totalEnergy += x * x

            if (i > 0 && ((x >= 0f && prevCentered < 0f) || (x < 0f && prevCentered >= 0f))) {
                crossings++
            }
            prevCentered = x

            // Cascaded 1st-order HP (250 Hz) -> LP (3400 Hz) voice-band filter
            val hp = hpAlpha * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x
            hpPrevOut = hp
            val bp = lpPrevOut + lpBeta * (hp - lpPrevOut)
            lpPrevOut = bp
            bandEnergy += bp * bp
        }

        val meanTotalEnergy = totalEnergy / n
        val rawRms = sqrt(meanTotalEnergy).toFloat().coerceIn(0f, 1f)
        val logEnergyDb = (10.0 * log10(meanTotalEnergy + 1e-10)).toFloat()
        val zcr = if (n > 1) crossings.toFloat() / (n - 1).toFloat() else 0f
        val voiceBandRatio = if (totalEnergy > 1e-10) {
            (bandEnergy / totalEnergy).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        val normalizedRms = rmsToUiAmplitude(rawRms, noiseFloor)

        // 3. Initial room noise floor calibration (minimum-tracking resists immediate user speech)
        if (frameIdx < calibrationFrames) {
            calibrationMin = minOf(calibrationMin, rawRms)
            if (frameIdx == calibrationFrames - 1) {
                noiseFloor = calibrationMin.coerceIn(MIN_NOISE_FLOOR, MAX_CALIBRATION_FLOOR)
            }
            return VadFrameResult(
                event = VadEvent.SILENCE,
                isSpeech = false,
                speechProbability = 0f,
                normalizedRms = normalizedRms,
                rawRms = rawRms,
                logEnergyDb = logEnergyDb,
                noiseFloor = noiseFloor,
                zcr = zcr,
                voiceBandRatio = voiceBandRatio,
                bargeInTriggered = false,
                endpointCommitted = false,
                trailingSilenceMs = 0,
                speechDurationMs = 0,
            )
        }

        // 4. Spectral & SNR speech likelihood score
        val floorEnergy = (noiseFloor * noiseFloor).toDouble().coerceAtLeast(1e-10)
        val floorDb = (10.0 * log10(floorEnergy)).toFloat()
        val snrDb = logEnergyDb - floorDb

        val energyThreshold = maxOf(minSpeechRms, noiseFloor * 2.6f)
        val bandPassOk = voiceBandRatio >= MIN_VOICE_BAND_RATIO
        val zcrPlausible = zcr in MIN_VOICE_ZCR..MAX_VOICE_ZCR

        val snrScore = ((snrDb - 2.5f) / (speechSnrDb + 4.5f)).coerceIn(0f, 1f)
        val bandScore = ((voiceBandRatio - 0.14f) / 0.36f).coerceIn(0f, 1f)
        val zcrScore = when {
            zcr in 0.014f..0.42f -> 1f
            zcr < 0.014f -> (zcr / 0.014f).coerceIn(0.15f, 1f)
            else -> (1f - (zcr - 0.42f) / 0.24f).coerceIn(0f, 1f)
        }

        val speechProbability = if (rawRms < minSpeechRms * 0.65f) {
            0f
        } else {
            (snrScore * (0.20f + 0.50f * bandScore + 0.30f * zcrScore)).coerceIn(0f, 1f)
        }

        val isVoiceFrame = rawRms >= energyThreshold &&
            snrDb >= speechSnrDb * 0.65f &&
            bandPassOk &&
            zcrPlausible &&
            speechProbability >= SPEECH_PROB_THRESHOLD

        // 5. Full-duplex Barge-In detection (elevated energy + spectral gate prevents loudspeaker echo false triggers)
        var bargeInTriggered = false
        if (assistantSpeaking) {
            val bargeThreshold = maxOf(bargeInMinRms, noiseFloor * 4.0f)
            val isStrongHumanVoice = rawRms >= bargeThreshold &&
                snrDb >= (speechSnrDb + 2.0f) &&
                voiceBandRatio >= (MIN_VOICE_BAND_RATIO + 0.08f) &&
                zcr in 0.014f..0.44f
            if (isStrongHumanVoice) {
                bargeInRun++
                if (bargeInRun >= bargeInFrames) {
                    bargeInTriggered = true
                    bargeInRun = 0
                }
            } else {
                bargeInRun = 0
            }
        } else {
            bargeInRun = 0
        }

        // 6. State machine: SILENCE -> SPEECH_START -> SPEECH_ACTIVE -> SPEECH_END (hangover)
        var event = VadEvent.SILENCE
        var endpointCommitted = false

        if (bargeInTriggered) {
            inSpeech = true
            speechStartFrame = (frameIdx - bargeInFrames + 1).coerceAtLeast(0)
            onsetSpeechMs = minSpeechMs
            trailingSilenceMs = 0
            speechDurationMs += actualFrameMs
            peakSpeechRms = maxOf(rawRms, peakSpeechRms)
            event = VadEvent.BARGE_IN
        } else if (!inSpeech) {
            if (isVoiceFrame) {
                onsetSpeechMs += actualFrameMs
                if (onsetSpeechMs >= minSpeechMs) {
                    inSpeech = true
                    val onsetFrames = (onsetSpeechMs / actualFrameMs).coerceAtLeast(1)
                    speechStartFrame = (frameIdx - onsetFrames + 1).coerceAtLeast(0)
                    trailingSilenceMs = 0
                    speechDurationMs = onsetSpeechMs
                    peakSpeechRms = maxOf(rawRms, energyThreshold)
                    event = VadEvent.SPEECH_START
                } else {
                    event = VadEvent.SILENCE
                }
            } else {
                onsetSpeechMs = 0
                // Adaptive EWMA noise floor update (fast drop, slow rise) during non-speech
                noiseFloor = updateNoiseFloor(noiseFloor, rawRms, fastDown = 0.25f, slowUp = 0.06f)
                event = VadEvent.SILENCE
            }
        } else {
            speechDurationMs += actualFrameMs
            peakSpeechRms = maxOf(rawRms, peakSpeechRms * 0.998f)

            // Hysteresis: slightly lower hold threshold once inside active speech so soft consonant tails survive
            val holdThreshold = maxOf(minSpeechRms * 0.72f, noiseFloor * 1.9f)
            val stillSpeaking = isVoiceFrame || (
                rawRms >= holdThreshold &&
                    bandPassOk &&
                    zcrPlausible &&
                    trailingSilenceMs == 0
                )

            if (stillSpeaking) {
                trailingSilenceMs = 0
                event = VadEvent.SPEECH_ACTIVE
            } else {
                // Slow bounded noise-floor adaptation during low-energy dips so rising fan/AC noise never locks open
                if (rawRms < energyThreshold || rawRms < peakSpeechRms * 0.32f) {
                    val maxAdapted = (peakSpeechRms * 0.42f).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
                    noiseFloor = updateNoiseFloor(noiseFloor, rawRms, fastDown = 0.14f, slowUp = 0.025f)
                        .coerceAtMost(maxAdapted)
                }
                trailingSilenceMs += actualFrameMs
                if (trailingSilenceMs >= silenceHangoverMs) {
                    inSpeech = false
                    onsetSpeechMs = 0
                    endpointCommitted = true
                    event = VadEvent.SPEECH_END
                } else {
                    event = VadEvent.SPEECH_ACTIVE
                }
            }
        }

        return VadFrameResult(
            event = event,
            isSpeech = inSpeech || event == VadEvent.SPEECH_START || event == VadEvent.BARGE_IN,
            speechProbability = speechProbability,
            normalizedRms = normalizedRms,
            rawRms = rawRms,
            logEnergyDb = logEnergyDb,
            noiseFloor = noiseFloor,
            zcr = zcr,
            voiceBandRatio = voiceBandRatio,
            bargeInTriggered = bargeInTriggered,
            endpointCommitted = endpointCommitted,
            trailingSilenceMs = trailingSilenceMs,
            speechDurationMs = speechDurationMs,
        )
    }

    /**
     * Lightweight zero-dependency spectral noise gate + 100 Hz high-pass filter.
     * Strips wind/handling/AC hum and smoothly attenuates sub-floor stationary noise without clipping voice transients.
     */
    fun denoisePcm16(pcm16: ShortArray, count: Int = pcm16.size): ShortArray {
        val n = count.coerceIn(0, pcm16.size)
        if (n == 0) return ShortArray(0)
        val out = ShortArray(n)
        var sumSq = 0.0
        val filtered = FloatArray(n)
        for (i in 0 until n) {
            val x = pcm16[i] / 32768f
            val y = denoiseHpAlpha * (denoiseHpPrevOut + x - denoiseHpPrevIn)
            denoiseHpPrevIn = x
            denoiseHpPrevOut = y
            filtered[i] = y
            sumSq += y * y
        }
        val frameRms = sqrt(sumSq / n).toFloat()
        val gateThreshold = maxOf(minSpeechRms * 0.85f, noiseFloor * 1.8f)
        val targetGain = when {
            frameRms >= gateThreshold -> 1.0f
            frameRms <= noiseFloor * 0.9f -> NOISE_GATE_FLOOR_GAIN
            else -> {
                val t = ((frameRms - noiseFloor * 0.9f) / (gateThreshold - noiseFloor * 0.9f).coerceAtLeast(1e-4f))
                    .coerceIn(0f, 1f)
                NOISE_GATE_FLOOR_GAIN + t * (1.0f - NOISE_GATE_FLOOR_GAIN)
            }
        }
        // Smooth per-sample attack/release to guarantee click-free noise gating
        val attackCoeff = 0.12f
        val releaseCoeff = 0.02f
        var g = denoiseGateGain
        for (i in 0 until n) {
            val coeff = if (targetGain > g) attackCoeff else releaseCoeff
            g += (targetGain - g) * coeff
            val sample = (filtered[i] * g).coerceIn(-1f, 1f)
            out[i] = (sample * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        denoiseGateGain = g
        return out
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_FRAME_MS = 20
        const val DEFAULT_FRAME_SAMPLES = DEFAULT_SAMPLE_RATE * DEFAULT_FRAME_MS / 1_000 // 320
        const val DEFAULT_SILENCE_HANGOVER_MS = 450
        const val DEFAULT_MIN_SPEECH_MS = 100
        const val DEFAULT_BARGE_IN_FRAMES = 3 // 60 ms sustained voice above barge-in threshold
        const val DEFAULT_SPEECH_SNR_DB = 7.5f
        const val DEFAULT_MIN_SPEECH_RMS = 0.015f
        const val DEFAULT_BARGE_IN_MIN_RMS = 0.036f
        const val DEFAULT_CALIBRATION_FRAMES = 4

        private const val VOICE_BAND_LOW_HZ = 250f
        private const val VOICE_BAND_HIGH_HZ = 3_400f
        private const val DENOISE_HP_HZ = 100f
        private const val INITIAL_NOISE_FLOOR = 0.004f
        private const val MIN_NOISE_FLOOR = 0.0005f
        private const val MAX_CALIBRATION_FLOOR = 0.035f
        private const val MAX_NOISE_FLOOR = 0.08f
        private const val MIN_VOICE_BAND_RATIO = 0.22f
        private const val MIN_VOICE_ZCR = 0.008f
        private const val MAX_VOICE_ZCR = 0.62f
        private const val SPEECH_PROB_THRESHOLD = 0.34f
        private const val NOISE_GATE_FLOOR_GAIN = 0.18f

        private fun computeHighPassAlpha(cutoffHz: Float, sampleRate: Int): Float {
            val sr = sampleRate.coerceAtLeast(8_000).toDouble()
            val dt = 1.0 / sr
            val rc = 1.0 / (2.0 * PI * cutoffHz.toDouble())
            return (rc / (rc + dt)).toFloat()
        }

        private fun computeLowPassBeta(cutoffHz: Float, sampleRate: Int): Float {
            val sr = sampleRate.coerceAtLeast(8_000).toDouble()
            val dt = 1.0 / sr
            val rc = 1.0 / (2.0 * PI * cutoffHz.toDouble())
            return (dt / (rc + dt)).toFloat()
        }

        private fun updateNoiseFloor(current: Float, frameRms: Float, fastDown: Float, slowUp: Float): Float {
            val next = if (frameRms < current) {
                current * (1f - fastDown) + frameRms * fastDown
            } else {
                current * (1f - slowUp) + frameRms * slowUp
            }
            return next.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        }

        /** Maps raw RMS relative to ambient noise floor into a responsive `0f..1f` waveform / pet-resonance level. */
        fun rmsToUiAmplitude(rawRms: Float, noiseFloor: Float = INITIAL_NOISE_FLOOR): Float {
            val aboveFloor = (rawRms - noiseFloor * 1.15f).coerceAtLeast(0f)
            return (aboveFloor * 5.6f).coerceIn(0f, 1f)
        }

        /**
         * Pure-Kotlin lossless RIFF/WAVE builder for 16-bit signed mono PCM (`ShortArray` -> canonical 44-byte WAV)
         * ready for immediate upload to SOTA cloud ASR APIs (Groq / OpenAI / Aliyun FunASR / Deepgram / Custom).
         */
        fun pcm16ToWavBytes(
            pcm16: ShortArray,
            sampleRate: Int = DEFAULT_SAMPLE_RATE,
            channels: Int = 1,
        ): ByteArray = ai.sol.next.voice.pcm16ToWavBytes(pcm16, sampleRate, channels)
    }
}

/**
 * Pure-Kotlin WAV header builder converting 16-bit signed PCM [ShortArray] into a canonical RIFF/WAVE payload
 * for lossless upload to SOTA Cloud ASR endpoints.
 */
fun pcm16ToWavBytes(
    pcm16: ShortArray,
    sampleRate: Int = 16_000,
    channels: Int = 1,
): ByteArray {
    val safeRate = sampleRate.coerceAtLeast(8_000)
    val safeChannels = channels.coerceIn(1, 2)
    val dataLen = pcm16.size * 2
    val byteRate = safeRate * safeChannels * 2
    val out = ByteArray(44 + dataLen)

    fun writeAscii(offset: Int, text: String) {
        for (i in text.indices) out[offset + i] = text[i].code.toByte()
    }
    fun writeLe32(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
    fun writeLe16(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    writeAscii(0, "RIFF")
    writeLe32(4, 36 + dataLen)
    writeAscii(8, "WAVE")
    writeAscii(12, "fmt ")
    writeLe32(16, 16)
    writeLe16(20, 1) // PCM
    writeLe16(22, safeChannels)
    writeLe32(24, safeRate)
    writeLe32(28, byteRate)
    writeLe16(32, safeChannels * 2) // block align
    writeLe16(34, 16) // bits per sample
    writeAscii(36, "data")
    writeLe32(40, dataLen)

    var idx = 44
    for (sample in pcm16) {
        val v = sample.toInt()
        out[idx++] = (v and 0xFF).toByte()
        out[idx++] = ((v ushr 8) and 0xFF).toByte()
    }
    return out
}
