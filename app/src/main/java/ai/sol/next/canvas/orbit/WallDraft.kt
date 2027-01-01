// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.matchesTarget
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Shared by both orientations and all submit affordances for a single virtual screen. */
internal class WallDraft(val id: String, initial: String) {
    var text by mutableStateOf(initial)
        private set
    private var revision = 0L
    private var pending: Submission? by mutableStateOf(null)
    val sending get() = pending != null
    class Submission(val target: SlotView, val text: String, val revision: Long)

    fun edit(value: String) {
        revision++
        text = value
    }

    fun begin(slot: SlotView): Submission? {
        if (sending || slot.id != id || !slot.humanTakeover || slot.displayId <= 0 || text.isBlank()) return null
        return Submission(slot, text, revision).also { pending = it }
    }

    /** A late receipt cannot consume a replacement draft, even if it has the same text. */
    fun finish(sent: Submission, delivered: Boolean, current: SlotView?): Boolean {
        if (pending !== sent) return false
        pending = null
        if (!delivered || sent.revision != revision || current?.matchesTarget(sent.target) != true) return false
        edit("")
        return true
    }
}
