/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Global Task Keep-Screen-On (`常亮屏`) + Anti-Touch Shield (`防误触保护层`) powered by
 * `TYPE_ACCESSIBILITY_OVERLAY` (zero extra permission prompts!).
 *
 * - **Keep Screen On**: whenever `keepScreenOnDuringTask && taskRunning`, maintains an invisible
 *   1×1 `FLAG_KEEP_SCREEN_ON | FLAG_NOT_TOUCHABLE` anchor across ALL apps so Android never dims or
 *   locks the screen mid-task, releasing immediately when the task completes.
 * - **Anti-Touch Shield**: whenever `touchGuardDuringTask && taskRunning && !vDisplayActive &&
 *   !appInForeground && pendingConfirmation == null` (AI actively driving Display 0 over a 3rd-party
 *   app), displays a sleek Dawn Royal Blue screen-edge aura + bottom porcelain control pill
 *   (`防误触保护中 · 长按解锁 | 停止`), absorbing accidental bumps while letting Sol's own AI
 *   gestures pass through cleanly via [passThroughForGesture].
 */
class SolTouchGuardOverlay(private val service: SolOsAccessibilityService) {
    private val app = service.application as SolNextApp
    private val wm = service.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var keepAwakeView: View? = null
    private var shieldRoot: FrameLayout? = null
    private var shieldParams: WindowManager.LayoutParams? = null
    private var shieldHintView: TextView? = null
    private var shieldStopBtnView: TextView? = null
    private var handbackBannerView: TextView? = null
    private var observeJob: Job? = null
    private var unlockHoldRunnable: Runnable? = null
    private var dismissHandbackRunnable: Runnable? = null
    private var lastHandbackSeq: Long = 0L
    @Volatile private var explicitTakeoverMode = false
    @Volatile private var wasTakeoverActive = false
    @Volatile private var currentTakeoverSeq: Long = 0L
    @Volatile private var unlockedTakeoverSeq: Long = -1L

    @Volatile private var shieldVisible = false
    @Volatile private var unlockedTurnId: String? = null
    @Volatile private var activeTurnId: String? = null
    private val passThroughDepth = AtomicInteger(0)
    private val captureHideDepth = AtomicInteger(0)
    private val passThroughMutex = Mutex()
    private val captureHideMutex = Mutex()

    fun attach() {
        activeInstance = this
        observeJob?.cancel()
        observeJob = scope.launch {
            val confirmOrAskFlow = combine(
                app.session.pendingConfirmation,
                ai.sol.next.interaction.SolTaskInteractionHub.activePrompt,
            ) { pendingConfirm, askPrompt ->
                pendingConfirm != null || askPrompt != null
            }
            val taskFlow = combine(
                app.session.liveTurn,
                app.session.virtualDisplayActive,
                app.session.appInForeground,
                confirmOrAskFlow,
                app.screenTakeover.takeoverState,
            ) { live, vdActive, inFg, hasConfirmOrAsk, takeover ->
                TaskSurfaceState(
                    turnId = live?.takeIf { it.active && !it.conversational }?.id,
                    vdActive = vdActive,
                    inFg = inFg,
                    hasConfirmation = hasConfirmOrAsk,
                    takeoverActive = takeover.active,
                    takeoverStep = takeover.stepLabel,
                    handbackNotice = takeover.handbackNotice,
                    handbackSeq = takeover.handbackSeq,
                )
            }
            val settings = app.awaitSettings()
            combine(
                taskFlow,
                settings.keepScreenOnDuringTask,
                settings.touchGuardDuringTask,
            ) { surface, keepOn, touchGuard ->
                GuardRenderState(surface, keepOn, touchGuard)
            }.collect { st ->
                val running = st.surface.turnId != null || st.surface.takeoverActive
                if (st.surface.turnId != activeTurnId) {
                    activeTurnId = st.surface.turnId
                    if (!running) unlockedTurnId = null
                }
                // Track discrete takeover sessions so user long-press unlock persists until
                // takeover stops and a brand-new takeover session starts.
                if (st.surface.takeoverActive && !wasTakeoverActive) {
                    currentTakeoverSeq++
                    unlockedTakeoverSeq = -1L
                } else if (!st.surface.takeoverActive && wasTakeoverActive) {
                    unlockedTakeoverSeq = -1L
                }
                wasTakeoverActive = st.surface.takeoverActive

                setKeepAwake(running && (st.keepScreenOn || st.surface.takeoverActive))
                explicitTakeoverMode = st.surface.takeoverActive
                val takeoverUnlocked = currentTakeoverSeq > 0L && unlockedTakeoverSeq == currentTakeoverSeq
                val turnUnlocked = st.surface.turnId != null && unlockedTurnId == st.surface.turnId
                val shouldLockTouch = when {
                    st.surface.hasConfirmation -> false
                    st.surface.takeoverActive -> !takeoverUnlocked
                    else -> running &&
                        st.touchGuard &&
                        !st.surface.vdActive &&
                        !st.surface.inFg &&
                        !turnUnlocked
                }
                setTouchShield(shouldLockTouch)
                if (shouldLockTouch) {
                    shieldStopBtnView?.text = currentStopButtonLabel()
                    if (st.surface.takeoverActive) {
                        shieldHintView?.text = st.surface.takeoverStep.ifBlank { "AI 正在接管当前屏幕 · 完成后自动交还" }
                    }
                }
                if (!st.surface.takeoverActive &&
                    st.surface.handbackSeq > lastHandbackSeq &&
                    st.surface.handbackNotice.isNotBlank()
                ) {
                    lastHandbackSeq = st.surface.handbackSeq
                    showHandbackToastBanner(st.surface.handbackNotice)
                }
            }
        }
    }

