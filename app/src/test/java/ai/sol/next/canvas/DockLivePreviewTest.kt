// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolDisplayGeometry.RenderAndInputViewport
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class DockLivePreviewTest {
    private val slot = SlotView("v3", 3, "", "", "", 15, "shell_vd", "running", false,
        "", previewEpoch = 40, controlEpoch = 18, taskActive = true, contentReady = true,
        frameWidth = 720, frameHeight = 1680)
    private val original = dockScreens(listOf(slot)).single()
    private val updated = original.copy(generation = 41)
    private val frames = MutableStateFlow(0)
    private val state = DockState(open = true, grid = true, monitor = original, screens = listOf(updated))

    @Test fun followsFirstFrameAndRotationWithoutAcceptingOldCommands() {
        assertNull(state.currentMonitor())
        assertEquals(updated, state.resolveMountedPreview(original, frames) { frames })
        val rotating = updated.copy(generation = 44)
        val current = state.copy(monitor = updated, screens = listOf(rotating))
        assertEquals(rotating, current.resolveMountedPreview(updated, frames) { frames })
        assertFalse(updated.sameTarget(rotating))
        assertFalse(updated.canRender(slot.copy(previewEpoch = 44)))
        assertFalse(updated.canStop(slot.copy(previewEpoch = 44)))
        assertFalse(rotating.acceptsDockPress(updated))
    }

    @Test fun displayIdAloneAndMatchingFrameValuesAreNotProofOfIdentity() {
        assertNull(state.resolveMountedPreview(original, frames) { MutableStateFlow(0) })
        assertNull(state.resolveMountedPreview(original, frames) { null })
        assertNull(state.resolveMountedPreview(original, null) { frames })
        assertNull(state.resolveMountedPreview(null, frames) { frames })
        assertNull(state.resolveMountedPreview(updated, frames) { frames })
        assertNull(state.copy(screens = listOf(updated, updated)).resolveMountedPreview(original, frames) { frames })
    }

    @Test fun rejectsLeaseChangesAndSecurityTransitionsBeforeLookingUpFrames() {
        val wrong = listOf(updated.copy(key = "v4"), updated.copy(display = 16), updated.copy(manual = true),
            updated.copy(revision = 19), updated.copy(generation = 39), updated.copy(shielded = true))
        for (candidate in wrong) {
            val change = state.copy(screens = listOf(candidate))
            assertNull(change.resolveMountedPreview(original, frames) { error("unrelated screen") })
        }
        for (change in listOf(state.copy(open = false), state.copy(grid = false), state.copy(control = true),
            state.copy(working = true), state.copy(sharing = true), state.copy(confirm = true),
            state.copy(monitor = original.copy(shielded = true)), state.copy(monitor = null))) {
            assertNull(change.resolveMountedPreview(original, frames) { error("hidden or protected") })
        }
    }

    @Test fun voiceMayObserveSameStreamWhileItsOwnerRefreshesButCannotFollowAnotherLease() {
        val live = DockSkydiveState(active = true, target = original)
        val first = state.copy(liveVoice = live)
        assertEquals(updated, first.resolveMountedPreview(original, frames) { frames })
        val redraw = first.copy(monitor = updated, liveVoice = live.copy(muted = true))
        assertEquals(updated, redraw.resolveMountedPreview(updated, frames) { error("already mounted") })
        val next = original.copy(generation = 42)
        val second = first.copy(monitor = updated, screens = listOf(next))
        assertEquals(next, second.resolveMountedPreview(updated, frames) { frames })
        assertNull(second.currentMonitor()) // No new authority for the voice session.
        assertNull(second.resolveMountedPreview(updated, frames) { MutableStateFlow(0) })
        for (target in listOf(null, original.copy(key = "v1"), original.copy(display = 2),
            original.copy(revision = 81), original.copy(shielded = true), original.copy(generation = 45))) {
            assertNull(second.copy(liveVoice = live.copy(target = target))
                .resolveMountedPreview(updated, frames) { frames })
        }
    }

    @Test fun progressDoesNotInterruptPressOrReacquireSource() {
        val progress = original.copy(status = "第 8 步")
        val unchanged = state.copy(screens = listOf(progress))
        repeat(1000) {
            assertEquals(progress, unchanged.resolveMountedPreview(original, frames) { error("redundant acquisition") })
        }
        assertTrue(progress.acceptsDockPress(original))
        for (changed in listOf(null, updated, original.copy(active = false), original.copy(manual = true),
            original.copy(shielded = true), original.copy(waiting = true), original.copy(revision = 20),
            original.copy(display = 24), original.copy(key = "v2"))) {
            assertFalse(changed.acceptsDockPress(original))
        }
        assertFalse(progress.acceptsDockPress(null))
    }

    @Test fun alignsLiveGeometryBeforePaintingWhileAllowingDownsamplingAndLetterbox() {
        val portrait = RenderAndInputViewport(false, 720, 1680, 720, 1680)
        val landscape = RenderAndInputViewport(false, 720, 1680, 1680, 720, rotation = 1)
        assertTrue(slot.acceptsDockFrame(portrait, 360, 840))
        assertTrue(slot.acceptsDockFrame(portrait, 359, 840))
        assertFalse(slot.acceptsDockFrame(portrait, 840, 360))
        assertFalse(slot.acceptsDockFrame(landscape, 360, 840))
        assertFalse(slot.acceptsDockFrame(portrait, 0, 0))
        val boxed = portrait.copy(skipRotation = true, inputWidth = 1680, inputHeight = 720, rotation = 1)
        assertFalse(slot.acceptsDockFrame(boxed, 360, 840))
        assertTrue(slot.copy(inputWidth = 1680, inputHeight = 720).acceptsDockFrame(boxed, 360, 840))
    }
}
