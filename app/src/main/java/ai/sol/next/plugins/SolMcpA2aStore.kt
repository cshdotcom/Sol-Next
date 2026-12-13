/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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
        val lastSyncOkById: Map<String, Boolean> = emptyMap(),
    )

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-mcp-a2a-v1-aes")
    private val storeFile = File(File(context.applicationContext.filesDir, "plugins"), "mcp_a2a_v1.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    @Volatile
    var loadFailed: Boolean = false
        private set

    private val _keyStoreLocked = MutableStateFlow(false)
    val keyStoreLocked: StateFlow<Boolean> = _keyStoreLocked.asStateFlow()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<StateBlob> = _state.asStateFlow()

    fun isLastSyncOk(serverId: String): Boolean {
        val st = _state.value
        st.lastSyncOkById[serverId]?.let { return it }
        val srv = st.mcpServers.firstOrNull { it.id == serverId } ?: return false
        return srv.enabled && srv.lastSyncMs > 0L
    }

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
        persistFailure:Boolean=true,
    ): Pair<Boolean, String> {
        val cleanUrl = endpointUrl.trim()
        val cleanToken = bearerToken.trim()
        val res = SolMcpA2aClient.mcpListTools(cleanUrl, cleanToken)
        if(!persistFailure && !res.ok) return false to "MCP 连接未通过，原配置已保留。"+res.message.take(180)
        val finalName = name.trim().ifBlank {
            runCatching { java.net.URI(cleanUrl).host.orEmpty() }.getOrDefault("").ifBlank { "MCP Server" }
        }.take(32)
        val isAuthRejected = !res.ok && (
            res.message.contains("HTTP 401", ignoreCase = true) ||
                res.message.contains("HTTP 403", ignoreCase = true) ||
                res.message.contains("unauthorized", ignoreCase = true) ||
                res.message.contains("forbidden", ignoreCase = true)
            )
        val existingByUrl = _state.value.mcpServers.firstOrNull { it.endpointUrl.equals(cleanUrl, ignoreCase = true) }
        val serverId = existingByUrl?.id ?: ("mcp_" + UUID.randomUUID().toString().replace("-", "").take(8))
        // Never persist a failed 401/403 (or failed sync) MCP server as enabled = true!
        val cfg = SolMcpA2aClient.McpServerConfig(
            id = serverId,
            name = finalName,
            endpointUrl = cleanUrl,
            bearerToken = cleanToken,
            enabled = res.ok,
            discoveredTools = if (res.ok) res.tools else existingByUrl?.discoveredTools.orEmpty(),
            lastSyncMs = System.currentTimeMillis(),
        )
        val saved = update { prev ->
            val removedIds = prev.mcpServers
                .filter { it.endpointUrl.equals(cleanUrl, ignoreCase = true) && it.id != serverId }
                .map { it.id }
                .toSet()
            val rest = prev.mcpServers.filterNot { it.endpointUrl.equals(cleanUrl, ignoreCase = true) }
            val nextSyncMap = (prev.lastSyncOkById - removedIds) + (serverId to res.ok)
            prev.copy(mcpServers = listOf(cfg) + rest, lastSyncOkById = nextSyncMap)
        }
        if (!saved) {
            return false to "加密存储暂时锁定，无法保存 MCP 配置，请解锁设备后重试"
        }
        return when {
            res.ok -> true to "✓ 已接入 MCP「$finalName」· 发现 ${res.tools.size} 个工具"
            isAuthRejected -> false to "已保存配置（鉴权未通过，未启用）：${res.message}"
            else -> false to "已保存配置（未启用），测试连接失败：${res.message}"
        }
    }

    suspend fun refreshMcpServer(id: String): Pair<Boolean, String> {
        val cur = _state.value.mcpServers.firstOrNull { it.id == id }
            ?: return false to "未找到该 MCP 服务器"
        val res = SolMcpA2aClient.mcpListTools(cur.endpointUrl, cur.bearerToken)
        val isAuthRejected = !res.ok && (
            res.message.contains("HTTP 401", ignoreCase = true) ||
                res.message.contains("HTTP 403", ignoreCase = true)
            )
        update { prev ->
            prev.copy(
                mcpServers = prev.mcpServers.map {
                    if (it.id != id) it
                    else if (res.ok) it.copy(discoveredTools = res.tools, lastSyncMs = System.currentTimeMillis())
                    else if (isAuthRejected) it.copy(enabled = false, lastSyncMs = System.currentTimeMillis())
                    else it.copy(lastSyncMs = System.currentTimeMillis())
                },
                lastSyncOkById = prev.lastSyncOkById + (id to res.ok),
            )
        }
        return res.ok to res.message
    }

    fun toggleMcpServer(id: String, enabled: Boolean) {
        update { prev ->
            prev.copy(mcpServers = prev.mcpServers.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }

    fun deleteMcpServer(id: String) {
        update { prev ->
            prev.copy(
                mcpServers = prev.mcpServers.filterNot { it.id == id },
                lastSyncOkById = prev.lastSyncOkById - id,
            )
        }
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
        val saved = update { prev ->
            val rest = prev.a2aPeers.filterNot { it.baseUrl.equals(cfg.baseUrl, ignoreCase = true) }
            prev.copy(a2aPeers = listOf(cfg) + rest)
        }
        if (!saved) return false to "加密存储暂时锁定，无法保存 A2A 智能体配置"
        return true to "✓ ${res.message}"
    }

    fun toggleA2aPeer(id: String, enabled: Boolean) {
        update { prev ->
            prev.copy(a2aPeers = prev.a2aPeers.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }

    fun deleteA2aPeer(id: String) {
        update { prev ->
            prev.copy(a2aPeers = prev.a2aPeers.filterNot { it.id == id })
        }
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
        val cleanTool = toolName.trim()
        return when (cleanMode) {
            "catalog", "list", "status" -> {
                formatAgentCatalog().ifBlank { "当前尚未配置外部 MCP 服务器或 Google A2A 协作智能体（可在「前沿智核」中一键接入）。" }
            }
            "mcp_call" -> {
                val active = st.mcpServers.filter { it.enabled }
                if (active.isEmpty()) {
                    return "未找到可用的 MCP 服务器（请在「前沿智核 › MCP·A2A」先接入）。"
                }
                // Strict target matching: NEVER silently fall back to an unrelated MCP server on target mismatch!
                val server = if (cleanTarget.isNotEmpty()) {
                    active.firstOrNull {
                        it.id.equals(cleanTarget, ignoreCase = true) || it.name.equals(cleanTarget, ignoreCase = true)
                    } ?: return "未找到名为「$cleanTarget」的已启用 MCP 服务器（当前已启用：${active.joinToString("、") { it.name }}）。"
                } else if (cleanTool.isNotEmpty()) {
                    val toolMatches = active.filter { srv ->
                        srv.discoveredTools.any { t -> t.name.equals(cleanTool, ignoreCase = true) }
                    }
                    when {
                        toolMatches.size == 1 -> toolMatches.first()
                        toolMatches.size > 1 -> return "多个 MCP 服务器均包含工具「$cleanTool」，请指定 target：${toolMatches.joinToString("、") { it.name }}"
                        active.size == 1 && active.first().discoveredTools.isEmpty() -> active.first()
                        else -> return "未找到提供工具「$cleanTool」的已启用 MCP 服务器，请指定正确的 target。"
                    }
                } else {
                    return "调用 mcp_call 必须指定 target 或 toolName。"
                }
                val res = SolMcpA2aClient.mcpCallTool(
                    endpointUrl = server.endpointUrl,
                    toolName = cleanTool,
                    argumentsJson = argsJson.ifBlank { "{}" },
                    bearerToken = server.bearerToken,
                )
                if (res.ok) "✓ MCP「${server.name}/$cleanTool」返回：\n${res.output}" else "失败：${res.output}"
            }
            "a2a_delegate", "a2a_send" -> {
                val active = st.a2aPeers.filter { it.enabled }
                if (active.isEmpty()) {
                    return "未找到可用的 Google A2A 协作智能体（请在「前沿智核 › MCP·A2A」先发现并接入）。"
                }
                // Strict target matching: NEVER fall back to an unrelated A2A peer on target mismatch!
                val peer = if (cleanTarget.isNotEmpty()) {
                    active.firstOrNull {
                        it.id.equals(cleanTarget, ignoreCase = true) || it.name.equals(cleanTarget, ignoreCase = true)
                    } ?: active.filter { it.name.contains(cleanTarget, ignoreCase = true) }.singleOrNull()
                        ?: return "未找到匹配的已启用 Google A2A 智能体「$cleanTarget」（当前已启用：${active.joinToString("、") { it.name }}）。"
                } else if (active.size == 1) {
                    active.first()
                } else {
                    return "当前已启用多个 A2A 智能体，请明确指定 target：${active.joinToString("、") { it.name }}"
                }
                val prompt = argsJson.ifBlank { cleanTool }.trim()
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

    private fun tryRecoverIfLoadFailedLocked(): Boolean {
        val reloaded = loadLocked()
        if (loadFailed) return false
        _state.value = reloaded
        return true
    }

    private fun update(transform: (StateBlob) -> StateBlob): Boolean = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized false
        val next = transform(_state.value)
        if (!persistLocked(next)) return@synchronized false
        _state.value = next
        true
    }

    private fun load(): StateBlob = synchronized(lock) { loadLocked() }

    private fun loadLocked(): StateBlob {
        if (!storeFile.exists()) {
            loadFailed = false
            _keyStoreLocked.value = false
            return StateBlob()
        }
        val enc = try {
            storeFile.readText(Charsets.UTF_8).trim()
        } catch (_: Throwable) {
            loadFailed = true
            _keyStoreLocked.value = true
            return StateBlob()
        }
        if (enc.isEmpty()) {
            loadFailed = false
            _keyStoreLocked.value = false
            return StateBlob()
        }
        return runCatching {
            val plain = cipher.decryptStringFromBase64(enc)
            if (plain.isBlank()) throw IllegalStateException("Decrypted MCP/A2A store is blank")
            val parsed = json.decodeFromString<StateBlob>(plain)
            loadFailed = false
            _keyStoreLocked.value = false
            parsed
        }.getOrElse {
            // Existing non-empty encrypted MCP/A2A store failed to decrypt — fail CLOSED!
            loadFailed = true
            _keyStoreLocked.value = true
            StateBlob()
        }
    }

    private fun persistLocked(blob: StateBlob): Boolean {
        if (loadFailed) return false
        return runCatching {
            val plain = json.encodeToString(blob)
            val enc = cipher.encryptStringToBase64(plain)
            if (enc.isBlank()) return@runCatching false
            SolLocalCipher.writeBytesAtomically(storeFile, enc.toByteArray(Charsets.UTF_8))
            true
        }.getOrDefault(false)
    }
}
