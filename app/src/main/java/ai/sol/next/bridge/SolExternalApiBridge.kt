/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.auto.SolCarAutoConnectEngine
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.superapp.SolInteractiveBrowserController
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * **Sol Next Universal External Software Automation API Bridge (`SolExternalApiBridge`)**
 *
 * Lets any external software on the **same phone** (`gsh`, Go binaries, WeChat voice forwarders,
 * shell scripts, Tasker, MacroDroid, Shortcuts) OR on **PC / Mac / Linux / Server** (`curl`, Go,
 * Python, Node, OpenAI-compatible SDKs, n8n, Home Assistant) invoke Sol Next with super-simple setup:
 *
 * 1. **1-Tap HTTP REST + OpenAI-Compatible Server** (default port `18790`, configurable):
 *    - `GET  /health` / `GET /v1/ping` — live status & endpoints
 *    - `GET  /run?q=...&sync=1&speak=0` — ultra-simple 1-line GET trigger
 *    - `POST /v1/run` (JSON, form-urlencoded, or raw `text/plain`) — run any Sol task/chat/browser/car command
 *    - `GET  /v1/status` / `GET /v1/tasks/{id}` — check live result or recent external calls
 *    - `POST /v1/stop` / `POST /v1/pause` / `POST /v1/resume` — stop or AI↔Human handoff control
 *    - `POST /v1/browser` — open URL / switch desktop-mobile UA / run built-in browser task
 *    - `POST /v1/car/connect` / `GET /v1/car/status` — auto-detect & connect Baidu CarLife / OEM Car-Link
 *    - `POST /v1/chat/completions` — OpenAI-compatible endpoint (`base_url = http://<ip>:18790/v1`)
 * 2. **Zero-Friction Local Auth**:
 *    - Same-phone `127.0.0.1` calls work out of the box with zero token when `allowLocalNoAuth` is ON.
 *    - LAN/PC calls authenticate with a simple readable token (`Authorization: Bearer`, `X-Sol-Token`,
 *      `?token=`, or JSON `"token"`), protected with constant-time compare + per-IP brute-force lockout.
 * 3. **Android Broadcast (`ai.sol.next.ACTION_RUN`) & Deep Link (`solnext://run?q=...`)** support.
 */
class SolExternalApiBridge(private val app: SolNextApp) {

    data class ExternalTaskRecord(
        val id: String,
        val query: String,
        val mode: String,
        val source: String,
        val status: String, // queued | running | done | error | stopped
        val reply: String = "",
        val error: String = "",
        val createdAtMs: Long = System.currentTimeMillis(),
        val finishedAtMs: Long = 0L,
    )

    data class ExternalRunRequest(
        val query: String = "",
        val mode: String = "auto", // auto | task | chat | browser | car
        val sync: Boolean = false,
        val speak: Boolean = false,
        val timeoutSec: Int = 90,
        val callbackUrl: String = "",
        val token: String = "",
        val url: String = "",
        val ua: String = "",
    )

    data class ExternalApiState(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val port: Int = DEFAULT_PORT,
        val allowLan: Boolean = true,
        val allowLocalNoAuth: Boolean = true,
        val apiToken: String = "",
        val localUrl: String = "http://127.0.0.1:$DEFAULT_PORT",
        val lanUrls: List<String> = emptyList(),
        val totalCalls: Long = 0L,
        val recentTasks: List<ExternalTaskRecord> = emptyList(),
        val statusMessage: String = "关闭状态 · 开启后可供本机与电脑其他软件（gsh / Go / 脚本 / 快捷指令）直接调用",
    ) {
        val primaryPcUrl: String
            get() = lanUrls.firstOrNull() ?: localUrl
    }

    private data class AuthFailureWindow(
        var failedCount: Int = 0,
        var lockedUntilMs: Long = 0L,
    )

