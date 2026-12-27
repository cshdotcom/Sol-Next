// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.bridge.ManagedChatRoute
import ai.sol.next.canvas.MyDotWire
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolMeshClient.ChatMessage
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import ai.sol.next.freefall.FreefallVisionWire
import ai.sol.next.settings.SolModelCredentials
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchStore
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.BufferedSource
import okio.utf8Size

/** A route is pinned for an entire turn. Only open() can bind a different account or destination. */
internal class UniversalSkydiveModelSession(
    private val resolve: () -> Selection?,
    private val transport: Transport,
    private val changes: List<StateFlow<*>> = emptyList(),
) {
    constructor(app: SolNextApp) : this(
        { active(app) }, AppTransport(app),
        listOf(app.auth.account, app.managedModelChoice, app.settings.primaryRouteConfig,
            app.settings.deepseekEffort, app.settings.customModelProfiles, app.settings.customApiKey,
            app.settings.customApiBaseUrl, app.settings.customApiProtocol, app.settings.customModelId,
            app.ccSwitch.state, app.trialGateway.state, app.settings.charitySpentYuan),
    )

    // Keep credentials out of generated data-class toString() methods and capability keys.
    class Selection(
        val selected: SelectedBuilderRoute?,
        val owner: SolUserAccount? = null,
        val consent: ModelServiceSelection? = null,
        val primary: PrimaryRouteSnapshot? = null,
        val trial: TrialState? = null,
        val explicitCharity: Boolean = false,
        val spentYuan: Double = 0.0,
    ) {
        fun sameRoute(other: Selection): Boolean {
            if (owner !== other.owner || consent !== other.consent || selected != other.selected ||
                primary != other.primary || explicitCharity != other.explicitCharity ||
                trial?.sessionToken != other.trial?.sessionToken) return false
            // Recording the first local debit can populate the trial display profile. It must not
            // cancel its own turn. A gateway session, by contrast, is bound to its identity and URL.
            if (trial?.sessionToken.isNullOrBlank()) return true
            return trial?.uid == other.trial?.uid && trial?.gatewayUrl == other.trial?.gatewayUrl &&
                trial?.channelMode == other.trial?.channelMode && trial?.signedIn == other.trial?.signedIn &&
                trial?.explicitlySignedOut == other.trial?.explicitlySignedOut
        }

        fun gateway(): PrimaryRouteSnapshot? {
            val state = trial ?: return null
            val remaining = state.remainingYuan.toDoubleOrNull() ?: state.totalRemainingYuan.toDoubleOrNull() ?: return null
            if (!state.signedIn || state.explicitlySignedOut || state.shadowReviewPending || state.channelMode != "gateway" ||
                state.sessionToken.isBlank() || state.gatewayUrl.isBlank() || !remaining.isFinite() || remaining <= 0.005) return null
            return PrimaryRouteSnapshot(state.gatewayUrl.trimEnd('/') + "/v2/trial/v1", state.sessionToken,
                SolMeshClient.DEFAULT_MODEL, Gateway.PROTO_OPENAI, suppressCloudFallback = true)
        }

        fun route(): PrimaryRouteSnapshot {
            val chosen = selected?.routeSnapshot
            if (consent != null) {
                require(consent.matchesAccount(owner))
                require(selected != null && ManagedChatRoute.isManaged(selected) &&
                    selected.candidate.profileId == ManagedChatRoute.profile(consent))
                return checkNotNull(chosen)
            }
            require(selected == null || !ManagedChatRoute.isManaged(selected))
            val route = when {
                explicitCharity -> primary?.takeIf { it.isBuiltInCharity } ?: chosen?.takeIf { it.isBuiltInCharity }
                    ?: checkNotNull(gateway())
                chosen?.isBuiltInCharity == true || chosen?.baseUrl?.contains("/v2/trial/", true) == true -> chosen
                selected == null || selected.autoStrongestFallback -> checkNotNull(primary ?: chosen)
                else -> checkNotNull(chosen)
            }
            require(route.apiKey.isEmpty() || route.apiKey != owner?.sessionToken)
            val url = Gateway.normalizeGatewayBaseUrl(route.baseUrl).toHttpUrl()
            val gateway = url.encodedPath.contains("/v2/trial/", true) ||
                (route.apiKey.isNotEmpty() && route.apiKey == trial?.sessionToken)
            if (route.isBuiltInCharity || gateway) {
                require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                    route.baseUrl.none { it.isISOControl() || it in "?#\\" } && route.apiKey.isNotBlank())
                if (gateway) {
                    val expected = checkNotNull(gateway())
                    require(route.baseUrl.trimEnd('/') == expected.baseUrl && route.apiKey == expected.apiKey)
                } else {
                    require(spentYuan >= 0.0 && spentYuan < SolNextApp.BUILTIN_CHARITY_GRANT_YUAN - 0.005)
                    require(trial?.explicitlySignedOut != true && trial?.shadowReviewPending != true)
                }
                // Only local charity usage is debited by Mesh. The gateway meters its own session.
                return route.copy(isBuiltInCharity = !gateway, allowKeylessLocal = false, suppressCloudFallback = true)
            }
            val bound = if (route.apiKey.isEmpty() && SolCcSwitchStore.isLocalEndpoint(url.toString()))
                route.copy(allowKeylessLocal = true) else route
            MyDotWire.endpointForSkydive(bound)
            return bound
        }
    }

    interface Transport {
        suspend fun direct(route: PrimaryRouteSnapshot, encoded: String, secrets: List<String>,
            onDelta: ((CharSequence) -> Unit)?, current: () -> Boolean): String =
            MyDotWire.directForSkydive(route, encoded, secrets, onDelta, current)
        suspend fun managed(consent: ModelServiceSelection, body: JsonObject, consume: (BufferedSource) -> String): String
        suspend fun metered(route: PrimaryRouteSnapshot, messages: List<ChatMessage>, onToken: (String) -> Unit): String
    }

    private class AppTransport(private val app: SolNextApp) : Transport {
        override suspend fun managed(consent: ModelServiceSelection, body: JsonObject, consume: (BufferedSource) -> String) =
            app.managedModelClient(consent).chat(consent, body, consume)

        override suspend fun metered(route: PrimaryRouteSnapshot, messages: List<ChatMessage>,
            onToken: (String) -> Unit): String {
            val response = try {
                withContext(SolMeshClient.VoiceRetryBudget) {
                    app.mesh.streamChat(modelAlias = route.model, messages = messages, routeOverride = route,
                        reasoningEffort = app.settings.deepseekEffort.value, onToken = onToken)
                }
            } catch (e: SolMeshClient.HttpFailure) {
                // Keep the same one-shot image fallback semantics for metered routes as direct
                // routes. Other HTTP failures retain their existing error handling.
                if (e.statusCode in IMAGE_PAYLOAD_REJECTION_CODES) throw ModelServiceUnavailable.http(e.statusCode)
                throw e
            }
            require(response.toolCalls.isEmpty() && response.finishReason !in setOf("length", "max_tokens", "content_filter"))
            return response.text
        }
    }

    private data class CapabilityCacheKey(
        val endpoint: String,
        val model: String,
        val protocol: String,
    )

    private class Binding(val selection: Selection) {
        val route = selection.route()
        val consent = selection.consent
        val metered = route.isBuiltInCharity || route.baseUrl.trimEnd('/').endsWith("/v2/trial/v1")
        val protocol = if (consent != null) Gateway.PROTO_OPENAI else MyDotWire.protocol(route)
        val model = if (consent != null) Service.MODEL else route.model
        val capabilityModel = if (consent != null) Service.CLI_MODEL else route.model
        val secrets = listOfNotNull(route.apiKey, selection.owner?.sessionToken, selection.trial?.sessionToken)
            .filter(String::isNotBlank).distinct()
        // The endpoint identifies the provider, and protocol is part of the actual image wire
        // contract. Never put account keys or session tokens in the cache key.
        val key = CapabilityCacheKey(route.baseUrl.trimEnd('/'), route.model, protocol)
        val label: String

        init {
            require(route.model.isNotBlank() && route.model.length <= 200 && route.model.none(Char::isISOControl))
            require(secrets.none { it in route.baseUrl || it in route.model })
            val name = when {
                consent != null -> Service.DISPLAY_MODEL
                metered -> "免费额度"
                route == selection.selected?.routeSnapshot -> selection.selected.candidate.displayName.ifBlank { route.model }
                else -> route.model
            }
            label = name.takeIf {
                it.length <= 200 && "://" !in it && SolMeshClient.sanitizeErrorText(it) == it &&
                    it.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT || c in "?#&@\\" } &&
                    secrets.none { secret -> secret in it }
            } ?: "当前模型"
        }

        fun valid(now: Selection?): Boolean {
            if (now == null || !selection.sameRoute(now)) return false
            if (route.isBuiltInCharity) return now.spentYuan >= 0.0 &&
                now.spentYuan < SolNextApp.BUILTIN_CHARITY_GRANT_YUAN - 0.005 &&
                now.trial?.shadowReviewPending != true && now.trial?.explicitlySignedOut != true
            return !metered || now.gateway() != null
        }
    }

    internal data class LiveRouteSpec(
        val backend: LiveVideoBackend,
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String,
    )

    private val binding = AtomicReference<Binding?>()
    private val inFlight = AtomicBoolean()
    val supportsImage: Boolean get() = binding.get()?.let { bound ->
        !SolAnyModelMasterEngine.isKnownTextOnlyModel(bound.capabilityModel, bound.route.baseUrl) &&
            textOnlyCache[bound.key] != true
    } == true

    /** Returns a direct Track-1 live-video-stream spec ONLY for eligible BYOK Gemini Live / Realtime models. */
    fun liveVideoSpec(): LiveRouteSpec? {
        val bound = binding.get() ?: return null
        if (bound.consent != null || bound.metered) return null
        val backend = SkydiveLiveVideoProtocol.detectBackend(
            protocol = bound.protocol,
            baseUrl = bound.route.baseUrl,
            model = bound.model,
        ) ?: return null
        val key = bound.route.apiKey.trim().takeIf { it.isNotEmpty() } ?: return null
        return LiveRouteSpec(
            backend = backend,
            baseUrl = bound.route.baseUrl,
            apiKey = key,
            model = bound.model,
            protocol = bound.protocol,
        )
    }

    @Synchronized fun open(): String? {
        if (current()) return binding.get()?.label
        val next = try { Binding(resolve() ?: return null) } catch (_: Exception) { return null }
        binding.set(next)
        return next.label.takeIf { current() }
    }

    fun current(): Boolean {
        val bound = binding.get() ?: return false
        val valid = try { bound.valid(resolve()) } catch (_: Exception) { false }
        if (!valid) binding.compareAndSet(bound, null)
        return valid && binding.get() === bound
    }

    private fun selectionEvents() = merge(*changes.map { flow -> flow.map { Unit } }.toTypedArray()).conflate()

    suspend fun observeInvalidation(onChanged: () -> Unit) {
        selectionEvents().collect { if (!current()) onChanged() }
    }

    suspend fun decide(
        system: String, user: String, jpegBase64: String?, onDelta: ((CharSequence) -> Unit)? = null,
        textOnlyUser: () -> String = { user },
    ): String {
        if (!inFlight.compareAndSet(false, true)) throw IOException()
        try {
            val bound = binding.get() ?: throw IOException()
            return withContext(Dispatchers.IO) {
                val job = coroutineContext.job
                fun pinned() = job.isActive && binding.get() === bound && current()
                val observed = Array<Any?>(changes.size) { changes[it].value }
                check(pinned())
                val observer = if (changes.isEmpty()) null else launch(start = CoroutineStart.UNDISPATCHED) {
                    selectionEvents().first { !pinned() }
                    job.cancel()
                }
                try {
                    val emitted = AtomicBoolean()
                    val delta: (CharSequence) -> Unit = { partial ->
                        if (partial.isNotEmpty() && job.isActive && binding.get() === bound) {
                            // Close the race between a Settings change and its coroutine collector.
                            // The steady state is just reference reads, without a route lookup per token.
                            for (i in observed.indices) {
                                val value = changes[i].value
                                if (observed[i] !== value) {
                                    check(pinned())
                                    observed[i] = value
                                }
                            }
                            emitted.set(true)
                            onDelta?.invoke(partial)
                        }
                    }
                    val image = jpegBase64?.takeIf { supportsImage }
                    try {
                        request(bound, system, if (image == null && jpegBase64 != null) textOnlyUser() else user,
                            image, delta, ::pinned)
                    } catch (e: ModelServiceUnavailable) {
                        if (image == null || !e.rejectedPayload || !pinned()) throw e
                        textOnlyCache[bound.key] = true
                        // A partial stream may already have affected the screen. Learn the capability
                        // for the next turn, but never replay this one.
                        if (emitted.get()) throw e
                        try {
                            request(bound, system, textOnlyUser(), null, delta, ::pinned)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            throw IOException() // No third attempt, including an outer transient retry.
                        }
                    }
                } finally {
                    observer?.cancel()
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (current() && e is ModelServiceUnavailable) throw e
            throw IOException()
        } finally {
            inFlight.set(false)
        }
    }

    private suspend fun request(
        bound: Binding, system: String, user: String, image: String?, delta: (CharSequence) -> Unit,
        current: () -> Boolean,
    ): String {
        check(current())
        // The stateless encoder enforces the same JPEG, message and protocol limits as physical capture.
        val body = FreefallVisionWire.payload(bound.protocol, bound.model, system, user, image)
        val encoded = body.toString()
        require(encoded.utf8Size() <= FreefallVisionWire.MAX_BYTES)
        require(bound.secrets.none { it in encoded || it in user || it in system })
        check(current())
        val reply = when {
            bound.consent != null -> transport.managed(bound.consent, body) { source ->
                MyDotWire.read(source, bound.protocol, bound.secrets, managed = true, onDelta = delta,
                    active = { binding.get() === bound })
            }
            bound.metered -> {
                val text = StringBuilder()
                val messages = listOf(
                    ChatMessage("system", system),
                    ChatMessage("user", user, imageBase64Png = image, imageMime = "image/jpeg"),
                )
                var suppressed = false
                transport.metered(bound.route, messages) { token ->
                    val from = text.length
                    if (!suppressed && token.isNotEmpty() && from + token.length <= 12_000) {
                        text.append(token)
                        suppressed = bound.secrets.any { text.indexOf(it, (from - it.length + 1).coerceAtLeast(0)) >= 0 }
                        if (!suppressed) delta(text)
                    } else if (token.isNotEmpty()) suppressed = true
                }.also { require(!suppressed) }
            }
            else -> transport.direct(bound.route, encoded, bound.secrets, delta, current)
        }
        check(current())
        require(reply.isNotBlank() && reply.length <= 12_000 && "回复已截断 · Reply truncated" !in reply)
        require(reply.none { it.isISOControl() && it !in "\n\t\r" } && bound.secrets.none { it in reply })
        return reply
    }

    companion object {
        private val IMAGE_PAYLOAD_REJECTION_CODES = setOf(400, 413, 415, 422)
        private val textOnlyCache = ConcurrentHashMap<CapabilityCacheKey, Boolean>()

        /** Only restore the exact user alias from the active profile that owns BOTH URL and key. */
        internal fun activeAlias(
            snap: PrimaryRouteSnapshot, cfg: SolSettingsStore.AtomicPrimaryRouteConfig,
            ccProfile: () -> SolCcSwitchStore.ProviderProfile?,
        ): String {
            if (snap.isBuiltInCharity || snap.baseUrl.contains("/v2/trial/", true)) return snap.model
            val settingsMatch = cfg.baseUrl == snap.baseUrl && cfg.apiKey == snap.apiKey
            if (cfg.activeProfileId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID || !settingsMatch) {
                val cc = ccProfile()
                if (cc != null && cc.baseUrl.trim() == snap.baseUrl && cc.apiKey.trim() == snap.apiKey &&
                    cc.chatModel.isNotBlank()) return cc.chatModel.trim()
            }
            return if (settingsMatch) cfg.model.trim().ifBlank { snap.model } else snap.model
        }

        private fun active(app: SolNextApp): Selection {
            val cfg = app.settings.primaryRouteConfig.value
            val trial = app.trialGateway.state.value
            val owner = app.auth.account.value
            check(!app.settings.usesCodexSubscription(owner?.uid.orEmpty()))
            val selected = app.workbenchRuntime.resolveActiveChatCliRoute()
            val consent = selected?.let { ManagedChatRoute.bind(app, it) }
            if (consent != null) return Selection(selected, owner, consent, trial = trial)
            check(app.activeManagedModel() == null)
            // The general chat resolver may migrate an old quota profile to BYOK. An explicit
            // Skydive quota turn must stay on either its own gateway or its own metered key.
            if (cfg.isBuiltInCharity) {
                val builtIn = if (trial.channelMode == "gateway" && trial.sessionToken.isNotBlank()) null else {
                    SolModelCredentials.deepseekApiKey().takeIf { it.isNotBlank() }?.let {
                        PrimaryRouteSnapshot(SolModelCredentials.CHAT_URL, it, SolMeshClient.DEFAULT_MODEL,
                            Gateway.PROTO_OPENAI, isBuiltInCharity = true, suppressCloudFallback = true)
                    }
                }
                return Selection(null, owner, primary = builtIn, trial = trial, explicitCharity = true,
                    spentYuan = app.computeBuiltInCharitySpentYuan())
            }
            val primary = if (selected == null || selected.autoStrongestFallback) app.resolvePrimaryRouteSnapshot() else null
            val snap = primary ?: checkNotNull(selected).routeSnapshot
            val model = activeAlias(snap, cfg) { app.ccSwitch.activeChatProfile() }
            val exact = if (model == snap.model) snap else snap.copy(model = model)
            val cli = if (selected != null && primary == null && exact !== snap)
                selected.copy(routeSnapshot = exact, candidate = selected.candidate.copy(displayName = model, modelId = model))
            else selected
            return Selection(cli, owner, primary = primary?.let { exact }, trial = trial,
                spentYuan = if (exact.isBuiltInCharity) app.computeBuiltInCharitySpentYuan() else 0.0)
        }
    }
}
