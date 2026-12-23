/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.os

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.graphics.drawable.shapes.Shape
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Shared translucent rounded bubble drawable for live announcements and ink captions. */
class SolSkydiveBubble(density: Float, text: Paint) : ShapeDrawable(RectShape()) {
    companion object {
        const val TEXT_SIZE = 17f
        val typeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val unit = maxOf(density, text.textSize / TEXT_SIZE)
    val side = (12 * unit).roundToInt()
    val lineGap = (text.textSize * 19 / TEXT_SIZE).roundToInt() - text.getFontMetricsInt(null)
    private val vertical = (8 * unit).roundToInt()
    val top = vertical + Math.floorDiv(lineGap, 2)
    val bottom = 2 * vertical + lineGap - top
    var cornerRadius = 0f
        private set
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x26ffffff
    }

    init {
        paint.color = 0xf5111111.toInt()
        paint.setShadowLayer(8 * density, 0f, 4 * density, 0x40000000)
        setPadding(side, top, side, bottom)
    }

    fun fit(lines: Int, height: Int) {
        cornerRadius = if (lines == 1) height / 2f else minOf(24 * unit, height / 3f)
    }

    override fun onDraw(shape: Shape, canvas: Canvas, paint: Paint) {
        canvas.drawRoundRect(0f, 0f, shape.width, shape.height, cornerRadius, cornerRadius, paint)
        val r = cornerRadius + 0.5f
        canvas.drawRoundRect(-0.5f, -0.5f, shape.width + 0.5f, shape.height + 0.5f, r, r, outline)
    }
}

/**
 * Transparent non-touchable screen annotation layer supporting high-contrast rimmed freehand
 * pen strokes, circles, dots, and floating caption bubbles. Local to the focused window;
 * keeps no bitmap of the underlying application.
 */
