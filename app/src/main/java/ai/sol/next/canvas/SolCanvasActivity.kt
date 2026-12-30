/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.os.MobileStartupPolicy
import ai.sol.next.os.MobileStartupRead
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolRuntimeInstall
import ai.sol.next.ui.theme.SolKeyboardDismissArea
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.solAnimationsOff
import ai.sol.next.ui.theme.solSystemBarsFor
import ai.sol.next.voice.SolLiveVoiceEngine
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.MessageQueue
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Staged payload from a browsable deep link that MUST receive explicit user confirmation
 * in [SolCanvasRoot] before modifying model endpoints, pairing a desktop bridge, or importing skills.
 */
sealed interface SolPendingDeepLinkConfirm {
    val rawUri: String

    data class DesktopBridgePair(
        override val rawUri: String,
        val machineName: String,
        val lanUrl: String,
        val relayUrl: String,
        val roomId: String,
    ) : SolPendingDeepLinkConfirm

    data class ModelProviderImport(
        override val rawUri: String,
        val displayName: String,
        val baseUrl: String,
        val modelId: String,
        val apiKey: String,
        val protocol: String,
    ) : SolPendingDeepLinkConfirm

    data class SkillRecipeImport(
        override val rawUri: String,
        val title: String,
        val subtitle: String,
        val promptPreview: String,
    ) : SolPendingDeepLinkConfirm

    data class PluginImport(
        override val rawUri: String,
        val pluginId: String,
        val name: String,
        val tagline: String,
        val repoUrl: String,
        val mcpEndpointUrl: String,
    ) : SolPendingDeepLinkConfirm

    data class FriendAdd(
        override val rawUri: String,
        val uid: String,
        val displayName: String,
        val handle: String,
        val via: String,
    ) : SolPendingDeepLinkConfirm
}

/**
 * Versioned shared-URI batch event so Compose `LaunchedEffect(event?.id)` acknowledges it ONLY
 * after file I/O finishes (preventing self-cancellation on immediate list reset).
 */
data class SharedUrisEvent(
    val id: Long,
    val uris: List<Uri>,
)

class SolCanvasActivity : ComponentActivity() {
    companion object {
        const val EXTRA_INITIAL_INTENT = "sol_next_initial_intent"
        const val EXTRA_TASK_MODE = "sol_next_task_mode"
        const val EXTRA_VOICE_TRIGGER = "sol_next_voice_trigger"
        const val EXTRA_OPEN_VIRTUAL_PHONE = "sol_next_open_virtual_phone"
        const val EXTRA_OPEN_CALLS = "sol_next_open_calls"
        const val EXTRA_OPEN_STAR_PET = "sol_next_open_star_pet"
        const val EXTRA_OPEN_VOICE_LIVE = "sol_open_voice_live"
        const val EXTRA_SCREEN_RADAR = "sol_open_screen_radar"
        const val EXTRA_INTERNAL_NONCE = "sol_internal_process_nonce"
        const val EXTRA_OPEN_DESKTOP_CLI = "sol_open_desktop_cli"
        const val EXTRA_OPEN_TAB = "sol_next_open_tab"
        const val EXTRA_OPEN_OTA_POPUP = "sol_next_open_ota_popup"
        const val EXTRA_NEW_CHAT = "sol_next_new_chat"
        const val EXTRA_NEURAL_SELF_TEST_WAV = "sol_next_neural_self_test_wav"

        /** Per-process runtime secret nonce proving an Intent originated inside Sol Next's process. */
        val INTERNAL_PROCESS_NONCE: String = java.util.UUID.randomUUID().toString()

        private const val PERSISTENT_INTENT_TOKEN_CIPHER_ALIAS = "sol_next_internal_intent_tok_v1"
        private const val PERSISTENT_INTENT_TOKEN_FILE = "internal_intent_tok_v1.enc"
        private val persistentTokenLock = Any()
        @Volatile
        private var cachedPersistentIntentToken: String? = null
        private val persistentTokenCipher by lazy {
            ai.sol.next.personal.SolLocalCipher(PERSISTENT_INTENT_TOKEN_CIPHER_ALIAS)
        }

        /**
         * Returns the install-scoped persisted secret token encrypted at rest via [ai.sol.next.personal.SolLocalCipher],
         * used for long-lived OS-held intents (home-screen widgets & pinned mini-app shortcuts) that must
         * survive process restarts and device reboots while remaining unforgeable to third-party apps.
         */
        fun getOrCreatePersistentIntentToken(context: Context): String {
            cachedPersistentIntentToken?.takeIf { it.isNotEmpty() }?.let { return it }
            return synchronized(persistentTokenLock) {
                cachedPersistentIntentToken?.takeIf { it.isNotEmpty() }?.let { return@synchronized it }
                val appCtx = context.applicationContext ?: context
                val file = java.io.File(java.io.File(appCtx.filesDir, "personal"), PERSISTENT_INTENT_TOKEN_FILE)
                if (file.isFile) {
                    val existing = runCatching {
                        persistentTokenCipher.decrypt(file.readBytes()).toString(Charsets.UTF_8).trim()
                    }.getOrNull()
                    if (!existing.isNullOrEmpty() && existing.length >= 32) {
                        cachedPersistentIntentToken = existing
                        return@synchronized existing
                    }
                    // Fail closed on transient Keystore decrypt failure so we never overwrite an existing token
                    // and invalidate already-pinned shortcuts or widgets; fall back to process-scoped nonce.
                    return@synchronized INTERNAL_PROCESS_NONCE
                }
                val raw = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                val generated = raw.joinToString("") { "%02x".format(it) }
                val persisted = runCatching {
                    val encrypted = persistentTokenCipher.encrypt(generated.toByteArray(Charsets.UTF_8))
                    ai.sol.next.personal.SolLocalCipher.writeBytesAtomically(file, encrypted)
                    true
                }.getOrDefault(false)
                if (persisted) {
                    cachedPersistentIntentToken = generated
                    generated
                } else {
                    INTERNAL_PROCESS_NONCE
                }
            }
        }

        private fun readPersistentIntentTokenOrNull(context: Context): String? {
            cachedPersistentIntentToken?.takeIf { it.isNotEmpty() }?.let { return it }
            return synchronized(persistentTokenLock) {
                cachedPersistentIntentToken?.takeIf { it.isNotEmpty() }?.let { return@synchronized it }
                val appCtx = context.applicationContext ?: context
                val file = java.io.File(java.io.File(appCtx.filesDir, "personal"), PERSISTENT_INTENT_TOKEN_FILE)
                if (!file.isFile) return@synchronized null
                runCatching {
                    val plain = persistentTokenCipher.decrypt(file.readBytes()).toString(Charsets.UTF_8).trim()
                    if (plain.length >= 32) {
                        cachedPersistentIntentToken = plain
                        plain
                    } else {
                        null
                    }
                }.getOrNull()
            }
        }

        private fun constantTimeTokenEquals(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            return java.security.MessageDigest.isEqual(
                a.toByteArray(Charsets.UTF_8),
                b.toByteArray(Charsets.UTF_8),
            )
        }

        /**
         * Constant-time verification accepting either the volatile in-process [INTERNAL_PROCESS_NONCE]
         * or the encrypted install-scoped persistent token created by [getOrCreatePersistentIntentToken].
         */
        fun verifyInternalIntentToken(context: Context, intent: Intent?): Boolean {
            val provided = intent?.getStringExtra(EXTRA_INTERNAL_NONCE)?.trim().orEmpty()
            if (provided.isEmpty()) return false
            if (constantTimeTokenEquals(provided, INTERNAL_PROCESS_NONCE)) return true
            val persisted = readPersistentIntentTokenOrNull(context) ?: return false
            return constantTimeTokenEquals(provided, persisted)
        }

        const val TAB_CHAT = "chat"
        const val TAB_TASKS = "tasks"
        const val TAB_CALL = "call"
        const val TAB_SETTINGS = "settings"
        const val TAB_PERSONAL_TWIN = "personal_twin"
        const val TAB_BRAIN_COCKPIT = "brain_cockpit"
        const val TAB_CONTROL = "control"

        private const val PREF_PERM_UX = "sol_perm_ux_v1"
        private const val PREF_LOCALE_SYNC = "sol_locale_sync_v1"
        private const val KEY_LAST_SYNCED_OS_APP_LOCALES = "last_synced_os_app_locales"
        private const val KEY_MIC_REQUESTED_ONCE = "mic_requested_once"
        private const val KEY_RUNTIME_REQUESTED_PREFIX = "rt_perm_req_"
        private const val KEY_HANDLED_VOICE_SHEET_TOKEN = "sol_handled_voice_sheet_token"
        private const val MAX_ADAPTIVE_REFRESH_HZ = 144f
        private const val TOUCH_BOOST_HOLD_MS = 1800L

        // Main-thread creation. The worker captures the Application only, never an Activity.
        private var mobileUiStores: MobileStartupRead? = null
        private fun mobileStores(app: SolNextApp): MobileStartupRead =
            mobileUiStores ?: MobileStartupRead {
                ai.sol.next.ui.theme.SolOpticsThemeEngine.hydrateEyeCareWarmth(app)
                // The constructor reads the saved update policy. It never launches an installer.
                app.otaManager.updateUiEnabled
            }.also { mobileUiStores = it }
    }

