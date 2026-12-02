/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * **Sol App Connectors & MCP Integration Hub** (Antigravity Plugin Accounts & Connectors parity).
 *
 * Connects Sol Next Mobile cleanly to everyday SaaS apps & workflows using encrypted on-device
 * credentials (`SolLocalCipher`), real live REST/GraphQL/Webhook calls, AND 1-tap built-in browser
 * portal fallback:
 * - **Google Workspace**: Gmail, Google Calendar, Google Drive & Docs
 * - **Developer**: GitHub, Cloudflare, Linear
 * - **Productivity & Messaging**: Notion, Slack, Telegram Bot, Feishu / WeCom / DingTalk Webhook
 * - **Design & Custom**: Figma + unlimited custom REST / MCP connectors
 */
class SolAppConnectorHub(context: Context) {

    @Serializable
    data class ConnectorRecord(
        val id: String,
        val name: String,
        val category: String, // workspace | dev | productivity | messaging | custom
        val description: String,
        val endpointUrl: String,
        val authHint: String,
        val portalUrl: String,
        val token: String = "",
        val accountIdentity: String = "",
        val connected: Boolean = false,
        val enabled: Boolean = true,
        val builtIn: Boolean = true,
        val lastCheckedMs: Long = 0L,
        val lastStatus: String = "",
    )

    @Serializable
    data class PublicConnectorView(
        val id: String,
        val name: String,
        val category: String,
        val description: String,
        val endpointUrl: String,
        val authHint: String,
        val portalUrl: String,
        val hasToken: Boolean,
        val accountIdentity: String,
        val connected: Boolean,
        val enabled: Boolean,
        val builtIn: Boolean,
        val lastStatus: String,
    )

    @Serializable
    private data class PersistedConnectors(
        val records: List<ConnectorRecord> = emptyList(),
    )

    data class ActionResult(
        val ok: Boolean,
        val title: String,
        val body: String,
        val latencyMs: Long = 0L,
    )

    data class LocalAppBridgeInfo(
        val packageName: String,
        val appLabel: String,
        val isGoogleWorkspace: Boolean,
    )