class SolScreenInkOverlay @JvmOverloads constructor(
    context: Context,
    supersededMs: Long = SolInkMarks.DEFAULT_SUPERSEDED_MS,
    private val clock: () -> Long = SystemClock::uptimeMillis,
) : View(context) {

    companion object {
        private const val INK_BLUE = 0xff0088ff.toInt()

        fun parseInkColor(name: String): Int = when (name.trim().lowercase()) {
            "red" -> 0xffff383c.toInt()
            "orange" -> 0xffff8d28.toInt()
            "yellow" -> 0xffffcc00.toInt()
            "green" -> 0xff34c759.toInt()
            "cyan" -> 0xff00c0e8.toInt()
            "blue" -> INK_BLUE
            "purple" -> 0xffcb30e0.toInt()
            "pink" -> 0xffff2d55.toInt()
            "white" -> Color.WHITE
            "black" -> Color.BLACK
            "gray", "grey" -> 0xff8e8e93.toInt()
            "primary" -> 0xff272727.toInt()
            "secondary", "placeholder" -> 0xff808080.toInt()
            "tertiary" -> 0xffbdbdbd.toInt()
            "quaternary", "primaryfill", "separator" -> 0xffe6e6e6.toInt()
            "secondaryfill" -> 0xffebebeb.toInt()
            "tertiaryfill" -> 0xfff3f3f3.toInt()
            "quaternaryfill" -> 0xfff8f8f8.toInt()
            "accent" -> 0xff007aff.toInt()
            "link" -> 0xff0068da.toInt()
            else -> runCatching { Color.parseColor(name) or Color.BLACK }.getOrDefault(INK_BLUE)
        }
    }

    private val marks = SolInkMarks<(Canvas) -> Unit>(supersededMs)
    private val d = resources.displayMetrics.density
    private val safeTop = 44 * d
    private val expiry = Runnable { prune() }

    fun clear() {
        removeCallbacks(expiry)
        if (!marks.clear()) return
        invalidate()
    }

    internal fun prune() {
        val removed = marks.prune(clock())
        scheduleExpiry()
        if (removed) invalidate()
    }

    private fun scheduleExpiry() {
        removeCallbacks(expiry)
        val next = marks.nextExpiry() ?: return
        postDelayed(expiry, (next - clock()).coerceAtLeast(1L))
    }

    fun add(params: JSONObject, pictureWidth: Int, pictureHeight: Int): Boolean {
        if (width <= 0 || height <= safeTop || pictureWidth <= 0 || pictureHeight <= 0) return false
        val points = params.optJSONArray("xy") ?: return false
        if (points.length() !in 2..8192 || points.length() % 2 != 0) return false
        val pixels = FloatArray(points.length()) { index ->
            val horizontal = index % 2 == 0
            val bound = if (horizontal) pictureWidth else pictureHeight
            val position = points.getInt(index)
            if (position !in 0 until bound) return false
            position.toFloat() / bound * (if (horizontal) width else height)
        }
        val size = params.optDouble("size", 4.0).toFloat()
        if (!size.isFinite() || size <= 0f) return false
        val thickness = size.coerceIn(1f, 64f) * width / pictureWidth
        val text = params.optString("text")
        val name = params.optString("color", if (text.isEmpty()) "blue" else "white")
        val color = parseInkColor(name)
        val now = clock()
        if (text.isEmpty()) {
            val stroke = Path().apply {
                moveTo(pixels[0], pixels[1])
                for (i in 2 until pixels.size step 2) lineTo(pixels[i], pixels[i + 1])
            }
            if ((1 until pixels.size step 2).all { pixels[it] + thickness / 2 <= safeTop }) return false
            marks.addStroke(pen(stroke, pixels, color, thickness), now)
        } else {
            if (pixels.size != 2 || text.isBlank() || text.length > 8192) return false
            val (box, draw) = caption(text, pixels[0], pixels[1], color, thickness)
            marks.addCaption(draw, box, now)
        }
        scheduleExpiry()
        invalidate()
        return true
    }

    private fun pen(path: Path, xy: FloatArray, tint: Int, thickness: Float): (Canvas) -> Unit {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
            color = tint
            strokeWidth = thickness
        }
        val rim = Paint(paint).apply {
            color = if (Color.luminance(tint) > 0.55f) 0x99000000.toInt() else 0xcaffffff.toInt()
            strokeWidth += 1.5f * d
        }
        return { canvas ->
            if (xy.size == 2) {
                canvas.drawPoint(xy[0], xy[1], rim)
                canvas.drawPoint(xy[0], xy[1], paint)
            } else {
                canvas.drawPath(path, rim)
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun caption(
        text: String,
        x: Float,
        y: Float,
        tint: Int,
        sizePx: Float,
    ): Pair<SolInkMarks.Box, (Canvas) -> Unit> {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            typeface = SolSkydiveBubble.typeface
            textSize = sizePx.coerceIn(14 * d, 36 * d)
        }
        val bubble = SolSkydiveBubble(d, paint)
        val margin = (12 * d).roundToInt()
        val maxWrap = (width - 2 * margin - 2 * bubble.side).coerceAtLeast((64 * d).roundToInt())
        val desired = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceAtLeast(1)
        val wrap = desired.coerceAtMost(maxWrap)
        val lines = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
            .setIncludePad(false)
            .setLineSpacing(bubble.lineGap.toFloat(), 1f)
            .setMaxLines(8)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val w = wrap + 2 * bubble.side
        val h = lines.height + bubble.top + bubble.bottom
        val left = (x.roundToInt() - bubble.side).coerceAtMost(width - w - margin).coerceAtLeast(margin)
        val top = (y.roundToInt() - bubble.top).coerceAtMost(height - h - margin).coerceAtLeast(ceil(safeTop).toInt())
        bubble.fit(lines.lineCount, h)
        bubble.setBounds(left, top, left + w, top + h)
        return SolInkMarks.Box(left, top, left + w, top + h) to { canvas ->
            bubble.draw(canvas)
            canvas.save()
            canvas.translate((left + bubble.side).toFloat(), (top + bubble.top).toFloat())
            lines.draw(canvas)
            canvas.restore()
        }
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.clipRect(0f, safeTop, width.toFloat(), height.toFloat())
        marks.forEach { it(canvas) }
    }
}
