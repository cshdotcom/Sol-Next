/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * STIME v3 `user_data_unregistered` H.264 SEI injector, inserted before the first coded slice.
 * The Skydive server echoes this NTP millisecond to bind actions to exact fresh screen frames.
 */
object SolSkydiveFrames {
    private val header = "0528768bb58b6d65473fa68d5354494d4503"
        .chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()

    // Start code, NAL header, EPB-escaped 42-byte payload and RBSP trailing bits.
    const val HEADROOM = 72

    fun timedSample(
        input: ByteBuffer,
        ms: Long,
        elapsedUs: Long,
        out: ByteBuffer = ByteBuffer.allocateDirect(input.remaining() + HEADROOM),
    ): ByteBuffer {
        val sample = input.slice()
        val cut = (0 until sample.limit() - 3).firstOrNull { i ->
            sample.get(i).toInt() == 0 &&
                sample.get(i + 1).toInt() == 0 &&
                sample.get(i + 2).toInt() == 1 &&
                (sample.get(i + 3).toInt() and 31) in 1..5
        } ?: error("Missing H.264 slice")
        val at = if (cut > 0 && sample.get(cut - 1).toInt() == 0) cut - 1 else cut
        val fraction = (((ms % 1000) shl 32) + 999) / 1000
        val payload = ByteBuffer.allocate(42)
            .put(header)
            .putInt((ms / 1000).toInt())
            .putInt(fraction.toInt())
            .putLong(elapsedUs)
            .putLong(Long.MIN_VALUE)
            .array()
        out.clear()
        out.put(sample.duplicate().apply { limit(at) }).putInt(1).put(6)
        var zeros = 0
        for (b in payload) {
            if (zeros == 2 && (b.toInt() and 0xFF) <= 3) {
                out.put(3)
                zeros = 0
            }
            out.put(b)
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        out.put(0x80.toByte()).put(sample.apply { position(at) })
        out.flip()
        return out.slice()
    }
}

/** Strictly monotonic NTP millisecond + elapsed microsecond clock shared across encoder recreations. */
class SolPictureClock(
    private val now: () -> Long = System::nanoTime,
    private val waitNanos: (Long) -> Unit = { LockSupport.parkNanos(it) },
    private val origin: Long = System.currentTimeMillis() + 2_208_988_800_000L,
) {
    private val start = now()
    private var earliest = 0L

    fun next(): Pair<Long, Long> {
        var elapsed = now() - start
        while (elapsed < earliest) {
            check(!Thread.currentThread().isInterrupted)
            waitNanos(earliest - elapsed)
            elapsed = now() - start
        }
        val millis = elapsed / 1_000_000L
        earliest = (millis + 1L) * 1_000_000L
        return (origin + millis) to (elapsed / 1000L)
    }
}

/**
 * Hardware H.264 WebRTC encoder factory with 540px geometry locking (`MAINTAIN_RESOLUTION`),
 * 1.5 Mbps ceiling, zero-block single-slot direct `ByteBuffer` reuse, and STIME v3 SEI injection.
 */
internal class SolSkydiveVideo(
    context: EglBase.Context,
    val generation: () -> Long,
    val frame: (Long, Long, Int, Int) -> Unit,
    val failed: () -> Unit,
) : VideoEncoderFactory {

    companion object {
        const val MAX_FPS = 30
        const val MAX_BITRATE_BPS = 1_500_000

        /** Preserves aspect ratio with 540px short edge and even H.264 macroblock dimensions. */
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val safeW = width.coerceAtLeast(2)
            val safeH = height.coerceAtLeast(2)
            val longEdge = 270 * maxOf(safeW, safeH) / minOf(safeW, safeH) * 2
            return if (safeW > safeH) longEdge to 540 else 540 to longEdge
        }

        /** Sheds frames before changing picture geometry so pointer coordinates stay locked. */
        fun configure(sender: RtpSender) {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            params.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS }
            sender.setParameters(params)
        }
    }

    private val factory = HardwareVideoEncoderFactory(context, false, false)
    private val universalH264Factory by lazy { org.webrtc.AnyH264EncoderFactory() }
    private val clock = SolPictureClock()

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val hw = factory.supportedCodecs.filter { it.name.equals("H264", ignoreCase = true) }
        return if (hw.isNotEmpty()) hw.toTypedArray() else universalH264Factory.supportedCodecs
    }

    override fun createEncoder(codec: VideoCodecInfo): VideoEncoder? {
        if (!codec.name.equals("H264", ignoreCase = true)) return null
        val encoder = factory.createEncoder(codec) ?: universalH264Factory.createEncoder(codec) ?: return null
        return object : VideoEncoder by encoder {
            private val spare = AtomicReference<ByteBuffer>()
            private val inputs = ConcurrentHashMap<Long, Long>()

            override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
                if (inputs.size > 64) inputs.clear()
                inputs[frame.timestampNs / 1_000_000L] = generation()
                return encoder.encode(frame, info)
            }

            override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback) =
                encoder.initEncode(settings) { image, info ->
                    try {
                        val needed = image.buffer.remaining() + SolSkydiveFrames.HEADROOM
                        val storage = spare.getAndSet(null)?.takeIf { it.capacity() >= needed }
                            ?: ByteBuffer.allocateDirect(needed)
                        val timed = synchronized(clock) {
                            val (stamp, elapsed) = clock.next()
                            val data = SolSkydiveFrames.timedSample(image.buffer, stamp, elapsed, storage)
                            val wrapped = EncodedImage.builder()
                                .setBuffer(data) { spare.compareAndSet(null, storage) }
                                .setEncodedWidth(image.encodedWidth)
                                .setEncodedHeight(image.encodedHeight)
                                .setCaptureTimeNs(image.captureTimeNs)
                                .setRotation(image.rotation)
                                .setFrameType(image.frameType)
                                .setQp(image.qp)
                                .createEncodedImage()
                            try {
                                val epoch = inputs.remove(image.captureTimeNs / 1_000_000L)
                                if (epoch != null && epoch >= 0L) {
                                    frame(epoch, stamp, image.encodedWidth, image.encodedHeight)
                                }
                                wrapped
                            } catch (failure: Throwable) {
                                wrapped.release()
                                throw failure
                            }
                        }
                        try {
                            callback.onEncodedFrame(timed, info)
                        } finally {
                            timed.release()
                        }
                    } catch (_: Exception) {
                        failed()
                    }
                }
        }
    }
}

