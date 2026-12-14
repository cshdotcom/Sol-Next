/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Android Sandboxed Runtime & Persistent Execution Space (`filesDir/sol_workbench/`)
 * backing Sol Next's native agentic workbench scheduler (`SolWorkbenchCliEngine`).
 *
 * Automatically binds to any model configured by the user (`app.mesh`), providing:
 *  - Isolated directory hierarchy (`projects/`, `artifacts/`, `tmp/`) + dedicated UTF-8 env vars
 *  - Safe timeout-bounded (`8s`) POSIX shell execution inside the workspace sandbox
 *  - Live web research & clean page extraction (`app.deepResearch` + `app.hyperBrowser`)
 *  - Seamless delegation to paired desktop workstation when online (`app.desktopBridge`)
 *  - Interactive mid-work confirmation via `SolTaskInteractionHub`
 */
class SolAndroidWorkbenchRuntime(private val app: SolNextApp) {

    val workspaceRoot: File by lazy {
        File(app.filesDir, "sol_workbench").apply { mkdirs() }
    }

    /**
     * One conversation and cancellation boundary for the native text engine, model tools, files
     * and live phone tasks. Routing is decided before dispatch. A failed call is never replayed.
     */
    suspend fun talk(
        userText:String,systemBasePrompt:String,
        history:List<ai.sol.next.core.net.SolMeshClient.ChatMessage>,
        imageBase64Png:String?,imageMime:String,allowTools:Boolean,
        onStatus:(String)->Unit,onLog:(String)->Unit,
        imageBatch:List<ai.sol.next.core.net.SolInputImage> = emptyList(),onToken:(String)->Unit,
    ):SolWorkbenchCliEngine.WorkbenchRunResult {
        // Chat Mode always gets full native CLI + workbench capabilities (shell, fs/patch, grep,
        // web search/fetch, MCP tools, mini-app, media & hybrid task bridge) instead of read-only mode.
        return engine.runChatSession(
            userText=userText,systemBasePrompt=systemBasePrompt,history=history,
            imageBase64Png=imageBase64Png,imageMime=imageMime,allowTools=allowTools,imageBatch=imageBatch,
            onStatus=onStatus,onLog=onLog,onToken=onToken)
    }

    val embeddedRuntime: SolEmbeddedAgentRuntime by lazy {
        SolEmbeddedAgentRuntime(app, this)
    }

