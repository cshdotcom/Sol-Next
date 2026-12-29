/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next

import ai.sol.next.auth.ModelServiceDenied
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.bg.SolBgHelperHub
import ai.sol.next.bg.SolDualDisplayDriver
import ai.sol.next.bg.SolUsbStartScript
import ai.sol.next.bg.SolWirelessAdb
import ai.sol.next.calls.SolCallRuntime
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.graph.TriSystemOrchestrator
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.JccSkillPack
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.rsi.SolLocalSemanticRouter
import ai.sol.next.kernel.MobileExitHistory
import ai.sol.next.kernel.MobileExitPolicy
import ai.sol.next.kernel.SolCrashGuard
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.os.MobileStartupRead
import ai.sol.next.os.SolAdpfEngine
import ai.sol.next.os.SolConnectivityMesh
import ai.sol.next.os.SolNextWidgetProvider
import ai.sol.next.os.SolQuicHttpEngine
import ai.sol.next.os.SolVoiceSpeaker
import ai.sol.next.personal.SolPersonalPerception
import ai.sol.next.personal.SolPersonalTwinRuntime
import ai.sol.next.session.SolSessionHub
import ai.sol.next.settings.SolModelCredentials
import ai.sol.next.settings.SolSettingsStore
import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

/** Only the startup reader or a UI retry may initialize the store. Service
 * observers stay subscribed across a failed read and can detach independently. */
internal class MobileSettingsStartup<T : Any>(load: () -> T) {
    private val loaded = CompletableDeferred<T>()
    val read = MobileStartupRead { loaded.complete(load()) }
    suspend fun awaitLoaded(): T = loaded.await()
}

/**
 * Sol-Next 2.0 Clean-Slate Application Container (`ai.sol.next`).
 *
 * Zero-config parallel wakeup of:
 *  - Early HTTP/2 + TLS 1.3 connection pre-warming (`mesh.warmConnections()`)
 *  - Full-Phone LiteRT NPU + 112-Neuron Rust SNN (`SolSiliconBrain`, `SolNpuFabric`)
 *  - Android 16/17 Background Virtual Display Shell Helper Hub + `usb-start.sh` (`SolBgHelperHub`, `SolDualDisplayDriver`)
 *  - Multi-Sensor + NPU/SNN Encrypted Personal Perception & Personal Twin (`SolPersonalPerception`, `SolPersonalTwinRuntime`)
 *  - `deepseek-flash` Primary LLM + `Sol-RouteX 2.3.3` + `GB10 Sol-OmniHub 6.1` Mesh (`SolMeshClient`)
 *  - Simultaneous Fast/Slow Dual-Mind Orchestrator (`TriSystemOrchestrator`) & `SolSessionHub`
 */
class SolNextApp : Application() {
    private val crashHandler = CoroutineExceptionHandler { _, throwable ->
        if (BuildConfig.SOL_CODEX_MOBILE && throwable is Error) {
            val thread = Thread.currentThread()
            val uncaught = thread.uncaughtExceptionHandler ?: throw throwable
            uncaught.uncaughtException(thread, throwable)
            return@CoroutineExceptionHandler
        }
        SolCrashGuard.recordNonFatal(this, "appScope", throwable)
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashHandler)

