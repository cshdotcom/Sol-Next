/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.plugins

import ai.sol.next.core.plugins.SolMcpA2aClient
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Hardware-backed AES-256-GCM encrypted store for external **MCP Servers** (Streamable HTTP)
 * and **Google A2A v1.0 Peer Agents**, plus live tool dispatch for `SolGroundedAgent`.
 */
class SolMcpA2aStore(context: Context) {

    @Serializable
    data class StateBlob(
        val mcpServers: List<SolMcpA2aClient.McpServerConfig> = emptyList(),
        val a2aPeers: List<SolMcpA2aClient.A2aPeerConfig> = emptyList(),
    )

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-mcp-a2a-v1-aes")
    private val storeFile = File(File(context.applicationContext.filesDir, "plugins"), "mcp_a2a_v1.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<StateBlob> = _state.asStateFlow()

    fun summaryBadge(): String {
        val st = _state.value
        val mcpOn = st.mcpServers.count { it.enabled }
        val a2aOn = st.a2aPeers.count { it.enabled }
        return when {
            mcpOn == 0 && a2aOn == 0 -> "待配置"
            mcpOn > 0 && a2aOn > 0 -> "$mcpOn MCP · $a2aOn A2A"
            mcpOn > 0 -> "$mcpOn 个 MCP 已连"
            else -> "$a2aOn 个 A2A 已连"
        }
    }

    /** Connects to an MCP Streamable HTTP server, discovers live tools, and persists encrypted. */
    suspend fun addAndSyncMcpServer(
        name: String,
        endpointUrl: String,
        bearerToken: String = "",
    ): Pair<Boolean, String> {
        val cleanUrl = endpointUrl.trim()
        val res = SolMcpA2aClient.mcpListTools(cleanUrl, bearerToken.trim())
        val finalName = name.trim().ifBlank {
            runCatching { java.net.URI(cleanUrl).host.orEmpty() }.getOrDefault("").ifBlank { "MCP Server" }
        }.take(32)
        val cfg = SolMcpA2aClient.McpServerConfig(
            id = "mcp_" + UUID.randomUUID().toString().replace("-", "").take(8),
            name = finalName,
            endpointUrl = cleanUrl,
            bearerToken = bearerToken.trim(),
            enabled = true,
            discoveredTools = res.tools,
            lastSyncMs = System.currentTimeMillis(),
        )
        update { prev ->
            val rest = prev.mcpServers.filterNot { it.endpointUrl.equals(cleanUrl, ignoreCase = true) }
            prev.copy(mcpServers = listOf(cfg) + rest)
        }
        return res.ok to if (res.ok) "✓ 已接入 MCP「$finalName」· 发现 ${res.tools.size} 个工具" else "已保存配置，但测试连接失败：${res.message}"
    }

    suspend fun refreshMcpServer(id: String): Pair<Boolean, String> {
        val cur = _state.value.mcpServers.firstOrNull { it.id == id }
            ?: return false to "未找到该 MCP 服务器"
        val res = SolMcpA2aClient.mcpListTools(cur.endpointUrl, cur.bearerToken)
        if (res.ok) {
            update { prev ->
                prev.copy(
                    mcpServers = prev.mcpServers.map {
                        if (it.id == id) it.copy(discoveredTools = res.tools, lastSyncMs = System.currentTimeMillis()) else it
                    },
                )
            }
        }
        return res.ok to res.message
    }

    fun toggleMcpServer(id: String, enabled: Boolean) = update { prev ->
        prev.copy(mcpServers = prev.mcpServers.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun deleteMcpServer(id: String) = update { prev ->
        prev.copy(mcpServers = prev.mcpServers.filterNot { it.id == id })
    }

    /** Discovers a Google A2A v1.0 peer via `/.well-known/agent-card.json` and saves encrypted. */
    suspend fun discoverAndAddA2aPeer(
        baseUrl: String,
        bearerToken: String = "",
    ): Pair<Boolean, String> {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val res = SolMcpA2aClient.a2aDiscoverAgent(cleanUrl, bearerToken.trim())
        if (!res.ok) return false to res.message
        val cfg = SolMcpA2aClient.A2aPeerConfig(
            id = "a2a_" + UUID.randomUUID().toString().replace("-", "").take(8),
            name = res.name.take(36),
            baseUrl = res.rpcUrl.ifBlank { cleanUrl },
            bearerToken = bearerToken.trim(),
            description = res.description.take(180),
            skills = res.skills,
            enabled = true,
            lastSyncMs = System.currentTimeMillis(),
        )
        update { prev ->
            val rest = prev.a2aPeers.filterNot { it.baseUrl.equals(cfg.baseUrl, ignoreCase = true) }
            prev.copy(a2aPeers = listOf(cfg) + rest)
        }
        return true to "✓ ${res.message}"
    }

    fun toggleA2aPeer(id: String, enabled: Boolean) = update { prev ->
        prev.copy(a2aPeers = prev.a2aPeers.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun deleteA2aPeer(id: String) = update { prev ->
        prev.copy(a2aPeers = prev.a2aPeers.filterNot { it.id == id })
    }

    /** Formats a compact prompt catalog of active MCP tools & A2A peer agents for `SolGroundedAgent`. */
    fun formatAgentCatalog(): String {
        val st = _state.value
        val activeMcps = st.mcpServers.filter { it.enabled }
        val activeA2as = st.a2aPeers.filter { it.enabled }
        if (activeMcps.isEmpty() && activeA2as.isEmpty()) return ""
        return buildString {
            append("[外部 MCP / A2A 能力 · 可直接调用 mcp_a2a_call]\n")
            activeMcps.forEach { m ->
                val toolNames = m.discoveredTools.take(8).joinToString(", ") { it.name }
                append("- MCP「").append(m.name).append("」")
                if (toolNames.isNotBlank()) append("：工具[").append(toolNames).append("]")
                append('\n')
            }
            activeA2as.forEach { a ->
                append("- A2A 智能体「").append(a.name).append("」")
                if (a.skills.isNotEmpty()) append("：能力[").append(a.skills.take(6).joinToString(", ")).append("]")
                append('\n')
            }
        }.trim()
    }

    /** Live tool handler wired directly into `SolGroundedAgent` (`mcp_a2a_call`). */
    suspend fun handleAgentTool(
        mode: String,
        target: String,
        toolName: String,
        argsJson: String,
    ): String {
        val st = _state.value
        val cleanMode = mode.trim().lowercase()
        val cleanTarget = target.trim()
        return when (cleanMode) {
            "catalog", "list", "status" -> {
                formatAgentCatalog().ifBlank { "当前尚未配置外部 MCP 服务器或 Google A2A 协作智能体（可在「前沿智核」中一键接入）。" }
            }
            "mcp_call" -> {
                val active = st.mcpServers.filter { it.enabled }
                val server = active.firstOrNull {
                    it.id.equals(cleanTarget, true) || it.name.equals(cleanTarget, true) ||
                        it.discoveredTools.any { t -> t.name.equals(toolName.trim(), true) }
                } ?: active.firstOrNull()
                    ?: return "未找到可用的 MCP 服务器（请在「前沿智核 › MCP·A2A」先接入）。"
                val res = SolMcpA2aClient.mcpCallTool(
                    endpointUrl = server.endpointUrl,
                    toolName = toolName.trim(),
                    argumentsJson = argsJson.ifBlank { "{}" },
                    bearerToken = server.bearerToken,
                )
                if (res.ok) "✓ MCP「${server.name}/${toolName.trim()}」返回：\n${res.output}" else "失败：${res.output}"
            }
            "a2a_delegate", "a2a_send" -> {
                val active = st.a2aPeers.filter { it.enabled }
                val peer = active.firstOrNull {
                    it.id.equals(cleanTarget, true) || it.name.contains(cleanTarget, true)
                } ?: active.firstOrNull()
                    ?: return "未找到可用的 Google A2A 协作智能体（请在「前沿智核 › MCP·A2A」先发现并接入）。"
                val prompt = argsJson.ifBlank { toolName }.trim()
                val res = SolMcpA2aClient.a2aSendTask(
                    rpcUrl = peer.baseUrl,
                    prompt = prompt,
                    bearerToken = peer.bearerToken,
                )
                if (res.ok) "✓ A2A「${peer.name}」(${res.state}) 返回：\n${res.output}" else "失败：${res.output}"
            }
            else -> "不支持的 mcp_a2a_call mode：$mode（请使用 catalog / mcp_call / a2a_delegate）"
        }
    }

    private fun update(transform: (StateBlob) -> StateBlob) {
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            persistLocked(next)
        }
    }

    private fun load(): StateBlob = synchronized(lock) {
        if (!storeFile.exists()) return StateBlob()
        runCatching {
            val enc = storeFile.readText().trim()
            if (enc.isEmpty()) return StateBlob()
            val plain = cipher.decryptStringFromBase64(enc) ?: return StateBlob()
            json.decodeFromString<StateBlob>(plain)
        }.getOrDefault(StateBlob())
    }

    private fun persistLocked(blob: StateBlob) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val plain = json.encodeToString(blob)
            val enc = cipher.encryptStringToBase64(plain)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(enc)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(enc)
                tmp.delete()
            }
        }
    }
}
