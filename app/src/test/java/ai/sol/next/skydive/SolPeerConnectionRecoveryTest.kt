/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolPeerConnectionRecoveryTest {
    @Test fun disconnectedStateGetsGraceAndConnectedStateClearsIt() {
        assertEquals(SolPeerConnectionRecovery.Decision.START_GRACE, SolPeerConnectionRecovery.onState("DISCONNECTED", false))
        assertEquals(SolPeerConnectionRecovery.Decision.KEEP, SolPeerConnectionRecovery.onState("DISCONNECTED", true))
        assertEquals(SolPeerConnectionRecovery.Decision.CLEAR_GRACE, SolPeerConnectionRecovery.onState("CONNECTED", true))
        assertEquals(SolPeerConnectionRecovery.Decision.RECONNECT, SolPeerConnectionRecovery.onGraceExpired("DISCONNECTED"))
        assertEquals(SolPeerConnectionRecovery.Decision.FAIL, SolPeerConnectionRecovery.onGraceExpired("DISCONNECTED", reconnectAttempted = true))
        assertEquals(SolPeerConnectionRecovery.Decision.CLEAR_GRACE, SolPeerConnectionRecovery.onGraceExpired("CONNECTED"))
        assertEquals(SolPeerConnectionRecovery.Decision.FAIL, SolPeerConnectionRecovery.onState("FAILED", false))
        assertEquals(5_000L, SolPeerConnectionRecovery.DISCONNECTED_GRACE_MS)
    }

    @Test fun reconnectRequiresLiveVirtualSlotAndSingleBudget() {
        assertTrue(SolPeerConnectionRecovery.canAttemptReconnect("DISCONNECTED", false, true, true, false))
        assertFalse(SolPeerConnectionRecovery.canAttemptReconnect("DISCONNECTED", true, true, true, false))
        assertFalse(SolPeerConnectionRecovery.canAttemptReconnect("DISCONNECTED", false, true, false, false))
        assertFalse(SolPeerConnectionRecovery.canAttemptReconnect("CONNECTED", false, true, true, false))
        assertFalse(SolPeerConnectionRecovery.canAttemptReconnect("DISCONNECTED", false, true, true, true))
    }

    @Test fun sustainedOfficialDisconnectFallsBackEvenAfterInitialConnection() {
        assertTrue(
            SolOfficialSkydiveService.shouldFallbackToUniversal(
                virtualScreenMode = true,
                everConnected = true,
                timedOut = false,
                accessDenied = false,
                reason = "官方 Skydive 连接已断开",
            ),
        )
        assertFalse(
            SolOfficialSkydiveService.shouldFallbackToUniversal(
                virtualScreenMode = true,
                everConnected = true,
                timedOut = true,
                accessDenied = false,
                reason = "官方 Skydive 因 10 分钟无活动已自动结束",
            ),
        )
    }

    @Test fun officialSessionTimeoutTracksIdleTimeRatherThanWallClock() {
        val start = 12_000L
        assertEquals(SolOfficialSessionIdlePolicy.IDLE_TIMEOUT_MS, SolOfficialSessionIdlePolicy.remainingMs(start, start))
        assertEquals(240_000L, SolOfficialSessionIdlePolicy.remainingMs(start + 360_000L, start + 720_000L))
        assertFalse(SolOfficialSessionIdlePolicy.isIdleExpired(start + 360_000L, start + 959_999L))
        assertTrue(SolOfficialSessionIdlePolicy.isIdleExpired(start + 360_000L, start + 960_000L))
        assertEquals(10 * 60_000L, SolOfficialSessionIdlePolicy.IDLE_TIMEOUT_MS)
    }

    @Test fun officialSessionMicActivityIgnoresSilenceAndAcceptsVoiceEnergy() {
        assertFalse(SolOfficialSessionIdlePolicy.hasMicActivity(doubleArrayOf(0.0, 0.005, Double.NaN)))
        assertTrue(SolOfficialSessionIdlePolicy.hasMicActivity(doubleArrayOf(0.0, 0.021, 0.0)))
    }
}
