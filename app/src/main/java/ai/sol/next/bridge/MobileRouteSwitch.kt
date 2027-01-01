// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.bridge.SolAndroidWorkbenchRuntime.ConfiguredChatRoute
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
import ai.sol.next.settings.SolSettingsStore
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/**
 * A proposal freezes admission until the same renderer acknowledges it. A failure
 * leaves the gate closed until another proposal succeeds or the host is replaced.
 * No credentials, endpoint URLs or catalog contents cross the renderer bridge.
 */
internal class MobileRouteSwitch(
    private val idle: () -> Boolean,
    private val candidate: () -> Candidate?,
    private val publish: (Candidate) -> Boolean,
    private val draining: () -> Boolean = { false },
) {
    class Identity(val model: String, val selection: ByteArray, val full: ByteArray)

    class Candidate(
        val identity: Identity, val selected: SelectedBuilderRoute,
        val routes: Map<String, ConfiguredChatRoute>, val primaryKey: String, val effort: String,
    ) {
        fun matches(other: Candidate): Boolean =
            identity.model == other.identity.model && identity.selection.contentEquals(other.identity.selection) &&
                identity.full.contentEquals(other.identity.full) && primaryKey == other.primaryKey &&
                selected == other.selected && routes == other.routes && effort == other.effort
    }

    private class Offer(val target: Candidate, val id: String = UUID.randomUUID().toString())
    @Volatile private var offer: Offer? = null
    @Volatile var blocked = false
        private set
    @Volatile var applied: Identity? = null
        private set
    val pendingEffort get() = offer?.target?.effort
    val pendingId get() = offer?.id

    // The UI can report Stop before the socket handler reaches its finally block.
    // Keep the old host alive until that work drains. Wait outside the monitor,
    // never freeze admission during a live request, and recheck ownership before
    // reading configuration. The owner effect cancels this wait on navigation.
    suspend fun awaitDrain(current: () -> Boolean): Boolean {
        var waitMs = 20L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!current()) return false
            if (!draining()) return true
            delay(waitMs)
            waitMs = (waitMs * 2).coerceAtMost(320L)
        }
    }

    @Synchronized fun prepare(): String? {
        offer = null
        if (!idle()) return null
        blocked = true
        val target = candidate() ?: return null
        if (!idle()) return null
        offer = Offer(target)
        return target.identity.model
    }

    @Synchronized fun commit(model: String, id: String): Boolean {
        val expected = offer ?: return false
        if (id != expected.id || model != expected.target.identity.model) return false
        offer = null
        if (!idle()) return false
        val current = candidate() ?: return false
        if (!expected.target.matches(current) || !idle() || !publish(current)) return false
        applied = current.identity
        blocked = false
        return true
    }

    /** An immutable, credential-free binding for every slug the process already loaded. */
    data class Binding(
        val source: String, val base: String, val protocol: String, val model: String,
        val local: Boolean, val effort: String, val metadata: ModelMetadata?,
    )

    companion object {
        // "active" is a role, not a profile identity. Resolve it to the underlying
        // settings card so that a different account cannot inherit an existing slug.
        fun primaryKey(app: SolNextApp): String? {
            val profile = app.settings.primaryRouteConfig.value.activeProfileId.trim()
            if (profile.isBlank() || profile != app.settings.activeModelProfileId.value) return null
            if (profile != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID) return "custom:$profile"
            val studio = app.ccSwitch.state.value
            val id = studio.activeChatProfileId
            if (id.isBlank() || studio.profiles.singleOrNull { it.id == id }?.builtInRelay != false) return null
            return "cc:$id"
        }

        fun bindings(routes: Map<String, ConfiguredChatRoute>, primaryKey: String): Map<String, Binding>? {
            if (routes.values.count { it.isPrimary } != 1) return null
            val keys = HashSet<String>()
            return routes.mapValues { (slug, entry) ->
                val route = entry.selected.routeSnapshot
                val source = if (entry.isPrimary) primaryKey else entry.routeKey
                if (source.substringAfter(':') == SolTrialGatewayClient.TRIAL_PROFILE_ID ||
                    entry.isManaged || route.isBuiltInCharity || OfficialCodex.mode(entry.selected) != null ||
                    route.apiKey.isBlank() && !route.allowKeylessLocal || !keys.add(source) ||
                    slug.isBlank() || entry.catalogSlug != slug || entry.isPrimary != (entry.routeKey == "active") ||
                    entry.isPrimary && route.model != slug) return null
                Binding(source, route.baseUrl, route.protocol, route.model, route.allowKeylessLocal,
                    entry.selected.effort, entry.modelMetadata)
            }
        }

        // Use the generated catalog, including provider overrides. Unsupported custom
        // effort names must not reach the renderer as CLI enum values.
        fun defaultEfforts(catalog: String): Map<String, String> {
            val supported = setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
            return buildMap {
                for (item in Json.parseToJsonElement(catalog).jsonObject.getValue("models").jsonArray) {
                    val model = item.jsonObject
                    val slug = model.getValue("slug").jsonPrimitive.content
                    val effort = model.getValue("default_reasoning_level").jsonPrimitive.content
                    if (effort in supported && model.getValue("supported_reasoning_levels").jsonArray.any {
                        it.jsonObject["effort"] == JsonPrimitive(effort)
                    }) put(slug, effort)
                }
            }
        }
    }
}
