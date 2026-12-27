// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.skydive.SkydiveLiveFrameRing

/**
 * One feed per actual display. The producer keeps only block deltas between
 * decisions, never JPEG frames, OCR text or view names. No remote work is
 * started by a frame tick. The tool response takes the newest observation.
 */
internal class VirtualScreenFeed {
    data class Frame(val epoch: Long, val atMs: Long, val grid: ByteArray?)

    private val ring = SkydiveLiveFrameRing(maxEvents = 4)
    private var scope: Any? = null
    private var until = 0L
    private var revision = 0L
    private var lastEpoch = -1L
    private var startEpoch = -1L
    private var lastActivity = 0L

    @Synchronized fun open(owner: Any, now: Long, epoch: Long, operation: Boolean = false): Long {
        if (scope != owner || now >= until || epoch < maxOf(startEpoch, lastEpoch)) {
            clear()
            scope = owner
            startEpoch = epoch
        }
        // A concurrent watch on the same display must not shorten a running batch.
        until = maxOf(until, now + if (operation) OPERATION_MS else OBSERVE_MS)
        return revision
    }

    @Synchronized fun valid(ticket: Long, now: Long) = ticket == revision && active(now)

    // Only a live operation can renew at a step boundary. Never reopen on behalf of
    // an old batch after expiry, manual takeover or a change of conversation.
    @Synchronized fun nextStep(ticket: Long, now: Long): Boolean {
        if (!valid(ticket, now)) return false
        until = now + OPERATION_MS
        return true
    }

    @Synchronized fun finish(ticket: Long, now: Long) {
        if (valid(ticket, now)) until = minOf(until, now + OBSERVE_MS)
    }

    @Synchronized fun clear() {
        if (scope != null) {
            scope = null
            until = 0L
            lastEpoch = -1L
            lastActivity = 0L
            revision++
            ring.reset()
        }
    }

    @Synchronized fun active(now: Long): Boolean {
        if (now >= until) clear()
        return scope != null
    }

    @Synchronized fun sample(now: Long, epoch: Long, grid: ByteArray?) {
        if (!active(now) || epoch <= lastEpoch || epoch < startEpoch ||
            grid == null || grid.size != SkydiveFrameGrid.GRID_SIZE) return
        val transition = ring.onFrame(epoch, now, grid, "", "")
        if (lastEpoch >= 0 && transition.changed) lastActivity = epoch
        lastEpoch = epoch
    }

    @Synchronized fun report(ticket: Long, now: Long, epoch: Long, lastFrameMs: Long, image: Boolean): String? {
        if (ticket != revision || !active(now) || epoch < startEpoch || epoch < lastEpoch) return null
        val age = if (lastFrameMs > 0 && epoch > 0) (now - lastFrameMs).coerceAtLeast(0L).toString() else "unknown"
        val history = ring.formatTemporalPromptBlock(now, epoch, "")
        return buildString {
            append("VIRTUAL_SCREEN frame=").append(epoch).append(" age_ms=").append(age)
            append(" image=").append(if (image) "attached" else "none")
            if (lastActivity > 0) append(" last_visual_change=").append(lastActivity)
            if (history.isNotEmpty()) append('\n').append(history)
        }
    }

    companion object {
        private const val OBSERVE_MS = 15_000L
        private const val OPERATION_MS = 120_000L

        // An unnamed look must not create a screen or guess among multiple displays.
        fun select(request: String, focus: String?, screens: List<Pair<String, Int>>): String? {
            val name = request.trim()
            return when {
                name.isNotEmpty() -> screens.singleOrNull { (id, index) ->
                    name.equals(id, true) || name.toIntOrNull() == index
                }?.first
                !focus.isNullOrBlank() -> screens.singleOrNull { it.first == focus }?.first
                else -> screens.singleOrNull()?.first
            }
        }
    }
}
