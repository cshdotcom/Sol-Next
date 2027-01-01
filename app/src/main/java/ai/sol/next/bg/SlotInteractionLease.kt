// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotAddress
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView

/** A call owns a display instance. An input owns a much shorter-lived viewport of that display. */
internal class DockVoiceLease<D : Any>(
    val ticket: Any,
    private val display: D,
    private val owner: MobileScreenOwner,
    private val target: SlotView,
) {
    // All access is under the pool lock.
    private var revoked = false
    fun revoke() { revoked = true }

    fun owns(candidate: Any, currentDisplay: D?, currentOwner: MobileScreenOwner?, currentEpoch: Long) =
        !revoked && ticket === candidate && display === currentDisplay && currentOwner == owner && target.controlEpoch == currentEpoch
}

/**
 * Captured before enqueue. Frame ticks and log updates are harmless. A new app, owner, task,
 * handoff or viewport invalidates a queued action even if the numeric display ID did not change.
 */
internal class SlotInputLease(
    val target: SlotView,
    private val account: String?,
    private val owner: MobileScreenOwner?,
    private val queuedAt: Long,
    private val moveToMain: Boolean = false,
) {
    @Volatile private var cancelled = false

    fun cancel() { cancelled = true }

    fun accepts(
        now: SlotView, account: String?, owner: MobileScreenOwner?, uptimeMs: Long,
    ): Boolean = !cancelled && uptimeMs - queuedAt in 0L until TIMEOUT_MS &&
        this.account == account && this.owner == owner && now.matchesTarget(target) &&
        now.backendMode == "shell_vd" && now.displayId > 0 &&
        now.isSecureProtected == target.isSecureProtected && (moveToMain || !now.isSecureProtected) &&
        now.appPkg == target.appPkg && now.inputWidth == target.inputWidth && now.inputHeight == target.inputHeight

    companion object { const val TIMEOUT_MS = 8_000L }
}

/** UI slot numbers are stable across wall reordering. Android can recycle its display IDs. */
internal object DirectedSlotAddress {
    fun resolve(slots: List<SlotView>, number: Int, address: SlotAddress, lastIssued: Int): SlotView? {
        if (number <= 0) return null
        if (address != SlotAddress.DISPLAY) {
            slots.singleOrNull { it.index == number }?.let { return it }
            // Only the historical "11号屏" form can address a large display number.
            // Never fall through to a recycled display ID or an item's grid position.
            if (address != SlotAddress.LEGACY_NUMBER ||
                number <= maxOf(lastIssued, SolMultiVirtualScreenPool.MAX_SLOTS)) return null
        }
        return slots.singleOrNull { it.displayId == number }
    }

    fun canStart(current: SlotView, selected: SlotView): Boolean =
        current.matchesTarget(selected) && current.appPkg == selected.appPkg && current.idleForNewTask()

    fun creation(lastIssued: Int, occupied: Int, number: Int): IntRange {
        val remaining = SolMultiVirtualScreenPool.MAX_SLOTS - occupied
        if (number <= lastIssued || number - lastIssued > remaining) return IntRange.EMPTY
        return (lastIssued + 1)..number
    }
}

/** A pointer packet is all-or-nothing. Never replace an invalid coordinate with a centre tap. */
internal object SlotTouchPacket {
    fun valid(ids: IntArray, xs: FloatArray, ys: FloatArray, states: IntArray, count: Int): Boolean {
        if (count !in 1..5 || count > ids.size || count > xs.size || count > ys.size || count > states.size)
            return false
        for (i in 0 until count) {
            if (ids[i] !in 0..31 || states[i] !in 0..3 || xs[i] !in 0f..1f || ys[i] !in 0f..1f) return false
        }
        return true
    }

    fun mayClaim(states: IntArray, count: Int) = (0 until count).any { states[it] == 0 }
}

/** The display FIFO records delivered contacts, not pending UI events. Guarded by the pool lock. */
internal class SlotTouchHold {
    var current: SlotView? = null
        private set

    private var active = 0

    fun reset() {
        current = null
        active = 0
    }

    // The helper treats a MOVE with an unknown ID as a DOWN. Only a previously
    // delivered DOWN can authorize a MOVE or UP. A CANCEL ends the entire stream.
    fun record(target: SlotView, ids: IntArray, states: IntArray): Boolean {
        if (states.any { it == 3 }) return consume(target)
        var previous = 0
        var next = 0
        for (index in states.indices) {
            val bit = 1 shl ids[index]
            val state = states[index]
            if (state != 0) {
                if (previous and bit != 0) return false
                previous = previous or bit
            }
            if (state != 2) {
                if (next and bit != 0) return false
                next = next or bit
            }
        }
        if (previous != active) return false
        active = next
        current = if (next == 0) null else target
        return true
    }

    fun consume(expected: SlotView?): Boolean {
        if (expected != null) {
            val held = current ?: return false
            if (held.id != expected.id || held.displayId != expected.displayId ||
                held.controlEpoch != expected.controlEpoch || held.previewEpoch != expected.previewEpoch) return false
        }
        reset()
        return true
    }
}

/** Remember the exact receipt of the first DOWN until all fingers have left the wall. */
internal class WallSlotGesture {
    private var held: SlotView? = null
    private var interrupted = false

    fun clear(release: (SlotView) -> Unit) {
        val old = held
        held = null
        interrupted = false
        if (old != null) release(old)
    }

    fun offer(
        shown: SlotView, live: SlotView?, states: IntArray,
        submit: (SlotView) -> SlotView?, release: (SlotView) -> Unit,
    ) {
        val end = states.all { it == 2 || it == 3 }
        if (!interrupted) {
            val origin = held ?: shown
            val current = live != null && live.matchesTarget(origin) && live.appPkg == origin.appPkg &&
                live.contentReady && !live.isSecureProtected && live.inputWidth == origin.inputWidth &&
                live.inputHeight == origin.inputHeight && (held != null || SlotTouchPacket.mayClaim(states, states.size))
            val receipt = if (current) submit(origin) else null
            if (receipt == null) {
                clear(release)
                interrupted = true
            } else held = receipt
        }
        // The last UP/CANCEL already went through the queue. Do not send a second release.
        if (end) {
            held = null
            interrupted = false
        }
    }
}

internal fun SlotView.canReplaceSelection(selected: SlotView): Boolean =
    matchesTarget(selected) && backendMode == selected.backendMode && taskActive == selected.taskActive &&
        appPkg == selected.appPkg && !humanTakeover && !waitingForConfirmation && !isSecureProtected &&
        !selected.waitingForConfirmation && !selected.isSecureProtected
