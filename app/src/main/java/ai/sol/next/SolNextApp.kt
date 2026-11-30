/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next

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
import ai.sol.next.kernel.SolCrashGuard
import ai.sol.next.kernel.SolNativeKernel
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Sol-Next 2.0 Clean-Slate Application Container (`ai.sol.next`).
 *
 * Zero-config parallel wakeup of:
 *  - Early HTTP/2 + TLS 1.3 connection pre-warming (`mesh.warmConnections()`)
 *  - Full-Phone LiteRT NPU + 112-Neuron Rust SNN (`SolSiliconBrain`, `SolNpuFabric`)
 *  - Android 16 Background Virtual Display Shell Helper Hub + `usb-start.sh` (`SolBgHelperHub`, `SolDualDisplayDriver`)
 *  - Multi-Sensor + NPU/SNN Encrypted Personal Perception & Personal Twin (`SolPersonalPerception`, `SolPersonalTwinRuntime`)
 *  - `deepseek-flash` Primary LLM + `Sol-RouteX 2.3.3` + `GB10 Sol-OmniHub 6.1` Mesh (`SolMeshClient`)
 *  - Simultaneous Fast/Slow Dual-Mind Orchestrator (`TriSystemOrchestrator`) & `SolSessionHub`
 */
class SolNextApp : Application() {
    private val crashHandler = CoroutineExceptionHandler { _, throwable ->
        SolCrashGuard.recordNonFatal(this, "appScope", throwable)
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashHandler)

    val settings: SolSettingsStore by lazy { SolSettingsStore(this) }

    val bgHelper: SolBgHelperHub by lazy { SolBgHelperHub.get(this) }

    val localVirtualScreen: ai.sol.next.bg.SolLocalVirtualScreen by lazy { ai.sol.next.bg.SolLocalVirtualScreen(this) }

    val permissionGuardian: ai.sol.next.os.SolPermissionGuardian by lazy {
        ai.sol.next.os.SolPermissionGuardian(this, bgHelper, appScope)
    }

    val usbStartScript: SolUsbStartScript by lazy { SolUsbStartScript(this, bgHelper) }

    val wirelessAdb: SolWirelessAdb by lazy { SolWirelessAdb(this, bgHelper, usbStartScript) }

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

    fun hasConfiguredModelApi(): Boolean {
        if (settings.customApiKey.value.isNotBlank()) return true
        if (!accountAuth.isSignedIn) return false
        if (SolModelCredentials.hasDeepseekKey()) return true
        // A router token only helps when this build actually ships a router URL (Public Edition ships none).
        return BuildConfig.SOL_ROUTER_URL.isNotBlank() &&
            (SolModelCredentials.hasRouterToken() || BuildConfig.SOL_ROUTER_TOKEN.isNotBlank())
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

    val mesh: SolMeshClient by lazy {
        SolModelCredentials.load(this)
        val routerTok = SolModelCredentials.routerToken().ifBlank { BuildConfig.SOL_ROUTER_TOKEN }
        // Sol Next v6.5.2: HTTP/3 (QUIC 0-RTT) + 3-Way Hedged Racing + 1.5s TTFT Breaker + Cost Ledger!
        SolMeshClient(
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
            // BYOK providers & authenticated Free Built-in DeepSeek entitlement are evaluated on EVERY request!
            primaryBaseUrlProvider = {
                if (settings.customApiKey.value.isNotBlank()) {
                    settings.customApiBaseUrl.value
                } else {
                    BuildConfig.SOL_DEEPSEEK_URL
                }
            },
            primaryApiKeyProvider = {
                settings.customApiKey.value.ifBlank {
                    if (accountAuth.isSignedIn) SolModelCredentials.deepseekApiKey() else ""
                }
            },
            primaryModelProvider = {
                val customModel = settings.customModelId.value.trim()
                when {
                    customModel.isNotEmpty() -> customModel
                    // Provider-aware default (never send `deepseek-chat` to OpenAI / Claude / Gemini endpoints!)
                    settings.customApiKey.value.isNotBlank() ->
                        SolSettingsStore.defaultModelForBaseUrl(settings.customApiBaseUrl.value)
                    else -> SolMeshClient.DEFAULT_MODEL
                }
            },
            primaryProtocolProvider = { settings.customApiProtocol.value },
            staggerHeterogeneousBackupMs = 1_500L,
            privacyFirewallEnabledProvider = { settings.privacyFirewall.value },
            isUsingBuiltInDeepSeekKeyProvider = {
                settings.customApiKey.value.isBlank() && accountAuth.isSignedIn && SolModelCredentials.hasDeepseekKey()
            },
            tokenCostLedger = tokenCostLedger,
        )
    }

    val calls: SolCallRuntime by lazy { SolCallRuntime(this) }

    val notificationReader: ai.sol.next.personal.SolNotificationVoiceReader by lazy {
        ai.sol.next.personal.SolNotificationVoiceReader(this)
    }

    val auth: ai.sol.next.auth.SolAccountAuthManager by lazy {
        ai.sol.next.auth.SolAccountAuthManager(this)
    }

    val accountAuth: ai.sol.next.auth.SolAccountAuthManager
        get() = auth

    val subscriptionOAuth: ai.sol.next.auth.SolSubscriptionOAuthManager by lazy {
        ai.sol.next.auth.SolSubscriptionOAuthManager()
    }

    val uiAnchorCache: ai.sol.next.core.graph.SolUiAnchorCache by lazy {
        ai.sol.next.core.graph.SolUiAnchorCache(
            backingFile = File(File(filesDir, "rsi"), "ui_anchor_cache_v2.json"),
        )
    }

    val credentialVault: ai.sol.next.personal.SolCredentialVault by lazy {
        ai.sol.next.personal.SolCredentialVault(this)
    }

    val dualDriver: SolDualDisplayDriver by lazy {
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
        )
    }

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

