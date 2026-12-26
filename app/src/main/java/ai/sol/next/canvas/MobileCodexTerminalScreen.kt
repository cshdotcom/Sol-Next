// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.i18n.solTr
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

internal enum class CodexTerminalMode { CODEX, SHELL }

internal sealed interface CodexTerminalAction {
    data object Help : CodexTerminalAction
    data object Clear : CodexTerminalAction
    data object NewChat : CodexTerminalAction
    data object ShowModel : CodexTerminalAction
    data class SwitchMode(val mode: CodexTerminalMode) : CodexTerminalAction
    data class RunShell(val command: String) : CodexTerminalAction
    data class AskCodex(val prompt: String) : CodexTerminalAction
}

internal object CodexTerminalRouter {
    fun parse(rawInput: String, mode: CodexTerminalMode): CodexTerminalAction? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        when (lower) {
            "/help", "help" -> if (trimmed.startsWith("/") || mode == CodexTerminalMode.CODEX) return CodexTerminalAction.Help
            "/clear", "clear" -> if (trimmed.startsWith("/")) return CodexTerminalAction.Clear
            "/new", "/reset" -> return CodexTerminalAction.NewChat
            "/model", "/models" -> return CodexTerminalAction.ShowModel
            "/sh", "/bash", "/shell" -> return CodexTerminalAction.SwitchMode(CodexTerminalMode.SHELL)
            "/codex", "/chat" -> return CodexTerminalAction.SwitchMode(CodexTerminalMode.CODEX)
        }
        if (trimmed.startsWith("!")) {
            val cmd = trimmed.removePrefix("!").trim()
            return if (cmd.isNotEmpty()) CodexTerminalAction.RunShell(cmd) else null
        }
        if (mode == CodexTerminalMode.SHELL) {
            // Allow `codex <natural prompt>` right inside Shell mode while keeping `codex --version` / `codex exec ...` raw.
            if (lower == "codex") return CodexTerminalAction.SwitchMode(CodexTerminalMode.CODEX)
            if (lower.startsWith("codex ")) {
                val rest = trimmed.substring(6).trim()
                if (rest.isNotEmpty() && !rest.startsWith("-") && !rest.startsWith("exec ") &&
                    rest != "exec" && !rest.startsWith("login") && !rest.startsWith("logout") &&
                    !rest.startsWith("mcp") && !rest.startsWith("features") && !rest.startsWith("doctor")
                ) {
                    return CodexTerminalAction.AskCodex(rest.removeSurrounding("\"").removeSurrounding("'"))
                }
            }
            return CodexTerminalAction.RunShell(trimmed)
        }
        return CodexTerminalAction.AskCodex(trimmed)
    }

    fun formatWelcomeBanner(
        modelLabel: String,
        cwdLabel: String,
        english: Boolean,
        language: ai.sol.next.i18n.SolLanguage? = null,
    ): String {
        val lang = language ?: if (english) ai.sol.next.i18n.SolLanguage.EN else ai.sol.next.i18n.SolLanguage.ZH_CN
        fun l(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(lang, zh, en)
        return listOf(
            l("codex go · Codex CLI 终端", "codex go · Codex CLI Terminal"),
            "${l("模型：", "Model: ")}$modelLabel · ${l("目录：", "Dir: ")}$cwdLabel",
            l("直接输入即可与 Codex CLI 对话执行。", "Type directly to chat with Codex CLI."),
            l("输入 !命令 可运行终端（如 !ls -la）。", "Use !cmd for shell (e.g. !ls -la)."),
            l("指令：/sh 切终端 · /codex 切对话 · /new · /clear", "Keys: /sh  /codex  /new  /clear  /help"),
        ).joinToString("\n")
    }
}

private enum class TermEntryKind { SYSTEM, USER, SHELL_CMD, TOOL, ASSISTANT, ERROR }

private data class TermEntry(
    val id: Long,
    val kind: TermEntryKind,
    val text: String,
)

/**
 * Full-screen interactive Codex CLI terminal command line opened from "命令面板".
 * Combines streaming Codex CLI conversation (`executeTurn` via bundled `codex` CLI binary)
 * with a live native Rust PTY Termux shell (`app.termuxSession`) in the same workspace.
 */
