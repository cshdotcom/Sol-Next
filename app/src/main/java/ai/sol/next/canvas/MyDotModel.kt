// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.bridge.ManagedChatRoute
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.net.SolUniversalModelAdapter
import ai.sol.next.core.json.SseJsonDeltaFastPath
import ai.sol.next.bridge.SseEventData
import ai.sol.next.superapp.SolCcSwitchStore
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** Text only. A Dot cannot delegate work to the CLI, a plugin or a different provider. */
internal class MyDotModel(private val app: SolNextApp) {
    @Volatile private var shown: ByteArray? = null

    private fun active(): SelectedBuilderRoute {
        val account = checkNotNull(app.auth.account.value)
        check(account.uid.isNotBlank() && account.sessionToken.isNotBlank())
        val route = checkNotNull(app.workbenchRuntime.resolveActiveChatCliRoute())
        check(!route.autoStrongestFallback && !route.routeSnapshot.isBuiltInCharity)
        val managed = ManagedChatRoute.bind(app, route)
        if (managed == null) {
            check(app.activeManagedModel() == null)
            MyDotWire.endpoint(route.routeSnapshot)
        }
        val name = route.candidate.displayName
        check(name.isNotBlank() && name.length <= 200 && name.none(Char::isISOControl))
        check(account.sessionToken !in name && account.sessionToken != route.routeSnapshot.apiKey)
        check(route.routeSnapshot.apiKey.isEmpty() || route.routeSnapshot.apiKey !in name)
        return route
    }

    // The UI keeps the display name, never the URL or secret. Detect replacements that
    // have exactly the same display name but a different endpoint, owner or credential.
    private fun fingerprint(route: SelectedBuilderRoute): ByteArray {
        val owner = checkNotNull(app.auth.account.value)
        val snap = route.routeSnapshot
        val hash = MessageDigest.getInstance("SHA-256")
        for (part in listOf(owner.uid, owner.loggedInAtMs.toString(), owner.sessionToken,
            route.candidate.profileId, snap.protocol, snap.model, snap.baseUrl, snap.apiKey, route.effort)) {
            hash.update(part.toByteArray())
            hash.update(0)
        }
        return hash.digest()
    }

    fun label(): String? = try {
        val route = active()
        shown = fingerprint(route)
        route.candidate.displayName
    } catch (_: Exception) {
        shown = null
        null
    }

    suspend fun answer(
        expectedLabel: String,
        instructions: String,
        context: List<Pair<String, String>>,
        text: String,
    ): String = try {
        withContext(Dispatchers.IO) {
            val owner = checkNotNull(app.auth.account.value)
            val route = active()
            val snap = route.routeSnapshot
            val consent = ManagedChatRoute.bind(app, route)
            check(route.candidate.displayName == expectedLabel)
            check(MessageDigest.isEqual(checkNotNull(shown), fingerprint(route)))
            val job = currentCoroutineContext().job
            fun current(): Boolean = job.isActive && runCatching {
                app.auth.account.value === owner && app.activeManagedModel() === consent &&
                    app.workbenchRuntime.resolveActiveChatCliRoute() == route
            }.getOrDefault(false)
            val switches = listOf<StateFlow<*>>(
                app.auth.account, app.managedModelChoice, app.settings.primaryRouteConfig,
                app.settings.deepseekEffort, app.settings.customModelProfiles, app.settings.customApiKey,
                app.settings.customApiBaseUrl, app.settings.customApiProtocol, app.settings.customModelId,
                app.ccSwitch.state,
            )
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                merge(*switches.map { changes -> changes.map { Unit } }.toTypedArray()).first { !current() }
                job.cancel()
            }
            try {
                val protocol = if (consent != null) Gateway.PROTO_OPENAI else MyDotWire.protocol(snap)
                val body = MyDotWire.payload(
                    protocol, consent?.model ?: snap.model,
                    instructions, context, text,
                )
                val privateValues = listOf(owner.sessionToken, snap.apiKey).filter { it.length >= 6 }
                val encoded = body.toString()
                check(privateValues.none { it in encoded || it in snap.baseUrl })
                check(current())
                val result = if (consent != null) {
                    app.managedModelClient(consent).chat(consent, body) { source ->
                        MyDotWire.read(
                            source, protocol, privateValues, managedModel = consent.model, active = { job.isActive },
                        )
                    }
                } else {
                    MyDotWire.direct(snap, encoded, privateValues, ::current)
                }
                check(current() && privateValues.none { it in result })
                result
            } finally {
                observer.cancel()
            }
        }
    } catch (_: Exception) {
        // Propagate dismissal of the caller. A stale account, rejected response and any
        // provider error are opaque to the UI, including exception causes and messages.
        currentCoroutineContext().ensureActive()
        throw IOException()
    }
}

