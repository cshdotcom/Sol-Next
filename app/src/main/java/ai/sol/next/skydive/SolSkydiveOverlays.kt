/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.R
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolScreenInkOverlay
import ai.sol.next.os.SolSkydiveBubble
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Smooth continuous rocking phase for the live Skydive cursor through glides and pauses. */
class SolCursorIdle {
    companion object {
        const val PERIOD_MS = 4800L
        private const val FADE_OUT_MS = 150f
        private const val REST_MS = 240L
        private const val FADE_IN_MS = 480f
    }

    private var riseAt = 0L
    private var fallAt = 0L
    private var resumeAt = 0L

    fun reset() {
        resumeAt = 0L
    }

    fun move(now: Long, duration: Long) {
        if (now >= resumeAt) {
            riseAt = resumeAt
            fallAt = now
        }
        resumeAt = maxOf(resumeAt, now + duration + REST_MS)
    }

    fun angle(now: Long): Float {
        val strength = if (now >= resumeAt) {
            ease((now - resumeAt) / FADE_IN_MS)
        } else {
            ease((now - riseAt) / FADE_IN_MS) * (1f - ease((now - fallAt) / FADE_OUT_MS))
        }
        val phase = (now % PERIOD_MS) * (2.0 * PI / PERIOD_MS)
        return (strength * (-3.5 * sin(phase) - 0.75 * sin(2.0 * phase))).toFloat()
    }

    private fun ease(progress: Float): Float {
        val x = progress.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }
}

/** Coordinates voice mute state across connecting & live states on the main thread. */
class SolSessionMicrophone(
    private val record: (Boolean, () -> Unit) -> Unit,
    private val status: (String) -> Unit,
) {
    @Volatile var muted = false
        private set
    private var connected = false

    fun connect() {
        connected = true
        applyMute(muted)
    }

    fun mute(value: Boolean) {
        if (muted == value) return
        muted = value
        if (connected) applyMute(value)
        else status(if (value) "正在连接官方 Skydive（静音）…" else "正在连接官方 Skydive…")
    }

    private fun applyMute(value: Boolean) {
        record(!value) {
            if (muted == value) {
                status(if (value) "已静音（画面共享仍在进行）" else "官方 Skydive 语音实时监听中")
            }
        }
    }
}

