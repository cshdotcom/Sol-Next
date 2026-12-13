/*
 * Copyright (c) 2026 重阳 (Chongyang Zhang) — Sol Next Project (Zero-ONNX Acoustic VAD + Bluetooth Wake Engine)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.sol.next.SolNextApp
import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM phonetic & fuzzy wake-word matcher for **`Hi, 阿比比`** (all natural Mandarin + English
 * call styles) AND flexible single/multi-alias custom wake phrases (e.g. `"小星, 你好索尔, Hey Sol"`),
 * with **One-Shot Command Extraction** (e.g. `"Hi, 阿比比，打开抖音帮我搜一下雷军"` -> wakes + runs directly!).
 */
object SolWakeWordMatcher {

    data class WakeMatch(
        val matched: Boolean,
        val matchedAlias: String = "",
        val followUpCommand: String = "",
    )

    private const val BIBI_CLASS = "[比哔碧鼻彼必毕币逼闭壁避秘米笔皮]"
    private const val A_PREFIX = "(?:阿|啊|爱|哈|哎|呀|亚|雅|牙)"
    private const val GREETING_PREFIX = "(?:hi|hey|hello|嗨|海|害|嘿|还|咳|哈喽|你好|喂|小)"

    // High-recall Mandarin & English phonetic variants for ALL natural ways of calling 阿比比
    private val DEFAULT_ABIBI_VARIANTS: List<Regex> = listOf(
        // Greeting + 阿比比 + optional "在吗/你好"
        Regex(
            """$GREETING_PREFIX\s*[,，、!！\s]*$A_PREFIX?\s*${BIBI_CLASS}{2}(?:\s*(?:你好|在吗|在不在|你在吗))?""",
            RegexOption.IGNORE_CASE,
        ),
        // Suffix-greeting forms: "阿比比在吗", "比比你好", "比比在吗", "阿比比你好"
        Regex(
            """$A_PREFIX?\s*${BIBI_CLASS}{2}\s*[,，、\s]*(?:你好|在吗|在不在|你在吗|哈喽|嗨|嘿)""",
            RegexOption.IGNORE_CASE,
        ),
        // Direct call "阿比比" / homophones (requires 3-char phonetic cadence to prevent false wakes on "对比比较"!)
        Regex("""$A_PREFIX\s*${BIBI_CLASS}{2}"""),
        // Mixed Chinese/English uppercase BB variants (HIABB, HI阿BB, 嗨ABB, 嗨BB, 海BB, 阿BB, 小BB)
        Regex(
            """(?:(?:hi|hey|hello|嗨|海|害|嘿|还|咳|你好|喂|小)\s*[,，、!！\s]*(?:a|阿|啊|呀|亚)?|(?:阿|啊|呀|亚))\s*b\s*b(?![A-Za-z])""",
            RegexOption.IGNORE_CASE,
        ),
        // English / Pinyin transcriptions ("hi abibi", "hey abibi", "hello abibi", "abibi", "hi bibi", "hey bibi")
        Regex("""(?:hi|hey|hello)\s*[,，\s]*(?:a\s*)?bi\s*bi\b""", RegexOption.IGNORE_CASE),
        Regex("""\ba\s*bi\s*bi\b""", RegexOption.IGNORE_CASE),
    )

    private val LEADING_PUNCT_REGEX = Regex("""^[，,。！!？?、:：\s]+""")

    private fun isIgnoredWakeSeparator(ch: Char): Boolean =
        ch.isWhitespace() || ch == ',' || ch == '，' || ch == '。' || ch == '!' || ch == '！' || ch == '、' || ch == '?' || ch == '？'

