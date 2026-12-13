/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.plugins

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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * **Sol Next Open-Source Plugin Specification (`sol-plugin.json` v1) & Live Plugin Plaza Client**
 *
 * Designed so ANY open-source developer worldwide can author, test, share, and publish plugins
 * that integrate deeply into Sol Next's autonomous agent, MCP tool host, slash commands, and UI.
 * Pure-JVM / OkHttp so 100% unit-testable with MockWebServer.
 */
object SolPluginPlazaSpec {

    const val DEFAULT_PLAZA_API_BASE = "https://webui.67-230-181-51.sslip.io/sol-world/v1/plugins"
    const val GITHUB_REGISTRY_RAW_URL = "https://raw.githubusercontent.com/chongyangzhang92-hub/Sol-Next/main/plugins/registry.json"
    const val GITHUB_PLUGIN_CONTRIBUTE_URL = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins"

    @Serializable
    data class PluginQuickAction(
        val label: String,
        val prompt: String,
    )

    @Serializable
    data class SolPluginManifest(
        val id: String,
        val name: String,
        val tagline: String,
        val description: String = "",
        val version: String = "1.0.0",
        val authorName: String = "Sol Community",
        val authorHandle: String = "@sol_dev",
        val category: String = "productivity", // productivity | developer | ai_tools | mcp | automation | life
        val kind: String = "skill_pack", // skill_pack | mcp | workflow | action_bundle
        val iconEmoji: String = "🧩",
        val brandId: String = "",
        val repoUrl: String = "",
        val mcpEndpointUrl: String = "",
        val permissions: List<String> = emptyList(),
        val slashCommands: List<String> = emptyList(),
        val systemPromptRule: String = "",
        val quickActions: List<PluginQuickAction> = emptyList(),
        val downloads: Int = 0,
        val stars: Int = 0,
        val verified: Boolean = false,
        val createdAtMs: Long = 0L,
        val httpTools: List<SolHttpTool> = emptyList(),
    )

    data class SubmitResult(
        val ok: Boolean,
        val message: String,
        val plugin: SolPluginManifest? = null,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true; coerceInputValues = true }
    private val compactJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false; coerceInputValues = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    val CATEGORIES: List<Pair<String, String>> = listOf(
        "all" to "全部",
        "installed" to "已安装",
        "developer" to "研发",
        "productivity" to "效率",
        "ai_tools" to "AI 工具",
        "mcp" to "MCP 集成",
        "automation" to "自动化",
        "life" to "生活",
    )

