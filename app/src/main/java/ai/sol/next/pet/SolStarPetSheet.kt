/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Muse Flagship Companion Sheet)
 */

package ai.sol.next.pet

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val MUSE_TABS = listOf("伴侣中控", "目标与任务", "形象与权限")
private val FOCUS_PRESET_MINUTES = listOf(15, 25, 45)

/**
 * **Sol Next v9.7.0 — 3D Living Interactive Companion Flagship Sheet**
 *
 * Designed with Apple / Pixar / HyperOS restraint (generous spacing, zero badge walls, zero chip soup):
 * - **Hero Stage (`188.dp+`)**: Interactive `136.dp` 3D figurine over a soft studio spotlight backdrop
 *   (finger drag tilts in 3D space up to ±22°, tap triggers Pixar squash-and-stretch + golden hearts),
 *   customizable pet name, 1 calm live status subtitle, and 1 crisp primary voice-talk pill CTA.
 * - **3-Tab Segmented Control**:
 *   1. `伴侣中控`: Pending Human-in-the-Loop approval guardrail (only when non-empty), quick inline
 *      conversation box, and active Focus Timer card (`25 分钟专注`).
 *   2. `目标与任务`: Spacious Muse Goals list with progress bars, step checkboxes, and a clean `+ 新建目标` sheet.
 *   3. `形象与权限`: Spacious 2×2 3D figurine gallery of the 4 featured studio companions + iOS-style
 *      grouped toggle rows for all 6 granular privacy & autonomy permissions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolStarPetSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onLaunchVoice: () -> Unit = {},
    onTriggerScreenRadar: () -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val store = app.starPet
    val petState by store.state.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var quickInput by remember { mutableStateOf("") }
    var focusSelectedMin by remember { mutableIntStateOf(25) }

    // Goal creation sheet state (Tab 1)
    var showCreateGoal by remember { mutableStateOf(false) }
    var goalTitleDraft by remember { mutableStateOf("") }
    var goalScheduleDraft by remember { mutableStateOf("") }
    var goalCategory by remember { mutableStateOf(PetGoalCategory.WORK) }

    // Inline pet rename state (Hero / Tab 2)
    var editingName by remember { mutableStateOf(false) }
    var nameDraft by remember(petState.name) { mutableStateOf(petState.name) }

    // Quiet petting hint shown only until the user's first tap/rub on the 3D figurine
    var hasPettedOnStage by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        store.decayTransientMoodIfStale()
    }

    // Live 1-second focus countdown ticker
    LaunchedEffect(petState.focusEndsAtMs) {
        if (petState.focusEndsAtMs <= 0L) return@LaunchedEffect
        while (true) {
            val cur = System.currentTimeMillis()
            nowMs = cur
            if (cur >= petState.focusEndsAtMs) {
                store.stopFocus(completed = true)
                break
            }
            delay(1_000L)
        }
    }

    val isFocusing = petState.isFocusing(nowMs)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // =================================================================
            // Hero Stage (Airy 3D Studio Spotlight Interactive Showcase — 136dp)
            // =================================================================
            MuseHeroStage(
                state = petState,
                nowMs = nowMs,
                palette = palette,
                isDark = isDark,
                showTouchHint = !hasPettedOnStage,
                onInteractAvatar = {
                    hasPettedOnStage = true
                    store.petHead()
                },
                onLaunchVoice = {
                    onDismiss()
                    onLaunchVoice()
                },
            )

            // =================================================================
            // Clean 3-Tab Segmented Control
            // =================================================================
            MuseSegmentedTabs(
                selectedTab = selectedTab,
                onSelect = { selectedTab = it },
                palette = palette,
            )

            // =================================================================
            // Tab Content
            // =================================================================
            when (selectedTab) {
                0 -> CompanionControlTab(
                    state = petState,
                    store = store,
                    palette = palette,
                    isDark = isDark,
                    isFocusing = isFocusing,
                    nowMs = nowMs,
                    focusSelectedMin = focusSelectedMin,
                    onSelectFocusMin = { focusSelectedMin = it },
                    quickInput = quickInput,
                    onQuickInputChange = { quickInput = it },
                    onSubmitQuickInput = {
                        val clean = quickInput.trim()
                        if (clean.isNotEmpty()) {
                            quickInput = ""
                            store.submitQuickPrompt(clean)
                        }
                    },
                    onTriggerScreenRadar = {
                        onDismiss()
                        onTriggerScreenRadar()
                    },
                )

                1 -> GoalsAndTasksTab(
                    state = petState,
                    store = store,
                    palette = palette,
                    showCreateGoal = showCreateGoal,
                    onToggleCreateGoal = { showCreateGoal = !showCreateGoal },
                    goalTitleDraft = goalTitleDraft,
                    onGoalTitleChange = { goalTitleDraft = it },
                    goalScheduleDraft = goalScheduleDraft,
                    onGoalScheduleChange = { goalScheduleDraft = it },
                    goalCategory = goalCategory,
                    onGoalCategoryChange = { goalCategory = it },
                    onCreateGoal = {
                        val cleanTitle = goalTitleDraft.trim()
                        if (cleanTitle.isNotEmpty()) {
                            store.addGoal(
                                title = cleanTitle,
                                category = goalCategory,
                                linkedSchedule = goalScheduleDraft.trim(),
                            )
                            goalTitleDraft = ""
                            goalScheduleDraft = ""
                            showCreateGoal = false
                        }
                    },
                )

                else -> IdentityAndPermissionsTab(
                    state = petState,
                    store = store,
                    palette = palette,
                    isDark = isDark,
                    editingName = editingName,
                    nameDraft = nameDraft,
                    onStartEditName = {
                        nameDraft = petState.name
                        editingName = true
                    },
                    onNameDraftChange = { nameDraft = it.take(12) },
                    onSaveName = {
                        store.rename(nameDraft)
                        editingName = false
                    },
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

// =============================================================================
// Hero Stage (Airy 3D Studio Spotlight Interactive Showcase — 136dp Figurine)
// =============================================================================

@Composable
private fun MuseHeroStage(
    state: StarPetState,
    nowMs: Long,
    palette: OrbitPalette,
    isDark: Boolean,
    showTouchHint: Boolean,
    onInteractAvatar: () -> Unit,
    onLaunchVoice: () -> Unit,
) {
    val glowPrimary = Color(state.skin.accentHex)
    val glowSecondary = Color(state.skin.secondaryGlowHex)

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 188.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            glowPrimary.copy(alpha = if (isDark) 0.16f else 0.10f),
                            glowSecondary.copy(alpha = if (isDark) 0.08f else 0.04f),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(horizontal = 18.dp, vertical = 18.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.Center),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier.size(144.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        // Soft Studio Spotlight Backdrop behind the 3D figurine
                        Box(
                            modifier = Modifier
                                .size(140.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = if (isDark) 0.12f else 0.72f),
                                            glowPrimary.copy(alpha = if (isDark) 0.28f else 0.18f),
                                            glowSecondary.copy(alpha = if (isDark) 0.12f else 0.07f),
                                            Color.Transparent,
                                        ),
                                    ),
                                ),
                        )
                        SolStarPetAvatar(
                            state = state,
                            size = 136.dp,
                            voiceLevel = state.voiceAmplitude,
                            interactive = true,
                            onPet = onInteractAvatar,
                            onClick = onInteractAvatar,
                        )
                    }
                    AnimatedVisibility(
                        visible = showTouchHint,
                        enter = fadeIn(tween(220)),
                        exit = fadeOut(tween(300)),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("轻触或滑动抚摸"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Normal),
                            color = palette.ink3,
                            maxLines = 1,
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = state.name,
                        style = SolType.Title.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = state.liveHeroSubtitle(nowMs),
                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = if (state.hasPendingApproval) palette.amber else palette.ink2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Button(
                        onClick = onLaunchVoice,
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                        ),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp),
                        modifier = Modifier.height(38.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("开始语音对话"),
                            style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// Clean 3-Tab Segmented Control
// =============================================================================

@Composable
private fun MuseSegmentedTabs(
    selectedTab: Int,
    onSelect: (Int) -> Unit,
    palette: OrbitPalette,
) {
    Surface(
        shape = RoundedCornerShape(15.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MUSE_TABS.forEachIndexed { idx, label ->
                val active = selectedTab == idx
                Surface(
                    onClick = { onSelect(idx) },
                    shape = RoundedCornerShape(11.dp),
                    color = if (active) palette.blueContainer else Color.Transparent,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = SolType.Micro.copy(
                                fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (active) palette.onBlueContainer else palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// Tab 0: 伴侣中控 (Approval Guardrail + Quick Inline Chat + Focus Timer)
// =============================================================================

@Composable
private fun CompanionControlTab(
    state: StarPetState,
    store: SolStarPetStore,
    palette: OrbitPalette,
    isDark: Boolean,
    isFocusing: Boolean,
    nowMs: Long,
    focusSelectedMin: Int,
    onSelectFocusMin: (Int) -> Unit,
    quickInput: String,
    onQuickInputChange: (String) -> Unit,
    onSubmitQuickInput: () -> Unit,
    onTriggerScreenRadar: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. Human-in-the-Loop Pending Approval Card (ONLY rendered when non-empty!)
        if (state.pendingApprovals.isNotEmpty()) {
            state.pendingApprovals.forEach { approval ->
                ApprovalGuardrailCard(
                    item = approval,
                    palette = palette,
                    onApprove = { store.approveAction(approval.id) },
                    onReject = { store.rejectAction(approval.id) },
                )
            }
        }

        // 2. Quick Inline Conversation Box
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("快捷对话"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                        color = palette.ink,
                    )
                    if (state.permissions.allowScreenAwareness) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("识屏协助 ›"),
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable(onClick = onTriggerScreenRadar)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                val recentMessages = state.quickMessages.takeLast(3)
                if (recentMessages.isEmpty()) {
                    Text(
                        text = "直接向${state.skin.shortNameZh}发送一句指令，例如「新建目标 整理周报」或「开启 25 分钟专注」。",
                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = palette.ink2,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        recentMessages.forEach { msg ->
                            val isUser = msg.role == PetMessageRole.USER
                            val bg = when (msg.role) {
                                PetMessageRole.USER -> palette.blueContainer
                                PetMessageRole.SYSTEM -> palette.amberSoft
                                PetMessageRole.COMPANION -> palette.sheetBg
                            }
                            val fg = when (msg.role) {
                                PetMessageRole.USER -> palette.onBlueContainer
                                PetMessageRole.SYSTEM -> palette.amber
                                PetMessageRole.COMPANION -> palette.ink
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(bg)
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    if (msg.tag.isNotBlank() && !isUser) {
                                        Text(
                                            text = msg.tag,
                                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (msg.role == PetMessageRole.SYSTEM) palette.amber else palette.ink3,
                                        )
                                    }
                                    Text(
                                        text = msg.text,
                                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                        color = fg,
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(palette.composerBg)
                            .border(0.75.dp, palette.border, RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (quickInput.isEmpty()) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("输入指令或状态更新…"),
                                style = SolType.Body.copy(fontSize = 13.5.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = quickInput,
                            onValueChange = { onQuickInputChange(it.take(160)) },
                            singleLine = true,
                            textStyle = SolType.Body.copy(fontSize = 13.5.sp, color = palette.ink),
                            cursorBrush = SolidColor(palette.blue),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { onSubmitQuickInput() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Surface(
                        onClick = onSubmitQuickInput,
                        shape = SolShapes.Pill,
                        color = if (quickInput.isNotBlank()) palette.blue else palette.surfaceHigh,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("发送"),
                            style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = if (quickInput.isNotBlank()) palette.onBlue else palette.ink3,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        // 3. Active Focus Timer Card (25 分钟专注)
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (isFocusing) "心流专注进行中" else "25 分钟专注",
                            style = SolType.BodyStrong.copy(fontSize = 15.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = if (isFocusing) {
                                "${state.name}正在静默守护 · 今日已累计 ${state.focusMinutesToday} 分钟"
                            } else {
                                "进入安静专注时段，屏蔽非紧急打扰"
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink2,
                        )
                    }
                    if (isFocusing) {
                        Text(
                            text = state.focusRemainingLabel(nowMs),
                            style = SolType.Title.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold),
                            color = palette.blue,
                        )
                    }
                }

                if (isFocusing) {
                    LinearProgressIndicator(
                        progress = { state.focusProgress(nowMs) },
                        color = palette.blue,
                        trackColor = palette.blueContainer.copy(alpha = if (isDark) 0.35f else 0.5f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(SolShapes.Pill),
                    )
                    OutlinedButton(
                        onClick = { store.stopFocus(completed = false) },
                        shape = SolShapes.Pill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("结束本次专注"))
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FOCUS_PRESET_MINUTES.forEach { mins ->
                                val selected = focusSelectedMin == mins
                                Surface(
                                    onClick = { onSelectFocusMin(mins) },
                                    shape = SolShapes.Pill,
                                    color = if (selected) palette.blueContainer else palette.sheetBg,
                                    border = BorderStroke(
                                        0.75.dp,
                                        if (selected) palette.blue else palette.border,
                                    ),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = "${mins} 分钟",
                                        style = SolType.Micro.copy(
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (selected) palette.onBlueContainer else palette.ink2,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 9.dp),
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = { store.startFocus(focusSelectedMin) },
                            shape = SolShapes.Pill,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                            ),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 11.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "开始 $focusSelectedMin 分钟专注",
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ApprovalGuardrailCard(
    item: PetApprovalItem,
    palette: OrbitPalette,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val isHigh = item.riskLevel == PetApprovalRisk.HIGH
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
        border = BorderStroke(1.2.dp, if (isHigh) palette.red.copy(alpha = 0.55f) else palette.amber.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("待你授权确认"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp),
                    color = if (isHigh) palette.red else palette.amber,
                )
                Text(
                    text = item.riskLevel.labelZh,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    color = if (isHigh) palette.red else palette.amber,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(if (isHigh) palette.redSoft else palette.amberSoft)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
            Text(
                text = item.actionTitle,
                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                color = palette.ink,
            )
            Text(
                text = item.detail,
                style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = palette.ink2,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onReject,
                    shape = SolShapes.Pill,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("拒绝"), maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onApprove,
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.blue,
                        contentColor = palette.onBlue,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("批准执行"), maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

// =============================================================================
// Tab 1: 目标与任务 (Spacious Muse Goals + Clean "+ 新建目标" Sheet)
// =============================================================================

@Composable
private fun GoalsAndTasksTab(
    state: StarPetState,
    store: SolStarPetStore,
    palette: OrbitPalette,
    showCreateGoal: Boolean,
    onToggleCreateGoal: () -> Unit,
    goalTitleDraft: String,
    onGoalTitleChange: (String) -> Unit,
    goalScheduleDraft: String,
    onGoalScheduleChange: (String) -> Unit,
    goalCategory: PetGoalCategory,
    onGoalCategoryChange: (PetGoalCategory) -> Unit,
    onCreateGoal: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Section Header + Clean "+ 新建目标" trigger
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("伴侣目标板"),
                    style = SolType.BodyStrong.copy(fontSize = 16.sp),
                    color = palette.ink,
                )
                Text(
                    text = "${state.activeGoalsCount} 个活跃 · ${state.completedGoalsCount} 个已完成",
                    style = SolType.Micro.copy(fontSize = 12.sp),
                    color = palette.ink2,
                )
            }
            Surface(
                onClick = onToggleCreateGoal,
                shape = SolShapes.Pill,
                color = if (showCreateGoal) palette.surfaceHigh else palette.blue,
            ) {
                Text(
                    text = if (showCreateGoal) "收起" else "+ 新建目标",
                    style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = if (showCreateGoal) palette.ink else palette.onBlue,
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 8.dp),
                )
            }
        }

        // Clean expandable "+ 新建目标" input sheet
        AnimatedVisibility(
            visible = showCreateGoal,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = palette.surface,
                border = BorderStroke(1.dp, palette.blue.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("新建伴侣目标"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                        color = palette.ink,
                    )
                    OutlinedTextField(
                        value = goalTitleDraft,
                        onValueChange = { onGoalTitleChange(it.take(36)) },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("目标名称")) },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("如：每周五自动整理项目复盘")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PetGoalCategory.entries.forEach { cat ->
                            val selected = goalCategory == cat
                            Surface(
                                onClick = { onGoalCategoryChange(cat) },
                                shape = SolShapes.Pill,
                                color = if (selected) palette.blueContainer else palette.sheetBg,
                                border = BorderStroke(0.75.dp, if (selected) palette.blue else palette.border),
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = cat.labelZh,
                                        style = SolType.Micro.copy(
                                            fontSize = 12.5.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (selected) palette.onBlueContainer else palette.ink2,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = goalScheduleDraft,
                        onValueChange = { onGoalScheduleChange(it.take(24)) },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("执行频率（可选）")) },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("如：每天 08:30 / 实时守护")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = onCreateGoal,
                        enabled = goalTitleDraft.isNotBlank(),
                        shape = SolShapes.Pill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("创建目标"))
                    }

                    HorizontalDivider(color = palette.hairline)

                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("一键快速添加常用目标"),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink3,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SolStarPetStore.GOAL_PRESETS.forEach { preset ->
                            Surface(
                                onClick = {
                                    store.addPresetGoal(preset.id)
                                    onToggleCreateGoal()
                                },
                                shape = RoundedCornerShape(14.dp),
                                color = palette.sheetBg,
                                border = BorderStroke(0.75.dp, palette.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = preset.title,
                                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = "${preset.category.labelZh} · ${preset.linkedSchedule}",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                        )
                                    }
                                    Text(
                                        text = ai.sol.next.i18n.SolLabels.show("添加"),
                                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.blue,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Spacious Muse Goals List
        if (state.goals.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("暂无活跃目标"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = "点击右上角「+ 新建目标」，让${state.name}为你持续跟进重要事务。",
                        style = SolType.Body.copy(fontSize = 13.sp),
                        color = palette.ink2,
                    )
                }
            }
        } else {
            state.goals.forEach { goal ->
                MuseGoalCard(
                    goal = goal,
                    palette = palette,
                    onToggleStep = { stepId -> store.toggleGoalStep(goal.id, stepId) },
                    onTriggerRun = { store.triggerGoalRun(goal.id) },
                    onPause = { store.pauseGoal(goal.id) },
                    onComplete = { store.completeGoal(goal.id) },
                )
            }
        }
    }
}

@Composable
private fun MuseGoalCard(
    goal: PetGoal,
    palette: OrbitPalette,
    onToggleStep: (String) -> Unit,
    onTriggerRun: () -> Unit,
    onPause: () -> Unit,
    onComplete: () -> Unit,
) {
    val isCompleted = goal.status == PetGoalStatus.COMPLETED
    val isRunning = goal.status == PetGoalStatus.RUNNING
    val statusColor = when (goal.status) {
        PetGoalStatus.RUNNING -> palette.blue
        PetGoalStatus.COMPLETED -> palette.green
        PetGoalStatus.PAUSED -> palette.ink3
        PetGoalStatus.ACTIVE -> palette.ink2
    }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
        border = BorderStroke(
            if (isRunning) 1.1.dp else 0.75.dp,
            if (isRunning) palette.blue.copy(alpha = 0.55f) else palette.border,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = goal.title,
                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        append(goal.category.labelZh)
                        if (goal.linkedSchedule.isNotBlank()) append(" · ${goal.linkedSchedule}")
                    }
                    Text(
                        text = meta,
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = goal.status.labelZh,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = statusColor,
                )
            }

            // Spacious progress bar
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                LinearProgressIndicator(
                    progress = { goal.progress.coerceIn(0f, 1f) },
                    color = if (isCompleted) palette.green else palette.blue,
                    trackColor = palette.sheetBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(SolShapes.Pill),
                )
                if (goal.lastUpdateNote.isNotBlank()) {
                    Text(
                        text = goal.lastUpdateNote,
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Clean step checkboxes
            if (goal.steps.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    goal.steps.forEach { step ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onToggleStep(step.id) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(if (step.done) palette.blue else Color.Transparent)
                                    .border(
                                        width = 1.4.dp,
                                        color = if (step.done) palette.blue else palette.ink3,
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (step.done) {
                                    Text(
                                        text = "✓",
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                        color = palette.onBlue,
                                    )
                                }
                            }
                            Text(
                                text = step.title,
                                style = SolType.Body.copy(
                                    fontSize = 13.5.sp,
                                    textDecoration = if (step.done) TextDecoration.LineThrough else TextDecoration.None,
                                ),
                                color = if (step.done) palette.ink3 else palette.ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // Quiet action row
            if (!isCompleted) {
                HorizontalDivider(color = palette.hairline)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("标记完成"),
                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(onClick = onComplete)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        onClick = if (isRunning) onPause else onTriggerRun,
                        shape = SolShapes.Pill,
                        color = if (isRunning) palette.surfaceHigh else palette.blueContainer,
                    ) {
                        Text(
                            text = if (isRunning) "暂停执行" else "自主推进",
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            color = if (isRunning) palette.ink else palette.onBlueContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// Tab 2: 形象与权限 (2×2 Mascot Gallery + 6 iOS-Style Privacy Toggle Rows)
// =============================================================================

@Composable
private fun IdentityAndPermissionsTab(
    state: StarPetState,
    store: SolStarPetStore,
    palette: OrbitPalette,
    isDark: Boolean,
    editingName: Boolean,
    nameDraft: String,
    onStartEditName: () -> Unit,
    onNameDraftChange: (String) -> Unit,
    onSaveName: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        // 1. Clean, Spacious 2×2 3D Figurine Gallery of the 4 Featured Companions
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("3D 伴侣形象"),
                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                color = palette.ink,
            )
            StarPetSkin.FEATURED_SKINS.chunked(2).forEach { rowSkins ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    rowSkins.forEach { skin ->
                        val selected = state.skin == skin
                        val previewState = remember(skin) {
                            StarPetState(
                                name = skin.labelZh,
                                skin = skin,
                                accessory = StarPetAccessory.NONE,
                                mood = StarPetMood.IDLE,
                            )
                        }
                        Surface(
                            onClick = { store.setSkin(skin) },
                            shape = RoundedCornerShape(24.dp),
                            color = if (selected) {
                                palette.blueContainer.copy(alpha = if (isDark) 0.42f else 0.52f)
                            } else {
                                palette.surface
                            },
                            border = BorderStroke(
                                width = if (selected) 1.6.dp else 0.75.dp,
                                color = if (selected) palette.blue else palette.border,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(100.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(94.dp)
                                            .clip(CircleShape)
                                            .background(
                                                Brush.radialGradient(
                                                    colors = listOf(
                                                        Color.White.copy(alpha = if (isDark) 0.10f else 0.65f),
                                                        Color(skin.accentHex).copy(alpha = if (isDark) 0.26f else 0.16f),
                                                        Color.Transparent,
                                                    ),
                                                ),
                                            ),
                                    )
                                    SolStarPetAvatar(
                                        state = previewState,
                                        size = 92.dp,
                                    )
                                }
                                Text(
                                    text = skin.labelZh,
                                    style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = skin.taglineZh,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                                    color = if (selected) palette.blue else palette.ink3,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Clean Companion Identity Group (Rename + Floating Switch)
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (editingName) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = nameDraft,
                            onValueChange = onNameDraftChange,
                            label = { Text(ai.sol.next.i18n.SolLabels.show("伴侣名称")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = onSaveName,
                            shape = SolShapes.Pill,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("保存"), maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onStartEditName)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("伴侣名称"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = "${state.name}  ›",
                            style = SolType.Body.copy(fontSize = 14.sp),
                            color = palette.ink2,
                        )
                    }
                }
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                GroupedPermissionToggleRow(
                    title = "全局悬浮伴侣",
                    subtitle = "随所选 3D 形象实时同步，可随时一键关闭隐藏",
                    checked = state.floatingPetEnabled,
                    onCheckedChange = { store.setFloatingPetEnabled(it) },
                    palette = palette,
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                val islandCtx = androidx.compose.ui.platform.LocalContext.current
                remember(islandCtx) {
                    SolDynamicIslandPrefs.hydrate(islandCtx)
                    true
                }
                val islandEnabled by SolDynamicIslandPrefs.enabledFlow.collectAsState()
                GroupedPermissionToggleRow(
                    title = "顶部 3D 灵动岛",
                    subtitle = "3D 伴侣在顶部灵动岛来回漫步、实时播报任务与音乐",
                    checked = islandEnabled,
                    onCheckedChange = { SolDynamicIslandPrefs.setEnabled(islandCtx, it) },
                    palette = palette,
                )
            }
        }

        // 3. 6 Granular Privacy & Autonomy Permissions (iOS-Style Grouped Toggle Rows)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("隐私与自主权限"),
                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                color = palette.ink,
            )
            val perms = state.permissions
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    GroupedPermissionToggleRow(
                        title = "后台自主执行",
                        subtitle = "允许伴侣在后台安静推进目标与定时任务",
                        checked = perms.allowBackgroundTasks,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(allowBackgroundTasks = v) } },
                        palette = palette,
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                    GroupedPermissionToggleRow(
                        title = "主动轻提醒",
                        subtitle = "任务完成或重要节点时显示短暂自动淡出气泡",
                        checked = perms.allowProactiveNudges,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(allowProactiveNudges = v) } },
                        palette = palette,
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                    GroupedPermissionToggleRow(
                        title = "日程上下文感知",
                        subtitle = "读取日程安排以便提前提醒会议与关键截止点",
                        checked = perms.allowCalendarContext,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(allowCalendarContext = v) } },
                        palette = palette,
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                    GroupedPermissionToggleRow(
                        title = "文件工作区访问",
                        subtitle = "允许伴侣整理文档与自动归档会议纪要",
                        checked = perms.allowFileWorkspace,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(allowFileWorkspace = v) } },
                        palette = palette,
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                    GroupedPermissionToggleRow(
                        title = "屏幕内容感知",
                        subtitle = "仅在主动调用识屏或盯梢时理解当前屏幕内容",
                        checked = perms.allowScreenAwareness,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(allowScreenAwareness = v) } },
                        palette = palette,
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                    GroupedPermissionToggleRow(
                        title = "外部敏感操作需人工审批",
                        subtitle = "默认开启 · 触发外部写入或关键动作前必须经你确认",
                        checked = perms.requireApprovalForExternalActions,
                        onCheckedChange = { v -> store.updatePermissions { it.copy(requireApprovalForExternalActions = v) } },
                        palette = palette,
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupedPermissionToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    palette: OrbitPalette,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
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
            )
            Text(
                text = subtitle,
                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = palette.ink2,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
