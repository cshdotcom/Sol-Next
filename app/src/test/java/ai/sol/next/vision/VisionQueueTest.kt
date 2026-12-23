// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.vision

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VisionQueueTest {
    @Test fun fourDisplaysWaitInOrderWithNoWarmupOvertaking() = runBlocking {
        withTimeout(5000L) {
            val queue = VisionQueue { 2 }
            val order = mutableListOf<Int>()
            val gates = List(4) { CompletableDeferred<Unit>() }
            val jobs = gates.mapIndexed { index, gate ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    queue.withPermit { order.add(index); gate.await() }
                }
            }
            assertEquals(listOf(0, 1), order)
            assertFalse(queue.tryPrewarm())
            gates[1].complete(Unit)
            jobs[1].join()
            while (order.size < 3) yield()
            assertEquals(listOf(0, 1, 2), order)
            gates[0].complete(Unit)
            gates[2].complete(Unit)
            gates[3].complete(Unit)
            jobs.joinAll()
            assertEquals(listOf(0, 1, 2, 3), order)
            assertTrue(queue.tryPrewarm())
            queue.release()
        }
    }

    @Test fun cancellationAndDownshiftDoNotLeakOrOverAdmit() = runBlocking {
        withTimeout(5000L) {
            var limit = 2
            val queue = VisionQueue { limit }
            val first = launch(start = CoroutineStart.UNDISPATCHED) { queue.withPermit { awaitCancellation() } }
            val second = launch(start = CoroutineStart.UNDISPATCHED) { queue.withPermit { awaitCancellation() } }
            limit = 1
            val abandoned = launch(start = CoroutineStart.UNDISPATCHED) { queue.withPermit { fail() } }
            val served = CompletableDeferred<Unit>()
            val next = launch(start = CoroutineStart.UNDISPATCHED) { queue.withPermit { served.complete(Unit) } }
            abandoned.cancelAndJoin()
            first.cancelAndJoin()
            yield()
            assertFalse(served.isCompleted)
            second.cancelAndJoin()
            next.join()
            assertTrue(served.isCompleted)
            assertFalse(queue.tryPrewarm())
            limit = 2
            assertTrue(queue.tryPrewarm())
            queue.release()
        }
    }
}