    private val incomingIntent = mutableStateOf<String?>(null)
    private val incomingTaskMode = mutableStateOf(false)
    private val nextSharedUrisEventId = java.util.concurrent.atomic.AtomicLong(1L)
    private val incomingSharedUrisEvent = mutableStateOf<SharedUrisEvent?>(null)
    private val pendingDeepLinkConfirm = mutableStateOf<SolPendingDeepLinkConfirm?>(null)
    private val pendingScreenRadarConfirm = mutableStateOf(false)
    private val requestedTab = mutableStateOf<SolTab?>(null)
    private val openCallsTrigger = mutableStateOf(false)
    private val openStarPetTrigger = mutableStateOf(false)
    private val mirrorPanelRequest = mutableStateOf("")
    private val openDesktopCliTrigger = mutableStateOf(false)
    private val openPluginPlazaTrigger = mutableStateOf(false)
    private val permissionRefreshTick = mutableIntStateOf(0)
    private val reduceMotionState = mutableStateOf(false)
    private var pendingDuplexRequest = false

    // A background task or model request doesn't require the physical display to run at 144 Hz.
    private val touchBoostActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val mainUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val releaseTouchBoostRunnable = Runnable { touchBoostActive.value = false }
    private var lastAppliedRefreshRateHz: Float = -1f
    private var mobileTouchRefresh: MobileTouchRefresh? = null
    private var mobileActivityStartup: MobileActivityStartup? = null
    private var pendingMobileTouch = false
    private var appliedMobileBarTheme: Boolean? = null

    /** True ONLY while Screen 1 Voice Home is active with drawer/sheets closed. */
    @Volatile
    private var voiceSheetEligible = false

    /** Guards `onStop()` so launching the OEM voice-input sheet does not cancel itself! */
    @Volatile
    private var awaitingVoiceSheetResult = false

    /** Last handled `VoiceState.systemVoiceSheetRequest` token (prevents relaunch on recomposition). */
    private var handledVoiceSheetToken = 0L

