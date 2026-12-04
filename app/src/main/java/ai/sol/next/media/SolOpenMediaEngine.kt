/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Built-In Hi-Res Media Engine)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.media

import ai.sol.next.core.net.SolSharedHttp
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Visualizer
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.random.Random

@Serializable
enum class MediaKind { AUDIO, VIDEO }

@Serializable
data class OpenMediaItem(
    val id: String,
    val kind: MediaKind,
    val title: String,
    val artistOrSource: String,
    val uri: String,
    val isLocal: Boolean = false,
    val coverNote: String = "",
    val licenseTag: String = "开放源",
)

enum class RepeatMode { LIST, ONE, SHUFFLE }

data class OpenMediaState(
    val audioLibrary: List<OpenMediaItem> = emptyList(),
    val videoLibrary: List<OpenMediaItem> = emptyList(),
    val currentAudio: OpenMediaItem? = null,
    val isAudioPlaying: Boolean = false,
    val audioPositionMs: Long = 0L,
    val audioDurationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val repeatMode: RepeatMode = RepeatMode.LIST,
    val sleepTimerEndsAtMs: Long = 0L,
    val currentVideo: OpenMediaItem? = null,
    val crawling: Boolean = false,
    val crawlResults: List<OpenMediaItem> = emptyList(),
    val statusMessage: String = "",
    val sleepRemainingSec: Int = 0,
    val dspConfig: HiResDspConfig = HiResDspConfig(),
    val hiResSpec: HiResAudioSpec = HiResAudioSpec(),
    val dspTelemetry: AudioDspTelemetrySnapshot = AudioDspTelemetrySnapshot(),
    val usbDacStatus: String = "32-bit Float Hi-Res 直出",
    val activeMasteringSummary: String = "杜比空间·Hi-Fi·精强母带·自适应",
    val outputAcousticLabel: String = "本机扬声器 · 自适应补偿",
    val trackProfileLabel: String = "智能自适应母带",
    val videoPictureMode: VideoPictureMode = VideoPictureMode.ADAPTIVE_ULTRA,
)

private enum class AudioBackend { NONE, HIRES_PIPELINE, MEDIA_PLAYER }

@Serializable
private data class PersistedOpenMediaStore(
    val version: Int = 1,
    val audio: List<OpenMediaItem> = emptyList(),
    val video: List<OpenMediaItem> = emptyList(),
)

/**
 * Zero-APK-Bloat Built-In Hi-Res Media Engine:
 * - Local Hi-Res 32-bit Float pipeline (`MediaExtractor` -> `MediaCodec` -> Rust 64-bit DSP -> `AudioTrack`)
 *   with Android 14+ Bit-Perfect USB-C Hi-Fi DAC negotiation
 * - Native Android [MediaPlayer] streaming fallback for HTTPS / HLS / live radio streams
 * - Media library persisted cleanly at `<filesDir>/media/open_media_v1.json`
 * - Public media discovery powered solely by [SolSharedHttp.baseClient] + `kotlinx.serialization.json`:
 *   1. Radio Browser Public API + Internet Archive Public Audio
 *   2. Internet Archive Public Movies + Wikimedia Commons Public Video
 *   3. SSRF-hardened generic webpage / RSS / M3U / M3U8 media extractor
 * - Voice & Agent natural-language tool dispatcher (`handleAgentToolCall`)
 */
class SolOpenMediaEngine(private val context: Context) {

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storeLock = Any()
    private val playerLock = Any()
    private val playbackGeneration = AtomicLong(0L)
    private val activeCrawlJobs = AtomicInteger(0)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val storeFile: File by lazy {
        File(File(appContext.filesDir, "media").apply { mkdirs() }, "open_media_v1.json")
    }

