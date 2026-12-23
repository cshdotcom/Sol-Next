// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.personal.DotAlert
import ai.sol.next.personal.DotAlerts
import ai.sol.next.personal.DotCheckIns
import androidx.compose.foundation.lazy.rememberLazyListState
import ai.sol.next.personal.SolNoticeListenerService
import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager.LayoutParams
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private enum class DotPage { CHAT, TASKS, ALERTS, DETAIL, PROFILE }
internal enum class DotAction { OPEN, REFRESH, ASK, PROFILE, UPDATE, SAVE_REPLY }

// Main-thread only. A paused or replaced session cannot publish a late result.
internal class DotRequestGate {
    private var generation = 0L
    private var action: DotAction? = null
    private var opened = false
    var needsRefresh = false
        private set

    fun begin(next: DotAction, current: Boolean): Long? {
        if (!current || action != null || (next == DotAction.OPEN) == opened) return null
        if (needsRefresh && next != DotAction.REFRESH && next != DotAction.SAVE_REPLY) return null
        action = next
        return ++generation
    }

    fun accepts(id: Long) = action != null && id == generation

    fun finish(id: Long, error: String? = null): Boolean {
        if (!accepts(id)) return false
        val previous = action
        action = null
        if (error == null) {
            opened = true
            needsRefresh = false
        } else if (previous == DotAction.OPEN && error == "unsaved") {
            // The user opened a previously submitted reply whose save was interrupted.
            opened = true
            needsRefresh = true
        } else if (opened && (error in setOf("conflict", "missing", "uncertain", "unsaved", "busy", "model", "full", "account") ||
                (error == "offline" && previous != DotAction.REFRESH))) {
            needsRefresh = true
        }
        return true
    }

    fun interrupt(): Boolean {
        val previous = action ?: return false
        action = null
        val mutation = previous != DotAction.OPEN && previous != DotAction.REFRESH
        if (mutation) needsRefresh = true
        return mutation
    }
}

internal fun dotLength(text: String) = text.length
internal fun dotCanSubmit(text: String, count: Int, model: String?) =
    !model.isNullOrBlank() && count in 0 until 20 && text.isNotBlank() && dotLength(text) <= 4000

internal fun dotCanEdit(name: String, preferences: String) =
    name.isNotBlank() && dotLength(name.trim()) <= 28 && dotLength(preferences) <= 1200

internal fun dotTaskAction(state: String): String? = when (state) {
    "pending" -> "cancel"
    "answered" -> "done"
    else -> null
}

internal fun dotChatDraft(task: DotItem): String = task.text

/** Never resend a cancelled prompt or replace an unrelated draft. */
internal fun dotCancelledDraft(previous: DotItem, updated: DotBoard, draft: String): String {
    val saved = updated.tasks.singleOrNull { it.id == previous.id }
    if (previous.state !in setOf("pending", "cancelled") || previous.answer.isNotEmpty() ||
        saved == null || saved.state != "cancelled" || saved.answer.isNotEmpty() ||
        saved.createdMs != previous.createdMs || saved.text != previous.text) throw DotProblem("conflict")
    return when {
        draft.isBlank() -> saved.text
        draft.trim() == saved.text.trim() || draft.endsWith("\n\n" + saved.text) -> draft
        else -> draft + "\n\n" + saved.text
    }
}

/** A backgrounded Dot answer may finish in the app-scoped foreground task service. */
internal fun dotRequestMayContinueInBackground(action: DotAction?): Boolean = action == DotAction.ASK

private val dotWindow = DialogProperties(
    usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false,
)

