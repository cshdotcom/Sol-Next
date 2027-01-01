// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.freefall

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.bridge.ManagedChatRoute
import ai.sol.next.canvas.MyDotWire
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okio.utf8Size

/**
 * Scope one instance to one explicitly confirmed physical-screen takeover.
 * This class cannot capture a screen or execute a command. The owner supplies
 * each frame and must recheck current() before acting on a parsed instruction.
 */
internal class FreefallVision(private val app: SolNextApp) {
    private val binding = AtomicReference<FreefallModelBinding?>(null)
    private val inFlight = AtomicBoolean()
    private var opened = false

    // Never silently rebind a previous confirmation, even to the same model label.
    @Synchronized fun open(): String? {
        if (opened) return if (current()) binding.get()?.name else null
        opened = true
        return try {
            val owner = checkNotNull(app.auth.account.value)
            val selected = checkNotNull(app.workbenchRuntime.resolveActiveChatCliRoute())
            val session = FreefallModelBinding(owner, selected, ManagedChatRoute.bind(app, selected))
            // Physical takeover always requires an image. Fail before capturing a frame.
            if (!session.supportsImage) return null
            binding.set(session)
            session.name.takeIf { current() }
        } catch (_: Exception) {
            binding.set(null)
            null
        }
    }

    fun current(): Boolean {
        val session = binding.get() ?: return false
        val valid = try {
            session.matches(app.auth.account.value, app.workbenchRuntime.resolveActiveChatCliRoute(),
                app.activeManagedModel())
        } catch (_: Exception) {
            false
        }
        if (!valid) binding.compareAndSet(session, null)
        return valid && binding.get() === session
    }

    suspend fun decide(
        system: String,
        user: String,
        jpegBase64: String?,
        onDelta: ((CharSequence) -> Unit)? = null,
    ): String {
        if (!inFlight.compareAndSet(false, true)) throw IOException()
        try {
            return withContext(Dispatchers.IO) {
                val selected = checkNotNull(binding.get())
                check(current())
                val job = coroutineContext.job
                val changes = listOf<StateFlow<*>>(
                    app.auth.account, app.managedModelChoice, app.settings.primaryRouteConfig,
                    app.settings.deepseekEffort, app.settings.customModelProfiles, app.settings.customApiKey,
                    app.settings.customApiBaseUrl, app.settings.customApiProtocol, app.settings.customModelId,
                    app.ccSwitch.state,
                )
                val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                    merge(*changes.map { flow -> flow.map { Unit } }.toTypedArray()).first { !current() }
                    job.cancel()
                }
                try {
                    selected.decide(system, user, jpegBase64, { job.isActive && current() }, onDelta) { consent, body, consume ->
                        app.managedModelClient(consent).chat(consent, body, consume)
                    }
                } finally {
                    observer.cancel()
                }
            }
        } catch (failure: Exception) {
            // Touch or barge-in may cancel a request without invalidating the user's selection.
            currentCoroutineContext().ensureActive()
            if (current() && failure is ModelServiceUnavailable) throw failure
            if (failure is TimeoutCancellationException && current()) throw ModelServiceUnavailable(true)
            // Never expose credentials, screen contents, the URL or a provider message.
            binding.set(null)
            throw IOException()
        } finally {
            inFlight.set(false)
        }
    }
}

/** Holds only the existing immutable account and model references for this run. */
internal class FreefallModelBinding(
    private val owner: SolUserAccount,
    private val selected: SelectedBuilderRoute,
    private val consent: ModelServiceSelection?,
) {
    private val route = selected.routeSnapshot
    private val protocol: String
    val name = consent?.displayName ?: selected.candidate.displayName
    val supportsImage = consent == null || !SolAnyModelMasterEngine.isKnownTextOnlyModel(
        ManagedChatRoute.capabilityModel(selected), route.baseUrl,
    )

    init {
        require(owner.uid.isNotBlank() && owner.sessionToken.isNotBlank() && owner.loggedInAtMs > 0)
        require(!selected.autoStrongestFallback && !route.isBuiltInCharity)
        require(name.isNotBlank() && name.length <= 200 && name.none {
            it.isISOControl() || it.category == CharCategory.FORMAT || it in "?#&@\\"
        })
        require("://" !in name && owner.sessionToken !in name && owner.sessionToken != route.apiKey)
        require(route.apiKey.isEmpty() || route.apiKey !in name)
        require(SolMeshClient.sanitizeErrorText(name) == name)
        if (consent != null) {
            require(consent.matchesAccount(owner) && ManagedChatRoute.matches(selected, consent))
            protocol = Gateway.PROTO_OPENAI
        } else {
            require(!ManagedChatRoute.isManaged(selected))
            MyDotWire.endpoint(route)
            protocol = MyDotWire.protocol(route)
        }
    }

    fun matches(account: SolUserAccount?, active: SelectedBuilderRoute?, managed: ModelServiceSelection?): Boolean =
        account === owner && active == selected && managed === consent

    // The managed transport owns ticket acquisition. Both paths issue exactly
    // one inference POST and consume its body as JSON or SSE, with no fallback.
    suspend fun decide(
        system: String, user: String, jpegBase64: String?, current: () -> Boolean,
        onDelta: ((CharSequence) -> Unit)? = null,
        managedChat: suspend (ModelServiceSelection, JsonObject, (okio.BufferedSource) -> String) -> String,
    ): String {
        check(current())
        val values = listOf(owner.sessionToken, route.apiKey).filter { it.length >= 6 }
        require(jpegBase64 == null || supportsImage)
        val model = consent?.model ?: route.model
        val body = FreefallVisionWire.payload(protocol, model, system, user, jpegBase64)
        val encoded = body.toString()
        require(encoded.utf8Size() <= FreefallVisionWire.MAX_BYTES)
        require(values.none { it in encoded || it in route.baseUrl || it in user || it in system })
        check(current())
        val reply = if (consent != null) {
            val job = currentCoroutineContext().job
            managedChat(consent, body) { source ->
                MyDotWire.read(
                    source, protocol, values, managedModel = consent.model, onDelta = onDelta,
                    active = { job.isActive },
                )
            }
        } else {
            MyDotWire.direct(route, encoded, values, onDelta = onDelta, current = current)
        }
        check(current())
        // A clipped reply could end in the middle of coordinates or a typed value.
        require(reply.isNotBlank() && reply.length <= 12_000 && "回复已截断 · Reply truncated" !in reply)
        require(reply.none { it.isISOControl() && it !in "\n\t\r" })
        require(values.none { it in reply })
        return reply
    }
}

