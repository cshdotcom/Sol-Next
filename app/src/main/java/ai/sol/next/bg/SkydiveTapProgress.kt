// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/**
 * A short negative cache, never authorization to send input. All calls run under
 * the owning conversation's command lock. A feed belongs to one physical display instance, and
 * its ticket changes on takeover, conversation switch, expiry or frame reset.
 */
internal class SkydiveTapProgress {
    private val feeds = java.util.WeakHashMap<VirtualScreenFeed, Session>()

    @Synchronized fun session(feed: VirtualScreenFeed, ticket: Long): Session =
        feeds[feed]?.takeIf { it.ticket == ticket } ?: Session(ticket).also { feeds[feed] = it }

    // No screenshots, labels, messages or references back to the feed survive a call.
    internal data class Key(
        val display: Int, val pkg: String, val window: String,
        val width: Int, val height: Int, val target: Int, val page: Int, val visual: Long,
    )

    internal class Session(val ticket: Long) {
        private var quiet: Key? = null
        private var quietAt = 0L
        private var count = 0
        private var pending: Key? = null
        private var sentAt = 0L

        fun resetTaps() {
            quiet = null
            count = 0
        }

        fun blocksTap(key: Key?, now: Long): Boolean {
            if (key == null || key != quiet || now - quietAt !in 0L until 8_000L) resetTaps()
            return count >= 2
        }

        fun record(key: Key?, result: SkydiveActionOutcome, now: Long) {
            if (key == null || result.changed || result.mode !in QUIET_RESULTS) return resetTaps()
            if (key != quiet || now - quietAt !in 0L until 8_000L) count = 0
            quiet = key
            quietAt = now
            count++
        }

        // A delayed or lost acknowledgement is not permission to repeat a send.
        fun blocksSend(key: Key, now: Long): Boolean =
            key == pending && now - sentAt in 0L until 15_000L

        fun dispatched(key: Key, now: Long) {
            resetTaps()
            pending = key
            sentAt = now
        }

        fun observed(update: SkydiveFeedback.Update) {
            if (update == SkydiveFeedback.Update.VISIBLE || update == SkydiveFeedback.Update.FAILED) pending = null
        }
    }

    companion object {
        private val QUIET_RESULTS = setOf("tap_dispatched", "no_ui_change")

        fun tapKey(screen: ScreenRead, window: String, hits: List<UiItem>, visual: Long): Key? {
            if (screen.pkg.isBlank() || screen.hasCanvasSurface || screen.hasWebView || screen.sparse) return null
            val item = hits.singleOrNull { it.clickable } ?: return null
            if (!item.enabled || item.editable || item.isPassword || item.checkable || item.scrollable ||
                item.role == "ocr" || item.label.isBlank() || SkydiveFeedback.sendControl(item) ||
                !SkydiveActionPolicy.allowsReplay(item.label, false, false)) return null
            // Preserve digits and content: counters, row text and progress are real changes.
            return Key(screen.displayId, screen.pkg, window, screen.width, screen.height,
                item.hashCode(), screen.items.hashCode(), visual)
        }

        fun sendKey(screen: ScreenRead, window: String): Key {
            var draft = 1
            for (item in screen.items) {
                if (item.editable && !item.isPassword) {
                    draft = 31 * draft + item.resId.hashCode()
                    draft = 31 * draft + item.label.hashCode()
                }
            }
            // The keyboard, cursor or button can move while the same send is in flight.
            return Key(screen.displayId, screen.pkg, window, screen.width, screen.height, 0, draft, 0L)
        }
    }
}
