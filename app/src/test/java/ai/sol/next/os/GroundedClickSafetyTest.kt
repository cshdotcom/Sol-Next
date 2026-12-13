package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class GroundedClickSafetyTest {
    @Test fun rejectsCoordinatesRatherThanMovingThemToAnEdge() {
        assertTrue(GroundedClickSafety.validPoint(null,null))
        assertTrue(GroundedClickSafety.validPoint(0,999))
        assertFalse(GroundedClickSafety.validPoint(-1,10))
        assertFalse(GroundedClickSafety.validPoint(2,1000))
        assertFalse(GroundedClickSafety.validPoint(20,null))
    }

    @Test fun sameResourceIdCannotMaskRecycledContentOrAnotherWindow() {
        assertFalse(GroundedClickSafety.sameIdentity("Alpha","Beta","row","row",false,"TextView","TextView"))
        assertFalse(GroundedClickSafety.sameIdentity("OK","OK","old","new",false,"Button","Button"))
        assertTrue(GroundedClickSafety.sameIdentity("a","ab","box","box",true,"EditText","EditText"))
        assertFalse(GroundedClickSafety.sameWindow("one","two",5,5))
        assertFalse(GroundedClickSafety.sameWindow("one","one",5,8))
        assertTrue(GroundedClickSafety.sameWindow("one","one",5,5))
    }

    @Test fun unobservedOrIdenticalStateDoesNotCountAsConfirmation() {
        assertFalse(GroundedClickSafety.changed("",""))
        assertFalse(GroundedClickSafety.changed("x",""))
        assertFalse(GroundedClickSafety.changed("x","x"))
        assertFalse(GroundedClickSafety.changed("app|empty","active"))
        assertTrue(GroundedClickSafety.changed("before","after"))
    }
}
