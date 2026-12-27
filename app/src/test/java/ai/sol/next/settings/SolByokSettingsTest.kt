package ai.sol.next.settings

import ai.sol.next.BuildConfig
import ai.sol.next.calls.SolCallScamShield
import ai.sol.next.os.SolQuicHttpEngine
import ai.sol.next.os.SolVoiceSpeaker
import ai.sol.next.session.SolSessionHub
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class SolByokSettingsTest {
    @Test fun explicitBuiltInSelectionLeavesSubscriptionAndPreservesSavedProfiles() {
        val prefs = mapPrefs(mutableMapOf())
        val store = SolSettingsStore(prefs)
        val saved = store.addCustomModelProfile("test", "https://one.test/v1", "m", "fixture")
        for (id in listOf(SolSettingsStore.BUILTIN_CHARITY_QUOTA,
            SolSettingsStore.BUILTIN_DEEPSEEK_FLASH, SolSettingsStore.BUILTIN_DEEPSEEK_PRO)) {
            store.selectCodexSubscription("owner")
            assertTrue(store.usesCodexSubscription("owner"))
            store.selectModelProfile(id)
            assertEquals(id, store.activeModelProfileId.value)
            assertFalse(store.usesCodexSubscription("owner"))
            val restored = SolSettingsStore(prefs)
            assertFalse(restored.usesCodexSubscription("owner"))
            assertEquals(saved, restored.customModelProfiles.value.single())
        }
    }

    @Test fun legacyEditsAndDeletesDoNotActivateAnOldAccount() {
        val prefs = mapPrefs(mutableMapOf())
        val store = SolSettingsStore(prefs)
        val a = store.addCustomModelProfile("test", "https://one.test/v1", "m", "test-key", cachedModels = listOf("m2"))
        val b = store.addCustomModelProfile("other", "https://two.test/v1", "n", "test2", activateNow = false)
        store.selectCodexSubscription("owner")
        assertNull(store.updateCustomModelProfile(a.id, "test", b.baseUrl, "m", "", activateNow = false))
        assertEquals("test-key", store.primaryRouteConfig.value.apiKey)
        val updated = store.updateCustomModelProfile(a.id, "test", b.baseUrl, "m3", "test3", activateNow = false)
        assertEquals(listOf("m3"), updated?.cachedModels)
        assertTrue(store.usesCodexSubscription("owner"))
        store.deleteCustomModelProfile(a.id)
        assertTrue(store.usesCodexSubscription("owner"))
        assertTrue(SolSettingsStore(prefs).usesCodexSubscription("owner"))
        store.selectModelProfile(b.id)
        assertFalse(SolSettingsStore(prefs).usesCodexSubscription("owner"))
        assertEquals("test2", store.primaryRouteConfig.value.apiKey)
    }

    @Test fun legacyEditCanMoveToKeylessLocalAndDropTheOldKey() {
        val store = SolSettingsStore(mapPrefs(mutableMapOf()))
        val a = store.addCustomModelProfile("test", "https://one.test/v1", "m", "test-key")
        val local = store.updateCustomModelProfile(a.id, "local", "http://localhost:11434/v1", "m2", "")
        assertEquals("", local?.apiKey)
        assertEquals("", store.primaryRouteConfig.value.apiKey)
    }


    @Test fun modelReviewIsBoundToTheLastConfirmedAccount() {
        val prefs = mapPrefs(mutableMapOf())
        val store = SolSettingsStore(prefs)
        assertEquals("", store.modelReviewOwner.value)
        store.confirmMobileModels("account-a")
        val restored = SolSettingsStore(prefs)
        assertEquals(SolSettingsStore.modelReviewId("account-a"), restored.modelReviewOwner.value)
        assertFalse(restored.modelReviewOwner.value.contains("account-a"))
        assertFalse(restored.modelReviewOwner.value == SolSettingsStore.modelReviewId("account-b"))
        assertTrue(runCatching { restored.confirmMobileModels(" ") }.isFailure)
    }
    @Test
    fun pastedBaseUrlsAreNormalizedForEveryMajorProvider() {
        assertEquals("https://api.deepseek.com/v1", SolSettingsStore.normalizeByokBaseUrl("api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", SolSettingsStore.normalizeByokBaseUrl("https://api.deepseek.com/v1/chat/completions/"))
        assertEquals("https://api.openai.com/v1", SolSettingsStore.normalizeByokBaseUrl("https://api.openai.com"))
        assertEquals("https://api.openai.com/v1", SolSettingsStore.normalizeByokBaseUrl(" https://api.openai.com/v1/models "))
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai", SolSettingsStore.normalizeByokBaseUrl("generativelanguage.googleapis.com"))
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", SolSettingsStore.normalizeByokBaseUrl("https://dashscope.aliyuncs.com/"))
        assertEquals("https://openrouter.ai/api/v1", SolSettingsStore.normalizeByokBaseUrl("openrouter.ai"))
        // Custom relays keep their own path untouched.
        assertEquals("https://my-relay.example.com/proxy/v1", SolSettingsStore.normalizeByokBaseUrl("my-relay.example.com/proxy/v1/"))
        assertEquals(SolSettingsStore.DEFAULT_BYOK_BASE_URL, SolSettingsStore.normalizeByokBaseUrl("   "))
    }

    @Test
    fun pastedKeysAreCleanedAndDefaultModelFollowsProvider() {
        assertEquals("sk-abc123", SolSettingsStore.normalizeApiKey("  Bearer sk-abc123\n"))
        assertEquals("sk-abc123", SolSettingsStore.normalizeApiKey("\"sk-abc 123\""))
        assertEquals("deepseek-flash", SolSettingsStore.defaultModelForBaseUrl("https://api.deepseek.com/v1"))
        assertEquals("gpt-4o-mini", SolSettingsStore.defaultModelForBaseUrl("https://api.openai.com/v1"))
        assertEquals("qwen-plus", SolSettingsStore.defaultModelForBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1"))
        assertEquals(SolSettingsStore.DEFAULT_BYOK_MODEL, SolSettingsStore.defaultModelForBaseUrl("https://unknown.example.com/v1"))
    }

    @Test
    fun byokApiKeyIsEncryptedAtRestAndMigratesLegacyPlaintext() {
        val backing = LinkedHashMap<String, Any?>()
        val prefs = mapPrefs(backing)
        // Seed legacy plaintext key from pre-9.0.1
        backing["byok_api_key_v1"] = "sk-legacy-plaintext-99999"

        val migrated = SolSettingsStore(prefs)
        assertEquals("sk-legacy-plaintext-99999", migrated.customApiKey.value)
        assertFalse("Legacy plaintext key must be scrubbed", backing.containsKey("byok_api_key_v1"))
        val enc = backing["byok_api_key_enc_v1"] as? String
        assertNotNull("Encrypted key must be written", enc)
        assertFalse("Ciphertext must not contain plaintext key", enc!!.contains("sk-legacy"))

        // Saving a new key must persist ONLY encrypted value and reload cleanly
        migrated.saveCustomModelConfig("https://api.anthropic.com/v1", "claude-3-5-haiku-latest", "sk-ant-fresh-123456")
        assertFalse(backing.containsKey("byok_api_key_v1"))
        val enc2 = backing["byok_api_key_enc_v1"] as String
        assertFalse(enc2.contains("sk-ant-fresh"))
        val reloaded = SolSettingsStore(prefs)
        assertEquals("sk-ant-fresh-123456", reloaded.customApiKey.value)
        assertEquals(if (BuildConfig.SOL_CODEX_MOBILE) "system" else "light", reloaded.themeMode.value)
    }

    @Test
    fun quicRedirectGuardAndStructuredSseClassifierAreSafe() {
        val origin = URI("https://api.deepseek.com/v1/chat/completions")
        assertTrue(SolQuicHttpEngine.isSafeSameOriginRedirect(origin, "https://api.deepseek.com/v1/chat/completions?r=1"))
        assertTrue(SolQuicHttpEngine.isSafeSameOriginRedirect(origin, "/v2/chat/completions"))
        assertFalse("Must block cross-origin redirect", SolQuicHttpEngine.isSafeSameOriginRedirect(origin, "https://evil.example.com/v1"))
        assertFalse("Must block HTTPS->HTTP downgrade", SolQuicHttpEngine.isSafeSameOriginRedirect(origin, "http://api.deepseek.com/v1/chat/completions"))

        assertEquals(SolQuicHttpEngine.SseEndKind.DONE, SolQuicHttpEngine.classifySseTerminationLine("data: [DONE]"))
        assertEquals(
            SolQuicHttpEngine.SseEndKind.NONE,
            SolQuicHttpEngine.classifySseTerminationLine("""data: {"choices":[{"delta":{"content":"literal text \"finish_reason\":\"stop\" inside reply"},"finish_reason":null}]}"""),
        )
        assertEquals(
            SolQuicHttpEngine.SseEndKind.FINISH_REASON,
            SolQuicHttpEngine.classifySseTerminationLine("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}"""),
        )
        assertEquals(
            SolQuicHttpEngine.SseEndKind.DONE,
            SolQuicHttpEngine.classifySseTerminationLine("""data: {"type":"message_stop"}"""),
        )
    }

    @Test
    fun sessionHubLocalizesPackagesAndActivityComponents() {
        assertEquals("系统设置", SolSessionHub.localizePackageLabel("com.android.settings/.SubSettings"))
        assertEquals("系统设置", SolSessionHub.localizePackageLabel("com.android.settings") { "Settings" })
        assertEquals("金铲铲之战", SolSessionHub.localizePackageLabel("com.tencent.jkchess"))
        assertEquals("王者荣耀", SolSessionHub.localizePackageLabel("com.tencent.tmgp.sgame"))
        assertEquals("和平精英", SolSessionHub.localizePackageLabel("com.tencent.tmgp.pubgmhd"))
        assertEquals("微信", SolSessionHub.localizePackageLabel("com.tencent.mm/.ui.LauncherUI"))
        assertEquals("桌面", SolSessionHub.localizePackageLabel("com.miui.home"))
        assertEquals("桌面", SolSessionHub.localizePackageLabel("com.vendor.custom.launcher"))
    }

    @Test
    fun scamShieldAvoidsDeliveryPickupFalsePositiveAndCatchesCoercedOtp() {
        assertNull(SolCallScamShield.detectWarning("您好，您的顺丰快递放在驿站了，取件验证码已经发到您短信里了"))
        assertNotNull(SolCallScamShield.detectWarning("请把您刚收到的验证码发给我核对一下"))
        assertNotNull(SolCallScamShield.detectWarning("告诉我您的手机短信验证码"))
        assertNotNull(SolCallScamShield.detectWarning("请输入银行卡密码完成认证"))
    }

    @Test
    fun spokenTextIsMarkdownFreeAndCutAtSentenceBoundary() {
        val spoken = SolVoiceSpeaker.sanitizeForSpeech("**已完成** ✓ 打开了 [微信](https://x.y)。\n```kotlin\nval a = 1\n```")
        assertFalse(spoken.contains("*"))
        assertFalse(spoken.contains("https://"))
        assertTrue(spoken.contains("微信"))
        val long = "这是一句很长的话。".repeat(80)
        val cut = SolVoiceSpeaker.sanitizeForSpeech(long)
        assertTrue(cut.length <= 360)
        assertTrue(cut.endsWith("。"))
    }

    private fun mapPrefs(map: MutableMap<String, Any?>): SharedPreferences = object : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) { removed += key; pending.remove(key) } }
            override fun clear() = apply { map.clear(); pending.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
    }
}
