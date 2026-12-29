// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ServoInputEpochTest {
    @Test fun manualDownFollowsInFlightCommitAndOldCleanupCannotCancelIt() {
        val events = mutableListOf<String>()
        val queue = ArrayDeque<() -> Unit>()
        val owner = ServoInputEpoch { events += "cancel" }
        val lease = owner.start()!!
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val work = thread {
            lease.send {
                entered.countDown()
                exit.await(2, TimeUnit.SECONDS)
                events += "auto"
                true
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(owner.handoff { queue.addLast(it); true })
        assertTrue(owner.handoff { fail(); false })
        queue.addLast { events += "manual" }
        exit.countDown()
        work.join()
        queue.forEach { it() }
        assertFalse(lease.send { fail(); true })
        lease.cancel()
        lease.close()
        assertEquals(listOf("auto","cancel","manual"), events)
        assertNotNull(owner.start())
    }

    @Test fun earlyFinallyAndRejectedQueueDoNotLeaveDanglingReleases() {
        var released = 0
        val owner = ServoInputEpoch { released++ }
        assertTrue(owner.handoff { fail(); false })
        val lease = owner.start()!!
        assertFalse(owner.handoff { false })
        assertTrue(lease.send { true })
        val queue = mutableListOf<() -> Unit>()
        assertTrue(owner.handoff { queue.add(it) })
        lease.close()
        assertNull(owner.start())
        queue.single()()
        val next = owner.start()!!
        next.send { true }
        lease.close()
        assertEquals(1, released)
        next.close()
        assertEquals(2, released)
    }
}