@Composable
internal fun MobileCodexTerminalScreen(
    app: SolNextApp,
    dark: Boolean,
    onDismiss: () -> Unit,
    onOpenModels: () -> Unit,
) {
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val english = activeLang != ai.sol.next.i18n.SolLanguage.ZH_CN && activeLang != ai.sol.next.i18n.SolLanguage.ZH_TW && activeLang != ai.sol.next.i18n.SolLanguage.ZH_HK
    fun t(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, zh, en)

    val scope = rememberCoroutineScope()
    val session = app.termuxSession
    val ptyState by session.state.collectAsState()
    var mode by remember { mutableStateOf(CodexTerminalMode.CODEX) }
    var draft by remember { mutableStateOf("") }
    var runningTurn by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var ptyJob by remember { mutableStateOf<Job?>(null) }
    var ptyBusy by remember { mutableStateOf(false) }
    var turnGeneration by remember { mutableLongStateOf(0L) }
    var statusText by remember { mutableStateOf("") }
    var modelLabel by remember { mutableStateOf(t("正在读取模型…", "Loading model…")) }
    val history = remember { mutableStateListOf<SolMeshClient.ChatMessage>() }
    val cmdHistory = remember { mutableStateListOf<String>() }
    var cmdHistoryIndex by remember { mutableIntStateOf(-1) }
    var nextId by remember { mutableLongStateOf(1L) }
    val entries = remember { mutableStateListOf<TermEntry>() }
    val codexScroll = rememberScrollState()
    val shellScroll = rememberScrollState()

    fun appendEntry(kind: TermEntryKind, text: String): Long {
        val id = nextId++
        entries.add(TermEntry(id, kind, text))
        if (entries.size > 400) entries.removeAt(0)
        return id
    }

    fun updateEntry(id: Long, text: String) {
        val idx = entries.indexOfLast { it.id == id }
        if (idx >= 0) entries[idx] = entries[idx].copy(text = text)
    }

    fun ensurePtyStarted(fresh: Boolean = false, commandAfter: String? = null) {
        val prev = ptyJob
        ptyBusy = true
        ptyJob = scope.launch {
            runCatching { prev?.join() }
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    if (fresh) session.startFresh(rows = 28, cols = 72)
                    else session.startIfNeeded(rows = 28, cols = 72)
                }.exceptionOrNull()
            }
            ptyBusy = false
            val runningNow = session.state.value.running
            if (err != null || !runningNow) {
                val msg = err?.message?.take(160).orEmpty().ifBlank { t("嵌入式终端启动未就绪，请点「重启 PTY」重试", "Embedded PTY failed to start; tap Restart PTY") }
                statusText = msg
                if (commandAfter != null && draft.isBlank()) draft = commandAfter
            } else if (commandAfter != null) {
                val sent = withContext(Dispatchers.IO) { session.sendCommandLineBlocking(commandAfter) }
                if (!sent) {
                    statusText = t("终端写入失败或会话已断开，请点「重启 PTY」后重试", "Terminal write failed or session disconnected; tap Restart PTY")
                    if (draft.isBlank()) draft = commandAfter
                } else {
                    statusText = ""
                }
            } else {
                statusText = ""
            }
        }
    }

    LaunchedEffect(Unit) {
        ensurePtyStarted(fresh = false)
        val selected = withContext(Dispatchers.IO) {
            runCatching { app.workbenchRuntime.resolveActiveChatCliRoute() }.getOrNull()
        }
        val resolvedModel = selected?.routeSnapshot?.model?.ifBlank { selected.candidate.modelId }
            ?: t("未配置模型（点右上角模型设置）", "No model configured")
        modelLabel = resolvedModel
        if (entries.isEmpty()) {
            appendEntry(
                TermEntryKind.SYSTEM,
                CodexTerminalRouter.formatWelcomeBanner(resolvedModel, ptyState.cwdLabel, english, activeLang),
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            turnGeneration++
            activeJob?.cancel()
            activeJob = null
        }
    }

    val lastEntryLen = entries.lastOrNull()?.text?.length ?: 0
    LaunchedEffect(entries.size, lastEntryLen, mode) {
        if (mode == CodexTerminalMode.CODEX) {
            codexScroll.scrollTo(codexScroll.maxValue)
        }
    }
    LaunchedEffect(ptyState.output.length, mode) {
        if (mode == CodexTerminalMode.SHELL) {
            shellScroll.scrollTo(shellScroll.maxValue)
        }
    }

    fun runCodexPrompt(prompt: String) {
        if (runningTurn) return
        val gen = ++turnGeneration
        appendEntry(TermEntryKind.USER, "codex > $prompt")
        runningTurn = true
        statusText = t("Codex CLI 思考中…", "Codex CLI thinking…")
        val emittedMessages = ArrayList<String>()
        val job = scope.launch {
            try {
                val selected = withContext(Dispatchers.IO) {
                    app.workbenchRuntime.resolveActiveChatCliRoute()
                }
                if (turnGeneration != gen) return@launch
                if (selected == null) {
                    appendEntry(TermEntryKind.ERROR, t("尚未配置可用的对话模型，请先打开「模型设置」。", "No active chat model configured. Open Model settings first."))
                    return@launch
                }
                modelLabel = selected.routeSnapshot.model.ifBlank { selected.candidate.modelId }
                val snapshotHistory = history.takeLast(16)
                val systemPrompt = "You are Codex CLI running inside an interactive mobile terminal command line. Reply concisely in clear terminal-friendly text and execute workspace/shell tools whenever helpful."
                val result = app.workbenchRuntime.embeddedRuntime.executeTurn(
                    userText = prompt,
                    systemPrompt = systemPrompt,
                    history = snapshotHistory,
                    selectedBuilder = selected,
                    onStatus = { st ->
                        if (st.isNotBlank()) {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (turnGeneration == gen) statusText = st
                            }
                        }
                    },
                    onLog = { logLine ->
                        val clean = logLine.trim()
                        if (clean.isNotEmpty()) {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (turnGeneration == gen) appendEntry(TermEntryKind.TOOL, "  $clean")
                            }
                        }
                    },
                    onToken = { token ->
                        val clean = token.trim()
                        if (clean.isNotEmpty()) {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (turnGeneration == gen && emittedMessages.lastOrNull() != clean) {
                                    emittedMessages.add(clean)
                                    appendEntry(TermEntryKind.ASSISTANT, clean)
                                }
                            }
                        }
                    },
                )
                if (turnGeneration != gen) return@launch
                val finalText = when {
                    result != null && result.reply.isNotBlank() -> result.reply.trim()
                    emittedMessages.isNotEmpty() -> emittedMessages.last()
                    else -> ""
                }
                if (finalText.isBlank()) {
                    appendEntry(
                        TermEntryKind.ERROR,
                        t("Codex CLI 未返回内容，请检查模型连接或网络后重试。", "Codex CLI returned no output. Check your model or network and retry."),
                    )
                } else {
                    if (emittedMessages.lastOrNull() != finalText) {
                        appendEntry(TermEntryKind.ASSISTANT, finalText)
                    }
                    history.add(SolMeshClient.ChatMessage("user", prompt))
                    history.add(SolMeshClient.ChatMessage("assistant", finalText))
                    while (history.size > 24) history.removeAt(0)
                }
            } catch (ce: CancellationException) {
                if (turnGeneration == gen) {
                    appendEntry(TermEntryKind.SYSTEM, "^C [${t("已中断", "Interrupted")}]")
                }
            } catch (e: Exception) {
                if (turnGeneration == gen) {
                    val msg = e.message?.take(300).orEmpty().ifBlank { e.javaClass.simpleName }
                    appendEntry(TermEntryKind.ERROR, "${t("执行出错：", "Error: ")}$msg")
                }
            } finally {
                if (turnGeneration == gen) {
                    runningTurn = false
                    statusText = ""
                    activeJob = null
                }
            }
        }
        activeJob = job
    }

    fun runInlineShell(command: String) {
        if (mode == CodexTerminalMode.SHELL) {
            ensurePtyStarted(fresh = false, commandAfter = command)
            return
        }
        if (runningTurn) return
        val gen = ++turnGeneration
        appendEntry(TermEntryKind.SHELL_CMD, "$ $command")
        runningTurn = true
        statusText = t("正在执行终端命令…", "Running shell command…")
        val outId = appendEntry(TermEntryKind.TOOL, "")
        val outBuf = StringBuffer()
        val job = scope.launch {
            try {
                val res = app.termuxEnv.execCommand(
                    command = command,
                    timeoutMs = 60_000L,
                    onLine = { line ->
                        val snap = synchronized(outBuf) {
                            if (outBuf.length < 16_000) {
                                outBuf.append(line).append('\n')
                                outBuf.toString().trimEnd()
                            } else null
                        }
                        if (snap != null) {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (turnGeneration == gen) updateEntry(outId, snap)
                            }
                        }
                    },
                )
                if (turnGeneration != gen) return@launch
                val combined = buildString {
                    if (res.stdout.isNotBlank()) append(res.stdout.trimEnd())
                    if (res.stderr.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(res.stderr.trimEnd())
                    }
                    if (isEmpty()) {
                        append(if (res.ok) "[ok · ${res.elapsedMs}ms]" else "[exit ${res.exitCode}]")
                    } else if (!res.ok) {
                        append("\n[exit ${res.exitCode}]")
                    }
                }
                updateEntry(outId, combined.take(16_000))
            } catch (_: CancellationException) {
                if (turnGeneration == gen) {
                    val partial = synchronized(outBuf) { outBuf.toString().trimEnd() }
                    updateEntry(outId, "$partial\n^C".trim())
                }
            } catch (e: Exception) {
                if (turnGeneration == gen) {
                    updateEntry(outId, "${t("命令执行失败：", "Command failed: ")}${e.message}")
                }
            } finally {
                if (turnGeneration == gen) {
                    runningTurn = false
                    statusText = ""
                    activeJob = null
                }
            }
        }
        activeJob = job
    }

    fun submitInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val action = CodexTerminalRouter.parse(text, mode) ?: return
        // Reject conflicting turns BEFORE clearing draft so the user never loses their prompt.
        val blockedByRunningTurn = runningTurn && (
            action is CodexTerminalAction.AskCodex ||
                (action is CodexTerminalAction.RunShell && mode == CodexTerminalMode.CODEX)
            )
        if (blockedByRunningTurn) {
            statusText = t("当前任务正在执行，请等待完成或点「停止」", "A turn is already running — wait or tap Stop")
            return
        }
        if (cmdHistory.lastOrNull() != text) {
            cmdHistory.add(text)
            if (cmdHistory.size > 60) cmdHistory.removeAt(0)
        }
        cmdHistoryIndex = -1
        draft = ""
        when (action) {
            CodexTerminalAction.Help -> {
                mode = CodexTerminalMode.CODEX
                appendEntry(
                    TermEntryKind.SYSTEM,
                    t(
                        "可用命令：\n  直接输入文字  → Codex CLI 终端对话\n  !命令         → 在本机 Termux/Linux 终端执行（如 !ls -la）\n  /sh           → 切换到纯 Bash PTY 交互终端\n  /codex        → 切回 Codex CLI 对话模式\n  /new          → 重置当前 Codex 对话上下文\n  /clear        → 清屏\n  /model        → 查看当前模型",
                        "Commands:\n  <text>        -> Talk to Codex CLI\n  !<cmd>        -> Run shell command (e.g. !ls -la)\n  /sh           -> Switch to raw Bash PTY shell\n  /codex        -> Switch back to Codex CLI chat\n  /new          -> Start a fresh Codex session\n  /clear        -> Clear terminal output\n  /model        -> Show active model",
                    ),
                )
            }
            CodexTerminalAction.Clear -> {
                if (mode == CodexTerminalMode.SHELL) session.clearScreen()
                else entries.clear()
            }
            CodexTerminalAction.NewChat -> {
                turnGeneration++
                activeJob?.cancel()
                activeJob = null
                runningTurn = false
                statusText = ""
                history.clear()
                entries.clear()
                mode = CodexTerminalMode.CODEX
                appendEntry(
                    TermEntryKind.SYSTEM,
                    CodexTerminalRouter.formatWelcomeBanner(modelLabel, ptyState.cwdLabel, english, activeLang),
                )
            }
            CodexTerminalAction.ShowModel -> {
                mode = CodexTerminalMode.CODEX
                appendEntry(TermEntryKind.SYSTEM, "${t("当前模型：", "Active model: ")}$modelLabel")
            }
            is CodexTerminalAction.SwitchMode -> {
                mode = action.mode
                if (action.mode == CodexTerminalMode.SHELL) {
                    ensurePtyStarted(fresh = false)
                }
            }
            is CodexTerminalAction.RunShell -> runInlineShell(action.command)
            is CodexTerminalAction.AskCodex -> {
                if (mode != CodexTerminalMode.CODEX) mode = CodexTerminalMode.CODEX
                runCodexPrompt(action.prompt)
            }
        }
    }

    val termBg = Color(0xFF0D1117)
    val barBg = Color(0xFF161B22)
    val border = Color(0xFF30363D)
    val fg = Color(0xFFE6EDF3)
    val muted = Color(0xFF8D96A0)
    val accentGreen = Color(0xFF3FB950)
    val accentBlue = Color(0xFF58A6FF)
    val accentAmber = Color(0xFFD29922)

    BackHandler(onBack = onDismiss)
    MaterialTheme(colorScheme = darkColorScheme(background = termBg, surface = barBg, onSurface = fg)) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .testTag("codex-cli-terminal-screen"),
            color = termBg,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                    // Header Bar
                    Surface(color = barBg, border = BorderStroke(0.5.dp, border)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    ">_",
                                    color = accentGreen,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        t("Codex CLI 终端", "Codex CLI Terminal"),
                                        color = fg,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.5.sp,
                                        maxLines = 1,
                                    )
                                    Text(
                                        "$modelLabel · ${ptyState.cwdLabel}",
                                        color = muted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TextButton(
                                    onClick = onOpenModels,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text(t("模型", "Model"), color = accentBlue, fontSize = 12.sp)
                                }
                                TextButton(
                                    onClick = onDismiss,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text(t("关闭", "Close"), color = fg, fontSize = 12.sp)
                                }
                            }

                            // Mode & quick terminal controls
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = mode == CodexTerminalMode.CODEX,
                                    onClick = { mode = CodexTerminalMode.CODEX },
                                    label = { Text("codex >", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp) },
                                )
                                FilterChip(
                                    selected = mode == CodexTerminalMode.SHELL,
                                    onClick = {
                                        mode = CodexTerminalMode.SHELL
                                        ensurePtyStarted(fresh = false)
                                    },
                                    label = { Text(if (ptyBusy) "bash …" else "bash $", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp) },
                                )
                                AssistChip(
                                    onClick = { submitInput("/new") },
                                    label = { Text(t("新对话", "New"), fontSize = 11.5.sp) },
                                )
                                AssistChip(
                                    onClick = { submitInput("/clear") },
                                    label = { Text(t("清屏", "Clear"), fontSize = 11.5.sp) },
                                )
                                if (mode == CodexTerminalMode.SHELL) {
                                    AssistChip(
                                        onClick = { ensurePtyStarted(fresh = true) },
                                        enabled = !ptyBusy,
                                        label = { Text(if (ptyBusy) t("启动中…", "Starting…") else t("重启 PTY", "Restart PTY"), fontSize = 11.5.sp) },
                                    )
                                }
                            }
                        }
                    }

                    // Live Terminal Output Screen
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(termBg)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (mode == CodexTerminalMode.CODEX) {
                            SelectionContainer {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(codexScroll),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    entries.forEach { entry ->
                                        val color = when (entry.kind) {
                                            TermEntryKind.SYSTEM -> muted
                                            TermEntryKind.USER -> accentGreen
                                            TermEntryKind.SHELL_CMD -> accentBlue
                                            TermEntryKind.TOOL -> accentAmber
                                            TermEntryKind.ASSISTANT -> fg
                                            TermEntryKind.ERROR -> Color(0xFFF85149)
                                        }
                                        Text(
                                            text = entry.text,
                                            color = color,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.5.sp,
                                            lineHeight = 18.sp,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    if (runningTurn && statusText.isNotBlank()) {
                                        Text(
                                            text = "⋯ $statusText",
                                            color = accentBlue,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.5.sp,
                                        )
                                    }
                                }
                            }
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                if (statusText.isNotBlank()) {
                                    Text(
                                        text = "⚠ $statusText",
                                        color = Color(0xFFF85149),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                    )
                                }
                                SelectionContainer(Modifier.weight(1f)) {
                                    Text(
                                        text = ptyState.output.ifEmpty {
                                            t("正在启动嵌入式 Linux / Termux 终端…", "Starting embedded Linux / Termux shell…")
                                        },
                                        color = fg,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .verticalScroll(shellScroll),
                                    )
                                }
                            }
                        }
                    }

                    // Extra Keys Bar
                    Surface(color = barBg, border = BorderStroke(0.5.dp, border)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = {
                                        if (mode == CodexTerminalMode.SHELL) session.sendCtrlC()
                                        else activeJob?.cancel()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    modifier = Modifier.height(32.dp),
                                ) {
                                    Text("Ctrl+C", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                                if (mode == CodexTerminalMode.SHELL) {
                                    listOf(
                                        "ESC" to "\u001B",
                                        "TAB" to "\t",
                                        "↑" to "\u001B[A",
                                        "↓" to "\u001B[B",
                                        "←" to "\u001B[D",
                                        "→" to "\u001B[C",
                                        "|" to "|",
                                        "/" to "/",
                                        "-" to "-",
                                        "~" to "~",
                                    ).forEach { (label, seq) ->
                                        OutlinedButton(
                                            onClick = {
                                                if (seq.length == 1 && seq[0] in setOf('|', '/', '-', '~')) {
                                                    draft += seq
                                                } else {
                                                    session.sendInput(seq)
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp),
                                        ) {
                                            Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                        }
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = {
                                            if (cmdHistory.isNotEmpty()) {
                                                cmdHistoryIndex = if (cmdHistoryIndex < 0) cmdHistory.lastIndex else (cmdHistoryIndex - 1).coerceAtLeast(0)
                                                draft = cmdHistory[cmdHistoryIndex]
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                                        modifier = Modifier.height(32.dp),
                                    ) { Text("↑", fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                                    OutlinedButton(
                                        onClick = {
                                            if (cmdHistoryIndex >= 0) {
                                                if (cmdHistoryIndex + 1 < cmdHistory.size) {
                                                    cmdHistoryIndex++
                                                    draft = cmdHistory[cmdHistoryIndex]
                                                } else {
                                                    cmdHistoryIndex = -1
                                                    draft = ""
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                                        modifier = Modifier.height(32.dp),
                                    ) { Text("↓", fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                                    listOf("!ls -la", "!git status", "/sh", "/help").forEach { quick ->
                                        OutlinedButton(
                                            onClick = { submitInput(quick) },
                                            enabled = !runningTurn || quick == "/sh",
                                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp),
                                        ) {
                                            Text(quick, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                        }
                                    }
                                }
                            }

                            // Prompt Input Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (mode == CodexTerminalMode.CODEX) "codex>" else "$",
                                    color = if (mode == CodexTerminalMode.CODEX) accentGreen else accentBlue,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                )
                                OutlinedTextField(
                                    value = draft,
                                    onValueChange = { draft = it },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp,
                                        color = fg,
                                    ),
                                    placeholder = {
                                        Text(
                                            if (mode == CodexTerminalMode.CODEX) {
                                                t("输入消息与 Codex CLI 对话，或 !命令…", "Talk to Codex CLI, or !shell command…")
                                            } else {
                                                t("输入 bash / codex / git / python3 命令…", "Run bash / codex / git / python3…")
                                            },
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            color = muted,
                                        )
                                    },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(
                                        onSend = {
                                            if (!runningTurn || mode == CodexTerminalMode.SHELL) submitInput(draft)
                                        },
                                    ),
                                )
                                Button(
                                    onClick = {
                                        if (runningTurn && mode == CodexTerminalMode.CODEX) {
                                            activeJob?.cancel()
                                        } else {
                                            submitInput(draft)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (runningTurn && mode == CodexTerminalMode.CODEX) Color(0xFFDA3633) else Color(0xFF238636),
                                        contentColor = Color.White,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        if (runningTurn && mode == CodexTerminalMode.CODEX) t("停止", "Stop") else t("发送", "Run"),
                                        fontSize = 13.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
