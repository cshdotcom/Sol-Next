/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SolAudioReadRecoveryTest {
    @Test fun transientZeroReadsWaitThenReopenAfterBoundedBurst() {
        val r = SolLiveVoiceEngine.AudioReadRecovery(maxRetries = 2, maxZeroReads = 2)
        assertEquals(SolLiveVoiceEngine.AudioReadRecovery.ReadDecision.WAIT, r.onRead(0))
        assertEquals(SolLiveVoiceEngine.AudioReadRecovery.ReadDecision.REOPEN, r.onRead(0))
        assertEquals(120L, r.nextBackoffMs())
        assertEquals(240L, r.nextBackoffMs())
        assertNull(r.nextBackoffMs())
    }

    @Test fun successfulReadResetsBurstAndBackoff() {
        val r = SolLiveVoiceEngine.AudioReadRecovery(maxRetries = 2, maxZeroReads = 3)
        r.onRead(-6)
        assertNotNull(r.nextBackoffMs())
        assertEquals(SolLiveVoiceEngine.AudioReadRecovery.ReadDecision.ACCEPT, r.onRead(320))
        assertEquals(120L, r.nextBackoffMs())
    }
}
