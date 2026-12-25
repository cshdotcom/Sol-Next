/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Full **CC-Switch** Provider, Multi-Modality Routing, and Built-in Commercial Relay Store
 * (`New API` + `Sub2API` pre-installed out of the box for instant API service top-up & switching).
 *
 * All API keys are encrypted at rest via Android Keystore AES-256-GCM ([SolLocalCipher]) and
 * NEVER returned in plaintext to the UI snapshot.
 */
class SolCcSwitchStore(
    private val context: Context,
    private val settings: SolSettingsStore,
) {
    @Serializable
    data class ProviderProfile(
        val id: String,
        val name: String,
        val kind: String, // newapi | sub2api | deepseek | openai | anthropic | gemini | qwen | doubao | siliconflow | openrouter | ollama | custom
        val category: String = "chat", // chat | image | video | all
        val baseUrl: String,
        val protocol: String = SolProviderGateway.PROTO_AUTO, // auto (default) | openai | openai_responses | anthropic | gemini | newapi | sub2api
        val apiKey: String = "",
        val chatModel: String = "",
        val agentModel: String = "",
        val visionModel: String = "",
        val imageModel: String = "",
        val videoModel: String = "",
        val voiceModel: String = "",
        val cachedModels: List<String> = emptyList(),
        val portalUrl: String = "", // Future commercial top-up / buy credits URL for New API / Sub2API
        val quotaLabel: String = "",
        val lastTtftMs: Long? = null,
        val status: String = "unconfigured", // ok | degraded | unconfigured
        val builtInRelay: Boolean = false,
        val failoverPriority: Int = 100,
        val requestCount: Long = 0L,
        val failoverCount: Long = 0L,
    )

    // Older gateway profiles included the trial balance in their generated name.
    // Only change the display projection; never rewrite saved user configuration.
    private val ProviderProfile.publicName: String
        get() = if (id == SolTrialGatewayClient.TRIAL_PROFILE_ID) SolTrialGatewayClient.TRIAL_PROFILE_NAME else name

    @Serializable
    data class CcSwitchState(
        val activeChatProfileId: String = "relay_newapi",
        val activeAgentProfileId: String = "relay_newapi",
        val activeVisionProfileId: String = "relay_newapi",
        val activeImageProfileId: String = "relay_newapi",
        val activeVideoProfileId: String = "relay_newapi",
        val activeVoiceProfileId: String = "relay_newapi",
        val failoverEnabled: Boolean = true,
        val routingMode: String = "failover", // direct | failover | aggregation
        val profiles: List<ProviderProfile> = defaultProfiles(),
    )

    @Serializable
    data class PublicProfileView(
        val id: String,
        val name: String,
        val kind: String,
        val category: String,
        val baseUrl: String,
        val protocol: String,
        val hasKey: Boolean,
        val maskedKey: String,
        val chatModel: String,
        val imageModel: String,
        val videoModel: String,
        val cachedModels: List<String>,
        val portalUrl: String,
        val quotaLabel: String,
        val lastTtftMs: Long?,
        val status: String,
        val builtInRelay: Boolean,
        val failoverPriority: Int,
        val isActiveChat: Boolean,
        val isActiveImage: Boolean,
        val isActiveVideo: Boolean,
        val isLocal: Boolean = false,
        val requestCount: Long = 0L,
        val failoverCount: Long = 0L,
    )

    @Serializable
    data class PublicStateView(
        val activeChatProfileId: String,
        val activeImageProfileId: String,
        val activeVideoProfileId: String,
        val failoverEnabled: Boolean,
        val routingMode: String = "failover",
        val totalRequests: Long = 0L,
        val aggregatedModelCount: Int = 0,
        val profiles: List<PublicProfileView>,
    )

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-ccswitch-v1-aes")
    private val storeFile = File(File(context.applicationContext.filesDir, "config"), "ccswitch_v1.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolCcSwitchPersist").apply { isDaemon = true }
    }
    private val pendingPersistState = AtomicReference<CcSwitchState?>(null)
    @Volatile private var loadFailed: Boolean = false
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<CcSwitchState> = _state.asStateFlow()

    fun isProfileConfigured(p: ProviderProfile?): Boolean =
        isProfileConfiguredInState(p, _state.value)

    /** Returns the sole configured user model profile when exactly one model profile exists; null otherwise. */
    fun singleAutoProfile(): ProviderProfile? = singleAutoUniversalProfile(_state.value)

    /**
     * True ONLY when CC-Switch has a usable route backed by a real API key or a user-edited /
     * explicitly selected local endpoint (untouched bundled localhost templates stay inactive).
     */
    fun hasActiveConfiguredRoute(): Boolean {
        val st = _state.value
        val selected = st.profiles.firstOrNull { it.id == st.activeChatProfileId }
        if (selected != null && isProfileConfigured(selected)) return true
        return st.profiles.any { isProfileConfigured(it) }
    }

    internal fun selectBuiltInCharityQuotaInSettings() {
        settings.selectBuiltInCharityQuota()
    }

    /** True when the user explicitly selected the ¥5.00 Public-Welfare Starter Quota (or built-in DeepSeek). */
    fun isBuiltInCharityActive(): Boolean {
        val activeId = settings.activeModelProfileId.value.trim()
        return activeId == SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_PRO ||
            settings.primaryRouteConfig.value.isBuiltInCharity
    }

    /**
     * Resolves the configured profile for a specific module (`chat|agent|vision|voice|image|video`).
     * Strictly returns `null` for text/agent/vision/voice modules when ¥5.00 charity quota is active
     * so CC-Switch NEVER cross-spends saved user BYOK keys.
     */
    fun resolveModuleProfile(module: String = "chat"): ProviderProfile? = when (module.lowercase()) {
        "agent" -> activeAgentProfile()
        "vision" -> activeVisionProfile()
        "voice" -> activeVoiceProfile()
        "image" -> activeImageProfile()
        "video" -> activeVideoProfile()
        else -> activeChatProfile()
    }

    /**
     * Returns the currently active *configured* chat profile (skipping unconfigured blank-key templates
     * like `relay_newapi` (`api.newapi.example`) unless explicitly configured with a real key or local endpoint).
     * Returns `null` whenever ¥5.00 built-in charity quota is selected so saved BYOK keys are never cross-spent.
     */
    fun activeChatProfile(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        if (BuildConfig.SOL_CODEX_MOBILE) {
            return explicitModuleProfile("chat")?.takeIf { it.chatModel.isNotBlank() }
                ?: fallbackFromSettingsCustomModel()
        }
        val st = _state.value
        val direct = st.profiles.firstOrNull { it.id == st.activeChatProfileId && isProfileConfigured(it) }
        if (direct != null) return direct
        return st.profiles
            .filter { isProfileConfigured(it) }
            .sortedBy { it.failoverPriority }
            .firstOrNull()
            ?: fallbackFromSettingsCustomModel()
    }

    /** Atomic helper returning a single consistent configured endpoint for chat/agent tasks. */
    fun resolveConfiguredChatEndpoint(): ProviderProfile? = activeChatProfile()

    /**
     * Resolves an explicitly assigned module profile; when the user has NOT separately assigned
     * purpose-specific models and has only configured a single model profile, automatically applies
     * that sole model to every unassigned purpose (`chat|agent|vision|voice|image|video`).
     */
    fun explicitModuleProfile(module: String): ProviderProfile? {
        val st = _state.value
        return resolveExplicitOrSingleAutoModule(st, module) { isProfileConfiguredInState(it, st) }
    }

    /** Atomic helper returning a single consistent configured endpoint for voice/live tasks. */
    fun resolveConfiguredVoiceEndpoint(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        return activeVoiceProfile() ?: activeChatProfile()
    }

    /** Returns ordered failover candidates honoring `failoverEnabled`, `routingMode`, and `failoverPriority`. */
    fun failoverCandidates(modality: String = "chat"): List<ProviderProfile> {
        val mod = modality.lowercase()
        // Never implicitly fall back to arbitrary saved BYOK profiles when ¥5.00 charity quota is active!
        if (isBuiltInCharityActive() && mod != "image" && mod != "video") {
            return emptyList()
        }
        val st = _state.value
        val primary = resolveModuleProfile(mod)
        val configured = st.profiles.filter { p ->
            isProfileConfigured(p) && when (mod) {
                "image" -> p.imageModel.isNotBlank() || p.builtInRelay
                "video" -> p.videoModel.isNotBlank() || p.builtInRelay
                else -> true
            }
        }.sortedBy { it.failoverPriority }
        if (!st.failoverEnabled || st.routingMode == "direct") {
            return listOfNotNull(primary ?: configured.firstOrNull())
        }
        val ordered = LinkedHashMap<String, ProviderProfile>()
        if (primary != null) ordered[primary.id] = primary
        configured.forEach { ordered.putIfAbsent(it.id, it) }
        if (!isBuiltInCharityActive() && mod != "image" && mod != "video") {
            fallbackFromSettingsCustomModel()?.let { ordered.putIfAbsent(it.id, it) }
        }
        return ordered.values.toList()
    }

    fun activeImageProfile(): ProviderProfile? {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            return explicitModuleProfile("image") ?: activeChatProfile()?.takeIf { it.imageModel.isNotBlank() }
        }
        val st = _state.value
        val direct = st.profiles.firstOrNull { it.id == st.activeImageProfileId && isProfileConfigured(it) }
        if (direct != null) return direct
        val dedicated = st.profiles.firstOrNull { (it.imageModel.isNotBlank() || it.builtInRelay) && isProfileConfigured(it) }
        if (dedicated != null) return dedicated
        if (isBuiltInCharityActive()) return null
        return activeChatProfile()
            ?: fallbackFromSettingsCustomModel()
    }

    fun activeVideoProfile(): ProviderProfile? {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            return explicitModuleProfile("video") ?: activeChatProfile()?.takeIf { it.videoModel.isNotBlank() }
        }
        val st = _state.value
        val direct = st.profiles.firstOrNull { it.id == st.activeVideoProfileId && isProfileConfigured(it) }
        if (direct != null) return direct
        val dedicated = st.profiles.firstOrNull { (it.videoModel.isNotBlank() || it.builtInRelay) && isProfileConfigured(it) }
        if (dedicated != null) return dedicated
        if (isBuiltInCharityActive()) return null
        return activeChatProfile()
            ?: fallbackFromSettingsCustomModel()
    }

    /** Seamless fallback to Settings Custom Model if user configured an API key or local endpoint in Settings. */
    private fun fallbackFromSettingsCustomModel(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        val activeId = settings.activeModelProfileId.value.trim()
        val isExplicitNamedCustom = activeId.isNotBlank() &&
            activeId != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
            activeId != "legacy_custom"
        val custom = settings.customModelProfiles.value.firstOrNull {
            it.id == activeId && it.baseUrl.isNotBlank() && !isPlaceholderEndpoint(it.baseUrl) &&
                (it.apiKey.isNotBlank() || isLocalEndpoint(it.baseUrl))
        } ?: if (isExplicitNamedCustom) {
            null
        } else {
            settings.customModelProfiles.value.firstOrNull {
                it.baseUrl.isNotBlank() && !isPlaceholderEndpoint(it.baseUrl) &&
                    (it.apiKey.isNotBlank() || isLocalEndpoint(it.baseUrl))
            }
        }
        if (custom != null) {
            return ProviderProfile(
                id = "settings_${custom.id}",
                name = custom.displayName.ifBlank { custom.modelId },
                kind = if (isLocalEndpoint(custom.baseUrl)) "local" else "custom",
                category = "all",
                baseUrl = custom.baseUrl,
                protocol = custom.protocol,
                apiKey = custom.apiKey,
                chatModel = custom.modelId,
                imageModel = "gpt-image-1",
                videoModel = "sora-2",
                status = "ok",
            )
        }
        if (isExplicitNamedCustom) return null
        val key = settings.customApiKey.value.trim()
        val url = settings.customApiBaseUrl.value.trim()
        if ((key.isNotBlank() || isLocalEndpoint(url)) && url.isNotBlank() && !isPlaceholderEndpoint(url)) {
            return ProviderProfile(
                id = "settings_legacy",
                name = settings.customModelId.value.ifBlank { "当前模型" },
                kind = if (isLocalEndpoint(url)) "local" else "custom",
                category = "all",
                baseUrl = url,
                protocol = settings.customApiProtocol.value,
                apiKey = key,
                chatModel = settings.customModelId.value,
                imageModel = "gpt-image-1",
                videoModel = "sora-2",
                status = "ok",
            )
        }
        return null
    }

    fun activeAgentProfile(): ProviderProfile? {
        if (BuildConfig.SOL_CODEX_MOBILE) return explicitModuleProfile("agent") ?: activeChatProfile()
        if (isBuiltInCharityActive()) return null
        val st = _state.value
        return st.profiles.firstOrNull { it.id == st.activeAgentProfileId && isProfileConfigured(it) }
            ?: activeChatProfile()
    }

    fun activeVisionProfile(): ProviderProfile? {
        if (BuildConfig.SOL_CODEX_MOBILE) return explicitModuleProfile("vision") ?: activeChatProfile()
        if (isBuiltInCharityActive()) return null
        val st = _state.value
        return st.profiles.firstOrNull { it.id == st.activeVisionProfileId && isProfileConfigured(it) }
            ?: st.profiles.firstOrNull { it.visionModel.isNotBlank() && isProfileConfigured(it) }
            ?: activeChatProfile()
    }

    fun activeVoiceProfile(): ProviderProfile? {
        if (BuildConfig.SOL_CODEX_MOBILE) return explicitModuleProfile("voice") ?: activeChatProfile()
        if (isBuiltInCharityActive()) return null
        val st = _state.value
        return st.profiles.firstOrNull { it.id == st.activeVoiceProfileId && isProfileConfigured(it) }
            ?: st.profiles.firstOrNull { it.voiceModel.isNotBlank() && isProfileConfigured(it) }
            ?: activeChatProfile()
    }

    /** Assigns a specific provider & optional module-specific model ID to any module (`chat|agent|vision|image|video|voice`). */
    fun assignModuleSlot(module: String, profileId: String, modelOverride: String? = null): ProviderProfile? {
        val target = _state.value.profiles.firstOrNull { it.id == profileId } ?: return null
        val cleanOverride = modelOverride?.trim()
        mutate { cur ->
            val updatedProfiles = cur.profiles.map { p ->
                if (p.id != profileId) p
                else {
                    val activatedLocalStatus = if (p.status == "unconfigured" &&
                        isLocalEndpoint(p.baseUrl) &&
                        !isPlaceholderEndpoint(p.baseUrl)
                    ) {
                        "ok"
                    } else {
                        p.status
                    }
                    val withStatus = if (activatedLocalStatus != p.status) p.copy(status = activatedLocalStatus) else p
                    // Passing null selects a profile. An empty voice field explicitly restores automatic speech.
                    if (module.equals("voice", true) && cleanOverride != null) {
                        withStatus.copy(voiceModel = cleanOverride)
                    } else if (!cleanOverride.isNullOrBlank()) {
                        when (module.lowercase()) {
                            "agent" -> withStatus.copy(agentModel = cleanOverride)
                            "vision" -> withStatus.copy(visionModel = cleanOverride)
                            "image" -> withStatus.copy(imageModel = cleanOverride)
                            "video" -> withStatus.copy(videoModel = cleanOverride)
                            else -> withStatus.copy(chatModel = cleanOverride)
                        }
                    } else withStatus
                }
            }
            when (module.lowercase()) {
                "agent" -> cur.copy(profiles = updatedProfiles, activeAgentProfileId = profileId)
                "vision" -> cur.copy(profiles = updatedProfiles, activeVisionProfileId = profileId)
                "image" -> cur.copy(profiles = updatedProfiles, activeImageProfileId = profileId)
                "video" -> cur.copy(profiles = updatedProfiles, activeVideoProfileId = profileId)
                "voice" -> cur.copy(profiles = updatedProfiles, activeVoiceProfileId = profileId)
                "all" -> cur.copy(
                    profiles = updatedProfiles,
                    activeChatProfileId = profileId,
                    activeAgentProfileId = profileId,
                    activeVisionProfileId = profileId,
                    activeImageProfileId = profileId,
                    activeVideoProfileId = profileId,
                    activeVoiceProfileId = profileId,
                )
                else -> cur.copy(profiles = updatedProfiles, activeChatProfileId = profileId)
            }
        }
        val finalTarget = _state.value.profiles.firstOrNull { it.id == profileId } ?: target
        if (module.equals("chat", true) || module.equals("all", true)) {
            syncActiveChatToSettings(finalTarget)
        }
        return finalTarget
    }

    fun upsertProfile(
        id: String?,
        name: String,
        kind: String,
        category: String,
        baseUrl: String,
        protocol: String,
        apiKey: String,
        chatModel: String,
        imageModel: String,
        videoModel: String,
        portalUrl: String = "",
        activateFor: String = "",
        agentModel: String? = null,
        visionModel: String? = null,
        voiceModel: String? = null,
    ): ProviderProfile {
        val normUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trim().trimEnd('/') }
        val normProto = if (BuildConfig.SOL_CODEX_MOBILE) {
            SolProviderGateway.PROTO_AUTO
        } else {
            SolProviderGateway.normalizeProtocol(protocol)
        }
        var result: ProviderProfile? = null
        mutate { cur ->
            val existing = if (!id.isNullOrBlank()) cur.profiles.firstOrNull { it.id == id } else null
            val finalId = existing?.id ?: id?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) } ?: ("prof_" + UUID.randomUUID().toString().replace("-", "").take(8))
            val resolvedBaseUrl = normUrl.ifBlank { existing?.baseUrl.orEmpty() }
            val finalKey = updatedKey(existing, resolvedBaseUrl, apiKey)
            // The model catalog, latency and quota are specific to the service and account.
            val sameRoute = existing?.takeIf {
                it.baseUrl == resolvedBaseUrl && it.apiKey == finalKey &&
                    SolProviderGateway.normalizeProtocol(it.protocol) == normProto
            }
            val configured = (finalKey.isNotBlank() || isLocalEndpoint(resolvedBaseUrl)) &&
                !isPlaceholderEndpoint(resolvedBaseUrl)
            val updated = ProviderProfile(
                id = finalId,
                name = name.trim().ifBlank { existing?.name ?: kind.uppercase() },
                kind = kind.trim().ifBlank { existing?.kind ?: "custom" },
                category = category.trim().ifBlank { existing?.category ?: "all" },
                baseUrl = resolvedBaseUrl,
                protocol = normProto,
                apiKey = finalKey,
                chatModel = SolProviderGateway.enforceDeepSeekV41Flash(
                    chatModel.trim().ifBlank { existing?.chatModel.orEmpty() },
                    resolvedBaseUrl,
                ),
                agentModel = agentModel?.trim() ?: existing?.agentModel.orEmpty(),
                visionModel = visionModel?.trim() ?: existing?.visionModel.orEmpty(),
                imageModel = if (BuildConfig.SOL_CODEX_MOBILE) imageModel.trim() else imageModel.trim().ifBlank { existing?.imageModel.orEmpty() },
                videoModel = if (BuildConfig.SOL_CODEX_MOBILE) videoModel.trim() else videoModel.trim().ifBlank { existing?.videoModel.orEmpty() },
                voiceModel = voiceModel?.trim() ?: existing?.voiceModel.orEmpty(),
                cachedModels = sameRoute?.cachedModels.orEmpty(),
                portalUrl = portalUrl.trim().ifBlank { existing?.portalUrl.orEmpty() },
                quotaLabel = sameRoute?.quotaLabel.orEmpty(),
                lastTtftMs = sameRoute?.takeIf { it.status == "ok" }?.lastTtftMs,
                status = when {
                    !configured -> "unconfigured"
                    sameRoute?.status == "degraded" -> "degraded"
                    else -> "ok"
                },
                // ONLY the two pre-installed relay templates are builtInRelay; user-created newapi/sub2api profiles MUST be deletable!
                builtInRelay = existing?.builtInRelay ?: (finalId == "relay_newapi" || finalId == "relay_sub2api"),
                requestCount = existing?.requestCount ?: 0,
                failoverCount = existing?.failoverCount ?: 0,
                failoverPriority = existing?.failoverPriority ?: (cur.profiles.size + 1),
            )
            result = updated
            val list = if (existing != null) {
                cur.profiles.map { if (it.id == finalId) updated else it }
            } else {
                cur.profiles + updated
            }
            var next = cur.copy(profiles = list)
            when (activateFor.lowercase()) {
                "chat" -> next = next.copy(activeChatProfileId = finalId)
                "agent" -> next = next.copy(activeAgentProfileId = finalId)
                "vision" -> next = next.copy(activeVisionProfileId = finalId)
                "voice" -> next = next.copy(activeVoiceProfileId = finalId)
                "image" -> next = next.copy(activeImageProfileId = finalId)
                "video" -> next = next.copy(activeVideoProfileId = finalId)
                "all" -> next = next.copy(
                    activeChatProfileId = finalId,
                    activeAgentProfileId = finalId,
                    activeVisionProfileId = finalId,
                    activeVoiceProfileId = finalId,
                    activeImageProfileId = finalId,
                    activeVideoProfileId = finalId,
                )
            }
            // Only chat needs a stored selection. Specialists follow the current profile count.
            autoBindSingleModelSlots(next)
        }
        val finalProfile = result!!
        val stAfter = _state.value
        if (activateFor.equals("chat", true) ||
            activateFor.equals("all", true) ||
            (stAfter.activeChatProfileId == finalProfile.id &&
                (settings.activeModelProfileId.value == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID ||
                    singleAutoUniversalProfile(stAfter) { isProfileConfiguredInState(it, stAfter) }?.id == finalProfile.id))
        ) {
            syncActiveChatToSettings(projectProfileForModule(finalProfile, "chat"))
        }
        return finalProfile
    }

    fun activateProfile(profileId: String, modality: String = "chat"): ProviderProfile? {
        val target = _state.value.profiles.firstOrNull { it.id == profileId } ?: return null
        mutate { cur ->
            val updatedProfiles = cur.profiles.map { p ->
                if (p.id == profileId &&
                    p.status == "unconfigured" &&
                    isLocalEndpoint(p.baseUrl) &&
                    !isPlaceholderEndpoint(p.baseUrl)
                ) {
                    p.copy(status = "ok")
                } else {
                    p
                }
            }
            when (modality.lowercase()) {
                "agent" -> cur.copy(profiles = updatedProfiles, activeAgentProfileId = profileId)
                "vision" -> cur.copy(profiles = updatedProfiles, activeVisionProfileId = profileId)
                "image" -> cur.copy(profiles = updatedProfiles, activeImageProfileId = profileId)
                "video" -> cur.copy(profiles = updatedProfiles, activeVideoProfileId = profileId)
                "voice" -> cur.copy(profiles = updatedProfiles, activeVoiceProfileId = profileId)
                "all" -> cur.copy(
                    profiles = updatedProfiles,
                    activeChatProfileId = profileId,
                    activeAgentProfileId = profileId,
                    activeVisionProfileId = profileId,
                    activeImageProfileId = profileId,
                    activeVideoProfileId = profileId,
                    activeVoiceProfileId = profileId,
                )
                else -> cur.copy(profiles = updatedProfiles, activeChatProfileId = profileId)
            }
        }
        val finalTarget = _state.value.profiles.firstOrNull { it.id == profileId } ?: target
        if (modality.equals("chat", true) || modality.equals("all", true)) {
            syncActiveChatToSettings(finalTarget)
        }
        return finalTarget
    }

    fun deleteProfile(profileId: String): Boolean {
        synchronized(lock) {
            val cur = _state.value
            val existing = cur.profiles.firstOrNull { it.id == profileId } ?: return false
            if (existing.builtInRelay) return false // Built-in New API & Sub2API relays stay available
            val deletingActive = cur.activeChatProfileId == profileId
            val matchedSettingsRoute = settings.matchesCustomRoute(existing.baseUrl, existing.apiKey)
            val configuredFallback = if (BuildConfig.SOL_CODEX_MOBILE) null else
                cur.profiles.firstOrNull { it.id != profileId && isProfileConfigured(it) }
            val fallbackId = configuredFallback?.id.orEmpty()
            val next = afterRemoval(cur, profileId, fallbackId)
            val promotedSolo = singleAutoUniversalProfile(next) { isProfileConfiguredInState(it, next) }
            persistLocked(next)
            _state.value = next
            if (BuildConfig.SOL_CODEX_MOBILE && profileId.startsWith("settings_")) {
                val legacyId = profileId.removePrefix("settings_")
                if (settings.customModelProfiles.value.any { it.id == legacyId }) {
                    settings.deleteCustomModelProfile(legacyId)
                }
            }
            // CRITICAL P0: NEVER clear or overwrite SolSettingsStore when settings.activeModelProfileId
            // already points to another valid custom profile still in settings.customModelProfiles!
            val settingsActiveId = settings.activeModelProfileId.value.trim()
            val settingsPointsToOtherValidCustom = settingsActiveId.isNotBlank() &&
                settingsActiveId != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
                settingsActiveId != "legacy_custom" &&
                settings.customModelProfiles.value.any { it.id == settingsActiveId }
            val matchesSelection = if (BuildConfig.SOL_CODEX_MOBILE) deletingActive else deletingActive || matchedSettingsRoute
            val effectiveFallback = configuredFallback ?: promotedSolo?.let { projectProfileForModule(it, "chat") }
            if (!settingsPointsToOtherValidCustom && matchesSelection) {
                val settingsUsesCcSwitch = settingsActiveId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID
                if (effectiveFallback != null && (matchedSettingsRoute || settingsUsesCcSwitch || promotedSolo != null)) {
                    syncActiveChatToSettings(effectiveFallback)
                } else {
                    settings.clearCustomModelConfigIfMatches(
                        baseUrl = existing.baseUrl,
                        apiKey = existing.apiKey,
                        clearActiveIfCcSwitch = deletingActive,
                    )
                }
            }
            return true
        }
    }

    /** Clears any synced Settings custom route matching [baseUrl] or [apiKey] (e.g. on trial sign-out). */
    fun clearSettingsIfMatchesRoute(baseUrl: String, apiKey: String) {
        synchronized(lock) {
            settings.clearCustomModelConfigIfMatches(
                baseUrl = baseUrl,
                apiKey = apiKey,
                clearActiveIfCcSwitch = true,
            )
        }
    }

    fun setFailoverEnabled(enabled: Boolean) {
        mutate { it.copy(failoverEnabled = enabled) }
    }

    /** Live speed test + `/v1/models` discovery + New API / Sub2API balance quota probe! */
    fun setRoutingMode(mode: String) {
        val norm = when (mode.trim().lowercase()) {
            "direct", "aggregation", "failover" -> mode.trim().lowercase()
            else -> "failover"
        }
        mutate { it.copy(routingMode = norm, failoverEnabled = norm != "direct") }
    }

    fun recordUsage(profileId: String, failoverTriggered: Boolean = false) {
        mutate { cur ->
            cur.copy(
                profiles = cur.profiles.map { p ->
                    if (p.id != profileId) p
                    else p.copy(
                        requestCount = p.requestCount + 1L,
                        failoverCount = p.failoverCount + if (failoverTriggered) 1L else 0L,
                    )
                },
            )
        }
    }

    fun aggregatedModelCatalog(): List<Pair<String, String>> {
        val st = _state.value
        val out = LinkedHashMap<String, String>()
        st.profiles.filter { isProfileConfigured(it) }.forEach { p ->
            if (p.chatModel.isNotBlank()) out.putIfAbsent(p.chatModel, p.publicName)
            p.cachedModels.take(30).forEach { m -> out.putIfAbsent(m, p.publicName) }
        }
        return out.entries.map { it.key to it.value }
    }

    suspend fun scanLocalModelEndpoints(): Pair<Int, String> = withContext(Dispatchers.IO) {
        val probes = mutableListOf(
            Triple("local_ollama", "Ollama 本机", "http://127.0.0.1:11434/v1"),
            Triple("local_lmstudio", "LM Studio 本机", "http://127.0.0.1:1234/v1"),
            Triple("local_llamacpp", "llama.cpp / vLLM 本机", "http://127.0.0.1:8080/v1"),
            Triple("local_vllm", "vLLM 本机 (8000)", "http://127.0.0.1:8000/v1"),
            Triple("local_host_ollama", "宿主机 Ollama (10.0.2.2)", "http://10.0.2.2:11434/v1"),
        )
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        if (network != null && cm.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) {
            val gateway = cm.getLinkProperties(network)?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway
            if (gateway != null && gateway.isSiteLocalAddress) {
                val host = gateway.hostAddress.orEmpty()
                if (host.isNotBlank()) {
                    probes.addAll(probes.take(4).map { (id, label, url) ->
                        Triple("${id}_${host.replace('.', '_')}", "${label.substringBefore(' ')} ($host)", url.replace("127.0.0.1", host))
                    })
                }
            }
        }
        val probeHttp = SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(600, TimeUnit.MILLISECONDS)
            .readTimeout(800, TimeUnit.MILLISECONDS)
            .callTimeout(800, TimeUnit.MILLISECONDS)
            .build()

        val found = coroutineScope {
            probes.map { (id, label, url) ->
                async {
                    val t0 = System.nanoTime()
                    val models = probeLocalModels(probeHttp, url)
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (models != null) Triple(Triple(id, label, url), models, ms) else null
                }
            }.awaitAll().filterNotNull()
        }

        if (found.isEmpty()) {
            return@withContext 0 to "未在常见本机端口（11434 / 1234 / 8080 / 8000）探测到运行中的本地模型服务。\n\n你也可以直接连接局域网电脑上的本地模型，例如说：`连接本地模型 http://192.168.1.8:11434/v1 模型 qwen2.5:14b`（完全免 API Key）。"
        }

        found.forEachIndexed { idx, (meta, models, ms) ->
            val (id, label, url) = meta
            val firstModel = models.firstOrNull().orEmpty().ifBlank { "local-model" }
            upsertProfile(
                id = id,
                name = label,
                kind = if (id.contains("ollama")) "ollama" else if (id.contains("lmstudio")) "lmstudio" else "llamacpp",
                category = "chat",
                baseUrl = url,
                protocol = SolProviderGateway.PROTO_AUTO,
                apiKey = "",
                chatModel = firstModel,
                imageModel = "",
                videoModel = "",
                activateFor = if (idx == 0) "chat" else "",
            )
            mutate { cur ->
                cur.copy(
                    profiles = cur.profiles.map { p ->
                        if (p.id != id) p else p.copy(cachedModels = models.take(60), lastTtftMs = ms, status = "ok", quotaLabel = "本机 0 费用 · 离线隐私")
                    },
                )
            }
        }
        val lines = found.joinToString("\n") { (meta, models, ms) ->
            "- **${meta.second}** (`${meta.third}`, `${ms}ms`) — 发现 ${models.size} 个模型：${models.take(4).joinToString("、").ifBlank { "已连通" }}"
        }
        found.size to "✓ 自动发现 **${found.size}** 个本地模型 API（已激活首个线路，0 费用离线直连）：\n\n$lines"
    }

    private fun probeLocalModels(client: okhttp3.OkHttpClient, baseUrl: String): List<String>? {
        val clean = baseUrl.trimEnd('/')
        // 1) Try OpenAI-compatible /v1/models
        runCatching {
            val req = Request.Builder().url("$clean/models").get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    val arr = root["data"]?.jsonArray
                    val ids = arr?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull?.trim() }?.filter { it.isNotBlank() }.orEmpty()
                    if (ids.isNotEmpty()) return ids
                }
            }
        }
        // 2) Try Ollama native /api/tags
        val ollamaRoot = clean.removeSuffix("/v1")
        return runCatching {
            val req = Request.Builder().url("$ollamaRoot/api/tags").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                root["models"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.trim() }?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    suspend fun benchmarkAllConfigured(): String = withContext(Dispatchers.IO) {
        val targets = _state.value.profiles.filter { isProfileConfigured(it) }
        if (targets.isEmpty()) {
            return@withContext "当前没有已配置密钥或本地地址的线路可供测速。在「模型与线路配置」填入任意线路或连接本地 Ollama / LM Studio 后即可批量并发测速。"
        }
        val results = coroutineScope {
            targets.map { p ->
                async {
                    val (ok, msg) = testAndSyncProfile(p.id)
                    val refreshed = _state.value.profiles.firstOrNull { it.id == p.id }
                    Triple(p.publicName, ok, Pair(refreshed?.lastTtftMs ?: 99999L, msg))
                }
            }.awaitAll()
        }.sortedBy { if (it.second) it.third.first else 999999L }

        buildString {
            append("### ⚡ 全线路并发测速排行（${results.size} 条）\n\n")
            append("| 排名 | 线路名称 | 状态 | 延迟 |\n| --- | --- | --- | --- |\n")
            results.forEachIndexed { i, (name, ok, pair) ->
                val msLabel = if (ok && pair.first < 99999L) "${pair.first}ms" else "-"
                append("| #${i + 1} | **$name** | ${if (ok) "🟢 畅通" else "🔴 异常"} | `$msLabel` |\n")
            }
        }
    }

    fun usageSummaryText(): String {
        val st = _state.value
        val active = activeChatProfile()
        val activeLabel = when {
            isBuiltInCharityActive() -> "未配置模型"
            active != null -> active.publicName
            else -> "未选"
        }
        val activeModelLabel = when {
            isBuiltInCharityActive() -> "deepseek-flash"
            active != null -> active.chatModel.ifBlank { "-" }
            else -> "-"
        }
        val totalReq = st.profiles.sumOf { it.requestCount }
        val totalFailover = st.profiles.sumOf { it.failoverCount }
        val aggCount = aggregatedModelCatalog().size
        return buildString {
            append("### 🎛️ 多模型智能路由与用量总览\n")
            append("- **当前对话线路**：**$activeLabel** (`$activeModelLabel`)\n")
            append("- **路由模式**：`${st.routingMode}`（故障转移：${if (st.failoverEnabled) "开启" else "关闭"} · 聚合池模型数：$aggCount）\n")
            append("- **累计调用 / 故障切换**：`$totalReq` 次 / `$totalFailover` 次\n\n")
            val activeList = st.profiles.filter { isProfileConfigured(it) }
            if (activeList.isNotEmpty()) {
                append("**已就绪线路（云端 + 本地）**：\n")
                activeList.forEach { p ->
                    val tag = if (isLocalEndpoint(p.baseUrl)) "本地0费用" else if (p.builtInRelay) "内置中转" else "云端"
                    val lat = if (p.status == "degraded") "上次测试失败" else p.lastTtftMs?.let { "${it}ms" } ?: "未测速"
                    append("- **${p.publicName}** [$tag] · `${p.chatModel}` · `$lat` · 请求 ${p.requestCount} 次\n")
                }
            }
        }
    }

    suspend fun testAndSyncProfile(profileId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val prof = _state.value.profiles.firstOrNull { it.id == profileId }
            ?: return@withContext false to "未找到该配置"
        if (prof.baseUrl.isBlank()) return@withContext false to "请先填写接口地址"
        val isLocal = isLocalEndpoint(prof.baseUrl)
        val t0 = System.nanoTime()
        val fetched = SolProviderGateway.fetchGatewayModels(
            baseUrl = prof.baseUrl,
            apiKey = prof.apiKey,
            protocol = prof.protocol,
        )
        val localModelsFallback = if (!fetched.ok && isLocal) probeLocalModels(http, prof.baseUrl) else null
        val effectiveOk = fetched.ok || localModelsFallback != null
        val effectiveModels = if (fetched.models.isNotEmpty()) fetched.models else localModelsFallback.orEmpty()
        val effectiveMs = fetched.latencyMs.takeIf { fetched.ok && it > 0 }
            ?: ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val quota = if (!effectiveOk) {
            ""
        } else if (prof.apiKey.isNotBlank() && !isLocal) {
            probeRelayQuota(prof.baseUrl, prof.apiKey)
        } else if (isLocal) {
            "本地 API · 0 费用"
        } else {
            prof.quotaLabel
        }
        var applied = false
        mutate { cur ->
            val current = cur.profiles.firstOrNull { it.id == profileId } ?: return@mutate cur
            val checked = applyCatalogResult(current, prof, effectiveOk, effectiveModels, effectiveMs, quota)
                ?: return@mutate cur
            applied = true
            cur.copy(profiles = cur.profiles.map { if (it.id == profileId) checked else it })
        }
        if (!applied) return@withContext false to "配置已更改，已忽略旧的测试结果。请重新测试。"
        if (effectiveOk) {
            val extra = buildList {
                add("${effectiveModels.size} 个模型")
                add("${effectiveMs}ms")
                if (prof.id != SolTrialGatewayClient.TRIAL_PROFILE_ID && quota.isNotBlank()) add(quota)
            }.joinToString(" · ")
            true to "✓ ${prof.publicName} 连通正常 · $extra"
        } else {
            if (prof.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) false to "${prof.publicName} 测试失败"
            else false to "${prof.publicName} 测试失败：${fetched.message}"
        }
    }

    fun exportRedactedJson(): String {
        val pub = toPublicView()
        return json.encodeToString(pub)
    }

    fun importProfilesJson(rawJson: String): Pair<Boolean, String> = runCatching {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return false to "导入格式错误：JSON 内容为空"
        }
        val parsedRoot = json.parseToJsonElement(trimmed)
        if (parsedRoot !is JsonObject) {
            return false to "导入格式错误：顶层必须为 JSON 对象"
        }
        val profilesEl = parsedRoot["profiles"]
        if (profilesEl !is JsonArray || profilesEl.isEmpty()) {
            return false to "导入格式错误：必须包含非空的 \"profiles\" 数组"
        }
        // Validate and decode all profiles BEFORE mutating any existing state!
        val validProfiles = profilesEl.mapNotNull { el ->
            if (el !is JsonObject) return@mapNotNull null
            runCatching { json.decodeFromJsonElement<ProviderProfile>(el) }.getOrNull()
                ?.takeIf { it.baseUrl.isNotBlank() && (it.name.isNotBlank() || it.id.isNotBlank()) }
        }
        if (validProfiles.isEmpty()) {
            return false to "导入格式错误：\"profiles\" 数组中未包含有效的模型线路"
        }
        // Validate key reuse before applying any entry in a multi-provider import.
        val existingById = _state.value.profiles.associateBy { it.id }
        val ids = validProfiles.map { it.id }.filter { it.isNotBlank() }
        require(ids.distinct().size == ids.size) { "线路标识重复" }
        require(ai.sol.next.auth.SolTrialGatewayClient.TRIAL_PROFILE_ID !in ids) { "请通过账号登录管理体验线路" }
        for (p in validProfiles) updatedKey(existingById[p.id], p.baseUrl, p.apiKey)
        var added = 0
        validProfiles.forEach { p ->
            upsertProfile(
                id = p.id.takeIf { it.isNotBlank() },
                name = p.name,
                kind = p.kind,
                category = p.category,
                baseUrl = p.baseUrl,
                protocol = p.protocol,
                apiKey = p.apiKey,
                chatModel = p.chatModel,
                imageModel = p.imageModel,
                videoModel = p.videoModel,
                agentModel = p.agentModel,
                visionModel = p.visionModel,
                voiceModel = p.voiceModel,
                portalUrl = p.portalUrl,
            )
            added++
        }
        true to "✓ 已导入 $added 个模型线路配置"
    }.getOrElse { e -> false to "导入格式错误：${e.message}" }

    fun toPublicView(): PublicStateView {
        val st = _state.value
        return PublicStateView(
            activeChatProfileId = st.activeChatProfileId,
            activeImageProfileId = st.activeImageProfileId,
            activeVideoProfileId = st.activeVideoProfileId,
            failoverEnabled = st.failoverEnabled,
            routingMode = st.routingMode,
            totalRequests = st.profiles.sumOf { it.requestCount },
            aggregatedModelCount = aggregatedModelCatalog().size,
            profiles = st.profiles.map { p ->
                PublicProfileView(
                    id = p.id,
                    name = p.publicName,
                    kind = p.kind,
                    category = p.category,
                    baseUrl = p.baseUrl,
                    protocol = p.protocol,
                    hasKey = isProfileConfigured(p),
                    maskedKey = if (isLocalEndpoint(p.baseUrl) && p.apiKey.isBlank()) "本地免密" else maskKey(p.apiKey),
                    chatModel = p.chatModel,
                    imageModel = p.imageModel,
                    videoModel = p.videoModel,
                    cachedModels = p.cachedModels.take(60),
                    portalUrl = p.portalUrl,
                    quotaLabel = if (p.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) "" else p.quotaLabel,
                    lastTtftMs = p.lastTtftMs.takeIf { p.status == "ok" },
                    status = p.status,
                    builtInRelay = p.builtInRelay,
                    failoverPriority = p.failoverPriority,
                    isActiveChat = p.id == st.activeChatProfileId,
                    isActiveImage = p.id == st.activeImageProfileId,
                    isActiveVideo = p.id == st.activeVideoProfileId,
                    isLocal = isLocalEndpoint(p.baseUrl) || p.kind in setOf("ollama", "lmstudio", "llamacpp", "vllm", "local"),
                    requestCount = p.requestCount,
                    failoverCount = p.failoverCount,
                )
            },
        )
    }

    fun snapshotJson(): String = json.encodeToString(toPublicView())

    private fun probeRelayQuota(baseUrl: String, apiKey: String): String {
        val probe = SolProviderGateway.probeGatewayBalance(baseUrl = baseUrl, apiKey = apiKey)
        return if (probe.available) probe.summary else ""
    }

    private fun syncActiveChatToSettings(p: ProviderProfile) {
        if (!isProfileConfigured(p)) return
        val modelId = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
            p.chatModel.trim().ifBlank { if (isLocalEndpoint(p.baseUrl)) "qwen2.5:7b" else "deepseek-flash" },
            p.baseUrl,
        )
        settings.saveCustomModelConfigAtomic(
            baseUrl = p.baseUrl,
            modelId = modelId,
            apiKey = p.apiKey,
            protocol = p.protocol,
            explicitActiveProfileId = SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID,
        )
    }

    private fun mutate(transform: (CcSwitchState) -> CcSwitchState) {
        synchronized(lock) {
            if (loadFailed) {
                val retried = loadInitial()
                if (!loadFailed) {
                    _state.value = retried
                }
            }
            val next = transform(_state.value)
            persistLocked(next)
            _state.value = next
        }
    }

    /** True when the encrypted store file existed on disk at load time but could not be decrypted. */
    fun isStorageLoadFailed(): Boolean = loadFailed

    /** Retries decrypting the persisted encrypted store after a transient Keystore failure. */
    fun retryLoadFromDisk(): Boolean = synchronized(lock) {
        if (!loadFailed) return@synchronized true
        val reloaded = loadInitial()
        if (!loadFailed) {
            _state.value = reloaded
            true
        } else {
            false
        }
    }

    /** Explicitly clears a corrupted encrypted store file after user confirmation so writes can resume. */
    fun resetCorruptedStorage() {
        synchronized(lock) {
            pendingPersistState.set(null)
            runCatching { if (storeFile.exists()) storeFile.delete() }
            loadFailed = false
            _state.value = loadInitial()
        }
    }

    private fun persistLocked(st: CcSwitchState) {
        if (loadFailed) {
            Log.w("SolCcSwitchStore", "Skipping CC-Switch disk write because encrypted store failed to load (fail-closed)")
            return
        }
        pendingPersistState.set(st)
        runCatching {
            persistExecutor.execute {
                if (loadFailed) return@execute
                val latest = pendingPersistState.getAndSet(null) ?: return@execute
                if (loadFailed) return@execute
                runCatching {
                    val encoded = json.encodeToString(latest)
                    val enc = cipher.encryptStringToBase64(encoded)
                    if (enc.isBlank()) {
                        Log.w("SolCcSwitchStore", "Skipping CC-Switch disk write due to blank KeyStore ciphertext")
                        return@runCatching
                    }
                    SolLocalCipher.writeBytesAtomically(storeFile, enc.toByteArray(Charsets.UTF_8))
                }.onFailure { err ->
                    Log.w("SolCcSwitchStore", "CC-Switch persistence failed: ${err.message}")
                }
            }
        }.onFailure { err ->
            Log.w("SolCcSwitchStore", "Failed to schedule CC-Switch persistence: ${err.message}")
        }
    }

    private fun loadInitial(): CcSwitchState {
        val loaded = if (!storeFile.exists()) {
            loadFailed = false
            null
        } else {
            runCatching {
                val raw = storeFile.readText()
                if (raw.isBlank()) {
                    loadFailed = false
                    return@runCatching null
                }
                val dec = cipher.decryptStringFromBase64(raw)
                if (dec.isBlank()) {
                    throw IllegalStateException("Decrypted CC-Switch payload was blank")
                }
                val parsed = json.decodeFromString<CcSwitchState>(dec)
                loadFailed = false
                parsed
            }.getOrElse { err ->
                // Fail closed when encrypted store exists on disk and fails to decrypt/decode,
                // blocking any disk overwrite until decryption succeeds or an explicit reset is invoked.
                loadFailed = true
                Log.w("SolCcSwitchStore", "CC-Switch encrypted store decryption failed (fail-closed): ${err.message}")
                null
            }
        }

        val base = loaded ?: if (BuildConfig.SOL_CODEX_MOBILE) CcSwitchState(
            activeChatProfileId = "", activeAgentProfileId = "", activeVoiceProfileId = "",
            activeImageProfileId = "", activeVideoProfileId = "", activeVisionProfileId = "",
        ) else CcSwitchState()
        // Ensure built-in New API, Sub2API relays AND Local Model API presets always exist across upgrades
        val existingIds = base.profiles.map { it.id }.toSet()
        val missingRelays = defaultProfiles().filter { it.builtInRelay && it.id !in existingIds }
        val missingVolcPlans = defaultProfiles().filter {
            (it.id == "preset_volc_coding_plan" || it.id == "preset_volc_agent_plan") && it.id !in existingIds
        }
        val missingLocals = defaultProfiles().filter { it.id.startsWith("local_") && it.id !in existingIds }
        var profiles = missingRelays + base.profiles + missingVolcPlans + missingLocals

        // Hydrate any existing custom key from SolSettingsStore if no profile has a key yet
        val savedKey = settings.customApiKey.value
        val savedUrl = settings.customApiBaseUrl.value
        val savedModel = settings.customModelId.value
        if (BuildConfig.SOL_CODEX_MOBILE && !loadFailed) {
            val selected = setOf(base.activeImageProfileId, base.activeVideoProfileId)
            profiles = profiles.map { if (it.id in selected) it else mobileTemplate(it) }
            val legacy = settings.customModelProfiles.value
            val activeId = settings.activeModelProfileId.value
            val named = legacy.firstOrNull { it.id == activeId }
            val imports = legacy.toMutableList()
            if (named == null && savedUrl.isNotBlank() &&
                (savedKey.isNotBlank() || isLocalEndpoint(savedUrl)) &&
                !isPlaceholderEndpoint(savedUrl) && !savedUrl.contains("/v2/trial/") &&
                profiles.none { it.baseUrl == savedUrl && it.apiKey == savedKey &&
                    (it.chatModel == savedModel || (it.id == base.activeChatProfileId && primaryModelId(it) == savedModel)) }) {
                imports += SolSettingsStore.CustomModelProfile("legacy", savedModel, savedUrl, savedModel, savedKey,
                    protocol = settings.customApiProtocol.value)
            }
            val mergedRaw = mergeMobileProfiles(base.copy(profiles = profiles), imports, named?.id ?: "legacy")
            // Unify all mobile profiles to automatic protocol detection so users never get stuck on wrong wire options.
            val merged = mergedRaw.copy(
                profiles = mergedRaw.profiles.map { p ->
                    if (p.protocol == SolProviderGateway.PROTO_AUTO) p else p.copy(protocol = SolProviderGateway.PROTO_AUTO)
                },
            )
            return autoBindSingleModelSlots(merged) { isProfileConfiguredInState(it, merged) }
        }
        if (savedKey.isNotBlank() && profiles.none { it.apiKey.isNotBlank() }) {
            val imported = ProviderProfile(
                id = "prof_synced_local",
                name = savedModel.ifBlank { "已配置模型" },
                kind = "custom",
                category = "all",
                baseUrl = savedUrl,
                protocol = settings.customApiProtocol.value,
                apiKey = savedKey,
                chatModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(savedModel.ifBlank { "deepseek-flash" }, savedUrl),
                imageModel = "gpt-image-1",
                videoModel = "sora-2",
                status = "ok",
            )
            profiles = listOf(imported) + profiles
            return base.copy(
                activeChatProfileId = imported.id,
                activeImageProfileId = imported.id,
                activeVideoProfileId = imported.id,
                profiles = profiles,
            )
        }
        return base.copy(profiles = profiles)
    }

    private fun maskKey(key: String): String {
        val k = key.trim()
        if (k.isEmpty()) return ""
        if (k.length <= 8) return "••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    companion object {
        /** A finished request may belong to a previous address or account on the same card. */
        internal fun applyCatalogResult(
            current: ProviderProfile, tested: ProviderProfile, ok: Boolean,
            models: List<String>, latencyMs: Long, quota: String,
        ): ProviderProfile? {
            if (current.id != tested.id || current.baseUrl != tested.baseUrl ||
                current.apiKey != tested.apiKey || current.protocol != tested.protocol) return null
            if (!ok && isBundledLocalTemplateUntouchedStatic(current)) return current
            return current.copy(
                cachedModels = if (ok) models.take(80) else current.cachedModels,
                chatModel = if (ok && current.chatModel.isBlank() && tested.chatModel.isBlank())
                    models.firstOrNull().orEmpty() else current.chatModel,
                lastTtftMs = latencyMs.takeIf { ok },
                quotaLabel = quota.takeIf { ok }.orEmpty(),
                status = when {
                    ok -> "ok"
                    current.apiKey.isBlank() && !isLocalEndpoint(current.baseUrl) -> "unconfigured"
                    else -> "degraded"
                },
            )
        }

        private fun isBundledLocalTemplateUntouchedStatic(p: ProviderProfile): Boolean =
            p.id in BUNDLED_LOCAL_TEMPLATE_IDS &&
                p.apiKey.isBlank() &&
                p.status == "unconfigured" &&
                p.lastTtftMs == null &&
                p.cachedModels.isEmpty() &&
                p.requestCount == 0L

        internal fun isProfileConfiguredInState(p: ProviderProfile?, state: CcSwitchState): Boolean {
            if (p == null) return false
            if (p.baseUrl.isBlank() || isPlaceholderEndpoint(p.baseUrl)) return false
            if (p.apiKey.isNotBlank()) return true
            if (!isLocalEndpoint(p.baseUrl)) return false
            val isExplicitlySelected = p.id == state.activeChatProfileId ||
                p.id == state.activeAgentProfileId ||
                p.id == state.activeVisionProfileId ||
                p.id == state.activeVoiceProfileId ||
                p.id == state.activeImageProfileId ||
                p.id == state.activeVideoProfileId
            return isExplicitlySelected || !isBundledLocalTemplateUntouchedStatic(p)
        }

        internal fun primaryModelId(p: ProviderProfile): String =
            listOf(p.chatModel, p.agentModel, p.visionModel, p.voiceModel, p.imageModel, p.videoModel)
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()

        internal fun projectProfileForModule(p: ProviderProfile, module: String): ProviderProfile {
            val fallback = primaryModelId(p)
            if (fallback.isBlank()) return p
            return when (module.lowercase()) {
                "chat" -> if (p.chatModel.isBlank()) p.copy(chatModel = fallback) else p
                "agent" -> if (p.agentModel.isBlank()) p.copy(agentModel = fallback) else p
                "vision" -> if (p.visionModel.isBlank()) p.copy(visionModel = fallback) else p
                "voice" -> if (p.voiceModel.isBlank()) p.copy(voiceModel = fallback) else p
                "image" -> if (p.imageModel.isBlank()) p.copy(imageModel = fallback) else p
                "video" -> if (p.videoModel.isBlank()) p.copy(videoModel = fallback) else p
                else -> p
            }
        }

        internal fun singleAutoUniversalProfile(
            state: CcSwitchState,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): ProviderProfile? {
            val configured = state.profiles.filter {
                it.id != SolTrialGatewayClient.TRIAL_PROFILE_ID &&
                    isConfigured(it) &&
                    primaryModelId(it).isNotBlank()
            }
            return configured.singleOrNull()
        }

        /** Project the voice route just like the other tasks. Never persist this projection. */
        internal fun conversationVoiceProfile(state: CcSwitchState): ProviderProfile? =
            resolveExplicitOrSingleAutoModule(state, "voice")

        internal fun afterRemoval(state: CcSwitchState, id: String, chatFallback: String = ""): CcSwitchState {
            val remaining = state.copy(
                profiles = state.profiles.filterNot { it.id == id },
                activeChatProfileId = if (state.activeChatProfileId == id) chatFallback else state.activeChatProfileId,
                activeAgentProfileId = state.activeAgentProfileId.takeUnless { it == id } ?: chatFallback,
                activeVisionProfileId = state.activeVisionProfileId.takeUnless { it == id } ?: chatFallback,
                activeVoiceProfileId = state.activeVoiceProfileId.takeUnless { it == id } ?: chatFallback,
                activeImageProfileId = state.activeImageProfileId.takeUnless { it == id } ?: chatFallback,
                activeVideoProfileId = state.activeVideoProfileId.takeUnless { it == id } ?: chatFallback,
            )
            return autoBindSingleModelSlots(remaining)
        }

        internal fun resolveExplicitOrSingleAutoModule(
            state: CcSwitchState,
            module: String,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): ProviderProfile? {
            val mod = module.lowercase()
            val explicitId = when (mod) {
                "chat" -> state.activeChatProfileId
                "agent" -> state.activeAgentProfileId
                "vision" -> state.activeVisionProfileId
                "voice" -> state.activeVoiceProfileId
                "image" -> state.activeImageProfileId
                "video" -> state.activeVideoProfileId
                else -> return null
            }
            val explicit = state.profiles.firstOrNull { it.id == explicitId && isConfigured(it) }
            val single = singleAutoUniversalProfile(state, isConfigured)
            if (explicit != null) {
                return if (single != null && single.id == explicit.id) {
                    projectProfileForModule(explicit, mod)
                } else {
                    explicit
                }
            }
            return single?.let { projectProfileForModule(it, mod) }
        }

        /**
         * Ensures the sole configured model is immediately active for chat when chat is unassigned.
         * Deliberately leaves unassigned specialist slots (`agent`/`vision`/`voice`/`image`/`video`)
         * untouched in persisted state so [resolveExplicitOrSingleAutoModule] applies the sole model
         * dynamically while only 1 model exists, without leaving stale empty-model bindings behind
         * once the user later configures a 2nd model.
         */
        internal fun autoBindSingleModelSlots(
            state: CcSwitchState,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): CcSwitchState {
            val single = singleAutoUniversalProfile(state, isConfigured) ?: return state
            val chatAssigned = state.activeChatProfileId.isNotBlank() &&
                state.profiles.any { it.id == state.activeChatProfileId && isConfigured(it) }
            return if (chatAssigned) state else state.copy(activeChatProfileId = single.id)
        }

        internal fun mergeMobileProfiles(
            state: CcSwitchState, legacy: List<SolSettingsStore.CustomModelProfile>, activeId: String,
        ): CcSwitchState {
            val cards = state.profiles.toMutableList()
            var chat = state.activeChatProfileId
            for (p in legacy) {
                if (p.baseUrl.isBlank() || isPlaceholderEndpoint(p.baseUrl) || p.modelId.isBlank()) continue
                val id = "settings_" + p.id
                val card = cards.firstOrNull { it.id == id } ?: cards.firstOrNull {
                    it.baseUrl == p.baseUrl && it.apiKey == p.apiKey && it.chatModel == p.modelId &&
                        it.category in setOf("all", "chat")
                } ?: ProviderProfile(
                    id = id, name = p.displayName.ifBlank { p.modelId }, kind = "custom", category = "chat",
                    baseUrl = p.baseUrl, protocol = SolProviderGateway.PROTO_AUTO, apiKey = p.apiKey, chatModel = p.modelId,
                    cachedModels = p.cachedModels, status = if (p.apiKey.isNotBlank() || isLocalEndpoint(p.baseUrl)) "ok" else "unconfigured",
                ).also { cards.add(it) }
                if (p.id == activeId) chat = card.id
            }
            return state.copy(profiles = cards, activeChatProfileId = chat)
        }

        internal fun updatedKey(existing: ProviderProfile?, nextUrl: String, input: String): String {
            if (input.isNotBlank()) return input.trim()
            if (existing == null || existing.apiKey.isBlank()) return ""
            val a = existing.baseUrl.toHttpUrlOrNull()
            val b = nextUrl.trim().toHttpUrlOrNull()
            if (a != null && b != null && a.scheme == b.scheme && a.host == b.host && a.port == b.port) {
                return existing.apiKey
            }
            if (isLocalEndpoint(nextUrl)) return ""
            throw IllegalArgumentException("服务地址已更改，请重新填写 API Key")
        }

        private val BUNDLED_LOCAL_TEMPLATE_IDS = setOf("local_ollama", "local_lmstudio", "local_llamacpp")

        fun isPlaceholderEndpoint(baseUrl: String): Boolean {
            val u = baseUrl.trim().lowercase()
            if (u.isBlank()) return true
            val host = runCatching { java.net.URI(u).host.orEmpty().lowercase() }.getOrDefault(u)
            return host.endsWith(".example") ||
                host.endsWith(".example.com") ||
                host.contains("api.newapi.example") ||
                host.contains("sub2.solnext.example") ||
                host.contains("your-newapi") ||
                host.contains("your-sub2api")
        }

        fun isLocalEndpoint(baseUrl: String): Boolean {
            val u = baseUrl.trim().lowercase()
            if (u.isBlank()) return false
            val host = runCatching { java.net.URI(u).host.orEmpty().lowercase() }.getOrDefault("")
            if (host.isBlank()) return false
            if (host == "localhost" || host == "[::1]" || host.endsWith(".local")) return true
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            return octets[0] == 127 || octets[0] == 10 ||
                (octets[0] == 192 && octets[1] == 168) || (octets[0] == 172 && octets[1] in 16..31)
        }

        // Suggested media model names are not user assignments. Keep old configured cards intact.
        internal fun mobileTemplate(p: ProviderProfile): ProviderProfile {
            if (p.status != "unconfigured" || p.apiKey.isNotBlank() || p.requestCount != 0L || p.lastTtftMs != null) return p
            val original = mediaTemplates[p.id] ?: return p
            return if (p == original) p.copy(imageModel = "", videoModel = "") else p
        }

        private val mediaTemplates by lazy {
            defaultProfiles().filter { it.imageModel.isNotBlank() || it.videoModel.isNotBlank() }.associateBy { it.id }
        }

        fun defaultProfiles(): List<ProviderProfile> = listOf(
            ProviderProfile(
                id = "relay_newapi",
                name = "New API 中转系统",
                kind = "newapi",
                category = "all",
                baseUrl = "https://api.newapi.example/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "claude-sonnet-4-6",
                imageModel = "gpt-image-1",
                videoModel = "sora-2",
                portalUrl = "https://api.newapi.example/topup",
                quotaLabel = "支持官方/自建 New API 一站式对话·生图·生视频",
                builtInRelay = true,
                failoverPriority = 1,
            ),
            ProviderProfile(
                id = "relay_sub2api",
                name = "Sub2API 中转系统",
                kind = "sub2api",
                category = "all",
                baseUrl = "https://sub2.solnext.example/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "claude-sonnet-4-6",
                imageModel = "gpt-image-1",
                videoModel = "veo-3",
                portalUrl = "https://sub2.solnext.example/billing",
                quotaLabel = "支持 Sub2API 订阅额度聚合与高速多协议中转",
                builtInRelay = true,
                failoverPriority = 2,
            ),
            ProviderProfile(
                id = "preset_deepseek",
                name = "DeepSeek 官方",
                kind = "deepseek",
                category = "chat",
                baseUrl = "https://api.deepseek.com/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "deepseek-flash",
                failoverPriority = 3,
            ),
            ProviderProfile(
                id = "preset_openai",
                name = "OpenAI",
                kind = "openai",
                category = "all",
                baseUrl = "https://api.openai.com/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "gpt-5.4",
                imageModel = "gpt-image-1",
                videoModel = "sora-2",
                failoverPriority = 4,
            ),
            ProviderProfile(
                id = "preset_anthropic",
                name = "Claude (Anthropic)",
                kind = "anthropic",
                category = "chat",
                baseUrl = "https://api.anthropic.com/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "claude-sonnet-4-6",
                failoverPriority = 5,
            ),
            ProviderProfile(
                id = "preset_gemini",
                name = "Google Gemini",
                kind = "gemini",
                category = "all",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "gemini-2.5-pro",
                imageModel = "imagen-3.0-generate-002",
                videoModel = "veo-3.0-generate-preview",
                failoverPriority = 6,
            ),
            ProviderProfile(
                id = "preset_qwen",
                name = "通义千问 / 万相",
                kind = "qwen",
                category = "all",
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "qwen-plus",
                imageModel = "wanx2.1-t2i-turbo",
                videoModel = "wanx2.1-t2v-turbo",
                failoverPriority = 7,
            ),
            ProviderProfile(
                id = "preset_volc_coding_plan",
                name = "火山 Coding Plan (编程套餐)",
                kind = "volc_coding",
                category = "chat",
                baseUrl = "https://ark.cn-beijing.volces.com/api/coding/v3",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "ark-code-latest",
                quotaLabel = "火山方舟 Coding Plan 专属通道",
                failoverPriority = 8,
            ),
            ProviderProfile(
                id = "preset_volc_agent_plan",
                name = "火山 Agent Plan (智能体套餐)",
                kind = "volc_agent",
                category = "chat",
                baseUrl = "https://ark.cn-beijing.volces.com/api/plan/v3",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "doubao-seed-2.1-pro",
                quotaLabel = "火山方舟 Agent Plan 专属通道",
                failoverPriority = 9,
            ),
            ProviderProfile(
                id = "preset_doubao",
                name = "豆包 / 即梦 (火山方舟)",
                kind = "doubao",
                category = "all",
                baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "doubao-1-5-pro-32k",
                imageModel = "doubao-seedream-3-0-t2i",
                videoModel = "doubao-seedance-1-0-pro",
                failoverPriority = 8,
            ),
            ProviderProfile(
                id = "preset_siliconflow",
                name = "硅基流动 SiliconFlow (生图/生视频)",
                kind = "siliconflow",
                category = "all",
                baseUrl = "https://api.siliconflow.cn/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "Qwen/Qwen2.5-72B-Instruct",
                imageModel = "Kwai-Kolors/Kolors",
                videoModel = "Wan-AI/Wan2.1-T2V-14B",
                failoverPriority = 9,
            ),
            ProviderProfile(
                id = "preset_zhipu",
                name = "智谱 BigModel (CogView / CogVideoX)",
                kind = "zhipu",
                category = "all",
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "glm-4-plus",
                imageModel = "cogview-4-250304",
                videoModel = "cogvideox-flash",
                failoverPriority = 10,
            ),
            ProviderProfile(
                id = "local_ollama",
                name = "Ollama 本地模型 API",
                kind = "ollama",
                category = "chat",
                baseUrl = "http://127.0.0.1:11434/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "qwen2.5:7b",
                quotaLabel = "本机 / 局域网免 API Key 离线直连",
                failoverPriority = 9,
            ),
            ProviderProfile(
                id = "local_lmstudio",
                name = "LM Studio 本地模型 API",
                kind = "lmstudio",
                category = "chat",
                baseUrl = "http://127.0.0.1:1234/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "local-model",
                quotaLabel = "桌面/局域网 LM Studio OpenAI 兼容端点",
                failoverPriority = 10,
            ),
            ProviderProfile(
                id = "local_llamacpp",
                name = "llama.cpp / vLLM 本地服务",
                kind = "llamacpp",
                category = "chat",
                baseUrl = "http://127.0.0.1:8080/v1",
                protocol = SolProviderGateway.PROTO_AUTO,
                chatModel = "default",
                quotaLabel = "Termux / 局域网高性能本地推理服务",
                failoverPriority = 11,
            ),
        )
    }
}
