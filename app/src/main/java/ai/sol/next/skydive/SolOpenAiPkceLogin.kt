/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import android.content.Context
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/**
 * One-tap official OpenAI / ChatGPT / Codex public-client PKCE (`S256`) login on Android.
 *
 * Only the system browser / Chrome Custom Tab sees the login page. Tokens are encrypted at rest
 * with an AndroidKeyStore AES-256-GCM key and can optionally be mirrored into Codex CLI's local
 * `auth.json` so both Official Skydive real-time mode and embedded Codex CLI share one sign-in.
 */
class SolOpenAiPkceLogin(context: Context) {
    companion object {
        // Complete before Android's 3-minute shortService limit.
        const val CALLBACK_TIMEOUT_MS = 170_000L
        const val RETURN_SCHEME = "ai.sol.next.signin"
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val ISSUER = "https://auth.openai.com"
        const val CALLBACK_URI = "http://127.0.0.1:1455/auth/callback"
        private const val KEY_ALIAS = "sol.official.openai.pkce"
        private const val PREF_NAME = "sol_official_openai_session"
        private val _authRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val authRevision: kotlinx.coroutines.flow.StateFlow<Long> = _authRevision

        /**
         * Returns true when the user has an official ChatGPT OAuth session either from
         * `SolOpenAiPkceLogin` OR directly from Codex Desktop / CLI `auth.json` (`auth_mode=chatgpt`).
         */
        fun hasOfficialChatGptAuth(context: Context): Boolean {
            val login = SolOpenAiPkceLogin(context)
            return login.signedIn || login.readCodexOfficialAuthJson() != null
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

    sealed class CallbackParseResult {
        data object Ignore : CallbackParseResult()
        data class Success(val code: String) : CallbackParseResult()
        data object Denied : CallbackParseResult()
    }

    class Denied : Exception("官方账号登录已取消")
    class ExchangeFailed(val status: Int) : Exception("官方令牌交换失败 (HTTP $status)")

    private val appContext = context.applicationContext
    private val store = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    val signedIn: Boolean get() = store.contains("session")

    /**
     * Checks Codex web home (`codex-web/<uid>/.codex/auth.json`) and native CLI home (`codex-native/<uid>/home/.codex/auth.json`)
     * for an official ChatGPT OAuth `auth.json` written when the user signed in via official Codex/ChatGPT login.
     */
    internal fun readCodexOfficialAuthJson(): JSONObject? {
        val solApp = appContext as? ai.sol.next.SolNextApp ?: return null
        val uid = solApp.auth.account.value?.uid?.takeIf { it.isNotBlank() } ?: return null
        val candidates = buildList<File> {
            runCatching {
                val webHome = ai.sol.next.bridge.SolEmbeddedAgentRuntime.webHome(solApp.noBackupFilesDir, uid)
                add(File(File(webHome, ".codex"), "auth.json"))
            }
            runCatching {
                add(File(ai.sol.next.bridge.SolCodexExtensions(solApp).runtimeHome(), "auth.json"))
            }
        }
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
        val payload = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
        val expSec = JSONObject(payload).optLong("exp", 0L)
        if (expSec > 0L) expSec * 1000L else null
    }.getOrNull()

    fun currentWorkspaceId(): String? = runCatching {
        SolChatCredentials.stored(readSession()).accountId
    }.getOrNull()

    private fun key(): Key {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(KEY_ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    fun signOut() {
        store.edit().clear().apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
        _authRevision.value += 1L
    }

    private fun randomToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    suspend fun login(
        switching: Boolean = false,
        codexHomeToSync: File? = null,
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
        awaitReturn: suspend () -> Unit = {},
    ): SolChatCredentials {
        val state = randomToken()
        val verifier = randomToken()
        val challenge = generateCodeChallenge(verifier)
        val workspace = if (switching) currentWorkspaceId() else null
        val authUrl = Uri.parse(buildAuthorizeUrl(state, challenge, switching, workspace))
        SolSignInKeepAliveService.start(appContext)
        try {
            val code = withContext(Dispatchers.IO) {
                receiveCode(authUrl, state, openBrowser)
            }
            // Close the loopback socket before awaiting app foreground so DNS resumes cleanly.
            awaitReturn()
            return withContext(Dispatchers.IO) {
                exchange(
                    fields = mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to CALLBACK_URI,
                        "code_verifier" to verifier,
                    ),
                    refreshing = null,
                    codexHomeToSync = codexHomeToSync,
                )
            }
        } finally {
            SolSignInKeepAliveService.stop(appContext)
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

    private fun readSession(): JSONObject {
        val storedObj = runCatching {
            val encoded = store.getString("session", null) ?: return@runCatching null
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
        }.getOrNull()
        val codexObj = readCodexOfficialAuthJson()
        if (storedObj != null && codexObj != null) {
            val storedExp = storedObj.optLong("expires", 0L)
            val codexExp = codexObj.optLong("expires", 0L)
            return if (codexExp > storedExp + 60_000L) codexObj else storedObj
        }
        return storedObj ?: codexObj ?: throw IllegalStateException("请先登录官方账号")
    }

    fun access(refresh: Boolean = false, codexHomeToSync: File? = null): SolChatCredentials {
        val auth = readSession()
        val credentials = SolChatCredentials.stored(auth)
        if (!refresh && auth.optLong("expires", 0L) > System.currentTimeMillis() + 60_000L) {
            return credentials
        }
        val refreshToken = auth.optString("refresh_token").ifBlank {
            throw IllegalStateException("会话已过期，请重新登录官方账号")
        }
        return exchange(
            fields = mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken),
            refreshing = credentials,
            codexHomeToSync = codexHomeToSync,
        )
    }

    private fun exchange(
        fields: Map<String, String>,
        refreshing: SolChatCredentials?,
        codexHomeToSync: File?,
    ): SolChatCredentials {
        val request = URL("$ISSUER/oauth/token").openConnection() as HttpsURLConnection
        try {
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
            val result = request.inputStream.use {
                JSONObject(String(it.readNBytes(131_072), Charsets.UTF_8))
            }
            val access = SolChatCredentials.exchanged(result, refreshing)
            val idToken = result.optString("id_token")
            val refreshToken = result.optString("refresh_token").ifEmpty { fields["refresh_token"].orEmpty() }
            val expiresAt = System.currentTimeMillis() + result.optLong("expires_in", 3600L) * 1000L
            val auth = JSONObject()
                .put("access_token", access.token)
                .put("account_id", access.accountId)
                .put("id_token", idToken)
                .put("refresh_token", refreshToken)
                .put("expires", expiresAt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.iv + cipher.doFinal(auth.toString().toByteArray(Charsets.UTF_8))
            check(store.edit().putString("session", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
            if (codexHomeToSync != null) {
                runCatching { writeCodexAuthJson(codexHomeToSync, access, idToken, refreshToken) }
            }
            _authRevision.value += 1L
            return access
        } finally {
            request.disconnect()
        }
    }

    /** Mirrors the official PKCE token into Codex CLI's standard `auth.json` format so CLI tools reuse it seamlessly. */
    private fun writeCodexAuthJson(
        codexHome: File,
        credentials: SolChatCredentials,
        idToken: String,
        refreshToken: String,
    ) {
        codexHome.mkdirs()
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
        target.writeText(root.toString(2))
        runCatching {
            target.setReadable(false, false)
            target.setReadable(true, true)
            target.setWritable(false, false)
            target.setWritable(true, true)
        }
    }
}
