/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SlotPreviewPolicy
import ai.sol.next.bg.WallSlotGesture
import ai.sol.next.bg.WirelessPairingGuide
import ai.sol.next.bg.WirelessPairingGuide.Entry
import ai.sol.next.bg.WirelessPairingGuide.Message
import ai.sol.next.canvas.SolCyanTouchFeedbackCanvas
import ai.sol.next.canvas.SolMultiTouchFeedbackState
import ai.sol.next.canvas.SolPipSizing
import ai.sol.next.canvas.SolFittedActionPointer
import ai.sol.next.canvas.rememberMobilePreviewFrames
import ai.sol.next.canvas.runUniversalLiveMultiTouch
import ai.sol.next.core.graph.SolMultiTaskSplitter
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.ui.theme.SolType
import ai.sol.next.ui.theme.keepsKeyboard
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    val currentLang = LocalSolLanguage.current
    val latestLang by rememberUpdatedState(currentLang)
    fun trRuntime(zh: String, en: String): String = SolZeroBlindspotLocalizer.tr(latestLang, zh, en)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun launchIoSafe(block: suspend CoroutineScope.() -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("SolWallSheet", "Wall UI IO action failed", t)
            }
        }
    }
    val poolState by app.vscreenPool.snapshot.collectAsState()
    val crossScreenSummary by app.vscreenPool.crossScreenSummary.collectAsState()
    val helperConnected by app.bgHelper.connected.collectAsState()
    val wireless by app.wirelessAdb.state.collectAsState()
    val usbOnly = mobileWirelessMode(Build.VERSION.SDK_INT, wireless.paired) == MobileWirelessMode.USB_ONLY
    var showWirelessOptions by remember { mutableStateOf(false) }
    var focusedSlotId by remember { mutableStateOf<String?>(poolState.focusedSlotId) }
    var selectedTargetSlotId by remember { mutableStateOf<String?>(null) }
    var scheduleMode by remember { mutableStateOf(SolMultiVirtualScreenPool.ScheduleMode.PARALLEL) }
    var wallLayoutMode by remember { mutableStateOf("grid") } // "grid" | "dual" | "stage"
    var batchInput by remember { mutableStateOf("") }
    val drafts = remember { mutableMapOf<String, WallDraft>() }
    val editor = focusedSlotId?.let { id ->
        drafts.getOrPut(id) { WallDraft(id, app.vscreenPool.slotDraftText(id)) }
    }
    val focusInput = editor?.text.orEmpty()
    var focusInputFocusToken by remember { mutableStateOf(0) }
    var batchInputFocusToken by remember { mutableStateOf(0) }
    var showSlotDetails by remember { mutableStateOf(false) }
    var immersiveGameMode by remember { mutableStateOf(false) }
    var showLandscapeCommandBar by remember { mutableStateOf(false) }

    fun dispatchInstruction(slot: SolMultiVirtualScreenPool.SlotView, text: String): Boolean {
        val accepted = app.vscreenPool.dispatchToSlot(slot, text)
        onToast(if (accepted) trRuntime("已派发给 ${slot.title}", "Dispatched to ${slot.title}")
            else trRuntime("该屏未接受指令，已保留输入。", "This screen could not accept the request. Your draft was kept."))
        return accepted
    }
    fun dispatchFocused(slot: SolMultiVirtualScreenPool.SlotView, text: String) {
        if (focusedSlotId != slot.id || editor?.id != slot.id || editor.sending ||
            !dispatchInstruction(slot, text)) return
        editor.edit("")
        app.vscreenPool.setSlotDraftText(slot.id, "")
        showLandscapeCommandBar = false
    }

    fun typeFocused(slot: SolMultiVirtualScreenPool.SlotView) {
        val draft = editor ?: return
        if (focusedSlotId != slot.id) return
        val sent = draft.begin(slot) ?: return
        scope.launch {
            var delivered = false
            try {
                delivered = app.vscreenPool.sendManualInput(slot, "text", sent.text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SolWallSheet", "Text acknowledgement unavailable", e)
            } finally {
                val current = app.vscreenPool.snapshot.value.slots.firstOrNull { it.id == slot.id }
                if (drafts[slot.id] === draft && draft.finish(sent, delivered, current)) {
                    app.vscreenPool.setSlotDraftText(slot.id, "")
                    if (focusedSlotId == slot.id) showLandscapeCommandBar = false
                }
            }
            if (focusedSlotId == slot.id) onToast(if (delivered)
                trRuntime("已输入到 ${slot.title}", "Sent text to ${slot.title}")
                else trRuntime("未确认输入结果，已保留文字，请先核对画面。", "Text not confirmed. Check this screen before retrying."))
        }
    }

    LaunchedEffect(focusedSlotId) {
        val fid = focusedSlotId
        if (fid == null && wallLayoutMode == "stage") {
            wallLayoutMode = "grid"
        }
    }

    val reconnecting = remember(app) { AtomicBoolean(false) }
    val openOptions: () -> Unit = onOpenConnectionSetup ?: { showWirelessOptions = true }
    val openConnectionSetup: () -> Unit = remember(app, onOpenConnectionSetup, context) {
        {
            val state = app.wirelessAdb.state.value
            val entry = WirelessPairingGuide.entry(app.bgHelper.connected.value, state.busy, state.autoWatching, state.paired)
            when (entry) {
                Entry.CONNECTED, Entry.BUSY -> Unit
                Entry.RECONNECT -> if (state.reconnectAction == Message.OPEN_WIFI) {
                    SolRomAdapter.openWifiSettings(context)
                } else if (state.reconnectAction == Message.OPEN_WIRELESS) {
                    app.wirelessAdb.openWirelessDebuggingSettings(context)
                } else if (reconnecting.compareAndSet(false, true)) {
                    onToast(Message.CONNECTING.text(latestLang.code))
                    scope.launch {
                        try {
                            val ok = app.wirelessAdb.connectAndLaunchHelper(silent = false)
                            if (!ok && !app.bgHelper.connected.value) openOptions()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            Log.w("SolWallSheet", "Wall UI wireless reconnect failed")
                            if (!app.bgHelper.connected.value) openOptions()
                        } finally {
                            reconnecting.set(false)
                        }
                    }
                }
                Entry.WAITING, Entry.PAIR -> openOptions()
            }
            Unit
        }
    }

    if (showWirelessOptions) {
        // Keep the wall, drafts and focus alive. Opening this page never starts a
        // pairing session until the user explicitly selects Pair or Pair again.
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showWirelessOptions = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
            val mainConnected by ai.sol.next.os.SolOsAccessibilityService.connected.collectAsState()
            var refresh by remember { mutableStateOf(0) }
            DisposableEffect(lifecycle) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
                }
                lifecycle.addObserver(observer)
                onDispose { lifecycle.removeObserver(observer) }
            }
            SolFeaturePermissionsScreen(
                palette = palette, app = app, osConnected = mainConnected,
                permissionRefreshTick = refresh, onBack = { showWirelessOptions = false },
                onRequestMic = {}, onRequestCall = {},
                onPair = { app.wirelessAdb.startAutoPairingAndOpenSettings(context) },
                modifier = Modifier.fillMaxSize(), page = MobilePermissionPage.VIRTUAL_SCREEN,
            )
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
        drafts.keys.retainAll(poolState.slots.map { it.id }.toSet())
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
        val focusPreview = rememberWallControl(focusedSlot, hostLandscape)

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
                                text = solTr("⊞ 矩阵", "⊞ Grid"),
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink,
                                maxLines = 1,
                                softWrap = false,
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
                            control = focusPreview,
                            app = app,
                            slot = focusedSlot,
                            helperConnected = helperConnected,
                            cardBg = cardBg,
                            hairline = hairline,
                            palette = palette,
                            onOpenConnectionSetup = openConnectionSetup,
                            onHandbackToSol = {
                                val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, false, focusedSlot)
                                onToast(msg)
                            },
                            onMoveToMain = {
                                val target = focusedSlot
                                launchIoSafe {
                                    val ok = app.vscreenPool.controlSlot(target.id, "to_main", target)
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) trRuntime("已将该虚拟屏应用移至主屏", "Moved app to main display") else trRuntime("当前虚拟屏暂无可移出的应用", "No active app to move"))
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
                                        typeFocused(focusedSlot)
                                    } else {
                                        dispatchFocused(focusedSlot, txt)
                                    }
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
                                key(focusedSlot.id) {
                                    SolNativeImeEditText(
                                        app = app,
                                        value = focusInput,
                                        onValueChange = {
                                            if (focusedSlotId == focusedSlot.id && editor?.id == focusedSlot.id) {
                                                editor.edit(it)
                                                app.vscreenPool.setSlotDraftText(focusedSlot.id, it)
                                            }
                                        },
                                        placeholder = if (focusedSlot.humanTakeover) {
                                            solTr("⌨️ 输入文字到 ${focusedSlot.title}（独立输入，互不干扰）…", "⌨️ Type into ${focusedSlot.title}…")
                                        } else {
                                            solTr("给 ${focusedSlot.title} 派发指令…", "Send command to ${focusedSlot.title}…")
                                        },
                                        textColor = palette.ink,
                                        hintColor = palette.ink3,
                                        textSizeSp = 13f,
                                        singleLine = true,
                                        imeAction = EditorInfo.IME_ACTION_SEND,
                                        focusRequestToken = focusInputFocusToken,
                                        onSubmit = submitLandscapeInput,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (focusedSlot.humanTakeover && focusInput.isNotBlank()) {
                                    Surface(
                                        onClick = {
                                            val txt = focusInput.trim()
                                            if (txt.isNotEmpty()) {
                                                typeFocused(focusedSlot)
                                            }
                                        },
                                        shape = CircleShape,
                                        color = ed.segmentTrack,
                                    ) {
                                        Text(
                                            text = solTr("输入", "Type"),
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                            color = palette.ink,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                                val canExecuteLandscape = focusInput.isNotBlank() && editor?.sending == false
                                Surface(
                                    onClick = {
                                        val txt = focusInput.trim()
                                        if (txt.isNotEmpty()) {
                                            dispatchFocused(focusedSlot, txt)
                                        }
                                    },
                                    enabled = canExecuteLandscape,
                                    shape = CircleShape,
                                    color = if (canExecuteLandscape) ed.obsidianBg else ed.segmentTrack,
                                ) {
                                    Text(
                                        text = solTr("执行", "Run"),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (canExecuteLandscape) ed.obsidianFg else palette.ink3,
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
                        label = if (focusedSlot.humanTakeover) solTr("交回", "Hand Back") else solTr("接管", "Take Over"),
                        bg = if (focusedSlot.humanTakeover) ed.obsidianBg else if (palette.isDark) Color(0x2EF59E0B) else Color(0x1FF59E0B),
                        fg = if (focusedSlot.humanTakeover) ed.obsidianFg else if (palette.isDark) Color(0xFFFCD34D) else Color(0xFFB45309),
                        onClick = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, !focusedSlot.humanTakeover, focusedSlot)
                            onToast(msg)
                        },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        WallPreviewMenuButton(app, focusedSlot, focusPreview, palette, Modifier.size(40.dp))
                        EditorialRailAction(
                            label = when {
                                focusedSlot.muted -> solTr("恢复", "Unmute")
                                focusedSlot.audioNotice == "failed" -> solTr("重试", "Retry")
                                focusedSlot.audioNotice == "shared" -> solTr("共用", "Shared")
                                focusedSlot.audioNotice == "protected" -> solTr("保护中", "Protected")
                                else -> solTr("静音", "Mute")
                            },
                            bg = if (focusedSlot.muted) palette.blueContainer else ed.segmentTrack,
                            fg = if (focusedSlot.muted) palette.onBlueContainer else palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                launchIoSafe {
                                    val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId, focusedSlot)
                                    withContext(Dispatchers.Main) { onToast(msg) }
                                }
                            },
                        )
                    }
                    EditorialRailAction(
                        label = solTr("返回", "Back"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "back", focusedSlot) },
                    )
                    EditorialRailAction(
                        label = solTr("桌面", "Home"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "home", focusedSlot) },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialRailAction(
                            label = solTr("主屏", "Main"),
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val target = focusedSlot
                                launchIoSafe {
                                    val ok = app.vscreenPool.controlSlot(target.id, "to_main", target)
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) trRuntime("已将该虚拟屏应用移至主屏", "Moved app to main display") else trRuntime("当前虚拟屏暂无可移出的应用", "No active app to move"))
                                    }
                                }
                            },
                        )
                    }
                    EditorialRailAction(
                        label = if (showLandscapeCommandBar) solTr("收起", "Hide") else solTr("指令", "Command"),
                        bg = if (showLandscapeCommandBar) palette.blueContainer else ed.segmentTrack,
                        fg = if (showLandscapeCommandBar) palette.onBlueContainer else palette.ink,
                        onClick = { showLandscapeCommandBar = !showLandscapeCommandBar },
                    )
                    EditorialRailAction(
                        label = solTr("关闭", "Close"),
                        bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                        fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                        onClick = {
                            val targetId = focusedSlot.id
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            launchIoSafe { app.vscreenPool.closeSlot(targetId, focusedSlot) }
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
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 17.dp)
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (focusedSlotId != null) solTr("虚拟屏精控", "Focus") else solTr("多虚拟屏", "Multi-Screen"),
                            style = SolType.Title.copy(fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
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
                                text = "${poolState.slots.size}/${SolMultiVirtualScreenPool.MAX_SLOTS}",
                                style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (poolState.activeCount > 0) {
                                    if (palette.isDark) Color(0xFF34D399) else Color(0xFF047857)
                                } else {
                                    palette.ink3
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Text(
                        text = if (helperConnected) {
                            solTr("真实独立虚拟屏已连接 · 最多 4 屏同步并行", "Virtual displays live · Up to 4 parallel screens")
                        } else if (usbOnly) {
                            if (currentLang.code == "zh-TW") "請透過 USB 啟動助手"
                            else solTr("请通过 USB 启动助手", "Start the helper over USB")
                        } else if (wireless.paired && !wireless.autoWatching) {
                            if (wireless.busy) Message.CONNECTING.text(currentLang.code)
                            else wireless.pairedStatus(false).text(currentLang.code)
                        } else {
                            solTr("虚拟屏已就绪 · 连接无线调试启用独立屏", "Virtual screen wall ready · Connect Wireless ADB")
                        },
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (!helperConnected && focusedSlotId == null) {
                    Surface(
                        onClick = openConnectionSetup,
                        shape = CircleShape,
                        color = palette.blueContainer,
                    ) {
                        Text(
                            text = when {
                                usbOnly -> Message.CONNECTION_OPTIONS.text(currentLang.code)
                                wireless.busy -> solTr("连接中", "Connecting")
                                wireless.autoWatching -> Message.CONNECTION_OPTIONS.text(currentLang.code)
                                wireless.paired -> wireless.reconnectAction.text(currentLang.code)
                                else -> solTr("连接虚拟屏", "Connect")
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                    }
                }
                if (!helperConnected && wireless.paired && !wireless.autoWatching && !wireless.busy && focusedSlotId == null) {
                    val options = Message.CONNECTION_OPTIONS.text(currentLang.code)
                    androidx.compose.material3.IconButton(onClick = openOptions,
                        modifier = Modifier.testTag("wall-connection-options").semantics { contentDescription = options }) {
                        OrbitIcon(OrbitIconKind.MORE_HORIZ, palette.blue, 21.dp)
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
                            text = if (immersiveGameMode) solTr("退出沉浸", "Exit") else solTr("沉浸", "Immersive"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (immersiveGameMode) palette.onBlueContainer else palette.ink,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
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
                            text = solTr("⊞ 矩阵", "⊞ Grid"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                    }
                }

                if (helperConnected) {
                    ai.sol.next.canvas.MobileVoiceControls(
                        app = app,
                        palette = palette,
                        slots = if (focusedSlot != null) listOf(focusedSlot) else poolState.slots,
                        header = focusedSlot == null,
                        allowAutoSpawn = true,
                        english = currentLang.code.startsWith("en", ignoreCase = true),
                    )
                }

                if (poolState.slots.size < SolMultiVirtualScreenPool.MAX_SLOTS) {
                    Surface(
                        onClick = {
                            val shouldAutoFocus = focusedSlotId != null || poolState.slots.isEmpty()
                            launchIoSafe {
                                val slot = app.vscreenPool.createStandbySlot()
                                withContext(Dispatchers.Main) {
                                    if (slot != null) {
                                        if (shouldAutoFocus) {
                                            focusedSlotId = slot.id
                                            app.vscreenPool.focusSlot(slot.id)
                                        }
                                        onToast("✓ ${slot.title}")
                                    } else {
                                        onToast(trRuntime("最多同时运行 ${SolMultiVirtualScreenPool.MAX_SLOTS} 个虚拟屏", "Max ${SolMultiVirtualScreenPool.MAX_SLOTS} virtual screens active"))
                                    }
                                }
                            }
                        },
                        shape = CircleShape,
                        color = ed.obsidianBg,
                    ) {
                        Text(
                            text = solTr("+ 新建屏", "+ New"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                if (poolState.slots.isNotEmpty() && focusedSlotId == null) {
                    Surface(
                        onClick = {
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            launchIoSafe {
                                app.vscreenPool.closeAll()
                                withContext(Dispatchers.Main) {
                                    onToast(trRuntime("已关闭全部虚拟屏", "Closed all virtual screens"))
                                }
                            }
                        },
                        shape = CircleShape,
                        color = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                    ) {
                        Text(
                            text = solTr("全关", "Close All"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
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
                                            text = if (sl.displayId > 0) "${sl.title} · #${sl.displayId}" else sl.title,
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
                        control = focusPreview,
                        app = app,
                        slot = focusedSlot,
                        helperConnected = helperConnected,
                        cardBg = cardBg,
                        hairline = hairline,
                        palette = palette,
                        onOpenConnectionSetup = openConnectionSetup,
                        onHandbackToSol = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, false, focusedSlot)
                            onToast(msg)
                        },
                        onMoveToMain = {
                            val target = focusedSlot
                            launchIoSafe {
                                val ok = app.vscreenPool.controlSlot(target.id, "to_main", target)
                                withContext(Dispatchers.Main) {
                                    onToast(if (ok) trRuntime("已将该虚拟屏应用移至主屏", "Moved app to main display") else trRuntime("当前虚拟屏暂无可移出的应用", "No active app to move"))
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
                            text = "${solTr(slotStatusLabel(focusedSlot))} · ${focusedSlot.lastStep}",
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
                                    text = if (showSlotDetails) solTr("收起日志", "Hide Logs") else solTr("结果/日志", "Logs"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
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
                        label = if (focusedSlot.humanTakeover) solTr("交回 Sol", "Hand Back to Sol") else solTr("人工接管", "Take Over"),
                        bg = if (focusedSlot.humanTakeover) ed.obsidianBg else if (palette.isDark) Color(0x2EF59E0B) else Color(0x1FF59E0B),
                        fg = if (focusedSlot.humanTakeover) ed.obsidianFg else if (palette.isDark) Color(0xFFFCD34D) else Color(0xFFB45309),
                        onClick = {
                            val (_, msg) = app.vscreenPool.setHumanTakeover(focusedSlot.id, !focusedSlot.humanTakeover, focusedSlot)
                            onToast(msg)
                        },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        WallPreviewMenuButton(app, focusedSlot, focusPreview, palette, Modifier, showMode = true)
                        EditorialChipAction(
                            label = when {
                                focusedSlot.muted -> solTr("恢复", "Unmute")
                                focusedSlot.audioNotice == "failed" -> solTr("重试", "Retry")
                                focusedSlot.audioNotice == "shared" -> solTr("共用", "Shared")
                                focusedSlot.audioNotice == "protected" -> solTr("保护中", "Protected")
                                else -> solTr("静音", "Mute")
                            },
                            bg = if (focusedSlot.muted) palette.blueContainer else ed.segmentTrack,
                            fg = if (focusedSlot.muted) palette.onBlueContainer else palette.ink,
                            onClick = {
                                val targetId = focusedSlot.id
                                launchIoSafe {
                                    val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId, focusedSlot)
                                    withContext(Dispatchers.Main) { onToast(msg) }
                                }
                            },
                        )
                    }
                    if (focusedSlot.status == "running") {
                        EditorialChipAction(
                            label = solTr("停止任务", "Stop Task"),
                            bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x1AEF4444),
                            fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                            onClick = {
                                val (_, msg) = app.vscreenPool.stopSlotTask(focusedSlot.id)
                                onToast(msg)
                            },
                        )
                    }
                    EditorialChipAction(
                        label = solTr("返回", "Back"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "back", focusedSlot) },
                    )
                    EditorialChipAction(
                        label = solTr("桌面", "Home"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = { app.vscreenPool.controlSlot(focusedSlot.id, "home", focusedSlot) },
                    )
                    if (focusedSlot.backendMode == "shell_vd") {
                        EditorialChipAction(
                            label = solTr("移至主屏", "To Main"),
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val target = focusedSlot
                                launchIoSafe {
                                    val ok = app.vscreenPool.controlSlot(target.id, "to_main", target)
                                    withContext(Dispatchers.Main) {
                                        onToast(if (ok) "Moved app to main display" else "No active app to move")
                                    }
                                }
                            },
                        )
                    }
                    EditorialChipAction(
                        label = solTr("关闭此屏", "Close Screen"),
                        bg = if (palette.isDark) Color(0x2EEF4444) else Color(0x16EF4444),
                        fg = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                        onClick = {
                            val targetId = focusedSlot.id
                            focusedSlotId = null
                            app.vscreenPool.focusSlot(null)
                            launchIoSafe {
                                app.vscreenPool.closeSlot(targetId, focusedSlot)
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
                            text = solTr("打开App", "Launch App"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink3,
                            modifier = Modifier.padding(end = 2.dp),
                        )
                        listOf("抖音", "微信", "小红书", "淘宝", "京东", "美团", "B站", "高德地图", "Chrome", "设置").forEach { appName ->
                            Surface(
                                onClick = {
                                    val targetId = focusedSlot.id
                                    launchIoSafe {
                                        val (_, msg) = app.vscreenPool.launchAppOnSlot(targetId, appName, focusedSlot)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                                shape = CircleShape,
                                color = ed.pastelSky,
                                border = BorderStroke(0.5.dp, hairline),
                            ) {
                                Text(
                                    text = if (appName == "设置") solTr("设置", "Settings") else appName,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = ed.pastelSkyInk,
                                    maxLines = 1,
                                    softWrap = false,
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
                                typeFocused(focusedSlot)
                            } else {
                                dispatchFocused(focusedSlot, txt)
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
                        key(focusedSlot.id) {
                            SolNativeImeEditText(
                                app = app,
                                value = focusInput,
                                onValueChange = {
                                    if (focusedSlotId == focusedSlot.id && editor?.id == focusedSlot.id) {
                                        editor.edit(it)
                                        app.vscreenPool.setSlotDraftText(focusedSlot.id, it)
                                    }
                                },
                                placeholder = if (focusedSlot.humanTakeover) {
                                    solTr("⌨️ 独立输入到 ${focusedSlot.title}（豆包/讯飞语音直输，互不干扰）…", "⌨️ Type directly into ${focusedSlot.title}…")
                                } else {
                                    solTr("给 ${focusedSlot.title} 派发新指令…", "Send a command to ${focusedSlot.title}…")
                                },
                                textColor = palette.ink,
                                hintColor = palette.ink3,
                                textSizeSp = 14f,
                                singleLine = true,
                                imeAction = EditorInfo.IME_ACTION_SEND,
                                focusRequestToken = focusInputFocusToken,
                                onSubmit = submitFocusInput,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (focusedSlot.humanTakeover && focusInput.isNotBlank()) {
                            Surface(
                                onClick = {
                                    val txt = focusInput.trim()
                                    if (txt.isNotEmpty()) {
                                        typeFocused(focusedSlot)
                                    }
                                },
                                shape = CircleShape,
                                color = ed.segmentTrack,
                            ) {
                                Text(
                                    text = solTr("输入", "Type"),
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        val canExecuteFocus = focusInput.isNotBlank() && editor?.sending == false
                        Surface(
                            onClick = {
                                val txt = focusInput.trim()
                                if (txt.isNotEmpty()) {
                                    dispatchFocused(focusedSlot, txt)
                                }
                            },
                            enabled = canExecuteFocus,
                            shape = CircleShape,
                            color = if (canExecuteFocus) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(
                                text = solTr("执行", "Run"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = if (canExecuteFocus) ed.obsidianFg else palette.ink3,
                                maxLines = 1,
                                softWrap = false,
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
                            text = solTr("同时运行最多 4 个独立虚拟屏", "Run up to 4 Independent Virtual Screens"),
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = solTr(
                                "并行比价、多 App 同开、实时同屏预览与 1 键单屏接管，互不干扰主屏。",
                                "Compare prices, multitask across apps, live preview & 1-tap takeover without interrupting your main screen.",
                            ),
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
                                    launchIoSafe {
                                        val tasks = app.vscreenPool.recommendedDualParallelTasks()
                                        app.vscreenPool.launchParallelTasks(tasks)
                                        withContext(Dispatchers.Main) {
                                            onToast(trRuntime("已启动双屏并行：${tasks.joinToString(" / ")}", "Dual-screen launch started"))
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = ed.obsidianBg,
                            ) {
                                Text(
                                    text = solTr("⚡ 一键双屏并行", "⚡ Dual-Screen Launch"),
                                    style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    color = ed.obsidianFg,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                )
                            }
                            Surface(
                                onClick = {
                                    launchIoSafe {
                                        val created = app.vscreenPool.createStandbySlot(trRuntime("独立虚拟屏 #1", "Virtual Screen #1"))
                                        withContext(Dispatchers.Main) {
                                            if (created != null) {
                                                focusedSlotId = created.id
                                                app.vscreenPool.focusSlot(created.id)
                                                onToast("✓ ${created.title}")
                                            } else {
                                                onToast(trRuntime("最多同时运行 ${SolMultiVirtualScreenPool.MAX_SLOTS} 个虚拟屏", "Max ${SolMultiVirtualScreenPool.MAX_SLOTS} virtual screens active"))
                                            }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = ed.segmentTrack,
                                border = BorderStroke(0.6.dp, hairline),
                            ) {
                                Text(
                                    text = solTr("+ 新建空白屏", "+ Blank Screen"),
                                    style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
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
                                "compare_4" to "🛒 ${solTr("四屏比价", "4-Screen Compare")}",
                                "game_daily_4" to "🎮 ${solTr("游戏+日常多开", "Game + Daily")}",
                                "travel_4" to "✈️ ${solTr("出行全套", "Travel Pack")}",
                                "blank_4" to "📱 ${solTr("4屏空白台", "4-Screen")}",
                            ).forEach { (presetId, presetLabel) ->
                                Surface(
                                    onClick = {
                                        launchIoSafe {
                                            val (label, presetTasks) = app.vscreenPool.recommendedQuadPresetTasks(presetId)
                                            val launched = app.vscreenPool.launchParallelTasks(presetTasks)
                                            withContext(Dispatchers.Main) {
                                                if (launched.isNotEmpty()) {
                                                    onToast(trRuntime("✓ 已启动 $label（${launched.size} 屏满血并行）", "✓ Launched ${launched.size} parallel screens"))
                                                } else {
                                                    onToast(trRuntime("当前 ${SolMultiVirtualScreenPool.MAX_SLOTS} 屏已满，请先关闭已完成虚拟屏", "All ${SolMultiVirtualScreenPool.MAX_SLOTS} screens are in use"))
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
                                        maxLines = 1,
                                        softWrap = false,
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
                            "grid" to solTr("⊞ 矩阵", "⊞ Grid"),
                            "dual" to solTr("⚖️ 双屏对照", "⚖️ Split Compare"),
                            "stage" to solTr("🖥 主副画廊", "🖥 Stage View"),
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
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        val allTakenOver = poolState.slots.isNotEmpty() && poolState.slots.all { it.humanTakeover }
                        EditorialChipAction(
                            label = if (allTakenOver) solTr("🤖 全部交回", "🤖 Hand Back All") else solTr("✋ 全部接管", "✋ Take Over All"),
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            onClick = {
                                val (_, msg) = app.vscreenPool.setAllHumanTakeover(!allTakenOver)
                                onToast(msg)
                            },
                        )
                        val anyUnmuted = poolState.slots.none { it.backendMode == "shell_vd" && it.muted } ||
                            poolState.slots.any { it.backendMode == "shell_vd" && !it.muted && it.audioNotice.isBlank() }
                        if (poolState.slots.any { it.backendMode == "shell_vd" }) {
                            EditorialChipAction(
                                label = if (anyUnmuted) solTr("🔇 全静音", "🔇 Mute All") else solTr("🔊 全有声", "🔊 Unmute All"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                onClick = {
                                    launchIoSafe {
                                        val (_, msg) = app.vscreenPool.toggleMuteAllSlots()
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                            )
                        }
                        EditorialChipAction(
                            label = solTr("📋 汇总对比", "📋 Summary"),
                            bg = palette.blueContainer.copy(alpha = 0.78f),
                            fg = palette.onBlueContainer,
                            onClick = {
                                val summary = app.vscreenPool.synthesizeAllSlotsSummary()
                                if (summary.isBlank()) onToast(trRuntime("暂无可汇总的虚拟屏结果", "No screen results to summarize yet"))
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
                                        text = solTr("跨屏汇总结论", "Cross-Screen Summary"),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.blue,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = solTr("收起", "Hide"),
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
                    // The wall shares the space left by controls and the keyboard, not the whole device.
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val rows = (visibleSlots.size + gridColumns - 1) / gridColumns
                        val tileHeight = ((maxHeight - (8 * (rows + 1)).dp) / rows.coerceAtLeast(1).toFloat()).coerceAtLeast(138.dp)
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridColumns),
                            contentPadding = PaddingValues(horizontal=12.dp, vertical=8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                        items(visibleSlots, key = { it.id }) { slot ->
                            VirtualScreenGridCard(
                                cellHeight = tileHeight,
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
                                        val (_, msg) = app.vscreenPool.setHumanTakeover(slot.id, !slot.humanTakeover, slot)
                                        onToast(msg)
                                    }
                                },
                                onToggleMute = {
                                    val targetId = slot.id
                                    launchIoSafe {
                                        val (_, msg) = app.vscreenPool.toggleSlotAudioMute(targetId, slot)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                },
                                onPinFirst = {
                                    app.vscreenPool.promoteSlotToFirst(slot.id)
                                    onToast(trRuntime("✓ 已置顶 ${slot.title}", "✓ Pinned ${slot.title} first"))
                                },
                                onBack = { app.vscreenPool.controlSlot(slot.id, "back", slot) },
                                onClose = {
                                    val targetId = slot.id
                                    app.vscreenPool.closeSlot(targetId, slot)
                                },
                            )
                        }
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
                        val modeLabel = when (mode) {
                            SolMultiVirtualScreenPool.ScheduleMode.PARALLEL -> "⚡ ${solTr("并行", "Parallel")}"
                            SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> "📢 ${solTr("同播", "Broadcast")}"
                            SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> "🔗 ${solTr("接力", "Relay")}"
                            SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> "🏆 ${solTr("赛马", "Race")}"
                        }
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
                                text = modeLabel,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = if (active) ed.obsidianFg else palette.ink2,
                                maxLines = 1,
                                softWrap = false,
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
                                    text = solTr("${idx + 1}号屏", "Screen #${idx + 1}"),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = if (picked) palette.onBlue else palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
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
                        onToast(trRuntime("请输入指令：支持自然语言多任务并行、同播、接力或赛马比价", "Enter a command for parallel, broadcast, relay, or race mode"))
                    } else if (selectedTargetSlot != null) {
                        if (dispatchInstruction(selectedTargetSlot, raw)) batchInput = ""
                    } else {
                        val directed = app.vscreenPool.parseDirectedSlotRequest(raw)
                        if (directed != null) {
                            batchInput = ""
                            launchIoSafe {
                                // The wall shows live progress itself. Closing the sheet must not stop the task.
                                val result = app.vscreenPool.executeDirectedSlotRequest(directed, waitForResult = false)
                                withContext(Dispatchers.Main) {
                                    if (result.status == "failed" && batchInput.isEmpty()) batchInput = raw
                                    onToast(result.message)
                                }
                            }
                        } else {
                            batchInput = ""
                            when (scheduleMode) {
                                SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> {
                                    val (_, msg) = app.vscreenPool.broadcastToAllSlots(raw)
                                    onToast(msg)
                                }
                                SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> {
                                    launchIoSafe {
                                        val (_, msg) = app.vscreenPool.launchCompareRace(raw)
                                        withContext(Dispatchers.Main) { onToast(msg) }
                                    }
                                }
                                SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> {
                                    val steps = raw.split(Regex("""(?:->|→|然后|接着|再|；|;|\n)+"""))
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                    launchIoSafe {
                                        val launched = app.vscreenPool.launchPipelineTasks(steps)
                                        withContext(Dispatchers.Main) {
                                            if (launched.isEmpty()) {
                                                batchInput = raw
                                                onToast(trRuntime("当前 4 屏已满，请先关闭闲置屏后再启动接力流水线", "All 4 screens in use — close one before starting relay"))
                                            } else {
                                                onToast(trRuntime("🔗 已启动 ${launched.size} 屏接力流水线", "🔗 Started ${launched.size}-screen relay"))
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
                                    launchIoSafe {
                                        val launched = app.vscreenPool.launchParallelTasks(parts)
                                        withContext(Dispatchers.Main) {
                                            if (launched.isEmpty()) {
                                                batchInput = raw
                                                onToast(trRuntime("当前 4 屏已满，请先选中指定屏派发或关闭已完成虚拟屏", "All 4 screens in use — select a screen or close one"))
                                            } else {
                                                onToast(trRuntime("⚡ 已启动 ${launched.size} 块满血并行虚拟屏", "⚡ Launched ${launched.size} parallel virtual screens"))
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
                            selectedTargetSlot != null -> solTr("直接给「${selectedTargetSlot.title}」下达指令…", "Send command to ${selectedTargetSlot.title}…")
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> solTr("📢 输入指令，同步广播给全部已开启虚拟屏…", "📢 Broadcast command to all open screens…")
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> solTr("🔗 输入接力步骤（用 → 或 然后 分隔，结果自动传给下一屏）…", "🔗 Enter relay steps (separate with → to chain screens)…")
                            scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> solTr("🏆 输入关键词（如 RTX 5090），多屏赛马比价并自动汇总…", "🏆 Enter a product to compare across screens…")
                            else -> solTr("说一句话自动拆屏并行（如：同时在淘宝和京东搜耳机）…", "Describe a multi-app task to auto-split across screens...")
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
                                selectedTargetSlot != null -> solTr("派发", "Send")
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.BROADCAST -> solTr("同播", "Broadcast")
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.PIPELINE -> solTr("接力", "Relay")
                                scheduleMode == SolMultiVirtualScreenPool.ScheduleMode.COMPARE_RACE -> solTr("赛马", "Race")
                                else -> solTr("并发", "Run")
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        }
    }
}

/** Live pixels invalidate only the painter. Status copies can never enable input. */
@Composable
private fun SlotLiveBitmapLeaf(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    modifier: Modifier = Modifier,
    onLiveImage: (Boolean) -> Unit = {},
): Unit = key(slot.id, slot.displayId, slot.backendMode, slot.previewEpoch, slot.isSecureProtected) {
    val physical = slot.backendMode == "shell_vd"
    val currentCallback by rememberUpdatedState(onLiveImage)
    if (slot.isSecureProtected || (physical && !slot.contentReady)) {
        // Do not let a pooled bitmap from the preceding app show through a protected or empty screen.
        if (!slot.isSecureProtected) Text(
            text = solTr(slot.statusBanner.ifBlank { slot.lastStep }.ifBlank { slotStatusLabel(slot) }),
            style = SolType.Micro.copy(fontSize = 11.5.sp), color = Color(0xFFCBD5E1),
            modifier = Modifier.padding(12.dp), textAlign = TextAlign.Center, maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Unit
    } else {
        val source = remember { if (physical) app.vscreenPool.slotLiveFramesFlow(slot.id) else null }
        val live = source?.let { rememberMobilePreviewFrames(it) }?.takeIf {
            val size = it.dimensions
            SlotPreviewPolicy.matches(size.width, size.height, slot.frameWidth, slot.frameHeight)
        }
        // Give the fast path a frame before requesting a copy. Copies can be status pages, never touch targets.
        val copy by produceState<ImageBitmap?>(null, slot.frameVersion, live == null) {
            value = null
            if (live != null) return@produceState
            if (physical) delay(100)
            val image = withContext(Dispatchers.IO) {
                runCatching { app.vscreenPool.latestSlotBitmapCopy(slot.id)?.asImageBitmap() }.getOrNull()
            }
            if (app.vscreenPool.snapshot.value.slots.any { it.sameWallPreview(slot) }) value = image
        }
        val frame = copy
        if (live != null) {
            Image(painter = live.painter(), contentDescription = slot.title,
                contentScale = ContentScale.Fit, modifier = modifier)
        } else if (frame != null) {
            Image(bitmap = frame, contentDescription = slot.title, contentScale = ContentScale.Fit,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Low, modifier = modifier)
        } else {
            Text(solTr(slotStatusLabel(slot)), style = SolType.Micro.copy(fontSize = 11.5.sp), color = Color(0xFFCBD5E1))
        }
        if (live != null) {
            LaunchedEffect(Unit) {
                androidx.compose.runtime.withFrameNanos { }
                currentCallback(true)
            }
            DisposableEffect(Unit) { onDispose { currentCallback(false) } }
        }
    }
}

private fun SolMultiVirtualScreenPool.SlotView.sameWallPreview(other: SolMultiVirtualScreenPool.SlotView) =
    id == other.id && displayId == other.displayId && backendMode == other.backendMode &&
        previewEpoch == other.previewEpoch && isSecureProtected == other.isSecureProtected &&
        contentReady == other.contentReady

/** A reconnect replaces this rendering subtree only. It never restarts the display or its worker. */
private class WallPreviewControl(initial: WallPreviewTicket) {
    var ticket by mutableStateOf(initial)
        private set
    var mode by mutableStateOf(WallPreviewMode.WAITING)
        private set
    var disposed = false

    fun owns(target: WallPreviewTicket, slot: SolMultiVirtualScreenPool.SlotView): Boolean =
        !disposed && target.accepts(ticket, slot.id, slot.displayId, slot.previewEpoch)

    fun present(target: WallPreviewTicket, value: WallPreviewMode) {
        if (!disposed && target === ticket && value != mode) mode = value
    }

    fun reconnect(app: SolNextApp, target: WallPreviewTicket) {
        if (disposed) return
        val current = app.vscreenPool.snapshot.value.slots.firstOrNull { it.id == target.slotId } ?: return
        val next = target.reconnect(ticket, current.id, current.displayId, current.previewEpoch,
            current.isSecureProtected, current.backendMode == "shell_vd") ?: return
        mode = WallPreviewMode.WAITING
        ticket = next
        Log.i("SolWallPreview", "reconnect slot=${next.slotId} display=${next.displayId} epoch=${next.epoch} generation=${next.generation}")
    }
}

@Composable
private fun rememberWallControl(slot: SolMultiVirtualScreenPool.SlotView?, layout: Boolean): WallPreviewControl {
    val control = remember(slot?.id, slot?.displayId, slot?.previewEpoch, slot?.backendMode,
        slot?.isSecureProtected, layout) {
        WallPreviewControl(WallPreviewTicket(slot?.id.orEmpty(), slot?.displayId ?: -1, slot?.previewEpoch ?: -1L))
    }
    DisposableEffect(control) {
        onDispose { control.disposed = true }
    }
    return control
}

@Composable
private fun wallPreviewText(zh: String, en: String, ru: String): String =
    if (LocalSolLanguage.current.code.substringBefore('-') == "ru") ru else solTr(zh, en)

@Composable
private fun wallPreviewMode(slot: SolMultiVirtualScreenPool.SlotView, control: WallPreviewControl): String = when {
    slot.isSecureProtected -> wallPreviewText("受保护", "Protected", "Защищено")
    control.mode == WallPreviewMode.GPU -> "GPU"
    control.mode == WallPreviewMode.BITMAP -> wallPreviewText("位图", "Bitmap", "Растр")
    else -> wallPreviewText("等待画面", "Waiting for frame", "Ожидание кадра")
}

@Composable
private fun WallPreviewMenuItems(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    control: WallPreviewControl,
    palette: OrbitPalette,
    onDismiss: () -> Unit,
) {
    val target = control.ticket
    val pkg = slot.appPkg.trim()
    val unknown = wallPreviewText("暂无应用信息", "App unavailable", "Нет данных о приложении")
    val appName by produceState<String?>(null, pkg) {
        value = null
        if (pkg.isNotBlank()) value = withContext(Dispatchers.IO) {
            runCatching {
                val pm = app.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
            }.getOrNull()
        }
    }
    val name = appName?.takeIf { it.isNotBlank() } ?: pkg.ifBlank { unknown }
    val mode = wallPreviewMode(slot, control)
    val retry = wallPreviewText("重新连接预览", "Reconnect preview", "Переподключить просмотр")
    Column(Modifier.widthIn(max = 280.dp).padding(horizontal = 16.dp, vertical = 10.dp)
        .testTag("wall-preview-info-${slot.id}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, color = palette.ink, style = SolType.BodyStrong.copy(fontSize = 14.sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text("#${slot.displayId}  ·  ${slot.frameWidth} × ${slot.frameHeight}  ·  $mode",
            color = palette.ink2, style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.sp),
            modifier = Modifier.testTag("wall-frame-${target.slotId}-${target.displayId}-${target.epoch}-${target.generation}-${control.mode.name}"))
    }
    HorizontalDivider(color = palette.border)
    androidx.compose.material3.DropdownMenuItem(
        text = { Text(retry, color = if (slot.isSecureProtected) palette.ink2 else palette.blue) },
        leadingIcon = { OrbitIcon(OrbitIconKind.REFRESH,
            if (slot.isSecureProtected) palette.ink2 else palette.blue, 18.dp) },
        enabled = !slot.isSecureProtected && slot.backendMode == "shell_vd",
        modifier = Modifier.testTag("wall-preview-reconnect-${slot.id}"),
        onClick = { onDismiss(); control.reconnect(app, target) },
    )
}

/** No preview or touch surface is covered by the diagnostics menu trigger. */
@Composable
private fun WallPreviewMenuButton(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    control: WallPreviewControl,
    palette: OrbitPalette,
    modifier: Modifier,
    showMode: Boolean = false,
) {
    var expanded by remember(control) { mutableStateOf(false) }
    val label = wallPreviewText("预览与重连", "Preview and reconnect", "Просмотр и подключение")
    val mode = wallPreviewMode(slot, control)
    Box {
        Surface(
            onClick = { expanded = true }, shape = RoundedCornerShape(12.dp),
            color = palette.blueContainer,
            modifier = modifier.testTag("wall-preview-menu-${slot.id}").semantics { contentDescription = label },
        ) {
            Row(
                if (showMode) Modifier.padding(horizontal = 12.dp, vertical = 7.dp) else Modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            ) {
                OrbitIcon(OrbitIconKind.REFRESH, palette.onBlueContainer, if (showMode) 14.dp else 17.dp)
                if (showMode) Text(mode, color = palette.onBlueContainer,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), maxLines = 1)
            }
        }
        androidx.compose.material3.DropdownMenu(
            expanded = expanded, onDismissRequest = { expanded = false }, containerColor = palette.menuBg
        ) {
            WallPreviewMenuItems(app, slot, control, palette) { expanded = false }
        }
    }
}

/**
 * A display-wide EGL signal says nothing about which TextureView actually painted the first frame.
 * Keep the opaque bitmap/status layer ABOVE the live texture until this particular view presents.
 * Returns whether it is safe to forward touches to this preview. Neither recovery nor repaint changes
 * who owns the task, pauses execution, or recreates the virtual display.
 */
@Composable
private fun SlotPreview(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    textureModifier: Modifier,
    control: WallPreviewControl,
    target: WallPreviewTicket,
): Boolean = key(target) {
    if (slot.backendMode != "shell_vd" || slot.isSecureProtected) {
        SlotLiveBitmapLeaf(app, slot, Modifier.fillMaxSize())
        false
    } else {
        val pool = app.vscreenPool
        val supportsDirectGpu = remember(slot.id, slot.displayId, slot.previewEpoch) {
            pool.slotSupportsDirectGpu(slot.id)
        }
        val binding = remember { if (supportsDirectGpu) pool.slotDirectGpuActiveFlow(slot.id) else null }
        val active = binding?.collectAsState()?.value
        var gate by remember { mutableStateOf(if (supportsDirectGpu) WallFrameGate() else WallFrameGate().fallback()) }
        var bitmapPresented by remember { mutableStateOf(false) }
        var retryAvailable by remember { mutableStateOf(false) }
        var lastPresentedSurface by remember { mutableStateOf<Any?>(null) }
        val showTexture = gate.showTexture(active, slot.contentReady)
        val presentation = gate.presentationMode(active, slot.contentReady, bitmapPresented)
        androidx.compose.runtime.SideEffect { control.present(target, presentation) }
        if (!gate.bitmapOnly) {
            AndroidView(
                modifier = textureModifier,
                factory = { context ->
                    TextureView(context).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var texture: SurfaceTexture? = null
                            private var surface: Surface? = null
                            private var awaitingPaint = true

                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                if (width <= 0 || height <= 0 || gate.bitmapOnly || !control.owns(target, slot)) return
                                if (pool.snapshot.value.slots.none { it.sameWallPreview(slot) }) return
                                surface?.let { old ->
                                    gate = gate.detached(old)
                                    pool.detachSlotDirectSurface(slot.id, surface = old, releaseSurfaceAfterDetach = true)
                                }
                                texture = st
                                awaitingPaint = true
                                surface = null
                                val next = runCatching { Surface(st) }.getOrNull()
                                if (next != null && pool.attachSlotDirectSurface(slot.id, next, width, height,
                                        expectedDisplayId = slot.displayId)) {
                                    surface = next
                                    gate = gate.attached(next)
                                } else {
                                    next?.release()
                                    gate = gate.fallback()
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                if (width <= 0 || height <= 0 || gate.bitmapOnly || !control.owns(target, slot)) return
                                if (pool.snapshot.value.slots.none { it.sameWallPreview(slot) }) return
                                val owned = surface
                                if (owned == null) {
                                    onSurfaceTextureAvailable(st, width, height)
                                } else if (texture === st && owned === gate.owner) {
                                    awaitingPaint = true
                                    gate = gate.resized(owned)
                                    pool.resizeSlotDirectSurface(slot.id, width, height, expected = owned)
                                }
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                if (!awaitingPaint || texture !== st || !control.owns(target, slot)) return
                                val owned = surface ?: return
                                if (owned !== gate.owner || pool.snapshot.value.slots.none { it.sameWallPreview(slot) }) return
                                awaitingPaint = false
                                gate = gate.updated(owned)
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                if (texture !== st) return true
                                texture = null
                                val owned = surface ?: return true
                                surface = null
                                gate = gate.detached(owned)
                                // Let the GL thread release EGL and the owned Surface before releasing the queue.
                                val released = AtomicBoolean(false)
                                pool.detachSlotDirectSurface(slot.id, surface = owned, releaseSurfaceAfterDetach = true,
                                    onReleased = {
                                        Handler(Looper.getMainLooper()).postDelayed({
                                            if (released.compareAndSet(false, true)) runCatching { st.release() }
                                        }, 32L)
                                    })
                                return false
                            }
                        }
                    }
                },
            )
        }
        if (showTexture) {
            androidx.compose.runtime.SideEffect { lastPresentedSurface = gate.owner }
        } else {
            Box(textureModifier.background(Color(0xFF0A0C10)), contentAlignment = Alignment.Center) {
                SlotLiveBitmapLeaf(app, slot, Modifier.fillMaxSize()) { bitmapPresented = it }
                if (retryAvailable && !bitmapPresented && slot.contentReady) {
                    Surface(onClick = { control.reconnect(app, target) },
                        color = Color(0xF222365D), shape = CircleShape) {
                        val retry = when (LocalSolLanguage.current.code.substringBefore('-')) {
                            "ru" -> "Обновить экран"
                            else -> solTr("重新连接预览", "Reconnect preview")
                        }
                        Text(retry, Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            style = SolType.Micro.copy(fontSize = 12.sp), color = Color.White)
                    }
                }
            }
            LaunchedEffect(gate, slot.contentReady) {
                if (!slot.contentReady) return@LaunchedEffect
                if (lastPresentedSurface != null && lastPresentedSurface === gate.owner && binding?.value == false) {
                    // The display lost a previously presented binding. A different view may claim the
                    // same display, so a future true signal cannot revive this view's frozen texture.
                    lastPresentedSurface = null
                    gate = gate.fallback()
                    return@LaunchedEffect
                }
                delay(WallFrameGate.FIRST_PAINT_TIMEOUT_MS)
                if (control.owns(target, slot) && !gate.showTexture(binding?.value, slot.contentReady)) {
                    // Removing this AndroidView releases only its own Surface. The existing display and
                    // the other slots stay alive. No timer or periodic check remains on a healthy GPU path.
                    gate = gate.fallback()
                    retryAvailable = true
                }
            }
        }
        // This subtree is keyed by the current display, preview epoch and surface generation.
        // Only a presented GPU frame or a live CPU bitmap qualifies. Status copies never do.
        val presented = control.owns(target, slot) && gate.allowInput(active, slot.contentReady, bitmapPresented)
        if (presented) {
            SolFittedActionPointer(slot.displayId, slot.frameWidth, slot.frameHeight,
                slot.inputWidth, slot.inputHeight, textureModifier)
            ai.sol.next.bg.SkydiveHudOverlay(
                displayId = slot.displayId,
                contentWidth = slot.frameWidth,
                contentHeight = slot.frameHeight,
                inputWidth = slot.inputWidth,
                inputHeight = slot.inputHeight,
                modifier = textureModifier,
            )
        }
        presented
    }
}

@Composable
private fun VirtualScreenGridCard(
    cellHeight: androidx.compose.ui.unit.Dp,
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
    val isUnconnectedPlaceholder = slot.backendMode != "shell_vd" && !helperConnected && slot.resultSummary.isBlank()
    val displayAspect = remember(slot.frameWidth, slot.frameHeight) {
        val fw = slot.frameWidth.coerceAtLeast(1).toFloat()
        val fh = slot.frameHeight.coerceAtLeast(1).toFloat()
        // Keep natural portrait (9:20) and ultra-wide landscape (20:9 games) uncropped with tidy card bounds
        (fw / fh).coerceIn(0.44f, 2.28f)
    }

    val compact = slot.backendMode=="shell_vd" && (cellHeight<556.dp || displayAspect<.8f)
    val control = rememberWallControl(slot, compact)
    if (compact) {
        var menu by remember(control){mutableStateOf(false)}
        val open = if(isUnconnectedPlaceholder) onOpenConnectionSetup else onFocus
        val stateColor=slotStatusColor(slot,palette.isDark)
        Surface(Modifier.fillMaxWidth().height(cellHeight).clickable(onClick=open),
            shape=RoundedCornerShape(17.dp),color=palette.surface,
            border=BorderStroke(if(slot.humanTakeover)1.4.dp else .8.dp,if(slot.humanTakeover)palette.amber else palette.border)) {
            Column {
                Row(Modifier.fillMaxWidth().height(44.dp).padding(start=10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(stateColor))
                    Spacer(Modifier.width(6.dp))
                    Text(slot.title,Modifier.weight(1f),color=palette.ink,style=SolType.Label,maxLines=1,overflow=TextOverflow.Ellipsis)
                    Box {
                        val actionsLabel = wallPreviewText("此屏操作", "Screen actions", "Действия экрана")
                        androidx.compose.material3.IconButton(onClick={menu=true},modifier=Modifier.size(44.dp)
                            .testTag("wall-preview-menu-${slot.id}").semantics { contentDescription = actionsLabel }){
                            OrbitIcon(OrbitIconKind.MORE_HORIZ,palette.ink2,21.dp)
                        }
                        androidx.compose.material3.DropdownMenu(expanded=menu,onDismissRequest={menu=false},containerColor=palette.menuBg){
                            WallPreviewMenuItems(app, slot, control, palette) { menu = false }
                            @Composable fun option(label:String,action:()->Unit) {
                                androidx.compose.material3.DropdownMenuItem(text={Text(label, color = palette.ink)},onClick={menu=false;action()})
                            }
                            option(solTr("查看画面","View screen"),open)
                            option(if(slot.humanTakeover)solTr("交还","Hand back") else solTr("接管","Take over"),onToggleTakeover)
                            option(when {
                                slot.muted -> solTr("解除静音", "Unmute app")
                                slot.audioNotice == "failed" -> solTr("声音设置未确认 · 重试", "Audio unconfirmed · Retry")
                                slot.audioNotice == "shared" -> solTr("多屏共用声音", "Shared audio")
                                slot.audioNotice == "protected" -> solTr("手机声音优先 · 尝试静音", "Phone audio protected · Try mute")
                                else -> solTr("静音", "Mute app")
                            }, onToggleMute)
                            option(solTr("返回","Back"),onBack)
                            option(solTr("置顶","Pin first"),onPinFirst)
                            option(solTr("关闭此屏","Close display"),onClose)
                        }
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(start=6.dp,end=6.dp,bottom=7.dp)
                    .clip(RoundedCornerShape(10.dp)).background(palette.surfaceHigh),contentAlignment=Alignment.Center) {
                    val (w,h)=SolPipSizing.fittedFrameSize(slot.frameWidth.coerceAtLeast(1),slot.frameHeight.coerceAtLeast(1),maxWidth,maxHeight)
                    val side=maxWidth-w
                    val showSide=side>=56.dp && maxHeight>=116.dp
                    Box(Modifier.align(if(showSide)Alignment.CenterStart else Alignment.Center)
                        .size(w,h).clip(RoundedCornerShape(7.dp)),contentAlignment=Alignment.Center){
                        SlotPreview(app,slot,Modifier.fillMaxSize(),control,control.ticket)
                    }
                    if(showSide) Column(Modifier.align(Alignment.CenterEnd).width(side).padding(horizontal=2.dp),
                        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(3.dp)){
                        Text(solTr(slotStatusLabel(slot)),color=palette.ink2,style=SolType.Micro,maxLines=2,overflow=TextOverflow.Ellipsis)
                        androidx.compose.material3.IconButton(onClick=open,modifier=Modifier.size(42.dp)){
                            OrbitIcon(OrbitIconKind.EXPAND,palette.blue,19.dp)
                        }
                        Surface(onClick=onToggleTakeover,shape=RoundedCornerShape(12.dp),
                            color=if(slot.humanTakeover)palette.amberSoft else palette.blueContainer){
                            Box(Modifier.heightIn(min=40.dp).padding(horizontal=5.dp,vertical=4.dp),contentAlignment=Alignment.Center){
                                Text(if(slot.humanTakeover)solTr("交还","Hand back") else solTr("接管","Take over"),
                                    color=if(slot.humanTakeover)palette.amber else palette.onBlueContainer,
                                    style=SolType.Micro,maxLines=2,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
        return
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
                    WallPreviewMenuButton(app, slot, control, palette, Modifier.size(24.dp))
                    Surface(
                        onClick = onToggleMute,
                        shape = CircleShape,
                        color = if (slot.muted) palette.blueContainer else ed.segmentTrack,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(when {
                                slot.muted -> "🔇"
                                slot.audioNotice == "failed" -> "!"
                                else -> "🔊"
                            }, fontSize = 10.sp)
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
                SlotPreview(app, slot, Modifier.fillMaxSize(), control, control.ticket)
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
                            slot.isSecureProtected -> solTr("🔒 安全保护", "🔒 Protected")
                            slot.muted -> "${solTr(slotStatusLabel(slot))} · ${solTr("静音", "Muted")}"
                            slot.audioNotice == "failed" -> solTr("声音未确认", "Audio unconfirmed")
                            slot.audioNotice == "shared" -> solTr("多屏共用声音", "Shared audio")
                            else -> solTr(slotStatusLabel(slot))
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
                                slot.backendMode != "shell_vd" && !helperConnected -> solTr("连接", "Connect")
                                slot.humanTakeover -> solTr("交回", "Hand Back")
                                else -> solTr("接管", "Take Over")
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (slot.humanTakeover) Color(0xFF111827) else palette.ink,
                            maxLines = 1,
                            softWrap = false,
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
                                text = solTr("返回", "Back"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                                maxLines = 1,
                                softWrap = false,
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
                            text = solTr("操控", "Control"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/** The Codex task tab reuses the wall's GPU preview, touch mapping and takeover safeguards. */
@Composable
internal fun CodexSlotPreview(
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    palette: OrbitPalette,
    onPermissions: () -> Unit,
    modifier: Modifier,
) {
    val connected by app.bgHelper.connected.collectAsState()
    val control = rememberWallControl(slot, slot.frameWidth > slot.frameHeight)
    LiveSlotTouchCanvas(
        control = control,
        app = app,
        slot = slot,
        helperConnected = connected,
        cardBg = palette.surface,
        hairline = palette.hairline,
        palette = palette,
        onOpenConnectionSetup = onPermissions,
        onHandbackToSol = { app.vscreenPool.setHumanTakeover(slot.id, false, slot) },
        onMoveToMain = null,
        modifier = modifier,
    )
}

@Composable
private fun LiveSlotTouchCanvas(
    control: WallPreviewControl,
    app: SolNextApp,
    slot: SolMultiVirtualScreenPool.SlotView,
    helperConnected: Boolean,
    cardBg: Color,
    hairline: Color,
    palette: OrbitPalette,
    onOpenConnectionSetup: () -> Unit,
    onHandbackToSol: () -> Unit,
    onMoveToMain: (() -> Unit)?,
    onVirtualInputFieldFocused: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val personalTouch = ai.sol.next.os.rememberPersonalTouchCoordinates(app)
    val inputTicket = control.ticket
    val multiTouchFeedback = remember(inputTicket) { SolMultiTouchFeedbackState() }
    val contentW = slot.frameWidth.coerceAtLeast(1)
    val contentH = slot.frameHeight.coerceAtLeast(1)

    BoxWithConstraints(
        modifier = modifier.background(palette.surfaceHigh),
        contentAlignment = Alignment.Center,
    ) {
        val (fitW, fitH) = SolPipSizing.fittedFrameSize(contentW, contentH, maxWidth, maxHeight)
        val frameBounds = Modifier.size(fitW, fitH)
        val presented = SlotPreview(app, slot, frameBounds, control, inputTicket)
        val latestOpenSetup by rememberUpdatedState(onOpenConnectionSetup)
        val isInteractiveShellVd = presented && helperConnected && slot.contentReady &&
            !slot.isSecureProtected && slot.backendMode == "shell_vd"
        // Keep the preview alive across normal updates. A gesture owns exactly one
        // manual control generation, even when the first DOWN initiated takeover.
        val shown by rememberUpdatedState(slot)
        val gesture = remember(inputTicket, personalTouch.key) { WallSlotGesture() }
        fun release(target: SolMultiVirtualScreenPool.SlotView) {
            app.vscreenPool.releaseSlotLiveTouch(target.id, target)
        }
        fun releaseTouches() {
            multiTouchFeedback.clearAll()
            gesture.clear(::release)
        }
        if (isInteractiveShellVd) DisposableEffect(gesture) {
            onDispose { releaseTouches() }
        }
        // First fit the entire upright buffer. The input viewport can be letterboxed inside it
        // on rotated displays, so map touches a second time using the actual input dimensions.
        Box(
            modifier = frameBounds.onGloballyPositioned { personalTouch.layout = it }.then(
                    when {
                        isInteractiveShellVd -> {
                            Modifier.pointerInput(inputTicket, personalTouch.key) {
                                runUniversalLiveMultiTouch(
                                    coroutineScope = scope,
                                    imageWidth = { slot.inputWidth },
                                    imageHeight = { slot.inputHeight },
                                    feedbackState = multiTouchFeedback,
                                    onCommitMultiTouch = { ids, xs, ys, states, count ->
                                        val snapshot = app.vscreenPool.snapshot.value
                                        val live = if (control.owns(inputTicket, shown) && snapshot.focusedSlotId == shown.id)
                                            snapshot.slots.firstOrNull { it.sameWallPreview(shown) } else null
                                        gesture.offer(shown, live, states, submit = { expected ->
                                            app.vscreenPool.queueSlotTouch(expected.id, ids, xs, ys, states, count, expected)
                                        }, release = ::release)
                                    },
                                    onReleaseAll = { releaseTouches() },
                                    correctDown = personalTouch::correctDown,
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
                modifier = frameBounds,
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
                        text = solTr("人工接管中 · 点此交回 Sol", "Takeover active · Tap to hand back to Sol"),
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
                        text = solTr("🔒 受安全保护（如验证码/支付页）", "🔒 Protected Screen (OTP / Payment)"),
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = Color(0xFFFDE68A),
                    )
                    Text(
                        text = if (onMoveToMain == null) solTr("系统已阻止显示此页面，任务不会转到主屏。", "Android blocked this view. The task stays on the virtual screen.")
                            else solTr("系统禁止虚拟屏录制敏感窗口，请移至主屏继续操作。", "Android blocks capturing secure screens. Move to main display to continue."),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = Color(0xFFE2E8F0),
                    )
                    if (onMoveToMain != null) Surface(
                        onClick = onMoveToMain,
                        shape = CircleShape,
                        color = Color(0xFFF59E0B),
                    ) {
                        Text(
                            text = solTr("立即移至主屏操作", "Move to Main Display"),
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
                    text = if (WirelessPairingGuide.canPair(Build.VERSION.SDK_INT))
                        solTr("轻触连接无线调试虚拟屏助手", "Tap to Connect Wireless ADB Helper")
                    else Message.CONNECTION_OPTIONS.text(LocalSolLanguage.current.code),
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
                    text = solTr("多虚拟屏 · $slotCount 屏", "Multi-Screen · $slotCount"),
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = ed.obsidianFg,
                    maxLines = 1,
                    softWrap = false,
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