    private val prefs by lazy { app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val serverLock = Any()
    private val runningFlag = AtomicBoolean(false)
    private val totalCallsSeq = AtomicLong(0L)
    private val taskSeq = AtomicLong(0L)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var workerPool: ExecutorService? = null

    private val tasksById = ConcurrentHashMap<String, ExternalTaskRecord>()
    private val taskOrder = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val authFailuresByIp = ConcurrentHashMap<String, AuthFailureWindow>()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<ExternalApiState> = _state.asStateFlow()

    /** Auto-starts the local/LAN HTTP server on app boot ONLY if the user previously enabled it. */
    fun restoreIfEnabled() {
        if (_state.value.enabled) {
            startServerInternal()
        }
    }

    fun isEnabled(): Boolean = _state.value.enabled

    fun setEnabled(enabled: Boolean): String {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.update { it.copy(enabled = enabled) }
        return if (enabled) {
            startServerInternal()
        } else {
            stopServerInternal("外部软件调用接口已关闭")
        }
    }

    fun setAllowLan(allow: Boolean): String {
        prefs.edit().putBoolean(KEY_ALLOW_LAN, allow).apply()
        _state.update { it.copy(allowLan = allow) }
        return if (_state.value.enabled) {
            restartServerInternal()
        } else {
            if (allow) "已允许局域网电脑调用（开启接口后生效）" else "已限制仅本机 127.0.0.1 调用"
        }
    }

    fun setAllowLocalNoAuth(allow: Boolean) {
        prefs.edit().putBoolean(KEY_LOCAL_NO_AUTH, allow).apply()
        _state.update { it.copy(allowLocalNoAuth = allow) }
    }

    fun updatePort(newPort: Int): String {
        val safePort = newPort.coerceIn(1024, 65535)
        prefs.edit().putInt(KEY_PORT, safePort).apply()
        _state.update {
            it.copy(
                port = safePort,
                localUrl = "http://127.0.0.1:$safePort",
                lanUrls = discoverLanUrls(safePort),
            )
        }
        return if (_state.value.enabled) {
            restartServerInternal()
        } else {
            "端口已设为 $safePort（开启接口后生效）"
        }
    }

    fun regenerateToken(): String {
        val fresh = generateReadableToken()
        prefs.edit().putString(KEY_TOKEN, fresh).apply()
        authFailuresByIp.clear()
        _state.update { it.copy(apiToken = fresh) }
        return fresh
    }

    fun setCustomToken(token: String): Boolean {
        val clean = token.trim()
        if (clean.length < 4 || clean.length > 64) return false
        prefs.edit().putString(KEY_TOKEN, clean).apply()
        authFailuresByIp.clear()
        _state.update { it.copy(apiToken = clean) }
        return true
    }

    fun refreshEndpoints() {
        val st = _state.value
        val urls = discoverLanUrls(st.port)
        _state.update {
            it.copy(
                localUrl = "http://127.0.0.1:${st.port}",
                lanUrls = urls,
            )
        }
    }

    fun currentToken(): String = _state.value.apiToken

    fun verifyToken(provided: String?, isLoopback: Boolean): Boolean {
        val st = _state.value
        return isAuthorized(
            isLoopback = isLoopback,
            allowLocalNoAuth = st.allowLocalNoAuth,
            expectedToken = st.apiToken,
            providedToken = provided.orEmpty(),
        )
    }

    /**
     * Unified execution entry point shared by HTTP REST, OpenAI `/v1/chat/completions`,
     * Android Broadcast (`ai.sol.next.ACTION_RUN`), Deep Link (`solnext://run?q=...`), and Car Voice!
     */
    fun dispatchExternalCommand(
        req: ExternalRunRequest,
        source: String,
    ): ExternalTaskRecord {
        val cleanQuery = req.query.trim().take(4000)
        val normalizedMode = req.mode.trim().lowercase(Locale.US).ifBlank { "auto" }
        val taskId = "ext_${System.currentTimeMillis().toString(36)}_${taskSeq.incrementAndGet()}"
        val now = System.currentTimeMillis()
        totalCallsSeq.incrementAndGet()

        val initial = ExternalTaskRecord(
            id = taskId,
            query = cleanQuery.ifBlank { req.url.ifBlank { normalizedMode } },
            mode = normalizedMode,
            source = source,
            status = "running",
            createdAtMs = now,
        )
        upsertTask(initial)

        val doneSignal = CompletableDeferred<ExternalTaskRecord>()

        scope.launch {
            try {
                when (normalizedMode) {
                    "car" -> {
                        val msg = if (cleanQuery.isBlank() ||
                            Regex("""^(connect|auto|连接|投屏|连接车机|连接投屏)$""", RegexOption.IGNORE_CASE).matches(cleanQuery)
                        ) {
                            SolCarAutoConnectEngine.autoConnectBestCarLink(app, app, reason = "外部接口触发")
                        } else {
                            val replyDeferred = CompletableDeferred<Pair<String, String?>>()
                            app.session.converse(
                                text = cleanQuery,
                                speakReply = true,
                                voiceMode = true,
                                onFinished = { r, err -> replyDeferred.complete(r to err) },
                            )
                            val (r, err) = withTimeoutOrNull(req.timeoutSec.coerceIn(5, 300) * 1000L) {
                                replyDeferred.await()
                            } ?: ("" to "任务执行超时")
                            if (!err.isNullOrBlank() && r.isBlank()) throw IllegalStateException(err)
                            r.ifBlank { "已在车机语音中执行" }
                        }
                        val finished = finishTask(taskId, status = "done", reply = msg)
                        doneSignal.complete(finished)
                        deliverWebhookIfNeeded(req.callbackUrl, finished)
                    }

                    "browser" -> {
                        val targetUa = req.ua.trim().lowercase(Locale.US)
                        if (targetUa == "desktop" || targetUa == "pc" || targetUa == "电脑") {
                            app.interactiveBrowser.setUaMode(SolInteractiveBrowserController.UaMode.DESKTOP, reload = false)
                        } else if (targetUa == "mobile" || targetUa == "手机") {
                            app.interactiveBrowser.setUaMode(SolInteractiveBrowserController.UaMode.MOBILE, reload = false)
                        }
                        val effectivePrompt = when {
                            cleanQuery.isNotBlank() && req.url.isNotBlank() -> "用内置浏览器打开 ${req.url} 并 $cleanQuery"
                            cleanQuery.isNotBlank() -> if (app.browserAgent.isBrowserTask(cleanQuery)) cleanQuery else "用内置浏览器 $cleanQuery"
                            req.url.isNotBlank() -> "用内置浏览器打开 ${req.url}"
                            else -> "打开内置浏览器"
                        }
                        val replyDeferred = CompletableDeferred<Pair<String, String?>>()
                        app.session.converse(
                            text = effectivePrompt,
                            speakReply = req.speak,
                            voiceMode = req.speak,
                            onFinished = { r, err -> replyDeferred.complete(r to err) },
                        )
                        val (r, err) = withTimeoutOrNull(req.timeoutSec.coerceIn(5, 300) * 1000L) {
                            replyDeferred.await()
                        } ?: ("" to "浏览器任务执行超时")
                        val finished = if (!err.isNullOrBlank() && r.isBlank()) {
                            finishTask(taskId, status = "error", error = err)
                        } else {
                            finishTask(taskId, status = "done", reply = r.ifBlank { "已完成浏览器任务" })
                        }
                        doneSignal.complete(finished)
                        deliverWebhookIfNeeded(req.callbackUrl, finished)
                    }

                    else -> {
                        if (cleanQuery.isBlank()) {
                            val failed = finishTask(taskId, status = "error", error = "缺少指令参数 q / prompt / command")
                            doneSignal.complete(failed)
                            return@launch
                        }
                        val replyBuf = StringBuilder()
                        val replyDeferred = CompletableDeferred<Pair<String, String?>>()
                        app.session.converse(
                            text = cleanQuery,
                            speakReply = req.speak,
                            voiceMode = req.speak,
                            onToken = { chunk ->
                                if (chunk.isNotEmpty()) {
                                    synchronized(replyBuf) { replyBuf.append(chunk) }
                                    val live = synchronized(replyBuf) { replyBuf.toString() }
                                    tasksById[taskId]?.let { cur ->
                                        if (cur.status == "running") {
                                            tasksById[taskId] = cur.copy(reply = live.take(4000))
                                        }
                                    }
                                }
                            },
                            onFinished = { r, err ->
                                val acc = synchronized(replyBuf) { replyBuf.toString() }
                                replyDeferred.complete((r.ifBlank { acc }) to err)
                            },
                        )
                        val (finalReply, finalErr) = withTimeoutOrNull(req.timeoutSec.coerceIn(5, 300) * 1000L) {
                            replyDeferred.await()
                        } ?: run {
                            val acc = synchronized(replyBuf) { replyBuf.toString() }
                            acc to "等待超时（任务可能仍在后台执行，可用 /v1/tasks/$taskId 查询）"
                        }
                        val finished = if (!finalErr.isNullOrBlank() && finalReply.isBlank()) {
                            finishTask(taskId, status = "error", error = finalErr)
                        } else {
                            finishTask(
                                taskId,
                                status = if (finalErr.isNullOrBlank()) "done" else "running",
                                reply = finalReply.ifBlank { "已接收并执行指令" },
                                error = finalErr.orEmpty(),
                            )
                        }
                        doneSignal.complete(finished)
                        deliverWebhookIfNeeded(req.callbackUrl, finished)
                    }
                }
            } catch (t: Throwable) {
                val failed = finishTask(taskId, status = "error", error = t.message ?: t.javaClass.simpleName)
                doneSignal.complete(failed)
                deliverWebhookIfNeeded(req.callbackUrl, failed)
            }
        }

        return if (req.sync) {
            runBlocking {
                withTimeoutOrNull((req.timeoutSec.coerceIn(5, 300) + 2) * 1000L) {
                    doneSignal.await()
                } ?: tasksById[taskId] ?: initial
            }
        } else {
            initial
        }
    }

    /** Executes a quick local HTTP loopback self-test so the user can verify the API in 1 tap. */
    fun runSelfTest(): Pair<Boolean, String> {
        val st = _state.value
        if (!st.running) return false to "接口尚未开启，请先打开上方开关"
        return runCatching {
            val req = Request.Builder()
                .url("http://127.0.0.1:${st.port}/health")
                .get()
                .build()
            SolSharedHttp.baseClient.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
                .newCall(req)
                .execute()
                .use { resp ->
                    if (resp.isSuccessful) {
                        true to "✓ 本机自测通过（HTTP ${resp.code} · 127.0.0.1:${st.port}）"
                    } else {
                        false to "自测返回 HTTP ${resp.code}"
                    }
                }
        }.getOrElse { err ->
            false to "自测失败：${err.message?.take(48) ?: err.javaClass.simpleName}"
        }
    }

    private fun startServerInternal(): String {
        synchronized(serverLock) {
            if (runningFlag.get() && serverSocket?.isClosed == false) {
                refreshEndpoints()
                return "外部调用接口已在端口 ${_state.value.port} 运行中"
            }
            val bindPort = _state.value.port
            val allowLan = _state.value.allowLan
            val bindAddr = if (allowLan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
            val opened = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddr, bindPort))
                }
            }.getOrElse { err ->
                val msg = "端口 $bindPort 启动失败：${err.message?.take(48) ?: err.javaClass.simpleName}"
                _state.update { it.copy(running = false, statusMessage = msg) }
                return msg
            }

