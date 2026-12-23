// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileWirelessRecoveryTest {
    @Test fun simultaneousStartupNetworkAndBinderSignalsShareOneAttempt() = runTest {
        var attempts = 0
        val release = CompletableDeferred<Unit>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            connect = { current ->
                attempts++
                release.await()
                current()
            },
        )
        repeat(20) { recovery.request() }
        advanceUntilIdle()
        assertEquals(1, attempts)
        repeat(20) { recovery.request() }
        advanceUntilIdle()
        assertEquals(1, attempts)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, attempts)
    }

    @Test fun losingEligibilityDuringInitialDelayPreventsConnection() = runTest {
        var eligible = true
        var attempts = 0
        var failures = 0
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { eligible },
            connect = {
                attempts++
                true
            },
            exhausted = { failures++ },
        )
        recovery.request()
        runCurrent()
        eligible = false
        advanceUntilIdle()
        recovery.request()
        advanceUntilIdle()
        assertEquals(0, attempts)
        assertEquals(0, failures)
    }

    @Test fun failedAttemptThatLosesAuthorizationNeverLoopsOrReportsExhaustion() = runTest {
        var paired = true
        var attempts = 0
        var failures = 0
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { paired },
            connect = {
                attempts++
                paired = false
                false
            },
            exhausted = { failures++ },
        )
        recovery.request()
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertEquals(0, failures)
    }

    @Test fun failedAttemptsBackOffAndRepeatedCallbacksObserveCooldown() = runTest {
        val attempts = mutableListOf<Long>()
        var failures = 0
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            connect = {
                attempts += testScheduler.currentTime
                false
            },
            exhausted = { failures++ },
        )
        recovery.request()
        advanceUntilIdle()
        assertEquals(3, attempts.size)
        assertTrue(attempts[1] > attempts[0])
        assertTrue(attempts[2] - attempts[1] >= attempts[1] - attempts[0])
        assertEquals(1, failures)
        repeat(10) { recovery.request() }
        advanceUntilIdle()
        assertEquals(3, attempts.size)
        assertEquals(1, failures)
        advanceTimeBy(30_001L)
        recovery.request()
        advanceUntilIdle()
        assertEquals(6, attempts.size)
        assertEquals(2, failures)
        recovery.invalidate()
        recovery.request()
        advanceUntilIdle()
        assertEquals(9, attempts.size)
        assertEquals(3, failures)
    }

    @Test fun newNetworkInvalidatesLateResultsAndAllowsImmediateRecovery() = runTest {
        var attempts = 0
        var failures = 0
        lateinit var oldGeneration: () -> Boolean
        val release = CompletableDeferred<Unit>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            connect = { current ->
                attempts++
                if (attempts == 1) {
                    oldGeneration = current
                    release.await()
                }
                current()
            },
            exhausted = { failures++ },
        )
        recovery.request()
        advanceUntilIdle()
        assertTrue(oldGeneration())
        recovery.invalidate()
        assertFalse(oldGeneration())
        recovery.request()
        release.complete(Unit)
        advanceUntilIdle()
        assertFalse(oldGeneration())
        assertEquals(2, attempts)
        assertEquals(0, failures)
    }
}
