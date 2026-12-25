// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.AppLaunchTarget
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualAppLaunchTargetTest {
    private val idle = SlotView(
        "v1", 1, "屏幕", "待命", "", 6, "shell_vd", "idle", false, "",
        previewEpoch = 4, controlEpoch = 7,
    )
    private val tap = AppLaunchTarget(idle, fromPreview = true)

    @Test fun firstFrameCanAdvancePreviewOnlyAfterTheClickWasDispatched() {
        assertTrue(tap.accepts(idle.copy(frameVersion = 10, lastStep = "就绪"), dispatched = false))
        val loading = idle.copy(previewEpoch = 5)
        val ready = loading.copy(previewEpoch = 6, contentReady = true, frameWidth = 720)
        assertFalse(tap.accepts(loading, dispatched = false))
        assertTrue(tap.accepts(loading, dispatched = true))
        assertTrue(tap.accepts(ready, dispatched = true))
    }

    @Test fun staleActionsAndResultsAreRejectedEvenIfTheTaskTextOrDisplayNumberIsReused() {
        for (changed in listOf(
            idle.copy(id = "v2"), idle.copy(displayId = 9), idle.copy(backendMode = "worker_screen"),
            idle.copy(controlEpoch = 9), idle.copy(humanTakeover = true),
            idle.copy(task = "新任务"), idle.copy(status = "running"), idle.copy(taskActive = true),
            idle.copy(waitingForConfirmation = true), idle.copy(isSecureProtected = true),
        )) {
            assertFalse(tap.accepts(changed, dispatched = false))
            assertFalse(tap.accepts(changed.copy(previewEpoch = 6), dispatched = true))
        }
    }

    @Test fun thePreviewCannotLaunchIntoAnActiveTaskButAnExistingDirectedLaunchStillWorks() {
        val running = idle.copy(status = "running", taskActive = true)
        assertFalse(AppLaunchTarget(running, fromPreview = true).accepts(running, dispatched = false))
        val directed = AppLaunchTarget(running, fromPreview = false)
        assertTrue(directed.accepts(running.copy(previewEpoch = 5), dispatched = false))
        assertTrue(directed.accepts(running.copy(previewEpoch = 6), dispatched = true))
        assertFalse(directed.accepts(running.copy(controlEpoch = 8), dispatched = true))
    }
}
