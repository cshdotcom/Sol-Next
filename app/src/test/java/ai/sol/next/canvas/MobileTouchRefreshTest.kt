// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class MobileTouchRefreshTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun repeatedModeCallbacksDuringAReadOnlyScheduleOneFreshLookup() = runTest {
        var reads = 0
        val first = CompletableDeferred<Float>()
        val choices = mutableListOf<Float>()
        val modes = MobileModeReads(this, {
            if (++reads == 1) first.await() else 120f
        }) { _, hz -> choices.add(hz) }
        modes.request(1)
        runCurrent()
        repeat(120) { modes.request(1); runCurrent() }
        assertEquals(1, reads)
        first.complete(144f)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(listOf(120f), choices)
        modes.request(1)
        runCurrent()
        assertEquals(3, reads)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun movingOrRemovingTheDisplayInvalidatesTheInFlightReadAndPendingRefresh() = runTest {
        val gate = CompletableDeferred<Float>()
        val published = mutableListOf<Int>()
        val modes = MobileModeReads(this, { if (it == 2) 90f else gate.await() }) { id, _ -> published.add(id) }
        modes.request(1)
        runCurrent()
        modes.request(1)
        modes.request(2)
        runCurrent()
        modes.request(3)
        runCurrent()
        modes.request(3)
        modes.cancel()
        gate.complete(144f)
        runCurrent()
        assertEquals(listOf(2), published)
    }

    @Test fun sharingHoldsTheNativeRateAcrossTouchReleaseButNotPowerSavingOrHeat() {
        val policy = MobileRefreshPolicy(144f)
        policy.displayHz = policy.candidate(1080, 2400, 1080, 2400, 144.00002f)
        policy.thermal = PowerManager.THERMAL_STATUS_NONE
        policy.saving = false
        policy.sharing = true
        policy.gesture = false
        assertEquals(144f, policy.targetHz(), 0f)
        policy.saving = true
        assertEquals(0f, policy.targetHz(), 0f)
        policy.saving = false
        policy.thermal = PowerManager.THERMAL_STATUS_MODERATE
        assertEquals(0f, policy.targetHz(), 0f)
        policy.thermal = PowerManager.THERMAL_STATUS_NONE
        policy.sharing = false
        assertEquals(0f, policy.targetHz(), 0f)
    }

    @Test fun picksAnAdvertisedRateForTheCurrentPanelOnly() {
        val policy = MobileRefreshPolicy(144f)
        fun best(w: Int, h: Int) = maxOf(
            policy.candidate(w, h, 1080, 2400, 120f),
            policy.candidate(w, h, 1080, 2400, 165f),
            policy.candidate(w, h, 1884, 2208, 90f),
        )
        assertEquals(120f, best(1080, 2400), 0f)
        assertEquals(90f, best(1884, 2208), 0f)
        assertEquals(0f, best(1440, 3120), 0f)
        assertEquals(0f, policy.candidate(1, 2, 1, 2, 60f), 0f)
        assertEquals(0f, policy.candidate(1, 2, 1, 2, Float.NaN), 0f)
    }

    @Test fun hotOrPowerSavingCancelsAnOngoingHintImmediately() {
        val policy = MobileRefreshPolicy(144f)
        policy.displayHz = 120f
        policy.gesture = true
        policy.saving = false
        assertEquals(0f, policy.targetHz(), 0f)
        policy.thermal = PowerManager.THERMAL_STATUS_LIGHT
        assertEquals(120f, policy.targetHz(), 0f)
        policy.thermal = PowerManager.THERMAL_STATUS_MODERATE
        assertEquals(0f, policy.targetHz(), 0f)
        policy.thermal = PowerManager.THERMAL_STATUS_NONE
        policy.saving = true
        assertEquals(0f, policy.targetHz(), 0f)
        policy.gesture = false
        policy.saving = false
        assertEquals(0f, policy.targetHz(), 0f)
    }

    @Test fun aNewLifetimeNeverInheritsTheOldPanelsHint() {
        val previous = MobileRefreshPolicy(144f).apply {
            thermal = PowerManager.THERMAL_STATUS_NONE
            saving = false
            displayHz = 144f
            gesture = true
        }
        assertEquals(144f, previous.targetHz(), 0f)
        previous.gesture = false
        assertEquals(0f, previous.targetHz(), 0f)
        val next = MobileRefreshPolicy(144f).apply { gesture = true }
        assertEquals(0f, next.targetHz(), 0f)
    }

    @Test fun skipsDynamicTouchRefreshHintOnColorOsDevices() {
        org.junit.Assert.assertTrue(MobileTouchRefresh.shouldSkipDynamicTouchHint("OPPO", "OPPO"))
        org.junit.Assert.assertTrue(MobileTouchRefresh.shouldSkipDynamicTouchHint("OnePlus", "OnePlus"))
        org.junit.Assert.assertTrue(MobileTouchRefresh.shouldSkipDynamicTouchHint("realme", "realme"))
        org.junit.Assert.assertFalse(MobileTouchRefresh.shouldSkipDynamicTouchHint("samsung", "samsung"))
        org.junit.Assert.assertFalse(MobileTouchRefresh.shouldSkipDynamicTouchHint("Google", "google"))
    }
}
