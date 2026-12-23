package ai.sol.next.dsh

import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString

/** A client belongs to one local Host process. Never follow redirects or retry a mutation. */
internal class DshClient(baseUrl: String, private val token: String) : Closeable {
    private val base = requireNotNull(baseUrl.toHttpUrlOrNull()) { "Invalid DSH address" }.also {
        require(it.host == "127.0.0.1" && it.scheme == "http" && it.username.isEmpty() &&
            it.password.isEmpty() && it.encodedPath == "/" && it.query == null && it.fragment == null &&
            token.isNotBlank()) { "Expected the local DSH Host" }
    }
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS).build()
    private val authentication = Mutex()
    private var cookie: String? = null
    private val closed = AtomicBoolean()
    private val submit = Mutex()
    private class Turn {
        val frames = Channel<String>(256)
        @Volatile var socket: WebSocket? = null
        @Volatile var stopping = false
        @Volatile var relay: DshModelRelay? = null
        val stopDeadline = CompletableDeferred<Unit>()
        var session: String? = null
        var submitted = false
        var cancellationAccepted = false
        var ended = false
    }
    @Volatile private var current: Turn? = null

    private fun id() = UUID.randomUUID().toString()
    private fun invalid(): Nothing = throw IOException("Invalid DSH Host response")
    private fun JsonObject.text(key: String): String =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
    private fun JsonObject.objectAt(key: String) = get(key) as? JsonObject ?: invalid()
    private fun JsonObject.arrayAt(key: String) = get(key) as? JsonArray ?: invalid()
    private fun decode(raw: String): JsonObject = try {
        Json.parseToJsonElement(raw).jsonObject
    } catch (_: IllegalArgumentException) {
        invalid()
    }
    private fun args(body: JsonObjectBuilder.() -> Unit) = buildJsonObject { putJsonObject("request", body) }

    private suspend fun auth(): String = authentication.withLock {
        check(!closed.get()) { "DSH client closed" }
        cookie?.let { return@withLock it }
        val url = base.newBuilder().addQueryParameter("token", token).build()
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.code !in setOf(302, 303)) throw IOException("DSH login failed (HTTP ${response.code})")
            val issued = Cookie.parseAll(base, response.headers).firstOrNull {
                it.name.startsWith("dsh-auth-") && it.value.isNotBlank() && it.matches(base)
            } ?: throw IOException("DSH authentication cookie missing")
            (issued.name + "=" + issued.value).also { cookie = it }
        }
    }

    private suspend fun rpc(method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        val key = id()
        val payload = buildJsonObject {
            put("type", "client-request")
            put("method", method)
            put("rpcId", key)
            putJsonObject("payload") { put("args", params) }
        }
        val request = Request.Builder().url(base.newBuilder().addPathSegments("api/$method").build())
            .header("Cookie", auth())
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        currentCoroutineContext().ensureActive()
        http.newCall(request).execute().use { response ->
            if (response.code != 200) throw IOException("DSH $method (HTTP ${response.code})")
            val body = response.body ?: invalid()
            if (body.source().request(16L * 1024 * 1024 + 1)) invalid()
            val frame = decode(body.string())
            if (frame.text("type") != "server-response" || frame.text("rpcId") != key) invalid()
            val result = frame.objectAt("result")
            if (result["ok"] != JsonPrimitive(true)) {
                // Host diagnostics can contain full prompts, provider URLs, or credentials.
                throw IOException("DSH $method rejected")
            }
            return result["value"] as? JsonObject ?: buildJsonObject {}
        }
    }

    suspend fun sessions(): Int = withContext(Dispatchers.IO) {
        rpc("session/list", buildJsonObject { putJsonObject("_request") {} }).arrayAt("items").size
    }

    suspend fun models(): String = withContext(Dispatchers.IO) {
        rpc("session/modelCatalog").arrayAt("groups").flatMap { value ->
            val group = value.jsonObject
            group.arrayAt("models").map { group.text("id") + "/" + it.jsonObject.text("id") }
        }.joinToString("\n")
    }

    private suspend fun updateProvider(relay: DshModelRelay, enable: Boolean) {
        val ns = rpc("settings/describe").arrayAt("namespaces")
            .map { it.jsonObject }.single { it["ns"] == JsonPrimitive("llm-pi-ai") }
        val previous = (ns.objectAt("value")["providers"] as? JsonObject)?.get(relay.provider)
        if (enable) check(previous == null)
        else if ((previous as? JsonObject)?.get("baseURL") != JsonPrimitive(relay.url)) return
        rpc("settings/mutate", buildJsonObject {
            put("ns", "llm-pi-ai")
            put("expectedRevision", ns.getValue("revision"))
            putJsonArray("ops") {
                addJsonObject {
                    put("op", if (enable) "set" else "unset")
                    putJsonArray("path") { add("providers"); add(relay.provider) }
                    if (enable) putJsonObject("value") {
                        put("displayName", "Sol Next")
                        put("api", "openai-completions")
                        put("baseURL", relay.url)
                        put("apiKeyEnv", relay.ref)
                        putJsonArray("models") { addJsonObject { put("id", relay.model) } }
                        putJsonObject("retryPolicy") { put("mode", "normal"); put("maxRetries", 0) }
                    }
                }
            }
        })
    }

    /** Acceptance is not a terminal event. run() stays subscribed until the Host reports turn/end. */
    suspend fun cancel(): Boolean = withContext(Dispatchers.IO) {
        val turn = current ?: return@withContext false
        submit.withLock {
            if (turn !== current || turn.ended) return@withLock false
            if (turn.stopping) return@withLock turn.cancellationAccepted
            turn.stopping = true
            turn.stopDeadline.complete(Unit)
            turn.relay?.stopAccepting()
            if (!turn.submitted) {
                turn.relay?.close()
                turn.frames.cancel(CancellationException("DSH stopped before dispatch"))
                turn.cancellationAccepted = true
                return@withLock true
            }
            // A premature SSE disconnect is reported as a model failure by the Host.
            // Let it mark the turn aborted before tearing down the active model transport.
            try {
                val result = rpc("session/cancel", args { put("sessionId", turn.session) })
                turn.cancellationAccepted = result["accepted"] == JsonPrimitive(true)
                turn.cancellationAccepted
            } finally {
                turn.relay?.close()
            }
        }
    }

    suspend fun run(
        goal: String,
        model: String = "",
        relay: DshModelRelay? = null,
        onDelta: (String) -> Unit = {},
        approve: suspend (tool: String, reason: String) -> Boolean = { _, _ -> false },
        onEvent: (String) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        require(goal.isNotBlank())
        val turn = Turn().also { it.relay = relay }
        submit.withLock {
            check(!closed.get() && current == null) { "DSH client unavailable or busy" }
            current = turn
        }
        val watchdog = launch {
            turn.stopDeadline.await()
            delay(15_000)
            turn.frames.close(IOException("DSH stop unconfirmed"))
        }
        try {
            if (relay != null) {
                rpc("credentials/set", buildJsonObject {
                    put("ref", relay.ref)
                    put("value", relay.capability)
                })
                updateProvider(relay, true)
                if (turn.stopping) throw CancellationException("DSH stopped before dispatch")
            }
            val session = rpc("session/create", args { put("agentPreset", "sol-studio") }).text("sessionId")
            turn.session = session
            if (turn.stopping) throw CancellationException("DSH stopped before dispatch")
            if (relay != null || model.isNotBlank()) {
                val route = relay?.provider ?: "sol-studio"
                val target = relay?.model ?: model
                val selection = rpc("session/selectModel", args {
                    put("sessionId", session)
                    put("provider", route)
                    put("model", target)
                }).objectAt("selected")
                if (selection.text("provider") != route || selection.text("model") != target) {
                    throw IOException("DSH selected an unexpected model")
                }
            }
            val events = id()
            val follow = id()
            val socket = connect(turn, events)
            turn.socket = socket
            val clientId = withTimeout(12_000) {
                val ready = next(turn)
                val value = ready.objectAt("value")
                if (ready.text("streamId") != events || value.text("type") != "ready") invalid()
                open(socket, follow, "session/follow", args {
                    put("assistantStream", true)
                    putJsonObject("address") { put("kind", "session"); put("sessionId", session) }
                })
                var snapshot = next(turn)
                while (snapshot.text("streamId") == events) snapshot = next(turn)
                if (snapshot.text("streamId") != follow || snapshot.objectAt("value").text("type") != "snapshot") invalid()
                value.text("clientId")
            }
            submit.withLock {
                if (closed.get() || turn.stopping) throw CancellationException("DSH stopped before dispatch")
                turn.submitted = true
                val receipt = rpc("session/prompt", args {
                    put("sessionId", session)
                    put("requestId", id())
                    put("mode", "queue")
                    putJsonArray("content") { addJsonObject { put("type", "text"); put("text", goal) } }
                })
                if (receipt["accepted"] != JsonPrimitive(true)) invalid()
            }
            var answer = ""
            var lastSeq = -1L
            while (!turn.ended) {
                val frame = withTimeout(300_000) { next(turn) }
                val value = frame.objectAt("value")
                when (frame.text("streamId")) {
                    events -> {
                        if (value.text("type") == "waterfall" && value["agentId"] == JsonPrimitive(session)) {
                            val approval = value.text("event") == "approval/request"
                            val allowed = if (approval && !turn.stopping) {
                                val item = value.objectAt("request")
                                coroutineScope {
                                    val vote = async {
                                        approve(item.text("toolName"), (item["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                                    }
                                    select {
                                        turn.stopDeadline.onAwait { vote.cancel(); false }
                                        vote.onAwait { it }
                                    }
                                }
                            } else false
                            if (turn.stopping) continue
                            rpc("\$events/result", buildJsonObject {
                                put("clientId", clientId)
                                put("eventId", value.text("eventId"))
                                putJsonObject("outcome") {
                                    put("kind", if (approval) "result" else "next")
                                    if (approval) put("value", if (allowed && !turn.stopping) "allowed-once" else "rejected")
                                }
                            })
                        }
                        continue
                    }
                    follow -> Unit
                    else -> invalid()
                }
                when (value.text("type")) {
                    "assistant-stream" -> {
                        val chunk = value.objectAt("frame")["chunk"] as? JsonObject ?: continue
                        if (!turn.stopping && chunk["type"] == JsonPrimitive("text-delta")) onDelta(chunk.text("text"))
                        continue
                    }
                    "event" -> Unit
                    else -> invalid()
                }
                val event = value.objectAt("event")
                val seq = (event["seq"] as? JsonPrimitive)?.longOrNull
                if (seq != null) {
                    if (seq <= lastSeq) continue
                    lastSeq = seq
                }
                when (val type = event.text("type")) {
                    "assistant/message" -> answer = event.objectAt("data").objectAt("message").arrayAt("content")
                        .mapNotNull { it as? JsonObject }.filter { it["type"] == JsonPrimitive("text") }
                        .joinToString("") { it.text("text") }
                    "turn/end" -> {
                        val reason = event.objectAt("data").objectAt("reason").text("kind")
                        submit.withLock { turn.ended = true }
                        when (reason) {
                            "aborted" -> throw CancellationException("DSH turn aborted")
                            "completed" -> if (answer.isBlank()) throw IOException("DSH returned no text")
                            else -> throw IOException("DSH turn did not complete")
                        }
                    }
                    "turn/start", "step/start", "step/end", "tool/call", "tool/result" -> onEvent(type)
                }
            }
            answer
        } catch (_: TimeoutCancellationException) {
            throw IOException("DSH event stream timed out")
        } finally {
            watchdog.cancel()
            withContext(NonCancellable) {
                if (turn.submitted && !turn.ended && !turn.stopping && !closed.get()) {
                    runCatching { cancel() }
                }
                turn.socket?.close(1000, null)
                turn.frames.cancel()
                if (relay != null) {
                    relay.close()
                    runCatching { updateProvider(relay, false) }
                    runCatching { rpc("credentials/unset", buildJsonObject { put("ref", relay.ref) }) }
                }
                submit.withLock { if (current === turn) current = null }
            }
        }
    }

    private suspend fun next(turn: Turn): JsonObject {
        val frame = decode(turn.frames.receive())
        if (frame.text("type") != "item") throw IOException("DSH stream ended before turn/end")
        return frame
    }

    private fun open(socket: WebSocket, stream: String, endpoint: String, params: JsonObject) {
        val frame = buildJsonObject {
            put("type", "open")
            put("streamId", stream)
            put("endpoint", endpoint)
            putJsonObject("payload") { put("args", params) }
        }
        if (!socket.send(frame.toString())) throw IOException("DSH stream unavailable")
    }

    private suspend fun connect(turn: Turn, events: String): WebSocket {
        val request = Request.Builder().url(base.newBuilder().addPathSegments("api/remote.mux").build())
            .header("Cookie", auth()).build()
        return http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                runCatching { open(webSocket, events, "\$events", buildJsonObject {}) }
                    .onFailure { turn.frames.close(it) }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 16 * 1024 * 1024 || !turn.frames.trySend(text).isSuccess) {
                    turn.frames.close(IOException("DSH stream capacity exceeded"))
                    webSocket.cancel()
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                turn.frames.close(IOException("DSH connection lost before turn/end"))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                turn.frames.close(IOException("DSH stream closed before turn/end"))
            }
        })
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        current?.let {
            it.relay?.close()
            it.frames.cancel()
            it.socket?.cancel()
        }
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}
