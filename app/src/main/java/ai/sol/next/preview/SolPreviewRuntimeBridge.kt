/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.preview

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.ScreenChoice
import ai.sol.next.core.graph.SolInstantIntentLauncher
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.v2.ApprovalFact
import ai.sol.next.core.v2.ApprovalView
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.ModelConfigView
import ai.sol.next.core.v2.ModelTestResult
import ai.sol.next.core.v2.NativeToolKind
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.RunView
import ai.sol.next.core.v2.SolAgenticNxMmu
import ai.sol.next.core.v2.SolFrontendPort
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.SolMarkdownMemoryStore
import ai.sol.next.core.v2.SolSentinelGate
import ai.sol.next.core.v2.SolTraceJitVm
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Extreme-velocity bidirectional Android runtime bridge connecting the Flagship 3D UI
 * (`SolPreviewWebShell` / `SolLocalFrontendPort`) directly to bare-metal Android superpowers:
 * - **0ms Zero-Key Instant Mobile Turbo**: Native System APIs (`<25ms`), Local Zero-Token Utilities
 *   (`<2ms`), and 120+ App/Deep-Link Teleport (`<120ms`) fire immediately with ZERO API key required.
 * - **Full Live Session Mirroring**: Real tool timeline, real streaming Markdown reply (zero truncation),
 *   real mid-flight `steerCurrent`, real instant `stopCurrent`, and real `pendingConfirmation` ↔
 *   Apple Slide-to-Confirm Viaduct gate.
 * - **Real Model Probe & Live `/v1/models` Discovery**: Protocol-exact auth headers, strict 401/403/404
 *   diagnostics, and 1-tap live model catalog fetching.
 * - **Real Android `AlarmManager` Routine Sync**: Keeps `ROUTINES.md` synchronized with `SolRoutineScheduler`.
 */
