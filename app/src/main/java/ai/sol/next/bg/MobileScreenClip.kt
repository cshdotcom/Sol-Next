// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.os.SolOsAccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import androidx.annotation.RequiresApi
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Explicitly authorized export only. No implicit screen selection, remote transport, gallery
 * writes or URI grants. Only the native share UI may exchange an opaque ID for a local file.
 * The caller must keep checking the original thread, turn and consent in [capture].
 */
internal object MobileScreenClip {
    data class Media(val id: String, val file: File, val mime: String, val durationMs: Int, val frames: Int)
    internal data class Sample(val ms: Long, val jpeg: ByteArray)

    const val TTL_MS = 15 * 60_000L
    internal const val DURATION_MS = 3_000
    private const val MAX_SAMPLES = 12
    private const val MAX_BYTES = 4 * 1024 * 1024
    private val capturing = AtomicBoolean()
    private val cleaner = CoroutineScope(Dispatchers.IO)
    private val store = Store()

    private fun signedIn(app: SolNextApp, owner: String) = app.auth.account.value?.let {
        it.uid.isNotBlank() && "${it.uid}@${it.loggedInAtMs}" == owner
    } == true

    fun resolve(app: SolNextApp, owner: String, thread: String, id: String): Media? =
        if (signedIn(app, owner)) store.get(owner, thread, id, SystemClock.elapsedRealtime()) else null

    fun discard(app: SolNextApp, owner: String, thread: String, id: String) {
        if (signedIn(app, owner)) store.drop(owner, thread, id)
    }

    suspend fun capture(app: SolNextApp, owner: String, thread: String, screen: String,
                        video: Boolean, region: MobileClipRegion, current: () -> Boolean, stage: (String) -> Unit): Media? {
        if (Build.VERSION.SDK_INT < 30 || video && region.cropped || !validRequest(owner, thread, screen) ||
            !capturing.compareAndSet(false, true)) return null
        var staged: Media? = null
        var delivered = false
        try {
            val media = withTimeoutOrNull(if (video) 15_000L else 5_000L) {
                withContext(Dispatchers.IO) {
                    stage("screen session unavailable")
                    val account = app.auth.account.value ?: return@withContext null
                    val pool = app.vscreenPool
                    val helper = app.bgHelper.currentShell() ?: return@withContext null
                    val service = SolOsAccessibilityService.instance ?: return@withContext null
                    val (id, display) = pool.observationSlot(screen, MobileScreenOwner(owner, thread)) ?: return@withContext null
                    fun live() = pool.snapshotStates().singleOrNull { it.id == id }
                    val slot = live() ?: return@withContext null
                    if (!ComputerUseObservation.eligible(slot) || slot.displayId != display.displayId ||
                        !current() || !signedIn(app, owner)) return@withContext null
                    val job = currentCoroutineContext()[Job] ?: return@withContext null
                    val power = app.getSystemService(PowerManager::class.java) ?: return@withContext null
                    val keyguard = app.getSystemService(KeyguardManager::class.java) ?: return@withContext null
                    val window = app.skydiveCore.quickWindowSig(slot.displayId)
                    val share = app.computerUseShare.state.value?.takeIf { it.slot.id == id }
                    fun valid(): Boolean {
                        if (!job.isActive || !current() || !app.session.appInForeground.value ||
                            !power.isInteractive || keyguard.isKeyguardLocked || app.session.paused.value ||
                            app.session.pendingConfirmation.value != null || app.auth.account.value !== account ||
                            !app.bgHelper.connected.value || app.bgHelper.currentShell() !== helper ||
                            SolOsAccessibilityService.instance !== service || !pool.ownsSkydiveDisplay(id, display) ||
                            !pool.availableToConversation(id, MobileScreenOwner(owner, thread)) ||
                            display.displayState.value != SolVirtualDisplay.DisplayContentState.ACTIVE ||
                            window.isBlank() || window != app.skydiveCore.quickWindowSig(slot.displayId) ||
                            SolOsAccessibilityService.recentPasswordRectsNorm(slot.displayId).isNotEmpty()) return false
                        if (app.computerUseShare.state.value?.takeIf { it.slot.id == id } !== share ||
                            share != null && (!share.belongsTo(owner, thread) || !share.connectionCurrent())) return false
                        return ComputerUseObservation.sameTarget(slot, live() ?: return false)
                    }
                    fun safeToSave(): Boolean {
                        if (!valid() || display.topPackage().trim() != slot.appPkg ||
                            helper.runShellCommand(SolBgShellService.INTERNAL_DISPLAY_SECURE_CMD_PREFIX + slot.displayId) != "OK:0")
                            return false
                        val page = service.captureGroundedUiSnapshot(slot.displayId, "background_virtual_display",
                            display.width, display.height, pinnedPackage = slot.appPkg, publishHandles = false) ?: return false
                        return ComputerUseObservation.safePage(slot, page) && valid()
                    }
                    stage("window or consent changed")
                    val samples = sample(video, ::valid, SystemClock::elapsedRealtime) {
                        stage("frame reader busy")
                        pool.observeComputerUseFrame(slot, clipValid = ::valid, stage = stage)?.also {
                            stage("frame continuity lost")
                        }
                    } ?: return@withContext null
                    stage(if (video) "video encoding interrupted" else "invalid or unsupported screenshot region")
                    val bytes = if (video) encode(samples, ::valid)
                        else region.jpeg(samples.single().jpeg) ?: return@withContext null
                    stage("could not verify local file")
                    store.put(app.cacheDir, owner, thread, samples.size, bytes,
                        SystemClock.elapsedRealtime(), ::safeToSave)?.also { media ->
                        staged = media
                        val expiry = cleaner.launch {
                            delay(TTL_MS)
                            store.drop(owner, thread, media.id)
                        }
                        store.bindExpiry(media.id, expiry)
                    }
                }
            } ?: return null
            if (!currentCoroutineContext().isActive || !current() || !signedIn(app, owner)) return null
            delivered = true
            return media
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        } finally {
            if (!delivered) staged?.let { store.drop(owner, thread, it.id) }
            capturing.set(false)
        }
    }

