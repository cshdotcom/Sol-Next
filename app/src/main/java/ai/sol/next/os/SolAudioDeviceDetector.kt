/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.settings.SolSettingsStore
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Real-time Android audio route detector for hands-free voice gating.
 *
 * Used by both Task Execution Voice Broadcast (`仅耳机/车载蓝牙连接自动开启`)
 * and Notification Voice Readout so Sol Next stays completely silent on phone speakers
 * in public spaces and activates automatically the moment wired earphones, USB-C headset,
 * Bluetooth earbuds, or car Bluetooth audio connects.
 */
object SolAudioDeviceDetector {
    enum class OutputRoute {
        SPEAKER,
        WIRED_HEADSET,
        BLUETOOTH_OR_CAR,
    }

    fun detectOutputRoute(context: Context): OutputRoute {
        val mgr = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return OutputRoute.SPEAKER
        val outputs = runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return OutputRoute.SPEAKER
        val scoActive = runCatching {
            val commSco = Build.VERSION.SDK_INT >= 31 &&
                mgr.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            @Suppress("DEPRECATION")
            val legacySco = mgr.isBluetoothScoOn
            commSco || legacySco
        }.getOrDefault(false)
        val sinkTypes = outputs.filter { it.isSink }.map { it.type }
        return classifyOutputTypes(sinkTypes, sdkInt = Build.VERSION.SDK_INT, scoActive = scoActive)
    }

    /**
     * Pure JVM-testable output route classifier across Android 10–16 (API 29–36).
     *
     * Never false-positives on built-in earpiece, built-in speaker/safe-speaker, telephony,
     * HDMI, remote submix, Auracast public broadcast (`TYPE_BLE_BROADCAST`), or idle smartwatch
     * HFP (`TYPE_BLUETOOTH_SCO` when SCO is not actively routed) — ensuring `headset_bt` mode
     * keeps phone speakers 100% silent in public spaces!
     */
    internal fun classifyOutputTypes(
        outputDeviceTypes: Collection<Int>,
        sdkInt: Int = Build.VERSION.SDK_INT,
        scoActive: Boolean = false,
    ): OutputRoute {
        var wired = false
        for (type in outputDeviceTypes) {
            when (type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> return OutputRoute.BLUETOOTH_OR_CAR
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> if (scoActive) return OutputRoute.BLUETOOTH_OR_CAR
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_AUX_LINE,
                AudioDeviceInfo.TYPE_LINE_ANALOG -> wired = true
                else -> {
                    if (sdkInt >= 31 && (type == TYPE_BLE_HEADSET_COMPAT || type == TYPE_BLE_SPEAKER_COMPAT)) {
                        return OutputRoute.BLUETOOTH_OR_CAR
                    }
                    if (sdkInt >= 28 && type == TYPE_HEARING_AID_COMPAT) {
                        return OutputRoute.BLUETOOTH_OR_CAR
                    }
                }
            }
        }
        return if (wired) OutputRoute.WIRED_HEADSET else OutputRoute.SPEAKER
    }

    fun isHeadsetOrCarBluetoothConnected(context: Context): Boolean =
        detectOutputRoute(context) != OutputRoute.SPEAKER

    fun outputRouteLabel(context: Context): String = when (detectOutputRoute(context)) {
        OutputRoute.BLUETOOTH_OR_CAR -> "蓝牙 / 车载音频已连接"
        OutputRoute.WIRED_HEADSET -> "有线 / USB 耳机已连接"
        OutputRoute.SPEAKER -> "当前为手机扬声器"
    }

    /**
     * Pure testable decision rule for automatic task-execution TTS broadcast:
     * - `"off"`: NEVER auto-speak during or after tasks (user can still tap the speaker icon manually).
     * - `"headset_bt"`: Auto-speak ONLY when earphones or car Bluetooth are connected (100% silent on phone speakers in public).
     * - `"always"`: Always speak task progress/completion concisely.
     */
    fun shouldAutoSpeakTask(
        mode: String,
        headsetOrCarBtConnected: Boolean,
        @Suppress("UNUSED_PARAMETER") liveVoiceActive: Boolean = false,
    ): Boolean = when (SolSettingsStore.normalizeTaskVoiceBroadcastMode(mode)) {
        SolSettingsStore.TASK_VOICE_OFF -> false
        SolSettingsStore.TASK_VOICE_ALWAYS -> true
        else -> headsetOrCarBtConnected
    }

    fun shouldAutoSpeakTask(
        context: Context,
        mode: String,
        liveVoiceActive: Boolean = false,
    ): Boolean = shouldAutoSpeakTask(
        mode = mode,
        headsetOrCarBtConnected = isHeadsetOrCarBluetoothConnected(context),
        liveVoiceActive = liveVoiceActive,
    )

    // Literal AudioDeviceInfo constants keep classifyOutputTypes 100% JVM-testable across API 29–36.
    internal const val TYPE_HEARING_AID_COMPAT = 23
    internal const val TYPE_BLE_HEADSET_COMPAT = 26
    internal const val TYPE_BLE_SPEAKER_COMPAT = 27
    internal const val TYPE_BLE_BROADCAST_COMPAT = 30
}