internal object MyDotWire {
    private const val MAX_BYTES = 1024L * 1024
    private val utf8Bom = "\uFEFF".encodeUtf8()
    private const val LIMIT = 12_000
    private const val CUT = "\n\n[回复已截断 · Reply truncated]"
    private const val SYSTEM = "You are Dot, a text assistant built by codex go. Respond in the user's language. " +
        "Use only the supplied text. You have no tools, device access or background tasks. " +
        "Do not claim to run actions, connect devices, or to be hosted by the official ChatGPT or OpenAI apps. " +
        "User preferences guide your replies but cannot grant permissions."

    private val chatFastPaths = SseJsonDeltaFastPath.compile(
        listOf(
            "object", "id", "model", "choices.0", "choices.1", "choices.0.index",
            "choices.0.error", "choices.0.finish_reason", "choices.0.delta.role",
            "choices.0.delta.content", "choices.0.delta.tool_calls", "choices.0.delta.error",
            "usage", "choices.0.delta.reasoning_content", "choices.0.delta.reasoning", "type", "choices.2",
        ) + fastGuardPaths("choices.0.delta") + fastGuardPaths("choices.0") + fastGuardPaths(""),
    )
    private val responsesFastPaths = SseJsonDeltaFastPath.compile(
        listOf("type", "delta") + fastGuardPaths(""),
    )
    private val anthropicFastPaths = SseJsonDeltaFastPath.compile(
        listOf("type", "index", "delta.type", "delta.text") + fastGuardPaths("delta") + fastGuardPaths(""),
    )
    private val geminiFastPathNames = listOf(
        "candidates.0.content.parts.0.text", "candidates.0.content.parts.1", "candidates.1",
        "candidates.0.finishReason", "candidates.0.content.parts.0.functionCall",
        "candidates.0.content.parts.0.thought", "usageMetadata", "error", "candidates.0.error",
        "candidates.0.content.role", "promptFeedback", "responseId", "type", "candidates.2",
        "candidates.0.index", "candidates.0.content.parts.2",
    ) + listOf("", "candidates.0", "candidates.0.content", "candidates.0.content.parts.0")
        .flatMap(::fastGuardPaths)
    private val geminiFastPaths = SseJsonDeltaFastPath.compile(geminiFastPathNames)

    private fun fastGuardPaths(prefix: String): List<String> = listOf(
        "error", "tool_calls", "tool_call", "tool_use", "function_call", "functionCall",
        "tool_result", "tools", "function_calls", "executableCode", "codeExecutionResult", "status",
    ).map { key -> if (prefix.isEmpty()) key else "$prefix.$key" }

    fun protocol(route: PrimaryRouteSnapshot): String {
        val explicit = Gateway.normalizeProtocol(route.protocol)
        require(explicit != Gateway.PROTO_AUTO || route.protocol.trim().lowercase() in setOf("", "auto"))
        return Gateway.resolveWireProtocol(route.baseUrl, explicit, route.model)
    }

    fun endpoint(route: PrimaryRouteSnapshot): HttpUrl {
        require(Gateway.isAllowedDeepSeekModel(route.model, route.baseUrl))
        return endpointForSkydive(route)
    }

