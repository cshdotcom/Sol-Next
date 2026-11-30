/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import kotlin.math.max
import kotlin.math.min

/**
 * Foldable 3D Screen-Bucket Tracker (`(screenWidthBucket, foldState, displayId)`).
 *
 * Designed for dual-screen foldables (e.g. Samsung W26 / Z Fold / Huawei Mate X / Xiaomi MIX Fold):
 * combines live `Sensor.TYPE_HINGE_ANGLE` (API 30+) with dynamic screen aspect ratio so inner unfolded
 * screens (`FLAT`), half-folded tent/flex screens (`HALF_OPENED`), and narrow outer cover screens
 * (`FOLDED`) NEVER share or corrupt coordinate anchors, negative samples, or JIT compiled skills!
 */
class SolFoldableBucketTracker(context: Context) {

    enum class FoldState {
        FOLDED,
        HALF_OPENED,
        FLAT,
        UNKNOWN,
    }

    private val app = context.applicationContext
    private val sensorManager = runCatching { app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }.getOrNull()

    @Volatile
    private var hingeAngleDeg: Float = -1f

    @Volatile
    private var started = false

    private val hingeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val deg = event?.values?.firstOrNull() ?: return
            if (deg in 0f..360f) {
                hingeAngleDeg = deg
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start() {
        if (started) return
        started = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val hinge = sensorManager?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
                if (hinge != null) {
                    sensorManager?.registerListener(hingeListener, hinge, SensorManager.SENSOR_DELAY_NORMAL)
                }
            }
        }
    }

    fun currentFoldState(widthPx: Int, heightPx: Int): FoldState {
        val deg = hingeAngleDeg
        if (deg >= 0f) {
            return when {
                deg < 35f -> FoldState.FOLDED
                deg <= 145f -> FoldState.HALF_OPENED
                else -> FoldState.FLAT
            }
        }
        // Aspect-ratio heuristic fallback when hinge sensor hasn't emitted yet or on OEMs hiding TYPE_HINGE_ANGLE
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val ratio = min(w, h).toFloat() / max(w, h).toFloat()
        return when {
            ratio >= 0.72f -> FoldState.FLAT // Unfolded square-ish inner foldable display (e.g. W26 inner)
            ratio <= 0.50f -> FoldState.FOLDED // Tall narrow outer cover screen (e.g. W26 outer)
            else -> FoldState.UNKNOWN
        }
    }

    fun bucketKeyFor(widthPx: Int, heightPx: Int, displayId: Int = 0): String {
        val wb = (widthPx.coerceAtLeast(1) / 120)
        val hb = (heightPx.coerceAtLeast(1) / 120)
        val fs = currentFoldState(widthPx, heightPx).name
        return "w${wb}x${hb}_${fs}_d$displayId"
    }

    fun telemetryLabel(): String {
        val dm = app.resources.displayMetrics
        val fs = currentFoldState(dm.widthPixels, dm.heightPixels).name
        val degStr = if (hingeAngleDeg >= 0f) " (${hingeAngleDeg.toInt()}°)" else ""
        return "${bucketKeyFor(dm.widthPixels, dm.heightPixels, 0)}$degStr · $fs"
    }
}
