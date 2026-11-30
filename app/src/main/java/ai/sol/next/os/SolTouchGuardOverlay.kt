/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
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
    private var observeJob: Job? = null
    private var unlockHoldRunnable: Runnable? = null

    @Volatile private var shieldVisible = false
    @Volatile private var unlockedTurnId: String? = null
    @Volatile private var activeTurnId: String? = null
    private val passThroughDepth = AtomicInteger(0)

    fun attach() {
        activeInstance = this
        observeJob?.cancel()
        observeJob = scope.launch {
            val taskFlow = combine(
                app.session.liveTurn,
                app.session.virtualDisplayActive,
                app.session.appInForeground,
                app.session.pendingConfirmation,
            ) { live, vdActive, inFg, pendingConfirm ->
                TaskSurfaceState(
                    turnId = live?.takeIf { it.active && !it.conversational }?.id,
                    vdActive = vdActive,
                    inFg = inFg,
                    hasConfirmation = pendingConfirm != null,
                )
            }
            combine(
                taskFlow,
                app.settings.keepScreenOnDuringTask,
                app.settings.touchGuardDuringTask,
            ) { surface, keepOn, touchGuard ->
                GuardRenderState(surface, keepOn, touchGuard)
            }.collect { st ->
                val running = st.surface.turnId != null
                if (st.surface.turnId != activeTurnId) {
                    activeTurnId = st.surface.turnId
                    if (!running) unlockedTurnId = null
                }
                setKeepAwake(running && st.keepScreenOn)
                val shouldLockTouch = running &&
                    st.touchGuard &&
                    !st.surface.vdActive &&
                    !st.surface.inFg &&
                    !st.surface.hasConfirmation &&
                    unlockedTurnId != st.surface.turnId
                setTouchShield(shouldLockTouch)
            }
        }
    }

    fun detach() {
        if (activeInstance === this) activeInstance = null
        observeJob?.cancel()
        observeJob = null
        mainHandler.removeCallbacksAndMessages(null)
        setKeepAwake(false)
        setTouchShield(false)
        scope.cancel()
    }

    /** Temporarily makes the touch shield pass-through while Sol dispatches its own AI gesture on Display 0. */
    suspend fun <T> passThroughForGesture(block: suspend () -> T): T {
        if (!shieldVisible) return block()
        val depth = passThroughDepth.incrementAndGet()
        if (depth == 1) {
            withContext(Dispatchers.Main.immediate) { applyPassThroughFlag(true) }
            delay(28L)
        }
        return try {
            block()
        } finally {
            if (passThroughDepth.decrementAndGet() <= 0) {
                passThroughDepth.set(0)
                withContext(Dispatchers.Main.immediate) { applyPassThroughFlag(false) }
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
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildShieldView(): FrameLayout {
        val density = service.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                setColor(0x0D2B5EC4)
                setStroke(dp(3), 0xB83E78E0.toInt())
                cornerRadius = dp(24).toFloat()
            }
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    shieldHintView?.text = "长按「解锁」0.5 秒或点「停止」接管"
                    mainHandler.removeCallbacks(resetHintRunnable)
                    mainHandler.postDelayed(resetHintRunnable, 1_800L)
                }
                true // Consume accidental human touch
            }
        }

        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(0xF5FFFFFF.toInt())
                setStroke(dp(1), 0xFFBFD4F8.toInt())
                cornerRadius = dp(26).toFloat()
            }
            elevation = dp(10).toFloat()
        }

        val hint = TextView(service).apply {
            text = "防误触保护中 · 长按解锁"
            setTextColor(0xFF1C222D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        shieldHintView = hint

        val unlockBtn = TextView(service).apply {
            text = "长按解锁"
            setTextColor(0xFF3E78E0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFFE3EDFF.toInt())
                cornerRadius = dp(18).toFloat()
            }
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.alpha = 0.72f
                        hint.text = "保持按住即可解锁接管…"
                        unlockHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        val r = Runnable {
                            unlockedTurnId = activeTurnId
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
                        hint.text = "防误触保护中 · 长按解锁"
                        true
                    }
                    else -> true
                }
            }
        }

        val stopBtn = TextView(service).apply {
            text = "停止"
            setTextColor(0xFFDC483E.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFFFDE6E3.toInt())
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener {
                unlockedTurnId = activeTurnId
                setTouchShield(false)
                app.session.stopCurrent()
            }
        }

        pill.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(10)
        })
        pill.addView(unlockBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        })
        pill.addView(stopBtn)

        val pillLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = dp(62)
        }
        root.addView(pill, pillLp)
        return root
    }

    private val resetHintRunnable = Runnable {
        shieldHintView?.text = "防误触保护中 · 长按解锁"
    }

    private data class TaskSurfaceState(
        val turnId: String?,
        val vdActive: Boolean,
        val inFg: Boolean,
        val hasConfirmation: Boolean,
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
