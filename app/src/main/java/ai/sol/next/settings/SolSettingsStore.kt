/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.settings

import ai.sol.next.BuildConfig
import ai.sol.next.core.net.SolProviderGateway
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import kotlin.math.roundToInt

internal val defaultChatEffort: String
    get() = if (BuildConfig.SOL_CODEX_MOBILE) "high" else "low"

/** Preserve native provider reasoning values while keeping persisted/wire strings injection-safe. */
internal fun normalizeModelThinkingLevel(raw: String, fallback: String = defaultChatEffort): String {
    fun clean(value: String): String? {
        val normalized = value.trim().lowercase(java.util.Locale.ROOT)
        return when (normalized) {
            "fast", "lowest" -> "low"
            "balanced", "med" -> "medium"
            "deep" -> "high"
            "off", "disabled", "0" -> "none"
            else -> normalized.takeIf { it.matches(Regex("[a-z0-9][a-z0-9._-]{0,63}")) }
        }
    }
    return clean(raw)?.takeUnless { it.isBlank() } ?: clean(fallback) ?: defaultChatEffort
}

/**
 * Zero-Config Settings Store for Sol Next.
 *
 * Every flagship intelligence & perception capability defaults to ON (`true`) out of the box
 * (with `voiceAutoSpeak = false` so Sol never speaks unexpectedly in public).
 */
