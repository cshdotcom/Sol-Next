// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VirtualTaskPauseTest {
    @Test fun handbackWakesOnlyItsOwnDisplayAndNeverNeedsAPollTimer() = runBlocking {
        val a = VirtualTaskPause(true)
        val b = VirtualTaskPause(true)
        val waitA = async(start = CoroutineStart.UNDISPATCHED) { a.awaitHandback() }
        val waitB = async(start = CoroutineStart.UNDISPATCHED) { b.awaitHandback() }
        assertFalse(waitA.isCompleted)
        a.manual = false
        withTimeout(1000) { waitA.await() }
        assertFalse(waitB.isCompleted)
        waitB.cancelAndJoin()
        b.manual = false
        assertTrue(waitB.isCancelled)
    }

    @Test fun immediateReturnBeforeAwaitAndRepeatedPauseAreBothObserved() = runBlocking {
        val signal = VirtualTaskPause()
        repeat(64) {
            signal.manual = true
            signal.manual = false
            signal.awaitHandback()
            signal.manual = true
            val pending = async(start = CoroutineStart.UNDISPATCHED) { signal.awaitHandback() }
            assertFalse(pending.isCompleted)
            signal.manual = false
            withTimeout(1000) { pending.await() }
        }
    }
}