    private fun normalizeCompact(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (!isIgnoredWakeSeparator(ch)) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * Checks whether [rawTranscript] contains the wake phrase (`Hi, 阿比比`, any natural 阿比比 variant,
     * or any alias inside [customPhrase] such as `"小星, 索尔同学"`).
     * If speech continues after the wake word, extracts the clean [WakeMatch.followUpCommand].
     */
    fun match(
        rawTranscript: String,
        customPhrase: String = SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE,
    ): WakeMatch {
        val text = rawTranscript.trim()
        if (text.length < 2) return WakeMatch(matched = false)

        val aliases = SolKwsPhonemeCompiler.splitWakeAliases(customPhrase)
        val allowDefaultAbibi = aliases.isEmpty() || aliases.any { SolKwsPhonemeCompiler.isDefaultAbibiAlias(it) }

        // 1. Check explicit custom user alias(es) first (longest first to prefer specific matches)
        val compactText = normalizeCompact(text)
        val nonDefaultAliases = aliases
            .filterNot { SolKwsPhonemeCompiler.isDefaultAbibiAlias(it) }
            .sortedByDescending { normalizeCompact(it).length }
        for (alias in nonDefaultAliases) {
            val normalizedAlias = normalizeCompact(alias)
            if (normalizedAlias.length >= 2 && compactText.indexOf(normalizedAlias) >= 0) {
                val tail = extractTailAfterMatch(text, alias)
                return WakeMatch(matched = true, matchedAlias = alias, followUpCommand = tail)
            }
        }

        // 2. Check natural 阿比比 variants when default family is active
        if (allowDefaultAbibi) {
            for (rx in DEFAULT_ABIBI_VARIANTS) {
                val m = rx.find(text)
                if (m != null) {
                    val tail = LEADING_PUNCT_REGEX.replaceFirst(text.substring(m.range.last + 1), "").trim()
                    return WakeMatch(
                        matched = true,
                        matchedAlias = m.value.trim(),
                        followUpCommand = if (tail.length >= 2) tail else "",
                    )
                }
            }
            for (alias in aliases) {
                val normalizedAlias = normalizeCompact(alias)
                if (normalizedAlias.length >= 2 && compactText.indexOf(normalizedAlias) >= 0) {
                    val tail = extractTailAfterMatch(text, alias)
                    return WakeMatch(matched = true, matchedAlias = alias, followUpCommand = tail)
                }
            }
        }

        return WakeMatch(matched = false)
    }

    /**
     * Cleans any accidental wake-word echo/residue at the start of a trailing One-Shot transcript.
     */
    fun stripLeadingWakeResidue(
        trailingTranscript: String,
        customPhrase: String = SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE,
    ): String {
        val cleaned = LEADING_PUNCT_REGEX.replaceFirst(trailingTranscript.trim(), "").trim()
        if (cleaned.length < 2) return ""
        val hit = match(cleaned, customPhrase)
        if (hit.matched) return hit.followUpCommand
        return cleaned
    }

    private fun extractTailAfterMatch(original: String, phrase: String): String {
        val keyChars = normalizeCompact(phrase)
        if (keyChars.isEmpty()) return ""
        val compactBuf = StringBuilder(original.length)
        val origIndices = IntArray(original.length)
        for (i in original.indices) {
            val ch = original[i]
            if (isIgnoredWakeSeparator(ch)) continue
            compactBuf.append(ch.lowercaseChar())
            origIndices[compactBuf.length - 1] = i
        }
        val matchStart = compactBuf.toString().indexOf(keyChars)
        if (matchStart < 0) return ""
        val endPos = origIndices[matchStart + keyChars.length - 1] + 1
        if (endPos >= original.length) return ""
        val tail = LEADING_PUNCT_REGEX.replaceFirst(original.substring(endPos), "").trim()
        return if (tail.length >= 2) tail else ""
    }
}

/**
 * **Zero-ONNX Lightweight Wake & Hands-Free Standby Controller (`Hi, 阿比比` + Bluetooth/Car/Pet Activation)**
 *
 * Replaces the legacy 4.4 MB ONNX KWS model with a zero-weight, ultra-low-power architecture:
 * - **Instant Hardware / Pet Triggers (`triggerManualWake`)**: Zero-latency wake from Bluetooth headset
 *   media/voice buttons, Car steering-wheel voice key, or Floating Starling Pet tap — works with ZERO API key!
 * - **Acoustic VAD Hands-Free Standby (`SolAcousticVad` + BYOK Cloud ASR)**: When a BYOK Cloud ASR provider
 *   is configured (e.g. Groq Whisper v3 Turbo, OpenAI, Aliyun FunASR, Deepgram Nova-3), gates 16 kHz audio
 *   with pure-Kotlin `SolAcousticVad` (`< 0.1 ms` / ~0% idle CPU) and transcribes only real human speech bursts
 *   for hands-free `"Hi, 阿比比"` + One-Shot command matching!
 * - **Bluetooth Earbuds & A2DP Music Coexistence**: Live `AudioDeviceCallback` hot-plug detection, smart
 *   music coexistence, and deterministic Bluetooth SCO / `clearCommunicationDevice()` teardown.
 */
class SolWakeWordController(private val app: SolNextApp) {

