// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class ComputerUseObservationTest {
    private val policy = ComputerUseObservation
    private val slot = SlotView(
        "v1", 1, "Screen", "Check", "com.android.calculator2", 5, "shell_vd", "done", false, "",
        contentReady = true, previewEpoch = 4, controlEpoch = 8,
    )
    private val node = UiElement(1, "button", "Calculate", bounds = UiBounds(2, 3, 90, 100))
    private val page = UiSnapshot(
        7L, displayId = slot.displayId, mode = "background_virtual_display",
        pkg = slot.appPkg, elements = listOf(node),
    )

    @Test fun animatedReadsMustStillMatchControlTreeAndDisplay() {
        assertTrue(policy.sameUi(page, page.copy(snapshotId = 19)))
        assertFalse(policy.sameUi(page, page.copy(displayId = 0)))
        assertFalse(policy.sameUi(page, page.copy(pkg = "other")))
        assertFalse(policy.sameUi(page, page.copy(elements = listOf(node.copy(label = "new")))))
        assertFalse(policy.sameUi(page, page.copy(imeVisible = true)))
        assertEquals(59, SharedFrameStream.frameRate(60, 1010))
        assertEquals(0, SharedFrameStream.frameRate(60, 0))
    }

    @Test fun controlCentersFollowJpegDimensionsAndDoNotExposeHandles() {
        val button = node.copy(clickable = true, resourceId = "hidden", bounds = UiBounds(200, 700, 300, 800))
        assertEquals("\"Calculate\" -> (144,960)\n", policy.clickHints(listOf(button), 576, 1280))
        assertEquals("\"Calculate\" -> (320,432)\n", policy.clickHints(listOf(button), 1280, 576))
        val multiline = button.copy(label = "a\nb")
        assertEquals(1, policy.clickHints(listOf(multiline), 576, 1280).count { it == '\n' })
        assertTrue(policy.clickHints(List(800) { button }, 576, 1280).length <= 3072)
    }

    @Test fun skipUngroundedDisabledAndEditableControls() {
        val button = node.copy(clickable = true)
        val skipped = listOf(node, button.copy(enabled = false), button.copy(editable = true),
            button.copy(fromOcr = true), button.copy(bounds = UiBounds(0, 0, 0, 10)),
            button.copy(bounds = UiBounds(-1, 0, 20, 20)), button.copy(label = "", resourceId = "secret"))
        assertEquals("", policy.clickHints(skipped, 576, 1280))
    }

    @Test fun rejectsMainSyntheticProtectedBusyTakenOverAndUnconfirmedTargets() {
        assertTrue(policy.eligible(slot))
        for (blocked in listOf(
            slot.copy(displayId = 0), slot.copy(displayId = -1), slot.copy(backendMode = "worker_screen"),
            slot.copy(previewEpoch = 0), slot.copy(humanTakeover = true), slot.copy(status = "running"),
            slot.copy(status = "paused"), slot.copy(taskActive = true), slot.copy(contentReady = false),
            slot.copy(isSecureProtected = true), slot.copy(waitingForConfirmation = true),
        )) {
            assertFalse(policy.eligible(blocked))
            assertFalse(policy.sameTarget(slot, blocked))
        }
    }

    @Test fun onlyFrameProgressCanChangeDuringObservation() {
        assertTrue(policy.sameTarget(slot, slot.copy(frameVersion = slot.frameVersion + 1)))
        for (changed in listOf(
            slot.copy(previewEpoch = 5), slot.copy(controlEpoch = 9), slot.copy(index = 2),
            slot.copy(displayId = 6), slot.copy(id = "v2"), slot.copy(appPkg = "com.android.deskclock"),
            slot.copy(task = "other"), slot.copy(inputWidth = 720),
        )) assertFalse(policy.sameTarget(slot, changed))
    }

    @Test fun requiresLiveUnpausedSurfaceOwnedByAnIndependentDisplayGroup() {
        val health = SolVirtualDisplay.DisplayHealthSnapshot(true, 2, 8, false, true, slot.appPkg)
        assertTrue(policy.independent(health, slot.appPkg))
        for (bad in listOf(
            health.copy(alive = false), health.copy(displayState = 1), health.copy(displayGroupId = 0),
            health.copy(displayGroupId = -1), health.copy(pausedBySystem = true),
            health.copy(surfaceValid = false), health.copy(topPkg = ""), health.copy(topPkg = "other"),
        )) assertFalse(policy.independent(bad, slot.appPkg))
    }

    @Test fun cachedOrPreRequestProducerCannotBeReturnedAsANewFrame() {
        assertFalse(policy.fresh(6, 90, 100, 6, 101))
        assertFalse(policy.fresh(6, 90, 100, 7, 99))
        assertFalse(policy.fresh(6, 100, 100, 7, 100))
        assertTrue(policy.fresh(6, 90, 100, 7, 100))
    }

    @Test fun deniesSensitivePackagesEvenIfTheLastTaskHasFinished() {
        for (pkg in listOf("", "ai.sol.next", "com.android.systemui", "com.android.settings",
            "com.tencent.mm", "com.eg.android.AlipayGphone", "com.example.bank", "com.example.authenticator"))
            assertFalse(pkg, policy.eligible(slot.copy(appPkg = pkg)))
    }

    @Test fun checksOnlyTheExpectedDisplayAndRejectsPasswordFieldsAndPaymentOrPrivateText() {
        assertTrue(policy.safePage(slot, page))
        assertFalse(policy.safePage(slot, page.copy(displayId = 0)))
        assertFalse(policy.safePage(slot, page.copy(pkg = "com.android.settings")))
        assertFalse(policy.safePage(slot, page.copy(elements = emptyList())))
        assertFalse(policy.safePage(slot, page.copy(imeVisible = true)))
        assertFalse(policy.safePage(slot, page.copy(focusedInput = FocusedInputSnapshot(isPassword = true))))
        for (text in listOf("验证码", "Enter password", "银行卡", "13812345678", "API_KEY", "private key")) {
            assertFalse(policy.safeText(text))
            assertFalse(policy.safePage(slot, page.copy(elements = listOf(node.copy(hint = text)))))
        }
    }
}