internal object FreefallVisionWire {
    const val MAX_BYTES = 1024L * 1024

    fun payload(protocol: String, model: String, system: String, user: String, jpegBase64: String?): JsonObject {
        require(system.isNotBlank() && user.isNotBlank() && model.isNotBlank())
        require(system.length <= 65_536 && user.length <= 131_072 && model.length <= 200)
        if (jpegBase64 != null) {
            require(jpegBase64.length in 16..MAX_BYTES.toInt() && jpegBase64.length % 4 == 0)
            require(jpegBase64.startsWith("/9j/"))
            // Strict standard Base64 only. Never fetch an image, open a path,
            // decode pixels, persist a screenshot or silently omit a bad frame.
            // Only the last two decoded bytes are needed for EOI. Validate the alphabet in
            // place and decode the last two quartets, including any padding, instead of
            // allocating encoded and decoded copies of the entire screenshot.
            val tail = jpegBase64.length - 8
            for (i in 0 until tail) {
                val ch = jpegBase64[i]
                require(ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/')
            }
            val end = Base64.getDecoder().decode(jpegBase64.substring(tail))
            require(end[end.size - 2] == 0xff.toByte() && end.last() == 0xd9.toByte())
        }
        val gemini = protocol == Gateway.PROTO_GEMINI
        val responses = protocol == Gateway.PROTO_OPENAI_RESPONSES
        val message = if (jpegBase64 == null && protocol == Gateway.PROTO_OPENAI) {
            // DeepSeek official API and several OpenAI-compatible text-only endpoints strictly
            // require `content` as a plain JSON string when no image is attached.
            buildJsonObject {
                put("role", "user")
                put("content", user)
            }
        } else {
            val parts = buildJsonArray {
                add(buildJsonObject {
                    if (!gemini) put("type", if (responses) "input_text" else "text")
                    put("text", user)
                })
                if (jpegBase64 != null) add(image(protocol, jpegBase64))
            }
            buildJsonObject {
                put("role", "user")
                put(if (gemini) "parts" else "content", parts)
            }
        }
        return buildJsonObject {
            if (!gemini) {
                put("model", model)
                put("stream", true)
            }
            when (protocol) {
                Gateway.PROTO_OPENAI -> put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", system)
                    })
                    add(message)
                })
                Gateway.PROTO_OPENAI_RESPONSES -> {
                    put("instructions", system)
                    put("input", buildJsonArray { add(message) })
                    put("store", false)
                }
                Gateway.PROTO_ANTHROPIC -> {
                    put("system", system)
                    put("messages", buildJsonArray { add(message) })
                    put("max_tokens", 4096)
                }
                Gateway.PROTO_GEMINI -> {
                    put("systemInstruction", buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", system) }) })
                    })
                    put("contents", buildJsonArray { add(message) })
                }
                else -> throw IOException()
            }
        }
    }

    private fun image(protocol: String, data: String) = buildJsonObject {
        when (protocol) {
            Gateway.PROTO_OPENAI -> {
                put("type", "image_url")
                put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,$data") })
            }
            Gateway.PROTO_OPENAI_RESPONSES -> {
                put("type", "input_image")
                put("image_url", "data:image/jpeg;base64,$data")
            }
            Gateway.PROTO_ANTHROPIC -> {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", "image/jpeg")
                    put("data", data)
                })
            }
            Gateway.PROTO_GEMINI -> put("inlineData", buildJsonObject {
                put("mimeType", "image/jpeg")
                put("data", data)
            })
            else -> throw IOException()
        }
    }
}
