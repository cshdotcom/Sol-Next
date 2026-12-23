/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.Display
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * **Sol Flagship SoC Hardware Adaptation & Acceleration Profile (`SolSocProfileEngine`)**
 *
 * Deep hardware-topology & thermal-envelope tuning across all 4 flagship Android mobile SoC families:
 *  - **Qualcomm Snapdragon** (8 Elite / 8 Gen 5 / 8 Gen 4 / 8 Gen 3 / 8 Gen 2 / 8s / 7+):
 *    Oryon 2+6 All-Big-Core & Kryo clusters, Adreno 830/750 GPU, Hexagon NPU, Armv9 XNNPACK/KleidiAI FP16.
 *  - **MediaTek Dimensity (联发科 / 天玑)** (9500 / 9400+ / 9400 / 9300+ / 9300 / 8400 / 8300 / 8200):
 *    All-Big-Core (全大核 Cortex-X930/X925/X4 + A725/A720), Immortalis-G925 GPU, MediaTek APU NPU.
 *  - **Samsung Exynos (三星猎户座)** (2600 / 2500 / 2400 / 1580 / 1480 / 2200):
 *    Deca-Core (10核) & Big.LITTLE prime-cluster isolation, AMD Xclipse RDNA GPU, Exynos NPU.
 *  - **Generic / Tensor / Kirin** safe balanced baseline.
 */
object SolSocProfileEngine {
    enum class Vendor(val labelZh: String) {
        QUALCOMM_SNAPDRAGON("高通骁龙"),
        MEDIATEK_DIMENSITY("联发科天玑"),
        SAMSUNG_EXYNOS("三星猎户座"),
        GENERIC("通用ARM64"),
    }

    enum class Tier(val labelZh: String) {
        ULTRA_FLAGSHIP("旗舰全大核"),
        FLAGSHIP("旗舰"),
        PERFORMANCE("次旗舰"),
        BALANCED("均衡"),
    }

    data class SocProfile(
        val vendor: Vendor,
        val tier: Tier,
        val displayName: String,
        val isAllBigCore: Boolean,
        val isDecaCore: Boolean,
        val turboThreads: Int,
        val visionThreads: Int,
        val swarmThreads: Int,
        val onnxIntraThreads: Int,
        val preferXnnpack: Boolean,
        val allowNnapiBelowApi35: Boolean,
        val preferGpuLoadUpHint: Boolean,
        val adpfBurstMarginNs: Long,
        val fallbackModerateThermal: Float,
        val fallbackSevereThermal: Float,
    )

