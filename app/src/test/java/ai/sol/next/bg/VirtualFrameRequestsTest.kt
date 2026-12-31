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

class VirtualFrameDrainsTest {
    @Test fun capturesJoinOnlyAfterTheirOwnBlitAndBeforeReading() {
        val queue = ArrayDeque<Runnable>()
        val results = mutableListOf<Int>()
        var producer = 0
        var reads = 0
        var image = -1
        lateinit var frames: VirtualFrameDrains
        frames = VirtualFrameDrains({ queue.add(it) }) {
            image = producer
            if (++reads == 1) {
                // An action racing the first acquisition must get a second read.
                producer++
                frames.request { ok -> check(ok); results.add(image) }
            }
            true
        }
        repeat(128) {
            producer++
            frames.request { ok -> check(ok); results.add(image) }
        }
        assertEquals(1, queue.size)
        val first = queue.removeFirst()
        first.run()
        assertEquals(List(128) { 128 }, results)
        first.run()
        assertEquals(1, reads)
        assertEquals(1, queue.size)
        queue.removeFirst().run()
        assertEquals(2, reads)
        assertEquals(129, results.last())
        assertEquals(129, results.size)
    }

    @Test fun aBurstRacingTheHandlerAndAnotherDisplayDoesNotStrandAnyone() {
        val queue = ConcurrentLinkedQueue<Runnable>()
        val values = ConcurrentLinkedQueue<Boolean>()
        val frames = VirtualFrameDrains(queue::add) { true }
        val other = VirtualFrameDrains(queue::add) { false }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val futures = List(8) {
                pool.submit {
                    start.await()
                    repeat(16) { frames.request { values.add(it) } }
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            other.request { values.add(it) }
            assertEquals(2, queue.size)
            queue.remove().run()
            assertEquals(128, values.size)
            assertTrue(values.all { it })
            queue.remove().run()
            assertEquals(129, values.size)
            assertEquals(false, values.last())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun closeAndRejectionReleaseEveryWaiterWithoutRunningAStaleRead() {
        val queue = ArrayDeque<Runnable>()
        val results = mutableListOf<Boolean>()
        var accept = false
        var reads = 0
        val frames = VirtualFrameDrains({ queue.add(it); accept }) { ++reads; true }
        frames.request { results.add(it) }
        accept = true
        frames.request { results.add(it) }
        queue.removeFirst().run()
        assertEquals(listOf(false), results)
        frames.request { results.add(it) }
        frames.close()
        frames.close()
        queue.removeFirst().run()
        frames.request { results.add(it) }
        assertEquals(List(4) { false }, results)
        assertEquals(0, reads)
    }

    @Test fun aFailedContinuationDoesNotLoseTheRestOfTheBatch() {
        val queue = ArrayDeque<Runnable>()
        val results = mutableListOf<Boolean>()
        val frames = VirtualFrameDrains({ queue.add(it) }) { true }
        frames.request { results.add(it) }
        frames.request { error("failed to post the next blit") }
        frames.request { results.add(it) }
        assertTrue(runCatching { queue.removeFirst().run() }.isFailure)
        assertEquals(listOf(true, true), results)
        frames.request { results.add(it) }
        queue.removeFirst().run()
        assertEquals(3, results.size)
    }

    @Test fun inlineCompletionAndExceptionAreNotMistakenForAValidFrame() {
        val results = mutableListOf<Boolean>()
        var reads = 0
        val frames = VirtualFrameDrains({ it.run(); false }) {
            if (++reads == 1) error("gone")
            true
        }
        frames.request { results.add(it) }
        frames.request { results.add(it) }
        assertEquals(listOf(false, true), results)
        assertEquals(2, reads)
    }
}
