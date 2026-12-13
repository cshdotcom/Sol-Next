/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.BuildConfig

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolExternalApiBridge
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * **Sol Clean-Room Model Context Protocol (MCP) Client & GitHub Skill Importer**
 *
 * 100% original Apache-2.0 Kotlin implementation of the open MCP JSON-RPC 2.0 protocol
 * over Streamable HTTP and SSE (`initialize`, `tools/list`, `tools/call`, `Mcp-Session-Id`
 * negotiation, optional Bearer OAuth header), plus direct GitHub `SKILL.md` / `.sol.md` import.
 */
class SolMcpProtocolClient(private val app: SolNextApp) {

    @Serializable
    data class McpServerConfig(
        val id: String,
        val name: String,
        val url: String,
        val bearerToken: String = "",
        val tools: List<McpToolSpec> = emptyList(),
        val sessionId: String = "",
    )

    @Serializable
    data class McpToolSpec(
        val name: String,
        val description: String = "",
    )

    private val storeFile = File(app.filesDir, "sol_mcp_servers_v1.enc")
    private val legacyPlaintextFile = File(app.filesDir, "sol_mcp_servers_v1.json")
    private val cipher = ai.sol.next.personal.SolLocalCipher("sol-next-mcp-proto-v1-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val rpcCounter = AtomicInteger(1)
    private val lock = Any()
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .build()
    }

    private var servers: MutableList<McpServerConfig> = mutableListOf()
    @Volatile private var serversLoadFailed: Boolean = false