    internal fun validRequest(owner: String, thread: String, screen: String) =
        owner.isNotBlank() && thread.isNotBlank() && screen.matches(Regex("v?[1-9][0-9]?"))

    // Every retained sample is a new privacy-checked observation. Never duplicate a
    // missing frame or silently turn a failed recording into a single still image.
    internal suspend fun sample(video: Boolean, valid: () -> Boolean, now: () -> Long,
                                wait: suspend (Long) -> Unit = { delay(it) },
                                observe: suspend () -> ByteArray?): List<Sample>? {
        val samples = ArrayList<Sample>()
        var start = 0L
        while (samples.size < MAX_SAMPLES) {
            if (!valid()) return null
            val before = now()
            if (samples.isNotEmpty() && before - start >= DURATION_MS) break
            val jpeg = observe() ?: return null
            val after = now()
            if (!valid() || !isJpeg(jpeg) || after < before) return null
            val midpoint = before + (after - before) / 2
            if (samples.isEmpty()) start = midpoint
            val time = midpoint - start
            if (time >= DURATION_MS) break
            if (samples.isNotEmpty() && time - samples.last().ms !in 1L..1000L) return null
            samples.add(Sample(time, jpeg))
            if (!video) return samples
            val due = start + time + DURATION_MS / MAX_SAMPLES
            if (due > after) wait(due - after)
        }
        if (samples.size < 4 || samples.last().ms < 2_250 || !valid()) return null
        val remaining = start + DURATION_MS - now()
        if (remaining > 0L) wait(remaining)
        return samples.takeIf { valid() }
    }

    private fun isJpeg(data: ByteArray) = data.size in 4..(512 * 1024) &&
        data[0] == 0xff.toByte() && data[1] == 0xd8.toByte() &&
        data[data.lastIndex - 1] == 0xff.toByte() && data.last() == 0xd9.toByte()

    /** One app-private cache, never an account ID or a model-supplied name in a path. */
    internal class Store {
        private class Entry(val owner: String, val thread: String, val media: Media, val expires: Long, val size: Long) {
            var expiry: Job? = null
        }
        private val entries = linkedMapOf<String, Entry>()
        private fun remove(id: String) {
            val entry = entries.remove(id) ?: return
            entry.expiry?.cancel()
            entry.media.file.delete()
        }
        @Synchronized fun bindExpiry(id: String, job: Job) {
            entries[id]?.let { it.expiry = job } ?: job.cancel()
        }
        @Synchronized fun drop(owner: String, thread: String, id: String) {
            val entry = entries[id] ?: return
            if (entry.owner == owner && entry.thread == thread) remove(id)
        }
        @Synchronized fun get(owner: String, thread: String, id: String, now: Long): Media? {
            val entry = entries[id] ?: return null
            if (owner != entry.owner || thread != entry.thread) return null
            val file = entry.media.file
            if (now >= entry.expires || !file.isFile || file.length() != entry.size ||
                runCatching { file.canonicalFile == file }.getOrDefault(false).not()) {
                remove(id)
                return null
            }
            return entry.media
        }