    /** Official curated starter open-source plugins (always available offline + merged with live cloud plaza). */
    val STARTER_PLUGINS: List<SolPluginManifest> = listOf(
        SolPluginManifest(
            id = "dev.sol.quad-price-hunter",
            name = "四屏全网比价猎手",
            tagline = "同步拉起淘宝、京东、拼多多、闲鱼四屏实时比价并输出最优购买建议",
            description = "深度集成 Sol Next 四虚拟屏满血并发引擎，输入任意商品名一键在多电商平台同时搜同款、抓取券后到手价、筛选百亿补贴并汇总成结构化比价表。",
            version = "1.2.0",
            authorName = "Chongyang",
            authorHandle = "@chongyang",
            category = "automation",
            kind = "workflow",
            iconEmoji = "🏆",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/quad-price-hunter",
            permissions = listOf("multi_virtual_screen", "read_screen"),
            slashCommands = listOf("/比价", "/price-hunt"),
            systemPromptRule = "当用户触发比价或调用 /比价 时，优先并发检查淘宝、京东、拼多多券后真实到手价，提取同规格价格、运费与补贴明细，最终给出按总价从低到高排序的清晰对比表。",
            quickActions = listOf(
                PluginQuickAction("四屏比价降噪耳机", "同时打开淘宝搜降噪耳机、打开京东搜降噪耳机、打开拼多多搜降噪耳机，对比券后到手价"),
                PluginQuickAction("四屏比价 RTX 5090", "同时打开淘宝搜RTX 5090、打开京东搜RTX 5090、打开闲鱼搜RTX 5090，汇总对比价格"),
            ),
            downloads = 1840,
            stars = 312,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.notion-second-brain",
            name = "Notion 第二大脑同步器",
            tagline = "一键把对话精华、网页摘录与任务报告结构化写入 Notion 数据库",
            description = "与官方 Notion 远程 MCP 深度融合，支持把任意调研报告、会议纪要、灵感闪念自动整理为带标签、摘要和待办清单的 Notion 页面。",
            version = "1.1.0",
            authorName = "Sol Open Ecosystem",
            authorHandle = "@sol_community",
            category = "mcp",
            kind = "mcp",
            iconEmoji = "📓",
            brandId = "notion",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/notion-second-brain",
            mcpEndpointUrl = "https://mcp.notion.com/mcp",
            permissions = listOf("mcp_call", "network"),
            slashCommands = listOf("/存notion", "/notion-sync"),
            systemPromptRule = "当用户要求保存到 Notion 或调用 /存notion 时，将内容提炼为标题、核心结论、关键数据与行动项，并通过已连接的 Notion MCP 工具写入对应页面或数据库。",
            quickActions = listOf(
                PluginQuickAction("检索我的 Notion 笔记", "使用 Notion MCP 搜索我最近更新的 5 篇笔记并总结重点"),
            ),
            downloads = 1520,
            stars = 268,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.sentry-oncall",
            name = "Sentry 线上值班排障官",
            tagline = "拉取 Sentry 最新崩溃堆栈，自动定位根因并生成修复方案",
            description = "接入 Sentry 官方远程 MCP 后，一键排查生产环境新增崩溃、聚合高频 Exception、关联 Release 提交记录并可转交电脑远程编程修复。",
            version = "1.0.4",
            authorName = "Sol Open Ecosystem",
            authorHandle = "@sol_community",
            category = "developer",
            kind = "mcp",
            iconEmoji = "🛡️",
            brandId = "sentry",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/sentry-oncall",
            mcpEndpointUrl = "https://mcp.sentry.dev/mcp",
            permissions = listOf("mcp_call", "network"),
            slashCommands = listOf("/排障", "/sentry-triage"),
            systemPromptRule = "当用户排查线上报错或调用 /排障 时，优先通过 Sentry MCP 拉取未解决的高频 Issue 与完整 Stacktrace，分析触发条件、影响版本并给出最小化修复补丁建议。",
            quickActions = listOf(
                PluginQuickAction("巡检最新 Sentry 崩溃", "使用 Sentry MCP 查询最近 24 小时内影响用户最多的 5 个未解决 Issue 并给出根因分析"),
            ),
            downloads = 1190,
            stars = 195,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.github-pr-reviewer",
            name = "GitHub PR 深度审查官",
            tagline = "自动审查 Pull Request 变更、并发竞态、安全隐患与测试覆盖率",
            description = "联动 GitHub 官方授权与远程 MCP，随时在手机上审查仓库 PR、排查 GitHub Actions CI 失败日志并一键生成专业 Review 意见。",
            version = "1.3.0",
            authorName = "Sol Open Ecosystem",
            authorHandle = "@sol_community",
            category = "developer",
            kind = "mcp",
            iconEmoji = "🐙",
            brandId = "github",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/github-pr-reviewer",
            mcpEndpointUrl = "https://api.githubcopilot.com/mcp/",
            permissions = listOf("mcp_call", "network"),
            slashCommands = listOf("/审pr", "/pr-review"),
            systemPromptRule = "审查 GitHub PR 或 CI 失败时，严格按 P0 严重漏洞/崩溃、P1 逻辑边界、P2 性能与可维护性分级给出精准行级建议。",
            quickActions = listOf(
                PluginQuickAction("检查最新仓库 PR 与 CI", "查看我最近活跃的 GitHub 仓库打开的 PR 列表与最新 CI 运行状态"),
            ),
            downloads = 2050,
            stars = 389,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.cloudflare-edge-ops",
            name = "Cloudflare 边缘运维管家",
            tagline = "一句话巡检 Workers、KV、D1、R2 与 Workers AI 全球边缘推理状态",
            description = "配合 Cloudflare 官方 MCP 与 Workers AI 边缘模型，直接在手机上查看 Worker 部署状态、排查错误日志、查询 D1/KV 键值并优化边缘缓存。",
            version = "1.0.2",
            authorName = "Edge Builders",
            authorHandle = "@edge_builders",
            category = "developer",
            kind = "mcp",
            iconEmoji = "☁️",
            brandId = "cloudflare",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/cloudflare-edge-ops",
            mcpEndpointUrl = "https://bindings.mcp.cloudflare.com/mcp",
            permissions = listOf("mcp_call", "network"),
            slashCommands = listOf("/cf", "/edge-ops"),
            systemPromptRule = "操作 Cloudflare Workers/KV/D1/R2 时，先只读查询现有资源和日志，任何写/删部署操作必须先向用户确认。",
            quickActions = listOf(
                PluginQuickAction("查看我的 Cloudflare Workers", "使用 Cloudflare MCP 列出我的 Workers 服务与最近状态"),
            ),
            downloads = 980,
            stars = 164,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.daily-morning-digest",
            name = "全网科技早报播音员",
            tagline = "每日聚合 AI 前沿、GitHub Trending 与重磅科技资讯并生成 60 秒语音简报",
            description = "结合 Sol 内置浏览器与自然神经网络语音，一键提炼今日最值得关注的开源项目、大模型动态与行业投融资消息。",
            version = "1.1.2",
            authorName = "Sol Media Lab",
            authorHandle = "@sol_media",
            category = "ai_tools",
            kind = "skill_pack",
            iconEmoji = "🌅",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/daily-morning-digest",
            permissions = listOf("network"),
            slashCommands = listOf("/早报", "/morning-brief"),
            systemPromptRule = "生成科技早报时，按「头号重磅」「开源热榜」「AI 应用进展」三栏呈现，每条限 2 句话含核心数据与出处，结尾附 60 秒口语播报稿。",
            quickActions = listOf(
                PluginQuickAction("生成今日 AI 科技早报", "帮我联网整理今天最重磅的 5 条 AI 与 GitHub 开源科技早报，并给出 60 秒精炼摘要"),
            ),
            downloads = 1670,
            stars = 278,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.figma-design-coder",
            name = "Figma 设计稿还原工程师",
            tagline = "读取 Figma 官方 MCP 设计节点与变量，自动输出高保真 Compose / React 代码",
            description = "将设计系统颜色变量、圆角、间距和组件层级直接映射为可运行前端/Android Compose 代码，零手工量尺寸。",
            version = "1.0.5",
            authorName = "UI Craft Collective",
            authorHandle = "@uicraft",
            category = "developer",
            kind = "mcp",
            iconEmoji = "🎨",
            brandId = "figma",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/figma-design-coder",
            mcpEndpointUrl = "https://mcp.figma.com/mcp",
            permissions = listOf("mcp_call", "network"),
            slashCommands = listOf("/还原设计稿", "/figma-code"),
            systemPromptRule = "还原 Figma 设计稿时，优先提取官方设计变量与布局约束，输出可直接编译的无硬编码响应式组件代码。",
            quickActions = listOf(
                PluginQuickAction("解析 Figma 链接生成代码", "使用 Figma MCP 读取我最近打开的设计稿节点并总结页面组件结构"),
            ),
            downloads = 1120,
            stars = 211,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.meeting-minutes-pro",
            name = "会议纪要与行动项提炼官",
            tagline = "将语音转写/群聊记录一键提炼为决策结论、责任人清单与 Linear/Notion 任务",
            description = "适合产品、研发与创业团队：自动剔除寒暄废话，输出结构化「背景 → 决议 → 风险 → 行动项(责任人+截止时间)」。",
            version = "1.1.0",
            authorName = "Flow Studio",
            authorHandle = "@flow_studio",
            category = "productivity",
            kind = "skill_pack",
            iconEmoji = "📝",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/meeting-minutes-pro",
            permissions = listOf("clipboard"),
            slashCommands = listOf("/纪要", "/minutes"),
            systemPromptRule = "整理会议纪要时，严格输出「1. 核心决议」「2. 待办行动项（含责任人与截止时间）」「3. 待跟进风险」三段，精炼可直接转发群聊。",
            quickActions = listOf(
                PluginQuickAction("提炼剪贴板会议纪要", "读取剪贴板内容并整理为结构化会议纪要与待办责任人清单"),
            ),
            downloads = 1390,
            stars = 224,
            verified = true,
        ),
        SolPluginManifest(
            id = "dev.sol.travel-itinerary-pro",
            name = "智能行程与本地攻略管家",
            tagline = "按预算与偏好规划每日路线、交通衔接、美食榜单与避坑指南",
            description = "整合地图导航、小红书/高德口碑与天气信息，一键输出可直接执行的分时段行程表与打卡清单。",
            version = "1.0.3",
            authorName = "Nomad Lab",
            authorHandle = "@nomad_lab",
            category = "life",
            kind = "skill_pack",
            iconEmoji = "🧭",
            repoUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/tree/main/plugins/travel-itinerary-pro",
            permissions = listOf("open_app", "network"),
            slashCommands = listOf("/行程", "/trip"),
            systemPromptRule = "规划出行行程时，按上午/下午/晚上排布，标明点对点通勤时长、门票预约提醒与同片区高口碑餐厅。",
            quickActions = listOf(
                PluginQuickAction("规划周末两天城市微度假", "帮我规划一份轻松不赶路的周末两天城市微度假美食与景点行程模板"),
            ),
            downloads = 1245,
            stars = 186,
            verified = true,
        ),
    )

