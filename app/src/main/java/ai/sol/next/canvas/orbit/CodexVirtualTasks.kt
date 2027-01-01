/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.owns
import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.canReceiveTask
import ai.sol.next.bg.hasTaskResult
import ai.sol.next.bg.isStandbyInstruction
import ai.sol.next.bg.matchesTarget
import ai.sol.next.bg.mobileGuidanceRejection
import ai.sol.next.ui.theme.SolType
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CodexScreenRequest(val id: String, val text: String, val target: String)

private typealias TaskScreen = SolMultiVirtualScreenPool.SlotView
private fun TaskScreen.isVirtual() = backendMode == "shell_vd" && displayId > 0
internal fun canOpenCreatedScreen(
    created: TaskScreen, current: TaskScreen?, previous: String?, selected: String?,
): Boolean = current?.canReceiveTask(created) == true && current.status == "idle" &&
    (selected == previous || selected == created.id)
private val numberedStep = Regex("""^第 (\d+)/(\d+) 步 · (.+)$""")
private val inputStep = Regex("""^(第 \d+/\d+ 步 · 输入(?:并提交)?)「[\s\S]*$""")

// A hidden card still owns its request and reports worker state to the web editor.
// Keep every command identity and tab transition, but read progress only on the visible tab.
private fun PoolSnapshot.sameControls(next: PoolSnapshot, visibleId: String?): Boolean {
    if (visible != next.visible || focusedSlotId != next.focusedSlotId || slots.size != next.slots.size) return false
    return slots.indices.all { i ->
        val a = slots[i]
        val b = next.slots[i]
        a.matchesTarget(b) && a.index == b.index && a.backendMode == b.backendMode &&
            a.taskActive == b.taskActive && a.acceptsGuidance == b.acceptsGuidance && a.resultSummary == b.resultSummary &&
            (a.id != visibleId || (a.lastStep == b.lastStep && a.title == b.title &&
                a.appPkg == b.appPkg && a.contentReady == b.contentReady &&
                a.muted == b.muted && a.audioNotice == b.audioNotice &&
                a.isSecureProtected == b.isSecureProtected))
    }
}

// Keep the wall's real frameVersion for its bitmap-copy fallback. GPU and live bitmap
// frames stay on the wall's own paths. Never sample, debounce or delay display changes.
@Composable
private fun TaskPreview(
    app: SolNextApp, slot: TaskScreen, palette: OrbitPalette, onPermissions: () -> Unit, modifier: Modifier,
) {
    val pool = app.vscreenPool
    key(pool, slot.id, slot.displayId, slot.previewEpoch) {
        fun PoolSnapshot.image() = slots.firstOrNull {
            it.id == slot.id && it.displayId == slot.displayId && it.previewEpoch == slot.previewEpoch && it.isVirtual()
        }?.copy(humanTakeover = false, logVersion = 0L, updatedAtMs = 0L)
        val initial = remember { pool.snapshot.value.image() }
        val images = remember { pool.snapshot.map { it.image() }.distinctUntilChanged() }
        val image by images.collectAsState(initial = initial)
        image?.let { CodexSlotPreview(app, it, palette, onPermissions, modifier) }
    }
}

@Composable
private fun TaskLogs(pool: SolMultiVirtualScreenPool, id: String, palette: OrbitPalette) {
    val lines = remember(pool, id) {
        pool.snapshot.map { state -> state.slots.firstOrNull { it.id == id }?.logVersion }
            .distinctUntilChanged()
            .map { version -> if (version == null) emptyList() else pool.slotLogs(id) }
            .flowOn(Dispatchers.Default)
    }
    val logs by lines.collectAsState(initial = emptyList())
    val activeLang = LocalSolLanguage.current
    val entries = remember(logs, activeLang) {
        logs.asReversed().filterNot { it.isBlank() }.map { line ->
            // A command can contain a private value. Keep the operation in the timeline.
            when {
                line.startsWith("输入并提交：") -> SolZeroBlindspotLocalizer.tr(activeLang, "输入并提交文字", "Typed and submitted text")
                line.startsWith("输入：") || line.startsWith("人工输入：") -> SolZeroBlindspotLocalizer.tr(activeLang, "输入文字", "Typed text")
                line.startsWith("指令：") -> SolZeroBlindspotLocalizer.tr(activeLang, "收到新任务", "Received new task")
                line.startsWith("✓ 回复：") -> SolZeroBlindspotLocalizer.tr(activeLang, "已收到回复", "Received reply")
                else -> line
            }
        }
    }
    if (entries.isNotEmpty()) {
        HorizontalDivider(color = palette.hairline)
        Text(solTr("此屏最近操作 · 最新在前", "Recent screen activity · newest first"), style = SolType.Label, color = palette.ink2)
        Column(Modifier.fillMaxWidth().testTag("codex-screen-timeline")) {
            entries.forEachIndexed { i, entry ->
                Text(entry, style = SolType.Caption, color = if (i == 0) palette.ink else palette.ink2,
                    modifier = Modifier.fillMaxWidth().drawBehind {
                        val x = 5.dp.toPx()
                        val y = 9.dp.toPx()
                        if (i > 0) drawLine(palette.hairline, Offset(x, 0f), Offset(x, y), 1.dp.toPx())
                        if (i < entries.lastIndex) drawLine(palette.hairline, Offset(x, y), Offset(x, size.height), 1.dp.toPx())
                        drawCircle(if (i == 0) palette.blue else palette.ink3, 3.dp.toPx(), Offset(x, y))
                    }.padding(start = 19.dp, bottom = 12.dp))
            }
        }
    }
}

