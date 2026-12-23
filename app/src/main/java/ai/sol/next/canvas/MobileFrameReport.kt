// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window

/** A single STARTED period. The callback stores only counters, never frames or a Window. */
internal class MobileFrameCounter(private val startMs: Long) {
    data class Snapshot(
        val elapsedMs: Long, val firstDrawNs: Long, val samples: Long, val late: Long,
        val over100: Long, val longestNs: Long, val fallback: Long, val lostReports: Long,
        val layoutNs: Long = -1, val drawNs: Long = -1, val commandsNs: Long = -1, val gpuNs: Long = -1,
        val delayNs: Long = -1, val animationNs: Long = -1, val syncNs: Long = -1,
    )

    // 1 ms buckets in a bounded, foreground-only window. No retained frame or view objects.
    private val times = IntArray(1001)
    private var firstDrawNs = 0L
    private var samples = 0L
    private var late = 0L
    private var over100 = 0L
    private var longestNs = 0L
    private var delayNs = -1L
    private var animationNs = -1L
    private var syncNs = -1L
    private var layoutNs = -1L
    private var drawNs = -1L
    private var commandsNs = -1L
    private var gpuNs = -1L
    private var fallback = 0L
    private var lostReports = 0L

    @Synchronized fun add(
        durationNs: Long, deadlineNs: Long, firstDraw: Boolean, lost: Int,
        layout: Long = -1, draw: Long = -1, commands: Long = -1, gpu: Long = -1,
        delay: Long = -1, animation: Long = -1, sync: Long = -1,
    ) {
        lostReports += lost.coerceAtLeast(0)
        if (durationNs <= 0) return
        if (firstDraw) {
            if (firstDrawNs == 0L) firstDrawNs = durationNs
            return
        }
        val budget = if (deadlineNs > 0) deadlineNs else {
            fallback++
            16_666_667L
        }
        samples++
        times[((durationNs - 1) / 1_000_000L).coerceAtMost(1000).toInt()]++
        if (durationNs > budget) late++
        if (durationNs > 100_000_000L) over100++
        if (durationNs > longestNs) {
            longestNs = durationNs
            delayNs = delay
            animationNs = animation
            syncNs = sync
            layoutNs = layout
            drawNs = draw
            commandsNs = commands
            gpuNs = gpu
        }
    }

    @Synchronized fun percentileMs(p: Int): Int {
        if (samples == 0L) return 0
        var target = (samples * p.coerceIn(1,100) + 99) / 100
        for (index in times.indices) {
            target -= times[index]
            if (target <= 0L) return index + 1
        }
        return 1001
    }

    @Synchronized fun snapshot(nowMs: Long) = Snapshot(
        (nowMs - startMs).coerceAtLeast(0L), firstDrawNs, samples, late, over100,
        longestNs, fallback, lostReports, layoutNs, drawNs, commandsNs, gpuNs, delayNs, animationNs, syncNs,
    )
}

internal class MobileFrameReport private constructor() {
    private val counter = MobileFrameCounter(SystemClock.elapsedRealtime())
    private val worker = HandlerThread("MobileFrames", Process.THREAD_PRIORITY_BACKGROUND)
    private var windowSamples = 0
    private var windowLate = 0
    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
        val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else 0L
        val first = metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L
        if (!first && duration > 0) {
            windowSamples++
            if (duration > deadline.takeIf { it > 0L }.let { it ?: 16_666_667L }) windowLate++
            if (windowSamples == 120) {
                ai.sol.next.os.SolAdpfEngine.noteMobilePressure(memory = false, jank = windowLate >= 6)
                windowSamples = 0
                windowLate = 0
            }
        }
        counter.add(
            duration, deadline, first,
            lost,
            metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
            metrics.getMetric(FrameMetrics.DRAW_DURATION),
            metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
            if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1,
            metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION),
            metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
            metrics.getMetric(FrameMetrics.SYNC_DURATION),
        )
    }

    fun snapshot() = counter.snapshot(SystemClock.elapsedRealtime())
    fun percentileMs(p: Int) = counter.percentileMs(p)

    fun stop(window: Window) {
        runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
        worker.quitSafely()
    }

    companion object {
        fun start(window: Window): MobileFrameReport? {
            val report = MobileFrameReport()
            return try {
                report.worker.start()
                window.addOnFrameMetricsAvailableListener(report.listener, Handler(report.worker.looper))
                report
            } catch (_: RuntimeException) {
                report.stop(window)
                null
            }
        }
    }
}