    /** Timestamp of last runtime permission dialog launch to detect <350ms OS silent auto-denials. */
    private var lastRuntimePermLaunchAtMs = 0L

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        markMicRequested()
        markRuntimePermissionsRequested(listOf(Manifest.permission.RECORD_AUDIO))
        permissionRefreshTick.intValue += 1
        val wantDuplex = pendingDuplexRequest
        pendingDuplexRequest = false
        if (granted) {
            val lv = (application as? SolNextApp)?.liveVoice
            if (wantDuplex) lv?.toggleContinuousDuplex() else lv?.start(continuous = true)
        } else {
            val elapsed = android.os.SystemClock.uptimeMillis() - lastRuntimePermLaunchAtMs
            if (!SolPermissionBootstrap.permissionsOnDemand() && elapsed in 0L..350L &&
                !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)
            ) {
                openAppSettingsWithHint()
            }
        }
    }

    /** Tier-3c: OEM/system voice-input sheet for ROMs that block headless SpeechRecognizer. */
    private val systemVoiceSheetLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        awaitingVoiceSheetResult = false
        val text = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull { it.isNotBlank() }
        (application as? SolNextApp)?.liveVoice?.onSystemVoiceSheetResult(
            if (result.resultCode == RESULT_OK) text else null,
        )
    }

    private fun launchSystemVoiceSheet(token: Long) {
        if (token == 0L || token == handledVoiceSheetToken) return
        handledVoiceSheetToken = token
        val lv = (application as? SolNextApp)?.liveVoice ?: return
        // Strict foreground + Screen 1 + closed-drawer guard: NEVER pop Google voice sheet over drawer/settings!
        val canPresent = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && voiceSheetEligible
        if (!canPresent) {
            lv.onSystemVoiceSheetResult(null)
            return
        }
        val sheet = runCatching { lv.buildSystemVoiceSheetIntent() }.getOrNull()
        if (sheet == null) {
            lv.onSystemVoiceSheetResult(null)
            return
        }
        awaitingVoiceSheetResult = true
        runCatching { systemVoiceSheetLauncher.launch(sheet) }
            .onFailure {
                awaitingVoiceSheetResult = false
                lv.onSystemVoiceSheetResult(null)
            }
    }

    private val allRuntimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (Manifest.permission.RECORD_AUDIO in results) {
            markMicRequested()
        }
        markRuntimePermissionsRequested(results.keys)
        permissionRefreshTick.intValue += 1
        (application as? SolNextApp)?.calls?.refreshReadiness(probeShellAudio = false)
        // If Android/OEM silently suppressed the permission prompt (<350ms, 0 newly granted, rationale=false),
        // redirect straight to system App Info -> Permissions so even the first tap after OS lock is actionable!
        val elapsed = android.os.SystemClock.uptimeMillis() - lastRuntimePermLaunchAtMs
        if (!SolPermissionBootstrap.permissionsOnDemand() && results.isNotEmpty() &&
            results.values.none { it } &&
            elapsed in 0L..350L &&
            results.keys.all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
        ) {
            openAppSettingsWithHint()
        }
    }

    private var mobileUpdateChecks: Job? = null
    private var wirelessStartJob: Job? = null
    private var wirelessPermissionPending = false

    private val wirelessPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        wirelessPermissionPending = false
        permissionRefreshTick.intValue += 1
        if (results.isNotEmpty()) checkWirelessPairingPermissions(results.keys)
    }

    internal fun requestNotificationsAndStartWirelessPairing() {
        if (wirelessPermissionPending || wirelessStartJob?.isActive == true ||
            lifecycle.currentState != Lifecycle.State.RESUMED || isFinishing || isDestroyed) return
        checkWirelessPairingPermissions()
    }

    private fun checkWirelessPairingPermissions(resultKeys: Set<String>? = null) {
        val app = application as? SolNextApp ?: return
        wirelessStartJob = lifecycleScope.launch {
            // Permission results may arrive between onStart and onResume.
            lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            val (missing, requested) = withContext(Dispatchers.IO) {
                if (resultKeys != null) markRuntimePermissionsRequested(resultKeys)
                val missing = SolPermissionBootstrap.missingWirelessAdbPermissions(app)
                val requested = if (resultKeys == null && missing.isNotEmpty() &&
                    SolPermissionBootstrap.permissionsOnDemand()) requestedBeforeSet(missing) else emptySet()
                missing to requested
            }
            if (lifecycle.currentState != Lifecycle.State.RESUMED || isFinishing || isDestroyed) return@launch
            if (missing.isEmpty()) {
                withContext(Dispatchers.IO) { app.wirelessAdb.preparePairingAndOpenSettings(this@SolCanvasActivity) }
            } else if (resultKeys != null) {
                val reason = if (Manifest.permission.POST_NOTIFICATIONS in missing) {
                    "配对尚未开始。请启用无障碍或允许通知，也可在分屏中手动配对。"
                } else "配对尚未开始。请允许本地网络访问，以便发现配对端口。"
                android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show(reason), android.widget.Toast.LENGTH_LONG).show()
            } else if (SolPermissionBootstrap.shouldRedirectToAppSettings(
                    missing, requested, { ActivityCompat.shouldShowRequestPermissionRationale(this@SolCanvasActivity, it) },
                )) {
                openAppSettingsWithHint()
            } else {
                wirelessPermissionPending = true
                runCatching { wirelessPermissionsLauncher.launch(missing.toTypedArray()) }.onFailure {
                    wirelessPermissionPending = false
                    openAppSettingsWithHint()
                }
            }
        }
    }

    /** Routes Google login directly through the real browser OAuth 2.0 flow with persisted anti-CSRF state. */
    private fun launchGoogleOAuthInBrowser(onFallbackToManual: () -> Unit = {}) {
        val app = (application as? SolNextApp) ?: run {
            onFallbackToManual()
            return
        }
        app.appScope.launch(Dispatchers.IO) {
            // Pass applicationContext (`app`) instead of Activity so appScope never captures/leaks a dying Activity!
            val res = app.auth.startSocialOAuth(
                app,
                ai.sol.next.auth.SolAccountAuthManager.AuthProvider.GOOGLE,
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(app, res.message, android.widget.Toast.LENGTH_SHORT).show()
                }
                if (!res.ok) {
                    onFallbackToManual()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_HANDLED_VOICE_SHEET_TOKEN, handledVoiceSheetToken)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            handledVoiceSheetToken = savedInstanceState.getLong(KEY_HANDLED_VOICE_SHEET_TOKEN, 0L)
        }
        val app = application as SolNextApp
        ai.sol.next.i18n.SolLanguage.bindContext(app)
        reconcileExternalOsAppLocale(app)
        val mobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
        val startup = if (mobile) MobileActivityStartup(mobileStores(app)).also {
            mobileActivityStartup = it
            it.preload(app.appScope)
        } else null
        configureGpuWindowAndTouchBoost()
        if (mobile) {
            // Establish edge-to-edge before the first measurement. Applying it from
            // a later effect changes the content bounds and relays out the login form.
            val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            val dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES
            solSystemBarsFor(dark)
            appliedMobileBarTheme = dark
        } else {
            reduceMotionState.value = solAnimationsOff(this)
            runCatching { ai.sol.next.ui.theme.SolOpticsThemeEngine.hydrateEyeCareWarmth(this) }
            runCatching { ai.sol.next.pet.SolDynamicIslandPrefs.hydrate(this) }
        }
        consumeIntent(intent)

        setContent {
            if (startup != null) {
                val dark = isSystemInDarkTheme()
                if (!mobileReadReady(app.mobileSettings.read, dark) || !mobileReadReady(startup.stores, dark))
                    return@setContent
            }
            val themeMode by app.settings.themeMode.collectAsState()
            val appLanguage by app.settings.appLanguage.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val isDark = when (themeMode) {
                "light" -> false
                "dark" -> true
                else -> systemDark
            }
            val reduceMotion = reduceMotionState.value
            var statusBarLightIcons by remember { mutableStateOf(mobile && isDark) }

            // Synchronize Android OS LocaleManager (API 33+) when user switches app language in-app
            LaunchedEffect(appLanguage) {
                syncOsLocaleForAppLanguage(appLanguage)
            }

            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) LaunchedEffect(Unit) {
                touchBoostActive.collect { applyAdaptiveRefreshRate(it) }
            }

            // Zero-recomposition FLAG_KEEP_SCREEN_ON observer: collects active task flag off composition!
            LaunchedEffect(Unit) {
                kotlinx.coroutines.flow.combine(
                    app.settings.keepScreenOnDuringTask,
                    app.session.liveTurn
                        .map { it?.active == true && it.conversational != true }
                        .distinctUntilChanged(),
                ) { settingOn, taskActive -> settingOn && taskActive }
                    .distinctUntilChanged()
                    .collect { keepAwakeNow ->
                        if (keepAwakeNow) {
                            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
            }

            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) LaunchedEffect(Unit) {
                app.liveVoice.state
                    .map { it.systemVoiceSheetRequest }
                    .distinctUntilChanged()
                    .collect { token -> launchSystemVoiceSheet(token) }
            }

            LaunchedEffect(statusBarLightIcons) {
                // White status-bar icons ONLY on Screen 1 Dawn sky with drawer closed; dark on every pearl screen & drawer!
                if (!mobile || appliedMobileBarTheme != statusBarLightIcons) {
                    solSystemBarsFor(dark = statusBarLightIcons)
                    if (mobile) appliedMobileBarTheme = statusBarLightIcons
                }
            }

            val uiThemePresetId by app.settings.uiThemePreset.collectAsState()
            val uiVisualStyleId by app.settings.uiVisualStyle.collectAsState()
            val resolvedThemePreset = remember(uiThemePresetId) {
                ai.sol.next.ui.theme.SolThemePreset.fromId(uiThemePresetId)
            }
            val resolvedUiStyle = remember(uiVisualStyleId) {
                ai.sol.next.ui.theme.SolUiStyle.fromId(uiVisualStyleId)
            }

            ai.sol.next.i18n.ProvideSolI18n(savedLanguageCode = appLanguage) {
                SolTheme(
                    dark = isDark,
                    reduceMotion = reduceMotion,
                    themePreset = resolvedThemePreset,
                    uiStyle = resolvedUiStyle,
                ) {
                    SolKeyboardDismissArea(Modifier.fillMaxSize()) {
                        SolCanvasRoot(
                            app = app,
                            incomingIntent = incomingIntent.value,
                            onConsumeIncoming = { incomingIntent.value = null },
                            incomingTaskMode = incomingTaskMode.value,
                            onConsumeIncomingTaskMode = { incomingTaskMode.value = false },
                            incomingSharedUrisEvent = incomingSharedUrisEvent.value,
                            onConsumeSharedUrisEvent = { consumedId ->
                                if (incomingSharedUrisEvent.value?.id == consumedId) {
                                    incomingSharedUrisEvent.value = null
                                }
                            },
                            pendingDeepLinkConfirm = pendingDeepLinkConfirm.value,
                            onConsumePendingDeepLink = { pendingDeepLinkConfirm.value = null },
                            pendingScreenRadarConfirm = pendingScreenRadarConfirm.value,
                            onConsumePendingScreenRadar = { pendingScreenRadarConfirm.value = false },
                            requestedTab = requestedTab.value,
                            onConsumeRequestedTab = { requestedTab.value = null },
                            openCallsInitially = openCallsTrigger.value,
                            onConsumeOpenCalls = { openCallsTrigger.value = false },
                            openStarPetInitially = openStarPetTrigger.value,
                            onConsumeOpenStarPet = { openStarPetTrigger.value = false },
                            openDesktopCliInitially = openDesktopCliTrigger.value,
                            mirrorPanel = mirrorPanelRequest.value,
                            onConsumeMirrorPanel = { mirrorPanelRequest.value = "" },
                            onConsumeOpenDesktopCli = { openDesktopCliTrigger.value = false },
                            openPluginPlazaInitially = openPluginPlazaTrigger.value,
                            onConsumeOpenPluginPlaza = { openPluginPlazaTrigger.value = false },
                            permissionRefreshTick = permissionRefreshTick.intValue,
                            onRequestAllRuntimePermissions = { requestMissingRuntimePermissions() },
                            onRequestCallPermissions = { requestMissingCallPermissions() },
                            onStartWirelessPairing = { requestNotificationsAndStartWirelessPairing() },
                            onRequestVoice = { toggleVoice() },
                            onToggleDuplex = { toggleContinuousDuplex() },
                            onRequestGoogleLogin = { fallback -> launchGoogleOAuthInBrowser(fallback) },
                            isThemeDark = isDark,
                            onStatusBarLightIconsChanged = { statusBarLightIcons = it },
                            onVoiceSheetEligibleChanged = { voiceSheetEligible = it },
                        )
                    }
                }
            }
        }
    }

    private fun bindCaptureHook(app: SolNextApp) {
        app.session.setBackgroundForCaptureHook {
            var moved = false
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                moved = runCatching { moveTaskToBack(true) }.getOrDefault(false)
                latch.countDown()
            }
            runCatching { latch.await(400L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            moved
        }
    }

    private var mobileFrames: MobileFrameReport? = null
    internal fun frameSnapshot() = mobileFrames?.snapshot()
    internal fun framePercentiles(): String {
        val source = mobileFrames ?: return "—"
        return listOf(50, 95, 99).joinToString(" · ") { p ->
            val value=source.percentileMs(p)
            "P$p " + when(value) { 0 -> "—"; 1001 -> ">1000 ms"; else -> "$value ms" }
        }
    }

    override fun onStart() {
        super.onStart()
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
            mobileFrames = MobileFrameReport.start(window)
        }
        val app = (application as? SolNextApp) ?: return
        app.session.setAppForeground(true)
        bindCaptureHook(app)
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) mobileStartup.onStart()
        else {
            permissionRefreshTick.intValue += 1
            app.calls.refreshReadiness(probeShellAudio = false)
        }
        // Non-blocking: extraFacts are resolved off the UI thread inside perceptionExecutor!
        if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) app.personalPerception.refreshLivePerceptionAsync()
    }

    private val mobileStartup = MobileStartupPolicy()

    /** Only enqueue speculative work after an actual draw and the following idle queue.
     * ViewTreeObserver listeners must be removed outside of onDraw. */
    private suspend fun awaitIdleAfterDraw() = suspendCancellableCoroutine<Unit> { continuation ->
        val view = window.decorView
        val queue = Looper.myQueue()
        val listener = object : View.OnAttachStateChangeListener, ViewTreeObserver.OnDrawListener, MessageQueue.IdleHandler {
            private var queued = false
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.viewTreeObserver.addOnDrawListener(this)
                v.postInvalidateOnAnimation()
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
            override fun onDraw() {
                if (!queued) {
                    queued = true
                    queue.addIdleHandler(this)
                }
            }
            fun detach() {
                view.removeOnAttachStateChangeListener(this)
                view.viewTreeObserver.takeIf { it.isAlive }?.removeOnDrawListener(this)
                queue.removeIdleHandler(this)
            }
            override fun queueIdle(): Boolean {
                detach()
                if (continuation.isActive) continuation.resume(Unit)
                return false
            }
        }
        // The first onResume can run before the decor is attached to its final observer.
        if (view.isAttachedToWindow) listener.onViewAttachedToWindow(view)
        else view.addOnAttachStateChangeListener(listener)
        continuation.invokeOnCancellation { listener.detach() }
    }

    override fun onResume() {
        super.onResume()
        reduceMotionState.value = solAnimationsOff(this)
        if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) configureGpuWindowAndTouchBoost()
        val app = (application as? SolNextApp) ?: return
        ai.sol.next.i18n.SolLanguage.bindContext(app)
        reconcileExternalOsAppLocale(app)
        ai.sol.next.i18n.SolLanguage.notifySystemLocaleChanged()
        bindCaptureHook(app)
        permissionRefreshTick.intValue += 1
        val mobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
        // Split installs must resume their permission flow immediately. The bundled workspace
        // and CLI independently call ensureBundledReady() even before the idle callback.
        if (!mobile || !SolRuntimeInstall.bundled) app.runtimeInstall.resume()
        if (mobile) mobileStartup.onResume(lifecycleScope, ::awaitIdleAfterDraw,
            workspaceReady = {
                app.mobileAccountRead.awaitReady()
                app.auth.account.map { !it?.uid.isNullOrBlank() }
            },
            warmup = {
                if (SolRuntimeInstall.bundled) app.runtimeInstall.resume()
                app.session.preloadDeviceLabels()
            },
            refreshCalls = {
                // Thermal, power and display listener registration makes synchronous
                // system calls. Leave Android in charge until the first draw is idle.
                if (mobileTouchRefresh == null &&
                    !MobileTouchRefresh.shouldSkipDynamicTouchHint(
                        android.os.Build.MANUFACTURER.orEmpty(),
                        android.os.Build.BRAND.orEmpty(),
                    )
                ) {
                    mobileTouchRefresh = MobileTouchRefresh(this, mainUiHandler, MAX_ADAPTIVE_REFRESH_HZ, TOUCH_BOOST_HOLD_MS)
                        .also {
                            it.start()
                            if (pendingMobileTouch) it.onTouch(android.view.MotionEvent.ACTION_DOWN)
                            pendingMobileTouch = false
                        }
                } else {
                    pendingMobileTouch = false
                }
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { ai.sol.next.pet.SolDynamicIslandPrefs.hydrate(app) }
                    app.calls.refreshReadiness(probeShellAudio = false)
                }
            },
        )
        if (mobile) mobileActivityStartup?.resume(lifecycleScope) {
            if (app.otaManager.updateUiEnabled) {
                app.otaManager.onHostActivityResumed(this)
                mobileUpdateChecks?.cancel()
                mobileUpdateChecks = lifecycleScope.launch {
                    app.otaManager.watchMobileForeground()
                }
            }
        } else app.otaManager.onHostActivityResumed(this)
        if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) ai.sol.next.voice.SolWakeWordService.sync(this, app.realtimeVoicePrefs.state.value.wakeWordEnabled)
        app.appScope.launch(Dispatchers.IO) {
            ai.sol.next.bg.SolBgTaskService.restoreOnResume(app)
            runCatching { app.permissionGuardian.checkAndHealOnce(force = true) }
            app.wirelessAdb.onHostResumed()
            if (app.bgHelper.connected.value) {
                runCatching { app.bgHelper.runShellCommand(ai.sol.next.bg.SolBgShellService.INTERNAL_HEAL_DISPLAY0_TASKS_CMD) }
            }
        }
    }

    override fun onPause() {
        mobileUpdateChecks?.cancel()
        mobileUpdateChecks = null
        wirelessStartJob?.cancel()
        mobileActivityStartup?.pause()
        mobileStartup.onPause()
        super.onPause()
    }

    override fun onStop() {
        wirelessStartJob?.cancel()
        mobileFrames?.stop(window)
        mobileFrames = null
        mobileTouchRefresh?.close()
        mobileTouchRefresh = null
        pendingMobileTouch = false
        mainUiHandler.removeCallbacks(releaseTouchBoostRunnable)
        touchBoostActive.value = false
        val app = application as? SolNextApp
        if (app != null) {
            app.runtimeInstall.pause()
            app.session.setAppForeground(false)
            if (app.bgHelper.connected.value) {
                app.appScope.launch(Dispatchers.IO) {
                    // Heal Display-0 task bounds shortly after user switches away to WeChat / Recents so
                    // ColorOS never traps a previously VirtualDisplay-hosted app in 720p clipped bounds.
                    kotlinx.coroutines.delay(180L)
                    runCatching { app.bgHelper.runShellCommand(ai.sol.next.bg.SolBgShellService.INTERNAL_HEAL_DISPLAY0_TASKS_CMD) }
                }
            }
            // Stop idle voice when leaving the app, UNLESS a real phone task is actively executing
            // (preserves "边语音边执行任务" when main-screen automation momentarily backgrounds Sol Next!)
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && !awaitingVoiceSheetResult && !isChangingConfigurations) {
                val st = app.liveVoice.state.value
                val turn = app.session.liveTurn.value
                val activePhoneTask = turn != null && turn.active && !turn.conversational
                if (!activePhoneTask && (st.active || st.phase == SolLiveVoiceEngine.VoicePhase.ERROR)) {
                    app.liveVoice.stop()
                }
            }
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntent(intent)
    }

    private fun markMicRequested() {
        getSharedPreferences(PREF_PERM_UX, MODE_PRIVATE).edit().putBoolean(KEY_MIC_REQUESTED_ONCE, true).apply()
    }

    private fun markRuntimePermissionsRequested(perms: Collection<String>) {
        val ed = getSharedPreferences(PREF_PERM_UX, MODE_PRIVATE).edit()
        perms.forEach { p -> ed.putBoolean("$KEY_RUNTIME_REQUESTED_PREFIX$p", true) }
        ed.apply()
    }

    private fun requestedBeforeSet(perms: Collection<String>): Set<String> {
        val prefs = getSharedPreferences(PREF_PERM_UX, MODE_PRIVATE)
        return perms.filterTo(LinkedHashSet()) { perm ->
            prefs.getBoolean("$KEY_RUNTIME_REQUESTED_PREFIX$perm", false) ||
                (perm == Manifest.permission.RECORD_AUDIO && prefs.getBoolean(KEY_MIC_REQUESTED_ONCE, false))
        }
    }

    private fun isPermissionPermanentlyDenied(perm: String): Boolean {
        val granted = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        if (granted) return false
        return SolPermissionBootstrap.shouldRedirectToAppSettings(
            missingPermissions = listOf(perm),
            requestedBefore = requestedBeforeSet(listOf(perm)),
            shouldShowRationale = { p -> ActivityCompat.shouldShowRequestPermissionRationale(this, p) },
        )
    }

    private fun isMicPermanentlyDenied(): Boolean = isPermissionPermanentlyDenied(Manifest.permission.RECORD_AUDIO)

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun openAppSettingsWithHint() {
        runCatching {
            android.widget.Toast.makeText(
                applicationContext,
                ai.sol.next.i18n.SolLabels.show("权限弹窗已被系统限制，请在「应用信息 › 权限」中开启"),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
        openAppSettings()
    }

    private fun requestMissingRuntimePermissions() {
        val missing = SolPermissionBootstrap.missingOnboardingRuntimePermissions(this)
        if (missing.isEmpty()) {
            permissionRefreshTick.intValue += 1
            return
        }
        // If EVERY remaining missing runtime permission was permanently denied ("Don't ask again"),
        // deep-link directly to App Info -> Permissions so the user is NEVER stuck in a silent no-op!
        val shouldRedirect = SolPermissionBootstrap.shouldRedirectToAppSettings(
            missingPermissions = missing,
            requestedBefore = requestedBeforeSet(missing),
            shouldShowRationale = { p -> ActivityCompat.shouldShowRequestPermissionRationale(this, p) },
        )
        if (shouldRedirect) {
            openAppSettingsWithHint()
            return
        }
        val askable = missing.filterNot { isPermissionPermanentlyDenied(it) }.ifEmpty { missing }
        lastRuntimePermLaunchAtMs = android.os.SystemClock.uptimeMillis()
        runCatching { allRuntimePermissionsLauncher.launch(askable.toTypedArray()) }
            .onFailure { openAppSettingsWithHint() }
    }

    private fun requestMissingCallPermissions() {
        val missing = SolPermissionBootstrap.missingCallPermissions(this)
        if (missing.isEmpty()) {
            permissionRefreshTick.intValue += 1
            return
        }
        val shouldRedirect = SolPermissionBootstrap.shouldRedirectToAppSettings(
            missingPermissions = missing,
            requestedBefore = requestedBeforeSet(missing),
            shouldShowRationale = { p -> ActivityCompat.shouldShowRequestPermissionRationale(this, p) },
        )
        if (shouldRedirect) {
            openAppSettingsWithHint()
            return
        }
        val askable = missing.filterNot { isPermissionPermanentlyDenied(it) }.ifEmpty { missing }
        lastRuntimePermLaunchAtMs = android.os.SystemClock.uptimeMillis()
        runCatching { allRuntimePermissionsLauncher.launch(askable.toTypedArray()) }
            .onFailure { openAppSettingsWithHint() }
    }

    private fun consumeIntent(intent: Intent?) {
        if (intent == null) return
        val app = (application as? SolNextApp) ?: return
        // Navigation hint only. Ignore supplied IDs, text, goals or instructions.
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && intent.getBooleanExtra("codex_go_dot_checkin",false)) {
            intent.removeExtra("codex_go_dot_checkin")
            val login = app.auth.account.value
            if (login!=null) dotCheckInRequest.value=java.lang.ref.WeakReference<Any>(login)
            return
        }
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && intent.getBooleanExtra("codex_go_dot_alert",false)) {
            intent.removeExtra("codex_go_dot_alert")
            val login = app.auth.account.value
            if (login!=null && ai.sol.next.personal.DotAlerts.enabled(app))
                dotAlertRequest.value=java.lang.ref.WeakReference<Any>(login)
            return
        }
        var consumed = false
        runCatching {
            val deepUri = intent.data?.takeIf { uri ->
                !ai.sol.next.BuildConfig.SOL_CODEX_MOBILE ||
                    mobileDesktopPairLink(intent.action, uri.scheme, uri.encodedAuthority) ||
                    (uri.scheme.equals("ccswitch", true) && uri.host.equals("v1", true)) ||
                    (uri.scheme.equals("solnext", true) && (uri.host.equals("auth", true) || uri.host.equals("v1", true)))
            }
            if (deepUri != null &&
                deepUri.scheme.equals("solnext", ignoreCase = true) &&
                deepUri.host.equals("friend", ignoreCase = true)
            ) {
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    val raw = deepUri.toString()
                    val via = if (intent.action == android.nfc.NfcAdapter.ACTION_NDEF_DISCOVERED) "nfc" else "link"
                    val parsed = ai.sol.next.core.social.SolSocialSquareClient.parseBumpFriendUri(raw, via = via)
                    if (parsed != null) {
                        // Security P0: NEVER silently mutate friends/followingUids or send network sync from an
                        // untrusted browsable deep link without explicit user confirmation.
                        pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.FriendAdd(
                            rawUri = raw,
                            uid = parsed.uid,
                            displayName = parsed.displayName,
                            handle = parsed.handle,
                            via = via,
                        )
                    } else {
                        mainUiHandler.post {
                            runCatching {
                                android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("好友名片链接格式无效"), android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    mainUiHandler.post {
                        runCatching {
                            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null &&
                deepUri.scheme.equals("solnext", ignoreCase = true) &&
                deepUri.host.equals("plugin", ignoreCase = true)
            ) {
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    val pluginId = (deepUri.getQueryParameter("id") ?: deepUri.pathSegments.firstOrNull()).orEmpty().trim()
                    val name = deepUri.getQueryParameter("name")?.trim().orEmpty()
                    val tagline = deepUri.getQueryParameter("tagline")?.trim().orEmpty()
                    val repoUrl = (deepUri.getQueryParameter("repo") ?: deepUri.getQueryParameter("repoUrl")).orEmpty().trim()
                    val mcpUrl = (deepUri.getQueryParameter("mcp") ?: deepUri.getQueryParameter("mcpEndpointUrl")).orEmpty().trim()
                    if (pluginId.isNotBlank() && (name.isNotBlank() || repoUrl.isNotBlank() || mcpUrl.isNotBlank())) {
                        pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.PluginImport(
                            rawUri = deepUri.toString(),
                            pluginId = pluginId.take(80),
                            name = name.ifBlank { pluginId }.take(36),
                            tagline = tagline.ifBlank { "来自外部深链的开源插件" }.take(120),
                            repoUrl = repoUrl.take(260),
                            mcpEndpointUrl = mcpUrl.take(260),
                        )
                    } else {
                        openPluginPlazaTrigger.value = true
                    }
                } else {
                    mainUiHandler.post {
                        runCatching {
                            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null && deepUri.scheme.equals("solbridge", ignoreCase = true)) {
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    val raw = deepUri.toString()
                    val parsedResult = ai.sol.next.bridge.SolDesktopBridgeManager.parsePairingUriV2(raw)
                    val parsed = parsedResult.getOrNull()
                    if (parsed != null) {
                        pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.DesktopBridgePair(
                            rawUri = raw,
                            machineName = parsed.machineName,
                            lanUrl = parsed.lanUrl,
                            relayUrl = parsed.relayUrl,
                            roomId = parsed.roomId,
                        )
                    } else {
                        val errMsg = parsedResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                            ?: "电脑配对深链格式无效，已拦截"
                        mainUiHandler.post {
                            runCatching {
                                android.widget.Toast.makeText(app, errMsg, android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    mainUiHandler.post {
                        runCatching {
                            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null &&
                (deepUri.scheme.equals("ccswitch", ignoreCase = true) ||
                    (deepUri.scheme.equals("solnext", ignoreCase = true) && deepUri.host.equals("v1", ignoreCase = true)))
            ) {
                val raw = deepUri.toString()
                val imported = ai.sol.next.core.net.SolProviderGateway.parseCcSwitchImport(raw)
                if (imported != null) {
                    pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.ModelProviderImport(
                        rawUri = raw,
                        displayName = imported.displayName,
                        baseUrl = imported.baseUrl,
                        modelId = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(imported.modelId.ifBlank { "deepseek-flash" }, imported.baseUrl),
                        apiKey = imported.apiKey,
                        protocol = imported.protocol,
                    )
                } else {
                    mainUiHandler.post {
                        runCatching {
                            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("模型导入深链格式无效，已拦截"), android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null &&
                deepUri.scheme.equals("sol", ignoreCase = true) &&
                deepUri.host.equals("skill", ignoreCase = true)
            ) {
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    val raw = deepUri.toString()
                    val title = deepUri.getQueryParameter("title")?.trim().orEmpty()
                    val prompt = deepUri.getQueryParameter("prompt")?.trim().orEmpty()
                    val subtitle = deepUri.getQueryParameter("subtitle")?.trim().orEmpty().ifBlank { "社区分享技能配方" }
                    if (title.isNotBlank() && prompt.isNotBlank()) {
                        pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.SkillRecipeImport(
                            rawUri = raw,
                            title = title.take(40),
                            subtitle = subtitle.take(80),
                            promptPreview = prompt.take(260),
                        )
                    } else {
                        mainUiHandler.post {
                            runCatching {
                                android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("技能配方深链缺少 title 或 prompt 参数"), android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    mainUiHandler.post {
                        runCatching {
                            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null &&
                (deepUri.scheme.equals("solnext", ignoreCase = true) || deepUri.scheme.equals("sol", ignoreCase = true)) &&
                (deepUri.host.equals("run", ignoreCase = true) || deepUri.host.equals("car", ignoreCase = true))
            ) {
                val host = deepUri.host.orEmpty().lowercase()
                val gatePassed = SolPermissionBootstrap.isStartupGatePassed(this, app)
                val q = (deepUri.getQueryParameter("q")
                    ?: deepUri.getQueryParameter("prompt")
                    ?: deepUri.getQueryParameter("command")
                    ?: deepUri.getQueryParameter("text")).orEmpty().trim()
                val token = deepUri.getQueryParameter("token").orEmpty().trim()
                val speak = deepUri.getQueryParameter("speak")?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
                val mode = if (host == "car") "car" else deepUri.getQueryParameter("mode").orEmpty().ifBlank { "auto" }
                // Security P0: browsable deep links are untrusted external callers -> MUST enforce isLoopback = false!
                val allowed = gatePassed &&
                    app.externalApi.isEnabled() &&
                    app.externalApi.verifyToken(token, isLoopback = false)
                if (host == "car" && q.isBlank()) {
                    if (allowed) {
                        app.appScope.launch(Dispatchers.IO) {
                            val msg = ai.sol.next.auto.SolCarAutoConnectEngine.autoConnectBestCarLink(
                                app,
                                app,
                                reason = "深链一键连接车机",
                            )
                            mainUiHandler.post {
                                runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show() }
                            }
                        }
                    } else {
                        val hint = if (!gatePassed) {
                            "请先完成账号登录与必要权限设置"
                        } else {
                            "未授权的车机深链连接请求已拦截（需先开启外部接口并携带有效令牌）"
                        }
                        mainUiHandler.post {
                            runCatching {
                                android.widget.Toast.makeText(app, hint, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else if (q.isNotBlank() && allowed) {
                    app.externalApi.dispatchExternalCommand(
                        req = ai.sol.next.bridge.SolExternalApiBridge.ExternalRunRequest(
                            query = q,
                            mode = mode,
                            sync = false,
                            speak = speak,
                        ),
                        source = "Deep Link",
                    )
                } else if (q.isNotBlank()) {
                    // Safely prefill composer for user review instead of executing untrusted browsable deep links!
                    incomingIntent.value = q
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null && deepUri.scheme.equals("solnext", ignoreCase = true) && deepUri.host.equals("auth", ignoreCase = true)) {
                val seg = deepUri.pathSegments.firstOrNull()?.lowercase().orEmpty()
                if (seg == "model-openrouter") {
                    val oauthErr = (deepUri.getQueryParameter("error_description")
                        ?: deepUri.getQueryParameter("error")).orEmpty().trim()
                    val code = deepUri.getQueryParameter("code").orEmpty().trim()
                    if (oauthErr.isNotBlank() || code.isBlank()) {
                        val msg = if (oauthErr.isNotBlank()) {
                            "${ai.sol.next.i18n.SolLabels.show("OpenRouter 授权失败")}：$oauthErr"
                        } else {
                            ai.sol.next.i18n.SolLabels.show("OpenRouter 授权回调缺少有效授权码")
                        }
                        mainUiHandler.post {
                            runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show() }
                        }
                    } else {
                        app.appScope.launch(Dispatchers.IO) {
                            val exchanged = app.subscriptionOAuth.exchangeOpenRouterPkceCode(code)
                            if (exchanged.ok && exchanged.apiKey.isNotBlank()) {
                                val existingOr = app.settings.customModelProfiles.value.firstOrNull {
                                    it.subscriptionProvider.equals("openrouter", ignoreCase = true) ||
                                        it.baseUrl.contains("openrouter.ai", ignoreCase = true)
                                }
                                val saved = if (existingOr != null) {
                                    app.settings.updateCustomModelProfile(
                                        profileId = existingOr.id,
                                        displayName = exchanged.providerName.ifBlank { existingOr.displayName },
                                        baseUrl = exchanged.baseUrl,
                                        modelId = exchanged.defaultModel.ifBlank { existingOr.modelId },
                                        apiKey = exchanged.apiKey,
                                        effort = existingOr.effort.ifBlank { ai.sol.next.settings.defaultChatEffort },
                                        authMode = "subscription_oauth",
                                        subscriptionProvider = "openrouter",
                                        activateNow = true,
                                    )
                                } else {
                                    app.settings.addCustomModelProfile(
                                        displayName = exchanged.providerName,
                                        baseUrl = exchanged.baseUrl,
                                        modelId = exchanged.defaultModel,
                                        apiKey = exchanged.apiKey,
                                        effort = ai.sol.next.settings.defaultChatEffort,
                                        activateNow = true,
                                        authMode = "subscription_oauth",
                                        subscriptionProvider = "openrouter",
                                    )
                                }
                                if (saved != null) {
                                    runCatching {
                                        app.activeManagedModel()?.let(app::clearManagedModel)
                                        app.ccSwitch.upsertProfile(
                                            id = "settings_${saved.id}",
                                            name = saved.displayName,
                                            kind = saved.protocol,
                                            category = "all",
                                            baseUrl = saved.baseUrl,
                                            protocol = saved.protocol,
                                            apiKey = saved.apiKey,
                                            chatModel = saved.modelId,
                                            imageModel = null,
                                            videoModel = null,
                                            activateFor = "chat",
                                        )
                                    }
                                }
                            }
                            mainUiHandler.post {
                                runCatching {
                                    android.widget.Toast.makeText(
                                        app,
                                        ai.sol.next.i18n.SolLabels.show(exchanged.message),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    }
                } else if (seg == "mcp-oauth") {
                    val code = deepUri.getQueryParameter("code").orEmpty()
                    val state = deepUri.getQueryParameter("state").orEmpty()
                    val err = deepUri.getQueryParameter("error").orEmpty()
                    app.appScope.launch(Dispatchers.IO) {
                        val exchanged = ai.sol.next.core.plugins.SolRemoteMcpOAuthClient.exchangeAuthorizationCode(
                            code = code,
                            state = state,
                            error = err,
                        )
                        val finalMsg = if (exchanged.ok && exchanged.accessToken.isNotBlank()) {
                            val (_, syncMsg) = app.mcpA2aStore.addAndSyncMcpServer(
                                name = exchanged.serviceName,
                                endpointUrl = exchanged.endpointUrl,
                                bearerToken = exchanged.accessToken,
                            )
                            syncMsg
                        } else {
                            exchanged.message
                        }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            runCatching {
                                android.widget.Toast.makeText(app, finalMsg, android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    app.appScope.launch(Dispatchers.IO) {
                        val res = app.auth.handleOAuthCallbackUri(deepUri)
                        if (res != null) {
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    android.widget.Toast.makeText(app, res.message, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
                intent.data = null
                consumed = true
            }
        }
        runCatching {
            val verifiedInternal = verifyInternalIntentToken(this, intent)
            if (intent.getBooleanExtra(EXTRA_NEW_CHAT, false)) {
                if (verifiedInternal && SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    app.conversations.createNewThread()
                }
                intent.removeExtra(EXTRA_NEW_CHAT)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_VIRTUAL_PHONE, false)) {
                if (verifiedInternal && SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    requestedTab.value = SolTab.TASKS
                    app.session.setVirtualPhoneExpanded(true)
                }
                intent.removeExtra(EXTRA_OPEN_VIRTUAL_PHONE)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_CALLS, false)) {
                openCallsTrigger.value = true
                intent.removeExtra(EXTRA_OPEN_CALLS)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_STAR_PET, false)) {
                openStarPetTrigger.value = true
                intent.removeExtra(EXTRA_OPEN_STAR_PET)
                consumed = true
            }
            // Explicit navigation from Sol Next Mirror. A panel name never starts a task
            // and can carry no prompt, attachment, approval, account or device selection.
            if (intent.hasExtra("sol_mirror_panel")) {
                val target = intent.getStringExtra("sol_mirror_panel")
                if (target != null && (target in setOf("desk", "screens", "results", "followups", "codex", "duty") ||
                    (verifiedInternal && target.startsWith("assist/") && target.substringAfter('/') in ai.sol.next.assist.AssistCatalog.byId))) {
                    mirrorPanelRequest.value = target
                }
                intent.removeExtra("sol_mirror_panel")
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_DESKTOP_CLI, false)) {
                openDesktopCliTrigger.value = true
                intent.removeExtra(EXTRA_OPEN_DESKTOP_CLI)
                consumed = true
            }
            val openMiniAppId = intent.getStringExtra("sol_open_miniapp_id")?.trim().orEmpty()
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && openMiniAppId.isNotEmpty()) {
                if (verifiedInternal &&
                    SolPermissionBootstrap.isStartupGatePassed(this, app) &&
                    app.miniAppStore.hasInstalledMiniApp(openMiniAppId)
                ) {
                    app.miniAppStore.requestOpenMiniApp(openMiniAppId)
                }
                intent.removeExtra("sol_open_miniapp_id")
                consumed = true
            }
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && intent.getBooleanExtra(EXTRA_OPEN_VOICE_LIVE, false)) {
                if (verifiedInternal && SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    requestedTab.value = SolTab.VOICE_LIVE
                    if (!app.liveVoice.state.value.active) {
                        toggleVoice()
                    }
                }
                intent.removeExtra(EXTRA_OPEN_VOICE_LIVE)
                consumed = true
            }
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && intent.getBooleanExtra(EXTRA_SCREEN_RADAR, false)) {
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    if (verifiedInternal) {
                        requestedTab.value = SolTab.CHAT
                        app.session.runScreenTranslateOrSummary(translate = false)
                    } else {
                        // Security fix (Codex #2 P0 #1): exported Activity must NEVER silently capture
                        // another app's screen and submit it to an LLM without explicit user confirmation.
                        pendingScreenRadarConfirm.value = true
                    }
                }
                intent.removeExtra(EXTRA_SCREEN_RADAR)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_TASK_MODE, false)) {
                incomingTaskMode.value = true
                intent.removeExtra(EXTRA_TASK_MODE)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_OTA_POPUP, false)) {
                (application as? SolNextApp)?.otaManager?.reopenUpdatePopup()
                intent.removeExtra(EXTRA_OPEN_OTA_POPUP)
                consumed = true
            }
            val tabExtra = intent.getStringExtra(EXTRA_OPEN_TAB)?.trim().orEmpty()
            if (tabExtra.isNotEmpty()) {
                val mappedTab = when (tabExtra) {
                    TAB_TASKS -> SolTab.TASKS
                    TAB_CALL -> SolTab.CALL
                    TAB_SETTINGS -> SolTab.SETTINGS
                    TAB_PERSONAL_TWIN -> SolTab.CHAT
                    TAB_BRAIN_COCKPIT -> SolTab.TASKS
                    TAB_CONTROL -> SolTab.CONTROL
                    else -> SolTab.CHAT
                }
                requestedTab.value = mappedTab
                if (mappedTab == SolTab.TASKS) {
                    incomingTaskMode.value = true
                }
                intent.removeExtra(EXTRA_OPEN_TAB)
                consumed = true
            }
            if (ai.sol.next.BuildConfig.DEBUG && !ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                val selfTestWav = intent.getStringExtra(EXTRA_NEURAL_SELF_TEST_WAV)?.trim().orEmpty()
                if (selfTestWav.isNotEmpty()) {
                    app.appScope.launch(Dispatchers.IO) {
                        val ok = runCatching { app.liveVoice.runLocalNeuralSelfTest(selfTestWav).isNotBlank() }
                            .getOrDefault(false)
                        android.util.Log.d("SolNeuralSelfTest", "debug_self_test_completed ok=$ok")
                    }
                    intent.removeExtra(EXTRA_NEURAL_SELF_TEST_WAV)
                    consumed = true
                }
            } else if (intent.hasExtra(EXTRA_NEURAL_SELF_TEST_WAV)) {
                intent.removeExtra(EXTRA_NEURAL_SELF_TEST_WAV)
                consumed = true
            }
            val sharedUris = extractSharedUris(intent)
            if (sharedUris.isNotEmpty()) {
                incomingSharedUrisEvent.value = SharedUrisEvent(
                    id = nextSharedUrisEventId.getAndIncrement(),
                    uris = sharedUris,
                )
                intent.removeExtra(Intent.EXTRA_STREAM)
                runCatching { intent.clipData = null }
                if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
                    intent.action = Intent.ACTION_MAIN
                }
                consumed = true
            }
            val explicit = intent.getStringExtra(EXTRA_INITIAL_INTENT)?.trim().orEmpty()
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            val text = explicit.ifEmpty { shared }.take(8_000)
            if (text.isNotEmpty()) {
                incomingIntent.value = text
                intent.removeExtra(EXTRA_INITIAL_INTENT)
                intent.removeExtra(Intent.EXTRA_TEXT)
                if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
                    intent.action = Intent.ACTION_MAIN
                }
                consumed = true
            } else if (sharedUris.isEmpty() && intent.getBooleanExtra(EXTRA_VOICE_TRIGGER, false)) {
                if (verifiedInternal) {
                    if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                        toggleVoice()
                    } else {
                        android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                intent.removeExtra(EXTRA_VOICE_TRIGGER)
                consumed = true
            }
            if (intent.hasExtra(EXTRA_INTERNAL_NONCE)) {
                intent.removeExtra(EXTRA_INTERNAL_NONCE)
                consumed = true
            }
        }
        if (consumed) {
            runCatching { setIntent(intent) }
        }
    }

    private fun extractSharedUris(intent: Intent): List<Uri> {
        val action = intent.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val found = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            val single = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                runCatching { intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()
            } else {
                @Suppress("DEPRECATION")
                runCatching { intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) }.getOrNull()
            }
            if (single != null) found.add(single)
        } else {
            val list = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                runCatching { intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()
            } else {
                @Suppress("DEPRECATION")
                runCatching { intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) }.getOrNull()
            }
            list?.forEach { if (it != null) found.add(it) }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { found.add(it) }
            }
        }
        if(found.size>8) android.widget.Toast.makeText(this,
            ai.sol.next.i18n.SolLabels.show("一次共享最多读取 8 项，另有 ${found.size-8} 项未加入，请分批共享"),
            android.widget.Toast.LENGTH_LONG).show()
        return found.take(8).toList()
    }

    private fun toggleVoice() {
        val app = (application as? SolNextApp) ?: return
        if (!SolPermissionBootstrap.isStartupGatePassed(this, app)) {
            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            if (isMicPermanentlyDenied()) {
                openAppSettingsWithHint()
                return
            }
            pendingDuplexRequest = false
            lastRuntimePermLaunchAtMs = android.os.SystemClock.uptimeMillis()
            runCatching { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
                .onFailure { openAppSettingsWithHint() }
            return
        }
        app.liveVoice.toggleOrbVoice()
    }

    private fun toggleContinuousDuplex() {
        val app = (application as? SolNextApp) ?: return
        if (!SolPermissionBootstrap.isStartupGatePassed(this, app)) {
            android.widget.Toast.makeText(app, ai.sol.next.i18n.SolLabels.show("请先完成账号登录与必要权限设置"), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            if (isMicPermanentlyDenied()) {
                openAppSettingsWithHint()
                return
            }
            pendingDuplexRequest = true
            lastRuntimePermLaunchAtMs = android.os.SystemClock.uptimeMillis()
            runCatching { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
                .onFailure { openAppSettingsWithHint() }
            return
        }
        app.liveVoice.toggleContinuousDuplex()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val action = ev.actionMasked
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
            mobileStartup.onInput()
            val refresh = mobileTouchRefresh
            if (refresh != null) refresh.onTouch(action)
            else when (action) {
                android.view.MotionEvent.ACTION_DOWN -> pendingMobileTouch = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> pendingMobileTouch = false
            }
        } else if (action == android.view.MotionEvent.ACTION_DOWN) {
            touchBoostActive.value = true
            mainUiHandler.removeCallbacks(releaseTouchBoostRunnable)
        } else if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            mainUiHandler.removeCallbacks(releaseTouchBoostRunnable)
            mainUiHandler.postDelayed(releaseTouchBoostRunnable, TOUCH_BOOST_HOLD_MS)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            pendingMobileTouch = false
            mobileTouchRefresh?.cancelGesture()
        } else if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
            (application as? SolNextApp)?.let { app ->
                ai.sol.next.canvas.orbit.SolImeFocusHelper.recoverPendingWebImeOnWindowFocus(app)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        (application as? SolNextApp)?.let { app ->
            ai.sol.next.i18n.SolLanguage.bindContext(app)
            reconcileExternalOsAppLocale(app)
        }
        ai.sol.next.i18n.SolLanguage.notifySystemLocaleChanged()
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) mobileTouchRefresh?.refreshDisplay()
        else configureGpuWindowAndTouchBoost()
    }

    private fun configureGpuWindowAndTouchBoost() {
        runCatching {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                runCatching {
                    // Disable Android 15/16 frameRateBoostOnTouch on codex go mobile:
                    // prevents 60Hz<->120Hz mode thrashing on every tap/scroll in Chromium WebView.
                    window.frameRateBoostOnTouchEnabled = !ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
                }
            }
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                runCatching {
                    val lp = window.attributes
                    val setter = lp.javaClass.methods.firstOrNull {
                        it.name == "setFrameRateBoostOnTouchEnabled" && it.parameterTypes.size == 1
                    }
                    if (setter != null) {
                        setter.invoke(lp, true)
                        window.attributes = lp
                    }
                }
            }
            // Never lock preferredDisplayModeId permanently (preserves LTPO idle power savings)
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0) {
                lp.preferredDisplayModeId = 0
                window.attributes = lp
            }
        }
        runCatching {
            ai.sol.next.os.SolAdpfEngine.registerHotThread(android.os.Process.myTid())
        }
    }

    /**
     * Adaptive 144Hz Active Boost:
     * - Detects the display's max native refresh rate (capped at 144Hz) matching current physical resolution.
     * - Leaves refresh rate selection to the OS between gestures and under thermal constraints.
     */
    private fun applyAdaptiveRefreshRate(activeBoost: Boolean) {
        runCatching {
            val power = getSystemService(android.os.PowerManager::class.java)
            val targetHz = if (activeBoost && !power.isPowerSaveMode &&
                power.currentThermalStatus < android.os.PowerManager.THERMAL_STATUS_MODERATE) {
                val disp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    display
                } else {
                    @Suppress("DEPRECATION")
                    windowManager.defaultDisplay
                }
                val bestHz = if (disp != null) {
                    val cur = disp.mode
                    disp.supportedModes
                        .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                        .maxOfOrNull { it.refreshRate }
                        ?.coerceAtMost(MAX_ADAPTIVE_REFRESH_HZ)
                        ?: 0f
                } else {
                    0f
                }
                if (bestHz > 60f) bestHz else 0f
            } else {
                0f
            }
            if (kotlin.math.abs(lastAppliedRefreshRateHz - targetHz) < 0.5f) return@runCatching
            lastAppliedRefreshRateHz = targetHz
            val lp = window.attributes
            lp.preferredDisplayModeId = 0
            lp.preferredRefreshRate = targetHz
            window.attributes = lp
        }
    }

    private fun resolveFirstSupportedOsLocale(localeList: android.os.LocaleList): ai.sol.next.i18n.SolLanguage? {
        for (i in 0 until localeList.size()) {
            val loc = localeList.get(i) ?: continue
            ai.sol.next.i18n.SolLanguage.resolveFromLocale(loc)?.let { return it }
        }
        return null
    }

    /**
     * Reconciles external Android 13+ per-app language changes made in Android Settings so
     * initialization/resume adopts the external OS choice instead of overwriting it with stale prefs.
     */
    private fun reconcileExternalOsAppLocale(app: SolNextApp) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val lm = getSystemService(android.app.LocaleManager::class.java) ?: return@runCatching
            val prefs = getSharedPreferences(PREF_LOCALE_SYNC, MODE_PRIVATE)
            val osLocales = lm.applicationLocales
            val osTags = osLocales.toLanguageTags()
            val hasSyncedBefore = prefs.contains(KEY_LAST_SYNCED_OS_APP_LOCALES)
            val lastSyncedOsTags = if (hasSyncedBefore) prefs.getString(KEY_LAST_SYNCED_OS_APP_LOCALES, "") ?: "" else null

            if (lastSyncedOsTags == null) {
                // First run after install/upgrade: if Android Settings already has a per-app locale set, adopt it
                // and enqueue the exact same Web/config.toml sync pipeline used by the in-app picker.
                if (osTags.isNotEmpty()) {
                    val externalLang = resolveFirstSupportedOsLocale(osLocales)
                    if (externalLang != null) {
                        val capturedUid = app.auth.account.value?.uid?.takeIf { it.isNotBlank() }
                        if (app.settings.appLanguage.value != externalLang.code) {
                            app.settings.setAppLanguage(externalLang.code)
                        }
                        ai.sol.next.bridge.SolEmbeddedAgentRuntime.enqueueAppLanguageSync(app, externalLang.code, capturedUid)
                    }
                    prefs.edit().putString(KEY_LAST_SYNCED_OS_APP_LOCALES, osTags).apply()
                }
                return@runCatching
            }

            if (osTags != lastSyncedOsTags) {
                val desiredCode = if (osLocales.isEmpty) {
                    ai.sol.next.i18n.SolLanguage.AUTO_CODE
                } else {
                    resolveFirstSupportedOsLocale(osLocales)?.code ?: ai.sol.next.i18n.SolLanguage.AUTO_CODE
                }
                val capturedUid = app.auth.account.value?.uid?.takeIf { it.isNotBlank() }
                if (app.settings.appLanguage.value != desiredCode) {
                    app.settings.setAppLanguage(desiredCode)
                }
                ai.sol.next.bridge.SolEmbeddedAgentRuntime.enqueueAppLanguageSync(app, desiredCode, capturedUid)
                prefs.edit().putString(KEY_LAST_SYNCED_OS_APP_LOCALES, osTags).apply()
            }
        }
    }

    /**
     * Syncs Android OS `LocaleManager.applicationLocales` (API 33+) when user changes app language in-app.
     * Deliberately NEVER mutates `Locale.setDefault(...)` so Auto resolution is never polluted.
     */
    private fun syncOsLocaleForAppLanguage(savedLanguageCode: String) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val app = application as? SolNextApp
            if (app != null) {
                reconcileExternalOsAppLocale(app)
                // Re-read after reconciliation in case an external Android Settings change won.
                val currentSaved = app.settings.appLanguage.value
                if (currentSaved != savedLanguageCode) return@runCatching
            }
            val isAuto = savedLanguageCode.isBlank() ||
                savedLanguageCode.equals(ai.sol.next.i18n.SolLanguage.AUTO_CODE, ignoreCase = true)
            val resolved = ai.sol.next.i18n.SolI18n.resolveForContext(this, savedLanguageCode)
            val lm = getSystemService(android.app.LocaleManager::class.java) ?: return@runCatching
            val currentOsLocales = lm.applicationLocales
            val currentOsLang = if (currentOsLocales.isEmpty) null else resolveFirstSupportedOsLocale(currentOsLocales)
            val desiredLang = if (isAuto) null else resolved
            val prefs = getSharedPreferences(PREF_LOCALE_SYNC, MODE_PRIVATE)
            if (isAuto) {
                if (!currentOsLocales.isEmpty) {
                    lm.applicationLocales = android.os.LocaleList.getEmptyLocaleList()
                }
            } else if (currentOsLang != desiredLang) {
                lm.applicationLocales = android.os.LocaleList.forLanguageTags(resolved.bcp47Tag)
            }
            prefs.edit().putString(KEY_LAST_SYNCED_OS_APP_LOCALES, lm.applicationLocales.toLanguageTags()).apply()
        }
    }

    // Some WebView/IME combinations consume shortcuts before View.OnKeyListener.
    // Install the handler only while the foreground desktop workspace owns it.
    internal var desktopKeyHandler: ((android.view.KeyEvent) -> Boolean)? = null

    override fun dispatchKeyShortcutEvent(event: android.view.KeyEvent): Boolean =
        desktopKeyHandler?.invoke(event) == true || super.dispatchKeyShortcutEvent(event)

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val solApp = application as? SolNextApp
        if (solApp != null && solApp.playbackStopGuard.handleHardwareKeyEvent(event)) {
            return true
        }
        return desktopKeyHandler?.invoke(event) == true || super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        mobileTouchRefresh?.close()
        mobileTouchRefresh = null
        pendingMobileTouch = false
        mainUiHandler.removeCallbacks(releaseTouchBoostRunnable)
        val app = application as? SolNextApp
        // Unconditionally clear capture hook so rotating/recreating Activity never leaks this instance!
        runCatching { app?.session?.setBackgroundForCaptureHook(null) }
        if (!isChangingConfigurations) {
            val turn = app?.session?.liveTurn?.value
            val activePhoneTask = turn != null && turn.active && !turn.conversational
            if (!activePhoneTask) {
                runCatching { app?.stopLiveVoiceIfInitialized() }
            }
        }
        super.onDestroy()
    }
}