internal fun TaskScreen.statusLabel(lang: SolLanguage? = null): String {
    val (zh, en) = when {
        humanTakeover -> "手动操控" to "Manual"
        status == "running" -> "运行中" to "Running"
        status == "done" -> "已完成" to "Completed"
        status == "error" -> "执行失败" to "Failed"
        status == "incomplete" || (status == "idle" && hasTaskResult()) -> "待核验" to "Review"
        status == "cancelled" -> "已停止" to "Stopped"
        else -> "待命" to "Idle"
    }
    return if (lang != null) SolZeroBlindspotLocalizer.tr(lang, zh, en) else SolLabels.show(zh)
}

internal fun TaskScreen.compactStatusLabel(lang: SolLanguage): String = when {
    !isVirtual() -> SolZeroBlindspotLocalizer.tr(lang, "断连", "Off")
    isSecureProtected -> SolZeroBlindspotLocalizer.tr(lang, "保护", "Safe")
    humanTakeover -> SolZeroBlindspotLocalizer.tr(lang, "手动", "Man")
    status == "running" -> SolZeroBlindspotLocalizer.tr(lang, "运行", "Run")
    status == "done" -> SolZeroBlindspotLocalizer.tr(lang, "完成", "Done")
    status == "error" -> SolZeroBlindspotLocalizer.tr(lang, "失败", "Err")
    status == "incomplete" || (status == "idle" && hasTaskResult()) -> SolZeroBlindspotLocalizer.tr(lang, "核验", "Check")
    status == "cancelled" -> SolZeroBlindspotLocalizer.tr(lang, "停止", "Stop")
    else -> SolZeroBlindspotLocalizer.tr(lang, "待命", "Idle")
}

internal fun TaskScreen.statusColor(p: OrbitPalette): Color = when {
    humanTakeover || status == "running" -> p.blue
    status == "done" -> if (p.isDark) Color(0xff75d6a4) else Color(0xff107049)
    status == "error" -> if (p.isDark) Color(0xffff9990) else Color(0xffb32b20)
    status == "incomplete" || (status == "idle" && hasTaskResult()) ->
        if (p.isDark) Color(0xffffcb78) else Color(0xff915509)
    else -> p.ink2
}

internal fun TaskScreen.displayNotice(connected: Boolean): String? = when {
    !connected -> SolLabels.show("连接已断开，画面已隐藏")
    !isVirtual() -> SolLabels.show("正在重新连接虚拟屏…")
    isSecureProtected -> SolLabels.show("系统保护页面，无法显示画面")
    !contentReady && lastStep.startsWith("应用已移出") -> SolLabels.show("应用已移出此屏")
    !contentReady -> SolLabels.show("画面暂不可用")
    else -> null
}

/** The package belongs to the task. It is not a live foreground-app assertion. */
@Composable
private fun taskAppLabel(app: SolNextApp, pkg: String): String {
    if (pkg.isBlank()) return ""
    return key(app, pkg) {
        produceState(initialValue = pkg) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val pm = app.packageManager
                    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString().lineSequence().first().trim()
                        .take(48).ifBlank { pkg }
                }.getOrDefault(pkg)
            }
        }.value
    }
}

