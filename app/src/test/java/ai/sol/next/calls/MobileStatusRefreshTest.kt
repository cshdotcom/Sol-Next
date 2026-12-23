// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.calls

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileStatusRefreshTest {
    @Test fun startupBurstReadsLatestStateOnlyOnce() = runTest {
        var settings = 0
        val history = mutableListOf<Int>()
        val refresh = MobileStatusRefresh(this, StandardTestDispatcher(testScheduler)) { history.add(settings) }
        repeat(100) { settings++; refresh.request() }
        runCurrent()
        assertEquals(listOf(100), history)
        settings++
        refresh.request()
        runCurrent()
        assertEquals(listOf(100,101), history)
    }

    @Test fun noParallelCallsAndNoLostUpdateDuringRead() = runTest {
        val gate = CompletableDeferred<Unit>()
        val history = mutableListOf<Int>()
        var state = 0
        val refresh = MobileStatusRefresh(this, StandardTestDispatcher(testScheduler)) {
            history.add(state)
            gate.await()
        }
        refresh.request()
        runCurrent()
        repeat(10) { state++; refresh.request() }
        runCurrent()
        assertEquals(listOf(0), history)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(0,10), history)
    }

    @Test fun cancelledReadDoesNotSuppressTheNextRequest() = runTest {
        var calls = 0
        val refresh = MobileStatusRefresh(this, StandardTestDispatcher(testScheduler)) {
            if (++calls == 1) throw CancellationException("cancel")
        }
        repeat(2) { refresh.request(); runCurrent() }
        assertEquals(2, calls)
    }
}
