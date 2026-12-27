/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.Key
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/**
 * One-tap official OpenAI / ChatGPT / Codex public-client PKCE (`S256`) login on Android.
 *
 * Only the system browser / Chrome Custom Tab sees the login page. Tokens are encrypted at rest
 * with an owner-scoped AndroidKeyStore AES-256-GCM key and mirrored into the active application
 * account's Codex CLI / Web `auth.json` homes under serialized owner+generation validation so
 * switching or signing out of an application account can never leak tokens across accounts.
 */
class SolOpenAiPkceLogin internal constructor(
    private val backend: PkceSessionBackend,
    private val appContext: Context? = null,
) {
    constructor(context: Context) : this(
        backend = AndroidPkceSessionBackend(context.applicationContext),
        appContext = context.applicationContext,
    )

    internal interface PkceSessionBackend {
        fun currentOwnerId(): String
        fun hasEncryptedSession(ownerId: String): Boolean
        fun readEncryptedSession(ownerId: String): JSONObject?
        fun writeEncryptedSession(ownerId: String, session: JSONObject): Boolean
        fun clearEncryptedSession(ownerId: String)
        fun resolveCodexHomes(expectedOwnerId: String): ResolvedCodexHomes
    }

    data class ResolvedCodexHomes(
        val homes: List<File>,
        val resolutionFailures: Map<File, String> = emptyMap(),
    )

    private class AndroidPkceSessionBackend(
        private val appContext: Context,
    ) : PkceSessionBackend {
        override fun currentOwnerId(): String = Companion.currentOwnerId(appContext)

        private fun prefsForOwner(ownerId: String): SharedPreferences =
            appContext.getSharedPreferences(prefsNameForOwner(ownerId), Context.MODE_PRIVATE)

        private fun keyForOwner(ownerId: String): Key {
            val alias = keyAliasForOwner(ownerId)
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return ks.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
                generateKey()
            }
        }

        override fun hasEncryptedSession(ownerId: String): Boolean =
            prefsForOwner(ownerId).contains(SESSION_PREF_KEY)

        override fun readEncryptedSession(ownerId: String): JSONObject? = runCatching {
            val encoded = prefsForOwner(ownerId).getString(SESSION_PREF_KEY, null) ?: return@runCatching null
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            if (data.size <= 12) return@runCatching null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyForOwner(ownerId), GCMParameterSpec(128, data.copyOf(12)))
            val parsed = JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
            val storedOwner = parsed.optString("owner_id").trim()
            if (storedOwner.isNotEmpty() && storedOwner != ownerId) return@runCatching null
            parsed
        }.getOrNull()

        override fun writeEncryptedSession(ownerId: String, session: JSONObject): Boolean {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keyForOwner(ownerId))
            val encrypted = cipher.iv + cipher.doFinal(session.toString().toByteArray(Charsets.UTF_8))
            return prefsForOwner(ownerId)
                .edit()
                .putString(SESSION_PREF_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .commit()
        }

        override fun clearEncryptedSession(ownerId: String) {
            runCatching { prefsForOwner(ownerId).edit().clear().commit() }
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(keyAliasForOwner(ownerId))
            }
        }

        override fun resolveCodexHomes(expectedOwnerId: String): ResolvedCodexHomes =
            resolveAllCodexHomesDetailed(appContext, expectedOwnerId)
    }

    companion object {
        // Complete before Android's 3-minute shortService limit.
        const val CALLBACK_TIMEOUT_MS = 170_000L
        const val RETURN_SCHEME = "ai.sol.next.signin"
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val ISSUER = "https://auth.openai.com"
        const val CALLBACK_URI = "http://127.0.0.1:1455/auth/callback"
        const val LOCAL_GUEST_OWNER_ID = "local_guest"
        private const val KEY_ALIAS_PREFIX = "sol.official.openai.pkce"
        private const val PREF_NAME_PREFIX = "sol_official_openai_session"
        private const val SESSION_PREF_KEY = "session"

        private val authCommitLock = Any()
        private val loginGeneration = AtomicLong(0L)
        private val _authRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val authRevision: kotlinx.coroutines.flow.StateFlow<Long> = _authRevision
        private val _lastAuthSyncResult = kotlinx.coroutines.flow.MutableStateFlow<AuthHomeSyncResult?>(null)
        val lastAuthSyncResult: kotlinx.coroutines.flow.StateFlow<AuthHomeSyncResult?> = _lastAuthSyncResult

        /** Returns the immutable active application account owner ID, or [LOCAL_GUEST_OWNER_ID] when signed out. */
        fun currentOwnerId(context: Context): String {
            val solApp = context.applicationContext as? ai.sol.next.SolNextApp
            val uid = runCatching { solApp?.auth?.account?.value?.uid?.trim() }.getOrNull()
            return if (!uid.isNullOrBlank()) uid else LOCAL_GUEST_OWNER_ID
        }

        internal fun currentLoginGeneration(): Long = loginGeneration.get()

        internal fun ownerHash(ownerId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(ownerId.toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        internal fun prefsNameForOwner(ownerId: String): String =
            "${PREF_NAME_PREFIX}_${ownerHash(ownerId)}"

        internal fun keyAliasForOwner(ownerId: String): String =
            "${KEY_ALIAS_PREFIX}.${ownerHash(ownerId)}"

        /**
         * Invalidates all in-flight PKCE logins/refreshes/retries and clears in-memory sync banners
         * whenever the application account signs out or switches so Account B can never inherit
         * Account A's official ChatGPT session or sync state.
         */
        fun onAppAccountChanged(@Suppress("UNUSED_PARAMETER") context: Context? = null) {
            synchronized(authCommitLock) {
                loginGeneration.incrementAndGet()
                SolOfficialSkydiveService.clearIdleStatus()
                _lastAuthSyncResult.value = null
                _authRevision.value += 1L
            }
        }

        /**
         * Returns true when the current application account has an official ChatGPT OAuth session
         * either from its owner-scoped `SolOpenAiPkceLogin` store OR from its own Codex `auth.json`.
         */
        fun hasOfficialChatGptAuth(context: Context): Boolean =
            SolOpenAiPkceLogin(context).hasOfficialAuth()

        /**
         * Resolves all expected Codex homes for the current application account — both Codex Web
         * (`.codex`) when signed in and native Codex CLI (`runtimeHome()`) — explicitly recording
         * any home-resolution failure so partial failures are never silently dropped.
         */
        fun resolveAllCodexHomesDetailed(
            context: Context,
            expectedOwnerId: String? = null,
        ): ResolvedCodexHomes {
            val solApp = context.applicationContext as? ai.sol.next.SolNextApp
                ?: return ResolvedCodexHomes(
                    homes = emptyList(),
                    resolutionFailures = mapOf(File("codex_home_unresolved") to "Application context is not SolNextApp"),
                )
            val currentUid = runCatching { solApp.auth.account.value?.uid?.trim().orEmpty() }.getOrDefault("")
            val activeOwner = if (currentUid.isNotEmpty()) currentUid else LOCAL_GUEST_OWNER_ID
            if (expectedOwnerId != null && activeOwner != expectedOwnerId) {
                return ResolvedCodexHomes(
                    homes = emptyList(),
                    resolutionFailures = mapOf(
                        File("codex_home_owner_mismatch") to "Account changed while resolving Codex homes",
                    ),
                )
            }
            val homes = mutableListOf<File>()
            val failures = LinkedHashMap<File, String>()
            if (currentUid.isNotEmpty()) {
                val webOwnerHash = MessageDigest.getInstance("SHA-256")
                    .digest(currentUid.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                val fallbackWebHome = File(File(File(solApp.noBackupFilesDir, "codex-web"), webOwnerHash), ".codex")
                runCatching {
                    val webHome = ai.sol.next.bridge.SolEmbeddedAgentRuntime.webHome(solApp.noBackupFilesDir, currentUid)
                    File(webHome, ".codex")
                }.onSuccess { homes += it }
                    .onFailure { err ->
                        val msg = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                        failures[fallbackWebHome] = "web_home_resolution_failed: $msg"
                    }
            }
            val cliOwnerHash = ownerHash(currentUid)
            val fallbackCliHome = File(File(File(File(solApp.noBackupFilesDir, "codex-native"), cliOwnerHash), "home"), ".codex")
            runCatching {
                ai.sol.next.bridge.SolCodexExtensions(solApp).runtimeHome()
            }.onSuccess { homes += it }
                .onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    failures[fallbackCliHome] = "cli_home_resolution_failed: $msg"
                }
            val deduped = dedupeHomes(homes)
            if (deduped.isEmpty() && failures.isEmpty()) {
                failures[File("codex_home_unresolved")] = "No Codex home directory resolved"
            }
            return ResolvedCodexHomes(homes = deduped, resolutionFailures = failures)
        }

        /**
         * Resolves all Codex homes for the current user — both Codex Web (`.codex`) and native
         * Codex CLI (`runtimeHome()`) — deduplicated by canonical path.
         */
        fun resolveAllCodexHomes(context: Context): List<File> =
            resolveAllCodexHomesDetailed(context).homes

        internal fun dedupeHomes(homes: List<File>): List<File> {
            val map = LinkedHashMap<String, File>()
            for (dir in homes) {
                val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
                map.putIfAbsent(key, dir)
            }
            return map.values.toList()
        }

        private fun applyOwnerOnlyPermissions(file: File) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
        }

        /**
         * Atomically writes the official ChatGPT PKCE token into `<codexHome>/auth.json` with
         * owner-only (`0600`) permissions so Codex CLI, Codex Web, and Official Native Skydive
         * share one official sign-in seamlessly.
         */
        fun writeCodexAuthJson(
            codexHome: File,
            credentials: SolChatCredentials,
            idToken: String = "",
            refreshToken: String = "",
        ) {
            if (codexHome.exists() && !codexHome.isDirectory) {
                throw java.io.IOException("Codex home path is not a directory: ${codexHome.path}")
            }
            if (!codexHome.exists() && !codexHome.mkdirs() && !codexHome.isDirectory) {
                throw java.io.IOException("Failed to create Codex home directory: ${codexHome.path}")
            }
            val tokens = JSONObject()
                .put("access_token", credentials.token)
                .put("refresh_token", refreshToken)
            if (idToken.isNotBlank()) tokens.put("id_token", idToken)
            if (!credentials.accountId.isNullOrBlank()) tokens.put("account_id", credentials.accountId)
            val root = JSONObject()
                .put("auth_mode", "chatgpt")
                .put("tokens", tokens)
                .put("last_refresh", java.time.Instant.now().toString())
            val target = File(codexHome, "auth.json")
            val tmp = File(codexHome, ".auth.json.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(root.toString(2), Charsets.UTF_8)
                applyOwnerOnlyPermissions(tmp)
                try {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Throwable) {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                applyOwnerOnlyPermissions(target)
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }

        /** Atomically mirrors official ChatGPT credentials into all unique [codexHomes], preserving any [resolutionFailures]. */
        fun writeCodexAuthJsonToAll(
            codexHomes: List<File>,
            credentials: SolChatCredentials,
            idToken: String = "",
            refreshToken: String = "",
            ownerId: String = LOCAL_GUEST_OWNER_ID,
            resolutionFailures: Map<File, String> = emptyMap(),
        ): AuthHomeSyncResult {
            val succeeded = mutableListOf<File>()
            val failed = LinkedHashMap<File, String>()
            failed.putAll(resolutionFailures)
            dedupeHomes(codexHomes).forEach { home ->
                runCatching { writeCodexAuthJson(home, credentials, idToken, refreshToken) }
                    .onSuccess { succeeded += home }
                    .onFailure { err ->
                        failed[home] = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    }
            }
            return AuthHomeSyncResult(
                succeededHomes = succeeded,
                failedHomes = failed,
                ownerId = ownerId,
            )
        }

        /** Mirrors official ChatGPT credentials into all resolved Codex homes for [context] and updates [lastAuthSyncResult]. */
        fun writeCodexAuthJsonToAll(
            context: Context,
            credentials: SolChatCredentials,
            idToken: String = "",
            refreshToken: String = "",
        ): AuthHomeSyncResult = synchronized(authCommitLock) {
            val owner = currentOwnerId(context)
            val resolved = resolveAllCodexHomesDetailed(context, expectedOwnerId = owner)
            syncTokensToHomesLocked(
                resolved = resolved,
                credentials = credentials,
                idToken = idToken,
                refreshToken = refreshToken,
                ownerId = owner,
            )
        }

        /** Internal helper that syncs tokens into [codexHomes] and updates [lastAuthSyncResult]. */
        internal fun syncTokensToHomes(
            codexHomes: List<File>,
            credentials: SolChatCredentials,
            idToken: String = "",
            refreshToken: String = "",
            ownerId: String = LOCAL_GUEST_OWNER_ID,
            resolutionFailures: Map<File, String> = emptyMap(),
        ): AuthHomeSyncResult = synchronized(authCommitLock) {
            syncTokensToHomesLocked(
                resolved = ResolvedCodexHomes(homes = codexHomes, resolutionFailures = resolutionFailures),
                credentials = credentials,
                idToken = idToken,
                refreshToken = refreshToken,
                ownerId = ownerId,
            )
        }

        private fun syncTokensToHomesLocked(
            resolved: ResolvedCodexHomes,
            credentials: SolChatCredentials,
            idToken: String,
            refreshToken: String,
            ownerId: String,
        ): AuthHomeSyncResult {
            val result = writeCodexAuthJsonToAll(
                codexHomes = resolved.homes,
                credentials = credentials,
                idToken = idToken,
                refreshToken = refreshToken,
                ownerId = ownerId,
                resolutionFailures = resolved.resolutionFailures,
            )
            _lastAuthSyncResult.value = result
            return result
        }

        /**
         * Re-syncs the current account's authoritative saved official session to all expected Codex homes
         * under serialized owner+generation validation, updating [lastAuthSyncResult].
         */
        fun retrySyncCodexAuthHomes(context: Context): AuthHomeSyncResult =
            SolOpenAiPkceLogin(context).retrySyncSavedSession()

        internal fun clearLastAuthSyncResult() {
            synchronized(authCommitLock) {
                _lastAuthSyncResult.value = null
            }
        }

        /**
         * Deletes `<codexHome>/auth.json` ONLY if its `auth_mode` is `"chatgpt"`,
         * leaving API-key-only or other custom Codex auth configs untouched.
         */
        fun clearChatGptAuthJson(codexHome: File): Boolean {
            val target = File(codexHome, "auth.json")
            if (!target.isFile) return false
            val parsed = runCatching { JSONObject(target.readText(Charsets.UTF_8)) }.getOrNull() ?: return false
            val mode = parsed.optString("auth_mode").trim()
            if (!mode.equals("chatgpt", ignoreCase = true)) return false
            return runCatching { target.delete() }.getOrDefault(false)
        }

        /** Generates an RFC 7636 S256 PKCE code challenge from [verifier]. */
        fun generateCodeChallenge(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /** Builds the official OAuth authorize URL cleanly (pure JVM testable). */
        fun buildAuthorizeUrl(
            state: String,
            codeChallenge: String,
            switching: Boolean = false,
            currentWorkspaceId: String? = null,
        ): String {
            val params = LinkedHashMap<String, String>()
            if (switching) {
                params["prompt"] = "select_account"
                if (!currentWorkspaceId.isNullOrBlank()) {
                    params["current_workspace_id"] = currentWorkspaceId
                }
            }
            params["response_type"] = "code"
            params["client_id"] = CLIENT_ID
            params["redirect_uri"] = CALLBACK_URI
            params["scope"] = "openid profile email offline_access"
            params["state"] = state
            params["code_challenge"] = codeChallenge
            params["code_challenge_method"] = "S256"
            params["id_token_add_organizations"] = "true"
            params["codex_cli_simplified_flow"] = "true"
            params["originator"] = "codex-go"
            val qs = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            return "$ISSUER/oauth/authorize?$qs"
        }

        /** Parses an HTTP request line `GET /auth/callback?code=...&state=... HTTP/1.1`. */
        fun parseCallbackRequestLine(requestLine: String, expectedState: String): CallbackParseResult {
            if (!requestLine.startsWith("GET /auth/callback?")) return CallbackParseResult.Ignore
            val pathAndQuery = requestLine.split(" ").getOrNull(1) ?: return CallbackParseResult.Ignore
            val query = pathAndQuery.substringAfter('?', "")
            val params = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val key = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                    val value = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    params[key] = value
                }
            }
            if (params["state"] != expectedState) return CallbackParseResult.Ignore
            val error = params["error"]
            val code = params["code"]?.takeIf { it.isNotBlank() && error == null }
            return if (code != null) CallbackParseResult.Success(code) else CallbackParseResult.Denied
        }
    }

    data class AuthHomeSyncResult(
        val succeededHomes: List<File>,
        val failedHomes: Map<File, String>,
        val ownerId: String = LOCAL_GUEST_OWNER_ID,
    ) {
        val allSucceeded: Boolean get() = failedHomes.isEmpty() && succeededHomes.isNotEmpty()
    }

    sealed class CallbackParseResult {
        data object Ignore : CallbackParseResult()
        data class Success(val code: String) : CallbackParseResult()
        data object Denied : CallbackParseResult()
    }

    class Denied : Exception("官方账号登录已取消")
    internal class SignInRequired(message: String) : IllegalStateException(message)
    class AccountChangedException : IllegalStateException("应用账号已切换，已中止本次官方账号同步")
    class ExchangeFailed(val status: Int) : Exception("官方令牌交换失败 (HTTP $status)")

    private data class LoginStartBundle(
        val capturedOwner: String,
        val capturedGen: Long,
        val state: String,
        val verifier: String,
        val authUrl: Uri,
        val explicitTargets: List<File>,
    )

    val signedIn: Boolean get() = backend.hasEncryptedSession(backend.currentOwnerId())

    internal fun ensureDesktopLogin(home: File, owner: String, generation: Long) = synchronized(authCommitLock) {
        if (!isCommitScopeCurrentLocked(owner, generation)) throw AccountChangedException()
        if (home.canonicalFile !in backend.resolveCodexHomes(owner).homes.map { it.canonicalFile } ||
            !isCommitScopeCurrentLocked(owner, generation)) throw AccountChangedException()
        val last = lastAuthSyncResult.value?.takeIf { it.ownerId == owner }
        // A failed workspace switch can leave a well-formed file belonging to the old
        // workspace after a process restart. Preserve a newer CLI refresh for the same workspace.
        val expected = backend.readEncryptedSession(owner)?.let { SolChatCredentials.stored(it).accountId }
        val target = File(home, "auth.json")
        val valid = target.isFile && target.length() in 1L..131_072L && runCatching {
            val file = JSONObject(target.readText())
            val tokens = file.getJSONObject("tokens")
            file.optString("auth_mode") == "chatgpt" &&
                (tokens.opt("access_token") as? String)?.isNotBlank() == true &&
                (expected == null || SolChatCredentials.stored(tokens).accountId == expected)
        }.getOrDefault(false)
        if (!valid || last?.failedHomes?.containsKey(home) == true) {
            val result = retrySyncSavedSession(owner, generation)
            if (home !in result.succeededHomes) throw SignInRequired("请重新登录 ChatGPT 或重试同步")
        }
    }

    internal fun hasOfficialAuth(): Boolean {
        val owner = backend.currentOwnerId()
        return backend.hasEncryptedSession(owner) || readCodexOfficialAuthJson(owner) != null
    }

    /**
     * Checks the specified owner's Codex web home (`codex-web/<uid>/.codex/auth.json`) and native
     * CLI home (`codex-native/<uid>/home/.codex/auth.json`) for an official ChatGPT OAuth `auth.json`.
     */
    internal fun readCodexOfficialAuthJson(ownerId: String = backend.currentOwnerId()): JSONObject? {
        val candidates = backend.resolveCodexHomes(ownerId).homes.map { File(it, "auth.json") }
        for (file in candidates) {
            if (!file.isFile || file.length() <= 0L || file.length() > 131_072L) continue
            val parsed = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            val mode = parsed.optString("auth_mode").lowercase()
            val tokens = parsed.optJSONObject("tokens")
            val accessToken = tokens?.optString("access_token").orEmpty().trim()
            val refreshToken = tokens?.optString("refresh_token").orEmpty().trim()
            if ((mode == "chatgpt" || mode.isEmpty()) && accessToken.isNotBlank() &&
                SolChatCredentials.extractWorkspaceId(accessToken) != null ||
                (mode == "chatgpt" && (accessToken.isNotBlank() || refreshToken.isNotBlank()))
            ) {
                val expMs = decodeJwtExpiryMs(accessToken)
                    ?: if (accessToken.isNotBlank()) System.currentTimeMillis() + 15 * 60_000L else 0L
                return JSONObject()
                    .put("access_token", accessToken)
                    .put("refresh_token", refreshToken)
                    .put("id_token", tokens?.optString("id_token").orEmpty())
                    .put("account_id", tokens?.optString("account_id").orEmpty().ifBlank { SolChatCredentials.extractWorkspaceId(accessToken) })
                    .put("expires", expMs)
            }
        }
        return null
    }

    private fun decodeJwtExpiryMs(jwt: String): Long? = runCatching {
        val parts = jwt.split('.')
        if (parts.size < 2) return null
        val payload = String(java.util.Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
        val expSec = JSONObject(payload).optLong("exp", 0L)
        if (expSec > 0L) expSec * 1000L else null
    }.getOrNull()

    fun currentWorkspaceId(): String? = currentWorkspaceIdForOwner(backend.currentOwnerId())

    private fun currentWorkspaceIdForOwner(ownerId: String): String? = runCatching {
        SolChatCredentials.stored(readSessionForOwner(ownerId)).accountId
    }.getOrNull()

    internal fun captureCommitScope(): Pair<String, Long> = synchronized(authCommitLock) {
        backend.currentOwnerId() to loginGeneration.get()
    }

    private fun isCommitScopeCurrentLocked(capturedOwner: String, capturedGen: Long): Boolean =
        backend.currentOwnerId() == capturedOwner && loginGeneration.get() == capturedGen

    fun signOut(codexHomesToClear: List<File> = emptyList()) {
        synchronized(authCommitLock) {
            val owner = backend.currentOwnerId()
            loginGeneration.incrementAndGet()
            SolOfficialSkydiveService.clearIdleStatus()
            backend.clearEncryptedSession(owner)
            (appContext?.applicationContext as? ai.sol.next.SolNextApp)?.settings?.let {
                if (it.usesCodexSubscription(owner)) it.selectCodexSubscription(null)
            }
            val homes = if (codexHomesToClear.isNotEmpty()) {
                codexHomesToClear
            } else {
                backend.resolveCodexHomes(owner).homes
            }
            dedupeHomes(homes).forEach { home ->
                runCatching { clearChatGptAuthJson(home) }
            }
            _lastAuthSyncResult.value = null
            _authRevision.value += 1L
        }
    }

    /**
     * Re-syncs the authoritative session stored in [capturedOwner]'s owner-scoped encrypted store to
     * all expected Codex homes. Never falls back to comparing expiry across on-disk `auth.json` files
     * so an older stale home token can never overwrite a newer workspace switch.
     */
    internal fun retrySyncSavedSession(
        capturedOwner: String = backend.currentOwnerId(),
        capturedGen: Long = loginGeneration.get(),
    ): AuthHomeSyncResult = synchronized(authCommitLock) {
        if (!isCommitScopeCurrentLocked(capturedOwner, capturedGen)) {
            return@synchronized AuthHomeSyncResult(
                succeededHomes = emptyList(),
                failedHomes = mapOf(File("codex_home_aborted") to "Account changed before retry sync"),
                ownerId = capturedOwner,
            )
        }
        val resolved = backend.resolveCodexHomes(capturedOwner)
        val session = backend.readEncryptedSession(capturedOwner)
        if (session == null) {
            val msg = "未找到已保存的官方会话，请重新登录"
            val failedMap = LinkedHashMap<File, String>().apply {
                putAll(resolved.resolutionFailures)
                resolved.homes.forEach { put(it, msg) }
                if (isEmpty()) put(File("codex_home_no_session"), msg)
            }
            val result = AuthHomeSyncResult(
                succeededHomes = emptyList(),
                failedHomes = failedMap,
                ownerId = capturedOwner,
            )
            _lastAuthSyncResult.value = result
            return@synchronized result
        }
        val creds = runCatching { SolChatCredentials.stored(session) }.getOrElse { err ->
            val msg = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
            val failedMap = LinkedHashMap<File, String>().apply {
                putAll(resolved.resolutionFailures)
                resolved.homes.forEach { put(it, msg) }
                if (isEmpty()) put(File("codex_home_invalid_session"), msg)
            }
            val result = AuthHomeSyncResult(
                succeededHomes = emptyList(),
                failedHomes = failedMap,
                ownerId = capturedOwner,
            )
            _lastAuthSyncResult.value = result
            return@synchronized result
        }
        syncTokensToHomesLocked(
            resolved = resolved,
            credentials = creds,
            idToken = session.optString("id_token"),
            refreshToken = session.optString("refresh_token"),
            ownerId = capturedOwner,
        )
    }

    private fun randomToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    suspend fun login(
        switching: Boolean = false,
        codexHomeToSync: File? = null,
        codexHomesToSync: List<File> = emptyList(),
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
        awaitReturn: suspend () -> Unit = {},
    ): SolChatCredentials {
        val start = withContext(Dispatchers.IO) {
            val (owner, gen) = captureCommitScope()
            val st = randomToken()
            val ver = randomToken()
            val ch = generateCodeChallenge(ver)
            val ws = if (switching) currentWorkspaceIdForOwner(owner) else null
            val url = Uri.parse(buildAuthorizeUrl(st, ch, switching, ws))
            val explicit = buildList {
                if (codexHomeToSync != null) add(codexHomeToSync)
                addAll(codexHomesToSync)
            }
            LoginStartBundle(owner, gen, st, ver, url, explicit)
        }
        val ctx = appContext
        if (ctx != null) SolSignInKeepAliveService.start(ctx)
        try {
            val code = withContext(Dispatchers.IO) {
                receiveCode(start.authUrl, start.state, openBrowser)
            }
            // Close the loopback socket before awaiting app foreground so DNS resumes cleanly.
            awaitReturn()
            return withContext(Dispatchers.IO) {
                exchangeAndCommit(
                    capturedOwner = start.capturedOwner,
                    capturedGen = start.capturedGen,
                    fields = mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to CALLBACK_URI,
                        "code_verifier" to start.verifier,
                    ),
                    refreshing = null,
                    explicitCodexHomes = start.explicitTargets,
                )
            }
        } finally {
            if (ctx != null) SolSignInKeepAliveService.stop(ctx)
        }
    }

    private suspend fun receiveCode(
        url: Uri,
        state: String,
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
    ): String {
        ServerSocket().use { server ->
            server.reuseAddress = true
            server.bind(InetSocketAddress("127.0.0.1", 1455))
            val autoReturn = openBrowser(url) { runCatching { server.close() } }
            val until = SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS
            while (SystemClock.elapsedRealtime() < until) {
                val connection = try {
                    server.soTimeout = (until - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                    server.accept()
                } catch (failure: SocketException) {
                    if (server.isClosed) throw Denied()
                    throw failure
                }
                connection.use client@{ socket ->
                    socket.soTimeout = 3000
                    val line = runCatching {
                        val input = socket.getInputStream().buffered()
                        buildString {
                            while (length < 16384 && SystemClock.elapsedRealtime() < until) {
                                val c = input.read()
                                if (c < 0 || c == 10) break
                                if (c != 13) append(c.toChar())
                            }
                        }
                    }.getOrNull() ?: return@client
                    when (val parsed = parseCallbackRequestLine(line, state)) {
                        CallbackParseResult.Ignore -> return@client
                        CallbackParseResult.Denied -> {
                            writeBrowserResponse(socket.getOutputStream(), autoReturn, "登录已取消，可返回 codex go。")
                            throw Denied()
                        }
                        is CallbackParseResult.Success -> {
                            writeBrowserResponse(socket.getOutputStream(), autoReturn, "官方账号登录成功，正在返回 codex go…")
                            return parsed.code
                        }
                    }
                }
            }
            throw SocketTimeoutException("官方登录超时，请重试")
        }
    }

    private fun writeBrowserResponse(output: java.io.OutputStream, autoReturn: Boolean, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val status = if (autoReturn) "302 Found\r\nLocation: $RETURN_SCHEME://complete" else "200 OK"
        runCatching {
            output.write(
                (
                    "HTTP/1.1 $status\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Referrer-Policy: no-referrer\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Connection: close\r\n" +
                        "Content-Length: ${body.size}\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8),
            )
            output.write(body)
            output.flush()
        }
    }

    /**
     * Reads the authoritative session for [ownerId]. When the owner-scoped encrypted store has a
     * saved session, it is always authoritative (never overridden by an older or longer-expiry token
     * lingering in an un-synced Codex home). Falls back to reading this owner's Codex `auth.json`
     * only when no PKCE-saved session exists yet.
     */
    private fun readSessionForOwner(ownerId: String): JSONObject {
        val storedObj = backend.readEncryptedSession(ownerId)
        if (storedObj != null) return storedObj
        return readCodexOfficialAuthJson(ownerId) ?: throw SignInRequired("请先登录官方账号")
    }

    fun access(
        refresh: Boolean = false,
        codexHomeToSync: File? = null,
        codexHomesToSync: List<File> = emptyList(),
        expectedScope: Pair<String, Long>? = null,
    ): SolChatCredentials {
        val (capturedOwner, capturedGen, credentials, refreshToken) = synchronized(authCommitLock) {
            if (expectedScope != null && !isCommitScopeCurrentLocked(expectedScope.first, expectedScope.second)) {
                throw AccountChangedException()
            }
            val owner = backend.currentOwnerId()
            val gen = loginGeneration.get()
            val auth = readSessionForOwner(owner)
            val creds = SolChatCredentials.stored(auth)
            if (!refresh && auth.optLong("expires", 0L) > System.currentTimeMillis() + 60_000L) {
                return creds
            }
            val rtok = auth.optString("refresh_token").ifBlank {
                throw SignInRequired("会话已过期，请重新登录官方账号")
            }
            AccessRefreshBundle(owner, gen, creds, rtok)
        }
        val explicitTargets = buildList {
            if (codexHomeToSync != null) add(codexHomeToSync)
            addAll(codexHomesToSync)
        }
        return exchangeAndCommit(
            capturedOwner = capturedOwner,
            capturedGen = capturedGen,
            fields = mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken),
            refreshing = credentials,
            explicitCodexHomes = explicitTargets,
        )
    }

    private data class AccessRefreshBundle(
        val capturedOwner: String,
        val capturedGen: Long,
        val credentials: SolChatCredentials,
        val refreshToken: String,
    )

    private fun exchangeAndCommit(
        capturedOwner: String,
        capturedGen: Long,
        fields: Map<String, String>,
        refreshing: SolChatCredentials?,
        explicitCodexHomes: List<File>,
    ): SolChatCredentials {
        synchronized(authCommitLock) {
            if (!isCommitScopeCurrentLocked(capturedOwner, capturedGen)) {
                throw AccountChangedException()
            }
        }
        val request = URL("$ISSUER/oauth/token").openConnection() as HttpsURLConnection
        val result = try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 10_000
            request.readTimeout = 15_000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = (fields + ("client_id" to CLIENT_ID)).entries.joinToString("&") { (k, v) ->
                "$k=${Uri.encode(v)}"
            }
            request.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = request.responseCode
            if (status != 200) throw ExchangeFailed(status)
            request.inputStream.use {
                JSONObject(it.readSkydiveUtf8(131_072))
            }
        } finally {
            request.disconnect()
        }
        return commitExchangedSession(
            capturedOwner = capturedOwner,
            capturedGen = capturedGen,
            tokenResponse = result,
            refreshing = refreshing,
            fallbackRefreshToken = fields["refresh_token"].orEmpty(),
            explicitCodexHomes = explicitCodexHomes,
        )
    }

    internal fun commitExchangedSession(
        capturedOwner: String,
        capturedGen: Long,
        tokenResponse: JSONObject,
        refreshing: SolChatCredentials? = null,
        fallbackRefreshToken: String = "",
        explicitCodexHomes: List<File> = emptyList(),
    ): SolChatCredentials {
        val access = SolChatCredentials.exchanged(tokenResponse, refreshing)
        val idToken = tokenResponse.optString("id_token")
        val refreshToken = tokenResponse.optString("refresh_token").ifEmpty { fallbackRefreshToken }
        val expiresAt = System.currentTimeMillis() + tokenResponse.optLong("expires_in", 3600L) * 1000L
        synchronized(authCommitLock) {
            if (!isCommitScopeCurrentLocked(capturedOwner, capturedGen)) {
                throw AccountChangedException()
            }
            val prevGen = backend.readEncryptedSession(capturedOwner)?.optLong("session_generation", 0L) ?: 0L
            val auth = JSONObject()
                .put("owner_id", capturedOwner)
                .put("session_generation", prevGen + 1L)
                .put("saved_at_ms", System.currentTimeMillis())
                .put("access_token", access.token)
                .put("account_id", access.accountId)
                .put("id_token", idToken)
                .put("refresh_token", refreshToken)
                .put("expires", expiresAt)
            check(backend.writeEncryptedSession(capturedOwner, auth)) {
                "Failed to persist official ChatGPT session"
            }
            if (refreshing == null) {
                loginGeneration.incrementAndGet()
                SolOfficialSkydiveService.clearIdleStatus()
            }
            val resolvedHomes = if (explicitCodexHomes.isNotEmpty()) {
                ResolvedCodexHomes(homes = dedupeHomes(explicitCodexHomes))
            } else {
                backend.resolveCodexHomes(capturedOwner)
            }
            syncTokensToHomesLocked(
                resolved = resolvedHomes,
                credentials = access,
                idToken = idToken,
                refreshToken = refreshToken,
                ownerId = capturedOwner,
            )
            _authRevision.value += 1L
            return access
        }
    }
}
