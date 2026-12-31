// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.LaunchGeometry
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveLaunchGeometryTest {
    private fun canvas(state: String, dx: Int = 0): ScreenRead {
        val r = grid(dx)
        return r.copy(stateId = state, hasCanvasSurface = true, items = r.items.map { it.copy(role = "ocr") })
    }

    private fun SkydiveVirtualCore.CanvasNavigationGate.probe(
        page: ScreenRead, at: Long, epoch: Long = 1, continuous: Boolean = false,
        before: ByteArray? = ByteArray(64), after: ByteArray? = before, endWindow: String = "A"
    ) = observe(page, page.items.firstOrNull(), "A", endWindow,
        VirtualScreenFeed.Frame(epoch, at, before), VirtualScreenFeed.Frame(epoch, at, after), continuous, at)

    @Test fun loadingAllowanceEndsAtTheFirstDispatchedInput() {
        val gate = SkydiveVirtualCore.CanvasNavigationGate()
        org.junit.Assert.assertEquals(15_000L, gate.waitLimit(beforeInput = true))
        org.junit.Assert.assertEquals(3_600L, gate.waitLimit(beforeInput = false))
    }

    @Test fun canvasNeedsIndependentReadsAndMovingStreamsMustAdvance() {
        val gate = SkydiveVirtualCore.CanvasNavigationGate()
        assertFalse(gate.probe(canvas("one"), 10L, continuous = true))
        assertFalse(gate.probe(canvas("one"), 221L, 2))
        assertFalse(gate.probe(canvas("two"), 2550L))
        assertTrue(gate.probe(canvas("three"), 2650L, 3))
        val still = SkydiveVirtualCore.CanvasNavigationGate()
        assertFalse(still.probe(canvas("one"), 10L))
        assertFalse(still.probe(canvas("two"), 45L))
        assertTrue(still.probe(canvas("three"), 205L))
        assertTrue(SkydiveVirtualCore.CanvasNavigationGate().probe(grid(), 0L))
    }

    @Test fun changedCanvasOrLateControlsCannotUseOldProof() {
        val r = canvas("b")
        for (interrupted in listOf(canvas("b", 1), r.copy(pkg = "elsewhere"), r.copy(shellWindowId = 9),
            r.copy(items = r.items.dropLast(1)), r.copy(items = emptyList()),
            r.copy(items = r.items + r.items.last().copy(label = "Loading (99%)", clickable = false)),
            r.copy(items = r.items + r.items.last().copy(label = "正在加载中", clickable = false)))) {
            val gate = SkydiveVirtualCore.CanvasNavigationGate()
            assertFalse(gate.probe(canvas("a"), 0L))
            assertFalse(gate.probe(interrupted, 300L))
            assertFalse(gate.probe(canvas("c"), 520L))
            assertTrue(gate.probe(canvas("d"), 730L))
        }
    }

    @Test fun canvasRejectsChangedPixelsOrWindowDuringRecognition() {
        val gate = SkydiveVirtualCore.CanvasNavigationGate()
        assertFalse(gate.probe(canvas("a"), 10L))
        assertFalse(gate.probe(canvas("b"), 250L, after = ByteArray(64).apply { this[26] = 90 }))
        assertFalse(gate.probe(canvas("c"), 450L))
        assertFalse(gate.probe(canvas("d"), 650L, endWindow = "overlay"))
        assertFalse(gate.probe(canvas("e"), 850L))
        assertFalse(gate.probe(canvas("f"), 1050L, after = null))
        assertFalse(gate.probe(canvas("g"), 1250L))
        assertTrue(gate.probe(canvas("h"), 1450L))
    }

    @Test fun lateProofHasOneBoundedObservationWindow() {
        assertEquals(7100L, LaunchGeometry.secondProofDeadline(1000L, 5900L))
        assertEquals(13000L, LaunchGeometry.secondProofDeadline(1000L, 12950L))
        assertTrue(LaunchGeometry.secondProofDeadline(1000L, 13500L) < 13500L)
    }

    @Test fun explicitTargetWinsOverVirtualDisplayAndOtherMentions() {
        val apps = listOf("dev.reader" to "Paper", "dev.reader.two" to "Paper Notes")
        for (goal in listOf("请在虚拟屏打开 Paper Notes，查看相册", "open Paper Notes and check items",
            "不要打开 Paper，切换到「Paper Notes」", "启动dev.reader.two")) {
            val subject = requireNotNull(SkydiveVirtualCore.launchSubject(goal))
            assertEquals(apps.last(), SkydiveVirtualCore.installedLaunch(subject, apps))
        }
        assertNull(SkydiveVirtualCore.launchSubject("不要打开 Paper"))
        assertNull(SkydiveVirtualCore.launchSubject("把当前页面往下滑"))
    }

    @Test fun unknownAndDuplicateAppNamesDoNotFallBackToAnotherApp() {
        val apps = listOf("dev.a" to "Reader", "dev.b" to "Reader")
        assertNull(SkydiveVirtualCore.installedLaunch("Reader，继续", apps))
        assertNull(SkydiveVirtualCore.installedLaunch("Reader Plus，继续", apps.take(1)))
        assertNull(SkydiveVirtualCore.installedLaunch("ReaderX", apps.take(1)))
        assertEquals(apps.first(), SkydiveVirtualCore.installedLaunch("dev.a，继续", apps))
    }

    private val pkg = "dev.solqa.pace"
    @Test fun compositorMotionOutlastsCachedAccessibilityBounds() {
        val gate = LaunchGeometry(3, pkg)
        val old = grid(dx = 6, dy = 24).copy(displayId = 3)
        val current = grid().copy(displayId = 3)
        val a = ByteArray(64)
        val b = ByteArray(64) { if (it < 8) 100 else 0 }
        assertFalse(gate.observe(old, "w", 0L, pixels = a))
        assertFalse(gate.observe(old, "w", 48L, pixels = a))
        assertFalse(gate.observe(old, "w", 98L, pixels = b))
        assertFalse(gate.observe(current, "w", 125L, pixels = b))
        assertFalse(gate.observe(current, "w", 175L, pixels = b))
        assertTrue(gate.observe(current, "w", 216L, pixels = b))
        assertFalse(gate.matches(old, "w"))
        assertTrue(gate.matches(current, "w"))
    }

    @Test fun ongoingVideoWithStableControlsHasBoundedLaunchLatency() {
        val gate = LaunchGeometry(3, pkg)
        val read = grid().copy(displayId = 3)
        for (i in 0..5) assertFalse(gate.observe(read, "w", 50L * i,
            pixels = ByteArray(64) { if (i % 2 == 0) 0 else 100 }))
        assertTrue(gate.observe(read, "w", 300L, pixels = ByteArray(64)))
    }

    private fun grid(dx: Int = 0, dy: Int = 0): ScreenRead {
        val row = listOf("Alpha", "Bravo", "Charlie", "Delta").mapIndexed { index, label ->
            val x = 250 + 500 * (index % 2) + dx
            val y = 375 + 250 * (index / 2) + dy
            val left = (x - 223).coerceAtLeast(0)
            val right = (x + 223).coerceAtMost(999)
            UiItem(index + 3, "btn", label, "", label.lowercase(), "Button",
                left * 720 / 1000, (y - 110) * 1600 / 1000, right * 720 / 1000, (y + 110) * 1600 / 1000,
                (left + right) / 2, y, left, y - 110, right, y + 110,
                clickable = true, editable = false, checkable = false, checked = false,
                scrollable = false, focused = false, isPassword = false, isWebView = false)
        }
        return ScreenRead(5, pkg, 720, 1600, row, hasWebView = false, sparse = false,
            formattedTree = "", structureSig = "same-coarse-bucket")
    }

    @Test fun repeatedSlideCoordinatesCannotPassBeforeTheSettledRow() {
        for ((x,y) in listOf(42 to 0, 28 to 0, -42 to 0, 18 to 37)) {
            val gate = LaunchGeometry(5, pkg)
            val moving = grid(x,y)
            assertEquals(if (x < 0) 215 else 250 + x, moving.items.first().nx)
            assertEquals(375 + y, moving.items.first().ny)
            if (x == 42) assertEquals(784, moving.items[1].nx)
            if (x == 28) assertEquals(777, moving.items[1].nx)
            for (ms in listOf(0L, 45L, 90L, 120L)) assertFalse(gate.observe(moving, "23.1", ms))
            assertFalse(gate.observe(grid(), "23.1", 145L))
            assertFalse(gate.observe(grid(), "23.1", 190L))
            assertTrue(gate.observe(grid(), "23.1", 245L))
            assertTrue(gate.matches(grid(), "23.1"))
            assertFalse(gate.matches(moving, "23.1"))
        }
    }

    @Test fun evenOnePixelResetsTheWindowDespiteIdenticalBuckets() {
        val gate = LaunchGeometry(5, pkg)
        val first = grid()
        val changed = first.copy(items = first.items.mapIndexed { i, item ->
            if (i == 2) item.copy(bottomPx = item.bottomPx + 1) else item
        })
        assertFalse(gate.observe(first, "a", 0L))
        assertFalse(gate.observe(first, "a", 48L))
        assertFalse(gate.observe(changed, "a", 95L))
        assertFalse(gate.observe(changed, "a", 135L))
        assertTrue(gate.observe(changed, "a", 195L))
        assertFalse(gate.matches(changed, "b"))
        assertFalse(gate.matches(first, "a"))
    }

    @Test fun interruptedOrUnstableLaunchNeverConfirms() {
        val gate = LaunchGeometry(5, pkg)
        val good = grid()
        for (read in listOf(good.copy(pkg = "other"), good.copy(displayId = 0), good.copy(items = emptyList()),
                good.copy(items = good.items.map { it.copy(nx = 970) }))) {
            assertFalse(gate.observe(good, "a", 0L))
            assertFalse(gate.observe(good, "a", 50L))
            assertFalse(gate.observe(read, "a", 100L, true))
            assertFalse(gate.observe(good, "a", 150L))
            assertFalse(gate.observe(good, "b", 200L))
        }
        for (i in 0..28) assertFalse(gate.observe(grid(i), "app", i * 25L, true))
    }

    @Test fun sparseCanvasAndStaticPagesNeedNoAdditionalProducerFrame() {
        val gate = LaunchGeometry(5, pkg)
        val canvas = grid().copy(items = emptyList(), hasCanvasSurface = true)
        assertFalse(gate.observe(canvas, "w", 0L))
        assertFalse(gate.observe(canvas, "w", 50L))
        assertFalse(gate.observe(canvas, "w", 300L))
        assertTrue(gate.observe(canvas, "w", 580L, true))
        val movingClock = grid().items.first().copy(clickable = false, role = "txt", label = "12:01")
        val base = grid()
        assertFalse(gate.observe(base, "w", 800L))
        assertFalse(gate.observe(base, "w", 860L))
        assertTrue(gate.observe(base.copy(items = base.items + movingClock), "w", 900L))
    }

    @Test fun recoveringALateMoveRequiresThreeNewSamplesAndCannotValidateLostControls() {
        val gate = LaunchGeometry(5, pkg)
        for (t in listOf(0L, 55L, 102L)) gate.observe(grid(), "w", t)
        gate.restart()
        assertFalse(gate.matches(grid(), "w"))
        assertFalse(gate.observe(grid().copy(items = emptyList()), "w", 700L, true))
        assertFalse(gate.observe(grid(), "w", 710L))
        assertFalse(gate.observe(grid(), "w", 805L))
        assertTrue(gate.observe(grid(), "w", 844L))
    }

    @Test fun translatedFullWindowIsNotAStableDialog() {
        for ((x, y) in listOf(7 to 0, -6 to 0, 0 to 13, 0 to -15)) {
            assertTrue(LaunchGeometry.translated(768, 1280, x, y, x + 768, y + 1280))
        }
        assertFalse(LaunchGeometry.translated(768, 1280, 0, 0, 768, 1280))
        assertFalse(LaunchGeometry.translated(768, 1280, 0, 36, 768, 1280))
        assertFalse(LaunchGeometry.translated(768, 1280, 62, 95, 703, 912))
        val gate = LaunchGeometry(5, pkg)
        val cached = grid().copy(translatedRoot = true)
        for (t in 0L..800L step 40L) assertFalse(gate.observe(cached, "w", t))
        assertFalse(gate.observe(grid(), "w", 810L))
        assertFalse(gate.observe(grid(), "w", 862L))
        assertTrue(gate.observe(grid(), "w", 900L))
        assertFalse(gate.matches(cached, "w"))
    }

    @Test fun isolatedLateShiftCannotUseTheContinuousVideoFallback() {
        val gate = LaunchGeometry(5, pkg, initiallySettled = false)
        val before = ByteArray(64)
        val after = ByteArray(64) { if (it in 8..15) 125 else 0 }
        val cached = grid(dx = 13)
        for (t in listOf(0L, 55L, 130L, 212L, 282L))
            assertFalse(gate.observe(cached, "w", t, pixels = before))
        assertFalse(gate.observe(cached, "w", 337L, pixels = after))
        assertFalse(gate.observe(cached, "w", 395L, pixels = after))
        assertFalse(gate.observe(grid(), "w", 401L, pixels = after))
        assertFalse(gate.observe(grid(), "w", 470L, pixels = after))
        assertTrue(gate.observe(grid(), "w", 536L, pixels = after))
        assertFalse(gate.matches(cached, "w"))
        assertFalse(LaunchGeometry.sameControls(cached.items, grid().items))
    }

    @Test fun imageEncodingCannotReusePreTransitionProof() {
        val gate = LaunchGeometry(5, pkg)
        val before = ByteArray(64)
        val after = ByteArray(64) { if (it % 8 == 0) 110 else 0 }
        assertFalse(gate.observe(grid(), "w", 0L, pixels = before))
        assertFalse(gate.observe(grid(), "w", 45L, pixels = before))
        assertTrue(gate.observe(grid(), "w", 88L, pixels = before))
        assertTrue(gate.frameCurrent(before))
        assertFalse(gate.frameCurrent(after))
        gate.restart()
        assertFalse(gate.observe(grid(), "w", 150L, pixels = after))
        assertFalse(gate.observe(grid(), "w", 190L, pixels = after))
        assertTrue(gate.observe(grid(), "w", 236L, pixels = after))
        assertTrue(gate.frameCurrent(after))
    }

    @Test fun smallGeometryChangesVetoOffersDespiteEqualCoarseSignatures() {
        val read = grid()
        val changed = read.items.mapIndexed { i, item ->
            if (i == 1) item.copy(rightPx = item.rightPx - 1) else item
        }
        assertFalse(LaunchGeometry.sameControls(read.items, changed))
        assertFalse(LaunchGeometry.sameControls(read.items, read.items.drop(1)))
        assertTrue(LaunchGeometry.sameControls(read.items, read.items))
    }
}
