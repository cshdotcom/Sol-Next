/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.plugins

import ai.sol.next.core.SolProductIdentity
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Built-in Guided Service Integration Catalog & Official Remote OAuth 2.1 + PKCE + RFC 9728/8414/7591 Engine.
 *
 * Pure-JVM implementation (100% unit-testable with MockWebServer) powering 1-tap official remote
 * authorization for Notion, Sentry, GitHub, Cloudflare, Linear, Figma, Supabase, Vercel, Stripe, Slack,
 * plus guided AI cloud compute onboarding for Cloudflare Workers AI & Groq.
 */
object SolGuidedServiceCatalog {

    enum class AuthKind(val badgeZh: String) {
        REMOTE_MCP_OAUTH("官方 OAuth 2.1"),
        GITHUB_OAUTH("GitHub 官方授权"),
        CLOUD_AI_GUIDED("AI 云算力引导"),
    }

    enum class Category(val labelZh: String) {
        ALL("全部"),
        OFFICIAL_OAUTH("官方远程授权"),
        CLOUD_AI("AI 云算力"),
        DEV_OPS("研发与运维"),
        DOCS_COLLAB("文档与协作"),
    }

    data class ServiceSpec(
        val id: String,
        val brandId: String,
        val name: String,
        val tagline: String,
        val category: Category,
        val authKind: AuthKind,
        val endpointUrl: String,
        val officialPortalUrl: String,
        val docsUrl: String,
        val defaultScopes: String = "",
        val guideSteps: List<String>,
        val quickModels: List<String> = emptyList(),
        val defaultModel: String = "",
        val requiresAccountId: Boolean = false,
        val tokenLabel: String = "官方 Access Token / API Key",
        val tokenPlaceholder: String = "粘贴官方授权 Token",
        val accountIdPlaceholder: String = "",
        val keywords: List<String> = emptyList(),
    )

