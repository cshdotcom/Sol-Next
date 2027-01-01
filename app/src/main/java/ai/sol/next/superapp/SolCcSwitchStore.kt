/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.auth.ManagedMediaGrant
import ai.sol.next.bridge.AiStudioInference
import ai.sol.next.bridge.SolWebModelCatalog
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
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.Locale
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
class SolCcSwitchStore private constructor(
    private val context: Context?,
    private val storeFile: File,
    private val settings: SolSettingsStore,
) {
    constructor(context: Context, settings: SolSettingsStore) : this(
        context = context.applicationContext ?: context,
        storeFile = File(File((context.applicationContext ?: context).filesDir, "config"), "ccswitch_v1.enc"),
        settings = settings,
    )

    internal constructor(filesDir: File, settings: SolSettingsStore) : this(
        context = null,
        storeFile = File(File(filesDir, "config"), "ccswitch_v1.enc"),
        settings = settings,
    )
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
        val sourceApp: String = "",
        val sourceProviderId: String = "",
        val nativeProviderJson: String = "",
        /** CC Switch custom endpoints, excluding the selected primary baseUrl. */
        val endpoints: List<String> = emptyList(),
        val isSourceCurrent: Boolean = false,
        val inFailoverQueue: Boolean = false,
        val inAggregation: Boolean = true,
        val cachedModels: List<String> = emptyList(),
        val portalUrl: String = "", // Future commercial top-up / buy credits URL for New API / Sub2API
        val quotaLabel: String = "",
        val lastTtftMs: Long? = null,
        val status: String = "unconfigured", // ok | degraded | unconfigured
        val builtInRelay: Boolean = false,
        val failoverPriority: Int = 100,
        val requestCount: Long = 0L,
        val failoverCount: Long = 0L,
        val thinkingEffort: String = "high",
        val modelMetadata: List<SolProviderGateway.ModelMetadata> = emptyList(),
    )

    // Older gateway profiles included the trial balance in their generated name.
    // Only change the display projection; never rewrite saved user configuration.
    private val ProviderProfile.publicName: String
        get() = if (id == SolTrialGatewayClient.TRIAL_PROFILE_ID) SolTrialGatewayClient.TRIAL_PROFILE_NAME else name

    @Serializable
    data class CcSwitchState(
        val activeChatProfileId: String = "",
        val activeAgentProfileId: String = "",
        val activeVisionProfileId: String = "",
        val activeImageProfileId: String = "",
        val activeVideoProfileId: String = "",
        val activeVoiceProfileId: String = "",
        val failoverEnabled: Boolean = true,
        val routingMode: String = "failover", // direct | failover | aggregation
        val profiles: List<ProviderProfile> = defaultProfiles(),
        val schemaVersion: Int = LEGACY_SCHEMA_VERSION,
        // Private, login-bound media slots. Never project into exportable profiles or chat fallback.
        val managedMedia: ManagedMediaGrant? = null,
    )

    @Serializable
    data class ImportResult(
        val ok: Boolean,
        val importedCount: Int,
        val skippedCount: Int,
        val failedCount: Int,
        val message: String,
        val abortedCount: Int = 0,
    )

    @Serializable
    data class DeepLinkImportResult(
        val ok: Boolean,
        val profileId: String?,
        val message: String,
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
        val agentModel: String = "",
        val visionModel: String = "",
        val voiceModel: String = "",
        val isActiveAgent: Boolean = false,
        val isActiveVision: Boolean = false,
        val isActiveVoice: Boolean = false,
        val thinkingEffort: String = "high",
        val sourceApp: String = "",
        val sourceProviderId: String = "",
        val nativeProviderJson: String = "",
        val endpoints: List<String> = emptyList(),
        val isSourceCurrent: Boolean = false,
        val inFailoverQueue: Boolean = false,
        val inAggregation: Boolean = true,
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
        val activeAgentProfileId: String = "",
        val activeVisionProfileId: String = "",
        val activeVoiceProfileId: String = "",
        val singleAutoProfileId: String = "",
    )

    private val lock = Any()
    private val persistWriteLock = Any()
    private val cipher = SolLocalCipher("sol-next-ccswitch-v1-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolCcSwitchPersist").apply { isDaemon = true }
    }
    private val pendingPersistState = AtomicReference<CcSwitchState?>(null)
    @Volatile private var loadFailed: Boolean = false
    private var loadGen: Long = 0L
    internal var backupTimestampProvider: () -> Long = { System.currentTimeMillis() }
    private val _storageLoadGeneration = MutableStateFlow(0L)
    val storageLoadGeneration: StateFlow<Long> = _storageLoadGeneration.asStateFlow()
    private val _lastPersistError = MutableStateFlow<String?>(null)
    val lastPersistError: StateFlow<String?> = _lastPersistError.asStateFlow()
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<CcSwitchState> = _state.asStateFlow()

    internal fun setManagedMedia(expected: CcSwitchState, grant: ManagedMediaGrant?): Boolean =
        synchronized(lock) {
            if (_state.value !== expected) return@synchronized false
            mutateSync { it.copy(managedMedia = grant) }
        }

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
        val resolved = resolveActiveModuleInState(
            state = _state.value,
            module = "chat",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = false,
        )
        return resolved ?: fallbackFromSettingsCustomModel()
    }

    /** Atomic helper returning a single consistent configured endpoint for chat/agent tasks. */
    fun resolveConfiguredChatEndpoint(): ProviderProfile? = activeChatProfile()

    /** Resolve from one snapshot so the selected model, endpoint and credential always belong together. */
    fun explicitModuleProfile(module: String): ProviderProfile? {
        val st = _state.value
        return resolveExplicitOrSingleAutoModule(st, module) { isProfileConfiguredInState(it, st) }
    }

    /** Atomic helper returning a single consistent configured endpoint for voice/live tasks. */
    fun resolveConfiguredVoiceEndpoint(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        return activeVoiceProfile() ?: activeChatProfile()
    }

    /** Returns ordered failover candidates honoring `failoverEnabled`, `routingMode`, `status`, and `failoverPriority`. */
    fun failoverCandidates(modality: String = "chat"): List<ProviderProfile> {
        val mod = modality.lowercase()
        // Never implicitly fall back to arbitrary saved BYOK profiles when ¥5.00 charity quota is active!
        if (isBuiltInCharityActive() && mod != "image" && mod != "video") {
            return emptyList()
        }
        val st = _state.value
        val primary = resolveModuleProfile(mod)
        val configured = st.profiles.filter { p ->
            p.inFailoverQueue && isProfileConfigured(p) && when (mod) {
                "image" -> p.imageModel.isNotBlank() || p.builtInRelay
                "video" -> p.videoModel.isNotBlank() || p.builtInRelay
                else -> true
            }
        }.sortedWith(compareBy<ProviderProfile>({ it.status == "degraded" }, { it.failoverPriority }))
        if (!st.failoverEnabled || st.routingMode != "failover") {
            return listOfNotNull(primary)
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
        val charity = isBuiltInCharityActive()
        val resolved = resolveActiveModuleInState(
            state = _state.value,
            module = "image",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = charity,
        )
        if (resolved != null || BuildConfig.SOL_CODEX_MOBILE || charity) return resolved
        return fallbackFromSettingsCustomModel()
    }

    fun activeVideoProfile(): ProviderProfile? {
        val charity = isBuiltInCharityActive()
        val resolved = resolveActiveModuleInState(
            state = _state.value,
            module = "video",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = charity,
        )
        if (resolved != null || BuildConfig.SOL_CODEX_MOBILE || charity) return resolved
        return fallbackFromSettingsCustomModel()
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
                cachedModels = custom.cachedModels,
                modelMetadata = custom.modelMetadata,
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
        if (isBuiltInCharityActive()) return null
        return resolveActiveModuleInState(
            state = _state.value,
            module = "agent",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = false,
        ) ?: fallbackFromSettingsCustomModel()
    }

    fun activeVisionProfile(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        return resolveActiveModuleInState(
            state = _state.value,
            module = "vision",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = false,
        ) ?: fallbackFromSettingsCustomModel()
    }

    fun activeVoiceProfile(): ProviderProfile? {
        if (isBuiltInCharityActive()) return null
        val resolved = resolveActiveModuleInState(
            state = _state.value,
            module = "voice",
            mobileEdition = BuildConfig.SOL_CODEX_MOBILE,
            charityActive = false,
        )
        if (resolved != null || BuildConfig.SOL_CODEX_MOBILE) return resolved
        return fallbackFromSettingsCustomModel()
    }

    /**
     * Explicitly clears a manual specialist slot override (`agent|vision|voice|image|video`)
     * back to blank (`""`) — or back to automatic single-model sharing when only 1 model exists.
     * Returns `false` without modifying any profile if the slot is already blank, if [expectedPrevId]
     * does not match the current binding, or if persistence fails / storage is in [loadFailed] state.
     */
    fun clearModuleSlot(module: String, expectedPrevId: String? = null): Boolean {
        val mod = module.trim().lowercase(Locale.ROOT)
        if (mod !in SPECIALIST_MODULES) return false
        var cleared = false
        val persisted = mutateSync { cur ->
            val prevId = activeProfileIdForSpecialist(cur, mod)
            if (prevId.isBlank()) return@mutateSync cur
            if (expectedPrevId != null && prevId != expectedPrevId) return@mutateSync cur
            val next = clearModuleSlotInState(cur, mod, expectedPrevId)
            cleared = true
            next
        }
        return persisted && cleared
    }

    /** Assigns a specific provider & optional module-specific model ID to any module (`chat|agent|vision|image|video|voice`). */
    fun assignModuleSlot(module: String, profileId: String, modelOverride: String? = null): ProviderProfile? =
        assignModuleSlot(module, profileId, modelOverride, null, null)

    /** Activate the profile that was actually checked. Do not apply another
     * account's catalog if the profile was edited during the network call. */
    internal fun activateCheckedChat(expected: ProviderProfile, catalog: SolProviderGateway.ModelsFetchResult?) =
        assignModuleSlot("chat", expected.id, null, expected, catalog)

    private fun assignModuleSlot(
        module: String, profileId: String, modelOverride: String?, expected: ProviderProfile?,
        catalog: SolProviderGateway.ModelsFetchResult?,
    ): ProviderProfile? {
        if (module.lowercase() !in setOf("chat", "all", "vision", "voice", "agent", "image", "video")) return null
        val cleanOverride = modelOverride?.trim()
        var found = false
        val persisted = mutateSync { cur ->
            val target = cur.profiles.firstOrNull { it.id == profileId } ?: return@mutateSync cur
            if (expected != null && expected != target) return@mutateSync cur
            if (module.equals("chat", true) || module.equals("all", true)) {
                if (!isProfileConfiguredInState(target, cur) ||
                    (cleanOverride.isNullOrBlank() && target.chatModel.isBlank())) return@mutateSync cur
            }
            found = true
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
                            else -> withStatus.withChatModel(cleanOverride)
                        }
                    } else if (catalog != null && catalog.models.isNotEmpty()) {
                        withStatus.withCatalog(catalog.models, catalog.modelMetadata)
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
        if (!found || !persisted) return null
        val finalTarget = _state.value.profiles.firstOrNull { it.id == profileId } ?: return null
        if (module.equals("chat", true) || module.equals("all", true)) {
            if (!syncActiveChatToSettings(finalTarget, activate = true)) return null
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
        imageModel: String? = null,
        videoModel: String? = null,
        portalUrl: String = "",
        activateFor: String = "",
        agentModel: String? = null,
        visionModel: String? = null,
        voiceModel: String? = null,
        fetchedModels: List<String>? = null,
        modelMetadata: List<SolProviderGateway.ModelMetadata>? = null,
        thinkingEffort: String? = null,
        sourceApp: String? = null,
        sourceProviderId: String? = null,
        nativeProviderJson: String? = null,
        endpoints: List<String>? = null,
        inFailoverQueue: Boolean? = null,
    ): ProviderProfile = upsertProfileChecked(
        id = id,
        name = name,
        kind = kind,
        category = category,
        baseUrl = baseUrl,
        protocol = protocol,
        apiKey = apiKey,
        chatModel = chatModel,
        imageModel = imageModel,
        videoModel = videoModel,
        portalUrl = portalUrl,
        activateFor = activateFor,
        agentModel = agentModel,
        visionModel = visionModel,
        voiceModel = voiceModel,
        fetchedModels = fetchedModels,
        modelMetadata = modelMetadata,
        thinkingEffort = thinkingEffort,
        sourceApp = sourceApp,
        sourceProviderId = sourceProviderId,
        nativeProviderJson = nativeProviderJson,
        endpoints = endpoints,
        inFailoverQueue = inFailoverQueue,
    ).second

    private fun upsertProfileChecked(
        id: String?,
        name: String,
        kind: String,
        category: String,
        baseUrl: String,
        protocol: String,
        apiKey: String,
        chatModel: String,
        imageModel: String? = null,
        videoModel: String? = null,
        portalUrl: String = "",
        activateFor: String = "",
        agentModel: String? = null,
        visionModel: String? = null,
        voiceModel: String? = null,
        fetchedModels: List<String>? = null,
        modelMetadata: List<SolProviderGateway.ModelMetadata>? = null,
        thinkingEffort: String? = null,
        sourceApp: String? = null,
        sourceProviderId: String? = null,
        nativeProviderJson: String? = null,
        endpoints: List<String>? = null,
        isSourceCurrent: Boolean? = null,
        inFailoverQueue: Boolean? = null,
    ): Pair<Boolean, ProviderProfile> {
        val normUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trim().trimEnd('/') }
        var committedProfile: ProviderProfile? = null
        val persisted = synchronized(lock) {
            val cur = _state.value
            val existing = if (!id.isNullOrBlank()) cur.profiles.firstOrNull { it.id == id } else null
            val finalId = existing?.id
                ?: id?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) }
                ?: ("prof_" + UUID.randomUUID().toString().replace("-", "").take(8))
            val resolvedBaseUrl = normUrl.ifBlank { existing?.baseUrl.orEmpty() }
            val normProto = cardProtocol(
                finalId, baseUrl.ifBlank { resolvedBaseUrl }, protocol, chatModel.ifBlank { existing?.chatModel.orEmpty() },
            )
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                committedProfile = existing ?: ProviderProfile(
                    id = finalId,
                    name = name.trim().ifBlank { kind.uppercase() },
                    kind = kind.trim().ifBlank { "custom" },
                    category = category.trim().ifBlank { "all" },
                    baseUrl = resolvedBaseUrl,
                    protocol = normProto,
                    apiKey = apiKey.trim(),
                    chatModel = chatModel.trim(),
                )
                return@synchronized false
            }
            val finalKey = updatedKey(existing, resolvedBaseUrl, apiKey)
            val alternatives = requireNotNull(safeImportedEndpoints(
                resolvedBaseUrl, endpoints ?: existing?.endpoints.orEmpty(),
            )) { "备用接口地址无效或不安全" }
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
                thinkingEffort = ai.sol.next.settings.normalizeModelThinkingLevel(
                    thinkingEffort ?: existing?.thinkingEffort.orEmpty(),
                ),
                agentModel = agentModel?.trim() ?: existing?.agentModel.orEmpty(),
                visionModel = visionModel?.trim() ?: existing?.visionModel.orEmpty(),
                imageModel = imageModel?.trim() ?: existing?.imageModel.orEmpty(),
                videoModel = videoModel?.trim() ?: existing?.videoModel.orEmpty(),
                voiceModel = voiceModel?.trim() ?: existing?.voiceModel.orEmpty(),
                sourceApp = sourceApp?.trim() ?: existing?.sourceApp.orEmpty(),
                sourceProviderId = sourceProviderId?.trim() ?: existing?.sourceProviderId.orEmpty(),
                nativeProviderJson = nativeProviderJson?.trim() ?: sameRoute?.nativeProviderJson.orEmpty(),
                endpoints = alternatives,
                isSourceCurrent = isSourceCurrent ?: existing?.isSourceCurrent ?: false,
                inFailoverQueue = inFailoverQueue ?: existing?.inFailoverQueue ?: false,
                inAggregation = existing?.inAggregation ?: true,
                cachedModels = sameRoute?.cachedModels.orEmpty(),
                modelMetadata = sameRoute?.modelMetadata.orEmpty(),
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
            ).withCatalog(fetchedModels, modelMetadata)
            committedProfile = updated
            val list = if (existing != null) {
                cur.profiles.map { if (it.id == finalId) updated else it }
            } else {
                cur.profiles + updated
            }
            var next = cur.copy(profiles = list)
            when (activateFor.trim().lowercase(Locale.ROOT)) {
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
            val finalState = autoBindSingleModelSlots(next)
            pendingPersistState.set(null)
            if (!writeSnapshotNow(finalState)) {
                return@synchronized false
            }
            _state.value = finalState
            true
        }
        val finalProfile = committedProfile!!
        if (persisted) {
            val stAfter = _state.value
            val normActivateAfter = activateFor.trim()
            val activateChat = normActivateAfter.equals("chat", true) || normActivateAfter.equals("all", true)
            if (activateChat ||
                (stAfter.activeChatProfileId == finalProfile.id &&
                    (settings.activeModelProfileId.value == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID ||
                        singleAutoUniversalProfile(stAfter) { isProfileConfiguredInState(it, stAfter) }?.id == finalProfile.id))
            ) {
                syncActiveChatToSettings(projectProfileForModule(finalProfile, "chat"), activate = activateChat)
            }
        }
        return persisted to finalProfile
    }

    fun activateProfile(profileId: String, modality: String = "chat"): ProviderProfile? =
        assignModuleSlot(modality, profileId)

    fun deleteProfile(profileId: String): Boolean {
        synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return false
            }
            val cur = _state.value
            val existing = cur.profiles.firstOrNull { it.id == profileId } ?: return false
            if (existing.builtInRelay) return false // Built-in New API & Sub2API relays stay available
            val deletingActive = cur.activeChatProfileId == profileId
            val matchedSettingsRoute = settings.matchesCustomRoute(existing.baseUrl, existing.apiKey)
            val configuredFallback = if (BuildConfig.SOL_CODEX_MOBILE) null else
                cur.profiles
                    .filter { it.id != profileId && isProfileConfigured(it) }
                    .sortedBy { it.failoverPriority }
                    .firstOrNull()
            val fallbackId = configuredFallback?.id.orEmpty()
            val next = afterRemoval(cur, profileId, fallbackId)
            val promotedSolo = singleAutoUniversalProfile(next) { isProfileConfiguredInState(it, next) }
            pendingPersistState.set(null)
            if (!writeSnapshotNow(next)) {
                return false
            }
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

    /**
     * Duplicates an existing provider profile (preserving URL, protocol, API key, model IDs, cached catalog,
     * and portal URL while resetting usage/latency stats and `builtInRelay = false`).
     * Never auto-pins any specialist slot.
     */
    fun cloneProfile(profileId: String, newName: String = ""): ProviderProfile? {
        if (profileId == SolTrialGatewayClient.TRIAL_PROFILE_ID) return null
        var created: ProviderProfile? = null
        val persisted = mutateSync { cur ->
            val source = cur.profiles.firstOrNull { it.id == profileId } ?: return@mutateSync cur
            val existingIds = cur.profiles.map { it.id }.toSet()
            var nextId: String
            do {
                nextId = "prof_" + UUID.randomUUID().toString().replace("-", "").take(8)
            } while (nextId in existingIds)
            val resolvedName = newName.trim().ifBlank { "${source.publicName} (Copy)" }
            val configured = (source.apiKey.isNotBlank() || isLocalEndpoint(source.baseUrl)) &&
                !isPlaceholderEndpoint(source.baseUrl)
            val nextPriority = (cur.profiles.maxOfOrNull { it.failoverPriority } ?: 0) + 1
            val clone = source.copy(
                id = nextId,
                isSourceCurrent = false,
                name = resolvedName,
                quotaLabel = "",
                lastTtftMs = null,
                status = if (configured) "ok" else "unconfigured",
                builtInRelay = false,
                failoverPriority = nextPriority,
                requestCount = 0L,
                failoverCount = 0L,
            )
            created = clone
            autoBindSingleModelSlots(cur.copy(profiles = cur.profiles + clone))
        }
        return if (persisted) created else null
    }

    /**
     * Shifts [profileId]'s failover priority by [delta] (`-1` = higher priority / up, `+1` = lower / down)
     * and re-normalizes priorities to dense 1-based integers.
     */
    fun moveFailoverPriority(profileId: String, delta: Int): Boolean {
        if (delta == 0) return false
        var changed = false
        val persisted = mutateSync { cur ->
            val updated = moveFailoverPriorityInState(cur, profileId, delta)
            changed = updated != cur
            updated
        }
        return persisted && changed
    }

    /**
     * Explicitly assigns dense 1-based failover priorities matching [orderedIds] first,
     * followed by any remaining profiles in their existing priority order.
     */
    fun reorderFailoverPriorities(orderedIds: List<String>): Boolean {
        if (orderedIds.isEmpty()) return false
        var changed = false
        val persisted = mutateSync { cur ->
            val updated = reorderFailoverPrioritiesInState(cur, orderedIds)
            changed = updated != cur
            updated
        }
        return persisted && changed
    }

    /**
     * Quickly swaps ONLY `chatModel` on [profileId] (preserving API key, endpoint, cached models, and all
     * specialist model overrides), syncing settings immediately if [profileId] is the active chat route.
     */
    fun quickSwapModelId(profileId: String, newChatModel: String): ProviderProfile? {
        val trimmed = newChatModel.trim()
        if (trimmed.isEmpty() || profileId == SolTrialGatewayClient.TRIAL_PROFILE_ID) return null
        var updatedProfile: ProviderProfile? = null
        val persisted = mutateSync { cur ->
            val existing = cur.profiles.firstOrNull { it.id == profileId } ?: return@mutateSync cur
            val enforced = SolProviderGateway.enforceDeepSeekV41Flash(trimmed, existing.baseUrl)
            val updated = existing.withChatModel(enforced)
            updatedProfile = updated
            val next = cur.copy(profiles = cur.profiles.map { if (it.id == profileId) updated else it })
            autoBindSingleModelSlots(next)
        }
        if (!persisted) return null
        val finalProfile = updatedProfile ?: return null
        val stAfter = _state.value
        val isActiveChat = stAfter.activeChatProfileId == finalProfile.id ||
            singleAutoUniversalProfile(stAfter) { isProfileConfiguredInState(it, stAfter) }?.id == finalProfile.id
        if (isActiveChat && !isBuiltInCharityActive()) {
            syncActiveChatToSettings(projectProfileForModule(finalProfile, "chat"))
        }
        return finalProfile
    }

    /**
     * Resets `status = "ok"` (for configured profiles) and clears `failoverCount = 0` on [profileId]
     * (or all profiles when [profileId] is `null`) so recovered providers immediately re-enter failover rotation.
     * Returns the number of matching profiles reset (or 0 if persistence fails / storage is unavailable).
     */
    fun resetHealthAndCircuitBreaker(profileId: String? = null): Int {
        var resetCount = 0
        val persisted = mutateSync { cur ->
            val (next, count) = resetHealthAndCircuitBreakerInState(cur, profileId)
            resetCount = count
            next
        }
        return if (persisted) resetCount else 0
    }

    /**
     * Exports a `ccswitch://v1/import?...` deep link for [profileId].
     * Redacted by default (`includeKey = false` omits `apiKey`).
     */
    fun exportDeepLink(profileId: String, includeKey: Boolean = false): String? {
        val profile = _state.value.profiles.firstOrNull { it.id == profileId } ?: return null
        return buildDeepLink(profile, includeKey = includeKey)
    }

    /**
     * Imports a provider profile from a `ccswitch://v1/import?...` or `solnext://v1/import?...` deep link
     * and returns [DeepLinkImportResult] containing the exact committed [DeepLinkImportResult.profileId].
     * Never auto-pins specialist slots.
     */
    fun importDeepLinkDetailed(uri: String): DeepLinkImportResult {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return DeepLinkImportResult(false, null, "存储加载失败：请先重试加载或重置损坏存储后再导入")
        }
        val raw = uri.trim()
        if (raw.isEmpty()) return DeepLinkImportResult(false, null, "导入链接为空")
        val prefix = raw.substringBefore('?').trimEnd('/').lowercase(Locale.ROOT)
        if (prefix != "ccswitch://v1/import" && prefix != "solnext://v1/import") {
            return DeepLinkImportResult(false, null, "不支持的导入链接协议，请使用 ccswitch://v1/import 或 solnext://v1/import")
        }
        val parsed = runCatching { SolProviderGateway.parseCcSwitchImport(raw) }.getOrNull()
            ?: return DeepLinkImportResult(false, null, "导入链接格式错误，未能识别线路参数")
        return persistImportedProvider(parsed)
    }

    /** Imports one CC Switch provider JSON record into the encrypted mobile profile store. */
    fun importProviderJsonDetailed(rawJson: String): DeepLinkImportResult {
        val providerObject = runCatching { json.parseToJsonElement(rawJson.trim()) as? JsonObject }.getOrNull()
            ?: return DeepLinkImportResult(false, null, "CC Switch 供应商 JSON 格式错误")
        if (providerObject.containsKey("profiles") || providerObject.containsKey("mcpServers")) {
            return DeepLinkImportResult(false, null, "请选择单个供应商记录或使用备份导入")
        }
        val parsed = runCatching { SolProviderGateway.parseCcSwitchImport(rawJson) }.getOrNull()
            ?: return DeepLinkImportResult(false, null, "供应商配置不适用于 API Key 模型线路或官方账号登录")
        return persistImportedProvider(parsed)
    }

    /** Imports portable API-key profiles from a CC Switch 4.0.63 SQL database dump. */
    fun importCcSwitchSqlDetailed(rawSql: String): ImportResult {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return ImportResult(false, 0, 0, 0, "存储加载失败：请先重试加载或重置损坏存储后再导入")
        }
        val desktopRows = try {
            CcSwitchSqlImport.parse(rawSql)
        } catch (error: IllegalArgumentException) {
            return ImportResult(false, 0, 0, 1, error.message.orEmpty().take(360).ifBlank { "CC Switch SQL 备份格式无效" })
        }
        return importCcSwitchProviderRows(desktopRows)
    }

    /** Imports a CC Switch SQLite file through a read-only, fixed-schema query. */
    fun importCcSwitchDatabaseDetailed(databaseFile: File): ImportResult {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return ImportResult(false, 0, 0, 0, "存储加载失败：请先重试加载或重置损坏存储后再导入")
        }
        val desktopRows = try {
            CcSwitchSqlImport.parse(databaseFile)
        } catch (error: IllegalArgumentException) {
            return ImportResult(false, 0, 0, 1, error.message.orEmpty().take(360).ifBlank { "CC Switch SQLite 备份格式无效" })
        }
        return importCcSwitchProviderRows(desktopRows)
    }

    private fun importCcSwitchProviderRows(desktopRows: List<JSONObject>): ImportResult {
        if (desktopRows.isEmpty()) {
            return ImportResult(false, 0, 0, 0, "SQL 备份中没有可导入的 CC Switch 模型供应商")
        }

        var skipped = 0
        val profiles = desktopRows.mapNotNull { provider ->
            val imported = runCatching { SolProviderGateway.parseCcSwitchImport(provider.toString()) }.getOrNull()
            if (imported == null) {
                skipped++
                return@mapNotNull null
            }
            val baseUrl = SolProviderGateway.normalizeGatewayBaseUrl(imported.baseUrl)
                .ifBlank { imported.baseUrl.trim().trimEnd('/') }
            val endpoint = baseUrl.toHttpUrlOrNull()
            if (endpoint == null ||
                endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty() || endpoint.fragment != null ||
                isPlaceholderEndpoint(baseUrl) ||
                (endpoint.scheme != "https" && !isLocalEndpoint(baseUrl))
            ) {
                skipped++
                return@mapNotNull null
            }
            val sourceApp = imported.app.trim().lowercase(Locale.ROOT).take(32)
            val sourceId = imported.sourceId.trim()
            if (sourceApp.isBlank() || sourceId.isBlank()) {
                skipped++
                return@mapNotNull null
            }
            val sourceKey = "cc_${sourceApp}_$sourceId"
            ProviderProfile(
                id = sourceKey.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) }
                    ?: "cc_" + UUID.nameUUIDFromBytes(sourceKey.toByteArray(Charsets.UTF_8)),
                name = imported.displayName.trim().ifBlank { sourceId }.take(120),
                kind = publicProtocol(imported.protocol).takeUnless { it == SolProviderGateway.PROTO_AUTO } ?: "custom",
                category = "all",
                baseUrl = baseUrl,
                protocol = SolProviderGateway.automaticProtocol(imported.baseUrl, imported.protocol, imported.modelId),
                apiKey = imported.apiKey,
                chatModel = SolProviderGateway.enforceDeepSeekV41Flash(imported.modelId, baseUrl),
                agentModel = imported.agentModel,
                visionModel = imported.visionModel,
                voiceModel = imported.voiceModel,
                imageModel = imported.imageModel,
                videoModel = imported.videoModel,
                sourceApp = sourceApp,
                sourceProviderId = sourceId,
                nativeProviderJson = imported.nativeProviderJson,
                endpoints = safeImportedEndpoints(baseUrl, imported.endpoints) ?: run {
                    skipped++
                    return@mapNotNull null
                },
                isSourceCurrent = imported.isCurrent,
                inFailoverQueue = provider.optBoolean("inFailoverQueue", false),
                failoverPriority = provider.optInt("sortIndex", 99).coerceIn(0, 999_999) + 1,
            )
        }
        if (profiles.isEmpty()) {
            return ImportResult(
                false,
                0,
                skipped,
                0,
                "发现 ${desktopRows.size} 个桌面供应商，但没有可迁移的 API Key 模型线路。官方账号和本地环境变量引用需要在手机上单独配置。",
            )
        }
        val currentCodexId = profiles.singleOrNull {
            it.sourceApp == "codex" && it.isSourceCurrent && it.chatModel.isNotBlank() &&
                (it.apiKey.isNotBlank() || isLocalEndpoint(it.baseUrl))
        }?.id.orEmpty()
        val imported = importProfilesJsonDetailed(
            json.encodeToString(CcSwitchState(profiles = profiles, activeChatProfileId = currentCodexId)),
            desktopMerge = true,
        )
        return imported.copy(
            skippedCount = imported.skippedCount + skipped,
            message = if (imported.ok) {
                imported.message + if (skipped > 0) "，另有 $skipped 个账号型、无效地址或不支持的条目已跳过" else ""
            } else imported.message,
        )
    }

    private fun persistImportedProvider(parsed: SolProviderGateway.ImportedProvider): DeepLinkImportResult {
        val normalizedUrl = SolProviderGateway.normalizeGatewayBaseUrl(parsed.baseUrl)
            .ifBlank { parsed.baseUrl.trim().trimEnd('/') }
        val httpUrl = normalizedUrl.toHttpUrlOrNull()
            ?: return DeepLinkImportResult(false, null, "导入地址格式无效")
        if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty() || httpUrl.fragment != null) {
            return DeepLinkImportResult(false, null, "导入地址不得包含内嵌账号密码")
        }
        if (isPlaceholderEndpoint(normalizedUrl)) {
            return DeepLinkImportResult(false, null, "导入地址为示例占位地址，请填入真实接口地址")
        }
        if (httpUrl.scheme != "https" && !isLocalEndpoint(normalizedUrl)) {
            return DeepLinkImportResult(false, null, "远程接口必须使用 HTTPS，仅本机/局域网地址允许 HTTP")
        }
        val (savedOk, saved) = upsertProfileChecked(
            id = null,
            name = parsed.displayName.trim().ifBlank { httpUrl.host },
            kind = publicProtocol(parsed.protocol).takeUnless { it == SolProviderGateway.PROTO_AUTO } ?: "custom",
            category = "all",
            baseUrl = parsed.baseUrl,
            protocol = parsed.protocol,
            apiKey = parsed.apiKey,
            chatModel = SolProviderGateway.enforceDeepSeekV41Flash(parsed.modelId, normalizedUrl),
            imageModel = parsed.imageModel,
            videoModel = parsed.videoModel,
            agentModel = parsed.agentModel,
            visionModel = parsed.visionModel,
            voiceModel = parsed.voiceModel,
            sourceApp = parsed.app,
            sourceProviderId = parsed.sourceId,
            nativeProviderJson = parsed.nativeProviderJson,
            endpoints = safeImportedEndpoints(normalizedUrl, parsed.endpoints)
                ?: return DeepLinkImportResult(false, null, "导入配置包含无效或不安全的备用接口地址"),
            isSourceCurrent = parsed.isCurrent,
            inFailoverQueue = nativeQueueSetting(parsed.nativeProviderJson),
            activateFor = "",
        )
        if (!savedOk) {
            return DeepLinkImportResult(
                ok = false,
                profileId = null,
                message = "导入保存失败：${_lastPersistError.value ?: "磁盘写入失败"}",
            )
        }
        return DeepLinkImportResult(
            ok = true,
            profileId = saved.id,
            message = "✓ 已导入线路：${saved.publicName}",
        )
    }

    /**
     * Imports a provider profile from a `ccswitch://v1/import?...` or `solnext://v1/import?...` deep link.
     * Never auto-pins specialist slots. Delegates to [importDeepLinkDetailed].
     */
    fun importDeepLink(uri: String): Pair<Boolean, String> {
        val result = importDeepLinkDetailed(uri)
        return result.ok to result.message
    }

    fun setFailoverEnabled(enabled: Boolean) = setRoutingMode(if (enabled) "failover" else "direct")

    fun setRoutingMode(mode: String) {
        val norm = mode.trim().lowercase().takeIf { it in setOf("direct", "aggregation", "failover") } ?: "direct"
        mutateSync { it.copy(routingMode = norm, failoverEnabled = norm == "failover") }
    }

    fun setAggregationMember(profileId: String, included: Boolean): Boolean = mutateSync { cur ->
        if (profileId == cur.activeChatProfileId) return@mutateSync cur
        cur.copy(profiles = cur.profiles.map { if (it.id == profileId) it.copy(inAggregation = included) else it })
    }

    fun recordUsage(profileId: String, failoverTriggered: Boolean = false) {
        mutateAsync { cur ->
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
        st.profiles.filter { isProfileConfigured(it) && visibleInChatPicker(it, st) }.forEach { p ->
            if (p.chatModel.isNotBlank()) out.putIfAbsent(p.chatModel, p.publicName)
            if (p.agentModel.isNotBlank()) out.putIfAbsent(p.agentModel, p.publicName)
            if (st.routingMode != "aggregation") p.cachedModels.take(30).forEach { m -> out.putIfAbsent(m, p.publicName) }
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
        val cm = context?.getSystemService(android.net.ConnectivityManager::class.java)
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
                imageModel = null,
                videoModel = null,
                activateFor = if (idx == 0) "chat" else "",
            )
            mutateSync { cur ->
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
        val persisted = mutateSync { cur ->
            val current = cur.profiles.firstOrNull { it.id == profileId } ?: return@mutateSync cur
            val checked = applyCatalogResult(
                current, prof, effectiveOk, effectiveModels, effectiveMs, quota,
                fetched.modelMetadata.takeIf { fetched.ok }, catalogReceived = effectiveOk || fetched.catalogReceived,
            )
                ?: return@mutateSync cur
            applied = true
            cur.copy(profiles = cur.profiles.map { if (it.id == profileId) checked else it })
        }
        if (!applied) return@withContext false to "配置已更改，已忽略旧的测试结果。请重新测试。"
        if (!persisted) return@withContext false to "测试结果保存失败：${_lastPersistError.value ?: "磁盘写入失败"}"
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
        val st = _state.value
        val pub = toPublicView()
        val exportableIds = st.profiles.asSequence()
            .filter { p ->
                p.id != SolTrialGatewayClient.TRIAL_PROFILE_ID && !isUntouchedBundledPreset(p, st)
            }
            .map { it.id }
            .toSet()
        val filteredPub = pub.copy(
            activeChatProfileId = pub.activeChatProfileId.takeIf { it in exportableIds }.orEmpty(),
            activeAgentProfileId = pub.activeAgentProfileId.takeIf { it in exportableIds }.orEmpty(),
            activeVisionProfileId = pub.activeVisionProfileId.takeIf { it in exportableIds }.orEmpty(),
            activeVoiceProfileId = pub.activeVoiceProfileId.takeIf { it in exportableIds }.orEmpty(),
            activeImageProfileId = pub.activeImageProfileId.takeIf { it in exportableIds }.orEmpty(),
            activeVideoProfileId = pub.activeVideoProfileId.takeIf { it in exportableIds }.orEmpty(),
            profiles = pub.profiles.filter { it.id in exportableIds }.map {
                // A shared backup should also omit key fragments and account-specific links.
                it.copy(maskedKey = "", portalUrl = "", quotaLabel = "")
            },
            singleAutoProfileId = pub.singleAutoProfileId.takeIf { it in exportableIds }.orEmpty(),
        )
        return json.encodeToString(filteredPub)
    }

    private data class ValidatedImportRow(
        val profile: ProviderProfile,
        val normUrl: String,
        val normProto: String,
        val hasImageModel: Boolean,
        val hasVideoModel: Boolean,
        val hasAgentModel: Boolean,
        val hasVisionModel: Boolean,
        val hasVoiceModel: Boolean,
        val hasSourceApp: Boolean,
        val hasSourceProviderId: Boolean,
        val hasNativeProviderJson: Boolean,
        val hasSourceCurrent: Boolean,
        val hasQueueSetting: Boolean,
        val hasAggregationSetting: Boolean,
        val hasThinkingEffort: Boolean,
        val hasEndpoints: Boolean,
        val normalizedEndpoints: List<String>,
        val hasFailoverPriority: Boolean,
    )

    fun importProfilesJsonDetailed(rawJson: String): ImportResult = importProfilesJsonDetailed(rawJson, desktopMerge = false)

    private fun importProfilesJsonDetailed(rawJson: String, desktopMerge: Boolean): ImportResult {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return ImportResult(
                ok = false,
                importedCount = 0,
                skippedCount = 0,
                failedCount = 0,
                message = "存储加载失败：请先重试加载或重置损坏存储后再导入",
                abortedCount = 0,
            )
        }
        val trimmed = rawJson.trim().removePrefix("\uFEFF").trimStart()
        if (!desktopMerge && !trimmed.startsWith("{") && !trimmed.startsWith("[") &&
            trimmed.contains("providers", ignoreCase = true) &&
            Regex("(?i)\\bINSERT\\s+(?:OR\\s+\\w+\\s+)?INTO\\b").containsMatchIn(trimmed)
        ) return importCcSwitchSqlDetailed(trimmed)
        if (trimmed.isEmpty()) {
            return ImportResult(false, 0, 0, 0, "导入格式错误：JSON 内容为空")
        }
        val parsedRoot = runCatching { json.parseToJsonElement(trimmed) }.getOrElse {
            return ImportResult(false, 0, 0, 0, "导入格式错误，请检查 JSON 或 CC Switch SQL 备份是否完整")
        }
        if (!desktopMerge && (parsedRoot is JsonArray || (parsedRoot is JsonObject && "providers" in parsedRoot && "profiles" !in parsedRoot))) {
            val providers = if (parsedRoot is JsonObject) parsedRoot["providers"] else parsedRoot
            val entries = when (providers) {
                is JsonArray -> providers.map { "" to it }
                is JsonObject -> providers.entries.map { it.key to it.value }
                else -> emptyList()
            }
            val rows = entries.map { (id, value) ->
                if (value !is JsonObject) return ImportResult(false, 0, 0, 1, "供应商 JSON 列表包含无效记录")
                JSONObject(value.toString()).also { provider ->
                    if (!provider.has("id") && id.isNotBlank()) provider.put("id", id)
                    if (parsedRoot is JsonObject && !provider.has("app")) {
                        (parsedRoot["app"] ?: parsedRoot["appType"])?.let { app ->
                            if (app is kotlinx.serialization.json.JsonPrimitive) provider.put("app", app.contentOrNull)
                        }
                    }
                }
            }
            return importCcSwitchProviderRows(rows)
        }
        if (parsedRoot !is JsonObject) {
            return ImportResult(false, 0, 0, 0, "导入格式错误：顶层必须为 JSON 对象")
        }
        val profilesEl = parsedRoot["profiles"]
        if (profilesEl !is JsonArray || profilesEl.isEmpty()) {
            return ImportResult(false, 0, 0, 0, "导入格式错误：必须包含非空的 \"profiles\" 数组")
        }

        fun readRootSlot(key: String): String =
            runCatching { parsedRoot[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }.getOrDefault("")
        val importedActiveChat = readRootSlot("activeChatProfileId")
        val importedActiveAgent = readRootSlot("activeAgentProfileId")
        val importedActiveVision = readRootSlot("activeVisionProfileId")
        val importedActiveVoice = readRootSlot("activeVoiceProfileId")
        val importedActiveImage = readRootSlot("activeImageProfileId")
        val importedActiveVideo = readRootSlot("activeVideoProfileId")
        val importedActiveSlotIds = setOf(
            importedActiveChat,
            importedActiveAgent,
            importedActiveVision,
            importedActiveVoice,
            importedActiveImage,
            importedActiveVideo,
        ).filter { it.isNotEmpty() }.toSet()

        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized ImportResult(
                    ok = false,
                    importedCount = 0,
                    skippedCount = 0,
                    failedCount = 0,
                    message = "存储加载失败：请先重试加载或重置损坏存储后再导入",
                    abortedCount = 0,
                )
            }
            val cur = _state.value
            val existingById = cur.profiles.associateBy { it.id }
            val seenIds = HashSet<String>()
            val validatedRows = mutableListOf<ValidatedImportRow>()
            var skippedCount = 0
            var failedCount = 0
            var firstFailureReason = ""

            for (el in profilesEl) {
                if (el !is JsonObject) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "线路项不是 JSON 对象"
                    continue
                }
                val p = runCatching { json.decodeFromJsonElement<ProviderProfile>(el) }.getOrNull()
                if (p == null || p.baseUrl.isBlank() || (p.name.isBlank() && p.id.isBlank())) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "线路缺少有效地址或名称"
                    continue
                }
                val cleanId = p.id.trim()
                if (cleanId == SolTrialGatewayClient.TRIAL_PROFILE_ID) {
                    skippedCount++
                    continue
                }
                val defaultPreset = BUNDLED_DEFAULTS_BY_ID[cleanId]
                val hasExplicitFailoverPriority = el.containsKey("failoverPriority")
                if (defaultPreset != null &&
                    p.status == "unconfigured" &&
                    p.apiKey.isBlank() &&
                    cleanId !in importedActiveSlotIds &&
                    isUntouchedBundledImportRow(p, defaultPreset, hasExplicitFailoverPriority)
                ) {
                    skippedCount++
                    continue
                }
                if (cleanId.isNotEmpty() && !seenIds.add(cleanId)) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "线路标识重复：$cleanId"
                    continue
                }
                val normUrl = SolProviderGateway.normalizeGatewayBaseUrl(p.baseUrl)
                    .ifBlank { p.baseUrl.trim().trimEnd('/') }
                val httpUrl = normUrl.toHttpUrlOrNull()
                val isUnconfiguredBundledPlaceholder = defaultPreset != null &&
                    p.status == "unconfigured" &&
                    p.apiKey.isBlank() &&
                    normUrl == defaultPreset.baseUrl.trim().trimEnd('/')
                val alternatives = safeImportedEndpoints(normUrl, p.endpoints)
                if (httpUrl == null || httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty() ||
                    httpUrl.fragment != null || (httpUrl.scheme != "https" && !isLocalEndpoint(normUrl)) ||
                    (isPlaceholderEndpoint(normUrl) && !isUnconfiguredBundledPlaceholder) || alternatives == null
                ) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "接口或备用地址无效，远程地址需使用 HTTPS，且不能内嵌凭据"
                    continue
                }
                val keyCheck = runCatching { updatedKey(existingById[cleanId], normUrl, p.apiKey) }
                if (keyCheck.isFailure) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) {
                        firstFailureReason = keyCheck.exceptionOrNull()?.message ?: "服务地址已更改，请重新填写 API Key"
                    }
                    continue
                }
                val normProto = cardProtocol(cleanId, p.baseUrl, p.protocol, p.chatModel)
                validatedRows += ValidatedImportRow(
                    profile = p.copy(id = cleanId),
                    normUrl = normUrl,
                    normProto = normProto,
                    hasImageModel = el.containsKey("imageModel"),
                    hasVideoModel = el.containsKey("videoModel"),
                    hasAgentModel = el.containsKey("agentModel"),
                    hasVisionModel = el.containsKey("visionModel"),
                    hasVoiceModel = el.containsKey("voiceModel"),
                    hasSourceApp = el.containsKey("sourceApp"),
                    hasSourceProviderId = el.containsKey("sourceProviderId"),
                    hasNativeProviderJson = el.containsKey("nativeProviderJson"),
                    hasSourceCurrent = el.containsKey("isSourceCurrent"),
                    hasQueueSetting = el.containsKey("inFailoverQueue"),
                    hasAggregationSetting = !desktopMerge && el.containsKey("inAggregation"),
                    hasThinkingEffort = el.containsKey("thinkingEffort"),
                    hasEndpoints = el.containsKey("endpoints"),
                    normalizedEndpoints = alternatives,
                    hasFailoverPriority = hasExplicitFailoverPriority,
                )
            }

            if (failedCount > 0) {
                return@synchronized ImportResult(
                    ok = false,
                    importedCount = 0,
                    skippedCount = skippedCount,
                    failedCount = failedCount,
                    message = "导入校验失败：共 $failedCount 条无效线路（$firstFailureReason），已中止 ${validatedRows.size} 条有效线路，未写入任何变更",
                    abortedCount = validatedRows.size,
                )
            }
            if (validatedRows.isEmpty()) {
                return@synchronized ImportResult(
                    ok = false,
                    importedCount = 0,
                    skippedCount = skippedCount,
                    failedCount = 0,
                    message = if (skippedCount > 0) {
                        "导入内容中未包含有效的已配置模型线路（已跳过 $skippedCount 条内置或体验模板）"
                    } else {
                        "导入格式错误：\"profiles\" 数组中未包含有效的模型线路"
                    },
                    abortedCount = 0,
                )
            }

            var nextProfiles = cur.profiles
            val importedIds = LinkedHashSet<String>()
            for (row in validatedRows) {
                val p = row.profile
                val existing = if (p.id.isNotBlank()) nextProfiles.firstOrNull { it.id == p.id } else null
                val finalId = existing?.id
                    ?: p.id.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) }
                    ?: ("prof_" + UUID.randomUUID().toString().replace("-", "").take(8))
                importedIds.add(finalId)
                val resolvedBaseUrl = row.normUrl.ifBlank { existing?.baseUrl.orEmpty() }
                val finalKey = updatedKey(existing, resolvedBaseUrl, p.apiKey)
                val sameRoute = existing?.takeIf {
                    it.baseUrl == resolvedBaseUrl && it.apiKey == finalKey &&
                        SolProviderGateway.normalizeProtocol(it.protocol) == row.normProto
                }
                val preserveUnconfiguredBundledLocal = finalId in BUNDLED_LOCAL_TEMPLATE_IDS &&
                    p.status == "unconfigured" &&
                    finalKey.isBlank() &&
                    finalId !in importedActiveSlotIds &&
                    (existing == null || isBundledLocalTemplateUntouchedStatic(existing))
                val configured = !preserveUnconfiguredBundledLocal &&
                    (finalKey.isNotBlank() || isLocalEndpoint(resolvedBaseUrl)) &&
                    !isPlaceholderEndpoint(resolvedBaseUrl)
                val updated = ProviderProfile(
                    id = finalId,
                    name = p.name.trim().ifBlank { existing?.name ?: p.kind.uppercase() },
                    kind = p.kind.trim().ifBlank { existing?.kind ?: "custom" },
                    category = p.category.trim().ifBlank { existing?.category ?: "all" },
                    baseUrl = resolvedBaseUrl,
                    protocol = row.normProto,
                    apiKey = finalKey,
                    chatModel = SolProviderGateway.enforceDeepSeekV41Flash(
                        p.chatModel.trim().ifBlank { existing?.chatModel.orEmpty() },
                        resolvedBaseUrl,
                    ),
                    agentModel = if (row.hasAgentModel) p.agentModel.trim() else existing?.agentModel.orEmpty(),
                    visionModel = if (row.hasVisionModel) p.visionModel.trim() else existing?.visionModel.orEmpty(),
                    imageModel = if (row.hasImageModel) p.imageModel.trim() else existing?.imageModel.orEmpty(),
                    videoModel = if (row.hasVideoModel) p.videoModel.trim() else existing?.videoModel.orEmpty(),
                    voiceModel = if (row.hasVoiceModel) p.voiceModel.trim() else existing?.voiceModel.orEmpty(),
                    sourceApp = if (row.hasSourceApp) p.sourceApp.trim() else existing?.sourceApp.orEmpty(),
                    sourceProviderId = if (row.hasSourceProviderId) p.sourceProviderId.trim() else existing?.sourceProviderId.orEmpty(),
                    nativeProviderJson = if (row.hasNativeProviderJson) p.nativeProviderJson.trim() else sameRoute?.nativeProviderJson.orEmpty(),
                    isSourceCurrent = if (row.hasSourceCurrent) p.isSourceCurrent else existing?.isSourceCurrent ?: false,
                    inAggregation = if (row.hasAggregationSetting) p.inAggregation else existing?.inAggregation ?: true,
                    inFailoverQueue = if (row.hasQueueSetting) p.inFailoverQueue else existing?.inFailoverQueue ?: false,
                    endpoints = if (row.hasEndpoints) row.normalizedEndpoints else existing?.endpoints.orEmpty().filterNot { it == resolvedBaseUrl },
                    thinkingEffort = if (row.hasThinkingEffort) ai.sol.next.settings.normalizeModelThinkingLevel(p.thinkingEffort)
                        else existing?.thinkingEffort ?: "high",
                    modelMetadata = sameRoute?.modelMetadata.orEmpty(),
                    cachedModels = sameRoute?.cachedModels.orEmpty(),
                    portalUrl = p.portalUrl.trim().ifBlank { existing?.portalUrl.orEmpty() },
                    quotaLabel = sameRoute?.quotaLabel.orEmpty(),
                    lastTtftMs = sameRoute?.takeIf { it.status == "ok" }?.lastTtftMs,
                    status = when {
                        !configured -> "unconfigured"
                        sameRoute?.status == "degraded" -> "degraded"
                        else -> "ok"
                    },
                    builtInRelay = existing?.builtInRelay ?: (finalId == "relay_newapi" || finalId == "relay_sub2api"),
                    requestCount = existing?.requestCount ?: 0L,
                    failoverCount = existing?.failoverCount ?: 0L,
                    failoverPriority = if (row.hasFailoverPriority) {
                        p.failoverPriority
                    } else {
                        existing?.failoverPriority ?: (nextProfiles.size + 1)
                    },
                )
                nextProfiles = if (existing != null) {
                    nextProfiles.map { if (it.id == finalId) updated else it }
                } else {
                    nextProfiles + updated
                }
            }

            // Restore explicit valid routing references from the backup without auto-pinning blank specialist slots.
            val nextById = nextProfiles.associateBy { it.id }
            fun resolveRestoredSlot(incomingId: String, currentId: String): String {
                if (incomingId.isEmpty() || incomingId == SolTrialGatewayClient.TRIAL_PROFILE_ID) return currentId
                val target = nextById[incomingId] ?: return currentId
                if (incomingId !in importedIds && isUntouchedBundledPreset(target)) return currentId
                return incomingId
            }
            val keepChat = desktopMerge && cur.profiles.any {
                it.id == cur.activeChatProfileId && isProfileConfiguredInState(it, cur)
            }
            val nextActiveChat = if (keepChat) cur.activeChatProfileId
                else resolveRestoredSlot(importedActiveChat, cur.activeChatProfileId)
            val nextActiveAgent = resolveRestoredSlot(importedActiveAgent, cur.activeAgentProfileId)
            val nextActiveVision = resolveRestoredSlot(importedActiveVision, cur.activeVisionProfileId)
            val nextActiveVoice = resolveRestoredSlot(importedActiveVoice, cur.activeVoiceProfileId)
            val nextActiveImage = resolveRestoredSlot(importedActiveImage, cur.activeImageProfileId)
            val nextActiveVideo = resolveRestoredSlot(importedActiveVideo, cur.activeVideoProfileId)
            val restoredActiveChat = nextActiveChat.isNotEmpty() && nextActiveChat != cur.activeChatProfileId

            // Only recover routing preferences on a fresh mobile restore. Importing a
            // desktop provider list must never opt an existing direct-only setup into failover.
            val restoreMode = if (!desktopMerge && cur.profiles.none { isProfileConfiguredInState(it, cur) }) {
                if (readRootSlot("failoverEnabled") == "false") "direct"
                else readRootSlot("routingMode").takeIf { it in setOf("direct", "failover", "aggregation") }
            } else null
            val candidate = autoBindSingleModelSlots(
                cur.copy(
                    profiles = nextProfiles,
                    routingMode = restoreMode ?: cur.routingMode,
                    failoverEnabled = restoreMode?.let { it == "failover" } ?: cur.failoverEnabled,
                    activeChatProfileId = nextActiveChat,
                    activeAgentProfileId = nextActiveAgent,
                    activeVisionProfileId = nextActiveVision,
                    activeVoiceProfileId = nextActiveVoice,
                    activeImageProfileId = nextActiveImage,
                    activeVideoProfileId = nextActiveVideo,
                ),
            )
            pendingPersistState.set(null)
            if (!writeSnapshotNow(candidate)) {
                return@synchronized ImportResult(
                    ok = false,
                    importedCount = 0,
                    skippedCount = skippedCount,
                    failedCount = 0,
                    message = "导入保存失败：${_lastPersistError.value ?: "磁盘写入失败"}",
                    abortedCount = validatedRows.size,
                )
            }
            _state.value = candidate
            syncSettingsForActiveChat(
                state = candidate,
                forceSync = restoredActiveChat || candidate.activeChatProfileId in importedIds,
            )
            val msg = if (skippedCount > 0) {
                "✓ 已导入 ${validatedRows.size} 个模型线路配置（已跳过 $skippedCount 条内置/体验模板）"
            } else {
                "✓ 已导入 ${validatedRows.size} 个模型线路配置"
            }
            ImportResult(
                ok = true,
                importedCount = validatedRows.size,
                skippedCount = skippedCount,
                failedCount = 0,
                message = msg,
                abortedCount = 0,
            )
        }
    }

    fun importProfilesJson(rawJson: String): Pair<Boolean, String> {
        val result = importProfilesJsonDetailed(rawJson)
        return result.ok to result.message
    }

    fun toPublicView(): PublicStateView {
        val st = _state.value
        val singleAuto = singleAutoUniversalProfile(st) { isProfileConfiguredInState(it, st) }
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
                    protocol = publicProtocol(p.protocol),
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
                    agentModel = p.agentModel,
                    visionModel = p.visionModel,
                    voiceModel = p.voiceModel,
                    isActiveAgent = p.id == st.activeAgentProfileId,
                    isActiveVision = p.id == st.activeVisionProfileId,
                    isActiveVoice = p.id == st.activeVoiceProfileId,
                    thinkingEffort = p.thinkingEffort,
                    sourceApp = p.sourceApp,
                    sourceProviderId = p.sourceProviderId,
                    nativeProviderJson = portableProviderJson(p),
                    endpoints = p.endpoints,
                    isSourceCurrent = p.isSourceCurrent,
                    inFailoverQueue = p.inFailoverQueue,
                    inAggregation = p.inAggregation,
                )
            },
            activeAgentProfileId = st.activeAgentProfileId,
            activeVisionProfileId = st.activeVisionProfileId,
            activeVoiceProfileId = st.activeVoiceProfileId,
            singleAutoProfileId = singleAuto?.id.orEmpty(),
        )
    }

    fun snapshotJson(): String = json.encodeToString(toPublicView())

    private fun probeRelayQuota(baseUrl: String, apiKey: String): String {
        val probe = SolProviderGateway.probeGatewayBalance(baseUrl = baseUrl, apiKey = apiKey)
        return if (probe.available) probe.summary else ""
    }

    private fun syncActiveChatToSettings(p: ProviderProfile, activate: Boolean = false): Boolean {
        if (!isProfileConfigured(p) || p.chatModel.isBlank()) return false
        val modelId = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
            p.chatModel.trim(),
            p.baseUrl,
        )
        val synced = settings.saveCustomModelConfigAtomic(
            baseUrl = p.baseUrl,
            modelId = modelId,
            apiKey = p.apiKey,
            protocol = p.protocol,
            explicitActiveProfileId = SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID,
            activateNow = activate,
        )
        if (!synced) _lastPersistError.value = "配置已保存，但无法更新当前对话。请解锁设备后重试。"
        return synced
    }

    private fun syncSettingsForActiveChat(state: CcSwitchState, forceSync: Boolean = false) {
        if (isBuiltInCharityActive()) return
        val activeChat = state.profiles
            .firstOrNull { it.id == state.activeChatProfileId && isProfileConfiguredInState(it, state) }
            ?.let { projectProfileForModule(it, "chat") }
            ?: singleAutoUniversalProfile(state) { isProfileConfiguredInState(it, state) }
                ?.let { projectProfileForModule(it, "chat") }
            ?: return
        val solo = singleAutoUniversalProfile(state) { isProfileConfiguredInState(it, state) }
        val settingsUsesCcSwitch = settings.activeModelProfileId.value == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID
        if (forceSync || solo != null || settingsUsesCcSwitch) {
            syncActiveChatToSettings(activeChat)
        }
    }

    private fun mutateSync(transform: (CcSwitchState) -> CcSwitchState): Boolean {
        synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return false
            }
            val cur = _state.value
            val next = transform(cur)
            if (next == cur) {
                _lastPersistError.value = null
                return true
            }
            pendingPersistState.set(null)
            if (!writeSnapshotNow(next)) {
                return false
            }
            _state.value = next
            return true
        }
    }

    private fun mutateAsync(transform: (CcSwitchState) -> CcSwitchState) {
        synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return
            }
            val cur = _state.value
            val next = transform(cur)
            if (next == cur) return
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
            _lastPersistError.value = null
            _state.value = reloaded
            true
        } else {
            false
        }
    }

    /**
     * Safely resets a corrupted encrypted store ONLY while still in [loadFailed] state (and
     * matching [expectedGeneration] when provided), copying the original file to a timestamped
     * `.corrupt.<ts>.bak` recovery backup before replacing it with a freshly persisted default state.
     */
    fun resetCorruptedStorageChecked(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (!loadFailed) return@synchronized false
        if (expectedGeneration != null && expectedGeneration != loadGen) return@synchronized false
        if (storeFile.exists()) {
            val backupFile = File(storeFile.parentFile, "${storeFile.name}.corrupt.${backupTimestampProvider()}.bak")
            val backupOk = runCatching {
                if (!storeFile.isFile || backupFile.isDirectory) return@runCatching false
                val expectedLength = storeFile.length()
                Files.copy(storeFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                val verified = backupFile.isFile && backupFile.length() == expectedLength
                if (!verified && backupFile.isFile) {
                    runCatching { backupFile.delete() }
                }
                verified
            }.getOrDefault(false)
            if (!backupOk) {
                _lastPersistError.value = BACKUP_BEFORE_RESET_FAILED_ERROR
                logWarn("CC-Switch corrupted storage reset aborted: failed to back up original file")
                return@synchronized false
            }
        }
        pendingPersistState.set(null)
        val freshProfiles = if (BuildConfig.SOL_CODEX_MOBILE) {
            defaultProfiles().map { mobileTemplate(it) }
        } else {
            defaultProfiles()
        }
        val freshState = CcSwitchState(
            activeChatProfileId = "",
            activeAgentProfileId = "",
            activeVisionProfileId = "",
            activeVoiceProfileId = "",
            activeImageProfileId = "",
            activeVideoProfileId = "",
            profiles = freshProfiles,
            schemaVersion = CURRENT_SCHEMA_VERSION,
        )
        if (!writeSnapshotNow(freshState, allowDuringReset = true)) {
            return@synchronized false
        }
        loadFailed = false
        loadGen++
        _storageLoadGeneration.value = loadGen
        _lastPersistError.value = null
        _state.value = freshState
        true
    }

    /** Explicitly clears a corrupted encrypted store file after user confirmation so writes can resume. */
    fun resetCorruptedStorage() {
        resetCorruptedStorageChecked(expectedGeneration = null)
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w("SolCcSwitchStore", msg) }
    }

    internal fun flushPendingPersistForTest() {
        runCatching { persistExecutor.submit {}.get(5, TimeUnit.SECONDS) }
    }

    /** Synchronously persists [snapshot] atomically to disk, updating [lastPersistError]. */
    fun persistNow(snapshot: CcSwitchState = _state.value): Boolean = synchronized(lock) {
        pendingPersistState.set(null)
        writeSnapshotNow(snapshot)
    }

    private fun writeSnapshotNow(
        snapshot: CcSwitchState,
        allowDuringReset: Boolean = false,
    ): Boolean = synchronized(persistWriteLock) {
        if (!allowDuringReset && loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            logWarn("Skipping CC-Switch disk write because encrypted store failed to load (fail-closed)")
            return@synchronized false
        }
        runCatching {
            val encoded = json.encodeToString(snapshot)
            val enc = cipher.encryptStringToBase64(encoded)
            if (enc.isBlank()) {
                throw IllegalStateException("Blank KeyStore ciphertext")
            }
            SolLocalCipher.writeBytesAtomically(storeFile, enc.toByteArray(Charsets.UTF_8))
            _lastPersistError.value = null
            true
        }.getOrElse { err ->
            val msg = err.message?.ifBlank { err.javaClass.simpleName } ?: "CC-Switch persistence failed"
            _lastPersistError.value = msg
            logWarn("CC-Switch persistence failed: $msg")
            false
        }
    }

    private fun persistLocked(st: CcSwitchState) {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            logWarn("Skipping CC-Switch disk write because encrypted store failed to load (fail-closed)")
            return
        }
        pendingPersistState.set(st)
        runCatching {
            persistExecutor.execute {
                synchronized(persistWriteLock) {
                    if (loadFailed) return@synchronized
                    val latest = pendingPersistState.getAndSet(null) ?: return@synchronized
                    writeSnapshotNow(latest)
                }
            }
        }.onFailure { err ->
            val msg = err.message?.ifBlank { err.javaClass.simpleName } ?: "Failed to schedule CC-Switch persistence"
            _lastPersistError.value = msg
            logWarn("Failed to schedule CC-Switch persistence: $msg")
        }
    }

    private fun loadInitial(): CcSwitchState {
        loadGen++
        _storageLoadGeneration.value = loadGen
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
                logWarn("CC-Switch encrypted store decryption failed (fail-closed): ${err.message}")
                null
            }
        }

        val migratedLoaded = loaded?.let { migrateLegacyDefaultSpecialistPins(it) }?.let {
            when {
                it.routingMode == "aggregation" -> it.copy(failoverEnabled = false)
                !it.failoverEnabled || it.routingMode != "failover" -> it.copy(failoverEnabled = false, routingMode = "direct")
                else -> it
            }
        }
        val base = migratedLoaded ?: CcSwitchState(
            activeChatProfileId = "",
            activeAgentProfileId = "",
            activeVoiceProfileId = "",
            activeImageProfileId = "",
            activeVideoProfileId = "",
            activeVisionProfileId = "",
            schemaVersion = CURRENT_SCHEMA_VERSION,
        )
        // Ensure built-in New API, Sub2API relays AND Local Model API presets always exist across upgrades
        val existingIds = base.profiles.map { it.id }.toSet()
        val missingRelays = defaultProfiles().filter { it.builtInRelay && it.id !in existingIds }
        val missingVolcPlans = defaultProfiles().filter {
            (it.id == "preset_volc_coding_plan" || it.id == "preset_volc_agent_plan") && it.id !in existingIds
        }
        val missingLocals = defaultProfiles().filter { it.id.startsWith("local_") && it.id !in existingIds }
        // Migrate only the in-memory routing hint. Keep every saved ID, slot, key and
        // model catalog intact, including multiple accounts on a single gateway.
        val restored = base.profiles.map { profile ->
            if (profile.id == SolTrialGatewayClient.TRIAL_PROFILE_ID ||
                profile == BUNDLED_DEFAULTS_BY_ID[profile.id] || isUntouchedBundledPreset(profile, base)) profile
            else profile.withChatModel(profile.chatModel)
        }
        var profiles = missingRelays + restored + missingVolcPlans + missingLocals

        // Hydrate any existing custom key from SolSettingsStore if no committed ccSwitch profile exists yet.
        val savedKey = settings.customApiKey.value
        val savedUrl = settings.customApiBaseUrl.value
        val savedModel = settings.customModelId.value
        val activeSettingsId = settings.activeModelProfileId.value
        val settingsIsCcSwitchMirror = activeSettingsId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID
        val hasCommittedCcSwitchChat = loaded != null &&
            base.activeChatProfileId.isNotBlank() &&
            profiles.any { it.id == base.activeChatProfileId && isProfileConfiguredInState(it, base) }

        if (BuildConfig.SOL_CODEX_MOBILE && !loadFailed) {
            val selected = setOf(base.activeImageProfileId, base.activeVideoProfileId)
            profiles = profiles.map { if (it.id in selected) it else mobileTemplate(it) }
            val legacy = settings.customModelProfiles.value
            val named = legacy.firstOrNull { it.id == activeSettingsId }
            val imports = legacy.toMutableList()
            if (named == null &&
                !settingsIsCcSwitchMirror &&
                !hasCommittedCcSwitchChat &&
                savedUrl.isNotBlank() &&
                (savedKey.isNotBlank() || isLocalEndpoint(savedUrl)) &&
                !isPlaceholderEndpoint(savedUrl) && !savedUrl.contains("/v2/trial/") &&
                profiles.none { it.baseUrl == savedUrl && it.apiKey == savedKey &&
                    (it.chatModel == savedModel || (it.id == base.activeChatProfileId && primaryModelId(it) == savedModel)) }) {
                imports += SolSettingsStore.CustomModelProfile("legacy", savedModel, savedUrl, savedModel, savedKey,
                    protocol = settings.customApiProtocol.value)
            }
            val mergeActiveId = when {
                named != null && !hasCommittedCcSwitchChat -> named.id
                settingsIsCcSwitchMirror || hasCommittedCcSwitchChat -> ""
                else -> "legacy"
            }
            val mergedRaw = mergeMobileProfiles(base.copy(profiles = profiles), imports, mergeActiveId)
            return autoBindSingleModelSlots(mergedRaw) { isProfileConfiguredInState(it, mergedRaw) }
        }
        if (!loadFailed &&
            !settingsIsCcSwitchMirror &&
            !hasCommittedCcSwitchChat &&
            savedKey.isNotBlank() &&
            profiles.none { it.apiKey.isNotBlank() }
        ) {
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
            return autoBindSingleModelSlots(
                base.copy(
                    activeChatProfileId = imported.id,
                    profiles = profiles,
                ),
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
        private fun cardProtocol(id: String, url: String, hint: String, model: String): String =
            if (id == SolTrialGatewayClient.TRIAL_PROFILE_ID) SolProviderGateway.normalizeProtocol(hint)
            else SolProviderGateway.automaticProtocol(url, hint, model)

        private fun ProviderProfile.withChatModel(model: String): ProviderProfile {
            val mode = cardProtocol(id, baseUrl, protocol, model)
            return if (model == chatModel && mode == protocol) this else copy(chatModel = model, protocol = mode)
        }

        // Pasted-path preferences are local implementation details. External consumers
        // understand the ordinary API format names.
        private fun publicProtocol(mode: String): String = when (val value = SolProviderGateway.normalizeProtocol(mode)) {
            SolProviderGateway.PROTO_AUTO_CHAT -> SolProviderGateway.PROTO_OPENAI
            SolProviderGateway.PROTO_AUTO_RESPONSES -> SolProviderGateway.PROTO_OPENAI_RESPONSES
            else -> value
        }

        /** A finished request may belong to a previous address or account on the same card. */
        internal fun applyCatalogResult(
            current: ProviderProfile, tested: ProviderProfile, ok: Boolean,
            models: List<String>, latencyMs: Long, quota: String,
            modelMetadata: List<SolProviderGateway.ModelMetadata>? = null,
            catalogReceived: Boolean = ok,
        ): ProviderProfile? {
            if (current.id != tested.id || current.baseUrl != tested.baseUrl ||
                current.apiKey != tested.apiKey || current.protocol != tested.protocol) return null
            if (!ok && isBundledLocalTemplateUntouchedStatic(current)) return current
            val selected = if (ok && current.chatModel.isBlank() && tested.chatModel.isBlank())
                current.withChatModel(catalogChatDefault(current.baseUrl, models, modelMetadata)) else current
            return selected.copy(
                lastTtftMs = latencyMs.takeIf { ok },
                quotaLabel = quota.takeIf { ok }.orEmpty(),
                status = when {
                    ok -> "ok"
                    current.apiKey.isBlank() && !isLocalEndpoint(current.baseUrl) -> "unconfigured"
                    else -> "degraded"
                },
            ).withCatalog(models.takeIf { catalogReceived }, modelMetadata)
        }

        // Google lists embedding, live, TTS and generation models together. Do not put
        // a specialist into an empty chat slot or hide it from the other pickers.
        private fun catalogChatDefault(
            baseUrl: String, models: List<String>, metadata: List<SolProviderGateway.ModelMetadata>?,
        ): String {
            if (!AiStudioInference.isStudio(baseUrl)) {
                return CustomSetup.rankCatalog(baseUrl, models, metadata.orEmpty()).firstOrNull().orEmpty()
            }
            val facts = metadata.orEmpty().associateBy { SolProviderGateway.catalogId(it.id, baseUrl) }
            val candidates = models.asSequence().map { SolProviderGateway.catalogId(it, baseUrl) }
                .filter { id ->
                    val info = facts[id]
                    (id.startsWith("gemini-") || id.startsWith("gemma-")) &&
                        !SolWebModelCatalog.isNonReasoningUtilityModel(id) &&
                        !id.contains("-live") && !id.contains("-robotics") &&
                        info?.supportsGenerateContent != false &&
                        info?.outputModalities?.let { it.isEmpty() || "text" in it } != false
                }.toList()
            return candidates.firstOrNull { facts[it]?.supportsGenerateContent == true }
                ?: candidates.firstOrNull().orEmpty()
        }

        /** Pin returned selections in slot order. No refresh means keep the last good snapshot. */
        private fun ProviderProfile.withCatalog(
            models: List<String>?, metadata: List<SolProviderGateway.ModelMetadata>?,
        ): ProviderProfile {
            if (models == null) return this
            val returned = SolProviderGateway.filterAllowedModels(models, baseUrl)
                .map { SolProviderGateway.catalogId(it, baseUrl) }
                .filterTo(linkedSetOf()) { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
            val selected = listOf(chatModel, agentModel, visionModel, voiceModel, imageModel, videoModel)
                .map { SolProviderGateway.catalogId(it, baseUrl) }.filter { it in returned }
            val bounded = (selected.asSequence() + returned.asSequence()).distinct().take(80).toList()
            val facts = metadata.orEmpty().associateBy { SolProviderGateway.catalogId(it.id, baseUrl) }
                .mapValues { (id, fact) -> if (id == fact.id) fact else fact.copy(id = id) }
            return copy(cachedModels = bounded, modelMetadata = bounded.mapNotNull(facts::get))
        }

        private fun isBundledLocalTemplateUntouchedStatic(p: ProviderProfile): Boolean =
            p.id in BUNDLED_LOCAL_TEMPLATE_IDS &&
                p.apiKey.isBlank() &&
                p.status == "unconfigured" &&
                p.lastTtftMs == null &&
                p.cachedModels.isEmpty() &&
                p.requestCount == 0L

        internal fun visibleInChatPicker(p: ProviderProfile, state: CcSwitchState): Boolean =
            state.routingMode != "aggregation" || p.id == state.activeChatProfileId ||
                (p.inAggregation && !ai.sol.next.bridge.OfficialCodex.apiEndpoint(p.baseUrl))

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

        private fun configuredModelProfiles(
            state: CcSwitchState,
            isConfigured: (ProviderProfile) -> Boolean,
        ) = state.profiles.filter {
            it.id.isNotBlank() && it.id != SolTrialGatewayClient.TRIAL_PROFILE_ID &&
                isConfigured(it) && primaryModelId(it).isNotBlank()
        }

        internal fun singleAutoUniversalProfile(
            state: CcSwitchState,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): ProviderProfile? = configuredModelProfiles(state, isConfigured).singleOrNull()

        /** Project the voice route just like the other tasks. Never persist this projection. */
        internal fun conversationVoiceProfile(state: CcSwitchState): ProviderProfile? =
            resolveExplicitOrSingleAutoModule(state, "voice")

        internal fun afterRemoval(state: CcSwitchState, id: String, chatFallback: String = ""): CcSwitchState {
            val remaining = state.copy(
                profiles = state.profiles.filterNot { it.id == id },
                activeChatProfileId = if (state.activeChatProfileId == id) chatFallback else state.activeChatProfileId,
                // Specialist slots pointing to the deleted profile MUST clear to "" (never chatFallback),
                // so >= 2 remaining profiles preserve blank specialists and returning to 1 resumes sharing.
                activeAgentProfileId = state.activeAgentProfileId.takeUnless { it == id }.orEmpty(),
                activeVisionProfileId = state.activeVisionProfileId.takeUnless { it == id }.orEmpty(),
                activeVoiceProfileId = state.activeVoiceProfileId.takeUnless { it == id }.orEmpty(),
                activeImageProfileId = state.activeImageProfileId.takeUnless { it == id }.orEmpty(),
                activeVideoProfileId = state.activeVideoProfileId.takeUnless { it == id }.orEmpty(),
            )
            return autoBindSingleModelSlots(remaining)
        }

        internal fun activeProfileIdForSpecialist(state: CcSwitchState, module: String): String =
            when (module.trim().lowercase(Locale.ROOT)) {
                "agent" -> state.activeAgentProfileId
                "vision" -> state.activeVisionProfileId
                "voice" -> state.activeVoiceProfileId
                "image" -> state.activeImageProfileId
                "video" -> state.activeVideoProfileId
                else -> ""
            }

        internal fun clearModuleSlotInState(
            state: CcSwitchState,
            module: String,
            expectedPrevId: String? = null,
        ): CcSwitchState {
            val mod = module.trim().lowercase(Locale.ROOT)
            if (mod !in SPECIALIST_MODULES) return state
            val prevId = activeProfileIdForSpecialist(state, mod)
            if (prevId.isBlank()) return state
            if (expectedPrevId != null && prevId != expectedPrevId) return state
            val updatedProfiles = state.profiles.map { p ->
                if (p.id != prevId) {
                    p
                } else {
                    val cleared = when (mod) {
                        "agent" -> p.copy(agentModel = "")
                        "vision" -> p.copy(visionModel = "")
                        "voice" -> p.copy(voiceModel = "")
                        "image" -> p.copy(imageModel = "")
                        "video" -> p.copy(videoModel = "")
                        else -> p
                    }
                    // Keep the sole model ID intact if this specialist field is the only model on the profile.
                    if (primaryModelId(cleared).isNotBlank()) cleared else p
                }
            }
            val clearedState = when (mod) {
                "agent" -> state.copy(profiles = updatedProfiles, activeAgentProfileId = "")
                "vision" -> state.copy(profiles = updatedProfiles, activeVisionProfileId = "")
                "voice" -> state.copy(profiles = updatedProfiles, activeVoiceProfileId = "")
                "image" -> state.copy(profiles = updatedProfiles, activeImageProfileId = "")
                "video" -> state.copy(profiles = updatedProfiles, activeVideoProfileId = "")
                else -> state
            }
            return autoBindSingleModelSlots(clearedState)
        }

        internal fun resolveActiveModuleInState(
            state: CcSwitchState,
            module: String,
            mobileEdition: Boolean,
            charityActive: Boolean = false,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): ProviderProfile? {
            val mod = module.trim().lowercase(Locale.ROOT)
            if (charityActive && mod != "image" && mod != "video") return null
            val explicitOrSingle = resolveExplicitOrSingleAutoModule(state, mod, isConfigured)
            if (mobileEdition) {
                return when (mod) {
                    "chat" -> explicitOrSingle?.takeIf { it.chatModel.isNotBlank() }
                    "image", "video", "voice" -> explicitOrSingle
                    "agent", "vision" -> explicitOrSingle
                        ?: resolveExplicitOrSingleAutoModule(state, "chat", isConfigured)?.takeIf { it.chatModel.isNotBlank() }
                    else -> explicitOrSingle?.takeIf { it.chatModel.isNotBlank() }
                }
            }
            if (explicitOrSingle != null) return explicitOrSingle
            val chatFallback = resolveExplicitOrSingleAutoModule(state, "chat", isConfigured)
                ?: state.profiles
                    .filter(isConfigured)
                    .sortedBy { it.failoverPriority }
                    .firstOrNull()
                    ?.let { projectProfileForModule(it, "chat") }
            return when (mod) {
                "chat" -> chatFallback
                "image" -> state.profiles.firstOrNull { (it.imageModel.isNotBlank() || it.builtInRelay) && isConfigured(it) }
                    ?: if (charityActive) null else chatFallback
                "video" -> state.profiles.firstOrNull { (it.videoModel.isNotBlank() || it.builtInRelay) && isConfigured(it) }
                    ?: if (charityActive) null else chatFallback
                "vision" -> state.profiles.firstOrNull { it.visionModel.isNotBlank() && isConfigured(it) }
                    ?: chatFallback
                "voice" -> state.profiles.firstOrNull { it.voiceModel.isNotBlank() && isConfigured(it) }
                    ?: chatFallback
                "agent" -> chatFallback
                else -> chatFallback
            }
        }

        internal fun moveFailoverPriorityInState(
            state: CcSwitchState,
            profileId: String,
            delta: Int,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): CcSwitchState {
            if (delta == 0 || state.profiles.none { it.id == profileId }) return state
            val indexed = state.profiles.withIndex().sortedWith(
                compareBy<IndexedValue<ProviderProfile>>({ it.value.failoverPriority }, { it.index }),
            )
            val targetProfile = state.profiles.first { it.id == profileId }
            val orderedIds: List<String> = if (isConfigured(targetProfile)) {
                val configured = indexed.map { it.value }.filter(isConfigured).toMutableList()
                val unconfigured = indexed.map { it.value }.filterNot(isConfigured)
                val idx = configured.indexOfFirst { it.id == profileId }
                if (idx < 0) return state
                val targetIdx = (idx + delta).coerceIn(0, configured.lastIndex)
                if (targetIdx == idx) return state
                val moved = configured.removeAt(idx)
                configured.add(targetIdx, moved)
                (configured + unconfigured).map { it.id }
            } else {
                val all = indexed.map { it.value }.toMutableList()
                val idx = all.indexOfFirst { it.id == profileId }
                if (idx < 0) return state
                val targetIdx = (idx + delta).coerceIn(0, all.lastIndex)
                if (targetIdx == idx) return state
                val moved = all.removeAt(idx)
                all.add(targetIdx, moved)
                all.map { it.id }
            }
            return reorderFailoverPrioritiesInState(state, orderedIds)
        }

        internal fun reorderFailoverPrioritiesInState(
            state: CcSwitchState,
            orderedIds: List<String>,
        ): CcSwitchState {
            if (orderedIds.isEmpty() || state.profiles.isEmpty()) return state
            val existingById = state.profiles.associateBy { it.id }
            val explicitOrder = LinkedHashSet<String>()
            orderedIds.forEach { id ->
                if (id in existingById) explicitOrder.add(id)
            }
            if (explicitOrder.isEmpty()) return state
            val remainingOrder = state.profiles.withIndex()
                .filter { it.value.id !in explicitOrder }
                .sortedWith(compareBy<IndexedValue<ProviderProfile>>({ it.value.failoverPriority }, { it.index }))
                .map { it.value.id }
            val finalOrder = explicitOrder.toList() + remainingOrder
            val priorityById = finalOrder.withIndex().associate { (idx, id) -> id to (idx + 1) }
            val updatedProfiles = state.profiles.map { p ->
                val newPriority = priorityById[p.id] ?: p.failoverPriority
                if (newPriority == p.failoverPriority) p else p.copy(failoverPriority = newPriority)
            }
            return if (updatedProfiles == state.profiles) state else state.copy(profiles = updatedProfiles)
        }

        internal fun resetHealthAndCircuitBreakerInState(
            state: CcSwitchState,
            profileId: String? = null,
            isConfigured: (ProviderProfile) -> Boolean = { isProfileConfiguredInState(it, state) },
        ): Pair<CcSwitchState, Int> {
            var count = 0
            val updated = state.profiles.map { p ->
                if (profileId != null && p.id != profileId) {
                    p
                } else {
                    count++
                    val targetStatus = if (isConfigured(p)) "ok" else "unconfigured"
                    p.copy(status = targetStatus, failoverCount = 0L)
                }
            }
            return state.copy(profiles = updated) to count
        }

        internal fun safeImportedEndpoints(primary: String, candidates: List<String>): List<String>? {
            val main = SolProviderGateway.normalizeGatewayBaseUrl(primary).toHttpUrlOrNull()
            val urls = linkedSetOf<String>()
            for (raw in candidates) {
                val value = raw.trim()
                if (value.isEmpty()) continue
                if (value.length > 4096 || value.any { it.isWhitespace() || it.isISOControl() } ||
                    ',' in value || '#' in value || '?' in value || '\\' in value ||
                    ("://" in value && !value.startsWith("https://", true) && !value.startsWith("http://", true))
                ) return null
                val url = SolProviderGateway.normalizeGatewayBaseUrl(value).toHttpUrlOrNull() ?: return null
                val normalized = url.toString().trimEnd('/')
                if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
                    url.query != null || isPlaceholderEndpoint(normalized) ||
                    (!url.isHttps && !isLocalEndpoint(normalized))
                ) return null
                if (url != main) urls.add(normalized)
            }
            return urls.toList()
        }

        private fun nativeQueueSetting(raw: String): Boolean? {
            if (raw.isBlank()) return null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            return when (val setting = obj.opt("inFailoverQueue") ?: obj.opt("in_failover_queue")) {
                is Boolean -> setting
                is Number -> setting.toInt() != 0
                else -> null
            }
        }

        // Never serialize arbitrary desktop headers, scripts, env, auth or TOML into a shared record.
        // Rebuild the portable fields from the saved card so an edited route cannot revive stale values.
        private fun portableProviderJson(p: ProviderProfile): String {
            if (p.nativeProviderJson.isBlank() && p.sourceApp.isBlank() && !p.inFailoverQueue) return ""
            val config = JSONObject().put("baseUrl", p.baseUrl).put("model", p.chatModel)
                .put("agentModel", p.agentModel).put("visionModel", p.visionModel)
                .put("voiceModel", p.voiceModel).put("imageModel", p.imageModel).put("videoModel", p.videoModel)
            val extra = JSONObject()
            for (url in p.endpoints) extra.put(url, JSONObject().put("url", url))
            return JSONObject().put("id", p.sourceProviderId).put("app", p.sourceApp).put("name", p.name)
                .put("settingsConfig", config).put("isCurrent", p.isSourceCurrent)
                .put("inFailoverQueue", p.inFailoverQueue)
                .put("meta", JSONObject().put("apiFormat", publicProtocol(p.protocol)).put("custom_endpoints", extra)).toString()
        }

        internal fun buildDeepLink(profile: ProviderProfile, includeKey: Boolean = false): String? {
            if (profile.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) return null
            val endpoint = profile.baseUrl.trim()
            if (endpoint.isBlank()) return null
            fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
            val params = mutableListOf<String>()
            params += "resource=provider"
            val proto = publicProtocol(profile.protocol)
            val app = profile.sourceApp.ifBlank {
                when (proto) {
                    SolProviderGateway.PROTO_ANTHROPIC -> "claude"
                    SolProviderGateway.PROTO_GEMINI -> "gemini"
                    else -> "codex"
                }
            }
            params += "app=${enc(app)}"
            params += "name=${enc(profile.name.trim())}"
            val alternatives = safeImportedEndpoints(endpoint, profile.endpoints) ?: return null
            params += "endpoint=" + enc((listOf(endpoint) + alternatives).joinToString(","))
            if (profile.isSourceCurrent) params += "isCurrent=true"
            val model = primaryModelId(profile)
            if (model.isNotEmpty()) params += "model=${enc(model)}"
            val apiFormat = when (proto) {
                SolProviderGateway.PROTO_OPENAI -> "openai_chat"
                SolProviderGateway.PROTO_OPENAI_RESPONSES -> "openai_responses"
                SolProviderGateway.PROTO_GEMINI -> "gemini_native"
                else -> proto
            }
            params += "apiFormat=${enc(apiFormat)}&protocol=${enc(proto)}"
            val optionalModels = listOf(
                "agentModel" to profile.agentModel,
                "visionModel" to profile.visionModel,
                "voiceModel" to profile.voiceModel,
                "imageModel" to profile.imageModel,
                "videoModel" to profile.videoModel,
            )
            optionalModels.forEach { (key, value) ->
                if (value.isNotBlank()) params += "${key}=${enc(value.trim())}"
            }
            if (profile.sourceProviderId.isNotBlank()) params += "sourceId=${enc(profile.sourceProviderId)}"
            if (includeKey && profile.apiKey.isNotBlank()) params += "apiKey=${enc(profile.apiKey.trim())}"
            val safeNative = portableProviderJson(profile)
            if (safeNative.isNotEmpty()) {
                val packedMobile = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(safeNative.toByteArray(Charsets.UTF_8))
                params += "mobileConfig=${enc(packedMobile)}"
            }
            return "ccswitch://v1/import?${params.joinToString("&")}"
        }

        private val SPECIALIST_MODULES = setOf("agent", "vision", "voice", "image", "video")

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
            val configured = configuredModelProfiles(state, isConfigured)
            val single = configured.singleOrNull()
            val explicit = if (explicitId.isBlank()) null else state.profiles.firstOrNull {
                it.id == explicitId && isConfigured(it)
            }
            if (explicit != null) {
                return if (single?.id == explicit.id) projectProfileForModule(explicit, mod) else explicit
            }
            if (single != null) return projectProfileForModule(single, mod)
            return SolModuleMatcher.best(configured, mod, state.activeChatProfileId)
        }

        /** Keep automatic specialist choices transient, including across add, edit, removal and import. */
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
                val protocol = if (p.authMode == "subscription_oauth") SolProviderGateway.normalizeProtocol(p.protocol)
                    else cardProtocol(id, p.baseUrl, p.protocol, p.modelId)
                // An imported ID alone does not establish ownership of a legacy key.
                val existingIndex = cards.indexOfFirst { it.id == id && it.baseUrl == p.baseUrl && it.apiKey == p.apiKey }
                val card = if (existingIndex >= 0) {
                    val existing = cards[existingIndex]
                    val sameRoute = existing.chatModel == p.modelId
                    existing.copy(
                        protocol = if (sameRoute && (existing.protocol == SolProviderGateway.PROTO_AUTO ||
                            p.authMode == "subscription_oauth")) protocol else existing.protocol,
                        thinkingEffort = if (p.id == activeId) {
                            ai.sol.next.settings.normalizeModelThinkingLevel(p.effort)
                        } else existing.thinkingEffort,
                        modelMetadata = if (sameRoute && existing.modelMetadata.isEmpty()) {
                            p.modelMetadata
                        } else existing.modelMetadata,
                    ).also { cards[existingIndex] = it }
                } else cards.firstOrNull {
                    it.baseUrl == p.baseUrl && it.apiKey == p.apiKey && it.chatModel == p.modelId &&
                        it.category in setOf("all", "chat")
                } ?: ProviderProfile(
                    id = if (cards.none { it.id == id }) id else generateSequence(1) { it + 1 }
                        .map { "legacy_${p.id}_$it" }.first { candidate -> cards.none { it.id == candidate } },
                    name = p.displayName.ifBlank { p.modelId }, kind = "custom", category = "chat",
                    baseUrl = p.baseUrl, protocol = protocol, apiKey = p.apiKey, chatModel = p.modelId,
                    thinkingEffort = ai.sol.next.settings.normalizeModelThinkingLevel(p.effort),
                    cachedModels = p.cachedModels, modelMetadata = p.modelMetadata,
                    status = if (p.apiKey.isNotBlank() || isLocalEndpoint(p.baseUrl)) "ok" else "unconfigured",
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

        internal const val LEGACY_SCHEMA_VERSION = 1
        internal const val CURRENT_SCHEMA_VERSION = 2
        private const val STORAGE_FAILED_WRITE_ERROR =
            "CC-Switch encrypted store failed to load (fail-closed)"
        private const val BACKUP_BEFORE_RESET_FAILED_ERROR =
            "Failed to back up corrupted storage before reset"
        private val BUNDLED_LOCAL_TEMPLATE_IDS = setOf("local_ollama", "local_lmstudio", "local_llamacpp")
        private val BUNDLED_DEFAULTS_BY_ID: Map<String, ProviderProfile> by lazy {
            defaultProfiles().associateBy { it.id }
        }
        private val BUNDLED_TEMPLATE_IDS: Set<String> by lazy {
            BUNDLED_DEFAULTS_BY_ID.keys
        }

        private fun isUntouchedBundledImportRow(
            p: ProviderProfile,
            defaultPreset: ProviderProfile,
            hasExplicitFailoverPriority: Boolean = false,
        ): Boolean =
            p.baseUrl.trim().trimEnd('/') == defaultPreset.baseUrl.trim().trimEnd('/') &&
                p.chatModel.trim() == defaultPreset.chatModel.trim() &&
                p.agentModel.trim() == defaultPreset.agentModel.trim() &&
                p.visionModel.trim() == defaultPreset.visionModel.trim() &&
                p.voiceModel.trim() == defaultPreset.voiceModel.trim() &&
                (p.imageModel.trim().isEmpty() || p.imageModel.trim() == defaultPreset.imageModel.trim()) &&
                (p.videoModel.trim().isEmpty() || p.videoModel.trim() == defaultPreset.videoModel.trim()) &&
                (!hasExplicitFailoverPriority || p.failoverPriority == defaultPreset.failoverPriority)

        internal fun isUntouchedBundledPreset(p: ProviderProfile, state: CcSwitchState? = null): Boolean {
            val defaultPreset = BUNDLED_DEFAULTS_BY_ID[p.id] ?: return false
            if (state != null) {
                val referencedByAnySlot = p.id == state.activeChatProfileId ||
                    p.id == state.activeAgentProfileId ||
                    p.id == state.activeVisionProfileId ||
                    p.id == state.activeVoiceProfileId ||
                    p.id == state.activeImageProfileId ||
                    p.id == state.activeVideoProfileId
                if (referencedByAnySlot) return false
            }
            if (p.status != "unconfigured" || p.apiKey.isNotBlank() || p.requestCount != 0L || p.lastTtftMs != null) {
                return false
            }
            val expected = if (BuildConfig.SOL_CODEX_MOBILE) mobileTemplate(defaultPreset) else defaultPreset
            return p.name == expected.name &&
                p.baseUrl == expected.baseUrl &&
                p.protocol == expected.protocol &&
                p.chatModel == expected.chatModel &&
                p.agentModel == expected.agentModel &&
                p.visionModel == expected.visionModel &&
                p.voiceModel == expected.voiceModel &&
                p.imageModel == expected.imageModel &&
                p.videoModel == expected.videoModel &&
                p.apiKey == expected.apiKey &&
                p.failoverPriority == expected.failoverPriority
        }

        internal fun migrateLegacyDefaultSpecialistPins(state: CcSwitchState): CcSwitchState {
            if (state.schemaVersion >= CURRENT_SCHEMA_VERSION) return state
            val relay = state.profiles.firstOrNull { it.id == "relay_newapi" }
            val relayUnconfigured = relay == null || !isProfileConfiguredInState(relay, state)
            if (!relayUnconfigured) return state.copy(schemaVersion = CURRENT_SCHEMA_VERSION)
            return state.copy(
                activeChatProfileId = state.activeChatProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                activeAgentProfileId = state.activeAgentProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                activeVisionProfileId = state.activeVisionProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                activeVoiceProfileId = state.activeVoiceProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                activeImageProfileId = state.activeImageProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                activeVideoProfileId = state.activeVideoProfileId.takeUnless { it == "relay_newapi" }.orEmpty(),
                schemaVersion = CURRENT_SCHEMA_VERSION,
            )
        }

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
