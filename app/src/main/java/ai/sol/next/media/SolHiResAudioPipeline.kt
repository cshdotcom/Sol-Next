/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Hi-Res 32-bit Float Audio Pipeline)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.media

import ai.sol.next.kernel.SolNativeKernel
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Calibrated 10-band Hi-Res EQ presets aligned 1:1 with Rust 64-bit `SolNativeKernel` bands:
 * `[31.25, 62.5, 125, 250, 500, 1k, 2k, 4k, 8k, 16k]` Hz (`-12..+12 dB`).
 */
object HiResEqPresets {
    val FREQ_LABELS: List<String> = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    val FREQ_HZ: FloatArray = floatArrayOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

    const val ADAPTIVE_MASTER = "自适应精强母带"
    const val DOLBY_SPATIAL = "杜比全景环绕"
    const val HIFI_PURE = "Hi-Fi 高解析"
    const val ULTRA_MASTER = "精强母带优化"
    const val FLAT = "原音直出"
    const val HARMAN = "Harman 2019 参考"
    const val VOCAL = "人声监听"
    const val DEEP_BASS = "深潜低频"
    const val ACOUSTIC_LIVE = "现场原声"
    const val NIGHT_CARE = "深夜护耳"
    const val CUSTOM = "自定义"

    /** Display pairs `(canonicalPresetName, shortPillLabel)` for clean single-row preset chips. */
    val PRESET_PILLS: List<Pair<String, String>> = listOf(
        ADAPTIVE_MASTER to "自适应母带",
        DOLBY_SPATIAL to "杜比环绕",
        HIFI_PURE to "Hi-Fi 原音",
        ULTRA_MASTER to "精强母带",
        HARMAN to "Harman 2019",
        VOCAL to "人声",
        DEEP_BASS to "低频",
        ACOUSTIC_LIVE to "现场",
        NIGHT_CARE to "护耳",
        FLAT to "原音直出",
    )

    fun gainsForPreset(name: String): List<Float> = when (name) {
        ADAPTIVE_MASTER -> SolAdaptiveAudioMasterEngine.CURVE_ULTRA_MASTER.toList()
        DOLBY_SPATIAL -> SolAdaptiveAudioMasterEngine.CURVE_DOLBY_SPATIAL.toList()
        HIFI_PURE -> SolAdaptiveAudioMasterEngine.CURVE_HIFI_ORATORY_REF.toList()
        ULTRA_MASTER -> SolAdaptiveAudioMasterEngine.CURVE_ULTRA_MASTER.toList()
        HARMAN, "Harman 参考" -> SolAdaptiveAudioMasterEngine.CURVE_HARMAN_IE_2019.toList()
        VOCAL -> SolNativeKernel.AUDIO_EQ_PRESET_VOCAL_STUDIO.toList()
        DEEP_BASS -> SolNativeKernel.AUDIO_EQ_PRESET_BASS_DEEP.toList()
        ACOUSTIC_LIVE -> SolNativeKernel.AUDIO_EQ_PRESET_ACOUSTIC_LIVE.toList()
        NIGHT_CARE -> SolNativeKernel.AUDIO_EQ_PRESET_NIGHT_LATE.toList()
        else -> SolNativeKernel.AUDIO_EQ_PRESET_FLAT.toList()
    }
}

/**
 * Full 64-bit audiophile DSP mastering configuration exposed on [OpenMediaState] and persisted
 * cleanly in `SharedPreferences`.
 */
data class HiResDspConfig(
    val eqPreset: String = HiResEqPresets.ADAPTIVE_MASTER,
    val eqBands10Db: List<Float> = SolAdaptiveAudioMasterEngine.CURVE_ULTRA_MASTER.toList(),
    val bs2bCrossfeed: Float = 0.28f,
    val stereoWidth: Float = 1.18f,
    val stereoBalance: Float = 0f,
    val lufsNormalization: Boolean = true,
    val truePeakLimiter: Boolean = true,
    val tpdfDither24Bit: Boolean = true,
    val adaptiveAutoTune: Boolean = true,
    val dolbySpatialEnabled: Boolean = true,
    val hifiPureEnabled: Boolean = true,
    val ultraMasterEnabled: Boolean = true,
    val videoPictureMode: String = VideoPictureMode.ADAPTIVE_ULTRA.id,
) {
    fun normalized(): HiResDspConfig = copy(
        eqBands10Db = List(10) { idx ->
            val v = eqBands10Db.getOrElse(idx) { 0f }
            if (v.isFinite()) v.coerceIn(-12f, 12f) else 0f
        },
        bs2bCrossfeed = if (bs2bCrossfeed.isFinite()) bs2bCrossfeed.coerceIn(0f, 1f) else 0f,
        stereoWidth = if (stereoWidth.isFinite()) stereoWidth.coerceIn(0.5f, 1.5f) else 1.0f,
        stereoBalance = if (stereoBalance.isFinite()) stereoBalance.coerceIn(-1f, 1f) else 0f,
    )
}

/** Real probed hardware audio specification & active signal path. */
data class HiResAudioSpec(
    val codecName: String = "PCM",
    val sampleRateHz: Int = 48_000,
    val bitDepth: Int = 24,
    val bitrateKbps: Int = 0,
    val channelCount: Int = 2,
    val isHiRes: Boolean = false,
    val isBitPerfectDac: Boolean = false,
    val isDirectFloatPipeline: Boolean = false,
    val outputPipelineLabel: String = "32-bit Float · 64-bit 精强母带待命",
) {
    val sampleRateShort: String
        get() = formatSampleRateShort(sampleRateHz)

    companion object {
        fun formatSampleRateShort(hz: Int): String = when {
            hz <= 0 -> "48kHz"
            hz % 1000 == 0 -> "${hz / 1000}kHz"
            else -> String.format(Locale.ROOT, "%.1fkHz", hz / 1000.0)
        }
    }
}

/** Immutable Compose-friendly snapshot of live Rust 64-bit DSP telemetry (~30-60 fps). */
data class AudioDspTelemetrySnapshot(
    val peakL: Float = 0f,
    val peakR: Float = 0f,
    val lufsMomentary: Float = -70f,
    val limiterGrDb: Float = 0f,
    val dynamicRangeDb: Float = 0f,
    val spectrumBins32: List<Float> = ZERO_SPECTRUM_32,
    val isActive: Boolean = false,
) {
    companion object {
        val ZERO_SPECTRUM_32: List<Float> = List(32) { 0f }
    }
}

/** Result of inspecting Android audio outputs and negotiating API 34+ Bit-Perfect USB-C DAC access. */
data class UsbDacNegotiationResult(
    val statusLabel: String,
    val isUsbDacConnected: Boolean = false,
    val isBitPerfect: Boolean = false,
    val preferredDevice: AudioDeviceInfo? = null,
    val negotiatedSampleRateHz: Int = 0,
    val negotiatedEncoding: Int = AudioFormat.ENCODING_PCM_FLOAT,
)

/**
 * Industry-leading Android Hi-Res 32-bit Float Audio Pipeline:
 *
 * `MediaExtractor` -> hardware `MediaCodec` PCM decode (`PCM_16BIT` / `PCM_24BIT` / `PCM_32BIT` / `PCM_FLOAT`)
 * -> lossless stereo `FloatArray` (`[-1f, +1f]`)
 * -> **Rust 64-bit Double DSP (`SolNativeKernel.processAudioBlockInPlace`)**
 *    (10-band RBJ Parametric EQ + BS2B Crossfeed + M/S Width + Balance + ITU-R BS.1770-4 LUFS +
 *     4x Oversampled True-Peak Brickwall Limiter + 24-bit TPDF Dither + 1024-pt Radix-2 FFT)
 * -> **`AudioTrack(ENCODING_PCM_FLOAT)`** at native track sample rate (44.1 / 48 / 88.2 / 96 / 192 kHz)
 *    with **Android 14+ (API 34+) Bit-Perfect USB-C Hi-Fi DAC negotiation**.
 *
 * Design guarantees:
 * - Zero JNI race conditions: `dspHandle` is owned exclusively by the dedicated high-priority audio thread.
 * - Lock-free instant DSP updates: UI changes bump an atomic version counter picked up on the very next ~10-20ms frame.
 * - Zero audio-thread heap thrashing: fixed pre-allocated stereo float & byte scratch buffers.
 * - Graceful fallback: if a local URI cannot be decoded via `MediaCodec` or `AudioTrack`, notifies `onFallbackNeeded`
 *   so [SolOpenMediaEngine] seamlessly plays it via `MediaPlayer`.
 */
class SolHiResAudioPipeline(context: Context) {

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _telemetry = MutableStateFlow(AudioDspTelemetrySnapshot())
    val telemetry: StateFlow<AudioDspTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _usbDacStatus = MutableStateFlow(DEFAULT_OUTPUT_STATUS)
    val usbDacStatus: StateFlow<String> = _usbDacStatus.asStateFlow()

