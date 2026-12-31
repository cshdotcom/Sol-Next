// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.SkydiveVisualGrid.Kind
import ai.sol.next.bg.SkydiveVisualGrid.Target
import kotlin.math.abs
import kotlin.math.roundToInt

internal interface SkydiveVisualEvidence {
    val state: String
    fun current(stateId: String?, w: Int, h: Int, luma: (Int, Int) -> Int): Boolean
}

/** Geometry only. No application identities, game rules, hidden cells or preselected moves. */
internal object SkydiveGridTargets {
    // A different icon can move while the requested cell itself is unchanged.
    // Share a bounded sample of the detected controls across all cells. Do not
    // retain the bitmap or sample unrelated animations outside these controls.
    class GridSnapshot(targets: List<Target>, luma: (Int, Int) -> Int) {
        private val samples = IntArray(targets.size * 25 * 3)

        init {
            var pos = 0
            for (t in targets) for (dy in -2..2) for (dx in -2..2) {
                val x = t.x + dx * t.radius * 3 / 8
                val y = t.y + dy * t.radius * 3 / 8
                samples[pos++] = x
                samples[pos++] = y
                samples[pos++] = luma(x, y)
            }
        }

        fun current(luma: (Int, Int) -> Int): Boolean {
            var pos = 0
            while (pos < samples.size) {
                var changed = 0
                repeat(25) {
                    val x = samples[pos++]
                    val y = samples[pos++]
                    if (abs(luma(x, y) - samples[pos++]) > 18 && ++changed >= 3) return false
                }
            }
            return true
        }
    }

    fun covers(items: List<UiItem>, nx: Int, ny: Int): Boolean = items.any {
        it.visual is Cell && nx in it.nl..it.nr && ny in it.nt..it.nb
    }

    class Cell(
        override val state: String, private val width: Int, private val height: Int,
        val target: Target, private val ink: String = "", private val glyph: String? = null,
        private val grid: GridSnapshot? = null,
        luma: (Int, Int) -> Int,
    ) : SkydiveVisualEvidence {
        // The full semantic caption and normalized coordinates remain available
        // on the item. A dense observation need only carry each fact once.
        fun shortLabel(): String = buildString {
            append("r").append(target.row + 1).append("c").append(target.column + 1)
            if (target.kind == Kind.MARKER) {
                append(" dot")
                return@buildString
            }
            append(' ').append(ink.ifEmpty { "icon" })
            if (target.kind == Kind.HIGHLIGHT) append(" enlarged")
            if (glyph != null && glyph.length == 1 && glyph[0].isLetterOrDigit()) append(" ~").append(glyph)
        }

        // Compare the interior and the rim. A stale mark easily falls between
        // global luma samples. Store only the small per-control signature.
        private fun samples(read: (Int, Int) -> Int): IntArray = IntArray(81) { index ->
            val x = (index % 9 - 4) * target.radius / 4 + target.x
            val y = (index / 9 - 4) * target.radius / 4 + target.y
            read(x.coerceIn(0, width - 1), y.coerceIn(0, height - 1))
        }
        private val patch = samples(luma)
        override fun current(stateId: String?, w: Int, h: Int, luma: (Int, Int) -> Int): Boolean {
            if (state.isBlank() || stateId != state || width != w || height != h) return false
            val live = samples(luma)
            return live.indices.all { abs(live[it] - patch[it]) <= 8 } && grid?.current(luma) != false
        }
    }

    // A canvas can draw a dialog over an otherwise valid array. Text strokes on
    // that panel can have the same apparent radius and contrast as a marker.
    // Require four coherent edges, a common interior shade and an inset panel.
    private data class Panel(val left: Int, val top: Int, val right: Int, val bottom: Int, val tone: Int)