    data class WakeEvent(
        val alias: String,
        val followUpCommand: String,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    data class WakeState(
        val running: Boolean = false,
        val pausedForMicBusy: Boolean = false,
        val wakePhrase: String = SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE,
        val lastWakeAtMs: Long = 0L,
        val lastHeardPreview: String = "",
        val kwsEngineActive: Boolean = false,
        val bluetoothHeadsetConnected: Boolean = false,
        val bluetoothHeadsetName: String = "",
        val activeMicLabel: String = DEFAULT_MIC_LABEL,
    )

    private enum class MicRouteKind {
        BLE_HEADSET,
        BT_SCO,
        WIRED_OR_USB_HEADSET,
        BUILTIN_MIC,
    }

    private data class WakeMicRoute(
        val inputDevice: AudioDeviceInfo?,
        val commDevice: AudioDeviceInfo?,
        val routeKind: MicRouteKind,
        val bluetoothConnected: Boolean,
        val bluetoothName: String,
        val activeMicLabel: String,
        val scoAvoidedForMusic: Boolean,
    )

    private data class WakeRecorderHandle(
        val recorder: AudioRecord,
        val route: WakeMicRoute,
        val engagedCommDevice: Boolean,
        val engagedLegacySco: Boolean,
        val engagedCommMode: Boolean,
        val previousAudioMode: Int,
    ) {
        val usingBluetoothMic: Boolean
            get() = route.routeKind == MicRouteKind.BLE_HEADSET || route.routeKind == MicRouteKind.BT_SCO
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()
    private val runGeneration = AtomicLong(0L)
    private val pendingCommand = java.util.concurrent.atomic.AtomicReference<Job?>(null)
    private val micRouteVersion = AtomicLong(0L)
    @Volatile private var listenJob: Job? = null
    @Volatile private var lastTriggeredAtMs = 0L
    private val activeWakeRecorder = java.util.concurrent.atomic.AtomicReference<AudioRecord?>(null)

    /** Immediately stops any active wake-word AudioRecord so live voice never hits mic contention on OEM phones. */
    fun releaseMicImmediatelyForLiveVoice() {
        runCatching { activeWakeRecorder.getAndSet(null)?.stop() }
        if (!_state.value.pausedForMicBusy) {
            _state.value = _state.value.copy(pausedForMicBusy = true)
        }
    }

    private val _state = MutableStateFlow(WakeState())
    val state: StateFlow<WakeState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<WakeEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<WakeEvent> = _events.asSharedFlow()

    fun isMicPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Refreshes detected Bluetooth / headset microphone status into [state] immediately. */
    fun refreshAudioRouteState() {
        val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        val cfg = app.realtimeVoicePrefs.state.value
        val route = inspectAudioInputRoute(am, cfg.wakeBluetoothMicEnabled, isOpenMediaPlaying())
        _state.value = _state.value.copy(
            bluetoothHeadsetConnected = route.bluetoothConnected,
            bluetoothHeadsetName = route.bluetoothName,
            activeMicLabel = route.activeMicLabel,
        )
    }

    /**
     * Instant zero-ONNX wake entry point for Bluetooth headset button, Car voice key, or Floating Pet tap.
     * Plays crisp wake feedback and immediately opens continuous hands-free voice (or executes [followUpCommand]).
     */
    fun triggerManualWake(source: String = "tap", followUpCommand: String = "") {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggeredAtMs < 600L) return
        lastTriggeredAtMs = now
        val alias = app.realtimeVoicePrefs.state.value.wakePhrase.ifBlank { SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE }
        val overBt = _state.value.bluetoothHeadsetConnected
        playWakeFeedback(useBluetoothVoiceStream = overBt)
        Log.i(TAG, "Manual wake triggered (source=$source, overBt=$overBt)")
        triggerWakeSuccess(alias, followUpCommand)
    }

    fun startIfEnabled() {
        val cfg = app.realtimeVoicePrefs.state.value
        if (!cfg.wakeWordEnabled) {
            stop()
            return
        }
        start()
    }

    fun start() {
        if (!isMicPermissionGranted()) {
            Log.w(TAG, "Wake standby cannot start without RECORD_AUDIO permission")
            return
        }
        synchronized(lifecycleLock) {
            if (listenJob?.isActive == true) return
            val gen = runGeneration.incrementAndGet()
            val cfg = app.realtimeVoicePrefs.state.value
            val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull()
            val route = am?.let { inspectAudioInputRoute(it, cfg.wakeBluetoothMicEnabled, isOpenMediaPlaying()) }
            _state.value = _state.value.copy(
                running = true,
                pausedForMicBusy = false,
                wakePhrase = cfg.wakePhrase,
                kwsEngineActive = false,
                bluetoothHeadsetConnected = route?.bluetoothConnected ?: false,
                bluetoothHeadsetName = route?.bluetoothName.orEmpty(),
                activeMicLabel = route?.activeMicLabel ?: DEFAULT_MIC_LABEL,
            )
            listenJob = scope.launch { runWakeLoop(gen) }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            runGeneration.incrementAndGet()
            pendingCommand.getAndSet(null)?.cancel()
            listenJob?.cancel()
            listenJob = null
            _state.value = _state.value.copy(
                running = false,
                pausedForMicBusy = false,
                kwsEngineActive = false,
            )
        }
    }

    private fun isMicBusyBySol(): Boolean {
        val liveActive = runCatching { app.liveVoice.state.value.active }.getOrDefault(false)
        val callActive = runCatching {
            app.calls.state.value.phase != ai.sol.next.calls.CallPhase.IDLE
        }.getOrDefault(false)
        val speakerBusy = runCatching { app.voiceSpeaker.speaking.value }.getOrDefault(false)
        val noticeBusy = runCatching { app.notificationReader.speaking.value }.getOrDefault(false)
        return liveActive || callActive || speakerBusy || noticeBusy
    }

    private fun isOpenMediaPlaying(): Boolean =
        runCatching { app.openMedia.state.value.isAudioPlaying }.getOrDefault(false)

    private fun inspectAudioInputRoute(
        am: AudioManager,
        btMicEnabled: Boolean,
        openMediaPlaying: Boolean,
    ): WakeMicRoute {
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
            .getOrDefault(emptyList())
        val commDevices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val bleInput = inputs.firstOrNull { it.type == TYPE_BLE_HEADSET }
        val bleComm = commDevices.firstOrNull { it.type == TYPE_BLE_HEADSET }
        val scoInput = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val scoComm = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val wiredOrUsbInput = inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        val btPrimaryDevice = bleInput ?: bleComm ?: scoInput ?: scoComm
        val btConnected = btPrimaryDevice != null
        val btName = if (btConnected) {
            runCatching { btPrimaryDevice?.productName?.toString()?.trim().orEmpty() }.getOrDefault("").take(28)
        } else {
            ""
        }

        if (btMicEnabled && (bleInput != null || bleComm != null)) {
            val label = if (btName.isNotBlank()) "🎧 $btName (BLE 宽带蓝牙)" else "🎧 BLE 宽带蓝牙耳机"
            return WakeMicRoute(
                inputDevice = bleInput,
                commDevice = bleComm,
                routeKind = MicRouteKind.BLE_HEADSET,
                bluetoothConnected = true,
                bluetoothName = btName,
                activeMicLabel = label,
                scoAvoidedForMusic = false,
            )
        }

        if (btMicEnabled && (scoInput != null || scoComm != null)) {
            if (!openMediaPlaying) {
                val label = if (btName.isNotBlank()) "🎧 $btName (蓝牙耳机)" else "🎧 蓝牙耳机"
                return WakeMicRoute(
                    inputDevice = scoInput,
                    commDevice = scoComm,
                    routeKind = MicRouteKind.BT_SCO,
                    bluetoothConnected = true,
                    bluetoothName = btName,
                    activeMicLabel = label,
                    scoAvoidedForMusic = false,
                )
            }
            if (wiredOrUsbInput != null) {
                return WakeMicRoute(
                    inputDevice = wiredOrUsbInput,
                    commDevice = null,
                    routeKind = MicRouteKind.WIRED_OR_USB_HEADSET,
                    bluetoothConnected = true,
                    bluetoothName = btName,
                    activeMicLabel = "🎧 有线/USB 耳机",
                    scoAvoidedForMusic = true,
                )
            }
            return WakeMicRoute(
                inputDevice = null,
                commDevice = null,
                routeKind = MicRouteKind.BUILTIN_MIC,
                bluetoothConnected = true,
                bluetoothName = btName,
                activeMicLabel = "🎙️ 手机麦克风 (音乐播放避让)",
                scoAvoidedForMusic = true,
            )
        }

        if (wiredOrUsbInput != null) {
            return WakeMicRoute(
                inputDevice = wiredOrUsbInput,
                commDevice = null,
                routeKind = MicRouteKind.WIRED_OR_USB_HEADSET,
                bluetoothConnected = btConnected,
                bluetoothName = btName,
                activeMicLabel = "🎧 有线/USB 耳机",
                scoAvoidedForMusic = false,
            )
        }

        return WakeMicRoute(
            inputDevice = null,
            commDevice = null,
            routeKind = MicRouteKind.BUILTIN_MIC,
            bluetoothConnected = btConnected,
            bluetoothName = btName,
            activeMicLabel = DEFAULT_MIC_LABEL,
            scoAvoidedForMusic = false,
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun openWakeRecorder(
        am: AudioManager?,
        requestedRoute: WakeMicRoute,
    ): WakeRecorderHandle? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_BYTES * 6)

        if (am != null && (requestedRoute.routeKind == MicRouteKind.BLE_HEADSET || requestedRoute.routeKind == MicRouteKind.BT_SCO)) {
            val carrierInCall = runCatching { am.mode == AudioManager.MODE_IN_CALL }.getOrDefault(false)
            if (!carrierInCall) {
                val btHandle = openBluetoothRecorder(am, requestedRoute, minBuf)
                if (btHandle != null) return btHandle
            }
        }

        val fallbackRoute = if (requestedRoute.routeKind == MicRouteKind.WIRED_OR_USB_HEADSET) {
            requestedRoute
        } else {
            requestedRoute.copy(
                inputDevice = null,
                commDevice = null,
                routeKind = MicRouteKind.BUILTIN_MIC,
                activeMicLabel = if (requestedRoute.scoAvoidedForMusic) "🎙️ 手机麦克风 (音乐播放避让)" else DEFAULT_MIC_LABEL,
            )
        }

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        }.getOrNull() ?: return null

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return null
        }
        if (fallbackRoute.routeKind == MicRouteKind.WIRED_OR_USB_HEADSET && fallbackRoute.inputDevice != null) {
            runCatching { rec.setPreferredDevice(fallbackRoute.inputDevice) }
        }
        runCatching { rec.startRecording() }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            return null
        }
        return WakeRecorderHandle(
            recorder = rec,
            route = fallbackRoute,
            engagedCommDevice = false,
            engagedLegacySco = false,
            engagedCommMode = false,
            previousAudioMode = AudioManager.MODE_NORMAL,
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun openBluetoothRecorder(
        am: AudioManager,
        route: WakeMicRoute,
        minBuf: Int,
    ): WakeRecorderHandle? {
        val targetType = if (route.routeKind == MicRouteKind.BLE_HEADSET) {
            TYPE_BLE_HEADSET
        } else {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        val prevMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        var engagedCommDevice = false
        var engagedLegacySco = false
        var engagedCommMode = false
        var rec: AudioRecord? = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commTarget = route.commDevice ?: runCatching {
                    am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                }.getOrNull() ?: return null

                if (route.routeKind == MicRouteKind.BT_SCO && prevMode == AudioManager.MODE_NORMAL) {
                    val modeSet = runCatching {
                        am.mode = AudioManager.MODE_IN_COMMUNICATION
                        true
                    }.getOrDefault(false)
                    if (modeSet) engagedCommMode = true
                }

                val commOk = runCatching { am.setCommunicationDevice(commTarget) }.getOrDefault(false)
                if (!commOk) {
                    cleanupBluetoothRoute(am, false, false, engagedCommMode, prevMode)
                    return null
                }
                engagedCommDevice = true
                delay(if (route.routeKind == MicRouteKind.BLE_HEADSET) 120L else 220L)

                val activeInput = runCatching {
                    am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == targetType }
                }.getOrNull() ?: route.inputDevice

                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf,
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("BT AudioRecord uninitialized")
                if (activeInput != null) runCatching { rec.setPreferredDevice(activeInput) }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("BT AudioRecord failed to start")
                return WakeRecorderHandle(
                    recorder = rec,
                    route = route.copy(inputDevice = activeInput),
                    engagedCommDevice = true,
                    engagedLegacySco = false,
                    engagedCommMode = engagedCommMode,
                    previousAudioMode = prevMode,
                )
            } else {
                if (route.routeKind != MicRouteKind.BT_SCO) return null
                val connectedDeferred = CompletableDeferred<Boolean>()
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                        val state = intent.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            AudioManager.SCO_AUDIO_STATE_DISCONNECTED,
                        )
                        if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) connectedDeferred.complete(true)
                        else if (state == AudioManager.SCO_AUDIO_STATE_ERROR) connectedDeferred.complete(false)
                    }
                }
                var receiverRegistered = false
                try {
                    val sticky = app.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
                    receiverRegistered = true
                    val initialState = sticky?.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED,
                    ) ?: AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    if (initialState == AudioManager.SCO_AUDIO_STATE_CONNECTED) connectedDeferred.complete(true)
                    if (prevMode == AudioManager.MODE_NORMAL) {
                        runCatching {
                            am.mode = AudioManager.MODE_IN_COMMUNICATION
                            engagedCommMode = true
                        }
                    }
                    @Suppress("DEPRECATION")
                    runCatching {
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                        engagedLegacySco = true
                    }.onFailure { throw it }
                    val connected = withTimeoutOrNull(LEGACY_SCO_CONNECT_TIMEOUT_MS) { connectedDeferred.await() } == true
                    @Suppress("DEPRECATION")
                    if (!connected && !am.isBluetoothScoOn) throw IllegalStateException("Legacy BT SCO connect timed out")
                } finally {
                    if (receiverRegistered) runCatching { app.unregisterReceiver(receiver) }
                }

                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf,
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Legacy BT AudioRecord uninitialized")
                route.inputDevice?.let { runCatching { rec.setPreferredDevice(it) } }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("Legacy BT AudioRecord not recording")
                return WakeRecorderHandle(
                    recorder = rec,
                    route = route,
                    engagedCommDevice = false,
                    engagedLegacySco = true,
                    engagedCommMode = engagedCommMode,
                    previousAudioMode = prevMode,
                )
            }
        } catch (ce: CancellationException) {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            cleanupBluetoothRoute(am, engagedCommDevice, engagedLegacySco, engagedCommMode, prevMode)
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Bluetooth wake mic open failed: ${t.message}")
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            cleanupBluetoothRoute(am, engagedCommDevice, engagedLegacySco, engagedCommMode, prevMode)
            return null
        }
    }

    private fun cleanupBluetoothRoute(
        am: AudioManager?,
        engagedCommDevice: Boolean,
        engagedLegacySco: Boolean,
        engagedCommMode: Boolean,
        previousAudioMode: Int,
    ) {
        if (am == null) return
        if (engagedCommDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.clearCommunicationDevice() }
        }
        @Suppress("DEPRECATION")
        if (engagedLegacySco) {
            runCatching {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
        }
        if (engagedCommMode) {
            runCatching {
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = if (previousAudioMode == AudioManager.MODE_IN_COMMUNICATION) {
                        AudioManager.MODE_NORMAL
                    } else {
                        previousAudioMode
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runWakeLoop(gen: Long) {
        // Strictly on-device SenseVoice ASR for wake-word standby — NEVER upload ambient room audio to Cloud ASR!
        val onDeviceAsr = SolSenseVoiceOnDeviceEngine(app)
        val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull()

        val deviceCallback = am?.let { mgr ->
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged(addedDevices)
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged(removedDevices)

                private fun onDevicesChanged(devices: Array<out AudioDeviceInfo>?) {
                    val relevant = devices.isNullOrEmpty() || devices.any { dev ->
                        dev.isSource || dev.type in RELEVANT_HOTPLUG_TYPES
                    }
                    if (!relevant) return
                    val cfg = app.realtimeVoicePrefs.state.value
                    val updated = inspectAudioInputRoute(mgr, cfg.wakeBluetoothMicEnabled, isOpenMediaPlaying())
                    _state.value = _state.value.copy(
                        bluetoothHeadsetConnected = updated.bluetoothConnected,
                        bluetoothHeadsetName = updated.bluetoothName,
                        activeMicLabel = updated.activeMicLabel,
                    )
                    micRouteVersion.incrementAndGet()
                }
            }
            runCatching { mgr.registerAudioDeviceCallback(cb, mainHandler) }
                .onFailure { Log.w(TAG, "registerAudioDeviceCallback failed: ${it.message}") }
                .getOrNull()?.let { cb }
        }

        try {
            while (currentCoroutineContext().isActive && runGeneration.get() == gen) {
                val loopCfg = app.realtimeVoicePrefs.state.value
                if (!loopCfg.wakeWordEnabled) break
                if (!isMicPermissionGranted()) {
                    delay(1_500L)
                    continue
                }
                if (isMicBusyBySol()) {
                    if (!_state.value.pausedForMicBusy) {
                        _state.value = _state.value.copy(pausedForMicBusy = true)
                    }
                    delay(450L)
                    continue
                }
                if (_state.value.pausedForMicBusy) {
                    _state.value = _state.value.copy(pausedForMicBusy = false)
                    delay(350L)
                }

                // Wake-word standby runs STRICTLY on-device (offline SenseVoice ONNX) so ambient room speech
                // is never uploaded to any cloud ASR endpoint.
                if (!hasWakeAsrBackendReady()) {
                    _state.value = _state.value.copy(
                        wakePhrase = loopCfg.wakePhrase,
                        kwsEngineActive = false,
                    )
                    delay(1_200L)
                    continue
                }

                val loopRouteVer = micRouteVersion.get()
                val loopBtMicEnabled = loopCfg.wakeBluetoothMicEnabled
                val loopOpenMediaPlaying = isOpenMediaPlaying()
                val desiredRoute = if (am != null) {
                    inspectAudioInputRoute(am, loopBtMicEnabled, loopOpenMediaPlaying)
                } else {
                    WakeMicRoute(null, null, MicRouteKind.BUILTIN_MIC, false, "", DEFAULT_MIC_LABEL, false)
                }

                var recorderHandle: WakeRecorderHandle? = null
                var pendingTrigger: Pair<String, String>? = null
                var triggeredOverBt = false

                try {
                    recorderHandle = openWakeRecorder(am, desiredRoute)
                    if (recorderHandle == null) {
                        delay(1_500L)
                        continue
                    }
                    val activeRoute = recorderHandle.route
                    val usingBtMic = recorderHandle.usingBluetoothMic
                    val recorder = recorderHandle.recorder
                    activeWakeRecorder.set(recorder)

                    _state.value = _state.value.copy(
                        wakePhrase = loopCfg.wakePhrase,
                        kwsEngineActive = true,
                        bluetoothHeadsetConnected = activeRoute.bluetoothConnected,
                        bluetoothHeadsetName = activeRoute.bluetoothName,
                        activeMicLabel = activeRoute.activeMicLabel,
                    )

                    // Higher user sensitivity -> LOWER SNR threshold (more sensitive / easier to wake),
                    // NOT harder to trigger! Range wakeSensitivity [0.10..0.60] maps to SNR [9.7dB .. 5.7dB].
                    val clampedSens = loopCfg.wakeSensitivity.coerceIn(0.10f, 0.60f)
                    val wakeSnrDb = (10.5f - clampedSens * 8.0f).coerceIn(5.0f, 11.0f)
                    val acousticVad = SolAcousticVad(
                        sampleRate = SAMPLE_RATE,
                        frameMs = FRAME_MS,
                        silenceHangoverMs = WAKE_HANGOVER_MS,
                        minSpeechMs = 120,
                        speechSnrDb = wakeSnrDb,
                    )
                    val frameBuf = ShortArray(FRAME_SAMPLES)
                    val boostedBuf = ShortArray(FRAME_SAMPLES)
                    val preRollRing = Array(PRE_ROLL_FRAMES) { ShortArray(FRAME_SAMPLES) }
                    val preRollLens = IntArray(PRE_ROLL_FRAMES)
                    var preRollHead = 0
                    var preRollCount = 0

                    val burstPcm = ArrayList<ShortArray>(96)
                    var burstSamples = 0
                    var inSpeechBurst = false
                    var burstMs = 0
                    var routeCheckTicks = 0

                    try {
                        while (
                            currentCoroutineContext().isActive &&
                            runGeneration.get() == gen &&
                            app.realtimeVoicePrefs.state.value.wakeWordEnabled &&
                            hasWakeAsrBackendReady()
                        ) {
                            if (isMicBusyBySol()) break
                            if (micRouteVersion.get() != loopRouteVer) break

                            val cfg = app.realtimeVoicePrefs.state.value
                            if (cfg.wakeBluetoothMicEnabled != loopBtMicEnabled) break

                            routeCheckTicks++
                            if (routeCheckTicks >= 24) {
                                routeCheckTicks = 0
                                val nowMediaPlaying = isOpenMediaPlaying()
                                if (nowMediaPlaying != loopOpenMediaPlaying && activeRoute.bluetoothConnected && activeRoute.routeKind != MicRouteKind.BLE_HEADSET) {
                                    break
                                }
                            }

                            var off = 0
                            while (off < frameBuf.size && currentCoroutineContext().isActive && runGeneration.get() == gen) {
                                val n = recorder.read(frameBuf, off, frameBuf.size - off)
                                if (n < 0) throw IllegalStateException("AudioRecord read error $n")
                                if (n == 0) {
                                    delay(4L)
                                    continue
                                }
                                off += n
                            }
                            if (!currentCoroutineContext().isActive || runGeneration.get() != gen || isMicBusyBySol()) break

                            val activeFrame = if (usingBtMic) {
                                applyGainPcm16(frameBuf, boostedBuf, off, BT_MIC_GAIN)
                                boostedBuf
                            } else {
                                frameBuf
                            }

                            val vadRes = acousticVad.processFrame(activeFrame, off)

                            if (!inSpeechBurst) {
                                System.arraycopy(activeFrame, 0, preRollRing[preRollHead], 0, off)
                                preRollLens[preRollHead] = off
                                preRollHead = (preRollHead + 1) % PRE_ROLL_FRAMES
                                if (preRollCount < PRE_ROLL_FRAMES) preRollCount++

                                if (vadRes.event == SolAcousticVad.VadEvent.SPEECH_START || vadRes.isSpeech) {
                                    inSpeechBurst = true
                                    burstPcm.clear()
                                    burstSamples = 0
                                    burstMs = 0
                                    val startIdx = (preRollHead - preRollCount + PRE_ROLL_FRAMES) % PRE_ROLL_FRAMES
                                    for (i in 0 until preRollCount) {
                                        val slot = (startIdx + i) % PRE_ROLL_FRAMES
                                        val len = preRollLens[slot]
                                        burstPcm.add(preRollRing[slot].copyOf(len))
                                        burstSamples += len
                                    }
                                    preRollHead = 0
                                    preRollCount = 0
                                }
                                continue
                            }

                            burstPcm.add(activeFrame.copyOf(off))
                            burstSamples += off
                            burstMs += FRAME_MS

                            if (vadRes.endpointCommitted || burstMs >= MAX_BURST_MS) {
                                inSpeechBurst = false
                                val combined = ShortArray(burstSamples)
                                var pos = 0
                                for (chunk in burstPcm) {
                                    System.arraycopy(chunk, 0, combined, pos, chunk.size)
                                    pos += chunk.size
                                }
                                burstPcm.clear()
                                burstSamples = 0

                                if (combined.size >= MIN_WAKE_AUDIO_SAMPLES) {
                                    val langId = SolSenseVoiceOnDeviceEngine.languageIdForCode(cfg.asrLanguage)
                                    val transcript = runCatching {
                                        val res = onDeviceAsr.transcribe(
                                            pcm16 = combined,
                                            languageId = langId,
                                            withItn = false,
                                            applyHotwords = true,
                                        )
                                        SolLocalNeuralAsr.cleanDecodedText(res.text)
                                    }.getOrDefault("")
                                    if (transcript.isNotBlank()) {
                                        val hit = SolWakeWordMatcher.match(transcript, cfg.wakePhrase)
                                        if (hit.matched) {
                                            val now = SystemClock.elapsedRealtime()
                                            if (now - lastTriggeredAtMs >= WAKE_COOLDOWN_MS) {
                                                lastTriggeredAtMs = now
                                                val followUp = if (cfg.wakeOneShotEnabled) hit.followUpCommand else ""
                                                pendingTrigger = hit.matchedAlias to followUp
                                                triggeredOverBt = usingBtMic
                                                break
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        runCatching { recorder.stop() }
                        runCatching { recorder.release() }
                    }

                    if (pendingTrigger != null && currentCoroutineContext().isActive && runGeneration.get() == gen) {
                        playWakeFeedback(useBluetoothVoiceStream = triggeredOverBt)
                        delay(WAKE_BEEP_TAIL_MS)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Wake loop transient error: ${t.message}")
                    delay(1_200L)
                } finally {
                    activeWakeRecorder.set(null)
                    recorderHandle?.let { h ->
                        cleanupBluetoothRoute(
                            am = am,
                            engagedCommDevice = h.engagedCommDevice,
                            engagedLegacySco = h.engagedLegacySco,
                            engagedCommMode = h.engagedCommMode,
                            previousAudioMode = h.previousAudioMode,
                        )
                    }
                }

                val triggered = pendingTrigger
                if (triggered != null && currentCoroutineContext().isActive && runGeneration.get() == gen) {
                    _state.value = _state.value.copy(pausedForMicBusy = true)
                    triggerWakeSuccess(triggered.first, triggered.second)
                }

                delay(220L)
            }
        } finally {
            // Release this controller's handle on the shared ONNX session cleanly (only frees native memory when no other holder is active).
            runCatching { onDeviceAsr.close() }
            if (am != null && deviceCallback != null) {
                runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
            }
            if (runGeneration.get() == gen) {
                _state.value = _state.value.copy(
                    running = false,
                    pausedForMicBusy = false,
                    kwsEngineActive = false,
                )
            }
        }
    }

    private fun hasWakeAsrBackendReady(): Boolean =
        SolSenseVoiceModelManager.isReady(app)

    private fun triggerWakeSuccess(alias: String, followUpCommand: String) {
        val normalizedFollowUp = SolLiveVoiceEngine.normalizeVoiceUtterance(followUpCommand)
            .ifBlank { followUpCommand.trim() }
        Log.i(TAG, "Wake triggered, followUp=${normalizedFollowUp.isNotBlank()}")
        _state.value = _state.value.copy(
            lastWakeAtMs = System.currentTimeMillis(),
            lastHeardPreview = if (normalizedFollowUp.isNotBlank()) "$alias · $normalizedFollowUp" else alias,
        )
        _events.tryEmit(WakeEvent(alias = alias, followUpCommand = normalizedFollowUp))

        // The companion should only claim work has started after the voice choice is accepted.
        runCatching { app.starPet.onWakeTriggered("") }

        pendingCommand.getAndSet(null)?.cancel()
        if (normalizedFollowUp.isNotBlank()) {
            val job = app.liveVoice.routeWakeCommand(normalizedFollowUp) { executeWakeCommand(normalizedFollowUp) }
            pendingCommand.set(job)
            job.invokeOnCompletion { pendingCommand.compareAndSet(job, null) }
        } else {
            app.liveVoice.start(continuous = true)
        }
    }

    private fun executeWakeCommand(normalizedFollowUp: String) {
        runCatching { app.starPet.onWakeTriggered(normalizedFollowUp) }
        val petReply = runCatching { app.starPet.tryHandleCommand(normalizedFollowUp) }.getOrNull()
        if (!petReply.isNullOrBlank()) {
            runCatching { app.tokenSaver.recordExternalZeroTokenSave(720L) }
            app.voiceSpeaker.speak(petReply, force = true)
            return
        }
        val quickHubReply = runCatching {
            app.superHub.tryQuickCaptureNote(normalizedFollowUp)
                ?: app.tokenSaver.tryZeroTokenAnswer(normalizedFollowUp)
        }.getOrNull()
        if (!quickHubReply.isNullOrBlank()) {
            app.voiceSpeaker.speak(quickHubReply, force = true)
            return
        }
        val local = runCatching {
            SolOnDeviceVoiceBrain.tryHandleInstantLocal(
                app = app,
                rawUtterance = normalizedFollowUp,
                allowDeviceControl = true,
            )
        }.getOrNull()
        if (local != null && local.handled && local.replyText.isNotBlank()) {
            runCatching { app.tokenSaver.recordExternalZeroTokenSave(840L) }
            app.voiceSpeaker.speak(local.replyText, force = true)
            return
        }

        app.session.submitIntent(
            text = normalizedFollowUp,
            laneAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
            speakReply = true,
            cancelRunning = false,
        )
    }

    private fun playWakeFeedback(useBluetoothVoiceStream: Boolean = false) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = app.getSystemService(VibratorManager::class.java)
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = app.getSystemService(Vibrator::class.java)
                v?.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
        runCatching {
            val streamType = if (useBluetoothVoiceStream) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_NOTIFICATION
            }
            val volume = if (useBluetoothVoiceStream) 65 else 55
            val tg = ToneGenerator(streamType, volume)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
            scope.launch {
                delay(180L)
                runCatching { tg.release() }
            }
        }
    }

    private companion object {
        const val TAG = "SolWakeWord"
        const val DEFAULT_MIC_LABEL = "🎙️ 手机麦克风"
        const val TYPE_BLE_HEADSET = 26 // AudioDeviceInfo.TYPE_BLE_HEADSET (API 31+)
        const val SAMPLE_RATE = SolAcousticVad.DEFAULT_SAMPLE_RATE
        const val FRAME_MS = SolAcousticVad.DEFAULT_FRAME_MS // 20 ms
        const val FRAME_SAMPLES = SolAcousticVad.DEFAULT_FRAME_SAMPLES // 320
        const val CHUNK_BYTES = FRAME_SAMPLES * 2
        const val PRE_ROLL_FRAMES = 15 // 300 ms
        const val BT_MIC_GAIN = 1.45f
        const val WAKE_HANGOVER_MS = 450
        const val WAKE_BEEP_TAIL_MS = 130L
        const val LEGACY_SCO_CONNECT_TIMEOUT_MS = 1_200L
        const val MAX_BURST_MS = 3_400
        const val MIN_WAKE_AUDIO_SAMPLES = SAMPLE_RATE / 4 // 250 ms
        const val WAKE_COOLDOWN_MS = 2_600L

        val RELEVANT_HOTPLUG_TYPES = setOf(
            TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )

        fun applyGainPcm16(src: ShortArray, dst: ShortArray, count: Int, gain: Float) {
            for (i in 0 until count) {
                val scaled = (src[i] * gain).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                dst[i] = scaled.toShort()
            }
        }
    }
}