    @Volatile private var latestConfig: HiResDspConfig = HiResDspConfig()
    @Volatile private var latestSolution: AdaptiveMasteringSolution? = null
    private val configVersion = AtomicLong(1L)
    private val hardwareMasteringRack = SolHardwareMasteringRack()
    @Volatile var onOutputRouteChanged: (() -> Unit)? = null

    @Volatile private var currentVolume: Float = 1.0f
    @Volatile private var currentSpeed: Float = 1.0f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val focusLock = Any()
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var hasAudioFocus: Boolean = false
    @Volatile private var resumeOnFocusGain: Boolean = false
    @Volatile private var duckFactor: Float = 1.0f
    private val duckRampGen = AtomicLong(0L)

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                duckRampGen.incrementAndGet()
                duckFactor = 1.0f
                val s = activeSession
                if (s != null && !s.stopped) {
                    val wasPlaying = !s.paused
                    pauseInternal(abandonFocus = true, clearResumeOnGain = true)
                    if (wasPlaying) {
                        s.onPlaybackStateChanged(false, "其他应用正在播放音频，已暂停")
                    }
                } else {
                    abandonAudioFocus()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                val s = activeSession
                if (s != null && !s.stopped && !s.paused) {
                    resumeOnFocusGain = true
                    // Keep focus listener registered so AUDIOFOCUS_GAIN restores playback when transient interruption ends
                    pauseInternal(abandonFocus = false, clearResumeOnGain = false)
                    s.onPlaybackStateChanged(false, "音频焦点暂时被占用，稍后自动恢复")
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val s = activeSession
                if (s != null && !s.stopped && !s.paused) {
                    rampDuckFactor(DUCK_VOLUME_FACTOR)
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                rampDuckFactor(1.0f)
                val s = activeSession
                if (resumeOnFocusGain && s != null && !s.stopped && s.paused) {
                    resumeOnFocusGain = false
                    if (resumeInternal(requestFocus = false)) {
                        s.onPlaybackStateChanged(true, "已自动恢复播放")
                    }
                }
            }
        }
    }

    private val lifecycleLock = Any()
    private val sessionLock = Any()
    private val hardwareRackLock = Any()
    @Volatile private var hardwareRackOwnerSessionId: Long = 0L
    @Volatile private var hardwareRackAudioSessionId: Int = 0
    @Volatile private var hardwareRackBitPerfect: Boolean = false
    private val sessionCounter = AtomicLong(0L)
    @Volatile private var activeSession: PlaybackSession? = null
    @Volatile private var released: Boolean = false

    private var deviceCallback: AudioDeviceCallback? = null

    init {
        refreshOutputRoute(48_000, negotiateBitPerfect = false)
        registerAudioDeviceMonitor()
    }

    /** Updates live 64-bit DSP parameters immediately without interrupting or glitching audio playback. */
    fun updateDspConfig(config: HiResDspConfig) {
        latestConfig = config.normalized()
        configVersion.incrementAndGet()
    }

    /** Updates resolved per-track + per-speaker/headphone adaptive mastering solution live! */
    fun updateAdaptiveSolution(solution: AdaptiveMasteringSolution) {
        latestSolution = solution
        configVersion.incrementAndGet()
        synchronized(hardwareRackLock) {
            val active = synchronized(sessionLock) { activeSession }
            if (active != null && !active.stopped && hardwareRackOwnerSessionId == active.id) {
                if (!hardwareRackBitPerfect) {
                    val sid = runCatching { active.audioTrack?.audioSessionId ?: 0 }.getOrDefault(0)
                    if (sid > 0) {
                        if (hardwareRackAudioSessionId != sid) {
                            runCatching { hardwareMasteringRack.attach(sid, solution, applyInlineEq = false) }
                            hardwareRackAudioSessionId = sid
                        } else {
                            runCatching { hardwareMasteringRack.apply(solution) }
                        }
                    }
                }
            }
        }
    }

    private fun bindHardwareRackForSession(session: PlaybackSession, track: AudioTrack?, isBitPerfect: Boolean) {
        synchronized(hardwareRackLock) {
            val isOwner = synchronized(sessionLock) { activeSession === session } && !session.stopped
            if (!isOwner) return
            hardwareRackOwnerSessionId = session.id
            hardwareRackBitPerfect = isBitPerfect
            if (!isBitPerfect && track != null) {
                val sol = latestSolution
                val sid = runCatching { track.audioSessionId }.getOrDefault(0)
                if (sol != null && sid > 0) {
                    runCatching { hardwareMasteringRack.attach(sid, sol, applyInlineEq = false) }
                    hardwareRackAudioSessionId = sid
                } else {
                    runCatching { hardwareMasteringRack.release() }
                    hardwareRackAudioSessionId = 0
                }
            } else {
                runCatching { hardwareMasteringRack.release() }
                hardwareRackAudioSessionId = 0
            }
        }
    }

    private fun releaseHardwareRackForSession(sessionId: Long) {
        synchronized(hardwareRackLock) {
            if (hardwareRackOwnerSessionId == sessionId) {
                runCatching { hardwareMasteringRack.release() }
                hardwareRackOwnerSessionId = 0L
                hardwareRackAudioSessionId = 0
                hardwareRackBitPerfect = false
            }
        }
    }

    /** Returns whether the direct Hi-Res pipeline currently has an active decoding session. */
    fun hasActiveSession(): Boolean = activeSession != null

    /** Returns whether the direct Hi-Res pipeline is currently actively rendering audio. */
    fun isPlaying(): Boolean {
        val s = activeSession ?: return false
        return !s.stopped && !s.paused
    }

    fun currentPositionMs(): Long = activeSession?.currentPositionMs?.get() ?: 0L

    fun currentDurationMs(): Long = activeSession?.durationMs?.get() ?: 0L