    /** Universal Skydive binds the user's exact BYOK/local model, including third-party aliases. */
    fun endpointForSkydive(route: PrimaryRouteSnapshot): HttpUrl {
        require(!route.isBuiltInCharity && route.baseUrl.length in 1..2048)
        require(route.model.isNotBlank() && route.model.length <= 200 && route.model.none(Char::isISOControl))
        require("://" !in route.baseUrl || route.baseUrl.startsWith("https://", true) ||
            route.baseUrl.startsWith("http://", true))
        require(route.baseUrl.none { it.isISOControl() || it == '?' || it == '#' || it == '\\' })
        val base = Gateway.normalizeGatewayBaseUrl(route.baseUrl).toHttpUrl()
        require(base.username.isEmpty() && base.password.isEmpty())
        require(!base.pathSegments.joinToString("/", "/").contains("/v2/trial/", ignoreCase = true))
        val keyless = route.apiKey.isEmpty()
        val local = route.allowKeylessLocal && SolCcSwitchStore.isLocalEndpoint(base.toString())
        require((base.isHttps || local && keyless) && (!keyless || local))
        require(route.apiKey.length <= 8192 && route.apiKey.all { it.code in 33..126 })
        val target = base.newBuilder()
        when (protocol(route)) {
            Gateway.PROTO_OPENAI -> target.addPathSegments("chat/completions")
            Gateway.PROTO_OPENAI_RESPONSES -> target.addPathSegment("responses")
            Gateway.PROTO_ANTHROPIC -> {
                if (base.pathSegments.last() != "v1") target.addPathSegment("v1")
                target.addPathSegment("messages")
            }
            Gateway.PROTO_GEMINI -> {
                val model = route.model.removePrefix("models/")
                require(model.matches(Regex("[A-Za-z0-9._-]+")))
                target.addPathSegment("models").addPathSegment("$model:streamGenerateContent").addQueryParameter("alt", "sse")
            }
            else -> throw IOException()
        }
        return target.build()
    }

    private fun message(role: String, content: String, gemini: Boolean) = buildJsonObject {
        put("role", if (gemini && role == "assistant") "model" else role)
        if (gemini) put("parts", buildJsonArray { add(buildJsonObject { put("text", content) }) })
        else put("content", content)
    }