    /** Pure JVM-testable SoC classifier supporting Snapdragon, Dimensity/MediaTek, and Exynos families. */
    fun classify(
        socManufacturer: String,
        socModel: String,
        hardware: String,
        board: String,
        cpuCores: Int,
    ): SocProfile {
        val mfr = socManufacturer.trim().lowercase()
        val model = socModel.trim().lowercase()
        val hw = hardware.trim().lowercase()
        val brd = board.trim().lowercase()
        val combined = "$mfr $model $hw $brd"
        val cores = cpuCores.coerceAtLeast(2)

        // 1. Qualcomm Snapdragon (高通骁龙)
        val isQualcomm = mfr.contains("qti") || mfr.contains("qualcomm") ||
            Regex("""\b(?:sm\d{4}|sdm\d{3,4}|qcom|lahaina|taro|kalama|pineapple|sun|canoe|pakala|crow|cliffs)\b""").containsMatchIn(combined)
        if (isQualcomm) {
            val isElite = Regex("""\b(?:sm8750|sm8850|sm8950|sun|canoe|pakala|8\s*elite|8\s*gen\s*[45])\b""").containsMatchIn(combined)
            val isFlagship8 = isElite || Regex("""\b(?:sm8650|sm8550|sm8475|sm8450|pineapple|kalama|taro|8\s*gen\s*[23])\b""").containsMatchIn(combined)
            val isSubFlagship = Regex("""\b(?:sm8635|sm8735|sm7675|sm7550|cliffs|crow|8s\s*gen|7\+\s*gen)\b""").containsMatchIn(combined)
            return when {
                isElite -> SocProfile(
                    vendor = Vendor.QUALCOMM_SNAPDRAGON,
                    tier = Tier.ULTRA_FLAGSHIP,
                    displayName = "高通骁龙 8 Elite",
                    isAllBigCore = true,
                    isDecaCore = false,
                    turboThreads = cores.coerceIn(5, 6),
                    visionThreads = 4,
                    swarmThreads = 4,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_200_000L,
                    fallbackModerateThermal = 0.80f,
                    fallbackSevereThermal = 0.90f,
                )
                isFlagship8 -> SocProfile(
                    vendor = Vendor.QUALCOMM_SNAPDRAGON,
                    tier = Tier.FLAGSHIP,
                    displayName = "高通骁龙 8 系旗舰",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(4, 6),
                    visionThreads = 4,
                    swarmThreads = 4,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_400_000L,
                    fallbackModerateThermal = 0.78f,
                    fallbackSevereThermal = 0.88f,
                )
                isSubFlagship -> SocProfile(
                    vendor = Vendor.QUALCOMM_SNAPDRAGON,
                    tier = Tier.PERFORMANCE,
                    displayName = "高通骁龙次旗舰",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(4, 5),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_300_000L,
                    fallbackModerateThermal = 0.77f,
                    fallbackSevereThermal = 0.87f,
                )
                else -> SocProfile(
                    vendor = Vendor.QUALCOMM_SNAPDRAGON,
                    tier = Tier.BALANCED,
                    displayName = "高通骁龙",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(3, 5),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 3,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = false,
                    adpfBurstMarginNs = 2_000_000L,
                    fallbackModerateThermal = 0.76f,
                    fallbackSevereThermal = 0.86f,
                )
            }
        }

        // 2. MediaTek Dimensity / Helio (联发科 / 天玑)
        val isMediaTek = mfr.contains("mediatek") || mfr.contains("mtk") ||
            Regex("""\b(?:mt6\d{3}[a-z]?|dimensity|天玑|helio)\b""").containsMatchIn(combined)
        if (isMediaTek) {
            val isAllBigDimensity = Regex("""\b(?:mt6993|mt6991|mt6989|mt6899|dimensity\s*(?:9500|9400|9300|8400))\b""").containsMatchIn(combined)
            val isFlagshipDimensity = isAllBigDimensity || Regex("""\b(?:mt6985|mt6983|mt6897|dimensity\s*(?:9200|9000|8300|8350))\b""").containsMatchIn(combined)
            val isPerfDimensity = Regex("""\b(?:mt6896|mt6895|mt6893|mt6886|dimensity\s*(?:8200|8100|8050|7300|7200))\b""").containsMatchIn(combined)
            return when {
                isAllBigDimensity -> SocProfile(
                    vendor = Vendor.MEDIATEK_DIMENSITY,
                    tier = Tier.ULTRA_FLAGSHIP,
                    displayName = "天玑全大核旗舰",
                    isAllBigCore = true,
                    isDecaCore = false,
                    turboThreads = cores.coerceIn(6, 7),
                    visionThreads = 5,
                    swarmThreads = 4,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 1_800_000L,
                    fallbackModerateThermal = 0.76f,
                    fallbackSevereThermal = 0.87f,
                )
                isFlagshipDimensity -> SocProfile(
                    vendor = Vendor.MEDIATEK_DIMENSITY,
                    tier = Tier.FLAGSHIP,
                    displayName = "联发科天玑旗舰",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(4, 6),
                    visionThreads = 4,
                    swarmThreads = 4,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_000_000L,
                    fallbackModerateThermal = 0.76f,
                    fallbackSevereThermal = 0.86f,
                )
                isPerfDimensity -> SocProfile(
                    vendor = Vendor.MEDIATEK_DIMENSITY,
                    tier = Tier.PERFORMANCE,
                    displayName = "联发科天玑性能芯",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(4, 5),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 3,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = false,
                    adpfBurstMarginNs = 2_000_000L,
                    fallbackModerateThermal = 0.75f,
                    fallbackSevereThermal = 0.85f,
                )
                else -> SocProfile(
                    vendor = Vendor.MEDIATEK_DIMENSITY,
                    tier = Tier.BALANCED,
                    displayName = "联发科处理器",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(3, 4),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 3,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = false,
                    preferGpuLoadUpHint = false,
                    adpfBurstMarginNs = 1_800_000L,
                    fallbackModerateThermal = 0.74f,
                    fallbackSevereThermal = 0.85f,
                )
            }
        }

        // 3. Samsung Exynos (三星猎户座)
        val isExynos = mfr.contains("samsung") || mfr.contains("exynos") || mfr.contains("s.lsi") ||
            Regex("""\b(?:s5e\d{4}|exynos\s*\d{3,4}|erd\d{4}|universal\d{4})\b""").containsMatchIn(combined)
        if (isExynos) {
            val isDecaFlagship = cores >= 10 || Regex("""\b(?:s5e9965|s5e9955|s5e9945|erd9965|erd9955|erd9945|exynos\s*(?:2600|2500|2400))\b""").containsMatchIn(combined)
            val isFlagshipExynos = isDecaFlagship || Regex("""\b(?:s5e9925|exynos\s*(?:2200|2100|1580))\b""").containsMatchIn(combined)
            return when {
                isDecaFlagship -> SocProfile(
                    vendor = Vendor.SAMSUNG_EXYNOS,
                    tier = Tier.ULTRA_FLAGSHIP,
                    displayName = "三星猎户座旗舰",
                    isAllBigCore = false,
                    isDecaCore = true,
                    // Isolate latency-critical work strictly onto Prime + High-Perf A720/A725 clusters (never spill onto A520 little cores!)
                    turboThreads = 6,
                    visionThreads = 4,
                    swarmThreads = 4,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_000_000L,
                    fallbackModerateThermal = 0.75f,
                    fallbackSevereThermal = 0.86f,
                )
                isFlagshipExynos -> SocProfile(
                    vendor = Vendor.SAMSUNG_EXYNOS,
                    tier = Tier.FLAGSHIP,
                    displayName = "三星猎户座 Exynos",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(4, 5),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 4,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = true,
                    preferGpuLoadUpHint = true,
                    adpfBurstMarginNs = 2_000_000L,
                    fallbackModerateThermal = 0.74f,
                    fallbackSevereThermal = 0.85f,
                )
                else -> SocProfile(
                    vendor = Vendor.SAMSUNG_EXYNOS,
                    tier = Tier.BALANCED,
                    displayName = "三星猎户座",
                    isAllBigCore = false,
                    isDecaCore = false,
                    turboThreads = (cores - 2).coerceIn(3, 4),
                    visionThreads = 3,
                    swarmThreads = 3,
                    onnxIntraThreads = 3,
                    preferXnnpack = true,
                    allowNnapiBelowApi35 = false,
                    preferGpuLoadUpHint = false,
                    adpfBurstMarginNs = 1_800_000L,
                    fallbackModerateThermal = 0.74f,
                    fallbackSevereThermal = 0.85f,
                )
            }
        }

        return SocProfile(
            vendor = Vendor.GENERIC,
            tier = if (cores >= 8) Tier.PERFORMANCE else Tier.BALANCED,
            displayName = "ARM64 多核",
            isAllBigCore = false,
            isDecaCore = false,
            turboThreads = (cores - 1).coerceIn(4, 6),
            visionThreads = (cores / 2).coerceIn(3, 4),
            swarmThreads = (cores / 2).coerceIn(3, 4),
            onnxIntraThreads = cores.coerceIn(2, 4),
            preferXnnpack = true,
            allowNnapiBelowApi35 = true,
            preferGpuLoadUpHint = false,
            adpfBurstMarginNs = 2_200_000L,
            fallbackModerateThermal = 0.78f,
            fallbackSevereThermal = 0.88f,
        )
    }

