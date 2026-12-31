/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 Freefall contributors
 * Copyright (c) 2026 codex go
 * Android adaptation of src/freefall/audio/vad.py at
 * https://github.com/walidboulanouar/freefall/tree/30085234f8fe4fee8a42e2bc31a25843f294ed7a
 * Full license in assets/licenses/Freefall-MIT.txt.
 */
package ai.sol.next.canvas

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/** Audio-thread owned, 240 ms of 16 kHz mono PCM16. Never retain a recorder's scratch array. */
internal class MobileVoicePreRoll {
    private val frames = Array(12) { ByteArray(640) }
    private var next = 0
    private var size = 0

    fun push(frame: ByteArray) {
        require(frame.size == 640)
        frame.copyInto(frames[next])
        next = (next + 1) % frames.size
        if (size < frames.size) size++
    }

    fun seed(gate: MobileVoiceGate, triggerFrames: Int = size) {
        gate.seed(size, triggerFrames) { i -> frames[(next + frames.size - size + i) % frames.size] }
    }

    fun clear() {
        next = 0
        size = 0
    }
}

/**
 * Single utterance, mono 16 kHz signed little-endian PCM. The recorder may reuse
 * its 20 ms input buffer immediately. One instance belongs to one mic turn.
 * This acoustic gate is not an intent, speaker or authorization check.
 */