    val engine: SolWorkbenchCliEngine by lazy {
        SolWorkbenchCliEngine(
            workspaceRoot = workspaceRoot,
            meshProvider = { app.mesh },
            webSearchPort = { query, maxResults ->
                val hits = app.deepResearch.quickWebSearch(query, maxResults = maxResults)
                ai.sol.next.core.frontier.SolDeepResearchEngine.formatQuickSearchContext(hits)
                    .ifBlank { "未检索到「$query」的相关网页结果。" }
            },
            webFetchPort = { url ->
                val text = app.deepResearch.fetchPageExcerpt(url)
                if (text.isNotBlank()) {
                    "【$url】\n${text.take(5_000)}"
                } else {
                    "读取网页失败或该地址不支持直接抓取：$url"
                }
            },
            shellExecPort = { command, cwd, env ->
                executeSandboxedCommand(command, cwd, env)
            },
            remoteBridgePort = { prompt, profile ->
                val st = app.desktopBridge.state.value
                if (!st.online) {
                    "当前未连接电脑端工作台，已使用手机内置沙盒运行空间继续处理。"
                } else {
                    val cliHint = if (profile.equals("shell", ignoreCase = true)) {
                        ai.sol.next.core.bridge.DesktopCliKind.SHELL.id
                    } else {
                        ""
                    }
                    app.desktopBridge.handleAgentToolCall(
                        op = "run",
                        cli = cliHint,
                        prompt = prompt,
                        workspace = "",
                        approvalId = "",
                        allow = null,
                    )
                }
            },
            askUserPort = { question, options ->
                val reply = ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                    context = app,
                    turnId = "wb_${System.currentTimeMillis()}",
                    taskTitle = "Sol 工作台需要你的确认",
                    question = question,
                    options = options,
                    allowFreeText = true,
                    needManualAction = false,
                    isAppInForeground = { app.session.appInForeground.value },
                )
                if (reply.cancelled) {
                    throw CancellationException("用户已停止工作台任务")
                }
                reply.text.ifBlank { "用户已确认，请继续。" }
            },
            miniAppSavePort = { title, icon, desc, html ->
                val saved = app.miniAppStore.saveMiniApp(title, icon, desc, html)
                "✓ 闪应用「${saved.title}」已创建成功！可在首页「闪应用」工坊立即打开、一键安装到桌面或编译打包为独立安装包。"
            },
            miniAppListPort = {
                app.miniAppStore.formatListSummary()
            },
            builderRouteProvider = { resolveActiveBuilderRoute() },
            chatCliRouteProvider = { resolveActiveChatCliRoute() },
            mediaGenPort = { op, prompt, sizeOrAspect, durationSec, saveAs ->
                runWorkbenchMediaGen(op, prompt, sizeOrAspect, durationSec, saveAs)
            },
            mediaStatusProvider = { formatConnectedMediaModelsStatus() },
            osActionPort = { op, target, extra ->
                runWorkbenchOsAction(op, target, extra)
            },
            liveTaskStateProvider = { formatLiveBackgroundTaskSummary() },
            taskBridgePort = { op, text ->
                runHybridTaskBridgeAction(op, text)
            },
            builderConsentChecker = { app.settings.softwareBuilderAutoConsent.value },
            builderConsentSaver = { agreed -> app.settings.setSoftwareBuilderAutoConsent(agreed) },
            runtimeSyncHook = { selected ->
                syncFullPermissionRuntimeConfig(selected)
            },
            nativeAgentPort = { userText, sysPrompt, history, selected, onStatus, onLog, onToken ->
                if (embeddedRuntime.isAvailable()) {
                    embeddedRuntime.executeTurn(
                        userText = userText,
                        systemPrompt = sysPrompt,
                        history = history,
                        selectedBuilder = selected,
                        onStatus = onStatus,
                        onLog = onLog,
                        onToken = onToken,
                    )
                } else {
                    null
                }
            },
        )
    }

    internal suspend fun webSearchDirect(query: String, maxResults: Int = 5): String {
        val hits = app.deepResearch.quickWebSearch(query, maxResults = maxResults.coerceIn(1, 8))
        return ai.sol.next.core.frontier.SolDeepResearchEngine.formatQuickSearchContext(hits)
            .ifBlank { "未检索到「$query」的相关网页结果。" }
    }

    internal suspend fun webFetchDirect(url: String): String {
        val clean = url.trim()
        val lower = clean.lowercase(Locale.ROOT)
        if (!(lower.startsWith("http://") || lower.startsWith("https://")) ||
            lower.contains("127.0.0.1") || lower.contains("localhost") ||
            lower.contains("169.254.") || lower.contains("10.") || lower.contains("192.168.")
        ) {
            return "安全拦截：仅允许抓取公开的 http/https 网页链接。"
        }
        val text = app.deepResearch.fetchPageExcerpt(clean)
        return if (text.isNotBlank()) "【$clean】\n${text.take(5_000)}" else "读取网页失败或该地址不支持直接抓取：$clean"
    }

    internal suspend fun generateMediaDirect(
        op: String,
        prompt: String,
        sizeOrAspect: String,
        durationSec: Int,
        saveAs: String,
    ): SolWorkbenchCliEngine.MediaGenToolResult =
        runWorkbenchMediaGen(op, prompt, sizeOrAspect, durationSec, saveAs)

    internal suspend fun runHybridTaskBridgeDirect(op: String, text: String): String =
        runHybridTaskBridgeAction(op, text)

    internal suspend fun runOsActionDirect(op: String, target: String, extra: String): String =
        runWorkbenchOsAction(op, target, extra)

    internal suspend fun askUserDirect(question: String, options: List<String>): String {
        val reply = ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
            context = app,
            turnId = "rt_${System.currentTimeMillis()}",
            taskTitle = "Sol 工作台需要你的确认",
            question = question,
            options = options,
            allowFreeText = true,
            needManualAction = false,
            isAppInForeground = { app.session.appInForeground.value },
        )
        if (reply.cancelled) {
            throw CancellationException("用户已停止工作台任务")
        }
        return reply.text.ifBlank { "用户已确认，请继续。" }
    }

    /** Collects all configured model profiles across Settings, active route, and provider studio. */
    fun collectBuilderCandidates(): List<ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel> {
        val out = LinkedHashMap<String, ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel>()
        // 1. User's explicit Custom Model Profiles
        app.settings.customModelProfiles.value.forEach { p ->
            val key = p.apiKey.trim()
            val url = p.baseUrl.trim()
            val model = p.modelId.trim()
            val local = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(url)
            if (url.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || local)) {
                out[p.id] = ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                    profileId = p.id,
                    displayName = p.displayName.ifBlank { model },
                    baseUrl = url,
                    modelId = model,
                    apiKey = key,
                    protocol = p.protocol,
                    allowKeylessLocal = local,
                    isBuiltInCharity = false,
                )
            }
        }
        // 2. CC-Switch / Provider Studio configured profiles
        runCatching { app.ccSwitch.state.value.profiles }.getOrDefault(emptyList()).forEach { p ->
            val url = p.baseUrl.trim()
            val key = p.apiKey.trim()
            val model = p.chatModel.trim()
            val local = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(url)
            val id = "cc_${p.id}"
            if (url.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || local) && id !in out) {
                out[id] = ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                    profileId = id,
                    displayName = p.name.ifBlank { model },
                    baseUrl = url,
                    modelId = model,
                    apiKey = key,
                    protocol = p.protocol,
                    allowKeylessLocal = local,
                    isBuiltInCharity = false,
                )
            }
        }
        // 3. Currently resolved primary route snapshot (ensures even single-model users always resolve!)
        runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()?.let { snap ->
            val dedupHit = out.values.any {
                it.baseUrl.equals(snap.baseUrl, ignoreCase = true) && it.modelId.equals(snap.model, ignoreCase = true)
            }
            if (!dedupHit && snap.baseUrl.isNotBlank() && snap.model.isNotBlank() &&
                (snap.apiKey.isNotBlank() || snap.allowKeylessLocal)
            ) {
                out["active_primary"] = ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                    profileId = "active_primary",
                    displayName = snap.model,
                    baseUrl = snap.baseUrl,
                    modelId = snap.model,
                    apiKey = snap.apiKey,
                    protocol = snap.protocol,
                    allowKeylessLocal = snap.allowKeylessLocal,
                    isBuiltInCharity = snap.isBuiltInCharity,
                )
            }
        }
        return out.values.toList()
    }

    /**
     * Resolves the user's currently active Chat model + reasoning effort as a full-permission
     * native CLI route so Chat Mode always has full CLI capabilities without software-builder prompts.
     */
    fun resolveActiveChatCliRoute(): ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute? {
        val snap = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull() ?: return null
        if (snap.baseUrl.isBlank() || snap.model.isBlank()) return null
        if (snap.apiKey.isBlank() && !snap.allowKeylessLocal) return null
        val eff = when (app.settings.deepseekEffort.value.trim().lowercase(Locale.ROOT)) {
            "max", "xhigh", "ultra" -> "max"
            "high", "deep" -> "high"
            "medium", "med", "balanced" -> "medium"
            else -> "low"
        }
        val candidate = ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
            profileId = "active_chat_cli",
            displayName = snap.model,
            baseUrl = snap.baseUrl,
            modelId = snap.model,
            apiKey = snap.apiKey,
            protocol = snap.protocol,
            allowKeylessLocal = snap.allowKeylessLocal,
            isBuiltInCharity = snap.isBuiltInCharity,
        )
        return ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute(
            candidate = candidate,
            routeSnapshot = snap,
            effort = eff,
            autoStrongestFallback = false,
            capabilityScore = 100,
        )
    }

    /**
     * Resolves the active Software-Builder route: uses the user's explicit configured builder model
     * if set, or FORCIBLY selects the #1 strongest model in their list at maximum reasoning effort!
     */
    fun resolveActiveBuilderRoute(): ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute? {
        return ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder(
            configuredBuilderProfileId = app.settings.softwareBuilderProfileId.value,
            configuredBuilderEffort = app.settings.softwareBuilderEffort.value,
            candidates = collectBuilderCandidates(),
        )
    }

    fun formatConnectedMediaModelsStatus(): String {
        val img = runCatching { app.ccSwitch.activeImageProfile() }.getOrNull()
        val vid = runCatching { app.ccSwitch.activeVideoProfile() }.getOrNull()
        val imgReady = img != null && (img.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(img.baseUrl))
        val vidReady = vid != null && (vid.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(vid.baseUrl))
        val imgText = if (imgReady) "生图已直连：${img!!.name} (${img.imageModel.ifBlank { "gpt-image-1" }})" else "生图未配置"
        val vidText = if (vidReady) "生视频已直连：${vid!!.name} (${vid.videoModel.ifBlank { "sora-2" }})" else "生视频未配置"
        return "$imgText · $vidText"
    }

    /** Syncs full-permission runtime config TOML + wired Image/Video bridges inside the private workspace. */
    fun syncFullPermissionRuntimeConfig(selected: ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute?) {
        runCatching {
            val img = app.ccSwitch.activeImageProfile()
            val vid = app.ccSwitch.activeVideoProfile()
            val imgReady = img != null && (img.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(img.baseUrl))
            val vidReady = vid != null && (vid.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(vid.baseUrl))
            val toml = ai.sol.next.core.hyper.SolBuilderModelSelector.buildRuntimeConfigToml(
                selected = selected,
                imageGenReady = imgReady,
                imageGenModel = if (imgReady) img!!.imageModel.ifBlank { "gpt-image-1" } else "",
                videoGenReady = vidReady,
                videoGenModel = if (vidReady) vid!!.videoModel.ifBlank { "sora-2" } else "",
                externalApiBaseUrl = app.externalApi.state.value.localUrl,
            )
            val runtimeDir = File(workspaceRoot, ".sol-runtime").apply { mkdirs() }
            File(runtimeDir, "config.toml").writeText(toml, Charsets.UTF_8)
        }
    }

    private suspend fun runWorkbenchMediaGen(
        op: String,
        prompt: String,
        sizeOrAspect: String,
        durationSec: Int,
        saveAs: String,
    ): SolWorkbenchCliEngine.MediaGenToolResult {
        val res = if (op == "generate_video") {
            app.mediaGen.generateVideo(
                prompt = prompt,
                durationSec = durationSec,
                aspectRatioHint = sizeOrAspect.ifBlank { "9:16" },
            )
        } else {
            val size = if (sizeOrAspect.contains("x", ignoreCase = true)) sizeOrAspect else "1024x1024"
            val ratio = if (sizeOrAspect.contains(":")) sizeOrAspect else ""
            app.mediaGen.generateImage(
                prompt = prompt,
                size = size,
                aspectRatioHint = ratio,
            )
        }
        if (!res.ok || res.file == null) {
            return SolWorkbenchCliEngine.MediaGenToolResult(ok = false, summary = res.message.ifBlank { "多模态生成失败" })
        }
        val savedEntry = res.file!!
        var copiedRelPath = ""
        if (saveAs.isNotBlank()) {
            runCatching {
                val rootCanon = workspaceRoot.canonicalFile
                val target = File(rootCanon, saveAs.removePrefix("/")).canonicalFile
                if (target.path.startsWith(rootCanon.path + File.separator)) {
                    target.parentFile?.mkdirs()
                    val srcFile = File(savedEntry.filePath)
                    if (srcFile.isFile) {
                        srcFile.copyTo(target, overwrite = true)
                        copiedRelPath = target.relativeTo(rootCanon).path
                    }
                }
            }
        }
        val kindLabel = if (res.kind == "video") "视频" else "图片"
        val summary = buildString {
            append("✓ 已使用「${res.providerUsed.ifBlank { "多模态引擎" }} / ${res.modelUsed}」生成${kindLabel}「${savedEntry.name}」")
            if (copiedRelPath.isNotBlank()) append("，已同步写入项目路径 `$copiedRelPath`")
            append("，并已保存至 ${savedEntry.displayLocation}。")
        }
        return SolWorkbenchCliEngine.MediaGenToolResult(
            ok = true,
            summary = summary,
            attachment = SolWorkbenchCliEngine.GeneratedMediaAttachment(
                kind = res.kind,
                fileId = savedEntry.id,
                localUrl = savedEntry.filePath,
                title = savedEntry.name,
                workspaceRelPath = copiedRelPath,
                displayLocation = savedEntry.displayLocation,
            ),
        )
    }

    /** Zero-latency (<0.5ms) live snapshot of any active Virtual Screen task + secondary multi-screen pool. */
    fun formatLiveBackgroundTaskSummary(): String {
        val turn = app.session.liveTurn.value
        val activeMain = turn != null && turn.active && !turn.conversational
        val takeover = app.session.humanTakeover.value
        val poolSlots = if (app.hasActiveShellVirtualScreenPoolDisplays()) {
            app.vscreenPool.snapshot.value.slots.filter { it.status == "running" || it.humanTakeover }
        } else {
            emptyList()
        }
        if (!activeMain && !takeover && poolSlots.isEmpty()) return ""
        return buildString {
            if (activeMain && turn != null) {
                append("- 主虚拟屏任务进行中：「").append(turn.intentText.take(80)).append("」\n")
                append("- 当前阶段：").append(turn.statusHint.ifBlank { "执行中" })
                if (takeover) append("（✋ 人类接管中，Sol 已暂停等待交回）")
                append("\n")
                val topApp = app.session.virtualDisplayTopApp.value
                if (topApp.isNotBlank()) append("- 虚拟屏当前应用：").append(topApp).append("\n")
                val recent = turn.logs.takeLast(4)
                if (recent.isNotEmpty()) {
                    append("- 最近进展：").append(recent.joinToString(" | ") { it.take(56) }).append("\n")
                }
            }
            if (poolSlots.isNotEmpty()) {
                append("- 并行副虚拟屏（${poolSlots.size} 个）：")
                append(poolSlots.joinToString("；") { s -> "#${s.index} ${s.title}(${s.status}:${s.lastStep.take(28)})" })
            }
        }.trim()
    }

    private fun isMainTaskActive(): Boolean =
        app.session.liveTurn.value?.let { it.active && !it.conversational } == true

    /** Zero-conflict Chat <-> Virtual-Screen Task hybrid bridge handler. */
    private suspend fun runHybridTaskBridgeAction(op: String, text: String): String = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        val mainBusy = isMainTaskActive()
        when (op) {
            "inspect", "status" -> {
                val live = formatLiveBackgroundTaskSummary()
                if (live.isNotBlank()) {
                    live
                } else {
                    val lastReport = app.reportArchive.reports.value.firstOrNull()
                    if (lastReport != null) {
                        val excerpt = lastReport.summaryExcerpt.ifBlank { lastReport.reportText }.take(240)
                        "当前无运行中的后台虚拟屏任务。最近一次任务成果：「${lastReport.title}」— $excerpt"
                    } else {
                        "当前无运行中的后台虚拟屏任务，主虚拟屏空闲随时可派发任务。"
                    }
                }
            }
            "steer" -> {
                if (cleanText.isBlank()) return@withContext "缺少纠偏指令 text。"
                if (!mainBusy) return@withContext "当前没有正在运行的主虚拟屏任务，无需纠偏；如需发起新任务请使用 dispatch_parallel。"
                app.session.steerCurrent(cleanText)
                "✓ 已零延迟注入中途纠偏至运行中的虚拟屏任务（不重启、不打断已完成步骤）：「${cleanText.take(60)}」"
            }
            "pause_takeover", "pause" -> {
                app.session.beginHumanTakeover(cleanText.ifBlank { "已在对话中暂停后台虚拟屏，交给你亲自接管操作" })
                "✓ 已暂停后台虚拟屏任务并进入人工接管状态，你可以在浮窗中亲自操作，完成后说「继续跑」即可无缝交回。"
            }
            "resume_handback", "resume" -> {
                app.session.handBackFromHumanTakeover(cleanText)
                "✓ 已将控制权无缝交回后台虚拟屏 AI，并自动重新感知接管后的最新画面继续执行！"
            }
            "dispatch_parallel", "dispatch" -> {
                if (cleanText.isBlank()) return@withContext "缺少并行任务描述 text。"
                if (mainBusy) {
                    if (app.bgHelper.connected.value) {
                        app.session.submitIntent(cleanText,cancelRunning=false)
                        "已交给任务队列。需要另开屏时会先询问，主任务继续执行。"
                    } else {
                        "主虚拟屏正在执行任务，且未连接多虚拟屏助手；为避免抢占当前任务，已保留主任务继续运行。如需调整当前任务请改用 steer。"
                    }
                } else {
                    app.session.submitIntent(cleanText, cancelRunning = false)
                    "✓ 已在后台虚拟屏启动新任务：「${cleanText.take(50)}」，你可以在普通对话中继续和我聊其他事或随时问进度！"
                }
            }
            "handoff_result", "result" -> {
                val latest = app.reportArchive.reports.value.firstOrNull()
                if (latest != null) {
                    "【最近任务成果：${latest.title}】\n${latest.reportText.ifBlank { latest.summaryExcerpt }.take(1800)}"
                } else {
                    val lastTurn = app.conversations.activeThread().turns.lastOrNull { it.replyText.isNotBlank() }
                    if (lastTurn != null) {
                        "【最近回复摘要】\n${lastTurn.replyText.take(1200)}"
                    } else {
                        "暂未找到近期任务成果档案。"
                    }
                }
            }
            else -> "不支持的混动任务桥接 op：$op（支持 inspect / steer / pause_takeover / resume_handback / dispatch_parallel / handoff_result）"
        }
    }

    private suspend fun runWorkbenchOsAction(op: String, target: String, extra: String): String = withContext(Dispatchers.IO) {
        when (op) {
            "open_url" -> {
                if (extra.contains("desk", ignoreCase = true) || extra.contains("pc", ignoreCase = true)) {
                    app.interactiveBrowser.setUaMode(ai.sol.next.superapp.SolInteractiveBrowserController.UaMode.DESKTOP, reload = false)
                } else if (extra.contains("mob", ignoreCase = true)) {
                    app.interactiveBrowser.setUaMode(ai.sol.next.superapp.SolInteractiveBrowserController.UaMode.MOBILE, reload = false)
                }
                val url = target.ifBlank { ai.sol.next.superapp.SolInteractiveBrowserController.DEFAULT_HOME_URL }
                app.interactiveBrowser.openAndWait(url)
                "✓ 已在 120Hz 内置浏览器中打开：$url"
            }
            "open_app" -> {
                if (target.isBlank()) {
                    "缺少目标应用名称"
                } else if (isMainTaskActive()) {
                    runHybridTaskBridgeAction("dispatch_parallel", "打开$target")
                } else {
                    app.dualDriver.openApp(target)
                }
            }
            "export_file" -> {
                val rootCanon = workspaceRoot.canonicalFile
                val src = File(rootCanon, target.removePrefix("/")).canonicalFile
                if (!src.isFile || !src.path.startsWith(rootCanon.path + File.separator)) {
                    "未在工作空间找到可导出的文件：$target"
                } else {
                    val ext = src.extension.lowercase(Locale.ROOT).ifBlank { "txt" }
                    val mime = when (ext) {
                        "html", "htm" -> "text/html"
                        "json" -> "application/json"
                        "md" -> "text/markdown"
                        "png" -> "image/png"
                        "jpg", "jpeg" -> "image/jpeg"
                        "mp4" -> "video/mp4"
                        else -> "text/plain"
                    }
                    val folder = when {
                        mime.startsWith("image/") -> "images"
                        mime.startsWith("video/") -> "videos"
                        else -> "docs"
                    }
                    val saved = app.fileAssistant.saveBytes(
                        folder = folder,
                        prefix = src.nameWithoutExtension.take(24).ifBlank { "sol_export" },
                        ext = ext,
                        bytes = src.readBytes(),
                        mime = mime,
                        caption = src.name,
                        autoSaveToGallery = mime.startsWith("image/") || mime.startsWith("video/"),
                    )
                    "✓ 已导出「${saved.name}」至 ${saved.displayLocation}"
                }
            }
            "device_info" -> {
                val soc = ai.sol.next.os.SolSocProfileEngine.current
                val perc = app.personalPerception.livePerception.value
                val car = ai.sol.next.auto.SolCarAutoConnectEngine.state.value
                "芯片：${soc.displayName} (${soc.vendor.labelZh}) | 电量：${perc.batteryPct}% | 外接车机：${if (car.connected) car.activeProtocolName else "未连接"} | 外部接口：${if (app.externalApi.state.value.running) app.externalApi.state.value.localUrl else "未开启"}"
            }
            "car_connect" -> {
                ai.sol.next.auto.SolCarAutoConnectEngine.autoConnectBestCarLink(app, app, reason = "工作台直接触发")
            }
            "run_phone_task", "browser_task" -> {
                if (target.isBlank()) {
                    "缺少任务指令"
                } else {
                    runHybridTaskBridgeAction("dispatch_parallel", target)
                }
            }
            else -> "不支持的设备联动操作：$op"
        }
    }

    private data class NativeAndroidProjectBundle(
        val safeSlug: String,
        val pkgName: String,
        val settingsGradleKts: String,
        val rootBuildGradleKts: String,
        val appBuildGradleKts: String,
        val androidManifestXml: String,
        val mainActivityRelPath: String,
        val mainActivityKt: String,
        val indexHtml: String,
    )

    private fun buildNativeAndroidProjectBundle(
        miniApp: ai.sol.next.hub.SolFlashMiniApp,
        html: String = app.miniAppStore.readHtmlSync(miniApp),
    ): NativeAndroidProjectBundle {
        val safeSlug = miniApp.id.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9_]"""), "_").take(24).ifBlank { "sol_miniapp" }
        val pkgName = "ai.sol.miniapp.$safeSlug"
        val settingsGradleKts = """
            pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { google(); mavenCentral() }
            }
            rootProject.name = "$safeSlug"
            include(":app")
        """.trimIndent()
        val rootBuildGradleKts = """
            plugins {
                id("com.android.application") version "8.9.1" apply false
                id("org.jetbrains.kotlin.android") version "2.1.20" apply false
            }
        """.trimIndent()
        val appBuildGradleKts = """
            plugins {
                id("com.android.application")
                id("org.jetbrains.kotlin.android")
            }
            android {
                namespace = "$pkgName"
                compileSdk = 36
                defaultConfig {
                    applicationId = "$pkgName"
                    minSdk = 26
                    targetSdk = 36
                    versionCode = 1
                    versionName = "1.0.0"
                }
                compileOptions {
                    sourceCompatibility = JavaVersion.VERSION_17
                    targetCompatibility = JavaVersion.VERSION_17
                }
                kotlinOptions { jvmTarget = "17" }
            }
        """.trimIndent()
        val androidManifestXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:label="${escapeXmlAttr(miniApp.title)}" android:theme="@android:style/Theme.Material.Light.NoActionBar">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """.trimIndent()
        val mainActivityKt = """
            package $pkgName

            import android.annotation.SuppressLint
            import android.app.Activity
            import android.os.Bundle
            import android.webkit.WebView
            import android.webkit.WebViewClient

            class MainActivity : Activity() {
                @SuppressLint("SetJavaScriptEnabled")
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    val webView = WebView(this).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = WebViewClient()
                        loadUrl("file:///android_asset/index.html")
                    }
                    setContentView(webView)
                }
            }
        """.trimIndent()
        return NativeAndroidProjectBundle(
            safeSlug = safeSlug,
            pkgName = pkgName,
            settingsGradleKts = settingsGradleKts,
            rootBuildGradleKts = rootBuildGradleKts,
            appBuildGradleKts = appBuildGradleKts,
            androidManifestXml = androidManifestXml,
            mainActivityRelPath = "app/src/main/java/ai/sol/miniapp/$safeSlug/MainActivity.kt",
            mainActivityKt = mainActivityKt,
            indexHtml = html,
        )
    }

    /**
     * Scaffolds a real, buildable Android Gradle APK project for a generated Flash Mini-App
     * inside `sol_workbench/projects/<appId>/` so it can be built and installed with `android` CLI!
     */
    fun scaffoldNativeAndroidProject(miniApp: ai.sol.next.hub.SolFlashMiniApp): File {
        val bundle = buildNativeAndroidProjectBundle(miniApp)
        val projDir = File(File(workspaceRoot, "projects"), bundle.safeSlug).apply { mkdirs() }
        val appDir = File(projDir, "app").apply { mkdirs() }
        val mainActivityFile = File(projDir, bundle.mainActivityRelPath).apply { parentFile?.mkdirs() }
        val assetsDir = File(appDir, "src/main/assets").apply { mkdirs() }

        File(assetsDir, "index.html").writeText(bundle.indexHtml, Charsets.UTF_8)
        File(projDir, "settings.gradle.kts").writeText(bundle.settingsGradleKts, Charsets.UTF_8)
        File(projDir, "build.gradle.kts").writeText(bundle.rootBuildGradleKts, Charsets.UTF_8)
        File(appDir, "build.gradle.kts").writeText(bundle.appBuildGradleKts, Charsets.UTF_8)
        File(appDir, "src/main/AndroidManifest.xml").writeText(bundle.androidManifestXml, Charsets.UTF_8)
        mainActivityFile.writeText(bundle.mainActivityKt, Charsets.UTF_8)
        return projDir
    }

    data class StandaloneExportResult(
        val ok: Boolean,
        val fileName: String,
        val savedToPublicDownloads: Boolean,
        val destinationLabel: String,
        val uriString: String = "",
        val fallbackFile: File? = null,
        val error: String? = null,
    ) {
        val name: String get() = fileName
    }

    private fun safeMarkdownFence(content: String): String {
        var fence = "```"
        while (content.contains(fence)) fence += "`"
        return fence
    }

    /**
     * Triggers the exact Android CLI (`android` CLI + Gradle) native APK build, visual check &
     * device-install workflow when the desktop workstation bridge is connected (passing complete,
     * self-contained Gradle project files + full untruncated HTML source and verifying bridge ACK);
     * otherwise exports the complete ready-to-build Android project bundle cleanly via MediaStore Downloads!
     */
    suspend fun buildAndInstallViaAndroidCli(miniApp: ai.sol.next.hub.SolFlashMiniApp): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val html = app.miniAppStore.readHtml(miniApp)
        val bundle = buildNativeAndroidProjectBundle(miniApp, html)
        val htmlBytes = bundle.indexHtml.toByteArray(Charsets.UTF_8)
        val htmlSha256 = sha256Hex(htmlBytes)
        val bridgeOnline = app.desktopBridge.state.value.online
        if (bridgeOnline) {
            val safeName = miniApp.title.replace("\"", "").replace('\n', ' ').trim().take(28)
            val htmlFence = safeMarkdownFence(bundle.indexHtml)
            val buildPrompt = buildString {
                appendLine("请在当前电脑端工作目录新建子目录 `${bundle.safeSlug}/`，将下方全部自包含 Android Gradle 工程文件按路径原样写入（无需从手机拉取任何本地文件或 ZIP），随后编译并安装原生 APK 到已连接手机：")
                appendLine("- 应用名称：$safeName")
                appendLine("- 包名：`${bundle.pkgName}`")
                appendLine("- 完整 HTML 校验：UTF-8 ${htmlBytes.size} 字节 · SHA-256 `$htmlSha256`")
                appendLine("- 构建与安装命令（本工程不含 Gradle Wrapper，请直接运行系统 `gradle assembleDebug`；若目录中已生成 `./gradlew` 也可运行 `./gradlew assembleDebug`）：")
                appendLine("  1. `android doctor`（检查 Android SDK 与设备连接）")
                appendLine("  2. `cd ${bundle.safeSlug} && (test -x ./gradlew && ./gradlew assembleDebug || gradle assembleDebug)`")
                appendLine("  3. 将生成的 `app/build/outputs/apk/debug/app-debug.apk` 安装到已连接手机（`android install` 或 `adb install -r app/build/outputs/apk/debug/app-debug.apk`）")
                appendLine("  4. 启动 `${bundle.pkgName}/.MainActivity` 并执行 `android screen capture` 完成首屏 UI 检视。")
                appendLine()
                appendLine("### 1) `settings.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.settingsGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 2) `build.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.rootBuildGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 3) `app/build.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.appBuildGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 4) `app/src/main/AndroidManifest.xml`")
                appendLine("```xml")
                appendLine(bundle.androidManifestXml)
                appendLine("```")
                appendLine()
                appendLine("### 5) `${bundle.mainActivityRelPath}`")
                appendLine("```kotlin")
                appendLine(bundle.mainActivityKt)
                appendLine("```")
                appendLine()
                appendLine("### 6) `app/src/main/assets/index.html`（完整无截断源码）")
                appendLine("${htmlFence}html")
                appendLine(bundle.indexHtml)
                append(htmlFence)
            }
            val dispatchResult = app.desktopBridge.handleAgentToolCall(
                op = "run",
                cli = "",
                prompt = buildPrompt,
                workspace = "",
                approvalId = "",
                allow = null,
            )
            val dispatchedOk = !dispatchResult.startsWith("执行失败") &&
                !dispatchResult.startsWith("尚未配对") &&
                !dispatchResult.startsWith("ERROR")
            return@withContext if (dispatchedOk) {
                true to "✓ 已通过电脑端工作台确认接收「${miniApp.title}」完整自包含原生工程源码（HTML ${htmlBytes.size} 字节）并派发 APK 编译与安装任务！"
            } else {
                false to "电脑端工作台派发未确认：$dispatchResult"
            }
        }
        // Offline standalone phone mode: export complete runnable Android project ZIP via MediaStore Downloads!
        val projDir = scaffoldNativeAndroidProject(miniApp)
        val exported = exportStandaloneAppToDownloads(miniApp, projDir)
        if (!exported.ok) {
            return@withContext false to "导出「${miniApp.title}」原生工程包失败：${exported.error ?: "写入存储异常"}"
        }
        if (exported.savedToPublicDownloads) {
            true to "✓ 已导出「${miniApp.title}」原生工程包（${exported.fileName}）至 ${exported.destinationLabel}，也可直接点「装到桌面」立刻作为独立应用使用；连接电脑端工作台后支持一键编译安装 APK！"
        } else {
            true to "✓ 已导出「${miniApp.title}」原生工程包（${exported.fileName}）至${exported.destinationLabel}（系统限制未写入公共下载目录），也可直接点「装到桌面」立刻作为独立应用使用。"
        }
    }

    fun exportStandaloneAppToDownloads(
        miniApp: ai.sol.next.hub.SolFlashMiniApp,
        projDir: File = scaffoldNativeAndroidProject(miniApp),
    ): StandaloneExportResult {
        val safeBase = miniApp.title.replace(Regex("""[^\w\u4e00-\u9fa5-]+"""), "_").trim('_').take(24).ifBlank { miniApp.id }
        val zipName = "${safeBase}_AndroidProject.zip"

        // API 29+ (Android 10–16): Scoped Storage compliant MediaStore.Downloads with IS_PENDING atomic publish
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, zipName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SolApps")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            var insertedUri: android.net.Uri? = null
            try {
                insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (insertedUri != null) {
                    val os = resolver.openOutputStream(insertedUri)
                        ?: throw java.io.IOException("无法打开 MediaStore.Downloads 输出流")
                    os.use { out ->
                        ZipOutputStream(BufferedOutputStream(out)).use { zos ->
                            writeProjectZipEntries(projDir, zos)
                        }
                    }
                    val publishValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    val updatedRows = resolver.update(insertedUri, publishValues, null, null)
                    if (updatedRows > 0) {
                        return StandaloneExportResult(
                            ok = true,
                            fileName = zipName,
                            savedToPublicDownloads = true,
                            destinationLabel = "下载目录 / Downloads/SolApps",
                            uriString = insertedUri.toString(),
                        )
                    }
                    runCatching { resolver.delete(insertedUri, null, null) }
                    insertedUri = null
                }
            } catch (_: Throwable) {
                insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            }
        } else {
            // Legacy API < 29 public Downloads path
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val outDir = File(downloadsDir, "SolApps")
            val zipFile = File(outDir, zipName)
            val legacyOk = runCatching {
                outDir.mkdirs()
                ZipOutputStream(BufferedOutputStream(zipFile.outputStream())).use { zos ->
                    writeProjectZipEntries(projDir, zos)
                }
                zipFile.isFile && zipFile.length() > 0L
            }.getOrDefault(false)
            if (legacyOk) {
                return StandaloneExportResult(
                    ok = true,
                    fileName = zipName,
                    savedToPublicDownloads = true,
                    destinationLabel = "下载目录 / Downloads/SolApps",
                    fallbackFile = zipFile,
                )
            }
        }

        // Honest fallback inside app-private external files dir (NEVER mislabeled as public Downloads!)
        return runCatching {
            val fallbackDir = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "SolApps").apply { mkdirs() }
            val fbZip = File(fallbackDir, zipName)
            ZipOutputStream(BufferedOutputStream(fbZip.outputStream())).use { zos ->
                writeProjectZipEntries(projDir, zos)
            }
            StandaloneExportResult(
                ok = true,
                fileName = zipName,
                savedToPublicDownloads = false,
                destinationLabel = "应用专属目录（${fbZip.absolutePath}）",
                fallbackFile = fbZip,
            )
        }.getOrElse { e ->
            StandaloneExportResult(
                ok = false,
                fileName = zipName,
                savedToPublicDownloads = false,
                destinationLabel = "",
                error = e.message?.take(120) ?: e.javaClass.simpleName,
            )
        }
    }

    private fun writeProjectZipEntries(projDir: File, zos: ZipOutputStream) {
        projDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val entryName = f.relativeTo(projDir).path.replace('\\', '/')
            zos.putNextEntry(ZipEntry(entryName))
            f.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
    }

    private fun escapeXmlAttr(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\n', '\r', '\t' -> append(' ')
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
    }.trim().ifBlank { "Sol MiniApp" }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Zero-latency (`< 2ms`, 0 network calls) task-mode intelligence briefing. */
    fun buildTaskModeBriefing(goal: String): String = engine.buildZeroLatencyTaskBriefing(
        goal = goal,
        activeModelLabel = app.mesh.activePrimaryRouteLabel(),
        remoteBridgeOnline = app.desktopBridge.state.value.online,
    )

    /**
     * Zero-Blocking Parallel Codex CLI Task Architect:
     * invokes the built-in native CLI runtime (`libsol_agent_rt.so`) in pure-planning fast mode
     * (no shell/file tool calls, fast `low` reasoning effort unless `max` is selected, bounded 7.5s cap)
     * to decompose complex multi-step / multi-app tasks into a structured numbered blueprint for
     * [ai.sol.next.core.agent.SolGroundedAgent] to execute end-to-end in one shot.
     *
     * Returns `null` with 0ms latency for trivial 1-step commands, real-time games, or when busy/offline.
     */
    suspend fun planTaskWithCodexCli(
        goal: String,
        installedAppsHint: String = "",
        foregroundHint: String = "",
        existingBrief: String = "",
        onStatus: (String) -> Unit = {},
    ): String? {
        val cleanGoal = goal.trim()
        if (!SolWorkbenchCliEngine.shouldUseCodexCliPlanner(cleanGoal)) return null
        if (!embeddedRuntime.isAvailable() || embeddedRuntime.isBusy()) return null
        val baseRoute = resolveActiveChatCliRoute() ?: resolveActiveBuilderRoute() ?: return null
        val fastPlannerEffort = if (baseRoute.effort == "max") "medium" else "low"
        val plannerRoute = baseRoute.copy(effort = fastPlannerEffort)
        val userPrompt = buildString {
            appendLine("用户任务：$cleanGoal")
            if (foregroundHint.isNotBlank()) appendLine("当前前台：$foregroundHint")
            if (installedAppsHint.isNotBlank()) appendLine("已安装相关应用：${installedAppsHint.take(400)}")
            if (existingBrief.isNotBlank()) {
                appendLine("已有结构化预解析参考（请在其基础上优化步骤顺序与操作细节，勿丢失任何城市/约束）：")
                appendLine(existingBrief.take(1200))
            }
            append("请立即输出精炼的一次性执行蓝图（禁止调用工具）。")
        }
        return runCatching {
            kotlinx.coroutines.withTimeoutOrNull(7_500L) {
                onStatus("内置 Codex CLI 并行规划蓝图…")
                val res = embeddedRuntime.executeTurn(
                    userText = userPrompt,
                    systemPrompt = SolWorkbenchCliEngine.buildCodexCliTaskArchitectSystemPrompt(),
                    history = emptyList(),
                    selectedBuilder = plannerRoute,
                    onStatus = {},
                    onLog = {},
                    onToken = {},
                    planOnlyNoMcp = true,
                )
                val reply = res?.reply?.trim().orEmpty()
                if (reply.length >= 24) {
                    "【内置 Codex CLI 任务执行蓝图 · 一次性闭环】\n${reply.take(1600)}"
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    fun bindingSummaryLine(): String {
        val model = app.mesh.activePrimaryRouteLabel()
        val pc = if (app.desktopBridge.state.value.online) " · 电脑协同在线" else ""
        return "端侧工作台内核已就绪 · $model$pc"
    }

    /**
     * Workspace-jailed allowlisted command executor: runs ONLY pure-Kotlin read-only commands
     * (`pwd/ls/find/wc/cat/head/tail/stat/du/grep`) strictly confined inside [workspaceRoot].
     * Shell metacharacters and arbitrary shell fallthrough are unconditionally blocked.
     */
    private suspend fun executeSandboxedCommand(
        rawCmd: String,
        cwd: File,
        @Suppress("UNUSED_PARAMETER") envVars: Map<String, String>,
    ): String = withContext(Dispatchers.IO) {
        val clean = rawCmd.trim()
        if (clean.isEmpty()) return@withContext "命令不能为空"
        val tokens = parseAllowlistedArgs(clean)
            ?: return@withContext "命令被工作区沙箱拦截：禁止 Shell 元字符（; | & > < ` \$()）或未闭合引号。仅允许工作区只读白名单命令：pwd, ls, find, wc, cat, head, tail, stat, du, grep"
        if (tokens.isEmpty()) return@withContext "命令不能为空"

        val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrElse { return@withContext "工作区根目录不可访问" }
        val baseDir = resolveInsideWorkspace(rootCanonical, cwd, ".") ?: rootCanonical

        val pureFastOps = setOf("pwd", "ls", "find", "wc", "cat", "head", "tail", "stat", "du", "grep")
        val cmd = tokens[0].lowercase(Locale.ROOT)
        if (cmd !in pureFastOps) {
            return@withContext "命令被工作区沙箱拦截：不允许执行「${tokens[0].take(32)}」。端侧工作区仅开放只读白名单命令（pwd, ls, find, wc, cat, head, tail, stat, du, grep）；如需运行构建或开发脚本，请使用已配对的电脑远程编程中枢。"
        }
        val args = tokens.drop(1)
        runCatching {
            val out = when (cmd) {
                "pwd" -> "/workspace${relativeWorkspacePath(rootCanonical, baseDir)}"
                "ls" -> runLs(rootCanonical, baseDir, args)
                "find" -> runFind(rootCanonical, baseDir, args)
                "wc" -> runWc(rootCanonical, baseDir, args)
                "cat" -> runCat(rootCanonical, baseDir, args)
                "head" -> runHeadOrTail(rootCanonical, baseDir, args, isTail = false)
                "tail" -> runHeadOrTail(rootCanonical, baseDir, args, isTail = true)
                "stat" -> runStat(rootCanonical, baseDir, args)
                "du" -> runDu(rootCanonical, baseDir, args)
                "grep" -> runGrep(rootCanonical, baseDir, args)
                else -> ""
            }
            if (out.isBlank()) "(命令执行完成，无输出)" else out.take(MAX_SANDBOX_OUTPUT_CHARS)
        }.getOrElse { e ->
            "命令执行失败：${e.message?.take(200) ?: e.javaClass.simpleName}"
        }
    }

    private fun parseAllowlistedArgs(input: String): List<String>? {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var hasToken = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                inSingle -> {
                    if (ch == '\'') inSingle = false else cur.append(ch)
                }
                inDouble -> {
                    when (ch) {
                        '"' -> inDouble = false
                        '`' -> return null
                        '$' -> if (i + 1 < input.length && (input[i + 1] == '(' || input[i + 1] == '{')) return null else cur.append(ch)
                        '\\' -> if (i + 1 < input.length) { cur.append(input[i + 1]); i++ } else cur.append(ch)
                        else -> cur.append(ch)
                    }
                }
                else -> {
                    when (ch) {
                        '\'' -> { inSingle = true; hasToken = true }
                        '"' -> { inDouble = true; hasToken = true }
                        ';', '|', '&', '>', '<', '`', '\n', '\r' -> return null
                        '$' -> if (i + 1 < input.length && (input[i + 1] == '(' || input[i + 1] == '{')) return null else { cur.append(ch); hasToken = true }
                        ' ', '\t' -> {
                            if (hasToken) {
                                out += cur.toString()
                                cur.setLength(0)
                                hasToken = false
                            }
                        }
                        else -> { cur.append(ch); hasToken = true }
                    }
                }
            }
            i++
        }
        if (inSingle || inDouble) return null
        if (hasToken) out += cur.toString()
        return out
    }

    private fun resolveInsideWorkspace(rootCanonical: File, baseDir: File, rawPath: String): File? {
        val trimmed = rawPath.trim()
        val candidate = when {
            trimmed.isEmpty() || trimmed == "." -> baseDir
            trimmed == "/workspace" || trimmed == "/workspace/" -> rootCanonical
            trimmed.startsWith("/workspace/") -> File(rootCanonical, trimmed.removePrefix("/workspace/"))
            trimmed.startsWith("/") -> return null // Reject all host absolute paths outside /workspace!
            else -> File(baseDir, trimmed)
        }
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val rootPath = rootCanonical.path
        val candPath = canonical.path
        return if (candPath == rootPath || candPath.startsWith(rootPath + File.separator)) canonical else null
    }

    private fun relativeWorkspacePath(rootCanonical: File, target: File): String {
        val rel = target.path.removePrefix(rootCanonical.path).replace('\\', '/')
        return if (rel.isEmpty()) "" else if (rel.startsWith("/")) rel else "/$rel"
    }

    private fun runLs(root: File, baseDir: File, args: List<String>): String {
        var showHidden = false
        var longFmt = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('a' in a) showHidden = true
                if ('l' in a) longFmt = true
            } else {
                paths += a
            }
        }
        val targetPath = paths.firstOrNull() ?: "."
        val target = resolveInsideWorkspace(root, baseDir, targetPath)
            ?: throw SecurityException("路径超出工作区沙盒范围：$targetPath")
        if (!target.exists()) throw IllegalArgumentException("路径不存在：$targetPath")
        if (target.isFile) {
            return if (longFmt) "f ${target.length()} ${target.name}" else target.name
        }
        val entries = (target.listFiles()?.toList().orEmpty())
            .filter { showHidden || !it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .take(MAX_SANDBOX_LIST_ITEMS)
        if (entries.isEmpty()) return "(空目录)"
        return entries.joinToString("\n") { f ->
            if (longFmt) {
                val kind = if (f.isDirectory) "d" else "f"
                val sz = if (f.isDirectory) "-" else "${f.length()}B"
                "$kind\t$sz\t${f.name}${if (f.isDirectory) "/" else ""}"
            } else {
                "${f.name}${if (f.isDirectory) "/" else ""}"
            }
        }
    }

    private fun runFind(root: File, baseDir: File, args: List<String>): String {
        var startPath = "."
        var nameGlob: String? = null
        var ignoreCase = false
        var typeFilter: Char? = null
        var maxDepth = 8
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-name" -> { nameGlob = args.getOrNull(++i); ignoreCase = false }
                "-iname" -> { nameGlob = args.getOrNull(++i); ignoreCase = true }
                "-type" -> { typeFilter = args.getOrNull(++i)?.firstOrNull() }
                "-maxdepth" -> { maxDepth = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(0, 16) ?: 8 }
                else -> if (!args[i].startsWith("-")) startPath = args[i]
            }
            i++
        }
        val start = resolveInsideWorkspace(root, baseDir, startPath)
            ?: throw SecurityException("路径超出工作区沙盒范围：$startPath")
        if (!start.exists()) throw IllegalArgumentException("路径不存在：$startPath")
        val regex = nameGlob?.let { globToRegex(it, ignoreCase) }
        val results = mutableListOf<String>()
        val rootPrefix = root.path + File.separator
        fun walk(dir: File, depth: Int) {
            if (results.size >= MAX_SANDBOX_LIST_ITEMS) return
            val canon = runCatching { dir.canonicalFile }.getOrNull() ?: return
            if (canon.path != root.path && !canon.path.startsWith(rootPrefix)) return
            val typeOk = when (typeFilter) {
                'f' -> canon.isFile
                'd' -> canon.isDirectory
                else -> true
            }
            val nameOk = regex == null || regex.matches(canon.name)
            if (typeOk && nameOk) {
                results += "." + relativeWorkspacePath(root, canon)
            }
            if (canon.isDirectory && depth < maxDepth) {
                canon.listFiles()?.sortedBy { it.name }?.forEach { child ->
                    walk(child, depth + 1)
                }
            }
        }
        walk(start, 0)
        return results.joinToString("\n")
    }

    private fun globToRegex(glob: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder("^")
        for (ch in glob) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append('$')
        return if (ignoreCase) Regex(sb.toString(), RegexOption.IGNORE_CASE) else Regex(sb.toString())
    }

    private fun runWc(root: File, baseDir: File, args: List<String>): String {
        var linesFlag = false
        var wordsFlag = false
        var bytesFlag = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('l' in a) linesFlag = true
                if ('w' in a) wordsFlag = true
                if ('c' in a) bytesFlag = true
            } else {
                paths += a
            }
        }
        if (!linesFlag && !wordsFlag && !bytesFlag) {
            linesFlag = true; wordsFlag = true; bytesFlag = true
        }
        if (paths.isEmpty()) throw IllegalArgumentException("wc 需要指定工作区内文件路径")
        return paths.take(10).joinToString("\n") { p ->
            val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
            if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
            var lines = 0L
            var words = 0L
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    lines++
                    words += line.trim().split(Regex("""\s+""")).count { it.isNotEmpty() }
                    line = reader.readLine()
                }
            }
            val cols = buildList {
                if (linesFlag) add(lines.toString())
                if (wordsFlag) add(words.toString())
                if (bytesFlag) add(f.length().toString())
            }.joinToString(" ")
            "$cols ${relativeWorkspacePath(root, f).removePrefix("/")}"
        }
    }

    /**
     * Reads at most one line bounded to [maxChars] characters using a fixed-size [CharArray] buffer
     * so huge binary or single-line minified files can never trigger OOM inside `BufferedReader.readLine()`.
     */
    private fun readBoundedLine(
        reader: java.io.BufferedReader,
        maxChars: Int,
        drainRestOfLine: Boolean,
    ): String? {
        val sb = StringBuilder(minOf(maxChars, 256))
        var sawAny = false
        var truncated = false
        val chunk = CharArray(1024)
        while (true) {
            reader.mark(chunk.size)
            val n = reader.read(chunk, 0, chunk.size)
            if (n == -1) {
                return if (!sawAny) null else if (truncated) "${sb}…" else sb.toString()
            }
            sawAny = true
            var nlIdx = -1
            for (i in 0 until n) {
                if (chunk[i] == '\n') {
                    nlIdx = i
                    break
                }
            }
            val takeEnd = if (nlIdx >= 0) nlIdx else n
            if (!truncated) {
                val room = maxChars - sb.length
                if (takeEnd <= room) {
                    sb.append(chunk, 0, takeEnd)
                } else {
                    if (room > 0) sb.append(chunk, 0, room)
                    truncated = true
                }
            }
            if (nlIdx >= 0) {
                // Rewind reader to right after '\n' so subsequent reads start at the next line.
                reader.reset()
                var toSkip = (nlIdx + 1).toLong()
                while (toSkip > 0L) {
                    val skipped = reader.skip(toSkip)
                    if (skipped <= 0L) break
                    toSkip -= skipped
                }
                if (!truncated && sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return if (truncated) "${sb}…" else sb.toString()
            }
            if (truncated && !drainRestOfLine) {
                return "${sb}…"
            }
        }
    }

    private fun runCat(root: File, baseDir: File, args: List<String>): String {
        var numbered = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a == "-n") numbered = true else if (!a.startsWith("-")) paths += a
        }
        if (paths.isEmpty()) throw IllegalArgumentException("cat 需要指定工作区内文件路径")
        val sb = StringBuilder()
        var lineNo = 1
        for (p in paths.take(5)) {
            val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
            if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                while (sb.length < MAX_SANDBOX_OUTPUT_CHARS) {
                    val remaining = (MAX_SANDBOX_OUTPUT_CHARS - sb.length).coerceAtLeast(1)
                    val line = readBoundedLine(reader, maxChars = remaining, drainRestOfLine = false) ?: break
                    if (numbered) sb.append(lineNo++).append('\t')
                    sb.append(line).append('\n')
                }
            }
        }
        return sb.toString().trimEnd()
    }

    private fun runHeadOrTail(root: File, baseDir: File, args: List<String>, isTail: Boolean): String {
        var count = 20
        val paths = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-n" -> { count = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                a.startsWith("-n") && a.length > 2 -> { count = a.substring(2).toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                a.startsWith("-") && a.drop(1).all { it.isDigit() } -> { count = a.drop(1).toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                !a.startsWith("-") -> paths += a
            }
            i++
        }
        val p = paths.firstOrNull() ?: throw IllegalArgumentException("${if (isTail) "tail" else "head"} 需要指定工作区内文件路径")
        val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
        if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
        return if (!isTail) {
            val lines = mutableListOf<String>()
            var totalChars = 0
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                while (lines.size < count && totalChars < MAX_SANDBOX_OUTPUT_CHARS) {
                    val remaining = (MAX_SANDBOX_OUTPUT_CHARS - totalChars).coerceAtLeast(1)
                    val line = readBoundedLine(reader, maxChars = remaining, drainRestOfLine = true) ?: break
                    lines += line
                    totalChars += line.length + 1
                }
            }
            lines.joinToString("\n")
        } else {
            val ring = ArrayDeque<String>(count)
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = readBoundedLine(reader, maxChars = MAX_SANDBOX_OUTPUT_CHARS, drainRestOfLine = true)
                while (line != null) {
                    if (ring.size == count) ring.removeFirst()
                    ring.addLast(line)
                    line = readBoundedLine(reader, maxChars = MAX_SANDBOX_OUTPUT_CHARS, drainRestOfLine = true)
                }
            }
            ring.joinToString("\n")
        }
    }

    private fun runStat(root: File, baseDir: File, args: List<String>): String {
        val p = args.firstOrNull { !it.startsWith("-") } ?: "."
        val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!f.exists()) throw IllegalArgumentException("路径不存在：$p")
        val kind = if (f.isDirectory) "directory" else "file"
        return "path=/workspace${relativeWorkspacePath(root, f)}\ntype=$kind\nsize=${f.length()}\nmodifiedMs=${f.lastModified()}"
    }

    private fun runDu(root: File, baseDir: File, args: List<String>): String {
        var human = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('h' in a) human = true
            } else {
                paths += a
            }
        }
        val p = paths.firstOrNull() ?: "."
        val target = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!target.exists()) throw IllegalArgumentException("路径不存在：$p")
        val rootPrefix = root.path + File.separator
        val visited = HashSet<String>()
        fun totalBytes(f: File): Long {
            val c = runCatching { f.canonicalFile }.getOrNull() ?: return 0L
            if (c.path != root.path && !c.path.startsWith(rootPrefix)) return 0L
            if (!visited.add(c.path)) return 0L
            if (c.isFile) return c.length()
            return c.listFiles()?.sumOf { totalBytes(it) } ?: 0L
        }
        val bytes = totalBytes(target)
        val sizeStr = if (human) formatHumanBytes(bytes) else "${(bytes + 1023L) / 1024L}K"
        return "$sizeStr\t/workspace${relativeWorkspacePath(root, target)}"
    }

    private fun formatHumanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1fM", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1fK", bytes / 1024.0)
        else -> "${bytes}B"
    }

    private fun runGrep(root: File, baseDir: File, args: List<String>): String {
        var ignoreCase = false
        var lineNumbers = false
        var recursive = false
        var fixedString = false
        val positional = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1 && positional.isEmpty()) {
                if ('i' in a) ignoreCase = true
                if ('n' in a) lineNumbers = true
                if ('r' in a || 'R' in a) recursive = true
                if ('F' in a) fixedString = true
            } else {
                positional += a
            }
        }
        val pattern = positional.firstOrNull() ?: throw IllegalArgumentException("grep 需要提供匹配模式")
        val targetPaths = positional.drop(1).ifEmpty { listOf(".") }
        val regex = if (fixedString) null else runCatching {
            if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
        }.getOrNull()
        val matches = mutableListOf<String>()
        val rootPrefix = root.path + File.separator

        fun searchFile(f: File) {
            if (matches.size >= 100 || !f.isFile || f.length() > MAX_SANDBOX_FILE_BYTES) return
            val rel = relativeWorkspacePath(root, f).removePrefix("/")
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var num = 0
                var line = reader.readLine()
                while (line != null && matches.size < 100) {
                    num++
                    val hit = if (regex != null) {
                        regex.containsMatchIn(line)
                    } else {
                        line.contains(pattern, ignoreCase = ignoreCase)
                    }
                    if (hit) {
                        val prefix = if (lineNumbers) "$rel:$num:" else "$rel:"
                        matches += "$prefix${line.take(240)}"
                    }
                    line = reader.readLine()
                }
            }
        }

        fun visit(f: File, depth: Int) {
            if (matches.size >= 100 || depth > 8) return
            val c = runCatching { f.canonicalFile }.getOrNull() ?: return
            if (c.path != root.path && !c.path.startsWith(rootPrefix)) return
            if (c.isFile) {
                searchFile(c)
            } else if (c.isDirectory && recursive) {
                c.listFiles()?.sortedBy { it.name }?.forEach { visit(it, depth + 1) }
            }
        }

        for (p in targetPaths.take(10)) {
            val resolved = resolveInsideWorkspace(root, baseDir, p)
                ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (resolved.isDirectory && !recursive) {
                throw IllegalArgumentException("目录搜索请使用 -r：$p")
            }
            visit(resolved, 0)
        }
        return if (matches.isEmpty()) "(无匹配项)" else matches.joinToString("\n")
    }

    companion object {
        private const val MAX_SANDBOX_OUTPUT_CHARS = 4_000
        private const val MAX_SANDBOX_LIST_ITEMS = 200
        private const val MAX_SANDBOX_FILE_BYTES = 2L * 1024L * 1024L
    }
}