            serverSocket = opened
            runningFlag.set(true)
            val seq = AtomicInteger(1)
            val pool = ThreadPoolExecutor(
                2,
                6,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(24),
                ThreadFactory { r -> Thread(r, "sol-ext-api-${seq.getAndIncrement()}").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
            workerPool = pool

            val acceptor = Thread(
                {
                    while (runningFlag.get() && !opened.isClosed) {
                        val client = runCatching { opened.accept() }.getOrNull() ?: break
                        val accepted = runCatching {
                            pool.execute { handleClientSocket(client) }
                            true
                        }.getOrDefault(false)
                        if (!accepted) {
                            runCatching {
                                sendJson(client, 503, "Service Unavailable", """{"ok":false,"error":"busy"}""")
                                client.close()
                            }
                        }
                    }
                },
                "sol-ext-api-accept",
            ).apply {
                isDaemon = true
                start()
            }
            acceptThread = acceptor

            val lanUrls = if (allowLan) discoverLanUrls(bindPort) else emptyList()
            val msg = if (allowLan && lanUrls.isNotEmpty()) {
                "运行中 · 本机 127.0.0.1:$bindPort · 电脑 ${lanUrls.first()}"
            } else {
                "运行中 · 本机 http://127.0.0.1:$bindPort"
            }
            _state.update {
                it.copy(
                    enabled = true,
                    running = true,
                    localUrl = "http://127.0.0.1:$bindPort",
                    lanUrls = lanUrls,
                    statusMessage = msg,
                )
            }
            return "✓ 外部软件调用接口已开启（$msg）"
        }
    }

    private fun stopServerInternal(reason: String): String {
        synchronized(serverLock) {
            runningFlag.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { acceptThread?.interrupt() }
            acceptThread = null
            runCatching { workerPool?.shutdownNow() }
            workerPool = null
            _state.update { it.copy(running = false, statusMessage = reason) }
            return reason
        }
    }

    private fun restartServerInternal(): String {
        stopServerInternal("正在应用新端口/网络配置…")
        return startServerInternal()
    }

