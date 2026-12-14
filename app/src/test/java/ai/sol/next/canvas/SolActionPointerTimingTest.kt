package ai.sol.next.canvas

import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import org.junit.Assert.*
import org.junit.Test

class SolActionPointerTimingTest {
    private val stroke = SolPointerStroke(MultiTouchTrack(10,20,700,230,150,1200,listOf(
        MultiTouchPoint(10,20,150),
        MultiTouchPoint(10,20,750),
        MultiTouchPoint(700,230,1200),
    )))

    @Test fun delayedSecondFingerIsInvisibleUntilItsOwnDownTime() {
        assertEquals(150L,stroke.nextWake(0,false))
        assertEquals(0f,stroke.opacity(149,false),0f)
        assertEquals(1f,stroke.opacity(150,false),0f)
        assertEquals(0L,stroke.nextWake(150,false))
    }

    @Test fun noVsyncBetweenPressRippleAndMovementOrAfterFade() {
        assertEquals(250L,stroke.nextWake(500,false))
        assertEquals(0L,stroke.nextWake(750,false))
        assertEquals(0L,stroke.nextWake(1250,false))
        assertTrue(stroke.opacity(1500,false) in 0.01f..0.99f)
        assertEquals(Long.MAX_VALUE,stroke.nextWake(1590,false))
        assertEquals(0f,stroke.opacity(1590,false),0f)
    }

    @Test fun reducedMotionUsesOnlyDownUpAndExpiryDeadlines() {
        assertEquals(150L,stroke.nextWake(0,true))
        assertEquals(1050L,stroke.nextWake(150,true))
        assertEquals(390L,stroke.nextWake(1200,true))
        assertEquals(1f,stroke.opacity(1589,true),0f)
        assertEquals(Long.MAX_VALUE,stroke.nextWake(1590,true))
        assertTrue((0L..1600L).all { stroke.nextWake(it,true)>0L })
    }
}
