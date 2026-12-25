package ai.sol.next.auth

import ai.sol.next.auth.SolAccountAuthManager.PasswordStrength
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolPermissionBootstrap.StartupGateStage
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SolAccountAuthManagerTest {

    @Test
    fun `logout prevents a late response from signing the user back in`() = delayedLogin(false)

    @Test
    fun `an earlier response cannot replace the newly selected account`() = delayedLogin(true)

    private fun delayedLogin(switchAccount: Boolean) = runBlocking {
        MockWebServer().use { server ->
            val received = CountDownLatch(1)
            val release = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (received.count != 0L) {
                    received.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
                response
            }.build()
            val prefs = MapPrefs(ConcurrentHashMap())
            val base = server.url("/auth").toString()
            fun manager() = SolAccountAuthManager(prefs, "test-late-login", base, client)
            val auth = manager()
            server.enqueue(MockResponse().setBody("""{"ok":true,"uid":"old","token":"sol_sess_old"}"""))
            val old = async(Dispatchers.Default) { auth.loginWithPassword("old@example.com", "TestPass123") }
            try {
                assertTrue(received.await(5, TimeUnit.SECONDS))
                auth.signOut()
                if (switchAccount) {
                    server.enqueue(MockResponse().setBody("""{"ok":true,"uid":"new","token":"sol_sess_new"}"""))
                    assertTrue(auth.loginWithPassword("new@example.com", "TestPass456").ok)
                }
            } finally {
                release.countDown()
            }
            assertFalse(old.await().ok)
            val expected = if (switchAccount) "new" else null
            assertEquals(expected, auth.account.value?.uid)
            assertEquals(expected, manager().account.value?.uid)
        }
    }

    @Test
    fun `pasting multiple lines into GitHub sign-in cannot create an invalid HTTP header`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpected request") }.build()
        val auth = SolAccountAuthManager(MapPrefs(ConcurrentHashMap()), httpClient = client)
        assertFalse(auth.signInWithGitHubToken("invalid-token\nsecond-line").ok)
    }

    @Test
    fun `logout invalidates pending browser authorization in memory and after restart`() = runBlocking {
        MockWebServer().use { server ->
            val prefs = MapPrefs(ConcurrentHashMap())
            val base = server.url("/auth").toString()
            fun manager() = SolAccountAuthManager(prefs, "test-late-oauth", base, OkHttpClient())
            val auth = manager()
            val state = auth.issueOAuthState("google")
            auth.signOut()
            for (instance in listOf(manager(), auth)) {
                val result = instance.handleOAuthCallbackParams(
                    "solnext", "auth", "google", null, null, null, state = state,
                )
                assertEquals(403, result?.statusCode)
                assertFalse(instance.isSignedIn)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `validates unified phone and email identifiers and password strength accurately`() {
        assertTrue(SolAccountAuthManager.isValidPhoneNumber("+86", "13800138000"))
        assertTrue(SolAccountAuthManager.isValidPhoneNumber("86", "19912345678"))
        assertFalse(SolAccountAuthManager.isValidPhoneNumber("+86", "12345678901"))
        assertFalse(SolAccountAuthManager.isValidPhoneNumber("+86", "1380013800"))
        assertTrue(SolAccountAuthManager.isValidPhoneNumber("+1", "4155552671"))
        assertFalse(SolAccountAuthManager.isValidPhoneNumber("+1", "12345"))

        val parsedCn = SolAccountAuthManager.parseIdentifier("138 0013 8000", "+86")
        assertNotNull(parsedCn)
        assertEquals("+8613800138000", parsedCn!!.canonical)
        assertFalse(parsedCn.isEmail)

        val parsedPrefixed = SolAccountAuthManager.parseIdentifier("+8613912345678", "+86")
        assertNotNull(parsedPrefixed)
        assertEquals("+8613912345678", parsedPrefixed!!.canonical)

        val parsedEmail = SolAccountAuthManager.parseIdentifier("  Dev.User@Example.COM ", "+86")
        assertNotNull(parsedEmail)
        assertEquals("dev.user@example.com", parsedEmail!!.canonical)
        assertTrue(parsedEmail.isEmail)
        assertFalse(parsedEmail.isUsername)
        assertNull(SolAccountAuthManager.parseIdentifier("bad-email@", "+86"))

        val parsedUsername = SolAccountAuthManager.parseIdentifier("  Alex_Dev01 ", "+86")
        assertNotNull(parsedUsername)
        assertEquals("user:alex_dev01", parsedUsername!!.canonical)
        assertTrue(parsedUsername.isUsername)
        assertFalse(parsedUsername.isEmail)
        assertEquals("alex_dev01", parsedUsername.username)
        assertNull(SolAccountAuthManager.parseIdentifier("ab", "+86"))
        assertNull(SolAccountAuthManager.parseIdentifier("bad..user", "+86"))

        assertEquals(
            "SOL-ABCD-EFGH-JKLM-NPQR",
            SolAccountAuthManager.normalizePasscode("sol abcdefghjklmnpqr"),
        )
        assertEquals(
            "SOL-2345-6789-ABCD-EFGH",
            SolAccountAuthManager.normalizePasscode("2345-6789-abcd-efgh"),
        )
        assertNull(SolAccountAuthManager.normalizePasscode("SOL-0000-1111-OOOO-IIII"))
        assertNull(SolAccountAuthManager.normalizePasscode("short"))

        val caps = SolAccountAuthManager.AuthCapabilities(emailOtpReady = true, usernamePasswordReady = true)
        assertTrue(caps.acceptsCodeFor("dev@example.com", "+86"))
        assertFalse(caps.acceptsCodeFor("alex_dev01", "+86"))

        assertEquals("138****8000", SolAccountAuthManager.maskPhone("13800138000"))
        assertEquals("41***71", SolAccountAuthManager.maskPhone("4155571"))

        assertEquals(PasswordStrength.NONE, SolAccountAuthManager.evaluatePasswordStrength(""))
        assertEquals(PasswordStrength.WEAK, SolAccountAuthManager.evaluatePasswordStrength("12345"))
        assertEquals(PasswordStrength.MEDIUM, SolAccountAuthManager.evaluatePasswordStrength("solnext9"))
        assertEquals(PasswordStrength.STRONG, SolAccountAuthManager.evaluatePasswordStrength("SolNext#2026"))

        assertNotEquals(
            SolAccountAuthManager.stableUid("phone", "+8613800138000"),
            SolAccountAuthManager.stableUid("google", "test@gmail.com"),
        )
    }

    @Test
    fun `cloud auth lifecycle covers register 409 login 401 429 profile password refresh logout and delete`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/sol-world/v1/auth").toString().trimEnd('/')
            val backing = ConcurrentHashMap<String, Any?>()
            val prefs = MapPrefs(backing)
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val auth = SolAccountAuthManager(
                prefs = prefs,
                cipherAlias = "test-cloud-auth-aes",
                authBaseUrl = baseUrl,
                httpClient = client,
            )

            // 0. Client-side password validation before network
            val shortPwd = auth.registerWithPassword("13800138000", "123", "123")
            assertFalse(shortPwd.ok)
            val mismatchPwd = auth.registerWithPassword("13800138000", "Sol#12345", "Sol#99999")
            assertFalse(mismatchPwd.ok)
            assertEquals(0, server.requestCount)

            // 1. Register 200 OK -> unlocks free_deepseek and encrypts session at rest
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_phone_1","identifier":"+8613800138000","identifier_type":"phone","display_name":"张同学","token":"sol_sess_tok_reg_1","plan":"free_deepseek","entitlements":["deepseek-flash"]}""",
                ),
            )
            val regOk = auth.registerWithPassword("13800138000", "Sol#123456", "Sol#123456", displayName = "张同学")
            assertTrue(regOk.ok)
            assertTrue(auth.isSignedIn)
            assertEquals("张同学", auth.account.value?.displayName)
            assertEquals("free_deepseek", auth.account.value?.plan)
            assertTrue(auth.account.value?.hasFreeDeepseekEntitlement == true)
            val regReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/sol-world/v1/auth/register", regReq.path)
            val regBody = Json.parseToJsonElement(regReq.body.readUtf8()).jsonObject
            assertEquals("+8613800138000", regBody["identifier"]?.jsonPrimitive?.content)

            // Encrypted SharedPreferences must never expose plaintext token or phone
            val cipherBlob = backing["account_enc_v1"] as? String
            assertNotNull(cipherBlob)
            assertFalse(cipherBlob!!.contains("sol_sess_tok_reg_1"))

            // 2. Duplicate register -> 409 Conflict
            server.enqueue(
                MockResponse().setResponseCode(409).setBody("""{"ok":false,"message":"该账号已注册，请直接登录"}"""),
            )
            val dup = auth.registerWithPassword("13800138000", "Sol#123456", "Sol#123456")
            assertFalse(dup.ok)
            assertEquals(409, dup.statusCode)
            assertTrue(dup.message.contains("已注册"))
            server.takeRequest(2, TimeUnit.SECONDS)

            // 3. Wrong password -> 401 with remaining attempts, then brute-force lockout -> 429
            server.enqueue(
                MockResponse().setResponseCode(401).setBody("""{"ok":false,"message":"密码错误","remaining_attempts":3}"""),
            )
            val badLogin = auth.loginWithPassword("13800138000", "wrongpass")
            assertFalse(badLogin.ok)
            assertEquals(401, badLogin.statusCode)
            assertTrue(badLogin.message.contains("3"))
            server.takeRequest(2, TimeUnit.SECONDS)

            server.enqueue(
                MockResponse().setResponseCode(429).setBody("""{"ok":false,"retry_after_sec":280}"""),
            )
            val lockedOut = auth.loginWithPassword("13800138000", "wrongpass")
            assertFalse(lockedOut.ok)
            assertEquals(429, lockedOut.statusCode)
            assertTrue(lockedOut.message.contains("280"))
            server.takeRequest(2, TimeUnit.SECONDS)

            // 4. Login 200 OK with Email
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_mail_1","identifier":"alice@example.com","identifier_type":"email","display_name":"Alice","token":"sol_sess_tok_login_2","plan":"free_deepseek","entitlements":["deepseek-flash"]}""",
                ),
            )
            val loginOk = auth.loginWithPassword("Alice@Example.com", "Correct#Pass1")
            assertTrue(loginOk.ok)
            assertEquals(SolAccountAuthManager.AuthProvider.EMAIL, auth.account.value?.provider)
            assertEquals("sol_sess_tok_login_2", auth.account.value?.sessionToken)
            server.takeRequest(2, TimeUnit.SECONDS)

            // 5. Update Display Name (POST /profile)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"ok":true,"display_name":"Alice Pro"}"""),
            )
            val profileOk = auth.updateDisplayName("Alice Pro")
            assertTrue(profileOk.ok)
            assertEquals("Alice Pro", auth.account.value?.displayName)
            val profileReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Bearer sol_sess_tok_login_2", profileReq.getHeader("Authorization"))

            // 6. Change Password -> rotates session token
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"ok":true,"token":"sol_sess_tok_rotated_3"}"""),
            )
            val pwdOk = auth.changePassword("Correct#Pass1", "NewStrong#Pass2", "NewStrong#Pass2")
            assertTrue(pwdOk.ok)
            assertEquals("sol_sess_tok_rotated_3", auth.account.value?.sessionToken)
            val pwdReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Bearer sol_sess_tok_login_2", pwdReq.getHeader("Authorization"))

            // 7. Refresh Session: 200 keeps session, 502 keeps local session, explicit 401 revokes & re-locks!
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"ok":true,"uid":"u_mail_1","display_name":"Alice Pro","plan":"free_deepseek"}"""),
            )
            assertTrue(auth.refreshSession())
            server.takeRequest(2, TimeUnit.SECONDS)

            server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
            assertTrue("Transient 502 must preserve local encrypted session", auth.refreshSession())
            assertTrue(auth.isSignedIn)
            server.takeRequest(2, TimeUnit.SECONDS)

            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"ok":false,"message":"token revoked"}"""))
            assertFalse("Explicit 401 must sign out and re-lock", auth.refreshSession())
            assertFalse(auth.isSignedIn)
            server.takeRequest(2, TimeUnit.SECONDS)

            // 8. Google OAuth remote exchange requires verified ID Token -> Logout -> Re-login -> Delete Account
            val bareEmailRejected = auth.signInWithGoogleAccountRemote("guser@gmail.com", "GoogleUser")
            assertFalse("Bare email without verified id_token must be rejected", bareEmailRejected.ok)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_google_1","display_name":"GoogleUser","token":"sol_sess_google_4","plan":"free_deepseek"}""",
                ),
            )
            val googleOk = auth.signInWithGoogleAccountRemote(
                email = "guser@gmail.com",
                displayName = "GoogleUser",
                idToken = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.verified_google_id_token",
            )
            assertTrue(googleOk.ok)
            assertTrue(auth.isSignedIn)
            server.takeRequest(2, TimeUnit.SECONDS)

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            assertTrue(auth.signOutAndRevokeRemote())
            assertFalse(auth.isSignedIn)
            val logoutReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/sol-world/v1/auth/logout", logoutReq.path)
            assertEquals("Bearer sol_sess_google_4", logoutReq.getHeader("Authorization"))

            // Re-login with password account and verify permanent account deletion (DELETE /account)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"uid":"u_del_1","identifier":"del@example.com","identifier_type":"email","display_name":"DelUser","token":"sol_sess_del_5","plan":"free_deepseek"}""",
                ),
            )
            assertTrue(auth.loginWithPassword("del@example.com", "DelPass#88").ok)
            server.takeRequest(2, TimeUnit.SECONDS)

            assertFalse("Password account deletion must require current password", auth.deleteAccount("").ok)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            val delRes = auth.deleteAccount("DelPass#88")
            assertTrue(delRes.ok)
            assertFalse(auth.isSignedIn)
            assertFalse(backing.containsKey("account_enc_v1"))
            val delReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("DELETE", delReq.method)
            assertEquals("/sol-world/v1/auth/account", delReq.path)
            assertEquals("Bearer sol_sess_del_5", delReq.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `guided editions strictly enforce login before permissions and permissions before workspace`() {
        assertEquals(
            StartupGateStage.LOGIN_REQUIRED,
            SolPermissionBootstrap.evaluateStartupGate(
                isSignedIn = false,
                runtimeStepGranted = true,
                accessibilityGranted = true,
                overlayGranted = true,
                batteryGranted = true,
                wirelessConnected = true,
                isHarmonySystem = true,
                mandatoryPermissionsVerifiedOnce = true,
                wirelessDeferredAfterMandatory = true,
                onDemand = false,
            ),
        )

        for (missingCase in listOf(
            listOf(false, true, true, true),
            listOf(true, false, true, true),
            listOf(true, true, false, true),
            listOf(true, true, true, false),
        )) {
            assertEquals(
                StartupGateStage.PERMISSIONS_REQUIRED,
                SolPermissionBootstrap.evaluateStartupGate(
                    isSignedIn = true,
                    runtimeStepGranted = missingCase[0],
                    accessibilityGranted = missingCase[1],
                    overlayGranted = missingCase[2],
                    batteryGranted = missingCase[3],
                    wirelessConnected = true,
                    isHarmonySystem = false,
                    mandatoryPermissionsVerifiedOnce = false,
                    wirelessDeferredAfterMandatory = true,
                    onDemand = false,
                ),
            )
        }

        assertEquals(
            StartupGateStage.PERMISSIONS_REQUIRED,
            SolPermissionBootstrap.evaluateStartupGate(
                isSignedIn = true,
                runtimeStepGranted = true,
                accessibilityGranted = true,
                overlayGranted = true,
                batteryGranted = true,
                wirelessConnected = false,
                isHarmonySystem = false,
                mandatoryPermissionsVerifiedOnce = false,
                wirelessDeferredAfterMandatory = false,
                onDemand = false,
            ),
        )

        assertEquals(
            StartupGateStage.READY,
            SolPermissionBootstrap.evaluateStartupGate(
                isSignedIn = true,
                runtimeStepGranted = true,
                accessibilityGranted = false,
                overlayGranted = true,
                batteryGranted = true,
                wirelessConnected = false,
                isHarmonySystem = false,
                mandatoryPermissionsVerifiedOnce = true,
                wirelessDeferredAfterMandatory = true,
                onDemand = false,
            ),
        )
    }

    private class MapPrefs(private val map: ConcurrentHashMap<String, Any?>) : SharedPreferences {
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