    fun toManifestJson(manifest: SolPluginManifest): String = json.encodeToString(manifest)

    private fun isSafePublicHttpsUrl(rawUrl: String): Boolean {
        val clean = rawUrl.trim()
        val parsed = clean.toHttpUrlOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        return SolBrowserSafetyGuard.validateUrl(clean) == null
    }

    private fun sanitizeBearerToken(raw: String): String =
        raw.replace("\r", "").replace("\n", "").trim()

    fun validateManifest(manifest: SolPluginManifest): String? {
        val id = manifest.id.trim()
        if (!Regex("""^[a-z0-9][a-z0-9._-]{3,63}$""").matches(id)) {
            return "插件 ID 需为 4~64 位小写字母/数字/点/短横线（如 dev.yourname.my-plugin）"
        }
        if (manifest.name.trim().length !in 2..36) {
            return "插件名称需为 2~36 个字符"
        }
        if (manifest.tagline.trim().length < 6) {
            return "请填写至少 6 个字的一句话简介"
        }
        if (manifest.mcpEndpointUrl.isNotBlank() && !isSafePublicHttpsUrl(manifest.mcpEndpointUrl)) {
            return "MCP 远程端点必须使用合法的公网 HTTPS 地址"
        }
        if (manifest.repoUrl.isNotBlank() && !isSafePublicHttpsUrl(manifest.repoUrl)) {
            return "插件仓库地址必须使用合法的公网 HTTPS 地址"
        }
        if (manifest.id!=id || manifest.version.length>64 || manifest.description.length>65536 ||
            manifest.tagline.length>1024 || manifest.systemPromptRule.length>65536 ||
            manifest.quickActions.size>32 || manifest.quickActions.any {it.prompt.length>32000 || it.label.length>120} ||
            manifest.httpTools.size>32 || manifest.slashCommands.size>64 || manifest.permissions.size>64)
            return "插件清单过长或标识无效"
        if(manifest.httpTools.map{it.name.lowercase()}.distinct().size!=manifest.httpTools.size)
            return "插件接口名称不能重复"
        for(tool in manifest.httpTools)tool.validate()?.let{return it}
        if (manifest.systemPromptRule.isBlank() && manifest.mcpEndpointUrl.isBlank() &&
            manifest.quickActions.isEmpty() && manifest.httpTools.isEmpty()) {
            return "请至少填写 Agent 能力规则、MCP 端点或快捷动作之一"
        }
        return null
    }