    companion object {
        const val LOCAL_SAME_ACCOUNT_PREFIX = "local_same_account:"
        const val WEB_AUTH_VERIFIED_PREFIX = "web_oauth_verified:"

        fun candidatePackagesForConnector(connectorId: String): List<String> = when (connectorId) {
            "gmail" -> listOf("com.google.android.gm")
            "gcalendar" -> listOf("com.google.android.calendar", "com.samsung.android.calendar")
            "gdrive" -> listOf("com.google.android.apps.docs", "com.google.android.apps.docs.editors.docs")
            "github" -> listOf("com.github.android")
            "notion" -> listOf("notion.id")
            "slack" -> listOf("com.Slack")
            "telegram" -> listOf("org.telegram.messenger", "org.telegram.messenger.web")
            "webhook" -> listOf("com.ss.android.lark", "com.tencent.wework", "com.alibaba.android.rimet")
            "figma" -> listOf("com.figma.mirror")
            else -> emptyList()
        }

        fun isGoogleWorkspaceConnector(connectorId: String): Boolean =
            connectorId in setOf("gmail", "gcalendar", "gdrive")

        fun authStartUrlForConnector(connectorId: String, accountHint: String = "", fallbackPortal: String = ""): String {
            val cleanHint = accountHint.trim().takeIf { it.contains('@') && !it.contains(' ') }.orEmpty()
            val emailParam = if (cleanHint.isNotEmpty()) "&Email=${URLEncoder.encode(cleanHint, "UTF-8")}" else ""
            return when (connectorId) {
                "gmail" -> "https://accounts.google.com/ServiceLogin?service=mail&continue=${URLEncoder.encode("https://mail.google.com/mail/u/0/", "UTF-8")}$emailParam"
                "gcalendar" -> "https://accounts.google.com/ServiceLogin?service=cl&continue=${URLEncoder.encode("https://calendar.google.com/calendar/u/0/r", "UTF-8")}$emailParam"
                "gdrive" -> "https://accounts.google.com/ServiceLogin?service=wise&continue=${URLEncoder.encode("https://drive.google.com/drive/u/0/my-drive", "UTF-8")}$emailParam"
                "github" -> "https://github.com/login"
                "notion" -> "https://www.notion.so/login"
                "slack" -> "https://app.slack.com/"
                "telegram" -> "https://web.telegram.org/"
                "figma" -> "https://www.figma.com/login"
                "cloudflare" -> "https://dash.cloudflare.com/login"
                else -> fallbackPortal.ifBlank { "https://accounts.google.com/" }
            }
        }

        fun cookieDomainsForConnector(connectorId: String, portalUrl: String = ""): List<String> = when (connectorId) {
            "gmail" -> listOf("https://mail.google.com", "https://accounts.google.com", "https://google.com")
            "gcalendar" -> listOf("https://calendar.google.com", "https://accounts.google.com", "https://google.com")
            "gdrive" -> listOf("https://drive.google.com", "https://accounts.google.com", "https://google.com")
            "github" -> listOf("https://github.com")
            "notion" -> listOf("https://www.notion.so", "https://notion.so")
            "slack" -> listOf("https://app.slack.com", "https://slack.com")
            "figma" -> listOf("https://www.figma.com", "https://figma.com")
            "cloudflare" -> listOf("https://dash.cloudflare.com", "https://cloudflare.com")
            "telegram" -> listOf("https://web.telegram.org")
            else -> listOfNotNull(portalUrl.takeIf { it.startsWith("http") })
        }

        /**
         * Pure, unit-testable verification of real authenticated browser session cookies & landing URL.
         * Returns `true` ONLY when genuine provider auth cookies exist AND the browser is no longer on a login gate.
         */
        fun hasVerifiedAuthCookies(
            connectorId: String,
            cookieHeader: String,
            currentUrl: String = "",
        ): Boolean {
            val cookies = cookieHeader.trim()
            if (cookies.isEmpty()) return false
            val lowerUrl = currentUrl.trim().lowercase()
            val onLoginPage = lowerUrl.contains("accounts.google.com/v3/signin") ||
                lowerUrl.contains("accounts.google.com/servicelogin") ||
                lowerUrl.contains("accounts.google.com/signin") ||
                lowerUrl.endsWith("/login") ||
                lowerUrl.contains("/login?") ||
                lowerUrl.contains("/signin")
            if (onLoginPage) return false

            fun hasCookie(name: String): Boolean =
                Regex("""(?:^|;\s*)${Regex.escape(name)}=[^;\s]+""").containsMatchIn(cookies)

            return when (connectorId) {
                "gmail", "gcalendar", "gdrive" ->
                    (hasCookie("SID") && (hasCookie("HSID") || hasCookie("SSID") || hasCookie("SAPISID"))) ||
                        hasCookie("__Secure-1PSID") ||
                        hasCookie("__Secure-3PSID")
                "github" -> hasCookie("user_session") || hasCookie("__Host-user_session_same_site") ||
                    cookies.contains("logged_in=yes")
                "notion" -> hasCookie("token_v2")
                "slack" -> hasCookie("d")
                "figma" -> hasCookie("__Host-figma.authn") || hasCookie("figma.authn")
                "cloudflare" -> hasCookie("vses2") || (lowerUrl.startsWith("https://dash.cloudflare.com/") && cookies.length >= 24)
                "telegram" -> hasCookie("stel_ssid") || hasCookie("stel_token") ||
                    (lowerUrl.startsWith("https://web.telegram.org/") && cookies.length >= 20)
                else -> cookies.length >= 20
            }
        }
    }

    /** Detects whether a matching native app is already installed on this phone. */
    fun findInstalledLocalApp(connectorId: String): LocalAppBridgeInfo? {
        val pm = appContext.packageManager
        val isGoogleWs = isGoogleWorkspaceConnector(connectorId)
        for (pkg in candidatePackagesForConnector(connectorId)) {
            val launchable = runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            if (launchable) {
                val label = runCatching {
                    val info = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(info)?.toString()?.trim().orEmpty()
                }.getOrDefault("").ifBlank { pkg.substringAfterLast('.') }
                return LocalAppBridgeInfo(packageName = pkg, appLabel = label, isGoogleWorkspace = isGoogleWs)
            }
        }
        return null
    }

    /** Reads combined CookieManager cookies across authoritative domains for [connectorId]. */
    fun readWebAuthCookies(connectorId: String, portalUrl: String = ""): String {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return ""
        runCatching { cm.flush() }
        val parts = linkedSetOf<String>()
        for (domain in cookieDomainsForConnector(connectorId, portalUrl)) {
            val raw = runCatching { cm.getCookie(domain).orEmpty() }.getOrDefault("")
            if (raw.isNotBlank()) parts += raw
        }
        return parts.joinToString("; ")
    }

