// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobilePreviewActivationTest {
    @Test fun poolOnlyUpdatesNeverOpenTheMainDriver() = runTest {
        val active = MutableStateFlow(false)
        val pool = MutableStateFlow(7)
        val events = mutableListOf<List<Int>>()
        val main = mobileMainDisplayIds(active) { error("idle main driver accessed") }
        val collector = launch {
            combine(main, pool) { id, slot -> listOfNotNull(id, slot) }.toList(events)
        }
        runCurrent()
        pool.value = 8
        runCurrent()
        assertEquals(listOf(listOf(7), listOf(8)), events)
        collector.cancelAndJoin()
        active.value = true
        runCurrent()
        assertEquals(0, active.subscriptionCount.value)
    }

    @Test fun restoredDisplayIsTheFirstEmission() = runTest {
        val id = mobileMainDisplayIds(MutableStateFlow(true)) { flowOf(23) }.first()
        assertEquals(23, id)
    }

    @Test fun firstActivationKeepsCaptureAndSourceChangesLiveAcrossRestarts() = runTest {
        val active = MutableStateFlow(false)
        val source = MutableStateFlow(13)
        val displayed = mutableListOf<Int?>()
        val capture = mutableListOf<Boolean>()
        var bindings = 0
        val listJob = launch {
            mobileMainDisplayIds(active) {
                bindings++
                combine(active, source) { enabled, id -> id.takeIf { enabled } }
            }.toList(displayed)
        }
        val captureJob = launch {
            awaitMobilePreviewActivation(active)
            active.toList(capture)
        }
        runCurrent()
        assertEquals(0, bindings)
        assertEquals(listOf<Int?>(null), displayed)
        assertEquals(emptyList<Boolean>(), capture)
        active.value = true
        runCurrent()
        source.value = 14
        runCurrent()
        active.value = false
        runCurrent()
        source.value = 15
        runCurrent()
        active.value = true
        runCurrent()
        assertEquals(1, bindings)
        assertEquals(listOf(null, 13, 14, null, 15), displayed)
        assertEquals(listOf(true, false, true), capture)
        listJob.cancelAndJoin()
        captureJob.cancelAndJoin()
    }
}
