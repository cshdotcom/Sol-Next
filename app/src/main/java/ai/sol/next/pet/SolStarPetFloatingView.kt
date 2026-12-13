/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Floating Click-to-Expand Companion)
 */

package ai.sol.next.pet

import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/**
 * Ultra-lightweight native Android `View` 3D Living Companion renderer for the floating orb
 * inside `SolCapsuleOverlay`:
 * - Loads & caches our crisp 3D Studio WebP `Bitmap` assets via `BitmapFactory.decodeResource`
 *   with live mood-pose switching (`idle` / `sleep` / `work` / `happy`), falling back gracefully
 *   to vector drawing when resource decoding returns `null` (e.g. pure-JVM tests)
 * - Living breathing hover + Pixar volume-preserving squash-and-stretch bounce + dynamic soft
 *   ground contact shadow + subtle ambient ring + tiny non-intrusive status dot
 * - Zero per-frame allocations in `onDraw()`, throttled to ~30fps, auto-pauses whenever hidden
 */
class SolStarPetFloatingView(context: Context) : View(context) {

    private var petState: StarPetState = StarPetState()
    private var phase: Float = 0f
    private var lastInvalidateUptimeMs: Long = 0L
    private var bounceStartUptimeMs: Long = 0L

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Pre-allocated geometry & bitmap decode buffers (zero allocations in onDraw!)
    private val primaryPath = AndroidPath()
    private val secondaryPath = AndroidPath()
    private val detailPath = AndroidPath()
    private val tailPath = AndroidPath()
    private val rect = RectF()
    private val arcRect = RectF()
    private val dstRect = RectF()
    private val decodeOptions = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = 2
    }

    // Decoded 3D studio WebP bitmap cache (max 8 entries across all 4 skins & mood poses)
    private val bitmapCache = HashMap<Int, Bitmap?>(8)

    // Cached shaders rebuilt only on size/skin/theme change
    private var cachedSkin: StarPetSkin? = null
    private var cachedW: Int = -1
    private var cachedH: Int = -1
    private var cachedNight: Boolean? = null
    private var cachedHeadShader: RadialGradient? = null
    private var cachedTailShader: LinearGradient? = null
    private var cachedShadowShader: RadialGradient? = null

    private var activeMotion: Boolean = false
    private var pulseScheduled: Boolean = false
    private var lastTickUptimeMs: Long = 0L

    private val pulseTicker = object : Runnable {
        override fun run() {
            pulseScheduled = false
            if (!shouldRunPulseLoop()) {
                if (phase != 0f) {
                    phase = 0f
                    invalidate()
                }
                return
            }
            val now = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
            val dtMs = if (lastTickUptimeMs > 0L) (now - lastTickUptimeMs).coerceIn(16L, 120L) else FRAME_THROTTLE_MS
            lastTickUptimeMs = now
            phase = (phase + dtMs.toFloat() / PULSE_PERIOD_MS.toFloat()) % 1f
            invalidate()
            if (shouldRunPulseLoop()) {
                pulseScheduled = true
                postDelayed(this, FRAME_THROTTLE_MS)
            } else if (phase != 0f) {
                phase = 0f
                invalidate()
            }
        }
    }

    /**
     * Enables smooth breathing animation only while Sol is actively working, listening, or expanded.
     * When idle on the screen edge, drops to 0 FPS / 0 Choreographer wakeups / 0% RenderThread CPU.
     */
    fun setActiveMotion(active: Boolean) {
        if (activeMotion == active) return
        activeMotion = active
        syncPulseState()
    }

    fun bind(state: StarPetState) {
        val prev = petState
        val changed = prev != state
        val shouldBounce = state.skin != prev.skin ||
            (state.lastInteractionMs > 0L && state.lastInteractionMs != prev.lastInteractionMs) ||
            (state.mood != prev.mood && (state.mood == StarPetMood.HAPPY || state.mood == StarPetMood.CELEBRATING))
        petState = state
        if (shouldBounce) {
            bounceStartUptimeMs = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
        }
        if (changed) {
            lastInvalidateUptimeMs = 0L
            invalidate()
        }
        syncPulseState()
    }

    private fun resolveCachedBitmap(@DrawableRes resId: Int): Bitmap? {
        if (bitmapCache.containsKey(resId)) {
            val cached = bitmapCache[resId]
            if (cached == null || !cached.isRecycled) return cached
        }
        val decoded = runCatching {
            val res = resources ?: return@runCatching null
            BitmapFactory.decodeResource(res, resId, decodeOptions)
                ?: BitmapFactory.decodeResource(res, resId)
        }.getOrNull()
        bitmapCache[resId] = decoded
        return decoded
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncPulseState()
    }

    override fun onDetachedFromWindow() {
        stopPulse()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncPulseState()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncPulseState()
    }

    private fun isBounceActive(): Boolean {
        val start = bounceStartUptimeMs
        if (start <= 0L) return false
        val elapsed = runCatching { SystemClock.uptimeMillis() - start }.getOrDefault(BOUNCE_DURATION_MS + 1L)
        if (elapsed in 0L..BOUNCE_DURATION_MS) return true
        bounceStartUptimeMs = 0L
        return false
    }

    private fun shouldRunPulseLoop(): Boolean {
        if (!isAttachedToWindow || !isShown || visibility != VISIBLE || windowVisibility != VISIBLE) {
            return false
        }
        if (activeMotion || isBounceActive()) return true
        val mood = petState.mood
        return petState.voiceAmplitude > 0.04f ||
            mood == StarPetMood.WORKING ||
            mood == StarPetMood.LISTENING ||
            mood == StarPetMood.CELEBRATING ||
            petState.runningGoalsCount > 0 ||
            petState.isFocusing(System.currentTimeMillis())
    }

    private fun syncPulseState() {
        if (shouldRunPulseLoop()) startPulseIfNeeded() else stopPulse()
    }

    private fun startPulseIfNeeded() {
        if (pulseScheduled) return
        lastTickUptimeMs = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
        pulseScheduled = true
        postDelayed(pulseTicker, FRAME_THROTTLE_MS)
    }

    private fun stopPulse() {
        if (pulseScheduled) {
            removeCallbacks(pulseTicker)
            pulseScheduled = false
        }
        lastTickUptimeMs = 0L
        if (phase != 0f && !isBounceActive()) {
            phase = 0f
            invalidate()
        }
    }

    private fun ensureShaderCache(w: Int, h: Int, skin: StarPetSkin, isNight: Boolean) {
        if (cachedSkin == skin && cachedW == w && cachedH == h && cachedNight == isNight && cachedHeadShader != null) {
            return
        }
        cachedSkin = skin
        cachedW = w
        cachedH = h
        cachedNight = isNight
        val cx = w * 0.5f
        val cy = h * 0.52f
        val r = minOf(w, h) * 0.36f
        cachedHeadShader = RadialGradient(
            cx - r * 0.18f,
            cy - r * 0.25f,
            r * 1.25f,
            intArrayOf(skin.starTopHex.toInt(), skin.starMidHex.toInt(), skin.starDeepHex.toInt()),
            GRADIENT_STOPS,
            Shader.TileMode.CLAMP,
        )
        cachedTailShader = LinearGradient(
            cx,
            cy + r * 0.6f,
            cx + r,
            cy - r * 0.4f,
            intArrayOf(skin.secondaryGlowHex.toInt(), skin.accentHex.toInt(), skin.starTopHex.toInt()),
            GRADIENT_STOPS,
            Shader.TileMode.CLAMP,
        )
        val shadowColor = if (isNight) 0x7004060D else 0x42151C30
        val shadowMid = if (isNight) 0x3004060D else 0x1E151C30
        cachedShadowShader = RadialGradient(
            cx,
            h * 0.87f,
            minOf(w, h) * 0.31f,
            intArrayOf(shadowColor, shadowMid, AndroidColor.TRANSPARENT),
            GRADIENT_STOPS,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 2 || h <= 2) return

        val skin = petState.skin
        val mood = petState.mood
        val voice = petState.voiceAmplitude.coerceIn(0f, 1f)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        ensureShaderCache(w, h, skin, isNight)

        val minDim = minOf(w, h).toFloat()
        val cx = w * 0.5f
        val cy = h * 0.51f
        val r = minDim * 0.34f
        val wave = (phase * TWO_PI).toFloat()
        val breath = (sin(wave) * 0.5f + 0.5f)
        val swayDeg = sin(wave) * (if (mood == StarPetMood.SLEEPING) 1.6f else 4.0f)

        // Pixar squash-and-stretch impulse on interaction / mood celebration
        var bounceScaleX = 1f
        var bounceScaleY = 1f
        var bounceLiftFrac = 0f
        if (bounceStartUptimeMs > 0L) {
            val elapsed = runCatching { SystemClock.uptimeMillis() - bounceStartUptimeMs }.getOrDefault(BOUNCE_DURATION_MS + 1L)
            if (elapsed in 0L..BOUNCE_DURATION_MS) {
                val t = elapsed.toFloat() / BOUNCE_DURATION_MS.toFloat()
                when {
                    t < 0.26f -> {
                        val k = t / 0.26f
                        bounceScaleX = 1f + 0.14f * k
                        bounceScaleY = 1f - 0.12f * k
                        bounceLiftFrac = -0.08f * k
                    }
                    t < 0.62f -> {
                        val k = (t - 0.26f) / 0.36f
                        bounceScaleX = 1.14f - 0.20f * k
                        bounceScaleY = 0.88f + 0.19f * k
                        bounceLiftFrac = -0.08f + 0.58f * k
                    }
                    else -> {
                        val k = (t - 0.62f) / 0.38f
                        bounceScaleX = 0.94f + 0.06f * k
                        bounceScaleY = 1.07f - 0.07f * k
                        bounceLiftFrac = 0.50f * (1f - k)
                    }
                }
            } else {
                bounceStartUptimeMs = 0L
            }
        }

        val hoverAmp = when (mood) {
            StarPetMood.SLEEPING -> 0.012f
            StarPetMood.WORKING, StarPetMood.CELEBRATING -> 0.042f
            else -> if (skin == StarPetSkin.LUMINA_JELLY) 0.046f else 0.028f
        }
        val bobY = -h * (hoverAmp * breath + 0.032f * voice + 0.055f * bounceLiftFrac)
        val liftFrac = ((breath * 0.55f + voice * 0.30f + bounceLiftFrac * 0.45f)).coerceIn(0f, 1f)
        val scaleX = (1f + 0.010f * breath - 0.015f * voice) * bounceScaleX
        val scaleY = (1f + 0.026f * breath + 0.036f * voice) * bounceScaleY

        val nowMs = System.currentTimeMillis()
        val needsApproval = mood == StarPetMood.NEEDS_APPROVAL || mood == StarPetMood.WAITING || petState.hasPendingApproval
        val isRunning = mood == StarPetMood.WORKING || petState.runningGoalsCount > 0 || petState.isFocusing(nowMs)

        // 0. Soft breathing ambient ring, voice ripple, or focus progress arc
        val inset = minDim * 0.05f
        arcRect.set(inset, inset, w - inset, h - inset)
        if (petState.isFocusing(nowMs)) {
            strokePaint.strokeWidth = minDim * 0.052f
            strokePaint.color = COLOR_FOCUS_TRACK
            canvas.drawOval(arcRect, strokePaint)
            val remFrac = (1f - petState.focusProgress(nowMs)).coerceIn(0.05f, 1f)
            val alpha = (175 + (70f * breath).toInt()).coerceIn(0, 255)
            strokePaint.color = (COLOR_FOCUS_RING and 0x00FFFFFF) or (alpha shl 24)
            canvas.drawArc(arcRect, -90f, 360f * remFrac, false, strokePaint)
        } else {
            val ringBase = if (needsApproval) COLOR_AMBER else skin.accentHex.toInt()
            val ringAlpha = ((if (isRunning || needsApproval) 95f else 46f) + 60f * breath + 80f * voice).toInt().coerceIn(26, 220)
            strokePaint.strokeWidth = minDim * 0.038f
            strokePaint.color = (ringBase and 0x00FFFFFF) or (ringAlpha shl 24)
            canvas.drawOval(arcRect, strokePaint)
        }

        // Voice-RMS acoustic ripple behind 3D pet
        if (voice > 0.06f || mood == StarPetMood.LISTENING) {
            val ripR = minDim * (0.32f + 0.16f * phase)
            val ripAlpha = ((1f - phase) * (95f + 135f * voice)).toInt().coerceIn(0, 220)
            strokePaint.strokeWidth = minDim * 0.024f
            strokePaint.color = (skin.accentHex.toInt() and 0x00FFFFFF) or (ripAlpha shl 24)
            canvas.drawCircle(cx, cy, ripR, strokePaint)
        }

        // 1. Dynamic soft feathered 3D ground contact shadow under the pet's feet
        val shadowCy = h * 0.87f
        val shadowScale = (1f - 0.22f * liftFrac).coerceIn(0.68f, 1.05f)
        shadowPaint.shader = cachedShadowShader
        shadowPaint.alpha = (255f * (1f - 0.34f * liftFrac)).toInt().coerceIn(85, 255)
        canvas.save()
        canvas.scale(shadowScale, 0.28f * shadowScale, cx, shadowCy)
        canvas.drawCircle(cx, shadowCy, minDim * 0.31f, shadowPaint)
        canvas.restore()

        // 2. Render crisp 3D Studio WebP Bitmap (with live mood-pose switching & squash-and-stretch),
        //    gracefully falling back to vector mascot rendering in pure-JVM tests when decode returns null
        val resId = resolvePet3dDrawableRes(skin, mood)
        val sprite = resolveCachedBitmap(resId)

        canvas.save()
        canvas.translate(0f, bobY)
        val pivotY = h * 0.78f
        canvas.rotate(swayDeg, cx, pivotY)
        canvas.scale(scaleX, scaleY, cx, pivotY)

        if (sprite != null && !sprite.isRecycled) {
            val padSide = minDim * 0.09f
            val padTop = minDim * 0.07f
            val padBottom = minDim * 0.12f
            val availW = (w - padSide * 2f).coerceAtLeast(1f)
            val availH = (h - padTop - padBottom).coerceAtLeast(1f)
            val aspect = sprite.width.toFloat() / sprite.height.coerceAtLeast(1).toFloat()
            val drawW: Float
            val drawH: Float
            if (availW / availH > aspect) {
                drawH = availH
                drawW = availH * aspect
            } else {
                drawW = availW
                drawH = availW / aspect
            }
            val left = cx - drawW * 0.5f
            val top = padTop + (availH - drawH) * 0.5f
            dstRect.set(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(sprite, null, dstRect, bitmapPaint)
        } else {
            when (skin) {
                StarPetSkin.SPIRIT_FOX -> drawNativeFox(canvas, cx, cy, r, mood, wave, breath, voice, isNight)
                StarPetSkin.CLOUD_CAPYBARA -> drawNativeCapybara(canvas, cx, cy, r, mood, wave, breath, voice, isNight)
                StarPetSkin.OBSIDIAN_CAT -> drawNativeCat(canvas, cx, cy, r, mood, wave, breath, voice, isNight)
                StarPetSkin.LUMINA_JELLY -> drawNativeJelly(canvas, cx, cy, r, mood, wave, breath, voice, isNight)
            }
        }

        canvas.restore()

        // 3. Tiny non-intrusive status dot at top-right (pulsing accent when running, warm amber when awaiting approval)
        if (needsApproval || isRunning) {
            val dotR = minDim * 0.095f
            val dotX = w - dotR * 1.45f
            val dotY = dotR * 1.45f
            val dotColor = if (needsApproval) COLOR_AMBER else skin.accentHex.toInt()
            val haloAlpha = (70 + (110f * breath).toInt()).coerceIn(40, 210)
            fillPaint.shader = null
            fillPaint.color = (dotColor and 0x00FFFFFF) or (haloAlpha shl 24)
            canvas.drawCircle(dotX, dotY, dotR * (1.35f + 0.30f * breath), fillPaint)
            fillPaint.color = dotColor
            canvas.drawCircle(dotX, dotY, dotR * 0.78f, fillPaint)
        }
    }

    private fun drawNativeFox(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mood: StarPetMood,
        wave: Float,
        breath: Float,
        voice: Float,
        isNight: Boolean,
    ) {
        val isSleeping = mood == StarPetMood.SLEEPING
        val sway = sin(wave) * r * (0.16f + 0.14f * voice)

        // Liquid-energy tail
        tailPath.reset()
        tailPath.moveTo(cx + r * 0.28f, cy + r * 0.70f)
        tailPath.cubicTo(cx + r * 1.04f, cy + r * 0.78f, cx + r * 1.18f + sway, cy + r * 0.16f, cx + r * 0.96f + sway, cy - r * 0.24f)
        tailPath.cubicTo(cx + r * 0.74f + sway * 0.5f, cy + r * 0.04f, cx + r * 0.70f, cy + r * 0.48f, cx + r * 0.18f, cy + r * 0.64f)
        tailPath.close()
        fillPaint.shader = cachedTailShader
        canvas.drawPath(tailPath, fillPaint)
        fillPaint.shader = null

        // Ears
        for (i in SIDE_DIRS.indices) {
            val s = SIDE_DIRS[i]
            val tipX = cx + s * r * (if (isSleeping) 0.96f else 0.66f)
            val tipY = cy - r * (if (isSleeping) 0.48f else 1.20f)
            secondaryPath.reset()
            secondaryPath.moveTo(cx + s * r * 0.20f, cy - r * 0.54f)
            secondaryPath.lineTo(tipX, tipY)
            secondaryPath.lineTo(cx + s * r * 0.66f, cy - r * 0.20f)
            secondaryPath.close()
            fillPaint.color = COLOR_FOX_INK
            canvas.drawPath(secondaryPath, fillPaint)

            detailPath.reset()
            detailPath.moveTo(cx + s * r * 0.28f, cy - r * 0.48f)
            detailPath.lineTo(cx + s * r * (if (isSleeping) 0.76f else 0.58f), cy - r * (if (isSleeping) 0.46f else 0.96f))
            detailPath.lineTo(cx + s * r * 0.56f, cy - r * 0.24f)
            detailPath.close()
            fillPaint.color = COLOR_FOX_CYAN
            canvas.drawPath(detailPath, fillPaint)
        }

        // Porcelain fox head
        primaryPath.reset()
        primaryPath.moveTo(cx, cy - r * 0.70f)
        primaryPath.cubicTo(cx + r * 0.58f, cy - r * 0.70f, cx + r * 0.88f, cy - r * 0.20f, cx + r * 0.82f, cy + r * 0.18f)
        primaryPath.cubicTo(cx + r * 0.74f, cy + r * 0.52f, cx + r * 0.34f, cy + r * 0.72f, cx, cy + r * 0.72f)
        primaryPath.cubicTo(cx - r * 0.34f, cy + r * 0.72f, cx - r * 0.74f, cy + r * 0.52f, cx - r * 0.82f, cy + r * 0.18f)
        primaryPath.cubicTo(cx - r * 0.88f, cy - r * 0.20f, cx - r * 0.58f, cy - r * 0.70f, cx, cy - r * 0.70f)
        primaryPath.close()
        fillPaint.color = COLOR_FOX_PORCELAIN
        canvas.drawPath(primaryPath, fillPaint)
        strokePaint.color = if (isNight) COLOR_FOX_RIM_DARK else COLOR_FOX_RIM_LIGHT
        strokePaint.strokeWidth = r * 0.055f
        canvas.drawPath(primaryPath, strokePaint)

        // Crescent forehead sigil
        strokePaint.color = COLOR_FOX_CYAN
        strokePaint.strokeWidth = r * (0.095f + 0.03f * voice)
        rect.set(cx - r * 0.16f, cy - r * 0.44f, cx + r * 0.16f, cy - r * 0.16f)
        canvas.drawArc(rect, 20f, 140f, false, strokePaint)

        // Eyes & expression
        drawNativeEyes(canvas, cx, cy + r * 0.04f, r * 0.31f, r * 0.125f, COLOR_FOX_INK, COLOR_FOX_CYAN, mood, breath, voice)
    }

    private fun drawNativeJelly(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mood: StarPetMood,
        wave: Float,
        breath: Float,
        voice: Float,
        isNight: Boolean,
    ) {
        val domeCy = cy - r * 0.10f
        val rimY = domeCy + r * 0.38f

        // 5 lightweight ribbon tentacles
        strokePaint.strokeWidth = r * 0.085f
        for (i in 0 until 5) {
            val frac = (i / 4f) - 0.5f
            val sx = cx + frac * r * 1.05f
            val off = i * 0.85f
            val sway = sin(wave + off) * r * (0.14f + 0.12f * voice)
            tailPath.reset()
            tailPath.moveTo(sx, rimY)
            tailPath.quadTo(sx + sway, rimY + r * 0.42f, sx - sway * 0.7f, rimY + r * 0.78f)
            strokePaint.color = if (i % 2 == 0) COLOR_JELLY_TEAL else COLOR_JELLY_VIOLET
            canvas.drawPath(tailPath, strokePaint)
        }

        // Translucent optical dome
        val dw = r * (0.98f + 0.04f * breath + 0.06f * voice)
        val dh = r * (0.86f - 0.02f * breath)
        primaryPath.reset()
        primaryPath.moveTo(cx - dw, rimY)
        primaryPath.cubicTo(cx - dw * 1.04f, domeCy - dh * 0.92f, cx + dw * 1.04f, domeCy - dh * 0.92f, cx + dw, rimY)
        primaryPath.quadTo(cx, rimY + r * 0.16f, cx - dw, rimY)
        primaryPath.close()
        fillPaint.shader = cachedHeadShader
        canvas.drawPath(primaryPath, fillPaint)
        fillPaint.shader = null
        strokePaint.color = if (isNight) COLOR_JELLY_TEAL else COLOR_JELLY_DEEP_STROKE
        strokePaint.strokeWidth = r * 0.052f
        canvas.drawPath(primaryPath, strokePaint)

        // Inner voice-reactive bioluminescent core
        fillPaint.color = (COLOR_JELLY_TEAL and 0x00FFFFFF) or ((110 + (110f * voice).toInt()).coerceIn(80, 235) shl 24)
        canvas.drawCircle(cx, domeCy - r * 0.14f, r * (0.28f + 0.14f * voice), fillPaint)

        drawNativeEyes(canvas, cx, domeCy + r * 0.08f, r * 0.28f, r * 0.115f, COLOR_JELLY_INK, AndroidColor.WHITE, mood, breath, voice)
    }

    private fun drawNativeCat(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mood: StarPetMood,
        wave: Float,
        breath: Float,
        voice: Float,
        isNight: Boolean,
    ) {
        val showCyan = mood == StarPetMood.WORKING || mood == StarPetMood.FOCUSING || mood == StarPetMood.LISTENING
        val eyeCol = if (showCyan) COLOR_CAT_CYAN else COLOR_CAT_AMBER

        // Curled tail
        val swish = sin(wave) * r * 0.14f
        tailPath.reset()
        tailPath.moveTo(cx + r * 0.35f, cy + r * 0.72f)
        tailPath.quadTo(cx + r * 1.05f + swish, cy + r * 0.56f, cx + r * 0.90f + swish, cy + r * 0.08f)
        strokePaint.color = COLOR_CAT_MID
        strokePaint.strokeWidth = r * 0.16f
        canvas.drawPath(tailPath, strokePaint)
        fillPaint.shader = null
        fillPaint.color = eyeCol
        canvas.drawCircle(cx + r * 0.90f + swish, cy + r * 0.08f, r * 0.075f, fillPaint)

        // Triangular ears
        for (i in SIDE_DIRS.indices) {
            val s = SIDE_DIRS[i]
            secondaryPath.reset()
            secondaryPath.moveTo(cx + s * r * 0.22f, cy - r * 0.56f)
            secondaryPath.lineTo(cx + s * r * 0.70f, cy - r * 1.06f)
            secondaryPath.lineTo(cx + s * r * 0.78f, cy - r * 0.14f)
            secondaryPath.close()
            fillPaint.color = COLOR_CAT_MID
            canvas.drawPath(secondaryPath, fillPaint)
            detailPath.reset()
            detailPath.moveTo(cx + s * r * 0.32f, cy - r * 0.50f)
            detailPath.lineTo(cx + s * r * 0.62f, cy - r * 0.88f)
            detailPath.lineTo(cx + s * r * 0.66f, cy - r * 0.24f)
            detailPath.close()
            fillPaint.color = (eyeCol and 0x00FFFFFF) or 0x99000000.toInt()
            canvas.drawPath(detailPath, fillPaint)
        }

        // Obsidian head
        fillPaint.shader = cachedHeadShader
        canvas.drawCircle(cx, cy + r * 0.02f, r * 0.76f, fillPaint)
        fillPaint.shader = null
        strokePaint.color = if (isNight) COLOR_CAT_RIM_DARK else COLOR_CAT_RIM_LIGHT
        strokePaint.strokeWidth = r * 0.052f
        canvas.drawCircle(cx, cy + r * 0.02f, r * 0.76f, strokePaint)

        // Luminous amber/cyan eyes
        drawNativeEyes(canvas, cx, cy + r * 0.02f, r * 0.32f, r * 0.14f, eyeCol, COLOR_CAT_DEEP, mood, breath, voice)
    }

    private fun drawNativeCapybara(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        mood: StarPetMood,
        wave: Float,
        breath: Float,
        voice: Float,
        isNight: Boolean,
    ) {
        // Rounded plush caramel ears
        fillPaint.shader = null
        fillPaint.color = COLOR_CAPYBARA_EAR
        for (i in SIDE_DIRS.indices) {
            val s = SIDE_DIRS[i]
            canvas.drawCircle(cx + s * r * 0.56f, cy - r * 0.50f, r * 0.22f, fillPaint)
        }

        // Cozy caramel loaf body/head
        fillPaint.shader = cachedHeadShader
        rect.set(cx - r * 0.86f, cy - r * 0.66f, cx + r * 0.86f, cy + r * 0.78f)
        canvas.drawRoundRect(rect, r * 0.62f, r * 0.62f, fillPaint)
        fillPaint.shader = null
        strokePaint.color = if (isNight) COLOR_CAPYBARA_RIM_DARK else COLOR_CAPYBARA_RIM_LIGHT
        strokePaint.strokeWidth = r * 0.048f
        canvas.drawRoundRect(rect, r * 0.62f, r * 0.62f, strokePaint)

        // Glowing amber star crystal perched on head
        val starY = cy - r * (0.78f + 0.04f * breath)
        fillPaint.color = COLOR_CAPYBARA_STAR
        canvas.drawCircle(cx, starY, r * (0.16f + 0.03f * voice), fillPaint)

        // Soft snout & zen expression
        fillPaint.color = COLOR_CAPYBARA_SNOUT
        rect.set(cx - r * 0.30f, cy + r * 0.10f, cx + r * 0.30f, cy + r * 0.44f)
        canvas.drawOval(rect, fillPaint)

        drawNativeEyes(canvas, cx, cy - r * 0.06f, r * 0.34f, r * 0.11f, COLOR_CAPYBARA_INK, COLOR_CAPYBARA_STAR, mood, breath, voice)
    }

    private fun drawNativeEyes(
        canvas: Canvas,
        cx: Float,
        eyeY: Float,
        eyeDx: Float,
        eyeR: Float,
        primaryColor: Int,
        glintColor: Int,
        mood: StarPetMood,
        breath: Float,
        voice: Float,
    ) {
        val blinking = phase in 0.91f..0.96f
        when (mood) {
            StarPetMood.HAPPY, StarPetMood.CELEBRATING -> {
                strokePaint.color = primaryColor
                strokePaint.strokeWidth = eyeR * 0.62f
                rect.set(cx - eyeDx - eyeR, eyeY - eyeR * 0.5f, cx - eyeDx + eyeR, eyeY + eyeR)
                canvas.drawArc(rect, 200f, 140f, false, strokePaint)
                rect.set(cx + eyeDx - eyeR, eyeY - eyeR * 0.5f, cx + eyeDx + eyeR, eyeY + eyeR)
                canvas.drawArc(rect, 200f, 140f, false, strokePaint)
            }
            StarPetMood.SLEEPING -> {
                strokePaint.color = primaryColor
                strokePaint.strokeWidth = eyeR * 0.55f
                rect.set(cx - eyeDx - eyeR, eyeY - eyeR * 0.3f, cx - eyeDx + eyeR, eyeY + eyeR * 0.9f)
                canvas.drawArc(rect, 20f, 140f, false, strokePaint)
                rect.set(cx + eyeDx - eyeR, eyeY - eyeR * 0.3f, cx + eyeDx + eyeR, eyeY + eyeR * 0.9f)
                canvas.drawArc(rect, 20f, 140f, false, strokePaint)
            }
            else -> {
                val sy = if (blinking) 0.18f else 1f
                fillPaint.shader = null
                for (i in SIDE_DIRS.indices) {
                    val ex = cx + SIDE_DIRS[i] * eyeDx
                    fillPaint.color = primaryColor
                    rect.set(ex - eyeR, eyeY - eyeR * sy, ex + eyeR, eyeY + eyeR * sy)
                    canvas.drawOval(rect, fillPaint)
                    if (!blinking) {
                        fillPaint.color = glintColor
                        canvas.drawCircle(ex - eyeR * 0.24f, eyeY - eyeR * 0.24f, eyeR * 0.38f, fillPaint)
                    }
                }
                if (voice > 0.12f || mood == StarPetMood.LISTENING) {
                    fillPaint.color = primaryColor
                    canvas.drawCircle(cx, eyeY + eyeR * 2.0f, eyeR * (0.42f + 0.45f * voice), fillPaint)
                }
            }
        }
    }

    private companion object {
        const val FRAME_THROTTLE_MS = 33L
        const val PULSE_PERIOD_MS = 3_400L
        const val BOUNCE_DURATION_MS = 520L
        const val TWO_PI = 2.0 * PI

        val SIDE_DIRS = floatArrayOf(-1f, 1f)
        val GRADIENT_STOPS = floatArrayOf(0f, 0.55f, 1f)

        const val COLOR_FOCUS_RING = 0xFF3E8BFF.toInt()
        const val COLOR_FOCUS_TRACK = 0x333E8BFF
        const val COLOR_AMBER = 0xFFF5A524.toInt()

        const val COLOR_FOX_PORCELAIN = 0xFFFFFDF8.toInt()
        const val COLOR_FOX_INK = 0xFF232948.toInt()
        const val COLOR_FOX_CYAN = 0xFF5CE1FF.toInt()
        const val COLOR_FOX_RIM_LIGHT = 0x3D232948
        const val COLOR_FOX_RIM_DARK = 0x6699C2FF

        const val COLOR_JELLY_TEAL = 0xFF6EF5E5.toInt()
        const val COLOR_JELLY_VIOLET = 0xFFA68BFF.toInt()
        const val COLOR_JELLY_DEEP_STROKE = 0x664763E8
        const val COLOR_JELLY_INK = 0xFF1F2B52.toInt()

        const val COLOR_CAT_MID = 0xFF232739.toInt()
        const val COLOR_CAT_DEEP = 0xFF131623.toInt()
        const val COLOR_CAT_AMBER = 0xFFFFC14D.toInt()
        const val COLOR_CAT_CYAN = 0xFF4CE6FF.toInt()
        const val COLOR_CAT_RIM_LIGHT = 0x556A749A
        const val COLOR_CAT_RIM_DARK = 0x888AA4FF.toInt()

        const val COLOR_CAPYBARA_EAR = 0xFFA86F3E.toInt()
        const val COLOR_CAPYBARA_SNOUT = 0xFFFFF2DB.toInt()
        const val COLOR_CAPYBARA_STAR = 0xFFFFC857.toInt()
        const val COLOR_CAPYBARA_INK = 0xFF472C1A.toInt()
        const val COLOR_CAPYBARA_RIM_LIGHT = 0x446B4628
        const val COLOR_CAPYBARA_RIM_DARK = 0x77FFE0A3
    }
}