class SolSettingsStore internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val _parallelDualMind = MutableStateFlow(prefs.getBoolean(K_PARALLEL_DUAL_MIND, true))
    val parallelDualMind: StateFlow<Boolean> = _parallelDualMind.asStateFlow()

    private val _speculativeLookahead = MutableStateFlow(prefs.getBoolean(K_SPECULATIVE_LOOKAHEAD, true))
    val speculativeLookahead: StateFlow<Boolean> = _speculativeLookahead.asStateFlow()

    private val _vlaConvergence = MutableStateFlow(prefs.getBoolean(K_VLA_CONVERGENCE, true))
    val vlaConvergence: StateFlow<Boolean> = _vlaConvergence.asStateFlow()

    private val _causalShield = MutableStateFlow(prefs.getBoolean(K_CAUSAL_SHIELD, false))
    val causalShield: StateFlow<Boolean> = _causalShield.asStateFlow()

    private val _microRecovery = MutableStateFlow(prefs.getBoolean(K_MICRO_RECOVERY, true))
    val microRecovery: StateFlow<Boolean> = _microRecovery.asStateFlow()

    private val _backgroundVirtualDisplay = MutableStateFlow(prefs.getBoolean(K_BACKGROUND_VDISPLAY, true))
    val backgroundVirtualDisplay: StateFlow<Boolean> = _backgroundVirtualDisplay.asStateFlow()

    private val _personalPerceptionAllApps = MutableStateFlow(prefs.getBoolean(K_PERSONAL_ALL_APPS, true))
    val personalPerceptionAllApps: StateFlow<Boolean> = _personalPerceptionAllApps.asStateFlow()

    private val _personalNotifications = MutableStateFlow(prefs.getBoolean(K_PERSONAL_NOTIFICATIONS, true))
    val personalNotifications: StateFlow<Boolean> = _personalNotifications.asStateFlow()

    private val _personalHabits = MutableStateFlow(prefs.getBoolean(K_PERSONAL_HABITS, true))
    val personalHabits: StateFlow<Boolean> = _personalHabits.asStateFlow()

    private val _personalProactiveMessages = MutableStateFlow(prefs.getBoolean(K_PERSONAL_PROACTIVE_MSG, true))
    val personalProactiveMessages: StateFlow<Boolean> = _personalProactiveMessages.asStateFlow()

    private val _personalProactiveNotifications = MutableStateFlow(prefs.getBoolean(K_PERSONAL_PROACTIVE_NOTIF, true))
    val personalProactiveNotifications: StateFlow<Boolean> = _personalProactiveNotifications.asStateFlow()

    private val _floatingCapsule = MutableStateFlow(prefs.getBoolean(K_FLOATING_CAPSULE, true))
    val floatingCapsule: StateFlow<Boolean> = _floatingCapsule.asStateFlow()

    private val _deepseekEffort = MutableStateFlow(normalizeModelThinkingLevel(prefs.getString(K_DEEPSEEK_EFFORT, null).orEmpty()))
    val deepseekEffort: StateFlow<String> = _deepseekEffort.asStateFlow()

    /** Dedicated Software-Builder model profile ID (`""` = Auto-force strongest configured model + max reasoning). */
    private val _softwareBuilderProfileId = MutableStateFlow(prefs.getString(K_SOFTWARE_BUILDER_PROFILE_ID, "") ?: "")
    val softwareBuilderProfileId: StateFlow<String> = _softwareBuilderProfileId.asStateFlow()

    /**
     * Hybrid Subscription + API Co-Routing (`订阅与 API 混合掺用`):
     * - `"off"` — single active route
     * - `"sub_primary_api_fallback"` — Subscription/Plan first; auto-failover to BYOK API on 429/quota/timeout
     * - `"smart_split"` — Deep/standard dialogue uses Subscription; fast/minimal automation steps use API (mutual failover)
     * - `"api_primary_sub_fallback"` — BYOK API first; auto-failover to Subscription on quota/timeout
     */
    private val _hybridSubApiMode = MutableStateFlow(
        normalizeHybridSubApiMode(prefs.getString(K_HYBRID_SUB_API_MODE, HYBRID_OFF)),
    )
    val hybridSubApiMode: StateFlow<String> = _hybridSubApiMode.asStateFlow()

    private val _hybridSubProfileId = MutableStateFlow(prefs.getString(K_HYBRID_SUB_PROFILE_ID, "") ?: "")
    val hybridSubProfileId: StateFlow<String> = _hybridSubProfileId.asStateFlow()

    private val _hybridApiProfileId = MutableStateFlow(prefs.getString(K_HYBRID_API_PROFILE_ID, "") ?: "")
    val hybridApiProfileId: StateFlow<String> = _hybridApiProfileId.asStateFlow()

    /** Reasoning depth for Software-Builder & full-permission workbench (`"max"` by default). */
    private val _softwareBuilderEffort = MutableStateFlow(prefs.getString(K_SOFTWARE_BUILDER_EFFORT, "max") ?: "max")
    val softwareBuilderEffort: StateFlow<String> = _softwareBuilderEffort.asStateFlow()

    /** Whether the user has explicitly agreed to auto-use the strongest configured model at max reasoning when unconfigured. */
    private val _softwareBuilderAutoConsent = MutableStateFlow(prefs.getBoolean(K_SOFTWARE_BUILDER_AUTO_CONSENT, false))
    val softwareBuilderAutoConsent: StateFlow<Boolean> = _softwareBuilderAutoConsent.asStateFlow()

    private val _voiceAutoSpeak = MutableStateFlow(prefs.getBoolean(K_VOICE_AUTO_SPEAK, false))
    val voiceAutoSpeak: StateFlow<Boolean> = _voiceAutoSpeak.asStateFlow()

    /**
     * Task execution voice broadcast policy:
     * - `"off"`: Never auto-speak during/after phone automation tasks.
     * - `"headset_bt"`: Default — silent on phone speaker; automatically enabled when earphones or car Bluetooth connect.
     * - `"always"`: Always speak concise task outcomes aloud.
     */
    private val _taskVoiceBroadcastMode = MutableStateFlow(
        normalizeTaskVoiceBroadcastMode(
            prefs.getString(
                K_TASK_VOICE_BROADCAST_MODE,
                if (prefs.getBoolean(K_VOICE_AUTO_SPEAK, false)) TASK_VOICE_ALWAYS else TASK_VOICE_HEADSET_BT,
            ),
        ),
    )
    val taskVoiceBroadcastMode: StateFlow<String> = _taskVoiceBroadcastMode.asStateFlow()

    /** Hands-free Notification Voice Readout (`通知语音朗读` for driving, resting, busy hands). */
    private val _notificationVoiceReadout = MutableStateFlow(prefs.getBoolean(K_NOTIFY_VOICE_READOUT, false))
    val notificationVoiceReadout: StateFlow<Boolean> = _notificationVoiceReadout.asStateFlow()

    /** Optional: only announce notifications when headphones or car Bluetooth audio is connected. */
    private val _notificationReadoutHeadsetOnly = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_HEADSET_ONLY, false))
    val notificationReadoutHeadsetOnly: StateFlow<Boolean> = _notificationReadoutHeadsetOnly.asStateFlow()

    /** Privacy protection: hide OTP verification codes and sensitive digits when reading notifications aloud (default ON). */
    private val _notificationReadoutHideOtp = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_HIDE_OTP, true))
    val notificationReadoutHideOtp: StateFlow<Boolean> = _notificationReadoutHideOtp.asStateFlow()

    /** Scope filter for notification readout: `"important"` | `"messaging"` | `"all"`. */
    private val _notificationReadoutScope = MutableStateFlow(
        normalizeReadoutScope(prefs.getString(K_NOTIFY_READOUT_SCOPE, "important")),
    )
    val notificationReadoutScope: StateFlow<String> = _notificationReadoutScope.asStateFlow()

    /** Zero-idle-battery hardware stop gestures & environment/privacy controls for Notification Voice Readout. */
    private val _notificationReadoutShakeStop = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_SHAKE_STOP, true))
    val notificationReadoutShakeStop: StateFlow<Boolean> = _notificationReadoutShakeStop.asStateFlow()

    /** Shake-to-stop sensitivity: `1=轻柔 (10.5 m/s²)`, `2=标准 (13.5 m/s²)`, `3=防误触 (18.0 m/s²)`. */
    private val _notificationReadoutShakeSensitivity = MutableStateFlow(
        prefs.getInt(K_NOTIFY_READOUT_SHAKE_SENSITIVITY, 2).coerceIn(1, 3),
    )
    val notificationReadoutShakeSensitivity: StateFlow<Int> = _notificationReadoutShakeSensitivity.asStateFlow()

    /** Wave hand over proximity sensor to stop readout instantly (pocket-safe: ignores already-covered state). */
    private val _notificationReadoutWaveStop = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_WAVE_STOP, true))
    val notificationReadoutWaveStop: StateFlow<Boolean> = _notificationReadoutWaveStop.asStateFlow()

    /** Press Volume Up/Down/Mute or headset button anywhere to stop readout immediately. */
    private val _notificationReadoutVolumeStop = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_VOLUME_STOP, true))
    val notificationReadoutVolumeStop: StateFlow<Boolean> = _notificationReadoutVolumeStop.asStateFlow()

    /** Honour Android Do-Not-Disturb & Silent ringer modes (default ON). */
    private val _notificationReadoutRespectDnd = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_RESPECT_DND, true))
    val notificationReadoutRespectDnd: StateFlow<Boolean> = _notificationReadoutRespectDnd.asStateFlow()

    /** Only announce notifications when the screen is off or device is locked. */
    private val _notificationReadoutScreenOffOnly = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_SCREEN_OFF_ONLY, false))
    val notificationReadoutScreenOffOnly: StateFlow<Boolean> = _notificationReadoutScreenOffOnly.asStateFlow()

    /** Private Mode: announce only app name & sender without reading private message body aloud. */
    private val _notificationReadoutPrivateMode = MutableStateFlow(prefs.getBoolean(K_NOTIFY_READOUT_PRIVATE_MODE, false))
    val notificationReadoutPrivateMode: StateFlow<Boolean> = _notificationReadoutPrivateMode.asStateFlow()

    /** Media playback behavior during readout: `"duck"` (lower volume) | `"pause"` (pause media) | `"skip"` (skip when playing). */
    private val _notificationReadoutMediaMode = MutableStateFlow(
        normalizeReadoutMediaMode(prefs.getString(K_NOTIFY_READOUT_MEDIA_MODE, MEDIA_MODE_DUCK)),
    )
    val notificationReadoutMediaMode: StateFlow<String> = _notificationReadoutMediaMode.asStateFlow()

    /** Notification readout speech speed (`0.8f..1.6f`, default `1.08f`). */
    private val _notificationReadoutSpeed = MutableStateFlow(
        prefs.getFloat(K_NOTIFY_READOUT_SPEED, 1.08f).coerceIn(0.8f, 1.6f),
    )
    val notificationReadoutSpeed: StateFlow<Float> = _notificationReadoutSpeed.asStateFlow()

    /** Notification readout max character cap (`45` short, `90` standard, `180` full). */
    private val _notificationReadoutMaxChars = MutableStateFlow(
        normalizeReadoutMaxChars(prefs.getInt(K_NOTIFY_READOUT_MAX_CHARS, 90)),
    )
    val notificationReadoutMaxChars: StateFlow<Int> = _notificationReadoutMaxChars.asStateFlow()

    /** Comma/space separated keywords to silently ignore during notification readout (e.g. `广告, 推广, 抽奖`). */
    private val _notificationReadoutBlockedKeywords = MutableStateFlow(
        prefs.getString(K_NOTIFY_READOUT_BLOCKED_KEYWORDS, "").orEmpty(),
    )
    val notificationReadoutBlockedKeywords: StateFlow<String> = _notificationReadoutBlockedKeywords.asStateFlow()

    // Only a missing setting follows Android by default in the mobile edition.
    // Do not persist the fallback or replace a user's saved light/dark choice.
    private val _themeMode = MutableStateFlow(
        normalizeThemeMode(prefs.getString(K_THEME_MODE, if (BuildConfig.SOL_CODEX_MOBILE) "system" else "light")),
    )
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    /** Sol Next original optical color theme preset id (12 original OKLCH / APCA themes). */
    private val _uiThemePreset = MutableStateFlow(
        ai.sol.next.ui.theme.SolThemePreset.fromId(prefs.getString(K_UI_THEME_PRESET, null)).id,
    )
    val uiThemePreset: StateFlow<String> = _uiThemePreset.asStateFlow()

    /** v9.5.0 Customizable UI surface & corner style (`standard` | `soft` | `minimal` | `glass`). */
    private val _uiVisualStyle = MutableStateFlow(
        ai.sol.next.ui.theme.SolUiStyle.fromId(prefs.getString(K_UI_VISUAL_STYLE, null)).id,
    )
    val uiVisualStyle: StateFlow<String> = _uiVisualStyle.asStateFlow()

    /** App UI language (`"auto"` follows phone system language strictly, or any `SolLanguage.code`). */
    private val _appLanguage = MutableStateFlow(normalizeAppLanguage(prefs.getString(K_APP_LANGUAGE, "auto")))
    val appLanguage: StateFlow<String> = _appLanguage.asStateFlow()

    /** 24kHz On-Device Kokoro v1.1 Neural Voice speaker preset (`3=自然女声, 5=温柔女声, 58=沉稳男声, 1=英文 Sol`). */
    private val _neuralVoiceSid = MutableStateFlow(
        normalizeNeuralVoiceSid(prefs.getInt(K_NEURAL_VOICE_SID, VOICE_SID_ZH_FEMALE_NATURAL)),
    )
    val neuralVoiceSid: StateFlow<Int> = _neuralVoiceSid.asStateFlow()

    private val _zeroAnimationTurbo = MutableStateFlow(prefs.getBoolean(K_ZERO_ANIMATION_TURBO, true))
    val zeroAnimationTurbo: StateFlow<Boolean> = _zeroAnimationTurbo.asStateFlow()

    /** On-device zero-config Privacy Firewall (masks ID/bank-card/API keys locally before cloud calls). */
    private val _privacyFirewall = MutableStateFlow(prefs.getBoolean(K_PRIVACY_FIREWALL, true))
    val privacyFirewall: StateFlow<Boolean> = _privacyFirewall.asStateFlow()

    /** Full-Autopilot Geek Mode ("全自动极客狂飙模式"): disables confirmation interruptions for uninterrupted autonomy. */
    private val _fullAutopilotMode = MutableStateFlow(prefs.getBoolean(K_FULL_AUTOPILOT_MODE, false))
    val fullAutopilotMode: StateFlow<Boolean> = _fullAutopilotMode.asStateFlow()

    /** Anonymous usage telemetry opt-in (strictly OFF by default — privacy first). */
    private val _shareUsageData = MutableStateFlow(prefs.getBoolean(K_SHARE_USAGE_DATA, false))
    val shareUsageData: StateFlow<Boolean> = _shareUsageData.asStateFlow()

    /** Autonomous background OTA check, push notification, and Wi-Fi pre-download (default ON). */
    private val _autoOtaUpdate = MutableStateFlow(prefs.getBoolean(K_AUTO_OTA_UPDATE, true))
    val autoOtaUpdate: StateFlow<Boolean> = _autoOtaUpdate.asStateFlow()

    /** True once the user explicitly skipped Step 3 (Wireless Debugging) in first-launch onboarding. */
    private val _onboardingWirelessSkipped = MutableStateFlow(prefs.getBoolean(K_ONBOARDING_WIRELESS_SKIPPED, false))
    val onboardingWirelessSkipped: StateFlow<Boolean> = _onboardingWirelessSkipped.asStateFlow()

    /** True once the user has completed or dismissed first-launch permission onboarding at least once.
     * Prevents aggressive Chinese OEM ROMs (MIUI/HyperOS/ColorOS/OriginOS/HarmonyOS) that kill AccessibilityService
     * on swipe-away from trapping the user in an endless "开启无障碍" onboarding prompt on every reopen! */
    private val _onboardingCompletedOnce = MutableStateFlow(prefs.getBoolean(K_ONBOARDING_COMPLETED_ONCE, false))
    val onboardingCompletedOnce: StateFlow<Boolean> = _onboardingCompletedOnce.asStateFlow()

    // The provider store is device-local. A different account must explicitly
    // review the selected route before a session is opened on its behalf.
    private val _modelReviewOwner = MutableStateFlow(prefs.getString(K_MODEL_REVIEW_OWNER, "").orEmpty())
    val modelReviewOwner: StateFlow<String> = _modelReviewOwner.asStateFlow()

    fun confirmMobileModels(uid: String) {
        val owner = modelReviewId(uid)
        require(owner.isNotEmpty())
        prefs.edit().putString(K_MODEL_REVIEW_OWNER, owner).apply()
        _modelReviewOwner.value = owner
    }

    /** Strictly true ONLY after the user has genuinely granted all mandatory permissions (Mic+Notif+Calls, Accessibility, Overlay, Battery). Never set by any skip action. */
    private val _mandatoryPermsVerified = MutableStateFlow(prefs.getBoolean(K_MANDATORY_PERMS_VERIFIED_V2, false))
    val mandatoryPermsVerified: StateFlow<Boolean> = _mandatoryPermsVerified.asStateFlow()

    /** Keeps screen bright and awake while executing AI tasks (released immediately when idle). */
    private val _keepScreenOnDuringTask = MutableStateFlow(prefs.getBoolean(K_KEEP_SCREEN_ON_TASK, true))
    val keepScreenOnDuringTask: StateFlow<Boolean> = _keepScreenOnDuringTask.asStateFlow()

    /** Blocks accidental human touches on Display 0 while AI actively drives a main-screen task. */
    private val _touchGuardDuringTask = MutableStateFlow(prefs.getBoolean(K_TOUCH_GUARD_TASK, true))
    val touchGuardDuringTask: StateFlow<Boolean> = _touchGuardDuringTask.asStateFlow()

    /** Payment-only confirmation policy: ONLY payment/transfer asks user confirmation; all other ops execute directly. */
    private val _allowSensitivePayment = MutableStateFlow(prefs.getBoolean(K_ALLOW_SENSITIVE_PAYMENT, false))
    val allowSensitivePayment: StateFlow<Boolean> = _allowSensitivePayment.asStateFlow()

    private val _allowSensitiveWechat = MutableStateFlow(prefs.getBoolean(K_ALLOW_SENSITIVE_WECHAT, true))
    val allowSensitiveWechat: StateFlow<Boolean> = _allowSensitiveWechat.asStateFlow()

    private val _allowSensitiveSystemOps = MutableStateFlow(prefs.getBoolean(K_ALLOW_SENSITIVE_SYSTEM, true))
    val allowSensitiveSystemOps: StateFlow<Boolean> = _allowSensitiveSystemOps.asStateFlow()

    /** User's 1-tap pinned personal automation shortcuts (stored strictly on-device, zero cloud sync). */
    private val _pinnedShortcuts = MutableStateFlow(loadShortcuts(prefs))
    val pinnedShortcuts: StateFlow<List<String>> = _pinnedShortcuts.asStateFlow()

    private val apiKeyCipher = ai.sol.next.personal.SolLocalCipher(KEY_CIPHER_ALIAS)

    private val _keyStoreLocked = MutableStateFlow(false)
    /** True when Android KeyStore transiently failed to decrypt saved model credentials; disk entries are preserved intact. */
    val keyStoreLocked: StateFlow<Boolean> = _keyStoreLocked.asStateFlow()

    @Volatile private var apiKeyDecryptFailed: Boolean = false
    @Volatile private var profilesDecryptFailed: Boolean = false

    // BYOK (Bring Your Own Key) user model API configuration — stored strictly encrypted on-device only.
    private val _customApiBaseUrl = MutableStateFlow(
        prefs.getString(K_CUSTOM_API_BASE_URL, DEFAULT_BYOK_BASE_URL).orEmpty().ifBlank { DEFAULT_BYOK_BASE_URL },
    )
    val customApiBaseUrl: StateFlow<String> = _customApiBaseUrl.asStateFlow()

    private val _customApiKey = MutableStateFlow(loadEncryptedApiKey(prefs))
    val customApiKey: StateFlow<String> = _customApiKey.asStateFlow()

    private val _customModelId = MutableStateFlow(prefs.getString(K_CUSTOM_MODEL_ID, "").orEmpty())
    val customModelId: StateFlow<String> = _customModelId.asStateFlow()

    private val _customApiProtocol = MutableStateFlow(
        ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(prefs.getString(K_CUSTOM_API_PROTOCOL, "auto")),
    )
    val customApiProtocol: StateFlow<String> = _customApiProtocol.asStateFlow()

    /** Multi-model custom profiles stored encrypted on-device (supports API Key, Subscription OAuth, Sub2API, and New API!). */
    data class CustomModelProfile(
        val id: String,
        val displayName: String,
        val baseUrl: String,
        val modelId: String,
        val apiKey: String,
        val effort: String = defaultChatEffort,
        val authMode: String = "api_key",
        val subscriptionProvider: String = "",
        val protocol: String = "auto",
        val cachedModels: List<String> = emptyList(),
        val modelMetadata: List<ai.sol.next.core.net.SolProviderGateway.ModelMetadata> = emptyList(),
    )

    /** Immutable atomic snapshot of the active primary route so URL/key/model/protocol can never mix across providers. */
    data class AtomicPrimaryRouteConfig(
        val activeProfileId: String,
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String,
        val allowKeylessLocal: Boolean,
    ) {
        val isBuiltInCharity: Boolean
            get() = activeProfileId == BUILTIN_CHARITY_QUOTA ||
                activeProfileId == BUILTIN_DEEPSEEK_FLASH ||
                activeProfileId == BUILTIN_DEEPSEEK_PRO
    }

    private val routeLock = Any()
    private val charityLock = Any()

    private val _charityInputTokens = MutableStateFlow(prefs.getLong(K_CHARITY_INPUT_TOKENS, 0L).coerceAtLeast(0L))
    private val _charityOutputTokens = MutableStateFlow(prefs.getLong(K_CHARITY_OUTPUT_TOKENS, 0L).coerceAtLeast(0L))
    private val _charitySpentYuan = MutableStateFlow(
        computeCharityYuan(_charityInputTokens.value, _charityOutputTokens.value),
    )
    val charitySpentYuan: StateFlow<Double> = _charitySpentYuan.asStateFlow()

    /** Debits ONLY dedicated ¥5.00 public-welfare quota counters (never invoked by BYOK/local/gateway calls). */
    fun recordCharityUsage(inputTokens: Long, outputTokens: Long) {
        val addIn = inputTokens.coerceAtLeast(0L)
        val addOut = outputTokens.coerceAtLeast(0L)
        if (addIn == 0L && addOut == 0L) return
        synchronized(charityLock) {
            val nextIn = _charityInputTokens.value + addIn
            val nextOut = _charityOutputTokens.value + addOut
            prefs.edit()
                .putLong(K_CHARITY_INPUT_TOKENS, nextIn)
                .putLong(K_CHARITY_OUTPUT_TOKENS, nextOut)
                .apply()
            _charityInputTokens.value = nextIn
            _charityOutputTokens.value = nextOut
            _charitySpentYuan.value = computeCharityYuan(nextIn, nextOut)
        }
    }

    /** Computes dedicated ¥5.00 public-welfare spend strictly from charity-metered tokens. */
    fun computeCharitySpentYuan(): Double = synchronized(charityLock) {
        computeCharityYuan(_charityInputTokens.value, _charityOutputTokens.value)
    }

    private fun computeCharityYuan(inputTokens: Long, outputTokens: Long): Double {
        // DeepSeek official RMB rate estimate: ¥2.0 / 1M input + ¥8.0 / 1M output
        val inputRmb = inputTokens.coerceAtLeast(0L).toDouble() * 2.0 / 1_000_000.0
        val outputRmb = outputTokens.coerceAtLeast(0L).toDouble() * 8.0 / 1_000_000.0
        return (inputRmb + outputRmb).coerceAtLeast(0.0)
    }

    private val _customModelProfiles = MutableStateFlow(loadEncryptedModelProfiles(prefs))
    val customModelProfiles: StateFlow<List<CustomModelProfile>> = _customModelProfiles.asStateFlow()

    private val _codexSubscriptionOwner = MutableStateFlow(prefs.getString("codex_subscription_owner", "").orEmpty())
    internal val codexSubscriptionOwner = _codexSubscriptionOwner.asStateFlow()

    internal fun usesCodexSubscription(uid: String): Boolean =
        uid.isNotBlank() && _codexSubscriptionOwner.value == modelReviewId(uid)

    internal fun selectCodexSubscription(uid: String?) {
        val owner = uid?.takeIf { it.isNotBlank() }?.let { modelReviewId(it) }.orEmpty()
        if (_codexSubscriptionOwner.value != owner) {
            prefs.edit().putString("codex_subscription_owner", owner).apply()
            _codexSubscriptionOwner.value = owner
        }
    }

    private val _activeModelProfileId = MutableStateFlow(
        run {
            val saved = prefs.getString(K_ACTIVE_MODEL_PROFILE_ID, null)?.trim().orEmpty()
            val isRetiredBuiltIn = saved == BUILTIN_CHARITY_QUOTA ||
                saved == BUILTIN_DEEPSEEK_FLASH ||
                saved == BUILTIN_DEEPSEEK_PRO
            when {
                saved.isNotBlank() && !isRetiredBuiltIn -> saved
                _customModelProfiles.value.isNotEmpty() -> _customModelProfiles.value.first().id
                _customApiKey.value.isNotBlank() ||
                    ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(_customApiBaseUrl.value) -> "legacy_custom"
                else -> ""
            }
        },
    )
    val activeModelProfileId: StateFlow<String> = _activeModelProfileId.asStateFlow()

    private val _primaryRouteConfig = MutableStateFlow(
        run {
            val activeId = _activeModelProfileId.value
            val matched = _customModelProfiles.value.firstOrNull { it.id == activeId }
            if (matched != null) {
                val normProto = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(matched.protocol)
                _customApiBaseUrl.value = matched.baseUrl
                _customApiKey.value = matched.apiKey
                _customModelId.value = matched.modelId
                _customApiProtocol.value = normProto
                buildAtomicPrimaryRouteConfig(
                    activeProfileId = matched.id,
                    baseUrl = matched.baseUrl,
                    apiKey = matched.apiKey,
                    model = matched.modelId,
                    protocol = normProto,
                )
            } else {
                buildAtomicPrimaryRouteConfig(
                    activeProfileId = activeId,
                    baseUrl = _customApiBaseUrl.value,
                    apiKey = _customApiKey.value,
                    model = _customModelId.value,
                    protocol = _customApiProtocol.value,
                )
            }
        },
    )
    val primaryRouteConfig: StateFlow<AtomicPrimaryRouteConfig> = _primaryRouteConfig.asStateFlow()

    /** Attempts to recover any encrypted model credentials after a transient Android KeyStore lock/error. */
    fun retryUnlockKeyStore(): Boolean = synchronized(routeLock) {
        tryRecoverLockedKeyStoreLocked()
    }

    private fun tryRecoverLockedKeyStoreLocked(): Boolean {
        if (!profilesDecryptFailed && !apiKeyDecryptFailed) {
            _keyStoreLocked.value = false
            return true
        }
        if (profilesDecryptFailed) {
            val reloaded = loadEncryptedModelProfiles(prefs)
            if (!profilesDecryptFailed) {
                _customModelProfiles.value = reloaded
                val activeId = _activeModelProfileId.value
                val matched = reloaded.firstOrNull { it.id == activeId } ?: reloaded.firstOrNull()?.takeIf { activeId.isBlank() }
                if (matched != null) {
                    _activeModelProfileId.value = matched.id
                    _customApiBaseUrl.value = matched.baseUrl
                    _customApiKey.value = matched.apiKey
                    _customModelId.value = matched.modelId
                    _customApiProtocol.value = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(matched.protocol)
                    _primaryRouteConfig.value = buildAtomicPrimaryRouteConfig(
                        activeProfileId = matched.id,
                        baseUrl = matched.baseUrl,
                        apiKey = matched.apiKey,
                        model = matched.modelId,
                        protocol = matched.protocol,
                    )
                }
            }
        }
        if (apiKeyDecryptFailed) {
            val reloadedKey = loadEncryptedApiKey(prefs)
            if (!apiKeyDecryptFailed && reloadedKey.isNotBlank()) {
                _customApiKey.value = reloadedKey
                if (_activeModelProfileId.value.isBlank() || _activeModelProfileId.value == "legacy_custom" || _activeModelProfileId.value == CCSWITCH_ACTIVE_PROFILE_ID) {
                    _primaryRouteConfig.value = buildAtomicPrimaryRouteConfig(
                        activeProfileId = _activeModelProfileId.value.ifBlank { "legacy_custom" },
                        baseUrl = _customApiBaseUrl.value,
                        apiKey = reloadedKey,
                        model = _customModelId.value,
                        protocol = _customApiProtocol.value,
                    )
                }
            }
        }
        val stillLocked = profilesDecryptFailed || apiKeyDecryptFailed
        _keyStoreLocked.value = stillLocked
        return !stillLocked
    }

    private fun buildAtomicPrimaryRouteConfig(
        activeProfileId: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        protocol: String,
    ): AtomicPrimaryRouteConfig {
        val cleanId = activeProfileId.trim()
        val cleanUrl = baseUrl.trim()
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim()
        val cleanProto = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(protocol)
        val isBuiltInExplicit = cleanId == BUILTIN_CHARITY_QUOTA ||
            cleanId == BUILTIN_DEEPSEEK_FLASH ||
            cleanId == BUILTIN_DEEPSEEK_PRO
        val isLocal = !isBuiltInExplicit &&
            cleanUrl.isNotBlank() &&
            !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(cleanUrl) &&
            ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
        return AtomicPrimaryRouteConfig(
            activeProfileId = cleanId,
            baseUrl = if (isBuiltInExplicit) "" else cleanUrl,
            apiKey = if (isBuiltInExplicit) "" else cleanKey,
            model = if (isBuiltInExplicit) "" else cleanModel,
            protocol = cleanProto,
            allowKeylessLocal = isLocal,
        )
    }

    private fun loadEncryptedModelProfiles(store: SharedPreferences): List<CustomModelProfile> {
        val enc = store.getString(K_CUSTOM_MODEL_PROFILES_ENC, "").orEmpty()
        if (enc.isBlank()) {
            profilesDecryptFailed = false
            return emptyList()
        }
        val raw = try {
            apiKeyCipher.decryptStringFromBase64(enc)
        } catch (t: Throwable) {
            profilesDecryptFailed = true
            _keyStoreLocked.value = true
            runCatching {
                android.util.Log.w("SolSettingsStore", "Transient KeyStore failure decrypting model profiles; preserving encrypted prefs intact: ${t.message}")
            }
            return emptyList()
        }
        if (raw.isBlank()) {
            profilesDecryptFailed = true
            _keyStoreLocked.value = true
            return emptyList()
        }
        return runCatching {
            val arr = profilesJson.parseToJsonElement(raw).jsonArray
            val parsed = buildList {
                for (i in arr.indices) {
                    val o = runCatching { arr[i].jsonObject }.getOrNull() ?: continue
                    val id = (o["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val name = (o["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val url = (o["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val model = (o["model"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val key = (o["key"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val eff = normalizeModelThinkingLevel((o["effort"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                    val authMode = (o["authMode"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "api_key" }
                    val subProvider = (o["subProvider"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val protocol = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(
                        (o["protocol"] as? JsonPrimitive)?.contentOrNull,
                    )
                    val cachedModels = runCatching {
                        o["cachedModels"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    }.getOrNull().orEmpty().take(60)
                    val modelMetadata = runCatching {
                        o["modelMetadata"]?.jsonArray?.mapNotNull { entry ->
                            val value = entry.jsonObject
                            val modelId = (value["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                            if (modelId.isBlank() || modelId.length > 256 || modelId.any(Char::isISOControl)) null else {
                                ai.sol.next.core.net.SolProviderGateway.ModelMetadata(
                                    id = modelId,
                                    contextWindow = (value["contextWindow"] as? JsonPrimitive)?.longOrNull,
                                    maxOutputTokens = (value["maxOutputTokens"] as? JsonPrimitive)?.longOrNull,
                                    inputModalities = value["inputModalities"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.take(16).orEmpty(),
                                    supportsReasoning = (value["supportsReasoning"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
                                    reasoningEfforts = value["reasoningEfforts"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.take(16).orEmpty(),
                                )
                            }
                        }
                    }.getOrNull().orEmpty().take(60)
                    if (id.isNotBlank() && name.isNotBlank() && url.isNotBlank()) {
                        add(CustomModelProfile(id, name, url, model, key, eff, authMode, subProvider, protocol, cachedModels, modelMetadata))
                    }
                }
            }
            profilesDecryptFailed = false
            _keyStoreLocked.value = apiKeyDecryptFailed
            parsed
        }.getOrElse { t ->
            profilesDecryptFailed = true
            _keyStoreLocked.value = true
            runCatching {
                android.util.Log.w("SolSettingsStore", "Failed parsing decrypted model profiles; preserving encrypted prefs intact: ${t.message}")
            }
            emptyList()
        }
    }

    private fun persistModelProfiles(list: List<CustomModelProfile>): Boolean {
        if (profilesDecryptFailed && !tryRecoverLockedKeyStoreLocked()) {
            runCatching {
                android.util.Log.w("SolSettingsStore", "Refusing to overwrite encrypted model profiles while KeyStore is locked")
            }
            return false
        }
        if (list.isEmpty()) {
            prefs.edit().remove(K_CUSTOM_MODEL_PROFILES_ENC).apply()
            _customModelProfiles.value = emptyList()
            return true
        }
        val arr = buildJsonArray {
            list.forEach { p ->
                add(
                    buildJsonObject {
                        put("id", p.id)
                        put("name", p.displayName)
                        put("url", p.baseUrl)
                        put("model", p.modelId)
                        put("key", p.apiKey)
                        put("effort", p.effort)
                        put("authMode", p.authMode)
                        put("subProvider", p.subscriptionProvider)
                        put("protocol", p.protocol)
                        if (p.cachedModels.isNotEmpty()) {
                            put(
                                "cachedModels",
                                buildJsonArray {
                                    p.cachedModels.take(60).forEach { m -> add(JsonPrimitive(m)) }
                                },
                            )
                        }
                        if (p.modelMetadata.isNotEmpty()) {
                            put("modelMetadata", buildJsonArray {
                                p.modelMetadata.take(60).forEach { metadata ->
                                    add(buildJsonObject {
                                        put("id", metadata.id)
                                        metadata.contextWindow?.let { put("contextWindow", it) }
                                        metadata.maxOutputTokens?.let { put("maxOutputTokens", it) }
                                        if (metadata.inputModalities.isNotEmpty()) {
                                            put("inputModalities", buildJsonArray { metadata.inputModalities.take(16).forEach { add(JsonPrimitive(it)) } })
                                        }
                                        metadata.supportsReasoning?.let { put("supportsReasoning", it) }
                                        if (metadata.reasoningEfforts.isNotEmpty()) {
                                            put("reasoningEfforts", buildJsonArray { metadata.reasoningEfforts.take(16).forEach { add(JsonPrimitive(it)) } })
                                        }
                                    })
                                }
                            })
                        }
                    },
                )
            }
        }
        val enc = runCatching { apiKeyCipher.encryptStringToBase64(arr.toString()) }.getOrNull()
        if (enc.isNullOrBlank()) {
            _keyStoreLocked.value = true
            runCatching {
                android.util.Log.w("SolSettingsStore", "Aborting model profile save due to transient KeyStore encryption failure")
            }
            return false
        }
        prefs.edit().putString(K_CUSTOM_MODEL_PROFILES_ENC, enc).apply()
        _customModelProfiles.value = list
        return true
    }

    /** Adds a new user-defined custom model profile (API Key, Sub2API, New API, or Subscription OAuth). */
    fun addCustomModelProfile(
        displayName: String,
        baseUrl: String,
        modelId: String,
        apiKey: String,
        effort: String = defaultChatEffort,
        activateNow: Boolean = true,
        authMode: String = "api_key",
        subscriptionProvider: String = "",
        protocol: String = "auto",
        cachedModels: List<String> = emptyList(),
        modelMetadata: List<ai.sol.next.core.net.SolProviderGateway.ModelMetadata> = emptyList(),
        explicitId: String = "",
    ): CustomModelProfile = synchronized(routeLock) {
        if (profilesDecryptFailed) {
            tryRecoverLockedKeyStoreLocked()
        }
        val cleanUrl = ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
            .ifBlank { normalizeByokBaseUrl(baseUrl) }
        val cleanModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
            modelId.trim().ifBlank { defaultModelForBaseUrl(cleanUrl) },
            cleanUrl,
        )
        val cleanName = displayName.trim().ifBlank { cleanModel.take(22) }
        val cleanKey = normalizeApiKey(apiKey)
        val cleanEffort = normalizeModelThinkingLevel(effort)
        val cleanAuth = if (authMode == "subscription_oauth") "subscription_oauth" else "api_key"
        val cleanProto = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(protocol)
        val cleanModels = ai.sol.next.core.net.SolProviderGateway.filterAllowedModels(
            listOf(SolProviderGateway.catalogId(cleanModel, cleanUrl)) + cachedModels,
            cleanUrl,
        ).take(60)
        val safeExplicitId = explicitId.trim().takeIf { it.isNotEmpty() }
        val resolvedId = safeExplicitId
            ?: "custom_${System.currentTimeMillis()}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val profile = CustomModelProfile(
            id = resolvedId,
            displayName = cleanName,
            baseUrl = cleanUrl,
            modelId = cleanModel,
            apiKey = cleanKey,
            effort = cleanEffort,
            authMode = cleanAuth,
            subscriptionProvider = subscriptionProvider.trim(),
            protocol = cleanProto,
            cachedModels = cleanModels,
            modelMetadata = modelMetadata.filter { it.id in cleanModels }.distinctBy { it.id }.take(60),
        )
        val updated = _customModelProfiles.value.filterNot { it.id == resolvedId } + profile
        if (persistModelProfiles(updated) && activateNow) {
            selectModelProfile(profile.id)
        }
        profile
    }

    /** Updates an existing custom model profile in-place (preserving its ID and cached models). */
    fun updateCustomModelProfile(
        profileId: String,
        displayName: String,
        baseUrl: String,
        modelId: String,
        apiKey: String,
        effort: String = "",
        authMode: String = "api_key",
        subscriptionProvider: String = "",
        protocol: String = "auto",
        cachedModels: List<String>? = null,
        modelMetadata: List<ai.sol.next.core.net.SolProviderGateway.ModelMetadata>? = null,
        activateNow: Boolean = true,
    ): CustomModelProfile? = synchronized(routeLock) {
        if (profilesDecryptFailed && !tryRecoverLockedKeyStoreLocked()) return null
        val existing = _customModelProfiles.value.firstOrNull { it.id == profileId } ?: return null
        val cleanUrl = ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
            .ifBlank { normalizeByokBaseUrl(baseUrl) }
        val cleanModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
            modelId.trim().ifBlank { existing.modelId },
            cleanUrl,
        )
        val cleanName = displayName.trim().ifBlank { existing.displayName }
        val previous = existing.baseUrl.toHttpUrlOrNull()
        val next = cleanUrl.toHttpUrlOrNull()
        val sameOrigin = previous != null && next != null && previous.scheme == next.scheme &&
            previous.host == next.host && previous.port == next.port && next.username.isEmpty() && next.password.isEmpty()
        val cleanKey = normalizeApiKey(apiKey).ifBlank {
            when {
                sameOrigin -> existing.apiKey
                ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl) -> ""
                existing.apiKey.isNotEmpty() -> return null
                else -> ""
            }
        }
        val cleanEffort = normalizeModelThinkingLevel(effort, existing.effort)
        val cleanAuth = if (authMode == "subscription_oauth") "subscription_oauth" else "api_key"
        val cleanProto = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(protocol)
        val unchanged = existing.baseUrl == cleanUrl && existing.apiKey == cleanKey && existing.protocol == cleanProto
        val mergedModels = ai.sol.next.core.net.SolProviderGateway.filterAllowedModels(
            listOf(SolProviderGateway.catalogId(cleanModel, cleanUrl)) + (cachedModels ?: existing.cachedModels.takeIf { unchanged }.orEmpty()),
            cleanUrl,
        ).take(60)
        val updatedProfile = existing.copy(
            displayName = cleanName,
            baseUrl = cleanUrl,
            modelId = cleanModel,
            apiKey = cleanKey,
            effort = cleanEffort,
            authMode = cleanAuth,
            subscriptionProvider = subscriptionProvider.trim(),
            protocol = cleanProto,
            cachedModels = mergedModels,
            modelMetadata = (modelMetadata ?: existing.modelMetadata.takeIf { unchanged }.orEmpty())
                .filter { it.id in mergedModels }.distinctBy { it.id }.take(60),
        )
        val nextList = _customModelProfiles.value.map { if (it.id == profileId) updatedProfile else it }
        if (!persistModelProfiles(nextList)) return null
        if (activateNow || _activeModelProfileId.value == profileId) {
            applyModelProfile(profileId, explicitChoice = activateNow)
        }
        updatedProfile
    }

    /**
     * Model-Name-Only Quick Switch (`只换模型名`): swaps ONLY `modelId` on an existing custom/New API/Sub2API
     * provider without touching Base URL, API Key, or protocol, and immediately applies it live!
     */
    fun quickSwitchModelId(profileId: String, newModelId: String): CustomModelProfile? = synchronized(routeLock) {
        if (profilesDecryptFailed && !tryRecoverLockedKeyStoreLocked()) return null
        val cleanModel = newModelId.trim()
        if (cleanModel.isEmpty()) return null
        val existing = _customModelProfiles.value.firstOrNull { it.id == profileId } ?: return null
        if (!SolProviderGateway.isAllowedDeepSeekModel(cleanModel, existing.baseUrl)) return null
        val mergedModels = (listOf(SolProviderGateway.catalogId(cleanModel, existing.baseUrl)) + existing.cachedModels)
            .distinct().take(60)
        val updated = existing.copy(modelId = cleanModel, cachedModels = mergedModels)
        val nextList = _customModelProfiles.value.map { if (it.id == profileId) updated else it }
        if (!persistModelProfiles(nextList)) return null
        selectModelProfile(profileId)
        updated
    }

    /** Explicitly selects the ¥5.00 Public-Welfare Starter Quota without wiping saved legacy BYOK credentials or user reasoning effort. */
    fun selectBuiltInCharityQuota() {
        synchronized(routeLock) {
            val curEffort = _deepseekEffort.value.trim().lowercase()
            val effortOverride = if (curEffort == "medium" || curEffort == "high" || curEffort == "max") {
                null
            } else {
                "low"
            }
            commitPrimaryRouteAtomicLocked(
                activeProfileId = BUILTIN_CHARITY_QUOTA,
                baseUrl = _customApiBaseUrl.value,
                modelId = _customModelId.value,
                apiKey = _customApiKey.value,
                protocol = _customApiProtocol.value,
                clearCustomPrefs = false,
                effortOverride = effortOverride,
                preserveExistingCustomPrefs = true,
                leaveSubscription = true,
            )
        }
    }

    /** Switches active model across BOTH Chat and Task modes atomically (¥5.00 charity quota, built-in, OR any custom model). */
    fun selectModelProfile(profileId: String) = applyModelProfile(profileId, explicitChoice = true)

    private fun applyModelProfile(profileId: String, explicitChoice: Boolean) {
        when (profileId) {
            BUILTIN_CHARITY_QUOTA -> selectBuiltInCharityQuota()
            BUILTIN_DEEPSEEK_FLASH -> synchronized(routeLock) {
                commitPrimaryRouteAtomicLocked(
                    activeProfileId = BUILTIN_DEEPSEEK_FLASH,
                    baseUrl = _customApiBaseUrl.value,
                    modelId = _customModelId.value,
                    apiKey = _customApiKey.value,
                    protocol = _customApiProtocol.value,
                    clearCustomPrefs = false,
                    effortOverride = if (BuildConfig.SOL_CODEX_MOBILE) null else "low",
                    preserveExistingCustomPrefs = true,
                    leaveSubscription = explicitChoice,
                )
            }
            BUILTIN_DEEPSEEK_PRO -> synchronized(routeLock) {
                commitPrimaryRouteAtomicLocked(
                    activeProfileId = BUILTIN_DEEPSEEK_PRO,
                    baseUrl = _customApiBaseUrl.value,
                    modelId = _customModelId.value,
                    apiKey = _customApiKey.value,
                    protocol = _customApiProtocol.value,
                    clearCustomPrefs = false,
                    effortOverride = if (BuildConfig.SOL_CODEX_MOBILE) null else "high",
                    preserveExistingCustomPrefs = true,
                    leaveSubscription = explicitChoice,
                )
            }
            else -> {
                synchronized(routeLock) {
                    val target = _customModelProfiles.value.firstOrNull { it.id == profileId } ?: return
                    commitPrimaryRouteAtomicLocked(
                        activeProfileId = target.id,
                        baseUrl = target.baseUrl,
                        modelId = target.modelId,
                        apiKey = target.apiKey,
                        protocol = target.protocol,
                        clearCustomPrefs = false,
                        effortOverride = target.effort,
                        leaveSubscription = explicitChoice,
                    )
                }
            }
        }
    }

    fun setCustomApiProtocol(protocol: String) {
        val norm = ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(protocol)
        synchronized(routeLock) {
            prefs.edit().putString(K_CUSTOM_API_PROTOCOL, norm).apply()
            _primaryRouteConfig.value = buildAtomicPrimaryRouteConfig(
                activeProfileId = _activeModelProfileId.value,
                baseUrl = _customApiBaseUrl.value,
                apiKey = _customApiKey.value,
                model = _customModelId.value,
                protocol = norm,
            )
            _customApiProtocol.value = norm
        }
    }

    /** Removes a custom model profile; cleans dangling hybrid/builder references and updates active selection cleanly. */
    fun deleteCustomModelProfile(profileId: String) = synchronized(routeLock) {
        if (profilesDecryptFailed && !tryRecoverLockedKeyStoreLocked()) return@synchronized
        val remaining = _customModelProfiles.value.filterNot { it.id == profileId }
        if (!persistModelProfiles(remaining)) return@synchronized

        // Clean any dangling references pointing at the deleted profile ID
        val clearSub = _hybridSubProfileId.value == profileId
        val clearApi = _hybridApiProfileId.value == profileId
        if (clearSub || clearApi) {
            val nextSub = if (clearSub) "" else _hybridSubProfileId.value
            val nextApi = if (clearApi) "" else _hybridApiProfileId.value
            setHybridSubApiConfig(HYBRID_OFF, nextSub, nextApi)
        }
        if (_softwareBuilderProfileId.value == profileId) {
            setSoftwareBuilderModel("", _softwareBuilderEffort.value)
        }

        if (_activeModelProfileId.value == profileId) {
            val fallback = remaining.firstOrNull()
            if (fallback != null) {
                applyModelProfile(fallback.id, explicitChoice = false)
            } else {
                commitPrimaryRouteAtomicLocked(
                    activeProfileId = "",
                    baseUrl = "",
                    modelId = "",
                    apiKey = "",
                    protocol = ai.sol.next.core.net.SolProviderGateway.PROTO_AUTO,
                    clearCustomPrefs = true,
                    effortOverride = null,
                    preserveExistingCustomPrefs = false,
                )
            }
        }
    }

    private fun loadEncryptedApiKey(store: SharedPreferences): String {
        val enc = store.getString(K_CUSTOM_API_KEY_ENC, "").orEmpty()
        if (enc.isNotBlank()) {
            val dec = try {
                apiKeyCipher.decryptStringFromBase64(enc)
            } catch (t: Throwable) {
                apiKeyDecryptFailed = true
                _keyStoreLocked.value = true
                runCatching {
                    android.util.Log.w("SolSettingsStore", "Transient KeyStore failure decrypting BYOK API key; preserving encrypted prefs intact: ${t.message}")
                }
                return ""
            }
            if (dec.isNotBlank()) {
                apiKeyDecryptFailed = false
                _keyStoreLocked.value = profilesDecryptFailed
                // Scrub any lingering legacy plaintext entry if present.
                if (store.contains(K_CUSTOM_API_KEY)) {
                    store.edit().remove(K_CUSTOM_API_KEY).apply()
                }
                return dec
            }
        }
        apiKeyDecryptFailed = false
        // Seamless one-way migration of any pre-9.0.1 plaintext BYOK key into KeyStore AES-256-GCM.
        val legacyPlain = store.getString(K_CUSTOM_API_KEY, "").orEmpty().trim()
        if (legacyPlain.isNotBlank()) {
            runCatching { apiKeyCipher.encryptStringToBase64(legacyPlain) }.onSuccess { migrated ->
                store.edit()
                    .putString(K_CUSTOM_API_KEY_ENC, migrated)
                    .remove(K_CUSTOM_API_KEY)
                    .apply()
            }
            return legacyPlain
        }
        return ""
    }

    fun saveCustomModelConfig(baseUrl: String, modelId: String, apiKey: String) {
        saveCustomModelConfigAtomic(
            baseUrl = baseUrl,
            modelId = modelId,
            apiKey = apiKey,
            protocol = null,
            explicitActiveProfileId = null,
        )
    }

    /** Atomically commits custom/CC-Switch URL, model, encrypted key, protocol, and active profile ID together. */
    fun saveCustomModelConfigAtomic(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        protocol: String? = null,
        explicitActiveProfileId: String? = null,
        activateNow: Boolean = false,
    ): Boolean {
        return synchronized(routeLock) {
            val cleanUrl = ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                .ifBlank { normalizeByokBaseUrl(baseUrl) }
            val cleanModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(modelId.trim(), cleanUrl)
            val cleanKey = normalizeApiKey(apiKey)
            val cleanProto = protocol?.let { ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(it) }
                ?: _customApiProtocol.value
            val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
            val hasCustomTarget = cleanKey.isNotBlank() || isLocal || cleanModel.isNotBlank()
            val curActive = _activeModelProfileId.value.trim()
            val hasOtherSelectedProfile = curActive.isNotBlank() &&
                curActive != "legacy_custom" &&
                curActive != CCSWITCH_ACTIVE_PROFILE_ID
            val preserveSelectedProfile = explicitActiveProfileId.isNullOrBlank() &&
                !activateNow &&
                hasOtherSelectedProfile
            val nextActiveId = when {
                !explicitActiveProfileId.isNullOrBlank() -> explicitActiveProfileId.trim()
                preserveSelectedProfile -> curActive
                hasCustomTarget -> {
                    val matchedCustom = _customModelProfiles.value.firstOrNull {
                        it.baseUrl.trimEnd('/') == cleanUrl.trimEnd('/') && it.apiKey == cleanKey &&
                            (cleanModel.isBlank() || it.modelId == cleanModel)
                    }
                    matchedCustom?.id ?: curActive.ifBlank { CCSWITCH_ACTIVE_PROFILE_ID }
                }
                else -> curActive
            }
            commitPrimaryRouteAtomicLocked(
                activeProfileId = nextActiveId,
                baseUrl = cleanUrl,
                modelId = cleanModel,
                apiKey = cleanKey,
                protocol = cleanProto,
                clearCustomPrefs = false,
                effortOverride = null,
                preserveActivePrimaryRoute = preserveSelectedProfile,
                leaveSubscription = activateNow,
            )
        }
    }

    /** True when the currently stored Settings custom route matches the given CC-Switch/trial endpoint or key. */
    fun matchesCustomRoute(baseUrl: String, apiKey: String): Boolean = synchronized(routeLock) {
        val normTargetUrl = baseUrl.trim().trimEnd('/')
        val normCurUrl = _customApiBaseUrl.value.trim().trimEnd('/')
        val normTargetKey = normalizeApiKey(apiKey)
        val normCurKey = _customApiKey.value.trim()
        val keyMatch = normTargetKey.isNotBlank() && normCurKey == normTargetKey
        val urlMatch = normTargetUrl.isNotBlank() &&
            normCurUrl.equals(normTargetUrl, ignoreCase = true) &&
            ((normTargetKey.isBlank() && normCurKey.isBlank()) ||
                (normTargetKey.isNotBlank() && normCurKey == normTargetKey))
        keyMatch || urlMatch
    }

    /**
     * Atomically clears the Settings custom route ONLY when URL/key actually matches a deleted CC-Switch
     * or signed-out trial profile (never wiping an unrelated fallback custom profile!).
     */
    fun clearCustomModelConfigIfMatches(
        baseUrl: String,
        apiKey: String,
        clearActiveIfCcSwitch: Boolean = false,
    ): Boolean = synchronized(routeLock) {
        if (!matchesCustomRoute(baseUrl, apiKey)) return false
        val curActive = _activeModelProfileId.value
        val nextActiveId = if (curActive == CCSWITCH_ACTIVE_PROFILE_ID || curActive == "legacy_custom") {
            ""
        } else {
            curActive
        }
        commitPrimaryRouteAtomicLocked(
            activeProfileId = nextActiveId,
            baseUrl = DEFAULT_BYOK_BASE_URL,
            modelId = "",
            apiKey = "",
            protocol = "auto",
            clearCustomPrefs = true,
            effortOverride = null,
        )
        true
    }

    fun clearCustomModelConfig() {
        synchronized(routeLock) {
            val curActive = _activeModelProfileId.value
            val nextActiveId = if (curActive == CCSWITCH_ACTIVE_PROFILE_ID || curActive == "legacy_custom") {
                ""
            } else {
                curActive
            }
            commitPrimaryRouteAtomicLocked(
                activeProfileId = nextActiveId,
                baseUrl = DEFAULT_BYOK_BASE_URL,
                modelId = "",
                apiKey = "",
                protocol = "auto",
                clearCustomPrefs = true,
                effortOverride = null,
            )
        }
    }

    private fun commitPrimaryRouteAtomicLocked(
        activeProfileId: String,
        baseUrl: String,
        modelId: String,
        apiKey: String,
        protocol: String,
        clearCustomPrefs: Boolean,
        effortOverride: String?,
        preserveExistingCustomPrefs: Boolean = false,
        preserveActivePrimaryRoute: Boolean = false,
        leaveSubscription: Boolean = false,
    ): Boolean {
        val cleanUrl = when {
            preserveExistingCustomPrefs -> _customApiBaseUrl.value
            clearCustomPrefs -> DEFAULT_BYOK_BASE_URL
            else -> ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                .ifBlank { normalizeByokBaseUrl(baseUrl) }
        }
        val cleanModel = when {
            preserveExistingCustomPrefs -> _customModelId.value
            clearCustomPrefs -> ""
            else -> modelId.trim()
        }
        val cleanKey = when {
            preserveExistingCustomPrefs -> _customApiKey.value
            clearCustomPrefs -> ""
            else -> normalizeApiKey(apiKey)
        }
        val cleanProto = if (preserveExistingCustomPrefs) {
            _customApiProtocol.value
        } else {
            ai.sol.next.core.net.SolProviderGateway.normalizeProtocol(protocol)
        }
        val cleanActiveId = activeProfileId.trim()
        val cleanEffort = effortOverride?.let {
            normalizeModelThinkingLevel(it)
        }

        // Encrypt sensitive API key BEFORE mutating prefs or publishing StateFlows;
        // abort cleanly on transient KeyStore failure rather than crashing or wiping saved credentials!
        val encryptedKey: String? = if (!clearCustomPrefs && !preserveExistingCustomPrefs && cleanKey.isNotBlank()) {
            val enc = runCatching { apiKeyCipher.encryptStringToBase64(cleanKey) }.getOrNull()
            if (enc.isNullOrBlank()) {
                _keyStoreLocked.value = true
                runCatching { android.util.Log.w("SolSettingsStore", "Aborting primary route commit due to transient KeyStore encryption failure") }
                return false
            }
            enc
        } else {
            null
        }

        val editor = prefs.edit()
            .remove(K_CUSTOM_API_KEY)

        if (!preserveExistingCustomPrefs) {
            editor.putString(K_CUSTOM_API_PROTOCOL, cleanProto)
        }

        if (!preserveActivePrimaryRoute) {
            if (cleanActiveId.isBlank()) {
                editor.remove(K_ACTIVE_MODEL_PROFILE_ID)
            } else {
                editor.putString(K_ACTIVE_MODEL_PROFILE_ID, cleanActiveId)
            }
        }

        if (clearCustomPrefs) {
            editor.remove(K_CUSTOM_API_BASE_URL)
                .remove(K_CUSTOM_MODEL_ID)
            if (!apiKeyDecryptFailed) {
                editor.remove(K_CUSTOM_API_KEY_ENC)
            }
        } else if (!preserveExistingCustomPrefs) {
            editor.putString(K_CUSTOM_API_BASE_URL, cleanUrl)
                .putString(K_CUSTOM_MODEL_ID, cleanModel)
            if (cleanKey.isBlank()) {
                if (!apiKeyDecryptFailed) {
                    editor.remove(K_CUSTOM_API_KEY_ENC)
                }
            } else {
                apiKeyDecryptFailed = false
                _keyStoreLocked.value = profilesDecryptFailed
                editor.putString(K_CUSTOM_API_KEY_ENC, encryptedKey)
            }
        }
        if (cleanEffort != null) {
            editor.putString(K_DEEPSEEK_EFFORT, cleanEffort)
        }
        if (leaveSubscription) editor.remove("codex_subscription_owner")
        editor.apply()

        // Publish ONE atomic route snapshot FIRST so readers never observe half-updated provider state!
        if (!preserveActivePrimaryRoute) {
            _primaryRouteConfig.value = buildAtomicPrimaryRouteConfig(
                activeProfileId = cleanActiveId,
                baseUrl = if (clearCustomPrefs || preserveExistingCustomPrefs) "" else cleanUrl,
                apiKey = if (clearCustomPrefs || preserveExistingCustomPrefs) "" else cleanKey,
                model = if (clearCustomPrefs || preserveExistingCustomPrefs) "" else cleanModel,
                protocol = cleanProto,
            )
            _activeModelProfileId.value = cleanActiveId
        }
        if (!preserveExistingCustomPrefs) {
            _customApiBaseUrl.value = cleanUrl
            _customModelId.value = cleanModel
            _customApiKey.value = cleanKey
            _customApiProtocol.value = cleanProto
        }
        if (cleanEffort != null) {
            _deepseekEffort.value = cleanEffort
        }
        if (leaveSubscription) _codexSubscriptionOwner.value = ""
        return true
    }

    fun setParallelDualMind(enabled: Boolean) = updateBool(K_PARALLEL_DUAL_MIND, _parallelDualMind, enabled)
    fun setSpeculativeLookahead(enabled: Boolean) = updateBool(K_SPECULATIVE_LOOKAHEAD, _speculativeLookahead, enabled)
    fun setVlaConvergence(enabled: Boolean) = updateBool(K_VLA_CONVERGENCE, _vlaConvergence, enabled)
    fun setCausalShield(enabled: Boolean) = updateBool(K_CAUSAL_SHIELD, _causalShield, enabled)
    fun setMicroRecovery(enabled: Boolean) = updateBool(K_MICRO_RECOVERY, _microRecovery, enabled)
    fun setBackgroundVirtualDisplay(enabled: Boolean) = updateBool(K_BACKGROUND_VDISPLAY, _backgroundVirtualDisplay, enabled)
    fun setPersonalPerceptionAllApps(enabled: Boolean) = updateBool(K_PERSONAL_ALL_APPS, _personalPerceptionAllApps, enabled)
    fun setPersonalNotifications(enabled: Boolean) = updateBool(K_PERSONAL_NOTIFICATIONS, _personalNotifications, enabled)
    fun setPersonalHabits(enabled: Boolean) = updateBool(K_PERSONAL_HABITS, _personalHabits, enabled)
    fun setPersonalProactiveMessages(enabled: Boolean) = updateBool(K_PERSONAL_PROACTIVE_MSG, _personalProactiveMessages, enabled)
    fun setPersonalProactiveNotifications(enabled: Boolean) = updateBool(K_PERSONAL_PROACTIVE_NOTIF, _personalProactiveNotifications, enabled)
    fun setFloatingCapsule(enabled: Boolean) = updateBool(K_FLOATING_CAPSULE, _floatingCapsule, enabled)
    fun setVoiceAutoSpeak(enabled: Boolean) = updateBool(K_VOICE_AUTO_SPEAK, _voiceAutoSpeak, enabled)
    fun setTaskVoiceBroadcastMode(mode: String) {
        val clean = normalizeTaskVoiceBroadcastMode(mode)
        _taskVoiceBroadcastMode.value = clean
        prefs.edit().putString(K_TASK_VOICE_BROADCAST_MODE, clean).apply()
    }
    fun setNotificationVoiceReadout(enabled: Boolean) = updateBool(K_NOTIFY_VOICE_READOUT, _notificationVoiceReadout, enabled)
    fun setNotificationReadoutHeadsetOnly(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_HEADSET_ONLY, _notificationReadoutHeadsetOnly, enabled)
    fun setNotificationReadoutHideOtp(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_HIDE_OTP, _notificationReadoutHideOtp, enabled)
    fun setNotificationReadoutScope(scope: String) {
        val clean = normalizeReadoutScope(scope)
        _notificationReadoutScope.value = clean
        prefs.edit().putString(K_NOTIFY_READOUT_SCOPE, clean).apply()
    }
    fun setNotificationReadoutShakeStop(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_SHAKE_STOP, _notificationReadoutShakeStop, enabled)
    fun setNotificationReadoutShakeSensitivity(level: Int) {
        val clean = level.coerceIn(1, 3)
        _notificationReadoutShakeSensitivity.value = clean
        prefs.edit().putInt(K_NOTIFY_READOUT_SHAKE_SENSITIVITY, clean).apply()
    }
    fun setNotificationReadoutWaveStop(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_WAVE_STOP, _notificationReadoutWaveStop, enabled)
    fun setNotificationReadoutVolumeStop(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_VOLUME_STOP, _notificationReadoutVolumeStop, enabled)
    fun setNotificationReadoutRespectDnd(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_RESPECT_DND, _notificationReadoutRespectDnd, enabled)
    fun setNotificationReadoutScreenOffOnly(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_SCREEN_OFF_ONLY, _notificationReadoutScreenOffOnly, enabled)
    fun setNotificationReadoutPrivateMode(enabled: Boolean) = updateBool(K_NOTIFY_READOUT_PRIVATE_MODE, _notificationReadoutPrivateMode, enabled)
    fun setNotificationReadoutMediaMode(mode: String) {
        val clean = normalizeReadoutMediaMode(mode)
        _notificationReadoutMediaMode.value = clean
        prefs.edit().putString(K_NOTIFY_READOUT_MEDIA_MODE, clean).apply()
    }
    fun setNotificationReadoutSpeed(speed: Float) {
        val clean = ((speed.coerceIn(0.8f, 1.6f) * 20f).roundToInt() / 20f).coerceIn(0.8f, 1.6f)
        _notificationReadoutSpeed.value = clean
        prefs.edit().putFloat(K_NOTIFY_READOUT_SPEED, clean).apply()
    }
    fun setNotificationReadoutMaxChars(maxChars: Int) {
        val clean = normalizeReadoutMaxChars(maxChars)
        _notificationReadoutMaxChars.value = clean
        prefs.edit().putInt(K_NOTIFY_READOUT_MAX_CHARS, clean).apply()
    }
    fun setNotificationReadoutBlockedKeywords(raw: String) {
        // Do not trim while typing so users can freely enter space/comma separators between keywords.
        val clean = raw.take(240)
        _notificationReadoutBlockedKeywords.value = clean
        prefs.edit().putString(K_NOTIFY_READOUT_BLOCKED_KEYWORDS, clean).apply()
    }
    fun setZeroAnimationTurbo(enabled: Boolean) = updateBool(K_ZERO_ANIMATION_TURBO, _zeroAnimationTurbo, enabled)
    fun setPrivacyFirewall(enabled: Boolean) = updateBool(K_PRIVACY_FIREWALL, _privacyFirewall, enabled)
    fun setFullAutopilotMode(enabled: Boolean) {
        // Never overwrite persistent sensitive permission flags when toggling Full Autopilot Mode!
        updateBool(K_FULL_AUTOPILOT_MODE, _fullAutopilotMode, enabled)
    }
    fun setShareUsageData(enabled: Boolean) = updateBool(K_SHARE_USAGE_DATA, _shareUsageData, enabled)
    fun setAutoOtaUpdate(enabled: Boolean) = updateBool(K_AUTO_OTA_UPDATE, _autoOtaUpdate, enabled)

    fun togglePinnedShortcut(prompt: String): Boolean {
        val clean = prompt.trim().take(160)
        if (clean.isEmpty()) return false
        val current = _pinnedShortcuts.value.toMutableList()
        val added = if (clean in current) {
            current.remove(clean)
            false
        } else {
            current.add(0, clean)
            while (current.size > 8) current.removeAt(current.lastIndex)
            true
        }
        _pinnedShortcuts.value = current
        prefs.edit().putString(K_PINNED_SHORTCUTS, current.joinToString("\n")).apply()
        return added
    }

    fun removePinnedShortcut(prompt: String) {
        val current = _pinnedShortcuts.value.filterNot { it == prompt }
        _pinnedShortcuts.value = current
        prefs.edit().putString(K_PINNED_SHORTCUTS, current.joinToString("\n")).apply()
    }

    fun hasSavedAnimationScales(): Boolean = prefs.contains(K_SAVED_ANIM_SCALES)

    fun saveOriginalAnimationScalesOnce(window: String, transition: String, animator: String) {
        val wParsed = parseValidPositiveScale(window)
        val tParsed = parseValidPositiveScale(transition)
        val aParsed = parseValidPositiveScale(animator)
        // If scales were already saved and the currently observed scales are all 0 (already in zero-anim mode),
        // strictly preserve the previously backed-up non-zero scales!
        if (prefs.contains(K_SAVED_ANIM_SCALES) && wParsed == null && tParsed == null && aParsed == null) {
            return
        }
        val existing = if (prefs.contains(K_SAVED_ANIM_SCALES)) getSavedAnimationScales() else null
        val w = wParsed?.toString() ?: existing?.first ?: "1.0"
        val t = tParsed?.toString() ?: existing?.second ?: "1.0"
        val a = aParsed?.toString() ?: existing?.third ?: "1.0"
        prefs.edit().putString(K_SAVED_ANIM_SCALES, "$w,$t,$a").apply()
    }

    fun getSavedAnimationScales(): Triple<String, String, String> {
        val raw = prefs.getString(K_SAVED_ANIM_SCALES, null) ?: return Triple("1.0", "1.0", "1.0")
        val p = raw.split(',')
        if (p.size != 3) return Triple("1.0", "1.0", "1.0")
        val w = parseValidPositiveScale(p[0])?.toString() ?: "1.0"
        val t = parseValidPositiveScale(p[1])?.toString() ?: "1.0"
        val a = parseValidPositiveScale(p[2])?.toString() ?: "1.0"
        return Triple(w, t, a)
    }

    private fun parseValidPositiveScale(raw: String): Float? =
        raw.trim().toFloatOrNull()?.takeIf { it.isFinite() && it in 0.05f..10.0f }

    fun setThemeMode(mode: String) {
        val clean = normalizeThemeMode(mode)
        _themeMode.value = clean
        prefs.edit().putString(K_THEME_MODE, clean).apply()
    }

    fun setUiThemePreset(presetId: String) {
        val clean = ai.sol.next.ui.theme.SolThemePreset.fromId(presetId).id
        _uiThemePreset.value = clean
        prefs.edit().putString(K_UI_THEME_PRESET, clean).apply()
    }

    fun setUiVisualStyle(styleId: String) {
        val clean = ai.sol.next.ui.theme.SolUiStyle.fromId(styleId).id
        _uiVisualStyle.value = clean
        prefs.edit().putString(K_UI_VISUAL_STYLE, clean).apply()
    }

    fun setAppLanguage(code: String) {
        val clean = normalizeAppLanguage(code)
        _appLanguage.value = clean
        prefs.edit().putString(K_APP_LANGUAGE, clean).apply()
        ai.sol.next.vision.SolVisionEngine.activeAppLanguageCode = clean
    }

    fun setNeuralVoiceSid(sid: Int) {
        val clean = normalizeNeuralVoiceSid(sid)
        _neuralVoiceSid.value = clean
        prefs.edit().putInt(K_NEURAL_VOICE_SID, clean).apply()
    }

    fun setOnboardingWirelessSkipped(skipped: Boolean) =
        updateBool(K_ONBOARDING_WIRELESS_SKIPPED, _onboardingWirelessSkipped, skipped)

    fun setOnboardingCompletedOnce(completed: Boolean) =
        updateBool(K_ONBOARDING_COMPLETED_ONCE, _onboardingCompletedOnce, completed)

    fun setMandatoryPermsVerified(verified: Boolean) =
        updateBool(K_MANDATORY_PERMS_VERIFIED_V2, _mandatoryPermsVerified, verified)

    fun setKeepScreenOnDuringTask(enabled: Boolean) =
        updateBool(K_KEEP_SCREEN_ON_TASK, _keepScreenOnDuringTask, enabled)

    fun setTouchGuardDuringTask(enabled: Boolean) =
        updateBool(K_TOUCH_GUARD_TASK, _touchGuardDuringTask, enabled)

    fun setAllowSensitivePayment(enabled: Boolean) =
        updateBool(K_ALLOW_SENSITIVE_PAYMENT, _allowSensitivePayment, enabled)

    fun setAllowSensitiveWechat(enabled: Boolean) =
        updateBool(K_ALLOW_SENSITIVE_WECHAT, _allowSensitiveWechat, enabled)

    fun setAllowSensitiveSystemOps(enabled: Boolean) =
        updateBool(K_ALLOW_SENSITIVE_SYSTEM, _allowSensitiveSystemOps, enabled)

    fun currentSensitivePolicy(): ai.sol.next.core.agent.SolSensitiveGuard.SensitivePolicy =
        // Payment-only confirmation policy: except for payments, all other operations run directly without nagging the user.
        ai.sol.next.core.agent.SolSensitiveGuard.SensitivePolicy(
            allowPayment = _allowSensitivePayment.value,
            allowWechat = true,
            allowSensitiveAppsAndSystem = true,
        )

    fun grantSensitiveCategory(category: ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory) {
        when (category) {
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT -> setAllowSensitivePayment(true)
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.WECHAT -> setAllowSensitiveWechat(true)
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> setAllowSensitiveSystemOps(true)
        }
    }

    fun setDeepseekEffort(effort: String) {
        val clean = normalizeModelThinkingLevel(effort)
        _deepseekEffort.value = clean
        prefs.edit().putString(K_DEEPSEEK_EFFORT, clean).apply()
    }

    fun setSoftwareBuilderModel(profileId: String, effort: String = "max") {
        val cleanId = profileId.trim()
        val cleanEffort = normalizeModelThinkingLevel(effort, "max")
        _softwareBuilderProfileId.value = cleanId
        _softwareBuilderEffort.value = cleanEffort
        prefs.edit()
            .putString(K_SOFTWARE_BUILDER_PROFILE_ID, cleanId)
            .putString(K_SOFTWARE_BUILDER_EFFORT, cleanEffort)
            .apply()
    }

    fun setSoftwareBuilderAutoConsent(agreed: Boolean) {
        _softwareBuilderAutoConsent.value = agreed
        prefs.edit().putBoolean(K_SOFTWARE_BUILDER_AUTO_CONSENT, agreed).apply()
    }

    fun setHybridSubApiConfig(mode: String, subProfileId: String, apiProfileId: String) {
        val cleanMode = normalizeHybridSubApiMode(mode)
        val cleanSub = subProfileId.trim()
        val cleanApi = apiProfileId.trim()
        _hybridSubApiMode.value = cleanMode
        _hybridSubProfileId.value = cleanSub
        _hybridApiProfileId.value = cleanApi
        prefs.edit()
            .putString(K_HYBRID_SUB_API_MODE, cleanMode)
            .putString(K_HYBRID_SUB_PROFILE_ID, cleanSub)
            .putString(K_HYBRID_API_PROFILE_ID, cleanApi)
            .apply()
    }

    private fun updateBool(key: String, flow: MutableStateFlow<Boolean>, value: Boolean) {
        flow.value = value
        prefs.edit().putBoolean(key, value).apply()
    }

    companion object {
        private val profilesJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val PREFS_NAME = "sol_next_zero_config_settings"
        private const val K_PARALLEL_DUAL_MIND = "parallel_dual_mind"
        private const val K_SPECULATIVE_LOOKAHEAD = "speculative_lookahead"
        private const val K_VLA_CONVERGENCE = "vla_convergence"
        private const val K_CAUSAL_SHIELD = "causal_shield"
        private const val K_MICRO_RECOVERY = "micro_recovery"
        private const val K_BACKGROUND_VDISPLAY = "background_virtual_display"
        private const val K_PERSONAL_ALL_APPS = "personal_perception_all_apps"
        private const val K_PERSONAL_NOTIFICATIONS = "personal_notifications"
        private const val K_PERSONAL_HABITS = "personal_habits"
        private const val K_PERSONAL_PROACTIVE_MSG = "personal_proactive_messages"
        private const val K_PERSONAL_PROACTIVE_NOTIF = "personal_proactive_notifications"
        private const val K_FLOATING_CAPSULE = "floating_capsule"
        private const val K_DEEPSEEK_EFFORT = "deepseek_effort"
        private const val K_SOFTWARE_BUILDER_PROFILE_ID = "software_builder_profile_id_v1"
        private const val K_SOFTWARE_BUILDER_EFFORT = "software_builder_effort_v1"
        private const val K_SOFTWARE_BUILDER_AUTO_CONSENT = "software_builder_auto_consent_v1"
        private const val K_HYBRID_SUB_API_MODE = "hybrid_sub_api_mode_v1"
        private const val K_HYBRID_SUB_PROFILE_ID = "hybrid_sub_profile_id_v1"
        private const val K_HYBRID_API_PROFILE_ID = "hybrid_api_profile_id_v1"
        const val HYBRID_OFF = "off"
        const val HYBRID_SUB_PRIMARY_API_FALLBACK = "sub_primary_api_fallback"
        const val HYBRID_SMART_SPLIT = "smart_split"
        const val HYBRID_API_PRIMARY_SUB_FALLBACK = "api_primary_sub_fallback"

        fun normalizeHybridSubApiMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            HYBRID_SUB_PRIMARY_API_FALLBACK -> HYBRID_SUB_PRIMARY_API_FALLBACK
            HYBRID_SMART_SPLIT -> HYBRID_SMART_SPLIT
            HYBRID_API_PRIMARY_SUB_FALLBACK -> HYBRID_API_PRIMARY_SUB_FALLBACK
            else -> HYBRID_OFF
        }

        fun isSubscriptionLikeProfile(p: CustomModelProfile): Boolean {
            val nameL = p.displayName.lowercase()
            val urlL = p.baseUrl.lowercase()
            return p.authMode == "subscription_oauth" ||
                p.protocol == ai.sol.next.core.net.SolProviderGateway.PROTO_SUB2API ||
                urlL.contains("/api/coding") ||
                urlL.contains("/api/plan") ||
                urlL.contains("sub2") ||
                nameL.contains("plan") ||
                nameL.contains("订阅") ||
                nameL.contains("sub2") ||
                nameL.contains("oauth") ||
                nameL.contains("pro")
        }
        private const val K_VOICE_AUTO_SPEAK = "voice_auto_speak"
        private const val K_THEME_MODE = "theme_mode"
        private const val K_ZERO_ANIMATION_TURBO = "zero_animation_turbo"
        private const val K_PRIVACY_FIREWALL = "privacy_firewall_v1"
        private const val K_FULL_AUTOPILOT_MODE = "full_autopilot_geek_mode_v1"
        private const val K_SHARE_USAGE_DATA = "share_usage_data_v1"
        private const val K_AUTO_OTA_UPDATE = "auto_ota_update_v1"
        private const val K_ONBOARDING_WIRELESS_SKIPPED = "onboarding_wireless_skipped_v1"
        private const val K_ONBOARDING_COMPLETED_ONCE = "onboarding_completed_once_v1"
        private const val K_MODEL_REVIEW_OWNER = "mobile_model_review_v1"
        internal fun modelReviewId(uid: String): String {
            if (uid.isBlank()) return ""
            return java.security.MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
        private const val K_MANDATORY_PERMS_VERIFIED_V2 = "mandatory_perms_verified_v2"
        private const val K_KEEP_SCREEN_ON_TASK = "keep_screen_on_during_task_v1"
        private const val K_TOUCH_GUARD_TASK = "touch_guard_during_task_v1"
        private const val K_ALLOW_SENSITIVE_PAYMENT = "allow_sensitive_payment_v1"
        private const val K_ALLOW_SENSITIVE_WECHAT = "allow_sensitive_wechat_v1"
        private const val K_ALLOW_SENSITIVE_SYSTEM = "allow_sensitive_system_ops_v1"
        private const val K_PINNED_SHORTCUTS = "pinned_shortcuts_v1"
        private const val K_SAVED_ANIM_SCALES = "saved_animation_scales_v1"
        private const val K_CUSTOM_API_BASE_URL = "byok_api_base_url_v1"
        private const val K_CUSTOM_API_KEY = "byok_api_key_v1"
        private const val K_CUSTOM_API_KEY_ENC = "byok_api_key_enc_v1"
        private const val K_CUSTOM_MODEL_ID = "byok_model_id_v1"
        private const val K_CUSTOM_API_PROTOCOL = "byok_api_protocol_v1"
        private const val KEY_CIPHER_ALIAS = "sol-next-byok-api-key-aes"
        const val DEFAULT_BYOK_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_BYOK_MODEL = ai.sol.next.core.net.SolProviderGateway.DEEPSEEK_V41_FLASH_MODEL

        /** Known OpenAI-compatible hosts -> (required path when user pastes a bare host, sensible default model). */
        private val KNOWN_BYOK_HOSTS: List<Triple<String, String, String>> = listOf(
            Triple("api.deepseek.com", "/v1", ai.sol.next.core.net.SolProviderGateway.DEEPSEEK_V41_FLASH_MODEL),
            Triple("api.openai.com", "/v1", "gpt-4o-mini"),
            Triple("api.anthropic.com", "/v1", "claude-3-5-haiku-latest"),
            Triple("generativelanguage.googleapis.com", "/v1beta/openai", "gemini-2.0-flash"),
            Triple("dashscope.aliyuncs.com", "/compatible-mode/v1", "qwen-plus"),
            Triple("dashscope-intl.aliyuncs.com", "/compatible-mode/v1", "qwen-plus"),
            Triple("api.siliconflow.cn", "/v1", "Qwen/Qwen2.5-72B-Instruct"),
            Triple("api.siliconflow.com", "/v1", "Qwen/Qwen2.5-72B-Instruct"),
            Triple("openrouter.ai", "/api/v1", "openrouter/auto"),
            Triple("api.moonshot.cn", "/v1", "moonshot-v1-8k"),
            Triple("api.moonshot.ai", "/v1", "moonshot-v1-8k"),
            Triple("open.bigmodel.cn", "/api/paas/v4", "glm-4-flash"),
            Triple("ark.cn-beijing.volces.com", "/api/v3", ""),
            Triple("api.x.ai", "/v1", "grok-3-mini"),
            Triple("api.groq.com", "/openai/v1", "llama-3.3-70b-versatile"),
            Triple("api.mistral.ai", "/v1", "mistral-small-latest"),
            Triple("api.cloudflare.com", "/client/v4/accounts/{account_id}/ai/v1", "@cf/meta/llama-3.3-70b-instruct-fp8-fast"),
            Triple("api.together.xyz", "/v1", "meta-llama/Llama-3.3-70B-Instruct-Turbo"),
            Triple("api.fireworks.ai", "/inference/v1", "accounts/fireworks/models/llama-v3p3-70b-instruct"),
            Triple("api.perplexity.ai", "", "sonar"),
        )

        private fun hostOf(url: String): String =
            runCatching { java.net.URI(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")

        /**
         * Normalizes whatever the user pasted into a clean OpenAI-compatible base URL:
         * adds `https://` when missing, strips trailing `/`, `/chat/completions` and `/models`,
         * and appends the provider's required path for bare well-known hosts (e.g. `api.openai.com` -> `/v1`).
         */
        fun normalizeByokBaseUrl(raw: String): String {
            var u = raw.trim().replace(" ", "").trimEnd('/')
            if (u.isEmpty()) return DEFAULT_BYOK_BASE_URL
            if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
                u = "https://$u"
            }
            for (suffix in listOf("/chat/completions", "/completions", "/models")) {
                if (u.endsWith(suffix, ignoreCase = true)) {
                    u = u.dropLast(suffix.length).trimEnd('/')
                }
            }
            val host = hostOf(u)
            val path = runCatching { java.net.URI(u).path.orEmpty() }.getOrDefault("").trimEnd('/')
            if (path.isEmpty()) {
                KNOWN_BYOK_HOSTS.firstOrNull { host == it.first }?.let { u += it.second }
            }
            return u
        }

        /** Strips accidental `Bearer ` prefixes, quotes, whitespace and newlines from a pasted API key. */
        fun normalizeApiKey(raw: String): String =
            raw.trim()
                .removePrefix("Bearer ").removePrefix("bearer ")
                .trim()
                .trim('"', '\'', '“', '”')
                .filterNot { it.isWhitespace() }

        /** Provider-aware default model used when the user leaves the model field blank. */
        fun defaultModelForBaseUrl(baseUrl: String): String {
            val host = hostOf(baseUrl)
            return KNOWN_BYOK_HOSTS.firstOrNull { host == it.first }?.third?.takeIf { it.isNotBlank() }
                ?: DEFAULT_BYOK_MODEL
        }

        private fun loadShortcuts(prefs: SharedPreferences): List<String> =
            prefs.getString(K_PINNED_SHORTCUTS, "")
                .orEmpty()
                .lineSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .take(8)
                .toList()

        internal fun normalizeThemeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "light" -> "light"
            "dark" -> "dark"
            else -> "system"
        }

        internal fun normalizeAppLanguage(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals("auto", ignoreCase = true)) return "auto"
            return ai.sol.next.i18n.SolLanguage.fromCodeOrNull(clean)?.code ?: "auto"
        }

        internal fun normalizeReadoutScope(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "messaging" -> "messaging"
            "all" -> "all"
            else -> "important"
        }

        internal fun normalizeTaskVoiceBroadcastMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            TASK_VOICE_OFF -> TASK_VOICE_OFF
            TASK_VOICE_ALWAYS -> TASK_VOICE_ALWAYS
            else -> TASK_VOICE_HEADSET_BT
        }

        const val TASK_VOICE_OFF = "off"
        const val TASK_VOICE_HEADSET_BT = "headset_bt"
        const val TASK_VOICE_ALWAYS = "always"
        private const val K_TASK_VOICE_BROADCAST_MODE = "task_voice_broadcast_mode_v1"

        const val BUILTIN_CHARITY_QUOTA = "sol-charity-5"
        const val BUILTIN_DEEPSEEK_FLASH = "builtin_deepseek_flash"
        const val BUILTIN_DEEPSEEK_PRO = "builtin_deepseek_pro"
        const val CCSWITCH_ACTIVE_PROFILE_ID = "ccswitch_active"
        private const val K_CHARITY_INPUT_TOKENS = "charity_input_tokens_v1"
        private const val K_CHARITY_OUTPUT_TOKENS = "charity_output_tokens_v1"
        const val VOICE_SID_ZH_FEMALE_NATURAL = 3
        const val VOICE_SID_ZH_FEMALE_GENTLE = 5
        const val VOICE_SID_ZH_MALE_CALM = 58
        const val VOICE_SID_EN_SOL = 1
        val NEURAL_VOICE_OPTIONS: List<Pair<Int, String>> = listOf(
            VOICE_SID_ZH_FEMALE_NATURAL to "自然女声",
            VOICE_SID_ZH_FEMALE_GENTLE to "温柔女声",
            VOICE_SID_ZH_MALE_CALM to "沉稳男声",
            VOICE_SID_EN_SOL to "英文 Sol",
        )
        private val VALID_NEURAL_VOICE_SIDS = setOf(
            VOICE_SID_ZH_FEMALE_NATURAL,
            VOICE_SID_ZH_FEMALE_GENTLE,
            VOICE_SID_ZH_MALE_CALM,
            VOICE_SID_EN_SOL,
        )

        fun normalizeNeuralVoiceSid(sid: Int): Int =
            if (sid in VALID_NEURAL_VOICE_SIDS) sid else VOICE_SID_ZH_FEMALE_NATURAL

        private const val K_CUSTOM_MODEL_PROFILES_ENC = "custom_model_profiles_enc"
        private const val K_ACTIVE_MODEL_PROFILE_ID = "active_model_profile_id"
        private const val K_APP_LANGUAGE = "app_language"
        private const val K_UI_THEME_PRESET = "ui_theme_preset_v1"
        private const val K_UI_VISUAL_STYLE = "ui_visual_style_v1"
        private const val K_NEURAL_VOICE_SID = "neural_voice_sid_v1"
        const val MEDIA_MODE_DUCK = "duck"
        const val MEDIA_MODE_PAUSE = "pause"
        const val MEDIA_MODE_SKIP = "skip"

        fun normalizeReadoutMediaMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            MEDIA_MODE_PAUSE -> MEDIA_MODE_PAUSE
            MEDIA_MODE_SKIP -> MEDIA_MODE_SKIP
            else -> MEDIA_MODE_DUCK
        }

        fun normalizeReadoutMaxChars(raw: Int): Int = when {
            raw <= 55 -> 45
            raw >= 135 -> 180
            else -> 90
        }

        private const val K_NOTIFY_VOICE_READOUT = "notify_voice_readout_v1"
        private const val K_NOTIFY_READOUT_HEADSET_ONLY = "notify_readout_headset_only_v1"
        private const val K_NOTIFY_READOUT_HIDE_OTP = "notify_readout_hide_otp_v1"
        private const val K_NOTIFY_READOUT_SCOPE = "notify_readout_scope_v1"
        private const val K_NOTIFY_READOUT_SHAKE_STOP = "notify_readout_shake_stop_v1"
        private const val K_NOTIFY_READOUT_SHAKE_SENSITIVITY = "notify_readout_shake_sens_v1"
        private const val K_NOTIFY_READOUT_WAVE_STOP = "notify_readout_wave_stop_v1"
        private const val K_NOTIFY_READOUT_VOLUME_STOP = "notify_readout_volume_stop_v1"
        private const val K_NOTIFY_READOUT_RESPECT_DND = "notify_readout_respect_dnd_v1"
        private const val K_NOTIFY_READOUT_SCREEN_OFF_ONLY = "notify_readout_screen_off_only_v1"
        private const val K_NOTIFY_READOUT_PRIVATE_MODE = "notify_readout_private_mode_v1"
        private const val K_NOTIFY_READOUT_MEDIA_MODE = "notify_readout_media_mode_v1"
        private const val K_NOTIFY_READOUT_SPEED = "notify_readout_speed_v1"
        private const val K_NOTIFY_READOUT_MAX_CHARS = "notify_readout_max_chars_v1"
        private const val K_NOTIFY_READOUT_BLOCKED_KEYWORDS = "notify_readout_blocked_kw_v1"
    }
}