    private fun overlay(icons: List<Target>, w: Int, h: Int, luma: (Int, Int) -> Int): Panel? {
        val half = minOf(w, h) * 9 / 20
        val x0 = icons.minOfOrNull { it.x } ?: (w / 2 - half)
        val x1 = icons.maxOfOrNull { it.x } ?: (w / 2 + half)
        val y0 = icons.minOfOrNull { it.y } ?: (h / 2 - half)
        val y1 = icons.maxOfOrNull { it.y } ?: (h / 2 + half)
        val cx = (x0 + x1) / 2
        val cy = (y0 + y1) / 2
        val dx = x1 - x0
        val dy = y1 - y0
        if (dx < 64 || dy < 64 || w < 128 || h < 128) return null
        val pad = (minOf(dx, dy) / 44).coerceIn(3, 22)
        val step = (pad / 3).coerceAtLeast(1)
        // Search inwards so rows of controls cannot hide the panel perimeter.
        fun edge(vertical: Boolean, start: Int, stop: Int, lo: Int, hi: Int, reference: Int?): Pair<Int, Int>? {
            val dir = if (stop > start) 1 else -1
            val span = if (vertical) w else h
            val samples = IntArray(17)
            var pos = start
            while (dir * (stop - pos) >= 0) {
                val at = pos
                pos += step * dir
                if (at < pad || at + pad >= span) continue
                var lighter = 0
                var darker = 0
                for (i in 0..16) {
                    val p = lo + (hi - lo) * i / 16
                    val inner = at + dir * pad
                    val outer = at - dir * pad
                    val v = if (vertical) luma(inner, p) else luma(p, inner)
                    samples[i] = v
                    val diff = v - if (vertical) luma(outer, p) else luma(p, outer)
                    if (diff >= 48) lighter++ else if (diff <= -48) darker++
                    if (i - maxOf(lighter, darker) >= 3) break
                }
                if (maxOf(lighter, darker) < 14) continue
                samples.sort()
                val tone = samples[8]
                if (samples[14] - samples[2] <= 32 && (reference == null || abs(tone - reference) <= 30))
                    return at to tone
            }
            return null
        }
        val (top, shade) = edge(false, y0, cy - dy / 11, cx - dx / 4, cx + dx / 4, null) ?: return null
        val bottom = edge(false, y1, cy + dy / 11, cx - dx / 4, cx + dx / 4, shade)?.first ?: return null
        if (bottom - top > dy * 4 / 5 || abs(top + bottom - 2 * cy) > dy / 3) return null
        val margin = (bottom - top) / 8
        val left = edge(true, x0, cx - dx / 5, top + margin, bottom - margin, shade)?.first ?: return null
        val right = edge(true, x1, cx + dx / 5, top + margin, bottom - margin, shade)?.first ?: return null
        if (right - left > dx * 97 / 100 || abs(left + right - 2 * cx) > dx / 4) return null
        return Panel(left + pad, top + pad, right - pad, bottom - pad, shade)
    }

    // An overlay is never a reason to manufacture a new control. Preserve its
    // readable captions but only offer existing OCR hits with a distinct fill.
    private fun panelItems(panel: Panel, items: List<UiItem>, w: Int, h: Int,
        luma: (Int, Int) -> Int): List<UiItem> = items.mapNotNull { item ->
        fun x(n: Int) = (n.coerceIn(0, 999) * (w - 1) / 999.0).roundToInt()
        fun y(n: Int) = (n.coerceIn(0, 999) * (h - 1) / 999.0).roundToInt()
        val left = x(item.nl)
        val right = x(item.nr)
        val top = y(item.nt)
        val bottom = y(item.nb)
        if (left < panel.left || right > panel.right || top < panel.top || bottom > panel.bottom)
            return@mapNotNull null
        var fill = 0
        if (item.clickable && right > left && bottom > top) {
            for (row in 0..6) for (col in 0..10) {
                val shade = luma(left + (right - left) * col / 10, top + (bottom - top) * row / 6)
                if (abs(shade - panel.tone) >= 36) fill++
            }
        }
        if (fill >= 40) item else item.copy(clickable = false)
    }

