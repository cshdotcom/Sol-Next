// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.os.SolOsAccessibilityService
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.roundToInt

/**
 * Local, conflated notifications only. Pixels stay in the display's existing frame ring.
 * A wakeup never authorizes a screenshot or input. Both still require the full lease check.
 */
internal class SharedFrameStream(private val display: SolVirtualDisplay, private val pkg: String) :
    AutoCloseable, SolVirtualDisplay.SharedFrameListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closed = AtomicBoolean()
    private val lastEvent = MutableStateFlow(0L)
    private val measured = MutableStateFlow(0)
    val fps = measured.asStateFlow()
    enum class Pace { STARTING, WAITING, LOW_INPUT, CAPTURE_SLOW, THERMAL, LIVE }
    internal data class Rate(val fps: Int, val pace: Pace)
    private val startedMs = SystemClock.uptimeMillis()
    private val currentRate = MutableStateFlow(Rate(0, Pace.STARTING))
    val rate = currentRate.asStateFlow()
    private val timings = SharedFrameTimings()
    val lastUiUptimeMs get() = lastEvent.value
    @Volatile var lastPublicationMs = 0L
        private set
    val frameEpoch get() = display.frameEpoch
    internal val targetHz get() = display.sharedTargetHz
    internal val nativeWidth get() = display.bufferWidth
    internal val nativeHeight get() = display.bufferHeight
    private val local = java.util.concurrent.atomic.AtomicReference<LocalStream?>()
    private val localRate = MutableStateFlow<Int?>(null)
    val submittedFps = localRate.asStateFlow()

    /** A local video subscription is scoped to the specific share and holder.
     * It never exports pixels or grants access to any input or model route. */
    internal inner class LocalStream(
        val surface: android.view.Surface,
        private val onState: (Boolean) -> Unit,
        private val onFrame: (Long) -> Unit,
        private val onFailure: () -> Unit,
    ) : AutoCloseable {
        @Volatile private var tee: SolGpuVirtualDisplayTee? = null
        private val active = AtomicBoolean()
        private val shown = AtomicBoolean()
        private val samples = SharedFrameTimings()
        fun rate(now: Long) = if (shown.get()) samples.rate(startedMs, now, false).fps else null

        fun start() {
            if (!active.compareAndSet(false, true)) return
            local.getAndSet(this)?.close()
            if (closed.get()) { close(); return }
            scope.launch(Dispatchers.IO) {
                val source = runCatching { display.videoSource(this@SharedFrameStream) }.getOrNull()
                tee = source
                if (source == null || !attached(source) || !source.addLocal(this@LocalStream)) failed()
            }
        }

        fun attached(source: SolGpuVirtualDisplayTee) =
            !closed.get() && active.get() && local.get() === this && surface.isValid && source === tee

        fun allowed(source: SolGpuVirtualDisplayTee) =
            attached(source) && display.videoAllowed(this@SharedFrameStream, source)

        fun submitted(now: Long) {
            if (!active.get() || closed.get()) return
            samples.publish(now, SystemClock.uptimeMillis())
            onFrame(now)
            if (shown.compareAndSet(false, true)) onState(true)
        }

        fun hide() {
            if (shown.compareAndSet(true, false)) onState(false)
        }

        // The first texture can precede the verified capture of an idle page.
        fun published() {
            if (!shown.get()) tee?.let { if (allowed(it)) it.refreshLocal(this) }
        }

        fun failed() {
            if (active.get() && !closed.get() && local.get() === this) onFailure()
            close()
        }

        override fun close() {
            if (!active.compareAndSet(true, false)) return
            local.compareAndSet(this, null)
            tee?.removeLocal(this)
            hide()
        }
    }
    private val videoLock = Any()
    @Volatile private var video: Pair<SolGpuVirtualDisplayTee, SharedVideoEncoder>? = null
    private val outputRate = MutableStateFlow<Int?>(null)
    internal val hasVideoSubscriber get() = video != null
    val videoFps = outputRate.asStateFlow()
    internal fun videoVisible(view: Any, visible: Boolean) = display.videoVisible(this, view, visible)
    @Volatile private var videoSamples: SharedFrameTimings? = null

    internal fun videoCurrent(output: SharedVideoEncoder): Boolean {
        val active = video ?: return false
        return !closed.get() && active.second === output && display.videoAllowed(this, active.first)
    }

    internal fun stopVideo(output: SharedVideoEncoder) {
        synchronized(videoLock) {
            val active = video ?: return
            if (active.second !== output) return
            video = null
            videoSamples = null
            outputRate.value = null
            active.first.removeVideo(output)
        }
    }

    /** Local, explicitly subscribed video only. A model request still goes
     * through the normal per-frame grant, content and UI safety checks. */
    internal fun openVideo(
        allowSoftware: Boolean = false,
        onError: (Throwable) -> Unit = {},
        onPacket: (SharedVideoEncoder.Packet) -> Unit,
    ): SharedVideoEncoder? {
        if (closed.get() || !display.sharingWith(this)) return null
        val source = display.videoSource(this) ?: return null
        fun allowed() = !closed.get() && display.videoAllowed(this, source)
        if (!allowed()) return null
        val samples = SharedFrameTimings()
        val output = SharedVideoEncoder.open(
            display.bufferWidth, display.bufferHeight, display.sharedTargetHz,
            allowSoftware = allowSoftware && ai.sol.next.BuildConfig.DEBUG,
            onError = onError,
        ) { packet ->
            if (allowed()) {
                if (!packet.config) samples.publish(packet.ptsUs, SystemClock.uptimeMillis())
                onPacket(packet)
            }
        } ?: return null
        synchronized(videoLock) {
            if (!allowed()) { output.close(); return null }
            video?.let { (tee, prior) -> tee.removeVideo(prior) }
            if (!source.offerVideo(output, ::allowed) { onError(IllegalStateException("Video input surface unavailable")) }) {
                output.close()
                return null
            }
            video = source to output
            videoSamples = samples
        }
        return output
    }

    override fun onBufferAvailable(uptimeMs: Long) {
        if (!closed.get()) timings.arrive(uptimeMs)
    }

    override fun onSharedFrame(epoch: Long, publishedUptimeMs: Long) {
        if (!closed.get()) {
            lastPublicationMs = publishedUptimeMs
            timings.publish(epoch, publishedUptimeMs)
            local.get()?.published()
        }
    }

    init {
        display.beginSharedRead(this)
        scope.launch {
            SolOsAccessibilityService.uiEvents.collect { event ->
                if (event.displayId == display.displayId && event.pkg == pkg && !display.isSecureProtected) {
                    lastEvent.value = event.timestampMs
                }
            }
        }
        scope.launch {
            var at = startedMs
            while (isActive && display.aliveCached && !display.isSecureProtected) {
                delay(250)
                if (!isActive || closed.get() || display.isSecureProtected) break
                val now = SystemClock.uptimeMillis()
                val reading = timings.rate(startedMs, now, display.sharedThermallyLimited)
                currentRate.value = reading
                measured.value = reading.fps
                localRate.value = local.get()?.rate(now)
                synchronized(videoLock) {
                    outputRate.value = videoSamples?.rate(startedMs, now, display.sharedThermallyLimited)?.fps
                }
                if (now - at < 1000L) continue
                val sample = timings.drain()
                if (sample.count > 0 && ai.sol.next.BuildConfig.DEBUG) {
                    // Only publication times. No screen content, package or user identifiers.
                    Log.d("SolSharedFrames", "display=${display.displayId} frames=${sample.count} ms=${now - at}" +
                        " uptime_ms=$now times=${sample.times.joinToString(",")} buffers=${sample.buffers} pace=${reading.pace}")
                }
                at = now
            }
        }
    }

    suspend fun awaitUpdate(epoch: Long, at: Long, timeoutMs: Long, uiOnly: Boolean = false): Boolean {
        fun ready(event: Long) = closed.get() || !display.aliveCached || display.isSecureProtected ||
            (!uiOnly && display.frameEpoch > epoch) || event > at
        return withTimeoutOrNull(timeoutMs.coerceIn(1L, 10_000L)) {
            if (uiOnly) lastEvent.first(::ready)
            else combine(display.frameSequence, lastEvent) { _, event -> ready(event) }.first { it }
            true
        } == true
    }

    /** Captured under the publication lock. Never log or resample on the render thread. */
    internal class SharedFrameTimings {
        data class Sample(val count: Long, val times: LongArray, val buffers: Long)
        private var lastEpoch = -1L
        private var count = 0L
        private var arrivals = 0L
        private val times = LongArray(256)
        // Timestamps only. The monitor can be delayed by inference or GC;
        // count the actual trailing second, not a scaled multi-second average.
        private class Window {
            private val events = LongArray(256)
            private var head = 0
            private var size = 0
            fun add(now: Long) {
                events[head] = now
                head = (head + 1) % events.size
                if (size < events.size) size++
            }
            fun count(now: Long): Int {
                var total = 0
                for (offset in 1..size) {
                    val age = now - events[(head - offset + events.size) % events.size]
                    if (age >= 1000L) break
                    if (age >= 0) total++
                }
                return total
            }
        }
        private val input = Window()
        private val output = Window()

        @Synchronized fun arrive(uptimeMs: Long) {
            input.add(uptimeMs)
            arrivals++
        }

        @Synchronized fun rate(start: Long, now: Long, thermal: Boolean): Rate {
            if (now - start < 1000L) return Rate(0, Pace.STARTING)
            val sources = input.count(now)
            val frames = output.count(now)
            val pace = when {
                sources == 0 && frames == 0 -> Pace.WAITING
                thermal -> Pace.THERMAL
                frames == 0 || (sources >= 12 && frames * 2 < sources) -> Pace.CAPTURE_SLOW
                frames < 10 && sources < 10 -> Pace.LOW_INPUT
                else -> Pace.LIVE
            }
            return Rate(frames, pace)
        }

        @Synchronized fun publish(epoch: Long, uptimeMs: Long) {
            if (epoch <= lastEpoch) return
            lastEpoch = epoch
            output.add(uptimeMs)
            if (count < times.size) times[count.toInt()] = uptimeMs
            count++
        }

        @Synchronized fun drain(): Sample {
            val sample = Sample(count, times.copyOf(minOf(count, times.size.toLong()).toInt()), arrivals)
            count = 0
            arrivals = 0
            return sample
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        local.getAndSet(null)?.close()
        localRate.value = null
        synchronized(videoLock) {
            video?.let { (tee, output) -> tee.removeVideo(output) }
            video = null
            videoSamples = null
            outputRate.value = null
        }
        scope.cancel()
        lastEvent.value = Long.MAX_VALUE
        display.endSharedRead(this)
    }

    companion object {
        fun frameRate(frames: Long, ms: Long): Int =
            if (frames <= 0L || ms <= 0L) 0 else (frames * 1000.0 / ms).roundToInt()
    }
}