/** Translucent announcement pill for Skydive live status messages and beside-cursor greeting. */
internal class SolSkydiveAnnouncement(
    context: Context,
    private val holdMs: Long,
    besideCursor: Boolean = false,
) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val words = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = SolSkydiveBubble.TEXT_SIZE
        typeface = SolSkydiveBubble.typeface
        maxLines = if (besideCursor) 3 else 4
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }
    private val bubble = SolSkydiveBubble(d, words.paint)
    private val hideTask = Runnable { fadeOut() }
    private var fading = false

    init {
        visibility = INVISIBLE
        background = bubble
        addView(words, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        words.setLineSpacing(bubble.lineGap.toFloat(), 1f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val lines = words.layout?.lineCount?.coerceAtLeast(1) ?: 1
        bubble.fit(lines, measuredHeight)
    }

    fun show(message: String, persistent: Boolean = false): Boolean {
        val clean = message.trim()
        if (clean.isEmpty()) return false
        removeCallbacks(hideTask)
        animate().cancel()
        fading = false
        words.text = clean
        alpha = 1f
        visibility = VISIBLE
        if (!persistent) {
            postDelayed(hideTask, holdMs)
        }
        return true
    }

    fun fadeOut() {
        removeCallbacks(hideTask)
        if (visibility != VISIBLE || fading) return
        fading = true
        animate().alpha(0f).setDuration(240L).withEndAction {
            visibility = INVISIBLE
            alpha = 1f
            fading = false
            words.text = null
        }.start()
    }

    fun dismiss() {
        removeCallbacks(hideTask)
        animate().cancel()
        visibility = INVISIBLE
        fading = false
        alpha = 1f
        words.text = null
    }

    override fun onDetachedFromWindow() {
        dismiss()
        super.onDetachedFromWindow()
    }
}

/**
 * Animated gliding pointer + edge-flipping + Overshoot press bounce + pulse ring + beside-cursor
 * connecting/greeting bubble (aligned 1-to-1 with Joyride's SkydivePointer).
 */
internal class SolSkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val glide = PathInterpolator(0.2f, 0f, 0.15f, 1f)
    private val pressOvershoot = android.view.animation.OvershootInterpolator(2f)
    private val ink = 0xff161522.toInt()
    private var destination: PointF? = null
    private var available = false
    private var greeting: SolSkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false
    private var connectingText = "正在连接…"
    private var greetingText = "你好，直接说想让我做什么"
    private val idle = SolCursorIdle()

    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.ic_sol_skydive_cursor)
        setLayerType(LAYER_TYPE_SOFTWARE, Paint().apply {
            setShadowLayer(2.5f * d, 0f, 1f * d, 0xbd10142c.toInt())
        })
    }
    private val rocking = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = SolCursorIdle.PERIOD_MS
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { cursor.rotation = idle.angle(it.currentPlayTime) }
    }
    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: android.graphics.Canvas) {
            pen.color = ink
            pen.strokeWidth = 5 * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
            pen.color = Color.WHITE
            pen.strokeWidth = 3 * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
        }
    }.apply { alpha = 0f }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(pulse, (62 * d).toInt(), (62 * d).toInt())
        addView(cursor, (44 * d).toInt(), (44 * d).toInt())
        cursor.pivotX = 4 * d
        cursor.pivotY = 4 * d
        cursor.alpha = 0f
        targetChanged(false)
    }

    private fun prepareBubble() {
        if (greeting != null) return
        greeting = SolSkydiveAnnouncement(context, GREETING_MS, besideCursor = true).apply {
            translationZ = -1f
            forceHasOverlappingRendering(false)
        }
        addView(
            greeting,
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                rightMargin = (12 * d).roundToInt()
            },
        )
    }

    fun connecting(label: String = "正在连接…") {
        connectingText = label
        prepareBubble()
        connecting = true
        greetingPending = true
        showIfReady()
    }

    fun greet(label: String = "你好，直接说想让我做什么") {
        greetingText = label
        if (greeting != null && !connecting) {
            greeting?.show(greetingText, persistent = false)
            return
        }
        prepareBubble()
        connecting = false
        greetingPending = true
        if (!available) targetChanged(false) else showIfReady()
    }

    fun finishConnecting() {
        connecting = false
        dismissGreeting()
        if (!available) targetChanged(false)
    }

    fun dismissGreeting() {
        greetingPending = false
        greeting?.fadeOut()
    }

    fun targetChanged(isAvailable: Boolean) {
        available = isAvailable
        pulse.animate().cancel()
        pulse.alpha = 0f
        if (isAvailable || connecting) {
            showIfReady()
        } else {
            greeting?.dismiss()
            cursor.animate().cancel()
            cursor.alpha = 0f
            stopIdle()
        }
    }

    private fun stopIdle() {
        rocking.cancel()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            cursor.animate().cancel()
            cursor.alpha = 0f
            destination = null
            if (connecting) greetingPending = true else dismissGreeting()
        }
        showIfReady()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val bubble = greeting ?: return
        if (bubble.visibility == VISIBLE) {
            val top = (cursor.y + 17 * d - bubble.height / 2f).roundToInt()
            bubble.offsetTopAndBottom(top - bubble.top)
        }
    }

    private fun showIfReady() {
        if ((!available && !connecting) || width == 0 || height == 0) return
        if (cursor.alpha == 0f) {
            val last = destination
            val startX = width * 0.38f - cursor.measuredWidth / 2f + cursor.pivotX
            val startY = height / 3f - 17 * d + cursor.pivotY
            move(last?.x ?: startX, last?.y ?: startY, press = false, travelMs = 0L)
        }
        val bubble = greeting ?: return
        if (!isAttachedToWindow) return
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
        if (!greetingPending) return
        if (isInLayout) {
            post { showIfReady() }
            return
        }
        val params = bubble.layoutParams as LayoutParams
        params.leftMargin = (cursor.x + cursor.width + 8 * d).roundToInt()
        val text = if (connecting) connectingText else greetingText
        greetingPending = !bubble.show(text, persistent = connecting)
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100L) {
        if (!available) targetChanged(true)
        dismissGreeting()
        move(x, y, press, travelMs)
    }

    private fun move(x: Float, y: Float, press: Boolean, travelMs: Long) {
        val moved = destination?.equals(x, y) != true
        if (moved) destination = PointF(x, y)
        if (width == 0 || height == 0) return
        if (rocking.isStarted && (moved || press)) {
            idle.move(rocking.currentPlayTime, if (press) maxOf(travelMs, PRESS_MS) else travelMs)
        }
        val left = x - cursor.pivotX
        val top = y - cursor.pivotY
        val sx = if (x + 41 * d > width) -1f else 1f
        val sy = if (y + 41 * d > height) -1f else 1f
        if (moved || cursor.alpha == 0f) {
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
            if (cursor.alpha == 0f || travelMs <= 0L) {
                cursor.translationX = left
                cursor.translationY = top
                cursor.alpha = 1f
            } else {
                cursor.animate()
                    .translationX(left)
                    .translationY(top)
                    .setDuration(travelMs.coerceIn(40L, 400L))
                    .setInterpolator(glide)
                    .start()
            }
        }
        if (!press) return
        pulse.animate().cancel()
        pulse.translationX = x - 31 * d
        pulse.translationY = y - 31 * d
        pulse.alpha = 1f
        pulse.scaleX = 0.25f
        pulse.scaleY = 0.25f
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(310L).start()
        cursor.scaleX = sx * 0.82f
        cursor.scaleY = sy * 0.74f
        cursor.animate()
            .scaleX(sx)
            .scaleY(sy)
            .setDuration(PRESS_MS)
            .setInterpolator(pressOvershoot)
            .start()
    }

    override fun onDetachedFromWindow() {
        stopIdle()
        cursor.animate().cancel()
        pulse.animate().cancel()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 190L
    }
}

