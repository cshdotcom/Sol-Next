// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView

/** Selection and navigation must respect a change of worker, even on a reused display. */
internal fun DockScreen.owns(slot: SlotView) =
    matches(slot) && revision == slot.controlEpoch && manual == slot.humanTakeover

internal fun DockScreen.afterTakeover(slot: SlotView): DockScreen? {
    if (!active || manual || !matches(slot) || !slot.humanTakeover ||
        slot.status != "human_takeover" || slot.controlEpoch != revision + 1) return null
    return dockScreens(listOf(slot)).singleOrNull()
}

/** Never carry editor contents or the cursor from a chat into a different worker. */
internal class DockDrafts {
    private data class Owner(val key: String, val display: Int, val revision: Long)
    private fun DockScreen.owner() = Owner(key, display, revision)
    private var current: Owner? = null
    private data class Saved(val text: String, val version: Any)
    private val values = mutableMapOf<Owner?, Saved>()
    var version: Any = Any()
        private set

    fun edited() { version = Any() }

    /** A late receipt consumes only the exact submitted draft, including when folded. */
    fun delivered(sent: Any): Boolean {
        if (sent === version) return true
        values.entries.removeAll { it.value.version === sent }
        return false
    }

    fun switch(screen: DockScreen?, visible: List<DockScreen>, read: () -> String): String? {
        val next = screen?.owner()
        values.keys.removeAll { key -> key != null && visible.none { it.owner() == key } }
        if (next == current) return null
        val old = current
        if (old == null || visible.any { it.owner() == old }) {
            val text = read()
            if (text.isNotEmpty()) values[old] = Saved(text, version) else values.remove(old)
        }
        current = next
        val saved = values.remove(next)
        version = saved?.version ?: Any()
        return saved?.text.orEmpty()
    }

    fun reset() { current = null; values.clear(); edited() }
}

/** A press belongs to the controls as displayed on DOWN, not to a recycled button. */
internal fun DockState.sameControls(next: DockState): Boolean {
    fun same(a: DockScreen?, b: DockScreen?) =
        if (a == null || b == null) a == b
        else a.sameTarget(b) && a.guidance == b.guidance && a.active == b.active &&
            a.shielded == b.shielded && a.waiting == b.waiting
    return open == next.open && grid == next.grid && confirm == next.confirm &&
        control == next.control && freefall == next.freefall && sharing == next.sharing &&
        working == next.working && voiceActive == next.voiceActive && speaking == next.speaking &&
        liveVoice.active == next.liveVoice.active && liveVoice.muted == next.liveVoice.muted &&
        same(monitor, next.monitor) && same(tracked, next.tracked) &&
        same(liveVoice.target, next.liveVoice.target)
}

internal fun DockState.guideFromEditor(): DockScreen? =
    currentMonitor()?.takeIf { it.active && it.guidance && !it.manual && !it.waiting &&
        !it.shielded && !voiceActive && !speaking }

internal val DockState.canSubmitEditor: Boolean
    get() = open && (if (grid) guideFromEditor() != null else canSubmitFromKeyboard && monitor == null)

/** Compare the complete set of window attributes that this controller mutates. */
internal data class DockLayout(val x: Int, val y: Int, val width: Int, val height: Int, val flags: Int)
