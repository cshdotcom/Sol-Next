// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class MobileScreenTimingTest {
    private fun read(wire: String) = buildJsonObject {
        put("request_id", "private-id")
        put("op", "observe")
        put("frame", wire.substringBefore('\n').substringAfter("frame="))
    }

    @Test fun queueAndAllocationAreSeparateAndNeverIncludePrivateInput() {
        val logs = mutableListOf<String>()
        var clock = 0L
        val timing = MobileScreenTiming({ clock }) { logs.add(it) }
        timing.queued()
        clock += 7_800_000
        timing.acquired()
        clock += 83_500_000
        timing.allocated()
        assertEquals(listOf("allocation_queue_ms=7 allocation_ms=83"), logs)
    }

    @Test fun noWaitForRejectedTokensAndReinspectionDoesNotRestartTheClock() = runTest {
        val logs = mutableListOf<String>()
        var clock = 0L
        val timing = MobileScreenTiming({ clock }) { logs.add(it) }
        val steps = MobileScreenSteps("private-account", "private-id", "chat", timing = timing)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            steps.serve("private-text", {}) { "next" to null }
        }
        assertNull(steps.forDelivery("another"))
        clock += 10_000_000
        val wire = steps.forDelivery("chat")!!
        assertFalse(steps.submit(read("frame=unknown"), "chat").first)
        assertFalse(steps.submit(read(wire), "another").first)
        assertTrue(logs.isEmpty())
        clock += 40_000_000
        assertEquals(wire, steps.forDelivery("chat"))
        clock += 5_000_000
        val reply = steps.submit(read(wire), "chat")
        assertTrue(reply.first)
        assertTrue(steps.submit(read(reply.second), "chat").first)
        assertEquals(listOf("path=SINGLE cli_first_command_ms=45"), logs)
        worker.cancelAndJoin()
    }

    @Test fun internalRefreshDoesNotCountAsTheFirstCliCommand() = runTest {
        val logs = mutableListOf<String>()
        var clock = 0L
        val timing = MobileScreenTiming({ clock }) { logs.add(it) }
        val steps = MobileScreenSteps("private-account", "private-id", "chat", timing = timing)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            steps.serve("private-text", {}) { "next" to null }
        }
        steps.forDelivery("chat")
        clock += 9_000_000
        val refreshed = steps.refreshAfterControl("private-account", "private-id", "chat")!!
        assertTrue(logs.isEmpty())
        clock += 7_000_000
        assertTrue(steps.submit(read(refreshed), "chat").first)
        assertEquals(listOf("path=SINGLE cli_first_command_ms=16"), logs)
        worker.cancelAndJoin()
    }

    @Test fun batchAndPinnedTimersStartOnlyWhenTheFrameIsActuallyHandedOff() = runTest {
        for (pinned in listOf(false, true)) {
            val logs = mutableListOf<String>()
            var clock = 0L
            val timing = MobileScreenTiming({ clock }) { logs.add(it) }
            val source = if (pinned) null else "chat"
            val steps = MobileScreenSteps("private-account", "private-id", source, timing = timing)
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                steps.serve("secret", {}) { "next" to null }
            }
            val wire = steps.current(source)!!
            val batch = steps.batchFrame(source)
            steps.markPromptDelivered("wrong")
            clock += 81_000_000
            if (pinned) steps.markPromptDelivered(wire) else batch!!.delivered()
            clock += 3_000_000
            assertTrue(steps.submit(read(wire), source).first)
            val path = if (pinned) "PINNED" else "BATCH"
            assertEquals(listOf("path=$path cli_first_command_ms=3"), logs)
            worker.cancelAndJoin()
        }
    }

    @Test fun diagnosticSinkFailureDoesNotFailACommand() {
        val timing = MobileScreenTiming({ 1L }) { error("logging disabled") }
        timing.delivered(MobileScreenTiming.Path.BATCH)
        timing.accepted()
        timing.queued()
        timing.acquired()
        timing.allocated()
    }
}
