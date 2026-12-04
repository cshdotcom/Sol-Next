/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.plugins.SolMcpA2aStore
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * **Everything-is-a-Plugin (`一切皆可插件`)** Universal Plugin Ecosystem Host.
 *
 * Unifies:
 * 1. **Built-in First-Class Plugins** (Built-in Browser, Built-in Search, Image Generator,
 *    Video Generator, Mobile Sandbox, Sol File Assistant, Social Publisher, Voice, Office, Maps).
 * 2. **MCP Server Plugins** (delegated cleanly to AES-256-GCM encrypted [SolMcpA2aStore]).
 * 3. **Custom Sandbox / URL / JSON Tool Plugins** installed freely into `filesDir/sol_sandbox/`
 *    and immediately available to both the user and Sol's autonomous planner.
 */
class SolUniversalPluginHost(
    context: Context,
    private val mcpA2a: SolMcpA2aStore,
    private val sandbox: SolMobileSandbox,
) {
    @Serializable
    data class PluginRecord(
        val id: String,
        val name: String,
        val description: String,
        val kind: String, // builtin | mcp | sandbox_tool | skill_pack
        val version: String = "1.0.0",
        val enabled: Boolean = true,
        val removable: Boolean = false,
        val sourceUrl: String = "",
        val tools: List<String> = emptyList(),
        val command: String = "", // Sandbox command invoked when kind == sandbox_tool
    )

    @Serializable
    data class PersistedPluginState(
        val disabledBuiltinIds: Set<String> = emptySet(),
        val enabledBuiltinIds: Set<String> = emptySet(),
        val customPlugins: List<PluginRecord> = emptyList(),
        val plazaManifests: List<ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest> = emptyList(),
    )

    private val lock = Any()
    private val storeFile = File(File(context.applicationContext.filesDir, "plugins"), "universal_plugins_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolUniversalPluginPersist").apply { isDaemon = true }
    }
    private val pendingPersist = AtomicReference<PersistedPluginState?>(null)

    private val _persisted = MutableStateFlow(load())
    val persisted: StateFlow<PersistedPluginState> = _persisted.asStateFlow()

    fun allPlugins(): List<PluginRecord> {
        val st = _persisted.value
        val builtins = BUILTIN_PLUGINS.map { p ->
            val isEnabled = when {
                p.id in st.disabledBuiltinIds -> false
                p.id in st.enabledBuiltinIds -> true
                else -> p.enabled
            }
            p.copy(enabled = isEnabled)
        }
        val plazaMcpEndpoints = st.plazaManifests
            .map { it.mcpEndpointUrl.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val mcpToolsByEndpoint = mcpA2a.state.value.mcpServers.associate { m ->
            m.endpointUrl.trim().lowercase() to m.discoveredTools.map { it.name }
        }
        val mcps = mcpA2a.state.value.mcpServers
            .filterNot { m ->
                // Avoid duplicate list entries when an MCP endpoint is already represented by an installed Plaza plugin
                val normEp = m.endpointUrl.trim().lowercase()
                normEp in plazaMcpEndpoints && st.customPlugins.any { cp ->
                    cp.kind == "mcp" && cp.sourceUrl.trim().lowercase() == normEp
                }
            }
            .map { m ->
                PluginRecord(
                    id = m.id,
                    name = m.name,
                    description = "MCP 服务 · ${m.endpointUrl}",
                    kind = "mcp",
                    version = "MCP",
                    enabled = m.enabled,
                    removable = true,
                    sourceUrl = m.endpointUrl,
                    tools = m.discoveredTools.map { it.name },
                )
            }
        val enrichedCustom = st.customPlugins.map { cp ->
            val manifest = st.plazaManifests.firstOrNull { it.id == cp.id }
            val ep = manifest?.mcpEndpointUrl?.trim()?.lowercase().orEmpty()
            val discovered = if (ep.isNotEmpty()) mcpToolsByEndpoint[ep].orEmpty() else emptyList()
            if (discovered.isNotEmpty()) cp.copy(tools = (cp.tools + discovered).distinct()) else cp
        }
        return (builtins + mcps + enrichedCustom).distinctBy { it.id }
    }

    fun isPluginEnabled(pluginId: String): Boolean =
        allPlugins().firstOrNull { it.id == pluginId }?.enabled ?: true

    fun togglePlugin(id: String, enabled: Boolean): Boolean {
        if (BUILTIN_PLUGINS.any { it.id == id }) {
            mutate { cur ->
                val nextDisabled = if (enabled) cur.disabledBuiltinIds - id else cur.disabledBuiltinIds + id
                val nextEnabled = if (enabled) cur.enabledBuiltinIds + id else cur.enabledBuiltinIds - id
                cur.copy(disabledBuiltinIds = nextDisabled, enabledBuiltinIds = nextEnabled)
            }
            return true
        }
        if (mcpA2a.state.value.mcpServers.any { it.id == id }) {
            mcpA2a.toggleMcpServer(id, enabled)
            return true
        }
        var found = false
        mutate { cur ->
            cur.copy(
                customPlugins = cur.customPlugins.map {
                    if (it.id == id) {
                        found = true
                        it.copy(enabled = enabled)
                    } else it
                },
            )
        }
        return found
    }

    suspend fun installMcpPlugin(name: String, endpointUrl: String, bearerToken: String = ""): Pair<Boolean, String> =
        mcpA2a.addAndSyncMcpServer(name, endpointUrl, bearerToken)

    suspend fun installCustomPlugin(
        name: String,
        description: String,
        sourceUrl: String = "",
        scriptCode: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifBlank { "自定义插件" }
        val toolId = "plg_" + UUID.randomUUID().toString().replace("-", "").take(6)
        val (ok, msg) = sandbox.installPackage(
            nameOrId = toolId,
            sourceUrl = sourceUrl,
            inlineContent = scriptCode,
            description = description.ifBlank { cleanName },
        )
        if (!ok) return@withContext false to msg
        val rec = PluginRecord(
            id = toolId,
            name = cleanName,
            description = description.ifBlank { if (sourceUrl.isNotBlank()) "安装自 $sourceUrl" else "沙箱扩展插件" },
            kind = "sandbox_tool",
            version = "1.0.0",
            enabled = true,
            removable = true,
            sourceUrl = sourceUrl,
            tools = listOf(toolId),
            command = toolId,
        )
        mutate { cur -> cur.copy(customPlugins = listOf(rec) + cur.customPlugins) }
        true to "✓ 插件「$cleanName」已安装并启用"
    }

    /**
     * Installs an Open-Source Plugin Plaza manifest directly into Sol Next:
     * - Persists the manifest locally in `plazaManifests`
     * - Automatically registers & syncs its `mcpEndpointUrl` into `SolMcpA2aStore` if declared
     * - Immediately activates its `systemPromptRule`, `slashCommands`, and `quickActions` inside the agent!
     */
    suspend fun installPlazaPlugin(
        manifest: ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val err = ai.sol.next.core.plugins.SolPluginPlazaSpec.validateManifest(manifest)
        if (err != null) return@withContext false to err
        val cleanEndpoint = manifest.mcpEndpointUrl.trim()
        if (cleanEndpoint.isNotBlank()) {
            // Preserve any existing non-blank OAuth bearerToken for matching mcpEndpointUrl (NEVER overwrite with ""!)
            val existingBearer = mcpA2a.state.value.mcpServers
                .firstOrNull { it.endpointUrl.trim().equals(cleanEndpoint, ignoreCase = true) }
                ?.bearerToken
                ?.trim()
                .orEmpty()
            runCatching {
                mcpA2a.addAndSyncMcpServer(
                    name = manifest.name,
                    endpointUrl = cleanEndpoint,
                    bearerToken = existingBearer,
                )
            }
        }
        val rec = PluginRecord(
            id = manifest.id,
            name = manifest.name,
            description = manifest.tagline.ifBlank { manifest.description },
            kind = manifest.kind.ifBlank { "skill_pack" },
            version = manifest.version.ifBlank { "1.0.0" },
            enabled = true,
            removable = true,
            sourceUrl = manifest.repoUrl.ifBlank { cleanEndpoint },
            tools = manifest.slashCommands,
        )
        mutate { cur ->
            val nextManifests = listOf(manifest) + cur.plazaManifests.filterNot { it.id == manifest.id }
            val nextCustom = listOf(rec) + cur.customPlugins.filterNot { it.id == manifest.id }
            cur.copy(customPlugins = nextCustom, plazaManifests = nextManifests)
        }
        // Record install count asynchronously so UI never stalls waiting on network telemetry
        ioScope.launch {
            runCatching { ai.sol.next.core.plugins.SolPluginPlazaSpec.recordInstall(manifest.id) }
        }
        true to "✓ 已安装并集成插件「${manifest.name}」"
    }

    fun uninstallPlazaPlugin(id: String): Boolean {
        var removed = false
        var orphanedEndpoint = ""
        mutate { cur ->
            val targetManifest = cur.plazaManifests.firstOrNull { it.id == id }
            val nextManifests = cur.plazaManifests.filterNot { it.id == id }
            val nextCustom = cur.customPlugins.filterNot { it.id == id }
            removed = nextManifests.size < cur.plazaManifests.size || nextCustom.size < cur.customPlugins.size
            val candidateEp = targetManifest?.mcpEndpointUrl?.trim().orEmpty()
            if (candidateEp.isNotBlank() &&
                nextManifests.none { it.mcpEndpointUrl.trim().equals(candidateEp, ignoreCase = true) }
            ) {
                orphanedEndpoint = candidateEp
            }
            cur.copy(customPlugins = nextCustom, plazaManifests = nextManifests)
        }
        // Clean orphaned non-OAuth MCP entry cleanly (preserving any user-authenticated OAuth MCP server!)
        if (orphanedEndpoint.isNotBlank()) {
            mcpA2a.state.value.mcpServers
                .filter { it.endpointUrl.trim().equals(orphanedEndpoint, ignoreCase = true) && it.bearerToken.isBlank() }
                .forEach { srv -> mcpA2a.deleteMcpServer(srv.id) }
        }
        return removed
    }

    fun installedPlazaPlugins(): List<ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest> =
        _persisted.value.plazaManifests

    fun isPlazaPluginInstalled(id: String): Boolean =
        _persisted.value.plazaManifests.any { it.id == id }

    /**
     * Formats all enabled open-source Plaza plugins into a compact prompt extension block so every
     * installed plugin genuinely enhances Sol's chat & autonomous task agent immediately!
     */
    fun formatEnabledPlazaPluginsForAgent(): String {
        val st = _persisted.value
        if (st.plazaManifests.isEmpty()) return ""
        val disabledIds = st.customPlugins.filterNot { it.enabled }.map { it.id }.toSet()
        val active = st.plazaManifests.filterNot { it.id in disabledIds }
        if (active.isEmpty()) return ""
        return buildString {
            appendLine("[已安装开源插件集成能力 (${active.size})]")
            active.take(12).forEach { p ->
                val cmds = if (p.slashCommands.isNotEmpty()) " 指令:${p.slashCommands.joinToString("/")}" else ""
                val rule = p.systemPromptRule.trim().ifBlank { p.tagline }.take(220)
                appendLine("- ${p.name} (${p.id})$cmds：$rule")
            }
        }.trim()
    }

    fun removePlugin(id: String): Boolean {
        if (mcpA2a.state.value.mcpServers.any { it.id == id }) {
            mcpA2a.deleteMcpServer(id)
            return true
        }
        var removedCustom = false
        var removedManifest = false
        var orphanedEndpoint = ""
        mutate { cur ->
            val targetManifest = cur.plazaManifests.firstOrNull { it.id == id }
            val nextCustom = cur.customPlugins.filterNot { it.id == id }
            val nextManifests = cur.plazaManifests.filterNot { it.id == id }
            removedCustom = nextCustom.size < cur.customPlugins.size
            removedManifest = nextManifests.size < cur.plazaManifests.size
            val candidateEp = targetManifest?.mcpEndpointUrl?.trim().orEmpty()
            if (candidateEp.isNotBlank() &&
                nextManifests.none { it.mcpEndpointUrl.trim().equals(candidateEp, ignoreCase = true) }
            ) {
                orphanedEndpoint = candidateEp
            }
            cur.copy(customPlugins = nextCustom, plazaManifests = nextManifests)
        }
        if (orphanedEndpoint.isNotBlank()) {
            mcpA2a.state.value.mcpServers
                .filter { it.endpointUrl.trim().equals(orphanedEndpoint, ignoreCase = true) && it.bearerToken.isBlank() }
                .forEach { srv -> mcpA2a.deleteMcpServer(srv.id) }
        }
        if (removedCustom) sandbox.uninstallPackage(id)
        return removedCustom || removedManifest
    }

    suspend fun runCustomPlugin(id: String, args: String = ""): Pair<Boolean, String> {
        val p = allPlugins().firstOrNull { it.id == id } ?: return false to "未找到插件"
        if (!p.enabled) return false to "该插件已停用，请先开启"
        return when (p.kind) {
            "sandbox_tool" -> {
                // Execute directly via ProcessBuilder argument list (ZERO `sh -c` shell metacharacter injection!).
                val argList = tokenizeArgsSafely(args)
                val r = sandbox.runExecutableArgs(p.command, argList)
                r.ok to (r.stdout.ifBlank { r.stderr }.ifBlank { "执行完成（exit ${r.exitCode}）" })
            }
            "mcp" -> {
                val toolName = p.tools.firstOrNull().orEmpty()
                if (toolName.isBlank()) return false to "该 MCP 暂无可调用工具"
                val out = mcpA2a.handleAgentTool("mcp_call", p.name, toolName, args.ifBlank { "{}" })
                val failed = out.isBlank() ||
                    out.startsWith("执行失败") ||
                    out.startsWith("调用失败") ||
                    out.startsWith("错误") ||
                    out.startsWith("未找到") ||
                    out.startsWith("不支持") ||
                    out.startsWith("✗") ||
                    out.startsWith("✕") ||
                    out.startsWith("ERROR", ignoreCase = true)
                (!failed) to out
            }
            else -> true to "内置插件「${p.name}」已就绪"
        }
    }

    private fun tokenizeArgsSafely(raw: String): List<String> {
        val s = raw.trim()
        if (s.isEmpty()) return emptyList()
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quote != null -> {
                    if (c == quote) {
                        quote = null
                    } else if (c == '\\' && i + 1 < s.length) {
                        cur.append(s[++i])
                    } else {
                        cur.append(c)
                    }
                }
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() -> {
                    if (cur.isNotEmpty()) {
                        tokens += cur.toString()
                        cur.setLength(0)
                    }
                }
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotEmpty()) tokens += cur.toString()
        return tokens
    }

    fun snapshotJson(): String {
        val list = allPlugins()
        return json.encodeToString(list)
    }

    private fun mutate(transform: (PersistedPluginState) -> PersistedPluginState) {
        synchronized(lock) {
            val next = transform(_persisted.value)
            _persisted.value = next
            schedulePersistLocked(next)
        }
    }

    private fun schedulePersistLocked(snapshot: PersistedPluginState) {
        pendingPersist.set(snapshot)
        runCatching {
            persistExecutor.execute {
                val latest = pendingPersist.getAndSet(null) ?: return@execute
                runCatching {
                    val bytes = json.encodeToString(latest).toByteArray(Charsets.UTF_8)
                    SolLocalCipher.writeBytesAtomically(storeFile, bytes)
                }
            }
        }
    }

    private fun load(): PersistedPluginState = runCatching {
        if (storeFile.exists()) json.decodeFromString<PersistedPluginState>(storeFile.readText())
        else PersistedPluginState()
    }.getOrDefault(PersistedPluginState())

    companion object {
        val BUILTIN_PLUGINS: List<PluginRecord> = listOf(
            PluginRecord("builtin_browser", "内置智能浏览器", "像 Antigravity 一样编号元素、点击填表、截图与提取网页", "builtin", "1.0", true, false, tools = listOf("open_url", "dom_snapshot", "click_ref", "type_ref", "screenshot")),
            PluginRecord("builtin_search", "内置全网搜索", "默认关闭即时拦截；可在工具/插件中按需启用或接入博查 / Tavily / Serper / Brave", "builtin", "1.0", false, false, tools = listOf("web_search")),
            PluginRecord("builtin_image_gen", "AI 生图插件", "对话中直接生图、预览、保存到 Sol 文件助手与手机相册", "builtin", "1.0", true, false, tools = listOf("generate_image")),
            PluginRecord("builtin_video_gen", "AI 生视频插件", "异步生成高清短视频并自动落盘，支持直接播放与分享发布", "builtin", "1.0", true, false, tools = listOf("generate_video")),
            PluginRecord("builtin_files", "Sol 文件助手", "独立桌面入口 + 统一管理图片/视频/文档/沙箱文件与系统分享", "builtin", "1.0", true, false, tools = listOf("list_files", "save_gallery", "share_file")),
            PluginRecord("builtin_social_publish", "抖音 / 社媒发布", "生图/生视频后自动带图带视频发起抖音、小红书、微信发布流程", "builtin", "1.0", true, false, tools = listOf("publish_douyin", "publish_xhs", "share_wechat")),
            PluginRecord("builtin_sandbox", "手机独立沙箱", "自由安装脚本/命令行工具包并运行隔离任务，一键重置", "builtin", "1.0", true, false, tools = listOf("sandbox_run", "sandbox_install")),
            PluginRecord("builtin_voice", "离线语音与免提", "按住说话、实时转写、打断纠偏与驾驶免提模式", "builtin", "1.0", true, false, tools = listOf("voice_ptt", "voice_handsfree")),
            PluginRecord("builtin_office", "效率工坊", "生成文档、表格、演示稿与结构化报告", "builtin", "1.0", true, false, tools = listOf("create_doc", "export_report")),
            PluginRecord("builtin_maps", "离线地图与出行", "本地路线查询与导航协同", "builtin", "1.0", true, false, tools = listOf("offline_map")),
        )
    }
}
