package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveSharedUpdateTest {
    private val capture = SharedScreen("ready", null, 32, 32, 7L, 32, 32, 32, 32, emptyMap(), 100L, 123L, "")
    private val idle = SolMultiVirtualScreenPool.SlotView(
        "v1", 1, "Screen", "Check", "com.android.calculator2", 5, "shell_vd", "idle", false, "",
        contentReady = true, previewEpoch = 4, controlEpoch = 8,
    )

    @Test fun passiveMirrorNeverAuthorizesTheExclusiveCapturePath() {
        val handoff = idle.copy(humanTakeover = true, controlEpoch = 9, status = "human_takeover")
        assertTrue(idle.matchesSharedRead(idle, mirror = true, workerIdle = true))
        assertFalse(idle.matchesSharedRead(idle, mirror = false, workerIdle = true))
        assertFalse(idle.matchesSharedRead(idle, mirror = true, workerIdle = false))
        assertTrue(handoff.matchesSharedRead(handoff, mirror = false, workerIdle = true))
        assertFalse(handoff.matchesSharedRead(handoff, mirror = true, workerIdle = true))
        assertFalse(handoff.matchesSharedRead(idle, mirror = true, workerIdle = true))
        assertFalse(idle.matchesSharedRead(handoff, mirror = false, workerIdle = true))
    }

    @Test fun mirrorOnlyFollowsFrameProgressForTheExactIdleTarget() {
        assertTrue(idle.copy(frameVersion = 10).matchesSharedRead(idle, mirror = true, workerIdle = true))
        for (changed in listOf(
            idle.copy(id = "v2"), idle.copy(index = 2), idle.copy(appPkg = "other.app"),
            idle.copy(displayId = 7), idle.copy(previewEpoch = 5), idle.copy(controlEpoch = 9),
            idle.copy(status = "running"), idle.copy(task = "new"), idle.copy(taskActive = true),
            idle.copy(humanTakeover = true), idle.copy(waitingForConfirmation = true),
            idle.copy(isSecureProtected = true), idle.copy(contentReady = false),
            idle.copy(inputWidth = 721), idle.copy(frameHeight = 1700), idle.copy(backendMode = "worker_screen"),
        )) assertFalse(changed.matchesSharedRead(idle, mirror = true, workerIdle = true))
        for (invalid in listOf(
            idle.copy(displayId = 0), idle.copy(previewEpoch = 0), idle.copy(status = "running"),
            idle.copy(isSecureProtected = true), idle.copy(appPkg = "com.android.settings"),
            idle.copy(appPkg = "ai.sol.next.aurora"),
        )) assertFalse(invalid.matchesSharedRead(invalid, mirror = true, workerIdle = true))
    }

    @Test fun textUpdatePreservesWatchBaselineAndFrameTime() {
        assertEquals(SharedUpdate("ready", null, 32, 32, 7L, 100L, 123L), capture.passiveUpdate(false))
    }

    @Test fun imageNeedsExplicitRequestAndMatchingCapture() {
        val image = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        assertNull(capture.copy(jpeg = image).passiveUpdate(true))
        val pixels = IntArray(32 * 32)
        val visual = capture.copy(passiveArgb = pixels)
        assertNull(visual.passiveUpdate(false))
        assertNull(capture.passiveUpdate(true))
        assertSame(pixels, visual.passiveUpdate(true)?.argb)
        assertNull(visual.copy(width = 31).passiveUpdate(true))
        assertNull(visual.copy(width = 1024, height = 1).passiveUpdate(true))
        assertNull(visual.copy(jpeg = image).passiveUpdate(true))
    }

    @Test fun actionHintsCannotEnterPassiveDelivery() {
        assertNull(capture.copy(clickHints = "ready -> (4,7)").passiveUpdate(false))
    }
}
