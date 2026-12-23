// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SlotDisplayBindingTest {
    private data class Display(val id: Int)

    @Test fun liveSiblingAndInFlightLaunchTakePrecedenceOverCachedLabels() {
        assertTrue(SlotLaunchPolicy.occupied("app", "", "app", "old"))
        assertTrue(SlotLaunchPolicy.occupied("app", "app", "old", ""))
        assertTrue(SlotLaunchPolicy.occupied("app", "", "", "app"))
        assertFalse(SlotLaunchPolicy.occupied("app", "", "other", "app"))
        assertFalse(SlotLaunchPolicy.occupied("app", "other", "", ""))
    }

    @Test fun openingNeedsAVisibleFrameAndTheRightDisplayAndPackage() {
        assertTrue(SlotLaunchPolicy.confirmed("app", "app", true, true))
        assertFalse(SlotLaunchPolicy.confirmed("app", "picker", true, true))
        assertFalse(SlotLaunchPolicy.confirmed("app", "app", false, true))
        assertFalse(SlotLaunchPolicy.confirmed("app", "app", true, false))
        assertFalse(SlotLaunchPolicy.confirmed("", "", true, true))
    }

    @Test fun windowEventIsOptionalOnlyForAnAlreadyForegroundFreshVisibleWindow() {
        fun reuse(foreground: Boolean = true, active: Boolean = true, secure: Boolean = false, stamp: Long = 900L) =
            SlotLaunchPolicy.canSkipWindowEvent(foreground, active, secure, stamp, now = 1000L, maxAgeMs = 100L)
        assertTrue(reuse())
        assertFalse(reuse(foreground = false))
        assertFalse(reuse(active = false))
        assertFalse(reuse(secure = true))
        assertFalse(reuse(stamp = 899L))
        assertFalse(reuse(stamp = 0L))
        assertFalse(reuse(stamp = 1001L))
    }

    @Test fun splashCannotAutomaticallyAcceptOrDismissConsentAndSetup() {
        for (label in listOf("仅在使用中允许", "使用应用时允许", "While using the app", "允许", "以后再说",
            "暂不更新", "Skip", "跳过", "跳过 3s", "跳过广告并同意")) {
            assertFalse(label, SlotLaunchPolicy.isExplicitAdDismiss(label))
        }
        for (label in listOf("关闭广告", "跳过广告", "Skip Ad", "Skip Ad 5s")) {
            assertTrue(label, SlotLaunchPolicy.isExplicitAdDismiss(label))
        }
    }

    @Test fun migratedDisplayRequiresItsOwnFreshObservation() {
        val old = Display(9)
        val replacement = Display(11)
        val run = SlotDisplayBinding(old)
        assertTrue(run.begin(old))
        assertFalse(run.begin(old))
        assertNull(run.current)
        run.moved(replacement, "target")
        assertNull(run.current)
        assertNotNull(run.pendingReason)
        assertFalse(run.observe(old, "target"))
        assertFalse(run.observe(Display(11), "target"))
        assertTrue(run.observe(replacement, "target"))
        assertSame(replacement, run.current)
        assertNull(run.pendingReason)
        assertFalse(run.begin(old))
    }

    @Test fun anotherJobCannotConsumeAnOldCallback() {
        val screen = Display(10)
        val replacement = Display(18)
        val previous = SlotDisplayBinding(screen)
        val next = SlotDisplayBinding(screen)
        assertTrue(previous.begin(screen))
        previous.moved(replacement, "target")
        assertFalse(next.observe(replacement, "target"))
        assertSame(screen, next.current)
    }

    @Test fun lostConnectionCannotBeUndoneByALateSuccess() {
        val old = Display(7)
        val run = SlotDisplayBinding(old)
        assertTrue(run.begin(old))
        run.interrupt(SlotDisplayBinding.DISCONNECTED)
        run.moved(Display(8), "target")
        assertFalse(run.moving)
        assertNull(run.current)
        assertNull(run.candidate)
        assertEquals(SlotDisplayBinding.DISCONNECTED, run.pendingReason)
    }

    @Test fun pendingInputCannotBeReplayedAcrossMigration() {
        for (actionAt in 0..2) {
            val screen = Display(7)
            val next = Display(8)
            val run = SlotDisplayBinding(screen)
            if (actionAt == 0) run.markAction()
            assertTrue(run.begin(screen))
            if (actionAt == 1) run.markAction()
            run.moved(next, "target")
            if (actionAt == 2) run.markAction()
            assertFalse(run.observe(next, "target"))
            assertNull(run.current)
            assertEquals(SlotDisplayBinding.RECHECK, run.failure)
        }
    }

    @Test fun differentAppOnTheNewSnapshotInvalidatesTheGrant() {
        val screen = Display(5)
        val next = Display(6)
        val run = SlotDisplayBinding(screen)
        assertTrue(run.begin(screen))
        run.moved(next, "target")
        assertFalse(run.observe(next, "other"))
        assertFalse(run.observe(next, "target"))
        assertNotNull(run.pendingReason)
        assertNull(run.current)
    }

    @Test fun aReplacementNeedsAMoveDistinctDisplaysAVisibleFrameAndTheSameApp() {
        fun verify(from:Int=6, to:Int=7, moved:Boolean=true, before:String="target",
                   after:String="target", frame:Boolean=true, secure:Boolean=false) =
            SlotDisplayBinding.verified(from, to, moved, before, after, frame, secure)
        assertTrue(verify())
        assertFalse(verify(from = 0))
        assertFalse(verify(to = 0))
        assertFalse(verify(to = 6))
        assertFalse(verify(moved = false))
        assertFalse(verify(before = "", after = ""))
        assertFalse(verify(after = "different"))
        assertFalse(verify(frame = false))
        assertFalse(verify(secure = true))
    }
}
