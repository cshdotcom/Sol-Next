// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydivePointerPatchTest {
    private val point = requireNotNull(SkydivePointerPatch.locate(500, 500, 720, 1600, 0))

    private fun sample(
        frame: Long, at: SkydivePointerPatch.Point = point, pixel: (Int, Int) -> Int,
    ): SkydivePointerPatch {
        val side = SkydivePointerPatch.SIDE
        return SkydivePointerPatch.sample(at, frame,
            IntArray(side * side) { pixel(it % side, it / side) * 0x010101 })
    }

    @Test fun sameBrightnessDifferentGlyphsAtThePointInvalidateTheMove() {
        val first = sample(10) { x, _ -> if (x % 4 < 2) 0 else 240 }
        val second = sample(11) { _, y -> if (y % 4 < 2) 0 else 240 }
        assertTrue(first.changed(second))
        assertFalse(first.changed(sample(12) { x, _ -> if (x % 4 < 2) 0 else 240 }))
    }

    @Test fun centeredReplacementTriggersButCaretTintAndCornerAnimationDoNot() {
        val baseline = sample(10) { _, _ -> 240 }
        assertTrue(baseline.changed(sample(11) { x, y -> if (x in 16..31 && y in 16..31) 25 else 240 }))
        assertFalse(baseline.changed(sample(12) { x, _ -> if (x in 23..24) 0 else 240 }))
        assertFalse(baseline.changed(sample(13) { _, _ -> 213 }))
        assertFalse(baseline.changed(sample(14) { x, y -> if (x < 12 && y < 12) 0 else 240 }))
    }

    @Test fun lostOrRegressedFramesAndChangedGeometryCannotReuseThePointer() {
        val first = sample(8) { _, _ -> 80 }
        assertTrue(first.changed(null))
        assertTrue(first.changed(sample(7) { _, _ -> 80 }))
        assertTrue(first.changed(sample(9, point.copy(rotation = 2)) { _, _ -> 80 }))
        assertTrue(first.changed(sample(9, point.copy(width = 738)) { _, _ -> 80 }))
        assertTrue(first.changed(sample(9, point.copy(nx = 620)) { _, _ -> 80 }))
        assertFalse(first.changed(first))
    }

    @Test fun rotationAndBufferEdgesRespectTheVisibleSource() {
        val corners = listOf(0 to 0, 719 to 0, 719 to 1599, 0 to 1599)
        for ((r, wanted) in corners.withIndex()) {
            val spot = requireNotNull(SkydivePointerPatch.locate(0, 0, 720, 1600, r))
            assertEquals(wanted, spot.x to spot.y)
            assertTrue(spot.left >= 0 && spot.left + SkydivePointerPatch.SIDE <= 720)
            assertTrue(spot.top >= 0 && spot.top + SkydivePointerPatch.SIDE <= 1600)
            val opposite = requireNotNull(SkydivePointerPatch.locate(999, 999, 720, 1600, r))
            assertEquals(corners[(r + 2) % 4], opposite.x to opposite.y)
        }
        assertNull(SkydivePointerPatch.locate(-1, 50, 720, 1600, 0))
        assertNull(SkydivePointerPatch.locate(100, 150, 40, 40, 0))
    }
}
