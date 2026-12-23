// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolWebModelCatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private val assets by lazy {
        val folder = "src/codexMobile/assets/solnext-models"
        listOf(File(folder), File("app", folder)).first { it.isDirectory }
    }

    private fun bind(model: String, effort: String, native: Boolean, chat: Boolean): SolWebModelCatalog.Binding {
        return SolWebModelCatalog.install(temp.root.canonicalFile, model, effort, native, chat) { File(assets, it).readText() }
    }

    private fun catalog(model: String, effort: String, native: Boolean = false, chat: Boolean = true): JsonObject {
        val home = temp.root.canonicalFile
        val binding = bind(model, effort, native, chat)
        if (native) {
            val request = Json.parseToJsonElement("""{"model":"stale","reasoning":{"effort":"high"},"input":"test"}""").jsonObject
            val forwarded = SolWebModelCatalog.nativeRequest(request, model, binding.supportsReasoning)
            assertEquals(JsonPrimitive(model), forwarded["model"])
            assertEquals(request["input"], forwarded["input"])
            if (model == "my-local-model") assertFalse("reasoning" in forwarded)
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

    @Test fun highIsTheDefaultOnlyForModelsWithEffortAndExplicitChoicesWin() {
        for (value in listOf("", "  ", "auto")) {
            assertEquals(JsonPrimitive("high"), catalog("deepseek-flash", value)["default_reasoning_level"])
            assertEquals(JsonPrimitive("high"), catalog("gpt-5.5", value, native = true)["default_reasoning_level"])
            assertEquals(JsonPrimitive("none"), catalog("my-local-model", value)["default_reasoning_level"])
        }
        for (level in listOf("low", "medium", "high")) {
            assertEquals(JsonPrimitive(level), catalog("deepseek-flash", level)["default_reasoning_level"])
        }
    }

    @Test fun flashIsTheOnlyEntryAndEveryChoiceChangesTheChatRequest() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://api.deepseek.com/v1", "", "deepseek-flash", "openai")
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        val entry = catalog(route.model, "low")
        assertEquals(listOf("low", "medium", "high"), options(entry))
        for (choice in options(entry)) {
            val chat = translate(route.model, choice, "low")
            assertEquals(JsonPrimitive(route.model), chat["model"])
            assertEquals(JsonPrimitive(choice), chat["reasoning_effort"])
            assertFalse("thinking" in chat)
        }
        assertEquals(JsonPrimitive("medium"), translate(route.model, null, "medium")["reasoning_effort"])
        assertFalse("reasoning_effort" in translate(route.model, "high", ""))
        assertEquals(JsonPrimitive("high"), catalog("vendor/deepseek-flash", "max")["default_reasoning_level"])
    }

    @Test fun nativeRoutesKeepTheCatalogForTheSelectedModelOnly() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://example.invalid/v1", "", "gpt-5.5", "openai_responses")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        assertTrue("xhigh" in options(catalog(route.model, "high", native = true)))
        assertEquals(listOf("low", "medium", "high"), options(catalog("deepseek-flash", "low", native = true)))
        assertEquals(JsonPrimitive("medium"), translate("openai/o3", "medium", "high")["reasoning_effort"])
    }

    @Test fun astraUsesTheShippedCliProfileEvenWithARelayAlias() {
        val expected = listOf("low", "medium", "high", "xhigh", "max", "ultra", "persistent")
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
            assertEquals(reasoning, payload["reasoning"])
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
            val expected = if (profile["tool_mode"] == JsonPrimitive("code_mode_only")) {
                profile + mapOf("tool_mode" to JsonPrimitive("direct"), "use_responses_lite" to JsonPrimitive(false))
            } else profile
            assertEquals(slug, expected, entry)
        }
        assertEquals(source, File(assets, "models.json").readText())
    }

    @Test fun explicitChatAndResponsesFallbackOnlySendCompatibleEfforts() {
        for (model in listOf("gpt-6.3-astra", "6.3 Astra", "vendor/GPT-6.3-Astra:fast", "gpt-6.2-sol")) {
            val entry = catalog(model, "auto")
            assertEquals(model, listOf("low", "medium", "high"), options(entry))
            assertEquals(JsonPrimitive("high"), entry["default_reasoning_level"])
            for (level in options(entry)) {
                val body = translate(model, level, "medium")
                assertEquals(JsonPrimitive(model), body["model"])
                assertEquals(JsonPrimitive(level), body["reasoning_effort"])
            }
            for (level in listOf("xhigh", "max", "ultra")) {
                assertEquals(JsonPrimitive("high"), translate(model, level, "low")["reasoning_effort"])
            }
            assertFalse("reasoning_effort" in translate(model, "high", ""))
            assertFalse("reasoning_effort" in translate(model, "unexpected", "medium"))
        }
        assertEquals(JsonPrimitive("high"), translate("gpt-6.3-astra", "persistent", "low")["reasoning_effort"])
        assertFalse("reasoning_effort" in translate("gpt-6.2-astra", "persistent", "low"))
    }

    @Test fun switchingProtocolOrModelDiscardsStaleAstraCapabilities() {
        val model = "gpt-6.3-astra"
        assertTrue("ultra" in options(catalog(model, "high", native = true)))
        assertEquals(listOf("none"), options(catalog(model, "high", chat = false)))
        for (unknown in listOf("gpt-4o", "gpt-6.3-astra-embedding", "gpt-daybreak-blue-latest", "custom/astra")) {
            val binding = bind(unknown, "high", native = true, chat = true)
            assertFalse(unknown, binding.supportsReasoning)
            assertEquals("none", binding.defaultEffort)
            assertFalse("reasoning_effort" in translate(unknown, "high", "high"))
        }
    }

    @Test fun unknownAndNonChatAdaptersCannotAdvertiseUnimplementedEfforts() {
        assertEquals(listOf("none"), options(catalog("my-local-model", "high")))
        assertEquals(listOf("none"), options(catalog("my-local-model", "high", native = true)))
        assertEquals(listOf("none"), options(catalog("gpt-5", "low", chat = false)))
        assertFalse("reasoning_effort" in translate("my-local-model", "high", "medium"))
        assertFalse("reasoning_effort" in translate("deepseek-flash", "unexpected", "low"))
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
                    slug = "claude-sonnet-4-6",
                    upstreamModel = "claude-sonnet-4-6",
                    displayName = "claude-sonnet-4-6 · Anthropic",
                    effort = "medium",
                    nativeResponses = false,
                    chatCompletions = false,
                    priority = 3,
                ),
            ),
        ) { File(assets, it).readText() }
        assertEquals("low", binding.primaryDefaultEffort)
        assertTrue(binding.primarySupportsReasoning)
        assertEquals(true, binding.supportsReasoningBySlug["gpt-6.3-astra"])
        assertEquals(true, binding.supportsReasoningBySlug["deepseek-flash"])
        assertEquals(false, binding.supportsReasoningBySlug["claude-sonnet-4-6"])

        val models = Json.parseToJsonElement(binding.file.readText()).jsonObject.getValue("models").jsonArray
        assertEquals(3, models.size)
        assertEquals(listOf("gpt-6.3-astra", "deepseek-flash", "claude-sonnet-4-6"),
            models.map { it.jsonObject.getValue("slug").jsonPrimitive.content })
        assertEquals(listOf(1, 2, 3),
            models.map { it.jsonObject.getValue("priority").jsonPrimitive.int })
        assertEquals("GPT-6.3-Astra", models[0].jsonObject.getValue("display_name").jsonPrimitive.content)
        assertEquals("deepseek-flash · 大白饭", models[1].jsonObject.getValue("display_name").jsonPrimitive.content)
        assertEquals("claude-sonnet-4-6 · Anthropic", models[2].jsonObject.getValue("display_name").jsonPrimitive.content)
    }
}
