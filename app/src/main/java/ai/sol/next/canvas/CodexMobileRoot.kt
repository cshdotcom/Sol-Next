// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.bridge.CodexMobileHost
import ai.sol.next.bridge.MobileCodexBrowser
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

// Read moving preview coordinates in their own restart scope, outside the editor.
@Composable
private fun ChatPreviewAtComposer(
    app: SolNextApp, screens: List<MobileScreen>, preferred: String?, bounds: State<ComposerSpace>, visible: Boolean,
    revealEvent: Pair<Long, String>? = null,
) {
    val preview by remember(bounds) {
        derivedStateOf(structuralEqualityPolicy()) { bounds.value.chatPreviewSpace() }
    }
    MobileChatPreview(app, screens, preferred, preview, visible, revealEvent = revealEvent)
}

/** A private, origin-bound channel. Only the top-level, local document receives a port. */
internal class PhonePort(private val target: CodexMobileHost.Endpoint, val receive:(JSONObject)->Unit) {
    private var port:WebMessagePort?=null
    var layoutSink: PhoneLayoutSink? = null
    private var lastState: String? = null
    var acknowledged by mutableStateOf(false)
        private set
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
                client.status()
                if (client.current() && current() && !dismissed) available = true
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
    var floatingTarget by remember { mutableStateOf<DockScreen?>(null) }
    val requestMic=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){ granted->
        if(granted) dock.show() else Toast.makeText(context,"请在权限与设备中允许麦克风，文字输入仍可用",Toast.LENGTH_SHORT).show()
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
    val activeSkydiveSlotId = officialSkydiveSlotId ?: universalSkydiveSlotId
    val skydiveRevealEvent by app.vscreenPool.skydiveRevealEvent.collectAsState()
    val skydiveCodexHandoff by ai.sol.next.skydive.SolUniversalSkydiveService.codexHandoffEvent.collectAsState()
    var lastCodexHandoffSeq by rememberSaveable { mutableLongStateOf(0L) }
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
    val requestVoiceMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchRealtimeVoice()
        } else {
            Toast.makeText(context, "请允许麦克风权限以开启实时语音", Toast.LENGTH_SHORT).show()
        }
    }
    var leftClient by remember { mutableStateOf(false) }
    var applyRoute by remember { mutableStateOf(false) }
    var epoch by remember { mutableIntStateOf(0) }
    var endpoint by remember { mutableStateOf<CodexMobileHost.Endpoint?>(null) }
    var failedRenderer by remember { mutableStateOf<CodexMobileHost.Endpoint?>(null) }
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
    var preferredSlot by rememberSaveable { mutableStateOf<String?>(null) }
    val preview = !tasks && screens.isNotEmpty()
    var expanded by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(voiceActive, activeSkydiveSlotId, skydiveRevealEvent) {
        val targetSlot = skydiveRevealEvent?.second
            ?: activeSkydiveSlotId
            ?: if (voiceActive) app.vscreenPool.snapshot.value.slots.firstOrNull { it.backendMode == "shell_vd" }?.id else null
        if (targetSlot != null) {
            preferredSlot = targetSlot
            if (voiceActive) {
                expanded = true
            }
        }
    }
    var action by remember { mutableStateOf("运行") }
    var targetToken by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<CodexScreenRequest?>(null) }
    if (app.otaManager.mobileChannelAvailable) {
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
    val visible = !native && !permissions && !community && !dotOpen && officialDot==null
    val lifecycle=LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val account by app.auth.account.collectAsState()
    var explainOverlay by remember { mutableStateOf(false) }
    val openFloating = rememberFloatingWindowRequest(app) {
        if (visible && request == null && scheduleConsent == null) dock.show()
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
    var webDocument by remember { mutableIntStateOf(0) }
    var tabs by remember(epoch) { mutableStateOf(MobileTabs()) }
    val documentTabs = tabs
    DisposableEffect(documentTabs) { onDispose { documentTabs.dispose() } }
    fun replaceDocument() {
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
    fun reconnectHost() {
        if (owner != null && mobileService.reconnect(owner)) {
            failure = null
            applyRoute = false
            notice = "正在重新连接"
        } else {
            Toast.makeText(context, "当前任务仍在执行，请在完成后重新连接", Toast.LENGTH_SHORT).show()
        }
    }
    // Bind the tool only while this account and this renderer have a live port.
    // Never queue a navigation across a reconnect or hand it to the next account.
    LaunchedEffect(owner, channel, connected, visible, interactive, failure, webDocument) {
        val port = channel ?: return@LaunchedEffect
        if (owner != null && visible && interactive && port.acknowledged && failure == null) {
            MobileCodexBrowser.serve(owner) { command -> port.post(command) }
        }
    }
    fun blur() {
        keyboard?.hide()
        web?.clearFocus()
    }
    fun update() {
        channel?.post(JSONObject().put("type","state").put("task",tasks).put("running",running)
            .put("preview",!tasks && screens.isNotEmpty()).put("modelOffer",modelOffer)
            .put("replyAnimation",replyAnimation).put("voiceActive",voiceActive)
            .put("systemDark",dark).put("action",action).put("target",targetToken).put("model",endpoint?.model.orEmpty()).put("expanded",expanded))
    }
    fun mode(task:Boolean) {
        if(request!=null)return
        tasks=task
        if(task)expanded=true
        update()
    }
    fun resolve(id:String,accepted:Boolean) {
        if(request?.id==id)request=null
        channel?.post(JSONObject().put("type","resolved").put("id",id).put("accepted",accepted))
        if(accepted)blur()
    }
    fun handle(event:JSONObject) {
        when(event.optString("type")) {
            "ready" -> {
                connected++
                update()
                if(draft.text.isNotEmpty()){
                    // Keep the checkpoint across a second transport failure. A new
                    // edit or clearing the editor replaces it, including after send.
                    channel?.post(JSONObject().put("type","restore").put("path",draft.path).put("draft",draft.text))
                }
            }
            "replyAnimation" -> if (owner != null && account === app.auth.account.value && event.opt("enabled") is Boolean) {
                val choice = event.optBoolean("enabled")
                replyAnimation = choice
                animationTouched = true
                app.appScope.launch(Dispatchers.IO) {
                    animationPrefs.value.edit().putBoolean(animationKey.value,choice).apply()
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
                if (!opened) Toast.makeText(context, "系统浏览器无法打开此链接", Toast.LENGTH_SHORT).show()
            }
            "checkpoint" -> if(failure==null) {
                draft.update(event.optString("path"), event.optString("draft"))
            }
            "reconnect" -> if(visible && request==null) {
                if(draft.update(event.optString("path"), event.optString("draft"))) {
                    if (mobileService.state.value.busy) {
                        interactive = false
                        channel = null
                        web = null
                        epoch++
                    } else reconnectHost()
                }
            }
            "layout" -> {
                space=ComposerSpace.from(event)
                if (event.has("dark")) renderedDark=event.optBoolean("dark")
            }
            "composer-focus" -> if (visible) {
                web?.let { view -> SolImeFocusHelper.ensureDisplay0ImeReadyForView(app, view, forceShowIme = true) }
            }
            "composer-typing" -> if (visible) {
                SolImeFocusHelper.snapDisplay0TopFocusAsync(app, throttleMs = 1_200L)
            }
            "voice-toggle" -> if (visible && request == null) {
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
                if(!visible || !tasks || request!=null || failure!=null || text.length !in 1..12000 ||
                    targetToken.isBlank() || event.optString("target")!=targetToken) {
                    resolve(id,false)
                } else {
                    if(!space.available) keyboard?.hide()
                    request=CodexScreenRequest(id,text,targetToken)
                }
            }
            "dismiss-model-offer" -> if (mayShowOffer && modelOffer.isNotEmpty()) modelNotice?.dismiss()
            "open" -> if(visible && request==null) {
                blur()
                when(val dest=event.optString("page")) {
                    "floating" -> if (lifecycle.value == Lifecycle.State.RESUMED && scheduleConsent == null) {
                        if (SolPermissionBootstrap.hasOverlayPermission(app)) openFloating() else explainOverlay = true
                    }
                    "permissions" -> permissionPage = MobilePermissionPage.SETTINGS
                    "community" -> community=true
                    "star" -> openCommunityRepository(app)
                    "mydot" -> { alertsFirst=false; taskListFirst=false; dotOpen=true }
                    "computer" -> officialDot=false
                    "models","voice","calls" -> {
                        if (dest == "models") modelNotice?.invalidate()
                        onOpenNative(dest)
                    }
                }
            }
        }
    }
    LaunchedEffect(fromWindow, lifecycle.value, request, interactive, connected, native, permissions){
        val open=fromWindow ?: return@LaunchedEffect
        if(!lifecycle.value.isAtLeast(Lifecycle.State.RESUMED) || request!=null)return@LaunchedEffect
        if(open.page.isNotEmpty()){
            dock.returning.compareAndSet(open,null)
            when(open.page){
                "microphone" -> requestMic.launch(android.Manifest.permission.RECORD_AUDIO)
                "models","voice" -> {permissionPage=null;onOpenNative(open.page)}
                "permissions" -> {onOpenNative("");permissionPage=MobilePermissionPage.MAIN_SCREEN}
            }
            return@LaunchedEffect
        }
        if(native || permissions){onOpenNative("");permissionPage=null;return@LaunchedEffect}
        val client=channel?.takeIf{it.acknowledged && interactive}?:return@LaunchedEffect
        if(!dock.returning.compareAndSet(open,null))return@LaunchedEffect
        blur()
        client.post(JSONObject().put("type","float-return"))
        floatingTarget=open.screen
        mode(open.tasks)
        if(open.draft.isNotEmpty())client.post(JSONObject().put("type","quote").put("text",open.draft))
    }
    // Android handoffs populate the same draft. Opening a link must never submit a task.
    LaunchedEffect(interactive, visible, channel, connected, request, sharedText, sharedFiles?.id, taskRequested) {
        val client = channel?.takeIf { it.acknowledged } ?: return@LaunchedEffect
        val session = endpoint ?: return@LaunchedEffect
        if (!interactive || !visible || request != null) return@LaunchedEffect
        if (sharedText == null && sharedFiles == null && !taskRequested) return@LaunchedEffect
        val text = mutableListOf<String>()
        sharedText?.takeIf { it.isNotBlank() }?.let { text.add(it) }
        if (sharedFiles != null) {
            try {
                val refs = importChatShares(app, session.workspace, sharedFiles.uris)
                text.addAll(refs.map { "@$it" })
            } catch (ex: CancellationException) { throw ex }
              catch (_: Exception) {
                Toast.makeText(app, "文件未导入，请用附件按钮重新选择", Toast.LENGTH_LONG).show()
            }
        }
        ensureActive()
        if (client !== channel || session !== endpoint || !client.acknowledged) return@LaunchedEffect
        if (text.isNotEmpty()) client.post(JSONObject().put("type","quote").put("text",text.joinToString("\n")))
        mode(taskRequested && sharedFiles == null)
        if (sharedText != null) onTextConsumed()
        if (sharedFiles != null) onFilesConsumed(sharedFiles.id)
        if (taskRequested) onTaskConsumed()
    }
    LaunchedEffect(native) {
        if(native) leftClient=true
        else if(leftClient){
            leftClient=false
            val active=endpoint
            if(failure!=null && failedRenderer == null) reconnectHost()
            else if(active!=null && !withContext(Dispatchers.IO) { CodexMobileHost.isRouteCurrent(app,active) } &&
                endpoint===active) applyRoute=true
        }
    }
    val syncedToChatHint = solTr("已同步到 Codex 对话框", "Synced to Codex chat")
    val noVoiceContextHint = solTr("暂无可同步的语音记录", "No voice context to sync yet")
    LaunchedEffect(skydiveCodexHandoff, channel, connected, interactive) {
        val handoff = skydiveCodexHandoff ?: return@LaunchedEffect
        if (handoff.first <= lastCodexHandoffSeq) return@LaunchedEffect
        val client = channel?.takeIf { it.acknowledged && interactive } ?: return@LaunchedEffect
        lastCodexHandoffSeq = handoff.first
        client.post(JSONObject().put("type", "quote").put("text", handoff.second))
        Toast.makeText(context, syncedToChatHint, Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(webDark) { onThemeChanged(webDark) }
    LaunchedEffect(connected,channel,tasks,action,expanded,running,visible,targetToken,dark,preview,modelOffer,replyAnimation,voiceActive) { update() }
    val activity = LocalContext.current as? Activity
    if (app.otaManager.mobileChannelAvailable && visible && !applyRoute && !tasks && !mobileServiceState.busy &&
        request == null && !running && screens.none { it.busy } &&
        lifecycle.value.isAtLeast(Lifecycle.State.RESUMED) && interactive && failure == null) {
        MobileUpdatePrompt(app, palette, web = web)
    }
    DisposableEffect(native,webDark,activity) {
        val window = activity?.window?.takeUnless { native }
        val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, it.decorView) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNav = bars?.isAppearanceLightNavigationBars
        if (bars != null) {
            bars.isAppearanceLightStatusBars = !webDark
            bars.isAppearanceLightNavigationBars = !webDark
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
    MobileChatFrame(app, palette, bg, showAccessibility = visible,
        showStops = visible && (!tasks || !hasSpace || failure != null), permissionTick = permissionTick,
        onReviewPermissions = { blur(); permissionPage = MobilePermissionPage.SETTINGS }) {
        // Keep the document mounted. A full-screen native panel owns its IME insets.
        val viewport = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
        Box(if (covered) viewport else viewport.workspaceImeInsets()) {
            val item=endpoint
            if(item!=null && failure==null) key(item, epoch) {
                PhoneBrowser(app,item,visible,dark,draft.path,bounds,{if(endpoint===item) web=it},{renderedDark=it;interactive=true},{
                    if (endpoint === item) {
                        failedRenderer = item
                        interactive = false
                        replaceDocument()
                        failure = "codex go 页面未能完成加载，请重连"
                    }
                },{ if(endpoint===item) channel=it },{ url ->
                    if (url.length <= 8192) channel?.post(JSONObject().put("type", "codex-link").put("url", url))
                },::handle, covered = covered, onLayout = PhoneLayoutSink { night, available, x, end, y, base ->
                    space = ComposerSpace.measured(x, end, y, base, available)
                    renderedDark = night
                }, onDocument={
                    replaceDocument()
                    interactive=false
                    space=ComposerSpace()
                }, onRendererFailure={ reason ->
                    if (endpoint === item) {
                        // A renderer is not the CLI session. Preserve the workspace, the draft,
                        // and in-flight virtual-screen requests until the user reopens this page.
                        interactive = false
                        failedRenderer = item
                        replaceDocument()
                        space = ComposerSpace()
                        failure = if (reason == RendererFault.PROVIDER)
                            "无法启动页面，请检查 Android 系统 WebView 后重新连接"
                        else "codex go 页面已断开，请重新连接"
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
                    channel?.post(JSONObject().put("type","quote").put("text",result))
                },
                modifier=cardBounds,
            )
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
                            Text(if (item == null) solTr(stage, "Preparing codex go…") else
                                solTr("正在打开会话…", "Opening your chat…"),
                                color = fg.copy(alpha=.72f), fontSize = 14.sp)
                        }
                    } else {
                        Text(failure.orEmpty(),color=fg.copy(alpha=.72f),fontSize=15.sp)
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
                        if (app.otaManager.mobileChannelAvailable) {
                            MobileUpdateEntry(app, palette, compact = true)
                        }
                    }
                }
            }
        }
        if (preview) {
            ChatPreviewAtComposer(app, screens, preferredSlot, bounds,
                visible = visible && interactive && endpoint != null && failure == null && !applyRoute,
                revealEvent = skydiveRevealEvent)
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
                    val activeSlot = activeSkydiveSlotId
                        ?: app.vscreenPool.snapshot.value.slots.firstOrNull { it.backendMode == "shell_vd" }?.id
                    if (activeSlot != null) {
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
                            if (u.lastUserTranscript.isNotBlank()) appendLine("语音指令：${u.lastUserTranscript}")
                            if (u.lastAiReply.isNotBlank()) appendLine("实时结果：${u.lastAiReply}")
                            if (isEmpty() && u.statusText.isNotBlank()) append(u.statusText)
                        } else if (o.statusText.isNotBlank()) {
                            append(o.statusText)
                        }
                    }.trim()
                    if (draft.isNotEmpty()) {
                        ai.sol.next.skydive.SolUniversalSkydiveService.emitCodexHandoff(draft)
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
        if(applyRoute && visible && !mobileServiceState.busy) {
            AlertDialog(onDismissRequest={applyRoute=false},title={Text(solTr("模型设置已更改", "Model settings changed"))},
                text={Text(solTr("重新连接后使用新设置。当前会话和文字草稿会保留。", "Reconnect to apply the changes. Your chat and draft will be kept."))},
                confirmButton={ TextButton(onClick={
                    applyRoute=false
                    channel?.post(JSONObject().put("type","reconnect"))
                }) {Text(solTr("重新连接", "Reconnect"))} },
                dismissButton={ TextButton(onClick={applyRoute=false}){Text(solTr("稍后", "Later"))} })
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
                    client.post(JSONObject().put("type","quote").put("text",draft))
                    dotOpen=false
                } else {
                    Toast.makeText(context,if (java.util.Locale.getDefault().language=="zh")
                        "聊天尚未就绪，请稍后重试" else "Chat is busy. Try again shortly.",Toast.LENGTH_SHORT).show()
                }
            },
        )
        if (!native) officialDot?.let { dot -> OfficialConnectionsDialog(dot) { officialDot=null } }
        if (community && !native) CommunityInviteDialog(app, palette) { community = false }
        if (!native) permissionPage?.let { page ->
            SolFeaturePermissionsScreen(palette.forMobileSetup(), app, osConnected, permissionTick,
                { permissionPage=null }, onMic, onCalls, onPair, Modifier.fillMaxSize(), page=page)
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
    onDocument:()->Unit = {},
    onRendererFailure:(RendererFault)->Unit = { onFailure() },
    onLayout: PhoneLayoutSink? = null,
    covered: Boolean = false,
) {
    val latestEvent by rememberUpdatedState(onEvent)
    val latestLink by rememberUpdatedState(onLink)
    val latestDocument by rememberUpdatedState(onDocument)
    var documentId by remember(target) { mutableIntStateOf(0) }
    var interactiveId by remember(target) { mutableIntStateOf(-1) }
    val port=remember(target) { PhonePort(target) { latestEvent(it) } }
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
            failed = onRendererFailure,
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
                chosen.size>20 -> "一次最多添加 20 个文件，请重新选择"
                chosen.isEmpty() || chosen.any { it.scheme!="content" } -> "无法读取所选文件，请重新选择"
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
    val exporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file=saving
        saving=null
        if(uri!=null && file!=null)scope.launch {
            val success=withContext(Dispatchers.IO) {
                runCatching {
                    val actual = file.canonicalFile
                    check(actual.isFile && actual.canRead())
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { out ->
                        actual.inputStream().use { it.copyTo(out) }
                    }
                }.isSuccess
            }
            Toast.makeText(context,if(success)"已保存文件" else "保存失败",Toast.LENGTH_SHORT).show()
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
                Toast.makeText(context,"无法打开保存位置，请重试",Toast.LENGTH_SHORT).show()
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
                textZoom=100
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
            webChromeClient=object:WebChromeClient() {
                override fun onShowFileChooser(view:WebView, result:ValueCallback<Array<Uri>>, options:FileChooserParams):Boolean {
                    if (view !== current) return false
                    webCall { callback?.onReceiveValue(null) }
                    callback=result
                    val intent=Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,options.mode==FileChooserParams.MODE_OPEN_MULTIPLE)
                    val accepts=options.acceptTypes.filter { it.contains("/") }.toTypedArray()
                    if(accepts.isNotEmpty())intent.putExtra(Intent.EXTRA_MIME_TYPES,accepts)
                    runCatching {picker.launch(intent)}.onFailure{
                        callback=null
                        webCall { result.onReceiveValue(null) }
                        Toast.makeText(context,"无法打开文件选择器",Toast.LENGTH_SHORT).show()
                    }
                    return true
                }
            }
            setDownloadListener { url,_,_,_,_ -> if (current === this) export(Uri.parse(url)) }
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    // Preemptively snap WindowManager top-focus to Display 0 BEFORE ACTION_UP so
                    // Chromium's showSoftInput is never silently dropped onto a HIDE-IME VirtualDisplay.
                    if (app.bgHelper.connected.value) {
                        SolImeFocusHelper.snapDisplay0TopFocusAsync(app, throttleMs = 80L)
                    }
                    if (!view.hasFocus() && isWebTouchInComposerZone(event.y, view.height, composerBounds.value)) {
                        view.isFocusable = true
                        view.isFocusableInTouchMode = true
                        view.requestFocus()
                    }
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
