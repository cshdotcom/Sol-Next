// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Pixel evidence for repeated round controls on a canvas, independent of OCR.
 * An inferred cell alone is never a target. HIGHLIGHT means visually enlarged,
 * not a claim about selection, ownership, or what action should follow. */
internal object SkydiveVisualGrid {
    enum class Kind { ICON, MARKER, HIGHLIGHT }

    /** Original image pixels. Zero-based indices retain gaps between occupied rows. */
    data class Target(val x: Int, val y: Int, val radius: Int, val row: Int, val column: Int, val kind: Kind)

    /** Dominant colour of dark strokes relative to their own fill. An empty
     * result conveys no evidence. Neither position nor array index has meaning. */
    fun ink(t: Target, w: Int, h: Int, argb: IntArray): String {
        if (t.kind == Kind.MARKER || w !in 1..16384 || h !in 1..16384 || argb.size < w * h ||
            t.radius !in 6..min(w, h) / 2 || t.x !in t.radius until w - t.radius ||
            t.y !in t.radius until h - t.radius) return ""
        // Avoid the outline, shadows and neighbouring cells. Keep sampling bounded.
        val r = t.radius * 4 / 5
        val stride = max(1, r / 24)
        val hist = IntArray(256)
        val side = 2 * (r / stride) + 1
        val pixels = IntArray(side * side)
        var count = 0
        fun luma(c: Int) = ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        for (i in 0 until side) for (j in 0 until side) {
            val dx = (i - side / 2) * stride
            val dy = (j - side / 2) * stride
            if (dx * dx + dy * dy > r * r) continue
            val color = argb[(t.y + dy) * w + t.x + dx]
            pixels[count++] = color
            hist[luma(color)]++
        }
        fun percentile(percent: Int): Int {
            var total = 0
            for (i in hist.indices) {
                total += hist[i]
                if (total * 100 >= count * percent) return i
            }
            return 255
        }
        val floor = percentile(6)
        val contrast = percentile(80) - floor
        if (contrast < 48) return ""
        val limit = floor + min(36, contrast / 4)
        val votes = IntArray(4)
        var strokes = 0
        for (i in 0 until count) {
            val c = pixels[i]
            if (luma(c) > limit) continue
            strokes++
            val red = c shr 16 and 255
            val green = c shr 8 and 255
            val blue = c and 255
            val peak = maxOf(red, green, blue)
            when {
                peak <= 120 && peak - minOf(red, green, blue) <= 30 -> votes[0]++
                red - max(green, blue) >= 36 -> votes[1]++
                blue - max(red, green) >= 36 -> votes[2]++
                green - max(red, blue) >= 36 -> votes[3]++
            }
        }
        if (strokes < 6 || strokes * 2 > count) return ""
        val winner = votes.indexOfFirst { it * 100 >= strokes * 70 }
        return when (winner) {
            0 -> "dark"
            1 -> "red"
            2 -> "blue"
            3 -> "green"
            else -> ""
        }
    }

    private data class Circle(val x: Int, val y: Int, val radius: Int, val score: Int)
    private data class Axis(val origin: Double, val pitch: Double, val count: Int) {
        fun at(index: Int) = (origin + pitch * index).roundToInt()
    }

