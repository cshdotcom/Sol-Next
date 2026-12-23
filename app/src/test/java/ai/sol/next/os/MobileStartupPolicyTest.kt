// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileStartupPolicyTest {
    @Test fun signedOutDoesNotUnpackAndSignOutCancelsPendingWarmup() = runTest {
        val signedIn = MutableStateFlow(false)
        val policy = MobileStartupPolicy()
        var warmups = 0
        var refreshes = 0
        policy.onStart()
        policy.onResume(this, {}, { warmups++ }, { refreshes++ }, { signedIn })
        advanceTimeBy(60_000)
        assertEquals(0, warmups)
        assertEquals(1, refreshes)
        signedIn.value = true
        advanceTimeBy(200)
        signedIn.value = false
        advanceTimeBy(1_000)
        assertEquals(0, warmups)
        signedIn.value = true
        advanceTimeBy(300)
        runCurrent()
        assertEquals(1, warmups)
        assertEquals(1, refreshes)
    }

    @Test fun loginWhilePausedWaitsForResumeAndDoesNotBlockExplicitOpen() = runTest {
        val access = MutableStateFlow(false)
        val policy = MobileStartupPolicy()
        var probes = 0
        var scheduled = 0
        val startup = BundledStartup(MutableStateFlow(SolRuntimeInstall.Status(SolRuntimeInstall.Step.HIDDEN))) {
            probes++
            null
        }
        fun resume() = policy.onResume(this, {}, { scheduled++ }, {}, { access })
        policy.onStart()
        resume()
        runCurrent()
        assertTrue(startup.ensure())
        assertEquals(1, probes)
        policy.onPause()
        access.value = true
        advanceTimeBy(5_000)
        assertEquals(0, scheduled)
        resume()
        advanceTimeBy(300)
        runCurrent()
        assertEquals(1, scheduled)
        startup.warmUp { true }
        assertEquals(1, probes)
    }

    @Test fun waitsForDrawAndIdleThenWarmsOnlyOnce() = runTest {
        val ready = CompletableDeferred<Unit>()
        val policy = MobileStartupPolicy()
        var waits = 0
        var warmups = 0
        var refreshes = 0
        fun resume() = policy.onResume(this, { waits++; ready.await() }, { warmups++ }, { refreshes++ })
        policy.onStart()
        resume()
        resume()
        runCurrent()
        assertEquals(1, waits)
        assertEquals(0, warmups)
        assertEquals(0, refreshes)
        ready.complete(Unit)
        runCurrent()
        assertEquals(0, warmups)
        assertEquals(1, refreshes)
        advanceTimeBy(300)
        runCurrent()
        assertEquals(1, warmups)
        assertEquals(1, refreshes)
        policy.onPause()
        resume()
        runCurrent()
        assertEquals(1, waits)
        policy.onPause()
        policy.onStart()
        resume()
        runCurrent()
        assertEquals(1, warmups)
        assertEquals(2, refreshes)
    }

    @Test fun pauseCancelsPendingCallbackAndResumeRestoresIt() = runTest {
        val original = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val policy = MobileStartupPolicy()
        val events = mutableListOf<String>()
        policy.onStart()
        policy.onResume(this, { original.await() }, { events += "stale" }, { events += "stale" })
        runCurrent()
        policy.onPause()
        original.complete(Unit)
        runCurrent()
        assertTrue(events.isEmpty())
        policy.onResume(this, { next.await() }, { events += "warm" }, { events += "refresh" })
        next.complete(Unit)
        runCurrent()
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("refresh", "warm"), events)
    }

    @Test fun gesturesDelayOnlyAutoPreparationAndPauseCancelsIt() = runTest {
        val policy = MobileStartupPolicy()
        var warmups = 0
        var refreshes = 0
        fun resume() = policy.onResume(this, {}, { warmups++ }, { refreshes++ })
        policy.onStart()
        resume()
        repeat(5) {
            advanceTimeBy(210)
            policy.onInput()
            runCurrent()
            assertEquals(1, refreshes)
            assertEquals(0, warmups)
        }
        policy.onPause()
        advanceTimeBy(1000)
        assertEquals(0, warmups)
        resume()
        advanceTimeBy(300)
        runCurrent()
        assertEquals(1, warmups)
        assertEquals(1, refreshes)
    }

    @Test fun manualFailureIsNotRetriedByAnAutomaticRequestDuringTouch() = runTest {
        val policy = MobileStartupPolicy()
        var attempts = 0
        val startup = BundledStartup(MutableStateFlow(SolRuntimeInstall.Status(SolRuntimeInstall.Step.HIDDEN))) {
            attempts++
            "failed"
        }
        var automatic = false
        policy.onStart()
        policy.onResume(this, {}, { automatic = true }, {})
        advanceTimeBy(220)
        policy.onInput()
        assertFalse(startup.ensure())
        assertEquals(2, attempts)
        advanceTimeBy(300)
        assertFalse(automatic)
        advanceTimeBy(100)
        assertTrue(automatic)
        startup.warmUp { true }
        assertEquals(2, attempts)
    }

    @Test fun immediateWorkspaceOpenRunsBeforeTheDeferredProbeWithoutRepeatingIt() = runTest {
        val ready = CompletableDeferred<Unit>()
        val policy = MobileStartupPolicy()
        var probes = 0
        val startup = BundledStartup(MutableStateFlow(SolRuntimeInstall.Status(SolRuntimeInstall.Step.HIDDEN))) {
            probes++
            null
        }
        var requested = false
        policy.onStart()
        policy.onResume(this, { ready.await() }, { requested = true }, {})
        runCurrent()
        assertTrue(startup.ensure())
        assertFalse(requested)
        assertEquals(1, probes)
        ready.complete(Unit)
        advanceTimeBy(300)
        runCurrent()
        assertTrue(requested)
        startup.warmUp { true }
        assertEquals(1, probes)
    }
}
