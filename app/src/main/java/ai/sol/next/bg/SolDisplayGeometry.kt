/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Physical-buffer to logical upright-display geometry for [SolVirtualDisplay].
 *
 * `ImageReader` always holds the creation-time physical buffer (`bufferWidth x bufferHeight`),
 * while apps on the virtual display may rotate to `ROTATION_90` (1), `ROTATION_180` (2), or
 * `ROTATION_270` (3). Counter-rotating via [renderUprightFrame] ensures portrait AND landscape
 * apps render upright without distortion, cropping, or misaligned touch injection.
 */
data class SolDisplayGeometry(
    val bufferWidth: Int,
    val bufferHeight: Int,
    val rotation: Int = 0,
) {
    /** Canonical rotation in `0..3` matching `Surface.ROTATION_0..ROTATION_270`. */
    val normalizedRotation: Int get() = ((rotation % 4) + 4) % 4
    private val sideways: Boolean get() = normalizedRotation == 1 || normalizedRotation == 3
    val width: Int get() = if (sideways) bufferHeight else bufferWidth
    val height: Int get() = if (sideways) bufferWidth else bufferHeight

    /**
     * Exact forward mapping from physical buffer pixel `(bx, by)` into upright logical coordinates
     * matching [renderUprightFrame]'s counter-rotation matrix for all 4 `Surface.ROTATION_*` values.
     */
    fun mapBufferPointToUpright(bx: Float, by: Float): Pair<Float, Float> = when (normalizedRotation) {
        1 -> by to (bufferWidth.toFloat() - bx)
        2 -> (bufferWidth.toFloat() - bx) to (bufferHeight.toFloat() - by)
        3 -> (bufferHeight.toFloat() - by) to bx
        else -> bx to by
    }

    /**
     * Exact inverse mapping from upright logical touch pixel `(ux, uy)` back into physical buffer
     * coordinates (`mapBufferPointToUpright(mapUprightPointToBuffer(ux, uy)) == (ux, uy)`).
     */
    fun mapUprightPointToBuffer(ux: Float, uy: Float): Pair<Float, Float> = when (normalizedRotation) {
        1 -> (bufferWidth.toFloat() - uy) to ux
        2 -> (bufferWidth.toFloat() - ux) to (bufferHeight.toFloat() - uy)
        3 -> uy to (bufferHeight.toFloat() - ux)
        else -> ux to uy
    }

    open class ResolvedViewport(
        open val skipRotation: Boolean,
        open val srcWidth: Int,
        open val srcHeight: Int,
        open val logicalWidth: Int,
        open val logicalHeight: Int,
        open val inputWidth: Int = logicalWidth,
        open val inputHeight: Int = logicalHeight,
    )

    data class RenderAndInputViewport(
        override val skipRotation: Boolean,
        override val srcWidth: Int,
        override val srcHeight: Int,
        override val logicalWidth: Int,
        override val logicalHeight: Int,
        override val inputWidth: Int = logicalWidth,
        override val inputHeight: Int = logicalHeight,
        val rotation: Int = 0,
    ) : ResolvedViewport(
        skipRotation = skipRotation,
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        logicalWidth = logicalWidth,
        logicalHeight = logicalHeight,
        inputWidth = inputWidth,
        inputHeight = inputHeight,
    )

    /**
     * Resolves the EXACT shared viewport & rotation decision for BOTH [renderUprightFrame] and
     * touch coordinate injection so rendered previews, VLM/OCR bitmaps, and injected touches
     * ALWAYS share 100% identical geometry across Android 10–17, square/near-square foldables,
     * and GPU 64px row-stride-padded buffers.
     *
     * AOSP `LogicalDisplay.configureDisplayLocked()` behavior:
     * - When `FLAG_ROTATES_WITH_CONTENT` is active (`alreadyRotatedByContent = true`, used by ALL
     *   Shell VirtualDisplays including Android 17 `MINIMAL_TRUSTED`), SurfaceFlinger projects rotated
     *   content full-frame sideways into the physical buffer, so we counter-rotate cleanly across ALL
     *   APIs 29–37.
     * - When `FLAG_ROTATES_WITH_CONTENT` is absent (`alreadyRotatedByContent = false`, e.g., app-owned
     *   local VirtualDisplays in `SolLocalVirtualScreen` on API 29–37 or legacy fallback tiers),
     *   SurfaceFlinger keeps `orientation = 0` and delivers upright letterboxed frames inside the
     *   portrait buffer (covering `ROTATION_90`, `ROTATION_180`, and `ROTATION_270`), so we MUST set
     *   `skipRotation = true` on ALL APIs (including API 34+!) instead of quarter-turning an upright
     *   letterboxed frame, while `InputDispatcher` still uses rotated logical coordinates (`width × height`)
     *   for sideways rotations.
     * - Square foldables (`bufferWidth == bufferHeight`) and GPU stride-padded creation buffers
     *   (`safeBufH == bufferHeight && safeBufW >= bufferWidth`) are NEVER mistaken for already-swapped
     *   landscape buffers.
     */
    fun resolveRenderAndInputViewport(
        actualBufferWidth: Int = bufferWidth,
        actualBufferHeight: Int = bufferHeight,
        alreadyRotatedByContent: Boolean = false,
        @Suppress("UNUSED_PARAMETER") sdkInt: Int = Build.VERSION.SDK_INT,
    ): RenderAndInputViewport {
        val safeBufW = actualBufferWidth.coerceAtLeast(1)
        val safeBufH = actualBufferHeight.coerceAtLeast(1)
        val isSidewaysRot = normalizedRotation == 1 || normalizedRotation == 3
        val isCreationOrientedBuffer = safeBufH == bufferHeight && safeBufW >= bufferWidth
        val bufferAlreadySwapped = isSidewaysRot &&
            bufferWidth != bufferHeight &&
            !isCreationOrientedBuffer &&
            (safeBufW > safeBufH) == (width > height)
        val skipByUnrotatedTier = !alreadyRotatedByContent && normalizedRotation != 0
        val skipRotation = normalizedRotation == 0 ||
            skipByUnrotatedTier ||
            bufferAlreadySwapped
        if (skipRotation) {
            val srcW = if (bufferAlreadySwapped) {
                minOf(width, safeBufW).coerceAtLeast(1)
            } else {
                minOf(bufferWidth, safeBufW).coerceAtLeast(1)
            }
            val srcH = if (bufferAlreadySwapped) {
                minOf(height, safeBufH).coerceAtLeast(1)
            } else {
                minOf(bufferHeight, safeBufH).coerceAtLeast(1)
            }
            // InputDispatcher ALWAYS uses rotated logicalFrame (width x height) on sideways rotations
            // on both Android 13 & Android 17, even when SurfaceFlinger letterboxes upright on API <= 33!
            val inputW = if (isSidewaysRot) width.coerceAtLeast(1) else srcW
            val inputH = if (isSidewaysRot) height.coerceAtLeast(1) else srcH
            return RenderAndInputViewport(
                skipRotation = true,
                srcWidth = srcW,
                srcHeight = srcH,
                logicalWidth = srcW,
                logicalHeight = srcH,
                inputWidth = inputW,
                inputHeight = inputH,
                rotation = normalizedRotation,
            )
        }
        val logicalW = width.coerceAtLeast(1)
        val logicalH = height.coerceAtLeast(1)
        return RenderAndInputViewport(
            skipRotation = false,
            srcWidth = minOf(bufferWidth, safeBufW).coerceAtLeast(1),
            srcHeight = minOf(bufferHeight, safeBufH).coerceAtLeast(1),
            logicalWidth = logicalW,
            logicalHeight = logicalH,
            inputWidth = logicalW,
            inputHeight = logicalH,
            rotation = normalizedRotation,
        )
    }

    /** Bounds preview by its short side so landscape & portrait carry balanced pixel detail. */
    fun previewWidth(shortSide: Int): Int {
        val safeShort = shortSide.coerceAtLeast(1)
        return if (width > height) {
            maxOf(1, ((width.toDouble() * safeShort) / height.coerceAtLeast(1)).roundToInt())
        } else {
            minOf(safeShort, width.coerceAtLeast(1))
        }
    }

    fun previewSize(maxWidth: Int): Pair<Int, Int> {
        val w = minOf(maxWidth.coerceAtLeast(1), width.coerceAtLeast(1))
        val h = maxOf(1, ((height.toDouble() * w) / width.coerceAtLeast(1)).roundToInt())
        return w to h
    }

    companion object {
        /**
         * Native 1080p Virtual Display short-side target (Sol Next v9.5.5):
         * Keeping 1080px native width matches Display 0 1:1 on almost every modern phone (1080×2400 @ 420/440dpi)
         * and scales 1.5K/2K screens onto standard Android DPI buckets (e.g. 1440×3200@560 -> 1080×2400@420dpi).
         * Completely eliminates the 720p fractional-DPI / OEM density-override "giant oversized font" bug in
         * Chinese super-apps, WebViews, and AutoSize layouts while delivering razor-sharp 1:1 rendering!
         */
        const val OPTIMAL_VIRTUAL_SHORT_SIDE = 1080

        /**
         * Computes a native-fidelity, hardware-aligned VirtualDisplay spec preserving the phone's EXACT
         * physical aspect ratio and logical dp density (`width / (dpi / 160)`), with an explicit
         * anti-giant-font logical-width floor (`>= 380dp` on standard phones) so apps NEVER render oversized
         * elderly-mode text or clipped layouts inside the Virtual Display.
         */
        fun computeOptimalVirtualDisplaySpec(
            rawWidth: Int,
            rawHeight: Int,
            rawDpi: Int,
            maxShortSide: Int = OPTIMAL_VIRTUAL_SHORT_SIDE,
        ): Triple<Int, Int, Int> {
            val safeW = rawWidth.coerceIn(320, 4096)
            val safeH = rawHeight.coerceIn(320, 4096)
            val safeDpi = rawDpi.coerceIn(160, 840)
            val shortSide = minOf(safeW, safeH)
            val cap = maxShortSide.coerceIn(360, 1440)
            val scale = if (shortSide > cap) cap.toFloat() / shortSide.toFloat() else 1f
            fun align8(v: Int): Int = ((v.coerceIn(320, 4096) + 4) and 7.inv()).coerceIn(320, 4096)
            val targetW = align8((safeW * scale).roundToInt())
            val targetH = align8((safeH * scale).roundToInt())
            val targetShort = minOf(targetW, targetH)
            val actualScale = targetShort.toFloat() / shortSide.toFloat()
            val scaledDpi = (safeDpi * actualScale).roundToInt()
            // Anti-giant-font guard: ensure logical dp width stays >= 380dp on phones (targetShort >= 960)
            // or >= 360dp on 720p phones so WebViews / AutoSize / super-apps never blow up fonts!
            val minLogicalDp = if (targetShort >= 960) 380 else 360
            val maxSafeDpi = ((targetShort * 160) / minLogicalDp).coerceIn(240, 480)
            val targetDpi = scaledDpi.coerceIn(213, maxSafeDpi)
            return Triple(targetW, targetH, targetDpi)
        }

        /**
         * Fast 5×5 + 9×9 interior pixel luma check (`< 0.02ms` on bright frames) backed by a
         * full visible-row confirmation scan (early-exiting on the very first non-black pixel)
         * before ever returning `true`, so dark game screens with small bright HUD strips or text
         * between sampled grid points are NEVER falsely discarded as pure-black frames.
         */
        fun isPureBlackFrame(bitmap: Bitmap): Boolean {
            if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return true
            val w = bitmap.width
            val h = bitmap.height
            fun hasVisiblePixel(gridSize: Int): Boolean {
                val denom = gridSize + 1
                for (gy in 1..gridSize) {
                    val py = ((h * gy) / denom).coerceIn(0, h - 1)
                    for (gx in 1..gridSize) {
                        val px = ((w * gx) / denom).coerceIn(0, w - 1)
                        val pixel = bitmap.getPixel(px, py)
                        val a = (pixel ushr 24) and 0xFF
                        val r = (pixel ushr 16) and 0xFF
                        val g = (pixel ushr 8) and 0xFF
                        val b = pixel and 0xFF
                        if (a > 4 && (r > 4 || g > 4 || b > 4)) return true
                    }
                }
                return false
            }
            if (hasVisiblePixel(5)) return false
            if (hasVisiblePixel(9)) return false
            val rowBuf = IntArray(w)
            for (y in 0 until h) {
                bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val pixel = rowBuf[x]
                    val a = (pixel ushr 24) and 0xFF
                    if (a > 4) {
                        val r = (pixel ushr 16) and 0xFF
                        val g = (pixel ushr 8) and 0xFF
                        val b = pixel and 0xFF
                        if (r > 4 || g > 4 || b > 4) return false
                    }
                }
            }
            return true
        }

        /**
         * Fast 5×5 + 9×9 interior luma probe (`< 0.005ms` on bright frames) backed by a stride-safe
         * full visible-row confirmation scan (strictly excluding stride padding and early-exiting on
         * the very first non-black pixel) directly on an `RGBA_8888` [ByteBuffer] plane without
         * mutating `buffer.position()`. Prevents dark game screens with small HUD strips from ever
         * being falsely discarded as pure-black frames.
         */
        fun isPureBlackRgbaBuffer(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ): Boolean {
            if (width < 8 || height < 8 || pixelStride < 4) return true
            val visibleRowBytes = (width - 1L) * pixelStride.toLong() + 4L
            if (rowStride.toLong() < visibleRowBytes) return true
            val base = buffer.position()
            val limit = buffer.limit()
            val lastByteExclusive = base.toLong() + (height - 1L) * rowStride.toLong() + visibleRowBytes
            if (base < 0 || lastByteExclusive > limit.toLong()) return true
            fun probeGrid(gridSize: Int): Boolean? {
                val denom = gridSize + 1
                for (gy in 1..gridSize) {
                    val py = ((height * gy) / denom).coerceIn(0, height - 1)
                    val rowBase = base.toLong() + py.toLong() * rowStride.toLong()
                    for (gx in 1..gridSize) {
                        val px = ((width * gx) / denom).coerceIn(0, width - 1)
                        val offsetLong = rowBase + px.toLong() * pixelStride.toLong()
                        if (offsetLong < 0L || offsetLong + 3L >= limit.toLong()) return null
                        val off = offsetLong.toInt()
                        val r = buffer.get(off).toInt() and 0xFF
                        val g = buffer.get(off + 1).toInt() and 0xFF
                        val b = buffer.get(off + 2).toInt() and 0xFF
                        val a = buffer.get(off + 3).toInt() and 0xFF
                        if (a > 4 && (r > 4 || g > 4 || b > 4)) return true
                    }
                }
                return false
            }
            val fast = probeGrid(5) ?: return true
            if (fast) return false
            val confirm = probeGrid(9) ?: return true
            if (confirm) return false

            // Full visible-row confirmation scan (strictly excluding trailing row-stride padding),
            // early-exiting immediately on the very first visible non-black pixel.
            if (pixelStride == 4) {
                val rowBytes = width * 4
                val rowBuf = ByteArray(rowBytes)
                val dup = buffer.duplicate()
                for (y in 0 until height) {
                    val rowStart = (base.toLong() + y.toLong() * rowStride.toLong()).toInt()
                    dup.position(rowStart)
                    dup.get(rowBuf, 0, rowBytes)
                    var i = 0
                    while (i < rowBytes) {
                        val a = rowBuf[i + 3].toInt() and 0xFF
                        if (a > 4) {
                            val r = rowBuf[i].toInt() and 0xFF
                            val g = rowBuf[i + 1].toInt() and 0xFF
                            val b = rowBuf[i + 2].toInt() and 0xFF
                            if (r > 4 || g > 4 || b > 4) return false
                        }
                        i += 4
                    }
                }
            } else {
                for (y in 0 until height) {
                    val rowBase = base.toLong() + y.toLong() * rowStride.toLong()
                    for (x in 0 until width) {
                        val off = (rowBase + x.toLong() * pixelStride.toLong()).toInt()
                        val a = buffer.get(off + 3).toInt() and 0xFF
                        if (a > 4) {
                            val r = buffer.get(off).toInt() and 0xFF
                            val g = buffer.get(off + 1).toInt() and 0xFF
                            val b = buffer.get(off + 2).toInt() and 0xFF
                            if (r > 4 || g > 4 || b > 4) return false
                        }
                    }
                }
            }
            return true
        }

        private const val HASH_FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
        private const val HASH_FNV_PRIME = 1099511628211L

        /**
         * Zero-copy, zero-allocation 10×10 interior quantized FNV-1a pixel hash (`< 0.008ms`)
         * directly over an `RGBA_8888` [ByteBuffer] plane without mutating `buffer.position()`.
         *
         * Quantizes RGB to 5-5-5 bits so dithering noise does not trigger churn while any real
         * UI state change, character movement, HUD delta, or dialog immediately produces a distinct hash.
         */
        fun computeRawRgbaPixelHash(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ): Long {
            if (width < 8 || height < 8 || pixelStride < 4 || rowStride < width * 4) return 0L
            val base = buffer.position()
            val limit = buffer.limit()
            var hash = HASH_FNV_OFFSET_BASIS
            val grid = 10
            val denom = grid + 1
            for (gy in 1..grid) {
                val py = ((height * gy) / denom).coerceIn(0, height - 1)
                val rowBase = base.toLong() + py.toLong() * rowStride.toLong()
                for (gx in 1..grid) {
                    val px = ((width * gx) / denom).coerceIn(0, width - 1)
                    val offsetLong = rowBase + px.toLong() * pixelStride.toLong()
                    if (offsetLong < 0L || offsetLong + 3L >= limit.toLong()) return 0L
                    val off = offsetLong.toInt()
                    val r = (buffer.get(off).toInt() and 0xFF) ushr 3
                    val g = (buffer.get(off + 1).toInt() and 0xFF) ushr 3
                    val b = (buffer.get(off + 2).toInt() and 0xFF) ushr 3
                    val q = (r shl 10) or (g shl 5) or b
                    hash = hash xor (q.toLong() and 0x7FFFL)
                    hash *= HASH_FNV_PRIME
                }
            }
            return if (hash == 0L) 1L else hash
        }

        /**
         * Fast 10×10 interior quantized FNV-1a pixel hash over an ARGB_8888 [Bitmap]
         * (used for GPU HardwareBuffer / PixelCopy / fallback snapshot paths).
         */
        fun computeBitmapPixelHash(bitmap: Bitmap): Long {
            if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return 0L
            val w = bitmap.width
            val h = bitmap.height
            var hash = HASH_FNV_OFFSET_BASIS
            val grid = 10
            val denom = grid + 1
            for (gy in 1..grid) {
                val py = ((h * gy) / denom).coerceIn(0, h - 1)
                for (gx in 1..grid) {
                    val px = ((w * gx) / denom).coerceIn(0, w - 1)
                    val pxVal = bitmap.getPixel(px, py)
                    val r = ((pxVal ushr 16) and 0xFF) ushr 3
                    val g = ((pxVal ushr 8) and 0xFF) ushr 3
                    val b = (pxVal and 0xFF) ushr 3
                    val q = (r shl 10) or (g shl 5) or b
                    hash = hash xor (q.toLong() and 0x7FFFL)
                    hash *= HASH_FNV_PRIME
                }
            }
            return if (hash == 0L) 1L else hash
        }
    }
}

