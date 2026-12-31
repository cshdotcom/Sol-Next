// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class OfflineGridTest {
    private val tall = requireNotNull(GridPosition.parse("abcde/1f2g/5/1H1I1/5/J1KLM w - - 0 1"))
    private val wide = requireNotNull(GridPosition.parse("abc2d/2e2f/6/1G2H1/IJK2L b - - 3 5"))

    @Test fun rectangularPositionsRetainAllGapsAndTheSideToMove() {
        assertEquals(5, tall.width)
        assertEquals(6, tall.height)
        assertTrue(tall.first)
        assertEquals("BBBBB/.B..B/...../.A.A./...../A.AAA", tall.sides.chunked(5).joinToString("/"))
        assertEquals(6, wide.width)
        assertEquals(5, wide.height)
        assertFalse(wide.first)
        assertEquals("BBB..B/..B..B/....../.A..A./AAA..A", wide.sides.chunked(6).joinToString("/"))
    }

    @Test fun multiDigitRanksAndEmptyRunsDoNotWrapToOtherFiles() {
        val p = requireNotNull(GridPosition.parse("9d/10/10/10/10/10/10/10/10/A9[] b"))
        assertEquals(GridPosition.Move("j10c1", 9, 92), p.move("j10c1"))
        for (bad in listOf("k10c1", "j10k1", "j10a0", "j10a11", "j01a1", "j10a1\n", "j10j10")) {
            assertNull(bad, p.move(bad))
        }
    }

    @Test fun incompleteOrOversizedPositionsNeverYieldPartiallyUsableMaps() {
        for (bad in listOf("", "a2/3/2A", "a2/3/2A ?", "a2/3/1A w", "3/3/2A w", "a2/3/3 w",
            "a2/2A b", "a1/2/1A b", "a2/0/2A b", "27/27/a25A b", "a2/3/2A[p] w",
            "a2/3/2A~ w", "a25/" + "26/".repeat(11) + "25A b", "a2/" + "3/".repeat(23) + "A2 w")) {
            assertNull(bad, GridPosition.parse(bad))
        }
    }

    @Test fun rejectsWrongSideEmptySourceOwnTargetAndCompoundActions() {
        for (bad in listOf("a6a3", "a4a3", "b3d3", "b3b3", "a1a2q", "B@a2", "b3b4 c1b2", "b3b4+")) {
            assertNull(bad, tall.move(bad))
        }
        assertNull(wide.move("b2b3"))
        assertNotNull(wide.move("a5a4"))
    }

    @Test fun uniqueOpponentMoveRequiresTheFullLegalTransitionIncludingCapture() {
        val covered = setOf("a5a4", "c4c3", "c4b2", "f4e2", "c4c4", "noise")
        val before = wide.sides
        val capture = requireNotNull(wide.move("c4b2"))
        val observed = "BBB..B" + ".....B" + "......" + ".B..A." + "AAA..A"
        assertEquals(observed, wide.after(capture))
        assertEquals(capture, wide.match(observed, covered))
        assertEquals(capture, wide.match(observed, covered.reversed().toSet()))
        assertNull(wide.match(observed, covered - capture.code))
        assertNull(wide.match(before, covered))
        assertNull(wide.match(observed.dropLast(1), covered))
        assertNull(wide.match("." + observed.drop(1), covered))
        assertNull(wide.match(observed.replaceFirst(".....B", "..B..B"), covered))
        assertEquals(before, wide.sides)
    }

    @Test fun ambiguousPromotionAndExtraDisplacementsCannotBeGuessed() {
        val observed = tall.after(requireNotNull(tall.move("b3b4")))
        assertNull(tall.match(observed, setOf("b3b4q", "b3b4n")))
        val twice = observed.toCharArray().apply { this[18] = '.'; this[13] = 'A' }
        assertNull(tall.match(String(twice), setOf("b3b4", "d3d4")))
    }

    // Synthetic controls with two independent ink colours. There is no app
    // identity, text label, screenshot or rule-specific opening in this fixture.
    private fun frame(
        p: GridPosition, sides: String = p.sides, flip: Boolean = false, scale: Int = 1,
        raised: Set<Int> = emptySet(), marker: Int = -1, firstInk: Int = 0xA43827, secondInk: Int = 0x343841,
        lift: Int = 0, innerRing: Boolean = false,
    ): GridImage {
        val width = ((p.width + 1) * 52 + 8) * scale
        val height = ((p.height + 1) * 56 + 28) * scale
        val pixels = IntArray(width * height) { i ->
            val x = i % width / scale
            val y = i / width / scale
            if ((x - 52) % 52 == 0 || (y - 70) % 56 == 0) 0xA58461 else 0xF1E3CA
        }
        for (index in sides.indices) {
            val dot = index == marker
            if (!dot && sides[index] == '.') continue
            val k = if (flip) sides.lastIndex - index else index
            val cx = (52 + 52 * (k % p.width)) * scale
            val dy = if (index in raised) lift * scale else 0
            val cy = (70 + 56 * (k / p.width)) * scale - dy
            val radius = when { dot -> 5; index in raised -> 20; else -> 16 } * scale
            for (y in -radius..radius) for (x in -radius..radius) {
                val square = x * x + y * y
                if (square > radius * radius) continue
                pixels[(cy + y) * width + cx + x] = when {
                    dot -> 0x46A67C
                    square >= (radius - 2 * scale) * (radius - 2 * scale) -> 0x293F58
                    innerRing && index in raised && x*x + (y-dy)*(y-dy) in 13*13*scale*scale..14*14*scale*scale -> 0x8498A4
                    abs(x) <= scale && abs(y) <= radius / 2 -> if (sides[index] == 'A') firstInk else secondInk
                    else -> 0xB1CFE0
                }
            }
        }
        return GridImage(width, height, pixels)
    }

    @Test fun orientationAndColourAreIndependentOfArrayDimensionsAndOrder() {
        for (p in listOf(tall, wide)) for (flip in listOf(false, true)) for (scale in 1..2) {
            val image = frame(p, flip = flip, scale = scale, firstInk = 0x174CB5, secondInk = 0x238947)
            val grid = requireNotNull(OfflineGrid.fit(image, p, "blue", "green", flip))
            assertEquals(p.sides, grid.read(image))
            assertEquals(p.pieces.length, grid.cells.size)
            assertEquals(flip, grid.cells.first().x > grid.cells.last().x)
            assertEquals(flip, grid.cells.first().y > grid.cells.last().y)
        }
    }

    @Test fun unknownInkBlankBoardsIncompleteCalibrationAndResizeAreRejected() {
        val image = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(image, tall, "red", "dark", false))
        assertNull(OfflineGrid.fit(image, tall, "", "dark", false))
        assertNull(OfflineGrid.fit(image, tall, "dark", "dark", false))
        assertNull(OfflineGrid.fit(image, wide, "red", "dark", false))
        assertNull(OfflineGrid.fit(frame(tall, raised = setOf(16)), tall, "red", "dark", false))
        assertNull(grid.read(frame(tall, firstInk = 0x174CB5)))
        assertNull(grid.read(GridImage(image.w, image.h, IntArray(image.pixels.size))))
        assertNull(grid.read(frame(wide)))
        assertFalse(grid.same(image, frame(wide)))
        assertThrows(IllegalArgumentException::class.java) { GridImage(128, 128, IntArray(17)) }
    }

    @Test fun selectedRequiresExactlyOneRaisedSourceAndAnUnchangedRestOfBoard() {
        val base = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(base, tall, "red", "dark", false))
        val live = frame(tall, raised = setOf(16), marker = 13)
        assertTrue(grid.selected(base, live, 16, tall.sides))
        assertFalse(grid.selected(base, live, 18, tall.sides))
        assertFalse(grid.selected(base, base, 16, tall.sides))
        assertFalse(grid.selected(base, frame(tall, marker = 13), 16, tall.sides))
        assertFalse(grid.selected(base, frame(tall, raised = setOf(16, 18)), 16, tall.sides))
        assertFalse(grid.selected(base, live, -1, tall.sides))
        assertFalse(grid.selected(base, live, 16, tall.sides.drop(1)))
        assertFalse(grid.selected(base, frame(wide), 16, tall.sides))
        val changed = tall.after(requireNotNull(tall.move("d3d4")))
        assertFalse(grid.selected(base, frame(tall, changed, raised = setOf(16)), 16, tall.sides))
    }

    @Test fun staleFrameIsRejectedEvenWhenTheOriginallyFocusedCellDidNotMove() {
        val base = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(base, tall, "red", "dark", false))
        val next = tall.after(requireNotNull(tall.move("d3d4")))
        val after = frame(tall, next, marker = 18)
        assertTrue(grid.same(base, frame(tall), focus = 16))
        assertArrayEquals(grid.patch(base, 16), grid.patch(after, 16))
        assertFalse(grid.same(base, after, focus = 16))
        assertEquals(next, grid.read(after))
        assertEquals("d3d4", tall.match(requireNotNull(grid.read(after)), setOf("d3d4", "b3b4"))?.code)
    }

    @Test fun sparsePositionsKeepOriginalRowsAndColumnsWithoutRefitting() {
        for (p in listOf(tall, wide)) for (flip in listOf(false, true)) for (scale in 1..2) {
            val initial = frame(p, flip = flip, scale = scale)
            val grid = requireNotNull(OfflineGrid.fit(initial, p, "red", "dark", flip))
            val sparse = String(CharArray(p.sides.length) { when (it) {
                p.width+1 -> 'B'
                3*p.width+2 -> 'A'
                else -> '.'
            } })
            val before = frame(p, sparse, flip, scale)
            assertTrue(before.targets().isEmpty())
            assertEquals(sparse, grid.read(before))
            val source = sparse.indexOf('A')
            val chosen = frame(p, sparse, flip, scale, raised = setOf(source), marker = source - p.width)
            assertEquals(sparse, grid.read(chosen))
            assertTrue(grid.selected(before, chosen, source, sparse))
            assertFalse(grid.selected(before, chosen, sparse.indexOf('B'), sparse))
            val other = frame(p, sparse, flip, scale, raised = setOf(source, sparse.indexOf('B')))
            assertFalse(grid.selected(before, other, source, sparse))
        }
    }

    @Test fun opaqueBlockMustNotBeReadAsVacanciesOrAChangedSide() {
        val initial = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(initial, tall, "red", "dark", false))
        for (index in listOf(0, 12, 29)) for (color in listOf(0x202020, 0x963225, 0x1F8236)) {
            val cell = grid.cells[index]
            val cover = frame(tall)
            for (y in cell.y - 19..cell.y + 19) for (x in cell.x - 19..cell.x + 19)
                cover.pixels[y*cover.w+x] = color
            assertNull("cell $index", grid.read(cover))
        }
    }

    @Test fun dotsCrossingsAndPartialRimsAreNotPieces() {
        val initial = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(initial, tall, "red", "dark", false))
        val pos = String(CharArray(tall.sides.length) { if (it == 6) 'B' else if (it == 7) 'A' else '.' })
        val marked = frame(tall, pos, marker = 12)
        assertEquals(pos, grid.read(marked))
        val source = grid.cells[7]
        for (y in source.y - 18..source.y + 18) for (x in source.x..source.x + 18)
            marked.pixels[y*marked.w+x] = 0x444444
        assertNull(grid.read(marked))
    }

    @Test fun liftedCornersWithOverlappingInnerRimsRequireTheStrongestFullCircle() {
        for (flip in listOf(false, true)) {
            val base = frame(tall, flip = flip)
            val grid = requireNotNull(OfflineGrid.fit(base, tall, "red", "dark", flip))
            for (source in listOf(0, tall.width - 1, tall.sides.length - tall.width, tall.sides.lastIndex)) {
                val live = frame(tall, flip = flip, raised = setOf(source), marker = 13, lift = 5, innerRing = true)
                assertEquals("orientation=$flip source=$source", tall.sides, grid.read(live))
                assertTrue("orientation=$flip source=$source", grid.selected(base, live, source, tall.sides))
                assertFalse(grid.selected(base, live, 13, tall.sides))
            }
            val both = frame(tall, flip = flip, raised = setOf(0, tall.sides.lastIndex), lift = 5, innerRing = true)
            assertFalse(grid.selected(base, both, tall.sides.lastIndex, tall.sides))
        }
    }

    @Test fun appearingPieceCannotCountAsSelectionOfAVacantSource() {
        val base = frame(tall)
        val grid = requireNotNull(OfflineGrid.fit(base, tall, "red", "dark", false))
        val withoutSource = String(tall.sides.toCharArray().apply { this[0] = '.' })
        val vacant = frame(tall, sides = withoutSource)
        val live = frame(tall, raised = setOf(0))
        assertFalse(grid.selected(vacant, live, 0, tall.sides))
    }

    @Test fun transientResultAnimationsCannotOverrideAnObservedTerminalPosition() {
        assertTrue(OfflineMatch.terminalByRules(true, emptySet(), 5))
        assertFalse(OfflineMatch.terminalByRules(false, emptySet(), 5))
        assertFalse(OfflineMatch.terminalByRules(true, emptySet(), 0))
        assertFalse(OfflineMatch.terminalByRules(true, setOf("a2b2"), 5))
    }
}