    val current: SocProfile by lazy {
        val mfr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.orEmpty() else ""
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else ""
        classify(
            socManufacturer = mfr,
            socModel = model,
            hardware = Build.HARDWARE.orEmpty(),
            board = Build.BOARD.orEmpty(),
            cpuCores = Runtime.getRuntime().availableProcessors(),
        )
    }

    /**
     * Configures an Android ONNX Runtime [ai.onnxruntime.OrtSession.SessionOptions] with SoC-optimal
     * thread isolation, zero-spin idle power policy, XNNPACK (Armv9 KleidiAI FP16/NEON SIMD), and
     * NNAPI hardware NPU delegation on API 30-34 (where Hexagon HTP / MediaTek APU / Exynos NPU shine).
     */
    fun configureOrtSessionOptions(opts: ai.onnxruntime.OrtSession.SessionOptions) {
        val p = current
        opts.setIntraOpNumThreads(p.onnxIntraThreads)
        opts.setInterOpNumThreads(1)
        opts.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setMemoryPatternOptimization(true)
        opts.setCPUArenaAllocator(true)
        runCatching { opts.addConfigEntry("session.intra_op.allow_spinning", "0") }
        runCatching { opts.addConfigEntry("session.inter_op.allow_spinning", "0") }
        if (p.preferXnnpack) {
            runCatching {
                opts.addXnnpack(mapOf("intra_op_num_threads" to p.onnxIntraThreads.toString()))
            }
        }
        // On Android 11-14 (API 30-34), NNAPI bridges to Hexagon HTP / MediaTek APU / Exynos NPU;
        // on Android 15/16+ (API >= 35), NNAPI is deprecated and XNNPACK/KleidiAI is faster and safer.
        if (p.allowNnapiBelowApi35 && Build.VERSION.SDK_INT in Build.VERSION_CODES.R until Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { opts.addNnapi() }
        }
    }
}

/**
 * Official Android 12–17 ADPF (`PerformanceHintManager.Session` + `WorkDuration` + `CPU_LOAD_UP`
 * hint + dynamic display-Hz budget + thermally paced worker pools + predictive
 * `ThermalHeadroomForecast`) dedicated to accelerating Sol Next's REAL hot paths across
 * Qualcomm Snapdragon, MediaTek Dimensity, and Samsung Exynos flagship SoCs:
 *  - Rust v3.30 zero-copy screenshot analysis, Set-of-Mark grid overlay & UI-tree pruning
 *  - 896p WebP encoding & on-demand ML Kit OCR / SolQrEngine vision fallback
 *  - Active Micro-DSL / SSE execution bursts (with zero idle battery overhead once task finishes)
 */
object SolAdpfEngine {
    data class State(
        val adpfSupported: Boolean = false,
        val targetHz: Int = 120,
        val thermalHeadroomPct: Int = 100,
        val activeSessionActive: Boolean = false,
        val turboBurstCount: Long = 0L,
        val label: String = "120Hz · ADPF",
    )

    enum class BoostProfile {
        STANDARD,
        GAME_60HZ_REFLEX,
    }

    enum class ThermalTier {
        COOL,
        WARM_EFFICIENCY,
        SEVERE_THROTTLED,
    }

    private const val HINT_CPU_LOAD_UP = 0
    private const val HINT_CPU_LOAD_RESET = 2
    private const val HINT_CPU_LOAD_RESUME = 4
    private const val HINT_GPU_LOAD_UP = 5
    private const val THERMAL_RECHECK_INTERVAL_MS = 15_000L

