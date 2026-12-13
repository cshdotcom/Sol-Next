/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.auto.SolCarAutoConnectEngine
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.net.SolExternalInterop
import ai.sol.next.personal.SolLocalCipher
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
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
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
 *    - `POST /v1/run` (JSON, form-urlencoded, or raw `text/plain`) — run any Sol task/chat/browser/car command
 *    - `GET  /v1/status` / `GET /v1/tasks/{id}` — check live result or recent external calls
 *    - `POST /v1/stop` / `POST /v1/pause` / `POST /v1/resume` — stop or AI↔Human handoff control
 *    - `POST /v1/browser` — open URL / switch desktop-mobile UA / run built-in browser task
 *    - `POST /v1/car/connect` / `GET /v1/car/status` — auto-detect & connect Baidu CarLife / OEM Car-Link
 *    - `POST /v1/chat/completions` — OpenAI-compatible endpoint (`base_url = http://<ip>:18790/v1`)
 * 2. **Authenticated Local & LAN Access**:
 *    - Requires a valid Bearer / `X-Sol-Token` token by default (`allowLocalNoAuth = false`) with
 *      constant-time comparison + per-IP brute-force lockout + strict Origin / SSRF checks.
 * 3. **Internal Broadcast (`ai.sol.next.ACTION_RUN`, `exported="false"`) & Deep Link (`solnext://run?q=...`)** support.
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
        val allowLan: Boolean = false,
        val allowLocalNoAuth: Boolean = false,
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
        var lastAttemptMs: Long = 0L,
    )

    private val prefs by lazy { app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val tokenCipher by lazy { SolLocalCipher(TOKEN_CIPHER_ALIAS) }
    private val tokenLock = Any()
    @Volatile private var tokenLoadFailed: Boolean = false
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
    private val authFailuresLock = Any()
    private val authFailuresByIp = LinkedHashMap<String, AuthFailureWindow>(32, 0.75f, true)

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
                lanUrls = if (it.allowLan) discoverLanUrls(safePort) else emptyList(),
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
        persistEncryptedToken(fresh)
        synchronized(authFailuresLock) { authFailuresByIp.clear() }
        _state.update { it.copy(apiToken = fresh) }
        return fresh
    }

    fun setCustomToken(token: String): Boolean {
        val clean = token.trim()
        if (clean.length < 4 || clean.length > 64) return false
        if (!persistEncryptedToken(clean)) return false
        synchronized(authFailuresLock) { authFailuresByIp.clear() }
        _state.update { it.copy(apiToken = clean) }
        return true
    }

    private fun persistEncryptedToken(token: String): Boolean = synchronized(tokenLock) {
        val enc = runCatching { tokenCipher.encryptStringToBase64(token) }.getOrNull().orEmpty()
        if (enc.isBlank()) return@synchronized false
        prefs.edit()
            .putString(KEY_TOKEN_ENC, enc)
            .remove(KEY_TOKEN)
            .apply()
        tokenLoadFailed = false
        true
    }

    fun refreshEndpoints() {
        val st = _state.value
        val urls = if (st.allowLan) discoverLanUrls(st.port) else emptyList()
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

            val requestOrigin = rawReq.headers["origin"].orEmpty().trim()
            val allowedCorsOrigin = requestOrigin.takeIf { isSafeLoopbackOrigin(it) }

            if (rawReq.method == "OPTIONS") {
                if (requestOrigin.isNotEmpty() && allowedCorsOrigin == null) {
                    sendJson(socket, 403, "Forbidden", """{"ok":false,"error":"forbidden_origin"}""")
                } else {
                    sendCorsPreflight(socket, allowedCorsOrigin)
                }
                return
            }

            // Block cross-site browser CSRF against mutating endpoints from non-loopback origins.
            if (rawReq.method != "GET" && rawReq.method != "HEAD" && requestOrigin.isNotEmpty() && allowedCorsOrigin == null) {
                sendJson(socket, 403, "Forbidden", """{"ok":false,"error":"forbidden_origin"}""")
                return
            }

            val path = rawReq.path.trimEnd('/').ifEmpty { "/" }
            val interop=path in setOf("/mcp","/openapi.json","/v1/capabilities")
            if(interop && requestOrigin.isNotEmpty() && allowedCorsOrigin==null) {
                sendJson(socket,403,"Forbidden","""{"ok":false,"error":"forbidden_origin"}""")
                return
            }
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
                        add(JsonPrimitive("GET /v1/capabilities"))
                        add(JsonPrimitive("GET /openapi.json"))
                        add(JsonPrimitive("POST /mcp"))
                    })
                }.toString()
                sendJson(socket, 200, "OK", payload, corsOrigin = allowedCorsOrigin)
                return
            }

            // Disallow state-mutating GET /run or GET /v1/run (prevents CSRF / accidental link triggers).
            if (rawReq.method == "GET" && (path == "/run" || path == "/v1/run")) {
                sendJson(
                    socket,
                    405,
                    "Method Not Allowed",
                    """{"ok":false,"error":"method_not_allowed","hint":"Use POST /v1/run with Authorization: Bearer <token>"}""",
                    corsOrigin = allowedCorsOrigin,
                    extraHeaders = listOf("Allow" to "POST"),
                )
                return
            }

            // 2. Authenticate all operational endpoints (enforce brute-force lockout on loopback too)
            val ipKey = remoteIp.trim().ifBlank { "unknown" }
            val retryAfter = checkAuthLockout(ipKey)
            if (retryAfter > 0) {
                sendJson(socket, 429, "Too Many Requests", """{"ok":false,"error":"too_many_attempts","retry_after_sec":$retryAfter}""", corsOrigin = allowedCorsOrigin)
                return
            }
            val providedToken = extractProvidedToken(rawReq.headers)
            // New interop routes always require a token, even when legacy local no-auth is enabled.
            if (!verifyToken(providedToken, isLoopback && !interop)) {
                recordAuthFailure(ipKey)
                sendJson(
                    socket,
                    401,
                    "Unauthorized",
                    """{"ok":false,"error":"unauthorized","hint":"Pass Authorization: Bearer <token> or X-Sol-Token header"}""",
                    corsOrigin = allowedCorsOrigin,
                )
                return
            }
            clearAuthFailures(ipKey)

            when {
                path=="/openapi.json" && rawReq.method=="GET" -> sendJson(socket,200,"OK",
                    SolExternalInterop.openApi(BuildConfig.VERSION_NAME).toString(),corsOrigin=allowedCorsOrigin)
                path=="/v1/capabilities" && rawReq.method=="GET" -> sendJson(socket,200,"OK",
                    SolExternalInterop.capabilities(BuildConfig.VERSION_NAME).toString(),corsOrigin=allowedCorsOrigin)
                path=="/mcp" -> {
                    if(rawReq.method!="POST") {
                        sendJson(socket,405,"Method Not Allowed","""{"error":"Use POST /mcp. This server does not open an SSE stream."}""",corsOrigin=allowedCorsOrigin,extraHeaders=listOf("Allow" to "POST, OPTIONS"))
                        return
                    }
                    if(!rawReq.headers["content-type"].orEmpty().substringBefore(';').trim().equals("application/json",true)) {
                        sendJson(socket,415,"Unsupported Media Type","""{"error":"Content-Type must be application/json"}""",corsOrigin=allowedCorsOrigin)
                        return
                    }
                    val accept=rawReq.headers["accept"].orEmpty().lowercase(Locale.US)
                    if(!accept.contains("application/json") || !accept.contains("text/event-stream")) {
                        sendJson(socket,406,"Not Acceptable","""{"error":"Accept must include application/json and text/event-stream"}""",corsOrigin=allowedCorsOrigin)
                        return
                    }
                    val response=SolExternalInterop.handle(rawReq.bodyText,rawReq.headers["mcp-protocol-version"].orEmpty(),BuildConfig.VERSION_NAME) { name,args ->
                        when(name) {
                            "sol_run" -> taskRecordToJson(dispatchExternalCommand(
                                ExternalRunRequest(query=args.getValue("query").jsonPrimitive.content,mode="auto",sync=false),
                                source="MCP ${if(isLoopback)"本机" else "局域网"}"))
                            "sol_task" -> tasksById[args.getValue("task_id").jsonPrimitive.content.trim()]?.let(::taskRecordToJson)
                                ?: buildJsonObject {put("ok",false);put("error","task_not_found")}
                            else -> buildJsonObject {
                                put("ok",true);put("busy",app.session.liveTurn.value?.active==true)
                                put("human_takeover",app.session.humanTakeover.value)
                            }
                        }
                    }
                    sendJson(socket,response.status,when(response.status){202->"Accepted";400->"Bad Request";else->"OK"},response.body,corsOrigin=allowedCorsOrigin)
                }
                // State-mutating command trigger: POST only
                (path == "/run" || path == "/v1/run") && rawReq.method == "POST" -> {
                    val runReq = parseRunRequest(
                        method = rawReq.method,
                        queryParams = queryParams,
                        contentType = rawReq.headers["content-type"].orEmpty(),
                        rawBody = rawReq.bodyText,
                    )
                    if (runReq.query.isBlank() && runReq.mode != "car" && runReq.url.isBlank()) {
                        sendJson(socket, 400, "Bad Request", """{"ok":false,"error":"missing_query","hint":"Provide q, prompt, command, or text"}""", corsOrigin = allowedCorsOrigin)
                        return
                    }
                    if (runReq.callbackUrl.isNotBlank() && validateSafeOutboundUrl(runReq.callbackUrl, allowLoopback = false) == null) {
                        sendJson(socket, 400, "Bad Request", """{"ok":false,"error":"invalid_callback_url","hint":"callback_url must be a public HTTPS URL"}""", corsOrigin = allowedCorsOrigin)
                        return
                    }
                    val rec = dispatchExternalCommand(
                        req = runReq,
                        source = if (isLoopback) "本机 API" else "局域网 ($remoteIp)",
                    )
                    val code = if (runReq.sync) 200 else 202
                    val statusText = if (runReq.sync) "OK" else "Accepted"
                    sendJson(socket, code, statusText, taskRecordToJson(rec).toString(), corsOrigin = allowedCorsOrigin)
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
                            sendJson(socket, 404, "Not Found", """{"ok":false,"error":"task_not_found"}""", corsOrigin = allowedCorsOrigin)
                        } else {
                            sendJson(socket, 200, "OK", taskRecordToJson(rec).toString(), corsOrigin = allowedCorsOrigin)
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
                        sendJson(socket, 200, "OK", payload, corsOrigin = allowedCorsOrigin)
                    }
                }

                // Stop / Pause / Resume / Human-takeover handoff
                rawReq.method == "POST" && (path == "/v1/stop" || path == "/stop") -> {
                    app.session.stopCurrent()
                    app.interactiveBrowser.requestAgentTakeover()
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"stopped"}""", corsOrigin = allowedCorsOrigin)
                }

                rawReq.method == "POST" && (path == "/v1/pause" || path == "/pause") -> {
                    val note = extractJsonField(rawReq.bodyText, "reason", "note", "text")
                    app.session.beginHumanTakeover(note)
                    if (app.interactiveBrowser.state.value.agentRunning) {
                        app.interactiveBrowser.pauseForHumanTakeover(note)
                    }
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"paused_for_human"}""", corsOrigin = allowedCorsOrigin)
                }

                rawReq.method == "POST" && (path == "/v1/resume" || path == "/resume") -> {
                    val note = extractJsonField(rawReq.bodyText, "note", "text", "q")
                    app.session.handBackFromHumanTakeover(note)
                    if (app.interactiveBrowser.state.value.humanTakeover) {
                        app.interactiveBrowser.handBackToAgent(note)
                    }
                    sendJson(socket, 200, "OK", """{"ok":true,"action":"resumed"}""", corsOrigin = allowedCorsOrigin)
                }

                // Direct built-in browser invocation
                rawReq.method == "POST" && (path == "/v1/browser" || path == "/browser") -> {
                    val parsed = parseRunRequest("POST", queryParams, rawReq.headers["content-type"].orEmpty(), rawReq.bodyText)
                        .copy(mode = "browser")
                    if (parsed.callbackUrl.isNotBlank() && validateSafeOutboundUrl(parsed.callbackUrl, allowLoopback = false) == null) {
                        sendJson(socket, 400, "Bad Request", """{"ok":false,"error":"invalid_callback_url","hint":"callback_url must be a public HTTPS URL"}""", corsOrigin = allowedCorsOrigin)
                        return
                    }
                    val rec = dispatchExternalCommand(parsed, if (isLoopback) "本机浏览器 API" else "电脑浏览器 API ($remoteIp)")
                    sendJson(socket, if (parsed.sync) 200 else 202, if (parsed.sync) "OK" else "Accepted", taskRecordToJson(rec).toString(), corsOrigin = allowedCorsOrigin)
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
                    sendJson(socket, 200, "OK", payload, corsOrigin = allowedCorsOrigin)
                }

                rawReq.method == "POST" && path == "/v1/car/connect" -> {
                    val msg = SolCarAutoConnectEngine.autoConnectBestCarLink(app, app, reason = "外部 API 连接车机")
                    val payload = buildJsonObject {
                        put("ok", true)
                        put("message", msg)
                        put("active_protocol", SolCarAutoConnectEngine.state.value.activeProtocolName)
                    }.toString()
                    sendJson(socket, 200, "OK", payload, corsOrigin = allowedCorsOrigin)
                }

                // OpenAI-Compatible Chat Completions Endpoint!
                // Any PC/Phone app, gsh, Go SDK, Python openai SDK, or WeChat bot works with base_url=http://<ip>:18790/v1
                rawReq.method == "POST" && path == "/v1/chat/completions" -> {
                    handleOpenAiChatCompletions(socket, rawReq.bodyText, isLoopback, remoteIp, allowedCorsOrigin)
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
                    sendJson(socket, 200, "OK", payload, corsOrigin = allowedCorsOrigin)
                }

                else -> {
                    val notFoundJson = buildJsonObject {
                        put("ok", false)
                        put("error", "not_found")
                        put("path", path)
                    }.toString()
                    sendJson(socket, 404, "Not Found", notFoundJson, corsOrigin = allowedCorsOrigin)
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
        corsOrigin: String? = null,
    ) {
        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
        if (root == null) {
            sendJson(socket, 400, "Bad Request", """{"error":{"message":"Invalid JSON body","type":"invalid_request_error"}}""", corsOrigin = corsOrigin)
            return
        }
        val model = root["model"]?.jsonPrimitive?.contentOrNull?.ifBlank { "sol-next-agent" } ?: "sol-next-agent"
        val messages = root["messages"]?.jsonArray.orEmpty()
        val lastUserText = messages.lastOrNull { msg ->
            msg.jsonObject["role"]?.jsonPrimitive?.contentOrNull.equals("user", ignoreCase = true)
        }?.let { extractOpenAiMessageContent(it.jsonObject["content"]) }.orEmpty().trim()

        if (lastUserText.isBlank()) {
            sendJson(socket, 400, "Bad Request", """{"error":{"message":"Missing user message in messages[]","type":"invalid_request_error"}}""", corsOrigin = corsOrigin)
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
        sendJson(socket, 200, "OK", respJson, corsOrigin = corsOrigin)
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
        val validated = validateSafeOutboundUrl(clean, allowLoopback = false) ?: return
        val (parsed, pinnedAddrs) = validated
        runCatching {
            val body = taskRecordToJson(record).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url(parsed)
                .post(body)
                .header("User-Agent", "SolNext-ExternalApi/${BuildConfig.VERSION_NAME}")
                .build()
            val pinnedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.equals(parsed.host, ignoreCase = true)) {
                        pinnedAddrs
                    } else {
                        throw java.net.UnknownHostException("Unexpected webhook host: $hostname")
                    }
            }
            SolSharedHttp.baseClient.newBuilder()
                .dns(pinnedDns)
                .followRedirects(false)
                .followSslRedirects(false)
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

    private fun checkAuthLockout(ip: String): Int = synchronized(authFailuresLock) {
        val win = authFailuresByIp[ip] ?: return@synchronized 0
        val now = System.currentTimeMillis()
        if (win.lockedUntilMs > now) {
            ((win.lockedUntilMs - now) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
    }

    private fun clearAuthFailures(ip: String) = synchronized(authFailuresLock) {
        authFailuresByIp.remove(ip)
    }

    private fun recordAuthFailure(ip: String) = synchronized(authFailuresLock) {
        val now = System.currentTimeMillis()
        var win = authFailuresByIp[ip]
        if (win == null) {
            while (authFailuresByIp.size >= MAX_AUTH_FAILURE_IPS) {
                val expiredKey = authFailuresByIp.entries.firstOrNull { (_, v) ->
                    v.lockedUntilMs in 1L..now || (v.lockedUntilMs == 0L && now - v.lastAttemptMs > 300_000L)
                }?.key
                val evictKey = expiredKey ?: authFailuresByIp.keys.firstOrNull() ?: break
                authFailuresByIp.remove(evictKey)
            }
            win = AuthFailureWindow()
            authFailuresByIp[ip] = win
        }
        win.lastAttemptMs = now
        win.failedCount++
        if (win.failedCount >= 10) {
            win.lockedUntilMs = now + 300_000L
            win.failedCount = 0
        }
    }

    private fun extractProvidedToken(
        headers: Map<String, String>,
    ): String {
        val auth = headers["authorization"].orEmpty().trim()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        headers["x-sol-token"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return ""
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
        val allowLan = prefs.getBoolean(KEY_ALLOW_LAN, false)
        val allowLocalNoAuth = prefs.getBoolean(KEY_LOCAL_NO_AUTH, false)
        val port = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        val savedToken = loadOrMigrateEncryptedToken()
        return ExternalApiState(
            enabled = enabled,
            running = false,
            port = port,
            allowLan = allowLan,
            allowLocalNoAuth = allowLocalNoAuth,
            apiToken = savedToken,
            localUrl = "http://127.0.0.1:$port",
            lanUrls = if (allowLan) discoverLanUrls(port) else emptyList(),
        )
    }

    private fun loadOrMigrateEncryptedToken(): String = synchronized(tokenLock) {
        val enc = prefs.getString(KEY_TOKEN_ENC, null)?.trim().orEmpty()
        if (enc.isNotEmpty()) {
            val decrypted = runCatching { tokenCipher.decryptStringFromBase64(enc) }.getOrNull().orEmpty()
            if (decrypted.length >= 4) {
                if (prefs.contains(KEY_TOKEN)) prefs.edit().remove(KEY_TOKEN).apply()
                tokenLoadFailed = false
                return@synchronized decrypted
            }
            // Fail closed on transient Keystore decrypt failure: preserve KEY_TOKEN_ENC untouched.
            tokenLoadFailed = true
            return@synchronized ""
        }
        val legacyPlain = prefs.getString(KEY_TOKEN, null)?.trim()?.takeIf { it.length >= 4 }
        if (legacyPlain != null) {
            val migrated = runCatching { tokenCipher.encryptStringToBase64(legacyPlain) }.getOrNull().orEmpty()
            if (migrated.isNotBlank()) {
                prefs.edit().putString(KEY_TOKEN_ENC, migrated).remove(KEY_TOKEN).apply()
            }
            tokenLoadFailed = false
            return@synchronized legacyPlain
        }
        val fresh = generateReadableToken()
        val freshEnc = runCatching { tokenCipher.encryptStringToBase64(fresh) }.getOrNull().orEmpty()
        if (freshEnc.isNotBlank()) {
            prefs.edit().putString(KEY_TOKEN_ENC, freshEnc).remove(KEY_TOKEN).apply()
        }
        tokenLoadFailed = false
        fresh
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

    private fun sendCorsPreflight(socket: Socket, allowedOrigin: String?) {
        val resp = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            if (!allowedOrigin.isNullOrBlank()) {
                append("Access-Control-Allow-Origin: ").append(allowedOrigin).append("\r\n")
                append("Vary: Origin\r\n")
                append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Authorization, Content-Type, X-Sol-Token, MCP-Protocol-Version\r\n")
            }
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
        socket.getOutputStream().flush()
    }

    private fun sendJson(
        socket: Socket,
        code: Int,
        reason: String,
        jsonBody: String,
        corsOrigin: String? = null,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            if (!corsOrigin.isNullOrBlank()) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                append("Vary: Origin\r\n")
                append("Access-Control-Allow-Headers: Authorization, Content-Type, X-Sol-Token, MCP-Protocol-Version\r\n")
            }
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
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
        private const val MAX_AUTH_FAILURE_IPS = 256
        private const val PREFS_NAME = "sol_external_api_v1"
        private const val TOKEN_CIPHER_ALIAS = "sol_external_api_token_aes_v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_ALLOW_LAN = "allow_lan"
        private const val KEY_LOCAL_NO_AUTH = "local_no_auth"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"
        private const val KEY_TOKEN_ENC = "token_enc"

        const val ACTION_EXTERNAL_RUN = "ai.sol.next.ACTION_RUN"
        const val ACTION_EXTERNAL_STOP = "ai.sol.next.ACTION_STOP"
        const val ACTION_CAR_CONNECT = "ai.sol.next.ACTION_CAR_CONNECT"

        private val parserJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val tokenRng = SecureRandom()
        // 55 unambiguous Base58-like characters -> 32 chars yields ~185 bits of cryptographic entropy.
        private const val TOKEN_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val GENERATED_TOKEN_CHARS = 32

        fun generateReadableToken(): String {
            val sb = StringBuilder("sol-")
            repeat(GENERATED_TOKEN_CHARS) {
                sb.append(TOKEN_ALPHABET[tokenRng.nextInt(TOKEN_ALPHABET.length)])
            }
            return sb.toString()
        }

        fun isLoopbackAddress(hostAddress: String): Boolean {
            val clean = hostAddress.trim().lowercase(Locale.US).removeSurrounding("[", "]")
            if (clean == "localhost" || clean == "::1" || clean == "0:0:0:0:0:0:0:1") {
                return true
            }
            val octets = clean.split('.')
            if (octets.size != 4) return false
            for (i in 0 until 4) {
                val seg = octets[i]
                if (seg.isEmpty() || seg.length > 3 || !seg.all { it in '0'..'9' }) return false
                if (seg.length > 1 && seg[0] == '0') return false
                val v = seg.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                if (i == 0 && v != 127) return false
            }
            return true
        }

        /** Only loopback browser origins are permitted for cross-origin API access (never wildcard `*`). */
        fun isSafeLoopbackOrigin(rawOrigin: String): Boolean {
            val clean = rawOrigin.trim()
            if (clean.isEmpty() || clean.equals("null", ignoreCase = true)) return false
            val parsed = runCatching { clean.toHttpUrlOrNull() }.getOrNull() ?: return false
            if (parsed.scheme != "http" && parsed.scheme != "https") return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            if (parsed.encodedPath != "/" || parsed.query != null || parsed.fragment != null) return false
            return isLoopbackAddress(parsed.host)
        }

        /**
         * Validates an outbound URL (webhook `callback_url` or cloud relay URL) against SSRF:
         * requires `https://` (or `http://` ONLY for loopback when [allowLoopback] is true),
         * forbids embedded credentials and metadata/local hostnames, resolves all DNS records,
         * and rejects loopback, RFC1918 private, link-local/metadata, CGNAT, multicast, ULA, and
         * IPv4-mapped/NAT64 IPv6 addresses. Returns `(parsedUrl, validatedAddresses)` for DNS pinning.
         */
        fun validateSafeOutboundUrl(
            rawUrl: String,
            allowLoopback: Boolean = false,
        ): Pair<HttpUrl, List<InetAddress>>? {
            val clean = rawUrl.trim()
            if (clean.isEmpty() || clean.length > 2048) return null
            val parsed = runCatching { clean.toHttpUrlOrNull() }.getOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            val host = parsed.host.trim().lowercase(Locale.US).trimEnd('.')
            if (host.isEmpty()) return null

            val hostIsLoopback = isLoopbackAddress(host)
            val schemeOk = when (parsed.scheme.lowercase(Locale.US)) {
                "https" -> true
                "http" -> allowLoopback && hostIsLoopback
                else -> false
            }
            if (!schemeOk) return null

            if (isForbiddenMetadataOrLocalHostname(host, allowLoopback)) return null

            val resolved = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return null
            if (resolved.any { isBlockedSsrfAddress(it, allowLoopback) }) return null
            return parsed to resolved
        }

        fun isSafeOutboundUrl(rawUrl: String, allowLoopback: Boolean = false): Boolean =
            validateSafeOutboundUrl(rawUrl, allowLoopback) != null

        /** Validates a local LAN desktop bridge URL: permits ONLY private RFC1918 or loopback hosts, never metadata/public hosts. */
        fun validatePrivateLanUrl(rawUrl: String): Pair<HttpUrl, List<InetAddress>>? {
            val clean = rawUrl.trim()
            if (clean.isEmpty() || clean.length > 512) return null
            val parsed = runCatching { clean.toHttpUrlOrNull() }.getOrNull() ?: return null
            if (parsed.scheme != "http" && parsed.scheme != "https") return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            val host = parsed.host.trim().lowercase(Locale.US).trimEnd('.')
            if (host.isEmpty() || host.contains("metadata") || host == "169.254.169.254") return null
            val resolved = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val allPrivateOrLoopback = resolved.all { addr ->
                if (addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) return@all false
                val ipv4 = extractIpv4Bytes(addr)
                if (ipv4 != null) {
                    val b0 = ipv4[0].toInt() and 0xFF
                    val b1 = ipv4[1].toInt() and 0xFF
                    val isLoopback = b0 == 127
                    val isRfc1918 = b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
                    isLoopback || isRfc1918
                } else {
                    addr.isLoopbackAddress || ((addr.address[0].toInt() and 0xFE) == 0xFC) // IPv6 ULA
                }
            }
            return if (allPrivateOrLoopback) parsed to resolved else null
        }

        private fun isForbiddenMetadataOrLocalHostname(host: String, allowLoopback: Boolean): Boolean {
            if (!allowLoopback && (host == "localhost" || host.endsWith(".localhost"))) return true
            if (host == "metadata.google.internal" ||
                host == "metadata.goog" ||
                host == "metadata" ||
                host == "instance-data" ||
                host.endsWith(".internal") ||
                host.endsWith(".local") ||
                host.endsWith(".home.arpa")
            ) {
                return true
            }
            return false
        }

        private fun isBlockedSsrfAddress(addr: InetAddress, allowLoopback: Boolean): Boolean {
            if (addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isSiteLocalAddress) {
                return true
            }
            if (addr.isLoopbackAddress) return !allowLoopback

            val ipv4 = extractIpv4Bytes(addr)
            if (ipv4 != null) {
                val b0 = ipv4[0].toInt() and 0xFF
                val b1 = ipv4[1].toInt() and 0xFF
                val b2 = ipv4[2].toInt() and 0xFF
                if (b0 == 0) return true // 0.0.0.0/8
                if (b0 == 10) return true // 10.0.0.0/8
                if (b0 == 100 && (b1 and 0xC0) == 64) return true // 100.64.0.0/10 CGNAT
                if (b0 == 127) return !allowLoopback // 127.0.0.0/8
                if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 cloud metadata / link-local
                if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
                if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true // IETF / TEST-NET-1
                if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
                if (b0 == 198 && b1 in 18..19) return true // 198.18.0.0/15 benchmark
                if (b0 == 198 && b1 == 51 && b2 == 100) return true // TEST-NET-2
                if (b0 == 203 && b1 == 0 && b2 == 113) return true // TEST-NET-3
                if (b0 >= 224) return true // Multicast + reserved
                return false
            }

            if (addr is Inet6Address) {
                val bytes = addr.address
                if (bytes.size != 16) return true
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 ULA
                if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
                if (b0 == 0xFF) return true // ff00::/8 multicast
                // Teredo (2001:0000::/32) & 6to4 (2002::/16) tunneling can smuggle private IPv4
                if (b0 == 0x20 && b1 == 0x02) return true
                if (b0 == 0x20 && b1 == 0x01 && (bytes[2].toInt() and 0xFF) == 0x00 && (bytes[3].toInt() and 0xFF) == 0x00) return true
                return false
            }
            return true
        }

        private fun extractIpv4Bytes(addr: InetAddress): ByteArray? {
            val raw = addr.address ?: return null
            if (raw.size == 4) return raw
            if (raw.size == 16) {
                // IPv4-mapped IPv6 ::ffff:a.b.c.d
                val isMapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                    (raw[10].toInt() and 0xFF) == 0xFF &&
                    (raw[11].toInt() and 0xFF) == 0xFF
                if (isMapped) return raw.copyOfRange(12, 16)
                // IPv4-compatible ::a.b.c.d (excluding :: and ::1)
                val isCompat = (0 until 12).all { raw[it].toInt() == 0 } &&
                    !(raw[12].toInt() == 0 && raw[13].toInt() == 0 && raw[14].toInt() == 0 && (raw[15].toInt() == 0 || raw[15].toInt() == 1))
                if (isCompat) return raw.copyOfRange(12, 16)
                // NAT64 well-known prefix 64:ff9b::/96
                val isNat64 = (raw[0].toInt() and 0xFF) == 0x00 &&
                    (raw[1].toInt() and 0xFF) == 0x64 &&
                    (raw[2].toInt() and 0xFF) == 0xFF &&
                    (raw[3].toInt() and 0xFF) == 0x9B &&
                    (4 until 12).all { raw[it].toInt() == 0 }
                if (isNat64) return raw.copyOfRange(12, 16)
            }
            return null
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
            "mcp" -> buildJsonObject {
                put("name","Sol Next")
                put("transport","streamable-http")
                put("url","$localUrl/mcp")
                put("headers",buildJsonObject {put("Authorization","Bearer $token")})
            }.toString()
            "openapi" -> """curl '${localUrl.replace("'","'\"'\"'")}/openapi.json' \
  -H 'Authorization: Bearer ${token.replace("'","'\"'\"'")}'"""
            "curl" -> """# 本机安全 POST 调用（需携带令牌）：
curl -X POST "$localUrl/v1/run" \
  -H "Authorization: Bearer $token" \
  -H "Content-Type: application/json" \
  -d '{"q":"帮我查明天北京天气","sync":true}'

# 电脑局域网调用（带令牌）：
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
 * Internal Android BroadcastReceiver (`android:exported="false"` in AndroidManifest.xml)
 * requiring an enabled external API bridge and a valid constant-time verified API token.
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

        // Require interface enabled AND explicit constant-time verified token (never no-auth via broadcast)
        if (!api.isEnabled()) return
        val authorized = api.verifyToken(token, isLoopback = false)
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
