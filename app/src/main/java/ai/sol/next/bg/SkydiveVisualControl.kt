// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs

/** Locate a single square outline beside a caption. Neither its state nor consent
 * can be inferred from an outline. Pixel bounds are half-open, as in Android Rect. */
internal object SkydiveVisualControl {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int, val coveredCorner: Int = -1)

    /** Advisory only. False means unknown, and even a visible tick is not evidence of consent. */
    fun hasCheckMark(box: Box, argb: (Int, Int) -> Int): Boolean {
        val w = box.right - box.left
        val h = box.bottom - box.top
        if (box.coveredCorner != -1 || box.left < 0 || box.top < 0 ||
            w !in 14..4096 || h !in 14..4096 || abs(w - h) > minOf(w, h) / 6) return false
        // Estimate the fill from the interior, excluding the outline and any annotation.
        val pixels = IntArray(16 * 16) { i ->
            argb(box.left + (2 * (i % 16) + 5) * w / 40, box.top + (2 * (i / 16) + 5) * h / 40)
        }
        fun luma(c: Int) = ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        val base = IntArray(pixels.size) { luma(pixels[it]) }.apply { sort() }[pixels.size / 2]
        val rows = IntArray(16) { -1 }
        var total = 0
        for (x in rows.indices) {
            var sum = 0
            var count = 0
            var last = -1
            for (y in 0..15) {
                val c = pixels[y * 16 + x]
                val green = c shr 8 and 255
                val vivid = green > base + 36 && green - maxOf(c shr 16 and 255, c and 255) > 24
                if (luma(c) < base + 46 && !vivid) continue
                if (last >= 0 && y - last > 2) return false
                last = y
                sum += y
                count++
            }
            if (count > 9) return false
            total += count
            if (count > 0) rows[x] = (sum + count / 2) / count
        }
        if (total !in 18..120) return false
        // A short descending stroke should meet a longer rising stroke. Reject
        // bars, crosses, arrows and disconnected fragments in the same region.
        val start = rows.indexOfFirst { it >= 0 }
        val end = rows.indexOfLast { it >= 0 }
        if (start > 3 || end < 12 || rows[start] !in 5..11 || rows[end] !in 0..6) return false
        val low = rows.maxOrNull() ?: return false
        val joint = (rows.indexOf(low) + rows.lastIndexOf(low)) / 2
        if (joint !in 4..8 || low !in 10..15 || low - rows[start] < 2 ||
            low - rows[end] < 6 || rows[start] - rows[end] < 2) return false
        for (x in start..end) {
            val edge = if (x < joint) start else end
            val expected = low - (low - rows[edge]) * abs(x - joint) / abs(edge - joint)
            if (rows[x] < 0 || abs(rows[x] - expected) > 2) return false
        }
        return true
    }

    fun beside(width: Int, height: Int, caption: Box, luma: (Int, Int) -> Int): Box? {
        if (width !in 1..32768 || height !in 1..32768 ||
            caption.left < 0 || caption.top < 0 || caption.right > width || caption.bottom > height ||
            caption.right - caption.left < 8) return null
        val h = caption.bottom - caption.top
        if (h !in 5..minOf(512, height / 4)) return null
        // Work on two small strips at the line's scale, even for a 4K capture.
        val step = maxOf(1, h / 14)
        val line = h / step
        val minSize = maxOf(10, line * 3 / 4)
        val maxSize = minOf(line * 3, width / (5 * step), height / (4 * step))
        if (maxSize < minSize) return null
        val middle = caption.top + h / 2
        val radius = minOf(middle, height - 1 - middle, maxSize * step) / step
        if (radius * 2 < minSize + 2) return null
        var best: Box? = null
        var bestScore = 0
        for (direction in intArrayOf(-1, 1)) {
            // x=0 is just outside the text, x increases away from it.
            val anchor = if (direction == -1) caption.left - 1 else caption.right
            val space = if (direction == -1) caption.left else width - caption.right
            val columns = minOf(space / step, maxSize + line + 2)
            if (columns < minSize + 2) continue
            val pixels = IntArray(columns * (2 * radius + 1))
            for (y in -radius..radius) for (x in 0 until columns) {
                val value = luma(anchor + direction * step * x, middle + step * y)
                if (value !in 0..255) return null
                pixels[(y + radius) * columns + x] = value
            }
            for (gap in 1..line) {
                for (size in maxOf(minSize, gap * 2)..minOf(maxSize, columns - gap - 1)) {
                    // A square may align to the combined height of two text lines.
                    // Its midpoint can sit almost a line below the first caption.
                    val centerSlack = minOf(line, size / 2)
                    val first = maxOf(1, radius - size / 2 - centerSlack)
                    val last = minOf(2 * radius - size, radius - size / 2 + centerSlack)
                    for (row in first..last) {
                        val start = gap + row * columns
                        // Soft edges can span two samples on a large control.
                        val reach = if (size >= 36 && gap >= 2 && gap + size + 2 <= columns &&
                            row >= 2 && row + size <= 2 * radius - 1) 2 else 1
                        var score = outline(pixels, columns, start, size, reach, -1)
                        var corner = -1
                        if (score == 0 && size >= 18) {
                            corner = coveredCorner(pixels, columns, start, size)
                            if (corner >= 0) score = outline(pixels, columns, start, size, reach, corner)
                        }
                        if (score == 0) continue
                        val x = anchor + direction * step * gap
                        val left = if (direction == -1) x + 1 - size * step else x
                        val top = middle + step * (row - radius)
                        val side = size * step
                        val old = best
                        if (old != null) {
                            // Neighbouring fits to the same antialiased border are fine.
                            // Distinct candidates are ambiguous, regardless of contrast.
                            val tolerance = minOf(side, old.right - old.left) / 4
                            if (abs(old.left - left) > tolerance || abs(old.right - left - side) > tolerance ||
                                abs(old.top - top) > tolerance || abs(old.bottom - top - side) > tolerance) return null
                        }
                        if (score > bestScore) {
                            bestScore = score
                            // Left strips are sampled right-to-left.
                            val physical = if (direction == -1 && corner >= 0) corner xor 1 else corner
                            best = Box(left, top, left + side, top + side, physical)
                        }
                    }
                }
            }
        }
        return best
    }

    // A foreground object may cross ONE corner. Require the same high
    // contrast patch inside and beyond both edges, never just a broken border.
    // Corner bits are horizontal (1 = right) and vertical (2 = bottom).
    private fun coveredCorner(pixels: IntArray, stride: Int, start: Int, size: Int): Int {
        val center = pixels[start + size / 2 * (stride + 1)]
        val inset = size / 9
        var found = -1
        for (corner in 0..3) {
            val dx = if (corner and 1 == 0) 1 else -1
            val dy = if (corner and 2 == 0) stride else -stride
            val origin = start + (size - 1) * (maxOf(0, -dx) + maxOf(0, -dy))
            val contrast = pixels[origin + inset * (dx + dy)] - center
            if (abs(contrast) < 72) continue
            val sign = if (contrast > 0) 1 else -1
            val outsideX = pixels[origin - dx + inset * dy]
            val outsideY = pixels[origin - dy + inset * dx]
            if ((pixels[origin] - center) * sign < 72 ||
                (outsideX - center) * sign < 72 || (outsideY - center) * sign < 72) continue
            // The overlay must also stand out from the background on both
            // sides. A missing corner in a flat two-colour shape is not proof.
            val far = 2 * size / 3
            if ((outsideX - pixels[origin - dx + far * dy]) * sign < 40 ||
                (outsideY - pixels[origin - dy + far * dx]) * sign < 40) continue
            if (found != -1) return -1
            found = corner
        }
        return found
    }

    // A uniform polarity transition is required along *each* side. Sample near
    // corners too, so a disc, open bracket or isolated text stroke won't suffice.
    private fun outline(pixels: IntArray, stride: Int, start: Int, size: Int, reach: Int, corner: Int): Int {
        val last = size - 1
        var polarity = 0
        var score = 0
        var misses = 0
        for (side in 0..3) {
            val along = if (side < 2) stride else 1
            val across = if (side < 2) 1 else stride
            val inward = if (side % 2 == 0) across else -across
            val base = if (inward > 0) start else start + across * last
            var weak = false
            var straight = 0
            val clipped = corner >= 0 && (if (side < 2) corner and 1 else 2 + (corner shr 1)) == side
            val fromStart = if (side < 2) corner and 2 == 0 else corner and 1 == 0
            val first = if (clipped && fromStart) 3 else 0
            val lastSample = if (clipped && !fromStart) 4 else 7
            for (k in first..lastSample) {
                val edge = base + along * ((last * (k + 1) + 4) / 9)
                val outside = pixels[edge - inward * reach]
                val a = pixels[edge] - outside
                val b = pixels[edge + inward * reach] - outside
                val delta = if (abs(a) >= abs(b)) a else b
                if (abs(delta) < 18 || delta * polarity < 0) {
                    if (clipped || weak || ++misses > 2) return 0
                    weak = true
                } else {
                    if (polarity == 0) polarity = if (delta > 0) 1 else -1
                    if (a * polarity >= 12) straight++
                    score += minOf(64, abs(delta)) + minOf(32, abs(a))
                }
            }
            // The second pixel accommodates antialiasing. Counting it as the
            // entire border would accept the curved shoulders of small discs.
            val required = if (size < 14) 7 else if (clipped) 4 else 5
            if (straight < required) return 0
        }
        return score
    }
}
