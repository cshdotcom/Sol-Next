/*
 * Android port of walidboulanouar/freefall, src/freefall/capture/gate.py.
 * https://github.com/walidboulanouar/freefall/blob/main/src/freefall/capture/gate.py
 * MIT License
 * Copyright (c) 2026 Freefall contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package ai.sol.next.freefall

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.round

internal data class FreefallFrameChange(val keep: Boolean, val changed: Boolean, val score: Double)

/** One instance per capture session. A heartbeat refreshes the view, not proof an action worked. */
internal class FreefallFrames(
    private val threshold: Double = 1.5,
    private val heartbeatMs: Long = 2_000L,
) {
    private var previous: ByteArray? = null
    private var lastKeptMs = 0L
    private var sampler: FreefallThumbnail? = null

    @Synchronized fun check(frame: Bitmap, nowMs: Long): FreefallFrameChange {
        // The caller owns frame. Only hardware-only buffers require a transient CPU copy.
        val readable = if (frame.config == Bitmap.Config.HARDWARE) {
            checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
        } else frame
        try {
            return checkRows(readable.width, readable.height, nowMs) { buffer, y, rows ->
                readable.getPixels(buffer, 0, readable.width, 0, y, readable.width, rows)
            }
        } finally {
            if (readable !== frame) readable.recycle()
        }
    }

    @Synchronized internal fun checkRows(
        width: Int, height: Int, nowMs: Long, read: (IntArray, Int, Int) -> Unit,
    ): FreefallFrameChange {
        val filter = sampler?.takeIf { it.width == width && it.height == height }
            ?: FreefallThumbnail(width, height).also { sampler = it }
        val thumb = filter.sample(read)
        val score = diffScore(previous, thumb)
        val changed = score >= threshold
        val keep = changed || previous == null || nowMs - lastKeptMs >= heartbeatMs
        if (keep) {
            previous = thumb
            lastKeptMs = nowMs
        }
        return FreefallFrameChange(keep, changed, score)
    }

    @Synchronized fun reset() {
        previous?.fill(0)
        previous = null
        lastKeptMs = 0L
        sampler = null
    }

    companion object {
        /** Original fit_size for aspect-preserving capture sizing, separate from the fixed gate grid. */
        internal fun fitSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
            require(width > 0 && height > 0 && maxEdge > 0)
            val longer = maxOf(width, height)
            if (longer <= maxEdge) return width to height
            val scale = maxEdge.toDouble() / longer
            return round(width * scale).toInt().coerceAtLeast(1) to
                round(height * scale).toInt().coerceAtLeast(1)
        }

        internal fun diffScore(previous: ByteArray?, next: ByteArray): Double {
            if (previous == null) return 255.0
            require(previous.size == next.size && next.isNotEmpty())
            var sum = 0
            for (i in next.indices) {
                sum += abs((previous[i].toInt() and 255) - (next[i].toInt() and 255))
            }
            return sum.toDouble() / next.size
        }
    }
}

/**
 * Pillow convert("L").resize((96, 60), BILINEAR). A shrinking axis widens the
 * triangle filter, unlike sampling just the two nearest source pixels. Round once
 * after each axis. Only geometry is cached, never the Bitmap or pixel reader.
 */
internal class FreefallThumbnail(val width: Int, val height: Int) {
    private companion object {
        const val W = 96
        const val H = 60
        const val BITS = 22
        const val ONE = 1 shl BITS
        const val HALF = ONE / 2

        fun axis(input: Int, output: Int): Array<Span> {
            require(input > 0)
            val scale = input.toDouble() / output
            val radius = maxOf(1.0, scale)
            val inverse = 1.0 / radius
            return Array(output) { i ->
                val center = (i + 0.5) * scale
                val first = (center - radius + 0.5).toInt().coerceAtLeast(0)
                val end = (center + radius + 0.5).toInt().coerceAtMost(input)
                val weights = DoubleArray(end - first) {
                    maxOf(0.0, 1.0 - abs((first + it - center + 0.5) * inverse))
                }
                val sum = weights.sum()
                Span(first, IntArray(weights.size) { (weights[it] / sum * ONE + 0.5).toInt() })
            }
        }
    }

    private class Span(val first: Int, val weights: IntArray)
    private val horizontal = axis(width, W)
    private val vertical = axis(height, H)

    fun sample(read: (IntArray, Int, Int) -> Unit): ByteArray {
        val rows = minOf(height, maxOf(1, 32_768 / width))
        val buffer = IntArray(rows * width)
        val gray = IntArray(width)
        val reduced = IntArray(W)
        val result = IntArray(W * H) { HALF }
        var startY = 0
        for (top in 0 until height step rows) {
            val count = minOf(rows, height - top)
            read(buffer, top, count)
            for (line in 0 until count) {
                val y = top + line
                val offset = line * width
                for (x in gray.indices) {
                    val rgb = buffer[offset + x]
                    gray[x] = (((rgb ushr 16) and 255) * 19595 + ((rgb ushr 8) and 255) * 38470 +
                        (rgb and 255) * 7471 + 32768) ushr 16
                }
                for (x in horizontal.indices) {
                    val span = horizontal[x]
                    var sum = HALF
                    for (j in span.weights.indices) sum += gray[span.first + j] * span.weights[j]
                    reduced[x] = (sum ushr BITS).coerceAtMost(255)
                }
                // Distribute this row only to the overlapping output rows. Avoid a full-frame copy.
                while (startY < H && y >= vertical[startY].first + vertical[startY].weights.size) startY++
                var row = startY
                while (row < H && vertical[row].first <= y) {
                    val span = vertical[row]
                    val weight = span.weights[y - span.first]
                    val base = row * W
                    for (x in reduced.indices) result[base + x] += weight * reduced[x]
                    row++
                }
            }
        }
        return ByteArray(result.size) { (result[it] ushr BITS).coerceAtMost(255).toByte() }
    }
}
