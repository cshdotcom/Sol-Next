// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
    @Test fun settingsReturnAndStaleTapShareTheSwitchObserversConnection() = runTest {
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        var state = SolWirelessAdb.WirelessUiState(
            paired = true, wirelessSupported = true, wirelessEnabled = true, isError = true,
        )
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            serviceReady = { false },
            eligible = { state.canRecover(online = false, pairing = false) },
            connect = { current ->
                attempts++
                release.await()
                assertTrue(current())
                true
            },
            onActiveChanged = { state = state.withRecovery(it) },
        )
        recovery.request()
        assertTrue(state.recovering)
        assertFalse(state.isError)
        assertEquals(WirelessPairingGuide.Entry.BUSY, WirelessPairingGuide.entry(false, state.busy, false, true))
        advanceUntilIdle()
        assertEquals(1, attempts)
        recovery.request(skipCooldown = true)
        val tap = async { recovery.joinIfActive() }
        advanceUntilIdle()
        assertFalse(tap.isCompleted)
        assertTrue(state.busy)
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(tap.await())
        assertEquals(1, attempts)
        assertFalse(state.busy)
        assertFalse(state.recovering)
        assertFalse(recovery.joinIfActive())
    }

    @Test fun aSettingsReturnSkipsCooldownButDoesNotResetBackoffOrLeaveTheUiBusy() = runTest {
        var attempts = 0
        val transitions = mutableListOf<Boolean>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            serviceReady = { false },
            eligible = { true },
            connect = { attempts++; false },
            onActiveChanged = { transitions.add(it) },
        )
        recovery.request()
        advanceTimeBy(7_000L)
        assertEquals(3, attempts)
        assertEquals(listOf(true, false), transitions)
        recovery.request()
        advanceTimeBy(7_000L)
        assertEquals(3, attempts)
        recovery.request(skipCooldown = true)
        advanceTimeBy(700L)
        assertEquals(4, attempts)
        recovery.request(skipCooldown = true)
        advanceTimeBy(7_000L)
        assertEquals(6, attempts)
        assertEquals(listOf(true, false, true, false), transitions)
        recovery.invalidate()
    }

    @Test fun simultaneousStartupNetworkAndBinderSignalsShareOneAttempt() = runTest {
        var attempts = 0
        val release = CompletableDeferred<Unit>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            serviceReady = { false },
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
            serviceReady = { false },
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
            serviceReady = { false },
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

    @Test fun failedBurstChecksReadinessWithBackoffAndRecoversWithoutAnotherCallback() = runTest {
        val attempts = mutableListOf<Long>()
        val probes = mutableListOf<Pair<Long, Boolean>>()
        var busy = false
        var failures = 0
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            serviceReady = { allowDiscovery ->
                assertFalse(busy)
                probes.add(testScheduler.currentTime to allowDiscovery)
                probes.size >= 4
            },
            connect = {
                assertTrue(busy)
                attempts.add(testScheduler.currentTime)
                attempts.size == 4
            },
            onActiveChanged = { busy = it },
            exhausted = { failures++ },
        )
        recovery.request()
        advanceTimeBy(7_000L)
        assertEquals(listOf(600L, 2_400L, 6_900L), attempts)
        assertFalse(busy)
        assertFalse(recovery.joinIfActive())
        repeat(10) { recovery.request() }
        advanceTimeBy(29_899L)
        assertTrue(probes.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(36_900L, 96_900L, 216_900L, 456_900L), probes.map { it.first })
        assertEquals(listOf(true, false, false, true), probes.map { it.second })
        assertEquals(listOf(600L, 2_400L, 6_900L, 456_900L), attempts)
        assertEquals(1, failures)
        assertFalse(busy)
    }

    @Test fun passiveRetryAttemptsOnlyOnceThenWaitsLongerAndStopsOnPermissionLoss() = runTest {
        var permission = true
        var attempts = 0
        var probes = 0
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            canWait = { permission },
            serviceReady = { probes++; true },
            connect = { attempts++; false },
        )
        recovery.request()
        advanceTimeBy(96_899L)
        assertEquals(4, attempts)
        assertEquals(1, probes)
        permission = false
        advanceUntilIdle()
        assertEquals(4, attempts)
        assertEquals(1, probes)
        assertFalse(recovery.joinIfActive())
    }

    @Test fun manualAttemptPreemptsPassiveProbeAndCannotRearmAfterInvalidation() = runTest {
        var attempts = 0
        var probes = 0
        val blocked = CompletableDeferred<Unit>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            eligible = { true },
            serviceReady = {
                probes++
                blocked.await()
                true
            },
            connect = { attempts++; false },
        )
        recovery.request()
        advanceTimeBy(37_000L)
        assertEquals(1, probes)
        assertFalse(recovery.joinIfActive())
        val paused = checkNotNull(recovery.pauseWaiting())
        blocked.complete(Unit)
        advanceUntilIdle()
        assertEquals(3, attempts)
        recovery.resumeWaiting(paused)
        assertFalse(recovery.joinIfActive())
        advanceTimeBy(30_001L)
        assertEquals(4, attempts)
        val old = checkNotNull(recovery.pauseWaiting())
        recovery.invalidate()
        recovery.resumeWaiting(old)
        advanceUntilIdle()
        assertEquals(4, attempts)
    }

    @Test fun offlineOrOnlineHelperDuringWaitStopsFurtherProbes() = runTest {
        for (reason in listOf("wifi", "switch", "helper", "pairing", "cancel")) {
            var state = SolWirelessAdb.WirelessUiState(
                paired = true, wirelessSupported = true, wirelessEnabled = true,
            )
            var probes = 0
            var attempts = 0
            val recovery = WirelessRecovery(
                scope = this,
                nowMs = { testScheduler.currentTime },
                eligible = { state.canRecover(state.helperOnline, false) },
                serviceReady = { probes++; true },
                connect = { attempts++; false },
                onActiveChanged = { state = state.withRecovery(it) },
            )
            recovery.request()
            advanceTimeBy(7_000L)
            assertFalse(state.busy)
            when (reason) {
                "wifi" -> state = state.copy(wifiConnected = false)
                "switch" -> state = state.copy(wirelessEnabled = false)
                "helper" -> state = state.copy(helperOnline = true)
                "pairing" -> state = state.copy(paired = false)
                "cancel" -> recovery.invalidate()
            }
            advanceUntilIdle()
            assertEquals(3, attempts)
            assertEquals(0, probes)
            assertFalse(state.busy)
        }
    }

    @Test fun wifiThenWirelessSwitchResumesOnceEvenWhenTheSwitchFlaps() = runTest {
        var attempts = 0
        var state = SolWirelessAdb.WirelessUiState(
            paired = true, wirelessSupported = true, wifiConnected = false, wirelessEnabled = false,
        )
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            serviceReady = { false },
            eligible = { state.canRecover(online = false, pairing = false) },
            connect = { current ->
                assertTrue(current())
                attempts++
                true
            },
        )
        fun change(wifi: Boolean, enabled: Boolean) {
            recovery.invalidate()
            state = state.withNetwork(wifi, enabled, online = false) { it.english }
            recovery.request()
        }
        change(true, false)
        advanceUntilIdle()
        assertEquals(0, attempts)
        change(true, true)
        advanceTimeBy(100L)
        change(true, false)
        advanceUntilIdle()
        assertEquals(0, attempts)
        change(true, true)
        repeat(10) { recovery.request() }
        advanceUntilIdle()
        assertEquals(1, attempts)
    }

    @Test fun newNetworkInvalidatesLateResultsAndAllowsImmediateRecovery() = runTest {
        var attempts = 0
        var failures = 0
        val transitions = mutableListOf<Boolean>()
        lateinit var oldGeneration: () -> Boolean
        val release = CompletableDeferred<Unit>()
        val recovery = WirelessRecovery(
            scope = this,
            nowMs = { testScheduler.currentTime },
            serviceReady = { false },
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
            onActiveChanged = { transitions.add(it) },
        )
        recovery.request()
        advanceUntilIdle()
        assertTrue(oldGeneration())
        recovery.invalidate()
        assertFalse(oldGeneration())
        recovery.request()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(true, false, true, false), transitions)
        assertFalse(oldGeneration())
        assertEquals(2, attempts)
        assertEquals(0, failures)
    }
}
