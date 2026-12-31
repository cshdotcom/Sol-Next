// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.hyper.SolBuilderModelSelector
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Native desktop auth applies to the selected primary only. The local listener remains for phone MCP. */
internal enum class OfficialCodex(val method: String) {
    SUBSCRIPTION("chatgpt"), API("api");

    companion object {
        const val CHATGPT = "ChatGPT"
        private const val PROFILE = "official_chatgpt_subscription"
        private const val API_BASE = "https://api.openai.com/v1"

        fun subscription(): SolBuilderModelSelector.SelectedBuilderRoute {
            // UI metadata only. Codex chooses the model from its own catalog and loads its own OAuth file.
            val snap = SolMeshClient.PrimaryRouteSnapshot(
                API_BASE, "", CHATGPT, SolProviderGateway.PROTO_OPENAI_RESPONSES, false, false,
            )
            return SolBuilderModelSelector.SelectedBuilderRoute(
                SolBuilderModelSelector.CandidateModel(PROFILE, CHATGPT, API_BASE, CHATGPT, "", snap.protocol),
                snap, "", false, 100,
            )
        }

        fun apiEndpoint(base: String): Boolean {
            val url = base.trim().toHttpUrlOrNull() ?: return false
            return url.isHttps && url.host == "api.openai.com" && url.port == 443 &&
                url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
                url.encodedPath.trimEnd('/') in setOf("", "/v1", "/v1/responses")
        }

        // An API key profile using Responses uses the same account-bound Android
        // transport as other Responses profiles. Subscription OAuth remains CLI-only.
        fun webMode(selected: SolBuilderModelSelector.SelectedBuilderRoute): OfficialCodex? =
            mode(selected)?.takeUnless { it == API &&
                SolProviderGateway.normalizeProtocol(selected.routeSnapshot.protocol) in
                    setOf(SolProviderGateway.PROTO_OPENAI_RESPONSES, SolProviderGateway.PROTO_AUTO_RESPONSES) }

        fun mode(selected: SolBuilderModelSelector.SelectedBuilderRoute): OfficialCodex? {
            val route = selected.routeSnapshot
            if (selected.candidate.profileId == PROFILE && selected == subscription()) return SUBSCRIPTION
            if (!apiEndpoint(route.baseUrl) || route.apiKey.isBlank() || route.apiKey.any { it.isISOControl() }) return null
            return API.takeIf {
                SolProviderGateway.normalizeProtocol(route.protocol) in
                    setOf(SolProviderGateway.PROTO_AUTO, SolProviderGateway.PROTO_OPENAI_RESPONSES,
                        SolProviderGateway.PROTO_AUTO_RESPONSES, SolProviderGateway.PROTO_OPENAI)
            }
        }
    }
}

/** In-memory identity only. Never put a credential or its digest in a picker slug. */
internal class ChatEndpoint(snap: SolMeshClient.PrimaryRouteSnapshot, managed: Boolean) {
    private val fields = listOf(
        SolProviderGateway.normalizeGatewayBaseUrl(snap.baseUrl), snap.model.trim(),
        SolProviderGateway.normalizeProtocol(snap.protocol), snap.apiKey.trim(), managed.toString(),
    )
    override fun equals(other: Any?) = other is ChatEndpoint && fields == other.fields
    override fun hashCode() = fields.hashCode()
}