    /**
     * Fetches the live open-source Plugin Plaza catalog (Cloud Plaza API -> GitHub Registry fallback),
     * always merging with [STARTER_PLUGINS] so the plaza is fast, rich, and resilient offline.
     */
    suspend fun fetchPlazaCatalog(
        apiBaseUrl: String = DEFAULT_PLAZA_API_BASE,
        client: OkHttpClient = http,
    ): List<SolPluginManifest> = withContext(Dispatchers.IO) {
        val remote = fetchRemoteList("${apiBaseUrl.trimEnd('/')}/catalog", client)
            .ifEmpty { fetchRemoteList(GITHUB_REGISTRY_RAW_URL, client) }
        val byId = LinkedHashMap<String, SolPluginManifest>()
        // Remote community plugins MUST pass validateManifest() (rejecting non-HTTPS / SSRF / malformed manifests),
        // while built-in STARTER_PLUGINS are strictly protected from remote prompt/endpoint/manifest hijacking
        // (only live download/star counters are merged!).
        val starterIds = STARTER_PLUGINS.map { it.id }.toHashSet()
        remote.forEach { p ->
            if (p.id.isNotBlank() && p.id !in starterIds && validateManifest(p) == null) {
                byId[p.id] = p
            }
        }
        val remoteById = remote.associateBy { it.id }
        STARTER_PLUGINS.forEach { starter ->
            val remoteHit = remoteById[starter.id]
            byId[starter.id] = if (remoteHit == null) {
                starter
            } else {
                starter.copy(
                    downloads = maxOf(remoteHit.downloads, starter.downloads),
                    stars = maxOf(remoteHit.stars, starter.stars),
                )
            }
        }
        byId.values.sortedWith(
            compareByDescending<SolPluginManifest> { it.verified }
                .thenByDescending { it.downloads }
                .thenByDescending { it.createdAtMs },
        )
    }

