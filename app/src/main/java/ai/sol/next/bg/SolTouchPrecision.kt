/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 *
 * Magnetic accessibility tap-snap (`SolTapSnap`) and anti-fling decelerated swipe
 * (`SolAntiFlingSwipe`) adapted from Mika (https://github.com/wangzan101/mika),
 * licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.os.SolOsAccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure JVM magnetic tap-snap helper: when a raw visual coordinate lands slightly outside a button
 * on blank padding, snaps cleanly to the nearest clickable Accessibility node center within [radius].
 * If the point already lands inside a clickable node (or no node is nearby, e.g. game canvas),
 * returns `null` so exact coordinates pass through untouched.
 */
object SolTapSnap {

    data class Box(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
        fun encloses(other: Box): Boolean = left <= other.left && top <= other.top &&
            right >= other.right && bottom >= other.bottom
        fun center(): Pair<Int, Int> = ((left + right) / 2) to ((top + bottom) / 2)
        fun area(): Long = (right - left).toLong().coerceAtLeast(0L) * (bottom - top).toLong().coerceAtLeast(0L)
        fun distance(x: Int, y: Int): Double {
            val dx = maxOf(left - x, 0, x - (right - 1)).toDouble()
            val dy = maxOf(top - y, 0, y - (bottom - 1)).toDouble()
            return hypot(dx, dy)
        }
    }

    /** Returns snapped pixel center `(cx, cy)`, or `null` if exact `(x, y)` should be kept. */
    fun snap(x: Int, y: Int, targets: List<Box>, radius: Int): Pair<Int, Int>? {
        if (radius <= 0 || targets.isEmpty()) return null
        val leaves = preferLeafBoxes(targets)
        if (leaves.any { it.contains(x, y) }) return null
        var best: Box? = null
        var bestDist = Double.MAX_VALUE
        for (box in leaves) {
            val d = box.distance(x, y)
            if (d < bestDist) {
                bestDist = d
                best = box
            } else if (d == bestDist) best = null
        }
        return if (best != null && bestDist <= radius.toDouble()) best.center() else null
    }

    /** Default magnetic snap radius (~4.5% of screen width, clamped 28..56 px). */
    fun defaultRadiusPx(screenWidthPx: Int): Int =
        (screenWidthPx.coerceAtLeast(360) * 0.045f).roundToInt().coerceIn(28, 56)

    /**
     * Removes clickable wrappers that contain a smaller clickable leaf. Large wrappers are
     * common around WebView and Compose controls and snapping to them can redirect a near-miss
     * into an unrelated sibling. The operation is pure so it is covered by JVM tests.
     */
    internal fun preferLeafBoxes(targets: List<Box>): List<Box> {
        if (targets.size < 2) return targets
        val unique = targets.distinct()
        val leaves = unique.filter { outer ->
            !unique.any { inner ->
                inner != outer && outer.left <= inner.left && outer.top <= inner.top &&
                    outer.right >= inner.right && outer.bottom >= inner.bottom &&
                    inner.area() < outer.area()
            }
        }
        // If every node is a wrapper around the same child, keep the smallest candidate.
        return leaves.ifEmpty { unique.minByOrNull(Box::area)?.let(::listOf).orEmpty() }
    }

    /**
     * Collects visible clickable/editable/checkable bounds on [displayId] (<2ms) and snaps raw
     * normalized `(nx, ny)` in `0..999` if it barely missed an interactive control's edge.
     */
    fun snapNormalizedOnDisplay(
        displayId: Int,
        nx: Int,
        ny: Int,
        inputWidth: Int,
        inputHeight: Int,
    ): Pair<Int, Int> {
        val safeNx = nx.coerceIn(0, 999)
        val safeNy = ny.coerceIn(0, 999)
        if (inputWidth < 2 || inputHeight < 2) return safeNx to safeNy
        val a11y = SolOsAccessibilityService.instance ?: return safeNx to safeNy
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return safeNx to safeNy
        val px = ((safeNx / 999.0) * (inputWidth - 1)).roundToInt().coerceIn(0, inputWidth - 1)
        val py = ((safeNy / 999.0) * (inputHeight - 1)).roundToInt().coerceIn(0, inputHeight - 1)
        val boxes = collectClickableBoxes(a11y, displayId, inputWidth, inputHeight, px, py)
        val snappedPx = snap(px, py, boxes, defaultRadiusPx(inputWidth)) ?: return safeNx to safeNy
        val outNx = ((snappedPx.first * 999.0) / (inputWidth - 1)).roundToInt().coerceIn(0, 999)
        val outNy = ((snappedPx.second * 999.0) / (inputHeight - 1)).roundToInt().coerceIn(0, 999)
        return outNx to outNy
    }

    private fun collectClickableBoxes(
        a11y: SolOsAccessibilityService,
        displayId: Int,
        maxW: Int,
        maxH: Int,
        px: Int,
        py: Int,
    ): List<Box> {
        val windows = runCatching { a11y.windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
        if (windows.isEmpty()) return emptyList()
        val sorted = windows.sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                .thenByDescending { it.isActive }
                .thenByDescending { it.layer },
        )
        val out = ArrayList<Box>(48)
        val rect = Rect()
        val maxArea = (maxW.toLong() * maxH.toLong() * 45L) / 100L // skip full-screen containers
        var visited = 0
        for (win in sorted) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                win.type != AccessibilityWindowInfo.TYPE_SYSTEM
            ) continue
            win.getBoundsInScreen(rect)
            if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM && !rect.contains(px, py)) continue
            val root = runCatching { win.root }.getOrNull() ?: return emptyList()
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var sparseHit = false
            while (!sparseHit && stack.isNotEmpty() && visited < 380 && out.size < 96) {
                val node = stack.removeLast()
                visited++
                try {
                    if (!node.isVisibleToUser && node !== root) continue
                    // Accessibility trees for WebView, Flutter, games, and SurfaceView-backed
                    // video often expose synthetic full-screen clickable nodes. Their bounds are
                    // not reliable for magnetic snapping, so skip the surface and its subtree.
                    val className = node.className?.toString().orEmpty()
                    if (isSparseSurfaceClass(className)) {
                        node.getBoundsInScreen(rect)
                        sparseHit = rect.isEmpty || rect.contains(px, py)
                        continue
                    }
                    if (node.isVisibleToUser && node.isEnabled &&
                        (node.isClickable || node.isCheckable || node.isEditable)
                    ) {
                        node.getBoundsInScreen(rect)
                        val l = rect.left.coerceIn(0, maxW)
                        val t = rect.top.coerceIn(0, maxH)
                        val r = rect.right.coerceIn(l, maxW)
                        val b = rect.bottom.coerceIn(t, maxH)
                        val bw = r - l
                        val bh = b - t
                        if (bw >= 8 && bh >= 8 && bw.toLong() * bh.toLong() <= maxArea) {
                            out += Box(l, t, r, b)
                        }
                    }
                    val cc = node.childCount
                    for (i in cc - 1 downTo 0) {
                        node.getChild(i)?.let { stack.add(it) }
                    }
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        runCatching { node.recycle() }
                    }
                }
            }
            if (stack.isNotEmpty() || sparseHit) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    stack.forEach { runCatching { it.recycle() } }
                }
                return emptyList()
            }
            // A modal without clickable children must not redirect a tap to the app below.
            break
        }
        return out
    }

    internal fun isSparseSurfaceClass(className: String): Boolean {
        val cls = className.lowercase()
        return cls.contains("webview") || cls.contains("surfaceview") ||
            cls.contains("textureview") || cls.contains("flutterview") ||
            cls.contains("composeview") || cls.contains("canvas") ||
            cls.contains("unityplayer") || cls.contains("gameview") || cls.contains("cocos2d")
    }
}