    private val resumePrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_RESUME, Context.MODE_PRIVATE)
    }

    private val dspPrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_DSP, Context.MODE_PRIVATE)
    }

    private val hiResPipeline: SolHiResAudioPipeline = SolHiResAudioPipeline(appContext)

    private val crawlerHttpClient: OkHttpClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (isBlockedHostLiteral(hostname)) {
                        throw UnknownHostException("SSRF 安全策略已拦截内网或本机地址：$hostname")
                    }
                    val addrs = Dns.SYSTEM.lookup(hostname)
                    if (addrs.isEmpty() || addrs.any { isBlockedInetAddress(it) }) {
                        throw UnknownHostException("SSRF 安全策略已拦截解析到内网/环回段的域名：$hostname")
                    }
                    return addrs
                }
            })
            .build()
    }

    private val videoSelectionGeneration = AtomicLong(0L)

    private var mediaPlayer: MediaPlayer? = null
    private val mediaMasteringRack = SolHardwareMasteringRack()
    private var mediaEqualizer: Equalizer? = null
    private var mediaLoudness: LoudnessEnhancer? = null
    private var mediaVisualizer: Visualizer? = null
    @Volatile private var activeBackend: AudioBackend = AudioBackend.NONE
    @Volatile private var currentTrackProfile: TrackAcousticProfile = TrackAcousticProfile.POP_MODERN
    @Volatile private var currentMasteringSolution: AdaptiveMasteringSolution? = null
    @Volatile private var liveSpectralTrim: FloatArray = FloatArray(10)
    @Volatile private var lastSpectralAdaptMs: Long = 0L
    private var tickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    @Volatile private var lastResumePersistMs: Long = 0L

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mediaFocusLock = Any()
    private var mediaFocusRequest: AudioFocusRequest? = null
    @Volatile private var hasMediaAudioFocus: Boolean = false
    @Volatile private var resumeMediaOnFocusGain: Boolean = false
    @Volatile private var mediaDuckFactor: Float = 1.0f
    private var mediaDuckRampJob: Job? = null

    private val mediaAudioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeMediaOnFocusGain = false
                mediaDuckRampJob?.cancel()
                mediaDuckFactor = 1.0f
                var pausedSnapshot: Triple<String, Long, Long>? = null
                synchronized(playerLock) {
                    if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                        val mp = mediaPlayer
                        if (mp != null && runCatching { mp.isPlaying }.getOrDefault(false)) {
                            val curUri = _state.value.currentAudio?.uri
                            val curPos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.audioPositionMs)
                            val curDur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.audioDurationMs)
                            if (!curUri.isNullOrBlank()) pausedSnapshot = Triple(curUri, curPos, curDur)
                            runCatching { mp.pause() }
                            runCatching { mediaVisualizer?.enabled = false }
                            cancelTicker()
                            _state.update {
                                it.copy(
                                    isAudioPlaying = false,
                                    audioPositionMs = curPos.coerceAtLeast(0L),
                                    dspTelemetry = AudioDspTelemetrySnapshot(),
                                    statusMessage = "其他应用正在播放音频，已暂停",
                                )
                            }
                        }
                    }
                }
                abandonMediaAudioFocus()
                pausedSnapshot?.let { (u, p, d) -> recordResumePosition(u, p, d) }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                var pausedSnapshot: Triple<String, Long, Long>? = null
                synchronized(playerLock) {
                    if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                        val mp = mediaPlayer
                        if (mp != null && runCatching { mp.isPlaying }.getOrDefault(false)) {
                            resumeMediaOnFocusGain = true
                            val curUri = _state.value.currentAudio?.uri
                            val curPos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.audioPositionMs)
                            val curDur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.audioDurationMs)
                            if (!curUri.isNullOrBlank()) pausedSnapshot = Triple(curUri, curPos, curDur)
                            runCatching { mp.pause() }
                            runCatching { mediaVisualizer?.enabled = false }
                            cancelTicker()
                            _state.update {
                                it.copy(
                                    isAudioPlaying = false,
                                    audioPositionMs = curPos.coerceAtLeast(0L),
                                    dspTelemetry = AudioDspTelemetrySnapshot(),
                                    statusMessage = "音频焦点暂时被占用，稍后自动恢复",
                                )
                            }
                        }
                    }
                }
                pausedSnapshot?.let { (u, p, d) -> recordResumePosition(u, p, d) }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                synchronized(playerLock) {
                    if (activeBackend == AudioBackend.MEDIA_PLAYER && mediaPlayer != null) {
                        rampMediaDuckFactor(MEDIA_DUCK_VOLUME_FACTOR)
                    }
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                hasMediaAudioFocus = true
                rampMediaDuckFactor(1.0f)
                val gen = playbackGeneration.get()
                var resumed = false
                synchronized(playerLock) {
                    if (resumeMediaOnFocusGain && activeBackend == AudioBackend.MEDIA_PLAYER) {
                        resumeMediaOnFocusGain = false
                        val mp = mediaPlayer
                        if (mp != null && !runCatching { mp.isPlaying }.getOrDefault(false)) {
                            resumed = runCatching {
                                applySpeedLocked(mp, _state.value.playbackSpeed, shouldBePlaying = true)
                                applyMediaPlayerVolumeLocked(mp)
                                mp.start()
                                applyDspToMediaPlayerEffectsLocked(_state.value.dspConfig)
                                runCatching { mediaVisualizer?.enabled = true }
                                true
                            }.getOrDefault(false)
                        }
                    }
                }
                if (resumed) {
                    _state.update {
                        it.copy(
                            isAudioPlaying = true,
                            statusMessage = "已自动恢复播放：${it.currentAudio?.title.orEmpty()}",
                        )
                    }
                    startTicker(gen)
                }
            }
        }
    }

    private val _state: MutableStateFlow<OpenMediaState>
    val state: StateFlow<OpenMediaState>

    init {
        val loaded = loadOrSeedLibrary()
        val loadedDsp = loadPersistedDspConfig()
        val (outClass, outDevName) = SolAdaptiveAudioMasterEngine.detectOutputClass(appContext)
        val initSolution = SolAdaptiveAudioMasterEngine.resolveMasteringSolution(
            config = loadedDsp,
            outputClass = outClass,
            outputDeviceName = outDevName,
            trackProfile = TrackAcousticProfile.POP_MODERN,
        )
        currentMasteringSolution = initSolution
        hiResPipeline.updateDspConfig(loadedDsp)
        hiResPipeline.updateAdaptiveSolution(initSolution)
        _state = MutableStateFlow(
            OpenMediaState(
                audioLibrary = loaded.audio,
                videoLibrary = loaded.video,
                statusMessage = "已就绪 · 曲库 ${loaded.audio.size} 首 · 片库 ${loaded.video.size} 部",
                dspConfig = loadedDsp,
                usbDacStatus = hiResPipeline.usbDacStatus.value,
                activeMasteringSummary = initSolution.summaryLabel,
                outputAcousticLabel = "${outDevName} · ${outClass.targetCurveName}",
                trackProfileLabel = initSolution.trackProfile.labelZh,
                videoPictureMode = VideoPictureMode.fromId(loadedDsp.videoPictureMode),
            ),
        )
        state = _state.asStateFlow()

        hiResPipeline.onOutputRouteChanged = {
            recomputeAndApplyAdaptiveMastering(resetSpectral = false)
        }

        scope.launch {
            hiResPipeline.telemetry.collect { snap ->
                _state.update { st ->
                    if (st.dspTelemetry == snap) st else st.copy(dspTelemetry = snap)
                }
                if (snap.isActive && snap.spectrumBins32.size >= 32) {
                    maybeUpdateLiveSpectralAdaptation(snap.spectrumBins32)
                }
            }
        }
        scope.launch {
            hiResPipeline.usbDacStatus.collect { dacStatus ->
                _state.update { st ->
                    if (st.usbDacStatus == dacStatus) st else st.copy(usbDacStatus = dacStatus)
                }
            }
        }

        synchronized(Companion) {
            if (instance == null) {
                instance = this
            }
        }
    }

    // ==================== 64-bit Hi-Res DSP Mastering Controls ====================

    fun applyEqPreset(presetName: String) {
        val gains = HiResEqPresets.gainsForPreset(presetName)
        updateDspConfig(statusNote = "已切换音效：$presetName") { cfg ->
            when (presetName) {
                HiResEqPresets.ADAPTIVE_MASTER -> cfg.copy(
                    eqPreset = presetName,
                    eqBands10Db = gains,
                    adaptiveAutoTune = true,
                    dolbySpatialEnabled = true,
                    hifiPureEnabled = true,
                    ultraMasterEnabled = true,
                    lufsNormalization = true,
                    truePeakLimiter = true,
                    tpdfDither24Bit = true,
                )
                HiResEqPresets.DOLBY_SPATIAL -> cfg.copy(
                    eqPreset = presetName,
                    eqBands10Db = gains,
                    dolbySpatialEnabled = true,
                    stereoWidth = 1.32f,
                    bs2bCrossfeed = 0.28f,
                )
                HiResEqPresets.HIFI_PURE -> cfg.copy(
                    eqPreset = presetName,
                    eqBands10Db = gains,
                    hifiPureEnabled = true,
                    dolbySpatialEnabled = false,
                    stereoWidth = 1.06f,
                    bs2bCrossfeed = 0.35f,
                    tpdfDither24Bit = true,
                )
                HiResEqPresets.ULTRA_MASTER -> cfg.copy(
                    eqPreset = presetName,
                    eqBands10Db = gains,
                    ultraMasterEnabled = true,
                    lufsNormalization = true,
                    truePeakLimiter = true,
                    tpdfDither24Bit = true,
                    stereoWidth = 1.20f,
                )
                HiResEqPresets.FLAT -> cfg.copy(
                    eqPreset = presetName,
                    eqBands10Db = gains,
                    adaptiveAutoTune = false,
                    dolbySpatialEnabled = false,
                    hifiPureEnabled = false,
                    ultraMasterEnabled = false,
                    stereoWidth = 1.0f,
                    bs2bCrossfeed = 0f,
                )
                else -> cfg.copy(eqPreset = presetName, eqBands10Db = gains)
            }
        }
    }

    fun setAdaptiveAutoTune(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "✓ 已开启开源参数自适应调声（扬声器/耳机/全曲库自动优化）" else "已关闭自适应调声",
        ) { it.copy(adaptiveAutoTune = enabled) }
    }

    fun setDolbySpatialEnabled(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "✓ 已开启杜比全景空间音效" else "已关闭空间音效",
        ) { it.copy(dolbySpatialEnabled = enabled) }
    }

    fun setHifiPureEnabled(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "✓ 已开启 Hi-Fi 高解析参考调音" else "已关闭 Hi-Fi 调音",
        ) { it.copy(hifiPureEnabled = enabled) }
    }

    fun setUltraMasterEnabled(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "✓ 已开启精强母带多段动态优化" else "已关闭精强母带优化",
        ) {
            it.copy(
                ultraMasterEnabled = enabled,
                lufsNormalization = if (enabled) true else it.lufsNormalization,
                truePeakLimiter = if (enabled) true else it.truePeakLimiter,
            )
        }
    }

    fun setVideoPictureMode(mode: VideoPictureMode) {
        updateDspConfig(statusNote = "✓ 视频画质已切换为「${mode.labelZh}」") {
            it.copy(videoPictureMode = mode.id)
        }
    }

    /** Resolves real-time spatial + speaker-compensated mastering solution for video audio tracks. */
    fun resolveVideoMasteringSolution(): AdaptiveMasteringSolution {
        val carConnected = runCatching { ai.sol.next.auto.SolCarAutoConnectEngine.state.value.connected }.getOrDefault(false)
        val (outClass, outDevName) = SolAdaptiveAudioMasterEngine.detectOutputClass(appContext, carConnected)
        return SolAdaptiveAudioMasterEngine.resolveMasteringSolution(
            config = _state.value.dspConfig,
            outputClass = outClass,
            outputDeviceName = outDevName,
            trackProfile = TrackAcousticProfile.CINEMA_VIDEO,
        )
    }

    /**
     * Resolves a remote media URL while enforcing fail-closed SSRF URL, DNS, and redirect validation
     * on every hop using actual `GET` (`Range: bytes=0-0`) probes (up to 5 hops). Non-SSRF errors NEVER
     * bypass redirect validation. Returns `Pair(finalUrl, null)` on success, or `Pair(null, errorMessage)`.
     */
    private suspend fun resolveValidatedRemoteMediaUrl(rawUrl: String): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        val initUrlErr = validatePublicHttpUrl(clean)
        if (initUrlErr != null) return@withContext null to initUrlErr
        val initDnsErr = validateResolvedPublicHost(clean)
        if (initDnsErr != null) return@withContext null to initDnsErr

        var current = clean
        for (hop in 0..MAX_MEDIA_REDIRECT_HOPS) {
            val req = Request.Builder()
                .url(current)
                .header("User-Agent", MEDIA_USER_AGENT)
                .header("Range", "bytes=0-0")
                .get()
                .build()
            var redirectLocation: String? = null
            var blockedError: String? = null
            try {
                crawlerHttpClient.newCall(req).execute().use { resp ->
                    when {
                        resp.code in 300..399 -> {
                            redirectLocation = resp.header("Location")?.trim()
                            if (redirectLocation.isNullOrBlank()) {
                                blockedError = "SSRF 安全策略已拦截缺少目标地址的重定向响应（HTTP ${resp.code}）"
                            }
                        }
                        resp.code in 200..299 || resp.code == 416 -> {
                            // Validated non-redirect media endpoint (200/206/416).
                        }
                        else -> {
                            blockedError = "远端媒体地址校验失败（HTTP ${resp.code}），已拒绝直接传递给播放器"
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (uhe: UnknownHostException) {
                val msg = uhe.message.orEmpty()
                blockedError = if (msg.contains("SSRF")) msg else "远端媒体域名解析校验失败：${msg.ifBlank { current }}"
            } catch (t: Throwable) {
                // Fail closed: NEVER allow probe errors to bypass redirect SSRF validation!
                blockedError = "远端媒体重定向安全校验失败：${t.message?.take(80) ?: t.javaClass.simpleName}"
            }
            if (blockedError != null) return@withContext null to blockedError
            val nextLoc = redirectLocation
            if (nextLoc.isNullOrBlank()) return@withContext current to null
            if (hop >= MAX_MEDIA_REDIRECT_HOPS) {
                return@withContext null to "SSRF 安全策略已拦截过多重定向跳转（超过 $MAX_MEDIA_REDIRECT_HOPS 跳）：$clean"
            }
            val resolved = resolveRelativeUrl(current, nextLoc)
                ?: return@withContext null to "SSRF 安全策略已拦截非法重定向目标"
            val hopUrlErr = validatePublicHttpUrl(resolved)
            if (hopUrlErr != null) return@withContext null to hopUrlErr
            val hopDnsErr = validateResolvedPublicHost(resolved)
            if (hopDnsErr != null) return@withContext null to hopDnsErr
            current = resolved
        }
        null to "SSRF 安全策略已拦截过多重定向跳转：$clean"
    }

    /**
     * Follows HTTP 301/302/307/308 redirects on IO thread so Android MediaPlayer never stalls on redirect chains,
     * while strictly enforcing fail-closed SSRF URL, DNS, and redirect validation on every hop.
     * Returns empty string when blocked so MediaPlayer fails locally without touching blocked targets.
     */
    suspend fun resolvePlayableVideoUrl(rawUrl: String): String = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) {
            return@withContext clean
        }
        val (resolved, err) = resolveValidatedRemoteMediaUrl(clean)
        if (err != null || resolved.isNullOrBlank()) {
            _state.update { it.copy(statusMessage = err ?: "SSRF 安全策略已拦截该视频地址") }
            return@withContext ""
        }
        resolved
    }

    private fun recomputeAndApplyAdaptiveMastering(
        trackItem: OpenMediaItem? = _state.value.currentAudio,
        codecName: String = _state.value.hiResSpec.codecName,
        sampleRateHz: Int = _state.value.hiResSpec.sampleRateHz,
        bitrateKbps: Int = _state.value.hiResSpec.bitrateKbps,
        resetSpectral: Boolean = false,
    ): AdaptiveMasteringSolution {
        if (resetSpectral) {
            liveSpectralTrim = FloatArray(10)
            lastSpectralAdaptMs = 0L
        }
        val profile = SolAdaptiveAudioMasterEngine.classifyTrackProfile(
            item = trackItem,
            codecName = codecName,
            sampleRateHz = sampleRateHz,
            bitrateKbps = bitrateKbps,
        )
        currentTrackProfile = profile
        val carConnected = runCatching { ai.sol.next.auto.SolCarAutoConnectEngine.state.value.connected }.getOrDefault(false)
        val (outClass, outDevName) = SolAdaptiveAudioMasterEngine.detectOutputClass(appContext, carConnected)
        val cfg = _state.value.dspConfig
        val solution = SolAdaptiveAudioMasterEngine.resolveMasteringSolution(
            config = cfg,
            outputClass = outClass,
            outputDeviceName = outDevName,
            trackProfile = profile,
            liveSpectralTrim10Db = if (cfg.adaptiveAutoTune) liveSpectralTrim else null,
        )
        currentMasteringSolution = solution
        hiResPipeline.updateAdaptiveSolution(solution)
        synchronized(playerLock) {
            if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                mediaMasteringRack.apply(solution)
            }
        }
        _state.update { st ->
            st.copy(
                activeMasteringSummary = solution.summaryLabel,
                outputAcousticLabel = "$outDevName · ${outClass.targetCurveName}",
                trackProfileLabel = profile.labelZh,
                videoPictureMode = VideoPictureMode.fromId(cfg.videoPictureMode),
            )
        }
        return solution
    }

    private fun maybeUpdateLiveSpectralAdaptation(spectrum32: List<Float>) {
        val cfg = _state.value.dspConfig
        if (!cfg.adaptiveAutoTune) return
        val now = System.currentTimeMillis()
        if (now - lastSpectralAdaptMs < 2_500L) return
        lastSpectralAdaptMs = now
        val nextTrim = SolAdaptiveAudioMasterEngine.computeLiveSpectralMicroTrim(
            spectrum32 = spectrum32,
            previousTrim10 = liveSpectralTrim,
        )
        liveSpectralTrim = nextTrim
        recomputeAndApplyAdaptiveMastering(resetSpectral = false)
    }

    fun setEqBandGain(bandIndex: Int, gainDb: Float) {
        if (bandIndex !in 0..9) return
        val clamped = if (gainDb.isFinite()) gainDb.coerceIn(-12f, 12f) else 0f
        updateDspConfig(statusNote = null) { cfg ->
            val updated = cfg.eqBands10Db.toMutableList()
            while (updated.size < 10) updated.add(0f)
            updated[bandIndex] = clamped
            cfg.copy(eqPreset = HiResEqPresets.CUSTOM, eqBands10Db = updated)
        }
    }

    fun setBs2bCrossfeed(value: Float) {
        val clamped = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        updateDspConfig(statusNote = null) { it.copy(bs2bCrossfeed = clamped) }
    }

    fun setStereoWidth(value: Float) {
        val clamped = if (value.isFinite()) value.coerceIn(0.5f, 1.5f) else 1.0f
        updateDspConfig(statusNote = null) { it.copy(stereoWidth = clamped) }
    }

    fun setStereoBalance(value: Float) {
        val clamped = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        updateDspConfig(statusNote = null) { it.copy(stereoBalance = clamped) }
    }

    fun setLufsNormalization(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "已开启 ITU-R BS.1770 响度归一化 (-14 LUFS)" else "已关闭响度归一化",
        ) { it.copy(lufsNormalization = enabled) }
    }

    fun setTruePeakLimiter(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "已开启 4× 真峰值防削波限制器" else "已关闭真峰值限制器",
        ) { it.copy(truePeakLimiter = enabled) }
    }

    fun setTpdfDither24Bit(enabled: Boolean) {
        updateDspConfig(
            statusNote = if (enabled) "已开启 24-bit TPDF 三角抖动" else "已关闭 TPDF 抖动",
        ) { it.copy(tpdfDither24Bit = enabled) }
    }

    fun resetDspToReference() {
        liveSpectralTrim = FloatArray(10)
        updateDspConfig(statusNote = "✓ 已恢复默认自适应精强母带 + 杜比空间 + Hi-Fi 调音") { HiResDspConfig() }
    }

    fun refreshAudioOutputDevice(): UsbDacNegotiationResult {
        val rate = _state.value.hiResSpec.sampleRateHz.takeIf { it > 0 } ?: 48_000
        val res = hiResPipeline.refreshOutputRoute(rate, negotiateBitPerfect = true)
        _state.update { it.copy(usbDacStatus = res.statusLabel) }
        recomputeAndApplyAdaptiveMastering(resetSpectral = false)
        return res
    }

    private fun updateDspConfig(statusNote: String?, transform: (HiResDspConfig) -> HiResDspConfig) {
        var nextConfig = _state.value.dspConfig
        _state.update { st ->
            nextConfig = transform(st.dspConfig).normalized()
            st.copy(
                dspConfig = nextConfig,
                videoPictureMode = VideoPictureMode.fromId(nextConfig.videoPictureMode),
                statusMessage = statusNote ?: st.statusMessage,
            )
        }
        hiResPipeline.updateDspConfig(nextConfig)
        val sol = recomputeAndApplyAdaptiveMastering(resetSpectral = false)
        synchronized(playerLock) {
            if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                mediaMasteringRack.apply(sol)
                applyDspToMediaPlayerEffectsLocked(nextConfig)
            }
        }
        persistDspConfig(nextConfig)
    }

    private fun attachMediaPlayerEffectsLocked(mp: MediaPlayer) {
        releaseMediaPlayerEffectsLocked()
        val sessionId = runCatching { mp.audioSessionId }.getOrDefault(0)
        if (sessionId <= 0) return

        val sol = currentMasteringSolution ?: recomputeAndApplyAdaptiveMastering(resetSpectral = false)
        mediaMasteringRack.attach(sessionId, sol, applyInlineEq = true)

        applyDspToMediaPlayerEffectsLocked(_state.value.dspConfig)

        // 3. Hardware Android Visualizer FFT (graceful no-op if RECORD_AUDIO permission is denied)
        val hasRecordPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasRecordPerm) {
            mediaVisualizer = runCatching {
                Visualizer(sessionId).apply {
                    enabled = false
                    captureSize = Visualizer.getCaptureSizeRange()[1].coerceIn(256, 1024)
                    val rate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(1_000)
                    setDataCaptureListener(
                        object : Visualizer.OnDataCaptureListener {
                            override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

                            override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                                if (fft == null || fft.size < 64 || activeBackend != AudioBackend.MEDIA_PLAYER) return
                                publishMediaPlayerFftTelemetry(fft)
                            }
                        },
                        rate,
                        false,
                        true,
                    )
                    enabled = true
                }
            }.getOrNull()
        }
    }

    private fun applyDspToMediaPlayerEffectsLocked(cfg: HiResDspConfig) {
        // Apply 10-band EQ curve onto device Equalizer bands by nearest center frequency
        mediaEqualizer?.let { eq ->
            runCatching {
                val bandCount = eq.numberOfBands.toInt().coerceAtLeast(0)
                val range = eq.bandLevelRange
                val minMb = range.getOrElse(0) { (-1500).toShort() }.toInt()
                val maxMb = range.getOrElse(1) { 1500.toShort() }.toInt()
                val eqFreqsHz = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
                for (b in 0 until bandCount) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                    var nearestIdx = 0
                    var bestDist = Float.MAX_VALUE
                    for (i in eqFreqsHz.indices) {
                        val d = abs(centerHz - eqFreqsHz[i])
                        if (d < bestDist) {
                            bestDist = d
                            nearestIdx = i
                        }
                    }
                    val gainDb = cfg.eqBands10Db.getOrElse(nearestIdx) { 0f }
                    val targetMb = (gainDb * 100f).toInt().coerceIn(minMb, maxMb).toShort()
                    eq.setBandLevel(b.toShort(), targetMb)
                }
                eq.enabled = true
            }
        }
        // Apply LoudnessEnhancer gain when LUFS normalization is active
        mediaLoudness?.let { le ->
            runCatching {
                val targetGainMb = if (cfg.lufsNormalization) 350 else 0
                le.setTargetGain(targetGainMb)
                le.enabled = cfg.lufsNormalization
            }
        }
        // Apply stereo balance, sleep fade, and audio-focus ducking onto active MediaPlayer volume channels
        mediaPlayer?.let { mp ->
            applyMediaPlayerVolumeLocked(mp, currentSleepFadeVolume(), cfg.stereoBalance)
        }
    }

    private fun applyMediaPlayerVolumeLocked(
        mp: MediaPlayer,
        baseVolume: Float = currentSleepFadeVolume(),
        stereoBalance: Float = _state.value.dspConfig.stereoBalance,
    ) {
        val effectiveBase = (baseVolume.coerceIn(0f, 1f) * mediaDuckFactor.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val bal = stereoBalance.coerceIn(-1f, 1f)
        val leftVol = (effectiveBase * if (bal > 0f) (1f - bal) else 1f).coerceIn(0f, 1f)
        val rightVol = (effectiveBase * if (bal < 0f) (1f + bal) else 1f).coerceIn(0f, 1f)
        runCatching { mp.setVolume(leftVol, rightVol) }
    }

    private fun rampMediaDuckFactor(target: Float) {
        mediaDuckRampJob?.cancel()
        val clampedTarget = target.coerceIn(0f, 1f)
        val start = mediaDuckFactor
        if (abs(start - clampedTarget) < 0.01f) {
            mediaDuckFactor = clampedTarget
            synchronized(playerLock) {
                if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                    mediaPlayer?.let { applyMediaPlayerVolumeLocked(it) }
                }
            }
            return
        }
        mediaDuckRampJob = scope.launch {
            val steps = 6
            for (i in 1..steps) {
                val t = i.toFloat() / steps.toFloat()
                mediaDuckFactor = start + (clampedTarget - start) * t
                synchronized(playerLock) {
                    if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                        mediaPlayer?.let { applyMediaPlayerVolumeLocked(it) }
                    }
                }
                if (i < steps) delay(20L)
            }
        }
    }

    private fun buildMusicAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    private fun requestMediaAudioFocus(): Boolean {
        val am = audioManager ?: return true
        synchronized(mediaFocusLock) {
            if (hasMediaAudioFocus) return true
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(buildMusicAudioAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(mediaAudioFocusChangeListener)
                    .build()
                val rc = runCatching { am.requestAudioFocus(req) }
                    .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                if (rc == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    mediaFocusRequest = req
                }
                rc
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    am.requestAudioFocus(
                        mediaAudioFocusChangeListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN,
                    )
                }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            }
            hasMediaAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            return hasMediaAudioFocus
        }
    }

    private fun abandonMediaAudioFocus() {
        mediaDuckRampJob?.cancel()
        mediaDuckRampJob = null
        mediaDuckFactor = 1.0f
        resumeMediaOnFocusGain = false
        val am = audioManager ?: return
        synchronized(mediaFocusLock) {
            val req = mediaFocusRequest
            mediaFocusRequest = null
            val hadFocus = hasMediaAudioFocus || req != null
            hasMediaAudioFocus = false
            if (!hadFocus) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (req != null) {
                    runCatching { am.abandonAudioFocusRequest(req) }
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.abandonAudioFocus(mediaAudioFocusChangeListener) }
            }
        }
    }

    private fun publishMediaPlayerFftTelemetry(fft: ByteArray) {
        val bins = FloatArray(32)
        val numComplex = (fft.size / 2).coerceAtLeast(32)
        var energySum = 0f
        var maxPeak = 0f
        for (i in 0 until 32) {
            val start = ((i * numComplex) / 32).coerceIn(1, numComplex - 1)
            val end = (((i + 1) * numComplex) / 32).coerceIn(start + 1, numComplex)
            var bandMax = 0f
            for (k in start until end) {
                val re = fft[2 * k].toFloat()
                val im = fft[2 * k + 1].toFloat()
                val mag = hypot(re.toDouble(), im.toDouble()).toFloat()
                if (mag > bandMax) bandMax = mag
            }
            // Convert raw FFT byte magnitude (~0..180) into smooth 0..1 visual amplitude
            val norm = (log10(1.0 + bandMax.toDouble() * 1.4) / log10(180.0)).toFloat().coerceIn(0f, 1f)
            bins[i] = norm
            energySum += norm
            if (norm > maxPeak) maxPeak = norm
        }
        val avgEnergy = (energySum / 32f).coerceIn(0f, 1f)
        val estLufs = if (avgEnergy > 0.005f) (-44f + avgEnergy * 32f).coerceIn(-60f, -6f) else -70f
        val snap = AudioDspTelemetrySnapshot(
            peakL = maxPeak,
            peakR = maxPeak,
            lufsMomentary = estLufs,
            limiterGrDb = 0f,
            dynamicRangeDb = if (maxPeak > 0.05f) (12f * (1f - avgEnergy * 0.5f)).coerceIn(3f, 18f) else 0f,
            spectrumBins32 = bins.toList(),
            isActive = true,
        )
        _state.update { st ->
            if (activeBackend == AudioBackend.MEDIA_PLAYER && st.isAudioPlaying) st.copy(dspTelemetry = snap) else st
        }
        maybeUpdateLiveSpectralAdaptation(snap.spectrumBins32)
    }

    private fun releaseMediaPlayerEffectsLocked() {
        mediaMasteringRack.release()
        runCatching {
            mediaVisualizer?.enabled = false
            mediaVisualizer?.release()
        }
        mediaVisualizer = null
        runCatching {
            mediaLoudness?.enabled = false
            mediaLoudness?.release()
        }
        mediaLoudness = null
        runCatching {
            mediaEqualizer?.enabled = false
            mediaEqualizer?.release()
        }
        mediaEqualizer = null
        if (activeBackend != AudioBackend.HIRES_PIPELINE) {
            _state.update { st ->
                if (st.dspTelemetry.isActive) st.copy(dspTelemetry = AudioDspTelemetrySnapshot()) else st
            }
        }
    }

    private fun loadPersistedDspConfig(): HiResDspConfig = runCatching {
        val preset = dspPrefs.getString(KEY_DSP_PRESET, HiResEqPresets.ADAPTIVE_MASTER) ?: HiResEqPresets.ADAPTIVE_MASTER
        val bandsRaw = dspPrefs.getString(KEY_DSP_BANDS, null)
        val bands = if (!bandsRaw.isNullOrBlank()) {
            val parts = bandsRaw.split(',').mapNotNull { it.trim().toFloatOrNull() }
            if (parts.size == 10) parts else HiResEqPresets.gainsForPreset(preset)
        } else {
            HiResEqPresets.gainsForPreset(preset)
        }
        HiResDspConfig(
            eqPreset = preset,
            eqBands10Db = bands,
            bs2bCrossfeed = dspPrefs.getFloat(KEY_DSP_CROSSFEED, 0.28f),
            stereoWidth = dspPrefs.getFloat(KEY_DSP_WIDTH, 1.18f),
            stereoBalance = dspPrefs.getFloat(KEY_DSP_BALANCE, 0f),
            lufsNormalization = dspPrefs.getBoolean(KEY_DSP_LUFS_NORM, true),
            truePeakLimiter = dspPrefs.getBoolean(KEY_DSP_LIMITER, true),
            tpdfDither24Bit = dspPrefs.getBoolean(KEY_DSP_DITHER, true),
            adaptiveAutoTune = dspPrefs.getBoolean(KEY_DSP_ADAPTIVE, true),
            dolbySpatialEnabled = dspPrefs.getBoolean(KEY_DSP_DOLBY, true),
            hifiPureEnabled = dspPrefs.getBoolean(KEY_DSP_HIFI, true),
            ultraMasterEnabled = dspPrefs.getBoolean(KEY_DSP_ULTRA, true),
            videoPictureMode = dspPrefs.getString(KEY_VIDEO_PICTURE_MODE, VideoPictureMode.ADAPTIVE_ULTRA.id)
                ?: VideoPictureMode.ADAPTIVE_ULTRA.id,
        ).normalized()
    }.getOrDefault(HiResDspConfig())

    private fun persistDspConfig(cfg: HiResDspConfig) {
        runCatching {
            val bandsCsv = cfg.eqBands10Db.joinToString(",") {
                String.format(Locale.ROOT, "%.2f", it)
            }
            dspPrefs.edit()
                .putString(KEY_DSP_PRESET, cfg.eqPreset)
                .putString(KEY_DSP_BANDS, bandsCsv)
                .putFloat(KEY_DSP_CROSSFEED, cfg.bs2bCrossfeed)
                .putFloat(KEY_DSP_WIDTH, cfg.stereoWidth)
                .putFloat(KEY_DSP_BALANCE, cfg.stereoBalance)
                .putBoolean(KEY_DSP_LUFS_NORM, cfg.lufsNormalization)
                .putBoolean(KEY_DSP_LIMITER, cfg.truePeakLimiter)
                .putBoolean(KEY_DSP_DITHER, cfg.tpdfDither24Bit)
                .putBoolean(KEY_DSP_ADAPTIVE, cfg.adaptiveAutoTune)
                .putBoolean(KEY_DSP_DOLBY, cfg.dolbySpatialEnabled)
                .putBoolean(KEY_DSP_HIFI, cfg.hifiPureEnabled)
                .putBoolean(KEY_DSP_ULTRA, cfg.ultraMasterEnabled)
                .putString(KEY_VIDEO_PICTURE_MODE, cfg.videoPictureMode)
                .apply()
        }
    }

    // ==================== Audio Player (Hi-Res 32-bit Float Pipeline + MediaPlayer Fallback) ====================

    fun playAudio(item: OpenMediaItem) {
        val isLocalSource = item.isLocal ||
            item.uri.startsWith("content://", ignoreCase = true) ||
            item.uri.startsWith("file://", ignoreCase = true) ||
            item.uri.startsWith("/")

        // Validate remote URL BEFORE incrementing playbackGeneration or stopping UI state
        // so an invalid URL never desynchronizes playback state from an active prior player.
        if (!isLocalSource) {
            val blocked = validatePublicHttpUrl(item.uri)
            if (blocked != null) {
                _state.update { it.copy(statusMessage = blocked) }
                return
            }
        }

        saveCurrentPositionSnapshot()
        val gen = playbackGeneration.incrementAndGet()
        recomputeAndApplyAdaptiveMastering(trackItem = item, resetSpectral = true)

        cancelTicker()
        _state.update {
            it.copy(
                currentAudio = item,
                isAudioPlaying = false,
                audioPositionMs = 0L,
                audioDurationMs = 0L,
                hiResSpec = if (isLocalSource) {
                    it.hiResSpec.copy(outputPipelineLabel = "正在初始化 32-bit Float Hi-Res 解码管线…")
                } else {
                    SolHiResAudioPipeline.inferStreamSpec(item)
                },
                statusMessage = "正在缓冲「${item.title}」…",
            )
        }

        scope.launch {
            if (playbackGeneration.get() != gen) return@launch
            // Explicitly stop/release any active prior player BEFORE async DNS check so old audio
            // can never continue playing behind a stopped/switching UI if DNS validation fails.
            releaseCurrentPlayerLocked()
            if (playbackGeneration.get() != gen) return@launch

            var effectiveItem = item
            if (!isLocalSource) {
                val (resolvedUrl, blockErr) = resolveValidatedRemoteMediaUrl(item.uri)
                if (blockErr != null || resolvedUrl.isNullOrBlank()) {
                    if (playbackGeneration.get() == gen) {
                        _state.update {
                            it.copy(
                                isAudioPlaying = false,
                                statusMessage = blockErr ?: "SSRF 安全策略已拦截该音频地址",
                            )
                        }
                    }
                    return@launch
                }
                if (resolvedUrl != item.uri) {
                    effectiveItem = item.copy(uri = resolvedUrl)
                }
            }

            if (playbackGeneration.get() != gen) return@launch

            if (isLocalSource) {
                startLocalHiResAudio(effectiveItem, gen)
            } else {
                startMediaPlayerAudio(effectiveItem, gen)
            }
        }
    }

    private fun startLocalHiResAudio(item: OpenMediaItem, gen: Long) {
        val savedPosMs = getResumePositionMs(item.uri)
        val resumeHintMs = if (savedPosMs > RESUME_MIN_MS) savedPosMs else 0L
        synchronized(playerLock) {
            if (playbackGeneration.get() != gen) return
            activeBackend = AudioBackend.HIRES_PIPELINE
        }

        hiResPipeline.playLocal(
            uriString = item.uri,
            config = _state.value.dspConfig,
            speed = _state.value.playbackSpeed,
            volume = currentSleepFadeVolume(),
            startPositionMs = resumeHintMs,
            onSpecReady = { spec, durMs, dacStatus ->
                if (playbackGeneration.get() != gen) return@playLocal
                recomputeAndApplyAdaptiveMastering(
                    trackItem = item,
                    codecName = spec.codecName,
                    sampleRateHz = spec.sampleRateHz,
                    bitrateKbps = spec.bitrateKbps,
                    resetSpectral = false,
                )
                val actualRestore = if (
                    durMs > RESUME_MIN_MS + RESUME_TAIL_MARGIN_MS &&
                    resumeHintMs > RESUME_MIN_MS &&
                    resumeHintMs < durMs - RESUME_TAIL_MARGIN_MS
                ) {
                    resumeHintMs
                } else {
                    0L
                }
                _state.update { st ->
                    st.copy(
                        currentAudio = item,
                        isAudioPlaying = hiResPipeline.isPlaying(),
                        audioDurationMs = durMs,
                        audioPositionMs = if (st.audioPositionMs > 0L) st.audioPositionMs else actualRestore,
                        hiResSpec = spec,
                        usbDacStatus = dacStatus,
                        statusMessage = if (actualRestore > 0L) {
                            "已续播「${item.title}」（从 ${formatPositionShort(actualRestore)} 继续）"
                        } else {
                            "Hi-Res 直出：${item.title}"
                        },
                    )
                }
            },
            onPosition = { posMs, durMs ->
                if (playbackGeneration.get() != gen) return@playLocal
                _state.update { st ->
                    st.copy(
                        audioPositionMs = posMs,
                        audioDurationMs = if (durMs > 0L) durMs else st.audioDurationMs,
                    )
                }
                val now = System.currentTimeMillis()
                if (durMs > RESUME_MIN_MS + RESUME_TAIL_MARGIN_MS && now - lastResumePersistMs >= 3_000L) {
                    lastResumePersistMs = now
                    recordResumePosition(item.uri, posMs, durMs)
                }
            },
            onCompleted = {
                if (playbackGeneration.get() != gen) return@playLocal
                handleAudioCompletionUnified(item, mp = null, gen = gen)
            },
            onFallbackNeeded = { _ ->
                if (playbackGeneration.get() != gen) return@playLocal
                scope.launch {
                    if (playbackGeneration.get() != gen) return@launch
                    releaseCurrentPlayerLocked()
                    startMediaPlayerAudio(item, gen)
                }
            },
            onPlaybackStateChanged = { playing, statusHint ->
                if (playbackGeneration.get() != gen) return@playLocal
                _state.update { st ->
                    st.copy(
                        isAudioPlaying = playing,
                        statusMessage = statusHint ?: st.statusMessage,
                    )
                }
            },
        )
    }

    private fun startMediaPlayerAudio(item: OpenMediaItem, gen: Long) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(buildMusicAudioAttributes())
            val rawUri = item.uri.trim()
            when {
                rawUri.startsWith("/") -> {
                    val file = File(rawUri)
                    if (!file.isFile) {
                        throw java.io.FileNotFoundException("本地音频文件不存在：$rawUri")
                    }
                    runCatching {
                        FileInputStream(file).use { fis -> player.setDataSource(fis.fd) }
                    }.onFailure {
                        player.setDataSource(appContext, Uri.fromFile(file))
                    }
                }
                rawUri.startsWith("file://", ignoreCase = true) -> {
                    val parsedUri = Uri.parse(rawUri)
                    val path = parsedUri.path
                    val file = if (!path.isNullOrBlank()) File(path) else null
                    if (file != null && file.isFile) {
                        runCatching {
                            FileInputStream(file).use { fis -> player.setDataSource(fis.fd) }
                        }.onFailure {
                            player.setDataSource(appContext, Uri.fromFile(file))
                        }
                    } else {
                        player.setDataSource(appContext, parsedUri)
                    }
                }
                rawUri.startsWith("content://", ignoreCase = true) -> {
                    val parsedUri = Uri.parse(rawUri)
                    val opened = runCatching {
                        appContext.contentResolver.openFileDescriptor(parsedUri, "r")?.use { pfd ->
                            player.setDataSource(pfd.fileDescriptor)
                            true
                        } ?: false
                    }.getOrDefault(false)
                    if (!opened) {
                        player.setDataSource(appContext, parsedUri)
                    }
                }
                item.isLocal -> {
                    val file = File(rawUri)
                    if (file.isFile) {
                        FileInputStream(file).use { fis -> player.setDataSource(fis.fd) }
                    } else {
                        player.setDataSource(appContext, Uri.parse(rawUri))
                    }
                }
                else -> {
                    val blocked = validatePublicHttpUrl(rawUri)
                    if (blocked != null) {
                        throw SecurityException(blocked)
                    }
                    player.setDataSource(appContext, Uri.parse(rawUri), mapOf("User-Agent" to MEDIA_USER_AGENT))
                }
            }

            player.setOnPreparedListener { mp ->
                if (playbackGeneration.get() != gen) {
                    safeRelease(mp)
                    return@setOnPreparedListener
                }
                val speed = _state.value.playbackSpeed
                val durMs = runCatching { mp.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                val savedPosMs = getResumePositionMs(item.uri)
                val restorePosMs = if (
                    durMs > RESUME_MIN_MS + RESUME_TAIL_MARGIN_MS &&
                    savedPosMs > RESUME_MIN_MS &&
                    savedPosMs < durMs - RESUME_TAIL_MARGIN_MS
                ) {
                    savedPosMs
                } else {
                    0L
                }
                val targetVol = currentSleepFadeVolume()
                mediaDuckRampJob?.cancel()
                mediaDuckFactor = 1.0f
                resumeMediaOnFocusGain = false
                val focusGranted = requestMediaAudioFocus()
                var started = false
                var stale = false
                var shouldAbandonStaleFocus = false
                synchronized(playerLock) {
                    if (playbackGeneration.get() != gen || mediaPlayer !== mp) {
                        stale = true
                        shouldAbandonStaleFocus = focusGranted && activeBackend != AudioBackend.MEDIA_PLAYER
                    } else {
                        if (restorePosMs > 0L) {
                            runCatching { mp.seekTo(restorePosMs.toInt()) }
                        }
                        applyMediaPlayerVolumeLocked(mp, targetVol)
                        if (focusGranted) {
                            applySpeedLocked(mp, speed, shouldBePlaying = true)
                            runCatching { mp.start() }
                            attachMediaPlayerEffectsLocked(mp)
                            started = true
                        } else {
                            applySpeedLocked(mp, speed, shouldBePlaying = false)
                        }
                    }
                }
                if (stale) {
                    if (shouldAbandonStaleFocus) abandonMediaAudioFocus()
                    return@setOnPreparedListener
                }
                _state.update {
                    it.copy(
                        currentAudio = item,
                        isAudioPlaying = started,
                        audioPositionMs = restorePosMs,
                        audioDurationMs = durMs,
                        hiResSpec = SolHiResAudioPipeline.inferStreamSpec(item),
                        statusMessage = when {
                            !started -> "音频焦点被占用，已就绪待播放：${item.title}"
                            restorePosMs > 0L -> "已续播「${item.title}」（从 ${formatPositionShort(restorePosMs)} 继续）"
                            else -> "正在播放：${item.title}"
                        },
                    )
                }
                if (started) {
                    startTicker(gen)
                }
            }

            player.setOnCompletionListener { mp ->
                if (playbackGeneration.get() != gen) return@setOnCompletionListener
                handleAudioCompletionUnified(item, mp, gen)
            }

            player.setOnErrorListener { mp, what, extra ->
                if (playbackGeneration.get() != gen) {
                    safeRelease(mp)
                    return@setOnErrorListener true
                }
                cancelTicker()
                var abandoned = false
                synchronized(playerLock) {
                    if (mediaPlayer === mp) {
                        releaseMediaPlayerEffectsLocked()
                        mediaPlayer = null
                        if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                            activeBackend = AudioBackend.NONE
                            abandoned = true
                        }
                    }
                }
                if (abandoned) abandonMediaAudioFocus()
                safeRelease(mp)
                val friendly = formatMediaError(item.uri, what, extra)
                _state.update {
                    it.copy(
                        isAudioPlaying = false,
                        statusMessage = friendly,
                    )
                }
                true
            }

            synchronized(playerLock) {
                if (playbackGeneration.get() != gen) {
                    safeRelease(player)
                    return
                }
                mediaPlayer = player
                activeBackend = AudioBackend.MEDIA_PLAYER
            }
            player.prepareAsync()
        } catch (t: Throwable) {
            safeRelease(player)
            var abandoned = false
            synchronized(playerLock) {
                if (mediaPlayer === player) {
                    mediaPlayer = null
                    if (activeBackend == AudioBackend.MEDIA_PLAYER) {
                        activeBackend = AudioBackend.NONE
                        abandoned = true
                    }
                }
            }
            if (abandoned) abandonMediaAudioFocus()
            if (playbackGeneration.get() == gen) {
                val hint = if (item.uri.startsWith("http://", ignoreCase = true)) {
                    "无法打开明文 HTTP 音频（系统安全策略优先 HTTPS）：${t.message ?: "请更换 HTTPS 源"}"
                } else {
                    "无法加载「${item.title}」：${t.message?.take(60) ?: "请检查网络或文件权限"}"
                }
                _state.update { it.copy(isAudioPlaying = false, statusMessage = hint) }
            }
        }
    }

    fun togglePlayPause() {
        val current = _state.value
        val backend = activeBackend

        if (backend == AudioBackend.HIRES_PIPELINE && hiResPipeline.hasActiveSession()) {
            if (hiResPipeline.isPlaying()) {
                val curPos = hiResPipeline.pause()
                val curDur = hiResPipeline.currentDurationMs().takeIf { it > 0L } ?: current.audioDurationMs
                _state.update {
                    it.copy(
                        isAudioPlaying = false,
                        audioPositionMs = curPos.coerceAtLeast(0L),
                        statusMessage = "已暂停：${it.currentAudio?.title.orEmpty()}",
                    )
                }
                current.currentAudio?.uri?.let { uri -> recordResumePosition(uri, curPos, curDur) }
            } else {
                hiResPipeline.setPlaybackSpeed(current.playbackSpeed)
                hiResPipeline.setVolume(currentSleepFadeVolume())
                val ok = hiResPipeline.resume()
                if (ok) {
                    _state.update {
                        it.copy(
                            isAudioPlaying = true,
                            statusMessage = "继续播放：${it.currentAudio?.title.orEmpty()}",
                        )
                    }
                } else if (hiResPipeline.hasActiveSession()) {
                    _state.update {
                        it.copy(
                            isAudioPlaying = false,
                            statusMessage = "音频焦点被其他应用占用，暂时无法恢复播放",
                        )
                    }
                } else {
                    current.currentAudio?.let { playAudio(it) }
                }
            }
            return
        }

        val activePlayer = synchronized(playerLock) { mediaPlayer }
        if (activePlayer == null) {
            val target = current.currentAudio ?: current.audioLibrary.firstOrNull()
            if (target != null) {
                playAudio(target)
            } else {
                _state.update { it.copy(statusMessage = "曲库暂无音乐，可扫描本机无损曲库或导入音频") }
            }
            return
        }

        var restartTarget: OpenMediaItem? = null
        var pausedSnapshot: Triple<String, Long, Long>? = null
        var shouldAbandonFocus = false
        val gen = playbackGeneration.get()
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return
            val playingNow = runCatching { mp.isPlaying }.getOrDefault(false)
            if (playingNow) {
                val curUri = _state.value.currentAudio?.uri
                val curPos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.audioPositionMs)
                val curDur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.audioDurationMs)
                if (!curUri.isNullOrBlank()) {
                    pausedSnapshot = Triple(curUri, curPos, curDur)
                }
                runCatching { mp.pause() }
                runCatching { mediaVisualizer?.enabled = false }
                cancelTicker()
                shouldAbandonFocus = true
                _state.update {
                    it.copy(
                        isAudioPlaying = false,
                        audioPositionMs = curPos.coerceAtLeast(0L),
                        dspTelemetry = AudioDspTelemetrySnapshot(),
                        statusMessage = "已暂停：${it.currentAudio?.title.orEmpty()}",
                    )
                }
            } else {
                mediaDuckRampJob?.cancel()
                mediaDuckFactor = 1.0f
                resumeMediaOnFocusGain = false
                if (!requestMediaAudioFocus()) {
                    _state.update {
                        it.copy(
                            isAudioPlaying = false,
                            statusMessage = "音频焦点被其他应用占用，暂时无法恢复播放",
                        )
                    }
                    return
                }
                val vol = currentSleepFadeVolume()
                val ok = runCatching {
                    applySpeedLocked(mp, _state.value.playbackSpeed, shouldBePlaying = true)
                    applyMediaPlayerVolumeLocked(mp, vol)
                    mp.start()
                    applyDspToMediaPlayerEffectsLocked(_state.value.dspConfig)
                    runCatching { mediaVisualizer?.enabled = true }
                    true
                }.getOrDefault(false)
                if (ok) {
                    _state.update {
                        it.copy(
                            isAudioPlaying = true,
                            statusMessage = "继续播放：${it.currentAudio?.title.orEmpty()}",
                        )
                    }
                    startTicker(gen)
                } else {
                    shouldAbandonFocus = true
                    restartTarget = _state.value.currentAudio
                }
            }
        }
        if (shouldAbandonFocus) abandonMediaAudioFocus()
        pausedSnapshot?.let { (u, p, d) -> recordResumePosition(u, p, d) }
        restartTarget?.let { playAudio(it) }
    }

    fun pauseAudioIfPlaying() {
        if (activeBackend == AudioBackend.HIRES_PIPELINE && hiResPipeline.hasActiveSession()) {
            val wasPlaying = hiResPipeline.isPlaying()
            val cur = _state.value
            val curPos = hiResPipeline.pause()
            if (wasPlaying) {
                val curDur = hiResPipeline.currentDurationMs().takeIf { it > 0L } ?: cur.audioDurationMs
                _state.update {
                    it.copy(
                        isAudioPlaying = false,
                        audioPositionMs = curPos.coerceAtLeast(0L),
                        statusMessage = "已暂停：${it.currentAudio?.title.orEmpty()}",
                    )
                }
                cur.currentAudio?.uri?.let { uri -> recordResumePosition(uri, curPos, curDur) }
            }
            return
        }

        var pausedSnapshot: Triple<String, Long, Long>? = null
        var shouldAbandonFocus = false
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp == null) {
                if (hasMediaAudioFocus || resumeMediaOnFocusGain) shouldAbandonFocus = true
            } else if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                val curUri = _state.value.currentAudio?.uri
                val curPos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.audioPositionMs)
                val curDur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.audioDurationMs)
                if (!curUri.isNullOrBlank()) {
                    pausedSnapshot = Triple(curUri, curPos, curDur)
                }
                runCatching { mp.pause() }
                runCatching { mediaVisualizer?.enabled = false }
                cancelTicker()
                shouldAbandonFocus = true
                _state.update {
                    it.copy(
                        isAudioPlaying = false,
                        audioPositionMs = curPos.coerceAtLeast(0L),
                        dspTelemetry = AudioDspTelemetrySnapshot(),
                        statusMessage = "已暂停：${it.currentAudio?.title.orEmpty()}",
                    )
                }
            } else if (hasMediaAudioFocus || resumeMediaOnFocusGain) {
                shouldAbandonFocus = true
            }
        }
        if (shouldAbandonFocus) abandonMediaAudioFocus()
        pausedSnapshot?.let { (u, p, d) -> recordResumePosition(u, p, d) }
    }

    fun nextAudio() {
        val cur = _state.value
        val list = cur.audioLibrary
        if (list.isEmpty()) {
            _state.update { it.copy(statusMessage = "曲库为空，暂无下一首") }
            return
        }
        val currentIdx = list.indexOfFirst { it.id == cur.currentAudio?.id }
        val nextItem = when {
            list.size == 1 -> list.first()
            cur.repeatMode == RepeatMode.SHUFFLE -> pickRandomOther(list, currentIdx)
            currentIdx < 0 -> list.first()
            else -> list[(currentIdx + 1) % list.size]
        }
        playAudio(nextItem)
    }

    fun prevAudio() {
        val cur = _state.value
        val list = cur.audioLibrary
        if (list.isEmpty()) {
            _state.update { it.copy(statusMessage = "曲库为空，暂无上一首") }
            return
        }
        if (cur.audioDurationMs > 0L && cur.audioPositionMs > 3_500L) {
            seekAudio(0L)
            return
        }
        val currentIdx = list.indexOfFirst { it.id == cur.currentAudio?.id }
        val prevItem = when {
            list.size == 1 -> list.first()
            cur.repeatMode == RepeatMode.SHUFFLE -> pickRandomOther(list, currentIdx)
            currentIdx <= 0 -> list.last()
            else -> list[currentIdx - 1]
        }
        playAudio(prevItem)
    }

    fun seekAudio(ms: Long) {
        val cur = _state.value
        val duration = cur.audioDurationMs
        val target = if (duration > 0L) ms.coerceIn(0L, duration) else ms.coerceAtLeast(0L)
        if (activeBackend == AudioBackend.HIRES_PIPELINE && hiResPipeline.hasActiveSession()) {
            hiResPipeline.seekTo(target)
        } else {
            synchronized(playerLock) {
                val mp = mediaPlayer ?: return
                runCatching { mp.seekTo(target.toInt()) }
            }
        }
        _state.update { it.copy(audioPositionMs = target) }
        cur.currentAudio?.uri?.let { uri -> recordResumePosition(uri, target, duration) }
    }

    /**
     * Adjusts playback speed (`0.75x / 1.0x / 1.25x / 1.5x / 2.0x`, safely clamped to `0.5f..2.5f`)
     * seamlessly across both the 32-bit Float Hi-Res `AudioTrack` pipeline and `MediaPlayer`.
     */
    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.5f)
        hiResPipeline.setPlaybackSpeed(clamped)
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                applySpeedLocked(mp, clamped, shouldBePlaying = playing)
            }
        }
        _state.update {
            it.copy(
                playbackSpeed = clamped,
                statusMessage = "倍速已切换为 ${formatSpeedText(clamped)}",
            )
        }
    }

    fun setSpeed(speed: Float) {
        setPlaybackSpeed(speed)
    }

    fun cycleRepeatMode() {
        val next = when (_state.value.repeatMode) {
            RepeatMode.LIST -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.SHUFFLE
            RepeatMode.SHUFFLE -> RepeatMode.LIST
        }
        val label = when (next) {
            RepeatMode.LIST -> "列表循环"
            RepeatMode.ONE -> "单曲循环"
            RepeatMode.SHUFFLE -> "随机播放"
        }
        _state.update { it.copy(repeatMode = next, statusMessage = "播放模式：$label") }
    }

    /**
     * Starts a gentle sleep timer (`15 / 30 / 60 min`, or any positive minutes) that counts down
     * live in [OpenMediaState.sleepRemainingSec] and smoothly fades volume down over the final
     * 10 seconds before pausing cleanly across both Hi-Res `AudioTrack` and `MediaPlayer`.
     */
    fun startSleepTimer(minutes: Int) {
        if (minutes <= 0) {
            cancelSleepTimer()
            return
        }
        val safeMinutes = minutes.coerceIn(1, 360)
        sleepTimerJob?.cancel()
        sleepTimerJob = null

        val endsAt = System.currentTimeMillis() + safeMinutes * 60_000L
        val totalSec = safeMinutes * 60
        hiResPipeline.setVolume(1.0f)
        synchronized(playerLock) {
            mediaPlayer?.let { mp -> applyMediaPlayerVolumeLocked(mp, 1.0f) }
        }
        _state.update {
            it.copy(
                sleepTimerEndsAtMs = endsAt,
                sleepRemainingSec = totalSec,
                statusMessage = "已开启睡眠定时：${safeMinutes} 分钟后柔和淡出并暂停",
            )
        }

        sleepTimerJob = scope.launch {
            while (isActive) {
                val remainMs = endsAt - System.currentTimeMillis()
                if (remainMs <= 0L) {
                    saveCurrentPositionSnapshot()
                    if (activeBackend == AudioBackend.HIRES_PIPELINE && hiResPipeline.hasActiveSession()) {
                        hiResPipeline.setVolume(0f)
                        hiResPipeline.pause()
                        hiResPipeline.setVolume(1.0f)
                    }
                    synchronized(playerLock) {
                        val mp = mediaPlayer
                        if (mp != null) {
                            runCatching { mp.setVolume(0f, 0f) }
                            runCatching { if (mp.isPlaying) mp.pause() }
                            // Restore volume to full on the paused player so later manual resume plays normally
                            applyMediaPlayerVolumeLocked(mp, 1.0f)
                        }
                    }
                    abandonMediaAudioFocus()
                    cancelTicker()
                    _state.update {
                        it.copy(
                            isAudioPlaying = false,
                            sleepTimerEndsAtMs = 0L,
                            sleepRemainingSec = 0,
                            statusMessage = "睡眠定时已到，已柔和淡出并暂停播放",
                        )
                    }
                    break
                }

                val remainSec = ((remainMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
                if (remainMs <= SLEEP_FADE_OUT_MS) {
                    val ratio = (remainMs.toFloat() / SLEEP_FADE_OUT_MS.toFloat()).coerceIn(0f, 1f)
                    val fadeVol = (ratio * 0.65f + ratio * ratio * 0.35f).coerceIn(0.02f, 1.0f)
                    hiResPipeline.setVolume(fadeVol)
                    synchronized(playerLock) {
                        mediaPlayer?.let { mp -> applyMediaPlayerVolumeLocked(mp, fadeVol) }
                    }
                }

                if (_state.value.sleepRemainingSec != remainSec) {
                    _state.update { st ->
                        if (st.sleepTimerEndsAtMs == endsAt) st.copy(sleepRemainingSec = remainSec) else st
                    }
                }
                delay(if (remainMs <= SLEEP_FADE_OUT_MS) 200L else 1_000L)
            }
        }
    }

    /** Cancels any active sleep timer and immediately restores full audio volume. */
    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        hiResPipeline.setVolume(1.0f)
        synchronized(playerLock) {
            mediaPlayer?.let { mp -> applyMediaPlayerVolumeLocked(mp, 1.0f) }
        }
        _state.update {
            it.copy(
                sleepTimerEndsAtMs = 0L,
                sleepRemainingSec = 0,
                statusMessage = "已取消睡眠定时",
            )
        }
    }

    fun setSleepTimerMinutes(minutes: Int) {
        if (minutes <= 0) cancelSleepTimer() else startSleepTimer(minutes)
    }

    fun stopAudio() {
        stopAudioWithMessage("已停止播放")
    }

    fun release() {
        stopAudio()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) {
                runCatching { hiResPipeline.release() }
            }
        } else {
            hiResPipeline.release()
        }
        abandonMediaAudioFocus()
    }

    private fun stopAudioWithMessage(message: String) {
        saveCurrentPositionSnapshot()
        playbackGeneration.incrementAndGet()
        cancelTicker()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        releaseCurrentPlayerLocked()
        _state.update {
            it.copy(
                isAudioPlaying = false,
                audioPositionMs = 0L,
                sleepTimerEndsAtMs = 0L,
                sleepRemainingSec = 0,
                statusMessage = message,
            )
        }
    }

    private fun handleAudioCompletionUnified(finishedItem: OpenMediaItem, mp: MediaPlayer?, gen: Long) {
        cancelTicker()
        // Track finished cleanly — clear its saved resume bookmark so replay starts from 00:00
        clearResumePosition(finishedItem.uri)
        val cur = _state.value
        val sleepEnd = cur.sleepTimerEndsAtMs
        if (sleepEnd > 0L && System.currentTimeMillis() >= sleepEnd) {
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            abandonMediaAudioFocus()
            _state.update {
                it.copy(
                    isAudioPlaying = false,
                    audioPositionMs = 0L,
                    sleepTimerEndsAtMs = 0L,
                    sleepRemainingSec = 0,
                    statusMessage = "睡眠定时已到，已柔和暂停播放",
                )
            }
            return
        }

        when (cur.repeatMode) {
            RepeatMode.ONE -> {
                if (mp != null && cur.audioDurationMs > 0L) {
                    val focusOk = requestMediaAudioFocus()
                    val restarted = if (focusOk) {
                        synchronized(playerLock) {
                            if (playbackGeneration.get() != gen || mediaPlayer !== mp) return@synchronized false
                            runCatching {
                                val vol = currentSleepFadeVolume()
                                applyMediaPlayerVolumeLocked(mp, vol)
                                mp.seekTo(0)
                                mp.start()
                                true
                            }.getOrDefault(false)
                        }
                    } else {
                        false
                    }
                    if (restarted) {
                        _state.update {
                            it.copy(
                                isAudioPlaying = true,
                                audioPositionMs = 0L,
                                statusMessage = "单曲循环：${finishedItem.title}",
                            )
                        }
                        startTicker(gen)
                        return
                    }
                    if (!focusOk) {
                        _state.update { it.copy(isAudioPlaying = false, statusMessage = "音频焦点被占用，已暂停") }
                        return
                    }
                }
                playAudio(finishedItem)
            }

            RepeatMode.SHUFFLE -> {
                val list = cur.audioLibrary
                if (list.isEmpty()) {
                    abandonMediaAudioFocus()
                    _state.update { it.copy(isAudioPlaying = false, statusMessage = "播放完毕") }
                } else {
                    val idx = list.indexOfFirst { it.id == finishedItem.id }
                    playAudio(pickRandomOther(list, idx))
                }
            }

            RepeatMode.LIST -> {
                val list = cur.audioLibrary
                if (list.isEmpty()) {
                    abandonMediaAudioFocus()
                    _state.update { it.copy(isAudioPlaying = false, statusMessage = "播放完毕") }
                } else {
                    val idx = list.indexOfFirst { it.id == finishedItem.id }
                    val next = if (idx < 0) list.first() else list[(idx + 1) % list.size]
                    playAudio(next)
                }
            }
        }
    }

    private fun startTicker(gen: Long) {
        cancelTicker()
        tickerJob = scope.launch {
            while (isActive && playbackGeneration.get() == gen) {
                delay(500L)
                if (playbackGeneration.get() != gen) break

                var pos = -1L
                var dur = -1L
                var stillPlaying = false
                synchronized(playerLock) {
                    val mp = mediaPlayer
                    if (mp != null) {
                        stillPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                        if (stillPlaying) {
                            pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
                            dur = runCatching { mp.duration.toLong() }.getOrDefault(-1L)
                        }
                    }
                }
                if (!stillPlaying) {
                    if (_state.value.isAudioPlaying) {
                        _state.update { it.copy(isAudioPlaying = false) }
                    }
                    break
                }
                if (pos >= 0L) {
                    _state.update { st ->
                        st.copy(
                            audioPositionMs = pos,
                            audioDurationMs = if (dur > 0L) dur else st.audioDurationMs,
                        )
                    }
                    val now = System.currentTimeMillis()
                    if (dur > RESUME_MIN_MS + RESUME_TAIL_MARGIN_MS && now - lastResumePersistMs >= 3_000L) {
                        lastResumePersistMs = now
                        _state.value.currentAudio?.uri?.let { uri ->
                            recordResumePosition(uri, pos, dur)
                        }
                    }
                }
            }
        }
    }

    private fun cancelTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun currentSleepFadeVolume(): Float {
        val endsAt = _state.value.sleepTimerEndsAtMs
        if (endsAt <= 0L) return 1.0f
        val remainMs = endsAt - System.currentTimeMillis()
        if (remainMs <= 0L) return 0f
        if (remainMs >= SLEEP_FADE_OUT_MS) return 1.0f
        val ratio = (remainMs.toFloat() / SLEEP_FADE_OUT_MS.toFloat()).coerceIn(0f, 1f)
        return (ratio * 0.65f + ratio * ratio * 0.35f).coerceIn(0.02f, 1.0f)
    }

    private fun applySpeedLocked(mp: MediaPlayer, speed: Float, shouldBePlaying: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val params = runCatching { mp.playbackParams }.getOrNull() ?: PlaybackParams()
            params.speed = speed
            mp.playbackParams = params
            // Guard against Android ROMs that auto-resume MediaPlayer when playbackParams is mutated while paused
            if (!shouldBePlaying && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    // ==================== Resume Position Memory (SharedPreferences) ====================

    fun getResumePositionMs(uri: String): Long {
        if (uri.isBlank()) return 0L
        return runCatching { resumePrefs.getLong(resumePrefKey(uri), 0L) }.getOrDefault(0L).coerceAtLeast(0L)
    }

    private fun saveCurrentPositionSnapshot() {
        val st = _state.value
        val uri = st.currentAudio?.uri ?: return
        var pos = st.audioPositionMs
        var dur = st.audioDurationMs
        if (activeBackend == AudioBackend.HIRES_PIPELINE && hiResPipeline.hasActiveSession()) {
            val hp = hiResPipeline.currentPositionMs()
            val hd = hiResPipeline.currentDurationMs()
            if (hp > 0L) pos = hp
            if (hd > 0L) dur = hd
        } else {
            synchronized(playerLock) {
                val mp = mediaPlayer
                if (mp != null) {
                    runCatching { pos = mp.currentPosition.toLong() }
                    runCatching {
                        val d = mp.duration.toLong()
                        if (d > 0L) dur = d
                    }
                }
            }
        }
        recordResumePosition(uri, pos, dur)
    }

    private fun recordResumePosition(uri: String, positionMs: Long, durationMs: Long) {
        if (uri.isBlank() || durationMs <= RESUME_MIN_MS + RESUME_TAIL_MARGIN_MS) return
        val key = resumePrefKey(uri)
        runCatching {
            if (positionMs > RESUME_MIN_MS && positionMs < durationMs - RESUME_TAIL_MARGIN_MS) {
                val editor = resumePrefs.edit()
                val all = resumePrefs.all
                if (all.size >= MAX_RESUME_ENTRIES && !all.containsKey(key)) {
                    // Evict oldest arbitrary surplus entries to keep SharedPreferences tiny
                    all.keys.take((all.size - MAX_RESUME_ENTRIES) + 16).forEach { editor.remove(it) }
                }
                editor.putLong(key, positionMs).apply()
            } else {
                resumePrefs.edit().remove(key).apply()
            }
        }
    }

    private fun clearResumePosition(uri: String) {
        if (uri.isBlank()) return
        runCatching { resumePrefs.edit().remove(resumePrefKey(uri)).apply() }
    }

    private fun resumePrefKey(uri: String): String {
        val digest = runCatching {
            MessageDigest.getInstance("SHA-256")
                .digest(uri.toByteArray(Charsets.UTF_8))
                .take(12)
                .joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }
        }.getOrElse { shortHash(uri) }
        return "pos_$digest"
    }

    private fun formatPositionShort(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
    }

    private data class DetachedPlayerResources(
        val player: MediaPlayer?,
        val equalizer: Equalizer?,
        val loudness: LoudnessEnhancer?,
        val visualizer: Visualizer?,
    )

    private fun releaseCurrentPlayerLocked() {
        val stopGen = playbackGeneration.get()
        val detached = synchronized(playerLock) {
            val res = DetachedPlayerResources(
                player = mediaPlayer,
                equalizer = mediaEqualizer,
                loudness = mediaLoudness,
                visualizer = mediaVisualizer,
            )
            mediaPlayer = null
            mediaEqualizer = null
            mediaLoudness = null
            mediaVisualizer = null
            activeBackend = AudioBackend.NONE
            res
        }
        abandonMediaAudioFocus()
        val teardown = {
            if (playbackGeneration.get() == stopGen) {
                runCatching { hiResPipeline.stop() }
            }
            mediaMasteringRack.release()
            runCatching {
                detached.visualizer?.enabled = false
                detached.visualizer?.release()
            }
            runCatching {
                detached.loudness?.enabled = false
                detached.loudness?.release()
            }
            runCatching {
                detached.equalizer?.enabled = false
                detached.equalizer?.release()
            }
            detached.player?.let { mp ->
                runCatching {
                    if (mp.isPlaying) mp.stop()
                }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) { teardown() }
        } else {
            teardown()
        }
    }

    private fun safeRelease(mp: MediaPlayer?) {
        if (mp == null) return
        val releaseTask = {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.reset() }
            runCatching { mp.release() }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) { releaseTask() }
        } else {
            releaseTask()
        }
    }

    // ==================== Local File, Direct URL & Library Management ====================

    fun addLocalUri(uri: Uri, kind: MediaKind): OpenMediaItem {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val uriStr = uri.toString()
        val existing = when (kind) {
            MediaKind.AUDIO -> _state.value.audioLibrary.firstOrNull { it.uri == uriStr }
            MediaKind.VIDEO -> _state.value.videoLibrary.firstOrNull { it.uri == uriStr }
        }
        if (existing != null) {
            _state.update { it.copy(statusMessage = "已在库中：${existing.title}") }
            return existing
        }

        val rawName = queryDisplayName(uri)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (kind == MediaKind.AUDIO) "本地音乐" else "本地视频"
        val cleanTitle = rawName.substringBeforeLast('.').ifBlank { rawName }.take(64)
        val detectedCodec = if (kind == MediaKind.AUDIO) {
            SolHiResAudioPipeline.inferCodecTagFromText(rawName).ifBlank { "本地" }
        } else {
            extractExtension(rawName).uppercase(Locale.ROOT).ifBlank { "本地" }
        }

        val item = OpenMediaItem(
            id = "local_${UUID.randomUUID().toString().take(8)}",
            kind = kind,
            title = cleanTitle,
            artistOrSource = "本地文件",
            uri = uriStr,
            isLocal = true,
            coverNote = if (kind == MediaKind.AUDIO) {
                val prof = SolAdaptiveAudioMasterEngine.classifyTrackProfile(
                    OpenMediaItem("tmp", kind, cleanTitle, "本地文件", uriStr, true, rawName, detectedCodec),
                    codecName = detectedCodec,
                )
                "${rawName.take(40)} · ${prof.labelZh}已自适应调音"
            } else {
                rawName.take(72)
            },
            licenseTag = detectedCodec,
        )
        insertAndPersist(item)
        _state.update {
            it.copy(
                statusMessage = if (kind == MediaKind.AUDIO) {
                    "✓ 已导入「${item.title}」并自动启用杜比空间 + Hi-Fi 精强母带自适应优化"
                } else {
                    "✓ 已导入本地视频「${item.title}」（支持自适应画质与空间音效）"
                },
            )
        }
        return item
    }

    fun addDirectUrl(
        url: String,
        title: String,
        kind: MediaKind,
        source: String = "自定义链接",
    ): OpenMediaItem? {
        val cleanUrl = url.trim()
        val blocked = validatePublicHttpUrl(cleanUrl)
        if (blocked != null) {
            _state.update { it.copy(statusMessage = blocked) }
            return null
        }

        val existing = when (kind) {
            MediaKind.AUDIO -> _state.value.audioLibrary.firstOrNull { it.uri == cleanUrl }
            MediaKind.VIDEO -> _state.value.videoLibrary.firstOrNull { it.uri == cleanUrl }
        }
        if (existing != null) {
            _state.update { it.copy(statusMessage = "链接已在列表中：${existing.title}") }
            return existing
        }

        val finalTitle = title.trim().ifBlank { inferTitleFromUrl(cleanUrl, kind) }.take(72)
        val extTag = extractExtension(cleanUrl).uppercase(Locale.ROOT)
        val item = OpenMediaItem(
            id = "url_${UUID.randomUUID().toString().take(8)}",
            kind = kind,
            title = finalTitle,
            artistOrSource = source.trim().ifBlank { "自定义链接" },
            uri = cleanUrl,
            isLocal = false,
            coverNote = if (extTag.isNotBlank()) "$extTag 直链 · ${extractHost(cleanUrl)}" else extractHost(cleanUrl),
            licenseTag = if (source == "自定义链接") "直链" else "开放源",
        )
        insertAndPersist(item)
        _state.update {
            it.copy(
                statusMessage = "已加入${if (kind == MediaKind.AUDIO) "曲库" else "片库"}：${item.title}",
            )
        }
        return item
    }

    fun addMediaItem(item: OpenMediaItem): OpenMediaItem {
        val existing = when (item.kind) {
            MediaKind.AUDIO -> _state.value.audioLibrary.firstOrNull { it.uri == item.uri || it.id == item.id }
            MediaKind.VIDEO -> _state.value.videoLibrary.firstOrNull { it.uri == item.uri || it.id == item.id }
        }
        if (existing != null) {
            _state.update { it.copy(statusMessage = "已在列表中：${existing.title}") }
            return existing
        }
        insertAndPersist(item)
        _state.update {
            it.copy(
                statusMessage = "已收藏到${if (item.kind == MediaKind.AUDIO) "曲库" else "片库"}：${item.title}",
            )
        }
        return item
    }

    fun removeItem(id: String, kind: MediaKind) {
        val wasCurrentAudio = kind == MediaKind.AUDIO && _state.value.currentAudio?.id == id
        val wasCurrentVideo = kind == MediaKind.VIDEO && _state.value.currentVideo?.id == id
        if (wasCurrentAudio) {
            stopAudioWithMessage("已移除当前曲目")
        }
        _state.update { st ->
            when (kind) {
                MediaKind.AUDIO -> st.copy(
                    audioLibrary = st.audioLibrary.filterNot { it.id == id },
                    currentAudio = if (wasCurrentAudio) null else st.currentAudio,
                    statusMessage = "已从曲库移除",
                )

                MediaKind.VIDEO -> st.copy(
                    videoLibrary = st.videoLibrary.filterNot { it.id == id },
                    currentVideo = if (wasCurrentVideo) null else st.currentVideo,
                    statusMessage = "已从片库移除",
                )
            }
        }
        persistCurrentLibraryAsync()
    }

    fun selectVideo(item: OpenMediaItem?) {
        val selGen = videoSelectionGeneration.incrementAndGet()
        if (item != null) {
            val isLocalPath = item.isLocal ||
                item.uri.startsWith("content://", ignoreCase = true) ||
                item.uri.startsWith("file://", ignoreCase = true) ||
                item.uri.startsWith("/")
            if (!isLocalPath) {
                val blocked = validatePublicHttpUrl(item.uri)
                if (blocked != null) {
                    _state.update { it.copy(statusMessage = blocked) }
                    return
                }
                // Pause background music so video audio doesn't clash
                pauseAudioIfPlaying()
                _state.update { it.copy(statusMessage = "正在安全校验视频链接：${item.title}…") }
                scope.launch(Dispatchers.IO) {
                    val (resolvedUrl, err) = resolveValidatedRemoteMediaUrl(item.uri)
                    if (videoSelectionGeneration.get() != selGen) return@launch
                    if (err != null || resolvedUrl.isNullOrBlank()) {
                        _state.update {
                            it.copy(
                                currentVideo = null,
                                statusMessage = err ?: "SSRF 安全策略已拦截该视频地址",
                            )
                        }
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            currentVideo = item.copy(uri = resolvedUrl),
                            statusMessage = "正在载入视频：${item.title}",
                        )
                    }
                }
                return
            }
            // Pause background music so video audio doesn't clash
            pauseAudioIfPlaying()
            _state.update { it.copy(currentVideo = item, statusMessage = "正在载入视频：${item.title}") }
        } else {
            _state.update { it.copy(currentVideo = null, statusMessage = "已关闭视频播放") }
        }
    }

    // ==================== 1-Tap Local Phone Media Library Auto-Scan (MediaStore) ====================

    fun requiredMediaScanPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasMediaScanPermission(): Boolean =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.READ_MEDIA_VIDEO,
                    ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                    ) == PackageManager.PERMISSION_GRANTED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.READ_MEDIA_VIDEO,
                    ) == PackageManager.PERMISSION_GRANTED
            else ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
        }

    private suspend inline fun <T> withCrawlJob(statusOnStart: String, block: suspend () -> T): T {
        activeCrawlJobs.incrementAndGet()
        _state.update { it.copy(crawling = true, statusMessage = statusOnStart) }
        try {
            return block()
        } finally {
            val remaining = activeCrawlJobs.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            if (remaining == 0) {
                _state.update { it.copy(crawling = false) }
            }
        }
    }

    /**
     * Batch-scans the phone's native Android [MediaStore.Audio.Media.EXTERNAL_CONTENT_URI] and
     * [MediaStore.Video.Media.EXTERNAL_CONTENT_URI] respecting API 33+ `READ_MEDIA_AUDIO` /
     * `READ_MEDIA_VIDEO`, API 34+ `READ_MEDIA_VISUAL_USER_SELECTED`, and API 29-32 `READ_EXTERNAL_STORAGE`.
     * Returns `(addedAudioCount, addedVideoCount)`.
     */
    suspend fun scanDeviceMediaLibrary(
        maxAudio: Int = 120,
        maxVideo: Int = 60,
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val canReadAudio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_MEDIA_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }
        val canReadVideo = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_VIDEO,
                ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                    ) == PackageManager.PERMISSION_GRANTED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_MEDIA_VIDEO,
                ) == PackageManager.PERMISSION_GRANTED
            else ->
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
        }

        if (!canReadAudio && !canReadVideo) {
            _state.update {
                it.copy(
                    crawling = activeCrawlJobs.get() > 0,
                    statusMessage = "需要本机影音读取权限才能一键扫描曲库与片库，或直接点「+ 添加本地音乐/视频」单选导入",
                )
            }
            return@withContext 0 to 0
        }

        withCrawlJob("正在扫描本机音乐与视频媒体库…") {
            val appSaved = scanSolLocalMediaFiles()
            val scannedAudio = (if (canReadAudio) queryDeviceAudioItems(maxAudio.coerceIn(1, 500)) else emptyList()) + appSaved.first
            val scannedVideo = (if (canReadVideo) queryDeviceVideoItems(maxVideo.coerceIn(1, 300)) else emptyList()) + appSaved.second

            var addedAudio = 0
            var addedVideo = 0
            _state.update { st ->
                val existingAudioUris = st.audioLibrary.mapTo(HashSet()) { it.uri }
                val existingAudioIds = st.audioLibrary.mapTo(HashSet()) { it.id }
                val newAudio = scannedAudio.filter { it.uri !in existingAudioUris && it.id !in existingAudioIds }

                val existingVideoUris = st.videoLibrary.mapTo(HashSet()) { it.uri }
                val existingVideoIds = st.videoLibrary.mapTo(HashSet()) { it.id }
                val newVideo = scannedVideo.filter { it.uri !in existingVideoUris && it.id !in existingVideoIds }

                addedAudio = newAudio.size
                addedVideo = newVideo.size

                val msg = when {
                    addedAudio + addedVideo > 0 ->
                        "✓ 本机媒体扫描完成：新导入音乐 $addedAudio 首 · 视频 $addedVideo 部"
                    scannedAudio.isNotEmpty() || scannedVideo.isNotEmpty() ->
                        "✓ 扫描完成：本机 ${scannedAudio.size} 首音乐与 ${scannedVideo.size} 部视频均已在库中"
                    else ->
                        "扫描完成：暂未在本机媒体库发现符合条件的音视频，可用「+ 添加本地音乐/视频」手动选取"
                }
                st.copy(
                    crawling = activeCrawlJobs.get() > 1,
                    audioLibrary = newAudio + st.audioLibrary,
                    videoLibrary = newVideo + st.videoLibrary,
                    statusMessage = msg,
                )
            }

            if (addedAudio > 0 || addedVideo > 0) {
                persistCurrentLibraryAsync()
            }
            addedAudio to addedVideo
        }
    }

    private fun queryDeviceAudioItems(limit: Int): List<OpenMediaItem> {
        val out = ArrayList<OpenMediaItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
        )
        val selection = "${MediaStore.Audio.Media.DURATION} >= ?"
        val selectionArgs = arrayOf("10000")
        val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"

        runCatching {
            appContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val durCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                if (idCol < 0) return@use
                while (cursor.moveToNext() && out.size < limit) {
                    val id = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val rawTitle = if (titleCol >= 0) cursor.getString(titleCol).orEmpty().trim() else ""
                    val rawName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty().trim() else ""
                    val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty().trim() else ""
                    val title = rawTitle.ifBlank { rawName.substringBeforeLast('.') }.ifBlank { "本机音乐 #$id" }.take(64)
                    val rawArtist = if (artistCol >= 0) cursor.getString(artistCol).orEmpty().trim() else ""
                    val artist = if (rawArtist.isNotBlank() && !rawArtist.equals("<unknown>", ignoreCase = true)) {
                        rawArtist.take(48)
                    } else {
                        "本机音乐"
                    }
                    val rawAlbum = if (albumCol >= 0) cursor.getString(albumCol).orEmpty().trim() else ""
                    val durMs = if (durCol >= 0) cursor.getLong(durCol).coerceAtLeast(0L) else 0L
                    val codecTag = SolHiResAudioPipeline.mapMimeToCodecName(rawMime, rawName)
                        .takeIf { it != "PCM" } ?: "本机"
                    val note = buildList {
                        if (rawAlbum.isNotBlank() && !rawAlbum.equals("<unknown>", ignoreCase = true)) {
                            add(rawAlbum.take(36))
                        }
                        if (durMs > 0L) add(formatPositionShort(durMs))
                    }.joinToString(" · ")

                    out += OpenMediaItem(
                        id = "ms_a_$id",
                        kind = MediaKind.AUDIO,
                        title = title,
                        artistOrSource = artist,
                        uri = contentUri.toString(),
                        isLocal = true,
                        coverNote = note,
                        licenseTag = codecTag,
                    )
                }
            }
        }
        return out
    }

    private fun queryDeviceVideoItems(limit: Int): List<OpenMediaItem> {
        val out = ArrayList<OpenMediaItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.TITLE,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
        )
        val selection = "${MediaStore.Video.Media.DURATION} >= ?"
        val selectionArgs = arrayOf("500")
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"

        runCatching {
            appContext.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val titleCol = cursor.getColumnIndex(MediaStore.Video.Media.TITLE)
                val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                if (idCol < 0) return@use
                while (cursor.moveToNext() && out.size < limit) {
                    val id = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val rawTitle = if (titleCol >= 0) cursor.getString(titleCol).orEmpty().trim() else ""
                    val rawName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty().trim() else ""
                    val title = rawTitle.ifBlank { rawName.substringBeforeLast('.') }.ifBlank { "本机视频 #$id" }.take(64)
                    val bucket = if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty().trim() else ""
                    val durMs = if (durCol >= 0) cursor.getLong(durCol).coerceAtLeast(0L) else 0L
                    val note = if (durMs > 0L) "本机视频 · ${formatPositionShort(durMs)}" else "本机视频"

                    out += OpenMediaItem(
                        id = "ms_v_$id",
                        kind = MediaKind.VIDEO,
                        title = title,
                        artistOrSource = bucket.ifBlank { "本机相册" }.take(40),
                        uri = contentUri.toString(),
                        isLocal = true,
                        coverNote = note,
                        licenseTag = "本机片库",
                    )
                }
            }
        }
        return out
    }

    /** Scans Sol Next's own saved videos & audio (e.g. generated videos, downloads, workbench exports). */
    private fun scanSolLocalMediaFiles(): Pair<List<OpenMediaItem>, List<OpenMediaItem>> {
        val audios = ArrayList<OpenMediaItem>()
        val videos = ArrayList<OpenMediaItem>()
        val candidateDirs = listOfNotNull(
            File(appContext.filesDir, "file_assistant"),
            File(appContext.filesDir, "sol_workbench/artifacts"),
            appContext.getExternalFilesDir(null)?.let { File(it, "file_assistant") },
        ).filter { it.isDirectory }
        for (dir in candidateDirs) {
            runCatching {
                dir.walkTopDown().maxDepth(3).filter { it.isFile && it.length() > 4096L }.forEach { f ->
                    val ext = f.extension.lowercase(Locale.ROOT)
                    val kind = classifyExtension(ext) ?: return@forEach
                    val item = OpenMediaItem(
                        id = "sol_${shortHash(f.absolutePath)}",
                        kind = kind,
                        title = f.nameWithoutExtension.take(64).ifBlank { f.name },
                        artistOrSource = "Sol 本地文件",
                        uri = f.absolutePath,
                        isLocal = true,
                        coverNote = "${ext.uppercase(Locale.ROOT)} · ${SolMagnetTorrentEngine.formatBytes(f.length())}",
                        licenseTag = ext.uppercase(Locale.ROOT),
                    )
                    if (kind == MediaKind.AUDIO) audios += item else videos += item
                }
            }
        }
        return audios to videos
    }

    suspend fun searchOpenMusic(query: String): List<OpenMediaItem> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().ifBlank { "ambient" }
        withCrawlJob("正在并行检索 Radio Browser 与 Internet Archive 公开音频「$cleanQuery」…") {
            val combined = coroutineScope {
                val radioDeferred = async { runCatching { searchRadioBrowser(cleanQuery) }.getOrDefault(emptyList()) }
                val archiveDeferred = async { runCatching { searchInternetArchiveAudio(cleanQuery) }.getOrDefault(emptyList()) }
                val radioItems = radioDeferred.await()
                val archiveItems = archiveDeferred.await()
                dedupMediaItems(radioItems + archiveItems)
            }

            _state.update {
                it.copy(
                    crawling = activeCrawlJobs.get() > 1,
                    crawlResults = combined,
                    statusMessage = if (combined.isNotEmpty()) {
                        "已找到 ${combined.size} 条公开音频（Radio Browser + Internet Archive）"
                    } else {
                        "未检索到「$cleanQuery」相关公开音频，可尝试英文关键词（如 piano / jazz / lofi）"
                    },
                )
            }
            combined
        }
    }

    suspend fun searchOpenVideos(query: String): List<OpenMediaItem> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().ifBlank { "nature" }
        withCrawlJob("正在并行检索 Internet Archive 与 Wikimedia Commons 公开视频「$cleanQuery」…") {
            val combined = coroutineScope {
                val archiveDeferred = async { runCatching { searchInternetArchiveVideos(cleanQuery) }.getOrDefault(emptyList()) }
                val wikiDeferred = async { runCatching { searchWikimediaVideos(cleanQuery) }.getOrDefault(emptyList()) }
                dedupMediaItems(archiveDeferred.await() + wikiDeferred.await())
            }

            _state.update {
                it.copy(
                    crawling = activeCrawlJobs.get() > 1,
                    crawlResults = combined,
                    statusMessage = if (combined.isNotEmpty()) {
                        "已找到 ${combined.size} 个公开视频（Internet Archive + Wikimedia Commons）"
                    } else {
                        "未检索到「$cleanQuery」相关公开视频，可尝试英文关键词（如 space / ocean / animation）"
                    },
                )
            }
            combined
        }
    }

    suspend fun crawlPageForMedia(rawUrl: String): List<OpenMediaItem> = withContext(Dispatchers.IO) {
        val normalized = normalizeInputUrl(rawUrl)
        val urlBlock = validatePublicHttpUrl(normalized)
        if (urlBlock != null) {
            _state.update { it.copy(crawling = activeCrawlJobs.get() > 0, statusMessage = urlBlock) }
            return@withContext emptyList()
        }
        val dnsBlock = validateResolvedPublicHost(normalized)
        if (dnsBlock != null) {
            _state.update { it.copy(crawling = activeCrawlJobs.get() > 0, statusMessage = dnsBlock) }
            return@withContext emptyList()
        }

        withCrawlJob("正在安全爬取媒体直链：${extractHost(normalized)}…") {
            // Fast-path: if the URL itself points directly to a binary audio/video asset (excluding playlist m3u/m3u8)
            val directExt = extractExtension(normalized)
            if (directExt in AUDIO_EXTENSIONS || (directExt in VIDEO_EXTENSIONS && directExt != "m3u8")) {
                val kind = if (directExt in AUDIO_EXTENSIONS) MediaKind.AUDIO else MediaKind.VIDEO
                val item = OpenMediaItem(
                    id = "crawl_${shortHash(normalized)}",
                    kind = kind,
                    title = inferTitleFromUrl(normalized, kind),
                    artistOrSource = extractHost(normalized),
                    uri = normalized,
                    coverNote = "${directExt.uppercase(Locale.ROOT)} 媒体直链",
                    licenseTag = "网页提取",
                )
                val result = listOf(item)
                _state.update {
                    it.copy(
                        crawling = activeCrawlJobs.get() > 1,
                        crawlResults = result,
                        statusMessage = "已识别直链媒体：${item.title}",
                    )
                }
                return@withCrawlJob result
            }

            val fetched = safeFetchText(normalized, maxBytes = MAX_CRAWL_BYTES)
            if (fetched == null) {
                _state.update {
                    it.copy(
                        crawling = activeCrawlJobs.get() > 1,
                        crawlResults = emptyList(),
                        statusMessage = "页面抓取失败或超时（请确认链接公开可访问且为 HTTPS）",
                    )
                }
                return@withCrawlJob emptyList()
            }

            if (fetched.error != null) {
                _state.update {
                    it.copy(
                        crawling = activeCrawlJobs.get() > 1,
                        crawlResults = emptyList(),
                        statusMessage = fetched.error,
                    )
                }
                return@withCrawlJob emptyList()
            }

            // If the server returned an audio/* or video/* Content-Type directly (e.g. redirect to stream)
            val ct = fetched.contentType.lowercase(Locale.ROOT)
            if (ct.startsWith("audio/") || ct.startsWith("video/")) {
                val kind = if (ct.startsWith("audio/")) MediaKind.AUDIO else MediaKind.VIDEO
                val item = OpenMediaItem(
                    id = "crawl_${shortHash(fetched.finalUrl)}",
                    kind = kind,
                    title = inferTitleFromUrl(fetched.finalUrl, kind),
                    artistOrSource = extractHost(fetched.finalUrl),
                    uri = fetched.finalUrl,
                    coverNote = ct.substringBefore(';'),
                    licenseTag = "直链流",
                )
                val result = listOf(item)
                _state.update {
                    it.copy(
                        crawling = activeCrawlJobs.get() > 1,
                        crawlResults = result,
                        statusMessage = "已识别媒体流：${item.title}",
                    )
                }
                return@withCrawlJob result
            }

            val extracted = extractMediaFromText(fetched.finalUrl, fetched.bodyText)
            val audioCount = extracted.count { it.kind == MediaKind.AUDIO }
            val videoCount = extracted.count { it.kind == MediaKind.VIDEO }
            _state.update {
                it.copy(
                    crawling = activeCrawlJobs.get() > 1,
                    crawlResults = extracted,
                    statusMessage = if (extracted.isNotEmpty()) {
                        "已成功提取 ${extracted.size} 条媒体（音频 $audioCount · 视频 $videoCount）"
                    } else {
                        "未在该页面发现公开音频/视频直链（动态加密站需使用直链或 RSS 源）"
                    },
                )
            }
            extracted
        }
    }

    // ==================== Agent / Voice Natural Control Tool ====================

    suspend fun handleAgentToolCall(
        op: String,
        query: String = "",
        url: String = "",
        kind: String = "",
    ): String {
        val cleanOp = op.trim().lowercase(Locale.ROOT)
        val cleanQuery = query.trim()
        val cleanUrl = url.trim()
        val cleanKind = kind.trim().lowercase(Locale.ROOT)

        return when (cleanOp) {
            "search_music", "search_audio" -> {
                val results = searchOpenMusic(cleanQuery.ifBlank { "ambient" })
                if (results.isEmpty()) {
                    "未找到与「${cleanQuery.ifBlank { "ambient" }}」匹配的公开音乐，可换英文风格词重试。"
                } else {
                    buildString {
                        appendLine("✓ 已在公开音乐库找到 ${results.size} 条结果：")
                        results.take(8).forEachIndexed { i, item ->
                            appendLine("${i + 1}. ${item.title} · ${item.artistOrSource} [${item.licenseTag}] — ${item.uri}")
                        }
                    }.trim()
                }
            }

            "search_video" -> {
                val results = searchOpenVideos(cleanQuery.ifBlank { "nature" })
                if (results.isEmpty()) {
                    "未找到与「${cleanQuery.ifBlank { "nature" }}」匹配的公开视频。"
                } else {
                    buildString {
                        appendLine("✓ 已在公开视频库找到 ${results.size} 条结果：")
                        results.take(8).forEachIndexed { i, item ->
                            appendLine("${i + 1}. ${item.title} · ${item.artistOrSource} [${item.licenseTag}] — ${item.uri}")
                        }
                    }.trim()
                }
            }

            "crawl_url", "crawl" -> {
                val targetUrl = cleanUrl.ifBlank { cleanQuery }
                if (targetUrl.isBlank()) {
                    return "执行失败：crawl_url 缺少公开网页、RSS 或 M3U8 链接"
                }
                val raw = crawlPageForMedia(targetUrl)
                val filtered = when (cleanKind) {
                    "audio", "music" -> raw.filter { it.kind == MediaKind.AUDIO }
                    "video" -> raw.filter { it.kind == MediaKind.VIDEO }
                    else -> raw
                }
                if (filtered.isEmpty()) {
                    _state.value.statusMessage.ifBlank { "未在 $targetUrl 中提取到公开音频或视频直链。" }
                } else {
                    buildString {
                        appendLine("✓ 已从页面提取 ${filtered.size} 条可播放媒体：")
                        filtered.take(10).forEachIndexed { i, item ->
                            val tag = if (item.kind == MediaKind.AUDIO) "音频" else "视频"
                            appendLine("${i + 1}. [$tag] ${item.title} (${item.artistOrSource}) — ${item.uri}")
                        }
                    }.trim()
                }
            }

            "play_music", "play", "play_audio" -> {
                if (cleanUrl.isNotBlank()) {
                    val added = addDirectUrl(cleanUrl, cleanQuery, MediaKind.AUDIO, source = "语音/助手直链")
                        ?: return "执行失败：${_state.value.statusMessage}"
                    playAudio(added)
                    return "✓ 已开始播放「${added.title}」（${added.artistOrSource}）"
                }

                val st = _state.value
                if (cleanQuery.isNotBlank()) {
                    // Check numeric index ("1" or "第1首") against crawlResults first, then audioLibrary
                    val idxNum = Regex("""\d+""").find(cleanQuery)?.value?.toIntOrNull()
                    if (idxNum != null && idxNum >= 1) {
                        val crawlAudios = st.crawlResults.filter { it.kind == MediaKind.AUDIO }
                        val picked = crawlAudios.getOrNull(idxNum - 1) ?: st.audioLibrary.getOrNull(idxNum - 1)
                        if (picked != null) {
                            val saved = addMediaItem(picked)
                            playAudio(saved)
                            return "✓ 已播放第 $idxNum 首「${saved.title}」（${saved.artistOrSource}）"
                        }
                    }

                    // Match existing audioLibrary or crawlResults by keyword
                    val matched = st.audioLibrary.firstOrNull {
                        it.title.contains(cleanQuery, ignoreCase = true) ||
                            it.artistOrSource.contains(cleanQuery, ignoreCase = true) ||
                            it.coverNote.contains(cleanQuery, ignoreCase = true)
                    } ?: st.crawlResults.firstOrNull {
                        it.kind == MediaKind.AUDIO && (
                            it.title.contains(cleanQuery, ignoreCase = true) ||
                                it.artistOrSource.contains(cleanQuery, ignoreCase = true)
                            )
                    }

                    if (matched != null) {
                        val saved = addMediaItem(matched)
                        playAudio(saved)
                        return "✓ 已开始播放「${saved.title}」（${saved.artistOrSource}）"
                    }

                    // Fallback: live search public music and play top HTTPS match
                    val found = searchOpenMusic(cleanQuery)
                    val top = found.firstOrNull { it.uri.startsWith("https://", ignoreCase = true) }
                        ?: found.firstOrNull()
                    if (top != null) {
                        val saved = addMediaItem(top)
                        playAudio(saved)
                        return "✓ 已为你检索并开始播放「${saved.title}」（${saved.artistOrSource} · ${saved.licenseTag}）"
                    }
                    return "未检索到「$cleanQuery」对应的可播放公开音乐，请换关键词或提供直链。"
                }

                // No query & no URL: resume current or play first starter track
                if (st.currentAudio != null && !st.isAudioPlaying) {
                    togglePlayPause()
                    "✓ 已继续播放「${st.currentAudio.title}」"
                } else {
                    val first = st.currentAudio ?: st.audioLibrary.firstOrNull()
                    if (first != null) {
                        playAudio(first)
                        "✓ 已开始播放「${first.title}」（${first.artistOrSource}）"
                    } else {
                        "当前曲库为空，请先扫描本机音乐或添加音频文件。"
                    }
                }
            }

            "pause" -> {
                if (_state.value.isAudioPlaying) {
                    pauseAudioIfPlaying()
                    "✓ 已暂停音乐播放（${_state.value.currentAudio?.title.orEmpty()}）"
                } else {
                    "当前音乐已处于暂停或未播放状态。"
                }
            }

            "resume", "toggle" -> {
                togglePlayPause()
                val st = _state.value
                if (st.isAudioPlaying) "✓ 已继续播放「${st.currentAudio?.title.orEmpty()}」"
                else "✓ 已暂停播放"
            }

            "next" -> {
                nextAudio()
                "✓ 已切换到下一首：「${_state.value.currentAudio?.title.orEmpty()}」"
            }

            "prev", "previous" -> {
                prevAudio()
                "✓ 已切换到上一首：「${_state.value.currentAudio?.title.orEmpty()}」"
            }

            "stop" -> {
                stopAudio()
                "✓ 已停止内置音乐播放"
            }

            "speed", "set_speed" -> {
                val parsed = Regex("""\d+(?:\.\d+)?""").find(cleanQuery)?.value?.toFloatOrNull()
                if (parsed == null) {
                    "当前播放倍速为 ${formatSpeedText(_state.value.playbackSpeed)}（可选 0.75 / 1.0 / 1.25 / 1.5 / 2.0）。"
                } else {
                    setPlaybackSpeed(parsed)
                    "✓ 已将播放倍速设为 ${formatSpeedText(_state.value.playbackSpeed)}"
                }
            }

            "sleep", "sleep_timer" -> {
                val mins = Regex("""\d+""").find(cleanQuery)?.value?.toIntOrNull()
                if (cleanQuery.equals("off", true) || cleanQuery.equals("cancel", true) || cleanQuery.contains("取消") || mins == 0) {
                    cancelSleepTimer()
                    "✓ 已取消睡眠定时并恢复正常音量"
                } else {
                    val targetMin = mins ?: 30
                    startSleepTimer(targetMin)
                    "✓ 已开启 ${targetMin} 分钟睡眠定时，最后 10 秒自动柔和淡出并暂停"
                }
            }

            "scan_local", "scan_media" -> {
                val (a, v) = scanDeviceMediaLibrary()
                if (a + v > 0) "✓ 已扫描并导入本机音乐 $a 首、视频 $v 部"
                else _state.value.statusMessage
            }

            "play_video", "watch_video" -> {
                if (cleanUrl.isNotBlank()) {
                    val added = addDirectUrl(cleanUrl, cleanQuery, MediaKind.VIDEO, source = "语音/助手视频")
                        ?: return "执行失败：${_state.value.statusMessage}"
                    selectVideo(added)
                    return "✓ 已开始播放视频「${added.title}」（已开启自适应画质增强与空间音效）"
                }
                val st = _state.value
                val matched = if (cleanQuery.isNotBlank()) {
                    st.videoLibrary.firstOrNull {
                        it.title.contains(cleanQuery, ignoreCase = true) ||
                            it.artistOrSource.contains(cleanQuery, ignoreCase = true)
                    } ?: st.crawlResults.firstOrNull {
                        it.kind == MediaKind.VIDEO && it.title.contains(cleanQuery, ignoreCase = true)
                    }
                } else {
                    st.currentVideo ?: st.videoLibrary.firstOrNull()
                }
                if (matched != null) {
                    val saved = addMediaItem(matched)
                    selectVideo(saved)
                    "✓ 已打开并播放视频「${saved.title}」"
                } else if (cleanQuery.isNotBlank()) {
                    val found = searchOpenVideos(cleanQuery)
                    val top = found.firstOrNull()
                    if (top != null) {
                        val saved = addMediaItem(top)
                        selectVideo(saved)
                        "✓ 已检索并开始播放视频「${saved.title}」"
                    } else {
                        "未找到「$cleanQuery」对应的公开视频。"
                    }
                } else {
                    "片库为空，可先扫描手机视频或导入本地视频。"
                }
            }

            "set_audio_mode", "master_audio" -> {
                val q = cleanQuery.lowercase(Locale.ROOT)
                when {
                    q.contains("杜比") || q.contains("dolby") || q.contains("空间") -> {
                        applyEqPreset(HiResEqPresets.DOLBY_SPATIAL)
                        "✓ 已切换至杜比全景空间音效"
                    }
                    q.contains("hifi") || q.contains("hi-fi") || q.contains("高解析") -> {
                        applyEqPreset(HiResEqPresets.HIFI_PURE)
                        "✓ 已切换至 Hi-Fi 高解析参考调音"
                    }
                    q.contains("母带") || q.contains("master") -> {
                        applyEqPreset(HiResEqPresets.ULTRA_MASTER)
                        "✓ 已切换至精强母带多段动态优化"
                    }
                    q.contains("原音") || q.contains("flat") -> {
                        applyEqPreset(HiResEqPresets.FLAT)
                        "✓ 已切换至原音直出模式"
                    }
                    else -> {
                        applyEqPreset(HiResEqPresets.ADAPTIVE_MASTER)
                        "✓ 已开启全自适应精强母带（杜比空间 + Hi-Fi + 扬声器/耳机开源参数自适应）"
                    }
                }
            }

            "search_magnet", "parse_magnet" -> {
                val magnetHub = SolMagnetTorrentEngine.get(appContext)
                if (cleanUrl.startsWith("magnet:", true) || cleanQuery.startsWith("magnet:", true) ||
                    Regex("""^[0-9a-fA-F]{40}$""").matches(cleanQuery)
                ) {
                    val target = cleanUrl.ifBlank { cleanQuery }
                    val item = magnetHub.importMagnetOrHash(target, boostTrackers = true)
                    if (item != null) {
                        "✓ 已解析并优化磁力种子「${item.title}」（InfoHash: ${item.infoHash}，已注入 ${item.trackers.size} 个高速 Tracker）。"
                    } else {
                        "磁力链接格式无效。"
                    }
                } else {
                    val found = magnetHub.searchOpenMagnets(cleanQuery.ifBlank { "4k" })
                    if (found.isEmpty()) {
                        "未检索到与「$cleanQuery」匹配的公开磁力种子。"
                    } else {
                        buildString {
                            appendLine("✓ 磁力种子中心找到 ${found.size} 条资源：")
                            found.take(6).forEachIndexed { i, it ->
                                appendLine("${i + 1}. ${it.title} [${it.category} · ${SolMagnetTorrentEngine.formatBytes(it.totalSizeBytes)}] — ${it.infoHash.take(12)}…")
                            }
                        }.trim()
                    }
                }
            }

            "list" -> {
                val st = _state.value
                buildString {
                    val now = st.currentAudio
                    if (now != null) {
                        appendLine("当前播放：${now.title}（${if (st.isAudioPlaying) "播放中" else "已暂停"} · ${formatSpeedText(st.playbackSpeed)}）")
                    } else {
                        appendLine("当前无正在播放的音频。")
                    }
                    appendLine("曲库（${st.audioLibrary.size} 首）：")
                    st.audioLibrary.take(10).forEachIndexed { i, item ->
                        appendLine("  ${i + 1}. ${item.title} · ${item.artistOrSource} [${item.licenseTag}]")
                    }
                    appendLine("片库（${st.videoLibrary.size} 部）：")
                    st.videoLibrary.take(8).forEachIndexed { i, item ->
                        appendLine("  ${i + 1}. ${item.title} · ${item.artistOrSource} [${item.licenseTag}]")
                    }
                }.trim()
            }

            else -> "不支持的开放媒体操作：$op（支持：search_music / search_video / crawl_url / play_music / pause / next / stop / list）"
        }
    }

    // ==================== Open-Source API Providers ====================

    private suspend fun searchRadioBrowser(query: String): List<OpenMediaItem> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val primaryUrl =
            "https://de1.api.radio-browser.info/json/stations/search?name=$enc&limit=8&hidebroken=true&order=votes&reverse=true"
        var list = parseRadioBrowserJson(safeFetchText(primaryUrl, maxBytes = 256 * 1024)?.bodyText.orEmpty())
        if (list.isEmpty()) {
            val tagUrl =
                "https://de1.api.radio-browser.info/json/stations/search?tag=$enc&limit=8&hidebroken=true&order=votes&reverse=true"
            list = parseRadioBrowserJson(safeFetchText(tagUrl, maxBytes = 256 * 1024)?.bodyText.orEmpty())
        }
        // Prefer HTTPS streams because Android cleartextTrafficPermitted=false
        return list.sortedByDescending { it.uri.startsWith("https://", ignoreCase = true) }
    }

    private fun parseRadioBrowserJson(raw: String): List<OpenMediaItem> {
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        val out = ArrayList<OpenMediaItem>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val resolved = obj["url_resolved"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
            if (resolved.isBlank() || validatePublicHttpUrl(resolved) != null) continue
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { extractHost(resolved) }
                .take(72)
            val uuid = obj["stationuuid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { shortHash(resolved) }
            val country = obj["country"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val codec = obj["codec"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            val tags = obj["tags"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

            val noteParts = buildList {
                if (codec.isNotBlank()) add(codec.uppercase(Locale.ROOT))
                if (bitrate > 0) add("${bitrate}kbps")
                if (tags.isNotBlank()) add(tags.take(30))
            }
            out += OpenMediaItem(
                id = "rb_${uuid.take(12)}",
                kind = MediaKind.AUDIO,
                title = name,
                artistOrSource = if (country.isNotBlank()) "Radio Browser · $country" else "Radio Browser 开放电台",
                uri = resolved,
                coverNote = noteParts.joinToString(" · ").ifBlank { "开放网络电台直播" },
                licenseTag = "Open Radio",
            )
        }
        return out
    }

    private suspend fun searchInternetArchiveAudio(query: String): List<OpenMediaItem> = coroutineScope {
        val docs = queryInternetArchiveDocs(query, mediaType = "audio", rows = 6)
        docs.map { doc ->
            async {
                val file = resolveInternetArchiveMediaFile(doc.identifier, AUDIO_ARCHIVE_PRIORITY) ?: return@async null
                val directUrl = buildArchiveDownloadUrl(doc.identifier, file)
                if (validatePublicHttpUrl(directUrl) != null) return@async null
                val ext = extractExtension(file).uppercase(Locale.ROOT)
                OpenMediaItem(
                    id = "ia_a_${shortHash(doc.identifier)}",
                    kind = MediaKind.AUDIO,
                    title = doc.title.ifBlank { doc.identifier }.take(72),
                    artistOrSource = doc.creator.ifBlank { "Internet Archive" }.take(48),
                    uri = directUrl,
                    coverNote = "Internet Archive · ${ext.ifBlank { "AUDIO" }}",
                    licenseTag = "Archive 开放库",
                )
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun searchInternetArchiveVideos(query: String): List<OpenMediaItem> = coroutineScope {
        val docs = queryInternetArchiveDocs(query, mediaType = "movies", rows = 6)
        docs.map { doc ->
            async {
                val file = resolveInternetArchiveMediaFile(doc.identifier, VIDEO_ARCHIVE_PRIORITY) ?: return@async null
                val directUrl = buildArchiveDownloadUrl(doc.identifier, file)
                if (validatePublicHttpUrl(directUrl) != null) return@async null
                val ext = extractExtension(file).uppercase(Locale.ROOT)
                OpenMediaItem(
                    id = "ia_v_${shortHash(doc.identifier)}",
                    kind = MediaKind.VIDEO,
                    title = doc.title.ifBlank { doc.identifier }.take(72),
                    artistOrSource = doc.creator.ifBlank { "Internet Archive" }.take(48),
                    uri = directUrl,
                    coverNote = "Internet Archive 公开视频 · ${ext.ifBlank { "VIDEO" }}",
                    licenseTag = "Archive 开放库",
                )
            }
        }.awaitAll().filterNotNull()
    }

    private data class ArchiveDoc(
        val identifier: String,
        val title: String,
        val creator: String,
    )

    private fun queryInternetArchiveDocs(query: String, mediaType: String, rows: Int): List<ArchiveDoc> {
        val safeQ = query.replace("\"", " ").trim()
        val fullQuery = "($safeQ) AND mediatype:$mediaType"
        val url = "https://archive.org/advancedsearch.php" +
            "?q=${URLEncoder.encode(fullQuery, "UTF-8")}" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&rows=$rows&output=json"
        val raw = safeFetchText(url, maxBytes = 256 * 1024)?.bodyText.orEmpty()
        if (raw.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val docs = root["response"]?.jsonObject?.get("docs")?.jsonArray ?: return emptyList()
        return docs.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj["identifier"].asReadableText()
            if (id.isBlank()) return@mapNotNull null
            ArchiveDoc(
                identifier = id,
                title = obj["title"].asReadableText(),
                creator = obj["creator"].asReadableText(),
            )
        }
    }

    private fun resolveInternetArchiveMediaFile(identifier: String, extensionPriority: List<String>): String? {
        val metaUrl = "https://archive.org/metadata/${encodeUrlSegment(identifier)}"
        val raw = safeFetchText(metaUrl, maxBytes = 384 * 1024)?.bodyText.orEmpty()
        if (raw.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val files = root["files"]?.jsonArray ?: return null

        val candidates = ArrayList<Pair<Int, String>>()
        for (el in files) {
            val obj = el as? JsonObject ?: continue
            val name = obj["name"].asReadableText()
            if (name.isBlank() || name.startsWith(".") || name.contains("__ia_thumb", ignoreCase = true)) continue
            val ext = extractExtension(name)
            val priority = extensionPriority.indexOf(ext)
            if (priority < 0) continue
            // Slightly boost standard mobile-friendly mp4/mp3 over 64kb/ogv derivatives
            val bonus = when {
                name.endsWith("_512kb.mp4", ignoreCase = true) -> -1
                name.endsWith("_64kb.mp3", ignoreCase = true) -> 2
                else -> 0
            }
            candidates += (priority * 10 + bonus) to name
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private fun buildArchiveDownloadUrl(identifier: String, fileName: String): String {
        val encId = encodeUrlSegment(identifier)
        val encPath = fileName.split('/').joinToString("/") { encodeUrlSegment(it) }
        return "https://archive.org/download/$encId/$encPath"
    }

    private fun searchWikimediaVideos(query: String): List<OpenMediaItem> {
        val srSearch = URLEncoder.encode("$query filetype:video", "UTF-8")
        val searchUrl = "https://commons.wikimedia.org/w/api.php" +
            "?action=query&list=search&srnamespace=6&srsearch=$srSearch&format=json&srlimit=6"
        val raw = safeFetchText(searchUrl, maxBytes = 256 * 1024)?.bodyText.orEmpty()
        if (raw.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return emptyList()
        val fileTitles = hits.mapNotNull { el ->
            (el as? JsonObject)?.get("title").asReadableText().takeIf { it.startsWith("File:", ignoreCase = true) }
        }
        if (fileTitles.isEmpty()) return emptyList()

        // Single batched imageinfo lookup to resolve direct upload.wikimedia.org URLs & CC licenses
        val titlesParam = URLEncoder.encode(fileTitles.joinToString("|"), "UTF-8")
        val infoUrl = "https://commons.wikimedia.org/w/api.php" +
            "?action=query&titles=$titlesParam&prop=imageinfo&iiprop=url%7Cmime%7Cextmetadata&format=json"
        val infoRaw = safeFetchText(infoUrl, maxBytes = 384 * 1024)?.bodyText.orEmpty()
        val infoRoot = runCatching { json.parseToJsonElement(infoRaw).jsonObject }.getOrNull()
        val pages = infoRoot?.get("query")?.jsonObject?.get("pages")?.jsonObject

        val out = ArrayList<OpenMediaItem>()
        if (pages != null) {
            for ((pageKey, pageEl) in pages) {
                val pageObj = pageEl as? JsonObject ?: continue
                val titleRaw = pageObj["title"].asReadableText()
                val ii = pageObj["imageinfo"]?.jsonArray?.firstOrNull() as? JsonObject ?: continue
                val mediaUrl = ii["url"].asReadableText()
                if (mediaUrl.isBlank() || validatePublicHttpUrl(mediaUrl) != null) continue
                val mime = ii["mime"].asReadableText()
                val ext = extractExtension(mediaUrl)
                if (!mime.startsWith("video/", ignoreCase = true) && ext !in VIDEO_EXTENSIONS && ext != "ogv") {
                    continue
                }
                val extMeta = ii["extmetadata"] as? JsonObject
                val license = extMeta?.get("LicenseShortName")?.jsonObject?.get("value").asReadableText()
                    .ifBlank { "CC / Wikimedia" }
                    .take(18)
                val cleanTitle = titleRaw
                    .removePrefix("File:")
                    .substringBeforeLast('.')
                    .replace('_', ' ')
                    .trim()
                    .ifBlank { "Wikimedia 开放视频" }
                    .take(72)

                out += OpenMediaItem(
                    id = "wm_v_${pageKey.take(12)}",
                    kind = MediaKind.VIDEO,
                    title = cleanTitle,
                    artistOrSource = "Wikimedia Commons",
                    uri = mediaUrl,
                    coverNote = mime.ifBlank { "Wikimedia 开放视频" },
                    licenseTag = license,
                )
            }
        }
        return out
    }

    // ==================== Generic Webpage / RSS / M3U / M3U8 Crawler ====================

    private data class SafeFetchResult(
        val finalUrl: String,
        val contentType: String,
        val bodyText: String,
        val error: String? = null,
    )

    private fun safeFetchText(initialUrl: String, maxBytes: Int): SafeFetchResult? {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            val urlErr = validatePublicHttpUrl(currentUrl)
            if (urlErr != null) return SafeFetchResult(currentUrl, "", "", error = urlErr)
            val dnsErr = validateResolvedPublicHost(currentUrl)
            if (dnsErr != null) return SafeFetchResult(currentUrl, "", "", error = dnsErr)

            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", MEDIA_USER_AGENT)
                .header("Accept", "*/*")
                .get()
                .build()

            val result = runCatching {
                crawlerHttpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in 300..399) {
                        val loc = resp.header("Location")?.trim().orEmpty()
                        if (loc.isBlank()) {
                            return@use SafeFetchResult(currentUrl, "", "", error = "重定向目标为空（HTTP $code）")
                        }
                        val nextUrl = resolveRelativeUrl(currentUrl, loc)
                            ?: return@use SafeFetchResult(currentUrl, "", "", error = "无法解析重定向链接")
                        return@use SafeFetchResult(nextUrl, REDIRECT_SENTINEL, "")
                    }
                    if (!resp.isSuccessful) {
                        return@use SafeFetchResult(currentUrl, "", "", error = "目标站点返回 HTTP $code")
                    }
                    val contentType = resp.header("Content-Type").orEmpty()
                    val lowerCt = contentType.lowercase(Locale.ROOT)
                    // Avoid buffering large raw audio/video streams into memory
                    if (lowerCt.startsWith("audio/") || lowerCt.startsWith("video/")) {
                        return@use SafeFetchResult(currentUrl, contentType, "")
                    }
                    val body = resp.body ?: return@use SafeFetchResult(currentUrl, contentType, "")
                    val bytes = readBoundedBytes(body.byteStream(), maxBytes)
                    SafeFetchResult(currentUrl, contentType, bytes.toString(Charsets.UTF_8))
                }
            }.getOrElse { err ->
                return SafeFetchResult(currentUrl, "", "", error = "网络请求失败：${err.message?.take(64) ?: "连接超时"}")
            }

            if (result.contentType == REDIRECT_SENTINEL) {
                currentUrl = result.finalUrl
                redirects++
                continue
            }
            return result
        }
        return SafeFetchResult(currentUrl, "", "", error = "重定向次数过多，已安全终止")
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun extractMediaFromText(baseUrl: String, rawBody: String): List<OpenMediaItem> {
        val found = LinkedHashMap<String, OpenMediaItem>()
        val sourceHost = extractHost(baseUrl)
        val trimmed = rawBody.trim()

        fun addCandidate(rawCandidate: String, kindHint: MediaKind?, titleHint: String = "", noteHint: String = "") {
            val cleaned = cleanExtractedUrl(rawCandidate)
            if (cleaned.isBlank()) return
            val resolved = resolveRelativeUrl(baseUrl, cleaned) ?: return
            if (validatePublicHttpUrl(resolved) != null) return
            if (found.containsKey(resolved) || found.size >= MAX_CRAWL_RESULTS) return

            val ext = extractExtension(resolved)
            val kind = kindHint ?: classifyExtension(ext) ?: return
            val title = titleHint.trim().ifBlank { inferTitleFromUrl(resolved, kind) }.take(72)
            val note = noteHint.ifBlank {
                if (ext.isNotBlank()) "${ext.uppercase(Locale.ROOT)} · $sourceHost" else sourceHost
            }
            found[resolved] = OpenMediaItem(
                id = "crawl_${shortHash(resolved)}",
                kind = kind,
                title = title,
                artistOrSource = sourceHost,
                uri = resolved,
                coverNote = note,
                licenseTag = "网页提取",
            )
        }

        // 1. M3U / M3U8 Playlists
        if (trimmed.startsWith("#EXTM3U", ignoreCase = true) || extractExtension(baseUrl) in setOf("m3u", "m3u8")) {
            val isHlsManifest = trimmed.contains("#EXT-X-", ignoreCase = true)
            if (isHlsManifest) {
                // Keep the HLS master/media playlist URL itself as a directly playable VideoView stream!
                addCandidate(baseUrl, MediaKind.VIDEO, inferTitleFromUrl(baseUrl, MediaKind.VIDEO), "HLS M3U8 流媒体")
            }
            var pendingTitle = ""
            trimmed.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty()) return@forEach
                if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    pendingTitle = line.substringAfter(',', "").trim()
                } else if (!line.startsWith("#")) {
                    val ext = extractExtension(line)
                    // Skip raw HLS .ts/.m4s segment chunks when parsing an HLS playlist
                    if (isHlsManifest && ext in setOf("ts", "m4s", "key", "aac")) {
                        pendingTitle = ""
                        return@forEach
                    }
                    val kind = classifyExtension(ext) ?: if (isHlsManifest) MediaKind.VIDEO else MediaKind.AUDIO
                    addCandidate(line, kind, pendingTitle, if (isHlsManifest) "M3U8 播放列表" else "M3U 播放列表")
                    pendingTitle = ""
                }
            }
        }

        // 2. RSS / Atom <item> blocks with <enclosure>
        if (rawBody.contains("<enclosure", ignoreCase = true)) {
            RSS_ITEM_REGEX.findAll(rawBody).forEach { itemMatch ->
                val block = itemMatch.value
                val itemTitle = stripCdataAndTags(RSS_TITLE_REGEX.find(block)?.groupValues?.getOrNull(1).orEmpty())
                ENCLOSURE_TAG_REGEX.findAll(block).forEach { encMatch ->
                    val tag = encMatch.value
                    val encUrl = extractAttr(tag, "url")
                    val encType = extractAttr(tag, "type").lowercase(Locale.ROOT)
                    val kind = when {
                        encType.startsWith("audio/") -> MediaKind.AUDIO
                        encType.startsWith("video/") -> MediaKind.VIDEO
                        else -> classifyExtension(extractExtension(encUrl))
                    }
                    if (encUrl.isNotBlank() && kind != null) {
                        addCandidate(encUrl, kind, itemTitle, "RSS · ${encType.ifBlank { "媒体附件" }}")
                    }
                }
            }
            // Also catch standalone <enclosure> outside <item>
            ENCLOSURE_TAG_REGEX.findAll(rawBody).forEach { encMatch ->
                val tag = encMatch.value
                val encUrl = extractAttr(tag, "url")
                val encType = extractAttr(tag, "type").lowercase(Locale.ROOT)
                val kind = when {
                    encType.startsWith("audio/") -> MediaKind.AUDIO
                    encType.startsWith("video/") -> MediaKind.VIDEO
                    else -> classifyExtension(extractExtension(encUrl))
                }
                if (encUrl.isNotBlank() && kind != null) {
                    addCandidate(encUrl, kind, "", "RSS · ${encType.ifBlank { "媒体附件" }}")
                }
            }
        }

        // 3. HTML <audio>, <video>, <source> tags
        MEDIA_TAG_REGEX.findAll(rawBody).forEach { m ->
            val tagName = m.groupValues[1].lowercase(Locale.ROOT)
            val fullTag = m.value
            val src = extractAttr(fullTag, "src")
                .ifBlank { extractAttr(fullTag, "data-src") }
            if (src.isBlank()) return@forEach
            val typeAttr = extractAttr(fullTag, "type").lowercase(Locale.ROOT)
            val titleAttr = extractAttr(fullTag, "title")
            val kind = when {
                tagName == "audio" || typeAttr.startsWith("audio/") -> MediaKind.AUDIO
                tagName == "video" || typeAttr.startsWith("video/") || typeAttr.contains("mpegurl") -> MediaKind.VIDEO
                else -> classifyExtension(extractExtension(src))
            }
            if (kind != null) {
                addCandidate(src, kind, titleAttr, "<$tagName> 网页内嵌")
            }
        }

        // 4. OpenGraph <meta property="og:audio" / "og:video">
        META_TAG_REGEX.findAll(rawBody).forEach { m ->
            val fullTag = m.value
            val prop = extractAttr(fullTag, "property").lowercase(Locale.ROOT)
                .ifBlank { extractAttr(fullTag, "name").lowercase(Locale.ROOT) }
            val content = extractAttr(fullTag, "content")
            if (content.isBlank()) return@forEach
            when {
                prop == "og:audio" || prop == "og:audio:url" || prop == "og:audio:secure_url" ->
                    addCandidate(content, MediaKind.AUDIO, "", "OpenGraph 音频")
                prop == "og:video" || prop == "og:video:url" || prop == "og:video:secure_url" -> {
                    val ext = extractExtension(content)
                    if (ext in VIDEO_EXTENSIONS || ext == "m3u8") {
                        addCandidate(content, MediaKind.VIDEO, "", "OpenGraph 视频")
                    }
                }
            }
        }

        // 5. Direct absolute or quoted relative media URLs anywhere in HTML / JSON / text
        val unescapedJsonSlashes = rawBody.replace("\\/", "/")
        ABSOLUTE_MEDIA_URL_REGEX.findAll(unescapedJsonSlashes).forEach { m ->
            addCandidate(m.value, kindHint = null)
        }
        QUOTED_MEDIA_PATH_REGEX.findAll(unescapedJsonSlashes).forEach { m ->
            addCandidate(m.groupValues[1], kindHint = null)
        }

        return found.values.toList()
    }

    // ==================== SSRF Validation & URL Helpers ====================

    private fun normalizeInputUrl(raw: String): String {
        val t = raw.trim()
        if (t.isBlank()) return ""
        return if (!t.contains("://") && !t.startsWith("javascript:", true) && !t.startsWith("file:", true)) {
            "https://$t"
        } else {
            t
        }
    }

    internal fun validatePublicHttpUrl(rawUrl: String): String? {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) return "链接为空，请输入有效的公开 HTTP/HTTPS 地址"
        val lower = clean.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            val scheme = lower.substringBefore("://", "").take(16)
            return "安全策略仅允许 http / https 公开链接，已拦截：${scheme.ifBlank { "非法协议" }}"
        }
        val parsed = clean.toHttpUrlOrNull()
            ?: return "无法解析链接格式：$clean"
        val rawHost = parsed.host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (rawHost.isEmpty()) return "链接缺少有效主机名"
        if (isBlockedHostLiteral(rawHost)) {
            return "SSRF 安全策略已拦截内网或本机地址：$rawHost"
        }
        return null
    }

    private fun validateResolvedPublicHost(rawUrl: String): String? {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return "无法解析链接"
        val host = parsed.host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return "链接缺少主机名"
        if (isBlockedHostLiteral(host)) return "SSRF 安全策略已拦截内网或本机地址：$host"
        val addrs = runCatching { InetAddress.getAllByName(host) }.getOrNull()
        if (addrs == null || addrs.isEmpty()) {
            return "无法解析主机域名或 DNS 不可达：$host"
        }
        for (addr in addrs) {
            if (isBlockedInetAddress(addr)) {
                return "SSRF 安全策略已拦截解析到内网/环回段的域名：$host"
            }
        }
        return null
    }

    private fun isBlockedHostLiteral(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").substringBefore('%')
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
        if (h == "0.0.0.0" || h == "::1" || h == "::" || h == "0:0:0:0:0:0:0:1") return true
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.") || h.startsWith("0.")) {
            return true
        }
        // Check 172.16.0.0/12 (172.16.* .. 172.31.*) and 100.64.0.0/10 CGNAT
        val ipv4 = h.split('.')
        if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4[0].toInt()
            val b = ipv4[1].toInt()
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true
        }
        // IPv6 ULA (fc00::/7), link-local (fe80::/10), IPv4-mapped loopback/private (::ffff:...)
        if (h.contains(':')) {
            if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80") || h.startsWith("fe9") ||
                h.startsWith("fea") || h.startsWith("feb")
            ) {
                return true
            }
            if (h.startsWith("::ffff:")) {
                val mapped = h.removePrefix("::ffff:")
                if (isBlockedHostLiteral(mapped)) return true
                // Hex-encoded IPv4 in ::ffff:7f00:1 / ::ffff:a00:1 / ::ffff:c0a8:... / ::ffff:ac10:... / ::ffff:a9fe:...
                val hexParts = mapped.split(':')
                if (hexParts.size == 2) {
                    val hi = hexParts[0].toIntOrNull(16)
                    val lo = hexParts[1].toIntOrNull(16)
                    if (hi != null && lo != null) {
                        val o1 = (hi ushr 8) and 0xFF
                        val o2 = hi and 0xFF
                        val o3 = (lo ushr 8) and 0xFF
                        val o4 = lo and 0xFF
                        if (isBlockedHostLiteral("$o1.$o2.$o3.$o4")) return true
                    }
                }
            }
        }
        return false
    }

    private fun isBlockedInetAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
            addr.isAnyLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val o1 = b[0].toInt() and 0xFF
                val o2 = b[1].toInt() and 0xFF
                if (o1 == 0 || o1 == 10 || o1 == 127) return true
                if (o1 == 169 && o2 == 254) return true
                if (o1 == 192 && o2 == 168) return true
                if (o1 == 172 && o2 in 16..31) return true
                if (o1 == 100 && o2 in 64..127) return true
            }

            is Inet6Address -> {
                val b = addr.address
                val first = b[0].toInt() and 0xFF
                // fc00::/7 Unique Local Address
                if ((first and 0xFE) == 0xFC) return true
                // ::ffff:0:0/96 IPv4-mapped IPv6 address
                val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                    (b[10].toInt() and 0xFF) == 0xFF &&
                    (b[11].toInt() and 0xFF) == 0xFF
                if (isV4Mapped) {
                    val o1 = b[12].toInt() and 0xFF
                    val o2 = b[13].toInt() and 0xFF
                    if (o1 == 0 || o1 == 10 || o1 == 127) return true
                    if (o1 == 169 && o2 == 254) return true
                    if (o1 == 192 && o2 == 168) return true
                    if (o1 == 172 && o2 in 16..31) return true
                    if (o1 == 100 && o2 in 64..127) return true
                }
            }
        }
        return false
    }

    private fun resolveRelativeUrl(baseUrl: String, candidate: String): String? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", true) || trimmed.startsWith("javascript:", true)) {
            return null
        }
        val base = baseUrl.toHttpUrlOrNull() ?: return null
        return runCatching {
            val resolved = base.resolve(trimmed) ?: return null
            resolved.newBuilder().fragment(null).build().toString()
        }.getOrNull()
    }

    // ==================== Persistence & Seed Library ====================

    private fun loadOrSeedLibrary(): PersistedOpenMediaStore {
        synchronized(storeLock) {
            if (storeFile.isFile) {
                val parsed = runCatching {
                    json.decodeFromString(PersistedOpenMediaStore.serializer(), storeFile.readText(Charsets.UTF_8))
                }.getOrNull()
                if (parsed != null && (parsed.audio.isNotEmpty() || parsed.video.isNotEmpty())) {
                    return parsed
                }
            }
            val seeded = PersistedOpenMediaStore(
                version = 1,
                audio = starterAudioLibrary(),
                video = starterVideoLibrary(),
            )
            saveStoreLocked(seeded)
            return seeded
        }
    }

    private fun insertAndPersist(item: OpenMediaItem) {
        _state.update { st ->
            when (item.kind) {
                MediaKind.AUDIO -> st.copy(audioLibrary = listOf(item) + st.audioLibrary)
                MediaKind.VIDEO -> st.copy(videoLibrary = listOf(item) + st.videoLibrary)
            }
        }
        persistCurrentLibraryAsync()
    }

    private fun persistCurrentLibraryAsync() {
        val snapshot = PersistedOpenMediaStore(
            version = 1,
            audio = _state.value.audioLibrary,
            video = _state.value.videoLibrary,
        )
        scope.launch {
            synchronized(storeLock) {
                saveStoreLocked(snapshot)
            }
        }
    }

    private fun saveStoreLocked(store: PersistedOpenMediaStore) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val encoded = json.encodeToString(PersistedOpenMediaStore.serializer(), store)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun starterAudioLibrary(): List<OpenMediaItem> = listOf(
        OpenMediaItem(
            id = "seed_somafm_groovesalad",
            kind = MediaKind.AUDIO,
            title = "Groove Salad 轻电音专注电台",
            artistOrSource = "SomaFM Open Radio",
            uri = "https://ice1.somafm.com/groovesalad-128-mp3",
            coverNote = "24h 开放环境轻电音直播 · 专注与放松",
            licenseTag = "Open Radio",
        ),
        OpenMediaItem(
            id = "seed_somafm_dronezone",
            kind = MediaKind.AUDIO,
            title = "Drone Zone 星空冥想氛围台",
            artistOrSource = "SomaFM Open Radio",
            uri = "https://ice1.somafm.com/dronezone-128-mp3",
            coverNote = "极简太空氛围白噪音 · 深度阅读与助眠",
            licenseTag = "Open Radio",
        ),
        OpenMediaItem(
            id = "seed_wiki_gymnopedie",
            kind = MediaKind.AUDIO,
            title = "萨蒂 · 吉诺佩第第一号 (Gymnopédie No.1)",
            artistOrSource = "Wikimedia Commons",
            uri = "https://commons.wikimedia.org/wiki/Special:FilePath/Gymnopedie_No._1..ogg",
            coverNote = "Erik Satie 经典钢琴独奏 · 公共领域开放录音",
            licenseTag = "Public Domain",
        ),
        OpenMediaItem(
            id = "seed_wiki_moonlight",
            kind = MediaKind.AUDIO,
            title = "贝多芬 · 月光奏鸣曲 第一乐章",
            artistOrSource = "Wikimedia Commons",
            uri = "https://commons.wikimedia.org/wiki/Special:FilePath/Beethoven_Moonlight_1st_movement.ogg",
            coverNote = "Piano Sonata No. 14 · 维基共享开放曲库",
            licenseTag = "CC BY-SA",
        ),
    )

    private fun starterVideoLibrary(): List<OpenMediaItem> = listOf(
        OpenMediaItem(
            id = "seed_w3_sintel",
            kind = MediaKind.VIDEO,
            title = "Sintel 3D 奇幻动画预告 (HD)",
            artistOrSource = "Blender Foundation · W3C 公共镜像",
            uri = "https://media.w3.org/2010/05/sintel/trailer.mp4",
            coverNote = "Blender 经典 3D 短片 · 高速直连 MP4",
            licenseTag = "CC BY 3.0",
        ),
        OpenMediaItem(
            id = "seed_w3_bunny",
            kind = MediaKind.VIDEO,
            title = "Big Buck Bunny (Blender 3D 动画)",
            artistOrSource = "Blender Foundation · W3C 公共镜像",
            uri = "https://media.w3.org/2010/05/bunny/trailer.mp4",
            coverNote = "经典 3D 动画短片 · 秒开高清测试片源",
            licenseTag = "CC BY 3.0",
        ),
        OpenMediaItem(
            id = "seed_ia_bbb",
            kind = MediaKind.VIDEO,
            title = "Big Buck Bunny 完整版 (Archive)",
            artistOrSource = "Internet Archive · Blender",
            uri = "https://archive.org/download/BigBuckBunny_328/BigBuckBunny_512kb.mp4",
            coverNote = "完整版 3D 动画短片 · 互联网档案馆",
            licenseTag = "CC BY 3.0",
        ),
    )

    // ==================== Misc Utility Helpers ====================

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull()

    private fun pickRandomOther(list: List<OpenMediaItem>, excludeIdx: Int): OpenMediaItem {
        if (list.size <= 1) return list.first()
        var pick = Random.nextInt(list.size)
        if (pick == excludeIdx) {
            pick = (pick + 1) % list.size
        }
        return list[pick]
    }

    private fun dedupMediaItems(items: List<OpenMediaItem>): List<OpenMediaItem> {
        val seen = LinkedHashSet<String>()
        return items.filter { seen.add(it.uri) }
    }

    private fun classifyExtension(ext: String): MediaKind? = when (ext.lowercase(Locale.ROOT)) {
        in AUDIO_EXTENSIONS -> MediaKind.AUDIO
        in VIDEO_EXTENSIONS, "ogv" -> MediaKind.VIDEO
        else -> null
    }

    private fun extractExtension(urlOrPath: String): String {
        val clean = urlOrPath.substringBefore('#').substringBefore('?')
        val lastSeg = clean.substringAfterLast('/')
        if (!lastSeg.contains('.')) return ""
        return lastSeg.substringAfterLast('.').lowercase(Locale.ROOT)
    }

    private fun extractHost(url: String): String =
        url.toHttpUrlOrNull()?.host?.takeIf { it.isNotBlank() } ?: "开放源"

    private fun inferTitleFromUrl(url: String, kind: MediaKind): String {
        val seg = url.substringBefore('#').substringBefore('?').substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
        val stem = decoded.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        return stem.ifBlank {
            val host = extractHost(url)
            if (kind == MediaKind.AUDIO) "$host 音频流" else "$host 视频流"
        }.take(68)
    }

    private fun cleanExtractedUrl(raw: String): String = raw
        .trim()
        .replace("&amp;", "&")
        .replace("&#38;", "&")
        .replace("\\u0026", "&")
        .trimEnd('.', ',', ';', ')', ']', '"', '\'')

    private fun extractAttr(tag: String, attrName: String): String {
        val rx = Regex("""\b${Regex.escape(attrName)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        val m = rx.find(tag) ?: return ""
        return (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).trim()
    }

    private fun stripCdataAndTags(raw: String): String = raw
        .replace("<![CDATA[", "")
        .replace("]]>", "")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun encodeUrlSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun shortHash(input: String): String =
        Integer.toHexString(input.hashCode()).padStart(8, '0')

    private fun formatMediaError(uri: String, what: Int, extra: Int): String {
        val base = when (extra) {
            MediaPlayer.MEDIA_ERROR_IO -> "网络读取失败，请检查网络连接或切换音频源"
            MediaPlayer.MEDIA_ERROR_MALFORMED -> "音频流格式异常，解码器无法解析"
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> "当前设备原生解码器不支持该音频编码"
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> "连接流媒体超时，请稍后重试"
            else -> "音频播放出错（code=$what/$extra），请重试或切换曲目"
        }
        return if (uri.startsWith("http://", ignoreCase = true)) {
            "$base（提示：系统默认禁止明文 HTTP，优先使用 HTTPS 链接）"
        } else {
            base
        }
    }

    private fun formatSpeedText(speed: Float): String {
        val num = if (speed % 1f == 0f) {
            String.format(Locale.ROOT, "%.1f", speed)
        } else {
            String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
        }
        return "${num}×"
    }

    private fun JsonElement?.asReadableText(): String = when (this) {
        is JsonPrimitive -> this.contentOrNull?.trim().orEmpty()
        is JsonArray -> this.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .joinToString(" / ")
        else -> ""
    }

    companion object {
        const val MEDIA_USER_AGENT = "SolNextMedia/9.6 (Android; Hi-Res 32-bit Float Media Player)"
        private const val PREFS_RESUME = "sol_open_media_resume_v1"
        private const val PREFS_DSP = "sol_hires_dsp_v1"
        private const val KEY_DSP_PRESET = "dsp_eq_preset"
        private const val KEY_DSP_BANDS = "dsp_eq_bands10"
        private const val KEY_DSP_CROSSFEED = "dsp_bs2b_crossfeed"
        private const val KEY_DSP_WIDTH = "dsp_stereo_width"
        private const val KEY_DSP_BALANCE = "dsp_stereo_balance"
        private const val KEY_DSP_LUFS_NORM = "dsp_lufs_norm"
        private const val KEY_DSP_LIMITER = "dsp_true_peak_limiter"
        private const val KEY_DSP_DITHER = "dsp_tpdf_dither24"
        private const val KEY_DSP_ADAPTIVE = "dsp_adaptive_autotune_v2"
        private const val KEY_DSP_DOLBY = "dsp_dolby_spatial_v2"
        private const val KEY_DSP_HIFI = "dsp_hifi_pure_v2"
        private const val KEY_DSP_ULTRA = "dsp_ultra_master_v2"
        private const val KEY_VIDEO_PICTURE_MODE = "dsp_video_picture_mode_v2"
        private const val SLEEP_FADE_OUT_MS = 10_000L
        private const val MEDIA_DUCK_VOLUME_FACTOR = 0.25f
        private const val RESUME_MIN_MS = 5_000L
        private const val RESUME_TAIL_MARGIN_MS = 10_000L
        private const val MAX_RESUME_ENTRIES = 150
        private const val MAX_CRAWL_BYTES = 512 * 1024
        private const val MAX_CRAWL_RESULTS = 40
        private const val MAX_REDIRECTS = 4
        private const val MAX_MEDIA_REDIRECT_HOPS = 5
        private const val REDIRECT_SENTINEL = "__SOL_REDIRECT__"

        private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "ogg", "opus", "m4a", "wav", "aac")
        private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mkv", "m3u8")

        private val AUDIO_ARCHIVE_PRIORITY = listOf("mp3", "m4a", "ogg", "opus", "flac", "wav", "aac")
        private val VIDEO_ARCHIVE_PRIORITY = listOf("mp4", "webm", "ogv")

        private val RSS_ITEM_REGEX = Regex("""<item\b[^>]*>[\s\S]*?</item>""", RegexOption.IGNORE_CASE)
        private val RSS_TITLE_REGEX = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        private val ENCLOSURE_TAG_REGEX = Regex("""<enclosure\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val MEDIA_TAG_REGEX = Regex("""<(audio|video|source)\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val META_TAG_REGEX = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)

        private val ABSOLUTE_MEDIA_URL_REGEX = Regex(
            """https?://[^\s"'<>\\)]+\.(?:mp3|flac|ogg|opus|m4a|wav|aac|mp4|webm|mkv|m3u8)(?:\?[^\s"'<>\\)]*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val QUOTED_MEDIA_PATH_REGEX = Regex(
            """["']([^"'<>\s]+\.(?:mp3|flac|ogg|opus|m4a|wav|aac|mp4|webm|mkv|m3u8)(?:\?[^"'<>\s]*)?)["']""",
            RegexOption.IGNORE_CASE,
        )

        @Volatile
        private var instance: SolOpenMediaEngine? = null

        fun get(context: Context): SolOpenMediaEngine {
            return instance ?: synchronized(this) {
                instance ?: SolOpenMediaEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
