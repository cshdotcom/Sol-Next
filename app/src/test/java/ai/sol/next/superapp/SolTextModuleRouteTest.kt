// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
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

    @Test fun automaticModulesReadOnlyTheSelectedModelsDeclaredMethod() {
        val worker = "vendor/agent-a"
        val voice = "vendor/codex-voice"
        val entries = listOf(
            Gateway.ModelMetadata(profile.chatModel, advertisedWire = Gateway.PROTO_OPENAI),
            Gateway.ModelMetadata(worker, advertisedWire = Gateway.PROTO_OPENAI_RESPONSES),
            Gateway.ModelMetadata(voice, advertisedWire = Gateway.PROTO_OPENAI),
        )
        for (mode in listOf(Gateway.PROTO_AUTO, Gateway.PROTO_NEWAPI, Gateway.PROTO_SUB2API)) {
            var card = profile.copy(protocol = mode, agentModel = worker, voiceModel = voice, modelMetadata = entries)
            val agent = SolTextModuleRoute("agent") { card }
            val speech = SolTextModuleRoute("voice") { card }
            val task = agent.chain { error("unexpected backup") }.single()
            assertEquals(worker, task.model)
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, task.protocol)
            assertEquals(Gateway.PROTO_OPENAI, speech.current()?.protocol)
            card = card.copy(agentModel = "agent-a")
            assertEquals(mode, agent.current()?.protocol)
            card = card.copy(agentModel = "", voiceModel = worker)
            assertEquals(Gateway.PROTO_OPENAI, agent.current()?.protocol)
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, speech.current()?.protocol)
        }
    }

    @Test fun catalogCannotOverrideNativeOrPinnedMethodsOrInventAProtocol() {
        val info = Gateway.ModelMetadata(profile.agentModel, advertisedWire = Gateway.PROTO_OPENAI_RESPONSES)
        fun protocol(mode: String, url: String = profile.baseUrl, metadata: Gateway.ModelMetadata = info) =
            SolTextModuleRoute("agent") {
                profile.copy(baseUrl = url, protocol = mode, modelMetadata = listOf(metadata))
            }.current()?.protocol
        for (mode in listOf(Gateway.PROTO_OPENAI, Gateway.PROTO_AUTO_CHAT, Gateway.PROTO_AUTO_RESPONSES,
            Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI)) assertEquals(mode, protocol(mode))
        for (path in listOf("/anthropic/v1", "/messages", "/chat/completions", "/v2/trial/v1")) {
            assertEquals(Gateway.PROTO_AUTO, protocol(Gateway.PROTO_AUTO, profile.baseUrl + path))
        }
        for (wire in listOf(null, Gateway.PROTO_GEMINI, "https://other.invalid/responses")) {
            assertEquals(Gateway.PROTO_NEWAPI, protocol(Gateway.PROTO_NEWAPI, metadata = info.copy(advertisedWire = wire)))
        }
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
