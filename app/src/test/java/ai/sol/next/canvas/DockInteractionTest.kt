// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.WallDraft
import org.junit.Assert.*
import org.junit.Test

class DockInteractionTest {
    private val slot = SlotView("first", 1, "screen", "work", "example", 12,
        "shell_vd", "running", false, "one", taskActive = true, controlEpoch = 11,
        previewEpoch = 3, contentReady = true)
    private val taken = slot.copy(controlEpoch = 12, status = "human_takeover", humanTakeover = true)
    private val first = dockScreens(listOf(slot)).single()
    private val second = first.copy(key = "second", display = 13, number = 2)
    private val both = listOf(first, second)
    private val panel = DockState(open = true, monitor = first, screens = both, grid = true)

    @Test fun takeoverHandoffAcceptsExactlyTheNextManualLease() {
        val receipt = checkNotNull(first.afterTakeover(taken))
        assertTrue(receipt.owns(taken))
        assertFalse(first.owns(taken))
        for (wrong in listOf(taken.copy(id="other"), taken.copy(displayId=4), taken.copy(previewEpoch=4),
            taken.copy(humanTakeover=false), taken.copy(controlEpoch=11), taken.copy(controlEpoch=14),
            taken.copy(status="running"))) assertNull(first.afterTakeover(wrong))
    }

    @Test fun editorRoutesOnlyToVisibleRunningTarget() {
        assertTrue(panel.canSubmitEditor)
        assertEquals(first, panel.guideFromEditor())
        for (s in listOf(panel.copy(monitor=null), panel.copy(screens=listOf(second)), panel.copy(open=false),
            panel.copy(working=true), panel.copy(preparingVoice=true), panel.copy(confirm=true),
            panel.copy(liveVoice=DockSkydiveState(active=true, target=first)))) assertFalse(s.canSubmitEditor)
        for (changed in listOf(first.copy(waiting=true), first.copy(shielded=true), first.copy(manual=true),
            first.copy(active=false), first.copy(guidance=false))) {
            assertFalse(panel.copy(monitor=changed, screens=listOf(changed)).canSubmitEditor)
        }
        assertFalse(DockState(open=true, confirm=true, freefall=true).canSubmitEditor)
    }

    @Test fun pressingAnOldButtonCannotAffectTheReboundPanel() {
        assertTrue(panel.sameControls(panel.copy(monitor=first.copy(status="第二步"))))
        for (s in listOf(panel.copy(monitor=second), panel.copy(monitor=first.copy(revision=12)),
            panel.copy(monitor=first.copy(generation=4)), panel.copy(monitor=first.copy(waiting=true)),
            panel.copy(open=false), panel.copy(control=true), panel.copy(working=true),
            panel.copy(liveVoice=DockSkydiveState(active=true, target=first))))
            assertFalse(panel.sameControls(s))
    }

    @Test fun switchingWorkersNeverCopiesChatOrTheOtherDraft() {
        val editor = DockDrafts()
        assertEquals("", editor.switch(first, both) { "chat" })
        assertNull(editor.switch(first.copy(generation=4), both) { error("repaint read the draft") })
        assertEquals("", editor.switch(second, both) { "one" })
        assertEquals("one", editor.switch(first, both) { "two" })
        val next = second.copy(revision=13)
        assertEquals("", editor.switch(next, listOf(first, next)) { "one-a" })
        assertEquals("chat", editor.switch(null, both) { "three" })
        editor.reset()
        assertEquals("", editor.switch(first, both) { "" })
    }

    @Test fun lateGuidanceCannotClearAnotherEditorOrResurrectASentDraft() {
        val drafts = DockDrafts()
        drafts.switch(first, both) { "" }
        val sent = drafts.version
        drafts.switch(second, both) { "same" }
        assertFalse(drafts.delivered(sent))
        assertEquals("", drafts.switch(first, both) { "same" })
        assertEquals("same", drafts.switch(second, both) { "" })
        val previous = drafts.version
        drafts.edited()
        assertFalse(drafts.delivered(previous))
        assertTrue(drafts.delivered(drafts.version))
    }

    @Test fun interruptedManualWriteKeepsTextAndDuplicateSubmitIsIgnored() {
        val draft = WallDraft(taken.id, "  中文 A  ")
        assertNull(draft.begin(slot))
        val send = checkNotNull(draft.begin(taken))
        assertEquals("  中文 A  ", send.text)
        assertNull(draft.begin(taken))
        assertFalse(draft.finish(send, false, taken))
        assertEquals(send.text, draft.text)
        val retry = checkNotNull(draft.begin(taken))
        assertFalse(draft.finish(send, true, taken))
        assertTrue(draft.sending)
        assertTrue(draft.finish(retry, true, taken))
        assertEquals("", draft.text)
    }

    @Test fun lateResultCannotClearAnEditOrAnotherScreen() {
        val draft = WallDraft(taken.id, "A")
        val send = checkNotNull(draft.begin(taken))
        draft.edit("B")
        draft.edit("A")
        assertFalse(draft.finish(send, true, taken))
        for (wrong in listOf(taken.copy(id="x"), taken.copy(controlEpoch=13),
            taken.copy(previewEpoch=4), null)) {
            assertFalse(draft.finish(checkNotNull(draft.begin(taken)), true, wrong))
            assertEquals("A", draft.text)
        }
    }

    @Test fun foldingFollowsOnlyANewerPreviewOfTheSameWorkerAndFrameStream() {
        val frames = kotlinx.coroutines.flow.MutableStateFlow(1)
        val next = first.copy(generation=5)
        val folded = DockState(tracked=first, screens=listOf(next))
        assertNull(folded.currentTracked())
        assertEquals(next, folded.resolveFolded(frames) { frames })
        assertNull(folded.resolveFolded(frames) { kotlinx.coroutines.flow.MutableStateFlow(1) })
        assertNull(folded.resolveFolded(null) { frames })
        for (wrong in listOf(next.copy(revision=13), next.copy(display=34), next.copy(shielded=true),
            next.copy(active=false), next.copy(generation=1), next.copy(manual=true))) {
            assertNull(folded.copy(screens=listOf(wrong)).resolveFolded(frames) { frames })
        }
    }

    @Test fun verifiedRotationOnlyKeepsTheCallNotTheCommand() {
        val rotated = slot.copy(previewEpoch=4)
        assertTrue(MobileVoiceRules.sameCall(rotated, slot, true))
        assertFalse(MobileVoiceRules.sameTurn(rotated, slot))
        assertFalse(MobileVoiceRules.sameCall(rotated, slot, false))
        for (changed in listOf(rotated.copy(displayId=8), rotated.copy(task="other"),
            rotated.copy(controlEpoch=12), rotated.copy(waitingForConfirmation=true),
            rotated.copy(isSecureProtected=true), rotated.copy(previewEpoch=1))) {
            assertFalse(MobileVoiceRules.sameCall(changed, slot, true))
        }
    }
}
