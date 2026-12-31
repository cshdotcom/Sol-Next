// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
import ai.sol.next.settings.SolSettingsStore.CustomModelProfile
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

class SolCcSwitchMobileTest {
    private val primary = ProviderProfile(id = "user", name = "Primary", kind = "custom",
        baseUrl = "https://first.test/v1", apiKey = "test-only", chatModel = "m1")

    @Test fun studioProbePicksAChatCandidateAndKeepsSpecialistsAndExplicitChoices() {
        val profile = primary.copy(baseUrl = "https://generativelanguage.googleapis.com/v1beta", chatModel = "")
        val models = listOf("models/gemini-2.5-flash-image", "gemini-2.5-pro-preview-tts",
            "gemini-live-flash", "gemini-other", "gemini-embedding-001", "models/gemini-3-flash", "gemini-3-flash")
        val facts = listOf(
            SolProviderGateway.ModelMetadata("gemini-other", supportsGenerateContent = false),
            SolProviderGateway.ModelMetadata("models/gemini-3-flash", supportsGenerateContent = true),
        )
        fun checked(p: ProviderProfile, ids: List<String> = models) =
            SolCcSwitchStore.applyCatalogResult(p, p, true, ids, 16L, "", facts)!!
        val refreshed = checked(profile)
        assertEquals("gemini-3-flash", refreshed.chatModel)
        assertEquals(6, refreshed.cachedModels.size)
        assertTrue("gemini-2.5-flash-image" in refreshed.cachedModels)
        assertEquals("gemini-3-flash", refreshed.modelMetadata.first().id)
        assertEquals("", checked(profile, models.take(5)).chatModel)
        assertEquals("models/chosen", checked(profile.copy(chatModel = "models/chosen")).chatModel)
        // A relay may report Google-style IDs verbatim. Preserve its namespace
        // while keeping image/voice/embedding specialists out of an empty chat slot.
        val custom = checked(primary.copy(chatModel = ""))
        assertEquals("models/gemini-3-flash", custom.chatModel)
        assertTrue(models.first() in custom.cachedModels)
        assertEquals("", checked(primary.copy(chatModel = ""), models.take(5)).chatModel)
    }

    @Test fun selectedModelsBeyondCacheLimitKeepTheirReturnedMetadata() {
        val returned = (1..100).map { "model-$it" }
        val current = primary.copy(chatModel = "model-100", agentModel = "model-99")
        val metadata = returned.map { SolProviderGateway.ModelMetadata(it, reasoningEfforts = listOf("low", "high")) }
        val saved = SolCcSwitchStore.applyCatalogResult(current, current, true, returned, 10L, "", metadata)!!
        assertEquals(setOf("model-100", "model-99"), saved.cachedModels.take(2).toSet())
        assertEquals(setOf("model-100", "model-99"), saved.modelMetadata.map { it.id }.take(2).toSet())
        assertEquals(80, saved.cachedModels.size)
    }

    @Test fun probeOfOldProviderCannotPopulateNewAccountOrReplaceManualModel() {
        val before = primary.copy(chatModel = "")
        fun success(current: ProviderProfile) = SolCcSwitchStore.applyCatalogResult(
            current, before, true, listOf("m1"), 17L, "balance")
        assertNull(success(before.copy(baseUrl = "https://second.test/v1")))
        assertNull(success(before.copy(apiKey = "another-fixture")))
        assertNull(success(before.copy(protocol = "anthropic")))
        val saved = success(before.copy(chatModel = "chosen", requestCount = 2))!!
        assertEquals("chosen", saved.chatModel)
        assertEquals(2L, saved.requestCount)
        assertEquals(listOf("m1"), saved.cachedModels)
        val failed = SolCcSwitchStore.applyCatalogResult(saved, saved, false, emptyList(), 8L, "")!!
        assertEquals("degraded", failed.status)
        assertNull(failed.lastTtftMs)
        assertEquals("", failed.quotaLabel)
        assertEquals("chosen", failed.chatModel)
        assertEquals(listOf("m1"), failed.cachedModels)
    }

    @Test fun mediaSuggestionsDoNotClaimSlotsWhenConfiguringAPreset() {
        val preset = SolCcSwitchStore.defaultProfiles().first { it.id == "preset_openai" }
        val blank = SolCcSwitchStore.mobileTemplate(preset)
        assertEquals("", blank.imageModel)
        assertEquals("", blank.videoModel)
        val edited = preset.copy(imageModel = "chosen")
        assertEquals(edited, SolCcSwitchStore.mobileTemplate(edited))
        val configured = preset.copy(apiKey = "fixture")
        assertEquals(configured, SolCcSwitchStore.mobileTemplate(configured))
    }

