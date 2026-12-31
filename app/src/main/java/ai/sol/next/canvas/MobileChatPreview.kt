// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.os.MobilePermissionEntry
import ai.sol.next.os.MobilePermissionInventory
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import ai.sol.next.canvas.orbit.mobilePermissionLabel
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import ai.sol.next.i18n.solTr
import ai.sol.next.bg.SolDualDisplayDriver.PreviewSource
import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.canStopTask
import ai.sol.next.bg.idleForNewTask
import ai.sol.next.bg.matchesTarget
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.overviewStatus
import ai.sol.next.canvas.orbit.overviewTitle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import ai.sol.next.bridge.MobileComputerUseShare
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Null slot identifies the session's own off-screen display. Never accept the physical display. */
internal data class MobileScreen(val displayId: Int, val slotId: String?, val busy: Boolean) {
    val key get() = "${slotId.orEmpty()}@$displayId"
}

// Pairing can provision an idle display before there is a conversation.
// It must not replace the new-chat home or suppress the community feed.
internal fun showChatPreview(
    screens: List<MobileScreen>, path: String, tasks: Boolean, live: Boolean,
): Boolean = !tasks && screens.isNotEmpty() &&
    (live || screens.any { it.busy } || (path.isNotBlank() && path != "/"))

internal fun mobileScreenChoices(mainId: Int?, mainBusy: Boolean, pool: PoolSnapshot): List<MobileScreen> {
    val screens = mutableListOf<MobileScreen>()
    if (mainId != null && mainId > 0) screens.add(MobileScreen(mainId, null, mainBusy))
    for (slot in pool.slots) {
        if (slot.backendMode != "shell_vd" || slot.displayId <= 0 || screens.any { it.displayId == slot.displayId }) continue
        screens.add(MobileScreen(slot.displayId, slot.id, slot.taskActive || slot.status == "running"))
    }
    return screens
}

// Apply this before combine. A frame or log tick must not rebuild every screen
// choice on the UI dispatcher. A reordered or replaced display passes immediately.
internal fun sameChatScreenInputs(a: PoolSnapshot, b: PoolSnapshot): Boolean =
    a.slots.size == b.slots.size && a.slots.indices.all { i ->
        val old = a.slots[i]
        val next = b.slots[i]
        old.id == next.id && old.displayId == next.displayId && old.backendMode == next.backendMode &&
            (old.taskActive || old.status == "running") == (next.taskActive || next.status == "running")
    }

internal fun chooseChatScreen(screens: List<MobileScreen>, pinned: String?, lastTaskSlot: String?): MobileScreen? =
    screens.find { it.key == pinned }
        ?: screens.find { it.busy && it.slotId == null }
        ?: screens.find { it.busy && it.slotId == lastTaskSlot }
        ?: screens.find { it.busy }
        ?: screens.find { it.slotId == lastTaskSlot }
        ?: screens.firstOrNull()

internal fun resolveRevealScreen(
    screens: List<MobileScreen>,
    revealEvent: Pair<Long, String>?,
    lastHandledSeq: Long,
): Pair<Long, MobileScreen>? {
    val event = revealEvent ?: return null
    if (event.first <= lastHandledSeq) return null
    val matched = screens.find { it.slotId == event.second } ?: return null
    return event.first to matched
}

internal fun MobileScreen.chatSlot(snapshot: PoolSnapshot): SlotView? = snapshot.slots.find {
    it.id == slotId && it.displayId == displayId && displayId > 0 && it.backendMode == "shell_vd"
}

internal fun SlotView.previewControls(): SlotView =
    copy(frameVersion = 0, logVersion = 0, updatedAtMs = 0,
        lastStep = "", resultSummary = "", statusBanner = "")

// Equivalent to comparing previewControls() copies. Keep the raw snapshots on
// the flow side and only materialize a new controls object for a real change.
internal fun sameChatPreviewControls(a: SlotView?, b: SlotView?): Boolean =
    a === b || (a != null && b != null && a.matchesTarget(b) && a.index == b.index &&
        a.backendMode == b.backendMode && a.title == b.title && a.appPkg == b.appPkg &&
        a.frameWidth == b.frameWidth && a.frameHeight == b.frameHeight &&
        a.inputWidth == b.inputWidth && a.inputHeight == b.inputHeight &&
        a.isSecureProtected == b.isSecureProtected && a.contentReady == b.contentReady &&
        a.muted == b.muted && a.audioNotice == b.audioNotice && a.taskActive == b.taskActive &&
        a.acceptsGuidance == b.acceptsGuidance && a.waitingForConfirmation == b.waitingForConfirmation)