/** Stable, equal-width targets keep every numbered screen reachable without a horizontal drag. */
@Composable
private fun ScreenTabs(
    slots: List<TaskScreen>, selected: String, palette: OrbitPalette, showStatus: Boolean,
    enabled: Boolean, onChoose: (TaskScreen) -> Unit, onCreate: (() -> Unit)?,
    onOverview: (() -> Unit)?,
) {
    val activeLang = LocalSolLanguage.current
    Row(Modifier.fillMaxWidth().selectableGroup().padding(start = 8.dp, end = 6.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (screen in slots) key(screen.id) {
            val current = screen.id == selected
            val tint = screen.statusColor(palette)
            val background = if (current) palette.ink.copy(alpha = .09f) else Color.Transparent
            val fullStatus = screen.statusLabel(activeLang)
            val tabDesc = solTr("虚拟屏 %d · %s", "Virtual screen %d · %s")
                .replace("%d", screen.index.toString())
                .replace("%s", fullStatus)
            Row(Modifier.weight(1f).heightIn(min = 38.dp).clip(RoundedCornerShape(9.dp)).background(background)
                .testTag("codex-screen-tab-${screen.index}")
                .semantics { contentDescription = tabDesc }
                .selectable(current, enabled = enabled, role = Role.Tab, onClick = { onChoose(screen) })
                .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).background(tint, CircleShape))
                        Spacer(Modifier.width(5.dp))
                        Text("${screen.index}", fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
                            color = if (current) palette.ink else palette.ink2, maxLines = 1)
                    }
                    if (!showStatus) {
                        val label = screen.compactStatusLabel(activeLang)
                        Text(label, color = tint, fontSize = 10.sp, lineHeight = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (showStatus) Text("  $fullStatus", color = tint, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (onOverview != null) ScreenIcon(OrbitIconKind.GRID_LIBRARY, solTr("多屏总览", "All screens"), palette.ink,
            "codex-screen-overview", onOverview)
        if (onCreate != null) ScreenIcon(OrbitIconKind.PLUS, solTr("新建屏", "New screen"), palette.ink, "codex-screen-add", onCreate)
    }
}

@Composable
private fun screenPalette(dark: Boolean): OrbitPalette {
    val orbit = rememberOrbitPalette(dark)
    return remember(orbit, dark) {
        val surface = if (dark) Color(0xff202020) else Color.White
        val ink = if (dark) Color(0xfff1f1f1) else Color(0xff191919)
        orbit.copy(
            isDark = dark,
            bg = if (dark) Color(0xff141414) else Color.White,
            surface = surface, menuBg = surface,
            surfaceHigh = if (dark) Color(0xff181818) else Color(0xfff6f6f6),
            hairline = ink.copy(alpha = .12f), ink = ink,
            ink2 = ink.copy(alpha = .72f), ink3 = ink.copy(alpha = .58f),
            blue = if (dark) Color(0xff91baf9) else Color(0xff285fac),
        )
    }
}

/** The WebView owns all draft text. Only a successful acknowledgement may clear its editor. */
@Composable
internal fun CodexVirtualTasks(
    app: SolNextApp,
    dark: Boolean,
    active: Boolean,
    hasSpace: Boolean,
    expanded: Boolean,
    request: CodexScreenRequest?,
    onResolved: (String, Boolean) -> Unit,
    onStatus: (String, Boolean, String) -> Unit,
    onExpand: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onPermissions: () -> Unit,
    onReturnResult: (String) -> Unit,
    onSelected: (String) -> Unit = {},
    floatingTarget: ai.sol.next.canvas.DockScreen? = null,
    onFloatingHandled: () -> Unit = {},
    onVoiceSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val pool = app.vscreenPool
    var selected by rememberSaveable { mutableStateOf(pool.snapshot.value.focusedSlotId) }
    val visibleId = selected.takeIf { active && hasSpace }
    val snapshot by key(pool, visibleId) {
        val controls = remember { pool.snapshot.distinctUntilChanged { a, b -> a.sameControls(b, visibleId) } }
        controls.collectAsState(initial = remember { pool.snapshot.value })
    }
    val connected by app.bgHelper.connected.collectAsState()
    // The pool temporarily clears display ids when the helper disconnects. Keep the existing
    // selection and stop/result controls, without admitting unrelated worker-only slots.
    // Only slots that had a display acquire a preview generation. Preserve them across
    // Activity recreation while the helper is disconnected, even if no wall is mounted.
    val slots = remember(snapshot) { snapshot.slots.filter { it.isVirtual() || it.previewEpoch > 0 } }
    val slot = slots.firstOrNull { it.id == selected } ?: slots.firstOrNull()
    val full = snapshot.slots.size >= SolMultiVirtualScreenPool.MAX_SLOTS
    val scope = rememberCoroutineScope()
    var overview by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(slots.size) { if (slots.size < 2) overview = false }
    var creating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val resolve by rememberUpdatedState(onResolved)
    val reportStatus by rememberUpdatedState(onStatus)
    val expand by rememberUpdatedState(onExpand)
    val permissions by rememberUpdatedState(onPermissions)
    val showing by rememberUpdatedState(active)
    val cardVisible by rememberUpdatedState(active && hasSpace)
    val isExpanded by rememberUpdatedState(expanded)
    val manual = slot?.humanTakeover == true
    val running = slot?.status == "running"
    val reconnecting = connected && slot != null && !slot.isVirtual()
    val action = when {
        creating || reconnecting -> "启动中"
        !connected -> "连接"
        manual -> "输入"
        running && slot?.acceptsGuidance == false -> "暂不能补充"
        running -> "补充"
        else -> "运行"
    }
    val anyRunning = slots.any { it.status == "running" || it.taskActive }
    // A display can run the same instruction twice. Bind the editor to the pool's per-job
    // capability, not just a screen number or the text. Only an unrelated nonce crosses the port.
    val workerKey = remember(pool, slot?.id, slot?.controlEpoch, running) {
        if (slot != null && running) CompletableDeferred<String?>() else null
    }
    // controlKey resolves the active conversation and can initialize its backing store.
    // A fast submission waits for the captured capability, never for a replacement worker.
    LaunchedEffect(workerKey) {
        if (workerKey == null || slot == null) return@LaunchedEffect
        try {
            val value = withContext(Dispatchers.IO) { runCatching { pool.controlKey(slot.id) }.getOrNull() }
            workerKey.complete(value)
        } finally {
            if (!workerKey.isCompleted) workerKey.complete(null)
        }
    }
    val target = remember(pool, slot?.id, slot?.displayId, slot?.previewEpoch, slot?.status,
        slot?.task, slot?.controlEpoch, workerKey, manual, action) {
        UUID.randomUUID().toString().replace("-", "")
    }
    val liveTarget by rememberUpdatedState(target)
    LaunchedEffect(action, anyRunning, active, target) { reportStatus(action, anyRunning, target) }
    LaunchedEffect(slot?.id) { selected = slot?.id }
    LaunchedEffect(active, slot?.id, slot?.displayId) {
        if (active && slot?.isVirtual() == true) onSelected(slot.id)
    }
    LaunchedEffect(active, connected, slot?.id, slot?.acceptsGuidance, slot?.controlEpoch) { error = "" }
    LaunchedEffect(active, floatingTarget, creating, request) {
        val wanted = floatingTarget ?: return@LaunchedEffect
        if (!active || creating || request != null) return@LaunchedEffect
        val current = pool.snapshot.value.slots.firstOrNull(wanted::owns)
        if (current == null) error = "虚拟屏已更换，请重新选择"
        else { selected = current.id; overview = false; expand(true) }
        onFloatingHandled()
    }

    fun create(command: CodexScreenRequest?) {
        if (creating || full || !app.bgHelper.connected.value) {
            command?.let { resolve(it.id, false) }
            if (!app.bgHelper.connected.value) permissions()
            return
        }
        error = ""
        creating = true
        val previous = selected
        // The request acknowledgement can change the WebView state. Keep provisioning tied
        // to the screen controller, independent of the card's expansion and visibility.
        scope.launch {
            var accepted = false
            try {
                val created = withContext(Dispatchers.IO) { pool.createStandbySlot(requireDisplay = true) }
                if (created == null || !created.isVirtual()) {
                    error = "无法新建虚拟屏，请检查连接"
                } else {
                    // Subscribe as soon as the display exists. Starting a worker can
                    // take much longer, and its acknowledgement must never reopen UI.
                    val now = pool.snapshot.value.slots.firstOrNull { it.id == created.id }
                    val owned = canOpenCreatedScreen(created, now, previous, selected)
                    if (owned && showing && app.bgHelper.connected.value) {
                        overview = false
                        selected = created.id
                        if (cardVisible && !isExpanded) expand(true)
                    }
                    if (command != null) {
                        // A second owner could have claimed this new display during provisioning.
                        accepted = owned && showing && app.bgHelper.connected.value &&
                            now != null && withContext(Dispatchers.IO) {
                                pool.controlKey(now.id) == null && showing && app.bgHelper.connected.value &&
                                    app.workbenchRuntime.mobileScreens.submitFromComposer(created, command.text, command.id)
                            }
                        if (!accepted) error = "任务未发送，已保留草稿"
                    }
                    if (!showing && pool.snapshot.value.focusedSlotId == null) pool.setWallVisible(false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法启动虚拟屏，请检查连接"
            } finally {
                creating = false
                if (command != null) resolve(command.id, accepted)
            }
            if (showing && !app.bgHelper.connected.value) permissions()
        }
    }

    // The same request may be observed across many frame, connection and keyboard changes.
    // A rejected command stays in the web editor until the user submits a new id.
    val handled = remember { linkedSetOf<String>() }
    LaunchedEffect(request?.id) {
        val req = request ?: return@LaunchedEffect
        if (!handled.add(req.id)) return@LaunchedEffect
        if (handled.size > 128) handled.remove(handled.first())
        val text = req.text.trim()
        val control = req.textControl(liveTarget, manual)
        val startError = if (!manual && !running && control == null)
            app.workbenchRuntime.mobileScreens.composerStartRejection() else null
        if (!active || creating || reconnecting || text.isEmpty()) {
            resolve(req.id, false)
        } else if (!app.bgHelper.connected.value) {
            resolve(req.id, false)
            permissions()
        } else if (!connected || req.target != target || req.target != liveTarget) {
            error = "屏幕或任务已变化，请确认后再发送"
            resolve(req.id, false)
        } else if (control != null && !req.canControlTask(liveTarget, selected, slot, slot)) {
            error = "当前没有可控制的运行中任务，已保留草稿"
            resolve(req.id, false)
        } else if (startError != null) {
            error = "$startError 已保留草稿"
            resolve(req.id, false)
        } else if (slot == null) {
            if (pool.snapshot.value.slots.any { it.isVirtual() }) {
                error = "请确认当前屏幕后再发送"
                resolve(req.id, false)
            } else create(req)
        } else {
            val current = pool.snapshot.value.slots.firstOrNull { it.id == slot.id && it.isVirtual() }
            val rejection = if (running && !manual && control == null) slot.mobileGuidanceRejection(text) else null
            val accepted = try {
                when {
                    current == null || !current.matchesTarget(slot) || rejection != null -> false
                    manual -> pool.sendManualInput(slot, "text", req.text)
                    running -> workerKey?.await()?.let { capability ->
                        showing && selected == slot.id && app.bgHelper.connected.value &&
                            withContext(Dispatchers.IO) {
                                val latest = pool.snapshot.value.slots.firstOrNull { it.id == slot.id }
                                if (!showing || !app.bgHelper.connected.value ||
                                    !req.canControlTask(liveTarget, selected, slot, latest)) return@withContext false
                                when (control) {
                                    MobileTaskTextControl.PAUSE -> pool.controlTakeover(slot.id, capability, true, slot)
                                    MobileTaskTextControl.STOP -> pool.controlStop(slot.id, capability, slot)
                                    null -> pool.controlSteer(slot.id, capability, text, slot)
                                }
                            }
                    } == true
                    else -> withContext(Dispatchers.IO) {
                        app.workbenchRuntime.mobileScreens.submitFromComposer(slot, text, req.id)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { false }
            if (selected == slot.id) error = when {
                accepted -> ""
                manual -> "输入未确认，请核对屏幕。草稿已保留"
                control != null -> "任务控制未生效，请核对当前任务。草稿已保留"
                rejection != null -> "$rejection，草稿已保留"
                else -> "指令未发送，已保留草稿"
            }
            resolve(req.id, accepted)
            if (accepted && !running && !manual && showing && selected == slot.id) expand(true)
        }
    }
    // Keyboard, drawers and long drafts may temporarily cover the preview. They must never
    // cancel a pending submission or prevent a disconnected editor from requesting setup.
    if (!active || !hasSpace) return

    // One request per selection. Reconnection and a card reopening may race in the pool.
    var retry by remember { mutableIntStateOf(0) }
    var restoreFailed by remember(connected, slot?.id, slot?.previewEpoch, slot?.displayId) { mutableStateOf(false) }
    LaunchedEffect(connected, slot?.id, slot?.displayId, slot?.previewEpoch, slot?.controlEpoch, retry) {
        val lost = slot ?: return@LaunchedEffect
        if (!reconnecting) return@LaunchedEffect
        restoreFailed = false
        val restored = withContext(Dispatchers.IO) { pool.restoreSelected(lost) }
        restoreFailed = !restored && pool.snapshot.value.slots.any { it.matchesTarget(lost) }
    }
    val p = screenPalette(dark)
    val activeLang = LocalSolLanguage.current
    var menu by remember(slot?.id) { mutableStateOf(false) }
    var detail by remember(slot?.id) { mutableStateOf(false) }
    var close by remember(slot?.id) { mutableStateOf<TaskScreen?>(null) }
    val hasResult = slot?.hasTaskResult() == true
    val appName = taskAppLabel(app, slot?.appPkg.orEmpty())
    val objective = remember(slot?.task) { slot?.task?.trim()?.takeUnless(::isStandbyInstruction).orEmpty() }
    val displayNotice = if (restoreFailed) solTr("重连失败，请检查连接后重试", "Reconnect failed. Check connection and retry.") else slot?.displayNotice(connected)
    val tint = slot?.statusColor(p) ?: p.ink2
    val warning = if (dark) Color(0xffffcb78) else Color(0xff915509)
    val targetLine = remember(objective, appName) {
        listOf(appName, objective.lineSequence().firstOrNull().orEmpty().take(160))
            .filter { it.isNotBlank() }.distinct().joinToString(" · ")
    }
    val message = remember(hasResult, slot?.resultSummary, slot?.lastStep) {
        if (hasResult) slot?.resultSummary.orEmpty()
        else slot?.lastStep.orEmpty().replace("已交回 Sol", "已交回 solnext")
            .replace(inputStep) { it.groupValues[1] + "文字" }
    }
    // The worker's second number is its step budget, not an expected completion percentage.
    val step = remember(running, message) { if (running) numberedStep.matchEntire(message) else null }
    val stepPrefix = solTr("第 %s 步", "Step %s")
    val summary = remember(message, step, hasResult, p, stepPrefix) {
        val firstLine = message.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(480)
        when {
            step != null -> "${stepPrefix.replace("%s", step.groupValues[1])} · ${step.groupValues[3]}"
            hasResult -> buildOrbitRichAnnotatedText(firstLine, p).text
            else -> firstLine
        }
    }
    fun chooseScreen(next: TaskScreen) {
        if (request != null || creating) return
        val current = pool.snapshot.value.slots.firstOrNull { it.id == next.id }
        if (current == null || !current.matchesTarget(next)) {
            error = "屏幕已变化，请重新选择"
            return
        }
        overview = false
        selected = next.id
        error = ""
        expand(true)
    }
    fun quote() {
        if (slot != null && hasResult) {
            if (request != null || pool.snapshot.value.slots.none {
                    it.matchesTarget(slot) && it.resultSummary == slot.resultSummary
                }) {
                error = "任务已变化，请确认后再引用"
                return
            }
            onReturnResult("${slot.title} · ${slot.statusLabel()}\n${slot.task}\n${slot.resultSummary}")
        }
    }
    // These pool mutations can start/stop the foreground service or release a display.
    // Pass the captured target into the pool and keep its reply on the originating tab.
    fun changeScreen(expected: TaskScreen, expandOnSuccess: Boolean = false, action: () -> Pair<Boolean, String>) {
        scope.launch {
            val (ok, reason) = withContext(Dispatchers.IO) { action() }
            if (selected != expected.id) return@launch
            error = if (ok) "" else reason
            if (ok && expandOnSuccess && showing) expand(true)
        }
    }
    fun takeOver() {
        if (slot == null) return
        if (!connected && !manual) { permissions(); return }
        changeScreen(slot, expandOnSuccess = !manual) { pool.setHumanTakeover(slot.id, !manual, slot) }
    }
    fun navigate(action: String) {
        if (slot == null || !manual) return
        scope.launch {
            val delivered = pool.sendManualInput(slot, action)
            if (selected == slot.id) error = if (delivered) "" else "操作未确认，请核对虚拟屏"
        }
    }
    // No gesture or background on the parent. Web content outside the card remains usable.
    BoxWithConstraints(modifier.fillMaxHeight(), contentAlignment = Alignment.BottomCenter) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val short = maxHeight < 154.dp + 46.dp * scale
        val narrow = maxWidth < 197.dp + 128.dp * scale
        val compact = maxWidth < 164.dp + 132.dp * scale
        val singleLine = maxHeight < 24.dp + 34.dp * scale
        val preview = connected && expanded && slot?.isVirtual() == true && maxHeight >= 84.dp + 38.dp * scale
        val grid = preview && overview && slots.size > 1 && !short && maxWidth >= 210.dp
        // Change directly from A to B. Clearing focus and hiding the wall between tabs
        // would publish two extra snapshots and restart frame capture across every display.
        val focus = remember(pool) { MobileScreenFocus(pool) }
        SideEffect { focus.select(if (preview) slot?.id else null) }
        DisposableEffect(focus) { onDispose { focus.select(null) } }
        LaunchedEffect(preview, snapshot.visible, snapshot.focusedSlotId) {
            if (!preview && snapshot.visible && snapshot.focusedSlotId == null) pool.setWallVisible(false)
        }
        val controls = preview && !short
        val tabs = !grid && slot != null && slots.size > 1 && maxWidth >= 176.dp &&
            maxHeight >= (if (preview) 223.dp else 64.dp) + 46.dp * scale
        val showTarget = !grid && controls && targetLine.isNotEmpty() && maxHeight >= 224.dp + 46.dp * scale
        val canOverview = slots.size > 1 && !creating && request == null && connected && !reconnecting && maxWidth >= 210.dp
        fun toggleOverview() {
            overview = !grid
            if (!grid) expand(true)
        }
        val title = when {
            slot == null -> solTr("虚拟屏", "Virtual screen")
            compact -> "${solTr("屏", "Screen")} ${slot.index}"
            else -> "${solTr("虚拟屏", "Virtual screen")} ${slot.index}"
        }
        val hint = when {
            error.isNotBlank() -> SolLabels.show(error)
            creating -> solTr("正在新建虚拟屏…", "Creating virtual screen…")
            displayNotice != null -> displayNotice
            !connected -> solTr("连接无线调试后即可运行", "Connect Wireless debugging to run")
            slot == null && full -> solTr("屏幕已满，请先关闭闲置窗口", "Screen limit reached; close an idle screen first")
            slot == null -> solTr("发送任务时自动新建", "Created automatically when you send a task")
            expanded && !preview -> solTr("收起键盘或缩短草稿以查看画面", "Hide keyboard or shorten draft to view screen")
            !expanded && !hasResult -> "${solTr("预览已收起", "Preview collapsed")} · ${summary.ifBlank { targetLine }}"
            manual -> solTr("从下方输入文字到虚拟屏", "Type below to send text to the virtual screen")
            else -> summary.ifBlank { slot.statusLabel() }
        }
        val hintColor = when {
            error.isNotBlank() || displayNotice != null -> warning
            hasResult -> tint
            else -> p.ink2
        }
        Surface(
            modifier = Modifier.fillMaxWidth().then(if (preview) Modifier.fillMaxHeight() else Modifier)
                .testTag("codex-virtual-tasks"),
            shape = RoundedCornerShape(16.dp), color = p.surface, contentColor = p.ink,
            border = BorderStroke(1.dp, p.hairline),
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = if (controls || singleLine) 46.dp else 58.dp)
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !creating && !reconnecting && (!connected || slot != null || !full), role = Role.Button) {
                                when {
                                    !connected -> permissions()
                                    slot == null && !full -> create(null)
                                    slot != null -> expand(!preview)
                                }
                            }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!grid && (!narrow || (slot == null && !compact))) {
                            OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, p.ink2, 19.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (slot != null && !creating) {
                                    val state = when {
                                        !connected -> solTr("已断连", "Disconnected")
                                        reconnecting -> solTr("重连中", "Reconnecting")
                                        running && !slot.acceptsGuidance -> solTr("暂不能补充", "Guidance paused")
                                        else -> slot.statusLabel(activeLang)
                                    }
                                    val color = if (!connected || reconnecting) warning else tint
                                    Spacer(Modifier.width(6.dp))
                                    Text(state, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium,
                                        modifier = Modifier.background(color.copy(alpha = .10f), RoundedCornerShape(6.dp))
                                            .padding(horizontal = 5.dp, vertical = 1.dp).testTag("codex-screen-status"),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (showTarget || (!controls && !singleLine)) {
                                Text(if (showTarget) targetLine else hint, color = if (showTarget) p.ink2 else hintColor,
                                    style = SolType.Hint, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (creating) {
                        CircularProgressIndicator(Modifier.padding(10.dp).size(16.dp),
                            color = p.ink2, strokeWidth = 1.5.dp)
                    } else if (slot == null) {
                        if (!connected) {
                            ScreenAction(solTr("连接", "Connect"), p.blue, "codex-connect-display", onPermissions)
                        } else if (!full) {
                            ScreenAction(solTr("新建屏", "New screen"), p.blue, "codex-new-display") { create(null) }
                        }
                    } else {
                        if (restoreFailed) {
                            ScreenAction(solTr("重连", "Reconnect"), p.blue, "codex-retry-display") { retry++ }
                        }
                        if (connected && slot.isVirtual())
                            ai.sol.next.canvas.MobileVoiceControls(app, p, listOf(slot), onVoiceSettings, language = activeLang)
                        if (running || slot.taskActive) {
                            ScreenIcon(OrbitIconKind.STOP, solTr("停止任务", "Stop task"), p.ink, "codex-stop-display-task") {
                                changeScreen(slot) { pool.stopSlotTask(slot.id, slot) }
                            }
                        } else if (hasResult && !compact) {
                            ScreenAction(solTr("引用", "Quote"), p.blue, "codex-transfer-result", ::quote)
                        } else if (!connected && !compact) {
                            ScreenAction(solTr("连接", "Connect"), p.blue, "codex-connect-display", onPermissions)
                        } else if (!full && !tabs && !grid && connected && !narrow && request == null) {
                            ScreenIcon(OrbitIconKind.PLUS, solTr("新建屏", "New screen"), p.ink2, "codex-screen-add") { create(null) }
                        }
                        if (grid) ScreenIcon(OrbitIconKind.VIRTUAL_PHONE, solTr("单屏操控", "Single screen"), p.ink,
                            "codex-screen-focus") { overview = false }
                        Box {
                            ScreenIcon(OrbitIconKind.MORE_HORIZ, solTr("屏幕与操作", "Screen & actions"), p.ink2, "codex-screen-menu") { menu = true }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = p.menuBg) {
                                fun itemClick(action: () -> Unit) { menu = false; action() }
                                if (slots.size > 1) {
                                    if (canOverview) DropdownMenuItem(
                                        text = { Text(if (grid) solTr("单屏操控", "Single screen") else solTr("多屏总览", "All screens"), color = p.ink) },
                                        onClick = { itemClick(::toggleOverview) })
                                    for (s in slots) {
                                        DropdownMenuItem(
                                            text = { Text("${solTr("虚拟屏", "Virtual screen")} ${s.index} · ${s.statusLabel(activeLang)}", style = SolType.Body, color = p.ink) },
                                            trailingIcon = { if (s.id == slot.id) OrbitIcon(OrbitIconKind.CHECK, p.blue, 16.dp) },
                                            modifier = Modifier.testTag("codex-slot-${s.id}"),
                                            enabled = request == null && !creating,
                                            onClick = { itemClick { chooseScreen(s) } },
                                        )
                                    }
                                    HorizontalDivider(color = p.hairline)
                                }
                                if (!full) DropdownMenuItem(
                                    text = { Text(solTr("新建屏", "New screen"), color = p.ink) },
                                    modifier = Modifier.testTag("codex-new-display"),
                                    enabled = request == null,
                                    onClick = { itemClick { create(null) } },
                                )
                                DropdownMenuItem(text = { Text(solTr("任务详情", "Task details"), color = p.ink) },
                                    onClick = { itemClick { detail = true } })
                                if (slot.isVirtual() && connected) DropdownMenuItem(
                                    text = { Text(when {
                                        slot.muted -> solTr("已静音 · 解除静音", "Muted · Unmute app")
                                        slot.audioNotice == "failed" -> solTr("声音设置未确认 · 重试", "Audio unconfirmed · Retry")
                                        slot.audioNotice == "shared" -> solTr("多屏共用声音 · 重试", "Shared audio · Retry")
                                        slot.audioNotice == "protected" -> solTr("手机声音优先 · 尝试静音", "Phone audio protected · Try mute")
                                        else -> solTr("静音虚拟屏应用", "Mute virtual screen app")
                                    }, color = p.ink) },
                                    modifier = Modifier.testTag("codex-screen-audio"),
                                    onClick = { itemClick {
                                        changeScreen(slot) { pool.toggleSlotAudioMute(slot.id, slot) }
                                    } },
                                )
                                if (compact && hasResult) DropdownMenuItem(
                                    text = { Text(solTr("引用结果", "Quote result"), color = p.ink) },
                                    modifier = Modifier.testTag("codex-transfer-result"),
                                    onClick = { itemClick(::quote) })
                                if (compact && slot.isVirtual() && connected) DropdownMenuItem(
                                    text = { Text(if (preview) solTr("收起预览", "Hide preview") else solTr("展开预览", "Show preview"), color = p.ink) },
                                    modifier = Modifier.testTag("codex-screen-expand"),
                                    onClick = { itemClick { expand(!preview) } })
                                if (!controls || grid) DropdownMenuItem(
                                    text = { Text(if (manual) solTr("交回", "Hand back") else solTr("接管", "Take over"), color = p.ink) },
                                    onClick = { itemClick(::takeOver) })
                                if (!connected) DropdownMenuItem(text = { Text(solTr("连接无线调试", "Connect Wireless debugging"), color = p.ink) },
                                    onClick = { itemClick(permissions) })
                                if (manual && (!controls || narrow || grid)) {
                                    DropdownMenuItem(text = { Text(solTr("返回", "Back"), color = p.ink) },
                                        onClick = { itemClick { navigate("back") } })
                                    DropdownMenuItem(text = { Text(solTr("回到桌面", "Home"), color = p.ink) },
                                        onClick = { itemClick { navigate("home") } })
                                }
                                DropdownMenuItem(text = { Text(solTr("关闭此屏", "Close screen"), color = p.ink) },
                                    onClick = { itemClick { close = slot } })
                            }
                        }
                        if (slot.isVirtual() && connected && !compact && !grid) ScreenIcon(if (preview) OrbitIconKind.CHEVRON_DOWN else OrbitIconKind.CHEVRON_UP,
                            if (preview) solTr("收起预览", "Hide preview") else solTr("展开预览", "Show preview"), p.ink2, "codex-screen-expand") { expand(!preview) }
                    }
                    ScreenIcon(OrbitIconKind.CLOSE, solTr("返回对话，保留任务", "Return to chat and keep task"), p.ink2, "codex-screen-dismiss", onDismiss)
                }
                if (tabs && slot != null) {
                    val add = !full && connected && !creating && request == null && !compact
                    val gridButton = canOverview && this@BoxWithConstraints.maxWidth >= 60.dp + 40.dp * slots.size
                    ScreenTabs(slots, slot.id, p,
                        showStatus = this@BoxWithConstraints.maxWidth >= 16.dp + 92.dp * scale * slots.size +
                            (if (add) 42.dp else 0.dp) + (if (gridButton) 42.dp else 0.dp),
                        enabled = !creating && request == null,
                        onChoose = ::chooseScreen, onCreate = if (add) ({ create(null) }) else null,
                        onOverview = if (gridButton) ::toggleOverview else null)
                }
                if (grid && slot != null) {
                    MobileScreenOverview(pool, slots, slot, p, !creating && request == null,
                        ::chooseScreen, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 7.dp))
                    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        val activeCount = slots.count { it.status == "running" && !it.humanTakeover }
                        val overviewSummary = if (error.isNotBlank()) SolLabels.show(error) else solTr(
                            "%1\$d 屏运行中 · 发往屏 %2\$d",
                            "%1\$d running · sending to Screen %2\$d",
                        ).replace("%1\$d", activeCount.toString()).replace("%2\$d", slot.index.toString())
                        Text(overviewSummary,
                            style = SolType.Caption, color = if (error.isBlank()) p.ink2 else warning,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        ScreenAction(solTr("查看当前屏", "View screen"), p.blue, "codex-grid-selected") { overview = false }
                    }
                } else if (preview) {
                    // Handback lives in the controls below, outside the interactive image. Do not
                    // cover the app's toolbar with the wall's duplicate floating handback badge.
                    TaskPreview(app, slot, p, onPermissions, Modifier.weight(1f).fillMaxWidth()
                        .padding(horizontal = 6.dp).clip(RoundedCornerShape(11.dp)).testTag("codex-screen-preview"))
                    if (controls) {
                        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp).heightIn(min = 46.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp))
                                .testTag("codex-screen-details").clickable(role = Role.Button, onClickLabel = solTr("任务详情", "Task details")) { detail = true }
                                .padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (!compact && !manual) {
                                    OrbitIcon(OrbitIconKind.HISTORY, hintColor, 15.dp)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(hint, color = hintColor, style = SolType.Caption, modifier = Modifier.weight(1f),
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, p.ink3, 14.dp)
                            }
                            if (manual && !narrow) {
                                ScreenAction(solTr("返回", "Back"), p.ink, "codex-screen-back") { navigate("back") }
                                ScreenAction(solTr("桌面", "Home"), p.ink, "codex-screen-home") { navigate("home") }
                            }
                            ScreenAction(if (manual) solTr("交回", "Hand back") else solTr("接管", "Take over"), p.blue, "codex-screen-control", ::takeOver)
                        }
                    } else Spacer(Modifier.height(6.dp))
                }
            }
        }
    }
    if (slot != null && detail) AlertDialog(
        onDismissRequest = { detail = false },
        containerColor = p.surface, titleContentColor = p.ink, textContentColor = p.ink,
        shape = RoundedCornerShape(16.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, p.ink2, 19.dp)
                Text("${solTr("虚拟屏", "Virtual screen")} ${slot.index}", style = SolType.Title)
                Text(slot.statusLabel(activeLang), color = tint, style = SolType.Label)
            }
        },
        text = {
            Column(Modifier.testTag("codex-screen-detail-scroll").verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (displayNotice != null) Text(displayNotice, color = warning, style = SolType.Label)
                if (appName.isNotEmpty()) Text("${solTr("任务应用", "Task app")} · $appName", style = SolType.Caption, color = p.ink2)
                if (objective.isNotBlank()) {
                    Text(solTr("任务目标", "Task goal"), style = SolType.Label, color = p.ink2)
                    Text(objective, style = SolType.BodyStrong)
                }
                if (message.isNotBlank() && (hasResult || displayNotice == null)) {
                    val heading = when {
                        slot.status == "error" -> solTr("失败原因", "Failure reason")
                        slot.status == "cancelled" -> solTr("停止前的结果", "Result before stop")
                        hasResult && slot.status != "done" -> solTr("仍需核验", "Needs review")
                        hasResult -> solTr("执行结果", "Result")
                        step != null -> solTr("第 %1\$s 步 · 本轮上限 %2\$s 步", "Step %1\$s · limit %2\$s")
                            .replace("%1\$s", step.groupValues[1])
                            .replace("%2\$s", step.groupValues[2])
                        else -> solTr("当前状态", "Current status")
                    }
                    Column(Modifier.fillMaxWidth().background(p.surfaceHigh, RoundedCornerShape(12.dp))
                        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(heading, style = SolType.Label, color = tint)
                        if (hasResult) Text(remember(message, p) { buildOrbitRichAnnotatedText(message, p) })
                        else Text(step?.groupValues?.get(3) ?: message, style = SolType.Body)
                    }
                }
                TaskLogs(pool, slot.id, p)
            }
        },
        confirmButton = { TextButton(onClick = { detail = false }) { Text(solTr("关闭详情", "Close"), color = p.ink) } },
        dismissButton = { if (hasResult) TextButton(onClick = { detail = false; quote() }) { Text(solTr("引用结果", "Quote result"), color = p.blue) } },
    )
    val closing = close
    if (closing != null) AlertDialog(
        onDismissRequest = { close = null },
        containerColor = p.surface, titleContentColor = p.ink, textContentColor = p.ink2,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                solTr("关闭虚拟屏 %d？", "Close virtual screen %d?").replace("%d", closing.index.toString()),
                style = SolType.Title,
            )
        },
        text = { Text(solTr("此屏的任务也会停止。其他屏幕不受影响。", "The task on this screen will stop. Other screens are unaffected.")) },
        confirmButton = {
            TextButton(onClick = {
                close = null
                changeScreen(closing) { pool.closeSlot(closing.id, closing) to "任务已变化，请重新确认关闭" }
            }) { Text(solTr("关闭", "Close"), color = p.ink) }
        },
        dismissButton = { TextButton(onClick = { close = null }) { Text(solTr("取消", "Cancel"), color = p.ink2) } },
    )
}

@Composable
private fun ScreenIcon(kind: OrbitIconKind, label: String, color: Color, tag: String, onClick: () -> Unit) {
    Box(Modifier.size(38.dp).clip(CircleShape).testTag(tag).semantics { contentDescription = label }
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        OrbitIcon(kind, color, 17.dp)
    }
}

@Composable
private fun ScreenAction(label: String, color: Color, tag: String, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 38.dp).clip(RoundedCornerShape(10.dp)).testTag(tag)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
        Text(label, color = color, style = SolType.Label, maxLines = 1)
    }
}
