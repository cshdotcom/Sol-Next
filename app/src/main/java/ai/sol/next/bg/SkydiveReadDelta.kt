// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import java.lang.ref.WeakReference

/** Prevent cross-display lookups even when two chats read concurrently. Never keep another copy of a page or return old text. */
internal class SkydiveReadDelta {
    private class Base(
        val feed: WeakReference<VirtualScreenFeed>, val ticket: Long, val slot: String,
        val window: String, val displayId: Int, val pkg: String, val width: Int, val height: Int,
        val state: String, val items: WeakReference<List<UiItem>>,
    )
    private val bases = java.util.WeakHashMap<VirtualScreenFeed, Base>()

    @Synchronized fun render(
        slot: String, feed: VirtualScreenFeed, ticket: Long, window: String, read: ScreenRead,
        previousState: String?, previousItems: List<UiItem>?, from: String,
    ): String {
        val old = bases.remove(feed)
        val full = read.formattedTree
        val rows = read.items
        if (slot.isBlank() || window.isBlank() || read.displayId <= 0 || read.pkg.isBlank() ||
            read.stateId.isBlank() || read.width <= 0 || read.height <= 0 || read.sparse ||
            read.hasWebView || read.hasCanvasSurface || full.length < 768 || rows.size !in 16..120 ||
            rows.any { it.isWebView || it.role == "ocr" || it.isPassword || it.editable || it.id <= 0 } ||
            rows.map { it.id }.toSet().size != rows.size || SkydiveVirtualCore.detectDismissibleOverlay(rows) != null
        ) return full

        bases[feed] = Base(WeakReference(feed), ticket, slot, window, read.displayId, read.pkg, read.width,
            read.height, read.stateId, WeakReference(rows))
        if (from.isBlank() || old == null || previousItems == null || from != previousState ||
            from != old.state || from == read.stateId || old.items.get() !== previousItems ||
            old.feed.get() !== feed || old.ticket != ticket || old.slot != slot || old.window != window ||
            old.displayId != read.displayId || old.pkg != read.pkg || old.width != read.width ||
            old.height != read.height || rows.size != previousItems.size
        ) return full

        val changes = mutableListOf<Int>()
        for (i in rows.indices) {
            val before = previousItems[i]
            val now = rows[i]
            if (before == now) continue
            // A title switch, reordered list, changed control, or moved target needs a full read.
            if (now.ny !in 150..860 || now.role != "txt" || now.clickable || now.checkable ||
                now.scrollable || now.focused || now.label.isBlank() || before.label.isBlank() ||
                before.copy(label = now.label) != now || previousItems.any { it.label == now.label } ||
                changes.size >= 6
            ) return full
            changes += i
        }
        val delta = buildString {
            appendLine("UI delta from=$from state=${read.stateId} changed=${changes.size}. Omitted rows unchanged. Omit delta_from for full read_screen.")
            for ((i, item) in rows.withIndex()) {
                val changed = i in changes
                if (changed || i == 0 || i == rows.lastIndex || i - 1 in changes || i + 1 in changes) {
                    append(if (changed) "changed " else "anchor ")
                    appendLine(SkydiveVirtualCore.formatItemLineStatic(item))
                }
            }
        }
        return if (delta.length * 2 <= full.length) delta else full
    }
}