@Composable
internal fun MyDotDialog(
    app: SolNextApp, onClose: () -> Unit, onOpenModels: () -> Unit, onOfficial: () -> Unit,
    alertsFirst: Boolean = false, taskListFirst: Boolean = false, onChatDraft: (String) -> Unit = {},
) {
    val owner by app.auth.account.collectAsState()
    if (owner == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    key(app, owner) {
        val client = remember(app, owner) { MyDotClient(app) }
        MyDotSession(app, client, onClose, onOpenModels, onOfficial, alertsFirst, taskListFirst, onChatDraft)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyDotSession(
    app: SolNextApp, client: MyDotClient, onClose: () -> Unit, onOpenModels: () -> Unit, onOfficial: () -> Unit,
    alertsFirst: Boolean, taskListFirst: Boolean, onChatDraft: (String) -> Unit,
) {
    // Keep drafts, replies and consent in this account's live window only.
    val scope = rememberCoroutineScope()
    val gate = remember { DotRequestGate() }
    val life = LocalLifecycleOwner.current.lifecycle
    var visible by remember { mutableStateOf(life.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var board by remember { mutableStateOf<DotBoard?>(null) }
    var page by remember { mutableStateOf(if (alertsFirst) DotPage.ALERTS else DotPage.CHAT) }
    var detail by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var inFlight by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var preferences by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<DotItem?>(null) }
    var pendingCancel by remember { mutableStateOf<DotItem?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<DotAction?>(null) }
    var progress by remember { mutableStateOf(DotStage.SYNC) }
    var work by remember { mutableStateOf<Job?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var localReply by remember { mutableStateOf<DotPendingSave?>(null) }
    var replyTicket by remember { mutableStateOf<DotReplyWork.Ticket?>(null) }
    val replies = app.dotReplyWork
    var modelRevision by remember { mutableIntStateOf(0) }
    val ready by remember { derivedStateOf { action == null } }
    LaunchedEffect(client, visible) {
        if (visible && !client.current()) onClose()
    }
    LaunchedEffect(alertsFirst) {
        if (alertsFirst && ready && localReply == null) page = DotPage.ALERTS
    }
    LaunchedEffect(taskListFirst) {
        if (taskListFirst && ready && localReply==null && board!=null) page = DotPage.TASKS
    }
    LaunchedEffect(client, board) {
        val snapshot = board ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            if (client.current()) runCatching {
                ai.sol.next.personal.DotCheckIns.reconcile(app,
                    snapshot.tasks.filter { it.state in setOf("answered","pending") }.map { it.id }.toSet(),
                    snapshot.tasks.map { it.id }.toSet(), current = client::current)
            }
        }
    }
    val showModel = visible && page != DotPage.ALERTS
    val model by produceState<String?>(null, client, showModel, modelRevision) {
        if (showModel && client.current()) {
            val selected = withContext(Dispatchers.IO) { runCatching { client.modelLabel() }.getOrNull() }
            if (client.current()) value = selected
        } else value = null
    }
    fun stop() {
        val mutation = gate.interrupt()
        inFlight?.let { draft = DotThread.restore(it, draft) }
        inFlight = null
        work?.cancel()
        work = null
        if (action != null) problem = if (mutation || gate.needsRefresh) "uncertain" else "interrupted"
        action = null
        pendingDelete = null
        pendingCancel = null
        confirmLeave = false
    }
    DisposableEffect(life) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    visible = false
                    if (!dotRequestMayContinueInBackground(action)) stop()
                }
                Lifecycle.Event.ON_START -> visible = true
                else -> Unit
            }
        }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer); stop() }
    }
    fun request(next: DotAction, item: DotItem? = null, operation: String = "", recoverDraft: Boolean = false,
        discard: DotPendingSave? = null) {
        if (!visible || !life.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (next == DotAction.SAVE_REPLY && localReply == null) return
        if (recoverDraft && (next != DotAction.UPDATE || operation != "cancel" || item?.state != "pending")) return
        val current = client.current()
        if (!current) { onClose(); return }
        val message = draft.trim()
        val requestId = gate.begin(next, current) ?: return
        action = next
        val existing = if (next == DotAction.OPEN) replies.pending(client.login) else null
        if (next == DotAction.ASK || existing != null) {
            inFlight = existing?.prompt ?: draft
            if (existing == null) draft = ""
            action = DotAction.ASK
        }
        progress = DotStage.SYNC
        problem = null
        work = scope.launch {
            try {
                val updated = if (existing != null || next == DotAction.ASK) {
                    val ticket = existing ?: replies.send(client.login, message, client::ask)
                    replyTicket = ticket
                    coroutineScope {
                        val monitor = launch { ticket.stage.collect { progress = it } }
                        try { ticket.result.await() } finally { monitor.cancel() }
                    }
                } else when (next) {
                    DotAction.OPEN, DotAction.REFRESH -> {
                        if (discard != null) {
                            client.discard(discard)
                            if (!gate.accepts(requestId) || !client.current()) return@launch
                            replyTicket?.let { replies.acknowledge(it) }
                            replyTicket = null
                            localReply = null
                        }
                        client.open()
                    }
                    DotAction.PROFILE -> client.profile(name.trim(), preferences.trim())
                    DotAction.UPDATE -> client.update(checkNotNull(item).id, operation)
                    DotAction.SAVE_REPLY -> client.retrySave(checkNotNull(localReply))
                    DotAction.ASK -> error("No reply ticket")
                }
                val recovered = if (recoverDraft) dotCancelledDraft(checkNotNull(item), updated, draft) else null
                if (!gate.finish(requestId)) return@launch
                if (!client.current()) { onClose(); return@launch }
                confirmLeave = false
                replyTicket?.let { replies.acknowledge(it) }
                replyTicket = null
                inFlight = null
                localReply = null
                board = updated
                if (next == DotAction.OPEN && taskListFirst) page = DotPage.TASKS
                if (next == DotAction.OPEN || next == DotAction.REFRESH) modelRevision++
                when (next) {
                    DotAction.ASK -> { inFlight = null; page = DotPage.CHAT }
                    DotAction.PROFILE -> page = DotPage.TASKS
                    DotAction.UPDATE -> if (recovered != null) {
                        draft = recovered
                        page = DotPage.CHAT
                    } else if (operation == "forget") page = DotPage.TASKS
                    else -> if (page == DotPage.DETAIL && updated.tasks.none { it.id == detail }) page = DotPage.TASKS
                }
                action = null
            } catch (cancelled: CancellationException) {
                if (gate.accepts(requestId)) {
                    replyTicket?.takeIf { it.result.isCancelled }?.let { replies.acknowledge(it) }
                    stop()
                }
                throw cancelled
            } catch (failure: Exception) {
                val error = failure as? DotProblem
                val code = error?.code ?: if (next == DotAction.OPEN || next == DotAction.REFRESH) "offline" else "uncertain"
                if (!gate.finish(requestId, code)) return@launch
                action = null
                confirmLeave = false
                problem = code
                if (error?.pendingSave != null && client.current()) {
                    localReply = error.pendingSave
                    page = DotPage.CHAT
                }
                if (localReply == null) {
                    replyTicket?.let { replies.acknowledge(it) }
                    replyTicket = null
                    inFlight?.let { draft = DotThread.restore(it, draft) }
                }
                inFlight = null
                // A server denial does not necessarily invalidate the local login.
                // Release the failed request before leaving so reopening can load state.
                if (!client.current()) onClose()
            }
        }
    }

    val look = dotActiveLook(app)
    val timeline = rememberLazyListState()
    var pane by remember { mutableStateOf(DotPane.ACTIVITY) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(DotFilter.ALL) }
    var parent by remember { mutableStateOf(DotPage.CHAT) }
    var inputNotice by remember { mutableStateOf<String?>(null) }
    var discardDraft by remember { mutableStateOf<(() -> Unit)?>(null) }
    val alertVersion by DotAlerts.changes.collectAsState()
    val reminderVersion by DotCheckIns.changes.collectAsState()
    val alerts by produceState(emptyList<DotAlert>(), client, visible, board != null, alertVersion) {
        if (visible && board != null && client.current()) {
            val result = withContext(Dispatchers.IO) { runCatching { DotAlerts.items(app) }.getOrDefault(emptyList()) }
            if (client.current()) value = result
        }
    }
    val reminders by produceState(emptyMap<String, DotCheckIns.Reminder>(), client, visible, board, reminderVersion) {
        if (visible && board != null && client.current()) {
            val result = withContext(Dispatchers.IO) { runCatching { DotCheckIns.reminders(app) }.getOrDefault(emptyMap()) }
            if (client.current()) value = result
        }
    }
    fun exit(after: () -> Unit) {
        if (draft.isNotBlank()) discardDraft = after else after()
    }
    fun leave() {
        when {
            !ready || localReply != null -> confirmLeave = true
            page == DotPage.PROFILE -> page = DotPage.TASKS
            page == DotPage.DETAIL || page == DotPage.ALERTS -> page = parent
            page == DotPage.TASKS -> page = DotPage.CHAT
            else -> exit(onClose)
        }
    }
    fun activity(section: DotPane) {
        pane = section
        page = DotPage.TASKS
    }
    fun inbox() {
        parent = page
        page = DotPage.ALERTS
    }
    fun open(item: DotItem) {
        parent = page
        detail = item.id
        page = DotPage.DETAIL
    }
    fun reply(item: DotItem) {
        draft = DotThread.append(draft, DotThread.quote(item)) + "\n\n"
        page = DotPage.CHAT
    }
    fun edit(data: DotBoard) {
        name = data.name
        preferences = data.instructions
        page = DotPage.PROFILE
    }
    fun models() = exit(onOpenModels)
    fun refresh() = request(DotAction.REFRESH)
    fun continueInBackground() {
        val ticket = replyTicket ?: return
        if (!visible || !client.current() || !dotRequestMayContinueInBackground(action) ||
            draft.isNotBlank() || ticket !== replies.pending(client.login) || !ticket.result.isActive) return
        // Detach only this window. The app retains the request and its original prompt.
        inFlight = null
        replyTicket = null
        stop()
        onClose()
    }
    val exportExchange = rememberDotExport(app, client::current)
    DotInputActions(app, { client.current() && page == DotPage.CHAT && action == null && board != null },
        { draft = DotThread.append(draft, it); inputNotice = null }, { inputNotice = it }
    ) { importing, document, photo, voice ->
        Dialog(onDismissRequest = ::leave, properties = dotWindow) {
            val focus = LocalFocusManager.current
            // Some platform Dialog windows still fit status/navigation bars after Compose has
            // measured a full-screen child. Apply insets exactly once, inside the secure window.
            val dialogView = LocalView.current
            if (Build.VERSION.SDK_INT >= 30) DisposableEffect(dialogView) {
                val window = (dialogView.parent as? DialogWindowProvider)?.window
                val sync = Runnable {
                    if (!dialogView.isAttachedToWindow || window == null) return@Runnable
                    try {
                        window.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                        @Suppress("DEPRECATION")
                        window.setSoftInputMode(LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                        window.attributes = window.attributes.apply {
                            setFitInsetsTypes(0)
                            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        }
                    } catch (_: IllegalArgumentException) {
                        // The window may have detached before its queued layout pass.
                    }
                }
                dialogView.post(sync)
                onDispose { dialogView.removeCallbacks(sync) }
            }
            val colors = MaterialTheme.colorScheme
            Surface(Modifier.fillMaxSize(), color = colors.background) {
                if (!visible || !client.current()) return@Surface
                val look = dotActiveLook(app)
                val data = board
                val enabled = action == null && !importing && localReply == null
                val editable = enabled && !gate.needsRefresh
                val task = data?.tasks?.firstOrNull { it.id == detail }
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                    Column(Modifier.widthIn(max = 660.dp).fillMaxSize()) {
                        when {
                            data != null && page == DotPage.CHAT ->
                                DotChatBar(data.name, model, look, alerts.size, enabled, ::leave,
                                    { focus.clearFocus(); activity(DotPane.ACTIVITY) }, ::inbox, ::refresh,
                                    { focus.clearFocus(); activity(DotPane.CUSTOMIZE) }, onOfficial)
                            data != null && page == DotPage.TASKS ->
                                DotWorkspaceHeader(data.name, look, pane, reminders.size, {
                                    focus.clearFocus()
                                    if (pane != it) query = ""
                                    pane = it
                                }, { edit(data) }, ::leave, ::refresh, enabled)
                            else -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                DotBack(page == DotPage.CHAT, ::leave)
                                val title = when (page) {
                                    DotPage.PROFILE -> solTr("编辑个人资料", "Edit profile")
                                    DotPage.DETAIL -> solTr("任务详情", "Task details")
                                    DotPage.ALERTS -> solTr("主动消息", "Local alerts")
                                    else -> solTr("智能伙伴 · Dot", "My Dot")
                                }
                                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold)
                                if (page == DotPage.DETAIL && task != null)
                                    IconButton({ pendingDelete = task }, enabled = editable) {
                                        Icon(Icons.Rounded.Delete, solTr("删除任务", "Delete task"))
                                    }
                            }
                        }
                        if (page != DotPage.ALERTS && (action != null || problem != null)) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                action?.let { DotProgress(it, progress) }
                                if (dotRequestMayContinueInBackground(action) && replyTicket != null) {
                                    if (draft.isBlank()) {
                                        TextButton(::continueInBackground) {
                                            Text(solTr("后台继续并关闭窗口", "Continue in background"))
                                        }
                                    } else Text(solTr("有未发送的草稿，可直接切换应用保留草稿。",
                                        "Switch apps without closing this window to keep your draft."),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                problem?.let { DotNotice(it) }
                                if (gate.needsRefresh && localReply == null && ready)
                                    TextButton(::refresh) { Text(solTr("刷新并核对任务", "Refresh and check tasks")) }
                            }
                        }
                        val area = Modifier.fillMaxWidth().weight(1f)
                        when {
                            data != null && page == DotPage.CHAT && localReply == null -> {
                                DotTimeline(area, timeline, data.name, look, data.tasks, alerts, inFlight,
                                    enabled, ::open, ::reply, ::inbox, { draft = DotThread.append(draft, it) })
                                val note = when {
                                    importing -> solTr("正在提取文字…", "Reading text…")
                                    inputNotice != null -> inputNotice
                                    data.tasks.size >= 20 -> solTr("已满 20 项，点此管理活动", "20 tasks stored. Manage activity")
                                    model.isNullOrBlank() -> solTr("选择一个模型再发消息", "Choose a model to start")
                                    draft.length > 3500 -> draft.length.toString() + " / 4000"
                                    else -> null
                                }
                                if (look.paused) DotAppearanceForAccount(app) { style, save ->
                                    Button({ save(style.copy(paused = false)) }, Modifier.fillMaxWidth().padding(16.dp), enabled = enabled) {
                                        Text(solTr("已暂停 · 点按恢复对话", "Paused · Tap to resume chat"))
                                    }
                                } else DotComposeBar(draft, { draft = it; inputNotice = null }, data.name, editable,
                                    editable && dotCanSubmit(draft, data.tasks.size, model), action == DotAction.ASK, note,
                                    {
                                        if (enabled) when {
                                            inputNotice != null -> inputNotice = null
                                            data.tasks.size >= 20 -> activity(DotPane.ACTIVITY)
                                            model.isNullOrBlank() -> models()
                                        }
                                    }, document, photo, voice) {
                                    if (action == DotAction.ASK) confirmLeave = true
                                    else if (editable && dotCanSubmit(draft, data.tasks.size, model)) {
                                        focus.clearFocus()
                                        request(DotAction.ASK)
                                        scope.launch { timeline.scrollToItem(0) }
                                    }
                                }
                            }
                            data != null && page == DotPage.TASKS && pane != DotPane.CUSTOMIZE -> {
                                val pausedLabel = solTr("已暂停", "Paused")
                                val nextLabel = solTr("下次提醒 ", "Next reminder ")
                                val unknownLabel = solTr("等待排期", "Not yet scheduled")
                                val labels = remember(reminders, pausedLabel, nextLabel, unknownLabel) {
                                    val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                    reminders.mapValues { (_, r) ->
                                        if (r.paused) pausedLabel
                                        else r.nextAtMs?.let { nextLabel + fmt.format(Date(it)) }
                                            ?: unknownLabel
                                    }
                                }
                                DotActivityFeed(area, data.tasks, pane == DotPane.SCHEDULED, labels, filter,
                                    { filter = it }, query, { query = it.take(140) }, ::open,
                                    { filter = DotFilter.ALL; pane = DotPane.ACTIVITY; query = "" }, enabled)
                            }
                            else -> key(page, pane, detail, localReply != null) {
                                Column(area.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    when {
                                        localReply != null -> {
                                            Text(solTr("这条回复尚待核对，请补存或复制。", "Check and save this reply, or copy it."))
                                            SelectionContainer { Text(localReply?.answer.orEmpty()) }
                                            Button({ request(DotAction.SAVE_REPLY) }, enabled = ready && visible) {
                                                Text(solTr("核对并保存原回复", "Check and save this reply"))
                                            }
                                            OutlinedButton({ confirmLeave = true }, enabled = ready) {
                                                Text(solTr("清除此回复", "Discard this reply"))
                                            }
                                        }
                                        page == DotPage.ALERTS -> DotInbox(app, client::current)
                                        data == null && gate.needsRefresh -> {
                                            if (ready) Text(solTr("刷新成功后可继续使用工作区。", "Refresh to resume using the workspace."))
                                        }
                                        data == null -> {
                                            if (taskListFirst) Text(solTr("打开工作区查看跟进提醒。", "Open the workspace to check your follow-up."))
                                            DotStart(look, model, ready, { request(DotAction.OPEN) }, ::models, onOfficial)
                                            var show by remember { mutableStateOf(false) }
                                            TextButton({ show = !show }) { Text(solTr("外观与启动设置", "Appearance & startup")) }
                                            if (show) DotAppearanceSettings(app, ready)
                                        }
                                        page == DotPage.PROFILE -> DotProfile(name, { name = it }, preferences,
                                            { preferences = it }, editable) { focus.clearFocus(); request(DotAction.PROFILE) }
                                        page == DotPage.TASKS -> {
                                            DotOption(solTr("名称与行为", "Name and behavior"),
                                                data.instructions.ifBlank { solTr("告诉 Dot 你喜欢的回答方式", "Tell Dot how to respond") },
                                                enabled) { edit(data) }
                                            DotOption(solTr("记忆与上下文", "Memory and context"),
                                                solTr("此工作区使用你保存的偏好和最近最多 3 轮对话。点此查看或删除任务记录。",
                                                    "Saved preferences and up to three recent exchanges provide context. Review or delete task history."), enabled) {
                                                query = ""
                                                filter = DotFilter.ALL
                                                activity(DotPane.ACTIVITY)
                                            }
                                            DotOption(solTr("对话模型", "Model"), model ?: solTr("选择模型", "Choose a model"), enabled, ::models)
                                            DotOption(solTr("主动消息", "Local alerts"),
                                                solTr("管理这台手机上的通知和提示", "Manage on-device suggestions and notifications"), enabled, ::inbox)
                                            HorizontalDivider(color = colors.outlineVariant)
                                            DotAppearanceSettings(app, enabled)
                                            DotOption(solTr("在 ChatGPT 中打开官方 Dot", "Open the official Dot in ChatGPT"),
                                                solTr("使用独立的账号和工作区", "Uses a separate account and workspace"), enabled, onOfficial)
                                        }
                                        task != null -> {
                                            DotDetailTimeline(task, data.name)
                                            OutlinedButton({ reply(task) }, Modifier.fillMaxWidth(), enabled = enabled) {
                                                Text(solTr("引用追问", "Reply with quote"))
                                            }
                                            key(task.id) { DotCheckInPicker(app, task, editable, client::current) }
                                            HorizontalDivider(color = colors.outlineVariant)
                                            Button({
                                                exit { if (visible && client.current() && action == null) onChatDraft(dotChatDraft(task)) }
                                            }, Modifier.fillMaxWidth(), enabled = editable) {
                                                Text(solTr("转到聊天执行", "Continue in chat"))
                                            }
                                            Text(solTr("只将你原来的需求填入聊天草稿，确认发送后才执行。",
                                                "Only your original request goes into the draft. You decide when to send."),
                                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                            exportExchange(task, data.name, enabled)
                                            dotTaskAction(task.state)?.let { op ->
                                                TextButton({
                                                    if (op == "cancel") pendingCancel = task
                                                    else request(DotAction.UPDATE, task, op)
                                                }, enabled = editable) {
                                                    Text(if (op == "done") solTr("标记为完成", "Mark complete") else solTr("取消任务", "Cancel task"))
                                                }
                                            }
                                            if (task.state == "cancelled" && task.answer.isEmpty()) {
                                                TextButton({
                                                    draft = dotCancelledDraft(task, data, draft)
                                                    page = DotPage.CHAT
                                                }, enabled = editable) {
                                                    Text(solTr("将原文恢复到草稿", "Restore request to draft"))
                                                }
                                            }
                                        }
                                        else -> TextButton(::leave) { Text(solTr("返回", "Back")) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (!visible || !client.current()) return
    val confirmWindow = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    discardDraft?.let { after ->
        AlertDialog(properties = confirmWindow, onDismissRequest = { discardDraft = null },
            title = { Text(solTr("放弃未发送的草稿？", "Discard unsent draft?")) },
            text = { Text(solTr("离开 Dot 后无法恢复这条草稿。", "This draft can't be recovered after leaving Dot.")) },
            confirmButton = { TextButton({
                discardDraft = null
                if (client.current() && visible && action == null) after()
            }) { Text(solTr("放弃草稿并继续", "Discard and continue")) } },
            dismissButton = { TextButton({ discardDraft = null }) { Text(solTr("保留", "Keep")) } })
    }
    pendingDelete?.let { item ->
        AlertDialog(properties = confirmWindow, onDismissRequest = { pendingDelete = null },
            title = { Text(solTr("删除这项任务？", "Delete this task?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(solTr("任务和回复将从工作区永久删除。", "This permanently deletes the task and reply from your workspace."))
                }
            }, confirmButton = {
                TextButton(onClick = { pendingDelete = null; request(DotAction.UPDATE, item, "forget") }) {
                    Text(solTr("删除", "Delete"), color = MaterialTheme.colorScheme.error)
                }
            }, dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(solTr("保留", "Keep")) } })
    }
    pendingCancel?.let { item ->
        fun cancelTask(recover: Boolean) {
            pendingCancel = null
            if (ready && client.current() && board?.tasks?.singleOrNull { it.id == item.id } == item)
                request(DotAction.UPDATE, item, "cancel", recoverDraft = recover)
        }
        AlertDialog(properties = confirmWindow, onDismissRequest = { pendingCancel = null },
            title = { Text(solTr("取消这项等待中的任务？", "Cancel this pending task?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(solTr("取消后将不再接收该任务的回复。恢复原文会保留已有草稿，需要你再次确认发送。",
                        "Cancelling prevents later replies. Restoring keeps your current draft and leaves sending up to you."))
                }
            },
            confirmButton = {
                TextButton({ cancelTask(true) }) { Text(solTr("取消并恢复草稿", "Cancel and restore draft")) }
            },
            dismissButton = {
                TextButton({ pendingCancel = null }) { Text(solTr("返回", "Back")) }
                TextButton({ cancelTask(false) }) { Text(solTr("仅取消任务", "Cancel task only")) }
            })
    }
    if (confirmLeave) {
        val discard = localReply != null && ready
        val asking = dotRequestMayContinueInBackground(action)
        AlertDialog(properties = confirmWindow, onDismissRequest = { confirmLeave = false },
            title = { Text(when {
                discard -> solTr("清除本地回复？", "Discard the local reply?")
                asking -> solTr("要让伙伴继续回复吗？", "Keep working on this reply?")
                else -> solTr("停止等待？", "Stop waiting?")
            }) },
            text = { Text(if (discard) solTr("清除后可能无法找回，请先复制。", "You may lose this reply. Copy it first.")
                else if (asking) solTr("后台继续后，重新打开智能伙伴可查看进度。停止生成会恢复草稿，已提交的请求可能产生用量，请先刷新核对。",
                    "Reopen Dot to check progress. Stopping restores your draft. Usage may already apply. Refresh before retrying.")
                else solTr("请求可能已提交并产生用量。下次先核对任务，避免重复发送。", "This request may already incur usage. Check tasks before sending again.")) },
            confirmButton = { TextButton(onClick = {
                if (!confirmLeave || !client.current() || !visible ||
                    discard != (localReply != null && ready) || asking != dotRequestMayContinueInBackground(action)) return@TextButton
                confirmLeave = false
                if (discard) {
                    request(DotAction.REFRESH, discard = localReply ?: return@TextButton)
                } else {
                    if (asking) {
                        if (replyTicket?.result?.isCompleted == true) return@TextButton
                        replyTicket?.let { replies.stop(it) }
                        replyTicket = null
                    }
                    stop()
                }
            }) { Text(when {
                discard -> solTr("清除并刷新", "Discard and refresh")
                asking -> solTr("停止生成", "Stop reply")
                else -> solTr("停止等待", "Stop waiting")
            }, color = MaterialTheme.colorScheme.error) } },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(solTr("返回", "Back")) }
                if (asking && replyTicket != null && draft.isBlank()) {
                    TextButton(::continueInBackground) { Text(solTr("后台继续", "Continue in background")) }
                }
            })
    }
}

@Composable
private fun DotStart(look: DotAppearance, model: String?, ready: Boolean, open: () -> Unit, models: () -> Unit, official: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        DotPortrait(look, Modifier.size(88.dp))
        Text(solTr("你好，我是 Dot", "Hi, I’m Dot"), style = type.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(solTr("把想法、问题或待办发给我。你可以随时回来接着聊，也可以约个时间让我提醒你。",
            "Send an idea, a question or a task. Pick up the conversation anytime or set a reminder to follow up."),
            style = type.bodyLarge)
        Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(solTr("codex go 独立工作区", "Independent codex go workspace"), fontWeight = FontWeight.SemiBold)
                Text(solTr("同意后读取工作区。名称、偏好、消息和回复会同步到 codex go。请勿填写敏感信息。",
                    "Opening loads your workspace. Your name, preferences, messages and replies sync to codex go. Leave out sensitive information."),
                    style = type.bodyMedium)
                Text(solTr("所选模型会收到本条消息、偏好和近期对话，可能产生用量。切换应用后可返回查看进度。",
                    "Your selected model receives this message, preferences and recent chats. Usage may apply. You can switch apps and return to check progress."),
                    style = type.bodyMedium)
                DotOption(solTr("对话模型", "Model"), model ?: solTr("选择模型", "Choose a model"), ready, models)
            }
        }
        Button(open, Modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = ready,
            colors = ButtonDefaults.buttonColors(containerColor = c.onSurface, contentColor = c.surface)) {
            Text(solTr("同意并打开", "Agree and open"))
        }
        TextButton(official, enabled = ready) { Text(solTr("在 ChatGPT 中使用官方 Dot", "Use the official Dot in ChatGPT")) }
    }
}

@Composable
private fun DotProfile(
    name: String, editName: (String) -> Unit, prefs: String, editPrefs: (String) -> Unit, enabled: Boolean, onSave: () -> Unit,
) {
    Text(solTr("告诉助手你习惯的回答方式。保存后会用于后续对话，请勿包含敏感信息。",
        "Describe how you like your answers. Saved preferences apply to future chats. Leave out sensitive information."),
        style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(name, editName, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(solTr("助手名称", "Assistant name")) },
        supportingText = { Text("${dotLength(name.trim())} / 28") },
        isError = name.isBlank() || dotLength(name.trim()) > 28)
    OutlinedTextField(prefs, editPrefs, Modifier.fillMaxWidth(), enabled = enabled, minLines = 4, maxLines = 8,
        label = { Text(solTr("长期偏好", "Preferences")) },
        placeholder = { Text(solTr("例如，先给结论，再列出三个可执行的步骤。", "For example, lead with the answer and give three next steps.")) },
        supportingText = { Text("${dotLength(prefs)} / 1200") }, isError = dotLength(prefs) > 1200)
    Button(onSave, Modifier.fillMaxWidth(), enabled = enabled && dotCanEdit(name, prefs)) { Text(solTr("保存", "Save")) }
}

@Composable
private fun DotProgress(action: DotAction, stage: DotStage) {
    val label = when (action) {
        DotAction.OPEN, DotAction.REFRESH -> solTr("读取工作区", "Loading workspace")
        DotAction.PROFILE -> solTr("保存偏好", "Saving preferences")
        DotAction.UPDATE -> solTr("更新任务", "Updating task")
        DotAction.SAVE_REPLY -> solTr("正在核对并保存原回复", "Checking and saving your reply")
        DotAction.ASK -> when (stage) {
            DotStage.SYNC -> solTr("1/3  同步任务", "1/3  Syncing task")
            DotStage.THINK -> solTr("2/3  生成回复", "2/3  Generating reply")
            DotStage.SAVE -> solTr("3/3  保存回复", "3/3  Saving reply")
        }
    }
    Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
    if (action == DotAction.ASK) Text(solTr(
        "可以切换应用或熄屏，返回查看回复。若系统停止进程，请刷新工作区后再决定是否重试。",
        "You can switch apps or turn off the screen. Return to check the reply. If Android stops the process, refresh the workspace before deciding whether to retry.",
    ), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DotNotice(code: String) {
    val text = when (code) {
        "account" -> solTr("工作区无法验证登录。请返回账号设置，重新登录后再打开智能伙伴。", "Workspace sign-in could not be verified. Sign in again in account settings, then reopen Dot.")
        "full" -> solTr("任务已满，删除不用的任务后再继续。", "Delete a task to make room.")
        "model" -> solTr("未能获取回复。先刷新核对任务，再检查模型设置。", "No reply received. Refresh to check tasks, then check your model settings.")
        "conflict", "missing" -> solTr("工作区已有变更，请刷新核对。", "The workspace changed. Refresh to check.")
        "invalid" -> solTr("内容不符合要求，请检查长度或格式。", "Check the length and format.")
        "unsaved" -> solTr("同步结果未确认。再次保存只核对原任务，不会重新调用模型。", "Sync was not confirmed. Saving again checks the original task without calling the model again.")
        "recovery" -> solTr("无法确认本机加密记录。请先复制可见回复，检查存储后重试。", "Local storage could not be verified. Copy any visible reply and check storage before retrying.")
        "busy" -> solTr("工作区暂时繁忙，请稍后重新打开或刷新核对。", "The workspace is busy. Reopen or refresh it in a moment.")
        "uncertain" -> solTr("请求可能已提交。请先刷新核对，避免重复发送。", "The request may have gone through. Refresh before sending again.")
        "interrupted" -> solTr("读取已中断，请重新打开或刷新。", "Loading stopped. Open or refresh to try again.")
        else -> solTr("连接暂时不可用，请检查网络再试。", "Could not connect. Check your network and try again.")
    }
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

internal data class DotAlertPermissions(
    val listener: Boolean, val post: Boolean, val app: Boolean, val channel: Boolean,
) {
    val display: Boolean get() = post && app && channel
}

private fun dotAlertPermissions(app: SolNextApp, component: ComponentName): DotAlertPermissions {
    val manager = app.getSystemService(NotificationManager::class.java)
    return DotAlertPermissions(
        listener = runCatching { manager?.isNotificationListenerAccessGranted(component) == true }.getOrDefault(false),
        post = Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        app = runCatching { manager?.areNotificationsEnabled() == true }.getOrDefault(false),
        channel = runCatching {
            val channel = manager?.getNotificationChannel(DotAlerts.CHANNEL_ID)
            channel == null || (channel.importance != NotificationManager.IMPORTANCE_NONE &&
                channel.group?.let { manager.getNotificationChannelGroup(it)?.isBlocked } != true)
        }.getOrDefault(false),
    )
}

private data class DotInboxSnapshot(
    val permissions: DotAlertPermissions, val enabled: Boolean, val alerts: List<DotAlert>,
)

@Composable
private fun DotInbox(app: SolNextApp, current: () -> Boolean) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val life = LocalLifecycleOwner.current.lifecycle
    val component = remember(app) { ComponentName(app, SolNoticeListenerService::class.java) }
    val changes by DotAlerts.changes.collectAsState()
    val connected by SolNoticeListenerService.connected.collectAsState()
    val scope = rememberCoroutineScope()
    var changing by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirmOff by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    DisposableEffect(life) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer) }
    }
    // Preference I/O and the Android permission queries must not stall typing or navigation.
    val snapshot by produceState<DotInboxSnapshot?>(null, refresh, changes, connected) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val enabled = current() && DotAlerts.enabled(app)
                val items = if (enabled && current()) DotAlerts.items(app) else emptyList()
                DotInboxSnapshot(dotAlertPermissions(app, component), enabled, items)
            }.getOrNull()
        }
        if (current()) {
            value = result
            if (result == null) failed = true
        }
    }
    val (permissions, enabled, alerts) = snapshot ?: run {
        if (failed) TextButton(onClick = { failed = false; refresh++ }) {
            Text(solTr("未能读取本机状态，点按刷新", "Could not read local status. Tap to refresh."))
        } else LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    fun change(block: () -> Unit) {
        if (!current() || changing) return
        changing = true
        scope.launch {
            failed = withContext(Dispatchers.IO) {
                if (current()) runCatching(block).isFailure else false
            }
            changing = false
            refresh++
        }
    }
    fun settings(vararg choices: Intent) {
        if (!current()) return
        failed = choices.none { intent ->
            runCatching { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        }
    }
    fun listenerSettings() {
        val all = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        if (Build.VERSION.SDK_INT >= 30) settings(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString()), all,
        ) else settings(all)
    }
    fun displaySettings() {
        val notifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
        val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.packageName, null))
        if (permissions.app && !permissions.channel) settings(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, DotAlerts.CHANNEL_ID), notifications, info,
        ) else settings(notifications, info)
    }
    Text(solTr("仅在这台手机上", "Only on this phone"), style = type.titleLarge)
    Text(solTr("从 Gmail、Google 日历和 Outlook 的新通知中识别截止时间或变更。只看通知摘要，不读取邮箱历史或完整正文，不上传，也不会代你回复。",
        "Spot deadlines and changes in new Gmail, Google Calendar and Outlook notifications. Only notification previews are used. No mailbox history, full messages, uploads or replies."),
        style = type.bodyMedium)
    Text(solTr("无需打开云端工作区。Android 的通知使用权范围更广，主动消息只处理以上来源。",
        "No cloud workspace needed. Android grants broader notification access. Local alerts only process the sources above."),
        style = type.bodySmall, color = colors.onSurfaceVariant)
    if (failed) Text(solTr("未能完成操作，请在系统设置中核对权限。", "Could not complete the action. Check Android settings."),
        color = colors.error, style = type.bodyMedium)
    if (!enabled) {
        Button(onClick = { change { DotAlerts.setEnabled(app, true) } }, enabled = !changing, modifier = Modifier.fillMaxWidth()) {
            Text(solTr("开启本机主动消息", "Enable local alerts"))
        }
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                !permissions.listener -> solTr("已开启，等待通知使用权", "On · waiting for access")
                !connected -> solTr("已授权，等待系统连接", "Access granted · waiting for Android")
                !permissions.display -> solTr("已开启，仅在收件箱显示", "On · inbox only")
                else -> solTr("已开启", "On")
            }, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { confirmOff = true }, enabled = !changing) {
                Text(solTr("关闭并清空", "Turn off and clear"), color = colors.error)
            }
        }
    }
    Surface(shape = RoundedCornerShape(18.dp), color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
            DotPermissionRow(solTr("读取新通知", "Notification access"), permissions.listener,
                enabled || permissions.listener, ::listenerSettings)
            HorizontalDivider(color = colors.outlineVariant)
            DotPermissionRow(solTr("显示提醒", "Show notifications"), permissions.display,
                enabled || permissions.display, ::displaySettings)
            if (enabled && !permissions.post && Build.VERSION.SDK_INT >= 33) {
                OutlinedButton(onClick = {
                    if (current()) failed = runCatching { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }.isFailure
                }, modifier = Modifier.fillMaxWidth()) { Text(solTr("授权显示提醒", "Allow notifications")) }
            }
        }
    }
    if (!enabled) {
        Text(solTr("关闭主动消息不会修改系统权限。你可以在上方管理已授权的权限。",
            "Turning off alerts leaves Android permissions unchanged. Review existing permissions above."),
            style = type.bodySmall, color = colors.onSurfaceVariant)
        return
    }
    Text(solTr("收件箱", "Inbox"), style = type.titleMedium, fontWeight = FontWeight.SemiBold)
    if (alerts.isEmpty()) {
        Text(if (permissions.listener) solTr("还没有提醒。收到符合条件的新通知后会显示在这里。",
            "No alerts yet. New matching notifications will appear here.")
            else solTr("请先在系统设置中授予通知使用权。", "Grant notification access in Android settings first."),
            style = type.bodyMedium, color = colors.onSurfaceVariant)
    }
    alerts.forEach { item ->
        key(item.id) {
            Surface(shape = RoundedCornerShape(18.dp), color = colors.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val whenText = remember(item.createdMs) {
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.createdMs))
                    }
                    Text(item.source + "  ·  " + whenText, style = type.labelMedium, color = colors.primary)
                    Text(item.text)
                    TextButton({ change { DotAlerts.dismiss(app, item.id) } }, Modifier.align(Alignment.End)) {
                        Text(solTr("已处理", "Mark handled"))
                    }
                }
            }
        }
    }
    if (confirmOff) AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { confirmOff = false },
        title = { Text(solTr("关闭并清空提醒？", "Turn off and clear alerts?")) },
        text = { Text(solTr("本机当前账号的提醒会被删除。系统权限保留，可另行关闭。",
            "This removes alerts for this account on this phone. Android permissions can be revoked separately.")) },
        confirmButton = {
            TextButton({
                confirmOff = false
                change { DotAlerts.setEnabled(app, false) }
            }) { Text(solTr("关闭并清空", "Turn off and clear"), color = colors.error) }
        },
        dismissButton = { TextButton({ confirmOff = false }) { Text(solTr("保留", "Keep")) } },
    )
}

@Composable
private fun DotPermissionRow(label: String, granted: Boolean, enabled: Boolean, settings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.Medium)
            Text(if (granted) solTr("已允许", "Allowed") else solTr("未允许", "Not allowed"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(settings, enabled = enabled) { Text(solTr("系统设置", "Settings")) }
    }
}
