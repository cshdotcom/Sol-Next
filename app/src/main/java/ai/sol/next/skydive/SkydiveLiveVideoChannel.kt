/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.core.net.SolProviderGateway as Gateway
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Real-Time Multimodal Video-Frame Stream Protocol & WebSocket Channel (`Track 1`).
 *
 * Replicates WebRTC-grade continuous live screen frame streaming + real-time phone-control tool calls
 * directly against open live-stream model APIs — **ZERO ChatGPT official login & ZERO relay server**:
 *  - **Gemini Live API** (`BidiGenerateContent` WebSocket): pushes adaptive `1–2 FPS` change-driven
 *    JPEG video frames (`realtimeInput.mediaChunks`) + spatial context + live `toolCall` execution.
 *  - **OpenAI / Qwen-Omni / GLM Realtime** (`wss://.../realtime?model=...`): pushes rotating live
 *    `input_image` frames + live `function_call` execution.
 *
 * Always falls back seamlessly to Track 2+3 (`UniversalSkydiveModelSession` + `SkydiveLiveFrameRing`)
 * if the endpoint does not support WebSocket live streaming or if the socket drops.
 */
internal enum class LiveVideoBackend(val labelZh: String) {
    GEMINI_LIVE("Gemini 实时帧流"),
    OPENAI_REALTIME("Realtime 实时帧流"),
}

internal sealed interface LiveServerEvent {
    data object SetupComplete : LiveServerEvent
    data class TextDelta(val text: String) : LiveServerEvent
    data class ToolCall(
        val callId: String,
        val name: String,
        val argsJson: String,
    ) : LiveServerEvent
    data object TurnComplete : LiveServerEvent
    data class Error(val message: String) : LiveServerEvent
}

