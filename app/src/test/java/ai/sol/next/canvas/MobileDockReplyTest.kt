// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileDockReplyTest {
    private val asking = DockState(sharing = true, listening = true, working = true)

    @Test fun liveQuestionIncludesTheTemporaryFoldWhileCapturingTheScreen() {
        val reply = Job()
        assertTrue(asking.copy(open = false).awaitingSpokenReply(reply))
        assertTrue(asking.copy(open = true).awaitingSpokenReply(reply))
        reply.complete()
        assertFalse(asking.awaitingSpokenReply(reply))
    }

    @Test fun aCancelledReplyOrOneShotDictationCannotExtendTheVoiceSession() {
        val reply = Job()
        assertFalse(asking.awaitingSpokenReply(null))
        assertFalse(DockState(listening = true).awaitingSpokenReply(reply))
        assertFalse(asking.copy(control = true).awaitingSpokenReply(reply))
        assertFalse(asking.copy(confirm = true).awaitingSpokenReply(reply))
        assertFalse(asking.copy(listening = false).awaitingSpokenReply(reply))
        assertFalse(asking.copy(sharing = false).awaitingSpokenReply(reply))
        assertFalse(asking.copy(working = false).awaitingSpokenReply(reply))
        reply.cancel()
        assertFalse(asking.awaitingSpokenReply(reply))
    }
}
