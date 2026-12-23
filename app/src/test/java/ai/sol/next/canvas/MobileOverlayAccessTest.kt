// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class MobileOverlayAccessTest {
    @Test fun unrelatedSettingsAndAccountChangesNeverResumeTheOldAction() {
        val cases = listOf(null to "a@1", "a@1" to null, "a@1" to "b@1", "a@1" to "a@2")
        for ((request, current) in cases) {
            assertEquals(OverlayReturn.DISCARD, overlayReturn(request, current, returned = true, resumed = true) {
                error("A stale return must not query or activate the overlay")
            })
        }
    }

    @Test fun settingsResultAndForegroundCanArriveInEitherOrder() {
        for ((returned, resumed) in listOf(false to false, false to true, true to false)) {
            assertEquals(OverlayReturn.WAIT, overlayReturn("a@1", "a@1", returned, resumed) {
                error("Android has not finished the handoff")
            })
        }
        assertEquals(OverlayReturn.DENIED, overlayReturn("a@1", "a@1", true, true) { false })
        assertEquals(OverlayReturn.ENABLE, overlayReturn("a@1", "a@1", true, true) { true })
    }
}