internal object SkydiveLiveVideoProtocol {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val GEMINI_LIVE_MODEL_RE = Regex(
        """^(?:models/)?gemini-(?:2\.0-flash-exp|2\.[0-9]+-flash-(?:live|native-audio)[\w.-]*|live-[\w.-]+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val OPENAI_REALTIME_MODEL_RE = Regex(
        """^(?:gpt-realtime[\w.-]*|gpt-4o-(?:mini-)?realtime[\w.-]*|qwen[\w.-]*omni[\w.-]*realtime[\w.-]*|glm[\w.-]*realtime[\w.-]*)$""",
        RegexOption.IGNORE_CASE,
    )

    const val TOOL_NAME = "phone_action"
    const val MIN_DYNAMIC_FRAME_INTERVAL_MS = 500L        // up to 2 FPS idle watch
    const val MIN_ACTIVE_TURN_FRAME_INTERVAL_MS = 333L    // up to 3 FPS while actively executing/speaking
    const val MIN_MAJOR_SCENE_FRAME_INTERVAL_MS = 180L    // instant push on page/app jump
    const val MAX_STATIC_HEARTBEAT_MS = 4_000L            // refresh once per 4s if active turn & screen changed slightly
    const val MAX_SOCKET_QUEUE_BYTES = 512L * 1024L

    fun detectBackend(protocol: String, baseUrl: String, model: String): LiveVideoBackend? {
        val cleanModel = model.trim()
        val cleanProto = protocol.trim().lowercase(Locale.ROOT)
        val cleanUrl = baseUrl.trim().lowercase(Locale.ROOT)
        if (cleanModel.isEmpty()) return null
        val isGeminiHost = cleanProto == Gateway.PROTO_GEMINI || "generativelanguage.googleapis.com" in cleanUrl
        if (isGeminiHost && GEMINI_LIVE_MODEL_RE.matches(cleanModel)) {
            return LiveVideoBackend.GEMINI_LIVE
        }
        val isOpenAiFamily = cleanProto in setOf(
            "", "auto", Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES, "newapi", "sub2api",
        )
        if (isOpenAiFamily && OPENAI_REALTIME_MODEL_RE.matches(cleanModel)) {
            return LiveVideoBackend.OPENAI_REALTIME
        }
        return null
    }

    /**
     * Resolves a validated HTTPS (OkHttp WS upgrade) URL + auth headers.
     * Never allows plaintext non-HTTPS remote URLs, userinfo, fragments, or header-breaking keys.
     */
    fun buildEndpointUrl(
        backend: LiveVideoBackend,
        baseUrl: String,
        apiKey: String,
        model: String,
    ): Pair<String, Map<String, String>>? {
        val key = apiKey.trim()
        val cleanModel = model.trim()
        if (key.isEmpty() || cleanModel.isEmpty()) return null
        if (key.any { it.isISOControl() || it == '\r' || it == '\n' }) return null
        val raw = baseUrl.trim().trimEnd('/')
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.rawFragment != null || uri.host.isNullOrBlank()) return null
        val parsed = raw.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null

        return when (backend) {
            LiveVideoBackend.GEMINI_LIVE -> {
                val url = parsed.newBuilder()
                    .encodedPath("/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
                    .query(null)
                    .addQueryParameter("key", key)
                    .build()
                    .toString()
                url to emptyMap()
            }
            LiveVideoBackend.OPENAI_REALTIME -> {
                val trimmedPath = parsed.encodedPath.trimEnd('/')
                    .removeSuffix("/chat/completions")
                    .removeSuffix("/responses")
                    .removeSuffix("/realtime")
                val nextPath = when {
                    trimmedPath.isEmpty() || trimmedPath == "/" -> "/v1/realtime"
                    trimmedPath.endsWith("/v1") -> "$trimmedPath/realtime"
                    else -> "$trimmedPath/realtime"
                }
                val url = parsed.newBuilder()
                    .encodedPath(nextPath)
                    .query(null)
                    .addQueryParameter("model", cleanModel)
                    .build()
                    .toString()
                url to mapOf("Authorization" to "Bearer $key")
            }
        }
    }

    // Reserve the socket for voice and tool receipts when it is already congested.
    // A drained Realtime connection can deliver the next active scene earlier.
    fun minFrameInterval(major: Boolean, active: Boolean, realtime: Boolean, buffered: Long): Long = when {
        active && realtime && buffered == 0L -> if (major) 120L else 200L
        major -> MIN_MAJOR_SCENE_FRAME_INTERVAL_MS
        active -> MIN_ACTIVE_TURN_FRAME_INTERVAL_MS
        else -> MIN_DYNAMIC_FRAME_INTERVAL_MS
    }

    /** A small checkmark or button can occupy just one cell. Keep the last
     * change of an active turn even if no further display event is produced. */
    fun observesChange(cells: Int, major: Boolean, active: Boolean) =
        major || cells >= 2 || active && cells == 1

    fun shouldPushFrame(
        nowMs: Long,
        lastPushedAtMs: Long,
        lastPushedEpoch: Long,
        frameEpoch: Long,
        diffCells: Int,
        majorChange: Boolean,
        queueBytes: Long,
        turnActive: Boolean,
        realtime: Boolean = false,
    ): Boolean {
        if (queueBytes >= MAX_SOCKET_QUEUE_BYTES) return false
        if (frameEpoch <= 0L) return false
        if (lastPushedAtMs <= 0L) return true // first frame establishes live visual state immediately
        val elapsed = (nowMs - lastPushedAtMs).coerceAtLeast(0L)
        if (frameEpoch <= lastPushedEpoch) return false
        if (observesChange(diffCells, majorChange, turnActive) &&
            elapsed >= minFrameInterval(majorChange, turnActive, realtime, queueBytes)) return true
        return turnActive && elapsed >= MAX_STATIC_HEARTBEAT_MS
    }

    fun buildSetupMessage(backend: LiveVideoBackend, model: String, systemPrompt: String): String {
        val toolSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("type") {
                    put("type", "string")
                    put("description", "click|double_click|long_press|drag|scroll|pinch|type_text|press_key|open_app|open_url|back|home|recents|spotlight|wait|codex_handoff|done|need_user")
                }
                putJsonObject("element") { put("type", "integer") }
                putJsonObject("target") { put("type", "string") }
                putJsonObject("x") { put("type", "integer") }
                putJsonObject("y") { put("type", "integer") }
                putJsonObject("to_x") { put("type", "integer") }
                putJsonObject("to_y") { put("type", "integer") }
                putJsonObject("direction") { put("type", "string") }
                putJsonObject("text") { put("type", "string") }
                putJsonObject("key") { put("type", "string") }
                putJsonObject("clear") { put("type", "boolean") }
                putJsonObject("submit") { put("type", "boolean") }
                putJsonObject("label") { put("type", "string") }
                putJsonObject("say") { put("type", "string") }
            }
            putJsonArray("required") { add(JsonPrimitive("type")) }
        }
        return when (backend) {
            LiveVideoBackend.GEMINI_LIVE -> {
                val modelRef = if (model.startsWith("models/")) model else "models/$model"
                buildJsonObject {
                    putJsonObject("setup") {
                        put("model", modelRef)
                        putJsonObject("generationConfig") {
                            putJsonArray("responseModalities") { add(JsonPrimitive("TEXT")) }
                        }
                        putJsonObject("systemInstruction") {
                            putJsonArray("parts") {
                                add(buildJsonObject { put("text", systemPrompt) })
                            }
                        }
                        putJsonArray("tools") {
                            add(buildJsonObject {
                                putJsonArray("functionDeclarations") {
                                    add(buildJsonObject {
                                        put("name", TOOL_NAME)
                                        put("description", "Execute one verified action on the live Android virtual screen.")
                                        put("parameters", toolSchema)
                                    })
                                }
                            })
                        }
                    }
                }.toString()
            }
            LiveVideoBackend.OPENAI_REALTIME -> {
                buildJsonObject {
                    put("type", "session.update")
                    putJsonObject("session") {
                        put("type", "realtime")
                        put("instructions", systemPrompt)
                        putJsonArray("output_modalities") { add(JsonPrimitive("text")) }
                        putJsonArray("tools") {
                            add(buildJsonObject {
                                put("type", "function")
                                put("name", TOOL_NAME)
                                put("description", "Execute one verified action on the live Android virtual screen.")
                                put("parameters", toolSchema)
                            })
                        }
                        put("tool_choice", "auto")
                    }
                }.toString()
            }
        }
    }

    fun buildVideoFrameMessage(
        backend: LiveVideoBackend,
        jpegBase64: String,
        frameEpoch: Long,
    ): String = when (backend) {
        LiveVideoBackend.GEMINI_LIVE -> buildJsonObject {
            putJsonObject("realtimeInput") {
                putJsonArray("mediaChunks") {
                    add(buildJsonObject {
                        put("mimeType", "image/jpeg")
                        put("data", jpegBase64)
                    })
                }
            }
        }.toString()
        LiveVideoBackend.OPENAI_REALTIME -> buildJsonObject {
            put("type", "conversation.item.create")
            putJsonObject("item") {
                put("type", "message")
                put("role", "user")
                putJsonArray("content") {
                    add(buildJsonObject {
                        put("type", "input_text")
                        put("text", "[LIVE_FRAME #$frameEpoch]")
                    })
                    add(buildJsonObject {
                        put("type", "input_image")
                        put("image_url", "data:image/jpeg;base64,$jpegBase64")
                    })
                }
            }
        }.toString()
    }

    fun buildUserTurnMessage(
        backend: LiveVideoBackend,
        promptText: String,
    ): String = when (backend) {
        LiveVideoBackend.GEMINI_LIVE -> buildJsonObject {
            putJsonObject("clientContent") {
                putJsonArray("turns") {
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", promptText) })
                        }
                    })
                }
                put("turnComplete", true)
            }
        }.toString()
        LiveVideoBackend.OPENAI_REALTIME -> buildJsonObject {
            put("type", "conversation.item.create")
            putJsonObject("item") {
                put("type", "message")
                put("role", "user")
                putJsonArray("content") {
                    add(buildJsonObject {
                        put("type", "input_text")
                        put("text", promptText)
                    })
                }
            }
        }.toString()
    }

    fun buildResponseCreateMessage(): String = buildJsonObject {
        put("type", "response.create")
    }.toString()

    fun buildToolResponseMessages(
        backend: LiveVideoBackend,
        calls: List<LiveServerEvent.ToolCall>,
        ok: Boolean,
        detail: String,
        frameEpoch: Long,
    ): List<String> {
        fun result(index: Int) = buildJsonObject {
            put("ok", index == 0 && ok)
            // Include the new numbered screen for grounding the continuation.
            put("detail", if (index == 0) detail.take(12_000) else "not_executed: replan from the latest screen")
            put("frame_epoch", frameEpoch)
        }
        return when (backend) {
            LiveVideoBackend.GEMINI_LIVE -> listOf(buildJsonObject {
                putJsonObject("toolResponse") {
                    putJsonArray("functionResponses") {
                        calls.forEachIndexed { index, call ->
                            add(buildJsonObject {
                                put("id", call.callId)
                                put("name", call.name)
                                put("response", result(index))
                            })
                        }
                    }
                }
            }.toString())
            LiveVideoBackend.OPENAI_REALTIME -> calls.mapIndexed { index, call ->
                buildJsonObject {
                    put("type", "conversation.item.create")
                    putJsonObject("item") {
                        put("type", "function_call_output")
                        put("call_id", call.callId)
                        put("output", result(index).toString())
                    }
                }.toString()
            }
        }
    }

    /** Parses incoming Gemini Live or OpenAI/Qwen/GLM Realtime JSON frames into unified [LiveServerEvent]s. */
    fun parseServerEvent(backend: LiveVideoBackend, rawJson: String): List<LiveServerEvent> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LiveServerEvent>()
        when (backend) {
            LiveVideoBackend.GEMINI_LIVE -> {
                if ("setupComplete" in root) out += LiveServerEvent.SetupComplete
                root["error"]?.let { err ->
                    val msg = runCatching { err.jsonObject["message"]?.jsonPrimitive?.content }.getOrNull() ?: "Gemini Live error"
                    out += LiveServerEvent.Error(msg)
                }
                val toolCalls = runCatching { root["toolCall"]?.jsonObject?.get("functionCalls")?.jsonArray }.getOrNull()
                if (toolCalls != null) {
                    for (el in toolCalls) {
                        val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                        val id = obj["id"]?.jsonPrimitive?.content.orEmpty().ifBlank { "call_${System.nanoTime()}" }
                        val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                        val args = obj["args"]?.toString().orEmpty().ifBlank { "{}" }
                        if (name.isNotBlank()) out += LiveServerEvent.ToolCall(id, name, args)
                    }
                }
                val sc = runCatching { root["serverContent"]?.jsonObject }.getOrNull()
                if (sc != null) {
                    val parts = runCatching { sc["modelTurn"]?.jsonObject?.get("parts")?.jsonArray }.getOrNull()
                    if (parts != null) {
                        for (p in parts) {
                            val txt = runCatching { p.jsonObject["text"]?.jsonPrimitive?.content }.getOrNull()
                            if (!txt.isNullOrEmpty()) out += LiveServerEvent.TextDelta(txt)
                        }
                    }
                    if (runCatching { sc["turnComplete"]?.jsonPrimitive?.content == "true" }.getOrDefault(false)) {
                        out += LiveServerEvent.TurnComplete
                    }
                }
            }
            LiveVideoBackend.OPENAI_REALTIME -> {
                val type = runCatching { root["type"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
                when (type) {
                    "session.updated", "session.created" -> out += LiveServerEvent.SetupComplete
                    "response.output_text.delta", "response.text.delta" -> {
                        val delta = runCatching { root["delta"]?.jsonPrimitive?.content }.getOrNull()
                        if (!delta.isNullOrEmpty()) out += LiveServerEvent.TextDelta(delta)
                    }
                    "response.function_call_arguments.done" -> {
                        val id = runCatching { root["call_id"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
                        val name = runCatching { root["name"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
                        val args = runCatching { root["arguments"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
                        if (id.isNotBlank() && name.isNotBlank()) out += LiveServerEvent.ToolCall(id, name, args)
                    }
                    "response.done" -> {
                        val response = root["response"] as? JsonObject
                        val status = (response?.get("status") as? JsonPrimitive)?.content
                        if (status != null && status != "completed") {
                            out += LiveServerEvent.Error("Realtime response $status")
                        } else {
                            // Some servers only include names and arguments in the final output.
                            for (item in response?.get("output") as? JsonArray ?: emptyList()) {
                                val obj = item as? JsonObject ?: continue
                                if ((obj["type"] as? JsonPrimitive)?.content != "function_call") continue
                                val id = (obj["call_id"] as? JsonPrimitive)?.content ?: continue
                                val name = (obj["name"] as? JsonPrimitive)?.content ?: continue
                                val args = (obj["arguments"] as? JsonPrimitive)?.content.orEmpty()
                                out += LiveServerEvent.ToolCall(id, name, args)
                            }
                            out += LiveServerEvent.TurnComplete
                        }
                    }
                    "error" -> {
                        val msg = runCatching { root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }.getOrNull()
                            ?: "Realtime error"
                        out += LiveServerEvent.Error(msg)
                    }
                }
            }
        }
        return out
    }

    /** Converts a tool call's JSON arguments directly into a [SolUniversalSkydiveEngine.StepDecision]. */
    fun toolCallToDecision(argsJson: String): SolUniversalSkydiveEngine.StepDecision? {
        val obj = runCatching { JSONObject(argsJson) }.getOrNull() ?: return null
        val wrapped = JSONObject()
            .put("say", obj.optString("say", ""))
            .put("label", obj.optString("label", ""))
            .put("action", obj)
        return SolUniversalSkydiveEngine.parseDecision(wrapped.toString())
    }
}

/**
 * Live WebSocket client for Track 1 continuous video-frame input (Gemini Live / OpenAI / Qwen-Omni / GLM Realtime).
 * Keeps zero-overhead idle posture when screen is static and pushes change-driven 540p JPEG frames up to 2 FPS.
 */
internal data class LiveTurnResult(
    val text: String,
    val toolCalls: List<LiveServerEvent.ToolCall>,
)

internal class SkydiveLiveVideoChannel(
    val backend: LiveVideoBackend,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val systemPrompt: String,
    private val webSocketFactory: WebSocket.Factory? = null,
    private val onEvent: (LiveServerEvent) -> Unit = {},
) : AutoCloseable {

    companion object {
        private const val TAG = "SkydiveLiveVideo"
        private val sharedHttp by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // persistent bidirectional WebSocket
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
    }

    private class PendingTurn(
        val onTextDelta: (String) -> Unit,
        val done: CompletableDeferred<LiveTurnResult?> = CompletableDeferred(),
    ) {
        val text = StringBuilder()
        val toolCalls = mutableListOf<LiveServerEvent.ToolCall>()
    }

    private val connecting = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val readyFlag = AtomicBoolean(false)
    private val socketRef = AtomicReference<WebSocket?>(null)
    private val setupReady = CompletableDeferred<Boolean>()
    private val activeTurnRef = AtomicReference<PendingTurn?>(null)
    private val lastPushedAtMs = AtomicLong(0L)
    private val lastPushedEpoch = AtomicLong(-1L)

    val isReady: Boolean get() = !closed.get() && readyFlag.get() && socketRef.get() != null
    val pushedFrameCount = AtomicLong(0L)

    suspend fun connect(timeoutMs: Long = 6_000L): Boolean {
        if (closed.get() || !connecting.compareAndSet(false, true)) return false
        val endpoint = SkydiveLiveVideoProtocol.buildEndpointUrl(backend, baseUrl, apiKey, model) ?: return false
        val reqBuilder = Request.Builder().url(endpoint.first)
        endpoint.second.forEach { (k, v) -> reqBuilder.header(k, v) }
        val ws = runCatching {
            (webSocketFactory ?: sharedHttp).newWebSocket(
                reqBuilder.build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (closed.get()) {
                            webSocket.cancel()
                            return
                        }
                        val setup = SkydiveLiveVideoProtocol.buildSetupMessage(backend, model, systemPrompt)
                        if (!webSocket.send(setup)) {
                            setupReady.complete(false)
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (closed.get()) return
                        // One frame may contain a whole batch. Never deliver its tail to a new waiter.
                        val turn = activeTurnRef.get()
                        val events = runCatching { SkydiveLiveVideoProtocol.parseServerEvent(backend, text) }
                            .getOrElse { listOf(LiveServerEvent.Error("Invalid live event")) }
                        var complete = false
                        for (ev in events) {
                            when (ev) {
                                is LiveServerEvent.SetupComplete -> {
                                    readyFlag.set(true)
                                    setupReady.complete(true)
                                }
                                is LiveServerEvent.TextDelta -> if (turn != null) {
                                    turn.text.append(ev.text)
                                    runCatching { turn.onTextDelta(turn.text.toString()) }
                                }
                                is LiveServerEvent.ToolCall -> if (turn != null) {
                                    if (turn.toolCalls.none { it.callId == ev.callId }) turn.toolCalls += ev
                                    if (backend == LiveVideoBackend.GEMINI_LIVE) complete = true
                                }
                                is LiveServerEvent.TurnComplete -> complete = true
                                is LiveServerEvent.Error -> close()
                            }
                            runCatching { onEvent(ev) }
                        }
                        if (complete && turn != null && activeTurnRef.get() === turn) {
                            turn.done.complete(LiveTurnResult(turn.text.toString(), turn.toolCalls.toList()))
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (closed.get()) return
                        // Gemini Live may send UTF-8 JSON payloads inside binary WebSocket frames!
                        onMessage(webSocket, bytes.utf8())
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "${backend.name} socket failure: ${t.javaClass.simpleName}")
                        readyFlag.set(false)
                        setupReady.complete(false)
                        activeTurnRef.getAndSet(null)?.done?.complete(null)
                        if (!closed.get()) runCatching { onEvent(LiveServerEvent.Error(t.javaClass.simpleName)) }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        readyFlag.set(false)
                        setupReady.complete(false)
                        activeTurnRef.getAndSet(null)?.done?.complete(null)
                    }
                },
            )
        }.getOrNull() ?: return false
        socketRef.set(ws)
        if (closed.get()) {
            socketRef.getAndSet(null)?.cancel()
            return false
        }
        var connected = false
        try {
            connected = withTimeoutOrNull(timeoutMs) { setupReady.await() } == true && isReady
            return connected
        } finally {
            if (!connected) close()
        }
    }

    fun needsHeartbeat(now: Long, active: Boolean): Boolean {
        val at = lastPushedAtMs.get()
        return at <= 0L || active && now - at >= SkydiveLiveVideoProtocol.MAX_STATIC_HEARTBEAT_MS
    }

    /** A single scene change can arrive during the pacing interval with no
     * subsequent frame. Keep that change until due, not a copy of the image. */
    fun remainingFrameDelay(nowMs: Long, frameEpoch: Long, cells: Int, major: Boolean, active: Boolean): Long {
        val last = lastPushedAtMs.get()
        if (last <= 0L || frameEpoch <= lastPushedEpoch.get()) return 0L
        if (!SkydiveLiveVideoProtocol.observesChange(cells, major, active)) return 0L
        val interval = SkydiveLiveVideoProtocol.minFrameInterval(
            major, active, backend == LiveVideoBackend.OPENAI_REALTIME, socketRef.get()?.queueSize() ?: 0L,
        )
        return (interval - (nowMs - last).coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /** Pushes a live JPEG video frame ONLY when change/pacing policy approves (0 waste on static screens). */
    // Only serializes competing video producers (connection bootstrap and
    // monitor). Audio, tool receipts, cancellation and socket reads never wait.
    @Synchronized fun maybePushFrame(
        nowMs: Long,
        frameEpoch: Long,
        diffCells: Int,
        majorChange: Boolean,
        turnActive: Boolean,
        eligible: () -> Boolean = { true },
        onBackpressure: () -> Unit = {},
        jpegBase64Supplier: () -> String?,
    ): Boolean {
        val ws = socketRef.get() ?: return false
        if (!isReady || !eligible()) return false
        val buffered = ws.queueSize()
        if (buffered >= SkydiveLiveVideoProtocol.MAX_SOCKET_QUEUE_BYTES) {
            onBackpressure()
            return false
        }
        val allowed = SkydiveLiveVideoProtocol.shouldPushFrame(
            nowMs = nowMs,
            lastPushedAtMs = lastPushedAtMs.get(),
            lastPushedEpoch = lastPushedEpoch.get(),
            frameEpoch = frameEpoch,
            diffCells = diffCells,
            majorChange = majorChange,
            queueBytes = buffered,
            turnActive = turnActive,
            realtime = backend == LiveVideoBackend.OPENAI_REALTIME,
        )
        if (!allowed) {
            // A tool receipt may have changed the pacing interval since the worker woke.
            if (remainingFrameDelay(nowMs, frameEpoch, diffCells, majorChange, turnActive) > 0L) onBackpressure()
            return false
        }
        val jpeg = jpegBase64Supplier()?.takeIf { it.isNotEmpty() } ?: return false
        if (!isReady || socketRef.get() !== ws || !eligible()) return false
        val payload = SkydiveLiveVideoProtocol.buildVideoFrameMessage(backend, jpeg, frameEpoch)
        if (!isReady || socketRef.get() !== ws || !eligible()) return false
        if (ws.queueSize() >= SkydiveLiveVideoProtocol.MAX_SOCKET_QUEUE_BYTES) {
            onBackpressure()
            return false
        }
        val sent = runCatching { ws.send(payload) }.getOrDefault(false)
        if (sent) {
            lastPushedAtMs.set(nowMs)
            lastPushedEpoch.set(frameEpoch)
            pushedFrameCount.incrementAndGet()
        }
        return sent
    }

    /** A canceled or timed out exchange leaves uncorrelated events in flight. Retire that socket
     * before releasing its waiter so the next goal can never inherit those events. */
    private suspend fun exchange(
        timeoutMs: Long,
        onTextDelta: (String) -> Unit,
        send: (WebSocket) -> Boolean,
    ): LiveTurnResult? {
        currentCoroutineContext().ensureActive()
        val ws = socketRef.get() ?: return null
        val turn = PendingTurn(onTextDelta)
        if (!isReady || !activeTurnRef.compareAndSet(null, turn)) return null
        var result: LiveTurnResult? = null
        try {
            if (!isReady || !runCatching { send(ws) }.getOrDefault(false)) return null
            result = withTimeoutOrNull(timeoutMs) { turn.done.await() }
            return result
        } finally {
            if (result == null) close()
            activeTurnRef.compareAndSet(turn, null)
        }
    }

    suspend fun executeTurn(
        promptText: String,
        timeoutMs: Long = 16_000L,
        onTextDelta: (String) -> Unit = {},
    ): LiveTurnResult? = exchange(timeoutMs, onTextDelta) { ws ->
        ws.send(SkydiveLiveVideoProtocol.buildUserTurnMessage(backend, promptText)) &&
            (backend != LiveVideoBackend.OPENAI_REALTIME || ws.send(SkydiveLiveVideoProtocol.buildResponseCreateMessage()))
    }

    /** Only the first action can use this observation. Explicitly decline every remaining call. */
    private fun sendOutputs(
        ws: WebSocket,
        calls: List<LiveServerEvent.ToolCall>,
        ok: Boolean,
        detail: String,
        frameEpoch: Long,
    ): Boolean {
        if (calls.isEmpty()) return false
        return SkydiveLiveVideoProtocol.buildToolResponseMessages(backend, calls, ok, detail, frameEpoch)
            .all { ws.send(it) }
    }

    suspend fun awaitAfterToolResponse(
        calls: List<LiveServerEvent.ToolCall>,
        ok: Boolean,
        detail: String,
        frameEpoch: Long,
        timeoutMs: Long = 16_000L,
        onTextDelta: (String) -> Unit = {},
    ): LiveTurnResult? = exchange(timeoutMs, onTextDelta) { ws ->
        sendOutputs(ws, calls, ok, detail, frameEpoch) &&
            (backend != LiveVideoBackend.OPENAI_REALTIME || ws.send(SkydiveLiveVideoProtocol.buildResponseCreateMessage()))
    }

    /** No response.create for terminal actions. Gemini can auto-continue, so flush and retire it. */
    fun finishTools(calls: List<LiveServerEvent.ToolCall>, ok: Boolean, detail: String, frameEpoch: Long) {
        if (calls.isEmpty()) return
        val ws = socketRef.get() ?: return
        if (!isReady || !runCatching { sendOutputs(ws, calls, ok, detail, frameEpoch) }.getOrDefault(false)) {
            close()
        } else if (backend == LiveVideoBackend.GEMINI_LIVE && closed.compareAndSet(false, true)) {
            readyFlag.set(false)
            socketRef.getAndSet(null)?.let { if (!it.close(1000, "Goal ended")) it.cancel() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        readyFlag.set(false)
        setupReady.complete(false)
        activeTurnRef.getAndSet(null)?.done?.complete(null)
        runCatching { socketRef.getAndSet(null)?.cancel() }
    }
}
