// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlin.math.max
import kotlin.math.roundToInt

/** TOP|LEFT layout coordinates start inside the system bar and cutout fit insets. */
internal data class DockArea(val width: Int, val height: Int) {
    companion object {
        fun fitted(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int, ime: Int) =
            DockArea((width - left - right).coerceAtLeast(1),
                (height - top - max(bottom, ime)).coerceAtLeast(1))
    }
}

/** A transient resize (including the IME) must never overwrite a user-chosen anchor. */
internal class DockPlacement {
    private var right = true
    private var anchor = .36f
    private var open = false
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var armed = false
    private var maxX = 0
    private var maxY = 0
    private var displayHeight = 1
    val snappedX: Int get() = if (right) maxX else 0
    var area = DockArea(1, 1)
        private set
    var x = 0
        private set
    var y = 0
        private set
    var dragging = false
        private set

    fun layout(next: DockArea, width: Int, height: Int, expanded: Boolean, fullHeight: Int = next.height) {
        val stableHeight = fullHeight.coerceAtLeast(next.height)
        if (next != area || expanded != open || stableHeight != displayHeight) cancel()
        displayHeight = stableHeight
        area = next
        open = expanded
        maxX = (area.width - width).coerceAtLeast(0)
        maxY = (area.height - height).coerceAtLeast(0)
        if (armed) {
            // Partial transcripts and task updates can rebind the panel mid-drag.
            x = x.coerceIn(0, maxX)
            y = y.coerceIn(0, maxY)
        } else {
            x = snappedX
            y = (anchor * displayHeight - height * .5f).roundToInt().coerceIn(0, maxY)
        }
    }

    fun begin(rawX: Float, rawY: Float, visibleX: Int = x) {
        // Re-grabbing during a snap starts at the displayed pixel, not the previous release.
        x = visibleX.coerceIn(0, maxX)
        downX = rawX
        downY = rawY
        startX = x
        startY = y
        armed = true
        dragging = false
    }

    fun move(rawX: Float, rawY: Float, slop: Int): Boolean {
        if (!armed) return false
        val dx = rawX - downX
        val dy = rawY - downY
        if (!dragging && dx * dx + dy * dy <= slop.toFloat() * slop) return false
        dragging = true
        x = (startX + dx).roundToInt().coerceIn(0, maxX)
        y = (startY + dy).roundToInt().coerceIn(0, maxY)
        return true
    }

    /** TalkBack can position the overlay without synthesizing a gesture or pressing its handle. */
    fun nudge(horizontal: Int, vertical: Int): Boolean {
        if (armed || (horizontal == 0 && vertical == 0)) return false
        val targetX = when {
            horizontal < 0 -> 0
            horizontal > 0 -> maxX
            else -> snappedX
        }
        val targetY = (y + vertical.coerceIn(-1, 1) * maxOf(1, area.height / 5)).coerceIn(0, maxY)
        if (targetX == x && targetY == y) return false
        if (horizontal != 0 && maxX > 0) right = targetX == maxX
        if (targetY != y) anchor = (targetY + (area.height - maxY) * .5f) / displayHeight
        x = targetX
        y = targetY
        return true
    }

    enum class Release { IGNORE, CLICK, SNAP }

    fun release(): Release {
        if (!armed) return Release.IGNORE
        if (dragging) {
            if (maxX > 0) right = x * 2 >= maxX
            if (y != startY && maxY > 0)
                anchor = (y + (area.height - maxY) * .5f) / displayHeight
        }
        return if (cancel()) Release.SNAP else Release.CLICK
    }

    /** A second pointer or system interruption must never open, fold or commit a move. */
    fun cancel(): Boolean {
        val moved = dragging
        armed = false
        dragging = false
        return moved
    }
}
