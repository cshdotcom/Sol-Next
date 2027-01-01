// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.BuildConfig
import ai.sol.next.skydive.CodexVoiceHandoffs
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.bg.MobileScreenOwner
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.bridge.CodexMobileHost
import ai.sol.next.bridge.MobileCodexBrowser
import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.canvas.orbit.*
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.webkit.*
import android.widget.Toast
import ai.sol.next.os.SolPermissionBootstrap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONObject

/** The local document reports the space between its app bar and its real composer. */
internal data class ComposerSpace(
    val left:Float=0f, val right:Float=1f, val top:Float=.08f, val bottom:Float=.7f,
    val available:Boolean=false,
) {
    companion object {
        fun from(data:JSONObject):ComposerSpace {
            fun ratio(name:String):Float=data.optDouble(name,0.0).takeIf { it.isFinite() }
                ?.toFloat()?.coerceIn(0f,1f) ?: 0f
            val x=ratio("x")
            val y=ratio("y")
            val end=ratio("right")
            val base=ratio("bottom")
            return measured(x,end,y,base,data.optBoolean("available"))
        }
        fun measured(x:Float, end:Float, y:Float, base:Float, available:Boolean) =
            ComposerSpace(x,end,y,base,available && end-x>.22f && base-y>.09f)
    }
}

// The WebView and the task card share the inset viewport. Measure the card against
// that viewport as the IME animates, without subcomposing the WebView every frame.
private fun taskCardBounds(space: State<ComposerSpace>) = Modifier.fillMaxSize().layout { child, constraints ->
    val area = space.value
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
    val height = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
    val side = 12.dp.roundToPx()
    val gap = 8.dp.toPx()
    val start = maxOf(side, (width * area.left).roundToInt())
    val end = maxOf(side, (width * (1f - area.right)).roundToInt())
    val top = (height * area.top + gap).roundToInt()
    val bottom = (height * (1f - area.bottom) + gap).roundToInt()
    // The last web measurement may briefly predate a viewport shrink.
    val card = child.measure(Constraints.fixed(
        (width - start - end).coerceAtLeast(0), (height - top - bottom).coerceAtLeast(0),
    ))
    layout(width, height) { card.placeRelative(start, top) }
}.clipToBounds()

// Only chat's vertical limits come from the composer. Horizontal safe areas and
// rotation/split-screen sizes are measured against the actual overlay window.
// Keep availability from the full rectangle, including its minimum width check.
internal fun ComposerSpace.chatPreviewSpace(): ComposerSpace =
    if (left == 0f && right == 1f) this else copy(left = 0f, right = 1f)

/**
 * Pure hit-test deciding whether a native WebView tap landed inside the chat composer strip
 * so Display-0 IME focus restoration runs even if `document.activeElement` is already focused.
 */
internal fun isWebTouchInComposerZone(touchY: Float, viewHeight: Int, space: ComposerSpace): Boolean {
    if (viewHeight <= 0 || !touchY.isFinite()) return false
    val yFrac = (touchY / viewHeight.toFloat()).coerceIn(0f, 1f)
    return if (space.available && space.bottom in 0.25f..0.98f) {
        yFrac >= (space.bottom - 0.03f)
    } else {
        yFrac >= 0.72f
    }
}

// Moving WebView geometry is only read by the preview's layout. The parent needs
// visibility transitions, not the IME trajectory or each line added to the draft.
internal class ChatPreviewBounds(bounds: State<ComposerSpace>) {
    val available by derivedStateOf(structuralEqualityPolicy()) { bounds.value.available }
    val area by derivedStateOf(structuralEqualityPolicy()) { bounds.value.chatPreviewSpace() }
}

@Composable
private fun ChatPreviewAtComposer(
    app: SolNextApp, screens: List<MobileScreen>, preferred: String?, bounds: State<ComposerSpace>, visible: Boolean,
    owner: String?, chatPath: String,
    cliBusy: Boolean, voiceActive: Boolean,
    revealEvent: Pair<Long, String>? = null,
) {
    val preview = remember(bounds) { ChatPreviewBounds(bounds) }
    MobileChatPreview(app, screens, preferred, preview, visible, owner, chatPath, revealEvent,
        cliBusy = cliBusy, voiceActive = voiceActive)
}

/** A private, origin-bound channel. Only the top-level, local document receives a port. */
internal class PhonePort(private val target: CodexMobileHost.Endpoint, val receive:(JSONObject)->Unit) {
    private var port:WebMessagePort?=null
    var layoutSink: PhoneLayoutSink? = null
    private var lastState: String? = null
    var acknowledged by mutableStateOf(false)
        private set
    // Replies are scoped to this exact WebMessagePort. A late reply must never
    // trigger a reconnect, commit a second change, or overwrite another draft.
    private var switchReply: Pair<String,CompletableDeferred<JSONObject>>? = null
    suspend fun exchange(data: JSONObject, token: String, timeoutMs: Long): JSONObject? {
        if (!acknowledged || port == null || switchReply != null) return null
        val reply = CompletableDeferred<JSONObject>()
        switchReply = token to reply
        return try {
            post(data.put("token",token))
            withTimeoutOrNull(timeoutMs) { reply.await() }
        } finally {
            if (switchReply?.second === reply) {
                switchReply = null
                if (data.optString("type") == "model-switch" && !reply.isCompleted) {
                    post(JSONObject().put("type","model-switch-cancel").put("token",token))
                }
            }
        }
    }
    fun attach(view:WebView) {
        close()
        val ports=view.createWebMessageChannel()
        port=ports[0]
        ports[0].setWebMessageCallback(object: WebMessagePort.WebMessageCallback() {
            override fun onMessage(incoming:WebMessagePort, message:WebMessage) {
                if (ports[0] !== port) return
                val raw=runCatching { message.data }.getOrNull()?.takeIf { it.length<=MobileDraft.MAX_FRAME } ?: return
                val sink = layoutSink
                if (sink != null && dispatchPhoneLayout(raw, sink)) return
                val request=runCatching { JSONObject(raw) }.getOrNull() ?: return
                if (request.optString("type")=="ready") {
                    lastState = null
                    acknowledged=true
                }
                if (request.optBoolean("automatic") || request.optString("type") == "model-switched") {
                    val pending = switchReply ?: return
                    if (request.optString("token") == pending.first) pending.second.complete(request)
                    return
                }
                receive(request)
            }
        })
        try {
            view.postWebMessage(WebMessage("codex.mobile/1", arrayOf(ports[1])),Uri.parse(target.origin))
        } catch (failure: Throwable) {
            close()
            webCall { ports[1].close() }
            throw failure
        }
    }
    fun post(data:JSONObject) {
        val channel = port ?: return
        val state = data.optString("type") == "state"
        if (state && !acknowledged) return
        val payload = data.toString()
        if (state && payload == lastState) return
        runCatching { channel.postMessage(WebMessage(payload)) }.onSuccess {
            if (state) lastState = payload
        }
    }
    fun close() {
        switchReply?.second?.cancel()
        switchReply = null
        runCatching { port?.close() }
        port=null
        lastState=null
        acknowledged=false
    }
}

// One generic notice only. Account binding, offers and balances never cross the WebMessagePort.
private class PhoneModelNotice(
    private val app: SolNextApp,
    private val account: SolAccountAuthManager.SolUserAccount,
) {
    private val prefs by lazy { app.getSharedPreferences("model_notice_v1", android.content.Context.MODE_PRIVATE) }
    private val preference by lazy { SolSettingsStore.modelReviewId(account.uid) }
    private var checkedAt: Long? = null
    private var dismissed = false
    var available by mutableStateOf(false)
        private set

    private fun current() = app.auth.account.value === account && account.uid.isNotBlank() &&
        account.sessionToken.isNotBlank() && app.activeManagedModel() == null

    fun dismiss() {
        if (!current() || !available) return
        dismissed = true
        available = false
        // The preference file was opened off main before the first notice was allowed.
        prefs.edit().putBoolean(preference, true).apply()
    }

    fun invalidate() {
        checkedAt = null
        available = false
    }

    suspend fun refresh() {
        if (!current() || dismissed) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (checkedAt?.let { now - it in 0L..120_000L } == true) return
        available = false
        // Let the composer become interactive before doing any I/O. Never poll while typing.
        delay(900)
        try {
            dismissed = withContext(Dispatchers.IO) { prefs.getBoolean(preference, false) }
            if (dismissed || !current()) return
            SolModelServiceClient(app, account).use { client ->
                val offer = client.status().models.featuredAstra()?.takeIf { it.matchesAstraPromotion() }
                if (client.current() && current() && !dismissed) available = offer != null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No service, permission or network means no offer. Do not disturb the current route.
            available = false
        }
        checkedAt = android.os.SystemClock.elapsedRealtime()
    }
}

// Android 11+ supplies the final keyboard bounds before the first animation
// frame. Size the document for that endpoint once. Let the IME animate on its
// own surface and keep the existing Android 10 insets fallback.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Modifier.workspaceImeInsets(): Modifier =
    if (android.os.Build.VERSION.SDK_INT >= 30) windowInsetsPadding(WindowInsets.imeAnimationTarget)
    else imePadding()

// Chromium can request the keyboard while submitting a voice draft even
// after the host WebView has lost focus. A real touch in the editor restores
// that focus on ACTION_DOWN. Never hide the keyboard from a focused editor.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DismissUnfocusedVoiceIme(view: WebView?, speech: CodexConversationVoice) {
    if (view == null || !speech.active || speech.phase == CodexConversationVoice.Phase.DESKTOP) return
    val keyboard = LocalSoftwareKeyboardController.current
    val showing = WindowInsets.isImeVisible
    LaunchedEffect(view, showing) {
        if (showing && speech.active && view.isAttachedToWindow && !view.hasFocus()) {
            SolImeFocusHelper.cancelPendingIme(view)
            keyboard?.hide()
        }
    }
}

