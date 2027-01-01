// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bg.CliSingleInput
import ai.sol.next.bg.SharedFrameStream
import ai.sol.next.bg.SolTouchTimeline
import ai.sol.next.bg.SolVirtualDisplay
import android.app.Instrumentation
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Private virtual-display test only. The observation source is the actual captured bitmap.
 * The display produces the normal CLI and timed-touch packets and the real timeline plays
 * them. By default the last hop dispatches directly to this Presentation. The optional
 * system mode uses UiAutomation only for this private, focused emulator display.
 */
internal class SharedControlProbe(
    private val instrumentation: Instrumentation,
    private val dialog: Presentation,
    private val vd: SolVirtualDisplay,
    private val stream: SharedFrameStream,
    private val system: Boolean,
    private val animated: Boolean = false,
    private val dragMs: Long = 4000L,
) {
    private val adapter = if (system) "emulator_input_dispatcher" else "private_presentation"
    private val automation by lazy { checkNotNull(instrumentation.uiAutomation) }
    private enum class Ink(val argb: Int) {
        TARGET(0xfffa15cc.toInt()), ACCEPT(0xff12ed55.toInt()), CANCEL(0xff10ddff.toInt())
    }

    private class Board(context: Context, val expectedDisplay: Int?, hz: Int, val animated: Boolean) : View(context) {
        @Volatile var privateFocus = false
        @Volatile var terminal = false
        @Volatile var moveCount = 0
        init {
            isFocusableInTouchMode = true
            if (Build.VERSION.SDK_INT >= 35) requestedFrameRate = hz.toFloat()
        }
        // A private Presentation has no focused Activity on this emulator.
        // Require local view focus and the exact, visible test window. A touch
        // has its own explicit non-default display ID, unlike keyboard input.
        private fun updateTarget() {
            privateFocus = isAttachedToWindow && isFocused && isShown &&
                windowToken != null && width > 0 && height > 0 &&
                expectedDisplay != null && expectedDisplay > 0 && display?.displayId == expectedDisplay
        }
        override fun onFocusChanged(gain: Boolean, direction: Int, rect: android.graphics.Rect?) {
            super.onFocusChanged(gain, direction, rect)
            updateTarget()
        }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE) updateTarget() else privateFocus = false
        }
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            post { updateTarget() }
        }
        override fun onDetachedFromWindow() {
            privateFocus = false
            super.onDetachedFromWindow()
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var ink = Ink.TARGET
        private var x = 0f
        private var y = 0f
        private var dragging = false
        private var held = false
        private var dirty = false
        var positions: Random = Random.Default
        @Volatile var downs = 0
        @Volatile var ups = 0
        @Volatile var errorPx = 0f
        var signal = 0L
        var firstDraw = 0L
        var down = 0L
        var up = 0L
        var cancel = 0L
        var draws = 0
        var animationDraws = 0
        var batchedMoves = 0
        var duplicateTimes = 0
        private var lastMove = -1L
        val moves = ArrayList<Long>(1800)
        private val radius get() = minOf(width, height) * 0.078f

        fun showTarget(drag: Boolean) {
            terminal = false
            moveCount = 0
            held = false
            dragging = drag
            x = if (drag) 0.21f else positions.nextInt(18, 83) / 100f
            y = positions.nextInt(22, 79) / 100f
            ink = Ink.TARGET
            down = 0L
            up = 0L
            cancel = 0L
            firstDraw = 0L
            moves.clear()
            draws = 0
            animationDraws = 0
            batchedMoves = 0
            duplicateTimes = 0
            lastMove = -1L
            dirty = false
            signal = SystemClock.uptimeMillis()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (expectedDisplay != null) updateTarget()
            canvas.drawColor(0xff193857.toInt())
            if (signal == 0L) return
            if (firstDraw == 0L) firstDraw = SystemClock.uptimeMillis()
            paint.color = ink.argb
            canvas.drawCircle(x * width, y * height, radius, paint)
            // Separate continuous-video workload. The control target still
            // moves exclusively on accepted MotionEvents. Report both counts.
            if (animated && dragging && held) {
                val left = ((animationDraws++ * 17) % width).toFloat()
                paint.color = 0xffffb730.toInt()
                canvas.drawRect(left, height * .91f, left + width / 6f, height.toFloat(), paint)
                postInvalidateOnAnimation()
            }
            if (dirty) {
                draws++
                dirty = false
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (expectedDisplay != null && (display?.displayId != expectedDisplay || !privateFocus)) return false
            val now = SystemClock.uptimeMillis()
            fun offset() = kotlin.math.hypot(e.x - x * width, e.y - y * height)
            fun inside() = offset() < radius
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downs++
                    if (held || ink != Ink.TARGET || !inside()) return false
                    errorPx = offset()
                    held = true
                    requestUnbufferedDispatch(e)
                    down = now
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!held) return false
                    batchedMoves += e.historySize
                    if (e.eventTime == lastMove) duplicateTimes++
                    lastMove = e.eventTime
                    moves += now
                    moveCount = moves.size
                    if (dragging) {
                        x = e.x / width
                        dirty = true
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    ups++
                    if (!held) return false
                    if (!dragging) errorPx = maxOf(errorPx, offset())
                    held = false
                    up = now
                    terminal = true
                    if (if (dragging) e.x > width * 0.64f else inside()) {
                        x = e.x / width
                        ink = Ink.ACCEPT
                        invalidate()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (!held) return false
                    held = false
                    cancel = now
                    terminal = true
                    ink = Ink.CANCEL
                    invalidate()
                }
                else -> return false
            }
            return true
        }
    }

    private lateinit var board: Board
    private var revokeAfter = Int.MAX_VALUE
    private var revokedAt = 0L
    private val offset = IntArray(2)
    private var submitted = 0

    private fun sendToTestDisplay(origin: Long, action: Int, point: SolTouchTimeline.Point): Boolean {
        val id = vd.displayId
        if (!system || !BuildConfig.DEBUG || !Build.MODEL.startsWith("sdk_gphone") ||
            instrumentation.targetContext.packageName != "ai.sol.next.aurora" ||
            Build.VERSION.SDK_INT < 35 || id <= 0 || !board.privateFocus ||
            !dialog.isShowing || !dialog.display.isValid || dialog.display.displayId != id || vd.isSecureProtected ||
            Looper.myLooper() == Looper.getMainLooper()) return false
        val properties = MotionEvent.PointerProperties().apply {
            this.id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = point.x
            y = point.y
            size = 0.1f
            pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
        }
        val event = ai.sol.next.bg.obtainDisplayTouch(id, origin, SystemClock.uptimeMillis(), action, 1,
            arrayOf(properties), arrayOf(coords)) ?: return false
        return try {
            board.privateFocus && automation.injectInputEvent(event, false)
        } finally {
            event.recycle()
        }
    }

    // Called only by PrivateOutput's injectMultiTouch on this instrumentation thread.
    fun play(packet: IntArray, duration: Long): Boolean {
        if (duration == 0L && packet.contentEquals(intArrayOf(SolTouchTimeline.MAGIC))) return true
        val plan = SolTouchTimeline.decode(packet) ?: return false
        val path = plan.paths.singleOrNull() ?: return false
        if (path.end != duration || !dialog.display.isValid || dialog.display.displayId != vd.displayId) return false
        if (plan.rotation >= 0 && plan.rotation != dialog.display.rotation) return false
        var origin = 0L
        var revoked = false
        submitted = 0
        val played = ai.sol.next.bg.playDisplayTouch(android.os.Handler(Looper.getMainLooper()), plan,
            { !revoked && vd.aliveCached && !vd.isSecureProtected && dialog.display.isValid },
            hz = vd.sharedTargetHz,
        ) { frame ->
            val point = frame.fingers.single().point
            val action = when (frame.kind) {
                SolTouchTimeline.Kind.DOWN -> MotionEvent.ACTION_DOWN
                SolTouchTimeline.Kind.MOVE -> MotionEvent.ACTION_MOVE
                SolTouchTimeline.Kind.UP -> MotionEvent.ACTION_UP
                SolTouchTimeline.Kind.CANCEL -> MotionEvent.ACTION_CANCEL
            }
            var accepted = false
            if (system) {
                if (action == MotionEvent.ACTION_DOWN) origin = SystemClock.uptimeMillis()
                accepted = sendToTestDisplay(origin, action, point)
            } else instrumentation.runOnMainSync {
                if (!board.isAttachedToWindow || board.display?.displayId != vd.displayId) return@runOnMainSync
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) origin = now
                dialog.window!!.decorView.getLocationOnScreen(offset)
                val event = MotionEvent.obtain(origin, now, action, point.x - offset[0], point.y - offset[1], 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    accepted = dialog.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
            if (accepted && action == MotionEvent.ACTION_MOVE) submitted++
            if (!revoked && board.moveCount >= revokeAfter) {
                revoked = true
                revokedAt = SystemClock.uptimeMillis()
            }
            accepted
        }
        if (system) {
            val deadline = SystemClock.uptimeMillis() + 600L
            while (!board.terminal && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(1L)
            if (!board.terminal) return false
        }
        return played
    }

    private data class Seen(val x: Float, val y: Float, val epoch: Long, val observed: Long)

    // Sample the whole frame. No target coordinate or success state is read from the View.
    private fun detect(bitmap: Bitmap, ink: Ink, epoch: Long): Seen? {
        val stride = (minOf(bitmap.width, bitmap.height) / 32).coerceAtLeast(1)
        val row = IntArray(bitmap.width)
        var totalX = 0L
        var totalY = 0L
        var count = 0L
        for (y in stride / 2 until bitmap.height step stride) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in stride / 2 until bitmap.width step stride) {
                val rgb = row[x]
                if (abs((rgb and 255) - (ink.argb and 255)) > 30 ||
                    abs((rgb shr 8 and 255) - (ink.argb shr 8 and 255)) > 30 ||
                    abs((rgb shr 16 and 255) - (ink.argb shr 16 and 255)) > 30) continue
                totalX += x
                totalY += y
                count++
            }
        }
        if (count < 4L) return null
        return Seen(totalX.toFloat() / count / bitmap.width, totalY.toFloat() / count / bitmap.height,
            epoch, SystemClock.uptimeMillis())
    }

    private suspend fun observe(ink: Ink, after: Long): Seen {
        var cursor = after
        val deadline = SystemClock.uptimeMillis() + 1_500L
        while (SystemClock.uptimeMillis() < deadline) {
            if (stream.frameEpoch <= cursor) {
                stream.awaitUpdate(cursor, stream.lastUiUptimeMs, 150)
                continue
            }
            val found = vd.withTimedFrameSnapshot { bitmap, epoch, _ ->
                if (epoch <= cursor) return@withTimedFrameSnapshot null
                cursor = epoch
                detect(bitmap, ink, epoch)
            }
            if (found != null) return found
            if (cursor < stream.frameEpoch) SystemClock.sleep(1)
        }
        error("Timed out observing $ink after epoch $after, latest ${stream.frameEpoch}")
    }

    private suspend fun target(drag: Boolean): Seen {
        val epoch = stream.frameEpoch
        instrumentation.runOnMainSync { board.showTarget(drag) }
        return observe(Ink.TARGET, epoch)
    }

    private fun stats(name: String, values: List<Long>): String {
        val sorted = values.sorted()
        val n = sorted.size
        return "${name}_p50_ms=${sorted[(n-1)/2]} ${name}_p95_ms=${sorted[(n*95-1)/100]} ${name}_max_ms=${sorted.last()}"
    }

    private fun report(result: Bundle, name: String, value: String) {
        result.putString(name, value)
        Log.i("SolFpsProbe", "$name $value")
    }

    suspend fun run(trials: Int, result: Bundle, sustained: Boolean = false) {
        require(trials in 1..100)
        if (system) {
            check(BuildConfig.DEBUG && Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 35)
            check(instrumentation.targetContext.packageName == "ai.sol.next.aurora")
            check(vd.displayId > 0 && dialog.display.displayId == vd.displayId && dialog.display.isValid)
            checkNotNull(automation)
        }
        instrumentation.runOnMainSync {
            board = Board(dialog.context, if (system) vd.displayId else null, vd.sharedTargetHz, animated)
            if (system) dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            // Identical random sequence in sustained comparisons, fresh targets in short runs.
            if (sustained) board.positions = Random(0x5EED)
            dialog.setContentView(board)
            board.requestFocus()
        }
        if (system) {
            val deadline = SystemClock.uptimeMillis() + 2_000L
            while (!board.privateFocus && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10L)
            check(board.privateFocus) { "Private display has no focused test view, no system input sent" }
        }
        val detection = mutableListOf<Long>()
        val down = mutableListOf<Long>()
        val up = mutableListOf<Long>()
        val offsets = mutableListOf<Float>()
        val effect = mutableListOf<Long>()
        val visual = mutableListOf<Long>()
        val started = SystemClock.elapsedRealtime()
        var confirmed = 0
        var withinMinute = 0
        while (if (sustained) SystemClock.elapsedRealtime() - started < 60_000 else confirmed < trials) {
            val i = confirmed
            val seen = target(false)
            val outcome = vd.cliTapOnce((seen.x * 999).roundToInt(), (seen.y * 999).roundToInt(),
                true, vd.inputWidth, vd.inputHeight) { dialog.display.isValid && !vd.isSecureProtected }
            check(outcome == CliSingleInput.ACCEPTED && board.down > 0L && board.up >= board.down) {
                "Tap $i failed $outcome down=${board.down} up=${board.up}"
            }
            val ack = observe(Ink.ACCEPT, seen.epoch)
            check(abs(ack.x - seen.x) < 0.05f && abs(ack.y - seen.y) < 0.05f)
            check(board.downs == i + 1 && board.ups == i + 1 && board.cancel == 0L) {
                "Extra, missing or cancelled touch down=${board.downs} up=${board.ups} at $i"
            }
            offsets += board.errorPx
            detection += seen.observed - board.signal
            down += board.down - board.signal
            up += board.up - board.signal
            effect += ack.observed - board.signal
            visual += ack.observed - board.up
            confirmed++
            if (SystemClock.elapsedRealtime() - started <= 60_000) withinMinute++
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        offsets.sort()
        report(result, "precision", "width=${board.width} height=${board.height} downs=${board.downs} ups=${board.ups} " +
            "p50_px=${offsets[(confirmed - 1) / 2]} p95_px=${offsets[(confirmed * 95 - 1) / 100]} max_px=${offsets.last()}")
        report(result, "control", "adapter=$adapter trials=$confirmed elapsed_ms=$elapsed first_minute=$withinMinute " +
            listOf(stats("detect", detection), stats("down", down), stats("up", up),
                stats("effect", effect), stats("release_to_effect", visual)).joinToString(" "))
        swipe(result, false)
        swipe(result, true)
    }

    private suspend fun swipe(result: Bundle, cancel: Boolean) {
        val start = target(true)
        val y = (start.y * 999).roundToInt()
        revokeAfter = if (cancel) 12 else Int.MAX_VALUE
        require(dragMs in 2000L..SolTouchTimeline.MAX_DURATION_MS)
        val track = ai.sol.next.core.graph.MultiTouchTrack((start.x * 999).roundToInt(), y, 790, y, 0L, dragMs)
        val before = stream.frameEpoch
        val success = vd.injectTimedMultiTouchNorm(listOf(track))
        val completed = SystemClock.uptimeMillis()
        val moves = board.moves.toList()
        if (cancel) {
            check(!success && board.cancel > 0 && board.up == 0L && revokedAt > 0L)
            observe(Ink.CANCEL, start.epoch)
            SystemClock.sleep(100)
            check(board.moves.size == moves.size && board.up == 0L)
            report(result, "controlStop", "moves=${moves.size} cancel_ms=${board.cancel-revokedAt} late_moves=0 released=true")
            return
        }
        check(success && moves.size > 5 && board.up > board.down)
        val ack = observe(Ink.ACCEPT, start.epoch)
        check(ack.x > 0.64f) { "Swipe destination missing from feedback" }
        val duration = board.up - board.down
        val rate = moves.size * 1000.0 / duration
        val gaps = moves.zipWithNext { a, b -> b - a }
        val min = (board.down..(board.up - 1000L)).minOf { at ->
            moves.count { it >= at && it < at + 1000L }
        }
        report(result, "controlSwipe", "adapter=$adapter target_hz=${vd.sharedTargetHz} submitted=$submitted " +
            "moves=${moves.size} history=${board.batchedMoves} duplicate_ms=${board.duplicateTimes} " +
            "duration_ms=$duration move_hz=$rate min_moves=$min " +
            "redraws=${board.draws} animated=$animated animation_draws=${board.animationDraws} captures=${stream.frameEpoch-before} " +
            "completion_ms=${completed-board.down} ${stats("gap", gaps)}")
    }
}
