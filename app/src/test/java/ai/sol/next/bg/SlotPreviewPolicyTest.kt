package ai.sol.next.bg

import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import org.junit.Assert.*
import org.junit.Test

class SlotPreviewPolicyTest {
    @Test fun recoveryShowsTheLatestWorkerStepWithoutOverwritingIt() {
        val before = "正在整理报告"
        val after = "等待你核对日期"
        for (state in listOf(DisplayContentState.SECURE_CONTENT, DisplayContentState.FRAME_UNAVAILABLE,
            DisplayContentState.TASK_MOVED_OR_EMPTY)) {
            assertFalse(SlotPreviewPolicy.ready(state))
            assertNotEquals(before, SlotPreviewPolicy.step(state, 4, before))
            assertTrue(SlotPreviewPolicy.ready(DisplayContentState.ACTIVE))
            assertEquals(after, SlotPreviewPolicy.step(DisplayContentState.ACTIVE, 4, after))
        }
    }

    @Test fun messagesThatLookLikeDisplayHintsStillBelongToTheWorker() {
        val message = SlotPreviewPolicy.step(DisplayContentState.FRAME_UNAVAILABLE, 6, "")
        assertEquals(message, SlotPreviewPolicy.step(DisplayContentState.ACTIVE, 6, message))
        assertEquals(message, SlotPreviewPolicy.step(null, -1, message))
    }

    @Test fun inactiveOrMissingScreensDoNotEnableLiveInput() {
        assertFalse(SlotPreviewPolicy.ready(null))
        for (state in DisplayContentState.entries) {
            assertEquals(state == DisplayContentState.ACTIVE, SlotPreviewPolicy.ready(state))
        }
    }

    @Test fun portraitLandscapeAndFoldableUseTheActualImageAspect() {
        assertEquals(64 to 36, SlotPreviewPolicy.fit(1920, 1080, 64, 28))
        assertEquals(36 to 64, SlotPreviewPolicy.fit(1080, 1920, 64, 28))
        assertEquals(64 to 64, SlotPreviewPolicy.fit(1500, 1500, 64, 28))
        assertEquals(64 to 28, SlotPreviewPolicy.fit(3600, 900, 64, 28))
        assertEquals(22 to 44, SlotPreviewPolicy.fit(900, 2400, 44, 22))
        assertEquals(480 to 270, SlotPreviewPolicy.fit(1920, 1080, 480))
    }

    @Test fun oldGeometryIsRejectedButPreviewRoundingIsAllowed() {
        assertTrue(SlotPreviewPolicy.matches(480, 271, 1920, 1080))
        assertTrue(SlotPreviewPolicy.matches(216, 480, 1080, 2400))
        assertFalse(SlotPreviewPolicy.matches(270, 480, 1920, 1080))
        assertFalse(SlotPreviewPolicy.matches(480, 480, 1080, 2400))
        assertFalse(SlotPreviewPolicy.matches(0, 0, 0, 0))
    }
}