    fun detect(width: Int, height: Int, argb: IntArray): List<Target> {
        if (width !in 64..16384 || height !in 64..16384 || argb.size < width * height) return emptyList()
        // Bound scratch space and search costs irrespective of device resolution.
        val step = max((max(width, height) + 1023) / 1024, (min(width, height) + 479) / 480)
        val w = width / step
        val h = height / step
        if (min(w, h) < 64) return emptyList()
        val luma = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = argb[step * (y * width + x)]
            luma[y * w + x] = ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        }
        return Detector(w, h, luma).locate(width, step, argb)
    }

    // Fit each axis independently. Reward agreement across many observations,
    // including gaps of several pitches, not just a single equally spaced row.
    private fun fit(values: List<Int>, radius: Int): Axis? {
        var bestScore = 0.0
        var best: Axis? = null
        val tolerance = max(2.0, radius / 4.0)
        for (anchor in values.distinct()) for (s in 20 * radius downTo 8 * radius - 2) {
            val pitch = s / 4.0
            var score = 0.0
            var seen = 0L
            var lo = 0
            var hi = 0
            for (v in values) {
                val index = ((v - anchor) / pitch).roundToInt()
                val error = abs(v - anchor - pitch * index)
                if (error > tolerance || index !in -23..23) continue
                score += 2.0 - error / tolerance
                seen = seen or (1L shl (index + 23))
                lo = min(lo, index)
                hi = max(hi, index)
            }
            if (score <= bestScore || java.lang.Long.bitCount(seen) < 3 || hi - lo >= 24) continue
            bestScore = score
            best = Axis(anchor + lo * pitch, pitch, hi - lo + 1)
        }
        return best?.takeIf { bestScore >= values.size * 1.18 }
    }

    private class Detector(val w: Int, val h: Int, val luma: IntArray) {
        private val minRadius = 6
        private val maxRadius = min(w, h) / 10
        private val votes = IntArray(w * h)
        private val offsets = Array(maxRadius + 2) { r ->
            IntArray(32) { i ->
                val angle = 2 * PI * i / 32
                (cos(angle) * r).roundToInt() + (sin(angle) * r).roundToInt() * w
            }
        }

        // Gradient-normal votes in either direction. Suppress horizontal and
        // vertical edge normals so long rules and their crossings do not vote.
        private fun seeds(): List<Circle> {
            var edges = 0
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val p = y * w + x
                val dx = luma[p + 1 - w] + 2 * luma[p + 1] + luma[p + 1 + w] -
                    luma[p - 1 - w] - 2 * luma[p - 1] - luma[p - 1 + w]
                val dy = luma[p - 1 + w] + 2 * luma[p + w] + luma[p + 1 + w] -
                    luma[p - 1 - w] - 2 * luma[p - w] - luma[p + 1 - w]
                val mag = dx * dx + dy * dy
                if (mag < 95 * 95 || min(abs(dx), abs(dy)) * 10 < max(abs(dx), abs(dy))) continue
                if (++edges > w * h / 3) return emptyList()
                val scale = 256.0 / sqrt(mag.toDouble())
                val ux = (dx * scale).roundToInt()
                val uy = (dy * scale).roundToInt()
                for (r in minRadius..maxRadius) {
                    val ax = (ux * r + 128) shr 8
                    val ay = (uy * r + 128) shr 8
                    if (x + ax in 0 until w && y + ay in 0 until h) votes[p + ay * w + ax]++
                    if (x - ax in 0 until w && y - ay in 0 until h) votes[p - ay * w - ax]++
                }
            }
            val peaks = ArrayList<Int>()
            val required = max(14, (votes.maxOrNull() ?: 0) / 3)
            for (y in minRadius until h - minRadius) for (x in minRadius until w - minRadius) {
                val p = y * w + x
                val v = votes[p]
                if (v < required || votes[p - 1] >= v || votes[p + 1] > v ||
                    votes[p - w] >= v || votes[p + w] > v) continue
                if (peaks.size >= 4096) return emptyList()
                peaks += p
            }
            peaks.sortByDescending { votes[it] }
            val circles = peaks.take(320).mapNotNull { circle(it % w, it / w, minRadius, maxRadius, false) }
            val distinct = ArrayList<Circle>()
            for (c in circles.sortedByDescending { it.score }) {
                if (distinct.none { abs(it.x - c.x) < max(it.radius, c.radius) &&
                        abs(it.y - c.y) < max(it.radius, c.radius) }) distinct += c
            }
            return distinct
        }

        // Test actual radial edges all around the centre. A thin ridge and
        // a filled disc both qualify, isolated strokes or a partial arc do not.
        private fun circle(x: Int, y: Int, low: Int, high: Int, refine: Boolean): Circle? {
            val p = x + y * w
            val limit = minOf(maxRadius, x - 1, y - 1, w - x - 2, h - y - 2, high)
            var best = 0
            var radius = 0
            val minimum = if (refine) 26 else 23
            for (r in low..limit) {
                var dark = 0
                var light = 0
                var score = 0
                var good = 0
                for (i in 0..31) {
                    val a = luma[p + offsets[r - 1][i]]
                    val b = luma[p + offsets[r][i]]
                    val c = luma[p + offsets[r + 1][i]]
                    val contrast = maxOf(a, b, c) - minOf(a, b, c)
                    if (contrast < 24) {
                        if (good + 31 - i < minimum) break
                        continue
                    }
                    good++
                    score += min(contrast, 105) + max(0, min(abs(a - b), abs(c - b)) - abs(a - c) / 2)
                    if (b - a <= -22 || c - b <= -22 || c - a <= -22) dark++
                    if (b - a >= 22 || c - b >= 22 || c - a >= 22) light++
                }
                val consistent = max(dark, light)
                if (good < minimum || consistent < 18) continue
                if (refine) score += good * 200 + consistent * 38
                if (score > best) {
                    best = score
                    radius = r
                }
            }
            return if (best > 0) Circle(x, y, radius, best) else null
        }

        fun locate(width: Int, step: Int, argb: IntArray): List<Target> {
            val candidates = seeds()
            val mode = candidates.groupingBy { it.radius }.eachCount().maxByOrNull { it.value }?.key
                ?: return emptyList()
            val support = candidates.filter { abs(it.radius - mode) <= max(1, mode / 8) }.take(80)
            if (support.size < 6) return emptyList()
            val xs = fit(support.map { it.x }, mode) ?: return emptyList()
            val ys = fit(support.map { it.y }, mode) ?: return emptyList()
            if (xs.count * ys.count > 300) return emptyList()
            val dots = Dots(mode, step, width, argb)
            val targets = ArrayList<Target>()
            val slack = (mode + 1) / 2
            val scan = max(1, mode / 12)
            for (row in 0 until ys.count) for (col in 0 until xs.count) {
                val cx = xs.at(col)
                val cy = ys.at(row)
                var best: Circle? = null
                for (y in cy - slack..cy + slack step scan) for (x in cx - slack..cx + slack step scan) {
                    if (x !in 0 until w || y !in 0 until h || votes[y * w + x] < 8) continue
                    val c = circle(x, y, mode - 1, mode * 4 / 3, true) ?: continue
                    val score = c.score - 24 * (abs(c.x - cx) + abs(c.y - cy))
                    if (best == null || score > best.score) best = c.copy(score = score)
                }
                if (best != null) {
                    val offset = max(abs(best.y - cy), abs(best.x - cx))
                    val raised = best.radius > mode * 1.13 || (best.radius > mode && offset > mode / 4)
                    targets += Target(best.x * step, best.y * step, best.radius * step, row, col,
                        if (raised) Kind.HIGHLIGHT else Kind.ICON)
                } else {
                    val dot = dots.find(cx, cy, slack, scan) ?: continue
                    targets += Target(dot.x * step, dot.y * step, dot.radius * step, row, col, Kind.MARKER)
                }
            }
            val icons = targets.filter { it.kind != Kind.MARKER }
            if (icons.size < 6 || icons.map { it.row }.distinct().size < 3 ||
                icons.map { it.column }.distinct().size < 3) return emptyList()
            return targets
        }

        // Search an otherwise empty cell only for a visible compact colour
        // boundary. Require consistent RGB change on almost the full perimeter.
        private inner class Dots(mode: Int, val step: Int, val width: Int, val argb: IntArray) {
            val low = max(2, (mode * 0.21).roundToInt())
            val high = max(3, (mode * 0.45).roundToInt())
            val ring = Array(high * 2 + 1) { r ->
                IntArray(16) { i ->
                    val angle = 2 * PI * (i + 0.5) / 16
                    (cos(angle) * r * step).roundToInt() + (sin(angle) * r * step).roundToInt() * width
                }
            }

            fun find(cx: Int, cy: Int, slack: Int, scan: Int): Circle? {
                var best: Circle? = null
                for (y in cy - slack..cy + slack step scan) for (x in cx - slack..cx + slack step scan) {
                    for (r in low..high) {
                        if (x <= 2 * r || y <= 2 * r || x + 2 * r >= w || y + 2 * r >= h) continue
                        val score = contrast((x + y * width) * step, r)
                        if (score > (best?.score ?: 0)) best = Circle(x, y, r, score)
                    }
                }
                return best
            }

            private fun contrast(mid: Int, r: Int): Int {
                val reach = max(1, r / 3)
                var red = 0
                var green = 0
                var blue = 0
                var misses = 0
                for (i in 0..15) {
                    val inside = argb[mid + ring[r - reach][i]]
                    val outside = argb[mid + ring[r + reach][i]]
                    val dr = (inside shr 16 and 255) - (outside shr 16 and 255)
                    val dg = (inside shr 8 and 255) - (outside shr 8 and 255)
                    val db = (inside and 255) - (outside and 255)
                    if (maxOf(abs(dr), abs(dg), abs(db)) < 28 && ++misses > 2) return 0
                    red += dr.coerceIn(-72, 72)
                    green += dg.coerceIn(-72, 72)
                    blue += db.coerceIn(-72, 72)
                }
                return maxOf(abs(red), abs(green), abs(blue)).takeIf { it >= 16 * 32 } ?: 0
            }
        }
    }
}