    /** Submits a new developer plugin manifest to the live Plugin Plaza backend. */
    suspend fun submitPluginToPlaza(
        manifest: SolPluginManifest,
        apiBaseUrl: String = DEFAULT_PLAZA_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ): SubmitResult = withContext(Dispatchers.IO) {
        validateManifest(manifest)?.let { return@withContext SubmitResult(false, it) }
        val clean = manifest.copy(
            id = manifest.id.trim().lowercase(Locale.ROOT),
            name = manifest.name.trim(),
            tagline = manifest.tagline.trim(),
            description = manifest.description.trim().ifBlank { manifest.tagline.trim() },
            createdAtMs = System.currentTimeMillis(),
        )
        val body = compactJson.encodeToString(clean).toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/submit")
            .post(body)
            .header("Accept", "application/json")
            .withAnonymousRegionHeader()
        val cleanToken = sanitizeBearerToken(bearerToken)
        if (cleanToken.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $cleanToken")
        }
        val req = reqBuilder.build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = runCatching { compactJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                val ok = resp.isSuccessful && ((obj?.get("ok") as? JsonPrimitive)?.booleanOrNull != false)
                val msg = (obj?.get("message") as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (ok) {
                    SubmitResult(true, msg.ifBlank { "✓ 插件「${clean.name}」已发布到全球插件广场并立即可下载" }, clean)
                } else {
                    SubmitResult(false, msg.ifBlank { "提交插件失败（HTTP ${resp.code}），已保留本地清单供 GitHub PR 提交" }, clean)
                }
            }
        }.getOrElse { err ->
            SubmitResult(false, "广场网络暂不可达（${err.message ?: "请检查网络"}），已本地安装，可随时重试提交广场或发 GitHub PR", clean)
        }
    }

    /** Records an install event on the live Plaza to keep global download counts accurate. */
    suspend fun recordInstall(
        pluginId: String,
        apiBaseUrl: String = DEFAULT_PLAZA_API_BASE,
        client: OkHttpClient = http,
        bearerToken: String = "",
    ) = withContext(Dispatchers.IO) {
        val cleanId = pluginId.trim()
        if (cleanId.isEmpty()) return@withContext
        val encodedId = URLEncoder.encode(cleanId, "UTF-8").replace("+", "%20")
        runCatching {
            val reqBuilder = Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/$encodedId/install")
                .post("{}".toRequestBody(jsonMedia))
                .withAnonymousRegionHeader()
            val cleanToken = sanitizeBearerToken(bearerToken)
            if (cleanToken.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $cleanToken")
            }
            client.newCall(reqBuilder.build()).execute().close()
        }
    }

    private fun fetchRemoteList(url: String, client: OkHttpClient): List<SolPluginManifest> = runCatching {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .withAnonymousRegionHeader()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val raw = resp.body?.string().orEmpty().trim()
            if (raw.isEmpty()) return@use emptyList()
            val root = compactJson.parseToJsonElement(raw)
            val arr: JsonArray = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["plugins"] as? JsonArray) ?: (root["items"] as? JsonArray) ?: return@use emptyList()
                else -> return@use emptyList()
            }
            arr.mapNotNull { el ->
                runCatching { compactJson.decodeFromString<SolPluginManifest>(el.toString()) }.getOrNull()
            }
        }
    }.getOrDefault(emptyList())
}
