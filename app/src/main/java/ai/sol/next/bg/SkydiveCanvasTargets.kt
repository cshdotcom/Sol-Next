// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.SkydiveVisualControl.Box
import kotlin.math.abs
import kotlin.math.roundToInt

/** OCR describes text bounds, not the location or the state of an adjacent control. */
internal object SkydiveCanvasTargets {
    // Image samples live only as long as the last observation. Do not emit them to the model.
    class Binding(
        override val state: String, private val width: Int, private val height: Int,
        private val parts: List<Pair<Box, Box>>, luma: (Int, Int) -> Int,
        val markVisible: Boolean = false,
    ) : SkydiveVisualEvidence {
        private val stamps = parts.map { (caption, square) -> sample(caption, square, luma) }

        override fun current(stateId: String?, w: Int, h: Int, luma: (Int, Int) -> Int): Boolean {
            if (stateId != state || width != w || height != h) return false
            return parts.isNotEmpty() && parts.indices.all { i ->
                val (caption, square) = parts[i]
                if (SkydiveVisualControl.beside(w, h, caption, luma) != square) return false
                val now = sample(caption, square, luma)
                unchanged(square, stamps[i], now)
            }
        }
    }

    // Both frames independently proved the exact same four edges and occluded
    // corner. Permit animation only on its high-contrast patch and antialiasing
    // fringe. Text, centre, and every other pixel retain the strict comparison.
    private fun unchanged(square: Box, old: IntArray, now: IntArray): Boolean {
        val side = square.right - square.left
        val stride = maxOf(1, side / 32)
        val n = (side + stride - 1) / stride
        val corner = square.coveredCorner
        val centre = (n / 2) * (n + 1)
        if (corner < 0) return now.indices.all { abs(now[it] - old[it]) <= 8 }
        val dx = if (corner and 1 == 0) 1 else -1
        val dy = if (corner and 2 == 0) n else -n
        val origin = (n - 1) * (maxOf(0, -dx) + maxOf(0, -dy))
        val extent = (n - 1) / 2
        fun connected(values: IntArray): BooleanArray {
            val mask = BooleanArray(n * n)
            val sign = if (values[origin] > values[centre]) 1 else -1
            for (y in 0 until extent) for (x in 0 until extent) {
                val p = origin + y * dy + x * dx
                mask[p] = (values[p] - values[centre]) * sign >= 72 &&
                    (p == origin || (x > 0 && mask[p - dx]) || (y > 0 && mask[p - dy]))
            }
            return mask
        }
        val before = connected(old)
        val after = connected(now)
        val reach = maxOf(1, n / 20)
        return now.indices.all { index ->
            if (abs(now[index] - old[index]) <= 8) return@all true
            if (index >= n * n) return false
            val x = index % n
            val y = index / n
            if ((if (corner and 1 == 0) x else n - 1 - x) >= (n - 1) / 2 ||
                (if (corner and 2 == 0) y else n - 1 - y) >= (n - 1) / 2) return false
            for (dy in maxOf(0, y - reach)..minOf(n - 1, y + reach)) {
                for (dx in maxOf(0, x - reach)..minOf(n - 1, x + reach)) {
                    val p = dy * n + dx
                    if (before[p] || after[p]) return@all true
                }
            }
            false
        }
    }

    private fun sample(caption: Box, square: Box, luma: (Int, Int) -> Int): IntArray {
        // Check the entire small interior and samples across the associated text line.
        val stride = maxOf(1, (square.right - square.left) / 32)
        val columns = (square.right - square.left + stride - 1) / stride
        val rows = (square.bottom - square.top + stride - 1) / stride
        val n = columns * rows
        return IntArray(n + 128) { index ->
            if (index < n) luma(square.left + index % columns * stride, square.top + index / columns * stride)
            else luma(caption.left + index % 32 * (caption.right - caption.left) / 32,
                caption.top + ((index - n) / 32 * 2 + 1) * (caption.bottom - caption.top) / 8)
        }
    }

    private class Candidate(val line: UiItem, val caption: Box, val square: Box) {
        fun overlaps(other: Candidate) = square.left < other.square.right && square.right > other.square.left &&
            square.top < other.square.bottom && square.bottom > other.square.top

        // A single control centred on a wrapped caption can be found independently
        // from both lines. Require nearly identical edges, a shared text margin,
        // and the same control straddling their seam. Never merge distinct rows.
        fun wrapsTo(other: Candidate): Boolean {
            val next = other.caption
            val side = square.right - square.left
            val tolerance = maxOf(1, minOf(side, other.square.right - other.square.left) / 10)
            val h = minOf(caption.bottom - caption.top, next.bottom - next.top)
            if (square.coveredCorner != other.square.coveredCorner || next.top <= caption.top ||
                abs(next.top - caption.bottom) > h / 2 ||
                abs(square.top + square.bottom - caption.bottom - next.top) > h ||
                minOf(caption.right - caption.left, next.right - next.left) < side * 2) return false
            val left = square.right <= caption.left
            if (left != (other.square.right <= next.left)) return false
            val margin = if (left) caption.left - next.left else caption.right - next.right
            return abs(margin) <= h / 2 && abs(square.left - other.square.left) <= tolerance &&
                abs(square.right - other.square.right) <= tolerance && abs(square.top - other.square.top) <= tolerance &&
                abs(square.bottom - other.square.bottom) <= tolerance
        }
    }