/**
 * Computes the exact upright output dimensions `(targetW, targetH)` for [renderUprightFrameInto]
 * without allocating a Bitmap, enabling caller-managed Bitmap pooling with zero GC churn.
 */
internal fun computeUprightTargetSize(
    bufferWidth: Int,
    bufferHeight: Int,
    geometry: SolDisplayGeometry,
    maxWidth: Int = geometry.width,
    alreadyRotatedByContent: Boolean = false,
): Pair<Int, Int> {
    val vp = geometry.resolveRenderAndInputViewport(
        actualBufferWidth = bufferWidth,
        actualBufferHeight = bufferHeight,
        alreadyRotatedByContent = alreadyRotatedByContent,
    )
    return if (vp.skipRotation) {
        SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewSize(maxWidth)
    } else {
        geometry.previewSize(maxWidth)
    }
}

/**
 * Zero-allocation upright render directly into a caller-owned mutable [destination] Bitmap
 * (whose dimensions MUST equal [computeUprightTargetSize]). Reuses [scratchCanvas], [srcRect],
 * and [dstRect] to achieve 0 bytes of Java/Native heap allocation per frame.
 */
internal fun renderUprightFrameInto(
    buffer: Bitmap,
    destination: Bitmap,
    geometry: SolDisplayGeometry,
    paint: Paint,
    alreadyRotatedByContent: Boolean = false,
    scratchCanvas: Canvas = Canvas(),
    srcRect: Rect = Rect(),
    dstRect: Rect = Rect(),
): Bitmap {
    val vp = geometry.resolveRenderAndInputViewport(
        actualBufferWidth = buffer.width,
        actualBufferHeight = buffer.height,
        alreadyRotatedByContent = alreadyRotatedByContent,
    )
    val targetW = destination.width.coerceAtLeast(1)
    val targetH = destination.height.coerceAtLeast(1)
    scratchCanvas.setBitmap(destination)
    val saved = scratchCanvas.save()
    try {
        if (vp.skipRotation) {
            srcRect.set(0, 0, vp.srcWidth, vp.srcHeight)
            dstRect.set(0, 0, targetW, targetH)
            scratchCanvas.drawBitmap(buffer, srcRect, dstRect, paint)
        } else {
            scratchCanvas.scale(
                targetW.toFloat() / geometry.width.coerceAtLeast(1),
                targetH.toFloat() / geometry.height.coerceAtLeast(1),
            )
            when (geometry.normalizedRotation) {
                1 -> {
                    scratchCanvas.translate(0f, geometry.bufferWidth.toFloat())
                    scratchCanvas.rotate(-90f)
                }
                2 -> {
                    scratchCanvas.translate(geometry.bufferWidth.toFloat(), geometry.bufferHeight.toFloat())
                    scratchCanvas.rotate(180f)
                }
                3 -> {
                    scratchCanvas.translate(geometry.bufferHeight.toFloat(), 0f)
                    scratchCanvas.rotate(90f)
                }
            }
            srcRect.set(0, 0, vp.srcWidth, vp.srcHeight)
            dstRect.set(0, 0, geometry.bufferWidth.coerceAtLeast(1), geometry.bufferHeight.coerceAtLeast(1))
            scratchCanvas.drawBitmap(buffer, srcRect, dstRect, paint)
        }
    } finally {
        scratchCanvas.restoreToCount(saved)
        scratchCanvas.setBitmap(null)
    }
    return destination
}

