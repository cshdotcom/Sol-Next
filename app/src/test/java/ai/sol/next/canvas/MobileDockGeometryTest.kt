// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobileDockGeometryTest {
    private val portrait = DockArea(400, 800)
    private val dock = DockPlacement().apply { layout(portrait, 80, 80, false) }

    @Test fun keyboardOverlapsNavigationBarAndSideCutoutsUseTheirOwnAxis() {
        assertEquals(DockArea(758, 315), DockArea.fitted(800, 360, 32, 25, 10, 20, 0))
        assertEquals(DockArea(758, 115), DockArea.fitted(800, 360, 32, 25, 10, 20, 220))
        assertEquals(DockArea(1, 1), DockArea.fitted(30, 16, 32, 25, 10, 20, 18))
    }

    @Test fun transientResizeAndFoldingPreserveTheUserPosition() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(0f, 700f, 8))
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(698, dock.y)
        dock.layout(DockArea(305, 176), 305, 176, true)
        assertEquals(0, dock.x)
        assertEquals(0, dock.y)
        dock.layout(DockArea(800, 400), 360, 200, true)
        assertEquals(0, dock.x)
        assertEquals(200, dock.y)
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(698, dock.y)
    }

    @Test fun refreshDuringDragDoesNotJumpToEdge() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(140f, 190f, 8))
        dock.layout(portrait, 100, 116, false)
        assertEquals(130, dock.x)
        assertEquals(188, dock.y)
        assertTrue(dock.move(130f, 200f, 8))
        assertEquals(120, dock.x)
        assertEquals(198, dock.y)
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(portrait, 100, 116, false)
        assertEquals(0, dock.x)
        assertEquals(198, dock.y)
    }

    @Test fun rotationAndPointerCancellationCannotCommitOrClick() {
        dock.begin(330f, 250f)
        dock.move(20f, 40f, 8)
        assertTrue(dock.cancel())
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        dock.layout(portrait, 80, 80, false)
        assertEquals(320, dock.x)
        assertEquals(248, dock.y)
        dock.begin(330f, 250f)
        dock.layout(DockArea(800, 400), 80, 80, false)
        assertFalse(dock.move(20f, 40f, 8))
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        assertEquals(720, dock.x)
        assertEquals(104, dock.y)
    }

    @Test fun oneTapProducesExactlyOneClickAndSwipesNeverClick() {
        dock.begin(330f, 250f)
        assertFalse(dock.move(325f, 255f, 8))
        assertEquals(DockPlacement.Release.CLICK, dock.release())
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        dock.begin(330f, 250f)
        assertTrue(dock.move(500f, 250f, 8))
        assertEquals(320, dock.x)
        assertEquals(DockPlacement.Release.SNAP, dock.release())
    }

    @Test fun compactAndExpandedPositionsAlwaysFitAfterResizing() {
        for (w in listOf(1, 166, 299, 1200)) for (h in listOf(1, 120, 240, 2500)) {
            val area = DockArea(w, h)
            for (open in listOf(true, false)) {
                val width = minOf(w, if (open) 364 else 128)
                val height = minOf(h, if (open) 538 else 128)
                dock.layout(area, width, height, open)
                dock.begin(0f, 0f)
                for (delta in listOf(-5000f, 5000f, 50f, 0f)) {
                    dock.move(delta, -delta, 8)
                    assertTrue(dock.x in 0..(w - width))
                    assertTrue(dock.y in 0..(h - height))
                }
                dock.release()
            }
        }
    }

    @Test fun keyboardClampsButDoesNotScaleTheAnchorOrChangeTheDropLocation() {
        dock.layout(DockArea(400, 540), 80, 80, true, 800)
        assertEquals(248, dock.y)
        dock.begin(330f, 250f)
        assertTrue(dock.move(85f, 390f, 8))
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(DockArea(400, 280), 80, 80, true, 800)
        assertEquals(200, dock.y)
        dock.layout(portrait, 80, 80, true, 800)
        assertEquals(388, dock.y)
        assertEquals(0, dock.x)
    }

    @Test fun interruptedSnapRestartsAtVisiblePixelAndRotationCancelsPendingClick() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(160f, 250f, 8))
        dock.release()
        assertEquals(0, dock.snappedX)
        dock.begin(90f, 250f, visibleX=80)
        assertTrue(dock.move(120f, 250f, 8))
        assertEquals(110, dock.x)
        dock.layout(DockArea(800, 400), 80, 80, false)
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        assertEquals(0, dock.x)
    }

    @Test fun keyboardOnlyDragKeepsTheChosenHeightWhenKeyboardCloses() {
        dock.layout(DockArea(400, 340), 80, 80, true, 800)
        dock.begin(330f, 250f)
        dock.move(330f, 168f, 8)
        dock.release()
        dock.layout(portrait, 80, 80, true)
        assertEquals(166, dock.y)
    }

    @Test fun accessibilityMovementUsesTheSameAnchorAndNeverInterferesWithAPointer() {
        assertTrue(dock.nudge(-1,1))
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(408, dock.y)
        dock.begin(15f, 425f)
        assertFalse(dock.nudge(1,0))
        assertEquals(DockPlacement.Release.CLICK, dock.release())
        repeat(10) { dock.nudge(0,1) }
        assertEquals(720, dock.y)
        assertFalse(dock.nudge(0,1))
    }
}
