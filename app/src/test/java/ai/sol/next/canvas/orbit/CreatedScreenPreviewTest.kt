// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CreatedScreenPreviewTest {
    private val created = SlotView("v2", 2, "虚拟屏 2", "待命", "", 12, "shell_vd", "idle", false, "")

    @Test fun previewCanStartBeforeFirstFrameWithoutOverridingLaterSelection() {
        val waiting = created.copy(contentReady = false)
        assertTrue(canOpenCreatedScreen(created, waiting, null, null))
        assertTrue(canOpenCreatedScreen(created, waiting, null, created.id))
        assertTrue(canOpenCreatedScreen(created, waiting, "v1", "v1"))
        assertFalse(canOpenCreatedScreen(created, waiting, "v1", "v3"))
    }

    @Test fun changedOrClaimedDisplaysNeverAutoOpen() {
        for (current in listOf(null, created.copy(displayId = 13), created.copy(previewEpoch = 2),
            created.copy(controlEpoch = 2), created.copy(taskActive = true),
            created.copy(humanTakeover = true), created.copy(isSecureProtected = true),
            created.copy(waitingForConfirmation = true))) {
            assertFalse(canOpenCreatedScreen(created, current, null, null))
        }
    }
}