    fun attach(
        read: ScreenRead, items: List<UiItem>, w: Int, h: Int,
        found: List<Target>, pixels: IntArray? = null, luma: (Int, Int) -> Int,
    ): List<UiItem> {
        if (read.stateId.isEmpty() || read.displayId <= 0 || read.hasWebView ||
            read.items.isNotEmpty() || items.any { it.role != "ocr" || it.isPassword || it.visual != null } ||
            found.size > 112 || w !in 2..16384 || h !in 2..16384 || read.width <= 1 || read.height <= 1 ||
            found.any { it.row !in 0..24 || it.column !in 0..31 || it.radius < 1 ||
                it.x !in it.radius until w - it.radius || it.y !in it.radius until h - it.radius } ||
            found.distinctBy { it.row to it.column }.size != found.size) return items
        val icons = found.filter { it.kind != Kind.MARKER }
        if (icons.size < 9 || icons.distinctBy { it.row }.size < 3 || icons.distinctBy { it.column }.size < 3) {
            // At small resolutions the array detector may abstain. Never infer
            // cells from this fallback. Only restrict existing OCR actions when
            // a framed panel also encloses a multi-line prompt and controls.
            if (pixels != null && pixels.size == w * h && items.size >= 3) {
                val panel = overlay(emptyList(), w, h, luma)
                if (panel != null) {
                    val inner = panelItems(panel, items, w, h, luma)
                    if (inner.any { !it.clickable && it.label.length >= 4 } &&
                        inner.any { it.clickable }) return inner
                }
            }
            return items
        }
        // A dialog can obscure the outermost column or row. Its edges can
        // extend past the remaining icons, so also check the viewport center.
        // Both probes require a closed panel. Only existing OCR hits inside
        // its perimeter may be offered, never the controls behind it.
        val panel = overlay(icons, w, h, luma) ?: overlay(emptyList(), w, h, luma)
        if (panel != null) return panelItems(panel, items, w, h, luma)
        fun norm(coord: Int, span: Int) = (999.0 * coord / (span - 1)).roundToInt()
        fun px(coord: Int, span: Int) = (coord * (span - 1) / 999.0).roundToInt()
        val margin = icons.map { it.radius }.sorted()[icons.size / 2]
        val left = norm((icons.minOf { it.x } - margin).coerceAtLeast(0), w)
        val top = norm((icons.minOf { it.y } - margin).coerceAtLeast(0), h)
        val right = norm((icons.maxOf { it.x } + margin).coerceAtMost(w - 1), w)
        val bottom = norm((icons.maxOf { it.y } + margin).coerceAtMost(h - 1), h)
        val (inside, outside) = items.partition { it.nr >= left && it.nl <= right && it.nb >= top && it.nt <= bottom }
        // Never replace sensitive controls with a generic geometric hit area.
        if (inside.any { SkydiveFeedback.signInControl(it.label) ||
                !SkydiveActionPolicy.allowsReplay(it.label, false, false) && it.label.length > 1 }) return items
        val grid = GridSnapshot(found, luma)
        val cells = found.map { t ->
            val size = minOf(t.radius, margin).coerceAtLeast(1)
            val nl = norm(t.x - size, w)
            val nr = norm(t.x + size, w)
            val nt = norm(t.y - size, h)
            val nb = norm(t.y + size, h)
            val nx = norm(t.x, w)
            val ny = norm(t.y, h)
            val singleton = inside.singleOrNull { it.label.length == 1 && nx in it.nl..it.nr && ny in it.nt..it.nb &&
                it.nr - it.nl <= (nr - nl) * 3 / 2 }
            val ink = if (pixels == null || t.kind == Kind.MARKER) ""
                else SkydiveVisualGrid.ink(t, w, h, pixels)
            val caption = when (t.kind) {
                Kind.MARKER -> "visible dot"
                Kind.HIGHLIGHT -> "enlarged icon"
                Kind.ICON -> "icon"
            } + " row ${t.row + 1} column ${t.column + 1}" +
                (if (ink.isNotEmpty()) " ($ink symbol)" else "") +
                (singleton?.let { " (uncertain OCR: ${it.label})" } ?: "")
            val number = 200 + t.row * 32 + t.column
            UiItem(number, "ocr", caption, "", number.toString(), "VisualCell",
                px(nl, read.width), px(nt, read.height), px(nr, read.width) + 1, px(nb, read.height) + 1,
                nx, ny, nl, nt, nr, nb, clickable = true, editable = false, checkable = false, checked = false,
                scrollable = false, focused = false, isPassword = false, isWebView = false,
                visual = Cell(read.stateId, w, h, t, ink, singleton?.label, grid, luma))
        }
        return cells + outside
    }
}
