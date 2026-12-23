// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.settings.SolSettingsStore.CustomModelProfile
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import org.junit.Assert.*
import org.junit.Test

class SolCcSwitchMobileTest {
    private val primary = ProviderProfile(id = "user", name = "Primary", kind = "custom",
        baseUrl = "https://first.test/v1", apiKey = "test-only", chatModel = "m1")

    @Test fun keepAnExistingKeyOnlyAtTheSameOrigin() {
        assertEquals("test-only", SolCcSwitchStore.updatedKey(primary, "https://first.test:443/v2", ""))
        for (other in listOf("https://second.test/v1", "https://first.test:43/v1", "http://first.test/v1")) {
            assertTrue(runCatching { SolCcSwitchStore.updatedKey(primary, other, "") }.isFailure)
            assertEquals("replacement", SolCcSwitchStore.updatedKey(primary, other, " replacement "))
        }
        assertEquals("", SolCcSwitchStore.updatedKey(primary, "http://127.0.0.1:11434/v1", ""))
    }

    @Test fun migrationKeepsSavedSlotsAndFindsTheActiveLegacyChatIncludingLocal() {
        val state = CcSwitchState(profiles = listOf(primary), activeChatProfileId = "user",
            activeImageProfileId = "art", activeVideoProfileId = "video", activeVoiceProfileId = "speech",
            activeAgentProfileId = "agent", activeVisionProfileId = "vision")
        val legacy = listOf(
            CustomModelProfile("one", "One", primary.baseUrl, primary.chatModel, primary.apiKey, protocol = primary.protocol),
            CustomModelProfile("two", "Two", "http://localhost:11434/v1", "local", "", cachedModels = listOf("local")),
        )
        val merged = SolCcSwitchStore.mergeMobileProfiles(state, legacy, "two")
        assertEquals(2, merged.profiles.size)
        assertEquals("settings_two", merged.activeChatProfileId)
        assertEquals("local", merged.profiles.last().chatModel)
        assertEquals(listOf("local"), merged.profiles.last().cachedModels)
        assertEquals(merged, SolCcSwitchStore.mergeMobileProfiles(merged, legacy, "two"))
        assertEquals(state, merged.copy(profiles = state.profiles, activeChatProfileId = state.activeChatProfileId))
    }

    @Test fun moduleOnlyProfileIsNotActivatedByMigration() {
        val art = primary.copy(category = "image", id = "art", chatModel = "", imageModel = "picture")
        val state = CcSwitchState(profiles = listOf(art), activeChatProfileId = "", activeImageProfileId = "art")
        assertEquals(state, SolCcSwitchStore.mergeMobileProfiles(state, emptyList(), "legacy"))
    }

