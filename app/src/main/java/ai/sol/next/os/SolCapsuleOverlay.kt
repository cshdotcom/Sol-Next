/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.brain.SolBrainSnapshot
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.net.SolMeshClient
import android.animation.ValueAnimator
import android.annotation.SuppressLint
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
 *    Double Tap -> zero-copy HardwareBuffer screenshot; Long Press -> instant voice capture.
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

    private var cardRoot: LinearLayout? = null
    private var cardHeaderGlyph: View? = null
    private var cardHeaderPetView: ai.sol.next.pet.SolStarPetFloatingView? = null
    private var cardTitle: TextView? = null
    private var cardStatus: TextView? = null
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
    private var idleDimAppliedOrPending: Boolean = false
    private val idleDimRunnable = Runnable {
        if (!expanded && app.session.liveTurn.value?.active != true && !app.screenTakeover.takeoverState.value.active) {
            idleDimAppliedOrPending = true
            orbPill?.animate()?.alpha(0.80f)?.setDuration(320L)?.start()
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
                if (!outcome.conversational && outcome.reply.isNotBlank()) {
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
            ) { _, _, _, _ ->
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
        takeoverObserveJob = scope.launch {
            combine(
                app.screenTakeover.takeoverState,
                ai.sol.next.interaction.SolTaskInteractionHub.activePrompt,
            ) { tk, ask -> tk to ask }.collect { (tk, _) ->
                syncOrbPositionForTakeover(tk.active)
                if (!hiddenForCapture) {
                    render(currentUiBundle())
                }
            }
        }
        // Dedicated 60fps frame collector — ONLY updates ImageView bitmaps, zero allocations or fullScroll
        frameJob = scope.launch {
            app.session.virtualPhoneFrames.collect { frame ->
                if (hiddenForCapture || !isModelOrAccountReady() || app.session.appInForeground.value || !app.session.capsuleEnabled.value) return@collect
                val valid = frame?.takeIf { !it.isRecycled }
                val vdOn = app.session.virtualDisplayActive.value
                if (expanded) {
                    if (vdOn && valid != null) {
                        runCatching { cardVirtualImg?.setImageBitmap(valid) }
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
                        runCatching { mini.setImageBitmap(valid) }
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

    private fun cancelOverlayJobs() {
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
        detached = true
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
        val targetX = if (dockedRight) maxX else p.x.coerceIn(minX, maxX)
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
     * takeover is actively operating on a 3rd-party app or game (eliminating 100% of center/bottom
     * viewport & game-button obstruction!), and smoothly returns to the user's saved edge position once done.
     */
    private fun syncOrbPositionForTakeover(takeoverActive: Boolean) {
        val root = orbRoot ?: return
        val params = orbParams ?: return
        if (!root.isAttachedToWindow) return
        val sb = safeDisplayBounds()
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
            ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value != null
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

    private fun render(state: UiBundle) {
        // Always push skin/mood/floatingPetEnabled updates straight into the floating 3D pet view
        // so switching pets updates immediately even before returning to background apps!
        applyPetState(state.pet)
        if (hiddenForCapture) return
        applyOverlayTheme(force = false)
        val active = state.live?.active == true
        val takeoverActive = app.screenTakeover.takeoverState.value.active
        val askPromptActive = ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value != null
        val hasActiveTask = active || state.vDisplayActive || takeoverActive || askPromptActive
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
            expanded = false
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
            val targetW: Int
            val targetH: Int
            if (liveFrame.width > liveFrame.height && liveFrame.width > 0) {
                targetW = dp(44)
                targetH = dp((44f * liveFrame.height / liveFrame.width).roundToInt().coerceIn(22, 44))
            } else if (liveFrame.height > 0) {
                targetH = dp(44)
                targetW = dp((44f * liveFrame.width / liveFrame.height).roundToInt().coerceIn(22, 44))
            } else {
                targetW = dp(24)
                targetH = dp(44)
            }
            val lp = miniThumb.layoutParams
            if (lp != null && (lp.width != targetW || lp.height != targetH)) {
                lp.width = targetW
                lp.height = targetH
                miniThumb.layoutParams = lp
            }
            runCatching { miniThumb.setImageBitmap(liveFrame) }
        } else if (miniThumb.visibility != View.GONE) {
            miniThumb.visibility = View.GONE
            miniThumb.setImageDrawable(null)
        }

        val activePrompt = ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value
        val takeover = app.screenTakeover.takeoverState.value
        val progress = state.live?.liveProgress
        val phaseLabel = progress?.phaseLabel?.ifBlank { "执行中" } ?: "执行中"
        val swarmBadge = ai.sol.next.core.hyper.SolSwarmCoreEngine.telemetry().summaryBadge
        val activeStyle = active || state.vDisplayActive || activePrompt != null || takeover.active
        orbPetView?.setActiveMotion(activeStyle)
        if (activeStyle) {
            idleDimAppliedOrPending = false
            mainHandler.removeCallbacks(idleDimRunnable)
            if ((orbPill?.alpha ?: 1f) < 0.99f) orbPill?.alpha = 1f
            label.visibility = View.VISIBLE
            label.text = when {
                activePrompt != null -> "💬 等你回复 · 点此处理"
                takeover.active -> "✨ ${takeover.stepLabel.ifBlank { "正在接管 ${takeover.appLabel}" }.take(24)}"
                active && state.vDisplayActive -> "$phaseLabel · ${friendlyShortPkg(state.vTopApp)}"
                active -> "⚡ $phaseLabel · $swarmBadge"
                else -> "虚拟屏 · ${friendlyShortPkg(state.vTopApp)}"
            }
            stop.text = if (takeover.active) "归还" else "停止"
            stop.visibility = View.VISIBLE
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
        val thread = app.conversations.activeThread()
        val live = state.live
        val active = live?.active == true
        val pet = state.pet
        val nowUptime = SystemClock.uptimeMillis()
        val notice = transientPetNotice?.takeIf { nowUptime < transientPetNoticeUntilMs }

        val activePrompt = ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value
        val takeover = app.screenTakeover.takeoverState.value
        val progress = live?.liveProgress
        val phaseLabel = progress?.phaseLabel?.ifBlank { "执行中" } ?: "执行中"
        val actionSummary = progress?.currentActionSummary?.ifBlank { "多核协作执行中" } ?: "多核协作执行中"
        cardStatus?.text = when {
            activePrompt != null -> "💬 等待你回复：${activePrompt.question.take(42)}"
            takeover.active -> "✨ 正在接管「${takeover.appLabel.ifBlank { "当前屏幕" }}」· ${takeover.stepLabel.take(24)}"
            active && state.vDisplayActive -> "● $phaseLabel · 虚拟屏 ${friendlyShortPkg(state.vTopApp)}"
            active -> "● $phaseLabel · ${actionSummary.take(28)}"
            state.vDisplayActive -> "● 虚拟屏运行中 · ${friendlyShortPkg(state.vTopApp)}"
            notice != null -> "✦ $notice"
            pet.isFocusActive -> "✦ ${pet.name}陪你专注中 · 剩余 ${pet.focusRemainingLabel()}"
            else -> "${pet.name}温暖待命 · 拖顶栏移动 · 双击截屏 · 长按语音"
        }
        cardStopBtn?.text = if (takeover.active) "归还控制" else "停止"
        cardStopBtn?.visibility = if (active || state.vDisplayActive || takeover.active) View.VISIBLE else View.GONE
        syncInlineAskBox()
        cardWaterChip?.text = if (pet.waterCupsToday > 0) "喝水+1 (${pet.waterCupsToday}/8)" else "喝水+1"
        cardFocusChip?.text = if (pet.isFocusActive) "结束专注" else "25分专注"

        // Live Virtual Phone Mini-Preview Strip inside Expanded Card (aspect-accurate landscape & portrait!)
        val liveFrame = app.session.virtualPhoneFrames.value?.takeIf { !it.isRecycled }
        if (state.vDisplayActive) {
            cardVirtualRow?.visibility = View.VISIBLE
            if (liveFrame != null) {
                cardVirtualImg?.let { img ->
                    val targetW: Int
                    val targetH: Int
                    if (liveFrame.width > liveFrame.height && liveFrame.width > 0) {
                        targetW = dp(64)
                        targetH = dp((64f * liveFrame.height / liveFrame.width).roundToInt().coerceIn(28, 64))
                    } else if (liveFrame.height > 0) {
                        targetH = dp(64)
                        targetW = dp((64f * liveFrame.width / liveFrame.height).roundToInt().coerceIn(28, 64))
                    } else {
                        targetW = dp(34)
                        targetH = dp(64)
                    }
                    val lp = img.layoutParams
                    if (lp != null && (lp.width != targetW || lp.height != targetH)) {
                        lp.width = targetW
                        lp.height = targetH
                        img.layoutParams = lp
                    }
                }
                setCardVirtualInfoTextIfChanged("虚拟屏实时画面 · ${friendlyShortPkg(state.vTopApp)}\n不打扰你当前的屏幕")
                runCatching { cardVirtualImg?.setImageBitmap(liveFrame) }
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
        if (turns.isEmpty() && live == null) {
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
            cardThumbInfo?.text = "已截取当前屏幕 · 输入或点快捷键让 Sol 处理"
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
            maxLines = 1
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
                } else if (app.session.liveTurn.value?.active == true) {
                    app.session.stopCurrent()
                } else {
                    app.session.closeVirtualDisplay()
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
        var lastTapAt = 0L
        var pendingSingleTap: Runnable? = null
        var pendingLongPress: Runnable? = null

        root.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Brighten immediately on finger contact and cancel any pending single-tap!
                    mainHandler.removeCallbacks(idleDimRunnable)
                    orbPill?.animate()?.alpha(1f)?.setDuration(90L)?.start()
                    pendingSingleTap?.let(mainHandler::removeCallbacks)
                    pendingSingleTap = null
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
                            triggerVoiceFromCapsule()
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
                    pendingLongPress?.let(mainHandler::removeCallbacks)
                    if (dragging) {
                        snapOrbToNearestEdge(root, params)
                    } else if (!longPressed && ev.actionMasked == MotionEvent.ACTION_UP) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTapAt <= DOUBLE_TAP_WINDOW_MS) {
                            pendingSingleTap?.let(mainHandler::removeCallbacks)
                            pendingSingleTap = null
                            lastTapAt = 0L
                            captureAndExpandCard()
                        } else {
                            lastTapAt = now
                            pendingSingleTap?.let(mainHandler::removeCallbacks)
                            val singleTapTask = Runnable {
                                pendingSingleTap = null
                                expandCard()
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
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val status = TextView(service).apply {
            text = "随时待命"
            setTextColor(t.ink3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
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
                else if (app.session.liveTurn.value?.active == true) app.session.stopCurrent()
                else app.session.closeVirtualDisplay()
            }
        }
        val openAppBtn = TextView(service).apply {
            text = "进入"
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
            contentDescription = "收起卡片（长按关闭浮窗）"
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
        var cardDragStartRawY = 0f
        var cardDragStartY = 0
        var cardDragging = false
        titleCol.setOnTouchListener { v, ev ->
            val p = cardParams ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cardDragStartRawY = ev.rawY
                    cardDragStartY = p.y
                    cardDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - cardDragStartRawY
                    if (!cardDragging && abs(dy) > headerTouchSlop) {
                        cardDragging = true
                        runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                    }
                    if (cardDragging) {
                        val curSb = safeDisplayBounds()
                        val minY = maxOf(curSb.top + dp(6), dp(44))
                        val maxY = (curSb.height - curSb.bottom - root.height.coerceAtLeast(dp(220)) - dp(16)).coerceAtLeast(minY)
                        p.y = (cardDragStartY + dy.roundToInt()).coerceIn(minY, maxY)
                        runCatching { wm.updateViewLayout(root, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cardDragging = false
                    true
                }
                else -> false
            }
        }
        root.addView(header)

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
        askBox.addView(askQuestion)
        askBox.addView(askButtonsRow)
        root.addView(askBox)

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
            text = "查看画面"
            setTextColor(t.onBlue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg(t.blue, t.blue, 12)
            setOnClickListener {
                collapseCard()
                val i = Intent(service, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(SolCanvasActivity.EXTRA_OPEN_VIRTUAL_PHONE, true)
                    putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                }
                runCatching { service.startActivity(i) }
            }
        }
        virtualRow.setOnClickListener {
            collapseCard()
            val i = Intent(service, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(SolCanvasActivity.EXTRA_OPEN_VIRTUAL_PHONE, true)
                putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
            }
            runCatching { service.startActivity(i) }
        }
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
                roundedBg(0xFF2563EB.toInt(), 0xFF1D4ED8.toInt(), 16)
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
            textColor = 0xFFE11D48.toInt(),
            bgFill = 0x14FF2442,
            bgStroke = 0x33FF2442,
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
            text = "截屏"
            gravity = Gravity.CENTER
            setTextColor(t.ink2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(t.btnNeutralFill, Color.TRANSPARENT, 18)
            setPadding(dp(9), dp(7), dp(9), dp(7))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener { captureAndExpandCard() }
        }
        val voiceBtn = TextView(service).apply {
            text = "语音"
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
            if (txt.isBlank() && app.session.pendingSnapshot.value == null && !liveScreenSharing) return
            input.setText("")
            // If an active long-running mid-task `ask_user` prompt is waiting, route the capsule reply straight to it!
            val waitingPrompt = ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value
            if (waitingPrompt != null && txt.isNotBlank()) {
                ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                    text = txt,
                    promptId = waitingPrompt.id,
                    source = "capsule",
                )
                collapseCard()
                return
            }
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
            y = dp(76)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        val added = runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w("SolCapsuleOverlay", "Failed to attach card overlay window", it) }
            .isSuccess
        if (!added) return false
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
                    android.widget.Toast.makeText(service, "已复制任务报告", android.widget.Toast.LENGTH_SHORT).show()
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

    private fun syncInlineAskBox() {
        val prompt = ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value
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
        if (lastAskPromptIdRendered == prompt.id) return
        lastAskPromptIdRendered = prompt.id
        qView.text = (if (prompt.needManualAction) "🤝 请配合操作后继续：" else "💬 ") + prompt.question
        btnRow.removeAllViews()
        val opts = prompt.options.ifEmpty { listOf("已完成，继续执行", "归还控制权") }.take(3)
        opts.forEachIndexed { idx, opt ->
            val pill = TextView(service).apply {
                text = opt
                gravity = Gravity.CENTER
                maxLines = 1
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
                    collapseCard()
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
        val hasActiveTask = app.session.liveTurn.value?.active == true ||
            app.session.virtualDisplayActive.value ||
            app.screenTakeover.takeoverState.value.active ||
            ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value != null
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

    private fun captureAndExpandCard() {
        scope.launch {
            val snap = service.captureScreenSnapshot()
            if (snap != null) {
                app.session.setPendingSnapshot(snap)
            }
            expandCard()
        }
    }

    private fun triggerVoiceFromCapsule() {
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
            orbFill = 0xF2FFFAFB.toInt(),
            orbIdleStroke = 0xFFF3CEDB.toInt(),
            orbActiveStroke = 0xCCC83E6B.toInt(),
            cardFill = 0xFFFFFAFB.toInt(),
            cardBorder = 0xFFF3CEDB.toInt(),
            reportBorder = 0xFFF4B6CB.toInt(),
            surfaceSoft = 0xFFFFF0F4.toInt(),
            surfaceBorder = 0xFFF8DAE4.toInt(),
            ink = 0xFF2A161F.toInt(),
            ink2 = 0xFF6B4B58.toInt(),
            ink3 = 0xFF9B7B88.toInt(),
            blue = 0xFFC83E6B.toInt(),
            blueSoft = 0xFFFFE4ED.toInt(),
            blueChipStroke = 0xFFF5C4D5.toInt(),
            blueChipText = 0xFF7A173B.toInt(),
            onBlue = Color.WHITE,
            red = 0xFFD44350.toInt(),
            redSoft = 0xFFFDE6E9.toInt(),
            greenText = 0xFF1E7E4C.toInt(),
            greenBg = 0xFFE2F6EB.toInt(),
            amberText = 0xFFB55A14.toInt(),
            amberBg = 0xFFFFF2DE.toInt(),
            inputFill = Color.WHITE,
            btnNeutralFill = 0xFFFFEDF2.toInt(),
        )

        val DARK_PALETTE = OverlayPalette(
            isDark = true,
            orbFill = 0xF022151C.toInt(),
            orbIdleStroke = 0xFF4B2B3C.toInt(),
            orbActiveStroke = 0xCCFF8EB3.toInt(),
            cardFill = 0xFF21141B.toInt(),
            cardBorder = 0xFF4B2B3C.toInt(),
            reportBorder = 0xFF6B3550.toInt(),
            surfaceSoft = 0xFF2D1B25.toInt(),
            surfaceBorder = 0xFF472A39.toInt(),
            ink = 0xFFFFF2F6.toInt(),
            ink2 = 0xFFDFC0CB.toInt(),
            ink3 = 0xFFA98895.toInt(),
            blue = 0xFFFF8EB3.toInt(),
            blueSoft = 0xFF4D1D32.toInt(),
            blueChipStroke = 0xFF70304B.toInt(),
            blueChipText = 0xFFFFDCE7.toInt(),
            onBlue = 0xFF3D0A1E.toInt(),
            red = 0xFFFF8C94.toInt(),
            redSoft = 0xFF4F1D22.toInt(),
            greenText = 0xFF72D69A.toInt(),
            greenBg = 0xFF133622.toInt(),
            amberText = 0xFFF6C667.toInt(),
            amberBg = 0xFF3F2D10.toInt(),
            inputFill = 0xFF2B1923.toInt(),
            btnNeutralFill = 0xFF341F2B.toInt(),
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
            ring.strokeWidth = minOf(w, h) * 0.075f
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
            val RING_COLORS = intArrayOf(0xFFC83E6B.toInt(), 0xFFFFD1E0.toInt(), 0xFFF5A98C.toInt())
            val SPHERE_COLORS = intArrayOf(0xFFFFF5F8.toInt(), 0xFFF4B6CB.toInt(), 0xFFC85A82.toInt())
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
