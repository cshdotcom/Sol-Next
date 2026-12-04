/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.ui.theme.SolKeyboardDismissArea
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.solAnimationsOff
import ai.sol.next.ui.theme.solSystemBarsFor
import ai.sol.next.voice.SolLiveVoiceEngine
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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

        const val TAB_CHAT = "chat"
        const val TAB_TASKS = "tasks"
        const val TAB_CALL = "call"
        const val TAB_SETTINGS = "settings"
        const val TAB_PERSONAL_TWIN = "personal_twin"
        const val TAB_BRAIN_COCKPIT = "brain_cockpit"
        const val TAB_CONTROL = "control"

        private const val PREF_PERM_UX = "sol_perm_ux_v1"
        private const val KEY_MIC_REQUESTED_ONCE = "mic_requested_once"
        private const val KEY_RUNTIME_REQUESTED_PREFIX = "rt_perm_req_"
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
    private val openDesktopCliTrigger = mutableStateOf(false)
    private val permissionRefreshTick = mutableIntStateOf(0)
    private var pendingDuplexRequest = false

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
            if (elapsed in 0L..350L && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)) {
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
        if (results.isNotEmpty() &&
            results.values.none { it } &&
            elapsed in 0L..350L &&
            results.keys.all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
        ) {
            openAppSettingsWithHint()
        }
    }

    /**
     * Requests `POST_NOTIFICATIONS` (Android 13+) and `ACCESS_LOCAL_NETWORK` (Android 17+)
     * before opening Wireless Debugging so both the zero-switch pairing notification and
     * local-network mDNS port discovery work immediately.
     */
    private val wirelessPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        markRuntimePermissionsRequested(results.keys)
        permissionRefreshTick.intValue += 1
        (application as? SolNextApp)?.wirelessAdb?.startAutoPairingAndOpenSettings(this)
    }

    /** Routes Google login directly through the real browser OAuth 2.0 flow with persisted anti-CSRF state. */
    private fun launchGoogleOAuthInBrowser(onFallbackToManual: () -> Unit = {}) {
        val app = (application as? SolNextApp) ?: run {
            onFallbackToManual()
            return
        }
        app.appScope.launch(Dispatchers.IO) {
            val res = app.auth.startSocialOAuth(
                this@SolCanvasActivity,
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableMaxRefreshRateAndGpuWindow()
        runCatching { ai.sol.next.ui.theme.SolOpticsThemeEngine.hydrateEyeCareWarmth(this) }
        runCatching { ai.sol.next.pet.SolDynamicIslandPrefs.hydrate(this) }
        consumeIntent(intent)
        val app = application as SolNextApp

        setContent {
            val themeMode by app.settings.themeMode.collectAsState()
            val appLanguage by app.settings.appLanguage.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val isDark = when (themeMode) {
                "light" -> false
                "dark" -> true
                else -> systemDark
            }
            val reduceMotion = remember { solAnimationsOff(this@SolCanvasActivity) }
            var statusBarLightIcons by remember { mutableStateOf(false) }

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

            LaunchedEffect(Unit) {
                app.liveVoice.state
                    .map { it.systemVoiceSheetRequest }
                    .distinctUntilChanged()
                    .collect { token -> launchSystemVoiceSheet(token) }
            }

            LaunchedEffect(statusBarLightIcons) {
                // White status-bar icons ONLY on Screen 1 Dawn sky with drawer closed; dark on every pearl screen & drawer!
                solSystemBarsFor(dark = statusBarLightIcons)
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
                            onConsumeOpenDesktopCli = { openDesktopCliTrigger.value = false },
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

    override fun onStart() {
        super.onStart()
        val app = (application as? SolNextApp) ?: return
        app.session.setAppForeground(true)
        bindCaptureHook(app)
        permissionRefreshTick.intValue += 1
        app.calls.refreshReadiness(probeShellAudio = false)
        // Non-blocking: extraFacts are resolved off the UI thread inside perceptionExecutor!
        app.personalPerception.refreshLivePerceptionAsync()
    }

    override fun onResume() {
        super.onResume()
        enableMaxRefreshRateAndGpuWindow()
        val app = (application as? SolNextApp) ?: return
        bindCaptureHook(app)
        permissionRefreshTick.intValue += 1
        app.otaManager.onHostActivityResumed(this)
        app.wirelessAdb.refreshEnvironmentStatus()
        ai.sol.next.voice.SolWakeWordService.sync(this, app.realtimeVoicePrefs.state.value.wakeWordEnabled)
        if (!app.bgHelper.connected.value) {
            app.appScope.launch(Dispatchers.IO) {
                if (runCatching { app.bgHelper.ping() }.getOrDefault(false)) {
                    runCatching { app.permissionGuardian.checkAndHealOnce() }
                }
            }
        } else {
            app.appScope.launch(Dispatchers.IO) {
                runCatching { app.permissionGuardian.checkAndHealOnce() }
            }
        }
    }

    override fun onStop() {
        val app = application as? SolNextApp
        if (app != null) {
            app.session.setAppForeground(false)
            // Stop idle voice when leaving the app, UNLESS a real phone task is actively executing
            // (preserves "边语音边执行任务" when main-screen automation momentarily backgrounds Sol Next!)
            if (!awaitingVoiceSheetResult && !isChangingConfigurations) {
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
                "权限弹窗已被系统限制，请在「应用信息 › 权限」中开启",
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
        markRuntimePermissionsRequested(askable)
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
        markRuntimePermissionsRequested(askable)
        lastRuntimePermLaunchAtMs = android.os.SystemClock.uptimeMillis()
        runCatching { allRuntimePermissionsLauncher.launch(askable.toTypedArray()) }
            .onFailure { openAppSettingsWithHint() }
    }

    private fun requestNotificationsAndStartWirelessPairing() {
        val app = (application as? SolNextApp) ?: return
        val missing = SolPermissionBootstrap.missingWirelessAdbPermissions(this)
        if (missing.isNotEmpty()) {
            markRuntimePermissionsRequested(missing)
            runCatching { wirelessPermissionsLauncher.launch(missing.toTypedArray()) }
                .onFailure { app.wirelessAdb.startAutoPairingAndOpenSettings(this) }
        } else {
            app.wirelessAdb.startAutoPairingAndOpenSettings(this)
        }
    }

    private fun consumeIntent(intent: Intent?) {
        if (intent == null) return
        val app = (application as? SolNextApp) ?: return
        var consumed = false
        runCatching {
            val deepUri = intent.data
            if (deepUri != null &&
                deepUri.scheme.equals("solnext", ignoreCase = true) &&
                deepUri.host.equals("friend", ignoreCase = true)
            ) {
                val via = if (intent.action == android.nfc.NfcAdapter.ACTION_NDEF_DISCOVERED) "nfc" else "link"
                val added = app.socialPlaza.handleIncomingFriendUri(deepUri.toString(), via = via)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching {
                        val msg = if (added != null) "🎉 碰一碰交友成功：${added.displayName} (${added.handle})" else "好友名片链接格式无效"
                        android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null && deepUri.scheme.equals("solbridge", ignoreCase = true)) {
                val raw = deepUri.toString()
                val parsed = ai.sol.next.core.bridge.SolDesktopE2eeCrypto.parsePairingUri(raw)
                if (parsed != null) {
                    pendingDeepLinkConfirm.value = SolPendingDeepLinkConfirm.DesktopBridgePair(
                        rawUri = raw,
                        machineName = parsed.machineName,
                        lanUrl = parsed.lanUrl,
                        relayUrl = parsed.relayUrl,
                        roomId = parsed.roomId,
                    )
                } else {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching {
                            android.widget.Toast.makeText(app, "电脑配对深链格式无效，已拦截", android.widget.Toast.LENGTH_LONG).show()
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
                        modelId = imported.modelId.ifBlank { "deepseek-chat" },
                        apiKey = imported.apiKey,
                        protocol = imported.protocol,
                    )
                } else {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching {
                            android.widget.Toast.makeText(app, "模型导入深链格式无效，已拦截", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null &&
                deepUri.scheme.equals("sol", ignoreCase = true) &&
                deepUri.host.equals("skill", ignoreCase = true)
            ) {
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
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching {
                            android.widget.Toast.makeText(app, "技能配方深链缺少 title 或 prompt 参数", android.widget.Toast.LENGTH_LONG).show()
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
                val q = (deepUri.getQueryParameter("q")
                    ?: deepUri.getQueryParameter("prompt")
                    ?: deepUri.getQueryParameter("command")
                    ?: deepUri.getQueryParameter("text")).orEmpty().trim()
                val token = deepUri.getQueryParameter("token").orEmpty().trim()
                val speak = deepUri.getQueryParameter("speak")?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
                val mode = if (host == "car") "car" else deepUri.getQueryParameter("mode").orEmpty().ifBlank { "auto" }
                val allowed = app.externalApi.isEnabled() && app.externalApi.verifyToken(token, isLoopback = true)
                if (host == "car" && q.isBlank()) {
                    app.appScope.launch(Dispatchers.IO) {
                        val msg = ai.sol.next.auto.SolCarAutoConnectEngine.autoConnectBestCarLink(
                            this@SolCanvasActivity,
                            app,
                            reason = "深链一键连接车机",
                        )
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show() }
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
                    // When external API is disabled, pre-fill or run in foreground chat visibly for safety
                    incomingIntent.value = q
                }
                intent.data = null
                consumed = true
            } else if (deepUri != null && deepUri.scheme.equals("solnext", ignoreCase = true) && deepUri.host.equals("auth", ignoreCase = true)) {
                val seg = deepUri.pathSegments.firstOrNull()?.lowercase().orEmpty()
                if (seg == "model-openrouter") {
                    val code = deepUri.getQueryParameter("code").orEmpty()
                    if (code.isNotBlank()) {
                        app.appScope.launch(Dispatchers.IO) {
                            val exchanged = app.subscriptionOAuth.exchangeOpenRouterPkceCode(code)
                            if (exchanged.ok && exchanged.apiKey.isNotBlank()) {
                                app.settings.addCustomModelProfile(
                                    displayName = exchanged.providerName,
                                    baseUrl = exchanged.baseUrl,
                                    modelId = exchanged.defaultModel,
                                    apiKey = exchanged.apiKey,
                                    effort = "low",
                                    activateNow = true,
                                    authMode = "subscription_oauth",
                                    subscriptionProvider = "openrouter",
                                )
                            }
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    android.widget.Toast.makeText(app, exchanged.message, android.widget.Toast.LENGTH_LONG).show()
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
            if (intent.getBooleanExtra(EXTRA_NEW_CHAT, false)) {
                app.conversations.createNewThread()
                intent.removeExtra(EXTRA_NEW_CHAT)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_VIRTUAL_PHONE, false)) {
                requestedTab.value = SolTab.TASKS
                app.session.setVirtualPhoneExpanded(true)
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
            if (intent.getBooleanExtra(EXTRA_OPEN_DESKTOP_CLI, false)) {
                openDesktopCliTrigger.value = true
                intent.removeExtra(EXTRA_OPEN_DESKTOP_CLI)
                consumed = true
            }
            val openMiniAppId = intent.getStringExtra("sol_open_miniapp_id")?.trim().orEmpty()
            if (openMiniAppId.isNotEmpty()) {
                app.miniAppStore.requestOpenMiniApp(openMiniAppId)
                intent.removeExtra("sol_open_miniapp_id")
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_VOICE_LIVE, false)) {
                requestedTab.value = SolTab.VOICE_LIVE
                if (SolPermissionBootstrap.isStartupGatePassed(this, app) && !app.liveVoice.state.value.active) {
                    toggleVoice()
                }
                intent.removeExtra(EXTRA_OPEN_VOICE_LIVE)
                consumed = true
            }
            if (intent.getBooleanExtra(EXTRA_SCREEN_RADAR, false)) {
                val nonce = intent.getStringExtra(EXTRA_INTERNAL_NONCE)?.trim().orEmpty()
                val verifiedInternal = nonce.isNotEmpty() && nonce == INTERNAL_PROCESS_NONCE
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
                intent.removeExtra(EXTRA_INTERNAL_NONCE)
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
            if (ai.sol.next.BuildConfig.DEBUG) {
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
                if (SolPermissionBootstrap.isStartupGatePassed(this, app)) {
                    toggleVoice()
                } else {
                    android.widget.Toast.makeText(app, "请先完成账号登录与必要权限设置", android.widget.Toast.LENGTH_SHORT).show()
                }
                intent.removeExtra(EXTRA_VOICE_TRIGGER)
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
        return found.take(8).toList()
    }

    private fun toggleVoice() {
        val app = (application as? SolNextApp) ?: return
        if (!SolPermissionBootstrap.isStartupGatePassed(this, app)) {
            android.widget.Toast.makeText(app, "请先完成账号登录与必要权限设置", android.widget.Toast.LENGTH_SHORT).show()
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
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        app.liveVoice.toggleOrbVoice()
    }

    private fun toggleContinuousDuplex() {
        val app = (application as? SolNextApp) ?: return
        if (!SolPermissionBootstrap.isStartupGatePassed(this, app)) {
            android.widget.Toast.makeText(app, "请先完成账号登录与必要权限设置", android.widget.Toast.LENGTH_SHORT).show()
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
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        app.liveVoice.toggleContinuousDuplex()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        enableMaxRefreshRateAndGpuWindow()
    }

    private fun enableMaxRefreshRateAndGpuWindow() {
        runCatching {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { window.frameRateBoostOnTouchEnabled = true }
            }
            val disp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            }
            if (disp != null) {
                val cur = disp.mode
                val best = disp.supportedModes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null && best.refreshRate > 60f) {
                    val lp = window.attributes
                    lp.preferredDisplayModeId = best.modeId
                    lp.preferredRefreshRate = best.refreshRate
                    window.attributes = lp
                }
            }
        }
        runCatching {
            ai.sol.next.os.SolAdpfEngine.registerHotThread(android.os.Process.myTid())
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val solApp = application as? SolNextApp
        if (solApp != null && solApp.playbackStopGuard.handleHardwareKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            val app = application as? SolNextApp
            runCatching { app?.session?.setBackgroundForCaptureHook(null) }
            val turn = app?.session?.liveTurn?.value
            val activePhoneTask = turn != null && turn.active && !turn.conversational
            if (!activePhoneTask) {
                runCatching { app?.liveVoice?.stop() }
            }
        }
        super.onDestroy()
    }
}
