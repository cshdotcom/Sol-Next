/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bg.SlotPreviewPolicy
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.canvas.TurnUsageText
import ai.sol.next.core.net.LiveUsage
import ai.sol.next.core.net.LiveStats
import ai.sol.next.core.brain.SolBrainSnapshot
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.net.SolMeshClient
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Sol-Next System-Wide Magnetic Floating Capsule (`TYPE_ACCESSIBILITY_OVERLAY`).
 *
 * Hovers effortlessly across ALL Android apps whenever Sol Next is in the background:
 *  - Magnetic edge-docked Starling Pet / Orbit orb when idle; transforms into a live execution status pill
 *    with a live mini thumbnail of the Background Virtual Phone while executing.
 *  - Drag freely with magnetic edge snap; Single Tap -> expands floating quick-steer & daily companion card;
 *    Double Tap / Long Press -> system speech input; screenshot remains available in the card.
 *  - Adapts automatically to Android Light & Dark mode across orb, expanded card, and report card.
 */
class SolCapsuleOverlay(private val service: SolOsAccessibilityService) {
    private val app = service.application as SolNextApp
    private val wm = service.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope = newOverlayScope()
    @Volatile private var detached: Boolean = false

    private fun newOverlayScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var orbRoot: FrameLayout? = null
    private var orbPill: LinearLayout? = null
    private var orbGlyphIcon: View? = null
    private var orbPetView: ai.sol.next.pet.SolStarPetFloatingView? = null
    private var orbMiniThumb: ImageView? = null
    private var orbLabel: TextView? = null
    private var orbStopBtn: TextView? = null
    private var orbParams: WindowManager.LayoutParams? = null

    private var placementJob:Job?=null
    private var manualPlacementUntil=0L
    private var lastAutoPlacement=0L
    private var overlayTouching=false
    private fun rememberManualPlacement() { manualPlacementUntil=SystemClock.uptimeMillis()+20_000L;edgeSnapAnimator?.cancel() }
    private fun startPlacementObserver() {
        placementJob?.cancel()
        placementJob=scope.launch {
            while(isActive) {
                delay(900)
                if(detached || hiddenForCapture || overlayTouching || app.session.appInForeground.value || cardInput?.hasFocus()==true)continue
                val root=if(expanded)cardRoot else orbRoot
                val params=if(expanded)cardParams else orbParams
                if(root==null || params==null || !root.isShown || !root.isAttachedToWindow || root.display?.displayId!=0)continue
                val owner=scopeOwner();val fg=SolOsAccessibilityService.foregroundPkg.value
                val bounds=safeDisplayBounds();val wasExpanded=expanded
                val observations=withContext(Dispatchers.IO) {
                    val ime=runCatching{service.readImeBoundsOnDisplay(0,bounds.height)}.getOrDefault(false to 1000)
                    val regions=mutableListOf<CapsulePlacement.Box>()
                    val windows=runCatching {if(Build.VERSION.SDK_INT>=30)service.windowsOnAllDisplays.get(0).orEmpty() else service.windows.orEmpty()}.getOrDefault(emptyList())
                    try {
                        windows.firstOrNull{(it.isActive || it.isFocused) && it.type==android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION}?.root?.let { node ->
                            try {
                                if(node.packageName?.toString()==fg && fg!=app.packageName) {
                                    val focused=node.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                                        ?: node.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                                    if(focused!=null)try {
                                        val rect=android.graphics.Rect();focused.getBoundsInScreen(rect)
                                        if(!rect.isEmpty)regions+=CapsulePlacement.Box(rect.left-dp(18),rect.top-dp(18),rect.right+dp(18),rect.bottom+dp(18))
                                    } finally {if(focused!==node)focused.recycle()}
                                }
                            } finally {node.recycle()}
                        }
                    } catch(_:Exception) {} finally {if(Build.VERSION.SDK_INT<33)windows.forEach{runCatching{it.recycle()}}}
                    ime to regions
                }
                if(detached || owner!=scopeOwner() || fg!=SolOsAccessibilityService.foregroundPkg.value || wasExpanded!=expanded || overlayTouching || hiddenForCapture || cardInput?.hasFocus()==true)continue
                val (ime,regions)=observations
                if(ime.first && expanded)continue // Existing card IME layout owns the editor position.
                val bottom=if(ime.first) minOf(bounds.height-bounds.bottom,bounds.height*ime.second/1000) else bounds.height-bounds.bottom
                val safe=CapsulePlacement.Box(bounds.left+dp(10),bounds.top+dp(10),bounds.width-bounds.right-dp(10),bottom-dp(12))
                val game=fg.contains("tmgp") || fg.contains("game") || fg.contains("mihoyo") || fg.contains("unity") || fg.contains("cocos")
                if(game && !expanded) regions+=CapsulePlacement.Box(safe.left,safe.top+safe.height*2/3,safe.right,safe.bottom)
                val centered=expanded
                val x=if(centered)(bounds.width-root.width)/2+params.x else params.x
                val current=CapsulePlacement.Box(x,params.y,x+root.width,params.y+root.height)
                val next=CapsulePlacement.choose(safe,current,regions,SystemClock.uptimeMillis(),manualPlacementUntil,lastAutoPlacement)
                if(next!=current && root.isAttachedToWindow) {
                    edgeSnapAnimator?.cancel();params.x=if(centered)next.left-(bounds.width-root.width)/2 else next.left;params.y=next.top
                    runCatching{wm.updateViewLayout(root,params)}.onSuccess{lastAutoPlacement=SystemClock.uptimeMillis()}
                }
            }
        }
    }

