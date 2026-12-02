package ai.sol.next.personal

import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.auth.SolSubscriptionOAuthManager
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolPermissionBootstrap.StartupGateStage
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.settings.SolSettingsStore
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SolAuthPermsPersonalHardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun cloudAuthSessionPersistsEncryptedPurgesLegacyMockTokensAndReLocksOnSignOut() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/sol-world/v1/auth").toString().trimEnd('/')
            val backing = ConcurrentHashMap<String, Any?>()
            val prefs = ThreadSafeSharedPreferences(backing)
            val http = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()

            // Legacy pre-9.3 local mock token ("sol_abcd...") MUST be rejected & scrubbed automatically on init!
            val cipher = SolLocalCipher("test-auth-session-aes")
            backing["account_enc_v1"] = cipher.encryptStringToBase64(
                """{"uid":"phone_1","provider":"phone","displayName":"138****8000","sessionToken":"sol_deadbeef1234"}""",
            )
            val auth = SolAccountAuthManager(
                prefs = prefs,
                cipherAlias = "test-auth-session-aes",
                authBaseUrl = baseUrl,
                httpClient = http,
            )
            assertFalse("Legacy fake OTP token must not unlock v9.3+", auth.isSignedIn)
            assertFalse(backing.containsKey("account_enc_v1"))

            // Real cloud password login persists encrypted sol_sess_ token + free_deepseek plan
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_real_99","identifier":"+8613800138000","identifier_type":"phone","display_name":"王先生","token":"sol_sess_real_token_99","plan":"free_deepseek","entitlements":["deepseek-flash"]}""",
                ),
            )
            val loginRes = auth.loginWithPassword("13800138000", "Strong#Pass99", "+86")
            assertTrue(loginRes.ok)
            assertTrue(auth.isSignedIn)
            assertEquals("free_deepseek", auth.account.value?.plan)

            val storedBlob = backing["account_enc_v1"] as? String
            assertNotNull(storedBlob)
            assertFalse(storedBlob!!.contains("sol_sess_real_token_99"))

            // Reload from encrypted SharedPreferences restores identical session & unlocks StartupGate
            val reloaded = SolAccountAuthManager(
                prefs = prefs,
                cipherAlias = "test-auth-session-aes",
                authBaseUrl = baseUrl,
                httpClient = http,
            )
            assertTrue(reloaded.isSignedIn)
            assertEquals("u_real_99", reloaded.account.value?.uid)
            assertEquals("free_deepseek", reloaded.account.value?.plan)
            assertEquals(
                StartupGateStage.READY,
                SolPermissionBootstrap.evaluateStartupGate(
                    isSignedIn = reloaded.isSignedIn,
                    runtimeStepGranted = true,
                    accessibilityGranted = true,
                    overlayGranted = true,
                    batteryGranted = true,
                    wirelessConnected = true,
                    isHarmonySystem = false,
                    mandatoryPermissionsVerifiedOnce = true,
                    wirelessDeferredAfterMandatory = true,
                ),
            )

            // Sign-out immediately wipes local session -> StartupGate re-locks to LOGIN_REQUIRED
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            assertTrue(reloaded.signOutAndRevokeRemote())
            assertFalse(reloaded.isSignedIn)
            assertFalse(backing.containsKey("account_enc_v1"))
            assertEquals(
                StartupGateStage.LOGIN_REQUIRED,
                SolPermissionBootstrap.evaluateStartupGate(
                    isSignedIn = reloaded.isSignedIn,
                    runtimeStepGranted = true,
                    accessibilityGranted = true,
                    overlayGranted = true,
                    batteryGranted = true,
                    wirelessConnected = true,
                    isHarmonySystem = true,
                    mandatoryPermissionsVerifiedOnce = true,
                    wirelessDeferredAfterMandatory = true,
                ),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun oauthCallbacksAndOpenRouterPkceRejectErrorsAndValidateGoogleOAuth() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/sol-world/v1/auth").toString().trimEnd('/')
            val auth = SolAccountAuthManager(
                prefs = ThreadSafeSharedPreferences(ConcurrentHashMap()),
                cipherAlias = "test-oauth-aes",
                authBaseUrl = baseUrl,
            )

            // OAuth ?error=access_denied or empty credentials MUST NEVER auto-sign-in
            val deniedGoogle = auth.handleOAuthCallbackParams("solnext", "auth", "google", "", "", "", error = "access_denied")
            assertNotNull(deniedGoogle)
            assertFalse(deniedGoogle!!.ok)
            assertFalse(auth.isSignedIn)

            val emptyGoogle = auth.handleOAuthCallbackParams("solnext", "auth", "google", "", "", "")
            assertNotNull(emptyGoogle)
            assertFalse(emptyGoogle!!.ok)
            assertFalse(auth.isSignedIn)

            // OAuth callback without valid anti-CSRF state MUST be rejected (403)
            val forgedGoogle = auth.handleOAuthCallbackParams(
                scheme = "solnext",
                host = "auth",
                provider = "google",
                name = "DevUser",
                email = "dev@gmail.com",
                openId = "",
                state = "forged_state_not_issued",
                idToken = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.valid_google_id_token",
            )
            assertNotNull(forgedGoogle)
            assertFalse("Forged OAuth state must be rejected", forgedGoogle!!.ok)
            assertEquals(403, forgedGoogle.statusCode)

            // Valid Google OAuth callback with verified anti-CSRF state + ID Token exchanges with cloud /oauth
            val issuedState = auth.issueOAuthState()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_g_1","display_name":"DevUser","token":"sol_sess_g_123","plan":"free_deepseek"}""",
                ),
            )
            val okGoogle = auth.handleOAuthCallbackParams(
                scheme = "solnext",
                host = "auth",
                provider = "google",
                name = "DevUser",
                email = "dev@gmail.com",
                openId = "",
                state = issuedState,
                idToken = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.valid_google_id_token",
            )
            assertNotNull(okGoogle)
            assertTrue(okGoogle!!.ok)
            assertEquals(SolAccountAuthManager.AuthProvider.GOOGLE, auth.account.value?.provider)

            // OpenRouter PKCE session validity window
            val verifier = SolSubscriptionOAuthManager.generatePkceVerifier()
            assertTrue(SolSubscriptionOAuthManager.isPkceSessionValid(verifier, issuedAtMs = 1_000L, nowMs = 60_000L))
            assertFalse(SolSubscriptionOAuthManager.isPkceSessionValid("", issuedAtMs = 1_000L, nowMs = 2_000L))
            assertFalse(
                SolSubscriptionOAuthManager.isPkceSessionValid(
                    verifier,
                    issuedAtMs = 1_000L,
                    nowMs = 1_000L + SolSubscriptionOAuthManager.PKCE_SESSION_TTL_MS + 1L,
                ),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun permanentlyDeniedRedirectAndOemAccessibilitySelfHealPreserveExistingServices() {
        val perms = listOf("android.permission.RECORD_AUDIO", "android.permission.CALL_PHONE")

        assertFalse(
            SolPermissionBootstrap.shouldRedirectToAppSettings(
                missingPermissions = perms,
                requestedBefore = emptySet(),
                shouldShowRationale = { false },
            ),
        )
        assertFalse(
            SolPermissionBootstrap.shouldRedirectToAppSettings(
                missingPermissions = perms,
                requestedBefore = perms.toSet(),
                shouldShowRationale = { it == "android.permission.CALL_PHONE" },
            ),
        )
        assertTrue(
            SolPermissionBootstrap.shouldRedirectToAppSettings(
                missingPermissions = perms,
                requestedBefore = perms.toSet(),
                shouldShowRationale = { false },
            ),
        )
        assertFalse(
            SolPermissionBootstrap.shouldRedirectToAppSettings(
                missingPermissions = emptyList(),
                requestedBefore = perms.toSet(),
                shouldShowRationale = { false },
            ),
        )

        assertNull(SolRomAdapter.buildMergedAccessibilityServices("ai.sol.next", null))
        assertNull(SolRomAdapter.buildMergedAccessibilityServices("ai.sol.next", 1 to "cmd error"))

        val merged = SolRomAdapter.buildMergedAccessibilityServices(
            pkg = "ai.sol.next",
            getResult = 0 to "Warning: activity manager\ncom.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:bad'inject;rm:ai.sol.next/.os.SolOsAccessibilityService",
        )
        assertEquals(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:ai.sol.next/ai.sol.next.os.SolOsAccessibilityService",
            merged,
        )
    }

    @Test
    fun zeroAnimationAndKokoroNeuralVoiceSidPersistAndNormalizeCleanly() {
        val prefs = ThreadSafeSharedPreferences(ConcurrentHashMap())
        val settings = SolSettingsStore(prefs)

        assertTrue("zeroAnimationTurbo must default to ON", settings.zeroAnimationTurbo.value)
        assertEquals(SolSettingsStore.VOICE_SID_ZH_FEMALE_NATURAL, settings.neuralVoiceSid.value)
        assertEquals(4, SolSettingsStore.NEURAL_VOICE_OPTIONS.size)

        // Persist each valid Kokoro 24kHz speaker preset and reload
        for (sid in listOf(5, 58, 1, 3)) {
            settings.setNeuralVoiceSid(sid)
            assertEquals(sid, settings.neuralVoiceSid.value)
            assertEquals(sid, SolSettingsStore(prefs).neuralVoiceSid.value)
        }
        // Invalid speaker ID falls back cleanly to natural female voice (3)
        settings.setNeuralVoiceSid(999)
        assertEquals(SolSettingsStore.VOICE_SID_ZH_FEMALE_NATURAL, settings.neuralVoiceSid.value)

        // Zero-animation scale backup & restore durability
        settings.saveOriginalAnimationScalesOnce("0.5", "0.5", "0.75")
        settings.saveOriginalAnimationScalesOnce("0", "0.0", "0")
        assertEquals(Triple("0.5", "0.5", "0.75"), settings.getSavedAnimationScales())

        val corruptPrefsMap = ConcurrentHashMap<String, Any?>(mapOf("saved_animation_scales_v1" to "Infinity,-2.0,bad;cmd"))
        assertEquals(Triple("1.0", "1.0", "1.0"), SolSettingsStore(ThreadSafeSharedPreferences(corruptPrefsMap)).getSavedAnimationScales())
    }

    @Test
    fun notificationVoiceReaderMasksSpacedOtpsPinsIdsAndThrottlesGroupSpam() {
        assertEquals("482910", SolNoticeListenerService.extractOtpCode("Your verification code is 482 910"))
        assertEquals("918273", SolNoticeListenerService.extractOtpCode("G-918273 is your Google verification code"))
        assertEquals("5912", SolNoticeListenerService.extractOtpCode("【2026年春季活动】您的动态码为 5912"))

        for ((title, body) in listOf(
            "Google" to "您的验证码是 482 910，请勿泄露",
            "工商银行" to "您尾号8888储蓄卡交易密码 8492 校验通知",
            "铁路12306" to "乘车人身份证 11010119900101123X 购票成功",
        )) {
            val spoken = SolNotificationVoiceReader.formatSpokenNotice(
                appLabel = "短信",
                title = title,
                body = body,
                hideOtp = true,
            )
            assertNotNull(spoken)
            assertFalse("Sensitive digits leaked in: $spoken", spoken!!.contains("482") || spoken.contains("8492") || spoken.contains("19900101"))
            assertTrue(spoken.contains("隐藏具体数字"))
        }

        val dedup = SolNotificationVoiceReader.NoticeSpamDeduplicator()
        val t = 1_760_000_000_000L
        assertTrue(dedup.shouldAllow("com.tencent.mm|张三", "com.tencent.mm|张三|晚上好", t))
        assertTrue(dedup.shouldAllow("com.tencent.mm|李四", "com.tencent.mm|李四|收到", t + 200L))
        assertFalse(dedup.shouldAllow("com.tencent.mm|张三", "com.tencent.mm|张三|晚上好", t + 1_000L))
        assertTrue(dedup.shouldAllow("com.tencent.mm|张三", "com.tencent.mm|张三|七点见", t + 1_500L))
        assertFalse(dedup.shouldAllow("com.tencent.mm|张三", "com.tencent.mm|张三|不见不散", t + 2_000L))
        assertTrue(dedup.shouldAllow("com.tencent.mm|张三", "com.tencent.mm|张三|我已经到了", t + 12_500L))
    }

    @Test
    fun encryptedStoresAndPersonaStoreSurviveConcurrentWritesWithZeroCorruption() {
        val dir = File(tmp.root, "concurrent_personal").apply { mkdirs() }
        val factsFile = File(dir, "facts_v1.enc")
        val agentsFile = File(dir, "agents_v1.json")
        val vaultFile = File(dir, "vault_v1.enc")

        val factsStore = SolPersonalFactsStore(factsFile, cipherAlias = "concurrent-facts-aes")
        val personaStore = SolAgentPersonaStore(agentsFile)
        val vault = SolCredentialVault(vaultFile, cipherAlias = "concurrent-vault-aes")

        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (0 until 24).map { idx ->
                Callable {
                    factsStore.addUserFact("偏好", "条目$idx", "内容_$idx 密钥 sk-abcdefghijklmnopqrstuvwxyz1234")
                    personaStore.createCustomAgent(
                        name = "智能体_$idx",
                        subtitle = "副标题_$idx",
                        category = if (idx % 2 == 0) "工作" else "未知分类",
                        systemInstruction = "系统提示_$idx 身份证 110101199001011234",
                    )
                    vault.save(
                        service = "corp_sso_$idx",
                        account = "user_$idx@example.com",
                        secret = "TopSecretValue#$idx!",
                        note = "concurrent write $idx",
                    )
                }
            }
            val futures = pool.invokeAll(tasks)
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val leftoverTmp = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("Expected zero leftover .tmp files, got $leftoverTmp", leftoverTmp.isEmpty())

        val reloadedFacts = SolPersonalFactsStore(factsFile, cipherAlias = "concurrent-facts-aes")
        assertEquals(24, reloadedFacts.facts.value.size)
        assertTrue(reloadedFacts.facts.value.none { it.fact.contains("sk-abcdef") })

        val reloadedAgents = SolAgentPersonaStore(agentsFile)
        val customAgents = reloadedAgents.agents.value.filter { it.isCustom }
        assertEquals(24, customAgents.size)
        assertFalse("Built-in agents must never be deletable", reloadedAgents.deleteCustomAgent("builtin_work"))

        val reloadedVault = SolCredentialVault(vaultFile, cipherAlias = "concurrent-vault-aes")
        for (idx in 0 until 24) {
            assertEquals("TopSecretValue#$idx!", reloadedVault.lookup("corp_sso_$idx")?.secret)
        }

        val legacyFile = File(dir, "legacy_vault.enc")
        val legacyCipher = SolLocalCipher("legacy-vault-compat-aes")
        val packed = legacyCipher.encrypt("""{"version":1,"items":[{"id":"leg1","service":"GitLab","account":"ops","secret":"LegacyPass99","note":"","updatedAtMs":1}]}""".toByteArray(Charsets.UTF_8))
        val ivLen = packed[0].toInt() and 0xFF
        val ivB64 = Base64.getEncoder().encodeToString(packed.copyOfRange(1, 1 + ivLen))
        val ctB64 = Base64.getEncoder().encodeToString(packed.copyOfRange(1 + ivLen, packed.size))
        legacyFile.writeText("$ivB64:$ctB64", Charsets.UTF_8)
        val migratedVault = SolCredentialVault(legacyFile, cipherAlias = "legacy-vault-compat-aes")
        assertEquals("LegacyPass99", migratedVault.lookup("GitLab")?.secret)
    }

    @Test
    fun ownedSourceFilesContainZeroForbiddenStringsZeroLegacyFreeOtpAndZeroPlaintextKeys() {
        val ownedPaths = listOf(
            "src/main/java/ai/sol/next/auth",
            "src/main/java/ai/sol/next/settings",
            "src/main/java/ai/sol/next/personal",
            "src/main/java/ai/sol/next/os/SolPermissionBootstrap.kt",
            "src/main/java/ai/sol/next/os/SolPermissionGuardian.kt",
            "src/main/java/ai/sol/next/os/SolOtaManager.kt",
            "src/main/java/ai/sol/next/os/SolCapsuleOverlay.kt",
            "src/main/java/ai/sol/next/os/SolTouchGuardOverlay.kt",
            "src/main/java/ai/sol/next/os/SolSystemApiBridge.kt",
            "src/main/java/ai/sol/next/os/SolZeroGuiContentProvider.kt",
            "src/main/java/ai/sol/next/os/SolRomAdapter.kt",
            "src/main/java/ai/sol/next/canvas/orbit/SolOrbitLoginSheet.kt",
            "src/main/java/ai/sol/next/canvas/orbit/SolOrbitOnboardingScreen.kt",
            "src/main/java/ai/sol/next/SolNextApp.kt",
            "src/main/java/ai/sol/next/canvas/SolCanvasActivity.kt",
        )
        val forbidden = Regex(
            """(Gemini\s+Live|仿\s*Gemini|复刻|CaMeL|sk-[a-zA-Z0-9]{16,}|免费验证码|免费手机验证码|免费邮箱验证码|sendPhoneOtp|verifyPhoneOtp|sendEmailOtp|verifyEmailOtp|freeDeliveredCode)""",
            RegexOption.IGNORE_CASE,
        )
        for (rel in ownedPaths) {
            val target = File(rel)
            assertTrue("Expected owned path to exist: ${target.path}", target.exists())
            val files = if (target.isDirectory) target.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() else listOf(target)
            for (f in files) {
                val txt = f.readText(Charsets.UTF_8)
                val hit = forbidden.find(txt)
                assertNull("Forbidden or legacy OTP token '${hit?.value}' found in ${f.path}", hit)
            }
        }
    }

    private class ThreadSafeSharedPreferences(
        private val map: ConcurrentHashMap<String, Any?>,
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) { removed += key; pending.remove(key) } }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removed.forEach { map.remove(it) }
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }
}
