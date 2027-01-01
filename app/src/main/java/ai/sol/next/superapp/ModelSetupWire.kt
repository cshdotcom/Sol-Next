// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.bridge.VerifiedRelayRoutes
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.settings.SolSettingsStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One completed, user-initiated setup probe. Do not apply a result to a different key or model. */
internal class ModelSetupWire(
    private val base: String, private val key: String, private val model: String, private val wire: String,
) {
    internal fun matches(route: PrimaryRouteSnapshot): Boolean {
        if (wire != Gateway.PROTO_OPENAI && wire != Gateway.PROTO_OPENAI_RESPONSES) return false
        if (route.isBuiltInCharity || model.isBlank() || route.model != model || route.apiKey != key ||
            route.baseUrl != base || !CustomSetup.validBase(base) || base.endsWith("/v2/trial/v1") ||
            base.equals("https://api.solnext.app/v1/models-service/v1", ignoreCase = true) ||
            Gateway.normalizeProtocol(route.protocol) !in Gateway.automaticModes) return false
        return Gateway.resolveCodexWireProtocol(base, route.protocol, model) in
            setOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES)
    }

    internal fun remember(cache: VerifiedRelayRoutes, uid: String, profile: String, route: PrimaryRouteSnapshot) {
        if (uid.isBlank() || profile.isBlank() || !matches(route)) return
        cache.remember("${uid.length}:$uid$profile", route, wire)
    }

    /** The CLI reads its existing, expiring per-account preference on every turn.
     * Preserve the card's own automatic mode for other models and native adapters. */
    fun save(app: SolNextApp, owner: SolUserAccount?, profileId: String, ccSwitch: Boolean) {
        if (owner == null || app.auth.account.value !== owner || profileId.isBlank()) return
        app.appScope.launch(Dispatchers.IO) {
            if (app.auth.account.value !== owner) return@launch
            val settings = app.settings
            val activeId = settings.activeModelProfileId.value
            val cache = VerifiedRelayRoutes(File(app.noBackupFilesDir, "verified-relay-v1"))
            if (ccSwitch) {
                val state = app.ccSwitch.state.value
                val card = state.profiles.firstOrNull { it.id == profileId && !it.builtInRelay } ?: return@launch
                val route = PrimaryRouteSnapshot(card.baseUrl.trim(), card.apiKey.trim(), card.chatModel.trim(), card.protocol)
                if (app.auth.account.value !== owner) return@launch
                remember(cache, owner.uid, "cc_$profileId", route)
                if (state.activeChatProfileId == profileId && activeId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID)
                    remember(cache, owner.uid, profileId, route)
            } else {
                val card = settings.customModelProfiles.value.firstOrNull {
                    it.id == profileId && it.authMode != "subscription_oauth"
                } ?: return@launch
                val route = PrimaryRouteSnapshot(card.baseUrl.trim(), card.apiKey.trim(), card.modelId.trim(), card.protocol)
                if (app.auth.account.value !== owner) return@launch
                remember(cache, owner.uid, profileId, route)
                if (activeId == profileId) remember(cache, owner.uid, "active_chat_cli", route)
            }
        }
    }
}
