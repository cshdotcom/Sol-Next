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
        val model = Models.normalizeBareModelId(route.model)
        if (selected.candidate.profileId.startsWith(Service.PROFILE_ID + ":") ||
            route.isBuiltInCharity || model.isBlank() || route.apiKey.isBlank() ||
            Models.isOpenAiReasoningModel(model) || SolWebModelCatalog.isNonReasoningUtilityModel(route.model)) return false
        // Saved profiles describe how to select a protocol. Check the transport
        // the CLI actually uses, including automatically selected Chat routes.
        if (wire != Gateway.PROTO_OPENAI && !(wire == Gateway.PROTO_GEMINI &&
                AiStudioInference.isStudio(route.baseUrl) && model.startsWith("gemini-"))) return false
        val url = route.baseUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null &&
            Gateway.normalizeGatewayBaseUrl(route.baseUrl).toHttpUrlOrNull()?.host == url.host
    }

    fun supportsImages(selected: SelectedBuilderRoute): Boolean = supported(selected) &&
        Models.isKnownVisionModel(ManagedChatRoute.capabilityModel(selected), selected.routeSnapshot.baseUrl)
}
