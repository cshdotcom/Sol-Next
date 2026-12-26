/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auth

import ai.sol.next.BuildConfig

import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.net.withAnonymousRegionHeader
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Production Cloud Account & Session Manager for Sol Next (`v9.3.0+`).
 *
 * Capabilities:
 * - **Unified Phone / Email + Password Registration & Login** against Sol's cloud auth service
 *   (`POST /register`, `POST /login`) with PBKDF2-HMAC-SHA256 server verification & anti-brute-force lockout.
 * - **Automatic Built-In DeepSeek Entitlement**: every authenticated user automatically unlocks
 *   free built-in DeepSeek V4.1 Flash (`plan = "free_deepseek"`) without configuring any API key.
 * - **Full Account Lifecycle**: `GET /me` silent session validation (retaining local encrypted session
 *   offline, revoking only on explicit HTTP `401`), `POST /password` password rotation,
 *   `POST /profile` display-name update, `POST /oauth` Google Sign-In token exchange,
 *   `POST /logout` remote revocation, and compliant `DELETE /account` permanent account deletion.
 * - **Hardware-Backed On-Device Persistence**: all local session state is encrypted via Android Keystore
 *   AES-256-GCM (`SolLocalCipher`).
 */
class SolAccountAuthManager internal constructor(
    private val prefs: SharedPreferences,
    cipherAlias: String = CIPHER_ALIAS,
    private val authBaseUrl: String = DEFAULT_AUTH_BASE_URL,
    private val httpClient: OkHttpClient = defaultAuthHttpClient(),
    private val appContext: Context? = null,
) {
    constructor(context: Context, authBaseUrl: String = DEFAULT_AUTH_BASE_URL) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        cipherAlias = CIPHER_ALIAS,
        authBaseUrl = authBaseUrl,
        appContext = context.applicationContext,
    )

    enum class AuthProvider(val code: String, val label: String, val enLabel: String) {
        PHONE("phone", "手机账号", "Phone"),
        EMAIL("email", "邮箱账号", "Email"),
        USERNAME("username", "用户名", "Username"),
        PASSCODE("passcode", "通行码", "Passcode"),
        WECHAT("wechat", "微信", "WeChat"),
        QQ("qq", "QQ", "QQ"),
        FEISHU("feishu", "飞书", "Feishu"),
        GOOGLE("google", "Google", "Google"),
        GITHUB("github", "GitHub", "GitHub");

        companion object {
            fun fromCode(raw: String?): AuthProvider =
                entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) } ?: PHONE
        }
    }

    data class AuthCapabilities(
        val phoneOtpReady: Boolean = false,
        val emailOtpReady: Boolean = false,
        val usernamePasswordReady: Boolean = false,
        val emailPasswordResetReady: Boolean = false,
        val quickPasscodeReady: Boolean = false,
        val wechatReady: Boolean = false,
        val qqReady: Boolean = false,
        val feishuReady: Boolean = false,
        val googleReady: Boolean = false,
        val googleWebReady: Boolean = false,
        val smsGatewayName: String = "",
        val githubReady: Boolean = false,
    ) {
        fun acceptsCodeFor(identifier: String, countryCode: String): Boolean {
            val parsed = parseIdentifier(identifier, countryCode) ?: return false
            if (parsed.isUsername) return false
            return if (parsed.isEmail) emailOtpReady else phoneOtpReady
        }
    }

    data class VerificationCodeResult(
        val ok: Boolean,
        val message: String,
        val cooldownSeconds: Int = 60,
        val statusCode: Int = 0,
    )

    enum class PasswordStrength(val level: Int, val label: String) {
        NONE(0, ""),
        WEAK(1, "弱"),
        MEDIUM(2, "中"),
        STRONG(3, "强"),
    }

    data class SolUserAccount(
        val uid: String,
        val provider: AuthProvider,
        val displayName: String,
        val phoneMasked: String = "",
        val email: String = "",
        val avatarInitial: String = "S",
        val loggedInAtMs: Long = System.currentTimeMillis(),
        val sessionToken: String = "",
        val plan: String = PLAN_FREE_DEEPSEEK,
        val entitlements: List<String> = listOf(ENTITLEMENT_DEEPSEEK_FLASH),
        val hasPassword: Boolean = provider == AuthProvider.PHONE || provider == AuthProvider.EMAIL || provider == AuthProvider.USERNAME,
    ) {
        val hasFreeDeepseekEntitlement: Boolean
            get() = plan.isNotBlank() || entitlements.isNotEmpty()

        val requiresPasswordForAccountChanges: Boolean
            get() = (provider == AuthProvider.PHONE || provider == AuthProvider.EMAIL || provider == AuthProvider.USERNAME) && hasPassword
    }

    data class AuthActionResult(
        val ok: Boolean,
        val message: String,
        val account: SolUserAccount? = null,
        val statusCode: Int = 0,
        val generatedPasscode: String = "",
    )

    internal data class NormalizedIdentifier(
        val canonical: String,
        val isEmail: Boolean,
        val rawDigits: String = "",
        val countryCode: String = "+86",
        val isUsername: Boolean = false,
        val username: String = "",
    )

    private val cipher = SolLocalCipher(cipherAlias)
    private val accountLock = Any()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun activeLanguage(): ai.sol.next.i18n.SolLanguage? {
        val app = appContext?.applicationContext as? ai.sol.next.SolNextApp ?: return null
        return ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
    }

    private fun tr(zh: String, en: String): String {
        val lang = activeLanguage()
        return if (lang != null) {
            ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(lang, zh, en)
        } else {
            ai.sol.next.i18n.SolLabels.show(zh)
        }
    }

    private fun providerDisplayLabel(provider: AuthProvider): String = tr(provider.label, provider.enLabel)

    private val _account = MutableStateFlow(loadPersistedAccount())
    val account: StateFlow<SolUserAccount?> = _account.asStateFlow()

    private val _pendingPasscodeBackup = MutableStateFlow<String?>(null)
    /** Holds a newly created one-time recovery passcode in memory until the user confirms saving it. */
    val pendingPasscodeBackup: StateFlow<String?> = _pendingPasscodeBackup.asStateFlow()

    fun clearPendingPasscodeBackup() {
        _pendingPasscodeBackup.value = null
    }

    val isSignedIn: Boolean get() = _account.value != null

    /** Returns the active Bearer session token, or empty string when signed out. */
    fun sessionToken(): String = synchronized(accountLock) { _account.value?.sessionToken.orEmpty() }

    /** Registers a new account with phone/email + password and signs the user in immediately. */
    suspend fun registerWithPassword(
        identifier: String,
        password: String,
        confirmPassword: String,
        displayName: String = "",
        countryCode: String = "+86",
    ): AuthActionResult = signIn {
        val parsed = parseIdentifier(identifier, countryCode)
            ?: return@signIn AuthActionResult(false, invalidIdentifierMessage(identifier, countryCode, activeLanguage()))
        if (password.length < MIN_PASSWORD_LENGTH) {
            return@signIn AuthActionResult(
                false,
                tr("密码长度至少为 %d 位字符", "Password must be at least %d characters").replace("%d", MIN_PASSWORD_LENGTH.toString()),
            )
        }
        if (password.length > MAX_PASSWORD_LENGTH) {
            return@signIn AuthActionResult(
                false,
                tr("密码长度不能超过 %d 位", "Password cannot exceed %d characters").replace("%d", MAX_PASSWORD_LENGTH.toString()),
            )
        }
        if (password != confirmPassword) {
            return@signIn AuthActionResult(false, tr("两次输入的密码不一致，请核对后重试", "Passwords do not match. Please check and retry."))
        }
        val cleanDisplay = displayName.trim().take(24)
        val wireIdentifier = if (parsed.isUsername) parsed.username else parsed.canonical
        val body = buildJsonObject {
            put("identifier", wireIdentifier)
            put("password", password)
            if (cleanDisplay.isNotEmpty()) {
                put("display_name", cleanDisplay)
            }
        }
        executeAuthAccountRequest(
            path = "/register",
            method = "POST",
            bodyJson = body,
            parsedIdentifier = parsed,
            fallbackDisplayName = cleanDisplay,
            successMessage = tr("✓ 注册并登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Account created and signed in. Connect your own or local models anytime."),
        )
    }

    /** Logs into an existing account with phone/email + password. */
    suspend fun loginWithPassword(
        identifier: String,
        password: String,
        countryCode: String = "+86",
    ): AuthActionResult = signIn {
        val parsed = parseIdentifier(identifier, countryCode)
            ?: return@signIn AuthActionResult(false, invalidIdentifierMessage(identifier, countryCode, activeLanguage()))
        if (password.isEmpty()) {
            return@signIn AuthActionResult(false, tr("请输入登录密码", "Please enter your password"))
        }
        val wireIdentifier = if (parsed.isUsername) parsed.username else parsed.canonical
        val body = buildJsonObject {
            put("identifier", wireIdentifier)
            put("password", password)
        }
        executeAuthAccountRequest(
            path = "/login",
            method = "POST",
            bodyJson = body,
            parsedIdentifier = parsed,
            fallbackDisplayName = "",
            successMessage = tr("✓ 登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in. Connect your own or local models anytime."),
        )
    }

    /** Changes the signed-in user's password and rotates to the newly issued cloud session token. */
    suspend fun changePassword(
        oldPassword: String,
        newPassword: String,
        confirmPassword: String,
    ): AuthActionResult = withContext(Dispatchers.IO) {
        val current = synchronized(accountLock) { _account.value }
            ?: return@withContext AuthActionResult(false, tr("请先登录账号", "Please sign in first"))
        val requestToken = current.sessionToken
        if (requestToken.isBlank()) {
            return@withContext AuthActionResult(false, tr("当前登录状态已失效，请重新登录", "Session expired. Please sign in again."))
        }
        if (oldPassword.isEmpty()) {
            return@withContext AuthActionResult(false, tr("请输入当前原密码", "Please enter your current password"))
        }
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            return@withContext AuthActionResult(
                false,
                tr("新密码长度至少为 %d 位字符", "New password must be at least %d characters").replace("%d", MIN_PASSWORD_LENGTH.toString()),
            )
        }
        if (newPassword != confirmPassword) {
            return@withContext AuthActionResult(false, tr("两次输入的新密码不一致", "New passwords do not match"))
        }
        if (newPassword == oldPassword) {
            return@withContext AuthActionResult(false, tr("新密码不能与原密码相同", "New password must differ from current password"))
        }
        val body = buildJsonObject {
            put("old_password", oldPassword)
            put("new_password", newPassword)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/password",
            method = "POST",
            bearerToken = requestToken,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@withContext AuthActionResult(false, tr("网络异常，无法连接认证服务修改密码", "Network error. Unable to reach authentication service."), statusCode = code)
        }
        val ok = code in 200..299 && (obj.bool("ok") != false)
        if (!ok) {
            val msg = extractServerMessage(obj, code, default401 = tr("原密码不正确，请重新输入", "Current password is incorrect. Please try again."))
            return@withContext AuthActionResult(false, msg, statusCode = code)
        }
        val newToken = obj.str("token").ifBlank { requestToken }
        val committed = synchronized(accountLock) {
            val latest = _account.value
            if (latest == null || latest.sessionToken != requestToken) {
                null
            } else {
                val updated = latest.copy(sessionToken = newToken)
                persistAccountUnlocked(updated)
                updated
            }
        } ?: return@withContext AuthActionResult(false, tr("登录状态已变更，请重新登录后再试", "Sign-in state changed. Please sign in again."), statusCode = code)
        AuthActionResult(true, tr("✓ 密码修改成功，已更新加密会话", "✓ Password updated and encrypted session refreshed"), committed, statusCode = code)
    }

    /** Updates the signed-in user's profile display name (`1..24` chars) on cloud & local encrypted store. */
    suspend fun updateDisplayName(newName: String): AuthActionResult = withContext(Dispatchers.IO) {
        val current = synchronized(accountLock) { _account.value }
            ?: return@withContext AuthActionResult(false, tr("请先登录账号", "Please sign in first"))
        val clean = newName.trim()
        if (clean.length !in 1..24) {
            return@withContext AuthActionResult(false, tr("昵称长度需在 1–24 个字符之间", "Display name must be 1–24 characters"))
        }
        val requestToken = current.sessionToken
        if (requestToken.isBlank()) {
            return@withContext AuthActionResult(false, tr("当前会话已过期，请重新登录", "Session expired. Please sign in again."))
        }
        val body = buildJsonObject {
            put("display_name", clean)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/profile",
            method = "POST",
            bearerToken = requestToken,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@withContext AuthActionResult(false, tr("网络异常，暂时无法同步修改昵称", "Network error. Unable to update display name right now."), statusCode = code)
        }
        if (code == 401) {
            synchronized(accountLock) {
                if (_account.value?.sessionToken == requestToken) {
                    clearLocalSessionUnlocked()
                }
            }
            return@withContext AuthActionResult(false, tr("登录状态已过期，请重新登录", "Session expired. Please sign in again."), statusCode = 401)
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("登录状态已过期", "Session expired"))
            return@withContext AuthActionResult(false, msg, statusCode = code)
        }
        val serverName = obj.str("display_name").ifBlank { clean }.take(24)
        val committed = synchronized(accountLock) {
            val latest = _account.value
            if (latest == null || latest.sessionToken != requestToken) {
                null
            } else {
                val updated = latest.copy(
                    displayName = serverName,
                    avatarInitial = computeAvatarInitial(serverName, latest.provider),
                )
                persistAccountUnlocked(updated)
                updated
            }
        } ?: return@withContext AuthActionResult(false, tr("登录状态已变更，已忽略过期昵称更新", "Sign-in state changed; ignored stale profile update."), statusCode = code)
        AuthActionResult(
            true,
            tr("✓ 昵称已更新为「%s」", "✓ Display name updated to \"%s\"").replace("%s", serverName),
            committed,
            statusCode = code,
        )
    }

    /**
     * Permanently deletes the signed-in cloud account & revokes all sessions (`DELETE /account`),
     * then wipes local AES-256-GCM credentials and immediately re-locks the Startup Gate.
     */
    suspend fun deleteAccount(password: String = ""): AuthActionResult = withContext(Dispatchers.IO) {
        val current = synchronized(accountLock) { _account.value }
            ?: return@withContext AuthActionResult(false, tr("当前未登录任何账号", "No account is currently signed in"))
        val requestToken = current.sessionToken
        val needsPassword = current.requiresPasswordForAccountChanges
        if (needsPassword && password.isEmpty()) {
            return@withContext AuthActionResult(false, tr("请输入当前登录密码以确认永久注销账号", "Enter your current password to confirm permanent account deletion"))
        }
        if (requestToken.isBlank()) {
            synchronized(accountLock) {
                if (_account.value?.sessionToken == requestToken) {
                    clearLocalSessionUnlocked()
                }
            }
            return@withContext AuthActionResult(true, tr("账号本地数据已清除", "Local account data cleared"))
        }
        val body = buildJsonObject {
            if (password.isNotEmpty()) {
                put("password", password)
            }
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/account",
            method = "DELETE",
            bearerToken = requestToken,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@withContext AuthActionResult(false, tr("网络异常，无法连接服务器完成账号注销", "Network error. Unable to reach server to delete account."), statusCode = code)
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("密码校验未通过，无法注销账号", "Password verification failed. Account was not deleted."))
            return@withContext AuthActionResult(false, msg, statusCode = code)
        }
        synchronized(accountLock) {
            if (_account.value?.sessionToken == requestToken) {
                clearLocalSessionUnlocked()
            }
        }
        AuthActionResult(true, tr("账号已永久注销，云端会话与本机加密凭证已全部清除", "Account permanently deleted. Cloud sessions and local encrypted credentials cleared."), statusCode = code)
    }

    /**
     * Silently validates `/me` on app startup:
     * - Explicitly signs out & re-locks ONLY when the server returns HTTP `401`.
     * - Preserves the encrypted local session when offline or on transient network/5xx errors.
     */
    suspend fun refreshSession(): Boolean = withContext(Dispatchers.IO) {
        val current = synchronized(accountLock) { _account.value } ?: return@withContext false
        val requestToken = current.sessionToken
        if (requestToken.isBlank()) {
            synchronized(accountLock) {
                if (_account.value?.sessionToken == requestToken) {
                    clearLocalSessionUnlocked()
                }
            }
            return@withContext false
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/me",
            method = "GET",
            bearerToken = requestToken,
            body = null,
        )
        if (code == 401) {
            return@withContext synchronized(accountLock) {
                if (_account.value?.sessionToken == requestToken) {
                    clearLocalSessionUnlocked()
                    false
                } else {
                    // A newer login occurred while `/me` was in flight: never sign out the new session!
                    _account.value != null
                }
            }
        }
        if (netErr != null || obj == null || code !in 200..299) {
            // Offline or transient server maintenance: preserve local encrypted session!
            return@withContext synchronized(accountLock) { _account.value != null }
        }
        val updatedName = obj.str("display_name").ifBlank { current.displayName }.take(28)
        val updatedPlan = obj.str("plan").ifBlank { current.plan.ifBlank { PLAN_FREE_DEEPSEEK } }
        val updatedEntitlements = obj.strList("entitlements").ifEmpty { current.entitlements }
        val refreshed = current.copy(
            uid = obj.str("uid").ifBlank { current.uid },
            displayName = updatedName,
            avatarInitial = computeAvatarInitial(updatedName, current.provider),
            plan = updatedPlan,
            entitlements = updatedEntitlements,
            hasPassword = obj.bool("has_password") ?: current.hasPassword,
        )
        synchronized(accountLock) {
            if (_account.value?.sessionToken == requestToken) {
                persistAccountUnlocked(refreshed)
            }
        }
        true
    }

    private data class PendingOAuthRecord(
        val stateHash: String,
        val provider: String,
        val expiresAtMs: Long,
    )

    // One owner for pending browser authorizations and all login methods. Network
    // calls run outside this lock. Only the latest attempt can publish an account.
    private var loginGeneration = 0L
    private fun beginLogin(): Long = synchronized(accountLock) {
        if (pendingOAuthRecord != null || prefs.contains(K_PENDING_OAUTH_STATE)) savePendingOAuthLocked(null)
        ++loginGeneration
    }

    private fun obsoleteLogin() = AuthActionResult(false, tr("登录状态已更改，请重新登录", "Sign-in state changed. Please sign in again."))

    private suspend fun signIn(
        attempt: Long = beginLogin(),
        request: suspend () -> AuthActionResult,
    ): AuthActionResult = withContext(Dispatchers.IO) {
        if (synchronized(accountLock) { attempt != loginGeneration }) return@withContext obsoleteLogin()
        val result = request()
        synchronized(accountLock) {
            // A cancelled screen's blocking HTTP call can return after sign-out.
            coroutineContext.ensureActive()
            if (attempt != loginGeneration) return@synchronized obsoleteLogin()
            if (result.ok) {
                persistAccountUnlocked(checkNotNull(result.account))
                if (result.generatedPasscode.isNotBlank()) {
                    _pendingPasscodeBackup.value = result.generatedPasscode
                }
            }
            result
        }
    }

    private var pendingOAuthRecord: PendingOAuthRecord? = null
    private val oauthRng = SecureRandom()

    private fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun savePendingOAuthLocked(record: PendingOAuthRecord?) {
        pendingOAuthRecord = record
        if (record == null) {
            prefs.edit().remove(K_PENDING_OAUTH_STATE).commit()
            return
        }
        val payload = buildJsonObject {
            put("state_hash", record.stateHash)
            put("provider", record.provider)
            put("expires_at_ms", record.expiresAtMs)
        }.toString()
        val stored = runCatching { cipher.encryptStringToBase64(payload) }.getOrDefault(payload)
        // Use commit() synchronously so Android process death during browser OAuth never loses state!
        prefs.edit().putString(K_PENDING_OAUTH_STATE, stored).commit()
    }

    private fun loadPendingOAuthLocked(): PendingOAuthRecord? {
        pendingOAuthRecord?.let { return it }
        val rawStored = prefs.getString(K_PENDING_OAUTH_STATE, "").orEmpty()
        if (rawStored.isBlank()) return null
        val plain = if (rawStored.startsWith("{")) {
            rawStored
        } else {
            runCatching { cipher.decryptStringFromBase64(rawStored) }.getOrNull().orEmpty()
        }
        if (plain.isBlank()) return null
        val parsed = runCatching {
            val o = accountJson.parseToJsonElement(plain).jsonObject
            val hash = o.str("state_hash")
            val prov = o.str("provider")
            val expAt = o.long("expires_at_ms") ?: 0L
            if (hash.length == 64 && expAt > 0L) PendingOAuthRecord(hash, prov, expAt) else null
        }.getOrNull()
        pendingOAuthRecord = parsed
        return parsed
    }

    internal fun issueOAuthState(provider: String = ""): String {
        val raw = ByteArray(24).also { oauthRng.nextBytes(it) }
        val state = raw.joinToString("") { "%02x".format(it) }
        val record = PendingOAuthRecord(
            stateHash = sha256Hex(state),
            provider = provider.trim().lowercase(),
            expiresAtMs = System.currentTimeMillis() + 10L * 60_000L,
        )
        synchronized(accountLock) {
            ++loginGeneration
            savePendingOAuthLocked(record)
        }
        return state
    }

    private fun consumeAndVerifyOAuthState(receivedState: String?, callbackProvider: String? = null): Long? {
        val clean = receivedState?.trim().orEmpty()
        if (clean.length < 16) return null
        val receivedHash = sha256Hex(clean)
        val normCbProv = callbackProvider?.trim()?.lowercase().orEmpty()
        return synchronized(accountLock) {
            val rec = loadPendingOAuthLocked()
            if (rec == null || System.currentTimeMillis() > rec.expiresAtMs) {
                savePendingOAuthLocked(null)
                return null
            }
            if (rec.provider.isNotBlank() && normCbProv.isNotBlank() && !rec.provider.equals(normCbProv, ignoreCase = true)) {
                return null
            }
            val matched = MessageDigest.isEqual(
                rec.stateHash.toByteArray(Charsets.UTF_8),
                receivedHash.toByteArray(Charsets.UTF_8),
            )
            if (matched) {
                savePendingOAuthLocked(null)
            }
            if (matched) ++loginGeneration else null
        }
    }

    /** Exchanges a verified Google OAuth ID Token (never bare email!) for a real cloud `/oauth` session token. */
    suspend fun signInWithGoogleAccountRemote(
        email: String,
        displayName: String = "",
        idToken: String = "",
    ): AuthActionResult = signInWithGoogleAccountRemote(email, displayName, idToken, beginLogin())

    private suspend fun signInWithGoogleAccountRemote(
        email: String, displayName: String, idToken: String, attempt: Long,
    ): AuthActionResult = signIn(attempt) {
        val cleanEmail = email.trim().lowercase()
        if (!isValidEmail(cleanEmail)) {
            return@signIn AuthActionResult(false, tr("请选择有效的 Google 邮箱账号", "Please choose a valid Google email account"))
        }
        val cleanIdToken = idToken.trim()
        if (cleanIdToken.isBlank() || cleanIdToken.length < 24) {
            return@signIn AuthActionResult(
                ok = false,
                message = tr("Google 登录必须携带有效的身份验证令牌（ID Token），请使用 Google 网页授权登录或手机号/邮箱登录", "Google sign-in requires a valid ID Token. Use Google web sign-in or phone/email sign-in."),
                statusCode = 400,
            )
        }
        val cleanName = displayName.trim().ifBlank { cleanEmail.substringBefore('@') }.take(24)
        val body = buildJsonObject {
            put("provider", "google")
            put("subject", cleanEmail)
            put("email", cleanEmail)
            put("display_name", cleanName)
            put("id_token", cleanIdToken)
        }
        var exchange = executeJsonCall(path = "/oauth", method = "POST", bearerToken = null, body = body)
        if (exchange.third != null) {
            delay(250L)
            exchange = executeJsonCall(path = "/oauth", method = "POST", bearerToken = null, body = body)
        }
        val (code, obj, netErr) = exchange
        if (netErr != null || obj == null) {
            return@signIn AuthActionResult(false, tr("连接云端 Google 认证服务失败，请检查网络后重试", "Failed to reach Google sign-in service. Check your network and retry."), statusCode = code)
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("Google 账号授权校验未通过", "Google account verification failed"))
            return@signIn AuthActionResult(false, msg, statusCode = code)
        }
        val token = obj.str("token")
        if (token.isBlank()) {
            return@signIn AuthActionResult(false, tr("云端未返回有效会话令牌，请重试", "Server did not return a valid session token. Please retry."), statusCode = code)
        }
        val resolvedName = obj.str("display_name").ifBlank { cleanName }.take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid("google", cleanEmail) },
            provider = AuthProvider.GOOGLE,
            displayName = resolvedName,
            email = cleanEmail,
            avatarInitial = computeAvatarInitial(resolvedName, AuthProvider.GOOGLE),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = token,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = obj.bool("has_password") ?: false,
        )
        AuthActionResult(true, tr("✓ Google 账号登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in with Google. Connect your own or local models anytime."), acct, statusCode = code)
    }

    /**
     * Native GitHub Account Sign-In: verifies the user's GitHub Personal Access Token directly
     * against `https://api.github.com/user` and exchanges the verified GitHub identity into a Sol
     * cloud session (also ready to unlock GitHub Hub & built-in Sub2API entitlements).
     */
    suspend fun signInWithGitHubToken(rawToken: String): AuthActionResult = signIn {
        val tok = rawToken.trim()
        if (tok.length < 16 || tok.any { it !in '!'..'~' }) {
            return@signIn AuthActionResult(false, tr("请粘贴有效的 GitHub Personal Access Token (ghp_ / github_pat_)", "Paste a valid GitHub Personal Access Token (ghp_ / github_pat_)"))
        }
        val ghReq = Request.Builder()
            .url("https://api.github.com/user")
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $tok")
            .header("User-Agent", "SolNext-Android/${BuildConfig.VERSION_NAME}")
            .get()
            .build()
        val ghObj = runCatching {
            httpClient.newCall(ghReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                accountJson.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            }
        }.getOrNull() ?: return@signIn AuthActionResult(false, tr("GitHub 身份校验失败，请检查 Token 或网络连接", "GitHub verification failed. Check your token or network connection."))

        val login = ghObj.str("login")
        val ghId = ghObj["id"]?.toString()?.trim('"').orEmpty().ifBlank { login }
        if (login.isBlank()) return@signIn AuthActionResult(false, tr("无法获取 GitHub 账号用户名", "Could not read GitHub username"))
        val display = ghObj.str("name").ifBlank { login }.take(28)
        val email = ghObj.str("email")

        // Exchange with Sol cloud `/oauth` endpoint using the REAL GitHub OAuth access_token
        // so the server verifies identity directly against GitHub (never trusting a self-asserted subject!).
        val body = buildJsonObject {
            put("provider", "github")
            put("access_token", tok)
        }
        val (code, obj, netErr) = executeJsonCall(path = "/oauth", method = "POST", bearerToken = null, body = body)
        val cloudToken = if (netErr == null && obj != null && code in 200..299 && obj.bool("ok") != false) {
            obj.str("token")
        } else {
            ""
        }
        if (cloudToken.isBlank()) {
            val detail = obj?.let { extractServerMessage(it, code, default401 = tr("云端未签发会话令牌", "Server did not issue a session token")) }
                ?: tr("无法连接 Sol 云端认证服务", "Unable to reach cloud authentication service")
            return@signIn AuthActionResult(
                ok = false,
                message = tr("GitHub 身份（@%1\$s）已验证，但同步云端会话失败：%2\$s", "GitHub (@%1\$s) verified, but syncing cloud session failed: %2\$s")
                    .replace("%1\$s", login)
                    .replace("%2\$s", detail),
                statusCode = code,
            )
        }
        val acct = SolUserAccount(
            uid = obj?.str("uid")?.ifBlank { null } ?: stableUid("github", ghId),
            provider = AuthProvider.GITHUB,
            displayName = display,
            email = email.ifBlank { "@$login" },
            avatarInitial = computeAvatarInitial(display, AuthProvider.GITHUB),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = cloudToken,
            plan = obj?.str("plan")?.ifBlank { null } ?: PLAN_FREE_DEEPSEEK,
            entitlements = obj?.strList("entitlements")?.ifEmpty { null } ?: listOf(ENTITLEMENT_DEEPSEEK_FLASH),
            hasPassword = obj?.bool("has_password") ?: false,
        )
        AuthActionResult(
            true,
            tr("✓ GitHub 账号 @%s 登录成功", "✓ Signed in with GitHub (@%s)").replace("%s", login),
            acct,
            statusCode = code,
        )
    }

    /** Resets a forgotten password using a verified 6-digit Email OTP (`POST /password/reset`). */
    suspend fun resetPasswordWithCode(
        identifier: String,
        verificationCode: String,
        newPassword: String,
        countryCode: String = "+86",
    ): AuthActionResult = signIn {
        val parsed = parseIdentifier(identifier, countryCode)
            ?: return@signIn AuthActionResult(false, invalidIdentifierMessage(identifier, countryCode, activeLanguage()))
        if (!parsed.isEmail) {
            return@signIn AuthActionResult(false, tr("请使用绑定邮箱接收验证码并重置密码", "Use your account email to receive a code and reset your password"))
        }
        val cleanCode = verificationCode.filter { it.isDigit() }
        if (cleanCode.length != 6) return@signIn AuthActionResult(false, tr("请输入 6 位数字验证码", "Please enter the 6-digit verification code"))
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            return@signIn AuthActionResult(
                false,
                tr("新密码长度至少为 %d 位字符", "New password must be at least %d characters").replace("%d", MIN_PASSWORD_LENGTH.toString()),
            )
        }
        val body = buildJsonObject {
            put("identifier", parsed.canonical)
            put("email", parsed.canonical)
            put("country_code", parsed.countryCode)
            put("code", cleanCode)
            put("new_password", newPassword)
        }
        executeAuthAccountRequest(
            path = "/password/reset",
            method = "POST",
            bodyJson = body,
            parsedIdentifier = parsed,
            fallbackDisplayName = "",
            successMessage = tr("✓ 密码已重置并自动登录", "✓ Password reset and signed in"),
        )
    }

    /** Creates an instant cloud account with a CSPRNG recovery passcode (`POST /quick-start`). */
    suspend fun quickStartPasscodeAccount(displayName: String = ""): AuthActionResult = signIn {
        val cleanDisplay = displayName.trim().take(24)
        val body = buildJsonObject {
            if (cleanDisplay.isNotEmpty()) put("display_name", cleanDisplay)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/quick-start",
            method = "POST",
            bearerToken = null,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@signIn AuthActionResult(false, tr("无法连接云端账号服务，请检查网络后重试", "Unable to reach cloud account service. Check your network and retry."), statusCode = code)
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("一键创建账号失败，请稍后重试", "Failed to create instant account. Please retry."))
            return@signIn AuthActionResult(false, msg, statusCode = code)
        }
        val token = obj.str("token")
        if (token.isBlank()) {
            return@signIn AuthActionResult(false, tr("服务端未返回有效登录令牌，请重试", "Server did not return a valid sign-in token. Please retry."), statusCode = code)
        }
        val passcode = obj.str("passcode")
        val resolvedName = obj.str("display_name").ifBlank { cleanDisplay }.ifBlank { "Codex User" }.take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid("passcode", token.take(16)) },
            provider = AuthProvider.PASSCODE,
            displayName = resolvedName,
            avatarInitial = computeAvatarInitial(resolvedName, AuthProvider.PASSCODE),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = token,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = false,
        )
        AuthActionResult(
            ok = true,
            message = tr("✓ 已一键创建云端账号，请妥善备份你的通行码以便换机登录", "✓ Cloud account created. Save your recovery passcode to sign in on other devices."),
            account = acct,
            statusCode = code,
            generatedPasscode = passcode,
        )
    }

    /** Signs into an existing quick-start account using its 16-char recovery passcode (`POST /passcode/login`). */
    suspend fun loginWithPasscode(rawPasscode: String): AuthActionResult = signIn {
        val formatted = normalizePasscode(rawPasscode)
            ?: return@signIn AuthActionResult(false, tr("请输入有效的 16 位通行码（格式如 SOL-XXXX-XXXX-XXXX-XXXX）", "Enter a valid 16-character passcode (SOL-XXXX-XXXX-XXXX-XXXX)"))
        val body = buildJsonObject {
            put("passcode", formatted)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/passcode/login",
            method = "POST",
            bearerToken = null,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@signIn AuthActionResult(false, tr("无法连接云端账号服务，请检查网络后重试", "Unable to reach cloud account service. Check your network and retry."), statusCode = code)
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("通行码无效或输入有误，请核对后重试", "Invalid passcode. Please check and retry."))
            return@signIn AuthActionResult(false, msg, statusCode = code)
        }
        val token = obj.str("token")
        if (token.isBlank()) {
            return@signIn AuthActionResult(false, tr("服务端未返回有效登录令牌，请重试", "Server did not return a valid sign-in token. Please retry."), statusCode = code)
        }
        val resolvedName = obj.str("display_name").ifBlank { "Codex User" }.take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid("passcode", formatted) },
            provider = AuthProvider.PASSCODE,
            displayName = resolvedName,
            avatarInitial = computeAvatarInitial(resolvedName, AuthProvider.PASSCODE),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = token,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = false,
        )
        AuthActionResult(true, tr("✓ 通行码登录成功", "✓ Signed in with passcode"), acct, statusCode = code)
    }

    /** Queries the cloud auth server for live enabled OTP & OAuth provider channels (`GET /providers`). */
    suspend fun fetchAuthCapabilities(): AuthCapabilities = withContext(Dispatchers.IO) {
        val (code, obj, netErr) = executeJsonCall(
            path = "/providers",
            method = "GET",
            bearerToken = null,
            body = null,
        )
        if (netErr != null || obj == null || code !in 200..299 || obj.bool("ok") == false) {
            return@withContext AuthCapabilities()
        }
        val googleWeb = obj.bool("google_web")
        val googleIdToken = obj.bool("google") == true
        // Honor `google_web` explicitly when present so browser OAuth never fires blindly when
        // only ID-token auth is configured; fall back to `google` on older servers omitting `google_web`.
        val googleWebReady = googleWeb ?: googleIdToken
        AuthCapabilities(
            phoneOtpReady = obj.bool("phone_otp") == true,
            emailOtpReady = obj.bool("email_otp") == true || obj.bool("email_code") == true,
            usernamePasswordReady = obj.bool("username_password") == true,
            emailPasswordResetReady = obj.bool("email_password_reset") == true,
            quickPasscodeReady = obj.bool("quick_passcode") == true,
            wechatReady = obj.bool("wechat") == true,
            qqReady = obj.bool("qq") == true,
            feishuReady = obj.bool("feishu") == true,
            googleReady = googleWebReady || googleIdToken,
            googleWebReady = googleWebReady,
            githubReady = obj.bool("github") == true,
            smsGatewayName = obj.str("sms_gateway"),
        )
    }

    /**
     * Requests an international 6-digit email verification code (`POST /email/send-code`).
     * Never fabricates local codes; respects server rate limits & localization (`lang`).
     */
    suspend fun requestEmailOtp(
        email: String,
        lang: String = "",
    ): VerificationCodeResult = withContext(Dispatchers.IO) {
        val cleanLang = lang.trim().take(16).ifBlank { activeLanguage()?.code ?: defaultOtpLang() }
        val otpLang = ai.sol.next.i18n.SolLanguage.fromCodeOrNull(cleanLang)
            ?: activeLanguage()
            ?: ai.sol.next.i18n.SolLanguage.resolveFromLocale(Locale.forLanguageTag(cleanLang))
        fun trOtp(zh: String, en: String): String =
            if (otpLang != null) ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(otpLang, zh, en) else tr(zh, en)
        val cleanEmail = email.trim().lowercase(Locale.ROOT)
        if (!isValidEmail(cleanEmail)) {
            return@withContext VerificationCodeResult(
                ok = false,
                message = trOtp("请输入正确的邮箱地址（如 name@example.com）", "Enter a valid email address (e.g. name@example.com)"),
                cooldownSeconds = 0,
            )
        }
        val body = buildJsonObject {
            put("email", cleanEmail)
            put("lang", cleanLang)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/email/send-code",
            method = "POST",
            bearerToken = null,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@withContext VerificationCodeResult(
                ok = false,
                message = trOtp(
                    "无法连接云端邮箱验证码服务，请检查网络后重试",
                    "Unable to reach the email verification service. Please check your network and retry.",
                ),
                cooldownSeconds = 0,
                statusCode = code,
            )
        }
        val cooldown = (obj.int("cooldown_sec") ?: obj.int("retry_after_sec") ?: 60).coerceIn(1, 300)
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = trOtp("邮箱验证码发送失败，请稍后重试", "Failed to send email verification code. Please retry."))
            return@withContext VerificationCodeResult(
                ok = false,
                message = msg,
                cooldownSeconds = if (code == 429) cooldown else 0,
                statusCode = code,
            )
        }
        val ttlMinutes = ((obj.int("expires_in_sec") ?: 600) / 60).coerceIn(1, 60)
        val fallbackMsg = trOtp(
            "✓ 6 位验证码已发送至您的邮箱，%d 分钟内有效",
            "✓ 6-digit verification code sent to your email (valid for %d min)",
        ).replace("%d", ttlMinutes.toString())
        VerificationCodeResult(
            ok = true,
            message = obj.str("message").ifBlank { fallbackMsg },
            cooldownSeconds = cooldown,
            statusCode = code,
        )
    }

    /**
     * Verifies a cloud-issued 6-digit international email code (`POST /email/verify-code`) and saves
     * the returned session token & [SolUserAccount] via the exact same encrypted storage path as
     * password login/register.
     */
    suspend fun verifyEmailCode(
        email: String,
        code: String,
        displayName: String = "",
    ): AuthActionResult = signIn { verifyEmailCodeRequest(email, code, displayName) }

    private fun verifyEmailCodeRequest(email: String, code: String, displayName: String): AuthActionResult {
        val cleanEmail = email.trim().lowercase(Locale.ROOT)
        if (!isValidEmail(cleanEmail)) {
            return AuthActionResult(false, tr("请输入正确的邮箱地址（如 name@example.com）", "Enter a valid email address (e.g. name@example.com)"))
        }
        val cleanCode = code.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            return AuthActionResult(false, tr("请输入 6 位数字验证码", "Please enter the 6-digit verification code"))
        }
        val cleanDisplay = displayName.trim().take(24)
        val body = buildJsonObject {
            put("email", cleanEmail)
            put("code", cleanCode)
            if (cleanDisplay.isNotEmpty()) put("display_name", cleanDisplay)
        }
        return executeAuthAccountRequest(
            path = "/email/verify-code",
            method = "POST",
            bodyJson = body,
            parsedIdentifier = NormalizedIdentifier(canonical = cleanEmail, isEmail = true),
            fallbackDisplayName = cleanDisplay,
            successMessage = tr("✓ 邮箱验证码登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in with email code. Connect your own or local models anytime."),
            defaultHasPassword = false,
        )
    }

    /**
     * Requests a real cloud-dispatched 6-digit SMS (`POST /otp/send`) or international Email
     * (`POST /email/send-code`) verification code.
     * Never fabricates local codes: when a server SMS/mail gateway key is not yet configured,
     * returns the server's honest guidance message cleanly.
     */
    suspend fun requestVerificationCode(
        identifier: String,
        countryCode: String = "+86",
    ): VerificationCodeResult = withContext(Dispatchers.IO) {
        val parsed = parseIdentifier(identifier, countryCode)
            ?: return@withContext VerificationCodeResult(false, invalidIdentifierMessage(identifier, countryCode, activeLanguage()), cooldownSeconds = 0)
        if (parsed.isEmail) {
            return@withContext requestEmailOtp(email = parsed.canonical, lang = activeLanguage()?.code ?: defaultOtpLang())
        }
        val body = buildJsonObject {
            put("identifier", parsed.canonical)
            put("country_code", parsed.countryCode)
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/otp/send",
            method = "POST",
            bearerToken = null,
            body = body,
        )
        if (netErr != null || obj == null) {
            return@withContext VerificationCodeResult(false, tr("无法连接云端验证码服务，请检查网络后重试", "Unable to reach verification code service. Check your network and retry."), cooldownSeconds = 0, statusCode = code)
        }
        val cooldown = (obj.int("cooldown_sec") ?: obj.int("retry_after_sec") ?: 60).coerceIn(1, 300)
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(obj, code, default401 = tr("验证码发送失败，请稍后重试", "Failed to send verification code. Please retry."))
            return@withContext VerificationCodeResult(false, msg, cooldownSeconds = if (code == 429) cooldown else 0, statusCode = code)
        }
        val msg = obj.str("message").ifBlank { tr("✓ 6 位验证码已发送至您的手机短信，5 分钟内有效", "✓ 6-digit verification code sent via SMS (valid for 5 min)") }
        VerificationCodeResult(true, msg, cooldownSeconds = cooldown, statusCode = code)
    }

    /**
     * Verifies a cloud-issued 6-digit SMS (`POST /otp/verify`) or Email (`POST /email/verify-code`)
     * verification code, signing in existing users or automatically creating a new account.
     */
    suspend fun signInWithVerificationCode(
        identifier: String,
        verificationCode: String,
        displayName: String = "",
        countryCode: String = "+86",
    ): AuthActionResult = signIn {
        val parsed = parseIdentifier(identifier, countryCode)
            ?: return@signIn AuthActionResult(false, invalidIdentifierMessage(identifier, countryCode, activeLanguage()))
        val cleanCode = verificationCode.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            return@signIn AuthActionResult(false, tr("请输入 6 位数字验证码", "Please enter the 6-digit verification code"))
        }
        val cleanDisplay = displayName.trim().take(24)
        if (parsed.isEmail) {
            return@signIn verifyEmailCodeRequest(
                email = parsed.canonical,
                code = cleanCode,
                displayName = cleanDisplay,
            )
        }
        val body = buildJsonObject {
            put("identifier", parsed.canonical)
            put("country_code", parsed.countryCode)
            put("code", cleanCode)
            if (cleanDisplay.isNotEmpty()) put("display_name", cleanDisplay)
        }
        executeAuthAccountRequest(
            path = "/otp/verify",
            method = "POST",
            bodyJson = body,
            parsedIdentifier = parsed,
            fallbackDisplayName = cleanDisplay,
            successMessage = tr("✓ 验证码登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in with verification code. Connect your own or local models anytime."),
            defaultHasPassword = false,
        )
    }

    /** Builds the real cloud OAuth 2.0 start URL for WeChat / QQ / Feishu / Google with anti-CSRF state. */
    fun buildSocialOAuthStartUrl(provider: AuthProvider): String {
        val state = issueOAuthState(provider.code)
        return "${authBaseUrl.trimEnd('/')}/oauth/${provider.code}/start?state=${Uri.encode(state)}"
    }

    /**
     * Initiates real cloud OAuth 2.0 sign-in for WeChat, QQ, Feishu, or Google Web.
     * Queries `/providers` first so users get an immediate, honest message if the server has not yet
     * bound that platform's Open Platform AppID/Secret rather than hitting a blank browser error.
     */
    suspend fun startSocialOAuth(context: Context, provider: AuthProvider): AuthActionResult {
        val attempt = beginLogin()
        val caps = fetchAuthCapabilities()
        val ready = when (provider) {
            AuthProvider.WECHAT -> caps.wechatReady
            AuthProvider.QQ -> caps.qqReady
            AuthProvider.FEISHU -> caps.feishuReady
            AuthProvider.GOOGLE -> caps.googleWebReady
            else -> false
        }
        if (!ready) {
            val provLabel = providerDisplayLabel(provider)
            return AuthActionResult(
                ok = false,
                message = tr(
                    "服务端尚未绑定「%s」开放平台 AppID，请先使用验证码、密码或系统 Google 账号登录",
                    "%s OAuth is not configured on this server. Use a verification code, password, or Google sign-in.",
                ).replace("%s", provLabel),
                statusCode = 503,
            )
        }
        val url = synchronized(accountLock) {
            if (attempt != loginGeneration) return obsoleteLogin()
            buildSocialOAuthStartUrl(provider)
        }
        val opened = withContext(Dispatchers.Main) {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
        }
        val provLabel = providerDisplayLabel(provider)
        return if (opened) {
            AuthActionResult(
                true,
                tr("已打开 %s 授权页，确认登录后将自动返回应用", "Opened %s authorization page. You will return automatically after sign-in.").replace("%s", provLabel),
            )
        } else {
            AuthActionResult(
                false,
                tr("无法拉起系统浏览器完成 %s 授权", "Unable to open the browser for %s authorization").replace("%s", provLabel),
            )
        }
    }

    /**
     * Completes a cloud OAuth 2.0 callback (`solnext://auth/session?token=sol_sess_...&provider=...`)
     * by validating the issued session token directly with `GET /me`.
     */
    suspend fun completeCloudSessionToken(
        sessionToken: String,
        providerHint: String = "",
    ): AuthActionResult = completeCloudSessionToken(sessionToken, providerHint, beginLogin())

    private suspend fun completeCloudSessionToken(
        sessionToken: String, providerHint: String, attempt: Long,
    ): AuthActionResult = signIn(attempt) {
        val cleanTok = sessionToken.trim()
        if (!cleanTok.startsWith("sol_sess_") || cleanTok.length < 24) {
            return@signIn AuthActionResult(false, tr("授权回调令牌格式无效，请重试", "Invalid OAuth callback token. Please retry."))
        }
        val (code, obj, netErr) = executeJsonCall(
            path = "/me",
            method = "GET",
            bearerToken = cleanTok,
            body = null,
        )
        if (netErr != null || obj == null || code !in 200..299 || obj.bool("ok") == false) {
            return@signIn AuthActionResult(false, tr("云端会话校验未通过，请重新发起授权登录", "Cloud session verification failed. Please sign in again."), statusCode = code)
        }
        val resolvedProv = AuthProvider.fromCode(obj.str("provider").ifBlank { providerHint })
        val provLabel = providerDisplayLabel(resolvedProv)
        val resolvedName = obj.str("display_name").ifBlank { "$provLabel User" }.take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid(resolvedProv.code, cleanTok.take(16)) },
            provider = resolvedProv,
            displayName = resolvedName,
            phoneMasked = obj.str("phone_masked"),
            email = obj.str("email"),
            avatarInitial = computeAvatarInitial(resolvedName, resolvedProv),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = cleanTok,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = obj.bool("has_password") ?: (resolvedProv == AuthProvider.PHONE || resolvedProv == AuthProvider.EMAIL),
        )
        AuthActionResult(
            true,
            tr("✓ %s 授权登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in with %s. Connect your own or local models anytime.").replace("%s", provLabel),
            acct,
            statusCode = code,
        )
    }

    /** Handles `solnext://auth/session?...` & `solnext://auth/google?...` OAuth deep-link callbacks. */
    suspend fun handleOAuthCallbackUri(uri: Uri): AuthActionResult? {
        if (!uri.scheme.equals("solnext", ignoreCase = true) || !uri.host.equals("auth", ignoreCase = true)) {
            return null
        }
        val state = uri.getQueryParameter("state")
        val seg = uri.pathSegments.firstOrNull()?.lowercase().orEmpty()
        if (seg == "session") {
            val err = uri.getQueryParameter("error")?.trim().orEmpty()
            if (err.isNotEmpty()) {
                return AuthActionResult(false, tr("授权已取消或未完成（%s）", "Authorization cancelled or incomplete (%s)").replace("%s", err.take(48)))
            }
            val prov = uri.getQueryParameter("provider").orEmpty()
            val attempt = consumeAndVerifyOAuthState(state, callbackProvider = prov)
                ?: return AuthActionResult(false, tr("安全校验失败：授权回调 state 缺失或已失效，请重新发起登录", "Security check failed: OAuth callback state missing or expired. Please retry."), statusCode = 403)
            val token = uri.getQueryParameter("token").orEmpty()
            return completeCloudSessionToken(token, prov, attempt)
        }
        return handleOAuthCallbackParams(
            scheme = uri.scheme,
            host = uri.host,
            provider = uri.pathSegments.firstOrNull(),
            name = uri.getQueryParameter("name"),
            email = uri.getQueryParameter("email"),
            openId = uri.getQueryParameter("code").orEmpty().ifBlank { uri.getQueryParameter("openid").orEmpty() },
            error = uri.getQueryParameter("error"),
            state = state,
            idToken = uri.getQueryParameter("id_token"),
        )
    }

    internal suspend fun handleOAuthCallbackParams(
        scheme: String?,
        host: String?,
        provider: String?,
        name: String?,
        email: String?,
        openId: String?,
        error: String? = null,
        state: String? = null,
        idToken: String? = null,
    ): AuthActionResult? {
        if (!scheme.equals("solnext", ignoreCase = true) || !host.equals("auth", ignoreCase = true)) {
            return null
        }
        val prov = provider?.trim()?.lowercase().orEmpty()
        if (prov.isBlank()) return null
        val cleanError = error?.trim().orEmpty()
        if (cleanError.isNotEmpty()) {
            return AuthActionResult(false, tr("授权已取消或未完成（%s）", "Authorization cancelled or incomplete (%s)").replace("%s", cleanError.take(40)))
        }
        val attempt = consumeAndVerifyOAuthState(state, callbackProvider = prov)
            ?: return AuthActionResult(false, tr("安全校验失败：授权回调 state 缺失或不匹配，请重新发起授权登录", "Security check failed: OAuth callback state missing or mismatched. Please retry."), statusCode = 403)
        val cleanName = name?.trim().orEmpty()
        val cleanEmail = email?.trim().orEmpty()
        val cleanCode = openId?.trim().orEmpty()
        val cleanIdToken = idToken?.trim().orEmpty()
        return when (prov) {
            "google" -> {
                if (cleanIdToken.isNotBlank() && isValidEmail(cleanEmail)) {
                    signInWithGoogleAccountRemote(cleanEmail, cleanName, cleanIdToken, attempt)
                } else if (cleanCode.isNotBlank()) {
                    // Exchange one-time OAuth code on the backend; NEVER fabricate `${code}@oauth.google.user`!
                    exchangeGoogleAuthCodeRemote(cleanCode, state.orEmpty(), attempt)
                } else {
                    AuthActionResult(false, tr("Google 授权回调缺少有效的授权码或 ID Token，请重试", "Google callback missing valid authorization code or ID Token. Please retry."), statusCode = 400)
                }
            }
            else -> AuthActionResult(false, tr("不支持的授权回调类型，请使用手机号、邮箱或 Google 登录", "Unsupported OAuth callback. Use phone, email, or Google sign-in."))
        }
    }

    private suspend fun exchangeGoogleAuthCodeRemote(
        code: String,
        state: String,
        attempt: Long,
    ): AuthActionResult = signIn(attempt) {
        val body = buildJsonObject {
            put("provider", "google")
            put("code", code)
            put("redirect_uri", "solnext://auth/google")
            put("state", state)
        }
        val (httpCode, obj, netErr) = executeJsonCall(
            path = "/oauth/google/exchange",
            method = "POST",
            bearerToken = null,
            body = body,
        )
        if (netErr != null || obj == null || httpCode !in 200..299 || obj.bool("ok") == false) {
            val detail = obj?.let { extractServerMessage(it, httpCode, default401 = tr("Google 授权码交换失败", "Google authorization exchange failed")) }
                ?: tr("无法连接云端完成 Google 授权码交换，请改用手机号/邮箱验证码登录", "Unable to reach server for Google sign-in. Try phone or email instead.")
            return@signIn AuthActionResult(false, detail, statusCode = httpCode)
        }
        val token = obj.str("token")
        if (token.isBlank()) {
            return@signIn AuthActionResult(false, tr("Google 授权交换未返回有效会话令牌，请重试", "Google sign-in did not return a valid session token. Please retry."), statusCode = httpCode)
        }
        val email = obj.str("email")
        val resolvedName = obj.str("display_name").ifBlank { email.substringBefore('@').ifBlank { "Google User" } }.take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid("google", email.ifBlank { token.take(16) }) },
            provider = AuthProvider.GOOGLE,
            displayName = resolvedName,
            email = email,
            avatarInitial = computeAvatarInitial(resolvedName, AuthProvider.GOOGLE),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = token,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = obj.bool("has_password") ?: false,
        )
        AuthActionResult(true, tr("✓ Google 账号登录成功 · 可在模型菜单自由接入自有模型或本地模型", "✓ Signed in with Google. Connect your own or local models anytime."), acct, statusCode = httpCode)
    }

    /**
     * Immediately wipes the local AES-256-GCM session (synchronously re-locking Startup Gate at 0ms)
     * and asynchronously revokes the cloud session token via `POST /logout`.
     */
    fun signOut() {
        val tokenToRevoke = synchronized(accountLock) {
            val tok = _account.value?.sessionToken.orEmpty()
            clearLocalSessionUnlocked()
            tok
        }
        if (tokenToRevoke.isNotBlank()) {
            bgScope.launch {
                runCatching {
                    executeJsonCall(
                        path = "/logout",
                        method = "POST",
                        bearerToken = tokenToRevoke,
                        body = buildJsonObject {},
                    )
                }
            }
        }
    }

    /** Suspend variant of [signOut] that awaits cloud `/logout` completion (ideal for deterministic tests & explicit logout). */
    suspend fun signOutAndRevokeRemote(): Boolean = withContext(Dispatchers.IO) {
        val tokenToRevoke = synchronized(accountLock) {
            val tok = _account.value?.sessionToken.orEmpty()
            clearLocalSessionUnlocked()
            tok
        }
        if (tokenToRevoke.isBlank()) return@withContext true
        val (code, _, netErr) = executeJsonCall(
            path = "/logout",
            method = "POST",
            bearerToken = tokenToRevoke,
            body = buildJsonObject {},
        )
        netErr == null && code in 200..299
    }

    /** Builds standard Google OAuth Web Intent with cryptographic anti-CSRF state. */
    fun buildGoogleWebLoginIntent(clientId: String): Intent {
        val url = if (clientId.isNotBlank()) {
            val state = issueOAuthState(AuthProvider.GOOGLE.code)
            "https://accounts.google.com/o/oauth2/v2/auth" +
                "?client_id=${Uri.encode(clientId)}" +
                "&redirect_uri=${Uri.encode("solnext://auth/google")}" +
                "&response_type=code&scope=openid%20email%20profile" +
                "&state=${Uri.encode(state)}"
        } else {
            "https://accounts.google.com/"
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun executeAuthAccountRequest(
        path: String,
        method: String,
        bodyJson: JsonObject,
        parsedIdentifier: NormalizedIdentifier,
        fallbackDisplayName: String,
        successMessage: String,
        defaultHasPassword: Boolean = true,
    ): AuthActionResult {
        val (code, obj, netErr) = executeJsonCall(
            path = path,
            method = method,
            bearerToken = null,
            body = bodyJson,
        )
        if (netErr != null || obj == null) {
            return AuthActionResult(
                ok = false,
                message = tr("无法连接云端账号服务，请检查网络后重试", "Unable to reach cloud account service. Check your network and retry."),
                statusCode = code,
            )
        }
        if (code !in 200..299 || obj.bool("ok") == false) {
            val msg = extractServerMessage(
                obj = obj,
                statusCode = code,
                default401 = tr("账号或密码错误，请核对后重试", "Incorrect account or password. Please check and retry."),
            )
            return AuthActionResult(false, msg, statusCode = code)
        }
        val token = obj.str("token")
        if (token.isBlank()) {
            return AuthActionResult(false, tr("服务端未返回有效登录令牌，请重试", "Server did not return a valid sign-in token. Please retry."), statusCode = code)
        }
        val idType = obj.str("identifier_type").lowercase()
        val isEmail = idType == "email" || parsedIdentifier.isEmail
        val isUsername = idType == "username" || parsedIdentifier.isUsername
        val provider = when {
            isUsername -> AuthProvider.USERNAME
            isEmail -> AuthProvider.EMAIL
            else -> AuthProvider.PHONE
        }
        val maskedPhone = if (!isEmail && !isUsername) {
            val digits = parsedIdentifier.rawDigits.ifBlank { parsedIdentifier.canonical.filter { it.isDigit() } }
            "${parsedIdentifier.countryCode} ${maskPhone(digits)}"
        } else {
            ""
        }
        val defaultName = when {
            isUsername -> parsedIdentifier.username.ifBlank { parsedIdentifier.canonical.removePrefix("user:") }
            isEmail -> parsedIdentifier.canonical.substringBefore('@')
            else -> maskPhone(parsedIdentifier.rawDigits)
        }
        val resolvedName = obj.str("display_name")
            .ifBlank { fallbackDisplayName }
            .ifBlank { defaultName }
            .take(28)
        val acct = SolUserAccount(
            uid = obj.str("uid").ifBlank { stableUid(provider.code, parsedIdentifier.canonical) },
            provider = provider,
            displayName = resolvedName,
            phoneMasked = maskedPhone,
            email = if (isEmail) parsedIdentifier.canonical else "",
            avatarInitial = computeAvatarInitial(resolvedName, provider, parsedIdentifier.rawDigits),
            loggedInAtMs = System.currentTimeMillis(),
            sessionToken = token,
            plan = obj.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
            entitlements = obj.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) },
            hasPassword = obj.bool("has_password") ?: defaultHasPassword,
        )
        return AuthActionResult(true, successMessage, acct, statusCode = code)
    }

    private fun executeJsonCall(
        path: String,
        method: String,
        bearerToken: String?,
        body: JsonObject?,
    ): Triple<Int, JsonObject?, Throwable?> {
        val base = authBaseUrl.trim().trimEnd('/')
        val url = "$base/${path.trimStart('/')}"
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .withAnonymousRegionHeader()
            if (!bearerToken.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer $bearerToken")
            }
            val mediaType = "application/json; charset=utf-8".toMediaType()
            when (method.uppercase()) {
                "GET" -> reqBuilder.get()
                "DELETE" -> {
                    val payload = (body ?: buildJsonObject {}).toString().toRequestBody(mediaType)
                    reqBuilder.delete(payload)
                }
                else -> {
                    val payload = (body ?: buildJsonObject {}).toString().toRequestBody(mediaType)
                    reqBuilder.method(method.uppercase(), payload)
                }
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = runCatching { accountJson.parseToJsonElement(raw).jsonObject }.getOrNull()
                    ?: buildJsonObject {
                        val trimmedRaw = raw.trim()
                        val looksLikeHtml = trimmedRaw.startsWith("<") || trimmedRaw.contains("<html", ignoreCase = true)
                        if (looksLikeHtml) {
                            put(
                                "message",
                                tr("云端账号服务暂时繁忙（HTTP %d），请稍后重试", "Cloud account service is temporarily busy (HTTP %d). Please retry.")
                                    .replace("%d", resp.code.toString()),
                            )
                        } else if (trimmedRaw.isNotBlank()) {
                            put("message", trimmedRaw.take(180))
                        }
                    }
                Triple(resp.code, parsed, null)
            }
        } catch (t: Throwable) {
            Triple(0, null, t)
        }
    }

    private fun extractServerMessage(
        obj: JsonObject,
        statusCode: Int,
        default401: String,
    ): String {
        val direct = obj.str("message")
            .ifBlank { obj.str("error") }
            .ifBlank { obj.str("detail") }
            .trim()
        val remaining = obj.int("remaining_attempts")
        val retryAfter = obj.int("retry_after_sec") ?: obj.int("locked_sec") ?: obj.int("cooldown_sec")

        if (statusCode == 409) {
            return direct.ifBlank { tr("该账号已注册，请直接切换到「账号登录」", "This account is already registered. Switch to Sign In.") }
        }
        if (statusCode == 429) {
            if (direct.isNotBlank()) return direct
            return if (retryAfter != null && retryAfter > 0) {
                tr("密码错误次数过多，请 %d 秒后再试", "Too many failed attempts. Please retry in %d seconds.")
                    .replace("%d", retryAfter.toString())
            } else {
                tr("密码错误次数过多，账号已临时锁定 5 分钟，请稍后再试", "Too many failed attempts. Account temporarily locked for 5 minutes.")
            }
        }
        if (statusCode == 401) {
            return when {
                direct.isNotBlank() && remaining != null && remaining >= 0 && !direct.contains("$remaining") ->
                    "$direct${tr("（还可重试 %d 次）", " (%d attempts remaining)").replace("%d", remaining.toString())}"
                direct.isNotBlank() -> direct
                remaining != null && remaining > 0 ->
                    "$default401${tr("（还可重试 %d 次）", " (%d attempts remaining)").replace("%d", remaining.toString())}"
                else -> default401
            }
        }
        return direct.ifBlank {
            tr("请求未能完成（HTTP %d），请稍后重试", "Request failed (HTTP %d). Please retry later.")
                .replace("%d", statusCode.toString())
        }
    }

    private fun clearLocalSession() = synchronized(accountLock) {
        clearLocalSessionUnlocked()
    }

    private fun clearLocalSessionUnlocked() {
        ++loginGeneration
        pendingOAuthRecord = null
        _pendingPasscodeBackup.value = null
        prefs.edit().remove(K_ACCOUNT_ENC).remove(K_PENDING_OAUTH_STATE).apply()
        _account.value = null
        ai.sol.next.skydive.SolOpenAiPkceLogin.onAppAccountChanged(appContext)
    }

    private fun persistAccountUnlocked(account: SolUserAccount) {
        val previousUid = _account.value?.uid
        val json = buildJsonObject {
            put("uid", account.uid)
            put("provider", account.provider.code)
            put("displayName", account.displayName)
            put("phoneMasked", account.phoneMasked)
            put("email", account.email)
            put("avatarInitial", account.avatarInitial)
            put("loggedInAtMs", account.loggedInAtMs)
            put("sessionToken", account.sessionToken)
            put("plan", account.plan.ifBlank { PLAN_FREE_DEEPSEEK })
            put(
                "entitlements",
                buildJsonArray {
                    account.entitlements.forEach { add(JsonPrimitive(it)) }
                },
            )
            put("hasPassword", account.hasPassword)
        }.toString()
        val enc = cipher.encryptStringToBase64(json)
        prefs.edit().putString(K_ACCOUNT_ENC, enc).apply()
        _account.value = account
        if (previousUid != account.uid) {
            ai.sol.next.skydive.SolOpenAiPkceLogin.onAppAccountChanged(appContext)
        }
    }

    private fun loadPersistedAccount(): SolUserAccount? {
        val enc = prefs.getString(K_ACCOUNT_ENC, "").orEmpty()
        if (enc.isBlank()) return null
        val raw = runCatching { cipher.decryptStringFromBase64(enc) }.getOrNull().orEmpty()
        if (raw.isBlank()) return null
        return runCatching {
            val o = accountJson.parseToJsonElement(raw).jsonObject
            val uid = o.str("uid").trim()
            val token = o.str("sessionToken").trim()
            // Legacy pre-9.3 local mock tokens ("sol_...") had no cloud session — require real login cleanly!
            if (uid.isBlank() || token.isBlank() || (token.startsWith("sol_") && !token.startsWith("sol_sess_"))) {
                prefs.edit().remove(K_ACCOUNT_ENC).apply()
                return@runCatching null
            }
            val entitlements = o.strList("entitlements").ifEmpty { listOf(ENTITLEMENT_DEEPSEEK_FLASH) }
            val resolvedProvider = AuthProvider.fromCode(o.str("provider"))
            val resolvedHasPassword = o.bool("hasPassword")
                ?: o.bool("has_password")
                ?: (resolvedProvider == AuthProvider.PHONE || resolvedProvider == AuthProvider.EMAIL)
            SolUserAccount(
                uid = uid,
                provider = resolvedProvider,
                displayName = o.str("displayName").ifBlank { "Sol 用户" },
                phoneMasked = o.str("phoneMasked"),
                email = o.str("email"),
                avatarInitial = o.str("avatarInitial").ifBlank { "S" },
                loggedInAtMs = o.long("loggedInAtMs") ?: System.currentTimeMillis(),
                sessionToken = token,
                plan = o.str("plan").ifBlank { PLAN_FREE_DEEPSEEK },
                entitlements = entitlements,
                hasPassword = resolvedHasPassword,
            )
        }.getOrNull()
    }

    companion object {
        const val DEFAULT_AUTH_BASE_URL = "https://webui.67-230-181-51.sslip.io/sol-world/v1/auth"
        const val PLAN_FREE_DEEPSEEK = "free_deepseek"
        const val ENTITLEMENT_DEEPSEEK_FLASH = "deepseek-flash"
        const val MIN_PASSWORD_LENGTH = 6
        const val MAX_PASSWORD_LENGTH = 128

        private val accountJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val PREFS_NAME = "sol_next_account_auth_v1"
        private const val K_ACCOUNT_ENC = "account_enc_v1"
        private const val K_PENDING_OAUTH_STATE = "pending_oauth_state_v1"
        private const val CIPHER_ALIAS = "sol-next-account-auth-aes"

        val COUNTRY_CODES = listOf(
            "+86" to "CN",
            "+852" to "HK",
            "+853" to "MO",
            "+886" to "TW",
            "+1" to "US/CA",
            "+44" to "GB",
            "+81" to "JP",
            "+82" to "KR",
            "+65" to "SG",
            "+60" to "MY",
            "+62" to "ID",
            "+66" to "TH",
            "+84" to "VN",
            "+63" to "PH",
            "+95" to "MM",
            "+91" to "IN",
            "+92" to "PK",
            "+880" to "BD",
            "+976" to "MN",
            "+61" to "AU",
            "+33" to "FR",
            "+49" to "DE",
            "+34" to "ES",
            "+351" to "PT",
            "+39" to "IT",
            "+31" to "NL",
            "+48" to "PL",
            "+46" to "SE",
            "+47" to "NO",
            "+45" to "DK",
            "+358" to "FI",
            "+354" to "IS",
            "+420" to "CZ",
            "+421" to "SK",
            "+36" to "HU",
            "+40" to "RO",
            "+359" to "BG",
            "+30" to "GR",
            "+372" to "EE",
            "+371" to "LV",
            "+370" to "LT",
            "+385" to "HR",
            "+386" to "SI",
            "+387" to "BA",
            "+381" to "RS",
            "+389" to "MK",
            "+355" to "AL",
            "+380" to "UA",
            "+7" to "RU/KZ",
            "+374" to "AM",
            "+995" to "GE",
            "+90" to "TR",
            "+972" to "IL",
            "+98" to "IR",
            "+966" to "SA",
            "+971" to "AE",
            "+55" to "BR",
            "+52" to "MX",
            "+27" to "ZA",
            "+254" to "KE",
            "+251" to "ET",
            "+252" to "SO",
        )

        private val COUNTRY_CODES_BY_PREFIX_LENGTH = COUNTRY_CODES.sortedByDescending { it.first.length }

        /** Returns a clean localized region label for [dialCode] in [language] without mixed-script text. */
        fun localizedCountryName(dialCode: String, language: ai.sol.next.i18n.SolLanguage): String {
            val iso = COUNTRY_CODES.firstOrNull { it.first == dialCode }?.second ?: return dialCode
            val loc = language.toLocale()
            if (iso == "US/CA") {
                val us = Locale("", "US").getDisplayCountry(loc).ifBlank { "US" }
                val ca = Locale("", "CA").getDisplayCountry(loc).ifBlank { "CA" }
                return "$us / $ca"
            }
            if (iso == "RU/KZ") {
                val ru = Locale("", "RU").getDisplayCountry(loc).ifBlank { "RU" }
                val kz = Locale("", "KZ").getDisplayCountry(loc).ifBlank { "KZ" }
                return "$ru / $kz"
            }
            if (iso == "CN") {
                return when (language) {
                    ai.sol.next.i18n.SolLanguage.ZH_CN -> "中国大陆"
                    ai.sol.next.i18n.SolLanguage.ZH_TW, ai.sol.next.i18n.SolLanguage.ZH_HK -> "中國大陸"
                    else -> Locale("", "CN").getDisplayCountry(loc).ifBlank { "China" }
                }
            }
            return Locale("", iso).getDisplayCountry(loc).ifBlank { iso }
        }

        private fun defaultOtpLang(): String =
            Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" }?.take(16) ?: "en"

        private fun defaultAuthHttpClient(): OkHttpClient =
            SolSharedHttp.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()

        internal fun normalizeCountryCode(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return if (digits.isBlank()) "+86" else "+$digits"
        }

        internal fun isValidPhoneNumber(countryCode: String, digits: String): Boolean {
            val cc = normalizeCountryCode(countryCode)
            val clean = digits.filter { it.isDigit() }
            return if (cc == "+86") {
                clean.length == 11 && clean.startsWith('1') && clean[1] in '3'..'9'
            } else {
                clean.length in 7..15
            }
        }

        internal fun isValidEmail(raw: String): Boolean {
            val clean = raw.trim()
            if (clean.length !in 6..120 || clean.any { it.isWhitespace() }) return false
            val atIdx = clean.indexOf('@')
            if (atIdx <= 0 || atIdx != clean.lastIndexOf('@') || atIdx >= clean.lastIndex - 2) return false
            val domain = clean.substring(atIdx + 1)
            return domain.contains('.') && !domain.startsWith('.') && !domain.endsWith('.')
        }

        internal fun isValidUsername(raw: String): Boolean {
            val s = raw.trim()
            if (s.length !in 3..24 || s.contains("..") || s.endsWith('.')) return false
            val first = s.first()
            if (first !in 'a'..'z' && first !in 'A'..'Z') return false
            return s.all { c ->
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' || c == '.'
            }
        }

        private const val PASSCODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

        /** Normalizes a 16-char quick-start recovery passcode (`SOL-XXXX-XXXX-XXXX-XXXX`). */
        internal fun normalizePasscode(raw: String): String? {
            val cleaned = raw
                .filter { !it.isWhitespace() && it != '-' && it != '_' }
                .uppercase(Locale.ROOT)
            val body = cleaned.removePrefix("SOL")
            if (body.length != 16 || body.any { it !in PASSCODE_ALPHABET }) return null
            return "SOL-${body.substring(0, 4)}-${body.substring(4, 8)}-${body.substring(8, 12)}-${body.substring(12, 16)}"
        }

        internal fun parseIdentifier(rawIdentifier: String, countryCode: String = "+86"): NormalizedIdentifier? {
            val trimmed = rawIdentifier.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains('@')) {
                val lower = trimmed.lowercase(Locale.ROOT)
                return if (isValidEmail(lower)) NormalizedIdentifier(canonical = lower, isEmail = true) else null
            }
            if (trimmed.any { it.isLetter() }) {
                val lower = trimmed.lowercase(Locale.ROOT)
                return if (isValidUsername(lower)) {
                    NormalizedIdentifier(
                        canonical = "user:$lower",
                        isEmail = false,
                        isUsername = true,
                        username = lower,
                    )
                } else null
            }
            if (trimmed.startsWith('+')) {
                val allDigits = trimmed.drop(1).filter { it.isDigit() }
                if (allDigits.startsWith("86") && allDigits.length == 13) {
                    val local = allDigits.drop(2)
                    return if (isValidPhoneNumber("+86", local)) {
                        NormalizedIdentifier("+86$local", isEmail = false, rawDigits = local, countryCode = "+86")
                    } else null
                }
                for ((cc, _) in COUNTRY_CODES_BY_PREFIX_LENGTH) {
                    val ccDigits = cc.drop(1)
                    if (allDigits.startsWith(ccDigits)) {
                        val local = allDigits.drop(ccDigits.length)
                        if (isValidPhoneNumber(cc, local)) {
                            return NormalizedIdentifier("$cc$local", isEmail = false, rawDigits = local, countryCode = cc)
                        }
                    }
                }
                return if (allDigits.length in 8..15) {
                    NormalizedIdentifier("+$allDigits", isEmail = false, rawDigits = allDigits, countryCode = "+")
                } else null
            }
            val cc = normalizeCountryCode(countryCode)
            val digits = trimmed.filter { it.isDigit() }
            return if (isValidPhoneNumber(cc, digits)) {
                NormalizedIdentifier("$cc$digits", isEmail = false, rawDigits = digits, countryCode = cc)
            } else null
        }

        internal fun invalidIdentifierMessage(
            raw: String,
            countryCode: String,
            language: ai.sol.next.i18n.SolLanguage? = null,
        ): String {
            fun l(zh: String, en: String): String =
                if (language != null) ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(language, zh, en)
                else ai.sol.next.i18n.SolLabels.show(zh)
            val trimmed = raw.trim()
            return when {
                trimmed.isEmpty() -> l("请输入手机号、邮箱地址或用户名", "Enter your phone number, email address, or username")
                trimmed.contains('@') -> l("请输入正确的邮箱地址（如 name@example.com）", "Enter a valid email address (e.g. name@example.com)")
                trimmed.any { it.isLetter() } -> l("用户名需 3–24 位且以英文字母开头，仅支持字母、数字、_、-、.", "Username must be 3–24 chars starting with a letter (letters, digits, _, -, .)")
                normalizeCountryCode(countryCode) == "+86" -> l("请输入正确的 11 位中国大陆手机号、邮箱或用户名", "Enter a valid 11-digit mainland China phone number, email, or username")
                else -> l("请输入正确的手机号码（7–15 位数字）、邮箱或用户名", "Enter a valid phone number (7–15 digits), email, or username")
            }
        }

        internal fun evaluatePasswordStrength(password: String): PasswordStrength {
            if (password.isEmpty()) return PasswordStrength.NONE
            if (password.length < MIN_PASSWORD_LENGTH) return PasswordStrength.WEAK
            var classes = 0
            if (password.any { it.isLowerCase() }) classes++
            if (password.any { it.isUpperCase() }) classes++
            if (password.any { it.isDigit() }) classes++
            if (password.any { !it.isLetterOrDigit() && !it.isWhitespace() }) classes++
            return when {
                password.length >= 10 && classes >= 3 -> PasswordStrength.STRONG
                password.length >= 12 && classes >= 2 -> PasswordStrength.STRONG
                password.length >= 8 && classes >= 2 -> PasswordStrength.MEDIUM
                else -> PasswordStrength.WEAK
            }
        }

        internal fun maskPhone(rawDigits: String): String {
            val d = rawDigits.filter { it.isDigit() }
            return when {
                d.length >= 11 -> "${d.take(3)}****${d.takeLast(4)}"
                d.length >= 7 -> "${d.take(2)}***${d.takeLast(2)}"
                else -> d
            }
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].code xor b[i].code)
            }
            return diff == 0
        }

        internal fun stableUid(provider: String, subject: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest("$provider:$subject".toByteArray(Charsets.UTF_8))
            return "${provider}_${digest.take(8).joinToString("") { "%02x".format(it) }}"
        }

        private fun computeAvatarInitial(
            displayName: String,
            provider: AuthProvider,
            phoneDigits: String = "",
        ): String {
            if (provider == AuthProvider.PHONE && phoneDigits.length >= 2 && displayName.contains('*')) {
                return phoneDigits.takeLast(2)
            }
            val first = displayName.trim().firstOrNull { it != '*' && !it.isWhitespace() }
            return first?.uppercaseChar()?.toString() ?: when (provider) {
                AuthProvider.GOOGLE -> "G"
                AuthProvider.WECHAT -> "微"
                AuthProvider.QQ -> "Q"
                AuthProvider.FEISHU -> "飞"
                AuthProvider.EMAIL -> "M"
                AuthProvider.USERNAME -> "U"
                AuthProvider.PASSCODE -> "K"
                else -> "S"
            }
        }

        private fun JsonObject.str(key: String): String =
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

        private fun JsonObject.bool(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.strList(key: String): List<String> =
            (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
    }
}
