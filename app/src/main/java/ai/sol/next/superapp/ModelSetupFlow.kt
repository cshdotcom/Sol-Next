// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupAdvisor.Provider
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One user-selected credential and one pinned origin for the whole setup.
 * Only a model which actually returned a usable response is eligible to become active. */
internal object ModelSetupFlow {
    enum class Stage { CATALOG, CHAT, VERIFY, SAVE }
    enum class Issue { CREDENTIAL, ACCESS, QUOTA, NETWORK, CATALOG, NO_MATCH, CHAT, CHANGED, STORE }
    data class Outcome(
        val issue: Issue? = null, val model: String = "", val count: Int = 0,
        /** Only the method which returned the completed answer for [model]. */
        val verifiedProtocol: String? = null,
    )

    /** Official credentials stay on the provider's own origin, even in the custom form. */
    fun officialProvider(address: String, key: String): Provider? {
        val url = address.trim().trimEnd('/')
        if (url.isBlank() || key.isBlank() || url.any { it.isWhitespace() || it in "?#@" }) return null
        val base = Gateway.normalizeGatewayBaseUrl(url).trimEnd('/')
        val provider = Provider.entries.firstOrNull { base == it.baseUrl ||
            url == "https://" + java.net.URI(it.baseUrl).host } ?: return null
        val parsed = ModelSetupAdvisor.parse(provider.baseUrl + "\n" + key)
        return provider.takeIf { !parsed.conflict && parsed.provider == it && parsed.key == key }
    }

    fun savedProvider(p: SolCcSwitchStore.ProviderProfile): Provider? {
        if (p.apiKey.isBlank() || p.builtInRelay || p.id.startsWith("settings_") ||
            p.baseUrl.any { it in "?#@" }) return null
        val origin = p.baseUrl.trimEnd('/')
        return Provider.entries.singleOrNull { it.baseUrl.trimEnd('/') == origin &&
            Gateway.normalizeProtocol(p.protocol) in setOf(Gateway.PROTO_AUTO, Gateway.normalizeProtocol(it.protocol),
                Gateway.automaticProtocol(it.baseUrl, it.protocol, p.chatModel)) }
    }

    /** Use the saved chat route verbatim. Alternate endpoints and other slots
     * must never receive a credential just because they share the same card. */
    fun savedCustom(p: SolCcSwitchStore.ProviderProfile): CustomSetup.Draft? {
        if (p.id.isBlank() || p.builtInRelay || p.id.startsWith("settings_") || p.id.startsWith("managed:") ||
            p.id.startsWith("builtin_") || p.id in setOf("relay_newapi", "relay_sub2api", "legacy_custom") ||
            p.id == ai.sol.next.auth.SolTrialGatewayClient.TRIAL_PROFILE_ID ||
            p.id == ai.sol.next.settings.SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID) return null
        if (!CustomSetup.validBase(p.baseUrl) || SolCcSwitchStore.isPlaceholderEndpoint(p.baseUrl) ||
            !CustomSetup.validKey(p.apiKey) || !CustomSetup.validModel(p.chatModel) ||
            p.apiKey in p.baseUrl || p.apiKey in p.chatModel) return null
        val protocol = Gateway.normalizeProtocol(p.protocol)
        if (protocol !in ModelSetupProbe.customProtocols ||
            protocol == Gateway.PROTO_AUTO && p.protocol.isNotBlank() && !p.protocol.equals("auto", true)) return null
        if (CustomSetup.rank(p.baseUrl, listOf(p.chatModel), p.modelMetadata, "balanced").singleOrNull() != p.chatModel)
            return null
        return CustomSetup.Draft(p.baseUrl, Gateway.automaticProtocol(p.baseUrl, protocol, p.chatModel),
            p.apiKey, p.chatModel, "balanced")
    }

