/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Built-In Bluetooth Headset Companion)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class BtHeadsetDevice(
    val name: String,
    val addressMasked: String,
    val rawAddress: String,
    val connected: Boolean,
    val batteryPercent: Int,
    val supportsA2dp: Boolean,
    val supportsHfpSco: Boolean,
    val supportsBleAudio: Boolean,
    val deviceKindLabel: String,
)

enum class BtEqPreset(
    val id: String,
    val labelZh: String,
    val bandGainsDb: List<Int>,
    val bassBoostStrength: Int,
) {
    FLAT("flat", "原声均衡", listOf(0, 0, 0, 0, 0), 0),
    VOCAL("vocal", "清晰人声", listOf(-2, 1, 4, 3, 0), 100),
    BASS("bass", "澎湃重低音", listOf(5, 3, 0, 1, 2), 680),
    CLASSIC("classic", "通透古典", listOf(2, 1, -1, 2, 4), 150),
    SLEEP("sleep", "舒缓助眠", listOf(-1, 2, 1, -2, -3), 120),
    EAR_SAFE("ear_safe", "护耳降刺", listOf(-2, 0, 1, -1, -4), 0),
    ;

    companion object {
        fun fromId(raw: String?): BtEqPreset =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: FLAT
    }
}

/**
 * Live hardware Bluetooth A2DP / LE Audio codec profile negotiated between Android and the active headset.
 * Derived exclusively from live [BluetoothA2dp] / [AudioDeviceInfo] telemetry (never fabricated).
 */
data class BluetoothCodecProfile(
    val codecName: String,
    val sampleRateKhz: String,
    val bitDepthLabel: String,
    val channelModeLabel: String,
    val isHiResCodec: Boolean,
    val codecTypeId: Int = -1,
) {
    /** Single-line summary e.g. `"LDAC · 96kHz · 24-bit"` or `"AAC · 48kHz · 16-bit"`. */
    fun toSummary(): String = buildList {
        if (codecName.isNotBlank()) add(codecName)
        if (sampleRateKhz.isNotBlank()) add(sampleRateKhz)
        if (bitDepthLabel.isNotBlank()) add(bitDepthLabel)
    }.joinToString(" · ")
}

data class BtHeadsetState(
    val bluetoothEnabled: Boolean = false,
    val permissionGranted: Boolean = false,
    val activeDevice: BtHeadsetDevice? = null,
    val pairedAudioDevices: List<BtHeadsetDevice> = emptyList(),
    val audioRouteLabel: String = "手机扬声器",
    val hasBtMicInput: Boolean = false,
    val eqPreset: BtEqPreset = BtEqPreset.FLAT,
    val eqBandLevelsDb: List<Int> = listOf(0, 0, 0, 0, 0),
    val eqAvailable: Boolean = false,
    val bassBoostStrength: Int = 0,
    val mediaVolumePercent: Int = 60,
    val voiceVolumePercent: Int = 70,
    val micTestRunning: Boolean = false,
    val micTestLevel: Float = 0f,
    val micTestSourceLabel: String = "",
    val finderTonePlaying: Boolean = false,
    val statusMessage: String = "",
    val stereoBalance: Float = 0f,
    val estimatedRemainingMin: Int = -1,
    val syncPulseRunning: Boolean = false,
    val syncPulseBeatCount: Int = 0,
    val codecProfile: BluetoothCodecProfile? = null,
    val codecSummary: String = "未连接",
)

typealias BluetoothHeadsetState = BtHeadsetState

/**
 * Dedicated Built-In Bluetooth Earbuds & Headset Companion Engine (`ai.sol.next.bluetooth`).
 *
 * Pure Android Bluetooth, AudioManager & AudioFX implementation (zero external APK bloat):
 * - Live Bluetooth audio device + battery discovery (A2DP / HFP SCO / BLE Audio + reflection & broadcast cache)
 * - Graceful fallback to `AudioManager` device info even before `BLUETOOTH_CONNECT` is granted
 * - Real-time hot-plug monitoring via `AudioDeviceCallback` + `BroadcastReceiver`
 * - Persisted 5-band hardware `Equalizer` + `BassBoost` + media/voice stream volume control
 * - Pure-PCM stereo L/R earbud channel test & 12-second pulsing high-clarity Find-My-Earbuds acoustic ping
 * - 4-second real-time Bluetooth microphone pickup RMS meter with safe communication-device cleanup
 */