// A lost preview can leave its worker waiting for reconnection. A worker-only
// slot that has never owned a virtual display has no preview generation.
private fun SlotView.isChatStopTarget(): Boolean =
    canStopTask(this) && ((backendMode == "shell_vd" && displayId > 0) ||
        (backendMode == "worker_screen" && displayId < 0 && previewEpoch > 0))

internal fun mobileStopTargets(snapshot: PoolSnapshot): List<SlotView> = snapshot.slots.filter { it.isChatStopTarget() }

internal fun sameChatStopInputs(a: PoolSnapshot, b: PoolSnapshot): Boolean =
    a.slots.size == b.slots.size && a.slots.indices.all { i ->
        val old = a.slots[i]
        val next = b.slots[i]
        if (old.isChatStopTarget()) next.isChatStopTarget() && old.index == next.index && next.canStopTask(old)
        else !next.isChatStopTarget()
    }

internal fun sameStopTargets(a: List<SlotView>, b: List<SlotView>): Boolean =
    a.size == b.size && a.indices.all { i -> a[i].index == b[i].index && b[i].canStopTask(a[i]) }

@Composable
internal fun rememberMobileStops(app: SolNextApp): List<SlotView> {
    val pool = app.vscreenPool
    val changes = remember(pool) {
        pool.snapshot.distinctUntilChanged(::sameChatStopInputs)
            .map(::mobileStopTargets).distinctUntilChanged(::sameStopTargets)
    }
    return changes.collectAsState(initial = remember(pool) { mobileStopTargets(pool.snapshot.value) }).value
}

// A live service connection supersedes a snapshot of the settings switch.
// Do not count the binding grace period as a failure.
internal fun missingMobilePermissions(
    entries: List<MobilePermissionEntry>,
    accessibility: AccessibilityHealth,
): List<String> = buildList {
    if (accessibility == AccessibilityHealth.OFF || accessibility == AccessibilityHealth.DISCONNECTED ||
        (accessibility == AccessibilityHealth.CHECKING && entries.any { it.id == "a11y" && !it.granted })
    ) add("a11y")
    entries.forEach {
        if (it.id != "a11y" && (!it.granted || it.partial) && it.id !in this) add(it.id)
    }
}

