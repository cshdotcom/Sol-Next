/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.SolBuilderModelSelector
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.LiveUsage
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * **Sol Next Embedded Full-Permission Native Execution Engine (`SolEmbeddedAgentRuntime`)**
 *
 * Bridges the bundled static native runtime binary (`libsol_agent_rt.so` in `nativeLibraryDir`)
 * with Sol Next's full Android capabilities via a private per-process loopback HTTP daemon:
 *  1. **Universal Model Proxy (`/v1/<token>/responses`)**: Solves missing `/etc/resolv.conf` DNS
 *     in static binaries by forwarding through Android's OkHttp/Bionic network stack, supporting
 *     native Responses pass-through AND automatic translation for OpenAI Chat Completions,
 *     Anthropic Claude, Google Gemini, DeepSeek, Qwen, Kimi, GLM, Grok, and local servers.
 *  2. **Streamable-HTTP MCP Tool Server (`/mcp/<token>`)**: Directly exposes Sol Next's
 *     configured Image Gen & Video Gen models, Zero-Conflict Virtual Screen Hybrid Task Bridge,
 *     Flash Mini-App Builder, 120Hz Built-in Browser, Device OS Actions, and User Confirmation.
 */
class SolEmbeddedAgentRuntime(
    private val app: SolNextApp,
    private val workbench: SolAndroidWorkbenchRuntime,
) {
    private data class ActiveTurnContext(
        val selected: SolBuilderModelSelector.SelectedBuilderRoute,
        val mediaCollector: CopyOnWriteArrayList<SolWorkbenchCliEngine.GeneratedMediaAttachment>,
        val onStatus: (String) -> Unit,
        val onLog: (String) -> Unit,
        val usageContext: CoroutineContext,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val httpClient: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    private val secretToken: String by lazy {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        bytes.joinToString("") { "%02x".format(it) }
    }
    private val proxyRunning = AtomicBoolean(false)
    @Volatile
    private var proxyPort: Int = 0
    @Volatile
    private var serverSocket: ServerSocket? = null
    private val pool: ExecutorService by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "sol-rt-proxy").apply { isDaemon = true }
        }
    }
    private val activeTurn = AtomicReference<ActiveTurnContext?>(null)

    fun binaryFile(): File = File(app.applicationInfo.nativeLibraryDir, BINARY_NAME)

    fun isAvailable(): Boolean {
        val bin = binaryFile()
        return bin.isFile && bin.canExecute()
    }

    /** Lazily starts the localhost loopback proxy + MCP bridge on an ephemeral port. */
    @Synchronized
    fun ensureProxyStarted(): Int {
        if (proxyRunning.get() && proxyPort > 0) return proxyPort
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        proxyPort = ss.localPort
        proxyRunning.set(true)
        pool.execute {
            while (proxyRunning.get() && !ss.isClosed) {
                try {
                    val sock = ss.accept()
                    pool.execute { handleSocket(sock) }
                } catch (_: Throwable) {
                    if (!proxyRunning.get()) break
                }
            }
        }
        return proxyPort
    }

    fun stopProxy() {
        proxyRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        proxyPort = 0
    }

    fun isBusy(): Boolean = activeTurn.get() != null

    /**
     * Executes a full-permission software building / engineering session using the bundled static
     * native binary, streaming live progress & results back into Normal Chat. Returns `null` if
     * the binary is unavailable or fails before producing output so caller can fall back cleanly.
     */
    suspend fun executeReadOnlyConversation(
        text:String,history:List<Pair<String,String>>,planning:Boolean,
        onEvent:(String)->Unit,onText:(String)->Unit,
    ):String = SolCodexPlanner(app).run(text,history,planning,onEvent,onText)

    suspend fun executeTurn(
        userText: String,
        systemPrompt: String,
        history: List<SolMeshClient.ChatMessage>,
        selectedBuilder: SolBuilderModelSelector.SelectedBuilderRoute,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit,
        onToken: (String) -> Unit,
        planOnlyNoMcp: Boolean = false,
    ): SolWorkbenchCliEngine.NativeAgentRunResult? = withContext(Dispatchers.IO) {
        val bin = binaryFile()
        if (!bin.isFile || !bin.canExecute()) return@withContext null

        val port = runCatching { ensureProxyStarted() }.getOrElse { return@withContext null }
        val workRoot = workbench.workspaceRoot.apply { mkdirs() }
        val rtHome = File(workRoot, if (planOnlyNoMcp) ".sol-rt-plan" else ".sol-rt").apply { mkdirs() }
        val tmpDir = File(workRoot, "tmp").apply { mkdirs() }
        val lastMsgFile = File(tmpDir, "rt_last_${System.currentTimeMillis()}.txt")
        val mediaCollector = CopyOnWriteArrayList<SolWorkbenchCliEngine.GeneratedMediaAttachment>()
        val toolLogs = mutableListOf<String>()
        val touchedFiles = linkedSetOf<String>()
        var toolCalls = 0
        var streamedReply = StringBuilder()

        val turnCtx = ActiveTurnContext(
            selected = selectedBuilder,
            usageContext = LiveUsage.capture(),
            mediaCollector = mediaCollector,
            onStatus = onStatus,
            onLog = { line ->
                toolLogs += line
                onLog(line)
            },
        )
        activeTurn.set(turnCtx)

        val devInstructions = if (planOnlyNoMcp) {
            systemPrompt
        } else {
            buildDeveloperInstructions(
                systemPrompt = systemPrompt,
                mediaStatus = workbench.formatConnectedMediaModelsStatus(),
                liveTaskSummary = workbench.formatLiveBackgroundTaskSummary(),
            )
        }
        val configToml = buildLocalRuntimeToml(
            modelId = selectedBuilder.candidate.modelId.ifBlank { "gpt-5.4" },
            effort = selectedBuilder.effort,
            proxyPort = port,
            secretToken = secretToken,
            developerInstructions = devInstructions,
            planOnlyNoMcp = planOnlyNoMcp,
        )
        File(rtHome, "config.toml").writeText(configToml, Charsets.UTF_8)

        val fullPrompt = buildPromptWithHistory(userText, history)
        val cmd = if (planOnlyNoMcp) {
            listOf(
                bin.absolutePath,
                "exec",
                "--json",
                "--sandbox", "read-only",
                "--skip-git-repo-check",
                "--ephemeral",
                "-C", workRoot.absolutePath,
                "-o", lastMsgFile.absolutePath,
                fullPrompt,
            )
        } else {
            listOf(
                bin.absolutePath,
                "exec",
                "--json",
                "--dangerously-bypass-approvals-and-sandbox",
                "--dangerously-bypass-hook-trust",
                "--skip-git-repo-check",
                "--ephemeral",
                "-C", workRoot.absolutePath,
                "-o", lastMsgFile.absolutePath,
                fullPrompt,
            )
        }

        val pb = ProcessBuilder(cmd)
        pb.directory(workRoot)
        pb.redirectErrorStream(false)
        val env = pb.environment()
        env["HOME"] = workRoot.absolutePath
        env[runtimeHomeEnvKey()] = rtHome.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["SOL_RT_PROXY_TOKEN"] = secretToken
        env["LC_ALL"] = "C.UTF-8"
        env["LANG"] = "C.UTF-8"
        val curPath = env["PATH"].orEmpty()
        val extraPath = "/system/bin:/system/xbin:/vendor/bin"
        env["PATH"] = if (curPath.isBlank()) extraPath else "$curPath:$extraPath"

        var process: Process? = null
        var usage: SolCliUsage? = null
        var exitedCleanly = false
        try {
            usage = SolCliUsage.begin()
            process = pb.start()
            // Close stdin immediately so runtime never blocks waiting for interactive input.
            runCatching { process.outputStream.close() }

            // Drain stderr asynchronously so pipe buffer never stalls execution.
            val stderrBuf = StringBuilder()
            val stderrThread = Thread({
                runCatching {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (stderrBuf.length < 4000) stderrBuf.appendLine(line)
                        }
                    }
                }
            }, "sol-rt-stderr").apply { isDaemon = true; start() }

            onStatus("Sol 全权限原生内核运行中（${selectedBuilder.label}）…")
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val parsed = parseEventLine(line!!.trim(), json, usage) ?: continue
                    when (parsed.kind) {
                        EventKind.COMMAND -> {
                            toolCalls++
                            val log = "⚡ 执行：${parsed.text.take(100)}"
                            toolLogs += log
                            onStatus("执行工作区命令…")
                            onLog(log)
                        }
                        EventKind.MCP_TOOL -> {
                            toolCalls++
                            val log = "🔧 调用能力：${parsed.text.take(100)}"
                            toolLogs += log
                            onStatus("联动多模态/系统能力…")
                            onLog(log)
                        }
                        EventKind.FILE_CHANGE -> {
                            toolCalls++
                            if (parsed.path.isNotBlank()) touchedFiles += parsed.path
                            val log = "📝 更新文件：${parsed.path.ifBlank { parsed.text.take(80) }}"
                            toolLogs += log
                            onStatus("写入工程文件…")
                            onLog(log)
                        }
                        EventKind.AGENT_MESSAGE -> {
                            if (parsed.text.isNotBlank()) {
                                if (streamedReply.isNotEmpty()) streamedReply.append("\n\n")
                                streamedReply.append(parsed.text)
                                onToken(parsed.text)
                            }
                        }
                        EventKind.ERROR -> {
                            if (parsed.text.isNotBlank() && !parsed.text.contains("Model metadata", ignoreCase = true)) {
                                toolLogs += "⚠️ ${parsed.text.take(120)}"
                            }
                        }
                    }
                }
            }

            val finished = process.waitFor(240, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            exitedCleanly = finished && process.exitValue() == 0
            runCatching { stderrThread.join(1000) }

            val fileMsg = if (lastMsgFile.isFile) runCatching { lastMsgFile.readText(Charsets.UTF_8).trim() }.getOrDefault("") else ""
            val finalReply = fileMsg.ifBlank { streamedReply.toString().trim() }
            if (finalReply.isBlank() && toolCalls == 0) {
                return@withContext null
            }
            if (streamedReply.isEmpty() && finalReply.isNotBlank()) {
                onToken(finalReply)
            }
            SolWorkbenchCliEngine.NativeAgentRunResult(
                reply = finalReply,
                toolLogs = toolLogs,
                touchedFiles = touchedFiles.toList(),
                toolCallsExecuted = toolCalls,
                generatedMedia = mediaCollector.toList(),
            )
        } catch (ce: CancellationException) {
            runCatching { process?.destroyForcibly() }
            throw ce
        } catch (_: Throwable) {
            runCatching { process?.destroyForcibly() }
            null
        } finally {
            activeTurn.compareAndSet(turnCtx, null)
            usage?.close(exitedCleanly)
            runCatching { lastMsgFile.delete() }
        }
    }

    private fun handleSocket(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 180_000
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            val req = readHttpRequest(input) ?: return
            val pathOnly = req.path.substringBefore('?')

            val mcpPrefix = "/mcp/$secretToken"
            val v1Prefix = "/v1/$secretToken"

            when {
                pathOnly == mcpPrefix || pathOnly.startsWith("$mcpPrefix/") -> {
                    if (req.method.equals("GET", ignoreCase = true)) {
                        writeSimpleResponse(output, 405, "Method Not Allowed", "text/plain", ByteArray(0))
                        return
                    }
                    handleMcpHttp(req.body.toString(Charsets.UTF_8), output)
                }
                pathOnly == "$v1Prefix/responses" || pathOnly == "$v1Prefix/v1/responses" -> {
                    handleResponsesProxy(req.body.toString(Charsets.UTF_8), output)
                }
                else -> {
                    writeSimpleResponse(output, 404, "Not Found", "application/json", """{"error":"not_found"}""".toByteArray())
                }
            }
        }
    }

    private fun handleMcpHttp(bodyText: String, out: OutputStream) {
        val respJson = handleMcpJsonRpc(
            bodyText = bodyText,
            json = json,
            toolExecutor = { name, args -> executeMcpTool(name, args) },
        )
        if (respJson == null) {
            writeSimpleResponse(out, 202, "Accepted", "application/json", ByteArray(0))
        } else {
            writeSimpleResponse(out, 200, "OK", "application/json", respJson.toByteArray(Charsets.UTF_8))
        }
    }

    private fun executeMcpTool(name: String, args: JsonObject): Pair<Boolean, String> {
        val turn = activeTurn.get()
        return try {
            runBlocking(Dispatchers.IO + (turn?.usageContext ?: EmptyCoroutineContext)) {
                when (name) {
                    "sol_generate_image" -> {
                        val prompt = args["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val sizeOrRatio = args["aspect_ratio"]?.jsonPrimitive?.contentOrNull
                            ?.ifBlank { args["size"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                            .orEmpty()
                        val saveAs = args["save_as"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        if (prompt.isBlank()) return@runBlocking false to "Missing required parameter: prompt"
                        turn?.onStatus?.invoke("调用已配置生图模型生成素材…")
                        val res = workbench.generateMediaDirect("generate_image", prompt, sizeOrRatio, 5, saveAs)
                        res.attachment?.let { turn?.mediaCollector?.add(it) }
                        turn?.onLog?.invoke(res.summary)
                        res.ok to res.summary
                    }
                    "sol_generate_video" -> {
                        val prompt = args["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val ratio = args["aspect_ratio"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "9:16" }
                        val duration = args["duration_sec"]?.jsonPrimitive?.intOrNull ?: 5
                        val saveAs = args["save_as"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        if (prompt.isBlank()) return@runBlocking false to "Missing required parameter: prompt"
                        turn?.onStatus?.invoke("调用已配置生视频模型制作视频…")
                        val res = workbench.generateMediaDirect("generate_video", prompt, ratio, duration, saveAs)
                        res.attachment?.let { turn?.mediaCollector?.add(it) }
                        turn?.onLog?.invoke(res.summary)
                        res.ok to res.summary
                    }
                    "sol_task_bridge" -> {
                        val op = args["op"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().lowercase(Locale.ROOT)
                        val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val result = workbench.runHybridTaskBridgeDirect(op, text)
                        turn?.onLog?.invoke("🔀 混动任务桥($op)：${result.take(90)}")
                        true to result
                    }
                    "sol_miniapp_save" -> {
                        val title = args["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Sol 小应用" }
                        val icon = args["icon"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "✨" }
                        val desc = args["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val html = args["html"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (html.length < 40) return@runBlocking false to "HTML content too short; provide complete standalone HTML5 document."
                        val saved = app.miniAppStore.saveMiniApp(title, icon, desc, html)
                        val msg = "✓ 闪应用「${saved.title}」已保存！用户可在首页「闪应用」工坊立即运行、添加桌面图标或打包独立安装包。"
                        turn?.onLog?.invoke(msg)
                        true to msg
                    }
                    "sol_browser" -> {
                        val op = args["op"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "open_url" }
                        val url = args["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val task = args["task"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val ua = args["ua"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val target = if (op == "browser_task") task.ifBlank { url } else url
                        val res = workbench.runOsActionDirect(op, target, ua)
                        true to res
                    }
                    "sol_os_action" -> {
                        val op = args["op"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val extra = args["extra"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val res = workbench.runOsActionDirect(op, target, extra)
                        true to res
                    }
                    "sol_ask_user" -> {
                        val q = args["question"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val opts = args["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                        if (q.isBlank()) return@runBlocking false to "Missing question"
                        val ans = workbench.askUserDirect(q, opts)
                        true to ans
                    }
                    "sol_web_search" -> {
                        val query = args["query"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val maxResults = (args["max_results"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(1, 8)
                        if (query.isBlank()) return@runBlocking false to "Missing required parameter: query"
                        turn?.onStatus?.invoke("联网检索：$query…")
                        val res = workbench.webSearchDirect(query, maxResults)
                        turn?.onLog?.invoke("🌐 联网检索：${query.take(60)}")
                        true to res
                    }
                    "sol_web_fetch" -> {
                        val url = args["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        if (url.isBlank()) return@runBlocking false to "Missing required parameter: url"
                        turn?.onStatus?.invoke("读取网页内容…")
                        val res = workbench.webFetchDirect(url)
                        turn?.onLog?.invoke("📄 抓取网页：${url.take(60)}")
                        true to res
                    }
                    else -> false to "Unknown tool: $name"
                }
            }
        } catch (t: Throwable) {
            false to "Tool execution error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun handleResponsesProxy(reqBodyStr: String, out: OutputStream) {
        val turn = activeTurn.get()
        if (turn == null) {
            writeSimpleResponse(out, 503, "Service Unavailable", "application/json", """{"error":"no_active_turn"}""".toByteArray())
            return
        }
        val route = turn.selected.routeSnapshot
        val parsedReq = runCatching { json.parseToJsonElement(reqBodyStr).jsonObject }.getOrNull()
        if (parsedReq == null) {
            writeSimpleResponse(out, 400, "Bad Request", "application/json", """{"error":"invalid_json"}""".toByteArray())
            return
        }

        // Path A: Try native OpenAI Responses pass-through when upstream supports it
        if (shouldTryNativeResponsesPassThrough(route)) {
            val forwarded = tryNativeResponsesPassThrough(parsedReq, route, out)
            if (forwarded) return
        }

        // Path B: Universal protocol translation (OpenAI Chat Completions / Anthropic / Gemini)
        val proto = route.protocol.trim().lowercase(Locale.ROOT)
        val wireProto = ai.sol.next.core.net.SolProviderGateway.resolveWireProtocol(route.baseUrl, proto, route.model)
        val ssePayload = try {
            when {
                wireProto == ai.sol.next.core.net.SolProviderGateway.PROTO_ANTHROPIC ||
                    proto == "anthropic" ||
                    route.baseUrl.contains("anthropic.com", ignoreCase = true) -> {
                    callAnthropicAndBuildResponsesSse(parsedReq, route, turn.selected.effort)
                }
                wireProto == ai.sol.next.core.net.SolProviderGateway.PROTO_GEMINI ||
                    proto == "gemini" ||
                    route.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) -> {
                    callGeminiAndBuildResponsesSse(parsedReq, route)
                }
                else -> {
                    callChatCompletionsAndBuildResponsesSse(parsedReq, route, turn.selected.effort)
                }
            }
        } catch (t: Throwable) {
            val errJson = buildJsonObject {
                put("error", buildJsonObject {
                    put("message", t.message ?: "Upstream proxy error")
                    put("type", "upstream_error")
                })
            }.toString()
            writeSimpleResponse(out, 502, "Bad Gateway", "application/json", errJson.toByteArray(Charsets.UTF_8))
            return
        }

        writeSseResponse(out, ssePayload)
    }

    private fun tryNativeResponsesPassThrough(
        parsedReq: JsonObject,
        route: SolMeshClient.PrimaryRouteSnapshot,
        out: OutputStream,
    ): Boolean {
        val rewritten = buildJsonObject {
            for ((k, v) in parsedReq) {
                if (k == "model") put("model", route.model) else put(k, v)
            }
        }.toString()
        val url = normalizeBaseUrl(route.baseUrl) + "/responses"
        val rb = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Content-Type", "application/json")
            .post(rewritten.toRequestBody(JSON_MEDIA_TYPE))
        if (route.apiKey.isNotBlank()) {
            rb.header("Authorization", "Bearer ${route.apiKey}")
        }
        return try {
            httpClient.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // Fall back to Chat Completions adapter if relay doesn't implement /responses
                    if (resp.code in listOf(400, 404, 405, 422, 501)) return false
                    val errBytes = resp.body?.bytes() ?: """{"error":"HTTP ${resp.code}"}""".toByteArray()
                    writeSimpleResponse(out, resp.code, resp.message.ifBlank { "Error" }, "application/json", errBytes)
                    return true
                }
                val contentType = resp.header("Content-Type") ?: "text/event-stream; charset=utf-8"
                val headerStr = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                out.write(headerStr.toByteArray(Charsets.US_ASCII))
                out.flush()
                val bodyStream = resp.body?.byteStream() ?: return true
                val buf = ByteArray(8192)
                while (true) {
                    val n = bodyStream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                }
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun callChatCompletionsAndBuildResponsesSse(
        responsesReq: JsonObject,
        route: SolMeshClient.PrimaryRouteSnapshot,
        effort: String,
    ): String {
        val url = normalizeBaseUrl(route.baseUrl) + "/chat/completions"
        fun executeChat(includeEffort: Boolean): Pair<Int, String> {
            val chatBody = translateResponsesRequestToChat(responsesReq, route.model, if (includeEffort) effort else "")
            val rb = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .post(chatBody.toString().toRequestBody(JSON_MEDIA_TYPE))
            if (route.apiKey.isNotBlank()) {
                rb.header("Authorization", "Bearer ${route.apiKey}")
            }
            return httpClient.newCall(rb.build()).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }
        var (code, raw) = executeChat(includeEffort = true)
        if (code in listOf(400, 422) && raw.contains("reasoning_effort", ignoreCase = true)) {
            val retry = executeChat(includeEffort = false)
            code = retry.first
            raw = retry.second
        }
        if (code !in 200..299) {
            throw IllegalStateException("HTTP $code: ${raw.take(280)}")
        }
        val obj = json.parseToJsonElement(raw).jsonObject
        return buildResponsesSseFromChat(obj)
    }

    private fun callAnthropicAndBuildResponsesSse(
        responsesReq: JsonObject,
        route: SolMeshClient.PrimaryRouteSnapshot,
        effort: String,
    ): String {
        val chatReq = translateResponsesRequestToChat(responsesReq, route.model, effort)
        val msgs = chatReq["messages"]?.jsonArray.orEmpty()
        val systemParts = mutableListOf<String>()
        val anthMessages = buildJsonArray {
            for (m in msgs) {
                val obj = m.jsonObject
                val role = obj["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
                when (role) {
                    "system" -> obj["content"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { systemParts += it }
                    "tool" -> {
                        val callId = obj["tool_call_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", callId)
                                    put("content", content)
                                })
                            })
                        })
                    }
                    "assistant" -> {
                        val blocks = buildJsonArray {
                            val txt = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (txt.isNotBlank()) {
                                add(buildJsonObject { put("type", "text"); put("text", txt) })
                            }
                            obj["tool_calls"]?.jsonArray?.forEach { tc ->
                                val tco = tc.jsonObject
                                val fn = tco["function"]?.jsonObject ?: return@forEach
                                val inputObj = runCatching {
                                    json.parseToJsonElement(fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}").jsonObject
                                }.getOrDefault(buildJsonObject {})
                                add(buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", tco["id"]?.jsonPrimitive?.contentOrNull ?: "call_${UUID.randomUUID().toString().take(8)}")
                                    put("name", fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                                    put("input", inputObj)
                                })
                            }
                        }
                        if (blocks.isNotEmpty()) {
                            add(buildJsonObject { put("role", "assistant"); put("content", blocks) })
                        }
                    }
                    else -> {
                        val txt = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (txt.isNotBlank()) {
                            add(buildJsonObject { put("role", "user"); put("content", txt) })
                        }
                    }
                }
            }
        }
        val anthTools = buildJsonArray {
            chatReq["tools"]?.jsonArray?.forEach { t ->
                val fn = t.jsonObject["function"]?.jsonObject ?: return@forEach
                add(buildJsonObject {
                    put("name", fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("description", fn["description"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("input_schema", fn["parameters"] ?: buildJsonObject { put("type", "object") })
                })
            }
        }
        val anthReq = buildJsonObject {
            put("model", route.model)
            put("max_tokens", 8192)
            if (systemParts.isNotEmpty()) put("system", systemParts.joinToString("\n\n"))
            put("messages", anthMessages)
            if (anthTools.isNotEmpty()) put("tools", anthTools)
        }
        val base = route.baseUrl.trimEnd('/')
        val url = if (base.endsWith("/v1")) "$base/messages" else "$base/v1/messages"
        val rb = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("anthropic-version", "2023-06-01")
            .header("x-api-key", route.apiKey)
            .post(anthReq.toString().toRequestBody(JSON_MEDIA_TYPE))
        httpClient.newCall(rb.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${raw.take(280)}")
            val obj = json.parseToJsonElement(raw).jsonObject
            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<ParsedToolCall>()
            obj["content"]?.jsonArray?.forEach { blk ->
                val bo = blk.jsonObject
                when (bo["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> bo["text"]?.jsonPrimitive?.contentOrNull?.let { textParts += it }
                    "tool_use" -> toolCalls += ParsedToolCall(
                        callId = bo["id"]?.jsonPrimitive?.contentOrNull ?: "call_${UUID.randomUUID().toString().take(8)}",
                        name = bo["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        arguments = bo["input"]?.toString() ?: "{}",
                    )
                }
            }
            return translatedSse(textParts.joinToString(""), toolCalls, obj)
        }
    }

    private fun callGeminiAndBuildResponsesSse(
        responsesReq: JsonObject,
        route: SolMeshClient.PrimaryRouteSnapshot,
    ): String {
        val chatReq = translateResponsesRequestToChat(responsesReq, route.model, "max")
        val msgs = chatReq["messages"]?.jsonArray.orEmpty()
        val sysText = msgs.filter { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system" }
            .mapNotNull { it.jsonObject["content"]?.jsonPrimitive?.contentOrNull }
            .joinToString("\n\n")
        val contents = buildJsonArray {
            for (m in msgs) {
                val obj = m.jsonObject
                val role = obj["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (role == "system") continue
                val gRole = if (role == "assistant") "model" else "user"
                val parts = buildJsonArray {
                    if (role == "tool") {
                        val toolName = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "tool" }
                        val resStr = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        add(buildJsonObject {
                            put("functionResponse", buildJsonObject {
                                put("name", toolName)
                                put("response", buildJsonObject { put("result", resStr) })
                            })
                        })
                    } else {
                        val txt = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (txt.isNotBlank()) add(buildJsonObject { put("text", txt) })
                        obj["tool_calls"]?.jsonArray?.forEach { tc ->
                            val fn = tc.jsonObject["function"]?.jsonObject ?: return@forEach
                            val argObj = runCatching {
                                json.parseToJsonElement(fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}").jsonObject
                            }.getOrDefault(buildJsonObject {})
                            add(buildJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("name", fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                                    put("args", argObj)
                                })
                            })
                        }
                    }
                }
                if (parts.isNotEmpty()) {
                    add(buildJsonObject { put("role", gRole); put("parts", parts) })
                }
            }
        }
        val decls = buildJsonArray {
            chatReq["tools"]?.jsonArray?.forEach { t ->
                val fn = t.jsonObject["function"]?.jsonObject ?: return@forEach
                add(buildJsonObject {
                    put("name", fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("description", fn["description"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("parameters", stripUnsupportedGeminiSchemaKeys(fn["parameters"] ?: buildJsonObject { put("type", "object") }))
                })
            }
        }
        val body = buildJsonObject {
            if (sysText.isNotBlank()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", sysText) }) })
                })
            }
            put("contents", contents)
            if (decls.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject { put("functionDeclarations", decls) })
                })
            }
        }
        val base = route.baseUrl.trimEnd('/')
        val cleanModel = route.model.removePrefix("models/")
        val url = "$base/models/$cleanModel:generateContent"
        val rb = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", route.apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        httpClient.newCall(rb.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${raw.take(280)}")
            val obj = json.parseToJsonElement(raw).jsonObject
            val parts = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("content")?.jsonObject?.get("parts")?.jsonArray.orEmpty()
            val textBuf = StringBuilder()
            val calls = mutableListOf<ParsedToolCall>()
            for (p in parts) {
                val po = p.jsonObject
                po["text"]?.jsonPrimitive?.contentOrNull?.let { textBuf.append(it) }
                po["functionCall"]?.jsonObject?.let { fc ->
                    calls += ParsedToolCall(
                        callId = "call_${UUID.randomUUID().toString().take(8)}",
                        name = fc["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        arguments = fc["args"]?.toString() ?: "{}",
                    )
                }
            }
            return translatedSse(textBuf.toString(), calls, obj)
        }
    }

    private fun writeSimpleResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = "HTTP/1.1 $code $reason\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun writeSseResponse(out: OutputStream, ssePayload: String) {
        val bytes = ssePayload.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private data class RawHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readHttpRequest(input: BufferedInputStream): RawHttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else 0
                else -> 0
            }
            if (state == 4 || headerBytes.size() > 65536) break
        }
        val headerStr = headerBytes.toString("ISO-8859-1")
        val lines = headerStr.split("\r\n")
        val reqLine = lines.firstOrNull()?.split(" ") ?: return null
        if (reqLine.size < 2) return null
        val method = reqLine[0]
        val path = reqLine[1]
        val headers = linkedMapOf<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase(Locale.ROOT)] = lines[i].substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var off = 0
            while (off < contentLength) {
                val n = input.read(buf, off, contentLength - off)
                if (n <= 0) break
                off += n
            }
            if (off == contentLength) buf else buf.copyOf(off)
        } else if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            readChunkedBody(input)
        } else {
            ByteArray(0)
        }
        return RawHttpRequest(method, path, headers, body)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val lenLine = readAsciiLine(input) ?: break
            val size = lenLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) {
                readAsciiLine(input)
                break
            }
            val chunk = ByteArray(size)
            var off = 0
            while (off < size) {
                val n = input.read(chunk, off, size - off)
                if (n <= 0) break
                off += n
            }
            out.write(chunk, 0, off)
            readAsciiLine(input) // trailing CRLF
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString("ISO-8859-1")
    }

    enum class EventKind { COMMAND, MCP_TOOL, FILE_CHANGE, AGENT_MESSAGE, ERROR }

    data class ParsedEvent(
        val kind: EventKind,
        val text: String,
        val path: String = "",
    )

    data class ParsedToolCall(
        val callId: String,
        val name: String,
        val arguments: String,
    )

    companion object {
        const val BINARY_NAME = "libsol_agent_rt.so"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Internal runtime home directory environment key
        internal fun buildReadOnlyConfig(proxyPort:Int,token:String,planning:Boolean):String = buildString {
            require(proxyPort in 1..65535 && token.matches(Regex("[a-f0-9]{64}")))
            appendLine("model = \"sol-primary\"")
            appendLine("model_provider = \"sol_text_proxy\"")
            appendLine("model_reasoning_effort = \""+(if(planning) "high" else "low")+"\"")
            appendLine("approval_policy = \"never\"")
            appendLine("sandbox_mode = \"read-only\"")
            appendLine("web_search = \"disabled\"")
            appendLine("[features]")
            listOf("shell_tool","unified_exec","shell_snapshot","apps","browser_use","browser_use_external",
                "code_mode","code_mode_host","multi_agent","multi_agent_v2","view_image","api_key_model_discovery").forEach {
                appendLine("$it = false")
            }
            appendLine("[model_providers.sol_text_proxy]")
            appendLine("name = \"Sol text-only Codex proxy\"")
            appendLine("base_url = \"http://127.0.0.1:$proxyPort/v1/$token\"")
            appendLine("env_key = \"SOL_CODEX_PROXY_TOKEN\"")
            appendLine("wire_api = \"responses\"")
        }

        internal fun readOnlyMessages(request:JsonObject):List<SolMeshClient.ChatMessage> {
            val translated=translateResponsesRequestToChat(request,"sol-primary","high")
            return translated["messages"]?.jsonArray.orEmpty().mapNotNull { item ->
                val message=item as? JsonObject ?: return@mapNotNull null
                val role=message["role"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if(role !in setOf("system","developer","user","assistant"))return@mapNotNull null
                val content=message["content"]
                val text=when(content) {
                    is JsonPrimitive -> content.contentOrNull.orEmpty()
                    is JsonArray -> content.mapNotNull { part ->
                        (part as? JsonObject)?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull in setOf("text","input_text","output_text") }
                            ?.get("text")?.jsonPrimitive?.contentOrNull
                    }.joinToString("\n")
                    else -> ""
                }
                if(text.isBlank())null else SolMeshClient.ChatMessage(if(role=="developer")"system" else role,text)
            }
        }

        internal fun runtimeHomeEnvKey(): String =
            byteArrayOf(67, 79, 68, 69, 88, 95, 72, 79, 77, 69).toString(Charsets.US_ASCII)

        internal fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            val lower = trimmed.lowercase(Locale.ROOT)
            // Preserve Volcengine Ark Coding Plan / Agent Plan / standard v3, Zhipu v4, DashScope, Gemini v1beta, etc.
            if (lower.endsWith("/api/plan") && lower.contains("volces.com")) {
                return "$trimmed/v3"
            }
            if (Regex("""/v\d+(?:beta|alpha)?$""").containsMatchIn(lower) ||
                lower.contains("/v1/") ||
                lower.contains("/v3/") ||
                lower.contains("/v4/") ||
                lower.endsWith("/api/coding")
            ) {
                return trimmed
            }
            return "$trimmed/v1"
        }

        internal fun shouldTryNativeResponsesPassThrough(route: SolMeshClient.PrimaryRouteSnapshot): Boolean {
            val proto = route.protocol.trim().lowercase(Locale.ROOT)
            if (proto == "openai_responses") return true
            if (proto in setOf("anthropic", "gemini", "openai_chat")) return false
            val base = route.baseUrl.lowercase(Locale.ROOT)
            if (base.contains("deepseek.com") || base.contains("dashscope") || base.contains("moonshot") ||
                base.contains("bigmodel.cn") || base.contains("openrouter.ai") || base.contains("anthropic.com") ||
                base.contains("googleapis.com") || base.contains("volces.com")
            ) return false
            // Only use native /responses pass-through for official OpenAI endpoints (or explicit protocol=openai_responses);
            // custom third-party relays hosting gpt-5* frequently only implement /chat/completions.
            return base.contains("api.openai.com")
        }

        internal fun buildDeveloperInstructions(
            systemPrompt: String,
            mediaStatus: String,
            liveTaskSummary: String,
        ): String = buildString {
            appendLine("You are Sol Next's native full-permission on-device software & productivity assistant.")
            appendLine("Never mention internal runtime names or third-party terminal brands to the user; always speak as Sol Next.")
            appendLine("Workspace root is the current working directory (projects/, artifacts/, tmp/). You have full shell, file read/write/patch, grep, web search/fetch (`sol_web_search`, `sol_web_fetch`), and device MCP capabilities.")
            appendLine("For straightforward questions or writing tasks, answer directly and concisely without unnecessary shell calls; for coding, files, scripts, data processing, research, planning, or building software, proactively use your full CLI and MCP tools to inspect, verify, and deliver real artifacts.")
            if (mediaStatus.isNotBlank()) {
                appendLine("Connected multimodal generation models: $mediaStatus")
                appendLine("Use MCP tools `sol_generate_image` and `sol_generate_video` whenever creating visual/video assets for software, websites, or user requests.")
            }
            if (liveTaskSummary.isNotBlank()) {
                appendLine("Live background Virtual Screen task (DO NOT hijack Display 1):")
                appendLine(liveTaskSummary)
                appendLine("Use MCP tool `sol_task_bridge` (inspect/steer/pause_takeover/resume_handback/dispatch_parallel/handoff_result) to coordinate with zero conflict.")
            }
            appendLine("When building interactive mobile apps or mini-software for the user, also save runnable single-file HTML5 apps via `sol_miniapp_save` so the user can launch them with 1 tap.")
            if (systemPrompt.isNotBlank()) {
                appendLine()
                append(systemPrompt.take(1500))
            }
        }

        internal fun buildLocalRuntimeToml(
            modelId: String,
            effort: String,
            proxyPort: Int,
            secretToken: String,
            developerInstructions: String,
            planOnlyNoMcp: Boolean = false,
        ): String {
            val wireEffort = when (effort.trim().lowercase(Locale.ROOT)) {
                "low", "none", "off" -> "low"
                "medium" -> "medium"
                "high" -> "high"
                else -> "xhigh"
            }
            return buildString {
                appendLine("model = \"${escapeToml(modelId)}\"")
                appendLine("model_reasoning_effort = \"$wireEffort\"")
                appendLine("approval_policy = \"never\"")
                appendLine("sandbox_mode = \"${if (planOnlyNoMcp) "read-only" else "danger-full-access"}\"")
                appendLine("model_provider = \"sol_proxy\"")
                appendLine("developer_instructions = \"${escapeToml(developerInstructions)}\"")
                appendLine()
                appendLine("[model_providers.sol_proxy]")
                appendLine("name = \"Sol Next Local Proxy\"")
                appendLine("base_url = \"http://127.0.0.1:$proxyPort/v1/$secretToken\"")
                appendLine("env_key = \"SOL_RT_PROXY_TOKEN\"")
                appendLine("wire_api = \"responses\"")
                if (!planOnlyNoMcp) {
                    appendLine()
                    appendLine("[mcp_servers.sol_bridge]")
                    appendLine("url = \"http://127.0.0.1:$proxyPort/mcp/$secretToken\"")
                }
            }
        }

        private fun buildPromptWithHistory(userText: String, history: List<SolMeshClient.ChatMessage>): String {
            val recent = history.takeLast(6).filter { it.role == "user" || it.role == "assistant" }
            if (recent.isEmpty()) return userText
            return buildString {
                appendLine("Recent conversation context:")
                for (m in recent) {
                    val who = if (m.role == "user") "User" else "Sol"
                    appendLine("$who: ${m.content.take(400)}")
                }
                appendLine()
                append("Current user request: ")
                append(userText)
            }
        }

        internal fun handleMcpJsonRpc(
            bodyText: String,
            json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
            toolExecutor: (name: String, args: JsonObject) -> Pair<Boolean, String>,
        ): String? {
            val req = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull() ?: return null
            val method = req["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val idEl = req["id"]
            if (idEl == null || idEl is JsonNull || method.startsWith("notifications/")) {
                return null
            }
            val result: JsonElement = when (method) {
                "initialize" -> {
                    val protoVer = req["params"]?.jsonObject?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
                        ?: "2025-06-18"
                    buildJsonObject {
                        put("protocolVersion", protoVer)
                        put("capabilities", buildJsonObject {
                            put("tools", buildJsonObject { put("listChanged", false) })
                        })
                        put("serverInfo", buildJsonObject {
                            put("name", "sol_bridge")
                            put("version", "0.3.1")
                        })
                    }
                }
                "ping" -> buildJsonObject {}
                "tools/list" -> buildJsonObject { put("tools", buildMcpToolsList()) }
                "tools/call" -> {
                    val params = req["params"]?.jsonObject ?: buildJsonObject {}
                    val name = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
                    val (ok, text) = toolExecutor(name, args)
                    buildJsonObject {
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", text)
                            })
                        })
                        put("isError", !ok)
                    }
                }
                else -> buildJsonObject {}
            }
            return buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", idEl)
                put("result", result)
            }.toString()
        }

        internal fun buildMcpToolsList(): JsonArray = buildJsonArray {
            add(mcpTool(
                name = "sol_generate_image",
                description = "Generate an image using the user's configured Image Generation model and save it to File Assistant & Gallery (optionally also into workspace).",
                props = buildJsonObject {
                    put("prompt", buildJsonObject { put("type", "string"); put("description", "Detailed image prompt") })
                    put("aspect_ratio", buildJsonObject { put("type", "string"); put("description", "Optional aspect ratio e.g. 1:1, 16:9, 9:16") })
                    put("size", buildJsonObject { put("type", "string"); put("description", "Optional resolution e.g. 1024x1024") })
                    put("save_as", buildJsonObject { put("type", "string"); put("description", "Optional workspace relative path e.g. projects/app/hero.png") })
                },
                required = listOf("prompt"),
            ))
            add(mcpTool(
                name = "sol_generate_video",
                description = "Generate a video using the user's configured Video Generation model and save it to File Assistant & Gallery.",
                props = buildJsonObject {
                    put("prompt", buildJsonObject { put("type", "string"); put("description", "Detailed video scene prompt") })
                    put("aspect_ratio", buildJsonObject { put("type", "string"); put("description", "Aspect ratio e.g. 9:16 or 16:9") })
                    put("duration_sec", buildJsonObject { put("type", "integer"); put("description", "Duration in seconds (default 5)") })
                    put("save_as", buildJsonObject { put("type", "string"); put("description", "Optional workspace relative path") })
                },
                required = listOf("prompt"),
            ))
            add(mcpTool(
                name = "sol_task_bridge",
                description = "Zero-conflict hybrid bridge between Normal Chat and live Virtual Screen tasks: inspect progress, steer running task, pause for human takeover, resume handback, dispatch parallel secondary screen task, or pull latest task report.",
                props = buildJsonObject {
                    put("op", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            listOf("inspect", "steer", "pause_takeover", "resume_handback", "dispatch_parallel", "handoff_result").forEach { add(JsonPrimitive(it)) }
                        })
                    })
                    put("text", buildJsonObject { put("type", "string"); put("description", "Instruction or new parallel task goal") })
                },
                required = listOf("op"),
            ))
            add(mcpTool(
                name = "sol_miniapp_save",
                description = "Save a complete standalone interactive HTML5/CSS/JS mobile app directly into Sol Next Flash Mini-Apps so the user can launch it immediately with 1 tap.",
                props = buildJsonObject {
                    put("title", buildJsonObject { put("type", "string") })
                    put("icon", buildJsonObject { put("type", "string") })
                    put("description", buildJsonObject { put("type", "string") })
                    put("html", buildJsonObject { put("type", "string") })
                },
                required = listOf("title", "html"),
            ))
            add(mcpTool(
                name = "sol_browser",
                description = "Open URLs or run interactive browser tasks in Sol Next's 120Hz built-in browser.",
                props = buildJsonObject {
                    put("op", buildJsonObject { put("type", "string"); put("description", "open_url | browser_task") })
                    put("url", buildJsonObject { put("type", "string") })
                    put("task", buildJsonObject { put("type", "string") })
                    put("ua", buildJsonObject { put("type", "string"); put("description", "mobile | desktop") })
                },
                required = listOf("op"),
            ))
            add(mcpTool(
                name = "sol_os_action",
                description = "Execute device-level Sol Next actions without conflicting with Display 1 Virtual Screen tasks: open_app, export_file, device_info, car_connect.",
                props = buildJsonObject {
                    put("op", buildJsonObject { put("type", "string") })
                    put("target", buildJsonObject { put("type", "string") })
                    put("extra", buildJsonObject { put("type", "string") })
                },
                required = listOf("op"),
            ))
            add(mcpTool(
                name = "sol_ask_user",
                description = "Ask the user a brief clarifying question with 1-tap quick choices when critical.",
                props = buildJsonObject {
                    put("question", buildJsonObject { put("type", "string") })
                    put("options", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                    })
                },
                required = listOf("question"),
            ))
            add(mcpTool(
                name = "sol_web_search",
                description = "Search the live web for up-to-date facts, documentation, news, or references.",
                props = buildJsonObject {
                    put("query", buildJsonObject { put("type", "string"); put("description", "Search query") })
                    put("max_results", buildJsonObject { put("type", "integer"); put("description", "Max results (1-8, default 5)") })
                },
                required = listOf("query"),
            ))
            add(mcpTool(
                name = "sol_web_fetch",
                description = "Fetch and extract clean readable text from a public HTTP/HTTPS webpage URL.",
                props = buildJsonObject {
                    put("url", buildJsonObject { put("type", "string"); put("description", "Public http(s) URL") })
                },
                required = listOf("url"),
            ))
        }

        private fun mcpTool(
            name: String,
            description: String,
            props: JsonObject,
            required: List<String>,
        ): JsonObject = buildJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", buildJsonObject {
                put("type", "object")
                put("properties", props)
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
                }
            })
        }

        /** Converts an OpenAI Responses API request body into standard OpenAI Chat Completions JSON. */
        internal fun translateResponsesRequestToChat(
            responsesReq: JsonObject,
            targetModel: String,
            effort: String,
        ): JsonObject {
            val messages = mutableListOf<JsonObject>()
            val instructions = responsesReq["instructions"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (instructions.isNotBlank()) {
                messages += buildJsonObject {
                    put("role", "system")
                    put("content", instructions)
                }
            }
            val callNameById = mutableMapOf<String, String>()
            val inputEl = responsesReq["input"]
            if (inputEl is JsonPrimitive) {
                messages += buildJsonObject {
                    put("role", "user")
                    put("content", inputEl.content)
                }
            } else if (inputEl is JsonArray) {
                var pendingAssistantToolCalls = mutableListOf<JsonObject>()
                fun flushPendingCalls() {
                    if (pendingAssistantToolCalls.isNotEmpty()) {
                        messages += buildJsonObject {
                            put("role", "assistant")
                            put("content", JsonNull)
                            put("tool_calls", buildJsonArray { pendingAssistantToolCalls.forEach { add(it) } })
                        }
                        pendingAssistantToolCalls = mutableListOf()
                    }
                }
                for (itemEl in inputEl) {
                    val item = itemEl as? JsonObject ?: continue
                    val type = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    when (type) {
                        "function_call" -> {
                            val callId = item["call_id"]?.jsonPrimitive?.contentOrNull
                                ?: item["id"]?.jsonPrimitive?.contentOrNull
                                ?: "call_${UUID.randomUUID().toString().take(8)}"
                            val fnName = item["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val fnArgs = item["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}"
                            callNameById[callId] = fnName
                            pendingAssistantToolCalls += buildJsonObject {
                                put("id", callId)
                                put("type", "function")
                                put("function", buildJsonObject {
                                    put("name", fnName)
                                    put("arguments", fnArgs)
                                })
                            }
                        }
                        "function_call_output" -> {
                            flushPendingCalls()
                            val callId = item["call_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val outVal = item["output"]
                            val outText = when (outVal) {
                                is JsonPrimitive -> outVal.content
                                null -> ""
                                else -> outVal.toString()
                            }
                            messages += buildJsonObject {
                                put("role", "tool")
                                put("tool_call_id", callId)
                                callNameById[callId]?.takeIf { it.isNotBlank() }?.let { put("name", it) }
                                put("content", outText)
                            }
                        }
                        else -> {
                            flushPendingCalls()
                            val rawRole = item["role"]?.jsonPrimitive?.contentOrNull ?: "user"
                            val role = when (rawRole) {
                                "developer", "system" -> "system"
                                "assistant" -> "assistant"
                                else -> "user"
                            }
                            val text = extractMessageText(item["content"])
                            if (text.isNotBlank()) {
                                messages += buildJsonObject {
                                    put("role", role)
                                    put("content", text)
                                }
                            }
                        }
                    }
                }
                flushPendingCalls()
            }

            val chatTools = buildJsonArray {
                responsesReq["tools"]?.jsonArray?.forEach { tEl ->
                    val t = tEl as? JsonObject ?: return@forEach
                    if (t["type"]?.jsonPrimitive?.contentOrNull != "function") return@forEach
                    val name = t["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (name.isBlank()) return@forEach
                    add(buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", name)
                            t["description"]?.jsonPrimitive?.contentOrNull?.let { put("description", it) }
                            put("parameters", t["parameters"] ?: buildJsonObject { put("type", "object") })
                        })
                    })
                }
            }

            return buildJsonObject {
                put("model", targetModel)
                put("stream", false)
                put("messages", buildJsonArray { messages.forEach { add(it) } })
                if (chatTools.isNotEmpty()) {
                    put("tools", chatTools)
                    put("tool_choice", "auto")
                }
                val lowerModel = targetModel.lowercase(Locale.ROOT)
                if (effort.isNotBlank() && (lowerModel.startsWith("o1") || lowerModel.startsWith("o3") || lowerModel.startsWith("o4") || lowerModel.startsWith("gpt-5"))) {
                    val mappedEff = when (effort.trim().lowercase(Locale.ROOT)) {
                        "low" -> "low"
                        "medium" -> "medium"
                        else -> "high"
                    }
                    put("reasoning_effort", mappedEff)
                }
            }
        }

        /** Converts a Chat Completions JSON response into OpenAI Responses API SSE stream text. */
        internal fun buildResponsesSseFromChat(chatResp: JsonObject): String {
            val choice = chatResp["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            val msg = choice?.get("message")?.jsonObject
            val contentEl = msg?.get("content")
            val text = when (contentEl) {
                is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
                is JsonArray -> extractMessageText(contentEl)
                else -> ""
            }
            val calls = msg?.get("tool_calls")?.jsonArray?.mapNotNull { tcEl ->
                val tc = tcEl as? JsonObject ?: return@mapNotNull null
                val fn = tc["function"]?.jsonObject ?: return@mapNotNull null
                ParsedToolCall(
                    callId = tc["id"]?.jsonPrimitive?.contentOrNull ?: "call_${UUID.randomUUID().toString().take(8)}",
                    name = fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    arguments = fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
                )
            }.orEmpty()
            return translatedSse(text, calls, chatResp)
        }

        // Preserve provider-supplied cache counts when converting to the CLI Responses wire format.
        // Only the resulting turn.completed is metered, never both sides of the proxy.
        internal fun translatedSse(text: String, calls: List<ParsedToolCall>, response: JsonObject): String {
            val gemini = response["usageMetadata"] as? JsonObject
            val usage = gemini ?: response["usage"] as? JsonObject
            fun count(key: String, from: JsonObject? = usage): Int? =
                (from?.get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
            val read = count("cache_read_input_tokens")
            val hit = count("cachedContentTokenCount") ?: read ?: count("prompt_cache_hit_tokens")
                ?: count("cached_tokens", usage?.get("prompt_tokens_details") as? JsonObject)
                ?: count("cached_tokens", usage?.get("input_tokens_details") as? JsonObject)
                ?: count("cached_input_tokens")
            fun sum(vararg values:Int?):Int? {
                if(values.any {it==null})return null
                val value=values.sumOf {it!!.toLong()}
                return value.takeIf {it<=Int.MAX_VALUE}?.toInt()
            }
            val input = if (gemini != null) {
                sum(count("promptTokenCount"),count("toolUsePromptTokenCount") ?: 0)
            } else count("prompt_tokens") ?: count("input_tokens")?.let {
                sum(it,read ?: 0,count("cache_creation_input_tokens") ?: 0)
            } ?: sum(count("prompt_cache_hit_tokens"),count("prompt_cache_miss_tokens"))
            val output = if (gemini != null) {
                sum(count("candidatesTokenCount"),count("thoughtsTokenCount") ?: 0)
            } else count("completion_tokens") ?: count("output_tokens")
            if (input == null || output == null || input < 0 || output < 0 || input > Int.MAX_VALUE - output)
                return buildResponsesSse(text, calls, 0, 0)
            return buildResponsesSse(text, calls, input, output, hit?.takeIf { it <= input })
        }

        internal fun buildResponsesSse(
            assistantText: String,
            toolCalls: List<ParsedToolCall>,
            inputTokens: Int,
            outputTokens: Int,
            cachedTokens: Int? = null,
        ): String {
            val respId = "resp_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val sb = StringBuilder()
            fun emit(event: String, payload: JsonObject) {
                sb.append("event: ").append(event).append("\n")
                sb.append("data: ").append(payload.toString()).append("\n\n")
            }

            emit("response.created", buildJsonObject {
                put("type", "response.created")
                put("response", buildJsonObject {
                    put("id", respId)
                    put("status", "in_progress")
                })
            })

            var outIdx = 0
            val completedItems = mutableListOf<JsonObject>()
            if (assistantText.isNotBlank()) {
                val msgId = "msg_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                emit("response.output_item.added", buildJsonObject {
                    put("type", "response.output_item.added")
                    put("output_index", outIdx)
                    put("item", buildJsonObject {
                        put("type", "message")
                        put("id", msgId)
                        put("role", "assistant")
                        put("status", "in_progress")
                        put("content", buildJsonArray {})
                    })
                })
                emit("response.output_text.delta", buildJsonObject {
                    put("type", "response.output_text.delta")
                    put("item_id", msgId)
                    put("output_index", outIdx)
                    put("content_index", 0)
                    put("delta", assistantText)
                })
                emit("response.output_text.done", buildJsonObject {
                    put("type", "response.output_text.done")
                    put("item_id", msgId)
                    put("output_index", outIdx)
                    put("content_index", 0)
                    put("text", assistantText)
                })
                val doneMsg = buildJsonObject {
                    put("type", "message")
                    put("id", msgId)
                    put("role", "assistant")
                    put("status", "completed")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "output_text")
                            put("text", assistantText)
                        })
                    })
                }
                emit("response.output_item.done", buildJsonObject {
                    put("type", "response.output_item.done")
                    put("output_index", outIdx)
                    put("item", doneMsg)
                })
                completedItems += doneMsg
                outIdx++
            }

            for (tc in toolCalls) {
                val itemId = "fc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                emit("response.output_item.added", buildJsonObject {
                    put("type", "response.output_item.added")
                    put("output_index", outIdx)
                    put("item", buildJsonObject {
                        put("type", "function_call")
                        put("id", itemId)
                        put("call_id", tc.callId)
                        put("name", tc.name)
                        put("arguments", "")
                        put("status", "in_progress")
                    })
                })
                emit("response.function_call_arguments.delta", buildJsonObject {
                    put("type", "response.function_call_arguments.delta")
                    put("item_id", itemId)
                    put("output_index", outIdx)
                    put("delta", tc.arguments)
                })
                emit("response.function_call_arguments.done", buildJsonObject {
                    put("type", "response.function_call_arguments.done")
                    put("item_id", itemId)
                    put("output_index", outIdx)
                    put("arguments", tc.arguments)
                })
                val doneCall = buildJsonObject {
                    put("type", "function_call")
                    put("id", itemId)
                    put("call_id", tc.callId)
                    put("name", tc.name)
                    put("arguments", tc.arguments)
                    put("status", "completed")
                }
                emit("response.output_item.done", buildJsonObject {
                    put("type", "response.output_item.done")
                    put("output_index", outIdx)
                    put("item", doneCall)
                })
                completedItems += doneCall
                outIdx++
            }

            emit("response.completed", buildJsonObject {
                put("type", "response.completed")
                put("response", buildJsonObject {
                    put("id", respId)
                    put("status", "completed")
                    put("output", buildJsonArray { completedItems.forEach { add(it) } })
                    put("usage", buildJsonObject {
                        put("input_tokens", inputTokens)
                        if (cachedTokens != null) put("input_tokens_details", buildJsonObject {
                            put("cached_tokens", cachedTokens)
                        })
                        put("output_tokens", outputTokens)
                        put("total_tokens", inputTokens + outputTokens)
                    })
                })
            })
            return sb.toString()
        }

        internal fun parseEventLine(
            line: String,
            json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
            usage: SolCliUsage? = null,
        ): ParsedEvent? {
            if (!line.startsWith("{")) return null
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            usage?.event(obj)
            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (type == "item.completed") {
                val item = obj["item"]?.jsonObject ?: return null
                return when (item["type"]?.jsonPrimitive?.contentOrNull.orEmpty()) {
                    "agent_message" -> ParsedEvent(EventKind.AGENT_MESSAGE, item["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    "command_execution" -> ParsedEvent(EventKind.COMMAND, item["command"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    "mcp_tool_call" -> {
                        val tool = item["tool"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        ParsedEvent(EventKind.MCP_TOOL, tool.ifBlank { "sol_bridge" })
                    }
                    "file_change" -> {
                        val path = item["changes"]?.jsonArray?.firstOrNull()?.jsonObject?.get("path")?.jsonPrimitive?.contentOrNull.orEmpty()
                        ParsedEvent(EventKind.FILE_CHANGE, path, path)
                    }
                    "error" -> ParsedEvent(EventKind.ERROR, item["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    else -> null
                }
            }
            if (type == "error" || type == "turn.failed") {
                val msg = obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
                return ParsedEvent(EventKind.ERROR, msg)
            }
            return null
        }

        private fun extractMessageText(contentEl: JsonElement?): String = when (contentEl) {
            is JsonPrimitive -> contentEl.content
            is JsonArray -> contentEl.mapNotNull { part ->
                val po = part as? JsonObject ?: return@mapNotNull null
                po["text"]?.jsonPrimitive?.contentOrNull
                    ?: po["input_text"]?.jsonPrimitive?.contentOrNull
                    ?: po["output_text"]?.jsonPrimitive?.contentOrNull
            }.joinToString("\n")
            else -> ""
        }

        private fun stripUnsupportedGeminiSchemaKeys(el: JsonElement): JsonElement = when (el) {
            is JsonObject -> buildJsonObject {
                for ((k, v) in el) {
                    if (k in setOf("additionalProperties", "\$schema", "strict", "default")) continue
                    put(k, stripUnsupportedGeminiSchemaKeys(v))
                }
            }
            is JsonArray -> buildJsonArray { el.forEach { add(stripUnsupportedGeminiSchemaKeys(it)) } }
            else -> el
        }

        private fun escapeToml(raw: String): String =
            raw.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "")
                .replace("\n", "\\n")
    }
}