@Composable
internal fun CodexMobileRoot(
    app:SolNextApp, dark:Boolean, nativePanel:Boolean, nativeDialog:Boolean, osConnected:Boolean, permissionTick:Int,
    onMic:()->Unit, onCalls:()->Unit, onPair:()->Unit, onOpenNative:(String)->Unit,
    onThemeChanged:(Boolean)->Unit = {},
    sharedText: String? = null, onTextConsumed: () -> Unit = {},
    sharedFiles: SharedUrisEvent? = null, onFilesConsumed: (Long) -> Unit = {},
    taskRequested: Boolean = false, onTaskConsumed: () -> Unit = {},
) {
    // Android resolves the user's preference before the first document exists.
    // The renderer can choose its own appearance, but that value must never
    // become the system-theme input for a new document on reconnect.
    var renderedDark by remember { mutableStateOf<Boolean?>(null) }
    val webDark = renderedDark ?: dark
    var permissionPage by rememberSaveable { mutableStateOf<MobilePermissionPage?>(null) }
    val permissions = permissionPage != null
    val native = nativePanel || nativeDialog
    val covered = mobileWebCovered(nativePanel, nativeDialog, permissions)
    var systemTools by rememberSaveable { mutableStateOf(false) }
    var commandTerminal by rememberSaveable { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var community by remember { mutableStateOf(false) }
    var dotOpen by remember { mutableStateOf(false) }
    var alertsFirst by remember { mutableStateOf(false) }
    var taskListFirst by remember { mutableStateOf(false) }
    val alertRequest by dotAlertRequest.collectAsState()
    val followUp by dotCheckInRequest.collectAsState()
    var homeConsidered by rememberSaveable { mutableStateOf(false) }
    var officialDot by remember { mutableStateOf<Boolean?>(null) }

    val context = LocalContext.current
    val owner = remember(app) { app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" } }
    LaunchedEffect(app, owner) { app.longScreenTasks.refresh() }
    val scheduleConsent by app.longScreenTasks.consent.collectAsState()
    scheduleConsent?.takeIf { it.owner == owner }?.let { pending ->
        AlertDialog(
            onDismissRequest = { pending.approve.complete(false) },
            title = { Text(solTr("确认定期读取虚拟屏", "Allow periodic virtual screen access?")) },
            text = { Text(pending.description) },
            confirmButton = { TextButton(onClick = { pending.approve.complete(true) }) { Text(solTr("允许定期读取", "Allow periodic access")) } },
            dismissButton = { TextButton(onClick = { pending.approve.complete(false) }) { Text(solTr("取消", "Cancel")) } },
        )
    }
    val draft = remember(owner) { MobileDraft() }
    val pathDrafts = remember(owner) { mutableMapOf<String, NativePathDraft>() }
    var latestDraftRev by remember(owner) { mutableLongStateOf(0L) }
    var replyAnimation by remember(owner) { mutableStateOf(false) }
    var animationTouched by remember(owner) { mutableStateOf(false) }
    val animationPrefs = remember(owner) { lazy { app.getSharedPreferences("mobile_motion", android.content.Context.MODE_PRIVATE) } }
    val animationKey = remember(owner) { lazy { SolSettingsStore.modelReviewId(owner.orEmpty().substringBeforeLast('@')) } }
    LaunchedEffect(owner) {
        if (owner != null) {
            val saved = withContext(Dispatchers.IO) { animationPrefs.value.getBoolean(animationKey.value, false) }
            if (!animationTouched) replyAnimation = saved
        }
    }
    val mobileService = remember(app) { app.codexMobileService }
    val mobileServiceState by mobileService.state.collectAsState()
    DisposableEffect(mobileService, owner) {
        if (owner != null) {
            mobileService.attach(owner)
            prepareMobileWebView(app)
        }
        onDispose { if (owner != null) mobileService.detach(owner) }
    }
    val dock=remember(app,owner){MobileTaskWindow(app)}
    LaunchedEffect(dock){dock.watch()}
    val fromWindow by dock.returning.collectAsState()
    var floatingTarget by remember(dock) { mutableStateOf<DockScreen?>(null) }
    var pendingMicDock by remember(dock) { mutableStateOf<MobileTaskWindow?>(null) }
    val micPermissionDockHint = solTr("请在权限与设备中允许麦克风，文字输入仍可用", "Allow microphone in Permissions & devices; text input still works.")
    val requestMic=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){ granted->
        val requested = pendingMicDock
        pendingMicDock = null
        if (requested === dock && dock.ownsSession()) {
            if(granted) dock.show() else Toast.makeText(context, micPermissionDockHint, Toast.LENGTH_SHORT).show()
        }
    }
    val officialSkydiveActive by remember {
        officialSkydiveActiveChanges(ai.sol.next.skydive.SolOfficialSkydiveService.state)
    }.collectAsState(initial = ai.sol.next.skydive.SolOfficialSkydiveService.state.value.active)
    val universalSkydiveActive by remember {
        universalSkydiveActiveChanges(ai.sol.next.skydive.SolUniversalSkydiveService.state)
    }.collectAsState(initial = ai.sol.next.skydive.SolUniversalSkydiveService.state.value.active)
    val officialSkydiveSlotId by remember {
        ai.sol.next.skydive.SolOfficialSkydiveService.state.map { it.activeSlotId }.distinctUntilChanged()
    }.collectAsState(initial = ai.sol.next.skydive.SolOfficialSkydiveService.state.value.activeSlotId)
    val universalSkydiveSlotId by remember {
        ai.sol.next.skydive.SolUniversalSkydiveService.state.map { it.activeSlotId }.distinctUntilChanged()
    }.collectAsState(initial = ai.sol.next.skydive.SolUniversalSkydiveService.state.value.activeSlotId)
    val activeSkydiveSlotId = officialSkydiveSlotId?.takeIf { officialSkydiveActive }
        ?: universalSkydiveSlotId?.takeIf { universalSkydiveActive }
    val skydiveRevealEvent by app.vscreenPool.skydiveRevealEvent.collectAsState()
    val quotes by CodexVoiceHandoffs.pending.collectAsState()
    var desktopLayout by remember(owner) { mutableStateOf(false) }
    // The mobile server can rebind a new origin after restart. Keep the user's
    // layout per account, independent of the current WebView's local storage.
    val layoutPrefs = remember(owner) { lazy { app.getSharedPreferences("codex_desktop_layout", android.content.Context.MODE_PRIVATE) } }
    var layoutRevision by remember(owner) { mutableIntStateOf(0) }
    var chatPath by remember(owner) { mutableStateOf("") }
    var share by remember(owner, sharedText, sharedFiles?.id, taskRequested) { mutableStateOf<MobileShareDraft?>(null) }
    var droppedShare by remember(owner) { mutableStateOf<MobileShareDraft?>(null) }
    val syncedToChatHint = solTr("已同步到 Codex 对话框", "Synced to Codex chat")
    val transferFull = solTr("待同步内容已满，请先返回原会话", "Return to the original chat to finish inserting drafts.")
    fun quote(text: String) {
        if (!CodexVoiceHandoffs.enqueue(owner, text)) Toast.makeText(app, transferFull, Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(owner) {
        onDispose {
            val now = app.auth.account.value?.let { it.uid + "@" + it.loggedInAtMs }
            if (now != owner) CodexVoiceHandoffs.setPath(null, "")
        }
    }
    val voiceActive = officialSkydiveActive || universalSkydiveActive
    val connectWirelessVoiceHint = solTr(
        "请先连接无线调试，即可在独立虚拟屏开启 Skydive 实时语音",
        "Connect Wireless Debugging to start virtual-screen Skydive live voice",
    )
    val launchRealtimeVoice: () -> Unit = {
        if (!app.bgHelper.connected.value) {
            Toast.makeText(context, connectWirelessVoiceHint, Toast.LENGTH_SHORT).show()
            permissionPage = MobilePermissionPage.VIRTUAL_SCREEN
        } else {
            app.appScope.launch(Dispatchers.IO) {
                val official = runCatching {
                    ai.sol.next.skydive.SolOpenAiPkceLogin.hasOfficialChatGptAuth(app)
                }.getOrDefault(false)
                withContext(Dispatchers.Main.immediate) {
                    if (official) {
                        ai.sol.next.skydive.SolOfficialSkydiveService.startOnVirtualScreen(app)
                    } else {
                        ai.sol.next.skydive.SolUniversalSkydiveService.startOnVirtualScreen(app)
                    }
                }
            }
        }
    }
    val requestVoiceMicHint = solTr("请允许麦克风权限以开启实时语音", "Allow microphone permission to start live voice.")
    val requestVoiceMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchRealtimeVoice()
        } else {
            Toast.makeText(context, requestVoiceMicHint, Toast.LENGTH_SHORT).show()
        }
    }
    var leftClient by remember { mutableStateOf(false) }
    var routeChange by remember { mutableStateOf(CodexMobileHost.RouteChange.NONE) }
    LaunchedEffect(owner, routeChange) {
        if (owner != null && routeChange != CodexMobileHost.RouteChange.NONE) app.computerUseShare.stop(owner)
    }
    val applyRoute = routeChange != CodexMobileHost.RouteChange.NONE
    var switchRetry by remember(owner) { mutableIntStateOf(0) }
    var switchReason by remember(owner,routeChange,native) { mutableStateOf("") }
    val pendingModelMessage = solTr("正在切换模型，草稿已保留，尚未发送。", "Switching models. Your draft has not been sent.")
    val missingModelMessage = solTr("请先在模型设置中选择可用模型。草稿已保留。", "Choose an available model in settings. Your draft is safe.")
    val attachmentsMessage = solTr("请先处理草稿中的附件，再应用模型设置。", "Resolve your draft attachments to apply these settings.")
    val draftLengthMessage = solTr("草稿过长，请先保存或缩短草稿。", "Save or shorten your draft before switching.")
    var epoch by remember { mutableIntStateOf(0) }
    var endpoint by remember { mutableStateOf<CodexMobileHost.Endpoint?>(null) }
    var failedRenderer by remember { mutableStateOf<CodexMobileHost.Endpoint?>(null) }
    val rendererRecovery = remember(owner, endpoint) { MobileRendererRecovery() }
    var openAtHome by remember(owner, endpoint) { mutableStateOf(false) }
    var notice by remember { mutableStateOf("正在准备 codex go") }
    var failure by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var interactive by remember { mutableStateOf(false) }
    var channel by remember { mutableStateOf<PhonePort?>(null) }
    var connected by remember { mutableIntStateOf(0) }
    val bounds = remember { mutableStateOf(ComposerSpace()) }
    var space by bounds
    val hasSpace by remember { derivedStateOf(structuralEqualityPolicy()) { bounds.value.available } }
    val cardBounds = remember { taskCardBounds(bounds) }
    var tasks by remember { mutableStateOf(false) }
    val screens = rememberMobileScreens(app)
    var preferredSlot by rememberSaveable(owner, chatPath) { mutableStateOf<String?>(null) }
    val sharingScreen by app.computerUseShare.state.collectAsState()
    val conversationRevision by app.vscreenPool.conversationRevision.collectAsState()
    val conversation = remember(owner, chatPath) {
        val thread = mobileShareThread(chatPath)
        if (owner != null && thread != null) MobileScreenOwner(owner, thread) else null
    }
    val sharedSlot = sharingScreen?.takeIf {
        owner != null && it.belongsTo(owner, mobileShareThread(chatPath))
    }?.slot?.id
    val chatPreview = remember(app, screens, conversation, conversationRevision, preferredSlot,
        activeSkydiveSlotId, sharedSlot, skydiveRevealEvent) {
        val snapshot = app.vscreenPool.snapshot.value
        conversationPreview(screens, conversation?.let(app.vscreenPool::preferredConversationSlot),
            preferredSlot, activeSkydiveSlotId, sharedSlot, skydiveRevealEvent,
            slotForDisplay = { id -> snapshot.slots.firstOrNull { it.displayId == id }?.id }) {
            app.vscreenPool.availableToConversation(it, conversation)
        }
    }
    val livePreview = voiceActive || sharedSlot != null
    val preview = showChatPreview(chatPreview.screens, chatPath, tasks, livePreview)
    var expanded by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(voiceActive, activeSkydiveSlotId) {
        if (voiceActive) expanded = true
    }
    var action by remember { mutableStateOf("运行") }
    var targetToken by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<CodexScreenRequest?>(null) }
    if (app.otaManager.updateUiEnabled) {
        val updatingBlocked = mobileServiceState.busy || running || request != null || screens.any { it.busy }
        DisposableEffect(web, updatingBlocked) {
            val ref = web?.let { java.lang.ref.WeakReference(it) }
            app.otaManager.chatView = ref
            app.otaManager.chatBusy = updatingBlocked
            onDispose {
                if (app.otaManager.chatView === ref) {
                    app.otaManager.chatView = null
                    app.otaManager.chatBusy = false
                }
            }
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val palette = rememberOrbitPalette(webDark)
    val bg = if(webDark) Color(0xff141414) else Color.White
    val fg = if(webDark) Color.White else Color(0xff191919)
    val visible = !native && !permissions && !diagnostics && !community && !dotOpen && officialDot==null && !systemTools && !commandTerminal
    val lifecycle=LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val account by app.auth.account.collectAsState()
    val voiceScope = rememberCoroutineScope()
    val activeLang = LocalSolLanguage.current
    val appLanguagePref by app.settings.appLanguage.collectAsState()
    val ownerUid = remember(owner) { owner?.substringBeforeLast('@')?.takeIf { it.isNotBlank() } }
    LaunchedEffect(failure, ownerUid) {
        if (failure != null) ai.sol.next.kernel.MobileDiagnostics.record(app, ownerUid, "runtime_error")
    }
    val webLocaleSyncTick by SolEmbeddedAgentRuntime.webLocaleSyncTick.collectAsState()
    val notices = remember(owner, channel, activeLang) { MobileDesktopNotices(app, activeLang) }
    DisposableEffect(notices) { onDispose { notices.clear() } }
    var requestedDisplay by remember(owner, channel) { mutableStateOf(false) }
    val allowDisplay by app.settings.keepScreenOnDuringTask.collectAsState()
    val displayActive = requestedDisplay && allowDisplay && visible && interactive && failure == null &&
        lifecycle.value == Lifecycle.State.RESUMED && channel?.acknowledged == true &&
        owner != null && owner == account?.let { it.uid + "@" + it.loggedInAtMs }
    DisposableEffect(web, displayActive) {
        val view = web
        if (displayActive) view?.keepScreenOn = true
        onDispose { if (displayActive) view?.keepScreenOn = false }
    }
    LaunchedEffect(lifecycle.value, notices) {
        if (lifecycle.value == Lifecycle.State.RESUMED) notices.clear()
    }
    val allowSpeech = visible && !tasks && !voiceActive && failure == null && request == null &&
        !applyRoute && scheduleConsent == null && owner != null && account != null &&
        interactive && channel?.acknowledged == true && lifecycle.value == Lifecycle.State.RESUMED
    val canSpeak by rememberUpdatedState(allowSpeech)
    val latestActiveLang by rememberUpdatedState(activeLang)
    // Keep conversation voice controller bound to conversation/connection lifecycle, NOT `activeLang` (P2-02 / R2-P2-07).
    var retryVoicePath by remember(owner, channel, epoch, connected) { mutableStateOf("") }
    val speech = remember(owner, channel, epoch, connected) {
        val client = channel
        CodexConversationVoice(app, voiceScope, valid = {
            canSpeak && client != null && client === channel && client.acknowledged &&
                lifecycle.value == Lifecycle.State.RESUMED &&
                app.auth.account.value?.let { it.uid + "@" + it.loggedInAtMs } == owner
        }, post = { client?.post(it) }, languageProvider = { latestActiveLang }, offerRetry = { retryVoicePath = it })
    }
    DisposableEffect(speech) { onDispose { speech.stop() } }
    var desktopVoiceRequest by remember(speech) { mutableStateOf(false) }
    var voicePermission by remember(speech) { mutableStateOf("") }
    var voiceReady by remember(speech) { mutableStateOf("") }
    val deniedMic = solTr("语音对话需要麦克风权限，可在系统设置中允许后重试", "Allow microphone access in system settings, then try again.")
    val enterThread = solTr("请先打开已有对话，再开启桌面语音", "Open an existing chat to start desktop voice.")
    val onlyOffline = solTr("当前仅使用本机语音，请在对话中使用语音按钮", "Local voice only is on. Use the voice button in chat.")
    val voiceWrongChat = solTr("对话已切换，请在当前对话重新点语音", "The chat changed. Tap voice in the current chat.")
    val voiceUnavailable = solTr("对话尚未就绪，请回到当前对话后再试", "Chat isn't ready. Return to your conversation and try again.")
    var micDenied by remember(speech) { mutableStateOf(false) }
    // Reliable full ordered locale-list + explicit override synchronization (P1-02 / P1-03 / P1-07).
    var systemLocaleRevision by remember(owner, endpoint) { mutableLongStateOf(0L) }
    var pendingSystemLocale by remember(owner, endpoint) { mutableStateOf<Pair<Long, SystemLocaleSyncPayload>?>(null) }
    var lastAckedSystemLocale by remember(owner, endpoint) { mutableStateOf<SystemLocaleSyncPayload?>(null) }
    var lastAckedSystemLocaleForEndpoint by remember(owner, endpoint) { mutableStateOf<SystemLocaleSyncPayload?>(null) }
    var lastDispatchedConnection by remember(owner, endpoint) { mutableIntStateOf(-1) }
    var lastDispatchedPayload by remember(owner, endpoint) { mutableStateOf<SystemLocaleSyncPayload?>(null) }
    var lastDispatchedRetryNonce by remember(owner, endpoint) { mutableIntStateOf(-1) }
    var lastDispatchedSyncTick by remember(owner, endpoint) { mutableLongStateOf(-1L) }
    var systemLocaleRetryNonce by remember(owner, endpoint) { mutableIntStateOf(0) }
    var lastWebPrefRevision by remember(owner, endpoint) { mutableLongStateOf(-1L) }
    var seenStructuredWebPref by remember(owner, endpoint) { mutableStateOf(false) }
    var pendingAndroidOverrideRev by remember(owner, endpoint) { mutableLongStateOf(0L) }
    var expectedAndroidOverrideTag by remember(owner, endpoint) { mutableStateOf<String?>(null) }
    var lastObservedAppLanguagePref by remember(owner, endpoint) { mutableStateOf(appLanguagePref) }
    var lastCommittedFromWebPref by remember(owner, endpoint) { mutableStateOf<String?>(null) }
    var webLocaleDocGeneration by remember(owner, endpoint) { mutableLongStateOf(0L) }
    var webPrefApplySeq by remember(owner, endpoint) { mutableLongStateOf(0L) }
    var localeSyncJob by remember(owner, endpoint) { mutableStateOf<Job?>(null) }
    var wasLocaleBlocked by remember(owner, endpoint) { mutableStateOf(false) }
    var wasResumedForLocale by remember(owner, endpoint) { mutableStateOf(false) }
    val localeBlockedNow = running || speech.active
    LaunchedEffect(localeBlockedNow) {
        if (wasLocaleBlocked && !localeBlockedNow && pendingSystemLocale != null) {
            systemLocaleRetryNonce++
        }
        wasLocaleBlocked = localeBlockedNow
    }
    LaunchedEffect(lifecycle.value) {
        val nowResumed = lifecycle.value == Lifecycle.State.RESUMED
        if (!wasResumedForLocale && nowResumed && pendingSystemLocale != null) {
            systemLocaleRetryNonce++
        }
        wasResumedForLocale = nowResumed
    }
    fun resetWebLocaleDocumentState() {
        webLocaleDocGeneration++
        lastWebPrefRevision = -1L
        seenStructuredWebPref = false
        lastAckedSystemLocale = null
        lastDispatchedConnection = -1
        lastDispatchedPayload = null
        lastDispatchedRetryNonce = -1
        lastDispatchedSyncTick = -1L
    }
    val systemLocaleTagsKey = runCatching {
        android.content.res.Resources.getSystem().configuration.locales.toLanguageTags()
    }.getOrDefault("")
    val localConfigLocaleTagsKey = runCatching {
        androidx.compose.ui.platform.LocalConfiguration.current.locales.toLanguageTags()
    }.getOrDefault("")
    LaunchedEffect(
        systemLocaleTagsKey,
        localConfigLocaleTagsKey,
        appLanguagePref,
        webLocaleSyncTick,
        channel,
        connected,
        lifecycle.value,
        systemLocaleRetryNonce,
    ) {
        val port = channel ?: return@LaunchedEffect
        if (!port.acknowledged || connected <= 0) return@LaunchedEffect
        val codexDir = endpoint?.codexHome
        val syncTickChanged = webLocaleSyncTick != lastDispatchedSyncTick
        val hasPendingNativeSync = codexDir != null && SolEmbeddedAgentRuntime.pendingAppLanguageSync(codexDir) != null
        val prefChangedLocally = appLanguagePref != lastObservedAppLanguagePref &&
            appLanguagePref != lastCommittedFromWebPref
        lastObservedAppLanguagePref = appLanguagePref
        if (appLanguagePref == lastCommittedFromWebPref) {
            lastCommittedFromWebPref = null
        }
        if ((prefChangedLocally || hasPendingNativeSync || syncTickChanged) && codexDir != null) {
            withContext(Dispatchers.IO) {
                SolEmbeddedAgentRuntime.awaitLocaleWritesIdle(codexDir)
            }
        }
        val snapshot = SolEmbeddedAgentRuntime.resolveSystemLocaleSnapshot()
        val isAuto = appLanguagePref.isBlank() || appLanguagePref.equals(SolLanguage.AUTO_CODE, ignoreCase = true)
        val overrideTag = if (isAuto) null else SolLanguage.fromCodeOrNull(appLanguagePref)?.codexLocaleTag
        val desired = SystemLocaleSyncPayload(
            effectiveLocale = snapshot.effectiveLocale,
            preferredLanguages = snapshot.preferredLanguages,
            overrideTag = overrideTag,
            reloadIfAuto = isAuto,
        )
        if (desired != lastAckedSystemLocaleForEndpoint) {
            lastAckedSystemLocaleForEndpoint = null
        }
        if (desired == lastAckedSystemLocale &&
            pendingSystemLocale == null &&
            connected == lastDispatchedConnection &&
            !prefChangedLocally &&
            !syncTickChanged &&
            !hasPendingNativeSync
        ) {
            return@LaunchedEffect
        }
        val shouldDispatch = prefChangedLocally ||
            syncTickChanged ||
            hasPendingNativeSync ||
            connected != lastDispatchedConnection ||
            desired != lastDispatchedPayload ||
            systemLocaleRetryNonce != lastDispatchedRetryNonce
        if (!shouldDispatch) return@LaunchedEffect
        val rev = ++systemLocaleRevision
        pendingSystemLocale = rev to desired
        lastDispatchedConnection = connected
        lastDispatchedPayload = desired
        lastDispatchedRetryNonce = systemLocaleRetryNonce
        lastDispatchedSyncTick = webLocaleSyncTick
        if (prefChangedLocally || hasPendingNativeSync) {
            expectedAndroidOverrideTag = overrideTag
            pendingAndroidOverrideRev = rev
        }
        val allowReloadForDispatch = desired.reloadIfAuto && desired != lastAckedSystemLocaleForEndpoint
        port.post(
            JSONObject()
                .put("type", "system-locale")
                .put("locale", desired.effectiveLocale)
                .put("preferredLanguages", jsonArrayOf(desired.preferredLanguages))
                .put("preferred", jsonArrayOf(desired.preferredLanguages))
                .put("override", desired.overrideTag ?: JSONObject.NULL)
                .put("revision", rev)
                .put("reloadIfAuto", allowReloadForDispatch),
        )
    }
    fun handleSystemLocaleAck(event: JSONObject) {
        val rev = event.optLong("revision", -1L)
        val applied = event.optBoolean("applied", false)
        if (!applied) return
        val pending = pendingSystemLocale
        if (pending != null && (rev < 0L || rev >= pending.first)) {
            lastAckedSystemLocale = pending.second
            lastAckedSystemLocaleForEndpoint = pending.second
            pendingSystemLocale = null
        }
    }
    fun handleWebLanguagePreference(event: JSONObject) {
        val status = event.optString("status", "").trim().lowercase(java.util.Locale.ROOT)
        if ((event.has("ok") && !event.optBoolean("ok", true)) || status == "unavailable") {
            // R2-P2-08: Failed/corrupt locale reads must NEVER reset a user's manual language to Auto.
            return
        }
        val hasRevision = event.has("revision") && !event.isNull("revision")
        val rev = if (hasRevision) event.optLong("revision", -1L) else -1L
        if (hasRevision && rev >= 0L && rev <= lastWebPrefRevision) return
        if (hasRevision && rev >= 0L) lastWebPrefRevision = rev
        seenStructuredWebPref = true

        // Update Android directly from `override` (null = Auto); never infer from `<html lang>` / `effective` (P1-02).
        val rawOverride = if (event.isNull("override")) "" else event.optString("override", "").trim()
        val desiredCode = when {
            rawOverride.isEmpty() || rawOverride.equals(SolLanguage.AUTO_CODE, ignoreCase = true) -> SolLanguage.AUTO_CODE
            else -> SolLanguage.fromCodeOrNull(rawOverride)?.code ?: return
        }
        val normalizedOverrideTag = SolEmbeddedAgentRuntime.toCodexLocaleOverrideOrNull(desiredCode)
        val capturedOwner = owner
        val capturedOwnerUid = ownerUid
        val capturedEndpoint = endpoint
        val capturedDocGen = webLocaleDocGeneration
        val capturedPendingRev = pendingAndroidOverrideRev
        val capturedExpectedTag = expectedAndroidOverrideTag
        val applySeq = ++webPrefApplySeq
        val codexDir = capturedEndpoint?.codexHome
        val nativePending = codexDir?.let { SolEmbeddedAgentRuntime.pendingAppLanguageSync(it) }
        val needsDiskConfirmation = nativePending != null ||
            (capturedPendingRev > 0L && normalizedOverrideTag != capturedExpectedTag)

        fun applyLanguageChoiceOnMain(clearPendingAndroidOverride: Boolean) {
            if (clearPendingAndroidOverride) {
                pendingAndroidOverrideRev = 0L
            }
            lastCommittedFromWebPref = desiredCode
            lastAckedSystemLocale?.let { acked ->
                lastAckedSystemLocale = acked.copy(
                    overrideTag = normalizedOverrideTag,
                    reloadIfAuto = desiredCode == SolLanguage.AUTO_CODE,
                )
            }
            if (app.settings.appLanguage.value != desiredCode) {
                app.settings.setAppLanguage(desiredCode)
            }
        }

        if (!needsDiskConfirmation) {
            localeSyncJob?.cancel()
            if (capturedOwnerUid != null) {
                localeSyncJob = voiceScope.launch(Dispatchers.IO) {
                    val currentOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
                    if ((capturedOwner != null && currentOwner != capturedOwner) ||
                        webPrefApplySeq != applySeq
                    ) return@launch
                    SolEmbeddedAgentRuntime.markExplicitLocaleSelectionForAccount(app, capturedOwnerUid, desiredCode)
                }
            }
            applyLanguageChoiceOnMain(
                clearPendingAndroidOverride = capturedPendingRev > 0L && normalizedOverrideTag == capturedExpectedTag,
            )
            return
        }

        // R3-P2-03: Never acquire SolTomlFileLock or read config.toml on the Main/UI thread.
        localeSyncJob?.cancel()
        localeSyncJob = voiceScope.launch(Dispatchers.IO) {
            if (codexDir == null) return@launch
            val pendingNow = SolEmbeddedAgentRuntime.pendingAppLanguageSync(codexDir)
            if (pendingNow?.inFlight == true) {
                SolEmbeddedAgentRuntime.awaitLocaleWritesIdle(codexDir)
                withContext(Dispatchers.Main.immediate) {
                    val currentOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
                    if ((capturedOwner != null && currentOwner != capturedOwner) ||
                        endpoint !== capturedEndpoint ||
                        webLocaleDocGeneration != capturedDocGen ||
                        webPrefApplySeq != applySeq
                    ) {
                        return@withContext
                    }
                    systemLocaleRetryNonce++
                }
                return@launch
            }
            if (pendingNow != null &&
                !SolEmbeddedAgentRuntime.confirmWebObservedLocaleOverride(codexDir, normalizedOverrideTag)
            ) {
                withContext(Dispatchers.Main.immediate) {
                    val currentOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
                    if ((capturedOwner != null && currentOwner != capturedOwner) ||
                        endpoint !== capturedEndpoint ||
                        webLocaleDocGeneration != capturedDocGen ||
                        webPrefApplySeq != applySeq
                    ) {
                        return@withContext
                    }
                    systemLocaleRetryNonce++
                }
                return@launch
            }
            var clearPendingOverride = false
            if (capturedPendingRev > 0L) {
                if (normalizedOverrideTag == capturedExpectedTag) {
                    clearPendingOverride = true
                } else if (SolEmbeddedAgentRuntime.pendingAppLanguageSync(codexDir) != null) {
                    return@launch
                } else {
                    // Only clear pending Android override once disk confirms Web's newer edit.
                    val onDisk = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codexDir)
                    if (onDisk.status == SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.UNAVAILABLE ||
                        onDisk.override != normalizedOverrideTag
                    ) {
                        return@launch
                    }
                    clearPendingOverride = true
                }
            }
            val currentOwnerBeforePrefs = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
            if (capturedOwner != null && currentOwnerBeforePrefs != capturedOwner) return@launch
            if (capturedOwnerUid != null) {
                SolEmbeddedAgentRuntime.markExplicitLocaleSelectionForAccount(app, capturedOwnerUid, desiredCode)
            }
            withContext(Dispatchers.Main.immediate) {
                val currentOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
                if ((capturedOwner != null && currentOwner != capturedOwner) ||
                    endpoint !== capturedEndpoint ||
                    webLocaleDocGeneration != capturedDocGen ||
                    webPrefApplySeq != applySeq ||
                    pendingAndroidOverrideRev != capturedPendingRev
                ) {
                    return@withContext
                }
                applyLanguageChoiceOnMain(clearPendingAndroidOverride = clearPendingOverride)
            }
        }
    }
    fun handleLegacyWebLocale(event: JSONObject) {
        if (event.has("override")) {
            handleWebLanguagePreference(event)
            return
        }
        if (seenStructuredWebPref) return
        val capturedEndpoint = endpoint ?: return
        val codexDir = capturedEndpoint.codexHome
        val capturedOwner = owner
        val capturedDocGen = webLocaleDocGeneration
        val capturedApplySeq = webPrefApplySeq
        val capturedPendingRev = pendingAndroidOverrideRev
        if (capturedPendingRev > 0L || SolEmbeddedAgentRuntime.pendingAppLanguageSync(codexDir) != null) return
        localeSyncJob?.cancel()
        localeSyncJob = voiceScope.launch(Dispatchers.IO) {
            SolEmbeddedAgentRuntime.awaitLocaleWritesIdle(codexDir)
            val currentOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
            if (capturedOwner != null && currentOwner != capturedOwner) return@launch
            // Backwards-compatible authoritative TOML read only; never reset to Auto when unreadable/corrupt (R2-P2-08).
            val readResult = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codexDir)
            if (readResult.status == SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.UNAVAILABLE) return@launch
            val overrideTag = readResult.override
            val desiredCode = overrideTag?.let { SolLanguage.fromCodeOrNull(it)?.code } ?: SolLanguage.AUTO_CODE
            // Confirm on Dispatchers.IO so SolTomlFileLock/config.toml never touches Main (R3-P2-03).
            if (!SolEmbeddedAgentRuntime.confirmWebObservedLocaleOverride(codexDir, overrideTag)) return@launch
            if (app.settings.appLanguage.value != desiredCode) {
                withContext(Dispatchers.Main.immediate) {
                    val latestOwner = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
                    if ((capturedOwner != null && latestOwner != capturedOwner) ||
                        endpoint !== capturedEndpoint ||
                        webLocaleDocGeneration != capturedDocGen ||
                        webPrefApplySeq != capturedApplySeq ||
                        seenStructuredWebPref ||
                        pendingAndroidOverrideRev > 0L ||
                        SolEmbeddedAgentRuntime.pendingAppLanguageSync(codexDir) != null
                    ) {
                        return@withContext
                    }
                    lastCommittedFromWebPref = desiredCode
                    app.settings.setAppLanguage(desiredCode)
                }
            }
        }
    }
    fun closeComposerForSpeech() {
        web?.let { SolImeFocusHelper.cancelPendingIme(it) }
        keyboard?.hide()
        web?.clearFocus()
    }
    fun acceptsComposerInput() = visible && !speech.active &&
        voicePermission.isEmpty() && voiceReady.isEmpty() && retryVoicePath.isEmpty() && !micDenied
    val requestChatMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) voiceReady = voicePermission
        else { desktopVoiceRequest = false; micDenied = true }
        voicePermission = ""
    }
    fun requestConversationMic(desktop: Boolean) {
        closeComposerForSpeech()
        desktopVoiceRequest = desktop
        if (SolPermissionBootstrap.hasMicrophonePermission(app)) {
            voiceReady = chatPath
        } else {
            voicePermission = chatPath
            requestChatMic.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(speech, allowSpeech, voiceReady, chatPath, lifecycle.value) {
        if (!allowSpeech) speech.stop()
        if (!allowSpeech || retryVoicePath != chatPath) retryVoicePath = ""
        if (voiceReady.isNotEmpty() && lifecycle.value == Lifecycle.State.RESUMED) {
            if (allowSpeech && chatPath == voiceReady) {
                closeComposerForSpeech()
                if (desktopVoiceRequest) speech.startDesktop(chatPath) else speech.start(chatPath)
            } else Toast.makeText(app, voiceUnavailable, Toast.LENGTH_SHORT).show()
            desktopVoiceRequest = false
            voiceReady = ""
        }
    }
    val communityLink = (if (BuildConfig.DEBUG) "http://127.0.0.1:41740/" else "https://dl.solnext.app/community/") +
        "?lang=${Uri.encode(activeLang.codexLocaleTag)}"
    val browserMissing = solTr("无法打开浏览器，请检查系统设置", "No browser available.")
    fun openCommunity() {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(communityLink))
            .addCategory(Intent.CATEGORY_BROWSABLE)) }
            .onFailure { Toast.makeText(context, browserMissing, Toast.LENGTH_SHORT).show() }
    }
    var explainOverlay by remember { mutableStateOf(false) }
    val overlayHint = solTr(
        "系统设置或授权页可能暂时隐藏悬浮窗。若未显示，请在虚拟屏中退出该页面。",
        "Android may hide overlays while Settings or a permission page is open. Leave that page on the virtual screen to restore the overlay.",
    )
    val openFloating = rememberFloatingWindowRequest(app) {
        if (visible && request == null && scheduleConsent == null && dock.ownsSession()) {
            dock.show()
            if (app.vscreenPool.snapshot.value.slots.any { it.displayId > 0 &&
                    (it.isSecureProtected || it.appPkg == "com.android.settings" || it.appPkg.endsWith(".permissioncontroller")) }) {
                Toast.makeText(app, overlayHint, Toast.LENGTH_LONG).show()
            }
        }
    }
    LaunchedEffect(alertRequest, native, permissions, community, request, lifecycle.value, account) {
        val incoming=alertRequest ?: return@LaunchedEffect
        if (native || permissions || community || request!=null || lifecycle.value!=Lifecycle.State.RESUMED)
            return@LaunchedEffect
        if (!dotAlertRequest.compareAndSet(incoming,null)) return@LaunchedEffect
        if (account!=null && incoming.get()===account && ai.sol.next.personal.DotAlerts.enabled(app)) {
            taskListFirst=false
            alertsFirst=true
            dotOpen=true
        }
    }
    // A notification can request navigation only. Never open a cloud session from
    // an intent, or replace an incoming share, a foreground task or an approval.
    LaunchedEffect(followUp, native, permissions, community, request, lifecycle.value, account) {
        val incoming=followUp ?: return@LaunchedEffect
        if (native || permissions || community || request!=null || lifecycle.value!=Lifecycle.State.RESUMED)
            return@LaunchedEffect
        if (!dotCheckInRequest.compareAndSet(incoming,null)) return@LaunchedEffect
        if (account!=null && incoming.get()===account) {
            alertsFirst=false
            taskListFirst=true
            dotOpen=true
        }
    }
    LaunchedEffect(account, lifecycle.value) {
        val user=account ?: return@LaunchedEffect
        if (homeConsidered || lifecycle.value!=Lifecycle.State.RESUMED) return@LaunchedEffect
        homeConsidered=true
        if (!visible || fromWindow!=null || sharedText!=null || sharedFiles!=null || taskRequested ||
            native || tasks || request!=null || alertRequest!=null || followUp!=null) return@LaunchedEffect
        val enabled=withContext(Dispatchers.IO) { dotHomeEnabled(app) }
        if (enabled && app.auth.account.value===user && !dotOpen && !permissions && !community &&
            request==null && !running && !tasks && !applyRoute && !preview && officialDot==null &&
            dock.returning.value==null && app.longScreenTasks.consent.value==null &&
            lifecycle.value==Lifecycle.State.RESUMED) dotOpen=true
    }
    val selectedService by app.managedModelChoice.collectAsState()
    val modelNotice = remember(app, account) { account?.let { PhoneModelNotice(app, it) } }
    val mayShowOffer = visible && interactive && channel?.acknowledged == true &&
        lifecycle.value == Lifecycle.State.RESUMED && request == null && scheduleConsent == null &&
        !tasks && !running && !preview && !applyRoute && failure == null && selectedService == null &&
        account != null && account === app.auth.account.value
    LaunchedEffect(modelNotice, mayShowOffer, selectedService) {
        if (selectedService != null) modelNotice?.invalidate()
        else if (mayShowOffer) modelNotice?.refresh()
    }
    val modelOffer = if (mayShowOffer && modelNotice?.available == true) "plans" else ""
    val shareCommunityCount = visible && interactive && channel?.acknowledged == true &&
        lifecycle.value == Lifecycle.State.RESUMED && account != null && !tasks && !running && !preview && failure == null
    LaunchedEffect(channel, connected, shareCommunityCount) {
        val port = channel ?: return@LaunchedEffect
        if (!shareCommunityCount) return@LaunchedEffect
        while (isActive && port.acknowledged) {
            val totals = withContext(Dispatchers.IO) { MobileCommunityFeed.read() }
            if (!isActive || channel !== port || !port.acknowledged) break
            port.post(JSONObject().put("type", "community-counts")
                .put("downloads", totals?.downloads ?: JSONObject.NULL)
                .put("updatedAt", totals?.updatedAt ?: JSONObject.NULL))
            delay(60_000L)
        }
    }
    var webDocument by remember { mutableIntStateOf(0) }
    var dragExport by remember(owner, endpoint, webDocument, chatPath, desktopLayout, visible) {
        mutableStateOf<DesktopDragRequest?>(null)
    }
    var tabs by remember(epoch) { mutableStateOf(MobileTabs()) }
    val documentTabs = tabs
    DisposableEffect(documentTabs) { onDispose { documentTabs.dispose() } }
    fun replaceDocument() {
        if (owner != null) app.computerUseShare.stop(owner)
        desktopLayout = false
        resetWebLocaleDocumentState()
        // The new port may start sending before Compose runs its next frame.
        tabs.dispose()
        tabs = MobileTabs()
        webDocument++
    }
    LaunchedEffect(mobileServiceState, owner) {
        val state = mobileServiceState
        if (state.owner != owner || owner == null) return@LaunchedEffect
        notice = state.notice
        if (endpoint !== state.endpoint || state.failure != null) {
            routeChange = CodexMobileHost.RouteChange.NONE
            endpoint = state.endpoint
            failure = state.failure
            failedRenderer = null
            interactive = false
            channel = null
            web = null
            space = ComposerSpace()
            epoch++
        }
    }
    val busyReconnectHint = solTr("当前任务仍在执行，请在完成后重新连接", "A task is still running. Reconnect after it finishes.")
    fun reconnectHost() {
        if (owner != null && mobileService.reconnect(owner)) {
            failure = null
            routeChange = CodexMobileHost.RouteChange.NONE
            notice = "正在重新连接"
        } else {
            Toast.makeText(context, busyReconnectHint, Toast.LENGTH_SHORT).show()
        }
    }
    // Bind the tool only while this account and this renderer have a live port.
    // Never queue a navigation across a reconnect or hand it to the next account.
    LaunchedEffect(owner, channel, connected, visible, interactive, failure, webDocument, tabs) {
        val port = channel ?: return@LaunchedEffect
        if (owner != null && visible && interactive && port.acknowledged && failure == null) {
            MobileCodexBrowser.serve(owner, tabs::automate) { command -> port.post(command) }
        }
    }
    fun blur() {
        keyboard?.hide()
        web?.clearFocus()
    }
    fun update() {
        channel?.post(JSONObject().put("type","state").put("task",tasks).put("running",running)
            .put("reconnectRequired", applyRoute || leftClient)
            .put("preview",showChatPreview(chatPreview.screens, chatPath, tasks, livePreview)).put("modelOffer",modelOffer)
            .put("chatVoiceId",speech.conversationId)
            .put("chatVoice",speech.active && speech.phase != CodexConversationVoice.Phase.DESKTOP).put("chatPhase",speech.phase.name)
            .put("replyAnimation",replyAnimation).put("voiceActive",voiceActive)
            .put("systemDark",dark).put("action",action).put("target",targetToken).put("model",endpoint?.model.orEmpty()).put("expanded",expanded))
    }
    fun mode(task:Boolean) {
        if(request!=null)return
        if (task && owner != null) app.computerUseShare.stop(owner)
        tasks=task
        if(task)expanded=true
        update()
    }
    fun resolve(id:String,accepted:Boolean) {
        if(request?.id==id) {
            request=null
        }
        channel?.post(JSONObject().put("type","resolved").put("id",id).put("accepted",accepted))
        if(accepted)blur()
    }
    fun setChatPath(event: JSONObject) {
        val nextPath = mobileChatPath(event.optString("path"))
        if (chatPath != nextPath && owner != null) app.computerUseShare.stop(owner)
        chatPath = nextPath
        CodexVoiceHandoffs.setPath(owner, chatPath)
        speech.navigated(chatPath)
    }
    fun recordPathDraft(route: String, value: String, rev: Long, truncated: Boolean): Boolean {
        val normalized = mobileChatPath(route)
        if (normalized.isEmpty() || value.length > MobileDraft.MAX_CHARS) return false
        val existing = pathDrafts[normalized]
        if (rev > 0L && existing != null && rev < existing.revision) return false
        val nextRev = if (rev > 0L) rev else maxOf(latestDraftRev, existing?.revision ?: 0L) + 1L
        val storedText = if (truncated) "" else value.takeUnless { it.isBlank() }.orEmpty()
        // A first-message acknowledgement may retire the home draft after navigation.
        // Keep the WebView's reconnect path on the currently visible conversation.
        if (chatPath.isEmpty() || normalized == chatPath) {
            draft.update(normalized, value, rev = nextRev, isTruncated = truncated)
        }
        pathDrafts[normalized] = NativePathDraft(text = storedText, revision = nextRev, truncated = truncated)
        if (pathDrafts.size > 32) {
            pathDrafts.entries.minByOrNull { it.value.revision }?.key?.let { pathDrafts.remove(it) }
        }
        if (nextRev > latestDraftRev) latestDraftRev = nextRev
        return true
    }
    fun sendDraftState(rawPath: String) {
        val targetPath = mobileChatPath(rawPath).ifEmpty { "/" }
        val entry = pathDrafts[targetPath]
        if (entry != null) {
            channel?.post(
                JSONObject()
                    .put("type", "restore")
                    .put("path", targetPath)
                    .put("draft", entry.text)
                    .put("rev", entry.revision)
                    .put("truncated", entry.truncated)
                    .put("present", true),
            )
        } else {
            val fallbackPresent = draft.path == targetPath && (draft.text.isNotEmpty() || draft.revision > 0L)
            val fallbackText = if (fallbackPresent && !draft.truncated) draft.text else ""
            val fallbackTruncated = fallbackPresent && draft.truncated
            val rev = if (fallbackPresent) draft.revision else latestDraftRev
            channel?.post(
                JSONObject()
                    .put("type", "restore")
                    .put("path", targetPath)
                    .put("draft", fallbackText)
                    .put("rev", rev)
                    .put("truncated", fallbackTruncated)
                    .put("present", fallbackPresent),
            )
        }
    }
    // Only Android accessories use the sidebar bridge. Desktop commands remain
    // with the renderer and its own command palette, shortcuts and menus.
    fun desktopAccessoryReady() =
        desktopLayout && visible && !covered && interactive && owner != null &&
            account === app.auth.account.value && channel?.acknowledged == true &&
            lifecycle.value == Lifecycle.State.RESUMED && !tasks && dragExport == null &&
            endpoint != null && failure == null && request == null && scheduleConsent == null
    fun handle(event:JSONObject) {
        when(event.optString("type")) {
            "desktop-drag-file" -> {
                val path = event.opt("path") as? String ?: return
                if (path.length in 1..4096 && desktopAccessoryReady() && !speech.active) {
                    dragExport = DesktopDragRequest(path)
                }
            }
            "desktop-layout" -> if (event.opt("wide") is Boolean) {
                desktopLayout = event.optBoolean("wide")
                layoutRevision++
                if (owner != null && account === app.auth.account.value) {
                    layoutPrefs.value.edit().putBoolean(animationKey.value, desktopLayout).apply()
                }
            }
            "desktop-display" -> requestedDisplay = event.opt("enabled") == true
            "desktop-notice" -> {
                val id = event.optString("id")
                if (event.opt("enabled") != true) notices.dismiss(id)
                else {
                    val live = owner != null && owner == app.auth.account.value?.let { it.uid + "@" + it.loggedInAtMs }
                    val shown = live && lifecycle.value != Lifecycle.State.RESUMED &&
                        channel?.acknowledged == true && notices.show(id)
                    channel?.post(JSONObject().put("type", "desktop-notice-result").put("id", id).put("shown", shown))
                }
            }
            "ready" -> {
                desktopLayout = event.optBoolean("wide")
                setChatPath(event)
                resetWebLocaleDocumentState()
                if (event.has("override")) {
                    handleWebLanguagePreference(event)
                } else {
                    handleLegacyWebLocale(event)
                }
                connected++
                update()
                // Always reply with authoritative per-path native draft state (even when empty or absent)
                // so phone.js completes deterministic revision reconciliation before restoring (R3-P1-01).
                sendDraftState(event.optString("path"))
            }
            "path-change" -> sendDraftState(event.optString("path"))
            "language-preference" -> handleWebLanguagePreference(event)
            "system-locale-ack" -> handleSystemLocaleAck(event)
            "locale" -> handleLegacyWebLocale(event)
            "chat-path" -> setChatPath(event)
            "quote-ack" -> {
                val id = event.optString("id")
                val path = mobileChatPath(event.optString("path"))
                val pending = share?.item
                val dropped = droppedShare?.item
                if (pending != null && pending.owner == owner && pending.id == id && pending.path == path) {
                    if (sharedText != null) onTextConsumed()
                    if (sharedFiles != null) onFilesConsumed(sharedFiles.id)
                    if (taskRequested) onTaskConsumed()
                    share = null
                } else if (dropped != null && dropped.owner == owner && dropped.id == id && dropped.path == path) {
                    droppedShare = null
                    Toast.makeText(context, syncedToChatHint, Toast.LENGTH_SHORT).show()
                } else if (CodexVoiceHandoffs.acknowledge(owner, id, path)) {
                    Toast.makeText(context, syncedToChatHint, Toast.LENGTH_SHORT).show()
                }
            }
            "chat-voice-toggle" -> {
                when {
                    // A second start from a lagging WebView is not a stop.
                    speech.active && speech.phase != CodexConversationVoice.Phase.DESKTOP -> Unit
                    chatPath.isBlank() || chatPath != event.optString("path") ->
                        Toast.makeText(app, voiceWrongChat, Toast.LENGTH_SHORT).show()
                    !canSpeak || event.optBoolean("blocked") ->
                        Toast.makeText(app, voiceUnavailable, Toast.LENGTH_SHORT).show()
                    else -> {
                        if (speech.phase == CodexConversationVoice.Phase.DESKTOP) speech.stop()
                        requestConversationMic(desktop = false)
                    }
                }
            }
            "official-voice-ended", "official-voice-mic" -> speech.desktopEvent(event)
            "chat-voice-end" -> if (speech.conversationId.isNotEmpty() &&
                speech.conversationId == event.optString("id")) speech.stop()
            "chat-voice-result", "chat-voice-bound", "chat-voice-steered" -> speech.receive(event, chatPath)
            "replyAnimation" -> if (owner != null && account === app.auth.account.value && event.opt("enabled") is Boolean) {
                val choice = event.optBoolean("enabled")
                replyAnimation = choice
                animationTouched = true
                app.appScope.launch(Dispatchers.IO) {
                    animationPrefs.value.edit().putBoolean(animationKey.value,choice).apply()
                }
            }
            "chat-diagnostic" -> if (visible && account === app.auth.account.value && ownerUid == account?.uid) {
                val code = event.optString("code")
                if (code in setOf("chat_http", "chat_interrupted", "chat_timeout", "chat_error")) {
                    ai.sol.next.kernel.MobileDiagnostics.record(app, ownerUid, code, event.optInt("status"))
                }
            }
            "browser" -> tabs.accept(event)
            "codex-tab-result" -> if (owner != null) MobileCodexBrowser.receive(owner, event)
            "external-link" -> if (visible && request == null) {
                // Only the desktop's explicit system-browser destination arrives here.
                val url = externalPage(event.optString("url").takeIf { it.length <= 8192 })
                val opened = url != null && runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toString()))
                        .addCategory(Intent.CATEGORY_BROWSABLE))
                }.isSuccess
                if (!opened) Toast.makeText(context, SolLabels.show("系统浏览器无法打开此链接"), Toast.LENGTH_SHORT).show()
            }
            "checkpoint" -> if(failure==null) {
                val truncated = event.optBoolean("truncated", false)
                val rev = event.optLong("rev", 0L)
                val text = if (event.has("draft")) event.optString("draft") else event.optString("text")
                recordPathDraft(event.optString("path"), text, rev = rev, truncated = truncated)
            }
            "reconnect-required" -> if (visible) {
                val reason = when (switchReason) {
                    "missing" -> missingModelMessage
                    "attachment" -> attachmentsMessage
                    "long-draft" -> draftLengthMessage
                    else -> pendingModelMessage
                }
                Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
                switchRetry++
            }
            "reconnect" -> if(visible && request==null) {
                val rev = event.optLong("rev", 0L)
                if(recordPathDraft(event.optString("path"), event.optString("draft"), rev = rev, truncated = false)) {
                    if (!mobileService.state.value.busy) reconnectHost()
                    else Toast.makeText(context,busyReconnectHint,Toast.LENGTH_SHORT).show()
                }
            }
            "layout" -> {
                space=ComposerSpace.from(event)
                if (event.has("dark")) renderedDark=event.optBoolean("dark")
            }
            "composer-focus" -> if (acceptsComposerInput()) {
                web?.let { view -> SolImeFocusHelper.ensureDisplay0ImeReadyForView(app, view, forceShowIme = true) }
            }
            "composer-typing" -> if (acceptsComposerInput()) {
                SolImeFocusHelper.snapDisplay0TopFocusAsync(app, throttleMs = 1_200L)
            }
            "voice-toggle" -> if (visible && request == null) {
                speech.stop()
                when {
                    ai.sol.next.skydive.SolOfficialSkydiveService.state.value.active -> {
                        ai.sol.next.skydive.SolOfficialSkydiveService.stop(app)
                    }
                    ai.sol.next.skydive.SolUniversalSkydiveService.state.value.active -> {
                        ai.sol.next.skydive.SolUniversalSkydiveService.stop(app)
                    }
                    !SolPermissionBootstrap.hasMicrophonePermission(app) -> {
                        requestVoiceMic.launch(android.Manifest.permission.RECORD_AUDIO)
                    }
                    else -> {
                        launchRealtimeVoice()
                    }
                }
            }
            "mode" -> if(visible) mode(event.optBoolean("task"))
            "send" -> {
                val id=event.optString("id")
                if(!id.matches(Regex("[a-zA-Z0-9_-]{1,64}")) || request?.id==id)return
                val text=event.optString("text").trim()
                if(!visible || !tasks || routeChange == CodexMobileHost.RouteChange.REQUIRED ||
                    request!=null || failure!=null || text.length !in 1..12000 ||
                    targetToken.isBlank() || event.optString("target")!=targetToken) {
                    resolve(id,false)
                } else {
                    if(!space.available) keyboard?.hide()
                    request=CodexScreenRequest(id,text,targetToken)
                }
            }
            "dismiss-model-offer" -> if (mayShowOffer && modelOffer.isNotEmpty()) modelNotice?.dismiss()
            "open" -> if(visible && request==null) {
                val dest = event.optString("page")
                if (dest == "desktopVoice" || dest == "dragFile") {
                    if (!desktopAccessoryReady() || !currentDesktopAccessoryPath(event.opt("path"), chatPath)) return
                }
                blur()
                when (dest) {
                    "desktopVoice" -> when {
                        speech.phase == CodexConversationVoice.Phase.DESKTOP -> speech.stop()
                        chatPath == "/" -> Toast.makeText(app, enterThread, Toast.LENGTH_SHORT).show()
                        !canSpeak || !acceptsComposerInput() || running ->
                            Toast.makeText(app, voiceUnavailable, Toast.LENGTH_SHORT).show()
                        app.realtimeVoicePrefs.state.value.engineMode == ai.sol.next.voice.SolVoiceEngineMode.LOCAL_ONLY ->
                            Toast.makeText(app, onlyOffline, Toast.LENGTH_SHORT).show()
                        else -> requestConversationMic(desktop = true)
                    }
                    "dragFile" -> if (!speech.active) dragExport = DesktopDragRequest()
                    "floating" -> if (lifecycle.value == Lifecycle.State.RESUMED && scheduleConsent == null) {
                        if (SolPermissionBootstrap.hasOverlayPermission(app)) openFloating() else explainOverlay = true
                    }
                    "permissions" -> permissionPage = MobilePermissionPage.SETTINGS
                    "diagnostics" -> diagnostics=true
                    "community" -> community=true
                    "globe" -> openCommunity()
                    "system" -> systemTools = true
                    "mobileTerminal", "commands" -> commandTerminal = true
                    "star" -> openCommunityRepository(app)
                    "mydot" -> { alertsFirst=false; taskListFirst=false; dotOpen=true }
                    "computer","models","voice","calls" -> {
                        if (dest == "models") modelNotice?.invalidate()
                        onOpenNative(dest)
                    }
                }
            }
        }
    }
    LaunchedEffect(dock, fromWindow, lifecycle.value, request, interactive, connected, channel,
        native, permissions, visible, scheduleConsent, account, chatPath){
        val open=fromWindow ?: return@LaunchedEffect
        if(!lifecycle.value.isAtLeast(Lifecycle.State.RESUMED) || request!=null || scheduleConsent!=null ||
            !dock.ownsSession() || dock.returning.value !== open) return@LaunchedEffect
        if (community || systemTools || commandTerminal || dotOpen || officialDot != null) {
            community = false
            systemTools = false
            commandTerminal = false
            dotOpen = false
            officialDot = null
        }
        if(open.page.isNotEmpty()){
            if(!dock.returning.compareAndSet(open,null))return@LaunchedEffect
            when(open.page){
                "microphone" -> {
                    pendingMicDock = dock
                    requestMic.launch(android.Manifest.permission.RECORD_AUDIO)
                }
                "models","voice" -> {permissionPage=null;onOpenNative(open.page)}
                "permissions" -> {onOpenNative("");permissionPage=MobilePermissionPage.MAIN_SCREEN}
            }
            return@LaunchedEffect
        }
        if(native || permissions){onOpenNative("");permissionPage=null;return@LaunchedEffect}
        val client=channel?.takeIf{it.acknowledged && interactive}?:return@LaunchedEffect
        if(open.draft.isNotEmpty() && chatPath.isBlank())return@LaunchedEffect
        // Both endpoints run on Main. A rejected handoff must leave the draft in the overlay.
        if (!open.acceptDraft { CodexVoiceHandoffs.enqueue(owner,it) }) {
            dock.returning.compareAndSet(open,null)
            Toast.makeText(app,transferFull,Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        if(!dock.returning.compareAndSet(open,null))return@LaunchedEffect
        blur()
        client.post(JSONObject().put("type","float-return"))
        floatingTarget=open.screen
        mode(open.tasks)
    }
    // Android handoffs populate the same draft. Opening a link must never submit a task.
    LaunchedEffect(owner, endpoint, sharedText, sharedFiles?.id, taskRequested, chatPath.isNotEmpty(), interactive) {
        val session = endpoint ?: return@LaunchedEffect
        if (owner == null || !interactive || chatPath.isEmpty() || share != null) return@LaunchedEffect
        if (sharedText == null && sharedFiles == null && !taskRequested) return@LaunchedEffect
        val target = chatPath
        var imports = emptyList<MobileImportedFile>()
        if (sharedFiles != null) {
            try {
                imports = importChatShares(app, session.workspace, sharedFiles.uris)
            } catch (ex: CancellationException) { throw ex }
              catch (_: Exception) {
                Toast.makeText(app, SolLabels.show("文件未导入，请用附件按钮重新选择"), Toast.LENGTH_LONG).show()
            }
        }
        ensureActive()
        if (!sharedText.isNullOrBlank() || imports.isNotEmpty()) {
            share = MobileShareDraft(owner, target, sharedText, imports)
        } else {
            if (sharedText != null) onTextConsumed()
            if (sharedFiles != null) onFilesConsumed(sharedFiles.id)
            if (taskRequested) { mode(true); onTaskConsumed() }
        }
    }
    val transfer = share?.takeIf { it.item.path == chatPath } ?: droppedShare?.takeIf { it.item.path == chatPath }
    val nextQuote = transfer?.item ?: quotes.firstOrNull { it.owner == owner && it.path == chatPath }
    LaunchedEffect(nextQuote, channel, connected, interactive, visible, request, speech.active) {
        val item = nextQuote ?: return@LaunchedEffect
        val client = channel?.takeIf { it.acknowledged && interactive } ?: return@LaunchedEffect
        if (!visible || request != null || speech.active || item.owner != owner) return@LaunchedEffect
        val toTask = item == share?.item && taskRequested && sharedFiles == null
        mode(toTask)
        val payload = JSONObject().put("type","quote").put("text",item.text).put("task",toTask)
            .put("id",item.id).put("path",item.path)
        if (transfer != null && transfer.images.isNotEmpty()) {
            // Bound every WebMessage. The final quote still has all original refs
            // so an incomplete transfer falls back to the previous file flow.
            val list = org.json.JSONArray()
            var sequence = 0
            for (image in transfer.images) {
                list.put(JSONObject().put("name",image.name).put("mime",image.mime).put("parts",image.parts.size))
                for (data in image.parts) {
                    if (chatPath != item.path || client !== channel ||
                        owner != app.auth.account.value?.let { it.uid + "@" + it.loggedInAtMs }) return@LaunchedEffect
                    client.post(JSONObject().put("type","quote-image").put("id",item.id).put("path",item.path)
                        .put("sequence", sequence++).put("data",data))
                    yield()
                }
            }
            payload.put("images", list).put("caption", transfer.caption)
        }
        client.post(payload)
    }
    val activePromptDigest by produceState<String?>(initialValue = null, key1 = app) {
        val extras = withContext(Dispatchers.IO) { runCatching { app.ccSwitchExtras }.getOrNull() }
            ?: return@produceState
        extras.state
            .map(::activePromptDigestFor)
            .distinctUntilChanged()
            .collect { value = it }
    }
    var lastObservedPromptDigest by remember { mutableStateOf<String?>(null) }
    var pendingPromptReconcile by remember { mutableStateOf(false) }
    LaunchedEffect(native, activePromptDigest, endpoint, failure) {
        val promptDigest = activePromptDigest
        if (promptDigest != null) {
            val previousPromptDigest = lastObservedPromptDigest
            lastObservedPromptDigest = promptDigest
            if ((previousPromptDigest != null && previousPromptDigest != promptDigest) ||
                (previousPromptDigest == null && endpoint != null)
            ) {
                pendingPromptReconcile = true
            }
        }
        if (native) {
            leftClient = true
        } else if (leftClient || pendingPromptReconcile) {
            val returnedFromNative = leftClient
            val active = endpoint
            if (returnedFromNative && failure != null && failedRenderer == null) {
                leftClient = false
                pendingPromptReconcile = false
                reconnectHost()
            } else if (active != null && failure == null) {
                val change = withContext(Dispatchers.IO) {
                    CodexMobileHost.routeChange(app, active)
                }
                if (endpoint === active) {
                    leftClient = false
                    pendingPromptReconcile = false
                    routeChange = change
                }
            } else if (returnedFromNative) {
                leftClient = false
            }
        }
    }
    // Wait for the old turn to settle. A settings change is never a reason to
    // cancel a task, accept an approval, send a draft or replay an old action.
    LaunchedEffect(owner, endpoint, channel, connected, routeChange, leftClient, visible, chatPath,
        interactive, mobileServiceState.busy, request, running, voiceActive, speech.active, tasks,
        scheduleConsent, lifecycle.value, switchRetry) {
        val target = endpoint ?: return@LaunchedEffect
        val port = channel ?: return@LaunchedEffect
        val path = mobileChatPath(chatPath)
        if (!applyRoute || path.isEmpty() || leftClient || owner == null || !visible || !interactive ||
            mobileServiceState.busy || request != null || scheduleConsent != null ||
            running || tasks || voiceActive || speech.active || !port.acknowledged ||
            lifecycle.value != Lifecycle.State.RESUMED) return@LaunchedEffect
        fun current(): Boolean {
            val live = mobileService.state.value
            return channel === port && port.acknowledged && endpoint === target && live.endpoint === target &&
                !live.busy && live.owner == owner && app.auth.account.value === account &&
                lifecycle.value == Lifecycle.State.RESUMED && path == mobileChatPath(chatPath) &&
                !leftClient && !running && !speech.active && request == null && scheduleConsent == null
        }
        suspend fun readyDraft(): Boolean {
            var wait = 180L
            while (current()) {
                val response = port.exchange(JSONObject().put("type","reconnect")
                    .put("automatic",true).put("settings",true), java.util.UUID.randomUUID().toString(), 1800)
                if (!current()) return false
                if (response?.optString("type") == "reconnect") {
                    if (path.isEmpty() || response.optString("path") != path ||
                        !response.has("draft") || response.optLong("rev") <= 0L) return false
                    return recordPathDraft(path,response.optString("draft"),response.optLong("rev"),false)
                }
                if (response == null || response.optString("type") != "reconnect-blocked") return false
                switchReason = response.optString("reason")
                delay(wait)
                wait = (wait * 2).coerceAtMost(2200L)
            }
            return false
        }
        if (!current()) return@LaunchedEffect
        update()
        val usable = withContext(Dispatchers.IO) { app.workbenchRuntime.resolveDesktopRoute() != null }
        if (!usable) {
            switchReason = "missing"
            return@LaunchedEffect
        }
        val slug = withContext(Dispatchers.IO) { CodexMobileHost.tryHotSwitch(app, target) }
        if (!current()) return@LaunchedEffect
        val id = target.pendingSwitchId
        if (slug != null && id != null) {
            val response = port.exchange(JSONObject().put("type","model-switch").put("slug",slug)
                .put("effort",target.pendingEffort).put("path",path), id, 4500)
            if (!current()) return@LaunchedEffect
            if (response?.optString("type") == "model-switched" && response.optBoolean("ok") &&
                response.optString("slug") == slug && response.optString("path") == path &&
                withContext(Dispatchers.IO) { CodexMobileHost.commitHotSwitch(app, target, slug, id) }) {
                if (current()) {
                    switchReason = ""
                    routeChange = CodexMobileHost.RouteChange.NONE
                }
                return@LaunchedEffect
            }
        }
        // Process-bound login, unsupported catalog change or picker refusal.
        // Check the current editor again after IO. Never use a stale snapshot.
        if (current() && readyDraft() && current() && mobileService.reconnect(owner)) {
            switchReason = ""
            notice = "正在应用模型设置"
        }
    }
    val noVoiceContextHint = solTr("暂无可同步的语音记录", "No voice context to sync yet")
    LaunchedEffect(webDark) { onThemeChanged(webDark) }
    LaunchedEffect(owner, channel, connected) {
        val client = channel ?: return@LaunchedEffect
        if (owner == null || !client.acknowledged || connected == 0) return@LaunchedEffect
        val revision = layoutRevision
        val wide = withContext(Dispatchers.IO) { layoutPrefs.value.getBoolean(animationKey.value, false) }
        if (revision == layoutRevision && client === channel && client.acknowledged &&
            account === app.auth.account.value && desktopLayout != wide) {
            client.post(JSONObject().put("type", "desktop-action").put("name", if (wide) "desktop" else "phone"))
        }
    }
    LaunchedEffect(connected,channel,routeChange,leftClient,tasks,action,expanded,running,visible,targetToken,dark,preview,modelOffer,replyAnimation,voiceActive,speech.phase) { update() }
    val packAutoEligible = owner != null && account != null && interactive && failure == null &&
        lifecycle.value == Lifecycle.State.RESUMED && !mobileServiceState.busy
    LaunchedEffect(owner, packAutoEligible) {
        if (packAutoEligible) app.packManager.autoUpdateWhileIdle()
    }
    // MobileSystemTools & MobileCodexTerminalScreen are rendered in-tree inside MobileChatFrame below
    // so Android 14-16 / Samsung OneUI system bars & IME insets never clip bottom inputs or buttons.
    if (micDenied && visible) {
        AlertDialog(onDismissRequest = { micDenied = false },
            title = { Text(solTr("允许使用麦克风", "Allow microphone access")) },
            text = { Text(deniedMic) },
            confirmButton = { TextButton(onClick = {
                micDenied = false
                runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null))) }
                    .onFailure { Toast.makeText(app, deniedMic, Toast.LENGTH_LONG).show() }
            }) { Text(solTr("打开设置", "Open settings")) } },
            dismissButton = { TextButton(onClick = { micDenied = false }) { Text(solTr("取消","Cancel")) } })
    }
    if (retryVoicePath.isNotEmpty() && retryVoicePath == chatPath && allowSpeech && !speech.active) {
        AlertDialog(onDismissRequest = { retryVoicePath = "" },
            title = { Text(solTr("语音连接暂不可用", "Voice is unavailable")) },
            text = { Text(solTr("还没有录音。可以重试连接，或检查语音设置。", "No audio was recorded. Retry the connection or check voice settings.")) },
            confirmButton = { TextButton(onClick = {
                voiceReady = retryVoicePath
                desktopVoiceRequest = false
                retryVoicePath = ""
            }) { Text(solTr("重试", "Retry")) } },
            dismissButton = {
                TextButton(onClick = {
                    retryVoicePath = ""
                    onOpenNative("voice")
                }) { Text(solTr("语音设置", "Voice settings")) }
                TextButton(onClick = { retryVoicePath = "" }) { Text(solTr("取消", "Cancel")) }
            })
    }
    val activity = LocalContext.current as? Activity
    if (visible && !applyRoute && !tasks && !mobileServiceState.busy &&
        request == null && !running && screens.none { it.busy } &&
        lifecycle.value.isAtLeast(Lifecycle.State.RESUMED) && interactive && failure == null) {
        if (app.otaManager.updateUiEnabled) MobileUpdatePrompt(app, palette, web = web)
        if (!voiceActive && !speech.active && !micDenied && retryVoicePath.isEmpty() &&
            !explainOverlay && scheduleConsent == null && sharedText == null && sharedFiles == null &&
            !taskRequested && fromWindow == null && !requestedDisplay && web != null) {
            HomeAnnouncements(app, signedIn = true, web = web)
        }
    }
    DisposableEffect(native, webDark, commandTerminal, activity) {
        val window = activity?.window?.takeUnless { native }
        val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, it.decorView) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNav = bars?.isAppearanceLightNavigationBars
        if (bars != null) {
            val darkSurface = webDark || commandTerminal
            bars.isAppearanceLightStatusBars = !darkSurface
            bars.isAppearanceLightNavigationBars = !darkSurface
        }
        onDispose {
            if (bars != null && oldStatus != null && oldNav != null) {
                bars.isAppearanceLightStatusBars = oldStatus
                bars.isAppearanceLightNavigationBars = oldNav
            }
        }
    }
    BackHandler(enabled=permissions && !native) { permissionPage=null }
    BackHandler(enabled=visible && web!=null && interactive && failure==null) {
        val browser=web ?: return@BackHandler
        if (!webCall {
            browser.evaluateJavascript("window.codexPhoneBack?.() || window.codexGoBack?.()") {
                if(it!="true" && browser===web) activity?.moveTaskToBack(true)
            }
        } && browser === web) {
            failedRenderer = endpoint
            interactive = false
            failure = "codex go 页面已断开，请重新连接"
        }
    }
    // Keep the desktop title bar in the document, so IME and layout changes
    // do not mount another navigation row or move the editor.
    MobileChatFrame(app, palette, bg, showAccessibility = visible && !desktopLayout,
        showStops = visible && (!tasks || !hasSpace || failure != null), permissionTick = permissionTick,
        receiptOwner = owner,
        receiptThread = if (visible && interactive && !covered && !tasks && failure == null && !applyRoute)
            mobileShareThread(chatPath) else null,
        onReviewPermissions = { blur(); permissionPage = MobilePermissionPage.SETTINGS }) {
        // Keep the document mounted. A full-screen native panel owns its IME insets.
        val viewport = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
            .then(if (desktopLayout) Modifier.displayCutoutPadding() else Modifier)
        Box(if (covered) viewport else viewport.workspaceImeInsets()) {
            val item=endpoint
            if(item!=null && failure==null) key(item, epoch) {
                PhoneBrowser(app,item,visible,dark,if (openAtHome) "/" else draft.path,bounds,{if(endpoint===item) web=it},{
                    renderedDark=it
                    interactive=true
                    openAtHome=false
                },{
                    if (endpoint === item) {
                        failedRenderer = item
                        interactive = false
                        replaceDocument()
                        failure = "codex go 页面未能完成加载，请重连"
                    }
                },{ if(endpoint===item) channel=it },{ url ->
                    if (url.length <= 8192) channel?.post(JSONObject().put("type", "codex-link").put("url", url))
                },
                // A local callable reference can compare equal after recomposition even
                // when it captured the pre-ready controller. Deliver to the current chat.
                { event -> handle(event) }, covered = covered, onDesktopMic = { speech.acceptDesktopMic(chatPath) }, onLayout = PhoneLayoutSink { night, available, x, end, y, base ->
                    space = ComposerSpace.measured(x, end, y, base, available)
                    renderedDark = night
                }, onDocument={
                    replaceDocument()
                    interactive=false
                    space=ComposerSpace()
                }, onRendererFailure={ reason ->
                    if (endpoint === item) {
                        // Recreate only the WebView. Keep the host, per-route draft store
                        // and any pending requests bound to their original conversations.
                        interactive = false
                        replaceDocument()
                        space = ComposerSpace()
                        val next = rendererRecovery.next(reason, android.os.SystemClock.elapsedRealtime(),
                            visible && lifecycle.value == Lifecycle.State.RESUMED &&
                                account != null && account === app.auth.account.value && owner != null &&
                                mobileServiceState.owner == owner && mobileServiceState.endpoint === item &&
                                mobileServiceState.failure == null && failure == null)
                        if (next == MobileRendererRecovery.Next.PAUSE) {
                            failedRenderer = item
                            failure = if (reason == RendererFault.PROVIDER)
                                "无法启动页面，请检查 Android 系统 WebView 后重新连接"
                            else "codex go 页面已断开，请重新连接"
                        } else {
                            openAtHome = next == MobileRendererRecovery.Next.HOME
                            failedRenderer = null
                            epoch++
                        }
                    }
                })
                documentTabs.Render(visible) { state -> if (tabs === documentTabs && endpoint === item) channel?.post(state) }
            }
            // Keep the controller and any pending request alive while the card is hidden.
            val showTasks = visible && tasks && failure == null
            // Unmount GPU/bitmap collectors on stop, but leave the controller and
            // pending request alive. A background task is still allowed to finish.
            CodexVirtualTasks(
                app=app, dark=webDark, active=showTasks,
                hasSpace=showTasks && hasSpace && lifecycle.value.isAtLeast(Lifecycle.State.STARTED),
                expanded=expanded, request=request, onResolved=::resolve,
                onStatus={ label,busy,token->action=label;running=busy;targetToken=token },
                onExpand={ full->expanded=full;if(full)blur() },
                onDismiss={ mode(false) },
                onPermissions={ blur();permissionPage=MobilePermissionPage.VIRTUAL_SCREEN },
                onSelected={ preferredSlot=it },
                floatingTarget=floatingTarget, onFloatingHandled={floatingTarget=null},
                onVoiceSettings={ blur();onOpenNative("voice") },
                onReturnResult={ result ->
                    mode(false)
                    quote(result)
                },
                modifier=cardBounds,
            )
            val desktopView = web
            val desktopPort = channel
            if (desktopLayout && visible && !covered && interactive && failure == null && owner != null &&
                item != null && desktopView != null && desktopPort?.acknowledged == true && activity != null) {
                key(item, desktopView, desktopPort, webDocument, chatPath) {
                    DesktopInteractions(
                        activity = activity, browser = desktopView, workspace = item.workspace,
                        export = dragExport, dismiss = { dragExport = null },
                        ready = {
                            endpoint === item && web === desktopView && channel === desktopPort &&
                                desktopPort.acknowledged && lifecycle.value == Lifecycle.State.RESUMED &&
                                account != null && account === app.auth.account.value && !tasks &&
                                request == null && !speech.active && scheduleConsent == null
                        },
                        dropTarget = { chatPath.takeIf { it.isNotBlank() && bounds.value.available && share == null && droppedShare == null } },
                        insert = { files -> droppedShare = MobileShareDraft(owner, chatPath, null, files) },
                        shortcut = { name -> desktopPort.post(JSONObject().put("type","desktop-action").put("name", name)) },
                        modifier = Modifier.align(Alignment.TopCenter).padding(8.dp),
                    )
                }
            }
            if(visible && (failure!=null || item==null || !interactive)) {
                Column(Modifier.fillMaxSize().background(bg).padding(28.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                    if (failure == null) {
                        CodexLaunchMark(visible)
                        // A slow restore still needs diagnostic progress. Avoid flashing text
                        // for ordinary warm starts and do not delay the first usable frame.
                        var explain by remember(epoch) { mutableStateOf(false) }
                        LaunchedEffect(epoch) { delay(4500); explain = true }
                        if (explain) {
                            Spacer(Modifier.height(16.dp))
                            val runtime by app.runtimeInstall.status.collectAsState()
                            val stage = runtime.text.takeIf {
                                runtime.step == ai.sol.next.os.SolRuntimeInstall.Step.BUSY
                            } ?: notice
                            Text(
                                if (item == null) localizedMobileNoticeText(stage)
                                else solTr("正在打开会话…", "Opening your chat…"),
                                color = fg.copy(alpha=.72f),
                                fontSize = 14.sp,
                            )
                        }
                    } else {
                        Text(localizedMobileFailureText(failure.orEmpty()), color=fg.copy(alpha=.72f), fontSize=15.sp)
                    }
                    if(failure!=null) {
                        Spacer(Modifier.height(16.dp))
                        Button(onClick={
                            if (failedRenderer != null && failedRenderer === endpoint) {
                                failedRenderer = null
                                failure = null
                            } else {
                                reconnectHost()
                            }
                        }){Text(solTr("重新连接", "Reconnect"))}
                        TextButton(onClick={onOpenNative("models")}){Text(solTr("打开 模型设置", "Open model settings"))}
                        if (app.otaManager.updateUiEnabled) {
                            MobileUpdateEntry(app, palette, compact = true)
                        }
                    }
                }
            }
        }
        if (preview) {
            key(owner, chatPath) {
                ChatPreviewAtComposer(app, chatPreview.screens, chatPreview.preferred, bounds,
                    visible = visible && interactive && endpoint != null && failure == null && !applyRoute,
                    owner = owner, chatPath = chatPath,
                    cliBusy = mobileServiceState.busy, voiceActive = voiceActive,
                    revealEvent = chatPreview.reveal)
            }
        }
        if (speech.active && allowSpeech) {
            DismissUnfocusedVoiceIme(web, speech)
            ConversationVoiceBar(speech, webDark)
        }
        if (voiceActive && visible && interactive && failure == null) {
            SkydiveLiveStatusOverlay(
                app = app,
                officialActive = officialSkydiveActive,
                foreground = fg,
                blue = palette.blue,
                red = palette.red,
                dark = webDark,
                onRevealScreen = {
                    val activeSlot = activeSkydiveSlotId ?: chatPreview.preferred
                        ?: chatPreview.screens.firstNotNullOfOrNull { it.slotId }
                    if (activeSlot != null && app.vscreenPool.availableToConversation(activeSlot, conversation)) {
                        preferredSlot = activeSlot
                        app.vscreenPool.ensureSlotVisibleForSkydive(activeSlot)
                        expanded = true
                    }
                },
                onSyncToChat = {
                    val u = ai.sol.next.skydive.SolUniversalSkydiveService.state.value
                    val o = ai.sol.next.skydive.SolOfficialSkydiveService.state.value
                    val draft = buildString {
                        if (!officialSkydiveActive) {
                            if (u.lastUserTranscript.isNotBlank()) {
                                appendLine(formatLabeledTranscript(activeLang, SolLabels.show("语音指令"), u.lastUserTranscript))
                            }
                            if (u.lastAiReply.isNotBlank()) {
                                appendLine(formatLabeledTranscript(activeLang, SolLabels.show("实时结果"), u.lastAiReply))
                            }
                            if (isEmpty() && u.statusText.isNotBlank()) append(u.statusText)
                        } else if (o.statusText.isNotBlank()) {
                            append(o.statusText)
                        }
                    }.trim()
                    if (draft.isNotEmpty()) {
                        quote(draft)
                    } else {
                        Toast.makeText(context, noVoiceContextHint, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        if (explainOverlay && visible && request == null && scheduleConsent == null) {
            AlertDialog(
                onDismissRequest = { explainOverlay = false },
                containerColor = palette.surface,
                title = { Text(solTr("开启悬浮窗", "Enable overlay"), color = palette.ink) },
                text = { Text(solTr(
                    "在「显示在其他应用上层」中允许 codex go，返回后会打开浮窗。共享画面和接管屏幕需另行确认。",
                    "Allow codex go to display over other apps. The overlay will open when you return. Sharing and control each need separate confirmation.",
                ), color = palette.ink2) },
                confirmButton = { TextButton(onClick = { explainOverlay = false; openFloating() }) {
                    Text(solTr("打开系统设置", "Open settings"), color = palette.blue)
                } },
                dismissButton = { TextButton(onClick = { explainOverlay = false }) {
                    Text(solTr("取消", "Cancel"), color = palette.ink2)
                } },
            )
        }
        if (owner != null && visible && interactive && failure == null && !applyRoute && !tasks &&
            scheduleConsent == null && request == null && lifecycle.value == Lifecycle.State.RESUMED) {
            endpoint?.let { target -> key(target) { MobileFrameDialog(app.frameApproval, owner, target.model) } }
        }
        if (dotOpen && !native) MyDotDialog(app,
            onClose = { dotOpen=false },
            onOpenModels = { dotOpen=false; onOpenNative("models") },
            onOfficial = { officialDot=true },
            alertsFirst=alertsFirst, taskListFirst=taskListFirst,
            onChatDraft = { draft ->
                val client=channel
                if (client?.acknowledged==true && connected>0 && dotOpen && !permissions && !community && officialDot==null && failure==null && account!=null && account===app.auth.account.value &&
                    !tasks && !running && request==null && interactive && lifecycle.value==Lifecycle.State.RESUMED) {
                    quote(draft)
                    dotOpen=false
                } else {
                    Toast.makeText(context, SolZeroBlindspotLocalizer.tr(activeLang, "聊天尚未就绪，请稍后重试", "Chat is busy. Try again shortly."), Toast.LENGTH_SHORT).show()
                }
            },
        )
        if (!native) officialDot?.let { dot -> OfficialConnectionsDialog(dot) { officialDot=null } }
        if (visible && interactive && failure == null && lifecycle.value == Lifecycle.State.RESUMED &&
            channel?.acknowledged == true && owner != null && owner == account?.let { it.uid + "@" + it.loggedInAtMs }) {
            val refresh by MobileClipExport.refresh.collectAsState()
            LaunchedEffect(refresh, channel, owner) {
                val ticket = refresh ?: return@LaunchedEffect
                val client = channel ?: return@LaunchedEffect
                if (client.acknowledged && ticket.owner == owner && ticket === MobileClipExport.refresh.value) {
                    ticket.posted.set(true)
                    client.post(JSONObject().put("type","refresh-chat-path"))
                }
            }
            MobileClipConsent(app,owner,chatPath)
        }
        if (diagnostics && !native && ownerUid == account?.uid) {
            MobileDiagnosticsDialog(app, ownerUid) { diagnostics = false }
        }
        if (community && !native) CommunityInviteDialog(app, palette) { community = false }
        if (!native) permissionPage?.let { page ->
            SolFeaturePermissionsScreen(palette.forMobileSetup(), app, osConnected, permissionTick,
                { permissionPage=null }, onMic, onCalls, onPair, Modifier.fillMaxSize(), page=page)
        }
        if (systemTools && !native) {
            MobileSystemTools(
                app = app,
                dark = webDark,
                onDismiss = { systemTools = false },
                onPermissions = { systemTools = false; permissionPage = MobilePermissionPage.SETTINGS },
                onDraft = { quote(it); systemTools = false },
            )
        }
        if (commandTerminal && !native) {
            MobileCodexTerminalScreen(
                app = app,
                dark = webDark,
                onDismiss = { commandTerminal = false },
                onOpenModels = { commandTerminal = false; onOpenNative("models") },
            )
        }
    }
}

// The acknowledgement means the script is loaded. The renderer can still be
// waiting for its first editor, so check visibility before removing the cover.
private val editorReadyScript = """
    (() => {
      const r=document.querySelector('[contenteditable=true][role=textbox],main [role=dialog],main textarea')?.getBoundingClientRect();
      if(!r || r.width<1 || r.height<1 || r.bottom<=0 || r.top>=innerHeight) return 0;
      const theme = document.documentElement.dataset.theme;
      if (theme === "light" || theme === "dark") return theme === "dark" ? 2 : 1;
      return sessionStorage.getItem("solnext.systemTheme") === "dark" ? 2 : 1;
    })()
""".trimIndent()

@Composable
private fun androidx.compose.foundation.layout.BoxScope.SkydiveLiveStatusOverlay(
    app: SolNextApp,
    officialActive: Boolean,
    foreground: Color,
    blue: Color,
    red: Color,
    dark: Boolean,
    onRevealScreen: () -> Unit,
    onSyncToChat: () -> Unit = {},
) {
    val stateFlow = remember(officialActive) {
        (if (officialActive) ai.sol.next.skydive.SolOfficialSkydiveService.state
            .map { SkydiveStatus(it.statusText, it.muted) }
        else ai.sol.next.skydive.SolUniversalSkydiveService.state
            .map { SkydiveStatus(it.statusText, it.muted) }).distinctUntilChanged()
    }
    val initialStatus = if (officialActive) {
        val state = ai.sol.next.skydive.SolOfficialSkydiveService.state.value
        SkydiveStatus(state.statusText, state.muted)
    } else {
        val state = ai.sol.next.skydive.SolUniversalSkydiveService.state.value
        SkydiveStatus(state.statusText, state.muted)
    }
    val status by stateFlow.collectAsState(initial = initialStatus)
    Surface(
        onClick = onRevealScreen,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(22.dp),
        color = if (dark) Color(0xEA1E222B) else Color(0xF2FFFFFF),
        shadowElevation = 6.dp,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 56.dp, start = 16.dp, end = 16.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SkydiveLiveWaveformLeaf(officialActive, blue)
            Text(
                text = status.text.ifBlank { solTr("虚拟屏实时语音运行中…", "Virtual-screen live voice active…") },
                color = foreground,
                fontSize = 12.5.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            TextButton(
                onClick = onSyncToChat,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text(
                    solTr("转对话", "To chat"),
                    color = blue,
                    fontSize = 12.5.sp,
                )
            }
            TextButton(
                onClick = {
                    if (officialActive) ai.sol.next.skydive.SolOfficialSkydiveService.setMuted(!status.muted)
                    else ai.sol.next.skydive.SolUniversalSkydiveService.setMuted(!status.muted)
                },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text(
                    if (status.muted) solTr("开麦", "Unmute") else solTr("静音", "Mute"),
                    color = if (status.muted) blue else foreground.copy(alpha = 0.78f),
                    fontSize = 12.5.sp,
                )
            }
            TextButton(
                onClick = {
                    ai.sol.next.skydive.SolOfficialSkydiveService.stop(app)
                    ai.sol.next.skydive.SolUniversalSkydiveService.stop(app)
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text(solTr("结束", "Stop"), color = red, fontSize = 12.5.sp)
            }
        }
    }
}

internal data class SkydiveStatus(val text: String, val muted: Boolean)

internal fun skydiveActiveProjection(state: ai.sol.next.skydive.SolOfficialSkydiveState) = state.active
internal fun skydiveActiveProjection(state: ai.sol.next.skydive.SolUniversalSkydiveState) = state.active
internal fun officialSkydiveActiveChanges(source: StateFlow<ai.sol.next.skydive.SolOfficialSkydiveState>): Flow<Boolean> =
    source.map(::skydiveActiveProjection).distinctUntilChanged()
internal fun universalSkydiveActiveChanges(source: StateFlow<ai.sol.next.skydive.SolUniversalSkydiveState>): Flow<Boolean> =
    source.map(::skydiveActiveProjection).distinctUntilChanged()

@Composable
private fun SkydiveLiveWaveformLeaf(officialActive: Boolean, color: Color) {
    val levels by (if (officialActive) {
        ai.sol.next.skydive.SolOfficialSkydiveService.voiceLevels
    } else {
        ai.sol.next.skydive.SolUniversalSkydiveService.voiceLevels
    }).collectAsState()
    ai.sol.next.os.SolVoiceSpectrumIndicator(
        levels = levels,
        color = color,
        width = 24.dp,
        height = 16.dp,
    )
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
internal fun PhoneBrowser(
    app:SolNextApp,
    target:CodexMobileHost.Endpoint, visible:Boolean, dark:Boolean, resumePath:String,
    composerBounds: State<ComposerSpace>,
    onView:(WebView?)->Unit, onInteractive:(Boolean)->Unit, onFailure:()->Unit,
    onChannel:(PhonePort?)->Unit, onLink:(String)->Unit, onEvent:(JSONObject)->Unit,
    onDesktopMic:()->Boolean = { false },
    onDocument:()->Unit = {},
    onRendererFailure:(RendererFault)->Unit = { onFailure() },
    onLayout: PhoneLayoutSink? = null,
    covered: Boolean = false,
) {
    // Use reference identity for callbacks, including local functions with the same name.
    val latestEvent = remember { mutableStateOf(onEvent, referentialEqualityPolicy()) }
    SideEffect { latestEvent.value = onEvent }
    val latestLink by rememberUpdatedState(onLink)
    val latestDocument by rememberUpdatedState(onDocument)
    val latestRendererFailure by rememberUpdatedState(onRendererFailure)
    val latestMic by rememberUpdatedState(onDesktopMic)
    var documentId by remember(target) { mutableIntStateOf(0) }
    var interactiveId by remember(target) { mutableIntStateOf(-1) }
    val port=remember(target) { PhonePort(target) { latestEvent.value(it) } }
    SideEffect { port.layoutSink = onLayout }
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var callback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var saving by remember { mutableStateOf<File?>(null) }
    var current by remember { mutableStateOf<WebView?>(null) }
    val renderer = remember(target) {
        MobileRenderer<WebView>(
            disconnect = { view ->
                if (view === current) {
                    current = null
                    port.close()
                    onChannel(null)
                    onView(null)
                    val result = callback
                    callback = null
                    webCall { result?.onReceiveValue(null) }
                }
            },
            destroy = ::destroyMobileWebView,
            failed = { reason -> latestRendererFailure(reason) },
        )
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = visible && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val intent=response.data
        val files=if(response.resultCode==Activity.RESULT_OK) {
            val chosen=buildSet<Uri> {
                intent?.data?.let { add(it) }
                intent?.clipData?.let { clips ->
                    for(i in 0 until clips.itemCount) {
                        clips.getItemAt(i).uri?.let { add(it) }
                        if(size>20) break
                    }
                }
            }
            val error = when {
                chosen.size>20 -> SolLabels.show("一次最多添加 20 个文件，请重新选择")
                chosen.isEmpty() || chosen.any { it.scheme!="content" } -> SolLabels.show("无法读取所选文件，请重新选择")
                else -> null
            }
            if(error!=null) {
                Toast.makeText(context,error,Toast.LENGTH_SHORT).show()
                null
            } else chosen.toTypedArray()
        } else null
        val result = callback
        callback = null
        renderer.update { result?.onReceiveValue(files) }
    }
    var attachmentChoice by remember(target) { mutableStateOf<Intent?>(null) }
    var cameraDraft by remember(target) { mutableStateOf<MobileCameraDraft?>(null) }
    fun cancelAttachment() {
        attachmentChoice = null
        val pending = callback
        callback = null
        webCall { pending?.onReceiveValue(null) }
    }
    fun browseFiles(intent: Intent) {
        attachmentChoice = null
        runCatching { picker.launch(intent) }.onFailure {
            cancelAttachment()
            Toast.makeText(context, SolLabels.show("无法打开文件选择器"), Toast.LENGTH_SHORT).show()
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val draft = cameraDraft ?: return@rememberLauncherForActivityResult
        val recipient = callback
        scope.launch {
            try {
                val photo = if (ok && recipient != null) runCatching { draft.normalized() }.getOrNull() else null
                ensureActive()
                if (recipient != null && callback === recipient && cameraDraft === draft) {
                    callback = null
                    renderer.update { recipient.onReceiveValue(photo?.let { arrayOf(it) }) }
                    if (ok && photo == null)
                        Toast.makeText(context, SolLabels.show("无法读取所选文件，请重新选择"), Toast.LENGTH_SHORT).show()
                }
            } finally {
                draft.discard()
                if (cameraDraft === draft) cameraDraft = null
            }
        }
    }
    DisposableEffect(target) {
        onDispose { cameraDraft?.discard() }
    }
    if (visible && callback != null) attachmentChoice?.let { files ->
        AlertDialog(
            onDismissRequest = ::cancelAttachment,
            title = { Text(solTr("添加附件", "Add attachment")) },
            text = { Text(solTr("照片会先放入当前对话的草稿。", "Your photo will be added to this chat’s draft.")) },
            confirmButton = {
                TextButton(onClick = { browseFiles(files) }) { Text(solTr("选择文件", "Choose files")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    attachmentChoice = null
                    runCatching {
                        val draft = MobileCameraDraft.prepare(app)
                        cameraDraft = draft
                        camera.launch(draft.output)
                    }.onFailure {
                        cameraDraft?.discard()
                        cameraDraft = null
                        cancelAttachment()
                        Toast.makeText(context, SolLabels.show("无法打开相机"), Toast.LENGTH_SHORT).show()
                    }
                }) { Text(solTr("拍照", "Take photo")) }
            },
        )
    }
    val exporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file=saving
        saving=null
        if(uri!=null && file!=null)scope.launch {
            val success=withContext(Dispatchers.IO) {
                runCatching {
                    val actual = file.canonicalFile
                    check(actual.isFile && actual.canRead())
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { out ->
                        actual.inputStream().use { source ->
                            val expected = source.channel.size()
                            val copied = source.copyTo(out, 128 * 1024)
                            out.flush()
                            check(copied == expected && source.channel.size() == expected)
                        }
                    }
                }.isSuccess
            }
            Toast.makeText(context, if(success) SolLabels.show("已保存文件") else SolLabels.show("保存失败"), Toast.LENGTH_SHORT).show()
        }
    }
    fun local(uri:Uri)=uri.scheme=="http" && uri.host=="127.0.0.1" && uri.port==target.port && uri.userInfo==null
    fun export(uri:Uri) {
        if(!local(uri) || saving!=null)return
        val source=uri.getQueryParameter("path")?.takeIf { '\u0000' !in it } ?: return
        val document = documentId
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { File(source).canonicalFile }.getOrNull()?.takeIf {
                    it.isFile && it.canRead()
                }
            } ?: return@launch
            if (saving != null || documentId != document || current == null) return@launch
            saving=file
            val name=(uri.getQueryParameter("name") ?: file.name).substringAfterLast('/').ifBlank { file.name }
            runCatching { exporter.launch(name) }.onFailure {
                saving=null
                Toast.makeText(context, SolLabels.show("无法打开保存位置，请重试"), Toast.LENGTH_SHORT).show()
            }
        }
    }
    MobileRendererHost(
        renderer = renderer,
        configure = {
            // AndroidView supplies WRAP_CONTENT when the child has no layout
            // params. WebView can then use a zero CSS layout height, even when
            // the measured View and window.innerHeight both fill the screen.
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            setBackgroundColor(if(dark) 0xff171717.toInt() else -1)
            settings.apply {
                javaScriptEnabled=true
                domStorageEnabled=true
                allowFileAccess=false
                allowContentAccess=false
                mediaPlaybackRequiresUserGesture=true
                mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                cacheMode=WebSettings.LOAD_DEFAULT
                offscreenPreRaster=false
                useWideViewPort=true
                loadWithOverviewMode=true
                setSupportZoom(true)
                builtInZoomControls=true
                displayZoomControls=false
                textZoom=100
            }
            // Evict any previously cached immutable loopback renderer chunks once after an app
            // upgrade or desktop payload change (e.g. Build 1099 -> 1100 patched renderer JS).
            runCatching {
                val payloadSig = runCatching {
                    app.assets.open("codex-mobile/desktop.sha256").bufferedReader().use { it.readText().trim() }
                }.getOrDefault("") + ":${ai.sol.next.BuildConfig.VERSION_CODE}"
                val cachePrefs = app.getSharedPreferences("sol_mobile_web_cache", android.content.Context.MODE_PRIVATE)
                if (cachePrefs.getString("payload_sig", null) != payloadSig) {
                    clearCache(true)
                    cachePrefs.edit().putString("payload_sig", payloadSig).apply()
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true) }
            }
            isHorizontalScrollBarEnabled=false
            webViewClient=object:WebViewClient() {
                // A full WebSocket recovery reloads this same WebView. The old document
                // owned its MessagePort. Rebind even if its handshake already succeeded.
                override fun onPageStarted(view:WebView,url:String,favicon:android.graphics.Bitmap?) {
                    if(view!==current || !local(Uri.parse(url)))return
                    port.close()
                    onChannel(null)
                    documentId++
                    latestDocument()
                }
                override fun onPageFinished(view:WebView,url:String) {
                    if(view!==current || !local(Uri.parse(url)))return
                    if(port.acknowledged)return
                    onChannel(port)
                    renderer.use(view) { port.attach(it) }
                }
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean {
                    if (view !== current) return true
                    val uri=request.url
                    if(local(uri)) {
                        if(uri.path in listOf("/__backend/download","/__dsh/download")) { export(uri);return true }
                        return request.isForMainFrame && uri.path!="/" && uri.path?.startsWith("/thread/")!=true
                    }
                    if(request.hasGesture() && request.isForMainFrame && uri.scheme=="https") {
                        latestLink(uri.toString())
                    }
                    return true
                }
                override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? {
                    val uri=request.url
                    if(local(uri)||uri.scheme=="blob"||uri.scheme=="data")return null
                    return WebResourceResponse("text/plain","utf-8",403,"Blocked",emptyMap(),null)
                }
                override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError) {
                    if(view===current && request.isForMainFrame) onFailure()
                }
                override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean {
                    renderer.gone(view)
                    return true
                }
            }
            val ownerView = this
            webChromeClient=object:WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val mic = PermissionRequest.RESOURCE_AUDIO_CAPTURE
                    if (current === ownerView && local(request.origin) && port.acknowledged &&
                        request.resources.singleOrNull() == mic && SolPermissionBootstrap.hasMicrophonePermission(app) &&
                        latestMic()) request.grant(arrayOf(mic)) else request.deny()
                }
                override fun onShowFileChooser(view:WebView, result:ValueCallback<Array<Uri>>, options:FileChooserParams):Boolean {
                    if (view !== current || !port.acknowledged) return false
                    val url = view.url?.takeIf { local(Uri.parse(it)) } ?: return false
                    val account = app.auth.account.value ?: return false
                    val generation = documentId
                    if (callback != null || cameraDraft != null) {
                        webCall { result.onReceiveValue(null) }
                        return true
                    }
                    callback = ValueCallback { selected ->
                        val allowed = current === view && port.acknowledged && app.auth.account.value === account &&
                            MobileCameraDraft.sameDestination(url, view.url, generation, documentId)
                        result.onReceiveValue(selected?.takeIf { allowed })
                    }
                    val intent=Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,options.mode==FileChooserParams.MODE_OPEN_MULTIPLE)
                    val accepts=options.acceptTypes.filter { it.contains("/") }.toTypedArray()
                    if(accepts.isNotEmpty())intent.putExtra(Intent.EXTRA_MIME_TYPES,accepts)
                    if (mobileChatPath(Uri.parse(url).path.orEmpty()).isNotEmpty() &&
                        MobileCameraDraft.accepts(options.acceptTypes.toList())) attachmentChoice = intent
                    else browseFiles(intent)
                    return true
                }
            }
            setDownloadListener { url,_,_,_,_ -> if (current === this) export(Uri.parse(url)) }
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    isWebTouchInComposerZone(event.y, view.height, composerBounds.value)) {
                    // Only prefetch display focus for the composer. Search, dialogs and
                    // other fields still request it from their DOM composer-focus event.
                    if (app.bgHelper.connected.value) {
                        SolImeFocusHelper.snapDisplay0TopFocusAsync(app, throttleMs = 80L)
                    }
                    // The avatar iframe can cover this region. Wait for DOM hit testing
                    // before requesting WebView focus, or Android will open the IME
                    // over a drag and resize the document under the pointer.
                }
                false
            }
            current=this; onView(this)
            val entry = if(resumePath=="/")target.entry else target.origin+resumePath+"#session="+target.nonce
            doOnLayout {
                if (current === it) renderer.use(this) { browser ->
                    browser.loadUrl(entry + if (dark) "&appearance=dark" else "&appearance=light")
                }
            }
        },
        refresh={ view ->
            val visibility = if (covered) View.INVISIBLE else View.VISIBLE
            if (view.visibility != visibility) {
                view.visibility = visibility
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    val priority = if (covered) WebView.RENDERER_PRIORITY_BOUND else WebView.RENDERER_PRIORITY_IMPORTANT
                    runCatching { view.setRendererPriorityPolicy(priority, true) }
                }
            }
            if (view.isEnabled != visible) view.isEnabled = visible
            if (view.isFocusableInTouchMode != visible) view.isFocusableInTouchMode = visible
            val accessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (view.importantForAccessibility != accessibility) view.importantForAccessibility = accessibility
        },
    )
    // Pause only this WebView. pauseTimers() would freeze unrelated tabs too.
    DisposableEffect(current, active) {
        renderer.update {
            if (active) {
                it.onResume()
                it.requestApplyInsets()
            } else {
                it.onPause()
            }
        }
        onDispose {}
    }
    val document = documentId
    val acknowledged = port.acknowledged
    LaunchedEffect(current, document, active, acknowledged) {
        val browser=current ?: return@LaunchedEffect
        if (!active || interactiveId == document) return@LaunchedEffect
        fun stillCurrent() = browser === current && document == documentId
        if (!acknowledged) {
            // onPageFinished is the normal path. Retry only at the previous three
            // recovery deadlines. The ready event restarts this effect immediately.
            for (wait in longArrayOf(1400L, 1800L, 5100L)) {
                delay(wait)
                if (!stillCurrent() || port.acknowledged) return@LaunchedEffect
                if (!renderer.use(browser) {
                    if (it.url?.let { raw -> local(Uri.parse(raw)) } == true) {
                        onChannel(port)
                        port.attach(it)
                    }
                }) return@LaunchedEffect
            }
            delay(25_200L)
            if (stillCurrent() && !port.acknowledged) onFailure()
            return@LaunchedEffect
        }
        val result = withTimeoutOrNull(33_500L) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var wait = 45L
            var state: String? = null
            while (stillCurrent() && state != "1" && state != "2") {
                val check = CompletableDeferred<String?>()
                if (!renderer.use(browser) { it.evaluateJavascript(editorReadyScript) { body -> check.complete(body) } })
                    return@withTimeoutOrNull null
                state = withTimeoutOrNull(500L) { check.await() }
                if (state != "1" && state != "2") {
                    delay(wait)
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    val cap = if (elapsed < 3_000L) 160L else 320L
                    wait = (wait * 3 / 2).coerceAtMost(cap)
                }
            }
            state
        }
        if (!stillCurrent()) return@LaunchedEffect
        if (result == "1" || result == "2") {
            interactiveId = document
            onInteractive(result == "2")
        } else onFailure()
    }
}

