// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlin.math.abs

/** Bind canvas numbers after sorting. A number identifies a target, never its rank in the latest OCR list. */
internal class SkydiveCanvasIds {
    private data class Surface(val pkg: String, val window: String, val width: Int, val height: Int)
    private data class Anchor(
        val id: Int, val label: String, val kind: String, val resource: String,
        val x: Int, val y: Int, val width: Int, val height: Int,
        val marker: Boolean?,
    ) {
        fun close(item: UiItem): Boolean =
            kind == item.className && abs(x - item.nx) <= (width / 3).coerceIn(3, 10) &&
                abs(y - item.ny) <= (height / 3).coerceIn(3, 10) &&
                abs(width - (item.nr - item.nl)) <= 12 && abs(height - (item.nb - item.nt)) <= 12

        // The marker and icon may have very different radii. Never move
        // the original centre or allow a switch to an unverified OCR hit box.
        fun sameCell(item: UiItem): Boolean =
            kind == item.className && resource == item.resId &&
                abs(x - item.nx) <= (maxOf(width, item.nr - item.nl) / 6).coerceIn(3, 10) &&
                abs(y - item.ny) <= (maxOf(height, item.nb - item.nt) / 6).coerceIn(3, 10)

        fun matches(item: UiItem) = label == item.label && resource == item.resId && close(item)
    }

    private class Slot(val origin: Anchor, var current: Anchor = origin)
    private class Page(val surface: Surface) {
        var previous = emptyList<Anchor>()
        val cells = HashMap<Int, Slot>()
    }

    private class Display {
        var page: Page? = null
        val issuedCells = BooleanArray(800)
    }

    private val displays = LinkedHashMap<Int, Display>()
    private var next = 1_000

    // Independent of the observation number, display lifetime and OCR list size.
    // Leave 1..160 for native/mixed trees, 200..999 for cells and six digits for frame codes.
    private fun fresh(): Int {
        val id = next
        next = when (id) {
            99_999 -> 1_000_000
            Int.MAX_VALUE -> 1_000
            else -> id + 1
        }
        return id
    }

    @Synchronized fun clear(displayId: Int) {
        // Discard all text and positions. Keep only the occupied number range
        // so a second window cannot acquire an earlier window's cell numbers.
        displays[displayId]?.page = null
    }

    /**
     * [fixed] optionally names a recognized grid location, independent of its occupant.
     * Conflicting or invalid cell numbers stay passive. Identity never grants input permission.
     */
    @Synchronized fun assign(
        read: ScreenRead, window: String, items: List<UiItem>, fixed: (UiItem) -> Int? = { null },
    ): List<UiItem> {
        val display = read.displayId
        if (display <= 0 || items.isEmpty() || !SkydiveFeedback.noNativeItems(read.items) ||
            !SkydiveFeedback.noNativeItems(items)) {
            clear(display)
            return items
        }
        val surface = Surface(read.pkg, window, read.width, read.height)
        val history = displays.remove(display) ?: Display()
        displays[display] = history
        if (displays.size > 16) displays.remove(displays.keys.first())
        val page = history.page?.takeIf { it.surface == surface } ?: Page(surface).also { history.page = it }

        val requested = items.map(fixed)
        val counts = requested.filterNotNull().groupingBy { it }.eachCount()
        fun active(item: UiItem) = item.clickable && item.enabled && !item.isPassword && !statusLabel(item.label)
        val actionable = items.map(::active)
        // Only a one-to-one match can inherit the old number. Compare with
        // the original box so incremental drift cannot walk a pin to a neighbor.
        val oldToNew = IntArray(page.previous.size)
        val newToOld = IntArray(items.size)
        val match = IntArray(items.size)
        for ((j, old) in page.previous.withIndex()) {
            for (i in items.indices) {
                if (!actionable[i] || requested[i] != null || !old.matches(items[i])) continue
                oldToNew[j]++
                newToOld[i]++
                match[i] = j
            }
        }
        val anchors = ArrayList<Anchor>()
        val assigned = items.mapIndexed { i, item ->
            val slot = requested[i]
            if (!actionable[i] || slot != null && (slot !in 200..999 || counts[slot] != 1)) {
                return@mapIndexed item.copy(id = fresh(), clickable = false, visual = null)
            }
            val marker = (item.visual as? SkydiveGridTargets.Cell)?.target?.kind?.let {
                it == SkydiveVisualGrid.Kind.MARKER
            }
            fun anchor(id: Int) = Anchor(id, item.label, item.className, item.resId, item.nx, item.ny,
                item.nr - item.nl, item.nb - item.nt, marker)
            if (slot != null) {
                val pin = page.cells.getOrPut(slot) {
                    val reserved = history.issuedCells[slot - 200]
                    history.issuedCells[slot - 200] = true
                    Slot(anchor(if (reserved) fresh() else slot))
                }
                val current = pin.current
                if (current.marker != marker) {
                    // A visual point turning into an icon (or the reverse)
                    // retires the old ID. Never let a queued tap change roles.
                    if (current.marker == null || marker == null || !pin.origin.sameCell(item) ||
                        !current.sameCell(item)) {
                        return@mapIndexed item.copy(id = fresh(), clickable = false, visual = null)
                    }
                    pin.current = anchor(fresh())
                } else if (!current.close(item) || current !== pin.origin && !pin.origin.sameCell(item)) {
                    return@mapIndexed item.copy(id = fresh(), clickable = false, visual = null)
                }
                return@mapIndexed item.copy(id = pin.current.id)
            }
            val pinned = if (newToOld[i] == 1 && oldToNew[match[i]] == 1) page.previous[match[i]] else anchor(fresh())
            anchors += pinned
            item.copy(id = pinned.id)
        }
        page.previous = anchors
        return assigned
    }

    companion object {
        private val timer = Regex("""(?:时间|用时|剩余|倒计时|时长|time|elapsed|remaining)?[:：]?\p{Nd}{1,3}[:：][0-5０-５]\p{Nd}(?:[:：][0-5０-５]\p{Nd})?(?:[.．]\p{Nd}{1,3})?""")
        private val count = Regex("""(?:第|已|共|剩余)?\p{Nd}+(?:步|次|秒|分钟|回合|局|分|小时|%|％|steps?|moves?|turns?|seconds?|minutes?)""")
        private val metric = Regex("""(?:步数|次数|回合数|得分|分数|计数|进度|steps?|moves?|turns?|score|progress)[:：]?\p{Nd}+(?:[/／]\p{Nd}+)?(?:[%％])?""")
        private val duration = Regex("""(?:用时|耗时|剩余|倒计时)?(?:\p{Nd}+小时)?(?:\p{Nd}+分(?:钟)?)?(?:\p{Nd}+秒)?""")

        fun statusLabel(text: String): Boolean {
            if (text.none { it.isDigit() }) return false
            val value = text.filterNot { it.isWhitespace() }.lowercase()
            return timer.matches(value) || count.matches(value) || metric.matches(value) || duration.matches(value)
        }
    }
}
