// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Frame demand includes agents sampling in the background, even with no visible card. */
internal object MobileDisplayLoad {
    const val IDLE_TICK_MS = 15_000L
    const val STATIC_PROBE_MS = 5_000L
    const val HIDE_GRACE_MS = 3_000L

    fun canSleep(
        now: Long, hiddenSince: Long, lastInput: Long, launch: Long,
        frames: Boolean, interactive: Boolean, manual: Boolean, continuous: Boolean,
    ): Boolean = !frames && !interactive && !manual && !continuous &&
        hiddenSince > 0 && now - hiddenSince >= HIDE_GRACE_MS &&
        (lastInput == 0L || now - lastInput > SolVirtualDisplay.INTERACTION_LIVENESS_WINDOW_MS) &&
        (launch == 0L || now - launch > SolVirtualDisplay.COLD_LAUNCH_STAGE3_STALL_MS)

    /** A completed "open" command can leave a live app hosted on this display.
     * Never keep an empty surface alive on the strength of a stale package label. */
    fun hostsApp(
        alive: Boolean, state: SolVirtualDisplay.DisplayContentState,
        topPackage: String, ownPackage: String,
    ): Boolean = alive && state != SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY &&
        state != SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY &&
        topPackage.isNotBlank() && topPackage != ownPackage &&
        topPackage != "android" && topPackage != "com.android.systemui"

    /** On a shared power group, never extend the physical phone's screen timeout. */
    fun needsWakeLease(slowWatch: Boolean, hosted: Boolean, independentGroup: Boolean): Boolean =
        !slowWatch || hosted && independentGroup

    fun restoreOnConnect(
        previouslyAttached: Boolean, running: Boolean, manual: Boolean, focused: Boolean,
    ): Boolean = previouslyAttached && (running || manual || focused)

    fun provisioningThreads(cores: Int): Int = if (cores <= 4) 1 else 2
}

/** Serialized by the shell's power lock. A sleeping display remains owned until destroyed. */
internal class DisplayWakeLeases {
    private val owned = mutableSetOf<Int>()
    private val awake = mutableSetOf<Int>()
    val anyAwake get() = awake.isNotEmpty()
    fun add(id: Int) { owned.add(id) }
    fun isAwake(id: Int) = id in awake
    fun change(id: Int, required: Boolean): Boolean =
        id in owned && (if (required) awake.add(id) else awake.remove(id))
    fun remove(id: Int) {
        owned.remove(id)
        awake.remove(id)
    }
    fun clear() {
        owned.clear()
        awake.clear()
    }
}
