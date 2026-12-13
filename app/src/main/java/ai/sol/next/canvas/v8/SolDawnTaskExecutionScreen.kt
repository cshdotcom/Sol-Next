/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.canvas.rememberSolMarkdown
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.ui.SolGenerativeUiSpec
import ai.sol.next.session.SolSessionHub
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DawnLightBgTop = DawnTokens.BgTop
private val DawnLightBgMid = DawnTokens.BgMid
private val DawnLightBgBot = DawnTokens.BgBot
private val DawnCardBg = DawnTokens.PearlOpaque
private val DawnCardBorder = DawnTokens.Silver
private val DawnInk = DawnTokens.Ink
private val DawnInk2 = DawnTokens.Ink2
private val DawnInk3 = DawnTokens.Ink3
private val DawnRoyalBlue = DawnTokens.Blue
private val DawnRoyalBlueSoft = DawnTokens.BlueSoft
private val DawnEmerald = DawnTokens.Green
private val DawnEmeraldSoft = DawnTokens.GreenSoft
private val DawnAmber = DawnTokens.Amber
private val DawnAmberSoft = DawnTokens.GoldSoft
private val DawnDivider = DawnTokens.Divider

private enum class StepPhaseState { DONE, ACTIVE, PENDING }

private data class StructuredPhase(
    val title: String,
    val state: StepPhaseState,
    val timeLabel: String,
    val subSteps: List<Pair<Boolean, String>> = emptyList(),
)

private data class TimelineEntry(
    val time: String,
    val text: String,
)

/** Live state of the background virtual screen, shown on Screens 1 & 2. */
data class SolVirtualScreenStatus(
    val active: Boolean = false,
    val ready: Boolean = false,
    val appName: String = "",
)

/**
 * Screen 2 — `任务执行` (Task Execution & Live Visualization).
 *
 * Editorial Dawn Orbit design with:
 *  - Inline collapsible live Virtual Screen preview card inside the scroll list (ZERO occlusion!)
 *  - Consistent progress math + tabular numerals (`tnum`) + real recorded step timestamps
 *  - Explicit `isStopped` state (neutral `"已停止"` pill + `"重新执行"`, never green `"已完成"`)
 *  - Responsive 2×2 GenUI metric grid + `"bad"`/`"danger"` red tone + defensive string sanitizer
 *  - Live inline voice-steering bar when `"说话随时调整"` is active
 */
