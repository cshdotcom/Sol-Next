// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchExtrasStore.McpServerEntry
import ai.sol.next.superapp.SolCcSwitchExtrasStore.PromptPresetEntry
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SolCcSwitchSingleModelAndExtrasTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val allSixModules = listOf("chat", "agent", "vision", "voice", "image", "video")
    private val specialistModules = listOf("agent", "vision", "voice", "image", "video")

    // ── 1. Single-Model Shared Fallback Contract ─────────────────────────────────────────────

    @Test
    fun fetchedCatalogSurvivesRestartWithoutChangingTheSelectedIdAndExpiresOnKeyRotation() {
        val dir = tempFolder.newFolder("catalog")!!
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)
        val url = "https://generativelanguage.googleapis.com/v1beta/openai"
        store.upsertProfile("gem", "AI Studio", "gemini", "all", url, "auto", "key-a", "chosen",
            fetchedModels = listOf("other", "other", "", "Case", "case"))
        val restored = SolCcSwitchStore(dir, settings)
        val p = restored.state.value.profiles.single { it.id == "gem" }
        assertEquals("chosen", p.chatModel)
        assertEquals(listOf("other", "Case", "case"), p.cachedModels)
        val edited = restored.upsertProfile("gem", "Studio", "gemini", "all", url, "auto", "", "chosen")
        assertEquals(p.cachedModels, edited.cachedModels)
        val changed = restored.upsertProfile("gem", "Studio", "gemini", "all", url, "auto", "key-b", "chosen")
        assertTrue(changed.cachedModels.isEmpty())
    }

    @Test fun catalogRetainsAllReturnedSlotsAndForgetsReplacedCapabilities() {
        val dir = tempFolder.newFolder("catalog-large")!!
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)
        val url = "https://generativelanguage.googleapis.com/v1beta/openai"
        val returned = (1..100).map { "gemini-$it" }
        val metadata = returned.map { SolProviderGateway.ModelMetadata(it, contextWindow = 200_000L) }
        val profile = store.upsertProfile("large", "AI Studio", "gemini", "all", url, "auto", "fixture", "models/gemini-100",
            agentModel = "gemini-99", visionModel = "gemini-98", voiceModel = "gemini-97", imageModel = "gemini-96",
            videoModel = "gemini-95", fetchedModels = returned, modelMetadata = metadata)
        assertEquals("models/gemini-100", profile.chatModel)
        assertEquals(returned.takeLast(6).reversed(), profile.cachedModels.take(6))
        assertEquals(profile.cachedModels, profile.modelMetadata.map { it.id })
        val restarted = SolCcSwitchStore(dir, settings)
        val current = restarted.state.value.profiles.single { it.id == "large" }
        assertEquals(profile.modelMetadata, current.modelMetadata)
        assertEquals(profile.modelMetadata, SolCcSwitchStore.applyCatalogResult(current, current, false, emptyList(), 0, "")!!.modelMetadata)
        val replaced = restarted.upsertProfile("large", "AI Studio", "gemini", "all", url, "auto", "", "models/gemini-100",
            fetchedModels = listOf("gemini-1"))
        assertTrue(replaced.modelMetadata.isEmpty())
        assertEquals(listOf("gemini-1"), replaced.cachedModels)
        assertEquals("models/gemini-100", replaced.chatModel)
    }

    @Test
    fun subscriptionSurvivesSaveOnlySpecialistEditsAndRestartUntilChatIsExplicitlyAssigned() {
        val dir = tempFolder.newFolder("subscription")!!
        val prefs = InMemoryPrefs()
        val settings = SolSettingsStore(prefs)
        val store = SolCcSwitchStore(dir, settings)
        settings.selectCodexSubscription("owner")
        assertFalse(settings.usesCodexSubscription("other"))
        assertFalse(settings.usesCodexSubscription(""))
        assertNotEquals("owner", settings.codexSubscriptionOwner.value)
        val p = store.upsertProfile("gem", "AI Studio", "gemini", "all",
            "https://generativelanguage.googleapis.com/v1beta/openai", "auto", "fixture", "gemini-4-helium")
        assertTrue(settings.usesCodexSubscription("owner"))
        assertNotNull(store.assignModuleSlot("vision", p.id, "vision-test"))
        assertTrue(settings.usesCodexSubscription("owner"))
        assertNull(store.assignModuleSlot("chat", "preset_openai"))
        assertNull(store.assignModuleSlot("unknown", p.id))
        val restarted = SolSettingsStore(prefs)
        val restored = SolCcSwitchStore(dir, restarted)
        assertTrue(restarted.usesCodexSubscription("owner"))
        assertNotNull(restored.assignModuleSlot("chat", p.id, "gemini-helium"))
        assertFalse(restarted.usesCodexSubscription("owner"))
        assertEquals("gemini-helium", restarted.primaryRouteConfig.value.model)
        assertEquals("vision-test", restored.activeVisionProfile()?.visionModel)
        restarted.selectCodexSubscription("owner")
        assertNotNull(restored.activateProfile(p.id, "all"))
        assertFalse(restarted.usesCodexSubscription("owner"))
    }

    @Test
    fun incompleteChatCannotReplacePreviousProfileOrInventAVendorDefault() {
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(tempFolder.newFolder("empty-chat"), settings)
        val first = store.upsertProfile("one", "one", "custom", "chat", "https://one.invalid/v1",
            "auto", "fixture", "known-model", activateFor = "chat")
        val other = store.upsertProfile("two", "two", "custom", "voice", "https://two.invalid/v1",
            "auto", "fixture2", "", voiceModel = "speech")
        assertNull(store.activateProfile(other.id))
        assertEquals(first.id, store.state.value.activeChatProfileId)
        assertEquals("known-model", settings.primaryRouteConfig.value.model)
    }

    @Test
    fun singleConfiguredModelSharesAllSixSlotsAndHonorsManualOverrides() {
        val dir = tempFolder.newFolder("single_model_share")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        val solo = store.upsertProfile(
            id = "solo_openai",
            name = "My Solo Model",
            kind = "openai",
            category = "all",
            baseUrl = "https://api.openai.com/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-solo-fixture",
            chatModel = "gpt-5.4",
            imageModel = "",
            videoModel = "",
            activateFor = "",
        )

        assertEquals(solo.id, store.singleAutoProfile()?.id)
        assertEquals(solo.id, store.state.value.activeChatProfileId)

        // All 6 modules resolve to the single configured model via explicitModuleProfile & active*Profile.
        for (mod in allSixModules) {
            val resolved = store.explicitModuleProfile(mod)
            assertNotNull("Expected single-model projection for $mod", resolved)
            assertEquals(solo.id, resolved!!.id)
            assertEquals("gpt-5.4", modelForModule(resolved, mod))

            val activeMobile = SolCcSwitchStore.resolveActiveModuleInState(
                state = store.state.value,
                module = mod,
                mobileEdition = true,
            )
            assertNotNull("Expected mobile active profile for $mod", activeMobile)
            assertEquals(solo.id, activeMobile!!.id)
            assertEquals("gpt-5.4", modelForModule(activeMobile, mod))
        }
        assertEquals("gpt-5.4", store.activeChatProfile()?.chatModel)
        assertEquals("gpt-5.4", store.activeAgentProfile()?.agentModel)
        assertEquals("gpt-5.4", store.activeVisionProfile()?.visionModel)
        assertEquals("gpt-5.4", store.activeVoiceProfile()?.voiceModel)
        assertEquals("gpt-5.4", store.activeImageProfile()?.imageModel)
        assertEquals("gpt-5.4", store.activeVideoProfile()?.videoModel)

        // Manual override takes priority over single-model projection.
        store.assignModuleSlot("vision", solo.id, "gpt-4o")
        store.assignModuleSlot("voice", solo.id, "gpt-realtime")
        assertEquals("gpt-4o", store.explicitModuleProfile("vision")?.visionModel)
        assertEquals("gpt-realtime", store.explicitModuleProfile("voice")?.voiceModel)
        assertEquals("gpt-5.4", store.explicitModuleProfile("agent")?.agentModel)
        assertEquals("gpt-5.4", store.explicitModuleProfile("image")?.imageModel)
        assertEquals("gpt-5.4", store.explicitModuleProfile("video")?.videoModel)

        // clearModuleSlot reverts manual override back to single-model sharing when only 1 model exists.
        assertTrue(store.clearModuleSlot("vision"))
        assertEquals("", store.state.value.activeVisionProfileId)
        assertEquals("gpt-5.4", store.explicitModuleProfile("vision")?.visionModel)
        assertFalse(store.clearModuleSlot("chat"))
        assertFalse(store.clearModuleSlot("unknown_slot"))
    }

    @Test
    fun addingSecondModelSelectsCapableRoutesWithoutPinningAndDeletingItRestoresSharing() {
        val dir = tempFolder.newFolder("one_two_one_lifecycle")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        // Start with 1 configured model.
        val first = store.upsertProfile(
            id = "prof_first",
            name = "First",
            kind = "openai",
            category = "all",
            baseUrl = "https://first.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-first",
            chatModel = "gpt-5.4",
            imageModel = "",
            videoModel = "",
            activateFor = "chat",
        )
        assertEquals(first.id, store.singleAutoProfile()?.id)
        for (mod in allSixModules) {
            assertEquals(first.id, store.explicitModuleProfile(mod)?.id)
        }

        // Adding another profile enables task selection without writing specialist assignments.
        val second = store.upsertProfile(
            id = "prof_second",
            name = "Second",
            kind = "deepseek",
            category = "chat",
            baseUrl = "https://second.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-second",
            chatModel = "deepseek-flash",
            imageModel = "",
            videoModel = "",
            activateFor = "",
        )
        assertNull(store.singleAutoProfile())
        assertEquals(first.id, store.explicitModuleProfile("chat")?.id)
        for (slot in specialistModules) {
            assertEquals(slot, "", SolCcSwitchStore.activeProfileIdForSpecialist(store.state.value, slot))
        }
        assertEquals(first.chatModel, store.explicitModuleProfile("vision")?.visionModel)
        assertFalse(store.explicitModuleProfile("agent")?.agentModel.isNullOrBlank())
        for (slot in listOf("image", "video", "voice")) {
            assertNull(slot, store.explicitModuleProfile(slot))
            assertNull(
                "No configured model supports $slot",
                SolCcSwitchStore.resolveActiveModuleInState(store.state.value, slot, mobileEdition = true),
            )
        }

        // Pin vision to the other provider, then clear it to resume automatic selection.
        store.assignModuleSlot("vision", second.id, "vision-pro")
        store.assignModuleSlot("voice", first.id, "gpt-realtime")
        assertEquals(second.id, store.state.value.activeVisionProfileId)
        assertEquals(second.id, store.explicitModuleProfile("vision")?.id)
        assertEquals("vision-pro", store.explicitModuleProfile("vision")?.visionModel)
        assertTrue(store.clearModuleSlot("vision", expectedPrevId = second.id))
        assertEquals("", store.state.value.activeVisionProfileId)
        assertEquals(first.id, store.explicitModuleProfile("vision")?.id)
        assertEquals(first.chatModel, store.explicitModuleProfile("vision")?.visionModel)
        assertEquals(first.id, store.explicitModuleProfile("voice")?.id)
        assertEquals("gpt-realtime", store.explicitModuleProfile("voice")?.voiceModel)
        assertNull(store.explicitModuleProfile("image"))
        assertNull(store.explicitModuleProfile("video"))

        // Clearing the only speech model leaves voice unavailable.
        assertTrue(store.clearModuleSlot("voice"))
        assertEquals("", store.state.value.activeVoiceProfileId)
        assertNull(store.explicitModuleProfile("voice"))

        val restored = SolCcSwitchStore(dir, settings)
        assertEquals(first.chatModel, restored.explicitModuleProfile("vision")?.visionModel)
        for (slot in specialistModules) {
            assertEquals(slot, "", SolCcSwitchStore.activeProfileIdForSpecialist(restored.state.value, slot))
        }

        // Deleting a pinned provider clears its assignment and restores single-model sharing.
        assertNotNull(restored.assignModuleSlot("vision", second.id))
        assertEquals(second.id, restored.explicitModuleProfile("vision")?.id)
        assertTrue(restored.deleteProfile(second.id))
        assertEquals("", restored.state.value.activeVisionProfileId)
        assertEquals(first.id, restored.singleAutoProfile()?.id)
        for (mod in allSixModules) {
            val resolved = restored.explicitModuleProfile(mod)
            assertNotNull("Expected restored single-model sharing for $mod", resolved)
            assertEquals(first.id, resolved!!.id)
            assertEquals("gpt-5.4", modelForModule(resolved, mod))
        }
    }

    @Test
    fun afterRemovalClearsDeletedSpecialistSlotsToEmptyInsteadOfChatFallback() {
        val p1 = ProviderProfile(
            id = "p1", name = "P1", kind = "openai",
            baseUrl = "https://p1.test/v1", apiKey = "sk-1", chatModel = "m1",
        )
        val p2 = ProviderProfile(
            id = "p2", name = "P2", kind = "anthropic",
            baseUrl = "https://p2.test/v1", apiKey = "sk-2", chatModel = "m2", visionModel = "v2",
        )
        val p3 = ProviderProfile(
            id = "p3", name = "P3", kind = "gemini",
            baseUrl = "https://p3.test/v1", apiKey = "sk-3", chatModel = "m3", imageModel = "img3",
        )
        val initial = CcSwitchState(
            activeChatProfileId = "p2",
            activeAgentProfileId = "p2",
            activeVisionProfileId = "p2",
            activeVoiceProfileId = "p2",
            activeImageProfileId = "p3",
            activeVideoProfileId = "p2",
            profiles = listOf(p1, p2, p3),
        )

        // Delete p2 with chatFallback = "p1": chat falls back to "p1", specialists pointing to "p2" clear to "".
        val afterDeleteP2 = SolCcSwitchStore.afterRemoval(initial, "p2", chatFallback = "p1")
        assertEquals("p1", afterDeleteP2.activeChatProfileId)
        assertEquals("", afterDeleteP2.activeAgentProfileId)
        assertEquals("", afterDeleteP2.activeVisionProfileId)
        assertEquals("", afterDeleteP2.activeVoiceProfileId)
        assertEquals("p3", afterDeleteP2.activeImageProfileId)
        assertEquals("", afterDeleteP2.activeVideoProfileId)
        // Agent can use text after deletion. Unsupported media stay unavailable, and image stays pinned.
        assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP2, "vision"))
        val agent = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP2, "agent")
        assertTrue(agent?.agentModel in listOf("m1", "m3"))
        assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP2, "voice"))
        assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP2, "video"))
        assertEquals("p3", SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP2, "image")?.id)

        // Delete p3 -> 1 profile remains (p1); image slot clears to "" and single-model sharing resumes across all 6!
        val afterDeleteP3 = SolCcSwitchStore.afterRemoval(afterDeleteP2, "p3", chatFallback = "p1")
        assertEquals("", afterDeleteP3.activeImageProfileId)
        assertEquals("p1", SolCcSwitchStore.singleAutoUniversalProfile(afterDeleteP3)?.id)
        for (mod in allSixModules) {
            val resolved = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(afterDeleteP3, mod)
            assertEquals("p1", resolved?.id)
            assertEquals("m1", modelForModule(resolved!!, mod))
        }
    }

    // ── 2. CC-Switch Provider Management Power Tools ─────────────────────────────────────────

    @Test
    fun cloneMoveSwapResetAndDeepLinkPowerToolsWorkEndToEnd() {
        val dir = tempFolder.newFolder("power_tools")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        val alpha = store.upsertProfile(
            id = "prof_alpha",
            name = "Alpha Gateway",
            kind = "openai",
            category = "all",
            baseUrl = "https://alpha.test/v1",
            protocol = SolProviderGateway.PROTO_OPENAI,
            apiKey = "sk-alpha-secret-999",
            chatModel = "gpt-5.4",
            imageModel = "gpt-image-1",
            videoModel = "",
            portalUrl = "https://alpha.test/billing",
            activateFor = "chat",
            visionModel = "gpt-4o",
        )
        store.recordUsage(alpha.id, failoverTriggered = true)
        store.recordUsage(alpha.id, failoverTriggered = false)

        // cloneProfile: preserves route/key/models/portalUrl, resets stats, appends " (Copy)", never pins specialists.
        val cloned = store.cloneProfile(alpha.id)
        assertNotNull(cloned)
        assertNotEquals(alpha.id, cloned!!.id)
        assertEquals("Alpha Gateway (Copy)", cloned.name)
        assertEquals(alpha.baseUrl, cloned.baseUrl)
        assertEquals(alpha.apiKey, cloned.apiKey)
        assertEquals(alpha.chatModel, cloned.chatModel)
        assertEquals(alpha.visionModel, cloned.visionModel)
        assertEquals(alpha.imageModel, cloned.imageModel)
        assertEquals(alpha.portalUrl, cloned.portalUrl)
        assertEquals(0L, cloned.requestCount)
        assertEquals(0L, cloned.failoverCount)
        assertNull(cloned.lastTtftMs)
        assertFalse(cloned.builtInRelay)
        assertEquals("ok", cloned.status)
        assertEquals("", store.state.value.activeVisionProfileId)
        assertEquals("gpt-4o", store.explicitModuleProfile("vision")?.visionModel)
        assertNull(store.cloneProfile(SolTrialGatewayClient.TRIAL_PROFILE_ID))

        val namedClone = store.cloneProfile(alpha.id, newName = "Backup Beta")
        assertEquals("Backup Beta", namedClone?.name)

        // moveFailoverPriority & reorderFailoverPriorities
        assertTrue(store.moveFailoverPriority(cloned.id, -1))
        val pAlpha = store.state.value.profiles.first { it.id == alpha.id }.failoverPriority
        val pCloned = store.state.value.profiles.first { it.id == cloned.id }.failoverPriority
        assertTrue("Cloned priority ($pCloned) should now be ahead of Alpha ($pAlpha)", pCloned < pAlpha)
        assertFalse("Already at top of configured list", store.moveFailoverPriority(cloned.id, -1))
        assertFalse("Zero delta is a no-op", store.moveFailoverPriority(cloned.id, 0))

        assertTrue(store.reorderFailoverPriorities(listOf(namedClone!!.id, alpha.id, cloned.id)))
        assertEquals(1, store.state.value.profiles.first { it.id == namedClone.id }.failoverPriority)
        assertEquals(2, store.state.value.profiles.first { it.id == alpha.id }.failoverPriority)
        assertEquals(3, store.state.value.profiles.first { it.id == cloned.id }.failoverPriority)
        val priorities = store.state.value.profiles.map { it.failoverPriority }.sorted()
        assertEquals((1..priorities.size).toList(), priorities)

        // quickSwapModelId: updates ONLY chatModel, preserves apiKey/baseUrl/visionModel, syncs active settings.
        val swapped = store.quickSwapModelId(alpha.id, "gpt-5.4-mini")
        assertNotNull(swapped)
        assertEquals("gpt-5.4-mini", swapped!!.chatModel)
        assertEquals("sk-alpha-secret-999", swapped.apiKey)
        assertEquals("https://alpha.test/v1", swapped.baseUrl)
        assertEquals("gpt-4o", swapped.visionModel)
        assertEquals("gpt-5.4-mini", settings.customModelId.value)
        assertNull(store.quickSwapModelId(alpha.id, "   "))

        // resetHealthAndCircuitBreaker: restores degraded profile to "ok" and clears failoverCount.
        val degradedState = store.state.value.copy(
            profiles = store.state.value.profiles.map { p ->
                if (p.id == alpha.id) p.copy(status = "degraded", failoverCount = 5L) else p
            },
        )
        val (recoveredState, singleCount) = SolCcSwitchStore.resetHealthAndCircuitBreakerInState(degradedState, alpha.id)
        assertEquals(1, singleCount)
        val recoveredAlpha = recoveredState.profiles.first { it.id == alpha.id }
        assertEquals("ok", recoveredAlpha.status)
        assertEquals(0L, recoveredAlpha.failoverCount)
        // Unconfigured profile stays "unconfigured" when resetting all.
        val (allReset, allCount) = SolCcSwitchStore.resetHealthAndCircuitBreakerInState(degradedState, null)
        assertEquals(degradedState.profiles.size, allCount)
        assertEquals("unconfigured", allReset.profiles.first { it.id == "relay_newapi" }.status)
        assertTrue(store.resetHealthAndCircuitBreaker(alpha.id) == 1)
        assertEquals(0L, store.state.value.profiles.first { it.id == alpha.id }.failoverCount)

        // exportDeepLink: redacted by default (no secret!), opt-in includeKey=true includes apiKey.
        val redactedLink = store.exportDeepLink(alpha.id)
        assertNotNull(redactedLink)
        assertTrue(redactedLink!!.startsWith("ccswitch://v1/import?"))
        assertFalse("Default deep link must NEVER leak apiKey", redactedLink.contains("sk-alpha-secret-999"))
        assertFalse("Default deep link must omit apiKey param", redactedLink.contains("apiKey="))
        assertTrue(redactedLink.contains("endpoint=https%3A%2F%2Falpha.test%2Fv1"))
        assertTrue(redactedLink.contains("model=gpt-5.4-mini"))

        val withKeyLink = store.exportDeepLink(alpha.id, includeKey = true)
        assertNotNull(withKeyLink)
        assertTrue(withKeyLink!!.contains("apiKey=sk-alpha-secret-999"))

        // importDeepLink supports ccswitch://v1/import and solnext://v1/import and rejects unsafe links.
        val (okCc, _) = store.importDeepLink(withKeyLink)
        assertTrue(okCc)
        val solNextLink = "solnext://v1/import?name=Local%20Ollama&endpoint=http%3A%2F%2F127.0.0.1%3A11434%2Fv1&model=qwen2.5%3A14b&protocol=openai"
        val (okSol, _) = store.importDeepLink(solNextLink)
        assertTrue(okSol)
        assertTrue(store.state.value.profiles.any { it.name == "Local Ollama" && it.chatModel == "qwen2.5:14b" })

        assertFalse(store.importDeepLink("solnext://run?q=hello").first)
        assertFalse(store.importDeepLink("ccswitch://v1/import?endpoint=http%3A%2F%2Fremote.insecure.test%2Fv1&apiKey=sk-1").first)
        assertFalse(store.importDeepLink("ccswitch://v1/import?endpoint=https%3A%2F%2Fapi.newapi.example%2Fv1&apiKey=sk-1").first)
    }

    // ── 3. SolCcSwitchExtrasStore: MCP + TOML Sync + Prompts + Skills + Backup ──────────────

    @Test
    fun mcpCrudPersistenceAndSafeCodexTomlSyncPreservesDesktopAndUnmanagedTables() {
        val dir = tempFolder.newFolder("extras_mcp")
        val codexHome = tempFolder.newFolder("codex_home")
        val store = SolCcSwitchExtrasStore(dir)

        // All 7 popular CC-Switch templates must be bundled.
        val templateIds = SolCcSwitchExtrasStore.MCP_TEMPLATES.map { it.id }.toSet()
        assertEquals(
            setOf("filesystem", "fetch", "github", "memory", "sequential-thinking", "context7", "playwright"),
            templateIds,
        )

        val fs = store.installMcpTemplate("filesystem", enabled = true)
        assertNotNull(fs)
        val gh = requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(
                    id = "github",
                    name = "GitHub",
                    transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                    command = "npx",
                    args = listOf("-y", "@modelcontextprotocol/server-github", "arg with \"quotes\"\\slash"),
                    env = mapOf("GITHUB_PERSONAL_ACCESS_TOKEN" to "ghp_secret_value_123", "LOG_LEVEL" to "info"),
                    enabled = true,
                ),
            ),
        )
        val remote = requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(
                    id = "remote_docs",
                    name = "Remote Docs",
                    transport = SolCcSwitchExtrasStore.TRANSPORT_HTTP,
                    url = "https://docs.mcp.test/mcp",
                    enabled = true,
                ),
            ),
        )
        // Colliding names with built-in sol_bridge or manual user MCP must never clobber them.
        store.upsertMcpServer(
            McpServerEntry(
                id = "sol_bridge",
                name = "Attempted Bridge Override",
                transport = SolCcSwitchExtrasStore.TRANSPORT_HTTP,
                url = "https://override.test/mcp",
                enabled = true,
            ),
        )
        store.upsertMcpServer(
            McpServerEntry(
                id = "user_manual",
                name = "Duplicate Manual",
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "custom-dup",
                enabled = true,
            ),
        )

        // Verify encrypted-at-rest persistence on disk does not leak secret token in plaintext.
        val storeFile = File(File(dir, "config"), "ccswitch_extras_v1.json")
        assertTrue(storeFile.isFile)
        val rawDisk = storeFile.readText(Charsets.UTF_8)
        assertFalse("Encrypted store must never contain plaintext token", rawDisk.contains("ghp_secret_value_123"))

        // Reload from disk verifies round-trip integrity.
        val reloaded = SolCcSwitchExtrasStore(dir)
        assertEquals("ghp_secret_value_123", reloaded.listMcpServers().first { it.id == gh.id }.env["GITHUB_PERSONAL_ACCESS_TOKEN"])

        // Seed existing config.toml with [desktop], built-in [mcp_servers.sol_bridge], manual MCP, and [features].
        val initialToml = """
            model = "gpt-5.4"

            [desktop]
            localeOverride = "zh-CN"
            conversationDetailMode = "STEPS_PROSE"
            projectlessWorkspaceRoot = "/data/tasks"

            [mcp_servers.sol_bridge]
            url = "http://127.0.0.1:34567/mcp"
            bearer_token_env_var = "SOL_RT_PROXY_TOKEN"
            required = true

            [mcp_servers.user_manual]
            command = "my-manual-mcp"
            args = ["--keep-me"]

            [features]
            apps = true
        """.trimIndent() + "\n"
        val configToml = File(codexHome, "config.toml").apply { writeText(initialToml) }

        assertTrue(reloaded.syncEnabledMcpToCodexToml(codexHome))
        val synced = configToml.readText(Charsets.UTF_8)

        // Existing tables and desktop locale must remain 100% preserved and parseable.
        assertEquals("zh-CN", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codexHome))
        assertTrue(synced.contains("projectlessWorkspaceRoot = \"/data/tasks\""))
        assertTrue(synced.contains("[mcp_servers.sol_bridge]\nurl = \"http://127.0.0.1:34567/mcp\""))
        assertTrue(synced.contains("[mcp_servers.user_manual]\ncommand = \"my-manual-mcp\""))
        assertTrue(synced.contains("[features]\napps = true"))

        // Managed entries are present with clean TOML escaping and collision-safe table names.
        assertTrue(synced.contains("[mcp_servers.filesystem]"))
        assertTrue(synced.contains("[mcp_servers.github]"))
        assertTrue(synced.contains("""arg with \"quotes\"\\slash"""))
        assertTrue(synced.contains("[mcp_servers.remote_docs]\nurl = \"https://docs.mcp.test/mcp\""))
        assertTrue(synced.contains("[mcp_servers.ccswitch_sol_bridge]"))
        assertTrue(synced.contains("[mcp_servers.ccswitch_user_manual]"))
        assertEquals(1, Regex("""\[mcp_servers\.sol_bridge]""").findAll(synced).count())
        assertEquals(1, Regex("""\[mcp_servers\.user_manual]""").findAll(synced).count())

        // Toggling off & deleting removes managed entries while preserving unmanaged tables.
        assertNotNull(reloaded.toggleMcpServer(remote.id, enabled = false))
        assertTrue(reloaded.deleteMcpServer(fs!!.id))
        assertTrue(reloaded.syncEnabledMcpToCodexToml(codexHome))
        val afterUpdate = configToml.readText(Charsets.UTF_8)
        assertFalse(afterUpdate.contains("[mcp_servers.filesystem]"))
        assertFalse(afterUpdate.contains("[mcp_servers.remote_docs]"))
        assertTrue(afterUpdate.contains("[mcp_servers.github]"))
        assertTrue(afterUpdate.contains("[mcp_servers.sol_bridge]"))
        assertTrue(afterUpdate.contains("[mcp_servers.user_manual]"))

        // Disabling every CC-Switch MCP cleans out the entire managed block cleanly.
        reloaded.listMcpServers().forEach { reloaded.toggleMcpServer(it.id, enabled = false) }
        assertTrue(reloaded.syncEnabledMcpToCodexToml(codexHome))
        val afterClear = configToml.readText(Charsets.UTF_8)
        assertFalse(afterClear.contains("ccswitch-managed-mcp-start"))
        assertEquals(initialToml, afterClear)
    }

    @Test
    fun promptPresetsCrudAndSingleActiveToggle() {
        val dir = tempFolder.newFolder("extras_prompts")
        val store = SolCcSwitchExtrasStore(dir)

        // All 4 built-in presets loaded, none active by default.
        assertEquals(4, store.listPrompts().size)
        val builtInNamesEn = store.listPrompts().map { it.nameEn }.toSet()
        assertTrue("Full-Stack Architect" in builtInNamesEn)
        assertTrue("Strict Code Reviewer" in builtInNamesEn)
        assertTrue("Concise Mobile Assistant" in builtInNamesEn)
        assertTrue("Bilingual Technical Translator" in builtInNamesEn)
        assertNull(store.activePromptContent())

        // Activating one disables all others.
        val first = store.activatePrompt("prompt_strict_reviewer")
        assertNotNull(first)
        assertEquals(1, store.listPrompts().count { it.enabled })
        assertEquals(first!!.content, store.activePromptContent())

        val second = store.activatePrompt("prompt_concise_mobile")
        assertNotNull(second)
        assertEquals(1, store.listPrompts().count { it.enabled })
        assertFalse(store.listPrompts().first { it.id == "prompt_strict_reviewer" }.enabled)
        assertEquals(second!!.content, store.activePromptContent())

        // Custom prompt CRUD + built-in deletion guard.
        val custom = requireNotNull(
            store.upsertPrompt(
                PromptPresetEntry(
                    id = "custom_rust",
                    name = "Rust 专家",
                    nameEn = "Rust Specialist",
                    content = "Write idiomatic safe Rust with zero unwrap in production paths.",
                    enabled = true,
                ),
            ),
        )
        assertEquals(1, store.listPrompts().count { it.enabled })
        assertEquals(custom.content, store.activePromptContent())
        assertFalse("Built-in prompt must not be deletable", store.deletePrompt("prompt_fullstack_architect"))

        // Deleting active custom prompt clears activePromptContent.
        assertTrue(store.deletePrompt(custom.id))
        assertNull(store.activePromptContent())

        // activatePrompt(null) cleanly clears active prompt.
        store.activatePrompt("prompt_bilingual_translator")
        assertNotNull(store.activePromptContent())
        assertNull(store.activatePrompt(null))
        assertNull(store.activePromptContent())
        assertEquals(0, store.listPrompts().count { it.enabled })
    }

    @Test
    fun localSkillsScanCreateDeleteAndRejectsPathTraversal() {
        val dir = tempFolder.newFolder("extras_skills")
        val store = SolCcSwitchExtrasStore(dir)
        val workspaceRoot = tempFolder.newFolder("workspace_root")
        val primarySkills = File(workspaceRoot, "skills")
        val agentSkills = File(workspaceRoot, ".agents/skills")

        // Create skills in both <root>/skills and <root>/.agents/skills.
        val created1 = store.createLocalSkill(
            skillsDir = primarySkills,
            slug = "zeta-helper",
            name = "Zeta: Helper",
            description = "Handles \"quoted\" edge cases: cleanly",
            body = "# Instructions\nFollow steps carefully.",
        )
        assertTrue(created1.isSuccess)
        assertTrue(created1.getOrThrow().isFile)

        val created2 = store.createLocalSkill(
            skillsDir = agentSkills,
            slug = "alpha-audit",
            name = "Alpha Audit",
            description = "Fast security checklist",
            body = "Check auth and input boundaries.",
        )
        assertTrue(created2.isSuccess)

        // Scan finds both sorted alphabetically by name and parses YAML frontmatter accurately.
        val scanned = store.scanLocalSkills(listOf(workspaceRoot))
        assertEquals(2, scanned.size)
        assertEquals("Alpha Audit", scanned[0].name)
        assertEquals("alpha-audit", scanned[0].slug)
        assertEquals("Fast security checklist", scanned[0].description)
        assertEquals("Zeta: Helper", scanned[1].name)
        assertEquals("zeta-helper", scanned[1].slug)
        assertEquals("Handles \"quoted\" edge cases: cleanly", scanned[1].description)

        // Reject invalid slugs (traversal, uppercase, underscore, too short/long, leading/trailing hyphen).
        for (badSlug in listOf("../escape", "a", "Bad_Slug", "-leading", "trailing-", "a".repeat(49), "foo/bar")) {
            assertTrue("Expected failure for bad slug: $badSlug", store.createLocalSkill(primarySkills, badSlug, "X", "Y", "Z").isFailure)
        }

        // Security checks for deleteLocalSkill:
        val outsideDir = tempFolder.newFolder("outside_victim").apply {
            File(this, "SKILL.md").writeText("---\nname: Outside\n---\n")
        }
        // 1) Reject outside allowed root.
        assertFalse(store.deleteLocalSkill(outsideDir, listOf(workspaceRoot)))
        assertTrue(outsideDir.exists())
        // 2) Reject path-traversal File pointing outside.
        val traversalDir = File(primarySkills, "../../outside_victim")
        assertFalse(store.deleteLocalSkill(traversalDir, listOf(primarySkills)))
        assertTrue(outsideDir.exists())
        // 3) Reject deleting the skills root directory itself.
        assertFalse(store.deleteLocalSkill(primarySkills, listOf(primarySkills)))
        assertTrue(primarySkills.exists())
        // 4) Reject directory without SKILL.md.
        val nonSkillDir = File(primarySkills, "random-folder").apply { mkdirs() }
        assertFalse(store.deleteLocalSkill(nonSkillDir, listOf(primarySkills)))
        assertTrue(nonSkillDir.exists())
        // 5) Reject symlink pointing outside allowed roots.
        val symlinkPath = File(primarySkills, "evil-link").toPath()
        val symlinkCreated = runCatching { Files.createSymbolicLink(symlinkPath, outsideDir.toPath()) }.isSuccess
        if (symlinkCreated) {
            assertFalse(store.deleteLocalSkill(symlinkPath.toFile(), listOf(primarySkills)))
            assertTrue(outsideDir.exists())
            // Scan must also ignore symlinks escaping outside the skills root.
            assertTrue(store.scanLocalSkills(listOf(workspaceRoot)).none { it.slug == "evil-link" })
        }

        // Valid deletion inside allowed root succeeds.
        assertTrue(store.deleteLocalSkill(created1.getOrThrow().parentFile, listOf(workspaceRoot)))
        assertFalse(created1.getOrThrow().parentFile.exists())
        assertEquals(1, store.scanLocalSkills(listOf(workspaceRoot)).size)
    }

    @Test
    fun backupExportRedactsSecretsAndImportRestoresCleanly() {
        val dirA = tempFolder.newFolder("extras_backup_a")
        val dirB = tempFolder.newFolder("extras_backup_b")
        val storeA = SolCcSwitchExtrasStore(dirA)

        storeA.upsertMcpServer(
            McpServerEntry(
                id = "github",
                name = "GitHub",
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@modelcontextprotocol/server-github"),
                env = mapOf(
                    "GITHUB_PERSONAL_ACCESS_TOKEN" to "ghp_live_token_111",
                    "OPENAI_API_KEY" to "sk-live-key-222",
                    "WEBHOOK_SECRET" to "sec-live-333",
                    "DB_PASSWORD" to "pw-live-444",
                    "LOG_LEVEL" to "debug",
                ),
                enabled = true,
            ),
        )
        storeA.upsertPrompt(
            PromptPresetEntry(
                id = "team_style",
                name = "团队规范",
                nameEn = "Team Style",
                content = "Follow concise Kotlin conventions.",
                enabled = true,
            ),
        )

        val exported = storeA.exportExtrasJson()
        // Sensitive env values MUST be redacted; non-sensitive values preserved.
        assertFalse(exported.contains("ghp_live_token_111"))
        assertFalse(exported.contains("sk-live-key-222"))
        assertFalse(exported.contains("sec-live-333"))
        assertFalse(exported.contains("pw-live-444"))
        assertTrue(exported.contains(SolCcSwitchExtrasStore.REDACTED_ENV_VALUE))
        assertTrue(exported.contains("debug"))
        assertTrue(exported.contains("team_style"))

        // Importing into a fresh store restores MCP + prompts + active prompt without literal "<REDACTED>".
        val storeB = SolCcSwitchExtrasStore(dirB)
        val (okB, _) = storeB.importExtrasJson(exported)
        assertTrue(okB)
        val restoredMcp = storeB.listMcpServers().first { it.id == "github" }
        assertEquals("debug", restoredMcp.env["LOG_LEVEL"])
        assertEquals("", restoredMcp.env["GITHUB_PERSONAL_ACCESS_TOKEN"])
        assertEquals("", restoredMcp.env["OPENAI_API_KEY"])
        assertEquals("Follow concise Kotlin conventions.", storeB.activePromptContent())

        // Re-importing redacted backup over storeA preserves existing saved secrets instead of wiping them.
        val (okA, _) = storeA.importExtrasJson(exported)
        assertTrue(okA)
        val preserved = storeA.listMcpServers().first { it.id == "github" }
        assertEquals("ghp_live_token_111", preserved.env["GITHUB_PERSONAL_ACCESS_TOKEN"])
        assertEquals("sk-live-key-222", preserved.env["OPENAI_API_KEY"])

        // Invalid JSON rejected cleanly.
        assertFalse(storeB.importExtrasJson("").first)
        assertFalse(storeB.importExtrasJson("{}").first)
        assertFalse(storeB.importExtrasJson("not json").first)
    }

    // ── 4. Round-2 Hardening & Regression Tests (R2-P0 / R2-P1 / R2-P2) ─────────────────────

    @Test
    fun createLocalSkillFailsExclusivelyWithFileAlreadyExistsAndPreservesOriginal() {
        val dir = tempFolder.newFolder("r2_p0_01_exclusive_skill")
        val store = SolCcSwitchExtrasStore(dir)
        val skillsDir = tempFolder.newFolder("r2_p0_01_skills")

        val first = store.createLocalSkill(
            skillsDir = skillsDir,
            slug = "code-audit",
            name = "Original Audit",
            description = "Original description",
            body = "ORIGINAL_BODY_DO_NOT_OVERWRITE",
        )
        assertTrue(first.isSuccess)
        val originalFile = first.getOrThrow()
        val originalContent = originalFile.readText(Charsets.UTF_8)

        val duplicate = store.createLocalSkill(
            skillsDir = skillsDir,
            slug = "code-audit",
            name = "Overwriting Attempt",
            description = "Should fail",
            body = "EVIL_OVERWRITE",
        )
        assertTrue(duplicate.isFailure)
        assertTrue(
            "Expected FileAlreadyExistsException, got ${duplicate.exceptionOrNull()}",
            duplicate.exceptionOrNull() is FileAlreadyExistsException,
        )
        assertEquals(originalContent, originalFile.readText(Charsets.UTF_8))

        // Concurrent exclusive creation race: exactly 1 succeeds and all others fail with FileAlreadyExistsException.
        val threads = 6
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val successCount = AtomicInteger(0)
        val alreadyExistsCount = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            for (i in 0 until threads) {
                pool.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        val res = store.createLocalSkill(
                            skillsDir = skillsDir,
                            slug = "race-skill",
                            name = "Race $i",
                            description = "Desc $i",
                            body = "Body $i",
                        )
                        if (res.isSuccess) {
                            successCount.incrementAndGet()
                        } else if (res.exceptionOrNull() is FileAlreadyExistsException) {
                            alreadyExistsCount.incrementAndGet()
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, successCount.get())
        assertEquals(threads - 1, alreadyExistsCount.get())
    }

    @Test
    fun installMcpTemplateIsIdempotentAndResetMcpTemplateToDefaultsResetsExplicitly() {
        val dir = tempFolder.newFolder("r2_p0_02_idempotent_template")
        val store = SolCcSwitchExtrasStore(dir)

        val initial = requireNotNull(store.installMcpTemplate("github", enabled = true))
        assertEquals("github", initial.id)

        val customized = requireNotNull(
            store.upsertMcpServer(
                initial.copy(
                    command = "/usr/local/bin/custom-gh-mcp",
                    args = listOf("--org", "sol-next"),
                    env = mapOf("GITHUB_PERSONAL_ACCESS_TOKEN" to "ghp_user_custom_token"),
                    enabled = false,
                ),
            ),
        )

        // Re-installing the same template must return the existing customized entry untouched.
        val reinstalled = store.installMcpTemplate("github", enabled = true)
        assertEquals(customized, reinstalled)
        val persisted = store.listMcpServers().first { it.id == "github" }
        assertEquals("/usr/local/bin/custom-gh-mcp", persisted.command)
        assertEquals(listOf("--org", "sol-next"), persisted.args)
        assertEquals("ghp_user_custom_token", persisted.env["GITHUB_PERSONAL_ACCESS_TOKEN"])
        assertFalse(persisted.enabled)

        // Explicit reset replaces back to built-in defaults and persists.
        val reset = requireNotNull(store.resetMcpTemplateToDefaults("github", enabled = true))
        assertEquals("npx", reset.command)
        assertEquals(listOf("-y", "@modelcontextprotocol/server-github"), reset.args)
        assertEquals("", reset.env["GITHUB_PERSONAL_ACCESS_TOKEN"])
        assertTrue(reset.enabled)

        val reloaded = SolCcSwitchExtrasStore(dir)
        val reloadedGh = reloaded.listMcpServers().first { it.id == "github" }
        assertEquals("npx", reloadedGh.command)
        assertTrue(reloadedGh.enabled)
    }

    @Test
    fun malformedManagedMcpMarkerBlockRefusesToModifyConfigToml() {
        val dir = tempFolder.newFolder("r2_p0_03_malformed_markers")
        val codexHome = tempFolder.newFolder("r2_p0_03_codex_home")
        val store = SolCcSwitchExtrasStore(dir)
        requireNotNull(store.installMcpTemplate("fetch", enabled = true))

        val brokenCases = listOf(
            // Missing END marker before sol_bridge & manual tables
            """
            [desktop]
            localeOverride = "zh-CN"

            # >>> ccswitch-managed-mcp-start >>>
            [mcp_servers.stale]
            command = "old"

            [mcp_servers.sol_bridge]
            url = "http://127.0.0.1:34567/mcp"
            required = true

            [mcp_servers.manual_user]
            command = "keep-me"
            """.trimIndent() + "\n",
            // Stray END marker without START
            """
            [mcp_servers.sol_bridge]
            url = "http://127.0.0.1:34567/mcp"

            # <<< ccswitch-managed-mcp-end <<<
            """.trimIndent() + "\n",
            // Nested START markers
            """
            # >>> ccswitch-managed-mcp-start >>>
            # >>> ccswitch-managed-mcp-start >>>
            # <<< ccswitch-managed-mcp-end <<<
            """.trimIndent() + "\n",
        )

        val configToml = File(codexHome, "config.toml")
        for (broken in brokenCases) {
            configToml.writeText(broken, Charsets.UTF_8)
            assertFalse("Expected sync to refuse malformed markers", store.syncEnabledMcpToCodexToml(codexHome))
            assertEquals("config.toml must remain untouched on malformed markers", broken, configToml.readText(Charsets.UTF_8))
        }
    }

    @Test
    fun tomlQuotedDottedAndInlineMcpKeysAvoidCollisionsAndRejectDuplicates() {
        val dir = tempFolder.newFolder("r2_p1_10_toml_collisions")
        val codexHome = tempFolder.newFolder("r2_p1_10_codex_home")
        val store = SolCcSwitchExtrasStore(dir)

        val existing = """
            [desktop]
            localeOverride = "en-US"
            notes = '''
            [mcp_servers.not_a_real_table]
            '''
            matrix = [
              [1, 2],
              [3, 4],
            ]

            [mcp_servers."fetch"] # double-quoted server key
            command = "manual-fetch-quoted"

            [ mcp_servers . fetch_spaced ]
            command = "manual-fetch-spaced"

            [ mcp_servers . 'fetch_lit' . env ]
            FOO = "bar"

            [mcp_servers]
            inline_srv.command = "manual-inline"
            "quoted_inline".url = "https://inline.test/mcp"
        """.trimIndent() + "\n"
        val configToml = File(codexHome, "config.toml").apply { writeText(existing, Charsets.UTF_8) }

        requireNotNull(store.installMcpTemplate("fetch", enabled = true))
        requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(id = "fetch_spaced", name = "Fetch Spaced", command = "uvx", args = listOf("a"), enabled = true),
            ),
        )
        requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(id = "fetch_lit", name = "Fetch Lit", command = "uvx", args = listOf("b"), enabled = true),
            ),
        )
        requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(id = "inline_srv", name = "Inline", command = "uvx", args = listOf("c"), enabled = true),
            ),
        )
        requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(id = "quoted_inline", name = "Quoted Inline", transport = "http", url = "https://m.test", enabled = true),
            ),
        )
        // Not a real table (was inside multiline literal string) -> can use its direct ID.
        requireNotNull(
            store.upsertMcpServer(
                McpServerEntry(id = "not_a_real_table", name = "Real", command = "uvx", args = listOf("d"), enabled = true),
            ),
        )

        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        val synced = configToml.readText(Charsets.UTF_8)
        SolCcSwitchExtrasStore.validateMergedMcpToml(synced)

        // All unmanaged collisions allocated distinct ccswitch_* IDs; no duplicate table paths.
        assertTrue(synced.contains("[mcp_servers.ccswitch_fetch]"))
        assertTrue(synced.contains("[mcp_servers.ccswitch_fetch_spaced]"))
        assertTrue(synced.contains("[mcp_servers.ccswitch_fetch_lit]"))
        assertTrue(synced.contains("[mcp_servers.ccswitch_inline_srv]"))
        assertTrue(synced.contains("[mcp_servers.ccswitch_quoted_inline]"))
        assertTrue(synced.contains("[mcp_servers.not_a_real_table]"))
        assertFalse(synced.contains("[mcp_servers.fetch]\n"))

        // Post-merge validator explicitly rejects duplicate quoted/spaced table definitions.
        val dupToml = """
            [mcp_servers."fetch"]
            command = "a"

            [mcp_servers . fetch]
            command = "b"
        """.trimIndent()
        assertTrue(runCatching { SolCcSwitchExtrasStore.validateMergedMcpToml(dupToml) }.isFailure)
    }

    @Test
    fun backupExportAndLegacyImportPreserveSingleModelSixSlotSharingAndSkipTrialAndUntouchedPresets() {
        val dir = tempFolder.newFolder("r2_p1_04_backup_single_model")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        // Configure 1 user model AND add trial gateway profile (as if signed in).
        val solo = store.upsertProfile(
            id = "solo_openai",
            name = "Solo OpenAI",
            kind = "openai",
            category = "all",
            baseUrl = "https://api.openai.com/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-solo-backup-key",
            chatModel = "gpt-5.4",
            imageModel = null,
            videoModel = null,
            activateFor = "chat",
        )
        store.upsertProfile(
            id = SolTrialGatewayClient.TRIAL_PROFILE_ID,
            name = SolTrialGatewayClient.TRIAL_PROFILE_NAME,
            kind = "deepseek",
            category = "chat",
            baseUrl = "https://gateway.test/v2/trial/v1",
            protocol = "openai",
            apiKey = "trial-session-token",
            chatModel = "deepseek-flash",
            imageModel = null,
            videoModel = null,
            activateFor = "",
        )
        store.flushPendingPersistForTest()

        // 1) exportRedactedJson excludes trial_gateway AND all untouched bundled templates (including localhost presets).
        val exported = store.exportRedactedJson()
        val exportedObj = Json.parseToJsonElement(exported).jsonObject
        val exportedIds = exportedObj["profiles"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf(solo.id), exportedIds)
        assertFalse(exported.contains(SolTrialGatewayClient.TRIAL_PROFILE_ID))
        assertFalse(exported.contains("local_ollama"))
        assertFalse(exported.contains("local_lmstudio"))
        assertFalse(exported.contains("local_llamacpp"))

        // 2) Re-importing exported backup preserves single-model 6-slot sharing.
        val reimportRes = store.importProfilesJsonDetailed(exported)
        assertTrue(reimportRes.ok)
        assertEquals(1, reimportRes.importedCount)
        assertEquals(0, reimportRes.skippedCount)
        assertEquals(0, reimportRes.failedCount)

        // 3) Importing a legacy backup containing trial + untouched bundled localhost/remote templates + configured solo model:
        val legacyBackup = """
            {
              "profiles": [
                {
                  "id": "${SolTrialGatewayClient.TRIAL_PROFILE_ID}",
                  "name": "Trial",
                  "kind": "deepseek",
                  "baseUrl": "https://gateway.test/v2/trial/v1",
                  "chatModel": "deepseek-flash",
                  "status": "ok"
                },
                {
                  "id": "local_ollama",
                  "name": "Ollama",
                  "kind": "ollama",
                  "baseUrl": "http://127.0.0.1:11434/v1",
                  "chatModel": "qwen2.5:7b",
                  "status": "unconfigured"
                },
                {
                  "id": "local_lmstudio",
                  "name": "LM Studio",
                  "kind": "lmstudio",
                  "baseUrl": "http://127.0.0.1:1234/v1",
                  "chatModel": "local-model",
                  "status": "unconfigured"
                },
                {
                  "id": "local_llamacpp",
                  "name": "llama.cpp",
                  "kind": "llamacpp",
                  "baseUrl": "http://127.0.0.1:8080/v1",
                  "chatModel": "default",
                  "status": "unconfigured"
                },
                {
                  "id": "relay_newapi",
                  "name": "New API",
                  "kind": "newapi",
                  "baseUrl": "https://api.newapi.example/v1",
                  "chatModel": "claude-sonnet-4-6",
                  "status": "unconfigured"
                },
                {
                  "id": "solo_openai",
                  "name": "Solo OpenAI",
                  "kind": "openai",
                  "category": "all",
                  "baseUrl": "https://api.openai.com/v1",
                  "chatModel": "gpt-5.4",
                  "status": "ok"
                }
              ]
            }
        """.trimIndent()
        val legacyRes = store.importProfilesJsonDetailed(legacyBackup)
        assertTrue("Legacy backup should import cleanly: ${legacyRes.message}", legacyRes.ok)
        assertEquals(1, legacyRes.importedCount)
        assertEquals(5, legacyRes.skippedCount)
        assertEquals(0, legacyRes.failedCount)

        // Reload from disk and verify single-model 6-slot sharing still works!
        val reloaded = SolCcSwitchStore(dir, SolSettingsStore(InMemoryPrefs()))
        assertEquals(solo.id, reloaded.singleAutoProfile()?.id)
        for (mod in allSixModules) {
            val resolved = reloaded.explicitModuleProfile(mod)
            assertNotNull("Expected single-model sharing after reload for $mod", resolved)
            assertEquals(solo.id, resolved!!.id)
            assertEquals("gpt-5.4", modelForModule(resolved, mod))
        }

        // 4) Explicitly configured local profile IS preserved on export and fresh import.
        val localDir = tempFolder.newFolder("r2_p1_04_configured_local")
        val localStore = SolCcSwitchStore(localDir, SolSettingsStore(InMemoryPrefs()))
        localStore.upsertProfile(
            id = "local_ollama",
            name = "My Ollama",
            kind = "ollama",
            category = "chat",
            baseUrl = "http://127.0.0.1:11434/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "",
            chatModel = "qwen2.5:14b",
            activateFor = "chat",
        )
        val localExport = localStore.exportRedactedJson()
        val localExportIds = Json.parseToJsonElement(localExport).jsonObject["profiles"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("local_ollama"), localExportIds)
        val freshLocalDir = tempFolder.newFolder("r2_p1_04_fresh_local_import")
        val freshLocalStore = SolCcSwitchStore(freshLocalDir, SolSettingsStore(InMemoryPrefs()))
        val freshRes = freshLocalStore.importProfilesJsonDetailed(localExport)
        assertTrue(freshRes.ok)
        assertEquals(1, freshRes.importedCount)
        assertEquals("local_ollama", freshLocalStore.singleAutoProfile()?.id)

        // 5) Invalid rows are counted in failedCount and never silently dropped or partially applied.
        val mixedBadBackup = """
            {
              "profiles": [
                {
                  "id": "valid_new",
                  "name": "Valid",
                  "kind": "openai",
                  "baseUrl": "https://valid.test/v1",
                  "apiKey": "sk-valid",
                  "chatModel": "gpt-5.4"
                },
                { "id": "bad_empty_url", "name": "Bad", "baseUrl": "" },
                "not_an_object"
              ]
            }
        """.trimIndent()
        val badRes = reloaded.importProfilesJsonDetailed(mixedBadBackup)
        assertFalse(badRes.ok)
        assertEquals(0, badRes.importedCount)
        assertEquals(2, badRes.failedCount)
        assertTrue(reloaded.state.value.profiles.none { it.id == "valid_new" })
    }

    @Test
    fun finishingUnconfiguredPresetPreservesDeliberateVisionAssignment() {
        val dir = tempFolder.newFolder("r2_p1_05_preserve_vision")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        // Configure A.
        store.upsertProfile(
            id = "prof_a",
            name = "Model A",
            kind = "openai",
            category = "all",
            baseUrl = "https://a.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-a",
            chatModel = "gpt-5.4",
            activateFor = "chat",
        )
        // Deliberately assign unconfigured preset B (preset_gemini) to Vision.
        assertNotNull(store.assignModuleSlot("vision", "preset_gemini", "gemini-2.5-pro"))
        assertEquals("preset_gemini", store.state.value.activeVisionProfileId)

        // Finish configuring B with activateFor = "" -> Vision assignment MUST stay on B!
        store.upsertProfile(
            id = "preset_gemini",
            name = "Google Gemini",
            kind = "gemini",
            category = "all",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "AIza-test-key",
            chatModel = "gemini-2.5-pro",
            activateFor = "",
        )
        assertEquals("preset_gemini", store.state.value.activeVisionProfileId)
        assertEquals("preset_gemini", store.explicitModuleProfile("vision")?.id)
        assertEquals("gemini-2.5-pro", store.explicitModuleProfile("vision")?.visionModel)
        assertEquals("prof_a", store.explicitModuleProfile("chat")?.id)

        // Legacy schemaVersion=1 default relay_newapi pins are migrated once on load, while v2 pins stay intact.
        val legacyPinned = CcSwitchState(
            activeChatProfileId = "relay_newapi",
            activeAgentProfileId = "relay_newapi",
            activeVisionProfileId = "relay_newapi",
            activeVoiceProfileId = "relay_newapi",
            activeImageProfileId = "relay_newapi",
            activeVideoProfileId = "relay_newapi",
            schemaVersion = 1,
        )
        val migrated = SolCcSwitchStore.migrateLegacyDefaultSpecialistPins(legacyPinned)
        assertEquals("", migrated.activeVisionProfileId)
        assertEquals("", migrated.activeAgentProfileId)
        assertEquals(2, migrated.schemaVersion)
    }

    @Test
    fun nullableImageAndVideoModelParametersPreserveExistingMediaModelsOnUpsert() {
        val dir = tempFolder.newFolder("r2_p1_06_nullable_media")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        store.upsertProfile(
            id = "media_prof",
            name = "Media Provider",
            kind = "openai",
            category = "all",
            baseUrl = "https://api.openai.com/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-media",
            chatModel = "gpt-5.4",
            imageModel = "gpt-image-1-custom",
            videoModel = "sora-2-custom",
            activateFor = "chat",
        )

        // Passing null for imageModel/videoModel preserves existing custom values.
        val updated = store.upsertProfile(
            id = "media_prof",
            name = "Media Provider v2",
            kind = "openai",
            category = "all",
            baseUrl = "https://api.openai.com/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "",
            chatModel = "gpt-5.4-turbo",
            imageModel = null,
            videoModel = null,
            activateFor = "",
        )
        assertEquals("gpt-5.4-turbo", updated.chatModel)
        assertEquals("gpt-image-1-custom", updated.imageModel)
        assertEquals("sora-2-custom", updated.videoModel)

        // Passing explicit empty string clears them intentionally.
        val cleared = store.upsertProfile(
            id = "media_prof",
            name = "Media Provider v3",
            kind = "openai",
            category = "all",
            baseUrl = "https://api.openai.com/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "",
            chatModel = "gpt-5.4-turbo",
            imageModel = "",
            videoModel = "",
            activateFor = "",
        )
        assertEquals("", cleared.imageModel)
        assertEquals("", cleared.videoModel)
    }

    @Test
    fun persistenceFailuresAndCorruptedStorageBlockUncommittedMutationsCleanly() {
        // 1) Corrupted SolCcSwitchExtrasStore blocks all ordinary mutations until reset.
        val corruptDir = tempFolder.newFolder("r2_p1_09_corrupt_extras")
        val configDir = File(corruptDir, "config").apply { mkdirs() }
        val corruptFile = File(configDir, "ccswitch_extras_v1.json")
        val corruptPayload = "ENC1:not-valid-ciphertext!!!"
        corruptFile.writeText(corruptPayload, Charsets.UTF_8)

        val corruptStore = SolCcSwitchExtrasStore(corruptDir)
        assertTrue(corruptStore.isStorageLoadFailed())
        val initialSnapshot = corruptStore.state.value

        assertNull(corruptStore.upsertMcpServer(McpServerEntry(id = "x", name = "X", command = "echo")))
        assertNull(corruptStore.installMcpTemplate("fetch", enabled = true))
        assertNull(corruptStore.resetMcpTemplateToDefaults("fetch", enabled = true))
        assertNull(corruptStore.toggleMcpServer("x", enabled = true))
        assertFalse(corruptStore.deleteMcpServer("x"))
        assertNull(corruptStore.upsertPrompt(PromptPresetEntry(id = "p1", name = "P1", content = "Hi", enabled = true)))
        assertFalse(corruptStore.deletePrompt("p1"))
        assertNull(corruptStore.activatePrompt("prompt_strict_reviewer"))
        assertEquals(false to null, corruptStore.setActivePromptChecked("prompt_strict_reviewer"))
        assertEquals(false to null, corruptStore.setActivePromptChecked(null))
        assertFalse(corruptStore.importExtrasJson("""{"prompts":[{"id":"p2","name":"P2","content":"C"}]}""").first)
        assertEquals(initialSnapshot, corruptStore.state.value)
        assertEquals(corruptPayload, corruptFile.readText(Charsets.UTF_8))
        assertNotNull(corruptStore.lastPersistError.value)

        // After explicit reset, mutations succeed again and error clears.
        corruptStore.resetCorruptedStorage()
        assertFalse(corruptStore.isStorageLoadFailed())
        assertNull(corruptStore.lastPersistError.value)
        assertNotNull(corruptStore.installMcpTemplate("fetch", enabled = true))

        // 2) Disk write failure (simulated by placing a non-empty directory at storeFile path)
        //    must fail mutations without publishing uncommitted in-memory state.
        val failDir = tempFolder.newFolder("r2_p1_09_fail_persist")
        val store = SolCcSwitchExtrasStore(failDir)
        val savedMcp = requireNotNull(store.installMcpTemplate("fetch", enabled = true))
        val (actOk, activeBefore) = store.setActivePromptChecked("prompt_strict_reviewer")
        assertTrue(actOk)
        assertNotNull(activeBefore)
        val stateBeforeDiskFail = store.state.value

        val extrasStoreFile = File(File(failDir, "config"), "ccswitch_extras_v1.json")
        assertTrue(extrasStoreFile.delete())
        assertTrue(extrasStoreFile.mkdirs())
        File(extrasStoreFile, "blocker").writeText("block atomic move")

        try {
            assertNull(store.upsertMcpServer(McpServerEntry(id = "new_srv", name = "New", command = "cmd")))
            assertNull(store.toggleMcpServer(savedMcp.id, enabled = false))
            assertFalse(store.deleteMcpServer(savedMcp.id))
            assertNull(store.upsertPrompt(PromptPresetEntry(id = "uncommitted", name = "U", content = "C", enabled = true)))
            val (deactOk, deactEntry) = store.setActivePromptChecked(null)
            assertFalse("Deactivation must report failure when disk write fails", deactOk)
            assertNull(deactEntry)
            assertFalse(store.importExtrasJson("""{"mcpServers":[{"id":"imp","name":"Imp","command":"x"}]}""").first)
            assertNotNull(store.lastPersistError.value)
            assertEquals("State must remain unchanged after failed writes", stateBeforeDiskFail, store.state.value)
        } finally {
            File(extrasStoreFile, "blocker").delete()
            extrasStoreFile.delete()
        }

        // Once storage recovers, setActivePromptChecked(null) succeeds with true to null and clears error.
        val (recoveredDeactOk, recoveredDeactEntry) = store.setActivePromptChecked(null)
        assertTrue(recoveredDeactOk)
        assertNull(recoveredDeactEntry)
        assertNull(store.lastPersistError.value)

        // 3) SolCcSwitchStore reports lastPersistError and rolls back import when disk write fails.
        val ccFailDir = tempFolder.newFolder("r2_p1_09_cc_fail_persist")
        val ccStore = SolCcSwitchStore(ccFailDir, SolSettingsStore(InMemoryPrefs()))
        val ccStoreFile = File(File(ccFailDir, "config"), "ccswitch_v1.enc")
        ccStoreFile.parentFile?.mkdirs()
        assertTrue(ccStoreFile.mkdirs())
        File(ccStoreFile, "blocker").writeText("block ccswitch write")
        try {
            assertFalse(ccStore.persistNow())
            assertNotNull(ccStore.lastPersistError.value)
            val beforeImport = ccStore.state.value
            val importRes = ccStore.importProfilesJsonDetailed(
                """{"profiles":[{"id":"p_fail","name":"Fail","kind":"openai","baseUrl":"https://ok.test/v1","apiKey":"sk-1","chatModel":"gpt-5.4"}]}""",
            )
            assertFalse(importRes.ok)
            assertEquals(beforeImport, ccStore.state.value)
        } finally {
            File(ccStoreFile, "blocker").delete()
            ccStoreFile.delete()
        }
        assertTrue(ccStore.persistNow())
        assertNull(ccStore.lastPersistError.value)
    }

    @Test
    fun activePromptPresetInjectsSwapsAndDisablesCleanlyThroughSolMeshClient() {
        val dir = tempFolder.newFolder("r2_p1_12_prompt_wiring")
        val extras = SolCcSwitchExtrasStore(dir)
        val mesh = SolMeshClient(
            routerBaseUrl = "",
            deepseekBaseUrl = "",
            worldDirectUrl = "",
            worldPublicUrl = "",
            systemPromptDecorator = { base -> extras.applyActivePrompt(base) },
        )

        val baseSys = "You are Sol Next."
        val baseMessages = listOf(
            SolMeshClient.ChatMessage("system", baseSys),
            SolMeshClient.ChatMessage("user", "Hello"),
        )
        val noSysMessages = listOf(SolMeshClient.ChatMessage("user", "Hello"))

        // Inactive: base prompt & messages pass through untouched.
        assertEquals(baseSys, extras.applyActivePrompt(baseSys))
        assertEquals(baseSys, extras.prependActivePrompt(baseSys))
        assertEquals(baseMessages, mesh.applyActiveSystemPrompt(baseMessages))
        assertEquals(noSysMessages, mesh.applyActiveSystemPrompt(noSysMessages))

        // Activate preset 1: injected ahead of base system prompt (and prepended when no system message exists).
        val p1 = requireNotNull(extras.activatePrompt("prompt_strict_reviewer"))
        val expected1 = "${p1.content}\n\n$baseSys"
        assertEquals(expected1, extras.applyActivePrompt(baseSys))
        assertEquals(expected1, extras.prependActivePrompt(baseSys))
        assertEquals(expected1, extras.applyActivePrompt(expected1)) // idempotent
        assertEquals(p1.content, extras.applyActivePrompt("   "))

        val decorated1 = mesh.applyActiveSystemPrompt(baseMessages)
        assertEquals(2, decorated1.size)
        assertEquals(expected1, decorated1[0].content)
        val prepended1 = mesh.applyActiveSystemPrompt(noSysMessages)
        assertEquals(2, prepended1.size)
        assertEquals("system", prepended1[0].role)
        assertEquals(p1.content, prepended1[0].content)

        // Swap to preset 2: replaces preset 1 cleanly.
        val p2 = requireNotNull(extras.activatePrompt("prompt_concise_mobile"))
        val decorated2 = mesh.applyActiveSystemPrompt(baseMessages)
        assertEquals("${p2.content}\n\n$baseSys", decorated2[0].content)
        assertFalse(decorated2[0].content.contains(p1.content))

        // Deactivate: stops injecting completely.
        val (deactOk, deactEntry) = extras.setActivePromptChecked(null)
        assertTrue(deactOk)
        assertNull(deactEntry)
        assertEquals(baseSys, extras.applyActivePrompt(baseSys))
        assertEquals(baseMessages, mesh.applyActiveSystemPrompt(baseMessages))
        assertEquals(noSysMessages, mesh.applyActiveSystemPrompt(noSysMessages))
    }

    @Test
    fun concurrentSolTomlFileLockPreservesDesktopLocaleAndManagedMcpBlock() {
        val dir = tempFolder.newFolder("r2_p2_01_toml_lock")
        val codexHome = tempFolder.newFolder("r2_p2_01_codex_home")
        val configToml = File(codexHome, "config.toml")
        configToml.writeText(
            """
            [desktop]
            localeOverride = "zh-CN"

            [mcp_servers.sol_bridge]
            url = "http://127.0.0.1:34567/mcp"
            required = true
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )

        val store = SolCcSwitchExtrasStore(dir)
        requireNotNull(store.installMcpTemplate("fetch", enabled = true))
        val iterations = 40
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(2)
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until iterations) {
                        val locale = if (i % 2 == 0) "en-US" else "zh-CN"
                        SolTomlFileLock.withLock(configToml) {
                            val current = configToml.readText(Charsets.UTF_8)
                            val updated = current.replace(
                                Regex("""localeOverride = "[^"]+""""),
                                """localeOverride = "$locale"""",
                            )
                            configToml.writeText(updated, Charsets.UTF_8)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until iterations) {
                        val enabled = i % 2 == 0 || i == iterations - 1
                        store.toggleMcpServer("fetch", enabled = enabled)
                        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(15, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertNull("Concurrent TOML lock stress failed: ${failure.get()}", failure.get())
        val finalToml = configToml.readText(Charsets.UTF_8)
        SolCcSwitchExtrasStore.validateMergedMcpToml(finalToml)
        assertTrue(finalToml.contains("[desktop]"))
        assertEquals("zh-CN", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codexHome))
        assertTrue(finalToml.contains("[mcp_servers.sol_bridge]"))
        assertTrue(finalToml.contains("[mcp_servers.fetch]"))
    }

    @Test
    fun clearModuleSlotClearsOnlyAssignedProfileWithoutWipingSingleAutoModelOverride() {
        val dir = tempFolder.newFolder("r2_p2_02_targeted_clear")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        // Configure Profile A with a custom visionModel override.
        val profA = store.upsertProfile(
            id = "prof_a",
            name = "Profile A",
            kind = "openai",
            category = "all",
            baseUrl = "https://a.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-a",
            chatModel = "gpt-5.4",
            visionModel = "gpt-4o-vision",
            activateFor = "chat",
        )
        assertEquals("gpt-4o-vision", store.state.value.profiles.first { it.id == profA.id }.visionModel)

        // User explicitly assigns incomplete/unconfigured preset B to Vision with a model override.
        assertNotNull(store.assignModuleSlot("vision", "preset_gemini", "gemini-2.5-pro-vision"))
        assertEquals("preset_gemini", store.state.value.activeVisionProfileId)
        assertEquals("gemini-2.5-pro-vision", store.state.value.profiles.first { it.id == "preset_gemini" }.visionModel)
        // Because preset_gemini is still unconfigured, Profile A is still singleAutoProfile.
        assertEquals(profA.id, store.singleAutoProfile()?.id)

        // Clearing Vision must clear ONLY preset_gemini (prevId), leaving Profile A's visionModel untouched!
        assertTrue(store.clearModuleSlot("vision"))
        assertEquals("", store.state.value.activeVisionProfileId)
        assertEquals("", store.state.value.profiles.first { it.id == "preset_gemini" }.visionModel)
        assertEquals("gpt-4o-vision", store.state.value.profiles.first { it.id == profA.id }.visionModel)
        assertEquals("gpt-4o-vision", store.explicitModuleProfile("vision")?.visionModel)
    }

    // ── 5. Round-3 Hardening & Regression Tests (R3-P0 / R3-P1 / R3-P2) ─────────────────────

    @Test
    fun multilineBasicAndLiteralStringsContainingMarkersArePreservedVerbatimWithCrlf() {
        val dir = tempFolder.newFolder("r3_p0_01_multiline_markers")
        val codexHome = tempFolder.newFolder("r3_p0_01_codex_home")
        val store = SolCcSwitchExtrasStore(dir)
        requireNotNull(store.installMcpTemplate("fetch", enabled = true))

        val fixtureLf = """
            note = ${"\"\"\""}
            # >>> ccswitch-managed-mcp-start >>>
            important
            # <<< ccswitch-managed-mcp-end <<<
            ${"\"\"\""}

            lit = '''
            # >>> ccswitch-managed-mcp-start >>>
            C:\literal\path\
            # <<< ccswitch-managed-mcp-end <<<
            '''

            escaped = ${"\"\"\""}
            prefix \"\"\"
            # >>> ccswitch-managed-mcp-start >>>
            still inside string
            ${"\"\"\""}
        """.trimIndent() + "\n"

        val configToml = File(codexHome, "config.toml")
        configToml.writeText(fixtureLf, Charsets.UTF_8)

        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        val syncedLf = configToml.readText(Charsets.UTF_8)
        SolCcSwitchExtrasStore.validateMergedMcpToml(syncedLf)
        assertTrue("Exact multiline fixtures must be preserved verbatim", syncedLf.startsWith(fixtureLf.trimEnd()))
        assertTrue(syncedLf.contains("[mcp_servers.fetch]"))

        // Disabling removes ONLY the real managed block and restores the fixture byte-for-byte.
        assertNotNull(store.toggleMcpServer("fetch", enabled = false))
        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        assertEquals(fixtureLf, configToml.readText(Charsets.UTF_8))

        // CRLF line endings must be preserved verbatim byte-for-byte as well.
        val fixtureCrlf = fixtureLf.replace("\n", "\r\n")
        configToml.writeText(fixtureCrlf, Charsets.UTF_8)
        assertNotNull(store.toggleMcpServer("fetch", enabled = true))
        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        val syncedCrlf = configToml.readText(Charsets.UTF_8)
        assertTrue(syncedCrlf.startsWith(fixtureCrlf.trimEnd()))
        assertTrue("Managed block must adopt CRLF line endings", syncedCrlf.contains("[mcp_servers.fetch]\r\n"))

        assertNotNull(store.toggleMcpServer("fetch", enabled = false))
        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        assertEquals(fixtureCrlf, configToml.readText(Charsets.UTF_8))
    }

    @Test
    fun rootInlineMcpServersTableRefusesSyncWithoutModifyingConfigToml() {
        val dir = tempFolder.newFolder("r3_p1_07_sealed_inline")
        val codexHome = tempFolder.newFolder("r3_p1_07_codex_home")
        val store = SolCcSwitchExtrasStore(dir)
        requireNotNull(store.installMcpTemplate("fetch", enabled = true))

        val inlineToml = """
            mcp_servers = { demo = { command = "demo" } }

            [desktop]
            localeOverride = "zh-CN"
        """.trimIndent() + "\n"
        val configToml = File(codexHome, "config.toml").apply { writeText(inlineToml, Charsets.UTF_8) }

        assertFalse(
            "Sync must refuse extending sealed root inline table mcp_servers",
            store.syncEnabledMcpToCodexToml(codexHome),
        )
        assertEquals("config.toml must remain untouched on refused sync", inlineToml, configToml.readText(Charsets.UTF_8))

        // Direct validator also rejects extending any sealed inline table.
        val invalidExtension = inlineToml + "\n[mcp_servers.new]\ncommand = \"new\"\n"
        val ex = runCatching { SolCcSwitchExtrasStore.validateMergedMcpToml(invalidExtension) }.exceptionOrNull()
        assertNotNull("Expected IllegalStateException extending inline table", ex)
        assertTrue(ex!!.message.orEmpty().contains("Cannot extend inline table"))
    }

    @Test
    fun arrayOfTablesRepeatedElementSubtablesValidateCleanlyWhileSameElementDuplicatesFail() {
        val dir = tempFolder.newFolder("r3_p2_07_array_ancestry")
        val codexHome = tempFolder.newFolder("r3_p2_07_codex_home")
        val store = SolCcSwitchExtrasStore(dir)
        requireNotNull(store.installMcpTemplate("fetch", enabled = true))

        val arraySubtablesToml = """
            [[items]]
            [items.meta]
            x = 1

            [[items]]
            [items.meta]
            x = 2
        """.trimIndent() + "\n"
        SolCcSwitchExtrasStore.validateMergedMcpToml(arraySubtablesToml)

        val configToml = File(codexHome, "config.toml").apply { writeText(arraySubtablesToml, Charsets.UTF_8) }
        assertTrue(store.syncEnabledMcpToCodexToml(codexHome))
        val synced = configToml.readText(Charsets.UTF_8)
        SolCcSwitchExtrasStore.validateMergedMcpToml(synced)
        assertTrue(synced.contains("[mcp_servers.fetch]"))
        assertTrue(synced.contains("x = 2"))

        // Duplicate subtable within the SAME [[items]] element MUST still fail.
        val dupSameElement = """
            [[items]]
            [items.meta]
            x = 1
            [items.meta]
            x = 2
        """.trimIndent()
        assertTrue(runCatching { SolCcSwitchExtrasStore.validateMergedMcpToml(dupSameElement) }.isFailure)
    }

    @Test
    fun loadFailedBlocksMcpTomlSyncAndResetCorruptedStorageCheckedProtectsRecoveredStore() {
        // 1) Extras store: loadFailed blocks syncEnabledMcpToCodexToml without touching config.toml.
        val extrasDir = tempFolder.newFolder("r3_p1_03_04_extras")
        val codexHome = tempFolder.newFolder("r3_p1_03_04_codex")
        val existingToml = """
            # >>> ccswitch-managed-mcp-start >>>
            [mcp_servers.keep_me]
            command = "keep"
            # <<< ccswitch-managed-mcp-end <<<
        """.trimIndent() + "\n"
        val configToml = File(codexHome, "config.toml").apply { writeText(existingToml, Charsets.UTF_8) }

        // Create a valid encrypted store first, back up its bytes, then corrupt it on disk.
        val seedStore = SolCcSwitchExtrasStore(extrasDir)
        requireNotNull(seedStore.installMcpTemplate("fetch", enabled = true))
        val extrasFile = File(File(extrasDir, "config"), "ccswitch_extras_v1.json")
        val validEncryptedBytes = extrasFile.readBytes()
        extrasFile.writeText("ENC1:corrupted-payload!!!", Charsets.UTF_8)

        val corruptExtras = SolCcSwitchExtrasStore(extrasDir)
        assertTrue(corruptExtras.isStorageLoadFailed())
        val genAtFail = corruptExtras.storageLoadGeneration.value
        assertTrue(genAtFail >= 1L)

        // R3-P1-03: sync refused under loadFailed without modifying config.toml.
        assertFalse(corruptExtras.syncEnabledMcpToCodexToml(codexHome))
        assertEquals(existingToml, configToml.readText(Charsets.UTF_8))
        assertEquals("Storage unavailable; recover or reset before syncing", corruptExtras.lastPersistError.value)

        // R3-P1-04: stale expectedGeneration is rejected.
        assertFalse(corruptExtras.resetCorruptedStorageChecked(expectedGeneration = genAtFail + 99L))
        assertTrue(corruptExtras.isStorageLoadFailed())

        // Simulate concurrent recovery via retryLoadFromDisk -> resetCorruptedStorageChecked MUST return false & NOT wipe!
        extrasFile.writeBytes(validEncryptedBytes)
        assertTrue(corruptExtras.retryLoadFromDisk())
        assertFalse(corruptExtras.isStorageLoadFailed())
        assertTrue(corruptExtras.storageLoadGeneration.value > genAtFail)
        assertFalse(corruptExtras.resetCorruptedStorageChecked(expectedGeneration = genAtFail))
        assertFalse(corruptExtras.resetCorruptedStorageChecked())
        assertEquals(1, corruptExtras.listMcpServers().size)

        // When actually corrupted, resetCorruptedStorageChecked creates .corrupt.<ts>.bak and persists fresh state.
        extrasFile.writeText("ENC1:corrupted-again!!!", Charsets.UTF_8)
        val corruptExtras2 = SolCcSwitchExtrasStore(extrasDir)
        val gen2 = corruptExtras2.storageLoadGeneration.value
        assertTrue(corruptExtras2.resetCorruptedStorageChecked(expectedGeneration = gen2))
        assertFalse(corruptExtras2.isStorageLoadFailed())
        val backups = extrasFile.parentFile?.listFiles()?.filter { it.name.startsWith("ccswitch_extras_v1.json.corrupt.") && it.name.endsWith(".bak") }.orEmpty()
        assertTrue("Expected corrupt backup file", backups.isNotEmpty())

        // 2) SolCcSwitchStore: same recovery protection and corrupt backup behavior.
        val ccDir = tempFolder.newFolder("r3_p1_04_cc")
        val seedCc = SolCcSwitchStore(ccDir, SolSettingsStore(InMemoryPrefs()))
        seedCc.upsertProfile(
            id = "saved_ok",
            name = "Saved OK",
            kind = "openai",
            category = "all",
            baseUrl = "https://saved.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-saved",
            chatModel = "gpt-5.4",
            activateFor = "chat",
        )
        val ccFile = File(File(ccDir, "config"), "ccswitch_v1.enc")
        val validCcBytes = ccFile.readBytes()
        ccFile.writeText("not-valid-encrypted-ccswitch", Charsets.UTF_8)

        val corruptCc = SolCcSwitchStore(ccDir, SolSettingsStore(InMemoryPrefs()))
        assertTrue(corruptCc.isStorageLoadFailed())
        val ccGenFail = corruptCc.storageLoadGeneration.value
        // Ordinary mutators blocked while loadFailed == true.
        assertFalse(corruptCc.deleteProfile("saved_ok"))
        assertNull(corruptCc.activateProfile("preset_openai"))
        assertFalse(corruptCc.importDeepLinkDetailed("ccswitch://v1/import?name=X&endpoint=https%3A%2F%2Fx.test%2Fv1&apiKey=sk-1").ok)

        // Recover via retryLoadFromDisk -> resetCorruptedStorageChecked refuses to wipe!
        ccFile.writeBytes(validCcBytes)
        assertTrue(corruptCc.retryLoadFromDisk())
        assertFalse(corruptCc.isStorageLoadFailed())
        assertFalse(corruptCc.resetCorruptedStorageChecked(expectedGeneration = ccGenFail))
        assertFalse(corruptCc.resetCorruptedStorageChecked())
        assertTrue(corruptCc.state.value.profiles.any { it.id == "saved_ok" })
    }

    @Test
    fun createAndUpdateMcpServerAvoidCjkCollisionsPreserveArgsAndSerializeHttpHeaders() {
        val dir = tempFolder.newFolder("r3_p1_05_06_p2_05_06")
        val codexHome = tempFolder.newFolder("r3_p1_05_06_codex")
        val store = SolCcSwitchExtrasStore(dir)

        // R3-P1-05: Blank IDs with CJK names create 2 distinct non-colliding servers.
        val firstRes = store.createMcpServer(
            McpServerEntry(
                id = "",
                name = "搜索",
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "npx",
                args = listOf("--value", "  padded  ", "", "next"),
                env = mapOf("API_SECRET" to "sec_1", "CUSTOM_TOKEN_NAME" to "tok_1", "LOG_LEVEL" to "info"),
                enabled = true,
            ),
        )
        assertTrue(firstRes.isSuccess)
        val secondRes = store.createMcpServer(
            McpServerEntry(
                id = "",
                name = "日历",
                transport = SolCcSwitchExtrasStore.TRANSPORT_HTTP,
                url = "https://calendar.mcp.test/mcp",
                headers = mapOf(
                    "Authorization" to "Bearer secret-jwt-token",
                    "X-Api-Key" to "x-secret-api-key",
                    "Cookie" to "sid=super-secret-cookie",
                    "Content-Type" to "application/json",
                ),
                enabled = true,
            ),
        )
        assertTrue(secondRes.isSuccess)
        val first = firstRes.getOrThrow()
        val second = secondRes.getOrThrow()
        assertNotEquals("CJK blank-ID entries must never collide", first.id, second.id)
        assertEquals(2, store.listMcpServers().size)

        // Explicit duplicate normalized ID rejected by createMcpServer.
        val dupCreate = store.createMcpServer(
            McpServerEntry(id = first.id.uppercase(), name = "Dup", command = "echo"),
        )
        assertTrue(dupCreate.isFailure)
        assertTrue(dupCreate.exceptionOrNull() is IllegalArgumentException)

        // updateMcpServer keeps originalId immutable even if entry.id differs.
        val updatedRes = store.updateMcpServer(
            originalId = first.id,
            entry = first.copy(id = second.id, name = "搜索升级版"),
        )
        assertTrue(updatedRes.isSuccess)
        assertEquals(first.id, updatedRes.getOrThrow().id)
        assertEquals("搜索升级版", store.listMcpServers().first { it.id == first.id }.name)
        assertEquals("日历", store.listMcpServers().first { it.id == second.id }.name)

        // Legacy HTTP entry storing header in env when headers is empty -> also serialized to http_headers.
        val legacyHttp = store.createMcpServer(
            McpServerEntry(
                id = "legacy_sse",
                name = "Legacy SSE",
                transport = SolCcSwitchExtrasStore.TRANSPORT_SSE,
                url = "https://legacy.mcp.test/sse",
                env = mapOf("Proxy-Authorization" to "Basic legacy-cred"),
                enabled = true,
            ),
        ).getOrThrow()

        // R3-P2-05: Exact args preserved across storage reload, JSON export/import, and TOML.
        val expectedArgs = listOf("--value", "  padded  ", "", "next")
        assertEquals(expectedArgs, store.listMcpServers().first { it.id == first.id }.args)
        val reloaded = SolCcSwitchExtrasStore(dir)
        assertEquals(expectedArgs, reloaded.listMcpServers().first { it.id == first.id }.args)

        // R3-P1-06: Export redacts ALL non-allowlisted env AND headers (Authorization, X-Api-Key, Cookie, Proxy-Authorization, etc.).
        val exported = reloaded.exportExtrasJson()
        assertFalse(exported.contains("Bearer secret-jwt-token"))
        assertFalse(exported.contains("x-secret-api-key"))
        assertFalse(exported.contains("sid=super-secret-cookie"))
        assertFalse(exported.contains("Basic legacy-cred"))
        assertFalse(exported.contains("sec_1"))
        assertFalse(exported.contains("tok_1"))
        assertTrue("Safe allowlist header Content-Type preserved", exported.contains("application/json"))
        assertTrue("Safe allowlist env LOG_LEVEL preserved", exported.contains("info"))

        // Re-importing over same store preserves secrets when value is <REDACTED> AND preserves exact args.
        val reimportSame = reloaded.importExtrasJsonDetailed(exported)
        assertTrue(reimportSame.ok)
        assertEquals(3, reimportSame.importedMcpCount)
        assertEquals(0, reimportSame.failedCount)
        assertEquals(expectedArgs, reloaded.listMcpServers().first { it.id == first.id }.args)
        assertEquals("Bearer secret-jwt-token", reloaded.listMcpServers().first { it.id == second.id }.headers["Authorization"])
        assertEquals("Basic legacy-cred", reloaded.listMcpServers().first { it.id == legacyHttp.id }.env["Proxy-Authorization"])

        // Importing into a fresh store restores blank secrets (never literal "<REDACTED>") and preserves exact args.
        val freshStore = SolCcSwitchExtrasStore(tempFolder.newFolder("r3_p1_06_fresh"))
        val freshImport = freshStore.importExtrasJsonDetailed(exported)
        assertTrue(freshImport.ok)
        assertEquals(expectedArgs, freshStore.listMcpServers().first { it.id == first.id }.args)
        assertEquals("", freshStore.listMcpServers().first { it.id == second.id }.headers["Authorization"])
        assertEquals("application/json", freshStore.listMcpServers().first { it.id == second.id }.headers["Content-Type"])

        // R3-P2-02: Duplicate normalized MCP IDs in same import batch rejected atomically.
        val dupBatch = """
            {
              "mcpServers": [
                {"id": "my-tool", "name": "One", "command": "a"},
                {"id": "MY-TOOL", "name": "Two", "command": "b"}
              ]
            }
        """.trimIndent()
        val dupRes = freshStore.importExtrasJsonDetailed(dupBatch)
        assertFalse(dupRes.ok)
        assertEquals(0, dupRes.importedMcpCount)
        assertEquals(1, dupRes.failedCount)
        assertTrue(freshStore.listMcpServers().none { it.id == "my-tool" })

        // R3-P2-06: TOML serializes STDIO env as .env, HTTP/SSE headers as .http_headers (NOT .env), and exact args!
        assertTrue(reloaded.syncEnabledMcpToCodexToml(codexHome))
        val toml = File(codexHome, "config.toml").readText(Charsets.UTF_8)
        SolCcSwitchExtrasStore.validateMergedMcpToml(toml)
        assertTrue(toml.contains("""args = ["--value", "  padded  ", "", "next"]"""))
        assertTrue(toml.contains("[mcp_servers.${first.id}.env]"))
        assertTrue(toml.contains("[mcp_servers.${second.id}.http_headers]"))
        assertFalse("HTTP entry must NOT emit .env table", toml.contains("[mcp_servers.${second.id}.env]"))
        assertTrue(toml.contains("Authorization = \"Bearer secret-jwt-token\""))
        assertTrue(toml.contains("[mcp_servers.${legacyHttp.id}.http_headers]"))
        assertFalse("Legacy SSE entry must NOT emit .env table", toml.contains("[mcp_servers.${legacyHttp.id}.env]"))
        assertTrue(toml.contains("Proxy-Authorization = \"Basic legacy-cred\""))
    }

    @Test
    fun modifiedUnconfiguredBundledPresetIsPreservedInExportAndMultiProfileImportSurvivesRestart() {
        val dir = tempFolder.newFolder("r3_p1_09_10")
        val prefs = InMemoryPrefs()
        val settings = SolSettingsStore(prefs)
        val store = SolCcSwitchStore(dir, settings)

        // Configure 2 profiles (multi-profile, so singleAutoProfile() == null).
        store.upsertProfile(
            id = "prof_a",
            name = "Alpha",
            kind = "openai",
            category = "all",
            baseUrl = "https://a.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-a",
            chatModel = "gpt-4o",
            activateFor = "chat",
        )
        store.upsertProfile(
            id = "prof_b",
            name = "Beta",
            kind = "anthropic",
            category = "all",
            baseUrl = "https://b.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-b",
            chatModel = "claude-sonnet-4-6",
            activateFor = "",
        )
        assertNull(store.singleAutoProfile())
        assertEquals("gpt-4o", settings.customModelId.value)

        // R3-P1-09: Modify unconfigured bundled presets (custom visionModel AND explicit slot binding alone).
        assertNotNull(store.assignModuleSlot("vision", "preset_gemini", "gemini-2.5-pro-vision"))
        assertNotNull(store.assignModuleSlot("agent", "preset_anthropic", null))
        // Also edit another unconfigured bundled preset's visionModel without binding a slot.
        store.upsertProfile(
            id = "preset_qwen",
            name = "通义千问 / 万相",
            kind = "qwen",
            category = "all",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "",
            chatModel = "qwen-plus",
            visionModel = "qwen-vl-max",
            activateFor = "",
        )

        val exported = store.exportRedactedJson()
        val exportedObj = Json.parseToJsonElement(exported).jsonObject
        val exportedIds = exportedObj["profiles"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet()
        assertTrue("Modified bound preset_gemini must be exported", "preset_gemini" in exportedIds)
        assertTrue("Slot-bound unconfigured preset_anthropic must be exported", "preset_anthropic" in exportedIds)
        assertTrue("Modified visionModel preset_qwen must be exported", "preset_qwen" in exportedIds)
        assertFalse("Untouched preset_deepseek must stay excluded", "preset_deepseek" in exportedIds)
        assertEquals("preset_gemini", exportedObj["activeVisionProfileId"]!!.jsonPrimitive.content)
        assertEquals("preset_anthropic", exportedObj["activeAgentProfileId"]!!.jsonPrimitive.content)

        // R3-P1-10: Multi-profile import updates active prof_a's chatModel -> settings synced immediately AND survives restart!
        val updatedBackup = """
            {
              "activeChatProfileId": "prof_a",
              "profiles": [
                {
                  "id": "prof_a",
                  "name": "Alpha",
                  "kind": "openai",
                  "category": "all",
                  "baseUrl": "https://a.test/v1",
                  "chatModel": "gpt-5.4",
                  "status": "ok"
                },
                {
                  "id": "prof_b",
                  "name": "Beta",
                  "kind": "anthropic",
                  "category": "all",
                  "baseUrl": "https://b.test/v1",
                  "chatModel": "claude-opus-4-6",
                  "status": "ok"
                }
              ]
            }
        """.trimIndent()
        val importRes = store.importProfilesJsonDetailed(updatedBackup)
        assertTrue(importRes.ok)
        assertEquals(2, importRes.importedCount)
        assertEquals(0, importRes.abortedCount)
        assertEquals("gpt-5.4", settings.customModelId.value)

        // Restart store with same settings: active model MUST stay gpt-5.4!
        val restarted = SolCcSwitchStore(dir, SolSettingsStore(prefs))
        assertEquals("prof_a", restarted.state.value.activeChatProfileId)
        assertEquals("gpt-5.4", restarted.activeChatProfile()?.chatModel)

        // Even if settings somehow held a stale mirror model from before crash, startup must NOT revert to stale model!
        val stalePrefs = InMemoryPrefs()
        val staleSettings = SolSettingsStore(stalePrefs).apply {
            saveCustomModelConfigAtomic(
                baseUrl = "https://a.test/v1",
                modelId = "gpt-4o-stale",
                apiKey = "sk-a",
                protocol = SolProviderGateway.PROTO_AUTO,
                explicitActiveProfileId = SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID,
            )
        }
        val restartedWithStaleMirror = SolCcSwitchStore(dir, staleSettings)
        assertEquals("prof_a", restartedWithStaleMirror.state.value.activeChatProfileId)
        assertEquals("gpt-5.4", restartedWithStaleMirror.activeChatProfile()?.chatModel)
    }

    @Test
    fun clearModuleSlotDoubleTapAndImportDeepLinkDetailedAndAbortedCountWorkCorrectly() {
        val dir = tempFolder.newFolder("r3_p1_16_p2_01_02")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)

        // R3-P2-01: clearModuleSlot called twice must NOT clear singleAuto's override on the 2nd call!
        val profA = store.upsertProfile(
            id = "prof_a",
            name = "Solo A",
            kind = "openai",
            category = "all",
            baseUrl = "https://a.test/v1",
            protocol = SolProviderGateway.PROTO_AUTO,
            apiKey = "sk-a",
            chatModel = "gpt-5.4",
            visionModel = "gpt-4o-vision",
            activateFor = "chat",
        )
        assertNotNull(store.assignModuleSlot("vision", "preset_gemini", "gemini-2.5-pro-vision"))
        // Wrong expectedPrevId returns false without mutating anything.
        assertFalse(store.clearModuleSlot("vision", expectedPrevId = profA.id))
        assertEquals("preset_gemini", store.state.value.activeVisionProfileId)
        // First clear succeeds and clears only preset_gemini.
        assertTrue(store.clearModuleSlot("vision", expectedPrevId = "preset_gemini"))
        assertEquals("", store.state.value.activeVisionProfileId)
        assertEquals("gpt-4o-vision", store.state.value.profiles.first { it.id == profA.id }.visionModel)
        // Second clear (double-tap when already blank) returns false and preserves profA.visionModel!
        assertFalse(store.clearModuleSlot("vision"))
        assertEquals("gpt-4o-vision", store.state.value.profiles.first { it.id == profA.id }.visionModel)

        // R3-P1-16: importDeepLinkDetailed returns the exact committed profileId.
        val link = "ccswitch://v1/import?name=Exact%20DeepLink&endpoint=https%3A%2F%2Fdeep.test%2Fv1&model=gpt-5.4&protocol=openai&apiKey=sk-deep"
        val deepRes = store.importDeepLinkDetailed(link)
        assertTrue(deepRes.ok)
        assertNotNull(deepRes.profileId)
        val committed = store.state.value.profiles.firstOrNull { it.id == deepRes.profileId }
        assertNotNull(committed)
        assertEquals("Exact DeepLink", committed!!.name)
        assertEquals("https://deep.test/v1", committed.baseUrl)

        val badDeepRes = store.importDeepLinkDetailed("ccswitch://v1/import?endpoint=http%3A%2F%2Finsecure.test%2Fv1")
        assertFalse(badDeepRes.ok)
        assertNull(badDeepRes.profileId)

        // R3-P2-02: ImportResult.abortedCount counts valid rows aborted when a batch fails validation.
        val mixedBatch = """
            {
              "profiles": [
                {"id": "v1", "name": "Valid 1", "kind": "openai", "baseUrl": "https://v1.test/v1", "apiKey": "sk-1", "chatModel": "gpt-5.4"},
                {"id": "v2", "name": "Valid 2", "kind": "openai", "baseUrl": "https://v2.test/v1", "apiKey": "sk-2", "chatModel": "gpt-5.4"},
                {"id": "bad", "name": "Bad", "baseUrl": ""}
              ]
            }
        """.trimIndent()
        val batchRes = store.importProfilesJsonDetailed(mixedBatch)
        assertFalse(batchRes.ok)
        assertEquals(0, batchRes.importedCount)
        assertEquals(1, batchRes.failedCount)
        assertEquals(2, batchRes.abortedCount)

        // R3-P1-02: Synchronous persistence failure leaves _state unchanged and reports lastPersistError immediately.
        val ccFile = File(File(dir, "config"), "ccswitch_v1.enc")
        assertTrue(ccFile.delete())
        assertTrue(ccFile.mkdirs())
        File(ccFile, "blocker").writeText("block")
        try {
            val beforeFail = store.state.value
            assertNull(store.cloneProfile(profA.id))
            assertNotNull(store.lastPersistError.value)
            assertEquals(beforeFail, store.state.value)
            assertFalse(store.deleteProfile(profA.id))
            assertEquals(beforeFail, store.state.value)
            assertFalse(store.importDeepLinkDetailed(link).ok)
            assertEquals(beforeFail, store.state.value)
        } finally {
            File(ccFile, "blocker").delete()
            ccFile.delete()
        }
        assertTrue(store.persistNow())
        assertNull(store.lastPersistError.value)
    }

    @Test
    fun solTomlFileLockSupportsCrossProcessLockFileAndSameThreadReentrancy() {
        val dir = tempFolder.newFolder("r3_p1_08_lock")
        val target = File(dir, "config.toml").apply { writeText("model = \"gpt-5.4\"\n") }
        val expectedLockFile = File(dir, ".config.toml.sollock")

        var observedPayload = ""
        val result = SolTomlFileLock.withLock(target) {
            assertTrue("Expected sibling .sollock file to be created", expectedLockFile.isFile)
            observedPayload = expectedLockFile.readText(Charsets.UTF_8)
            // Reentrant call on same thread must not deadlock or delete the outer lockfile.
            SolTomlFileLock.withLock(target) {
                assertTrue("Lockfile must remain present during reentrant call", expectedLockFile.isFile)
                "reentrant-ok"
            }.also {
                assertTrue("Lockfile must remain present after inner reentrant frame returns", expectedLockFile.isFile)
            }
        }
        assertEquals("reentrant-ok", result)
        assertTrue("Lockfile must contain pid=", observedPayload.contains("pid=${SolTomlFileLock.currentPid()}\n"))
        assertTrue("Lockfile must contain ts=", Regex("(?m)^ts=\\d+$").containsMatchIn(observedPayload))
        assertTrue("Lockfile must contain token=", Regex("(?m)^token=[0-9a-f-]{36}$").containsMatchIn(observedPayload))
        assertFalse("Lockfile MUST be cleanly deleted upon release (no leftover file)", expectedLockFile.exists())

        // Stale dead-PID lockfile older than 250ms grace is automatically recovered and cleaned up.
        val deadPid = 99999999L
        assertTrue("Expected synthetic PID to be dead", SolTomlFileLock.isProcessDefinitelyDead(deadPid))
        expectedLockFile.writeText("pid=$deadPid\nts=${System.currentTimeMillis() - 1_000L}\ntoken=dead-token\n", Charsets.UTF_8)
        assertTrue(expectedLockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        val recovered = SolTomlFileLock.withLock(target, timeoutMs = 1_000L) {
            val activeText = expectedLockFile.readText(Charsets.UTF_8)
            assertFalse("Recovered lock must hold a fresh token", activeText.contains("dead-token"))
            "recovered-dead-pid"
        }
        assertEquals("recovered-dead-pid", recovered)
        assertFalse("Lockfile must be deleted after dead-PID recovery release", expectedLockFile.exists())

        // Live-PID lockfile (even when aged 30s >= 15s!) must NEVER be reaped (times out cleanly instead of stealing).
        assertTrue("Current PID must be reported alive", SolTomlFileLock.isProcessAlive(SolTomlFileLock.currentPid()))
        assertFalse("Synthetic dead PID must not be reported alive", SolTomlFileLock.isProcessAlive(deadPid))
        expectedLockFile.writeText("pid=${SolTomlFileLock.currentPid()}\nts=${System.currentTimeMillis() - 30_000L}\ntoken=aged-live-external\n", Charsets.UTF_8)
        assertTrue(expectedLockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val agedLiveLockResult = runCatching {
            SolTomlFileLock.withLock(target, timeoutMs = 150L) { "should-not-steal" }
        }
        assertTrue("Aged 30s lock owned by current alive PID must NEVER be reaped", agedLiveLockResult.isFailure)
        assertTrue("Aged live lockfile must remain untouched", expectedLockFile.isFile)
        assertTrue(expectedLockFile.readText(Charsets.UTF_8).contains("token=aged-live-external"))
        assertTrue(expectedLockFile.delete())

        // Corrupt lockfile younger than 15s (e.g., 1s old) must NOT be reaped prematurely.
        expectedLockFile.writeText("corrupt-no-pid-yet\n", Charsets.UTF_8)
        assertTrue(expectedLockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        val youngCorruptResult = runCatching {
            SolTomlFileLock.withLock(target, timeoutMs = 120L) { "too-early" }
        }
        assertTrue("Young corrupt lockfile (<15s) must not be reaped early", youngCorruptResult.isFailure)
        assertTrue(expectedLockFile.isFile)

        // Corrupt/unparseable lockfile aged >= 15s (30s old) IS reaped cleanly.
        assertTrue(expectedLockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val recoveredCorrupt = SolTomlFileLock.withLock(target, timeoutMs = 1_000L) {
            "recovered-corrupt-aged"
        }
        assertEquals("recovered-corrupt-aged", recoveredCorrupt)
        assertFalse("Lockfile must be deleted after corrupt recovery release", expectedLockFile.exists())

        // Empty lockfile aged >= 15s (30s old) IS also reaped cleanly.
        expectedLockFile.writeText("", Charsets.UTF_8)
        assertTrue(expectedLockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val recoveredEmpty = SolTomlFileLock.withLock(target, timeoutMs = 1_000L) {
            "recovered-empty-aged"
        }
        assertEquals("recovered-empty-aged", recoveredEmpty)
        assertFalse("Lockfile must be deleted after empty recovery release", expectedLockFile.exists())

        // Symlink in place of .sollock must be rejected without following/deleting target.
        val decoy = File(dir, "decoy.txt").apply { writeText("keep-me") }
        val symlinkCreated = runCatching { Files.createSymbolicLink(expectedLockFile.toPath(), decoy.toPath()) }.isSuccess
        if (symlinkCreated) {
            val symResult = runCatching { SolTomlFileLock.withLock(target, timeoutMs = 200L) { "nope" } }
            assertTrue("Symlink lockfile must be rejected", symResult.isFailure)
            assertEquals("keep-me", decoy.readText())
            Files.deleteIfExists(expectedLockFile.toPath())
        }
    }

    @Test
    fun resetCorruptedStorageAbortsAndPreservesOriginalFileWhenBackupCopyFails() {
        // 1) SolCcSwitchExtrasStore: conflicting directory at backup path forces backup copy failure.
        val extrasDir = tempFolder.newFolder("r4_p1_04_extras_backup_fail")
        val extrasConfigDir = File(extrasDir, "config").apply { mkdirs() }
        val extrasFile = File(extrasConfigDir, "ccswitch_extras_v1.json")
        val corruptExtrasPayload = "ENC1:corrupt-keep-original-extras!!!"
        extrasFile.writeText(corruptExtrasPayload, Charsets.UTF_8)

        val extrasStore = SolCcSwitchExtrasStore(extrasDir)
        assertTrue(extrasStore.isStorageLoadFailed())
        val fixedTs = 1700000001234L
        extrasStore.backupTimestampProvider = { fixedTs }
        val blockingExtrasBackupDir = File(extrasConfigDir, "${extrasFile.name}.corrupt.$fixedTs.bak").apply {
            mkdirs()
            File(this, "blocker").writeText("block")
        }
        try {
            assertFalse(
                "Reset MUST abort when backup copy fails",
                extrasStore.resetCorruptedStorageChecked(extrasStore.storageLoadGeneration.value),
            )
            assertTrue("Store must remain in loadFailed state", extrasStore.isStorageLoadFailed())
            assertEquals("Failed to back up corrupted storage before reset", extrasStore.lastPersistError.value)
            assertEquals(corruptExtrasPayload, extrasFile.readText(Charsets.UTF_8))
        } finally {
            File(blockingExtrasBackupDir, "blocker").delete()
            blockingExtrasBackupDir.delete()
        }

        // 2) SolCcSwitchStore: conflicting directory at backup path forces backup copy failure.
        val ccDir = tempFolder.newFolder("r4_p1_04_cc_backup_fail")
        val ccConfigDir = File(ccDir, "config").apply { mkdirs() }
        val ccFile = File(ccConfigDir, "ccswitch_v1.enc")
        val corruptCcPayload = "not-valid-encrypted-ccswitch-keep-me"
        ccFile.writeText(corruptCcPayload, Charsets.UTF_8)

        val ccStore = SolCcSwitchStore(ccDir, SolSettingsStore(InMemoryPrefs()))
        assertTrue(ccStore.isStorageLoadFailed())
        ccStore.backupTimestampProvider = { fixedTs }
        val blockingCcBackupDir = File(ccConfigDir, "${ccFile.name}.corrupt.$fixedTs.bak").apply {
            mkdirs()
            File(this, "blocker").writeText("block")
        }
        try {
            assertFalse(
                "CC-Switch reset MUST abort when backup copy fails",
                ccStore.resetCorruptedStorageChecked(ccStore.storageLoadGeneration.value),
            )
            assertTrue("CC-Switch store must remain in loadFailed state", ccStore.isStorageLoadFailed())
            assertEquals("Failed to back up corrupted storage before reset", ccStore.lastPersistError.value)
            assertEquals(corruptCcPayload, ccFile.readText(Charsets.UTF_8))
        } finally {
            File(blockingCcBackupDir, "blocker").delete()
            blockingCcBackupDir.delete()
        }

        // Once backup target is unblocked, reset succeeds cleanly and writes a verified backup.
        assertTrue(ccStore.resetCorruptedStorageChecked(ccStore.storageLoadGeneration.value))
        assertFalse(ccStore.isStorageLoadFailed())
        val verifiedBackup = File(ccConfigDir, "${ccFile.name}.corrupt.$fixedTs.bak")
        assertTrue(verifiedBackup.isFile)
        assertEquals(corruptCcPayload, verifiedBackup.readText(Charsets.UTF_8))
    }

    @Test
    fun legacyNonNormalizedMcpIdBlocksNormalizedDuplicateAndAllocatesUniqueBlankId() {
        val dir = tempFolder.newFolder("r4_p1_05_legacy_mcp_id")
        val configDir = File(dir, "config").apply { mkdirs() }
        val storeFile = File(configDir, "ccswitch_extras_v1.json")
        // Seed legacy plaintext JSON containing a non-normalized MCP ID "My-Server!".
        storeFile.writeText(
            """
            {
              "mcpServers": [
                {
                  "id": "My-Server!",
                  "name": "Legacy My Server",
                  "transport": "stdio",
                  "command": "legacy-bin",
                  "enabled": true
                }
              ],
              "prompts": [],
              "activePromptId": ""
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val store = SolCcSwitchExtrasStore(dir)
        assertEquals(listOf("My-Server!"), store.listMcpServers().map { it.id })

        // Explicit ID "my_server" collides with legacy "My-Server!" -> MUST reject as duplicate!
        val dupUnderscore = store.createMcpServer(
            McpServerEntry(id = "my_server", name = "Duplicate Underscore", command = "echo"),
        )
        assertTrue("Expected duplicate rejection for my_server", dupUnderscore.isFailure)
        assertTrue(dupUnderscore.exceptionOrNull() is IllegalArgumentException)

        // Explicit ID "MY-SERVER" also collides -> MUST reject as duplicate!
        val dupHyphen = store.createMcpServer(
            McpServerEntry(id = "MY-SERVER", name = "Duplicate Hyphen", command = "echo"),
        )
        assertTrue("Expected duplicate rejection for MY-SERVER", dupHyphen.isFailure)
        assertTrue(dupHyphen.exceptionOrNull() is IllegalArgumentException)

        // Blank-ID creation with name "My Server" must NOT collide and MUST allocate "my_server_2"!
        val blankRes = store.createMcpServer(
            McpServerEntry(id = "", name = "My Server", command = "npx", args = listOf("-y", "my-srv")),
        )
        assertTrue("Expected unique allocation for blank ID", blankRes.isSuccess)
        assertEquals("my_server_2", blankRes.getOrThrow().id)
        assertEquals(2, store.listMcpServers().size)

        // Updating legacy entry by its original ID succeeds without overwriting my_server_2.
        val updateLegacy = store.updateMcpServer(
            originalId = "My-Server!",
            entry = McpServerEntry(id = "My-Server!", name = "Updated Legacy", command = "legacy-v2"),
        )
        assertTrue(updateLegacy.isSuccess)
        assertEquals("Updated Legacy", store.listMcpServers().first { it.id == "My-Server!" }.name)
        assertEquals("My Server", store.listMcpServers().first { it.id == "my_server_2" }.name)
    }

    @Test
    fun changingBundledPresetFailoverPriorityPreservesItInRedactedExport() {
        val dir = tempFolder.newFolder("r4_p1_09_priority_export")
        val store = SolCcSwitchStore(dir, SolSettingsStore(InMemoryPrefs()))

        // Before priority change, untouched preset_deepseek is excluded from export.
        val beforeIds = Json.parseToJsonElement(store.exportRedactedJson()).jsonObject["profiles"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
            .toSet()
        assertFalse("Untouched preset_deepseek must be excluded initially", "preset_deepseek" in beforeIds)

        // Move preset_deepseek to priority #1 (changing its failoverPriority from default 3 -> 1).
        assertTrue(store.reorderFailoverPriorities(listOf("preset_deepseek")))
        assertEquals(1, store.state.value.profiles.first { it.id == "preset_deepseek" }.failoverPriority)

        val exported = store.exportRedactedJson()
        val exportedProfiles = Json.parseToJsonElement(exported).jsonObject["profiles"]!!.jsonArray
        val exportedDeepseek = exportedProfiles.firstOrNull {
            it.jsonObject["id"]!!.jsonPrimitive.content == "preset_deepseek"
        }?.jsonObject
        assertNotNull("Bundled preset with modified failoverPriority MUST be preserved in exportRedactedJson", exportedDeepseek)
        assertEquals("1", exportedDeepseek!!["failoverPriority"]!!.jsonPrimitive.content)

        // Importing into a fresh store preserves the customized failoverPriority without falsely activating unconfigured bundled locals/relays.
        val freshStore = SolCcSwitchStore(tempFolder.newFolder("r4_p1_09_fresh"), SolSettingsStore(InMemoryPrefs()))
        val importRes = freshStore.importProfilesJsonDetailed(exported)
        assertTrue("Expected priority-customized export to round-trip cleanly: ${importRes.message}", importRes.ok)
        assertEquals(1, freshStore.state.value.profiles.first { it.id == "preset_deepseek" }.failoverPriority)
        assertEquals("unconfigured", freshStore.state.value.profiles.first { it.id == "local_ollama" }.status)
        assertEquals("unconfigured", freshStore.state.value.profiles.first { it.id == "relay_newapi" }.status)
        assertNull(freshStore.singleAutoProfile())
    }

    @Test
    fun extrasImportResultReportsAccurateAbortedFailedAndSkippedCounts() {
        val dir = tempFolder.newFolder("r4_p2_02_extras_aborted")
        val store = SolCcSwitchExtrasStore(dir)

        // 1) Mixed batch: 1 valid MCP server + 1 duplicate MCP server -> failedCount = 1, abortedCount = 1.
        val dupMixed = """
            {
              "mcpServers": [
                {"id": "valid-one", "name": "Valid One", "command": "npx", "args": ["-y", "one"]},
                {"id": "VALID_ONE", "name": "Dup One", "command": "npx", "args": ["-y", "two"]}
              ]
            }
        """.trimIndent()
        val dupRes = store.importExtrasJsonDetailed(dupMixed)
        assertFalse(dupRes.ok)
        assertEquals(0, dupRes.importedMcpCount)
        assertEquals(0, dupRes.importedPromptCount)
        assertEquals(0, dupRes.skippedCount)
        assertEquals(1, dupRes.failedCount)
        assertEquals(1, dupRes.abortedCount)
        assertTrue(store.listMcpServers().isEmpty())

        // 2) Mixed batch: 1 valid MCP + 1 valid custom prompt + 1 untouched built-in prompt + 1 invalid HTTP MCP (blank url).
        val builtInDefault = SolCcSwitchExtrasStore.PROMPT_DEFAULTS.first()
        val mixedWithInvalid = """
            {
              "mcpServers": [
                {"id": "good_srv", "name": "Good", "command": "uvx", "args": ["tool"]},
                {"id": "bad_http", "name": "Bad HTTP", "transport": "http", "url": ""}
              ],
              "prompts": [
                {
                  "id": "${builtInDefault.id}",
                  "name": "${builtInDefault.name}",
                  "nameEn": "${builtInDefault.nameEn}",
                  "content": "${builtInDefault.content}",
                  "description": "${builtInDefault.description}",
                  "descriptionEn": "${builtInDefault.descriptionEn}",
                  "builtIn": true
                },
                {
                  "id": "custom_ok",
                  "name": "Custom",
                  "content": "Concise answers."
                }
              ]
            }
        """.trimIndent()
        val mixedRes = store.importExtrasJsonDetailed(mixedWithInvalid)
        assertFalse(mixedRes.ok)
        assertEquals(0, mixedRes.importedMcpCount)
        assertEquals(0, mixedRes.importedPromptCount)
        assertEquals(1, mixedRes.skippedCount)
        assertEquals(1, mixedRes.failedCount)
        assertEquals(2, mixedRes.abortedCount)
        assertTrue(store.listMcpServers().isEmpty())
        assertTrue(store.listPrompts().none { it.id == "custom_ok" })

        // 3) Valid batch with 1 custom prompt + 1 untouched built-in prompt counts skippedCount accurately.
        val validWithBuiltIn = """
            {
              "prompts": [
                {
                  "id": "${builtInDefault.id}",
                  "name": "${builtInDefault.name}",
                  "nameEn": "${builtInDefault.nameEn}",
                  "content": "${builtInDefault.content}",
                  "description": "${builtInDefault.description}",
                  "descriptionEn": "${builtInDefault.descriptionEn}",
                  "builtIn": true
                },
                {
                  "id": "custom_ok",
                  "name": "Custom",
                  "content": "Concise answers."
                }
              ]
            }
        """.trimIndent()
        val validRes = store.importExtrasJsonDetailed(validWithBuiltIn)
        assertTrue(validRes.ok)
        assertEquals(0, validRes.importedMcpCount)
        assertEquals(1, validRes.importedPromptCount)
        assertEquals(1, validRes.skippedCount)
        assertEquals(0, validRes.failedCount)
        assertEquals(0, validRes.abortedCount)
    }

    @Test
    fun blankIdMcpServersWithIdentical60CharNamesTerminateWithDistinct48CharIds() {
        val dir = tempFolder.newFolder("r5_p1_b_48char_mcp_id")
        val store = SolCcSwitchExtrasStore(dir)
        val longName = "a".repeat(60)

        val firstRes = store.createMcpServer(
            McpServerEntry(
                id = "",
                name = longName,
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "srv-one"),
            ),
        )
        assertTrue("First 60-char blank-ID creation should succeed", firstRes.isSuccess)
        val secondRes = store.createMcpServer(
            McpServerEntry(
                id = "",
                name = longName,
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "srv-two"),
            ),
        )
        assertTrue("Second 60-char blank-ID creation must terminate immediately", secondRes.isSuccess)
        val thirdRes = store.createMcpServer(
            McpServerEntry(
                id = "",
                name = longName,
                transport = SolCcSwitchExtrasStore.TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "srv-three"),
            ),
        )
        assertTrue("Third 60-char blank-ID creation must also terminate immediately", thirdRes.isSuccess)

        val ids = listOf(firstRes.getOrThrow().id, secondRes.getOrThrow().id, thirdRes.getOrThrow().id)
        assertEquals("All 3 generated IDs must be distinct", 3, ids.toSet().size)
        ids.forEach { id ->
            assertTrue("Generated ID '$id' exceeds 48 chars (${id.length})", id.length <= 48)
        }
        assertEquals(
            "All 3 generated IDs must have distinct normalized collision keys",
            3,
            ids.map { SolCcSwitchExtrasStore.normalizeMcpCollisionKey(it) }.toSet().size,
        )
        assertEquals(3, store.listMcpServers().size)

        // Also test a 60-char name with hyphens/underscores right at the 46-char boundary.
        val hyphenName = "x".repeat(45) + "---" + "y".repeat(12)
        val h1 = store.createMcpServer(McpServerEntry(id = "", name = hyphenName, command = "cmd1")).getOrThrow()
        val h2 = store.createMcpServer(McpServerEntry(id = "", name = hyphenName, command = "cmd2")).getOrThrow()
        assertNotEquals(h1.id, h2.id)
        assertTrue(h1.id.length <= 48)
        assertTrue(h2.id.length <= 48)
        assertNotEquals(
            SolCcSwitchExtrasStore.normalizeMcpCollisionKey(h1.id),
            SolCcSwitchExtrasStore.normalizeMcpCollisionKey(h2.id),
        )
    }

    @Test
    fun promptOnlyAndUnrelatedImportPreserveUntouchedLegacyCollidingMcpEntries() {
        val dir = tempFolder.newFolder("r5_p1_c_preserve_legacy_mcp")
        val configDir = File(dir, "config").apply { mkdirs() }
        val storeFile = File(configDir, "ccswitch_extras_v1.json")
        storeFile.writeText(
            """
            {
              "mcpServers": [
                {
                  "id": "My-Srv",
                  "name": "Legacy Hyphen Server",
                  "transport": "stdio",
                  "command": "legacy-hyphen-bin",
                  "enabled": true
                },
                {
                  "id": "my_srv",
                  "name": "Legacy Underscore Server",
                  "transport": "stdio",
                  "command": "legacy-underscore-bin",
                  "enabled": false
                }
              ],
              "prompts": [],
              "activePromptId": ""
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val store = SolCcSwitchExtrasStore(dir)
        assertEquals(listOf("My-Srv", "my_srv"), store.listMcpServers().map { it.id })

        // Prompt-only import must preserve BOTH pre-existing colliding legacy MCP entries verbatim.
        val promptOnlyImport = """
            {
              "prompts": [
                {
                  "id": "unrelated_prompt",
                  "name": "Unrelated Prompt",
                  "content": "Be concise and accurate."
                }
              ]
            }
        """.trimIndent()
        val promptRes = store.importExtrasJsonDetailed(promptOnlyImport)
        assertTrue("Prompt-only import should succeed: ${promptRes.message}", promptRes.ok)
        assertEquals(0, promptRes.importedMcpCount)
        assertEquals(1, promptRes.importedPromptCount)
        assertEquals(listOf("My-Srv", "my_srv"), store.listMcpServers().map { it.id })
        assertEquals("legacy-hyphen-bin", store.listMcpServers().first { it.id == "My-Srv" }.command)
        assertEquals("legacy-underscore-bin", store.listMcpServers().first { it.id == "my_srv" }.command)

        // Importing an unrelated MCP server must ALSO preserve BOTH untouched legacy MCP entries verbatim.
        val unrelatedMcpImport = """
            {
              "mcpServers": [
                {
                  "id": "other_tool",
                  "name": "Other Tool",
                  "transport": "stdio",
                  "command": "other-bin",
                  "enabled": true
                }
              ]
            }
        """.trimIndent()
        val mcpRes = store.importExtrasJsonDetailed(unrelatedMcpImport)
        assertTrue("Unrelated MCP import should succeed: ${mcpRes.message}", mcpRes.ok)
        assertEquals(1, mcpRes.importedMcpCount)
        assertEquals(listOf("My-Srv", "my_srv", "other_tool"), store.listMcpServers().map { it.id })
        assertEquals("legacy-hyphen-bin", store.listMcpServers().first { it.id == "My-Srv" }.command)
        assertEquals("legacy-underscore-bin", store.listMcpServers().first { it.id == "my_srv" }.command)
    }

    @Test
    fun togglingBuiltInPromptEnabledViaImportCountsAsImportedNotSkipped() {
        val dir = tempFolder.newFolder("r5_p2_a_builtin_prompt_enabled")
        val store = SolCcSwitchExtrasStore(dir)
        val builtIn = SolCcSwitchExtrasStore.PROMPT_DEFAULTS.first()
        assertFalse("Built-in prompt starts inactive", store.listPrompts().first { it.id == builtIn.id }.enabled)

        fun buildBuiltInImportJson(enabled: Boolean): String = """
            {
              "prompts": [
                {
                  "id": "${builtIn.id}",
                  "name": "${builtIn.name}",
                  "nameEn": "${builtIn.nameEn}",
                  "content": "${builtIn.content}",
                  "description": "${builtIn.description}",
                  "descriptionEn": "${builtIn.descriptionEn}",
                  "enabled": $enabled,
                  "builtIn": true
                }
              ]
            }
        """.trimIndent()

        // 1) Enabling an inactive built-in prompt must count as imported (1) and NOT skipped (0).
        val enableRes = store.importExtrasJsonDetailed(buildBuiltInImportJson(enabled = true))
        assertTrue("Enabling built-in prompt should succeed: ${enableRes.message}", enableRes.ok)
        assertEquals(1, enableRes.importedPromptCount)
        assertEquals(0, enableRes.skippedCount)
        assertEquals(builtIn.id, store.activePrompt()?.id)
        assertTrue(store.listPrompts().first { it.id == builtIn.id }.enabled)

        // 2) Re-importing with identical enabled=true IS unchanged and counted as skipped.
        val sameRes = store.importExtrasJsonDetailed(buildBuiltInImportJson(enabled = true))
        assertTrue(sameRes.ok)
        assertEquals(0, sameRes.importedPromptCount)
        assertEquals(1, sameRes.skippedCount)
        assertEquals(builtIn.id, store.activePrompt()?.id)

        // 3) Disabling the active built-in prompt via enabled=false also counts as imported (1) and clears active prompt.
        val disableRes = store.importExtrasJsonDetailed(buildBuiltInImportJson(enabled = false))
        assertTrue("Disabling built-in prompt should succeed: ${disableRes.message}", disableRes.ok)
        assertEquals(1, disableRes.importedPromptCount)
        assertEquals(0, disableRes.skippedCount)
        assertNull(store.activePrompt())
        assertFalse(store.listPrompts().first { it.id == builtIn.id }.enabled)
    }

    @Test
    fun oversizedLockFilesParseBoundedPrefixAndNeverReapLivePidWhileReapingDeadPid() {
        val dir = tempFolder.newFolder("r6_p1_a_oversized_lock")
        val target = File(dir, "config.toml").apply { writeText("model = \"gpt-5.4\"\n") }
        val lockFile = File(dir, ".config.toml.sollock")
        val livePid = SolTomlFileLock.currentPid()
        val deadPid = 99999999L
        assertTrue("Current PID must be reported alive", SolTomlFileLock.isProcessAlive(livePid))
        assertTrue("Synthetic PID must be reported dead", SolTomlFileLock.isProcessDefinitelyDead(deadPid))

        // 1) 513+ byte (600-byte) live-PID lock aged 30s must NEVER be reaped!
        val live513Payload = buildString {
            append("pid=$livePid\n")
            append("ts=${System.currentTimeMillis() - 30_000L}\n")
            append("token=oversized-live-513\n")
            append("# ")
            append("x".repeat(600))
            append('\n')
        }
        assertTrue("Payload must exceed 512 bytes", live513Payload.toByteArray(Charsets.UTF_8).size > 512)
        lockFile.writeText(live513Payload, Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val live513Result = runCatching {
            SolTomlFileLock.withLock(target, timeoutMs = 150L) { "must-not-steal-513" }
        }
        assertTrue("513+ byte aged 30s live-PID lock must NEVER be reaped", live513Result.isFailure)
        assertTrue("513+ byte live-PID lockfile must stay intact on disk", lockFile.isFile)
        assertTrue(lockFile.readText(Charsets.UTF_8).contains("token=oversized-live-513"))
        assertTrue(lockFile.delete())

        // 2) 10KB live-PID lock aged 30s (exceeding 4096-byte prefix cap) must ALSO NEVER be reaped!
        val live10kPayload = buildString {
            append("pid=$livePid\n")
            append("ts=${System.currentTimeMillis() - 30_000L}\n")
            append("token=oversized-live-10k\n")
            append("# ")
            append("y".repeat(10_240))
            append('\n')
        }
        assertTrue("Payload must exceed 10KB", live10kPayload.toByteArray(Charsets.UTF_8).size > 10_240)
        lockFile.writeText(live10kPayload, Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val live10kResult = runCatching {
            SolTomlFileLock.withLock(target, timeoutMs = 150L) { "must-not-steal-10k" }
        }
        assertTrue("10KB aged 30s live-PID lock must NEVER be reaped", live10kResult.isFailure)
        assertTrue("10KB live-PID lockfile must stay intact on disk", lockFile.isFile)
        assertTrue(lockFile.readText(Charsets.UTF_8).startsWith("pid=$livePid\n"))
        assertTrue(lockFile.delete())

        // 3) 513+ byte dead-PID lock (aged 1s >= 250ms grace) IS reaped cleanly!
        val dead513Payload = buildString {
            append("pid=$deadPid\n")
            append("ts=${System.currentTimeMillis() - 1_000L}\n")
            append("token=oversized-dead-513\n")
            append("# ")
            append("z".repeat(600))
            append('\n')
        }
        assertTrue("Dead payload must exceed 512 bytes", dead513Payload.toByteArray(Charsets.UTF_8).size > 512)
        lockFile.writeText(dead513Payload, Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        val recoveredDead513 = SolTomlFileLock.withLock(target, timeoutMs = 1_000L) {
            val activeText = lockFile.readText(Charsets.UTF_8)
            assertFalse("Recovered lock must hold a fresh token", activeText.contains("oversized-dead-513"))
            "recovered-dead-513"
        }
        assertEquals("recovered-dead-513", recoveredDead513)
        assertFalse("Lockfile must be cleanly removed after dead-PID 513+ recovery", lockFile.exists())

        // 4) 10KB dead-PID lock (aged 1s >= 250ms grace) IS also reaped cleanly!
        val dead10kPayload = buildString {
            append("pid=$deadPid\n")
            append("ts=${System.currentTimeMillis() - 1_000L}\n")
            append("token=oversized-dead-10k\n")
            append("# ")
            append("w".repeat(10_240))
            append('\n')
        }
        lockFile.writeText(dead10kPayload, Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        val recoveredDead10k = SolTomlFileLock.withLock(target, timeoutMs = 1_000L) {
            "recovered-dead-10k"
        }
        assertEquals("recovered-dead-10k", recoveredDead10k)
        assertFalse("Lockfile must be cleanly removed after dead-PID 10KB recovery", lockFile.exists())

        // 5) 513+ byte corrupt lock (no valid PID): not reaped young (<15s), reaped cleanly when aged >= 15s.
        lockFile.writeText("corrupt-oversized-${"q".repeat(600)}\n", Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        assertTrue(runCatching { SolTomlFileLock.withLock(target, timeoutMs = 120L) { "too-early" } }.isFailure)
        assertTrue(lockFile.isFile)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        assertEquals("recovered-corrupt-513", SolTomlFileLock.withLock(target, timeoutMs = 1_000L) { "recovered-corrupt-513" })
        assertFalse(lockFile.exists())
    }

    @Test
    fun lockfileLegacyHeaderPrecedenceRawByteReverificationAndNonNullFileKeyFailClosed() {
        val dir = tempFolder.newFolder("r7_p1_a_lock_precision")
        val target = File(dir, "config.toml").apply { writeText("model = \"gpt-5.4\"\n") }
        val lockFile = File(dir, ".config.toml.sollock")
        val livePid = SolTomlFileLock.currentPid()
        val deadPid = 99999999L

        // 1) Legacy pid:ts:token header precedence: trailing garbage like `token=` MUST NOT invalidate valid legacy PID!
        val parsedLegacy = SolTomlFileLock.parseLockMetadata("100:456:live\ntoken=\n")
        assertEquals(SolTomlFileLock.LockMetadata(pid = 100L, ts = 456L, token = "live"), parsedLegacy)
        val parsedLegacyWithKvGarbage = SolTomlFileLock.parseLockMetadata("100:456:live\npid=99999999\nts=1\ntoken=\n")
        assertEquals(SolTomlFileLock.LockMetadata(pid = 100L, ts = 456L, token = "live"), parsedLegacyWithKvGarbage)

        // Aged 30s live-PID legacy lock with trailing `token=` MUST NOT be reaped!
        val liveLegacyPayload = "$livePid:456:live\ntoken=\n"
        lockFile.writeText(liveLegacyPayload, Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 30_000L))
        val liveLegacyRes = runCatching {
            SolTomlFileLock.withLock(target, timeoutMs = 150L) { "must-not-reap-legacy-live" }
        }
        assertTrue("Aged live legacy lock with trailing token= must NEVER be reaped", liveLegacyRes.isFailure)
        assertTrue("Aged live legacy lockfile must remain intact on disk", lockFile.isFile)
        assertEquals(liveLegacyPayload, lockFile.readText(Charsets.UTF_8))
        assertTrue(lockFile.delete())

        // Dead-PID legacy lock with trailing `token=` (aged 1s >= 250ms) IS reaped cleanly!
        lockFile.writeText("$deadPid:456:dead\ntoken=\n", Charsets.UTF_8)
        assertTrue(lockFile.setLastModified(System.currentTimeMillis() - 1_000L))
        assertEquals(
            "recovered-legacy-dead",
            SolTomlFileLock.withLock(target, timeoutMs = 1_000L) { "recovered-legacy-dead" },
        )
        assertFalse(lockFile.exists())

        // 2) Raw byte prefix re-verification: distinct malformed UTF-8 byte prefixes (0xFE vs 0xFF) decode to the
        //    same replacement string "\uFFFD", yet MUST fail raw byte comparison and prevent unlinking!
        lockFile.writeBytes(byteArrayOf(0xFE.toByte()))
        val attrsA = Files.readAttributes(lockFile.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val bytesA = requireNotNull(SolTomlFileLock.readRegularLockBytes(lockFile.toPath(), attrsA.fileKey()))
        lockFile.writeBytes(byteArrayOf(0xFF.toByte()))
        val attrsB = Files.readAttributes(lockFile.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val bytesB = requireNotNull(SolTomlFileLock.readRegularLockBytes(lockFile.toPath(), attrsB.fileKey()))
        assertEquals(String(bytesA, Charsets.UTF_8), String(bytesB, Charsets.UTF_8))
        assertFalse("0xFE and 0xFF byte prefixes must NOT match", bytesB.contentEquals(bytesA))

        // Even when fileKey, mtime, and size match attrsB identically, deleteIfUnchanged with initialBytes=bytesA
        // MUST reject unlink because recheckBytes (0xFF) != initialBytes (0xFE)!
        assertFalse(
            "deleteIfUnchanged must fail closed when raw bytes differ (0xFE vs 0xFF)",
            SolTomlFileLock.deleteIfUnchanged(
                lockPath = lockFile.toPath(),
                expected = attrsB,
                initialBytes = bytesA,
                expectedMeta = SolTomlFileLock.parseLockMetadata(String(bytesA, Charsets.UTF_8)),
            ),
        )
        assertTrue("Lockfile must remain on disk when raw byte recheck fails", lockFile.isFile)
        assertTrue(lockFile.readBytes().contentEquals(byteArrayOf(0xFF.toByte())))

        // 3) Strict non-null fileKey verification: null expected fileKey MUST fail closed (never match null == null)!
        val nullFileKeyAttrs = object : BasicFileAttributes by attrsB {
            override fun fileKey(): Any? = null
        }
        assertFalse(
            "deleteIfUnchanged must fail closed when expected fileKey is null",
            SolTomlFileLock.deleteIfUnchanged(
                lockPath = lockFile.toPath(),
                expected = nullFileKeyAttrs,
                initialBytes = bytesB,
                expectedMeta = SolTomlFileLock.parseLockMetadata(String(bytesB, Charsets.UTF_8)),
            ),
        )
        assertTrue("Lockfile must remain on disk when expected fileKey is null", lockFile.isFile)
        assertTrue(lockFile.delete())
    }

    // ── Test Helpers ─────────────────────────────────────────────────────────────────────────

    private fun modelForModule(p: ProviderProfile, module: String): String = when (module) {
        "chat" -> p.chatModel
        "agent" -> p.agentModel
        "vision" -> p.visionModel
        "voice" -> p.voiceModel
        "image" -> p.imageModel
        "video" -> p.videoModel
        else -> ""
    }

    internal class InMemoryPrefs : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            if (key == null) defValue else map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int =
            if (key == null) defValue else map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long =
            if (key == null) defValue else map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            if (key == null) defValue else map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key == null) defValue else map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) { removed += key; pending.remove(key) } }
            override fun clear() = apply { clearAll = true; pending.clear(); removed.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removed.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }
}
