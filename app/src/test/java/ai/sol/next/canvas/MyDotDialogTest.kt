// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MyDotDialogTest {
    private fun opened(): DotRequestGate {
        val gate = DotRequestGate()
        assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.OPEN, true))))
        return gate
    }

    @Test fun noRefreshOrMutationBeforeExplicitOpen() {
        val gate = DotRequestGate()
        for (action in DotAction.entries) {
            assertNull(gate.begin(action, false))
            if (action != DotAction.OPEN) assertNull(gate.begin(action, true))
        }
        val failed = checkNotNull(gate.begin(DotAction.OPEN, true))
        assertTrue(gate.finish(failed, "offline"))
        assertNull(gate.begin(DotAction.REFRESH, true))
        assertNotNull(gate.begin(DotAction.OPEN, true))
    }

    @Test fun oneOperationAtATimeAndNoLateResultsAfterPause() {
        val gate = opened()
        val pending = checkNotNull(gate.begin(DotAction.ASK, true))
        for (action in DotAction.entries) assertNull(gate.begin(action, true))
        assertTrue(gate.interrupt())
        assertTrue(gate.needsRefresh)
        assertNull(gate.begin(DotAction.ASK, true))
        val refresh = checkNotNull(gate.begin(DotAction.REFRESH, true))
        assertFalse(gate.finish(pending))
        assertTrue(gate.accepts(refresh))
        assertTrue(gate.finish(refresh))
        assertFalse(gate.needsRefresh)
        assertNotNull(gate.begin(DotAction.ASK, true))
    }

    @Test fun interruptedReadNeverGrantsConsent() {
        val gate = DotRequestGate()
        val open = checkNotNull(gate.begin(DotAction.OPEN, true))
        assertFalse(gate.interrupt())
        assertFalse(gate.finish(open))
        assertNull(gate.begin(DotAction.ASK, true))
        assertNotNull(gate.begin(DotAction.OPEN, true))
    }

    @Test fun errorAndFailedReconciliationNeverResubmit() {
        for (error in listOf("unsaved", "uncertain", "conflict", "missing", "model", "busy", "offline", "full", "account")) {
            val gate = opened()
            assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.ASK, true)), error))
            assertNull(gate.begin(DotAction.ASK, true))
            assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.REFRESH, true)), "offline"))
            assertTrue(gate.needsRefresh)
            assertNull(gate.begin(DotAction.PROFILE, true))
            assertNull(gate.begin(DotAction.UPDATE, true))
            assertNull(gate.begin(DotAction.OPEN, true))
            assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.REFRESH, true))))
            assertNotNull(gate.begin(DotAction.ASK, true))
        }
    }

    @Test fun staleOwnerMayNeverStartAnAction() {
        val gate = opened()
        for (action in DotAction.entries) assertNull(gate.begin(action, false))
        assertNull(gate.begin(DotAction.OPEN, true))
    }

    @Test fun onlyTheActiveAnswerMayOutliveTheVisibleDotPage() {
        assertTrue(dotRequestMayContinueInBackground(DotAction.ASK))
        for (action in listOf(null, DotAction.OPEN, DotAction.REFRESH, DotAction.PROFILE, DotAction.UPDATE, DotAction.SAVE_REPLY)) {
            assertFalse(dotRequestMayContinueInBackground(action))
        }
    }

    @Test fun discardingReattachedReplyAllowsRefreshAndBlocksResubmissionUntilConfirmed() {
        val gate = DotRequestGate()
        assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.OPEN, true)), "unsaved"))
        assertTrue(gate.needsRefresh)
        assertNull(gate.begin(DotAction.OPEN, true))
        val first = checkNotNull(gate.begin(DotAction.REFRESH, true))
        assertTrue(gate.finish(first, "offline"))
        assertTrue(gate.needsRefresh)
        assertNull(gate.begin(DotAction.ASK, true))
        val second = checkNotNull(gate.begin(DotAction.REFRESH, true))
        assertTrue(gate.finish(second))
        assertFalse(gate.needsRefresh)
        assertNotNull(gate.begin(DotAction.ASK, true))
    }

    @Test fun cancellationRestoresOriginalOnceAndPreservesAnotherDraftVerbatim() {
        val pending = DotItem("id", "整理周报", "", "pending", 123L)
        val cancelled = pending.copy(state = "cancelled")
        val saved = DotBoard("Dot", "", listOf(cancelled))
        assertEquals(pending.text, dotCancelledDraft(pending, saved, ""))
        assertEquals(" 整理周报 ", dotCancelledDraft(pending, saved, " 整理周报 "))
        val existing = "  现有草稿  "
        val merged = dotCancelledDraft(pending, saved, existing)
        assertEquals(existing + "\n\n" + pending.text, merged)
        assertEquals(merged, dotCancelledDraft(cancelled, saved, merged))
        assertEquals(pending.text, dotCancelledDraft(cancelled, saved, ""))
    }

    @Test fun cancellationNeverRecoversAnUnconfirmedOrDifferentTask() {
        val pending = DotItem("id", "整理周报", "", "pending", 123L)
        val cancelled = pending.copy(state = "cancelled")
        for (tasks in listOf(emptyList(), listOf(pending), listOf(cancelled, cancelled),
            listOf(cancelled.copy(id = "other")), listOf(cancelled.copy(text = "other")),
            listOf(cancelled.copy(createdMs = 456L)), listOf(cancelled.copy(answer = "unexpected")),
            listOf(pending.copy(state = "answered", answer = "已生成")))) {
            val error = assertThrows(DotProblem::class.java) {
                dotCancelledDraft(pending, DotBoard("Dot", "", tasks), "keep")
            }
            assertEquals("conflict", error.code)
        }
    }

    @Test fun profileAndDraftLimitsFollowClientUtf16Units() {
        assertTrue(dotCanEdit("🌿".repeat(14), "中".repeat(1200)))
        assertFalse(dotCanEdit("🌿".repeat(14) + "字", ""))
        assertFalse(dotCanEdit("  ", "English"))
        assertFalse(dotCanEdit("Dot", "x".repeat(1201)))
        assertTrue(dotCanSubmit("🌿".repeat(2000), 19, "local"))
        assertFalse(dotCanSubmit("🌿".repeat(2000) + "x", 19, "local"))
        assertFalse(dotCanSubmit("test", 20, "local"))
        assertFalse(dotCanSubmit("test", 0, null))
        assertFalse(dotCanSubmit(" \n", 0, "local"))
    }

    @Test fun taskTransitionsMatchService() {
        assertEquals("cancel", dotTaskAction("pending"))
        assertEquals("done", dotTaskAction("answered"))
        for (state in listOf("cancelled", "done", "unknown")) assertNull(dotTaskAction(state))
    }

    @Test fun chatReceivesOnlyTheOriginalRequestWithoutNormalization() {
        for (state in listOf("pending", "answered", "cancelled", "done")) {
            val item = DotItem("ignored", " 保留原始需求\n\nLine 2 ", "private reply", state, 42L)
            assertEquals(item.text, dotChatDraft(item))
        }
    }

    @Test fun listenerAndDisplayPermissionsAreIndependent() {
        val granted = DotAlertPermissions(listener = true, post = true, app = true, channel = true)
        assertTrue(granted.display)
        assertTrue(granted.copy(listener = false).display)
        assertFalse(granted.copy(post = false).display)
        assertFalse(granted.copy(app = false).display)
        assertFalse(granted.copy(channel = false).display)
        assertTrue(granted.copy(channel = false).listener)
    }
}