    private fun buildPinnedClient(expectedHost: String, pinnedAddrs: List<InetAddress>): OkHttpClient =
        http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname.equals(expectedHost, ignoreCase = true)) {
                            pinnedAddrs
                        } else {
                            throw UnknownHostException("Unexpected MCP host redirect: $hostname")
                        }
                },
            )
            .build()

    private fun validateMcpEndpoint(rawUrl: String): Pair<okhttp3.HttpUrl, List<InetAddress>>? {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return null
        val explicitLoopback = SolExternalApiBridge.isLoopbackAddress(parsed.host)
        return SolExternalApiBridge.validateSafeOutboundUrl(rawUrl, allowLoopback = explicitLoopback)
    }

    init {
        loadServers()
    }

    fun listServers(): List<McpServerConfig> = synchronized(lock) { servers.toList() }

    /**
     * Connects to a remote MCP Streamable HTTP / SSE server: performs JSON-RPC `initialize`
     * followed by `tools/list` and persists the discovered tool catalog locally.
     */
    suspend fun connectAndDiscover(
        endpointUrl: String,
        name: String = "",
        bearerToken: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanUrl = sanitizeUrl(endpointUrl)
        val validatedEndpoint = validateMcpEndpoint(cleanUrl)
        if (validatedEndpoint == null) {
            return@withContext false to "安全拦截：MCP 服务地址必须为公网 HTTPS 地址（或本机明确环回地址），且禁止指向内网/云元数据服务。"
        }
        val parsedHttpUrl = validatedEndpoint.first
        val safeToken = sanitizeHeaderToken(bearerToken)
        val initPayload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", rpcCounter.getAndIncrement())
            put("method", "initialize")
            put("params", buildJsonObject {
                put("protocolVersion", "2025-03-26")
                put("capabilities", buildJsonObject {})
                put("clientInfo", buildJsonObject {
                    put("name", "Sol-Next-Android")
                    put("version", BuildConfig.VERSION_NAME)
                })
            })
        }
        val (initOk, initBody, sessionId, initErr) = sendJsonRpc(cleanUrl, initPayload.toString(), safeToken, "")
        if (!initOk) {
            return@withContext false to "连接 MCP 服务失败：$initErr"
        }

        val listPayload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", rpcCounter.getAndIncrement())
            put("method", "tools/list")
            put("params", buildJsonObject {})
        }
        val (listOk, listBody, nextSid, _) = sendJsonRpc(cleanUrl, listPayload.toString(), safeToken, sessionId)
        val discovered = if (listOk) parseToolList(listBody) else emptyList()
        val label = name.trim().ifBlank {
            parsedHttpUrl.host.ifBlank { "MCP Server" }
        }
        val entry = McpServerConfig(
            id = "mcp_${UUID.randomUUID().toString().take(8)}",
            name = label,
            url = cleanUrl,
            bearerToken = safeToken,
            tools = discovered,
            sessionId = nextSid.ifBlank { sessionId },
        )
        synchronized(lock) {
            servers.removeAll { it.url.equals(cleanUrl, ignoreCase = true) }
            servers.add(0, entry)
            persistLocked()
        }
        val toolSummary = if (discovered.isEmpty()) {
            "握手成功（该节点未返回公开工具列表，可能需 OAuth Token）。"
        } else {
            "发现 **${discovered.size}** 个可用工具：\n" +
                discovered.take(8).joinToString("\n") { "- `${it.name}`：${it.description.take(64).ifBlank { "MCP 工具" }}" }
        }
        true to "✓ 已接入 MCP 服务 **${entry.name}**（`${entry.url}`）\n$toolSummary"
    }

    /** Calls a named tool on any connected MCP server via JSON-RPC 2.0 `tools/call`. */
    suspend fun callTool(
        toolName: String,
        argumentsJson: String = "{}",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val targetServer = synchronized(lock) {
            servers.firstOrNull { s -> s.tools.any { it.name.equals(toolName, ignoreCase = true) } }
                ?: servers.firstOrNull()
        } ?: return@withContext false to "当前还没有接入 MCP 服务。直接说「连接 MCP 服务 https://...」即可接入。"

        val argsObj = runCatching { json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: buildJsonObject {}
        val callPayload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", rpcCounter.getAndIncrement())
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", toolName.trim())
                put("arguments", argsObj)
            })
        }
        val (ok, body, _, err) = sendJsonRpc(targetServer.url, callPayload.toString(), targetServer.bearerToken, targetServer.sessionId)
        if (!ok) return@withContext false to "调用 MCP 工具 `$toolName` 失败：$err"
        val isToolError = runCatching {
            val root = json.parseToJsonElement(body) as? JsonObject
            ((root?.get("result") as? JsonObject)?.get("isError") as? JsonPrimitive)?.booleanOrNull == true
        }.getOrDefault(false)
        val extracted = extractCallResultText(body).ifBlank { body.take(2000) }
        if (isToolError) {
            return@withContext false to "MCP 工具 `$toolName` 返回错误：$extracted"
        }
        true to extracted
    }

    /**
     * Imports a `.sol.md` or `SKILL.md` skill directly from any GitHub URL
     * (automatically translating `github.com/.../blob/...` to `raw.githubusercontent.com`).
     */
    suspend fun importSkillFromGitHubUrl(url: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val rawUrl = toRawGitHubUrl(sanitizeUrl(url))
        val httpUrl = rawUrl.toHttpUrlOrNull()
            ?: return@withContext false to "GitHub 技能链接格式无效：`$rawUrl`"
        val allowedHosts = setOf("raw.githubusercontent.com", "github.com", "gist.githubusercontent.com")
        if (!httpUrl.scheme.equals("https", true) || httpUrl.host.lowercase(Locale.US) !in allowedHosts) {
            return@withContext false to "安全拦截：GitHub 技能导入仅允许 HTTPS 的 github.com / raw.githubusercontent.com 链接。"
        }
        val validated = SolExternalApiBridge.validateSafeOutboundUrl(rawUrl, allowLoopback = false)
            ?: return@withContext false to "安全拦截：GitHub 技能链接未通过 DNS 公网 SSRF 校验。"
        val (validatedUrl, pinnedAddrs) = validated
        val pinnedClient = buildPinnedClient(validatedUrl.host, pinnedAddrs)
        runCatching {
            val req = Request.Builder()
                .url(validatedUrl)
                .header("User-Agent", "Sol-Next-Android/0.3")
                .get()
                .build()
            pinnedClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    return@withContext false to "安全拦截：GitHub 技能导入禁止跨站重定向（HTTP ${resp.code}）。"
                }
                if (!resp.isSuccessful) {
                    return@withContext false to "无法拉取 GitHub 技能文件（HTTP ${resp.code}）：`$rawUrl`"
                }
                val md = readBoundedResponseText(resp, MAX_SKILL_MD_BYTES)
                if (md.isBlank()) return@withContext false to "目标 GitHub 技能文件内容为空。"
                val (ok, msg) = app.skillRecipes.importFromMarkdownOrDeepLink(md)
                if (ok) {
                    true to "$msg（来自 GitHub），直接说相关需求就能自动触发使用。"
                } else {
                    false to msg
                }
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            false to "拉取 GitHub 技能失败：${err.message ?: "网络异常"}"
        }
    }

    private fun sanitizeUrl(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty() && s.last() in TRAILING_URL_PUNCT) {
            s = s.dropLast(1)
        }
        return s
    }

    private fun sanitizeHeaderToken(raw: String): String =
        raw.trim().replace("\r", "").replace("\n", "")

    private fun readBoundedResponseText(resp: Response, maxBytes: Int): String {
        val body = resp.body ?: return ""
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun toRawGitHubUrl(url: String): String {
        val clean = sanitizeUrl(url)
        if (clean.contains("raw.githubusercontent.com")) return clean
        val blobRegex = Regex("""https?://github\.com/([^/]+)/([^/]+)/blob/(.+)""", RegexOption.IGNORE_CASE)
        blobRegex.find(clean)?.let { m ->
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
        }
        val repoRegex = Regex("""https?://github\.com/([^/]+)/([^/]+)/?$""", RegexOption.IGNORE_CASE)
        repoRegex.find(clean)?.let { m ->
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/main/SKILL.md"
        }
        return clean
    }

    private data class RpcResponse(val ok: Boolean, val body: String, val sessionId: String, val error: String)

    private fun sendJsonRpc(url: String, payload: String, bearer: String, sessionId: String): RpcResponse {
        val cleanUrl = sanitizeUrl(url)
        val validated = validateMcpEndpoint(cleanUrl)
            ?: return RpcResponse(false, "", "", "安全拦截：MCP URL 未通过 SSRF 公网/环回校验：$cleanUrl")
        val (httpUrl, pinnedAddrs) = validated
        val pinnedClient = buildPinnedClient(httpUrl.host, pinnedAddrs)
        val safeBearer = sanitizeHeaderToken(bearer)
        val safeSessionId = sanitizeHeaderToken(sessionId)

        return runCatching {
            val rb = Request.Builder()
                .url(httpUrl)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
            if (safeBearer.isNotBlank()) rb.header("Authorization", "Bearer $safeBearer")
            if (safeSessionId.isNotBlank()) rb.header("Mcp-Session-Id", safeSessionId)

            pinnedClient.newCall(rb.build()).execute().use { resp ->
                if (resp.code in 300..399) {
                    return RpcResponse(false, "", "", "安全拦截：MCP 服务禁止跨站重定向（HTTP ${resp.code}）")
                }
                val sid = resp.header("Mcp-Session-Id").orEmpty()
                val contentType = resp.header("Content-Type").orEmpty()
                val raw = readBoundedResponseText(resp, MAX_RPC_RESPONSE_BYTES)
                if (!resp.isSuccessful) {
                    return RpcResponse(false, "", sid, "HTTP ${resp.code}: ${raw.take(160)}")
                }
                val isSse = contentType.contains("text/event-stream", ignoreCase = true) || looksLikeSseStream(raw)
                val normalized = if (isSse) extractSseJsonPayload(raw) else raw.trim()
                if (normalized.isBlank()) {
                    return RpcResponse(false, "", sid, "MCP 服务返回空响应或仅包含心跳帧")
                }
                val parsedObj = runCatching { json.parseToJsonElement(normalized) as? JsonObject }.getOrNull()
                    ?: return RpcResponse(false, normalized, sid, "MCP 返回内容不是有效的 JSON-RPC 2.0 响应：${normalized.take(160)}")
                // Strictly check JSON-RPC 2.0 "error" field — NEVER treat JSON-RPC error objects as success!
                val rpcErrorEl = parsedObj["error"]
                if (rpcErrorEl != null && rpcErrorEl !is JsonNull) {
                    val errMsg = formatJsonRpcError(rpcErrorEl)
                    return RpcResponse(false, normalized, sid, errMsg)
                }
                RpcResponse(true, normalized, sid, "")
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            RpcResponse(false, "", "", err.message ?: "网络错误")
        }
    }

    private fun looksLikeSseStream(raw: String): Boolean {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
        return trimmed.startsWith("event:") ||
            trimmed.startsWith("data:") ||
            trimmed.startsWith("id:") ||
            trimmed.startsWith(":")
    }

    /**
     * Spec-compliant W3C SSE / MCP Streamable HTTP parser:
     *  - Splits events on blank lines (`\n\n` / `\r\n\r\n`)
     *  - Concatenates multi-line `data:` fields within the same event using `\n`
     *  - Ignores comment lines (`:...`) and empty keepalive frames
     *  - Selects the JSON-RPC response object (preferring an event containing `"result"` or `"error"`)
     */
    private fun extractSseJsonPayload(sse: String): String {
        val events = mutableListOf<String>()
        val dataBuf = StringBuilder()

        fun flushEvent() {
            if (dataBuf.isNotEmpty()) {
                val payload = dataBuf.toString().trim()
                dataBuf.setLength(0)
                if (payload.isNotEmpty()) {
                    events += payload
                }
            }
        }

        val normalizedNewlines = sse.replace("\r\n", "\n").replace('\r', '\n')
        for (line in normalizedNewlines.split('\n')) {
            if (line.isEmpty()) {
                flushEvent()
                continue
            }
            if (line.startsWith(":")) {
                // SSE comment / keepalive ping
                continue
            }
            val colonIdx = line.indexOf(':')
            val field = if (colonIdx >= 0) line.substring(0, colonIdx) else line
            var value = if (colonIdx >= 0) line.substring(colonIdx + 1) else ""
            if (value.startsWith(" ")) value = value.substring(1)
            if (field == "data") {
                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                dataBuf.append(value)
            }
        }
        flushEvent()

        var fallbackJsonObj: String? = null
        var rpcResponseJson: String? = null
        for (payload in events) {
            val obj = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: continue
            fallbackJsonObj = payload
            if (obj.containsKey("result") || obj.containsKey("error")) {
                rpcResponseJson = payload
            }
        }
        return rpcResponseJson ?: fallbackJsonObj.orEmpty()
    }

    private fun formatJsonRpcError(errorEl: kotlinx.serialization.json.JsonElement): String {
        val errObj = errorEl as? JsonObject
        if (errObj != null) {
            val code = (errObj["code"] as? JsonPrimitive)?.intOrNull
            val message = (errObj["message"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "JSON-RPC 错误" }
            val data = errObj["data"]?.takeIf { it !is JsonNull }?.toString()?.take(180).orEmpty()
            return buildString {
                append("JSON-RPC Error")
                if (code != null) append(" (").append(code).append(")")
                append(": ").append(message)
                if (data.isNotBlank()) append(" — ").append(data)
            }
        }
        return "JSON-RPC Error: ${errorEl.toString().take(200)}"
    }

    private fun parseToolList(rawJson: String): List<McpToolSpec> = runCatching {
        val root = (json.parseToJsonElement(rawJson) as? JsonObject) ?: return emptyList()
        val tools = (root["result"] as? JsonObject)?.get("tools") as? JsonArray ?: return emptyList()
        tools.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isBlank()) return@mapNotNull null
            val desc = (obj["description"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            McpToolSpec(name = name, description = desc)
        }
    }.getOrDefault(emptyList())

    private fun extractCallResultText(rawJson: String): String = runCatching {
        val root = (json.parseToJsonElement(rawJson) as? JsonObject) ?: return rawJson.take(1500)
        val contentArr = (root["result"] as? JsonObject)?.get("content") as? JsonArray ?: return rawJson.take(1500)
        contentArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            (obj["text"] as? JsonPrimitive)?.contentOrNull
        }.joinToString("\n").trim()
    }.getOrDefault(rawJson.take(1500))

    private fun loadServers() {
        synchronized(lock) {
            if (storeFile.isFile) {
                runCatching {
                    val plain = cipher.decrypt(storeFile.readBytes()).toString(Charsets.UTF_8)
                    if (plain.isNotBlank()) {
                        servers = json.decodeFromString<List<McpServerConfig>>(plain).toMutableList()
                    }
                    serversLoadFailed = false
                }.onFailure {
                    // Fail closed so transient Keystore decrypt failure can NEVER overwrite sol_mcp_servers_v1.enc!
                    serversLoadFailed = true
                }
            } else if (legacyPlaintextFile.isFile) {
                // One-time secure migration from legacy plaintext JSON to AES-256-GCM encrypted vault
                runCatching {
                    servers = json.decodeFromString<List<McpServerConfig>>(legacyPlaintextFile.readText(Charsets.UTF_8)).toMutableList()
                    serversLoadFailed = false
                    persistLocked()
                    legacyPlaintextFile.delete()
                }.onFailure {
                    serversLoadFailed = true
                }
            } else {
                serversLoadFailed = false
            }
        }
    }

    private fun persistLocked() {
        if (serversLoadFailed) return
        runCatching {
            val encrypted = cipher.encrypt(json.encodeToString(servers).toByteArray(Charsets.UTF_8))
            ai.sol.next.personal.SolLocalCipher.writeBytesAtomically(storeFile, encrypted)
            if (legacyPlaintextFile.isFile) runCatching { legacyPlaintextFile.delete() }
        }
    }

    companion object {
        private const val TRAILING_URL_PUNCT = ",，。；;）)】》」\"'、！？”’"
        private const val MAX_RPC_RESPONSE_BYTES = 1_048_576
        private const val MAX_SKILL_MD_BYTES = 512 * 1024
    }
}