// One compact reminder in the existing frame. Returning from Settings refreshes
// the list. Text edits, keyboard frames and streaming deltas never poll Android.
@Composable
internal fun MobileChatFrame(
    app: SolNextApp, palette: OrbitPalette, background: Color, showStops: Boolean, showAccessibility: Boolean,
    permissionTick: Int, onReviewPermissions: () -> Unit,
    receiptOwner: String?, receiptThread: String?,
    content: @Composable BoxScope.() -> Unit,
) {
    val targets = if (showStops) rememberMobileStops(app) else emptyList()
    val permissionGuard by app.permissionGuardian.state.collectAsState()
    val helperConnected by app.bgHelper.connected.collectAsState()
    val autoSetupRev by ai.sol.next.os.SolRomAdapter.minimalSetupRevision.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle == Lifecycle.State.RESUMED && showAccessibility
    var inventory by remember(app) { mutableStateOf<List<MobilePermissionEntry>>(emptyList()) }
    var failed by remember(app) { mutableStateOf(false) }
    LaunchedEffect(app, resumed, permissionTick, helperConnected, autoSetupRev) {
        if (!resumed) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { runCatching { MobilePermissionInventory.inspect(app) } }
        result.getOrNull()?.let { inventory = it }
        failed = result.isFailure
    }
    val health = permissionGuard.accessibilityHealth
    val missing = remember(inventory, health) { missingMobilePermissions(inventory, health) }
    val needsSetup = showAccessibility && (failed || missing.isNotEmpty())
    val receipt = if (receiptOwner != null && receiptThread != null) key(receiptOwner, receiptThread) {
        val revision by app.matchReceipts.revision.collectAsState()
        var entry by remember { mutableStateOf<ai.sol.next.bridge.MobileMatchReceipts.Entry?>(null) }
        LaunchedEffect(revision) {
            entry = withContext(Dispatchers.IO) { app.matchReceipts.latest(receiptOwner, receiptThread) }
        }
        entry
    } else null
    val inset = if (targets.isEmpty() && !needsSetup && receipt == null) Modifier
        else Modifier.statusBarsPadding().displayCutoutPadding()
    Column(Modifier.fillMaxSize().background(background).then(inset)) {
        if (needsSetup) {
            val isCodexMobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
            val access = missing.firstOrNull() == "a11y"
            val total = missing.size
            val label = if (!failed && !access) mobilePermissionLabel(missing.first()) else ""
            val summary = when {
                isCodexMobile && !helperConnected -> solTr(
                    "连接本机助手，同步无障碍和其他权限",
                    "Connect the local helper to sync Accessibility and other permissions",
                )
                isCodexMobile && helperConnected && !failed && total > 0 -> solTr(
                    "本机助手在线 · 还有 %d 项权限待同步",
                    "Local helper online · %d permissions pending sync",
                ).replace("%d", total.toString())
                access && health == AccessibilityHealth.DISCONNECTED ->
                    solTr("无障碍服务已断开，请重新连接", "Accessibility disconnected. Reconnect in Settings.")
                access -> solTr("开启无障碍服务，可自动配对并极速驱动虚拟屏", "Enable Accessibility for auto-pairing and fast virtual-screen control")
                failed -> solTr("请核对手机权限", "Review device permissions")
                total == 1 -> solTr("还有 1 项权限待授权 · %s", "1 permission pending · %s").replace("%s", label)
                else -> solTr("还有 %d 项权限待授权 · %s 等", "%d permissions pending, including %s")
                    .replace("%d", total.toString())
                    .replace("%s", label)
            }
            val bannerBg = when {
                isCodexMobile && !helperConnected -> palette.blueContainer
                access -> palette.redSoft
                else -> palette.surfaceHigh
            }
            val bannerFg = if (isCodexMobile && !helperConnected) palette.onBlueContainer else palette.ink
            val actionLabel = when {
                isCodexMobile && !helperConnected -> solTr("去配置", "Set up")
                isCodexMobile && helperConnected -> solTr("自动配齐", "Auto-fix")
                else -> solTr("去设置", "Settings")
            }
            Row(Modifier.fillMaxWidth().background(bannerBg)
                .testTag(if (access) "accessibility-health-banner" else "mobile-permission-reminder")
                .clickable(role = Role.Button, onClick = onReviewPermissions)
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(summary, Modifier.weight(1f), color = bannerFg, fontSize = 13.sp,
                    lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(actionLabel, color = palette.blue, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            }
        }
        if (targets.isNotEmpty()) MobileScreenStops(app, palette, targets, Modifier.padding(horizontal = 10.dp))
        if (receipt != null) key(receiptOwner, receiptThread, receipt.turn) {
            MatchReceiptBanner(receipt, palette)
        }
        Box(Modifier.weight(1f).fillMaxWidth(), content = content)
    }
}

@Composable
private fun MatchReceiptBanner(receipt: ai.sol.next.bridge.MobileMatchReceipts.Entry, palette: OrbitPalette) {
    var expanded by remember { mutableStateOf(false) }
    val label = if (receipt.finished) solTr("本机回执 · 对局已结束", "Device receipt · Game ended")
        else solTr("本机回执 · 对局未完成", "Device receipt · Game incomplete")
    val at = remember(receipt.time) {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            .format(java.util.Date(receipt.time))
    }
    Row(Modifier.fillMaxWidth().background(if (receipt.finished) palette.surfaceHigh else palette.redSoft)
        .testTag("mobile-match-receipt").clickable(role = Role.Button) { expanded = true }
        .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = palette.ink, fontSize = 14.sp, lineHeight = 18.sp)
        Text(solTr("查看记录", "Details"), color = palette.blue, fontSize = 14.sp)
    }
    if (expanded) AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(at, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(8.dp))
                Text(receipt.detail)
            }
        },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text(solTr("关闭", "Close")) } },
    )
}

