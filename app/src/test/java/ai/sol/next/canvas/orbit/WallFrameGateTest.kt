package ai.sol.next.canvas.orbit

import org.junit.Assert.*
import org.junit.Test

class WallFrameGateTest {
    @Test fun switchingToFocusKeepsBitmapUntilTheNewViewPaints() {
        val grid = Any()
        val focus = Any()
        val visibleGrid = WallFrameGate().attached(grid).updated(grid)
        assertTrue(visibleGrid.showTexture(true, true))
        val waiting = visibleGrid.attached(focus)
        assertFalse(waiting.showTexture(true, true))
        assertFalse(waiting.allowInput(true, true, true))
        assertSame(waiting, waiting.updated(grid))
        assertSame(waiting, waiting.detached(grid))
        assertSame(waiting, waiting.resized(grid))
        assertTrue(waiting.updated(focus).allowInput(true, true, false))
    }

    @Test fun anActiveFlagAloneIsNeverAVisibleFrame() {
        val surface = Any()
        val waiting = WallFrameGate().attached(surface)
        assertFalse(waiting.showTexture(true, true))
        val painted = waiting.updated(surface)
        assertFalse(painted.showTexture(false, true))
        assertFalse(painted.showTexture(true, false))
        assertTrue(painted.showTexture(true, true))
        assertSame(painted, painted.updated(surface))
    }

    @Test fun resizeAndReleaseRevokeTouchesUntilAnotherPaint() {
        val surface = Any()
        val painted = WallFrameGate().attached(surface).updated(surface)
        val resized = painted.resized(surface)
        assertFalse(resized.allowInput(true, true, true))
        assertTrue(resized.updated(surface).showTexture(true, true))
        val detached = painted.detached(surface)
        assertFalse(detached.updated(surface).showTexture(true, true))
        assertFalse(detached.allowInput(true, true, true))
    }

    @Test fun fallbackRejectsLateCallbacksAndOnlyEnablesARealLiveBitmap() {
        val surface = Any()
        val timedOut = WallFrameGate().attached(surface).fallback()
        assertSame(timedOut, timedOut.updated(surface))
        assertSame(timedOut, timedOut.attached(surface))
        assertSame(timedOut, timedOut.detached(surface))
        assertFalse(timedOut.allowInput(true, true, true))
        assertFalse(timedOut.allowInput(false, false, true))
        assertFalse(timedOut.allowInput(false, true, false))
        assertTrue(timedOut.allowInput(false, true, true))
        assertTrue(timedOut.allowInput(null, true, true))
    }

    @Test fun identicalButDistinctSurfaceTokensCannotClaimOwnership() {
        data class Token(val id: Int)
        val owned = Token(1)
        val other = Token(1)
        val gate = WallFrameGate().attached(owned)
        assertFalse(gate.updated(other).showTexture(true, true))
        assertTrue(gate.updated(owned).showTexture(true, true))
    }
}
