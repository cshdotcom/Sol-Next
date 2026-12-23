/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.os.ComplexTouchGeometry
import ai.sol.next.os.SolOsAccessibilityService
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * Multi-phase continuous touch & drag dispatcher for Official Skydive real-time mode.
 * Keeps a single active pointer held across separate `down`/`move`/`up` commands with a
 * safety expiry timer (`holdLimitMs`), and cleanly releases on user interruption.
 */
internal class SolSkydiveGesture(
    private val ax: SolOsAccessibilityService,
    private val screen: Rect,
    private val overlay: SolSkydiveOverlays,
    private val holdLimitMs: Long,
) {
    private val main = Handler(Looper.getMainLooper())
    private var held: Touch? = null
    private var lastId = 0L

    private inner class Touch(val id: Long, var x: Float, var y: Float) {
        var stroke = StrokeDescription(at(x, y), 0, 16, true)
        var pending = false
        var cancelled = false
        val expiry = Runnable { if (held === this) cancel() }

        fun send(done: (Boolean) -> Unit) {
            pending = true
            dispatch(stroke) { ok ->
                pending = false
                if (!ok) clear()
                if (cancelled && ok) release {}
                done(ok && !cancelled)
            }
        }

        fun clear() {
            main.removeCallbacks(expiry)
            if (held === this) held = null
        }

        fun release(done: (Boolean) -> Unit) {
            clear()
            dispatch(stroke.continueStroke(at(x, y), 0, 1, false), done)
        }
    }

    fun cancel(id: Long? = null) {
        if (id != null) {
            if (id < lastId) return
            lastId = id
        }
        val touch = held ?: return
        if (touch.cancelled) return
        touch.cancelled = true
        main.removeCallbacks(touch.expiry)
        if (!touch.pending) touch.release {}
    }

    private fun at(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    fun apply(method: String, p: JSONObject, width: Int, height: Int, done: (Boolean) -> Unit) {
        if (width <= 0 || height <= 0) return done(false)
        val sx = screen.width().toFloat() / width
        val sy = screen.height().toFloat() / height
        val x = p.optInt("x", p.optInt("from_x", -1)) * sx
        val y = p.optInt("y", p.optInt("from_y", -1)) * sy
        if (!screen.contains(x.toInt(), y.toInt())) return done(false)
        val phase = p.optString("phase")
        val id = p.optLong("gesture_id", -1L)
        val touch = held
        if (touch != null && (touch.pending || touch.cancelled || method != "drag" ||
                id != touch.id || id <= 0 || (phase != "move" && phase != "up"))
        ) return done(false)
        if (phase == "down" && id <= lastId) return done(false)
        overlay.point(x, y, method == "click" || phase == "down" || (method == "drag" && phase.isEmpty()))
        when (method) {
            "skydive_cursor" -> done(true)
            "click" -> {
                val hold = p.optString("mouse_button") == "right"
                val clicks = if (hold) 1 else p.optInt("clicks", 1)
                if (clicks !in 1..3) return done(false)
                // Schedule separate taps in one gesture so subsequent dispatches cannot cancel
                // the preceding tap. A long press is always one continuous stroke.
                val builder = GestureDescription.Builder()
                repeat(clicks) { index ->
                    builder.addStroke(StrokeDescription(at(x, y), index * 120L, if (hold) 600L else 45L))
                }
                dispatch(builder.build(), done)
            }
            "pinch" -> {
                val scale = p.optDouble("scale").toFloat()
                if (!scale.isFinite() || scale !in 0.25f..4f || scale == 1f) return done(false)
                val plan = ComplexTouchGeometry.buildPinchPlan(
                    x, y, screen.width(), screen.height(), scale, 320L,
                ) ?: return done(false)
                fun finger(points: List<ComplexTouchGeometry.TimedPoint>): StrokeDescription {
                    val path = at(points.first().x, points.first().y)
                    for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
                    return StrokeDescription(path, 0, 320L)
                }
                // One concurrent two-pointer gesture, centered on the requested target.
                dispatch(finger(plan.finger0), done, finger(plan.finger1))
            }
            "drag" -> when (phase) {
                "down" -> {
                    lastId = id
                    val next = Touch(id, x, y)
                    held = next
                    main.postDelayed(next.expiry, holdLimitMs)
                    next.send(done)
                }
                "move" -> {
                    if (touch == null) return done(false)
                    if (x == touch.x && y == touch.y) return done(true)
                    val path = at(touch.x, touch.y).apply { lineTo(x, y) }
                    touch.stroke = touch.stroke.continueStroke(path, 0, 32, true)
                    touch.x = x
                    touch.y = y
                    touch.send(done)
                }
                "up" -> if (touch != null && touch.x == x && touch.y == y) touch.release(done) else done(false)
                "" -> {
                    val endX = p.getInt("to_x") * sx
                    val endY = p.getInt("to_y") * sy
                    val path = at(x, y).apply { lineTo(endX, endY) }
                    overlay.point(endX, endY, false, 200L)
                    dispatch(StrokeDescription(path, 0, 200L), done)
                }
                else -> done(false)
            }
            else -> done(false)
        }
    }

    private fun dispatch(stroke: StrokeDescription, done: (Boolean) -> Unit) =
        dispatch(stroke, done, null)

    private fun dispatch(stroke: StrokeDescription, done: (Boolean) -> Unit, second: StrokeDescription?) {
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (second != null) builder.addStroke(second)
        dispatch(builder.build(), done)
    }

    private fun dispatch(gesture: GestureDescription, done: (Boolean) -> Unit) {
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) = done(true)
            override fun onCancelled(description: GestureDescription) = done(false)
        }
        val accepted = try {
            ax.dispatchGesture(gesture, callback, main)
        } catch (e: RuntimeException) {
            Log.w("SolSkydive", "Touch dispatch failed", e)
            false
        }
        if (!accepted) done(false)
    }
}