@Composable
internal fun MobileScreenStops(
    app: SolNextApp, palette: OrbitPalette, targets: List<SlotView>, modifier: Modifier = Modifier,
) {
    if (targets.isEmpty()) return
    val activeLang = LocalSolLanguage.current
    val single = targets.size == 1
    val hint = solTr("停止回复不会停止虚拟屏任务", "Stopping the reply will not stop virtual-screen tasks")
    Column(modifier.fillMaxWidth().testTag("mobile-screen-stops")) {
        if (!single) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(hint, Modifier.weight(1f), color = palette.ink2, fontSize = 12.sp, lineHeight = 16.sp)
            MobileVoiceControls(app, palette, targets, header = true, language = activeLang)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (single) Text(hint, Modifier.weight(1f), color = palette.ink2, fontSize = 12.sp, lineHeight = 16.sp)
            if (single) MobileVoiceControls(app, palette, targets, header = true, language = activeLang)
            // Drop a gesture that spans two jobs, even for repeated identical instructions.
            val stopSlotDesc = solTr("停止虚拟屏任务", "Stop virtual-screen task")
            for (slot in targets) key(slot.id, slot.displayId, slot.previewEpoch, slot.controlEpoch, slot.task, slot.status) {
                val width = if (single) Modifier else Modifier.weight(1f)
                val shape = RoundedCornerShape(10.dp)
                Box(width.heightIn(min = 44.dp).testTag("sol-stop-screen-${slot.index}")
                    .semantics { contentDescription = "$stopSlotDesc ${slot.index}" }
                    .clip(shape).clickable(role = Role.Button) {
                        // The pool checks display, job and takeover generations again under its lock.
                        app.appScope.launch(Dispatchers.IO) {
                            val (ok, message) = app.vscreenPool.stopSlotTask(slot.id, slot)
                            if (!ok) withContext(Dispatchers.Main) {
                                Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }, contentAlignment = Alignment.Center) {
                    Text(if (single) "${solTr("停止", "Stop")} #${slot.index}" else "${solTr("停", "Stop")} #${slot.index}",
                        Modifier.background(palette.redSoft, shape)
                            .padding(horizontal = if (single) 10.dp else 3.dp, vertical = 7.dp),
                        color = palette.red, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 17.sp)
                }
            }
        }
    }
}

// A local projection can activate the session without ever constructing the main
// driver. Keep its first read of persisted navigation caches off the UI thread.
private suspend fun SolNextApp.previewDriver() = withContext(Dispatchers.IO) { dualDriver }

// The display and its task can outlive the chat, including an Activity recreation. The
// process owns one main driver; a UI request is valid only for that exact display lifetime.
private object MobileMainCapture {
    class Request(val source: PreviewSource, val expanded: Boolean)
    private data class Demand(val source: PreviewSource?, val frames: Boolean, val interactive: Boolean)
    val request = MutableStateFlow<Request?>(null)
    private var observer: Job? = null

    @Synchronized fun observe(app: SolNextApp) {
        if (observer?.isActive == true) return
        observer = app.appScope.launch(Dispatchers.Main) {
            val session = app.session
            awaitMobilePreviewActivation(session.virtualDisplayActive)
            val driver = app.previewDriver()
            val running = session.liveTurn.map { it?.active == true && !it.conversational }.distinctUntilChanged()
            var interactive = false
            combine(driver.virtualPreviewSource, session.virtualDisplayActive, session.appInForeground,
                running, request) { source, active, foreground, busy, ui ->
                val shown = source != null && active && foreground && ui?.source === source
                Demand(source, busy || shown, shown && ui?.expanded == true)
            }.distinctUntilChanged().collect { demand ->
                if (demand.source == null || driver.virtualPreviewSource.value !== demand.source) return@collect
                // setInteractive(true) also makes the preview visible. Avoid a second bitmap
                // publication when expanding, and keep full agent sampling even without a UI.
                if (demand.interactive || interactive) driver.setVirtualPhoneInteractive(demand.interactive)
                if (!demand.interactive && (!interactive || !demand.frames)) {
                    driver.setVirtualPreviewHidden(!demand.frames)
                }
                interactive = demand.interactive
            }
        }
    }
}

@Composable
internal fun MobileMainPreviewRequest(source: PreviewSource?, expanded: Boolean, hidden: Boolean) {
    if (source == null || hidden) return
    DisposableEffect(source, expanded) {
        val owner = MobileMainCapture.Request(source, expanded)
        MobileMainCapture.request.value = owner
        onDispose { MobileMainCapture.request.compareAndSet(owner, null) }
    }
}

/** Keep frames, progress text and task logs out of the WebView host's recompositions. */
@Composable
internal fun rememberMobileScreens(app: SolNextApp): List<MobileScreen> {
    LaunchedEffect(app) { MobileMainCapture.observe(app) }
    val changes = remember(app) {
        val main = mobileMainDisplayIds(app.session.virtualDisplayActive) {
            val driver = app.previewDriver()
            combine(app.session.virtualDisplayActive, driver.virtualPreviewSource,
                app.localVirtualScreen.state) { active, source, local ->
                if (active) source?.displayId ?: local.displayId.takeIf { local.isTrueOffscreen } else null
            }
        }
        val busy = app.session.liveTurn.map { it?.active == true && !it.conversational }.distinctUntilChanged()
        val displays = app.vscreenPool.snapshot.distinctUntilChanged(::sameChatScreenInputs)
        combine(main, busy, displays, ::mobileScreenChoices).distinctUntilChanged()
    }
    return changes.collectAsState(initial = emptyList()).value
}

// Only our first touch can legitimately change the control epoch within this gesture.
internal fun SlotView.isSamePipGesture(start: SlotView): Boolean =
    id == start.id && displayId == start.displayId && previewEpoch == start.previewEpoch &&
        displayId > 0 && backendMode == "shell_vd" && task == start.task && appPkg == start.appPkg &&
        inputWidth == start.inputWidth && inputHeight == start.inputHeight &&
        frameWidth == start.frameWidth && frameHeight == start.frameHeight && !isSecureProtected &&
        contentReady && ((controlEpoch == start.controlEpoch && humanTakeover == start.humanTakeover && status == start.status) ||
        (!start.humanTakeover && humanTakeover && controlEpoch == start.controlEpoch + 1 && status == "human_takeover"))

/**
 * rememberUpdatedState can change the visible slot between DOWN and UP. Retain the actual
 * DOWN target and never adopt another display, task or control lease mid-gesture.
 */
internal class PipSlotGesture {
    enum class Result { QUEUED, REJECTED, INTERRUPTED, DROPPED }
    private var start: SlotView? = null
    private var blocked = false

    // A changed window or size invalidates MOVE/UP but still needs ACTION_CANCEL for
    // any held pointers on the same lease. Do not cancel a replacement controller.
    fun canCancel(live: SlotView?): Boolean {
        val origin = start ?: return false
        return live != null && live.humanTakeover && live.id == origin.id &&
            live.displayId == origin.displayId && live.previewEpoch == origin.previewEpoch &&
            live.controlEpoch == (if (origin.humanTakeover) origin.controlEpoch else origin.controlEpoch + 1)
    }

    fun clear() {
        start = null
        blocked = false
    }

    fun offer(
        shown: SlotView, live: SlotView?, displayedShare: MobileComputerUseShare.State?,
        liveShare: MobileComputerUseShare.State?, states: IntArray,
        submit: (SlotView) -> Boolean, stopMirror: (MobileComputerUseShare.State) -> Unit,
    ): Result {
        val finished = states.all { it == SOL_MULTI_TOUCH_UP || it == SOL_MULTI_TOUCH_CANCEL }
        val initial = start == null
        val origin = start ?: shown
        val sameTarget = live != null && origin.contentReady && !origin.isSecureProtected &&
            live.isSamePipGesture(origin) &&
            (if (initial) states.any { it == SOL_MULTI_TOUCH_DOWN } && live.controlEpoch == shown.controlEpoch
                else live.humanTakeover)
        val owner = liveShare?.takeIf { it.slot.id == origin.id && it.slot.displayId == origin.displayId }
        val available = if (initial) owner === displayedShare &&
            (owner == null || (owner.mirror && owner.retainsSlot(live))) else owner == null
        val result = when {
            blocked -> Result.DROPPED
            !sameTarget || !available || !submit(live) -> {
                blocked = true
                if (initial) Result.REJECTED else Result.INTERRUPTED
            }
            else -> {
                // Queue the original DOWN synchronously, never wait for the share teardown
                // and synthesize a tap afterwards. The pool claims manual control with an
                // exact epoch check. Any concurrently acquired computer lease rejects it.
                if (initial) {
                    start = origin
                    if (owner != null) stopMirror(owner)
                }
                Result.QUEUED
            }
        }
        if (finished) clear()
        return result
    }
}

internal class ChatPip(
    val displayId: Int,
    val slot: State<SlotView?>?,
    val expanded: Boolean,
    val hidden: Boolean,
    val corner: MutableState<SolPipPhysics.Corner>,
    val expand: (Boolean) -> Unit,
    val hide: (Boolean) -> Unit,
    val next: (() -> Unit)?,
    val share: (() -> Unit)?,
    val session: MobileComputerUseShare.State?,
) {
    val sharing: Boolean get() = session != null
}

/**
 * Idle virtual displays often outlive their task. A compact control must still let the
 * operator open the last screen. Only an explicit dismissal revokes the preview binding.
 */
internal fun compactChatPreview(
    dismissed: Boolean,
    expanded: Boolean,
    reopened: Boolean,
    screenBusy: Boolean,
    recentScreen: Boolean,
    sharing: Boolean,
    voice: Boolean,
    takeover: Boolean,
    awaitingUser: Boolean,
): Boolean = dismissed || !(expanded || reopened || screenBusy || recentScreen ||
    sharing || voice || takeover || awaitingUser)

// A replayed StateFlow value on chat entry is not a request to reopen the previous task.
internal fun holdChatReveal(seq: Long, entrySeq: Long?, busy: Boolean, voice: Boolean) =
    seq != entrySeq || busy || voice

/** Sibling of the inset WebView. The original overlay accounts for the bars and IME once. */
@Composable
internal fun MobileChatPreview(
    app: SolNextApp, screens: List<MobileScreen>, preferred: String?, space: ChatPreviewBounds, visible: Boolean,
    shareOwner: String?, chatPath: String,
    revealEvent: Pair<Long, String>? = null,
    cliBusy: Boolean = false, voiceActive: Boolean = false,
) {
    var pinned by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable(chatPath) { mutableStateOf(false) }
    var hidden by rememberSaveable { mutableStateOf(false) }
    var activeKey by remember(chatPath) { mutableStateOf<String?>(null) }
    val entrySeq = remember { revealEvent?.first }
    var lastRevealSeq by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(revealEvent, screens) {
        val resolved = resolveRevealScreen(screens, revealEvent, lastRevealSeq) ?: return@LaunchedEffect
        lastRevealSeq = resolved.first
        if (!holdChatReveal(resolved.first, entrySeq, resolved.second.busy, voiceActive)) return@LaunchedEffect
        if (pinned != null && pinned != resolved.second.key && !voiceActive) return@LaunchedEffect
        if (voiceActive) pinned = null
        activeKey = resolved.second.key
        hidden = false
    }
    val foreground by app.session.appInForeground.collectAsState()
    val target = conversationPreviewTarget(screens, pinned, preferred) ?: return
    // The IME and a replacement composer can temporarily leave too little
    // space for the surface. Retain only its snapped corner, never the old
    // frame, pixel offset, gesture, sharing grant or display callbacks.
    val restingCorner = rememberSaveable(chatPath, target.key, target.displayId) {
        mutableStateOf(SolPipPhysics.DEFAULT_CORNER)
    }
    var reopenedKey by rememberSaveable(chatPath) { mutableStateOf<String?>(null) }
    // One CLI turn can alternate dozens of running/idle notifications. Hold the
    // card through those gaps, but a plain text turn must not open an idle screen.
    LaunchedEffect(chatPath, target.key, target.busy, activeKey, cliBusy) {
        if (target.busy) activeKey = target.key
        else if (!cliBusy && activeKey != null) {
            kotlinx.coroutines.delay(650L)
            activeKey = null
        }
    }
    LaunchedEffect(target.key) {
        if (pinned != null && pinned != target.key) {
            pinned = null
            expanded = false
            hidden = false
        }
    }
    if (!visible || !foreground) return
    val sharedState by app.computerUseShare.state.collectAsState()
    val thread = mobileShareThread(chatPath)
    val conversation = remember(shareOwner, thread) {
        if (shareOwner != null && thread != null) ai.sol.next.bg.MobileScreenOwner(shareOwner, thread) else null
    }
    fun available(screen: MobileScreen) = screen.slotId == null ||
        app.vscreenPool.availableToConversation(screen.slotId, conversation)
    val active = sharedState?.takeIf {
        shareOwner != null && it.belongsTo(shareOwner, thread) &&
            it.slot.id == target.slotId && it.slot.displayId == target.displayId
    }
    // Sending a message replaces the WebView editor. Its bounds can be absent
    // for a few frames while the same chat, display and consent remain live.
    // Keep revocation tied to the actual session, independent of that layout.
    DisposableEffect(app, active) {
        onDispose { if (active != null) app.computerUseShare.stop(active) }
    }
    if (!space.available && active == null) return
    val startChatHint = solTr("请先在此聊天发送一条消息，再共享虚拟屏。", "Send a message in this chat before sharing the virtual screen.")
    val idleHint = solTr("请选用已打开应用的空闲虚拟屏，并先结束接管。", "Choose an idle virtual screen with an open app and end manual control first.")
    val failedHint = solTr("未能共享。请检查无障碍、虚拟屏助手及当前应用是否允许共享。", "Could not share. Check Accessibility, the screen helper and whether this app allows sharing.")
    var picker by remember(target.key) { mutableStateOf(false) }
    val slot = if (target.slotId == null) null else {
        val changes = remember(app, target.key) {
            app.vscreenPool.snapshot.map { target.chatSlot(it) }
                .distinctUntilChanged(::sameChatPreviewControls).map { it?.previewControls() }
        }
        key(target.key) {
            val initial = remember(app) { target.chatSlot(app.vscreenPool.snapshot.value)?.previewControls() }
            // Read this state at the mounted card, inside the measured preview.
            changes.collectAsState(initial = initial)
        }
    }
    // Being visible only nominates a target. No capture or request starts until
    // the CLI chooses its first screen read for this exact foreground thread.
    val shown = slot?.value
    if (!hidden && thread != null && shareOwner != null && shown != null &&
        shown.displayId > 0 && shown.contentReady && !shown.isSecureProtected) {
        DisposableEffect(app, shareOwner, thread, shown.id, shown.displayId, shown.previewEpoch, shown.appPkg) {
            if (!available(target)) return@DisposableEffect onDispose {}
            val binding = app.computerUseShare.mountPreview(MobileComputerUseShare.Preview(
                shareOwner, thread, shown.id, shown.displayId, shown.previewEpoch, shown.appPkg))
            onDispose { binding.close() }
        }
    }
    val position = screens.indexOf(target)
    fun select(next: MobileScreen) {
        picker = false
        if (!available(next)) return
        if (next.slotId != null && next.chatSlot(app.vscreenPool.snapshot.value) == null) return
        if (next.key != target.key && active != null) app.computerUseShare.stop(active)
        reopenedKey = next.key
        pinned = next.key
        hidden = false
    }
    val compact = compactChatPreview(
        dismissed = hidden, expanded = expanded, reopened = reopenedKey == target.key,
        screenBusy = target.busy || shown?.taskActive == true,
        recentScreen = activeKey == target.key, sharing = active != null, voice = voiceActive,
        takeover = shown?.humanTakeover == true, awaitingUser = shown?.waitingForConfirmation == true,
    )
    // Geometry is measured below, independently of task identity and input callbacks.
    val controls = remember(app, target, slot, expanded, compact, restingCorner, screens, shareOwner, active, thread, chatPath, startChatHint, idleHint, failedHint) {
        ChatPip(target.displayId, slot, expanded, compact, restingCorner,
            expand = {
                expanded = it
                reopenedKey = target.key
                if (it) { pinned = target.key; hidden = false }
            },
            hide = {
                if (it && active != null) app.computerUseShare.stop(active)
                hidden = it
                reopenedKey = if (it) null else target.key
                expanded = false
            },
            next = if (screens.size < 2) null else ({
                if (screens.size == 2) select(screens[(position + 1) % screens.size])
                else picker = true
            }),
            share = if (target.slotId == null || shareOwner == null) null else ({
                val current = target.chatSlot(app.vscreenPool.snapshot.value)
                when {
                    active != null -> { app.computerUseShare.stop(active) }
                    thread == null -> Toast.makeText(app, startChatHint, Toast.LENGTH_LONG).show()
                    current == null || !available(target) || !current.idleForNewTask() || !current.contentReady || current.appPkg.isBlank() ->
                        Toast.makeText(app, idleHint, Toast.LENGTH_LONG).show()
                    else -> if (!app.computerUseShare.startPreferred(shareOwner, thread, current))
                        Toast.makeText(app, failedHint, Toast.LENGTH_LONG).show()
                }
            }),
            session = active,
        )
    }
    // Keep the selected screen across transient menus without leaving a
    // preview surface on top of a browser, native modal or a replacement task.
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().testTag("sol-chat-preview")) {
        val system = WindowInsets.statusBars.union(WindowInsets.navigationBars)
            .union(WindowInsets.ime).union(WindowInsets.displayCutout)
        val height = (constraints.maxHeight - system.getTop(density) - system.getBottom(density)).coerceAtLeast(0)
        val area = space.area
        val top = height * area.top
        val bottom = height * (1f - area.bottom)
        if (!area.available || height - top - bottom < with(density) { 94.dp.toPx() }) {
            if (active != null) {
                // Do not leave an invisible grant behind a persistent modal.
                // A new layout cancels this timer, explicit hide/navigation never waits.
                LaunchedEffect(active) {
                    kotlinx.coroutines.delay(1_000L)
                    app.computerUseShare.stop(active)
                }
                androidx.compose.material3.Button(
                    onClick = { app.computerUseShare.stop(active) },
                    modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding()
                        .padding(8.dp).testTag("sol-chat-transient-stop"),
                ) { Text(solTr("停止共享", "Stop sharing")) }
            }
            return@BoxWithConstraints
        }
        key(target.key) {
            VirtualPhoneOverlayContent(app, top, bottom, chat = controls)
        }
        if (picker && screens.size > 1) {
            ChatScreenPicker(app, screens, target, ::select) { picker = false }
        }
    }
}

