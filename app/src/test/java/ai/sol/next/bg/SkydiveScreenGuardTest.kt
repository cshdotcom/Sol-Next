// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydiveScreenGuardTest {
    private val guard = SkydiveScreenGuard()
    private val grid = ByteArray(64) { (it * 3).toByte() }
    private val observed = NocaObservationLedger.Observation(
        "s27", 15, "com.tencent.mm", "window", "", 1L, grid, 720, 1600, 0L,
    )
    private fun admit(
        code: String, display: Int = 15, state: String = "s27", image: Boolean = true,
        active: Boolean = true, pkg: String = "com.tencent.mm", win: String = "window",
        now: ByteArray? = grid, ocr: Boolean = false, original: ByteArray? = grid,
    ) = guard.admit(
        display, observed.copy(stateId = state, lumaGrid = original), pkg, win, 720, 1600,
        now, active, image, code, ocr,
    )

    @Test fun missingImageCannotAuthorizeAnActionEvenWithTheCurrentTextState() {
        assertFalse(admit(""))
        guard.issue(15, "s27")
        assertFalse(admit("s27"))
        assertFalse(admit(guard.issue(15, "s27"), image = false))
        assertFalse(admit(guard.issue(15, "s27"), active = false))
        val code = guard.issue(15, "s27")
        assertFalse(admit(code, display = 16))
        assertTrue(admit(code))
        assertFalse(admit(code))
    }

    @Test fun changedOrMissingFrameAndStaleWindowRequireNewEvidence() {
        fun issue() = guard.issue(15, "s27")
        assertFalse(admit(issue(), state = "s28"))
        assertFalse(admit(issue(), win = "dialog"))
        assertFalse(admit(issue(), pkg = "other"))
        assertFalse(admit(issue(), now = null))
        assertFalse(admit(issue(), now = grid.copyOf().also { it[0] = 99 }))
        assertFalse(admit(issue(), now = ByteArray(64), original = ByteArray(64)))
        val stale = issue()
        guard.invalidate(15)
        assertFalse(admit(stale))
    }

    @Test fun currentOcrTargetWorksWithoutImagesButStaleOcrIsBlocked() {
        assertTrue(admit("", image = false, ocr = true))
        assertFalse(admit("", image = false, ocr = true, active = false))
        assertFalse(admit("", image = false, ocr = true, now = ByteArray(64)))
        assertFalse(admit("", image = false, ocr = true, now = null))
    }

    @Test fun emptyTreeDoesNotVerifyRemovalOrFocusLoss() {
        for (spec in listOf(NocaStepExpectation.Spec(gone = "TD"), NocaStepExpectation.Spec(focused = false))) {
            assertFalse(NocaStepExpectation.evaluate(spec, true, null, null, "com.tencent.mm", emptyList()).passed)
        }
        val warning = SkydiveVirtualCore.formatStructuredTree("com.tencent.mm", 720, 1600, emptyList(), stateId = "s27")
        assertTrue("Never guess" in warning && "state=s27" in warning)
        assertFalse("use nx,ny" in warning)
        assertTrue("frame_code" in SkydiveVirtualCore.mcpSchema())
    }

    @Test fun guardedActionsCoverAllPointInputAndKeyOperationsInBatches() {
        val ops = SkydiveScreenGuard.guardedOps
        assertTrue(ops.containsAll(listOf("tap", "double_tap", "long_press", "type_text", "press", "swipe", "scroll", "path_drag", "pinch")))
        assertTrue(SkydiveVirtualCore.ALLOWED_BATCH_OPS.containsAll(ops))
        assertTrue(ops.none { it in listOf("read_screen", "screenshot", "zoom", "open_app", "wait_for") })
    }
}