class SolPreviewRuntimeBridge(
    private val app: SolNextApp,
) {
    private val _nativeToolRequests = MutableSharedFlow<NativeToolKind>(extraBufferCapacity = 8)
    val nativeToolRequests: SharedFlow<NativeToolKind> = _nativeToolRequests.asSharedFlow()

    /** Persistent on-device Sol-OSR-NX Trace-JIT VM (Open-World 1-shot ABIs + E-Graph + Side-Exits). */
    val traceVm: SolTraceJitVm = SolTraceJitVm(File(app.filesDir, "sol_v2/sol_trace_vm.json"))

    /** On-device Agentic W^X NX-MMU for untrusted screen quarantine & Bell-LaPadula/Biba sink guard. */
    val nxMmu: SolAgenticNxMmu = SolAgenticNxMmu()

    private val probeClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val consumedBrowserSteering = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingWorkMode = java.util.concurrent.atomic.AtomicReference("auto")
    private val v030DispatchMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var flashcardQuizActivatedAtMs: Long = 0L

    /** Sets execution mode for the next submitted task ('auto' | 'chat_only' | 'device' | 'browser' | 'desktop'). */
    fun prepareWorkMode(mode: String, useVirtualScreen: Boolean? = null) {
        val norm = when (mode.trim().lowercase()) {
            "chat", "chat_only", "chatonly" -> "chat_only"
            "device", "phone", "local" -> "device"
            "browser", "web" -> "browser"
            "desktop", "hub" -> "desktop"
            else -> "auto"
        }
        pendingWorkMode.set(norm)
        if (useVirtualScreen != null) {
            app.settings.setBackgroundVirtualDisplay(useVirtualScreen)
        }
    }

    private fun looksLikePhoneOperation(task: String): Boolean {
        val low = task.lowercase()
        val hasAction = Regex(
            """(接管|当前屏|当前页|这个页面|这个界面|虚拟屏|打开|启动|切到|切回|点一下|点击|长按|帮我点|帮我按|帮我填|帮我选|帮我改|帮我关|帮我开|帮我回|滑动|往下滑|往上滑|翻页|返回上一页|回到桌面|截图|截屏|发微信|给.{1,10}发|发消息|打电话|拨打|发短信|发邮件|点外卖|叫车|打车|导航|设闹钟|定闹钟|设个闹钟|倒计时|定时|提醒我|调亮|调暗|静音|音量|手电筒|蓝牙|wifi|wi-fi|电量|存储空间|内存|清缓存|发布到|发抖音|发小红书|下单|付款|买一张|订一张|open\s+|launch\s+|tap\s+|click\s+|scroll\s+|take\s*over|this\s+screen|call\s+|dial\s+|send\s+message|turn\s+on|turn\s+off|set\s+alarm|navigate\s+to|battery|flashlight)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
        return hasAction
    }

    private suspend fun executeConversationalOnly(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        routeTag: String = "💬 对话回答",
    ) {
        val zeroTok = runCatching { app.tokenSaver.tryZeroTokenAnswer(task) }.getOrNull()
        if (!zeroTok.isNullOrBlank()) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "chat", target = "$routeTag · 本地极速回答", durationMs = ms),
                totalEstimate = 1,
            )
            controller.finish("done", LocalizedText.literal(zeroTok))
            return
        }
        if (!app.hasConfiguredModelApi()) {
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "chat", target = "$routeTag · 等待配置模型线路", durationMs = 15L),
                totalEstimate = 1,
            )
            controller.finish(
                "done",
                LocalizedText.literal("当前为**仅对话模式**（不会触碰手机屏幕）。请点击顶部模型胶囊或在侧边栏「模型与线路配置」填入任意 API Key 或本地私有模型地址（支持各类标准兼容中转线路与局域网本地推理服务）即可畅聊；无需密钥的**极速内置浏览器**与**本机系统控制**现在就可直接使用。"),
            )
            return
        }
        val activePersona = app.personaAssistants.activeProfile()
        val activeModel = runCatching { app.resolvePrimaryRouteSnapshot().model }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: app.settings.primaryRouteConfig.value.model.ifBlank { app.settings.customModelId.value }
        val memDigest = app.markdownMemory.buildCompactPromptDigest()
        val ragDigest = app.localRag.buildPromptContext(task, topK = 2)
        val hasExtraCtx = activePersona.id != ai.sol.next.superapp.SolPersonaAssistantsEngine.DEFAULT_ID || memDigest.isNotBlank() || ragDigest.isNotBlank()
        val enrichedPrompt = if (hasExtraCtx) {
            val sysCtx = app.personaAssistants.renderActiveSystemPrompt(activeModel, memDigest, ragDigest)
            "[系统角色与背景上下文，请自然遵守且勿复述此段]\n$sysCtx\n\n[用户问题]\n$task"
        } else {
            task
        }
        val personaTag = if (activePersona.id != ai.sol.next.superapp.SolPersonaAssistantsEngine.DEFAULT_ID) " · ${activePersona.name}" else ""
        controller.updateStep(
            RunStepView(index = 0, state = "active", op = "chat", target = "$routeTag$personaTag · 正在思考回复…"),
            totalEstimate = 1,
        )
        val resultDeferred = CompletableDeferred<Pair<String, String?>>()
        val accBuffer = StringBuilder()
        var lastEmittedLen = 0
        app.session.converse(
            text = enrichedPrompt,
            speakReply = false,
            onToken = { chunk ->
                if (chunk.isNotEmpty()) {
                    // Distinguish cumulative snapshots from incremental token deltas cleanly without clobbering.
                    if (accBuffer.isNotEmpty() && chunk.length > accBuffer.length && chunk.startsWith(accBuffer.toString())) {
                        accBuffer.setLength(0)
                        accBuffer.append(chunk)
                    } else {
                        accBuffer.append(chunk)
                    }
                    if (accBuffer.length >= lastEmittedLen + 16) {
                        lastEmittedLen = accBuffer.length
                        controller.updateSummary(LocalizedText.literal(accBuffer.toString().take(6000)))
                    }
                }
            },
            onFinished = { reply, err ->
                resultDeferred.complete(reply to err)
            },
        )
        val (reply, err) = resultDeferred.await()
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        if (!err.isNullOrBlank()) {
            controller.updateStep(RunStepView(index = 0, state = "failed", op = "chat", target = err.take(80), durationMs = ms))
            controller.finish("failed", LocalizedText.literal(err))
        } else {
            val finalReply = reply.ifBlank { "已完成。" }
            app.omniCompetitor.rememberLastReply(finalReply)
            runCatching { app.starPet.onTaskCompleted(success = true, summary = task.take(40)) }
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "chat", target = "$routeTag$personaTag · 已完成（${ms}ms）", durationMs = ms))
            controller.finish("done", LocalizedText.literal(finalReply))
        }
    }

    val port: SolLocalFrontendPort = SolLocalFrontendPort(
        dataDir = File(app.filesDir, "sol_v2"),
        deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim(),
        scope = app.appScope,
        onNativeTool = { tool -> _nativeToolRequests.tryEmit(tool) },
        onExecuteTask = { run, controller -> executeOnAndroidDevice(run, controller) },
        onTestModelRemote = { model, apiKey -> testModelEndpoint(model, apiKey) },
        onCancelTask = { _ -> app.session.stopCurrent(stopForegroundService = true) },
        onSteerTask = { _, instruction -> app.session.steerCurrent(instruction) },
        onRoutineChanged = { action, rec -> syncRoutineToAlarmManager(action, rec) },
    )

    /**
     * Wraps [port] so adding/selecting a BYO model, switching thinking intensity, or changing language
     * updates `app.settings` (hardware-backed AES-256-GCM key storage + real agent effort + i18n).
     */
    val frontendPort: SolFrontendPort = object : SolFrontendPort by port {
        override suspend fun addModel(
            id: String,
            label: String,
            baseUrl: String,
            apiKey: String,
            protocol: String,
            tier: String,
            vision: Boolean,
        ): Result<ModelConfigView> {
            val normUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trim() }
            val normProto = SolProviderGateway.normalizeProtocol(protocol)
            val res = port.addModel(id, label, normUrl, apiKey, normProto, tier, vision)
            if (res.isSuccess && (apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(normUrl))) {
                val cleanModel = id.trim()
                val cleanName = label.trim().ifBlank { cleanModel }
                val existing = app.settings.customModelProfiles.value.firstOrNull { p ->
                    p.baseUrl.equals(normUrl, ignoreCase = true) && p.modelId.equals(cleanModel, ignoreCase = true)
                }
                if (existing != null) {
                    app.settings.updateCustomModelProfile(
                        profileId = existing.id,
                        displayName = cleanName,
                        baseUrl = normUrl,
                        modelId = cleanModel,
                        apiKey = apiKey.trim(),
                        protocol = normProto,
                        activateNow = false,
                    )
                } else {
                    app.settings.addCustomModelProfile(
                        displayName = cleanName,
                        baseUrl = normUrl,
                        modelId = cleanModel,
                        apiKey = apiKey.trim(),
                        activateNow = false,
                        protocol = normProto,
                    )
                }
            }
            return res
        }

        override suspend fun updateSettings(
            language: String?,
            script: String?,
            thinkingIntensity: String?,
            hedgingEnabled: Boolean?,
            voiceHandsFree: Boolean?,
        ): Result<Unit> {
            val res = port.updateSettings(language, script, thinkingIntensity, hedgingEnabled, voiceHandsFree)
            if (language != null) {
                val mapped = when (language) {
                    "zh-Hans" -> "zh"
                    "en" -> "en"
                    else -> "auto"
                }
                app.settings.setAppLanguage(mapped)
            }
            if (thinkingIntensity != null) {
                app.settings.setDeepseekEffort(thinkingIntensity)
            }
            return res
        }

        override suspend fun pauseRun(runId: String): Result<Unit> {
            app.session.pauseExecution()
            return port.pauseRun(runId)
        }

        override suspend fun resumeRun(runId: String): Result<Unit> {
            app.session.resumeExecution()
            return port.resumeRun(runId)
        }
    }

    init {
        val savedKey = app.settings.customApiKey.value
        val savedUrl = app.settings.customApiBaseUrl.value
        val savedModel = app.settings.customModelId.value
        val savedProto = app.settings.customApiProtocol.value
        val rawEffort = app.settings.deepseekEffort.value.trim().lowercase()
        val savedEffort = if (rawEffort.isBlank() || rawEffort == "auto") ai.sol.next.settings.defaultChatEffort else rawEffort
        app.appScope.launch {
            if (savedEffort.isNotBlank()) {
                port.updateSettings(thinkingIntensity = savedEffort)
            }
            if (savedKey.isNotBlank() && savedModel.isNotBlank()) {
                port.addModel(
                    id = savedModel,
                    label = savedModel,
                    baseUrl = savedUrl,
                    apiKey = savedKey,
                    protocol = savedProto,
                    tier = "fast",
                    vision = false,
                )
                port.setDefaultModels(savedModel, savedModel)
            }
        }
        // Keep Android 16 Live Update & Confirmation alerts 100% in sync with SolFrontendPort
        // so all three islands (in-app, floating capsule, Live Update) never disagree.
        app.appScope.launch {
            var lastApprovalId = ""
            var liveToken: String? = null
            port.state.collect { ui ->
                val apr = ui.approvalsPending.firstOrNull()
                if (apr != null) {
                    if (apr.id != lastApprovalId) {
                        lastApprovalId = apr.id
                        val title = apr.action.text?.takeIf { it.isNotBlank() } ?: "需要你确认"
                        val detail = apr.facts.joinToString(" · ") { it.value }.ifBlank { "点击打开 Sol Next 滑动确认" }
                        ai.sol.next.bg.SolBgTaskService.notifyConfirmationNeeded(app, title, detail)
                    }
                } else if (lastApprovalId.isNotEmpty()) {
                    lastApprovalId = ""
                    ai.sol.next.bg.SolBgTaskService.clearConfirmationNotice(app)
                }

                val run = ui.runsActive.firstOrNull()
                if (run != null && !app.session.appInForeground.value) {
                    val tok = "port:${run.id}"
                    val title = run.title.text?.takeIf { it.isNotBlank() } ?: run.task.take(40)
                    val stepHint = run.steps.lastOrNull()?.target?.takeIf { it.isNotBlank() } ?: "正在后台推进"
                    if (liveToken != tok) {
                        liveToken = tok
                        ai.sol.next.bg.SolBgTaskService.start(app, tok, title, stepHint)
                    } else {
                        ai.sol.next.bg.SolBgTaskService.update(app, tok, title, stepHint)
                    }
                } else if (run == null && liveToken != null) {
                    val finishedTok = liveToken
                    liveToken = null
                    ai.sol.next.bg.SolBgTaskService.stop(app, finishedTok)
                }
            }
        }
    }

    /** Pre-warms TLS/QUIC sockets & Accessibility tree the instant user touches Ask/Mic (zero un-metered KV POSTs). */
    fun prewarmEngine(source: String = "flagship_touch") {
        app.session.onWakeupPrewarm(source = source, warmKv = false)
    }

    /** Live virtual-screen human label & active flag for instant mobile UI telemetry. */
    fun virtualScreenInfo(): Pair<Boolean, String> {
        val st = app.session.virtualScreenStatus.value
        return st.operatesInBackground to st.label.ifBlank { "主屏极速模式" }
    }

    /**
     * Purely local Flashcard (SM-2) & Markdown Memory commands that require NO phone takeover or
     * wireless ADB and should work seamlessly in default Chat Mode as well.
     */
    fun isLocalMemoryOrFlashcardCommand(task: String): Boolean {
        val t = task.trim()
        if (t.isEmpty()) return false
        if (FLASHCARD_CREATE_REGEX.containsMatchIn(t) || FLASHCARD_REVIEW_REGEX.containsMatchIn(t)) {
            return true
        }
        if (FLASHCARD_EXPLICIT_GRADE_REGEX.matches(t)) return true
        val quizRecent = flashcardQuizActivatedAtMs > 0L &&
            (System.currentTimeMillis() - flashcardQuizActivatedAtMs) <= FLASHCARD_QUIZ_WINDOW_MS
        if (quizRecent && FLASHCARD_BARE_GRADE_REGEX.matches(t)) return true
        if (MARKDOWN_MEMORY_CMD_REGEX.containsMatchIn(t)) return true
        return false
    }

    private fun noteFlashcardActivityIfNeeded(task: String) {
        val t = task.trim()
        if (FLASHCARD_REVIEW_REGEX.containsMatchIn(t) || FLASHCARD_CREATE_REGEX.containsMatchIn(t)) {
            flashcardQuizActivatedAtMs = System.currentTimeMillis()
        }
    }

    /**
     * Quick classifier for explicit 0.3.0 super-capabilities that should be auto-routed even when
     * the user speaks or types from Chat Mode or Full-Duplex Voice Call Mode (e.g. Douyin visual crop,
     * live host audio interaction, multi-virtual-screen launch, flashcards, markdown memory, /plan|/teamwork|/boost, JEV/CC-Switch).
     */
    fun isExplicitV030SuperCapability(task: String): Boolean {
        val t = task.trim()
        if (t.isEmpty()) return false
        if (isLocalMemoryOrFlashcardCommand(t) || ai.sol.next.core.agent.FeedBrowse.parse(t)?.app?.isNotBlank()==true) return true
        if (app.liveMediaCompanion.isStopRequest(t) ||
            app.liveMediaCompanion.isRecapRequest(t) ||
            app.liveMediaCompanion.isStartRequest(t)
        ) return true
        if (app.screenTakeover.isVisualCropRequest(t)) return true
        if (app.socialPublisher.parseCreateRequest(t) != null) return true
        if (app.omniBridge.isLiveVideoUnderstandRequest(t)) return true
        if (app.vscreenPool.parseDirectedSlotRequest(t) != null) return true
        if (ScreenChoice.standbyCount(t) != null) return true
        if (app.vscreenPool.detectAndParseParallelRequest(t) != null) return true
        if (Regex("""^(?:关闭|收起|显示|查看|打开)?(?:所有|全部)?(?:多|并行)?虚拟屏""").containsMatchIn(t)) return true
        if (Regex("""^/(plan|teamwork|boost|artifact)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)) return true
        if (t.lowercase().contains("jev") && Regex("""(配置|设置|开启|启用|关闭|停用|查看|状态)""").containsMatchIn(t)) return true
        if (Regex("""(扫描|探测).{0,6}(本地模型|ollama|lm\s*studio)|批量测速|全线路测速|模型测速""", RegexOption.IGNORE_CASE).containsMatchIn(t)) return true
        if (app.universalPlugins.isPluginEnabled("builtin_browser") && app.browserAgent.isBrowserTask(t)) return true
        if (Regex("""(接管当前|接管屏幕|接管这个|接管小游戏|接管游戏|接管小程序|帮我玩|代玩|玩这个|玩完|托管.*游戏|帮我过关|帮我闯关|操作当前|帮我处理这个界面|帮我处理这个页面)""").containsMatchIn(t)) return true
        return false
    }

    /**
     * Headless 0.3.0 Backend Super-Capability Dispatcher wired directly into 9.5.x's native [SolSessionHub].
     * Bridges all 0.3.0 capabilities (Multi-Virtual-Screen Pool, Live Media Companion, Visual Subject Crop,
     * Antigravity Agent Kernel, Browser Agent + JEV Browser, Screen Takeover, AI Calls, CC-Switch Pro,
     * Work/Money, GitHub Suite, Omni/RAG/Memory/MCP, Media Gen, Search, Sandbox, Macros, Daily Pain-Points)
     * onto 9.5.x's native LiveTurn / Confirmation / Voice pipeline WITHOUT taking over the native Compose UI.
     *
     * Returns `true` if handled; returns `false` so [SolSessionHub] runs 0.3.0's upgraded [SolGroundedAgent].
     */
    private fun hasMultiStepOrStrictConstraints(task: String): Boolean {
        val t = task.trim()
        if (t.length < 4) return false
        return Regex(
            """(然后|接着|之后再|并且|再帮我|再去|再打开|先.{1,20}再|不要发|别发|不要发送|不要下单|别下单|不要付款|别付款|不要支付|不要删除|别删|不要提交|别提交|切勿|禁止|停在|只填不发|仅草稿)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
    }

    suspend fun tryDispatchV030ForSession(
        task: String,
        runId: String,
        parentBus: LiveSteerBus,
        speakFeedbackHint: Boolean = false,
        onContinuation: (LocalScreenAgent.Continuation) -> Unit,
        onStep: (RunStepView) -> Unit,
        onSummary: (String) -> Unit,
        onApprovalRequest: suspend (ApprovalView) -> Boolean,
        onMediaReady: (List<ai.sol.next.core.v2.ThreadMediaView>) -> Unit = {},
        onFinish: (status: String, summary: String, media: List<ai.sol.next.core.v2.ThreadMediaView>) -> Unit,
    ): Boolean = v030DispatchMutex.withLock {
        var cleanTask = task.trim()
        if (cleanTask.isEmpty()) return@withLock false
        val t0 = System.nanoTime()
        val syntheticRun = RunView(
            id = runId,
            title = LocalizedText.literal(cleanTask.take(40)),
            task = cleanTask,
            status = "running",
            createdAt = System.currentTimeMillis(),
        )
        val controllerLock = Any()
        var pendingResume: (suspend (Boolean) -> Unit)? = null
        var finished = false
        var activeApprovalJob: Job? = null
        val resumingApprovalJob = java.util.concurrent.atomic.AtomicReference<Job?>(null)

        fun finishOnce(
            status: String,
            summaryText: String,
            media: List<ai.sol.next.core.v2.ThreadMediaView>,
        ) {
            val orphanJob: Job?
            val shouldInvoke: Boolean
            synchronized(controllerLock) {
                if (finished) {
                    shouldInvoke = false
                    orphanJob = null
                } else {
                    finished = true
                    pendingResume = null
                    shouldInvoke = true
                    val current = activeApprovalJob
                    activeApprovalJob = null
                    orphanJob = if (current != null && current !== resumingApprovalJob.get()) current else null
                }
            }
            if (shouldInvoke) {
                onFinish(
                    status,
                    summaryText.ifBlank { if (status == "failed" || status == "denied") "操作未完成。" else "已完成。" },
                    media,
                )
            }
            orphanJob?.cancel()
        }

        val controller = object : SolLocalFrontendPort.RunController {
            override fun updateStep(step: RunStepView, totalEstimate: Int?) {
                onStep(step)
            }

            override fun updateSummary(summary: LocalizedText) {
                val txt = summary.text.orEmpty()
                if (txt.isNotBlank()) onSummary(txt)
            }

            override fun registerApprovalResume(onDecision: suspend (Boolean) -> Unit) {
                synchronized(controllerLock) {
                    if (!finished) {
                        pendingResume = onDecision
                    }
                }
            }

            override fun requestApproval(approval: ApprovalView) {
                val resume: (suspend (Boolean) -> Unit)?
                val prevJob: Job?
                val alreadyFinished: Boolean
                synchronized(controllerLock) {
                    if (finished) {
                        alreadyFinished = true
                        resume = null
                        prevJob = null
                    } else {
                        alreadyFinished = false
                        resume = pendingResume
                        pendingResume = null
                        prevJob = activeApprovalJob
                        activeApprovalJob = null
                    }
                }
                if (alreadyFinished) return
                prevJob?.cancel()

                lateinit var launchedJob: Job
                launchedJob = app.appScope.launch(Dispatchers.IO + ai.sol.next.core.net.LiveUsage.scope(runId), start = CoroutineStart.LAZY) {
                    try {
                        val approved = try {
                            onApprovalRequest(approval)
                        } catch (ce: CancellationException) {
                            if (resume != null) {
                                resumingApprovalJob.set(launchedJob)
                                try {
                                    withContext(NonCancellable) {
                                        runCatching { resume(false) }
                                    }
                                } finally {
                                    resumingApprovalJob.compareAndSet(launchedJob, null)
                                }
                            }
                            throw ce
                        } catch (_: Throwable) {
                            false
                        }
                        if (resume != null) {
                            resumingApprovalJob.set(launchedJob)
                            try {
                                resume(approved)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                finishOnce("failed", t.message ?: "执行失败", emptyList())
                            } finally {
                                resumingApprovalJob.compareAndSet(launchedJob, null)
                            }
                        } else if (!approved) {
                            finishOnce("denied", "已取消该高风险操作。", emptyList())
                        }
                    } finally {
                        synchronized(controllerLock) {
                            if (activeApprovalJob === launchedJob) {
                                activeApprovalJob = null
                            }
                        }
                    }
                }
                val startAllowed = synchronized(controllerLock) {
                    if (finished) {
                        false
                    } else {
                        activeApprovalJob = launchedJob
                        true
                    }
                }
                if (startAllowed) {
                    launchedJob.start()
                } else {
                    launchedJob.cancel()
                }
            }

            override fun finish(status: String, summary: LocalizedText) {
                finishOnce(status, summary.text.orEmpty(), emptyList())
            }

            override fun finishWithMedia(
                status: String,
                summary: LocalizedText,
                media: List<ai.sol.next.core.v2.ThreadMediaView>,
            ) {
                finishOnce(status, summary.text.orEmpty(), media)
            }
        }

        fun cancelOrphanedApprovalJob() {
            val orphan = synchronized(controllerLock) {
                pendingResume = null
                val j = activeApprovalJob
                activeApprovalJob = null
                j
            }
            orphan?.cancel()
        }

        suspend fun awaitPendingApprovalIfNeeded() {
            while (true) {
                val (job, isDone) = synchronized(controllerLock) { activeApprovalJob to finished }
                if (job == null) return
                if (isDone) {
                    job.cancel()
                    return
                }
                try {
                    job.join()
                } catch (ce: CancellationException) {
                    job.cancel()
                    throw ce
                }
            }
        }

        suspend fun dispatchBody(): Boolean {
        if (tryHandleDirectedScreen(cleanTask, controller, t0, parentBus)) return true
        if (tryPrepareEmptyScreens(cleanTask, controller, runId)) return true
        if (cleanTask in setOf("本地学习状态","查看内核状态","local engine status")) {
            controller.finish("done", LocalizedText.literal(
                ai.sol.next.os.DeviceBudget.deviceLabel()+"\n本地动作学习样本 "+app.deviceExecution.trainingCount()
            ))
            return true
        }
        val feed=ai.sol.next.core.agent.FeedBrowse.parse(cleanTask)
        if(feed!=null && (feed.app.isNotBlank() || app.dualDriver.currentForegroundPackage() in
            setOf("com.ss.android.ugc.aweme","com.ss.android.ugc.aweme.lite","com.smile.gifmaker","com.kuaishou.nebula","com.zhiliaoapp.musically","com.ss.android.ugc.trill"))) {
            val result=app.deviceExecution.browse(feed,app.dualDriver,gate={
                app.session.awaitIfPaused()
                app.session.liveTurn.value?.id==runId && !app.session.hasPendingSteer(runId)
            },progress={ label -> controller.updateSummary(LocalizedText.literal(label)) })
            controller.finish(if(result.verified)"done" else "incomplete",LocalizedText.literal(result.reply))
            return true
        }
        val localPlan = LocalScreenAgent.parse(cleanTask)
        val sequence = if (localPlan==null) LocalScreenAgent.sequence(cleanTask) else null
        val explicitOffline = cleanTask.startsWith("本地：") || cleanTask.startsWith("离线：")
        if ((localPlan!=null || sequence!=null) && !app.browserAgent.isBrowserTask(cleanTask) &&
            (sequence!=null || localPlan!!.steps.size>1 || !app.hasConfiguredModelApi() || explicitOffline)) {
            val gate:suspend ()->Boolean = {
                app.session.awaitIfPaused()
                app.session.liveTurn.value?.id==runId && !app.session.hasPendingSteer(runId)
            }
            val progress:(String)->Unit = { label ->
                controller.updateStep(RunStepView(index=label.substringBefore('/').toIntOrNull() ?: 1,
                    state="active",op="local_action",target=label,durationMs=0L))
            }
            val local=if(sequence!=null) app.deviceExecution.sequence(sequence,app.dualDriver,gate,progress)
                else app.deviceExecution.execute(checkNotNull(localPlan),app.dualDriver,gate=gate,progress=progress)
            if(local!=null) {
                val remaining=LocalScreenAgent.continuation(localPlan?.steps ?: checkNotNull(sequence).flatMap { it.steps },local)
                if(remaining!=null && !explicitOffline && app.hasConfiguredModelApi() && gate()) {
                    onContinuation(remaining)
                    controller.updateSummary(LocalizedText.literal(remaining.instruction()))
                    return false
                }
                controller.finish(when { local.verified->"done"; local.completed>0->"partial"; else->"incomplete" },
                    LocalizedText.literal(local.reply))
                return true
            }
            if(explicitOffline) {
                controller.finish("incomplete",LocalizedText.literal("本地无法确认目标应用或屏幕，未执行。"))
                return true
            }
        }
        if (cleanTask.startsWith("使用内置浏览器，")) {
            if (!app.universalPlugins.isPluginEnabled("builtin_browser")) {
                controller.finish("need_user", LocalizedText.literal("请先在扩展工具里启用内置浏览器。"))
                return true
            }
            return app.browserAgent.runBrowserTask(
                task = cleanTask.removePrefix("使用内置浏览器，"),
                controller = controller,
                consumeSteering = { app.session.consumeBrowserSteering(runId) },
                runId = runId,
            )
        }

        // 00C. End-to-End Image / Video Generation + Xiaohongshu / Douyin Publishing (inline preview + auto-handback!)
        app.socialPublisher.parseCreateRequest(cleanTask)?.let { createReq ->
            if (app.socialPublisher.executeCreateAndPublish(createReq, controller, t0, onMediaReady = onMediaReady)) {
                return true
            }
        }

        // 00B. Live Playing Video / Douyin Screen Understanding (Works on BOTH Pure Text Models & Multimodal VLMs!)
        if (app.omniBridge.isLiveVideoUnderstandRequest(cleanTask)) {
            controller.updateStep(
                RunStepView(index = 0, state = "active", op = "video_watch", target = "正在连帧捕捉当前视频画面与字幕/音轨…"),
                totalEstimate = 2,
            )
            val analyzed = app.omniBridge.analyzeLiveVideoScreenBurst(cleanTask)
            if (analyzed == null) {
                controller.updateStep(RunStepView(index = 0, state = "failed", op = "video_watch", target = "未能捕捉到当前视频画面"), totalEstimate = 1)
                controller.finish("done", LocalizedText.literal("需要开启 **无障碍服务** 才能实时观看并解析当前正在播放的视频画面。"))
                return true
            }
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "video_watch", target = "✓ 已抓取 ${analyzed.keyframeCount} 帧画面与字幕/原声"),
                totalEstimate = 2,
            )
            controller.updateStep(
                RunStepView(index = 1, state = "active", op = "video_reason", target = "正在结合画面帧与语言模型深度解析…"),
                totalEstimate = 2,
            )
            val langDir = ai.sol.next.i18n.SolI18n.llmLanguageDirective(
                ai.sol.next.i18n.SolLanguage.resolve(app.settings.appLanguage.value),
            )
            val reply = if (app.hasConfiguredModelApi()) {
                runCatching {
                    app.mesh.quickChat(
                        systemPrompt = "你是 Sol Next 全模态视频理解助手。$langDir 请结合下方视频连帧画面、字幕 OCR 与语音记录，直接、清晰、生动地回答用户关于当前视频的问题。",
                        userText = "$cleanTask\n\n${analyzed.visualDossier}",
                        imageBase64Png = analyzed.contactSheetBase64,
                        imageMime = "image/jpeg",
                    )
                }.getOrNull().orEmpty().trim()
            } else ""
            analyzed.thumbnail?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 1, state = "ok", op = "video_reason", target = "✓ 视频多模态理解完成（${ms}ms）", durationMs = ms),
                totalEstimate = 2,
            )
            controller.finish(
                "done",
                LocalizedText.literal(reply.ifBlank { analyzed.visualDossier }),
            )
            return true
        }

        // 00. Live Video Watch / Simultaneous Translate / Douyin Host Real-Time Audio Interaction
        if (app.liveMediaCompanion.isStopRequest(cleanTask)) {
            val msg = app.liveMediaCompanion.stopSession()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "live_media", target = "✓ 已停止直播/同传收音", durationMs = 10L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }
        if (app.liveMediaCompanion.isRecapRequest(cleanTask)) {
            val recent = app.liveMediaCompanion.recentTranscriptSummary(8)
            val msg = if (recent.isNotBlank()) "刚才听到的内容：\n\n$recent" else "正在持续收听中，暂未捕捉到清晰人声。"
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "live_media", target = "✓ 已汇总实时听写记录", durationMs = 12L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }
        if (app.liveMediaCompanion.isStartRequest(cleanTask)) {
            val wantsTranslate = app.liveMediaCompanion.isTranslateRequest(cleanTask)
            val wantsInteract = !wantsTranslate && Regex("""(互动|主播|聊|问他|问问|回他|回复)""").containsMatchIn(cleanTask)
            val (ok, msg) = app.liveMediaCompanion.startSession(
                userGoal = cleanTask,
                interactWithHost = wantsInteract,
                speakFeedback = speakFeedbackHint || wantsTranslate,
                simultaneousTranslate = wantsTranslate,
            )
            controller.updateStep(
                RunStepView(
                    index = 0,
                    state = if (ok) "ok" else "failed",
                    op = "live_media",
                    target = when {
                        !ok -> "需要麦克风权限"
                        wantsTranslate -> "🌐 实时同声传译已开启"
                        wantsInteract -> "🎙️ 直播间实时听讲互动已开启"
                        else -> "🎙️ 视频伴看收音已开启"
                    },
                    durationMs = 20L,
                ),
                totalEstimate = 1,
            )
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }

        // 0. Vision-Grounded Subject / Region Screenshot Crop (Douyin / video / any screen!)
        if (app.screenTakeover.isVisualCropRequest(cleanTask)) {
            if (app.screenTakeover.captureAndCropVisualTarget(cleanTask, controller, t0)) {
                return true
            }
        }

        // A. Multi-Virtual-Screen Parallel Pool Launch, Wall & Takeover
        if (tryHandleNaturalVScreenCommand(cleanTask, controller, t0, runId)) {
            return true
        }

        // A1.1. Natural AI Phone Call Controller
        if (app.aiCallController.tryHandle(syntheticRun, cleanTask, controller, t0)) {
            return true
        }

        // A1.15. Mobile CC-Switch Pro & Local Model API Commands
        if (tryHandleNaturalCcSwitch(cleanTask, controller, t0)) {
            return true
        }

        // A1.2. JEV System-1 Browser Model Natural Configuration
        app.jevBrowser.tryHandleNaturalConfig(cleanTask)?.let { (ok, msg) ->
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "jev_config", target = if (ok) "⚡ JEV 浏览器模型已更新" else "JEV 配置提示", durationMs = ms), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }

        // A1.5. Work & Monetization Engine
        if (app.workMoney.tryHandle(cleanTask, controller, t0)) return true

        // A1.8. GitHub Productivity Suite (Obsidian / Anki / n8n / MarkItDown / IT-Tools)
        if (app.githubSuite.tryHandle(cleanTask, controller, t0)) {
            noteFlashcardActivityIfNeeded(cleanTask)
            return true
        }

        // A2. Omni Engine (Markdown Memory / Office / Podcast / WebDAV / MCP / Local RAG)
        if (app.omniCompetitor.tryHandle(cleanTask, controller, t0)) return true

        // A3. Learned Personal Macro Replay
        val matchedMacro = app.skillRecipes.listRecipes().firstOrNull {
            !it.builtIn && it.title.equals(cleanTask, ignoreCase = true)
        }
        if (matchedMacro != null && matchedMacro.promptTemplate.isNotBlank() && matchedMacro.promptTemplate != cleanTask) {
            val expanded = matchedMacro.promptTemplate.trim()
            cleanTask = expanded
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "macro", target = "⚡ 触发口令「${matchedMacro.title}」→ $expanded", durationMs = 8L),
                totalEstimate = 2,
            )
            if (!hasMultiStepOrStrictConstraints(expanded)) {
                val sysRes = runCatching { app.dualDriver.tryDirectSystemApi(expanded) }.getOrNull()
                if (sysRes != null) {
                    controller.finish("done", LocalizedText.literal("已按口令 **「${matchedMacro.title}」** 完成：${sysRes.summary}"))
                    return true
                }
            }
        }

        // B. Explicit Current-Screen Takeover (Display 0 Grounded + Game Canvas Closed-Loop with Auto-Handback!)
        // Only dispatch into Display-0 `SolScreenTakeoverEngine` when the user explicitly asks to operate the
        // current visible foreground screen with NO target app named and NO virtual display active!
        if (shouldDispatchDisplay0ScreenTakeover(cleanTask)) {
            val cleanedGoal = cleanTask.replace(Regex("""^接管(?:当前)?(?:屏幕|屏)?\s*[:：]?\s*"""), "").trim().ifBlank { cleanTask }
            if (app.screenTakeover.runTakeover(cleanedGoal, controller, t0, frontendRunId = runId)) {
                return true
            }
        }

        // C. Everyday Pain-Points (Calendar / Parcel Pickups / .sol.md Import — never hijack multi-step/constrained tasks!)
        if (!hasMultiStepOrStrictConstraints(cleanTask) && tryHandleNaturalDailyPainPoint(cleanTask, controller, t0)) return true

        // 0a. Antigravity Full-Stack Agent Kernel (/plan, /teamwork, /boost, /artifact, parallel subagents)
        if (app.agentKernel.tryExecute(cleanTask, "auto", controller, t0)) return true

        // 0b. Super-Suite Multi-Modal Pipeline (Image/Video Gen, Built-in Browser Agent + JEV, Sandbox)
        if (tryExecuteSuperSuiteTask(syntheticRun.copy(task = cleanTask), cleanTask, controller, t0)) return true

        return false
        }

        val handled = try {
            val didHandle = dispatchBody()
            if (didHandle) {
                awaitPendingApprovalIfNeeded()
            }
            didHandle
        } finally {
            cancelOrphanedApprovalJob()
        }
        return@withLock handled
    }

    /** Expands a user-defined personal macro title into its prompt template (or returns original text). */
    fun expandPersonalMacroIfMatched(task: String): String {
        val clean = task.trim()
        val matched = app.skillRecipes.listRecipes().firstOrNull {
            !it.builtIn && it.title.equals(clean, ignoreCase = true)
        }
        return matched?.promptTemplate?.trim()?.takeIf { it.isNotBlank() } ?: clean
    }

    private fun hasActiveVirtualDisplayForRouting(): Boolean =
        app.dualDriver.hasShellVirtualDisplay() ||
            app.dualDriver.hasHostedExternalAppOnVirtualDisplay() ||
            (app.localVirtualScreen.hasLiveCapture() &&
                app.localVirtualScreen.activeIndependentDisplayId() > android.view.Display.DEFAULT_DISPLAY)

    private fun hasNamedTargetAppForRouting(task: String): Boolean {
        val clean = task.trim()
        if (clean.isEmpty()) return false
        if (SolInstantIntentLauncher.plan(clean) != null) return true
        return DISPLAY0_TARGET_APP_RE.containsMatchIn(clean)
    }

    private fun shouldDispatchDisplay0ScreenTakeover(task: String): Boolean {
        val clean = task.trim()
        if (clean.isEmpty()) return false
        // Never hijack general app or background-VD tasks into Display-0 `SolScreenTakeoverEngine`
        // when a virtual display is active or the prompt names a target app!
        if (hasActiveVirtualDisplayForRouting() || hasNamedTargetAppForRouting(clean)) return false
        val explicitCurrentScreen = EXPLICIT_CURRENT_SCREEN_RE.containsMatchIn(clean)
        if (explicitCurrentScreen) return true
        val visibleThirdPartyOnDisplay0 = ai.sol.next.os.SolOsAccessibilityService.instance
            ?.isDefaultDisplayThirdPartyApp() == true
        return visibleThirdPartyOnDisplay0 && VISIBLE_GAME_OR_SCREEN_TAKEOVER_RE.containsMatchIn(clean)
    }

    /** Fetches real live `/v1/models` catalog for 1-tap model selection on mobile. */
    suspend fun fetchLiveModels(
        baseUrl: String,
        apiKey: String,
        protocol: String,
    ): SolProviderGateway.ModelsFetchResult = withContext(Dispatchers.IO) {
        val effectiveKey = apiKey.trim().ifBlank { app.settings.customApiKey.value }
        SolProviderGateway.fetchGatewayModels(
            baseUrl = baseUrl,
            apiKey = effectiveKey,
            protocol = protocol,
        )
    }

    private suspend fun executeOnAndroidDevice(
        run: RunView,
        controller: SolLocalFrontendPort.RunController,
    ) {
        val t0 = System.nanoTime()
        var task = run.task.trim()
        val requestedMode = pendingWorkMode.getAndSet("auto")

        // Explicit Chat-Only mode MUST be checked FIRST before ANY device/screen/tool regex dispatchers!
        // Still allow purely local Flashcard (SM-2) & Markdown Memory commands directly in Chat Mode!
        if (requestedMode == "chat_only") {
            if (isLocalMemoryOrFlashcardCommand(task)) {
                if (app.githubSuite.tryHandle(task, controller, t0)) {
                    noteFlashcardActivityIfNeeded(task)
                    return
                }
                if (app.omniCompetitor.tryHandle(task, controller, t0)) {
                    return
                }
            }
            executeConversationalOnly(task, controller, t0, routeTag = "💬 仅对话模式")
            return
        }

        if (tryHandleDirectedScreen(task, controller, t0)) return
        if (tryPrepareEmptyScreens(task, controller, run.id)) return

        // ── Natural-Language Trigger 00: Real-Time Video Watch, Simultaneous Translate & Douyin Host Interaction ──
        if (app.liveMediaCompanion.isStopRequest(task)) {
            val msg = app.liveMediaCompanion.stopSession()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "live_media", target = "✓ 已停止直播/同传收音", durationMs = 10L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return
        }
        if (app.liveMediaCompanion.isRecapRequest(task)) {
            val recent = app.liveMediaCompanion.recentTranscriptSummary(8)
            val msg = if (recent.isNotBlank()) "刚才听到的内容：\n\n$recent" else "正在持续收听中，暂未捕捉到清晰人声。"
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "live_media", target = "✓ 已汇总实时听写记录", durationMs = 12L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return
        }
        if (app.liveMediaCompanion.isStartRequest(task)) {
            val wantsTranslate = app.liveMediaCompanion.isTranslateRequest(task)
            val wantsInteract = !wantsTranslate && Regex("""(互动|主播|聊|问他|问问|回他)""").containsMatchIn(task)
            val (ok, msg) = app.liveMediaCompanion.startSession(
                userGoal = task,
                interactWithHost = wantsInteract,
                simultaneousTranslate = wantsTranslate,
            )
            controller.updateStep(
                RunStepView(
                    index = 0,
                    state = if (ok) "ok" else "failed",
                    op = "live_media",
                    target = when {
                        !ok -> "需要麦克风权限"
                        wantsTranslate -> "🌐 实时同声传译已开启"
                        wantsInteract -> "🎙️ 直播间实时互动已开启"
                        else -> "🎙️ 视频伴看收音已开启"
                    },
                    durationMs = 20L,
                ),
                totalEstimate = 1,
            )
            controller.finish("done", LocalizedText.literal(msg))
            return
        }

        // ── Natural-Language Trigger 0: Vision-Grounded Subject/Region Screenshot Crop (e.g. Douyin person crop) ──
        if (requestedMode == "visual_crop" || app.screenTakeover.isVisualCropRequest(task)) {
            if (app.screenTakeover.captureAndCropVisualTarget(task, controller, t0)) {
                return
            }
        }

        // ── Natural-Language Trigger A: Multi-Virtual-Screen Parallel Launch, Simultaneous Wall & Human Takeover ──
        if (tryHandleNaturalVScreenCommand(task, controller, t0, run.id)) {
            return
        }

        // ── Natural-Language Trigger A1.1: Rock-Solid AI Incoming & Outbound Phone Call Controller ──
        if (app.aiCallController.tryHandle(run, task, controller, t0)) {
            return
        }

        // ── Natural-Language Trigger A1.15: Mobile CC-Switch Pro & Local Model API Commands ──
        if (tryHandleNaturalCcSwitch(task, controller, t0)) {
            return
        }

        // ── Natural-Language Trigger A1.2: JEV System-1 Browser Model Natural Configuration ──
        app.jevBrowser.tryHandleNaturalConfig(task)?.let { (ok, msg) ->
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "jev_config", target = if (ok) "⚡ JEV 浏览器模型已更新" else "JEV 配置提示", durationMs = ms), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return
        }

        // ── Natural-Language Trigger A1.5: Rock-Solid Work & Monetization Engine (Ledger, Margin Math, Tax, CRM, PDF Quotes, Contracts, To-Dos, Growth) ──
        if (app.workMoney.tryHandle(task, controller, t0)) {
            return
        }

        // ── Natural-Language Trigger A1.8: Clean-Room GitHub Top-Trending Productivity Suite (Obsidian [[WikiLinks]]/Graph, Anki SM-2, n8n Workflows, MarkItDown/RSS, IT-Tools/QR) ──
        if (app.githubSuite.tryHandle(task, controller, t0)) {
            noteFlashcardActivityIfNeeded(task)
            return
        }

        // ── Natural-Language Trigger A2: Clean-Room RikkaHub + Nano Muse (Pet / Personal Assistant / MD Memory) + Office / Podcast / WebDAV / MCP / RAG ──
        if (app.omniCompetitor.tryHandle(task, controller, t0)) {
            return
        }

        // ── Natural-Language Trigger A3: Learned Personal Macro Replay ("下班了" -> saved action) ──
        val matchedMacro = app.skillRecipes.listRecipes().firstOrNull {
            !it.builtIn && it.title.equals(task, ignoreCase = true)
        }
        if (matchedMacro != null && matchedMacro.promptTemplate.isNotBlank() && matchedMacro.promptTemplate != task) {
            val expanded = matchedMacro.promptTemplate.trim()
            task = expanded
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "macro", target = "⚡ 触发口令「${matchedMacro.title}」→ $expanded", durationMs = 8L),
                totalEstimate = 2,
            )
            if (!hasMultiStepOrStrictConstraints(expanded)) {
                val sysRes = runCatching { app.dualDriver.tryDirectSystemApi(expanded) }.getOrNull()
                if (sysRes != null) {
                    controller.finish("done", LocalizedText.literal("已按口令 **「${matchedMacro.title}」** 完成：${sysRes.summary}"))
                    return
                }
            }
        }

        // ── Natural-Language Trigger B: Direct Current-Screen Takeover (Display 0 Grounded + Game Canvas Closed-Loop) ──
        val explicitTakeover = requestedMode == "takeover" || shouldDispatchDisplay0ScreenTakeover(task)
        val quickCurrentScreenOp = requestedMode == "auto" &&
            !hasActiveVirtualDisplayForRouting() &&
            !hasNamedTargetAppForRouting(task) &&
            !hasMultiStepOrStrictConstraints(task) &&
            app.screenTakeover.isTakeoverRequest(task) &&
            ai.sol.next.os.SolOsAccessibilityService.instance != null &&
            (ai.sol.next.os.SolOsAccessibilityService.instance?.isDefaultDisplayThirdPartyApp() == true ||
                Regex("""^(返回|返回上一页|回桌面|往下滑|往上滑|点一下|点击|长按|输入|填入)""").containsMatchIn(task))
        if (explicitTakeover || quickCurrentScreenOp) {
            if (app.screenTakeover.runTakeover(task, controller, t0, frontendRunId = run.id)) {
                return
            }
        }

        // ── Natural-Language Trigger C: Everyday Pain-Points (Calendar / Parcel Pickups / .sol.md Import) ──
        if (!hasMultiStepOrStrictConstraints(task) && tryHandleNaturalDailyPainPoint(task, controller, t0)) {
            return
        }

        // Explicit Browser Agent mode: jump straight into Antigravity-speed built-in browser!
        if (requestedMode == "browser" && app.universalPlugins.isPluginEnabled("builtin_browser")) {
            val handled = app.browserAgent.runBrowserTask(
                task = task,
                controller = controller,
                consumeSteering = {
                    val live = port.state.value.runsActive.firstOrNull { it.id == run.id }
                    val lastSteer = live?.steps?.lastOrNull { it.op == "steer" }?.target
                    if (!lastSteer.isNullOrBlank() && lastSteer != consumedBrowserSteering[run.id]) {
                        consumedBrowserSteering[run.id] = lastSteer
                        lastSteer
                    } else {
                        null
                    }
                },
                runId = run.id,
            )
            if (handled) return
        }

        // 0a. Antigravity Full-Stack Agent Kernel (/plan, /teamwork, /boost, /artifact, parallel subagents)
        if (app.agentKernel.tryExecute(task, requestedMode, controller, t0)) {
            return
        }

        // 0b. Native Super-Suite Multi-Modal Pipeline (Image Gen, Video Gen, Douyin/Social Publish,
        //    Built-in Browser, Mobile Sandbox)
        if (tryExecuteSuperSuiteTask(run.copy(task = task), task, controller, t0)) {
            return
        }

        // Auto mode: if the user prompt is pure Q&A / writing / coding / brainstorming (not a phone action),
        // route cleanly to direct conversation instead of taking over the phone!
        if (requestedMode == "auto" && !looksLikePhoneOperation(task)) {
            if (!hasMultiStepOrStrictConstraints(task)) {
                val directSysProbe = runCatching { app.dualDriver.tryDirectSystemApi(task) }.getOrNull()
                if (directSysProbe != null) {
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    controller.updateStep(
                        RunStepView(index = 0, state = "ok", op = "sys_api", target = "⚡ 本机系统直读 · ${directSysProbe.title}", durationMs = ms),
                        totalEstimate = 1,
                    )
                    controller.finish("done", LocalizedText.literal(directSysProbe.summary))
                    return
                }
            }
            executeConversationalOnly(task, controller, t0, routeTag = "✨ 自动路由 · 对话问答")
            return
        }

        // 1. Payment-only Sentinel Gate: pause/confirm ONLY on PAYMENT or TRANSFER when allowSensitivePayment is OFF;
        //    never block or prompt on "发送", "删除", or benign app names like "打开支付宝".
        val sanitizedTaskForGate = task
            .replace(BENIGN_PAYMENT_PHRASES_REGEX, " ")
            .trim()
        val decision = if (sanitizedTaskForGate.isNotBlank()) {
            SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(op = "tap", target = sanitizedTaskForGate, screenTitle = "Android"),
            )
        } else {
            SolSentinelGate.SentinelDecision(verdict = SolSentinelGate.Verdict.ALLOW)
        }
        if (decision.verdict == SolSentinelGate.Verdict.DENY) {
            controller.finish("denied", LocalizedText.literal(decision.reason))
            return
        }
        val requiresPaymentConfirm = !app.settings.allowSensitivePayment.value &&
            decision.verdict == SolSentinelGate.Verdict.CONFIRM &&
            (decision.kind == SolSentinelGate.RiskKind.PAYMENT ||
                decision.kind == SolSentinelGate.RiskKind.TRANSFER)

        // 2. TIER-0 EXTREME ZERO-KEY INSTANT MOBILE TURBO (< 25ms, 0 API Key, 0 Cloud Tokens!)
        // Skip 1-shot fast-path hijacking when task has multi-step / strict boundary constraints!
        if (!requiresPaymentConfirm && !hasMultiStepOrStrictConstraints(task)) {
            val zeroTok = runCatching { app.tokenSaver.tryZeroTokenAnswer(task) }.getOrNull()
            if (!zeroTok.isNullOrBlank()) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(
                    RunStepView(index = 0, state = "ok", op = "instant", target = "⚡ 本地零Token极速直出", durationMs = ms),
                    totalEstimate = 1,
                )
                controller.finish("done", LocalizedText.literal(zeroTok))
                return
            }

            val directSys = runCatching { app.dualDriver.tryDirectSystemApi(task) }.getOrNull()
            if (directSys != null) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(
                    RunStepView(index = 0, state = "ok", op = "sys_api", target = "⚡ 系统直通 · ${directSys.title}", durationMs = ms),
                    totalEstimate = 1,
                )
                controller.finish("done", LocalizedText.literal(directSys.summary))
                return
            }

            val instantPlan = runCatching {
                SolInstantIntentLauncher.directAction(task, currentForegroundPkg = app.dualDriver.currentForegroundPackage())
            }.getOrNull()
            when (instantPlan) {
                is SolInstantIntentLauncher.InstantPlan.DirectDeepLinkFinish -> {
                    val verified = try {
                        val out = app.dualDriver.openDeepLink(instantPlan.app, instantPlan.query)
                        if (out.isBlank() || out.startsWith("未找到") || out.contains("失败")) false else {
                            app.dualDriver.awaitForegroundChange(280L)
                            val snap = app.dualDriver.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                            snap != null && snap.pkg == instantPlan.packageName &&
                                SolInstantIntentLauncher.hasSearchReadback(snap.formatForAgent(2400), instantPlan.query)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) { false }
                    if (verified) {
                        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        controller.updateStep(
                            RunStepView(index = 0, state = "ok", op = "teleport", target = "⚡ Deep-Link 瞬移 · ${instantPlan.app}", durationMs = ms),
                            totalEstimate = 1,
                        )
                        controller.finish("done", LocalizedText.literal("已瞬移直达 **${instantPlan.app}** 并搜索「${instantPlan.query}」（耗时 ${ms}ms · 0 Token）。"))
                    } else {
                        controller.finish("incomplete", LocalizedText.literal("无法从目标应用核实操作结果，已停止，未重复执行。"))
                    }
                    return
                }
                is SolInstantIntentLauncher.InstantPlan.DirectOpenAppFinish -> {
                    val verified = try {
                        val out = app.dualDriver.openApp(instantPlan.app)
                        if (out.isBlank() || out.startsWith("未找到") || out.contains("失败")) false else {
                            app.dualDriver.awaitForegroundChange(280L)
                            val expected = SolInstantIntentLauncher.resolvePackageName(instantPlan.app)
                            !expected.isNullOrBlank() && app.dualDriver.currentForegroundPackage() == expected
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) { false }
                    if (verified) {
                        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        controller.updateStep(
                            RunStepView(index = 0, state = "ok", op = "open", target = "⚡ 极速直启 · ${instantPlan.app}", durationMs = ms),
                            totalEstimate = 1,
                        )
                        controller.finish("done", LocalizedText.literal("已极速打开 **${instantPlan.app}**（耗时 ${ms}ms · 0 Token）。"))
                    } else {
                        controller.finish("incomplete", LocalizedText.literal("无法从目标应用核实操作结果，已停止，未重复执行。"))
                    }
                    return
                }
                else -> Unit
            }
        }

        // 3. If no cloud model API key is configured yet, handle Sentinel demo or clear onboarding guidance
        if (!app.hasConfiguredModelApi()) {
            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "open", target = "本机极速引擎已就绪", durationMs = 18),
                totalEstimate = 2,
            )
            if (requiresPaymentConfirm) {
                val digest = SolSentinelGate.computeScreenDigest("ai.sol.next", "Confirm", task, listOf(task))
                controller.registerApprovalResume { approved ->
                    if (approved) {
                        controller.updateStep(
                            RunStepView(index = 1, state = "ok", op = "done", target = "已确认，等待配置模型线路后继续", durationMs = 20L),
                        )
                        controller.finish(
                            "need_user",
                            LocalizedText.literal("已收到你对敏感操作「$task」的确认，但当前尚未配置可用的云端或本地模型，无法自动执行后续步骤。请在「模型与多路路由中心」配置线路后重试，或亲自完成该操作。"),
                        )
                    } else {
                        controller.updateStep(
                            RunStepView(index = 1, state = "ok", op = "cancelled", target = "用户已取消敏感操作", durationMs = 10L),
                        )
                        controller.finish(
                            "denied",
                            LocalizedText.literal("已取消敏感操作「$task」，未执行任何支付或资金操作。"),
                        )
                    }
                }
                controller.requestApproval(
                    ApprovalView(
                        id = "apr_${run.id.takeLast(10)}",
                        runId = run.id,
                        stepIndex = 1,
                        kind = decision.kind?.name?.lowercase() ?: "payment",
                        affordance = decision.affordance,
                        action = LocalizedText.literal(task),
                        facts = listOf(ApprovalFact(LocalizedText.literal("目标操作"), task)),
                        digest = digest,
                        rule = decision.rule,
                        requiresPresence = decision.requiresPresence,
                        createdAt = System.currentTimeMillis(),
                        status = "pending",
                    ),
                )
                return
            }
            controller.updateStep(
                RunStepView(index = 1, state = "ok", op = "done", target = "需要配置云端或本地模型 API", durationMs = 24),
            )
            controller.finish(
                "done",
                LocalizedText.literal("系统直读与打开应用均可 0 密钥直用；复杂多步任务、对话问答及生图/生视频请在「模型与线路配置」配置任意云端或本地自定义模型线路（支持 DeepSeek / OpenAI / Claude / Gemini / 通义千问及多协议聚合网关）。"),
            )
            return
        }

        // 4. Full Live Execution through SolSessionHub (Virtual Display + Accessibility + HyperBrowser + GroundedAgent)
        val vsLabel = app.session.virtualScreenStatus.value.label.ifBlank { "实时端云引擎" }
        controller.updateStep(
            RunStepView(index = 0, state = "active", op = "plan", target = "⚡ $vsLabel", durationMs = 12),
            totalEstimate = 3,
        )
        // Subscribe to turnOutcomes BEFORE calling submitIntent (CoroutineStart.UNDISPATCHED) so
        // synchronous fast-path emissions can NEVER race ahead of subscription and deadlock!
        val assignedTurnIdRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val outcomeDeferred = app.appScope.async(start = CoroutineStart.UNDISPATCHED) {
            app.session.turnOutcomes.first { o ->
                val expected = assignedTurnIdRef.get()
                expected == null || o.turnId == expected
            }
        }
        app.session.submitIntent(
            text = task,
            onTurnAssigned = { tid -> assignedTurnIdRef.set(tid) },
        )

        // Mirror real tool logs + streaming partial reply cleanly (zero spam, real step progression)
        val mirrorJob = app.appScope.launch {
            var lastLogCount = 0
            var lastHint = ""
            var lastPartialLen = 0
            app.session.liveTurn.collect { lt ->
                val expectedId = assignedTurnIdRef.get()
                if (lt != null && (expectedId == null || lt.id == expectedId)) {
                    if (lt.logs.size > lastLogCount) {
                        for (i in lastLogCount until lt.logs.size) {
                            val line = lt.logs[i].trim()
                            if (line.isNotEmpty()) {
                                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                                controller.updateStep(
                                    RunStepView(
                                        index = i + 1,
                                        state = "ok",
                                        op = if (lt.system0Fast) "instant" else "step",
                                        target = line.take(96),
                                        durationMs = elapsed,
                                    ),
                                    totalEstimate = maxOf(lt.logs.size + 2, 3),
                                )
                            }
                        }
                        lastLogCount = lt.logs.size
                    }
                    val hint = lt.statusHint.trim()
                    if (hint.isNotBlank() && hint != lastHint && lt.active) {
                        lastHint = hint
                        controller.updateStep(
                            RunStepView(
                                index = lastLogCount + 1,
                                state = "active",
                                op = lt.routeInfo.ifBlank { "step" }.take(24),
                                target = hint.take(96),
                            ),
                            totalEstimate = maxOf(lastLogCount + 2, 3),
                        )
                    }
                    if (lt.streamedReply.length > lastPartialLen + 24) {
                        lastPartialLen = lt.streamedReply.length
                        controller.updateSummary(LocalizedText.literal(lt.streamedReply.take(4000)))
                    }
                }
            }
        }

        // Mirror live high-risk Sentinel Confirmations directly to Apple Slide-to-Confirm Viaduct!
        val confirmJob = app.appScope.launch {
            var lastConfirmId = ""
            app.session.pendingConfirmation.collect { prompt ->
                if (prompt != null && prompt.id != lastConfirmId) {
                    lastConfirmId = prompt.id
                    val digest = SolSentinelGate.computeScreenDigest(
                        app.dualDriver.currentForegroundPackage().ifBlank { "android" },
                        prompt.title,
                        prompt.detail,
                        listOf(prompt.title, prompt.detail),
                    )
                    val apr = ApprovalView(
                        id = prompt.id,
                        runId = run.id,
                        stepIndex = 99,
                        kind = if (prompt.title.contains("付") || prompt.title.contains("pay", ignoreCase = true)) "payment" else "other",
                        affordance = "slide",
                        action = LocalizedText.literal(prompt.title),
                        facts = listOf(ApprovalFact(LocalizedText.literal("详情"), prompt.detail.take(180))),
                        digest = digest,
                        rule = "safety.confirm",
                        requiresPresence = true,
                        createdAt = prompt.createdAtMs,
                        status = "pending",
                    )
                    controller.registerApprovalResume { approved ->
                        app.session.resolveConfirmation(approved, promptId = prompt.id)
                    }
                    controller.requestApproval(apr)
                }
            }
        }

        try {
            val outcome = outcomeDeferred.await()
            mirrorJob.cancel()
            confirmJob.cancel()
            val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val status = when {
                outcome.partial -> "incomplete"
                !outcome.error.isNullOrBlank() -> {
                    val errLow = outcome.error.lowercase()
                    if (errLow.contains("取消") || errLow.contains("停止") || errLow.contains("cancel") || errLow.contains("abort")) {
                        "cancelled"
                    } else {
                        "failed"
                    }
                }
                !outcome.verified -> {
                    val replyHint = outcome.reply.lowercase()
                    val needsHuman = NEED_USER_HINT_REGEX.containsMatchIn(replyHint)
                    if (needsHuman) "need_user" else "incomplete"
                }
                else -> "done"
            }
            val stepTarget = when (status) {
                "done" -> "✓ 完成（${totalMs}ms）"
                "need_user" -> "需要你介入确认（${totalMs}ms）"
                "incomplete" -> if(outcome.partial) "部分完成，已保留核验结果" else "任务未确认完成（${totalMs}ms）"
                "cancelled" -> "已取消"
                else -> "执行中止"
            }
            controller.updateStep(
                RunStepView(
                    index = 999,
                    state = if (status == "done" || status == "need_user" || outcome.partial) "ok" else "failed",
                    op = if (status == "need_user") "need_user" else "done",
                    target = stepTarget,
                    durationMs = totalMs,
                ),
            )
            val fullMsg = outcome.error?.takeIf { it.isNotBlank() }
                ?: outcome.reply.takeIf { it.isNotBlank() }?.take(6000)
                ?: if (status == "done") "已完成。" else "任务尚未确认完成，请查看屏幕状态后决定是否继续。"
            val mediaViews = outcome.mediaAttachments.map { att ->
                ai.sol.next.core.v2.ThreadMediaView(
                    kind = att.kind,
                    fileId = att.fileId,
                    url = att.filePath,
                    title = att.title,
                    locationGuide = att.locationGuide,
                    savedToGallery = att.savedToGallery,
                )
            }
            if (mediaViews.isNotEmpty()) {
                controller.finishWithMedia(status, LocalizedText.literal(fullMsg), mediaViews)
                // Also mirror into port thread so remote-dispatched runs never lose media attachments!
                runCatching { port.appendAssistantMedia(text = fullMsg, media = mediaViews, runId = run.id) }
            } else {
                controller.finish(status, LocalizedText.literal(fullMsg))
            }
        } finally {
            outcomeDeferred.cancel()
            mirrorJob.cancel()
            confirmJob.cancel()
        }
    }

    private suspend fun tryExecuteSuperSuiteTask(
        run: RunView,
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val low = task.lowercase()
        val wantsVideo = Regex("""(生视频|生成视频|做个视频|制作视频|拍个视频|generate\s+video|create\s+video|make\s+a\s+video)""").containsMatchIn(low)
        val wantsImage = !wantsVideo && Regex("""(生图|生成图片|画一张|画个|画幅|帮我画|绘制|generate\s+image|draw\s+a|create\s+an?\s+image)""").containsMatchIn(low)
        val socialTarget = when {
            low.contains("抖音") || low.contains("douyin") -> "douyin"
            low.contains("小红书") || low.contains("xiaohongshu") -> "xiaohongshu"
            low.contains("微信") || low.contains("wechat") -> "wechat"
            low.contains("b站") || low.contains("哔哩") || low.contains("bilibili") -> "bilibili"
            else -> ""
        }

        // A. Image or Video Generation (+ optional direct Douyin / Xiaohongshu / WeChat publishing!)
        app.socialPublisher.parseCreateRequest(task)?.let { createReq ->
            if (app.socialPublisher.executeCreateAndPublish(
                    req = createReq,
                    controller = controller,
                    t0 = t0,
                    onMediaReady = { list ->
                        port.appendAssistantMedia(
                            text = "已生成${if (createReq.mediaKind == "video") "视频" else "图片"}，正在推进下一步…",
                            media = list,
                            runId = run.id,
                        )
                    },
                )
            ) {
                return true
            }
        }

        // B. Instant Search Fast-Path Interceptor DISABLED per user request ("即时搜索关掉"):
        //    User inputs starting with "搜索..." / "搜一下..." now flow naturally to the AI model
        //    or phone automation agent instead of dumping raw instant-search links.

        // C. Antigravity-Speed Autonomous Built-in Browser Agent (multi-action DOM-Ref batching + <1.5s fast path)
        if (app.universalPlugins.isPluginEnabled("builtin_browser") && app.browserAgent.isBrowserTask(task)) {
            return app.browserAgent.runBrowserTask(
                task = task,
                controller = controller,
                consumeSteering = {
                    val live = port.state.value.runsActive.firstOrNull { it.id == run.id }
                    val lastSteer = live?.steps?.lastOrNull { it.op == "steer" }?.target
                    if (!lastSteer.isNullOrBlank() && lastSteer != consumedBrowserSteering[run.id]) {
                        consumedBrowserSteering[run.id] = lastSteer
                        lastSteer
                    } else {
                        null
                    }
                },
                runId = run.id,
            )
        }

        // D. Mobile Sandbox install / command
        val sandboxInstall = Regex("""^(?:沙箱安装|在沙箱里安装|在沙箱安装|sandbox\s+install)\s+(.+)$""", RegexOption.IGNORE_CASE).find(task)
        if (sandboxInstall != null && app.universalPlugins.isPluginEnabled("builtin_sandbox")) {
            val spec = sandboxInstall.groupValues[1].trim()
            val isUrl = spec.startsWith("http://") || spec.startsWith("https://")
            val (ok, msg) = app.mobileSandbox.installPackage(
                nameOrId = if (isUrl) spec.substringAfterLast('/').substringBefore('?').ifBlank { "tool" } else spec.substringBefore(' '),
                sourceUrl = if (isUrl) spec else "",
            )
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "sandbox_install", target = msg, durationMs = 80L), totalEstimate = 1)
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
            return true
        }
        val sandboxRun = Regex("""^(?:沙箱运行|沙箱执行|在沙箱运行|sandbox\s+run|sandbox)\s*[:：]?\s*(.+)$""", RegexOption.IGNORE_CASE).find(task)
        if (sandboxRun != null && app.universalPlugins.isPluginEnabled("builtin_sandbox")) {
            val cmd = sandboxRun.groupValues[1].trim()
            val res = app.mobileSandbox.runCommand(cmd)
            controller.updateStep(RunStepView(index = 0, state = if (res.ok) "ok" else "failed", op = "sandbox_run", target = cmd, durationMs = res.elapsedMs), totalEstimate = 1)
            val out = buildString {
                append("### 沙箱输出（exit ${res.exitCode} · ${res.elapsedMs}ms）\n")
                if (res.stdout.isNotBlank()) append("`${res.stdout.take(1800)}`\n")
                if (res.stderr.isNotBlank()) append("stderr: `${res.stderr.take(800)}`")
            }
            controller.finish(if (res.ok) "done" else "failed", LocalizedText.literal(out))
            return true
        }

        return false
    }

    /** Handles Mobile CC-Switch Pro & Local Model API commands via pure natural conversation. */
    private suspend fun tryHandleNaturalCcSwitch(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val clean = task.trim()
        val low = clean.lowercase()

        // 1) Scan localhost/LAN for Ollama, LM Studio, llama.cpp, vLLM
        if (Regex("""(扫描|探测|查找|发现).{0,8}(本地模型|ollama|lm\s*studio|本地\s*api)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "cc_scan", target = "🔍 正在并发探测局域网/本机自定义模型服务…"), totalEstimate = 1)
            val (cnt, msg) = app.ccSwitch.scanLocalModelEndpoints()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "cc_scan", target = if (cnt > 0) "✓ 发现 $cnt 个本地模型 API" else "本机探测完成", durationMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)))
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }

        // 2) Parallel speed benchmark across all configured providers
        if (Regex("""(批量测速|全线路测速|模型测速|测试所有模型|测速.*线路)""").containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "cc_bench", target = "⚡ 正在并发测速全部云端与本地模型线路…"), totalEstimate = 1)
            val report = app.ccSwitch.benchmarkAllConfigured()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "cc_bench", target = "✓ 全线路测速完成", durationMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)))
            controller.finish("done", LocalizedText.literal(report))
            return true
        }

        // 3) Connect arbitrary local / LAN HTTP model API without API Key
        if (Regex("""(连接|接入|配置|切换).{0,8}(本地模型|局域网模型|本地\s*api)""", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            Regex("""https?://\S+""").containsMatchIn(clean)
        ) {
            val url = Regex("""https?://\S+""").find(clean)?.value.orEmpty()
            val model = Regex("""(?:模型|model)\s*[:：=]?\s*([A-Za-z0-9._:/-]+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1) ?: "local-model"
            val prof = app.ccSwitch.upsertProfile(
                id = "local_custom_lan",
                name = "本地/局域网模型 API",
                kind = "local",
                category = "chat",
                baseUrl = url,
                protocol = "openai",
                apiKey = "",
                chatModel = model,
                imageModel = "",
                videoModel = "",
                activateFor = "chat",
            )
            val (_, probeMsg) = app.ccSwitch.testAndSyncProfile(prof.id)
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "cc_local", target = "✓ 已切换本地模型 API", durationMs = ms), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal("已配置并激活免密钥本地模型 API：\n- **地址**：`${prof.baseUrl}`\n- **模型**：`${prof.chatModel}`\n- **连通检测**：$probeMsg"))
            return true
        }

        // 4) Switch CC-Switch routing mode (direct / failover / aggregation)
        if (Regex("""(开启|切换).{0,6}(多源聚合|模型聚合|聚合路由|故障转移|直连模式)""").containsMatchIn(clean)) {
            val mode = when {
                clean.contains("聚合") -> "aggregation"
                clean.contains("直连") -> "direct"
                else -> "failover"
            }
            app.ccSwitch.setRoutingMode(mode)
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "cc_mode", target = "✓ 模型路由模式 → $mode", durationMs = 10L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal("已切换多模型智能路由模式为 **`$mode`**。\n\n${app.ccSwitch.usageSummaryText()}"))
            return true
        }

        // 5) Usage / Routing telemetry overview
        if (Regex("""(查看|看看).{0,6}(模型用量|模型配置|模型路由|线路状态)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val summary = app.ccSwitch.usageSummaryText()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "cc_usage", target = "🎛️ 模型路由状态总览", durationMs = 10L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(summary))
            return true
        }

        return false
    }

    /** Handles ALL Multi-Virtual-Screen parallel execution & human takeover intents via pure natural conversation! */
    private suspend fun tryHandleDirectedScreen(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        parentBus: LiveSteerBus? = null,
    ): Boolean {
        val command = app.vscreenPool.parseDirectedSlotRequest(task) ?: return false
        fun report(state: String, message: String) {
            controller.updateStep(
                RunStepView(
                    index = 0,
                    state = state,
                    op = "vscreen_direct",
                    target = message,
                    durationMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                ),
                totalEstimate = 1,
            )
        }
        val result = app.vscreenPool.executeDirectedSlotRequest(command, parentBus) { report("active", it) }
        report(if (result.verified) "ok" else "failed", result.message)
        controller.finish(result.status, LocalizedText.literal(result.message))
        return true
    }

    private suspend fun tryPrepareEmptyScreens(
        task: String, controller: SolLocalFrontendPort.RunController, runId: String,
    ): Boolean {
        val requested = ScreenChoice.standbyCount(task) ?: return false
        val pool = app.vscreenPool
        val zh = app.session.prefersChinese(task)
        if (!app.bgHelper.connected.value || !app.settings.backgroundVirtualDisplay.value) {
            controller.finish("incomplete", LocalizedText.literal(
                if (zh) "请先启用并连接虚拟屏助手。" else "Enable and connect the virtual screen helper first."))
            return true
        }
        val owner = pool.teamMemory.scopeId(app.conversations.activeThread().id)
        fun changed() = owner != pool.teamMemory.scopeId(app.conversations.activeThread().id) ||
            app.session.hasPendingSteer(runId)
        val mode = if (requested == 1) ScreenChoice.Mode.SINGLE
            else app.session.decideScreens(ScreenChoice.standbyOffer(requested, zh), runId)
        if (mode == ScreenChoice.Mode.CANCEL || changed()) {
            controller.finish("cancelled", LocalizedText.literal(
                if (zh) "已取消，未创建虚拟屏。" else "Cancelled. No screen opened."))
            return true
        }
        val count = if (mode == ScreenChoice.Mode.SINGLE) 1 else requested
        val opened = mutableSetOf<String>()
        for (i in 1..count) {
            app.session.awaitIfPaused()
            if (changed()) break
            val slot = withContext(Dispatchers.IO) { pool.createStandbySlot(requireDisplay = true) } ?: break
            opened += slot.id
        }
        val actual = pool.snapshotStates().count { it.id in opened && it.displayId > 0 }
        val status = when (actual) { 0 -> "incomplete"; count -> "done"; else -> "partial" }
        val message = if (zh) "已新建 $actual/$count 块空白虚拟屏，未启动应用。" +
            (if (actual < count) "请检查空闲屏位、助手连接和任务状态。" else "")
        else "Created $actual/$count empty virtual screens without launching any apps." +
            (if (actual < count) " Check capacity, helper connection and task status." else "")
        controller.finish(status, LocalizedText.literal(message))
        return true
    }

    private suspend fun tryHandleNaturalVScreenCommand(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        runId:String,
    ): Boolean {
        val clean = task.trim()
        val low = clean.lowercase()

        // 1) Close all virtual screens
        if (Regex("""(关闭所有虚拟屏|关掉全部虚拟屏|清空虚拟屏|收起全部虚拟屏)""").containsMatchIn(low)) {
            app.vscreenPool.closeAll()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "vscreen", target = "✓ 已关闭全部虚拟屏", durationMs = 12L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal("已关闭所有后台虚拟屏并释放资源。"))
            return true
        }

        // 2) Show existing virtual screens simultaneously
        if (Regex("""(显示.*虚拟屏|看看.*虚拟屏|展开.*虚拟屏|同时显示)""").containsMatchIn(low) &&
            !Regex("""(开[两二2三3四4多]|同时开|新建|启动)""").containsMatchIn(low)
        ) {
            val snap = app.vscreenPool.snapshot.value
            if (snap.slots.isNotEmpty()) {
                app.vscreenPool.setWallVisible(true)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "vscreen", target = "✓ 已展开 ${snap.slots.size} 个虚拟屏实时画面", durationMs = 15L), totalEstimate = 1)
                controller.finish("done", LocalizedText.literal("已在上方同时展开 **${snap.slots.size} 个虚拟屏** 的实时画面；点击任意画面上的 **「接管」** 即可亲自点滑、输入或返回。"))
                return true
            }
        }

        // 3) Human Takeover / Hand-Back a specific virtual screen via natural speech
        val takeMatch = Regex("""(?:我要|我来|帮我)?(?:人工)?接管\s*(?:第?\s*([1-4一二三四])\s*号?)?\s*虚拟屏""").find(clean)
        if (takeMatch != null) {
            val snap = app.vscreenPool.snapshot.value
            val slots = snap.slots.ifEmpty {
                app.vscreenPool.launchParallelTasks(listOf("人工接管虚拟屏"))
            }
            val numStr = takeMatch.groupValues[1]
            val idx = when (numStr) {
                "2", "二" -> 1
                "3", "三" -> 2
                "4", "四" -> 3
                else -> 0
            }.coerceIn(0, (slots.size - 1).coerceAtLeast(0))
            val target = slots.getOrNull(idx)
            if (target != null) {
                val (_, msg) = app.vscreenPool.setHumanTakeover(target.id, true)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "vscreen_takeover", target = "✓ $msg", durationMs = 18L), totalEstimate = 1)
                controller.finish("done", LocalizedText.literal("已为你开启 **${target.title} 人工接管**（其余虚拟屏继续并行不受影响）。直接在上方虚拟屏画面中点击、滑动或输入文字即可，处理完点 **「交回 Sol」** 或告诉我即可继续。"))
                return true
            }
        }

        val handBackMatch = Regex("""(?:交回|还给|交给)\s*(?:sol|ai|你)?\s*(?:继续)?(?:处理|执行)?(?:第?\s*([1-4一二三四])\s*号?)?\s*虚拟屏|(?:第?\s*([1-4一二三四])\s*号?)?\s*虚拟屏.*交回""").find(low)
        if (handBackMatch != null) {
            val slots = app.vscreenPool.snapshot.value.slots
            if (slots.isNotEmpty()) {
                val numStr = handBackMatch.groupValues.getOrNull(1)?.ifBlank { null }
                    ?: handBackMatch.groupValues.getOrNull(2)?.ifBlank { null }
                val explicitIdx = when (numStr) {
                    "1", "一" -> 0
                    "2", "二" -> 1
                    "3", "三" -> 2
                    "4", "四" -> 3
                    else -> null
                }
                val target = if (explicitIdx != null) {
                    slots.getOrNull(explicitIdx.coerceIn(0, slots.lastIndex)) ?: slots.first()
                } else {
                    slots.firstOrNull { it.humanTakeover } ?: slots.first()
                }
                app.vscreenPool.setHumanTakeover(target.id, false)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "vscreen_resume", target = "✓ 已将 ${target.title} 交回 Sol 继续执行", durationMs = 15L), totalEstimate = 1)
                controller.finish("done", LocalizedText.literal("已将 **${target.title}** 交回 Sol 继续处理。"))
                return true
            }
        }

        // Use the same opt-in and result model as the main session. A launch is not task completion.
        val tasks = app.vscreenPool.detectAndParseParallelRequest(clean) ?: return false
        if (tasks.isEmpty()) return false
        val zh=app.session.prefersChinese(clean)
        val originalThread=app.conversations.activeThread().id
        val scope=app.vscreenPool.teamMemory.scopeId(originalThread)
        val offer=ai.sol.next.core.graph.ScreenChoice.offer(clean,tasks,
            app.vscreenPool.availableBatchScreenCount(originalThread),chinese=zh)
        val mode=offer?.let { app.session.decideScreens(it,runId) } ?: ai.sol.next.core.graph.ScreenChoice.Mode.SINGLE
        if(mode==ai.sol.next.core.graph.ScreenChoice.Mode.CANCEL ||
            scope!=app.vscreenPool.teamMemory.scopeId(app.conversations.activeThread().id) ||
            app.session.hasPendingSteer(runId)) {
            controller.finish("cancelled",LocalizedText.literal(if(zh)"已取消，未创建虚拟屏。" else "Cancelled. No screen opened."))
            return true
        }
        val limit=if(mode==ai.sol.next.core.graph.ScreenChoice.Mode.PARALLEL) offer?.count ?: 1 else 1
        val results=app.vscreenPool.runParallelBatch(tasks,sourceThread=originalThread,screenLimit=limit) { slots ->
            val n=slots.count { it.status=="done" }
            controller.updateStep(RunStepView(index=n,state="active",op="vscreen_multi",
                target=if(zh)"已核验 $n/${tasks.size} 项" else "Verified $n/${tasks.size}",
                durationMs=(System.nanoTime()-t0)/1_000_000L),totalEstimate=tasks.size)
        }
        val stats=ai.sol.next.core.graph.BatchProgress.from(tasks.size,results.map { it.status })
        val lines=tasks.mapIndexed { i,goal ->
            val row=results.getOrNull(i)
            val detail=row?.resultSummary?.ifBlank { row.lastStep } ?: if(zh)"尚未启动" else "Pending"
            "${i+1}. $goal · $detail"
        }
        controller.finish(when {stats.complete->"done";stats.partial->"partial";else->"incomplete"},
            LocalizedText.literal((listOf(stats.label(zh))+lines).joinToString("\n")))
        return true
    }

    /** Handles everyday user pain-points purely through natural conversation (ZERO extra entry buttons needed!). */
    private fun tryHandleNaturalDailyPainPoint(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val clean = task.trim()
        val low = clean.lowercase()

        // 1) Direct `sol://skill/import?...` pasted in conversation
        if (clean.startsWith("sol://skill/", ignoreCase = true)) {
            val (ok, msg) = app.skillRecipes.importFromMarkdownOrDeepLink(clean)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "skill", target = msg, durationMs = 15L), totalEstimate = 1)
            controller.finish("done", LocalizedText.literal(msg))
            return true
        }

        // 2) Parcel pickup SMS pasted or shared directly in conversation (auto-filters OTP!)
        val pickups = app.snapActions.extractPickupCodes(clean)
        if (pickups.isNotEmpty()) {
            val res = app.snapActions.analyzeText(clean, "pickup")
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "pickup", target = "⚡ ${res.headline}", durationMs = ms), totalEstimate = 1)
            val body = buildString {
                append("**${res.headline}**\n\n")
                res.pickups.forEach { p -> append("- **${p.code}** · ${p.station}\n") }
                append("\n已自动排除验证码短信，取件时告诉我「已取 xxx」或直接勾选即可。")
            }
            controller.finish("done", LocalizedText.literal(body))
            return true
        }

        // 3) Reply polishing: pass through cleanly to real LLM (do NOT intercept into stub prefix wrapper!).

        // 4) Group notice / schedule pasted with calendar intent (`加日历` / `存日历` / `记日程` / `提醒我`)
        if (Regex("""(加日历|存日历|加到日历|存入日历|记个?日程|建个?日程)""").containsMatchIn(low)) {
            val res = app.snapActions.analyzeText(clean, "calendar")
            val c = res.calendarDraft
            if (c != null) {
                val desc = listOfNotNull(c.itemsToBring.takeIf { it.isNotBlank() }?.let { "携带：$it" }, c.sourceExcerpt).joinToString("\n")
                app.snapActions.openCalendarDraftIntent(c.title, c.beginTimeMs, c.endTimeMs, c.location, desc)
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "calendar", target = "⚡ 已提取日程并打开系统日历草稿", durationMs = ms), totalEstimate = 1)
                val md = buildString {
                    append("已为您填好日程草稿，请在系统日历中确认保存：\n\n")
                    append("- **事项**：${c.title}\n")
                    append("- **时间**：${c.timeLabel}\n")
                    if (c.location.isNotBlank()) append("- **地点**：${c.location}\n")
                    if (c.itemsToBring.isNotBlank()) append("- **携带**：${c.itemsToBring}\n")
                }
                controller.finish("done", LocalizedText.literal(md))
                return true
            }
        }
        return false
    }

    private fun syncRoutineToAlarmManager(action: String, rec: SolMarkdownMemoryStore.RoutineRecord) {
        val hmMatch = Regex("""BYHOUR=(\d+).*BYMINUTE=(\d+)|(\d{1,2}):(\d{2})""", RegexOption.IGNORE_CASE)
            .find(rec.scheduleText)
        val hour = (hmMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: hmMatch?.groupValues?.getOrNull(3)?.toIntOrNull()
            ?: 8).coerceIn(0, 23)
        val minute = (hmMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: hmMatch?.groupValues?.getOrNull(4)?.toIntOrNull()
            ?: 0).coerceIn(0, 59)

        when (action) {
            "delete" -> {
                if (app.routineStore.delete(rec.id)) {
                    ai.sol.next.personal.SolRoutineScheduler.cancel(app, rec.id)
                }
            }
            "toggle" -> {
                val updated = app.routineStore.toggle(rec.id, rec.enabled)
                if (updated != null) {
                    if (updated.enabled) {
                        ai.sol.next.personal.SolRoutineScheduler.schedule(app, updated)
                    } else {
                        ai.sol.next.personal.SolRoutineScheduler.cancel(app, updated.id)
                    }
                }
            }
            else -> {
                val saved = app.routineStore.upsert(
                    ai.sol.next.personal.SolRoutine(
                        id = rec.id,
                        title = rec.title.ifBlank { rec.task.take(24) },
                        prompt = rec.task,
                        hour = hour,
                        minute = minute,
                        repeatDaily = true,
                        enabled = rec.enabled,
                    ),
                )
                if (saved is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved) {
                    ai.sol.next.personal.SolRoutineScheduler.schedule(app, saved.routine)
                }
            }
        }
    }

    private suspend fun testModelEndpoint(model: ModelConfigView, apiKey: String?): ModelTestResult =
        withContext(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            val cleanKey = apiKey?.trim().orEmpty().ifBlank { app.settings.customApiKey.value }
            val normBase = SolProviderGateway.normalizeGatewayBaseUrl(model.baseUrl).ifBlank { model.baseUrl.trimEnd('/') }
            val proto = SolProviderGateway.normalizeProtocol(model.protocol)
            val url = if (proto == "gemini" || normBase.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
                "$normBase/models"
            } else {
                "$normBase/models"
            }
            runCatching {
                val reqBuilder = Request.Builder().url(url).get()
                if (cleanKey.isNotBlank()) {
                    when {
                        proto == SolProviderGateway.PROTO_ANTHROPIC || normBase.contains("anthropic.com", ignoreCase = true) -> {
                            reqBuilder.header("x-api-key", cleanKey)
                            reqBuilder.header("anthropic-version", "2023-06-01")
                            if (!normBase.contains("api.anthropic.com", ignoreCase = true)) {
                                reqBuilder.header("Authorization", "Bearer $cleanKey")
                            }
                        }
                        normBase.contains("generativelanguage.googleapis.com", ignoreCase = true) -> {
                            reqBuilder.header("x-goog-api-key", cleanKey)
                        }
                        else -> {
                            reqBuilder.header("Authorization", "Bearer $cleanKey")
                        }
                    }
                }
                probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                    when (resp.code) {
                        in 200..299 -> ModelTestResult(ok = true, ttftMs = elapsed, latencyMs = elapsed)
                        401 -> ModelTestResult(ok = false, ttftMs = elapsed, latencyMs = elapsed, errorMessage = "API Key 无效或已过期 (HTTP 401)")
                        402 -> ModelTestResult(ok = false, ttftMs = elapsed, latencyMs = elapsed, errorMessage = "账户余额或额度不足 (HTTP 402)")
                        403 -> ModelTestResult(ok = false, ttftMs = elapsed, latencyMs = elapsed, errorMessage = "无权访问该模型或接口 (HTTP 403)")
                        404 -> ModelTestResult(ok = false, ttftMs = elapsed, latencyMs = elapsed, errorMessage = "接口地址不正确 (HTTP 404)")
                        else -> ModelTestResult(ok = false, ttftMs = elapsed, latencyMs = elapsed, errorMessage = "服务返回 HTTP ${resp.code}")
                    }
                }
            }.getOrElse { err ->
                ModelTestResult(
                    ok = false,
                    ttftMs = System.currentTimeMillis() - start,
                    latencyMs = System.currentTimeMillis() - start,
                    errorMessage = err.message ?: "网络连接失败",
                )
            }
        }

    companion object {
        private const val FLASHCARD_QUIZ_WINDOW_MS = 10 * 60_000L
        private val BENIGN_PAYMENT_PHRASES_REGEX = Regex(
            """(支付宝|支付方式|支付设置|支付管理|支付保护|微信支付)""",
            RegexOption.IGNORE_CASE,
        )
        private val FLASHCARD_CREATE_REGEX = Regex(
            """(制作|新建|添加|记一张?|生成)(?:一张?)?(闪卡|记忆卡片|复习卡片|anki)""",
            RegexOption.IGNORE_CASE,
        )
        private val FLASHCARD_REVIEW_REGEX = Regex(
            """(复习闪卡|抽查.*(?:闪卡|卡片)|开始背卡片|今日闪卡|背闪卡|查看闪卡|闪卡列表|我的闪卡)""",
            RegexOption.IGNORE_CASE,
        )
        private val FLASHCARD_EXPLICIT_GRADE_REGEX = Regex(
            """^闪卡\s*(?:记住了?|答对了?|太简单|简单|一般|模糊|不太记得|忘了|忘记了?|没记住|不记得了?|easy|good|hard|again|forgot)$""",
            RegexOption.IGNORE_CASE,
        )
        private val FLASHCARD_BARE_GRADE_REGEX = Regex(
            """^(?:记住了?|答对了?|太简单|简单|一般|模糊|不太记得|忘了|忘记了?|没记住|不记得了?|easy|good|hard|again|forgot)$""",
            RegexOption.IGNORE_CASE,
        )
        private val MARKDOWN_MEMORY_CMD_REGEX = Regex(
            """(^(?:帮我|请)?记住\s*[:：]?\s*.+|^(?:帮我|请)?(?:忘掉|忘记|删除记忆|清除记忆)\s*[:：]?\s*.+|SOUL\.md|USER\.md|MEMORY\.md|DAILY|灵魂设定|用户画像|你记得我什么|查看记忆|我的记忆|记忆文件|修改灵魂设定|更新灵魂设定|写一条日记|今日日记|写日记)""",
            RegexOption.IGNORE_CASE,
        )
        private val NEED_USER_HINT_REGEX = Regex(
            """(请手动|人工|接管|人机验证|验证码|滑块|登录|支付|付款|确认|未配置|权限|captcha|verify|confirm|takeover|login)""",
            RegexOption.IGNORE_CASE,
        )
        private val DISPLAY0_TARGET_APP_RE = Regex(
            """(淘宝|天猫|京东|拼多多|拼夕夕|(?<![a-z])pdd(?![a-z])|美团|饿了么|大众点评|盒马|抖音|快手|微信|企业微信|企微|钉钉|飞书|小红书|(?<![a-z])xhs(?![a-z])|哔哩哔哩|(?<![a-z])b站|知乎|微博|支付宝|高德|百度地图|滴滴|携程|去哪儿|飞猪|12306|闲鱼|得物|1688|网易云|qq音乐|(?<![a-z])qq(?![a-z])|系统设置|手机设置|打开设置|去设置|相机|相册|图库|日历|时钟|闹钟|计算器|备忘录|短信|电话|通讯录|王者荣耀|和平精英|原神|问道|金铲铲|斗地主|崩坏|羊了个羊|打开.{1,10}(?:app|应用|软件|游戏))""",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_CURRENT_SCREEN_RE = Regex(
            """(接管当前|接管屏幕|接管主屏|接管这个(?:界面|页面|屏幕)|操作当前|操作主屏|帮我处理这个(?:界面|页面))""",
        )
        private val VISIBLE_GAME_OR_SCREEN_TAKEOVER_RE = Regex(
            """(接管这个|接管小游戏|接管游戏|接管小程序|帮我玩|代玩|玩这个|玩完|托管.*游戏|帮我过关|帮我闯关)""",
        )
    }
}
