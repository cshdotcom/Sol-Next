package ai.sol.next.skydive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

class SolOpenAiPkceLoginTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sampleCredentials(token: String = "eyJhbGciOiJub25lIn0.e30.sig", accountId: String = "ws_official_42"): SolChatCredentials =
        SolChatCredentials.stored(
            JSONObject()
                .put("access_token", token)
                .put("account_id", accountId),
        )

    private fun makeJwt(workspaceId: String, expEpochSec: Long): String {
        val header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val payload = JSONObject()
            .put("exp", expEpochSec)
            .put("https://api.openai.com/auth", JSONObject().put("chatgpt_account_id", workspaceId))
            .toString()
        val body = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "$header.$body.sig"
    }

    private class FakePkceBackend(
        @Volatile var activeOwner: String,
        private val homesProvider: (String) -> SolOpenAiPkceLogin.ResolvedCodexHomes,
    ) : SolOpenAiPkceLogin.PkceSessionBackend {
        val sessions = ConcurrentHashMap<String, JSONObject>()

        override fun currentOwnerId(): String = activeOwner

        override fun hasEncryptedSession(ownerId: String): Boolean = sessions.containsKey(ownerId)

        override fun readEncryptedSession(ownerId: String): JSONObject? =
            sessions[ownerId]?.let { JSONObject(it.toString()) }

        override fun writeEncryptedSession(ownerId: String, session: JSONObject): Boolean {
            sessions[ownerId] = JSONObject(session.toString())
            return true
        }

        override fun clearEncryptedSession(ownerId: String) {
            sessions.remove(ownerId)
        }

        override fun resolveCodexHomes(expectedOwnerId: String): SolOpenAiPkceLogin.ResolvedCodexHomes =
            homesProvider(expectedOwnerId)
    }

    @Test
    fun desktopAuthRepairsPreviousWorkspaceButKeepsNewerCliRefresh() {
        val home = tmp.newFolder("workspace")
        val backend = FakePkceBackend("owner-switch") { SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(home)) }
        backend.sessions["owner-switch"] = JSONObject().put("access_token", "saved").put("account_id", "new")
            .put("id_token", "id").put("refresh_token", "refresh")
        val login = SolOpenAiPkceLogin(backend)
        val (owner, generation) = login.captureCommitScope()
        fun write(token: String, workspace: String) = SolOpenAiPkceLogin.writeCodexAuthJsonToAll(
            listOf(home), sampleCredentials(token, workspace), "id", "refresh",
        )
        fun tokens() = JSONObject(File(home, "auth.json").readText()).getJSONObject("tokens")
        write("stale", "old")
        login.ensureDesktopLogin(home, owner, generation)
        assertEquals("new", tokens().getString("account_id"))
        assertEquals("saved", tokens().getString("access_token"))
        write("refreshed", "new")
        login.ensureDesktopLogin(home, owner, generation)
        assertEquals("refreshed", tokens().getString("access_token"))
    }

    @Test
    fun desktopAuthRefusesStaleOwnerOrHomeEvenWithValidJson() {
        val own = tmp.newFolder("own")
        val other = tmp.newFolder("other")
        val backend = FakePkceBackend("owner") { SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(own)) }
        val login = SolOpenAiPkceLogin(backend)
        SolOpenAiPkceLogin.writeCodexAuthJsonToAll(listOf(own, other), sampleCredentials(), "id-token", "refresh-token")
        val (owner, generation) = login.captureCommitScope()
        login.ensureDesktopLogin(own, owner, generation)
        assertTrue(runCatching { login.ensureDesktopLogin(other, owner, generation) }
            .exceptionOrNull() is SolOpenAiPkceLogin.AccountChangedException)
        backend.activeOwner = "second-owner"
        assertTrue(runCatching { login.ensureDesktopLogin(own, owner, generation) }
            .exceptionOrNull() is SolOpenAiPkceLogin.AccountChangedException)
    }

    @Test
    fun `writeCodexAuthJsonToAll writes valid chatgpt auth json atomically across multiple homes`() {
        val webHome = File(tmp.newFolder("codex-web"), ".codex")
        val cliHome = File(tmp.newFolder("codex-native"), ".codex")
        val creds = sampleCredentials(token = "access_tok_123", accountId = "ws_alpha_7")

        val result = SolOpenAiPkceLogin.writeCodexAuthJsonToAll(
            codexHomes = listOf(webHome, cliHome, webHome),
            credentials = creds,
            idToken = "id_tok_456",
            refreshToken = "ref_tok_789",
        )
        assertTrue(result.allSucceeded)
        assertTrue(result.failedHomes.isEmpty())
        assertEquals(2, result.succeededHomes.size)

        listOf(webHome, cliHome).forEach { home ->
            val authFile = File(home, "auth.json")
            assertTrue("Expected auth.json in $home", authFile.isFile)
            val leftovers = home.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("Expected no leftover temp files in $home", leftovers.isEmpty())

            val parsed = JSONObject(authFile.readText(Charsets.UTF_8))
            assertEquals("chatgpt", parsed.getString("auth_mode"))
            assertTrue(parsed.getString("last_refresh").isNotBlank())
            val tokens = parsed.getJSONObject("tokens")
            assertEquals("access_tok_123", tokens.getString("access_token"))
            assertEquals("ref_tok_789", tokens.getString("refresh_token"))
            assertEquals("id_tok_456", tokens.getString("id_token"))
            assertEquals("ws_alpha_7", tokens.getString("account_id"))
        }

        // Overwriting atomically updates tokens cleanly.
        val updatedCreds = sampleCredentials(token = "access_tok_updated", accountId = "ws_beta_9")
        SolOpenAiPkceLogin.writeCodexAuthJson(
            codexHome = webHome,
            credentials = updatedCreds,
            idToken = "",
            refreshToken = "ref_tok_updated",
        )
        val updatedJson = JSONObject(File(webHome, "auth.json").readText(Charsets.UTF_8))
        assertEquals("access_tok_updated", updatedJson.getJSONObject("tokens").getString("access_token"))
        assertEquals("ws_beta_9", updatedJson.getJSONObject("tokens").getString("account_id"))
    }

    @Test
    fun `clearChatGptAuthJson deletes chatgpt mode auth json and preserves non-chatgpt configs`() {
        val chatgptHome = tmp.newFolder("home-chatgpt")
        val apiKeyHome = tmp.newFolder("home-apikey")
        val legacyKeyHome = tmp.newFolder("home-legacy-key")
        val emptyHome = tmp.newFolder("home-empty")

        SolOpenAiPkceLogin.writeCodexAuthJson(
            codexHome = chatgptHome,
            credentials = sampleCredentials(),
            refreshToken = "ref_1",
        )
        val apiKeyContent = JSONObject()
            .put("auth_mode", "api_key")
            .put("OPENAI_API_KEY", "sk-user-owned-key")
            .toString(2)
        File(apiKeyHome, "auth.json").writeText(apiKeyContent, Charsets.UTF_8)

        val legacyContent = JSONObject()
            .put("OPENAI_API_KEY", "sk-legacy-api-key")
            .toString(2)
        File(legacyKeyHome, "auth.json").writeText(legacyContent, Charsets.UTF_8)

        assertTrue(SolOpenAiPkceLogin.clearChatGptAuthJson(chatgptHome))
        assertFalse(File(chatgptHome, "auth.json").exists())

        assertFalse(SolOpenAiPkceLogin.clearChatGptAuthJson(apiKeyHome))
        assertTrue(File(apiKeyHome, "auth.json").isFile)
        assertEquals(apiKeyContent, File(apiKeyHome, "auth.json").readText(Charsets.UTF_8))

        assertFalse(SolOpenAiPkceLogin.clearChatGptAuthJson(legacyKeyHome))
        assertTrue(File(legacyKeyHome, "auth.json").isFile)
        assertEquals(legacyContent, File(legacyKeyHome, "auth.json").readText(Charsets.UTF_8))

        assertFalse(SolOpenAiPkceLogin.clearChatGptAuthJson(emptyHome))
    }

    @Test
    fun `buildAuthorizeUrl builds valid PKCE S256 URL for initial login and workspace switch`() {
        val initial = SolOpenAiPkceLogin.buildAuthorizeUrl(
            state = "st_init_1",
            codeChallenge = "ch_init_2",
            switching = false,
            currentWorkspaceId = "ws_should_not_appear",
        )
        assertTrue(initial.startsWith("https://auth.openai.com/oauth/authorize?"))
        assertTrue("response_type=code" in initial)
        assertTrue("client_id=${SolOpenAiPkceLogin.CLIENT_ID}" in initial)
        assertTrue("code_challenge=ch_init_2" in initial)
        assertTrue("code_challenge_method=S256" in initial)
        assertTrue("state=st_init_1" in initial)
        assertTrue("codex_cli_simplified_flow=true" in initial)
        assertTrue("originator=codex-go" in initial)
        assertFalse("prompt=select_account" in initial)
        assertFalse("current_workspace_id=" in initial)

        val switched = SolOpenAiPkceLogin.buildAuthorizeUrl(
            state = "st_sw_3",
            codeChallenge = "ch_sw_4",
            switching = true,
            currentWorkspaceId = "ws_active_88",
        )
        assertTrue("prompt=select_account" in switched)
        assertTrue("current_workspace_id=ws_active_88" in switched)
    }

    @Test
    fun `parseCallbackRequestLine validates state, decodes code, and handles denial cleanly`() {
        val ok = SolOpenAiPkceLogin.parseCallbackRequestLine(
            "GET /auth/callback?code=code%2B123%3D&state=expected_state HTTP/1.1",
            "expected_state",
        )
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Success("code+123="), ok)

        val wrongState = SolOpenAiPkceLogin.parseCallbackRequestLine(
            "GET /auth/callback?code=abc&state=other_state HTTP/1.1",
            "expected_state",
        )
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Ignore, wrongState)

        val wrongPath = SolOpenAiPkceLogin.parseCallbackRequestLine(
            "GET /favicon.ico HTTP/1.1",
            "expected_state",
        )
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Ignore, wrongPath)

        val errorResp = SolOpenAiPkceLogin.parseCallbackRequestLine(
            "GET /auth/callback?error=access_denied&state=expected_state HTTP/1.1",
            "expected_state",
        )
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Denied, errorResp)

        val missingCode = SolOpenAiPkceLogin.parseCallbackRequestLine(
            "GET /auth/callback?state=expected_state HTTP/1.1",
            "expected_state",
        )
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Denied, missingCode)
    }

    @Test
    fun `writeCodexAuthJsonToAll reports partial failure when a home path is a regular file and recovers on retry`() {
        val goodHome = File(tmp.newFolder("codex-good"), ".codex")
        val blockedHome = tmp.newFile("codex-blocked-file")
        val creds = sampleCredentials(token = "access_partial_1", accountId = "ws_partial_99")

        val partial = SolOpenAiPkceLogin.writeCodexAuthJsonToAll(
            codexHomes = listOf(goodHome, blockedHome),
            credentials = creds,
            idToken = "id_partial_1",
            refreshToken = "ref_partial_1",
        )

        assertFalse("Partial failure must report allSucceeded = false", partial.allSucceeded)
        assertEquals(listOf(goodHome), partial.succeededHomes)
        assertEquals(1, partial.failedHomes.size)
        assertTrue(blockedHome in partial.failedHomes)
        assertTrue(partial.failedHomes[blockedHome].orEmpty().isNotBlank())
        assertTrue(File(goodHome, "auth.json").isFile)

        // Remove the obstructing regular file so retry can create the directory and sync cleanly.
        assertTrue(blockedHome.delete())
        val recovered = SolOpenAiPkceLogin.writeCodexAuthJsonToAll(
            codexHomes = listOf(goodHome, blockedHome),
            credentials = creds,
            idToken = "id_partial_1",
            refreshToken = "ref_partial_1",
        )

        assertTrue("Retry should report allSucceeded = true", recovered.allSucceeded)
        assertTrue(recovered.failedHomes.isEmpty())
        assertEquals(2, recovered.succeededHomes.size)
        listOf(goodHome, blockedHome).forEach { home ->
            val parsed = JSONObject(File(home, "auth.json").readText(Charsets.UTF_8))
            assertEquals("chatgpt", parsed.getString("auth_mode"))
            assertEquals("access_partial_1", parsed.getJSONObject("tokens").getString("access_token"))
            assertEquals("ws_partial_99", parsed.getJSONObject("tokens").getString("account_id"))
        }
    }

    @Test
    fun `syncTokensToHomes tracks partial failure in lastAuthSyncResult and clears it on retry recovery`() {
        val primaryHome = File(tmp.newFolder("codex-primary"), ".codex")
        val blockedHome = tmp.newFile("codex-secondary-file")
        val creds = sampleCredentials(token = "access_state_1", accountId = "ws_state_77")
        try {
            val first = SolOpenAiPkceLogin.syncTokensToHomes(
                codexHomes = listOf(primaryHome, blockedHome),
                credentials = creds,
                refreshToken = "ref_state_1",
            )
            assertFalse(first.allSucceeded)
            assertEquals(first, SolOpenAiPkceLogin.lastAuthSyncResult.value)
            assertEquals(1, SolOpenAiPkceLogin.lastAuthSyncResult.value?.failedHomes?.size)

            assertTrue(blockedHome.delete())
            val retry = SolOpenAiPkceLogin.syncTokensToHomes(
                codexHomes = listOf(primaryHome, blockedHome),
                credentials = creds,
                refreshToken = "ref_state_1",
            )
            assertTrue(retry.allSucceeded)
            assertEquals(retry, SolOpenAiPkceLogin.lastAuthSyncResult.value)
            assertTrue(SolOpenAiPkceLogin.lastAuthSyncResult.value?.failedHomes.orEmpty().isEmpty())
        } finally {
            SolOpenAiPkceLogin.clearLastAuthSyncResult()
        }
    }

    @Test
    fun `two app accounts keep isolated PKCE sessions, namespaces, and sync banners`() {
        val webA = File(tmp.newFolder("acct-a-web"), ".codex")
        val cliA = File(tmp.newFolder("acct-a-cli"), ".codex")
        val webB = File(tmp.newFolder("acct-b-web"), ".codex")
        val cliB = File(tmp.newFolder("acct-b-cli"), ".codex")
        val homesByOwner = mapOf(
            "uid_account_a" to SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webA, cliA)),
            "uid_account_b" to SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webB, cliB)),
        )
        val backend = FakePkceBackend("uid_account_a") { owner ->
            homesByOwner[owner] ?: SolOpenAiPkceLogin.ResolvedCodexHomes(emptyList())
        }
        val login = SolOpenAiPkceLogin(backend)
        try {
            assertNotEquals(
                SolOpenAiPkceLogin.prefsNameForOwner("uid_account_a"),
                SolOpenAiPkceLogin.prefsNameForOwner("uid_account_b"),
            )
            assertNotEquals(
                SolOpenAiPkceLogin.keyAliasForOwner("uid_account_a"),
                SolOpenAiPkceLogin.keyAliasForOwner("uid_account_b"),
            )

            val nowSec = System.currentTimeMillis() / 1000L
            val (ownerA, genA) = login.captureCommitScope()
            val tokenA = makeJwt("ws_acct_a", nowSec + 3600L)
            login.commitExchangedSession(
                capturedOwner = ownerA,
                capturedGen = genA,
                tokenResponse = JSONObject()
                    .put("access_token", tokenA)
                    .put("refresh_token", "ref_a")
                    .put("expires_in", 3600L),
            )

            assertTrue(login.signedIn)
            assertTrue(login.hasOfficialAuth())
            assertEquals("ws_acct_a", login.currentWorkspaceId())
            assertEquals("uid_account_a", SolOpenAiPkceLogin.lastAuthSyncResult.value?.ownerId)
            assertTrue(File(webA, "auth.json").isFile)
            assertTrue(File(cliA, "auth.json").isFile)

            // Switch application account to Account B.
            val revBefore = SolOpenAiPkceLogin.authRevision.value
            val genBefore = SolOpenAiPkceLogin.currentLoginGeneration()
            backend.activeOwner = "uid_account_b"
            SolOpenAiPkceLogin.onAppAccountChanged()

            assertTrue(SolOpenAiPkceLogin.currentLoginGeneration() > genBefore)
            assertTrue(SolOpenAiPkceLogin.authRevision.value > revBefore)
            assertNull("Account B must never inherit Account A's sync banner", SolOpenAiPkceLogin.lastAuthSyncResult.value)
            assertFalse("Account B must not inherit Account A's PKCE session", login.signedIn)
            assertFalse("Account B must not see Account A's Codex auth", login.hasOfficialAuth())
            assertNull(login.currentWorkspaceId())
            assertFalse(File(webB, "auth.json").exists())
            assertFalse(File(cliB, "auth.json").exists())

            // Account B signs in to its own workspace without disturbing Account A's homes or store.
            val (ownerB, genB) = login.captureCommitScope()
            val tokenB = makeJwt("ws_acct_b", nowSec + 3600L)
            login.commitExchangedSession(
                capturedOwner = ownerB,
                capturedGen = genB,
                tokenResponse = JSONObject()
                    .put("access_token", tokenB)
                    .put("refresh_token", "ref_b")
                    .put("expires_in", 3600L),
            )
            assertEquals("ws_acct_b", login.currentWorkspaceId())
            assertEquals("uid_account_b", SolOpenAiPkceLogin.lastAuthSyncResult.value?.ownerId)
            assertEquals(
                "ws_acct_b",
                JSONObject(File(webB, "auth.json").readText(Charsets.UTF_8))
                    .getJSONObject("tokens").getString("account_id"),
            )
            assertEquals(
                "ws_acct_a",
                JSONObject(File(webA, "auth.json").readText(Charsets.UTF_8))
                    .getJSONObject("tokens").getString("account_id"),
            )
        } finally {
            SolOpenAiPkceLogin.clearLastAuthSyncResult()
        }
    }

    @Test
    fun `in-flight login and retry abort without writing when app account changes before commit`() {
        val webA = File(tmp.newFolder("race-a-web"), ".codex")
        val cliA = File(tmp.newFolder("race-a-cli"), ".codex")
        val webB = File(tmp.newFolder("race-b-web"), ".codex")
        val cliB = File(tmp.newFolder("race-b-cli"), ".codex")
        val homesByOwner = mapOf(
            "uid_race_a" to SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webA, cliA)),
            "uid_race_b" to SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webB, cliB)),
        )
        val backend = FakePkceBackend("uid_race_a") { owner ->
            homesByOwner[owner] ?: SolOpenAiPkceLogin.ResolvedCodexHomes(emptyList())
        }
        val login = SolOpenAiPkceLogin(backend)
        try {
            // Account A starts PKCE login and captures (owner, generation).
            val (capturedOwnerA, capturedGenA) = login.captureCommitScope()

            // Before token exchange finishes, user switches to Account B!
            backend.activeOwner = "uid_race_b"
            SolOpenAiPkceLogin.onAppAccountChanged()

            val nowSec = System.currentTimeMillis() / 1000L
            val staleTokenA = makeJwt("ws_stale_a", nowSec + 3600L)
            try {
                login.commitExchangedSession(
                    capturedOwner = capturedOwnerA,
                    capturedGen = capturedGenA,
                    tokenResponse = JSONObject()
                        .put("access_token", staleTokenA)
                        .put("refresh_token", "ref_stale_a")
                        .put("expires_in", 3600L),
                )
                fail("Expected AccountChangedException when committing after account switch")
            } catch (_: SolOpenAiPkceLogin.AccountChangedException) {
                // Expected!
            }

            // Neither Account A nor Account B received writes, and Account B's sync banner stays clean.
            assertFalse(backend.hasEncryptedSession("uid_race_a"))
            assertFalse(backend.hasEncryptedSession("uid_race_b"))
            assertFalse(File(webA, "auth.json").exists())
            assertFalse(File(cliA, "auth.json").exists())
            assertFalse(File(webB, "auth.json").exists())
            assertFalse(File(cliB, "auth.json").exists())
            assertNull(SolOpenAiPkceLogin.lastAuthSyncResult.value)

            // Stale retry with captured Account A scope also aborts without touching Account B or sync state.
            val abortedRetry = login.retrySyncSavedSession(capturedOwner = capturedOwnerA, capturedGen = capturedGenA)
            assertFalse(abortedRetry.allSucceeded)
            assertNull(SolOpenAiPkceLogin.lastAuthSyncResult.value)
            assertFalse(File(webB, "auth.json").exists())
        } finally {
            SolOpenAiPkceLogin.clearLastAuthSyncResult()
        }
    }

    @Test
    fun `workspace switch retry uses authoritative owner session even when stale home has longer expiry`() {
        val webHome = File(tmp.newFolder("ws-retry-web"), ".codex")
        val cliHomeBlocked = tmp.newFile("ws-retry-cli-blocked")
        var homes = SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webHome, cliHomeBlocked))
        val backend = FakePkceBackend("uid_ws_user") { homes }
        val login = SolOpenAiPkceLogin(backend)
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            // 1. Switch to Workspace 2 (shorter expiry = +1h) while CLI home is obstructed.
            val (owner, gen) = login.captureCommitScope()
            val ws2Token = makeJwt("ws_new_b", nowSec + 3600L)
            login.commitExchangedSession(
                capturedOwner = owner,
                capturedGen = gen,
                tokenResponse = JSONObject()
                    .put("access_token", ws2Token)
                    .put("refresh_token", "ref_ws2")
                    .put("expires_in", 3600L),
            )
            val firstSync = SolOpenAiPkceLogin.lastAuthSyncResult.value!!
            assertFalse("Partial sync must not report allSucceeded", firstSync.allSucceeded)
            assertEquals(listOf(webHome), firstSync.succeededHomes)
            assertTrue(cliHomeBlocked in firstSync.failedHomes)

            // 2. Unblock CLI home and plant an OLDER Workspace 1 auth.json with a LONGER expiry (+12h!).
            assertTrue(cliHomeBlocked.delete())
            assertTrue(cliHomeBlocked.mkdirs())
            val staleWs1Token = makeJwt("ws_old_a", nowSec + 43_200L)
            SolOpenAiPkceLogin.writeCodexAuthJson(
                codexHome = cliHomeBlocked,
                credentials = sampleCredentials(token = staleWs1Token, accountId = "ws_old_a"),
                refreshToken = "ref_old_ws1",
            )
            homes = SolOpenAiPkceLogin.ResolvedCodexHomes(listOf(webHome, cliHomeBlocked))

            // 3. Retry sync MUST push authoritative ws_new_b from owner store, NEVER reverting to ws_old_a!
            val retryResult = login.retrySyncSavedSession()
            assertTrue("Retry sync should succeed for all homes", retryResult.allSucceeded)
            assertEquals(2, retryResult.succeededHomes.size)
            assertTrue(retryResult.failedHomes.isEmpty())

            listOf(webHome, cliHomeBlocked).forEach { home ->
                val parsed = JSONObject(File(home, "auth.json").readText(Charsets.UTF_8))
                val tokens = parsed.getJSONObject("tokens")
                assertEquals("ws_new_b", tokens.getString("account_id"))
                assertEquals(ws2Token, tokens.getString("access_token"))
                assertEquals("ref_ws2", tokens.getString("refresh_token"))
            }
        } finally {
            SolOpenAiPkceLogin.clearLastAuthSyncResult()
        }
    }

    @Test
    fun `home resolution failure is recorded in failedHomes so allSucceeded is never falsely true`() {
        val cliHome = File(tmp.newFolder("res-fail-cli"), ".codex")
        val missingWebHome = File(tmp.root, "unresolved-web/.codex")
        var resolved = SolOpenAiPkceLogin.ResolvedCodexHomes(
            homes = listOf(cliHome),
            resolutionFailures = mapOf(missingWebHome to "web_home_resolution_failed: disk full"),
        )
        val backend = FakePkceBackend("uid_res_user") { resolved }
        val login = SolOpenAiPkceLogin(backend)
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            val (owner, gen) = login.captureCommitScope()
            val tok = makeJwt("ws_res_1", nowSec + 3600L)
            login.commitExchangedSession(
                capturedOwner = owner,
                capturedGen = gen,
                tokenResponse = JSONObject()
                    .put("access_token", tok)
                    .put("refresh_token", "ref_res_1")
                    .put("expires_in", 3600L),
            )
            val syncRes = SolOpenAiPkceLogin.lastAuthSyncResult.value!!
            assertFalse("Unresolved required home must prevent allSucceeded = true", syncRes.allSucceeded)
            assertEquals(listOf(cliHome), syncRes.succeededHomes)
            assertTrue(missingWebHome in syncRes.failedHomes)

            // Once web home resolves cleanly, retry recovers to allSucceeded = true.
            val recoveredWebHome = File(tmp.newFolder("res-ok-web"), ".codex")
            resolved = SolOpenAiPkceLogin.ResolvedCodexHomes(
                homes = listOf(recoveredWebHome, cliHome),
                resolutionFailures = emptyMap(),
            )
            val recovered = login.retrySyncSavedSession()
            assertTrue(recovered.allSucceeded)
            assertTrue(recovered.failedHomes.isEmpty())
            assertEquals(2, recovered.succeededHomes.size)
            assertEquals(
                "ws_res_1",
                JSONObject(File(recoveredWebHome, "auth.json").readText(Charsets.UTF_8))
                    .getJSONObject("tokens").getString("account_id"),
            )
        } finally {
            SolOpenAiPkceLogin.clearLastAuthSyncResult()
        }
    }
}
