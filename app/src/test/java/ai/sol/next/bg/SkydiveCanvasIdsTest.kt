// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveCanvasIdsTest {
    private val ids = SkydiveCanvasIds()
    private val page = ScreenRead(7, "demo", 720, 1600, emptyList(), hasWebView = false,
        sparse = true, formattedTree = "", stateId = "s1")
    private fun ocr(text: String, x: Int, y: Int = 500) = UiItem(
        1, "ocr", text, "", "", "OCR", x - 20, y - 16, x + 20, y + 16,
        x, y, x - 20, y - 16, x + 20, y + 16, clickable = true, editable = false,
        checkable = false, checked = false, scrollable = false, focused = false,
        isPassword = false, isWebView = false,
    )
    private fun assign(vararg items: UiItem) = ids.assign(page, "w", items.toList())

    @Test fun missingTargetCannotBeReboundToACounterAtTheSameListRank() {
        val first = List(24) { ocr("row $it", 50 + it * 30) }
        val target = ocr("(士E)(", 710, 695)
        val count = ocr("0步", 776, 899)
        val menu = ocr("菜单", 123, 983)
        val initial = ids.assign(page, "w", first + listOf(target, count, menu))
        val selected = initial[24].id
        repeat(3) {
            val next = ids.assign(page.copy(stateId = "s${it + 2}"), "w", first + listOf(count, menu))
            assertTrue(next.none { it.id == selected })
            assertEquals(initial.last().id, next.last().id)
            assertFalse(next[24].clickable)
            val line = SkydiveVirtualCore.formatItemLineStatic(next[24])
            assertTrue("0步" in line && "@(" !in line && "[" !in line)
        }
    }

    @Test fun matchingUsesIdentityAndBoundsNotTheSortedIndexOrThePreviousSample() {
        val first = assign(ocr("购买", 50), ocr("购买", 800))
        val next = assign(ocr("购买", 804), ocr("新增", 100), ocr("购买", 53))
        assertEquals(first[0].id, next[2].id)
        assertEquals(first[1].id, next[0].id)
        assertEquals(3, next.map { it.id }.toSet().size)
        val drift = assign(ocr("购买", 58), ocr("删除", 804))
        assertEquals(first[0].id, drift[0].id)
        assertNotEquals(first[1].id, drift[1].id)
        assertNotEquals(first[0].id, assign(ocr("购买", 64)).single().id)
    }

    @Test fun splitMergeAndChangedBoundsInvalidateAmbiguousMatches() {
        val old = assign(ocr("更多", 300)).single().id
        val split = assign(ocr("更多", 295), ocr("更多", 305))
        assertTrue(split.none { it.id == old })
        assertNotEquals(split.first().id, split.last().id)
        val merged = assign(ocr("更多", 300)).single().id
        assertTrue(split.none { it.id == merged })
        assertNotEquals(merged, assign(ocr("更多", 300).copy(nl = 220, nr = 380)).single().id)
    }

    @Test fun displayPackageWindowGeometryAndCanvasLifetimeBoundTheNumber() {
        val button = listOf(ocr("进入", 300))
        fun number(read: ScreenRead = page, win: String = "w") = ids.assign(read, win, button).single().id
        val first = number()
        val other = number(page.copy(displayId = 8))
        assertNotEquals(first, other)
        assertEquals(first, number())
        val seen = mutableSetOf(first, other)
        for (id in listOf(number(page.copy(pkg = "other")), number(), number(win = "overlay"),
            number(page.copy(width = 1440)), number())) assertTrue(seen.add(id))
        ids.clear(page.displayId)
        assertTrue(seen.add(number()))
        ids.assign(page, "w", emptyList())
        assertTrue(seen.add(number()))
        assertEquals(other, number(page.copy(displayId = 8)))
    }

    @Test fun nativeAndMixedTreesAreNeverRenumberedOrFiltered() {
        val raw = listOf(ocr("0步", 100))
        val native = raw.single().copy(role = "btn")
        val mixed = listOf(native, raw.single().copy(id = 2))
        assertSame(mixed, ids.assign(page, "w", mixed) { error("unexpected fixed lookup") })
        assertSame(raw, ids.assign(page.copy(items = listOf(native)), "w", raw))
    }

    @Test fun statusCaptionsStayReadableWhileKeypadButtonsAndActionsRemainAvailable() {
        for (s in listOf("0步", " 1 步 ", "第2回合", "１ ２ 步", "步数：７", "2 MOVES",
            "用时 1分钟 8秒", "01:03", "倒计时：12:34.5", "1:23:59", "０８：０７", "进度 1/10", "66％")) {
            assertTrue(s, SkydiveCanvasIds.statusLabel(s))
            assertFalse(s, assign(ocr(s, 120)).single().clickable)
        }
        for (s in listOf("下一步", "上一步", "再试一次", "下一步 2", "第2关", "2倍", "1", "0",
            "开始倒计时", "5分钟后提醒", "00:95", "A1", "重走3步", "1/2")) {
            assertFalse(s, SkydiveCanvasIds.statusLabel(s))
            assertTrue(s, assign(ocr(s, 120)).single().clickable)
        }
    }

    @Test fun reservedArrayNumbersSurviveReorderingVacanciesAndOccupantChanges() {
        val cells = List(144) { i -> ocr("空", 60 + 70 * (i % 12), 60 + 70 * (i / 12))
            .copy(className = "Cell", resId = (200 + i).toString()) }
        fun grid(items: List<UiItem>) = ids.assign(page, "w", items) { it.resId.toIntOrNull() }
        val first = grid(cells + ocr("菜单", 500, 978))
        assertEquals((200..343).toList(), first.dropLast(1).map { it.id })
        assertTrue(first.last().id >= 1000)
        val next = grid(cells.reversed().drop(10).map { it.copy(label = "已选") })
        assertEquals((333 downTo 200).toList(), next.map { it.id })
        assertTrue(next.all { it.clickable })
        assertEquals(343, grid(listOf(cells.last())).single().id)
        assertFalse(grid(listOf(cells.first().copy(nx = 800))).single().clickable)
        val cell = listOf(cells.first())
        fun slot(read: ScreenRead, window: String) = ids.assign(read, window, cell) { 200 }.single().id
        assertEquals(200, slot(page.copy(displayId = 9), "w"))
        val changed = slot(page, "second")
        assertTrue(changed >= 1000)
        assertEquals(changed, slot(page, "second"))
        ids.clear(page.displayId)
        assertNotEquals(changed, slot(page, "second"))
    }

    @Test fun invalidOrAmbiguousReservedNumbersCannotBecomeActionable() {
        val items = listOf(201, 201, 1, 1000).mapIndexed { i, id -> ocr("cell", i * 100).copy(id = id) }
        val rejected = ids.assign(page, "w", items) { it.id }
        assertTrue(rejected.none { it.clickable })
        assertEquals(items.size, rejected.map { it.id }.toSet().size)
        val disabled = assign(ocr("点击", 60).copy(enabled = false), ocr("保密", 100).copy(isPassword = true))
        assertTrue(disabled.none { it.clickable })
    }

    private fun visual(marker: Boolean, x: Int = 75, y: Int = if (marker) 509 else 505): UiItem {
        val radius = if (marker) 12 else 32
        val kind = if (marker) SkydiveVisualGrid.Kind.MARKER else SkydiveVisualGrid.Kind.ICON
        val target = SkydiveVisualGrid.Target(54, 809, radius, 5, 0, kind)
        val evidence = SkydiveGridTargets.Cell("s1", 720, 1600, target) { _, _ -> 90 }
        val w = if (marker) 16 else 44
        val h = if (marker) 7 else 20
        return ocr("cell", x, y).copy(className = "VisualCell", resId = "360",
            nl = x - w, nr = x + w, nt = y - h, nb = y + h, visual = evidence)
    }

    private fun pin(item: UiItem) = ids.assign(page, "w", listOf(item)) { 360 }.single()

    @Test fun aMarkerReplacedByAnIconIsUsableWithANewNumberOnly() {
        val dot = pin(visual(true))
        val icon = pin(visual(false))
        assertTrue(icon.clickable && icon.visual != null)
        assertEquals(360, dot.id)
        assertTrue(icon.id >= 1000)
        assertEquals(icon.id, pin(visual(false)).id)
        val next = pin(visual(true))
        assertTrue(next.clickable)
        assertEquals(3, setOf(dot.id, icon.id, next.id).size)
        assertEquals(next.id, pin(visual(true)).id)
    }

    @Test fun aVisualChangeCannotRebindToATranslatedCellOrCaption() {
        val first = pin(visual(false))
        for (bad in listOf(visual(true, 181), visual(true, y = 553),
            visual(true).copy(visual = null), visual(true).copy(resId = "361"),
            visual(true).copy(enabled = false))) {
            val rejected = pin(bad)
            assertFalse(rejected.clickable)
            assertNull(rejected.visual)
            assertEquals(first.id, pin(visual(false)).id)
        }
        val dot = pin(visual(true, x = 83))
        assertTrue(dot.clickable)
        assertFalse(pin(visual(false, x = 91)).clickable)
        assertTrue(pin(visual(false)).clickable)
    }

    @Test fun compactGridKeepsOnlyBoundIdsAndDoesNotInventAnOcrAction() {
        val dot = pin(visual(true))
        val view = SkydiveVirtualCore.formatStructuredTree("sample",720,1600,listOf(dot))
        assertTrue(view.contains("[360] r6c1 dot"))
        val item = visual(false)
        val t = (item.visual as SkydiveGridTargets.Cell).target.copy(kind = SkydiveVisualGrid.Kind.HIGHLIGHT)
        val glyph = SkydiveGridTargets.Cell("s1", 720, 1600, t, "red", "甲") { _, _ -> 90 }
        assertEquals("r6c1 red enlarged ~甲", glyph.shortLabel())
        val unknown = SkydiveGridTargets.Cell("s1", 720, 1600, t, "", "[11]") { _, _ -> 90 }
        assertEquals("r6c1 icon enlarged", unknown.shortLabel())
    }

    private fun boundGrid(): List<UiItem> {
        val array = List(12) { i ->
            SkydiveVisualGrid.Target(110 + i % 4 * 150, 400 + i / 4 * 150, 28, i / 4, i % 4,
                SkydiveVisualGrid.Kind.ICON)
        } + SkydiveVisualGrid.Target(285, 850, 8, 3, 1, SkydiveVisualGrid.Kind.MARKER)
        return SkydiveGridTargets.attach(page, emptyList(), 720, 1600, array) { _, _ -> 95 }
            .also { assertEquals(13, it.size) }
    }

    @Test fun onlyCoordinatesInsideRecognizedCellsRequireVisualBinding() {
        val items = boundGrid()
        for (item in items) {
            assertTrue(SkydiveGridTargets.covers(items, item.nx, item.ny))
            assertTrue(SkydiveGridTargets.covers(items, item.nl, item.nb))
        }
        assertFalse(SkydiveGridTargets.covers(items, 0, 0))
        assertFalse(SkydiveGridTargets.covers(listOf(ocr("button", 100)), 100, 500))
    }

    @Test fun movingOneControlInvalidatesOtherIconsAndMarkersInThatObservation() {
        val controls = boundGrid()
        for (index in listOf(0, 11, 12)) {
            val visual = requireNotNull(controls[index].visual)
            assertTrue(visual.current("s1", 720, 1600) { _, _ -> 95 })
            assertFalse(visual.current("s1", 720, 1600) { x, y ->
                if (x in 240..280 && y in 530..570) 190 else 95
            })
        }
    }

    @Test fun changedMarkerAlsoInvalidatesAnOtherwiseIdenticalIcon() {
        val source = requireNotNull(boundGrid().first().visual)
        assertFalse(source.current("s1", 720, 1600) { x, y ->
            if (x in 280..290 && y in 845..855) 15 else 95
        })
    }

    @Test fun unrelatedAnimationAndSmallGlobalNoiseDoNotInvalidateTheGrid() {
        val source = requireNotNull(boundGrid().first().visual)
        assertTrue(source.current("s1", 720, 1600) { x, y ->
            if (y < 190 || y > 1000 || x == 560 && y == 700) 0 else 99
        })
        assertFalse(source.current("s1", 720, 1600) { x, y ->
            if (x == 110 && y == 400) 105 else 95
        })
        assertFalse(source.current("s2", 720, 1600) { _, _ -> error("stale state") })
        assertFalse(source.current("s1", 1600, 720) { _, _ -> error("rotated") })
    }

    private fun panelItems(light: Boolean, complete: Boolean = true, empty: Boolean = false, noCells: Boolean = false,
        columns: List<Int> = listOf(50, 250, 500, 750, 950)): List<UiItem> {
        val icons = listOf(180, 360, 520, 800).flatMapIndexed { row, y ->
            columns.mapIndexed { col, x ->
                SkydiveVisualGrid.Target(x, y, 22, row, col, SkydiveVisualGrid.Kind.ICON)
            }
        } + SkydiveVisualGrid.Target(450, 425, 8, 5, 5, SkydiveVisualGrid.Kind.MARKER)
        val items = if (empty) emptyList() else listOf(ocr("outside", 54, 703),
            ocr("A short sentence", 440, 430), ocr("one", 310, 557), ocr("two", 680, 557),
            ocr("disabled", 380, 557).copy(clickable = false))
        return SkydiveGridTargets.attach(page, items, 1000, 1000, if (noCells) emptyList() else icons,
            if (noCells) IntArray(1_000_000) else null) { x, y ->
            val value = when {
                x in 210..790 && y in 530..585 -> 125
                x in 446..449 && y in 412..450 -> 55
                x in 135..(if (complete) 865 else 999) && y in 336..625 -> 230
                else -> 87
            }
            if (light) value else 255 - value
        }
    }

    @Test fun coverSuppressesBackgroundAndDoesNotTurnDialogTextIntoSmallDots() {
        for (light in listOf(true, false)) {
            val hits = panelItems(light)
            assertTrue(hits.all { it.visual == null })
            assertEquals(listOf("one", "two"), hits.filter { it.clickable }.map { it.label })
            assertTrue(hits.any { it.label == "A short sentence" && !it.clickable })
            assertTrue(hits.none { it.label == "outside" })
            assertTrue(panelItems(light, empty = true).isEmpty())
        }
    }

    @Test fun dialogStillBlocksInputWhenTheDetectedGridIsOffCenter() {
        for (cols in listOf(listOf(50, 250, 500, 750), listOf(250, 500, 750, 950))) {
            for (light in listOf(true, false)) {
                val hits = panelItems(light, columns = cols)
                assertTrue(hits.none { it.visual != null || it.label == "outside" })
                assertEquals(listOf("one", "two"), hits.filter { it.clickable }.map { it.label })
                assertTrue(panelItems(light, empty = true, columns = cols).isEmpty())
                val band = panelItems(light, complete = false, empty = true, columns = cols)
                assertEquals(17, band.size)
                assertTrue(band.all { it.visual is SkydiveGridTargets.Cell })
            }
        }
    }

    @Test fun anOpenBandWithoutFourEdgesDoesNotSuppressTheGrid() {
        val hits = panelItems(true, complete = false, empty = true)
        assertEquals(21, hits.size)
        assertTrue(hits.all { it.visual is SkydiveGridTargets.Cell })
    }

    @Test fun aBoxedPromptWithNoDetectedCellsStillSuppressesItsBackground() {
        val hits = panelItems(true, noCells = true)
        assertEquals(listOf("one", "two"), hits.filter { it.clickable }.map { it.label })
        assertTrue(hits.none { it.label == "outside" || it.visual != null })
        val ordinary = panelItems(true, complete = false, noCells = true)
        assertTrue(ordinary.any { it.label == "outside" })
    }
}
