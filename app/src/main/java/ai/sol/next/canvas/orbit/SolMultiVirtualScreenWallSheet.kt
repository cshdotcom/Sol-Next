/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.canvas.SolCyanTouchFeedbackCanvas
import ai.sol.next.canvas.SolMultiTouchFeedbackState
import ai.sol.next.canvas.runUniversalLiveMultiTouch
import ai.sol.next.core.graph.SolMultiTaskSplitter
import ai.sol.next.ui.theme.SolType
import ai.sol.next.ui.theme.keepsKeyboard
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Editorial Spatial Multi-Virtual-Screen Parallel Workbench (up to 4 simultaneous Android Virtual Displays).
 * Supports 2x2 simultaneous live preview, full-screen interactive Focus Mode with direct touch/swipe
 * human takeover, per-slot instruction dispatch, and 1-tap parallel batch launch.
 */
@Composable
internal fun SolMultiVirtualScreenWallSheet(
    app: SolNextApp,
    palette: OrbitPalette,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
    onOpenConnectionSetup: (() -> Unit)? = null,
) {
    val ed = rememberOrbitEditorialPalette(palette.isDark)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val poolState by app.vscreenPool.snapshot.collectAsState()
    val crossScreenSummary by app.vscreenPool.crossScreenSummary.collectAsState()
    val helperConnected by app.bgHelper.connected.collectAsState()
    var focusedSlotId by remember { mutableStateOf<String?>(poolState.focusedSlotId) }
    var selectedTargetSlotId by remember { mutableStateOf<String?>(null) }
    var scheduleMode by remember { mutableStateOf(SolMultiVirtualScreenPool.ScheduleMode.PARALLEL) }
    var wallLayoutMode by remember { mutableStateOf("grid") } // "grid" | "dual" | "stage"
    var batchInput by remember { mutableStateOf("") }
    var focusInput by remember { mutableStateOf("") }
    var focusInputFocusToken by remember { mutableStateOf(0) }
    var batchInputFocusToken by remember { mutableStateOf(0) }
    var showSlotDetails by remember { mutableStateOf(false) }
    var immersiveGameMode by remember { mutableStateOf(false) }
    var showLandscapeCommandBar by remember { mutableStateOf(false) }

    // Sync per-slot independent draft input buffer when switching between the 4 virtual screens!
    LaunchedEffect(focusedSlotId) {
        val fid = focusedSlotId
        focusInput = if (fid != null) app.vscreenPool.slotDraftText(fid) else ""
    }

    val openConnectionSetup: () -> Unit = remember(onOpenConnectionSetup, context) {
        {
            if (onOpenConnectionSetup != null) {
                onOpenConnectionSetup()
            } else if (app.wirelessAdb.state.value.paired) {
                onToast("正在连接已配对的无线调试虚拟屏助手…")
                scope.launch {
                    val ok = app.wirelessAdb.connectAndLaunchHelper(silent = false)
                    if (!ok) {
                        app.wirelessAdb.startAutoPairingAndOpenSettings(context)
                    }
                }
            } else {
                onToast("正在打开无线调试配对设置，开启后自动连接独立虚拟屏")
                app.wirelessAdb.startAutoPairingAndOpenSettings(context)
            }
        }
    }

    LaunchedEffect(poolState.focusedSlotId) {
        val reqFocus = poolState.focusedSlotId
        if (reqFocus != null && poolState.slots.any { it.id == reqFocus }) {
            focusedSlotId = reqFocus
        }
    }

    // Clear focus or selected target if slot was closed
    LaunchedEffect(poolState.slots) {
        if (focusedSlotId != null && poolState.slots.none { it.id == focusedSlotId }) {
            focusedSlotId = null
            app.vscreenPool.focusSlot(null)
        }
        if (selectedTargetSlotId != null && poolState.slots.none { it.id == selectedTargetSlotId }) {
            selectedTargetSlotId = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            app.vscreenPool.focusSlot(null)
        }
    }

    BackHandler(enabled = true) {
        if (focusedSlotId != null) {
            focusedSlotId = null
            app.vscreenPool.focusSlot(null)
        } else {
            app.vscreenPool.focusSlot(null)
            app.vscreenPool.setWallVisible(false)
            onDismiss()
        }
    }

    val canvasBg = if (palette.isDark) Color(0xFF090A0D) else Color(0xFFFFFFFF)
    val cardBg = if (palette.isDark) Color(0xFF12151B) else Color(0xFFF9FAFC)
    val hairline = if (palette.isDark) Color(0x18FFFFFF) else Color(0x14181A1F)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg),
    ) {
        val hostLandscape = maxWidth > maxHeight
        val focusedSlot = poolState.slots.firstOrNull { it.id == focusedSlotId }

        // Subtle editorial top sky halo
        if (!palette.isDark) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (hostLandscape) 120.dp else 220.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(ed.topSkyWashStart, ed.topSkyWashMid, Color.Transparent),
                        ),
                    ),
            )
        }

        val safeContainerMod = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .navigationBarsPadding()
            .imePadding()

        if (focusedSlot != null && hostLandscape) {
            // ── LANDSCAPE GAMING FOCUS MODE (>=84% viewport height + compact 62dp right action rail!) ──
            Row(
                modifier = safeContainerMod.padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    // Slim 36dp landscape top strip (back + slot pills + ⊞ 矩阵)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            onClick = {
                                focusedSlotId = null
                                app.vscreenPool.focusSlot(null)
                            },
                            shape = CircleShape,
                            color = ed.segmentTrack,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 15.dp)
                            }
                        }
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            poolState.slots.forEach { sl ->
                                val selected = sl.id == focusedSlot.id
                                Surface(
                                    onClick = {
                                        focusedSlotId = sl.id
                                        app.vscreenPool.focusSlot(sl.id)
                                    },
                                    shape = CircleShape,
                                    color = if (selected) ed.obsidianBg else ed.segmentTrack,
                                    border = BorderStroke(0.5.dp, if (selected) Color.Transparent else hairline),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(slotStatusColor(sl, palette.isDark)),
                                        )
                                        Text(
                                            text = if (sl.displayId > 0) "${sl.title}·${sl.displayId}" else sl.title,
                                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                            color = if (selected) ed.obsidianFg else palette.ink,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                        Surface(
                            onClick = {
                                focusedSlotId = null
                                app.vscreenPool.focusSlot(null)
                            },
                            shape = CircleShape,
                            color = ed.segmentTrack,
                            border = BorderStroke(0.5.dp, hairline),
                        ) {
                            Text(
                                text = "⊞ 矩阵",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }

                    // Maximized 5-finger 120Hz Interactive Canvas
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        LiveSlotTouchCanvas(
                            app = app,
                            slot = focusedSlot,
                            helperConnected = helperConnected,
                            cardBg = cardBg,
                            hairline = hairline,
                            palette = palette,
                            onOpenConnectionSetup = openConnectionSetup,
                            onHandbackToSol = {
                                val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, false)
                                onToast(msg)
                            },
                            onMoveToMain = {
                                val targetId = focusedSlot.id
                                scope.launch(Dispatchers.IO) {
                                    val ok = app.vscreenPool.controlSlot(targetId, "to_main")
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) "已将该虚拟屏应用移至主屏" else "当前虚拟屏暂无可移出的应用")
                                    }
                                }
                            },
                            onVirtualInputFieldFocused = {
                                showLandscapeCommandBar = true
                                focusInputFocusToken++
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp))
                                .border(
                                    width = if (focusedSlot.humanTakeover) 1.5.dp else 0.8.dp,
                                    color = if (focusedSlot.humanTakeover) Color(0xFFF59E0B) else hairline,
                                    shape = RoundedCornerShape(10.dp),
                                ),
                        )

                        // Optional floating command bar toggled from right rail
                        if (showLandscapeCommandBar) {
                            val submitLandscapeInput: () -> Unit = {
                                val txt = focusInput.trim()
                                if (txt.isNotEmpty()) {
                                    if (focusedSlot.humanTakeover) {
                                        app.vscreenPool.typeInSlot(focusedSlot.id, txt)
                                        focusInput = ""
                                        onToast("已输入到 ${focusedSlot.title}")
                                    } else {
                                        app.vscreenPool.dispatchToSlot(focusedSlot.id, txt)
                                        focusInput = ""
                                        onToast("已派发给 ${focusedSlot.title}")
                                    }
                                    showLandscapeCommandBar = false
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth(0.92f)
                                    .padding(bottom = 8.dp)
                                    .keepsKeyboard()
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(if (palette.isDark) Color(0xEB14171E) else Color(0xF0F3F5F8))
                                    .border(0.8.dp, hairline, RoundedCornerShape(18.dp))
                                    .clickable { focusInputFocusToken++ }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SolNativeImeEditText(
                                    app = app,
                                    value = focusInput,
                                    onValueChange = {
                                        focusInput = it
                                        app.vscreenPool.setSlotDraftText(focusedSlot.id, it)
                                    },
                                    placeholder = if (focusedSlot.humanTakeover) "⌨️ 输入文字到 ${focusedSlot.title}（独立输入，互不干扰）…" else "给 ${focusedSlot.title} 派发指令…",
                                    textColor = palette.ink,
                                    hintColor = palette.ink3,
                                    textSizeSp = 13f,
                                    singleLine = true,
                                    imeAction = EditorInfo.IME_ACTION_SEND,
                                    focusRequestToken = focusInputFocusToken,
                                    onSubmit = submitLandscapeInput,
                                    modifier = Modifier.weight(1f),
                                )
                                Surface(
                                    onClick = submitLandscapeInput,
                                    enabled = focusInput.isNotBlank(),
                                    shape = CircleShape,
                                    color = if (focusInput.isNotBlank()) ed.obsidianBg else ed.segmentTrack,
                                ) {
                                    Text(
                                        text = if (focusedSlot.humanTakeover) "输入" else "执行",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (focusInput.isNotBlank()) ed.obsidianFg else palette.ink3,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Compact 60dp Right Vertical Action Rail (ergonomic thumb reach in landscape!)
                Column(
                    modifier = Modifier
                        .width(60.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EditorialRailAction(
                        label = if (focusedSlot.humanTakeover) "交回" else "接管",
                        bg = if (focusedSlot.humanTakeover) ed.obsidianBg else if (palette.isDark) Color(0x2EF59E0B) else Color(0x1FF59E0B),
                        fg = if (focusedSlot.humanTakeover) ed.obsidianFg else if (palette.isDark) Color(0xFFFCD34D) else Color(0xFFB45309),
                        onClick = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, !focusedSlot.humanTakeover)
                            onToast(msg)
                        },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialRailAction(
                            label = if (focusedSlot.muted) "有声" else "静音",
                            bg = if (focusedSlot.muted) palette.blueContainer else ed.segmentTrack,
                            fg = if (focusedSlot.muted) palette.onBlueContainer else palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                scope.launch(Dispatchers.IO) {
                                    val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId)
                                    withContext(Dispatchers.Main) { onToast(msg) }
                                }
                            },
                        )
                    }
                    EditorialRailAction(
                        label = "返回",
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "back") },
                    )
                    EditorialRailAction(
                        label = "桌面",
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "home") },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialRailAction(
                            label = "主屏",
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                scope.launch(Dispatchers.IO) {
                                    val ok = app.vscreenPool.controlSlot(targetId, "to_main")
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) "已将该虚拟屏应用移至主屏" else "当前虚拟屏暂无可移出的应用")
                                    }
                                }
                            },
                        )
                    }
                    EditorialRailAction(
                        label = if (showLandscapeCommandBar) "收起" else "指令",
                        bg = if (showLandscapeCommandBar) palette.blueContainer else ed.segmentTrack,
                        fg = if (showLandscapeCommandBar) palette.onBlueContainer else palette.ink,
                        onClick = { showLandscapeCommandBar = !showLandscapeCommandBar },
                    )
                    EditorialRailAction(
                        label = "关闭",
                        bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                        fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                        onClick = {
                            val targetId = focusedSlot.id
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            scope.launch(Dispatchers.IO) { app.vscreenPool.closeSlot(targetId) }
                        },
                    )
                }
            }
        } else {
        Column(modifier = safeContainerMod) {
            // ── Editorial Top Bar ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = {
                        if (focusedSlotId != null) {
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                        } else {
                            app.vscreenPool.focusSlot(null)
                            app.vscreenPool.setWallVisible(false)
                            onDismiss()
                        }
                    },
                    shape = CircleShape,
                    color = ed.segmentTrack,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 18.dp)
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (focusedSlotId != null) "虚拟屏精控" else "多虚拟屏矩阵",
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                            maxLines = 1,
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (poolState.activeCount > 0) {
                                if (palette.isDark) Color(0x2E10B981) else Color(0x1F10B981)
                            } else {
                                ed.segmentTrack
                            },
                        ) {
                            Text(
                                text = "${poolState.slots.size} / ${SolMultiVirtualScreenPool.MAX_SLOTS} 屏",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                color = if (poolState.activeCount > 0) {
                                    if (palette.isDark) Color(0xFF34D399) else Color(0xFF047857)
                                } else {
                                    palette.ink3
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Text(
                        text = if (helperConnected) {
                            "真实 Android 独立虚拟屏已连接 · 最多 4 屏同步并行"
                        } else {
                            "并行虚拟工作屏就绪 · 连接无线调试可启用真机独立屏"
                        },
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (!helperConnected) {
                    Surface(
                        onClick = openConnectionSetup,
                        shape = CircleShape,
                        color = palette.blueContainer,
                    ) {
                        Text(
                            text = "连接虚拟屏",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                if (focusedSlotId != null && poolState.slots.size >= 1) {
                    Surface(
                        onClick = { immersiveGameMode = !immersiveGameMode },
                        shape = CircleShape,
                        color = if (immersiveGameMode) palette.blueContainer else ed.segmentTrack,
                        border = BorderStroke(0.6.dp, if (immersiveGameMode) Color.Transparent else hairline),
                    ) {
                        Text(
                            text = if (immersiveGameMode) "退出沉浸" else "沉浸",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = if (immersiveGameMode) palette.onBlueContainer else palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                    Surface(
                        onClick = {
                            immersiveGameMode = false
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                        },
                        shape = CircleShape,
                        color = ed.segmentTrack,
                        border = BorderStroke(0.6.dp, hairline),
                    ) {
                        Text(
                            text = "⊞ 矩阵",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                if (poolState.slots.size < SolMultiVirtualScreenPool.MAX_SLOTS) {
                    Surface(
                        onClick = {
                            val shouldAutoFocus = focusedSlotId != null || poolState.slots.isEmpty()
                            scope.launch(Dispatchers.IO) {
                                val slot = app.vscreenPool.createStandbySlot()
                                withContext(Dispatchers.Main) {
                                    if (slot != null) {
                                        if (shouldAutoFocus) {
                                            focusedSlotId = slot.id
                                            app.vscreenPool.focusSlot(slot.id)
                                        }
                                        onToast("✓ 已新建 ${slot.title}")
                                    } else {
                                        onToast("最多同时运行 ${SolMultiVirtualScreenPool.MAX_SLOTS} 个虚拟屏")
                                    }
                                }
                            }
                        },
                        shape = CircleShape,
                        color = ed.obsidianBg,
                    ) {
                        Text(
                            text = "+ 新建屏",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }

                if (poolState.slots.isNotEmpty() && focusedSlotId == null) {
                    Surface(
                        onClick = {
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            scope.launch(Dispatchers.IO) {
                                app.vscreenPool.closeAll()
                                withContext(Dispatchers.Main) {
                                    onToast("已关闭全部虚拟屏")
                                }
                            }
                        },
                        shape = CircleShape,
                        color = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                    ) {
                        Text(
                            text = "全关",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = hairline)

            if (focusedSlot != null) {
                // ── PORTRAIT FULL-SCREEN INTERACTIVE FOCUS VIEW (with 1-tap Immersive Game Mode!) ──
                if (!immersiveGameMode) {
                    // Horizontal Live Stage Switcher Strip (with mini real-time previews of all sibling screens!)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        poolState.slots.forEach { sl ->
                            val selected = sl.id == focusedSlot.id
                            val showMiniThumb = wallLayoutMode == "stage" && !selected && sl.backendMode == "shell_vd"
                            Surface(
                                onClick = {
                                    focusedSlotId = sl.id
                                    app.vscreenPool.focusSlot(sl.id)
                                },
                                shape = if (showMiniThumb) RoundedCornerShape(14.dp) else CircleShape,
                                color = if (selected) ed.obsidianBg else ed.segmentTrack,
                                border = BorderStroke(0.6.dp, if (selected) Color.Transparent else hairline),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = if (showMiniThumb) 8.dp else 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (showMiniThumb) {
                                        Box(
                                            modifier = Modifier
                                                .size(width = 22.dp, height = 34.dp)
                                                .clip(RoundedCornerShape(5.dp))
                                                .background(Color(0xFF0A0C10)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            SlotLiveBitmapLeaf(
                                                app = app,
                                                slot = sl,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(slotStatusColor(sl, palette.isDark)),
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = if (sl.displayId > 0) "${sl.title} · ${sl.displayId}号屏" else sl.title,
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                            color = if (selected) ed.obsidianFg else palette.ink,
                                            maxLines = 1,
                                        )
                                        if (showMiniThumb) {
                                            Text(
                                                text = sl.lastStep.take(12),
                                                style = SolType.Micro.copy(fontSize = 9.5.sp),
                                                color = palette.ink3,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Interactive Live Touch Display (60 FPS ImageReader + 5-Finger 120Hz Touch + 10.dp gaming corners)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (immersiveGameMode) 6.dp else 14.dp,
                            vertical = if (immersiveGameMode) 4.dp else 4.dp,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveSlotTouchCanvas(
                        app = app,
                        slot = focusedSlot,
                        helperConnected = helperConnected,
                        cardBg = cardBg,
                        hairline = hairline,
                        palette = palette,
                        onOpenConnectionSetup = openConnectionSetup,
                        onHandbackToSol = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, false)
                            onToast(msg)
                        },
                        onMoveToMain = {
                            val targetId = focusedSlot.id
                            scope.launch(Dispatchers.IO) {
                                val ok = app.vscreenPool.controlSlot(targetId, "to_main")
                                withContext(Dispatchers.Main) {
                                    onToast(if (ok) "已将该虚拟屏应用移至主屏" else "当前虚拟屏暂无可移出的应用")
                                }
                            }
                        },
                        onVirtualInputFieldFocused = {
                            focusInputFocusToken++
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                width = if (focusedSlot.humanTakeover) 1.5.dp else 1.dp,
                                color = if (focusedSlot.humanTakeover) Color(0xFFF59E0B) else hairline,
                                shape = RoundedCornerShape(10.dp),
                            ),
                    )
                }

                if (!immersiveGameMode) {
                    // Status & Live Step Strip (+ expandable Result / Logs Drawer)
                    val focusedLogs = remember(focusedSlot.id, focusedSlot.logVersion) {
                        app.vscreenPool.slotLogs(focusedSlot.id)
                    }
                    val hasSlotDetails = focusedSlot.resultSummary.isNotBlank() || focusedLogs.isNotEmpty()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(slotStatusColor(focusedSlot, palette.isDark)),
                        )
                        Text(
                            text = "${slotStatusLabel(focusedSlot)} · ${focusedSlot.lastStep}",
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (hasSlotDetails) {
                            Surface(
                                onClick = { showSlotDetails = !showSlotDetails },
                                shape = CircleShape,
                                color = ed.segmentTrack,
                            ) {
                                Text(
                                    text = if (showSlotDetails) "收起日志" else "结果/日志",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                    if (showSlotDetails && hasSlotDetails) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = cardBg,
                            border = BorderStroke(0.6.dp, hairline),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 2.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 132.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (focusedSlot.resultSummary.isNotBlank()) {
                                    Text(
                                        text = focusedSlot.resultSummary,
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink,
                                    )
                                }
                                if (focusedLogs.isNotEmpty()) {
                                    focusedLogs.takeLast(6).forEach { logLine ->
                                        Text(
                                            text = "• $logLine",
                                            style = SolType.Micro.copy(fontSize = 11.sp),
                                            color = palette.ink3,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom Interactive Control Dock (always available including 1-tap Mute toggle!)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EditorialChipAction(
                        label = if (focusedSlot.humanTakeover) "交回 Sol" else "人工接管",
                        bg = if (focusedSlot.humanTakeover) ed.obsidianBg else if (palette.isDark) Color(0x2EF59E0B) else Color(0x1FF59E0B),
                        fg = if (focusedSlot.humanTakeover) ed.obsidianFg else if (palette.isDark) Color(0xFFFCD34D) else Color(0xFFB45309),
                        onClick = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, !focusedSlot.humanTakeover)
                            onToast(msg)
                        },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialChipAction(
                            label = if (focusedSlot.muted) "已静音" else "静音",
                            bg = if (focusedSlot.muted) palette.blueContainer else ed.segmentTrack,
                            fg = if (focusedSlot.muted) palette.onBlueContainer else palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                scope.launch(Dispatchers.IO) {
                                    val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId)
                                    withContext(Dispatchers.Main) { onToast(msg) }
                                }
                            },
                        )
                    }
                    if (focusedSlot.status == "running") {
                        EditorialChipAction(
                            label = "停止任务",
                            bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x1AEF4444),
                            fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                            onClick = {
                                val (_, msg) = app.vscreenPool.stopSlotTask(focusedSlot.id)
                                onToast(msg)
                            },
                        )
                    }
                    EditorialChipAction(
                        label = "返回",
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "back") },
                    )
                    EditorialChipAction(
                        label = "桌面",
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "home") },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialChipAction(
                            label = "移至主屏",
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                scope.launch(Dispatchers.IO) {
                                    val ok = app.vscreenPool.controlSlot(targetId, "to_main")
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) "已将该虚拟屏应用移至主屏" else "当前虚拟屏暂无可移出的应用")
                                    }
                                }
                            },
                        )
                    }
                    EditorialChipAction(
                        label = "关闭此屏",
                        bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                        fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                        onClick = {
                            val targetId = focusedSlot.id
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            scope.launch(Dispatchers.IO) {
                                app.vscreenPool.closeSlot(targetId)
                            }
                        },
                    )
                }

                if (!immersiveGameMode) {
                    // 1-Tap App Launcher Strip: directly tell this Virtual Screen which App to open!
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "打开App",
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink3,
                            modifier = Modifier.padding(end = 2.dp),
                        )
                        listOf("抖音", "微信", "小红书", "淘宝", "京东", "美团", "B站", "高德地图", "Chrome", "设置").forEach { appName ->
                            Surface(
                                onClick = {
                                    val targetId = focusedSlot.id
                                    scope.launch(Dispatchers.IO) {
                                        val (_, msg) = app.vscreenPool.launchAppOnSlot(targetId, appName)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                                shape = CircleShape,
                                color = ed.pastelSky,
                                border = BorderStroke(0.5.dp, hairline),
                            ) {
                                Text(
                                    text = appName,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = ed.pastelSkyInk,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }

                    // Per-slot Independent Native Input Bar (Doubao / iFlytek optimized, isolated from Display 0 & sibling screens!)
                    val submitFocusInput: () -> Unit = {
                        val txt = focusInput.trim()
                        if (txt.isNotEmpty()) {
                            if (focusedSlot.humanTakeover) {
                                app.vscreenPool.typeInSlot(focusedSlot.id, txt)
                                focusInput = ""
                                app.vscreenPool.setSlotDraftText(focusedSlot.id, "")
                                onToast("⌨️ 已独立输入到 ${focusedSlot.title}")
                            } else {
                                app.vscreenPool.dispatchToSlot(focusedSlot.id, txt)
                                focusInput = ""
                                app.vscreenPool.setSlotDraftText(focusedSlot.id, "")
                                onToast("⚡ 已派发给 ${focusedSlot.title}")
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .keepsKeyboard()
                            .clip(RoundedCornerShape(22.dp))
                            .background(if (palette.isDark) Color(0xFF14171E) else Color(0xFFF3F5F8))
                            .border(
                                width = if (focusedSlot.humanTakeover) 1.dp else 0.7.dp,
                                color = if (focusedSlot.humanTakeover) Color(0x99F59E0B) else hairline,
                                shape = RoundedCornerShape(22.dp),
                            )
                            .clickable { focusInputFocusToken++ }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolNativeImeEditText(
                            app = app,
                            value = focusInput,
                            onValueChange = {
                                focusInput = it
                                app.vscreenPool.setSlotDraftText(focusedSlot.id, it)
                            },
                            placeholder = if (focusedSlot.humanTakeover) "⌨️ 独立输入到 ${focusedSlot.title}（豆包/讯飞语音直输，互不干扰）…" else "给 ${focusedSlot.title} 派发新指令…",
                            textColor = palette.ink,
                            hintColor = palette.ink3,
                            textSizeSp = 14f,
                            singleLine = true,
                            imeAction = EditorInfo.IME_ACTION_SEND,
                            focusRequestToken = focusInputFocusToken,
                            onSubmit = submitFocusInput,
                            modifier = Modifier.weight(1f),
                        )
                        if (focusedSlot.humanTakeover && focusInput.isNotBlank()) {
                            Surface(
                                onClick = {
                                    val txt = focusInput.trim()
                                    if (txt.isNotEmpty()) {
                                        app.vscreenPool.typeInSlot(focusedSlot.id, txt)
                                        focusInput = ""
                                        app.vscreenPool.setSlotDraftText(focusedSlot.id, "")
                                        onToast("⌨️ 已独立输入到 ${focusedSlot.title}")
                                    }
                                },
                                shape = CircleShape,
                                color = ed.segmentTrack,
                            ) {
                                Text(
                                    text = "输入",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        val canExecuteFocus = focusInput.isNotBlank()
                        Surface(
                            onClick = {
                                val txt = focusInput.trim()
                                if (txt.isNotEmpty()) {
                                    app.vscreenPool.dispatchToSlot(focusedSlot.id, txt)
                                    focusInput = ""
                                    app.vscreenPool.setSlotDraftText(focusedSlot.id, "")
                                    onToast("⚡ 已派发给 ${focusedSlot.title}")
                                }
                            },
                            enabled = canExecuteFocus,
                            shape = CircleShape,
                            color = if (canExecuteFocus) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(
                                text = "执行",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = if (canExecuteFocus) ed.obsidianFg else palette.ink3,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            } else {
                // ── 2×2 SIMULTANEOUS MULTI-VIRTUAL-SCREEN WALL ──
                if (poolState.slots.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = ed.pastelSky,
                            modifier = Modifier.size(64.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, ed.pastelSkyInk, 28.dp)
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "同时运行最多 4 个独立虚拟屏",
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "并行比价、多 App 同开、实时同屏预览与 1 键单屏接管，互不干扰主屏。",
                            style = SolType.Body.copy(fontSize = 13.5.sp),
                            color = palette.ink3,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(18.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        val tasks = app.vscreenPool.recommendedDualParallelTasks()
                                        app.vscreenPool.launchParallelTasks(tasks)
                                        withContext(Dispatchers.Main) {
                                            onToast("已启动双屏并行：${tasks.joinToString(" / ")}")
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = ed.obsidianBg,
                            ) {
                                Text(
                                    text = "⚡ 一键双屏并行",
                                    style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    color = ed.obsidianFg,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                                )
                            }
                            Surface(
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        val created = app.vscreenPool.createStandbySlot("独立虚拟屏 #1")
                                        withContext(Dispatchers.Main) {
                                            if (created != null) {
                                                focusedSlotId = created.id
                                                app.vscreenPool.focusSlot(created.id)
                                                onToast("✓ 已新建并进入 ${created.title}")
                                            } else {
                                                onToast("最多同时运行 ${SolMultiVirtualScreenPool.MAX_SLOTS} 个虚拟屏")
                                            }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = ed.segmentTrack,
                                border = BorderStroke(0.6.dp, hairline),
                            ) {
                                Text(
                                    text = "+ 新建空白屏",
                                    style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        ) {
                            listOf(
                                "compare_4" to "🛒 四屏比价",
                                "game_daily_4" to "🎮 游戏+日常多开",
                                "travel_4" to "✈️ 出行全套",
                                "blank_4" to "📱 4屏空白台",
                            ).forEach { (presetId, presetLabel) ->
                                Surface(
                                    onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            val (label, presetTasks) = app.vscreenPool.recommendedQuadPresetTasks(presetId)
                                            val launched = app.vscreenPool.launchParallelTasks(presetTasks)
                                            withContext(Dispatchers.Main) {
                                                if (launched.isNotEmpty()) {
                                                    onToast("✓ 已启动 $label（${launched.size} 屏满血并行）")
                                                } else {
                                                    onToast("当前 ${SolMultiVirtualScreenPool.MAX_SLOTS} 屏已满，请先关闭已完成虚拟屏")
                                                }
                                            }
                                        }
                                    },
                                    shape = CircleShape,
                                    color = palette.blueContainer.copy(alpha = 0.72f),
                                    border = BorderStroke(0.6.dp, hairline),
                                ) {
                                    Text(
                                        text = presetLabel,
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                        color = palette.onBlueContainer,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // ── PLAYFUL MULTI-SCREEN LAYOUT & GLOBAL GROUP-CONTROL STRIP ──
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            "grid" to "⊞ 矩阵",
                            "dual" to "⚖️ 双屏对照",
                            "stage" to "🖥 主副画廊",
                        ).forEach { (modeId, modeLabel) ->
                            val active = wallLayoutMode == modeId
                            Surface(
                                onClick = {
                                    wallLayoutMode = modeId
                                    if (modeId == "stage" && poolState.slots.isNotEmpty()) {
                                        val firstId = poolState.slots.first().id
                                        focusedSlotId = firstId
                                        app.vscreenPool.focusSlot(firstId)
                                    }
                                },
                                shape = CircleShape,
                                color = if (active) ed.obsidianBg else ed.segmentTrack,
                                border = BorderStroke(0.5.dp, if (active) Color.Transparent else hairline),
                            ) {
                                Text(
                                    text = modeLabel,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = if (active) ed.obsidianFg else palette.ink,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        val allTakenOver = poolState.slots.isNotEmpty() && poolState.slots.all { it.humanTakeover }
                        EditorialChipAction(
                            label = if (allTakenOver) "🤖 全部交回" else "✋ 全部接管",
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val (_, msg) = app.vscreenPool.setAllHumanTakeover(!allTakenOver)
                                onToast(msg)
                            },
                        )
                        val anyUnmuted = poolState.slots.any { it.backendMode == "shell_vd" && !it.muted }
                        if (poolState.slots.any { it.backendMode == "shell_vd" }) {
                            EditorialChipAction(
                                label = if (anyUnmuted) "🔇 全静音" else "🔊 全有声",
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        val (_, msg) = app.vscreenPool.toggleMuteAllSlots()
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                            )
                        }
                        EditorialChipAction(
                            label = "📋 汇总对比",
                            bg = palette.blueContainer.copy(alpha = 0.78f),
                            fg = palette.onBlueContainer,
                            onClick = {
                                val summary = app.vscreenPool.synthesizeAllSlotsSummary()
                                if (summary.isBlank()) onToast("暂无可汇总的虚拟屏结果")
                            },
                        )
                    }

                    // Collapsible Cross-Screen Summary / Compare Race Result Card
                    if (crossScreenSummary.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, palette.blue.copy(alpha = 0.35f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 156.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "跨屏汇总结论",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.blue,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "收起",
                                        style = SolType.Micro.copy(fontSize = 11.sp),
                                        color = palette.ink3,
                                        modifier = Modifier.clickable { app.vscreenPool.clearCrossScreenSummary() },
                                    )
                                }
                                Text(
                                    text = crossScreenSummary,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink,
                                )
                            }
                        }
                    }

                    val gridColumns = when {
                        poolState.slots.size == 1 -> 1
                        wallLayoutMode == "dual" -> 2
                        hostLandscape && poolState.slots.size >= 3 -> minOf(poolState.slots.size, 4)
                        else -> 2
                    }
                    val visibleSlots = if (wallLayoutMode == "dual") poolState.slots.take(2) else poolState.slots
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(gridColumns),
                        contentPadding = PaddingValues(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        items(visibleSlots, key = { it.id }) { slot ->
                            VirtualScreenGridCard(
                                app = app,
                                slot = slot,
                                helperConnected = helperConnected,
                                palette = palette,
                                ed = ed,
                                cardBg = cardBg,
                                hairline = hairline,
                                onFocus = {
                                    focusedSlotId = slot.id
                                    app.vscreenPool.focusSlot(slot.id)
                                },
                                onOpenConnectionSetup = openConnectionSetup,
                                onToggleTakeover = {
                                    if (slot.backendMode != "shell_vd" && !helperConnected) {
                                        openConnectionSetup()
                                    } else {
                                        val (_, msg) = app.vscreenPool.setHumanTakeover(slot.id, !slot.humanTakeover)
                                        onToast(msg)
                                    }
                                },
                                onToggleMute = {
                                    val targetId = slot.id
                                    scope.launch(Dispatchers.IO) {
                                        val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                                onPinFirst = {
                                    app.vscreenPool.promoteSlotToFirst(slot.id)
                                    onToast("✓ 已置顶 ${slot.title}")
                                },
                                onBack = { app.vscreenPool.controlSlot(slot.id, "back") },
                                onClose = {
                                    val targetId = slot.id
                                    app.vscreenPool.closeSlot(targetId)
                                },
                            )
                        }
                    }
                }

                // Scheduling Mode + Target Screen Quick Selector Strip (4 Ways to Orchestrate All 4 Screens!)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SolMultiVirtualScreenPool.ScheduleMode.entries.forEach { mode ->
                        val active = selectedTargetSlotId == null && scheduleMode == mode
                        Surface(
                            onClick = {
                                selectedTargetSlotId = null
                                scheduleMode = mode
                            },
                            shape = CircleShape,
                            color = if (active) ed.obsidianBg else ed.segmentTrack,
                            border = BorderStroke(0.5.dp, if (active) Color.Transparent else hairline),
                        ) {
                            Text(
                                text = mode.badgeZh,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = if (active) ed.obsidianFg else palette.ink2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                    poolState.slots.forEachIndexed { idx, sl ->
                        val picked = selectedTargetSlotId == sl.id
                        Surface(
                            onClick = { selectedTargetSlotId = if (picked) null else sl.id },
                            shape = CircleShape,
                            color = if (picked) palette.blue else ed.segmentTrack,
                            border = BorderStroke(0.5.dp, if (picked) Color.Transparent else hairline),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (picked) palette.onBlue else slotStatusColor(sl, palette.isDark)),
                                )
                                Text(
                                    text = "${idx + 1}号屏",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = if (picked) palette.onBlue else palette.ink,
                                )
                            }
                        }
                    }
                }

                // Bottom Multi-Mode Orchestrator Bar (Native Doubao/iFlytek EditText!)
                val selectedTargetSlot = poolState.slots.firstOrNull { it.id == selectedTargetSlotId }
                val submitBatchInput: () -> Unit = {
                    val raw = batchInput.trim()
                    if (raw.isEmpty()) {
                        onToast("请输入指令：支持自然语言多任务并行、同播、接力或赛马比价")
                    } else if (selectedTargetSlot != null) {
                        app.vscreenPool.dispatchToSlot(selectedTargetSlot.id, raw)
                        batchInput = ""
                        onToast("✓ 已派发到 ${selectedTargetSlot.title}")
                    } else {
                        val directed = app.vscreenPool.parseDirectedSlotRequest(raw)
                        if (directed != null) {
                            batchInput = ""
                            scope.launch(Dispatchers.IO) {
                                val (_, msg) = app.vscreenPool.executeDirectedSlotRequest(directed)
                                withContext(Dispatchers.Main) { onToast(msg) }
                            }
                        } else {
                            batchInput = ""
                            when (scheduleMode) {
                                SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> {
                                    val (_, msg) = app.vscreenPool.broadcastToAllSlots(raw)
                                    onToast(msg)
                                }
                                SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> {
                                    scope.launch(Dispatchers.IO) {
                                        val (_, msg) = app.vscreenPool.launchCompareRace(raw)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                }
                                SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> {
                                    val steps = raw.split(Regex("""(?:->|→|然后|接着|再|；|;|\n)+"""))
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                    scope.launch(Dispatchers.IO) {
                                        val launched = app.vscreenPool.launchPipelineTasks(steps)
                                        withContext(Dispatchers.Main) {
                                            if (launched.isEmpty()) {
                                                batchInput = raw
                                                onToast("当前 4 屏已满，请先关闭闲置屏后再启动接力流水线")
                                            } else {
                                                onToast("🔗 已启动 ${launched.size} 屏接力流水线")
                                            }
                                        }
                                    }
                                }
                                SolMultiVirtualScreenPool.ScheduleMode.PARALLEL -> {
                                    val smartParts = SolMultiTaskSplitter.splitParallelTasks(raw)
                                    val parts = if (smartParts.size >= 2) {
                                        smartParts
                                    } else {
                                        raw.split(Regex("[;；\n]+"))
                                            .map { it.trim() }
                                            .filter { it.isNotEmpty() }
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        val launched = app.vscreenPool.launchParallelTasks(parts)
                                        withContext(Dispatchers.Main) {
                                            if (launched.isEmpty()) {
                                                batchInput = raw
                                                onToast("当前 4 屏已满，请先选中指定屏派发或关闭已完成虚拟屏")
                                            } else {
                                                onToast("⚡ 已启动 ${launched.size} 块满血并行虚拟屏")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .keepsKeyboard()
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (palette.isDark) Color(0xFF14171E) else Color(0xFFF3F5F8))
                        .border(0.7.dp, hairline, RoundedCornerShape(22.dp))
                        .clickable { batchInputFocusToken++ }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolNativeImeEditText(
                        app = app,
                        value = batchInput,
                        onValueChange = { batchInput = it },
                        placeholder = when {
                            selectedTargetSlot != null -> "直接给「${selectedTargetSlot.title}」下达指令…"
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> "📢 输入指令，同步广播给全部已开启虚拟屏…"
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> "🔗 输入接力步骤（用 → 或 然后 分隔，结果自动传给下一屏）…"
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> "🏆 输入关键词（如 RTX 5090），多屏赛马比价并自动汇总…"
                            else -> "⚡ 说一句话自动拆屏并行（如：同时在淘宝和京东搜耳机）…"
                        },
                        textColor = palette.ink,
                        hintColor = palette.ink3,
                        textSizeSp = 13.5f,
                        singleLine = true,
                        imeAction = EditorInfo.IME_ACTION_SEND,
                        focusRequestToken = batchInputFocusToken,
                        onSubmit = submitBatchInput,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = submitBatchInput,
                        shape = CircleShape,
                        color = ed.obsidianBg,
                    ) {
                        Text(
                            text = when {
                                selectedTargetSlot != null -> "派发"
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> "同播"
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> "接力"
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> "赛马"
                                else -> "并发"
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun SlotLiveBitmapLeaf(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    modifier: Modifier = Modifier,
) {
    val emptyLiveFlow = remember { kotlinx.coroutines.flow.MutableStateFlow<android.graphics.Bitmap?>(null) }
    val liveFramesFlow = remember(slot.id, slot.displayId, slot.backendMode) {
        app.vscreenPool.slotLiveFramesFlow(slot.id) ?: emptyLiveFlow
    }
    val rawLiveBmp by liveFramesFlow.collectAsState()
    val liveImageBmp = remember(rawLiveBmp) {
        rawLiveBmp
            ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            ?.let { runCatching { it.asImageBitmap() }.getOrNull() }
    }
    val needFallbackCopy = slot.isSecureProtected || slot.backendMode != "shell_vd" || liveImageBmp == null
    val fallbackBmp by produceState<ImageBitmap?>(initialValue = null, slot.id, slot.frameVersion, needFallbackCopy) {
        if (!needFallbackCopy) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching { app.vscreenPool.latestSlotBitmapCopy(slot.id)?.asImageBitmap() }.getOrNull()
        }
    }
    val frameBmp = if (slot.isSecureProtected) fallbackBmp else (liveImageBmp ?: fallbackBmp)
    if (frameBmp != null) {
        Image(
            bitmap = frameBmp,
            contentDescription = slot.title,
            contentScale = ContentScale.Fit,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
            modifier = modifier,
        )
    } else {
        Text(
            text = slotStatusLabel(slot),
            style = SolType.Micro.copy(fontSize = 11.5.sp),
            color = Color(0xFFCBD5E1),
        )
    }
}

@Composable
private fun VirtualScreenGridCard(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    helperConnected: Boolean,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    cardBg: Color,
    hairline: Color,
    onFocus: () -> Unit,
    onOpenConnectionSetup: () -> Unit,
    onToggleTakeover: () -> Unit,
    onToggleMute: () -> Unit,
    onPinFirst: () -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    var gpuDirectReady by remember(slot.id) { mutableStateOf(false) }
    var directSurfaceHolder by remember(slot.id) { mutableStateOf<Surface?>(null) }
    val useGpuDirect = !slot.isSecureProtected && slot.backendMode == "shell_vd"

    // Non-blocking GPU Tee detach on card exit/switch (ZERO Main-thread latch stall!)
    DisposableEffect(slot.id, useGpuDirect) {
        onDispose {
            val surf = directSurfaceHolder
            directSurfaceHolder = null
            gpuDirectReady = false
            if (surf != null) {
                app.vscreenPool.detachSlotDirectSurface(slot.id, surf, releaseSurfaceAfterDetach = true)
            }
        }
    }

    val isUnconnectedPlaceholder = slot.backendMode != "shell_vd" && !helperConnected && slot.resultSummary.isBlank()
    val displayAspect = remember(slot.frameWidth, slot.frameHeight) {
        val fw = slot.frameWidth.coerceAtLeast(1).toFloat()
        val fh = slot.frameHeight.coerceAtLeast(1).toFloat()
        // Keep natural portrait (9:20) and ultra-wide landscape (20:9 games) uncropped with tidy card bounds
        (fw / fh).coerceIn(0.44f, 2.28f)
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = cardBg,
        border = BorderStroke(
            width = if (slot.humanTakeover || slot.isSecureProtected) 1.4.dp else 0.7.dp,
            color = when {
                slot.isSecureProtected -> Color(0xFFEF4444)
                slot.humanTakeover -> Color(0xFFF59E0B)
                else -> hairline
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                if (isUnconnectedPlaceholder) onOpenConnectionSetup() else onFocus()
            },
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Card Header (+ 1-tap Mute & Pin-to-First!)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(slotStatusColor(slot, palette.isDark)),
                )
                Text(
                    text = if (slot.displayId > 0) "${slot.title}·${slot.displayId}" else slot.title,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (slot.backendMode == "shell_vd") {
                    Surface(
                        onClick = onToggleMute,
                        shape = CircleShape,
                        color = if (slot.muted) palette.blueContainer else ed.segmentTrack,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(if (slot.muted) "🔇" else "🔊", fontSize = 10.sp)
                        }
                    }
                }
                Surface(
                    onClick = onPinFirst,
                    shape = CircleShape,
                    color = ed.segmentTrack,
                    modifier = Modifier.size(24.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("↑", fontSize = 11.sp, color = palette.ink2, fontWeight = FontWeight.SemiBold)
                    }
                }
                Surface(
                    onClick = onClose,
                    shape = CircleShape,
                    color = ed.segmentTrack,
                    modifier = Modifier.size(24.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("×", fontSize = 13.sp, color = palette.ink2, fontWeight = FontWeight.Medium)
                    }
                }
            }

            // Live 60–120 FPS Zero-Copy EGL GPU Tee Phone Preview Frame (exact Main Virtual Screen refresh rate parity!)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(displayAspect)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0A0C10)),
                contentAlignment = Alignment.Center,
            ) {
                if (!useGpuDirect || !gpuDirectReady) {
                    SlotLiveBitmapLeaf(
                        app = app,
                        slot = slot,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (useGpuDirect) {
                    key(slot.id) {
                        AndroidView(
                            factory = { ctx ->
                                TextureView(ctx).apply {
                                    isOpaque = false
                                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                            val old = directSurfaceHolder
                                            if (old != null) {
                                                directSurfaceHolder = null
                                                app.vscreenPool.detachSlotDirectSurface(slot.id, old, releaseSurfaceAfterDetach = true)
                                            }
                                            val surf = Surface(st)
                                            val attached = app.vscreenPool.attachSlotDirectSurface(slot.id, surf, width, height)
                                            if (attached) {
                                                directSurfaceHolder = surf
                                                gpuDirectReady = true
                                            } else {
                                                runCatching { surf.release() }
                                                directSurfaceHolder = null
                                                gpuDirectReady = false
                                            }
                                        }

                                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                            app.vscreenPool.resizeSlotDirectSurface(slot.id, width, height)
                                        }

                                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                            val prev = directSurfaceHolder
                                            directSurfaceHolder = null
                                            gpuDirectReady = false
                                            if (prev != null) {
                                                app.vscreenPool.detachSlotDirectSurface(slot.id, prev, releaseSurfaceAfterDetach = true)
                                            }
                                            return true
                                        }

                                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                // Status Pill Overlay
                Surface(
                    shape = CircleShape,
                    color = Color(0xB8090A0D),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp),
                ) {
                    Text(
                        text = when {
                            slot.isSecureProtected -> "🔒 安全保护"
                            slot.muted -> "${slotStatusLabel(slot)} · 静音"
                            else -> slotStatusLabel(slot)
                        },
                        style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                        color = if (slot.isSecureProtected) Color(0xFFFDE68A) else Color.White,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }

            // Task, Last Step & Result Summary / Security Banner
            Text(
                text = slot.task,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (slot.statusBanner.isNotBlank()) slot.statusBanner else slot.lastStep,
                style = SolType.Micro.copy(fontSize = 11.sp),
                color = if (slot.isSecureProtected) {
                    if (palette.isDark) Color(0xFFFCD34D) else Color(0xFFB45309)
                } else {
                    palette.ink3
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (slot.resultSummary.isNotBlank()) {
                Text(
                    text = slot.resultSummary.replace('\n', ' '),
                    style = SolType.Micro.copy(fontSize = 10.5.sp),
                    color = palette.ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(ed.segmentTrack)
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                )
            }

            // Quick Actions (3-button ergonomic dock: Takeover / Back / Focus)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Surface(
                    onClick = onToggleTakeover,
                    shape = RoundedCornerShape(10.dp),
                    color = if (slot.humanTakeover) Color(0xFFF59E0B) else ed.segmentTrack,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when {
                                slot.backendMode != "shell_vd" && !helperConnected -> "连接"
                                slot.humanTakeover -> "交回"
                                else -> "接管"
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (slot.humanTakeover) Color(0xFF111827) else palette.ink,
                        )
                    }
                }
                if (slot.backendMode == "shell_vd") {
                    Surface(
                        onClick = onBack,
                        shape = RoundedCornerShape(10.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(0.75f),
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "返回",
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                            )
                        }
                    }
                }
                Surface(
                    onClick = onFocus,
                    shape = RoundedCornerShape(10.dp),
                    color = ed.obsidianBg,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "操控",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveSlotTouchCanvas(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    helperConnected: Boolean,
    cardBg: Color,
    hairline: Color,
    palette: OrbitPalette,
    onOpenConnectionSetup: () -> Unit,
    onHandbackToSol: () -> Unit,
    onMoveToMain: () -> Unit,
    onVirtualInputFieldFocused: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val multiTouchFeedback = remember(slot.id) { SolMultiTouchFeedbackState() }
    var gpuDirectReady by remember(slot.id) { mutableStateOf(false) }
    var directSurfaceHolder by remember(slot.id) { mutableStateOf<Surface?>(null) }

    val useGpuDirect = !slot.isSecureProtected && slot.backendMode == "shell_vd"

    // Always release any held live touches cleanly on slot switch, secure transition, or Focus Mode exit.
    DisposableEffect(slot.id) {
        onDispose {
            multiTouchFeedback.clearAll()
            app.vscreenPool.releaseSlotLiveTouch(slot.id)
        }
    }

    // Non-blocking GPU direct Surface detach on slot switch, secure transition, or Focus Mode exit!
    DisposableEffect(slot.id, useGpuDirect) {
        onDispose {
            val surf = directSurfaceHolder
            directSurfaceHolder = null
            gpuDirectReady = false
            if (surf != null) {
                app.vscreenPool.detachSlotDirectSurface(slot.id, surf, releaseSurfaceAfterDetach = true)
            }
        }
    }

    val contentW = slot.frameWidth.coerceAtLeast(1)
    val contentH = slot.frameHeight.coerceAtLeast(1)

    BoxWithConstraints(
        modifier = modifier.background(Color(0xFF0A0C10)),
        contentAlignment = Alignment.Center,
    ) {
        val fitScale = minOf(maxWidth.value / contentW.toFloat(), maxHeight.value / contentH.toFloat())
        val fitW = (contentW * fitScale).coerceAtLeast(1f).dp
        val fitH = (contentH * fitScale).coerceAtLeast(1f).dp

        // 1. Crisp 60 FPS native-1080p ImageReader bitmap leaf (ONLY collected when GPU Tee is not attached!)
        if (!useGpuDirect || !gpuDirectReady) {
            SlotLiveBitmapLeaf(
                app = app,
                slot = slot,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. Native 60–120 FPS Zero-Copy EGL GPU Tee TextureView slot
        if (useGpuDirect) {
            key(slot.id) {
                Box(
                    modifier = Modifier
                        .width(fitW)
                        .height(fitH),
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                isOpaque = false
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        val old = directSurfaceHolder
                                        if (old != null) {
                                            directSurfaceHolder = null
                                            app.vscreenPool.detachSlotDirectSurface(slot.id, old, releaseSurfaceAfterDetach = true)
                                        }
                                        val surf = Surface(st)
                                        val attached = app.vscreenPool.attachSlotDirectSurface(slot.id, surf, width, height)
                                        if (attached) {
                                            directSurfaceHolder = surf
                                            gpuDirectReady = true
                                        } else {
                                            runCatching { surf.release() }
                                            directSurfaceHolder = null
                                            gpuDirectReady = false
                                        }
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                        app.vscreenPool.resizeSlotDirectSurface(slot.id, width, height)
                                    }

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        val prev = directSurfaceHolder
                                        directSurfaceHolder = null
                                        gpuDirectReady = false
                                        if (prev != null) {
                                            app.vscreenPool.detachSlotDirectSurface(slot.id, prev, releaseSurfaceAfterDetach = true)
                                        }
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // 2.2. Full-size 0ms 5-Finger 120Hz Live Multi-Touch Receiver strictly UNDERNEATH all overlay banners:
        //      maps exact ContentScale.Fit content pixels (ignoring letterbox DOWN while clamping held joystick MOVE!)
        val latestSlot by rememberUpdatedState(slot)
        val latestContentW by rememberUpdatedState(contentW)
        val latestContentH by rememberUpdatedState(contentH)
        val latestOpenSetup by rememberUpdatedState(onOpenConnectionSetup)
        val latestInputFieldFocused by rememberUpdatedState(onVirtualInputFieldFocused)
        val isInteractiveShellVd = !slot.isSecureProtected && slot.backendMode == "shell_vd"
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    when {
                        isInteractiveShellVd -> {
                            Modifier.pointerInput(slot.id, slot.isSecureProtected, slot.backendMode) {
                                runUniversalLiveMultiTouch(
                                    coroutineScope = scope,
                                    imageWidth = { latestContentW },
                                    imageHeight = { latestContentH },
                                    feedbackState = multiTouchFeedback,
                                    onCommitMultiTouch = { ids, xs, ys, states, count ->
                                        app.vscreenPool.commitSlotMultiTouch(
                                            slotId = latestSlot.id,
                                            pointerIds = ids,
                                            normXs = xs,
                                            normYs = ys,
                                            states = states,
                                            count = count,
                                        )
                                    },
                                    onReleaseAll = {
                                        val releasedSlotId = latestSlot.id
                                        app.vscreenPool.releaseSlotLiveTouch(releasedSlotId)
                                        // Independent Per-Virtual-Screen IME bridge: if the tap just focused an
                                        // editable input box INSIDE this virtual screen, smoothly focus this screen's
                                        // dedicated Display-0 Doubao/iFlytek input bar without touching sibling screens!
                                        scope.launch(Dispatchers.IO) {
                                            kotlinx.coroutines.delay(140L)
                                            if (app.vscreenPool.hasFocusedEditableInputInSlot(releasedSlotId)) {
                                                withContext(Dispatchers.Main) {
                                                    latestInputFieldFocused()
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        !slot.isSecureProtected && !helperConnected -> {
                            Modifier.clickable { latestOpenSetup() }
                        }
                        else -> Modifier
                    },
                ),
        )

        // 2.5. Electric-Cyan (#00E5FF) 0ms Multi-Pointer Touch Feedback Overlay
        if (isInteractiveShellVd) {
            SolCyanTouchFeedbackCanvas(
                state = multiTouchFeedback,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2.8. Floating 1-Tap Handback Banner when Human Takeover is Active
        if (slot.humanTakeover && !slot.isSecureProtected && slot.backendMode == "shell_vd") {
            Surface(
                onClick = onHandbackToSol,
                shape = CircleShape,
                color = Color(0xD9181A22),
                border = BorderStroke(0.8.dp, Color(0xAAF59E0B)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFF59E0B)),
                    )
                    Text(
                        text = "人工接管中 · 点此交回 Sol",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Color(0xFFFDE68A),
                    )
                }
            }
        }

        // 3. Honest FLAG_SECURE Overlay Banner with 1-tap Move-to-Main CTA
        if (slot.isSecureProtected) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xE6181A22),
                border = BorderStroke(1.dp, Color(0x88F59E0B)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "🔒 受安全保护（如验证码/支付页）",
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = Color(0xFFFDE68A),
                    )
                    Text(
                        text = "系统禁止虚拟屏录制敏感窗口，请移至主屏继续操作。",
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = Color(0xFFE2E8F0),
                    )
                    Surface(
                        onClick = onMoveToMain,
                        shape = CircleShape,
                        color = Color(0xFFF59E0B),
                    ) {
                        Text(
                            text = "立即移至主屏操作",
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            color = Color(0xFF111827),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        } else if (slot.backendMode != "shell_vd" && !helperConnected) {
            Surface(
                onClick = onOpenConnectionSetup,
                shape = CircleShape,
                color = Color(0xE62563EB),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp),
            ) {
                Text(
                    text = "轻触连接无线调试虚拟屏助手",
                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        }
    }
}

/** Floating compact pill when Multi-Virtual-Screen slots are running in background while wall is minimized. */
@Composable
internal fun MultiVirtualScreenMiniPill(
    slotCount: Int,
    activeCount: Int,
    palette: OrbitPalette,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ed = rememberOrbitEditorialPalette(palette.isDark)
    AnimatedVisibility(
        visible = slotCount > 0,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Surface(
            onClick = onExpand,
            shape = CircleShape,
            color = ed.obsidianBg.copy(alpha = 0.94f),
            shadowElevation = 8.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (activeCount > 0) Color(0xFF34D399) else Color(0xFF94A3B8)),
                )
                Text(
                    text = "多虚拟屏 · $slotCount 屏",
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = ed.obsidianFg,
                )
            }
        }
    }
}

@Composable
private fun EditorialChipAction(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bg,
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = fg,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun EditorialRailAction(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                color = fg,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun slotStatusColor(
    slot: SolMultiVirtualScreenPool.SlotView,
    isDark: Boolean = false,
): Color = when {
    slot.humanTakeover -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    slot.status == "running" -> if (isDark) Color(0xFF34D399) else Color(0xFF059669)
    slot.status == "error" -> if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
    slot.status == "incomplete" -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    slot.status == "done" -> if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    else -> if (isDark) Color(0xFFCBD5E1) else Color(0xFF64748B)
}

private fun slotStatusLabel(slot: SolMultiVirtualScreenPool.SlotView): String = when {
    slot.humanTakeover -> "人工接管"
    slot.status == "running" -> "并行中"
    slot.status == "done" -> "已完成"
    slot.status == "incomplete" -> "未完成"
    slot.status == "cancelled" -> "已停止"
    slot.status == "error" -> "异常"
    else -> "待命"
}
