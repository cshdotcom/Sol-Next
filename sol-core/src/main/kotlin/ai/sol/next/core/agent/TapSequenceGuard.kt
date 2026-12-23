package ai.sol.next.core.agent

/** A dispatched batch is not evidence that a card was played. Scope observations to this run. */
internal class TapSequenceGuard {
    private var pending: UiSnapshot? = null
    private var attempts = 0

    fun dispatched(frame: UiSnapshot?) {
        pending = frame
        attempts = 0
    }

    enum class Action { ALLOW, OBSERVE, STOP }

    fun beforeNextTap(frame: UiSnapshot?, sequence: Boolean = false): Action {
        if (sequence && frame == null && pending == null) return Action.STOP
        val before = pending ?: return Action.ALLOW
        if (frame != null) {
            if (before.displayId != frame.displayId || before.pkg != frame.pkg ||
                before.widthPx != frame.widthPx || before.heightPx != frame.heightPx) return Action.STOP
            if (frame.snapshotId > before.snapshotId && changed(before, frame)) {
                pending = null
                return Action.ALLOW
            }
        }
        return if (++attempts <= 2) Action.OBSERVE else Action.STOP
    }

    fun unconfirmed(frame: UiSnapshot?): Boolean {
        val before = pending ?: return false
        return frame == null || before.displayId != frame.displayId || before.pkg != frame.pkg ||
            before.widthPx != frame.widthPx || before.heightPx != frame.heightPx ||
            frame.snapshotId <= before.snapshotId || !changed(before, frame)
    }

    private fun changed(before: UiSnapshot, after: UiSnapshot): Boolean {
        if (after.activity.isNotBlank() && before.activity != after.activity) return true
        if (after.structuralHash.isNotBlank() && before.structuralHash != after.structuralHash) return true
        if (before.ocrSummary.isNotBlank() || after.ocrSummary.isNotBlank()) {
            // An animated background alone does not establish a change of turn.
            return after.ocrSummary.isNotBlank() && before.ocrSummary.trim() != after.ocrSummary.trim()
        }
        return SolGameBrainEngine.dHashHamming(before.frameDHash, after.frameDHash) >= 2
    }
}
