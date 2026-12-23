// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import org.junit.Assert.*
import org.junit.Test

class SolTextModuleRouteTest {
    private val profile = ProviderProfile(
        id = "a", name = "Test", kind = "custom", baseUrl = "https://one.invalid/v1",
        apiKey = "fixture-one", protocol = "openai", chatModel = "chat-a",
        agentModel = "agent-a", voiceModel = "voice-a", imageModel = "image-a",
    )
    private val chat = listOf(
        PrimaryRouteSnapshot("https://chat.invalid/v1", "fixture-chat", "chat"),
        PrimaryRouteSnapshot("https://backup.invalid/v1", "fixture-backup", "backup"),
    )

    @Test fun explicitTaskAndSpeechUseIndependentModelsWithoutChatBackups() {
        for (module in listOf("agent", "voice")) {
            val route = SolTextModuleRoute(module) { assertEquals(module, it); profile }
            val chosen = route.chain { error("chat backup must not be evaluated") }.single()
            assertEquals("$module-a", chosen.model)
            assertEquals(profile.baseUrl, chosen.baseUrl)
            assertEquals(profile.protocol, chosen.protocol)
            assertTrue(chosen.suppressCloudFallback)
        }
        assertNull(SolTextModuleRoute("image") { profile }.current())
    }

    @Test fun switchRotationAndRemovalAreReadOnTheNextCall() {
        var selected: ProviderProfile? = null
        val route = SolTextModuleRoute("agent") { selected }
        assertSame(chat, route.chain { chat })
        selected = profile
        assertEquals("agent-a", route.chain { chat }.single().model)
        selected = profile.copy(id = "b", baseUrl = "https://two.invalid/v1",
            apiKey = "fixture-two", protocol = "anthropic", agentModel = "agent-b")
        val switched = route.chain { chat }.single()
        assertEquals("agent-b", switched.model)
        assertEquals("anthropic", switched.protocol)
        assertEquals("https://two.invalid/v1", switched.baseUrl)
        assertTrue(switched.apiKey == "fixture-two")
        selected = profile.copy(apiKey = "fixture-rotated")
        assertTrue(route.chain { chat }.single().apiKey == "fixture-rotated")
        selected = null
        assertSame(chat, route.chain { chat })
    }

    @Test fun blankModelOverrideUsesTheSameProfilesTextModelAndOnlyLocalCanOmitAKey() {
        val local = profile.copy(baseUrl = "http://127.0.0.1:11434/v1", apiKey = "", voiceModel = " ")
        val route = SolTextModuleRoute("voice") { local }.chain { chat }.single()
        assertTrue(route.allowKeylessLocal)
        assertTrue(route.apiKey.isEmpty())
        assertEquals("chat-a", route.model)
        assertNull(SolTextModuleRoute("voice") { profile.copy(apiKey = "") }.current())
        assertNull(SolTextModuleRoute("voice") { profile.copy(baseUrl = "https://relay.example/v1") }.current())
        assertNull(SolTextModuleRoute("voice") { profile.copy(voiceModel = "", chatModel = "") }.current())
    }
}