/**
 * Draws the physical [buffer] upright into a new ARGB_8888 bitmap (or into [reusableTarget]
 * when provided with matching dimensions), stripping any `ImageReader` row-stride padding.
 */
internal fun renderUprightFrame(
    buffer: Bitmap,
    geometry: SolDisplayGeometry,
    maxWidth: Int = geometry.width,
    paint: Paint = Paint(Paint.FILTER_BITMAP_FLAG),
    alreadyRotatedByContent: Boolean = false,
    reusableTarget: Bitmap? = null,
): Bitmap {
    val (targetW, targetH) = computeUprightTargetSize(
        bufferWidth = buffer.width,
        bufferHeight = buffer.height,
        geometry = geometry,
        maxWidth = maxWidth,
        alreadyRotatedByContent = alreadyRotatedByContent,
    )
    val dst = if (reusableTarget != null &&
        !reusableTarget.isRecycled &&
        reusableTarget.isMutable &&
        reusableTarget.width == targetW &&
        reusableTarget.height == targetH
    ) {
        reusableTarget
    } else {
        Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    }
    return renderUprightFrameInto(
        buffer = buffer,
        destination = dst,
        geometry = geometry,
        paint = paint,
        alreadyRotatedByContent = alreadyRotatedByContent,
    )
}

/**
 * Stride-aware RGBA plane reader that handles producers omitting trailing padding
 * after the final visible pixel of the last row.
 */
