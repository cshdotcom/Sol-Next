/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auth

import ai.sol.next.core.net.HEADER_SOL_REGION
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.hub.SolSharePosterEngine
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class SolGlobalGrowthAuditFixesTest {

    @Test
    fun `P1-2 and P2-1 passwordless email OTP login persists hasPassword false deletes without password and reports 10 min TTL`() = runBlocking {
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/v1/auth").toString().trimEnd('/')
            val backing = ConcurrentHashMap<String, Any?>()
            val prefs = InMemoryPrefs(backing)
            val http = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val auth = SolAccountAuthManager(
                prefs = prefs,
                cipherAlias = "global-email-otp-audit-aes",
                authBaseUrl = baseUrl,
                httpClient = http,
            )

            // 1. P2-1: Request international email OTP -> POST /v1/auth/email/send-code with X-Sol-Region & 10-min TTL copy
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"expires_in_sec":600,"cooldown_sec":60}"""))
            val sendEn = auth.requestEmailOtp("global.user@example.com", lang = "en")
            assertTrue(sendEn.ok)
            assertTrue("Expected 10 min validity in EN fallback copy: ${sendEn.message}", sendEn.message.contains("10 min"))
            val sendEnReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/v1/auth/email/send-code", sendEnReq.path)
            assertEquals("US", sendEnReq.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"cooldown_sec":60}"""))
            val sendZh = auth.requestEmailOtp("global.user@example.com", lang = "zh-CN")
            assertTrue(sendZh.ok)
            assertTrue("Expected 10 分钟内有效 in ZH fallback copy: ${sendZh.message}", sendZh.message.contains("10 分钟内有效"))
            server.takeRequest(2, TimeUnit.SECONDS)

            // 2. P1-2: Verify email OTP returning has_password=false -> persisted across restart & deleteAccount("") succeeds!
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_otp_mail_1","identifier":"global.user@example.com","identifier_type":"email","display_name":"GlobalUser","email":"global.user@example.com","token":"sol_sess_email_otp_token_12345678","plan":"free_deepseek","entitlements":["deepseek-flash"],"has_password":false}""",
                ),
            )
            val verified = auth.verifyEmailCode("global.user@example.com", "123456")
            assertTrue(verified.ok)
            assertEquals(SolAccountAuthManager.AuthProvider.EMAIL, verified.account?.provider)
            assertFalse("Passwordless Email-OTP user must have hasPassword == false", verified.account?.hasPassword == true)
            assertFalse("Passwordless Email-OTP user must not require password for account changes", verified.account?.requiresPasswordForAccountChanges == true)
            val verifyReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/v1/auth/email/verify-code", verifyReq.path)
            assertEquals("US", verifyReq.getHeader(HEADER_SOL_REGION))

            // Reload from encrypted SharedPreferences to verify hasPassword=false persistence
            val reloaded = SolAccountAuthManager(
                prefs = prefs,
                cipherAlias = "global-email-otp-audit-aes",
                authBaseUrl = baseUrl,
                httpClient = http,
            )
            assertFalse("Reloaded passwordless Email-OTP session must preserve hasPassword=false", reloaded.account.value?.hasPassword == true)
            assertFalse(reloaded.account.value?.requiresPasswordForAccountChanges == true)

            // Passwordless account deletion MUST succeed without password!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            val delRes = reloaded.deleteAccount("")
            assertTrue("Passwordless Email-OTP account deletion must succeed with empty password", delRes.ok)
            assertFalse(reloaded.isSignedIn)
            val delReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("DELETE", delReq.method)
            assertEquals("/v1/auth/account", delReq.path)
            val delBody = Json.parseToJsonElement(delReq.body.readUtf8()).jsonObject
            assertFalse("Empty password should not be sent", delBody.containsKey("password"))

            // 3. Legacy password email account (has_password=true or omitted) STILL requires password for deletion!
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_pwd_mail_2","identifier":"pwd.user@example.com","identifier_type":"email","display_name":"PwdUser","email":"pwd.user@example.com","token":"sol_sess_email_pwd_token_87654321","plan":"free_deepseek","has_password":true}""",
                ),
            )
            val pwdLogin = reloaded.loginWithPassword("pwd.user@example.com", "Strong#Pass9")
            assertTrue(pwdLogin.ok)
            assertTrue(reloaded.account.value?.hasPassword == true)
            assertTrue(reloaded.account.value?.requiresPasswordForAccountChanges == true)
            server.takeRequest(2, TimeUnit.SECONDS)

            val blockedDel = reloaded.deleteAccount("")
            assertFalse("Password email account must still require password for deletion", blockedDel.ok)
            assertEquals(0, server.requestCount - 5) // No network call fired without password

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            val okDel = reloaded.deleteAccount("Strong#Pass9")
            assertTrue(okDel.ok)
            val okDelReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Strong#Pass9", Json.parseToJsonElement(okDelReq.body.readUtf8()).jsonObject["password"]?.jsonPrimitive?.content)
        } finally {
            Locale.setDefault(originalLocale)
            server.shutdown()
        }
    }

    @Test
    fun `P2-4 share poster Chinese plugin caption uses cleanBody fallback when tagline is blank`() {
        val pluginNoTagline = SolPluginPlazaSpec.SolPluginManifest(
            id = "dev.sol.clean-body-test",
            name = "端侧助手插件",
            tagline = "   ",
            description = "支持离线任务编排与工具集成",
        )
        val content = SolSharePosterEngine.buildPluginPosterContent(pluginNoTagline, isZh = true)
        assertEquals("支持离线任务编排与工具集成", content.body)
        assertTrue(
            "Chinese plugin caption must use cleanBody instead of blank tagline: ${content.shareCaption}",
            content.shareCaption.contains("支持离线任务编排与工具集成"),
        )
        assertTrue(content.shareCaption.contains(SolSharePosterEngine.SOL_LANDING_URL))
    }

    private class InMemoryPrefs(private val map: ConcurrentHashMap<String, Any?>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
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
