// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bg.SharedVideoEncoder
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Local receiver for the synthetic private display only. A bounded nonblocking
 * input isolates the sender from decoder stalls. No images, compressed bytes
 * or per-frame traces are kept after the test finishes.
 */
internal class SharedVideoReceiver(width: Int = 0, height: Int = 0, private val onDecode: () -> Unit = {}) : AutoCloseable {
    data class Stats(
        val frames: Int, val changes: Int, val dropped: Int, val badPts: Int,
        val firstMs: Long, val p95Ms: Long, val error: String?,
        val width: Int = 0, val height: Int = 0, val layout: String = "unknown",
    )

    private data class Received(val packet: SharedVideoEncoder.Packet, val receivedNs: Long)
    private val dimensions = AtomicReference<Pair<Int, Int>?>()
    private val configured = CountDownLatch(1)
    private val packets = ArrayBlockingQueue<Received>(32)
    private val finishing = AtomicBoolean()
    private val abort = AtomicBoolean()
    private val stopped = CountDownLatch(1)
    private val dropped = AtomicInteger()
    private val histogram = IntArray(5_001)
    private var timed = 0
    private var frames = 0
    private var changes = 0
    private var badPts = 0
    private var firstMs = -1L
    private var firstArrival = -1L
    private var lastPts = Long.MIN_VALUE
    private var previousMask: Long? = null
    private var error: String? = null
    private var visibleWidth = 0
    private var visibleHeight = 0
    private var layout = "unknown"
    private var formatCrop: Rect? = null
    private val pending = LinkedHashMap<Long, Long>()

    init {
        if (width != 0 || height != 0) configure(width, height)
        Thread(::receive, "sol-test-avc-rx").apply { isDaemon = true }.start()
    }

    fun configure(width: Int, height: Int) {
        require(width > 0 && height > 0)
        check(dimensions.compareAndSet(null, width to height))
        configured.countDown()
    }

    /** The sender transfers immutable packet bytes. No decoding or I/O on this path. */
    fun offer(packet: SharedVideoEncoder.Packet) {
        if (finishing.get() || !packets.offer(Received(packet, SystemClock.elapsedRealtimeNanos()))) {
            dropped.incrementAndGet()
        }
    }

    fun finish(): Stats {
        finishing.set(true)
        configured.countDown()
        if (!stopped.await(2500, TimeUnit.MILLISECONDS)) {
            abort.set(true)
            return Stats(0, 0, dropped.get(), 0, -1, -1, "AVC receiver timeout")
        }
        var count = 0
        val p95 = if (timed == 0) -1 else histogram.indexOfFirst {
            count += it
            count >= (timed * 95 + 99) / 100
        }
        return Stats(frames, changes, dropped.get(), badPts, firstMs, p95.toLong(), error,
            visibleWidth, visibleHeight, layout)
    }

    override fun close() {
        finish()
    }

