// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalScreenTargetTest {
    private val button = UiElement(1, "button", "日程", resourceId = "demo/row",
        bounds = UiBounds(100, 200, 600, 290), clickable = true)
    private val other = UiElement(2, "text", "本周", bounds = UiBounds(40, 70, 250, 130))
    private val home = UiSnapshot(1, 7, pkg = "test.calendar", activity = "Calendar",
        elements = listOf(button, other))
    private val detail = home.copy(snapshotId = 10, activity = "Schedule", elements = listOf(
        button.copy(label = "已安排"), other,
    ))

    private inner class Port(
        val frame: UiSnapshot,
        val fresh: UiSnapshot? = null,
        val blocked: String? = null,
    ) : OsDriverPort {
        val ids = mutableListOf<Int?>()
        var visual = 0
        var delivered = false
        override fun isConnected() = true
        override fun currentForegroundPackage() = frame.pkg
        override fun readUiGraphSummary() = ""
        override suspend fun tap(xNorm: Int, yNorm: Int): String = error("no coordinate fallback")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = error("unexpected swipe")
        override suspend fun openApp(query: String): String = error("unexpected launch")
        override suspend fun globalAction(action: String): String = error("unexpected global action")
        override suspend fun awaitForegroundChange(timeoutMs: Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
            if (includeAnnotatedImage) visual++
            return if (delivered) detail else if (ids.isEmpty()) frame else fresh ?: frame
        }
        override suspend fun groundedClick(
            id: Int?, text: String?, xNorm: Int?, yNorm: Int?, longPress: Boolean, longPressDurationMs: Long,
        ): GroundedActionResult {
            check(id != null && xNorm == null && yNorm == null && text == null)
            ids += id
            if (ids.size == 1 && blocked != null) return GroundedActionResult(false, "blocked", method = blocked)
            delivered = true
            return GroundedActionResult(true, "ok", method = "native_handle")
        }
    }

    private suspend fun runOn(port: Port) = checkNotNull(LocalScreenAgent.run(
        checkNotNull(LocalScreenAgent.parse("点击日程，确认显示已安排")), port,
        LocalActionRanker(), SolSensitiveGuard.SensitivePolicy(), home.pkg, pinnedDisplay = 7,
    ))

    @Test fun sparseNativeButtonNeedsNoVisualProbe() = runBlocking {
        val port = Port(home.copy(elements = listOf(button)))
        assertTrue(runOn(port).verified)
        assertEquals(listOf(1), port.ids)
        assertEquals(0, port.visual)
    }

    @Test fun offsetOcrCaptionInsideItsOnlyMatchingNativeButtonIsOneTarget() = runBlocking {
        val echo = UiElement(3, "text", "日程", bounds = UiBounds(120, 210, 220, 255),
            fromOcr = true, clickable = true)
        val port = Port(home.copy(elements = listOf(echo, button, other)))
        assertTrue(runOn(port).verified)
        assertEquals(listOf(1), port.ids)
        val second = Port(home.copy(elements = listOf(button, other,
            echo.copy(bounds = UiBounds(120, 410, 220, 455)))))
        assertFalse(runOn(second).verified)
        assertTrue(second.ids.isEmpty())
    }

    @Test fun nearbyIndependentSameNameButtonsDoNotCollapseIntoOne() = runBlocking {
        val first = button.copy(bounds = UiBounds(70, 250, 250, 270))
        val nearby = first.copy(id = 3, bounds = UiBounds(70, 272, 250, 292))
        val port = Port(home.copy(elements = listOf(first, nearby, other)))
        val outcome = runOn(port)
        assertFalse(outcome.verified)
        assertFalse(outcome.canContinue)
        assertTrue(port.ids.isEmpty())
    }

    @Test fun keyboardAndConflictingControlsBlockTheTap() = runBlocking {
        val ocr = button.copy(fromOcr = true, bounds = UiBounds(240, 220, 350, 255))
        for (snapshot in listOf(
            home.copy(imeVisible = true, imeTopNorm = 220),
            home.copy(elements = listOf(ocr, button.copy(id = 3, label = "删除"), other)),
            home.copy(elements = listOf(ocr, button.copy(id = 3, enabled = false), other)),
            home.copy(elements = listOf(button, other.copy(id = button.id))),
            home.copy(elements = listOf(button.copy(label = "", hint = "日程并删除"), other)),
        )) {
            val port = Port(snapshot)
            val outcome = runOn(port)
            assertFalse(outcome.verified)
            assertFalse(outcome.canContinue)
            assertTrue(port.ids.isEmpty())
        }
    }

    @Test fun staleHandleCannotMoveToARecycledRowOrChangeSource() = runBlocking {
        val moved = button.copy(id = 4, bounds = UiBounds(100, 500, 600, 590))
        for (next in listOf(
            home.copy(snapshotId = 2, elements = listOf(moved, other)),
            home.copy(snapshotId = 2, elements = listOf(button.copy(fromOcr = true), other)),
            home.copy(snapshotId = 2, widthPx = 2400, heightPx = 1080),
        )) {
            val port = Port(home, next, "stale_handle_blocked")
            assertFalse(runOn(port).verified)
            assertEquals(listOf(1), port.ids)
            assertFalse(port.delivered)
        }
        val occluded = Port(home, home.copy(snapshotId = 2), "target_occluded")
        assertFalse(runOn(occluded).verified)
        assertEquals(listOf(1), occluded.ids)
    }
}
