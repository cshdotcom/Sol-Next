// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine as Models
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Capability checks for the active CLI route. No client, separate request, or response loop. */
internal object SharedScreenReaction {
    fun supported(selected: SelectedBuilderRoute): Boolean {
        if (ManagedChatRoute.isManaged(selected)) return true
        val route = selected.routeSnapshot
        val wire = Gateway.resolveCodexWireProtocol(route.baseUrl, route.protocol, route.model)
        val studio = AiStudioInference.isStudio(route.baseUrl) &&
            wire in setOf(Gateway.PROTO_GEMINI, Gateway.PROTO_OPENAI) &&
            Models.normalizeBareModelId(route.model).startsWith("gemini-") &&
            !SolWebModelCatalog.isNonReasoningUtilityModel(route.model)
        if (selected.candidate.profileId.startsWith(Service.PROFILE_ID + ":") ||
            route.isBuiltInCharity || route.model.isBlank() || route.apiKey.isBlank() ||
            (!studio && Gateway.normalizeProtocol(route.protocol) != Gateway.PROTO_OPENAI) ||
            Models.isOpenAiReasoningModel(Models.normalizeBareModelId(route.model))) return false
        val url = route.baseUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null &&
            Gateway.normalizeGatewayBaseUrl(route.baseUrl).toHttpUrlOrNull()?.host == url.host
    }

    fun supportsImages(selected: SelectedBuilderRoute): Boolean = supported(selected) &&
        Models.isKnownVisionModel(selected.routeSnapshot.model, selected.routeSnapshot.baseUrl)
}