// No account token, notification or message payload is persisted by navigation.
internal val dotCheckInRequest = kotlinx.coroutines.flow.MutableStateFlow<java.lang.ref.WeakReference<Any>?>(null)
internal val dotAlertRequest = kotlinx.coroutines.flow.MutableStateFlow<java.lang.ref.WeakReference<Any>?>(null)

private data class NativePathDraft(
    val text: String,
    val revision: Long,
    val truncated: Boolean,
)

private data class SystemLocaleSyncPayload(
    val effectiveLocale: String,
    val preferredLanguages: List<String>,
    val overrideTag: String?,
    val reloadIfAuto: Boolean,
)

private fun jsonArrayOf(items: List<String>): org.json.JSONArray =
    org.json.JSONArray().apply { items.forEach { put(it) } }

internal fun activePromptDigestFor(state: ai.sol.next.superapp.SolCcSwitchExtrasStore.ExtrasState): String {
    val active = state.activePromptId.takeIf { it.isNotBlank() }
        ?.let { id -> state.prompts.firstOrNull { it.id == id } }
        ?: state.prompts.firstOrNull { it.enabled }
    val content = active?.content?.trim().orEmpty()
    if (content.isEmpty()) return ""
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return "${active?.id.orEmpty()}:$digest"
}

private fun formatLabeledTranscript(lang: SolLanguage, label: String, value: String): String {
    val isolated = if (lang.isRtl) "\u2068$value\u2069" else value
    val sep = when (lang) {
        SolLanguage.ZH_CN, SolLanguage.ZH_TW, SolLanguage.ZH_HK, SolLanguage.JA -> "："
        SolLanguage.FR, SolLanguage.FR_CA -> " : "
        else -> ": "
    }
    return "$label$sep$isolated"
}