    private fun receive() {
        var decoder: MediaCodec? = null
        try {
            configured.await()
            val (width, height) = checkNotNull(dimensions.get()) { "Missing video dimensions" }
            val mime = MediaFormat.MIMETYPE_VIDEO_AVC
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            // Attach SPS/PPS before start. A combined config packet is also
            // valid Annex B and can be submitted as a single config buffer.
            val config = ArrayList<ByteArray>(2)
            var first: Received? = null
            while (!abort.get() && first == null) {
                val entry = packets.poll(10, TimeUnit.MILLISECONDS)
                if (entry == null) {
                    check(!finishing.get()) { "No AVC media packets" }
                } else if (entry.packet.config) {
                    check(config.size < 4) { "Too many AVC config packets" }
                    config.add(entry.packet.bytes)
                } else {
                    first = entry
                }
            }
            val initial = checkNotNull(first)
            firstArrival = initial.receivedNs
            if (config.size == 2) {
                config.forEachIndexed { index, bytes -> format.setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
                config.clear()
            }
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()
            decode(decoder, config, initial)
        } catch (failure: Exception) {
            error = "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(160)}"
        } finally {
            finishing.set(true)
            dropped.addAndGet(pending.size + packets.size)
            pending.clear()
            packets.clear()
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            stopped.countDown()
        }
    }

    private fun decode(codec: MediaCodec, config: List<ByteArray>, first: Received) {
        val info = MediaCodec.BufferInfo()
        var next: Received? = first
        var nextConfig = 0
        var ended = false
        var lastSubmitted = 0L
        while (!abort.get()) {
            if (!ended) {
                if (next == null) {
                    next = if (pending.isEmpty() && !finishing.get()) packets.poll(5, TimeUnit.MILLISECONDS)
                        else packets.poll()
                }
                val item = next
                if (item != null || finishing.get()) {
                    val index = codec.dequeueInputBuffer(1_000)
                    if (index >= 0) {
                        if (item == null) {
                            codec.queueInputBuffer(index, 0, 0, lastSubmitted + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            ended = true
                        } else {
                            val extra = nextConfig < config.size
                            val packet = item.packet
                            val bytes = if (extra) config[nextConfig++] else packet.bytes
                            val isConfig = extra || packet.config
                            val flags = if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                            val pts = if (isConfig) 0L else packet.ptsUs
                            val buffer = checkNotNull(codec.getInputBuffer(index))
                            buffer.clear()
                            buffer.put(bytes)
                            codec.queueInputBuffer(index, 0, bytes.size, pts, flags)
                            if (!isConfig) {
                                if (pending.put(pts, item.receivedNs) != null) badPts++
                                lastSubmitted = pts
                                if (pending.size > 64) {
                                    pending.remove(pending.keys.first())
                                    dropped.incrementAndGet()
                                }
                            }
                            if (!extra) next = null
                        }
                    }
                }
            }
            val waitUs = if (ended) 5_000L else if (pending.isNotEmpty() && packets.isEmpty()) 800L else 0L
            val out = codec.dequeueOutputBuffer(info, waitUs)
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // The decoder may change allocation and crop mid-stream.
                formatCrop = cropOf(codec.outputFormat)
                layout = "unknown"
            }
            if (out >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        observe(codec, out, info)
                    }
                } finally {
                    codec.releaseOutputBuffer(out, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }

    // MediaFormat right/bottom are inclusive; Image.cropRect uses exclusive edges.
    private fun cropOf(format: MediaFormat): Rect {
        val w = format.getInteger(MediaFormat.KEY_WIDTH)
        val h = format.getInteger(MediaFormat.KEY_HEIGHT)
        return Rect(
            format.getInteger(MediaFormat.KEY_CROP_LEFT, 0),
            format.getInteger(MediaFormat.KEY_CROP_TOP, 0),
            format.getInteger(MediaFormat.KEY_CROP_RIGHT, w - 1) + 1,
            format.getInteger(MediaFormat.KEY_CROP_BOTTOM, h - 1) + 1,
        ).also {
            check(!it.isEmpty && it.left >= 0 && it.top >= 0 && it.right <= w && it.bottom <= h) {
                "Invalid decoded crop $it for ${w}x$h"
            }
        }
    }

    private fun verifySize(w: Int, h: Int, crop: Rect) {
        val expected = checkNotNull(dimensions.get())
        visibleWidth = crop.width()
        visibleHeight = crop.height()
        if (layout == "unknown") layout = "buffer=${w}x$h crop_ltrb_exclusive=${crop.left},${crop.top},${crop.right},${crop.bottom}"
        check(crop.left >= 0 && crop.top >= 0 && crop.right <= w && crop.bottom <= h &&
            visibleWidth == expected.first && visibleHeight == expected.second) {
            "Decoded ${visibleWidth}x$visibleHeight instead of ${expected.first}x${expected.second} ($layout)"
        }
    }

    private fun observe(codec: MediaCodec, output: Int, info: MediaCodec.BufferInfo) {
        val now = SystemClock.elapsedRealtimeNanos()
        val pts = info.presentationTimeUs
        val arrival = pending.remove(pts)
        if (pts <= lastPts || arrival == null) badPts++
        lastPts = pts
        if (arrival != null) {
            val elapsed = ((now - arrival) / 1_000_000L).coerceIn(0L, histogram.lastIndex.toLong())
            histogram[elapsed.toInt()]++
            timed++
        }
        val mask = codec.getOutputImage(output)?.use { image ->
            val y = image.planes[0]
            val imageCrop = image.cropRect
            // Some decoders expose a padded allocation via Image and the visible
            // rectangle solely via MediaFormat. Never crop to the requested size.
            val crop = if (imageCrop.width() == image.width && imageCrop.height() == image.height)
                formatCrop?.takeIf { imageCrop.contains(it) } ?: imageCrop else imageCrop
            verifySize(image.width, image.height, crop)
            val bytes = y.buffer
            val offset = bytes.position() + crop.centerY() * y.rowStride + crop.left * y.pixelStride
            brightColumns(bytes, offset, y.pixelStride, crop.width())
        } ?: run {
            // Flexible YUV byte buffers expose the full resolution Y plane first.
            val bytes = checkNotNull(codec.getOutputBuffer(output))
            val format = codec.getOutputFormat(output)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val stride = format.getInteger(MediaFormat.KEY_STRIDE, width).coerceAtLeast(width)
            val crop = cropOf(format)
            verifySize(width, height, crop)
            brightColumns(bytes, info.offset + crop.centerY() * stride + crop.left, 1, crop.width())
        }
        if (frames == 0) firstMs = (now - firstArrival) / 1_000_000L
        if (previousMask != null && mask != previousMask) changes++
        previousMask = mask
        frames++
        onDecode()
    }

    // The probe moves a yellow stripe across a blue background. Sample 64
    // locations across its center line. Thresholding ignores minor codec noise.
    private fun brightColumns(y: ByteBuffer, offset: Int, pixelStride: Int, width: Int): Long {
        var mask = 0L
        for (i in 0 until 64) {
            val x = (2 * i + 1) * width / 128
            if ((y.get(offset + pixelStride * x).toInt() and 255) > 145) mask = mask or (1L shl i)
        }
        return mask
    }
}