    @Test fun singleConfiguredModelAutoAppliesToAllUnassignedPurposes() {
        val solo = ProviderProfile(
            id = "solo",
            name = "My Solo Model",
            kind = "openai",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-solo",
            chatModel = "gpt-5.4",
        )
        val unconfiguredRelay = ProviderProfile(
            id = "relay_newapi",
            name = "New API",
            kind = "newapi",
            baseUrl = "https://api.newapi.example/v1",
            apiKey = "",
            chatModel = "deepseek-flash",
            builtInRelay = true,
        )
        val state = CcSwitchState(
            activeChatProfileId = "solo",
            activeAgentProfileId = "",
            activeVisionProfileId = "",
            activeVoiceProfileId = "",
            activeImageProfileId = "",
            activeVideoProfileId = "",
            profiles = listOf(unconfiguredRelay, solo),
        )
        // Every unassigned purpose automatically resolves to the sole configured model!
        for (mod in listOf("chat", "agent", "vision", "voice", "image", "video")) {
            val resolved = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, mod)
            assertNotNull("Expected auto-applied profile for $mod", resolved)
            assertEquals("solo", resolved!!.id)
            val effectiveModel = when (mod) {
                "chat" -> resolved.chatModel
                "agent" -> resolved.agentModel
                "vision" -> resolved.visionModel
                "voice" -> resolved.voiceModel
                "image" -> resolved.imageModel
                "video" -> resolved.videoModel
                else -> ""
            }
            assertEquals("Expected solo model projected to $mod", "gpt-5.4", effectiveModel)
        }
        // autoBindSingleModelSlots binds chat when empty without polluting unassigned specialist slots
        val bound = SolCcSwitchStore.autoBindSingleModelSlots(state.copy(activeChatProfileId = ""))
        assertEquals("solo", bound.activeChatProfileId)
        assertEquals("", bound.activeAgentProfileId)
        assertEquals("", bound.activeVisionProfileId)
        assertEquals("", bound.activeVoiceProfileId)
        assertEquals("", bound.activeImageProfileId)
        assertEquals("", bound.activeVideoProfileId)
        // Yet every unassigned purpose STILL resolves dynamically to solo while only 1 model is configured!
        assertEquals("gpt-5.4", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(bound, "vision")?.visionModel)
        assertEquals("gpt-5.4", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(bound, "image")?.imageModel)
    }

    @Test fun singleModelHonorsExplicitPurposeOverrideAndStopsAutoFallbackWhenMultipleModelsExist() {
        val soloWithCustomImage = ProviderProfile(
            id = "solo",
            name = "Solo",
            kind = "openai",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-solo",
            chatModel = "gpt-5.4",
            imageModel = "gpt-image-1",
        )
        val singleState = CcSwitchState(
            activeChatProfileId = "solo",
            activeAgentProfileId = "",
            activeVisionProfileId = "",
            activeVoiceProfileId = "",
            activeImageProfileId = "",
            activeVideoProfileId = "",
            profiles = listOf(soloWithCustomImage),
        )
        assertEquals("gpt-image-1", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(singleState, "image")?.imageModel)
        assertEquals("gpt-5.4", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(singleState, "vision")?.visionModel)

        // Adding a 2nd configured model disables single-model auto-fallback for unassigned slots
        // without leaving stale empty-model bindings in specialist slots!
        val boundBeforeSecond = SolCcSwitchStore.autoBindSingleModelSlots(singleState)
        val second = ProviderProfile(
            id = "second",
            name = "Second",
            kind = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-second",
            chatModel = "deepseek-flash",
        )
        val multiState = boundBeforeSecond.copy(profiles = listOf(soloWithCustomImage, second))
        assertNull(SolCcSwitchStore.singleAutoUniversalProfile(multiState))
        assertEquals("solo", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(multiState, "chat")?.id)
        assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(multiState, "vision"))
        assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(multiState, "image"))
    }

    @Test fun mergeMobileProfilesDoesNotDuplicateCardsAcrossLegacyProtocolMigration() {
        val autoCard = primary.copy(protocol = ai.sol.next.core.net.SolProviderGateway.PROTO_AUTO)
        val state = CcSwitchState(profiles = listOf(autoCard), activeChatProfileId = autoCard.id)
        val legacyWithOldProtocol = listOf(
            CustomModelProfile("old1", "Old", autoCard.baseUrl, autoCard.chatModel, autoCard.apiKey, protocol = "openai"),
        )
        val merged = SolCcSwitchStore.mergeMobileProfiles(state, legacyWithOldProtocol, "old1")
        assertEquals(1, merged.profiles.size)
        assertEquals(autoCard.id, merged.activeChatProfileId)
    }

    @Test fun allDefaultProfilesAndNewProfilesDefaultToAutoProtocol() {
        assertEquals(ai.sol.next.core.net.SolProviderGateway.PROTO_AUTO, primary.protocol)
        val defaults = SolCcSwitchStore.defaultProfiles()
        assertTrue(defaults.isNotEmpty())
        for (p in defaults) {
            assertEquals("Expected auto protocol on ${p.id}", ai.sol.next.core.net.SolProviderGateway.PROTO_AUTO, p.protocol)
        }
    }
}
