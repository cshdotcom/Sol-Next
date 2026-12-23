// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualFrameRequestsTest {
    @Test fun burstThroughBothThreadsRefreshesTheLastProducerAfterTheDrain() {
        val gl = ArrayDeque<() -> Unit>()
        val reader = ArrayDeque<() -> Unit>()
        val frames = mutableListOf<Int>()
        var producer = 0
        val requests = VirtualFrameRequests { done ->
            gl.addLast {
                val sampled = producer
                reader.addLast { frames.add(sampled); done() }
            }
        }
        repeat(500) { producer++; requests.request() }
        assertEquals(1, gl.size)
        gl.removeFirst().invoke()
        repeat(500) { producer++; requests.request() }
        assertTrue(gl.isEmpty())
        assertEquals(1, reader.size)
        reader.removeFirst().invoke()
        assertEquals(1, gl.size)
        gl.removeFirst().invoke()
        // A final action while the trailing read is pending must get a new blit.
        producer++
        requests.request()
        reader.removeFirst().invoke()
        gl.removeFirst().invoke()
        reader.removeFirst().invoke()
        assertEquals(listOf(500, 1000, 1001), frames)
        assertTrue(gl.isEmpty() && reader.isEmpty())
    }

    @Test fun concurrentRequestsShareOneTailAndNeverCompleteAnotherDisplaysRead() {
        val work = ConcurrentLinkedQueue<() -> Unit>()
        val requests = VirtualFrameRequests { work.add(it) }
        val other = VirtualFrameRequests { work.add(it) }
        requests.request()
        val first = work.remove()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(1)
            val futures = List(4) {
                pool.submit { start.await(); repeat(1_000) { requests.request() } }
            }
            start.countDown()
            for (future in futures) future.get(5, TimeUnit.SECONDS)
            assertTrue(work.isEmpty())
            other.request()
            val independent = work.remove()
            first()
            val last = work.remove()
            first()
            requests.request()
            independent()
            assertTrue(work.isEmpty())
            last()
            work.remove().invoke()
            assertTrue(work.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun thrownDispatchAndInlineRejectionReleaseOwnershipExactlyOnce() {
        var attempt = 0
        val work = ArrayDeque<() -> Unit>()
        lateinit var requests: VirtualFrameRequests
        requests = VirtualFrameRequests { done ->
            when (++attempt) {
                1 -> error("GL post failed")
                2 -> done()
                3 -> {
                    requests.request()
                    done()
                    error("late failure")
                }
                else -> work.addLast(done)
            }
        }
        assertTrue(runCatching { requests.request() }.isFailure)
        requests.request()
        assertTrue(runCatching { requests.request() }.isFailure)
        requests.request()
        assertEquals(4, attempt)
        work.removeFirst().invoke()
        assertEquals(5, attempt)
        work.removeFirst().invoke()
        assertTrue(work.isEmpty())
    }
}
