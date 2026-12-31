package ai.sol.next.superapp

import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchSingleModelAndExtrasTest.InMemoryPrefs
import ai.sol.next.core.net.SolProviderGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolCcSwitchCcSwitchImportTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun legacyCcCardsUpgradeWithoutLosingAccountMetadataOrPinningReplayedProtocols() {
        val dir = tempFolder.newFolder("legacy-formats")
        val settings = SolSettingsStore(InMemoryPrefs())
        val one = SolCcSwitchStore.ProviderProfile(
            id = "one", name = "One", kind = "custom", baseUrl = "https://relay.test/v1",
            chatModel = "m", apiKey = "key-one", protocol = "openai", cachedModels = listOf("m", "other"),
        )
        val two = one.copy(id = "two", apiKey = "key-two", protocol = "openai_responses", cachedModels = listOf("m"))
        val store = SolCcSwitchStore(dir, settings)
        assertFalse(store.exportRedactedJson().contains("preset_openai"))
        assertFalse(store.exportRedactedJson().contains("preset_gemini"))
        assertTrue(store.persistNow(SolCcSwitchStore.CcSwitchState(
            profiles = listOf(one, two), activeChatProfileId = "two", activeAgentProfileId = "one",
        )))
        val loaded = SolCcSwitchStore(dir, settings)
        assertEquals("two", loaded.state.value.activeChatProfileId)
        assertEquals("one", loaded.state.value.activeAgentProfileId)
        assertEquals(one.copy(protocol = "auto"), loaded.state.value.profiles.single { it.id == "one" })
        assertEquals(two.copy(protocol = "auto"), loaded.state.value.profiles.single { it.id == "two" })
        val retained = loaded.upsertProfile("one", "One", "custom", "chat", one.baseUrl, "openai_responses", "", "m")
        assertEquals(one.cachedModels, retained.cachedModels)
        val rotated = loaded.upsertProfile("one", "One", "custom", "chat", one.baseUrl, "auto", "new-key", "m")
        assertTrue(rotated.cachedModels.isEmpty())
        assertEquals("key-two", loaded.state.value.profiles.single { it.id == "two" }.apiKey)
    }

    @Test
    fun fullEndpointPreferencesArePrivateAndSurviveModelChangeAndReload() {
        val dir = tempFolder.newFolder("path-hint")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)
        val imported = store.importProfilesJsonDetailed("""
            {"profiles":[
              {"id":"chat","name":"Chat","kind":"custom","baseUrl":"https://relay.test/v1/chat/completions","apiKey":"key-one","chatModel":"m"},
              {"id":"resp","name":"Responses","kind":"custom","baseUrl":"https://relay.test/v1/responses","apiKey":"key-two","chatModel":"m"}
            ]}
        """.trimIndent())
        assertTrue(imported.message, imported.ok)
        assertEquals(SolProviderGateway.PROTO_AUTO_CHAT, store.quickSwapModelId("chat", "new")!!.protocol)
        val restored = SolCcSwitchStore(dir, settings)
        val cards = restored.state.value.profiles.associateBy { it.id }
        assertEquals(SolProviderGateway.PROTO_AUTO_CHAT, cards.getValue("chat").protocol)
        assertEquals(SolProviderGateway.PROTO_AUTO_RESPONSES, cards.getValue("resp").protocol)
        assertEquals("https://relay.test/v1", cards.getValue("chat").baseUrl)
        val link = restored.exportDeepLink("chat")!!
        assertTrue(link.contains("apiFormat=openai_chat"))
        assertTrue(restored.exportDeepLink("resp")!!.contains("apiFormat=openai_responses"))
        val output = link + restored.exportRedactedJson()
        for (privateTerm in listOf("auto_chat", "auto_responses", "key-one", "key-two")) {
            assertFalse(output.contains(privateTerm))
        }
    }

    @Test
    fun importsDesktopSqlWithSeparateAppIdsAndAllModelSlots() {
        val sql = """
            CREATE TABLE providers (id TEXT, app_type TEXT, name TEXT, settings_config TEXT, meta TEXT);
            INSERT INTO providers (id, app_type, name, settings_config, meta) VALUES
              ('same-id', 'claude', 'Desktop Claude', '{"baseUrl":"https://relay.test/v1","apiKey":"sk-fixture","sonnetModel":"sonnet-x","agentModel":"agent-x","visionModel":"vision-x","voiceModel":"voice-x","imageModel":"image-x","videoModel":"video-x"}', '{"apiFormat":"openai_responses","providerType":"byok"}'),
              ('same-id', 'codex', 'Desktop Codex', '{"baseUrl":"https://codex.test/v1","apiKey":"sk-codex","model":"gpt-6-codex"}', '{"apiFormat":"openai_responses","providerType":"byok"}');
        """.trimIndent()
        val store = SolCcSwitchStore(tempFolder.newFolder("sql-import"), SolSettingsStore(InMemoryPrefs()))

        val result = store.importCcSwitchSqlDetailed(sql)

        assertTrue(result.message, result.ok)
        assertEquals(2, result.importedCount)
        val claude = store.state.value.profiles.single { it.sourceApp == "claude" }
        assertEquals("same-id", claude.sourceProviderId)
        assertEquals("sonnet-x", claude.chatModel)
        assertEquals("agent-x", claude.agentModel)
        assertEquals("vision-x", claude.visionModel)
        assertEquals("voice-x", claude.voiceModel)
        assertEquals("image-x", claude.imageModel)
        assertEquals("video-x", claude.videoModel)
        assertTrue(claude.nativeProviderJson.contains("sk-fixture"))
        val codex = store.state.value.profiles.single { it.sourceProviderId == "same-id" && it.sourceApp == "codex" }
        assertEquals("codex", codex.sourceApp)
    }

    @Test
    fun redactedBackupAndDeepLinkDoNotExposeNestedDesktopCredentials() {
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(tempFolder.newFolder("redacted-native"), settings)
        val provider = """{"id":"native-1","name":"Native","appType":"codex","settingsConfig":{"baseUrl":"https://relay.test/v1","apiKey":"sk-nested-secret","model":"gpt-6","config":"api_key = \"sk-config-secret\""},"meta":{"apiFormat":"openai_responses"}}"""
        val imported = store.importProviderJsonDetailed(provider)
        assertTrue(imported.message, imported.ok)
        val profile = store.state.value.profiles.single { it.sourceProviderId == "native-1" }

        val backup = store.exportRedactedJson()
        val link = store.exportDeepLink(profile.id).orEmpty()

        assertFalse(backup.contains("sk-nested-secret"))
        assertFalse(backup.contains("sk-config-secret"))
        assertFalse(link.contains("sk-nested-secret"))
        assertFalse(link.contains("sk-config-secret"))
        assertTrue(link.contains("mobileConfig="))
        assertTrue(link.contains("apiFormat="))
        val parsed = SolProviderGateway.parseCcSwitchImport(link)
        assertNotNull(parsed)
        assertEquals("", parsed!!.apiKey)
        assertFalse(parsed.nativeProviderJson.contains("sk-nested-secret"))
        assertFalse(parsed.nativeProviderJson.contains("sk-config-secret"))
    }

    @Test
    fun pastedSqlSelectionAndAlternatesSurviveEditsAndRedactedRoundTrip() {
        val sql = """
            INSERT INTO providers (id,app_type,name,settings_config,is_current,in_failover_queue,sort_index) VALUES
            ('first','codex','First','{"baseUrl":"https://one.test/v1","apiKey":"fixture-code","model":"chosen"}',1,0,3),
            ('second','codex','Second','{"baseUrl":"https://two.test/v1","apiKey":"fixture-two","model":"backup"}',0,1,1);
            INSERT INTO provider_endpoints(provider_id,app_type,url,added_at) VALUES
            ('first','codex','https://spare.test/v1/',10),
            ('first','codex','https://spare.test/v1',11),
            ('first','codex','https://one.test/v1',12);
        """.trimIndent()
        val dir = tempFolder.newFolder("pasted")
        val settings = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, settings)
        val result = store.importProfilesJsonDetailed("\uFEFF$sql")
        assertTrue(result.message, result.ok)
        val first = store.state.value.profiles.single { it.sourceProviderId == "first" }
        assertEquals(first.id, store.state.value.activeChatProfileId)
        assertEquals("", store.state.value.activeVisionProfileId)
        assertTrue(first.isSourceCurrent)
        assertFalse(first.inFailoverQueue)
        assertEquals(4, first.failoverPriority)
        assertEquals(listOf("https://spare.test/v1"), first.endpoints)
        val edited = store.upsertProfile(first.id, "Edited", first.kind, "all", first.baseUrl, first.protocol,
            "", "new-model", thinkingEffort = "low")
        assertEquals(first.endpoints, edited.endpoints)
        assertEquals(first.apiKey, edited.apiKey)
        val restored = SolCcSwitchStore(dir, settings)
        val link = SolProviderGateway.parseCcSwitchImport(restored.exportDeepLink(first.id)!!)!!
        assertEquals(first.endpoints, link.endpoints)
        assertTrue(link.isCurrent)
        assertEquals("new-model", link.modelId)
        assertTrue(link.apiKey.isBlank())
        restored.setRoutingMode("direct")
        val backup = restored.exportRedactedJson()
        assertFalse(backup.contains("fixture-code"))
        val target = SolCcSwitchStore(tempFolder.newFolder("restored"), SolSettingsStore(InMemoryPrefs()))
        assertTrue(target.importProfilesJsonDetailed(backup).ok)
        assertEquals("direct", target.state.value.routingMode)
        assertFalse(target.state.value.failoverEnabled)
        target.setFailoverEnabled(true)
        assertEquals("failover", target.state.value.routingMode)
        val restoredCard = target.state.value.profiles.single { it.id == first.id }
        assertEquals(first.endpoints, restoredCard.endpoints)
        assertEquals("low", restoredCard.thinkingEffort)
        assertFalse(restoredCard.inFailoverQueue)
        assertTrue(restoredCard.apiKey.isBlank())
    }

    @Test
    fun invalidBackupDoesNotPartiallyWriteOrMoveKeysAcrossOrigins() {
        val store = SolCcSwitchStore(tempFolder.newFolder("bad-backup"), SolSettingsStore(InMemoryPrefs()))
        val before = store.state.value
        val result = store.importProfilesJsonDetailed("""{"profiles":[
          {"id":"good","kind":"custom","name":"Good","baseUrl":"https://good.test/v1"},
          {"id":"bad","kind":"custom","name":"Bad","baseUrl":"https://other.test","endpoints":["http://remote.test/v1"]}
        ]}""")
        assertFalse(result.ok)
        assertEquals(1, result.abortedCount)
        assertEquals(before, store.state.value)
        assertFalse(store.importDeepLinkDetailed("ccswitch://v1/import?endpoint=https://good.test,https://user:pass@bad.test").ok)
        assertEquals(before, store.state.value)
    }

    @Test
    fun desktopMergeKeepsConfiguredChatAndSpecialist() {
        val store = SolCcSwitchStore(tempFolder.newFolder("merge"), SolSettingsStore(InMemoryPrefs()))
        val local = store.upsertProfile("mine", "Mine", "local", "all", "http://localhost:8080/v1", "auto",
            "", "local-model", activateFor = "all")
        val imported = store.importProfilesJsonDetailed("""{"app":"codex","providers":{
          "other":{"name":"Other","isCurrent":true,"settingsConfig":{"baseUrl":"https://other.test/v1","apiKey":"fixture","model":"x"}}
        }}""")
        assertTrue(imported.message, imported.ok)
        assertEquals(local.id, store.state.value.activeChatProfileId)
        assertEquals(local.id, store.state.value.activeImageProfileId)
        assertTrue(store.state.value.profiles.single { it.sourceProviderId == "other" }.isSourceCurrent)
    }

    @Test
    fun aggregationKeepsPrimaryExcludesRemovedProvidersAndNeverFailsOver() {
        val dir = tempFolder.newFolder("aggregation")
        val prefs = SolSettingsStore(InMemoryPrefs())
        val store = SolCcSwitchStore(dir, prefs)
        val primary = store.upsertProfile("home", "Home", "custom", "all", "https://one.test/v1",
            "openai", "fixture-one", "home-model", activateFor = "chat")
        val other = store.upsertProfile("other", "Other", "custom", "all", "https://two.test/v1",
            "openai", "fixture-two", "other-model", inFailoverQueue = true)
        store.setRoutingMode("aggregation")
        assertFalse(store.state.value.failoverEnabled)
        assertTrue(SolCcSwitchStore.visibleInChatPicker(other, store.state.value))
        assertFalse(SolCcSwitchStore.visibleInChatPicker(other.copy(baseUrl = "https://api.openai.com/v1"), store.state.value))
        assertTrue(store.setAggregationMember(other.id, false))
        assertTrue(store.setAggregationMember(primary.id, false))
        val restored = SolCcSwitchStore(dir, prefs)
        val state = restored.state.value
        val removed = state.profiles.single { it.id == other.id }
        assertEquals("aggregation", state.routingMode)
        assertFalse(state.failoverEnabled)
        assertTrue(removed.inFailoverQueue)
        assertFalse(removed.inAggregation)
        assertFalse(SolCcSwitchStore.visibleInChatPicker(removed, state))
        assertTrue(SolCcSwitchStore.visibleInChatPicker(primary, state))
        assertEquals(listOf(primary.id), restored.failoverCandidates().map { it.id })
        assertEquals(listOf("home-model"), restored.aggregatedModelCatalog().map { it.first })
        restored.setFailoverEnabled(true)
        assertEquals(listOf(primary.id, other.id), restored.failoverCandidates().map { it.id }.take(2))
    }
}
