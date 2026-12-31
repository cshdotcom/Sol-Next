// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.PipPreview
import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MobilePreviewFramesTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun releasesOnlyWakeStalledFramesAndNeverQueueUnboundedReads() = runTest {
        val refresh = PipTouchRefresh(this)
        val frames = MobilePreviewFrames(MutableStateFlow(null))
        var reads = 0
        fun release() = refresh.released({ frames.revision(true) }) { reads++ }
        release()
        frames.directPainted()
        advanceTimeBy(500L)
        assertEquals(0, reads)
        repeat(100) { release() }
        advanceTimeBy(120L)
        assertEquals(1, reads)
        frames.directPainted()
        advanceTimeBy(500L)
        assertEquals(1, reads)
        release()
        advanceTimeBy(30_000L)
        assertEquals(3, reads)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aReusedFinalBufferStillRepaintsAfterMainWasBusy() = runTest {
        class Buffer(var pixels: Int)
        val first = Buffer(0)
        val second = Buffer(-1)
        val source = MutableStateFlow(first)
        val presented = mutableListOf<Int>()
        val mounted = launch { source.collectPreviewUpdates { presented.add(it.pixels) } }
        runCurrent()
        assertEquals(listOf(0), presented)
        // Do not let the UI resume until the ring wraps and the app becomes static.
        repeat(100) {
            source.value = second
            first.pixels++
            source.value = first
        }
        assertEquals(listOf(0), presented)
        runCurrent()
        assertEquals(100, presented.last())
        // At most one wake in progress and one queued, both read the latest frame.
        assertTrue(presented.size <= 3 && presented.drop(1).all { it == 100 })
        val paints = presented.size
        advanceTimeBy(15_000L)
        assertEquals(paints, presented.size)
        mounted.cancelAndJoin()
        assertEquals(0, source.subscriptionCount.value)
    }

    @Test fun leavingDirectRenderingRestoresTheMissingBitmapRetry() {
        val active = DisplayContentState.ACTIVE
        assertFalse(missingChatPreview(active, hasBitmap = false, directActive = true))
        assertTrue(missingChatPreview(active, hasBitmap = false, directActive = false))
        assertFalse(missingChatPreview(active, hasBitmap = true, directActive = false))
        assertFalse(missingChatPreview(DisplayContentState.SECURE_CONTENT, hasBitmap = false, directActive = false))
    }

    @Test fun captureFollowsTheSameDisplayAcrossLaunchButRejectsAReusedDisplayId() {
        val frames = MutableStateFlow<android.graphics.Bitmap?>(null)
        val owner = PipPreview("slot", 11, frames)
        assertTrue(owner.matches("slot", 11, frames))
        assertFalse(owner.matches("other", 11, frames))
        assertFalse(owner.matches("slot", 12, frames))
        assertFalse(owner.matches("slot", 11, MutableStateFlow(null)))
        assertFalse(PipPreview("slot", 0, frames).matches("slot", 0, frames))
    }

    @Test fun onlyAnUnfinishedLaunchOrAMissingDrawableFrameNeedsRecovery() {
        for (state in DisplayContentState.entries) {
            assertEquals(state in setOf(DisplayContentState.AWAITING_FIRST_FRAME, DisplayContentState.FRAME_UNAVAILABLE),
                missingChatPreview(state, true))
            assertEquals(state in setOf(DisplayContentState.AWAITING_FIRST_FRAME, DisplayContentState.ACTIVE,
                DisplayContentState.FRAME_UNAVAILABLE), missingChatPreview(state, false))
        }
    }

    @Test fun aCachedImageCannotHideAnExitOrSuppressTheLastRefresh() = runTest {
        var state = DisplayContentState.FRAME_UNAVAILABLE
        var requests = 0
        val stalled = retryMissingChatPreview({ missingChatPreview(state, true) }) {
            if (++requests == 2) state = DisplayContentState.TASK_MOVED_OR_EMPTY
        }
        assertEquals(2, requests)
        assertFalse(stalled)
        assertFalse(missingChatPreview(state, true))
    }

    @Test fun staticLaunchContinuesUntilTheFirstBitmapAndThenStops() = runTest {
        var state = DisplayContentState.AWAITING_FIRST_FRAME
        var bitmap = false
        var reads = 0
        val stalled = retryMissingChatPreview({ missingChatPreview(state, bitmap) }) {
            // The producer accepted its first frame before the card received the scaled bitmap.
            if (++reads == 1) state = DisplayContentState.ACTIVE else bitmap = true
        }
        assertFalse(stalled)
        assertEquals(2, reads)
    }

    @Test fun aMissingFrameHasABoundedRetryBudgetAndALateBitmapCanStillRecover() = runTest {
        var reads = 0
        assertTrue(retryMissingChatPreview({ true }) { reads++ })
        assertEquals(3, reads)
        assertFalse(missingChatPreview(DisplayContentState.ACTIVE, true))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun hidingOrReplacingTheCardCancelsAllRemainingReads() = runTest {
        var reads = 0
        val mounted = launch { retryMissingChatPreview({ true }) { reads++ } }
        advanceTimeBy(350L)
        mounted.cancelAndJoin()
        advanceTimeBy(15_000L)
        assertEquals(1, reads)
    }

    @Test fun pixelChangesOnlyInvalidateDraw() {
        val updates = MobilePreviewUpdates()
        updates.publish(360, 800)
        val layout = mutableSetOf<Any>()
        val draw = mutableSetOf<Any>()
        Snapshot.observe({ layout.add(it) }, null) { assertEquals(IntSize(360, 800), updates.dimensions) }
        Snapshot.observe({ draw.add(it) }, null) { assertEquals(1, updates.revision) }
        assertTrue(layout.isNotEmpty() && draw.isNotEmpty() && layout.intersect(draw).isEmpty())
        var layouts = 0
        var draws = 0
        Snapshot.observe(null, {
            if (it in layout) layouts++
            if (it in draw) draws++
        }) {
            repeat(600) { updates.publish(360, 800) }
            assertEquals(0, layouts)
            assertEquals(600, draws)
            updates.publish(800, 360)
            assertEquals(1, layouts)
            assertEquals(601, draws)
            assertEquals(IntSize(800, 360), updates.dimensions)
        }
    }

    @Test fun aLostOrRecycledFrameClearsGeometryUntilAValidReplacement() {
        val updates = MobilePreviewUpdates()
        assertEquals(IntSize.Zero, updates.dimensions)
        for (size in listOf(IntSize.Zero, IntSize(-1, 3), IntSize(2, 0))) {
            updates.publish(360, 800)
            assertEquals(IntSize(360, 800), updates.dimensions)
            updates.publish(size.width, size.height)
            assertEquals(IntSize.Zero, updates.dimensions)
        }
    }
}