    @Volatile private var detectedDisplayMaxHz: Int = 120
    @Volatile private var targetWorkDurationNs: Long = SolAndroid17Compat.computeTargetWorkDurationNs(120)

    private val sessionSendHintMethod: Method? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@lazy null
        runCatching {
            PerformanceHintManager.Session::class.java.getMethod("sendHint", Int::class.javaPrimitiveType)
        }.getOrNull() ?: runCatching {
            PerformanceHintManager.Session::class.java.getDeclaredMethod("sendHint", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private class WorkDurationBridge(
        val ctor: Constructor<*>,
        val setStartTsNs: Method?,
        val setTotalNs: Method,
        val setCpuNs: Method?,
        val reportMethod: Method,
    )

    private val workDurationBridge: WorkDurationBridge? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@lazy null
        runCatching {
            val wdCls = Class.forName("android.os.WorkDuration")
            val ctor = wdCls.getConstructor()
            val setStart = runCatching {
                wdCls.getMethod("setWorkPeriodStartTimestampNanos", Long::class.javaPrimitiveType)
            }.getOrNull()
            val setTotal = wdCls.getMethod("setActualTotalDurationNanos", Long::class.javaPrimitiveType)
            val setCpu = runCatching {
                wdCls.getMethod("setActualCpuDurationNanos", Long::class.javaPrimitiveType)
            }.getOrNull()
            val report = PerformanceHintManager.Session::class.java.getMethod("reportActualWorkDuration", wdCls)
            WorkDurationBridge(ctor, setStart, setTotal, setCpu, report)
        }.getOrNull()
    }

    private val thermalHeadroomForecastMethod: Method? by lazy {
        if (Build.VERSION.SDK_INT < SolAndroid17Compat.ANDROID_16_API) return@lazy null
        runCatching {
            PowerManager::class.java.methods.firstOrNull { m ->
                m.name == "getThermalHeadroomForecast" && (
                    m.parameterTypes.isEmpty() ||
                        (m.parameterTypes.size == 1 && m.parameterTypes[0] == Int::class.javaPrimitiveType)
                    )
            }
        }.getOrNull()
    }

    private val getThermalHeadroomThresholdsMethod: Method? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@lazy null
        runCatching {
            PowerManager::class.java.getMethod("getThermalHeadroomThresholds")
        }.getOrNull()
    }

    private val turboThreadCounter = AtomicInteger(0)
    private val registeredTurboTids = CopyOnWriteArraySet<Int>()
    private val sessionLock = Any()
    private val activeOwners = ConcurrentHashMap<String, BoostProfile>()
    private val _thermalTier = MutableStateFlow(ThermalTier.COOL)
    val thermalTier: StateFlow<ThermalTier> = _thermalTier.asStateFlow()
    @Volatile private var activeHintSession: PerformanceHintManager.Session? = null
    @Volatile private var cachedAppContext: Context? = null
    @Volatile private var thermalThrottled: Boolean = false
    @Volatile private var lastThermalCheckMs: Long = 0L
    private val burstCount = AtomicLong(0L)
    private var lastHeadroom: Float? = null // guarded by sessionLock

    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val socProfile: SolSocProfileEngine.SocProfile get() = SolSocProfileEngine.current
    private val initialPlan = ComputePlan.select(cpuCores, ThermalTier.COOL)
    private var memoryLimited = false
    private var trimUntil = 0L
    private var jankUntil = 0L

    // Sampled once per frame window, never on the UI thread. Pool resizing preserves queued work.
    internal fun setMemoryClass(lowRam: Boolean) = synchronized(sessionLock) {
        memoryLimited = lowRam
        applyComputePlan(_thermalTier.value, SystemClock.elapsedRealtime())
    }

    internal fun noteMobilePressure(memory: Boolean, jank: Boolean) = synchronized(sessionLock) {
        val now = SystemClock.elapsedRealtime()
        if (memory) trimUntil = now + 30_000
        if (jank) jankUntil = now + 4_000
        applyComputePlan(_thermalTier.value, now)
    }

    private fun applyComputePlan(thermal: ThermalTier, now: Long) {
        val tier = if (jankUntil > now && thermal == ThermalTier.COOL) ThermalTier.WARM_EFFICIENCY else thermal
        val plan = ComputePlan.select(cpuCores, tier, memoryLimited, trimUntil > now)
        if (cpuPool.maximumPoolSize != plan.cpu) cpuPool.resize(plan.cpu)
        if (capturePool.maximumPoolSize != plan.capture) capturePool.resize(plan.capture)
        if (swarmPool.maximumPoolSize != plan.swarm) swarmPool.resize(plan.swarm)
    }
    private val cpuPool = workerPool(initialPlan.cpu, "sol-core-cpu", Process.THREAD_PRIORITY_DEFAULT)
    private val capturePool = workerPool(initialPlan.capture, "sol-core-percept", Process.THREAD_PRIORITY_MORE_FAVORABLE)
    private val swarmPool = workerPool(initialPlan.swarm, "sol-core-swarm", Process.THREAD_PRIORITY_LESS_FAVORABLE)
    val turboCoreCount: Int get() = cpuPool.maximumPoolSize
    val visionCoreCount: Int get() = cpuPool.maximumPoolSize
    val swarmCoreCount: Int get() = swarmPool.maximumPoolSize

