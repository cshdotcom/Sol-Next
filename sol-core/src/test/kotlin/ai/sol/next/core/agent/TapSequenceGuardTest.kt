package ai.sol.next.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class TapSequenceGuardTest {
    private val frame = UiSnapshot(11, displayId = 4, pkg = "test.app", ocrSummary = "20 17 17 出牌")
    @Test fun noRepeatedInjectionWhenOnlyAnimationChanges() {
        val guard = TapSequenceGuard()
        guard.dispatched(frame)
        assertEquals(TapSequenceGuard.Action.OBSERVE, guard.beforeNextTap(frame))
        assertEquals(TapSequenceGuard.Action.OBSERVE, guard.beforeNextTap(frame.copy(snapshotId = 12, frameDHash = "ffff")))
        assertEquals(TapSequenceGuard.Action.STOP, guard.beforeNextTap(null))
    }
    @Test fun missingOrOutOfOrderFramesCannotStartASequence() {
        val guard = TapSequenceGuard()
        assertEquals(TapSequenceGuard.Action.STOP, guard.beforeNextTap(null, sequence = true))
        guard.dispatched(frame)
        val stale = frame.copy(snapshotId = 10, ocrSummary = "older")
        assertEquals(TapSequenceGuard.Action.OBSERVE, guard.beforeNextTap(stale, sequence = true))
        assertEquals(true, guard.unconfirmed(stale))
    }
    @Test fun staleOrDifferentScreenIsNotProgress() {
        val guard = TapSequenceGuard()
        guard.dispatched(frame)
        assertEquals(TapSequenceGuard.Action.OBSERVE, guard.beforeNextTap(frame.copy(ocrSummary = "changed")))
        assertEquals(TapSequenceGuard.Action.STOP, guard.beforeNextTap(frame.copy(displayId = 0)))
        assertEquals(TapSequenceGuard.Action.STOP, guard.beforeNextTap(frame.copy(pkg = "another")))
        assertEquals(TapSequenceGuard.Action.ALLOW, guard.beforeNextTap(frame.copy(snapshotId = 13, ocrSummary = "14 17 17 等待")))
        assertEquals(TapSequenceGuard.Action.ALLOW, guard.beforeNextTap(null))
    }
}
