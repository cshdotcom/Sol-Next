// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVisualGrid.Kind
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkydiveVisualGridTest {
    private fun pixels(level: Int) = ByteArray(SkydiveFrameGrid.GRID_SIZE).also { it[17] = level.toByte() }

    private fun observe(frame: (Long) -> VirtualScreenFeed.Frame?): Pair<Long, ByteArray?> = runBlocking {
        var ms = 0L
        val settled = SkydiveVirtualCore.observeMarkerFrames(
            now = { 1000L + ms },
            read = { frame(ms) },
            wait = { remaining ->
                assertTrue(remaining > 0L)
                ms += minOf(25L, remaining)
                assertTrue("the absolute deadline must not slide", ms <= 750L)
            },
        )
        ms to settled
    }

    @Test fun markerHoldsTheFirstQuietViewForADelayedChange() {
        val (ms, stable) = observe { t ->
            VirtualScreenFeed.Frame(t + 1, 1000L + t, pixels(if (t < 425) 30 else 70))
        }
        assertTrue(ms in 555L..600L)
        assertArrayEquals(pixels(70), stable)
    }

    @Test fun markerReturnsFreshQuietFramesWithoutRequiringASecondTransition() {
        val (ms, stable) = observe { t -> VirtualScreenFeed.Frame(t + 1, 1000L + t, pixels(30)) }
        assertEquals(500L, ms)
        assertArrayEquals(pixels(30), stable)
    }

    @Test fun continuousMarkerMotionAndFrozenStreamsCannotProduceAReceipt() {
        val (ms, stable) = observe { t ->
            VirtualScreenFeed.Frame(t + 1, 1000L + t, pixels(if (t % 50L == 0L) 10 else 80))
        }
        assertEquals(750L, ms)
        assertNull(stable)
        assertNull(observe { VirtualScreenFeed.Frame(1L, 1000L, pixels(40)) }.second)
        assertNull(observe { t -> VirtualScreenFeed.Frame(minOf(151L, t + 1), minOf(1150L, 1000L + t), pixels(40)) }.second)
    }

    @Test fun markerObservationStopsOnTakeoverMissingGridOrEpochReset() {
        assertEquals(100L to null, observe { t ->
            if (t == 100L) null else VirtualScreenFeed.Frame(t + 1, 1000L + t, pixels(30))
        })
        assertEquals(0L to null, observe { VirtualScreenFeed.Frame(1L, 1000L, null) })
        assertEquals(0L to null, observe { VirtualScreenFeed.Frame(1L, 1000L, ByteArray(1)) })
        assertEquals(25L to null, observe { t -> VirtualScreenFeed.Frame(99L - t, 1000L + t, pixels(30)) })
    }

    @Test fun markerReceiptMustRemainCurrentThroughRecognitionAndImageEncoding() {
        assertTrue(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), pixels(80), pixels(80)))
        assertFalse(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), pixels(60), pixels(80)))
        assertFalse(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), pixels(80), pixels(60)))
        assertFalse(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), pixels(72), pixels(64)))
        assertFalse(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), null, pixels(80)))
        assertFalse(SkydiveVirtualCore.markerReceiptCurrent(pixels(80), pixels(80), null))
    }

    private val icons = listOf(
        0 to 0, 0 to 1, 0 to 2, 0 to 3, 0 to 4, 1 to 1, 1 to 4, 3 to 1, 3 to 2,
        5 to 0, 5 to 2, 5 to 3, 5 to 4,
    )
    private val enlarged = 3 to 1
    private val dot = 2 to 3

    private fun scene(
        scale: Int, cells: List<Pair<Int, Int>>, highlight: Boolean = false, showDot: Boolean = false,
    ): List<SkydiveVisualGrid.Target> {
        val width = 320 * scale
        val height = 420 * scale
        val colors = IntArray(width * height) { i ->
            val x = i % width / scale
            val y = i / width / scale
            if ((x - 52) % 52 == 0 || (y - 70) % 56 == 0) 0xA58461 else 0xF1E3CA
        }
        fun draw(cell: Pair<Int, Int>, radius: Int, marker: Boolean) {
            val cx = (52 + cell.second * 52) * scale
            val cy = (70 + cell.first * 56) * scale
            val r = radius * scale
            for (dy in -r..r) for (dx in -r..r) {
                val square = dy * dy + dx * dx
                if (square > r * r) continue
                colors[(cy + dy) * width + cx + dx] = when {
                    marker -> 0x46A67C
                    square >= (r - 2 * scale) * (r - 2 * scale) -> 0x293F58
                    abs(dx) <= scale && abs(dy) <= r / 2 -> 0x2C3E60
                    else -> 0xB1CFE0
                }
            }
        }
        for (cell in cells) draw(cell, if (highlight && cell == enlarged) 20 else 16, false)
        if (showDot) draw(dot, 5, true)
        return SkydiveVisualGrid.detect(width, height, colors)
    }

    @Test fun sparseRowsKeepTheirSpacingWithoutCreatingTargetsAtCrossings() {
        for (scale in listOf(1, 2, 3)) {
            val targets = scene(scale, icons)
            assertEquals("scale $scale", icons, targets.map { it.row to it.column })
            for (item in targets) {
                assertEquals(Kind.ICON, item.kind)
                assertTrue(abs(item.x - (52 + item.column * 52) * scale) <= 2 * scale)
                assertTrue(abs(item.y - (70 + item.row * 56) * scale) <= 2 * scale)
            }
        }
    }

    @Test fun visibleDotAndEnlargedIconRequireTheirOwnPixels() {
        val targets = scene(1, icons, highlight = true, showDot = true)
        assertEquals(icons.size + 1, targets.size)
        assertEquals(dot, targets.single { it.kind == Kind.MARKER }.let { it.row to it.column })
        assertEquals(enlarged, targets.single { it.kind == Kind.HIGHLIGHT }.let { it.row to it.column })
    }

    @Test fun emptyLinesOneStripAndLoneMarkerAreNotAnArray() {
        assertTrue(scene(1, emptyList()).isEmpty())
        assertTrue(scene(1, icons.take(5)).isEmpty())
        assertTrue(scene(1, emptyList(), showDot = true).isEmpty())
    }

    @Test fun invalidFramesDoNotYieldPartialGrids() {
        assertTrue(SkydiveVisualGrid.detect(300, 350, IntArray(16)).isEmpty())
        assertTrue(SkydiveVisualGrid.detect(Int.MAX_VALUE, 1, IntArray(0)).isEmpty())
        assertTrue(SkydiveVisualGrid.detect(128, 128, IntArray(128 * 128)).isEmpty())
    }

    @Test fun inkUsesTheInnerStrokeDespiteAContrastingRimOrDifferentIndices() {
        val t = SkydiveVisualGrid.Target(32, 32, 24, 2, 3, Kind.ICON)
        for ((color, expected) in listOf(0xA43827 to "red", 0x363841 to "dark",
            0x174CB5 to "blue", 0x238947 to "green")) {
            val pixels = IntArray(64 * 64) { i ->
                val x = i % 64 - t.x
                val y = i / 64 - t.y
                when {
                    x * x + y * y > 20 * 20 -> 0x1A19FB
                    abs(x) < 3 || abs(y) < 2 -> color
                    else -> 0xFFD994
                }
            }
            assertEquals(expected, SkydiveVisualGrid.ink(t, 64, 64, pixels))
            assertEquals(expected, SkydiveVisualGrid.ink(
                t.copy(kind = Kind.HIGHLIGHT, row = 0, column = 0), 64, 64, pixels))
            assertEquals("", SkydiveVisualGrid.ink(t.copy(kind = Kind.MARKER), 64, 64, pixels))
        }
    }

    @Test fun inkAbstainsOnMixedFaintBlankAndInvalidPatches() {
        val t = SkydiveVisualGrid.Target(32, 32, 24, 1, 1, Kind.ICON)
        val mixed = IntArray(64 * 64) { i ->
            when (i % 64) {
                in 27..30 -> 0x990000
                in 34..37 -> 0x0000CC
                else -> 0xF5F5F5
            }
        }
        val faint = IntArray(64 * 64) { if (it % 64 in 29..34) 0x898989 else 0x999999 }
        for (pixels in listOf(mixed, faint, IntArray(4096) { 0xD61100 }, IntArray(60))) {
            assertEquals("", SkydiveVisualGrid.ink(t, 64, 64, pixels))
        }
        assertEquals("", SkydiveVisualGrid.ink(t.copy(x = 1), 64, 64, mixed))
    }
}