/**
 * Zero-MediaProjection WebRTC [org.webrtc.VideoCapturer] that streams live frames directly from a
 * background `codex go` Virtual Screen (`SolVirtualDisplay`) into Official Skydive WebRTC at up to
 * 15–20 FPS (`540px` short edge, `MAINTAIN_RESOLUTION`).
 *
 * Eliminates the Android system screen-recording consent popup AND keeps Display 0 completely free!
 */
internal class SolVirtualDisplayVideoCapturer(
    private val frameSupplier: () -> android.graphics.Bitmap?,
    private val frameSeqSupplier: (() -> Long)? = null,
    private val keepAliveBoost: (() -> Unit)? = null,
) : org.webrtc.VideoCapturer {

    @Volatile private var observer: org.webrtc.CapturerObserver? = null
    @Volatile private var running = false
    @Volatile private var targetW = 540
    @Volatile private var targetH = 1200
    @Volatile private var targetFps = 24
    private var thread: android.os.HandlerThread? = null
    @Volatile private var handler: android.os.Handler? = null
    private var abgrScratch: ByteBuffer? = null
    private var argbScratch = IntArray(0)
    private var yScratch = ByteArray(0)
    private var uScratch = ByteArray(0)
    private var vScratch = ByteArray(0)
    // The cache owns one additional reference. Each frame handed to WebRTC owns its own
    // reference, so replacing the cache cannot free a frame in use by an encoder.
    private var cachedFrame: org.webrtc.JavaI420Buffer? = null
    private var lastEncodedSeq = Long.MIN_VALUE

    @Synchronized private fun replaceCache(seq: Long?, frame: org.webrtc.JavaI420Buffer? = null) {
        val replacement = frame?.takeIf { running && seq != null && seq > 0L }
        replacement?.retain()
        cachedFrame?.release()
        cachedFrame = replacement
        lastEncodedSeq = if (replacement != null) checkNotNull(seq) else Long.MIN_VALUE
    }

    private fun cached(seq: Long?, w: Int, h: Int, nowMs: Long, obs: org.webrtc.CapturerObserver): Boolean {
        val buffer = synchronized(this) {
            val last = cachedFrame ?: return false
            if (seq != lastEncodedSeq || w != last.width || h != last.height) return false
            if (nowMs - lastEmitMs < 250L) return true
            last.retain()
            last
        }
        val frame = VideoFrame(buffer, 0, android.os.SystemClock.elapsedRealtimeNanos())
        try {
            obs.onFrameCaptured(frame)
            lastEmitMs = nowMs
        } finally {
            frame.release()
        }
        return true
    }
    private var lastEmitMs = 0L
    private var lastBoostMs = 0L
    private var scaledBitmap: android.graphics.Bitmap? = null
    private var scaledCanvas: android.graphics.Canvas? = null
    private val scaleSrcRect = android.graphics.Rect()
    private val scaleDstRect = android.graphics.Rect()
    private val scalePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    private var idlePlaceholder: android.graphics.Bitmap? = null

    private fun ensureScaledSurface(w: Int, h: Int): Pair<android.graphics.Bitmap, android.graphics.Canvas> {
        val existing = scaledBitmap
        val existingCanvas = scaledCanvas
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h && existingCanvas != null) {
            return existing to existingCanvas
        }
        if (existing != null && !existing.isRecycled) runCatching { existing.recycle() }
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        scaledBitmap = bmp
        scaledCanvas = c
        return bmp to c
    }

    private fun ensureIdlePlaceholder(w: Int, h: Int): android.graphics.Bitmap {
        val existing = idlePlaceholder
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            return existing
        }
        if (existing != null && !existing.isRecycled) runCatching { existing.recycle() }
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.drawColor(0xFF14161B.toInt())
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E8F0.toInt()
            textSize = (w * 0.048f).coerceIn(18f, 36f)
            textAlign = android.graphics.Paint.Align.CENTER
        }
        c.drawText("codex go · Virtual Screen Ready", w * 0.5f, h * 0.48f, p)
        idlePlaceholder = bmp
        return bmp
    }

    private val pump = object : Runnable {
        override fun run() {
            val owner = handler ?: return
            if (!running || android.os.Looper.myLooper() !== owner.looper) return
            val obs = observer
            val w = (targetW and 1.inv()).coerceAtLeast(2)
            val h = (targetH and 1.inv()).coerceAtLeast(2)
            val fps = targetFps.coerceIn(5, 30)
            val nowMs = android.os.SystemClock.uptimeMillis()
            if (keepAliveBoost != null && nowMs - lastBoostMs >= 3_800L) {
                lastBoostMs = nowMs
                runCatching { keepAliveBoost.invoke() }
            }
            if (obs != null) {
                val curSeq = runCatching { frameSeqSupplier?.invoke() }.getOrNull()
                if (!runCatching { cached(curSeq, w, h, nowMs, obs) }.getOrDefault(false)) {
                    val raw = runCatching { frameSupplier() }.getOrNull()
                    val sourceBmp = if (raw != null && !raw.isRecycled) raw else ensureIdlePlaceholder(w, h)
                    try {
                        val src = if (sourceBmp.width == w && sourceBmp.height == h && sourceBmp.config == android.graphics.Bitmap.Config.ARGB_8888) {
                            sourceBmp
                        } else {
                            val (dstBmp, dstCanvas) = ensureScaledSurface(w, h)
                            scaleSrcRect.set(0, 0, sourceBmp.width, sourceBmp.height)
                            scaleDstRect.set(0, 0, w, h)
                            dstCanvas.drawBitmap(sourceBmp, scaleSrcRect, scaleDstRect, scalePaint)
                            dstBmp
                        }
                        val i420 = bitmapToI420(src, w, h)
                        replaceCache(if (sourceBmp === raw) curSeq else null, i420)
                        val frame = VideoFrame(i420, 0, android.os.SystemClock.elapsedRealtimeNanos())
                        try {
                            obs.onFrameCaptured(frame)
                            lastEmitMs = nowMs
                        } finally {
                            frame.release()
                        }
                    } catch (_: Throwable) {
                        // Drop transient frame error and keep streaming
                    } finally {
                        if (raw != null && !raw.isRecycled) runCatching { raw.recycle() }
                    }
                }
            }
            if (running && handler === owner) {
                val frameMs = (1000L / fps).coerceAtLeast(33L)
                owner.postDelayed(this, (frameMs - (android.os.SystemClock.uptimeMillis() - nowMs)).coerceAtLeast(1L))
            }
        }
    }

    private fun bitmapToI420(bmp: android.graphics.Bitmap, w: Int, h: Int): org.webrtc.JavaI420Buffer {
        val count = w * h
        // libwebrtc uses the source row stride. Some bitmap allocators pad each row.
        val nativeBuf = runCatching {
            val stride = bmp.rowBytes
            val neededBytes = stride * h
            val abgr = abgrScratch?.takeIf { it.capacity() >= neededBytes }
                ?: ByteBuffer.allocateDirect(neededBytes).also { abgrScratch = it }
            abgr.clear()
            bmp.copyPixelsToBuffer(abgr)
            abgr.rewind()
            val out = org.webrtc.JavaI420Buffer.allocate(w, h)
            try {
                org.webrtc.YuvHelper.ABGRToI420(
                    abgr, stride,
                    out.dataY, out.strideY,
                    out.dataU, out.strideU,
                    out.dataV, out.strideV,
                    w, h,
                )
                out
            } catch (failure: Throwable) {
                out.release()
                throw failure
            }
        }.getOrNull()
        if (nativeBuf != null) return nativeBuf

        val uvCount = (w shr 1) * (h shr 1)
        if (yScratch.size != count) yScratch = ByteArray(count)
        if (uScratch.size != uvCount) uScratch = ByteArray(uvCount)
        if (vScratch.size != uvCount) vScratch = ByteArray(uvCount)
        if (argbScratch.size != count) argbScratch = IntArray(count)
        bmp.getPixels(argbScratch, 0, w, 0, 0, w, h)
        argbToI420Planes(argbScratch, w, h, yScratch, uScratch, vScratch)
        return packPlanesToI420(yScratch, uScratch, vScratch, w, h)
    }

    private fun packPlanesToI420(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        w: Int,
        h: Int,
    ): org.webrtc.JavaI420Buffer {
        val buf = org.webrtc.JavaI420Buffer.allocate(w, h)
        copyPlane(yPlane, w, h, buf.dataY, buf.strideY)
        val cw = w shr 1
        val ch = h shr 1
        copyPlane(uPlane, cw, ch, buf.dataU, buf.strideU)
        copyPlane(vPlane, cw, ch, buf.dataV, buf.strideV)
        return buf
    }

    private fun copyPlane(src: ByteArray, rowW: Int, rows: Int, dst: ByteBuffer, dstStride: Int) {
        dst.position(0)
        if (dstStride == rowW) {
            dst.put(src, 0, rowW * rows)
        } else {
            var srcOff = 0
            for (r in 0 until rows) {
                dst.position(r * dstStride)
                dst.put(src, srcOff, rowW)
                srcOff += rowW
            }
        }
        dst.position(0)
    }

    override fun initialize(
        surfaceTextureHelper: org.webrtc.SurfaceTextureHelper?,
        applicationContext: android.content.Context?,
        capturerObserver: org.webrtc.CapturerObserver?,
    ) {
        observer = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        targetW = width.coerceAtLeast(2)
        targetH = height.coerceAtLeast(2)
        targetFps = framerate.coerceIn(5, 30)
        if (running) return
        running = true
        val t = android.os.HandlerThread("SolVdWebRtcCap").apply { start() }
        thread = t
        val h = android.os.Handler(t.looper)
        handler = h
        observer?.onCapturerStarted(true)
        h.post(pump)
    }

    override fun stopCapture() {
        running = false
        replaceCache(null)
        handler?.removeCallbacks(pump)
        observer?.onCapturerStopped()
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        targetW = width.coerceAtLeast(2)
        targetH = height.coerceAtLeast(2)
        targetFps = framerate.coerceIn(5, 30)
        replaceCache(null)
    }

    override fun dispose() {
        stopCapture()
        observer = null
        abgrScratch = null
        argbScratch = IntArray(0)
        yScratch = ByteArray(0)
        uScratch = ByteArray(0)
        vScratch = ByteArray(0)
        scaledCanvas = null
        scaledBitmap?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        scaledBitmap = null
        idlePlaceholder?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        idlePlaceholder = null
    }

    override fun isScreencast(): Boolean = true

    companion object {
        /** Fast pure-JVM BT.601 ARGB_8888 -> tightly packed I420 plane converter (zero JNI per-pixel overhead). */
        internal fun argbToI420Planes(
            argb: IntArray,
            w: Int,
            h: Int,
            yOut: ByteArray,
            uOut: ByteArray,
            vOut: ByteArray,
        ) {
            val cw = w shr 1
            var yIdx = 0
            var uvIdx = 0
            for (j in 0 until h) {
                val evenRow = (j and 1) == 0
                val rowOff = j * w
                for (i in 0 until w) {
                    val px = argb[rowOff + i]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                    yOut[yIdx++] = y.coerceIn(0, 255).toByte()
                    if (evenRow && (i and 1) == 0) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        uOut[uvIdx] = u.coerceIn(0, 255).toByte()
                        vOut[uvIdx] = v.coerceIn(0, 255).toByte()
                        uvIdx++
                    }
                }
                if (evenRow) {
                    // Align uvIdx to exact chroma row boundary if w was odd (defensive)
                    uvIdx = ((j shr 1) + 1) * cw
                }
            }
        }
    }
}
