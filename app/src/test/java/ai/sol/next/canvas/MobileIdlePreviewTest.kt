// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileIdlePreviewTest {
    private fun compact(
        dismissed: Boolean = false, expanded: Boolean = false, reopened: Boolean = false,
        busy: Boolean = false, recent: Boolean = false, sharing: Boolean = false,
        voice: Boolean = false, takeover: Boolean = false, waiting: Boolean = false,
    ) = compactChatPreview(dismissed, expanded, reopened, busy, recent, sharing, voice, takeover, waiting)

    @Test fun oldScreenDoesNotCoverAReplyOrReappearWhenEnteringAnotherChat() {
        assertTrue(compact())
        assertFalse(holdChatReveal(29, 29, busy = false, voice = false))
        assertTrue(holdChatReveal(30, 29, busy = false, voice = false))
        assertTrue(holdChatReveal(29, null, busy = false, voice = false))
        assertTrue(holdChatReveal(29, 29, busy = true, voice = false))
        assertTrue(holdChatReveal(29, 29, busy = false, voice = true))
    }

    @Test fun transientGapsAreHeldUntilTheTaskSettles() {
        assertFalse(compact(busy = true))
        assertFalse(compact(recent = true))
        assertFalse(compact(busy = true, recent = true))
        assertTrue(compact())
    }

    @Test fun doNotConcealLiveSharingOrUserIntervention() {
        assertFalse(compact(sharing = true))
        assertFalse(compact(voice = true))
        assertFalse(compact(takeover = true))
        assertFalse(compact(waiting = true))
    }

    @Test fun preserveUserChoiceForManualPreviewAndClose() {
        assertFalse(compact(reopened = true))
        assertFalse(compact(expanded = true))
        assertTrue(compact(dismissed = true, busy = true, voice = true, recent = true))
        assertTrue(compact(dismissed = true, reopened = true, expanded = true))
    }
}
