/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Official Android 12–17 ADPF (`PerformanceHintManager.Session` + `WorkDuration` + `CPU_LOAD_UP`
 * hint + dynamic display-Hz budget + Prime-Core `URGENT_DISPLAY` worker pool + predictive
 * `ThermalHeadroomForecast`) dedicated to accelerating Sol Next's REAL hot paths:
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

    /**
     * Dynamic Hardware-Topology-Aware Multi-Core ADPF Pools (`URGENT_DISPLAY`, nice -8):
     * Scales automatically to the SoC's real CPU topology (`4..8` turbo threads) and isolates
     * Perception IPC, Parallel Vision/OCR/Neural-Cortex, and Swarm Worker lanes so Vision/OCR
     * NEVER starves A11y/Screen Capture or Network Streaming!
     */
    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
    val turboCoreCount: Int = (cpuCores - 1).coerceIn(4, 8)
    val visionCoreCount: Int = (cpuCores / 2).coerceIn(3, 6)
    val swarmCoreCount: Int = (cpuCores / 2).coerceIn(3, 6)

    private fun createAdpfPool(threads: Int, prefix: String, urgent: Boolean = true): CoroutineDispatcher =
        Executors.newFixedThreadPool(threads) { runnable ->
            Thread({
                runCatching {
                    Process.setThreadPriority(
                        if (urgent) Process.THREAD_PRIORITY_URGENT_DISPLAY else Process.THREAD_PRIORITY_MORE_FAVORABLE,
                    )
                }
                val tid = runCatching { Process.myTid() }.getOrDefault(0)
                if (urgent && tid > 0 && registeredTurboTids.add(tid)) {
                    syncSessionThreadsLocked()
                }
                runnable.run()
            }, "$prefix-${turboThreadCounter.incrementAndGet()}").apply {
                isDaemon = true
                priority = if (urgent) Thread.MAX_PRIORITY else Thread.NORM_PRIORITY + 1
            }
        }.asCoroutineDispatcher()

    val coreTurboDispatcher: CoroutineDispatcher = createAdpfPool(turboCoreCount, "sol-core-turbo", urgent = true)
    val perceptionDispatcher: CoroutineDispatcher = createAdpfPool(2, "sol-core-percept", urgent = true)
    val visionOcrDispatcher: CoroutineDispatcher = createAdpfPool(visionCoreCount, "sol-core-vision", urgent = true)
    val swarmDispatcher: CoroutineDispatcher = createAdpfPool(swarmCoreCount, "sol-core-swarm", urgent = false)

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
            val wasEmpty = activeOwners.isEmpty()
            activeOwners[cleanOwner] = profile
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val tier = refreshThermalTierIfDueLocked(app, force = wasEmpty)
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

    fun hasReflexOwner(): Boolean = activeOwners.values.any { it == BoostProfile.GAME_60HZ_REFLEX }

    /** Signals Android 15/16/17 ADPF `CPU_LOAD_UP` (plus `GPU_LOAD_UP` for reflex owners) with 15s thermal re-check. */
    fun pulseCpuLoadUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        synchronized(sessionLock) {
            val app = cachedAppContext
            val tier = if (app != null) refreshThermalTierIfDueLocked(app, force = false) else _thermalTier.value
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
            val tier = if (app != null) refreshThermalTierIfDueLocked(app, force = false) else _thermalTier.value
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
        if (app != null) {
            val now = SystemClock.uptimeMillis()
            if (lastThermalCheckMs == 0L || (now - lastThermalCheckMs) >= THERMAL_RECHECK_INTERVAL_MS) {
                synchronized(sessionLock) {
                    refreshThermalTierIfDueLocked(app, force = false)
                }
            }
        }
        if (thermalThrottled) return
        val session = activeHintSession ?: return
        reportWorkDurationCompat(session, actualDurationNs)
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
        if (pm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return 0.78f to 0.88f
        }
        val map = runCatching { getThermalHeadroomThresholdsMethod?.invoke(pm) as? Map<Int, Float> }.getOrNull()
            ?: return 0.78f to 0.88f
        val mod = map[PowerManager.THERMAL_STATUS_MODERATE]
            ?.takeIf { it.isFinite() && it in 0.5f..1.2f }
            ?: 0.78f
        val sev = map[PowerManager.THERMAL_STATUS_SEVERE]
            ?.takeIf { it.isFinite() && it in (mod + 0.05f)..1.5f }
            ?: 0.88f
        return mod to sev
    }

    /** Pure JVM-testable thermal hysteresis state transition resolver (prevents boundary oscillation). */
    internal fun resolveNextThermalTier(
        previous: ThermalTier,
        headroom: Float?,
        moderateThreshold: Float = 0.78f,
        severeThreshold: Float = 0.88f,
    ): ThermalTier {
        if (headroom == null || !headroom.isFinite() || headroom < 0f) return previous
        val mod = moderateThreshold.coerceIn(0.50f, 1.20f)
        val sev = severeThreshold.coerceAtLeast(mod + 0.05f)
        return when {
            headroom >= sev -> ThermalTier.SEVERE_THROTTLED
            headroom >= mod -> ThermalTier.WARM_EFFICIENCY
            previous == ThermalTier.SEVERE_THROTTLED && headroom > (mod - 0.06f) -> ThermalTier.WARM_EFFICIENCY
            previous == ThermalTier.WARM_EFFICIENCY && headroom > (mod - 0.08f) -> ThermalTier.WARM_EFFICIENCY
            else -> ThermalTier.COOL
        }
    }

    private fun refreshThermalTierIfDueLocked(app: Context, force: Boolean = false): ThermalTier {
        val now = SystemClock.uptimeMillis()
        if (!force && lastThermalCheckMs > 0L && (now - lastThermalCheckMs) < THERMAL_RECHECK_INTERVAL_MS) {
            return _thermalTier.value
        }
        lastThermalCheckMs = now
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val (modThresh, sevThresh) = readThermalHeadroomThresholds(pm)
        val headroom = readThermalHeadroom(app, forecastSeconds = 10)
        val prev = _thermalTier.value
        val next = resolveNextThermalTier(
            previous = prev,
            headroom = headroom,
            moderateThreshold = modThresh,
            severeThreshold = sevThresh,
        )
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
        val selfTid = runCatching { Process.myTid() }.getOrDefault(0)
        if (selfTid > 0) tids += selfTid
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && tier == ThermalTier.COOL) {
            // Reporting a burst slightly above the real display frame budget nudges Android's EAS
            // kernel scheduler to migrate registered TIDs onto the Prime/Big performance cluster immediately.
            reportWorkDurationCompat(session, targetWorkDurationNs + 2_500_000L)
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
        var targetHz = maxHz
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val (modThresh, sevThresh) = readThermalHeadroomThresholds(pm)
        val h = readThermalHeadroom(app, forecastSeconds = 10)
        if (h != null && h.isFinite() && h >= 0f) {
            headroomPct = ((1f - h.coerceIn(0f, 1.5f)) * 100f).toInt().coerceIn(0, 100)
            targetHz = when {
                h >= sevThresh -> 60
                h >= modThresh -> minOf(90, maxHz)
                else -> maxHz
            }
        }
        val active = activeHintSession != null
        val bursts = burstCount.get()
        val tag = if (supported) {
            "ADPF 大核直驱 ${targetHz}Hz · 热余量 ${headroomPct}%"
        } else {
            "${targetHz}Hz · 热余量 ${headroomPct}%"
        }
        return State(supported, targetHz, headroomPct, active, bursts, tag)
    }
}