    /** Read-only health check for one model and origin. No discovery, substitution or persistence. */
    suspend fun diagnose(
        model: String, current: () -> Boolean, check: suspend (List<String>) -> ModelSetupProbe.Result,
    ): Outcome {
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        if (!CustomSetup.validModel(model)) return Outcome(Issue.NO_MATCH)
        val reply = try {
            check(listOf(model))
        } catch (_: IOException) {
            ModelSetupProbe.Result(failure = ModelSetupProbe.Failure.NETWORK)
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        return when (reply.failure) {
            ModelSetupProbe.Failure.AUTH -> Outcome(Issue.CREDENTIAL)
            ModelSetupProbe.Failure.ACCESS -> Outcome(Issue.ACCESS)
            ModelSetupProbe.Failure.QUOTA -> Outcome(Issue.QUOTA)
            ModelSetupProbe.Failure.NETWORK -> Outcome(Issue.NETWORK)
            ModelSetupProbe.Failure.MODEL -> Outcome(Issue.NO_MATCH)
            ModelSetupProbe.Failure.INVALID -> Outcome(Issue.CHAT)
            null -> if (reply.model == model) Outcome(model = model, count = 1, verifiedProtocol = reply.protocol)
                else Outcome(Issue.CHAT)
        }
    }

    suspend fun run(
        provider: Provider?, key: String, preference: String,
        current: () -> Boolean,
        stage: (Stage) -> Unit,
        fetch: suspend () -> Gateway.ModelsFetchResult,
        check: suspend (List<String>) -> ModelSetupProbe.Result,
        save: suspend (String, Gateway.ModelsFetchResult, String) -> Boolean,
        custom: CustomSetup.Draft? = null,
        exactModel: String? = null,
    ): Outcome {
        if ((provider == null) == (custom == null) ||
            custom != null && (custom.key != key || !CustomSetup.validBase(custom.baseUrl)))
            return Outcome(Issue.CREDENTIAL)
        val keyless = key.isEmpty() && custom != null && exactModel != null && CustomSetup.keylessLocal(custom.baseUrl)
        if ((!keyless && key.isBlank()) || key.length > 1024 || key.any { it.isWhitespace() || it.isISOControl() })
            return Outcome(Issue.CREDENTIAL)
        if (!current()) return Outcome(Issue.CHANGED)
        // Explicit configuration never depends on /models or switches to a recommendation.
        val discovered = if (exactModel != null) {
            if (!CustomSetup.validModel(exactModel) || (key.isNotEmpty() && key in exactModel) ||
                (custom != null && custom.model != exactModel) ||
                !Gateway.isAllowedDeepSeekModel(exactModel, custom?.baseUrl ?: checkNotNull(provider).baseUrl, false))
                return Outcome(Issue.NO_MATCH)
            Gateway.ModelsFetchResult(true, listOf(exactModel))
        } else {
            stage(Stage.CATALOG)
            fetch()
        }
        // Private gateways often disable /models but include an explicit model in the
        // copied profile. Only test that supplied ID, never guess one across hosts.
        val result = if (custom != null && custom.model.isNotBlank() && !discovered.ok &&
            (discovered.catalogReceived || listOf("HTTP 403", "HTTP 404", "HTTP 405", "HTTP 501").any { it in discovered.message }))
            Gateway.ModelsFetchResult(true, listOf(custom.model)) else discovered
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        if (!result.ok) return Outcome(when {
            "401" in result.message -> Issue.CREDENTIAL
            "403" in result.message -> Issue.ACCESS
            "429" in result.message -> Issue.QUOTA
            result.catalogReceived -> Issue.NO_MATCH
            else -> Issue.CATALOG
        })
        val options = if (exactModel != null) listOf(exactModel) else if (custom != null) {
            val source = if (custom.model.isBlank()) result.models else listOf(custom.model)
            CustomSetup.rank(custom.baseUrl, source, result.modelMetadata, preference)
        } else ModelSetupAdvisor.rank(checkNotNull(provider), result.models, result.modelMetadata, preference)
        // A recommendation may choose any model in its prompt. Do not let a
        // chat-only model displace an advertised tool-capable model in auto mode.
        val facts = result.modelMetadata.associateBy { Gateway.catalogId(it.id, custom?.baseUrl ?: provider!!.baseUrl) }
        val toolReady = options.filter { facts[it]?.supportsTools == true }
        val ranked = (if (custom?.model.isNullOrBlank() && toolReady.isNotEmpty()) toolReady else options)
            .filter { it.length in 1..180 && (key.isEmpty() || !it.contains(key)) && it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*")) }
            .distinct().take(6)
        if (ranked.isEmpty()) return Outcome(Issue.NO_MATCH)
        suspend fun commit(model: String, verified: ModelSetupProbe.Result): Outcome {
            if (!current()) return Outcome(Issue.CHANGED)
            // Persist a routing preference, not a permanent override from one probe.
            // An opaque native gateway needs its authentication scheme on the next launch.
            val origin = custom?.baseUrl ?: checkNotNull(provider).baseUrl
            val requested = custom?.protocol ?: checkNotNull(provider).protocol
            val hint = when (verified.protocol) {
                Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI ->
                    if (facts[model]?.advertisedProtocol == verified.protocol && requested in Gateway.automaticModes)
                        requested else verified.protocol
                // A verified fallback on an exact model should be the next first attempt.
                // Keep auto negotiation enabled and leave multi-model recommendations alone.
                Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES -> {
                    if (exactModel == null || custom == null ||
                        Gateway.resolveCodexWireProtocol(origin, requested, model, facts[model]) == verified.protocol) requested
                    else if (verified.protocol == Gateway.PROTO_OPENAI) Gateway.PROTO_AUTO_CHAT
                    else Gateway.PROTO_AUTO_RESPONSES
                }
                else -> requested
            }
            val protocol = Gateway.automaticProtocol(origin, hint, model)
            stage(Stage.SAVE)
            // The first call always contacts ranked.first(), even if its text recommends a different model.
            // Only carry its actual method forward when committing that same tested route.
            return if (save(model, result, protocol)) Outcome(model = model, count = result.models.size,
                verifiedProtocol = verified.protocol.takeIf { custom != null })
                else Outcome(Issue.STORE)
        }
        stage(Stage.CHAT)
        val first = check(ranked)
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        if (first.failure == ModelSetupProbe.Failure.MODEL && ranked.size > 1) {
            stage(Stage.VERIFY)
            val backup = check(listOf(ranked[1]))
            currentCoroutineContext().ensureActive()
            if (!current()) return Outcome(Issue.CHANGED)
            if (backup.model == ranked[1] && backup.failure == null) return commit(ranked[1], backup)
            return Outcome(Issue.CHAT)
        }
        if (first.model !in ranked || first.failure != null) return Outcome(when (first.failure) {
            ModelSetupProbe.Failure.AUTH -> Issue.CREDENTIAL
            ModelSetupProbe.Failure.ACCESS -> Issue.ACCESS
            ModelSetupProbe.Failure.QUOTA -> Issue.QUOTA
            ModelSetupProbe.Failure.NETWORK -> Issue.NETWORK
            else -> Issue.CHAT
        })
        val choice = checkNotNull(first.model)
        if (choice != ranked.first()) {
            stage(Stage.VERIFY)
            val alternate = check(listOf(choice))
            currentCoroutineContext().ensureActive()
            if (alternate.model == choice && alternate.failure == null) return commit(choice, alternate)
        }
        return commit(ranked.first(), first)
    }
}
