// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotInteractionLeaseTest {
    private val owner = MobileScreenOwner("acct@1", "thread-a")
    private val screen = SlotView(
        id = "screen-a", index = 1, title = "screen", task = "task", appPkg = "sample",
        displayId = 7, backendMode = "shell_vd", status = "human_takeover",
        humanTakeover = true, lastStep = "", previewEpoch = 3L, controlEpoch = 11L,
        contentReady = true, inputWidth = 720, inputHeight = 1280,
    )
    private fun queued() = SlotInputLease(screen, owner.account, owner, 1_000)
    private fun SlotInputLease.allowed(target: SlotView = screen, time: Long = 1_001) =
        accepts(target, owner.account, owner, time)

    @Test fun wallCanReplaceOnlyTheVisibleTask() {
        val selected = screen.copy(humanTakeover=false, status="running", taskActive=true)
        assertTrue(selected.copy(frameVersion=180, lastStep="log").canReplaceSelection(selected))
        for (changed in listOf(selected.copy(controlEpoch=12), selected.copy(previewEpoch=4),
            selected.copy(taskActive=false), selected.copy(task="successor"), selected.copy(appPkg="other"),
            selected.copy(humanTakeover=true), selected.copy(isSecureProtected=true),
            selected.copy(waitingForConfirmation=true))) {
            assertFalse(changed.canReplaceSelection(selected))
            assertFalse(selected.canReplaceSelection(changed))
        }
    }

    @Test fun ordinaryFramesAreNotNewTargets() {
        val input = queued()
        assertTrue(input.allowed(screen.copy(frameVersion = 82, logVersion = 17, lastStep = "progress")))
        assertTrue(input.allowed(time = 1_000 + SlotInputLease.TIMEOUT_MS - 1))
    }

    @Test fun targetReplacementHandoffOrRotationInvalidatesQueuedInput() {
        val input = queued()
        for (wrong in listOf(
            screen.copy(id = "screen-b"), screen.copy(displayId = 9), screen.copy(displayId = 0),
            screen.copy(backendMode = "worker_screen"), screen.copy(appPkg = "other"),
            screen.copy(task = "new"), screen.copy(controlEpoch = 13), screen.copy(humanTakeover = false),
            screen.copy(status = "idle"), screen.copy(previewEpoch = 4), screen.copy(isSecureProtected = true),
            screen.copy(inputWidth = 1280, inputHeight = 720),
        )) assertFalse(input.allowed(wrong))
    }

    @Test fun timedOutOrInterruptedQueueDoesNotStartLater() {
        val input = queued()
        assertFalse(input.allowed(time = 1_000 + SlotInputLease.TIMEOUT_MS))
        assertFalse(input.allowed(time = 999))
        input.cancel()
        assertFalse(input.allowed())
    }

    @Test fun logoutOrOwnerChangeCannotReuseQueuedText() {
        val input = queued()
        assertFalse(input.accepts(screen, "acct@2", owner, 1_001))
        assertFalse(input.accepts(screen, null, owner, 1_001))
        assertFalse(input.accepts(screen, owner.account, owner.copy(thread = "thread-b"), 1_001))
        assertFalse(input.accepts(screen, owner.account, null, 1_001))
    }

    @Test fun secureDisplayOnlyAllowsItsExplicitMoveToMain() {
        val secure = screen.copy(isSecureProtected = true)
        assertFalse(SlotInputLease(secure, owner.account, owner, 1_000).allowed(secure))
        val move = SlotInputLease(secure, owner.account, owner, 1_000, moveToMain = true)
        assertTrue(move.allowed(secure))
        assertFalse(move.allowed(screen))
    }

    @Test fun voiceCanSurviveFirstFrameAndRotationButOldTouchesCannot() {
        val ticket = Any()
        val display = Any()
        val initial = screen.copy(humanTakeover = false, status = "idle", contentReady = false)
        val active = initial.copy(previewEpoch = 4, contentReady = true)
        val rotated = active.copy(previewEpoch = 5, inputWidth = 1280, inputHeight = 720)
        val call = DockVoiceLease(ticket, display, owner, initial)
        assertTrue(call.owns(ticket, display, owner, active.controlEpoch))
        assertTrue(call.owns(ticket, display, owner, rotated.controlEpoch))
        assertFalse(SlotInputLease(active, owner.account, owner, 1_000).allowed(rotated))
    }

    @Test fun callCannotFollowARecycledDisplayOrSurviveRevocation() {
        data class Display(val id: Int)
        val display = Display(screen.displayId)
        val ticket = Any()
        val call = DockVoiceLease(ticket, display, owner, screen)
        assertTrue(call.owns(ticket, display, owner, screen.controlEpoch))
        assertFalse(call.owns(ticket, display.copy(), owner, screen.controlEpoch))
        assertFalse(call.owns(Any(), display, owner, screen.controlEpoch))
        assertFalse(call.owns(ticket, display, null, screen.controlEpoch))
        assertFalse(call.owns(ticket, display, owner.copy(thread = "thread-b"), screen.controlEpoch))
        assertFalse(call.owns(ticket, display, owner, screen.controlEpoch + 1))
        call.revoke()
        assertFalse(call.owns(ticket, display, owner, screen.controlEpoch))
    }

    @Test fun validateWholePacketWithoutSynthesisingCentreTaps() {
        val coords = FloatArray(5) { .2f * it }
        val down = IntArray(5)
        val ids = IntArray(5) { it }
        assertTrue(SlotTouchPacket.valid(ids, coords, coords, down, 5))
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, -.001f, 1.01f)) {
            val invalid = coords.copyOf().apply { this[3] = bad }
            assertFalse(SlotTouchPacket.valid(ids, invalid, coords, down, 5))
            assertFalse(SlotTouchPacket.valid(ids, coords, invalid, down, 5))
        }
        assertFalse(SlotTouchPacket.valid(ids, coords, coords, down.copyOf(4), 5))
        assertFalse(SlotTouchPacket.valid(ids, coords, coords, down, 0))
        assertFalse(SlotTouchPacket.valid(ids, coords, coords, intArrayOf(4), 1))
        assertFalse(SlotTouchPacket.valid(intArrayOf(-1), coords, coords, down, 1))
        assertFalse(SlotTouchPacket.mayClaim(intArrayOf(1, 2, 3, 0), 3))
    }

    @Test fun wallHandoffBindsFirstDownAndConsumesUpOnceBeforeRecompose() {
        val gesture = WallSlotGesture()
        val shown = screen.copy(humanTakeover = false, status = "idle", controlEpoch = 10)
        val emitted = mutableListOf<SlotView>()
        val submit: (SlotView) -> SlotView = { emitted.add(it); screen }
        val release: (SlotView) -> Unit = { error("unexpected cancellation") }
        gesture.offer(shown, shown, intArrayOf(0), submit, release)
        gesture.offer(shown, screen.copy(frameVersion = 2), intArrayOf(1, 0), submit, release)
        gesture.offer(shown, screen, intArrayOf(1, 2), submit, release)
        gesture.offer(shown, screen, intArrayOf(2), submit, release)
        gesture.clear(release)
        assertTrue(emitted == listOf(shown, screen, screen, screen))
    }

    @Test fun wallNeverRebindsNewTaskBetweenDownAndUp() {
        val next = screen.copy(controlEpoch = 13, task = "next")
        val gesture = WallSlotGesture()
        val emitted = mutableListOf<SlotView>()
        val released = mutableListOf<SlotView>()
        fun offer(target: SlotView, vararg states: Int) {
            gesture.offer(target, target, states, { emitted.add(it); it }, { released.add(it) })
        }
        offer(screen, 0)
        offer(next, 1)
        offer(next, 1, 0)
        offer(next, 2, 2)
        assertTrue(emitted == listOf(screen))
        assertTrue(released == listOf(screen))
        offer(next, 0)
        offer(next, 2)
        assertTrue(emitted == listOf(screen, next, next))
        assertTrue(released == listOf(screen))
    }

    @Test fun wallReleasesOnlyTheOldReceiptOnPreviewLoss() {
        for (live in listOf(
            null, screen.copy(id = "other"), screen.copy(previewEpoch = 4),
            screen.copy(appPkg = "other"), screen.copy(isSecureProtected = true),
            screen.copy(contentReady = false), screen.copy(inputWidth = 400),
        )) {
            val gesture = WallSlotGesture()
            val released = mutableListOf<SlotView>()
            val release: (SlotView) -> Unit = { released.add(it) }
            gesture.offer(screen, screen, intArrayOf(0), { screen }, release)
            gesture.offer(screen, live, intArrayOf(1), { error("stale input") }, release)
            gesture.clear(release)
            gesture.clear(release)
            assertTrue(released == listOf(screen))
        }
    }

    @Test fun wallCannotClaimFromAnOrphanMoveAndAbortsAfterQueueFailure() {
        val gesture = WallSlotGesture()
        var released = 0
        val release: (SlotView) -> Unit = { released++ }
        val reject: (SlotView) -> SlotView? = { error("must not submit") }
        gesture.offer(screen, screen, intArrayOf(1), reject, release)
        gesture.offer(screen, screen, intArrayOf(2), reject, release)
        gesture.offer(screen, screen, intArrayOf(0), { it }, release)
        gesture.offer(screen, screen, intArrayOf(1), { null }, release)
        gesture.offer(screen, screen, intArrayOf(1, 0), reject, release)
        gesture.offer(screen, screen, intArrayOf(3, 3), reject, release)
        gesture.clear(release)
        assertTrue(released == 1)
    }

    @Test fun oldViewportCancelsOnlyItsHeldPointersOnce() {
        val held = SlotTouchHold()
        held.record(screen, intArrayOf(0, 1), intArrayOf(0, 0))
        held.record(screen, intArrayOf(0, 1), intArrayOf(1, 2))
        assertTrue(held.consume(screen))
        assertFalse(held.consume(screen))
        val rotated = screen.copy(previewEpoch = screen.previewEpoch + 1)
        held.record(rotated, intArrayOf(0), intArrayOf(0))
        assertFalse(held.consume(screen))
        assertFalse(held.consume(rotated.copy(controlEpoch = 13)))
        assertTrue(held.consume(rotated))
        held.record(screen, intArrayOf(0), intArrayOf(0))
        held.record(screen, intArrayOf(0), intArrayOf(2))
        assertFalse(held.consume(screen))
        held.record(screen, intArrayOf(0), intArrayOf(0))
        held.reset()
        assertFalse(held.consume(screen))
    }

    @Test fun helperCannotTurnOrphanMovesIntoGhostTaps() {
        val held = SlotTouchHold()
        val finger = intArrayOf(1)
        assertFalse(held.record(screen, finger, intArrayOf(1)))
        assertFalse(held.record(screen, finger, intArrayOf(2)))
        assertTrue(held.record(screen, finger, intArrayOf(0)))
        assertFalse(held.record(screen, intArrayOf(2), intArrayOf(1)))
        assertTrue(held.record(screen, intArrayOf(1, 2), intArrayOf(1, 0)))
        assertTrue(held.record(screen, intArrayOf(1, 2), intArrayOf(3, 1)))
        assertFalse(held.record(screen, intArrayOf(2), intArrayOf(1)))
        assertTrue(held.record(screen, intArrayOf(2), intArrayOf(0)))
        assertTrue(held.record(screen, intArrayOf(2), intArrayOf(2)))
        assertFalse(held.record(screen, intArrayOf(2), intArrayOf(1)))
    }
}
