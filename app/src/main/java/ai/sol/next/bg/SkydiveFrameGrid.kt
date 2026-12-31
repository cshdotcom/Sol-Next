/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Skydive zero-allocation 8x8 luminance grid, 64-bit FNV-1a hashing, and ripple-immune
 * adaptive settle engine ported directly from Skydive Codex Go (`Shell.java` v21).
 *
 * Why this beats fixed sleeps and heavy full-frame hashing:
 * - Samples 64 interior pixels straight from the `ImageReader` RGBA `ByteBuffer` (<0.05 ms, 0 GC).
 * - Net-delta comparison against `(beforeHash, beforeGrid)` requires `>= 2` grid cells with
 *   `> 10` luminance delta (or an explicit Accessibility window-signature change), so transient
 *   Material/iOS touch ripples never fool settle into exiting prematurely.
 * - Exits as soon as `elapsed >= minWaitMs` and the screen stays quiet for `quietWindowMs`
 *   after a net change (`fastest` Skydive defaults: `30ms / 70ms / 550ms`).
 */
object SkydiveFrameGrid {
    const val GRID_DIM = 8
    const val GRID_SIZE = GRID_DIM * GRID_DIM
    private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME = 1099511628211L
    private const val CELL_DIFF_THRESHOLD = 10
    const val MIN_CHANGED_CELLS = 2

    const val FASTEST_MIN_WAIT_MS = 25L
    const val FASTEST_QUIET_WINDOW_MS = 50L
    const val FASTEST_MAX_WAIT_MS = 420L

    data class SettleResult(
        val changed: Boolean,
        val settled: Boolean,
        val elapsedMs: Long,
        val diffCells: Int,
        val finalHash: Long,
        val windowChanged: Boolean,
    )

