// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileOtaRefreshTest {
    @Test fun foregroundCheckDoesNotRequireRestart() {
        assertTrue(MobileOtaRefresh.due(0L, null, false, false))
        assertFalse(MobileOtaRefresh.due(120_999L, 1_000L, false, false))
        assertTrue(MobileOtaRefresh.due(121_000L, 1_000L, false, false))
        assertFalse(MobileOtaRefresh.due(30_999L, 1_000L, false, false, resumed = true))
        assertTrue(MobileOtaRefresh.due(31_000L, 1_000L, false, false, resumed = true))
    }

    @Test fun aFailedCheckIsIndependentOfCachedSuccess() {
        for (hasApk in listOf(false, true)) {
            assertFalse(MobileOtaRefresh.due(500L, 200L, true, hasApk))
            assertTrue(MobileOtaRefresh.due(500L, 200L, true, hasApk, reconnected = true))
            assertTrue(MobileOtaRefresh.due(30_200L, 200L, true, hasApk))
        }
        assertFalse(MobileOtaRefresh.due(40_000L, 200L, false, false, reconnected = true))
    }

    @Test fun anAvailableReleaseWithNoApkCanRetryBeforeTheNextBackgroundCheck() {
        assertTrue(MobileOtaRefresh.due(121_000, 1, false, hasApk = false))
        assertFalse(MobileOtaRefresh.due(600_000, 1, false, true))
        assertTrue(MobileOtaRefresh.due(600_001, 1, false, true))
        assertFalse(MobileOtaRefresh.due(600_000, 1, false, true, resumed = true))
    }

    @Test fun newBuildCanBeFoundWithoutChangingTheDisplayedVersion() {
        val body = """{
            "packageName":"ai.sol.next","versionCode":1116,"versionName":"0.3.9",
            "arm64Url":"https://dl.solnext.app/v0.3.9/Sol-Next-v0.3.9-build.1116-arm64.apk",
            "arm64Sha256":"${"b".repeat(64)}","arm64SizeBytes":595081419
        }"""
        fun check(installed: Int) =
            MobileOtaPolicy.parse(body, "ai.sol.next", listOf("arm64-v8a"), "0.3.9", installed)
        assertTrue(check(1114).isNewer)
        assertFalse(check(1116).isNewer)
        assertFalse(check(1117).isNewer)
    }

    @Test fun largeUpdateRespectsTheCurrentNetworkChoiceAfterReconnecting() {
        val plan = MeteredOtaPlan("b".repeat(64), 231_649_066L, patch = true)
        assertTrue(plan.requiresChoice(false, false, null, null))
        assertTrue(plan.requiresChoice(false, true, null, plan.releaseSha))
        assertFalse(plan.requiresChoice(true, false, null, plan.releaseSha))
        assertFalse(plan.requiresChoice(false, true, null, null))
    }

    @Test fun aWebDialogCanCloseWithoutChangingNativeState() = runTest {
        var probes = 0
        var busy = true
        var shown = 0
        launch {
            MobileOtaRefresh.awaitIdle { probes++; !busy }
            shown++
        }
        runCurrent()
        assertEquals(1, probes)
        assertEquals(0, shown)
        advanceTimeBy(1_001)
        assertEquals(2, probes)
        busy = false
        advanceTimeBy(2_000)
        assertEquals(1, shown)
        advanceTimeBy(90_000)
        assertEquals(3, probes)
        assertEquals(1, shown)
    }

    @Test fun losingForegroundOrDismissingStopsRechecks() = runTest {
        var probes = 0
        val prompt = launch {
            MobileOtaRefresh.awaitIdle { probes++; false }
            fail("Dismissed prompt must not launch")
        }
        advanceTimeBy(17_001)
        assertEquals(6, probes)
        prompt.cancel()
        advanceTimeBy(60_000)
        assertEquals(6, probes)
    }
}