        // capture() serializes producers. Do not hold the consumer lock during
        // Binder or disk operations, including the final checks before publication.
        fun put(cache: File, owner: String, thread: String, frames: Int, data: ByteArray,
                now: Long, valid: () -> Boolean): Media? {
            if (owner.isBlank() || thread.isBlank() || frames != 1 && frames !in 4..MAX_SAMPLES ||
                data.size !in 1..MAX_BYTES || frames == 1 && !isJpeg(data) || !valid()) return null
            val dir = File(cache.canonicalFile, "exports/screen-clips")
            if (dir.canonicalFile != dir || !dir.mkdirs() && !dir.isDirectory) return null
            val live = synchronized(this) {
                entries.values.filter { now >= it.expires }.forEach { remove(it.media.id) }
                entries.values.map { it.media.file }.toSet()
            }
            // Process death invalidates old handles. Only reclaim files from this writer.
            val ownFile = Regex("[0-9a-f-]{36}[.](jpg|mp4|part)")
            for (old in dir.listFiles() ?: return null) {
                if (old !in live && ownFile.matches(old.name) && old.isFile && !old.delete()) return null
            }
            val id = UUID.randomUUID().toString()
            val video = frames != 1
            val file = File(dir, id + if (video) ".mp4" else ".jpg")
            val temp = File(dir, "$id.part")
            if (!valid() || !temp.createNewFile()) return null
            var published = false
            try {
                temp.writeBytes(data)
                if (temp.length() != data.size.toLong() || !valid() || !temp.renameTo(file) || !valid()) return null
                val media = Media(id, file, if (video) "video/mp4" else "image/jpeg",
                    if (video) DURATION_MS else 0, frames)
                synchronized(this) {
                    while (entries.size >= 4) remove(entries.keys.first())
                    entries[id] = Entry(owner, thread, media, now + TTL_MS, data.size.toLong())
                    published = true
                }
                return media
            } finally {
                temp.delete()
                if (!published) file.delete()
            }
        }
    }