/** Trust only a named chat reported by the private PhonePort, never the first tool caller. */
internal fun mobileShareThread(chatPath: String): String? =
    mobileChatPath(chatPath).substringAfter("/thread/", "").takeIf { it.length in 1..128 }

/** Choose a destination without mounting every preview on the chat screen. */
@Composable
private fun ChatScreenPicker(
    app: SolNextApp, screens: List<MobileScreen>, current: MobileScreen,
    select: (MobileScreen) -> Unit, dismiss: () -> Unit,
) {
    val activeLang = LocalSolLanguage.current
    val screenWord = solTr("屏", "Screen")
    val mainScreenLabel = solTr("主虚拟屏", "Main virtual screen")
    val runningLabel = solTr("运行中", "Running")
    val idleLabel = solTr("待命", "Idle")
    AlertDialog(
        onDismissRequest = dismiss, title = { Text(solTr("切换虚拟屏", "Switch virtual screen")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()) {
                for (screen in screens) key(screen.key) {
                    val label = if (screen.slotId == null) {
                        mainScreenLabel to if (screen.busy) runningLabel else idleLabel
                    } else {
                        fun describe(snapshot: PoolSnapshot) = screen.chatSlot(snapshot)?.let {
                            "$screenWord ${it.index} · ${SolLabels.show(it.overviewStatus())}" to it.overviewTitle()
                        }
                        val state = remember(app, activeLang) { app.vscreenPool.snapshot.map(::describe).distinctUntilChanged() }
                        val initial = remember(app, activeLang) { describe(app.vscreenPool.snapshot.value) }
                        state.collectAsState(initial).value
                    }
                    if (label != null) {
                        val selected = screen.key == current.key
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .testTag("sol-pip-select-${screen.slotId ?: "main"}")
                            .selectable(selected, role = Role.RadioButton) { select(screen) }.padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(label.first, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(label.second, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(solTr("取消", "Cancel")) } },
    )
}
