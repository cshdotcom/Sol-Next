package ai.sol.next.dsh

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*
import okio.buffer
import okio.sink
import okio.source

/**
 * A single operation's local text/tool bridge. DSH gets a short-lived relay capability only.
 * A model's network location and its credentials are never supplied to the DSH process.
 */
internal class DshModelRelay(
    onClosed: () -> Unit = {},
    private val complete: suspend (JsonObject, (JsonObject) -> Unit) -> Unit,
) : Closeable {
    private val listener = ServerSocket(0, 6, InetAddress.getByName("127.0.0.1"))
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = AtomicInteger()
    private val stopping = CompletableDeferred<Unit>()
    val url = "http://127.0.0.1:" + listener.localPort + "/v1"
    val capability = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    val provider = "sol-next-" + UUID.randomUUID().toString().take(12)
    val ref = "SOL_RELAY_" + provider.takeLast(12).replace('-', '_').uppercase()
    val model = "sol-active"

    init {
        scope.coroutineContext.job.invokeOnCompletion { onClosed() }
        scope.launch {
            while (isActive) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                runCatching { socket.tcpNoDelay = true }
                if (connections.size >= 4) {
                    socket.close()
                    continue
                }
                connections.add(socket)
                if (listener.isClosed) {
                    socket.close()
                    connections.remove(socket)
                    break
                }
                launch {
                    try {
                        socket.use { serve(it) }
                    } catch (_: Exception) {
                        // A closed peer or malformed body terminates only its own stream.
                    } finally {
                        connections.remove(socket)
                    }
                }
            }
        }
    }

    private suspend fun serve(socket: Socket) {
        socket.soTimeout = 8_000
        val input = socket.source().buffer()
        val output = socket.sink().buffer()
        fun deny(code: Int) {
            output.writeUtf8("HTTP/1.1 $code Rejected\r\nConnection: close\r\nContent-Length: 0\r\n\r\n").flush()
        }
        if (input.readUtf8LineStrict(512) != "POST /v1/chat/completions HTTP/1.1") return deny(404)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = input.readUtf8LineStrict(4096)
            if (header.isEmpty()) break
            val name = header.substringBefore(':').lowercase()
            if (headers.size >= 64 || ':' !in header || name in headers) return deny(400)
            headers[name] = header.substringAfter(':').trim()
        }
        if (!MessageDigest.isEqual(headers["authorization"].orEmpty().toByteArray(), "Bearer $capability".toByteArray())) {
            return deny(403)
        }
        val size = headers["content-length"]?.toLongOrNull() ?: return deny(411)
        if (size !in 1..(4L shl 20) || "transfer-encoding" in headers) return deny(413)
        val body = Json.parseToJsonElement(input.readUtf8(size)).jsonObject
        if (body["model"] != JsonPrimitive(model) || body["stream"] != JsonPrimitive(true)) return deny(400)
        if (listener.isClosed) return deny(503)
        if (requests.incrementAndGet() > 48) return deny(429)
        output.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").flush()
        val id = "chatcmpl-" + UUID.randomUUID()
        val created = System.currentTimeMillis() / 1_000
        // id and model are generated locally and escaped once. The changing delta is still
        // encoded by kotlinx.serialization, including multi-byte content and tool arguments.
        val prefix = "data: {\"id\":" + JsonPrimitive(id) + ",\"object\":\"chat.completion.chunk\",\"created\":" +
            created + ",\"model\":" + JsonPrimitive(model) + ",\"choices\":[{\"index\":0,\"delta\":"
        fun send(delta: JsonObject, reason: String? = null) {
            output.writeUtf8(prefix).writeUtf8(delta.toString()).writeUtf8(",\"finish_reason\":")
                .writeUtf8(if (reason == null) "null" else JsonPrimitive(reason).toString())
                .writeUtf8("}]}\n\n").flush()
        }
        send(buildJsonObject { put("role", "assistant") })
        var tool = false
        try {
            withTimeout(180_000) {
                val work = async {
                    if (stopping.isCompleted) return@async
                    complete(body) { part ->
                        if ("tool_calls" in part) tool = true
                        send(part)
                    }
                }
                // Stop pending approvals and local actions now, but don't report a broken
                // upstream until session/cancel has had a chance to abort the DSH turn.
                select<Unit> {
                    stopping.onAwait { work.cancel(); awaitCancellation() }
                    work.onAwait { }
                }
            }
            send(buildJsonObject {}, if (tool) "tool_calls" else "stop")
            output.writeUtf8("data: [DONE]\n\n").flush()
        } catch (failure: Exception) {
            if (failure !is CancellationException || failure is TimeoutCancellationException) {
                output.writeUtf8("data: {\"error\":{\"message\":\"Sol model request failed\"}}\n\n").flush()
            }
            throw failure
        }
    }

    /** Stop admission before requesting Host cancellation. Keep the current SSE stream alive until acknowledgement. */
    fun stopAccepting() {
        stopping.complete(Unit)
        listener.close()
    }

    override fun close() {
        scope.cancel()
        stopAccepting()
        connections.forEach { runCatching { it.close() } }
        connections.clear()
    }
}
