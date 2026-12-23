// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileTaskWindowTest {
    @Test fun recognitionCannotSubmitControlOrSetupInstructions() {
        val sharing = DockState(sharing = true)
        assertTrue(sharing.allowsSpokenQuestion())
        assertFalse(DockState().allowsSpokenQuestion())
        assertFalse(sharing.copy(control = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(confirm = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(voiceSetup = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(working = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(listening = true).allowsSpokenQuestion())
    }

    @Test fun onlyTheConsumedUneditedDraftIsRemoved() {
        val handoff = DockReturn(false, null, "draft")
        assertTrue(handoff.consumedDraft(null, 4, 4, " draft "))
        assertFalse(handoff.consumedDraft(handoff, 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(DockReturn(true, null, ""), 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 5, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 4, "new text"))
    }
}