    private fun handleClientSocket(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
            val isLoopback = isLoopbackAddress(remoteIp)
            val input = BufferedInputStream(socket.getInputStream())
            val rawReq = readHttpRequest(input) ?: return

            if (rawReq.method == "OPTIONS") {
                sendCorsPreflight(socket)
                return
            }

            val path = rawReq.path.trimEnd('/').ifEmpty { "/" }
            val queryParams = parseQueryParams(rawReq.queryString)

            // 1. Public health check (no secrets returned)
            if (rawReq.method == "GET" && (path == "/" || path == "/health" || path == "/v1/ping")) {
                val st = _state.value
                val carSt = SolCarAutoConnectEngine.state.value
                val payload = buildJsonObject {
                    put("ok", true)
                    put("app", "Sol Next")
                    put("version", BuildConfig.VERSION_NAME)
                    put("port", st.port)
                    put("local_url", st.localUrl)
                    put("lan_urls", buildJsonArray { st.lanUrls.forEach { add(JsonPrimitive(it)) } })
                    put("busy", app.session.liveTurn.value?.active == true)
                    put("human_takeover", app.session.humanTakeover.value)
                    put("car_connected", carSt.connected)
                    put("active_car_protocol", carSt.activeProtocolName)
                    put("endpoints", buildJsonArray {
                        add(JsonPrimitive("GET /health"))
                        add(JsonPrimitive("GET /run?q=...&sync=1"))
                        add(JsonPrimitive("POST /v1/run"))
                        add(JsonPrimitive("GET /v1/status"))
                        add(JsonPrimitive("GET /v1/tasks/{id}"))
                        add(JsonPrimitive("POST /v1/stop"))
                        add(JsonPrimitive("POST /v1/pause"))
                        add(JsonPrimitive("POST /v1/resume"))
                        add(JsonPrimitive("POST /v1/browser"))
                        add(JsonPrimitive("POST /v1/car/connect"))
                        add(JsonPrimitive("GET /v1/car/status"))
                        add(JsonPrimitive("POST /v1/chat/completions"))
                    })
                }.toString()
                sendJson(socket, 200, "OK", payload)
                return
            }

            // 2. Authenticate all operational endpoints
            val providedToken = extractProvidedToken(rawReq.headers, queryParams, rawReq.bodyText)
            if (!isLoopback) {
                val retryAfter = checkAuthLockout(remoteIp)
                if (retryAfter > 0) {
                    sendJson(socket, 429, "Too Many Requests", """{"ok":false,"error":"too_many_attempts","retry_after_sec":$retryAfter}""")
                    return
                }
            }
            if (!verifyToken(providedToken, isLoopback)) {
                if (!isLoopback) recordAuthFailure(remoteIp)
                sendJson(
                    socket,
                    401,
                    "Unauthorized",
                    """{"ok":false,"error":"unauthorized","hint":"Pass Authorization: Bearer <token>, X-Sol-Token header, or ?token=<token>"}""",
                )
                return
            }
            if (!isLoopback) authFailuresByIp.remove(remoteIp)

            when {
                // Simple 1-line GET /run or POST /run or POST /v1/run
                (path == "/run" || path == "/v1/run") && (rawReq.method == "GET" || rawReq.method == "POST") -> {
                    val runReq = parseRunRequest(
                        method = rawReq.method,
                        queryParams = queryParams,
                        contentType = rawReq.headers["content-type"].orEmpty(),
                        rawBody = rawReq.bodyText,
                    )
                    if (runReq.query.isBlank() && runReq.mode != "car" && runReq.url.isBlank()) {
                        sendJson(socket, 400, "Bad Request", """{"ok":false,"error":"missing_query","hint":"Provide q, prompt, command, or text"}""")
                        return
                    }
                    val rec = dispatchExternalCommand(
                        req = runReq,
                        source = if (isLoopback) "本机 API" else "局域网 ($remoteIp)",
                    )
                    val code = if (runReq.sync) 200 else 202
                    val statusText = if (runReq.sync) "OK" else "Accepted"
                    sendJson(socket, code, statusText, taskRecordToJson(rec).toString())
                }

                // Task status / recent calls
                rawReq.method == "GET" && (path == "/v1/status" || path == "/status" || path.startsWith("/v1/tasks/")) -> {
                    val requestedId = if (path.startsWith("/v1/tasks/")) {
                        path.removePrefix("/v1/tasks/").trim()
                    } else {
                        queryParams["id"].orEmpty().trim()
                    }
                    if (requestedId.isNotBlank()) {
                        val rec = tasksById[requestedId]
                        if (rec == null) {
                            sendJson(socket, 404, "Not Found", """{"ok":false,"error":"task_not_found"}""")
                        } else {
                            sendJson(socket, 200, "OK", taskRecordToJson(rec).toString())
                        }
                    } else {
                        val turn = app.session.liveTurn.value
                        val payload = buildJsonObject {
                            put("ok", true)
                            put("busy", turn?.active == true)
                            put("human_takeover", app.session.humanTakeover.value)
                            put("live_reply", turn?.streamedReply.orEmpty().take(1200))
                            put("total_calls", totalCallsSeq.get())
                            put("recent", buildJsonArray {
                                _state.value.recentTasks.take(15).forEach { add(taskRecordToJson(it)) }
                            })
                        }.toString()
                        sendJson(socket, 200, "OK", payload)
                    }
                }

                // Stop / Pause / Resume / Human-takeover handoff
                rawReq.method == "POST" && (path == "/v1/stop" || path == "/stop") -> {
                    app.session.stopCurrent()
                    app.interactiveBrowser.requestAgentTakeover()
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"stopped"}""")
                }

                rawReq.method == "POST" && (path == "/v1/pause" || path == "/pause") -> {
                    val note = extractJsonField(rawReq.bodyText, "reason", "note", "text")
                    app.session.beginHumanTakeover(note)
                    if (app.interactiveBrowser.state.value.agentRunning) {
                        app.interactiveBrowser.pauseForHumanTakeover(note)
                    }
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"paused_for_human"}""")
                }