    /** Starts decoding and rendering a local file or `content://` URI through the Rust 64-bit DSP kernel. */
    fun playLocal(
        uriString: String,
        config: HiResDspConfig,
        speed: Float,
        volume: Float,
        startPositionMs: Long = 0L,
        onSpecReady: (spec: HiResAudioSpec, durationMs: Long, dacStatus: String) -> Unit,
        onPosition: (positionMs: Long, durationMs: Long) -> Unit,
        onCompleted: () -> Unit,
        onFallbackNeeded: (reason: String) -> Unit,
        onPlaybackStateChanged: (isPlaying: Boolean, statusHint: String?) -> Unit = { _, _ -> },
    ) {
        updateDspConfig(config)
        currentSpeed = speed.coerceIn(0.5f, 2.5f)
        currentVolume = volume.coerceIn(0f, 1f)

        var rejectedReleased = false
        var focusGranted = true
        synchronized(lifecycleLock) {
            if (released) {
                rejectedReleased = true
            } else {
                stopInternalLocked(emitSilentTelemetry = false)

                duckRampGen.incrementAndGet()
                duckFactor = 1.0f
                resumeOnFocusGain = false
                focusGranted = requestAudioFocus()

                val sid = sessionCounter.incrementAndGet()
                val session = PlaybackSession(
                    id = sid,
                    uriString = uriString,
                    startPositionMs = startPositionMs.coerceAtLeast(0L),
                    onSpecReady = onSpecReady,
                    onPosition = onPosition,
                    onCompleted = onCompleted,
                    onFallbackNeeded = onFallbackNeeded,
                    onPlaybackStateChanged = onPlaybackStateChanged,
                ).apply {
                    if (!focusGranted) paused = true
                }
                synchronized(sessionLock) {
                    activeSession = session
                }

                val thread = Thread(
                    { runPlaybackSession(session) },
                    "SolHiResAudio-$sid",
                ).apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY
                }
                session.workerThread = thread
                thread.start()
            }
        }
        if (rejectedReleased) {
            onFallbackNeeded("音频管线已释放")
            return
        }
        if (!focusGranted) {
            onPlaybackStateChanged(false, "音频焦点被占用，已暂停")
        }
    }

    fun pause(): Long = pauseInternal(abandonFocus = true, clearResumeOnGain = true)

    private fun pauseInternal(abandonFocus: Boolean, clearResumeOnGain: Boolean): Long {
        if (clearResumeOnGain) {
            resumeOnFocusGain = false
        }
        val session = activeSession
        if (session == null) {
            if (abandonFocus) abandonAudioFocus()
            return 0L
        }
        session.paused = true
        runCatching { session.audioTrack?.pause() }
        synchronized(session.pauseMonitor) {
            session.pauseMonitor.notifyAll()
        }
        emitIdleTelemetry()
        if (abandonFocus) {
            abandonAudioFocus()
        }
        return session.currentPositionMs.get()
    }

    fun resume(): Boolean = resumeInternal(requestFocus = true)

    private fun resumeInternal(requestFocus: Boolean): Boolean {
        val session = activeSession ?: return false
        if (session.stopped) return false
        if (requestFocus) {
            resumeOnFocusGain = false
            duckRampGen.incrementAndGet()
            duckFactor = 1.0f
            if (!requestAudioFocus()) return false
        }
        session.paused = false
        val track = session.audioTrack
        if (track != null) {
            runCatching {
                applyTrackSpeed(track, currentSpeed, shouldBePlaying = true)
                track.setVolume(effectiveVolume())
                track.play()
            }
        }
        synchronized(session.pauseMonitor) {
            session.pauseMonitor.notifyAll()
        }
        return true
    }

    fun seekTo(positionMs: Long) {
        val session = activeSession ?: return
        if (session.stopped) return
        val dur = session.durationMs.get()
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        session.currentPositionMs.set(clamped)
        session.pendingSeekUs.set(clamped * 1_000L)
        synchronized(session.pauseMonitor) {
            session.pauseMonitor.notifyAll()
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.5f)
        currentSpeed = clamped
        val session = activeSession ?: return
        val track = session.audioTrack ?: return
        applyTrackSpeed(track, clamped, shouldBePlaying = !session.paused && !session.stopped)
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        currentVolume = clamped
        val session = activeSession ?: return
        runCatching { session.audioTrack?.setVolume(effectiveVolume()) }
    }

    fun stop() {
        stopInternal(emitSilentTelemetry = true)
    }

    fun release() {
        synchronized(lifecycleLock) {
            released = true
            stopInternalLocked(emitSilentTelemetry = true)
            synchronized(hardwareRackLock) {
                runCatching { hardwareMasteringRack.release() }
                hardwareRackOwnerSessionId = 0L
                hardwareRackAudioSessionId = 0
                hardwareRackBitPerfect = false
            }
            mainHandler.removeCallbacksAndMessages(null)
            val cb = deviceCallback
            deviceCallback = null
            if (cb != null) {
                runCatching { audioManager?.unregisterAudioDeviceCallback(cb) }
            }
        }
    }

    private fun stopInternal(emitSilentTelemetry: Boolean) {
        synchronized(lifecycleLock) {
            stopInternalLocked(emitSilentTelemetry)
        }
    }

    private fun stopInternalLocked(emitSilentTelemetry: Boolean) {
        val prev = synchronized(sessionLock) {
            val cur = activeSession
            activeSession = null
            cur
        }
        if (prev != null) {
            prev.stopped = true
            prev.paused = false
            runCatching {
                prev.audioTrack?.let { tr ->
                    runCatching { tr.pause() }
                    runCatching { tr.flush() }
                    runCatching { tr.stop() }
                }
            }
            synchronized(prev.pauseMonitor) {
                prev.pauseMonitor.notifyAll()
            }
            val worker = prev.workerThread
            if (worker != null && worker !== Thread.currentThread()) {
                runCatching { worker.join(500L) }
                if (worker.isAlive) {
                    runCatching { worker.interrupt() }
                    runCatching { worker.join(250L) }
                }
            }
            releaseHardwareRackForSession(prev.id)
        }
        abandonAudioFocus()
        if (emitSilentTelemetry) {
            emitIdleTelemetry()
        }
    }

    private fun effectiveVolume(): Float = (currentVolume * duckFactor).coerceIn(0f, 1f)

    private fun rampDuckFactor(target: Float) {
        val gen = duckRampGen.incrementAndGet()
        val start = duckFactor
        val clampedTarget = target.coerceIn(0f, 1f)
        if (abs(start - clampedTarget) < 0.01f) {
            duckFactor = clampedTarget
            activeSession?.audioTrack?.let { tr -> runCatching { tr.setVolume(effectiveVolume()) } }
            return
        }
        val steps = 6
        val stepDelayMs = 20L
        fun step(i: Int) {
            if (duckRampGen.get() != gen) return
            val t = i.toFloat() / steps.toFloat()
            duckFactor = start + (clampedTarget - start) * t
            activeSession?.audioTrack?.let { tr -> runCatching { tr.setVolume(effectiveVolume()) } }
            if (i < steps) {
                mainHandler.postDelayed({ step(i + 1) }, stepDelayMs)
            }
        }
        mainHandler.post { step(1) }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: run {
            hasAudioFocus = true
            return true
        }
        synchronized(focusLock) {
            if (hasAudioFocus) return true
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(buildMusicAudioAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .build()
                val rc = runCatching { am.requestAudioFocus(req) }
                    .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                if (rc == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    audioFocusRequest = req
                }
                rc
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    am.requestAudioFocus(
                        audioFocusChangeListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN,
                    )
                }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            }
            hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            return hasAudioFocus
        }
    }

    private fun abandonAudioFocus() {
        duckRampGen.incrementAndGet()
        duckFactor = 1.0f
        resumeOnFocusGain = false
        val am = audioManager ?: return
        synchronized(focusLock) {
            val req = audioFocusRequest
            audioFocusRequest = null
            val hadFocus = hasAudioFocus || req != null
            hasAudioFocus = false
            if (!hadFocus) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (req != null) {
                    runCatching { am.abandonAudioFocusRequest(req) }
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.abandonAudioFocus(audioFocusChangeListener) }
            }
        }
    }

    // ==================== Android 14+ Bit-Perfect USB-C DAC Negotiator ====================

    /**
     * Inspects connected Android audio output hardware and, on Android 14+ (API 34+), negotiates
     * `AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT` for attached USB-C Hi-Fi DACs.
     */
    fun refreshOutputRoute(
        targetSampleRateHz: Int = 48_000,
        negotiateBitPerfect: Boolean = true,
    ): UsbDacNegotiationResult {
        val am = audioManager
        if (am == null) {
            val res = UsbDacNegotiationResult(statusLabel = DEFAULT_OUTPUT_STATUS)
            _usbDacStatus.value = res.statusLabel
            return res
        }

        val outputs = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrDefault(emptyArray())

        val usbDevice = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        if (usbDevice != null) {
            val dacName = usbDevice.productName?.toString()?.trim().orEmpty()
                .takeIf { it.isNotBlank() && !it.equals("USB", ignoreCase = true) }
                ?.take(18)

            if (negotiateBitPerfect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val negotiated = negotiateApi34BitPerfect(am, usbDevice, targetSampleRateHz)
                if (negotiated != null) {
                    _usbDacStatus.value = negotiated.statusLabel
                    return negotiated
                }
            }

            val rateTag = HiResAudioSpec.formatSampleRateShort(targetSampleRateHz)
            val label = if (dacName != null) {
                "USB-C DAC ($dacName) · 32-bit Float $rateTag"
            } else {
                "USB-C Hi-Fi DAC · 32-bit Float $rateTag"
            }
            val res = UsbDacNegotiationResult(
                statusLabel = label,
                isUsbDacConnected = true,
                isBitPerfect = false,
                preferredDevice = usbDevice,
                negotiatedSampleRateHz = targetSampleRateHz,
                negotiatedEncoding = AudioFormat.ENCODING_PCM_FLOAT,
            )
            _usbDacStatus.value = res.statusLabel
            return res
        }

        val wiredDevice = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                it.type == AudioDeviceInfo.TYPE_LINE_DIGITAL
        }
        if (wiredDevice != null) {
            val res = UsbDacNegotiationResult(
                statusLabel = "有线耳机直连 · 32-bit Float Hi-Res 直出",
                preferredDevice = wiredDevice,
            )
            _usbDacStatus.value = res.statusLabel
            return res
        }

        val btDevice = outputs.firstOrNull { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
        if (btDevice != null) {
            val btName = btDevice.productName?.toString()?.trim().orEmpty().take(16)
            val label = if (btName.isNotBlank()) "蓝牙无线传输 · $btName" else "蓝牙无线传输"
            val res = UsbDacNegotiationResult(
                statusLabel = label,
                preferredDevice = btDevice,
            )
            _usbDacStatus.value = res.statusLabel
            return res
        }

        val res = UsbDacNegotiationResult(statusLabel = DEFAULT_OUTPUT_STATUS)
        _usbDacStatus.value = res.statusLabel
        return res
    }

    private fun negotiateApi34BitPerfect(
        am: AudioManager,
        usbDevice: AudioDeviceInfo,
        targetSampleRateHz: Int,
    ): UsbDacNegotiationResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return Api34BitPerfectDac.negotiate(
            am = am,
            usbDevice = usbDevice,
            audioAttrs = buildMusicAudioAttributes(),
            targetSampleRateHz = targetSampleRateHz,
            isSupportedEncoding = ::isSupportedDirectEncoding,
            encodingRank = ::encodingPriorityRank,
        )
    }

    private object Api34BitPerfectDac {
        fun negotiate(
            am: AudioManager,
            usbDevice: AudioDeviceInfo,
            audioAttrs: AudioAttributes,
            targetSampleRateHz: Int,
            isSupportedEncoding: (Int) -> Boolean,
            encodingRank: (Int) -> Int,
        ): UsbDacNegotiationResult? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
            return runCatching {
                val supported = am.getSupportedMixerAttributes(usbDevice)
                val bitPerfectAttrs = supported.filter { attr ->
                    attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                        isSupportedEncoding(attr.format.encoding)
                }
                if (bitPerfectAttrs.isEmpty()) return@runCatching null

                // Prefer exact native sample rate, then highest encoding precision (FLOAT > 32BIT > 24BIT > 16BIT)
                val chosen = bitPerfectAttrs.minWithOrNull(
                    compareBy<AudioMixerAttributes>(
                        { abs(it.format.sampleRate - targetSampleRateHz) },
                        { encodingRank(it.format.encoding) },
                    ),
                ) ?: return@runCatching null

                val ok = am.setPreferredMixerAttributes(audioAttrs, usbDevice, chosen)
                if (!ok) return@runCatching null

                val rateHz = chosen.format.sampleRate.takeIf { it > 0 } ?: targetSampleRateHz
                val rateShort = HiResAudioSpec.formatSampleRateShort(rateHz)
                UsbDacNegotiationResult(
                    statusLabel = "USB DAC Bit-Perfect · $rateShort",
                    isUsbDacConnected = true,
                    isBitPerfect = true,
                    preferredDevice = usbDevice,
                    negotiatedSampleRateHz = rateHz,
                    negotiatedEncoding = chosen.format.encoding,
                )
            }.getOrNull()
        }
    }

    private fun isSupportedDirectEncoding(encoding: Int): Boolean {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT || encoding == AudioFormat.ENCODING_PCM_16BIT) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED || encoding == AudioFormat.ENCODING_PCM_32BIT) {
                return true
            }
        }
        return false
    }

    private fun encodingPriorityRank(encoding: Int): Int = when {
        encoding == AudioFormat.ENCODING_PCM_FLOAT -> 0
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_32BIT -> 1
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
        encoding == AudioFormat.ENCODING_PCM_16BIT -> 3
        else -> 9
    }

    private fun registerAudioDeviceMonitor() {
        val am = audioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val activeRate = activeSession?.sampleRateHz ?: 48_000
                refreshOutputRoute(activeRate, negotiateBitPerfect = activeSession != null)
                runCatching { onOutputRouteChanged?.invoke() }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val activeRate = activeSession?.sampleRateHz ?: 48_000
                refreshOutputRoute(activeRate, negotiateBitPerfect = false)
                runCatching { onOutputRouteChanged?.invoke() }
            }
        }
        deviceCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, null) }
    }

    // ==================== Core Hardware Decode -> Rust 64-bit DSP -> AudioTrack Loop ====================

    private fun runPlaybackSession(session: PlaybackSession) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var audioTrack: AudioTrack? = null
        var dspHandle = 0L
        var trackEncoding = AudioFormat.ENCODING_PCM_FLOAT
        var trackSampleRate = 48_000
        var producedAnyAudio = false
        var totalWrittenFrames = 0L
        var lastRawHead = 0L
        var unwrappedHead = 0L
        var drainedNaturally = false

        fun resetHeadTracking() {
            totalWrittenFrames = 0L
            lastRawHead = 0L
            unwrappedHead = 0L
        }

        fun readHeadFrames(track: AudioTrack): Long {
            val raw = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(lastRawHead)
            if (raw < lastRawHead && (lastRawHead - raw) > 0x8000_0000L) {
                unwrappedHead += (1L shl 32)
            }
            lastRawHead = raw
            return unwrappedHead + raw
        }

        try {
            extractor = MediaExtractor()
            setExtractorDataSource(extractor, session.uriString)

            var audioTrackIdx = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrackIdx = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || inputFormat == null) {
                if (!session.stopped) {
                    session.onFallbackNeeded("未找到音频轨道，切换至系统播放器")
                }
                return
            }

            extractor.selectTrack(audioTrackIdx)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = readIntFormat(inputFormat, MediaFormat.KEY_SAMPLE_RATE, 48_000)
                .coerceIn(8_000, 384_000)
            var channels = readIntFormat(inputFormat, MediaFormat.KEY_CHANNEL_COUNT, 2)
                .coerceIn(1, 8)
            val durationUs = readLongFormat(inputFormat, MediaFormat.KEY_DURATION, 0L).coerceAtLeast(0L)
            val durationMs = durationUs / 1_000L
            session.durationMs.set(durationMs)

            var sourceBitDepth = detectBitDepthFromFormat(inputFormat, mime, sampleRate)
            var pcmEncoding = readIntFormat(inputFormat, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            val bitrateKbps = estimateBitrateKbps(inputFormat, session.uriString, durationMs)
            val codecName = mapMimeToCodecName(mime, session.uriString)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            // Probe decoder's initial output format immediately (often reveals true PCM_FLOAT / 24-bit precision)
            runCatching {
                val initOut = codec.outputFormat
                sampleRate = readIntFormat(initOut, MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                    .coerceIn(8_000, 384_000)
                channels = readIntFormat(initOut, MediaFormat.KEY_CHANNEL_COUNT, channels)
                    .coerceIn(1, 8)
                pcmEncoding = readIntFormat(initOut, MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
            }

            if (
                session.startPositionMs > 5_000L &&
                durationMs > 15_000L &&
                session.startPositionMs < durationMs - 10_000L
            ) {
                val seekUs = (session.startPositionMs * 1_000L).coerceIn(0L, durationUs)
                runCatching { extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
                session.currentPositionMs.set(session.startPositionMs)
            } else {
                session.currentPositionMs.set(0L)
            }

            var lastDacResult = UsbDacNegotiationResult(statusLabel = _usbDacStatus.value)

            fun publishSpec(safeRate: Int, dacResult: UsbDacNegotiationResult) {
                val isHiRes = safeRate >= 88_200 ||
                    sourceBitDepth >= 24 ||
                    codecName in HIRES_LOSSLESS_CODECS
                val bitPerfectActive = dacResult.isBitPerfect &&
                    dacResult.negotiatedSampleRateHz == safeRate
                val rateShort = HiResAudioSpec.formatSampleRateShort(safeRate)
                val outStage = when {
                    bitPerfectActive -> "USB DAC Bit-Perfect"
                    trackEncoding == AudioFormat.ENCODING_PCM_FLOAT -> "32-bit Float"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        trackEncoding == AudioFormat.ENCODING_PCM_32BIT -> "32-bit PCM"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        trackEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit PCM"
                    else -> "Hi-Res PCM"
                }
                val spec = HiResAudioSpec(
                    codecName = codecName,
                    sampleRateHz = safeRate,
                    bitDepth = sourceBitDepth,
                    bitrateKbps = bitrateKbps,
                    channelCount = channels,
                    isHiRes = isHiRes,
                    isBitPerfectDac = bitPerfectActive,
                    isDirectFloatPipeline = true,
                    outputPipelineLabel = "$codecName · $rateShort/${sourceBitDepth}-bit → 64-bit 精强母带 → $outStage",
                )
                session.onSpecReady(spec, durationMs, dacResult.statusLabel)
            }

            fun openOrReconfigureOutput(newRate: Int, newPcmEnc: Int) {
                val safeRate = newRate.coerceIn(8_000, 384_000)
                val prevBitDepth = sourceBitDepth
                val bitDepthFromCodec = bitDepthFromPcmEncoding(newPcmEnc)
                if (bitDepthFromCodec > sourceBitDepth || sourceBitDepth <= 0) {
                    sourceBitDepth = bitDepthFromCodec
                }
                if (audioTrack != null && trackSampleRate == safeRate && dspHandle != 0L) {
                    if (sourceBitDepth != prevBitDepth) {
                        publishSpec(safeRate, lastDacResult)
                    }
                    return
                }

                // Tear down previous AudioTrack & DSP handle cleanly on sample-rate change
                releaseHardwareRackForSession(session.id)
                audioTrack?.let { old ->
                    runCatching { old.pause() }
                    runCatching { old.flush() }
                    runCatching { old.release() }
                }
                audioTrack = null
                session.audioTrack = null

                if (dspHandle != 0L) {
                    runCatching { SolNativeKernel.destroyAudioDsp(dspHandle) }
                    dspHandle = 0L
                }

                val dacResult = refreshOutputRoute(safeRate, negotiateBitPerfect = true)
                lastDacResult = dacResult
                val buildOut = createHiResAudioTrack(safeRate, dacResult)
                if (buildOut == null) {
                    throw IllegalStateException("AudioTrack 初始化失败 (${safeRate}Hz)")
                }

                audioTrack = buildOut.first
                trackEncoding = buildOut.second
                trackSampleRate = safeRate
                session.sampleRateHz = safeRate
                session.audioTrack = audioTrack
                resetHeadTracking()

                dspHandle = SolNativeKernel.createAudioDsp(safeRate)
                applyDspConfigLocked(dspHandle, latestConfig)

                // Attach hardware MBC + Dolby Spatial Virtualizer on non-Bit-Perfect outputs (no double EQ!)
                bindHardwareRackForSession(session, audioTrack, dacResult.isBitPerfect)

                runCatching {
                    audioTrack?.setVolume(effectiveVolume())
                    applyTrackSpeed(audioTrack!!, currentSpeed, shouldBePlaying = !session.paused)
                    if (!session.paused && !session.stopped) {
                        audioTrack?.play()
                    }
                }

                publishSpec(safeRate, dacResult)
            }

            fun rebuildAudioTrack(safeRate: Int): Boolean {
                // Release hardware effects bound to the old AudioTrack session before replacing the track
                releaseHardwareRackForSession(session.id)
                audioTrack?.let { old ->
                    runCatching { old.pause() }
                    runCatching { old.flush() }
                    runCatching { old.release() }
                }
                audioTrack = null
                session.audioTrack = null

                val dacResult = refreshOutputRoute(safeRate, negotiateBitPerfect = true)
                lastDacResult = dacResult
                val buildOut = createHiResAudioTrack(safeRate, dacResult) ?: return false
                audioTrack = buildOut.first
                trackEncoding = buildOut.second
                trackSampleRate = safeRate
                session.sampleRateHz = safeRate
                session.audioTrack = audioTrack
                resetHeadTracking()

                // Re-bind hardware mastering rack to the newly allocated AudioTrack audioSessionId
                bindHardwareRackForSession(session, audioTrack, dacResult.isBitPerfect)

                runCatching {
                    audioTrack?.setVolume(effectiveVolume())
                    applyTrackSpeed(audioTrack!!, currentSpeed, shouldBePlaying = !session.paused)
                    if (!session.paused && !session.stopped) {
                        audioTrack?.play()
                    }
                }
                publishSpec(safeRate, dacResult)
                return true
            }

            // Initialize output eagerly using container format; re-configures automatically if codec reports a different rate
            openOrReconfigureOutput(sampleRate, pcmEncoding)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var appliedConfigVer = configVersion.get()
            var consecutiveWriteErrors = 0
            var trackRebuildCount = 0

            var stereoScratch = FloatArray(MAX_SLICE_FRAMES * 2)
            var packedByteScratch = ByteArray(MAX_SLICE_FRAMES * 2 * 4)
            var lastTelemetryEmitMs = 0L
            var lastPositionEmitMs = 0L

            // Smoothed spectrum & meter ballistics (fast attack, smooth release)
            val smoothBins = FloatArray(32)
            var smoothPeakL = 0f
            var smoothPeakR = 0f

            while (!session.stopped) {
                // Handle seek requests cleanly even while paused
                val seekReqUs = session.pendingSeekUs.getAndSet(-1L)
                if (seekReqUs >= 0L) {
                    runCatching {
                        extractor.seekTo(seekReqUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        audioTrack?.let { tr ->
                            tr.pause()
                            tr.flush()
                            resetHeadTracking()
                            if (!session.paused) {
                                applyTrackSpeed(tr, currentSpeed, shouldBePlaying = true)
                                tr.setVolume(effectiveVolume())
                                tr.play()
                            }
                        }
                    }
                    inputEos = false
                    outputEos = false
                    val newPosMs = (seekReqUs / 1_000L).coerceAtLeast(0L)
                    session.currentPositionMs.set(newPosMs)
                    session.onPosition(newPosMs, durationMs)
                    lastPositionEmitMs = System.currentTimeMillis()
                }

                // Cooperatively suspend when paused (zero CPU burn)
                if (session.paused && !session.stopped) {
                    synchronized(session.pauseMonitor) {
                        if (session.paused && !session.stopped && session.pendingSeekUs.get() < 0L) {
                            runCatching { session.pauseMonitor.wait(60L) }
                        }
                    }
                    continue
                }
                if (session.stopped) break

                // 1. Feed compressed packets into hardware MediaCodec
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                // 2. Drain decoded PCM buffers -> Rust 64-bit DSP -> AudioTrack
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        sampleRate = readIntFormat(outFmt, MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                            .coerceIn(8_000, 384_000)
                        channels = readIntFormat(outFmt, MediaFormat.KEY_CHANNEL_COUNT, channels)
                            .coerceIn(1, 8)
                        pcmEncoding = readIntFormat(outFmt, MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                        openOrReconfigureOutput(sampleRate, pcmEncoding)
                    }

                    outIdx >= 0 -> {
                        try {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 && !session.stopped) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)

                                val bytesPerSample = bytesPerSampleForEncoding(pcmEncoding)
                                val frameStrideBytes = bytesPerSample * channels
                                val totalFrames = if (frameStrideBytes > 0) bufferInfo.size / frameStrideBytes else 0

                                if (totalFrames > 0) {
                                    producedAnyAudio = true
                                    val sliceMax = if (trackSampleRate >= 88_200) MAX_SLICE_FRAMES_HIRES else MAX_SLICE_FRAMES
                                    if (stereoScratch.size < sliceMax * 2) {
                                        stereoScratch = FloatArray(sliceMax * 2)
                                    }
                                    val neededPackedBytes = sliceMax * 2 * 4
                                    if (packedByteScratch.size < neededPackedBytes) {
                                        packedByteScratch = ByteArray(neededPackedBytes)
                                    }

                                    var frameOffset = 0
                                    while (frameOffset < totalFrames && !session.stopped) {
                                        // Abort remaining slices immediately if user seeked or paused
                                        if (session.pendingSeekUs.get() >= 0L) break
                                        if (session.paused) {
                                            synchronized(session.pauseMonitor) {
                                                if (session.paused && !session.stopped && session.pendingSeekUs.get() < 0L) {
                                                    runCatching { session.pauseMonitor.wait(40L) }
                                                }
                                            }
                                            continue
                                        }

                                        val framesThisSlice = min(sliceMax, totalFrames - frameOffset)
                                        decodeSliceToStereoFloat(
                                            src = outBuf,
                                            baseByteOffset = bufferInfo.offset + frameOffset * frameStrideBytes,
                                            frames = framesThisSlice,
                                            channels = channels,
                                            pcmEncoding = pcmEncoding,
                                            dstInterleavedStereo = stereoScratch,
                                        )

                                        // Lock-free instant DSP parameter refresh
                                        val latestVer = configVersion.get()
                                        if (latestVer != appliedConfigVer && dspHandle != 0L) {
                                            applyDspConfigLocked(dspHandle, latestConfig)
                                            appliedConfigVer = latestVer
                                        }

                                        // Process in-place through Rust 64-bit Double DSP kernel!
                                        val dspOut = if (dspHandle != 0L) {
                                            SolNativeKernel.processAudioBlockInPlace(
                                                dspHandle,
                                                stereoScratch,
                                                framesThisSlice,
                                            )
                                        } else {
                                            null
                                        }

                                        // Emit real-time telemetry at ~35 fps (every ~28 ms)
                                        val nowMs = System.currentTimeMillis()
                                        if (dspOut != null && nowMs - lastTelemetryEmitMs >= TELEMETRY_INTERVAL_MS) {
                                            lastTelemetryEmitMs = nowMs
                                            smoothPeakL = smoothBallistic(smoothPeakL, dspOut.peakL)
                                            smoothPeakR = smoothBallistic(smoothPeakR, dspOut.peakR)
                                            val bins = dspOut.spectrumBins32
                                            val outBins = ArrayList<Float>(32)
                                            for (b in 0 until 32) {
                                                val raw = bins.getOrElse(b) { 0f }.coerceIn(0f, 1f)
                                                val sm = smoothBallistic(smoothBins[b], raw, attack = 0.65f, release = 0.24f)
                                                smoothBins[b] = sm
                                                outBins.add(sm)
                                            }
                                            _telemetry.value = AudioDspTelemetrySnapshot(
                                                peakL = smoothPeakL,
                                                peakR = smoothPeakR,
                                                lufsMomentary = dspOut.lufsMomentary,
                                                limiterGrDb = dspOut.limiterGrDb,
                                                dynamicRangeDb = dspOut.dynamicRangeDb,
                                                spectrumBins32 = outBins,
                                                isActive = true,
                                            )
                                        }

                                        // Write processed 32-bit float (or Bit-Perfect 24/32-bit) PCM to AudioTrack.
                                        // Advance frameOffset strictly by actual frames written (retaining unwritten PCM on short writes),
                                        // wait cooperatively if paused, and rebuild or fail cleanly on ERROR_DEAD_OBJECT / persistent errors.
                                        var sliceWritten = 0
                                        var zeroWriteRetries = 0
                                        while (sliceWritten < framesThisSlice && !session.stopped) {
                                            if (session.pendingSeekUs.get() >= 0L) break
                                            if (session.paused) {
                                                synchronized(session.pauseMonitor) {
                                                    if (session.paused && !session.stopped && session.pendingSeekUs.get() < 0L) {
                                                        runCatching { session.pauseMonitor.wait(40L) }
                                                    }
                                                }
                                                continue
                                            }
                                            val track = audioTrack ?: throw IllegalStateException("AudioTrack 不可用")
                                            val remaining = framesThisSlice - sliceWritten
                                            val writeRes = writeProcessedToAudioTrack(
                                                track = track,
                                                encoding = trackEncoding,
                                                pcmStereoFloat = stereoScratch,
                                                frames = remaining,
                                                byteScratch = packedByteScratch,
                                                startFrame = sliceWritten,
                                            )
                                            if (writeRes > 0) {
                                                val actual = min(writeRes, remaining)
                                                sliceWritten += actual
                                                totalWrittenFrames += actual.toLong()
                                                frameOffset += actual
                                                consecutiveWriteErrors = 0
                                                zeroWriteRetries = 0
                                            } else if (writeRes == 0) {
                                                if (session.paused || session.stopped || session.pendingSeekUs.get() >= 0L) {
                                                    continue
                                                }
                                                zeroWriteRetries++
                                                if (zeroWriteRetries >= MAX_ZERO_WRITE_RETRIES) {
                                                    if (trackRebuildCount < MAX_TRACK_REBUILDS &&
                                                        rebuildAudioTrack(trackSampleRate)
                                                    ) {
                                                        trackRebuildCount++
                                                        zeroWriteRetries = 0
                                                        continue
                                                    }
                                                    throw IllegalStateException("AudioTrack 写入持续无进展")
                                                }
                                                synchronized(session.pauseMonitor) {
                                                    if (!session.stopped && !session.paused && session.pendingSeekUs.get() < 0L) {
                                                        runCatching { session.pauseMonitor.wait(12L) }
                                                    }
                                                }
                                            } else {
                                                // Raw negative error code (e.g. ERROR_DEAD_OBJECT / ERROR_INVALID_OPERATION)
                                                consecutiveWriteErrors++
                                                val deadObject = writeRes == AudioTrack.ERROR_DEAD_OBJECT
                                                if (deadObject || consecutiveWriteErrors >= MAX_WRITE_ERRORS) {
                                                    if (trackRebuildCount < MAX_TRACK_REBUILDS &&
                                                        !session.stopped &&
                                                        rebuildAudioTrack(trackSampleRate)
                                                    ) {
                                                        trackRebuildCount++
                                                        consecutiveWriteErrors = 0
                                                        zeroWriteRetries = 0
                                                        continue
                                                    }
                                                    throw IllegalStateException("AudioTrack 写入失败 ($writeRes)")
                                                }
                                                synchronized(session.pauseMonitor) {
                                                    if (!session.stopped && !session.paused && session.pendingSeekUs.get() < 0L) {
                                                        runCatching { session.pauseMonitor.wait(20L) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Publish smooth timeline progress
                                if (bufferInfo.presentationTimeUs >= 0L) {
                                    val posMs = (bufferInfo.presentationTimeUs / 1_000L).coerceAtLeast(0L)
                                    session.currentPositionMs.set(posMs)
                                    val nowMs = System.currentTimeMillis()
                                    if (nowMs - lastPositionEmitMs >= POSITION_INTERVAL_MS) {
                                        lastPositionEmitMs = nowMs
                                        session.onPosition(posMs, durationMs)
                                    }
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                }

                if (outputEos && !session.stopped) {
                    var eosSeekInterrupted = false
                    // Cooperatively pause if paused or audio focus lost; wake immediately on backward seek!
                    while ((session.paused || !hasAudioFocus) && !session.stopped && session.pendingSeekUs.get() < 0L) {
                        synchronized(session.pauseMonitor) {
                            if ((session.paused || !hasAudioFocus) && !session.stopped && session.pendingSeekUs.get() < 0L) {
                                runCatching { session.pauseMonitor.wait(40L) }
                            }
                        }
                    }
                    if (session.stopped) break
                    if (session.pendingSeekUs.get() >= 0L) {
                        outputEos = false
                        continue
                    }

                    // Drain remaining frames while actively playing; pause/focus-loss pauses drain without advancing,
                    // and any backward seek aborts drain and returns straight to the outer seek+decode loop!
                    val drainTrack = audioTrack
                    if (!session.stopped && drainTrack != null && totalWrittenFrames > 0L) {
                        val headBefore = readHeadFrames(drainTrack)
                        if (headBefore < totalWrittenFrames) {
                            val remainingFrames = (totalWrittenFrames - headBefore).coerceAtLeast(0L)
                            val speed = currentSpeed.coerceIn(0.5f, 2.5f).toDouble()
                            val remainingMs = ((remainingFrames * 1000.0) / (trackSampleRate.coerceAtLeast(8_000) * speed))
                                .toLong()
                                .coerceAtLeast(0L)
                            val drainBudgetMs = (remainingMs + 300L).coerceAtMost(10_000L)
                            var activeElapsedMs = 0L
                            var lastCheckMs = SystemClock.elapsedRealtime()
                            var stopSignaled = false

                            while (!session.stopped) {
                                if (session.pendingSeekUs.get() >= 0L) {
                                    eosSeekInterrupted = true
                                    break
                                }
                                if (session.paused || !hasAudioFocus) {
                                    if (stopSignaled) {
                                        runCatching { drainTrack.pause() }
                                    }
                                    synchronized(session.pauseMonitor) {
                                        if ((session.paused || !hasAudioFocus) &&
                                            !session.stopped &&
                                            session.pendingSeekUs.get() < 0L
                                        ) {
                                            runCatching { session.pauseMonitor.wait(40L) }
                                        }
                                    }
                                    lastCheckMs = SystemClock.elapsedRealtime()
                                    continue
                                }
                                val head = readHeadFrames(drainTrack)
                                if (head >= totalWrittenFrames) break
                                if (!stopSignaled) {
                                    runCatching { drainTrack.stop() }
                                    stopSignaled = true
                                    lastCheckMs = SystemClock.elapsedRealtime()
                                } else if (drainTrack.playState == AudioTrack.PLAYSTATE_PAUSED) {
                                    runCatching { drainTrack.play() }
                                }
                                val now = SystemClock.elapsedRealtime()
                                activeElapsedMs += (now - lastCheckMs).coerceAtLeast(0L)
                                lastCheckMs = now
                                if (activeElapsedMs >= drainBudgetMs) break
                                val waitSlice = min(15L, drainBudgetMs - activeElapsedMs).coerceAtLeast(1L)
                                synchronized(session.pauseMonitor) {
                                    if (!session.stopped && !session.paused && hasAudioFocus && session.pendingSeekUs.get() < 0L) {
                                        runCatching { session.pauseMonitor.wait(waitSlice) }
                                    }
                                }
                            }
                        }
                    }

                    if (session.stopped) break
                    if (eosSeekInterrupted || session.pendingSeekUs.get() >= 0L) {
                        outputEos = false
                        continue
                    }
                    if (session.paused || !hasAudioFocus) {
                        // Never auto-advance to the next track while paused or interrupted by focus loss!
                        continue
                    }
                    drainedNaturally = true
                    emitIdleTelemetry()
                    session.onCompleted()
                    break
                }
            }
        } catch (t: Throwable) {
            if (!session.stopped) {
                emitIdleTelemetry()
                if (!producedAnyAudio) {
                    session.onFallbackNeeded(t.message?.take(64) ?: "硬件直解异常，切换系统播放器")
                } else {
                    session.onPlaybackStateChanged(false, "音频输出异常：${t.message?.take(48) ?: "已停止"}")
                }
            }
        } finally {
            if (dspHandle != 0L) {
                runCatching { SolNativeKernel.destroyAudioDsp(dspHandle) }
            }
            // Only release the shared hardware mastering rack if this session still owns it
            releaseHardwareRackForSession(session.id)
            audioTrack?.let { tr ->
                if (!drainedNaturally) {
                    runCatching { tr.pause() }
                    runCatching { tr.flush() }
                }
                runCatching { tr.stop() }
                runCatching { tr.release() }
            }
            session.audioTrack = null
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            extractor?.let { ex ->
                runCatching { ex.release() }
            }
            var shouldAbandonFocus = false
            synchronized(sessionLock) {
                if (activeSession === session) {
                    activeSession = null
                    shouldAbandonFocus = true
                }
            }
            if (shouldAbandonFocus) {
                abandonAudioFocus()
            }
        }
    }

    private fun applyDspConfigLocked(dspHandle: Long, cfg: HiResDspConfig) {
        if (dspHandle <= 0L) return
        val normalized = cfg.normalized()
        val sol = latestSolution
        val eqArr = FloatArray(10) { i ->
            (sol?.effectiveBands10Db?.getOrElse(i) { 0f } ?: normalized.eqBands10Db.getOrElse(i) { 0f })
                .coerceIn(-12f, 12f)
        }
        SolNativeKernel.configureAudioDsp(
            handle = dspHandle,
            eqGainsDb = eqArr,
            crossfeed = sol?.effectiveCrossfeed ?: normalized.bs2bCrossfeed,
            stereoWidth = sol?.effectiveStereoWidth ?: normalized.stereoWidth,
            balance = normalized.stereoBalance,
            lufsNormEnabled = sol?.enableLufsNorm ?: normalized.lufsNormalization,
            targetLufs = -14f,
            limiterEnabled = sol?.enableLimiter ?: normalized.truePeakLimiter,
            ditherBits = if (sol?.enableDither ?: normalized.tpdfDither24Bit) 24 else 0,
        )
    }

    private fun createHiResAudioTrack(
        sampleRateHz: Int,
        dac: UsbDacNegotiationResult,
    ): Pair<AudioTrack, Int>? {
        val audioAttrs = buildMusicAudioAttributes()
        val preferredEnc = if (dac.isBitPerfect && dac.negotiatedSampleRateHz == sampleRateHz) {
            dac.negotiatedEncoding
        } else {
            AudioFormat.ENCODING_PCM_FLOAT
        }

        val encodingsToTry = buildList {
            add(preferredEnc)
            if (AudioFormat.ENCODING_PCM_FLOAT !in this) add(AudioFormat.ENCODING_PCM_FLOAT)
            if (AudioFormat.ENCODING_PCM_16BIT !in this) add(AudioFormat.ENCODING_PCM_16BIT)
        }

        for (enc in encodingsToTry) {
            val built = runCatching {
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRateHz,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    enc,
                )
                if (minBuf <= 0) return@runCatching null
                val bytesPerFrame = bytesPerSampleForEncoding(enc) * 2
                // ~90ms headroom buffer prevents dropouts during Compose gestures / GC while staying ultra-responsive
                val targetBuf = max(minBuf * 3, (sampleRateHz / 11) * bytesPerFrame)
                val alignedBuf = ((targetBuf + bytesPerFrame - 1) / bytesPerFrame) * bytesPerFrame

                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(enc)
                    .build()

                val track = AudioTrack.Builder()
                    .setAudioAttributes(audioAttrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(alignedBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    track.release()
                    return@runCatching null
                }
                if (dac.isUsbDacConnected && dac.preferredDevice != null) {
                    runCatching { track.preferredDevice = dac.preferredDevice }
                }
                track to enc
            }.getOrNull()
            if (built != null) return built
        }
        return null
    }

    private fun buildMusicAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    private fun applyTrackSpeed(track: AudioTrack, speed: Float, shouldBePlaying: Boolean) {
        runCatching {
            val params = runCatching { track.playbackParams }.getOrNull() ?: PlaybackParams()
            params.speed = speed.coerceIn(0.5f, 2.5f)
            track.playbackParams = params
            if (!shouldBePlaying && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
            }
        }
    }

    private fun emitIdleTelemetry() {
        _telemetry.value = AudioDspTelemetrySnapshot(isActive = false)
    }

    // ==================== Lossless PCM Decoding & Packing Helpers ====================

    private fun decodeSliceToStereoFloat(
        src: ByteBuffer,
        baseByteOffset: Int,
        frames: Int,
        channels: Int,
        pcmEncoding: Int,
        dstInterleavedStereo: FloatArray,
    ) {
        val dup = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val bps = bytesPerSampleForEncoding(pcmEncoding)
        val stride = bps * channels

        fun readSampleNorm(bytePos: Int): Float = when {
            pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT -> {
                val f = dup.getFloat(bytePos)
                if (f.isFinite()) f else 0f
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pcmEncoding == AudioFormat.ENCODING_PCM_32BIT -> {
                dup.getInt(bytePos) * INV_INT32
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pcmEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val b0 = dup.get(bytePos).toInt() and 0xFF
                val b1 = dup.get(bytePos + 1).toInt() and 0xFF
                val b2 = dup.get(bytePos + 2).toInt() // signed high byte sign-extends 24-bit integer
                val s24 = b0 or (b1 shl 8) or (b2 shl 16)
                s24 * INV_INT24
            }

            pcmEncoding == AudioFormat.ENCODING_PCM_8BIT -> {
                ((dup.get(bytePos).toInt() and 0xFF) - 128) * INV_INT8
            }

            else -> {
                dup.getShort(bytePos) * INV_INT16
            }
        }

        when (channels) {
            2 -> {
                var pos = baseByteOffset
                for (f in 0 until frames) {
                    val outIdx = f shl 1
                    dstInterleavedStereo[outIdx] = readSampleNorm(pos)
                    dstInterleavedStereo[outIdx + 1] = readSampleNorm(pos + bps)
                    pos += stride
                }
            }

            1 -> {
                var pos = baseByteOffset
                for (f in 0 until frames) {
                    val s = readSampleNorm(pos)
                    val outIdx = f shl 1
                    dstInterleavedStereo[outIdx] = s
                    dstInterleavedStereo[outIdx + 1] = s
                    pos += stride
                }
            }

            else -> {
                // Clean multichannel (e.g. 5.1 FLAC/WAV) downmix preserving center & surrounds without clipping
                var pos = baseByteOffset
                for (f in 0 until frames) {
                    var l = readSampleNorm(pos)
                    var r = readSampleNorm(pos + bps)
                    if (channels >= 3) {
                        val center = readSampleNorm(pos + bps * 2) * 0.7071f
                        l += center
                        r += center
                    }
                    if (channels >= 6) {
                        l += readSampleNorm(pos + bps * 4) * 0.5f
                        r += readSampleNorm(pos + bps * 5) * 0.5f
                    }
                    val scale = if (channels >= 6) 0.58f else 0.7071f
                    val outIdx = f shl 1
                    dstInterleavedStereo[outIdx] = (l * scale).coerceIn(-1f, 1f)
                    dstInterleavedStereo[outIdx + 1] = (r * scale).coerceIn(-1f, 1f)
                    pos += stride
                }
            }
        }
    }

    private fun writeProcessedToAudioTrack(
        track: AudioTrack,
        encoding: Int,
        pcmStereoFloat: FloatArray,
        frames: Int,
        byteScratch: ByteArray,
        startFrame: Int = 0,
    ): Int {
        if (frames <= 0) return 0
        val startSample = startFrame shl 1
        val sampleCount = frames shl 1
        val endSample = startSample + sampleCount
        return when {
            encoding == AudioFormat.ENCODING_PCM_FLOAT -> {
                val writtenSamples = track.write(pcmStereoFloat, startSample, sampleCount, AudioTrack.WRITE_BLOCKING)
                if (writtenSamples < 0) writtenSamples else (writtenSamples ushr 1)
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_32BIT -> {
                var o = 0
                for (i in startSample until endSample) {
                    val v = (pcmStereoFloat[i].coerceIn(-1f, 1f).toDouble() * 2147483647.0).toInt()
                    byteScratch[o] = (v and 0xFF).toByte()
                    byteScratch[o + 1] = ((v ushr 8) and 0xFF).toByte()
                    byteScratch[o + 2] = ((v ushr 16) and 0xFF).toByte()
                    byteScratch[o + 3] = ((v ushr 24) and 0xFF).toByte()
                    o += 4
                }
                val writtenBytes = track.write(byteScratch, 0, o, AudioTrack.WRITE_BLOCKING)
                if (writtenBytes < 0) writtenBytes else (writtenBytes / 8)
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                var o = 0
                for (i in startSample until endSample) {
                    val v = (pcmStereoFloat[i].coerceIn(-1f, 1f) * 8388607f).roundToInt()
                        .coerceIn(-8388608, 8388607)
                    byteScratch[o] = (v and 0xFF).toByte()
                    byteScratch[o + 1] = ((v ushr 8) and 0xFF).toByte()
                    byteScratch[o + 2] = ((v ushr 16) and 0xFF).toByte()
                    o += 3
                }
                val writtenBytes = track.write(byteScratch, 0, o, AudioTrack.WRITE_BLOCKING)
                if (writtenBytes < 0) writtenBytes else (writtenBytes / 6)
            }

            else -> {
                var o = 0
                for (i in startSample until endSample) {
                    val v = (pcmStereoFloat[i].coerceIn(-1f, 1f) * 32767f).roundToInt()
                        .coerceIn(-32768, 32767)
                    byteScratch[o] = (v and 0xFF).toByte()
                    byteScratch[o + 1] = ((v ushr 8) and 0xFF).toByte()
                    o += 2
                }
                val writtenBytes = track.write(byteScratch, 0, o, AudioTrack.WRITE_BLOCKING)
                if (writtenBytes < 0) writtenBytes else (writtenBytes / 4)
            }
        }
    }

    private fun setExtractorDataSource(extractor: MediaExtractor, uriString: String) {
        if (uriString.startsWith("/")) {
            extractor.setDataSource(uriString)
        } else {
            extractor.setDataSource(appContext, Uri.parse(uriString), null)
        }
    }

    private fun estimateBitrateKbps(format: MediaFormat, uriString: String, durationMs: Long): Int {
        val fromMeta = readIntFormat(format, MediaFormat.KEY_BIT_RATE, 0)
        if (fromMeta > 0) return (fromMeta / 1000).coerceAtLeast(1)
        if (durationMs <= 1_000L) return 0
        val fileBytes = queryFileSizeBytes(uriString)
        if (fileBytes <= 0L) return 0
        return ((fileBytes * 8L) / durationMs).toInt().coerceAtLeast(1)
    }

    private fun queryFileSizeBytes(uriString: String): Long = runCatching {
        if (uriString.startsWith("/")) {
            java.io.File(uriString).length()
        } else {
            appContext.contentResolver.query(
                Uri.parse(uriString),
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0) cursor.getLong(idx) else 0L
                } else {
                    0L
                }
            } ?: 0L
        }
    }.getOrDefault(0L)

    private fun smoothBallistic(
        prev: Float,
        target: Float,
        attack: Float = 0.70f,
        release: Float = 0.25f,
    ): Float {
        val t = if (target.isFinite()) target.coerceIn(0f, 1.25f) else 0f
        val coeff = if (t >= prev) attack else release
        return prev + (t - prev) * coeff
    }

    private class PlaybackSession(
        val id: Long,
        val uriString: String,
        val startPositionMs: Long,
        val onSpecReady: (spec: HiResAudioSpec, durationMs: Long, dacStatus: String) -> Unit,
        val onPosition: (positionMs: Long, durationMs: Long) -> Unit,
        val onCompleted: () -> Unit,
        val onFallbackNeeded: (reason: String) -> Unit,
        val onPlaybackStateChanged: (isPlaying: Boolean, statusHint: String?) -> Unit,
    ) {
        val pauseMonitor = Object()
        @Volatile var paused: Boolean = false
        @Volatile var stopped: Boolean = false
        @Volatile var sampleRateHz: Int = 48_000
        @Volatile var audioTrack: AudioTrack? = null
        @Volatile var workerThread: Thread? = null
        val currentPositionMs = AtomicLong(startPositionMs)
        val durationMs = AtomicLong(0L)
        val pendingSeekUs = AtomicLong(-1L)
    }

    companion object {
        private const val DEFAULT_OUTPUT_STATUS = "32-bit Float Hi-Res 直出"
        private const val DUCK_VOLUME_FACTOR = 0.25f
        private const val CODEC_TIMEOUT_US = 8_000L
        private const val MAX_SLICE_FRAMES = 1024
        private const val MAX_SLICE_FRAMES_HIRES = 2048
        private const val TELEMETRY_INTERVAL_MS = 28L
        private const val POSITION_INTERVAL_MS = 250L
        private const val MAX_WRITE_ERRORS = 4
        private const val MAX_ZERO_WRITE_RETRIES = 40
        private const val MAX_TRACK_REBUILDS = 2

        private const val INV_INT8 = 1f / 128f
        private const val INV_INT16 = 1f / 32768f
        private const val INV_INT24 = 1f / 8388608f
        private const val INV_INT32 = 1f / 2147483648f

        private val HIRES_LOSSLESS_CODECS = setOf("FLAC", "ALAC", "WAV", "DSD", "PCM")

        fun bytesPerSampleForEncoding(encoding: Int): Int = when {
            encoding == AudioFormat.ENCODING_PCM_FLOAT -> 4
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_32BIT -> 4
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            encoding == AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }

        fun bitDepthFromPcmEncoding(encoding: Int): Int = when {
            encoding == AudioFormat.ENCODING_PCM_FLOAT -> 32
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_32BIT -> 32
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            encoding == AudioFormat.ENCODING_PCM_8BIT -> 8
            else -> 16
        }

        fun detectBitDepthFromFormat(format: MediaFormat, mime: String, sampleRateHz: Int): Int {
            val bitsKey = readIntFormat(format, "bits-per-sample", 0)
            if (bitsKey in 8..32) return bitsKey
            val pcmEnc = readIntFormat(format, MediaFormat.KEY_PCM_ENCODING, 0)
            if (pcmEnc != 0) return bitDepthFromPcmEncoding(pcmEnc)
            val lower = mime.lowercase(Locale.ROOT)
            return when {
                sampleRateHz >= 88_200 -> 24
                lower.contains("flac") || lower.contains("alac") || lower.contains("raw") -> 16
                lower.contains("opus") -> 24
                else -> 16
            }
        }

        fun mapMimeToCodecName(mime: String, uriOrName: String = ""): String {
            val m = mime.lowercase(Locale.ROOT)
            return when {
                m.contains("flac") -> "FLAC"
                m.contains("alac") -> "ALAC"
                m.contains("raw") || m.contains("wav") || m.contains("x-wav") -> "WAV"
                m.contains("opus") -> "Opus"
                m.contains("vorbis") || m.contains("ogg") -> "OGG"
                m.contains("mp4a") || m.contains("aac") -> "AAC"
                m.contains("mpeg") || m.contains("mp3") -> "MP3"
                m.contains("ac3") || m.contains("eac3") -> "Dolby"
                else -> inferCodecTagFromText(uriOrName).ifBlank { "PCM" }
            }
        }

        fun inferCodecTagFromText(text: String): String {
            val lower = text.lowercase(Locale.ROOT)
            return when {
                lower.contains(".flac") || lower.contains("flac") -> "FLAC"
                lower.contains(".alac") || lower.contains("alac") -> "ALAC"
                lower.contains(".wav") || lower.contains("wav") -> "WAV"
                lower.contains(".dsf") || lower.contains(".dff") || lower.contains("dsd") -> "DSD"
                lower.contains(".opus") || lower.contains("opus") -> "Opus"
                lower.contains(".ogg") || lower.contains("ogg") || lower.contains("vorbis") -> "OGG"
                lower.contains(".m4a") || lower.contains(".aac") || lower.contains("aac") -> "AAC"
                lower.contains(".mp3") || lower.contains("mp3") -> "MP3"
                else -> ""
            }
        }

        /** Probes format metadata for remote HTTP/HTTPS/radio streams playing via `MediaPlayer`. */
        fun inferStreamSpec(item: OpenMediaItem): HiResAudioSpec {
            val combined = "${item.uri} ${item.coverNote} ${item.title}"
            val codec = inferCodecTagFromText(combined).ifBlank { "STREAM" }
            val bitrateKbps = Regex("""(\d{2,4})\s*k(?:bps)?""", RegexOption.IGNORE_CASE)
                .find(combined)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: if (item.uri.contains("128", ignoreCase = true)) 128 else 0
            val isHiRes = codec in HIRES_LOSSLESS_CODECS
            val bitDepth = if (isHiRes) 24 else 16
            val rateHz = if (codec == "Opus") 48_000 else 44_100
            val detail = buildString {
                append(codec)
                if (bitrateKbps > 0) append(" · ${bitrateKbps}kbps")
                append(" · 在线流 → 系统高保真输出")
            }
            return HiResAudioSpec(
                codecName = codec,
                sampleRateHz = rateHz,
                bitDepth = bitDepth,
                bitrateKbps = bitrateKbps,
                channelCount = 2,
                isHiRes = isHiRes,
                isBitPerfectDac = false,
                isDirectFloatPipeline = false,
                outputPipelineLabel = detail,
            )
        }

        private fun readIntFormat(format: MediaFormat, key: String, fallback: Int): Int =
            runCatching {
                if (format.containsKey(key)) format.getInteger(key) else fallback
            }.getOrDefault(fallback)

        private fun readLongFormat(format: MediaFormat, key: String, fallback: Long): Long =
            runCatching {
                if (format.containsKey(key)) format.getLong(key) else fallback
            }.getOrDefault(fallback)
    }
}
