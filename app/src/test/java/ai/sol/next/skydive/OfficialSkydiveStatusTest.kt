/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialSkydiveStatusTest {
    private val starting = SolOfficialSkydiveState(active = true, connecting = true, activeSlotId = "screen")

    @Test fun aSavedLoginOrRunningServiceDoesNotConfirmALiveConnection() {
        val idle = SolOfficialSkydiveState()
        assertFalse(idle.connected)
        assertFalse(idle.canStop)
        assertFalse(starting.connected)
        assertTrue(starting.canStop)
        val live = starting.copy(connecting = false)
        assertTrue(live.connected)
        assertTrue(live.copy(muted = true).connected)
        val switching = starting.copy(active = false)
        assertFalse(switching.connected)
        assertTrue(switching.canStop)
    }

    @Test fun officialFailureSurvivesAutomaticFallbackWithoutClaimingSuccess() {
        val reason = http(403)
        assertTrue(SolOfficialSkydiveService.shouldFallbackToUniversal(true, false, false, true, reason))
        val failed = starting.ended(reason, timedOut = false)
        assertEquals(reason, failed.lastError)
        assertEquals(reason, failed.statusText)
        assertNull(failed.activeSlotId)
        assertFalse(failed.connected)
        assertFalse(failed.canStop)
        assertFalse(failed.statusText.contains("已切换"))
        assertNull(starting.ended(null, timedOut = false).lastError)
        assertNull(starting.ended("idle", timedOut = true).lastError)
    }

    @Test fun reconnectFallbackDoesNotDependOnTheWordsInAnError() {
        val reason = http(503)
        fun fallback(virtual: Boolean, idle: Boolean) =
            SolOfficialSkydiveService.shouldFallbackToUniversal(virtual, true, idle, false, reason, startupFailed = true)
        assertTrue(fallback(true, false))
        assertFalse(fallback(false, false))
        assertFalse(fallback(true, true))
    }

    @Test fun forbiddenDoesNotImplySubscriptionOrWorkspaceIneligibility() {
        assertTrue(http(401).contains("重新登录"))
        val forbidden = http(403)
        assertTrue(forbidden.contains("HTTP 403"))
        assertFalse(forbidden.contains("Pro"))
        assertFalse(forbidden.contains("地区"))
        assertFalse(forbidden.contains("工作区"))
        assertTrue(http(400, """{"error":{"message":"Skydive access required"}}""").contains("访问权限"))
        assertTrue(http(429, """{"error":{"code":"usage_limit_reached"}}""").contains("上限"))
        assertTrue(http(429).contains("频繁"))
        assertTrue(http(503).contains("HTTP 503"))
    }

    @Test fun diagnosticMessagesNeverEchoServerDataOrExceptionDetails() {
        val privateText = "private-value"
        val messages = listOf(
            http(400, """{"error":{"message":"invalid sdp $privateText"}}"""),
            skydiveStartupError("Signaling", UnknownHostException(privateText)),
            skydiveStartupError("Signaling", SolOpenAiPkceLogin.SignInRequired(privateText)),
            skydiveStartupError("Offer", SocketTimeoutException(privateText)),
            skydiveStartupError("Answer", IOException(privateText)),
            skydiveStartupError("Signaling", SolOpenAiPkceLogin.ExchangeFailed(400)),
        )
        assertTrue(messages.none { privateText in it })
        assertTrue(messages[0].contains("HTTP 400"))
        assertTrue(messages[1].contains("域名解析"))
        assertTrue(messages[2].contains("重新登录"))
        assertTrue(messages[3].contains("超时"))
        assertTrue(messages[4].contains("WebRTC"))
        assertTrue(messages[5].contains("刷新失败"))
    }

    private fun http(code: Int, body: String = "") =
        skydiveStartupError("Signaling", SolSkydiveSignaling.Status(code, body.byteInputStream()))
}