@Composable
private fun localizedMobileNoticeText(raw: String): String = when (raw.trim()) {
    "正在准备 codex go", "" -> solTr("正在准备 codex go", "Preparing codex go…")
    "正在重新连接" -> solTr("正在重新连接", "Reconnecting…")
    "正在校验本机组件" -> solTr("正在校验本机组件", "Checking local components…")
    "正在启动 codex go 本机服务" -> solTr("正在启动 codex go 本机服务", "Starting local codex go service…")
    else -> solTr(raw, "Preparing codex go…")
}

@Composable
private fun localizedMobileFailureText(raw: String): String {
    val trimmed = raw.trim()
    return when (trimmed) {
        "codex go 页面已断开，请重新连接" ->
            solTr("codex go 页面已断开，请重新连接", "The codex go page disconnected. Please reconnect.")
        "codex go 页面未能完成加载，请重连" ->
            solTr("codex go 页面未能完成加载，请重连", "The codex go page failed to finish loading. Please reconnect.")
        "无法启动页面，请检查 Android 系统 WebView 后重新连接" ->
            solTr("无法启动页面，请检查 Android 系统 WebView 后重新连接", "Unable to start the page. Check Android System WebView and reconnect.")
        "本机 codex go 已断开，请重新连接" ->
            solTr("本机 codex go 已断开，请重新连接", "Local codex go disconnected. Please reconnect.")
        "codex go 界面启动失败" ->
            solTr("codex go 界面启动失败", "The codex go interface failed to start.")
        "请先登录，再打开 codex go" ->
            solTr("请先登录，再打开 codex go", "Please sign in before opening codex go.")
        "登录状态已更改，请重新打开 codex go" ->
            solTr("登录状态已更改，请重新打开 codex go", "Sign-in state changed. Please reopen codex go.")
        "本机登录会话已关闭" ->
            solTr("本机登录会话已关闭", "Local sign-in session closed.")
        "请先登录" ->
            solTr("请先登录", "Please sign in first.")
        "请先在模型设置中配置可用的对话模型" ->
            solTr("请先在模型设置中配置可用的对话模型", "Please configure an available chat model in Model Settings first.")
        "Codex 无法初始化 API 登录，请检查模型配置后重试" ->
            solTr(trimmed, "Codex could not start API sign-in. Check your model settings and try again.")
        "请先在模型设置中登录 ChatGPT 或配置可用的对话模型" ->
            solTr(trimmed, "Sign in to ChatGPT or configure a chat model in Model Settings.")
        "请重新登录 ChatGPT 或重试同步" ->
            solTr(trimmed, "Sign in to ChatGPT again or retry syncing.")
        "当前模型不可用，请检查模型设置" ->
            solTr("当前模型不可用，请检查模型设置", "Current model is unavailable. Check Model Settings.")
        "本机工作区不可用" ->
            solTr("本机工作区不可用", "Local workspace is unavailable.")
        "账号已切换，请重新打开 codex go" ->
            solTr("账号已切换，请重新打开 codex go", "Account switched. Please reopen codex go.")
        else -> {
            val exitMatch = Regex("^本机服务在「(.+)」时退出$").matchEntire(trimmed)
            val timeoutMatch = Regex("^「(.+)」超时，请重新启动$").matchEntire(trimmed)
            when {
                exitMatch != null -> {
                    val stage = localizeMobileStageText(exitMatch.groupValues[1])
                    ai.sol.next.i18n.SolI18n.safeFormat(
                        solTr("本机服务在「%s」时退出", "Local service exited during \"%s\"."),
                        stage,
                    )
                }
                timeoutMatch != null -> {
                    val stage = localizeMobileStageText(timeoutMatch.groupValues[1])
                    ai.sol.next.i18n.SolI18n.safeFormat(
                        solTr("「%s」超时，请重新启动", "\"%s\" timed out. Please restart."),
                        stage,
                    )
                }
                else -> solTr(trimmed, "The codex go page encountered an error. Please reconnect.")
            }
        }
    }
}

@Composable
private fun localizeMobileStageText(stage: String): String = when (stage.trim()) {
    "启动进程" -> solTr("启动进程", "Starting process")
    "连接本机服务" -> solTr("连接本机服务", "Connecting to local service")
    "初始化界面" -> solTr("初始化界面", "Initializing interface")
    "连接 codex go 本机服务" -> solTr("连接 codex go 本机服务", "Connecting to local codex go service")
    else -> solTr(stage, "Startup")
}
