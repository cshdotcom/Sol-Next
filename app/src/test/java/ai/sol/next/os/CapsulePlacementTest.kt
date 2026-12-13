package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class CapsulePlacementTest {
    private val safe=CapsulePlacement.Box(10,20,990,1800)
    private val current=CapsulePlacement.Box(10,20,110,100)
    private fun choose(obstacles:List<CapsulePlacement.Box>,now:Long=10000,manual:Long=0,moved:Long=0,display:Int=0)=
        CapsulePlacement.choose(safe,current,obstacles,now,manual,moved,display)
    @Test fun unobstructedPositionDoesNotFollowChangingTargets() {
        assertEquals(current,choose(listOf(CapsulePlacement.Box(400,400,600,600))))
    }
    @Test fun obstructionSelectsAnUncoveredCorner() {
        val next=choose(listOf(current))
        assertNotEquals(current,next);assertEquals(0L,next.overlap(current))
        assertTrue(next.left==safe.left || next.right==safe.right)
        assertTrue(next.top==safe.top || next.bottom==safe.bottom)
    }
    @Test fun manualPlacementAndCooldownPreventOscillation() {
        assertEquals(current,choose(listOf(current),manual=20000))
        assertEquals(current,choose(listOf(current),moved=9000))
    }
    @Test fun virtualDisplayTargetsNeverMovePhoneOverlay() { assertEquals(current,choose(listOf(current),display=3)) }
    @Test fun noClearerCornerDoesNotCauseAimlessMovement() { assertEquals(current,choose(listOf(safe))) }
    @Test fun keyboardAndNavigationBoundsClampEvenAfterManualPlacement() {
        val low=CapsulePlacement.Box(10,1700,110,1780)
        val aboveKeyboard=CapsulePlacement.Box(10,20,990,1000)
        val next=CapsulePlacement.choose(aboveKeyboard,low,emptyList(),10000,20000,9000)
        assertEquals(1000,next.bottom);assertEquals(low.width,next.width)
    }
    @Test fun stateLabelsDistinguishCancelledWaitingAndIncomplete() {
        assertEquals("Cancelled",CapsulePlacement.status("cancelled","en"))
        assertEquals("等待答复",CapsulePlacement.status("waiting_input","zh"))
        assertEquals("Не завершено",CapsulePlacement.status("incomplete","ru"))
    }
}
