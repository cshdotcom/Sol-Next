// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import org.junit.Assert.*
import org.junit.Test

class VisualChangePairTest {
    private class Frames(val w: Int = 640, val h: Int = 360) {
        val before = IntArray(w * h)
        val after = IntArray(w * h)

        fun mark(frame: IntArray, x: Int, y: Int, width: Int = 24, height: Int = 24) {
            for (row in y until y + height) frame.fill(0x00ff88, row * w + x, row * w + x + width)
        }

        fun select() = VisualChangePair.select(before, after, w, h)
        fun compose() = VisualChangePair.compose(before, after, w, h)
    }

    @Test fun horizontalMotionIncludesBothLocationsAndContext() {
        val frames = Frames()
        frames.mark(frames.before, 80, 120)
        frames.mark(frames.after, 488, 120)
        val crop = checkNotNull(frames.select())
        assertTrue(crop.left < 80 && crop.right > 512)
        assertTrue(crop.top < 120 && crop.bottom > 144)
        assertTrue(crop.height < frames.h / 2)
        assertEquals(384, crop.panelWidth)
        assertTrue(crop.panelHeight * 2 + 2 <= 320)
    }

    @Test fun verticalMotionIncludesVacatedLocationAndNewLocation() {
        val frames = Frames()
        frames.mark(frames.before, 280, 64)
        frames.mark(frames.after, 280, 264)
        val crop = checkNotNull(frames.select())
        assertTrue(crop.top < 64 && crop.bottom > 288)
        assertTrue(crop.left < 280 && crop.right > 304)
        assertTrue(crop.width < frames.w / 2)
        assertEquals(159, crop.panelHeight)
    }

    @Test fun tinyControlStraddlingFourTilesStillGetsALocalCrop() {
        val frames = Frames()
        frames.mark(frames.after, 159, 79, 2, 2)
        val crop = checkNotNull(frames.select())
        assertTrue(crop.left < 159 && crop.top < 79 && crop.right > 161 && crop.bottom > 81)
        assertTrue(crop.width in 64..128 && crop.height in 48..112)
        assertEquals(crop.width, crop.panelWidth)
        assertEquals(crop.height, crop.panelHeight)
    }

    @Test fun widespreadChangeFitsSinglePairIncludingPartialEdgeTiles() {
        val frames = Frames(773, 451)
        frames.after.fill(0x454545)
        val crop = checkNotNull(frames.select())
        assertEquals(VisualChangePair.Crop(0, 0, frames.w, frames.h), crop)
        assertTrue(crop.panelWidth in 1..384)
        assertEquals(320, crop.panelHeight * 2 + 2)
    }

    @Test fun ignoresSmallCompressionDifferencesAndIsolatedOutliers() {
        val frames = Frames(257, 139)
        assertNull(frames.select())
        for (i in frames.after.indices) frames.after[i] = (i % 16) * 0x010101
        frames.after[500] = 0xffffff
        frames.after[33111] = 0x00ff00
        assertNull(frames.select())
        frames.mark(frames.after, 253, 135, 4, 4)
        val crop = checkNotNull(frames.select())
        assertEquals(frames.w, crop.right)
        assertEquals(frames.h, crop.bottom)
        assertTrue(crop.left > frames.w / 2 && crop.top > frames.h / 2)
    }

    @Test fun rejectsInvalidOrOverflowingSizesBeforeRendering() {
        val a = IntArray(16)
        val b = IntArray(16) { 0xffffff }
        for ((w, h) in listOf(0 to 42, -4 to -4, 72 to 1281, 1281 to 1,
                Int.MAX_VALUE to Int.MAX_VALUE, 65536 to 65536, 4 to 3, 4 to 5)) {
            assertNull(VisualChangePair.encode(a, b, w, h))
        }
        assertNull(VisualChangePair.encode(a, IntArray(15), 4, 4))
        assertNull(VisualChangePair.encode(IntArray(17), b, 4, 4))
        assertNull(VisualChangePair.encode(a, a, 4, 4))
        assertNull(VisualChangePair.encode(a, a.copyOf(), 4, 4))
    }

    @Test fun rawCropMatchesSourceRowsInBothPanels() {
        val f = Frames(251, 133)
        for (i in f.before.indices) f.before[i] = 0xff000000.toInt() or i
        f.before.copyInto(f.after)
        f.mark(f.before, 130, 45, 5, 5)
        f.mark(f.after, 154, 48, 5, 5)
        val crop = checkNotNull(f.select())
        val pair = checkNotNull(f.compose())
        assertEquals(crop.width, pair.width)
        assertEquals(crop.height * 2 + 2, pair.height)
        for (y in 0 until crop.height) {
            val start = (y + crop.top) * f.w + crop.left
            for (x in 0 until crop.width) {
                assertEquals(f.before[start + x], pair.pixels[y * pair.width + x])
                assertEquals(f.after[start + x], pair.pixels[(crop.height + 2 + y) * pair.width + x])
            }
        }
    }

    @Test fun downscaledPanelsPreserveOrderAndTwoPixelDivider() {
        val f = Frames(769, 459)
        f.before.fill(0xff112233.toInt())
        f.after.fill(0xffddccbb.toInt())
        val pair = checkNotNull(f.compose())
        assertEquals(320, pair.height)
        assertTrue(pair.width in 1..384)
        for (i in pair.pixels.indices) {
            val row = i / pair.width
            assertEquals(when {
                row < 159 -> f.before[0]
                row < 161 -> 0xff808080.toInt()
                else -> f.after[0]
            }, pair.pixels[i])
        }
    }
}