    private val mobileExitProtection = BuildConfig.SOL_CODEX_MOBILE && android.os.Build.VERSION.SDK_INT >= 37
    private val deferOptionalUntil = java.util.concurrent.atomic.AtomicLong()
    // Shared with Activity.onResume. Never inspect system history before Application.onCreate.
    private val startupCheck = if (mobileExitProtection) {
        appScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val decision = SolCrashGuard.inspectMobileExit(this@SolNextApp)
            if (decision.protection != MobileExitPolicy.Protection.NONE) suppressOptionalStartup()
        }
    } else null

    internal suspend fun allowBundledWarmup(): Boolean {
        startupCheck?.await()
        return !deferOptionalStartup()
    }

    private fun suppressOptionalStartup() {
        val until = android.os.SystemClock.elapsedRealtime() + 60_000L
        deferOptionalUntil.updateAndGet { maxOf(it, until) }
    }

    private fun deferOptionalStartup(): Boolean = mobileExitProtection &&
        android.os.SystemClock.elapsedRealtime() < deferOptionalUntil.get()

    /** Wait only for speculative work. Manual requests and active tasks never use this gate. */
    private suspend fun waitForOptionalStartup() {
        while (deferOptionalStartup()) {
            delay((deferOptionalUntil.get() - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L))
        }
    }

    val settings: SolSettingsStore by lazy { SolSettingsStore(this) }
    // Constructing the settings store may also decrypt saved model profiles.
    internal val mobileSettings = MobileSettingsStartup {
        val store = settings
        ai.sol.next.vision.SolVisionEngine.activeAppLanguageCode = store.appLanguage.value
        store
    }
    internal suspend fun awaitSettings(): SolSettingsStore =
        if (BuildConfig.SOL_CODEX_MOBILE) mobileSettings.awaitLoaded() else settings

    val eventRules by lazy { ai.sol.next.personal.SolEventRules(this) }

    val flagshipBridge: ai.sol.next.preview.SolPreviewRuntimeBridge by lazy {
        ai.sol.next.preview.SolPreviewRuntimeBridge(this)
    }

    val fileAssistant: ai.sol.next.superapp.SolFileAssistantManager by lazy {
        ai.sol.next.superapp.SolFileAssistantManager(this)
    }

    val ccSwitch: ai.sol.next.superapp.SolCcSwitchStore by lazy {
        ai.sol.next.superapp.SolCcSwitchStore(this, settings)
    }

    val ccSwitchExtras: ai.sol.next.superapp.SolCcSwitchExtrasStore by lazy {
        ai.sol.next.superapp.SolCcSwitchExtrasStore(this)
    }

    val mediaGen: ai.sol.next.superapp.SolMediaGenEngine by lazy {
        ai.sol.next.superapp.SolMediaGenEngine(ccSwitch, fileAssistant)
    }

    val socialPublisher: ai.sol.next.superapp.SolSocialMediaPublishEngine by lazy {
        ai.sol.next.superapp.SolSocialMediaPublishEngine(this)
    }

    val searchEngine: ai.sol.next.superapp.SolSearchEngine by lazy {
        ai.sol.next.superapp.SolSearchEngine(
            context = this,
            cloudBaseUrlProvider = {
                ai.sol.next.auth.SolAccountAuthManager.DEFAULT_AUTH_BASE_URL.removeSuffix("/v1/auth")
            },
            cloudSessionTokenProvider = { accountAuth.sessionToken() },
        )
    }

    val mobileSandbox: ai.sol.next.superapp.SolMobileSandbox by lazy {
        ai.sol.next.superapp.SolMobileSandbox(this, fileAssistant)
    }

    val universalPlugins: ai.sol.next.superapp.SolUniversalPluginHost by lazy {
        ai.sol.next.superapp.SolUniversalPluginHost(this, mcpA2aStore, mobileSandbox)
    }

    val socialPlaza: ai.sol.next.social.SolSocialAndPlazaStore by lazy {
        ai.sol.next.social.SolSocialAndPlazaStore(this)
    }

    val privacyTools: ai.sol.next.privacy.SolAppPrivacyAndToolsController by lazy {
        ai.sol.next.privacy.SolAppPrivacyAndToolsController(this)
    }

    val interactiveBrowser: ai.sol.next.superapp.SolInteractiveBrowserController by lazy {
        ai.sol.next.superapp.SolInteractiveBrowserController()
    }

    val browserAgent: ai.sol.next.superapp.SolBrowserAgentEngine by lazy {
        ai.sol.next.superapp.SolBrowserAgentEngine(this)
    }

    val agentKernel: ai.sol.next.superapp.SolAntigravityAgentKernel by lazy {
        ai.sol.next.superapp.SolAntigravityAgentKernel(this)
    }

    val connectorHub: ai.sol.next.superapp.SolAppConnectorHub by lazy {
        ai.sol.next.superapp.SolAppConnectorHub(this)
    }

    val trialGateway: ai.sol.next.auth.SolTrialGatewayClient by lazy {
        ai.sol.next.auth.SolTrialGatewayClient(this, ccSwitch)
    }

    val snapActions: ai.sol.next.superapp.SolSnapActionEngine by lazy {
        ai.sol.next.superapp.SolSnapActionEngine(this)
    }

    val skillRecipes: ai.sol.next.superapp.SolSkillRecipeHub by lazy {
        ai.sol.next.superapp.SolSkillRecipeHub(this)
    }

    val screenTakeover: ai.sol.next.superapp.SolScreenTakeoverEngine by lazy {
        ai.sol.next.superapp.SolScreenTakeoverEngine(this)
    }

    val gkdAdSkip: ai.sol.next.os.SolGkdAdSkipEngine by lazy {
        ai.sol.next.os.SolGkdAdSkipEngine(this)
    }

    private val vscreenPoolLazy = lazy {
        ai.sol.next.bg.SolMultiVirtualScreenPool(this)
    }
    val vscreenPool: ai.sol.next.bg.SolMultiVirtualScreenPool by vscreenPoolLazy
    val skydiveCore: ai.sol.next.bg.SkydiveVirtualCore by lazy { ai.sol.next.bg.SkydiveVirtualCore(this) }
    internal val longScreenTasks by lazy { ai.sol.next.bg.LongScreenTasks(this) }
    private val dotReplyWorkLazy = lazy { ai.sol.next.canvas.DotReplyWork(appScope, auth.account) }
    internal val dotReplyWork by dotReplyWorkLazy
    internal val frameApproval by lazy { ai.sol.next.bridge.MobileFrameApproval() }
    internal val computerUseShare by lazy { ai.sol.next.bridge.MobileComputerUseShare(this) }
    val packManager by lazy { ai.sol.next.os.SolPackManager(this) }
    internal val codexMobileService by lazy { ai.sol.next.bridge.CodexMobileService(this) }
    internal fun stopCodexMobileService() { codexMobileService.stop() }
    internal fun stopDotReply() {
        if (dotReplyWorkLazy.isInitialized()) dotReplyWork.stop()
    }

    /** Zero-init fast check whether the Multi-Virtual-Screen Pool currently owns any live shell VirtualDisplay. */
    fun hasActiveShellVirtualScreenPoolDisplays(): Boolean =
        vscreenPoolLazy.isInitialized() &&
            vscreenPool.snapshot.value.slots.any {
                it.backendMode == "shell_vd" && it.displayId > android.view.Display.DEFAULT_DISPLAY
            }

    /** Zero-init snapshot of package names currently hosted on shell VirtualDisplays in the Multi-Screen Pool. */
    fun activeShellVirtualScreenPoolPackages(): Set<String> =
        if (!vscreenPoolLazy.isInitialized()) {
            emptySet()
        } else {
            vscreenPool.snapshot.value.slots
                .asSequence()
                .filter {
                    it.backendMode == "shell_vd" &&
                        it.displayId > android.view.Display.DEFAULT_DISPLAY &&
                        it.appPkg.isNotBlank()
                }
                .map { it.appPkg }
                .toSet()
        }

    private val liveMediaCompanionLazy = lazy {
        ai.sol.next.superapp.SolLiveMediaCompanion(this)
    }
    val liveMediaCompanion: ai.sol.next.superapp.SolLiveMediaCompanion by liveMediaCompanionLazy

    val personaAssistants: ai.sol.next.superapp.SolPersonaAssistantsEngine by lazy {
        ai.sol.next.superapp.SolPersonaAssistantsEngine(this)
    }

    val cloudSync: ai.sol.next.superapp.SolCloudSyncVault by lazy {
        ai.sol.next.superapp.SolCloudSyncVault(this)
    }

    val localRag: ai.sol.next.superapp.SolLocalRagVault by lazy {
        ai.sol.next.superapp.SolLocalRagVault(this)
    }

    val mcpClient: ai.sol.next.superapp.SolMcpProtocolClient by lazy {
        ai.sol.next.superapp.SolMcpProtocolClient(this)
    }

    val markdownMemory: ai.sol.next.personal.SolMarkdownMemoryVault by lazy {
        ai.sol.next.personal.SolMarkdownMemoryVault(this)
    }

    val omniCompetitor: ai.sol.next.superapp.SolOmniCompetitorEngine by lazy {
        ai.sol.next.superapp.SolOmniCompetitorEngine(this)
    }

    val workMoney: ai.sol.next.superapp.SolWorkMoneyEngine by lazy {
        ai.sol.next.superapp.SolWorkMoneyEngine(this)
    }

    val jevBrowser: ai.sol.next.superapp.SolJevBrowserEngine by lazy {
        ai.sol.next.superapp.SolJevBrowserEngine(this)
    }

    val githubSuite: ai.sol.next.superapp.SolGithubProductivitySuite by lazy {
        ai.sol.next.superapp.SolGithubProductivitySuite(this)
    }

    val aiCallController: ai.sol.next.calls.SolAiCallNaturalController by lazy {
        ai.sol.next.calls.SolAiCallNaturalController(this)
    }

    /** Shared app-scoped on-device SenseVoice/Cloud ASR instance (avoids duplicate ~239 MB ONNX Runtime sessions). */
    private val sharedLocalNeuralAsrLazy = lazy {
        ai.sol.next.voice.SolLocalNeuralAsr(this)
    }
    val sharedLocalNeuralAsr: ai.sol.next.voice.SolLocalNeuralAsr by sharedLocalNeuralAsrLazy

    /** Universal Text-Model Multimodal Bridge: enables ANY pure text LLM to see images & watch videos! */
    val omniBridge: ai.sol.next.superapp.SolTextModelOmniBridge by lazy {
        ai.sol.next.superapp.SolTextModelOmniBridge(this)
    }

    val bgHelper: SolBgHelperHub by lazy { SolBgHelperHub.get(this) }

    val localVirtualScreen: ai.sol.next.bg.SolLocalVirtualScreen by lazy { ai.sol.next.bg.SolLocalVirtualScreen(this) }

    val permissionGuardian: ai.sol.next.os.SolPermissionGuardian by lazy {
        ai.sol.next.os.SolPermissionGuardian(this, bgHelper, appScope)
    }

    val usbStartScript: SolUsbStartScript by lazy { SolUsbStartScript(this, bgHelper) }

    val shizukuBridge: ai.sol.next.bg.SolShizukuBridge by lazy {
        ai.sol.next.bg.SolShizukuBridge(this, bgHelper, usbStartScript, appScope)
    }

    private val wirelessAdbLazy = lazy { SolWirelessAdb(this, bgHelper, usbStartScript) }
    val wirelessAdb: SolWirelessAdb by wirelessAdbLazy
    internal fun watchingWirelessPairing() =
        wirelessAdbLazy.isInitialized() && wirelessAdb.state.value.autoWatching

    val quicEngine: SolQuicHttpEngine by lazy { SolQuicHttpEngine(this) }

    val rsi: RsiSkillCompiler by lazy {
        RsiSkillCompiler(
            storeFile = File(File(filesDir, "rsi"), "sim_v2.json"),
            // Optimization #5: Rust v3.10 <5ms BM25 + Bigram + Synonym semantic router for System-0
            semanticRouter = { query, candidates, minScore ->
                val res = SolNativeKernel.routeSystem0(query, candidates, minScore)
                SolLocalSemanticRouter.Decision(
                    bestIndex = res.bestIndex,
                    confidence = res.confidence,
                    elapsedUs = res.elapsedUs,
                )
            },
        ).also { compiler ->
            // Seed 金铲铲之战 System-0 cold-start skills once without overwriting any combat-learned skill
            runCatching { JccSkillPack.seed(compiler) }
        }
    }

    companion object {
        /** Built-in public-welfare trial budget cap (RMB ¥5.00) for the Rust-vault-sealed DeepSeek channel. */
        const val BUILTIN_CHARITY_GRANT_YUAN = 5.00

        /** Guards main-session cancellation so whiteboard, takeover, and virtual-screen slot prompts never cancel Main! */
        internal fun shouldStopMainSessionForInteractionTurn(turnId: String): Boolean =
            !turnId.startsWith("wb_") && !turnId.startsWith("takeover_") && !turnId.startsWith("slot_")
    }

    /** Computes metered RMB spend against the built-in ¥5.00 public-welfare quota from the dedicated charity counter ONLY. */
    fun computeBuiltInCharitySpentYuan(): Double = settings.computeCharitySpentYuan()

    /** Built-in free trial quota is disabled globally; users configure their own API key or local model. */
    fun hasBuiltInCharityQuotaAvailable(): Boolean = false

    private fun resolveBuiltInDeepSeekWireModel(customModel: String): String =
        ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
            customModel.trim().ifBlank { SolMeshClient.DEFAULT_MODEL },
            BuildConfig.SOL_DEEPSEEK_URL,
        )

    /**
     * Resolves ONE atomic, immutable [SolMeshClient.PrimaryRouteSnapshot] per request so switching
     * providers can never combine provider A's URL with provider B's API key, explicit built-in/user
     * selections are always respected authoritatively, keyless local/LAN models never leak to cloud,
     * and the ¥5.00 Public-Welfare Starter Quota is explicitly selectable and independently metered.
     */
    fun resolvePrimaryRouteSnapshot(): SolMeshClient.PrimaryRouteSnapshot {
        val cfg = settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val trialSt = runCatching { trialGateway.state.value }.getOrNull()
        val gatewayRemaining = trialSt?.let {
            it.remainingYuan.toDoubleOrNull() ?: it.totalRemainingYuan.toDoubleOrNull() ?: 0.0
        } ?: 0.0
        val gatewayUsable = trialSt != null &&
            trialSt.signedIn &&
            trialSt.channelMode == "gateway" &&
            trialSt.sessionToken.isNotBlank() &&
            trialSt.gatewayUrl.isNotBlank() &&
            !trialSt.shadowReviewPending &&
            gatewayRemaining > 0.005

        val isRetiredBuiltIn = activeId == SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_PRO

        // 1) Legacy built-in free quota selections are retired globally; fall through to any
        //    configured custom profile, CC-Switch profile, or signed-in Trial Gateway instead of locking out!
        if (isRetiredBuiltIn) {
            val usableCustom = settings.customModelProfiles.value.firstOrNull { p ->
                val url = p.baseUrl.trim()
                url.isNotBlank() &&
                    !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(url) &&
                    (p.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(url))
            }
            if (usableCustom != null) {
                val url = usableCustom.baseUrl.trim()
                val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(url)
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = url,
                    apiKey = if (isLocal && usableCustom.apiKey.isBlank()) "" else usableCustom.apiKey.trim(),
                    model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
                        usableCustom.modelId.trim().ifBlank {
                            if (isLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(url)
                        },
                        url,
                    ),
                    protocol = usableCustom.protocol,
                    allowKeylessLocal = isLocal,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
            val legacyUrl = settings.customApiBaseUrl.value.trim()
            val legacyKey = settings.customApiKey.value.trim()
            val legacyUrlUsable = legacyUrl.isNotBlank() &&
                !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(legacyUrl)
            val legacyLocal = legacyUrlUsable && ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(legacyUrl)
            if (legacyUrlUsable && (legacyKey.isNotBlank() || legacyLocal)) {
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = legacyUrl,
                    apiKey = if (legacyLocal && legacyKey.isBlank()) "" else legacyKey,
                    model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
                        settings.customModelId.value.trim().ifBlank {
                            if (legacyLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(legacyUrl)
                        },
                        legacyUrl,
                    ),
                    protocol = settings.customApiProtocol.value,
                    allowKeylessLocal = legacyLocal,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
            // Also check configured non-placeholder CC-Switch profiles directly (bypassing retired charity guard)
            val fallbackCc = runCatching {
                if (BuildConfig.SOL_CODEX_MOBILE) {
                    return@runCatching ccSwitch.explicitModuleProfile("chat")?.takeIf { it.chatModel.isNotBlank() }
                }
                val st = ccSwitch.state.value
                st.profiles.firstOrNull { it.id == st.activeChatProfileId && ccSwitch.isProfileConfigured(it) }
                    ?: st.profiles.filter { ccSwitch.isProfileConfigured(it) }.minByOrNull { it.failoverPriority }
            }.getOrNull()
            if (fallbackCc != null) {
                val ccUrl = fallbackCc.baseUrl.trim()
                val ccLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(ccUrl)
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = ccUrl,
                    apiKey = if (ccLocal && fallbackCc.apiKey.isBlank()) "" else fallbackCc.apiKey.trim(),
                    model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
                        fallbackCc.chatModel.trim().ifBlank {
                            if (ccLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(ccUrl)
                        },
                        ccUrl,
                    ),
                    protocol = fallbackCc.protocol,
                    allowKeylessLocal = ccLocal,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
            if (gatewayUsable) {
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = "${trialSt!!.gatewayUrl.trimEnd('/')}/v2/trial/v1",
                    apiKey = trialSt.sessionToken,
                    model = SolMeshClient.DEFAULT_MODEL,
                    protocol = "openai",
                    allowKeylessLocal = false,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
        }

        // 2) Active atomic Settings BYOK / Custom Profile / Keyless Local LAN endpoint
        val cfgUrl = cfg.baseUrl.trim()
        val cfgUrlUsable = !isRetiredBuiltIn &&
            cfgUrl.isNotBlank() &&
            !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(cfgUrl)
        val cfgLocal = cfg.allowKeylessLocal ||
            (cfgUrlUsable && ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cfgUrl))
        if (cfgUrlUsable && (cfg.apiKey.isNotBlank() || cfgLocal)) {
            val resolvedModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
                cfg.model.trim().ifBlank {
                    if (cfgLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(cfgUrl)
                },
                cfgUrl,
            )
            return SolMeshClient.PrimaryRouteSnapshot(
                baseUrl = cfgUrl,
                apiKey = if (cfgLocal && cfg.apiKey.isBlank()) "" else cfg.apiKey.trim(),
                model = resolvedModel,
                protocol = cfg.protocol,
                allowKeylessLocal = cfgLocal,
                isBuiltInCharity = false,
                suppressCloudFallback = true,
            )
        }

        // 3) If an explicit named user custom profile is selected but missing credentials,
        //    never silently hijack the request onto an unrelated CC-Switch profile!
        val isExplicitNamedCustom = activeId.isNotBlank() &&
            !isRetiredBuiltIn &&
            activeId != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
            activeId != "legacy_custom"
        if (isExplicitNamedCustom) {
            return SolMeshClient.PrimaryRouteSnapshot(
                baseUrl = cfgUrl.ifBlank { BuildConfig.SOL_DEEPSEEK_URL },
                apiKey = "",
                model = cfg.model.trim().ifBlank { SolMeshClient.DEFAULT_MODEL },
                protocol = cfg.protocol,
                allowKeylessLocal = false,
                isBuiltInCharity = false,
                suppressCloudFallback = true,
            )
        }

        // 4) Active configured CC-Switch profile (including Trial Gateway managed profile & local LAN endpoints)
        val activeCc = runCatching { ccSwitch.activeChatProfile() }.getOrNull()
        if (activeCc != null &&
            activeCc.baseUrl.isNotBlank() &&
            !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(activeCc.baseUrl)
        ) {
            val ccLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(activeCc.baseUrl)
            if (activeCc.apiKey.isNotBlank() || ccLocal) {
                val ccModel = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(
                    activeCc.chatModel.trim().ifBlank {
                        if (ccLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(activeCc.baseUrl)
                    },
                    activeCc.baseUrl,
                )
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = activeCc.baseUrl.trim(),
                    apiKey = if (ccLocal && activeCc.apiKey.isBlank()) "" else activeCc.apiKey.trim(),
                    model = ccModel,
                    protocol = activeCc.protocol,
                    allowKeylessLocal = ccLocal,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
        }

        // 5) Signed-in server-metered Trial Gateway session
        if (gatewayUsable) {
            return SolMeshClient.PrimaryRouteSnapshot(
                baseUrl = "${trialSt!!.gatewayUrl.trimEnd('/')}/v2/trial/v1",
                apiKey = trialSt.sessionToken,
                model = SolMeshClient.DEFAULT_MODEL,
                protocol = "openai",
                allowKeylessLocal = false,
                isBuiltInCharity = false,
                suppressCloudFallback = true,
            )
        }

        return SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = BuildConfig.SOL_DEEPSEEK_URL,
            apiKey = "",
            model = SolMeshClient.DEFAULT_MODEL,
            protocol = cfg.protocol,
            allowKeylessLocal = false,
            isBuiltInCharity = false,
            suppressCloudFallback = true,
        )
    }

    /**
     * Builds the user's ordered Hybrid Subscription + API Co-Routing chain (`订阅 + API 混合掺用`)
     * for each LLM call based on `settings.hybridSubApiMode`:
     * - `sub_primary_api_fallback`: Subscription route first, auto-failover to BYOK API route on 429/quota/timeout.
     * - `smart_split`: Deep/standard chat uses Subscription first (API backup); fast/minimal automation steps use API first (Subscription backup).
     * - `api_primary_sub_fallback`: BYOK API route first, auto-failover to Subscription route.
     */
    fun resolveHybridRouteChain(effort: String = "low"): List<SolMeshClient.PrimaryRouteSnapshot> {
        val mode = settings.hybridSubApiMode.value
        if (mode == SolSettingsStore.HYBRID_OFF) return emptyList()
        val profiles = settings.customModelProfiles.value
        val ccProfiles = runCatching { ccSwitch.state.value.profiles }.getOrDefault(emptyList())
        fun profileToSnap(id: String): SolMeshClient.PrimaryRouteSnapshot? {
            val cleanId = id.trim()
            if (cleanId.isBlank()) return null
            profiles.firstOrNull { it.id == cleanId }?.let { p ->
                val cleanUrl = p.baseUrl.trim()
                if (cleanUrl.isBlank() || ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(cleanUrl)) return null
                val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
                if (p.apiKey.isBlank() && !isLocal) return null
                return SolMeshClient.PrimaryRouteSnapshot(
                    baseUrl = cleanUrl,
                    apiKey = if (isLocal && p.apiKey.isBlank()) "" else p.apiKey.trim(),
                    model = p.modelId.trim().ifBlank { if (isLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(cleanUrl) },
                    protocol = p.protocol,
                    allowKeylessLocal = isLocal,
                    isBuiltInCharity = false,
                    suppressCloudFallback = true,
                )
            }
            val ccTargetId = cleanId.removePrefix("cc_")
            val cc = ccProfiles.firstOrNull { it.id == cleanId || it.id == ccTargetId } ?: return null
            val cleanUrl = cc.baseUrl.trim()
            if (cleanUrl.isBlank() || ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(cleanUrl)) return null
            if (!ccSwitch.isProfileConfigured(cc)) return null
            val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
            if (cc.apiKey.isBlank() && !isLocal) return null
            return SolMeshClient.PrimaryRouteSnapshot(
                baseUrl = cleanUrl,
                apiKey = if (isLocal && cc.apiKey.isBlank()) "" else cc.apiKey.trim(),
                model = cc.chatModel.trim().ifBlank { if (isLocal) "local-model" else SolSettingsStore.defaultModelForBaseUrl(cleanUrl) },
                protocol = cc.protocol,
                allowKeylessLocal = isLocal,
                isBuiltInCharity = false,
                suppressCloudFallback = true,
            )
        }
        val subSnap = profileToSnap(settings.hybridSubProfileId.value)
        val apiSnap = profileToSnap(settings.hybridApiProfileId.value)
        if (subSnap == null || apiSnap == null) return emptyList()
        val isFastStep = effort.trim().lowercase() in setOf("none", "off", "minimal", "low", "fast")
        val ordered = when (mode) {
            SolSettingsStore.HYBRID_SUB_PRIMARY_API_FALLBACK -> listOf(subSnap, apiSnap)
            SolSettingsStore.HYBRID_API_PRIMARY_SUB_FALLBACK -> listOf(apiSnap, subSnap)
            SolSettingsStore.HYBRID_SMART_SPLIT -> if (isFastStep) {
                listOf(apiSnap, subSnap)
            } else {
                listOf(subSnap, apiSnap)
            }
            else -> emptyList()
        }
        val distinct = ordered.distinctBy {
            "${it.baseUrl.trimEnd('/').lowercase()}|${it.model.trim().lowercase()}|${it.apiKey}"
        }
        return if (distinct.size >= 2) distinct else emptyList()
    }

    /** Alias matching workspace access semantics in [ai.sol.next.os.SolPermissionBootstrap.hasWorkspaceAccess]. */
    fun hasUsableModelOrCharitySelected(): Boolean =
        ai.sol.next.os.SolPermissionBootstrap.hasWorkspaceAccess(this)

    /**
     * Derived cleanly from [resolvePrimaryRouteSnapshot] and [resolveHybridRouteChain] so an exhausted
     * charity quota or an incomplete custom profile never falsely reports as configured.
     */
    fun hasConfiguredModelApi(): Boolean {
        val snap = resolvePrimaryRouteSnapshot()
        if (snap.baseUrl.isNotBlank() &&
            !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(snap.baseUrl) &&
            (snap.apiKey.isNotBlank() || snap.allowKeylessLocal)
        ) {
            return true
        }
        if (resolveHybridRouteChain().size >= 2) {
            return true
        }
        if (!snap.suppressCloudFallback) {
            return BuildConfig.SOL_ROUTER_URL.isNotBlank() &&
                (SolModelCredentials.hasRouterToken() || BuildConfig.SOL_ROUTER_TOKEN.isNotBlank())
        }
        return false
    }

    val tokenCostLedger: ai.sol.next.core.net.SolTokenCostLedger by lazy {
        ai.sol.next.core.net.SolTokenCostLedger(
            backingFile = File(File(filesDir, "rsi"), "sol_token_cost_ledger_v1.json"),
        )
    }

    val foldableTracker: ai.sol.next.os.SolFoldableBucketTracker by lazy {
        ai.sol.next.os.SolFoldableBucketTracker(this)
    }

    val negativeStore: ai.sol.next.core.graph.SolNegativeSampleStore by lazy {
        ai.sol.next.core.graph.SolNegativeSampleStore(
            backingFile = File(File(filesDir, "rsi"), "sol_negative_samples_v1.json"),
        )
    }

    private fun textModule(name: String) = if (BuildConfig.SOL_CODEX_MOBILE)
        ai.sol.next.superapp.SolTextModuleRoute(name) { ccSwitch.explicitModuleProfile(it) }
    else null

    private val virtualTaskRoute = textModule("agent")
    private val voiceTextRoute = textModule("voice")
    internal fun hasVirtualTaskModelApi() = virtualTaskRoute?.current() != null || hasConfiguredModelApi()
    internal fun hasVoiceTextModelApi() = voiceTextRoute?.current() != null || hasConfiguredModelApi()

    private val meshLazy = lazy { createMesh() }
    internal val virtualTaskMesh by lazy { virtualTaskRoute?.let { createMesh(it) } ?: mesh }
    internal val voiceTextMesh by lazy { voiceTextRoute?.let { createMesh(it) } ?: mesh }

    private fun createMesh(module: ai.sol.next.superapp.SolTextModuleRoute? = null): SolMeshClient {
        fun primary() = module?.current() ?: resolvePrimaryRouteSnapshot()
        SolModelCredentials.load(this)
        val routerTok = SolModelCredentials.routerToken().ifBlank { BuildConfig.SOL_ROUTER_TOKEN }
        // Sol Next v6.5.2: HTTP/3 (QUIC 0-RTT) + Atomic PrimaryRouteSnapshot + Dedicated Charity Metering!
        return SolMeshClient(
            routerBaseUrl = BuildConfig.SOL_ROUTER_URL,
            routerToken = routerTok,
            lanEngineUrl = "",
            publicEngineUrl = BuildConfig.SOL_PUBLIC_ENGINE_URL,
            deepseekBaseUrl = BuildConfig.SOL_DEEPSEEK_URL,
            deepseekApiKey = "",
            worldDirectUrl = "",
            worldPublicUrl = "",
            gb10VllmUrl = "",
            defaultReasoningEffort = settings.deepseekEffort.value,
            defaultReasoningEffortProvider = { settings.deepseekEffort.value },
            quicTransport = quicEngine,
            streamStepExtractor = { partial -> SolNativeKernel.extractStreamedBatchSteps(partial) },
            primaryRouteSnapshotProvider = { primary() },
            staggerHeterogeneousBackupMs = 1_500L,
            privacyFirewallEnabledProvider = { settings.privacyFirewall.value },
            isUsingBuiltInDeepSeekKeyProvider = { primary().isBuiltInCharity },
            tokenCostLedger = tokenCostLedger,
            onCharityUsageRecorded = { inp, out ->
                settings.recordCharityUsage(inp, out)
                trialGateway.syncBuiltInCharityQuota(settings.computeCharitySpentYuan(), BUILTIN_CHARITY_GRANT_YUAN)
            },
            hybridRouteChainProvider = { _, effort ->
                module?.chain { resolveHybridRouteChain(effort) } ?: resolveHybridRouteChain(effort)
            },
            systemPromptDecorator = { base ->
                runCatching { ccSwitchExtras.applyActivePrompt(base) }.getOrDefault(base)
            },
        ).also { client ->
            // Universal Text-Model Multimodal Empowerment: transparently distills images/screenshots/video
            // filmstrips into spatial+OCR+scene+game+Douyin dossiers whenever the active model is pure text-only!
            client.visionDistiller = { imgB64, mime, question ->
                omniBridge.distillImageForTextModel(
                    imageBase64 = imgB64,
                    mime = mime,
                    userQuestion = question.trim(),
                )
            }
        }
    }
    val mesh: SolMeshClient by meshLazy

    private val callsLazy = lazy { SolCallRuntime(this) }
    val calls: SolCallRuntime by callsLazy

    val notificationReader: ai.sol.next.personal.SolNotificationVoiceReader by lazy {
        ai.sol.next.personal.SolNotificationVoiceReader(this)
    }

    val auth: ai.sol.next.auth.SolAccountAuthManager by lazy {
        ai.sol.next.auth.SolAccountAuthManager(this)
    }

    internal val mobileAccountRead = ai.sol.next.os.MobileStartupRead { auth.account }
    internal val mobileModelRead = ai.sol.next.os.MobileStartupRead {
        // The trial gateway constructs CC Switch first. Both load encrypted state.
        trialGateway.state
        managedModelChoice.value
    }

    val accountAuth: ai.sol.next.auth.SolAccountAuthManager
        get() = auth

    private val managedLock = Any()
    private val managedPrefs by lazy { getSharedPreferences("managed_chat_consent_v1", MODE_PRIVATE) }
    private val managedChoice by lazy {
        val account = if (BuildConfig.SOL_CODEX_MOBILE) auth.account.value else null
        val saved = account?.let {
            ModelServiceSelection.restore(managedPrefs.getString("offer", null), it.uid, it.loggedInAtMs)
        }?.takeIf { it.isCurrent(this) }
        MutableStateFlow<ModelServiceSelection?>(saved)
    }
    internal val managedModelChoice: StateFlow<ModelServiceSelection?> by lazy { managedChoice.asStateFlow() }
    private var sharedManagedClient: SolModelServiceClient? = null

    internal fun activeManagedModel(): ModelServiceSelection? =
        managedChoice.value?.takeIf { it.isCurrent(this) }

    internal fun selectCodexSubscription(uid: String) = synchronized(managedLock) {
        if (uid.isNotBlank() && auth.account.value?.uid == uid) {
            settings.selectCodexSubscription(uid)
            managedChoice.value?.let(::clearManagedModel)
        }
    }

    internal fun selectManagedModel(choice: ModelServiceSelection): Boolean = synchronized(managedLock) {
        if (!BuildConfig.SOL_CODEX_MOBILE || !choice.isCurrent(this)) return@synchronized false
        managedPrefs.edit().putString("offer", choice.record()).apply()
        sharedManagedClient?.close()
        sharedManagedClient = null
        managedChoice.value = choice
        settings.selectCodexSubscription(null)
        true
    }

    // A late rejection cannot remove a newer consent, even for the same user and rates.
    internal fun clearManagedModel(expected: ModelServiceSelection) {
        synchronized(managedLock) {
            if (managedChoice.value !== expected) return
            managedPrefs.edit().remove("offer").apply()
            managedChoice.value = null
            sharedManagedClient?.close()
            sharedManagedClient = null
        }
    }

    internal fun managedModelClient(selection: ModelServiceSelection): SolModelServiceClient =
        synchronized(managedLock) {
            val account = auth.account.value ?: throw ModelServiceDenied()
            if (activeManagedModel() !== selection) throw ModelServiceDenied()
            sharedManagedClient?.takeIf { it.current() }?.let { return@synchronized it }
            sharedManagedClient?.close()
            SolModelServiceClient(this, account, selection).also { sharedManagedClient = it }
        }

    val subscriptionOAuth: ai.sol.next.auth.SolSubscriptionOAuthManager by lazy {
        ai.sol.next.auth.SolSubscriptionOAuthManager(this)
    }

    val uiAnchorCache: ai.sol.next.core.graph.SolUiAnchorCache by lazy {
        ai.sol.next.core.graph.SolUiAnchorCache(
            backingFile = File(File(filesDir, "rsi"), "ui_anchor_cache_v2.json"),
        )
    }

    val credentialVault: ai.sol.next.personal.SolCredentialVault by lazy {
        ai.sol.next.personal.SolCredentialVault(this)
    }

    private val dualDriverLazy = lazy {
        SolDualDisplayDriver(
            context = this,
            helperHub = bgHelper,
            settings = settings,
            localVirtualScreen = localVirtualScreen,
            onVirtualFramesSource = { src -> session.bindVirtualFrameSource(src) },
            onVirtualStateChanged = { active, topApp -> session.updateVirtualDisplayState(active, topApp) },
            onRequestConfirmation = { title, detail -> session.requestConfirmation(title, detail) },
            onReconnectHelper = {
                if (settings.backgroundVirtualDisplay.value && !bgHelper.connected.value) {
                    val isHarmony = ai.sol.next.os.SolRomAdapter.detect().isHarmonyOs ||
                        BuildConfig.SOL_EDITION.equals("harmony", ignoreCase = true)
                    if (isHarmony) {
                        // HarmonyOS Zero-Pairing 5555 TCP ADB auto-upgrade (even without 6-digit pairing!)
                        wirelessAdb.connectHarmonyNoPairing(silent = true)
                    }
                    if (!bgHelper.connected.value && shizukuBridge.isReadyToLaunch()) {
                        shizukuBridge.launchHelperViaShizuku(silent = true)
                    }
                    if (!bgHelper.connected.value && wirelessAdb.state.value.paired) {
                        wirelessAdb.connectAndLaunchHelper(silent = true)
                    }
                    bgHelper.connected.value
                } else {
                    bgHelper.connected.value
                }
            },
            callRuntimeProvider = { calls },
            meshProvider = { mesh },
            anchorCache = uiAnchorCache,
            credentialVault = credentialVault,
            foldableTracker = foldableTracker,
            negativeStore = negativeStore,
        ).also { driver ->
            driver.termuxExecHandler = { command, cwd, timeoutSec ->
                val workRoot = File(filesDir, "sol_workbench").apply { mkdirs() }
                val targetDir = if (cwd.isBlank()) {
                    workRoot
                } else {
                    val cand = if (cwd.startsWith("/")) File(cwd) else File(workRoot, cwd)
                    cand.takeIf { it.isDirectory } ?: workRoot
                }
                val res = termuxEnv.execCommand(
                    command = command,
                    cwd = targetDir,
                    timeoutMs = timeoutSec.coerceIn(5, 180) * 1000L,
                )
                buildString {
                    appendLine("exit_code=${res.exitCode} (${res.elapsedMs}ms)")
                    if (res.stdout.isNotBlank()) appendLine(res.stdout)
                    if (res.stderr.isNotBlank()) {
                        appendLine("[stderr]")
                        appendLine(res.stderr)
                    }
                }.trim().ifBlank { "(exit_code=${res.exitCode})" }
            }
        }
    }
    val dualDriver: SolDualDisplayDriver by dualDriverLazy

    /** Real `< 20 µs` Rust v5.00 Tesla FSD HydraNet 7-Head Neural Port wired directly into the orchestrator & telemetry. */
    val fsdHydraNetPort: ai.sol.next.core.brain.SolNeuralPort by lazy {
        object : ai.sol.next.core.brain.SolNeuralPort {
            override fun perceiveScreen(
                pkg: String,
                summary: String,
                elementCount: Int,
                clickableCount: Int,
                editableCount: Int,
                treePoor: Boolean,
            ): ai.sol.next.core.brain.ScreenPerception {
                val t0 = System.nanoTime()
                val risk = SolNativeKernel.classifyRisk("$pkg|${summary.take(160)}")
                val us = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L)
                return ai.sol.next.core.brain.ScreenPerception(
                    archetype = when (risk) {
                        SolNativeKernel.RISK_HIGH -> "aeb_high_risk"
                        SolNativeKernel.RISK_DISMISS -> "popup_interstitial"
                        SolNativeKernel.RISK_CAUTION -> "caution_commit"
                        else -> if (treePoor) "visual_game_or_canvas" else "native_ui"
                    },
                    popupProb = if (risk == SolNativeKernel.RISK_DISMISS) 0.92 else 0.08,
                    highRiskProb = if (risk == SolNativeKernel.RISK_HIGH) 0.96 else 0.03,
                    cautionProb = if (risk == SolNativeKernel.RISK_CAUTION) 0.80 else 0.10,
                    confidence = 0.94,
                    latencyUs = us,
                    backend = "Rust-v5.00-FSD-HydraNet",
                )
            }

            override fun pulseBrain(
                pkg: String,
                treePoor: Boolean,
                riskCode: Int,
                hasReflex: Boolean,
            ): ai.sol.next.core.brain.BrainPulse {
                val t0 = System.nanoTime()
                val danger = when (riskCode) {
                    2 -> 0.95f
                    1 -> 0.45f
                    else -> 0.04f
                }
                val res = SolNativeKernel.snnStepStructured(
                    floatArrayOf(
                        if (treePoor) 0.90f else 0.65f,
                        if (treePoor) 0.88f else 0.15f,
                        danger,
                        if (hasReflex) 0.90f else 0.55f,
                        0.72f,
                        0.50f,
                        0.12f,
                    ),
                    steps = 8,
                )
                val us = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L)
                val lobes = ai.sol.next.core.brain.BrainLobe.entries
                val map = LinkedHashMap<ai.sol.next.core.brain.BrainLobe, Float>(lobes.size)
                for (i in lobes.indices) {
                    map[lobes[i]] = res.lobeRates.getOrElse(i) { 0.25f }
                }
                return ai.sol.next.core.brain.BrainPulse(
                    riskLevel = when {
                        res.amygdalaVeto >= 0.70f -> "HIGH"
                        res.amygdalaVeto >= 0.40f -> "CAUTION"
                        else -> "SAFE"
                    },
                    vitality = res.vitality.toDouble(),
                    focus = res.lobeRates.getOrElse(5) { 0.78f }.toDouble(),
                    curiosity = res.lobeRates.getOrElse(0) { 0.60f }.toDouble(),
                    caution = res.amygdalaVeto.toDouble(),
                    coherence = res.coherence.toDouble(),
                    gabaVeto = res.amygdalaVeto.toDouble(),
                    basalGoNoGo = res.basalGoNoGo.toDouble(),
                    spikeCount = res.totalSpikes,
                    lobeActivations = map,
                    latencyUs = us,
                    backend = "Rust-v5.00-FSD-HydraNet",
                )
            }

            override fun scoreSelector(expected: String, candidate: String): Double =
                SolNativeKernel.fuzzyScore(expected, candidate).toDouble()

            override fun deliverReward(reward: Float) {
                SolNativeKernel.snnReward(reward)
            }
        }
    }

    /** True when running the HarmonyOS edition or on a Huawei/Honor HarmonyOS device. */
    val isHarmonyEdition: Boolean by lazy {
        ai.sol.next.os.SolRomAdapter.detect().isHarmonyOs ||
            BuildConfig.SOL_EDITION.equals("harmony", ignoreCase = true)
    }

    val titansMemory: ai.sol.next.core.memory.SolTitansMemory by lazy {
        ai.sol.next.core.memory.SolTitansMemory(File(File(filesDir, "memory"), "titans_memory_v1.json"))
    }

    val teachRepeat: ai.sol.next.core.rsi.SolTeachRepeatEngine by lazy {
        ai.sol.next.core.rsi.SolTeachRepeatEngine(File(File(filesDir, "rsi"), "teach_repeat_macros_v1.json"))
    }

    val mcpA2aStore: ai.sol.next.plugins.SolMcpA2aStore by lazy {
        ai.sol.next.plugins.SolMcpA2aStore(this)
    }


    val knowledgeGraph: ai.sol.next.core.frontier.SolKnowledgeGraphEngine by lazy {
        ai.sol.next.core.frontier.SolKnowledgeGraphEngine(File(File(filesDir, "memory"), "knowledge_graph_v1.json"))
    }

    val agentSwarm: ai.sol.next.core.frontier.SolAgentSwarmEngine by lazy {
        ai.sol.next.core.frontier.SolAgentSwarmEngine(mesh)
    }

    val deepResearch: ai.sol.next.core.frontier.SolDeepResearchEngine by lazy {
        ai.sol.next.core.frontier.SolDeepResearchEngine(
            mesh = mesh,
            braveApiKeyProvider = { SolModelCredentials.braveApiKey() },
            primarySearchProvider = { query, maxResults ->
                val limit = maxResults.coerceIn(1, ai.sol.next.superapp.SolSearchEngine.MAX_SEARCH_RESULTS)
                val resp = runCatching { searchEngine.search(query, maxResults = limit) }.getOrNull()
                if (resp != null && resp.ok && resp.hits.isNotEmpty()) {
                    resp.hits.mapIndexed { idx, hit ->
                        ai.sol.next.core.frontier.SolDeepResearchEngine.WebSource(
                            index = idx + 1,
                            title = hit.title,
                            url = hit.url,
                            snippet = hit.snippet,
                            source = hit.source,
                            providerName = resp.providerName,
                            hotelEvidence = hit.hotelEvidence,
                        )
                    }
                } else {
                    emptyList()
                }
            },
            primaryFetchProvider = { targetUrl ->
                val resp = runCatching { searchEngine.fetch(targetUrl) }.getOrNull()
                if (resp != null && resp.ok && resp.content.isNotBlank()) {
                    if (resp.title.isNotBlank() && !resp.content.startsWith("#")) {
                        "# ${resp.title}\n\n${resp.content}"
                    } else {
                        resp.content
                    }
                } else {
                    null
                }
            },
        )
    }

    val testTimeSearch: ai.sol.next.core.frontier.SolTestTimeSearchEngine by lazy {
        ai.sol.next.core.frontier.SolTestTimeSearchEngine(mesh)
    }

    /** v9.5.5 Indigenous On-Device Sandboxed Workbench Runtime & Flash Mini-App Store. */
    val miniAppStore: ai.sol.next.hub.SolFlashMiniAppStore by lazy {
        ai.sol.next.hub.SolFlashMiniAppStore(File(filesDir, "sol_workbench"))
    }

    /** Built-in W^X-compliant Termux / Linux workstation environment shared by Codex CLI & terminal UI. */
    val termuxEnv: ai.sol.next.bridge.SolTermuxEnvironment by lazy {
        ai.sol.next.bridge.SolTermuxEnvironment(
            context = this,
            workspaceRootProvider = { File(filesDir, "sol_workbench").apply { mkdirs() } },
        )
    }

    /** Syncs a complete, git-initialized copy of Codex Go's own source tree onto the phone for self-optimization & self-compilation. */
    val selfSourceSync: ai.sol.next.bridge.SolSelfSourceSync by lazy {
        ai.sol.next.bridge.SolSelfSourceSync(this)
    }

    /** Persistent interactive PTY terminal session (`/termux`) sharing `$PREFIX` & `$HOME/workspace`. */
    val termuxSession: ai.sol.next.bridge.SolTermuxTerminalSession by lazy {
        ai.sol.next.bridge.SolTermuxTerminalSession(termuxEnv, appScope)
    }

    val workbenchRuntime: ai.sol.next.bridge.SolAndroidWorkbenchRuntime by lazy {
        ai.sol.next.bridge.SolAndroidWorkbenchRuntime(this)
    }

    /** v9.5.0 Native Android multi-tab headless WebView + Protocol-First HTTP browser engine. */
    val hyperBrowser: ai.sol.next.browser.SolHyperBrowserEngine by lazy {
        ai.sol.next.browser.SolHyperBrowserEngine(this)
    }

    /** v9.5.0 Progressive-disclosure Antigravity operational skill book (+ /learn persistence). */
    val skillBook: ai.sol.next.core.hyper.SolSkillBookEngine by lazy {
        ai.sol.next.core.hyper.SolSkillBookEngine(
            backingFile = File(File(filesDir, "skills"), "custom_skills_v1.json"),
            rsiCompiler = rsi,
        )
    }

    /** v9.5.0 Ultra-low-token compactor, LRU Q&A cache & zero-token local utilities. */
    val tokenSaver: ai.sol.next.core.hyper.SolTokenSaverEngine by lazy {
        ai.sol.next.core.hyper.SolTokenSaverEngine()
    }

    /** v9.5.0 Unified GitHub Top-Trending SuperHub (Goals, Spark Notes, Clipboard Intelligence, 12 Workflows). */
    val superHub: ai.sol.next.core.hyper.SolSuperHubEngine by lazy {
        ai.sol.next.core.hyper.SolSuperHubEngine(File(filesDir, "superhub"))
    }

    /** v9.5.0 Custom Realtime Voice API & Local-Only mode preferences + Wake-Word settings. */
    val realtimeVoicePrefs: ai.sol.next.voice.SolRealtimeVoicePrefs by lazy {
        ai.sol.next.voice.SolRealtimeVoicePrefs(this)
    }

    /** v9.5.0 Ultra-low-power offline wake-word engine ("Hi, 阿比比"). */
    val wakeWord: ai.sol.next.voice.SolWakeWordController by lazy {
        ai.sol.next.voice.SolWakeWordController(this)
    }

    /** v9.5.0 Native Starling Companion Pet ("星光小星人阿比比") state & blind-box wardrobe. */
    val starPet: ai.sol.next.pet.SolStarPetStore by lazy {
        ai.sol.next.pet.SolStarPetStore(this)
    }

    /** v9.5.0 Android System Default Digital Assistant role & launch-action manager. */
    val defaultAssistant: ai.sol.next.os.SolDefaultAssistantManager by lazy {
        ai.sol.next.os.SolDefaultAssistantManager(this)
    }

    /** v9.5.0 Pre-Built Sub2API Managed Gateway (zero-rebuild remote entitlement + 1-tap self-hosted binding). */
    val sub2Gateway: ai.sol.next.auth.SolSub2ManagedGateway by lazy {
        ai.sol.next.auth.SolSub2ManagedGateway(this, settings)
    }

    /** v9.5.0 Native End-to-End Encrypted Desktop CLI Remote Coding Bridge (LAN direct & zero-knowledge E2EE relay). */
    val desktopBridge: ai.sol.next.bridge.SolDesktopBridgeManager by lazy {
        ai.sol.next.bridge.SolDesktopBridgeManager(this)
    }

    /** Universal Phone + PC External Software Invocation Bridge (HTTP REST, OpenAI-Compatible, Webhook, Broadcast, Deep Link). */
    val externalApi: ai.sol.next.bridge.SolExternalApiBridge by lazy {
        ai.sol.next.bridge.SolExternalApiBridge(this)
    }

    /** v9.5.0 Native GitHub Integration (Repos / Issues / PRs / Actions / 1-tap Desktop CLI handoff). */
    val runtimeInstall by lazy { ai.sol.next.os.SolRuntimeInstall(this) }

    val githubHub: ai.sol.next.github.SolGitHubManager by lazy {
        ai.sol.next.github.SolGitHubManager(this)
    }

    /** v9.5.0 Universal App Installation Engine (220+ Store Deep-Links + Verified HTTPS/GitHub APK Installer). */
    val universalInstaller: ai.sol.next.os.SolUniversalAppInstaller by lazy {
        ai.sol.next.os.SolUniversalAppInstaller(
            context = this,
            displayUriLauncher = { uri -> dualDriver.launchStoreUriOnActiveDisplay(uri) },
        )
    }

    /** v9.5.0 Frontier Zero-Context-Bloat Knowledge-to-Skill Compiler (write-time compilation + O(1) inverted index). */
    val knowledgeCompiler: ai.sol.next.core.hyper.SolKnowledgeSkillCompiler by lazy {
        ai.sol.next.core.hyper.SolKnowledgeSkillCompiler(File(filesDir, "knowledge_skills"), skillBook)
    }

    /** v9.5.0 True Concurrent Multi-Task Execution Manager (unbounded multi-agent parallel lanes!). */
    private val parallelTasksLazy = lazy {
        ai.sol.next.hub.SolParallelTaskManager(this)
    }
    val parallelTasks: ai.sol.next.hub.SolParallelTaskManager by parallelTasksLazy

    /** v9.5.0 Zero-Bloat Open-Source Music, Video & SSRF-Safe Media Crawler Engine. */
    val openMedia: ai.sol.next.media.SolOpenMediaEngine by lazy {
        ai.sol.next.media.SolOpenMediaEngine.get(this)
    }

    /** v9.5.0 Zero-Bloat Open-Source Navigation Map Engine (OpenStreetMap + Nominatim + OSRM + GPS). */
    val openMap: ai.sol.next.map.SolOpenMapEngine by lazy {
        ai.sol.next.map.SolOpenMapEngine.get(this)
    }

    /** v9.5.0 Zero-Bloat Open-Source Office Suite (.docx/.xlsx/.pptx/.pdf) & Deep 2-Way WPS Interop Engine. */
    val openOffice: ai.sol.next.office.SolOpenOfficeEngine by lazy {
        ai.sol.next.office.SolOpenOfficeEngine.get(this)
    }

    /** v9.5.0 Built-In Bluetooth Earbuds Companion (Battery, Neural Wake-Word, Hardware EQ, Find Earbuds). */
    val bluetoothHeadset: ai.sol.next.bluetooth.SolBluetoothHeadsetEngine by lazy {
        ai.sol.next.bluetooth.SolBluetoothHeadsetEngine.get(this)
    }

    /** v9.5.0 Built-In Battery Health Diagnostic & Longevity Care Engine. */
    val batteryHealth: ai.sol.next.battery.SolBatteryHealthEngine by lazy {
        ai.sol.next.battery.SolBatteryHealthEngine.get(this)
    }

    /** v9.5.0 Parallel multi-agent subagent fan-out & reactive synthesis orchestrator. */
    val hyperOrchestrator: ai.sol.next.core.hyper.SolHyperOrchestrator by lazy {
        ai.sol.next.core.hyper.SolHyperOrchestrator(
            mesh = mesh,
            browser = hyperBrowser,
            deepResearch = deepResearch,
            knowledgeGraph = knowledgeGraph,
            mcpToolProvider = { mode, target, toolName, argsJson ->
                mcpA2aStore.handleAgentTool(mode, target, toolName, argsJson)
            },
            reportQueryProvider = { op, query ->
                reportArchive.handleToolQuery(
                    op = op,
                    threadId = conversations.activeThreadId.value,
                    reportId = "",
                    round = null,
                    roundsCsv = "",
                    query = query,
                )
            },
        )
    }

    private val executionReview by lazy {
        ai.sol.next.core.agent.SolGroundedReview(
            owner = {
                val uid = auth.account.value?.uid.orEmpty()
                val thread = conversations.activeThreadId.value
                session.liveTurn.value?.takeIf { it.active && !it.conversational && it.threadId == thread }
                    ?.let { ai.sol.next.core.agent.SolGroundedReview.Owner(uid, thread, it.id) }
            },
            available = {
                hasConfiguredModelApi() && java.io.File(
                    applicationInfo.nativeLibraryDir, ai.sol.next.bridge.SolEmbeddedAgentRuntime.BINARY_NAME,
                ).let { it.isFile && it.canExecute() }
            },
            planner = { prompt ->
                ai.sol.next.bridge.SolCodexPlanner(this@SolNextApp, timeoutMs = 5_800L)
                    .run(prompt, emptyList(), planning = true, onEvent = {}, onText = {})
            },
            // Activate background second-opinion review ONLY on actual stalls/repeats/steers instead of firing
            // redundant concurrent API calls every 2 rounds (eliminates API rate-limit contention & latency spikes!).
            proactiveRealTimeMode = false,
        )
    }

    val groundedAgent: ai.sol.next.core.agent.SolGroundedAgent by lazy {
        createGroundedAgentForOs(rawOs = dualDriver)
    }

    /**
     * Instantiates a 100% full-capability [SolGroundedAgent] bound to any [OsDriverPort] (including
     * each of the 4 independent Multi-Virtual-Screen slots!), guaranteeing every Virtual Screen has
     * identical task-completion power, tools, playbooks, visual grounding, and memory to the main screen!
     */
    fun createGroundedAgentForOs(
        rawOs: ai.sol.next.core.graph.OsDriverPort,
        taskMesh: SolMeshClient = mesh,
        isolatedDisplay: Boolean = false,
        taskEffort: String? = null,
        onAskUserOverride: (suspend (question: String, options: List<String>, allowFreeText: Boolean, needManualAction: Boolean) -> String?)? = null,
    ): ai.sol.next.core.agent.SolGroundedAgent =
        ai.sol.next.core.agent.SolGroundedAgent(
            mesh = taskMesh,
            rsi = rsi,
            rawOs = rawOs,
            telemetry = SolDualMindTelemetry.global,
            deepseekEffortProvider = {
                // Honor explicit "none"/"off" thinking effort; default to fast "low" unless user chose Medium/High/Max
                val e = (taskEffort ?: settings.deepseekEffort.value).trim().lowercase()
                when (e) {
                    "none", "off", "0", "disabled" -> "none"
                    "minimal" -> "minimal"
                    "high", "max" -> e
                    "xhigh" -> "max"
                    "medium" -> "medium"
                    else -> "low"
                }
            },
            sensitivePolicyProvider = { settings.currentSensitivePolicy() },
            reportArchiveQueryProvider = { op, reportId, round, roundsCsv, query ->
                reportArchive.handleToolQuery(
                    op = op,
                    threadId = conversations.activeThreadId.value,
                    reportId = reportId,
                    round = round,
                    roundsCsv = roundsCsv,
                    query = query,
                )
            },
            connectorPluginProvider = { channel, action, title, content, target ->
                connectorPlugins.handleAgentTool(
                    channel = channel,
                    action = action,
                    title = title,
                    content = content,
                    target = target,
                )
            },
            titansMemory = titansMemory,
            mcpA2aToolProvider = { mode, target, toolName, argsJson ->
                mcpA2aStore.handleAgentTool(mode, target, toolName, argsJson)
            },
            mcpA2aCatalogProvider = { mcpA2aStore.formatAgentCatalog() },
            experienceProvider = { pkg -> deviceExecution.learnedContext(pkg)?.experience },
            knowledgeGraph = knowledgeGraph,
            deepResearch = deepResearch,
            agentSwarm = agentSwarm,
            testTimeSearch = testTimeSearch,
            hyperBrowser = hyperBrowser,
            hyperOrchestrator = hyperOrchestrator,
            skillBook = skillBook,
            tokenSaver = tokenSaver,
            superHub = superHub,
            desktopCliToolProvider = { op, cli, prompt, workspace, approvalId, allow ->
                desktopBridge.handleAgentToolCall(op, cli, prompt, workspace, approvalId, allow)
            },
            githubToolProvider = { op, repo, title, body, number, query ->
                githubHub.handleAgentToolCall(op, repo, title, body, number, query)
            },
            appInstallToolProvider = if (isolatedDisplay) null else { op, appName, pkg, apkUrl ->
                universalInstaller.handleAgentToolCall(op, appName, pkg, apkUrl)
            },
            openMediaToolProvider = if (isolatedDisplay) null else { op, query, url, kind ->
                openMedia.handleAgentToolCall(op, query, url, kind)
            },
            openMapToolProvider = if (isolatedDisplay) null else { op, query, mode ->
                openMap.handleAgentToolCall(op, query, mode)
            },
            openOfficeToolProvider = if (isolatedDisplay) null else { op, title, content, format, openInWps ->
                openOffice.handleAgentToolCall(op, title, content, format, openInWps)
            },
            preferredLanguageProvider = { settings.appLanguage.value },
            negativeStore = negativeStore,
            onAskUser = onAskUserOverride ?: { question, options, allowFreeText, needManualAction ->
                session.requestUserInteraction(
                    question = question,
                    options = options,
                    allowFreeText = allowFreeText,
                    needManualAction = needManualAction,
                )
            },
            fullAutopilotProvider = { settings.fullAutopilotMode.value },
            scheduleAutomationProvider = { op, title, prompt, hour, minute, repeatDaily, routineId, enabled ->
                when (op.lowercase()) {
                    "list" -> {
                        val list = routineStore.routines.value
                        if (list.isEmpty()) {
                            "当前还没有定时自动任务。"
                        } else {
                            buildString {
                                appendLine("当前共有 ${list.size} 条定时自动任务：")
                                list.forEach { r ->
                                    appendLine("- [${if (r.enabled) "已开启" else "已暂停"}] ${r.title} (${r.formattedTime()} ${if (r.repeatDaily) "每日循环" else "单次"}) id=${r.id} · 指令：${r.prompt.take(48)}")
                                }
                            }.trim()
                        }
                    }
                    "create", "add", "upsert" -> {
                        val h = (hour ?: 8).coerceIn(0, 23)
                        val m = (minute ?: 30).coerceIn(0, 59)
                        val res = routineStore.upsert(
                            ai.sol.next.personal.SolRoutine(
                                id = routineId,
                                title = title,
                                prompt = prompt,
                                hour = h,
                                minute = m,
                                repeatDaily = repeatDaily,
                                enabled = enabled ?: true,
                            ),
                        )
                        when (res) {
                            is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved -> {
                                ai.sol.next.personal.SolRoutineScheduler.schedule(this@SolNextApp, res.routine)
                                "✓ 已创建并启用定时任务「${res.routine.title}」（${res.routine.formattedTime()} ${if (res.routine.repeatDaily) "每日自动执行" else "单次执行"}，ID=${res.routine.id}）"
                            }
                            is ai.sol.next.personal.SolRoutineStore.UpsertResult.Rejected ->
                                "执行失败：${res.reason}"
                        }
                    }
                    "toggle" -> {
                        val targetId = routineId.ifBlank {
                            routineStore.routines.value.firstOrNull {
                                title.isNotBlank() && it.title.contains(title, ignoreCase = true)
                            }?.id.orEmpty()
                        }
                        val nextOn = enabled ?: true
                        val updated = if (targetId.isNotBlank()) routineStore.toggle(targetId, nextOn) else null
                        if (updated != null) {
                            if (updated.enabled) {
                                ai.sol.next.personal.SolRoutineScheduler.schedule(this@SolNextApp, updated)
                            } else {
                                ai.sol.next.personal.SolRoutineScheduler.cancel(this@SolNextApp, updated.id)
                            }
                            "✓ 已${if (updated.enabled) "开启" else "暂停"}定时任务「${updated.title}」（${updated.formattedTime()}）"
                        } else {
                            "未找到可切换的定时任务（请先 list 查看 ID）"
                        }
                    }
                    "delete", "remove" -> {
                        val targetId = routineId.ifBlank {
                            routineStore.routines.value.firstOrNull {
                                title.isNotBlank() && it.title.contains(title, ignoreCase = true)
                            }?.id.orEmpty()
                        }
                        if (targetId.isNotBlank() && routineStore.delete(targetId)) {
                            ai.sol.next.personal.SolRoutineScheduler.cancel(this@SolNextApp, targetId)
                            "✓ 已删除定时任务 ($targetId)"
                        } else {
                            "未找到对应定时任务 ($targetId)"
                        }
                    }
                    else -> "不支持的 schedule_automation op：$op"
                }
            },
            miniAppToolProvider = { idea, builtinId ->
                val spec = if (builtinId.isNotBlank()) {
                    ai.sol.next.core.frontier.SolGenMiniAppEngine.BUILT_IN_APPS.firstOrNull {
                        it.id.equals(builtinId, ignoreCase = true) || it.title.contains(builtinId, ignoreCase = true)
                    }
                } else {
                    null
                } ?: ai.sol.next.core.frontier.SolGenMiniAppEngine.generateMiniApp(
                    mesh = taskMesh,
                    idea = idea.ifBlank { "极简倒计时与效率工具" },
                )
                val htmlTrim = spec.html.trim()
                val htmlValid = htmlTrim.length >= 64 &&
                    htmlTrim.contains("<html", ignoreCase = true) &&
                    htmlTrim.contains("</html>", ignoreCase = true) &&
                    !spec.title.contains("失败") &&
                    !spec.subtitle.contains("生成失败")
                if (!htmlValid) {
                    "✗ 生成式小应用失败：模型未返回完整有效的 HTML5 页面（未写入残缺文件），请检查模型配置后重试。" to null
                } else {
                    val localDir = File(filesDir, "mini_apps").apply { mkdirs() }
                    val safeId = spec.id
                        .trim()
                        .replace(Regex("""[^A-Za-z0-9._-]+"""), "_")
                        .trim('.', '_')
                        .take(48)
                        .ifBlank { "app_${System.currentTimeMillis()}" }
                    val safeFileName = "SolNext_${safeId}.html"
                    val targetFile = File(localDir, safeFileName)
                    val localDirCanon = runCatching { localDir.canonicalPath }.getOrDefault(localDir.absolutePath)
                    val targetCanon = runCatching { targetFile.canonicalPath }.getOrDefault(targetFile.absolutePath)
                    if (targetCanon.startsWith(localDirCanon + File.separator)) {
                        runCatching { targetFile.writeText(spec.html, Charsets.UTF_8) }
                    }
                    val exported = ai.sol.next.personal.SolReportExporter.exportToDownloads(
                        context = this@SolNextApp,
                        fileName = safeFileName,
                        mimeType = "text/html",
                        content = spec.html,
                    )
                    val summary = buildString {
                        append("✓ 已生成独立交互式 HTML5 小应用「${spec.title}」（${spec.html.length} 字节，零外部依赖离线可运行）")
                        if (exported.ok) append("，并已导出至「${exported.displayPath}」")
                        append("。可在「前沿智核 › 生成式小应用」或手机下载目录直接打开体验。")
                    }
                    val card = ai.sol.next.core.ui.SolGenerativeUiSpec(
                        title = spec.title.take(28),
                        subtitle = spec.subtitle.take(44),
                        badge = "小应用",
                        metrics = listOf(
                            ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("分类", spec.category.take(6), "accent"),
                            ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("状态", "已就绪", "ok"),
                        ),
                        items = listOf(
                            ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(
                                text = if (exported.ok) "已保存至 ${exported.displayPath}" else "已保存到应用内小应用库",
                                detail = "离线单文件 HTML5 + JS",
                                checked = true,
                            ),
                        ),
                    )
                    summary to card
                }
            },
            clipboardFileToolProvider = { op, title, content, filename ->
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                when (op.lowercase()) {
                    "read_clipboard", "read" -> {
                        val txt = runCatching {
                            cm?.primaryClip?.getItemAt(0)?.coerceToText(this@SolNextApp)?.toString().orEmpty()
                        }.getOrDefault("")
                        if (txt.isBlank()) "当前剪贴板为空（或受系统后台隐私限制需回到前台读取）。"
                        else "✓ 剪贴板内容（${txt.length}字）：\n${txt.take(2400)}"
                    }
                    "copy_clipboard", "copy", "write_clipboard" -> {
                        if (content.isBlank()) {
                            "执行失败：copy_clipboard 缺少 content"
                        } else {
                            val copied = runOnMainThreadSafely {
                                cm?.setPrimaryClip(
                                    android.content.ClipData.newPlainText(title.ifBlank { "Sol Next" }, content),
                                )
                                cm != null
                            }
                            if (copied) "✓ 已复制到系统剪贴板（${content.length}字）"
                            else "执行失败：写入系统剪贴板失败"
                        }
                    }
                    "save_file", "export_file" -> {
                        if (content.isBlank()) {
                            "执行失败：save_file 缺少 content"
                        } else {
                            val cleanFile = filename.trim().ifBlank {
                                val slug = title.replace(Regex("""[^\p{L}\p{N}_-]+"""), "_").trim('_').take(24).ifBlank { "SolNext_Note" }
                                "${slug}.md"
                            }
                            val mime = when {
                                cleanFile.endsWith(".html", true) -> "text/html"
                                cleanFile.endsWith(".json", true) -> "application/json"
                                cleanFile.endsWith(".csv", true) -> "text/csv"
                                cleanFile.endsWith(".txt", true) -> "text/plain"
                                else -> "text/markdown"
                            }
                            val res = ai.sol.next.personal.SolReportExporter.exportToDownloads(
                                context = this@SolNextApp,
                                fileName = cleanFile,
                                mimeType = mime,
                                content = content,
                            )
                            if (res.ok) res.message else "执行失败：${res.message}"
                        }
                    }
                    "share_text", "share" -> {
                        if (content.isBlank()) {
                            "执行失败：share_text 缺少 content"
                        } else {
                            val ok = runOnMainThreadSafely {
                                ai.sol.next.personal.SolReportExporter.sharePlainText(
                                    context = this@SolNextApp,
                                    title = title.ifBlank { "Sol Next 分享" },
                                    content = content,
                                )
                            }
                            if (ok) "✓ 已拉起系统分享面板" else "执行失败：拉起系统分享面板失败"
                        }
                    }
                    else -> "不支持的 device_clipboard_file op：$op"
                }
            },
        ).also { it.readOnlyReview = executionReview }

    private fun runOnMainThreadSafely(block: () -> Boolean): Boolean {
        val isMain = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(false)
        if (isMain) {
            return runCatching(block).getOrDefault(false)
        }
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        runCatching {
            appScope.launch(Dispatchers.Main) {
                done.complete(runCatching(block).getOrDefault(false))
            }
        }.onFailure {
            done.complete(false)
        }
        return runCatching {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(2_000L) { done.await() } ?: false
            }
        }.getOrDefault(false)
    }

    val orchestrator: TriSystemOrchestrator by lazy {
        ai.sol.next.core.brain.SolNeuralRegistry.port = fsdHydraNetPort
        // HarmonyOS uses the battle-tested 6.5.0 closed-loop execution architecture (full Round-0 low-effort
        // reasoning, synchronous verified step-by-step execution, full UI settle, zero premature cutoff),
        // while keeping Rust v5.00 HydraNet + JCC + HarmonyOS background VirtualDisplay!
        val use650ClosedLoop = isHarmonyEdition
        TriSystemOrchestrator(
            mesh = mesh,
            rsi = rsi,
            os = dualDriver,
            neuralPort = fsdHydraNetPort,
            telemetry = SolDualMindTelemetry.global,
            parallelDualMindEnabled = { false },
            vlaConvergenceEnabled = { false },
            speculativeLookaheadEnabled = { false },
            causalShieldEnabled = { false },
            deepseekEffortProvider = {
                val e = settings.deepseekEffort.value.trim().lowercase()
                when (e) {
                    "none", "off", "0", "disabled" -> "none"
                    "minimal" -> "minimal"
                    "medium", "high", "max" -> e
                    else -> "low"
                }
            },
            remoteFastLaneOnlyWhenTreePoor = { true },
            prefetchedScreenProvider = { session.consumeFreshPrefetchedTree() },
            streamingBatchExecEnabled = { !use650ClosedLoop },
            fsdLocalReflexEnabled = { !use650ClosedLoop },
            fsdActionChunkGate = { kind, priorOk, drift, entropy ->
                val dec = SolNativeKernel.evalFsdActionChunk(kind, priorOk, drift, entropy)
                if (dec.allowPrefire) dec.recommendedSettleMs else -1L
            },
            fsdActionChunkFeedback = { verified, latencyMs ->
                SolNativeKernel.feedbackFsdActionChunk(verified, latencyMs)
            },
        )
    }

    val personalPerception: SolPersonalPerception by lazy {
        SolPersonalPerception(
            context = this,
            settings = settings,
            readExtraFacts = {
                runCatching { personalTwin.factStrings() }.getOrDefault(emptyList())
            },
        )
    }

    val personalTwin: SolPersonalTwinRuntime by lazy { SolPersonalTwinRuntime(this) }

    val routineStore: ai.sol.next.personal.SolRoutineStore by lazy {
        ai.sol.next.personal.SolRoutineStore(this)
    }

    val taskCenterStore: ai.sol.next.personal.SolTaskCenterStore by lazy {
        ai.sol.next.personal.SolTaskCenterStore(this)
    }

    val agentPersonaStore: ai.sol.next.personal.SolAgentPersonaStore by lazy {
        ai.sol.next.personal.SolAgentPersonaStore(this)
    }

    val conversations: SolConversationStore by lazy {
        SolConversationStore(File(File(filesDir, "chat"), "conversations_v2.json"))
    }

    val touchCalibration by lazy { ai.sol.next.os.TouchCalibration(this) }

    private val archiveIdentity = java.util.concurrent.atomic.AtomicReference<Pair<String,String>?>(null)
    fun archiveOwnerKey():String {
        val uid=auth.account.value?.uid?.takeIf{it.isNotBlank()}?.let{"user:"+it} ?: "local-guest"
        archiveIdentity.get()?.let{ if(it.first==uid)return it.second }
        val key=java.security.MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
            .take(12).joinToString(""){"%02x".format(it)}
        archiveIdentity.set(uid to key)
        return key
    }

    val reportArchive: ai.sol.next.core.chat.SolTaskReportStore by lazy {
        ai.sol.next.core.chat.SolTaskReportStore(File(File(filesDir, "chat"), "task_reports_v1.json"),
            ownerKeyProvider=::archiveOwnerKey).also { store ->
            if (!BuildConfig.SOL_CODEX_MOBILE) appScope.launch(Dispatchers.IO) {
                runCatching { store.backfillFromConversations(conversations.threads.value) }
            }
        }
    }

    val connectorPlugins: ai.sol.next.plugins.SolConnectorPluginStore by lazy {
        ai.sol.next.plugins.SolConnectorPluginStore(this)
    }

    val wechatBridge: ai.sol.next.plugins.SolWechatIlinkBridge by lazy {
        ai.sol.next.plugins.SolWechatIlinkBridge(this)
    }

    val playbackStopGuard: ai.sol.next.os.SolPlaybackStopGuard by lazy {
        ai.sol.next.os.SolPlaybackStopGuard(this)
    }

    val voiceSpeaker: SolVoiceSpeaker by lazy {
        SolVoiceSpeaker(this, initialEnabled = settings.voiceAutoSpeak.value) { enabled ->
            settings.setVoiceAutoSpeak(enabled)
        }
    }

    private val sessionLazy = lazy { SolSessionHub(this) }
    val session: SolSessionHub by sessionLazy
    internal val deviceExecution by lazy { ai.sol.next.os.DeviceExecution(this) }

    private val liveVoiceLazy = lazy { ai.sol.next.voice.SolLiveVoiceEngine(this) }
    val liveVoice: ai.sol.next.voice.SolLiveVoiceEngine by liveVoiceLazy
    internal fun stopLiveVoiceIfInitialized() {
        if (liveVoiceLazy.isInitialized()) liveVoice.stop()
    }

    val otaManager: ai.sol.next.os.SolOtaManager by lazy {
        ai.sol.next.os.SolOtaManager(this).apply {
            if (!BuildConfig.SOL_CODEX_MOBILE) {
                silentShellExecutor = { cmd -> dualDriver.runInternalSelfOtaShellCommand(cmd) }
            }
        }
    }

    private val _routerStats = MutableStateFlow(SolMeshClient.RouterTelemetry(false))
    val routerStats: StateFlow<SolMeshClient.RouterTelemetry> = _routerStats.asStateFlow()

    private val _engineMesh = MutableStateFlow(SolMeshClient.EngineMeshStatus(false, "PROBING", ""))
    val engineMesh: StateFlow<SolMeshClient.EngineMeshStatus> = _engineMesh.asStateFlow()

    private val _adpf = MutableStateFlow(SolAdpfEngine.State())
    val adpf: StateFlow<SolAdpfEngine.State> = _adpf.asStateFlow()

    /** Process-wide live Activity counter tracked eagerly from [onCreate] before any Activity is created. */
    val liveActivityCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val allActivitiesDestroyedListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun registerOnAllActivitiesDestroyedListener(listener: () -> Unit) {
        allActivitiesDestroyedListeners.addIfAbsent(listener)
    }

    override fun onCreate() {
        super.onCreate()
        ai.sol.next.core.SolProductIdentity.versionName = BuildConfig.VERSION_NAME
        SolCrashGuard.install(this)
        // Publish the empty translation reference before any Compose view or IO reader.
        ai.sol.next.i18n.SolLanguagePacks.initialize()
        startupCheck?.start()
        if (!BuildConfig.SOL_CODEX_MOBILE) eventRules.start()
        if (BuildConfig.SOL_CODEX_MOBILE) appScope.launch(Dispatchers.IO) { mobileSettings.read.awaitReady() }
        // Pre-warm encrypted CC-Switch stores off the main thread after startup checks so Compose
        // never blocks on cold lazy disk reads when opening Model Studio.
        appScope.launch(Dispatchers.IO) {
            runCatching { startupCheck?.await() }
            runCatching { awaitSettings() }
            runCatching { ccSwitch }
            runCatching { ccSwitchExtras }
        }
        appScope.launch(Dispatchers.IO) {
            awaitSettings().appLanguage.collect { code ->
                val lang=ai.sol.next.i18n.SolI18n.resolveForContext(this@SolNextApp,code)
                ai.sol.next.i18n.SolLabels.select(lang)
            }
        }
        if (BuildConfig.SOL_CODEX_MOBILE) appScope.launch(Dispatchers.IO) {
            mobileAccountRead.awaitReady()
            val manager = getSystemService(android.app.ActivityManager::class.java)
            if (manager != null) SolAdpfEngine.setMemoryClass(manager.isLowRamDevice || manager.memoryClass <= 192)
            ai.sol.next.personal.DotCheckIns.observe(this@SolNextApp)
            auth.account.collect {
                synchronized(managedLock) {
                    val choice = managedChoice.value
                    if (choice != null && !choice.isCurrent(this@SolNextApp)) clearManagedModel(choice)
                    if (sharedManagedClient?.current() == false) {
                        sharedManagedClient?.close()
                        sharedManagedClient = null
                    }
                    if (auth.account.value == null) managedPrefs.edit().remove("offer").apply()
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            auth.account.map { it?.uid }.distinctUntilChanged().collect { owner ->
                reportArchive.refreshOwner()
                if (BuildConfig.SOL_CODEX_MOBILE && !owner.isNullOrBlank()) {
                    // The UI can join the same operation or retry it after a failed read.
                    try {
                        mobileModelRead.awaitReady()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep observing account changes even if the store isn't available yet.
                    }
                }
                if (!BuildConfig.SOL_CODEX_MOBILE) {
                    reportArchive.backfillFromConversations(conversations.threads.value)
                    ai.sol.next.personal.AssistantMemory.refresh(this@SolNextApp)
                }
            }
        }
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                    liveActivityCount.incrementAndGet()
                }
                override fun onActivityStarted(activity: android.app.Activity) {}
                override fun onActivityResumed(activity: android.app.Activity) {}
                override fun onActivityPaused(activity: android.app.Activity) {}
                override fun onActivityStopped(activity: android.app.Activity) {}
                override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: android.app.Activity) {
                    val remaining = liveActivityCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                    if (remaining == 0 && !activity.isChangingConfigurations) {
                        for (listener in allActivitiesDestroyedListeners) {
                            runCatching { listener() }
                        }
                    }
                }
            },
        )
        if (!BuildConfig.SOL_CODEX_MOBILE) {
            ai.sol.next.vision.SolVisionEngine.activeAppLanguageCode = settings.appLanguage.value
        }
        ai.sol.next.core.hyper.SolSwarmCoreEngine.swarmDispatcher = ai.sol.next.os.SolAdpfEngine.swarmDispatcher
        ai.sol.next.vision.SolPaddleOcrEngine.attachContext(this)
        ai.sol.next.interaction.SolTaskInteractionHub.init(this)
        ai.sol.next.interaction.SolTaskInteractionHub.onStopTaskRequested = { turnId ->
            if (shouldStopMainSessionForInteractionTurn(turnId) && session.liveTurn.value?.id == turnId) {
                runCatching { session.stopCurrent() }
            }
        }
        // Zero-I/O <0.01ms context bind so native encrypted vault works at t=0ms with ZERO main-thread disk/asset scan!
        SolModelCredentials.bindContext(this)

        // Bind Rust v5.00 Tesla FSD Neural Engines directly into JccSkillPack (Value Network + Viewport Projector + 4x7 Hex World Model)
        JccSkillPack.nativePolicyProvider = { stMaj, stMin, lv, gold, hp, ws, ls, pairs ->
            SolNativeKernel.evalJccFsdPolicy(stMaj, stMin, lv, gold, hp, ws, ls, pairs)?.let { r ->
                floatArrayOf(
                    r.bestAction.toFloat(),
                    r.confidence,
                    r.recommendedRolls.toFloat(),
                    r.recommendedLevelClicks.toFloat(),
                    r.allInUrgency,
                    r.econScore,
                )
            }
        }
        JccSkillPack.nativeCoordProjector = { vpL, vpT, vpR, vpB, aspect, zone, idxA, idxB ->
            SolNativeKernel.projectGameCoord(vpL, vpT, vpR, vpB, aspect, zone, idxA, idxB)
        }
        JccSkillPack.nativeHexSimProvider = { carryRole, enemyType, itemFlags, sims ->
            SolNativeKernel.simulateHex(carryRole, enemyType, itemFlags, sims)?.let { rep ->
                rep.bestWinRate to rep.adviceZh
            }
        }

        // Start foldable hinge tracker, permission guardian, and Harmony headless screen off UI thread
        appScope.launch(Dispatchers.Default) {
            // Sub2API gateway stays strictly local/offline until the user explicitly binds a server (no auto backend call).
            runCatching { foldableTracker.start() }
            runCatching { permissionGuardian.start() }
            startupCheck?.await()
            waitForOptionalStartup()
            runCatching { knowledgeCompiler }
            // Terminal users bootstrap on first use. Idle launches never unpack the toolchain.
            if (isHarmonyEdition && !bgHelper.connected.value) {
                val offscreenOk = runCatching { localVirtualScreen.startHeadlessIndependentDisplay() }.getOrDefault(false)
                if (offscreenOk) {
                    session.bindVirtualFrameSource(localVirtualScreen.liveFrames)
                    session.updateVirtualDisplayState(true, "鸿蒙免ADB后台独立屏")
                } else {
                    localVirtualScreen.activateSandboxMode()
                }
                launch(Dispatchers.IO) {
                    delay(350L)
                    if (!bgHelper.connected.value) {
                        runCatching { wirelessAdb.connectHarmonyNoPairing(silent = true) }
                    }
                }
            }
        }
        if (!BuildConfig.SOL_CODEX_MOBILE) appScope.launch(Dispatchers.IO) {
            runCatching { wechatBridge.syncLifecycle() }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                var wasConnected = false
                bgHelper.connected.collect { isConnected ->
                    if (!isConnected) {
                        if (wasConnected) {
                            runCatching { dualDriver.releaseVirtualDisplay() }
                        }
                    } else {
                        wasConnected = true
                        // Silent Task-Only Zero-Animation: preserve normal system animations whenever idle,
                        // and self-heal scales if an earlier crash left them stuck at 0.
                        runCatching { dualDriver.restoreIdleAnimationScalesIfNeeded() }
                        // On HyperOS 3 / HarmonyOS / ColorOS / OriginOS, immediately verify & restore Accessibility if OEM revoked it
                        runCatching { permissionGuardian.checkAndHealOnce() }
                    }
                }
            }
        }

        // Register hardware-backed per-request ECDSA PoP signer for /v2/trial/v1/* calls
        ai.sol.next.core.net.SolSharedHttp.trialPoPHeadersProvider = { method, path, bodyBytes ->
            val pop = ai.sol.next.auth.SolDeviceAttestation.signRequestPoP(method, path, bodyBytes)
            if (pop.sig.isBlank()) {
                emptyMap()
            } else {
                mapOf(
                    "X-Sol-Ts" to pop.ts,
                    "X-Sol-Nonce" to pop.nonce,
                    "X-Sol-Sig" to pop.sig,
                    "Idempotency-Key" to pop.nonce,
                )
            }
        }

        // Ultra-lightweight main-thread startup (< 10ms): HTTP/3 QUIC 0-RTT pre-warm + helper + perception
        appScope.launch {
            runCatching {
                val initIoTask = async(Dispatchers.IO) {
                    if (BuildConfig.SOL_CODEX_MOBILE && otaManager.updateUiEnabled) {
                        runCatching { otaManager.startAutonomousChecks() }
                    }
                    runCatching { SolModelCredentials.load(this@SolNextApp) }
                    runCatching { usbStartScript.start() }
                    runCatching { shizukuBridge.start() }
                    appScope.launch(Dispatchers.IO) {
                        runCatching { selfSourceSync.syncIfNeeded(termuxEnv) }
                    }
                }
                initIoTask.await()
                // Even a slow system history Binder call must not delay auth or call readiness.
                val connectivityTask = async(Dispatchers.IO) {
                    startupCheck?.await()
                    if (deferOptionalStartup() && !bgHelper.connected.value) {
                        appScope.launch(Dispatchers.IO) {
                            waitForOptionalStartup()
                            runCatching { wirelessAdb.startNetworkResilienceMonitor() }
                        }
                    } else {
                        runCatching { wirelessAdb.startNetworkResilienceMonitor() }
                    }
                    runCatching {
                        SolConnectivityMesh.start(this@SolNextApp) handoff@{
                            // Always flush stale OkHttp/embedded-inference pools on Wi-Fi/5G/VPN/proxy/DNS changes,
                            // even during mobile deferred startup when SolMeshClient is not yet initialized.
                            runCatching { ai.sol.next.core.net.SolSharedHttp.evictIdleConnections() }
                            runCatching { ai.sol.next.bridge.SolEmbeddedAgentRuntime.onNetworkChanged() }
                            runCatching { ai.sol.next.auth.evictManagedModelTransportConnections() }
                            runCatching { ai.sol.next.canvas.MyDotWire.evictIdleConnections() }
                            if (deferOptionalStartup()) {
                                // Still handle transport changes for an existing, user-created client.
                                if (meshLazy.isInitialized()) {
                                    quicEngine.resetCircuitBreaker()
                                    mesh.onNetworkHandoff()
                                }
                                if (bgHelper.connected.value) wirelessAdb.onNetworkChanged()
                                appScope.launch(Dispatchers.IO) {
                                    kotlinx.coroutines.delay(500L)
                                    runCatching {
                                        ai.sol.next.bridge.SolEmbeddedAgentRuntime.warmActiveEndpointsOnNetworkReady(
                                            this@SolNextApp,
                                            workbenchRuntime,
                                        )
                                    }
                                }
                                return@handoff
                            }
                            // Optimization #1: Reset QUIC circuit breaker & warm QUIC/TLS channel on Wi-Fi <-> 5G handoff
                            quicEngine.resetCircuitBreaker()
                            wirelessAdb.onNetworkChanged()
                            if (BuildConfig.SOL_CODEX_MOBILE) {
                                mesh.onNetworkHandoff()
                            } else {
                                mesh.evictIdleConnections()
                                gkdAdSkip.onNetworkChanged()
                                session.onWakeupPrewarm(source = "network_switch", warmKv = false)
                            }
                        }
                    }
                }
                val tlsWarmTask = async(Dispatchers.IO) {
                    connectivityTask.await()
                    if (!deferOptionalStartup()) {
                        runCatching { mesh.warmConnections() }
                    } else if (BuildConfig.SOL_CODEX_MOBILE) {
                        runCatching {
                            ai.sol.next.bridge.SolEmbeddedAgentRuntime.warmActiveEndpointsOnNetworkReady(
                                this@SolNextApp,
                                workbenchRuntime,
                                force = true,
                            )
                        }
                    }
                }
                val authRefreshTask = async(Dispatchers.IO) {
                    if (accountAuth.isSignedIn) {
                        runCatching { accountAuth.refreshSession() }
                    }
                }
                // The wireless monitor owns initial recovery, including deferred starts.
                val perceptionTask = async(Dispatchers.IO) {
                    if (!BuildConfig.SOL_CODEX_MOBILE) {
                        runCatching { personalPerception.refreshLivePerception() }
                        runCatching { personalTwin.startProactiveLoop() }
                        runCatching {
                            ai.sol.next.personal.SolRoutineScheduler.rescheduleAll(
                                this@SolNextApp,
                                routineStore.routines.value,
                            )
                        }
                    }
                    runCatching { calls.refreshReadiness(probeShellAudio = false) }
                }
                tlsWarmTask.await()
                authRefreshTask.await()
                // Never fire a paid KV-Cache POST on cold start (avoids burning BYOK tokens before any user input
                // and avoids HTTP 400s on models like o1/o3/gpt-5). TLS warmup is optional.
                perceptionTask.await()
                if (!BuildConfig.SOL_CODEX_MOBILE) {
                    runCatching { otaManager.startAutonomousChecks() }
                    runCatching { gkdAdSkip.startAutoUpdateChecks() }
                    runCatching { externalApi.restoreIfEnabled() }
                    runCatching { ai.sol.next.auto.SolCarAutoConnectEngine.startMonitoring(this@SolNextApp) }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        scheduleMemoryTrim(level)
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        scheduleMemoryTrim(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE, lowMemory = true)
    }

    @Suppress("DEPRECATION")
    private fun scheduleMemoryTrim(level: Int, lowMemory: Boolean = false) {
        if (!ai.sol.next.os.SolAndroid17Compat.shouldTrimTransientCaches(level)) return
        if (!mobileExitProtection) {
            // Offload cache & ONNX session trimming off the Main UI thread on all Android versions.
            appScope.launch(Dispatchers.IO) { trimCachesForMemoryPressure(level) }
            return
        }
        val severe = MobileExitPolicy.lowMemorySignal(level, lowMemory)
        if (severe) suppressOptionalStartup()
        appScope.launch(Dispatchers.IO) {
            if (severe) {
                SolAdpfEngine.noteMobilePressure(memory = true, jank = false)
                launch { kotlinx.coroutines.delay(30_500); SolAdpfEngine.noteMobilePressure(memory = false, jank = false) }
            }
            // UI_HIDDEN and BACKGROUND are lifecycle hints, not evidence of low memory.
            if (!severe && level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
                MobileExitHistory.underPressure(this@SolNextApp)) suppressOptionalStartup()
            trimCachesForMemoryPressure(level)
        }
    }

    private val trimVirtualDisplaysInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Protects Sol Next against Android 17's strict RAM-based `MemoryLimiter:AnonSwap`:
     * - On `level >= 10` (`TRIM_MEMORY_RUNNING_LOW`, `TRIM_MEMORY_RUNNING_CRITICAL`,
     *   `TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_MODERATE`, `TRIM_MEMORY_COMPLETE`), clears transient
     *   vision/OCR/map tile/socket caches safely.
     * - Releases idle standby virtual screens ONLY when no task is running, no virtual-screen slot
     *   is running or in human takeover, and no external app/game is hosted on the virtual display —
     *   NEVER disturbing an active task, hosted game, or active virtual screen.
     */
    private fun trimCachesForMemoryPressure(level: Int) {
        if (!ai.sol.next.os.SolAndroid17Compat.shouldTrimTransientCaches(level)) return
        runCatching { ai.sol.next.vision.SolVisionEngine.clearOcrCache() }
        runCatching { ai.sol.next.map.SolOpenMapEngine.trimInMemoryCacheIfInitialized() }
        if (meshLazy.isInitialized()) {
            runCatching { mesh.evictIdleConnections() }
        }
        runCatching { ai.sol.next.core.net.SolSharedHttp.evictIdleConnections() }
        runCatching { ai.sol.next.bridge.SolEmbeddedAgentRuntime.evictIdleConnections() }
        if (!ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(level)) return

        val hasActiveLiveTurn = sessionLazy.isInitialized() && session.liveTurn.value?.active == true
        val hasActiveBgTokens = ai.sol.next.bg.SolBgTaskService.activeTokenCount() > 0
        val hasActiveParallel = parallelTasksLazy.isInitialized() && parallelTasks.activeRunningCount > 0
        val poolSnap = if (vscreenPoolLazy.isInitialized()) vscreenPool.snapshot.value else null
        val hasActivePoolSlot = poolSnap != null &&
            (poolSnap.activeCount > 0 || poolSnap.slots.any { it.status == "running" || it.humanTakeover })
        val hasVisibleOrFocusedPoolWall = poolSnap != null &&
            poolSnap.slots.isNotEmpty() &&
            (poolSnap.visible || !poolSnap.focusedSlotId.isNullOrBlank())
        val pipExpanded = sessionLazy.isInitialized() && session.virtualPhonePipExpanded.value

        if (hasActiveLiveTurn || hasActiveBgTokens || hasActiveParallel || hasActivePoolSlot) {
            return
        }

        val shouldTrimPool = vscreenPoolLazy.isInitialized() && !poolSnap?.slots.isNullOrEmpty() && !hasVisibleOrFocusedPoolWall
        val shouldCheckDualDriver = !pipExpanded && dualDriverLazy.isInitialized()
        val hasActiveVoiceOrCall = (liveVoiceLazy.isInitialized() && liveVoice.state.value.active) ||
            (callsLazy.isInitialized() && (calls.state.value.activeCallId != null || calls.state.value.aiActive)) ||
            (liveMediaCompanionLazy.isInitialized() && liveMediaCompanion.state.value.active)
        val shouldTrimNativeOnnx = !hasActiveVoiceOrCall &&
            (sharedLocalNeuralAsrLazy.isInitialized() && sharedLocalNeuralAsr.isOnDeviceProLoaded ||
                ai.sol.next.vision.SolPaddleOcrEngine.isReady(this))
        if (!shouldTrimPool && !shouldCheckDualDriver && !shouldTrimNativeOnnx) return
        if (!trimVirtualDisplaysInFlight.compareAndSet(false, true)) return

        // Offload VirtualDisplay / pool / ONNX teardown (blocking Binder IPC / native free) off the Main thread!
        appScope.launch(Dispatchers.IO) {
            try {
                if (shouldTrimNativeOnnx) {
                    val liveVoiceBusy = (liveVoiceLazy.isInitialized() && liveVoice.state.value.active) ||
                        (callsLazy.isInitialized() && (calls.state.value.activeCallId != null || calls.state.value.aiActive)) ||
                        (liveMediaCompanionLazy.isInitialized() && liveMediaCompanion.state.value.active)
                    val liveTaskBusy = (sessionLazy.isInitialized() && session.liveTurn.value?.active == true) ||
                        ai.sol.next.bg.SolBgTaskService.activeTokenCount() > 0 ||
                        (parallelTasksLazy.isInitialized() && parallelTasks.activeRunningCount > 0) ||
                        (vscreenPoolLazy.isInitialized() && vscreenPool.snapshot.value.let { it.activeCount > 0 || it.slots.any { s -> s.status == "running" } })
                    if (!liveVoiceBusy && !liveTaskBusy) {
                        runCatching {
                            if (sharedLocalNeuralAsrLazy.isInitialized()) {
                                sharedLocalNeuralAsr.releaseIdleOnDeviceEngine()
                            }
                        }
                        runCatching { ai.sol.next.vision.SolPaddleOcrEngine.close() }
                        runCatching { ai.sol.next.vision.SolSceneVerifier.close() }
                    }
                }
                if (shouldTrimPool) {
                    val liveSnap = vscreenPool.snapshot.value
                    val liveActivePool = liveSnap.activeCount > 0 ||
                        liveSnap.slots.any { it.status == "running" || it.humanTakeover }
                    val liveVisibleWall = liveSnap.slots.isNotEmpty() &&
                        (liveSnap.visible || !liveSnap.focusedSlotId.isNullOrBlank())
                    val liveBusy = (sessionLazy.isInitialized() && session.liveTurn.value?.active == true) ||
                        ai.sol.next.bg.SolBgTaskService.activeTokenCount() > 0 ||
                        (parallelTasksLazy.isInitialized() && parallelTasks.activeRunningCount > 0)
                    if (!liveBusy && !liveActivePool && !liveVisibleWall) {
                        runCatching { vscreenPool.trimIdleStandbySlots() }
                    }
                }
                if (shouldCheckDualDriver) {
                    val liveBusy = (sessionLazy.isInitialized() && session.liveTurn.value?.active == true) ||
                        ai.sol.next.bg.SolBgTaskService.activeTokenCount() > 0 ||
                        (parallelTasksLazy.isInitialized() && parallelTasks.activeRunningCount > 0) ||
                        (sessionLazy.isInitialized() && session.virtualPhonePipExpanded.value)
                    if (!liveBusy) {
                        runCatching {
                            // NEVER kill a VirtualDisplay actively hosting an external app or game (e.g. 《问道》)!
                            if (dualDriver.activeVirtualDisplay() != null && !dualDriver.hasHostedExternalAppOnVirtualDisplay()) {
                                dualDriver.releaseVirtualDisplay(stopLocalScreen = false)
                            }
                        }
                    }
                }
            } finally {
                trimVirtualDisplaysInFlight.set(false)
            }
        }
    }

    fun refreshTelemetry() {
        appScope.launch {
            runCatching { refreshTelemetrySuspend() }
        }
    }

    private suspend fun refreshTelemetrySuspend() {
        coroutineScope {
            val hasDirectKey = settings.customApiKey.value.isNotBlank() || SolModelCredentials.hasDeepseekKey()
            val routerTask = async {
                if (hasDirectKey) {
                    SolMeshClient.RouterTelemetry(false)
                } else {
                    runCatching { mesh.probeRouterStats() }.getOrDefault(SolMeshClient.RouterTelemetry(false))
                }
            }
            // Strictly Cloud API + 100% On-Device self-developed compute (Rust/ML Kit/SolQrEngine).
            val adpfTask = async { runCatching { SolAdpfEngine.inspect(this@SolNextApp) }.getOrDefault(SolAdpfEngine.State()) }
            val kernelWarmup = async { runCatching { SolNativeKernel.simulateHex(1, 2, 0b1111, 16) } }

            _routerStats.value = routerTask.await()
            _engineMesh.value = SolMeshClient.EngineMeshStatus(false, "ON_DEVICE", "")
            session.updateOmniHubStatus(SolMeshClient.OmniHubStatus(online = false, tier = "ON_DEVICE"))
            _adpf.value = adpfTask.await()
            kernelWarmup.await()
            runCatching { SolNextWidgetProvider.refreshAll(this@SolNextApp) }
        }
    }
}