    /**
     * Samples an 8x8 luminance grid directly from an RGBA_8888 `ByteBuffer` without allocating.
     * Matches `Shell.sampleImageGrid` (`luma = (r*3 + g*6 + b) / 10`).
     */
    fun sampleRgbaBuffer(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        out: ByteArray,
    ): Boolean {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride < 3 || out.size < GRID_SIZE) {
            return false
        }
        val limit = buf.limit()
        val base = buf.position()
        var idx = 0
        for (gy in 0 until GRID_DIM) {
            val y = ((gy * 2 + 1) * height) / (GRID_DIM * 2)
            val rowOff = base + y * rowStride
            for (gx in 0 until GRID_DIM) {
                val x = ((gx * 2 + 1) * width) / (GRID_DIM * 2)
                val off = rowOff + x * pixelStride
                if (off < 0 || off + 2 >= limit) {
                    out[idx++] = 0
                } else {
                    val r = buf.get(off).toInt() and 0xFF
                    val g = buf.get(off + 1).toInt() and 0xFF
                    val b = buf.get(off + 2).toInt() and 0xFF
                    out[idx++] = ((r * 3 + g * 6 + b) / 10).toByte()
                }
            }
        }
        return true
    }

    /** 64-bit FNV-1a hash over the 64-byte quantized luminance grid (quantized by `ushr 3`). */
    fun hashGrid(grid: ByteArray): Long {
        if (grid.size < GRID_SIZE) return 0L
        var h = FNV_OFFSET
        for (i in 0 until GRID_SIZE) {
            val q = (grid[i].toInt() and 0xFF) ushr 3
            h = (h xor q.toLong()) * FNV_PRIME
        }
        return if (h == 0L) 1L else h
    }

    /** Counts how many of the 64 luminance cells differ by more than [CELL_DIFF_THRESHOLD]. */
    fun gridDiff(a: ByteArray?, b: ByteArray?): Int {
        if (a == null || b == null || a.size < GRID_SIZE || b.size < GRID_SIZE) return 0
        var diff = 0
        for (i in 0 until GRID_SIZE) {
            val va = a[i].toInt() and 0xFF
            val vb = b[i].toInt() and 0xFF
            if (abs(va - vb) > CELL_DIFF_THRESHOLD) diff++
        }
        return diff
    }

    /**
     * Counts luminance cells differing by > [CELL_DIFF_THRESHOLD] strictly inside the normalized
     * `[nx1..nx2, ny1..ny2]` (0..1000) region (adapted from NVIDIA NOCA `RegionChangedCondition`).
     * Always inspects at least 1 cell covering the region center even for tiny boxes.
     */
    fun regionGridDiff(
        a: ByteArray?,
        b: ByteArray?,
        nx1: Int,
        ny1: Int,
        nx2: Int,
        ny2: Int,
    ): Int {
        if (a == null || b == null || a.size < GRID_SIZE || b.size < GRID_SIZE) return 0
        val l = minOf(nx1, nx2).coerceIn(0, 1000)
        val t = minOf(ny1, ny2).coerceIn(0, 1000)
        val r = maxOf(nx1, nx2).coerceIn(0, 1000)
        val bt = maxOf(ny1, ny2).coerceIn(0, 1000)
        val gxStart = ((l * GRID_DIM) / 1000).coerceIn(0, GRID_DIM - 1)
        val gxEnd = (((r - 1).coerceAtLeast(l) * GRID_DIM) / 1000).coerceIn(gxStart, GRID_DIM - 1)
        val gyStart = ((t * GRID_DIM) / 1000).coerceIn(0, GRID_DIM - 1)
        val gyEnd = (((bt - 1).coerceAtLeast(t) * GRID_DIM) / 1000).coerceIn(gyStart, GRID_DIM - 1)
        var diff = 0
        for (gy in gyStart..gyEnd) {
            val row = gy * GRID_DIM
            for (gx in gxStart..gxEnd) {
                val idx = row + gx
                val va = a[idx].toInt() and 0xFF
                val vb = b[idx].toInt() and 0xFF
                if (abs(va - vb) > CELL_DIFF_THRESHOLD) diff++
            }
        }
        return diff
    }

    /**
     * Ripple-immune adaptive settle loop ported from Skydive `Shell.settle`:
     * - Tracks live frame hash/grid + optional fast Accessibility window signature.
     * - Ignores single-cell touch ripples (`diffCells < 2` when window signature unchanged).
     * - Exits immediately once `elapsed >= minWaitMs` and the frame has remained stable for
     *   `quietWindowMs` after a net visual or window change, capped at `maxWaitMs`.
     */
    suspend fun awaitSettle(
        beforeHash: Long,
        beforeGrid: ByteArray?,
        beforeWindowSig: String = "",
        minWaitMs: Long = FASTEST_MIN_WAIT_MS,
        quietWindowMs: Long = FASTEST_QUIET_WINDOW_MS,
        maxWaitMs: Long = FASTEST_MAX_WAIT_MS,
        frameSequence: StateFlow<Long>,
        snapshotProvider: () -> Pair<Long, ByteArray?>,
        windowSigProvider: (() -> String)? = null,
        requestImmediateFrame: () -> Unit = {},
        isDestroyed: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        expectedTransition: (() -> Boolean)? = null,
        controlsChanged: (() -> Boolean)? = null,
        sequenceBeforeDispatch: Long? = null,
    ): SettleResult {
        val safeMin = minWaitMs.coerceIn(0L, 1_000L)
        val safeQuiet = quietWindowMs.coerceIn(20L, 1_500L)
        val safeMax = maxWaitMs.coerceIn(safeMin.coerceAtLeast(60L), 4_000L)
        val start = nowMs()
        val deadline = start + safeMax

        var lastHash = beforeHash
        var lastWinSig = beforeWindowSig
        var lastChangeAt = start
        var everVisualChanged = false
        var everWindowChanged = false
        var latestDiffCells = 0
        var latestHash = beforeHash
        var nudged = false
        // A fast UI can publish its only new frame while the input call is
        // still returning. Count that pulse for a strict readback only.
        var lastProbedFrame = sequenceBeforeDispatch ?: frameSequence.value
        var nextControlCheck = maxOf(if (expectedTransition != null) 16L else 44L, safeMin)
        var checks = 0

        while (!isDestroyed()) {
            val now = nowMs()
            val elapsed = (now - start).coerceAtLeast(0L)
            val seqBefore = frameSequence.value
            val (curHash, curGrid) = snapshotProvider()
            val curWinSig = runCatching { windowSigProvider?.invoke().orEmpty() }.getOrDefault("")
            latestHash = if (curHash != 0L) curHash else latestHash

            val diffCells = if (beforeGrid != null && curGrid != null) gridDiff(beforeGrid, curGrid) else 0
            latestDiffCells = diffCells
            val netVisualChanged = when {
                beforeGrid != null && curGrid != null -> diffCells >= MIN_CHANGED_CELLS
                beforeHash != 0L && curHash != 0L -> curHash != beforeHash
                else -> false
            }
            val netWindowChanged = beforeWindowSig.isNotEmpty() && curWinSig.isNotEmpty() && curWinSig != beforeWindowSig
            if (netVisualChanged) everVisualChanged = true
            if (netWindowChanged) everWindowChanged = true

            val stepChanged = (curHash != 0L && curHash != lastHash) ||
                (curWinSig.isNotEmpty() && curWinSig != lastWinSig)
            if (stepChanged) {
                lastHash = if (curHash != 0L) curHash else lastHash
                if (curWinSig.isNotEmpty()) lastWinSig = curWinSig
                lastChangeAt = now
            }

            val quietFor = (now - lastChangeAt).coerceAtLeast(0L)
            val netChangedNow = netVisualChanged || netWindowChanged
            if (elapsed >= safeMin && netChangedNow && quietFor >= safeQuiet) {
                return SettleResult(
                    changed = true,
                    settled = true,
                    elapsedMs = elapsed,
                    diffCells = diffCells,
                    finalHash = latestHash,
                    windowChanged = netWindowChanged || everWindowChanged,
                )
            }
            // Native controls can switch well before a transition animation ends. A ripple
            // alone is insufficient. Never sample the tree at the video frame rate.
            // Tiny status text often falls between luma samples. Only consult a
            // strict receipt on a new frame of the same known Android window.
            val probe = when {
                expectedTransition != null && beforeWindowSig.isNotBlank() && curWinSig == beforeWindowSig &&
                    seqBefore > lastProbedFrame -> expectedTransition
                netVisualChanged -> controlsChanged
                else -> null
            }
            if (probe != null && !everWindowChanged && elapsed >= nextControlCheck && checks < 2 && now < deadline) {
                checks++
                lastProbedFrame = seqBefore
                nextControlCheck = elapsed + 58L
                if (probe()) {
                    return SettleResult(true, false, nowMs() - start, diffCells, latestHash, false)
                }
            }
            // If we have waited past a quiet window with zero change after a gentle nudge,
            // exit cleanly at 155ms instead of hanging the full maxWaitMs cap on a dead click.
            val noChangeBailMs = minOf(safeMax, maxOf(safeMin + safeQuiet + 80L, 155L))
            if (!netChangedNow && !everVisualChanged && !everWindowChanged && elapsed >= noChangeBailMs) {
                return SettleResult(
                    changed = false,
                    settled = true,
                    elapsedMs = elapsed,
                    diffCells = diffCells,
                    finalHash = latestHash,
                    windowChanged = false,
                )
            }
            if (now >= deadline) {
                return SettleResult(
                    changed = netChangedNow || everVisualChanged || everWindowChanged,
                    settled = quietFor >= safeQuiet,
                    elapsedMs = elapsed,
                    diffCells = latestDiffCells,
                    finalHash = latestHash,
                    windowChanged = netWindowChanged || everWindowChanged,
                )
            }
            if (!nudged && elapsed >= 28L && !netChangedNow) {
                nudged = true
                runCatching { requestImmediateFrame() }
            }
            val untilQuiet = if (netChangedNow) maxOf(safeMin - elapsed, safeQuiet - quietFor) else 22L
            // A one-shot repaint may be followed by a completely idle surface.
            // Wake exactly when a pending semantic check becomes eligible.
            val untilProbe = if (probe != null && !everWindowChanged && checks < 2 &&
                nextControlCheck > elapsed) nextControlCheck - elapsed else 22L
            val stepWait = minOf(minOf(22L, untilProbe), deadline - now, untilQuiet).coerceAtLeast(1L)
            withTimeoutOrNull(stepWait) {
                frameSequence.first { it != seqBefore }
            }
        }
        return SettleResult(
            changed = everVisualChanged || everWindowChanged,
            settled = false,
            elapsedMs = (nowMs() - start).coerceAtLeast(0L),
            diffCells = latestDiffCells,
            finalHash = latestHash,
            windowChanged = everWindowChanged,
        )
    }
}