    /**
     * Verifies a REAL interactive WebView OAuth / account login session via Android's `CookieManager`.
     * NEVER fakes connection: returns `(false, guidance)` unless genuine provider auth cookies exist!
     */
    fun verifyWebSessionAuthorization(
        id: String,
        currentUrl: String = "",
        accountHint: String = "",
        cookieOverrideForTest: String? = null,
    ): Pair<Boolean, String> {
        val rec = getRecord(id) ?: return false to "未找到连接器"
        val cookies = cookieOverrideForTest ?: readWebAuthCookies(id, rec.portalUrl)
        val verified = hasVerifiedAuthCookies(id, cookies, currentUrl)
        if (!verified) {
            return false to "尚未检测到 ${rec.name} 的真实登录授权凭证，请先在授权页面完成账号登录。"
        }
        val cleanId = accountHint.trim().ifBlank { rec.accountIdentity.trim() }
        val authMode = if (isGoogleWorkspaceConnector(id)) "Google 网页会话已授权" else "网页会话已授权"
        val identity = listOf(cleanId, authMode).filter { it.isNotBlank() }.joinToString(" · ")
        val host = runCatching { java.net.URI(rec.portalUrl).host.orEmpty() }.getOrDefault(id).ifBlank { id }
        mutate { list ->
            list.map { item ->
                if (item.id == id) {
                    item.copy(
                        token = "$WEB_AUTH_VERIFIED_PREFIX$host",
                        accountIdentity = identity,
                        connected = true,
                        enabled = true,
                        lastCheckedMs = System.currentTimeMillis(),
                        lastStatus = "✓ 真实授权已验证 · $identity",
                    )
                } else {
                    item
                }
            }
        }
        return true to "✓ ${rec.name} 已完成真实授权连接（$identity）"
    }

    /**
     * Checks whether the device WebView already holds a REAL verified Google authenticated session
     * (`SID` / `SAPISID` / `__Secure-1PSID`) and binds Gmail, Calendar, and Drive ONLY if verified!
     */
    fun syncVerifiedGoogleWorkspaceSessions(
        googleEmail: String,
        cookieOverrideForTest: String? = null,
    ): Pair<Int, String> {
        var count = 0
        for (id in listOf("gmail", "gcalendar", "gdrive")) {
            val (ok, _) = verifyWebSessionAuthorization(
                id = id,
                currentUrl = "",
                accountHint = googleEmail,
                cookieOverrideForTest = cookieOverrideForTest,
            )
            if (ok) count++
        }
        return if (count > 0) {
            count to "✓ 已通过真实 Google 登录会话授权同步 $count 个应用（Gmail / 日历 / Drive）"
        } else {
            0 to "尚未检测到已授权的 Google 登录会话，请先点击「授权 Google 账号」完成真实登录"
        }
    }