                rawReq.method == "POST" && (path == "/v1/resume" || path == "/resume") -> {
                    val note = extractJsonField(rawReq.bodyText, "note", "text", "q")
                    app.session.handBackFromHumanTakeover(note)
                    if (app.interactiveBrowser.state.value.humanTakeover) {
                        app.interactiveBrowser.handBackToAgent(note)
                    }
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"resumed"}""")
                }

                // Direct built-in browser invocation
                rawReq.method == "POST" && (path == "/v1/browser" || path == "/browser") -> {
                    val parsed = parseRunRequest("POST", queryParams, rawReq.headers["content-type"].orEmpty(), rawReq.bodyText)
                        .copy(mode = "browser")
                    val rec = dispatchExternalCommand(parsed, if (isLoopback) "本机浏览器 API" else "电脑浏览器 API ($remoteIp)")
                    sendJson(socket, if (parsed.sync) 200 else 202, if (parsed.sync) "OK" else "Accepted", taskRecordToJson(rec).toString())
                }

                // Baidu CarLife & Domestic Car-Link status / auto-connect
                rawReq.method == "GET" && path == "/v1/car/status" -> {
                    val car = SolCarAutoConnectEngine.refreshAndSnapshot(app)
                    val payload = buildJsonObject {
                        put("ok", true)
                        put("connected", car.connected)
                        put("auto_connect_enabled", car.autoConnectEnabled)
                        put("active_protocol", car.activeProtocolName)
                        put("detected_car_bt", car.connectedCarBluetoothName)
                        put("installed_car_apps", buildJsonArray { car.installedCarApps.forEach { add(JsonPrimitive(it)) } })
                        put("status_message", car.statusMessage)
                    }.toString()
                    sendJson(socket, 200, "OK", payload)
                }

                rawReq.method == "POST" && path == "/v1/car/connect" -> {
                    val msg = SolCarAutoConnectEngine.autoConnectBestCarLink(app, app, reason = "外部 API 连接车机")
                    val payload = buildJsonObject {
                        put("ok", true)
                        put("message", msg)
                        put("active_protocol", SolCarAutoConnectEngine.state.value.activeProtocolName)
                    }.toString()
                    sendJson(socket, 200, "OK", payload)
                }

                // OpenAI-Compatible Chat Completions Endpoint!
                // Any PC/Phone app, gsh, Go SDK, Python openai SDK, or WeChat bot works with base_url=http://<ip>:18790/v1
                rawReq.method == "POST" && path == "/v1/chat/completions" -> {
                    handleOpenAiChatCompletions(socket, rawReq.bodyText, isLoopback, remoteIp)
                }

                rawReq.method == "GET" && path == "/v1/models" -> {
                    val payload = buildJsonObject {
                        put("object", "list")
                        put("data", buildJsonArray {
                            add(buildJsonObject {
                                put("id", "sol-next-agent")
                                put("object", "model")
                                put("owned_by", "sol-next")
                            })
                            add(buildJsonObject {
                                put("id", "sol-next-voice")
                                put("object", "model")
                                put("owned_by", "sol-next")
                            })
                        })
                    }.toString()
                    sendJson(socket, 200, "OK", payload)
                }

                else -> {
                    sendJson(socket, 404, "Not Found", """{"ok":false,"error":"not_found","path":"$path"}""")
                }
            }
        } catch (_: Throwable) {
            runCatching { sendJson(socket, 500, "Internal Server Error", """{"ok":false,"error":"internal_error"}""") }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handleOpenAiChatCompletions(
        socket: Socket,
        rawBody: String,
        isLoopback: Boolean,
        remoteIp: String,
    ) {
        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
        if (root == null) {
            sendJson(socket, 400, "Bad Request", """{"error":{"message":"Invalid JSON body","type":"invalid_request_error"}}""")
            return
        }
        val model = root["model"]?.jsonPrimitive?.contentOrNull?.ifBlank { "sol-next-agent" } ?: "sol-next-agent"
        val messages = root["messages"]?.jsonArray.orEmpty()
        val lastUserText = messages.lastOrNull { msg ->
            msg.jsonObject["role"]?.jsonPrimitive?.contentOrNull.equals("user", ignoreCase = true)
        }?.let { extractOpenAiMessageContent(it.jsonObject["content"]) }.orEmpty().trim()

        if (lastUserText.isBlank()) {
            sendJson(socket, 400, "Bad Request", """{"error":{"message":"Missing user message in messages[]","type":"invalid_request_error"}}""")
            return
        }
        val speak = model.contains("voice", ignoreCase = true) ||
            (root["speak"]?.jsonPrimitive?.booleanOrNull == true)
        val timeoutSec = root["timeout_sec"]?.jsonPrimitive?.intOrNull ?: 120

        val rec = dispatchExternalCommand(
            req = ExternalRunRequest(
                query = lastUserText,
                mode = "auto",
                sync = true,
                speak = speak,
                timeoutSec = timeoutSec,
            ),
            source = if (isLoopback) "OpenAI 本机接口" else "OpenAI 接口 ($remoteIp)",
        )
        val content = rec.reply.ifBlank { rec.error.ifBlank { "任务已提交" } }
        val respJson = buildJsonObject {
            put("id", "chatcmpl-${rec.id}")
            put("object", "chat.completion")
            put("created", System.currentTimeMillis() / 1000L)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        put("content", content)
                    })
                    put("finish_reason", "stop")
                })
            })
            put("sol_task", taskRecordToJson(rec))
        }.toString()
        sendJson(socket, 200, "OK", respJson)
    }

    private fun extractOpenAiMessageContent(el: kotlinx.serialization.json.JsonElement?): String {
        if (el == null) return ""
        return when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonArray -> el.mapNotNull { part ->
                part.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            }.joinToString("\n")
            else -> ""
        }
    }

    private fun deliverWebhookIfNeeded(callbackUrl: String, record: ExternalTaskRecord) {
        val clean = callbackUrl.trim()
        if (clean.isEmpty()) return
        val parsed = runCatching { clean.toHttpUrlOrNull() }.getOrNull() ?: return
        if (parsed.scheme != "http" && parsed.scheme != "https") return
        runCatching {
            val body = taskRecordToJson(record).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url(parsed)
                .post(body)
                .header("User-Agent", "SolNext-ExternalApi/${BuildConfig.VERSION_NAME}")
                .build()
            SolSharedHttp.baseClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
                .newCall(req)
                .execute()
                .close()
        }
    }

    private fun upsertTask(rec: ExternalTaskRecord) {
        tasksById[rec.id] = rec
        if (!taskOrder.contains(rec.id)) {
            taskOrder.add(0, rec.id)
            while (taskOrder.size > MAX_RECENT_TASKS) {
                val dropped = taskOrder.removeAt(taskOrder.lastIndex)
                tasksById.remove(dropped)
            }
        }
        publishRecentTasks()
    }

    private fun finishTask(
        id: String,
        status: String,
        reply: String = "",
        error: String = "",
    ): ExternalTaskRecord {
        val prev = tasksById[id]
        val updated = (prev ?: ExternalTaskRecord(id = id, query = "", mode = "auto", source = "API", status = status)).copy(
            status = status,
            reply = reply.ifBlank { prev?.reply.orEmpty() }.take(8000),
            error = error.take(600),
            finishedAtMs = System.currentTimeMillis(),
        )
        upsertTask(updated)
        return updated
    }

    private fun publishRecentTasks() {
        val snapshot = taskOrder.mapNotNull { tasksById[it] }.take(20)
        _state.update {
            it.copy(
                totalCalls = totalCallsSeq.get(),
                recentTasks = snapshot,
            )
        }
    }

    private fun taskRecordToJson(rec: ExternalTaskRecord): JsonObject = buildJsonObject {
        put("ok", rec.status != "error")
        put("task_id", rec.id)
        put("status", rec.status)
        put("query", rec.query)
        put("mode", rec.mode)
        put("source", rec.source)
        put("reply", rec.reply)
        if (rec.error.isNotBlank()) put("error", rec.error)
        put("created_at_ms", rec.createdAtMs)
        if (rec.finishedAtMs > 0L) put("finished_at_ms", rec.finishedAtMs)
        put("status_url", "/v1/tasks/${rec.id}")
    }

    private fun checkAuthLockout(ip: String): Int {
        val win = authFailuresByIp[ip] ?: return 0
        val now = System.currentTimeMillis()
        return if (win.lockedUntilMs > now) {
            ((win.lockedUntilMs - now) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
    }

    private fun recordAuthFailure(ip: String) {
        val win = authFailuresByIp.computeIfAbsent(ip) { AuthFailureWindow() }
        synchronized(win) {
            win.failedCount++
            if (win.failedCount >= 10) {
                win.lockedUntilMs = System.currentTimeMillis() + 300_000L
                win.failedCount = 0
            }
        }
    }

    private fun extractProvidedToken(
        headers: Map<String, String>,
        queryParams: Map<String, String>,
        bodyText: String,
    ): String {
        val auth = headers["authorization"].orEmpty().trim()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        headers["x-sol-token"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        headers["x-api-key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        queryParams["token"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        queryParams["key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return extractJsonField(bodyText, "token", "api_key")
    }

    private fun extractJsonField(body: String, vararg keys: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return ""
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return ""
        for (k in keys) {
            val v = obj[k]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun loadInitialState(): ExternalApiState {
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val allowLan = prefs.getBoolean(KEY_ALLOW_LAN, true)
        val allowLocalNoAuth = prefs.getBoolean(KEY_LOCAL_NO_AUTH, true)
        val port = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        val savedToken = prefs.getString(KEY_TOKEN, null)?.takeIf { it.length >= 4 }
            ?: generateReadableToken().also { prefs.edit().putString(KEY_TOKEN, it).apply() }
        return ExternalApiState(
            enabled = enabled,
            running = false,
            port = port,
            allowLan = allowLan,
            allowLocalNoAuth = allowLocalNoAuth,
            apiToken = savedToken,
            localUrl = "http://127.0.0.1:$port",
            lanUrls = discoverLanUrls(port),
        )
    }

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val queryString: String,
        val headers: Map<String, String>,
        val bodyText: String,
    )

    private fun readHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        while (headerBuf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            headerBuf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) break
        }
        val headerText = headerBuf.toString(StandardCharsets.UTF_8.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqParts = lines[0].split(" ")
        if (reqParts.size < 2) return null
        val method = reqParts[0].uppercase(Locale.US)
        val rawTarget = reqParts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryString = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase(Locale.US)] =
                    lines[i].substring(colon + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val bodyText = if (contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bytes, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            String(bytes, 0, readTotal, StandardCharsets.UTF_8)
        } else {
            ""
        }
        return ParsedHttpRequest(method, path, queryString, headers, bodyText)
    }

    private fun sendCorsPreflight(socket: Socket) {
        val resp = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, X-Sol-Token, X-Api-Key\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
        socket.getOutputStream().flush()
    }

    private fun sendJson(socket: Socket, code: Int, reason: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, X-Sol-Token, X-Api-Key\r\n")
            append("Cache-Control: no-store\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        const val DEFAULT_PORT = 18790
        private const val MAX_BODY_BYTES = 256 * 1024
        private const val MAX_RECENT_TASKS = 40
        private const val PREFS_NAME = "sol_external_api_v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_ALLOW_LAN = "allow_lan"
        private const val KEY_LOCAL_NO_AUTH = "local_no_auth"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"

        const val ACTION_EXTERNAL_RUN = "ai.sol.next.ACTION_RUN"
        const val ACTION_EXTERNAL_STOP = "ai.sol.next.ACTION_STOP"
        const val ACTION_CAR_CONNECT = "ai.sol.next.ACTION_CAR_CONNECT"

        private val parserJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val tokenRng = SecureRandom()
        private const val TOKEN_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

        fun generateReadableToken(): String {
            val sb = StringBuilder("sol-")
            repeat(8) {
                sb.append(TOKEN_ALPHABET[tokenRng.nextInt(TOKEN_ALPHABET.length)])
            }
            return sb.toString()
        }

        fun isLoopbackAddress(hostAddress: String): Boolean {
            val clean = hostAddress.trim().lowercase(Locale.US)
            return clean == "127.0.0.1" ||
                clean == "::1" ||
                clean == "0:0:0:0:0:0:0:1" ||
                clean == "localhost" ||
                clean.startsWith("127.")
        }

        fun isAuthorized(
            isLoopback: Boolean,
            allowLocalNoAuth: Boolean,
            expectedToken: String,
            providedToken: String,
        ): Boolean {
            if (isLoopback && allowLocalNoAuth) return true
            val exp = expectedToken.trim()
            val got = providedToken.trim()
            if (exp.isEmpty() || got.isEmpty()) return false
            return MessageDigest.isEqual(
                exp.toByteArray(StandardCharsets.UTF_8),
                got.toByteArray(StandardCharsets.UTF_8),
            )
        }

        fun parseQueryParams(queryString: String): Map<String, String> {
            if (queryString.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in queryString.split('&')) {
                if (pair.isBlank()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) {
                    val k = urlDecodeSafe(pair).trim()
                    if (k.isNotEmpty()) out[k] = ""
                } else {
                    val k = urlDecodeSafe(pair.substring(0, eq)).trim()
                    val v = urlDecodeSafe(pair.substring(eq + 1))
                    if (k.isNotEmpty()) out[k] = v
                }
            }
            return out
        }

        fun parseRunRequest(
            method: String,
            queryParams: Map<String, String>,
            contentType: String,
            rawBody: String,
        ): ExternalRunRequest {
            val ct = contentType.lowercase(Locale.US)
            val bodyTrim = rawBody.trim()
            if (method == "POST" && (ct.contains("application/json") || bodyTrim.startsWith("{"))) {
                val obj = runCatching { parserJson.parseToJsonElement(bodyTrim).jsonObject }.getOrNull()
                if (obj != null) {
                    val q = firstNonBlank(
                        obj["q"]?.jsonPrimitive?.contentOrNull,
                        obj["prompt"]?.jsonPrimitive?.contentOrNull,
                        obj["command"]?.jsonPrimitive?.contentOrNull,
                        obj["text"]?.jsonPrimitive?.contentOrNull,
                        obj["message"]?.jsonPrimitive?.contentOrNull,
                        queryParams["q"],
                    )
                    val mode = firstNonBlank(obj["mode"]?.jsonPrimitive?.contentOrNull, queryParams["mode"], "auto")
                    val sync = obj["sync"]?.jsonPrimitive?.booleanOrNull
                        ?: obj["wait"]?.jsonPrimitive?.booleanOrNull
                        ?: parseBoolParam(queryParams["sync"] ?: queryParams["wait"], default = false)
                    val speak = obj["speak"]?.jsonPrimitive?.booleanOrNull
                        ?: parseBoolParam(queryParams["speak"], default = false)
                    val timeoutSec = obj["timeout_sec"]?.jsonPrimitive?.intOrNull
                        ?: queryParams["timeout"]?.toIntOrNull()
                        ?: 90
                    val callbackUrl = firstNonBlank(obj["callback_url"]?.jsonPrimitive?.contentOrNull, queryParams["callback_url"])
                    val token = firstNonBlank(obj["token"]?.jsonPrimitive?.contentOrNull, queryParams["token"])
                    val url = firstNonBlank(obj["url"]?.jsonPrimitive?.contentOrNull, queryParams["url"])
                    val ua = firstNonBlank(obj["ua"]?.jsonPrimitive?.contentOrNull, queryParams["ua"])
                    return ExternalRunRequest(
                        query = q,
                        mode = mode,
                        sync = sync,
                        speak = speak,
                        timeoutSec = timeoutSec.coerceIn(5, 300),
                        callbackUrl = callbackUrl,
                        token = token,
                        url = url,
                        ua = ua,
                    )
                }
            }

            if (method == "POST" && ct.contains("application/x-www-form-urlencoded")) {
                val form = parseQueryParams(bodyTrim)
                val merged = LinkedHashMap<String, String>().apply {
                    putAll(queryParams)
                    putAll(form)
                }
                return fromParams(merged)
            }

            if (method == "POST" && bodyTrim.isNotEmpty() && !bodyTrim.contains("=")) {
                val base = fromParams(queryParams)
                return base.copy(query = base.query.ifBlank { bodyTrim })
            }

            return fromParams(queryParams)
        }

        private fun fromParams(p: Map<String, String>): ExternalRunRequest {
            val q = firstNonBlank(p["q"], p["prompt"], p["command"], p["text"], p["message"])
            return ExternalRunRequest(
                query = q,
                mode = firstNonBlank(p["mode"], "auto"),
                sync = parseBoolParam(p["sync"] ?: p["wait"], default = false),
                speak = parseBoolParam(p["speak"], default = false),
                timeoutSec = (p["timeout"] ?: p["timeout_sec"])?.toIntOrNull()?.coerceIn(5, 300) ?: 90,
                callbackUrl = p["callback_url"].orEmpty(),
                token = p["token"].orEmpty(),
                url = p["url"].orEmpty(),
                ua = p["ua"].orEmpty(),
            )
        }

        private fun parseBoolParam(raw: String?, default: Boolean): Boolean {
            val v = raw?.trim()?.lowercase(Locale.US) ?: return default
            return when (v) {
                "1", "true", "yes", "on" -> true
                "0", "false", "no", "off" -> false
                else -> default
            }
        }

        private fun firstNonBlank(vararg values: String?): String =
            values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

        private fun urlDecodeSafe(raw: String): String =
            runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)

        fun discoverLanUrls(port: Int): List<String> = runCatching {
            val out = LinkedHashSet<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (ip.isNotBlank()) out.add("http://$ip:$port")
                    }
                }
            }
            out.toList()
        }.getOrDefault(emptyList())

        /** Generates super-simple ready-to-paste snippets for phone scripts, Go/gsh, PC OpenAI tools, and Android Intents. */
        fun buildSnippet(kind: String, localUrl: String, pcUrl: String, token: String): String = when (kind) {
            "curl" -> """# 本机免密一行调用（微信语音转发 / Shell 脚本 / 快捷指令）：
curl -G "$localUrl/run" --data-urlencode "q=帮我查明天北京天气" --data-urlencode "sync=1"

# 电脑局域网调用（带简易令牌）：
curl -X POST "$pcUrl/v1/run" \
  -H "Authorization: Bearer $token" \
  -H "Content-Type: application/json" \
  -d '{"q":"打开微信看看有没有未读消息","sync":true}'"""

            "go_gsh" -> """// Go / gsh 微信语音直连 Sol Next（单文件零依赖）
package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
)