    private fun workerPool(threads: Int, prefix: String, nice: Int) = ComputePool(threads) { runnable ->
        Thread({
            // Only the frame/UI threads need display priority. Let Android place
            // compute workers on the available cores, including on all-big-core SoCs.
            runCatching { Process.setThreadPriority(nice) }
            val tid = if (nice < 0) runCatching { Process.myTid() }.getOrDefault(0) else 0
            if (tid > 0) registerHotThread(tid)
            try {
                runnable.run()
            } finally {
                if (tid > 0) unregisterHotThread(tid)
            }
        }, "$prefix-${turboThreadCounter.incrementAndGet()}").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    // A shared queue keeps OCR, scaling and native analysis within one CPU budget.
    // Capture IPC and potentially blocking model calls each have a separate lane.
    val coreTurboDispatcher: CoroutineDispatcher = cpuPool.asCoroutineDispatcher()
    val visionOcrDispatcher: CoroutineDispatcher = coreTurboDispatcher
    val perceptionDispatcher: CoroutineDispatcher = capturePool.asCoroutineDispatcher()
    val swarmDispatcher: CoroutineDispatcher = swarmPool.asCoroutineDispatcher()

    /** Registers any latency-critical native thread (UI main thread, VirtualDisplay GPU thread) into ADPF. */
    fun registerHotThread(tid: Int) {
        if (tid > 0 && registeredTurboTids.add(tid)) {
            syncSessionThreadsLocked()
        }
    }

    /** Unregisters a destroyed worker thread TID (e.g., when VirtualDisplay shuts down). */
    fun unregisterHotThread(tid: Int) {
        if (tid > 0 && registeredTurboTids.remove(tid)) {
            syncSessionThreadsLocked()
        }
    }

    /**
     * Begins (or upgrades) an active ADPF hardware performance boost session for a running Sol task,
     * multi-screen slot, or 60Hz game visual-servo owner.
     *
     * Multi-owner reference-counted (`activeOwners`) and thermally calibrated via Android 15–17
     * `PowerManager.getThermalHeadroomThresholds()` with 15s hysteresis re-evaluation; closes
     * cleanly when the last owner finishes in [endTaskBoost] for 0% idle battery drain.
     */
    @JvmOverloads
    fun beginTaskBoost(
        context: Context,
        ownerId: String,
        profile: BoostProfile = BoostProfile.STANDARD,
    ) {
        val app = context.applicationContext
        cachedAppContext = app
        val cleanOwner = ownerId.trim().ifEmpty { "default" }
        synchronized(sessionLock) {
            activeOwners[cleanOwner] = profile
            val tier = refreshThermalTierIfDueLocked(app)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            if (tier == ThermalTier.SEVERE_THROTTLED) {
                closeSessionLocked()
                return
            }
            if (activeHintSession == null) {
                createSessionLocked(app)
            }
            applyThermalBudgetToSessionLocked(app, tier)
            pulseLoadForActiveOwnersLocked(tier)
        }
    }

    /** Releases [ownerId]'s ADPF boost lease; closes the hardware Hint Session only when ALL owners finish. */
    fun endTaskBoost(ownerId: String? = null) {
        synchronized(sessionLock) {
            if (ownerId == null) {
                activeOwners.clear()
            } else {
                activeOwners.remove(ownerId.trim().ifEmpty { "default" })
            }
            if (activeOwners.isEmpty()) {
                closeSessionLocked()
            }
        }
    }

    fun activeOwnerCount(): Int = activeOwners.size

    /** Do not count a batch coordinator as another display. */
    fun activeSlotCount(): Int = activeOwners.keys.count { it.startsWith("vd/") }

    fun hasReflexOwner(): Boolean = activeOwners.values.any { it == BoostProfile.GAME_60HZ_REFLEX }

    /** Signals Android 15/16/17 ADPF `CPU_LOAD_UP` (plus `GPU_LOAD_UP` for reflex owners) with 15s thermal re-check. */
    fun pulseCpuLoadUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        synchronized(sessionLock) {
            val app = cachedAppContext
            val tier = if (app != null) refreshThermalTierIfDueLocked(app) else _thermalTier.value
            if (tier == ThermalTier.SEVERE_THROTTLED) return
            if (activeHintSession == null && activeOwners.isNotEmpty() && app != null) {
                createSessionLocked(app)
                applyThermalBudgetToSessionLocked(app, tier)
            }
            pulseLoadForActiveOwnersLocked(tier)
        }
    }

