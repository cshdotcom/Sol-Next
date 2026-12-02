/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Real-phone audio routing for voice sessions (Android 10–16).
 *
 * `USAGE_VOICE_COMMUNICATION` playback goes to the tiny EARPIECE on most phones unless the app puts
 * the device in `MODE_IN_COMMUNICATION` and explicitly selects the loudspeaker. This helper:
 *  - acquires transient audio focus with a real [AudioManager.OnAudioFocusChangeListener] so incoming
 *    calls / other apps pause or stop voice cleanly,
 *  - switches to `MODE_IN_COMMUNICATION` (enables hardware AEC/NS on the paired record session),
 *  - routes to a connected Bluetooth (SCO / BLE / A2DP) / wired / USB headset if any (including
 *    `startBluetoothSco()` on API 29–30), otherwise to `TYPE_BUILTIN_SPEAKER`,
 *  - registers an [AudioDeviceCallback] while active so mid-session headset plug/unplug re-routes live,
 *  - lifts a muted / near-silent voice-call stream volume to an audible level,
 *  - restores EVERYTHING (mode, device, SCO, speakerphone, volume, callback, focus) in [release].
 */
class SolVoiceAudioRouter(
    context: Context,
    private val onFocusLoss: (transient: Boolean) -> Unit = {},
) {
    private val am: AudioManager? = context.applicationContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var focusRequest: AudioFocusRequest? = null
    private var communicationEngaged = false
    private var communicationDeviceTouched = false
    private var scoStarted = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphone = false
    private var previousVoiceVolume = -1
    private var deviceCallback: AudioDeviceCallback? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> onFocusLoss(false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onFocusLoss(true)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val inComm = synchronized(lock) { communicationEngaged }
                if (inComm) onFocusLoss(true)
            }
        }
    }

    /** Transient focus only (used by the cloud-ASR / system-recognizer tiers that don't play duplex audio). */
    fun acquireFocus(exclusive: Boolean = false): Boolean = synchronized(lock) {
        val mgr = am ?: return false
        if (focusRequest != null) return true
        val req = AudioFocusRequest.Builder(
            if (exclusive) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
        )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
        val granted = runCatching { mgr.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || granted == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            focusRequest = req
        }
        return granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** Full-duplex call-style routing: comm mode + loudspeaker (or headset) + hot-plug listener. */
    fun engageCommunication(): String = synchronized(lock) {
        val mgr = am ?: return "no_audio_manager"
        acquireFocus(exclusive = true)
        if (!communicationEngaged) {
            previousMode = runCatching { mgr.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            @Suppress("DEPRECATION")
            previousSpeakerphone = runCatching { mgr.isSpeakerphoneOn }.getOrDefault(false)
            if (previousMode == AudioManager.MODE_IN_CALL) {
                Log.w(TAG, "Carrier MODE_IN_CALL active; skipping MODE_IN_COMMUNICATION override")
                return "carrier_in_call"
            }
            runCatching { mgr.mode = AudioManager.MODE_IN_COMMUNICATION }
                .onFailure { Log.w(TAG, "MODE_IN_COMMUNICATION rejected: ${it.message}") }
            communicationEngaged = true
            registerDeviceCallbackLocked(mgr)
        }
        val route = routeToBestOutputLocked(mgr)
        ensureAudibleVoiceVolume(mgr)
        return route
    }

    private fun registerDeviceCallbackLocked(mgr: AudioManager) {
        if (deviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = reroute()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = reroute()
            private fun reroute() {
                val route = synchronized(lock) {
                    if (!communicationEngaged) return
                    routeToBestOutputLocked(mgr)
                }
                Log.i(TAG, "Audio devices changed -> rerouted to $route")
            }
        }
        runCatching {
            mgr.registerAudioDeviceCallback(cb, mainHandler)
            deviceCallback = cb
        }
    }

    private fun routeToBestOutputLocked(mgr: AudioManager): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { mgr.availableCommunicationDevices }.getOrDefault(emptyList())
            val headset = pickPreferredHeadset(devices)
            val target = headset ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (target != null) {
                val ok = runCatching { mgr.setCommunicationDevice(target) }.getOrDefault(false)
                if (ok) {
                    communicationDeviceTouched = true
                    return if (headset != null) "headset:${target.type}" else "speaker"
                }
            }
            // Fallback check for A2DP-only Bluetooth headsets not listed in communicationDevices.
            val outputs = runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
            val anyHeadset = headset != null || outputs.any { it.type in HEADSET_TYPES }
            @Suppress("DEPRECATION")
            runCatching { mgr.isSpeakerphoneOn = !anyHeadset }
            return if (!anyHeadset) "speaker_legacy" else "headset_legacy"
        }

        // Android 10–11 (API 29–30): explicitly start Bluetooth SCO when a BT headset is connected.
        val outputs = runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        val hasSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val hasOtherHeadset = outputs.any { it.type in HEADSET_TYPES && it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        @Suppress("DEPRECATION")
        if (hasSco) {
            runCatching {
                mgr.isSpeakerphoneOn = false
                if (!scoStarted) {
                    mgr.startBluetoothSco()
                    scoStarted = true
                }
                mgr.isBluetoothScoOn = true
            }
            return "bt_sco_legacy"
        }
        @Suppress("DEPRECATION")
        if (scoStarted) {
            runCatching {
                mgr.isBluetoothScoOn = false
                mgr.stopBluetoothSco()
            }
            scoStarted = false
        }
        @Suppress("DEPRECATION")
        runCatching { mgr.isSpeakerphoneOn = !hasOtherHeadset }
        return if (hasOtherHeadset) "headset_legacy" else "speaker_legacy"
    }

    /** Explicitly toggles loudspeaker vs earpiece/headset routing during live voice conversation across all tiers (1–4). */
    fun setSpeakerphone(enabled: Boolean): Boolean = synchronized(lock) {
        val mgr = am ?: return false
        return runCatching {
            // Engage communication mode on Tier 2/3/4 too so earpiece/speaker/SCO routing takes effect
            // AND always mark communicationEngaged = true so release() restores mode, SCO, and clearCommunicationDevice().
            if (!communicationEngaged) {
                previousMode = runCatching { mgr.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                @Suppress("DEPRECATION")
                previousSpeakerphone = runCatching { mgr.isSpeakerphoneOn }.getOrDefault(false)
                if (previousMode != AudioManager.MODE_IN_CALL) {
                    runCatching { mgr.mode = AudioManager.MODE_IN_COMMUNICATION }
                }
                communicationEngaged = true
                registerDeviceCallbackLocked(mgr)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = runCatching { mgr.availableCommunicationDevices }.getOrDefault(emptyList())
                val target = if (enabled) {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    pickPreferredHeadset(devices) ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                }
                if (target != null && mgr.setCommunicationDevice(target)) {
                    communicationDeviceTouched = true
                    if (enabled && scoStarted) {
                        @Suppress("DEPRECATION")
                        runCatching {
                            mgr.isBluetoothScoOn = false
                            mgr.stopBluetoothSco()
                        }
                        scoStarted = false
                    }
                    return@runCatching true
                }
            }
            @Suppress("DEPRECATION")
            if (enabled) {
                if (scoStarted) {
                    runCatching {
                        mgr.isBluetoothScoOn = false
                        mgr.stopBluetoothSco()
                    }
                    scoStarted = false
                }
                mgr.isSpeakerphoneOn = true
            } else {
                mgr.isSpeakerphoneOn = false
                val outputs = runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
                val hasSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (hasSco && !scoStarted) {
                    runCatching {
                        mgr.startBluetoothSco()
                        scoStarted = true
                        mgr.isBluetoothScoOn = true
                    }
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun pickPreferredHeadset(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
        for (preferredType in HEADSET_PRIORITY) {
            devices.firstOrNull { it.type == preferredType }?.let { return it }
        }
        return null
    }

    private fun ensureAudibleVoiceVolume(mgr: AudioManager) {
        runCatching {
            val stream = AudioManager.STREAM_VOICE_CALL
            val max = mgr.getStreamMaxVolume(stream)
            val cur = mgr.getStreamVolume(stream)
            if (max > 0 && cur < (max * 0.4f).toInt()) {
                if (previousVoiceVolume < 0) previousVoiceVolume = cur
                mgr.setStreamVolume(stream, (max * 0.7f).toInt().coerceAtLeast(1), 0)
            }
        }
    }

    /** Restores normal mode / device / SCO / speakerphone / volume / callback and abandons focus. */
    fun release(): Unit = synchronized(lock) {
        val mgr = am ?: return
        deviceCallback?.let { cb ->
            runCatching { mgr.unregisterAudioDeviceCallback(cb) }
            deviceCallback = null
        }
        // Always clear communication device on Android 12+ and stop Bluetooth SCO unconditionally
        // so routing can never leak across tiers or across the process.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { mgr.clearCommunicationDevice() }
        }
        communicationDeviceTouched = false
        @Suppress("DEPRECATION")
        if (scoStarted) {
            runCatching {
                mgr.isBluetoothScoOn = false
                mgr.stopBluetoothSco()
            }
            scoStarted = false
        }
        if (communicationEngaged) {
            @Suppress("DEPRECATION")
            runCatching { mgr.isSpeakerphoneOn = previousSpeakerphone }
            if (previousVoiceVolume >= 0) {
                runCatching { mgr.setStreamVolume(AudioManager.STREAM_VOICE_CALL, previousVoiceVolume, 0) }
            }
            runCatching {
                mgr.mode = if (previousMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else previousMode
            }
            communicationEngaged = false
            previousVoiceVolume = -1
        }
        focusRequest?.let { req -> runCatching { mgr.abandonAudioFocusRequest(req) } }
        focusRequest = null
    }

    companion object {
        private const val TAG = "SolVoiceRouter"
        private val HEADSET_PRIORITY = listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            26, // TYPE_BLE_HEADSET (API 31)
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            23, // TYPE_HEARING_AID (API 28)
            27, // TYPE_BLE_SPEAKER (API 31)
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_AUX_LINE,
        )
        private val HEADSET_TYPES = HEADSET_PRIORITY.toSet()
    }
}