func CallSol(cmd string) (string, error) {
	body, _ := json.Marshal(map[string]any{"q": cmd, "sync": true, "timeout_sec": 90})
	req, _ := http.NewRequest("POST", "$pcUrl/v1/run", bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer $token")
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil { return "", err }
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return string(b), nil
}

func main() { fmt.Println(CallSol("帮我查一下今天日程")) }"""

            "openai" -> """# 任意支持 OpenAI 接口的电脑/手机软件零代码接入：
# Base URL : $pcUrl/v1
# API Key  : $token
# Model    : sol-next-agent（或 sol-next-voice 自动语音播报）

curl "$pcUrl/v1/chat/completions" \
  -H "Authorization: Bearer $token" \
  -H "Content-Type: application/json" \
  -d '{"model":"sol-next-agent","messages":[{"role":"user","content":"打开天气看看今天要不要带伞"}]}'"""

            else -> """# Android 本机应用 / Tasker / MacroDroid / 车机快捷调用：
# 1) Deep Link URL（任意软件打开链接即执行）：
solnext://run?q=帮我查明天天气&speak=1&token=$token

# 2) Broadcast 广播触发（无界面静默执行）：
am broadcast -a ai.sol.next.ACTION_RUN \
  -n ai.sol.next/.bridge.SolExternalApiReceiver \
  --es q "打开微信查看最新消息" \
  --es token "$token" \
  --ez speak true

# 3) 触发全自动识别并连接车机投屏（CarLife / HiCar / CarWith 等）：
am broadcast -a ai.sol.next.ACTION_CAR_CONNECT \
  -n ai.sol.next/.bridge.SolExternalApiReceiver \
  --es token "$token""""
        }
    }
}

/**
 * Exported Android BroadcastReceiver enabling Tasker, MacroDroid, OEM Routines, Car Head Units,
 * and local `gsh` / shell scripts to trigger Sol Next tasks or car-link auto-projection with zero UI popups!
 */
class SolExternalApiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val app = context.applicationContext as? SolNextApp ?: return
        val api = app.externalApi
        val action = intent.action.orEmpty()
        val token = intent.getStringExtra("token")
            ?: intent.getStringExtra("api_key")
            ?: ""

        // Require either interface enabled + (valid token or local no-auth enabled)
        if (!api.isEnabled()) return
        val authorized = api.verifyToken(token, isLoopback = true)
        if (!authorized) return

        when (action) {
            SolExternalApiBridge.ACTION_EXTERNAL_STOP -> {
                app.session.stopCurrent()
                app.interactiveBrowser.requestAgentTakeover()
            }

            SolExternalApiBridge.ACTION_CAR_CONNECT -> {
                val pending = goAsync()
                app.appScope.launch(Dispatchers.IO) {
                    try {
                        SolCarAutoConnectEngine.autoConnectBestCarLink(app, app, reason = "外部广播触发车机投屏")
                    } finally {
                        runCatching { pending.finish() }
                    }
                }
            }

            SolExternalApiBridge.ACTION_EXTERNAL_RUN -> {
                val q = intent.getStringExtra("q")
                    ?: intent.getStringExtra("command")
                    ?: intent.getStringExtra("prompt")
                    ?: intent.getStringExtra("text")
                    ?: ""
                val mode = intent.getStringExtra("mode").orEmpty().ifBlank { "auto" }
                val speak = intent.getBooleanExtra("speak", false)
                val callbackUrl = intent.getStringExtra("callback_url").orEmpty()
                val replyAction = intent.getStringExtra("reply_action").orEmpty().trim()
                val replyPkg = intent.getStringExtra("reply_package").orEmpty().trim()
                if (q.isBlank() && mode != "car") return

                val pending = goAsync()
                app.appScope.launch(Dispatchers.IO) {
                    try {
                        val rec = api.dispatchExternalCommand(
                            req = SolExternalApiBridge.ExternalRunRequest(
                                query = q,
                                mode = mode,
                                sync = replyAction.isNotBlank(),
                                speak = speak,
                                callbackUrl = callbackUrl,
                            ),
                            source = "Android 广播",
                        )
                        if (replyAction.isNotBlank()) {
                            runCatching {
                                val replyIntent = Intent(replyAction).apply {
                                    if (replyPkg.isNotBlank()) setPackage(replyPkg)
                                    putExtra("task_id", rec.id)
                                    putExtra("status", rec.status)
                                    putExtra("reply", rec.reply)
                                    putExtra("error", rec.error)
                                }
                                app.sendBroadcast(replyIntent)
                            }
                        }
                    } finally {
                        runCatching { pending.finish() }
                    }
                }
            }
        }
    }
}
