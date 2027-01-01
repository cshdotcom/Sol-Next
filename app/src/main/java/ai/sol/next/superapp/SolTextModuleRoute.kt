// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway

/** Resolve one selected profile per inference. Keep the module, model and endpoint together. */
internal class SolTextModuleRoute(
    private val module: String,
    private val selected: (String) -> SolCcSwitchStore.ProviderProfile?,
) {
    fun current(): PrimaryRouteSnapshot? {
        val profile = selected(module) ?: return null
        val preferred = when (module) {
            "agent" -> profile.agentModel
            "voice" -> profile.voiceModel
            else -> return null
        }
        val id = preferred.trim().ifEmpty { profile.chatModel.trim() }
        val url = profile.baseUrl.trim()
        if (id.isEmpty() || url.isEmpty() || SolCcSwitchStore.isPlaceholderEndpoint(url)) return null
        val local = SolCcSwitchStore.isLocalEndpoint(url)
        val key = profile.apiKey.trim()
        if (key.isEmpty() && !local) return null
        val model = SolProviderGateway.enforceDeepSeekV41Flash(id, url)
        return PrimaryRouteSnapshot(
            baseUrl = url,
            apiKey = key,
            model = model,
            protocol = protocolFor(profile, url, model),
            allowKeylessLocal = local,
            suppressCloudFallback = true,
        )
    }

    // Carry only an explicit operation for this model into the mesh. Keep its own
    // defaults when the catalog is silent, or a native or pasted method takes precedence.
    private fun protocolFor(profile: SolCcSwitchStore.ProviderProfile, url: String, model: String): String {
        val gateway = SolProviderGateway
        val configured = profile.protocol
        val metadata = gateway.catalogMetadata(url, model, profile.modelMetadata) ?: return configured
        val wire = metadata.advertisedProtocol ?: return configured
        return when (gateway.normalizeProtocol(configured)) {
            gateway.PROTO_AUTO, gateway.PROTO_NEWAPI, gateway.PROTO_SUB2API ->
                if (gateway.resolveCodexWireProtocol(url, configured, model, metadata) == wire) wire else configured
            else -> configured
        }
    }

    // SolMeshClient gives a hybrid chain precedence over the primary route. An explicitly
    // assigned module must not send a second copy to a chat subscription or backup API.
    fun chain(fallback: () -> List<PrimaryRouteSnapshot>): List<PrimaryRouteSnapshot> =
        current()?.let { listOf(it) } ?: fallback()
}
