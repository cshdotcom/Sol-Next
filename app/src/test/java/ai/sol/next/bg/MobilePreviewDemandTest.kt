// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolVirtualDisplay.MobilePreviewDemand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePreviewDemandTest {
    @Test fun hiddenNeverRequestsInteractiveFrames() {
        assertEquals(MobilePreviewDemand.HIDDEN, MobilePreviewDemand.from(false, false))
        assertEquals(MobilePreviewDemand.HIDDEN, MobilePreviewDemand.from(false, true))
        assertEquals(MobilePreviewDemand.PREVIEW, MobilePreviewDemand.from(true, false))
        assertEquals(MobilePreviewDemand.INTERACTIVE, MobilePreviewDemand.from(true, true))
    }

    @Test fun firstMountAlwaysAppliesButAnUnchangedScreenIsNotRefreshedAgain() {
        for (before in MobilePreviewDemand.values()) {
            for (after in MobilePreviewDemand.values()) {
                assertTrue(after.needsUpdate(false, before.visible, before.interactive))
                assertEquals(before != after, after.needsUpdate(true, before.visible, before.interactive))
            }
        }
    }

    @Test fun staleFramesAlwaysRetryEvenWhenThePreviousDrainSucceeded() {
        for (attached in listOf(false, true)) {
            for (reflex in listOf(false, true)) {
                assertTrue(SolVirtualDisplay.needsSnapshotBlit(true, attached, reflex, false))
                assertTrue(SolVirtualDisplay.needsSnapshotBlit(true, attached, reflex, true))
                assertFalse(SolVirtualDisplay.needsSnapshotBlit(false, attached, reflex, true))
                // Includes no drain, a timeout, a failed reader, or no newly published frame.
                assertEquals(attached && !reflex,
                    SolVirtualDisplay.needsSnapshotBlit(false, attached, reflex, false))
            }
        }
    }
}