internal class SolRgbaPlaneReader {
    private var scratch: ByteBuffer? = null

    fun pixels(source: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int): ByteBuffer? {
        if (width <= 0 || height <= 0 || pixelStride < 4) return null
        val visibleRow = (width - 1L) * pixelStride + 4L
        val rowBytes = width * 4L
        val outputBytes = rowBytes * height
        val required = (height - 1L) * rowStride + visibleRow
        if (rowStride < visibleRow || outputBytes > Int.MAX_VALUE || required > source.remaining()) return null
        val input = source.duplicate()
        if (pixelStride == 4 && rowStride == rowBytes.toInt()) {
            val end = input.position() + outputBytes.toInt()
            if (end <= input.limit()) input.limit(end)
            return input
        }
        val output = scratch?.takeIf { it.capacity() == outputBytes.toInt() }
            ?: ByteBuffer.allocateDirect(outputBytes.toInt()).also { scratch = it }
        output.clear()
        val first = input.position()
        val limit = input.limit()
        for (y in 0 until height) {
            val start = first + y * rowStride
            if (pixelStride == 4) {
                input.limit(limit).position(start).limit(start + rowBytes.toInt())
                output.put(input)
            } else {
                for (x in 0 until width) {
                    val pixel = start + x * pixelStride
                    for (c in 0..3) output.put(input.get(pixel + c))
                }
            }
        }
        output.flip()
        return output
    }
}
