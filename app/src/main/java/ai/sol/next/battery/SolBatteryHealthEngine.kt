/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Built-In Battery Health Diagnostic & Longevity Care)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.battery

import ai.sol.next.R
import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single point-in-time hardware telemetry sample captured from Android [BatteryManager]
 * and sticky [Intent.ACTION_BATTERY_CHANGED].
 */
data class BatteryTelemetrySample(
    val timestampMs: Long,
    val levelPercent: Int,
    val voltageMv: Int,
    val temperatureC: Float,
    val currentMa: Int,
    val powerWatts: Float,
    val isCharging: Boolean,
)

/**
 * Compact persisted daily battery health & thermal record (up to 30 rolling days).
 */
data class DailyBatteryRecord(
    val dateYmd: String,
    val peakTempC: Float,
    val peakWatts: Float,
    val healthScore: Int,
)

/**
 * 1D Scalar Kalman Filter for Equivalent DC Internal Resistance (`R_int` in mΩ).
 *
 * - State `x`: estimated equivalent DC internal resistance (mΩ), `Double.NaN` until first real step.
 * - Posterior covariance `P`: estimation variance (mΩ²), decreases as real observations accumulate.
 * - Process noise `Q`: slow thermal/electrochemical drift variance per update step (mΩ²).
 * - Measurement variance `R_meas`: inversely proportional to `(absDeltaIMa / 500.0)^2`, weighting
 *   larger current steps with tighter confidence against PMIC ADC quantization noise.
 */
class SolBatteryKalmanFilter(
    private val processNoiseQ: Double = DEFAULT_PROCESS_NOISE_Q,
    private val baseMeasurementVarR: Double = DEFAULT_BASE_MEASUREMENT_VAR_R,
    private val minMohm: Double = 15.0,
    private val maxMohm: Double = 1_500.0,
) {
    private var x: Double = Double.NaN
    private var p: Double = INITIAL_VARIANCE_P
    private var sampleCount: Int = 0

    val isInitialized: Boolean
        get() = !x.isNaN() && sampleCount > 0

    val estimateMohm: Int
        get() = if (isInitialized) x.roundToInt().coerceIn(minMohm.toInt(), maxMohm.toInt()) else -1

    val varianceP: Double
        get() = p

    val observationCount: Int
        get() = sampleCount

    /**
     * Measurement confidence in `0..100%` combining posterior variance shrinkage and observation count.
     * Strictly `0` until at least one real physical current-step transition has been observed.
     */
    val confidencePct: Int
        get() {
            if (!isInitialized) return 0
            val varConfidence = (1.0 - (p / INITIAL_VARIANCE_P).coerceIn(0.0, 1.0))
            val sampleConfidence = (sampleCount.toDouble() / 5.0).coerceIn(0.20, 1.0)
            return ((varConfidence * 0.58 + sampleConfidence * 0.42) * 100.0)
                .roundToInt()
                .coerceIn(1, 100)
        }

    /**
     * Restores a previously persisted real Kalman estimate without fabricating unmeasured values.
     */
    fun restore(savedMohm: Int, savedVarianceP: Double, savedSampleCount: Int) {
        if (savedMohm in minMohm.toInt()..maxMohm.toInt() && savedSampleCount > 0) {
            x = savedMohm.toDouble()
            p = if (savedVarianceP.isFinite() && savedVarianceP > 0.0) {
                savedVarianceP.coerceIn(MIN_VARIANCE_P, INITIAL_VARIANCE_P)
            } else {
                INITIAL_VARIANCE_P * 0.48
            }
            sampleCount = savedSampleCount.coerceAtLeast(1)
        }
    }

    /**
     * Updates the 1D Kalman state with a real observed `(rawMohm, absDeltaIMa)` transition.
     * Measurement variance scales inversely with `(absDeltaIMa / 500.0)^2`.
     */
    fun update(rawMohm: Double, absDeltaIMa: Int): Int {
        if (!rawMohm.isFinite() || rawMohm < minMohm || rawMohm > maxMohm || absDeltaIMa <= 0) {
            return estimateMohm
        }
        val stepRatio = (absDeltaIMa.toDouble() / REFERENCE_DELTA_I_MA).coerceIn(0.25, 8.0)
        val rMeas = (baseMeasurementVarR / (stepRatio * stepRatio)).coerceIn(MIN_MEAS_VAR_R, MAX_MEAS_VAR_R)

        if (!isInitialized) {
            x = rawMohm.coerceIn(minMohm, maxMohm)
            p = rMeas.coerceIn(FIRST_SAMPLE_MIN_VAR_P, INITIAL_VARIANCE_P * 0.85)
            sampleCount = 1
            return estimateMohm
        }

        // Predict step
        val pPred = p + processNoiseQ

        // Soft innovation gate: dampen single-sample PMIC glitches without discarding true aging drift
        val innovation = rawMohm - x
        val innovationVar = (pPred + rMeas).coerceAtLeast(1.0)
        val mahalanobisSq = (innovation * innovation) / innovationVar
        val effectiveR = if (mahalanobisSq > 9.0) rMeas * 4.0 else rMeas

        // Kalman gain & posterior update
        val gainK = pPred / (pPred + effectiveR)
        x = (x + gainK * innovation).coerceIn(minMohm, maxMohm)
        p = ((1.0 - gainK) * pPred).coerceIn(MIN_VARIANCE_P, INITIAL_VARIANCE_P)
        sampleCount++
        return estimateMohm
    }

    fun reset() {
        x = Double.NaN
        p = INITIAL_VARIANCE_P
        sampleCount = 0
    }

    companion object {
        const val DEFAULT_PROCESS_NOISE_Q = 12.0
        const val DEFAULT_BASE_MEASUREMENT_VAR_R = 900.0
        const val INITIAL_VARIANCE_P = 2_500.0
        private const val REFERENCE_DELTA_I_MA = 500.0
        private const val FIRST_SAMPLE_MIN_VAR_P = 180.0
        private const val MIN_VARIANCE_P = 16.0
        private const val MIN_MEAS_VAR_R = 25.0
        private const val MAX_MEAS_VAR_R = 16_000.0
    }
}

/**
 * Immutable real-time hardware battery health & power telemetry snapshot.
 * Every numeric metric comes directly from Android system battery APIs or real sysfs nodes;
 * unavailable metrics stay cleanly at `-1` or `0` rather than fabricating synthetic numbers.
 */
data class BatteryHealthSnapshot(
    val levelPercent: Int = 0,
    val voltageMv: Int = 0,
    val temperatureC: Float = 0f,
    val currentMa: Int = 0,
    val averageCurrentMa: Int = 0,
    val powerWatts: Float = 0f,
    val isCharging: Boolean = false,
    val isFull: Boolean = false,
    val statusLabel: String = "未充电",
    val pluggedLabel: String = "电池供电",
    val chargeSpeedTier: String = "待机",
    val hardwareHealthLabel: String = "良好",
    val hardwareHealthOk: Boolean = true,
    val technology: String = "Li-ion",
    val cycleCount: Int = -1,
    val chargeCounterMah: Int = -1,
    val designCapacityMah: Int = 0,
    val estimatedFullCapacityMah: Int = 0,
    val healthPercent: Int = -1,
    val healthScore: Int = 92,
    val healthGrade: String = "良好 A",
    val etaLabel: String = "",
    val chargeLimitReminderPercent: Int = 85,
    val overheatAlertEnabled: Boolean = true,
    val sessionPeakWatts: Float = 0f,
    val sessionPeakTempC: Float = 0f,
    val adviceList: List<String> = emptyList(),
    val history: List<BatteryTelemetrySample> = emptyList(),
    val internalResistanceMohm: Int = -1,
    val resistanceConfidencePct: Int = 0,
    val jouleLossMw: Int = -1,
    val chargingPhaseLabel: String = "平稳放电",
    val dailyTrend: List<DailyBatteryRecord> = emptyList(),
)

/**
 * Sol Next v9.5.0 Built-In Battery Health Diagnostic & Longevity Care Engine.
 *
 * Zero external APK bloat — pure Android [BatteryManager] + [Intent.ACTION_BATTERY_CHANGED]
 * + safe read-only sysfs/PowerProfile introspection, persisted rolling EMA capacity estimation,
 * debounced charge-limit & thermal longevity notifications, and conversational agent tool bridge.
 */