internal class MobileVoiceGate(
    private val silenceMs: Int = SILENCE_MS,
    initialNoiseDb: Double = -60.0,
    private val minDb: Double = MIN_DB,
    private val marginDb: Double = MARGIN_DB,
    private val maxVariationRatio: Double = MAX_VARIATION_RATIO,
) {
    private companion object {
        const val FRAME_BYTES = 640
        const val FRAME_MS = 20
        const val START_MS = 90
        // The original 30 ms capture first crosses 500 ms at 510 ms. On
        // 20 ms chunks wait one more chunk at exactly 500 ms: trailing.wav
        // resumes on that frame. Otherwise the last clause would be lost.
        const val SILENCE_MS = 500 + FRAME_MS
        const val STEADY_MS = 750
        const val QUIET_DB = -55.0
        const val PRE_SPIKE_FRAMES = 100 / FRAME_MS
        const val POST_SPIKE_FRAMES = 200 / FRAME_MS
        val MAINS_50 = 2.0 * cos(2 * PI * 50 / 16_000)
        val MAINS_60 = 2.0 * cos(2 * PI * 60 / 16_000)
        const val MAX_FRAMES = 20_000 / FRAME_MS
        const val PRE_FRAMES = 10 // Includes the frames that opened the gate.
        const val TAIL_FRAMES = 100 / FRAME_MS
        const val STEADY_RANGE_DB = 6.0
        const val PEAK_DROP_DB = 10.0
        const val MIN_DB = -45.0
        const val MARGIN_DB = 12.0
        const val MAX_VARIATION_RATIO = 0.10
        const val FULL_SCALE = 32768.0 * 32768.0 * (FRAME_BYTES / 2)
        const val QUIET_ENERGY = FULL_SCALE * 0.00000316228 // -55 dBFS
    }

    var speechDetected = false
        private set
    val active: Boolean get() = speechDetected && !finished

    // A seeded candidate keeps the entire pre-roll until the 5th voiced frame opens it.
    private val pre = ByteArray((12 + 4) * FRAME_BYTES)
    private var preCapacity = PRE_FRAMES
    private var preNext = 0
    private var preSize = 0
    private var interruptCandidate = false
    private var noiseDb = initialNoiseDb.takeIf { it.isFinite() }?.coerceIn(-120.0, 0.0) ?: -60.0
    val currentNoiseDb: Double get() = noiseDb
    private var peakDb = -120.0
    private var onset = 0
    private var coherent = 0
    private var silent = 0
    // Keep explicit dictation, stitched realtime and barge-in windows unchanged.
    private var naturalTail = silenceMs == SILENCE_MS && minDb == MIN_DB &&
        marginDb == MARGIN_DB && maxVariationRatio == MAX_VARIATION_RATIO
    private var deepQuiet = 0
    private var spikeCredit = 0
    private var steady = 0
    private var steadyLow = 0.0
    private var steadyHigh = 0.0
    private var steadyStart = 0
    private var frames = 0
    private var finished = false
    private var pcm: ByteArray? = null

    fun seedPreRoll(frames: List<ByteArray>) {
        val count = frames.size.coerceAtMost(12)
        seed(count, count) { frames[frames.size - count + it] }
    }

    internal fun seed(count: Int, triggerFrames: Int, at: (Int) -> ByteArray) {
        require(count in 0..12 && triggerFrames in 0..count)
        check(!finished && frames == 0 && preSize == 0)
        preCapacity = maxOf(PRE_FRAMES, count + 4)
        naturalTail = false
        interruptCandidate = triggerFrames in 1..4
        // Playback preceding the interrupt is audio context only. Do not use it to
        // calibrate ambient noise or to start a candidate on the assistant's voice.
        for (i in 0 until count) {
            val frame = at(i)
            require(frame.size == FRAME_BYTES)
            if (i < count - triggerFrames) buffer(frame) else accept(frame)
        }
    }

    private fun buffer(frame: ByteArray) {
        frame.copyInto(pre, preNext * FRAME_BYTES)
        preNext = (preNext + 1) % preCapacity
        preSize = minOf(preCapacity, preSize + 1)
    }

    /** Returns true on the first end boundary. A completed gate stays closed. */
    fun accept(frame: ByteArray): Boolean {
        if (finished || frame.isEmpty()) return finished
        require(frame.size == FRAME_BYTES)
        var energy = 0L
        var variation = 0L
        var previous = 0
        var i = 0
        while (i < FRAME_BYTES) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            energy += sample.toLong() * sample
            if (i != 0 && !speechDetected) {
                val delta = sample - previous
                variation += delta.toLong() * delta
            }
            previous = sample
            i += 2
        }
        val db = if (energy == 0L) -120.0 else 10.0 * log10(energy / FULL_SCALE)
        // A confirmed interruption has already passed the route-specific energy check.
        // Reapplying the full 12 dB onset margin would reject a soft headset speaker.
        val voiced = db > maxOf(minDb, noiseDb + if (interruptCandidate) 4.0 else marginDb)
        // Extra Android guard: the upstream energy detector alone can open on
        // a fan already running at start. Require two non-DC, smooth voiced
        // frames before exposing any PCM. A leading sibilant stays buffered.
        if (!speechDetected && voiced && variation > energy * 0.00075 && variation < energy * maxVariationRatio) {
            coherent++
        }
        if (frames == 0) {
            buffer(frame)
            if (!voiced) {
                noiseDb = 0.95 * noiseDb + 0.05 * db
                resetCandidate()
                return false
            }
            peakDb = maxOf(peakDb, db)
            onset++
            if (onset * FRAME_MS < START_MS) return false
            val dest = pcm ?: ByteArray(MAX_FRAMES * FRAME_BYTES).also { pcm = it }
            // Once per candidate, put the circular pre-roll back in time order.
            val split = if (preSize == preCapacity) preNext * FRAME_BYTES else 0
            val end = preSize * FRAME_BYTES
            pre.copyInto(dest, 0, split, end)
            if (split > 0) pre.copyInto(dest, end - split, 0, split)
            frames = preSize
            speechDetected = coherent >= 2
            return false
        }
        frame.copyInto(checkNotNull(pcm), frames * FRAME_BYTES)
        frames++
        if (voiced) {
            // A single ADC spike in deep silence shouldn't restart the full pause.
            // Leave it in the PCM and cancel the credit on any speech-like return.
            spikeCredit = if (naturalTail && speechDetected && spikeCredit == 0 &&
                deepQuiet >= PRE_SPIKE_FRAMES && isolatedSpike(frame, energy)) deepQuiet + 1 else 0
            deepQuiet = 0
            peakDb = maxOf(peakDb, db)
            silent = 0
            trackSteady(db)
        } else {
            silent++
            if (db <= QUIET_DB) deepQuiet++ else {
                deepQuiet = 0
                spikeCredit = 0
            }
        }
        if (!speechDetected) {
            if (coherent >= 2) speechDetected = true
            else if (silent * FRAME_MS >= silenceMs || (frames - preSize + onset) * FRAME_MS >= STEADY_MS) {
                // A steady fan can start above the cold-start threshold. Learn only from a
                // sustained rejected candidate, never from an isolated chime or a voiced turn.
                if (coherent == 0 && silent == 0) {
                    noiseDb = maxOf(noiseDb, db.coerceAtMost(-30.0))
                }
                resetCandidate()
                preSize = 0
                preNext = 0
                return false
            }
        }
        val escaped = steady * FRAME_MS >= STEADY_MS || (steady * FRAME_MS == SILENCE_MS &&
            naturalTail && speechDetected && frames - steadyStart == steady && steadyHigh <= -31.0 &&
            steadyHigh <= peakDb - 15.0 && steadyHigh - steadyLow <= 1.5 && mainsHum())
        val pause = silent + if (deepQuiet >= POST_SPIKE_FRAMES) spikeCredit else 0
        if (escaped || pause * FRAME_MS >= silenceMs || frames >= MAX_FRAMES) {
            if (!speechDetected) {
                resetCandidate()
                return false
            }
            val lastVoice = if (escaped) steadyStart else frames - silent
            if (escaped) noiseDb = maxOf(noiseDb, steadyLow.coerceAtMost(-30.0))
            frames = minOf(frames, lastVoice + TAIL_FRAMES)
            finished = true
        }
        return finished
    }

    /** Independent copy for automatic end or an explicit stop while speaking. */
    fun audio(): ByteArray {
        if (!speechDetected) return ByteArray(0)
        val kept = if (finished) frames else frames - (silent - TAIL_FRAMES).coerceAtLeast(0)
        return checkNotNull(pcm).copyOf(kept * FRAME_BYTES)
    }

    private fun resetCandidate() {
        interruptCandidate = false
        onset = 0
        coherent = 0
        peakDb = -120.0
        steady = 0
        silent = 0
        deepQuiet = 0
        spikeCredit = 0
        frames = 0
    }

    /** Only an uninterrupted, near-pure mains tone may use the normal silence
     * deadline. Check two Goertzel bins over exactly 500 ms (25 or 30 cycles).
     * A low pitch or stable volume alone cannot identify noise. No per-frame FFT. */
    private fun mainsHum(): Boolean {
        val data = checkNotNull(pcm)
        val end = frames * FRAME_BYTES
        val samples = 8_000
        var energy = 0L
        var a = 0.0
        var b = 0.0
        var c = 0.0
        var d = 0.0
        for (i in end - samples * 2 until end step 2) {
            val x = (data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)
            energy += x.toLong() * x
            val next50 = x + MAINS_50 * a - b
            val next60 = x + MAINS_60 * c - d
            b = a
            a = next50
            d = c
            c = next60
        }
        val power50 = a * a + b * b - MAINS_50 * a * b
        val power60 = c * c + d * d - MAINS_60 * c * d
        return energy > 0 && 2.0 * maxOf(power50, power60) >= 0.995 * samples * energy
    }

    /** One sample holds at least 90% of the entire 20 ms frame's energy,
     * and removing that sample leaves less than -55 dBFS. */
    private fun isolatedSpike(frame: ByteArray, energy: Long): Boolean {
        if (energy * 9 > 10L * 32768 * 32768) return false
        for (i in frame.indices step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            val power = sample.toLong() * sample
            if (power * 10 >= energy * 9) return energy - power < QUIET_ENERGY
        }
        return false
    }

    /** Only above-threshold chunks count. Silence neither adds to nor resets this run. */
    private fun trackSteady(db: Double) {
        if (db > peakDb - PEAK_DROP_DB) {
            steady = 0
            return
        }
        val low = minOf(steadyLow, db)
        val high = maxOf(steadyHigh, db)
        if (steady > 0 && high - low <= STEADY_RANGE_DB) {
            steadyLow = low
            steadyHigh = high
            steady++
        } else {
            steadyLow = db
            steadyHigh = db
            steadyStart = frames - 1
            steady = 1
        }
    }
}