/**
 * Combined non-touchable Accessibility overlay layer for BOTH Official Skydive AND Universal
 * Skydive Live Mode (DeepSeek / built-in free credit / multimodal):
 * [SolScreenInkOverlay] + [SolSkydivePointer] + [SolSkydiveAnnouncement] + session-end pill.
 */
internal class SolSkydiveOverlays(
    private val ax: SolOsAccessibilityService,
    announcementMs: Long,
    connectingLabel: String = "正在连接…",
) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()

    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w,
        h,
        TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private val topInset: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        wm.maximumWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
            .top
    } else {
        dp(28)
    }

    private val banner = SolSkydiveAnnouncement(ax, announcementMs)
    private val ink = SolScreenInkOverlay(ax)
    private val pointer = SolSkydivePointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(
            banner,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(dp(16), topInset + dp(8), dp(16), dp(48))
            },
        )
    }

    init {
        pointer.connecting(connectingLabel)
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
    }

    fun connected(voice: Boolean, greeting: String = "你好，直接说想让我做什么") {
        if (voice) pointer.greet(greeting) else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String): Boolean = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun voicePhase(phase: SkydiveVoicePhase, headset: Boolean) {
        if (phase == SkydiveVoicePhase.CONTINUING || phase == SkydiveVoicePhase.RECONNECTING ||
            phase == SkydiveVoicePhase.SPEAKING_USER || phase == SkydiveVoicePhase.THINKING
        ) announce(if (headset) "耳机 · " + phase.zh else phase.zh)
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100L) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    fun showEndPill(message: String): Boolean {
        val kg = ax.getSystemService(KeyguardManager::class.java)
        val pm = ax.getSystemService(PowerManager::class.java)
        if (SolOsAccessibilityService.instance !== ax || layer.parent == null ||
            kg?.isKeyguardLocked == true || pm?.isInteractive == false
        ) return false
        close()
        val icon = ax.getDrawable(R.drawable.ic_sol_skydive_cursor)?.apply {
            setBounds(0, 0, dp(18), dp(18))
        }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1)), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            if (icon != null) {
                setCompoundDrawables(icon, null, null, null)
                compoundDrawablePadding = dp(7)
            }
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(
            notice,
            layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = topInset + dp(6)
                title = "codex go Skydive session end"
            },
        )
        ax.keepTransientEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        targetChanged(false)
        if (layer.parent != null) runCatching { wm.removeViewImmediate(layer) }
    }
}