/**
 * **Sol Next v9.6.0 — Floating Click-to-Expand Companion & Inline Mini Cockpit (Compose)**
 *
 * - **Collapsed**: Ultra-clean, zero-clutter floating mascot (`56.dp`–`64.dp`) with soft breathing
 *   ambient ring, tiny non-intrusive status dot (pulsing accent when running a task, warm amber when
 *   awaiting user approval), and brief auto-fading proactive bubble.
 * - **Expanded**: Sleek translucent glass capsule expanding smoothly right beside the mascot without
 *   a jarring full-screen takeover — showing current task/approval banner, 1-line quick text input,
 *   1-tap voice button, and `打开完整灵宠中控`.
 */
@Composable
fun SolStarPetFloatingCompanion(
    store: SolStarPetStore,
    isDark: Boolean,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 60.dp,
    expandToStart: Boolean = true,
    onLaunchVoice: () -> Unit = {},
    onOpenFullControl: () -> Unit = {},
    onSubmitExternalPrompt: ((String) -> Unit)? = null,
) {
    val state by store.state.collectAsState()
    val palette = rememberOrbitPalette(isDark)
    val reduceMotion = SolTheme.reduceMotion

    var expanded by remember { mutableStateOf(false) }
    var promptDraft by remember { mutableStateOf("") }
    var bubbleVisible by remember { mutableStateOf(false) }

    // Brief auto-fading proactive bubble when collapsed
    LaunchedEffect(state.proactiveBubble, state.proactiveBubbleAtMs, expanded) {
        if (!expanded && state.proactiveBubble.isNotBlank()) {
            bubbleVisible = true
            delay(4_500L)
            bubbleVisible = false
        } else {
            bubbleVisible = false
        }
    }

    val pulseAlpha: Float = if (reduceMotion) {
        0.7f
    } else {
        val inf = rememberInfiniteTransition(label = "floatingStatusPulse")
        val anim by inf.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(
                tween(1_500, easing = FastOutSlowInEasing),
                RepeatMode.Reverse,
            ),
            label = "dotPulse",
        )
        anim
    }

    val needsApproval = state.hasPendingApproval || state.mood == StarPetMood.NEEDS_APPROVAL || state.mood == StarPetMood.WAITING
    val isRunning = state.runningGoalsCount > 0 || state.isFocusActive || state.mood == StarPetMood.WORKING
    val statusDotColor = when {
        needsApproval -> Color(0xFFF5A524)
        isRunning -> palette.blue
        else -> Color.Transparent
    }

    val submitQuick = {
        val text = promptDraft.trim()
        if (text.isNotEmpty()) {
            promptDraft = ""
            store.submitQuickPrompt(text)
            onSubmitExternalPrompt?.invoke(text)
        }
    }

    Column(
        modifier = modifier,
        horizontalAlignment = if (expandToStart) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Auto-fading proactive bubble above the collapsed floating companion
        AnimatedVisibility(
            visible = bubbleVisible && !expanded,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(260)),
        ) {
            Surface(
                onClick = { expanded = true },
                shape = RoundedCornerShape(16.dp),
                color = palette.surface.copy(alpha = if (isDark) 0.92f else 0.96f),
                border = BorderStroke(0.75.dp, if (needsApproval) Color(0x66F5A524) else palette.border),
                shadowElevation = 6.dp,
                modifier = Modifier.widthIn(max = 228.dp),
            ) {
                Text(
                    text = state.proactiveBubble,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (expandToStart) {
                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn(tween(180)) + expandHorizontally(
                        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                        expandFrom = Alignment.End,
                    ),
                    exit = fadeOut(tween(150)) + shrinkHorizontally(shrinkTowards = Alignment.End),
                ) {
                    InlineMiniCockpitCapsule(
                        state = state,
                        store = store,
                        isDark = isDark,
                        promptDraft = promptDraft,
                        onPromptChange = { promptDraft = it },
                        onSubmit = submitQuick,
                        onLaunchVoice = {
                            expanded = false
                            onLaunchVoice()
                        },
                        onOpenFullControl = {
                            expanded = false
                            onOpenFullControl()
                        },
                    )
                }
            }

            // Ultra-clean collapsed floating mascot with breathing ambient ring & tiny status dot
            val clampedSize = avatarSize.coerceIn(56.dp, 64.dp)
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(clampedSize + 8.dp)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = { expanded = !expanded },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // Soft breathing ambient ring
                Box(
                    modifier = Modifier
                        .size(clampedSize + 4.dp)
                        .clip(CircleShape)
                        .background(
                            if (isDark) Color(0xCC1B1D28) else Color(0xECFFFFFF),
                        )
                        .border(
                            width = if (needsApproval || isRunning) 1.4.dp else 0.9.dp,
                            color = when {
                                needsApproval -> Color(0xFFF5A524).copy(alpha = pulseAlpha)
                                isRunning -> palette.blue.copy(alpha = pulseAlpha)
                                else -> palette.border
                            },
                            shape = CircleShape,
                        )
                        .shadow(elevation = if (expanded) 10.dp else 6.dp, shape = CircleShape, clip = false),
                )

                SolStarPetAvatar(
                    state = state,
                    size = clampedSize,
                    voiceLevel = state.voiceAmplitude,
                )

                // Tiny non-intrusive status dot (pulsing accent when running, warm amber when awaiting approval)
                if (statusDotColor != Color.Transparent) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 4.dp, end = 4.dp)
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusDotColor.copy(alpha = pulseAlpha))
                            .border(1.5.dp, if (isDark) Color(0xFF171822) else Color.White, CircleShape),
                    )
                }
            }

            if (!expandToStart) {
                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn(tween(180)) + expandHorizontally(
                        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                        expandFrom = Alignment.Start,
                    ),
                    exit = fadeOut(tween(150)) + shrinkHorizontally(shrinkTowards = Alignment.Start),
                ) {
                    InlineMiniCockpitCapsule(
                        state = state,
                        store = store,
                        isDark = isDark,
                        promptDraft = promptDraft,
                        onPromptChange = { promptDraft = it },
                        onSubmit = submitQuick,
                        onLaunchVoice = {
                            expanded = false
                            onLaunchVoice()
                        },
                        onOpenFullControl = {
                            expanded = false
                            onOpenFullControl()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineMiniCockpitCapsule(
    state: StarPetState,
    store: SolStarPetStore,
    isDark: Boolean,
    promptDraft: String,
    onPromptChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onLaunchVoice: () -> Unit,
    onOpenFullControl: () -> Unit,
) {
    val palette = rememberOrbitPalette(isDark)
    val firstApproval = state.pendingApprovals.firstOrNull()
    val latestReply = state.quickMessages.lastOrNull { it.role != PetMessageRole.USER }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.surface.copy(alpha = if (isDark) 0.92f else 0.96f),
        border = BorderStroke(0.85.dp, if (firstApproval != null) Color(0x77F5A524) else palette.border),
        shadowElevation = 12.dp,
        modifier = Modifier.width(276.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            // Current task / approval banner
            if (firstApproval != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.amberSoft)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "待你确认 · ${firstApproval.actionTitle}",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.amber,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            onClick = { store.approveAction(firstApproval.id) },
                            shape = SolShapes.Pill,
                            color = palette.blue,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("批准执行"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlue,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                        Surface(
                            onClick = { store.rejectAction(firstApproval.id) },
                            shape = SolShapes.Pill,
                            color = palette.surface,
                            border = BorderStroke(0.7.dp, palette.border),
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("拒绝"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = state.liveHeroSubtitle(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (latestReply != null) {
                    Text(
                        text = latestReply.text,
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(palette.sheetBg)
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                    )
                }
            }

            // 1-line quick text input + 1-tap voice button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.composerBg)
                        .border(0.75.dp, palette.border, RoundedCornerShape(14.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (promptDraft.isEmpty()) {
                        Text(
                            text = "发条指令给${state.skin.shortNameZh}…",
                            style = SolType.Micro.copy(fontSize = 12.5.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = promptDraft,
                        onValueChange = { onPromptChange(it.take(120)) },
                        singleLine = true,
                        textStyle = SolType.Body.copy(fontSize = 12.5.sp, color = palette.ink),
                        cursorBrush = SolidColor(palette.blue),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (promptDraft.isNotBlank()) {
                    Surface(
                        onClick = onSubmit,
                        shape = CircleShape,
                        color = palette.blue,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("发"),
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlue,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                } else {
                    Surface(
                        onClick = onLaunchVoice,
                        shape = CircleShape,
                        color = palette.blueContainer,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("语音"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            // Quick action: 打开完整灵宠中控
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = state.name,
                    style = SolType.Micro.copy(fontSize = 11.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("打开完整灵宠中控 ›"),
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.blue,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .clickable(onClick = onOpenFullControl)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}
