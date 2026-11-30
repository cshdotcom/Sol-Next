/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.session

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgTaskService
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.graph.SolSystemReadIntent
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.os.SolNextWidgetProvider
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Shared Live Cognitive Session Hub owned by [SolNextApp].
 *
 * Bridges the 4-tab spatial UI, system-wide floating capsule, Background Virtual Display
 * live video stream + interactive touch/swipe controls, high-risk confirmation gate,
 * and `deepseek-flash` + GB10 `OmniHub 6.1` Simultaneous Fast/Slow Dual-Mind orchestrator.
 */
class SolSessionHub(private val app: SolNextApp) {
    data class ConfirmationPrompt(
        val id: String,
        val title: String,
        val detail: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    data class LiveTurn(
        val id: String,
        val threadId: String,
        val intentText: String,
        val streamedReply: String = "",
        val routeInfo: String = "",
        val system0Fast: Boolean = false,
        val cacheHit: Boolean = false,
        val logs: List<String> = emptyList(),
        val vision: CognitiveEvent.VisionCard? = null,
        val dualMind: CognitiveEvent.DualMindOverlap? = null,
        val jcc: SolMeshClient.JccResult? = null,
        val genUi: ai.sol.next.core.ui.SolGenerativeUiSpec? = null,
        val compiledSkill: String? = null,
        val totalMs: Long? = null,
        val errorMsg: String? = null,
        val statusHint: String = "正在规划下一步…",
        val attachedPreviewBase64: String? = null,
        val active: Boolean = true,
        val steerCount: Int = 0,
        val latestSteer: String? = null,
        /** True for fast casual-chat turns started via [converse] (UI keeps them on Screen 1, never Screen 2). */
        val conversational: Boolean = false,
    )

    /** Emitted exactly once whenever a task or chat turn reaches a terminal state (for voice read-back etc.). */
    data class TurnOutcome(
        val turnId: String,
        val intent: String,
        val reply: String,
        val verified: Boolean,
        val error: String? = null,
        val conversational: Boolean = false,
        /** True when the failure means the user must configure an API key first (show "去配置 API"). */
        val needsApiKeyConfig: Boolean = false,
    )

    /** Local 0ms GenUI action intercepted by UI before hitting any LLM turn (`sol://...`). */
    sealed class LocalGenUiAction {
        data class Copy(val payload: String) : LocalGenUiAction()
        data class Speak(val payload: String) : LocalGenUiAction()
        data class SaveFact(val category: String, val key: String, val value: String) : LocalGenUiAction()
    }

    /** Live, UI-ready status of the Background Virtual Display (default execution surface). */
    data class VirtualScreenStatus(
        /** Wireless-debugging / shell helper online, so tasks run in the background virtual display. */
        val helperConnected: Boolean = false,
        /** A virtual display currently exists and is streaming frames. */
        val active: Boolean = false,
        /** User setting `backgroundVirtualDisplay` (default ON). */
        val enabled: Boolean = true,
        val topPackage: String = "",
        val topAppLabel: String = "",
        /** One short Chinese status line, e.g. "后台独立虚拟屏运行中 · 不打扰主屏". */
        val label: String = "",
    ) {
        /** True when the next task will execute off-screen instead of on the main display. */
        val operatesInBackground: Boolean get() = active || (enabled && helperConnected)
    }

    private val _turnOutcomes = MutableSharedFlow<TurnOutcome>(extraBufferCapacity = 16)
    val turnOutcomes: SharedFlow<TurnOutcome> = _turnOutcomes.asSharedFlow()

    private val _activeAgentId = MutableStateFlow<String?>(null)
    val activeAgentId: StateFlow<String?> = _activeAgentId.asStateFlow()

    fun setActiveAgent(agentId: String?) {
        _activeAgentId.value = agentId?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun activeAgentPersona(): ai.sol.next.personal.SolAgentPersonaStore.SolAgentPersona? {
        val id = _activeAgentId.value ?: return null
        return app.agentPersonaStore.agents.value.firstOrNull { it.id == id }
    }

    /** Evaluates whether automatic task voice broadcast should speak right now (respects `off` / `headset_bt` / `always`). */
    fun shouldAutoSpeakTaskNow(explicitSpeak: Boolean? = null): Boolean {
        val mode = app.settings.taskVoiceBroadcastMode.value
        if (mode == ai.sol.next.settings.SolSettingsStore.TASK_VOICE_OFF) return false
        val policyAllows = ai.sol.next.os.SolAudioDeviceDetector.shouldAutoSpeakTask(app, mode)
        return when (explicitSpeak) {
            false -> false
            true -> policyAllows
            null -> policyAllows
        }
    }

    private fun buildSavedMemoryPromptSection(query: String): String {
        val userFacts = runCatching { app.personalTwin.factStrings() }.getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(12)
        val titansFacts = runCatching { app.titansMemory.memories.value }
            .getOrDefault(emptyList())
            .filter { m ->
                val text = "${m.topic} ${m.content}".lowercase()
                query.length < 2 || query.lowercase().split(Regex("[\\s,，。？！]+")).any { tok -> tok.length >= 2 && text.contains(tok) }
            }
            .take(4)
            .map { m -> "${m.topic.ifBlank { m.category }}：${m.content.take(90)}" }
        val merged = (userFacts + titansFacts).distinct().take(14)
        if (merged.isEmpty()) return ""
        return "\n\n【用户已保存的个人偏好与长期记忆（请在回复与决策中自然遵循，勿生硬复述）】\n" +
            merged.joinToString("\n") { "- $it" }
    }

    @Volatile private var chatJob: Job? = null

    private val _liveTurn = MutableStateFlow<LiveTurn?>(null)
    val liveTurn: StateFlow<LiveTurn?> = _liveTurn.asStateFlow()

    val capsuleEnabled: StateFlow<Boolean> get() = app.settings.floatingCapsule

    private val _appInForeground = MutableStateFlow(false)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    @Volatile
    private var backgroundForCaptureHook: (() -> Boolean)? = null

    fun setBackgroundForCaptureHook(hook: (() -> Boolean)?) {
        backgroundForCaptureHook = hook
    }

    private val _pendingSnapshot = MutableStateFlow<ScreenSnapshot?>(null)
    val pendingSnapshot: StateFlow<ScreenSnapshot?> = _pendingSnapshot.asStateFlow()

    private val _richJccByTurn = MutableStateFlow<Map<String, SolMeshClient.JccResult>>(emptyMap())
    val richJccByTurn: StateFlow<Map<String, SolMeshClient.JccResult>> = _richJccByTurn.asStateFlow()

    private val _richGenUiByTurn = MutableStateFlow<Map<String, ai.sol.next.core.ui.SolGenerativeUiSpec>>(emptyMap())
    val richGenUiByTurn: StateFlow<Map<String, ai.sol.next.core.ui.SolGenerativeUiSpec>> = _richGenUiByTurn.asStateFlow()

    private val _richVisionByTurn = MutableStateFlow<Map<String, Pair<CognitiveEvent.VisionCard, String?>>>(emptyMap())
    val richVisionByTurn: StateFlow<Map<String, Pair<CognitiveEvent.VisionCard, String?>>> = _richVisionByTurn.asStateFlow()

    private val _richDualMindByTurn = MutableStateFlow<Map<String, CognitiveEvent.DualMindOverlap>>(emptyMap())
    val richDualMindByTurn: StateFlow<Map<String, CognitiveEvent.DualMindOverlap>> = _richDualMindByTurn.asStateFlow()

    // Live Background Virtual Phone stream & state
    private val _virtualPhoneFrames = MutableStateFlow<Bitmap?>(null)
    val virtualPhoneFrames: StateFlow<Bitmap?> = _virtualPhoneFrames.asStateFlow()

    private val _virtualDisplayActive = MutableStateFlow(false)
    val virtualDisplayActive: StateFlow<Boolean> = _virtualDisplayActive.asStateFlow()

    private val _virtualDisplayTopApp = MutableStateFlow("")
    val virtualDisplayTopApp: StateFlow<String> = _virtualDisplayTopApp.asStateFlow()

    private val _virtualPhonePipExpanded = MutableStateFlow(false)
    val virtualPhonePipExpanded: StateFlow<Boolean> = _virtualPhonePipExpanded.asStateFlow()

    private val _virtualPhonePipHidden = MutableStateFlow(false)
    val virtualPhonePipHidden: StateFlow<Boolean> = _virtualPhonePipHidden.asStateFlow()

    /**
     * Single reactive source of truth for the live Background Virtual Display status (helper online, display
     * active, current app, human label). Tasks default to the virtual display whenever the helper is online;
     * otherwise they transparently run on Display 0.
     */
    val virtualScreenStatus: StateFlow<VirtualScreenStatus> by lazy {
        combine(
            app.bgHelper.connected,
            _virtualDisplayActive,
            _virtualDisplayTopApp,
            app.settings.backgroundVirtualDisplay,
        ) { connected, active, topPkg, enabled ->
            val appLabel = resolveAppLabel(topPkg)
            val label = when {
                active && appLabel.isNotBlank() -> "后台独立虚拟屏运行中 · $appLabel"
                active -> "后台独立虚拟屏运行中 · 不打扰主屏"
                enabled && connected -> "虚拟屏就绪 · 任务将在后台执行"
                !enabled -> "主屏执行（后台虚拟屏已关闭）"
                else -> "主屏执行 · 开启无线调试即可后台运行"
            }
            VirtualScreenStatus(
                helperConnected = connected,
                active = active,
                enabled = enabled,
                topPackage = topPkg,
                topAppLabel = appLabel,
                label = label,
            )
        }.stateIn(app.appScope, SharingStarted.Eagerly, VirtualScreenStatus(label = "主屏执行"))
    }

    private fun resolveAppLabel(pkgOrLabel: String): String =
        localizePackageLabel(pkgOrLabel) { pkg ->
            runCatching {
                val pm = app.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull()
        }

    private fun <V> MutableStateFlow<Map<String, V>>.putCapped(
        key: String,
        value: V,
        maxEntries: Int = MAX_RICH_TURN_CACHE,
    ) {
        update { cur ->
            val next = LinkedHashMap<String, V>(cur.size + 1)
            next.putAll(cur)
            next.remove(key)
            next[key] = value
            while (next.size > maxEntries) {
                val oldest = next.keys.firstOrNull() ?: break
                next.remove(oldest)
            }
            next
        }
    }

    // Interactive High-Risk Safety Confirmation Gate
    private val confirmLock = Any()
    private var pendingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private val _pendingConfirmation = MutableStateFlow<ConfirmationPrompt?>(null)
    val pendingConfirmation: StateFlow<ConfirmationPrompt?> = _pendingConfirmation.asStateFlow()

    // GB10 Sol-OmniHub 6.1 Live Status
    private val _omniHubStatus = MutableStateFlow(SolMeshClient.OmniHubStatus(online = false, tier = "PROBING"))
    val omniHubStatus: StateFlow<SolMeshClient.OmniHubStatus> = _omniHubStatus.asStateFlow()

    // Optimization #1 & #4: Wakeup pre-warm + speculative background UI tree prefetch + DeepSeek KV Cache prefill
    private val prewarmLock = Any()
    @Volatile private var lastLinkPrewarmMs: Long = 0L
    @Volatile private var lastKvWarmMs: Long = 0L
    @Volatile private var prefetchedTreeText: String = ""
    @Volatile private var prefetchedTreeAtMs: Long = 0L
    private val _lastWakeupSummary = MutableStateFlow("待命（唤醒/说话/输入即自动预热 QUIC + 屏树 + KV Cache）")
    val lastWakeupSummary: StateFlow<String> = _lastWakeupSummary.asStateFlow()

    private data class QueuedIntent(
        val text: String,
        val laneAlias: String,
        val speakReply: Boolean?,
        val onTurnAssigned: ((String) -> Unit)? = null,
    )

    private val sessionLock = Any()
    private val driverTurnLock = Mutex()
    private var activeJob: Job? = null
    @Volatile private var activeTurnId: String? = null
    @Volatile private var activeSteerBus: LiveSteerBus? = null
    private val frameBindLock = Any()
    private var frameForwardJob: Job? = null
    private val vdLifecycleLock = Any()
    private var prepareVdJob: Job? = null
    private val vdGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val queueLock = Any()
    private val queuedIntents = ArrayDeque<QueuedIntent>()
    private val turnFlagsLock = Any()
    private val userStoppedTurnIds = LinkedHashSet<String>()
    private val supersededTurnIds = LinkedHashSet<String>()

    private fun markTurnFlag(target: LinkedHashSet<String>, turnId: String) {
        synchronized(turnFlagsLock) {
            target.remove(turnId)
            target.add(turnId)
            while (target.size > MAX_TURN_FLAG_HISTORY) {
                val oldest = target.firstOrNull() ?: break
                target.remove(oldest)
            }
        }
    }

    private fun isTurnIntentionalStop(turnId: String): Boolean = synchronized(turnFlagsLock) {
        turnId in userStoppedTurnIds || turnId in supersededTurnIds
    }

    private val lockGuard = Any()
    private var lockOwnerTurnId: String? = null
    private var fallbackWakeLock: PowerManager.WakeLock? = null
    private var fallbackWifiLock: WifiManager.WifiLock? = null

    private fun acquireInProcessTaskLocks(ownerTurnId: String, renewOnly: Boolean = false) {
        synchronized(lockGuard) {
            if (renewOnly && lockOwnerTurnId != ownerTurnId) {
                // Never let a superseded heartbeat hijack lock ownership from a newer active turn!
                return
            }
            lockOwnerTurnId = ownerTurnId
            runCatching {
                val pm = app.getSystemService(PowerManager::class.java) ?: return@runCatching
                val wl = fallbackWakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SolNext:SessionTaskKeepAlive").apply {
                    setReferenceCounted(false)
                    fallbackWakeLock = this
                }
                wl.acquire(30 * 60_000L)
            }
            runCatching {
                val wm = app.applicationContext.getSystemService(WifiManager::class.java) ?: return@runCatching
                val wfl = fallbackWifiLock ?: run {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wm.createWifiLock(mode, "SolNext:SessionTaskWifi").apply {
                        setReferenceCounted(false)
                        fallbackWifiLock = this
                    }
                }
                if (!wfl.isHeld) wfl.acquire()
            }
            runCatching { ai.sol.next.os.SolAdpfEngine.beginTaskBoost(app, ownerTurnId) }
        }
    }

    private fun releaseInProcessTaskLocks(ownerTurnId: String? = null) {
        synchronized(lockGuard) {
            if (ownerTurnId != null && lockOwnerTurnId != null && lockOwnerTurnId != ownerTurnId) {
                return
            }
            lockOwnerTurnId = null
            runCatching { ai.sol.next.os.SolAdpfEngine.endTaskBoost(ownerTurnId) }
            runCatching { if (fallbackWakeLock?.isHeld == true) fallbackWakeLock?.release() }
            fallbackWakeLock = null
            runCatching { if (fallbackWifiLock?.isHeld == true) fallbackWifiLock?.release() }
            fallbackWifiLock = null
        }
    }

    /**
     * Optimizations #1 & #4 — Instant Wakeup Parallel Pipeline:
     * Fires the moment the user taps Voice, invokes Default Assistant, begins typing, or switches Wi-Fi/5G:
     *  1. Sends an ultra-lightweight HTTP/3 QUIC 0-RTT / TLS warmup packet so the pipe is hot before intent ends.
     *  2. Pre-fetches the Rust-pruned Accessibility UI tree in the background (never spawns a black VirtualDisplay).
     *  3. Speculatively pre-fills DeepSeek's server-side KV Cache prefix (`systemPrompt + tools + screenTree`).
     */
    fun onWakeupPrewarm(source: String, warmKv: Boolean = true) {
        if (source == "network_switch") {
            runCatching { app.mesh.onNetworkHandoff() }
            runCatching { app.deepResearch.resetBraveCooldown() }
        }
        val now = SystemClock.elapsedRealtime()
        val shouldWarmLink = synchronized(prewarmLock) {
            if (now - lastLinkPrewarmMs >= 6_000L || source == "network_switch" || source == "manual_bench") {
                lastLinkPrewarmMs = now
                true
            } else false
        }
        // Never fire paid KV-Cache prefill against user BYOK keys on voice tap / cold start!
        val allowPaidKv = source == "manual_bench" ||
            (app.settings.customApiKey.value.isBlank() && ai.sol.next.settings.SolModelCredentials.hasDeepseekKey())
        val shouldWarmKv = warmKv && allowPaidKv && synchronized(prewarmLock) {
            if (now - lastKvWarmMs >= 25_000L || source == "manual_bench") {
                lastKvWarmMs = now
                true
            } else false
        }
        if (!shouldWarmLink && !shouldWarmKv) return

        app.appScope.launch(Dispatchers.IO) {
            val t0 = SystemClock.elapsedRealtime()
            var kvMs = -1L
            val treeJob = launch {
                val tree = runCatching { app.dualDriver.prefetchUiTreeForWakeup() }.getOrDefault("")
                if (tree.isNotBlank()) {
                    prefetchedTreeText = tree
                    prefetchedTreeAtMs = SystemClock.elapsedRealtime()
                }
            }
            val linkJob = launch {
                if (shouldWarmLink) {
                    runCatching { app.mesh.warmConnections() }
                }
            }
            val kvJob = launch {
                if (shouldWarmKv) {
                    val (sysPrompt, tools) = app.groundedAgent.exportKvWarmupPrefix()
                    kvMs = runCatching {
                        app.mesh.warmKvCachePrefix(
                            systemPrompt = sysPrompt,
                            toolsJson = tools,
                            screenContext = "",
                            reasoningEffort = app.settings.deepseekEffort.value,
                        )
                    }.getOrDefault(-1L)
                }
            }
            treeJob.join()
            linkJob.join()
            kvJob.join()
            val capturedTree = prefetchedTreeText
            val totalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val proto = app.mesh.transportTelemetry.value.lastProtocol
            val treeChars = capturedTree.length
            val kvPart = if (kvMs > 0L) " · KV预热 ${kvMs}ms" else ""
            _lastWakeupSummary.value = "[$source] 链路($proto) + 屏树(${treeChars}字)$kvPart · ${totalMs}ms"
        }
    }

    /** Consumes the wakeup-prefetched Rust-pruned UI tree if captured within the last 12 seconds. */
    fun consumeFreshPrefetchedTree(): String? {
        val age = SystemClock.elapsedRealtime() - prefetchedTreeAtMs
        val tree = prefetchedTreeText
        if (tree.isBlank() || age > 12_000L) return null
        prefetchedTreeText = ""
        prefetchedTreeAtMs = 0L
        return tree
    }

    fun setAppForeground(inFg: Boolean) {
        _appInForeground.value = inFg
    }

    fun setCapsuleEnabled(enabled: Boolean) {
        app.settings.setFloatingCapsule(enabled)
    }

    fun setPendingSnapshot(snap: ScreenSnapshot?) {
        _pendingSnapshot.value = snap
    }

    fun updateOmniHubStatus(status: SolMeshClient.OmniHubStatus) {
        _omniHubStatus.value = status
    }

    internal fun bindVirtualFrameSource(source: StateFlow<Bitmap?>?) {
        synchronized(frameBindLock) {
            frameForwardJob?.cancel()
            frameForwardJob = null
            if (source == null) {
                _virtualPhoneFrames.value = null
                return
            }
            frameForwardJob = app.appScope.launch {
                source.collect { bmp ->
                    _virtualPhoneFrames.value = bmp
                }
            }
        }
    }

    internal fun updateVirtualDisplayState(active: Boolean, topApp: String) {
        _virtualDisplayActive.value = active
        _virtualDisplayTopApp.value = topApp
        if (!active) {
            _virtualPhonePipExpanded.value = false
            _virtualPhonePipHidden.value = false
        }
    }

    fun setVirtualPhoneExpanded(expanded: Boolean) {
        if (expanded) {
            _virtualPhonePipHidden.value = false
        }
        _virtualPhonePipExpanded.value = expanded
        app.dualDriver.setInteractivePreview(expanded)
    }

    fun setVirtualPhoneHidden(hidden: Boolean) {
        _virtualPhonePipHidden.value = hidden
        if (hidden) {
            _virtualPhonePipExpanded.value = false
            app.dualDriver.setInteractivePreview(false)
        }
        app.dualDriver.setVirtualPreviewHidden(hidden)
    }

    /**
     * Real blocking High-Risk Safety Confirmation Gate:
     * Suspends execution on a [CompletableDeferred] while presenting [pendingConfirmation] to the UI
     * and posting a system alert notification. Fails closed (`false`) on timeout (90s), cancellation,
     * or user rejection.
     */
    suspend fun requestConfirmation(title: String, detail: String): Boolean {
        val cleanTitle = title.trim().ifBlank { "高风险操作确认" }
        val cleanDetail = detail.trim().ifBlank { "请确认是否允许 Sol Next 执行该敏感操作。" }
        val prompt = ConfirmationPrompt(
            id = "confirm_${UUID.randomUUID().toString().take(8)}",
            title = cleanTitle,
            detail = cleanDetail,
        )
        val deferred = CompletableDeferred<Boolean>()
        val previous = synchronized(confirmLock) {
            val prev = pendingConfirmDeferred
            pendingConfirmDeferred = deferred
            _pendingConfirmation.value = prompt
            prev
        }
        previous?.complete(false)
        SolBgTaskService.notifyConfirmationNeeded(app, cleanTitle, cleanDetail)
        if (shouldAutoSpeakTaskNow()) {
            val cat = ai.sol.next.core.agent.SolSensitiveGuard.inferCategory(cleanTitle, cleanDetail)
            app.voiceSpeaker.speak("涉及${cat.label}，请在屏幕上确认是否允许。", force = true)
        }
        return try {
            withTimeoutOrNull(CONFIRMATION_TIMEOUT_MS) { deferred.await() } == true
        } finally {
            SolBgTaskService.clearConfirmationNotice(app)
            synchronized(confirmLock) {
                if (pendingConfirmDeferred === deferred) {
                    pendingConfirmDeferred = null
                }
                if (_pendingConfirmation.value?.id == prompt.id) {
                    _pendingConfirmation.value = null
                }
            }
        }
    }

    /** Alias for [respondConfirmation] so any UI confirmation sheet can call either name cleanly. */
    fun resolveConfirmation(approved: Boolean) = respondConfirmation(approved)

    fun respondConfirmation(
        approved: Boolean,
        alwaysAllowCategory: ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory? = null,
    ) {
        if (approved && alwaysAllowCategory != null) {
            app.settings.grantSensitiveCategory(alwaysAllowCategory)
        }
        SolBgTaskService.clearConfirmationNotice(app)
        val deferred = synchronized(confirmLock) {
            val d = pendingConfirmDeferred
            pendingConfirmDeferred = null
            _pendingConfirmation.value = null
            d
        }
        deferred?.complete(approved)
    }

    /** Injects normalized (0..999) touch tap onto the live background virtual phone. */
    fun tapVirtualPhone(xNorm: Int, yNorm: Int) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.tapVirtualPhone(xNorm.coerceIn(0, 999), yNorm.coerceIn(0, 999))
        }
    }

