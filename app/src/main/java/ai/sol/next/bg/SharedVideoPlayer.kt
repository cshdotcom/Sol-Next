// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.BuildConfig
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Private, same-process AVC preview. The Surface is owned by SurfaceHolder.
 * A false readiness signal restores the normal preview. The caller must also
 * hide this layer immediately on revocation, independently of decoder teardown.
 */
internal class SharedVideoPlayer(
    private val feed: SharedFrameStream,
    private val target: Surface,
    private val allowSoftware: Boolean = false,
    private val onRendered: (Long) -> Unit,
    private val onStopped: () -> Unit,
) : AutoCloseable {
    @Volatile var rendered = 0L
        private set

    private val software = BuildConfig.DEBUG && allowSoftware
    private val started = AtomicBoolean()
    private val closing = AtomicBoolean()

    // The encoder has exactly one output worker. Retain the headers separately
    // so dropping an entire stale GOP cannot remove the decoder configuration.
    private class Frame(val packet: SharedVideoEncoder.Packet, val generation: Long)
    private val queue = ArrayBlockingQueue<Frame>(8)
    private val generation = AtomicLong()
    private val needKey = AtomicBoolean()
    private val headers = ArrayList<ByteArray>(2)
    private var waitingForKey = true
    private var receivedFrame = false

    fun start() {
        if (started.compareAndSet(false, true)) Thread(::play, "sol-shared-player").start()
    }

    override fun close() {
        closing.set(true)
    }

    private fun accept(packet: SharedVideoEncoder.Packet) {
        if (closing.get()) return
        if (packet.config) {
            // A changed stream requires a new display grant and decoder.
            if (receivedFrame || headers.size >= 2) closing.set(true)
            else headers.add(packet.bytes)
            return
        }
        if (waitingForKey && !packet.keyFrame) {
            needKey.set(true)
            return
        }
        receivedFrame = true
        waitingForKey = false
        if (queue.offer(Frame(packet, generation.get()))) return
        // Never block capture or feed delta pictures that reference discarded
        // packets. Suppress outstanding output until the next clean key frame.
        val next = generation.incrementAndGet()
        queue.clear()
        if (packet.keyFrame) queue.offer(Frame(packet, next))
        else {
            waitingForKey = true
            needKey.set(true)
        }
    }

    private fun active(output: SharedVideoEncoder): Boolean =
        !closing.get() && target.isValid && feed.videoCurrent(output)

    private fun play() {
        var encoder: SharedVideoEncoder? = null
        var decoder: MediaCodec? = null
        try {
            if (closing.get() || !target.isValid) return
            val output = feed.openVideo(software, { closing.set(true) }, ::accept) ?: return
            encoder = output
            output.requestKeyFrame()
            val deadline = SystemClock.uptimeMillis() + 2500L
            while (active(output) && SystemClock.uptimeMillis() < deadline) {
                if (needKey.getAndSet(false)) output.requestKeyFrame()
                val first = queue.poll(30, TimeUnit.MILLISECONDS) ?: continue
                if (!first.packet.keyFrame || first.generation != generation.get()) continue
                // The offer/poll handoff also publishes the immutable CSD list.
                val codec = openDecoder(output) ?: return
                decoder = codec
                decode(codec, output, first)
                return
            }
        } catch (_: Exception) {
            // A driver rejection or detached Surface restores the normal UI.
        } finally {
            closing.set(true)
            runCatching { onStopped() }
            encoder?.let { output -> runCatching { feed.stopVideo(output) } }
            queue.clear()
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
        }
    }

    private fun openDecoder(output: SharedVideoEncoder): MediaCodec? {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && !it.isAlias && (it.isHardwareAccelerated || software) &&
                it.supportedTypes.any { type -> type.equals(mime, ignoreCase = true) } }
            .sortedByDescending { it.isHardwareAccelerated }
        for (info in candidates) {
            if (!active(output)) break
            val codec = try {
                val caps = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
                if (!caps.isSizeSupported(output.width, output.height)) continue
                MediaCodec.createByCodecName(info.name)
            } catch (_: Exception) {
                continue
            }
            try {
                val format = MediaFormat.createVideoFormat(mime, output.width, output.height).apply {
                    if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (headers.size == 2) headers.forEachIndexed { i, data ->
                        setByteBuffer("csd-$i", ByteBuffer.wrap(data))
                    }
                }
                codec.configure(format, target, null, 0)
                codec.setOnFrameRenderedListener({ _, _, nanoTime ->
                    if (active(output)) onRendered(nanoTime)
                }, android.os.Handler(android.os.Looper.getMainLooper()))
                codec.start()
                return codec
            } catch (_: Exception) {
                runCatching { codec.release() }
            }
        }
        return null
    }

    private fun decode(codec: MediaCodec, output: SharedVideoEncoder, initial: Frame) {
        val info = MediaCodec.BufferInfo()
        // A driver may supply both AVC parameter sets in a single Annex B buffer.
        var config = headers.singleOrNull()
        var next: Frame? = initial
        var acceptedGeneration = -1L
        var keyPts = Long.MAX_VALUE
        var queuedPts = Long.MIN_VALUE
        var outputPts = Long.MIN_VALUE
        var checkedAt = SystemClock.uptimeMillis()
        var lastEpoch = feed.frameEpoch
        var lastCount = 0L
        var missed = 0

        while (active(output)) {
            if (needKey.getAndSet(false)) output.requestKeyFrame()
            if (next == null) {
                next = if (queuedPts <= outputPts) queue.poll(25, TimeUnit.MILLISECONDS) else queue.poll()
            }
            val frame = next
            if (frame != null) {
                val packet = frame.packet
                if (frame.generation != generation.get() ||
                    (frame.generation != acceptedGeneration && !packet.keyFrame)) {
                    next = null
                } else {
                    val slot = codec.dequeueInputBuffer(1000L)
                    if (slot >= 0) {
                        if (!active(output)) return
                        val header = config
                        val bytes = header ?: packet.bytes
                        val data = checkNotNull(codec.getInputBuffer(slot))
                        data.clear()
                        data.put(bytes)
                        if (header != null) {
                            codec.queueInputBuffer(slot, 0, header.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                            config = null
                        } else {
                            codec.queueInputBuffer(slot, 0, bytes.size, packet.ptsUs, 0)
                            if (frame.generation != acceptedGeneration) {
                                acceptedGeneration = frame.generation
                                keyPts = packet.ptsUs
                            }
                            queuedPts = packet.ptsUs
                            next = null
                        }
                    }
                }
            }

            val waitUs = if (queue.isEmpty() && queuedPts > outputPts) 1500L else 0L
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index >= 0) {
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val pts = info.presentationTimeUs
                val show = !eos && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                    pts >= keyPts && pts > outputPts && acceptedGeneration == generation.get() && active(output)
                codec.releaseOutputBuffer(index, show)
                if (eos) return
                if (show) {
                    outputPts = pts
                    rendered++
                }
            }

            // Static screens may legitimately stop producing buffers. Only
            // fail after consecutive windows with input but no decoder output.
            val now = SystemClock.uptimeMillis()
            if (now - checkedAt >= 1000L) {
                val epoch = feed.frameEpoch
                val expected = rendered == 0L || epoch > lastEpoch || queuedPts > outputPts
                missed = if (expected && rendered == lastCount) missed + 1 else 0
                if (missed >= 2) return
                checkedAt = now
                lastEpoch = epoch
                lastCount = rendered
            }
        }
    }
}
