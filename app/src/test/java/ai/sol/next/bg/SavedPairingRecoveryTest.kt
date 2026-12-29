// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.os.SolBootCompletedReceiver
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SavedPairingRecoveryTest {
    @Test fun onlyBootAndAnUpgradeRefreshTheSavedSession() {
        assertTrue(SolBootCompletedReceiver.restoresPairing(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(SolBootCompletedReceiver.restoresPairing(Intent.ACTION_MY_PACKAGE_REPLACED))
        for (action in listOf(null, "", Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_PACKAGE_REPLACED)) {
            assertFalse(SolBootCompletedReceiver.restoresPairing(action))
        }
    }

    @Test fun delayedServiceCanComeOnlineWithoutAnotherNetworkChange() = runTest {
        var probes = 0
        var connects = 0
        val r = WirelessRecovery(this, { testScheduler.currentTime }, { true },
            { current -> assertTrue(current()); connects++; true },
            serviceReady = { allow -> allow && ++probes == 3 })
        repeat(8) { r.awaitService() }
        runCurrent()
        assertFalse(r.joinIfActive())
        advanceTimeBy(13_999)
        assertEquals(0, connects)
        advanceTimeBy(2)
        assertEquals(1, connects)
        assertEquals(3, probes)
        assertFalse(r.joinIfActive())
    }

    @Test fun forgettingOrGoingOfflineDuringDiscoveryStopsTheOldAttempt() = runTest {
        var paired = true
        val discovery = CompletableDeferred<Boolean>()
        var connects = 0
        val r = WirelessRecovery(this, { testScheduler.currentTime }, { paired },
            { connects++; true }, serviceReady = { discovery.await() })
        r.awaitService()
        advanceTimeBy(2_001)
        paired = false
        discovery.complete(true)
        r.onForeground()
        runCurrent()
        assertEquals(0, connects)
        assertFalse(r.joinIfActive())
    }

    @Test fun resumeDoesNotRestartAnActiveConnection() = runTest {
        var connects = 0
        val gate = CompletableDeferred<Boolean>()
        val r = WirelessRecovery(this, { testScheduler.currentTime }, { true },
            { connects++; gate.await() }, serviceReady = { true })
        r.onForeground()
        advanceTimeBy(601)
        repeat(10) { r.onForeground(); r.awaitService() }
        assertEquals(1, connects)
        gate.complete(true)
        runCurrent()
        assertFalse(r.joinIfActive())
    }

    @Test fun repeatedResumeDoesNotStarveAnEarlyReadinessProbe() = runTest {
        var connects = 0
        val r = WirelessRecovery(this, { testScheduler.currentTime }, { true },
            { connects++; true }, serviceReady = { true })
        r.awaitService()
        repeat(10) { r.onForeground(); advanceTimeBy(199) }
        assertEquals(0, connects)
        advanceTimeBy(11)
        assertEquals(1, connects)
    }

    @Test fun cancellationAndDelayedProbeNeverCompeteWithManualPairing() = runTest {
        var connects = 0
        val r = WirelessRecovery(this, { testScheduler.currentTime }, { true },
            { connects++; true }, serviceReady = { true })
        r.awaitService()
        runCurrent()
        assertNotNull(r.pauseWaiting())
        advanceTimeBy(10_000)
        assertEquals(0, connects)
        r.awaitService()
        r.invalidate()
        advanceTimeBy(10_000)
        assertEquals(0, connects)
    }
}
