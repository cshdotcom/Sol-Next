/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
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
) {
    data class WorkbenchRunResult(
        val reply: String,
        val toolLogs: List<String>,
        val planSteps: List<String>,
        val touchedFiles: List<String>,
        val toolCallsExecuted: Int,
        val elapsedMs: Long,
        val routeLabel: String,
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
            append("- 当前绑定模型：").append(activeModelLabel.ifBlank { "Auto" }).append(" · 任务执行极速直达模式（零额外耗时）\n")
            append("- 执行准则：先建立全局计划 → 优先高确定性操作与并行批处理 → 遇阻即刻换路或简洁征询用户 → 结束前基于真实观测自检\n")
            if (recentFiles.isNotEmpty()) {
                append("- 工作空间近期文件：").append(recentFiles.joinToString(", ")).append("\n")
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
        maxToolRounds: Int = 8,
        onStatus: (String) -> Unit = {},
        onLog: (String) -> Unit = {},
        onToken: (String) -> Unit = {},
    ): WorkbenchRunResult {
        val t0 = System.nanoTime()
        val mesh = meshProvider()
        val modelLabel = mesh.activePrimaryRouteLabel()
        val toolLogs = mutableListOf<String>()
        val planSteps = mutableListOf<String>()
        val touchedFiles = linkedSetOf<String>()
        var toolCount = 0

        val useToolLoop = allowTools && shouldEnableWorkbenchTools(userText)
        val systemPrompt = buildString {
            append(systemBasePrompt)
            append("\n\n【Sol Next 端侧工作台调度环境】\n")
            append("你运行在 Sol Next 原生端侧工作台内核中（已自动绑定当前配置模型：").append(modelLabel).append("），拥有独立的本机沙盒运行空间（projects/、artifacts/、tmp/）。\n")
            if (useToolLoop) {
                append("无需打开虚拟屏，即可通过内置工作台工具高效完成专业工作：\n")
                append("1. `workbench_plan`：拆解并实时更新任务进度清单，让交互清晰透明。\n")
                append("2. `workbench_fs`：在沙盒工作空间中读写、修补（patch）、检索（grep）代码、Markdown 报告、HTML、CSV、JSON 等文件。\n")
                append("3. `workbench_exec`：执行精准数值/财务计算（expr）、沙盒工作区类型化检查（op=stat/wc/head/tail/tree），或在电脑端在线时协同执行（remote_task）。\n")
                append("4. `workbench_web`：实时联网检索与抓取网页正文，基于一手事实完成分析。\n")
                append("5. `workbench_miniapp`：一键制作可立即运行的独立交互式手机小应用（闪应用，支持计算器、记账、背单词、番茄钟、打卡、小游戏、表单工具等完整单文件 HTML5/CSS/JS，采用温暖柔粉或现代自适应移动端 UI）。\n")
                append("6. `workbench_ask_user`：仅当关键需求存在歧义且影响最终交付时向用户简洁确认。\n")
                append("原则：简单问题直出流畅答案，不滥用工具；需要真实查证、精确计算、落盘文件或系统工程分析时果断调用工具并交付成品。\n")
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
        )

        if (!useToolLoop) {
            val streamed = StringBuilder()
            val comp = mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = messages,
                onToken = { chunk ->
                    streamed.append(chunk)
                    onToken(chunk)
                },
            )
            val finalReply = comp.text.ifBlank { streamed.toString() }.trim()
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

        val toolsJson = buildWorkbenchToolsSchema()
        var finalText = ""
        for (round in 1..maxToolRounds) {
            onStatus(if (round == 1) "Sol 工作台分析调度中…" else "Sol 工作台第 $round 步推进中…")
            val roundStreamed = StringBuilder()
            val comp = try {
                mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = messages,
                    toolsJson = toolsJson,
                    toolChoice = "auto",
                    onToken = { chunk ->
                        roundStreamed.append(chunk)
                        onToken(chunk)
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                // Graceful fallback if an external model rejects OpenAI tool schema: stream plain reply cleanly!
                if (round == 1 && toolCount == 0) {
                    val plain = mesh.streamChat(
                        modelAlias = SolMeshClient.DEFAULT_MODEL,
                        messages = messages,
                        onToken = onToken,
                    )
                    finalText = plain.text.trim()
                    break
                }
                throw e
            }

            if (comp.toolCalls.isEmpty()) {
                finalText = comp.text.ifBlank { roundStreamed.toString() }.trim()
                break
            }

            messages += SolMeshClient.ChatMessage(
                role = "assistant",
                content = comp.text,
                toolCalls = comp.toolCalls,
                reasoningContent = comp.reasoningContent,
            )

            // Bounded multi-core Swarm parallelism strictly for read-only tool batches
            // (excludes `workbench_plan` which mutates shared `planSteps`).
            val canRunParallel = comp.toolCalls.size > 1 && comp.toolCalls.all { tc ->
                tc.name == "workbench_web" ||
                    (tc.name == "workbench_fs" && parseOp(tc.argumentsJson) in setOf("list", "read", "grep"))
            }

            val results: List<Pair<SolMeshClient.ToolCall, String>> = if (canRunParallel) {
                val batch = SolSwarmCoreEngine.executeParallelBatch(
                    inputs = comp.toolCalls,
                    idOf = { it.id },
                    labelOf = { it.name },
                    maxConcurrency = 4,
                    onPreemptedResult = { "cancelled" },
                    onErrorResult = { _, err -> "error: ${err.message}" },
                    executor = { tc ->
                        executeWorkbenchTool(tc, planSteps, touchedFiles, onStatus, onLog)
                    },
                )
                batch.items.map { item -> comp.toolCalls[item.index] to item.result }
            } else {
                comp.toolCalls.map { tc ->
                    tc to executeWorkbenchTool(tc, planSteps, touchedFiles, onStatus, onLog)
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
                val synth = mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = messages + SolMeshClient.ChatMessage(
                        role = "user",
                        content = "请基于以上工作台执行结果，直接给出清晰、完整、可落地的最终答复。",
                    ),
                    onToken = onToken,
                )
                finalText = synth.text.trim()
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
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit,
    ): String {
        return try {
            val parsedEl = runCatching { json.parseToJsonElement(tc.argumentsJson) }.getOrNull()
            val args = parsedEl as? JsonObject
                ?: return "参数格式错误：工具 `${tc.name}` 需要合法的 JSON 对象参数。"
            when (tc.name) {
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
                        op.isNotBlank() -> {
                            executeTypedWorkspaceInspection(op, relPath, args.intVal("lines") ?: 40, onStatus)
                        }
                        cmd.isNotBlank() -> {
                            "出于沙盒安全隔离策略，端侧已禁用原始 Shell 执行。请改用 expr（精准计算）、op=stat/wc/head/tail/tree（类型化工作区检查）、workbench_fs（文件读写检索）或 remote_task（电脑端协同）。"
                        }
                        else -> "请提供 expr（精准计算）、op（stat/wc/head/tail/tree 工作区检查）或 remote_task（电脑端协同）。"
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
                            onStatus("正在读取网页：${url.take(30)}")
                            try {
                                fetchPort.invoke(url)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                "网页读取失败：${t.message ?: t.javaClass.simpleName}"
                            }
                        }
                        query.isNotBlank() && searchPort != null -> {
                            val maxR = (args.intVal("max_results") ?: 5).coerceIn(1, 8)
                            onStatus("正在联网检索：${query.take(22)}")
                            try {
                                searchPort.invoke(query, maxR)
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
                onStatus("检查沙盒目录结构…")
                val target = if (relPath.isBlank()) rootCanon else resolveSafeFile(relPath)
                    ?: return "路径非法：仅允许访问沙盒工作空间内的路径。"
                if (!target.exists()) return "目录不存在：$relPath"
                val items = target.walkTopDown().maxDepth(4)
                    .filter { it != target }
                    .take(80)
                    .map { f ->
                        val rel = f.canonicalFile.relativeTo(rootCanon).path
                        if (f.isDirectory) "$rel/" else "$rel (${f.length()} B)"
                    }.toList()
                if (items.isEmpty()) "目录为空。" else items.joinToString("\n")
            }
            "stat" -> {
                val f = if (relPath.isBlank()) rootCanon else resolveSafeFile(relPath)
                    ?: return "路径非法：仅允许访问沙盒工作空间内的路径。"
                if (!f.exists()) return "路径不存在：$relPath"
                onStatus("检查 ${f.name} 元信息…")
                val kind = if (f.isDirectory) "directory" else "file"
                val rel = f.canonicalFile.relativeTo(rootCanon).path.ifBlank { "." }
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
        if (path.isBlank()) return null
        val baseCanon = sandboxEnv.rootDir.canonicalFile
        val candidate = File(baseCanon, path.removePrefix("/")).canonicalFile
        val basePath = baseCanon.path
        val candPath = candidate.path
        if (candPath != basePath && !candPath.startsWith(basePath + File.separator)) return null
        return candidate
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
                onStatus("浏览沙盒工作空间…")
                val target = if (relPath.isBlank()) sandboxEnv.rootDir else resolveSafeFile(relPath)
                    ?: return "路径非法：仅允许访问本机沙盒工作空间内的路径。"
                if (!target.exists()) return "工作空间目录尚为空，可直接写入文件。"
                val entries = target.walkTopDown().maxDepth(3)
                    .filter { it != target }
                    .take(60)
                    .map { f ->
                        val rel = f.relativeTo(sandboxEnv.rootDir).path
                        if (f.isDirectory) "$rel/" else "$rel (${f.length()} B)"
                    }.toList()
                if (entries.isEmpty()) "工作空间当前为空。" else "工作空间目录：\n" + entries.joinToString("\n")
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
        "workbench_plan" -> "规划"
        "workbench_fs" -> "工作空间"
        "workbench_exec" -> "沙盒计算与检查"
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
            description = "Execute exact math/financial expressions, typed workspace file inspections (stat/wc/head/tail/tree), or dispatch paired remote workstation tasks.",
            props = buildJsonObject {
                put("expr", buildJsonObject { put("type", "string"); put("description", "Exact math expression to evaluate") })
                put("op", buildJsonObject { put("type", "string"); put("description", "Typed sandbox inspection: stat | wc | head | tail | tree") })
                put("path", buildJsonObject { put("type", "string"); put("description", "Relative workspace file or directory path for op") })
                put("lines", buildJsonObject { put("type", "integer"); put("description", "Line count for head/tail (1..200)") })
                put("remote_task", buildJsonObject { put("type", "string"); put("description", "Task to delegate to paired desktop workstation when online") })
                put("profile", buildJsonObject { put("type", "string"); put("description", "default | workspace") })
            },
            required = emptyList(),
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

    companion object {
        private val DEEP_WORK_TOOL_REGEX = Regex(
            """(小应用|闪应用|微应用|做个app|做个应用|做一个应用|做个工具|做个小游戏|工作区|工作台|沙盒|写文件|保存成|生成文件|导出|代码|脚本|函数|报错|调试|debug|重构|算法|计算|算一下|统计|表格|csv|json|html|markdown|调研|研究|查一下|搜一下|最新|官网|网页|链接|https?://|总结文档|分析报告|对比|方案|架构|项目|文件列表|读取文件|编辑文件|补丁|patch|grep|终端|命令|电脑端|远程编程|git|github|sql|python|kotlin|java|rust|typescript|javascript|plan|analyze|research|build|mini.?app|flash.?app|create file|write a script)""",
            RegexOption.IGNORE_CASE,
        )

        fun shouldEnableWorkbenchTools(text: String): Boolean {
            val clean = text.trim()
            if (clean.length < 4) return false
            if (clean.startsWith("/plan", ignoreCase = true) || clean.startsWith("/work", ignoreCase = true)) return true
            return DEEP_WORK_TOOL_REGEX.containsMatchIn(clean)
        }

        fun isDeepWorkIntent(text: String): Boolean =
            DEEP_WORK_TOOL_REGEX.containsMatchIn(text.trim())
    }
}
