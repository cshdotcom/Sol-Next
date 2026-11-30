/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Zero-Idle-Battery Zero-Idle-Battery Hardware & Notification Interrupt Guard for Voice Broadcasts.
 *
 * Activates **ONLY** while a voice broadcast (`SolNotificationVoiceReader` or `SolVoiceSpeaker`) is actively
 * playing and immediately unregisters sensors, receivers, and ephemeral MediaSession the millisecond playback ends:
 * 1. **Shake-to-Stop** (`Sensor.TYPE_ACCELEROMETER`, configurable 3-level sensitivity, 2-peak bump filter)
 * 2. **Wave-to-Stop** (`Sensor.TYPE_PROXIMITY`, pocket-safe `far -> near` desk/car-mount hand wave!)
 * 3. **1st-Press Volume-Key & Headset-Button Instant Stop**:
 *    - Ephemeral `MediaSession` + `VolumeProvider(VOLUME_CONTROL_RELATIVE)` catches the **very first**
 *      Volume Up/Down press & Bluetooth earbud/car steering-wheel Pause/Stop globally (foreground, Compose
 *      `ModalBottomSheet` dialogs, 3rd-party apps, AND screen-off lockscreen) WITHOUT even needing Accessibility
 *      and without shifting media volume!
 *    - `SolOsAccessibilityService.onKeyEvent` + `SolCanvasActivity.dispatchKeyEvent` + Compose `onPreviewKeyEvent`
 *    - Dynamic `VOLUME_CHANGED_ACTION` fallback (handles min=0 / max=15 boundary presses cleanly)
 * 4. **Status-Bar "停止播报" Quick-Stop Notification** (1-tap cancel during notification readout)
 */