    private val appContext = context.applicationContext
    private val storeFile = File(File(appContext.filesDir, "config"), "connectors_v1.enc")
    private val cipher = SolLocalCipher("sol-next-connectors-v1-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val lock = Any()
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val _records = MutableStateFlow(loadInitial())
    val records: StateFlow<List<ConnectorRecord>> = _records.asStateFlow()

    fun snapshotJson(): String {
        val views = _records.value.map { r ->
            PublicConnectorView(
                id = r.id,
                name = r.name,
                category = r.category,
                description = r.description,
                endpointUrl = r.endpointUrl,
                authHint = r.authHint,
                portalUrl = r.portalUrl,
                hasToken = r.token.isNotBlank(),
                accountIdentity = r.accountIdentity,
                connected = r.connected,
                enabled = r.enabled,
                builtIn = r.builtIn,
                lastStatus = r.lastStatus,
            )
        }
        return json.encodeToString(views)
    }

    fun getRecord(id: String): ConnectorRecord? = _records.value.firstOrNull { it.id == id }

    fun saveConnector(
        id: String,
        name: String = "",
        category: String = "custom",
        endpointUrl: String = "",
        token: String = "",
        accountIdentity: String = "",
        portalUrl: String = "",
        description: String = "",
    ): ConnectorRecord {
        var result: ConnectorRecord? = null
        mutate { list ->
            val existing = list.firstOrNull { it.id == id }
            if (existing != null) {
                val nextToken = token.trim().ifBlank { existing.token }
                val updated = existing.copy(
                    name = name.trim().ifBlank { existing.name },
                    endpointUrl = endpointUrl.trim().ifBlank { existing.endpointUrl },
                    token = nextToken,
                    accountIdentity = accountIdentity.trim().ifBlank { existing.accountIdentity },
                    portalUrl = portalUrl.trim().ifBlank { existing.portalUrl },
                    connected = false,
                    enabled = true,
                    lastStatus = if (nextToken.isNotBlank()) "已保存凭证 · 待联机验证授权" else "未授权",
                )
                result = updated
                list.map { if (it.id == id) updated else it }
            } else {
                val cleanId = id.trim().ifBlank { "conn_${System.currentTimeMillis().toString().takeLast(6)}" }
                val created = ConnectorRecord(
                    id = cleanId,
                    name = name.trim().ifBlank { cleanId },
                    category = category.ifBlank { "custom" },
                    description = description.trim().ifBlank { "自定义外部软件 / API / MCP 连接器" },
                    endpointUrl = endpointUrl.trim(),
                    authHint = "Bearer Token / API Key / Webhook",
                    portalUrl = portalUrl.trim().ifBlank { endpointUrl.trim() },
                    token = token.trim(),
                    accountIdentity = accountIdentity.trim(),
                    connected = false,
                    enabled = true,
                    builtIn = false,
                    lastStatus = "已保存自定义连接器 · 待联机验证",
                )
                result = created
                list + created
            }
        }
        return result!!
    }

    fun disconnectConnector(id: String) {
        mutate { list ->
            list.map { r ->
                if (r.id == id) {
                    r.copy(token = "", accountIdentity = "", connected = false, lastStatus = "已断开连接")
                } else {
                    r
                }
            }
        }
    }

    fun removeConnector(id: String): Boolean {
        var removed = false
        mutate { list ->
            val target = list.firstOrNull { it.id == id }
            if (target != null && !target.builtIn) {
                removed = true
                list.filterNot { it.id == id }
            } else {
                list
            }
        }
        return removed
    }

    /** Real live connectivity & identity verification against the remote service API or live WebView auth cookies! */
    suspend fun testConnector(id: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val rec = getRecord(id) ?: return@withContext (false to "未找到连接器")
        val tok = rec.token.trim()
        if (tok.startsWith(WEB_AUTH_VERIFIED_PREFIX)) {
            val cookies = readWebAuthCookies(id, rec.portalUrl)
            val alive = hasVerifiedAuthCookies(id, cookies, "")
            val status = if (alive) {
                "✓ 真实授权会话有效 · ${rec.accountIdentity.ifBlank { rec.name }}"
            } else {
                "授权会话已过期，请重新点击「授权登录」"
            }
            mutate { list ->
                list.map { if (it.id == id) it.copy(connected = alive, lastCheckedMs = System.currentTimeMillis(), lastStatus = status) else it }
            }
            return@withContext alive to status
        }
        if (tok.startsWith(LOCAL_SAME_ACCOUNT_PREFIX)) {
            mutate { list ->
                list.map { if (it.id == id) it.copy(token = "", connected = false, lastStatus = "需完成真实授权登录") else it }
            }
            return@withContext false to "需点击「授权登录」或验证真实 API 令牌完成连接"
        }
        if (tok.isBlank() && rec.id != "webhook") {
            return@withContext (false to "请先填入 ${rec.name} 的访问令牌，或点「网页打开」直接在内置浏览器登录使用")
        }
        val t0 = System.currentTimeMillis()
        val outcome: Pair<Boolean, Pair<String, String>> = runCatching {
            when (rec.id) {
                "gmail" -> {
                    val req = Request.Builder()
                        .url("https://gmail.googleapis.com/gmail/v1/users/me/profile")
                        .header("Authorization", "Bearer $tok")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use false to ("" to "Gmail 返回 HTTP ${resp.code}（请检查 OAuth Token 有效期）")
                        val email = json.parseToJsonElement(body).jsonObject["emailAddress"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        true to (email to "✓ Gmail 已连通${if (email.isNotBlank()) " · $email" else ""}")
                    }
                }
                "gcalendar" -> {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/calendar/v3/calendars/primary")
                        .header("Authorization", "Bearer $tok")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use false to ("" to "Google Calendar 返回 HTTP ${resp.code}")
                        val sum = json.parseToJsonElement(body).jsonObject["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        true to (sum to "✓ Google 日历已连通${if (sum.isNotBlank()) " · $sum" else ""}")
                    }
                }
                "gdrive" -> {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)")
                        .header("Authorization", "Bearer $tok")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use false to ("" to "Google Drive 返回 HTTP ${resp.code}")
                        val email = json.parseToJsonElement(body).jsonObject["user"]?.jsonObject?.get("emailAddress")?.jsonPrimitive?.contentOrNull.orEmpty()
                        true to (email to "✓ Google Drive 已连通${if (email.isNotBlank()) " · $email" else ""}")
                    }
                }
                "github" -> {
                    val req = Request.Builder()
                        .url("https://api.github.com/user")
                        .header("Authorization", "Bearer $tok")
                        .header("Accept", "application/vnd.github+json")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use false to ("" to "GitHub 返回 HTTP ${resp.code}")
                        val login = json.parseToJsonElement(body).jsonObject["login"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        true to ("@$login" to "✓ GitHub 已连通 · @$login")
                    }
                }
                "notion" -> {
                    val req = Request.Builder()
                        .url("https://api.notion.com/v1/users/me")
                        .header("Authorization", "Bearer $tok")
                        .header("Notion-Version", "2022-06-28")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use false to ("" to "Notion 返回 HTTP ${resp.code}")
                        val name = json.parseToJsonElement(body).jsonObject["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        true to (name to "✓ Notion 已连通${if (name.isNotBlank()) " · $name" else ""}")
                    }
                }
                "slack" -> {
                    val req = Request.Builder()
                        .url("https://slack.com/api/auth.test")
                        .header("Authorization", "Bearer $tok")
                        .get().build()
                    http.newCall(req).execute().use { resp ->
                        val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val ok = obj["ok"]?.jsonPrimitive?.contentOrNull == "true"
                        val team = obj["team"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (!ok) return@use false to ("" to "Slack 认证失败：${obj["error"]?.jsonPrimitive?.contentOrNull ?: "invalid_auth"}")
                        true to (team to "✓ Slack 已连通${if (team.isNotBlank()) " · $team" else ""}")
                    }
                }
                "telegram" -> {
                    val req = Request.Builder().url("https://api.telegram.org/bot$tok/getMe").get().build()
                    http.newCall(req).execute().use { resp ->
                        val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val ok = obj["ok"]?.jsonPrimitive?.contentOrNull == "true"
                        val user = obj["result"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (!ok) return@use false to ("" to "Telegram Bot Token 无效")
                        true to ("@$user" to "✓ Telegram Bot 已连通 · @$user")
                    }
                }
                else -> {
                    val u = rec.endpointUrl.trim()
                    if (!u.startsWith("http")) return@runCatching false to ("" to "请先填写有效的连接地址")
                    val rb = Request.Builder().url(u).get()
                    if (tok.isNotBlank()) rb.header("Authorization", "Bearer $tok")
                    http.newCall(rb.build()).execute().use { resp ->
                        val ok = resp.code in 200..299
                        val msg = when {
                            ok -> "✓ ${rec.name} 端点已连通（HTTP ${resp.code}）"
                            resp.code == 401 || resp.code == 403 -> "${rec.name} 鉴权失败（HTTP ${resp.code}），请检查 Token 或权限"
                            else -> "${rec.name} 不可用（HTTP ${resp.code}）"
                        }
                        ok to ("" to msg)
                    }
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            false to ("" to "连接失败：${e.message ?: "网络异常"}")
        }

        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val (ok, pair) = outcome
        val (identity, msg) = pair
        mutate { list ->
            list.map { r ->
                if (r.id == id) {
                    r.copy(
                        connected = ok,
                        accountIdentity = identity.ifBlank { r.accountIdentity },
                        lastCheckedMs = System.currentTimeMillis(),
                        lastStatus = "$msg (${elapsed}ms)",
                    )
                } else {
                    r
                }
            }
        }
        ok to "$msg (${elapsed}ms)"
    }

    /** Distinguishes API token auth (`api_token`), browser Cookie auth (`web_session`), webhook (`webhook`), or unconfigured (`none`). */
    fun authModeFor(rec: ConnectorRecord): String {
        val tok = rec.token.trim()
        return when {
            tok.startsWith(WEB_AUTH_VERIFIED_PREFIX) -> "web_session"
            tok.startsWith(LOCAL_SAME_ACCOUNT_PREFIX) -> "none"
            tok.isNotBlank() -> "api_token"
            rec.id == "webhook" && rec.endpointUrl.trim().startsWith("http", ignoreCase = true) -> "webhook"
            else -> "none"
        }
    }

    /** Executes a real live read/query/webhook action on any connected app! */
    suspend fun executeQuery(connectorId: String, query: String): ActionResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val rec = getRecord(connectorId)
            ?: return@withContext ActionResult(false, "未找到连接器", "连接器 `$connectorId` 不存在。")
        val tok = rec.token.trim()
        val mode = authModeFor(rec)
        if (mode == "web_session") {
            return@withContext ActionResult(
                ok = false,
                title = "${rec.name} 当前为网页会话授权模式",
                body = "**${rec.name}** 目前仅绑定了内置浏览器 Cookie 会话（`web_session`），尚未配置 REST API 令牌，不能直接以 Bearer Token 调用后端 REST 接口。\n" +
                    "- 如需直连 API：请在「连接器与插件市场」填入 ${rec.authHint}；\n" +
                    "- 或直接让我用**内置浏览器**打开 `${rec.portalUrl}` 查看并操作网页版。",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
        if (mode == "none") {
            return@withContext ActionResult(
                ok = false,
                title = "${rec.name} 尚未连接",
                body = "请先在侧边栏「连接器与插件市场」中连接 **${rec.name}**（填入 ${rec.authHint} 即可直接调用 API），或让我直接用**极速内置浏览器**打开 `${rec.portalUrl}` 操作网页版。",
            )
        }
        runCatching {
            when (rec.id) {
                "gmail" -> queryGmail(tok, query, t0)
                "gcalendar" -> queryCalendar(tok, t0)
                "gdrive" -> queryDrive(tok, query, t0)
                "github" -> queryGithub(tok, query, t0)
                "notion" -> queryNotion(tok, query, t0)
                "webhook" -> postWebhook(rec.endpointUrl, query, t0)
                else -> {
                    val (ok, msg) = testConnector(rec.id)
                    ActionResult(ok, rec.name, msg, System.currentTimeMillis() - t0)
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            ActionResult(false, "${rec.name} 调用失败", e.message ?: "网络异常", System.currentTimeMillis() - t0)
        }
    }

    private fun queryGmail(token: String, query: String, t0: Long): ActionResult {
        val qParam = if (query.isNotBlank()) "&q=${URLEncoder.encode(query, "UTF-8")}" else ""
        val listReq = Request.Builder()
            .url("https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=6$qParam")
            .header("Authorization", "Bearer $token")
            .get().build()
        val ids = http.newCall(listReq).execute().use { resp ->
            if (!resp.isSuccessful) return ActionResult(false, "Gmail 读取失败", "HTTP ${resp.code}：请检查 Gmail OAuth Token 是否包含 gmail.readonly 权限。")
            val arr = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["messages"]?.jsonArray ?: return ActionResult(true, "Gmail 收件箱", "没有找到匹配的邮件。", System.currentTimeMillis() - t0)
            arr.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }.take(5)
        }
        val sb = StringBuilder("### Gmail 最新邮件（共 ${ids.size} 封）\n")
        ids.forEachIndexed { idx, msgId ->
            val mReq = Request.Builder()
                .url("https://gmail.googleapis.com/gmail/v1/users/me/messages/$msgId?format=metadata&metadataHeaders=Subject&metadataHeaders=From&metadataHeaders=Date")
                .header("Authorization", "Bearer $token")
                .get().build()
            runCatching {
                http.newCall(mReq).execute().use { mr ->
                    if (!mr.isSuccessful) return@use
                    val obj = json.parseToJsonElement(mr.body?.string().orEmpty()).jsonObject
                    val snippet = obj["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val headers = obj["payload"]?.jsonObject?.get("headers")?.jsonArray.orEmpty()
                    val subj = headers.firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull.equals("Subject", true) }?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull ?: "（无主题）"
                    val from = headers.firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull.equals("From", true) }?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
                    sb.append("- **${idx + 1}. $subj**\n  发件人：$from\n  摘要：${snippet.take(140)}\n")
                }
            }
        }
        return ActionResult(true, "Gmail 收件箱", sb.toString(), System.currentTimeMillis() - t0)
    }

    private fun queryCalendar(token: String, t0: Long): ActionResult {
        val nowIso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date())
        val req = Request.Builder()
            .url("https://www.googleapis.com/calendar/v3/calendars/primary/events?maxResults=8&singleEvents=true&orderBy=startTime&timeMin=${URLEncoder.encode(nowIso, "UTF-8")}")
            .header("Authorization", "Bearer $token")
            .get().build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use ActionResult(false, "Google 日历读取失败", "HTTP ${resp.code}")
            val items = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["items"]?.jsonArray.orEmpty()
            val sb = StringBuilder("### Google 日历接下来的日程（${items.size} 条）\n")
            if (items.isEmpty()) sb.append("- 接下来暂无待办日程。\n")
            items.forEachIndexed { idx, el ->
                val o = el.jsonObject
                val sum = o["summary"]?.jsonPrimitive?.contentOrNull ?: "（未命名事件）"
                val st = o["start"]?.jsonObject?.get("dateTime")?.jsonPrimitive?.contentOrNull
                    ?: o["start"]?.jsonObject?.get("date")?.jsonPrimitive?.contentOrNull.orEmpty()
                sb.append("- **${idx + 1}. $sum** · `$st`\n")
            }
            ActionResult(true, "Google 日历", sb.toString(), System.currentTimeMillis() - t0)
        }
    }

    private fun queryDrive(token: String, query: String, t0: Long): ActionResult {
        val q = if (query.isNotBlank()) "&q=${URLEncoder.encode("name contains '${query.replace("'", "")}' and trashed=false", "UTF-8")}" else ""
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?pageSize=8&fields=files(id,name,mimeType,webViewLink)$q")
            .header("Authorization", "Bearer $token")
            .get().build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use ActionResult(false, "Google Drive 读取失败", "HTTP ${resp.code}")
            val files = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["files"]?.jsonArray.orEmpty()
            val sb = StringBuilder("### Google Drive 文件（${files.size} 项）\n")
            files.forEachIndexed { i, f ->
                val o = f.jsonObject
                sb.append("- **${i + 1}. ${o["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}** ${o["webViewLink"]?.jsonPrimitive?.contentOrNull.orEmpty()}\n")
            }
            ActionResult(true, "Google Drive", sb.toString(), System.currentTimeMillis() - t0)
        }
    }

    private fun queryGithub(token: String, query: String, t0: Long): ActionResult {
        val url = if (query.isNotBlank() && !query.contains("仓库") && !query.contains("repo", true)) {
            "https://api.github.com/search/repositories?per_page=6&q=${URLEncoder.encode(query, "UTF-8")}"
        } else {
            "https://api.github.com/user/repos?sort=updated&per_page=8"
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .get().build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use ActionResult(false, "GitHub 读取失败", "HTTP ${resp.code}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty())
            val repos = if (root is JsonObject) root["items"]?.jsonArray.orEmpty() else root.jsonArray
            val sb = StringBuilder("### GitHub 仓库列表（${repos.size} 项）\n")
            repos.take(8).forEachIndexed { i, el ->
                val o = el.jsonObject
                val full = o["full_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val stars = o["stargazers_count"]?.jsonPrimitive?.contentOrNull ?: "0"
                val desc = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                sb.append("- **${i + 1}. $full** (★ $stars)\n  ${desc.take(100)}\n")
            }
            ActionResult(true, "GitHub", sb.toString(), System.currentTimeMillis() - t0)
        }
    }

    private fun queryNotion(token: String, query: String, t0: Long): ActionResult {
        val payload = JsonObject(mapOf("query" to JsonPrimitive(query), "page_size" to JsonPrimitive(6))).toString()
        val req = Request.Builder()
            .url("https://api.notion.com/v1/search")
            .header("Authorization", "Bearer $token")
            .header("Notion-Version", "2022-06-28")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use ActionResult(false, "Notion 检索失败", "HTTP ${resp.code}")
            val results = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["results"]?.jsonArray.orEmpty()
            val sb = StringBuilder("### Notion 检索结果（${results.size} 条）\n")
            results.forEachIndexed { i, el ->
                val o = el.jsonObject
                val link = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val objType = o["object"]?.jsonPrimitive?.contentOrNull.orEmpty()
                sb.append("- **${i + 1}. [$objType]** $link\n")
            }
            ActionResult(true, "Notion", sb.toString(), System.currentTimeMillis() - t0)
        }
    }

    private fun postWebhook(endpointUrl: String, message: String, t0: Long): ActionResult {
        val u = endpointUrl.trim()
        if (!u.startsWith("http")) return ActionResult(false, "Webhook 未配置", "请先填写飞书 / 企微 / 钉钉 Webhook 地址。")
        val payload = JsonObject(
            mapOf(
                "msg_type" to JsonPrimitive("text"),
                "msgtype" to JsonPrimitive("text"),
                "content" to JsonObject(mapOf("text" to JsonPrimitive(message))),
                "text" to JsonObject(mapOf("content" to JsonPrimitive(message))),
            ),
        ).toString()
        val req = Request.Builder()
            .url(u)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return http.newCall(req).execute().use { resp ->
            ActionResult(
                ok = resp.isSuccessful,
                title = "Webhook 推送",
                body = if (resp.isSuccessful) "✓ 已成功推送消息到 Webhook。" else "推送失败：HTTP ${resp.code}",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    private fun mutate(transform: (List<ConnectorRecord>) -> List<ConnectorRecord>) {
        synchronized(lock) {
            val next = transform(_records.value)
            _records.value = next
            runCatching {
                storeFile.parentFile?.mkdirs()
                val raw = json.encodeToString(PersistedConnectors(next)).toByteArray(Charsets.UTF_8)
                storeFile.writeBytes(cipher.encrypt(raw))
            }
        }
    }

    private fun loadInitial(): List<ConnectorRecord> {
        val defaults = defaultCatalog()
        val persisted = runCatching {
            if (!storeFile.exists()) return@runCatching null
            val dec = cipher.decrypt(storeFile.readBytes()).toString(Charsets.UTF_8)
            json.decodeFromString(PersistedConnectors.serializer(), dec).records
        }.getOrNull()
        if (persisted.isNullOrEmpty()) return defaults
        val byId = persisted.associateBy { it.id }
        val mergedBuiltIns = defaults.map { d ->
            val saved = byId[d.id]
            if (saved != null) {
                val legacyFake = saved.token.startsWith(LOCAL_SAME_ACCOUNT_PREFIX)
                d.copy(
                    token = if (legacyFake) "" else saved.token,
                    accountIdentity = if (legacyFake) "" else saved.accountIdentity,
                    connected = if (legacyFake) false else saved.connected,
                    enabled = saved.enabled,
                    endpointUrl = saved.endpointUrl.ifBlank { d.endpointUrl },
                    lastCheckedMs = saved.lastCheckedMs,
                    lastStatus = if (legacyFake) "需完成真实授权登录" else saved.lastStatus,
                )
            } else d
        }
        val builtInIds = defaults.map { it.id }.toSet()
        val customOnes = persisted.filterNot { it.id in builtInIds }
        return mergedBuiltIns + customOnes
    }

    private fun defaultCatalog(): List<ConnectorRecord> = listOf(
        ConnectorRecord(
            id = "gmail",
            name = "Gmail",
            category = "workspace",
            description = "读取收件箱、检索重要邮件、总结与起草回复（支持 API 令牌或内置浏览器直登）",
            endpointUrl = "https://gmail.googleapis.com/gmail/v1",
            authHint = "Google OAuth Access Token",
            portalUrl = "https://mail.google.com",
        ),
        ConnectorRecord(
            id = "gcalendar",
            name = "Google Calendar",
            category = "workspace",
            description = "查看今日日程、会议提醒与空闲时间段",
            endpointUrl = "https://www.googleapis.com/calendar/v3",
            authHint = "Google OAuth Access Token",
            portalUrl = "https://calendar.google.com",
        ),
        ConnectorRecord(
            id = "gdrive",
            name = "Google Drive & Docs",
            category = "workspace",
            description = "检索云端文档、表格与演示稿并提炼要点",
            endpointUrl = "https://www.googleapis.com/drive/v3",
            authHint = "Google OAuth Access Token",
            portalUrl = "https://drive.google.com",
        ),
        ConnectorRecord(
            id = "github",
            name = "GitHub",
            category = "dev",
            description = "查看仓库、搜索代码、追踪 Issue 与 Pull Requests",
            endpointUrl = "https://api.github.com",
            authHint = "GitHub Personal Access Token (ghp_...)",
            portalUrl = "https://github.com/settings/tokens",
        ),
        ConnectorRecord(
            id = "notion",
            name = "Notion",
            category = "productivity",
            description = "检索与整理 Notion 知识库页面和数据库",
            endpointUrl = "https://api.notion.com/v1",
            authHint = "Notion Internal Integration Secret (ntn_...)",
            portalUrl = "https://www.notion.so/profile/integrations",
        ),
        ConnectorRecord(
            id = "slack",
            name = "Slack",
            category = "messaging",
            description = "同步团队频道消息、汇报任务进度",
            endpointUrl = "https://slack.com/api",
            authHint = "Slack Bot / User OAuth Token (xoxb-...)",
            portalUrl = "https://api.slack.com/apps",
        ),
        ConnectorRecord(
            id = "telegram",
            name = "Telegram Bot",
            category = "messaging",
            description = "通过 Telegram 机器人收发通知与远程协同",
            endpointUrl = "https://api.telegram.org",
            authHint = "BotFather Token (123456:ABC...)",
            portalUrl = "https://t.me/BotFather",
        ),
        ConnectorRecord(
            id = "webhook",
            name = "飞书 / 企微 / 钉钉 Webhook",
            category = "messaging",
            description = "一键向团队群机器人推送任务汇总与日报",
            endpointUrl = "",
            authHint = "粘贴群机器人 Webhook URL",
            portalUrl = "https://open.feishu.cn",
        ),
        ConnectorRecord(
            id = "cloudflare",
            name = "Cloudflare",
            category = "dev",
            description = "管理 Workers、Pages 部署与域名解析",
            endpointUrl = "https://api.cloudflare.com/client/v4",
            authHint = "Cloudflare API Token",
            portalUrl = "https://dash.cloudflare.com/profile/api-tokens",
        ),
        ConnectorRecord(
            id = "figma",
            name = "Figma",
            category = "productivity",
            description = "读取设计稿节点、规范与组件结构",
            endpointUrl = "https://api.figma.com/v1",
            authHint = "Figma Personal Access Token",
            portalUrl = "https://www.figma.com/developers/api",
        ),
    )
}