    // A separate software codec consumes only approved JPEGs. Never subscribe to
    // openVideo() here: it would replace PiP's encoder and receive unexamined pixels.
    @RequiresApi(30)
    private fun encode(samples: List<Sample>, current: () -> Boolean): ByteArray {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val yuv = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val first = samples.first().jpeg
        BitmapFactory.decodeByteArray(first, 0, first.size, bounds)
        val sw = bounds.outWidth
        val sh = bounds.outHeight
        require(sw in 16..4096 && sh in 16..4096 && sw.toLong() * sh <= 4_194_304)
        val scale = minOf(1.0, 960.0 / maxOf(sw, sh))
        val width = (sw * scale).toInt() and -2
        val height = (sh * scale).toInt() and -2
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { candidate ->
            candidate.isEncoder && candidate.isSoftwareOnly && mime in candidate.supportedTypes &&
                candidate.getCapabilitiesForType(mime).let {
                    yuv in it.colorFormats && it.videoCapabilities?.isSizeSupported(width, height) == true
                }
        }
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, yuv)
            setInteger(MediaFormat.KEY_FRAME_RATE, MAX_SAMPLES * 1000 / DURATION_MS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val fd = Os.memfd_create("screen-clip", 0)
        try {
            val mux = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val codec = MediaCodec.createByCodecName(info.name)
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    encodeFrames(codec, mux, samples, sw, sh, width, height, current)
                } finally {
                    codec.release()
                }
            } finally {
                mux.release()
            }
            val size = Os.fstat(fd).st_size
            check(current() && size in 1L..MAX_BYTES.toLong())
            // Verify the container in RAM before exposing it as a finished clip.
            val reader = MediaExtractor()
            try {
                reader.setDataSource(fd, 0L, size)
                check(reader.trackCount == 1)
                val track = reader.getTrackFormat(0)
                check(track.getString(MediaFormat.KEY_MIME) == mime &&
                    track.getLong(MediaFormat.KEY_DURATION) in 2_990_000L..3_010_000L)
                reader.selectTrack(0)
                for (sample in samples) {
                    check(reader.sampleTrackIndex == 0 &&
                        kotlin.math.abs(reader.sampleTime - sample.ms * 1000L) <= 1000L)
                    reader.advance()
                }
                check(reader.sampleTrackIndex == -1)
            } finally {
                reader.release()
            }
            val result = ByteArray(size.toInt())
            var offset = 0
            while (offset < result.size) {
                val count = Os.pread(fd, result, offset, result.size - offset, offset.toLong())
                check(count > 0)
                offset += count
            }
            return result
        } finally {
            Os.close(fd)
        }
    }

    private fun encodeFrames(codec: MediaCodec, mux: MediaMuxer, samples: List<Sample>,
                             sw: Int, sh: Int, width: Int, height: Int, current: () -> Boolean) {
        val info = MediaCodec.BufferInfo()
        val eos = MediaCodec.BUFFER_FLAG_END_OF_STREAM
        val end = DURATION_MS * 1000L
        val deadline = SystemClock.elapsedRealtime() + 6_000L
        val rgb = IntArray(width * height)
        var submitted = 0
        var written = 0
        var bytes = 0L
        var track = -1
        while (true) {
            check(SystemClock.elapsedRealtime() < deadline && current())
            if (submitted <= samples.size) {
                val input = codec.dequeueInputBuffer(10_000L)
                if (input >= 0) {
                    if (submitted == samples.size) {
                        codec.queueInputBuffer(input, 0, 0, end, eos)
                    } else {
                        val sample = samples[submitted]
                        val source = checkNotNull(BitmapFactory.decodeByteArray(sample.jpeg, 0, sample.jpeg.size))
                        try {
                            check(source.width == sw && source.height == sh)
                            val image = Bitmap.createScaledBitmap(source, width, height, true)
                            try {
                                image.getPixels(rgb, 0, width, 0, 0, width, height)
                            } finally {
                                if (image !== source) image.recycle()
                            }
                        } finally {
                            source.recycle()
                        }
                        writeYuv(checkNotNull(codec.getInputImage(input)), rgb, width, height)
                        codec.queueInputBuffer(input, 0, width * height * 3 / 2, sample.ms * 1000L, 0)
                    }
                    submitted++
                }
            }
            when (val output = codec.dequeueOutputBuffer(info, 10_000L)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(track == -1)
                    track = mux.addTrack(codec.outputFormat)
                    mux.start()
                }
                in 0..Int.MAX_VALUE -> {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            bytes += info.size
                            check(track >= 0 && bytes <= MAX_BYTES &&
                                info.presentationTimeUs == samples[written].ms * 1000L &&
                                (written > 0 || info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0))
                            mux.writeSampleData(track, checkNotNull(codec.getOutputBuffer(output)), info)
                            written++
                        }
                    } finally {
                        codec.releaseOutputBuffer(output, false)
                    }
                    if (info.flags and eos != 0) break
                }
            }
        }
        check(written == samples.size && current())
        // The empty EOS packet gives the last real sample its exact duration.
        info.set(0, 0, end, eos)
        mux.writeSampleData(track, ByteBuffer.allocateDirect(1), info)
        mux.stop()
    }

    // Flexible YUV may be planar or interleaved, with padding at the end of each row.
    private fun writeYuv(image: Image, rgb: IntArray, width: Int, height: Int) {
        val planes = image.planes
        check(planes.size == 3 && image.width == width && image.height == height)
        for ((channel, plane) in planes.withIndex()) {
            val step = if (channel == 0) 1 else 2
            val buffer = plane.buffer
            val start = buffer.position()
            for (y in 0 until height step step) {
                var pos = start + (y / step) * plane.rowStride
                for (x in 0 until width step step) {
                    val pixel = rgb[y * width + x]
                    val r = pixel shr 16 and 255
                    val g = pixel shr 8 and 255
                    val b = pixel and 255
                    val value = when (channel) {
                        0 -> ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                        1 -> ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        else -> ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    }
                    buffer.put(pos, value.toByte())
                    pos += plane.pixelStride
                }
            }
        }
    }
}