/** Official Android ConnectivityManager.NetworkCallback live transport watcher. */
object SolConnectivityMesh {
    private val started = AtomicBoolean(false)
    private val _transport = MutableStateFlow("检测网络…")
    val transport: StateFlow<String> = _transport.asStateFlow()

    fun start(context: Context, onChanged: () -> Unit) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        update(cm, cm.activeNetwork)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (update(cm, network)) onChanged()
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (update(cm, network, caps)) onChanged()
                }
                override fun onLost(network: Network) {
                    _transport.value = "离线 (System-0 端侧)"
                    onChanged()
                }
            })
        }
    }

    private fun update(cm: ConnectivityManager, net: Network?, override: NetworkCapabilities? = null): Boolean {
        val caps = override ?: net?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val quic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val next = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ->
                if (quic) "Wi-Fi (HTTP/3 QUIC 0-RTT)" else "Wi-Fi (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ->
                if (quic) "5G/4G (HTTP/3 QUIC 迁移)" else "5G/4G (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "有线高速"
            else -> "离线 (System-0)"
        }
        val changed = _transport.value != next
        _transport.value = next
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
                }
                val pi = PendingIntent.getActivity(context, 9002, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                setOnClickPendingIntent(R.id.widget_next_root, pi)
            }
            mgr.updateAppWidget(id, views)
        }
    }
}