class SolPlaybackStopGuard(
    private val app: SolNextApp,
) {
    private val lock = Any()
    private val activeClients = HashSet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sensorManager: SensorManager? = app.getSystemService(SensorManager::class.java)
    private val shakeDetector = ShakeDetector()
    private val waveDetector = WaveDetector()
    private val lastStopTriggerMs = AtomicLong(0L)
    private val armedGeneration = AtomicInteger(0)

    @Volatile private var armed = false
    @Volatile private var armedAtUptimeMs = 0L
    @Volatile private var accelRegistered = false
    @Volatile private var proxRegistered = false
    @Volatile private var proxMaxRangeCm = 5f
    @Volatile private var volumeReceiverRegistered = false
    @Volatile private var stopMediaSession: MediaSession? = null

    private val accelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!armed || event == null || event.values.size < 3) return
            val threshold = excessThresholdForSensitivity(app.settings.notificationReadoutShakeSensitivity.value)
            if (shakeDetector.onSample(event.values[0], event.values[1], event.values[2], SystemClock.uptimeMillis(), threshold)) {
                triggerGlobalStop("shake")
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val proxListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!armed || event == null || event.values.isEmpty()) return
            val dist = event.values[0]
            val isNear = dist < minOf(proxMaxRangeCm, PROXIMITY_NEAR_CM)
            if (waveDetector.onSample(isNear = isNear, nowMs = SystemClock.uptimeMillis())) {
                triggerGlobalStop("wave_proximity")
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!armed || !app.settings.notificationReadoutVolumeStop.value) return
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            val cur = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            val prev = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -2)
            if (!shouldTriggerFromVolumeBroadcast(SystemClock.uptimeMillis(), armedAtUptimeMs, cur, prev)) return
            triggerGlobalStop("volume_changed")
        }
    }

    /** True while any notification or assistant voice broadcast is actively playing. */
    fun isBroadcastPlaying(): Boolean =
        app.notificationReader.speaking.value || app.voiceSpeaker.speaking.value

    /**
     * Marks [source] (e.g. `"notice_reader"` or `"voice_speaker"`) as actively broadcasting, arming enabled
     * shake / proximity-wave / volume-key stop listeners immediately. Safe from any thread.
     */
    fun onBroadcastStarted(source: String, previewText: String = "", showStopNotification: Boolean = false) {
        synchronized(lock) {
            activeClients.add(source)
            if (!armed) {
                armed = true
                armedAtUptimeMs = SystemClock.uptimeMillis()
                armedGeneration.incrementAndGet()
                shakeDetector.reset()
                waveDetector.reset()
                registerHardwareListenersLocked()
            }
        }
        if (showStopNotification) {
            showSpeakingNotification(previewText)
        }
    }

    /** Marks [source] as finished; immediately tears down sensors & receivers once all broadcasts stop. */
    fun onBroadcastStopped(source: String, clearStopNotification: Boolean = false) {
        if (clearStopNotification) {
            cancelSpeakingNotification()
        }
        synchronized(lock) {
            activeClients.remove(source)
            if (activeClients.isEmpty() && armed) {
                armed = false
                unregisterHardwareListenersLocked()
            }
        }
    }

    /**
     * Handles hardware keys from `SolOsAccessibilityService.onKeyEvent` or `SolCanvasActivity.dispatchKeyEvent`.
     * Returns `true` (consuming the press cleanly so media volume doesn't jump) ONLY when volume-stop is enabled
     * and a voice broadcast is currently playing; returns `false` immediately otherwise (zero interference!).
     */
    fun handleHardwareKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (!app.settings.notificationReadoutVolumeStop.value) return false
        if (!isStopKeyCode(event.keyCode)) return false
        if (!isBroadcastPlaying()) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            triggerGlobalStop("key_${event.keyCode}")
        }
        return true
    }

    /** Immediately stops BOTH notification voice readout and assistant speaker broadcast, with crisp haptic feedback. */
    fun triggerGlobalStop(reason: String) {
        val nowMs = SystemClock.uptimeMillis()
        val prev = lastStopTriggerMs.get()
        if (nowMs - prev < STOP_DEBOUNCE_MS || !lastStopTriggerMs.compareAndSet(prev, nowMs)) {
            return
        }
        val wasPlaying = isBroadcastPlaying()
        Log.i(TAG, "Hardware/UI voice broadcast stop triggered (reason=$reason, wasPlaying=$wasPlaying)")
        runCatching { app.notificationReader.stop() }
        runCatching { app.voiceSpeaker.stop() }
        cancelSpeakingNotification()
        synchronized(lock) {
            activeClients.clear()
            if (armed) {
                armed = false
                unregisterHardwareListenersLocked()
            }
        }
        if (wasPlaying) {
            performSubtleStopHaptic()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerHardwareListenersLocked() {
        val sm = sensorManager
        if (sm != null && !accelRegistered && app.settings.notificationReadoutShakeStop.value) {
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (accel != null) {
                accelRegistered = runCatching {
                    sm.registerListener(accelListener, accel, SensorManager.SENSOR_DELAY_GAME)
                }.getOrDefault(false)
            }
        }
        if (sm != null && !proxRegistered && app.settings.notificationReadoutWaveStop.value) {
            val prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            if (prox != null) {
                proxMaxRangeCm = prox.maximumRange.takeIf { it > 0f } ?: PROXIMITY_NEAR_CM
                proxRegistered = runCatching {
                    sm.registerListener(proxListener, prox, SensorManager.SENSOR_DELAY_NORMAL)
                }.getOrDefault(false)
            }
        }
        if (!volumeReceiverRegistered && app.settings.notificationReadoutVolumeStop.value) {
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            volumeReceiverRegistered = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    app.registerReceiver(volumeReceiver, filter)
                }
                true
            }.getOrDefault(false)
        }
        if (stopMediaSession == null && app.settings.notificationReadoutVolumeStop.value) {
            stopMediaSession = runCatching {
                MediaSession(app, "SolVoiceStopGuard").apply {
                    setCallback(
                        object : MediaSession.Callback() {
                            override fun onStop() {
                                triggerGlobalStop("media_session_stop")
                            }

                            override fun onPause() {
                                triggerGlobalStop("media_session_pause")
                            }
                        },
                        mainHandler,
                    )
                    setPlaybackToRemote(
                        object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                            override fun onAdjustVolume(direction: Int) {
                                if (direction != 0 && armed && app.settings.notificationReadoutVolumeStop.value) {
                                    triggerGlobalStop("media_session_volume_$direction")
                                }
                            }
                        },
                    )
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(
                                PlaybackState.ACTION_STOP or
                                    PlaybackState.ACTION_PAUSE or
                                    PlaybackState.ACTION_PLAY_PAUSE,
                            )
                            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                            .build(),
                    )
                    isActive = true
                }
            }.onFailure {
                Log.w(TAG, "Ephemeral MediaSession stop guard unavailable: ${it.message}")
            }.getOrNull()
        }
        Log.i(
            TAG,
            "Armed playback stop guard (accel=$accelRegistered, prox=$proxRegistered, mediaSession=${stopMediaSession != null}, volRx=$volumeReceiverRegistered)",
        )
    }

    private fun unregisterHardwareListenersLocked() {
        if (accelRegistered) {
            accelRegistered = false
            runCatching { sensorManager?.unregisterListener(accelListener) }
        }
        if (proxRegistered) {
            proxRegistered = false
            runCatching { sensorManager?.unregisterListener(proxListener) }
        }
        if (volumeReceiverRegistered) {
            volumeReceiverRegistered = false
            runCatching { app.unregisterReceiver(volumeReceiver) }
        }
        stopMediaSession?.let { session ->
            stopMediaSession = null
            runCatching {
                session.isActive = false
                session.release()
            }
        }
    }

    private fun performSubtleStopHaptic() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                app.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(26L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(26L)
            }
        }
    }

    private fun showSpeakingNotification(previewText: String) {
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    STOP_CHANNEL_ID,
                    "通知语音播报控制",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "播报通知时提供一键停止控制"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
            val stopIntent = Intent(app, SolBroadcastStopReceiver::class.java).apply {
                action = ACTION_STOP_BROADCAST
            }
            val stopPi = PendingIntent.getBroadcast(
                app,
                STOP_NOTIFICATION_ID,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val snippet = previewText.trim().take(54).ifBlank { "摇晃手机、挥手遮挡听筒或按音量键可随时停止" }
            val notif = NotificationCompat.Builder(app, STOP_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentTitle("正在语音播报 · 摇晃 / 挥手 / 音量键可立即停止")
                .setContentText(snippet)
                .setOngoing(true)
                .setSilent(true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(stopPi)
                .addAction(android.R.drawable.ic_media_pause, "停止播报", stopPi)
                .build()
            nm.notify(STOP_NOTIFICATION_ID, notif)
        }
    }

    private fun cancelSpeakingNotification() {
        runCatching {
            app.getSystemService(NotificationManager::class.java)?.cancel(STOP_NOTIFICATION_ID)
        }
    }

    /**
     * Pure deterministic 2-peak wrist-shake detector with configurable sensitivity (`1=10.5`, `2=13.5`, `3=18.0 m/s²`).
     * Filters out single car potholes, desk drops, and walking jitter while catching a deliberate quick shake in `< 280 ms`.
     */
    internal class ShakeDetector(
        private val defaultThresholdMps2: Float = DEFAULT_SHAKE_EXCESS_MPS2,
        private val minPeakGapMs: Long = MIN_SHAKE_PEAK_GAP_MS,
        private val maxWindowMs: Long = MAX_SHAKE_WINDOW_MS,
        private val requiredPeaks: Int = REQUIRED_SHAKE_PEAKS,
        private val cooldownMs: Long = SHAKE_COOLDOWN_MS,
    ) {
        private var peakCount = 0
        private var lastPeakMs = -10_000L
        private var windowStartMs = -10_000L
        private var lastTriggerMs = -10_000L

        @Synchronized
        fun reset() {
            peakCount = 0
            lastPeakMs = -10_000L
            windowStartMs = -10_000L
        }

        @Synchronized
        fun onSample(
            ax: Float,
            ay: Float,
            az: Float,
            nowMs: Long,
            excessThresholdMps2: Float = defaultThresholdMps2,
        ): Boolean {
            if (nowMs - lastTriggerMs < cooldownMs) return false
            val mag = sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()
            val excess = abs(mag - GRAVITY_MPS2)
            if (excess < excessThresholdMps2) return false
            if (nowMs - lastPeakMs < minPeakGapMs) return false
            if (peakCount == 0 || (nowMs - windowStartMs) > maxWindowMs) {
                peakCount = 1
                windowStartMs = nowMs
                lastPeakMs = nowMs
                return false
            }
            peakCount++
            lastPeakMs = nowMs
            if (peakCount >= requiredPeaks) {
                peakCount = 0
                lastTriggerMs = nowMs
                return true
            }
            return false
        }
    }

    /**
     * Pure deterministic Zero-idle-battery Proximity Wave-to-Stop detector:
     * Pocket-safe — requires observing `far` first before a `far -> near` transition triggers stop,
     * so a phone already tucked inside a pocket or bag NEVER self-cancels readout!
     */
    internal class WaveDetector(
        private val cooldownMs: Long = SHAKE_COOLDOWN_MS,
    ) {
        private var sawFar = false
        private var lastTriggerMs = -10_000L

        @Synchronized
        fun reset() {
            sawFar = false
        }

        @Synchronized
        fun onSample(isNear: Boolean, nowMs: Long): Boolean {
            if (nowMs - lastTriggerMs < cooldownMs) return false
            if (!isNear) {
                sawFar = true
                return false
            }
            if (sawFar) {
                sawFar = false
                lastTriggerMs = nowMs
                return true
            }
            return false
        }
    }

    companion object {
        private const val TAG = "SolPlaybackStopGuard"
        const val ACTION_STOP_BROADCAST = "ai.sol.next.action.STOP_VOICE_BROADCAST"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val STOP_CHANNEL_ID = "sol_voice_broadcast_control"
        private const val STOP_NOTIFICATION_ID = 40921
        private const val STOP_DEBOUNCE_MS = 220L
        internal const val VOLUME_BROADCAST_ARM_GRACE_MS = 180L
        private const val PROXIMITY_NEAR_CM = 4.0f

        internal const val GRAVITY_MPS2 = 9.80665f
        internal const val GENTLE_SHAKE_EXCESS_MPS2 = 10.5f
        internal const val DEFAULT_SHAKE_EXCESS_MPS2 = 13.5f
        internal const val FIRM_SHAKE_EXCESS_MPS2 = 18.0f
        internal const val MIN_SHAKE_PEAK_GAP_MS = 110L
        internal const val MAX_SHAKE_WINDOW_MS = 680L
        internal const val REQUIRED_SHAKE_PEAKS = 2
        internal const val SHAKE_COOLDOWN_MS = 900L

        internal fun excessThresholdForSensitivity(level: Int): Float = when (level.coerceIn(1, 3)) {
            1 -> GENTLE_SHAKE_EXCESS_MPS2
            3 -> FIRM_SHAKE_EXCESS_MPS2
            else -> DEFAULT_SHAKE_EXCESS_MPS2
        }

        internal fun shouldTriggerFromVolumeBroadcast(
            nowMs: Long,
            armedAtMs: Long,
            cur: Int,
            prev: Int,
        ): Boolean {
            if (armedAtMs > 0L && (nowMs - armedAtMs) < VOLUME_BROADCAST_ARM_GRACE_MS) {
                return cur >= 0 && prev >= 0 && cur != prev
            }
            return true
        }

        internal fun isStopKeyCode(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_MUTE ||
                keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                keyCode == KeyEvent.KEYCODE_MEDIA_STOP
    }
}

/** Handles 1-tap "停止播报" clicks from the status-bar broadcast control notification. */
class SolBroadcastStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != SolPlaybackStopGuard.ACTION_STOP_BROADCAST) return
        val app = context.applicationContext as? SolNextApp ?: return
        app.playbackStopGuard.triggerGlobalStop("notification_action")
    }
}
