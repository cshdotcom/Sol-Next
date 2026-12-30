/*
 * Copyright (c) 2026 codex go — Sol Next Project (Desktop E2EE Remote Coding Console)
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.bridge.DesktopCliKind
import ai.sol.next.core.hyper.SolSuperToolkitEngine
import ai.sol.next.plugins.SolQrCodeUtil
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SHEET_H_MARGIN = 16.dp
private val SECTION_RHYTHM = 12.dp
private val HAIRLINE_BORDER = 0.5.dp

private val CODING_SHEET_TABS = listOf("控制台", "快速配对", "快捷指令")

private data class GitQuickAction(
    val label: String,
    val command: String,
)

private enum class QuickDevTool(
    val op: String,
    val label: String,
    val placeholder: String,
) {
    JSON_PRETTY("json_pretty", "JSON 美化", "粘贴压缩的 JSON 文本，立即排版"),
    JWT_DECODE("jwt_decode", "JWT 解码", "粘贴 eyJ... 开头的 JWT 令牌"),
    SHA256("sha256", "SHA-256", "输入任意字符串生成 SHA-256 摘要"),
    CRON_EXPLAIN("cron_explain", "Cron 解读", "输入 5 段表达式，如 0 9 * * 1-5"),
    BASE64("base64", "Base64", "输入明文编码，或输入 Base64 解码"),
}

private val GIT_QUICK_ACTIONS = listOf(
    GitQuickAction("Git 状态", "git status -sb"),
    GitQuickAction("改动统计", "git diff --stat"),
    GitQuickAction("最近提交", "git log --oneline -n 10"),
    GitQuickAction("分支列表", "git branch -a"),
)

private data class TerminalSurfacePalette(
    val bodyBg: Color,
    val headerBg: Color,
    val border: Color,
    val divider: Color,
    val cwdInk: Color,
    val stdoutInk: Color,
    val userInk: Color,
    val userBg: Color,
    val stderrInk: Color,
    val systemInk: Color,
    val gitInk: Color,
    val mutedInk: Color,
)

private fun resolveTerminalPalette(palette: OrbitPalette) = TerminalSurfacePalette(
    bodyBg = palette.surface,
    headerBg = palette.surfaceHigh,
    border = palette.border,
    divider = palette.hairline,
    cwdInk = palette.ink,
    stdoutInk = palette.ink,
    userInk = palette.ink,
    userBg = palette.surfaceHigh,
    stderrInk = palette.red,
    systemInk = palette.ink2,
    gitInk = palette.ink,
    mutedInk = palette.ink2,
)

/** Maps desktop execution engines to clean, native Sol Next terminology. */
private fun nativeEngineLabel(cli: DesktopCliKind): String = when (cli.ordinal) {
    0 -> "主代码代理"
    1 -> "自动任务代理"
    2 -> "全栈推理代理"
    3 -> "多模型终端"
    4 -> "Git 结对代理"
    5 -> "自主编辑代理"
    6 -> "中文代码代理"
    7 -> "系统终端"
    else -> "代码执行代理"
}

