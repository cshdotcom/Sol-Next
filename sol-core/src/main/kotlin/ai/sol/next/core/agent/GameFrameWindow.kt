package ai.sol.next.core.agent

/** Monotonic frame admission for post-input evidence. Sequence notifications alone may be duplicates. */
class GameFrameWindow(
    private val displayId: Int,
    private val dispatchedAtMs: Long,
    initialEpoch: Long,
    private val timeoutMs: Long = 150L,
) {
    private var lastEpoch = initialEpoch
    fun remainingMs(nowMs: Long): Long = (timeoutMs - (nowMs - dispatchedAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)

    fun accept(display: Int, epoch: Long, capturedAtMs: Long, nowMs: Long): Boolean {
        if (display != displayId || epoch <= lastEpoch || capturedAtMs < dispatchedAtMs || capturedAtMs > nowMs) return false
        if (nowMs - dispatchedAtMs > timeoutMs) return false
        lastEpoch = epoch
        return true
    }

    companion object {
        /** Stop predictive touch continuation after a short visual gap. UP events remain permitted. */
        fun mayContinue(lastFrameAtMs: Long, nowMs: Long, horizonMs: Long = 150L): Boolean =
            lastFrameAtMs > 0L && nowMs >= lastFrameAtMs && nowMs - lastFrameAtMs <= horizonMs
    }
}
