package ai.sol.next.auth

import ai.sol.next.calls.SolLocalNeuralCallSession
import ai.sol.next.canvas.orbit.OtaChangelogEntry
import ai.sol.next.canvas.orbit.OtaVisualStage
import ai.sol.next.canvas.orbit.computeOtaVisualStage
import ai.sol.next.canvas.orbit.formatOtaEta
import ai.sol.next.canvas.orbit.parseOtaChangelog
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class SolV940FeatureHardeningTest {
    @Test
    fun loginChannelsFollowTheSpecificProviderAndIdentifier() = runBlocking {
        MockWebServer().use { server ->
            val auth = SolAccountAuthManager(
                prefs = MemoryPrefs(),
                cipherAlias = "login-channels-test",
                authBaseUrl = server.url("/v1/auth").toString().trimEnd('/'),
                httpClient = OkHttpClient(),
            )
            server.enqueue(MockResponse().setBody("""{"ok":true,"email_otp":true,"google":true,"google_web":false,"github":true}"""))
            val email = auth.fetchAuthCapabilities()
            assertTrue(email.acceptsCodeFor("user@example.org", "+86"))
            assertFalse(email.acceptsCodeFor("13800138000", "+86"))
            assertFalse(email.acceptsCodeFor("bad@", "+86"))
            assertFalse(email.googleWebReady)
            assertTrue(email.githubReady)
            val sms = SolAccountAuthManager.AuthCapabilities(phoneOtpReady = true)
            assertTrue(sms.acceptsCodeFor("13800138000", "+86"))
            assertFalse(sms.acceptsCodeFor("user@example.org", "+86"))
            assertFalse(sms.githubReady)
            server.enqueue(MockResponse().setBody("""{"ok":false,"email_otp":true,"github":true}"""))
            assertEquals(SolAccountAuthManager.AuthCapabilities(), auth.fetchAuthCapabilities())
        }
    }


    @Test
    fun cloudOtpAndSocialSessionCallbackWorkEndToEndWithoutFakes() = runBlocking {
        MockWebServer().use { server ->
            val auth = SolAccountAuthManager(
                prefs = MemoryPrefs(),
                cipherAlias = "v940-otp-test-aes",
                authBaseUrl = server.url("/v1/auth").toString().trimEnd('/'),
                httpClient = OkHttpClient(),
            )

            // 1. Live provider capabilities
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"phone_otp":true,"email_otp":false,"wechat":true,"qq":false,"feishu":true,"google":true,"sms_gateway":"aliyun"}""",
                ),
            )
            val caps = auth.fetchAuthCapabilities()
            assertTrue(caps.phoneOtpReady)
            assertFalse(caps.emailOtpReady)
            assertTrue(caps.wechatReady)
            assertFalse(caps.qqReady)
            assertTrue(caps.feishuReady)
            assertEquals("aliyun", caps.smsGatewayName)

            // 2. Verification code request -> 200 OK
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"channel":"sms","cooldown_sec":60,"message":"✓ 6 位短信验证码已发送"}""",
                ),
            )
            val sent = auth.requestVerificationCode("13800138000", "+86")
            assertTrue(sent.ok)
            assertEquals(60, sent.cooldownSeconds)

            // 3. Unconfigured SMS gateway -> honest 503 failure, never fakes code
            server.enqueue(
                MockResponse().setResponseCode(503).setBody(
                    """{"ok":false,"error":"sms_gateway_not_configured","message":"云端短信网关暂未绑定服务商密钥"}""",
                ),
            )
            val unconf = auth.requestVerificationCode("13800138001", "+86")
            assertFalse(unconf.ok)
            assertEquals(503, unconf.statusCode)
            assertTrue(unconf.message.contains("短信网关"))

            // 4. Verify code -> auto-register & activate free built-in DeepSeek
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_otp_1","identifier":"+8613800138000","identifier_type":"phone","phone_masked":"+86 138****8000","display_name":"138****8000","provider":"phone","token":"sol_sess_abcdef1234567890abcdef1234567890","plan":"free_deepseek","entitlements":["deepseek-flash"]}""",
                ),
            )
            val signedIn = auth.signInWithVerificationCode("13800138000", "654321", countryCode = "+86")
            assertTrue(signedIn.ok)
            assertEquals("u_otp_1", auth.account.value?.uid)
            assertEquals(SolAccountAuthManager.AuthProvider.PHONE, auth.account.value?.provider)

            // 5. Cloud WeChat/QQ/Feishu session callback validates via /me
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_wx_99","provider":"wechat","display_name":"微信测试号","plan":"free_deepseek","entitlements":["deepseek-flash"]}""",
                ),
            )
            val wxRes = auth.completeCloudSessionToken("sol_sess_wechat_1234567890abcdef1234567890", "wechat")
            assertTrue(wxRes.ok)
            assertEquals(SolAccountAuthManager.AuthProvider.WECHAT, auth.account.value?.provider)
            assertEquals("微信测试号", auth.account.value?.displayName)
        }
    }

    @Test
    fun callStreamingClauseBoundaryFlushesFastFirstClauseAndHoldsPartialDtmf() {
        val cut1 = SolLocalNeuralCallSession.findCallStreamingClauseBoundary(StringBuilder("您好呀，请问有什么可以帮您？"), isFirstClause = true)
        assertEquals(3, cut1)
        assertEquals(
            -1,
            SolLocalNeuralCallSession.findCallStreamingClauseBoundary(StringBuilder("好的[DTMF:1"), isFirstClause = true),
        )
        assertTrue(
            SolLocalNeuralCallSession.findCallStreamingClauseBoundary(StringBuilder("好的，我马上帮您转接人工客服处理一下。"), isFirstClause = false) > 0,
        )
    }

    @Test
    fun otaChangelogParserStagesAndEtaFormatCleanly() {
        val parsed = parseOtaChangelog(
            """
            ## v9.4.0 重大升级
            - **端侧语音提速**：边思考边出声
            • 深度适配 Sub2API 与 New API
            1. 新增微信、QQ、飞书与手机验证码登录
            """.trimIndent(),
        )
        assertEquals(4, parsed.size)
        assertTrue(parsed[0] is OtaChangelogEntry.Section)
        assertTrue(parsed[1] is OtaChangelogEntry.Bullet)
        assertEquals("端侧语音提速", (parsed[1] as OtaChangelogEntry.Bullet).lead)

        assertEquals(
            OtaVisualStage.READY_TO_DOWNLOAD,
            computeOtaVisualStage(downloading = false, progressPct = 0, apkReady = false, statusText = null),
        )
        assertEquals(
            OtaVisualStage.DOWNLOADING,
            computeOtaVisualStage(downloading = true, progressPct = 42, apkReady = false, statusText = null),
        )
        assertEquals(
            OtaVisualStage.READY_TO_INSTALL,
            computeOtaVisualStage(downloading = false, progressPct = 100, apkReady = true, statusText = null),
        )
        assertEquals("预计剩余 12 秒", formatOtaEta(downloadedBytes = 10_000_000L, totalBytes = 22_000_000L, speedBytesPerSec = 1_000_000L))
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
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
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed += key }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }
}
