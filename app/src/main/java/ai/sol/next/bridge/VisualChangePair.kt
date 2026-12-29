// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/** A local comparison of two already-authorized virtual display frames. No retained pixels. */
internal object VisualChangePair {
    private const val TILE = 8
    private const val DIVIDER = 2
    private const val MAX_SIDE = 1280 // maximum checked preview side

    internal data class Crop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        private val scale get() = minOf(1f, 384f / width, 159f / height)
        val panelWidth get() = (width * scale).roundToInt().coerceAtLeast(1)
        val panelHeight get() = (height * scale).roundToInt().coerceAtLeast(1)
    }

    internal class PairPixels(val pixels: IntArray, val width: Int, val height: Int)

    fun encode(before: IntArray, after: IntArray, width: Int, height: Int): ByteArray? {
        val pair = compose(before, after, width, height) ?: return null
        return try {
            val bitmap = Bitmap.createBitmap(pair.pixels, pair.width, pair.height, Bitmap.Config.ARGB_8888)
            try {
                val out = ByteArrayOutputStream(16 * 1024)
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) out.toByteArray() else null
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Only the small final pair is materialized. Both panels sample exactly the same coordinates. */
    internal fun compose(before: IntArray, after: IntArray, width: Int, height: Int): PairPixels? {
        val crop = select(before, after, width, height) ?: return null
        val w = crop.panelWidth
        val h = crop.panelHeight
        val bottom = (h + DIVIDER) * w
        val result = IntArray(w * (2 * h + DIVIDER))
        result.fill(0xff808080.toInt(), h * w, bottom)
        if (w == crop.width && h == crop.height) {
            for (y in 0 until h) {
                val start = (crop.top + y) * width + crop.left
                before.copyInto(result, y * w, start, start + w)
                after.copyInto(result, bottom + y * w, start, start + w)
            }
        } else {
            // Sample at pixel centres using eight fractional bits. Clamp to the crop, never
            // include pixels outside it, and reuse the horizontal mapping for every row.
            val xs = IntArray(w) { ((2 * it + 1) * crop.width * 128 / w) - 128 }
            for (y in 0 until h) {
                val sy = ((2 * y + 1) * crop.height * 128 / h) - 128
                val row = crop.top + (sy ushr 8)
                val next = minOf(row + 1, crop.bottom - 1)
                for (x in 0 until w) {
                    val sx = xs[x]
                    val col = crop.left + (sx ushr 8)
                    val right = minOf(col + 1, crop.right - 1)
                    val fx = sx and 255
                    val fy = sy and 255
                    fun sample(frame: IntArray) = blend(
                        blend(frame[row * width + col], frame[row * width + right], fx),
                        blend(frame[next * width + col], frame[next * width + right], fx), fy)
                    result[y * w + x] = sample(before)
                    result[bottom + y * w + x] = sample(after)
                }
            }
        }
        return PairPixels(result, w, 2 * h + DIVIDER)
    }

    // Interpolate two byte lanes in parallel. The unsigned shift preserves the high channel.
    private fun blend(a: Int, b: Int, weight: Int): Int {
        if (a == b || weight == 0) return a
        fun lanes(p: Int, q: Int) = ((((p and 0xff00ff) * (256 - weight) +
            (q and 0xff00ff) * weight + 0x800080) ushr 8) and 0xff00ff)
        return lanes(a, b) or (lanes(a ushr 8, b ushr 8) shl 8)
    }

    /** Scan one tile row at a time. Overlapping 2x2 tile windows keep tiny edits on tile
     * boundaries, but reject isolated pixels and low-amplitude JPEG ringing. Use the union
     * of all qualifying areas so both the vacated and newly occupied positions are visible. */
    internal fun select(before: IntArray, after: IntArray, width: Int, height: Int): Crop? {
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE) return null
        if (before.size != width * height || after.size != before.size || before === after) return null
        val columns = (width + TILE - 1) / TILE
        var above = IntArray(columns + 1)
        var current = IntArray(columns + 1)
        var left = width
        var top = height
        var right = 0
        var bottom = 0
        for (y in 0 until height step TILE) {
            val rows = minOf(TILE, height - y)
            current.fill(0)
            var i = y * width
            repeat(rows) {
                for (x in 0 until width) {
                    val p = before[i]
                    val q = after[i++]
                    if (p == q) continue
                    val distance = abs((p and 255) - (q and 255)) +
                        abs(((p ushr 8) and 255) - ((q ushr 8) and 255)) +
                        abs(((p ushr 16) and 255) - ((q ushr 16) and 255))
                    if (distance >= 84) current[x / TILE + 1] += if (distance >= 174) 4 else 1
                }
            }
            for (c in 1..columns) {
                val strength = current[c] + current[c - 1] + above[c] + above[c - 1]
                if (strength < 12) continue
                left = minOf(left, (c - 2).coerceAtLeast(0) * TILE)
                top = minOf(top, (y - TILE).coerceAtLeast(0))
                right = maxOf(right, minOf(width, c * TILE))
                bottom = maxOf(bottom, y + rows)
            }
            val swap = above
            above = current
            current = swap
        }
        if (right <= left || bottom <= top) return null
        // Give even a very small control surrounding visual context, without upscaling.
        val padX = ((right - left) / 8).coerceIn(32, 64)
        val padY = ((bottom - top) / 8).coerceIn(24, 48)
        return Crop(
            maxOf(0, left - padX), maxOf(0, top - padY),
            minOf(width, right + padX), minOf(height, bottom + padY),
        )
    }
}