    val SERVICES: List<ServiceSpec> = listOf(
        ServiceSpec(
            id = "notion_mcp",
            brandId = "notion",
            name = "Notion",
            tagline = "官方远程 MCP · 读写页面、数据库搜索与知识库同步",
            category = Category.DOCS_COLLAB,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.notion.com/mcp",
            officialPortalUrl = "https://www.notion.so/profile/integrations",
            docsUrl = "https://developers.notion.com/docs/mcp",
            guideSteps = listOf(
                "点击「官方远程授权」将自动拉起 Notion 官方 OAuth 2.1 授权页",
                "在 Notion 中选择要开放的工作区和页面并点击「允许访问」",
                "授权后自动回跳 codex go，AES-256 加密保存并自动拉取全部 Notion 工具",
            ),
            tokenLabel = "Notion Integration Token（备选）",
            tokenPlaceholder = "ntn_... 或 secret_...",
            keywords = listOf("notion", "笔记", "知识库", "文档", "database", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "sentry_mcp",
            brandId = "sentry",
            name = "Sentry",
            tagline = "官方远程 MCP · 实时排查崩溃堆栈、Issue 分析与告警联动",
            category = Category.DEV_OPS,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.sentry.dev/mcp",
            officialPortalUrl = "https://sentry.io/settings/account/api/auth-tokens/",
            docsUrl = "https://docs.sentry.io/product/sentry-mcp/",
            guideSteps = listOf(
                "点击「官方远程授权」打开 Sentry 官方 OAuth 2.1 授权确认页",
                "选择需要接入的 Sentry Organization 并授权只读/排障权限",
                "回跳 codex go 后即可在对话中直接查线上崩溃、追踪 Release 与 Stacktrace",
            ),
            tokenLabel = "Sentry Auth Token（备选）",
            tokenPlaceholder = "sntrys_...",
            keywords = listOf("sentry", "监控", "崩溃", "报错", "异常", "issue", "crash", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "github_mcp",
            brandId = "github",
            name = "GitHub",
            tagline = "官方远程授权 · 仓库代码检索、Issues / PR 协作与 Actions 诊断",
            category = Category.DEV_OPS,
            authKind = AuthKind.GITHUB_OAUTH,
            endpointUrl = "https://api.githubcopilot.com/mcp/",
            officialPortalUrl = "https://github.com/settings/tokens",
            docsUrl = "https://github.com/github/github-mcp-server",
            guideSteps = listOf(
                "优先复用已登录的 GitHub 官方 Device OAuth 授权，1 键直连官方远程 MCP",
                "如尚未登录 GitHub，点击「前往 GitHub 官方授权」完成安全设备码验证",
                "接入后可直接跨仓库查代码、提 Issue、审 PR 并联动电脑远程编程",
            ),
            tokenLabel = "GitHub Personal Access Token（备选）",
            tokenPlaceholder = "ghp_... 或 github_pat_...",
            keywords = listOf("github", "git", "仓库", "代码", "pr", "issue", "copilot", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "cloudflare_workers_ai",
            brandId = "cloudflare",
            name = "Cloudflare Workers AI",
            tagline = "全球边缘 GPU 推理网关 · 免费额度高、原生 OpenAI 兼容协议",
            category = Category.CLOUD_AI,
            authKind = AuthKind.CLOUD_AI_GUIDED,
            endpointUrl = "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
            officialPortalUrl = "https://dash.cloudflare.com/?to=/:account/ai/workers-ai",
            docsUrl = "https://developers.cloudflare.com/workers-ai/configuration/open-ai-compatibility/",
            guideSteps = listOf(
                "打开 Cloudflare Dashboard → Workers AI，复制右侧的 32 位 Account ID",
                "点击「Use REST API → Create a Workers AI API Token」生成专属 API Token",
                "填入下方两项并选择模型，点击「保存并立即启用」即接入全球边缘 AI",
            ),
            quickModels = listOf(
                "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                "@cf/qwen/qwq-32b",
                "@cf/deepseek-ai/deepseek-r1-distill-qwen-32b",
                "@cf/meta/llama-4-scout-17b-16e-instruct",
                "@cf/mistralai/mistral-small-3.1-24b-instruct",
            ),
            defaultModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
            requiresAccountId = true,
            tokenLabel = "Cloudflare Workers AI API Token",
            tokenPlaceholder = "粘贴 Cloudflare API Token",
            accountIdPlaceholder = "32 位 Account ID（或直接粘贴完整接口地址）",
            keywords = listOf("cloudflare", "workers ai", "cf", "边缘", "模型", "llama", "qwq", "ai"),
        ),
        ServiceSpec(
            id = "cloudflare_mcp",
            brandId = "cloudflare",
            name = "Cloudflare MCP",
            tagline = "官方远程 OAuth · 直接管理 Workers、KV、D1 数据库、R2 与 DNS",
            category = Category.DEV_OPS,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://bindings.mcp.cloudflare.com/mcp",
            officialPortalUrl = "https://dash.cloudflare.com/profile/api-tokens",
            docsUrl = "https://developers.cloudflare.com/agents/model-context-protocol/mcp-servers-for-cloudflare/",
            guideSteps = listOf(
                "点击「官方远程授权」拉起 Cloudflare 官方 OAuth 2.1 登录页",
                "授权后自动回跳 codex go 并发现 Workers / KV / D1 / R2 管理工具",
                "支持自然语言查询 Worker 日志、部署状态与边缘存储",
            ),
            tokenLabel = "Cloudflare Bearer Token（备选）",
            tokenPlaceholder = "粘贴 Cloudflare API Token",
            keywords = listOf("cloudflare", "workers", "r2", "kv", "d1", "dns", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "linear_mcp",
            brandId = "linear",
            name = "Linear",
            tagline = "官方远程 MCP · 敏捷迭代看板、Issue 创建与研发进度追踪",
            category = Category.DOCS_COLLAB,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.linear.app/mcp",
            officialPortalUrl = "https://linear.app/settings/api",
            docsUrl = "https://linear.app/docs/mcp",
            guideSteps = listOf(
                "点击「官方远程授权」拉起 Linear 官方 OAuth 授权确认页",
                "选择工作区并批准读写 Issue 与 Cycle 权限",
                "回跳后即可一句话创建任务、更新状态并生成周报",
            ),
            tokenLabel = "Linear API Key（备选）",
            tokenPlaceholder = "lin_api_...",
            keywords = listOf("linear", "看板", "项目管理", "任务", "issue", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "figma_mcp",
            brandId = "figma",
            name = "Figma",
            tagline = "官方远程 MCP · 读取设计稿节点、Token 规范并一键生成代码",
            category = Category.DOCS_COLLAB,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.figma.com/mcp",
            officialPortalUrl = "https://www.figma.com/developers/api#access-tokens",
            docsUrl = "https://help.figma.com/hc/en-us/articles/32132100833559",
            guideSteps = listOf(
                "点击「官方远程授权」前往 Figma 官方账号 OAuth 授权页",
                "确认读取设计文件与组件库权限并自动回跳 codex go",
                "发一个 Figma 链接即可直接还原界面布局与设计变量",
            ),
            tokenLabel = "Figma Personal Access Token（备选）",
            tokenPlaceholder = "figd_...",
            keywords = listOf("figma", "设计", "ui", "设计稿", "组件", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "supabase_mcp",
            brandId = "supabase",
            name = "Supabase",
            tagline = "官方远程 MCP · Postgres 查询、迁移管理与 Edge Functions 诊断",
            category = Category.DEV_OPS,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.supabase.com/mcp",
            officialPortalUrl = "https://supabase.com/dashboard/account/tokens",
            docsUrl = "https://supabase.com/docs/guides/getting-started/mcp",
            guideSteps = listOf(
                "点击「官方远程授权」进入 Supabase 官方 OAuth 授权页",
                "选择需要管理的 Supabase 组织与项目权限",
                "回跳后即可自然语言查表结构、排查 SQL 与函数日志",
            ),
            tokenLabel = "Supabase Access Token（备选）",
            tokenPlaceholder = "sbp_...",
            keywords = listOf("supabase", "postgres", "数据库", "sql", "backend", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "vercel_mcp",
            brandId = "vercel",
            name = "Vercel",
            tagline = "官方远程 MCP · 部署构建监控、预览链接与环境变量排查",
            category = Category.DEV_OPS,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.vercel.com",
            officialPortalUrl = "https://vercel.com/account/tokens",
            docsUrl = "https://vercel.com/docs/mcp/vercel-mcp",
            guideSteps = listOf(
                "点击「官方远程授权」通过 Vercel 官方 OAuth 登录并授权团队",
                "回跳 codex go 后即可随时查看构建日志与生产域名状态",
            ),
            tokenLabel = "Vercel Access Token（备选）",
            tokenPlaceholder = "粘贴 Vercel Token",
            keywords = listOf("vercel", "部署", "前端", "nextjs", "deploy", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "stripe_mcp",
            brandId = "stripe",
            name = "Stripe",
            tagline = "官方远程 MCP · 账单查询、订阅统计与支付日志排障",
            category = Category.DEV_OPS,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.stripe.com",
            officialPortalUrl = "https://dashboard.stripe.com/apikeys",
            docsUrl = "https://docs.stripe.com/mcp",
            guideSteps = listOf(
                "点击「官方远程授权」登录 Stripe 官方 OAuth 授权页（支持沙盒/生产隔离）",
                "回跳后即可在对话中查询客户、账单与订阅收入指标",
            ),
            tokenLabel = "Stripe Restricted API Key（备选）",
            tokenPlaceholder = "rk_live_... 或 rk_test_...",
            keywords = listOf("stripe", "支付", "账单", "订阅", "saas", "mcp", "oauth"),
        ),
        ServiceSpec(
            id = "groq_cloud_ai",
            brandId = "groq",
            name = "Groq Cloud AI",
            tagline = "LPU 超低延迟云端推理 · 兼支持 Whisper v3 Turbo 极速语音识别",
            category = Category.CLOUD_AI,
            authKind = AuthKind.CLOUD_AI_GUIDED,
            endpointUrl = "https://api.groq.com/openai/v1",
            officialPortalUrl = "https://console.groq.com/keys",
            docsUrl = "https://console.groq.com/docs/openai",
            guideSteps = listOf(
                "打开 Groq Console → API Keys，点击「Create API Key」复制密钥",
                "粘贴至下方并选择推理模型，保存后同时加速对话与实时语音识别",
            ),
            quickModels = listOf(
                "llama-3.3-70b-versatile",
                "qwen/qwen3-32b",
                "deepseek-r1-distill-llama-70b",
                "meta-llama/llama-4-scout-17b-16e-instruct",
            ),
            defaultModel = "llama-3.3-70b-versatile",
            requiresAccountId = false,
            tokenLabel = "Groq API Key",
            tokenPlaceholder = "gsk_...",
            keywords = listOf("groq", "lpu", "whisper", "极速", "推理", "模型"),
        ),
        ServiceSpec(
            id = "slack_mcp",
            brandId = "slack",
            name = "Slack",
            tagline = "官方远程 MCP · 频道消息检索、讨论摘要与团队协作同步",
            category = Category.DOCS_COLLAB,
            authKind = AuthKind.REMOTE_MCP_OAUTH,
            endpointUrl = "https://mcp.slack.com/mcp",
            officialPortalUrl = "https://api.slack.com/apps",
            docsUrl = "https://docs.slack.dev/ai/mcp-server",
            guideSteps = listOf(
                "点击「官方远程授权」拉起 Slack 官方工作区 OAuth 授权页",
                "选择工作区并允许接入后，自动回跳 codex go 并同步 Slack 工具集",
            ),
            tokenLabel = "Slack User/Bot OAuth Token（备选）",
            tokenPlaceholder = "xoxp-... 或 xoxb-...",
            keywords = listOf("slack", "团队", "聊天", "消息", "协作", "mcp", "oauth"),
        ),
    )

    fun findById(id: String): ServiceSpec? = SERVICES.firstOrNull { it.id == id }

    /**
     * Builds the canonical Cloudflare Workers AI OpenAI-compatible base URL from:
     * - a bare 32-hex Account ID, OR
     * - a Cloudflare dashboard URL (`https://dash.cloudflare.com/<32hex>/...`), OR
     * - an already-pasted full Cloudflare Workers AI endpoint URL (with query/fragment stripped).
     */
    fun buildCloudflareWorkersAiBaseUrl(accountIdOrUrl: String): String {
        val raw = accountIdOrUrl.trim()
        if (raw.isEmpty()) return ""
        val withoutFragOrQuery = raw.substringBefore('#').substringBefore('?').trim()
        if (withoutFragOrQuery.isEmpty()) return ""
        // Extract 32-hex Account ID from Cloudflare Dashboard URL (`dash.cloudflare.com/<32hex>/...`)
        Regex("""dash\.cloudflare\.com/([0-9a-fA-F]{32})(?:/|$)""", RegexOption.IGNORE_CASE)
            .find(withoutFragOrQuery)?.let { m ->
                val accId = m.groupValues[1].lowercase(Locale.ROOT)
                return "https://api.cloudflare.com/client/v4/accounts/$accId/ai/v1"
            }
        if (withoutFragOrQuery.startsWith("https://", ignoreCase = true) ||
            withoutFragOrQuery.startsWith("http://", ignoreCase = true)
        ) {
            val clean = withoutFragOrQuery.trimEnd('/')
                .removeSuffix("/chat/completions")
                .removeSuffix("/models")
                .trimEnd('/')
            return when {
                clean.endsWith("/ai/v1", ignoreCase = true) -> clean
                clean.endsWith("/ai", ignoreCase = true) -> "$clean/v1"
                else -> clean
            }
        }
        val cleanId = withoutFragOrQuery.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        if (cleanId.isEmpty()) return ""
        return "https://api.cloudflare.com/client/v4/accounts/$cleanId/ai/v1"
    }
}

/**
 * Pure-JVM **MCP Remote OAuth 2.1 + PKCE (`S256`) + RFC 9728 / RFC 8414 / RFC 7591** Engine.
 *
 * Implements the official remote MCP authorization flow used by Notion (`mcp.notion.com`),
 * Sentry (`mcp.sentry.dev`), Linear (`mcp.linear.app`), Figma (`mcp.figma.com`), Cloudflare,
 * Supabase, Vercel, Stripe, and Slack — with zero hardcoded client secrets!
 */
object SolRemoteMcpOAuthClient {
    const val REDIRECT_URI = "solnext://auth/mcp-oauth"
    private const val SESSION_TTL_MS = 15L * 60L * 1000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    data class OAuthStartResult(
        val ok: Boolean,
        val authorizationUrl: String = "",
        val state: String = "",
        val message: String = "",
        val fallbackPortalUrl: String = "",
    )

    data class OAuthCallbackResult(
        val ok: Boolean,
        val serviceId: String = "",
        val serviceName: String = "",
        val endpointUrl: String = "",
        val accessToken: String = "",
        val message: String = "",
    )

    private data class RegisteredClient(
        val clientId: String,
        val clientSecret: String = "",
    )

    private data class PendingSession(
        val serviceId: String,
        val serviceName: String,
        val endpointUrl: String,
        val tokenEndpoint: String,
        val clientId: String,
        val clientSecret: String = "",
        val codeVerifier: String,
        val redirectUri: String,
        val issuedAtMs: Long,
        val allowLoopback: Boolean = false,
    )

    private data class AuthServerMetadata(
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val registrationEndpoint: String,
    )

    private val pendingByState = ConcurrentHashMap<String, PendingSession>()

    private fun isLoopbackHost(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        return clean == "localhost" || clean == "127.0.0.1" || clean == "::1"
    }

    internal fun isValidOAuthHttpUrl(url: String, allowLoopback: Boolean = true): Boolean {
        val clean = url.trim()
        if (clean.isEmpty()) return false
        val parsed = clean.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val isLoopback = isLoopbackHost(parsed.host)
        return when (parsed.scheme.lowercase(Locale.ROOT)) {
            "http" -> allowLoopback && isLoopback
            "https" -> if (isLoopback) {
                allowLoopback
            } else {
                SolBrowserSafetyGuard.validateUrl(clean) == null
            }
            else -> false
        }
    }

    private fun hardenOAuthClient(client: OkHttpClient, allowLoopback: Boolean): OkHttpClient =
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val isLb = isLoopbackHost(hostname)
                        if (isLb) {
                            if (!allowLoopback) {
                                throw IOException("安全策略禁止 OAuth 访问环回地址：$hostname")
                            }
                            return Dns.SYSTEM.lookup(hostname)
                        }
                        val bracketed = if (':' in hostname && !hostname.startsWith("[")) "[$hostname]" else hostname
                        SolBrowserSafetyGuard.validateUrl("https://$bracketed/")?.let { blocked ->
                            throw IOException(blocked.reason)
                        }
                        val resolved = Dns.SYSTEM.lookup(hostname)
                        if (resolved.isEmpty() || resolved.any { !SolBrowserSafetyGuard.isSafePublicAddress(it) }) {
                            throw IOException("安全策略拦截 OAuth 内网/保留 IP DNS 解析：$hostname")
                        }
                        return resolved
                    }
                },
            )
            .build()

    /**
     * Performs official RFC 9728 Protected Resource Metadata + RFC 8414 Auth Server Metadata +
     * RFC 7591 Dynamic Client Registration + PKCE `S256` URL construction.
     */
    suspend fun discoverAndPrepareAuthorization(
        service: SolGuidedServiceCatalog.ServiceSpec,
        redirectUri: String = REDIRECT_URI,
        client: OkHttpClient = http,
    ): OAuthStartResult = withContext(Dispatchers.IO) {
        val cleanEndpoint = service.endpointUrl.trim()
        val parsedEndpoint = cleanEndpoint.toHttpUrlOrNull()
        val allowLoopbackSession = parsedEndpoint != null && isLoopbackHost(parsedEndpoint.host)
        if (!isValidOAuthHttpUrl(cleanEndpoint, allowLoopback = allowLoopbackSession)) {
            return@withContext OAuthStartResult(
                ok = false,
                message = "仅支持有效的 HTTPS 公网远程授权端点",
                fallbackPortalUrl = service.officialPortalUrl,
            )
        }
        val safeClient = hardenOAuthClient(client, allowLoopback = allowLoopbackSession)
        val meta = discoverAuthServerMetadata(cleanEndpoint, safeClient, allowLoopback = allowLoopbackSession)
            ?: return@withContext OAuthStartResult(
                ok = false,
                message = "${service.name} 远程 OAuth 元数据暂不可达，已为你准备好官方授权页手动 Token 接入",
                fallbackPortalUrl = service.officialPortalUrl,
            )

        if (!isValidOAuthHttpUrl(meta.authorizationEndpoint, allowLoopback = allowLoopbackSession) ||
            !isValidOAuthHttpUrl(meta.tokenEndpoint, allowLoopback = allowLoopbackSession)
        ) {
            return@withContext OAuthStartResult(
                ok = false,
                message = "${service.name} 返回了非 HTTPS 或受限的 OAuth 端点，已拒绝连接",
                fallbackPortalUrl = service.officialPortalUrl,
            )
        }

        if (meta.registrationEndpoint.isBlank()) {
            return@withContext OAuthStartResult(
                ok = false,
                message = "${service.name} 暂未开放移动端免密动态注册，请使用下方官方授权页快速生成 Token 接入",
                fallbackPortalUrl = service.officialPortalUrl,
            )
        }
        if (!isValidOAuthHttpUrl(meta.registrationEndpoint, allowLoopback = allowLoopbackSession)) {
            return@withContext OAuthStartResult(
                ok = false,
                message = "${service.name} 动态注册端点非 HTTPS 或受限，已拒绝连接",
                fallbackPortalUrl = service.officialPortalUrl,
            )
        }

        val registered = registerDynamicClient(meta.registrationEndpoint, redirectUri, safeClient, allowLoopback = allowLoopbackSession)
            ?: return@withContext OAuthStartResult(
                ok = false,
                message = "${service.name} 官方授权服务器暂不支持移动端深链注册，请点击官方授权页粘贴 Token 接入",
                fallbackPortalUrl = service.officialPortalUrl,
            )

        val verifier = randomBase64Url(32)
        val challenge = sha256Base64Url(verifier)
        val state = randomBase64Url(24)
        pruneExpiredSessions()
        pendingByState[state] = PendingSession(
            serviceId = service.id,
            serviceName = service.name,
            endpointUrl = cleanEndpoint,
            tokenEndpoint = meta.tokenEndpoint,
            clientId = registered.clientId,
            clientSecret = registered.clientSecret,
            codeVerifier = verifier,
            redirectUri = redirectUri,
            issuedAtMs = System.currentTimeMillis(),
            allowLoopback = allowLoopbackSession,
        )

        val sep = if (meta.authorizationEndpoint.contains("?")) "&" else "?"
        val authUrl = buildString {
            append(meta.authorizationEndpoint)
            append(sep)
            append("response_type=code")
            append("&client_id=").append(urlEnc(registered.clientId))
            append("&redirect_uri=").append(urlEnc(redirectUri))
            append("&code_challenge=").append(urlEnc(challenge))
            append("&code_challenge_method=S256")
            append("&state=").append(urlEnc(state))
            append("&resource=").append(urlEnc(cleanEndpoint))
            if (service.defaultScopes.isNotBlank()) {
                append("&scope=").append(urlEnc(service.defaultScopes))
            }
        }
        OAuthStartResult(
            ok = true,
            authorizationUrl = authUrl,
            state = state,
            message = "正在拉起 ${service.name} 官方 OAuth 2.1 授权页…",
            fallbackPortalUrl = service.officialPortalUrl,
        )
    }

    /** Exchanges the `?code=...&state=...` callback returned via `solnext://auth/mcp-oauth` for a live Bearer token. */
    suspend fun exchangeAuthorizationCode(
        code: String,
        state: String,
        error: String = "",
        client: OkHttpClient = http,
    ): OAuthCallbackResult = withContext(Dispatchers.IO) {
        val cleanState = state.trim()
        val session = if (cleanState.isNotEmpty()) pendingByState.remove(cleanState) else null
        if (error.isNotBlank()) {
            return@withContext OAuthCallbackResult(
                ok = false,
                serviceId = session?.serviceId.orEmpty(),
                serviceName = session?.serviceName.orEmpty(),
                message = "${session?.serviceName ?: "官方服务"} 授权已取消（$error）",
            )
        }
        val cleanCode = code.trim()
        if (cleanCode.isEmpty() || session == null) {
            return@withContext OAuthCallbackResult(
                ok = false,
                message = "官方授权会话无效或已过期，请重新点击「官方远程授权」",
            )
        }
        if ((System.currentTimeMillis() - session.issuedAtMs) !in 0L..SESSION_TTL_MS) {
            return@withContext OAuthCallbackResult(
                ok = false,
                serviceId = session.serviceId,
                serviceName = session.serviceName,
                message = "${session.serviceName} 授权已超时，请重新发起授权",
            )
        }
        if (!isValidOAuthHttpUrl(session.tokenEndpoint, allowLoopback = session.allowLoopback)) {
            return@withContext OAuthCallbackResult(
                ok = false,
                serviceId = session.serviceId,
                serviceName = session.serviceName,
                message = "${session.serviceName} Token 端点非 HTTPS 或受限，已拒绝交换令牌",
            )
        }

        val formBuilder = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", cleanCode)
            .add("redirect_uri", session.redirectUri)
            .add("client_id", session.clientId)
            .add("code_verifier", session.codeVerifier)
            .add("resource", session.endpointUrl)
        if (session.clientSecret.isNotBlank()) {
            formBuilder.add("client_secret", session.clientSecret)
        }
        val form = formBuilder.build()
        val safeClient = hardenOAuthClient(client, allowLoopback = session.allowLoopback)
        runCatching {
            val req = Request.Builder()
                .url(session.tokenEndpoint)
                .post(form)
                .header("Accept", "application/json")
                .build()
            safeClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@runCatching OAuthCallbackResult(
                        ok = false,
                        serviceId = session.serviceId,
                        serviceName = session.serviceName,
                        message = "${session.serviceName} 换取官方访问令牌失败（HTTP ${resp.code}）",
                    )
                }
                val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                val token = (obj?.get("access_token") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (token.isEmpty()) {
                    return@runCatching OAuthCallbackResult(
                        ok = false,
                        serviceId = session.serviceId,
                        serviceName = session.serviceName,
                        message = "${session.serviceName} 未返回 access_token",
                    )
                }
                OAuthCallbackResult(
                    ok = true,
                    serviceId = session.serviceId,
                    serviceName = session.serviceName,
                    endpointUrl = session.endpointUrl,
                    accessToken = token,
                    message = "✓ ${session.serviceName} 官方远程 OAuth 授权成功，正在同步工具…",
                )
            }
        }.getOrElse { err ->
            OAuthCallbackResult(
                ok = false,
                serviceId = session.serviceId,
                serviceName = session.serviceName,
                message = "${session.serviceName} 授权网络异常：${err.message ?: "请检查网络"}",
            )
        }
    }

    private fun discoverAuthServerMetadata(
        endpointUrl: String,
        client: OkHttpClient,
        allowLoopback: Boolean,
    ): AuthServerMetadata? {
        val uri = runCatching { URI(endpointUrl) }.getOrNull() ?: return null
        val origin = buildOrigin(uri) ?: return null

        // Step 1: Probe MCP endpoint for RFC 9728 WWW-Authenticate `resource_metadata` URL
        val resourceMetaUrls = linkedSetOf<String>()
        runCatching {
            val probeReq = Request.Builder()
                .url(endpointUrl)
                .post(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", "initialize")
                    put("params", buildJsonObject {
                        put("protocolVersion", "2025-03-26")
                        put("capabilities", buildJsonObject {})
                        put("clientInfo", buildJsonObject {
                            put("name", "codex go")
                            put("version", SolProductIdentity.versionName)
                        })
                    })
                }.toString().toRequestBody(jsonMedia))
                .header("Accept", "application/json, text/event-stream")
                .build()
            client.newCall(probeReq).execute().use { resp ->
                val www = resp.header("WWW-Authenticate").orEmpty()
                parseResourceMetadataUrl(www, allowLoopback = allowLoopback)?.let { resourceMetaUrls += it }
            }
        }
        val cleanPath = uri.path?.trimEnd('/').orEmpty()
        if (cleanPath.isNotEmpty()) {
            resourceMetaUrls += "$origin/.well-known/oauth-protected-resource$cleanPath"
        }
        resourceMetaUrls += "$origin/.well-known/oauth-protected-resource"

        // Step 2: Fetch Protected Resource Metadata -> extract authorization_servers
        val authServerOrigins = linkedSetOf<String>()
        for (rmUrl in resourceMetaUrls) {
            val obj = fetchJsonObject(rmUrl, client, allowLoopback = allowLoopback) ?: continue
            val servers = obj["authorization_servers"] as? JsonArray
            servers?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.trimEnd('/') }
                ?.filter { isValidOAuthHttpUrl(it, allowLoopback = allowLoopback) }
                ?.forEach { authServerOrigins += it }
            if (authServerOrigins.isNotEmpty()) break
        }
        if (authServerOrigins.isEmpty()) {
            authServerOrigins += origin
        }

        // Step 3: Fetch RFC 8414 OAuth Authorization Server Metadata (or OIDC fallback)
        for (asBase in authServerOrigins) {
            val asUri = runCatching { URI(asBase) }.getOrNull() ?: continue
            val asOrigin = buildOrigin(asUri) ?: continue
            val asPath = asUri.path?.trimEnd('/').orEmpty()
            val candidates = buildList {
                if (asPath.isNotEmpty()) {
                    add("$asOrigin/.well-known/oauth-authorization-server$asPath")
                    add("$asOrigin/.well-known/openid-configuration$asPath")
                }
                add("$asOrigin/.well-known/oauth-authorization-server")
                add("$asOrigin/.well-known/openid-configuration")
            }.distinct()
            for (metaUrl in candidates) {
                val obj = fetchJsonObject(metaUrl, client, allowLoopback = allowLoopback) ?: continue
                val authEp = (obj["authorization_endpoint"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val tokEp = (obj["token_endpoint"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val rawRegEp = (obj["registration_endpoint"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (!isValidOAuthHttpUrl(authEp, allowLoopback = allowLoopback) ||
                    !isValidOAuthHttpUrl(tokEp, allowLoopback = allowLoopback)
                ) continue
                val safeRegEp = if (rawRegEp.isEmpty()) {
                    ""
                } else if (isValidOAuthHttpUrl(rawRegEp, allowLoopback = allowLoopback)) {
                    rawRegEp
                } else {
                    continue
                }
                return AuthServerMetadata(
                    authorizationEndpoint = authEp,
                    tokenEndpoint = tokEp,
                    registrationEndpoint = safeRegEp,
                )
            }
        }
        return null
    }

    private fun registerDynamicClient(
        registrationEndpoint: String,
        redirectUri: String,
        client: OkHttpClient,
        allowLoopback: Boolean,
    ): RegisteredClient? {
        if (!isValidOAuthHttpUrl(registrationEndpoint, allowLoopback = allowLoopback)) return null
        val payload = buildJsonObject {
            put("client_name", "codex go Android")
            put("client_uri", "https://github.com/chongyangzhang92-hub/codex-go")
            put("redirect_uris", buildJsonArray { add(JsonPrimitive(redirectUri)) })
            put("grant_types", buildJsonArray {
                add(JsonPrimitive("authorization_code"))
                add(JsonPrimitive("refresh_token"))
            })
            put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
            put("token_endpoint_auth_method", "none")
        }.toString()
        return runCatching {
            val req = Request.Builder()
                .url(registrationEndpoint)
                .post(payload.toRequestBody(jsonMedia))
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@use null
                val cid = (obj["client_id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (cid.isEmpty()) return@use null
                val csec = (obj["client_secret"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                RegisteredClient(clientId = cid, clientSecret = csec)
            }
        }.getOrNull()
    }

    internal fun parseResourceMetadataUrl(wwwAuthenticate: String, allowLoopback: Boolean = true): String? {
        if (wwwAuthenticate.isBlank()) return null
        val m = Regex("""resource_metadata\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(wwwAuthenticate)
            ?: Regex("""resource_metadata\s*=\s*([^\s,;]+)""", RegexOption.IGNORE_CASE).find(wwwAuthenticate)
            ?: return null
        return m.groupValues[1].trim().takeIf { isValidOAuthHttpUrl(it, allowLoopback = allowLoopback) }
    }

    private fun fetchJsonObject(url: String, client: OkHttpClient, allowLoopback: Boolean): JsonObject? = runCatching {
        if (!isValidOAuthHttpUrl(url, allowLoopback = allowLoopback)) return@runCatching null
        val req = Request.Builder().url(url).get().header("Accept", "application/json").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
        }
    }.getOrNull()

    private fun buildOrigin(uri: URI): String? {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host ?: return null
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://$host$portPart"
    }

    private fun pruneExpiredSessions() {
        val now = System.currentTimeMillis()
        pendingByState.entries.removeIf { (_, v) -> (now - v.issuedAtMs) !in 0L..SESSION_TTL_MS }
    }

    private fun randomBase64Url(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
