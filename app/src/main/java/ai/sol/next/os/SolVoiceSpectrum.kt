/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.os

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Five logarithmic speech bands (`200 Hz` – `5,000 Hz`) computed via an in-place radix-2 FFT
 * over ~30 ms of little-endian mono PCM16 audio, with noise-floor gating and high-frequency
 * speech tilt compensation. Zero third-party dependencies.
 */
class SolVoiceSpectrum(val sampleRate: Int) {
    companion object {
        const val BANDS = 5
        private const val LOW_HZ = 200.0
        private const val HIGH_HZ = 5000.0
        private const val FLOOR_DB = -62.0
        private const val RANGE_DB = 38.0

        /** Maps Android SpeechRecognizer RMS dB (`-2..10`) onto 5 balanced speech bands (`0..1`). */
        fun bandsFromRmsDb(rmsdB: Float): DoubleArray {
            if (!rmsdB.isFinite()) return DoubleArray(BANDS)
            val norm = ((rmsdB - 0.5f) / 9.5f).coerceIn(0f, 1f).toDouble()
            if (norm <= 0.01) return DoubleArray(BANDS)
            return doubleArrayOf(
                (norm * 0.72).coerceIn(0.0, 1.0),
                (norm * 0.96).coerceIn(0.0, 1.0),
                norm,
                (norm * 0.88).coerceIn(0.0, 1.0),
                (norm * 0.64).coerceIn(0.0, 1.0),
            )
        }
    }

    private val size: Int = run {
        var n = 128
        val target = (sampleRate * 0.03).roundToInt().coerceAtLeast(128)
        while (n < target && n < 4096) n = n shl 1
        n
    }
    private val samples = DoubleArray(size)
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)
    private val window = DoubleArray(size) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / size)) }
    private val cosTable = DoubleArray(size / 2) { k -> cos(-2.0 * PI * k / size) }
    private val sinTable = DoubleArray(size / 2) { k -> sin(-2.0 * PI * k / size) }
    private var cursor = 0
    private var sinceEmit = 0

    /** Feed little-endian mono PCM16 bytes. Emits at most 25 band snapshots per second. */
    fun add(pcm: ByteArray): DoubleArray? {
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort()
            samples[cursor] = sample / 32768.0
            cursor = (cursor + 1) % size
            sinceEmit++
            i += 2
        }
        val threshold = (sampleRate / 25).coerceAtLeast(1)
        if (sinceEmit < threshold) return null
        sinceEmit = 0
        var peak = 0.0
        for (k in 0 until size) {
            val v = samples[(cursor + k) % size]
            peak = maxOf(peak, abs(v))
            re[k] = v * window[k]
            im[k] = 0.0
        }
        val bands = DoubleArray(BANDS)
        val gain = minOf(1.0, (peak * 32768.0 - 150.0) / 600.0)
        if (gain <= 0.0) return bands
        fft()
        for (band in 0 until BANDS) {
            val first = firstBin(band).coerceIn(1, size / 2 - 1)
            val end = firstBin(band + 1).coerceIn(first + 1, size / 2)
            var strongest = 0.0
            for (bin in first until end) {
                val mag2 = re[bin] * re[bin] + im[bin] * im[bin]
                if (mag2 > strongest) strongest = mag2
            }
            val centerHz = sqrt(edge(band) * edge(band + 1))
            val tilt = 3.0 * ln(centerHz / LOW_HZ) / ln(2.0)
            val db = 10.0 * log10(strongest / (size.toDouble() * size / 16.0) + 1e-12) + tilt
            bands[band] = gain * ((db - FLOOR_DB) / RANGE_DB).coerceIn(0.0, 1.0)
        }
        return bands
    }

    private fun edge(band: Int): Double = LOW_HZ * (HIGH_HZ / LOW_HZ).pow(band.toDouble() / BANDS)
    private fun firstBin(band: Int): Int = (edge(band) * size / sampleRate).roundToInt()

    private fun fft() {
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var span = 2
        while (span <= size) {
            val step = size / span
            var start = 0
            while (start < size) {
                for (k in 0 until span / 2) {
                    val wr = cosTable[k * step]
                    val wi = sinTable[k * step]
                    val a = start + k
                    val b = a + span / 2
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                start += span
            }
            span = span shl 1
        }
    }
}

/** Critically damped spring physics for the five voice spectrum bars (~200 ms 90% settle). */
class SolVoiceBars {
    companion object {
        private const val SPRING_TIME_MS = 52f
    }

    val heights = FloatArray(SolVoiceSpectrum.BANDS)
    private val targets = FloatArray(SolVoiceSpectrum.BANDS)
    private val velocities = FloatArray(SolVoiceSpectrum.BANDS)
    private var lastUpdate = -1L

    fun level(bands: DoubleArray, nowMs: Long): Boolean {
        advance(nowMs)
        var changed = false
        for (i in targets.indices) {
            val next = bands.getOrElse(i) { 0.0 }.toFloat().coerceIn(0f, 1f)
            if (abs(next - targets[i]) >= 0.04f || (next == 0f && targets[i] != 0f)) {
                targets[i] = next
                changed = true
            }
        }
        if (!changed || lastUpdate >= 0) return false
        lastUpdate = nowMs
        return true
    }

    fun advance(nowMs: Long): Boolean {
        if (lastUpdate < 0) return false
        if (nowMs <= lastUpdate) return true
        val dt = (nowMs - lastUpdate) / SPRING_TIME_MS
        val decay = exp(-dt)
        var moving = false
        for (i in heights.indices) {
            val offset = heights[i] - targets[i]
            val step = (velocities[i] + offset) * dt
            val next = (offset + step) * decay
            val velocity = (velocities[i] - step) * decay
            if (abs(next) < 0.005f && abs(velocity) < 0.005f) {
                heights[i] = targets[i]
                velocities[i] = 0f
            } else {
                heights[i] = targets[i] + next
                velocities[i] = velocity
                moving = true
            }
        }
        lastUpdate = if (moving) nowMs else -1L
        return moving
    }
}

/** Lightweight 5-bar Compose voice spectrum indicator backed by [SolVoiceBars] heights. */
@Composable
fun SolVoiceSpectrumIndicator(
    levels: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
    width: Dp = 36.dp,
    height: Dp = 20.dp,
) {
    Canvas(modifier = modifier.width(width).height(height)) {
        val count = SolVoiceSpectrum.BANDS
        val barWidth = size.width / (count * 1.9f)
        val gap = (size.width - barWidth * count) / (count - 1).coerceAtLeast(1)
        val minBarH = size.height * 0.22f
        for (i in 0 until count) {
            val level = levels.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val barH = minBarH + (size.height - minBarH) * level
            val x = i * (barWidth + gap)
            val y = (size.height - barH) / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}
