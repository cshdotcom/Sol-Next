// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.superapp.SolCcSwitchStore
import org.junit.Assert.*
import org.junit.Test

class ContinuousVoiceSessionTest {
    private val configured = SolCcSwitchStore.ProviderProfile("shared", "Shared", "openai",
        baseUrl = "https://example.org/v1", apiKey = "fixture", chatModel = "local-ui-test")

    @Test fun firstAndLaterChatResponsesDoNotChangeVoiceRoute() {
        for (voice in listOf("", "gpt-4o-mini-transcribe")) {
            val main = configured.copy(voiceModel = voice)
            fun project(profile: SolCcSwitchStore.ProviderProfile) = checkNotNull(
                SolCcSwitchStore.conversationVoiceProfile(SolCcSwitchStore.CcSwitchState(
                    activeChatProfileId = profile.id, profiles = listOf(profile))))
            val original = project(main)
            for (turn in 1L..4L) {
                val updated = project(main.copy(requestCount = turn, failoverCount = turn / 2))
                assertNotEquals(original, updated)
                assertTrue(sameVoiceRoute(original, updated))
                assertTrue(sameVoiceRoute(original, updated.copy(lastTtftMs = 37, quotaLabel = "used",
                    cachedModels = listOf("another"), status = "ok")))
            }
        }
    }

    @Test fun realRouteOrCredentialChangesStillEndTheSession() {
        val p = configured.copy(voiceModel = "whisper-1")
        assertTrue(sameVoiceRoute(null, null))
        assertFalse(sameVoiceRoute(null, p))
        val route = checkNotNull(DockVoiceRoute.from(p))
        assertTrue(route.unchanged(p.copy(requestCount = 2)))
        for (other in listOf(null, p.copy(id = "new"), p.copy(apiKey = "rotated"),
            p.copy(kind = "custom"), p.copy(protocol = "anthropic"), p.copy(voiceModel = "another"),
            p.copy(baseUrl = "https://example.net/v1"), p.copy(builtInRelay = true),
            p.copy(sourceProviderId = "new"), p.copy(endpoints = listOf("https://example.net")))) {
            assertFalse(sameVoiceRoute(p, other))
            assertFalse(route.unchanged(other))
        }
    }

    @Test fun userStartedChatRemainsAvailableWhileDockSessionsStayBounded() {
        val timer = MobileVoiceTimeout(0)
        assertFalse(timer.expired(61_000, foregroundChat = true))
        assertFalse(timer.expired(650_000, foregroundChat = true))
        assertTrue(timer.expired(650_000))
        val dock = MobileVoiceTimeout(0)
        assertFalse(dock.expired(65_000, awaitingReply = true))
        assertFalse(dock.expired(124_999))
        assertTrue(dock.expired(125_000))
        assertTrue(dock.expired(600_000, awaitingReply = true))
    }
}
