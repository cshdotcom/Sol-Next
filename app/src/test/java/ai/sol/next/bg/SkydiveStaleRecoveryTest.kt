// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveStaleRecoveryTest {
    private val pkg = "com.sankuai.meituan"
    private val previous = NocaObservationLedger.Observation(
        "s47", 3, pkg, "2455.1|2454.1", "popup", 12, null, 720, 1680, 101,
    )
    private val latest = previous.copy(stateId = "s48", windowSig = "2454.1", structureSig = "page")
    private val target = UiItem(
        1, "btn", "提交订单", "", "checkout", "Button", 42, 43, 142, 63,
        128, 32, 58, 25, 197, 38, clickable = true, editable = false, checkable = false,
        checked = false, scrollable = false, focused = false, isPassword = false, isWebView = false,
    )
    private val page = ScreenRead(
        3, pkg, 720, 1680, listOf(target), hasWebView = false, sparse = true,
        formattedTree = SkydiveVirtualCore.formatStructuredTree(pkg, 720, 1680, listOf(target), stateId = "s48"),
        stateId = "s48", structureSig = "page",
    )

    private val search = target.copy(label = "Search", resId = "search")
    private val oldPage = previous.copy(windowSig = latest.windowSig)
    private val newPage = page.copy(items = listOf(search.copy(id = 8)))

    @Test fun rejectedTapIsNotACompletedStepAndDoesNotGrantAnotherTap() {
        val hint = SkydiveVirtualCore.unsentTarget(oldPage, listOf(search), 1, newPage, latest.windowSig)
        assertEquals(8, hint)
        val reply = SkydiveVirtualCore.staleReply("tap", "changed", newPage, { true }, hint) { null }
        assertFalse(reply.ok)
        assertFalse(reply.delayedTap)
        assertTrue(reply.text.contains("Do not advance"))
        assertTrue(reply.text.contains("same target [8]"))
        assertTrue(reply.text.contains("expected_state=s48"))
        val lost = SkydiveVirtualCore.staleReply("tap", "changed", newPage, { false }, hint) { null }
        assertFalse(lost.text.contains("same target"))
        val batch = SkydiveVirtualCore.staleReply("do_steps", "changed", newPage, { true }, hint) { null }
        assertFalse(batch.text.contains("same target"))
    }

    @Test fun ambiguousOrSensitiveButtonsAndWindowTransitionsNeverGetAHint() {
        fun hint(read: ScreenRead = newPage, old: UiItem = search, win: String = latest.windowSig) =
            SkydiveVirtualCore.unsentTarget(oldPage, listOf(old), 1, read, win)
        assertNull(hint(win = previous.windowSig))
        assertNull(hint(newPage.copy(pkg = "another")))
        assertNull(hint(newPage.copy(displayId = 9)))
        assertNull(hint(newPage.copy(width = 800)))
        assertNull(hint(newPage.copy(items = newPage.items + search)))
        assertNull(hint(newPage.copy(items = listOf(search.copy(resId = "other")))))
        assertNull(hint(newPage.copy(items = newPage.items + search.copy(id = 2, nx = 480,
            nl = 400, nr = 600, label = "Another row owner"))))
        for (item in listOf(target, search.copy(role = "ocr"), search.copy(label = "微信登录"),
            search.copy(isPassword = true), search.copy(checkable = true), search.copy(enabled = false))) {
            assertNull(hint(newPage.copy(items = listOf(item)), item))
        }
    }

    @Test fun movedHitReturnsCurrentTreeWithoutSuggestingANewClick() {
        val old = search.copy(topPx = 66, bottomPx = 86, ny = 45, nt = 39, nb = 51)
        val read = newPage.copy(formattedTree = "current controls, new positions")
        val hint = SkydiveVirtualCore.unsentTarget(oldPage, listOf(old), 1, read, latest.windowSig)
        assertNull(hint)
        val reply = SkydiveVirtualCore.staleReply("tap", "control moved", read, { true }, hint) { "current" }
        assertFalse(reply.ok)
        assertFalse(reply.delayedTap)
        assertEquals("current", reply.imageBase64Jpeg)
        assertTrue(reply.text.contains("tap not sent"))
        assertTrue(reply.text.contains("Do not advance"))
        assertFalse(reply.text.contains("same target"))
        assertTrue(reply.text.endsWith(read.formattedTree))
    }

    @Test fun disappearingMeituanPopupReturnsOneRecoveryTreeAndNoInputGrant() {
        val verdict = NocaObservationLedger.evaluateFreshness(previous, latestStateId = "s47",
            livePkg = pkg, liveWindowSig = latest.windowSig, liveDisplayId = 3)
        assertFalse(verdict.fresh)
        assertTrue(verdict.reason.contains("2455.1|2454.1 -> 2454.1"))
        var captures = 0
        val result = SkydiveVirtualCore.staleReply("tap", verdict.reason, page, { true }) {
            captures++
            "s48-jpeg"
        }
        assertEquals(1, captures)
        assertFalse(result.ok)
        assertFalse(result.delayedTap)
        assertEquals("s48-jpeg", result.imageBase64Jpeg)
        assertTrue(result.batchHeadline().contains(verdict.reason))
        assertTrue(result.batchHeadline().contains("tap not sent"))
        val body = requireNotNull(result.postScreen)
        assertEquals(result.batchHeadline() + "\n" + body, result.text)
        assertTrue(body.contains("expected_state=s48"))
        assertEquals(body.indexOf(page.formattedTree), body.lastIndexOf(page.formattedTree))
        assertTrue(body.endsWith(page.formattedTree))
        assertTrue(body.contains("Never replay prior steps"))
        assertFalse(result.copy(sourceSlot = "v1", sourceDisplay = 3, sourceEpoch = 4,
            sourcePackage = pkg).canFollowScreen(resuming = true))
        assertNull(SkydiveVirtualCore.exactTextTap(page.items, target.label))
        assertFalse(NocaObservationLedger.evaluateFreshness(previous, latestStateId = "s48",
            expectedStateId = "s47", livePkg = pkg, liveWindowSig = latest.windowSig, liveDisplayId = 3).fresh)
    }

    @Test fun recheckBindsObservationToCurrentDisplayPackageWindowAndGeometry() {
        fun valid(obs: NocaObservationLedger.Observation? = latest, read: ScreenRead = page) =
            SkydiveVirtualCore.currentRecovery(read, obs, 3, pkg, "2454.1", 720, 1680)
        assertTrue(valid())
        assertFalse(valid(null))
        assertFalse(valid(previous))
        assertFalse(valid(latest.copy(stateId = "s49")))
        assertFalse(valid(latest.copy(displayId = 4)))
        assertFalse(valid(latest.copy(pkg = "other")))
        assertFalse(valid(latest.copy(windowSig = "2456.1|2454.1")))
        assertFalse(valid(latest.copy(height = 1280)))
        assertFalse(valid(latest.copy(width = 1080)))
        assertFalse(valid(latest.copy(structureSig = "replaced")))
        assertFalse(valid(read = page.copy(displayId = 0)))
        assertFalse(valid(read = page.copy(stateId = "")))
        assertFalse(valid(read = page.copy(pkg = "")))
    }

    @Test fun expiredDuringCaptureWithholdsImageAndTreeAndDoesNotRequestAnotherSnapshot() {
        for (expiresBefore in listOf(false, true)) {
            var valid = !expiresBefore
            var captures = 0
            val result = SkydiveVirtualCore.staleReply("tap", "window changed", page, { valid }) {
                valid = false
                captures++
                "private"
            }
            assertEquals(if (expiresBefore) 0 else 1, captures)
            assertFalse(result.ok)
            assertNull(result.imageBase64Jpeg)
            assertTrue(requireNotNull(result.postScreen).contains("read_screen"))
            assertFalse(result.text.contains("s48"))
            assertFalse(result.text.contains(target.label))
        }
    }

    @Test fun textOnlyModelGetsTheCompleteReasonAndOneTreeEvenOnIntermediateFailure() {
        val reason = "same-app window/overlay changed since s47 (" + "2455.1|".repeat(26) + "2454.1 -> 2454.1)"
        val result = SkydiveVirtualCore.staleReply("do_steps", reason, page, { true }) { null }
        assertTrue(result.batchHeadline().contains(reason))
        assertFalse(result.batchHeadline().contains("UI Tree"))
        assertTrue(requireNotNull(result.postScreen).contains("expected_state=s48"))
        assertNull(result.imageBase64Jpeg)
        val unreadable = page.copy(items = emptyList(), formattedTree = "(empty)")
        val blocked = SkydiveVirtualCore.staleReply("tap", reason, unreadable, { true }) { null }
        assertTrue(blocked.text.contains("takeover"))
        assertFalse(blocked.text.contains("expected_state="))
        assertEquals(160, SkydiveVirtualCore.ToolResult(true, "A".repeat(200)).batchHeadline().length)
    }
}
