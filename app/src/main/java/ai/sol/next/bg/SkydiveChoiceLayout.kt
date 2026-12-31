// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlin.math.roundToInt

/** Bind motion to the original slots, never to the last (possibly drifting) frame.
 * The caller must verify a new receipt before allowing a change of geometry. */
internal class SkydiveChoiceLayout(
    private val choice: SkydiveChoice,
    private val pinned: Map<String, UiItem>,
    initial: ScreenRead,
) {
    private val width = initial.width
    private val height = initial.height
    private val slots = pinned.values.associateBy { it.resId }
    private val movable = slots.size == pinned.size && slots.keys.all { it.isNotBlank() && it.length < 40 } &&
        uniqueIds(initial) && pinned.values.all { validGeometry(it) }

    private fun uniqueIds(read: ScreenRead): Boolean =
        slots.keys.all { key -> read.items.count { it.resId == key } == 1 }

    fun accepts(read: ScreenRead, hits: Map<String, UiItem>, afterReceipt: Boolean): Boolean {
        if (read.width != width || read.height != height || hits.keys != pinned.keys ||
            hits.any { (label, hit) -> hit.label != label || !validGeometry(hit) }) return false
        if (movable && !uniqueIds(read)) return false
        for (a in hits.values) for (b in hits.values) {
            if (a !== b && a.leftPx < b.rightPx && b.leftPx < a.rightPx &&
                a.topPx < b.bottomPx && b.topPx < a.bottomPx) return false
        }
        if (choice.matchesSlots(pinned, hits)) return true
        if (!afterReceipt || !movable || hits.values.map { it.resId }.toSet() != slots.keys) return false
        val projected = hits.mapValues { (_, hit) ->
            val slot = slots.getValue(hit.resId)
            if (!slot.containsCenter(hit) || !hit.containsCenter(slot)) return false
            // Only the geometry, text and ephemeral tree numbering may vary.
            hit.copy(leftPx = slot.leftPx, topPx = slot.topPx, rightPx = slot.rightPx, bottomPx = slot.bottomPx,
                nx = slot.nx, ny = slot.ny, nl = slot.nl, nt = slot.nt, nr = slot.nr, nb = slot.nb)
        }
        return choice.matchesSlots(pinned, projected)
    }

    private fun UiItem.containsCenter(other: UiItem): Boolean =
        (other.leftPx + other.rightPx) / 2 in leftPx until rightPx &&
            (other.topPx + other.bottomPx) / 2 in topPx until bottomPx

    private fun validGeometry(item: UiItem): Boolean {
        fun axis(lo: Int, hi: Int, start: Int, end: Int, center: Int, size: Int): Boolean {
            if (size < 2 || lo < 0 || hi > size || hi - lo < 6) return false
            fun norm(v: Double) = (v * 999.0 / (size - 1)).roundToInt().coerceIn(0, 999)
            val mid = (lo + hi) * 0.5
            // Accessibility rounds the midpoint to pixels first. Shell uses half pixels.
            return norm(lo.toDouble()) == start && norm(hi.toDouble()) == end &&
                (center == norm(mid) || center == norm(mid.toInt().toDouble()))
        }
        return axis(item.leftPx, item.rightPx, item.nl, item.nr, item.nx, width) &&
            axis(item.topPx, item.bottomPx, item.nt, item.nb, item.ny, height)
    }

    companion object {
        /** Check both observations of the same card, including non-selected buttons and
         * cue text. Different cues may legitimately map to the same action. */
        fun sameCard(prior: ScreenRead, live: ScreenRead): Boolean =
            prior.items.size == live.items.size && prior.items.indices.all { i ->
                val before = prior.items[i]
                val now = live.items[i]
                before == now || before.id != now.id && before.copy(id = now.id) == now
            }
    }
}
