// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileScreenLanesTest {
    @Test fun sameConversationWaitsAndCancellationDoesNotLetLaterInputOvertake() = runTest {
        val lanes = MobileScreenLanes()
        val first = MobileScreenOwner("login", "chat-a")
        val release = CompletableDeferred<Unit>()
        val held = async { lanes.withLock(first) { release.await() } }
        runCurrent()
        val queued = async { lanes.withLock(first.copy()) { fail("cancelled input") } }
        runCurrent()
        queued.cancelAndJoin()
        val later = async { lanes.withLock(first) { "next" } }
        val independent = async { lanes.withLock(first.copy(thread = "chat-b")) { "other" } }
        runCurrent()
        assertTrue(independent.isCompleted)
        assertFalse(later.isCompleted)
        assertEquals("other", independent.await())
        release.complete(Unit)
        held.await()
        assertEquals("next", later.await())
    }

    @Test fun legacyClientsRemainSerializedAndReleaseOnFailure() = runTest {
        val lanes = MobileScreenLanes()
        val release = CompletableDeferred<Unit>()
        val held = async { runCatching { lanes.withLock(null) { release.await(); error("test") } } }
        runCurrent()
        val next = async { lanes.withLock(null) { 1 } }
        runCurrent()
        assertFalse(next.isCompleted)
        release.complete(Unit)
        assertTrue(held.await().isFailure)
        assertEquals(1, next.await())
    }
}