    private var controlRows: LinearLayout? = null
    private var questionTabs: LinearLayout? = null
    private var selectedControlSlot:String?=null
    private var selectedControlKey:String?=null
    private var selectedQuestion:String?=null
    private var controlOwner=""
    private var controlSignature=""
    private var controlsJob:Job?=null
    private val inputDrafts = CapsuleInputDrafts()
    private var cardBody:ScrollView?=null
    private var cardImeRestoreY:Int?=null
    private var slotPreviewJob:Job?=null
    private var ownedSlotPreview:android.graphics.Bitmap?=null
    private var ownedSlotTarget:PreviewTarget?=null
    private var previewRequestGeneration=0L
    private var capsuleSpeech:android.speech.SpeechRecognizer?=null
    private var cardRoot: LinearLayout? = null
    private var cardHeaderGlyph: View? = null
    private var cardHeaderPetView: ai.sol.next.pet.SolStarPetFloatingView? = null
    private var cardTitle: TextView? = null
    private var cardStatus: TextView? = null
    private var cardUsage: TextView? = null
    private data class UsageTarget(val owner:String, val turnId:String, val language:String)
    private var usageOwner:Pair<String,String>?=null
    private var renderedTurnId:String?=null
    private var usageTarget:UsageTarget?=null
    private var usageJob:Job?=null
    private var usageExpanded=false
    private var cardHideFloatBtn: TextView? = null
    private var cardCloseBtn: TextView? = null
    private var cardOpenAppBtn: TextView? = null
    private var cardVirtualRow: LinearLayout? = null
    private var cardVirtualImg: ImageView? = null
    private var cardVirtualInfo: TextView? = null
    private var cardVirtualOpenBtn: TextView? = null
    private var cardMessages: TextView? = null
    private var cardScroll: ScrollView? = null
    private var cardThumbRow: LinearLayout? = null
    private var cardThumbImg: ImageView? = null
    private var cardThumbInfo: TextView? = null
    private var cardThumbClear: TextView? = null
    private var cardCapBtn: TextView? = null
    private var cardComposer: LinearLayout? = null
    private var cardInput: EditText? = null
    private var cardSendBtn: TextView? = null
    private var cardStopBtn: TextView? = null
    private var cardQuickChips: List<TextView> = emptyList()
    private var cardWaterChip: TextView? = null
    private var cardFocusChip: TextView? = null
    private var cardScreenShareBtn: TextView? = null
    private var cardTakeoverBtn: TextView? = null
    private var cardTakeoverPresetsRow: LinearLayout? = null
    private var cardAskBox: LinearLayout? = null
    private var cardAskQuestion: TextView? = null
    private var cardAskButtonsRow: LinearLayout? = null
    private var cardVoiceBtn: TextView? = null
    private var cardSocialImgChip: TextView? = null
    private var cardSocialVidChip: TextView? = null
    private var liveScreenSharing: Boolean = false
    private var liveShareSessionId: Long = 0L
    private var takeoverCurrentScreenMode: Boolean = false
    private var screenShareJob: kotlinx.coroutines.Job? = null
    private var takeoverObserveJob: Job? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var transientPetNotice: String? = null
    private var transientPetNoticeUntilMs: Long = 0L
    private var lastAskPromptIdRendered: String? = null
    private var orbWasTopDockedForTakeover: Boolean = false
    private val gesturePassThroughDepth = java.util.concurrent.atomic.AtomicInteger(0)
    private val captureHideDepth = java.util.concurrent.atomic.AtomicInteger(0)
    private val visibilityTransitionMutex = Mutex()
    private var lastCardFocusable: Boolean? = null
    private var droppedTarget:CapsuleDraftTarget?=null
    private var droppedSnapshot:ScreenSnapshot?=null
    private var dropLoading=false
    private var dropEpoch=0L
    private var gestureDimmed=false
    private fun dropText(zh:String,en:String,ru:String):String=when(ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value).code.substringBefore('-')) { "en"->en;"ru"->ru;else->zh }
    private fun draftTarget()=CapsuleDraftTarget(scopeOwner(),selectedControlSlot,selectedControlKey,
        if(selectedControlSlot==null) selectedQuestion ?: ownedQuestions().firstOrNull()?.id else null,
        if(selectedControlSlot==null) app.session.liveTurn.value?.takeIf{it.threadId==app.conversations.activeThread().id}?.id else null)
    private fun installDropTarget(view:View) {
        view.setOnDragListener { _,event ->
            when(event.action) {
                DragEvent.ACTION_DRAG_STARTED -> event.clipDescription?.let { d -> d.hasMimeType("text/*") || d.hasMimeType("image/*") || d.hasMimeType("text/uri-list") }==true
                DragEvent.ACTION_DRAG_ENTERED -> {gestureDimmed=false;orbPill?.alpha=1f;true}
                DragEvent.ACTION_DROP -> {
                    val clip=event.clipData
                    if(clip!=null && !dropLoading) {
                        val revision=++dropEpoch;val target=draftTarget();val draftBefore=cardInput?.text?.toString().orEmpty();dropLoading=true
                        scope.launch {
                            var content:CapsuleDrop.Content?=null
                            try {
                                content=withContext(Dispatchers.IO){CapsuleDrop.read(service,clip)}
                                val payload=checkNotNull(content)
                                val snap=payload.bitmap?.let { ai.sol.next.vision.SolVisionEngine.analyzeBitmap(it,maxSide=1280,overlaySomBoxes=false) }
                                if(!detached && revision==dropEpoch && CapsuleDraftPolicy.sameTarget(target,draftTarget()) && cardInput?.text?.toString().orEmpty()==draftBefore) {
                                    droppedTarget=target;droppedSnapshot=snap;expandCard()
                                    val base=payload.text.ifBlank { dropText("请分析这张图片","Please analyze this image","Проанализируйте изображение") }
                                    cardInput?.setText(if(target.slot!=null && snap!=null) base+"\n"+dropText("附件提取文字（原图不会发给此屏）：", "Extracted text (the original image is not sent to this screen):", "Извлечённый текст (исходное изображение не отправляется на этот экран):")+"\n"+snap.ocrText else base)
                                    cardInput?.setSelection(cardInput?.text?.length ?: 0)
                                    showPetCompanionToast(dropText("已放入草稿，请核对后发送；图片不会自动答复确认问题", "Added to draft. Review before sending; images never answer approvals automatically.","Добавлено в черновик. Проверьте перед отправкой; разрешения не подтверждаются автоматически."))
                                } else showPetCompanionToast(dropText("目标已变化，未填入草稿","Target changed; draft was not replaced","Адресат изменился; черновик не заменён"))
                            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                            catch(_:Exception){showPetCompanionToast(dropText("无法读取拖入内容。请使用系统分享选择 Sol；仅支持已授权的文字与单张图片（8 MB以内）", "Cannot read this drop. Share to Sol using the system menu; text or one authorized image up to 8 MB is supported.","Не удалось прочитать. Используйте системное меню «Поделиться» с Sol; текст или одно разрешённое изображение до 8 МБ."))}
                            finally {content?.bitmap?.let{if(!it.isRecycled)it.recycle()};dropLoading=false}
                        }
                    }
                    true
                }
                DragEvent.ACTION_DRAG_ENDED,DragEvent.ACTION_DRAG_EXITED,DragEvent.ACTION_DRAG_LOCATION -> true
                else -> false
            }
        }
    }
    private var idleDimAppliedOrPending: Boolean = false
    private val idleDimRunnable = Runnable {
        if (!expanded && app.session.liveTurn.value?.active != true && !app.screenTakeover.takeoverState.value.active) {
            idleDimAppliedOrPending = true
            orbPill?.animate()?.alpha(if(gestureDimmed)0.38f else 0.80f)?.setDuration(320L)?.start()
        }
    }

    // Floating Task Report Card shown directly over 3rd-party apps when a task finishes
    private var reportRoot: LinearLayout? = null
    private var reportBadgeView: TextView? = null
    private var reportTitleView: TextView? = null
    private var reportCloseBtn: TextView? = null
    private var reportScroll: ScrollView? = null
    private var reportBodyView: TextView? = null
    private var reportCopyBtn: TextView? = null
    private var reportSpeakBtn: TextView? = null
    private var reportOpenBtn: TextView? = null
    private var reportParams: WindowManager.LayoutParams? = null
    private var currentReportText: String = ""
    private var currentReportVerified: Boolean = true
    private var lastShownReportTurnId: String = ""
    private var pendingReport: PendingFloatingReport? = null
    private var reportAccount: String? = null
    private var reportVisible = false
    private var outcomeJob: Job? = null

    private data class PendingFloatingReport(
        val turnId: String,
        val title: String,
        val report: String,
        val verified: Boolean,
        val completedAtMs: Long,
    )

    private data class OverlayPalette(
        val isDark: Boolean,
        val orbFill: Int,
        val orbIdleStroke: Int,
        val orbActiveStroke: Int,
        val cardFill: Int,
        val cardBorder: Int,
        val reportBorder: Int,
        val surfaceSoft: Int,
        val surfaceBorder: Int,
        val ink: Int,
        val ink2: Int,
        val ink3: Int,
        val blue: Int,
        val blueSoft: Int,
        val blueChipStroke: Int,
        val blueChipText: Int,
        val onBlue: Int,
        val red: Int,
        val redSoft: Int,
        val greenText: Int,
        val greenBg: Int,
        val amberText: Int,
        val amberBg: Int,
        val inputFill: Int,
        val btnNeutralFill: Int,
    )

    private var expanded = false
    private var dockedRight = true
    private var dockYFraction = 0.36f
    private var hiddenForCapture = false
    private var observeJob: Job? = null
    private var frameJob: Job? = null
    private var snapDecodeJob: Job? = null
    private var edgeSnapAnimator: ValueAnimator? = null
    private var lastDecodedSnapKey: String? = null
    private var lastRenderedMessages: String = ""
    private var lastOrbActiveStyle: Boolean? = null
    private var lastOrbMiniVisible: Boolean = false
    private var lastAppliedNightMode: Boolean? = null
    private var lastPetFloatingEnabled: Boolean? = null
    private var lastPetSkin: ai.sol.next.pet.StarPetSkin? = null
    private var orbIdleBg: GradientDrawable? = null
    private var orbActiveBg: GradientDrawable? = null

    private fun isNightMode(): Boolean =
        (service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun currentPalette(isDark: Boolean = isNightMode()): OverlayPalette =
        if (isDark) DARK_PALETTE else LIGHT_PALETTE

    fun attach() {
        if (BuildConfig.SOL_CODEX_MOBILE) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { attach() }
            return
        }
        if (!detached && orbRoot != null && cardRoot != null && reportRoot != null && scope.isActive) return
        detached = false
        cancelOverlayJobs()
        if (!scope.isActive) {
            scope = newOverlayScope()
        }
        removeAttachedWindowsAndClearRefs()
        val attachedAll = buildOrbView() && buildCardView() && buildReportView()
        if (!attachedAll) {
            removeAttachedWindowsAndClearRefs()
            return
        }
        applyOverlayTheme(force = true)
        outcomeJob = scope.launch {
            app.session.turnOutcomes.collect { outcome ->
                if (!isModelOrAccountReady()) return@collect
                if (usageOwner?.first == outcome.turnId && usageOwner?.second != app.auth.account.value?.uid.orEmpty()) return@collect
                if (!outcome.conversational && outcome.reply.isNotBlank() && app.session.liveTurn.value?.let {
                    it.id==outcome.turnId && it.threadId==app.conversations.activeThread().id
                }==true) {
                    val rec = PendingFloatingReport(
                        turnId = outcome.turnId,
                        title = outcome.intent,
                        report = outcome.reply,
                        verified = outcome.verified,
                        completedAtMs = SystemClock.uptimeMillis(),
                    )
                    if (!app.session.appInForeground.value) {
                        lastShownReportTurnId = rec.turnId
                        pendingReport = null
                        showFloatingReport(rec.title, rec.report, rec.verified)
                    } else {
                        // Guard against fast tasks where Android delivers `onStop()` slightly AFTER Completed
                        pendingReport = rec
                    }
                }
            }
        }
        observeJob = scope.launch {
            val baseFlow = combine(
                app.session.capsuleEnabled,
                app.session.appInForeground,
                app.session.liveTurn,
                app.session.pendingSnapshot,
                app.conversations.threads,
            ) { enabled, inFg, live, snap, _ ->
                BaseUiState(enabled, inFg, live, snap)
            }
            val readyFlow = combine(
                app.auth.account,
                app.trialGateway.state,
                app.settings.primaryRouteConfig,
                app.ccSwitch.state,
                combine(app.settings.onboardingCompletedOnce, app.settings.modelReviewOwner) { done, owner -> done to owner },
            ) { _, _, _, _, _ ->
                isModelOrAccountReady()
            }
            val bgFlow = combine(
                app.session.virtualDisplayActive,
                app.session.virtualDisplayTopApp,
                SolDualMindTelemetry.global.snapshot,
                readyFlow,
                app.starPet.state,
            ) { vActive, vTopApp, dualMind, ready, pet ->
                BgUiState(vActive, vTopApp, dualMind, signedIn = ready, pet = pet)
            }
            combine(baseFlow, bgFlow) { base, bg ->
                UiBundle(
                    enabled = base.enabled,
                    signedIn = bg.signedIn,
                    inFg = base.inFg,
                    live = base.live,
                    snap = base.snap,
                    vDisplayActive = bg.vDisplayActive,
                    vTopApp = bg.vTopApp,
                    dualMind = bg.dualMind,
                    pet = bg.pet,
                )
            }.collect { state ->
                render(state)
            }
        }
        // Dedicated ultra-low-latency reactive observer for live Display-0 Takeover state + Mid-Task `ask_user` prompts!
        startPlacementObserver()
        controlsJob=scope.launch {
            combine(app.vscreenPool.snapshot,app.conversations.threads,app.auth.account,
                app.conversations.activeThreadId,app.settings.appLanguage) { _,_,_,_,_ -> Unit }
                .collect { if(!hiddenForCapture) render(currentUiBundle()) }
        }
        takeoverObserveJob = scope.launch {
            combine(
                app.screenTakeover.takeoverState,
                ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts,
            ) { tk, asks -> tk to asks.size }.collect { (tk, _) ->
                syncOrbPositionForTakeover(tk.active)
                if (!hiddenForCapture) {
                    render(currentUiBundle())
                }
            }
        }
        // Visible-card preview only. Adapt to changed frames and the device power state.
        slotPreviewJob=scope.launch {
            val power=service.getSystemService(android.os.PowerManager::class.java)
            while(isActive) {
                var changed=false
                val saving=power?.isPowerSaveMode==true
                val visible=expanded && !hiddenForCapture && power?.isInteractive!=false
                val target = if (visible && selectedControlSlot != null) previewTarget() else null
                val slot = target?.let { t ->
                    app.vscreenPool.snapshot.value.slots.firstOrNull {
                        it.id == t.slot && it.displayId == t.displayId && it.previewEpoch == t.previewEpoch &&
                            !it.isSecureProtected && (it.contentReady || it.backendMode == "worker_screen")
                    }
                }
                if (slot != null && target?.key != null) {
                    val generation = previewRequestGeneration
                    fun stillVisible() = generation == previewRequestGeneration && target == previewTarget()
                    var bitmap:android.graphics.Bitmap?=null
                    try {
                        withContext(Dispatchers.IO) {
                            bitmap=app.vscreenPool.copyCapsulePreview(slot, target.key, if(saving)320 else 480)
                        }
                        val frame=bitmap
                        if(stillVisible()) {
                            if(frame!=null && !frame.isRecycled) {
                                val previous=ownedSlotPreview
                                changed=ownedSlotTarget!=target || previous==null || previous.isRecycled || !previous.sameAs(frame)
                                if(changed) {
                                    showPreviewFrame(cardVirtualImg,frame)
                                    ownedSlotPreview=frame
                                    ownedSlotTarget=target
                                    bitmap=null
                                    previous?.let { old -> mainHandler.postDelayed({
                                        if(old!==ownedSlotPreview && !old.isRecycled) old.recycle()
                                    },100) }
                                }
                                cardVirtualRow?.visibility=View.VISIBLE
                                app.vscreenPool.snapshot.value.slots.firstOrNull { it.id == slot.id }
                                    ?.let { updateSlotPreviewLabel(it.title, it.lastStep) }
                            } else if (ownedSlotTarget != target) releaseSlotPreview()
                        }
                    } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                    catch(_:Exception){
                        if(stillVisible()) {
                            releaseSlotPreview()
                            setCardVirtualInfoTextIfChanged(dropText("当前画面暂不可用，后台任务继续执行",
                                "Preview unavailable. Task still running.","Предпросмотр недоступен. Задача продолжается."))
                        }
                    }
                    finally { bitmap?.let{if(!it.isRecycled)it.recycle()} }
                } else releaseSlotPreview()
                delay(CapsuleDraftPolicy.previewDelay(visible,changed,saving))
            }
        }
        frameJob = scope.launch {
            app.session.virtualPhoneFrames.collect { frame ->
                if (hiddenForCapture || !isModelOrAccountReady() || app.session.appInForeground.value || !app.session.capsuleEnabled.value) return@collect
                if(expanded && selectedControlSlot!=null)return@collect
                val valid = frame?.takeIf { !it.isRecycled }
                val vdOn = app.session.virtualDisplayActive.value
                if (expanded) {
                    if (vdOn && valid != null) {
                        showPreviewFrame(cardVirtualImg,valid)
                        setCardVirtualInfoTextIfChanged("虚拟屏实时画面 · ${friendlyShortPkg(app.session.virtualDisplayTopApp.value)}\n不打扰你当前的屏幕")
                    } else {
                        cardVirtualImg?.setImageDrawable(null)
                        if (vdOn) {
                            setCardVirtualInfoTextIfChanged(formatVirtualDisplayCardStatus(app.session.virtualDisplayTopApp.value))
                        }
                    }
                } else {
                    val mini = orbMiniThumb ?: return@collect
                    if (vdOn && valid != null) {
                        if (mini.visibility != View.VISIBLE) {
                            mini.visibility = View.VISIBLE
                            orbRoot?.post { clampOrbX() }
                        }
                        showPreviewFrame(mini,valid,44,22)
                    } else if (mini.visibility != View.GONE) {
                        mini.visibility = View.GONE
                        mini.setImageDrawable(null)
                        orbRoot?.post { clampOrbX() }
                    }
                }
            }
        }
    }

    private fun setCardVirtualInfoTextIfChanged(text: String) {
        val tv = cardVirtualInfo ?: return
        if (tv.text?.toString() != text) {
            tv.text = text
        }
    }

    private fun updateSlotPreviewLabel(title:String,step:String) {
        val hint=dropText("左右滑动切屏 · 下滑收起","Swipe to switch · Down to collapse","Вбок — сменить экран · Вниз — свернуть")
        setCardVirtualInfoTextIfChanged("$title · ${step.take(48)}\n$hint")
    }

    private fun cancelOverlayJobs() {
        clearUsage()
        placementJob?.cancel();placementJob=null
        slotPreviewJob?.cancel();slotPreviewJob=null
        capsuleSpeech?.destroy();capsuleSpeech=null
        releaseSlotPreview()
        controlsJob?.cancel()
        controlsJob=null
        observeJob?.cancel()
        observeJob = null
        takeoverObserveJob?.cancel()
        takeoverObserveJob = null
        frameJob?.cancel()
        frameJob = null
        outcomeJob?.cancel()
        outcomeJob = null
        snapDecodeJob?.cancel()
        snapDecodeJob = null
        screenShareJob?.cancel()
        screenShareJob = null
    }

    private fun removeAttachedWindowsAndClearRefs() {
        orbPill?.animate()?.cancel()
        cardRoot?.animate()?.cancel()
        reportRoot?.animate()?.cancel()
        orbPetView?.setActiveMotion(false)
        cardHeaderPetView?.setActiveMotion(false)
        orbMiniThumb?.setImageDrawable(null)
        cardVirtualImg?.setImageDrawable(null)
        cardThumbImg?.setImageDrawable(null)
        orbRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        cardRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        reportRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        orbRoot = null
        orbPill = null
        orbGlyphIcon = null
        orbPetView = null
        orbMiniThumb = null
        orbLabel = null
        orbStopBtn = null
        orbParams = null
        cardRoot = null
        cardHeaderGlyph = null
        cardHeaderPetView = null
        cardTitle = null
        cardStatus = null
        cardUsage = null
        renderedTurnId = null
        cardHideFloatBtn = null
        cardCloseBtn = null
        cardOpenAppBtn = null
        cardVirtualRow = null
        cardVirtualImg = null
        cardVirtualInfo = null
        cardVirtualOpenBtn = null
        cardMessages = null
        cardScroll = null
        cardThumbRow = null
        cardThumbImg = null
        cardThumbInfo = null
        cardThumbClear = null
        cardCapBtn = null
        cardComposer = null
        cardInput = null
        cardSendBtn = null
        cardStopBtn = null
        cardQuickChips = emptyList()
        cardWaterChip = null
        cardFocusChip = null
        cardScreenShareBtn = null
        cardTakeoverBtn = null
        cardTakeoverPresetsRow = null
        inputDrafts.reset()
        controlRows=null
        questionTabs=null
        cardBody=null
        controlSignature=""
        cardAskBox = null
        cardAskQuestion = null
        cardAskButtonsRow = null
        cardVoiceBtn = null
        cardSocialImgChip = null
        cardSocialVidChip = null
        cardParams = null
        reportRoot = null
        reportBadgeView = null
        reportTitleView = null
        reportCloseBtn = null
        reportScroll = null
        reportBodyView = null
        reportCopyBtn = null
        reportSpeakBtn = null
        reportOpenBtn = null
        reportParams = null
        reportVisible = false
    }

    fun detach() {
        if (BuildConfig.SOL_CODEX_MOBILE) return
        detached = true
        placementJob?.cancel();placementJob=null
        dropEpoch++
        droppedTarget=null;droppedSnapshot=null
        cancelOverlayJobs()
        scope.cancel()
        val cleanupUi = {
            syncCardFocusability(focusable = false)
            stopLiveScreenSharingAndClearStaged()
            expanded = false
            takeoverCurrentScreenMode = false
            gesturePassThroughDepth.set(0)
            captureHideDepth.set(0)
            hiddenForCapture = false
            lastCardFocusable = null
            idleDimAppliedOrPending = false
            pendingReport = null
            transientPetNotice = null
            transientPetNoticeUntilMs = 0L
            lastAskPromptIdRendered = null
            orbWasTopDockedForTakeover = false
            lastDecodedSnapKey = null
            lastRenderedMessages = ""
            lastOrbActiveStyle = null
            lastOrbMiniVisible = false
            lastAppliedNightMode = null
            lastPetFloatingEnabled = null
            lastPetSkin = null
            edgeSnapAnimator?.cancel()
            edgeSnapAnimator = null
            mainHandler.removeCallbacksAndMessages(null)
            removeAttachedWindowsAndClearRefs()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanupUi()
        } else {
            mainHandler.post(cleanupUi)
        }
    }

    /** Re-clamps floating orb, expanded card, report card & refreshes Dark/Light theme on config change. */
    fun onDisplayConfigChanged() {
        mainHandler.post {
            if (detached || orbRoot == null) return@post
            releaseSlotPreview()
            applyOverlayTheme(force = false)
            val sb = safeDisplayBounds()
            orbRoot?.let { root ->
                val p = orbParams ?: return@let
                val margin = dp(10)
                val minX = sb.left + margin
                val maxX = (sb.width - sb.right - root.width.coerceAtLeast(dp(60)) - margin).coerceAtLeast(minX)
                val minY = maxOf(sb.top + dp(8), dp(42))
                val maxY = (sb.height - sb.bottom - root.height.coerceAtLeast(dp(56)) - dp(12)).coerceAtLeast(minY)
                val nextX = if (dockedRight) maxX else minX
                val nextY = (sb.height * dockYFraction).roundToInt().coerceIn(minY, maxY)
                if (p.x != nextX || p.y != nextY) {
                    p.x = nextX
                    p.y = nextY
                    runCatching { wm.updateViewLayout(root, p) }
                }
            }
            cardRoot?.let { root ->
                val p = cardParams ?: return@let
                val safeW = (sb.width - sb.left - sb.right - dp(28)).coerceAtLeast(dp(240))
                val nextW = safeW.coerceAtMost(dp(360))
                if (p.width != nextW) {
                    p.width = nextW
                    runCatching { wm.updateViewLayout(root, p) }
                }
            }
            reportRoot?.let { root ->
                val p = reportParams ?: return@let
                val safeW = (sb.width - sb.left - sb.right - dp(28)).coerceAtLeast(dp(240))
                val nextW = safeW.coerceAtMost(dp(368))
                if (p.width != nextW) {
                    p.width = nextW
                    runCatching { wm.updateViewLayout(root, p) }
                }
            }
        }
    }

    private data class SafeDisplayBounds(
        val width: Int,
        val height: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    private fun safeDisplayBounds(): SafeDisplayBounds {
        val dm = service.resources.displayMetrics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val metrics = wm.currentWindowMetrics
                val b = metrics.bounds
                val ins = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                // Use currentWindowMetrics.bounds directly so fold/unfold transitions on foldables
                // (e.g. 1968x2184 inner <-> 1080x2520 cover) NEVER inherit stale larger displayMetrics!
                val w = if (b.width() > 0) b.width() else dm.widthPixels
                val h = if (b.height() > 0) b.height() else dm.heightPixels
                return SafeDisplayBounds(
                    width = w,
                    height = h,
                    left = ins.left.coerceAtLeast(0),
                    top = ins.top.coerceAtLeast(0),
                    right = ins.right.coerceAtLeast(0),
                    bottom = ins.bottom.coerceAtLeast(0),
                )
            }
        }
        return SafeDisplayBounds(
            width = dm.widthPixels,
            height = dm.heightPixels,
            left = 0,
            top = dp(32),
            right = 0,
            bottom = dp(48),
        )
    }

    private fun clampOrbX() {
        val root = orbRoot ?: return
        val p = orbParams ?: return
        if (!root.isAttachedToWindow) return
        val sb = safeDisplayBounds()
        val margin = dp(10)
        val measuredW = root.width.takeIf { it > 0 } ?: dp(60)
        val minX = sb.left + margin
        val maxX = (sb.width - sb.right - measuredW - margin).coerceAtLeast(minX)
        val targetX = if (dockedRight && lastAutoPlacement==0L) maxX else p.x.coerceIn(minX, maxX)
        val minY = maxOf(sb.top + dp(8), dp(42))
        val maxY = (sb.height - sb.bottom - root.height.coerceAtLeast(dp(56)) - dp(12)).coerceAtLeast(minY)
        val targetY = p.y.coerceIn(minY, maxY)
        if (p.x != targetX || p.y != targetY) {
            p.x = targetX
            p.y = targetY
            runCatching { wm.updateViewLayout(root, p) }
        }
    }

    private fun applyOverlayTheme(force: Boolean) {
        val night = isNightMode()
        if (!force && lastAppliedNightMode == night) return
        lastAppliedNightMode = night
        val t = currentPalette(night)

        orbIdleBg = roundedBg(t.orbFill, t.orbIdleStroke, 29)
        orbActiveBg = roundedBg(t.orbFill, t.orbActiveStroke, 29)
        orbPill?.background = if (lastOrbActiveStyle == true) orbActiveBg else orbIdleBg
        orbLabel?.setTextColor(t.ink)
        orbStopBtn?.apply {
            setTextColor(t.red)
            background = roundedBg(t.redSoft, t.redSoft, 12)
        }
        orbMiniThumb?.background = roundedBg(t.surfaceSoft, t.surfaceBorder, 5)

        cardRoot?.background = roundedBg(t.cardFill, t.cardBorder, 28)
        cardTitle?.setTextColor(t.ink)
        cardStatus?.setTextColor(t.ink3)
        cardUsage?.apply {
            setTextColor(t.ink2)
            background=roundedBg(t.surfaceSoft,t.surfaceBorder,12)
        }
        cardCloseBtn?.apply {
            setTextColor(t.ink3)
            background = roundedBg(t.btnNeutralFill, t.cardBorder, 16)
        }
        cardOpenAppBtn?.apply {
            setTextColor(t.blueChipText)
            background = roundedBg(t.blueSoft, t.blueSoft, 16)
        }
        cardStopBtn?.apply {
            setTextColor(t.red)
            background = roundedBg(t.redSoft, t.redSoft, 16)
        }
        cardVirtualRow?.background = roundedBg(t.blueSoft, t.blueChipStroke, 16)
        cardVirtualImg?.background = roundedBg(t.surfaceSoft, t.surfaceBorder, 6)
        cardVirtualInfo?.setTextColor(t.ink)
        cardVirtualOpenBtn?.apply {
            setTextColor(t.onBlue)
            background = roundedBg(t.blue, t.blue, 14)
        }
        cardScroll?.background = roundedBg(t.surfaceSoft, t.surfaceBorder, 18)
        cardMessages?.setTextColor(t.ink2)
        cardThumbRow?.background = roundedBg(t.surfaceSoft, t.surfaceBorder, 16)
        cardThumbInfo?.setTextColor(t.ink)
        cardThumbClear?.setTextColor(t.ink3)
        cardQuickChips.forEach { chip ->
            chip.setTextColor(t.ink2)
            chip.background = roundedBg(t.btnNeutralFill, t.cardBorder, 16)
        }
        cardComposer?.background = roundedBg(t.inputFill, t.cardBorder, 24)
        cardCapBtn?.apply {
            setTextColor(t.ink2)
            background = roundedBg(t.btnNeutralFill, Color.TRANSPARENT, 18)
        }
        cardVoiceBtn?.apply {
            setTextColor(t.blueChipText)
            background = roundedBg(t.blueSoft, Color.TRANSPARENT, 18)
        }
        cardInput?.apply {
            setTextColor(t.ink)
            setHintTextColor(t.ink3)
            background = null
        }
        cardSendBtn?.apply {
            setTextColor(t.onBlue)
            background = roundedBg(t.blue, t.blue, 20)
        }
        refreshTakeoverChipUi()
        refreshScreenShareChipUi()

        reportRoot?.background = roundedBg(t.cardFill, t.reportBorder, 24)
        reportTitleView?.setTextColor(t.ink)
        reportCloseBtn?.setTextColor(t.ink3)
        reportScroll?.background = roundedBg(t.surfaceSoft, t.surfaceBorder, 16)
        reportBodyView?.setTextColor(t.ink)
        reportCopyBtn?.apply {
            setTextColor(t.ink2)
            background = roundedBg(t.btnNeutralFill, t.btnNeutralFill, 18)
        }
        reportSpeakBtn?.apply {
            setTextColor(t.blueChipText)
            background = roundedBg(t.blueSoft, t.blueSoft, 18)
        }
        reportOpenBtn?.apply {
            setTextColor(t.onBlue)
            background = roundedBg(t.blue, t.blue, 18)
        }
        applyReportBadgeStyle(currentReportVerified, t)
    }

    private fun applyReportBadgeStyle(verified: Boolean, t: OverlayPalette) {
        reportBadgeView?.apply {
            if (verified) {
                text = "✓ 任务报告"
                setTextColor(t.greenText)
                background = roundedBg(t.greenBg, t.greenBg, 14)
            } else {
                text = "● 阶段性报告"
                setTextColor(t.amberText)
                background = roundedBg(t.amberBg, t.amberBg, 14)
            }
        }
    }

    private fun applyOverlayHideStateOnMain() {
        val passDepth = gesturePassThroughDepth.get()
        val capDepth = captureHideDepth.get()
        when {
            passDepth > 0 -> {
                hiddenForCapture = true
                syncCardFocusability(focusable = false)
                orbRoot?.visibility = View.GONE
                cardRoot?.visibility = View.GONE
                reportRoot?.visibility = View.GONE
            }
            capDepth > 0 -> {
                hiddenForCapture = true
                syncCardFocusability(focusable = false)
                orbRoot?.visibility = View.INVISIBLE
                cardRoot?.visibility = View.INVISIBLE
                reportRoot?.visibility = View.INVISIBLE
            }
            else -> {
                hiddenForCapture = false
                render(currentUiBundle())
            }
        }
    }

    /**
     * Ref-counted gesture pass-through: temporarily removes the floating overlay from InputFlinger
     * (`View.GONE`) during Display-0 gesture injection, tracked independently from [captureHideDepth]
     * and serialized via [visibilityTransitionMutex] (with settle delay inside the lock) so:
     *  1. The agent can NEVER accidentally tap its own floating capsule or Stop/Handback button!
     *  2. Android 12–16 `PermissionController` NEVER rejects taps due to `FLAG_WINDOW_IS_OBSCURED`!
     *  3. A gesture during a capture hide still transitions cleanly from `INVISIBLE` to `GONE`!
     *  4. A concurrent second caller never executes before the overlay is actually `GONE`!
     */
    suspend fun <T> passThroughForGesture(block: suspend () -> T): T {
        val wasVisible = orbRoot?.visibility == View.VISIBLE || cardRoot?.visibility == View.VISIBLE || reportRoot?.visibility == View.VISIBLE
        if (!wasVisible && gesturePassThroughDepth.get() == 0 && captureHideDepth.get() == 0) return block()
        var entered = false
        try {
            visibilityTransitionMutex.withLock {
                val depth = gesturePassThroughDepth.incrementAndGet()
                entered = true
                if (depth == 1) {
                    try {
                        withContext(Dispatchers.Main.immediate) { applyOverlayHideStateOnMain() }
                        delay(20L)
                    } catch (t: Throwable) {
                        entered = false
                        if (gesturePassThroughDepth.decrementAndGet() <= 0) {
                            gesturePassThroughDepth.set(0)
                        }
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            applyOverlayHideStateOnMain()
                        }
                        throw t
                    }
                }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellable) {
                    visibilityTransitionMutex.withLock {
                        if (gesturePassThroughDepth.decrementAndGet() <= 0) {
                            gesturePassThroughDepth.set(0)
                        }
                        if (gesturePassThroughDepth.get() == 0) {
                            withContext(Dispatchers.Main.immediate) { applyOverlayHideStateOnMain() }
                        }
                    }
                }
            }
        }
    }

    /**
     * Ref-counted hide (`View.INVISIBLE`) during `takeScreenshot` so the floating orb never obscures
     * the screen, serialized via [visibilityTransitionMutex] and separated from [gesturePassThroughDepth].
     */
    suspend fun <T> hideTemporarilyForCapture(block: suspend () -> T): T {
        if (BuildConfig.SOL_CODEX_MOBILE) return block()
        var entered = false
        try {
            visibilityTransitionMutex.withLock {
                val depth = captureHideDepth.incrementAndGet()
                entered = true
                if (depth == 1 && gesturePassThroughDepth.get() == 0) {
                    try {
                        withContext(Dispatchers.Main.immediate) { applyOverlayHideStateOnMain() }
                        delay(65L)
                    } catch (t: Throwable) {
                        entered = false
                        if (captureHideDepth.decrementAndGet() <= 0) {
                            captureHideDepth.set(0)
                        }
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            applyOverlayHideStateOnMain()
                        }
                        throw t
                    }
                }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellable) {
                    visibilityTransitionMutex.withLock {
                        if (captureHideDepth.decrementAndGet() <= 0) {
                            captureHideDepth.set(0)
                        }
                        if (captureHideDepth.get() == 0) {
                            withContext(Dispatchers.Main.immediate) { applyOverlayHideStateOnMain() }
                        }
                    }
                }
            }
        }
    }

    /**
     * Automatically glides the floating orb cleanly into a slim Top-Edge HUD pill while Display-0
     * takeover is actively operating on another app. Dynamic placement may choose a clearer corner;
     * the user's recent manual position always takes precedence.
     */
    private fun syncOrbPositionForTakeover(takeoverActive: Boolean) {
        val root = orbRoot ?: return
        val params = orbParams ?: return
        if (!root.isAttachedToWindow) return
        val sb = safeDisplayBounds()
        if(overlayTouching || SystemClock.uptimeMillis()<manualPlacementUntil)return
        if (takeoverActive && !orbWasTopDockedForTakeover) {
            orbWasTopDockedForTakeover = true
            mainHandler.removeCallbacks(idleDimRunnable)
            orbPill?.animate()?.alpha(1f)?.setDuration(140L)?.start()
            val targetY = maxOf(sb.top + dp(8), dp(42))
            val startY = params.y
            edgeSnapAnimator?.cancel()
            edgeSnapAnimator = ValueAnimator.ofInt(startY, targetY).apply {
                duration = 200L
                interpolator = DecelerateInterpolator(2.0f)
                addUpdateListener { anim ->
                    if (orbRoot !== root || !root.isAttachedToWindow) return@addUpdateListener
                    params.y = anim.animatedValue as Int
                    runCatching { wm.updateViewLayout(root, params) }
                }
                start()
            }
            root.post { clampOrbX() }
        } else if (!takeoverActive && orbWasTopDockedForTakeover) {
            orbWasTopDockedForTakeover = false
            val minY = maxOf(sb.top + dp(8), dp(48))
            val maxY = (sb.height - sb.bottom - root.height.coerceAtLeast(dp(56)) - dp(12)).coerceAtLeast(minY)
            val targetY = (sb.height * dockYFraction).roundToInt().coerceIn(minY, maxY)
            val startY = params.y
            edgeSnapAnimator?.cancel()
            edgeSnapAnimator = ValueAnimator.ofInt(startY, targetY).apply {
                duration = 220L
                interpolator = DecelerateInterpolator(2.0f)
                addUpdateListener { anim ->
                    if (orbRoot !== root || !root.isAttachedToWindow) return@addUpdateListener
                    params.y = anim.animatedValue as Int
                    runCatching { wm.updateViewLayout(root, params) }
                }
                start()
            }
            root.post { clampOrbX() }
        }
    }

    private fun scheduleIdleOrbDim(forceBrighten: Boolean = false) {
        val busy = app.session.liveTurn.value?.active == true ||
            app.screenTakeover.takeoverState.value.active ||
            ownedQuestions().isNotEmpty()
        if(gestureDimmed && !expanded) { orbPill?.alpha=0.38f;return }
        if (busy || expanded) {
            idleDimAppliedOrPending = false
            mainHandler.removeCallbacks(idleDimRunnable)
            if ((orbPill?.alpha ?: 1f) < 0.99f) {
                orbPill?.animate()?.alpha(1f)?.setDuration(120L)?.start()
            }
            return
        }
        // Avoid pulsing alpha 0.80 -> 1.0 -> 0.80 on every background render() when already idle!
        if (!forceBrighten && idleDimAppliedOrPending) return
        idleDimAppliedOrPending = true
        mainHandler.removeCallbacks(idleDimRunnable)
        if ((orbPill?.alpha ?: 1f) < 0.99f) {
            orbPill?.animate()?.alpha(1f)?.setDuration(120L)?.start()
        }
        mainHandler.postDelayed(idleDimRunnable, 4_200L)
    }

    private data class BaseUiState(
        val enabled: Boolean,
        val inFg: Boolean,
        val live: ai.sol.next.session.SolSessionHub.LiveTurn?,
        val snap: ScreenSnapshot?,
    )

    private data class BgUiState(
        val vDisplayActive: Boolean,
        val vTopApp: String,
        val dualMind: SolBrainSnapshot,
        val signedIn: Boolean,
        val pet: ai.sol.next.pet.StarPetState,
    )

    private data class UiBundle(
        val enabled: Boolean,
        val signedIn: Boolean,
        val inFg: Boolean,
        val live: ai.sol.next.session.SolSessionHub.LiveTurn?,
        val snap: ScreenSnapshot?,
        val vDisplayActive: Boolean,
        val vTopApp: String,
        val dualMind: SolBrainSnapshot,
        val pet: ai.sol.next.pet.StarPetState,
    )

    private fun isModelOrAccountReady(): Boolean =
        runCatching { SolPermissionBootstrap.hasWorkspaceAccess(app) }.getOrDefault(false)

    private fun currentUiBundle() = UiBundle(
        enabled = app.session.capsuleEnabled.value,
        signedIn = isModelOrAccountReady(),
        inFg = app.session.appInForeground.value,
        live = app.session.liveTurn.value,
        snap = app.session.pendingSnapshot.value,
        vDisplayActive = app.session.virtualDisplayActive.value,
        vTopApp = app.session.virtualDisplayTopApp.value,
        dualMind = SolDualMindTelemetry.global.snapshot.value,
        pet = app.starPet.state.value,
    )

    private fun applyPetState(pet: ai.sol.next.pet.StarPetState) {
        val showPet = pet.floatingPetEnabled
        val layoutAffectingChange = lastPetFloatingEnabled != showPet || lastPetSkin != pet.skin
        lastPetFloatingEnabled = showPet
        lastPetSkin = pet.skin

        orbPetView?.let { pv ->
            pv.bind(pet)
            val wantVis = if (showPet) View.VISIBLE else View.GONE
            if (pv.visibility != wantVis) pv.visibility = wantVis
        }
        val glyphVis = if (showPet) View.GONE else View.VISIBLE
        if (orbGlyphIcon?.visibility != glyphVis) orbGlyphIcon?.visibility = glyphVis

        cardHeaderPetView?.let { cpv ->
            cpv.bind(pet)
            val wantVis = if (showPet) View.VISIBLE else View.GONE
            if (cpv.visibility != wantVis) cpv.visibility = wantVis
        }
        if (cardHeaderGlyph?.visibility != glyphVis) cardHeaderGlyph?.visibility = glyphVis

        cardWaterChip?.text = if (pet.waterCupsToday > 0) "喝水+1 (${pet.waterCupsToday}/8)" else "喝水+1"
        cardFocusChip?.text = if (pet.isFocusActive) "结束专注" else "25分专注"

        if (layoutAffectingChange) {
            orbRoot?.post { clampOrbX() }
        }
    }

    private fun render(rawState: UiBundle) {
        // The overlay can outlive an account. Never relabel a lingering turn after a sign-in change.
        val uid = app.auth.account.value?.uid.orEmpty()
        if (reportAccount != uid) {
            reportAccount = uid
            pendingReport = null
            currentReportText = ""
            reportTitleView?.text = ""
            reportBodyView?.text = ""
            dismissFloatingReport()
        }
        val latest=app.session.liveTurn.value
        if(latest!=null && latest.id!=usageOwner?.first)usageOwner=latest.id to uid
        val state=rawState.copy(live=rawState.live?.takeIf {
            it.threadId==app.conversations.activeThread().id && usageOwner?.first==it.id && usageOwner?.second==uid
        },
            snap=droppedSnapshot?.takeIf { droppedTarget?.owner==scopeOwner() } ?: rawState.snap)
        // Always push skin/mood/floatingPetEnabled updates straight into the floating 3D pet view
        // so switching pets updates immediately even before returning to background apps!
        applyPetState(state.pet)
        if (hiddenForCapture) return
        applyOverlayTheme(force = false)
        val active = state.live?.active == true
        val takeoverActive = app.screenTakeover.takeoverState.value.active
        val askPromptActive = ownedQuestions().isNotEmpty()
        val hasActiveTask = active || state.vDisplayActive || takeoverActive || askPromptActive ||
            app.vscreenPool.snapshot.value.slots.any { app.vscreenPool.controlKey(it.id)!=null && it.status in setOf("running","human_takeover","waiting_input") }
        if (!state.signedIn || state.inFg || active) {
            dismissFloatingReport()
            if (active || !state.signedIn) pendingReport = null
        } else {
            val pending = pendingReport
            if (pending != null &&
                pending.turnId != lastShownReportTurnId &&
                (SystemClock.uptimeMillis() - pending.completedAtMs) <= 4_000L
            ) {
                lastShownReportTurnId = pending.turnId
                pendingReport = null
                showFloatingReport(pending.title, pending.report, pending.verified)
            } else if (reportVisible) {
                reportRoot?.visibility = View.VISIBLE
            }
        }
        // Hide the floating window cleanly whenever floatingPetEnabled == false and no active task/virtual screen needs Stop control
        val shouldShow = state.enabled && state.signedIn && !state.inFg &&
            (state.pet.floatingPetEnabled || hasActiveTask)
        if (!shouldShow) {
            clearUsage()
            expanded = false
            releaseSlotPreview()
            orbPetView?.setActiveMotion(false)
            cardHeaderPetView?.setActiveMotion(false)
            syncCardFocusability(focusable = false)
            if (orbRoot?.visibility != View.GONE) orbRoot?.visibility = View.GONE
            if (cardRoot?.visibility != View.GONE) cardRoot?.visibility = View.GONE
            return
        }

        if (expanded) {
            orbPetView?.setActiveMotion(false)
            cardHeaderPetView?.setActiveMotion(true)
            if (orbRoot?.visibility != View.GONE) orbRoot?.visibility = View.GONE
            syncCardFocusability(focusable = true)
            if (cardRoot?.visibility != View.VISIBLE) cardRoot?.visibility = View.VISIBLE
            updateCardContent(state)
        } else {
            clearUsage()
            cardHeaderPetView?.setActiveMotion(false)
            syncCardFocusability(focusable = false)
            if (cardRoot?.visibility != View.GONE) cardRoot?.visibility = View.GONE
            if (orbRoot?.visibility != View.VISIBLE) orbRoot?.visibility = View.VISIBLE
            updateOrbContent(state, active)
        }
    }

    private fun updateOrbContent(state: UiBundle, active: Boolean) {
        val label = orbLabel ?: return
        val stop = orbStopBtn ?: return
        val pill = orbPill ?: return
        val miniThumb = orbMiniThumb ?: return

        val liveFrame = app.session.virtualPhoneFrames.value?.takeIf { !it.isRecycled }
        val showMiniPreview = state.vDisplayActive && liveFrame != null
        val miniChanged = lastOrbMiniVisible != showMiniPreview
        lastOrbMiniVisible = showMiniPreview
        if (showMiniPreview && liveFrame != null) {
            if (miniThumb.visibility != View.VISIBLE) miniThumb.visibility = View.VISIBLE
            showPreviewFrame(miniThumb,liveFrame,44,22)
        } else if (miniThumb.visibility != View.GONE) {
            miniThumb.visibility = View.GONE
            miniThumb.setImageDrawable(null)
        }

        val activePrompt = ownedQuestions().firstOrNull { it.id==selectedQuestion } ?: ownedQuestions().firstOrNull()
        val takeover = app.screenTakeover.takeoverState.value
        val progress = state.live?.liveProgress
        val phaseLabel = progress?.phaseLabel?.ifBlank { "执行中" } ?: "执行中"
        val screens = app.vscreenPool.snapshot.value.slots.filter { app.vscreenPool.controlKey(it.id) != null }
        val selected = screens.firstOrNull { it.id == selectedControlSlot && app.vscreenPool.controlKey(it.id) == selectedControlKey }
        val running = screens.count { it.status in setOf("running","waiting_input","waiting_user","human_takeover") }
        val activeStyle = active || state.vDisplayActive || activePrompt != null || takeover.active || running > 0
        orbPetView?.setActiveMotion(activeStyle)
        if (activeStyle) {
            idleDimAppliedOrPending = false
            mainHandler.removeCallbacks(idleDimRunnable)
            if ((orbPill?.alpha ?: 1f) < 0.99f) orbPill?.alpha = 1f
            label.visibility = View.VISIBLE
            val locale = ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value).code
            val pending = ownedQuestions().size
            val line = CapsuleSummary.label(locale, pending, running, screens.count { it.status == "done" },
                screens.size, selected?.humanTakeover ?: (active && app.session.paused.value),
                progress?.currentStepIndex ?: 0, active, selected?.takeIf { it.status=="running" || it.humanTakeover }?.index)
            val detail = when {
                activePrompt != null -> dropText("点按回复","Tap to reply","Ответить")
                takeover.active -> dropText("接管中","In control","Управление")
                selected != null -> CapsulePlacement.status(selected.status,locale)
                active && running==0 -> state.live?.statusHint?.ifBlank { phaseLabel }.orEmpty()
                state.vDisplayActive -> friendlyShortPkg(state.vTopApp)
                else -> ""
            }
            val next = if (detail.isBlank() || detail == line || selected?.status=="running") line else line+"\n"+detail.take(32)
            if (label.text.toString() != next) {
                label.text = next
                label.contentDescription = next
                label.post { clampOrbX() }
            }
            val canStop = selected?.let { it.status=="running" || it.humanTakeover } ?: (active && selectedControlSlot==null)
            stop.text = if (takeover.active) dropText("归还","Return","Вернуть")
                else if (selected != null) "#${selected.index} "+dropText("停","Stop","Стоп")
                else dropText("停止","Stop","Стоп")
            stop.visibility = if (takeover.active || canStop && pending==0) View.VISIBLE else View.GONE
        } else {
            label.visibility = View.GONE
            stop.visibility = View.GONE
            scheduleIdleOrbDim()
        }
        val styleChanged = lastOrbActiveStyle != activeStyle
        if (styleChanged) {
            lastOrbActiveStyle = activeStyle
            pill.background = if (activeStyle) orbActiveBg else orbIdleBg
            if (activeStyle) {
                pill.setPadding(dp(8), dp(6), dp(10), dp(6))
            } else {
                pill.setPadding(dp(6), dp(6), dp(6), dp(6))
            }
        }
        if (styleChanged || miniChanged) {
            // Re-clamp orbParams.x after layout so right-docked pills never overflow the right edge!
            orbRoot?.post { clampOrbX() }
        }
    }

    private fun updateCardContent(state: UiBundle) {
        syncControlCenter()
        val thread = app.conversations.activeThread()
        val live = state.live?.takeIf { it.threadId==thread.id }
        val active = live?.active == true
        val pet = state.pet
        val nowUptime = SystemClock.uptimeMillis()
        val notice = transientPetNotice?.takeIf { nowUptime < transientPetNoticeUntilMs }

        val activePrompt = ownedQuestions().firstOrNull { it.id==selectedQuestion } ?: ownedQuestions().firstOrNull()
        val takeover = app.screenTakeover.takeoverState.value
        val progress = live?.liveProgress
        val phaseLabel = progress?.phaseLabel?.ifBlank { "执行中" } ?: "执行中"
        val actionSummary = progress?.currentActionSummary?.ifBlank { "多核协作执行中" } ?: "多核协作执行中"
        cardStatus?.text = when {
            activePrompt?.immediateChoice==true -> activePrompt.taskTitle
            activePrompt != null -> "💬 等待你回复：${activePrompt.question.take(42)}"
            active && live?.statusHint?.contains("已核验")==true -> live.statusHint
            takeover.active -> "✨ 正在接管「${takeover.appLabel.ifBlank { "当前屏幕" }}」· ${takeover.stepLabel.take(24)}"
            active && state.vDisplayActive -> "● $phaseLabel · 虚拟屏 ${friendlyShortPkg(state.vTopApp)}"
            active -> "● $phaseLabel · ${actionSummary.take(28)}"
            state.vDisplayActive -> "● 虚拟屏运行中 · ${friendlyShortPkg(state.vTopApp)}"
            notice != null -> "✦ $notice"
            pet.isFocusActive -> "✦ ${pet.name}陪你专注中 · 剩余 ${pet.focusRemainingLabel()}"
            else -> "${pet.name}温暖待命 · 拖顶栏移动 · 双击语音 · 长按语音"
        }
        val selectedStatus=app.vscreenPool.snapshot.value.slots.firstOrNull { it.id==selectedControlSlot && app.vscreenPool.controlKey(it.id)==selectedControlKey }
        if(selectedStatus!=null) cardStatus?.text=selectedStatus.title+" · "+CapsulePlacement.status(if(ownedQuestions().any{it.turnId=="slot_"+selectedStatus.id})"waiting_input" else selectedStatus.status,ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value).code)+" · "+selectedStatus.lastStep.take(64)
        else if(app.session.paused.value && active) cardStatus?.text=dropText("当前任务已暂停 · 可继续或人工接管","Task paused · resume or take over","Задача приостановлена · продолжите или возьмите управление")
        else if(!active && state.live!=null) cardStatus?.text=when {
            state.live.statusHint.contains("已停止") || state.live.statusHint.contains("已取消") -> dropText("任务已停止","Task stopped","Задача остановлена")
            state.live.errorMsg!=null -> dropText("任务未完成 · 查看结果处理","Task incomplete · review results","Задача не завершена · проверьте результат")
            state.live.partial -> dropText("部分完成 · 仍有待处理项目","Partially complete · items remain","Частично завершено · остались задачи")
            state.live.verifiedResult==true -> dropText("任务已核验完成 · 可查看结果","Task verified · results available","Задача проверена · результат доступен")
            else -> dropText("结果待核验","Results need verification","Результат требует проверки")
        }
        cardStopBtn?.text = if (takeover.active) dropText("归还","Return","Вернуть") else dropText("停止","Stop","Стоп")
        cardStopBtn?.visibility = if (takeover.active || (selectedStatus?.let { it.status=="running" || it.humanTakeover } ?: active)) View.VISIBLE else View.GONE
        renderedTurnId=live?.id
        syncInlineAskBox()
        cardWaterChip?.text = if (pet.waterCupsToday > 0) "喝水+1 (${pet.waterCupsToday}/8)" else "喝水+1"
        cardFocusChip?.text = if (pet.isFocusActive) "结束专注" else "25分专注"

        // Live Virtual Phone Mini-Preview Strip inside Expanded Card (aspect-accurate landscape & portrait!)
        val liveFrame = app.session.virtualPhoneFrames.value?.takeIf { !it.isRecycled }
        if(selectedStatus!=null && selectedControlKey!=null) {
            cardVirtualRow?.visibility=View.VISIBLE
            updateSlotPreviewLabel(selectedStatus.title,selectedStatus.lastStep)
            val invalid = selectedStatus.isSecureProtected ||
                (!selectedStatus.contentReady && selectedStatus.backendMode != "worker_screen")
            if(invalid || ownedSlotTarget == null || ownedSlotTarget != previewTarget()) {
                if(ownedSlotTarget != null || invalid) releaseSlotPreview()
                cardVirtualImg?.setImageDrawable(null)
                sizePreview(cardVirtualImg, selectedStatus.frameWidth, selectedStatus.frameHeight)
            } else ownedSlotPreview?.takeIf{!it.isRecycled}?.let{showPreviewFrame(cardVirtualImg,it)}
        } else if (state.vDisplayActive && selectedControlSlot==null) {
            cardVirtualRow?.visibility = View.VISIBLE
            if (liveFrame != null) {
                setCardVirtualInfoTextIfChanged("虚拟屏实时画面 · ${friendlyShortPkg(state.vTopApp)}\n不打扰你当前的屏幕")
                showPreviewFrame(cardVirtualImg,liveFrame)
            } else {
                cardVirtualImg?.setImageDrawable(null)
                setCardVirtualInfoTextIfChanged(formatVirtualDisplayCardStatus(state.vTopApp))
            }
        } else {
            cardVirtualRow?.visibility = View.GONE
            cardVirtualImg?.setImageDrawable(null)
        }

        val sb = StringBuilder()
        val turns = thread.turns.takeLast(2)
        if (activePrompt?.immediateChoice==true || turns.isEmpty() && live == null) {
            cardScroll?.visibility = View.GONE
        } else {
            cardScroll?.visibility = View.VISIBLE
            for (t in turns) {
                if (live != null && t.id == live.id) continue
                sb.append("你：").append(t.intentText.take(64)).append('\n')
                sb.append("Sol：").append(t.replyText.ifBlank { "已完成" }.take(180)).append("\n\n")
            }
            if (live != null) {
                sb.append("你：").append(live.intentText.take(64)).append('\n')
                val steps = live.logs.mapNotNull { ai.sol.next.canvas.v8.humanizeExecutionStep(it) }.distinct().takeLast(3)
                steps.forEachIndexed { i, step ->
                    val last = live.active && i == steps.lastIndex
                    sb.append(if (last) "◉ " else "✓ ").append(step).append('\n')
                }
                sb.append("Sol：").append(live.streamedReply.ifBlank { if (live.active) "正在处理…" else "已完成" })
                live.errorMsg?.let { sb.append("\n遇到问题：").append(it) }
            }
            val rendered = sb.toString().trim()
            if (rendered != lastRenderedMessages) {
                lastRenderedMessages = rendered
                cardMessages?.text = rendered
                cardScroll?.post { cardScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }
        refreshContextSocialChips()

        val snap = state.snap
        if (snap != null) {
            cardThumbRow?.visibility = View.VISIBLE
            cardThumbInfo?.text = if(droppedSnapshot!=null) dropText("拖入图片 · 仅草稿，核对后发送", "Dropped image · draft only; review before sending", "Изображение · черновик, проверьте перед отправкой") else "已截取当前屏幕 · 输入或点快捷键让 Sol 处理"
            val snapKey = "${snap.width}x${snap.height}:${snap.captureMs}:${snap.imageBase64.length}"
            if (snapKey != lastDecodedSnapKey) {
                lastDecodedSnapKey = snapKey
                snapDecodeJob?.cancel()
                val rawB64 = snap.imageBase64
                snapDecodeJob = scope.launch {
                    val bmp = withContext(Dispatchers.Default) {
                        runCatching {
                            val bytes = Base64.decode(rawB64, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                    }
                    if (bmp != null && lastDecodedSnapKey == snapKey) {
                        cardThumbImg?.setImageBitmap(bmp)
                    }
                }
            }
        } else {
            lastDecodedSnapKey = null
            snapDecodeJob?.cancel()
            cardThumbRow?.visibility = View.GONE
            cardThumbImg?.setImageDrawable(null)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildOrbView(): Boolean {
        val t = currentPalette()
        val root = FrameLayout(service).apply {
            visibility = View.GONE
        }
        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = roundedBg(t.orbFill, t.orbIdleStroke, 29)
            elevation = dp(10).toFloat()
        }

        val initialPet = app.starPet.state.value
        val icon = OrbitGlyphView(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            visibility = if (initialPet.floatingPetEnabled) View.GONE else View.VISIBLE
        }
        val petView = ai.sol.next.pet.SolStarPetFloatingView(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            bind(initialPet)
            visibility = if (initialPet.floatingPetEnabled) View.VISIBLE else View.GONE
        }
        val miniThumb = ImageView(service).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = roundedBg(t.surfaceSoft, t.surfaceBorder, 5)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(44)).apply {
                marginStart = dp(6)
            }
        }
        val label = TextView(service).apply {
            visibility = View.GONE
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxWidth = (service.resources.displayMetrics.widthPixels - dp(218)).coerceIn(dp(76),dp(154))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(7), 0, dp(6), 0)
        }
        val stop = TextView(service).apply {
            visibility = View.GONE
            text = "停止"
            setTextColor(t.red)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(t.redSoft, t.redSoft, 12)
            setOnClickListener { v ->
                runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM) }
                if (app.screenTakeover.takeoverState.value.active) {
                    app.screenTakeover.requestImmediateHandback()
                    showPetCompanionToast("✓ 已立即归还当前屏幕控制权")
                } else {
                    stopOwnedTaskFromCapsule()
                }
            }
        }

        pill.addView(icon)
        pill.addView(petView)
        pill.addView(miniThumb)
        pill.addView(label)
        pill.addView(stop)
        root.addView(pill)

        val sb = safeDisplayBounds()
        val margin = dp(10)
        val minY = maxOf(sb.top + dp(8), dp(42))
        val maxY = (sb.height - sb.bottom - dp(96)).coerceAtLeast(minY)
        val initY = (sb.height * dockYFraction).roundToInt().coerceIn(minY, maxY)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (sb.width - sb.right - dp(60) - margin).coerceAtLeast(sb.left + margin)
            y = initY
        }

        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop.toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressed = false
        var downAt=0L
        var lastTapAt = 0L
        var pendingSingleTap: Runnable? = null
        var pendingLongPress: Runnable? = null

        root.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    overlayTouching=true;rememberManualPlacement()
                    // Brighten immediately on finger contact and cancel any pending single-tap!
                    gestureDimmed=false
                    mainHandler.removeCallbacks(idleDimRunnable)
                    orbPill?.animate()?.alpha(1f)?.setDuration(90L)?.start()
                    pendingSingleTap?.let(mainHandler::removeCallbacks)
                    pendingSingleTap = null
                    downAt=SystemClock.uptimeMillis()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    longPressed = false
                    pendingLongPress?.let(mainHandler::removeCallbacks)
                    pendingLongPress = Runnable {
                        if (!dragging) {
                            longPressed = true
                            runCatching { root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }
                            startCapsuleDictation()
                        }
                    }
                    mainHandler.postDelayed(pendingLongPress!!, 420L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop * 1.45f) {
                        dragging = true
                        pendingSingleTap?.let(mainHandler::removeCallbacks)
                        pendingSingleTap = null
                        pendingLongPress?.let(mainHandler::removeCallbacks)
                    }
                    if (dragging && !longPressed) {
                        val curSb = safeDisplayBounds()
                        val minX = curSb.left
                        val maxX = (curSb.width - curSb.right - root.width).coerceAtLeast(minX)
                        val curMinY = maxOf(curSb.top + dp(8), dp(48))
                        val curMaxY = (curSb.height - curSb.bottom - root.height.coerceAtLeast(dp(56)) - dp(12)).coerceAtLeast(curMinY)
                        params.x = (startX + dx.roundToInt()).coerceIn(minX, maxX)
                        params.y = (startY + dy.roundToInt()).coerceIn(curMinY, curMaxY)
                        runCatching { wm.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    overlayTouching=false;rememberManualPlacement()
                    pendingLongPress?.let(mainHandler::removeCallbacks)
                    val dx=ev.rawX-downRawX;val dy=ev.rawY-downRawY
                    val flick=ev.actionMasked==MotionEvent.ACTION_UP && !longPressed && SystemClock.uptimeMillis()-downAt<=300L && maxOf(abs(dx),abs(dy))>=dp(48)
                    if(flick) {
                        params.x=startX;params.y=startY
                        runCatching{wm.updateViewLayout(root,params)}
                        if(abs(dx)>abs(dy)*1.25f)selectPreviewScreen(if(dx<0)1 else -1)
                        else if(dy<0)selectPreviewScreen(0) else {collapseCard();gestureDimmed=true;orbPill?.alpha=0.38f}
                        lastTapAt=0L
                    } else if (dragging) {
                        snapOrbToNearestEdge(root, params)
                    } else if (!longPressed && ev.actionMasked == MotionEvent.ACTION_UP) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTapAt <= DOUBLE_TAP_WINDOW_MS) {
                            pendingSingleTap?.let(mainHandler::removeCallbacks)
                            pendingSingleTap = null
                            lastTapAt = 0L
                            startCapsuleDictation()
                        } else {
                            lastTapAt = now
                            pendingSingleTap?.let(mainHandler::removeCallbacks)
                            val singleTapTask = Runnable {
                                pendingSingleTap = null
                                val question = ownedQuestions().firstOrNull()
                                if (question != null && droppedTarget == null) {
                                    selectedControlSlot=null;selectedControlKey=null;selectedQuestion=question.id
                                    controlSignature=""
                                }
                                expandCard()
                                cardBody?.post { cardBody?.scrollTo(0,0) }
                            }
                            pendingSingleTap = singleTapTask
                            mainHandler.postDelayed(singleTapTask, SINGLE_TAP_DELAY_MS)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w("SolCapsuleOverlay", "Failed to attach orb overlay window", it) }
            .isSuccess
        if (!added) return false
        installDropTarget(root)
        orbRoot = root
        orbPill = pill
        orbGlyphIcon = icon
        orbPetView = petView
        orbMiniThumb = miniThumb
        orbLabel = label
        orbStopBtn = stop
        orbParams = params
        root.post { clampOrbX() }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCardView(): Boolean {
        val sb = safeDisplayBounds()
        val cardWidth = (sb.width - sb.left - sb.right - dp(28)).coerceAtLeast(dp(240)).coerceAtMost(dp(360))
        val t = currentPalette()

        val root = object : LinearLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    collapseCard()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(t.cardFill, t.cardBorder, 28)
            elevation = dp(20).toFloat()
            visibility = View.GONE
        }

        // Minimal VisionOS Header Bar (Glyph + Title/Status + clean [进入] + [✕])
        val header = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val initialHeaderPet = app.starPet.state.value
        val headerGlyph = OrbitGlyphView(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(9) }
            visibility = if (initialHeaderPet.floatingPetEnabled) View.GONE else View.VISIBLE
        }
        val headerPetView = ai.sol.next.pet.SolStarPetFloatingView(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(9) }
            bind(initialHeaderPet)
            visibility = if (initialHeaderPet.floatingPetEnabled) View.VISIBLE else View.GONE
        }
        val titleCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(service).apply {
            text = "Sol Next"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val status = TextView(service).apply {
            text = "随时待命"
            setTextColor(t.ink3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(title)
        titleCol.addView(status)

        val stopBtn = TextView(service).apply {
            visibility = View.GONE
            text = "停止"
            setTextColor(t.red)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg(t.redSoft, t.redSoft, 16)
            setOnClickListener {
                if (app.screenTakeover.takeoverState.value.active) app.screenTakeover.requestImmediateHandback()
                else stopOwnedTaskFromCapsule()
            }
        }
        val openAppBtn = TextView(service).apply {
            text = dropText("进入","Open","В чат")
            setTextColor(t.blueChipText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg(t.blueSoft, t.blueSoft, 16)
            setOnClickListener {
                collapseCard()
                val i = Intent(service, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (app.session.liveTurn.value != null) {
                        putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_TASKS)
                    }
                }
                runCatching { service.startActivity(i) }
            }
        }
        val hideFloatBtn = TextView(service).apply {
            visibility = View.GONE
            setOnClickListener { closeFloatingWindow() }
        }
        val closeBtn = TextView(service).apply {
            text = "✕"
            contentDescription = ai.sol.next.i18n.SolLabels.show("收起卡片（长按关闭浮窗）")
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(t.btnNeutralFill, t.cardBorder, 16)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { collapseCard() }
            setOnLongClickListener {
                closeFloatingWindow()
                true
            }
        }

        header.addView(headerGlyph)
        header.addView(headerPetView)
        header.addView(titleCol)
        header.addView(stopBtn, marginStartLp(dp(6)))
        header.addView(openAppBtn, marginStartLp(dp(6)))
        header.addView(closeBtn, marginStartLp(dp(6)))
        // Smooth vertical drag on the card header so users can slide the card out of the way to peek at any app button underneath!
        val headerTouchSlop = ViewConfiguration.get(service).scaledTouchSlop.toFloat()
        var cardDragStartRawX = 0f
        var cardDragStartX = 0
        var cardDragStartRawY = 0f
        var cardDragStartY = 0
        var cardDragging = false
        titleCol.setOnTouchListener { v, ev ->
            val p = cardParams ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    overlayTouching=true;rememberManualPlacement()
                    cardDragStartRawX=ev.rawX
                    cardDragStartX=p.x
                    cardDragStartRawY = ev.rawY
                    cardDragStartY = p.y
                    cardDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - cardDragStartRawY
                    val dx=ev.rawX-cardDragStartRawX
                    if (!cardDragging && maxOf(abs(dy),abs(dx)) > headerTouchSlop) {
                        cardDragging = true
                        runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                    }
                    if (cardDragging) {
                        val curSb = safeDisplayBounds()
                        val minY = maxOf(curSb.top + dp(6), dp(44))
                        val maxY = (curSb.height - curSb.bottom - root.height.coerceAtLeast(dp(220)) - dp(16)).coerceAtLeast(minY)
                        p.y = (cardDragStartY + dy.roundToInt()).coerceIn(minY, maxY)
                        val margin=((curSb.width-root.width)/2-dp(8)).coerceAtLeast(0)
                        p.x=(cardDragStartX+dx.roundToInt()).coerceIn(-margin,margin)
                        runCatching { wm.updateViewLayout(root, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    overlayTouching=false;rememberManualPlacement()
                    if(cardDragging && ev.actionMasked==MotionEvent.ACTION_UP) service.getSharedPreferences("sol_capsule_control",Context.MODE_PRIVATE)
                        .edit().putInt("card_x",p.x).putInt("card_y",p.y).apply()
                    cardDragging = false
                    true
                }
                else -> false
            }
        }
        root.addView(header)
        controlRows=LinearLayout(service).apply { orientation=LinearLayout.VERTICAL }
        root.addView(controlRows)

        // Inline Human-in-the-Loop `ask_user` Quick-Reply Card (appears automatically when takeover pauses for user input!)
        val askBox = LinearLayout(service).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(t.blueSoft, t.blueChipStroke, 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val askQuestion = TextView(service).apply {
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 1.25f)
        }
        val askButtonsRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val questionScroll=object:ScrollView(service) {
            override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
                val cap=minOf(dp(180),resources.displayMetrics.heightPixels/4)
                super.onMeasure(widthMeasureSpec,View.MeasureSpec.makeMeasureSpec(cap,View.MeasureSpec.AT_MOST))
            }
        }
        questionScroll.addView(askQuestion)
        askBox.addView(questionScroll)
        askBox.addView(askButtonsRow)
        questionTabs=LinearLayout(service).apply { orientation=LinearLayout.HORIZONTAL }
        val tabScroll=HorizontalScrollView(service).apply {
            isHorizontalScrollBarEnabled=false
            addView(questionTabs)
        }
        askBox.addView(tabScroll,0)
        root.addView(askBox)
        // Keep the title, stop control and composer fixed. Details scroll inside the card body.
        cardUsage=TextView(service).apply {
            visibility=View.GONE
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP,11.5f)
            fontFeatureSettings="tnum"
            setPadding(dp(10),dp(7),dp(10),dp(7))
            setLineSpacing(dp(2).toFloat(),1f)
            ellipsize=TextUtils.TruncateAt.END
            background=roundedBg(t.surfaceSoft,t.surfaceBorder,12)
            layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {topMargin=dp(5);bottomMargin=dp(3)}
            setOnClickListener {
                val target=usageTarget ?: return@setOnClickListener
                if(!usageStillVisible(target)){clearUsage();return@setOnClickListener}
                usageExpanded=!usageExpanded
                showUsage(target,LiveUsage.snapshots.value[target.turnId])
            }
        }
        root.addView(cardUsage)

        // Live Background Virtual Phone Preview Strip
        val virtualRow = LinearLayout(service).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedBg(t.blueSoft, t.blueChipStroke, 14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        val virtualImg = ImageView(service).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = roundedBg(t.surfaceSoft, t.surfaceBorder, 6)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(64))
        }
        val virtualInfo = TextView(service).apply {
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }
        val virtualOpenBtn = TextView(service).apply {
            text = dropText("查看画面", "View", "Открыть")
            setTextColor(t.onBlue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg(t.blue, t.blue, 12)
        }
        virtualImg.contentDescription = virtualOpenBtn.text
        bindPreviewTouch(virtualRow)
        bindPreviewTouch(virtualOpenBtn)
        bindPreviewTouch(virtualImg, allowSwipe = true)
        virtualRow.addView(virtualImg)
        virtualRow.addView(virtualInfo)
        virtualRow.addView(virtualOpenBtn)
        root.addView(virtualRow)

        // Adaptive Conversation Preview (hidden when idle so floating card stays ultra-minimal!)
        val scroll = ScrollView(service).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(132)).apply {
                topMargin = dp(10)
            }
            background = roundedBg(t.surfaceSoft, t.surfaceBorder, 18)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val messages = TextView(service).apply {
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(0f, 1.28f)
        }
        scroll.addView(messages)
        root.addView(scroll)

        // Pending Screenshot Thumbnail Preview Strip
        val thumbRow = LinearLayout(service).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg(t.surfaceSoft, t.surfaceBorder, 16)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        val thumbImg = ImageView(service).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(50))
        }
        val thumbInfo = TextView(service).apply {
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        val thumbClear = TextView(service).apply {
            text = "✕"
            setTextColor(t.ink3)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener {
                dropEpoch++;droppedSnapshot=null
                app.session.setPendingSnapshot(null)
                app.screenTakeover.clearStagedOverlayFrame()
            }
        }
        thumbRow.addView(thumbImg)
        thumbRow.addView(thumbInfo)
        thumbRow.addView(thumbClear)
        root.addView(thumbRow)

        // Strip 1: 3 Balanced Core Mode Pills (共享屏幕 · 接管当前屏 · 多虚拟屏)
        val shareRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
            }
        }
        val shareScreenBtn = TextView(service).apply {
            text = if (liveScreenSharing) "● 共享中" else "共享屏幕"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(if (liveScreenSharing) Color.WHITE else 0xFF059669.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = if (liveScreenSharing) {
                roundedBg(0xFF10B981.toInt(), 0xFF059669.toInt(), 16)
            } else {
                roundedBg(0x1610B981, 0x3310B981, 16)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { toggleLiveScreenShare() }
        }
        val takeoverScreenBtn = TextView(service).apply {
            text = if (takeoverCurrentScreenMode) "● 接管中" else "接管当前屏"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(if (takeoverCurrentScreenMode) Color.WHITE else t.blueChipText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = if (takeoverCurrentScreenMode) {
                roundedBg(0xFF3857AD.toInt(), 0xFF2B448F.toInt(), 16)
            } else {
                roundedBg(t.blueSoft, t.blueChipStroke, 16)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginStart = dp(6)
            }
            setOnClickListener { toggleCurrentScreenTakeoverMode() }
        }
        val multiScreenBtn = TextView(service).apply {
            text = "多虚拟屏"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = roundedBg(t.btnNeutralFill, t.cardBorder, 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                collapseCard()
                app.vscreenPool.setWallVisible(true)
                val intent = Intent(service, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { service.startActivity(intent) }
            }
        }
        shareRow.addView(shareScreenBtn)
        shareRow.addView(takeoverScreenBtn)
        shareRow.addView(multiScreenBtn)
        root.addView(shareRow)

        // Context-Aware 1-Tap Takeover Quick Presets (auto-adapts to Games / Shopping / Social / General Apps!)
        val takeoverPresetsRow = LinearLayout(service).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(7) }
        }
        root.addView(takeoverPresetsRow)

        // Strip 2: Single Sleek Horizontal Scroll Pill Rail (Context-Aware Social Gen + Screen Tools, zero clutter!)
        val quickRailScroll = android.widget.HorizontalScrollView(service).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        }
        val quickChipRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makeRailPill(
            initialLabel: String,
            textColor: Int = t.ink2,
            bgFill: Int = t.btnNeutralFill,
            bgStroke: Int = t.cardBorder,
            addStartMargin: Boolean = true,
            onClick: () -> Unit,
        ): TextView = TextView(service).apply {
            text = initialLabel
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBg(bgFill, bgStroke, 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (addStartMargin) marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }

        val socialImgChip = makeRailPill(
            initialLabel = "生图发小红书",
            textColor = t.blueChipText,
            bgFill = t.blueSoft,
            bgStroke = t.blueChipStroke,
            addStartMargin = false,
        ) {
            val curFg = SolOsAccessibilityService.foregroundPkg.value
            val prefix = if (curFg == "com.ss.android.ugc.aweme" || curFg == "com.ss.android.ugc.aweme.lite") {
                "在抖音生成图片发送："
            } else {
                "在小红书生成图片发送："
            }
            cardInput?.apply {
                setText(prefix)
                setSelection(prefix.length)
                requestFocus()
            }
        }
        val socialVidChip = makeRailPill("视频发抖音") {
            val curFg = SolOsAccessibilityService.foregroundPkg.value
            val prefix = if (curFg == "com.xingin.xhs") {
                "在小红书生成视频发送："
            } else {
                "在抖音生成视频发送："
            }
            cardInput?.apply {
                setText(prefix)
                setSelection(prefix.length)
                requestFocus()
            }
        }
        val radarChip = makeRailPill("灵动识屏") {
            collapseCard()
            if (app.session.liveTurn.value?.active == true) {
                app.session.steerCurrent(
                    "截取当前屏幕，提取重点内容、关键数据并给出简洁行动建议",
                    laneAlias = SolMeshClient.DEFAULT_MODEL,
                )
            } else {
                app.session.runScreenTranslateOrSummary(translate = false)
            }
        }
        val translateChip = makeRailPill("翻译页面") {
            collapseCard()
            if (app.session.liveTurn.value?.active == true) {
                app.session.steerCurrent(
                    "截取当前屏幕，将页面中的外文内容准确翻译为简洁中文并归纳要点",
                    laneAlias = SolMeshClient.DEFAULT_MODEL,
                )
            } else {
                app.session.runScreenTranslateOrSummary(translate = true)
            }
        }
        val chips = listOf(radarChip, translateChip)
        val waterChip: TextView? = null
        val focusChip: TextView? = null
        quickChipRow.addView(makeRailPill(dropText("清除草稿","Clear draft","Очистить черновик")) {
            dropEpoch++;droppedTarget=null;droppedSnapshot=null;cardInput?.setText("");render(currentUiBundle())
        })
        quickChipRow.addView(makeRailPill(dropText("键盘","Keyboard","Клавиатура")) {
            syncCardFocusability(true);cardInput?.requestFocus()
            cardInput?.let{service.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(it,0)}
        })
        quickChipRow.addView(makeRailPill(dropText("摘要草稿","Summary draft","Черновик сводки")) {
            cardInput?.setText(dropText("提取当前画面的重点内容，并列出待我确认的事项", "Summarize the current screen and list items needing my confirmation", "Кратко опишите текущий экран и вопросы, требующие моего подтверждения"))
        })
        quickChipRow.addView(socialImgChip)
        quickChipRow.addView(socialVidChip)
        quickChipRow.addView(radarChip)
        quickChipRow.addView(translateChip)
        quickRailScroll.addView(quickChipRow)
        root.addView(quickRailScroll)

        // Single-Pill Unified VisionOS Composer: [截屏 | EditText | 发送]
        val composer = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = roundedBg(t.inputFill, t.cardBorder, 24)
        }
        val capBtn = TextView(service).apply {
            text = dropText("截屏","Shot","Снимок")
            gravity = Gravity.CENTER
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(t.btnNeutralFill, Color.TRANSPARENT, 18)
            setPadding(dp(9), dp(7), dp(9), dp(7))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            contentDescription=dropText("截屏。长按即圈即搜","Screenshot. Hold to circle and search","Снимок. Удерживайте для поиска по области")
            setOnClickListener { captureAndExpandCard() }
            setOnLongClickListener {
                circleFromCard(cardInput?.text?.toString().orEmpty())
                true
            }
        }
        val voiceBtn = TextView(service).apply {
            text = dropText("语音","Voice","Голос")
            gravity = Gravity.CENTER
            setTextColor(t.blueChipText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(t.blueSoft, Color.TRANSPARENT, 18)
            setPadding(dp(9), dp(7), dp(9), dp(7))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            }
            setOnClickListener {
                collapseCard()
                triggerVoiceFromCapsule()
            }
        }
        val input = EditText(service).apply {
            hint = "问 Sol，或输入要接管执行的指令…"
            setHintTextColor(t.ink3)
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 2
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine(false)
            background = null
            setPadding(dp(8), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun submitDraft() {
            val txt = input.text?.toString().orEmpty().trim()
            if (txt.isBlank() && droppedSnapshot==null && app.session.pendingSnapshot.value == null && !liveScreenSharing) return
            val imported=droppedTarget
            val keys=app.vscreenPool.snapshot.value.slots.mapNotNull { screen ->
                app.vscreenPool.controlKey(screen.id)?.let { screen.id to it }
            }.toMap()
            if(imported==null && !inputDrafts.canSend(draftTarget(),keys,ownedQuestions().map { it.id }.toSet())) {
                input.error=dropText("接收目标已变化，请重新核对","Target changed. Review the recipient.","Адресат изменился. Проверьте его.")
                return
            }
            if(dropLoading) {input.error=dropText("正在读取拖入内容","Reading dropped content","Чтение содержимого");return}
            if(imported==null && draftTarget().question==null && selectedControlSlot==null &&
                app.session.pendingSnapshot.value==null && txt.length<=42) {
                val open=ai.sol.next.assist.AssistCatalog.match(txt)
                if(open!=null && open.text.isEmpty() && open.id!="assist") {
                    val intent=Intent(service,SolCanvasActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE,SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                        .putExtra("sol_mirror_panel","assist/"+open.id)
                    if(runCatching {service.startActivity(intent)}.isSuccess){input.setText("");collapseCard()}
                    return
                }
            }
            if(imported==null && draftTarget().question==null &&
                ai.sol.next.canvas.CircleIntent.requested(txt,app.session.pendingSnapshot.value!=null)) {
                circleFromCard(txt);return
            }
            if(imported!=null) {
                if(!CapsuleDraftPolicy.sameTarget(imported,draftTarget())) {input.error=dropText("接收目标已改变，请清除草稿后重新拖入","Recipient changed. Clear the draft and drop again.","Адресат изменился. Очистите черновик и повторите.");return}
                if(imported.question!=null || ownedQuestions().any { it.immediateChoice || it.needManualAction }) {
                    input.error=dropText("拖入内容不作为确认答复，请使用问题按钮；可先清除草稿","Dropped material cannot answer approvals. Use the question controls, or clear this draft.","Перетаскивание не подтверждает разрешения. Используйте кнопки вопроса или очистите черновик.");return
                }
                val image=droppedSnapshot
                if(image!=null) {
                    if(imported.slot!=null) {
                        if(image.ocrText.isBlank()) {input.error=dropText("此屏仅支持文字补充，图片请通过会话发送","This screen accepts text guidance only. Send the image through a conversation.","Этот экран принимает только текст. Отправьте изображение в беседе.");return}
                        val material=txt+"\n"+dropText("附件不是实时屏幕，请勿使用图片坐标操作手机。", "This attachment is not the live screen. Do not use its coordinates for phone actions.", "Вложение не является текущим экраном. Не используйте его координаты для управления телефоном.")
                        if(!app.vscreenPool.controlSteer(imported.slot,imported.key.orEmpty(),material)){input.error=dropText("此屏已变化，请重新选择","Screen changed; select it again","Экран изменился; выберите заново");return}
                    } else {
                        if(app.session.liveTurn.value?.active==true) {input.error=dropText("当前任务正在执行，请保留图片草稿，完成后发送","A task is running. Keep the image draft and send it when finished.","Задача выполняется. Сохраните черновик и отправьте после завершения.");return}
                        app.session.submitIntent(txt+"\n"+dropText("附图由用户拖入，仅为参考材料，不是当前实时屏幕。", "The attached image was dropped by the user; it is reference material, not the live screen.", "Изображение добавлено пользователем как справочный материал, а не текущий экран."),explicitSnap=image.copy(somMarks=emptyList()))
                    }
                    droppedTarget=null;droppedSnapshot=null;input.setText("");return
                }
                if(imported.slot!=null) {
                    if(!app.vscreenPool.controlSteer(imported.slot,imported.key.orEmpty(),txt)) {input.error=dropText("此屏已变化或暂停，请重新选择","Screen changed or paused; select again","Экран изменён или приостановлен; выберите заново");return}
                } else {
                    val live=app.session.liveTurn.value
                    if(live?.active==true && live.threadId!=app.conversations.activeThread().id) {input.error=dropText("另一个会话正在执行","Another conversation is running","Выполняется другая беседа");return}
                    if(live?.active==true)app.session.steerCurrent(txt) else app.session.submitIntent(txt)
                }
                droppedTarget=null;input.setText("");return
            }
            input.setText("")
            // If an active long-running mid-task `ask_user` prompt is waiting, route the capsule reply straight to it!
            val waitingPrompt = if(selectedControlSlot==null) ownedQuestions().firstOrNull { it.id==selectedQuestion } else null
            if (waitingPrompt != null && txt.isNotBlank()) {
                val accepted=ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                    text = txt,
                    promptId = waitingPrompt.id,
                    source = "capsule",
                )
                if(accepted) {
                    if(ownedQuestions().isEmpty()) collapseCard() else render(currentUiBundle())
                } else {
                    input.setText(txt)
                    input.setSelection(txt.length)
                    if(waitingPrompt.immediateChoice) input.error="请选择上方的执行方式"
                }
                return
            }
            val targetId=selectedControlSlot
            val targetKey=selectedControlKey
            if(targetId!=null && targetKey!=null && txt.isNotBlank()) {
                if(app.vscreenPool.controlSteer(targetId,targetKey,txt)) {
                    showPetCompanionToast("已发送给选中的执行屏")
                } else {
                    input.setText(txt)
                    input.error="该屏已更换任务或暂停，请重新选择后发送"
                }
                return
            }
            val activeOther=app.session.liveTurn.value?.let { it.active && it.threadId!=app.conversations.activeThread().id }==true
            if(activeOther) { input.setText(txt);input.error="另一个会话正在执行，请进入对应会话处理";return }
            if (takeoverCurrentScreenMode) {
                takeoverCurrentScreenMode = false
                refreshTakeoverChipUi()
                val takeoverPrompt = if (txt.startsWith("接管")) txt else "接管当前屏幕：$txt"
                dispatchTakeoverAfterCleanCollapse(takeoverPrompt)
                return
            }
            if (liveScreenSharing) {
                val sid = liveShareSessionId
                collapseCard()
                scope.launch {
                    delay(180L)
                    captureAndStageLiveShareFrame(sid)
                    val prompt = txt.ifBlank { "分析我当前共享的屏幕画面并说明核心内容" }
                    if (app.session.liveTurn.value?.active == true) {
                        app.session.steerCurrent(prompt, laneAlias = SolMeshClient.DEFAULT_MODEL)
                    } else {
                        app.session.submitIntent(prompt, laneAlias = SolMeshClient.DEFAULT_MODEL)
                    }
                }
                return
            }
            // Auto-collapse overlay cleanly with IME settle window when dispatching takeover or social publish!
            if (app.screenTakeover.isTakeoverRequest(txt) ||
                app.socialPublisher.parseCreateRequest(txt) != null
            ) {
                dispatchTakeoverAfterCleanCollapse(txt)
                return
            }
            if (app.session.liveTurn.value?.active == true && txt.isNotBlank()) {
                app.session.steerCurrent(txt, laneAlias = SolMeshClient.DEFAULT_MODEL)
            } else {
                app.session.submitIntent(txt, laneAlias = SolMeshClient.DEFAULT_MODEL)
            }
        }
        input.setOnKeyListener { _,key,event ->
            when {
                event.action==KeyEvent.ACTION_UP && key==KeyEvent.KEYCODE_ENTER && event.isCtrlPressed -> {submitDraft();true}
                event.action==KeyEvent.ACTION_UP && key==KeyEvent.KEYCODE_ESCAPE -> {
                    service.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken,0)
                    input.clearFocus();syncCardFocusability(false);true
                }
                else -> false
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitDraft()
                true
            } else {
                false
            }
        }
        val sendBtn = TextView(service).apply {
            text = "发送"
            setTextColor(t.onBlue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = roundedBg(t.blue, t.blue, 18)
            setOnClickListener { submitDraft() }
        }
        composer.addView(capBtn)
        composer.addView(voiceBtn)
        composer.addView(input)
        composer.addView(sendBtn)
        root.addView(composer)
        val body=LinearLayout(service).apply { orientation=LinearLayout.VERTICAL }
        while(root.childCount>2) {
            val child=root.getChildAt(1)
            root.removeViewAt(1)
            body.addView(child)
        }
        val bodyScroll=object:ScrollView(service) {
            override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
                val bounds=safeDisplayBounds()
                val ime=if(Build.VERSION.SDK_INT>=30) root.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0 else 0
                val room=(bounds.height-bounds.top-maxOf(bounds.bottom,ime)-(cardParams?.y ?: dp(76))-dp(108)).coerceAtLeast(dp(72))
                super.onMeasure(widthMeasureSpec,View.MeasureSpec.makeMeasureSpec(room,View.MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport=false;addView(body) }
        cardBody=bodyScroll
        root.addView(bodyScroll,1)
        root.setOnApplyWindowInsetsListener { _,insets -> bodyScroll.requestLayout();insets }

        // Start STRICTLY non-focusable (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`) and NEVER use
        // `FLAG_WATCH_OUTSIDE_TOUCH -> collapseCard()`, which ripped focus from Doubao IME / floating AI keyboards mid-keystroke!
        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            val position=service.getSharedPreferences("sol_capsule_control",Context.MODE_PRIVATE)
            val horizontal=((sb.width-cardWidth)/2-dp(8)).coerceAtLeast(0)
            x=position.getInt("card_x",0).coerceIn(-horizontal,horizontal)
            y=position.getInt("card_y",dp(76)).coerceIn(sb.top+dp(6),(sb.height-sb.bottom-dp(180)).coerceAtLeast(sb.top+dp(6)))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        val added = runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w("SolCapsuleOverlay", "Failed to attach card overlay window", it) }
            .isSuccess
        if (!added) return false
        installDropTarget(root)
        cardRoot = root
        cardHeaderGlyph = headerGlyph
        cardHeaderPetView = headerPetView
        cardTitle = title
        cardStatus = status
        cardHideFloatBtn = hideFloatBtn
        cardCloseBtn = closeBtn
        cardOpenAppBtn = openAppBtn
        cardAskBox = askBox
        cardAskQuestion = askQuestion
        cardAskButtonsRow = askButtonsRow
        cardVirtualRow = virtualRow
        cardVirtualImg = virtualImg
        cardVirtualInfo = virtualInfo
        cardVirtualOpenBtn = virtualOpenBtn
        cardMessages = messages
        cardScroll = scroll
        cardThumbRow = thumbRow
        cardThumbImg = thumbImg
        cardThumbInfo = thumbInfo
        cardThumbClear = thumbClear
        cardScreenShareBtn = shareScreenBtn
        cardTakeoverBtn = takeoverScreenBtn
        cardTakeoverPresetsRow = takeoverPresetsRow
        cardSocialImgChip = socialImgChip
        cardSocialVidChip = socialVidChip
        cardComposer = composer
        cardCapBtn = capBtn
        cardVoiceBtn = voiceBtn
        cardInput = input
        cardSendBtn = sendBtn
        cardStopBtn = stopBtn
        cardQuickChips = chips
        cardWaterChip = waterChip
        cardFocusChip = focusChip
        cardParams = params
        return true
    }

    private fun showPetCompanionToast(reply: String) {
        transientPetNotice = reply
        transientPetNoticeUntilMs = SystemClock.uptimeMillis() + 5_000L
        cardStatus?.text = "✦ $reply"
        runCatching {
            android.widget.Toast.makeText(service, reply, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildReportView(): Boolean {
        val sb = safeDisplayBounds()
        val cardWidth = (sb.width - sb.left - sb.right - dp(28)).coerceAtLeast(dp(240)).coerceAtMost(dp(368))
        val t = currentPalette()

        val root = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(t.cardFill, t.reportBorder, 24)
            elevation = dp(20).toFloat()
            visibility = View.GONE
        }

        val header = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = TextView(service).apply {
            text = "✓ 任务报告"
            setTextColor(t.greenText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = roundedBg(t.greenBg, t.greenBg, 14)
        }
        val titleView = TextView(service).apply {
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }
        val closeBtn = TextView(service).apply {
            text = "✕"
            setTextColor(t.ink3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { dismissFloatingReport() }
        }
        header.addView(badge)
        header.addView(titleView)
        header.addView(closeBtn)
        root.addView(header)

        // Cap ScrollView height cleanly so long reports scroll smoothly instead of getting clipped!
        val scroll = ScrollView(service).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(280)).apply {
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
            background = roundedBg(t.surfaceSoft, t.surfaceBorder, 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isVerticalScrollBarEnabled = true
        }
        val bodyView = TextView(service).apply {
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        scroll.addView(bodyView)
        root.addView(scroll)

        val actions = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copyBtn = TextView(service).apply {
            text = "复制报告"
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(t.btnNeutralFill, t.btnNeutralFill, 18)
            setOnClickListener {
                val cm = service.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("sol_task_report", currentReportText))
                runCatching {
                    android.widget.Toast.makeText(service, ai.sol.next.i18n.SolLabels.show("已复制任务报告"), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        val speakBtn = TextView(service).apply {
            text = "语音朗读"
            setTextColor(t.blueChipText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(t.blueSoft, t.blueSoft, 18)
            setOnClickListener {
                app.voiceSpeaker.speak(currentReportText, force = true)
            }
        }
        val spacer = View(service).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val openReportBtn = TextView(service).apply {
            text = "查看完整报告 ›"
            setTextColor(t.onBlue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(t.blue, t.blue, 18)
            setOnClickListener {
                dismissFloatingReport()
                ai.sol.next.bg.SolBgTaskService.clearTaskReportNotice(service)
                val i = Intent(service, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_TASKS)
                }
                runCatching { service.startActivity(i) }
            }
        }
        actions.addView(copyBtn)
        actions.addView(speakBtn, marginStartLp(dp(8)))
        actions.addView(spacer)
        actions.addView(openReportBtn)
        root.addView(actions)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(72)
        }

        val added = runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w("SolCapsuleOverlay", "Failed to attach report overlay window", it) }
            .isSuccess
        if (!added) return false
        reportRoot = root
        reportBadgeView = badge
        reportTitleView = titleView
        reportCloseBtn = closeBtn
        reportScroll = scroll
        reportBodyView = bodyView
        reportCopyBtn = copyBtn
        reportSpeakBtn = speakBtn
        reportOpenBtn = openReportBtn
        reportParams = params
        return true
    }

    private fun showFloatingReport(title: String, report: String, verified: Boolean) {
        if (!isModelOrAccountReady()) return
        val clean = report
            .replace("\r\n", "\n")
            .replace(Regex("""^#{1,3}\s*(.+)$""", RegexOption.MULTILINE), "【$1】")
            .replace(Regex("""^\s*[-*]\s+""", RegexOption.MULTILINE), "• ")
            .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
            .replace(Regex("""`([^`]+)`"""), "$1")
            .trim()
        if (clean.isEmpty()) return
        applyOverlayTheme(force = false)
        currentReportText = clean
        currentReportVerified = verified
        reportVisible = true
        applyReportBadgeStyle(verified, currentPalette())
        reportTitleView?.text = title.ifBlank { if (verified) "任务已完成" else "阶段性结果" }
        reportBodyView?.text = clean.take(2400)
        reportScroll?.scrollTo(0, 0)
        if (!hiddenForCapture && !app.session.appInForeground.value) {
            reportRoot?.visibility = View.VISIBLE
        }
    }

    private fun dismissFloatingReport() {
        reportVisible = false
        reportRoot?.visibility = View.GONE
    }

    private fun syncCardFocusability(focusable: Boolean) {
        val root = cardRoot ?: return
        val params = cardParams ?: return
        val prevFocusable = lastCardFocusable
        if (prevFocusable == focusable && cardInput?.hasFocus() != true) {
            return
        }
        lastCardFocusable = focusable
        if(focusable) {
            if(cardImeRestoreY==null) cardImeRestoreY=params.y
            params.y=safeDisplayBounds().top+dp(6)
        } else {
            cardImeRestoreY?.let { old ->
                val b=safeDisplayBounds()
                params.y=old.coerceIn(b.top+dp(6),(b.height-b.bottom-dp(180)).coerceAtLeast(b.top+dp(6)))
            }
            cardImeRestoreY=null
        }
        cardBody?.requestLayout()
        if (!focusable) {
            cardInput?.let { inp ->
                val hadFocus = inp.hasFocus()
                if (hadFocus) inp.clearFocus()
                if (prevFocusable == true || hadFocus) {
                    runCatching {
                        val imm = service.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        imm?.hideSoftInputFromWindow(inp.windowToken, 0)
                    }
                }
            }
        }
        val wantFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        if (params.flags != wantFlags) {
            params.flags = wantFlags
            if (root.isAttachedToWindow) {
                runCatching { wm.updateViewLayout(root, params) }
            }
        }
    }

    /**
     * Collapses the floating card, hides the soft IME cleanly, and waits 240ms so the underlying
     * 3rd-party app's viewport & input focus fully settle before Step 1 screenshot/touch executes!
     * Eliminates 100% of closing-keyboard screenshot obstruction and accidental key-tap races.
     */
    private fun dispatchTakeoverAfterCleanCollapse(prompt: String) {
        collapseCard()
        scope.launch {
            delay(240L)
            if (app.session.liveTurn.value?.active == true && !app.screenTakeover.takeoverState.value.active) {
                app.session.steerCurrent(prompt, laneAlias = SolMeshClient.DEFAULT_MODEL)
            } else {
                app.session.submitIntent(prompt, laneAlias = SolMeshClient.DEFAULT_MODEL)
            }
        }
    }

    private fun scopeOwner()=app.vscreenPool.teamMemory.scopeId(app.conversations.activeThread().id)

    private fun ownedQuestions():List<ai.sol.next.interaction.TaskInteractionPrompt> {
        val thread=app.conversations.activeThread().id
        val turn=app.session.liveTurn.value?.takeIf { it.threadId==thread }?.id
        val slots=app.vscreenPool.snapshot.value.slots.filter { app.vscreenPool.controlKey(it.id)!=null }.map { "slot_"+it.id }.toSet()
        return ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts.value.filter { it.turnId==turn || it.turnId in slots }
    }

    private fun controlButton(label:String,selected:Boolean=false,action:()->Unit):TextView = TextView(service).apply {
        val t=currentPalette()
        text=ai.sol.next.i18n.SolLabels.show(label);contentDescription=label;gravity=Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP,11.5f)
        setTextColor(if(selected)t.onBlue else t.ink)
        background=roundedBg(if(selected)t.blue else t.btnNeutralFill,t.cardBorder,10)
        setPadding(dp(8),dp(9),dp(8),dp(9));minHeight=dp(42)
        layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0,dp(3),dp(5),dp(3)) }
        setOnClickListener { action() }
    }

    private fun stopOwnedTaskFromCapsule() {
        val id=selectedControlSlot;val key=selectedControlKey
        if(id!=null && key!=null) {
            if(!app.vscreenPool.controlStop(id,key)) showPetCompanionToast("该屏任务已变化，请重新选择")
            return
        }
        val live=app.session.liveTurn.value
        if(live?.active==true && live.threadId==app.conversations.activeThread().id) app.session.stopCurrent()
        else showPetCompanionToast("请先选择要结束的本会话任务")
    }

    private fun syncControlCenter() {
        val host=controlRows ?: return
        val owner=scopeOwner()
        if(owner!=controlOwner) {
            releaseSlotPreview()
            controlOwner=owner;selectedControlSlot=null;selectedControlKey=null;selectedQuestion=null
            inputDrafts.reset();cardInput?.setText("");controlSignature="";lastAskPromptIdRendered=null
            if (droppedTarget?.owner != owner) { dropEpoch++; droppedTarget=null; droppedSnapshot=null; dropLoading=false }
        }
        val rows=app.vscreenPool.snapshot.value.slots.mapNotNull { slot ->
            app.vscreenPool.controlKey(slot.id)?.let { slot to it }
        }
        if(rows.none { it.first.id==selectedControlSlot && it.second==selectedControlKey }) {
            releaseSlotPreview()
            selectedControlSlot=null;selectedControlKey=null
        }
        val live=app.session.liveTurn.value?.takeIf { it.threadId==app.conversations.activeThread().id }
        val signature=ownedQuestions().joinToString { it.id }+"/"+app.session.paused.value+"/"+app.session.humanTakeover.value+"/"+app.settings.appLanguage.value+"/"+owner+"/"+isNightMode()+"/"+selectedControlSlot+"/"+rows.joinToString { "${it.first.id}:${it.second}:${it.first.status}:${it.first.humanTakeover}" }+"/"+live?.id+"/"+live?.active+"/"+(live?.let { app.session.canReduceBatch(it.id) } ?: false)
        if(signature==controlSignature) return
        controlSignature=signature;host.removeAllViews()
        val selectedScreen=rows.firstOrNull { it.first.id==selectedControlSlot && it.second==selectedControlKey }
        val questions=ownedQuestions()
        val global=LinearLayout(service).apply { orientation=LinearLayout.HORIZONTAL }
        if(rows.isNotEmpty())global.addView(controlButton(dropText("会话","Chat","Чат"),selectedControlSlot==null) {
            if(scopeOwner()!=owner) return@controlButton
            selectedControlSlot=null;selectedControlKey=null;controlSignature="";render(currentUiBundle())
            cardBody?.scrollTo(0,0)
        })
        rows.forEach { (slot,key) ->
            val badge=when {
                questions.any { it.turnId=="slot_"+slot.id } -> "?"
                slot.humanTakeover -> "Ⅱ"
                slot.status=="done" -> "✓"
                slot.status in setOf("error","incomplete") -> "!"
                else -> ""
            }
            val button=controlButton("#${slot.index} $badge",selectedControlSlot==slot.id) {
                if(scopeOwner()!=owner || app.vscreenPool.controlKey(slot.id)!=key)return@controlButton
                releaseSlotPreview();cardVirtualImg?.setImageDrawable(null)
                selectedControlSlot=slot.id;selectedControlKey=key;selectedQuestion=null
                controlSignature="";render(currentUiBundle());cardBody?.scrollTo(0,0)
            }
            button.minWidth=dp(45)
            button.contentDescription=slot.title+" · "+dropText("发给此屏","Send to screen","На этот экран")
            global.addView(button)
        }
        val actions=LinearLayout(service).apply { orientation=LinearLayout.HORIZONTAL }
        if(questions.isNotEmpty() && selectedScreen!=null) {
            val target=questions.firstOrNull { it.turnId=="slot_"+selectedScreen.first.id } ?: questions.first()
            actions.addView(controlButton(dropText("待答","Reply","Ответы")+" · "+questions.size,true) {
                if(scopeOwner()!=owner || ownedQuestions().none { it.id==target.id })return@controlButton
                selectedControlSlot=null;selectedControlKey=null;selectedQuestion=target.id
                controlSignature="";lastAskPromptIdRendered=null;render(currentUiBundle());cardBody?.scrollTo(0,0)
            })
        }
        if(live?.active==true && !live.conversational && selectedScreen==null) {
            val paused=app.session.paused.value
            val manual=app.session.humanTakeover.value
            val label=when {
                manual->dropText("交还 Sol","Return to Sol","Вернуть Sol")
                paused->dropText("继续","Resume","Продолжить")
                else->dropText("暂停","Pause","Пауза")
            }
            actions.addView(controlButton(label) {
                val now=app.session.liveTurn.value
                if(scopeOwner()!=owner || now?.id!=live.id || now.active!=true ||
                    paused!=app.session.paused.value || manual!=app.session.humanTakeover.value)return@controlButton
                when {
                    manual->app.session.handBackFromHumanTakeover()
                    paused->app.session.resumeExecution()
                    else->app.session.pauseExecution()
                }
            })
        }
        if(selectedScreen==null && live!=null && app.session.canReduceBatch(live.id)) actions.addView(controlButton(dropText("余项改单屏","One screen","Один экран")) {
            if(scopeOwner()==owner && app.session.reduceBatch(live.id)) showPetCompanionToast(dropText("后续独立项改用单屏，已完成结果保留","Remaining items will use one screen; completed results are kept","Оставшиеся задачи используют один экран; результаты сохранены"))
        })
        if(selectedScreen==null && live?.active!=true) actions.addView(controlButton(dropText("只补做缺项","Retry missing items","Повторить")) {
            val thread=app.conversations.activeThread().id
            scope.launch {
                val pending=try {withContext(Dispatchers.IO){app.vscreenPool.teamMemory.pending(thread)}}
                    catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                    catch(_:Exception){showPetCompanionToast(dropText("暂时无法读取未完成项，请稍后重试","Cannot read pending items yet. Try again later.","Не удалось прочитать незавершённые задачи. Повторите позже."));return@launch}
                if(scopeOwner()!=owner || thread!=app.conversations.activeThread().id)return@launch
                if(app.session.liveTurn.value?.active==true || app.vscreenPool.snapshot.value.slots.any{app.vscreenPool.controlKey(it.id)!=null && it.status in setOf("running","human_takeover","waiting_input")}) {
                    showPetCompanionToast(dropText("请先处理当前运行或暂停的任务","Finish or handle the current active task first","Сначала обработайте текущую задачу"))
                } else if(pending.isEmpty() || !app.bgHelper.connected.value || !app.settings.backgroundVirtualDisplay.value) {
                    showPetCompanionToast(dropText("没有可安全补做的项目，或虚拟屏尚未连接","No safely retryable items, or virtual screens are disconnected","Нет безопасных повторов или виртуальные экраны не подключены"))
                } else {app.session.submitIntent("只重试未完成项",speakReply=false);collapseCard()}
            }
        })
        actions.addView(controlButton(dropText("查看结果","Results","Результат")) {
            if(scopeOwner()!=owner)return@controlButton
            val selected=app.vscreenPool.snapshot.value.slots.firstOrNull { it.id==selectedControlSlot && app.vscreenPool.controlKey(it.id)==selectedControlKey }
            val current=app.session.liveTurn.value?.takeIf {it.threadId==app.conversations.activeThread().id}
            if(selected?.id!=selectedScreen?.first?.id || selectedControlKey!=selectedScreen?.second ||
                (selected==null && live?.id!=current?.id))return@controlButton
            val report=selected?.resultSummary ?: current?.streamedReply.orEmpty()
            if(report.isNotBlank()) {collapseCard();showFloatingReport(selected?.title ?: current?.intentText.orEmpty(),report,
                if(selected!=null)selected.status=="done" else current?.verifiedResult==true && current?.active==false)}
            else {
                collapseCard()
                runCatching{service.startActivity(Intent(service,SolCanvasActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(SolCanvasActivity.EXTRA_OPEN_TAB,SolCanvasActivity.TAB_TASKS))}
            }
        })
        fun addControlRail(row:LinearLayout) {
            host.addView(HorizontalScrollView(service).apply {
                isHorizontalScrollBarEnabled=true
                addView(row)
            }, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        if(global.childCount>0) addControlRail(global)
        selectedScreen?.let { (slot,key) ->
            if(slot.status in setOf("running","waiting_input","waiting_user") || slot.humanTakeover) {
            val buttons=actions
            buttons.addView(controlButton(if(slot.humanTakeover) dropText("交还 Sol","Resume","Вернуть Sol") else dropText("暂停此屏","Pause","Пауза")) {
                if(scopeOwner()==owner && !app.vscreenPool.controlTakeover(slot.id,key,!slot.humanTakeover)) showPetCompanionToast("该屏任务已变化，请重新选择")
            })
            if(!slot.humanTakeover) buttons.addView(controlButton(dropText("接管此屏","Take over","Управлять")) {
                if(scopeOwner()==owner && app.vscreenPool.controlTakeover(slot.id,key,true)) {
                    previewTarget()?.takeIf { it.owner==owner && it.slot==slot.id && it.key==key }?.let { openPreview(it) }
                }
            })
            }
        }
        addControlRail(actions)
        cardStopBtn?.contentDescription=dropText("停止","Stop","Стоп")+" · "+(selectedScreen?.first?.title ?: dropText("会话","Chat","Чат"))
    }

    private fun clearUsage() {
        if(usageTarget==null && usageJob==null)return
        usageTarget=null
        usageJob?.cancel()
        usageJob=null
        usageExpanded=false
        cardUsage?.apply {visibility=View.GONE;text="";contentDescription=null}
    }

    private fun usageStillVisible(target:UsageTarget):Boolean {
        if(detached || !expanded || selectedControlSlot!=null || selectedControlKey!=null ||
            app.session.appInForeground.value || app.screenTakeover.takeoverState.value.active ||
            renderedTurnId!=target.turnId || usageOwner?.first!=target.turnId ||
            usageOwner?.second!=app.auth.account.value?.uid.orEmpty())return false
        val live=app.session.liveTurn.value ?: return false
        val thread=app.conversations.activeThreadId.value
        if(live.id!=target.turnId || live.threadId!=thread || target.owner!=controlOwner ||
            app.vscreenPool.teamMemory.scopeId(thread)!=target.owner)return false
        val question=selectedQuestion
        if(question!=null && ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts.value.none {
                it.id==question && it.turnId==target.turnId
            })return false
        return live.active || app.conversations.threads.value.firstOrNull {it.id==thread}?.turns?.lastOrNull()?.id==live.id
    }

    private fun bindUsage() {
        val id=renderedTurnId
        if(id.isNullOrBlank() || selectedControlSlot!=null || selectedControlKey!=null) {
            clearUsage();return
        }
        val language=ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value).code
        val target=UsageTarget(controlOwner,id,language)
        if(!usageStillVisible(target)){clearUsage();return}
        if(usageTarget==target && usageJob?.isActive==true)return
        clearUsage()
        usageTarget=target
        usageJob=scope.launch {
            LiveUsage.snapshots.map {it[id]}.distinctUntilChanged().collect { stats->
                // No full overlay render, preview capture or scroll on a measurement tick.
                if(usageTarget===target)showUsage(target,stats)
            }
        }
    }

    private fun showUsage(target:UsageTarget,stats:LiveStats?) {
        val view=cardUsage ?: return
        if(usageTarget!==target)return
        if(!usageStillVisible(target) || stats==null || stats.requests<=0 && stats.savedTokens==null) {
            view.visibility=View.GONE
            view.text=""
            view.contentDescription=null
            return
        }
        val words=TurnUsageText(target.language)
        val label=buildString {
            append(if(usageExpanded)"⌃  " else "⌄  ")
            appendLine(words.primary(stats))
            append(words.secondary(stats))
            if(usageExpanded) {
                appendLine()
                for((field,value) in words.details(stats))appendLine("$field  ·  $value")
                append(words.explanation(stats))
            }
        }
        if(view.text.toString()!=label) {
            view.maxLines=if(usageExpanded)Int.MAX_VALUE else 2
            view.text=label
            view.contentDescription=label+" · "+if(usageExpanded)words.collapse else words.expand
        }
        view.visibility=View.VISIBLE
    }

    private fun syncInlineAskBox() {
        val questions=ownedQuestions()
        val prompt=if(selectedControlSlot==null) questions.firstOrNull { it.id==selectedQuestion } ?: questions.firstOrNull() else null
        selectedQuestion=prompt?.id
        bindUsage()
        val target=draftTarget()
        val input=cardInput
        if(input!=null && inputDrafts.current!=target && droppedTarget==null) {
            val restored=inputDrafts.select(target,input.text?.toString().orEmpty())
            input.setText(restored);input.setSelection(restored.length)
        }
        val selected=app.vscreenPool.snapshot.value.slots.firstOrNull {it.id==selectedControlSlot}
        val destination=when {
            selected!=null -> "#${selected.index}"
            prompt!=null -> dropText("答复","Reply","Ответ")
            else -> dropText("会话","Chat","Чат")
        }
        cardTitle?.text="Sol Next · $destination"
        cardSendBtn?.text=if(selected!=null) "→ $destination" else if(prompt!=null)destination else dropText("发送","Send","Отпр.")
        if(!takeoverCurrentScreenMode && !liveScreenSharing) input?.hint=when {
            prompt!=null -> dropText("回复","Reply to","Ответ")+" · "+prompt.taskTitle.take(24)
            selected!=null -> dropText("补充给","Guide","Уточнить")+" $destination"
            else -> dropText("问 Sol 或补充要求","Ask or add details","Спросить Sol")
        }
        val box = cardAskBox ?: return
        val qView = cardAskQuestion ?: return
        val btnRow = cardAskButtonsRow ?: return
        if (prompt == null) {
            lastAskPromptIdRendered = null
            box.visibility = View.GONE
            return
        }
        val t = currentPalette()
        box.background = roundedBg(t.blueSoft, t.blueChipStroke, 16)
        qView.setTextColor(t.ink)
        box.visibility = View.VISIBLE
        val promptSignature=questions.joinToString { it.id }+"/"+prompt.id+"/"+isNightMode()
        if (lastAskPromptIdRendered == promptSignature) return
        lastAskPromptIdRendered = promptSignature
        questionTabs?.removeAllViews()
        if(questions.size>1) questions.forEachIndexed { index,item ->
            questionTabs?.addView(controlButton("${index+1} · ${item.taskTitle.take(12)}",item.id==prompt.id) {
                if(ownedQuestions().none { it.id==item.id })return@controlButton
                selectedQuestion=item.id
                selectedControlSlot=null;selectedControlKey=null;controlSignature=""
                syncControlCenter()
                cardInput?.hint="回复${item.taskTitle}"
                lastAskPromptIdRendered=null
                syncInlineAskBox()
            })
        }
        qView.text = "${prompt.taskTitle} · ${questions.indexOf(prompt)+1}/${questions.size}\n" + (if (prompt.needManualAction) "🤝 请配合操作后继续：" else "💬 ") + prompt.question
        (qView.parent as? ScrollView)?.scrollTo(0,0)
        btnRow.removeAllViews()
        val opts = prompt.options.take(4)
        opts.forEachIndexed { idx, opt ->
            val pill = TextView(service).apply {
                text = ai.sol.next.i18n.SolLabels.show(opt)
                gravity = Gravity.CENTER
                if(prompt.immediateChoice) minHeight=dp(48)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (idx == 0) t.onBlue else t.blueChipText)
                background = if (idx == 0) roundedBg(t.blue, t.blue, 14) else roundedBg(t.cardFill, t.blueChipStroke, 14)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    if(ownedQuestions().none { it.id==prompt.id }) return@setOnClickListener
                    if (ai.sol.next.interaction.SolTaskInteractionHub.isStopOption(opt)) {
                        ai.sol.next.interaction.SolTaskInteractionHub.cancelPrompt(
                            promptId = prompt.id,
                            reason = "capsule_stop",
                            text = opt,
                        )
                    } else {
                        ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                            text = opt,
                            promptId = prompt.id,
                            source = "capsule_option",
                        )
                    }
                    lastAskPromptIdRendered=null
                    syncInlineAskBox()
                }
            }
            btnRow.addView(pill)
        }
    }

    private fun rebuildTakeoverPresetsRow() {
        val row = cardTakeoverPresetsRow ?: return
        val t = currentPalette()
        val show = takeoverCurrentScreenMode && !app.screenTakeover.takeoverState.value.active
        row.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val fg = SolOsAccessibilityService.foregroundPkg.value.lowercase()
        val isGame = fg.contains("tmgp") || fg.contains("game") || fg.contains("mihoyo") || fg.contains("unity") || fg.contains("cocos")
        val isShop = fg.contains("taobao") || fg.contains("jingdong") || fg.contains("pinduoduo") || fg.contains("meituan") || fg.contains("idlefish")
        val isVideo = fg.contains("aweme") || fg.contains("gifmaker") || fg.contains("xhs") || fg.contains("bili")
        val presets = when {
            isGame -> listOf(
                "🎮 智能代玩" to "接管当前屏幕：智能观察并帮我玩当前游戏关卡",
                "⚡ 过这一关" to "接管当前屏幕：分析画面并帮我完成当前游戏目标",
                "📋 战局分析" to "分析当前游戏画面局势并给出最优操作建议",
            )
            isShop -> listOf(
                "🛒 核查详情" to "接管当前屏幕：查看当前商品详情参数、售后评价与到手价",
                "💬 问问客服" to "接管当前屏幕：打开客服询问发货时效、保修与开票政策",
                "📋 提炼比价" to "提取当前页面所有商品价格、规格与优惠信息并对比",
            )
            isVideo -> listOf(
                "✨ 互动点赞" to "接管当前屏幕：帮我点赞并收藏当前内容",
                "📝 总结内容" to "分析并总结当前视频或图文页面的核心要点",
                "⚡ 自动操作" to "接管当前屏幕：帮我处理当前页面的主要操作",
            )
            else -> listOf(
                "⚡ 完成当前页" to "接管当前屏幕：帮我理解并完成当前页面的核心操作",
                "📋 提取要点" to "提取当前屏幕全部关键信息并整理成清晰清单",
                "🌐 翻译全页" to "将当前屏幕内容精准翻译并归纳重点",
            )
        }
        row.removeAllViews()
        presets.forEachIndexed { idx, (label, prompt) ->
            val chip = TextView(service).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(t.blueChipText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = roundedBg(t.blueSoft, t.blueChipStroke, 14)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    takeoverCurrentScreenMode = false
                    refreshTakeoverChipUi()
                    dispatchTakeoverAfterCleanCollapse(prompt)
                }
            }
            row.addView(chip)
        }
    }

    private fun expandCard() {
        applyOverlayTheme(force = false)
        gestureDimmed=false
        expanded = true
        render(currentUiBundle())
        cardRoot?.let { card ->
            card.alpha = 0f
            card.scaleX = 0.94f
            card.scaleY = 0.94f
            card.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(170L)
                .setInterpolator(DecelerateInterpolator(2.0f))
                .start()
        }
    }

    private fun collapseCard() {
        expanded = false
        releaseSlotPreview()
        syncCardFocusability(focusable = false)
        render(currentUiBundle())
        scheduleIdleOrbDim(forceBrighten = true)
    }

    private fun stopLiveScreenSharingAndClearStaged() {
        val sid = liveShareSessionId
        liveShareSessionId = 0L
        liveScreenSharing = false
        screenShareJob?.cancel()
        screenShareJob = null
        app.screenTakeover.endOverlayShareSession(sid.takeIf { it != 0L })
        app.screenTakeover.clearStagedOverlayFrame()
        app.session.setPendingSnapshot(null)
    }

    /** 1-tap close floating window: disables floating pet preference, collapses card, releases IME focus, clears staged share frames, and hides orb. */
    private fun closeFloatingWindow() {
        clearUsage()
        val hasActiveTask = app.session.liveTurn.value?.active == true ||
            app.session.virtualDisplayActive.value ||
            app.screenTakeover.takeoverState.value.active ||
            ownedQuestions().isNotEmpty()
        app.starPet.setFloatingPetEnabled(false)
        expanded = false
        syncCardFocusability(focusable = false)
        val wasSharing = liveScreenSharing
        stopLiveScreenSharingAndClearStaged()
        if (wasSharing) {
            refreshScreenShareChipUi()
        }
        cardRoot?.visibility = View.GONE
        if (!hasActiveTask) {
            orbRoot?.visibility = View.GONE
        }
        render(currentUiBundle())
        val hint = if (hasActiveTask) {
            "已关闭悬浮灵宠，当前任务结束后自动隐藏浮窗"
        } else {
            "已关闭悬浮窗，可在灵宠中控随时重新开启"
        }
        runCatching {
            android.widget.Toast.makeText(service, hint, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleLiveScreenShare() {
        val nextSharing = !liveScreenSharing
        if (nextSharing) {
            val sid = app.screenTakeover.beginOverlayShareSession()
            liveShareSessionId = sid
            liveScreenSharing = true
            refreshScreenShareChipUi()
            showPetCompanionToast("✓ 已开启共享当前屏幕 · 随时语音或文字提问/裁切画面")
            screenShareJob?.cancel()
            screenShareJob = scope.launch {
                // Grab an immediate frame cleanly so the AI sees the live screen right away!
                captureAndStageLiveShareFrame(sid)
                while (liveScreenSharing && liveShareSessionId == sid) {
                    kotlinx.coroutines.delay(2_600L)
                    if (!liveScreenSharing || liveShareSessionId != sid) break
                    // Refresh live frames while the overlay is attached and user is not actively typing in the card.
                    val typingInCard = expanded && (cardInput?.hasFocus() == true)
                    if (cardRoot != null && !hiddenForCapture && !app.session.appInForeground.value && !typingInCard) {
                        captureAndStageLiveShareFrame(sid)
                    }
                }
            }
        } else {
            stopLiveScreenSharingAndClearStaged()
            refreshScreenShareChipUi()
            showPetCompanionToast("已停止共享当前屏幕")
        }
    }

    private fun toggleCurrentScreenTakeoverMode() {
        // If AI is already taking over Display 0 right now, tapping returns control immediately!
        if (app.screenTakeover.takeoverState.value.active) {
            app.screenTakeover.requestImmediateHandback()
            takeoverCurrentScreenMode = false
            refreshTakeoverChipUi()
            showPetCompanionToast("✓ 已立即接回当前屏幕控制权")
            return
        }
        val existingDraft = cardInput?.text?.toString().orEmpty().trim()
        if (existingDraft.isNotBlank()) {
            cardInput?.setText("")
            takeoverCurrentScreenMode = false
            refreshTakeoverChipUi()
            val prompt = if (existingDraft.startsWith("接管")) existingDraft else "接管当前屏幕：$existingDraft"
            dispatchTakeoverAfterCleanCollapse(prompt)
            return
        }
        takeoverCurrentScreenMode = !takeoverCurrentScreenMode
        refreshTakeoverChipUi()
        if (takeoverCurrentScreenMode) {
            showPetCompanionToast("✓ 已开启接管当前屏 · 可点快捷按钮或直接输入指令，完成后自动归还")
            cardInput?.let { inp ->
                inp.requestFocus()
                inp.postDelayed({
                    runCatching {
                        val imm = service.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        imm?.showSoftInput(inp, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    }
                }, 80L)
            }
        } else {
            showPetCompanionToast("已退出接管当前屏幕模式")
        }
    }

    private fun refreshContextSocialChips() {
        val fg = SolOsAccessibilityService.foregroundPkg.value
        val inXhs = fg == "com.xingin.xhs"
        val inDouyin = fg == "com.ss.android.ugc.aweme" || fg == "com.ss.android.ugc.aweme.lite"
        cardSocialImgChip?.text = when {
            inXhs -> "生图发小红书"
            inDouyin -> "生图发抖音"
            else -> "生图发小红书"
        }
        cardSocialVidChip?.text = when {
            inXhs -> "视频发小红书"
            inDouyin -> "视频发抖音"
            else -> "视频发抖音"
        }
        refreshTakeoverChipUi()
        refreshScreenShareChipUi()
    }

    private fun refreshTakeoverChipUi() {
        val btn = cardTakeoverBtn ?: return
        val t = currentPalette()
        val runningTakeover = app.screenTakeover.takeoverState.value.active
        if (takeoverCurrentScreenMode || runningTakeover) {
            btn.text = if (runningTakeover) "● 归还控制权" else "● 接管中"
            btn.setTextColor(t.onBlue)
            btn.background = roundedBg(t.blue, t.blue, 16)
            cardInput?.hint = "接管当前屏 · 输入指令，处理完自动归还控制权"
        } else {
            btn.text = "接管当前屏"
            btn.setTextColor(t.blueChipText)
            btn.background = roundedBg(t.blueSoft, t.blueChipStroke, 16)
            if (!liveScreenSharing) {
                cardInput?.hint = "问 Sol，或输入要接管执行的指令…"
            }
        }
        rebuildTakeoverPresetsRow()
    }

    private fun refreshScreenShareChipUi() {
        val btn = cardScreenShareBtn ?: return
        if (liveScreenSharing) {
            btn.text = "● 共享中"
            btn.setTextColor(Color.WHITE)
            btn.background = roundedBg(0xFF10B981.toInt(), 0xFF059669.toInt(), 14)
            cardInput?.hint = "共享屏幕中 · 直接说/输入问题或「截下中间的人」"
        } else {
            btn.text = "共享屏幕"
            btn.setTextColor(0xFF047857.toInt())
            btn.background = roundedBg(0x1A10B981, 0x5510B981, 14)
            if (!takeoverCurrentScreenMode) {
                cardInput?.hint = "输入指令，或长按悬浮球说话"
            }
        }
    }

    private suspend fun captureAndStageLiveShareFrame(sessionId: Long = liveShareSessionId) {
        if (!liveScreenSharing || sessionId == 0L || liveShareSessionId != sessionId) return
        val snap = runCatching { service.captureScreenSnapshot() }.getOrNull() ?: return
        if (!liveScreenSharing || liveShareSessionId != sessionId) return
        app.session.setPendingSnapshot(snap)
        val b64 = snap.imageBase64
        if (b64.isNotBlank()) {
            runCatching {
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                if (liveScreenSharing && liveShareSessionId == sessionId) {
                    app.screenTakeover.stageOverlayFrame(bytes, sessionId)
                }
            }
        }
    }

    private var circleCapture:Job?=null
    private fun circleFromCard(raw:String) {
        if(circleCapture?.isActive==true || detached)return
        if(draftTarget().question!=null || droppedTarget!=null){
            showPetCompanionToast(dropText("请先切回主任务或清除拖入内容","Return to the main task or clear dropped content","Вернитесь к основной задаче"));return
        }
        val owner=ai.sol.next.canvas.CircleFlow.owner(app)
        val slot=selectedControlSlot
        val key=selectedControlKey
        val previous=app.session.pendingSnapshot.value
        val sourcePackage=SolOsAccessibilityService.foregroundPkg.value
        val explicitVirtual=raw.contains("虚拟屏")||raw.contains("virtual screen",true)||raw.contains("виртуальн",true)
        collapseCard()
        circleCapture=scope.launch {
            val image=try {
                when {
                    slot!=null || explicitVirtual -> ai.sol.next.canvas.CircleFlow.activeScreen(app,slot,key)
                    previous!=null -> ai.sol.next.canvas.CircleFlow.decode(previous.imageBase64.orEmpty())
                    else -> service.captureRawBitmap()?.takeIf { SolOsAccessibilityService.foregroundPkg.value==sourcePackage }
                }
            } catch(cancel:kotlinx.coroutines.CancellationException) {throw cancel}
            catch(_:Exception){null}
            if(detached || owner!=ai.sol.next.canvas.CircleFlow.owner(app))return@launch
            if(image==null || !ai.sol.next.canvas.CircleFlow.publish(app,owner,image,raw)){
                ai.sol.next.canvas.circleError(app)
                expandCard()
                return@launch
            }
            if(previous!=null && slot==null && !explicitVirtual && previous===app.session.pendingSnapshot.value)
                app.session.setPendingSnapshot(null)
            if(!ai.sol.next.canvas.CircleFlow.show(app)) {
                showPetCompanionToast(dropText("请打开 Sol Next 核对选区","Open Sol Next to check the selection","Откройте Sol Next для проверки"))
            }
        }
    }

    private fun captureAndExpandCard() {
        scope.launch {
            val snap = service.captureScreenSnapshot()
            if (snap != null) {
                app.session.setPendingSnapshot(snap)
            }
            expandCard()
        }
    }

    private fun sizePreview(image:ImageView?,width:Int,height:Int,maxEdge:Int=64,minEdge:Int=28) {
        if(image==null || width<=0 || height<=0) return
        val lp=image.layoutParams ?: return
        val (w,h)=SlotPreviewPolicy.fit(width,height,dp(maxEdge),dp(minEdge))
        if(lp.width!=w || lp.height!=h) {
            lp.width=w
            lp.height=h
            image.layoutParams=lp
            if(image===orbMiniThumb) orbRoot?.post { clampOrbX() }
        }
    }

    private fun showPreviewFrame(image:ImageView?,frame:android.graphics.Bitmap,maxEdge:Int=64,minEdge:Int=28) {
        if(image==null || frame.isRecycled) return
        sizePreview(image,frame.width,frame.height,maxEdge,minEdge)
        image.setImageBitmap(frame)
    }

    private fun releaseSlotPreview() {
        previewRequestGeneration++
        ownedSlotTarget=null
        val old=ownedSlotPreview ?: return
        ownedSlotPreview=null
        if((cardVirtualImg?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap===old)cardVirtualImg?.setImageDrawable(null)
        mainHandler.postDelayed({if(!old.isRecycled)old.recycle()},100)
    }

    private data class PreviewTarget(
        val owner:String, val slot:String?, val key:String?, val displayId:Int?, val turn:String?,
        val previewEpoch:Long=0L
    )

    private fun previewTarget():PreviewTarget? {
        if(detached || !expanded || hiddenForCapture || app.session.appInForeground.value ||
            cardVirtualRow?.isShown!=true || !app.session.capsuleEnabled.value) return null
        val owner=scopeOwner()
        if(owner!=controlOwner) return null
        val id=selectedControlSlot
        val key=selectedControlKey
        if(id!=null) {
            val slot=app.vscreenPool.snapshot.value.slots.firstOrNull { it.id==id } ?: return null
            if(key==null || app.vscreenPool.controlKey(id)!=key) return null
            return PreviewTarget(owner,id,key,slot.displayId,null,slot.previewEpoch)
        }
        if(key!=null || !app.session.virtualDisplayActive.value) return null
        val live=app.session.liveTurn.value
        if(live!=null && live.threadId!=app.conversations.activeThread().id) return null
        return PreviewTarget(owner,null,null,app.dualDriver.activeVirtualDisplay()?.displayId,live?.id)
    }

    private fun openPreview(target:PreviewTarget) {
        if(target!=previewTarget() || !isModelOrAccountReady()) return
        val intent=Intent(service,SolCanvasActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE,SolCanvasActivity.INTERNAL_PROCESS_NONCE)
        val id=target.slot
        val previousWall=app.vscreenPool.snapshot.value
        fun restoreWall() {
            if(id==null || app.vscreenPool.snapshot.value.focusedSlotId!=id) return
            val previous=previousWall.focusedSlotId?.takeIf { target.owner==scopeOwner() && app.vscreenPool.controlKey(it)!=null }
            app.vscreenPool.focusSlot(previous)
            if(!previousWall.visible || target.owner!=scopeOwner()) app.vscreenPool.setWallVisible(false)
        }
        if(id==null) {
            intent.putExtra(SolCanvasActivity.EXTRA_OPEN_VIRTUAL_PHONE,true)
        } else {
            // focusSlot publishes the selected wall and wakes its preview without pausing its worker.
            app.vscreenPool.focusSlot(id)
            val wall=app.vscreenPool.snapshot.value
            if(!wall.visible || wall.focusedSlotId!=id || target!=previewTarget()) {
                restoreWall()
                return
            }
        }
        runCatching { service.startActivity(intent) }
            .onSuccess { collapseCard() }
            .onFailure {
                restoreWall()
                showPetCompanionToast(dropText("无法打开画面","Cannot open preview","Не удалось открыть экран"))
            }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindPreviewTouch(view:View,allowSwipe:Boolean=false) {
        val slop=ViewConfiguration.get(service).scaledTouchSlop
        var down:PreviewTarget?=null
        var x=0f
        var y=0f
        var moved=false
        var tapped:PreviewTarget?=null
        view.setOnClickListener { (tapped ?: previewTarget())?.let(::openPreview) }
        view.setOnTouchListener { v,event ->
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down=previewTarget()
                    x=event.rawX
                    y=event.rawY
                    moved=false
                    if(allowSwipe) v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    moved=moved || maxOf(abs(event.rawX-x),abs(event.rawY-y))>slop
                }
                MotionEvent.ACTION_UP -> {
                    val target=down
                    down=null
                    if(allowSwipe) v.parent?.requestDisallowInterceptTouchEvent(false)
                    if(target!=null && target==previewTarget()) {
                        val dx=event.rawX-x
                        val dy=event.rawY-y
                        when {
                            allowSwipe && abs(dx)>dp(32) && abs(dx)>abs(dy) -> selectPreviewScreen(if(dx<0)1 else -1)
                            allowSwipe && dy>dp(32) -> collapseCard()
                            !moved && maxOf(abs(dx),abs(dy))<=slop -> {
                                tapped=target
                                try { v.performClick() } finally { tapped=null }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_POINTER_DOWN -> {
                    down=null
                    if(allowSwipe) v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
    }

    private fun selectPreviewScreen(direction:Int) {
        val owner=scopeOwner()
        // A first flick on the collapsed orb can precede the card's initial render.
        if(owner!=controlOwner) syncControlCenter()
        if(owner!=controlOwner) return
        val choices=app.vscreenPool.snapshot.value.slots.mapNotNull{slot->app.vscreenPool.controlKey(slot.id)?.let{slot to it}}
        if(choices.isEmpty()){showPetCompanionToast("本会话暂无可查看的执行屏");return}
        val current=choices.indexOfFirst{it.first.id==selectedControlSlot && it.second==selectedControlKey}
        val index=if(current<0)if(direction<0)choices.lastIndex else 0 else (current+direction+choices.size)%choices.size
        val (slot,key)=choices[index]
        if(owner!=scopeOwner() || app.vscreenPool.controlKey(slot.id)!=key) return
        releaseSlotPreview();cardVirtualImg?.setImageDrawable(null)
        selectedControlSlot=slot.id;selectedControlKey=key;selectedQuestion=null
        controlSignature="";expandCard()
    }

    private fun startCapsuleDictation() {
        if(service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED ||
            !android.speech.SpeechRecognizer.isRecognitionAvailable(service)){triggerVoiceFromCapsule();return}
        val owner=scopeOwner();val slot=selectedControlSlot;val key=selectedControlKey;val question=selectedQuestion ?: ownedQuestions().firstOrNull()?.id
        capsuleSpeech?.destroy()
        val recognizer=android.speech.SpeechRecognizer.createSpeechRecognizer(service)
        capsuleSpeech=recognizer
        fun finish(){if(capsuleSpeech===recognizer)capsuleSpeech=null;recognizer.destroy()}
        recognizer.setRecognitionListener(object:android.speech.RecognitionListener {
            override fun onReadyForSpeech(params:android.os.Bundle?){expandCard();cardStatus?.text="正在听，识别后可核对文字"}
            override fun onBeginningOfSpeech(){};override fun onRmsChanged(rmsdB:Float){};override fun onBufferReceived(buffer:ByteArray?){}
            override fun onEndOfSpeech(){};override fun onPartialResults(partialResults:android.os.Bundle?){};override fun onEvent(eventType:Int,params:android.os.Bundle?){}
            override fun onError(error:Int){finish();if(!detached)showPetCompanionToast("语音未完成，可再次尝试或输入文字")}
            override fun onResults(results:android.os.Bundle?) {
                val text=results?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                finish()
                if(detached || scopeOwner()!=owner || selectedControlSlot!=slot || selectedControlKey!=key || (slot==null && selectedQuestion!=question) ||
                    slot!=null && app.vscreenPool.controlKey(slot)!=key)return
                if(text.isNotBlank()){expandCard();cardInput?.setText(text);cardInput?.setSelection(text.length);cardStatus?.text="已识别，请核对后发送给当前任务"}
            }
        })
        val intent=Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
            putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS,false)
            val language=app.settings.appLanguage.value.takeIf{it.isNotBlank() && it!="auto"} ?: java.util.Locale.getDefault().toLanguageTag()
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE,language)
        }
        try{recognizer.startListening(intent)}catch(_:Exception){finish();triggerVoiceFromCapsule()}
    }

    private fun triggerVoiceFromCapsule() {
        // Preserve the selected recipient. Keyboard dictation keeps recognized words editable before sending.
        if(selectedControlSlot!=null || ownedQuestions().isNotEmpty()) {
            expandCard()
            syncCardFocusability(true)
            cardInput?.let { input ->
                input.requestFocus()
                service.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(input,0)
                input.hint="可用键盘语音输入，核对后发送到选中的任务"
            }
            return
        }
        if (liveScreenSharing) {
            val sid = liveShareSessionId
            scope.launch {
                captureAndStageLiveShareFrame(sid)
                val intent = Intent(service, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
                    putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                }
                runCatching { service.startActivity(intent) }
            }
            return
        }
        val intent = Intent(service, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
            putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
        }
        runCatching { service.startActivity(intent) }
    }

    private fun formatVirtualDisplayCardStatus(topApp: String): String {
        val banner = app.dualDriver.activeVirtualDisplayStatusBanner()?.takeIf { it.isNotBlank() }
        if (banner != null) return "虚拟屏 · ${friendlyShortPkg(topApp)}\n$banner"
        val detail = when (app.dualDriver.activeVirtualDisplayStateFlow()?.value) {
            ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.SECURE_CONTENT ->
                "受安全保护（验证码/支付页），请移至主屏操作"
            ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY ->
                "当前应用已移出或虚拟屏为空"
            ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.FRAME_UNAVAILABLE ->
                "画面加载/切换中，等待下一帧…"
            else ->
                "虚拟屏待命 · 暂无实时画面"
        }
        return "虚拟屏 · ${friendlyShortPkg(topApp)}\n$detail"
    }

    private fun snapOrbToNearestEdge(root: View, params: WindowManager.LayoutParams) {
        val sb = safeDisplayBounds()
        val margin = dp(10)
        val center = params.x + root.width / 2
        val safeCenter = sb.left + (sb.width - sb.left - sb.right) / 2
        dockedRight = center >= safeCenter
        dockYFraction = (params.y.toFloat() / sb.height.coerceAtLeast(1)).coerceIn(0.10f, 0.82f)
        val minX = sb.left + margin
        val maxX = (sb.width - sb.right - root.width - margin).coerceAtLeast(minX)
        val targetX = if (dockedRight) maxX else minX
        val startX = params.x
        if (abs(targetX - startX) < 4) return
        edgeSnapAnimator?.cancel()
        edgeSnapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 210L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { anim ->
                if (orbRoot !== root || !root.isAttachedToWindow) return@addUpdateListener
                params.x = anim.animatedValue as Int
                runCatching { wm.updateViewLayout(root, params) }
            }
            start()
        }
    }

    private fun friendlyShortPkg(pkg: String): String {
        val clean = pkg.trim()
        if (clean.isBlank()) return "虚拟屏"
        return when {
            clean.contains("settings") -> "系统设置"
            clean.contains("jkchess") -> "金铲铲之战"
            clean.contains("tmgp.sgame") -> "王者荣耀"
            clean.contains("tmgp.pubgmhd") -> "和平精英"
            clean.contains("mihoyo") || clean.contains("yuanshen") -> "原神"
            clean.contains("tencent.mm") -> "微信"
            clean.contains("alipay") -> "支付宝"
            clean.contains("taobao") -> "淘宝"
            clean.contains("meituan") -> "美团"
            clean.contains("douyin") || clean.contains("aweme") -> "抖音"
            clean.contains("bilibili") -> "哔哩哔哩"
            clean.contains("xhs") || clean.contains("xingin") -> "小红书"
            else -> clean.substringAfterLast('.').take(12).ifBlank { "虚拟屏" }
        }
    }

    private companion object {
        const val DOUBLE_TAP_WINDOW_MS = 220L
        const val SINGLE_TAP_DELAY_MS = 240L

        val LIGHT_PALETTE = OverlayPalette(
            isDark = false,
            orbFill = 0xF9FCFBF6.toInt(),
            orbIdleStroke = 0xFFD6DCE8.toInt(),
            orbActiveStroke = 0xDA415FB7.toInt(),
            cardFill = 0xFFFCFBF7.toInt(),
            cardBorder = 0xFFD6DCE8.toInt(),
            reportBorder = 0xFFB9C6E9.toInt(),
            surfaceSoft = 0xFFF1F4FA.toInt(),
            surfaceBorder = 0xFFDBE1EC.toInt(),
            ink = 0xFF152440.toInt(),
            ink2 = 0xFF405271.toInt(),
            ink3 = 0xFF586985.toInt(),
            blue = 0xFF334FA8.toInt(),
            blueSoft = 0xFFE4EBFF.toInt(),
            blueChipStroke = 0xFFC2CEEE.toInt(),
            blueChipText = 0xFF203B80.toInt(),
            onBlue = Color.WHITE,
            red = 0xFFAF3445.toInt(),
            redSoft = 0xFFFCE7E8.toInt(),
            greenText = 0xFF16694F.toInt(),
            greenBg = 0xFFE2F5ED.toInt(),
            amberText = 0xFF805414.toInt(),
            amberBg = 0xFFFFF1D5.toInt(),
            inputFill = Color.WHITE,
            btnNeutralFill = 0xFFEDF1F9.toInt(),
        )

        val DARK_PALETTE = OverlayPalette(
            isDark = true,
            orbFill = 0xF815233D.toInt(),
            orbIdleStroke = 0xFF344461.toInt(),
            orbActiveStroke = 0xE1B0C7FF.toInt(),
            cardFill = 0xFF121E35.toInt(),
            cardBorder = 0xFF344461.toInt(),
            reportBorder = 0xFF405787.toInt(),
            surfaceSoft = 0xFF1B2A46.toInt(),
            surfaceBorder = 0xFF30405F.toInt(),
            ink = 0xFFF0F4FF.toInt(),
            ink2 = 0xFFC6D2E9.toInt(),
            ink3 = 0xFF9DAFCD.toInt(),
            blue = 0xFFAFC4FF.toInt(),
            blueSoft = 0xFF243B6F.toInt(),
            blueChipStroke = 0xFF3E5891.toInt(),
            blueChipText = 0xFFE5ECFF.toInt(),
            onBlue = 0xFF12274D.toInt(),
            red = 0xFFFFA8AC.toInt(),
            redSoft = 0xFF4D2534.toInt(),
            greenText = 0xFF8CDBBC.toInt(),
            greenBg = 0xFF173F39.toInt(),
            amberText = 0xFFF1CD86.toInt(),
            amberBg = 0xFF443620.toInt(),
            inputFill = 0xFF0D182D.toInt(),
            btnNeutralFill = 0xFF203150.toInt(),
        )
    }

    /** Ringed-planet Orbit mark with cached gradients (zero shader allocations in `onDraw`). */
    private class OrbitGlyphView(context: android.content.Context) : View(context) {
        private val sphere = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val oval = RectF()
        private var cachedW = -1
        private var cachedH = -1

        private fun ensureShaders(w: Float, h: Float) {
            val wi = w.toInt()
            val hi = h.toInt()
            if (wi == cachedW && hi == cachedH && ring.shader != null && sphere.shader != null) return
            cachedW = wi
            cachedH = hi
            val cx = w * 0.5f
            val cy = h * 0.52f
            val r = minOf(w, h) * 0.28f
            ring.strokeWidth = minOf(w, h) * 0.062f
            ring.shader = LinearGradient(
                cx - r * 1.75f,
                0f,
                cx + r * 1.75f,
                0f,
                RING_COLORS,
                null,
                Shader.TileMode.CLAMP,
            )
            sphere.shader = RadialGradient(
                cx - r * 0.3f,
                cy - r * 0.3f,
                r * 1.3f,
                SPHERE_COLORS,
                SPHERE_STOPS,
                Shader.TileMode.CLAMP,
            )
            oval.set(cx - r * 1.72f, cy - r * 0.58f, cx + r * 1.72f, cy + r * 0.58f)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            ensureShaders(w, h)
            val cx = w * 0.5f
            val cy = h * 0.52f
            val r = minOf(w, h) * 0.28f
            canvas.save()
            canvas.rotate(-22f, cx, cy)
            canvas.drawArc(oval, 185f, 170f, false, ring)
            canvas.restore()
            canvas.drawCircle(cx, cy, r, sphere)
            canvas.save()
            canvas.rotate(-22f, cx, cy)
            canvas.drawArc(oval, 352f, 196f, false, ring)
            canvas.restore()
        }

        private companion object {
            val RING_COLORS = intArrayOf(0xFF334FA8.toInt(), 0xFFA1B9F5.toInt(), 0xFFE0B975.toInt())
            val SPHERE_COLORS = intArrayOf(0xFFF6F7FF.toInt(), 0xFFB9C6E9.toInt(), 0xFF3758A9.toInt())
            val SPHERE_STOPS = floatArrayOf(0f, 0.5f, 1f)
        }
    }

    private fun roundedBg(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun marginStartLp(ms: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = ms }

    private fun dp(v: Int): Int = (v * service.resources.displayMetrics.density).roundToInt()
}
