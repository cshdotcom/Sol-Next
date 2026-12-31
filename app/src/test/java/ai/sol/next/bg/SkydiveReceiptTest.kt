// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkydiveReceiptTest {
    private val label = SkydiveVirtualCore.UiItem(
        1, "txt", "第 2 页", "", "", "TextView", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = false, editable = false, checkable = false, checked = false,
        scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val next = label.copy(label = "第 3 页")
    private val before = SkydiveVirtualCore.ScreenRead(2, "example", 720, 1280, listOf(label), false,
        sparse = false, formattedTree = "")
    private val after = before.copy(items = listOf(next))
    private val spec = NocaStepExpectation.Spec(pkg = before.pkg, changed = true, text = next.label, gone = label.label)

    @Test fun exactReplacementOnASingleSurface() {
        val receipt = checkNotNull(SkydiveReceipt.prepare(before, spec))
        assertTrue(receipt.observed(after))
        for (invalid in listOf(before, after.copy(width = 888), after.copy(height = 800),
            after.copy(displayId = 7), after.copy(pkg = "other"), after.copy(hasWebView = true),
            after.copy(hasCanvasSurface = true), after.copy(items = listOf(next, next)),
            after.copy(items = listOf(next, label)), after.copy(items = listOf(next, label.copy(label = "旧第 2 页"))),
            after.copy(items = listOf(next, next.copy(label = "其他", hint = label.label))))) {
            assertFalse(receipt.observed(invalid))
        }
        for (invalid in listOf(next.copy(isPassword = true), next.copy(isWebView = true), next.copy(role = "ocr"),
            next.copy(editable = true), next.copy(clickable = true), next.copy(enabled = false),
            next.copy(label = "第 3 页?"), next.copy(rightPx = 0))) {
            assertFalse(receipt.observed(after.copy(items = listOf(invalid))))
        }
    }

    @Test fun rejectAmbiguousInputsAndComplexExpectations() {
        for (invalid in listOf(null, spec.copy(pkg = ""), spec.copy(pkg = "elsewhere"), spec.copy(changed = false),
            spec.copy(text = ""), spec.copy(gone = ""), spec.copy(text = label.label),
            spec.copy(focused = true), spec.copy(anyText = listOf("任意")), spec.copy(text = "页"),
            spec.copy(regionChanged = NocaStepExpectation.RegionBox(10, 10, 200, 200)))) {
            assertNull(SkydiveReceipt.prepare(before, invalid))
        }
        assertNull(SkydiveReceipt.prepare(after, spec))
        assertNull(SkydiveReceipt.prepare(before.copy(items = listOf(label, next)), spec))
        assertNull(SkydiveReceipt.prepare(before.copy(items = listOf(label, label)), spec))
    }

    @Test fun unchangedLumaRequiresNewFrameAndUninterruptedWindow() = runBlocking {
        suspend fun run(result: Boolean, window: String = "1", advance: Boolean = true): Pair<Boolean, Int> {
            val frames = MutableStateFlow(5L)
            var clock = -20L
            var checks = 0
            val settled = SkydiveFrameGrid.awaitSettle(1L, ByteArray(64), beforeWindowSig = "1",
                minWaitMs = 24, maxWaitMs = 240, frameSequence = frames, nowMs = { clock += 20; clock },
                snapshotProvider = { if (advance) frames.value++; 1L to ByteArray(64) },
                windowSigProvider = { window }, expectedTransition = {
                    assertTrue(clock >= 24)
                    checks++
                    result
                })
            return settled.changed to checks
        }
        assertEquals(true to 1, run(true))
        assertEquals(false to 2, run(false))
        assertEquals(false to 0, run(true, advance = false))
        assertEquals(false to 0, run(true, window = ""))
        assertEquals(0, run(true, window = "2").second)
    }
}