/**
 * Anti-fling decelerated precision swipe builder:
 * Android `VelocityTracker` fires an unintended Fling when a gesture lifts at speed, causing lists
 * and feeds to overshoot by 1-2 pages. Generating an ease-out decelerating polyline with a short
 * zero-velocity terminal hold (`52ms`) makes scrolling stop right where the gesture ends.
 */
object SolAntiFlingSwipe {
    const val TERMINAL_SETTLE_MS = 52L
    // Keep the last velocity samples stationary, including an extra refresh interval.
    const val SCROLL_TAIL_MS = 120L

    /** Builds an ease-out decelerating normalized `0..999` path with dense waypoints near the endpoint. */
    fun buildDeceleratedPathNorm(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        segments: Int = 8,
    ): List<Pair<Int, Int>> {
        val sx = x1.coerceIn(0, 999)
        val sy = y1.coerceIn(0, 999)
        val ex = x2.coerceIn(0, 999)
        val ey = y2.coerceIn(0, 999)
        val n = segments.coerceIn(3, 14)
        val pts = ArrayList<Pair<Int, Int>>(n + 1)
        for (i in 0..n) {
            val t = i.toDouble() / n.toDouble()
            // Ease-out curve: fast travel early, decelerating smoothly to ~0 velocity before lift.
            val eased = 1.0 - (1.0 - t).pow(2.15)
            val px = (sx + (ex - sx) * eased).roundToInt().coerceIn(0, 999)
            val py = (sy + (ey - sy) * eased).roundToInt().coerceIn(0, 999)
            if (pts.isEmpty() || pts.last().first != px || pts.last().second != py || i == n) {
                pts += px to py
            }
        }
        if (pts.size < 2) {
            pts.clear()
            pts += sx to sy
            pts += ex to ey
        }
        return pts
    }