    fun detach() {
        if (activeInstance === this) activeInstance = null
        observeJob?.cancel()
        observeJob = null
        mainHandler.removeCallbacksAndMessages(null)
        captureHideDepth.set(0)
        passThroughDepth.set(0)
        setKeepAwake(false)
        setTouchShield(false)
        dismissHandbackBanner()
        scope.cancel()
    }

    /**
     * Temporarily hides the anti-touch shield & handback banner while Display 0 is captured for
     * screenshots / OCR / visual grounding so the bottom pill never obscures app buttons or pollutes OCR.
     * Serializes `0 -> 1` and `1 -> 0` transitions with [captureHideMutex] (including settle delay) so a
     * concurrent second caller never executes before the overlay is actually hidden.
     */
    suspend fun <T> hideTemporarilyForCapture(block: suspend () -> T): T {
        if (!shieldVisible && handbackBannerView == null && captureHideDepth.get() == 0) return block()
        var entered = false
        try {
            captureHideMutex.withLock {
                val depth = captureHideDepth.incrementAndGet()
                entered = true
                if (depth == 1) {
                    try {
                        withContext(Dispatchers.Main.immediate) { applyCaptureVisibility(hidden = true) }
                        delay(36L)
                    } catch (t: Throwable) {
                        entered = false
                        if (captureHideDepth.decrementAndGet() <= 0) {
                            captureHideDepth.set(0)
                            withContext(NonCancellable + Dispatchers.Main.immediate) {
                                applyCaptureVisibility(hidden = false)
                            }
                        }
                        throw t
                    }
                }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellable) {
                    captureHideMutex.withLock {
                        if (captureHideDepth.decrementAndGet() <= 0) {
                            captureHideDepth.set(0)
                            withContext(Dispatchers.Main.immediate) {
                                applyCaptureVisibility(hidden = false)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun applyCaptureVisibility(hidden: Boolean) {
        val targetVis = if (hidden) View.INVISIBLE else View.VISIBLE
        shieldRoot?.let { v ->
            if (v.isAttachedToWindow && v.visibility != targetVis) {
                v.visibility = targetVis
            }
        }
        handbackBannerView?.let { v ->
            if (v.isAttachedToWindow && v.visibility != targetVis) {
                v.visibility = targetVis
            }
        }
    }

    /**
     * Temporarily makes the touch shield pass-through while Sol dispatches its own AI gesture on Display 0.
     * Serializes `0 -> 1` and `1 -> 0` transitions with [passThroughMutex] (including settle delay) so a
     * concurrent second caller never dispatches a gesture before InputFlinger applies `FLAG_NOT_TOUCHABLE`.
     */
    suspend fun <T> passThroughForGesture(block: suspend () -> T): T {
        if (!shieldVisible && passThroughDepth.get() == 0) return block()
        var entered = false
        try {
            passThroughMutex.withLock {
                val depth = passThroughDepth.incrementAndGet()
                entered = true
                if (depth == 1) {
                    try {
                        withContext(Dispatchers.Main.immediate) { applyPassThroughFlag(true) }
                        delay(28L)
                    } catch (t: Throwable) {
                        entered = false
                        if (passThroughDepth.decrementAndGet() <= 0) {
                            passThroughDepth.set(0)
                            withContext(NonCancellable + Dispatchers.Main.immediate) {
                                applyPassThroughFlag(false)
                            }
                        }
                        throw t
                    }
                }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellable) {
                    passThroughMutex.withLock {
                        if (passThroughDepth.decrementAndGet() <= 0) {
                            passThroughDepth.set(0)
                            withContext(Dispatchers.Main.immediate) {
                                applyPassThroughFlag(false)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun applyPassThroughFlag(passThrough: Boolean) {
        val root = shieldRoot ?: return
        if (!shieldVisible || !root.isAttachedToWindow) return
        val params = shieldParams ?: return
        val wantFlags = if (passThrough) {
            BASE_SHIELD_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            BASE_SHIELD_FLAGS
        }
        if (params.flags != wantFlags) {
            params.flags = wantFlags
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private fun setKeepAwake(enable: Boolean) {
        if (enable) {
            if (keepAwakeView != null) return
            val view = View(service).apply { setBackgroundColor(Color.TRANSPARENT) }
            val lp = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            runCatching {
                wm.addView(view, lp)
                keepAwakeView = view
            }
        } else {
            keepAwakeView?.let { v ->
                runCatching { wm.removeViewImmediate(v) }
                keepAwakeView = null
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setTouchShield(enable: Boolean) {
        if (enable) {
            if (shieldVisible && shieldRoot != null) return
            val root = buildShieldView()
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                if (passThroughDepth.get() > 0) {
                    BASE_SHIELD_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    BASE_SHIELD_FLAGS
                },
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            runCatching {
                wm.addView(root, lp)
                shieldRoot = root
                shieldParams = lp
                shieldVisible = true
            }
        } else {
            shieldVisible = false
            shieldRoot?.let { v ->
                runCatching { wm.removeViewImmediate(v) }
            }
            shieldRoot = null
            shieldParams = null
            shieldHintView = null
            shieldStopBtnView = null
        }
    }

    private fun currentStopButtonLabel(): String =
        if (explicitTakeoverMode || app.screenTakeover.takeoverState.value.active) "立即接回控制权" else "停止任务"

    @SuppressLint("ClickableViewAccessibility")
    private fun buildShieldView(): FrameLayout {
        val dm = service.resources.displayMetrics
        val density = dm.density
        fun dp(v: Int): Int = (v * density).toInt()
        val maxPillWidthPx = (dm.widthPixels - dp(24)).coerceIn(dp(260), dp(380))

        val root = FrameLayout(service).apply {
            visibility = if (captureHideDepth.get() > 0) View.INVISIBLE else View.VISIBLE
            background = GradientDrawable().apply {
                setColor(0x0DC83E6B)
                setStroke(dp(3), 0xC8E05282.toInt())
                cornerRadius = dp(24).toFloat()
            }
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    val stopLabel = currentStopButtonLabel()
                    shieldHintView?.text = "长按「长按解锁」0.5 秒或点「$stopLabel」"
                    mainHandler.removeCallbacks(resetHintRunnable)
                    mainHandler.postDelayed(resetHintRunnable, 1_800L)
                }
                true // Consume accidental human touch
            }
        }

        // Responsive 2-row porcelain glass pill: fits 320dp–360dp narrow screens without ever clipping buttons.
        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(0xF5FFFAFB.toInt())
                setStroke(dp(1), 0xFFF4C5D6.toInt())
                cornerRadius = dp(22).toFloat()
            }
            elevation = dp(10).toFloat()
        }

        val hint = TextView(service).apply {
            text = if (explicitTakeoverMode) {
                app.screenTakeover.takeoverState.value.stepLabel.ifBlank { "AI 正在接管当前屏幕 · 完成后自动交还" }
            } else {
                "防误触保护中 · 长按解锁或停止任务"
            }
            setTextColor(0xFF1C222D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        shieldHintView = hint

        val actionRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val unlockBtn = TextView(service).apply {
            text = "长按解锁"
            setTextColor(0xFFC83E6B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(0xFFFFE4ED.toInt())
                cornerRadius = dp(16).toFloat()
            }
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.alpha = 0.72f
                        hint.text = "保持按住 0.5 秒以临时解锁防误触…"
                        unlockHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        val r = Runnable {
                            unlockedTurnId = activeTurnId
                            if (explicitTakeoverMode || wasTakeoverActive) {
                                unlockedTakeoverSeq = currentTakeoverSeq
                            }
                            setTouchShield(false)
                        }
                        unlockHoldRunnable = r
                        mainHandler.postDelayed(r, 450L)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.alpha = 1f
                        unlockHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        unlockHoldRunnable = null
                        resetHintRunnable.run()
                        true
                    }
                    else -> true
                }
            }
        }

        val stopBtn = TextView(service).apply {
            text = currentStopButtonLabel()
            setTextColor(0xFFDC483E.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(0xFFFDE6E3.toInt())
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener {
                unlockedTurnId = activeTurnId
                if (explicitTakeoverMode || wasTakeoverActive) {
                    unlockedTakeoverSeq = currentTakeoverSeq
                }
                setTouchShield(false)
                if (explicitTakeoverMode || app.screenTakeover.takeoverState.value.active) {
                    app.screenTakeover.requestImmediateHandback()
                } else {
                    app.session.stopCurrent()
                }
            }
        }
        shieldStopBtnView = stopBtn

        actionRow.addView(
            unlockBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            },
        )
        actionRow.addView(
            stopBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        pill.addView(
            hint,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(7)
            },
        )
        pill.addView(
            actionRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        val pillLp = FrameLayout.LayoutParams(
            maxPillWidthPx,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = dp(62)
        }
        root.addView(pill, pillLp)
        return root
    }

    /** Non-blocking, touch-through confirmation banner shown when AI automatically returns control to the user. */
    private fun showHandbackToastBanner(message: String) {
        dismissHandbackBanner()
        val density = service.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val banner = TextView(service).apply {
            text = message
            visibility = if (captureHideDepth.get() > 0) View.INVISIBLE else View.VISIBLE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(0xE810B981.toInt())
                setStroke(dp(1), 0x80FFFFFF.toInt())
                cornerRadius = dp(24).toFloat()
            }
            elevation = dp(10).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(68)
        }
        runCatching {
            wm.addView(banner, lp)
            handbackBannerView = banner
            val r = Runnable { dismissHandbackBanner() }
            dismissHandbackRunnable = r
            mainHandler.postDelayed(r, 2_800L)
        }
    }

    private fun dismissHandbackBanner() {
        dismissHandbackRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissHandbackRunnable = null
        handbackBannerView?.let { v -> runCatching { wm.removeViewImmediate(v) } }
        handbackBannerView = null
    }

    private val resetHintRunnable = Runnable {
        shieldStopBtnView?.text = currentStopButtonLabel()
        shieldHintView?.text = if (explicitTakeoverMode) {
            app.screenTakeover.takeoverState.value.stepLabel.ifBlank { "AI 正在接管当前屏幕 · 完成后自动交还" }
        } else {
            "防误触保护中 · 长按解锁或停止任务"
        }
    }

    private data class TaskSurfaceState(
        val turnId: String?,
        val vdActive: Boolean,
        val inFg: Boolean,
        val hasConfirmation: Boolean,
        val takeoverActive: Boolean = false,
        val takeoverStep: String = "",
        val handbackNotice: String = "",
        val handbackSeq: Long = 0L,
    )

    private data class GuardRenderState(
        val surface: TaskSurfaceState,
        val keepScreenOn: Boolean,
        val touchGuard: Boolean,
    )

    companion object {
        private const val BASE_SHIELD_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

        @Volatile
        private var activeInstance: SolTouchGuardOverlay? = null

        /** Lets any Display-0 input injector (Shell or Accessibility) pass cleanly through the anti-touch shield. */
        suspend fun <T> withActivePassThrough(block: suspend () -> T): T {
            val inst = activeInstance ?: return block()
            return inst.passThroughForGesture(block)
        }
    }
}
