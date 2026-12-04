/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.social

import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.net.withAnonymousRegionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * **Sol Square — Mature X-Style Global Community & Phone-to-Phone "碰一碰交友" Client (Pure-JVM)**
 *
 * Powers:
 *  1. Global X-style timeline (`For You`, `Following`, `Plugins`, `Friends`), replies, likes, reposts,
 *     follows, embedded installable plugin cards, user profiles, and report/block moderation.
 *  2. Phone-to-phone "碰一碰交友" (`solnext://friend?...`) NDEF / BLE / QR handshake serialization,
 *     mutual friend persistence, and instant peer discovery.
 */
object SolSocialSquareClient {

    const val DEFAULT_SOCIAL_API_BASE = "https://webui.67-230-181-51.sslip.io/sol-world/v1/social"

    @Serializable
    data class AttachedPluginSummary(
        val id: String,
        val name: String,
        val tagline: String,
        val version: String = "1.0.0",
        val brandId: String = "",
        val iconEmoji: String = "🧩",
    )

    @Serializable
    data class SocialPost(
        val id: String,
        val authorUid: String,
        val authorName: String,
        val authorHandle: String,
        val authorBio: String = "",
        val authorVerified: Boolean = false,
        val authorBadge: String = "",
        val content: String,
        val tags: List<String> = emptyList(),
        val pluginCard: AttachedPluginSummary? = null,
        val parentPostId: String = "",
        val likeCount: Int = 0,
        val repostCount: Int = 0,
        val replyCount: Int = 0,
        val likedByMe: Boolean = false,
        val repostedByMe: Boolean = false,
        val followingAuthor: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class BumpFriendCard(
        val uid: String,
        val displayName: String,
        val handle: String,
        val bio: String = "",
        val featuredPluginId: String = "",
        val featuredPluginName: String = "",
        val via: String = "bump", // nfc | ble | qr | link
        val metAtMs: Long = System.currentTimeMillis(),
        val mutual: Boolean = true,
    )

    @Serializable
    data class UserProfileStats(
        val uid: String,
        val displayName: String,
        val handle: String,
        val bio: String = "",
        val verified: Boolean = false,
        val followersCount: Int = 0,
        val followingCount: Int = 0,
        val bumpFriendsCount: Int = 0,
        val postsCount: Int = 0,
    )

    data class ActionResult<T>(
        val ok: Boolean,
        val message: String = "",
        val data: T? = null,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** Encodes a compact, dense-free scannable NFC / BLE / QR friend card URI (`solnext://friend?...`). */
    fun buildBumpFriendUri(card: BumpFriendCard): String {
        fun enc(v: String) = URLEncoder.encode(v.trim(), "UTF-8")
        return buildString {
            append("solnext://friend?uid=").append(enc(card.uid.take(40)))
            append("&name=").append(enc(card.displayName.take(28)))
            append("&handle=").append(enc(normalizeHandle(card.handle)))
            if (card.featuredPluginId.isNotBlank()) append("&pid=").append(enc(card.featuredPluginId.take(48)))
            if (card.featuredPluginName.isNotBlank()) append("&pname=").append(enc(card.featuredPluginName.take(28)))
        }
    }

    /** Parses a `solnext://friend?...` NFC / BLE / QR tap-to-befriend URI cleanly. */
    fun parseBumpFriendUri(rawUri: String, via: String = "bump"): BumpFriendCard? {
        val trimmed = rawUri.trim()
        if (!trimmed.startsWith("solnext://friend", ignoreCase = true)) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val params = parseQueryParams(uri.rawQuery.orEmpty())
        val uid = params["uid"].orEmpty().trim()
        val name = params["name"].orEmpty().trim()
        if (uid.length < 3 || name.isEmpty()) return null
        val handle = normalizeHandle(params["handle"].orEmpty().ifBlank { uid.take(10) })
        return BumpFriendCard(
            uid = uid.take(48),
            displayName = name.take(32),
            handle = handle,
            bio = params["bio"].orEmpty().take(120),
            featuredPluginId = params["pid"].orEmpty().take(64),
            featuredPluginName = params["pname"].orEmpty().take(36),
            via = via,
            metAtMs = System.currentTimeMillis(),
            mutual = true,
        )
    }

    fun normalizeHandle(raw: String): String {
        val cleaned = raw.trim().removePrefix("@").lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() || it == '_' }
            .take(20)
        return "@" + cleaned.ifBlank { "sol_user" }
    }

    fun extractHashtags(text: String): List<String> =
        Regex("""#([A-Za-z0-9_\u4e00-\u9fa5]{1,24})""")
            .findAll(text)
            .map { "#${it.groupValues[1]}" }
            .distinct()
            .take(6)
            .toList()

    fun formatRelativeTime(createdAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (createdAtMs <= 0L) return "刚刚"
        val diffSec = ((nowMs - createdAtMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 45L -> "刚刚"
            diffSec < 3600L -> "${diffSec / 60L}分钟前"
            diffSec < 86400L -> "${diffSec / 3600L}小时前"
            diffSec < 86400L * 30L -> "${diffSec / 86400L}天前"
            else -> "${diffSec / (86400L * 30L)}个月前"
        }
    }

    /** Curated welcome / starter posts shown when offline or bootstrapping a fresh community node. */
    fun starterCommunityPosts(): List<SocialPost> {
        val now = System.currentTimeMillis()
        return listOf(
            SocialPost(
                id = "seed_sol_welcome",
                authorUid = "uid_chongyang",
                authorName = "Chongyang · Sol 创作者",
                authorHandle = "@chongyang",
                authorBio = "Building Sol Next — Open-Source Android Native Agent OS",
                authorVerified = true,
                authorBadge = "官方",
                content = "欢迎来到 Sol 全球广场！🌍\n这里就像属于 Sol Next 玩家与开发者的 X 广场：分享你的四屏并发玩法、开源插件、AI 工作流，或者跟身边的朋友两台手机「碰一碰」直接互加好友、互传插件！\n#SolNext #开源插件生态 #碰一碰交友",
                tags = listOf("#SolNext", "#开源插件生态", "#碰一碰交友"),
                pluginCard = AttachedPluginSummary(
                    id = "dev.sol.quad-price-hunter",
                    name = "四屏全网比价猎手",
                    tagline = "同步拉起淘宝、京东、拼多多、闲鱼四屏实时比价",
                    version = "1.2.0",
                    iconEmoji = "🏆",
                ),
                likeCount = 128,
                repostCount = 34,
                replyCount = 19,
                createdAtMs = now - 35L * 60_000L,
            ),
            SocialPost(
                id = "seed_notion_sentry",
                authorUid = "uid_sol_eco",
                authorName = "Sol 开源生态社区",
                authorHandle = "@sol_community",
                authorBio = "Open-Source Plugins, MCP Integrations & Agent Workflows",
                authorVerified = true,
                authorBadge = "生态",
                content = "🚀 开源插件广场正式开放开发者投稿！支持标准 sol-plugin.json 清单与官方远程 OAuth 2.1（Notion / Sentry / GitHub / Cloudflare / Figma），点下面卡片即可 1 秒安装到你的 Sol Next Agent 中！\n#Sol插件 #MCP #CloudflareWorkersAI",
                tags = listOf("#Sol插件", "#MCP", "#CloudflareWorkersAI"),
                pluginCard = AttachedPluginSummary(
                    id = "dev.sol.notion-second-brain",
                    name = "Notion 第二大脑同步器",
                    tagline = "官方 OAuth 2.1 接入 Notion 数据库与知识库同步",
                    version = "1.1.0",
                    brandId = "notion",
                    iconEmoji = "📓",
                ),
                likeCount = 96,
                repostCount = 27,
                replyCount = 12,
                createdAtMs = now - 2L * 3600_000L,
            ),
            SocialPost(
                id = "seed_edge_dev",
                authorUid = "uid_edge_builders",
                authorName = "Edge Builders",
                authorHandle = "@edge_builders",
                authorBio = "Cloudflare Workers AI & Global Edge Agents",
                authorVerified = true,
                authorBadge = "开发者",
                content = "刚用 Sol Next 接入了 Cloudflare Workers AI + Sentry 官方远程 MCP，在地铁上手机直接查线上崩溃堆栈并派给家里电脑自动修 Bug，纯文本模型配合 Omni-Vision 看界面也快了一大截！⚡\n#CloudflareWorkersAI #Sentry #四屏玩法",
                tags = listOf("#CloudflareWorkersAI", "#Sentry", "#四屏玩法"),
                pluginCard = AttachedPluginSummary(
                    id = "dev.sol.sentry-oncall",
                    name = "Sentry 线上值班排障官",
                    tagline = "实时拉取 Sentry 崩溃堆栈并定位根因",
                    version = "1.0.4",
                    brandId = "sentry",
                    iconEmoji = "🛡️",
                ),
                likeCount = 74,
                repostCount = 18,
                replyCount = 9,
                createdAtMs = now - 5L * 3600_000L,
            ),
        )
    }

    private val ALLOWED_POST_ACTIONS = setOf("like", "repost")

    private fun isAllowedSocialBaseUrl(apiBaseUrl: String): Boolean {
        val clean = apiBaseUrl.trim()
        val parsed = clean.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        return when (parsed.scheme.lowercase(Locale.ROOT)) {
            "https" -> isLoopback || SolBrowserSafetyGuard.validateUrl(clean) == null
            "http" -> isLoopback
            else -> false
        }
    }

    private fun sanitizeBearerToken(raw: String): String =
        raw.replace("\r", "").replace("\n", "").trim()

    suspend fun fetchFeed(
        tab: String = "for_you",
        viewerUid: String,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
    ): ActionResult<List<SocialPost>> = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) {
            return@withContext ActionResult(false, "社区接口必须使用 HTTPS 协议", emptyList())
        }
        val url = "${apiBaseUrl.trimEnd('/')}/feed?tab=${URLEncoder.encode(tab, "UTF-8")}&uid=${URLEncoder.encode(viewerUid, "UTF-8")}"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .withAnonymousRegionHeader()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ActionResult(false, "HTTP ${resp.code}", emptyList())
                val raw = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(raw) as? JsonObject
                val arr = (root?.get("posts") as? JsonArray).orEmpty()
                val posts = arr.mapNotNull { runCatching { json.decodeFromString<SocialPost>(it.toString()) }.getOrNull() }
                ActionResult(true, "", posts)
            }
        }.getOrElse { ActionResult(false, it.message ?: "网络异常", emptyList()) }
    }

    suspend fun publishPost(
        authorUid: String,
        authorName: String,
        authorHandle: String,
        authorBio: String,
        content: String,
        parentPostId: String = "",
        pluginCard: AttachedPluginSummary? = null,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ): ActionResult<SocialPost> = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) {
            return@withContext ActionResult(false, "社区接口必须使用 HTTPS 协议")
        }
        val clean = content.trim()
        if (clean.isEmpty()) return@withContext ActionResult(false, "内容不能为空")
        val tags = extractHashtags(clean)
        val draft = SocialPost(
            id = "post_${System.currentTimeMillis()}_${(1000..9999).random()}",
            authorUid = authorUid,
            authorName = authorName.ifBlank { "Sol 探索者" },
            authorHandle = normalizeHandle(authorHandle),
            authorBio = authorBio,
            content = clean.take(800),
            tags = tags,
            pluginCard = pluginCard,
            parentPostId = parentPostId,
            createdAtMs = System.currentTimeMillis(),
        )
        val payload = json.encodeToString(draft).toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/posts")
            .post(payload)
            .header("Accept", "application/json")
            .withAnonymousRegionHeader()
        sanitizeBearerToken(bearerToken).takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        val req = reqBuilder.build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ActionResult(false, "发布失败（HTTP ${resp.code}）", draft)
                val raw = resp.body?.string().orEmpty()
                val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                val saved = root?.get("post")?.let { runCatching { json.decodeFromString<SocialPost>(it.toString()) }.getOrNull() } ?: draft
                ActionResult(true, "✓ 已发布到 Sol 全球广场", saved)
            }
        }.getOrElse { ActionResult(false, "已暂存本地，待网络恢复自动同步", draft) }
    }

    suspend fun fetchReplies(
        postId: String,
        viewerUid: String,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
    ): List<SocialPost> = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) return@withContext emptyList()
        val url = "${apiBaseUrl.trimEnd('/')}/posts/${URLEncoder.encode(postId, "UTF-8")}/replies?uid=${URLEncoder.encode(viewerUid, "UTF-8")}"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .withAnonymousRegionHeader()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val root = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
                (root?.get("replies") as? JsonArray).orEmpty().mapNotNull {
                    runCatching { json.decodeFromString<SocialPost>(it.toString()) }.getOrNull()
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun togglePostAction(
        postId: String,
        action: String, // "like" | "repost"
        viewerUid: String,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanAction = action.trim().lowercase(Locale.ROOT)
        if (cleanAction !in ALLOWED_POST_ACTIONS) return@withContext false
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) return@withContext false
        val body = buildJsonObject { put("uid", viewerUid) }.toString().toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/posts/${URLEncoder.encode(postId, "UTF-8")}/$cleanAction")
            .post(body)
            .withAnonymousRegionHeader()
        sanitizeBearerToken(bearerToken).takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        runCatching { client.newCall(reqBuilder.build()).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun toggleFollow(
        viewerUid: String,
        targetUid: String,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
        follow: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) return@withContext false
        val body = buildJsonObject {
            put("uid", viewerUid)
            put("targetUid", targetUid)
            put("follow", follow)
        }.toString().toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder().url("${apiBaseUrl.trimEnd('/')}/follow").post(body).withAnonymousRegionHeader()
        sanitizeBearerToken(bearerToken).takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        runCatching { client.newCall(reqBuilder.build()).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun syncBumpFriend(
        me: BumpFriendCard,
        peer: BumpFriendCard,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) return@withContext false
        val body = buildJsonObject {
            put("uid", me.uid)
            put("myName", me.displayName)
            put("myHandle", normalizeHandle(me.handle))
            put("peerUid", peer.uid)
            put("peerName", peer.displayName)
            put("peerHandle", normalizeHandle(peer.handle))
            put("via", peer.via)
        }.toString().toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder().url("${apiBaseUrl.trimEnd('/')}/bump-friend").post(body).withAnonymousRegionHeader()
        sanitizeBearerToken(bearerToken).takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        runCatching { client.newCall(reqBuilder.build()).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun reportPost(
        postId: String,
        reporterUid: String,
        reason: String,
        apiBaseUrl: String = DEFAULT_SOCIAL_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isAllowedSocialBaseUrl(apiBaseUrl)) return@withContext false
        val body = buildJsonObject {
            put("postId", postId)
            put("uid", reporterUid)
            put("reason", reason.take(120))
        }.toString().toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder().url("${apiBaseUrl.trimEnd('/')}/report").post(body).withAnonymousRegionHeader()
        sanitizeBearerToken(bearerToken).takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        runCatching { client.newCall(reqBuilder.build()).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        rawQuery.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault("")
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault("")
                if (k.isNotEmpty()) out[k] = v
            }
        }
        return out
    }
}
