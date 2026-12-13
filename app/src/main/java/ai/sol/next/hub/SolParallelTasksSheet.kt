/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Parallel Multi-Agent Mission Control)
 */

package ai.sol.next.hub

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.hyper.SolHumanStepNarrator
import ai.sol.next.session.SolSessionHub
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private fun formatElapsedLabel(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    return if (safe < 60) {
        "${safe}s"
    } else {
        val m = safe / 60
        val s = safe % 60
        "${m}m ${s.toString().padStart(2, '0')}s"
    }
}

/**
 * Sol Next Parallel Multi-Agent Mission Control Sheet:
 * - Displays active foreground main-channel execution and all concurrent background agent tasks
 * - Launches independent parallel tasks without interrupting ongoing work
 * - 1-tap inspect, stop, copy, adopt to chat, retry, or clear finished tasks
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolParallelTasksSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onAdoptResultToChat: (String) -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val hairline = palette.ink.copy(alpha = 0.08f)
    val emerald = remember(isDark) { if (isDark) Color(0xFF34D399) else Color(0xFF10B981) }
    val warmRed = remember(isDark) { if (isDark) Color(0xFFF87171) else Color(0xFFDC2626) }
    val warmRedSoft = remember(isDark) { if (isDark) Color(0xFF3B1D1D) else Color(0xFFFEECEC) }

    val parallelTasks by app.parallelTasks.tasks.collectAsState()
    val mainLiveTurn by app.session.liveTurn.collectAsState()

    var composerOpen by remember { mutableStateOf(false) }
    var newTaskDraft by remember { mutableStateOf("") }
    var expandedTaskId by remember { mutableStateOf<String?>(null) }
    var mainExpanded by remember { mutableStateOf(false) }
    var copiedTip by remember { mutableStateOf<String?>(null) }

    val mainActive = mainLiveTurn?.active == true
    val runningTotal = parallelTasks.count { it.status == ParallelTaskStatus.RUNNING } + if (mainActive) 1 else 0
    val finishedCount = parallelTasks.count { it.status != ParallelTaskStatus.RUNNING }
    val hasAnyTask = parallelTasks.isNotEmpty() || mainActive

    // Live 1s elapsed tick strictly while at least one task is running (zero idle wakeups)
    var liveTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(runningTotal > 0) {
        while (runningTotal > 0) {
            delay(1_000L)
            liveTick++
        }
    }

    // Auto-clear copy toast cleanly
    LaunchedEffect(copiedTip) {
        if (!copiedTip.isNullOrBlank()) {
            delay(2_600L)
            copiedTip = null
        }
    }

    val composerFocus = remember { FocusRequester() }
    LaunchedEffect(composerOpen) {
        if (composerOpen) {
            delay(80L)
            runCatching { composerFocus.requestFocus() }
        }
    }

    val submitNewTask = {
        val clean = newTaskDraft.trim()
        if (clean.isNotEmpty()) {
            app.parallelTasks.launchConcurrentTask(clean)
            newTaskDraft = ""
            composerOpen = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(palette.ink.copy(alpha = 0.16f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 6.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Header: Clean bold title + calm live counter + top-right actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("多智能体并行任务"),
                        style = SolType.Title.copy(
                            fontSize = 22.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = palette.ink,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        MissionStatusDot(
                            isRunning = runningTotal > 0,
                            color = if (runningTotal > 0) palette.blue else palette.ink3.copy(alpha = 0.45f),
                        )
                        val counterText = if (finishedCount > 0) {
                            "$runningTotal 个运行中 · $finishedCount 个已结束"
                        } else {
                            "$runningTotal 个运行中"
                        }
                        Text(
                            text = counterText,
                            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                            color = palette.ink2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (finishedCount > 0) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("清理"),
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink2,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable { app.parallelTasks.clearFinished() }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                    if (hasAnyTask || composerOpen) {
                        Surface(
                            onClick = { composerOpen = !composerOpen },
                            shape = SolShapes.Pill,
                            color = if (composerOpen) palette.surfaceHigh else palette.blueContainer,
                            border = BorderStroke(0.5.dp, hairline),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                OrbitIcon(
                                    kind = if (composerOpen) OrbitIconKind.CLOSE else OrbitIconKind.PLUS,
                                    tint = if (composerOpen) palette.ink2 else palette.onBlueContainer,
                                    size = 14.dp,
                                )
                                Text(
                                    text = if (composerOpen) "收起" else "新建",
                                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (composerOpen) palette.ink2 else palette.onBlueContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // Smooth Inline Parallel Task Composer
            AnimatedVisibility(
                visible = composerOpen,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                ParallelTaskComposerCard(
                    draft = newTaskDraft,
                    onDraftChange = { newTaskDraft = it },
                    focusRequester = composerFocus,
                    palette = palette,
                    hairline = hairline,
                    onCancel = { composerOpen = false },
                    onSubmit = submitNewTask,
                )
            }

            // Calm Copy Confirmation Banner
            if (!copiedTip.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.greenSoft,
                    border = BorderStroke(0.5.dp, emerald.copy(alpha = 0.22f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OrbitIcon(kind = OrbitIconKind.CHECK, tint = emerald, size = 15.dp)
                        Text(
                            text = copiedTip!!,
                            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                            color = emerald,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Active Primary Channel Card + Parallel Task Cards OR Clean Empty State
            if (!hasAnyTask) {
                if (!composerOpen) {
                    ParallelEmptyMissionCard(
                        palette = palette,
                        hairline = hairline,
                        emerald = emerald,
                        onCreateTask = { composerOpen = true },
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // Slot 0: Primary Foreground Channel (if active)
                    mainLiveTurn?.takeIf { it.active }?.let { live ->
                        PrimaryChannelMissionCard(
                            live = live,
                            expanded = mainExpanded,
                            palette = palette,
                            hairline = hairline,
                            warmRed = warmRed,
                            warmRedSoft = warmRedSoft,
                            onToggleExpand = { mainExpanded = !mainExpanded },
                            onStop = { app.session.stopCurrent() },
                        )
                    }

                    // Concurrent Background Agent Tasks
                    parallelTasks.forEach { task ->
                        // Read liveTick for running tasks so elapsed time advances cleanly every second
                        val elapsedSec = remember(task.id, task.status, task.finishedAtMs, if (task.status == ParallelTaskStatus.RUNNING) liveTick else 0L) {
                            task.elapsedSec
                        }
                        val expanded = expandedTaskId == task.id
                        ParallelTaskMissionCard(
                            task = task,
                            elapsedSec = elapsedSec,
                            expanded = expanded,
                            palette = palette,
                            hairline = hairline,
                            emerald = emerald,
                            warmRed = warmRed,
                            warmRedSoft = warmRedSoft,
                            onToggleExpand = { expandedTaskId = if (expanded) null else task.id },
                            onStop = { app.parallelTasks.stopTask(task.id) },
                            onDismissTask = { app.parallelTasks.dismissTask(task.id) },
                            onRetry = {
                                app.parallelTasks.launchConcurrentTask(
                                    rawPrompt = task.prompt,
                                    titleOverride = task.title,
                                )
                            },
                            onCopy = {
                                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText(task.title, task.resultText))
                                copiedTip = "已复制「${task.title.take(14)}」执行结果"
                            },
                            onAdopt = {
                                onDismiss()
                                onAdoptResultToChat("基于刚才并行任务「${task.title}」的结论继续推进：\n${task.resultText.take(600)}")
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ParallelTaskComposerCard(
    draft: String,
    onDraftChange: (String) -> Unit,
    focusRequester: FocusRequester,
    palette: OrbitPalette,
    hairline: Color,
    onCancel: () -> Unit,
    onSubmit: () -> Unit,
) {
    val canLaunch = draft.isNotBlank()

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, palette.blue.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp),
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("描述需要并行处理的任务，例如：对比竞品方案、梳理代码仓库、撰写专题调研…"),
                        style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 21.sp),
                        color = palette.ink3,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    textStyle = SolType.Body.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        color = palette.ink,
                    ),
                    cursorBrush = SolidColor(palette.blue),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (canLaunch) onSubmit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(hairline),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("独立通道执行，不打断当前对话"),
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("取消"),
                        style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(onClick = onCancel)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(SolShapes.Pill)
                            .background(palette.blue)
                            .alpha(if (canLaunch) 1f else 0.42f)
                            .clickable(enabled = canLaunch, role = Role.Button, onClick = onSubmit)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("启动任务"),
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlue,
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
private fun PrimaryChannelMissionCard(
    live: SolSessionHub.LiveTurn,
    expanded: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    warmRed: Color,
    warmRedSoft: Color,
    onToggleExpand: () -> Unit,
    onStop: () -> Unit,
) {
    val human = remember(live.statusHint, live.logs.lastOrNull()) {
        SolHumanStepNarrator.humanize(live.statusHint.ifBlank { live.logs.lastOrNull().orEmpty() })
    }
    val preview = remember(expanded, live.streamedReply, live.logs, human.headline) {
        when {
            expanded && live.streamedReply.isNotBlank() -> live.streamedReply.trim()
            expanded && live.logs.isNotEmpty() -> live.logs.takeLast(4).joinToString("\n") {
                SolHumanStepNarrator.humanize(it).headline
            }
            else -> human.headline
        }
    }

    Surface(
        onClick = onToggleExpand,
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, palette.blue.copy(alpha = 0.26f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    MissionStatusDot(isRunning = true, color = palette.blue)
                    Text(
                        text = "主通道 · ${human.stageTag}",
                        style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.blue,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("实时执行"),
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                )
            }

            Text(
                text = live.intentText.ifBlank { "主通道任务执行中" },
                style = SolType.BodyStrong.copy(
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            SlimTaskProgressBar(
                status = ParallelTaskStatus.RUNNING,
                accentColor = palette.blue,
                emeraldColor = palette.green,
                warmRedColor = warmRed,
                neutralColor = palette.ink3,
                trackColor = hairline,
            )

            Text(
                text = preview,
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink2,
                maxLines = if (expanded) 12 else 2,
                overflow = TextOverflow.Ellipsis,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(hairline),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MissionActionPill(
                    label = if (expanded) "收起" else "查看",
                    bg = palette.surfaceHigh,
                    fg = palette.ink,
                    border = hairline,
                    onClick = onToggleExpand,
                )
                MissionActionPill(
                    label = "停止",
                    bg = warmRedSoft,
                    fg = warmRed,
                    border = warmRed.copy(alpha = 0.16f),
                    onClick = onStop,
                )
            }
        }
    }
}

@Composable
private fun ParallelTaskMissionCard(
    task: ParallelTaskItem,
    elapsedSec: Int,
    expanded: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    emerald: Color,
    warmRed: Color,
    warmRedSoft: Color,
    onToggleExpand: () -> Unit,
    onStop: () -> Unit,
    onDismissTask: () -> Unit,
    onRetry: () -> Unit,
    onCopy: () -> Unit,
    onAdopt: () -> Unit,
) {
    val isRunning = task.status == ParallelTaskStatus.RUNNING
    val statusColor = when (task.status) {
        ParallelTaskStatus.RUNNING -> palette.blue
        ParallelTaskStatus.DONE -> emerald
        ParallelTaskStatus.ERROR -> warmRed
        ParallelTaskStatus.STOPPED -> palette.ink3
    }
    val statusText = when (task.status) {
        ParallelTaskStatus.RUNNING -> task.stageTag.ifBlank { "运行中" }
        ParallelTaskStatus.DONE -> "已完成"
        ParallelTaskStatus.ERROR -> "执行失败"
        ParallelTaskStatus.STOPPED -> "已停止"
    }
    val previewText = when {
        expanded && task.resultText.isNotBlank() -> task.resultText.trim()
        expanded -> task.liveHeadline.ifBlank { task.prompt }
        else -> task.liveHeadline
    }

    Surface(
        onClick = onToggleExpand,
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(
            width = 0.5.dp,
            color = if (isRunning) palette.blue.copy(alpha = 0.22f) else hairline,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Status dot + lane/status label + calm elapsed duration
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    MissionStatusDot(isRunning = isRunning, color = statusColor)
                    Text(
                        text = "${task.lane.labelZh} · $statusText",
                        style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        color = if (task.status == ParallelTaskStatus.STOPPED) palette.ink2 else statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = formatElapsedLabel(elapsedSec),
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                )
            }

            // Crisp Row Title
            Text(
                text = task.title,
                style = SolType.BodyStrong.copy(
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // Slim Linear Progress Bar
            SlimTaskProgressBar(
                status = task.status,
                accentColor = palette.blue,
                emeraldColor = emerald,
                warmRedColor = warmRed,
                neutralColor = palette.ink3,
                trackColor = hairline,
            )

            // Crisp Output Preview
            Text(
                text = previewText,
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink2,
                maxLines = if (expanded) 20 else 2,
                overflow = TextOverflow.Ellipsis,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(hairline),
            )

            // Clean 1-Tap Actions Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MissionActionPill(
                        label = if (expanded) "收起" else "查看",
                        bg = palette.surfaceHigh,
                        fg = palette.ink,
                        border = hairline,
                        onClick = onToggleExpand,
                    )

                    when (task.status) {
                        ParallelTaskStatus.RUNNING -> {
                            MissionActionPill(
                                label = "停止",
                                bg = warmRedSoft,
                                fg = warmRed,
                                border = warmRed.copy(alpha = 0.16f),
                                onClick = onStop,
                            )
                        }
                        ParallelTaskStatus.DONE -> {
                            if (task.resultText.isNotBlank()) {
                                MissionActionPill(
                                    label = "带入对话",
                                    bg = palette.blueContainer,
                                    fg = palette.onBlueContainer,
                                    border = palette.blue.copy(alpha = 0.14f),
                                    onClick = onAdopt,
                                )
                                MissionActionPill(
                                    label = "复制",
                                    bg = palette.surfaceHigh,
                                    fg = palette.ink2,
                                    border = hairline,
                                    onClick = onCopy,
                                )
                            }
                        }
                        ParallelTaskStatus.ERROR, ParallelTaskStatus.STOPPED -> {
                            MissionActionPill(
                                label = "重试",
                                bg = palette.surfaceHigh,
                                fg = palette.ink,
                                border = hairline,
                                onClick = onRetry,
                            )
                        }
                    }
                }

                if (!isRunning) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismissTask),
                        contentAlignment = Alignment.Center,
                    ) {
                        OrbitIcon(
                            kind = OrbitIconKind.TRASH,
                            tint = palette.ink3,
                            size = 16.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MissionActionPill(
    label: String,
    bg: Color,
    fg: Color,
    border: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(SolShapes.Pill)
            .background(bg)
            .border(0.5.dp, border, SolShapes.Pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun MissionStatusDot(
    isRunning: Boolean,
    color: Color,
) {
    if (isRunning) {
        val transition = rememberInfiniteTransition(label = "mission_dot_pulse")
        val pulse by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1_400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "mission_dot_alpha",
        )
        Box(
            modifier = Modifier.size(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size((10f + 4f * pulse).dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = 0.16f + 0.16f * (1f - pulse))),
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color),
            )
        }
    } else {
        Box(
            modifier = Modifier.size(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color),
            )
        }
    }
}

@Composable
private fun SlimTaskProgressBar(
    status: ParallelTaskStatus,
    accentColor: Color,
    emeraldColor: Color,
    warmRedColor: Color,
    neutralColor: Color,
    trackColor: Color,
) {
    val sweep = if (status == ParallelTaskStatus.RUNNING) {
        val transition = rememberInfiniteTransition(label = "mission_bar_sweep")
        transition.animateFloat(
            initialValue = -0.35f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1_550, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "mission_bar_offset",
        ).value
    } else {
        0f
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(3.dp)
            .clip(CircleShape),
    ) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius)

        when (status) {
            ParallelTaskStatus.RUNNING -> {
                val segWidth = size.width * 0.36f
                val left = (sweep * size.width).coerceAtLeast(0f)
                val right = (sweep * size.width + segWidth).coerceAtMost(size.width)
                if (right > left) {
                    drawRoundRect(
                        color = accentColor,
                        topLeft = Offset(left, 0f),
                        size = Size(right - left, size.height),
                        cornerRadius = radius,
                    )
                }
            }
            ParallelTaskStatus.DONE -> {
                drawRoundRect(
                    color = emeraldColor.copy(alpha = 0.85f),
                    size = size,
                    cornerRadius = radius,
                )
            }
            ParallelTaskStatus.ERROR -> {
                drawRoundRect(
                    color = warmRedColor.copy(alpha = 0.72f),
                    size = Size(size.width * 0.62f, size.height),
                    cornerRadius = radius,
                )
            }
            ParallelTaskStatus.STOPPED -> {
                drawRoundRect(
                    color = neutralColor.copy(alpha = 0.35f),
                    size = Size(size.width * 0.32f, size.height),
                    cornerRadius = radius,
                )
            }
        }
    }
}

@Composable
private fun ParallelEmptyMissionCard(
    palette: OrbitPalette,
    hairline: Color,
    emerald: Color,
    onCreateTask: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Minimalist geometric parallel-lanes vector illustration
            Canvas(modifier = Modifier.size(width = 96.dp, height = 56.dp)) {
                val trackStroke = 1.6.dp.toPx()
                val trackColor = palette.ink.copy(alpha = 0.12f)
                val yPositions = listOf(size.height * 0.20f, size.height * 0.50f, size.height * 0.80f)

                yPositions.forEach { y ->
                    drawLine(
                        color = trackColor,
                        start = Offset(size.width * 0.10f, y),
                        end = Offset(size.width * 0.90f, y),
                        strokeWidth = trackStroke,
                        cap = StrokeCap.Round,
                    )
                }

                // Active progress segments on 3 parallel lanes
                drawLine(
                    color = palette.blue,
                    start = Offset(size.width * 0.10f, yPositions[0]),
                    end = Offset(size.width * 0.62f, yPositions[0]),
                    strokeWidth = trackStroke * 1.35f,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = emerald,
                    start = Offset(size.width * 0.10f, yPositions[1]),
                    end = Offset(size.width * 0.82f, yPositions[1]),
                    strokeWidth = trackStroke * 1.35f,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = palette.blue.copy(alpha = 0.55f),
                    start = Offset(size.width * 0.10f, yPositions[2]),
                    end = Offset(size.width * 0.42f, yPositions[2]),
                    strokeWidth = trackStroke * 1.35f,
                    cap = StrokeCap.Round,
                )

                // Clean circular agent nodes
                val nodeR = 4.2.dp.toPx()
                val ringStroke = Stroke(width = 1.6.dp.toPx())
                drawCircle(color = palette.blue.copy(alpha = 0.20f), radius = nodeR * 1.9f, center = Offset(size.width * 0.62f, yPositions[0]))
                drawCircle(color = palette.blue, radius = nodeR, center = Offset(size.width * 0.62f, yPositions[0]))

                drawCircle(color = palette.surface, radius = nodeR, center = Offset(size.width * 0.82f, yPositions[1]))
                drawCircle(color = emerald, radius = nodeR, center = Offset(size.width * 0.82f, yPositions[1]), style = ringStroke)

                drawCircle(color = palette.surface, radius = nodeR, center = Offset(size.width * 0.42f, yPositions[2]))
                drawCircle(color = palette.blue.copy(alpha = 0.7f), radius = nodeR, center = Offset(size.width * 0.42f, yPositions[2]), style = ringStroke)
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("暂无并行任务"),
                    style = SolType.BodyStrong.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("可同时派生多路智能体处理网页调研、代码协作与深度分析，各通道独立推进，互不打断主对话。"),
                    style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 20.sp),
                    color = palette.ink2,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(4.dp))

            Box(
                modifier = Modifier
                    .height(48.dp)
                    .clip(SolShapes.Pill)
                    .background(palette.blue)
                    .clickable(role = Role.Button, onClick = onCreateTask)
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("+ 新建并行任务"),
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.onBlue,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