    /** Injects exact sub-pixel (0f..1f) Compose touch tap onto the 1:1 background virtual phone (ZERO quantization drift). */
    fun tapVirtualPhone(xNorm: Float, yNorm: Float) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.tapVirtualPhoneFraction(xNorm.coerceIn(0f, 1f), yNorm.coerceIn(0f, 1f))
        }
    }

    /** Injects exact sub-pixel (0f..1f) Compose long-press onto the 1:1 background virtual phone. */
    fun longPressVirtualPhone(xNorm: Float, yNorm: Float, durationMs: Long = 750L) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.longPressVirtualPhoneFraction(xNorm.coerceIn(0f, 1f), yNorm.coerceIn(0f, 1f), durationMs)
        }
    }

    val virtualDirectGpuActive: StateFlow<Boolean> get() = app.dualDriver.virtualDirectGpuActive

    fun attachVirtualDirectSurface(surface: android.view.Surface): Boolean =
        app.dualDriver.attachVirtualDirectSurface(surface)

    fun detachVirtualDirectSurface(surface: android.view.Surface? = null) =
        app.dualDriver.detachVirtualDirectSurface(surface)

    /** Injects exact sub-pixel (0f..1f) 4-phase physical drag-and-drop onto the 1:1 background virtual phone. */
    fun dragVirtualPhone(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
    ) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.dragVirtualPhoneFraction(
                x1.coerceIn(0f, 1f),
                y1.coerceIn(0f, 1f),
                x2.coerceIn(0f, 1f),
                y2.coerceIn(0f, 1f),
                holdMs,
                moveMs,
                settleMs,
            )
        }
    }

    /** Injects normalized (0..999) curved swipe onto the live background virtual phone. */
    fun swipeVirtualPhone(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320L) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.swipeVirtualPhone(
                x1.coerceIn(0, 999),
                y1.coerceIn(0, 999),
                x2.coerceIn(0, 999),
                y2.coerceIn(0, 999),
                durationMs,
            )
        }
    }

    /** Injects exact sub-pixel (0f..1f) Compose swipe onto the 1:1 background virtual phone (ZERO quantization drift). */
    fun swipeVirtualPhone(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L) {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.swipeVirtualPhoneFraction(
                x1.coerceIn(0f, 1f),
                y1.coerceIn(0f, 1f),
                x2.coerceIn(0f, 1f),
                y2.coerceIn(0f, 1f),
                durationMs,
            )
        }
    }

    fun backVirtualPhone() {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.backVirtualPhone()
        }
    }

    fun bringVirtualPhoneToFront() {
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.bringVirtualPhoneToFront()
        }
    }

    fun refreshVirtualPhoneFrame() {
        app.dualDriver.refreshVirtualDisplayFrame()
    }

    /**
     * Prepares and pulls up the in-app Background Virtual Screen cleanly when entering Task Mode (`任务`),
     * keeping the user inside Sol Next's native UI at all times (never kicking to Display 0 Settings).
     */
    fun prepareTaskVirtualDisplay(
        expandWhenReady: Boolean = false,
        onResult: (String) -> Unit = {},
    ) {
        _virtualPhonePipHidden.value = false
        val gen = vdGeneration.incrementAndGet()
        synchronized(vdLifecycleLock) {
            prepareVdJob?.cancel()
            prepareVdJob = app.appScope.launch(Dispatchers.IO) {
                val (ready, msg) = try {
                    app.dualDriver.ensureTaskVirtualDisplaySilent()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    false to (t.message?.take(80) ?: "虚拟屏准备失败")
                }
                if (vdGeneration.get() != gen) return@launch
                if (ready) {
                    _virtualDisplayActive.value = true
                    _virtualPhonePipExpanded.value = expandWhenReady
                } else {
                    // Keep the workspace completely unobstructed without dimming or leaving the app.
                    _virtualPhonePipExpanded.value = false
                }
                withContext(Dispatchers.Main) { onResult(msg) }
            }
        }
    }

    fun testVirtualDisplay(onResult: (String) -> Unit = {}) {
        app.appScope.launch(Dispatchers.IO) {
            val result = app.dualDriver.testVirtualDisplay()
            if (_virtualDisplayActive.value) {
                _virtualPhonePipExpanded.value = true
            }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    fun closeVirtualDisplay() {
        vdGeneration.incrementAndGet()
        synchronized(vdLifecycleLock) {
            prepareVdJob?.cancel()
            prepareVdJob = null
        }
        _virtualPhonePipExpanded.value = false
        _virtualPhonePipHidden.value = false
        _virtualDisplayActive.value = false
        app.appScope.launch(Dispatchers.IO) {
            app.dualDriver.releaseVirtualDisplay(stopLocalScreen = true)
        }
    }

    fun stopCurrent(stopForegroundService: Boolean = true) {
        val stoppedTurn: LiveTurn?
        val jobToCancel: Job?
        val chatToCancel: Job?
        synchronized(sessionLock) {
            val cur = _liveTurn.value
            cur?.id?.let { markTurnFlag(userStoppedTurnIds, it) }
            synchronized(queueLock) { queuedIntents.clear() }
            chatToCancel = chatJob
            chatJob = null
            activeSteerBus = null
            activeTurnId = null
            jobToCancel = activeJob
            activeJob = null
            stoppedTurn = if (cur != null && cur.active) {
                cur.copy(
                    active = false,
                    statusHint = "已手动停止",
                    streamedReply = cur.streamedReply.ifBlank { "已停止本次执行。" },
                ).also { _liveTurn.value = it }
            } else {
                null
            }
        }
        respondConfirmation(false)
        chatToCancel?.cancel()
        jobToCancel?.cancel()
        releaseInProcessTaskLocks(ownerTurnId = null)
        if (stopForegroundService) {
            SolBgTaskService.stop(app)
        }
        app.voiceSpeaker.stop()
        if (stoppedTurn != null) {
            persistTurn(stoppedTurn)
        }
    }

    /**
     * Zero-Bug In-Loop Live Steering ("实时引导 / 插话纠正"):
     *  - NEVER kills `activeJob`, NEVER drops WakeLock/WifiLock/Foreground Service, NEVER pollutes chat history
     *    with dead "已停止本次执行" turns, and NEVER recursively wraps or truncates the original root goal!
     *  - Injects unlimited numbered directives into [LiveSteerBus], coalescing bursts and preempting obsolete
     *    slow-LLM calls in < 50ms while keeping hardware gestures atomic and crash-free.
     */
    fun steerCurrent(correction: String, laneAlias: String = SolMeshClient.DEFAULT_MODEL) {
        val clean = correction.trim()
        if (clean.isEmpty()) return

        // If a high-risk safety confirmation banner is currently waiting, allow direct voice/text confirmation or rejection!
        if (_pendingConfirmation.value != null) {
            val lower = clean.lowercase()
            when {
                lower in setOf("确认", "同意", "允许", "放行", "继续", "好的", "好", "ok", "yes", "confirm") -> {
                    respondConfirmation(true)
                    return
                }
                lower in setOf("拒绝", "不同意", "取消", "不要", "拦截", "停止", "no", "reject", "cancel") -> {
                    respondConfirmation(false)
                    return
                }
            }
        }

        val activeThreadId = app.conversations.activeThread().id
        var steeredTurn: LiveTurn? = null
        var steerDirectiveSeq = 0
        var steerDirectiveText = ""
        var shouldSubmitNew = false

        synchronized(sessionLock) {
            val cur = _liveTurn.value
            val bus = activeSteerBus
            if (cur == null || cur.threadId != activeThreadId || bus == null || activeJob?.isActive != true || !cur.active) {
                shouldSubmitNew = true
            } else {
                val directive = bus.enqueue(clean) ?: return // Identical rapid double-tap deduplicated cleanly
                steerDirectiveSeq = directive.seq
                steerDirectiveText = directive.text
                val updated = cur.copy(
                    steerCount = bus.totalCount(),
                    latestSteer = directive.text,
                    logs = cur.logs + "🧭 实时引导 #${directive.seq}：${directive.text}",
                    statusHint = "🧭 已收到第 ${directive.seq} 条实时引导，正在即时调整…",
                )
                _liveTurn.value = updated
                steeredTurn = updated
            }
        }

        if (shouldSubmitNew) {
            // No active task on the current thread -> launch cleanly as a new turn!
            submitIntent(clean, laneAlias = laneAlias)
            return
        }
        val updated = steeredTurn ?: return
        persistTurn(updated)
        SolBgTaskService.update(app, updated.id, updated.intentText.take(36), "🧭 实时引导 #$steerDirectiveSeq：${steerDirectiveText.take(24)}")
    }

    /** 1-tap resume for an interrupted or failed turn, carrying full archived reports & completed steps so work is never repeated. */
    fun resumeTurn(
        originalIntent: String,
        priorLogs: List<String>,
        laneAlias: String = SolMeshClient.DEFAULT_MODEL,
    ) {
        val clean = originalIntent.trim()
        if (clean.isEmpty()) return
        val threadId = app.conversations.activeThread().id
        val doneSteps = priorLogs.filter { it.startsWith("✓ ") }.takeLast(12)
        val archivedReports = app.reportArchive.reportsForThread(threadId)
        val priorReport = if (archivedReports.isNotEmpty()) {
            archivedReports.takeLast(4).joinToString("\n\n") { r ->
                "【第 ${r.roundIndex} 轮已归档报告】${r.title}\n${r.reportText.take(900)}"
            }.take(3_200)
        } else {
            _liveTurn.value
                ?.takeIf { it.intentText.trim() == clean && it.streamedReply.isNotBlank() && it.streamedReply != "已停止本次执行。" }
                ?.streamedReply
                ?.take(2_400)
                .orEmpty()
        }
        val prompt = if (doneSteps.isNotEmpty() || priorReport.isNotBlank()) {
            buildString {
                appendLine("【断点续跑 · 无步数限制 · 务必彻底完成】继续完成上次未查完/未完成的任务：「$clean」。")
                if (priorReport.isNotBlank()) {
                    appendLine("前几轮已查到并永久归档的内容（如需更多细节可随时调用 task_report_query 读取全文）：\n$priorReport")
                }
                if (doneSteps.isNotEmpty()) {
                    appendLine("最近已完成步骤：\n${doneSteps.joinToString("\n")}")
                }
                append("请结合当前手机真实画面直接接着往下查/做剩余全部内容，不要重复已完成动作；本引擎不设步数限制，务必把全部目标彻底完成后，再汇总输出完整自然对话报告。")
            }
        } else {
            clean
        }
        submitIntent(prompt, laneAlias = laneAlias, originalTask = clean)
    }

    /** 1-tap push any task report to the configured Feishu plugin (Webhook or OpenAPI App). */
    fun pushReportToFeishu(
        title: String,
        reportText: String,
        onResult: (ai.sol.next.core.plugins.SolConnectorPluginClient.PushResult) -> Unit = {},
    ) {
        app.appScope.launch(Dispatchers.IO) {
            val res = app.connectorPlugins.pushToFeishu(title = title, content = reportText)
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    /**
     * 1-tap push any task report to WeChat:
     * 1) If connected via official WeChat iLink QR login (with active session), pushes directly into personal WeChat (`~200ms`, 0 screen touches).
     * 2) Else if WeCom (企业微信) Webhook is configured, pushes via WeCom Markdown bot (`~200ms`).
     * 3) Otherwise launches a safe WeChat delivery task to the configured default contact (e.g. `文件传输助手`).
     */
    fun pushReportToWechat(
        title: String,
        reportText: String,
        onResult: (ok: Boolean, message: String) -> Unit = { _, _ -> },
    ) {
        val cfg = app.connectorPlugins.config.value
        if (cfg.wechatIlinkConnected && cfg.wechat.ilinkUserId.isNotBlank()) {
            app.appScope.launch(Dispatchers.IO) {
                val res = app.connectorPlugins.pushToWechatIlink(title = title, content = reportText)
                withContext(Dispatchers.Main) { onResult(res.ok, res.message) }
            }
            return
        }
        if (cfg.wecomConnected) {
            app.appScope.launch(Dispatchers.IO) {
                val res = app.connectorPlugins.pushToWecom(title = title, content = reportText)
                withContext(Dispatchers.Main) { onResult(res.ok, res.message) }
            }
            return
        }
        val contact = cfg.wechat.defaultContact.trim().ifBlank { "文件传输助手" }
        val payload = buildString {
            append("【").append(title.take(40)).append("】\n")
            append(reportText.trim().take(1_800))
        }
        onResult(true, "正在通过微信发送给「$contact」…")
        submitIntent("打开微信，把下面这份任务报告发送给「$contact」：\n$payload")
    }

    /** 1-tap merge & synthesize ALL archived rounds in the given conversation thread into one master report. */
    fun mergeThreadReports(threadId: String = app.conversations.activeThread().id) {
        val reports = app.reportArchive.reportsForThread(threadId)
        if (reports.isEmpty()) return
        val prompt = "请调用 task_report_query(op=\"merge_thread\") 读取当前会话全部 ${reports.size} 轮永久归档的完整历史报告，去重并汇总整理成一份条理清晰、数据完整、结构化且可直接阅读的最终总报告（不要操作任何其他手机 App）。"
        submitIntent(prompt, originalTask = "汇总当前会话全部 ${reports.size} 轮任务报告")
    }

    /**
     * Freely edits a completed task report across BOTH [SolTaskReportStore] AND [SolConversationStore]
     * (plus current [liveTurn] if displayed), so user modifications persist immediately everywhere.
     */
    fun updateReportContent(
        reportId: String,
        threadId: String,
        newTitle: String,
        newBody: String,
    ): Boolean {
        val cleanBody = newBody.trim()
        if (reportId.isBlank() || cleanBody.isEmpty()) return false
        val cleanTitle = newTitle.replace('\n', ' ').trim().ifBlank { "任务报告" }.take(120)

        // 1. Update or create record in permanent report archive
        val updatedArchive = app.reportArchive.updateReport(reportId, cleanTitle, cleanBody)
            ?: app.reportArchive.upsertReport(
                id = reportId,
                threadId = threadId.ifBlank { app.conversations.activeThread().id },
                title = cleanTitle,
                reportText = cleanBody,
                verified = true,
            )

        // 2. Sync matching turn in SolConversationStore
        val targetThreadId = updatedArchive?.threadId ?: threadId.ifBlank { app.conversations.activeThread().id }
        val existingTurn = app.conversations.threads.value
            .firstOrNull { it.id == targetThreadId }
            ?.turns
            ?.firstOrNull { it.id == reportId }
        if (existingTurn != null) {
            app.conversations.upsertTurn(
                targetThreadId,
                existingTurn.copy(
                    intentText = cleanTitle,
                    replyText = cleanBody,
                ),
            )
        }

        // 3. Sync liveTurn if currently viewing this exact turn on Screen 2
        _liveTurn.update { cur ->
            if (cur != null && cur.id == reportId && !cur.active) {
                cur.copy(intentText = cleanTitle, streamedReply = cleanBody)
            } else cur
        }
        return true
    }

    /** Permanently deletes an archived historical report by [reportId]. */
    fun deleteArchivedReport(reportId: String): Boolean {
        if (reportId.isBlank()) return false
        return app.reportArchive.deleteById(reportId)
    }

    /**
     * Fast 0-UI AI report transformation (`精简摘要` / `转为待办清单` / `专业周报润色` / 自定义改写):
     * transforms any completed report text directly via LLM without touching the phone UI!
     */
    fun rewriteReportWithAi(
        title: String,
        originalBody: String,
        instruction: String,
        onDone: (ok: Boolean, result: String) -> Unit,
    ) {
        val cleanBody = originalBody.trim()
        val cleanInst = instruction.trim()
        if (cleanBody.isEmpty() || cleanInst.isEmpty()) {
            onDone(false, "报告正文或改写指令不能为空")
            return
        }
        app.appScope.launch(Dispatchers.IO) {
            val res = runCatching {
                val prompt = buildString {
                    appendLine("【原报告标题】$title")
                    appendLine("【改写要求】$cleanInst")
                    appendLine("【原报告正文】")
                    append(cleanBody.take(12_000))
                }
                app.mesh.quickChat(
                    systemPrompt = "你是专业的报告编辑与知识整理专家。请严格忠于原报告中的真实事实、数字与结论（绝不编造新数据），按用户要求高质量改写为清晰易读的 Markdown 报告，直接输出改写后的正文即可。",
                    userText = prompt,
                    history = emptyList(),
                ).trim()
            }
            withContext(Dispatchers.Main) {
                val text = res.getOrNull().orEmpty()
                if (res.isSuccess && text.isNotBlank()) {
                    onDone(true, text)
                } else {
                    onDone(false, SolMeshClient.friendlyErrorMessage(res.exceptionOrNull() ?: IllegalStateException("改写失败")))
                }
            }
        }
    }

    /**
     * Fast casual-chat / Q&A turn that works on ANY configured model — including text-only ones with no
     * built-in voice (DeepSeek, Claude text, Kimi, GLM…). No tools, no screenshots, no device lock, no
     * foreground service: just a streamed text reply (~1 round-trip) that is shown live on Screen 1
     * (`LiveTurn.conversational = true`), persisted into the chat thread, and optionally spoken aloud.
     *
     * If a grounded task is currently running, the task's LiveTurn is left untouched (the chat reply is only
     * delivered via [onFinished] / [turnOutcomes]) so chatting never aborts or hides an executing task.
     *
     * @param speakReply force TTS read-back through [SolVoiceSpeaker] (voice engine usually passes false and
     *        speaks via its own loudspeaker TTS in [onFinished] to keep a single speaking owner).
     * @param onFinished invoked once with (reply, null) on success or ("", friendlyError) on failure.
     */
    fun converse(
        text: String,
        speakReply: Boolean = false,
        voiceMode: Boolean = false,
        attachedImageBase64: String? = null,
        attachedImageMime: String = "image/jpeg",
        attachedImageOcr: String = "",
        attachedFileName: String? = null,
        attachedFileContent: String? = null,
        onToken: ((String) -> Unit)? = null,
        onFinished: ((reply: String, error: String?) -> Unit)? = null,
    ) {
        val rawClean = text.trim()
        val hasImage = !attachedImageBase64.isNullOrBlank()
        val hasFile = !attachedFileContent.isNullOrBlank()
        val clean = rawClean.ifBlank {
            when {
                hasImage && hasFile -> "请结合附带的图片与文件「${attachedFileName.orEmpty()}」提炼核心要点。"
                hasImage -> "请分析这张图片的内容，提取关键信息并给出建议。"
                hasFile -> "请阅读并总结文件「${attachedFileName.orEmpty()}」的核心内容。"
                else -> ""
            }
        }
        if (clean.isEmpty()) return
        val displayIntent = buildString {
            append(clean)
            if (hasImage) append(" [图片]")
            if (!attachedFileName.isNullOrBlank()) append(" [文件：${attachedFileName.take(28)}]")
        }
        // Intercept screen translate/summary voice requests cleanly even if classified as casual chat!
        if (!hasImage && !hasFile) {
            detectScreenTranslateIntent(clean)?.let { wantTranslate ->
                runScreenTranslateOrSummary(
                    translate = wantTranslate,
                    speakReply = speakReply,
                    onFinished = onFinished,
                )
                return
            }
            // Intercept direct 0ms recall queries for earlier rounds' archived task reports!
            if (tryHandleDirectReportRecall(
                    clean = clean,
                    speakReply = speakReply,
                    conversational = true,
                    onTurnAssigned = null,
                    onFinished = onFinished,
                )
            ) {
                return
            }
            // Intercept natural Chinese scheduled routine requests (e.g. "每天早上8点帮我查电量")!
            if (tryHandleNaturalRoutineRequest(
                    clean = clean,
                    speakReply = speakReply,
                    conversational = true,
                    onTurnAssigned = null,
                    onFinished = onFinished,
                )
            ) {
                return
            }
        }
        app.voiceSpeaker.stop()
        val thread = app.conversations.activeThread()
        val historyTurns = if (voiceMode) 4 else 10
        val historyCharCap = if (voiceMode) 320 else 1_000
        val history = thread.turns
            .filter { it.replyText.isNotBlank() && it.replyText != "已停止本次执行。" }
            .takeLast(historyTurns)
            .flatMap { t ->
                listOf(
                    SolMeshClient.ChatMessage("user", t.intentText),
                    SolMeshClient.ChatMessage("assistant", t.replyText.take(historyCharCap)),
                )
            }
        val relevantArchiveCtx = app.reportArchive.buildRelevantReportsContext(
            clean,
            thread.id,
            maxTotalChars = if (voiceMode) 1_200 else 8_000,
        )
        val activeAgent = activeAgentPersona()
        val memorySection = buildSavedMemoryPromptSection(clean)
        val turnId = "c_${SystemClock.elapsedRealtimeNanos()}"
        var current = LiveTurn(
            id = turnId,
            threadId = thread.id,
            intentText = displayIntent,
            attachedPreviewBase64 = attachedImageBase64,
            statusHint = when {
                hasImage -> "正在解析图片内容…"
                hasFile -> "正在阅读文档内容…"
                else -> "正在思考…"
            },
            active = true,
            conversational = true,
        )
        val prevChatJob: Job?
        val taskRunning: Boolean
        synchronized(sessionLock) {
            prevChatJob = chatJob
            chatJob = null
            taskRunning = activeJob?.isActive == true && _liveTurn.value?.let { it.active && !it.conversational } == true
            if (!taskRunning) {
                _liveTurn.update { cur -> if (cur == null || !cur.active || cur.conversational) current else cur }
            }
        }
        prevChatJob?.cancel()
        if (!taskRunning) persistTurn(current)

        fun publishUpdate(next: LiveTurn) {
            current = next
            if (!taskRunning) {
                // Strictly match turnId so a superseded cancelled chat turn can NEVER clobber a newer chat turn!
                _liveTurn.update { cur -> if (cur?.id == turnId) next else cur }
            }
        }

        val launchedChatJob = app.appScope.launch(Dispatchers.IO) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
                val todayLabel = java.text.SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", activeLang.toLocale()).format(java.util.Date())
                val langDirective = ai.sol.next.i18n.SolI18n.llmLanguageDirective(activeLang)
                val archiveSection = if (relevantArchiveCtx.isNotBlank()) "\n\n$relevantArchiveCtx" else ""
                val agentSection = activeAgent?.let { ag ->
                    "\n\n【当前启用专属智能体：${ag.name}（${ag.subtitle}）】\n你必须严格以该智能体的专业视角、语气和职责回答：\n${ag.systemInstruction}"
                }.orEmpty()
                val webHits = if (
                    !hasImage && !hasFile &&
                    ai.sol.next.core.frontier.SolDeepResearchEngine.shouldAutoWebSearch(clean) &&
                    ai.sol.next.settings.SolModelCredentials.hasBraveSearchKey()
                ) {
                    publishUpdate(current.copy(statusHint = "正在联网搜索最新信息…"))
                    kotlinx.coroutines.withTimeoutOrNull(if (voiceMode) 1_600L else 6_500L) {
                        app.deepResearch.quickWebSearch(clean, maxResults = if (voiceMode) 3 else 5)
                    }.orEmpty()
                } else {
                    emptyList()
                }
                val liveWebBlock = ai.sol.next.core.frontier.SolDeepResearchEngine.formatQuickSearchContext(webHits)
                val basePrompt = if (speakReply || voiceMode) CHAT_SYSTEM_PROMPT else TEXT_CHAT_SYSTEM_PROMPT
                val effectiveUserText = buildString {
                    append(clean)
                    if (hasImage && attachedImageOcr.isNotBlank()) {
                        append("\n\n【附带图片端侧 ML Kit OCR 识别内容】\n")
                        append(ai.sol.next.core.privacy.SolPrivacyRedactor.redact(attachedImageOcr).take(2_500))
                    } else if (hasImage && !app.mesh.isVisionSupported(SolMeshClient.DEFAULT_MODEL)) {
                        append("\n\n【附带图片提示】当前模型为纯文本模式且图片中未检测到清晰文字，请基于用户描述协助解答或提示切换多模态视觉模型。")
                    }
                    if (hasFile) {
                        append("\n\n【附带文件内容：${attachedFileName.orEmpty().ifBlank { "文档" }}】\n")
                        append(ai.sol.next.core.privacy.SolPrivacyRedactor.redact(attachedFileContent.orEmpty()).take(6_000))
                    }
                    if (liveWebBlock.isNotBlank()) {
                        append("\n\n")
                        append(liveWebBlock)
                    }
                }
                val reply = app.mesh.quickChat(
                    systemPrompt = "$basePrompt\n$langDirective\nCurrent time: $todayLabel.$agentSection$memorySection$archiveSection",
                    userText = effectiveUserText,
                    history = history,
                    imageBase64Png = attachedImageBase64,
                    imageMime = attachedImageMime,
                    onToken = { chunk ->
                        publishUpdate(current.copy(streamedReply = current.streamedReply + chunk, statusHint = "正在回复…"))
                        onToken?.invoke(chunk)
                    },
                ).ifBlank { current.streamedReply.trim() }.ifBlank { "嗯，我在听。" }
                val searchTag = if (webHits.isNotEmpty()) " · Brave 联网(${webHits.size})" else ""
                val agentTag = activeAgent?.let { " · ${it.name}" }.orEmpty()
                val done = current.copy(
                    streamedReply = reply,
                    active = false,
                    totalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
                    statusHint = "已回复",
                    routeInfo = "对话 · ${app.mesh.activePrimaryRouteLabel()}$agentTag$searchTag",
                )
                publishUpdate(done)
                persistTurn(done)
                if (speakReply) app.voiceSpeaker.speak(reply, force = true)
                _turnOutcomes.tryEmit(TurnOutcome(turnId, displayIntent, reply, verified = true, conversational = true))
                onFinished?.invoke(reply, null)
            } catch (ce: CancellationException) {
                if (current.active) {
                    val stopped = current.copy(active = false, statusHint = "已停止", streamedReply = current.streamedReply.ifBlank { "已停止本次执行。" })
                    publishUpdate(stopped)
                    persistTurn(stopped)
                }
                throw ce
            } catch (t: Throwable) {
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                val failed = current.copy(active = false, errorMsg = friendly, statusHint = "回复失败")
                publishUpdate(failed)
                persistTurn(failed)
                if (speakReply) app.voiceSpeaker.speak(friendly, force = true)
                _turnOutcomes.tryEmit(
                    TurnOutcome(
                        turnId = turnId,
                        intent = clean,
                        reply = "",
                        verified = false,
                        error = friendly,
                        conversational = true,
                        needsApiKeyConfig = SolMeshClient.isMissingApiKey(t),
                    ),
                )
                onFinished?.invoke("", friendly)
            } finally {
                val selfJob = coroutineContext[Job]
                synchronized(sessionLock) {
                    if (chatJob === selfJob) chatJob = null
                }
            }
        }
        synchronized(sessionLock) {
            if (_liveTurn.value?.id == turnId || taskRunning) {
                chatJob?.cancel()
                chatJob = launchedChatJob
            } else {
                // Another turn already superseded us before registration -> cancel immediately!
                launchedChatJob.cancel()
            }
        }
    }

    fun submitIntent(
        text: String,
        laneAlias: String = SolMeshClient.DEFAULT_MODEL,
        explicitSnap: ScreenSnapshot? = null,
        speakReply: Boolean? = null,
        cancelRunning: Boolean = true,
        onTurnAssigned: ((String) -> Unit)? = null,
        originalTask: String? = null,
    ) {
        val resolvedSpeakReply = shouldAutoSpeakTaskNow(explicitSpeak = speakReply)
        val clean = text.trim()
        val snap = explicitSnap ?: _pendingSnapshot.value
        if (clean.isEmpty() && snap == null) return
        if (snap == null && originalTask == null) {
            if (tryHandleDirectReportRecall(
                    clean = clean,
                    speakReply = resolvedSpeakReply,
                    conversational = false,
                    onTurnAssigned = onTurnAssigned,
                    onFinished = null,
                )
            ) {
                return
            }
            detectScreenTranslateIntent(clean)?.let { wantTranslate ->
                runScreenTranslateOrSummary(
                    translate = wantTranslate,
                    speakReply = resolvedSpeakReply,
                    onTurnAssigned = onTurnAssigned,
                )
                return
            }
            if (tryHandleNaturalRoutineRequest(
                    clean = clean,
                    speakReply = resolvedSpeakReply,
                    conversational = false,
                    onTurnAssigned = onTurnAssigned,
                    onFinished = null,
                )
            ) {
                return
            }
        }

        val displayIntent = clean.ifEmpty { "分析这张截屏内容，提取关键信息并给出下一步建议" }
        val thread = app.conversations.activeThread()
        val turnId = "t_${SystemClock.elapsedRealtimeNanos()}"
        val steerBus = LiveSteerBus(rootGoal = displayIntent)

        // Never poison DeepSeek's context window with previously cancelled/stopped stub turns!
        // Keep a rich 8-turn window (1200 chars/reply) PLUS a permanent archive index for verbatim recall!
        val history = thread.turns
            .filter { it.replyText.isNotBlank() && it.replyText != "已停止本次执行。" }
            .takeLast(8)
            .flatMap { t ->
                listOf(
                    SolMeshClient.ChatMessage("user", t.intentText),
                    SolMeshClient.ChatMessage("assistant", t.replyText.take(1_200)),
                )
            }
        val priorReportIndex = app.reportArchive.buildCompactIndexForPrompt(thread.id)

        val initialVisionCard = snap?.let {
            CognitiveEvent.VisionCard(
                width = it.width,
                height = it.height,
                luma = it.rustLuma,
                edgeEnergy = it.rustEdge,
                qrCodes = it.qrCodes,
                ocrPreview = it.ocrText.take(180),
                captureMs = it.captureMs,
            )
        }

        val initialTurn = LiveTurn(
            id = turnId,
            threadId = thread.id,
            intentText = displayIntent,
            vision = initialVisionCard,
            attachedPreviewBase64 = snap?.imageBase64,
            statusHint = if (snap != null) "正在查看当前界面…" else "正在执行任务…",
            active = true,
        )

        val prevChatJob: Job?
        val prevActiveJob: Job?
        synchronized(sessionLock) {
            if (!cancelRunning && activeTurnId != null && activeJob?.isActive == true && snap == null) {
                // Never let a background proactive/assistant delegation abort the user's active task!
                synchronized(queueLock) {
                    if (queuedIntents.size < 4) {
                        queuedIntents.addLast(QueuedIntent(clean, laneAlias, speakReply, onTurnAssigned))
                    }
                }
                return
            }
            _pendingSnapshot.value = null
            prevChatJob = chatJob
            chatJob = null
            _liveTurn.value?.takeIf { it.active }?.let { prevActive ->
                markTurnFlag(supersededTurnIds, prevActive.id)
            }
            prevActiveJob = activeJob
            activeJob = null
            activeTurnId = turnId
            activeSteerBus = steerBus
            _liveTurn.value = initialTurn
        }

        app.voiceSpeaker.stop()
        respondConfirmation(false)
        prevChatJob?.cancel()
        prevActiveJob?.cancel()
        onTurnAssigned?.invoke(turnId)

        if (initialVisionCard != null) {
            _richVisionByTurn.putCapped(turnId, initialVisionCard to snap.imageBase64)
        }
        persistTurn(initialTurn)

        // Preserve active app continuity for natural follow-up commands (e.g. "打开淘宝" -> "找个卖5090的商家")
        // so the agent operates right inside the currently open app instead of getting lost or restarting!
        val activeAppHint = run {
            val vdTop = _virtualDisplayTopApp.value.trim()
            val vdLabel = if (_virtualDisplayActive.value && vdTop.isNotBlank() && !vdTop.startsWith(app.packageName, ignoreCase = true)) {
                resolveAppLabel(vdTop)
            } else ""
            val fgPkg = ai.sol.next.os.SolOsAccessibilityService.foregroundPkg.value.trim()
            val fgLabel = if (vdLabel.isBlank() && fgPkg.isNotBlank() && !fgPkg.startsWith(app.packageName, ignoreCase = true)) {
                resolveAppLabel(fgPkg)
            } else ""
            val label = vdLabel.ifBlank { fgLabel }
            if (label.isNotBlank() && label != "桌面" && label != "系统界面" && label !in displayIntent) {
                label
            } else ""
        }
        // Keep user intent 100% pure for System-0 direct read, Deep-Link launch, RSI matching & SensitiveGuard!
        // Inject active Agent persona, Saved Memory, Language directive, and Active App Hint cleanly into
        // `systemContextAppendix` (messages[0]) so persona text like "飞书/微信待办" NEVER falsely triggers
        // SensitiveGuard or breaks 0ms System-0 intents!
        val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
        val systemContextAppendix = buildString {
            if (activeLang != ai.sol.next.i18n.SolLanguage.ZH_CN) {
                append("[Response Language: ${activeLang.llmName}]")
            }
            activeAgentPersona()?.let { ag ->
                if (isNotEmpty()) append("\n\n")
                append("【当前启用专属智能体：${ag.name}（${ag.subtitle}）】\n")
                append("请在任务执行与总结汇报中遵循该智能体职责与语气：\n")
                append(ag.systemInstruction.take(360))
            }
            val memSection = buildSavedMemoryPromptSection(displayIntent).trim()
            if (memSection.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(memSection)
            }
            if (activeAppHint.isNotBlank() && originalTask == null && snap == null) {
                if (isNotEmpty()) append("\n\n")
                append("【当前已打开应用：$activeAppHint，若指令属于应用内继续操作请直接在该应用内完成】")
            }
        }
        val promptForModel = if (snap != null) {
            val qrPart = if (snap.qrCodes.isNotEmpty()) "\n[二维码] ${snap.qrCodes.joinToString(" | ")}" else ""
            val ocrPart = if (snap.ocrText.isNotBlank()) "\n[端侧 ML Kit OCR] ${snap.ocrText.take(600)}" else ""
            "$displayIntent$qrPart$ocrPart"
        } else {
            displayIntent
        }

        fun mutate(fn: (LiveTurn) -> LiveTurn) {
            _liveTurn.update { cur -> if (cur?.id == turnId) fn(cur) else cur }
        }

        // Guard against rapid stopCurrent()/supersede occurring between registration and launch!
        if (activeTurnId != turnId) return

        // Start foreground keep-alive SYNCHRONOUSLY while the app is still in foreground,
        // scoped to `turnId` so cancelling an older turn can NEVER kill this new turn's service or WakeLock!
        acquireInProcessTaskLocks(turnId)
        SolBgTaskService.start(
            app,
            token = turnId,
            title = displayIntent.take(40),
            status = if (app.bgHelper.connected.value) "后台虚拟屏保活执行中…" else "任务稳定保活执行中…",
        )

        val cleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finalizeOwnershipCleanup(): Boolean {
            if (!cleanedUp.compareAndSet(false, true)) return false
            val stillOwner = synchronized(sessionLock) {
                if (activeSteerBus === steerBus) activeSteerBus = null
                if (activeTurnId == turnId) {
                    activeTurnId = null
                    activeJob = null
                    true
                } else {
                    false
                }
            }
            // Token-scoped lock & uclamp release: old cancelled turns NEVER kill a new turn's WakeLock/WifiLock/uclamp!
            releaseInProcessTaskLocks(ownerTurnId = turnId)
            if (stillOwner) {
                app.appScope.launch(Dispatchers.IO) {
                    if (activeTurnId == null) runCatching { app.dualDriver.pulseUclampBoost(false) }
                }
            }
            // Token-scoped stop: only stops if THIS turn is still the active keep-alive owner!
            SolBgTaskService.stop(app, turnId)
            return stillOwner
        }

        val launchedJob = app.appScope.launch {
            val turnStartMs = SystemClock.elapsedRealtime()
            var lastEventMs = turnStartMs
            var reachedTerminal = false
            var hasDeviceTurn = false
            // Live heartbeat + automatic WakeLock renewal so unbounded mega-tasks (30+ min) never drop CPU keep-alive!
            val heartbeatJob = launch {
                var lastLockRenewMs = turnStartMs
                while (true) {
                    delay(4_000L)
                    val cur = _liveTurn.value
                    if (cur == null || cur.id != turnId || !cur.active || activeTurnId != turnId) break
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastLockRenewMs >= 20L * 60_000L) {
                        lastLockRenewMs = nowMs
                        acquireInProcessTaskLocks(turnId, renewOnly = true)
                    }
                    val idleSec = (nowMs - lastEventMs) / 1_000L
                    if (idleSec >= 6L) {
                        val totalSec = (nowMs - turnStartMs) / 1_000L
                        val base = cur.statusHint.substringBefore(" (").ifBlank { "正在执行任务" }
                        mutate { it.copy(statusHint = "$base (${totalSec}s)…") }
                    }
                }
            }
            try {
                driverTurnLock.lock()
                hasDeviceTurn = true
                if (activeTurnId != turnId) return@launch
                val readOnlySystemTask = snap == null && SolSystemReadIntent.parse(displayIntent) != null
                if (!readOnlySystemTask) launch(Dispatchers.IO) {
                    if (activeTurnId == turnId) runCatching { app.dualDriver.pulseUclampBoost(true) }
                }
                // Background Virtual Display is Sol Next's primary execution path:
                // If wireless debugging was previously paired and helper is offline, auto-reconnect silently.
                // Note: VirtualDisplay itself is created lazily by SolDualDisplayDriver only when an actual
                // UI/app action runs, so zero-UI System API queries finish in <20ms without an empty black PiP!
                if (!readOnlySystemTask && app.settings.backgroundVirtualDisplay.value && !app.bgHelper.connected.value) {
                    if (app.wirelessAdb.state.value.paired) {
                        mutate { it.copy(statusHint = "无线调试自动重连后台虚拟屏…") }
                        withTimeoutOrNull(4_500L) {
                            app.wirelessAdb.connectAndLaunchHelper(silent = true)
                        }
                    } else if (app.isHarmonyEdition) {
                        withTimeoutOrNull(1_500L) {
                            app.wirelessAdb.connectHarmonyNoPairing(silent = true)
                        }
                    }
                }

                // 8-pass seamless auto-recovery: if a long task hits transient 5G/Wi-Fi/timeout drops,
                // wait briefly, evict stale sockets, and auto-continue preserving up to 16 completed steps + live steers!
                var currentPrompt = promptForModel
                var currentSnap = snap
                for (autoPass in 0..7) {
                    var transientFailureMsg: String? = null
                    app.groundedAgent.execute(
                        userIntent = currentPrompt,
                        history = history,
                        imageBase64Png = currentSnap?.imageBase64,
                        imageMime = currentSnap?.imageMime ?: "image/jpeg",
                        modelAlias = laneAlias,
                        steerBus = steerBus,
                        taskGoal = originalTask ?: displayIntent,
                        priorReportIndex = priorReportIndex,
                        systemContextAppendix = systemContextAppendix,
                    ).collect { ev ->
                        lastEventMs = SystemClock.elapsedRealtime()
                        when (ev) {
                            is CognitiveEvent.System0Hit -> {
                                SolBgTaskService.update(app, turnId, displayIntent.take(36), "正在执行：${ev.skillTitle}")
                                mutate {
                                    it.copy(
                                        system0Fast = true,
                                        routeInfo = "本机直达",
                                        statusHint = "正在执行：${ev.skillTitle}",
                                    )
                                }
                            }
                            is CognitiveEvent.RouteSelected -> {
                                val h = if (ev.hedged) " · 对冲" else ""
                                val c = if (ev.cacheHit) " · 缓存命中" else ""
                                val timing = if (ev.routeUs > 0L) " (${ev.routeUs}µs)" else ""
                                val friendlyModel = when {
                                    ev.model.equals("deepseek-flash", ignoreCase = true) -> "内置云端"
                                    else -> ev.model
                                }
                                mutate {
                                    it.copy(
                                        cacheHit = it.cacheHit || ev.cacheHit,
                                        routeInfo = "$friendlyModel$timing$h$c",
                                        statusHint = "正在规划下一步…",
                                    )
                                }
                            }
                            is CognitiveEvent.TokenDelta -> mutate {
                                it.copy(streamedReply = it.streamedReply + ev.chunk, statusHint = "正在整理结果…")
                            }
                            is CognitiveEvent.ToolStarted -> {
                                val label = friendlyToolName(ev.name)
                                val argPart = ev.args.take(44).trim()
                                val stepHint = if (argPart.isNotEmpty()) "$label · $argPart" else "$label…"
                                SolBgTaskService.update(app, turnId, displayIntent.take(36), stepHint)
                                mutate {
                                    it.copy(
                                        logs = it.logs + "▶ $stepHint",
                                        statusHint = stepHint,
                                    )
                                }
                            }
                            is CognitiveEvent.ToolFinished -> {
                                val firstLine = ev.output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
                                val failed = firstLine.startsWith("执行失败") || firstLine.startsWith("未找到") || firstLine.startsWith("✗") || firstLine.startsWith("✕")
                                val cleanFirst = ai.sol.next.core.privacy.SolPrivacyRedactor.redact(
                                    firstLine.removePrefix("✓ ").removePrefix("⚡ ").take(96),
                                )
                                val entry = if (failed) "✕ ${friendlyToolName(ev.name)}：${cleanFirst}" else "✓ ${friendlyToolName(ev.name)}：${cleanFirst}"
                                android.util.Log.i("SolV8", "ToolFinished [${ev.name}]: $cleanFirst")
                                mutate {
                                    // Replace the trailing matching "▶ " entry in-place so the timeline stays clean 1-line-per-step!
                                    val updatedLogs = if (it.logs.isNotEmpty() && it.logs.last().startsWith("▶ ")) {
                                        it.logs.dropLast(1) + entry
                                    } else {
                                        it.logs + entry
                                    }
                                    it.copy(logs = updatedLogs)
                                }
                                _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
                            }
                            is CognitiveEvent.VisionCard -> {
                                _richVisionByTurn.putCapped(turnId, ev to _liveTurn.value?.attachedPreviewBase64)
                                mutate { it.copy(vision = ev, statusHint = "正在查看当前界面…") }
                            }
                            is CognitiveEvent.DualMindOverlap -> {
                                _richDualMindByTurn.putCapped(turnId, ev)
                                SolBgTaskService.update(app, turnId, displayIntent.take(36), "正在执行：${ev.fastAction.take(28)}")
                                mutate {
                                    it.copy(
                                        dualMind = ev,
                                        logs = it.logs + "✓ ${ev.fastAction}",
                                        statusHint = "正在执行任务…",
                                    )
                                }
                            }
                            is CognitiveEvent.ConfirmationNeeded -> mutate {
                                val badge = when (ev.approved) {
                                    true -> "✓ 用户已确认：${ev.title}"
                                    false -> "✕ 用户已拦截：${ev.title}"
                                    null -> "⚠ 等待用户安全确认：${ev.title}"
                                }
                                it.copy(logs = it.logs + badge, statusHint = badge)
                            }
                            is CognitiveEvent.JccCard -> {
                                _richJccByTurn.putCapped(turnId, ev.result)
                                mutate { it.copy(jcc = ev.result) }
                            }
                            is CognitiveEvent.GenerativeUiCard -> {
                                _richGenUiByTurn.putCapped(turnId, ev.spec)
                                mutate { it.copy(genUi = ev.spec) }
                            }
                            is CognitiveEvent.SkillCompiled -> mutate {
                                it.copy(compiledSkill = ev.skill.displayTitle)
                            }
                            is CognitiveEvent.ProgressHint -> {
                                SolBgTaskService.update(app, turnId, displayIntent.take(36), ev.message)
                                mutate {
                                    it.copy(
                                        logs = it.logs + "⟳ ${ev.message}",
                                        statusHint = ev.message,
                                    )
                                }
                            }
                            is CognitiveEvent.Completed -> {
                                reachedTerminal = true
                                mutate {
                                    it.copy(
                                        totalMs = ev.totalMs,
                                        active = false,
                                        statusHint = if (ev.verified) "已完成" else "结果待核验",
                                        streamedReply = ev.finalText,
                                    )
                                }
                                _liveTurn.value?.takeIf { it.id == turnId }?.let { done ->
                                    persistTurn(done)
                                    // Auto-push completed task report to Feishu / WeCom plugins when user opted in!
                                    if (done.streamedReply.isNotBlank() && !done.conversational) {
                                        val pluginCfg = app.connectorPlugins.config.value
                                        if (pluginCfg.feishuConnected && pluginCfg.feishu.autoPushReports) {
                                            app.appScope.launch(Dispatchers.IO) {
                                                runCatching { app.connectorPlugins.pushToFeishu(done.intentText, done.streamedReply) }
                                            }
                                        }
                                        if (pluginCfg.wecomConnected && pluginCfg.wechat.autoPushViaWecom) {
                                            app.appScope.launch(Dispatchers.IO) {
                                                runCatching { app.connectorPlugins.pushToWecom(done.intentText, done.streamedReply) }
                                            }
                                        } else if (pluginCfg.wechatIlinkConnected && pluginCfg.wechat.autoPushViaWecom && pluginCfg.wechat.ilinkUserId.isNotBlank()) {
                                            app.appScope.launch(Dispatchers.IO) {
                                                runCatching { app.connectorPlugins.pushToWechatIlink(done.intentText, done.streamedReply) }
                                            }
                                        }
                                    }
                                    // Always post an expandable BigTextStyle Task Report notification if user is in another app
                                    // (including fast 2ms launches where onStop() arrives ~150ms after Completed!).
                                    if (done.streamedReply.isNotBlank()) {
                                        if (!_appInForeground.value) {
                                            SolBgTaskService.notifyTaskCompleted(
                                                context = app,
                                                taskTitle = done.intentText,
                                                reportText = done.streamedReply,
                                                verified = ev.verified,
                                            )
                                        } else {
                                            app.appScope.launch {
                                                delay(550L)
                                                if (!_appInForeground.value && _liveTurn.value?.id == turnId) {
                                                    SolBgTaskService.notifyTaskCompleted(
                                                        context = app,
                                                        taskTitle = done.intentText,
                                                        reportText = done.streamedReply,
                                                        verified = ev.verified,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    // Respect real-time Task Voice Broadcast policy (`off` / `headset_bt` / `always`) at completion time!
                                    if (shouldAutoSpeakTaskNow(explicitSpeak = speakReply)) {
                                        val concise = ai.sol.next.voice.SolLiveVoiceEngine.formatConciseTaskReport(
                                            done.streamedReply,
                                            verified = ev.verified,
                                        )
                                        app.voiceSpeaker.speak(concise, force = true)
                                    }
                                }
                                SolNextWidgetProvider.refreshAll(app)
                            }
                            is CognitiveEvent.Failed -> {
                                val msg = ev.message
                                // Never burn auto-resume passes on deterministic failures
                                // (missing key / 401 / 402 / 403 / 404 / bad params) — surface them instantly.
                                val canAutoResume = autoPass < 7 &&
                                    !SolMeshClient.isPermanentFailureMessage(msg)
                                if (canAutoResume) {
                                    transientFailureMsg = msg
                                } else {
                                    reachedTerminal = true
                                    val friendly = SolMeshClient.friendlyErrorMessage(msg)
                                    mutate {
                                        it.copy(errorMsg = friendly, active = false, statusHint = "执行异常（可一键续跑）")
                                    }
                                    _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
                                    if (shouldAutoSpeakTaskNow(explicitSpeak = speakReply)) app.voiceSpeaker.speak(friendly, force = true)
                                }
                            }
                        }
                    }
                    if (reachedTerminal || transientFailureMsg == null || activeTurnId != turnId) break
                    // Seamless automatic checkpoint continuation after transient network / timeout glitch!
                    val retryDelayMs = if (autoPass == 0) 2_500L else 4_000L
                    val notice = "检测到网络或连接波动，${retryDelayMs / 1000} 秒后自动第 ${autoPass + 1} 次断点无缝续跑…"
                    SolBgTaskService.update(app, turnId, displayIntent.take(36), notice)
                    mutate {
                        it.copy(
                            logs = it.logs + "⟳ $notice（原因：${transientFailureMsg!!.take(60)}）",
                            statusHint = notice,
                        )
                    }
                    app.mesh.evictIdleConnections()
                    delay(retryDelayMs)
                    if (activeTurnId != turnId) break
                    if (!readOnlySystemTask && app.settings.backgroundVirtualDisplay.value && !app.bgHelper.connected.value) {
                        if (app.wirelessAdb.state.value.paired) {
                            withTimeoutOrNull(4_000L) {
                                app.wirelessAdb.connectAndLaunchHelper(silent = true)
                            }
                        } else if (app.isHarmonyEdition) {
                            withTimeoutOrNull(1_500L) {
                                app.wirelessAdb.connectHarmonyNoPairing(silent = true)
                            }
                        }
                    }
                    val doneSteps = _liveTurn.value?.takeIf { it.id == turnId }?.logs.orEmpty().filter { it.startsWith("✓ ") }.takeLast(16)
                    val goalWithSteers = steerBus.buildGoalSummary()
                    currentPrompt = if (doneSteps.isNotEmpty()) {
                        "【自动断点续跑 · 无步数限制 · 务必彻底完成】继续完成当前任务：\n$goalWithSteers\n已完成步骤：\n${doneSteps.joinToString("\n")}\n请先结合当前手机真实屏幕直接继续剩余全部步骤，不要重复已完成的动作，务必把任务彻底高质量做完。"
                    } else {
                        goalWithSteers
                    }
                    currentSnap = null
                }
            } catch (te: TimeoutCancellationException) {
                reachedTerminal = true
                mutate {
                    it.copy(
                        active = false,
                        errorMsg = "执行超时（${te.message?.take(60) ?: "timeout"}），点击「继续执行」可无缝续跑。",
                        statusHint = "响应超时（可一键续跑）",
                    )
                }
                _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                reachedTerminal = true
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                mutate {
                    it.copy(
                        active = false,
                        errorMsg = friendly,
                        statusHint = "执行异常（可一键续跑）",
                    )
                }
                _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
                if (shouldAutoSpeakTaskNow(explicitSpeak = speakReply)) app.voiceSpeaker.speak(friendly, force = true)
            } finally {
                if (hasDeviceTurn) driverTurnLock.unlock()
                heartbeatJob.cancel()
                val stillOwner = finalizeOwnershipCleanup()
                val wasIntentionalStop = isTurnIntentionalStop(turnId)
                if (!reachedTerminal && !wasIntentionalStop && _liveTurn.value?.id == turnId && _liveTurn.value?.active == true) {
                    mutate {
                        it.copy(
                            active = false,
                            errorMsg = it.errorMsg ?: "任务尚未完成便意外中断，点击「继续执行」可从已完成步骤无缝续跑。",
                            statusHint = "已暂停（可一键续跑）",
                        )
                    }
                    _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
                }
                if (!wasIntentionalStop) {
                    _liveTurn.value?.takeIf { it.id == turnId }?.let { fin ->
                        _turnOutcomes.tryEmit(
                            TurnOutcome(
                                turnId = turnId,
                                intent = fin.intentText,
                                reply = fin.streamedReply,
                                verified = fin.errorMsg == null && fin.statusHint.startsWith("已完成"),
                                error = fin.errorMsg,
                                needsApiKeyConfig = fin.errorMsg == SolMeshClient.MISSING_API_KEY_MESSAGE,
                            ),
                        )
                    }
                }
                // Launch next queued delegated task (if any) once this turn finishes cleanly!
                if (stillOwner && reachedTerminal && !wasIntentionalStop) {
                    val next = synchronized(queueLock) {
                        if (queuedIntents.isNotEmpty()) queuedIntents.removeFirst() else null
                    }
                    if (next != null) {
                        app.appScope.launch {
                            submitIntent(
                                text = next.text,
                                laneAlias = next.laneAlias,
                                speakReply = next.speakReply,
                                cancelRunning = false,
                                onTurnAssigned = next.onTurnAssigned,
                            )
                        }
                    }
                }
            }
        }
        launchedJob.invokeOnCompletion {
            // Guarantees WakeLock/WifiLock/ForegroundService cleanup even if cancelled before coroutine dispatch!
            finalizeOwnershipCleanup()
        }
        synchronized(sessionLock) {
            if (activeTurnId == turnId) {
                activeJob = launchedJob
            } else {
                // Superseded or stopped before registration -> cancel immediately!
                launchedJob.cancel()
            }
        }
    }

    /**
     * One-Tap Live Screen Translator & Vision Summary (`一键读屏翻译 · 总结`):
     * - Checks `app.hasConfiguredModelApi()` upfront (never fails obscurely on zero-key builds).
     * - Avoids translating Sol Next's own UI: uses active Virtual Display first, or captures the
     *   underlying non-Sol app (briefly moving Sol Next to background if triggered from Quick Center),
     *   running password-masked [ai.sol.next.vision.SolVisionEngine] + ML Kit OCR.
     * - Calls `app.mesh` supporting BOTH multimodal Vision models AND text-only models (DeepSeek) via OCR.
     * - Emits a rich [ai.sol.next.core.ui.SolGenerativeUiSpec] card with 0ms local `sol://` actions.
     */
    fun runScreenTranslateOrSummary(
        translate: Boolean = true,
        speakReply: Boolean = false,
        onTurnAssigned: ((String) -> Unit)? = null,
        onFinished: ((reply: String, error: String?) -> Unit)? = null,
    ) {
        val intentTitle = if (translate) "一键读屏翻译 · 提取要点" else "一键读屏总结 · 页面要点"
        val thread = app.conversations.activeThread()
        val turnId = "tr_${SystemClock.elapsedRealtimeNanos()}"
        onTurnAssigned?.invoke(turnId)

        if (!app.hasConfiguredModelApi()) {
            val missing = LiveTurn(
                id = turnId,
                threadId = thread.id,
                intentText = intentTitle,
                errorMsg = SolMeshClient.MISSING_API_KEY_MESSAGE,
                statusHint = "请先配置模型 API",
                active = false,
            )
            _liveTurn.value = missing
            persistTurn(missing)
            _turnOutcomes.tryEmit(
                TurnOutcome(
                    turnId = turnId,
                    intent = intentTitle,
                    reply = "",
                    verified = false,
                    error = SolMeshClient.MISSING_API_KEY_MESSAGE,
                    needsApiKeyConfig = true,
                ),
            )
            onFinished?.invoke("", SolMeshClient.MISSING_API_KEY_MESSAGE)
            return
        }

        val initialTurn = LiveTurn(
            id = turnId,
            threadId = thread.id,
            intentText = intentTitle,
            statusHint = "正在安全读取目标屏幕…",
            logs = listOf("▶ 正在读取目标应用屏幕（自动遮蔽密码框）…"),
            active = true,
        )
        val prevChatJob: Job?
        val prevActiveJob: Job?
        synchronized(sessionLock) {
            prevChatJob = chatJob
            chatJob = null
            _liveTurn.value?.takeIf { it.active }?.let { prev ->
                markTurnFlag(supersededTurnIds, prev.id)
            }
            prevActiveJob = activeJob
            activeJob = null
            activeSteerBus = null
            activeTurnId = turnId
            _liveTurn.value = initialTurn
        }
        app.voiceSpeaker.stop()
        respondConfirmation(false)
        prevChatJob?.cancel()
        prevActiveJob?.cancel()
        persistTurn(initialTurn)

        fun mutate(fn: (LiveTurn) -> LiveTurn) {
            _liveTurn.update { cur -> if (cur?.id == turnId) fn(cur) else cur }
        }

        if (activeTurnId != turnId) return
        acquireInProcessTaskLocks(turnId)
        val trCleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
        fun cleanupTranslateTurn() {
            if (!trCleanedUp.compareAndSet(false, true)) return
            releaseInProcessTaskLocks(ownerTurnId = turnId)
            synchronized(sessionLock) {
                if (activeTurnId == turnId) {
                    activeTurnId = null
                    activeJob = null
                }
            }
        }

        val launchedTranslateJob = app.appScope.launch(Dispatchers.IO) {
            val t0 = SystemClock.elapsedRealtime()
            var movedToBack = false
            try {
                // 1. Capture non-Sol target screen (Virtual Display first -> underlying Display 0 app)
                var snap: ScreenSnapshot? = null
                var targetPkg = ""
                var treeFallbackText = ""

                val vdTop = _virtualDisplayTopApp.value.trim()
                val vdUsable = _virtualDisplayActive.value &&
                    vdTop.isNotBlank() &&
                    !vdTop.startsWith(app.packageName, ignoreCase = true)

                if (vdUsable) {
                    targetPkg = vdTop
                    snap = runCatching { app.dualDriver.captureScreenSnapshot() }.getOrNull()
                } else if (app.localVirtualScreen.state.value.active) {
                    targetPkg = app.localVirtualScreen.state.value.statusLabel
                    snap = runCatching { app.localVirtualScreen.captureScreenSnapshot() }.getOrNull()
                }

                if (snap == null) {
                    val a11y = ai.sol.next.os.SolOsAccessibilityService.instance
                    if (a11y != null) {
                        var fgPkg = a11y.foregroundPackageOnDefaultDisplay().orEmpty()
                        if ((fgPkg.isBlank() || fgPkg == app.packageName) && _appInForeground.value) {
                            val hook = backgroundForCaptureHook
                            if (hook != null && runCatching { hook() }.getOrDefault(false)) {
                                movedToBack = true
                                delay(580L)
                                fgPkg = a11y.foregroundPackageOnDefaultDisplay().orEmpty()
                            }
                        }
                        if (fgPkg.isNotBlank() && fgPkg != app.packageName) {
                            targetPkg = fgPkg
                            val rawBmp = runCatching { a11y.captureRawBitmap() }.getOrNull()
                            if (rawBmp != null) {
                                try {
                                    snap = ai.sol.next.vision.SolVisionEngine.analyzeBitmap(
                                        source = rawBmp,
                                        overlayCoordGrid = false,
                                        skipOcrAndQr = false,
                                        maxSide = 1280,
                                        overlaySomBoxes = false,
                                    )
                                } finally {
                                    if (!rawBmp.isRecycled) rawBmp.recycle()
                                }
                            }
                            treeFallbackText = runCatching { a11y.dumpUiGraph() }.getOrDefault("")
                        }
                    }
                }

                if (movedToBack) {
                    runCatching {
                        val bringBack = android.content.Intent(app, ai.sol.next.canvas.SolCanvasActivity::class.java).apply {
                            addFlags(
                                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                            )
                            putExtra(ai.sol.next.canvas.SolCanvasActivity.EXTRA_OPEN_TAB, ai.sol.next.canvas.SolCanvasActivity.TAB_TASKS)
                        }
                        app.startActivity(bringBack)
                    }
                }

                if (snap == null && treeFallbackText.isBlank()) {
                    val guide = if (ai.sol.next.os.SolOsAccessibilityService.instance == null && !_virtualDisplayActive.value) {
                        "请先在「设置 › 权限管理」开启辅助操控权限（或连接后台虚拟屏），然后切换到需要翻译或总结的应用，即可一键读屏解析。"
                    } else {
                        "当前处于 Sol Next 自身界面，请先切到要翻译的目标应用（或先在后台虚拟屏打开应用），再点悬浮胶囊或快捷中心进行读屏翻译。"
                    }
                    val done = _liveTurn.value?.takeIf { it.id == turnId }?.copy(
                        active = false,
                        streamedReply = guide,
                        statusHint = "请先切到目标应用",
                        logs = listOf("✓ 已避开 Sol Next 自身界面，等待目标应用画面"),
                        totalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
                    )
                    if (done != null) {
                        _liveTurn.value = done
                        persistTurn(done)
                    }
                    _turnOutcomes.tryEmit(TurnOutcome(turnId, intentTitle, guide, verified = false))
                    onFinished?.invoke(guide, null)
                    return@launch
                }

                val targetLabel = resolveAppLabel(targetPkg)
                val rawOcrLines = snap?.ocrText.orEmpty()
                    .lineSequence()
                    .map { ai.sol.next.core.privacy.SolPrivacyRedactor.redact(it.trim()) }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .toList()
                val fallbackLines = if (rawOcrLines.size < 3 && treeFallbackText.isNotBlank()) {
                    Regex("\"([^\"]{2,60})\"")
                        .findAll(treeFallbackText)
                        .map { ai.sol.next.core.privacy.SolPrivacyRedactor.redact(it.groupValues[1].trim()) }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(36)
                        .toList()
                } else {
                    emptyList()
                }
                val combinedLines = (rawOcrLines + fallbackLines).distinct().take(60)
                val ocrText = combinedLines.joinToString("\n").take(2600)
                val visionOk = app.mesh.isVisionSupported(SolMeshClient.DEFAULT_MODEL) && !snap?.imageBase64.isNullOrBlank()

                mutate {
                    it.copy(
                        logs = listOf(
                            "✓ 已安全读取${if (targetLabel.isNotBlank()) "「$targetLabel」" else "目标页面"}（提取 ${combinedLines.size} 行文字）",
                            "▶ 正在调用 ${if (visionOk) "视觉+OCR" else "本机OCR"} 生成译文与要点…",
                        ),
                        statusHint = if (translate) "正在生成双语译文与要点…" else "正在提炼当前页面要点…",
                    )
                }

                val sysPrompt = if (translate) {
                    "你是 Sol Next 专业读屏翻译与页面摘要助手。请基于提供的屏幕画面或本机 OCR 文字，完成外文翻译（若已是中文则提炼核心要点与结构化解读），严格只输出合法 JSON（不要 Markdown 代码块）：" +
                        """{"source_lang":"源语言如英文/日文/中文","summary":"1~2句自然中文总览","items":[{"title":"中文译文或核心要点(简洁清晰)","detail":"对应关键原文或细节补充"}]}""" +
                        "。items 保留 3~6 条最有价值的信息，绝不编造屏幕中不存在的内容。"
                } else {
                    "你是 Sol Next 专业页面要点总结助手。请基于提供的屏幕画面或本机 OCR 文字，提炼最核心的 3~6 条结构化要点，严格只输出合法 JSON（不要 Markdown 代码块）：" +
                        """{"source_lang":"页面语言如中文/英文","summary":"1~2句核心结论","items":[{"title":"核心要点标题","detail":"具体数据或上下文细节"}]}""" +
                        "。绝不编造屏幕中不存在的内容。"
                }
                val userPrompt = buildString {
                    if (targetLabel.isNotBlank()) appendLine("当前应用：$targetLabel")
                    appendLine(if (translate) "请翻译当前屏幕中的外文内容，并提炼结构化中文要点。" else "请提炼当前页面的核心要点与结论。")
                    if (ocrText.isNotBlank()) {
                        appendLine("【本机密码脱敏 OCR 文字】")
                        append(ocrText)
                    } else {
                        append("（本机 OCR 未识别到文字，请直接结合截图画面理解并翻译总结）")
                    }
                }
                val messages = listOf(
                    SolMeshClient.ChatMessage("system", sysPrompt),
                    SolMeshClient.ChatMessage(
                        role = "user",
                        content = userPrompt,
                        imageBase64Png = if (visionOk) snap?.imageBase64 else null,
                        imageMime = snap?.imageMime ?: "image/jpeg",
                    ),
                )

                val completion = app.mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = messages,
                    taskHint = "screen_translate_summary",
                    reasoningEffort = "low",
                )
                val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val (readableReply, genUiSpec) = parseTranslateSummaryResponse(
                    rawResponse = completion.text,
                    ocrLines = combinedLines,
                    translate = translate,
                    elapsedMs = elapsedMs,
                    targetAppLabel = targetLabel,
                    usedVision = visionOk,
                )

                _richGenUiByTurn.putCapped(turnId, genUiSpec)
                mutate {
                    it.copy(
                        genUi = genUiSpec,
                        streamedReply = readableReply,
                        active = false,
                        totalMs = elapsedMs,
                        routeInfo = "${if (visionOk) "视觉+OCR" else "OCR"} · ${app.mesh.activePrimaryRouteLabel()}",
                        statusHint = "已完成",
                        logs = listOf(
                            "✓ 已读取${if (targetLabel.isNotBlank()) "「$targetLabel」" else "目标页面"}（${combinedLines.size} 行文字）",
                            "✓ 已生成「${genUiSpec.badge}」结构化卡片（${genUiSpec.items.size} 条）",
                        ),
                    )
                }
                _liveTurn.value?.takeIf { it.id == turnId }?.let { done ->
                    persistTurn(done)
                    if (speakReply) app.voiceSpeaker.speak(readableReply, force = true)
                }
                _turnOutcomes.tryEmit(TurnOutcome(turnId, intentTitle, readableReply, verified = true))
                onFinished?.invoke(readableReply, null)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                val needsKey = SolMeshClient.isMissingApiKey(t)
                mutate {
                    it.copy(
                        active = false,
                        errorMsg = friendly,
                        statusHint = if (needsKey) "请先配置模型 API" else "读屏解析失败",
                    )
                }
                _liveTurn.value?.takeIf { it.id == turnId }?.let(::persistTurn)
                if (speakReply) app.voiceSpeaker.speak(friendly, force = true)
                _turnOutcomes.tryEmit(
                    TurnOutcome(
                        turnId = turnId,
                        intent = intentTitle,
                        reply = "",
                        verified = false,
                        error = friendly,
                        needsApiKeyConfig = needsKey,
                    ),
                )
                onFinished?.invoke("", friendly)
            } finally {
                cleanupTranslateTurn()
            }
        }
        launchedTranslateJob.invokeOnCompletion { cleanupTranslateTurn() }
        synchronized(sessionLock) {
            if (activeTurnId == turnId) {
                activeJob = launchedTranslateJob
            } else {
                launchedTranslateJob.cancel()
            }
        }
    }

    /**
     * Handles natural Chinese voice schedule requests (e.g. `"每天早上8点帮我查电量"`,
     * `"每天21点30分提醒我打开金铲铲"`), validating safety, persisting to [SolRoutineStore],
     * scheduling via [SolRoutineScheduler], and emitting a clean confirmation turn + GenUI card.
     */
    private fun tryHandleNaturalRoutineRequest(
        clean: String,
        speakReply: Boolean,
        conversational: Boolean,
        onTurnAssigned: ((String) -> Unit)?,
        onFinished: ((reply: String, error: String?) -> Unit)?,
    ): Boolean {
        val parsed = ai.sol.next.personal.SolRoutineStore.parseNaturalScheduleRequest(clean) ?: return false
        val thread = app.conversations.activeThread()
        val turnId = "rt_${SystemClock.elapsedRealtimeNanos()}"
        onTurnAssigned?.invoke(turnId)

        val candidate = ai.sol.next.personal.SolRoutine(
            id = "",
            title = parsed.title,
            prompt = parsed.prompt,
            hour = parsed.hour,
            minute = parsed.minute,
            repeatDaily = parsed.repeatDaily,
            enabled = true,
        )
        val result = app.routineStore.upsert(candidate)
        val reply: String
        val genUi: ai.sol.next.core.ui.SolGenerativeUiSpec?
        val statusHint: String
        when (result) {
            is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved -> {
                val saved = result.routine
                ai.sol.next.personal.SolRoutineScheduler.schedule(app, saved)
                val freq = if (saved.repeatDaily) "每天" else "单次"
                reply = "已为你创建定时任务「${saved.title}」，将在$freq ${saved.formattedTime()} 自动执行：${saved.prompt}（锁屏时会自动转为安全一键通知）。"
                statusHint = "已创建定时任务"
                genUi = ai.sol.next.core.ui.SolGenerativeUiSpec(
                    title = saved.title,
                    subtitle = "端侧 AES-256 加密存储 · 锁屏自动安全保护",
                    badge = "定时任务",
                    metrics = listOf(
                        ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("执行时间", saved.formattedTime(), "accent"),
                        ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("频率", if (saved.repeatDaily) "每天重复" else "单次触发", "ok"),
                    ),
                    items = listOf(
                        ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(
                            text = saved.prompt,
                            detail = "可在「快捷中心 › 定时任务」随时开关、测试或删除",
                            checked = true,
                        ),
                    ),
                    actions = listOf(
                        ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("立即测试一次", saved.prompt),
                        ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("语音朗读", "sol://speak"),
                    ),
                )
            }
            is ai.sol.next.personal.SolRoutineStore.UpsertResult.Rejected -> {
                reply = result.reason
                statusHint = "安全策略已拦截"
                genUi = null
            }
        }

        if (genUi != null) {
            _richGenUiByTurn.putCapped(turnId, genUi)
        }
        val turn = LiveTurn(
            id = turnId,
            threadId = thread.id,
            intentText = clean,
            streamedReply = reply,
            genUi = genUi,
            routeInfo = "本机直达 · 定时任务",
            system0Fast = true,
            totalMs = 12L,
            statusHint = statusHint,
            logs = listOf("✓ $statusHint"),
            active = false,
            conversational = conversational,
        )
        _liveTurn.value = turn
        persistTurn(turn)
        if (speakReply) app.voiceSpeaker.speak(reply, force = true)
        _turnOutcomes.tryEmit(
            TurnOutcome(
                turnId = turnId,
                intent = clean,
                reply = reply,
                verified = result is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved,
                conversational = conversational,
            ),
        )
        onFinished?.invoke(reply, null)
        return true
    }

    /**
     * Handles direct 0ms recall queries for earlier rounds' archived task reports (e.g. "把第1轮报告给我看",
     * "前几轮的报告在哪查") directly from [SolTaskReportStore] without losing any characters!
     */
    private fun tryHandleDirectReportRecall(
        clean: String,
        speakReply: Boolean,
        conversational: Boolean,
        onTurnAssigned: ((String) -> Unit)?,
        onFinished: ((reply: String, error: String?) -> Unit)?,
    ): Boolean {
        val thread = app.conversations.activeThread()
        val (reply, matched) = app.reportArchive.tryBuildDirectRecallReply(clean, thread.id) ?: return false
        val turnId = "rp_${SystemClock.elapsedRealtimeNanos()}"
        onTurnAssigned?.invoke(turnId)
        val genUi = if (matched.isNotEmpty()) {
            ai.sol.next.core.ui.SolGenerativeUiSpec(
                title = "已找回历史任务报告（共 ${matched.size} 轮）",
                subtitle = "本机永久报告档案 · 完整全文无截断",
                badge = "报告档案",
                metrics = listOf(
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("命中轮次", "${matched.size} 轮", "ok"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("总字数", "${matched.sumOf { it.reportText.length }} 字", "accent"),
                ),
                items = matched.take(6).map { r ->
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(
                        text = "第 ${r.roundIndex} 轮 · ${r.title.take(36)}",
                        detail = r.summaryExcerpt.take(80),
                        checked = r.verified,
                    )
                },
                actions = listOf(
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("复制全部", "sol://copy"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("汇总成一份总报告", "请汇总整理当前会话全部轮次的历史报告，去重输出一份完整总报告"),
                ),
            )
        } else null
        if (genUi != null) _richGenUiByTurn.putCapped(turnId, genUi)
        val turn = LiveTurn(
            id = turnId,
            threadId = thread.id,
            intentText = clean,
            streamedReply = reply,
            genUi = genUi,
            routeInfo = "本机直达 · 历史报告档案",
            system0Fast = true,
            totalMs = 8L,
            statusHint = "已完成",
            logs = listOf("✓ 从本机永久档案找回 ${matched.size} 轮完整报告"),
            active = false,
            conversational = conversational,
        )
        _liveTurn.value = turn
        persistTurn(turn)
        if (speakReply) app.voiceSpeaker.speak("已从历史报告档案找回 ${matched.size} 轮完整报告。", force = true)
        _turnOutcomes.tryEmit(TurnOutcome(turnId, clean, reply, verified = true, conversational = conversational))
        onFinished?.invoke(reply, null)
        return true
    }

    private fun persistTurn(turn: LiveTurn) {
        val dmSum = turn.dualMind?.let { "⚡+🧠 思行并发 · ${it.fastAction} || ${it.slowFocus} · 省时 ${it.savedMs}ms" }
        val jccSum = turn.jcc?.let { "⚔️ JccDeepEngine 2.0 (${it.tier}) · ${it.actionCode} · DPS ×${it.dpsMultiplier} · 胜率 ${(it.simWinRate * 100).toInt()}%" }
        val visSum = turn.vision?.let { "👁 视觉感知 ${it.width}×${it.height} (${it.captureMs}ms) · 边缘 ${"%.2f".format(it.edgeEnergy)}" }
        app.conversations.upsertTurn(
            turn.threadId,
            SolConversationStore.PersistedTurn(
                id = turn.id,
                intentText = turn.intentText,
                replyText = turn.streamedReply,
                routeInfo = turn.routeInfo,
                system0Fast = turn.system0Fast,
                cacheHit = turn.cacheHit,
                logs = turn.logs,
                visionHeadline = visSum,
                dualMindSummary = dmSum,
                jccSummary = jccSum,
                compiledSkill = turn.compiledSkill,
                totalMs = turn.totalMs,
                errorMsg = turn.errorMsg,
            ),
        )
        // Permanently archive every finished task report (and substantial non-casual replies) so earlier
        // rounds are NEVER lost even across 100+ rounds or app restarts!
        val isRecallEcho = turn.id.startsWith("rp_")
        val isCasualTiny = turn.conversational && turn.logs.isEmpty() && turn.streamedReply.length < 120
        if (!turn.active && !isRecallEcho && !isCasualTiny && turn.streamedReply.isNotBlank() && turn.streamedReply != "已停止本次执行。") {
            app.reportArchive.upsertReport(
                id = turn.id,
                threadId = turn.threadId,
                title = turn.intentText,
                reportText = turn.streamedReply,
                logs = turn.logs,
                verified = turn.errorMsg.isNullOrBlank() && !turn.statusHint.contains("待核验"),
                partial = turn.statusHint.contains("待核验") || turn.statusHint.contains("停止"),
                totalMs = turn.totalMs,
            )
        }
    }

    /**
     * Launches a direct Singularity Frontier Super-Compute session (`swarm` | `deep_research` | `tree_search`),
     * streaming live per-stage telemetry onto Screen 2 and permanently archiving the deliverable into
     * `SolTaskReportStore`, `SolTitansMemory`, and `SolKnowledgeGraphEngine`.
     */
    fun runFrontierLabTask(mode: String, topic: String) {
        val cleanTopic = topic.trim()
        if (cleanTopic.isEmpty()) return
        val threadId = app.conversations.activeThreadId.value
        val turnId = "fl_" + UUID.randomUUID().toString().replace("-", "").take(10)
        val label = when (mode.lowercase()) {
            "swarm" -> "🐝 多智能体蜂群辩论：$cleanTopic"
            "deep_research" -> "🌐 全网多跳深度研究：$cleanTopic"
            "tree_search" -> "🌳 测试时树搜索求解：$cleanTopic"
            else -> "⚡ 前沿超算：$cleanTopic"
        }
        val logs = mutableListOf("已启动 $label")
        val initialTurn = LiveTurn(
            id = turnId,
            threadId = threadId,
            intentText = label,
            statusHint = "正在调度前沿多核超算引擎…",
            logs = listOf("已启动 $label"),
            active = true,
        )
        val prevChatJob: Job?
        val prevActiveJob: Job?
        synchronized(sessionLock) {
            prevChatJob = chatJob
            chatJob = null
            _liveTurn.value?.takeIf { it.active }?.let { prev ->
                markTurnFlag(supersededTurnIds, prev.id)
            }
            prevActiveJob = activeJob
            activeJob = null
            activeSteerBus = null
            activeTurnId = turnId
            _liveTurn.value = initialTurn
        }
        app.voiceSpeaker.stop()
        respondConfirmation(false)
        prevChatJob?.cancel()
        prevActiveJob?.cancel()
        persistTurn(initialTurn)

        if (activeTurnId != turnId) return
        acquireInProcessTaskLocks(turnId)
        val flCleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
        fun cleanupFrontierTurn() {
            if (!flCleanedUp.compareAndSet(false, true)) return
            releaseInProcessTaskLocks(ownerTurnId = turnId)
            synchronized(sessionLock) {
                if (activeTurnId == turnId) {
                    activeTurnId = null
                    activeJob = null
                }
            }
        }

        val launchedFrontierJob = app.appScope.launch(Dispatchers.IO) {
            val t0 = SystemClock.elapsedRealtime()
            fun appendProgress(line: String) {
                synchronized(logs) { logs += line }
                _liveTurn.update { cur ->
                    if (cur?.id != turnId) cur
                    else cur.copy(
                        statusHint = line.take(64),
                        logs = synchronized(logs) { logs.toList() },
                    )
                }
            }
            try {
                val replyText = when (mode.lowercase()) {
                    "swarm" -> app.agentSwarm.runCouncil(cleanTopic, onProgress = ::appendProgress).finalSynthesis
                    "deep_research" -> app.deepResearch.runResearch(cleanTopic, depth = "deep", onProgress = ::appendProgress).markdownReport
                    "tree_search" -> {
                        val res = app.testTimeSearch.solveWithTreeSearch(cleanTopic, onProgress = ::appendProgress)
                        val scoreBar = res.branches.joinToString(" · ") { "${it.label}(${it.verifierScore}分)" }
                        "**测试时推理分支评分**：$scoreBar（胜出：**${res.winnerLabel}**）\n\n${res.refinedAnswer}"
                    }
                    else -> app.agentSwarm.runCouncil(cleanTopic, onProgress = ::appendProgress).finalSynthesis
                }
                val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val finalTurn = LiveTurn(
                    id = turnId,
                    threadId = threadId,
                    intentText = label,
                    streamedReply = replyText,
                    logs = synchronized(logs) { logs.toList() },
                    totalMs = elapsed,
                    errorMsg = null,
                    statusHint = "✓ 前沿超算报告已生成并永久归档",
                    active = false,
                )
                _liveTurn.update { cur -> if (cur?.id == turnId) finalTurn else cur }
                persistTurn(finalTurn)
                if (replyText.length >= 24) {
                    runCatching {
                        app.titansMemory.observeAndMemorize(cleanTopic.take(40), replyText.take(280), category = "前沿研报")
                    }
                    runCatching {
                        app.knowledgeGraph.ingestFromText(replyText, source = cleanTopic.take(18))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                val failedTurn = LiveTurn(
                    id = turnId,
                    threadId = threadId,
                    intentText = label,
                    streamedReply = "",
                    logs = synchronized(logs) { logs.toList() },
                    totalMs = elapsed,
                    errorMsg = friendly,
                    statusHint = "执行异常",
                    active = false,
                )
                _liveTurn.update { cur -> if (cur?.id == turnId) failedTurn else cur }
                persistTurn(failedTurn)
            } finally {
                cleanupFrontierTurn()
            }
        }
        launchedFrontierJob.invokeOnCompletion { cleanupFrontierTurn() }
        synchronized(sessionLock) {
            if (activeTurnId == turnId) {
                activeJob = launchedFrontierJob
            } else {
                launchedFrontierJob.cancel()
            }
        }
    }

    companion object {
        private const val MAX_RICH_TURN_CACHE = 10
        private const val MAX_TURN_FLAG_HISTORY = 64
        private const val CONFIRMATION_TIMEOUT_MS = 90_000L

        private val TRANSLATE_SCREEN_REGEX = Regex(
            """(?:读屏|截屏|截图|看屏|当前屏幕|当前页面|这个页面|屏幕).{0,6}翻译|翻译.{0,6}(?:当前屏幕|屏幕|当前页面|这个页面|页面|外文)""",
            RegexOption.IGNORE_CASE,
        )
        private val SUMMARY_SCREEN_REGEX = Regex(
            """(?:总结|概括|摘要|提炼).{0,6}(?:当前页面|当前屏幕|这个页面|屏幕|页面)|(?:读屏|当前页面|当前屏幕).{0,4}(?:总结|摘要|要点)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Detects voice/quick-tile intents targeting One-Tap Screen Translate or Vision Summary.
         * Returns `true` for translate+summary, `false` for summary-only, `null` for other intents.
         */
        fun detectScreenTranslateIntent(utterance: String): Boolean? {
            val clean = utterance.trim()
            if (clean.isEmpty()) return null
            if (TRANSLATE_SCREEN_REGEX.containsMatchIn(clean)) return true
            if (SUMMARY_SCREEN_REGEX.containsMatchIn(clean)) return false
            return null
        }

        /**
         * Parses 0ms local `sol://` Generative UI actions so tapping `复制结果` / `语音朗读` / `存入记忆`
         * executes locally without launching a redundant LLM turn.
         */
        fun parseLocalGenUiAction(
            actionPrompt: String,
            fallbackContent: String = "",
            defaultKey: String = "屏幕要点",
        ): LocalGenUiAction? {
            val raw = actionPrompt.trim()
            if (!raw.startsWith("sol://", ignoreCase = true)) return null
            val withoutScheme = raw.substring(6)
            val host = withoutScheme.substringBefore('?').substringBefore('/').trim().lowercase()
            val query = withoutScheme.substringAfter('?', "")
            val params = parseQueryParams(query)
            val fallback = fallbackContent.trim()
            return when (host) {
                "copy" -> LocalGenUiAction.Copy(params["text"]?.ifBlank { null } ?: fallback)
                "speak" -> LocalGenUiAction.Speak(params["text"]?.ifBlank { null } ?: fallback)
                "save_fact", "save-fact", "remember" -> LocalGenUiAction.SaveFact(
                    category = params["category"]?.ifBlank { null } ?: "偏好",
                    key = params["key"]?.ifBlank { null } ?: defaultKey,
                    value = params["value"]?.ifBlank { null } ?: params["text"]?.ifBlank { null } ?: fallback,
                )
                else -> null
            }
        }

        private fun parseQueryParams(query: String): Map<String, String> {
            if (query.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isBlank()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                val dk = runCatching { java.net.URLDecoder.decode(k, "UTF-8") }.getOrDefault(k).trim().lowercase()
                val dv = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v).trim()
                if (dk.isNotEmpty()) out[dk] = dv
            }
            return out
        }

        /**
         * Parses LLM translation/summary output (JSON preferred, graceful bullet fallback) into
         * a polished [ai.sol.next.core.ui.SolGenerativeUiSpec] card with 2×2 metrics and `sol://` actions.
         */
        internal fun parseTranslateSummaryResponse(
            rawResponse: String,
            ocrLines: List<String>,
            translate: Boolean,
            elapsedMs: Long,
            targetAppLabel: String = "",
            usedVision: Boolean = false,
        ): Pair<String, ai.sol.next.core.ui.SolGenerativeUiSpec> {
            val cleaned = rawResponse.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            var detectedLang = ""
            var summary = ""
            val items = mutableListOf<ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem>()

            val jsonCandidate = cleaned.indexOf('{').takeIf { it >= 0 }?.let { start ->
                val end = cleaned.lastIndexOf('}')
                if (end > start) cleaned.substring(start, end + 1) else null
            }
            if (jsonCandidate != null) {
                runCatching {
                    val parser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
                    val obj = parser.parseToJsonElement(jsonCandidate) as? kotlinx.serialization.json.JsonObject
                    if (obj != null) {
                        detectedLang = (obj["source_lang"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                        summary = (obj["summary"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                        val arr = obj["items"] as? kotlinx.serialization.json.JsonArray
                        if (arr != null) {
                            for (i in 0 until arr.size.coerceAtMost(6)) {
                                val el = arr[i] as? kotlinx.serialization.json.JsonObject ?: continue
                                val title = (el["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                                val detail = (el["detail"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                                if (title.isNotEmpty()) {
                                    items += ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(
                                        text = title.take(120),
                                        detail = detail.take(160),
                                        checked = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (items.isEmpty()) {
                val lines = cleaned.lineSequence()
                    .map { it.trim().replaceFirst(Regex("""^[-•*\d.、)\s]+"""), "").trim() }
                    .filter { it.length >= 2 && !it.startsWith("{") && !it.startsWith("}") }
                    .take(6)
                    .toList()
                if (summary.isBlank()) summary = lines.firstOrNull().orEmpty()
                lines.forEach { line ->
                    items += ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(text = line.take(120))
                }
            }

            val lang = detectedLang.ifBlank { guessScreenLanguage(ocrLines) }
            val lineCount = ocrLines.size.coerceAtLeast(items.size)
            val secLabel = String.format(java.util.Locale.US, "%.1fs", elapsedMs.coerceAtLeast(100L) / 1000.0)
            val readableReply = buildString {
                if (summary.isNotBlank()) appendLine(summary)
                items.forEachIndexed { idx, it ->
                    append("${idx + 1}. ${it.text}")
                    if (it.detail.isNotBlank()) append("（${it.detail}）")
                    if (idx < items.lastIndex) appendLine()
                }
            }.trim().ifBlank { cleaned.ifBlank { "已完成屏幕内容解析。" } }

            val modeLabel = if (usedVision) "视觉 + OCR" else "本机 OCR"
            val subtitle = if (targetAppLabel.isNotBlank()) {
                "来源：$targetAppLabel · $modeLabel"
            } else {
                "端侧隐私脱敏 · $modeLabel"
            }

            val spec = ai.sol.next.core.ui.SolGenerativeUiSpec(
                title = if (translate) "屏幕翻译与要点" else "页面要点总结",
                subtitle = subtitle,
                badge = "译文·要点",
                metrics = listOf(
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("语言", lang, "accent"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("原文行数", "${lineCount} 行", "ok"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("摘要条数", "${items.size} 条", "accent"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric("耗时", secLabel, "ok"),
                ),
                items = items.take(6),
                actions = listOf(
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("复制结果", "sol://copy"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("语音朗读", "sol://speak"),
                    ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction("存入记忆", "sol://save_fact"),
                ),
            )
            return readableReply to spec
        }

        private fun guessScreenLanguage(lines: List<String>): String {
            val sample = lines.joinToString(" ")
            val cjk = sample.count { it.code in 0x4E00..0x9FFF }
            val kana = sample.count { it.code in 0x3040..0x30FF }
            val latin = sample.count { it in 'a'..'z' || it in 'A'..'Z' }
            return when {
                kana >= 4 -> "日文"
                latin > cjk * 2 && latin >= 12 -> "英文"
                cjk >= 4 && latin >= 12 -> "中英双语"
                cjk >= 4 -> "中文"
                else -> "多语言"
            }
        }

        private const val TEXT_CHAT_SYSTEM_PROMPT =
            "你是 Sol Next，用户手机上的全能 AI 助手。请给出清晰、准确、结构化的回答，可恰当使用 Markdown 标题、要点列表与代码块提升可读性。" +
                "如果用户想让你直接操控手机应用，温和提示可切换底部「任务」模式交由后台虚拟屏自动执行。"

        private const val CHAT_SYSTEM_PROMPT =
            "你是 Sol Next，用户手机上的贴心 AI 语音伙伴。用自然、口语化、简洁的语言直接回答（通常 1~3 句话），" +
                "不要使用 Markdown、列表、代码块或表情符号，因为回答会被直接朗读出来。" +
                "如果消息中附带了【内置实时联网搜索结果 · Brave Search】，直接口语化播报其中的最新结果。" +
                "如果用户想让你操作手机（打开应用、发消息、设置、拨号等），简短确认并告诉他可以直接说出要执行的操作。"

        private val LOCALIZED_APP_PACKAGES: Map<String, String> = mapOf(
            "com.android.settings" to "系统设置",
            "com.android.systemui" to "系统界面",
            "com.miui.home" to "桌面",
            "com.huawei.android.launcher" to "桌面",
            "com.hihonor.android.launcher" to "桌面",
            "com.sec.android.app.launcher" to "桌面",
            "com.oppo.launcher" to "桌面",
            "com.bbk.launcher2" to "桌面",
            "com.google.android.apps.nexuslauncher" to "桌面",
            "com.tencent.mm" to "微信",
            "com.tencent.mobileqq" to "QQ",
            "com.eg.android.AlipayGphone" to "支付宝",
            "com.tencent.jkchess" to "金铲铲之战",
            "com.tencent.tmgp.sgame" to "王者荣耀",
            "com.tencent.tmgp.pubgmhd" to "和平精英",
            "com.tencent.lolm" to "英雄联盟手游",
            "com.miHoYo.Yuanshen" to "原神",
            "com.miHoYo.ys.bilibili" to "原神",
            "com.miHoYo.hkrpg" to "崩坏：星穹铁道",
            "com.taobao.taobao" to "淘宝",
            "com.jingdong.app.mall" to "京东",
            "com.sankuai.meituan" to "美团",
            "com.ss.android.ugc.aweme" to "抖音",
            "com.xingin.xhs" to "小红书",
            "tv.danmaku.bili" to "哔哩哔哩",
            "com.autonavi.minimap" to "高德地图",
            "com.baidu.BaiduMap" to "百度地图",
            "com.android.dialer" to "电话",
            "com.google.android.dialer" to "电话",
            "com.android.contacts" to "通讯录",
            "com.android.deskclock" to "时钟",
            "com.google.android.deskclock" to "时钟",
            "com.android.vending" to "应用商店",
            "com.xiaomi.market" to "应用商店",
            "ai.sol.next" to "Sol Next",
        )

        /**
         * Resolves raw `pkg`, `pkg/.Activity`, or English system names (`Settings` / `SubSettings` / `Launcher`)
         * into clean localized Chinese app titles for Screen 1/2 virtual-screen badges.
         */
        fun localizePackageLabel(
            pkgOrLabel: String,
            pmFallback: (String) -> String? = { null },
        ): String {
            val raw = pkgOrLabel.trim()
            if (raw.isEmpty()) return ""
            // Handle `com.android.settings/.SubSettings` cleanly.
            val base = raw.substringBefore('/').trim()
            val activityPart = raw.substringAfter('/', "").trim()
            if (base.any { it.code > 0x7F }) return base // already localized Chinese label
            LOCALIZED_APP_PACKAGES[base]?.let { return it }
            val lowerBase = base.lowercase()
            val lowerAct = activityPart.lowercase()
            if ("launcher" in lowerBase || lowerBase.endsWith(".home")) return "桌面"
            if ("settings" in lowerBase || "subsettings" in lowerAct) return "系统设置"
            if (!base.contains('.')) {
                return when (lowerBase) {
                    "settings", "subsettings" -> "系统设置"
                    "launcher", "home" -> "桌面"
                    else -> base
                }
            }
            val pmLabel = pmFallback(base)?.trim().orEmpty()
            return when (pmLabel.lowercase()) {
                "" -> base
                "settings" -> "系统设置"
                "phone", "dialer" -> "电话"
                "clock" -> "时钟"
                "contacts" -> "通讯录"
                "messages" -> "信息"
                "camera" -> "相机"
                "gallery", "photos" -> "相册"
                "files" -> "文件管理"
                "chrome" -> "Chrome 浏览器"
                else -> pmLabel
            }
        }
    }

    private fun friendlyToolName(name: String): String = when (name) {
        "ui_click" -> "精准点击"
        "ui_type" -> "核验输入"
        "ui_scroll" -> "滚动查找"
        "ui_navigate" -> "系统导航"
        "app_open" -> "直达应用"
        "sys_action" -> "系统直连"
        "ui_inspect" -> "视觉精校"
        "ui_gesture" -> "精准手势"
        "task_note" -> "记录要点"
        "task_report_query" -> "查询历史报告"
        "connector_plugin" -> "微信/飞书插件"
        "mcp_a2a_call" -> "MCP / A2A 生态"
        "web_deep_research" -> "全网深度研究"
        "compute_engine" -> "零幻觉精确算力"
        "frontier_council" -> "蜂群 / 树搜索超算"
        "task_finish" -> "完成核验"
        "phone_call" -> "AI 电话"
        "realtime_play" -> "实时操作"
        "os_system_api" -> "系统底层直操"
        "os_sys_shell" -> "uid=2000 系统指令"
        "os_see_screen" -> "后台/零拷贝看屏"
        "os_read_screen" -> "读取屏幕元素树"
        "os_click_text" -> "智能文字点击"
        "os_click_and_type" -> "一步点击并输入"
        "os_scroll_find_click" -> "自动滚屏查找点击"
        "os_wait_for" -> "事件驱动等待"
        "os_type_text" -> "自动输入文本"
        "os_semantic_action" -> "系统语义直达"
        "os_open_app" -> "启动应用"
        "os_deep_link" -> "Deep-Link 瞬移直达"
        "os_tap" -> "点击屏幕"
        "os_swipe" -> "Rust 弧线滑动"
        "os_drag" -> "Rust 四段精准拖动"
        "os_long_press" -> "Rust 一步精准长按"
        "os_pinch" -> "硬件双指缩放"
        "os_multi_touch" -> "60Hz 多指并发触控"
        "os_realtime_play" -> "FSD 统一视动主神经"
        "os_memo" -> "跨 App 任务记忆黑板"
        "os_global_action" -> "系统导航键"
        "os_wait" -> "等待界面加载"
        "os_list_apps" -> "读取已装应用"
        "os_ask_confirm" -> "安全确认门控"
        "os_batch_actions" -> "FSD 端到端单步神经"
        "engine_jcc" -> "金铲铲 4×7 模拟"
        "jcc_skill_plan" -> "金铲铲技能包规划"
        else -> name
    }
}