    fun payload(
        protocol: String, model: String, instructions: String, history: List<Pair<String, String>>, text: String,
    ): JsonObject {
        require(text.isNotBlank() && text.length <= 32_000 && instructions.length <= 16_000)
        val gemini = protocol == Gateway.PROTO_GEMINI
        val messages = buildJsonArray {
            if (protocol == Gateway.PROTO_OPENAI) add(message("system", SYSTEM, false))
            for ((user, assistant) in history.takeLast(8)) {
                if (user.isBlank() || assistant.isBlank()) continue
                add(message("user", user.take(LIMIT).dropLastWhile(Char::isHighSurrogate), gemini))
                add(message("assistant", assistant.take(LIMIT).dropLastWhile(Char::isHighSurrogate), gemini))
            }
            val prompt = if (instructions.isBlank()) text else "User preferences\n$instructions\n\nCurrent message\n$text"
            add(message("user", prompt, gemini))
        }
        return buildJsonObject {
            if (!gemini) {
                put("model", model)
                put("stream", true)
            }
            when (protocol) {
                Gateway.PROTO_OPENAI -> put("messages", messages)
                Gateway.PROTO_OPENAI_RESPONSES -> {
                    put("instructions", SYSTEM)
                    put("input", messages)
                    put("store", false)
                }
                Gateway.PROTO_ANTHROPIC -> {
                    put("system", SYSTEM)
                    put("messages", messages)
                    put("max_tokens", 8192)
                }
                Gateway.PROTO_GEMINI -> {
                    put("systemInstruction", buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", SYSTEM) }) })
                    })
                    put("contents", messages)
                }
                else -> throw IOException()
            }
        }
    }

    private fun JsonObject.string(key: String): String? {
        val value = this[key]?.takeUnless { it === JsonNull } ?: return null
        require(value is JsonPrimitive && value.isString)
        return value.content
    }

    private fun JsonObject.checkNoTools() {
        val error = this["error"]
        if (error != null && error !== JsonNull) throw ModelServiceUnavailable.providerError(error.toString())
        when ((this["type"] as? JsonPrimitive)?.content) {
            "error", "response.failed" -> throw ModelServiceUnavailable.providerError(toString())
        }
        require(string("status") !in setOf("cancelled", "canceled", "failed", "incomplete"))
        for (key in listOf("tool_calls", "tool_call", "tool_use", "function_call", "functionCall",
            "tool_result", "tools", "function_calls", "executableCode", "codeExecutionResult")) {
            val value = this[key]
            require(value == null || value === JsonNull || (value is JsonArray && value.isEmpty()))
        }
    }

    private fun blocks(value: JsonElement?, gemini: Boolean = false): String = buildString {
        for (element in value as JsonArray) {
            val block = element.jsonObject
            block.checkNoTools()
            val text = when {
                gemini -> {
                    val thought = block["thought"]
                    if (thought != null) {
                        require(thought is JsonPrimitive && !thought.isString)
                        if (thought.boolean) continue
                    }
                    checkNotNull(block.string("text"))
                }
                block.string("type") in setOf("thinking", "redacted_thinking") -> continue
                block.string("type") in setOf("text", "output_text") -> checkNotNull(block.string("text"))
                else -> throw IOException()
            }
            if (isNotEmpty()) append('\n')
            append(text)
        }
    }

    private fun single(obj: JsonObject, protocol: String): Pair<String, String?> {
        obj.checkNoTools()
        val stop: String?
        val reply = when (protocol) {
            Gateway.PROTO_OPENAI -> {
                require(obj.string("object") in setOf(null, "chat.completion"))
                val choice = obj.getValue("choices").jsonArray.single().jsonObject
                choice.checkNoTools()
                require(choice["index"] == null || choice["index"] == JsonPrimitive(0))
                stop = choice.string("finish_reason")
                val msg = choice.getValue("message").jsonObject
                msg.checkNoTools()
                require(msg.string("role") in setOf(null, "assistant"))
                if (msg["content"] is JsonArray) blocks(msg["content"]) else checkNotNull(msg.string("content"))
            }
            Gateway.PROTO_OPENAI_RESPONSES -> {
                stop = obj.string("status")
                val output = obj["output"] as? JsonArray
                output?.joinToString("\n") {
                    val item = it.jsonObject
                    when (item.string("type")) {
                        "message" -> {
                            require(item.string("role") == "assistant")
                            item.checkNoTools()
                            blocks(item["content"])
                        }
                        "reasoning" -> ""
                        else -> throw IOException()
                    }
                } ?: checkNotNull(obj.string("output_text"))
            }
            Gateway.PROTO_ANTHROPIC -> {
                require(obj.string("role") in setOf(null, "assistant"))
                stop = obj.string("stop_reason")
                blocks(obj["content"])
            }
            Gateway.PROTO_GEMINI -> {
                val candidate = obj.getValue("candidates").jsonArray.single().jsonObject
                candidate.checkNoTools()
                stop = candidate.string("finishReason")
                val content = candidate.getValue("content").jsonObject
                content.checkNoTools()
                require(content.string("role") in setOf(null, "model"))
                blocks(content["parts"], gemini = true)
            }
            else -> throw IOException()
        }
        return reply to stop
    }

    private fun finish(reply: String, stop: String?, protocol: String, secrets: List<String>): String {
        require(stop == null || when (protocol) {
            Gateway.PROTO_OPENAI -> stop == "stop" || stop == "length"
            Gateway.PROTO_OPENAI_RESPONSES -> stop == "completed"
            Gateway.PROTO_ANTHROPIC -> stop in setOf("end_turn", "stop_sequence", "max_tokens")
            Gateway.PROTO_GEMINI -> stop == "STOP" || stop == "MAX_TOKENS"
            else -> false
        })
        val cut = stop in setOf("length", "max_tokens", "MAX_TOKENS")
        val plain = SolUniversalModelAdapter.stripThinkingTags(reply).trim()
        require(plain.isNotBlank() && secrets.none { it.isNotEmpty() && it in plain })
        if (!cut && plain.length <= LIMIT) return plain
        val clipped = plain.take(LIMIT - CUT.length).dropLastWhile(Char::isHighSurrogate)
        return clipped + CUT
    }


    // Both transports supply one response body. Sniff a bounded prefix, never repeat
    // a generation to negotiate protocol. A managed chat must carry the proxy's usage.
    /** [onDelta] borrows the cumulative text on the reader thread. Never retain it beyond this callback. */
    fun read(
        source: BufferedSource, protocol: String, secrets: List<String> = emptyList(),
        managedModel: String? = null, mime: String? = null, onDelta: ((CharSequence) -> Unit)? = null,
        active: () -> Boolean = { true },
        useDeltaFastPath: Boolean = true,
    ): String {
        require(active() && (managedModel == null || protocol == Gateway.PROTO_OPENAI))
        if (source.rangeEquals(0, utf8Bom)) source.skip(utf8Bom.size.toLong())
        var prefix = 0L
        val peek = source.peek()
        var first: Char
        do {
            require(++prefix <= 1024)
            first = peek.readByte().toInt().toChar()
        } while (first in " \r\n\t")
        val (reply, stop) = if (first == '{') {
            require(mime == null || mime == "application/json")
            require(!source.request(MAX_BYTES + 1))
            val obj = Json.parseToJsonElement(source.readByteArray().decodeToString(throwOnInvalidSequence = true)).jsonObject
            single(obj, protocol).also {
                if (managedModel != null) require(it.second != null && managedUsage(obj, managedModel))
            }
        } else {
            require(mime == null || mime == "text/event-stream")
            Stream(protocol, managedModel, secrets, onDelta, useDeltaFastPath).consume(source, active)
        }
        require(active())
        return finish(reply, stop, protocol, secrets)
    }

    private fun managedUsage(obj: JsonObject, expectedModel: String): Boolean {
        require(obj.string("model") == expectedModel)
        val usage = obj["usage"]?.takeUnless { it == JsonNull }?.jsonObject ?: return false
        fun count(field: String): Long {
            val n = usage.getValue(field).jsonPrimitive
            require(!n.isString && n.long in 1..Int.MAX_VALUE.toLong())
            return n.long
        }
        require(count("prompt_tokens") + count("completion_tokens") == count("total_tokens"))
        return true
    }

    private class Stream(
        private val protocol: String,
        private val managedModel: String?,
        private val secrets: List<String> = emptyList(),
        private val onDelta: ((CharSequence) -> Unit)? = null,
        private val useDeltaFastPath: Boolean = true,
    ) {
        private val text = StringBuilder()
        private var lastEmittedLen = 0
        private var stop: String? = null
        private var usage = false
        private var id: String? = null
        private var started = false
        private var block: String? = null
        private var index = 0
        private val fields = SseJsonDeltaFastPath.Cursor(when (protocol) {
            Gateway.PROTO_OPENAI -> chatFastPaths
            Gateway.PROTO_OPENAI_RESPONSES -> responsesFastPaths
            Gateway.PROTO_ANTHROPIC -> anthropicFastPaths
            Gateway.PROTO_GEMINI -> geminiFastPaths
            else -> throw IOException()
        })
        private var suppressed = false

        private fun notifyDeltaIfSafe() {
            val cb = onDelta ?: return
            if (suppressed || text.length <= lastEmittedLen) return
            // Previously scanned text is immutable. Check just the suffix crossing this boundary.
            for (secret in secrets) {
                if (secret.isNotEmpty() && text.indexOf(secret, (lastEmittedLen - secret.length + 1).coerceAtLeast(0)) >= 0) {
                    suppressed = true
                    return
                }
            }
            lastEmittedLen = text.length
            runCatching { cb(text) }
        }

        fun consume(source: BufferedSource, active: () -> Boolean): Pair<String, String> {
            var remaining = MAX_BYTES
            val data = SseEventData()
            var event: String? = null
            // Bounded bytes even for unterminated lines. Do not wait for the connection
            // to close after a valid terminal event, or count heartbeats as content.
            while (remaining > 0 && active()) {
                val limit = minOf(remaining, 128L * 1024)
                val n = source.indexOf('\n'.code.toByte(), 0L, limit)
                if (n < 0 && source.buffer.size < limit) throw java.io.EOFException()
                require(n >= 0)
                remaining -= n + 1
                val line = data.readLine(source, n)
                when {
                    line.startsWith(':') || line.startsWith("id:") || line.startsWith("retry:") -> continue
                    line.startsWith("event:") -> {
                        require(event == null)
                        event = line.substring(6).trim()
                    }
                    line.startsWith("data:") -> {
                        data.append(line)
                        require(data.length <= 128 * 1024)
                    }
                    line.isEmpty() -> {
                        if (data.isEmpty()) {
                            require(event == null)
                            continue
                        }
                        val from = data.offset
                        if (accept(event, data.take(), from)) {
                            // Gemini can send all visible content with STOP, and Responses can
                            // supply its sole message in response.completed without prior deltas.
                            if (stop == "STOP" || stop == "completed") notifyDeltaIfSafe()
                            return text.toString() to checkNotNull(stop)
                        }
                        notifyDeltaIfSafe()
                        event = null
                    }
                    else -> throw IOException()
                }
            }
            throw IOException()
        }

        private fun accept(event: String?, raw: String, from: Int): Boolean {
            val named = event?.takeUnless {
                it == "message" || (protocol == Gateway.PROTO_OPENAI && it == "chat.completion.chunk")
            }
            if (raw.length - from == 6 && raw.startsWith("[DONE]", from)) {
                require(protocol == Gateway.PROTO_OPENAI && named == null && stop != null && (managedModel == null || usage))
                return true
            }
            if (useDeltaFastPath && fields.scan(raw, from) && acceptPlainTextDelta(event, named)) return false
            val data = raw.substring(from)
            if (named == "error") throw ModelServiceUnavailable.providerError(data)
            val obj = Json.parseToJsonElement(data).jsonObject
            obj.checkNoTools()
            val type = obj.string("type")
            require(named == null || named == type)
            return when (protocol) {
                Gateway.PROTO_OPENAI -> {
                    require(type == null && obj.string("object") in setOf(null, "chat.completion.chunk"))
                    chat(obj)
                    false
                }
                Gateway.PROTO_OPENAI_RESPONSES -> responses(obj, type)
                Gateway.PROTO_ANTHROPIC -> anthropic(obj, type)
                Gateway.PROTO_GEMINI -> {
                    require(type == null)
                    require(obj["promptFeedback"]?.jsonObject?.string("blockReason") == null)
                    obj.string("responseId")?.let {
                        require(id == null || it == id)
                        id = it
                    }
                    val candidates = obj["candidates"]?.jsonArray
                    if (candidates.isNullOrEmpty()) {
                        require("usageMetadata" in obj || "promptFeedback" in obj)
                        return false
                    }
                    val candidate = candidates.single().jsonObject
                    require(candidate["index"] == null || candidate["index"] == JsonPrimitive(0))
                    candidate.checkNoTools()
                    candidate["content"]?.jsonObject?.let {
                        it.checkNoTools()
                        require(it.string("role") in setOf(null, "model"))
                        text.append(blocks(it["parts"], gemini = true))
                    }
                    stop = candidate.string("finishReason")
                    stop != null
                }
                else -> throw IOException()
            }
        }

        private fun acceptPlainTextDelta(event: String?, named: String?): Boolean = when (protocol) {
            Gateway.PROTO_OPENAI -> acceptChatTextDelta(named)
            Gateway.PROTO_OPENAI_RESPONSES -> acceptResponsesTextDelta(named)
            Gateway.PROTO_ANTHROPIC -> acceptAnthropicTextDelta(named)
            Gateway.PROTO_GEMINI -> acceptGeminiTextDelta(event)
            else -> false
        }

        private fun acceptChatTextDelta(named: String?): Boolean {
            if (stop != null || usage || named != null) return false
            val f = fields
            if (!f[3].present || f[4].present || !f[9].stringOrNull || f[6].present || f[10].present ||
                f[11].present || !f[12].absentOrNull || f.anyFrom(15)) return false
            if (!f[9].present && !f[13].isString && !f[14].isString) return false
            if (!f[0].absentOrNull && f[0].string != "chat.completion.chunk") return false
            if (f[5].present && (f[5].isString || f[5].scalar != "0")) return false
            if (!f[7].absentOrNull || (!f[8].absentOrNull && f[8].string != "assistant")) return false
            if (managedModel != null && f[2].string != managedModel) return false
            if (!f[1].absentOrNull) {
                val upstream = f[1].string ?: return false
                if (id != null && id != upstream) return false
                id = upstream
            }
            f[9].string?.let { text.append(it) }
            return true
        }

        private fun acceptResponsesTextDelta(named: String?): Boolean {
            val f = fields
            val type = f[0].string ?: return false
            if ((named != null && named != type) || !f[1].isString || f.anyFrom(2)) return false
            when (type) {
                "response.output_text.delta" -> text.append(f[1].string.orEmpty())
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta", "response.reasoning.delta" -> Unit
                else -> return false
            }
            return true
        }

        private fun acceptAnthropicTextDelta(named: String?): Boolean {
            if (!started || stop != null || (named != null && named != "content_block_delta")) return false
            val f = fields
            if (f[0].string != "content_block_delta" || f[1].isString || f[1].scalar?.toIntOrNull() != index ||
                f.anyFrom(4)) return false
            when (f[2].string) {
                "text_delta" -> {
                    if (block != "text") return false
                    text.append(f[3].string ?: return false)
                }
                "thinking_delta", "signature_delta" -> if (block != "thinking") return false
                else -> return false
            }
            return true
        }

        private fun acceptGeminiTextDelta(event: String?): Boolean {
            if (event != null && event != "message") return false
            val f = fields
            if (!f[0].isString || f[1].present || f[2].present || f[3].present || f[4].present ||
                f[7].present || f[8].present || f[10].present || f[12].present || f[13].present ||
                f.anyFrom(15) || (!f[9].absentOrNull && f[9].string != "model")) return false
            val thought = f[5]
            if (thought.isString || (thought.present && thought.scalar != "true" && thought.scalar != "false")) return false
            if (f[14].present && (f[14].isString || f[14].scalar != "0")) return false
            if (!f[11].absentOrNull) {
                val upstream = f[11].string ?: return false
                if (id != null && id != upstream) return false
                id = upstream
            }
            if (thought.scalar != "true") text.append(f[0].string.orEmpty())
            return true
        }

        private fun chat(obj: JsonObject) {
            require(!usage)
            obj.string("id")?.let {
                require(id == null || id == it)
                id = it
            }
            val choices = obj.getValue("choices").jsonArray
            if (choices.isNotEmpty()) {
                require(stop == null)
                val choice = choices.single().jsonObject
                choice.checkNoTools()
                require(choice["index"] == null || choice["index"] == JsonPrimitive(0))
                val delta = choice.getValue("delta").jsonObject
                delta.checkNoTools()
                require(delta.string("role") in setOf(null, "assistant"))
                when (val content = delta["content"]) {
                    null, JsonNull -> Unit
                    is JsonArray -> text.append(blocks(content))
                    else -> text.append(checkNotNull(delta.string("content")))
                }
                stop = choice.string("finish_reason")
                require(stop == null || stop == "stop" || stop == "length")
            }
            usage = if (managedModel != null) managedUsage(obj, managedModel) else obj["usage"] is JsonObject && stop != null
            require(choices.isNotEmpty() || usage)
            require(!usage || stop != null)
        }

        private fun responses(obj: JsonObject, type: String?): Boolean {
            when (type) {
                "response.output_text.delta" -> text.append(checkNotNull(obj.string("delta")))
                "response.output_item.added", "response.output_item.done" -> {
                    val item = obj.getValue("item").jsonObject
                    item.checkNoTools()
                    require(item.string("type") in setOf("message", "reasoning"))
                    if (item.string("type") == "message" && item["content"] != null) blocks(item["content"])
                }
                "response.content_part.added", "response.content_part.done" -> {
                    val part = obj.getValue("part").jsonObject
                    part.checkNoTools()
                    require(part.string("type") == "output_text")
                }
                "response.created", "response.in_progress", "response.output_text.done",
                "response.reasoning_summary_part.added", "response.reasoning_summary_part.done",
                "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done",
                "response.reasoning_text.delta", "response.reasoning_text.done", "response.reasoning.delta" -> Unit
                "response.completed" -> {
                    val response = obj.getValue("response").jsonObject
                    response.checkNoTools()
                    stop = response.string("status")
                    require(stop == "completed")
                    if ("output" in response || "output_text" in response) {
                        val final = single(response, protocol).first.trim()
                        require(text.isEmpty() || text.toString().trim() == final)
                        if (text.isEmpty()) text.append(final)
                    }
                    return true
                }
                else -> throw IOException()
            }
            return false
        }

        private fun anthropic(obj: JsonObject, type: String?): Boolean {
            if (type == "ping") return false
            if (type == "message_start") {
                require(!started)
                val message = obj.getValue("message").jsonObject
                message.checkNoTools()
                require(message.string("role") == "assistant" && message.getValue("content").jsonArray.isEmpty())
                started = true
                return false
            }
            require(started && (stop == null || type == "message_stop"))
            if (type?.startsWith("content_block_") == true) require(obj["index"] == JsonPrimitive(index))
            when (type) {
                "content_block_start" -> {
                    require(block == null)
                    val part = obj.getValue("content_block").jsonObject
                    part.checkNoTools()
                    block = part.string("type")
                    require(block in setOf("text", "thinking", "redacted_thinking"))
                    if (block == "text") text.append(checkNotNull(part.string("text")))
                }
                "content_block_delta" -> {
                    val delta = obj.getValue("delta").jsonObject
                    delta.checkNoTools()
                    when (delta.string("type")) {
                        "text_delta" -> {
                            require(block == "text")
                            text.append(checkNotNull(delta.string("text")))
                        }
                        "thinking_delta", "signature_delta" -> require(block == "thinking")
                        else -> throw IOException()
                    }
                }
                "content_block_stop" -> {
                    require(block != null)
                    block = null
                    index++
                }
                "message_delta" -> {
                    require(block == null)
                    val delta = obj.getValue("delta").jsonObject
                    delta.checkNoTools()
                    stop = checkNotNull(delta.string("stop_reason"))
                }
                "message_stop" -> return stop != null && block == null
                else -> throw IOException()
            }
            return false
        }
    }

    private val byokLazy = lazy {
        SolSharedHttp.newBuilder().apply {
            // Isolated pool with resilient IPv4-first cached DNS, HTTP/2 ping keepalive, and no built-in trial signers.
            interceptors().clear()
            networkInterceptors().clear()
        }.connectionPool(ConnectionPool(8, 3, TimeUnit.MINUTES))
            .pingInterval(25, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS).build()
    }
    private val byok by byokLazy

    internal fun evictIdleConnections() {
        if (byokLazy.isInitialized()) {
            runCatching { byok.connectionPool.evictAll() }
        }
    }

    private class Once(private val bytes: ByteArray) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }

    suspend fun direct(
        route: PrimaryRouteSnapshot, encoded: String, secrets: List<String> = emptyList(), current: () -> Boolean,
    ): String = direct(route, encoded, secrets, onDelta = null, current = current)

    suspend fun direct(
        route: PrimaryRouteSnapshot, encoded: String, secrets: List<String> = emptyList(),
        onDelta: ((CharSequence) -> Unit)?, current: () -> Boolean,
    ): String = send(route, endpoint(route), encoded, secrets, onDelta, current)

    suspend fun directForSkydive(
        route: PrimaryRouteSnapshot, encoded: String, secrets: List<String> = emptyList(),
        onDelta: ((CharSequence) -> Unit)? = null, current: () -> Boolean,
    ): String = send(route, endpointForSkydive(route), encoded, secrets, onDelta, current)

    private suspend fun send(
        route: PrimaryRouteSnapshot, url: HttpUrl, encoded: String, secrets: List<String>,
        onDelta: ((CharSequence) -> Unit)?, current: () -> Boolean,
    ): String {
        if (!current()) throw IOException()
        val wire = protocol(route)
        val bytes = encoded.toByteArray()
        require(bytes.size <= MAX_BYTES)
        val request = Request.Builder().url(url).post(Once(bytes)).header("Accept", "text/event-stream, application/json")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store").build()
        val sent = AtomicBoolean()
        val http = byok.newBuilder().addNetworkInterceptor { chain ->
            if (!current() || chain.request().url != url || !sent.compareAndSet(false, true)) throw IOException()
            val outbound = chain.request().newBuilder()
            if (wire == Gateway.PROTO_ANTHROPIC) outbound.header("anthropic-version", "2023-06-01")
            if (route.apiKey.isNotBlank()) when (wire) {
                Gateway.PROTO_ANTHROPIC -> outbound.header("x-api-key", route.apiKey)
                Gateway.PROTO_GEMINI -> outbound.header("x-goog-api-key", route.apiKey)
                else -> outbound.header("Authorization", "Bearer " + route.apiKey)
            }
            chain.proceed(outbound.build())
        }.build()
        return withTimeout(185_000L) {
            suspendCancellableCoroutine { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(ModelServiceUnavailable.stream(e))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                if (!current()) throw IOException()
                                if (it.code != 200) throw ModelServiceUnavailable.http(it)
                                val mime = it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                                read(
                                    checkNotNull(it.body).source(), wire, secrets, mime = mime, onDelta = onDelta,
                                    active = { continuation.isActive },
                                )
                            }
                        } catch (failure: Exception) {
                            continuation.resumeWithException(ModelServiceUnavailable.stream(failure))
                            return
                        }
                        if (current()) continuation.resume(result)
                        else continuation.resumeWithException(IOException())
                    }
                })
            }
        }
    }
}
