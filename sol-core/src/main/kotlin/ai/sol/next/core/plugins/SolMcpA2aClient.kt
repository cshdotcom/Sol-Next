/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.plugins

import ai.sol.next.core.SolProductIdentity
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Universal **MCP (Model Context Protocol — Streamable HTTP JSON-RPC 2.0)** &
 * **Google A2A v1.0 (Agent2Agent Protocol — AgentCard + JSON-RPC `tasks/send`)** Client.
 *
 * Enables Sol Next to:
 *  1. Connect to ANY external MCP server (Notion, GitHub, Home Assistant, enterprise tools)
 *     to discover live tools (`tools/list`) and execute them (`tools/call`) directly from the Agent.
 *  2. Discover ANY Google A2A peer agent (`/.well-known/agent-card.json`) and delegate sub-tasks
 *     via JSON-RPC `tasks/send`.
 *  3. Export Sol Next's own standard Google A2A v1.0 `AgentCard` JSON so desktop/cloud agents
 *     can inspect and interoperate with Sol Next seamlessly.
 */
object SolMcpA2aClient {
    private const val MAX_RESPONSE_BYTES = 512 * 1024
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = true }
    private val mcpSessionIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun rememberSessionId(endpointUrl: String, resp: Response): String? {
        val sid = (resp.header("Mcp-Session-Id") ?: resp.header("mcp-session-id"))?.trim()?.takeIf { it.isNotEmpty() }
        if (sid != null) {
            if (mcpSessionIds.size >= 64) {
                mcpSessionIds.keys.firstOrNull()?.let { mcpSessionIds.remove(it) }
            }
            mcpSessionIds[endpointUrl] = sid
        }
        return sid
    }

    private suspend fun performMcpInitialize(
        cleanUrl: String,
        bearerToken: String,
        client: OkHttpClient,
    ): String? {
        val initBody = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "init-" + UUID.randomUUID().toString().take(8))
            put("method", "initialize")
            put(
                "params",
                buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", buildJsonObject {})
                    put(
                        "clientInfo",
                        buildJsonObject {
                            put("name", "Sol-Next")
                            put("version", SolProductIdentity.versionName)
                        },
                    )
                },
            )
        }.toString()
        return try {
            val initReq = buildRpcRequest(cleanUrl, initBody, bearerToken, null)
            executeCancellable(client, initReq).use { resp ->
                rememberSessionId(cleanUrl, resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private val defaultHttp: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    @Serializable
    data class McpToolDef(
        val name: String,
        val description: String = "",
    )

    @Serializable
    data class McpServerConfig(
        val id: String,
        val name: String,
        val endpointUrl: String,
        val bearerToken: String = "",
        val enabled: Boolean = true,
        val discoveredTools: List<McpToolDef> = emptyList(),
        val lastSyncMs: Long = 0L,
    )

    @Serializable
    data class A2aPeerConfig(
        val id: String,
        val name: String,
        val baseUrl: String,
        val bearerToken: String = "",
        val description: String = "",
        val skills: List<String> = emptyList(),
        val enabled: Boolean = true,
        val lastSyncMs: Long = 0L,
    )

    data class McpListResult(
        val ok: Boolean,
        val tools: List<McpToolDef> = emptyList(),
        val message: String,
    )

    data class McpCallResult(
        val ok: Boolean,
        val output: String,
    )

    data class A2aDiscoverResult(
        val ok: Boolean,
        val name: String = "",
        val description: String = "",
        val rpcUrl: String = "",
        val skills: List<String> = emptyList(),
        val rawJson: String = "",
        val message: String,
    )

    data class A2aTaskResult(
        val ok: Boolean,
        val taskId: String = "",
        val state: String = "",
        val output: String,
    )

    /**
     * Connects to a Streamable HTTP MCP server (`initialize` + `tools/list`) and returns its tool catalog.
     */
    suspend fun mcpListTools(
        endpointUrl: String,
        bearerToken: String = "",
        client: OkHttpClient = defaultHttp,
    ): McpListResult = withContext(Dispatchers.IO) {
        val cleanUrl = endpointUrl.trim()
        if (!isValidHttpUrl(cleanUrl)) {
            return@withContext McpListResult(false, message = "MCP 地址需为有效的 http:// 或 https:// 地址")
        }
        try {
            // MCP 2025-03-26 initialize handshake (captures & caches Mcp-Session-Id for stateful servers)
            val sessionId = performMcpInitialize(cleanUrl, bearerToken, client) ?: mcpSessionIds[cleanUrl]

            // Call tools/list
            val listBody = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", "list-1")
                put("method", "tools/list")
                put("params", buildJsonObject {})
            }.toString()
            val req = buildRpcRequest(cleanUrl, listBody, bearerToken, sessionId)
            executeCancellable(client, req).use { resp ->
                rememberSessionId(cleanUrl, resp)
                val raw = readBoundedUtf8(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext McpListResult(false, message = "MCP 服务返回 HTTP ${resp.code}：${raw.take(120)}")
                }
                val root = parseJsonRpcObject(raw)
                    ?: return@withContext McpListResult(false, message = "MCP 响应无法解析为 JSON-RPC：${raw.take(120)}")
                root["error"]?.let { err ->
                    return@withContext McpListResult(false, message = "MCP 错误：${err.toString().take(140)}")
                }
                val arr = runCatching { root["result"]?.jsonObject?.get("tools")?.jsonArray }.getOrNull().orEmpty()
                val tools = arr.mapNotNull { el ->
                    runCatching {
                        val obj = el.jsonObject
                        val n = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        if (n.isEmpty()) null
                        else McpToolDef(
                            name = n,
                            description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().take(120),
                        )
                    }.getOrNull()
                }
                McpListResult(true, tools = tools, message = "连接成功 · 发现 ${tools.size} 个 MCP 工具")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            McpListResult(false, message = "MCP 连接异常：${sanitizeError(e, bearerToken)}")
        }
    }

    /**
     * Executes a single MCP tool via JSON-RPC 2.0 `tools/call`.
     */
    suspend fun mcpCallTool(
        endpointUrl: String,
        toolName: String,
        argumentsJson: String = "{}",
        bearerToken: String = "",
        client: OkHttpClient = defaultHttp,
    ): McpCallResult = withContext(Dispatchers.IO) {
        val cleanUrl = endpointUrl.trim()
        val cleanTool = toolName.trim()
        if (cleanUrl.isEmpty() || cleanTool.isEmpty()) {
            return@withContext McpCallResult(false, "MCP 地址或工具名称为空")
        }
        if (!isValidHttpUrl(cleanUrl)) {
            return@withContext McpCallResult(false, "MCP 地址需为有效的 http:// 或 https:// 地址")
        }
        try {
            val parsedArgs = runCatching {
                json.parseToJsonElement(argumentsJson.ifBlank { "{}" }).jsonObject
            }.getOrDefault(buildJsonObject {})
            val body = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", "call-" + UUID.randomUUID().toString().take(8))
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", cleanTool)
                        put("arguments", parsedArgs)
                    },
                )
            }.toString()
            // MCP 2025-03-26 Streamable HTTP: reuse cached Mcp-Session-Id when present (1 RTT fast path for
            // stateless servers; stateful servers returning 400/404 or session/initialize error auto-handshake once).
            var sessionId = mcpSessionIds[cleanUrl]

            suspend fun invokeCall(sid: String?): Pair<Int, McpCallResult> {
                val req = buildRpcRequest(cleanUrl, body, bearerToken, sid)
                return executeCancellable(client, req).use { resp ->
                    rememberSessionId(cleanUrl, resp)
                    val raw = readBoundedUtf8(resp.body)
                    if (!resp.isSuccessful) {
                        return@use resp.code to McpCallResult(false, "MCP 调用失败 HTTP ${resp.code}：${raw.take(160)}")
                    }
                    val root = parseJsonRpcObject(raw)
                        ?: return@use resp.code to McpCallResult(true, raw.take(2_400))
                    root["error"]?.let { err ->
                        return@use resp.code to McpCallResult(false, "MCP 工具报错：${err.toString().take(240)}")
                    }
                    val resultObj = runCatching { root["result"]?.jsonObject }.getOrNull()
                    val isToolError = resultObj?.get("isError")?.jsonPrimitive?.booleanOrNull == true
                    val contentText = runCatching {
                        resultObj?.get("content")?.jsonArray?.mapNotNull { el ->
                            runCatching { el.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                        }?.joinToString("\n")?.trim()
                    }.getOrNull().orEmpty()
                    val finalOut = contentText.ifBlank { resultObj?.toString() ?: raw }.take(3_200)
                    resp.code to McpCallResult(!isToolError, finalOut)
                }
            }

            val (statusCode, firstRes) = invokeCall(sessionId)
            val needsSessionHandshake = !firstRes.ok && (
                statusCode == 400 || statusCode == 404 ||
                    firstRes.output.contains("session", ignoreCase = true) ||
                    firstRes.output.contains("initialize", ignoreCase = true)
                )
            if (needsSessionHandshake) {
                mcpSessionIds.remove(cleanUrl)
                val freshSid = performMcpInitialize(cleanUrl, bearerToken, client)
                if (!freshSid.isNullOrBlank() && freshSid != sessionId) {
                    sessionId = freshSid
                    return@withContext invokeCall(sessionId).second
                }
            }
            firstRes
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            McpCallResult(false, "MCP 调用异常：${sanitizeError(e, bearerToken)}")
        }
    }

    /**
     * Discovers a remote Google A2A v1.0 Peer Agent by fetching `/.well-known/agent-card.json`
     * (falling back to `/.well-known/agent.json` for older A2A draft servers).
     */
    suspend fun a2aDiscoverAgent(
        baseUrl: String,
        bearerToken: String = "",
        client: OkHttpClient = defaultHttp,
    ): A2aDiscoverResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (!isValidHttpUrl(cleanBase)) {
            return@withContext A2aDiscoverResult(false, message = "A2A Agent 地址需为有效的 http:// 或 https:// 地址")
        }
        val candidates = if (cleanBase.endsWith(".json")) {
            listOf(cleanBase)
        } else {
            listOf("$cleanBase/.well-known/agent-card.json", "$cleanBase/.well-known/agent.json")
        }
        var lastError = "未找到 AgentCard"
        for (url in candidates) {
            val attempt = try {
                val rb = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                if (bearerToken.isNotBlank()) rb.header("Authorization", "Bearer ${bearerToken.trim()}")
                executeCancellable(client, rb.build()).use { resp ->
                    val raw = readBoundedUtf8(resp.body)
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code} ($url)"
                        return@use null
                    }
                    val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    if (obj == null) {
                        lastError = "AgentCard JSON 解析失败"
                        return@use null
                    }
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "A2A Agent" }
                    val desc = obj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val candidateRpc = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val rpcUrl = if (isValidHttpUrl(candidateRpc)) candidateRpc else cleanBase
                    val skills = runCatching { obj["skills"]?.jsonArray }.getOrNull()?.mapNotNull { el ->
                        runCatching {
                            val sObj = el.jsonObject
                            val sName = sObj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            val sId = sObj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            sName.ifBlank { sId }.takeIf { it.isNotEmpty() }
                        }.getOrNull()
                    }.orEmpty()
                    A2aDiscoverResult(
                        ok = true,
                        name = name,
                        description = desc.take(180),
                        rpcUrl = rpcUrl,
                        skills = skills.take(16),
                        rawJson = raw.take(4_000),
                        message = "已发现 A2A Agent「$name」· ${skills.size} 项能力",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                lastError = sanitizeError(e, bearerToken)
                null
            }
            if (attempt != null) return@withContext attempt
        }
        A2aDiscoverResult(false, message = "A2A AgentCard 探测失败：$lastError")
    }

    /**
     * Delegates a task to a Google A2A v1.0 Peer Agent via JSON-RPC 2.0 `tasks/send`.
     */
    suspend fun a2aSendTask(
        rpcUrl: String,
        prompt: String,
        bearerToken: String = "",
        taskId: String = "sol-" + UUID.randomUUID().toString().take(10),
        client: OkHttpClient = defaultHttp,
    ): A2aTaskResult = withContext(Dispatchers.IO) {
        val cleanUrl = rpcUrl.trim()
        if (cleanUrl.isEmpty() || prompt.isBlank()) {
            return@withContext A2aTaskResult(false, output = "A2A 地址或任务指令为空")
        }
        if (!isValidHttpUrl(cleanUrl)) {
            return@withContext A2aTaskResult(false, output = "A2A 地址需为有效的 http:// 或 https:// 地址")
        }
        try {
            val body = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", taskId)
                put("method", "tasks/send")
                put(
                    "params",
                    buildJsonObject {
                        put("id", taskId)
                        put(
                            "message",
                            buildJsonObject {
                                put("role", "user")
                                put(
                                    "parts",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("type", "text")
                                                put("text", prompt.trim())
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            }.toString()
            val req = buildRpcRequest(cleanUrl, body, bearerToken, null)
            executeCancellable(client, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext A2aTaskResult(false, taskId = taskId, output = "A2A 任务请求失败 HTTP ${resp.code}：${raw.take(160)}")
                }
                val root = parseJsonRpcObject(raw)
                    ?: return@withContext A2aTaskResult(true, taskId = taskId, state = "completed", output = raw.take(2_400))
                root["error"]?.let { err ->
                    return@withContext A2aTaskResult(false, taskId = taskId, state = "failed", output = "A2A 错误：${err.toString().take(240)}")
                }
                val res = runCatching { root["result"]?.jsonObject }.getOrNull()
                val statusObj = runCatching { res?.get("status")?.jsonObject }.getOrNull()
                val state = statusObj?.get("state")?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "completed" }
                val texts = mutableListOf<String>()
                // Extract status.message.parts[].text
                runCatching { statusObj?.get("message")?.jsonObject?.get("parts")?.jsonArray }.getOrNull()?.forEach { p ->
                    runCatching { p.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let(texts::add)
                }
                // Extract artifacts[].parts[].text
                runCatching { res?.get("artifacts")?.jsonArray }.getOrNull()?.forEach { art ->
                    runCatching { art.jsonObject["parts"]?.jsonArray }.getOrNull()?.forEach { p ->
                        runCatching { p.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                            ?.takeIf { it.isNotBlank() }?.let(texts::add)
                    }
                }
                val output = texts.distinct().joinToString("\n").ifBlank { res?.toString() ?: raw }.take(3_200)
                val failedState = state.trim().lowercase() in setOf("failed", "rejected", "canceled", "cancelled", "error")
                A2aTaskResult(ok = !failedState, taskId = taskId, state = state, output = output)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            A2aTaskResult(false, taskId = taskId, state = "error", output = "A2A 委托异常：${sanitizeError(e, bearerToken)}")
        }
    }

    /**
     * Generates Sol Next's own standard **Google A2A v1.0 AgentCard JSON** (`/.well-known/agent-card.json`)
     * so external desktop/cloud agents (MCP, A2A, LangGraph, CrewAI) can discover Sol Next's skills.
     */
    fun buildSolNextAgentCardJson(
        versionName: String = SolProductIdentity.versionName,
        deviceLabel: String = "Android Device",
        connectedMcpCount: Int = 0,
        wechatReady: Boolean = false,
        feishuReady: Boolean = false,
    ): String {
        val card = buildJsonObject {
            put("protocolVersion", "1.0.0")
            put("name", "Sol Next Mobile OS Agent")
            put("description", "Autonomous Android OS Agent with Background Virtual Display, AI Phone Calls, Multi-Agent Swarm, Deep Research, World Model, Titans Memory, GraphRAG, and WeChat/Feishu Bridges ($deviceLabel).")
            put("version", versionName)
            put("url", "https://solnext.app/")
            put(
                "capabilities",
                buildJsonObject {
                    put("streaming", true)
                    put("pushNotifications", true)
                    put("stateTransitionHistory", true)
                    put("mcpClient", true)
                    put("multiAgentSwarm", true)
                    put("webDeepResearch", true)
                    put("testTimeTreeSearch", true)
                    put("worldModelSimulator", true)
                    put("graphRagKnowledgeGraph", true)
                    put("titansSurpriseMemory", true)
                },
            )
            put(
                "skills",
                buildJsonArray {
                    add(skillObj("android_gui_automation", "Android 后台虚拟屏全自动操作", "无步数限制跨 App 执行购物比价、账单核对、表单填写与深度调研"))
                    add(skillObj("ai_phone_call", "全双工 AI 代打电话与代接来电", "自动拨打订座、查快递、联系客服并生成通话纪要"))
                    add(skillObj("teach_and_repeat", "System-0 示范技能编译复现", "一键录制并参数化复现多步手机工作流"))
                    add(skillObj("report_archive_crud", "多轮任务报告永久档案管理", "支持全文检索、跨轮汇总、AI 改写与 MD/TXT/HTML 导出"))
                    if (wechatReady) add(skillObj("wechat_ilink_bridge", "微信扫码双向收发桥接", "直接推送报告并接收微信远程任务指令"))
                    if (feishuReady) add(skillObj("feishu_bot_bridge", "飞书扫码双向工作流桥接", "自动将报告与待办同步至飞书群聊与多维表格"))
                    if (connectedMcpCount > 0) add(skillObj("mcp_tool_relay", "已挂载 $connectedMcpCount 个外部 MCP 工具源", "桥接本地与云端 MCP Streamable HTTP 工具生态"))
                },
            )
        }
        return json.encodeToString(JsonObject.serializer(), card)
    }

    private fun skillObj(id: String, name: String, desc: String): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("description", desc)
    }

    private fun buildRpcRequest(url: String, jsonBody: String, bearerToken: String, sessionId: String?): Request {
        val rb = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_MEDIA))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
        if (bearerToken.isNotBlank()) rb.header("Authorization", "Bearer ${bearerToken.trim()}")
        if (!sessionId.isNullOrBlank()) rb.header("Mcp-Session-Id", sessionId)
        return rb.build()
    }

    private fun isValidHttpUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "http" || parsed.scheme == "https"
    }

    private fun sanitizeError(e: Throwable, secret: String): String {
        val raw = (e.message ?: e::class.java.simpleName).take(160)
        val tok = secret.trim()
        return if (tok.length >= 4) raw.replace(tok, "[REDACTED]") else raw
    }

    private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int = MAX_RESPONSE_BYTES): String {
        if (body == null) return ""
        val source = body.source()
        source.request(maxBytes.toLong() + 1L)
        val buf = source.buffer
        val takeLen = minOf(buf.size, maxBytes.toLong())
        return buf.clone().readUtf8(takeLen)
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response)
                        } else {
                            response.close()
                        }
                    }
                },
            )
        }

    /** Parses either standard JSON or Streamable HTTP SSE (`data: {...}`) JSON-RPC payloads. */
    internal fun parseJsonRpcObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            return runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        }
        // SSE format: take the last valid JSON `data:` frame
        val lines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.startsWith("{") }
            .toList()
        for (candidate in lines.asReversed()) {
            val parsed = runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }
}
