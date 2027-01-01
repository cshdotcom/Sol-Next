// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolWebModelCatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private val fullLevels = listOf("none", "minimal", "low", "medium", "high", "xhigh")

    private val assets by lazy {
        val folder = "src/codexMobile/assets/solnext-models"
        listOf(File(folder), File("app", folder)).first { it.isDirectory }
    }

    private fun bind(
        model: String,
        effort: String,
        native: Boolean,
        chat: Boolean,
        nativeThinking: Boolean = false,
    ): SolWebModelCatalog.Binding {
        return SolWebModelCatalog.install(
            home = temp.root.canonicalFile,
            model = model,
            effort = effort,
            nativeResponses = native,
            chatCompletions = chat,
            nativeThinking = nativeThinking,
        ) { File(assets, it).readText() }
    }

    private fun catalog(
        model: String,
        effort: String,
        native: Boolean = false,
        chat: Boolean = true,
        nativeThinking: Boolean = false,
    ): JsonObject {
        val home = temp.root.canonicalFile
        val binding = bind(model, effort, native, chat, nativeThinking)
        if (native) {
            val request = Json.parseToJsonElement("""{"model":"stale","reasoning":{"effort":"high"},"input":"test"}""").jsonObject
            val forwarded = SolWebModelCatalog.nativeRequest(request, model, binding.supportsReasoning)
            assertEquals(JsonPrimitive(model), forwarded["model"])
            assertEquals(request["input"], forwarded["input"])
            if (!binding.supportsReasoning) assertFalse("reasoning" in forwarded)
            else assertEquals(request["reasoning"], forwarded["reasoning"])
        }
        val args = SolEmbeddedAgentRuntime.webOverrides(
            model, binding.defaultEffort, 23456, home, modelCatalog = binding.file,
        )
        assertTrue("model_catalog_json=\"${binding.file}\"" in args)
        assertTrue("model_reasoning_effort=\"${binding.defaultEffort}\"" in args)
        assertTrue("model=\"$model\"" in args)
        val json = Json.parseToJsonElement(binding.file.readText()).jsonObject
        val item = json.getValue("models").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(model), item["slug"])
        assertEquals(JsonPrimitive("list"), item["visibility"])
        assertEquals(JsonPrimitive(true), item["supported_in_api"])
        assertEquals(JsonPrimitive(binding.defaultEffort), item["default_reasoning_level"])
        assertTrue(item.getValue("model_messages").jsonObject.getValue("instructions_template").jsonPrimitive.content.isNotBlank())
        assertFalse(binding.file.readText().contains("SOL_RT_PROXY_TOKEN"))
        assertFalse(File(home, "config.toml").exists())
        return item
    }

    private fun options(model: JsonObject) = model.getValue("supported_reasoning_levels").jsonArray.map {
        it.jsonObject.getValue("effort").jsonPrimitive.content
    }

    private fun translate(model: String, turn: String?, configured: String): JsonObject {
        val input = buildJsonObject {
            put("input", "test")
            if (turn != null) put("reasoning", buildJsonObject { put("effort", turn) })
        }
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(input, model, configured)
    }

    private fun providerEntry(metadata: SolProviderGateway.ModelMetadata, level: String, native: Boolean): JsonObject {
        val home = temp.root.canonicalFile
        val binding = SolWebModelCatalog.install(home, metadata.id, level, native, !native,
            modelMetadata = metadata) { File(assets, it).readText() }
        val args = SolEmbeddedAgentRuntime.webOverrides(metadata.id, binding.defaultEffort, 23456, home, modelCatalog = binding.file)
        assertTrue("model_reasoning_effort=\"${binding.defaultEffort}\"" in args)
        val entry = Json.parseToJsonElement(binding.file.readText()).jsonObject.getValue("models").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(binding.defaultEffort), entry["default_reasoning_level"])
        return entry
    }

    @Test fun providerEffortsMatchAcrossPickerCliAndRequests() {
        val levels = listOf("off", "high", "xhigh", "max", "ultra", "persistent", "vendor.deep")
        for (native in listOf(true, false)) {
            val model = if (native) "gpt-6.3-astra" else "relay-1"
            val metadata = SolProviderGateway.ModelMetadata(model, reasoningEfforts = levels + listOf(" bad value", " HIGH "))
            val advertised = if (native) levels else levels - "persistent"
            for (level in advertised + "none") {
                val expected = if (level == "none") "off" else level
                val entry = providerEntry(metadata, level, native)
                assertEquals(advertised, options(entry))
                assertEquals(JsonPrimitive(expected), entry["default_reasoning_level"])
                val req = buildJsonObject { put("reasoning", buildJsonObject { put("effort", level) }) }
                assertEquals(expected.takeUnless { it == "persistent" }, SolWebModelCatalog.chatEffort(req, model, "high", metadata))
                val response = SolWebModelCatalog.nativeRequest(req, model, true, metadata)
                if (expected == "persistent") assertFalse("reasoning" in response)
                else assertEquals(JsonPrimitive(expected), response.getValue("reasoning").jsonObject["effort"])
            }
            val single = providerEntry(metadata.copy(reasoningEfforts = listOf("low")), "high", native)
            assertEquals(JsonPrimitive(false), single["supports_reasoning_effort_updates"])
        }
        assertEquals(JsonPrimitive("vendor.deep"), catalog("custom", "vendor.deep")["default_reasoning_level"])
        assertEquals(JsonPrimitive("vendor.deep"), translate("custom", null, "vendor.deep")["reasoning_effort"])
    }

    @Test fun fastRequiresAPerModelOfferAndExplicitSelection() {
        val model = "gpt-6.3-astra"
        val metadata = SolProviderGateway.ModelMetadata(model, supportsPriority = true)
        val disabled = metadata.copy(supportsPriority = false)
        val request = buildJsonObject { put("input", "test"); put("service_tier", "priority") }
        val standard = JsonObject(request - "service_tier")
        assertFalse("service_tiers" in providerEntry(disabled, "high", true))
        assertEquals(JsonNull, providerEntry(metadata, "high", true)["default_service_tier"])
        assertFalse("service_tier" in SolWebModelCatalog.nativeRequest(request, model, true, disabled))
        assertFalse("service_tier" in SolWebModelCatalog.nativeRequest(standard, model, true, metadata))
        assertEquals(JsonPrimitive("priority"), SolWebModelCatalog.nativeRequest(request, model, true, metadata)["service_tier"])
        val chat = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(request, model, "high", modelMetadata = metadata)
        assertEquals(JsonPrimitive("priority"), chat["service_tier"])
        assertFalse("service_tier" in ManagedChatRoute.payload(request, "high", "go-gpt-6.3-astra"))
    }

    @Test fun textOnlyAndReasoningDisabledOverrideKnownModelAndProtocolDefaults() {
        val req = Json.parseToJsonElement("""{"reasoning":{"effort":"high"},"max_output_tokens":4096}""").jsonObject
        for (native in listOf(true, false)) {
            val model = "gpt-6.3-astra"
            val metadata = SolProviderGateway.ModelMetadata(model, maxOutputTokens = 512,
                inputModalities = listOf("text","file","video"), supportsReasoning = false, reasoningEfforts = listOf("high"))
            val entry = providerEntry(metadata, "high", native)
            assertEquals(listOf("none"), options(entry))
            assertEquals(JsonPrimitive(false), entry["supports_reasoning_summary_parameter"])
            assertEquals(listOf(JsonPrimitive("text")), entry.getValue("input_modalities").jsonArray.toList())
            assertFalse(ChatAttachments.supportsToolImages(model, metadata, protocolDefault = true))
            assertTrue(ChatAttachments.supportsToolImages("custom", metadata.copy(inputModalities = listOf("image"))))
            assertNull(SolWebModelCatalog.chatEffort(req, model, "high", metadata))
            val payload = SolWebModelCatalog.nativeRequest(req, model, true, metadata)
            assertFalse("reasoning" in payload)
            assertEquals(JsonPrimitive(512), payload["max_output_tokens"])
            assertEquals(512, SolEmbeddedAgentRuntime.cappedOutputTokens(req, metadata, null))
            val small = buildJsonObject { put("max_output_tokens", 123) }
            assertEquals(123, SolEmbeddedAgentRuntime.cappedOutputTokens(small, metadata, 512))
            assertEquals(JsonPrimitive(123), SolWebModelCatalog.nativeRequest(small, model, true, metadata)["max_output_tokens"])
        }
        assertNull(SolWebModelCatalog.chatEffort(req, "gpt-image-1", "high", SolProviderGateway.ModelMetadata("gpt-image-1", supportsReasoning = true)))
    }

    @Test fun changingEffortRefreshesTheCliButKeyRotationDoesNot() {
        fun fingerprint(key: String, level: String) = SolEmbeddedAgentRuntime.webRouteFingerprint(
            "user", SolMeshClient.PrimaryRouteSnapshot("https://example.invalid/v1", key, "deepseek-flash", "openai"), level,
        )
        assertArrayEquals(fingerprint("a", "low"), fingerprint("b", "low"))
        assertFalse(fingerprint("a", "low").contentEquals(fingerprint("a", "high")))
    }

    @Test fun bundledModelMetadataReadsImmutableAssetsOnlyOncePerProfile() {
        val metadata = SolWebModelCatalog.BundledMetadata()
        var modelReads = 0
        var promptReads = 0
        fun read(name: String): String = when (name) {
            "models.json" -> {
                modelReads++
                File(assets, name).readText()
            }
            "prompt.md" -> {
                promptReads++
                File(assets, name).readText()
            }
            else -> error(name)
        }
        repeat(3) {
            SolWebModelCatalog.install(
                temp.root.canonicalFile, "gpt-6.3-astra", "high",
                nativeResponses = true, chatCompletions = true,
                metadata = metadata, readAsset = ::read,
            )
        }
        assertEquals(1, modelReads)
        assertEquals(0, promptReads)

        repeat(2) {
            SolWebModelCatalog.install(
                temp.root.canonicalFile, "vendor/unknown", "high",
                nativeResponses = false, chatCompletions = true,
                metadata = metadata, readAsset = ::read,
            )
        }
        // A model outside the shipped list takes the lightweight prompt fallback.
        assertEquals(1, modelReads)
        assertEquals(1, promptReads)
    }

    @Test fun knownReasoningModelsDefaultToHighUnknownModelsDefaultToNoneAndExplicitChoicesWin() {
        for (value in listOf("", "  ", "auto")) {
            assertEquals(JsonPrimitive("high"), catalog("deepseek-flash", value)["default_reasoning_level"])
            assertEquals(JsonPrimitive("high"), catalog("gpt-5.5", value, native = true)["default_reasoning_level"])
            assertEquals(JsonPrimitive("high"), catalog("claude-sonnet-4-6", value, native = false, chat = false, nativeThinking = true)["default_reasoning_level"])
            assertEquals(JsonPrimitive("high"), catalog("gemini-2.5-pro", value, native = false, chat = false, nativeThinking = true)["default_reasoning_level"])
            assertEquals(JsonPrimitive("none"), catalog("sensenova-6.9-flash", value)["default_reasoning_level"])
            assertEquals(JsonPrimitive("none"), catalog("my-local-model", value)["default_reasoning_level"])
        }
        for (level in fullLevels) {
            assertEquals(JsonPrimitive(level), catalog("deepseek-flash", level)["default_reasoning_level"])
            assertEquals(JsonPrimitive(level), catalog("sensenova-6.9-flash", level)["default_reasoning_level"])
            assertEquals(JsonPrimitive(level), catalog("my-local-model", level)["default_reasoning_level"])
        }
    }

    @Test fun flashExposesAllAdjustableLevelsAndEveryChoiceChangesTheChatRequest() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://api.deepseek.com/v1", "", "deepseek-flash", "openai")
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        val entry = catalog(route.model, "low")
        assertEquals(fullLevels, options(entry))
        assertEquals(JsonPrimitive(true), entry["supports_reasoning_effort_updates"])
        assertEquals(JsonPrimitive(true), entry["supports_reasoning_summary_parameter"])
        for (choice in fullLevels) {
            val chat = translate(route.model, choice, "low")
            assertEquals(JsonPrimitive(route.model), chat["model"])
            assertEquals(JsonPrimitive(choice), chat["reasoning_effort"])
            assertFalse("thinking" in chat)
        }
        assertEquals(JsonPrimitive("medium"), translate(route.model, null, "medium")["reasoning_effort"])
        assertEquals(JsonPrimitive("high"), translate(route.model, null, "auto")["reasoning_effort"])
        assertFalse("reasoning_effort" in translate(route.model, "high", ""))
        assertEquals(JsonPrimitive("xhigh"), catalog("vendor/deepseek-flash", "max")["default_reasoning_level"])
    }

    @Test fun nativeRoutesKeepTheCatalogForTheSelectedModelOnly() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://example.invalid/v1", "", "gpt-5.5", "openai_responses")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        assertTrue("xhigh" in options(catalog(route.model, "high", native = true)))
        assertEquals(fullLevels, options(catalog("deepseek-flash", "low", native = true)))
        assertEquals(JsonPrimitive("medium"), translate("openai/o3", "medium", "high")["reasoning_effort"])
    }

    @Test fun astraUsesTheShippedCliProfileEvenWithARelayAlias() {
        val expected = listOf("low", "medium", "high", "xhigh", "max", "persistent")
        for (model in listOf("gpt-6.3-astra", "relay/GPT-6.3-Astra:fast", "6.3 Astra", "GPT 6.3 Astra")) {
            val entry = catalog(model, "auto", native = true)
            assertEquals(model, expected, options(entry))
            assertEquals(JsonPrimitive("high"), entry["default_reasoning_level"])
            assertEquals(JsonPrimitive("GPT-6.3-Astra"), entry["display_name"])
            assertEquals(JsonPrimitive("direct"), entry["tool_mode"])
            assertEquals(JsonPrimitive(false), entry["use_responses_lite"])
            assertEquals(JsonPrimitive(true), entry["supports_search_tool"])
            assertEquals(JsonPrimitive(true), entry["supports_parallel_tool_calls"])
            assertEquals(JsonPrimitive(872000), entry["max_context_window"])
            assertEquals(JsonPrimitive(true), entry["supports_reasoning_effort_updates"])
            assertEquals(JsonPrimitive("v2"), entry["multi_agent_version"])
        }
        for (level in expected) {
            val model = "relay/gpt-6.3-astra:fast"
            val binding = bind(model, level, native = true, chat = false)
            assertTrue(binding.supportsReasoning)
            assertEquals(level, binding.defaultEffort)
            val reasoning = buildJsonObject { put("effort", level) }
            val request = buildJsonObject { put("reasoning", reasoning) }
            val payload = SolWebModelCatalog.nativeRequest(request, model, binding.supportsReasoning)
            assertEquals(JsonPrimitive(model), payload["model"])
            if (level == "persistent") assertFalse("reasoning" in payload)
            else assertEquals(reasoning, payload["reasoning"])
        }
        assertFalse("persistent" in options(catalog("gpt-6.2-astra", "medium", native = true)))
        assertEquals("xhigh", bind("gpt-5.5", "ultra", native = true, chat = false).defaultEffort)
    }

    @Test fun nativeProfilesKeepAllOtherCapabilitiesWhenThePhoneHasNoCodeModeHost() {
        val source = File(assets, "models.json").readText()
        val profiles = Json.parseToJsonElement(source).jsonObject.getValue("models").jsonArray
            .map { it.jsonObject }.filter { it["visibility"] == JsonPrimitive("list") && it["supported_in_api"] == JsonPrimitive(true) }
        assertTrue(profiles.any { it["tool_mode"] == JsonPrimitive("code_mode_only") })
        assertTrue(profiles.any { it["tool_mode"] != JsonPrimitive("code_mode_only") })
        for (profile in profiles) {
            val slug = profile.getValue("slug").jsonPrimitive.content
            val level = profile.getValue("default_reasoning_level").jsonPrimitive.content
            val entry = catalog(slug, level, native = true)
            val expected = buildMap<String, JsonElement> {
                putAll(profile)
                remove("service_tiers")
                remove("default_service_tier")
                remove("additional_speed_tiers")
                val levels = profile["supported_reasoning_levels"] as? JsonArray
                if (levels != null) {
                    put("supported_reasoning_levels", JsonArray(levels.filterNot {
                        it.jsonObject["effort"] == JsonPrimitive("ultra")
                    }.map { level ->
                        if (slug != "gpt-6.3-astra") level else
                            JsonObject(level.jsonObject + ("description" to JsonPrimitive("由服务商模型目录提供")))
                    }))
                }
                if (profile["tool_mode"] == JsonPrimitive("code_mode_only")) {
                    put("tool_mode", JsonPrimitive("direct"))
                    put("use_responses_lite", JsonPrimitive(false))
                }
                if (((profile["supported_reasoning_levels"] as? JsonArray)?.size ?: 0) > 1) {
                    put("supports_reasoning_effort_updates", JsonPrimitive(true))
                }
            }
            assertEquals(slug, JsonObject(expected), entry)
        }
        assertEquals(JsonPrimitive(true), catalog("gpt-5.5", "medium", native = true)["supports_reasoning_effort_updates"])
        assertEquals(JsonPrimitive(true), catalog("gpt-6-sol", "medium", native = true)["supports_reasoning_effort_updates"])
        assertEquals(source, File(assets, "models.json").readText())
    }

    @Test fun explicitChatAndResponsesFallbackSendAllAdjustableEfforts() {
        for (model in listOf("gpt-6.3-astra", "6.3 Astra", "vendor/GPT-6.3-Astra:fast", "gpt-6.2-sol")) {
            val entry = catalog(model, "auto")
            val astra = SolProviderGateway.canonicalAstraModelId(model) == "gpt-6.3-astra"
            val expected = if (astra) listOf("low", "medium", "high", "xhigh", "max") else fullLevels
            assertEquals(model, expected, options(entry))
            assertEquals(JsonPrimitive("high"), entry["default_reasoning_level"])
            for (level in expected) {
                val body = translate(model, level, "medium")
                assertEquals(JsonPrimitive(model), body["model"])
                assertEquals(JsonPrimitive(level), body["reasoning_effort"])
            }
            assertFalse("reasoning_effort" in translate(model, "ultra", "low"))
            assertFalse("reasoning_effort" in translate(model, "auto", "low"))
            assertFalse("reasoning_effort" in translate(model, "high", ""))
            assertFalse("reasoning_effort" in translate(model, "unexpected", "medium"))
        }
        assertFalse("reasoning_effort" in translate("gpt-6.3-astra", "persistent", "low"))
        assertFalse("reasoning_effort" in translate("gpt-6.2-astra", "persistent", "low"))
    }

    @Test fun universalReasoningUnlocksCustomThirdPartyAndLocalModelsWhileSafeDefaultingToNone() {
        val customModels = listOf(
            "sensenova-6.9-flash",
            "doubao-1-5-thinking-pro",
            "minimax-m2.5",
            "mistral-large",
            "step-2-16k",
            "my-local-model",
            "vendor/custom-model",
        )
        for (model in customModels) {
            val autoEntry = catalog(model, "auto")
            assertEquals(model, fullLevels, options(autoEntry))
            assertEquals(model, JsonPrimitive("none"), autoEntry["default_reasoning_level"])
            assertEquals(model, JsonPrimitive(true), autoEntry["supports_reasoning_effort_updates"])
            assertEquals(model, JsonPrimitive(true), autoEntry["supports_reasoning_summary_parameter"])

            // Default "none" / "auto" does not send an unwanted reasoning_effort parameter on unknown endpoints.
            assertFalse(model, "reasoning_effort" in translate(model, "none", "auto"))
            assertFalse(model, "reasoning_effort" in translate(model, null, "auto"))
            assertFalse(model, "reasoning_effort" in translate(model, null, "none"))

            // Explicit user selections in the dropdown are forwarded cleanly.
            for (level in listOf("minimal", "low", "medium", "high", "xhigh")) {
                assertEquals(model, JsonPrimitive(level), translate(model, level, "auto")["reasoning_effort"])
                assertEquals(model, JsonPrimitive(level), catalog(model, level)["default_reasoning_level"])
            }
            // Retry with empty fallback omits reasoning_effort.
            assertFalse(model, "reasoning_effort" in translate(model, "high", ""))
            // Native Responses strips {"effort":"none"} on unknown models but forwards explicit thinking levels.
            val noneReq = Json.parseToJsonElement("""{"model":"stale","reasoning":{"effort":"none"},"input":"hi"}""").jsonObject
            assertFalse(model, "reasoning" in SolWebModelCatalog.nativeRequest(noneReq, model, supportsReasoning = true))
            val highReq = Json.parseToJsonElement("""{"model":"stale","reasoning":{"effort":"high"},"input":"hi"}""").jsonObject
            assertEquals(model, highReq["reasoning"], SolWebModelCatalog.nativeRequest(highReq, model, supportsReasoning = true)["reasoning"])
        }

        // Known reasoning model preserves explicit "none" on native Responses so users can turn off thinking.
        val knownNoneReq = Json.parseToJsonElement("""{"model":"stale","reasoning":{"effort":"none"},"input":"hi"}""").jsonObject
        assertEquals(
            knownNoneReq["reasoning"],
            SolWebModelCatalog.nativeRequest(knownNoneReq, "deepseek-flash", supportsReasoning = true)["reasoning"],
        )
    }

    @Test fun utilityModelsAndDisabledAdaptersRemainLockedToNone() {
        assertFalse("ultra" in options(catalog("gpt-6.3-astra", "high", native = true)))
        assertEquals(listOf("none"), options(catalog("gpt-6.3-astra", "high", chat = false)))
        assertEquals(listOf("none"), options(catalog("gpt-5", "low", chat = false)))

        val utilityModels = listOf(
            "gpt-6.3-astra-embedding",
            "text-embedding-3-large",
            "bge-m3",
            "bge-reranker-v2",
            "omni-moderation-latest",
            "whisper-1",
            "tts-1-hd",
            "gpt-4o-mini-tts",
            "gpt-4o-transcribe",
            "gpt-4o-audio-preview",
            "gpt-4o-realtime-preview",
            "minimax-speech-02",
            "deepseek-ocr",
            "mistral-ocr-latest",
            "vision-only-v1",
            "gpt-image-1",
            "gemini-2.5-flash-image",
            "image-gen-1",
            "image_preview",
            "dall-e-3",
            "imagen-3.0-generate-002",
            "midjourney-v6",
            "ideogram-v3",
            "recraft-v3",
            "luma-ray-2",
            "runway-gen4",
            "pika-2.0",
            "hailuo-02",
            "vidu-q1",
            "minimax-video-01",
            "jimeng-3.0",
            "sora-2",
            "veo-3.0-generate",
            "flux-1.1-pro",
            "seedream-3.0",
            "seedance-1.0",
            "wanx2.1-t2v",
            "kling-v2",
            "cogview-4",
            "cogvideox-5b",
        )
        for (utility in utilityModels) {
            assertTrue(utility, SolWebModelCatalog.isNonReasoningUtilityModel(utility))
            assertFalse(utility, SolWebModelCatalog.isNativeThinkingModel(utility))
            val binding = bind(utility, "high", native = true, chat = true)
            assertFalse(utility, binding.supportsReasoning)
            assertEquals(utility, "none", binding.defaultEffort)
            val entry = catalog(utility, "high", native = true, chat = true)
            assertEquals(utility, listOf("none"), options(entry))
            assertEquals(utility, JsonPrimitive(false), entry["supports_reasoning_effort_updates"])
            assertEquals(utility, JsonPrimitive(false), entry["supports_reasoning_summary_parameter"])
            assertFalse(utility, "reasoning_effort" in translate(utility, "high", "high"))
        }
        for (nonUtility in listOf("gemini-2.5-flash", "gpt-4o", "gpt-6-luna", "minimax-m2.5", "claude-sonnet-4-6")) {
            assertFalse(nonUtility, SolWebModelCatalog.isNonReasoningUtilityModel(nonUtility))
            assertTrue(nonUtility, SolWebModelCatalog.isNativeThinkingModel(nonUtility))
        }
        assertFalse("reasoning_effort" in translate("deepseek-flash", "unexpected", "low"))
    }

    @Test fun customAnthropicAndGeminiWireModelsSerializeThinkingOnExplicitNonNoneEfforts() {
        // Unknown / relay Anthropic models stay safe on auto/none but honor explicit non-none efforts.
        assertNull(SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "none"))
        assertNull(SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "auto"))
        assertEquals(2_048, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "minimal"))
        assertEquals(4_096, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "low"))
        assertEquals(8_192, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "medium"))
        assertEquals(16_384, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "high"))
        assertEquals(32_768, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("custom-claude", "xhigh"))
        // Utility models never emit Anthropic thinking even with explicit effort.
        assertNull(SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("gpt-image-1", "high"))
        // Known Anthropic extended thinking models keep auto default.
        assertEquals(8_192, SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("claude-sonnet-4-6", "auto"))
        assertNull(SolEmbeddedAgentRuntime.computeAnthropicThinkingBudget("claude-sonnet-4-6", "none"))

        // Unknown / relay Gemini models stay safe on auto/none but honor explicit non-none efforts.
        assertNull(SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("custom-gemini", "none"))
        assertNull(SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("custom-gemini", "auto"))
        val customHigh = SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("custom-gemini", "high")
        assertNotNull(customHigh)
        assertEquals(JsonPrimitive(16_384), customHigh!!["thinkingBudget"])
        assertEquals(JsonPrimitive(true), customHigh["includeThoughts"])
        val customMinimal = SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("relay/my-gemini", "minimal")
        assertEquals(JsonPrimitive(1_024), customMinimal!!["thinkingBudget"])
        val customXhigh = SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("custom-gemini", "xhigh")
        assertEquals(JsonPrimitive(24_576), customXhigh!!["thinkingBudget"])
        // Utility models never emit Gemini thinkingConfig.
        assertNull(SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("gemini-2.5-flash-image", "high"))
        assertNull(SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("imagen-3.0-generate-002", "high"))
        // Known Gemini 2.5 & 3 models preserve native mapping.
        assertEquals(JsonPrimitive(16_384), SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("gemini-2.5-flash", "high")!!["thinkingBudget"])
        assertEquals(JsonPrimitive("high"), SolEmbeddedAgentRuntime.buildGeminiThinkingConfig("gemini-3-pro", "high")!!["thinkingLevel"])
    }

    @Test fun installAllAdvertisesEveryConfiguredModelWithOrderedPriorities() {
        val home = temp.root.canonicalFile
        val binding = SolWebModelCatalog.installAll(
            home = home,
            specs = listOf(
                SolWebModelCatalog.ModelSpec(
                    slug = "gpt-6.3-astra",
                    upstreamModel = "gpt-6.3-astra",
                    displayName = "",
                    effort = "low",
                    nativeResponses = true,
                    chatCompletions = true,
                    priority = 1,
                ),
                SolWebModelCatalog.ModelSpec(
                    slug = "deepseek-flash",
                    upstreamModel = "deepseek-flash",
                    displayName = "deepseek-flash · 大白饭",
                    effort = "high",
                    nativeResponses = false,
                    chatCompletions = true,
                    priority = 2,
                ),
                SolWebModelCatalog.ModelSpec(
                    slug = "sensenova-6.9-flash",
                    upstreamModel = "sensenova-6.9-flash",
                    displayName = "sensenova-6.9-flash · SenseNova",
                    effort = "auto",
                    nativeResponses = false,
                    chatCompletions = true,
                    priority = 3,
                ),
                SolWebModelCatalog.ModelSpec(
                    slug = "claude-sonnet-4-6",
                    upstreamModel = "claude-sonnet-4-6",
                    displayName = "claude-sonnet-4-6 · Anthropic",
                    effort = "medium",
                    nativeResponses = false,
                    chatCompletions = false,
                    priority = 4,
                    nativeThinking = true,
                ),
                SolWebModelCatalog.ModelSpec(
                    slug = "gemini-2.5-pro",
                    upstreamModel = "gemini-2.5-pro",
                    displayName = "gemini-2.5-pro · Google",
                    effort = "auto",
                    nativeResponses = false,
                    chatCompletions = false,
                    priority = 5,
                    nativeThinking = true,
                ),
                SolWebModelCatalog.ModelSpec(
                    slug = "text-embedding-3-large",
                    upstreamModel = "text-embedding-3-large",
                    displayName = "text-embedding-3-large",
                    effort = "high",
                    nativeResponses = false,
                    chatCompletions = true,
                    priority = 6,
                ),
            ),
        ) { File(assets, it).readText() }
        assertEquals("low", binding.primaryDefaultEffort)
        assertTrue(binding.primarySupportsReasoning)
        assertEquals(true, binding.supportsReasoningBySlug["gpt-6.3-astra"])
        assertEquals(true, binding.supportsReasoningBySlug["deepseek-flash"])
        assertEquals(true, binding.supportsReasoningBySlug["sensenova-6.9-flash"])
        assertEquals(true, binding.supportsReasoningBySlug["claude-sonnet-4-6"])
        assertEquals(true, binding.supportsReasoningBySlug["gemini-2.5-pro"])
        assertEquals(false, binding.supportsReasoningBySlug["text-embedding-3-large"])

        val models = Json.parseToJsonElement(binding.file.readText()).jsonObject.getValue("models").jsonArray
        assertEquals(6, models.size)
        assertEquals(
            listOf(
                "gpt-6.3-astra",
                "deepseek-flash",
                "sensenova-6.9-flash",
                "claude-sonnet-4-6",
                "gemini-2.5-pro",
                "text-embedding-3-large",
            ),
            models.map { it.jsonObject.getValue("slug").jsonPrimitive.content },
        )
        assertEquals(listOf(1, 2, 3, 4, 5, 6), models.map { it.jsonObject.getValue("priority").jsonPrimitive.int })
        assertEquals("GPT-6.3-Astra", models[0].jsonObject.getValue("display_name").jsonPrimitive.content)
        assertEquals("deepseek-flash · 大白饭", models[1].jsonObject.getValue("display_name").jsonPrimitive.content)
        assertEquals("none", models[2].jsonObject.getValue("default_reasoning_level").jsonPrimitive.content)
        assertEquals(fullLevels, options(models[2].jsonObject))
        assertEquals("medium", models[3].jsonObject.getValue("default_reasoning_level").jsonPrimitive.content)
        assertEquals(fullLevels, options(models[3].jsonObject))
        assertEquals("high", models[4].jsonObject.getValue("default_reasoning_level").jsonPrimitive.content)
        assertEquals(fullLevels, options(models[4].jsonObject))
        for (index in 1..4) {
            val supported = models[index].jsonObject.getValue("experimental_supported_tools").jsonArray
            assertTrue(JsonPrimitive("request_user_input_async") in supported)
        }
        assertTrue(models[5].jsonObject.getValue("experimental_supported_tools").jsonArray.isEmpty())
        val worker = catalog("deepseek-flash", "medium")
        assertTrue(worker.getValue("experimental_supported_tools").jsonArray.isEmpty())
        val chatPrompt = models[1].jsonObject.getValue("model_messages").jsonObject.getValue("instructions_template")
        assertTrue(chatPrompt.jsonPrimitive.content.contains("update_plan"))
        assertEquals(listOf("none"), options(models[5].jsonObject))
    }

    @Test fun deepSeekRoutesDoNotInheritFlashCapabilities() {
        val model = "deepseek-r1:8b"
        assertTrue(SolWebModelCatalog.isKnownReasoningModel(model))
        assertFalse(SolWebModelCatalog.isKnownReasoningModel("deepseek-chat"))
        assertEquals(JsonPrimitive(1_048_576), catalog("deepseek-flash", "high")["context_window"])
        val custom = catalog(model, "high")
        assertFalse(custom["context_window"] == JsonPrimitive(1_048_576))
        assertFalse("image" in custom["input_modalities"].toString())
        val info = SolProviderGateway.ModelMetadata(model, contextWindow = 32_768L,
            supportsReasoning = false, inputModalities = listOf("text"))
        val actual = providerEntry(info, "high", native = false)
        assertEquals(JsonPrimitive(32_768L), actual["context_window"])
        assertEquals(listOf("none"), options(actual))
    }

    @Test fun freeformPatchIsOptedInForChatProfilesOnly() {
        val model = "deepseek-v4.1-flash-1214"
        val chat = catalog(model, "high")
        assertEquals(JsonPrimitive("freeform"), chat["apply_patch_tool_type"])
        assertFalse("apply_patch_tool_type" in catalog(model, "high", chat = false))
        assertFalse("apply_patch_tool_type" in catalog(model, "high", native = true, chat = false))
        assertFalse("apply_patch_tool_type" in catalog("text-embedding-3-small", "none"))
    }
}
