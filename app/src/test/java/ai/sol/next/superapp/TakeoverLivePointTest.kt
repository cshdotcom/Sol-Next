// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.os.SolOsAccessibilityService.GroundedHandleClickAttempt
import org.junit.Assert.*
import org.junit.Test

class TakeoverLivePointTest {
    private val live = GroundedHandleClickAttempt(false, "handle_coord_fallback", "Open", 42 to 88, 120 to 75)

    @Test fun liveCoordinatesAreOnlyForAnExplicitlyUnsupportedNodeAction() {
        assertTrue(live.mayUseLivePoint())
        assertTrue(live.copy(method = "ocr_handle_coord").mayUseLivePoint())
        assertFalse(live.copy(dispatched = true).mayUseLivePoint())
        for (method in listOf("stale_handle_blocked", "main_click_uncertain", "target_occluded", "unknown")) {
            assertFalse(live.copy(method = method).mayUseLivePoint())
        }
    }

    @Test fun missingStaleOrObscuredHandlesNeverReauthorizeCoordinates() {
        assertFalse(null.mayUseLivePoint())
        assertFalse(live.copy(stale = true).mayUseLivePoint())
        assertFalse(live.copy(blockedReason = "foreground changed").mayUseLivePoint())
        assertFalse(live.copy(centerPx = null).mayUseLivePoint())
        assertFalse(live.copy(centerNorm = null).mayUseLivePoint())
    }
}