class SolBatteryHealthEngine private constructor(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val batteryManager: BatteryManager? = runCatching {
        appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    }.getOrNull()

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sampleLock = Any()
    private val lifecycleLock = Any()

    private var pollingJob: Job? = null
    private var backgroundPollJob: Job? = null
    private var batteryReceiver: BroadcastReceiver? = null
    @Volatile private var foregroundUiActive: Boolean = false

    private val historyBuffer = ArrayDeque<BatteryTelemetrySample>(MAX_HISTORY_SAMPLES + 2)
    private var sessionPeakWatts: Float = 0f
    private var sessionPeakTempC: Float = 0f

    // 1D Kalman Filter for Equivalent DC Internal Resistance (R_int = |ΔV_mv * 1000 / ΔI_ma|; -1 until observed)
    private val irKalmanFilter = SolBatteryKalmanFilter(
        minMohm = IR_MIN_VALID_MOHM.toDouble(),
        maxMohm = IR_MAX_VALID_MOHM.toDouble(),
    ).apply {
        val savedMohm = loadPersistedInternalResistance()
        if (savedMohm in IR_MIN_VALID_MOHM..IR_MAX_VALID_MOHM) {
            val savedSamples = prefs.getInt(K_INTERNAL_RES_SAMPLES, 0)
            val savedVarP = prefs.getFloat(K_INTERNAL_RES_VAR_P, 0f).toDouble()
            restore(
                savedMohm = savedMohm,
                savedVarianceP = if (savedVarP > 0.0) savedVarP else 1_200.0,
                savedSampleCount = if (savedSamples > 0) savedSamples else 1,
            )
        }
    }
    private var lastPersistedIrMohm: Int = irKalmanFilter.estimateMohm
    private var lastPersistedIrSamples: Int = irKalmanFilter.observationCount
    private var lastIrObservedTimestampMs: Long = 0L

    // Persisted 30-day rolling daily health & thermal summary
    private val dailyTrendMap = LinkedHashMap<String, DailyBatteryRecord>().apply {
        parseDailyTrend(prefs.getString(K_DAILY_TREND, null)).forEach { put(it.dateYmd, it) }
    }
    private var lastDailyTrendPersistMs: Long = 0L

    private var autoDesignCapacityCached: Int = -1
    private var emaFullCapacityMah: Float = prefs.getFloat(K_EMA_FULL_MAH, 0f)
    private var lastPersistedEmaMah: Int = emaFullCapacityMah.roundToInt()

    // Alert debouncing state
    private var chargeLimitAlertSentThisCycle: Boolean = false
    private var overheatAlertActive: Boolean = false
    private var lastOverheatAlertMs: Long = 0L

    private val _designCapacityOverrideMah = MutableStateFlow(loadDesignCapacityOverride())
    val designCapacityOverrideMah: StateFlow<Int> = _designCapacityOverrideMah.asStateFlow()

    private val _state = MutableStateFlow(BatteryHealthSnapshot())
    val state: StateFlow<BatteryHealthSnapshot> = _state.asStateFlow()

    init {
        runCatching { sampleNow() }
        // Keep application-scoped passive ACTION_BATTERY_CHANGED + longevity alert monitoring alive
        // even before/after SolBatteryHealthSheet opens so charge-limit (80/85/90%), >=42°C overheat
        // alerts, and 30-day peak trends keep working reliably in the background!
        ensureBackgroundMonitoring()
    }

    /**
     * Immediately reads real hardware telemetry from sticky [Intent.ACTION_BATTERY_CHANGED]
     * and [BatteryManager] properties, updates rolling EMA full capacity & sparkline history,
     * evaluates debounced longevity alerts, and publishes the fresh [BatteryHealthSnapshot].
     */
    fun sampleNow(): BatteryHealthSnapshot {
        val stickyIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return sampleFromIntent(stickyIntent)
    }

    private fun sampleFromIntent(intent: Intent?): BatteryHealthSnapshot {
        val nowMs = System.currentTimeMillis()
        val bm = batteryManager

        // 1. Battery level (%)
        val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val rawScale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val levelPercent = if (rawLevel >= 0 && rawScale > 0) {
            ((rawLevel * 100f) / rawScale.toFloat()).roundToInt().coerceIn(0, 100)
        } else {
            runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
                .getOrNull()
                ?.takeIf { it in 0..100 }
                ?: 0
        }

        // 2. Voltage (mV) — normalize quirky OEM µV or V units safely
        val rawVoltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val voltageMv = when {
            rawVoltage > 100_000 -> rawVoltage / 1_000
            rawVoltage in 1..20 -> rawVoltage * 1_000
            rawVoltage > 0 -> rawVoltage
            else -> 0
        }

        // 3. Temperature (°C) — Android reports tenths of °C
        val rawTempDeci = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val temperatureC = rawTempDeci / 10f

        // 4. Charging status & power source
        val status = intent?.getIntExtra(
            BatteryManager.EXTRA_STATUS,
            BatteryManager.BATTERY_STATUS_UNKNOWN,
        ) ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

        val isFull = status == BatteryManager.BATTERY_STATUS_FULL ||
            (levelPercent >= 100 && plugged != 0 && status != BatteryManager.BATTERY_STATUS_DISCHARGING)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING

        val statusLabel = when {
            isFull -> "已充满"
            isCharging -> "充电中"
            status == BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
            status == BatteryManager.BATTERY_STATUS_NOT_CHARGING && plugged != 0 -> "已接电源"
            else -> "未充电"
        }

        val pluggedLabel = resolvePluggedLabel(plugged)

        // 5. Instantaneous & average current (mA), sign-normalized (+ charging / - discharging).
        // Android BatteryManager.BATTERY_PROPERTY_CURRENT_NOW / CURRENT_AVERAGE are strictly in microamps (µA).
        // Only raw `/sys/class/power_supply` fallbacks use OEM unit heuristics.
        val rawCurrentNow = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        }.getOrDefault(Int.MIN_VALUE)
        val rawCurrentAvg = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE) ?: Int.MIN_VALUE
        }.getOrDefault(Int.MIN_VALUE)

        val currentSignCharging = isCharging || (isFull && plugged != 0)
        val currentMaPrecise = if (rawCurrentNow != Int.MIN_VALUE) {
            normalizeBatteryManagerCurrentMaPrecise(rawCurrentNow, currentSignCharging)
        } else {
            readSysfsCurrentMa(currentSignCharging)?.toDouble() ?: 0.0
        }
        val currentMa = currentMaPrecise.roundToInt()
        val averageCurrentMa = if (rawCurrentAvg != Int.MIN_VALUE) {
            normalizeBatteryManagerCurrentMa(rawCurrentAvg, currentSignCharging)
        } else {
            readSysfsAverageCurrentMa(currentSignCharging) ?: 0
        }.let { avg ->
            if (avg == 0) currentMa else avg
        }

        // 6. Real physical power (Watts, signed) using exact µA->mA conversion so low trickle currents
        // (e.g. 20,000 µA = 20 mA at 4.0 V) render accurately as 0.08 W instead of 80 W.
        val powerWatts = if (voltageMv > 0 && currentMaPrecise != 0.0) {
            ((voltageMv.toDouble() * currentMaPrecise) / 1_000_000.0).toFloat()
        } else {
            0f
        }

        val chargeSpeedTier = if (isFull && plugged != 0 && abs(powerWatts) < 2.0f) {
            "涓流护充"
        } else {
            formatChargeSpeedTier(powerWatts, isCharging)
        }

        val chargingPhaseLabel = resolveChargingPhaseLabel(
            isCharging = isCharging,
            isFull = isFull,
            levelPercent = levelPercent,
            powerWatts = powerWatts,
        )

        // 7. Hardware health, chemistry, cycle count
        val rawHealth = intent?.getIntExtra(
            BatteryManager.EXTRA_HEALTH,
            BatteryManager.BATTERY_HEALTH_UNKNOWN,
        ) ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val (hardwareHealthLabel, hardwareHealthOk) = resolveHardwareHealth(rawHealth)

        val technology = intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Li-ion"

        val cycleCount = readRealCycleCount(intent)

        // 8. Real charge counter (mAh)
        val chargeCounterMah = readRealChargeCounterMah(bm)

        // 9. Design capacity (override -> PowerProfile -> sysfs -> 0) & persisted rolling EMA full capacity
        val snapshot = synchronized(sampleLock) {
            val overrideMah = _designCapacityOverrideMah.value
            val designCapacityMah = if (overrideMah > 0) {
                overrideMah
            } else {
                resolveAutoDesignCapacityMah()
            }

            val estimatedFullCapacityMah = updateAndResolveEstimatedFullCapacity(
                chargeCounterMah = chargeCounterMah,
                levelPercent = levelPercent,
                designCapacityMah = designCapacityMah,
            )

            val healthPercent = if (estimatedFullCapacityMah > 0 && designCapacityMah > 0) {
                (estimatedFullCapacityMah * 100 / designCapacityMah).coerceIn(40, 100)
            } else {
                -1
            }

            val (healthScore, healthGrade) = computeCompositeScore(
                healthPercent = healthPercent,
                hardwareHealthOk = hardwareHealthOk,
                tempC = temperatureC,
                cycleCount = cycleCount,
                voltageMv = voltageMv,
            )

            // Update session peaks
            val absW = abs(powerWatts)
            if (absW > sessionPeakWatts) {
                sessionPeakWatts = absW
            }
            if (temperatureC > 0f && temperatureC > sessionPeakTempC) {
                sessionPeakTempC = temperatureC
            }

            // Update real Equivalent Internal Resistance via 1D Kalman Filter (|ΔI| >= 250 mA)
            val (internalResistanceMohm, resistanceConfidencePct) = updateInternalResistanceLocked(
                nowMs = nowMs,
                levelPercent = levelPercent,
                voltageMv = voltageMv,
                currentMa = currentMa,
            )

            // Real-time internal Joule heat dissipation: P_loss_mW = (I_amp^2) * R_int_ohm * 1000 (-1 until measured)
            val jouleLossMw = computeJouleLossMw(internalResistanceMohm, currentMa)

            // Update persisted 30-day daily health & thermal trend summary
            val dailyTrend = updateDailyTrendLocked(
                nowMs = nowMs,
                temperatureC = temperatureC,
                absPowerWatts = absW,
                healthScore = healthScore,
            )

            // Append rolling sparkline telemetry (up to 60 samples)
            val sample = BatteryTelemetrySample(
                timestampMs = nowMs,
                levelPercent = levelPercent,
                voltageMv = voltageMv,
                temperatureC = temperatureC,
                currentMa = currentMa,
                powerWatts = powerWatts,
                isCharging = isCharging,
            )
            val last = historyBuffer.lastOrNull()
            val shouldAppend = last == null ||
                (nowMs - last.timestampMs >= 1_500L) ||
                last.levelPercent != sample.levelPercent ||
                last.isCharging != sample.isCharging ||
                abs(last.powerWatts - sample.powerWatts) >= 0.4f ||
                abs(last.temperatureC - sample.temperatureC) >= 0.3f
            if (shouldAppend) {
                if (historyBuffer.size >= MAX_HISTORY_SAMPLES) {
                    historyBuffer.removeFirst()
                }
                historyBuffer.addLast(sample)
            }

            val chargeLimitPct = loadChargeLimitReminder()
            val overheatAlertEnabled = loadOverheatAlertEnabled()

            val etaLabel = computeEtaLabel(
                bm = bm,
                isFull = isFull,
                isCharging = isCharging,
                levelPercent = levelPercent,
                currentMa = currentMa,
                averageCurrentMa = averageCurrentMa,
                chargeCounterMah = chargeCounterMah,
                estimatedFullCapacityMah = estimatedFullCapacityMah,
                designCapacityMah = designCapacityMah,
            )

            val adviceList = buildCareAdvice(
                levelPercent = levelPercent,
                temperatureC = temperatureC,
                voltageMv = voltageMv,
                powerWatts = powerWatts,
                isCharging = isCharging,
                isFull = isFull,
                hardwareHealthOk = hardwareHealthOk,
                hardwareHealthLabel = hardwareHealthLabel,
                healthPercent = healthPercent,
                designCapacityMah = designCapacityMah,
                cycleCount = cycleCount,
                chargeLimitPct = chargeLimitPct,
                internalResistanceMohm = internalResistanceMohm,
            )

            // Check debounced longevity notifications
            evaluateAlertsLocked(
                nowMs = nowMs,
                levelPercent = levelPercent,
                temperatureC = temperatureC,
                isCharging = isCharging,
                isFull = isFull,
                chargeLimitPct = chargeLimitPct,
                overheatAlertEnabled = overheatAlertEnabled,
            )

            BatteryHealthSnapshot(
                levelPercent = levelPercent,
                voltageMv = voltageMv,
                temperatureC = temperatureC,
                currentMa = currentMa,
                averageCurrentMa = averageCurrentMa,
                powerWatts = powerWatts,
                isCharging = isCharging,
                isFull = isFull,
                statusLabel = statusLabel,
                pluggedLabel = pluggedLabel,
                chargeSpeedTier = chargeSpeedTier,
                hardwareHealthLabel = hardwareHealthLabel,
                hardwareHealthOk = hardwareHealthOk,
                technology = technology,
                cycleCount = cycleCount,
                chargeCounterMah = chargeCounterMah,
                designCapacityMah = designCapacityMah,
                estimatedFullCapacityMah = estimatedFullCapacityMah,
                healthPercent = healthPercent,
                healthScore = healthScore,
                healthGrade = healthGrade,
                etaLabel = etaLabel,
                chargeLimitReminderPercent = chargeLimitPct,
                overheatAlertEnabled = overheatAlertEnabled,
                sessionPeakWatts = sessionPeakWatts,
                sessionPeakTempC = sessionPeakTempC,
                adviceList = adviceList,
                history = historyBuffer.toList(),
                internalResistanceMohm = internalResistanceMohm,
                resistanceConfidencePct = resistanceConfidencePct,
                jouleLossMw = jouleLossMw,
                chargingPhaseLabel = chargingPhaseLabel,
                dailyTrend = dailyTrend,
            )
        }

        _state.value = snapshot
        return snapshot
    }

    private fun needsBackgroundAlertMonitoring(): Boolean =
        loadChargeLimitReminder() > 0 || loadOverheatAlertEnabled()

    private fun ensureBatteryReceiverRegisteredLocked() {
        if (batteryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    engineScope.launch {
                        runCatching { sampleFromIntent(intent) }
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
            true
        }.getOrDefault(false)
        if (registered) {
            batteryReceiver = receiver
        }
    }

    /**
     * Keeps application-scoped battery longevity monitoring alive whenever the sheet is closed:
     * - Registers the zero-poll passive [Intent.ACTION_BATTERY_CHANGED] receiver so SOC, temperature,
     *   plug/unplug transitions, and 30-day peak records update automatically in the background.
     * - When charge-limit reminder (80/85/90%) or >=42°C overheat alert is enabled, runs a gentle
     *   60-second safety ticker in the background so alerts never stall on OEM broadcast batching.
     */
    fun ensureBackgroundMonitoring() {
        synchronized(lifecycleLock) {
            ensureBatteryReceiverRegisteredLocked()
            if (foregroundUiActive) {
                backgroundPollJob?.cancel()
                backgroundPollJob = null
                return
            }
            if (needsBackgroundAlertMonitoring()) {
                if (backgroundPollJob?.isActive != true) {
                    backgroundPollJob = engineScope.launch {
                        while (isActive) {
                            delay(BACKGROUND_ALERT_POLL_INTERVAL_MS)
                            runCatching { sampleNow() }
                        }
                    }
                }
            } else {
                backgroundPollJob?.cancel()
                backgroundPollJob = null
            }
        }
    }

    /**
     * Starts high-frequency foreground UI telemetry polling (e.g. 2s while [SolBatteryHealthSheet] is visible)
     * plus the system [Intent.ACTION_BATTERY_CHANGED] listener.
     */
    fun startLivePolling(intervalMs: Long = 2_000L) {
        val safeInterval = intervalMs.coerceIn(1_000L, 60_000L)
        synchronized(lifecycleLock) {
            foregroundUiActive = true
            backgroundPollJob?.cancel()
            backgroundPollJob = null
            ensureBatteryReceiverRegisteredLocked()

            pollingJob?.cancel()
            pollingJob = engineScope.launch {
                while (isActive) {
                    runCatching { sampleNow() }
                    delay(safeInterval)
                }
            }
        }
    }

    /**
     * Stops high-frequency foreground UI polling when the sheet closes, downgrading seamlessly to
     * low-power application-scoped background monitoring so charge-limit alerts, >=42°C overheat
     * protection, and 30-day trend records stay active. Pass `forceStopBackground = true` only for
     * explicit full teardown/tests.
     */
    fun stopLivePolling() {
        stopLivePolling(forceStopBackground = false)
    }

    fun stopLivePolling(forceStopBackground: Boolean) {
        synchronized(lifecycleLock) {
            foregroundUiActive = false
            pollingJob?.cancel()
            pollingJob = null
            if (forceStopBackground) {
                backgroundPollJob?.cancel()
                backgroundPollJob = null
                batteryReceiver?.let { receiver ->
                    runCatching { appContext.unregisterReceiver(receiver) }
                    batteryReceiver = null
                }
                return
            }
        }
        ensureBackgroundMonitoring()
    }

    /**
     * Sets a user-calibrated design capacity in mAh, or `0` to clear the override
     * and return to automatic hardware/PowerProfile detection.
     */
    fun setDesignCapacityOverride(mah: Int) {
        val normalized = if (mah <= 0) 0 else mah.coerceIn(1_000, 25_000)
        prefs.edit().putInt(K_DESIGN_OVERRIDE_MAH, normalized).apply()
        _designCapacityOverrideMah.value = normalized
        runCatching { sampleNow() }
    }

    /**
     * Configures the charge-limit longevity reminder threshold (`0` disables it;
     * common presets are `80`, `85`, `90`, `95`).
     */
    fun setChargeLimitReminder(percent: Int) {
        val normalized = if (percent <= 0) 0 else percent.coerceIn(50, 99)
        prefs.edit().putInt(K_CHARGE_LIMIT_PCT, normalized).apply()
        synchronized(sampleLock) {
            if (normalized == 0 || _state.value.levelPercent < normalized) {
                chargeLimitAlertSentThisCycle = false
            }
        }
        runCatching { sampleNow() }
        ensureBackgroundMonitoring()
    }

    /** Toggles the battery overheat protection alert (>= 42.0°C). */
    fun setOverheatAlertEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_OVERHEAT_ALERT, enabled).apply()
        runCatching { sampleNow() }
        ensureBackgroundMonitoring()
    }

    /**
     * Opens Android's native battery usage ranking screen, falling back safely
     * across OEM ROMs to Battery Saver or System Settings.
     */
    fun openSystemBatteryUsage(context: Context) {
        val candidates = listOf(
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            val launched = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
    }

    /**
     * Conversational Agent Tool Bridge for Sol AI voice & chat queries.
     * Supports `op` in: `"status"`, `"health"`, `"power"`, `"tips"`, `"set_limit"`.
     */
    suspend fun handleAgentToolCall(op: String, arg: String = ""): String {
        val key = op.trim().lowercase(Locale.US)
        if (key == "set_limit" || key == "limit" || key == "charge_limit") {
            val cleaned = arg.trim().lowercase(Locale.US)
            val parsed = when {
                cleaned.isBlank() || cleaned == "off" || cleaned == "close" || cleaned == "disable" || cleaned == "关闭" -> 0
                else -> Regex("\\d+").find(cleaned)?.value?.toIntOrNull()
            }
            if (parsed == null) {
                return "请提供有效的充电提醒阈值（例如 80、85、90、95，或输入 0 / 关闭）。"
            }
            if (parsed != 0 && parsed !in 50..99) {
                return "充电提醒阈值支持 50%–99% 或 0（关闭），当前输入「$parsed」超出范围。"
            }
            setChargeLimitReminder(parsed)
            return if (parsed == 0) {
                "✓ 已关闭充电上限护电池提醒。"
            } else {
                "✓ 已将充电上限护电池提醒设为 ${parsed}%，充至该电量时将自动提醒拔电。"
            }
        }

        val snap = sampleNow()
        return when (key) {
            "health", "diag", "capacity" -> buildString {
                appendLine("🔋 电池健康诊断报告：")
                appendLine("- 综合评分：${snap.healthScore} 分（${snap.healthGrade}）")
                appendLine("- 硬件状态：${snap.hardwareHealthLabel} · 电芯类型：${snap.technology}")
                if (snap.healthPercent > 0) {
                    appendLine("- 容量保持率：${snap.healthPercent}%（估算满电 ${snap.estimatedFullCapacityMah} mAh / 标称 ${snap.designCapacityMah} mAh）")
                } else if (snap.designCapacityMah > 0) {
                    appendLine("- 标称容量：${snap.designCapacityMah} mAh（待累计更多真实电量采样以测算保持率）")
                } else {
                    appendLine("- 标称容量：系统未开放读取（可在电池健康页手动选择标称容量）")
                }
                appendLine(
                    if (snap.cycleCount >= 0) "- 循环次数：${snap.cycleCount} 次"
                    else "- 循环次数：当前系统未开放读取",
                )
                if (snap.internalResistanceMohm > 0) {
                    appendLine("- 卡尔曼等效内阻：${snap.internalResistanceMohm} mΩ（置信度 ${snap.resistanceConfidencePct}%）")
                }
                if (snap.jouleLossMw >= 0) {
                    appendLine("- 实时焦耳内阻热耗：${snap.jouleLossMw} mW")
                }
                appendLine("- 充放电阶段：${snap.chargingPhaseLabel}")
                append("- 电池温度：${fmt1(snap.temperatureC)} °C · 电压：${fmt2(snap.voltageMv / 1000f)} V")
            }.trim()

            "power", "charge", "watts", "current" -> buildString {
                val sign = if (snap.powerWatts > 0f) "+" else ""
                val curSign = if (snap.currentMa > 0) "+" else ""
                appendLine("⚡ 实时充放电功耗遥测：")
                appendLine("- 当前状态：${snap.levelPercent}% · ${snap.statusLabel}（${snap.pluggedLabel} · ${snap.chargeSpeedTier} · ${snap.chargingPhaseLabel}）")
                appendLine("- 实时功率：${sign}${fmt1(snap.powerWatts)} W（实时电流 ${curSign}${snap.currentMa} mA，均值 ${if (snap.averageCurrentMa > 0) "+" else ""}${snap.averageCurrentMa} mA）")
                appendLine("- 电池电压：${fmt2(snap.voltageMv / 1000f)} V（${snap.voltageMv} mV）· 温度：${fmt1(snap.temperatureC)} °C")
                if (snap.internalResistanceMohm > 0) {
                    val heatPart = if (snap.jouleLossMw >= 0) " · 焦耳热耗 ${snap.jouleLossMw} mW" else ""
                    appendLine("- 卡尔曼等效内阻：${snap.internalResistanceMohm} mΩ（置信度 ${snap.resistanceConfidencePct}%）$heatPart")
                }
                if (snap.etaLabel.isNotBlank()) {
                    appendLine("- 续航/充满预估：${snap.etaLabel}")
                }
                append("- 本次会话峰值：功率 ${fmt1(snap.sessionPeakWatts)} W · 温度 ${fmt1(snap.sessionPeakTempC)} °C")
            }.trim()

            "tips", "advice", "care" -> buildString {
                appendLine("🛡️ 电池健康养护建议（当前 ${snap.levelPercent}% · ${fmt1(snap.temperatureC)}°C · ${snap.healthScore}分 ${snap.healthGrade}）：")
                snap.adviceList.forEach { tip -> appendLine("- $tip") }
                val limitText = if (snap.chargeLimitReminderPercent > 0) "${snap.chargeLimitReminderPercent}% 提醒" else "已关闭"
                val heatText = if (snap.overheatAlertEnabled) "已开启（≥42°C）" else "已关闭"
                append("- 当前护电池设置：充电上限提醒 $limitText · 高温预警 $heatText")
            }.trim()

            else -> buildString {
                val sign = if (snap.powerWatts > 0f) "+" else ""
                appendLine("🔋 本机电池实时状态：${snap.levelPercent}%（${snap.statusLabel} · ${snap.pluggedLabel} · ${snap.chargeSpeedTier} · ${snap.chargingPhaseLabel}）")
                appendLine("- 健康评分：${snap.healthScore} 分（${snap.healthGrade}）· 硬件状态：${snap.hardwareHealthLabel}")
                appendLine("- 实时功率：${sign}${fmt1(snap.powerWatts)} W · 电流：${if (snap.currentMa > 0) "+" else ""}${snap.currentMa} mA · 电压：${fmt2(snap.voltageMv / 1000f)} V · 温度：${fmt1(snap.temperatureC)} °C")
                if (snap.internalResistanceMohm > 0) {
                    val heatPart = if (snap.jouleLossMw >= 0) " · 焦耳热耗 ${snap.jouleLossMw} mW" else ""
                    appendLine("- 卡尔曼等效内阻：${snap.internalResistanceMohm} mΩ（置信度 ${snap.resistanceConfidencePct}%）$heatPart")
                }
                if (snap.healthPercent > 0) {
                    appendLine("- 估算容量：${snap.estimatedFullCapacityMah} / ${snap.designCapacityMah} mAh（保持率 ${snap.healthPercent}%）")
                }
                if (snap.cycleCount >= 0) {
                    appendLine("- 充电循环：${snap.cycleCount} 次")
                }
                if (snap.etaLabel.isNotBlank()) {
                    append("- ${snap.etaLabel}")
                }
            }.trim()
        }
    }

    // ---- Internal Hardware Readers & Persistence ----

    private fun loadDesignCapacityOverride(): Int =
        prefs.getInt(K_DESIGN_OVERRIDE_MAH, 0).takeIf { it in 1_000..25_000 } ?: 0

    private fun loadChargeLimitReminder(): Int {
        val v = prefs.getInt(K_CHARGE_LIMIT_PCT, DEFAULT_CHARGE_LIMIT_PCT)
        return if (v <= 0) 0 else v.coerceIn(50, 99)
    }

    private fun loadOverheatAlertEnabled(): Boolean =
        prefs.getBoolean(K_OVERHEAT_ALERT, true)

    private fun loadPersistedInternalResistance(): Int =
        prefs.getInt(K_INTERNAL_RES_MOHM, -1)

    /**
     * Tracks paired `(voltageMv, currentMa)` deltas across real load or charge transitions
     * (`|ΔI| >= 250 mA` within 25s at near-constant SOC) and feeds `(rawMohm, |ΔI|)` into
     * [SolBatteryKalmanFilter]. Returns `(-1, 0)` until a real physical transition is observed.
     */
    private fun updateInternalResistanceLocked(
        nowMs: Long,
        levelPercent: Int,
        voltageMv: Int,
        currentMa: Int,
    ): Pair<Int, Int> {
        if (voltageMv > 0 && currentMa != 0 && historyBuffer.isNotEmpty()) {
            // Walk backward through recent samples within 25s (after the last consumed transition)
            for (i in historyBuffer.size - 1 downTo 0) {
                val prev = historyBuffer[i]
                if (nowMs - prev.timestampMs > IR_PAIR_MAX_WINDOW_MS) break
                if (prev.timestampMs < lastIrObservedTimestampMs) break
                if (abs(levelPercent - prev.levelPercent) > 1) continue
                val rawMohm = estimateInternalResistanceMohm(
                    prevVoltageMv = prev.voltageMv,
                    prevCurrentMa = prev.currentMa,
                    curVoltageMv = voltageMv,
                    curCurrentMa = currentMa,
                )
                if (rawMohm > 0) {
                    val absDeltaI = abs(currentMa - prev.currentMa)
                    val filteredMohm = irKalmanFilter.update(rawMohm.toDouble(), absDeltaI)
                    lastIrObservedTimestampMs = nowMs
                    if (filteredMohm > 0 && (
                            lastPersistedIrMohm < 0 ||
                                abs(filteredMohm - lastPersistedIrMohm) >= 2 ||
                                irKalmanFilter.observationCount != lastPersistedIrSamples
                            )
                    ) {
                        lastPersistedIrMohm = filteredMohm
                        lastPersistedIrSamples = irKalmanFilter.observationCount
                        prefs.edit()
                            .putInt(K_INTERNAL_RES_MOHM, filteredMohm)
                            .putFloat(K_INTERNAL_RES_VAR_P, irKalmanFilter.varianceP.toFloat())
                            .putInt(K_INTERNAL_RES_SAMPLES, irKalmanFilter.observationCount)
                            .apply()
                    }
                    break
                }
            }
        }
        return irKalmanFilter.estimateMohm to irKalmanFilter.confidencePct
    }

    /**
     * Updates and persists the compact rolling 30-day `(dateYmd, peakTempC, peakWatts, healthScore)`
     * daily health & thermal summary in SharedPreferences.
     */
    private fun updateDailyTrendLocked(
        nowMs: Long,
        temperatureC: Float,
        absPowerWatts: Float,
        healthScore: Int,
    ): List<DailyBatteryRecord> {
        val today = currentDateYmd()
        val prev = dailyTrendMap[today]
        val nextTemp = max(prev?.peakTempC ?: 0f, temperatureC.coerceAtLeast(0f))
        val nextWatts = max(prev?.peakWatts ?: 0f, absPowerWatts.coerceAtLeast(0f))
        val updated = DailyBatteryRecord(
            dateYmd = today,
            peakTempC = nextTemp,
            peakWatts = nextWatts,
            healthScore = healthScore.coerceIn(0, 100),
        )
        dailyTrendMap[today] = updated

        val trimmed = dailyTrendMap.values.sortedBy { it.dateYmd }.takeLast(MAX_DAILY_TREND_DAYS)
        if (dailyTrendMap.size > MAX_DAILY_TREND_DAYS) {
            dailyTrendMap.clear()
            trimmed.forEach { dailyTrendMap[it.dateYmd] = it }
        }

        val meaningfulChange = prev == null ||
            (nextTemp - prev.peakTempC) >= 0.2f ||
            (nextWatts - prev.peakWatts) >= 0.5f ||
            prev.healthScore != updated.healthScore
        if (meaningfulChange || (nowMs - lastDailyTrendPersistMs >= 60_000L)) {
            lastDailyTrendPersistMs = nowMs
            prefs.edit().putString(K_DAILY_TREND, encodeDailyTrend(trimmed)).apply()
        }
        return trimmed
    }

    private fun currentDateYmd(): String = runCatching {
        LocalDate.now().toString()
    }.getOrElse {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun resolvePluggedLabel(plugged: Int): String = when {
        (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "交流快充"
        (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB 充电"
        (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "无线充电"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> "底座充电"
        plugged != 0 -> "外部电源"
        else -> "电池供电"
    }

    private fun resolveHardwareHealth(extraHealth: Int): Pair<String, Boolean> = when (extraHealth) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "良好" to true
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "过热" to false
        BatteryManager.BATTERY_HEALTH_DEAD -> "老化严重" to false
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "电压过高" to false
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "硬件异常" to false
        BatteryManager.BATTERY_HEALTH_COLD -> "温度过低" to false
        else -> "正常" to true
    }

    private fun readRealCycleCount(intent: Intent?): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fromIntent = intent?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) ?: -1
            if (fromIntent in 0..10_000) return fromIntent
        }
        val sysfsPaths = arrayOf(
            "/sys/class/power_supply/battery/cycle_count",
            "/sys/class/power_supply/bms/cycle_count",
            "/sys/class/power_supply/max170xx_battery/cycle_count",
        )
        for (path in sysfsPaths) {
            val value = readSysfsInt(path)
            if (value != null && value in 0..10_000) return value
        }
        return -1
    }

    private fun readRealChargeCounterMah(bm: BatteryManager?): Int {
        val raw = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
        }.getOrDefault(Int.MIN_VALUE)
        if (raw == Int.MIN_VALUE || raw <= 0) return -1
        return if (raw > 25_000) {
            (raw / 1_000).takeIf { it > 0 } ?: -1
        } else {
            raw.takeIf { it in 50..25_000 } ?: -1
        }
    }

    @SuppressLint("PrivateApi")
    private fun resolveAutoDesignCapacityMah(): Int {
        if (autoDesignCapacityCached >= 0) return autoDesignCapacityCached

        // 1. Official Android internal PowerProfile (works on most OEMs without root)
        val fromPowerProfile = runCatching {
            val cls = Class.forName("com.android.internal.os.PowerProfile")
            val ctor = cls.getConstructor(Context::class.java)
            val profile = ctor.newInstance(appContext)
            val raw = cls.getMethod("getBatteryCapacity").invoke(profile)
            when (raw) {
                is Double -> raw.roundToInt()
                is Number -> raw.toInt()
                else -> 0
            }
        }.getOrDefault(0)
        if (fromPowerProfile in 1_000..25_000) {
            autoDesignCapacityCached = fromPowerProfile
            return fromPowerProfile
        }

        // 2. Fallback read-only sysfs design capacity nodes
        val sysfsPaths = arrayOf(
            "/sys/class/power_supply/battery/charge_full_design",
            "/sys/class/power_supply/bms/charge_full_design",
            "/sys/class/power_supply/max170xx_battery/charge_full_design",
        )
        for (path in sysfsPaths) {
            val raw = readSysfsInt(path) ?: continue
            val normalized = if (raw > 25_000) raw / 1_000 else raw
            if (normalized in 1_000..25_000) {
                autoDesignCapacityCached = normalized
                return normalized
            }
        }

        autoDesignCapacityCached = 0
        return 0
    }

    private fun readSysfsChargeFullMah(): Int {
        val sysfsPaths = arrayOf(
            "/sys/class/power_supply/battery/charge_full",
            "/sys/class/power_supply/bms/charge_full",
        )
        for (path in sysfsPaths) {
            val raw = readSysfsInt(path) ?: continue
            val normalized = if (raw > 25_000) raw / 1_000 else raw
            if (normalized in 1_000..25_000) return normalized
        }
        return 0
    }

    private fun readSysfsCurrentMa(isCharging: Boolean): Int? {
        val sysfsPaths = arrayOf(
            "/sys/class/power_supply/battery/current_now",
            "/sys/class/power_supply/bms/current_now",
            "/sys/class/power_supply/max170xx_battery/current_now",
        )
        for (path in sysfsPaths) {
            val raw = readSysfsInt(path) ?: continue
            if (raw != 0) return normalizeCurrentMa(raw, isCharging)
        }
        return null
    }

    private fun readSysfsAverageCurrentMa(isCharging: Boolean): Int? {
        val sysfsPaths = arrayOf(
            "/sys/class/power_supply/battery/current_avg",
            "/sys/class/power_supply/bms/current_avg",
            "/sys/class/power_supply/max170xx_battery/current_avg",
        )
        for (path in sysfsPaths) {
            val raw = readSysfsInt(path) ?: continue
            if (raw != 0) return normalizeCurrentMa(raw, isCharging)
        }
        return null
    }

    private fun readSysfsInt(path: String): Int? = runCatching {
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null
        file.readText().trim().toLongOrNull()?.toInt()
    }.getOrNull()

    private fun updateAndResolveEstimatedFullCapacity(
        chargeCounterMah: Int,
        levelPercent: Int,
        designCapacityMah: Int,
    ): Int {
        val minBound = if (designCapacityMah > 0) (designCapacityMah * 0.45f).roundToInt() else 500
        val maxBound = if (designCapacityMah > 0) (designCapacityMah * 1.05f).roundToInt() else 25_000

        if (chargeCounterMah > 0 && levelPercent >= 20) {
            val rawInstant = (chargeCounterMah.toDouble() * 100.0 / levelPercent.toDouble()).roundToInt()
            if (rawInstant in 500..25_000) {
                val clampedInstant = rawInstant.coerceIn(minBound, maxBound)
                val alpha = if (levelPercent >= 70) 0.22f else 0.12f
                val prev = emaFullCapacityMah
                val updated = if (prev <= 0f) {
                    clampedInstant.toFloat()
                } else {
                    val basePrev = prev.coerceIn(minBound.toFloat(), maxBound.toFloat())
                    basePrev * (1f - alpha) + clampedInstant * alpha
                }.coerceIn(minBound.toFloat(), maxBound.toFloat())

                emaFullCapacityMah = updated
                val rounded = updated.roundToInt()
                if (abs(rounded - lastPersistedEmaMah) >= 5 || lastPersistedEmaMah == 0) {
                    lastPersistedEmaMah = rounded
                    prefs.edit().putFloat(K_EMA_FULL_MAH, updated).apply()
                }
                return rounded
            }
        }

        if (emaFullCapacityMah > 0f) {
            return emaFullCapacityMah.roundToInt().coerceIn(minBound, maxBound)
        }

        val fromSysfs = readSysfsChargeFullMah()
        if (fromSysfs > 0) {
            return fromSysfs.coerceIn(minBound, maxBound)
        }

        return 0
    }

    private fun computeEtaLabel(
        bm: BatteryManager?,
        isFull: Boolean,
        isCharging: Boolean,
        levelPercent: Int,
        currentMa: Int,
        averageCurrentMa: Int,
        chargeCounterMah: Int,
        estimatedFullCapacityMah: Int,
        designCapacityMah: Int,
    ): String {
        if (isFull) return "电池已充满"

        if (isCharging) {
            val systemEtaMs = runCatching {
                bm?.computeChargeTimeRemaining() ?: -1L
            }.getOrDefault(-1L)
            if (systemEtaMs > 0L) {
                return "预计 ${formatDurationMs(systemEtaMs)} 充满"
            }
            val fullMah = estimatedFullCapacityMah.takeIf { it > 0 } ?: designCapacityMah
            val effectiveMa = averageCurrentMa.takeIf { it >= 100 } ?: currentMa
            if (fullMah > 0 && effectiveMa >= 100 && levelPercent in 0..99) {
                val remainMah = fullMah.toDouble() * (100 - levelPercent) / 100.0
                val estHours = (remainMah / effectiveMa.toDouble()) * 1.15
                val estMs = (estHours * 3_600_000.0).toLong().coerceIn(60_000L, 24L * 3_600_000L)
                return "预计约 ${formatDurationMs(estMs)} 充满"
            }
            return "正在估算充满时间…"
        }

        // Discharging ETA based on real average/instantaneous current
        val drainMa = abs(averageCurrentMa).takeIf { it >= 35 } ?: abs(currentMa)
        val fullMah = estimatedFullCapacityMah.takeIf { it > 0 } ?: designCapacityMah
        val remainingMah = when {
            chargeCounterMah > 0 -> chargeCounterMah
            fullMah > 0 && levelPercent > 0 -> (fullMah * levelPercent) / 100
            else -> 0
        }
        if (drainMa >= 35 && remainingMah > 0) {
            val estHours = remainingMah.toDouble() / drainMa.toDouble()
            val estMs = (estHours * 3_600_000.0).toLong().coerceIn(60_000L, 120L * 3_600_000L)
            return "预计还可续航 ${formatDurationMs(estMs)}"
        }
        return ""
    }

    private fun buildCareAdvice(
        levelPercent: Int,
        temperatureC: Float,
        voltageMv: Int,
        powerWatts: Float,
        isCharging: Boolean,
        isFull: Boolean,
        hardwareHealthOk: Boolean,
        hardwareHealthLabel: String,
        healthPercent: Int,
        designCapacityMah: Int,
        cycleCount: Int,
        chargeLimitPct: Int,
        internalResistanceMohm: Int = -1,
    ): List<String> {
        val tips = mutableListOf<String>()

        if (!hardwareHealthOk) {
            tips += "⚠️ 系统报告电池硬件状态为「$hardwareHealthLabel」，建议暂停高负载操作并尽快检测电池。"
        }

        when {
            temperatureC >= OVERHEAT_THRESHOLD_C ->
                tips += "🌡️ 当前电池温度较高（${fmt1(temperatureC)}°C），高温会加速电芯衰减，建议取下厚保护壳并避免边充边玩。"
            temperatureC >= 38.0f ->
                tips += "🌡️ 电池略偏暖（${fmt1(temperatureC)}°C），快充或高负载下较常见，保持良好散热更护电池。"
            temperatureC != 0f && temperatureC < 8.0f ->
                tips += "❄️ 当前电池温度偏低（${fmt1(temperatureC)}°C），低温会导致锂电池临时续航下降，回暖后可恢复。"
            temperatureC in 15.0f..36.5f ->
                tips += "✓ 电池温度处于舒适健康区间（${fmt1(temperatureC)}°C），电化学损耗极低。"
        }

        when {
            chargeLimitPct > 0 && (isCharging || isFull) && levelPercent >= chargeLimitPct ->
                tips += "🔋 已达到 ${chargeLimitPct}% 护电池提醒阈值，现在拔掉充电线可有效减少高压满充损耗。"
            isFull ->
                tips += "✓ 电池已充满，长期保持 100% 满电浮充会轻微加快老化，建议适时断开电源。"
            isCharging && abs(powerWatts) >= 25.0f ->
                tips += "⚡ 正在 ${fmt1(abs(powerWatts))}W 超级快充，建议息屏静置以降低温升、提升充入效率。"
            !isCharging && levelPercent in 1..19 ->
                tips += "🪫 当前电量低于 20%，日常建议尽量浅充浅放（20%–85%），避免频繁深度放空。"
            !isCharging && abs(powerWatts) >= 4.5f ->
                tips += "⚡ 当前实时功耗偏高（${fmt1(abs(powerWatts))}W），可点按下方「查看系统耗电排行」排查后台耗电应用。"
        }

        if (isVoltageAbnormal(voltageMv)) {
            tips += "⚠️ 监测到电池电压偏离常见区间（${voltageMv} mV），建议改用原装或认证充电器。"
        }

        when {
            healthPercent in 1..79 ->
                tips += "📉 估算有效容量约为标称容量的 ${healthPercent}%，续航较新机下降明显，可考虑官方更换新电芯。"
            healthPercent >= 90 ->
                tips += "✓ 电池容量保持率约 ${healthPercent}%，状态非常健康，继续保持温和充电习惯即可。"
            designCapacityMah == 0 ->
                tips += "💡 在上方选择您的手机标称电池容量（如 5000 mAh），即可开启更精准的健康保持率测算。"
        }

        if (cycleCount >= 500) {
            tips += "🔄 已累计 ${cycleCount} 次充放电循环，建议开启 80% 或 85% 充电提醒以进一步延缓电芯衰退。"
        }

        when {
            internalResistanceMohm >= 220 ->
                tips += "⚡ 实测电池等效内阻偏高（${internalResistanceMohm} mΩ），电芯已出现早期老化迹象，大功率快充与高负载温升会更明显。"
            internalResistanceMohm in IR_MIN_VALID_MOHM..120 ->
                tips += "✓ 实测电芯等效内阻低（${internalResistanceMohm} mΩ），放电效率与电芯活性表现优秀。"
        }

        if (tips.size < 2) {
            tips += "✓ 保持 20%–85% 日常电量区间并避免 42°C 以上高温充电，可显著延长锂电池使用寿命。"
        }

        return tips.distinct().take(5)
    }

    private fun evaluateAlertsLocked(
        nowMs: Long,
        levelPercent: Int,
        temperatureC: Float,
        isCharging: Boolean,
        isFull: Boolean,
        chargeLimitPct: Int,
        overheatAlertEnabled: Boolean,
    ) {
        // Reset charge-limit alert latch once unplugged or battery drops 5% below limit
        if ((!isCharging && !isFull) || (chargeLimitPct > 0 && levelPercent <= chargeLimitPct - 5)) {
            chargeLimitAlertSentThisCycle = false
        }

        if (chargeLimitPct > 0 && (isCharging || isFull) && levelPercent >= chargeLimitPct && !chargeLimitAlertSentThisCycle) {
            chargeLimitAlertSentThisCycle = true
            postCareNotification(
                notificationId = NOTIF_ID_CHARGE_LIMIT,
                title = "🔋 电量已充至 ${levelPercent}%（护电池提醒）",
                body = "已达到您设定的 ${chargeLimitPct}% 充电上限，现在拔掉电源有助于减缓电池高压老化。",
            )
        }

        // Overheat alert debounce: reset once cooled below 39.5°C, plus 15-minute cooldown
        if (temperatureC <= OVERHEAT_RESET_C) {
            overheatAlertActive = false
        }
        if (overheatAlertEnabled && temperatureC >= OVERHEAT_THRESHOLD_C && !overheatAlertActive) {
            if (nowMs - lastOverheatAlertMs >= OVERHEAT_COOLDOWN_MS) {
                overheatAlertActive = true
                lastOverheatAlertMs = nowMs
                postCareNotification(
                    notificationId = NOTIF_ID_OVERHEAT,
                    title = "🌡️ 电池高温预警（${fmt1(temperatureC)}°C）",
                    body = "当前电池温度已超过 42°C，建议暂缓高负载使用或取下保护壳降温，保护电芯健康。",
                )
            }
        }
    }

    private fun postCareNotification(notificationId: Int, title: String, body: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "电池健康与护充提醒",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "充电上限提醒与电池高温安全预警"
                }
                nm.createNotificationChannel(channel)
            }
            val launchIntent = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pendingIntent = launchIntent?.let {
                PendingIntent.getActivity(
                    appContext,
                    notificationId,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val builder = NotificationCompat.Builder(appContext, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
            if (pendingIntent != null) {
                builder.setContentIntent(pendingIntent)
            }
            nm.notify(notificationId, builder.build())
        }
    }

    companion object {
        private const val PREFS_NAME = "sol_battery_health_v1"
        private const val K_DESIGN_OVERRIDE_MAH = "design_capacity_override_mah"
        private const val K_CHARGE_LIMIT_PCT = "charge_limit_reminder_pct"
        private const val K_OVERHEAT_ALERT = "overheat_alert_enabled"
        private const val K_EMA_FULL_MAH = "ema_estimated_full_mah"
        private const val K_INTERNAL_RES_MOHM = "internal_resistance_mohm"
        private const val K_INTERNAL_RES_VAR_P = "internal_resistance_var_p"
        private const val K_INTERNAL_RES_SAMPLES = "internal_resistance_samples"
        private const val K_DAILY_TREND = "daily_battery_trend_v1"

        private const val DEFAULT_CHARGE_LIMIT_PCT = 85
        private const val MAX_HISTORY_SAMPLES = 60
        private const val MAX_DAILY_TREND_DAYS = 30
        private const val IR_MIN_DELTA_MA = 250
        private const val IR_PAIR_MAX_WINDOW_MS = 25_000L
        private const val IR_MIN_VALID_MOHM = 15
        private const val IR_MAX_VALID_MOHM = 1_500
        private const val OVERHEAT_THRESHOLD_C = 42.0f
        private const val OVERHEAT_RESET_C = 39.5f
        private const val OVERHEAT_COOLDOWN_MS = 15L * 60_000L
        private const val BACKGROUND_ALERT_POLL_INTERVAL_MS = 60_000L

        private const val ALERT_CHANNEL_ID = "sol_battery_health_care_v1"
        private const val NOTIF_ID_CHARGE_LIMIT = 95101
        private const val NOTIF_ID_OVERHEAT = 95102

        @Volatile
        private var instance: SolBatteryHealthEngine? = null

        fun get(context: Context): SolBatteryHealthEngine {
            return instance ?: synchronized(this) {
                instance ?: SolBatteryHealthEngine(context.applicationContext ?: context).also {
                    instance = it
                }
            }
        }

        /**
         * Strictly converts Android framework [BatteryManager.BATTERY_PROPERTY_CURRENT_NOW] /
         * [BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE] readings from microamps (µA) to signed
         * milliamps (mA): positive (`+mA`) when charging, negative (`-mA`) when discharging.
         * Never misinterprets sub-25,000 µA trickle readings as milliamps.
         */
        internal fun normalizeBatteryManagerCurrentMaPrecise(rawMicroAmps: Int, isCharging: Boolean): Double {
            if (rawMicroAmps == Int.MIN_VALUE || rawMicroAmps == 0) return 0.0
            val magnitudeMa = abs(rawMicroAmps.toDouble()) / 1_000.0
            if (magnitudeMa == 0.0) return 0.0
            return if (isCharging) magnitudeMa else -magnitudeMa
        }

        internal fun normalizeBatteryManagerCurrentMa(rawMicroAmps: Int, isCharging: Boolean): Int {
            return normalizeBatteryManagerCurrentMaPrecise(rawMicroAmps, isCharging).roundToInt()
        }

        /**
         * Normalizes raw `/sys/class/power_supply` sysfs current readings where legacy OEM kernels
         * may expose either µA or mA (framework [BatteryManager] properties use
         * [normalizeBatteryManagerCurrentMa] directly instead):
         * - Handles unsupported [Int.MIN_VALUE] safely without overflow.
         * - Converts µA to mA when `abs(raw) > 15_000`, otherwise preserves mA directly.
         * - Enforces consistent sign convention: positive (`+mA`) when charging, negative (`-mA`) when discharging.
         */
        internal fun normalizeCurrentMa(rawProperty: Int, isCharging: Boolean): Int {
            if (rawProperty == Int.MIN_VALUE || rawProperty == 0) return 0
            val absRaw = abs(rawProperty.toLong())
            val magnitudeMa = if (absRaw > 15_000L) (absRaw / 1_000L).toInt() else absRaw.toInt()
            if (magnitudeMa == 0) return 0
            return if (isCharging) magnitudeMa else -magnitudeMa
        }

        /**
         * Computes the composite 0..100 battery health score and Chinese grade label
         * from real capacity retention, hardware health status, temperature safety, and cycle count.
         */
        internal fun computeHealthScore(
            healthPercent: Int,
            hardwareHealthOk: Boolean,
            tempC: Float,
            cycleCount: Int,
        ): Pair<Int, String> = computeCompositeScore(
            healthPercent = healthPercent,
            hardwareHealthOk = hardwareHealthOk,
            tempC = tempC,
            cycleCount = cycleCount,
            voltageMv = 0,
        )

        /**
         * Classifies live power wattage into intuitive Chinese charging/discharging tiers.
         */
        internal fun formatChargeSpeedTier(powerWatts: Float, isCharging: Boolean): String {
            val watts = abs(powerWatts)
            return if (isCharging) {
                when {
                    watts >= 25.0f -> "超级快充"
                    watts >= 12.0f -> "快充"
                    watts >= 4.0f -> "标准充电"
                    else -> "慢充"
                }
            } else {
                when {
                    watts >= 4.5f -> "高负载放电"
                    watts >= 1.2f -> "正常放电"
                    else -> "低功耗待机"
                }
            }
        }

        /**
         * Computes real equivalent battery internal resistance `R_int = |ΔV_mv * 1000 / ΔI_ma|` (in mΩ)
         * across a load/charge transition when `|ΔI_ma| >= 250 mA` and ΔV/ΔI share physical ohmic polarity.
         * Returns `-1` when delta is insufficient or physically invalid.
         */
        internal fun estimateInternalResistanceMohm(
            prevVoltageMv: Int,
            prevCurrentMa: Int,
            curVoltageMv: Int,
            curCurrentMa: Int,
        ): Int {
            if (prevVoltageMv <= 0 || curVoltageMv <= 0) return -1
            if (prevCurrentMa == 0 || curCurrentMa == 0) return -1
            val deltaI = curCurrentMa - prevCurrentMa
            val absDeltaI = abs(deltaI)
            if (absDeltaI < IR_MIN_DELTA_MA) return -1
            val deltaV = curVoltageMv - prevVoltageMv
            // Physical ohmic drop: V_term = V_ocv + I * R_int (charging +I raises V, discharging -I drops V)
            if (deltaV.toLong() * deltaI.toLong() <= 0L) return -1
            val rMohm = ((abs(deltaV).toLong() * 1_000L) / absDeltaI.toLong()).toInt()
            return if (rMohm in IR_MIN_VALID_MOHM..IR_MAX_VALID_MOHM) rMohm else -1
        }

        /**
         * Computes real-time internal ohmic Joule heat dissipation inside the battery cell (in mW):
         * `P_loss_mW = (I_amp^2) * R_int_ohm * 1000`.
         * Returns `-1` when real internal resistance or live current has not been measured yet.
         */
        internal fun computeJouleLossMw(internalResistanceMohm: Int, currentMa: Int): Int {
            if (internalResistanceMohm <= 0 || currentMa == 0) return -1
            val iAmp = abs(currentMa.toDouble()) / 1_000.0
            val rOhm = internalResistanceMohm.toDouble() / 1_000.0
            val lossMw = iAmp * iAmp * rOhm * 1_000.0
            return lossMw.roundToInt().coerceAtLeast(0)
        }

        /**
         * Classifies real electrochemical charging/discharging phase:
         * - `恒流快充阶段 (CC)` (`isCharging && level < 80 && power >= 10W`)
         * - `恒压涓流保护阶段 (CV)` (`isCharging && level in 80..99`)
         * - `充满浮充保持` (`isFull`)
         * - `温和恒流充电 (CC)` (`isCharging && level < 80 && power < 10W`)
         * - `平稳放电` (discharging)
         */
        internal fun resolveChargingPhaseLabel(
            isCharging: Boolean,
            isFull: Boolean,
            levelPercent: Int,
            powerWatts: Float,
        ): String {
            val absW = abs(powerWatts)
            return when {
                isFull -> "充满浮充保持"
                isCharging && levelPercent < 80 && absW >= 10.0f -> "恒流快充阶段 (CC)"
                isCharging && levelPercent in 80..99 -> "恒压涓流保护阶段 (CV)"
                isCharging && levelPercent >= 100 -> "充满浮充保持"
                isCharging -> "温和恒流充电 (CC)"
                else -> "平稳放电"
            }
        }

        internal fun encodeDailyTrend(records: List<DailyBatteryRecord>): String =
            records.takeLast(MAX_DAILY_TREND_DAYS).joinToString(";") { r ->
                "${r.dateYmd}|${fmt1(r.peakTempC)}|${fmt1(r.peakWatts)}|${r.healthScore.coerceIn(0, 100)}"
            }

        internal fun parseDailyTrend(raw: String?): List<DailyBatteryRecord> {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return emptyList()
            return clean.split(';').mapNotNull { entry ->
                val parts = entry.split('|')
                if (parts.size < 4) return@mapNotNull null
                val ymd = parts[0].trim()
                val peakT = parts[1].trim().toFloatOrNull() ?: return@mapNotNull null
                val peakW = parts[2].trim().toFloatOrNull() ?: return@mapNotNull null
                val score = parts[3].trim().toIntOrNull() ?: return@mapNotNull null
                if (ymd.length < 8) return@mapNotNull null
                DailyBatteryRecord(
                    dateYmd = ymd,
                    peakTempC = peakT.coerceIn(0f, 99f),
                    peakWatts = peakW.coerceIn(0f, 300f),
                    healthScore = score.coerceIn(0, 100),
                )
            }.sortedBy { it.dateYmd }.takeLast(MAX_DAILY_TREND_DAYS)
        }

        private fun computeCompositeScore(
            healthPercent: Int,
            hardwareHealthOk: Boolean,
            tempC: Float,
            cycleCount: Int,
            voltageMv: Int,
        ): Pair<Int, String> {
            val hasCapacity = healthPercent in 1..100
            var score = if (hasCapacity) {
                healthPercent.coerceIn(40, 100)
            } else {
                90
            }

            // Cycle wear adjustment (lighter secondary adjustment when real capacity retention is already known)
            if (cycleCount >= 0) {
                score += if (hasCapacity) {
                    when {
                        cycleCount > 800 -> -6
                        cycleCount > 500 -> -4
                        cycleCount > 300 -> -2
                        else -> 0
                    }
                } else {
                    when {
                        cycleCount > 800 -> -18
                        cycleCount > 500 -> -11
                        cycleCount > 300 -> -6
                        cycleCount > 150 -> -2
                        else -> 2
                    }
                }
            }

            // Thermal safety adjustment
            score += when {
                tempC >= 45.0f -> -16
                tempC >= 42.0f -> -8
                tempC >= 38.0f -> -3
                tempC != 0f && tempC < 5.0f -> -6
                else -> 0
            }

            // Voltage safety adjustment (supports both single-cell 3.1-4.55V and series dual-cell 6.2-9.1V packs)
            if (isVoltageAbnormal(voltageMv)) {
                score -= 6
            }

            // Hardware health fault penalty
            if (!hardwareHealthOk) {
                score = (score - 28).coerceAtMost(65)
            }

            val finalScore = score.coerceIn(0, 100)
            val grade = when {
                finalScore >= 92 -> "极佳 S"
                finalScore >= 85 -> "良好 A"
                finalScore >= 78 -> "正常 B"
                finalScore >= 68 -> "建议关注 C"
                else -> "建议检修 D"
            }
            return finalScore to grade
        }

        private fun isVoltageAbnormal(voltageMv: Int): Boolean {
            if (voltageMv <= 0) return false
            val singleCellOk = voltageMv in 3_050..4_550
            val dualCellOk = voltageMv in 6_100..9_150
            return !singleCellOk && !dualCellOk
        }

        private fun formatDurationMs(ms: Long): String {
            val totalMins = ((ms + 30_000L) / 60_000L).coerceAtLeast(1L)
            val hours = totalMins / 60L
            val mins = totalMins % 60L
            return when {
                hours > 0L && mins > 0L -> "${hours} 小时 ${mins} 分"
                hours > 0L -> "${hours} 小时"
                else -> "${mins} 分钟"
            }
        }

        private fun fmt1(v: Float): String = String.format(Locale.US, "%.1f", v)

        private fun fmt2(v: Float): String = String.format(Locale.US, "%.2f", v)
    }
}
