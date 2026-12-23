// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VirtualPoolLeaseTest {
    @Test fun replacementDuringStopIsStartedOnlyAfterRelease() = runTest {
        val count = MutableStateFlow(1)
        val calls = mutableListOf<String>()
        val worker = backgroundScope.launch {
            maintainVirtualPoolLease(count, { calls += "start:$it" }, { error("early renewal") }) {
                if (calls.size == 1) count.value = 2 // New tasks arrive while stop is in progress.
                calls += "released"
            }
        }
        runCurrent()
        count.value = 0
        runCurrent()
        assertEquals(listOf("start:1", "released", "start:2"), calls)
        worker.cancelAndJoin()
        assertEquals(listOf("start:1", "released", "start:2", "released"), calls)
    }

    @Test fun handoffAndCountChangesKeepOneLeaseAndIdleDoesNotRenew() = runTest {
        val count = MutableStateFlow(0)
        val calls = mutableListOf<String>()
        val worker = backgroundScope.launch {
            maintainVirtualPoolLease(count, { calls += "start:$it" }, { calls += "renew" }, { calls += "stop" })
        }
        runCurrent()
        count.value = 1
        runCurrent()
        count.value = 0
        count.value = 1
        runCurrent()
        count.value = 4
        runCurrent()
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(listOf("start:1", "renew"), calls)
        count.value = 0
        runCurrent()
        advanceTimeBy(1_200_000)
        runCurrent()
        worker.cancelAndJoin()
        assertEquals(listOf("start:1", "renew", "stop"), calls)
    }

    @Test fun completedBeforeCollectorRunsNeverStartsAService() = runTest {
        val count = MutableStateFlow(0)
        val worker = backgroundScope.launch {
            maintainVirtualPoolLease(count, { error("late start") }, { error("late renewal") }, { error("extra stop") })
        }
        runCurrent()
        count.value = 1
        count.value = 0
        runCurrent()
        worker.cancelAndJoin()
    }
}