    /** Explicitly signals both `CPU_LOAD_UP` and `GPU_LOAD_UP` for 60Hz game/reflex bursts when thermally cool. */
    fun pulseGpuAndCpuLoadUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        synchronized(sessionLock) {
            val app = cachedAppContext
            val tier = if (app != null) refreshThermalTierIfDueLocked(app) else _thermalTier.value
            if (tier == ThermalTier.SEVERE_THROTTLED) return
            if (activeHintSession == null && activeOwners.isNotEmpty() && app != null) {
                createSessionLocked(app)
                applyThermalBudgetToSessionLocked(app, tier)
            }
            pulseLoadForActiveOwnersLocked(tier, includeGpu = true)
        }
    }

    /** Reports actual hot-path duration to the SoC EAS kernel scheduler so Prime/Big cores stay clocked appropriately. */
    fun reportHotWork(actualDurationNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || actualDurationNs <= 0L) return
        val app = cachedAppContext
        synchronized(sessionLock) {
            if (app != null) {
                val now = SystemClock.elapsedRealtime()
                if (lastThermalCheckMs == 0L || (now - lastThermalCheckMs) >= THERMAL_RECHECK_INTERVAL_MS) {
                    refreshThermalTierIfDueLocked(app)
                }
            }
            if (thermalThrottled) return
            val session = activeHintSession ?: return
            reportWorkDurationCompat(session, actualDurationNs)
        }
    }

    inline fun <T> traceHotWork(block: () -> T): T {
        pulseCpuLoadUp()
        val t0 = System.nanoTime()
        return try {
            block()
        } finally {
            reportHotWork(System.nanoTime() - t0)
        }
    }

    private fun refreshDisplayTargetBudget(app: Context): Pair<Int, Long> {
        val hz = runCatching {
            val dm = app.getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val cur = disp?.mode
            val maxMatchingHz = if (disp != null && cur != null) {
                disp.supportedModes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxOfOrNull { it.refreshRate }
            } else {
                null
            }
            val raw = maxMatchingHz ?: disp?.refreshRate ?: 120f
            raw.roundToInt().coerceIn(60, 240)
        }.getOrDefault(120)
        val budgetNs = SolAndroid17Compat.computeTargetWorkDurationNs(hz)
        detectedDisplayMaxHz = hz
        targetWorkDurationNs = budgetNs
        return hz to budgetNs
    }

    private fun readThermalHeadroom(app: Context, forecastSeconds: Int = 10): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull() ?: return null
        if (Build.VERSION.SDK_INT >= SolAndroid17Compat.ANDROID_16_API) {
            val forecastMethod = thermalHeadroomForecastMethod
            if (forecastMethod != null) {
                val forecastVal = runCatching {
                    val raw = if (forecastMethod.parameterTypes.isEmpty()) {
                        forecastMethod.invoke(pm)
                    } else {
                        forecastMethod.invoke(pm, forecastSeconds)
                    }
                    when (raw) {
                        is Float -> raw
                        is Number -> raw.toFloat()
                        is FloatArray -> raw.filter { it.isFinite() && it >= 0f }.maxOrNull()
                        else -> null
                    }
                }.getOrNull()
                if (forecastVal != null && forecastVal.isFinite() && forecastVal >= 0f) {
                    return forecastVal
                }
            }
        }
        return runCatching {
            pm.getThermalHeadroom(forecastSeconds).takeIf { it.isFinite() && it >= 0f }
        }.getOrNull()
    }

    /**
     * Returns SoC-calibrated `(moderateThreshold, severeThreshold)` from Android 15–17
     * `PowerManager.getThermalHeadroomThresholds()`, falling back safely to `(0.78f, 0.88f)`.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun readThermalHeadroomThresholds(pm: PowerManager?): Pair<Float, Float> {
        val socMod = SolSocProfileEngine.current.fallbackModerateThermal
        val socSev = SolSocProfileEngine.current.fallbackSevereThermal
        if (pm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return socMod to socSev
        }
        val map = runCatching { getThermalHeadroomThresholdsMethod?.invoke(pm) as? Map<Int, Float> }.getOrNull()
            ?: return socMod to socSev
        val mod = map[PowerManager.THERMAL_STATUS_MODERATE]
            ?.takeIf { it.isFinite() && it in 0.5f..1.2f }
            ?: socMod
        val sev = map[PowerManager.THERMAL_STATUS_SEVERE]
            ?.takeIf { it.isFinite() && it in (mod + 0.05f)..1.5f }
            ?: socSev
        return mod to sev
    }

    /** Pure JVM-testable thermal hysteresis state transition resolver (prevents boundary oscillation). */
    internal fun resolveNextThermalTier(
        previous: ThermalTier,
        headroom: Float?,
        moderateThreshold: Float = 0.78f,
        severeThreshold: Float = 0.88f,
        thermalStatus: Int? = null,
    ): ThermalTier {
        // Some devices expose a status but never return a finite headroom.
        if (thermalStatus != null && thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return ThermalTier.SEVERE_THROTTLED
        }
        val systemWarm = thermalStatus == PowerManager.THERMAL_STATUS_MODERATE
        if (headroom == null || !headroom.isFinite() || headroom < 0f) return when {
            systemWarm -> ThermalTier.WARM_EFFICIENCY
            thermalStatus == null || thermalStatus < 0 -> previous
            else -> ThermalTier.COOL
        }
        val mod = moderateThreshold.coerceIn(0.50f, 1.20f)
        val sev = severeThreshold.coerceAtLeast(mod + 0.05f)
        return when {
            headroom >= sev -> ThermalTier.SEVERE_THROTTLED
            systemWarm || headroom >= mod -> ThermalTier.WARM_EFFICIENCY
            previous == ThermalTier.SEVERE_THROTTLED && headroom > (mod - 0.06f) -> ThermalTier.WARM_EFFICIENCY
            previous == ThermalTier.WARM_EFFICIENCY && headroom > (mod - 0.08f) -> ThermalTier.WARM_EFFICIENCY
            else -> ThermalTier.COOL
        }
    }

    private fun refreshThermalTierIfDueLocked(app: Context): ThermalTier {
        val now = SystemClock.elapsedRealtime()
        if (lastThermalCheckMs > 0L && (now - lastThermalCheckMs) < THERMAL_RECHECK_INTERVAL_MS) {
            return _thermalTier.value
        }
        lastThermalCheckMs = now
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val (modThresh, sevThresh) = readThermalHeadroomThresholds(pm)
        val headroom = readThermalHeadroom(app, forecastSeconds = 10)
        lastHeadroom = headroom
        val prev = _thermalTier.value
        val status = runCatching { pm?.currentThermalStatus }.getOrNull()
        val next = resolveNextThermalTier(
            previous = prev,
            headroom = headroom,
            moderateThreshold = modThresh,
            severeThreshold = sevThresh,
            thermalStatus = status,
        )
        applyComputePlan(next, now)
        _thermalTier.value = next
        thermalThrottled = (next == ThermalTier.SEVERE_THROTTLED)
        if (next != prev) {
            applyThermalBudgetToSessionLocked(app, next)
        }
        return next
    }

    private fun applyThermalBudgetToSessionLocked(app: Context, tier: ThermalTier) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        when (tier) {
            ThermalTier.SEVERE_THROTTLED -> closeSessionLocked()
            ThermalTier.WARM_EFFICIENCY -> {
                if (activeHintSession == null && activeOwners.isNotEmpty()) {
                    createSessionLocked(app)
                }
                val s = activeHintSession ?: return
                val warmBudgetNs = SolAndroid17Compat.computeTargetWorkDurationNs(60)
                targetWorkDurationNs = warmBudgetNs
                runCatching { s.updateTargetWorkDuration(warmBudgetNs) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    runCatching { s.setPreferPowerEfficiency(true) }
                }
            }
            ThermalTier.COOL -> {
                if (activeHintSession == null && activeOwners.isNotEmpty()) {
                    createSessionLocked(app)
                }
                val s = activeHintSession ?: return
                val (_, budgetNs) = refreshDisplayTargetBudget(app)
                runCatching { s.updateTargetWorkDuration(budgetNs) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    runCatching { s.setPreferPowerEfficiency(false) }
                }
            }
        }
    }

    private fun currentBoostTids(): IntArray {
        val tids = LinkedHashSet<Int>()
        tids.addAll(registeredTurboTids)
        // The updating worker may itself be retiring. Never add its TID back.
        if (tids.isEmpty()) runCatching { Process.myPid() }.getOrNull()?.takeIf { it > 0 }?.let { tids.add(it) }
        return tids.toIntArray()
    }

    private fun createSessionLocked(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val tids = currentBoostTids()
        if (tids.isEmpty()) return
        val (_, budgetNs) = refreshDisplayTargetBudget(app)
        runCatching {
            val mgr = app.getSystemService(PerformanceHintManager::class.java) ?: return@runCatching
            activeHintSession = mgr.createHintSession(tids, budgetNs)
        }
    }

    private fun syncSessionThreadsLocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        synchronized(sessionLock) {
            val session = activeHintSession ?: return
            val tids = currentBoostTids()
            if (tids.isNotEmpty()) {
                runCatching { session.setThreads(tids) }
            }
        }
    }

    private fun reportWorkDurationCompat(session: PerformanceHintManager.Session, durationNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || durationNs <= 0L) return
        val clamped = durationNs.coerceIn(500_000L, 120_000_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val bridge = workDurationBridge
            if (bridge != null) {
                val reported = runCatching {
                    val wd = bridge.ctor.newInstance()
                    val startNs = (System.nanoTime() - clamped).coerceAtLeast(1L)
                    bridge.setStartTsNs?.invoke(wd, startNs)
                    bridge.setTotalNs.invoke(wd, clamped)
                    bridge.setCpuNs?.invoke(wd, clamped)
                    bridge.reportMethod.invoke(session, wd)
                    true
                }.getOrDefault(false)
                if (reported) return
            }
        }
        runCatching {
            session.reportActualWorkDuration(clamped)
        }
    }

    private fun pulseLoadForActiveOwnersLocked(tier: ThermalTier, includeGpu: Boolean = false) {
        val session = activeHintSession ?: return
        burstCount.incrementAndGet()
        val wantsGpu = includeGpu || activeOwners.values.any { it == BoostProfile.GAME_60HZ_REFLEX }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val preferEff = tier == ThermalTier.WARM_EFFICIENCY
            runCatching { session.setPreferPowerEfficiency(preferEff) }
            if (!preferEff) {
                sessionSendHintMethod?.let { m ->
                    runCatching { m.invoke(session, HINT_CPU_LOAD_UP) }
                    if (wantsGpu) {
                        runCatching { m.invoke(session, HINT_GPU_LOAD_UP) }
                    }
                }
            }
        }
    }

    private fun closeSessionLocked() {
        val s = activeHintSession
        activeHintSession = null
        if (s != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { s.close() }
        }
    }

    fun inspect(context: Context): State {
        val app = context.applicationContext
        cachedAppContext = app
        val (maxHz, _) = refreshDisplayTargetBudget(app)
        var supported = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val mgr = app.getSystemService(PerformanceHintManager::class.java)
                supported = (mgr?.preferredUpdateRateNanos ?: 0L) > 0L
            }
        }
        var headroomPct = 100
        val (tier, h) = synchronized(sessionLock) {
            refreshThermalTierIfDueLocked(app) to lastHeadroom
        }
        if (h != null && h.isFinite() && h >= 0f) {
            headroomPct = ((1f - h.coerceIn(0f, 1.5f)) * 100f).toInt().coerceIn(0, 100)
        }
        val targetHz = when (tier) {
            ThermalTier.SEVERE_THROTTLED -> 60
            ThermalTier.WARM_EFFICIENCY -> minOf(90, maxHz)
            ThermalTier.COOL -> maxHz
        }
        val active = activeHintSession != null
        val bursts = burstCount.get()
        val socName = SolSocProfileEngine.current.displayName
        val tag = if (supported) {
            "$socName · ADPF ${targetHz}Hz · 热余量 ${headroomPct}%"
        } else {
            "$socName · ${targetHz}Hz · 热余量 ${headroomPct}%"
        }
        return State(supported, targetHz, headroomPct, active, bursts, tag)
    }
}

