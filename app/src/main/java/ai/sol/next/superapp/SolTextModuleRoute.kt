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
        return PrimaryRouteSnapshot(
            baseUrl = url,
            apiKey = key,
            model = SolProviderGateway.enforceDeepSeekV41Flash(id, url),
            protocol = profile.protocol,
            allowKeylessLocal = local,
            suppressCloudFallback = true,
        )
    }

    // SolMeshClient gives a hybrid chain precedence over the primary route. An explicitly
    // assigned module must not send a second copy to a chat subscription or backup API.
    fun chain(fallback: () -> List<PrimaryRouteSnapshot>): List<PrimaryRouteSnapshot> =
        current()?.let { listOf(it) } ?: fallback()
}