    private fun overlapsCaption(item: UiItem, line: UiItem): Boolean {
        val overlap = minOf(item.nr, line.nr) - maxOf(item.nl, line.nl)
        val height = minOf(item.nb, line.nb) - maxOf(item.nt, line.nt)
        return overlap > 0 && height > 0 && overlap * 4 >= 3 * (item.nr - item.nl) &&
            height * 2 >= minOf(item.nb - item.nt, line.nb - line.nt)
    }

    private val joined = Regex("""[(（]?([^()（）]+)[)）][\s　]*[(（]([^()（）]+)[)）]?""")

    // OCR can return a single row in addition to two separate button boxes.
    // Only suppress a redundant copy, never derive a target by splitting text.
    // An extra word, a third hit, or overlapping alternatives are ambiguous.
    private fun repeatedRow(line: UiItem, items: List<UiItem>): Boolean {
        val pair = joined.matchEntire(line.label.trim()) ?: return false
        val words = pair.groupValues.drop(1).map(String::trim)
        if (words[0].isEmpty() || words[1].isEmpty() || words[0] == words[1]) return false
        val hits = items.filter { it.role == "ocr" && it.clickable && overlapsCaption(it, line) }
            .distinctBy { Triple(it.label, it.nx, it.ny) }.sortedBy { it.nx }
        if (hits.size != 2 || hits[0].nr >= hits[1].nl) return false
        return hits.withIndex().all { (i, hit) ->
            hit.enabled && hit.visual == null && !hit.isPassword && !hit.editable && !hit.isWebView &&
                hit.nl < hit.nr && hit.nt < hit.nb && hit.nx in line.nl..line.nr &&
                hit.ny in line.nt..line.nb && line.ny in hit.nt..hit.nb &&
                SkydiveFeedback.optionText(hit) == words[i]
        }
    }

    fun attach(
        items: List<UiItem>, state: String, w: Int, h: Int, displayWidth: Int, displayHeight: Int,
        luma: (Int, Int) -> Int,
    ): List<UiItem> = attachImage(items, state, w, h, displayWidth, displayHeight, null, luma)

    fun attachImage(
        items: List<UiItem>, state: String, w: Int, h: Int, displayWidth: Int, displayHeight: Int,
        argb: ((Int, Int) -> Int)?, luma: (Int, Int) -> Int,
    ): List<UiItem> {
        val captions = items.filter { it.role == "ocr" && !it.clickable && !it.isPassword && !repeatedRow(it, items) }
        if (captions.isEmpty()) return items
        // OCR can return overlapping line and word boxes. A word cut out of a passive
        // line is not a second, independently verified tap target.
        val result = items.filterNot { item ->
            item.role == "ocr" && item.clickable && captions.any { overlapsCaption(item, it) }
        }.toMutableList()
        if (state.isBlank() || !SkydiveFeedback.noNativeItems(items) ||
            w !in 64..32768 || h !in 64..32768 || displayWidth <= 1 || displayHeight <= 1) return result
        fun pixel(n: Int, span: Int) = (n * (span - 1) / 999.0).roundToInt().coerceIn(0, span - 1)
        fun norm(p: Int, span: Int) = (999.0 * p / (span - 1)).roundToInt().coerceIn(0, 999)
        var id = items.maxOf { it.id } + 1
        val proposed = ArrayList<Candidate>()
        for (line in captions.filterNot {
            SkydiveCanvasIds.statusLabel(it.label) || SkydiveFeedback.cornerFragment(it.label, it.nl, it.nt, it.nr, it.nb)
        }.take(6)) {
            val box = Box(pixel(line.nl, w), pixel(line.nt, h), pixel(line.nr, w) + 1, pixel(line.nb, h) + 1)
            val hit = SkydiveVisualControl.beside(w, h, box, luma) ?: continue
            proposed += Candidate(line, box, hit)
        }
        for (candidate in proposed) {
            val others = proposed.filter { it !== candidate && it.overlaps(candidate) }
            if (others.size > 1) continue
            val next = others.singleOrNull()
            if (next != null && (!candidate.wrapsTo(next) ||
                    proposed.any { it !== candidate && it !== next && it.overlaps(next) })) continue
            val group = listOfNotNull(candidate, next)
            val hit = candidate.square
            val nl = norm(hit.left, w)
            val nr = norm(hit.right - 1, w)
            val nt = norm(hit.top, h)
            val nb = norm(hit.bottom - 1, h)
            if (result.any { nl < it.nr && nr > it.nl && nt < it.nb && nb > it.nt }) continue
            result += candidate.line.copy(id = id++, className = "VisualSquare", clickable = true,
                label = group.joinToString(" ") { it.line.label },
                leftPx = pixel(nl, displayWidth), rightPx = pixel(nr, displayWidth) + 1,
                topPx = pixel(nt, displayHeight), bottomPx = pixel(nb, displayHeight) + 1,
                nl = nl, nt = nt, nr = nr, nb = nb, nx = (nl + nr) / 2, ny = (nt + nb) / 2,
                visual = Binding(state, w, h, group.map { it.caption to it.square }, luma,
                    argb != null && group.all { SkydiveVisualControl.hasCheckMark(it.square, argb) }))
        }
        return result
    }
}