/** Official Android ConnectivityManager.NetworkCallback live transport watcher. */
object SolConnectivityMesh {
    private val started = AtomicBoolean(false)
    private val _transport = MutableStateFlow("检测网络…")
    val transport: StateFlow<String> = _transport.asStateFlow()
    @Volatile private var lastNetworkHandle: Long = -1L
    @Volatile private var lastVpnActive: Boolean = false
    @Volatile private var lastLinkSig: String = ""

    fun start(context: Context, onChanged: () -> Unit) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val initialNet = cm.activeNetwork
        update(cm, initialNet)
        initialNet?.let { net ->
            runCatching { cm.getLinkProperties(net) }?.getOrNull()?.let { lp ->
                lastLinkSig = linkSignature(lp)
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val changed = update(cm, network)
                    if (changed) onChanged()
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (update(cm, network, caps)) onChanged()
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val sig = linkSignature(linkProperties)
                    val changed = sig != lastLinkSig
                    lastLinkSig = sig
                    if (changed) onChanged()
                }
                override fun onLost(network: Network) {
                    if (lastNetworkHandle == network.networkHandle || lastNetworkHandle == -1L) {
                        lastNetworkHandle = -1L
                        lastLinkSig = ""
                        _transport.value = "离线 (System-0 端侧)"
                    }
                    onChanged()
                }
            })
        }
    }

    private fun linkSignature(lp: LinkProperties): String = buildString {
        append(lp.interfaceName.orEmpty())
        append('|')
        append(lp.dnsServers.joinToString(",") { it.hostAddress.orEmpty() })
        append('|')
        append(lp.linkAddresses.joinToString(",") { it.address?.hostAddress.orEmpty() })
        append('|')
        append(lp.httpProxy?.let { "${it.host}:${it.port}" }.orEmpty())
    }

    private fun update(cm: ConnectivityManager, net: Network?, override: NetworkCapabilities? = null): Boolean {
        val caps = override ?: net?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val handle = net?.networkHandle ?: -1L
        val vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val quic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val next = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ->
                if (quic) "Wi-Fi (HTTP/3 QUIC 0-RTT)" else "Wi-Fi (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ->
                if (quic) "5G/4G (HTTP/3 QUIC 迁移)" else "5G/4G (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "有线高速"
            else -> "离线 (System-0)"
        }
        val changed = _transport.value != next || handle != lastNetworkHandle || vpnActive != lastVpnActive
        _transport.value = next
        lastNetworkHandle = handle
        lastVpnActive = vpnActive
        return changed
    }
}

class SolQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = "Sol Next"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_sol_next)
        tile.state = Tile.STATE_ACTIVE
        tile.subtitle = "轻触唤醒语音伙伴"
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val open = {
            val intent = Intent(this, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
                putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(this, 9001, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) unlockAndRun(open) else open()
    }
}

class SolNextWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) updateOne(context, mgr, id)
    }

    companion object {
        fun refreshAll(context: Context) {
            runCatching {
                val app = context.applicationContext
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(app, SolNextWidgetProvider::class.java))
                for (id in ids) updateOne(app, mgr, id)
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_sol_next).apply {
                setTextViewText(R.id.widget_next_title, "Sol Next")
                setTextViewText(R.id.widget_next_sub, "轻触说话 · 你的 AI 行动伙伴")
                val open = Intent(context, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
                    putExtra(
                        SolCanvasActivity.EXTRA_INTERNAL_NONCE,
                        SolCanvasActivity.getOrCreatePersistentIntentToken(context),
                    )
                }
                val pi = PendingIntent.getActivity(context, 9002, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                setOnClickPendingIntent(R.id.widget_next_root, pi)
            }
            mgr.updateAppWidget(id, views)
        }
    }
}
