// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.AiStudioInference
import ai.sol.next.bridge.ManagedResponsesStream
import ai.sol.next.bridge.MobileProviderStream
import ai.sol.next.bridge.ResponsesRelayPolicy
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupAdvisor.Provider
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import okio.BufferedSink

/** One independent generation. No app chat history, provider fallback, persistent key or tool access. */
internal object ModelSetupProbe {
    enum class Failure { AUTH, ACCESS, QUOTA, NETWORK, MODEL, INVALID }

    // Only the first model was contacted. A different recommendation is not proof of access to it.
    data class Result(val model: String? = null, val failure: Failure? = null, val protocol: String? = null)

    private const val MAX_RESPONSE = 32_768L
    private val id = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")
    private val routerId = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*/[a-zA-Z0-9][a-zA-Z0-9._-]*(:free)?")
    private val goals = setOf("fast", "quality", "balanced", "free", "vision")
    internal val client by lazy {
        OkHttpClient.Builder()
            // Some private HTTP/1.0 gateways close after each answer without saying so.
            // Use a fresh connection for verification, never replay a generation.
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS).build()
    }

    suspend fun check(
        provider: Provider, key: String, candidates: List<String>, preference: String,
        modelMetadata: Gateway.ModelMetadata? = null,
    ): Result = probe(provider, key, candidates, preference, client, modelMetadata)

    suspend fun checkCustom(
        baseUrl: String, protocol: String, key: String, candidates: List<String>, preference: String,
        current: () -> Boolean = { true }, modelMetadata: Gateway.ModelMetadata? = null,
    ): Result = probeCustom(baseUrl, protocol, key, candidates, preference, client, current, modelMetadata)

    private val automaticModes = Gateway.automaticModes
    internal val customProtocols = automaticModes + setOf(Gateway.PROTO_OPENAI,
        Gateway.PROTO_OPENAI_RESPONSES, Gateway.PROTO_GEMINI, Gateway.PROTO_ANTHROPIC)

    internal suspend fun probeCustom(
        baseUrl: String, protocol: String, key: String, candidates: List<String>, preference: String,
        transport: Call.Factory, current: () -> Boolean = { true }, modelMetadata: Gateway.ModelMetadata? = null,
    ): Result {
        // Validate the original value first. Normalization alone can silently strip query credentials.
        if (protocol !in customProtocols || !CustomSetup.validBase(baseUrl) || (key.isNotEmpty() && key in baseUrl)) return Result(failure = Failure.INVALID)
        val base = Gateway.normalizeGatewayBaseUrl(baseUrl)
        val options = candidates.take(6).distinct()
        val keyless = key.isEmpty() && CustomSetup.keylessLocal(base)
        if (!CustomSetup.validBase(base) || (!keyless && !CustomSetup.validKey(key)) || options.isEmpty() ||
            options.any { !CustomSetup.validModel(it) || (!keyless && key in it) }) return Result(failure = Failure.INVALID)
        // Use the same first request as ordinary CLI chat. Official providers have
        // their own pinned request in probe() and cannot enter via validBase().
        val mode = Gateway.automaticProtocol(baseUrl, protocol, options.first())
        val automatic = mode in automaticModes
        val wire = Gateway.resolveCodexWireProtocol(base, mode, options.first(), modelMetadata)
        if (wire == Gateway.PROTO_GEMINI && !id.matches(options.first().removePrefix("models/"))) {
            return Result(failure = Failure.INVALID)
        }
        val prompt = prompt(options, preference)
        suspend fun attempt(mode: String): Reply {
            currentCoroutineContext().ensureActive()
            if (!current()) return Reply(-1)
            return send(request(base, mode, null, key, options.first(), prompt), transport,
                checkEndpoint = automatic && mode == wire)
        }
        var actual = wire
        var reply = attempt(actual)
        if (automatic && wire in setOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES) && reply.missingPath) {
            actual = if (wire == Gateway.PROTO_OPENAI) Gateway.PROTO_OPENAI_RESPONSES else Gateway.PROTO_OPENAI
            reply = attempt(actual)
        }
        currentCoroutineContext().ensureActive()
        if (reply.code == 200 && !current()) return Result(failure = Failure.INVALID)
        val result = decode(actual, options, reply)
        return if (result.model == null) result else result.copy(protocol = actual)
    }

    private fun validKey(key: String) = key.length in 8..1024 && key.all { it in '!'..'~' }

    private fun prompt(options: List<String>, preference: String): String = buildString {
        val goal = preference.takeIf { it in goals } ?: "balanced"
        append("Choose a chat model for ").append(goal).append(". Reply only with its number.")
        options.forEachIndexed { i, model -> append('\n').append(i + 1).append(' ').append(model) }
    }

    internal suspend fun probe(
        provider: Provider, key: String, candidates: List<String>, preference: String, transport: Call.Factory,
        modelMetadata: Gateway.ModelMetadata? = null,
    ): Result {
        val options = candidates.take(6).distinct()
        val pattern = if (provider == Provider.OPENROUTER) routerId else id
        if (!validKey(key) || options.isEmpty() ||
            options.any { it.length > 180 || !pattern.matches(it) || ".." in it || key in it }) {
            return Result(failure = Failure.INVALID)
        }
        val model = options.first()
        val base = provider.baseUrl
        val wire = if ((provider == Provider.OPENROUTER || provider == Provider.DEEPSEEK) &&
            modelMetadata != null && modelMetadata.id == model &&
            (modelMetadata.advertisedWire == Gateway.PROTO_OPENAI || modelMetadata.advertisedWire == Gateway.PROTO_OPENAI_RESPONSES)) {
            Gateway.resolveCodexWireProtocol(base, Gateway.PROTO_AUTO, model, modelMetadata)
        } else provider.protocol
        val req = request(base, wire, provider, key, model, prompt(options, preference))
        return decode(wire, options, send(req, transport))
    }

    private class Reply(
        val code: Int, val raw: String = "", val missingPath: Boolean = false,
        val refusal: ResponsesRelayPolicy.Refusal? = null,
    )

    private suspend fun send(request: Request, transport: Call.Factory, checkEndpoint: Boolean = false): Reply {
        return suspendCancellableCoroutine { cont ->
            val call = transport.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Reply(0))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            if (!cont.isActive) return
                            val checked = if (it.code == 403) ResponsesRelayPolicy.probeOnce(it) else it
                            if (checkEndpoint && ResponsesRelayPolicy.rejectedProbePath(checked))
                                return@use Reply(it.code, missingPath = true)
                            if (it.code == 403) return@use Reply(it.code, refusal = ResponsesRelayPolicy.refusal(checked))
                            val body = it.peekBody(MAX_RESPONSE + 1)
                            if (body.contentLength() > MAX_RESPONSE) Reply(-1) else Reply(it.code, body.string())
                        }
                    } catch (_: IOException) {
                        Reply(0)
                    } catch (_: Exception) {
                        Reply(-1)
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
    }

    private fun request(
        base: String, protocol: String, provider: Provider?, key: String, model: String, prompt: String,
    ): Request {
        val stream = provider == null && protocol in setOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES)
        val builder = Request.Builder().header("Accept", if (stream) "text/event-stream, application/json" else "application/json")
        val path = when (protocol) {
            Gateway.PROTO_GEMINI -> {
                if (key.isNotEmpty()) builder.header("x-goog-api-key", key)
                "models/${model.removePrefix("models/")}:generateContent"
            }
            Gateway.PROTO_ANTHROPIC -> {
                builder.header("anthropic-version", "2023-06-01")
                if (key.isNotEmpty()) {
                    builder.header("x-api-key", key)
                    if (provider == null) builder.header("Authorization", "Bearer $key")
                }
                "messages"
            }
            else -> {
                if (key.isNotEmpty()) builder.header("Authorization", "Bearer $key")
                if (protocol == Gateway.PROTO_OPENAI_RESPONSES) "responses" else "chat/completions"
            }
        }
        val bytes = buildJsonObject {
            if (protocol != Gateway.PROTO_GEMINI) put("model", model)
            if (stream) put("stream", true)
            if (provider == Provider.OPENROUTER) putJsonObject("provider") { put("allow_fallbacks", false) }
            when (protocol) {
                Gateway.PROTO_GEMINI -> {
                    putJsonArray("contents") {
                        addJsonObject {
                            put("role", "user")
                            putJsonArray("parts") { addJsonObject { put("text", prompt) } }
                        }
                    }
                    putJsonObject("generationConfig") {
                        put("maxOutputTokens", 192)
                        if (AiStudioInference.levelModel(model)) {
                            putJsonObject("thinkingConfig") { put("thinkingLevel", AiStudioInference.effort(model, "minimal")) }
                        } else if (model.startsWith("gemini-2.5-flash")) {
                            putJsonObject("thinkingConfig") { put("thinkingBudget", 0) }
                        }
                    }
                }
                Gateway.PROTO_OPENAI_RESPONSES -> {
                    put("input", prompt)
                    put("store", false)
                    put("max_output_tokens", 192)
                }
                else -> {
                    putJsonArray("messages") { addJsonObject { put("role", "user"); put("content", prompt) } }
                    put("max_tokens", if (provider == Provider.OPENROUTER || stream) 128 else 16)
                    if (provider == Provider.DEEPSEEK) putJsonObject("thinking") { put("type", "disabled") }
                }
            }
        }.toString().encodeToByteArray()
        // Also suppress protocol-level 408/503 follow-ups on this single generation.
        val payload = object : RequestBody() {
            override fun contentType() = "application/json; charset=utf-8".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }
        return builder.url(base.trimEnd('/') + "/" + path).post(payload).build()
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.items(key: String) = (this[key] as? JsonArray).orEmpty().map { it.jsonObject }

    private fun decode(protocol: String, options: List<String>, reply: Reply): Result {
        if (reply.code != 200) return Result(failure = when (reply.code) {
            401 -> Failure.AUTH
            403 -> when (reply.refusal) {
                ResponsesRelayPolicy.Refusal.AUTH -> Failure.AUTH
                ResponsesRelayPolicy.Refusal.QUOTA, ResponsesRelayPolicy.Refusal.LIMIT -> Failure.QUOTA
                else -> Failure.ACCESS
            }
            402, 429 -> Failure.QUOTA
            0, 408, in 500..599 -> Failure.NETWORK
            400 -> if ("API_KEY_INVALID" in reply.raw || "API key not valid" in reply.raw) Failure.AUTH else Failure.MODEL
            404, 422 -> Failure.MODEL
            else -> Failure.INVALID
        })
        val text = try {
            val raw = reply.raw.removePrefix("\uFEFF").trimStart()
            if (raw.startsWith("{")) answer(protocol, Json.parseToJsonElement(raw).jsonObject)
            else streamAnswer(protocol, options.first(), raw)
        } catch (_: Exception) {
            return Result(failure = Failure.INVALID)
        }?.trim()
        if (text.isNullOrEmpty()) return Result(failure = Failure.MODEL)
        // Never interpret generated prose or new model IDs. A malformed suggestion
        // falls back only to the model that just produced a completed text answer.
        val number = text.singleOrNull()?.takeIf { it in '1'..'6' }?.digitToInt()
        val chosen = number?.let { options.getOrNull(it - 1) } ?: options.first()
        return Result(model = chosen)
    }

    // A 2xx connection check can also be an HTML interstitial, a truncated stream or a JSON error.
    // Only a complete answer is evidence for subsequent chat requests.
    internal fun completedChat(protocol: String, model: String, code: Int, raw: String): Boolean =
        protocol in setOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES, Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI) &&
            raw.length <= MAX_RESPONSE && decode(protocol, listOf(model), Reply(code, raw)).model == model

    private fun answer(protocol: String, body: JsonObject): String? {
        if ((body["error"] ?: JsonNull) != JsonNull) return null
        return when (protocol) {
            Gateway.PROTO_GEMINI -> {
                val candidate = body.items("candidates").singleOrNull()
                if (candidate?.str("finishReason") != "STOP") null
                else candidate["content"]?.jsonObject?.items("parts")
                    ?.filterNot { it["thought"] == JsonPrimitive(true) }
                    ?.joinToString("") { it.str("text").orEmpty() }
            }
            Gateway.PROTO_OPENAI_RESPONSES -> {
                val message = body.items("output").singleOrNull { it.str("type") == "message" && it.str("role") == "assistant" }
                if (body.str("status") != "completed") null
                else message?.items("content")?.filter { it.str("type") == "output_text" }
                    ?.joinToString("") { it.str("text").orEmpty() }
            }
            Gateway.PROTO_ANTHROPIC -> if (body.str("role") == "assistant" && body.str("stop_reason") in setOf("end_turn", "stop_sequence")) {
                body.items("content").filter { it.str("type") == "text" }.joinToString("") { it.str("text").orEmpty() }
            } else null
            else -> {
                val choice = body.items("choices").singleOrNull()
                val message = choice?.get("message") as? JsonObject
                if (choice?.str("finish_reason") == "stop" && message?.str("role") == "assistant") message.str("content") else null
            }
        }
    }

    // Reuse the mobile adapters for terminal checks and exclusion of hidden thoughts.
    // A sample never declares tools and the buffered result is never forwarded to the CLI.
    private fun streamAnswer(protocol: String, model: String, raw: String): String? {
        val stream = if (protocol == Gateway.PROTO_OPENAI_RESPONSES) raw else {
            val input = Buffer().writeUtf8(raw)
            val output = ByteArrayOutputStream()
            val request = buildJsonObject { putJsonArray("tools") {} }
            val delivery = ManagedResponsesStream.Delivery()
            if (protocol == Gateway.PROTO_OPENAI) {
                ManagedResponsesStream.forwardChat(input, output, model, request, delivery)
            } else {
                MobileProviderStream.forward(protocol == Gateway.PROTO_GEMINI, input, output, model, request, delivery)
            }
            output.toString("UTF-8")
        }
        val text = StringBuilder()
        var result: String? = null
        for (frame in stream.replace("\r\n", "\n").replace('\r', '\n').splitToSequence("\n\n")) {
            val data = frame.lineSequence().filter { it.startsWith("data:") }.joinToString("\n") { it.drop(5).trimStart() }
            if (data.isBlank()) continue
            if (data.trim() == "[DONE]") return result
            val event = Json.parseToJsonElement(data).jsonObject
            if (result != null || (event["error"] ?: JsonNull) != JsonNull) return null
            when (event.str("type")) {
                "response.output_text.delta" -> text.append(event.str("delta").orEmpty())
                "response.completed" -> {
                    val response = event["response"] as? JsonObject ?: return null
                    if (response.str("status") != "completed" || (response["error"] ?: JsonNull) != JsonNull) return null
                    result = answer(Gateway.PROTO_OPENAI_RESPONSES, response)
                        ?: text.toString().takeIf { response.items("output").isEmpty() } ?: return null
                }
                "error", "response.failed", "response.incomplete", "response.cancelled" -> return null
            }
        }
        return result
    }
}