@Composable
fun SolDawnTaskExecutionScreen(
    persistedTurns: List<SolConversationStore.PersistedTurn>,
    liveTurn: SolSessionHub.LiveTurn?,
    richGenUi: Map<String, SolGenerativeUiSpec>,
    vDisplayActive: Boolean,
    pinnedShortcuts: List<String>,
    onBackToHome: () -> Unit,
    onStopTask: () -> Unit,
    onResumeTask: (String, List<String>) -> Unit,
    onRunPrompt: (String) -> Unit,
    onTogglePinShortcut: (String) -> Unit,
    onExpandVirtualPhone: () -> Unit,
    onStartVoiceSteer: () -> Unit,
    modifier: Modifier = Modifier,
    virtualScreen: SolVirtualScreenStatus = SolVirtualScreenStatus(),
    virtualFrame: Bitmap? = null,
    onOpenVirtualScreen: () -> Unit = onExpandVirtualPhone,
    onBringVirtualToFront: () -> Unit = {},
    onOpenModelSettings: () -> Unit = {},
    voiceState: SolLiveVoiceEngine.VoiceState = SolLiveVoiceEngine.VoiceState(),
    onStopVoice: () -> Unit = {},
    keepScreenOn: Boolean = true,
    touchGuard: Boolean = true,
    onToggleKeepScreenOn: (Boolean) -> Unit = {},
    onToggleTouchGuard: (Boolean) -> Unit = {},
    onLocalGenUiAction: (SolSessionHub.LocalGenUiAction) -> String? = { null },
    archivedReportCount: Int = 0,
    onOpenReportArchive: () -> Unit = {},
    onMergeThreadReports: () -> Unit = {},
    onPushToFeishu: ((String, String) -> Unit)? = null,
    onPushToWechat: ((String, String) -> Unit)? = null,
    onEditCurrentReport: ((id: String, title: String, body: String) -> Unit)? = null,
    onExportCurrentReport: ((id: String, title: String, body: String, roundIndex: Int) -> Unit)? = null,
    onDeleteCurrentReport: ((id: String, title: String) -> Unit)? = null,
    onSaveAsTeachRepeatMacro: ((title: String, intent: String, logs: List<String>) -> Unit)? = null,
    onScheduleTaskAsRoutine: ((title: String, intent: String) -> Unit)? = null,
) {
    val reduceMotion = SolTheme.reduceMotion
    var menuExpanded by remember { mutableStateOf(false) }

    // Allow viewing ANY earlier round in this thread seamlessly — never trapped on `lastOrNull()`!
    val latestPersisted = persistedTurns.lastOrNull()
    val activeTurn = liveTurn?.takeIf { it.active }
    var selectedRoundTurnId by remember(latestPersisted?.id, activeTurn?.id) { mutableStateOf<String?>(null) }
    val selectedPersisted = remember(persistedTurns, selectedRoundTurnId, activeTurn) {
        if (activeTurn != null || selectedRoundTurnId == null) null
        else persistedTurns.firstOrNull { it.id == selectedRoundTurnId }
    }
    val viewingHistoricalRound = selectedPersisted != null && selectedPersisted.id != latestPersisted?.id
    val selectedRoundIndex = remember(persistedTurns, selectedPersisted) {
        if (selectedPersisted == null) persistedTurns.size
        else (persistedTurns.indexOfFirst { it.id == selectedPersisted.id } + 1).coerceAtLeast(1)
    }

    val displayIntent = when {
        activeTurn != null -> activeTurn.intentText
        selectedPersisted != null -> selectedPersisted.intentText
        else -> liveTurn?.intentText ?: latestPersisted?.intentText.orEmpty()
    }
    val displayReply = when {
        activeTurn != null -> activeTurn.streamedReply
        selectedPersisted != null -> selectedPersisted.replyText
        else -> liveTurn?.streamedReply ?: latestPersisted?.replyText.orEmpty()
    }
    val displayLogs = when {
        activeTurn != null -> activeTurn.logs
        selectedPersisted != null -> selectedPersisted.logs
        else -> liveTurn?.logs ?: latestPersisted?.logs.orEmpty()
    }
    val displayError = when {
        activeTurn != null -> activeTurn.errorMsg
        selectedPersisted != null -> selectedPersisted.errorMsg
        else -> liveTurn?.errorMsg ?: latestPersisted?.errorMsg
    }
    val displayTurnId = when {
        activeTurn != null -> activeTurn.id
        selectedPersisted != null -> selectedPersisted.id
        else -> liveTurn?.id ?: latestPersisted?.id.orEmpty()
    }
    val displayGenUi = when {
        activeTurn != null -> activeTurn.genUi
        selectedPersisted != null -> richGenUi[selectedPersisted.id]
        else -> liveTurn?.genUi ?: richGenUi[displayTurnId]
    }
    val displayMediaAttachments = when {
        activeTurn != null -> activeTurn.mediaAttachments
        selectedPersisted != null -> selectedPersisted.mediaAttachments
        else -> liveTurn?.mediaAttachments?.takeIf { it.isNotEmpty() }
            ?: latestPersisted?.mediaAttachments.orEmpty()
    }
    val displayTotalMs = when {
        activeTurn != null -> activeTurn.totalMs
        selectedPersisted != null -> selectedPersisted.totalMs
        else -> liveTurn?.totalMs ?: latestPersisted?.totalMs
    }
    val createdAtMs = remember(displayTurnId, selectedPersisted?.createdAtMs, latestPersisted?.createdAtMs) {
        selectedPersisted?.createdAtMs ?: latestPersisted?.createdAtMs ?: System.currentTimeMillis()
    }
    val isRunning = activeTurn != null
    val hasTask = displayIntent.isNotBlank()
    val isPinned = displayIntent.trim() in pinnedShortcuts
    val isStopped = !isRunning && displayError.isNullOrBlank() && (
        (!viewingHistoricalRound && liveTurn?.statusHint?.contains("停止") == true) ||
            displayReply.trim() == "已停止本次执行。" ||
            displayReply.contains("已手动停止")
        )
    val isPartialReport = !isRunning && !isStopped && displayError.isNullOrBlank() && (
        (!viewingHistoricalRound && liveTurn?.statusHint?.contains("待核验") == true) ||
            displayReply.contains("安全暂停")
        )

    // Real recorded timestamps per phase (never calls System.currentTimeMillis() during composition!)
    val phaseTimes = remember(displayTurnId) { mutableStateMapOf<Int, Long>() }
    val endTimestampMs = remember(displayTurnId, createdAtMs, displayTotalMs, isRunning) {
        if (!isRunning && displayTotalMs != null && displayTotalMs > 0L) {
            createdAtMs + displayTotalMs
        } else {
            phaseTimes[3] ?: phaseTimes[2] ?: createdAtMs
        }
    }

    val rawHumanSteps = remember(displayLogs) { extractCleanSteps(displayLogs) }

    LaunchedEffect(displayTurnId, isRunning, rawHumanSteps.size, displayReply.isNotEmpty()) {
        if (displayTurnId.isBlank()) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (0 !in phaseTimes) phaseTimes[0] = createdAtMs
        if (rawHumanSteps.isNotEmpty() || !isRunning) {
            if (1 !in phaseTimes) phaseTimes[1] = if (isRunning) now else createdAtMs
            if (2 !in phaseTimes) phaseTimes[2] = now
        }
        if (!isRunning && displayError.isNullOrBlank() && !isStopped && displayReply.isNotBlank()) {
            if (3 !in phaseTimes) {
                phaseTimes[3] = if (displayTotalMs != null && displayTotalMs > 0L) createdAtMs + displayTotalMs else now
            }
        }
    }

    val phases = remember(displayIntent, rawHumanSteps, displayReply, displayError, isRunning, isStopped, createdAtMs, endTimestampMs, phaseTimes.size) {
        buildStructuredPhases(
            intent = displayIntent,
            humanSteps = rawHumanSteps,
            reply = displayReply,
            errorMsg = displayError,
            active = isRunning,
            stopped = isStopped,
            createdAtMs = createdAtMs,
            phaseTimes = phaseTimes.toMap(),
            endMs = endTimestampMs,
        )
    }

    val completedPhases = phases.count { it.state == StepPhaseState.DONE }
    val totalPhases = phases.size.coerceAtLeast(1)
    val activePhaseIdx = phases.indexOfFirst { it.state == StepPhaseState.ACTIVE }
    val currentStepNum = if (activePhaseIdx >= 0) (activePhaseIdx + 1) else completedPhases.coerceAtMost(totalPhases)

    val rawProgress = when {
        !hasTask -> 0f
        !isRunning && !isStopped && displayError.isNullOrBlank() && displayReply.isNotBlank() -> 1f
        isStopped || !displayError.isNullOrBlank() -> (completedPhases.toFloat() / totalPhases).coerceIn(0.25f, 0.75f)
        completedPhases >= 2 -> {
            val subBoost = (rawHumanSteps.size.coerceAtMost(5) / 5f) * 0.28f
            (0.55f + subBoost).coerceIn(0.55f, 0.88f)
        }
        completedPhases == 1 -> 0.32f
        else -> 0.18f
    }
    val animatedProgress by animateFloatAsState(
        targetValue = rawProgress,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 420),
        label = "task_progress",
    )
    val pctText = "${(animatedProgress * 100).toInt()}%"
    val progressStepLabel = when {
        !isRunning && !isStopped && displayError.isNullOrBlank() && displayReply.isNotBlank() -> "$totalPhases / $totalPhases"
        isStopped -> "已停在第 $currentStepNum / $totalPhases 步"
        isRunning -> "第 $currentStepNum / $totalPhases 步"
        else -> "$completedPhases / $totalPhases"
    }

    val timeline = remember(displayIntent, rawHumanSteps, displayReply, displayError, isRunning, isStopped, createdAtMs, endTimestampMs) {
        buildTimelineEntries(
            intent = displayIntent,
            humanSteps = rawHumanSteps,
            reply = displayReply,
            errorMsg = displayError,
            active = isRunning,
            stopped = isStopped,
            createdAtMs = createdAtMs,
            endMs = endTimestampMs,
        )
    }

    // Inline collapsible live virtual screen preview (default open while task runs in VD, auto-collapses when finished)
    var previewExpanded by remember(displayTurnId) { mutableStateOf(virtualScreen.active && isRunning) }
    var stepsExpanded by remember(displayTurnId, isRunning) { mutableStateOf(isRunning) }
    val listState = rememberLazyListState()
    LaunchedEffect(virtualScreen.active, isRunning) {
        if (virtualScreen.active && isRunning) {
            previewExpanded = true
        } else if (!isRunning) {
            previewExpanded = false
        }
    }
    LaunchedEffect(displayTurnId, isRunning, displayReply.isNotBlank()) {
        if (!isRunning && (displayReply.isNotBlank() || displayGenUi != null)) {
            runCatching { listState.animateScrollToItem(0) }
        }
    }

    val safeFrameBitmap: ImageBitmap? = remember(virtualFrame) {
        virtualFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            ?.let { bmp -> runCatching { bmp.asImageBitmap() }.getOrNull() }
    }

    Box(
        modifier
            .fillMaxSize()
            .testTag("sol-dawn-task-execution")
            .background(
                Brush.verticalGradient(
                    0.0f to DawnLightBgTop,
                    0.52f to DawnLightBgMid,
                    1.0f to DawnLightBgBot,
                ),
            ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top Bar: < 任务执行 ⋮ (>=48dp touch targets)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .dawnPressable(onClick = onBackToHome, label = "返回语音主屏", pressedScale = 0.86f),
                    contentAlignment = Alignment.Center,
                ) {
                    DawnBackChevron(color = DawnInk)
                }

                val i18n = ai.sol.next.i18n.LocalSolStrings.current
                Text(
                    text = i18n.tasksTitle,
                    style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                    color = DawnInk,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )

                Box {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .dawnPressable(onClick = { menuExpanded = true }, label = "更多操作", pressedScale = 0.86f),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnMoreDots(color = DawnInk)
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        shape = RoundedCornerShape(18.dp),
                        containerColor = DawnTokens.PearlOpaque,
                        shadowElevation = 14.dp,
                        border = BorderStroke(0.85.dp, DawnCardBorder),
                    ) {
                        if (isRunning) {
                            DropdownMenuItem(
                                text = { Text(ai.sol.next.i18n.SolLabels.show("停止当前任务"), style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnTokens.Red) },
                                onClick = {
                                    menuExpanded = false
                                    onStopTask()
                                },
                            )
                        }
                        if (hasTask) {
                            DropdownMenuItem(
                                text = { Text(if (isPinned) "取消常用" else "存为常用", style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnInk) },
                                onClick = {
                                    menuExpanded = false
                                    onTogglePinShortcut(displayIntent)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (archivedReportCount > 0) "历史任务报告档案 ($archivedReportCount)" else "历史任务报告档案",
                                    style = SolType.Body.copy(fontSize = 14.5.sp),
                                    color = DawnRoyalBlue,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenReportArchive()
                            },
                        )
                        if (persistedTurns.size >= 2) {
                            DropdownMenuItem(
                                text = { Text(ai.sol.next.i18n.SolLabels.show("汇总本会话全部轮次报告"), style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnInk) },
                                onClick = {
                                    menuExpanded = false
                                    onMergeThreadReports()
                                },
                            )
                        }
                        if (vDisplayActive || virtualScreen.active) {
                            DropdownMenuItem(
                                text = { Text(ai.sol.next.i18n.SolLabels.show("打开悬浮操控窗"), style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnInk) },
                                onClick = {
                                    menuExpanded = false
                                    onExpandVirtualPhone()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (keepScreenOn) "任务常亮屏：已开启" else "任务常亮屏：已关闭",
                                    style = SolType.Body.copy(fontSize = 14.5.sp),
                                    color = if (keepScreenOn) DawnRoyalBlue else DawnInk,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleKeepScreenOn(!keepScreenOn)
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (touchGuard) "防误触保护：已开启" else "防误触保护：已关闭",
                                    style = SolType.Body.copy(fontSize = 14.5.sp),
                                    color = if (touchGuard) DawnRoyalBlue else DawnInk,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleTouchGuard(!touchGuard)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(ai.sol.next.i18n.SolLabels.show("返回首页"), style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnInk) },
                            onClick = {
                                menuExpanded = false
                                onBackToHome()
                            },
                        )
                    }
                }
            }

            if (!hasTask) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .dawnGlass(shape = RoundedCornerShape(20.dp), fill = DawnCardBg, borderColor = DawnCardBorder, elevation = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnTaskCalendarGlyph(color = DawnRoyalBlue)
                    }
                    val i18nEmpty = ai.sol.next.i18n.LocalSolStrings.current
                    Spacer(Modifier.height(16.dp))
                    Text(i18nEmpty.noTasksTitle, style = SolType.Title.copy(fontSize = 17.sp), color = DawnInk)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        i18nEmpty.noTasksDesc,
                        style = SolType.Caption.copy(lineHeight = 20.sp),
                        color = DawnInk2,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(22.dp))
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnRoyalBlue)
                            .dawnPressable(onClick = onBackToHome, pressedScale = 0.94f, strongHaptic = true)
                            .padding(horizontal = 26.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(i18nEmpty.goSpeakBtn, style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = Color.White)
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Multi-Round Report Switcher Strip: switch back to ANY earlier round in 1 tap + open full searchable archive!
                    if (persistedTurns.size >= 2 || archivedReportCount > 0) {
                        item(key = "round_switcher_strip") {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                persistedTurns.forEachIndexed { idx, turn ->
                                    val roundNum = idx + 1
                                    val isCurrentSelected = if (selectedPersisted != null) {
                                        selectedPersisted.id == turn.id
                                    } else {
                                        idx == persistedTurns.lastIndex
                                    }
                                    Box(
                                        Modifier
                                            .clip(SolShapes.Pill)
                                            .background(if (isCurrentSelected) DawnRoyalBlue else DawnCardBg)
                                            .border(
                                                width = 0.85.dp,
                                                color = if (isCurrentSelected) DawnRoyalBlue else DawnCardBorder,
                                                shape = SolShapes.Pill,
                                            )
                                            .dawnPressable(
                                                onClick = {
                                                    selectedRoundTurnId = if (idx == persistedTurns.lastIndex) null else turn.id
                                                },
                                                pressedScale = 0.94f,
                                            )
                                            .padding(horizontal = 12.dp, vertical = 7.dp),
                                    ) {
                                        Text(
                                            text = if (idx == persistedTurns.lastIndex) "第 $roundNum 轮 · 最新" else "第 $roundNum 轮",
                                            style = SolType.Micro.copy(
                                                fontSize = 12.sp,
                                                fontWeight = if (isCurrentSelected) FontWeight.SemiBold else FontWeight.Medium,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = if (isCurrentSelected) Color.White else DawnInk2,
                                        )
                                    }
                                }
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(DawnRoyalBlueSoft)
                                        .border(0.85.dp, Color(0xFFB6CFF7), SolShapes.Pill)
                                        .dawnPressable(onClick = onOpenReportArchive, pressedScale = 0.94f)
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                ) {
                                    Text(
                                        text = if (archivedReportCount > 0) "全部报告 ($archivedReportCount)" else "报告档案",
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                                        color = DawnRoyalBlue,
                                    )
                                }
                            }
                        }
                    }

                    // Card 1: Active Task Header + Live 5-Stage Phase Stepper + Mid-Task Interactive Ask-User Card + Progress Bar
                    item(key = "task_summary_progress") {
                        val activeAskPrompt by ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.collectAsState()
                        val liveProg = activeTurn?.liveProgress
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .shadow(8.dp, RoundedCornerShape(20.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(DawnCardBg)
                                    .border(0.85.dp, DawnCardBorder, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 15.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0xFFEEF2F8)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    DawnTaskCalendarGlyph(color = DawnInk)
                                }

                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = displayIntent,
                                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp, lineHeight = 20.5.sp),
                                        color = DawnInk,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val subLine = when {
                                        isRunning && liveProg != null ->
                                            "${liveProg.phaseLabel} (${liveProg.currentStepIndex}/${liveProg.totalStepsEstimate}) · ${liveProg.currentActionSummary.ifBlank { cleanStatusHint(activeTurn?.statusHint) }}"
                                        isRunning -> cleanStatusHint(activeTurn?.statusHint)
                                        isStopped -> "已手动停止 · 可随时重新执行"
                                        displayTotalMs != null && displayTotalMs > 0 ->
                                            "自动规划 · 精准完成 · 耗时 ${String.format(Locale.US, "%.1fs", displayTotalMs / 1000.0)}"
                                        else -> "理解目标 · 自动执行 · 核验结果"
                                    }
                                    Text(
                                        text = subLine,
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                        color = DawnInk2,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                val i18nTask = ai.sol.next.i18n.LocalSolStrings.current
                                val (badgeLabel, badgeBg, badgeFg) = when {
                                    activeAskPrompt != null -> Triple("等你回复", DawnAmberSoft, DawnAmber)
                                    isRunning -> Triple(liveProg?.phaseLabel ?: i18nTask.statusRunning, DawnRoyalBlueSoft, DawnRoyalBlue)
                                    isStopped -> Triple(i18nTask.statusStopped, Color(0xFFEEF1F6), DawnInk2)
                                    !displayError.isNullOrBlank() -> Triple(i18nTask.statusPending, DawnAmberSoft, DawnAmber)
                                    isPartialReport -> Triple(i18nTask.statusPartial, DawnAmberSoft, DawnAmber)
                                    else -> Triple(i18nTask.statusDone, DawnEmeraldSoft, DawnEmerald)
                                }
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(badgeBg)
                                        .padding(horizontal = 11.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = badgeLabel,
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = badgeFg,
                                    )
                                }
                            }

                            // Crisp 5-Stage Live Execution Phase Stepper (shows exact real-time stage at a glance!)
                            if (isRunning || liveProg != null) {
                                val phaseStages = listOf(
                                    ai.sol.next.interaction.TaskPhase.UNDERSTANDING to "理解",
                                    ai.sol.next.interaction.TaskPhase.NAVIGATING to "进入",
                                    ai.sol.next.interaction.TaskPhase.OPERATING to "操控",
                                    ai.sol.next.interaction.TaskPhase.VERIFYING to "核验",
                                    ai.sol.next.interaction.TaskPhase.DONE to "完成",
                                )
                                val activeStageIdx = when (liveProg?.phase) {
                                    ai.sol.next.interaction.TaskPhase.UNDERSTANDING,
                                    ai.sol.next.interaction.TaskPhase.PLANNING -> 0
                                    ai.sol.next.interaction.TaskPhase.NAVIGATING -> 1
                                    ai.sol.next.interaction.TaskPhase.OPERATING,
                                    ai.sol.next.interaction.TaskPhase.WAITING_USER -> 2
                                    ai.sol.next.interaction.TaskPhase.VERIFYING,
                                    ai.sol.next.interaction.TaskPhase.SUMMARIZING -> 3
                                    ai.sol.next.interaction.TaskPhase.DONE -> 4
                                    else -> if (isRunning) 2 else 4
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(DawnCardBg)
                                        .border(0.85.dp, DawnCardBorder, RoundedCornerShape(16.dp))
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    phaseStages.forEachIndexed { idx, (_, shortLabel) ->
                                        val done = idx < activeStageIdx || (!isRunning && displayError.isNullOrBlank() && !isStopped)
                                        val active = isRunning && idx == activeStageIdx
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            Box(
                                                Modifier
                                                    .size(if (active) 9.dp else 7.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        when {
                                                            done -> DawnEmerald
                                                            active -> DawnRoyalBlue
                                                            else -> DawnCardBorder
                                                        },
                                                    ),
                                            )
                                            Text(
                                                text = shortLabel,
                                                style = SolType.Micro.copy(
                                                    fontSize = 11.5.sp,
                                                    fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = when {
                                                    active -> DawnRoyalBlue
                                                    done -> DawnInk
                                                    else -> DawnInk3
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            // Inline Mid-Task Human-in-the-Loop Interactive Ask-User Card
                            val askPrompt = activeAskPrompt
                            if (askPrompt != null) {
                                var inlineReplyDraft by remember(askPrompt.id) { mutableStateOf("") }
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(Color(0xFFFFFBF2))
                                        .border(1.dp, Color(0xFFE5C98B), RoundedCornerShape(18.dp))
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = if (askPrompt.needManualAction) "需要你配合操作 · 任务已安全保活" else "Sol 需要你的回复 · 回复后原地继续",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = DawnAmber,
                                        )
                                        Text(
                                            text = ai.sol.next.i18n.SolLabels.show("支持通知栏直回"),
                                            style = SolType.Micro.copy(fontSize = 10.5.sp),
                                            color = DawnInk3,
                                        )
                                    }
                                    Text(
                                        text = askPrompt.question,
                                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp, lineHeight = 20.sp),
                                        color = DawnInk,
                                    )
                                    if (askPrompt.options.isNotEmpty()) {
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            askPrompt.options.forEachIndexed { optIdx, opt ->
                                                Box(
                                                    Modifier
                                                        .clip(SolShapes.Pill)
                                                        .background(if (optIdx == 0) DawnRoyalBlue else Color.White)
                                                        .border(
                                                            0.85.dp,
                                                            if (optIdx == 0) DawnRoyalBlue else DawnCardBorder,
                                                            SolShapes.Pill,
                                                        )
                                                        .dawnPressable(
                                                            onClick = {
                                                                ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                                                                    text = opt,
                                                                    promptId = askPrompt.id,
                                                                    source = "app",
                                                                )
                                                            },
                                                            pressedScale = 0.95f,
                                                        )
                                                        .padding(horizontal = 13.dp, vertical = 8.dp),
                                                ) {
                                                    Text(
                                                        text = opt,
                                                        style = SolType.Micro.copy(
                                                            fontSize = 12.5.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                        ),
                                                        color = if (optIdx == 0) Color.White else DawnInk,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (askPrompt.allowFreeText) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            androidx.compose.material3.OutlinedTextField(
                                                value = inlineReplyDraft,
                                                onValueChange = { inlineReplyDraft = it },
                                                modifier = Modifier.weight(1f),
                                                singleLine = true,
                                                placeholder = {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("输入补充说明或指定要求…"),
                                                        style = SolType.Caption.copy(fontSize = 13.sp),
                                                        color = DawnInk3,
                                                    )
                                                },
                                                shape = RoundedCornerShape(14.dp),
                                            )
                                            Box(
                                                Modifier
                                                    .clip(SolShapes.Pill)
                                                    .background(if (inlineReplyDraft.isNotBlank()) DawnRoyalBlue else DawnCardBorder)
                                                    .dawnPressable(
                                                        onClick = {
                                                            val trimmed = inlineReplyDraft.trim()
                                                            if (trimmed.isNotEmpty()) {
                                                                ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                                                                    text = trimmed,
                                                                    promptId = askPrompt.id,
                                                                    source = "app",
                                                                )
                                                                inlineReplyDraft = ""
                                                            }
                                                        },
                                                        pressedScale = 0.94f,
                                                    )
                                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                            ) {
                                                Text(
                                                    ai.sol.next.i18n.SolLabels.show("回复"),
                                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                                    color = Color.White,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(ai.sol.next.i18n.LocalSolStrings.current.execProgress, style = SolType.Caption.copy(fontSize = 13.sp), color = DawnInk2)
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = progressStepLabel,
                                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp, fontFeatureSettings = "tnum"),
                                        color = DawnInk,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        text = pctText,
                                        style = SolType.BodyStrong.copy(fontSize = 13.sp, fontFeatureSettings = "tnum"),
                                        color = DawnInk2,
                                    )
                                }

                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(6.5.dp)
                                        .clip(SolShapes.Pill)
                                        .background(Color(0xFFDCE3EE)),
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(animatedProgress.coerceIn(0.05f, 1f))
                                            .clip(SolShapes.Pill)
                                            .background(
                                                if (isStopped) {
                                                    Brush.horizontalGradient(listOf(Color(0xFF9AA5B8), Color(0xFF7F8BA0)))
                                                } else {
                                                    Brush.horizontalGradient(listOf(Color(0xFF538DF0), DawnRoyalBlue))
                                                },
                                            ),
                                    )
                                }
                            }
                        }
                    }

                    // Hero Card: Android 17 Generative UI Native Interactive Card (promoted right to top when ready!)
                    if (displayGenUi != null) {
                        item(key = "gen_ui_card") {
                            DawnLightGenUiCard(
                                spec = displayGenUi,
                                fallbackContent = displayReply,
                                onPickPrompt = onRunPrompt,
                                onLocalAction = onLocalGenUiAction,
                            )
                        }
                    }

                    // Hero Card: Prominent Task Report (`任务报告`) — ALWAYS front-and-center right at the top!
                    if (displayReply.isNotBlank() || !displayError.isNullOrBlank() || isStopped) {
                        item(key = "result_summary") {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("sol-dawn-task-report")
                                    .shadow(8.dp, RoundedCornerShape(20.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(DawnCardBg)
                                    .border(
                                        width = 1.1.dp,
                                        color = when {
                                            !displayError.isNullOrBlank() || isPartialReport -> DawnAmber.copy(alpha = 0.55f)
                                            isStopped -> DawnCardBorder
                                            else -> Color(0xFFB6CFF7)
                                        },
                                        shape = RoundedCornerShape(20.dp),
                                    )
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    !displayError.isNullOrBlank() || isPartialReport -> DawnAmber
                                                    isStopped -> DawnInk3
                                                    else -> DawnEmerald
                                                },
                                            ),
                                    )
                                    val i18nRep = ai.sol.next.i18n.LocalSolStrings.current
                                    Text(
                                        text = when {
                                            !displayError.isNullOrBlank() -> i18nRep.taskErrorTitle
                                            isStopped -> i18nRep.taskStoppedTitle
                                            viewingHistoricalRound -> "第 $selectedRoundIndex 轮历史报告"
                                            isPartialReport -> i18nRep.statusPartial
                                            else -> i18nRep.taskReport
                                        },
                                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                        color = DawnInk,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!isRunning && displayError.isNullOrBlank() && !isStopped) {
                                        Text(
                                            text = if (isPartialReport) "可接着往下查" else "执行结果已生成",
                                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (isPartialReport) DawnAmber else DawnEmerald,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(if (isPartialReport) DawnAmberSoft else DawnEmeraldSoft)
                                                .padding(horizontal = 9.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                                Box(Modifier.fillMaxWidth().height(0.6.dp).background(DawnDivider))
                                when {
                                    !displayError.isNullOrBlank() -> {
                                        val needsKey = displayError == SolMeshClient.MISSING_API_KEY_MESSAGE
                                        Text(
                                            text = displayError,
                                            style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.5.sp),
                                            color = DawnInk,
                                        )
                                        Box(
                                            Modifier
                                                .heightIn(min = 40.dp)
                                                .clip(SolShapes.Pill)
                                                .background(DawnRoyalBlue)
                                                .dawnPressable(
                                                    onClick = {
                                                        if (needsKey) onOpenModelSettings() else onResumeTask(displayIntent, displayLogs)
                                                    },
                                                    pressedScale = 0.94f,
                                                )
                                                .padding(horizontal = 16.dp, vertical = 9.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                if (needsKey) "去配置 API" else "从中断处继续",
                                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = Color.White,
                                            )
                                        }
                                    }
                                    isStopped -> {
                                        Text(
                                            text = ai.sol.next.i18n.SolLabels.show("本次任务已手动停止。"),
                                            style = SolType.Body.copy(fontSize = 14.sp),
                                            color = DawnInk2,
                                        )
                                        Box(
                                            Modifier
                                                .heightIn(min = 40.dp)
                                                .clip(SolShapes.Pill)
                                                .background(DawnRoyalBlue)
                                                .dawnPressable(
                                                    onClick = { onRunPrompt(displayIntent) },
                                                    pressedScale = 0.94f,
                                                )
                                                .padding(horizontal = 16.dp, vertical = 9.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                ai.sol.next.i18n.SolLabels.show("重新执行"),
                                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = Color.White,
                                            )
                                        }
                                    }
                                    else -> {
                                        // Wrap Markdown report in SelectionContainer so users can freely drag-select any excerpt!
                                        SelectionContainer {
                                            Text(
                                                text = rememberSolMarkdown(
                                                    raw = displayReply,
                                                    accentColor = DawnRoyalBlue,
                                                    inkColor = DawnInk,
                                                    codeBgColor = Color(0xFFEFF2F7),
                                                ),
                                                style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 22.sp),
                                                color = DawnInk,
                                            )
                                        }
                                        if (displayMediaAttachments.isNotEmpty()) {
                                            val ctx = LocalContext.current
                                            val taskScope = rememberCoroutineScope()
                                            val solApp = ctx.applicationContext as? ai.sol.next.SolNextApp
                                            val mediaPal = ai.sol.next.canvas.orbit.rememberOrbitPalette(isDark = false)
                                            ai.sol.next.canvas.orbit.OrbitInlineMediaGallery(
                                                palette = mediaPal,
                                                mediaList = displayMediaAttachments,
                                                onPublishXiaohongshu = { att ->
                                                    solApp?.session?.publishMediaAttachmentToPlatform(att, "xiaohongshu")
                                                },
                                                onPublishDouyin = { att ->
                                                    solApp?.session?.publishMediaAttachmentToPlatform(att, "douyin")
                                                },
                                                onSaveToGallery = { att ->
                                                    if (solApp != null) {
                                                        taskScope.launch {
                                                            val res = solApp.fileAssistant.saveEntryToPhoneGallery(att.fileId)
                                                            android.widget.Toast.makeText(
                                                                ctx,
                                                                if (res.isSuccess) "✓ 已保存到手机相册" else "保存失败：${res.exceptionOrNull()?.message ?: "文件不存在"}",
                                                                android.widget.Toast.LENGTH_SHORT,
                                                            ).show()
                                                        }
                                                    }
                                                },
                                                onShareSystem = { att ->
                                                    if (solApp != null && att.fileId.isNotBlank()) {
                                                        val (_, msg) = solApp.fileAssistant.shareEntry(att.fileId, targetApp = "", caption = att.prompt)
                                                        android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                modifier = Modifier.padding(top = 8.dp),
                                            )
                                        }
                                        if (!isRunning && displayReply.isNotBlank()) {
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .horizontalScroll(rememberScrollState()),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                if (isPartialReport && displayIntent.isNotBlank()) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("继续执行"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = Color.White,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnRoyalBlue)
                                                            .dawnPressable(
                                                                onClick = { onResumeTask(displayIntent, displayLogs) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onEditCurrentReport != null && displayTurnId.isNotBlank()) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("编辑 / AI改写"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = DawnRoyalBlue,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnRoyalBlueSoft)
                                                            .dawnPressable(
                                                                onClick = { onEditCurrentReport(displayTurnId, displayIntent.ifBlank { "任务报告" }, displayReply) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onExportCurrentReport != null) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("导出 / 分享"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = DawnEmerald,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnEmeraldSoft)
                                                            .dawnPressable(
                                                                onClick = {
                                                                    onExportCurrentReport(
                                                                        displayTurnId,
                                                                        displayIntent.ifBlank { "Sol Next 任务报告" },
                                                                        displayReply,
                                                                        selectedRoundIndex.coerceAtLeast(1),
                                                                    )
                                                                },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onSaveAsTeachRepeatMacro != null && displayIntent.isNotBlank()) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("存为技能"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = DawnRoyalBlue,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(Color(0xFFEEF3FB))
                                                            .dawnPressable(
                                                                onClick = {
                                                                    onSaveAsTeachRepeatMacro(
                                                                        displayIntent.take(18),
                                                                        displayIntent,
                                                                        displayLogs,
                                                                    )
                                                                },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onScheduleTaskAsRoutine != null && displayIntent.isNotBlank()) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("设为定时"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = DawnAmber,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnAmberSoft)
                                                            .dawnPressable(
                                                                onClick = {
                                                                    onScheduleTaskAsRoutine(
                                                                        displayIntent.take(18),
                                                                        displayIntent,
                                                                    )
                                                                },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (persistedTurns.size >= 2) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("汇总全部轮次"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = Color.White,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnRoyalBlue)
                                                            .dawnPressable(
                                                                onClick = onMergeThreadReports,
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                Text(
                                                    ai.sol.next.i18n.SolLabels.show("复制报告"),
                                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                    color = DawnInk2,
                                                    modifier = Modifier
                                                        .clip(SolShapes.Pill)
                                                        .background(Color(0xFFEFF2F7))
                                                        .dawnPressable(
                                                            onClick = { onLocalGenUiAction(SolSessionHub.LocalGenUiAction.Copy(displayReply)) },
                                                            pressedScale = 0.93f,
                                                        )
                                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                                )
                                                Text(
                                                    ai.sol.next.i18n.SolLabels.show("语音朗读"),
                                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                    color = DawnRoyalBlue,
                                                    modifier = Modifier
                                                        .clip(SolShapes.Pill)
                                                        .background(DawnRoyalBlueSoft)
                                                        .dawnPressable(
                                                            onClick = { onLocalGenUiAction(SolSessionHub.LocalGenUiAction.Speak(displayReply)) },
                                                            pressedScale = 0.93f,
                                                        )
                                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                                )
                                                if (onPushToFeishu != null) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("推到飞书"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = Color(0xFF1F5BD8),
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(Color(0xFFE8F1FE))
                                                            .dawnPressable(
                                                                onClick = { onPushToFeishu(displayIntent.ifBlank { "Sol Next 任务报告" }, displayReply) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onPushToWechat != null) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("发到微信"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = DawnEmerald,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnEmeraldSoft)
                                                            .dawnPressable(
                                                                onClick = { onPushToWechat(displayIntent.ifBlank { "Sol Next 任务报告" }, displayReply) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (displayIntent.isNotBlank()) {
                                                    Text(
                                                        if (isPinned) "已存常用" else "存为常用",
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                        color = if (isPinned) DawnEmerald else DawnInk2,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(if (isPinned) DawnEmeraldSoft else Color(0xFFEFF2F7))
                                                            .dawnPressable(
                                                                onClick = { onTogglePinShortcut(displayIntent) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                                if (onDeleteCurrentReport != null && displayTurnId.isNotBlank()) {
                                                    Text(
                                                        ai.sol.next.i18n.SolLabels.show("删除档案"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                        color = DawnTokens.Red,
                                                        modifier = Modifier
                                                            .clip(SolShapes.Pill)
                                                            .background(DawnTokens.RedSoft)
                                                            .dawnPressable(
                                                                onClick = { onDeleteCurrentReport(displayTurnId, displayIntent.ifBlank { "当前报告" }) },
                                                                pressedScale = 0.93f,
                                                            )
                                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Inline Collapsible Live Virtual Screen Preview Card (ZERO occlusion of Report/Steps!)
                    item(key = "virtual_screen_status") {
                        DawnInlineVirtualScreenCard(
                            status = virtualScreen,
                            frame = safeFrameBitmap,
                            expanded = previewExpanded,
                            taskRunning = isRunning,
                            reduceMotion = reduceMotion,
                            onToggleExpand = {
                                if (virtualScreen.active) {
                                    previewExpanded = !previewExpanded
                                } else if (virtualScreen.ready) {
                                    onOpenVirtualScreen()
                                }
                            },
                            onOpenFullControl = onExpandVirtualPhone,
                            onBringToFront = onBringVirtualToFront,
                        )
                    }

                    // Card 2: Structured Steps (`步骤`) — open while running, cleanly collapsible once report is ready!
                    item(key = "steps_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(SolShapes.Pill)
                                    .clickable { stepsExpanded = !stepsExpanded }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DawnMiniClockDot(color = DawnRoyalBlue)
                                Text(
                                    text = if (isRunning) "执行步骤" else "执行步骤（共 ${rawHumanSteps.size.coerceAtLeast(phases.size)} 步）",
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    color = DawnInk,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (stepsExpanded) "收起 ▴" else "展开详情 ▾",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = DawnRoyalBlue,
                                )
                            }

                            AnimatedVisibility(
                                visible = stepsExpanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .shadow(6.dp, RoundedCornerShape(20.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(DawnCardBg)
                                        .border(0.85.dp, DawnCardBorder, RoundedCornerShape(20.dp))
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                ) {
                                phases.forEachIndexed { index, phase ->
                                    if (index > 0) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 11.dp)
                                                .height(0.6.dp)
                                                .background(DawnDivider),
                                        )
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            PhaseIndicatorDot(phase.state)
                                            Text(
                                                text = phase.title,
                                                style = SolType.Body.copy(
                                                    fontSize = 14.5.sp,
                                                    fontWeight = if (phase.state == StepPhaseState.ACTIVE) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = when (phase.state) {
                                                    StepPhaseState.ACTIVE -> DawnRoyalBlue
                                                    StepPhaseState.PENDING -> DawnInk3
                                                    StepPhaseState.DONE -> DawnInk
                                                },
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (phase.timeLabel.isNotBlank()) {
                                                Text(
                                                    text = phase.timeLabel,
                                                    style = SolType.Micro.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                                                    color = DawnInk3,
                                                )
                                            }
                                        }

                                        if (phase.subSteps.isNotEmpty()) {
                                            Column(
                                                Modifier.padding(start = 28.dp, top = 2.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                phase.subSteps.forEach { (done, subTitle) ->
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                                    ) {
                                                        Text(
                                                            text = if (done) "✓" else "•",
                                                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Bold),
                                                            color = if (done) DawnEmerald else DawnInk3,
                                                        )
                                                        Text(
                                                            text = subTitle,
                                                            style = SolType.Caption.copy(fontSize = 13.sp),
                                                            color = if (done) DawnInk2 else DawnInk3,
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
                            }
                        }
                    }

                    // Card 3: Execution Timeline (`执行时间线`, up to 5 clean entries)
                    item(key = "timeline_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("执行时间线"),
                                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                color = DawnInk,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )

                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .shadow(6.dp, RoundedCornerShape(20.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(DawnCardBg)
                                    .border(0.85.dp, DawnCardBorder, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                timeline.forEachIndexed { idx, entry ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            modifier = Modifier.padding(top = 5.dp),
                                        ) {
                                            Box(
                                                Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(if (idx == timeline.lastIndex && isRunning) DawnRoyalBlue else Color(0xFF7CA4E8)),
                                            )
                                            if (idx < timeline.lastIndex) {
                                                Box(
                                                    Modifier
                                                        .width(1.dp)
                                                        .height(18.dp)
                                                        .background(Color(0xFFD6DEEC)),
                                                )
                                            }
                                        }
                                        Text(
                                            text = entry.time,
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                                            color = DawnInk3,
                                        )
                                        Text(
                                            text = entry.text,
                                            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                            color = DawnInk,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom live voice + text control bar:
                // - Always supports BOTH 1-tap voice AND sleek frosted Dawn text input (running OR completed!)
                // - `.imePadding()` lifts cleanly above the soft keyboard when typing follow-up commands.
                val voiceActive = voiceState.active || voiceState.phase == SolLiveVoiceEngine.VoicePhase.ERROR
                var followUpInput by remember { mutableStateOf("") }
                val focusManager = LocalFocusManager.current
                val keyboardController = LocalSoftwareKeyboardController.current
                fun dismissIme() {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
                fun submitFollowUp() {
                    val cmd = followUpInput.trim()
                    if (cmd.isNotEmpty()) {
                        followUpInput = ""
                        dismissIme()
                        onRunPrompt(cmd)
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AnimatedVisibility(
                        visible = voiceActive,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .dawnGlass(shape = RoundedCornerShape(16.dp), fill = DawnCardBg, borderColor = Color(0xFFC4D8F8), elevation = 8.dp)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            DawnPulsingDot(
                                color = if (voiceState.phase == SolLiveVoiceEngine.VoicePhase.ERROR) DawnAmber else DawnRoyalBlue,
                                reduceMotion = reduceMotion,
                            )
                            Text(
                                text = voiceState.partialUserText.ifBlank {
                                    voiceState.errorMessage?.takeIf { it.isNotBlank() }
                                        ?: voiceState.statusPrompt.ifBlank {
                                            if (isRunning) "请直接说出需要调整的要求…" else "请说出下一步操作指令…"
                                        }
                                },
                                style = SolType.Caption.copy(fontSize = 13.sp),
                                color = DawnInk,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (voiceState.canCommitRecording && voiceState.partialUserText.isNotBlank()) "发送" else "停止",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = DawnRoyalBlue,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(DawnRoyalBlueSoft)
                                    .dawnPressable(
                                        onClick = {
                                            if (voiceState.canCommitRecording && voiceState.partialUserText.isNotBlank()) {
                                                onStartVoiceSteer()
                                            } else {
                                                onStopVoice()
                                            }
                                        },
                                        pressedScale = 0.92f,
                                    )
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Tactile voice pill (works for both live steering & post-task follow-ups!)
                        Row(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(SolShapes.Pill)
                                .background(if (voiceActive) DawnRoyalBlue else DawnCardBg)
                                .border(0.85.dp, DawnRoyalBlue.copy(alpha = 0.45f), SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        dismissIme()
                                        onStartVoiceSteer()
                                    },
                                    label = "语音指令",
                                    pressedScale = 0.94f,
                                    strongHaptic = true,
                                )
                                .padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            DawnGlyph(DawnGlyphKind.MIC, if (voiceActive) Color.White else DawnRoyalBlue, 16.dp)
                            Text(
                                text = when {
                                    voiceState.canCommitRecording && voiceState.partialUserText.isNotBlank() -> "发送"
                                    voiceActive -> "聆听中"
                                    isRunning -> "语音调整"
                                    else -> "继续说"
                                },
                                style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                color = if (voiceActive) Color.White else DawnRoyalBlue,
                            )
                        }

                        // Sleek frosted Dawn text input capsule
                        val canSend = followUpInput.isNotBlank()
                        Row(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .dawnGlass(shape = SolShapes.Pill, fill = DawnCardBg, borderColor = DawnCardBorder, elevation = 6.dp)
                                .padding(start = 14.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (followUpInput.isEmpty()) {
                                    Text(
                                        text = if (isRunning) "输入实时调整要求…" else "输入下一步指令（如：找个卖5090的商家）",
                                        style = SolType.Body.copy(fontSize = 13.5.sp),
                                        color = DawnInk3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                BasicTextField(
                                    value = followUpInput,
                                    onValueChange = { followUpInput = it },
                                    maxLines = 3,
                                    textStyle = SolType.Body.copy(fontSize = 14.sp, lineHeight = 19.sp, color = DawnInk),
                                    cursorBrush = SolidColor(DawnRoyalBlue),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(onSend = { submitFollowUp() }),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (followUpInput.length >= 6) {
                                Box(
                                    Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .dawnPressable(onClick = { followUpInput = "" }, label = "清空输入", pressedScale = 0.85f),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Canvas(Modifier.size(8.dp)) {
                                        val s = 1.4.dp.toPx()
                                        drawLine(DawnInk3, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                                        drawLine(DawnInk3, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
                                    }
                                }
                            }
                            Box(
                                Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(if (canSend) DawnRoyalBlue else Color(0xFFE9EEF6))
                                    .dawnPressable(
                                        onClick = { submitFollowUp() },
                                        enabled = canSend,
                                        label = "发送指令",
                                        pressedScale = 0.88f,
                                        strongHaptic = canSend,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                DawnGlyph(DawnGlyphKind.SEND, if (canSend) Color.White else DawnInk3, 16.dp)
                            }
                        }

                        if (isRunning) {
                            Box(
                                Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(SolShapes.Pill)
                                    .background(DawnTokens.RedSoft)
                                    .dawnPressable(onClick = onStopTask, pressedScale = 0.94f, strongHaptic = true)
                                    .padding(horizontal = 16.dp, vertical = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("停止"), style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = DawnTokens.Red)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Inline collapsible live Virtual Screen preview card inside Screen 2 (`LazyColumn`).
 * Replaces the occlusive auto-floating PiP so users see real-time progress without covering Steps or Timeline!
 */
@Composable
private fun DawnInlineVirtualScreenCard(
    status: SolVirtualScreenStatus,
    frame: ImageBitmap?,
    expanded: Boolean,
    taskRunning: Boolean,
    reduceMotion: Boolean,
    onToggleExpand: () -> Unit,
    onOpenFullControl: () -> Unit,
    onBringToFront: () -> Unit,
) {
    val onVirtual = status.active || status.ready
    val localizedApp = remember(status.appName) { localizeAppLabel(status.appName) }

    Column(
        Modifier
            .fillMaxWidth()
            .shadow(6.dp, RoundedCornerShape(18.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
            .clip(RoundedCornerShape(18.dp))
            .background(DawnCardBg)
            .border(0.85.dp, if (status.active) Color(0xFFC4D8F8) else DawnCardBorder, RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = onVirtual, onClick = onToggleExpand),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (status.active) DawnRoyalBlueSoft else Color(0xFFEEF2F8)),
                contentAlignment = Alignment.Center,
            ) {
                DawnGlyph(DawnGlyphKind.PHONE_SCREEN, if (status.active) DawnRoyalBlue else DawnInk2, 18.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (status.active) {
                        DawnPulsingDot(DawnEmerald, reduceMotion = reduceMotion)
                    } else {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (status.ready) DawnRoyalBlue else Color(0xFFB8C2D2)),
                        )
                    }
                    Text(
                        text = when {
                            status.active -> "虚拟屏运行中 · 不打扰主屏"
                            status.ready -> "虚拟屏已就绪"
                            else -> "主屏执行"
                        },
                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                        color = DawnInk,
                        maxLines = 1,
                    )
                }
                Text(
                    text = when {
                        status.active && localizedApp.isNotBlank() -> "当前应用：$localizedApp"
                        status.active -> "任务正在后台独立屏幕中操作"
                        status.ready -> if (taskRunning) "本次任务在主屏执行" else "下个任务将默认在后台虚拟屏执行"
                        else -> "未连接虚拟屏，可在 设置 › 权限管理 开启"
                    },
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = DawnInk2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onVirtual) {
                Box(
                    Modifier
                        .heightIn(min = 34.dp)
                        .clip(SolShapes.Pill)
                        .background(DawnRoyalBlueSoft)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            status.active && expanded -> "收起预览"
                            status.active -> "实时画面"
                            else -> "启动"
                        },
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnRoyalBlue,
                    )
                }
            }
        }

        // Collapsible inline live thumbnail + actions (zero floating occlusion!)
        AnimatedVisibility(
            visible = status.active && expanded,
            enter = fadeIn(tween(220)) + expandVertically(tween(260)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(200)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(206.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFFF0F3F9))
                        .border(0.75.dp, DawnCardBorder, RoundedCornerShape(14.dp))
                        .clickable(onClick = onOpenFullControl)
                        .padding(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (frame != null) {
                        Image(
                            bitmap = frame,
                            contentDescription = ai.sol.next.i18n.SolLabels.show("后台独立虚拟屏实时画面"),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    } else {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("正在同步虚拟屏实时画面…"),
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = DawnInk3,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnRoyalBlue)
                            .dawnPressable(onClick = onOpenFullControl, pressedScale = 0.95f)
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("展开全屏操控"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp)
                            .clip(SolShapes.Pill)
                            .background(Color(0xFFEEF2F8))
                            .dawnPressable(onClick = onBringToFront, pressedScale = 0.95f)
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("切到主屏"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = DawnInk)
                    }
                }
            }
        }
    }
}

/**
 * GenUI Card with responsive 2×2 metric grid (ZERO mid-word truncation!),
 * `"bad"`/`"danger"` red mapping, tabular numerals, and defensive sanitizer.
 */
@Composable
private fun DawnLightGenUiCard(
    spec: SolGenerativeUiSpec,
    fallbackContent: String = "",
    onPickPrompt: (String) -> Unit,
    onLocalAction: (SolSessionHub.LocalGenUiAction) -> String? = { null },
) {
    var checkedStates by remember(spec.title, spec.items.size) {
        mutableStateOf(spec.items.map { it.checked })
    }
    var localFeedback by remember(spec.title, spec.items.size) { mutableStateOf<String?>(null) }
    LaunchedEffect(localFeedback) {
        if (localFeedback != null) {
            kotlinx.coroutines.delay(2_200L)
            localFeedback = null
        }
    }
    val cleanTitle = remember(spec.title) { sanitizeGenUiText(spec.title) }
    val cleanSubtitle = remember(spec.subtitle) { sanitizeGenUiText(spec.subtitle) }
    val displayMetrics = remember(spec.metrics) { spec.metrics.take(4) }
    val useTwoColGrid = displayMetrics.size > 2 || displayMetrics.any { it.value.length > 5 }
    val compiledPayload = remember(spec.title, spec.items, fallbackContent) {
        fallbackContent.trim().ifBlank {
            buildString {
                if (cleanTitle.isNotBlank()) appendLine(cleanTitle)
                spec.items.forEachIndexed { idx, it ->
                    val t = sanitizeGenUiText(it.text)
                    val d = sanitizeGenUiText(it.detail)
                    if (t.isNotBlank()) {
                        append("${idx + 1}. $t")
                        if (d.isNotBlank()) append("（$d）")
                        if (idx < spec.items.lastIndex) appendLine()
                    }
                }
            }.trim()
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .shadow(6.dp, RoundedCornerShape(20.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
            .clip(RoundedCornerShape(20.dp))
            .background(DawnCardBg)
            .border(0.85.dp, DawnCardBorder, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(cleanTitle, style = SolType.BodyStrong.copy(fontSize = 15.sp), color = DawnInk)
                if (cleanSubtitle.isNotBlank()) {
                    Text(cleanSubtitle, style = SolType.Micro, color = DawnInk2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (spec.badge.isNotBlank()) {
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnRoyalBlueSoft)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("✦ ${spec.badge}", style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold), color = DawnRoyalBlue)
                }
            }
        }

        if (displayMetrics.isNotEmpty()) {
            val rows = if (useTwoColGrid) displayMetrics.chunked(2) else listOf(displayMetrics)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEach { rowMetrics ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowMetrics.forEach { m ->
                            val valColor = when (m.tone.lowercase(Locale.ROOT)) {
                                "ok", "good", "green" -> DawnEmerald
                                "warn", "warning", "amber" -> DawnAmber
                                "bad", "danger", "error", "red" -> DawnTokens.Red
                                else -> DawnRoyalBlue
                            }
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0xFFF3F6FB))
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = sanitizeGenUiText(m.value),
                                    style = SolType.BodyStrong.copy(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                                    color = valColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = sanitizeGenUiText(m.label),
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = DawnInk2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (useTwoColGrid && rowMetrics.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        spec.items.take(6).forEachIndexed { idx, item ->
            val isChecked = checkedStates.getOrElse(idx) { item.checked }
            val cleanText = remember(item.text) { sanitizeGenUiText(item.text) }
            val cleanDetail = remember(item.detail) { sanitizeGenUiText(item.detail) }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isChecked) DawnEmeraldSoft.copy(alpha = 0.65f) else Color(0xFFF4F7FB))
                    .clickable {
                        checkedStates = checkedStates.toMutableList().also { list ->
                            if (idx in list.indices) list[idx] = !list[idx]
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                PhaseIndicatorDot(if (isChecked) StepPhaseState.DONE else StepPhaseState.PENDING)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(cleanText, style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = DawnInk)
                    if (cleanDetail.isNotBlank()) {
                        Text(cleanDetail, style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp), color = DawnInk2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (spec.actions.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                spec.actions.take(3).forEach { act ->
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnRoyalBlueSoft)
                            .dawnPressable(
                                onClick = {
                                    val local = SolSessionHub.parseLocalGenUiAction(
                                        actionPrompt = act.prompt,
                                        fallbackContent = compiledPayload,
                                        defaultKey = cleanTitle.ifBlank { "屏幕要点" }.take(18),
                                    )
                                    if (local != null) {
                                        localFeedback = onLocalAction(local) ?: "已执行"
                                    } else {
                                        onPickPrompt(act.prompt)
                                    }
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(act.label, style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold), color = DawnRoyalBlue, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        AnimatedVisibility(visible = !localFeedback.isNullOrBlank(), enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            val msg = localFeedback.orEmpty()
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DawnEmeraldSoft)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("✓", style = SolType.Micro.copy(fontWeight = FontWeight.Bold), color = DawnEmerald)
                Text(msg, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = DawnInk)
            }
        }
    }
}

@Composable
private fun PhaseIndicatorDot(state: StepPhaseState) {
    Canvas(Modifier.size(18.dp)) {
        val r = size.minDimension * 0.44f
        val c = Offset(size.width / 2f, size.height / 2f)
        when (state) {
            StepPhaseState.DONE -> {
                drawCircle(color = DawnEmerald, radius = r, center = c)
                val p1 = Offset(c.x - r * 0.42f, c.y + r * 0.02f)
                val p2 = Offset(c.x - r * 0.10f, c.y + r * 0.36f)
                val p3 = Offset(c.x + r * 0.46f, c.y - r * 0.34f)
                drawLine(Color.White, p1, p2, strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
                drawLine(Color.White, p2, p3, strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
            }
            StepPhaseState.ACTIVE -> {
                drawCircle(color = DawnRoyalBlue.copy(alpha = 0.22f), radius = r * 1.12f, center = c)
                drawCircle(color = DawnRoyalBlue, radius = r * 0.82f, center = c, style = Stroke(width = 2.dp.toPx()))
                drawCircle(color = DawnRoyalBlue, radius = r * 0.34f, center = c)
            }
            StepPhaseState.PENDING -> {
                drawCircle(color = Color(0xFFB8C2D2), radius = r * 0.85f, center = c, style = Stroke(width = 1.5.dp.toPx()))
            }
        }
    }
}

@Composable
internal fun DawnBackChevron(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(18.dp)) {
        val stroke = 1.8.dp.toPx()
        val midY = size.height * 0.5f
        val leftX = size.width * 0.34f
        val rightX = size.width * 0.68f
        drawLine(color, Offset(rightX, size.height * 0.16f), Offset(leftX, midY), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(leftX, midY), Offset(rightX, size.height * 0.84f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
private fun DawnMoreDots(color: Color) {
    Canvas(Modifier.size(18.dp)) {
        val r = 1.6.dp.toPx()
        val cx = size.width * 0.5f
        drawCircle(color, r, Offset(cx, size.height * 0.24f))
        drawCircle(color, r, Offset(cx, size.height * 0.50f))
        drawCircle(color, r, Offset(cx, size.height * 0.76f))
    }
}

@Composable
private fun DawnTaskCalendarGlyph(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val stroke = 1.6.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width * 0.14f, size.height * 0.24f),
            size = Size(size.width * 0.72f, size.height * 0.62f),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = Stroke(width = stroke),
        )
        drawLine(color, Offset(size.width * 0.14f, size.height * 0.44f), Offset(size.width * 0.86f, size.height * 0.44f), strokeWidth = stroke)
        drawLine(color, Offset(size.width * 0.34f, size.height * 0.12f), Offset(size.width * 0.34f, size.height * 0.28f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.66f, size.height * 0.12f), Offset(size.width * 0.66f, size.height * 0.28f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
private fun DawnMiniClockDot(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val r = size.minDimension * 0.42f
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color, r, c, style = Stroke(width = 1.4.dp.toPx()))
        drawLine(color, c, Offset(c.x, c.y - r * 0.55f), strokeWidth = 1.3.dp.toPx(), cap = StrokeCap.Round)
        drawLine(color, c, Offset(c.x + r * 0.45f, c.y + r * 0.12f), strokeWidth = 1.3.dp.toPx(), cap = StrokeCap.Round)
    }
}

private fun formatClock(ms: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

private fun cleanStatusHint(hint: String?): String {
    val raw = hint?.trim().orEmpty()
    if (raw.isBlank()) return "理解目标 · 自动执行 · 核验结果"
    return when {
        raw.contains("视觉感知") || raw.contains("截屏") -> "正在查看当前界面…"
        raw.contains("DeepSeek", true) || raw.contains("调度") || raw.contains("推演") -> "正在规划下一步…"
        raw.contains("System-0", true) || raw.contains("思行并发") || raw.contains("多模态闭环") -> "正在执行任务…"
        Regex("""\(\d+\s*ms\)""").containsMatchIn(raw) -> raw.replace(Regex("""\s*\(\d+\s*ms\)"""), "").ifBlank { "正在执行任务…" }
        else -> raw
    }
}

internal fun localizeAppLabel(raw: String): String {
    val clean = raw.trim().substringBefore('/')
    if (clean.isBlank()) return ""
    return when {
        clean.equals("Settings", true) || clean.equals("SubSettings", true) || clean.contains("android.settings", true) -> "系统设置"
        clean.equals("WeChat", true) || clean.contains("tencent.mm", true) -> "微信"
        clean.contains("jkchess", true) -> "金铲铲之战"
        clean.contains("tmgp.sgame", true) -> "王者荣耀"
        clean.contains("tmgp.pubgmhd", true) -> "和平精英"
        clean.contains("alipay", true) -> "支付宝"
        clean.contains("taobao", true) -> "淘宝"
        clean.contains("meituan", true) -> "美团"
        clean.contains("launcher", true) -> "桌面"
        else -> clean
    }
}

internal fun sanitizeGenUiText(raw: String): String {
    return raw
        .replace(Regex("""#\d+\s*"""), "")
        .replace(Regex("""\bSubSettings\b\s*"""), "")
        .replace(Regex("""\s*\([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+\)"""), "")
        .replace(Regex("""Android 17 Generative UI\s*·\s*本机\s*0\s*Token\s*直读"""), "本机实时采集 · 无需联网")
        .replace("Display & touch", "显示与触控")
        .replace("Dark theme", "深色主题")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()
}

/**
 * Translates raw internal execution logs into clean, warm, human-readable product step descriptions
 * with ZERO technical jargon (no `#18` node IDs, no package names, no `(501,562)` coordinates,
 * no "原生精准点击" / "像素点击" / "自动视觉精校" developer strings!).
 */
internal fun humanizeExecutionStep(raw: String): String? {
    var s = raw
        .replace(Regex("""^[•✓✕⚡👁⟳🔄\s]+"""), "")
        .trim()
    if (s.isEmpty()) return null

    val noiseKeywords = listOf(
        "自动视觉精校", "同步标注", "已获取 1:1", "已等待界面稳定",
        "已记录 [", "当前未连接 uid=2000", "视觉感知完成", "正在分析视觉画面",
        "已等待", "已跳过同轮", "任务黑板", "已截取围绕", "三模态", "[屏幕]", "[操作后最新屏幕]",
        "系统 Shell", "已预启动", "System-0", "RSI", "token", "Token",
    )
    if (noiseKeywords.any { s.contains(it, ignoreCase = true) }) return null

    s = s.replaceFirst(Regex("""^(?:直达应用|精准点击|视觉精校|系统直连|系统导航|手势操控|输入文本|连点操作|ui_tap_sequence|ui_click|ui_gesture|app_open)[：:]\s*"""), "")
    s = s.replace(Regex("""\s*\([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+\)"""), "")
    s = s.replace(Regex("""\s*\((?:hold=|\d+ms)[^)]*\)"""), "")

    fun localizeLabel(label: String): String {
        val clean = label
            .replace(Regex("""^#\d+\s*"""), "")
            .replace(Regex("""\s*\(\d+\s*,\s*\d+\)"""), "")
            .trim()
            .trim('「', '」', '"', '“', '”')
        return when {
            clean.equals("Settings", true) -> "系统设置"
            clean.equals("WeChat", true) -> "微信"
            clean.contains("Display & touch", true) || clean.equals("Display", true) -> "显示与触控"
            clean.contains("Dark theme", true) -> "深色主题"
            clean.equals("Allow", true) || clean.equals("While using the app", true) -> "允许权限"
            clean.equals("OK", true) || clean.equals("Confirm", true) -> "确认"
            clean.contains("Network & internet", true) -> "网络与互联网"
            clean.contains("Battery", true) -> "电池"
            clean.contains("Storage", true) -> "存储空间"
            clean.contains("Sound", true) -> "声音与振动"
            clean.contains("jkchess", true) || clean.contains("Golden Spatula", true) -> "金铲铲之战"
            else -> clean.take(18)
        }
    }

    // 1. App open
    Regex("""(?:已打开|已在后台虚拟屏启动|已在后台独立屏启动|已启动)\s*[「"']?([^「」"'()]+)[」"']?""").find(s)?.let { m ->
        val appName = localizeLabel(m.groupValues[1])
        return "打开「$appName」"
    }

    // 2. Tap sequence
    Regex("""已高速连点\s*\d+\s*步[：:]\s*(.+)""").find(s)?.let { m ->
        val seq = m.groupValues[1].trim()
        return when {
            seq.contains("Allow", true) -> "确认系统权限授权"
            seq.contains("点亮") || seq.contains("唤醒") -> "唤醒应用界面"
            else -> "连续操作：$seq".take(26)
        }
    }

    // 3. Click / Tap on labeled element
    Regex("""(?:已原生精准点击|已精准像素点击|已点击|已原生点击)\s*(?:#\d+\s*)?(.+)""").find(s)?.let { m ->
        val label = localizeLabel(m.groupValues[1])
        if (label.isBlank()) return "选择目标选项"
        return when {
            label == "允许权限" -> "同意系统权限请求"
            label == "深色主题" -> "切换「深色主题」开关"
            label == "显示与触控" -> "进入「显示与触控」页面"
            else -> "选择「$label」"
        }
    }

    // 4. Coordinate / Game tap
    if (s.contains("点击游戏坐标") || s.contains("精准坐标点击")) {
        return "执行实时画面操作"
    }

    // 5. Long press / Drag / Pinch / Multi-touch
    if (s.contains("长按")) return "长按目标位置确认"
    if (s.contains("拖动") || s.contains("拖拽")) return "拖动滑块至目标区域"
    if (s.contains("双指缩放") || s.contains("缩放")) return "双指缩放调整画面"
    if (s.contains("多指")) return "同步多指实时操控"

    // 6. Text input
    Regex("""(?:已输入|已填写|写入)[：:\s]*[「"']?([^「」"']+)[」"']?""").find(s)?.let { m ->
        return "填写「${m.groupValues[1].trim().take(16)}」"
    }

    // 7. System telemetry
    if (s.contains("电池电量") || s.contains("电量")) return "读取电池与健康状态"
    if (s.contains("存储")) return "读取存储空间使用情况"
    if (s.contains("内存")) return "读取运行内存状态"
    if (s.contains("屏幕显示") || s.contains("亮度")) return "读取当前屏幕显示状态"

    // 8. System navigation
    if (s.contains("执行系统动作：back") || s.contains("手势返回")) return "返回上一级页面"
    if (s.contains("执行失败：当前任务限定")) return null

    // 9. Self-healing recoveries
    if (s.contains("清除遮挡弹窗") || s.contains("关闭弹窗")) return "关闭遮挡的弹窗"
    if (s.contains("返回上页换路")) return "返回上一页，换个方式继续"
    if (s.contains("微滚") || s.contains("滑动换页")) return "滑动页面寻找目标"
    if (s.contains("Deep-Link", ignoreCase = true) || s.contains("直达 URI")) return "直接跳转到目标页面"
    if (s.contains("发送系统通知")) return "发送提醒通知"
    Regex("""直达「([^」]+)」搜索""").find(s)?.let { m -> return "打开「${localizeLabel(m.groupValues[1])}」并搜索" }
    Regex("""直达「([^」]+)」""").find(s)?.let { m -> return "打开「${localizeLabel(m.groupValues[1])}」" }
    Regex("""系统底层(?:\s*API|接口)\s*直达\s*[：:·]\s*(.+)""").find(s)?.let { m -> return m.groupValues[1].trim().take(20) }

    val fallback = s
        .replace(Regex("""#\d+\s*"""), "")
        .replace(Regex("""\(\d+\s*,\s*\d+\)"""), "")
        .replace(Regex("""[*`]+"""), "")
        .trim()
    val technical = Regex("""[a-z]+_[a-z_]+|uid=|\d+\s*ms\b|@\(|[{}\[\]<>]|\bpx\b|\bOCR\b|\bAPI\b|\bShell\b|原生|像素|坐标|视觉精校|精准""")
    if (technical.containsMatchIn(fallback)) return null
    return fallback.take(26).takeIf { it.isNotBlank() }
}

private fun extractCleanSteps(logs: List<String>): List<String> {
    val rawHuman = logs.mapNotNull(::humanizeExecutionStep)
    val collapsed = mutableListOf<String>()
    for (step in rawHuman) {
        // Collapse transient "正在直达 系统设置..." once "打开「系统设置」" lands
        if (step.startsWith("打开「") && collapsed.lastOrNull()?.startsWith("正在直达") == true) {
            collapsed[collapsed.lastIndex] = step
            continue
        }
        if (collapsed.lastOrNull() == step) {
            if (step == "切换「深色主题」开关") {
                collapsed += "恢复「深色主题」原状"
            }
        } else {
            collapsed += step
        }
    }
    return collapsed
}

private fun deriveDomainPhaseTitles(intent: String): Triple<String, String, String> = when {
    Regex("""设置|深色|显示|亮度|蓝牙|wifi|音量|闹钟""", RegexOption.IGNORE_CASE).containsMatchIn(intent) ->
        Triple("进入并定位相关设置", "调整设置并核验状态", "确认最终状态并汇总")
    Regex("""金铲铲|铲铲|云顶|王者|吃鸡|手游|原神|崩铁|和平精英|推图|刷本|竞速|跑酷|斗地主|游戏|代打|纸牌|触控|手势""").containsMatchIn(intent) ->
        Triple("识别当前画面与局势", "实时操作推进对局", "确认战果并汇总结果")
    Regex("""电量|存储|内存|体检|巡检|网络|状态""").containsMatchIn(intent) ->
        Triple("采集设备实时运行状态", "汇总关键指标数据", "生成可视化状态报告")
    Regex("""预订|餐厅|外卖|机票|酒店|打车|导航|购买|搜索""").containsMatchIn(intent) ->
        Triple("搜索并筛选合适目标", "填写信息并执行操作", "接收并验证完成结果")
    else ->
        Triple("识别当前界面与目标", "在手机中自动执行步骤", "接收并验证执行结果")
}

private fun buildStructuredPhases(
    intent: String,
    humanSteps: List<String>,
    reply: String,
    errorMsg: String?,
    active: Boolean,
    stopped: Boolean,
    createdAtMs: Long,
    phaseTimes: Map<Int, Long>,
    endMs: Long,
): List<StructuredPhase> {
    if (intent.isBlank()) return emptyList()
    val t0 = formatClock(phaseTimes[0] ?: createdAtMs)
    val t1 = formatClock(phaseTimes[1] ?: createdAtMs)
    val t2 = formatClock(phaseTimes[2] ?: endMs)
    val t3 = formatClock(phaseTimes[3] ?: endMs)

    val allDone = !active && !stopped && errorMsg.isNullOrBlank() && reply.isNotBlank()
    val (p2Title, p3BaseTitle, p4Title) = deriveDomainPhaseTitles(intent)

    val p1State = StepPhaseState.DONE
    val p2State = when {
        allDone || humanSteps.isNotEmpty() -> StepPhaseState.DONE
        active -> StepPhaseState.ACTIVE
        else -> StepPhaseState.PENDING
    }
    val p3State = when {
        allDone -> StepPhaseState.DONE
        active && humanSteps.isNotEmpty() -> StepPhaseState.ACTIVE
        !active && (!errorMsg.isNullOrBlank() || stopped) && humanSteps.isNotEmpty() -> StepPhaseState.ACTIVE
        else -> StepPhaseState.PENDING
    }
    val p4State = when {
        allDone -> StepPhaseState.DONE
        else -> StepPhaseState.PENDING
    }

    val tailSteps = humanSteps.takeLast(4)
    val subSteps = tailSteps.mapIndexed { idx, line ->
        val isLastActive = active && idx == tailSteps.lastIndex
        Pair(!isLastActive, line)
    }.ifEmpty {
        if (active) listOf(false to "正在准备下一步操作") else emptyList()
    }

    return listOf(
        StructuredPhase("理解任务并规划步骤", p1State, t0),
        StructuredPhase(p2Title, p2State, if (p2State != StepPhaseState.PENDING) t1 else ""),
        StructuredPhase(
            title = if (p3State == StepPhaseState.ACTIVE && active) "$p3BaseTitle（执行中）" else p3BaseTitle,
            state = p3State,
            timeLabel = if (p3State != StepPhaseState.PENDING) t2 else "",
            subSteps = subSteps,
        ),
        StructuredPhase(
            title = p4Title,
            state = p4State,
            timeLabel = if (p4State == StepPhaseState.DONE) t3 else "",
        ),
    )
}

private fun buildTimelineEntries(
    intent: String,
    humanSteps: List<String>,
    reply: String,
    errorMsg: String?,
    active: Boolean,
    stopped: Boolean,
    createdAtMs: Long,
    endMs: Long,
): List<TimelineEntry> {
    if (intent.isBlank()) return emptyList()
    val t0 = formatClock(createdAtMs)
    val tEnd = formatClock(endMs)
    val out = mutableListOf(TimelineEntry(t0, "任务创建：${intent.take(26)}"))
    humanSteps
        .distinct()
        .takeLast(3)
        .forEach { out += TimelineEntry(tEnd, it) }
    when {
        stopped -> out += TimelineEntry(tEnd, "已手动停止执行")
        !active && reply.isNotBlank() && errorMsg.isNullOrBlank() -> {
            val cleanReply = reply.lineSequence()
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
                .replace(Regex("""[*#`>]"""), "")
                .trim()
                .take(30)
            out += TimelineEntry(tEnd, "任务完成：$cleanReply")
        }
        !errorMsg.isNullOrBlank() -> out += TimelineEntry(tEnd, "等待进一步处理")
    }
    return out.take(5)
}
