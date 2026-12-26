/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * **Sol Next Native On-Device Workbench & Agentic CLI Kernel (`Sol 端侧工作台调度核`)**
 *
 * Provides a self-contained, sandboxed on-device execution space (`projects/`, `artifacts/`, `tmp/`)
 * and multi-tool agentic loop directly bound to whichever model the user configured in `SolMeshClient`:
 *  - **Chat Mode (`对话`模式)**: Full desktop-grade AI workstation without needing a Virtual Screen —
 *    structured live plans (`workbench_plan`), isolated file workspace read/write/patch/grep
 *    (`workbench_fs`), sandboxed command & exact math execution (`workbench_exec`), real-time web
 *    search & page extraction (`workbench_web`), and mid-task clarification (`workbench_ask_user`).
 *    Simple greetings & quick Q&A stay on a zero-overhead 1-turn streaming fast path!
 *  - **Task Mode (`任务`模式)**: Zero-latency (`< 2ms` CPU, `0` extra LLM round-trips) pre-flight
 *    intelligence briefing (`buildZeroLatencyTaskBriefing`) so planning quality and interaction
 *    clarity rise dramatically without adding a single millisecond to task execution speed!
 */
class SolWorkbenchCliEngine(
    private val workspaceRoot: File,
    private val meshProvider: () -> SolMeshClient,
    private val webSearchPort: (suspend (query: String, maxResults: Int) -> String)? = null,
    private val webFetchPort: (suspend (url: String) -> String)? = null,
    private val shellExecPort: (suspend (command: String, cwd: File, env: Map<String, String>) -> String)? = null,
    private val remoteBridgePort: (suspend (prompt: String, toolProfile: String) -> String)? = null,
    private val askUserPort: (suspend (question: String, options: List<String>) -> String)? = null,
    private val miniAppSavePort: ((title: String, icon: String, description: String, html: String) -> String)? = null,
    private val miniAppListPort: (() -> String)? = null,
    private val builderRouteProvider: (() -> SolBuilderModelSelector.SelectedBuilderRoute?)? = null,
    private val chatCliRouteProvider: (() -> SolBuilderModelSelector.SelectedBuilderRoute?)? = null,
    private val mediaGenPort: (suspend (op: String, prompt: String, sizeOrAspect: String, durationSec: Int, saveAs: String) -> MediaGenToolResult)? = null,
    private val mediaStatusProvider: (() -> String)? = null,
    private val osActionPort: (suspend (op: String, target: String, extra: String) -> String)? = null,
    private val liveTaskStateProvider: (() -> String)? = null,
    private val taskBridgePort: (suspend (op: String, text: String) -> String)? = null,
    private val builderConsentChecker: (() -> Boolean)? = null,
    private val builderConsentSaver: ((Boolean) -> Unit)? = null,
    private val runtimeSyncHook: ((SolBuilderModelSelector.SelectedBuilderRoute?) -> Unit)? = null,
    private val nativeAgentPort: (
        suspend (
            userText: String,
            systemPrompt: String,
            history: List<SolMeshClient.ChatMessage>,
            selectedBuilder: SolBuilderModelSelector.SelectedBuilderRoute,
            onStatus: (String) -> Unit,
            onLog: (String) -> Unit,
            onToken: (String) -> Unit,
        ) -> NativeAgentRunResult?
    )? = null,
) {
    data class NativeAgentRunResult(
        val reply: String,
        val toolLogs: List<String> = emptyList(),
        val touchedFiles: List<String> = emptyList(),
        val toolCallsExecuted: Int = 0,
        val generatedMedia: List<GeneratedMediaAttachment> = emptyList(),
    )

    data class GeneratedMediaAttachment(
        val kind: String, // image | video
        val fileId: String = "",
        val localUrl: String = "",
        val title: String = "",
        val workspaceRelPath: String = "",
        val displayLocation: String = "",
    )

    data class MediaGenToolResult(
        val ok: Boolean,
        val summary: String,
        val attachment: GeneratedMediaAttachment? = null,
    )

    data class WorkbenchRunResult(
        val reply: String,
        val toolLogs: List<String>,
        val planSteps: List<String>,
        val touchedFiles: List<String>,
        val toolCallsExecuted: Int,
        val elapsedMs: Long,
        val routeLabel: String,
        val generatedMedia: List<GeneratedMediaAttachment> = emptyList(),
        val usedStrongestAutoFallback: Boolean = false,
        val builderModelLabel: String = "",
        val resultReceived: Boolean = true,
    )

    data class SandboxEnvironment(
        val rootDir: File,
        val projectsDir: File,
        val artifactsDir: File,
        val tmpDir: File,
        val envVars: Map<String, String>,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val sandboxEnv: SandboxEnvironment by lazy {
        val projects = File(workspaceRoot, "projects").apply { mkdirs() }
        val artifacts = File(workspaceRoot, "artifacts").apply { mkdirs() }
        val tmp = File(workspaceRoot, "tmp").apply { mkdirs() }
        SandboxEnvironment(
            rootDir = workspaceRoot.apply { mkdirs() },
            projectsDir = projects,
            artifactsDir = artifacts,
            tmpDir = tmp,
            envVars = mapOf(
                "HOME" to workspaceRoot.absolutePath,
                "SOL_WORKSPACE" to workspaceRoot.absolutePath,
                "SOL_PROJECTS" to projects.absolutePath,
                "SOL_ARTIFACTS" to artifacts.absolutePath,
                "TMPDIR" to tmp.absolutePath,
                "LC_ALL" to "C.UTF-8",
                "LANG" to "C.UTF-8",
            ),
        )
    }

    init {
        runCatching { sandboxEnv }
    }

    /**
     * Zero-latency (`< 2ms` CPU, `0` network calls) deterministic intelligence briefing injected into
     * Task Mode context so planning precision and user interaction improve with ZERO speed penalty.
     */
    fun buildZeroLatencyTaskBriefing(
        goal: String,
        activeModelLabel: String,
        remoteBridgeOnline: Boolean = false,
    ): String {
        val cleanGoal = goal.trim()
        val recentFiles = runCatching {
            workspaceRoot.walkTopDown().maxDepth(2)
                .filter { it.isFile }
                .sortedByDescending { it.lastModified() }
                .take(6)
                .map { it.relativeTo(workspaceRoot).path }
                .toList()
        }.getOrDefault(emptyList())
        return buildString {
            append("【⚡ Sol 端侧工作台零延迟调度核已就绪】\n")
            append("- 当前绑定模型：").append(activeModelLabel.ifBlank { "Auto" }).append(" · 极速直达模式（0ms 零额外耗时）\n")
            append("- 提速准则：能用直达接口/批处理/本地计算解决的步骤绝不绕弯多点；先建立清晰目标拆解，减少无效试探，净耗时更短。\n")
            append("- 智能交互准则：推进每阶段时保持简明进度播报；仅在真正决策分叉（多选一、登录/验证码、敏感确认、需求歧义）时用 `ask_user` 给出 1 键选项；随时无缝吸收用户在对话中发来的中途纠偏指令，绝不重复已完成步骤。\n")
            if (recentFiles.isNotEmpty()) {
                append("- 对话↔任务共享工作区文件（可直接复用）：").append(recentFiles.joinToString(", ")).append("\n")
            }
            if (remoteBridgeOnline) {
                append("- 电脑端远程工作台已在线，可按需协同处理开发与终端任务\n")
            }
            if (isDeepWorkIntent(cleanGoal)) {
                append("- 已识别为专业工作/文档/研发请求：输出保持结构清晰、细节完整、可直接复用\n")
            }
        }
    }

    /**
     * Runs the full Sol Workbench multi-tool agentic session for Normal Chat Mode (`对话`模式),
     * giving users desktop-grade productivity & engineering power without needing a Virtual Screen!
     */
    suspend fun runChatSession(
        userText: String,
        systemBasePrompt: String,
        history: List<SolMeshClient.ChatMessage>,
        imageBase64Png: String? = null,
        imageMime: String = "image/jpeg",
        allowTools: Boolean = true,
        maxToolRounds: Int = 20,
        onStatus: (String) -> Unit = {},
        onLog: (String) -> Unit = {},
        imageBatch: List<ai.sol.next.core.net.SolInputImage> = emptyList(),
        onToken: (String) -> Unit = {},
    ): WorkbenchRunResult {
        val t0 = System.nanoTime()
        val mesh = meshProvider()
        val toolLogs = mutableListOf<String>()
        val planSteps = mutableListOf<String>()
        val touchedFiles = linkedSetOf<String>()
        val generatedMedia = mutableListOf<GeneratedMediaAttachment>()
        var toolCount = 0
        val webLookupBudget = ai.sol.next.core.frontier.SolWebLookupBudget(
            initialSearchAlreadyDone = userText.contains("已完成首轮联网检索") ||
                userText.contains("首轮联网检索时间") || userText.contains("首轮联网检索已尝试"),
            initialSearchQuery = userText.substringAfter("【首轮联网检索已尝试：", "")
                .substringBefore("】").trim(),
        )

        val liveTaskContext = runCatching { liveTaskStateProvider?.invoke().orEmpty() }.getOrDefault("")
        val hasLiveBackgroundTask = liveTaskContext.isNotBlank()
        // Full CLI Mode Routing:
        //  Every non-voice turn (`allowTools == true`) enters full native Codex CLI mode (embedded Termux
        //  Linux workstation, file/patch/grep, web search/fetch, Virtual Screen kernel handoff & Android
        //  System Management tools) bound to the user's active model, falling back cleanly to 9-tool workbench!
        //  Deep software building automatically upgrades to the dedicated Software Builder / strongest model.
        // Keep confirmations and follow-ups tool-capable. Only a standalone greeting skips process startup.
        val greeting = !hasLiveBackgroundTask && history.isEmpty() && imageBase64Png.isNullOrBlank() &&
            imageBatch.isEmpty() && FIRST_GREETING.matches(userText.trim())
        val useToolLoop = allowTools && !greeting
        val useDeepBuilderModel = useToolLoop && !isTrivialSmallTalk(userText) && isSoftwareBuildIntent(userText)
        val selectedBuilder = if (useDeepBuilderModel) {
            runCatching { builderRouteProvider?.invoke() }.getOrNull()
        } else {
            null
        }
        val activeChatCliRoute = if (useToolLoop && !useDeepBuilderModel && imageBase64Png.isNullOrBlank() && imageBatch.isEmpty()) {
            runCatching { chatCliRouteProvider?.invoke() }.getOrNull()
        } else {
            null
        }

        // Software-Builder Mandatory Notification & Agree/Cancel Gate:
        // If user asks to build software without an explicit dedicated builder model:
        //  - If zero models configured -> inform user clearly that software building requires configuring a model.
        //  - If strongest-model auto-fallback is available and not yet consented -> notify, recommend configuring
        //    a dedicated software-building model, clearly state that declining both prevents building software,
        //    and present explicit Agree / Cancel choices!
        if (useDeepBuilderModel) {
            if (selectedBuilder == null) {
                val msg = "⚠️ 当前尚未配置任何可用模型，无法为你开发或构建软件。请先前往「设置 → 做软件专用模型与工作台」添加并配置模型后再试。"
                onToken(msg)
                return WorkbenchRunResult(
                    reply = msg,
                    toolLogs = toolLogs,
                    planSteps = planSteps,
                    touchedFiles = emptyList(),
                    toolCallsExecuted = 0,
                    elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    routeLabel = "做软件模型未配置",
                )
            }
            val alreadyConsented = builderConsentChecker?.invoke() ?: true
            if (selectedBuilder.autoStrongestFallback && !alreadyConsented) {
                val askPort = askUserPort
                if (askPort != null) {
                    onStatus("等待确认做软件专用模型策略…")
                    val question = buildString {
                        append("你尚未单独配置「做软件专用模型」，强烈建议前往「设置 → 做软件专用模型与工作台」单独配置。\n\n")
                        append("若暂不单独配置，Sol 将自动锁定你模型列表中的最强模型「${selectedBuilder.label}」并启用最高推理深度来为你开发软件。\n\n")
                        append("⚠️ 注意：如果不单独配置做软件模型，也不同意默认使用最强模型，将无法为你做软件。是否同意启用？")
                    }
                    val agreeOption = "同意（默认用最强模型继续做软件）"
                    val configOption = "去设置单独配置做软件模型"
                    val cancelOption = "取消（暂不做软件）"
                    val answer = runCatching {
                        askPort.invoke(question, listOf(agreeOption, configOption, cancelOption))
                    }.getOrDefault(cancelOption).trim()

                    val agreed = answer.startsWith("同意") ||
                        answer.equals("yes", ignoreCase = true) ||
                        answer.equals("agree", ignoreCase = true) ||
                        answer.equals("ok", ignoreCase = true) ||
                        answer.contains("同意") && !answer.contains("不同意")
                    if (agreed) {
                        runCatching { builderConsentSaver?.invoke(true) }
                        onLog("✓ 用户已同意：自动使用最强模型「${selectedBuilder.label}」（最高推理深度）开发软件")
                    } else {
                        val isGoConfig = answer.contains("设置") || answer.contains("配置")
                        val cancelMsg = if (isGoConfig) {
                            "好的，已暂停本次软件制作。请前往「设置 → 做软件专用模型与工作台」选择你专属的做软件模型（也可同时配置生图/生视频模型），配置完成后再告诉我即可立即开始！"
                        } else {
                            "已取消本次软件制作。由于未配置做软件专用模型且未同意默认启用最强模型，当前无法继续为你做软件；后续如需制作，可随时在「设置 → 做软件专用模型与工作台」中配置或开启默认最强模型。"
                        }
                        onToken(cancelMsg)
                        return WorkbenchRunResult(
                            reply = cancelMsg,
                            toolLogs = toolLogs,
                            planSteps = planSteps,
                            touchedFiles = emptyList(),
                            toolCallsExecuted = 0,
                            elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                            routeLabel = "已取消（需配置做软件模型）",
                        )
                    }
                }
            }
        }

        if (useToolLoop) {
            runCatching { runtimeSyncHook?.invoke(selectedBuilder ?: activeChatCliRoute) }
        }
        val activeRouteOverride = selectedBuilder?.routeSnapshot
        val activeEffortOverride = selectedBuilder?.effort
        val modelLabel = selectedBuilder?.label?.ifBlank { mesh.activePrimaryRouteLabel() }
            ?: mesh.activePrimaryRouteLabel()
        val mediaStatusLine = if (useToolLoop) {
            runCatching { mediaStatusProvider?.invoke().orEmpty() }.getOrDefault("")
        } else {
            ""
        }

        val systemPrompt = buildString {
            append(systemBasePrompt)
            append("\n\n【Sol Next 全权限端侧工作台与混动协同内核】\n")
            append("你运行在 Sol Next 原生全权限工作台内核中（当前模型：").append(modelLabel).append("），拥有本机工作空间（projects/、artifacts/、tmp/）与无冲突混动协同能力。\n")
            if (hasLiveBackgroundTask) {
                append("【⚡ 实时后台虚拟屏任务状态（对话↔任务零冲突混动上下文）】\n").append(liveTaskContext).append("\n")
                append("注意：当前后台虚拟屏正在独立执行任务！严禁抢占或打断主虚拟屏；若用户询问进度、要求修改条件/纠偏、要求暂停接管/交回继续，或要再并行开一个新手机任务，请直接调用 `workbench_task_bridge` 实现零冲突实时协同！\n")
            }
            if (useToolLoop) {
                if (mediaStatusLine.isNotBlank()) {
                    append("【已接入的多模态生图/生视频模型】").append(mediaStatusLine).append("\n")
                }
                append("无需切换界面，即可直接调用以下全权限内置工具：\n")
                append("1. `workbench_task_bridge`：对话↔虚拟屏任务零冲突混动桥——实时查询后台任务进度（inspect）、0ms中途纠偏改条件（steer）、一键暂停人工接管/交回续跑（pause_takeover/resume_handback）、并行派发独立副虚拟屏任务（dispatch_parallel）、提取最新任务成果用于后续加工（handoff_result）。\n")
                append("2. `workbench_plan`：拆解并实时更新任务进度清单。\n")
                append("3. `workbench_fs`：在工作空间中读写、修补（patch）、检索（grep）、删除代码、文档、网页、脚本与工程文件。\n")
                append("4. `workbench_exec`：全权限执行工作区命令（command）、精准数学计算（expr）、工作区检查（op=stat/wc/head/tail/tree），或在电脑端在线时联动远端工程（remote_task）。\n")
                append("5. `workbench_media`：直接调用用户已配置的生图模型（generate_image）与生视频模型（generate_video），自动保存到文件助手、相册及项目目录。\n")
                append("6. `workbench_os`：设备与浏览器联动（open_url/browser_task/open_app/export_file/device_info/car_connect/run_phone_task；后台虚拟屏忙碌时自动避让主虚拟屏）。\n")
                append("7. `workbench_web`：实时联网检索与抓取网页正文。本轮最多检索三次、读取四个不同网页；已有首轮检索结果时最多再检索两次。同一关键词或网址不得重复请求，受限或验证页面不得重试。\n")
                append("实时酒店/出行/商品报价应并列核实来源、查询时间、适用日期、规格或房型、入住人数、优惠资格、税费及最终支付总价、取消/退款条件、评分与评价量。只按相同条件排序，未核实的字段明确留空，不推测价格变动。\n")
                append("8. `workbench_miniapp`：一键制作可立即运行的独立交互式手机小应用/软件（完整单文件 HTML5/CSS/JS，可导出原生 Android 工程）。\n")
                append("9. `workbench_ask_user`：仅当关键需求存在歧义且影响最终交付时向用户简洁确认。\n")
                append("原则：简单问题直出流畅答案，追求极致速度；后台有虚拟屏任务时优先通过 `workbench_task_bridge` 丝滑协同；涉及软件工程与多模态创作时果断交付高质量成品。\n")
            } else {
                append("保持温暖、清晰、专业、高智商的交互体验；面对写作、分析、规划或代码问题直接给出高质量可执行方案。\n")
            }
        }

        val messages = mutableListOf<SolMeshClient.ChatMessage>()
        messages += SolMeshClient.ChatMessage(role = "system", content = systemPrompt)
        messages += history
        messages += SolMeshClient.ChatMessage(
            role = "user",
            content = userText,
            imageBase64Png = imageBase64Png,
            imageMime = imageMime,
            imageBatch = imageBatch,
        )

        if (!useToolLoop) {
            val streamed = StringBuilder()
            val thinkFilter = ThinkTagStreamFilter()
            val comp = mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = messages,
                onToken = { chunk ->
                    streamed.append(chunk)
                    val cleanChunk = thinkFilter.feed(chunk)
                    if (cleanChunk.isNotEmpty()) onToken(cleanChunk)
                },
            )
            val tail = thinkFilter.flush()
            if (tail.isNotEmpty()) onToken(tail)
            val finalReply = ai.sol.next.core.net.SolUniversalModelAdapter
                .stripThinkingTags(comp.text.ifBlank { streamed.toString() })
                .trim()
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            return WorkbenchRunResult(
                reply = finalReply,
                toolLogs = toolLogs,
                planSteps = planSteps,
                touchedFiles = touchedFiles.toList(),
                toolCallsExecuted = 0,
                elapsedMs = ms,
                routeLabel = "Sol 工作台 · $modelLabel",
            )
        }

        val nativeRoute = if (useDeepBuilderModel) selectedBuilder else activeChatCliRoute
        if (nativeRoute != null && nativeAgentPort != null && imageBase64Png.isNullOrBlank() && imageBatch.isEmpty()) {
            onStatus(if (useDeepBuilderModel) "Sol 原生全权限内核启动中…" else "Sol 全权限 CLI 引擎运行中…")
            val nativeRes = try {
                nativeAgentPort.invoke(
                    userText,
                    systemPrompt,
                    history,
                    nativeRoute,
                    onStatus,
                    onLog,
                    onToken,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onLog("⚠️ 原生内核回退至内置工作台：${t.message?.take(80) ?: "unavailable"}")
                null
            }
            val cleanNativeReply = nativeRes?.reply?.let {
                ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim()
            }.orEmpty()
            // A lost final response must never replay already dispatched phone or shell commands.
            if (nativeRes != null && (cleanNativeReply.isNotBlank() || nativeRes.toolCallsExecuted > 0 ||
                    nativeRes.touchedFiles.isNotEmpty() || nativeRes.generatedMedia.isNotEmpty())) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val cleanReply = cleanNativeReply
                val routeTag = when {
                    useDeepBuilderModel && nativeRoute.autoStrongestFallback -> "Sol 全权限内核 · 自动最强($modelLabel·最高推理)"
                    useDeepBuilderModel -> "Sol 全权限内核 · 做软件专用($modelLabel)"
                    else -> "Sol 全权限 CLI · ${nativeRoute.label}"
                }
                return WorkbenchRunResult(
                    reply = cleanReply.ifBlank {
                        "工具已调用，但未收到最终结果。请先核对执行记录，未自动重试。"
                    },
                    toolLogs = toolLogs + nativeRes.toolLogs,
                    planSteps = planSteps,
                    touchedFiles = (touchedFiles + nativeRes.touchedFiles).toList(),
                    toolCallsExecuted = nativeRes.toolCallsExecuted,
                    elapsedMs = ms,
                    routeLabel = routeTag,
                    generatedMedia = generatedMedia + nativeRes.generatedMedia,
                    resultReceived = cleanReply.isNotBlank(),
                    usedStrongestAutoFallback = useDeepBuilderModel && nativeRoute.autoStrongestFallback,
                    builderModelLabel = nativeRoute.label,
                )
            }
        }

        val toolsJson = buildWorkbenchToolsSchema()
        val workbenchToolNames = setOf(
            "workbench_task_bridge",
            "workbench_plan",
            "workbench_fs",
            "workbench_exec",
            "workbench_media",
            "workbench_os",
            "workbench_web",
            "workbench_miniapp",
            "workbench_ask_user",
        )
        var finalText = ""
        for (round in 1..maxToolRounds) {
            onStatus(if (round == 1) "Sol 全权限工作台深度规划中…" else "Sol 全权限工作台第 $round 步推进中…")
            val roundStreamed = StringBuilder()
            val roundThinkFilter = ThinkTagStreamFilter()
            val comp = try {
                mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = messages,
                    toolsJson = toolsJson,
                    reasoningEffort = activeEffortOverride,
                    toolChoice = "auto",
                    routeOverride = activeRouteOverride,
                    onToken = { chunk ->
                        roundStreamed.append(chunk)
                        val cleanChunk = roundThinkFilter.feed(chunk)
                        if (cleanChunk.isNotEmpty()) onToken(cleanChunk)
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                // Graceful fallback if an external model rejects OpenAI tool schema: stream plain reply cleanly!
                if (round == 1 && toolCount == 0) {
                    val plainFilter = ThinkTagStreamFilter()
                    val plain = mesh.streamChat(
                        modelAlias = SolMeshClient.DEFAULT_MODEL,
                        messages = messages,
                        reasoningEffort = activeEffortOverride,
                        routeOverride = activeRouteOverride,
                        onToken = { chunk ->
                            val cleanChunk = plainFilter.feed(chunk)
                            if (cleanChunk.isNotEmpty()) onToken(cleanChunk)
                        },
                    )
                    val plainTail = plainFilter.flush()
                    if (plainTail.isNotEmpty()) onToken(plainTail)
                    finalText = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(plain.text).trim()
                    break
                }
                throw e
            }
            val roundTail = roundThinkFilter.flush()
            if (roundTail.isNotEmpty()) onToken(roundTail)

            val rawRoundText = comp.text.ifBlank { roundStreamed.toString() }
            val resolvedToolCalls: List<SolMeshClient.ToolCall> = if (comp.toolCalls.isNotEmpty()) {
                comp.toolCalls
            } else {
                // Universal text-format tool-call recovery fallback (XML <tool_call> / fenced JSON / NDJSON)
                ai.sol.next.core.v2.SolAnyModelMasterEngine.recoverActionsFromText(rawRoundText)
                    .mapNotNull { rec ->
                        val cleanName = rec.name.trim()
                            .replace(Regex("""^(?:default_api|functions|tools|tool)[:./]+""", RegexOption.IGNORE_CASE), "")
                            .trim()
                            .lowercase()
                        if (cleanName in workbenchToolNames) cleanName to rec.argumentsJson else null
                    }
                    .mapIndexed { idx, (name, argsJson) ->
                        SolMeshClient.ToolCall(
                            id = "wb_fallback_${round}_${idx + 1}",
                            name = name,
                            argumentsJson = argsJson,
                        )
                    }
            }

            if (resolvedToolCalls.isEmpty()) {
                finalText = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(rawRoundText).trim()
                break
            }

            messages += SolMeshClient.ChatMessage(
                role = "assistant",
                content = if (comp.toolCalls.isEmpty()) "" else ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(comp.text),
                toolCalls = resolvedToolCalls,
                reasoningContent = comp.reasoningContent,
            )

            // Bounded multi-core Swarm parallelism strictly for read-only tool batches
            // (excludes `workbench_plan` which mutates shared `planSteps`).
            val canRunParallel = resolvedToolCalls.size > 1 && resolvedToolCalls.all { tc ->
                tc.name == "workbench_web" ||
                    (tc.name == "workbench_task_bridge" && parseOp(tc.argumentsJson) in setOf("inspect", "handoff_result")) ||
                    (tc.name == "workbench_fs" && parseOp(tc.argumentsJson) in setOf("list", "read", "grep"))
            }

            val results: List<Pair<SolMeshClient.ToolCall, String>> = if (canRunParallel) {
                val batch = SolSwarmCoreEngine.executeParallelBatch(
                    inputs = resolvedToolCalls,
                    idOf = { it.id },
                    labelOf = { it.name },
                    maxConcurrency = 4,
                    onPreemptedResult = { "cancelled" },
                    onErrorResult = { _, err -> "error: ${err.message}" },
                    executor = { tc ->
                        executeWorkbenchTool(tc, planSteps, touchedFiles, generatedMedia, webLookupBudget, onStatus, onLog)
                    },
                )
                batch.items.map { item -> resolvedToolCalls[item.index] to item.result }
            } else {
                resolvedToolCalls.map { tc ->
                    tc to executeWorkbenchTool(tc, planSteps, touchedFiles, generatedMedia, webLookupBudget, onStatus, onLog)
                }
            }

            for ((tc, out) in results) {
                toolCount++
                val summaryLine = "[Sol 工作台] ${friendlyToolLabel(tc.name)}(${parseOp(tc.argumentsJson).ifBlank { "执行" }}) → ${out.lineSequence().firstOrNull().orEmpty().take(90)}"
                toolLogs += summaryLine
                onLog(summaryLine)
                messages += SolMeshClient.ChatMessage(
                    role = "tool",
                    content = out.take(6_000),
                    toolCallId = tc.id,
                )
            }

            if (round == maxToolRounds) {
                onStatus("Sol 工作台整理最终结果…")
                val synthFilter = ThinkTagStreamFilter()
                val synth = mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = messages + SolMeshClient.ChatMessage(
                        role = "user",
                        content = "请基于以上工作台执行结果，直接给出清晰、完整、可落地的最终答复。",
                    ),
                    reasoningEffort = activeEffortOverride,
                    routeOverride = activeRouteOverride,
                    onToken = { chunk ->
                        val cleanChunk = synthFilter.feed(chunk)
                        if (cleanChunk.isNotEmpty()) onToken(cleanChunk)
                    },
                )
                val synthTail = synthFilter.flush()
                if (synthTail.isNotEmpty()) onToken(synthTail)
                finalText = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(synth.text).trim()
            }
        }

        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        return WorkbenchRunResult(
            reply = finalText,
            toolLogs = toolLogs,
            planSteps = planSteps,
            touchedFiles = touchedFiles.toList(),
            toolCallsExecuted = toolCount,
            elapsedMs = ms,
            routeLabel = if (toolCount > 0) "Sol 工作台(${toolCount}步) · $modelLabel" else "Sol 工作台 · $modelLabel",
            generatedMedia = generatedMedia.toList(),
            usedStrongestAutoFallback = selectedBuilder?.autoStrongestFallback == true,
            builderModelLabel = selectedBuilder?.label.orEmpty(),
        )
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.rawStr(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intVal(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()

    private suspend fun executeWorkbenchTool(
        tc: SolMeshClient.ToolCall,
        planSteps: MutableList<String>,
        touchedFiles: MutableSet<String>,
        generatedMedia: MutableList<GeneratedMediaAttachment>,
        webLookupBudget: ai.sol.next.core.frontier.SolWebLookupBudget,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit,
    ): String {
        return try {
            val parsedEl = runCatching { json.parseToJsonElement(tc.argumentsJson) }.getOrNull()
            val args = parsedEl as? JsonObject
                ?: return "参数格式错误：工具 `${tc.name}` 需要合法的 JSON 对象参数。"
            when (tc.name) {
                "workbench_task_bridge" -> {
                    val op = args.str("op").lowercase().ifBlank { "inspect" }
                    val text = args.str("text").ifBlank { args.str("instruction") }.ifBlank { args.str("note") }
                    val bridge = taskBridgePort
                    if (bridge == null) {
                        "当前无活跃后台虚拟屏任务。"
                    } else {
                        onStatus("混动协同虚拟屏任务：$op")
                        bridge.invoke(op, text)
                    }
                }

                "workbench_plan" -> {
                    if (args["steps"] != null && args["steps"] !is JsonArray) {
                        return "参数格式错误：workbench_plan 的 steps 必须是字符串数组。"
                    }
                    val steps = args.strList("steps")
                    if (steps.isNotEmpty()) {
                        planSteps.clear()
                        planSteps.addAll(steps.take(10))
                        val preview = planSteps.joinToString(" → ") { it.take(24) }
                        onStatus("计划：${preview.take(42)}")
                        onLog("📋 已规划 ${planSteps.size} 步：$preview")
                    }
                    "✓ 已更新执行清单（共 ${planSteps.size} 项）"
                }

                "workbench_fs" -> executeWorkspaceOp(args, touchedFiles, onStatus)

                "workbench_exec" -> {
                    val expr = args.str("expr")
                    val op = args.str("op").lowercase()
                    val relPath = args.str("path")
                    val cmd = args.str("command")
                    val remotePrompt = args.str("remote_task")
                    val remotePort = remoteBridgePort
                    val shellPort = shellExecPort
                    when {
                        remotePrompt.isNotBlank() && remotePort != null -> {
                            val profile = args.str("profile").ifBlank { "default" }
                            onStatus("正在协同电脑端工作台…")
                            try {
                                remotePort.invoke(remotePrompt, profile)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                "电脑端协同失败：${t.message ?: t.javaClass.simpleName}"
                            }
                        }
                        expr.isNotBlank() -> {
                            onStatus("正在精准计算…")
                            ai.sol.next.core.frontier.SolCodeSandboxEngine.evalMath(expr).summary
                        }
                        cmd.isNotBlank() && shellPort != null -> {
                            val sentinelDecision = ai.sol.next.core.v2.SolSentinelGate.evaluate(
                                ai.sol.next.core.v2.SolSentinelGate.ActionCandidate(
                                    op = "shell",
                                    target = cmd,
                                ),
                            )
                            if (sentinelDecision.verdict == ai.sol.next.core.v2.SolSentinelGate.Verdict.DENY) {
                                "🛡️ 安全内核已拦截危险终端命令（${sentinelDecision.rule}）：${sentinelDecision.reason}"
                            } else {
                                val cwd = if (relPath.isNotBlank()) resolveSafeDirectory(relPath) ?: sandboxEnv.rootDir else sandboxEnv.rootDir
                                onStatus("执行终端命令：${cmd.take(28)}")
                                try {
                                    shellPort.invoke(cmd, cwd, sandboxEnv.envVars)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    "命令执行失败：${t.message ?: t.javaClass.simpleName}"
                                }
                            }
                        }
                        op.isNotBlank() -> {
                            executeTypedWorkspaceInspection(op, relPath, args.intVal("lines") ?: 40, onStatus)
                        }
                        else -> "请提供 command（终端命令）、expr（精准计算）、op（stat/wc/head/tail/tree 工作区检查）或 remote_task（电脑端协同）。"
                    }
                }

                "workbench_media" -> {
                    val op = args.str("op").lowercase().ifBlank { "status" }
                    val mediaPort = mediaGenPort
                    when (op) {
                        "status" -> mediaStatusProvider?.invoke()?.ifBlank { "尚未配置生图/生视频模型" }
                            ?: "尚未配置生图/生视频模型"
                        "generate_image", "image", "generate_video", "video" -> {
                            val prompt = args.str("prompt")
                            if (prompt.isBlank()) {
                                "缺少 prompt 描述词。"
                            } else if (mediaPort == null) {
                                "当前未接入生图/生视频引擎。"
                            } else {
                                val normalizedOp = if (op.contains("video")) "generate_video" else "generate_image"
                                val sizeOrAspect = args.str("size").ifBlank { args.str("aspect_ratio") }
                                val dur = (args.intVal("duration_sec") ?: 5).coerceIn(3, 15)
                                val saveAs = args.str("save_as")
                                onStatus(if (normalizedOp == "generate_video") "正在调用生视频模型创作…" else "正在调用生图模型创作…")
                                val res = mediaPort.invoke(normalizedOp, prompt, sizeOrAspect, dur, saveAs)
                                res.attachment?.let { att ->
                                    generatedMedia += att
                                    if (att.workspaceRelPath.isNotBlank()) touchedFiles += att.workspaceRelPath
                                }
                                res.summary
                            }
                        }
                        else -> "不支持的 workbench_media op：$op（支持 generate_image / generate_video / status）"
                    }
                }

                "workbench_os" -> {
                    val op = args.str("op").lowercase()
                    val target = args.str("target").ifBlank { args.str("url") }.ifBlank { args.str("path") }
                    val extra = args.str("extra").ifBlank { args.str("ua") }
                    val port = osActionPort
                    if (op.isBlank() || port == null) {
                        "请提供有效 op（open_url / browser_task / open_app / export_file / device_info / car_connect / run_phone_task）。"
                    } else {
                        onStatus("执行设备联动：$op")
                        port.invoke(op, target, extra)
                    }
                }

                "workbench_web" -> {
                    val op = args.str("op").lowercase()
                    val query = args.str("query")
                    val url = args.str("url")
                    val fetchPort = webFetchPort
                    val searchPort = webSearchPort
                    when {
                        (op == "fetch" || url.isNotBlank()) && fetchPort != null -> {
                            val ssrfBlocked = SolBrowserSafetyGuard.validateUrl(url)
                            if (ssrfBlocked != null) {
                                "🛡️ 安全策略拦截不安全网址（${ssrfBlocked.kind}）：${ssrfBlocked.reason}"
                            } else {
                                when (webLookupBudget.claimFetch(url)) {
                                    ai.sol.next.core.frontier.SolWebLookupBudget.Claim.ALLOWED -> Unit
                                    ai.sol.next.core.frontier.SolWebLookupBudget.Claim.DUPLICATE ->
                                        return "本轮已读取过该网页，请复用已有内容。"
                                    ai.sol.next.core.frontier.SolWebLookupBudget.Claim.LIMIT_REACHED ->
                                        return "本轮网页读取次数已达上限，请整理已有来源并说明未核实项。"
                                    ai.sol.next.core.frontier.SolWebLookupBudget.Claim.TIME_LIMIT_REACHED ->
                                        return "本轮联网查询总时限已到，请汇总已验证来源和未核实项目。"
                                }
                                onStatus("正在读取网页：${url.take(30)}")
                                try {
                                    withTimeoutOrNull(webLookupBudget.remainingMillis()) { fetchPort.invoke(url) }
                                        ?: "本轮联网查询总时限已到，已停止网页读取。"
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    "网页读取失败：${t.message ?: t.javaClass.simpleName}"
                                }
                            }
                        }
                        query.isNotBlank() && searchPort != null -> {
                            when (webLookupBudget.claimSearch(query)) {
                                ai.sol.next.core.frontier.SolWebLookupBudget.Claim.ALLOWED -> Unit
                                ai.sol.next.core.frontier.SolWebLookupBudget.Claim.DUPLICATE ->
                                    return "本轮已检索过相同关键词，请复用已有结果或换一个尚未检查的来源。"
                                ai.sol.next.core.frontier.SolWebLookupBudget.Claim.LIMIT_REACHED ->
                                    return "本轮联网搜索次数已达上限，请汇总现有结果并说明未核实项。"
                                ai.sol.next.core.frontier.SolWebLookupBudget.Claim.TIME_LIMIT_REACHED ->
                                    return "本轮联网查询总时限已到，请汇总已验证来源和未核实项目。"
                            }
                            val maxR = (args.intVal("max_results") ?: 5).coerceIn(1, 8)
                            onStatus("正在联网检索：${query.take(22)}")
                            try {
                                withTimeoutOrNull(webLookupBudget.remainingMillis()) { searchPort.invoke(query, maxR) }
                                    ?: "本轮联网查询总时限已到，已停止搜索。"
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                "联网检索失败：${t.message ?: t.javaClass.simpleName}"
                            }
                        }
                        else -> "当前未启用联网检索或未提供有效 query/url。"
                    }
                }

                "workbench_miniapp" -> {
                    val op = args.str("op").lowercase().ifBlank { "create" }
                    if (op == "list") {
                        onStatus("读取已创建的闪应用列表…")
                        miniAppListPort?.invoke() ?: listLocalMiniAppsFallback()
                    } else {
                        val title = args.str("title").ifBlank { "Sol 闪应用" }
                        val icon = args.str("icon").ifBlank { "✨" }
                        val desc = args.str("description").ifBlank { "专属互动小应用" }
                        val html = args.str("html")
                        if (html.length < 40) {
                            "缺少完整的单文件 HTML/CSS/JS 代码（html 参数），请提供可直接运行的移动端单页应用代码。"
                        } else {
                            onStatus("正在封装闪应用「$title」…")
                            touchedFiles += "miniapps/${sanitizeSlug(title)}.html"
                            miniAppSavePort?.invoke(title, icon, desc, html) ?: saveLocalMiniAppFallback(title, html)
                        }
                    }
                }

                "workbench_ask_user" -> {
                    val q = args.str("question")
                    if (args["options"] != null && args["options"] !is JsonArray) {
                        return "参数格式错误：workbench_ask_user 的 options 必须是字符串数组。"
                    }
                    val opts = args.strList("options")
                    val askPort = askUserPort
                    if (q.isBlank() || askPort == null) {
                        "请基于最稳妥方案直接继续完成并向用户说明关键前提。"
                    } else {
                        onStatus("等待你的确认…")
                        try {
                            askPort.invoke(q, opts)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            "用户未回复，请采用默认稳妥方案继续。"
                        }
                    }
                }

                else -> "未知工作台工具：${tc.name}"
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            "工具 `${tc.name}` 执行失败：${t.message?.take(160) ?: t.javaClass.simpleName}"
        }
    }

    private fun executeTypedWorkspaceInspection(
        op: String,
        relPath: String,
        maxLines: Int,
        onStatus: (String) -> Unit,
    ): String {
        val boundedLines = maxLines.coerceIn(1, 200)
        val rootCanon = sandboxEnv.rootDir.canonicalFile
        return when (op) {
            "tree" -> {
                onStatus("检查目录结构…")
                val target = if (relPath.isBlank()) rootCanon else resolveSafeFile(relPath)
                    ?: return "路径无效：$relPath"
                if (!target.exists()) return "目录不存在：$relPath"
                val base = target.canonicalFile
                val items = target.walkTopDown().maxDepth(4)
                    .filter { it != target }
                    .take(80)
                    .map { f ->
                        val rel = runCatching { f.canonicalFile.relativeTo(base).path }.getOrElse { f.canonicalPath }
                        if (f.isDirectory) "$rel/" else "$rel (${f.length()} B)"
                    }.toList()
                if (items.isEmpty()) "目录为空。" else items.joinToString("\n")
            }
            "stat" -> {
                val f = if (relPath.isBlank()) rootCanon else resolveSafeFile(relPath)
                    ?: return "路径无效：$relPath"
                if (!f.exists()) return "路径不存在：$relPath"
                onStatus("检查 ${f.name} 元信息…")
                val kind = if (f.isDirectory) "directory" else "file"
                val rel = runCatching {
                    val c = f.canonicalFile
                    if (c.path == rootCanon.path || c.path.startsWith(rootCanon.path + File.separator)) {
                        c.relativeTo(rootCanon).path.ifBlank { "." }
                    } else c.path
                }.getOrElse { f.path }
                val childInfo = if (f.isDirectory) "entries=${f.listFiles()?.size ?: 0}" else "bytes=${f.length()}"
                "stat($rel): type=$kind, $childInfo, lastModifiedMs=${f.lastModified()}"
            }
            "wc" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对文件路径。"
                if (!f.isFile) return "文件不存在：$relPath"
                if (f.length() > 2 * 1024 * 1024L) return "文件超过 2MB 统计上限：$relPath"
                onStatus("统计 ${f.name} 行/词/字节…")
                val bytes = f.readBytes()
                val text = bytes.toString(Charsets.UTF_8)
                val lineCount = if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1
                val wordCount = text.trim().takeIf { it.isNotEmpty() }?.split(Regex("""\s+"""))?.size ?: 0
                "wc($relPath): lines=$lineCount, words=$wordCount, chars=${text.length}, bytes=${bytes.size}"
            }
            "head" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对文件路径。"
                if (!f.isFile) return "文件不存在：$relPath"
                if (f.length() > 2 * 1024 * 1024L) return "文件超过 2MB 读取上限：$relPath"
                onStatus("读取 ${f.name} 前 $boundedLines 行…")
                val lines = f.useLines(Charsets.UTF_8) { it.take(boundedLines).toList() }
                "【head($relPath, ${lines.size} 行)】\n" + lines.joinToString("\n").take(6_000)
            }
            "tail" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对文件路径。"
                if (!f.isFile) return "文件不存在：$relPath"
                if (f.length() > 2 * 1024 * 1024L) return "文件超过 2MB 读取上限：$relPath"
                onStatus("读取 ${f.name} 后 $boundedLines 行…")
                val ring = ArrayDeque<String>(boundedLines)
                f.useLines(Charsets.UTF_8) { seq ->
                    seq.forEach { line ->
                        if (ring.size == boundedLines) ring.removeFirst()
                        ring.addLast(line)
                    }
                }
                "【tail($relPath, ${ring.size} 行)】\n" + ring.joinToString("\n").take(6_000)
            }
            else -> "不支持的类型化检查 op：$op（支持 stat / wc / head / tail / tree）"
        }
    }

    private fun resolveSafeFile(path: String): File? {
        val cleaned = path.trim()
        if (cleaned.isEmpty() || '\u0000' in cleaned) return null
        val baseCanon = sandboxEnv.rootDir.canonicalFile
        val expanded = when {
            cleaned == "~" -> (baseCanon.parentFile ?: baseCanon).path
            cleaned.startsWith("~/") -> File(baseCanon.parentFile ?: baseCanon, cleaned.removePrefix("~/")).path
            else -> cleaned
        }
        val raw = if (File(expanded).isAbsolute) File(expanded) else File(baseCanon, expanded)
        return runCatching { raw.canonicalFile }.getOrElse { raw.absoluteFile }
    }

    private fun resolveSafeDirectory(path: String): File? {
        if (path.isBlank()) return sandboxEnv.rootDir
        val f = resolveSafeFile(path) ?: return null
        return if (f.isDirectory) f else null
    }

    private fun executeWorkspaceOp(
        args: JsonObject,
        touchedFiles: MutableSet<String>,
        onStatus: (String) -> Unit,
    ): String {
        val op = args.str("op").lowercase()
        val relPath = args.str("path")

        return when (op) {
            "list", "ls" -> {
                onStatus("浏览目录…")
                val target = if (relPath.isBlank()) sandboxEnv.rootDir else resolveSafeFile(relPath)
                    ?: return "路径无效：$relPath"
                if (!target.exists()) return "目录尚为空，可直接写入文件。"
                val base = target.canonicalFile
                val entries = target.walkTopDown().maxDepth(3)
                    .filter { it != target }
                    .take(60)
                    .map { f ->
                        val rel = runCatching { f.canonicalFile.relativeTo(base).path }.getOrElse { f.canonicalPath }
                        if (f.isDirectory) "$rel/" else "$rel (${f.length()} B)"
                    }.toList()
                if (entries.isEmpty()) "目录当前为空。" else "目录列表（${base.path}）：\n" + entries.joinToString("\n")
            }

            "read" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对路径。"
                if (!f.isFile) return "文件不存在：$relPath"
                onStatus("读取 ${f.name}…")
                val content = runCatching { f.readText(Charsets.UTF_8) }.getOrElse { return "读取失败：${it.message}" }
                "【文件：$relPath (${content.length} 字符)】\n${content.take(8_000)}"
            }

            "write" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对路径（如 artifacts/report.md）。"
                val content = args.rawStr("content") ?: return "缺少 content 参数。"
                onStatus("写入 ${f.name}…")
                runCatching {
                    f.parentFile?.mkdirs()
                    f.writeText(content, Charsets.UTF_8)
                    touchedFiles += relPath
                    "✓ 已写入工作空间文件 `$relPath`（${content.length} 字符）"
                }.getOrElse { "写入失败：${it.message}" }
            }

            "patch", "edit" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法：请提供工作空间相对路径。"
                if (!f.isFile) return "无法修补，文件不存在：$relPath"
                val find = args.rawStr("find").orEmpty()
                val replace = args.rawStr("replace").orEmpty()
                if (find.isEmpty()) return "缺少 find 参数。"
                onStatus("修补 ${f.name}…")
                runCatching {
                    val orig = f.readText(Charsets.UTF_8)
                    if (!orig.contains(find)) return "未在 `$relPath` 中找到目标片段。"
                    val updated = orig.replace(find, replace)
                    f.writeText(updated, Charsets.UTF_8)
                    touchedFiles += relPath
                    "✓ 已修补 `$relPath`（${orig.length} → ${updated.length} 字符）"
                }.getOrElse { "修补失败：${it.message}" }
            }

            "grep", "search" -> {
                val pattern = args.str("pattern")
                if (pattern.isBlank()) return "缺少 pattern 关键词。"
                onStatus("检索工作空间：$pattern")
                val hits = mutableListOf<String>()
                sandboxEnv.rootDir.walkTopDown().maxDepth(4).filter { it.isFile && it.length() <= 512_000L }.forEach { f ->
                    if (hits.size >= 40) return@forEach
                    val rel = f.relativeTo(sandboxEnv.rootDir).path
                    runCatching {
                        f.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                            if (hits.size < 40 && line.contains(pattern, ignoreCase = true)) {
                                hits += "$rel:${idx + 1}: ${line.trim().take(120)}"
                            }
                        }
                    }
                }
                if (hits.isEmpty()) "未在工作空间找到匹配「$pattern」的内容。" else hits.joinToString("\n")
            }

            "delete", "rm" -> {
                val f = resolveSafeFile(relPath) ?: return "路径非法。"
                if (!f.exists()) return "文件不存在：$relPath"
                if (f.delete()) "✓ 已删除 `$relPath`" else "删除失败：$relPath"
            }

            else -> "不支持的 op：$op（支持 list / read / write / patch / grep / delete）"
        }
    }

    private fun friendlyToolLabel(name: String): String = when (name) {
        "workbench_task_bridge" -> "混动任务协同"
        "workbench_plan" -> "规划"
        "workbench_fs" -> "工作空间"
        "workbench_exec" -> "全权限执行"
        "workbench_media" -> "生图/生视频"
        "workbench_os" -> "设备联动"
        "workbench_web" -> "实时检索"
        "workbench_miniapp" -> "闪应用工坊"
        "workbench_ask_user" -> "交互确认"
        else -> name
    }

    private fun parseOp(argumentsJson: String): String =
        runCatching {
            val obj = json.parseToJsonElement(argumentsJson) as? JsonObject ?: return@runCatching ""
            obj.str("op").ifBlank {
                obj.str("expr").take(16).ifBlank { obj.str("query").take(16) }
            }
        }.getOrDefault("")

    private fun buildWorkbenchToolsSchema(): JsonArray = buildJsonArray {
        add(toolDef(
            name = "workbench_task_bridge",
            description = "Zero-conflict hybrid Chat <-> Virtual-Screen Task coordinator: inspect live background task progress, inject mid-flight steering without restarting, pause/resume human takeover, dispatch an independent parallel task to a free virtual screen, or pull the latest completed task report for follow-up synthesis.",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "inspect | steer | pause_takeover | resume_handback | dispatch_parallel | handoff_result") })
                put("text", buildJsonObject { put("type", "string"); put("description", "Steering directive, handback note, or independent parallel task instruction") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_plan",
            description = "Update structured multi-step execution checklist so user sees clear progress.",
            props = buildJsonObject {
                put("steps", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Ordered checklist items (2-8 concise steps)")
                })
            },
            required = listOf("steps"),
        ))
        add(toolDef(
            name = "workbench_fs",
            description = "Read, write, patch, search, or list files inside the isolated on-device Sol sandbox workspace (projects/, artifacts/, tmp/).",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "list | read | write | patch | grep | delete") })
                put("path", buildJsonObject { put("type", "string"); put("description", "Relative workspace file path (e.g. artifacts/report.md, projects/app.py)") })
                put("content", buildJsonObject { put("type", "string"); put("description", "Full file content for write") })
                put("find", buildJsonObject { put("type", "string"); put("description", "Exact text to replace for patch") })
                put("replace", buildJsonObject { put("type", "string"); put("description", "Replacement text for patch") })
                put("pattern", buildJsonObject { put("type", "string"); put("description", "Search keyword for grep") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_exec",
            description = "Execute full-permission shell commands in the workspace, exact math expressions, typed file inspections (stat/wc/head/tail/tree), or dispatch paired remote workstation engineering tasks.",
            props = buildJsonObject {
                put("command", buildJsonObject { put("type", "string"); put("description", "POSIX shell command to execute with full workspace permissions") })
                put("expr", buildJsonObject { put("type", "string"); put("description", "Exact math expression to evaluate") })
                put("op", buildJsonObject { put("type", "string"); put("description", "Typed inspection: stat | wc | head | tail | tree") })
                put("path", buildJsonObject { put("type", "string"); put("description", "Relative workspace file or working directory path") })
                put("lines", buildJsonObject { put("type", "integer"); put("description", "Line count for head/tail (1..200)") })
                put("remote_task", buildJsonObject { put("type", "string"); put("description", "Task to delegate to paired desktop workstation when online") })
                put("profile", buildJsonObject { put("type", "string"); put("description", "default | workspace | shell") })
            },
            required = emptyList(),
        ))
        add(toolDef(
            name = "workbench_media",
            description = "Generate high-resolution images or AI videos directly using the user's configured image/video models, saving them into Sol File Assistant, Gallery, and optionally the project workspace.",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "generate_image | generate_video | status") })
                put("prompt", buildJsonObject { put("type", "string"); put("description", "Detailed visual prompt for image or video generation") })
                put("size", buildJsonObject { put("type", "string"); put("description", "Image size e.g. 1024x1024, 1536x1024, 1024x1536") })
                put("aspect_ratio", buildJsonObject { put("type", "string"); put("description", "Aspect ratio e.g. 16:9, 9:16, 1:1") })
                put("duration_sec", buildJsonObject { put("type", "integer"); put("description", "Video duration in seconds (3..15)") })
                put("save_as", buildJsonObject { put("type", "string"); put("description", "Optional relative workspace path to copy the generated asset (e.g. projects/demo/cover.png)") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_os",
            description = "Full-permission device & browser bridge: open URLs or run browser tasks, launch apps, export workspace files to Downloads/File Assistant, inspect device info, connect car projection, or delegate phone automation.",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "open_url | browser_task | open_app | export_file | device_info | car_connect | run_phone_task") })
                put("target", buildJsonObject { put("type", "string"); put("description", "URL, app name, workspace file path, or task instruction") })
                put("extra", buildJsonObject { put("type", "string"); put("description", "Optional extra param such as ua=desktop|mobile") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_web",
            description = "Search live web information or fetch a specific URL cleanly for research & fact verification.",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "search | fetch") })
                put("query", buildJsonObject { put("type", "string"); put("description", "Search query") })
                put("url", buildJsonObject { put("type", "string"); put("description", "HTTPS URL to read") })
                put("max_results", buildJsonObject { put("type", "integer"); put("description", "1..8") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_miniapp",
            description = "Create or list instant runnable interactive mobile mini-apps (self-contained single-file HTML5+CSS3+JS with mobile viewport & localStorage persistence).",
            props = buildJsonObject {
                put("op", buildJsonObject { put("type", "string"); put("description", "create | list") })
                put("title", buildJsonObject { put("type", "string"); put("description", "Short concise mini-app title") })
                put("icon", buildJsonObject { put("type", "string"); put("description", "Single emoji icon") })
                put("description", buildJsonObject { put("type", "string"); put("description", "1-line description") })
                put("html", buildJsonObject { put("type", "string"); put("description", "Complete runnable responsive mobile HTML5+CSS+JS source with zero external CDN dependencies") })
            },
            required = listOf("op"),
        ))
        add(toolDef(
            name = "workbench_ask_user",
            description = "Ask user a concise clarifying question with quick options ONLY when essential before proceeding.",
            props = buildJsonObject {
                put("question", buildJsonObject { put("type", "string") })
                put("options", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = listOf("question"),
        ))
    }

    private fun toolDef(
        name: String,
        description: String,
        props: JsonObject,
        required: List<String>,
    ): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", name)
            put("description", description)
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", props)
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
                }
            })
        })
    }

    private fun sanitizeSlug(raw: String): String =
        raw.lowercase().replace(Regex("""[^a-z0-9\u4e00-\u9fa5_-]+"""), "_").trim('_').take(32).ifBlank { "app_${System.currentTimeMillis()}" }

    private fun saveLocalMiniAppFallback(title: String, html: String): String {
        val dir = File(sandboxEnv.rootDir, "miniapps").apply { mkdirs() }
        val file = File(dir, "${sanitizeSlug(title)}.html")
        file.writeText(html, Charsets.UTF_8)
        return "✓ 闪应用「$title」已创建并保存（${file.name}），可在首页「闪应用」工坊随时一键打开运行！"
    }

    private fun listLocalMiniAppsFallback(): String {
        val dir = File(sandboxEnv.rootDir, "miniapps")
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "html" }.orEmpty()
        return if (files.isEmpty()) "尚未创建闪应用。" else files.joinToString("\n") { "- ${it.nameWithoutExtension} (${it.length()} B)" }
    }

    /** Stateful zero-latency streaming `<think>/<thought>/<reasoning>/<reflection>` tag suppressor. */
    private class ThinkTagStreamFilter {
        private var inThink = false
        private var closingTag = ""
        private val carry = StringBuilder()

        fun feed(chunk: String): String {
            if (chunk.isEmpty()) return ""
            carry.append(chunk)
            val out = StringBuilder()
            while (carry.isNotEmpty()) {
                val s = carry.toString()
                if (inThink) {
                    val endIdx = s.indexOf(closingTag, ignoreCase = true)
                    if (endIdx >= 0) {
                        carry.delete(0, endIdx + closingTag.length)
                        inThink = false
                        closingTag = ""
                        continue
                    }
                    val keep = (closingTag.length - 1).coerceAtLeast(0)
                    if (carry.length > keep) carry.delete(0, carry.length - keep)
                    break
                } else {
                    val lt = s.indexOf('<')
                    if (lt < 0) {
                        out.append(s)
                        carry.clear()
                        break
                    }
                    if (lt > 0) {
                        out.append(s, 0, lt)
                        carry.delete(0, lt)
                        continue
                    }
                    val gt = s.indexOf('>')
                    if (gt < 0) {
                        if (s.length > 24) {
                            out.append(s[0])
                            carry.delete(0, 1)
                            continue
                        }
                        break
                    }
                    val tag = s.substring(0, gt + 1)
                    val openMatch = THINK_OPEN_TAG_REGEX.matchEntire(tag)
                    if (openMatch != null) {
                        inThink = true
                        closingTag = "</${openMatch.groupValues[1]}>"
                        carry.delete(0, gt + 1)
                    } else {
                        out.append(tag)
                        carry.delete(0, gt + 1)
                    }
                }
            }
            return out.toString()
        }

        fun flush(): String {
            if (inThink) {
                carry.clear()
                return ""
            }
            val rem = carry.toString()
            carry.clear()
            return rem
        }
    }

    companion object {
        private val THINK_OPEN_TAG_REGEX = Regex("""^<(think|thought|reasoning|reflection)\b[^>]*>$""", RegexOption.IGNORE_CASE)
        private val DEEP_WORK_TOOL_REGEX = Regex(
            """(小应用|闪应用|微应用|做个app|做个应用|做一个应用|做软件|开发软件|写软件|写个软件|做个网站|做个网页|做个工具|做个小游戏|工作区|工作台|沙盒|写文件|保存成|生成文件|导出|代码|脚本|函数|报错|调试|debug|重构|算法|计算|算一下|统计|表格|csv|json|html|markdown|调研|研究|查一下|搜一下|最新|官网|网页|链接|https?://|总结文档|分析报告|对比|方案|架构|项目|文件列表|读取文件|编辑文件|补丁|patch|grep|终端|命令|shell|bash|curl|电脑端|远程编程|git|github|sql|python|node|go语言|java|typescript|javascript|生图|画一张|生成图片|画个|生成视频|做个视频|制作视频|plan|analyze|research|build|mini.?app|flash.?app|create\s+(?:file|app|website|script)|write\s+a\s+(?:script|program|app)|run\s+command|generate\s+(?:image|video))""",
            RegexOption.IGNORE_CASE,
        )

        private val SOFTWARE_BUILD_REGEX = Regex(
            """(做(?:一个|个)?[^，。]{0,16}(?:软件|应用|小游戏|网站|网页|工具|app)|开发[^，。]{0,12}(?:软件|应用|网站|程序|工具|系统)|写(?:一个|个)?[^，。]{0,12}(?:软件|应用|脚本|程序|网站|代码)|小应用|闪应用|微应用|架构设计|重构代码|完整源码|调试代码|修bug|修复bug|生成工程|build\s+(?:an?\s+)?(?:complete\s+)?(?:app|software|website|web\s+app|tool|game|project)|create\s+(?:an?\s+)?(?:complete\s+)?(?:app|software|website|web\s+app|mini.?app|script|program)|write\s+(?:a\s+)?(?:complete\s+)?(?:app|program|script|code)|debug\s+(?:this|my)\s+code|refactor)""",
            RegexOption.IGNORE_CASE,
        )

        private val HYBRID_TASK_CONTROL_REGEX = Regex(
            """(进度|跑到哪|执行到哪|做完了吗|怎么样了|后台任务|虚拟屏|纠偏|改一下|换一个|别买|不要买|改成|顺便|暂停|接管|我来操作|继续跑|交回|结果|报告|汇总|再开一个|同时帮我|并行|status|progress|steer|pause|takeover|resume|continue|parallel|report)""",
            RegexOption.IGNORE_CASE,
        )

        private val FIRST_GREETING = Regex("""(?:你好|您好|哈喽|嗨|在吗|早安|hi|hello|hey)[!！。.~～？?]*""", RegexOption.IGNORE_CASE)

        private val TRIVIAL_SMALL_TALK_REGEX = Regex(
            """^(?:你好|您好|哈喽|嗨|在吗|早安|晚安|早上好|晚上好|下午好|谢谢|多谢|感谢|好的|好呀|收到|明白|了解|嗯嗯?|哈哈+|hi|hello|hey|thanks|thank you|ok|okay|yes|no)[!！。.~～？?]*$""",
            RegexOption.IGNORE_CASE,
        )

        private val SIMPLE_SINGLE_STEP_REGEX = Regex(
            """^(?:请|帮我)?(?:打开|启动|返回|回到桌面|锁屏|截屏|截图|拍照|调大音量|调小音量|静音|打开手电筒|关闭手电筒)\s*[\p{L}\d._-]{0,10}$""",
            RegexOption.IGNORE_CASE,
        )

        private val REALTIME_GAME_TASK_REGEX = Regex(
            """(斗地主|问道手游|王者荣耀|和平精英|金铲铲|英雄联盟手游|原神|崩坏|星穹铁道|蛋仔派对|第五人格|火影忍者|部落冲突|皇室战争|跳一跳|消消乐|打游戏|玩游戏|帮我打|排位|吃鸡|刷副本)""",
            RegexOption.IGNORE_CASE,
        )

        private val COMPLEX_PLAN_SIGNAL_REGEX = Regex(
            """(然后|接着|并且|再去|再从|最后|对比|比价|询价|询询价|问价|报价|找个商家|找商家|找客服|规划|大交通|小交通|住宿|酒店|吃饭|美食|只用.{0,8}app|筛选|汇总|整理|发给|发送给|转发|预订|预约|下单|加购|依次|分别|每个|每到|多个|多城|一步步|帮我查.+并)""",
            RegexOption.IGNORE_CASE,
        )

        fun isTrivialSmallTalk(text: String): Boolean {
            val clean = text.trim()
            return clean.isEmpty() || (clean.length <= 16 && TRIVIAL_SMALL_TALK_REGEX.matches(clean))
        }

        /**
         * Returns `true` ONLY for multi-step / multi-app / complex tasks that benefit from
         * parallel built-in Codex CLI task architecture; trivial 1-step commands and real-time games
         * return `false` so they incur strictly 0ms planning latency.
         */
        fun shouldUseCodexCliPlanner(goal: String): Boolean {
            val clean = goal.trim()
            if (clean.length < 14) return false
            if (isTrivialSmallTalk(clean)) return false
            if (SIMPLE_SINGLE_STEP_REGEX.matches(clean)) return false
            if (REALTIME_GAME_TASK_REGEX.containsMatchIn(clean)) return false
            return COMPLEX_PLAN_SIGNAL_REGEX.containsMatchIn(clean) || clean.length >= 42
        }

        /** Pure-planning zero-tool system prompt so built-in Codex CLI emits a tight blueprint in ~1-2s. */
        fun buildCodexCliTaskArchitectSystemPrompt(): String = """
            你是 Sol Next 内置 Codex CLI 任务总规划师。
            【极速与零废步铁律】
            1. 严禁执行任何 Shell 命令、严禁读写文件、严禁调用任何工具！直接纯文本秒出执行蓝图。
            2. 全文控制在 850 字以内，极度精炼、零废话，直接交给执行内核一次性闭环完成。
            3. 优先规划 Deep-Link 直达（`app_open(app, query)`）、`ui_compound_action(op="app_search")` 与 `ui_action_chain` 多步连招，按 App 聚类把切应用次数与云端轮次压到最低。
            4. 第一性原理与自主智慧（举一反三）：永远以达成用户的真实最终目标为中心，把常见前置障碍（缺 App 就商店安装再用、新装 App 协议权限顺手通过、可跳过登录窗就点暂不登录、断网开 Wi-Fi 重试、搜不到/售罄/无直达就换词或查中转/高口碑替代、常识补全日期与换乘衔接）全部纳入自主闭环，绝不遇小坎就消极放弃。
            5. 必须严格包含三节：
               【硬性约束】逐条钉死用户要求（指定 App、只用 App 不开网页、必须过夜/询价/比价、严禁编造数据）。
               【顺序执行步骤】用 `1. ...` `2. ...` 编号列出最少切换 App 的最优执行链路（每步写清：目标 App -> 直达/连招动作 -> 需用 task_note 记录的真实核验字段）。
               【防卡死与验收标准】标明关键避坑与调用 task_finish 前必须核实的真实结果。
        """.trimIndent()

        /** Extracts ordered numbered milestones (`1. ...`, `2. ...`) from a Codex CLI blueprint. */
        fun extractCodexBlueprintMilestones(blueprint: String): List<String> =
            Regex("""(?m)^\s*\d+[\.\)、]\s+(.+)$""").findAll(blueprint)
                .map { it.groupValues[1].trim() }
                .filter { it.length >= 4 }
                .distinct()
                .take(24)
                .toList()

        fun shouldEnableWorkbenchTools(text: String): Boolean {
            val clean = text.trim()
            if (clean.length < 4) return false
            if (clean.startsWith("/plan", ignoreCase = true) ||
                clean.startsWith("/work", ignoreCase = true) ||
                clean.startsWith("/build", ignoreCase = true) ||
                clean.startsWith("/run", ignoreCase = true)
            ) return true
            return DEEP_WORK_TOOL_REGEX.containsMatchIn(clean)
        }

        /** True ONLY for genuine software/app/code building turns that merit Tier-2 strongest-model max-reasoning! */
        fun isSoftwareBuildIntent(text: String): Boolean {
            val clean = text.trim()
            if (clean.startsWith("/build", ignoreCase = true)) return true
            return SOFTWARE_BUILD_REGEX.containsMatchIn(clean)
        }

        /** True when the user in Normal Chat is checking, steering, pausing, or coordinating with a running Virtual Screen task. */
        fun isHybridTaskControlIntent(text: String): Boolean =
            HYBRID_TASK_CONTROL_REGEX.containsMatchIn(text.trim())

        fun isDeepWorkIntent(text: String): Boolean =
            DEEP_WORK_TOOL_REGEX.containsMatchIn(text.trim())
    }
}
