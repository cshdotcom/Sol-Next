// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * On-demand, in-process AVC output. Open on a worker, render only accepted source
 * frames to [surface], then detach the producer before closing. The caller owns
 * the share grant and must recheck it at submission and consumption. No file,
 * network sink, audio track, frame repetition or retained packet queue.
 *
 * Packet callbacks run serially on the output worker after the codec buffer
 * has been returned. Do not block them or hold an input/display lock.
 */
internal class SharedVideoEncoder private constructor(
    private val codec: MediaCodec,
    val surface: Surface,
    val width: Int,
    val height: Int,
    val fps: Int,
    sourceHz: Int,
    val codecName: String,
    val hardware: Boolean,
    performancePoint: Boolean,
    private val onError: (Throwable) -> Unit,
    private val onPacket: (Packet) -> Unit,
) : AutoCloseable {
    /** Negotiated targets only. Measured throughput comes from distinct media packets. */
    val selection = "requested=${width}x${height}@$sourceHz selected=${width}x${height}@$fps " +
        "hardware=$hardware performance_point=$performancePoint"

    /** [ptsUs] comes from the codec. Only media packets have meaningful PTS. */
    class Packet(val bytes: ByteArray, val ptsUs: Long, val keyFrame: Boolean, val config: Boolean)

    private val closed = AtomicBoolean()
    private val released = CountDownLatch(1)
    private val syncRequested = AtomicBoolean()
    private val gate = FrameGate(fps, sourceHz)
    private val output = Thread(::drain, "sol-shared-avc")

    fun shouldSubmit(timestampNs: Long): Boolean = !closed.get() && gate.accept(timestampNs)

    fun requestKeyFrame() {
        if (!closed.get()) syncRequested.set(true)
    }

    /** Stop accepting frames immediately. Release belongs exclusively to the drain thread. */
    override fun close() {
        closed.set(true)
    }

    fun awaitClosed(timeoutMs: Long): Boolean =
        Thread.currentThread() !== output && released.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)

    private fun emit(packet: Packet) {
        if (!closed.get()) onPacket(packet)
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var formatHasConfig = false
        var verifiedFormat = false
        try {
            while (!closed.get()) {
                if (syncRequested.getAndSet(false)) {
                    // A codec that ignores this request still emits periodic IDRs.
                    runCatching {
                        codec.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    }
                }
                when (val index = codec.dequeueOutputBuffer(info, 10_000L)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        requireGeometry(format, width, height)
                        verifiedFormat = true
                        formatHasConfig = false
                        for (name in listOf("csd-0", "csd-1")) {
                            val data = format.getByteBuffer(name)?.duplicate() ?: continue
                            if (!data.hasRemaining()) continue
                            emit(Packet(copy(data), 0L, false, true))
                            formatHasConfig = true
                        }
                    }
                    in 0..Int.MAX_VALUE -> {
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val packet = try {
                            if (!verifiedFormat) {
                                requireGeometry(codec.getOutputFormat(index), width, height)
                                verifiedFormat = true
                            }
                            // Android may also return the format CSD as a codec-config buffer.
                            if (info.size > 0 && !(config && formatHasConfig)) {
                                val data = checkNotNull(codec.getOutputBuffer(index))
                                data.limit(info.offset + info.size)
                                data.position(info.offset)
                                Packet(copy(data), info.presentationTimeUs, key, config)
                            } else null
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                        if (packet != null) emit(packet)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (failure: Exception) {
            if (closed.compareAndSet(false, true)) runCatching { onError(failure) }
        } finally {
            closed.set(true)
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface.release() }
            released.countDown()
        }
    }

    private fun copy(data: ByteBuffer): ByteArray = ByteArray(data.remaining()).also { data.get(it) }

    /** Phase-locked deadline. A late callback must not halve 144 Hz or cause
     * multiple catch-up submissions after a static screen resumes. */
    internal class FrameGate(fps: Int, sourceHz: Int = Int.MAX_VALUE) {
        private val native = sourceHz <= fps
        private val period = 1_000_000_000L / fps.coerceIn(1, 144)
        private val tolerance = minOf(period / 4, 2_000_000L)
        private var seen = -1L
        private var due = 0L

        @Synchronized fun accept(timestampNs: Long): Boolean {
            if (timestampNs <= seen) return false
            seen = timestampNs
            // The source is already display-paced. A delayed vsync followed
            // by an early one still represents two different pictures.
            if (native) return true
            if (timestampNs + tolerance < due) return false
            due = if (due == 0L || timestampNs - due >= period) timestampNs + period else due + period
            return true
        }
    }

    internal data class Target(val width: Int, val height: Int, val fps: Int)

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Only rate can vary. Reject misalignment instead of trimming source pixels. */
        internal fun targets(width: Int, height: Int, fps: Int, alignW: Int, alignH: Int): List<Target> {
            if (minOf(width, height, fps, alignW, alignH) <= 0) return emptyList()
            if (width % alignW != 0 || height % alignH != 0 || width % 2 != 0 || height % 2 != 0) {
                return emptyList()
            }
            return listOf(fps.coerceAtMost(144), 120, 90, 60, 48, 30, 24, 15)
                .filter { it <= fps }.distinct().map { Target(width, height, it) }
        }

        internal fun exactGeometry(
            width: Int, height: Int, actualWidth: Int, actualHeight: Int,
            left: Int, top: Int, right: Int, bottom: Int,
        ): Boolean = width > 0 && height > 0 && width == actualWidth && height == actualHeight &&
            left == 0 && top == 0 && right == width - 1 && bottom == height - 1

        private fun requireGeometry(format: MediaFormat, width: Int, height: Int) {
            // Crop bounds are inclusive. Literal keys also work before API 33.
            check(exactGeometry(width, height,
                format.getInteger(MediaFormat.KEY_WIDTH, 0),
                format.getInteger(MediaFormat.KEY_HEIGHT, 0),
                format.getInteger("crop-left", 0), format.getInteger("crop-top", 0),
                format.getInteger("crop-right", width - 1), format.getInteger("crop-bottom", height - 1)
            )) { "AVC codec changed the requested ${width}x$height frame geometry" }
        }

        private data class Candidate(
            val info: MediaCodecInfo, val target: Target, val bitrate: Int, val performancePoint: Boolean,
        )

        // Some drivers claim the entire level matrix, but reject every actual
        // configuration above 60 Hz. Reserve attempts for lower rates too.
        internal fun probePlan(supported: List<Target>): List<Target> {
            val best = supported.firstOrNull() ?: return emptyList()
            return supported.filter { it.width == best.width && it.height == best.height && it.fps in 1..144 }
                .distinct().sortedByDescending { it.fps }
        }

        private fun candidates(width: Int, height: Int, fps: Int, allowSoftware: Boolean): List<Candidate> {
            val options = mutableListOf<Candidate>()
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in infos) {
                if (!info.isEncoder || info.isAlias || (!allowSoftware && !info.isHardwareAccelerated)) continue
                if (info.supportedTypes.none { it.equals(MIME, ignoreCase = true) }) continue
                val caps = runCatching { info.getCapabilitiesForType(MIME) }.getOrNull() ?: continue
                if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
                val video = caps.videoCapabilities ?: continue
                // Include the exact device ceiling (e.g. 72 Hz) ahead of lower standard tiers.
                val ceiling = runCatching { video.getSupportedFrameRatesFor(width, height).upper.toInt() }
                    .getOrNull()?.takeIf { it > 0 } ?: fps
                val targets = targets(width, height, minOf(ceiling, fps), video.widthAlignment, video.heightAlignment)
                val points = runCatching { video.supportedPerformancePoints }.getOrNull().orEmpty()
                val supported = targets.filter { (w, h, hz) ->
                    runCatching { video.areSizeAndRateSupported(w, h, hz.toDouble()) }.getOrDefault(false)
                }
                for (target in probePlan(supported)) {
                    val (w, h, hz) = target
                    val requested = (w.toDouble() * h * hz * 0.09).roundToInt().coerceAtLeast(500_000)
                    val covered = runCatching {
                        val point = MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, hz)
                        points.any { it.covers(point) }
                    }.getOrDefault(false)
                    options.add(Candidate(info, target, video.bitrateRange.clamp(requested), covered))
                }
            }
            return options.sortedWith(
                compareByDescending<Candidate> { it.info.isHardwareAccelerated }
                    .thenByDescending { it.target.fps }
                    .thenByDescending { it.performancePoint }
            )
        }

        /**
         * No supported encoder yields null. A failed attempt always releases both
         * resources before trying another device profile. Do not probe the entire
         * capability matrix on a busy codec or an exhausted device.
         */
        fun open(
            width: Int, height: Int, fps: Int,
            allowSoftware: Boolean = false,
            onError: (Throwable) -> Unit = {},
            onPacket: (Packet) -> Unit,
        ): SharedVideoEncoder? {
            if (minOf(width, height, fps) <= 0) return null
            val testSoftware = allowSoftware && ai.sol.next.BuildConfig.DEBUG
            val options = runCatching { candidates(width, height, fps, testSoftware) }.getOrNull() ?: return null
            val unavailable = mutableSetOf<String>()
            for ((info, target, bitrate, covered) in options) {
                if (info.name in unavailable) continue
                val (w, h, hz) = target
                val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, hz)
                    if (info.isHardwareAccelerated) setInteger(MediaFormat.KEY_OPERATING_RATE, hz)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    // Request first output after a single input on drivers that
                    // support the optional encoder latency hint.
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                val codec = try {
                    MediaCodec.createByCodecName(info.name)
                } catch (_: Exception) {
                    unavailable.add(info.name)
                    continue
                }
                var input: Surface? = null
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    requireGeometry(codec.inputFormat, width, height)
                    input = codec.createInputSurface()
                    codec.start()
                    val encoder = SharedVideoEncoder(
                        codec, input, w, h, hz, fps, info.name, info.isHardwareAccelerated, covered, onError, onPacket,
                    )
                    encoder.output.start()
                    return encoder
                } catch (failure: Exception) {
                    runCatching { codec.release() }
                    runCatching { input?.release() }
                    if (failure is MediaCodec.CodecException && failure.isTransient) unavailable.add(info.name)
                }
            }
            return null
        }
    }
}
