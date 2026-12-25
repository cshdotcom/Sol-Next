// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileTaskWindowTest {
    @Test fun failedQuestionCannotReplaceALaterEditOrResurrectAnErasedDraft() {
        assertTrue(canRestoreDockQuestion(10, 10, ""))
        assertFalse(canRestoreDockQuestion(10, 10, "new"))
        assertFalse(canRestoreDockQuestion(10, 11, ""))
        assertFalse(canRestoreDockQuestion(10, 11, " "))
        assertTrue(DockState(status="提问未完成，可编辑后重试",answer="HTTP 429").phase == DockPhase.ERROR)
    }

    @Test fun explicitOpenSurvivesALateForegroundEventAndFoldKeepsTheBackgroundShortcut() {
        val dock = DockVisibility()
        val idle = DockState()
        dock.open(inApp = false)
        dock.update(inApp = true, preference = true)
        assertTrue(dock.visible(idle))
        dock.hideInApp()
        assertFalse(dock.visible(idle))
        dock.update(inApp = false, preference = true)
        assertTrue(dock.visible(idle))
        dock.update(inApp = true, preference = true)
        assertFalse(dock.visible(idle))
    }

    @Test fun explicitOffSurvivesForegroundChangesAndOnlyAUserOpenShowsThePanelAgain() {
        val dock = DockVisibility()
        dock.open(inApp = true)
        for (foreground in listOf(true, false, true, false)) {
            dock.update(inApp = foreground, preference = false)
            assertFalse(dock.showInApp)
            assertFalse(dock.visible(DockState()))
            assertFalse(dock.visible(DockState(sharing = true)))
        }
        dock.open(inApp = true)
        assertTrue(dock.visible(DockState()))
    }

    @Test fun foregroundRetainsTheOnlyStopControlUntilShareOrTakeoverEnds() {
        val dock = DockVisibility()
        dock.update(inApp = true, preference = true)
        assertTrue(dock.visible(DockState(sharing = true)))
        assertTrue(dock.visible(DockState(control = true)))
        assertFalse(dock.visible(DockState()))
    }

    @Test fun returnsBelongToOneLoginAndCannotFollowAnAccountSwitch() {
        val owner = "a" to 12L
        assertTrue(dockOwnsLogin(owner, "a" to 12L))
        assertFalse(dockOwnsLogin(owner, "b" to 12L))
        assertFalse(dockOwnsLogin(owner, "a" to 13L))
        assertFalse(dockOwnsLogin(owner, null))
        assertFalse(dockOwnsLogin(null, null))
        assertFalse(dockOwnsLogin("" to 1L, "" to 1L))
    }

    @Test fun onlyIdleAuthorizedSharingCanSendSpokenQuestions() {
        val sharing = DockState(sharing = true)
        assertTrue(sharing.allowsSpokenQuestion())
        assertFalse(DockState().allowsSpokenQuestion())
        assertFalse(sharing.copy(control = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(confirm = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(preparingVoice = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(working = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(listening = true).allowsSpokenQuestion())
    }

    @Test fun voiceButtonAndCaptureModeAgreeEvenWhenTheDraftChanges() {
        val shared = DockState(sharing = true)
        val control = DockState(control = true, working = true)
        assertEquals(DockVoiceMode.SHARE, shared.voiceMode(""))
        assertEquals(DockVoiceMode.STEER, control.voiceMode(null))
        for (state in listOf(shared, control)) {
            assertEquals("实时语音", state.micLabel(""))
            assertEquals("听写", state.micLabel("draft"))
            assertEquals(DockVoiceMode.DICTATE, state.voiceMode("draft"))
            assertEquals("取消连接", state.copy(preparingVoice = true).micLabel(""))
            assertEquals("结束语音", state.copy(listening = true).micLabel(""))
        }
        for (state in listOf(DockState(), shared.copy(confirm = true), control.copy(confirm = true))) {
            assertEquals("听写", state.micLabel(""))
            assertEquals(DockVoiceMode.DICTATE, state.voiceMode(""))
        }
    }

    @Test fun permissionAndServiceCallbacksAreBoundToTheOriginalVoiceTurn() {
        val share = DockState(sharing = true)
        val request = DockVoiceRequest(DockVoiceMode.SHARE, 1, 2L, 3L, 4L)
        assertTrue(request.current(share, 1, 2, 3, 4))
        assertFalse(request.current(share, 9, 2, 3, 4))
        assertFalse(request.current(share, 1, 9, 3, 4))
        assertFalse(request.current(share, 1, 2, 9, 4))
        assertFalse(request.current(share, 1, 2, 3, 9))
        assertFalse(request.current(share.copy(confirm = true), 1, 2, 3, 4))
        assertFalse(request.current(share.copy(listening = true), 1, 2, 3, 4))
        assertFalse(request.current(share.copy(working = true), 1, 2, 3, 4))
        assertFalse(request.current(share.copy(control = true), 1, 2, 3, 4))
        assertFalse(request.current(DockState(), 1, 2, 3, 4))
        val steering = DockVoiceRequest(DockVoiceMode.STEER, 1, 2, 0, 4)
        assertTrue(steering.current(DockState(control = true, working = true), 1, 2, 0, 4))
        assertFalse(steering.current(DockState(), 1, 2, 0, 4))
    }

    @Test fun aFoldedConfirmationStillOnlyDictatesAfterPermission() {
        val confirmation = DockState(open = true, sharing = true, confirm = true)
        val request = DockVoiceRequest(confirmation.voiceMode(""), 3, 5, 7, 9)
        val folded = confirmation.copy(confirm = false, open = false)
        assertEquals(DockVoiceMode.SHARE, folded.voiceMode(""))
        assertTrue(request.current(folded, 3, 5, 7, 9))
        assertEquals(DockVoiceMode.DICTATE, request.mode)
    }

    @Test fun onlyTheConsumedUneditedDraftIsRemoved() {
        val handoff = DockReturn(false, null, "draft")
        assertFalse(handoff.consumedDraft(null, 4, 4, "draft"))
        assertFalse(handoff.acceptDraft { false })
        assertFalse(handoff.consumedDraft(null, 4, 4, "draft"))
        assertTrue(handoff.acceptDraft { it == "draft" })
        assertTrue(handoff.acceptDraft { error("already accepted") })
        assertTrue(handoff.consumedDraft(null, 4, 4, " draft "))
        assertFalse(handoff.consumedDraft(handoff, 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(DockReturn(true, null, ""), 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 5, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 4, "new text"))
    }
}
