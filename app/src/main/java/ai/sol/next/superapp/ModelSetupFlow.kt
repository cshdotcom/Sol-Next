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
    enum class Issue { CREDENTIAL, QUOTA, NETWORK, CATALOG, NO_MATCH, CHAT, CHANGED, STORE }
    data class Outcome(val issue: Issue? = null, val model: String = "", val count: Int = 0)

    fun savedProvider(p: SolCcSwitchStore.ProviderProfile): Provider? {
        if (p.apiKey.isBlank() || p.builtInRelay || p.id.startsWith("settings_") ||
            p.baseUrl.any { it in "?#@" }) return null
        val origin = p.baseUrl.trimEnd('/')
        return Provider.entries.singleOrNull { it.baseUrl.trimEnd('/') == origin &&
            Gateway.normalizeProtocol(p.protocol) in setOf(Gateway.PROTO_AUTO, Gateway.normalizeProtocol(it.protocol)) }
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
        if (protocol !in setOf(Gateway.PROTO_AUTO, Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES,
                Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI) ||
            protocol == Gateway.PROTO_AUTO && p.protocol.isNotBlank() && !p.protocol.equals("auto", true)) return null
        if (CustomSetup.rank(p.baseUrl, listOf(p.chatModel), p.modelMetadata, "balanced").singleOrNull() != p.chatModel)
            return null
        return CustomSetup.Draft(p.baseUrl, protocol, p.apiKey, p.chatModel, "balanced")
    }

    /** A read-only health check. No discovery, model substitution, persistence or fallback. */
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
            ModelSetupProbe.Failure.QUOTA -> Outcome(Issue.QUOTA)
            ModelSetupProbe.Failure.NETWORK -> Outcome(Issue.NETWORK)
            ModelSetupProbe.Failure.MODEL -> Outcome(Issue.NO_MATCH)
            ModelSetupProbe.Failure.INVALID -> Outcome(Issue.CHAT)
            null -> if (reply.model == model) Outcome(model = model, count = 1) else Outcome(Issue.CHAT)
        }
    }

    suspend fun run(
        provider: Provider?, key: String, preference: String,
        current: () -> Boolean,
        stage: (Stage) -> Unit,
        fetch: suspend () -> Gateway.ModelsFetchResult,
        check: suspend (List<String>) -> ModelSetupProbe.Result,
        save: suspend (String, Gateway.ModelsFetchResult) -> Boolean,
        custom: CustomSetup.Draft? = null,
    ): Outcome {
        if ((provider == null) == (custom == null) ||
            custom != null && (custom.key != key || !CustomSetup.validBase(custom.baseUrl)))
            return Outcome(Issue.CREDENTIAL)
        if (key.isBlank() || key.length > 1024 || key.any { it.isWhitespace() || it.isISOControl() })
            return Outcome(Issue.CREDENTIAL)
        if (!current()) return Outcome(Issue.CHANGED)
        stage(Stage.CATALOG)
        val discovered = fetch()
        // Private gateways often disable /models but include an explicit model in the
        // copied profile. Only test that supplied ID, never guess one across hosts.
        val result = if (custom != null && custom.model.isNotBlank() && !discovered.ok &&
            (discovered.catalogReceived || listOf("HTTP 404", "HTTP 405", "HTTP 501").any { it in discovered.message }))
            Gateway.ModelsFetchResult(true, listOf(custom.model)) else discovered
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        if (!result.ok) return Outcome(when {
            "401" in result.message || "403" in result.message -> Issue.CREDENTIAL
            "429" in result.message -> Issue.QUOTA
            result.catalogReceived -> Issue.NO_MATCH
            else -> Issue.CATALOG
        })
        val options = if (custom != null) {
            val source = if (custom.model.isBlank()) result.models else listOf(custom.model)
            CustomSetup.rank(custom.baseUrl, source, result.modelMetadata, preference)
        } else ModelSetupAdvisor.rank(checkNotNull(provider), result.models, result.modelMetadata, preference)
        val ranked = options
            .filter { it.length in 1..180 && !it.contains(key) && it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*")) }
            .distinct().take(6)
        if (ranked.isEmpty()) return Outcome(Issue.NO_MATCH)
        stage(Stage.CHAT)
        val first = check(ranked)
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome(Issue.CHANGED)
        if (first.failure == ModelSetupProbe.Failure.MODEL && ranked.size > 1) {
            stage(Stage.VERIFY)
            val backup = check(listOf(ranked[1]))
            currentCoroutineContext().ensureActive()
            if (!current()) return Outcome(Issue.CHANGED)
            if (backup.model == ranked[1] && backup.failure == null) {
                stage(Stage.SAVE)
                return if (save(ranked[1], result)) Outcome(model = ranked[1], count = result.models.size)
                    else Outcome(Issue.STORE)
            }
            return Outcome(Issue.CHAT)
        }
        if (first.model !in ranked || first.failure != null) return Outcome(when (first.failure) {
            ModelSetupProbe.Failure.AUTH -> Issue.CREDENTIAL
            ModelSetupProbe.Failure.QUOTA -> Issue.QUOTA
            ModelSetupProbe.Failure.NETWORK -> Issue.NETWORK
            else -> Issue.CHAT
        })
        val choice = checkNotNull(first.model)
        var verified = ranked.first()
        if (choice != verified) {
            stage(Stage.VERIFY)
            val alternate = check(listOf(choice))
            currentCoroutineContext().ensureActive()
            if (alternate.model == choice && alternate.failure == null) verified = choice
        }
        if (!current()) return Outcome(Issue.CHANGED)
        stage(Stage.SAVE)
        return if (save(verified, result)) Outcome(model = verified, count = result.models.size)
            else Outcome(Issue.STORE)
    }
}