class SolBluetoothHeadsetEngine private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(AudioManager::class.java) }.getOrNull()
    private val btManager: BluetoothManager? =
        runCatching { appContext.getSystemService(BluetoothManager::class.java) }.getOrNull()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class BatteryDrainTracker(
        val anchorPercent: Int,
        val anchorTimeMs: Long,
        val lastPercent: Int,
        val lastTimeMs: Long,
    )

    private val batteryCache = ConcurrentHashMap<String, Int>()
    private val batteryDrainTrackers = ConcurrentHashMap<String, BatteryDrainTracker>()
    private val drainLock = Any()
    private val monitorLock = Any()
    private val audioFxLock = Any()
    private val acousticLock = Any()
    private val micLock = Any()

    private var monitorRefCount = 0
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var btReceiverRegistered = false
    @Volatile private var a2dpProxy: BluetoothA2dp? = null
    @Volatile private var a2dpProxyRequested = false
    @Volatile private var headsetProxy: BluetoothHeadset? = null
    @Volatile private var headsetProxyRequested = false
    @Volatile private var lastTempA2dpProbeAtMs = 0L
    @Volatile private var cachedBroadcastCodec: Pair<String, BluetoothCodecProfile>? = null

    // One-shot guards for hidden Bluetooth APIs restricted on targetSdk 36 (Android 16+)
    private val hiddenIsConnectedUnavailable = AtomicBoolean(false)
    private val hiddenBatteryUnavailable = AtomicBoolean(false)
    private val hiddenActiveDeviceUnavailable = AtomicBoolean(false)
    private val hiddenCodecStatusUnavailable = AtomicBoolean(false)

    private data class AudioFxApplyResult(
        val eqApplied: Boolean,
        val bassApplied: Boolean,
    )

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var audioFxProbed = false
    private val audioFxSeq = AtomicLong(0L)

    private val acousticGeneration = AtomicLong(0L)
    @Volatile private var acousticJob: Job? = null
    @Volatile private var activeAudioTrack: AudioTrack? = null

    private val micTestGeneration = AtomicLong(0L)
    @Volatile private var micTestJob: Job? = null

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<BtHeadsetState> = _state.asStateFlow()

    private val a2dpServiceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.A2DP) return
            val a2dp = proxy as? BluetoothA2dp ?: return
            val keepBound = synchronized(monitorLock) {
                if (monitorRefCount > 0) {
                    a2dpProxy = a2dp
                    true
                } else {
                    a2dpProxy = null
                    a2dpProxyRequested = false
                    false
                }
            }
            if (keepBound) {
                refreshInternal(allowTempA2dpProbe = false)
            } else {
                // One-shot refresh while monitorRefCount == 0: read live codec once and immediately close
                // the temporary BluetoothA2dp Binder proxy so it NEVER leaks!
                val adapter = runCatching { btManager?.adapter }.getOrNull()
                try {
                    if (isBluetoothConnectPermissionGranted()) {
                        val activeDev = _state.value.activeDevice
                        val btDev = if (activeDev != null) resolveActiveA2dpDevice(a2dp, adapter, activeDev) else null
                        val codec = readA2dpCodecProfileReflect(a2dp, btDev)
                        if (codec != null) {
                            val addrKey = activeDev?.rawAddress?.trim()?.uppercase(Locale.ROOT)
                                ?.takeIf { it.isNotEmpty() }
                                ?: runCatching { btDev?.address?.trim()?.uppercase(Locale.ROOT) }
                                    .getOrNull()
                                    ?.takeIf { it.isNotEmpty() }
                                ?: "ACTIVE"
                            cachedBroadcastCodec = addrKey to codec
                        }
                    }
                } finally {
                    runCatching { adapter?.closeProfileProxy(BluetoothProfile.A2DP, a2dp) }
                }
                refreshInternal(allowTempA2dpProbe = false)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) {
                synchronized(monitorLock) {
                    a2dpProxy = null
                    a2dpProxyRequested = false
                }
            }
        }
    }

    private val headsetServiceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HEADSET) return
            val hs = proxy as? BluetoothHeadset ?: return
            val keepBound = synchronized(monitorLock) {
                if (monitorRefCount > 0) {
                    headsetProxy = hs
                    true
                } else {
                    headsetProxy = null
                    headsetProxyRequested = false
                    false
                }
            }
            if (keepBound) {
                refreshInternal(allowTempA2dpProbe = false)
            } else {
                val adapter = runCatching { btManager?.adapter }.getOrNull()
                runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, hs) }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                synchronized(monitorLock) {
                    headsetProxy = null
                    headsetProxyRequested = false
                }
            }
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                ACTION_BATTERY_LEVEL_CHANGED -> {
                    val device = extractBluetoothDeviceExtra(intent)
                    val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                    if (device != null && level in 0..100) {
                        val addr = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull()
                        if (!addr.isNullOrBlank()) {
                            batteryCache[addr] = level
                        }
                    }
                }
                ACTION_A2DP_CODEC_CONFIG_CHANGED -> {
                    val device = extractBluetoothDeviceExtra(intent)
                    val addrKey = runCatching { device?.address?.trim()?.uppercase(Locale.ROOT) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: "ACTIVE"
                    val statusObj = extractCodecStatusExtra(intent)
                    val parsed = parseCodecStatusReflect(statusObj)
                    if (parsed != null) {
                        cachedBroadcastCodec = addrKey to parsed
                    }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = extractBluetoothDeviceExtra(intent)
                    val addr = runCatching { device?.address?.trim()?.uppercase(Locale.ROOT) }.getOrNull()
                    val cached = cachedBroadcastCodec
                    if (cached != null && (addr.isNullOrBlank() || cached.first == addr || cached.first == "ACTIVE")) {
                        cachedBroadcastCodec = null
                    }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val stateExtra = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (stateExtra != BluetoothAdapter.STATE_ON) {
                        cachedBroadcastCodec = null
                    }
                }
            }
            refresh()
        }
    }

    init {
        restorePersistedDrainAnchor()
        refresh()
    }

    private fun loadInitialState(): BtHeadsetState {
        val preset = BtEqPreset.fromId(prefs.getString(K_EQ_PRESET, BtEqPreset.FLAT.id))
        val savedBands = parseBandsCsv(prefs.getString(K_EQ_BANDS, null)) ?: preset.bandGainsDb
        val savedBass = prefs.getInt(K_BASS_STRENGTH, preset.bassBoostStrength).coerceIn(0, 1000)
        val savedBalance = prefs.getFloat(K_STEREO_BALANCE, 0f).coerceIn(-1f, 1f)
        return BtHeadsetState(
            eqPreset = preset,
            eqBandLevelsDb = savedBands,
            bassBoostStrength = savedBass,
            mediaVolumePercent = readStreamVolumePercent(AudioManager.STREAM_MUSIC, 60),
            voiceVolumePercent = readStreamVolumePercent(AudioManager.STREAM_VOICE_CALL, 70),
            stereoBalance = savedBalance,
        )
    }

    private fun restorePersistedDrainAnchor() {
        val key = prefs.getString(K_DRAIN_ANCHOR_KEY, null)?.trim().orEmpty()
        val pct = prefs.getInt(K_DRAIN_ANCHOR_PCT, -1)
        val ts = prefs.getLong(K_DRAIN_ANCHOR_TS, 0L)
        val now = System.currentTimeMillis()
        if (key.isNotEmpty() && pct in 1..100 && ts > 0L && now >= ts && now - ts <= DRAIN_ANCHOR_MAX_AGE_MS) {
            batteryDrainTrackers[key] = BatteryDrainTracker(
                anchorPercent = pct,
                anchorTimeMs = ts,
                lastPercent = pct,
                lastTimeMs = ts,
            )
        }
    }

    private fun observeActiveDeviceBatteryDrain(device: BtHeadsetDevice?): Int {
        if (device == null || device.batteryPercent !in 0..100) return -1
        val devKey = device.rawAddress.takeIf { it.isNotBlank() }
            ?: "NAME:${device.name.trim().lowercase(Locale.ROOT)}"
        val nowMs = System.currentTimeMillis()
        val pct = device.batteryPercent
        synchronized(drainLock) {
            val existing = batteryDrainTrackers[devKey]
            if (existing == null ||
                pct > existing.lastPercent || // Earbuds were recharged in case
                nowMs < existing.anchorTimeMs ||
                (nowMs - existing.anchorTimeMs) > DRAIN_ANCHOR_MAX_AGE_MS
            ) {
                val fresh = BatteryDrainTracker(
                    anchorPercent = pct,
                    anchorTimeMs = nowMs,
                    lastPercent = pct,
                    lastTimeMs = nowMs,
                )
                batteryDrainTrackers[devKey] = fresh
                prefs.edit()
                    .putString(K_DRAIN_ANCHOR_KEY, devKey)
                    .putInt(K_DRAIN_ANCHOR_PCT, pct)
                    .putLong(K_DRAIN_ANCHOR_TS, nowMs)
                    .apply()
                return -1
            }
            val updated = if (pct < existing.lastPercent) {
                existing.copy(lastPercent = pct, lastTimeMs = nowMs)
            } else {
                existing
            }
            batteryDrainTrackers[devKey] = updated
            return estimateRemainingMinutes(
                anchorPercent = updated.anchorPercent,
                anchorTimeMs = updated.anchorTimeMs,
                currentPercent = pct,
                currentTimeMs = nowMs,
            )
        }
    }

    fun isBluetoothConnectPermissionGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun isRecordAudioPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Refreshes Bluetooth adapter status, bonded audio devices, live AudioManager routes,
     * real headset battery percentages, and current media/voice volume levels.
     */
    fun refresh() {
        refreshInternal(allowTempA2dpProbe = true)
    }

    private fun refreshInternal(allowTempA2dpProbe: Boolean) {
        val adapter: BluetoothAdapter? = runCatching { btManager?.adapter }.getOrNull()
        val btEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        val permGranted = isBluetoothConnectPermissionGranted()

        val outputs = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val inputs = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val hasBtMic = inputs.any { isBluetoothMicType(it.type) }
        val activeAudioBtMap = collectActiveBluetoothAudioDevices(outputs, inputs)
        val hasWiredHeadset = outputs.any { isWiredHeadsetType(it.type) }

        val discoveredDevices = if (permGranted && adapter != null) {
            discoverBondedAndActiveDevices(adapter, activeAudioBtMap)
        } else {
            buildFallbackDevicesFromAudio(activeAudioBtMap)
        }

        val sortedDevices = discoveredDevices.sortedWith(
            compareByDescending<BtHeadsetDevice> { it.connected }
                .thenByDescending { it.supportsBleAudio || it.supportsA2dp }
                .thenByDescending { it.batteryPercent >= 0 }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )

        val activeDevice = sortedDevices.firstOrNull { dev ->
            dev.connected && (
                activeAudioBtMap.values.any { info ->
                    (dev.rawAddress.isNotBlank() && info.rawAddress.equals(dev.rawAddress, ignoreCase = true)) ||
                        (info.name.isNotBlank() && info.name.equals(dev.name, ignoreCase = true))
                }
            )
        } ?: sortedDevices.firstOrNull { it.connected }

        val routeLabel = when {
            activeDevice != null -> "蓝牙耳机 · ${activeDevice.name}"
            activeAudioBtMap.isNotEmpty() -> {
                val firstName = activeAudioBtMap.values.first().name.ifBlank { "蓝牙音频" }
                "蓝牙音频 · $firstName"
            }
            hasWiredHeadset -> "有线 / USB 耳机"
            else -> "手机扬声器"
        }

        val mediaVol = readStreamVolumePercent(AudioManager.STREAM_MUSIC, _state.value.mediaVolumePercent)
        val voiceVol = readStreamVolumePercent(AudioManager.STREAM_VOICE_CALL, _state.value.voiceVolumePercent)
        val estimatedRemainingMin = observeActiveDeviceBatteryDrain(activeDevice)

        if (btEnabled && permGranted && activeDevice != null) {
            ensureA2dpProxyBound(adapter, allowWhenUnmonitored = allowTempA2dpProbe)
            ensureHeadsetProxyBound(adapter)
        }
        val (codecProfile, codecSummary) = inspectLiveCodecTelemetry(
            adapter = adapter,
            permGranted = permGranted,
            activeDevice = activeDevice,
            outputs = outputs,
        )

        _state.update { cur ->
            cur.copy(
                bluetoothEnabled = btEnabled,
                permissionGranted = permGranted,
                activeDevice = activeDevice,
                pairedAudioDevices = sortedDevices,
                audioRouteLabel = routeLabel,
                hasBtMicInput = hasBtMic,
                mediaVolumePercent = mediaVol,
                voiceVolumePercent = voiceVol,
                estimatedRemainingMin = estimatedRemainingMin,
                codecProfile = codecProfile,
                codecSummary = codecSummary,
            )
        }
    }

    private data class ActiveAudioBtEntry(
        val key: String,
        val name: String,
        val rawAddress: String,
        val supportsA2dp: Boolean,
        val supportsHfpSco: Boolean,
        val supportsBleAudio: Boolean,
    )

    private fun collectActiveBluetoothAudioDevices(
        outputs: List<AudioDeviceInfo>,
        inputs: List<AudioDeviceInfo>,
    ): Map<String, ActiveAudioBtEntry> {
        val map = LinkedHashMap<String, ActiveAudioBtEntry>()
        val allBt = (outputs + inputs).filter { isBluetoothAudioType(it.type) }
        for (info in allBt) {
            val rawAddr = runCatching { info.address?.trim().orEmpty() }.getOrDefault("")
            val prodName = runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
            val key = when {
                isLikelyMacAddress(rawAddr) -> rawAddr.uppercase(Locale.ROOT)
                prodName.isNotBlank() -> "NAME:${prodName.lowercase(Locale.ROOT)}"
                else -> "AUDIO_ID:${info.id}"
            }
            val isA2dp = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            val isSco = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            val isBle = info.type == TYPE_BLE_HEADSET_COMPAT ||
                info.type == TYPE_BLE_SPEAKER_COMPAT ||
                info.type == TYPE_HEARING_AID_COMPAT
            val prev = map[key]
            if (prev == null) {
                map[key] = ActiveAudioBtEntry(
                    key = key,
                    name = prodName.ifBlank { "蓝牙耳机" },
                    rawAddress = if (isLikelyMacAddress(rawAddr)) rawAddr.uppercase(Locale.ROOT) else "",
                    supportsA2dp = isA2dp,
                    supportsHfpSco = isSco,
                    supportsBleAudio = isBle,
                )
            } else {
                map[key] = prev.copy(
                    name = if (prev.name == "蓝牙耳机" && prodName.isNotBlank()) prodName else prev.name,
                    rawAddress = prev.rawAddress.ifBlank { if (isLikelyMacAddress(rawAddr)) rawAddr.uppercase(Locale.ROOT) else "" },
                    supportsA2dp = prev.supportsA2dp || isA2dp,
                    supportsHfpSco = prev.supportsHfpSco || isSco,
                    supportsBleAudio = prev.supportsBleAudio || isBle,
                )
            }
        }
        return map
    }

    @SuppressLint("MissingPermission")
    private fun discoverBondedAndActiveDevices(
        adapter: BluetoothAdapter,
        activeAudioBtMap: Map<String, ActiveAudioBtEntry>,
    ): List<BtHeadsetDevice> {
        if (!isBluetoothConnectPermissionGranted()) {
            return buildFallbackDevicesFromAudio(activeAudioBtMap)
        }
        val bonded = runCatching { adapter.bondedDevices?.toList().orEmpty() }.getOrDefault(emptyList())
        val a2dpConnState = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP)
        }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        val hfpConnState = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
        }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        val leConnState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                adapter.getProfileConnectionState(BluetoothProfile.LE_AUDIO)
            }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        } else {
            BluetoothProfile.STATE_DISCONNECTED
        }
        val anyGlobalAudioProfileConnected =
            a2dpConnState == BluetoothProfile.STATE_CONNECTED ||
                hfpConnState == BluetoothProfile.STATE_CONNECTED ||
                leConnState == BluetoothProfile.STATE_CONNECTED

        val matchedActiveKeys = HashSet<String>()
        val audioCandidates = mutableListOf<Pair<BluetoothDevice, ActiveAudioBtEntry?>>()

        for (dev in bonded) {
            val addr = runCatching { dev.address?.trim().orEmpty().uppercase(Locale.ROOT) }.getOrDefault("")
            val name = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
            val activeMatch = activeAudioBtMap[addr] ?: activeAudioBtMap.values.firstOrNull { entry ->
                name.isNotBlank() && entry.name.equals(name, ignoreCase = true)
            }
            if (activeMatch != null) {
                matchedActiveKeys += activeMatch.key
            }
            if (activeMatch != null || isLikelyAudioBluetoothDevice(dev, name)) {
                audioCandidates += (dev to activeMatch)
            }
        }

        val result = mutableListOf<BtHeadsetDevice>()
        val singleAudioCandidate = audioCandidates.size == 1

        val publicA2dpConnected = runCatching { a2dpProxy?.connectedDevices.orEmpty() }.getOrDefault(emptyList())
        val publicHeadsetConnected = runCatching { headsetProxy?.connectedDevices.orEmpty() }.getOrDefault(emptyList())
        val publicConnectedAddrs = HashSet<String>(publicA2dpConnected.size + publicHeadsetConnected.size).apply {
            for (d in publicA2dpConnected) {
                runCatching { d.address?.trim()?.uppercase(Locale.ROOT) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            for (d in publicHeadsetConnected) {
                runCatching { d.address?.trim()?.uppercase(Locale.ROOT) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }

        for ((dev, activeMatch) in audioCandidates) {
            val addr = runCatching { dev.address?.trim().orEmpty().uppercase(Locale.ROOT) }.getOrDefault("")
            val rawName = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
            val displayName = rawName.ifBlank { activeMatch?.name?.ifBlank { "蓝牙耳机" } ?: "蓝牙耳机" }
            val publicProfileConnected = (addr.isNotEmpty() && addr in publicConnectedAddrs) ||
                runCatching { a2dpProxy?.getConnectionState(dev) == BluetoothProfile.STATE_CONNECTED }.getOrDefault(false) ||
                runCatching { headsetProxy?.getConnectionState(dev) == BluetoothProfile.STATE_CONNECTED }.getOrDefault(false)
            val reflectConnected = if (activeMatch != null || publicProfileConnected) {
                true
            } else {
                isDeviceConnectedReflect(dev)
            }
            val connected = activeMatch != null ||
                publicProfileConnected ||
                reflectConnected ||
                (singleAudioCandidate && anyGlobalAudioProfileConnected)

            val uuids = runCatching {
                dev.uuids?.map { it.uuid.toString().lowercase(Locale.ROOT) }.orEmpty()
            }.getOrDefault(emptyList())

            val supportsA2dp = (activeMatch?.supportsA2dp == true) ||
                uuids.any { it.startsWith(UUID_A2DP_SINK_PREFIX) } ||
                (connected && a2dpConnState == BluetoothProfile.STATE_CONNECTED)
            val supportsHfp = (activeMatch?.supportsHfpSco == true) ||
                uuids.any { it.startsWith(UUID_HFP_PREFIX) || it.startsWith(UUID_HSP_PREFIX) } ||
                (connected && hfpConnState == BluetoothProfile.STATE_CONNECTED)
            val supportsBle = (activeMatch?.supportsBleAudio == true) ||
                uuids.any { u -> UUID_LE_AUDIO_PREFIXES.any { u.startsWith(it) } } ||
                (connected && leConnState == BluetoothProfile.STATE_CONNECTED)

            val freshBattery = if (connected) readDeviceBatteryReflect(dev) else -1
            if (freshBattery in 0..100 && addr.isNotBlank()) {
                batteryCache[addr] = freshBattery
            }
            val battery = when {
                freshBattery in 0..100 -> freshBattery
                connected && addr.isNotBlank() -> batteryCache[addr] ?: -1
                else -> -1
            }

            result += BtHeadsetDevice(
                name = displayName,
                addressMasked = maskBluetoothAddress(addr),
                rawAddress = addr,
                connected = connected,
                batteryPercent = battery,
                supportsA2dp = supportsA2dp,
                supportsHfpSco = supportsHfp,
                supportsBleAudio = supportsBle,
                deviceKindLabel = classifyDeviceKindLabel(dev, displayName),
            )
        }

        // Include any active AudioManager BT devices not present in bondedDevices (e.g. LE Audio dual-mode)
        for ((key, entry) in activeAudioBtMap) {
            if (key in matchedActiveKeys) continue
            val battery = if (entry.rawAddress.isNotBlank()) batteryCache[entry.rawAddress] ?: -1 else -1
            result += BtHeadsetDevice(
                name = entry.name.ifBlank { "蓝牙耳机" },
                addressMasked = maskBluetoothAddress(entry.rawAddress),
                rawAddress = entry.rawAddress,
                connected = true,
                batteryPercent = battery,
                supportsA2dp = entry.supportsA2dp,
                supportsHfpSco = entry.supportsHfpSco,
                supportsBleAudio = entry.supportsBleAudio,
                deviceKindLabel = inferKindFromName(entry.name),
            )
        }

        return result
    }

    private fun buildFallbackDevicesFromAudio(
        activeAudioBtMap: Map<String, ActiveAudioBtEntry>,
    ): List<BtHeadsetDevice> = activeAudioBtMap.values.map { entry ->
        val battery = if (entry.rawAddress.isNotBlank()) batteryCache[entry.rawAddress] ?: -1 else -1
        BtHeadsetDevice(
            name = entry.name.ifBlank { "已连接蓝牙耳机" },
            addressMasked = maskBluetoothAddress(entry.rawAddress),
            rawAddress = entry.rawAddress,
            connected = true,
            batteryPercent = battery,
            supportsA2dp = entry.supportsA2dp,
            supportsHfpSco = entry.supportsHfpSco,
            supportsBleAudio = entry.supportsBleAudio,
            deviceKindLabel = inferKindFromName(entry.name),
        )
    }

    @SuppressLint("MissingPermission")
    private fun isLikelyAudioBluetoothDevice(device: BluetoothDevice, name: String): Boolean {
        val major = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
        if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) return true
        val uuids = runCatching {
            device.uuids?.map { it.uuid.toString().lowercase(Locale.ROOT) }.orEmpty()
        }.getOrDefault(emptyList())
        if (uuids.any { u ->
                u.startsWith(UUID_A2DP_SINK_PREFIX) ||
                    u.startsWith(UUID_HFP_PREFIX) ||
                    u.startsWith(UUID_HSP_PREFIX) ||
                    UUID_LE_AUDIO_PREFIXES.any { u.startsWith(it) }
            }
        ) {
            return true
        }
        val lower = name.lowercase(Locale.ROOT)
        return AUDIO_NAME_HINTS.any { lower.contains(it) }
    }

    @SuppressLint("MissingPermission")
    private fun classifyDeviceKindLabel(device: BluetoothDevice, name: String): String {
        val devClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull()
        return when (devClass) {
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET -> "蓝牙耳机"
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> "头戴 / 入耳耳机"
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> "车载蓝牙"
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> "免提耳机"
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
            BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
            -> "蓝牙音箱"
            else -> inferKindFromName(name)
        }
    }

    private fun inferKindFromName(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            CAR_NAME_HINTS.any { lower.contains(it) } -> "车载蓝牙"
            SPEAKER_NAME_HINTS.any { lower.contains(it) } -> "蓝牙音箱"
            EARBUD_NAME_HINTS.any { lower.contains(it) } -> "蓝牙耳机"
            else -> "蓝牙音频设备"
        }
    }

    private fun isHiddenApiRestriction(t: Throwable): Boolean =
        t is NoSuchMethodException ||
            t is IllegalAccessException ||
            t is SecurityException ||
            t is NoSuchMethodError

    private fun isDeviceConnectedReflect(device: BluetoothDevice): Boolean {
        if (hiddenIsConnectedUnavailable.get()) return false
        return try {
            val method = BluetoothDevice::class.java.getMethod("isConnected")
            (method.invoke(device) as? Boolean) == true
        } catch (t: Throwable) {
            if (isHiddenApiRestriction(t)) {
                hiddenIsConnectedUnavailable.set(true)
            }
            false
        }
    }

    private fun readDeviceBatteryReflect(device: BluetoothDevice): Int {
        if (hiddenBatteryUnavailable.get()) return -1
        return try {
            val method = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            val level = method.invoke(device) as? Int ?: -1
            if (level in 0..100) level else -1
        } catch (t: Throwable) {
            if (isHiddenApiRestriction(t)) {
                hiddenBatteryUnavailable.set(true)
            }
            -1
        }
    }

    private fun ensureHeadsetProxyBound(adapter: BluetoothAdapter?) {
        if (adapter == null || !isBluetoothConnectPermissionGranted()) return
        synchronized(monitorLock) {
            if (monitorRefCount <= 0 || headsetProxy != null || headsetProxyRequested) return
            val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
            if (!enabled) return
            headsetProxyRequested = true
            val ok = runCatching {
                adapter.getProfileProxy(appContext, headsetServiceListener, BluetoothProfile.HEADSET)
            }.getOrDefault(false)
            if (!ok) {
                headsetProxyRequested = false
            }
        }
    }

    // ==================== Live Hardware A2DP / LE Audio Codec Inspector ====================

    private fun extractBluetoothDeviceExtra(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            }.getOrNull()
        }

    @Suppress("DEPRECATION")
    private fun extractCodecStatusExtra(intent: Intent): Any? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusCls = runCatching { Class.forName("android.bluetooth.BluetoothCodecStatus") }.getOrNull()
            if (statusCls != null && android.os.Parcelable::class.java.isAssignableFrom(statusCls)) {
                @Suppress("UNCHECKED_CAST")
                val parcelableCls = statusCls as Class<android.os.Parcelable>
                val typed = runCatching {
                    intent.getParcelableExtra(EXTRA_A2DP_CODEC_STATUS, parcelableCls)
                }.getOrNull()
                if (typed != null) return@runCatching typed
            }
        }
        intent.extras?.get(EXTRA_A2DP_CODEC_STATUS)
    }.getOrNull()

    private fun ensureA2dpProxyBound(
        adapter: BluetoothAdapter?,
        allowWhenUnmonitored: Boolean = true,
    ) {
        if (adapter == null || !isBluetoothConnectPermissionGranted()) return
        synchronized(monitorLock) {
            if (a2dpProxy != null || a2dpProxyRequested) return
            if (monitorRefCount == 0) {
                if (!allowWhenUnmonitored) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastTempA2dpProbeAtMs < TEMP_A2DP_PROBE_COOLDOWN_MS) return
                lastTempA2dpProbeAtMs = now
            }
            val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
            if (!enabled) return
            a2dpProxyRequested = true
            val ok = runCatching {
                adapter.getProfileProxy(appContext, a2dpServiceListener, BluetoothProfile.A2DP)
            }.getOrDefault(false)
            if (!ok) {
                a2dpProxyRequested = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun inspectLiveCodecTelemetry(
        adapter: BluetoothAdapter?,
        permGranted: Boolean,
        activeDevice: BtHeadsetDevice?,
        outputs: List<AudioDeviceInfo>,
    ): Pair<BluetoothCodecProfile?, String> {
        if (activeDevice == null) {
            cachedBroadcastCodec = null
            return null to "未连接"
        }

        // 1. Live BluetoothA2dp proxy inspection (API 29-36 reflection-safe across OEMs)
        val proxy = a2dpProxy
        if (proxy != null && permGranted) {
            val targetBtDevice = resolveActiveA2dpDevice(proxy, adapter, activeDevice)
            val fromProxy = readA2dpCodecProfileReflect(proxy, targetBtDevice)
            if (fromProxy != null) {
                return fromProxy to fromProxy.toSummary()
            }
        }

        // 2. Live ACTION_CODEC_CONFIG_CHANGED broadcast cache matching active device
        val cached = cachedBroadcastCodec
        if (cached != null) {
            val addrMatches = cached.first == "ACTIVE" ||
                (activeDevice.rawAddress.isNotBlank() && cached.first.equals(activeDevice.rawAddress, ignoreCase = true))
            if (addrMatches) {
                return cached.second to cached.second.toSummary()
            }
        }

        // 3. Real LE Audio (LC3) active output inspection via public AudioDeviceInfo API
        val bleOut = outputs.firstOrNull {
            it.type == TYPE_BLE_HEADSET_COMPAT || it.type == TYPE_BLE_SPEAKER_COMPAT
        }
        if (bleOut != null || (activeDevice.supportsBleAudio && !activeDevice.supportsA2dp)) {
            val maxRateHz = runCatching { bleOut?.sampleRates?.maxOrNull() ?: 0 }.getOrDefault(0)
            val rateLabel = formatSampleRateHz(maxRateHz)
            val lc3Profile = BluetoothCodecProfile(
                codecName = "LC3 (LE Audio)",
                sampleRateKhz = rateLabel,
                bitDepthLabel = "",
                channelModeLabel = "立体声 Stereo",
                isHiResCodec = maxRateHz >= 88_200,
                codecTypeId = CODEC_TYPE_LC3,
            )
            return lc3Profile to lc3Profile.toSummary()
        }

        // 4. Public AudioDeviceInfo / AudioManager fallback when hidden A2DP reflection is restricted on API 36+
        val a2dpOut = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        if (a2dpOut != null) {
            val maxRateHz = runCatching { a2dpOut.sampleRates.maxOrNull() ?: 0 }.getOrDefault(0)
            val rateLabel = formatSampleRateHz(maxRateHz)
            val channels = runCatching { a2dpOut.channelCounts.maxOrNull() ?: 2 }.getOrDefault(2)
            val chLabel = if (channels <= 1) "单声道 Mono" else "立体声 Stereo"
            val encodings = runCatching { a2dpOut.encodings.toSet() }.getOrDefault(emptySet())
            val bitDepth = when {
                AudioFormat.ENCODING_PCM_FLOAT in encodings ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && AudioFormat.ENCODING_PCM_32BIT in encodings) -> "32-bit"
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && AudioFormat.ENCODING_PCM_24BIT_PACKED in encodings -> "24-bit"
                AudioFormat.ENCODING_PCM_16BIT in encodings -> "16-bit"
                else -> ""
            }
            val summary = listOf("A2DP 立体声", rateLabel, bitDepth).filter { it.isNotBlank() }.joinToString(" · ")
            return BluetoothCodecProfile(
                codecName = "A2DP",
                sampleRateKhz = rateLabel,
                bitDepthLabel = bitDepth,
                channelModeLabel = chLabel,
                isHiResCodec = maxRateHz >= 88_200,
                codecTypeId = -1,
            ) to summary
        }

        val scoOut = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (scoOut != null || activeDevice.supportsHfpSco) {
            val maxRateHz = runCatching { scoOut?.sampleRates?.maxOrNull() ?: 0 }.getOrDefault(0)
            val rateLabel = formatSampleRateHz(maxRateHz)
            return null to listOf("HFP/SCO 语音通道", rateLabel).filter { it.isNotBlank() }.joinToString(" · ")
        }

        // Never fabricate codec specs when system has no active route yet
        return null to "系统协商中"
    }

    @SuppressLint("MissingPermission")
    private fun resolveActiveA2dpDevice(
        proxy: BluetoothA2dp,
        adapter: BluetoothAdapter?,
        activeDevice: BtHeadsetDevice,
    ): BluetoothDevice? {
        // Prefer public BluetoothA2dp.connectedDevices first; only try hidden getActiveDevice() if exposed.
        if (!hiddenActiveDeviceUnavailable.get()) {
            val reflectedActive = try {
                val method = BluetoothA2dp::class.java.getMethod("getActiveDevice")
                method.invoke(proxy) as? BluetoothDevice
            } catch (t: Throwable) {
                if (isHiddenApiRestriction(t)) {
                    hiddenActiveDeviceUnavailable.set(true)
                }
                null
            }
            if (reflectedActive != null) return reflectedActive
        }

        val connected = runCatching { proxy.connectedDevices.orEmpty() }.getOrDefault(emptyList())
        if (connected.isNotEmpty()) {
            connected.firstOrNull { dev ->
                val addr = runCatching { dev.address }.getOrNull()
                activeDevice.rawAddress.isNotBlank() && addr.equals(activeDevice.rawAddress, ignoreCase = true)
            }?.let { return it }
            connected.firstOrNull { dev ->
                val name = runCatching { dev.name }.getOrNull()
                name != null && name.equals(activeDevice.name, ignoreCase = true)
            }?.let { return it }
            return connected.first()
        }

        val bonded = runCatching { adapter?.bondedDevices?.toList().orEmpty() }.getOrDefault(emptyList())
        return bonded.firstOrNull { dev ->
            val addr = runCatching { dev.address }.getOrNull()
            activeDevice.rawAddress.isNotBlank() && addr.equals(activeDevice.rawAddress, ignoreCase = true)
        }
    }

    private fun readA2dpCodecProfileReflect(
        proxy: BluetoothA2dp,
        device: BluetoothDevice?,
    ): BluetoothCodecProfile? {
        if (hiddenCodecStatusUnavailable.get()) return null
        return try {
            val method = BluetoothA2dp::class.java.getMethod("getCodecStatus", BluetoothDevice::class.java)
            val statusObj = runCatching { method.invoke(proxy, device as Any?) }.getOrNull()
                ?: if (device != null) runCatching { method.invoke(proxy, null as Any?) }.getOrNull() else null
            parseCodecStatusReflect(statusObj)
        } catch (t: Throwable) {
            if (isHiddenApiRestriction(t)) {
                hiddenCodecStatusUnavailable.set(true)
            }
            null
        }
    }

    private fun parseCodecStatusReflect(statusObj: Any?): BluetoothCodecProfile? {
        if (statusObj == null) return null
        return runCatching {
            val configObj = statusObj.javaClass.getMethod("getCodecConfig").invoke(statusObj) ?: return@runCatching null
            val configCls = configObj.javaClass

            val codecType = runCatching {
                (configCls.getMethod("getCodecType").invoke(configObj) as? Int) ?: -1
            }.getOrDefault(-1)

            // API 34+ BluetoothCodecConfig.getExtendedCodecType() -> BluetoothCodecType.getCodecName()
            val extendedName = runCatching {
                val extType = configCls.getMethod("getExtendedCodecType").invoke(configObj)
                extType?.javaClass?.getMethod("getCodecName")?.invoke(extType) as? String
            }.getOrNull()

            // API 29-36 BluetoothCodecConfig.getCodecName()
            val directName = runCatching {
                configCls.getMethod("getCodecName").invoke(configObj) as? String
            }.getOrNull()

            val sampleRateBits = runCatching {
                (configCls.getMethod("getSampleRate").invoke(configObj) as? Int) ?: 0
            }.getOrDefault(0)

            val bitsPerSampleBits = runCatching {
                (configCls.getMethod("getBitsPerSample").invoke(configObj) as? Int) ?: 0
            }.getOrDefault(0)

            val channelModeBits = runCatching {
                (configCls.getMethod("getChannelMode").invoke(configObj) as? Int) ?: 0
            }.getOrDefault(0)

            resolveBluetoothCodecProfile(
                codecType = codecType,
                rawCodecName = extendedName?.takeIf { it.isNotBlank() } ?: directName,
                sampleRateBits = sampleRateBits,
                bitsPerSampleBits = bitsPerSampleBits,
                channelModeBits = channelModeBits,
            )
        }.getOrNull()
    }

    /** Starts real-time Bluetooth + AudioManager hot-plug monitoring and probes hardware AudioFX. */
    fun startMonitoring() {
        synchronized(monitorLock) {
            monitorRefCount++
            if (monitorRefCount == 1) {
                val cb = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                        refresh()
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                        refresh()
                    }
                }
                runCatching {
                    audioManager?.registerAudioDeviceCallback(cb, mainHandler)
                    audioDeviceCallback = cb
                }

                val filter = IntentFilter().apply {
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                    addAction(ACTION_BATTERY_LEVEL_CHANGED)
                    addAction(ACTION_A2DP_CODEC_CONFIG_CHANGED)
                    addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                    addAction(ACTION_VOLUME_CHANGED)
                }
                btReceiverRegistered = runCatching {
                    ContextCompat.registerReceiver(
                        appContext,
                        btReceiver,
                        filter,
                        ContextCompat.RECEIVER_EXPORTED,
                    )
                    true
                }.getOrDefault(false)
            }
        }
        val adapter = runCatching { btManager?.adapter }.getOrNull()
        ensureA2dpProxyBound(adapter)
        ensureHeadsetProxyBound(adapter)
        refresh()
        scope.launch {
            ensureAudioFxAttachedAndSynced()
        }
    }

    /** Stops hot-plug listeners, closes Bluetooth profile proxies, and releases native session-0 AudioFX handles when idle. */
    fun stopMonitoring() {
        var a2dpToClose: BluetoothA2dp? = null
        var headsetToClose: BluetoothHeadset? = null
        var shouldReleaseFx = false
        synchronized(monitorLock) {
            if (monitorRefCount <= 0) return
            monitorRefCount--
            if (monitorRefCount == 0) {
                audioDeviceCallback?.let { cb ->
                    runCatching { audioManager?.unregisterAudioDeviceCallback(cb) }
                    audioDeviceCallback = null
                }
                if (btReceiverRegistered) {
                    runCatching { appContext.unregisterReceiver(btReceiver) }
                    btReceiverRegistered = false
                }
                a2dpToClose = a2dpProxy
                a2dpProxy = null
                a2dpProxyRequested = false
                headsetToClose = headsetProxy
                headsetProxy = null
                headsetProxyRequested = false
                shouldReleaseFx = true
            }
        }
        a2dpToClose?.let { proxy ->
            runCatching { btManager?.adapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
        }
        headsetToClose?.let { proxy ->
            runCatching { btManager?.adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
        }
        if (shouldReleaseFx) {
            scope.launch {
                synchronized(audioFxLock) {
                    // Only release idle session-0 handles if monitoring is still stopped AND user has no active non-flat DSP boost
                    val stillUnmonitored = synchronized(monitorLock) { monitorRefCount == 0 }
                    val st = _state.value
                    val hasActiveBoost = st.eqBandLevelsDb.any { it != 0 } || st.bassBoostStrength > 0
                    if (stillUnmonitored && !hasActiveBoost) {
                        releaseAudioFxLocked()
                    }
                }
            }
        }
    }

    /** Explicitly releases session-0 Equalizer & BassBoost native AudioEffect handles off the Main thread. */
    fun releaseAudioFx() {
        val doRelease = {
            synchronized(audioFxLock) {
                releaseAudioFxLocked()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch { doRelease() }
        } else {
            doRelease()
        }
    }

    // ==================== Hardware AudioFX Equalizer & BassBoost ====================

    private fun releaseAudioFxLocked() {
        equalizer?.let { eq ->
            runCatching { eq.enabled = false }
            runCatching { eq.release() }
        }
        equalizer = null
        bassBoost?.let { bb ->
            runCatching { bb.enabled = false }
            runCatching { bb.release() }
        }
        bassBoost = null
        audioFxProbed = false
    }

    private fun ensureAudioFxAttachedAndSynced() {
        val current = _state.value
        val needsFx = current.eqBandLevelsDb.any { it != 0 } || current.bassBoostStrength > 0
        val fx = synchronized(audioFxLock) {
            if (!needsFx) {
                releaseAudioFxLocked()
                return@synchronized AudioFxApplyResult(eqApplied = false, bassApplied = false)
            }
            if (equalizer == null && bassBoost == null) {
                audioFxProbed = false
            }
            ensureAudioFxLocked()
            applyAudioFxLocked(current.eqBandLevelsDb, current.bassBoostStrength)
        }
        _state.update { it.copy(eqAvailable = fx.eqApplied || !needsFx) }
    }

    private fun ensureAudioFxLocked(): Boolean {
        if (equalizer != null || bassBoost != null) return true
        if (audioFxProbed) return false
        audioFxProbed = true
        val eq = runCatching { Equalizer(0, 0) }.onFailure {
            Log.d(TAG, "Hardware Equalizer session 0 unavailable: ${it.message}")
        }.getOrNull()
        if (eq != null) {
            val validBands = runCatching { eq.numberOfBands.toInt() > 0 }.getOrDefault(false)
            if (validBands) {
                equalizer = eq
            } else {
                runCatching { eq.release() }
            }
        }
        val bb = runCatching { BassBoost(0, 0) }.onFailure {
            Log.d(TAG, "Hardware BassBoost session 0 unavailable: ${it.message}")
        }.getOrNull()
        bassBoost = bb
        return equalizer != null || bassBoost != null
    }

    private fun applyAudioFxLocked(bandsDb: List<Int>, bassStrength: Int): AudioFxApplyResult {
        val hasNonZeroEq = bandsDb.any { it != 0 }
        val clampedBass = bassStrength.coerceIn(0, 1000)
        // Release idle session-0 native handles cleanly whenever user resets both EQ and BassBoost to 0!
        if (!hasNonZeroEq && clampedBass == 0) {
            releaseAudioFxLocked()
            return AudioFxApplyResult(eqApplied = true, bassApplied = true)
        }

        var eqApplied = false
        val eq = equalizer
        if (eq != null) {
            eqApplied = runCatching {
                val numBands = eq.numberOfBands.toInt().coerceAtLeast(0)
                if (numBands <= 0) {
                    runCatching { eq.release() }
                    equalizer = null
                    return@runCatching false
                }
                val range = eq.bandLevelRange
                val minMb = range.getOrElse(0) { -1500 }.toInt()
                val maxMb = range.getOrElse(1) { 1500 }.toInt()
                for (b in 0 until numBands) {
                    val uiIdx = if (numBands == 5) {
                        b
                    } else if (numBands <= 1) {
                        2
                    } else {
                        ((b * 4f) / (numBands - 1)).roundToInt().coerceIn(0, 4)
                    }
                    val db = bandsDb.getOrElse(uiIdx) { 0 }.coerceIn(-6, 6)
                    val targetMb = (db * 100).coerceIn(minMb, maxMb).toShort()
                    eq.setBandLevel(b.toShort(), targetMb)
                }
                eq.enabled = hasNonZeroEq
                true
            }.getOrElse { err ->
                Log.w(TAG, "Equalizer apply failed: ${err.message}")
                runCatching { eq.release() }
                equalizer = null
                false
            }
        }

        var bassApplied = false
        val bb = bassBoost
        if (bb != null) {
            bassApplied = runCatching {
                if (clampedBass > 0 && !bb.strengthSupported) {
                    return@runCatching false
                }
                if (bb.strengthSupported) {
                    bb.setStrength(clampedBass.toShort())
                }
                bb.enabled = clampedBass > 0
                true
            }.getOrElse { err ->
                Log.w(TAG, "BassBoost apply failed: ${err.message}")
                runCatching { bb.release() }
                bassBoost = null
                false
            }
        }
        return AudioFxApplyResult(eqApplied = eqApplied, bassApplied = bassApplied)
    }

    private fun dispatchAudioFxUpdate(
        seq: Long,
        bands: List<Int>,
        bass: Int,
        onApplied: (AudioFxApplyResult) -> Unit,
    ) {
        val work = {
            if (audioFxSeq.get() == seq) {
                val fx = synchronized(audioFxLock) {
                    if (audioFxSeq.get() != seq) return@synchronized null
                    val needsFx = bands.any { it != 0 } || bass > 0
                    if (needsFx && equalizer == null && bassBoost == null) {
                        audioFxProbed = false
                    }
                    if (needsFx) ensureAudioFxLocked()
                    applyAudioFxLocked(bands, bass)
                }
                if (fx != null && audioFxSeq.get() == seq) {
                    onApplied(fx)
                }
            }
        }
        // Never construct/bind session-0 Equalizer/BassBoost synchronously on the Main thread!
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch { work() }
        } else {
            work()
        }
    }

    fun applyEqPreset(preset: BtEqPreset) {
        val bands = preset.bandGainsDb.take(5).let { list ->
            if (list.size == 5) list else List(5) { idx -> list.getOrElse(idx) { 0 } }
        }
        val bass = preset.bassBoostStrength.coerceIn(0, 1000)
        persistEqPrefs(preset, bands, bass)
        val seq = audioFxSeq.incrementAndGet()
        _state.update {
            it.copy(
                eqPreset = preset,
                eqBandLevelsDb = bands,
                bassBoostStrength = bass,
            )
        }
        dispatchAudioFxUpdate(seq, bands, bass) { fx ->
            val statusMsg = when {
                fx.eqApplied && (bass == 0 || fx.bassApplied) ->
                    "✓ 已向系统全局 AudioFX 写入音效「${preset.labelZh}」"
                fx.eqApplied ->
                    "✓ 已写入五段均衡器「${preset.labelZh}」（当前系统不支持全局重低音增强）"
                fx.bassApplied && bass > 0 ->
                    "已应用重低音增强，但系统全局五段均衡器不可用，仅保存偏好「${preset.labelZh}」"
                else ->
                    "硬件均衡器写入失败（当前系统限制全局 AudioFX），仅已保存偏好「${preset.labelZh}」"
            }
            _state.update {
                it.copy(
                    eqAvailable = fx.eqApplied,
                    statusMessage = statusMsg,
                )
            }
        }
    }

    fun setEqBandDb(bandIndex: Int, db: Int) {
        if (bandIndex !in 0..4) return
        val clampedDb = db.coerceIn(-6, 6)
        val current = _state.value
        val nextBands = current.eqBandLevelsDb.toMutableList().apply {
            while (size < 5) add(0)
            this[bandIndex] = clampedDb
        }
        val matchedPreset = BtEqPreset.entries.firstOrNull {
            it.bandGainsDb == nextBands && it.bassBoostStrength == current.bassBoostStrength
        } ?: current.eqPreset
        persistEqPrefs(matchedPreset, nextBands, current.bassBoostStrength)
        val seq = audioFxSeq.incrementAndGet()
        _state.update {
            it.copy(
                eqPreset = matchedPreset,
                eqBandLevelsDb = nextBands,
            )
        }
        dispatchAudioFxUpdate(seq, nextBands, current.bassBoostStrength) { fx ->
            _state.update {
                it.copy(
                    eqAvailable = fx.eqApplied,
                    statusMessage = if (fx.eqApplied) {
                        "✓ 已更新五段均衡器（${if (clampedDb >= 0) "+$clampedDb" else "$clampedDb"} dB）"
                    } else {
                        "系统限制全局硬件均衡器，滑块仅保存偏好（未写入蓝牙硬件 DSP）"
                    },
                )
            }
        }
    }

    fun setBassBoost(strength: Int) {
        val clamped = strength.coerceIn(0, 1000)
        val current = _state.value
        val matchedPreset = BtEqPreset.entries.firstOrNull {
            it.bandGainsDb == current.eqBandLevelsDb && it.bassBoostStrength == clamped
        } ?: current.eqPreset
        persistEqPrefs(matchedPreset, current.eqBandLevelsDb, clamped)
        val seq = audioFxSeq.incrementAndGet()
        _state.update {
            it.copy(
                eqPreset = matchedPreset,
                bassBoostStrength = clamped,
            )
        }
        dispatchAudioFxUpdate(seq, current.eqBandLevelsDb, clamped) { fx ->
            _state.update {
                it.copy(
                    eqAvailable = fx.eqApplied,
                    statusMessage = if (fx.bassApplied) {
                        "✓ 已更新重低音增强（${(clamped / 10f).roundToInt()}%）"
                    } else {
                        "当前系统不支持全局硬件重低音增强，仅已保存偏好"
                    },
                )
            }
        }
    }

    private fun persistEqPrefs(preset: BtEqPreset, bandsDb: List<Int>, bassStrength: Int) {
        prefs.edit()
            .putString(K_EQ_PRESET, preset.id)
            .putString(K_EQ_BANDS, bandsDb.joinToString(","))
            .putInt(K_BASS_STRENGTH, bassStrength)
            .apply()
    }

    /**
     * Calibrates left/right earbud stereo balance (`-1f` full left .. `0f` center .. `+1f` full right),
     * persisted in SharedPreferences and applied directly to stereo acoustic tests & calibration pulses.
     * Note: Android does not expose a public API for third-party apps to alter global system-wide
     * Bluetooth A2DP L/R balance (system-wide balance lives in Android Accessibility › Audio Adjustment).
     */
    fun setStereoBalance(balance: Float) {
        val clamped = balance.coerceIn(-1f, 1f)
        val snapped = if (abs(clamped) < 0.03f) 0f else (clamped * 100f).roundToInt() / 100f
        prefs.edit().putFloat(K_STEREO_BALANCE, snapped).apply()
        val msg = "应用内声道校准：${formatStereoBalanceDb(snapped)}（仅作用于本页试听与校准音；系统全局平衡请至手机「无障碍 › 音频调节」）"
        _state.update {
            it.copy(
                stereoBalance = snapped,
                statusMessage = msg,
            )
        }
    }

    fun setMediaVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val applied = setStreamVolumePercent(AudioManager.STREAM_MUSIC, clamped)
        _state.update { it.copy(mediaVolumePercent = applied) }
    }

    fun setVoiceVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val applied = setStreamVolumePercent(AudioManager.STREAM_VOICE_CALL, clamped)
        _state.update { it.copy(voiceVolumePercent = applied) }
    }

    private fun readStreamVolumePercent(streamType: Int, fallback: Int): Int {
        val mgr = audioManager ?: return fallback
        return runCatching {
            val max = mgr.getStreamMaxVolume(streamType)
            if (max <= 0) fallback else ((mgr.getStreamVolume(streamType) * 100f) / max).roundToInt().coerceIn(0, 100)
        }.getOrDefault(fallback)
    }

    private fun setStreamVolumePercent(streamType: Int, percent: Int): Int {
        val mgr = audioManager ?: return percent
        return runCatching {
            val max = mgr.getStreamMaxVolume(streamType)
            if (max <= 0) return@runCatching percent
            val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { mgr.getStreamMinVolume(streamType) }.getOrDefault(0)
            } else {
                0
            }
            val target = (min + ((max - min) * (percent / 100f))).roundToInt().coerceIn(min, max)
            mgr.setStreamVolume(streamType, target, 0)
            ((mgr.getStreamVolume(streamType) * 100f) / max).roundToInt().coerceIn(0, 100)
        }.getOrDefault(percent)
    }

    // ==================== Stereo L/R Earbud Channel Test & Find-My-Earbuds ====================

    /**
     * Plays a warm 450ms stereo 44.1kHz PCM16 dual-tone harmonic chime (C5 523Hz -> E5 659Hz
     * with smooth Hanning fade-in/out) isolated to `"left"`, `"right"`, or `"both"` channels.
     */
    fun playChannelTest(channel: String) {
        val normalized = when (channel.trim().lowercase(Locale.ROOT)) {
            "left", "l", "左", "左耳" -> "left"
            "right", "r", "右", "右耳" -> "right"
            else -> "both"
        }
        stopAcousticTest()
        val gen = acousticGeneration.incrementAndGet()
        val label = when (normalized) {
            "left" -> "左耳 (L)"
            "right" -> "右耳 (R)"
            else -> "双耳立体声"
        }
        _state.update {
            it.copy(
                finderTonePlaying = false,
                syncPulseRunning = false,
                statusMessage = "🔊 正在播放${label}测试音…",
            )
        }
        val balanceSnapshot = _state.value.stereoBalance
        acousticJob = scope.launch {
            var track: AudioTrack? = null
            try {
                val pcm = synthesizeChannelChimePcm16(normalized, balanceSnapshot)
                track = buildStereoMediaTrack(pcm.size * 2)
                if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                    if (acousticGeneration.get() == gen) {
                        _state.update { it.copy(statusMessage = "音频通道暂时不可用，请确认耳机已连接") }
                    }
                    return@launch
                }
                synchronized(acousticLock) { activeAudioTrack = track }
                track.play()
                var offset = 0
                val chunk = 2048
                while (isActive && acousticGeneration.get() == gen && offset < pcm.size) {
                    val count = (pcm.size - offset).coerceAtMost(chunk)
                    val written = track.write(pcm, offset, count)
                    if (written <= 0) break
                    offset += written
                }
                // Brief tail drain so the final chord finishes smoothly before release
                if (isActive && acousticGeneration.get() == gen) {
                    delay(140L)
                    _state.update { it.copy(statusMessage = "✓ ${label}测试音播放完成") }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Channel test error: ${t.message}")
                if (acousticGeneration.get() == gen) {
                    _state.update { it.copy(statusMessage = "声道测试失败：${t.message ?: "音频设备忙"}") }
                }
            } finally {
                releaseTrackSafely(track)
            }
        }
    }

    /**
     * Toggles a clear, unmistakable pulsing high-clarity 2.4kHz + 3.2kHz finder chirp
     * (auto-stops after 12 seconds or when tapped again) to help locate a misplaced earbud.
     */
    fun toggleFindEarbudsTone() {
        if (_state.value.finderTonePlaying) {
            stopAcousticTest()
            _state.update { it.copy(statusMessage = "已停止查找耳机响铃") }
            return
        }
        startFindEarbudsTone()
    }

    private fun startFindEarbudsTone() {
        stopAcousticTest()
        val gen = acousticGeneration.incrementAndGet()
        _state.update {
            it.copy(
                finderTonePlaying = true,
                syncPulseRunning = false,
                statusMessage = "📡 正在播放高清晰查找耳机音（12秒后自动停止，请先取下佩戴中的耳机）",
            )
        }
        val balanceSnapshot = _state.value.stereoBalance
        acousticJob = scope.launch {
            var track: AudioTrack? = null
            try {
                val cyclePcm = synthesizeFinderCyclePcm16(balanceSnapshot)
                track = buildStereoMediaTrack(cyclePcm.size * 2)
                if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                    if (acousticGeneration.get() == gen) {
                        _state.update {
                            it.copy(
                                finderTonePlaying = false,
                                statusMessage = "无法启动查找音，请检查蓝牙耳机音频连接",
                            )
                        }
                    }
                    return@launch
                }
                synchronized(acousticLock) { activeAudioTrack = track }
                track.play()

                val deadlineMs = SystemClock.elapsedRealtime() + FINDER_DURATION_MS
                val chunk = 2048
                while (isActive && acousticGeneration.get() == gen && SystemClock.elapsedRealtime() < deadlineMs) {
                    var offset = 0
                    while (
                        isActive &&
                        acousticGeneration.get() == gen &&
                        SystemClock.elapsedRealtime() < deadlineMs &&
                        offset < cyclePcm.size
                    ) {
                        val count = (cyclePcm.size - offset).coerceAtMost(chunk)
                        val written = track.write(cyclePcm, offset, count)
                        if (written <= 0) break
                        offset += written
                    }
                }
                if (isActive && acousticGeneration.get() == gen) {
                    _state.update {
                        it.copy(
                            finderTonePlaying = false,
                            statusMessage = "查找耳机提示音已自动结束",
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Finder tone error: ${t.message}")
                if (acousticGeneration.get() == gen) {
                    _state.update {
                        it.copy(
                            finderTonePlaying = false,
                            statusMessage = "查找音播放中断：${t.message ?: "音频设备忙"}",
                        )
                    }
                }
            } finally {
                releaseTrackSafely(track)
                if (acousticGeneration.get() == gen) {
                    _state.update { it.copy(finderTonePlaying = false) }
                }
            }
        }
    }

    /**
     * Plays a crisp rhythmic 1 Hz metronome click (12 beats) with synchronized visual beat emission
     * ([BtHeadsetState.syncPulseBeatCount]) clocked to the native Android [AudioTrack.getPlaybackHeadPosition]
     * so users can visually gauge Bluetooth A2DP vs low-latency game-mode audio delay.
     */
    fun playSyncCalibrationPulse() {
        stopAcousticTest()
        val gen = acousticGeneration.incrementAndGet()
        val balanceSnapshot = _state.value.stereoBalance
        _state.update {
            it.copy(
                finderTonePlaying = false,
                syncPulseRunning = true,
                syncPulseBeatCount = 0,
                statusMessage = "🎯 1 Hz 音画同步校准脉冲运行中：观察闪环与耳机节拍声的同步差",
            )
        }
        acousticJob = scope.launch {
            var track: AudioTrack? = null
            var visualTicker: Job? = null
            try {
                val beatPcm = synthesizeSyncClickBeatPcm16(balanceSnapshot)
                track = buildLowLatencyStereoMediaTrack()
                if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                    if (acousticGeneration.get() == gen) {
                        _state.update {
                            it.copy(
                                syncPulseRunning = false,
                                statusMessage = "无法启动音画校准脉冲，请检查蓝牙耳机连接",
                            )
                        }
                    }
                    return@launch
                }
                synchronized(acousticLock) { activeAudioTrack = track }
                track.play()

                val activeTrack = track
                visualTicker = launch {
                    var lastEmittedBeat = -1
                    val startElapsed = SystemClock.elapsedRealtime()
                    while (isActive && acousticGeneration.get() == gen && lastEmittedBeat < SYNC_PULSE_BEATS - 1) {
                        val headFrames = runCatching {
                            activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        }.getOrDefault(0L)
                        val beatIdx = if (headFrames > 0L) {
                            (headFrames / AUDIO_TRACK_SAMPLE_RATE.toLong()).toInt()
                        } else {
                            val elapsed = SystemClock.elapsedRealtime() - startElapsed
                            if (elapsed >= 60L) (elapsed / 1_000L).toInt() else -1
                        }
                        if (beatIdx in 0 until SYNC_PULSE_BEATS && beatIdx > lastEmittedBeat) {
                            lastEmittedBeat = beatIdx
                            _state.update { it.copy(syncPulseBeatCount = beatIdx + 1) }
                        }
                        delay(12L)
                    }
                }

                // Stream 12 rhythmic 1.0s beats in compact 20ms chunks (882 stereo frames = 1764 shorts)
                val chunk = 1764
                for (beat in 0 until SYNC_PULSE_BEATS) {
                    if (!isActive || acousticGeneration.get() != gen) break
                    var offset = 0
                    while (isActive && acousticGeneration.get() == gen && offset < beatPcm.size) {
                        val count = (beatPcm.size - offset).coerceAtMost(chunk)
                        val written = activeTrack.write(beatPcm, offset, count)
                        if (written <= 0) break
                        offset += written
                    }
                }

                if (isActive && acousticGeneration.get() == gen) {
                    delay(120L)
                    _state.update {
                        it.copy(
                            syncPulseRunning = false,
                            statusMessage = "✓ 1 Hz 音画同步校准脉冲已完成",
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Sync calibration pulse error: ${t.message}")
                if (acousticGeneration.get() == gen) {
                    _state.update {
                        it.copy(
                            syncPulseRunning = false,
                            statusMessage = "校准脉冲播放中断：${t.message ?: "音频设备忙"}",
                        )
                    }
                }
            } finally {
                visualTicker?.cancel()
                releaseTrackSafely(track)
                if (acousticGeneration.get() == gen) {
                    _state.update { it.copy(syncPulseRunning = false) }
                }
            }
        }
    }

    /** Convenience toggle for starting/stopping the 1 Hz audio sync calibration pulse. */
    fun toggleSyncCalibrationPulse() {
        if (_state.value.syncPulseRunning) {
            stopAcousticTest()
            _state.update { it.copy(statusMessage = "已停止音画同步校准脉冲") }
        } else {
            playSyncCalibrationPulse()
        }
    }

    /** Safely stops & releases any active stereo test, sync pulse, or Find-My-Earbuds `AudioTrack`. */
    fun stopAcousticTest() {
        acousticGeneration.incrementAndGet()
        acousticJob?.cancel()
        acousticJob = null
        val track = synchronized(acousticLock) {
            val t = activeAudioTrack
            activeAudioTrack = null
            t
        }
        releaseTrackSafely(track)
        if (_state.value.finderTonePlaying || _state.value.syncPulseRunning) {
            _state.update { it.copy(finderTonePlaying = false, syncPulseRunning = false) }
        }
    }

    private fun buildLowLatencyStereoMediaTrack(): AudioTrack? = runCatching {
        val minBuf = AudioTrack.getMinBufferSize(
            AUDIO_TRACK_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_TRACK_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .build()
    }.getOrNull()

    private fun buildStereoMediaTrack(desiredBufferBytes: Int): AudioTrack? = runCatching {
        val minBuf = AudioTrack.getMinBufferSize(
            AUDIO_TRACK_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(8192)
        val bufBytes = desiredBufferBytes.coerceAtLeast(minBuf * 2)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_TRACK_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufBytes)
            .build()
    }.getOrNull()

    private fun releaseTrackSafely(track: AudioTrack?) {
        if (track == null) return
        synchronized(acousticLock) {
            if (activeAudioTrack === track) activeAudioTrack = null
        }
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
                track.stop()
            }
        }
        runCatching { track.release() }
    }

    private fun synthesizeChannelChimePcm16(channel: String, stereoBalance: Float): ShortArray {
        val sr = AUDIO_TRACK_SAMPLE_RATE
        val totalFrames = (sr * 450) / 1000 // 450 ms
        val splitFrame = (sr * 210) / 1000 // C5 -> E5 transition at 210 ms
        val fadeFrames = (sr * 24) / 1000 // 24 ms smooth Hanning fade
        val pcm = ShortArray(totalFrames * 2)
        val (balLeft, balRight) = computeStereoChannelGains(stereoBalance)
        val leftGain = when (channel) {
            "right" -> 0.0
            "left" -> 1.0
            else -> balLeft
        }
        val rightGain = when (channel) {
            "left" -> 0.0
            "right" -> 1.0
            else -> balRight
        }

        for (i in 0 until totalFrames) {
            val isFirstNote = i < splitFrame
            val localIdx = if (isFirstNote) i else (i - splitFrame)
            val noteLen = if (isFirstNote) splitFrame else (totalFrames - splitFrame)
            val baseFreq = if (isFirstNote) 523.25 else 659.25 // C5 -> E5 warm chime
            val t = localIdx.toDouble() / sr.toDouble()

            val env = hanningEnvelope(localIdx, noteLen, fadeFrames)
            val wave = (
                sin(2.0 * PI * baseFreq * t) * 0.72 +
                    sin(2.0 * PI * (baseFreq * 2.0) * t) * 0.20 +
                    sin(2.0 * PI * (baseFreq * 3.0) * t) * 0.08
                ) * env * 0.50

            val sampleL = (wave * leftGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
            val sampleR = (wave * rightGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2] = sampleL
            pcm[i * 2 + 1] = sampleR
        }
        return pcm
    }

    private fun synthesizeFinderCyclePcm16(stereoBalance: Float): ShortArray {
        val sr = AUDIO_TRACK_SAMPLE_RATE
        val cycleFrames = (sr * 750) / 1000 // 750ms pulsing chirp cycle
        val p1Start = 0
        val p1End = (sr * 140) / 1000
        val p2Start = (sr * 210) / 1000
        val p2End = (sr * 370) / 1000
        val fadeFrames = (sr * 12) / 1000
        val pcm = ShortArray(cycleFrames * 2)
        val (leftGain, rightGain) = computeStereoChannelGains(stereoBalance)

        for (i in 0 until cycleFrames) {
            val sampleVal = when {
                i in p1Start until p1End -> {
                    val local = i - p1Start
                    val len = p1End - p1Start
                    val t = local.toDouble() / sr.toDouble()
                    val env = hanningEnvelope(local, len, fadeFrames)
                    (sin(2.0 * PI * 2400.0 * t) * 0.75 + sin(2.0 * PI * 3200.0 * t) * 0.25) * env * 0.72
                }
                i in p2Start until p2End -> {
                    val local = i - p2Start
                    val len = p2End - p2Start
                    val t = local.toDouble() / sr.toDouble()
                    val env = hanningEnvelope(local, len, fadeFrames)
                    (sin(2.0 * PI * 3200.0 * t) * 0.75 + sin(2.0 * PI * 2400.0 * t) * 0.25) * env * 0.72
                }
                else -> 0.0
            }
            pcm[i * 2] = (sampleVal * leftGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (sampleVal * rightGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return pcm
    }

    /** Synthesizes one 1000 ms (1 Hz) stereo PCM16 metronome click beat with a crisp 28 ms transient. */
    private fun synthesizeSyncClickBeatPcm16(stereoBalance: Float): ShortArray {
        val sr = AUDIO_TRACK_SAMPLE_RATE
        val beatFrames = sr // exact 1.000 s per beat = 1.0 Hz
        val clickFrames = (sr * 28) / 1000 // crisp 28 ms percussive metronome click
        val attackFrames = (sr * 2) / 1000 // 2 ms anti-pop ramp-in
        val pcm = ShortArray(beatFrames * 2)
        val (leftGain, rightGain) = computeStereoChannelGains(stereoBalance)

        for (i in 0 until clickFrames) {
            val t = i.toDouble() / sr.toDouble()
            val attack = if (i < attackFrames) i.toDouble() / attackFrames.toDouble() else 1.0
            val decay = exp(-t * 145.0)
            val wave = (
                sin(2.0 * PI * 1800.0 * t) * 0.68 +
                    sin(2.0 * PI * 3600.0 * t) * 0.32
                ) * attack * decay * 0.85
            pcm[i * 2] = (wave * leftGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (wave * rightGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return pcm
    }

    private fun hanningEnvelope(index: Int, length: Int, fadeFrames: Int): Double {
        if (length <= 0) return 0.0
        val safeFade = fadeFrames.coerceAtMost(length / 2).coerceAtLeast(1)
        return when {
            index < safeFade -> 0.5 * (1.0 - cos(PI * index.toDouble() / safeFade.toDouble()))
            index >= length - safeFade -> {
                val rem = (length - 1 - index).coerceAtLeast(0)
                0.5 * (1.0 - cos(PI * rem.toDouble() / safeFade.toDouble()))
            }
            else -> 1.0
        }
    }

    // ==================== 4-Second Real Bluetooth Microphone Pickup Test ====================

    /**
     * Runs a real 4-second 16kHz PCM16 microphone pickup test prioritizing connected
     * Bluetooth (`TYPE_BLE_HEADSET` / `TYPE_BLUETOOTH_SCO`) or wired headset microphones,
     * streaming live RMS (`0f..1f`) every 50ms and cleaning up audio routes 100% in `finally`.
     */
    @SuppressLint("MissingPermission")
    fun startMicPickupTest() {
        if (!isRecordAudioPermissionGranted()) {
            _state.update {
                it.copy(
                    micTestRunning = false,
                    micTestLevel = 0f,
                    statusMessage = "请先授予麦克风权限",
                )
            }
            return
        }
        stopMicPickupTest()
        val gen = micTestGeneration.incrementAndGet()

        val preferredInput = findPreferredMicInput()
        val sourceLabel = describeMicInput(preferredInput)
        _state.update {
            it.copy(
                micTestRunning = true,
                micTestLevel = 0f,
                micTestSourceLabel = sourceLabel,
                statusMessage = "🎙️ 正在测试拾音（$sourceLabel），请自然说一声「Hi, 阿比比」…",
            )
        }

        val job = scope.launch {
            var recorder: AudioRecord? = null
            var commDeviceChanged = false
            var previousCommDevice: AudioDeviceInfo? = null
            var legacyScoStarted = false
            var previousScoOn = false
            var modeChanged = false
            var previousMode = AudioManager.MODE_NORMAL
            var wasInCommunication = false
            var peakLevel = 0f

            try {
                val mgr = audioManager
                val wantsBtMic = preferredInput != null && isBluetoothMicType(preferredInput.type)
                if (mgr != null && wantsBtMic) {
                    previousMode = runCatching { mgr.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                    wasInCommunication = (previousMode == AudioManager.MODE_IN_COMMUNICATION)
                    if (previousMode != AudioManager.MODE_IN_CALL) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            previousCommDevice = runCatching { mgr.communicationDevice }.getOrNull()
                            val commDevices = runCatching { mgr.availableCommunicationDevices }.getOrDefault(emptyList())
                            val commTarget = commDevices.firstOrNull { it.type == TYPE_BLE_HEADSET_COMPAT }
                                ?: commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                            if (commTarget != null) {
                                if (!wasInCommunication) {
                                    runCatching {
                                        mgr.mode = AudioManager.MODE_IN_COMMUNICATION
                                        modeChanged = true
                                    }
                                }
                                if (previousCommDevice?.id != commTarget.id) {
                                    commDeviceChanged = runCatching { mgr.setCommunicationDevice(commTarget) }.getOrDefault(false)
                                }
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            runCatching {
                                previousScoOn = mgr.isBluetoothScoOn
                                if (!wasInCommunication) {
                                    mgr.mode = AudioManager.MODE_IN_COMMUNICATION
                                    modeChanged = true
                                }
                                if (!previousScoOn) {
                                    mgr.startBluetoothSco()
                                    mgr.isBluetoothScoOn = true
                                    legacyScoStarted = true
                                }
                            }
                        }
                        if (commDeviceChanged || legacyScoStarted) {
                            delay(160L)
                        }
                    }
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    MIC_TEST_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(MIC_TEST_CHUNK_SAMPLES * 2 * 4)

                val preferredSource = if (wantsBtMic) {
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                } else {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                }

                recorder = createAudioRecordSafe(preferredSource, minBuf)
                    ?: createAudioRecordSafe(MediaRecorder.AudioSource.MIC, minBuf)

                if (recorder == null) {
                    if (micTestGeneration.get() == gen) {
                        _state.update {
                            it.copy(
                                micTestRunning = false,
                                micTestLevel = 0f,
                                statusMessage = "麦克风当前被其他应用占用，请稍后再试",
                            )
                        }
                    }
                    return@launch
                }

                if (preferredInput != null) {
                    runCatching { recorder.setPreferredDevice(preferredInput) }
                }

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    if (micTestGeneration.get() == gen) {
                        _state.update {
                            it.copy(
                                micTestRunning = false,
                                micTestLevel = 0f,
                                statusMessage = "无法开始录音，请检查麦克风占用情况",
                            )
                        }
                    }
                    return@launch
                }

                val buf = ShortArray(MIC_TEST_CHUNK_SAMPLES) // 50 ms at 16 kHz
                val deadlineMs = SystemClock.elapsedRealtime() + MIC_TEST_DURATION_MS
                var smoothed = 0f

                while (isActive && micTestGeneration.get() == gen && SystemClock.elapsedRealtime() < deadlineMs) {
                    var readTotal = 0
                    while (readTotal < buf.size && isActive && micTestGeneration.get() == gen) {
                        val n = recorder.read(buf, readTotal, buf.size - readTotal)
                        if (n < 0) break
                        if (n == 0) {
                            delay(5L)
                            continue
                        }
                        readTotal += n
                    }
                    if (readTotal <= 0) break

                    val rmsNorm = computeSpeechNormalizedRms(buf, readTotal)
                    smoothed = (smoothed * 0.35f + rmsNorm * 0.65f).coerceIn(0f, 1f)
                    if (smoothed > peakLevel) peakLevel = smoothed

                    if (micTestGeneration.get() == gen) {
                        _state.update { it.copy(micTestLevel = smoothed) }
                    }
                }

                if (isActive && micTestGeneration.get() == gen) {
                    val resultMsg = if (peakLevel >= 0.12f) {
                        "✓ 拾音清晰正常（$sourceLabel），喊「阿比比」响应灵敏"
                    } else {
                        "拾音信号较轻（$sourceLabel），请确认耳机已戴好且未被静音"
                    }
                    _state.update {
                        it.copy(
                            micTestRunning = false,
                            micTestLevel = 0f,
                            statusMessage = resultMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Mic pickup test failed: ${t.message}")
                if (micTestGeneration.get() == gen) {
                    _state.update {
                        it.copy(
                            micTestRunning = false,
                            micTestLevel = 0f,
                            statusMessage = "麦克风测试中断：${t.message ?: "请重试"}",
                        )
                    }
                }
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                val mgr = audioManager
                if (mgr != null) {
                    if (commDeviceChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        if (wasInCommunication) {
                            previousCommDevice?.let { prevDev ->
                                runCatching { mgr.setCommunicationDevice(prevDev) }
                            }
                        } else {
                            runCatching { mgr.clearCommunicationDevice() }
                        }
                    }
                    if (legacyScoStarted && !previousScoOn) {
                        @Suppress("DEPRECATION")
                        runCatching {
                            mgr.isBluetoothScoOn = false
                            mgr.stopBluetoothSco()
                        }
                    }
                    if (modeChanged && !wasInCommunication) {
                        runCatching {
                            mgr.mode = previousMode
                        }
                    }
                }
                if (micTestGeneration.get() == gen) {
                    _state.update { it.copy(micTestRunning = false, micTestLevel = 0f) }
                }
            }
        }
        synchronized(micLock) { micTestJob = job }
    }

    fun stopMicPickupTest() {
        micTestGeneration.incrementAndGet()
        val job = synchronized(micLock) {
            val j = micTestJob
            micTestJob = null
            j
        }
        job?.cancel()
        if (_state.value.micTestRunning || _state.value.micTestLevel > 0f) {
            _state.update { it.copy(micTestRunning = false, micTestLevel = 0f) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordSafe(source: Int, minBuf: Int): AudioRecord? = runCatching {
        val rec = AudioRecord(
            source,
            MIC_TEST_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf,
        )
        if (rec.state == AudioRecord.STATE_INITIALIZED) {
            rec
        } else {
            runCatching { rec.release() }
            null
        }
    }.getOrNull()

    private fun findPreferredMicInput(): AudioDeviceInfo? {
        val inputs = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        return inputs.firstOrNull { it.type == TYPE_BLE_HEADSET_COMPAT }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
    }

    private fun describeMicInput(input: AudioDeviceInfo?): String {
        if (input == null) return "手机内置麦克风"
        val prodName = runCatching { input.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        return when (input.type) {
            TYPE_BLE_HEADSET_COMPAT -> if (prodName.isNotBlank()) "宽带蓝牙耳机 · $prodName" else "宽带蓝牙耳机麦克风"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> if (prodName.isNotBlank()) "蓝牙耳机 · $prodName" else "蓝牙耳机麦克风"
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            -> if (prodName.isNotBlank()) "有线耳机 · $prodName" else "有线 / USB 耳机麦克风"
            else -> "手机内置麦克风"
        }
    }

    private fun computeSpeechNormalizedRms(samples: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble() / 32768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count.toDouble())
        // Boost conversational speech (~0.02..0.22 RMS) into a lively 0..1 meter range
        return (rms * 4.8).toFloat().coerceIn(0f, 1f)
    }

    // ==================== System Helpers & Agent Tool Dispatcher ====================

    fun openSystemBluetoothSettings(context: Context) {
        val ok = launchBluetoothSettingsInternal(context)
        _state.update {
            it.copy(
                statusMessage = if (ok) {
                    "已打开系统蓝牙设置，连接耳机后返回即可自动同步"
                } else {
                    "请在手机「设置 › 蓝牙」中连接耳机"
                },
            )
        }
    }

    private fun launchBluetoothSettingsInternal(context: Context): Boolean = runCatching {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    suspend fun handleAgentToolCall(op: String, arg: String = ""): String = withContext(Dispatchers.IO) {
        when (op.trim().lowercase(Locale.ROOT)) {
            "status", "info", "" -> {
                refresh()
                val s = _state.value
                val dev = s.activeDevice
                buildString {
                    append("蓝牙状态：${if (s.bluetoothEnabled) "已开启" else "未开启"}")
                    append("；音频通道：${s.audioRouteLabel}")
                    if (dev != null) {
                        append("；当前耳机：${dev.name}（${dev.deviceKindLabel}）")
                        if (s.codecSummary.isNotBlank() && s.codecSummary != "未连接") {
                            append("，编解码 ${s.codecSummary}")
                        }
                        if (dev.batteryPercent in 0..100) {
                            append("，电量 ${dev.batteryPercent}%")
                            if (s.estimatedRemainingMin >= 0) {
                                append("（${formatRemainingListeningTime(s.estimatedRemainingMin)}）")
                            }
                        }
                    } else {
                        append("；当前未检测到已连接的蓝牙耳机")
                    }
                    append("；耳机麦克风：${if (s.hasBtMicInput) "可用" else "未就绪"}")
                    append("；当前音效：${s.eqPreset.labelZh}")
                    append("（媒体音量 ${s.mediaVolumePercent}%，语音音量 ${s.voiceVolumePercent}%）")
                    if (s.pairedAudioDevices.isNotEmpty()) {
                        append("；已配对音频设备共 ${s.pairedAudioDevices.size} 台")
                    }
                }
            }

            "codec", "hires", "audio_codec" -> {
                refresh()
                val s = _state.value
                val dev = s.activeDevice
                val cp = s.codecProfile
                when {
                    dev == null -> "当前未连接蓝牙耳机，连接后可实时查看蓝牙音频编码规格。"
                    cp != null -> buildString {
                        append("🎧 ${dev.name} 当前实时编码：${cp.toSummary()}")
                        if (cp.channelModeLabel.isNotBlank()) append("（${cp.channelModeLabel}）")
                        if (cp.isHiResCodec) append(" · 支持 Hi-Res 高解析音频")
                    }
                    else -> "🎧 ${dev.name} 已连接，当前音频编码状态：${s.codecSummary}。"
                }
            }

            "battery", "power" -> {
                refresh()
                val s = _state.value
                val dev = s.activeDevice
                when {
                    dev == null -> "当前未检测到已连接的蓝牙耳机，戴上耳机连接后再查电量吧。"
                    dev.batteryPercent in 0..100 -> buildString {
                        append("🎧 ${dev.name} 当前剩余电量 ${dev.batteryPercent}%")
                        if (s.estimatedRemainingMin >= 0) {
                            append("，${formatRemainingListeningTime(s.estimatedRemainingMin)}")
                        }
                        append("。")
                    }
                    !s.permissionGranted -> "已检测到 ${dev.name}，但尚未授予「附近蓝牙设备」权限，授权后即可读取耳机实时电量。"
                    else -> "🎧 ${dev.name} 已连接，但该耳机暂未向系统上报具体电量百分比。"
                }
            }

            "eq", "preset", "sound" -> {
                val q = arg.trim()
                if (q.isEmpty()) {
                    val list = BtEqPreset.entries.joinToString(" / ") { "${it.labelZh}(${it.id})" }
                    val hwNote = if (_state.value.eqAvailable) "（系统全局 AudioFX 已接管）" else "（当前系统限制全局硬件均衡器，仅保存偏好）"
                    "当前蓝牙音效偏好为「${_state.value.eqPreset.labelZh}」$hwNote，可选预设：$list"
                } else {
                    val matched = matchEqPreset(q)
                    if (matched != null) {
                        applyEqPreset(matched)
                        _state.value.statusMessage.ifBlank {
                            if (_state.value.eqAvailable) {
                                "✓ 已向系统全局 AudioFX 写入音效「${matched.labelZh}」"
                            } else {
                                "硬件均衡器写入失败（当前系统限制全局 AudioFX），仅已保存偏好「${matched.labelZh}」"
                            }
                        }
                    } else {
                        val list = BtEqPreset.entries.joinToString(" / ") { it.labelZh }
                        "未找到名为「$q」的音效预设，支持：$list"
                    }
                }
            }

            "find_earbuds", "find", "ping", "locate" -> {
                startFindEarbudsTone()
                "📡 已开启蓝牙耳机高清晰查找音（12秒后自动停止），请先取下佩戴中的耳机并循声寻找；找到后说停下即可关闭。"
            }

            "stop_find", "stop", "mute_find" -> {
                stopAcousticTest()
                "✓ 已停止查找耳机提示音。"
            }

            "sync_pulse", "latency", "calibrate_sync" -> {
                playSyncCalibrationPulse()
                "🎯 已启动 1 Hz 音画同步校准脉冲，请对比视觉闪环与耳机节拍声的同步差。"
            }

            "balance", "stereo_balance" -> {
                val parsed = Regex("""-?\d+(?:\.\d+)?""").find(arg)?.value?.toFloatOrNull()
                if (parsed == null) {
                    val b = _state.value.stereoBalance
                    val pct = (abs(b) * 100f).roundToInt()
                    val base = when {
                        b == 0f -> "当前应用内试听声道平衡为居中（0%）"
                        b < 0f -> "当前应用内试听声道平衡偏左 ${pct}%"
                        else -> "当前应用内试听声道平衡偏右 ${pct}%"
                    }
                    "$base（仅作用于本页试听与校准音；系统全局左右耳平衡请前往手机「无障碍 › 音频调节」）。"
                } else {
                    val normalized = if (abs(parsed) > 1f) (parsed / 100f) else parsed
                    setStereoBalance(normalized)
                    _state.value.statusMessage
                }
            }

            "open_settings", "settings", "connect" -> {
                val ok = launchBluetoothSettingsInternal(appContext)
                if (ok) "✓ 已为你打开手机系统蓝牙设置，请点选耳机完成连接或切换。"
                else "无法直接拉起系统蓝牙页面，请从通知栏下拉长按蓝牙图标进入。"
            }

            else -> "不支持的蓝牙耳机操作「$op」，支持：status / battery / codec / eq / balance / sync_pulse / find_earbuds / stop_find / open_settings。"
        }
    }

    private fun matchEqPreset(raw: String): BtEqPreset? {
        val q = raw.trim().lowercase(Locale.ROOT)
        BtEqPreset.entries.firstOrNull {
            it.id.equals(q, ignoreCase = true) ||
                it.name.equals(q, ignoreCase = true) ||
                it.labelZh.equals(q, ignoreCase = true)
        }?.let { return it }
        return when {
            q.contains("原声") || q.contains("默认") || q.contains("均衡") || q.contains("flat") -> BtEqPreset.FLAT
            q.contains("人声") || q.contains("播客") || q.contains("清晰") || q.contains("vocal") -> BtEqPreset.VOCAL
            q.contains("低音") || q.contains("重低") || q.contains("澎湃") || q.contains("bass") -> BtEqPreset.BASS
            q.contains("古典") || q.contains("通透") || q.contains("高音") || q.contains("classic") -> BtEqPreset.CLASSIC
            q.contains("助眠") || q.contains("舒缓") || q.contains("睡眠") || q.contains("sleep") -> BtEqPreset.SLEEP
            q.contains("护耳") || q.contains("降刺") || q.contains("柔和") || q.contains("safe") -> BtEqPreset.EAR_SAFE
            else -> null
        }
    }

    private fun parseBandsCsv(raw: String?): List<Int>? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        val parts = clean.split(',').mapNotNull { it.trim().toIntOrNull()?.coerceIn(-6, 6) }
        return if (parts.size == 5) parts else null
    }

    private fun isBluetoothAudioType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == TYPE_BLE_HEADSET_COMPAT ||
            type == TYPE_BLE_SPEAKER_COMPAT ||
            type == TYPE_HEARING_AID_COMPAT

    private fun isBluetoothMicType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == TYPE_BLE_HEADSET_COMPAT

    private fun isWiredHeadsetType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE

    private fun isLikelyMacAddress(addr: String): Boolean =
        addr.length == 17 && addr.count { it == ':' } == 5

    private fun maskBluetoothAddress(raw: String): String {
        val clean = raw.trim().uppercase(Locale.ROOT)
        if (clean.isEmpty()) return ""
        val parts = clean.split(':')
        if (parts.size == 6) {
            return "${parts[0]}:${parts[1]}:••:••:${parts[4]}:${parts[5]}"
        }
        return if (clean.length >= 6) "${clean.take(2)}••••${clean.takeLast(2)}" else ""
    }

    companion object {
        private const val TAG = "SolBtHeadset"
        private const val PREFS_NAME = "sol_bt_headset_prefs_v1"
        private const val K_EQ_PRESET = "eq_preset_id"
        private const val K_EQ_BANDS = "eq_bands_csv"
        private const val K_BASS_STRENGTH = "bass_boost_strength"
        private const val K_STEREO_BALANCE = "stereo_balance_f"
        private const val K_DRAIN_ANCHOR_KEY = "drain_anchor_dev_key"
        private const val K_DRAIN_ANCHOR_PCT = "drain_anchor_pct"
        private const val K_DRAIN_ANCHOR_TS = "drain_anchor_ts_ms"

        private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
        private const val ACTION_A2DP_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"
        private const val EXTRA_A2DP_CODEC_STATUS = "android.bluetooth.extra.CODEC_STATUS"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"

        private const val CODEC_TYPE_SBC = 0
        private const val CODEC_TYPE_AAC = 1
        private const val CODEC_TYPE_APTX = 2
        private const val CODEC_TYPE_APTX_HD = 3
        private const val CODEC_TYPE_LDAC = 4
        private const val CODEC_TYPE_LC3 = 5
        private const val CODEC_TYPE_OPUS = 6

        private const val SAMPLE_RATE_44100_BIT = 0x01
        private const val SAMPLE_RATE_48000_BIT = 0x02
        private const val SAMPLE_RATE_88200_BIT = 0x04
        private const val SAMPLE_RATE_96000_BIT = 0x08
        private const val SAMPLE_RATE_176400_BIT = 0x10
        private const val SAMPLE_RATE_192000_BIT = 0x20

        private const val BITS_PER_SAMPLE_16_BIT = 0x01
        private const val BITS_PER_SAMPLE_24_BIT = 0x02
        private const val BITS_PER_SAMPLE_32_BIT = 0x04

        private const val CHANNEL_MODE_MONO_BIT = 0x01
        private const val CHANNEL_MODE_STEREO_BIT = 0x02

        private const val TYPE_HEARING_AID_COMPAT = 23
        private const val TYPE_BLE_HEADSET_COMPAT = 26
        private const val TYPE_BLE_SPEAKER_COMPAT = 27

        private const val AUDIO_TRACK_SAMPLE_RATE = 44_100
        private const val FINDER_DURATION_MS = 12_000L
        private const val SYNC_PULSE_BEATS = 12
        private const val TEMP_A2DP_PROBE_COOLDOWN_MS = 10_000L
        private const val DRAIN_MIN_DROP_PERCENT = 2
        private const val DRAIN_MIN_ELAPSED_MS = 30_000L
        private const val DRAIN_ANCHOR_MAX_AGE_MS = 18L * 3_600_000L

        private const val MIC_TEST_SAMPLE_RATE = 16_000
        private const val MIC_TEST_CHUNK_SAMPLES = 800 // 50 ms
        private const val MIC_TEST_DURATION_MS = 4_000L

        private const val UUID_A2DP_SINK_PREFIX = "0000110b"
        private const val UUID_HFP_PREFIX = "0000111e"
        private const val UUID_HSP_PREFIX = "00001108"
        private val UUID_LE_AUDIO_PREFIXES = listOf("0000184e", "0000184f", "00001850", "00001853", "00001846")

        private val EARBUD_NAME_HINTS = listOf(
            "airpods", "buds", "freebuds", "pods", "ear", "tws", "enco", "linkbuds",
            "beats", "bose", "wh-", "wf-", "xm4", "xm5", "sennheiser", "jabra", "shokz",
            "soundcore", "edifier", "qcy", "耳机",
        )
        private val CAR_NAME_HINTS = listOf(
            "car", "auto", "mycar", "tesla", "byd", "nio", "xpeng", "lixiang",
            "bmw", "benz", "audi", "toyota", "honda", "volkswagen", "geely", "车",
        )
        private val SPEAKER_NAME_HINTS = listOf(
            "speaker", "soundbar", "marshall", "jbl", "homepod", "sonos", "音箱", "音响",
        )
        private val AUDIO_NAME_HINTS = EARBUD_NAME_HINTS + CAR_NAME_HINTS + SPEAKER_NAME_HINTS + listOf(
            "headset", "headphone", "audio", "hifi",
        )

        @Volatile
        private var instance: SolBluetoothHeadsetEngine? = null

        fun get(context: Context): SolBluetoothHeadsetEngine {
            return instance ?: synchronized(this) {
                instance ?: SolBluetoothHeadsetEngine(context.applicationContext).also { instance = it }
            }
        }

        /** Maps `-1f..+1f` stereo balance to `(leftGain, rightGain)` in `0.0..1.0`. */
        internal fun computeStereoChannelGains(balance: Float): Pair<Double, Double> {
            val b = balance.coerceIn(-1f, 1f).toDouble()
            val leftGain = if (b <= 0.0) 1.0 else (1.0 - b).coerceIn(0.0, 1.0)
            val rightGain = if (b >= 0.0) 1.0 else (1.0 + b).coerceIn(0.0, 1.0)
            return leftGain to rightGain
        }

        /** Formats `-1f..+1f` stereo balance into 0.5 dB precision copy (±6.0 dB range). */
        internal fun formatStereoBalanceDb(balance: Float): String {
            val dbHalfSteps = (balance.coerceIn(-1f, 1f) * 12f).roundToInt()
            if (dbHalfSteps == 0) return "居中 0.0 dB"
            val dbVal = abs(dbHalfSteps) / 2f
            val formatted = String.format(Locale.US, "%.1f", dbVal)
            return if (dbHalfSteps < 0) "偏左 +$formatted dB" else "偏右 +$formatted dB"
        }

        /**
         * Resolves raw Android `BluetoothCodecConfig` fields into a clean [BluetoothCodecProfile].
         * Returns `null` when neither codec name nor standard codec type is recognized (never fakes values).
         */
        internal fun resolveBluetoothCodecProfile(
            codecType: Int,
            rawCodecName: String?,
            sampleRateBits: Int,
            bitsPerSampleBits: Int,
            channelModeBits: Int,
        ): BluetoothCodecProfile? {
            val codecName = normalizeCodecName(codecType, rawCodecName) ?: return null
            val sampleRateKhz = when {
                (sampleRateBits and SAMPLE_RATE_192000_BIT) != 0 -> "192kHz"
                (sampleRateBits and SAMPLE_RATE_176400_BIT) != 0 -> "176.4kHz"
                (sampleRateBits and SAMPLE_RATE_96000_BIT) != 0 -> "96kHz"
                (sampleRateBits and SAMPLE_RATE_88200_BIT) != 0 -> "88.2kHz"
                (sampleRateBits and SAMPLE_RATE_48000_BIT) != 0 -> "48kHz"
                (sampleRateBits and SAMPLE_RATE_44100_BIT) != 0 -> "44.1kHz"
                else -> ""
            }
            val bitDepthLabel = when {
                (bitsPerSampleBits and BITS_PER_SAMPLE_32_BIT) != 0 -> "32-bit"
                (bitsPerSampleBits and BITS_PER_SAMPLE_24_BIT) != 0 -> "24-bit"
                (bitsPerSampleBits and BITS_PER_SAMPLE_16_BIT) != 0 -> "16-bit"
                else -> ""
            }
            val channelModeLabel = when {
                (channelModeBits and CHANNEL_MODE_STEREO_BIT) != 0 -> "立体声 Stereo"
                (channelModeBits and CHANNEL_MODE_MONO_BIT) != 0 -> "单声道"
                else -> ""
            }
            val highSampleRate = (sampleRateBits and (
                SAMPLE_RATE_88200_BIT or SAMPLE_RATE_96000_BIT or SAMPLE_RATE_176400_BIT or SAMPLE_RATE_192000_BIT
                )) != 0
            val highBitDepth = (bitsPerSampleBits and (BITS_PER_SAMPLE_24_BIT or BITS_PER_SAMPLE_32_BIT)) != 0
            val hiResCodecName = codecName == "LDAC" ||
                codecName == "LHDC" ||
                codecName == "aptX HD" ||
                codecName == "aptX Adaptive"
            return BluetoothCodecProfile(
                codecName = codecName,
                sampleRateKhz = sampleRateKhz,
                bitDepthLabel = bitDepthLabel,
                channelModeLabel = channelModeLabel,
                isHiResCodec = hiResCodecName || highSampleRate || highBitDepth,
                codecTypeId = codecType,
            )
        }

        private fun normalizeCodecName(codecType: Int, rawCodecName: String?): String? {
            val clean = rawCodecName?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                val lower = clean.lowercase(Locale.ROOT)
                when {
                    lower.contains("invalid") || lower.contains("unknown") -> Unit
                    lower.contains("ldac") -> return "LDAC"
                    lower.contains("lhdc") -> return "LHDC"
                    lower.contains("aptx") && (lower.contains("adaptive") || lower.contains("lossless")) ->
                        return "aptX Adaptive"
                    lower.contains("aptx") && lower.contains("hd") -> return "aptX HD"
                    lower.contains("aptx") -> return "aptX"
                    lower.contains("lc3") -> return "LC3 (LE Audio)"
                    lower.contains("aac") -> return "AAC"
                    lower.contains("sbc") -> return "SBC"
                    lower.contains("opus") -> return "Opus"
                }
            }
            return when (codecType) {
                CODEC_TYPE_SBC -> "SBC"
                CODEC_TYPE_AAC -> "AAC"
                CODEC_TYPE_APTX -> "aptX"
                CODEC_TYPE_APTX_HD -> "aptX HD"
                CODEC_TYPE_LDAC -> "LDAC"
                CODEC_TYPE_LC3 -> "LC3 (LE Audio)"
                CODEC_TYPE_OPUS -> "Opus"
                else -> null
            }
        }

        private fun formatSampleRateHz(hz: Int): String = when {
            hz >= 192_000 -> "192kHz"
            hz >= 176_400 -> "176.4kHz"
            hz >= 96_000 -> "96kHz"
            hz >= 88_200 -> "88.2kHz"
            hz >= 48_000 -> "48kHz"
            hz >= 44_100 -> "44.1kHz"
            hz >= 32_000 -> "32kHz"
            hz >= 24_000 -> "24kHz"
            hz >= 16_000 -> "16kHz"
            else -> ""
        }

        /**
         * Estimates remaining earbud listening minutes from a real observed battery % drop.
         * Returns `-1` until at least 2% real drop over >= 30s is observed (never faked).
         */
        internal fun estimateRemainingMinutes(
            anchorPercent: Int,
            anchorTimeMs: Long,
            currentPercent: Int,
            currentTimeMs: Long,
        ): Int {
            if (anchorPercent !in 1..100 || currentPercent !in 0..100) return -1
            val drop = anchorPercent - currentPercent
            if (drop < DRAIN_MIN_DROP_PERCENT) return -1
            val elapsedMs = currentTimeMs - anchorTimeMs
            if (elapsedMs < DRAIN_MIN_ELAPSED_MS) return -1
            if (currentPercent == 0) return 0
            val elapsedMin = elapsedMs.toDouble() / 60_000.0
            val estMin = (currentPercent.toDouble() * elapsedMin / drop.toDouble()).roundToInt()
            return estMin.coerceIn(1, 72 * 60)
        }

        /** Formats estimated remaining listening minutes into warm Chinese copy (e.g. `按当前耗电约可续听 4 小时 20 分`). */
        internal fun formatRemainingListeningTime(remainingMin: Int): String {
            if (remainingMin < 0) return ""
            val hours = remainingMin / 60
            val mins = remainingMin % 60
            return when {
                hours > 0 && mins > 0 -> "按当前耗电约可续听 ${hours} 小时 ${mins} 分"
                hours > 0 -> "按当前耗电约可续听 ${hours} 小时"
                else -> "按当前耗电约可续听 ${mins} 分钟"
            }
        }
    }
}