/**
 * Sol Next Native End-to-End Encrypted Remote Computer & Coding Terminal Sheet:
 * - Clean segmented workspaces (`控制台` / `快速配对` / `快捷指令`)
 * - Streaming terminal output card with subtle surface tint, quick copy, and docked composer bar
 * - Zero-config LAN / E2EE relay pairing with clipboard & offline gallery QR recognition
 * - Integrated Git shortcuts, remote permission approvals, voice steering, and 0ms local dev tools
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolDesktopCodingSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onOpenGitHub: () -> Unit = {},
    onStartVoiceForCode: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val base = rememberOrbitPalette(isDark)
    val palette = remember(isDark, base) {
        val c = remoteDesktopColors(isDark)
        base.copy(
            bg = c.background, sheetBg = c.surface, surface = c.surface, surfaceHigh = c.surfaceVariant,
            composerBg = c.surface, border = c.outlineVariant, hairline = c.outlineVariant,
            ink = c.onSurface, ink2 = c.onSurfaceVariant, ink3 = c.onSurfaceVariant,
            blue = c.primary, onBlue = c.onPrimary,
            blueContainer = c.primaryContainer, onBlueContainer = c.onPrimaryContainer,
            red = c.error, redSoft = if (isDark) Color(0xFF382322) else Color(0xFFFFF1F0),
        )
    }
    val terminalColors = remember(palette) { resolveTerminalPalette(palette) }
    val state by app.desktopBridge.state.collectAsState()

    var activeTab by remember { mutableIntStateOf(if (state.activeMachine != null) 0 else 1) }
    var promptDraft by remember { mutableStateOf("") }
    var pairUriDraft by remember { mutableStateOf("") }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }
    var feedbackIsErr by remember { mutableStateOf(false) }

    // Offline local developer micro-utilities (inside 快捷指令 tab)
    var toolsExpanded by remember { mutableStateOf(false) }
    var selectedTool by remember { mutableStateOf(QuickDevTool.JSON_PRETTY) }
    var toolInput by remember { mutableStateOf("") }
    var toolOutput by remember { mutableStateOf("") }
    var toolIsErr by remember { mutableStateOf(false) }

    fun postFeedback(message: String, isError: Boolean = false) {
        feedbackIsErr = isError
        feedbackMsg = message
    }

    fun copyToClipboard(label: String, text: String, okToast: String) {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        postFeedback(okToast, isError = false)
    }

    fun readClipboardText(): String {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        return runCatching {
            cm?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty().trim()
        }.getOrDefault("")
    }

    fun runMicroTool(opOverride: String? = null) {
        val op = opOverride ?: selectedTool.op
        val res = executeLocalDevUtility(op = op, input = toolInput)
        toolOutput = res.output
        toolIsErr = res.isError
    }

    fun sendDraftCommand() {
        val trimmed = promptDraft.trim()
        if (trimmed.isEmpty()) return
        app.desktopBridge.launchPrompt(trimmed)
        promptDraft = ""
    }

    val pickQrImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                SolQrCodeUtil.decodeQrFromUri(context, uri)
            }
            if (decoded != null && (decoded.startsWith("solbridge://", ignoreCase = true) ||
                    decoded.startsWith("solnext://", ignoreCase = true))
            ) {
                pairUriDraft = decoded
                postFeedback("已识别二维码中的配对链接，点击「建立加密配对」即可连接")
            } else if (!decoded.isNullOrBlank()) {
                pairUriDraft = decoded
                postFeedback("已识别图片内容，请确认是否为完整的 solbridge:// 配对链接", isError = true)
            } else {
                postFeedback("未在图片中识别到配对二维码，请尝试更清晰的终端截图", isError = true)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
        contentColor = palette.ink,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 8.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(palette.ink3.copy(alpha = 0.32f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // Fixed Top Chrome: Header + Clean Segmented Tabs
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SHEET_H_MARGIN)
                    .padding(bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DesktopSheetHeader(
                    state = state,
                    isDark = isDark,
                    palette = palette,
                    onDismiss = onDismiss,
                )

                DesktopSegmentedTabs(
                    tabs = CODING_SHEET_TABS,
                    selectedIndex = activeTab,
                    isDark = isDark,
                    palette = palette,
                    onSelect = { activeTab = it },
                )

                AnimatedVisibility(
                    visible = !feedbackMsg.isNullOrBlank(),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    feedbackMsg?.let { msg ->
                        FeedbackNoticeBanner(
                            message = msg,
                            isError = feedbackIsErr,
                            palette = palette,
                            onDismiss = { feedbackMsg = null },
                        )
                    }
                }
            }

            HorizontalDivider(thickness = HAIRLINE_BORDER, color = palette.hairline)

            // Main Scrollable Tab Body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = SHEET_H_MARGIN, vertical = SECTION_RHYTHM),
                verticalArrangement = Arrangement.spacedBy(SECTION_RHYTHM),
            ) {
                when (activeTab) {
                    0 -> ConsoleTabContent(
                        state = state,
                        palette = palette,
                        terminalColors = terminalColors,
                        onGoPairing = { activeTab = 1 },
                        onCopyInstallCommand = {
                            copyToClipboard(
                                label = "Sol Desktop Bridge",
                                text = app.desktopBridge.oneLineInstallCommand(),
                                okToast = "已复制 Linux x86_64 模板，请先核对来源并配置电脑端参数",
                            )
                        },
                        onRespondApproval = { id, allow ->
                            app.desktopBridge.respondApproval(id, allow)
                        },
                        onSelectCli = { cli ->
                            app.desktopBridge.selectCli(cli)
                        },
                        onInterrupt = {
                            app.desktopBridge.sendInterrupt()
                            postFeedback("已请求刷新状态。如需停止任务，请在电脑终端操作。")
                        },
                        onRefreshStatus = {
                            app.desktopBridge.refreshStatus()
                            postFeedback("正在刷新电脑连接状态")
                        },
                        onClearConsole = {
                            app.desktopBridge.clearConsole()
                            postFeedback("已清空当前终端视图")
                        },
                        onCopyOutput = {
                            val text = state.lines.joinToString("\n") { it.text }.trim()
                            if (text.isNotEmpty()) {
                                copyToClipboard(
                                    label = "Sol Terminal Output",
                                    text = text,
                                    okToast = "已复制全部终端输出",
                                )
                            } else {
                                postFeedback("当前终端暂无可复制的输出", isError = true)
                            }
                        },
                        onStartVoice = {
                            onDismiss()
                            onStartVoiceForCode()
                        },
                        onRequestGitDiff = {
                            app.desktopBridge.requestGitDiff()
                            postFeedback("已请求电脑汇总 Git 变更")
                        },
                        onRunProjectTests = {
                            app.desktopBridge.launchPrompt("检查当前项目状态并运行测试，汇报任何失败原因")
                            postFeedback("已下发项目测试与诊断任务")
                        },
                    )

                    1 -> PairingTabContent(
                        state = state,
                        installCommand = app.desktopBridge.oneLineInstallCommand(),
                        pairUriDraft = pairUriDraft,
                        isDark = isDark,
                        palette = palette,
                        terminalColors = terminalColors,
                        onPairUriChange = {
                            pairUriDraft = it.trim()
                            feedbackMsg = null
                        },
                        onCopyInstallCommand = {
                            copyToClipboard(
                                label = "Sol Desktop Bridge",
                                text = app.desktopBridge.oneLineInstallCommand(),
                                okToast = "已复制 Linux x86_64 模板，请先核对来源并配置电脑端参数",
                            )
                        },
                        onPasteClipboard = {
                            val clip = readClipboardText()
                            if (clip.startsWith("solbridge://", ignoreCase = true) ||
                                clip.startsWith("solnext://", ignoreCase = true)
                            ) {
                                pairUriDraft = clip
                                postFeedback("已从剪贴板填入配对链接，点击「建立加密配对」即可连接")
                            } else {
                                postFeedback("剪贴板中未检测到 solbridge:// 配对链接", isError = true)
                            }
                        },
                        onPickQrImage = {
                            pickQrImageLauncher.launch("image/*")
                        },
                        onSubmitPair = {
                            val res = app.desktopBridge.pairFromUri(pairUriDraft)
                            res.onSuccess { m ->
                                pairUriDraft = ""
                                postFeedback("已安全配对「${m.machineName}」，端到端加密通道已就绪")
                                activeTab = 0
                            }.onFailure { err ->
                                postFeedback(
                                    err.message ?: "配对链接格式不正确，请确认完整复制了 solbridge:// 链接",
                                    isError = true,
                                )
                            }
                        },
                        onSelectMachine = { id ->
                            app.desktopBridge.selectMachine(id)
                            activeTab = 0
                        },
                        onRemoveMachine = { id ->
                            app.desktopBridge.removeMachine(id)
                            postFeedback("已解除该电脑配对")
                        },
                    )

                    else -> ShortcutsTabContent(
                        hasMachine = state.activeMachine != null,
                        palette = palette,
                        terminalColors = terminalColors,
                        toolsExpanded = toolsExpanded,
                        selectedTool = selectedTool,
                        toolInput = toolInput,
                        toolOutput = toolOutput,
                        toolIsErr = toolIsErr,
                        onRunGitAction = { action ->
                            if (state.activeMachine == null) {
                                postFeedback("请先配对一台电脑后再执行终端指令", isError = true)
                                activeTab = 1
                            } else {
                                app.desktopBridge.launchPrompt(action.command, cli = DesktopCliKind.SHELL)
                                postFeedback("已发送指令：${action.command}")
                                activeTab = 0
                            }
                        },
                        onRequestGitDiff = {
                            if (state.activeMachine == null) {
                                postFeedback("请先配对一台电脑后再查看代码变更", isError = true)
                                activeTab = 1
                            } else {
                                app.desktopBridge.requestGitDiff()
                                postFeedback("已请求电脑汇总 Git 变更")
                                activeTab = 0
                            }
                        },
                        onRunTests = {
                            if (state.activeMachine == null) {
                                postFeedback("请先配对一台电脑后再运行测试", isError = true)
                                activeTab = 1
                            } else {
                                app.desktopBridge.launchPrompt("检查当前项目状态并运行测试，汇报任何失败原因")
                                postFeedback("已下发项目测试与诊断任务")
                                activeTab = 0
                            }
                        },
                        onStartVoice = {
                            onDismiss()
                            onStartVoiceForCode()
                        },
                        onOpenGitHub = {
                            onDismiss()
                            onOpenGitHub()
                        },
                        onToggleTools = { toolsExpanded = !toolsExpanded },
                        onSelectTool = { tool ->
                            selectedTool = tool
                            toolOutput = ""
                            toolIsErr = false
                        },
                        onToolInputChange = { toolInput = it.take(8_000) },
                        onPasteToolInput = {
                            val clip = readClipboardText()
                            if (clip.isNotBlank()) {
                                toolInput = clip.take(8_000)
                            } else {
                                postFeedback("剪贴板当前为空", isError = true)
                            }
                        },
                        onRunTool = { opOverride -> runMicroTool(opOverride) },
                        onCopyToolOutput = {
                            copyToClipboard(
                                label = selectedTool.label,
                                text = toolOutput,
                                okToast = "已复制 ${selectedTool.label} 结果",
                            )
                        },
                    )
                }
            }

            // Docked Spacious Command Composer Bar on Console Tab when paired
            if (activeTab == 0 && state.activeMachine != null) {
                HorizontalDivider(thickness = HAIRLINE_BORDER, color = palette.hairline)
                TerminalCommandComposer(
                    value = promptDraft,
                    palette = palette,
                    onValueChange = { promptDraft = it },
                    onSend = { sendDraftCommand() },
                )
            }
        }
    }
}

@Composable
private fun DesktopSheetHeader(
    state: DesktopBridgeUiState,
    isDark: Boolean,
    palette: OrbitPalette,
    onDismiss: () -> Unit,
) {
    val emeraldDot = if (isDark) Color(0xFF34D399) else Color(0xFF059669)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "远程电脑与代码终端",
                style = SolType.Title.copy(
                    fontSize = 20.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                ),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            Surface(
                onClick = onDismiss,
                shape = CircleShape,
                color = Color.Transparent,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    OrbitIcon(
                        kind = OrbitIconKind.CLOSE,
                        tint = palette.ink,
                        size = 18.dp,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ONE crisp connection status pill
            Surface(
                shape = SolShapes.Pill,
                color = palette.surfaceHigh,
                border = BorderStroke(
                    width = HAIRLINE_BORDER,
                    color = palette.border,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (state.online) emeraldDot else palette.ink3),
                    )
                    Text(
                        text = if (state.online) "已安全连接 · E2EE" else "未连接",
                        style = SolType.Label.copy(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (state.online) palette.ink else palette.ink2,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            state.activeMachine?.let { machine ->
                Text(
                    text = "${machine.machineName} · ${if (state.online) state.transportLabel else "等待上线"}",
                    style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                    color = palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DesktopSegmentedTabs(
    tabs: List<String>,
    selectedIndex: Int,
    isDark: Boolean,
    palette: OrbitPalette,
    onSelect: (Int) -> Unit,
) {
    val activeBg = if (isDark) palette.surface else palette.bg
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surfaceHigh)
            .border(HAIRLINE_BORDER, palette.hairline, RoundedCornerShape(14.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        tabs.forEachIndexed { idx, title ->
            val selected = idx == selectedIndex
            Surface(
                onClick = { onSelect(idx) },
                shape = RoundedCornerShape(11.dp),
                color = if (selected) activeBg else Color.Transparent,
                border = if (selected) BorderStroke(HAIRLINE_BORDER, palette.border) else null,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = title,
                        style = SolType.Label.copy(
                            fontSize = 13.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) palette.ink else palette.ink2,
                        maxLines = 1,
                        softWrap = false,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedbackNoticeBanner(
    message: String,
    isError: Boolean,
    palette: OrbitPalette,
    onDismiss: () -> Unit,
) {
    val bg = if (isError) palette.redSoft else palette.surfaceHigh
    val fg = if (isError) palette.red else palette.ink
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(HAIRLINE_BORDER, fg.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = message,
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = fg,
                modifier = Modifier.weight(1f),
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss),
            ) {
                OrbitIcon(kind = OrbitIconKind.CLOSE, tint = fg.copy(alpha = 0.8f), size = 13.dp)
            }
        }
    }
}

@Composable
private fun ConsoleTabContent(
    state: DesktopBridgeUiState,
    palette: OrbitPalette,
    terminalColors: TerminalSurfacePalette,
    onGoPairing: () -> Unit,
    onCopyInstallCommand: () -> Unit,
    onRespondApproval: (String, Boolean) -> Unit,
    onSelectCli: (DesktopCliKind) -> Unit,
    onInterrupt: () -> Unit,
    onRefreshStatus: () -> Unit,
    onClearConsole: () -> Unit,
    onCopyOutput: () -> Unit,
    onStartVoice: () -> Unit,
    onRequestGitDiff: () -> Unit,
    onRunProjectTests: () -> Unit,
) {
    if (state.activeMachine == null) {
        ConsoleEmptyStateCard(
            palette = palette,
            onGoPairing = onGoPairing,
            onCopyInstallCommand = onCopyInstallCommand,
        )
        return
    }

    // Surface live bridge error / offline diagnostic clearly instead of hiding lastError!
    state.lastError?.takeIf { it.isNotBlank() }?.let { errText ->
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = SolShapes.Card,
            color = palette.redSoft,
            border = BorderStroke(HAIRLINE_BORDER, palette.red.copy(alpha = 0.4f)),
        ) {
            Text(
                text = "⚠ $errText",
                style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = palette.red,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }

    // Remote Permission Approval Prompt (when awaiting user confirmation)
    state.pendingApproval?.let { apr ->
        PermissionApprovalBanner(
            approval = apr,
            palette = palette,
            terminalColors = terminalColors,
            onAllow = { onRespondApproval(apr.id, true) },
            onDeny = { onRespondApproval(apr.id, false) },
        )
    }

    // Sleek Execution Engine Switcher (honoring live installedClis reported by PC!)
    EngineSelectorRow(
        selectedCli = state.selectedCli,
        installedClis = state.installedClis,
        palette = palette,
        onSelect = onSelectCli,
    )

    // Clean Streaming Terminal Output Card
    DesktopTerminalCard(
        state = state,
        palette = palette,
        terminalColors = terminalColors,
        onInterrupt = onInterrupt,
        onRefreshStatus = onRefreshStatus,
        onClearConsole = onClearConsole,
        onCopyOutput = onCopyOutput,
    )

    // Calm Quick Session Actions
    ConsoleQuickStrip(
        palette = palette,
        onStartVoice = onStartVoice,
        onRequestGitDiff = onRequestGitDiff,
        onRunProjectTests = onRunProjectTests,
    )
}

@Composable
private fun ConsoleEmptyStateCard(
    palette: OrbitPalette,
    onGoPairing: () -> Unit,
    onCopyInstallCommand: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surface,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(palette.blueContainer),
            ) {
                MinimalTerminalMark(
                    tint = palette.onBlueContainer,
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "连接电脑，随时远程写代码",
                    style = SolType.Title.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = "通过 AES-256-GCM 端到端加密直连你的 macOS、Linux 或 Windows 开发环境。代码仓库与执行环境始终留在你的本机。",
                    style = SolType.Caption.copy(fontSize = 14.sp, lineHeight = 21.sp),
                    color = palette.ink2,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrimaryActionPill(
                    text = "前往快速配对",
                    palette = palette,
                    onClick = onGoPairing,
                    modifier = Modifier.weight(1f),
                )
                SecondaryActionPill(
                    text = "复制 Linux 模板",
                    palette = palette,
                    onClick = onCopyInstallCommand,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PermissionApprovalBanner(
    approval: PendingCliApproval,
    palette: OrbitPalette,
    terminalColors: TerminalSurfacePalette,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.redSoft,
        border = BorderStroke(HAIRLINE_BORDER, palette.red.copy(alpha = 0.42f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "需要远程授权确认",
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.red,
                )
                Text(
                    text = nativeEngineLabel(DesktopCliKind.fromId(approval.cliId)),
                    style = SolType.Label.copy(fontSize = 12.sp),
                    color = palette.red.copy(alpha = 0.85f),
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = terminalColors.bodyBg,
                border = BorderStroke(HAIRLINE_BORDER, terminalColors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = approval.prompt,
                    style = TextStyle(
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = terminalColors.stdoutInk,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(12.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrimaryActionPill(
                    text = "允许继续",
                    palette = palette,
                    onClick = onAllow,
                    modifier = Modifier.weight(1f),
                )
                SecondaryActionPill(
                    text = "拒绝",
                    palette = palette,
                    onClick = onDeny,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun EngineSelectorRow(
    selectedCli: DesktopCliKind,
    installedClis: List<String>,
    palette: OrbitPalette,
    onSelect: (DesktopCliKind) -> Unit,
) {
    val installedSet = remember(installedClis) { installedClis.map { it.lowercase() }.toSet() }
    val orderedClis = remember(installedSet) {
        if (installedSet.isEmpty()) DesktopCliKind.entries
        else DesktopCliKind.entries.sortedByDescending { it.id in installedSet }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        orderedClis.forEach { cli ->
            val selected = cli == selectedCli
            val installed = installedSet.isEmpty() || cli.id in installedSet
            Surface(
                onClick = { onSelect(cli) },
                shape = SolShapes.Pill,
                color = if (selected) palette.blueContainer else palette.surface,
                border = BorderStroke(
                    width = HAIRLINE_BORDER,
                    color = if (selected) palette.blue.copy(alpha = 0.45f) else palette.border,
                ),
                modifier = Modifier.alpha(if (installed || selected) 1f else 0.48f),
            ) {
                Text(
                    text = if (installed) nativeEngineLabel(cli) else "${nativeEngineLabel(cli)} (未检出)",
                    style = SolType.Label.copy(
                        fontSize = 12.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) palette.onBlueContainer else palette.ink2,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
private fun DesktopTerminalCard(
    state: DesktopBridgeUiState,
    palette: OrbitPalette,
    terminalColors: TerminalSurfacePalette,
    onInterrupt: () -> Unit,
    onRefreshStatus: () -> Unit,
    onClearConsole: () -> Unit,
    onCopyOutput: () -> Unit,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(state.lines.size) {
        if (state.lines.isNotEmpty()) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    val workspaceLabel = state.cwd.ifBlank {
        state.activeMachine?.defaultWorkspace.orEmpty().ifBlank { "~/workspace" }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = terminalColors.bodyBg,
        border = BorderStroke(HAIRLINE_BORDER, terminalColors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Terminal Chrome Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(terminalColors.headerBg)
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                state.busy -> palette.amber
                                state.online -> palette.green
                                else -> terminalColors.mutedInk
                            },
                        ),
                )
                Text(
                    text = workspaceLabel,
                    style = TextStyle(
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = terminalColors.cwdInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (state.busy) {
                    Surface(
                        onClick = onInterrupt,
                        shape = SolShapes.Pill,
                        color = palette.redSoft,
                        border = BorderStroke(HAIRLINE_BORDER, palette.red.copy(alpha = 0.35f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OrbitIcon(kind = OrbitIconKind.STOP, tint = palette.red, size = 12.dp)
                            Text(
                                text = "中断",
                                style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.red,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                TerminalHeaderIconButton(
                    icon = OrbitIconKind.REFRESH,
                    tint = terminalColors.mutedInk,
                    onClick = onRefreshStatus,
                )

                if (state.lines.isNotEmpty()) {
                    TerminalHeaderIconButton(
                        icon = OrbitIconKind.TRASH,
                        tint = terminalColors.mutedInk,
                        onClick = onClearConsole,
                    )
                }

                // Crisp Copy Output Button
                Surface(
                    onClick = onCopyOutput,
                    enabled = state.lines.isNotEmpty(),
                    shape = SolShapes.Pill,
                    color = terminalColors.bodyBg,
                    border = BorderStroke(HAIRLINE_BORDER, terminalColors.border),
                    modifier = Modifier.alpha(if (state.lines.isNotEmpty()) 1f else 0.45f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        OrbitIcon(
                            kind = OrbitIconKind.COPY,
                            tint = terminalColors.stdoutInk,
                            size = 13.dp,
                        )
                        Text(
                            text = "复制",
                            style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = terminalColors.stdoutInk,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            HorizontalDivider(thickness = HAIRLINE_BORDER, color = terminalColors.divider)

            // Monospace Streaming Log Viewport
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 210.dp, max = 320.dp)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.lines.isEmpty()) {
                    Text(
                        text = "❯ 会话已就绪",
                        style = TextStyle(
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = terminalColors.cwdInk,
                    )
                    Text(
                        text = "在下方输入代码任务或终端指令，电脑端的实时流式输出与执行进度会在此呈现。",
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 20.sp),
                        color = terminalColors.mutedInk,
                    )
                } else {
                    state.lines.takeLast(60).forEach { ln ->
                        if (ln.stream == "user") {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = terminalColors.userBg,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "❯ ${ln.text}",
                                    style = TextStyle(
                                        fontSize = 12.5.sp,
                                        lineHeight = 19.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = terminalColors.userInk,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        } else {
                            val tint = when (ln.stream) {
                                "stderr" -> terminalColors.stderrInk
                                "system" -> terminalColors.systemInk
                                "git" -> terminalColors.gitInk
                                else -> terminalColors.stdoutInk
                            }
                            Text(
                                text = ln.text,
                                style = TextStyle(
                                    fontSize = 12.5.sp,
                                    lineHeight = 19.sp,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = tint,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalHeaderIconButton(
    icon: OrbitIconKind,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
    ) {
        OrbitIcon(kind = icon, tint = tint, size = 14.dp)
    }
}

@Composable
private fun ConsoleQuickStrip(
    palette: OrbitPalette,
    onStartVoice: () -> Unit,
    onRequestGitDiff: () -> Unit,
    onRunProjectTests: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            onClick = onStartVoice,
            shape = RoundedCornerShape(13.dp),
            color = palette.surface,
            border = BorderStroke(HAIRLINE_BORDER, palette.border),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                OrbitIcon(kind = OrbitIconKind.MIC, tint = palette.blue, size = 15.dp)
                Text(
                    text = "语音指挥",
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        Surface(
            onClick = onRequestGitDiff,
            shape = RoundedCornerShape(13.dp),
            color = palette.surface,
            border = BorderStroke(HAIRLINE_BORDER, palette.border),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                Text(
                    text = "查看变更",
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        Surface(
            onClick = onRunProjectTests,
            shape = RoundedCornerShape(13.dp),
            color = palette.surface,
            border = BorderStroke(HAIRLINE_BORDER, palette.border),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                Text(
                    text = "运行测试",
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun TerminalCommandComposer(
    value: String,
    palette: OrbitPalette,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    val canSend = value.isNotBlank()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SHEET_H_MARGIN, vertical = 14.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = palette.composerBg,
            border = BorderStroke(HAIRLINE_BORDER, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp)
                    .padding(start = 16.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = "向电脑发送指令或代码任务...",
                            style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 20.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        textStyle = SolType.Body.copy(
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                            color = palette.ink,
                        ),
                        cursorBrush = SolidColor(palette.blue),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Surface(
                    onClick = onSend,
                    enabled = canSend,
                    shape = RoundedCornerShape(13.dp),
                    color = if (canSend) palette.blue else palette.surfaceHigh,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OrbitIcon(
                            kind = OrbitIconKind.SEND,
                            tint = if (canSend) palette.onBlue else palette.ink3,
                            size = 15.dp,
                        )
                        Text(
                            text = "发送",
                            style = SolType.Label.copy(
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (canSend) palette.onBlue else palette.ink3,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingTabContent(
    state: DesktopBridgeUiState,
    installCommand: String,
    pairUriDraft: String,
    isDark: Boolean,
    palette: OrbitPalette,
    terminalColors: TerminalSurfacePalette,
    onPairUriChange: (String) -> Unit,
    onCopyInstallCommand: () -> Unit,
    onPasteClipboard: () -> Unit,
    onPickQrImage: () -> Unit,
    onSubmitPair: () -> Unit,
    onSelectMachine: (String) -> Unit,
    onRemoveMachine: (String) -> Unit,
) {
    // Step 1: Launch Bridge Command on Desktop
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surface,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StepHeadingRow(
                step = "01",
                title = "在电脑终端启动加密桥接",
                palette = palette,
            )
            Text(
                text = "请先在自己的电脑上配置兼容的 sol-bridge v2。下面是 Linux x86_64 模板，需替换占位参数、核对中继与工作区，不能直接运行。切勿向他人发送配对链接或二维码。",
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink2,
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = terminalColors.bodyBg,
                border = BorderStroke(HAIRLINE_BORDER, terminalColors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = installCommand,
                    style = TextStyle(
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = terminalColors.stdoutInk,
                    modifier = Modifier.padding(13.dp),
                )
            }
            SecondaryActionPill(
                text = "复制 Linux 启动模板",
                icon = OrbitIconKind.COPY,
                palette = palette,
                onClick = onCopyInstallCommand,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // Step 2: Paste Pairing URI or Decode QR Image
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surface,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StepHeadingRow(
                step = "02",
                title = "输入配对链接或识别二维码",
                palette = palette,
            )
            Text(
                text = "粘贴自己电脑提供的 solbridge://v2 链接，或选择配对二维码截图。核对设备后再配对。",
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink2,
            )

            CleanTextFieldBox(
                value = pairUriDraft,
                onValueChange = onPairUriChange,
                placeholder = "solbridge://v2?…",
                sensitive = true,
                palette = palette,
                monospace = true,
                singleLine = true,
            )

            PrimaryActionPill(
                text = "建立加密配对",
                enabled = pairUriDraft.isNotBlank(),
                palette = palette,
                onClick = onSubmitPair,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecondaryActionPill(
                    text = "从剪贴板粘贴",
                    palette = palette,
                    onClick = onPasteClipboard,
                    modifier = Modifier.weight(1f),
                )
                SecondaryActionPill(
                    text = "识别二维码图片",
                    icon = OrbitIconKind.PHOTO,
                    palette = palette,
                    onClick = onPickQrImage,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    // Paired Computers List
    if (state.pairedMachines.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "已配对电脑 (${state.pairedMachines.size})",
                style = SolType.Label.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink2,
                modifier = Modifier.padding(start = 4.dp),
            )

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.surface,
                border = BorderStroke(HAIRLINE_BORDER, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    state.pairedMachines.forEachIndexed { idx, machine ->
                        val isActive = machine.machineId == state.activeMachineId
                        val emeraldDot = if (isDark) Color(0xFF34D399) else Color(0xFF059669)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectMachine(machine.machineId) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isActive && state.online -> emeraldDot
                                            isActive -> palette.blue
                                            else -> palette.ink3.copy(alpha = 0.45f)
                                        },
                                    ),
                            )

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = machine.machineName,
                                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (isActive) {
                                        Surface(
                                            shape = SolShapes.Pill,
                                            color = palette.blueContainer,
                                        ) {
                                            Text(
                                                text = "当前",
                                                style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.onBlueContainer,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = machine.defaultWorkspace.ifBlank {
                                        machine.lanUrl.ifBlank { machine.relayUrl }
                                    },
                                    style = TextStyle(
                                        fontSize = 12.5.sp,
                                        lineHeight = 17.sp,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Text(
                                text = "解绑",
                                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                color = palette.red,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onRemoveMachine(machine.machineId) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }

                        if (idx < state.pairedMachines.lastIndex) {
                            HorizontalDivider(
                                thickness = HAIRLINE_BORDER,
                                color = palette.hairline,
                                modifier = Modifier.padding(start = 37.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutsTabContent(
    hasMachine: Boolean,
    palette: OrbitPalette,
    terminalColors: TerminalSurfacePalette,
    toolsExpanded: Boolean,
    selectedTool: QuickDevTool,
    toolInput: String,
    toolOutput: String,
    toolIsErr: Boolean,
    onRunGitAction: (GitQuickAction) -> Unit,
    onRequestGitDiff: () -> Unit,
    onRunTests: () -> Unit,
    onStartVoice: () -> Unit,
    onOpenGitHub: () -> Unit,
    onToggleTools: () -> Unit,
    onSelectTool: (QuickDevTool) -> Unit,
    onToolInputChange: (String) -> Unit,
    onPasteToolInput: () -> Unit,
    onRunTool: (String?) -> Unit,
    onCopyToolOutput: () -> Unit,
) {
    // 1. Git Quick Commands 2×2 Grid
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "Git 快捷指令",
            style = SolType.Label.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink2,
            modifier = Modifier.padding(start = 4.dp),
        )

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GIT_QUICK_ACTIONS.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pair.forEach { action ->
                        Surface(
                            onClick = { onRunGitAction(action) },
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surface,
                            border = BorderStroke(HAIRLINE_BORDER, palette.border),
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = action.label,
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = action.command,
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Workflows & Integrations
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "工作流与协作",
            style = SolType.Label.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink2,
            modifier = Modifier.padding(start = 4.dp),
        )

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = palette.surface,
            border = BorderStroke(HAIRLINE_BORDER, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                ShortcutListRow(
                    title = "汇总 Git 改动全景",
                    subtitle = if (hasMachine) "读取状态、改动统计与近期提交" else "需先配对电脑",
                    palette = palette,
                    onClick = onRequestGitDiff,
                )
                HorizontalDivider(
                    thickness = HAIRLINE_BORDER,
                    color = palette.hairline,
                    modifier = Modifier.padding(start = 16.dp),
                )
                ShortcutListRow(
                    title = "自动运行项目测试",
                    subtitle = if (hasMachine) "检查工作区状态并汇报失败原因" else "需先配对电脑",
                    palette = palette,
                    onClick = onRunTests,
                )
                HorizontalDivider(
                    thickness = HAIRLINE_BORDER,
                    color = palette.hairline,
                    modifier = Modifier.padding(start = 16.dp),
                )
                ShortcutListRow(
                    title = "语音指挥写代码",
                    subtitle = "切换语音对话直接驱动电脑端编码",
                    palette = palette,
                    onClick = onStartVoice,
                )
                HorizontalDivider(
                    thickness = HAIRLINE_BORDER,
                    color = palette.hairline,
                    modifier = Modifier.padding(start = 16.dp),
                )
                ShortcutListRow(
                    title = "GitHub 代码仓库",
                    subtitle = "浏览仓库、议题与代码合并请求",
                    palette = palette,
                    onClick = onOpenGitHub,
                )
            }
        }
    }

    // 3. Built-in 0ms Local Developer Utilities
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surface,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleTools),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = "离线开发工具",
                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = "JSON · JWT · SHA-256 · Cron · Base64",
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Surface(
                    onClick = onToggleTools,
                    shape = SolShapes.Pill,
                    color = if (toolsExpanded) palette.blueContainer else palette.surfaceHigh,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (toolsExpanded) "收起" else "展开",
                            style = SolType.Label.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = if (toolsExpanded) palette.onBlueContainer else palette.ink2,
                        )
                        OrbitIcon(
                            kind = if (toolsExpanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                            tint = if (toolsExpanded) palette.onBlueContainer else palette.ink2,
                            size = 13.dp,
                        )
                    }
                }
            }

            AnimatedVisibility(visible = toolsExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickDevTool.entries.forEach { tool ->
                            val chosen = selectedTool == tool
                            Surface(
                                onClick = { onSelectTool(tool) },
                                shape = SolShapes.Pill,
                                color = if (chosen) palette.blueContainer else palette.surfaceHigh,
                                border = BorderStroke(
                                    width = HAIRLINE_BORDER,
                                    color = if (chosen) palette.blue.copy(alpha = 0.4f) else palette.hairline,
                                ),
                            ) {
                                Text(
                                    text = tool.label,
                                    style = SolType.Label.copy(
                                        fontSize = 12.5.sp,
                                        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (chosen) palette.onBlueContainer else palette.ink2,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }

                    CleanTextFieldBox(
                        value = toolInput,
                        onValueChange = onToolInputChange,
                        placeholder = selectedTool.placeholder,
                        palette = palette,
                        monospace = true,
                        singleLine = false,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (selectedTool == QuickDevTool.BASE64) {
                            PrimaryActionPill(
                                text = "Base64 编码",
                                enabled = toolInput.isNotBlank(),
                                palette = palette,
                                onClick = { onRunTool("base64_encode") },
                                modifier = Modifier.weight(1f),
                            )
                            SecondaryActionPill(
                                text = "Base64 解码",
                                enabled = toolInput.isNotBlank(),
                                palette = palette,
                                onClick = { onRunTool("base64_decode") },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            PrimaryActionPill(
                                text = "立即处理",
                                enabled = toolInput.isNotBlank(),
                                palette = palette,
                                onClick = { onRunTool(null) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        SecondaryActionPill(
                            text = "粘贴",
                            palette = palette,
                            onClick = onPasteToolInput,
                        )
                    }

                    if (toolOutput.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (toolIsErr) palette.redSoft else terminalColors.bodyBg,
                            border = BorderStroke(
                                width = HAIRLINE_BORDER,
                                color = if (toolIsErr) palette.red.copy(alpha = 0.35f) else terminalColors.border,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = toolOutput.take(2_400),
                                    style = TextStyle(
                                        fontSize = 12.5.sp,
                                        lineHeight = 19.sp,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = if (toolIsErr) palette.red else terminalColors.stdoutInk,
                                )
                                if (!toolIsErr) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        Surface(
                                            onClick = onCopyToolOutput,
                                            shape = SolShapes.Pill,
                                            color = terminalColors.headerBg,
                                            border = BorderStroke(HAIRLINE_BORDER, terminalColors.border),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                OrbitIcon(
                                                    kind = OrbitIconKind.COPY,
                                                    tint = palette.blue,
                                                    size = 13.dp,
                                                )
                                                Text(
                                                    text = "复制结果",
                                                    style = SolType.Label.copy(
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Medium,
                                                    ),
                                                    color = palette.blue,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutListRow(
    title: String,
    subtitle: String,
    palette: OrbitPalette,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                color = palette.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        OrbitIcon(
            kind = OrbitIconKind.CHEVRON_RIGHT,
            tint = palette.ink3,
            size = 16.dp,
        )
    }
}

@Composable
private fun StepHeadingRow(
    step: String,
    title: String,
    palette: OrbitPalette,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = SolShapes.Pill,
            color = palette.blueContainer,
        ) {
            Text(
                text = step,
                style = TextStyle(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                ),
                color = palette.onBlueContainer,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
        Text(
            text = title,
            style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
            color = palette.ink,
        )
    }
}

@Composable
private fun CleanTextFieldBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: OrbitPalette,
    monospace: Boolean = false,
    singleLine: Boolean = true,
    sensitive: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = palette.composerBg,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (singleLine) 48.dp else 84.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = TextStyle(
                        fontSize = if (monospace) 13.sp else 14.sp,
                        lineHeight = 19.sp,
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    ),
                    color = palette.ink3,
                    maxLines = if (singleLine) 1 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                keyboardOptions = if (sensitive) KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                ) else KeyboardOptions.Default,
                visualTransformation = if (sensitive) androidx.compose.ui.text.input.PasswordVisualTransformation()
                    else androidx.compose.ui.text.input.VisualTransformation.None,
                maxLines = if (singleLine) 1 else 5,
                textStyle = TextStyle(
                    fontSize = if (monospace) 13.sp else 14.sp,
                    lineHeight = 19.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    color = palette.ink,
                ),
                cursorBrush = SolidColor(palette.blue),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PrimaryActionPill(
    text: String,
    palette: OrbitPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(13.dp),
        color = if (enabled) palette.blue else palette.surfaceHigh,
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Text(
                text = text,
                style = SolType.Label.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (enabled) palette.onBlue else palette.ink3,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SecondaryActionPill(
    text: String,
    palette: OrbitPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: OrbitIconKind? = null,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(13.dp),
        color = palette.surfaceHigh,
        border = BorderStroke(HAIRLINE_BORDER, palette.border),
        modifier = modifier
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.45f),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
            modifier = Modifier.padding(horizontal = 14.dp),
        ) {
            if (icon != null) {
                OrbitIcon(kind = icon, tint = palette.ink, size = 15.dp)
            }
            Text(
                text = text,
                style = SolType.Label.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = palette.ink,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun MinimalTerminalMark(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = (w * 0.085f).coerceIn(1.5.dp.toPx(), 2.2.dp.toPx())
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.1f, h * 0.16f),
            size = Size(w * 0.8f, h * 0.68f),
            cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
            style = stroke,
        )
        val chevron = Path().apply {
            moveTo(w * 0.28f, h * 0.40f)
            lineTo(w * 0.44f, h * 0.52f)
            lineTo(w * 0.28f, h * 0.64f)
        }
        drawPath(chevron, color = tint, style = stroke)
        drawLine(
            color = tint,
            start = Offset(w * 0.52f, h * 0.64f),
            end = Offset(w * 0.72f, h * 0.64f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

private data class LocalDevToolResult(
    val output: String,
    val isError: Boolean = false,
)

/**
 * 0ms on-device developer utilities powered directly by `SolSuperToolkitEngine`.
 */
private fun executeLocalDevUtility(op: String, input: String): LocalDevToolResult {
    val raw = input.trim()
    if (raw.isEmpty()) return LocalDevToolResult("请先输入需要处理的内容", isError = true)

    val out = SolSuperToolkitEngine.execute(
        op = op,
        input = if (op == "sha256" || op == "base64_encode") input else raw,
    )
    if (out.startsWith("✗")) {
        val friendly = when (op) {
            "json_pretty" -> "内容看起来不是完整的 JSON，请检查括号、引号或逗号"
            "jwt_decode" -> "JWT 格式不太对，请确认粘贴了完整的令牌字符串"
            "cron_explain" -> "请输入标准 5 段 Cron 表达式（分 时 日 月 周），例如：0 9 * * 1-5"
            "base64_decode" -> "无法按 Base64 解码，请确认内容没有多余空格或非法字符"
            else -> "输入格式不太符合要求，检查后再试试吧"
        }
        return LocalDevToolResult(friendly, isError = true)
    }
    return LocalDevToolResult(out.trim(), isError = false)
}