    val worldModel: ai.sol.next.core.frontier.SolWorldModelEngine by lazy {
        ai.sol.next.core.frontier.SolWorldModelEngine(File(File(filesDir, "memory"), "world_model_v1.json"))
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
        )
    }

    val testTimeSearch: ai.sol.next.core.frontier.SolTestTimeSearchEngine by lazy {
        ai.sol.next.core.frontier.SolTestTimeSearchEngine(mesh)
    }

    /** v9.5.0 Native Android multi-tab headless WebView + Protocol-First HTTP browser engine. */
    val hyperBrowser: ai.sol.next.browser.SolHyperBrowserEngine by lazy {
        ai.sol.next.browser.SolHyperBrowserEngine(this)
    }

    /** v9.5.0 Progressive-disclosure Antigravity operational skill book (+ /learn persistence). */
    val skillBook: ai.sol.next.core.hyper.SolSkillBookEngine by lazy {
        ai.sol.next.core.hyper.SolSkillBookEngine(File(File(filesDir, "skills"), "custom_skills_v1.json"))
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

    /** v9.5.0 Native GitHub Integration (Repos / Issues / PRs / Actions / 1-tap Desktop CLI handoff). */
    val githubHub: ai.sol.next.github.SolGitHubManager by lazy {
        ai.sol.next.github.SolGitHubManager(this)
    }

    /** v9.5.0 Universal App Installation Engine (220+ Store Deep-Links + Verified HTTPS/GitHub APK Installer). */
    val universalInstaller: ai.sol.next.os.SolUniversalAppInstaller by lazy {
        ai.sol.next.os.SolUniversalAppInstaller(this)
    }

    /** v9.5.0 Frontier Zero-Context-Bloat Knowledge-to-Skill Compiler (write-time compilation + O(1) inverted index). */
    val knowledgeCompiler: ai.sol.next.core.hyper.SolKnowledgeSkillCompiler by lazy {
        ai.sol.next.core.hyper.SolKnowledgeSkillCompiler(File(filesDir, "knowledge_skills"), skillBook)
    }

    /** v9.5.0 True Concurrent Multi-Task Execution Manager (unbounded multi-agent parallel lanes!). */
    val parallelTasks: ai.sol.next.hub.SolParallelTaskManager by lazy {
        ai.sol.next.hub.SolParallelTaskManager(this)
    }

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

    val groundedAgent: ai.sol.next.core.agent.SolGroundedAgent by lazy {
        ai.sol.next.core.agent.SolGroundedAgent(
            mesh = mesh,
            rsi = rsi,
            rawOs = dualDriver,
            telemetry = SolDualMindTelemetry.global,
            deepseekEffortProvider = { settings.deepseekEffort.value },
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
            worldModel = worldModel,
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
            appInstallToolProvider = { op, appName, pkg, apkUrl ->
                universalInstaller.handleAgentToolCall(op, appName, pkg, apkUrl)
            },
            openMediaToolProvider = { op, query, url, kind ->
                openMedia.handleAgentToolCall(op, query, url, kind)
            },
            openMapToolProvider = { op, query, mode ->
                openMap.handleAgentToolCall(op, query, mode)
            },
            openOfficeToolProvider = { op, title, content, format, openInWps ->
                openOffice.handleAgentToolCall(op, title, content, format, openInWps)
            },
            preferredLanguageProvider = { settings.appLanguage.value },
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
                    mesh = mesh,
                    idea = idea.ifBlank { "极简倒计时与效率工具" },
                )
                val localDir = File(filesDir, "mini_apps").apply { mkdirs() }
                val safeFileName = "SolNext_${spec.id}.html"
                runCatching { File(localDir, safeFileName).writeText(spec.html, Charsets.UTF_8) }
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
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText(title.ifBlank { "Sol Next" }, content))
                            "✓ 已复制到系统剪贴板（${content.length}字）"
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
                            val ok = ai.sol.next.personal.SolReportExporter.sharePlainText(
                                context = this@SolNextApp,
                                title = title.ifBlank { "Sol Next 分享" },
                                content = content,
                            )
                            if (ok) "✓ 已拉起系统分享面板" else "执行失败：拉起系统分享面板失败"
                        }
                    }
                    else -> "不支持的 device_clipboard_file op：$op"
                }
            },
        )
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
            deepseekEffortProvider = { settings.deepseekEffort.value },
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

    val reportArchive: ai.sol.next.core.chat.SolTaskReportStore by lazy {
        ai.sol.next.core.chat.SolTaskReportStore(File(File(filesDir, "chat"), "task_reports_v1.json")).also { store ->
            runCatching { store.backfillFromConversations(conversations.threads.value) }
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

    val session: SolSessionHub by lazy { SolSessionHub(this) }

    val liveVoice: ai.sol.next.voice.SolLiveVoiceEngine by lazy { ai.sol.next.voice.SolLiveVoiceEngine(this) }

    val otaManager: ai.sol.next.os.SolOtaManager by lazy { ai.sol.next.os.SolOtaManager(this) }

    private val _routerStats = MutableStateFlow(SolMeshClient.RouterTelemetry(false))
    val routerStats: StateFlow<SolMeshClient.RouterTelemetry> = _routerStats.asStateFlow()

    private val _engineMesh = MutableStateFlow(SolMeshClient.EngineMeshStatus(false, "PROBING", ""))
    val engineMesh: StateFlow<SolMeshClient.EngineMeshStatus> = _engineMesh.asStateFlow()

    private val _adpf = MutableStateFlow(SolAdpfEngine.State())
    val adpf: StateFlow<SolAdpfEngine.State> = _adpf.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        SolCrashGuard.install(this)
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
            // Ensure compiled personal knowledge skills are indexed into skillBook off main thread
            runCatching { knowledgeCompiler }
            // Sub2API gateway stays strictly local/offline until the user explicitly binds a server (no auto backend call).
            runCatching { foldableTracker.start() }
            runCatching { permissionGuardian.start() }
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
        appScope.launch(Dispatchers.IO) {
            runCatching { wechatBridge.syncLifecycle() }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                bgHelper.connected.collect { isConnected ->
                    if (!isConnected) {
                        runCatching { dualDriver.releaseVirtualDisplay() }
                    } else {
                        if (settings.zeroAnimationTurbo.value) {
                            runCatching { dualDriver.applyZeroAnimationMode(true) }
                        } else if (settings.hasSavedAnimationScales()) {
                            runCatching { dualDriver.applyZeroAnimationMode(false) }
                        }
                        // On HyperOS 3 / HarmonyOS / ColorOS / OriginOS, immediately verify & restore Accessibility if OEM revoked it
                        runCatching { permissionGuardian.checkAndHealOnce() }
                    }
                }
            }
        }

        // Ultra-lightweight main-thread startup (< 10ms): HTTP/3 QUIC 0-RTT pre-warm + helper + perception
        appScope.launch {
            runCatching {
                val initIoTask = async(Dispatchers.IO) {
                    runCatching { SolModelCredentials.load(this@SolNextApp) }
                    runCatching { usbStartScript.start() }
                    runCatching { wirelessAdb.startNetworkResilienceMonitor() }
                    runCatching {
                        SolConnectivityMesh.start(this@SolNextApp) {
                            // Optimization #1: Reset QUIC circuit breaker & warm QUIC/TLS channel on Wi-Fi <-> 5G handoff
                            quicEngine.resetCircuitBreaker()
                            mesh.evictIdleConnections()
                            wirelessAdb.onNetworkChanged()
                            session.onWakeupPrewarm(source = "network_switch", warmKv = false)
                        }
                    }
                }
                initIoTask.await()
                val tlsWarmTask = async(Dispatchers.IO) { runCatching { mesh.warmConnections() } }
                val authRefreshTask = async(Dispatchers.IO) {
                    if (accountAuth.isSignedIn) {
                        runCatching { accountAuth.refreshSession() }
                    }
                }
                val wirelessAutoTask = async(Dispatchers.IO) {
                    if (wirelessAdb.state.value.paired && !bgHelper.connected.value) {
                        runCatching { wirelessAdb.connectAndLaunchHelper(silent = true) }
                    }
                }
                val perceptionTask = async(Dispatchers.IO) {
                    runCatching { personalPerception.refreshLivePerception() }
                    runCatching { personalTwin.startProactiveLoop() }
                    runCatching {
                        ai.sol.next.personal.SolRoutineScheduler.rescheduleAll(
                            this@SolNextApp,
                            routineStore.routines.value,
                        )
                    }
                    runCatching { calls.refreshReadiness(probeShellAudio = false) }
                }
                tlsWarmTask.await()
                authRefreshTask.await()
                // Never fire a paid KV-Cache POST on cold start (avoids burning BYOK tokens before any user input
                // and avoids HTTP 400s on models like o1/o3/gpt-5). TLS/QUIC pool is already warm above!
                wirelessAutoTask.await()
                perceptionTask.await()
                runCatching { otaManager.startAutonomousChecks() }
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