    @Test fun oneTwoOneSurvivesPersistenceWithoutWritingSpecialists() {
        fun restart(s: CcSwitchState): CcSwitchState = SolCcSwitchStore.autoBindSingleModelSlots(
            Json.decodeFromString<CcSwitchState>(Json.encodeToString(s)))
        val slots = listOf("agent","vision","voice","image","video")
        val one = restart(CcSwitchState(profiles = SolCcSwitchStore.defaultProfiles() + primary,
            activeChatProfileId = "", activeAgentProfileId = "", activeVisionProfileId = "",
            activeVoiceProfileId = "", activeImageProfileId = "", activeVideoProfileId = ""))
        val second = primary.copy(id = "second", chatModel = "m2")
        val many = restart(one.copy(profiles = one.profiles + second))
        assertEquals(one.copy(profiles = many.profiles), many)
        assertTrue(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(many, "agent")?.agentModel in listOf("m1", "m2"))
        for (slot in slots - "agent") assertNull(slot, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(many, slot))
        assertNull(SolCcSwitchStore.conversationVoiceProfile(many))
        val manual = restart(many.copy(activeVoiceProfileId = "second", activeChatProfileId = "second",
            activeVisionProfileId = primary.id, profiles = many.profiles.map {
                if (it.id == primary.id) it.copy(visionModel = "custom-vision") else it.copy(voiceModel = if (it.id == "second") "whisper-1" else it.voiceModel)
            }))
        assertEquals("whisper-1", SolCcSwitchStore.conversationVoiceProfile(manual)?.voiceModel)
        val back = restart(SolCcSwitchStore.afterRemoval(manual, "second"))
        assertEquals("",back.activeVoiceProfileId)
        assertEquals(primary.id,back.activeChatProfileId)
        assertEquals("custom-vision",SolCcSwitchStore.resolveExplicitOrSingleAutoModule(back,"vision")?.visionModel)
        assertEquals("m1",SolCcSwitchStore.conversationVoiceProfile(back)?.voiceModel)
        for (slot in slots + "chat") assertEquals(primary.id,SolCcSwitchStore.resolveExplicitOrSingleAutoModule(back,slot)?.id)
        val again = restart(back.copy(profiles = back.profiles + second))
        assertEquals(primary.id,again.activeVisionProfileId)
        assertEquals("", again.activeAgentProfileId)
        assertTrue(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(again, "agent")?.agentModel in listOf("m1", "m2"))
        for (slot in listOf("voice", "image", "video")) assertNull(slot, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(again, slot))
        val remainingSecond = restart(SolCcSwitchStore.afterRemoval(many,primary.id))
        assertEquals("m2",SolCcSwitchStore.conversationVoiceProfile(remainingSecond)?.voiceModel)
        assertNull(SolCcSwitchStore.singleAutoUniversalProfile(SolCcSwitchStore.afterRemoval(remainingSecond, second.id)))
    }