    /** Scales stroke duration gently with normalized distance so long swipes stay smooth and non-fling. */
    fun computeDurationMs(x1: Int, y1: Int, x2: Int, y2: Int, baseDurationMs: Long = 280L): Long {
        val dist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble())
        val scaled = (180.0 + dist * 0.48).roundToInt().toLong()
        return maxOf(baseDurationMs, scaled).coerceIn(220L, 680L)
    }

    // Only the tool's standard axis-aligned scroll uses this schedule.
    // Keep 8 evenly timed movement segments plus a stationary tail.
    fun scrollDurationMs(span: Int): Long =
        (108L + (span.coerceIn(260, 520) * 22L + 50L) / 100L).coerceAtLeast(168L)

    /** Executes an anti-fling decelerated swipe on [vd] (with automatic fallback to standard swipe). */
    fun injectPrecisionSwipeNorm(
        vd: SolVirtualDisplay,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        baseDurationMs: Long = 280L,
    ): Boolean {
        val path = buildDeceleratedPathNorm(x1, y1, x2, y2)
        val dur = computeDurationMs(x1, y1, x2, y2, baseDurationMs)
        return vd.injectPathDragNorm(path, durationMs = dur, holdMs = 0L, settleMs = TERMINAL_SETTLE_MS) ||
            vd.injectSwipeNorm(x1, y1, x2, y2, dur)
    }

    /**
     * Short ballistic gesture for paging feeds and carousels. Precision paths intentionally
     * remove fling velocity, which is correct for lists but can leave ViewPager2, Douyin, and
     * image carousels on the same page. Call this after a precision gesture has produced no
     * visual or accessibility delta.
     */
    fun injectPageFlingNorm(
        vd: SolVirtualDisplay,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        baseDurationMs: Long = 150L,
    ): Boolean {
        val dur = baseDurationMs.coerceIn(80L, 220L)
        return vd.injectSwipeNorm(x1, y1, x2, y2, dur)
    }
}

/**
 * A swipe chooses its transport before DOWN. No fallback after any dispatch, even when
 * Binder did not return an acknowledgement. The legacy path uses the same display FIFO
 * and handoff barrier as live manual input.
 */
internal class SkydiveSwipeStream(
    private val cancelServo: () -> Unit,
    private val send: (state: Int, x: Float, y: Float) -> Unit,
) {
    // Only accessed inside ServoInputEpoch's per-display IO section.
    private enum class Contact { SERVO, HELD, FINISHED }
    private var contact = Contact.SERVO
    val input = ServoInputEpoch {
        val previous = contact
        contact = Contact.SERVO
        when (previous) {
            Contact.SERVO -> cancelServo()
            // Keep CANCEL on the same ordered one-way channel as DOWN and MOVE.
            Contact.HELD -> { runCatching { send(3, 0f, 0f) } }
            Contact.FINISHED -> Unit
        }
    }

    fun dispatch(
        plan: SolTouchTimeline.Plan, owns: () -> Boolean, guarded: Boolean,
        extended: () -> Boolean, submit: (stillOwned: () -> Boolean) -> Boolean, refreshHz: () -> Int,
    ): Boolean {
        val path = plan.paths.singleOrNull() ?: return false
        if (path.points.size < 2 || path.start != 0L || path.end !in 1L..SolTouchTimeline.MAX_DURATION_MS) return false
        if (!owns()) return false
        val lease = input.start() ?: return false
        fun current() = lease.valid() && owns()
        try {
            // A very quick manual takeover and handback can fit between two callbacks.
            // The revoked generation must stay revoked even after the screen is free.
            if (guarded && (path.end <= 1_200L || extended())) return current() && submit(::current)
            return SolTouchTimeline.playRealtime(plan, ::current, refreshHz()) { event ->
                // The lease closes or drains on every exit, including a failed DOWN.
                val state = when (event.kind) {
                    SolTouchTimeline.Kind.DOWN -> 0
                    SolTouchTimeline.Kind.MOVE -> 1
                    SolTouchTimeline.Kind.UP -> 2
                    SolTouchTimeline.Kind.CANCEL -> return@playRealtime true
                }
                val point = event.fingers.single().point
                current() && lease.send {
                    contact = Contact.HELD
                    send(state, point.x, point.y)
                    if (state == 2) contact = Contact.FINISHED
                    true
                }
            }
        } finally {
            lease.close()
        }
    }
}