    @Test fun automaticAgentPrefersToolsAndHonorsChangesWithoutReassigningChat() {
        val plain = primary.copy(modelMetadata = listOf(ModelMetadata("m1", supportsReasoning = true)))
        val tools = primary.copy(id = "tools", chatModel = "m2",
            modelMetadata = listOf(ModelMetadata("m2", supportsTools = true)))
        val state = CcSwitchState(activeChatProfileId = plain.id, profiles = listOf(plain, tools))
        fun agent(s: CcSwitchState) = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(s, "agent")
        assertEquals("m2", agent(state)?.agentModel)
        assertEquals(plain.id, agent(state.copy(activeAgentProfileId = plain.id))?.id)
        assertEquals("m1", agent(state.copy(profiles = listOf(plain, tools.copy(status = "degraded"))))?.agentModel)
        assertEquals("m1", agent(state.copy(profiles = listOf(plain, tools.copy(
            modelMetadata = listOf(ModelMetadata("m2", supportsTools = false))))))?.agentModel)
        assertEquals(plain.id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "chat")?.id)
        assertEquals("", state.activeAgentProfileId)
    }

    @Test fun eachTaskCanUseADifferentConfiguredModelWithoutWritingAssignments() {
        val models = listOf(
            ModelMetadata("m1", inputModalities = listOf("text"), outputModalities = listOf("text")),
            ModelMetadata("m2", supportsReasoning = true, outputModalities = listOf("text")),
            ModelMetadata("m3", inputModalities = listOf("image", "text"), outputModalities = listOf("text")),
            ModelMetadata("m4", outputModalities = listOf("audio")),
            ModelMetadata("m5", outputModalities = listOf("image")),
            ModelMetadata("m6", outputModalities = listOf("video")),
        )
        val profiles = models.map { fact ->
            primary.copy(id = "p-${fact.id}", baseUrl = "https://${fact.id}.test/v1", chatModel = fact.id,
                cachedModels = listOf(fact.id), modelMetadata = listOf(fact))
        }
        for (order in listOf(profiles, profiles.reversed())) {
            val state = CcSwitchState(profiles = order, activeChatProfileId = "p-m1")
            assertEquals("m1", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "chat")?.chatModel)
            assertEquals("m2", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "agent")?.agentModel)
            assertEquals("m3", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "vision")?.visionModel)
            assertEquals("m4", SolCcSwitchStore.conversationVoiceProfile(state)?.voiceModel)
            assertEquals("m5", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "image")?.imageModel)
            assertEquals("m6", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "video")?.videoModel)
            assertEquals(state, SolCcSwitchStore.autoBindSingleModelSlots(state))
            for (slot in listOf("chat", "agent", "vision", "voice")) {
                assertNull(slot, SolCcSwitchStore.resolveActiveModuleInState(state, slot, mobileEdition = true, charityActive = true))
            }
        }
    }

    @Test fun explicitModalitiesOverrideNameHintsAndCatalogEntriesAreNotConfiguredModels() {
        val text = primary.copy(chatModel = "gpt-4o",
            cachedModels = listOf("gpt-4o", "gpt-image-1", "sora-2", "gpt-realtime", "gpt-5.4"),
            modelMetadata = listOf(
                ModelMetadata("gpt-4o", inputModalities = listOf("text"), outputModalities = listOf("text")),
                ModelMetadata("gpt-image-1", outputModalities = listOf("image")),
                ModelMetadata("sora-2", outputModalities = listOf("video")),
                ModelMetadata("gpt-realtime", outputModalities = listOf("audio")),
                ModelMetadata("gpt-5.4", inputModalities = listOf("text", "image")),
            ))
        val other = primary.copy(id = "other", chatModel = "m2")
        val state = CcSwitchState(profiles = listOf(text, other))
        for (slot in listOf("vision", "voice", "image", "video")) {
            assertNull(slot, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, slot))
        }
        val updated = state.copy(profiles = listOf(text, other.copy(chatModel = "gpt-image-1")))
        val image = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(updated, "image")
        assertEquals(other.id, image?.id)
        assertEquals("gpt-image-1", image?.imageModel)
    }

    @Test fun automaticTextRoutesSkipMediaOnlyProfilesAndInvalidSpecialistsAreExcluded() {
        val art = primary.copy(id = "art", category = "image", chatModel = "", imageModel = "custom-art")
        val invalid = primary.copy(chatModel = "gpt-5.4", agentModel = "worker", visionModel = "reader",
            voiceModel = "speech", videoModel = "movie")
        val state = CcSwitchState(profiles = listOf(
            invalid.copy(id = "no-key", apiKey = ""),
            invalid.copy(id = "placeholder", baseUrl = "https://relay.example/v1"),
            invalid.copy(id = SolTrialGatewayClient.TRIAL_PROFILE_ID),
            art, primary,
        ))
        assertEquals(primary.id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "chat")?.id)
        assertEquals("m1", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "agent")?.agentModel)
        assertEquals("custom-art", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "image")?.imageModel)
        for (slot in listOf("vision", "voice", "video")) {
            assertNull(slot, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, slot))
        }
        assertEquals("", state.activeChatProfileId)
        assertEquals("", state.activeAgentProfileId)
        assertEquals("", state.activeImageProfileId)
    }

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

    @Test fun addingAnotherModelRetainsTheConfiguredImageModelAndSelectsACapableVisionModel() {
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
        assertEquals("gpt-5.4", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(multiState, "vision")?.visionModel)
        assertEquals("gpt-image-1", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(multiState, "image")?.imageModel)
        assertEquals("", multiState.activeVisionProfileId)
        assertEquals("", multiState.activeImageProfileId)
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

    @Test fun legacyMirrorIdCollisionCannotActivateAnotherAccountOrBorrowItsCache() {
        val existing = primary.copy(id = "settings_old", cachedModels = listOf("a"))
        val state = CcSwitchState(profiles = listOf(existing))
        val legacy = listOf(CustomModelProfile("old", "Other account", primary.baseUrl, primary.chatModel,
            "different-key", protocol = "sub2api", cachedModels = listOf("b")))
        val result = SolCcSwitchStore.mergeMobileProfiles(state, legacy, "old")
        assertEquals(2, result.profiles.size)
        assertEquals(existing, result.profiles.single { it.id == existing.id })
        val active = result.profiles.single { it.id == result.activeChatProfileId }
        assertEquals("different-key", active.apiKey)
        assertEquals(listOf("b"), active.cachedModels)
        assertEquals("sub2api", active.protocol)
        assertEquals(result, SolCcSwitchStore.mergeMobileProfiles(result, legacy, "old"))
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
