/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import android.content.SharedPreferences
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Shared policy for per-build adaptive touch re-calibration, paired A/B verification decisions,
 * shift limits aligned with [ai.sol.next.core.agent.TouchFit], and authoritative snapshot input sizing.
 */
internal object TouchAdaptationPolicy {
    /**
     * Pure 1:1 native coordinate mode: adaptive calibration is permanently disabled so noisy
     * probe samples or stale warp profiles can never shift taps, drags, or multi-touch off-target.
     */
    const val ADAPTIVE_CALIBRATION_ENABLED = false

    const val MAX_SAMPLE_ERROR_DP = 23f
    const val MAX_CORRECTION_SHIFT_DP = 12f

    enum class CalibrationAction {
        APPLY_CANDIDATE,
        RESET_STALE_PROFILE,
        KEEP_EXISTING,
    }

    data class CalibrationVerdict(
        val action: CalibrationAction,
        val baselineRms: Double,
        val candidateRms: Double,
    )

    fun buildKey(profileKey: String): String = "$profileKey:build"

    fun needsCheckForBuild(checkedBuild: Int, currentBuild: Int): Boolean =
        currentBuild > 0 && checkedBuild != currentBuild

    fun isCompletedForBuild(
        prefs: SharedPreferences,
        profileKey: String,
        currentBuild: Int = BuildConfig.VERSION_CODE,
    ): Boolean = !needsCheckForBuild(prefs.getInt(buildKey(profileKey), 0), currentBuild)

    fun markCompletedForBuild(
        prefs: SharedPreferences,
        profileKey: String,
        currentBuild: Int = BuildConfig.VERSION_CODE,
    ) {
        prefs.edit()
            .putBoolean(profileKey, true)
            .putInt(buildKey(profileKey), currentBuild)
            .apply()
    }

    fun maxSampleErrorPx(density: Float): Float =
        MAX_SAMPLE_ERROR_DP * density.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 8f).let { it ?: 1f }

    fun maxShiftPx(density: Float): Float =
        MAX_CORRECTION_SHIFT_DP * density.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 8f).let { it ?: 1f }

    fun virtualMaxShiftPx(dpi: Int): Float =
        maxShiftPx(dpi.coerceIn(120, 840) / 160f)

    fun rms(errors: List<Double>): Double {
        if (errors.isEmpty()) return 0.0
        return sqrt(errors.sumOf { it * it } / errors.size)
    }

    fun evaluateTapCheck(
        proposalAccepted: Boolean,
        hasExistingProfile: Boolean,
        baselineErrors: List<Double>,
        candidateErrors: List<Double>,
        density: Float,
    ): CalibrationVerdict {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 8f) ?: 1f
        if (baselineErrors.isEmpty() || baselineErrors.size != candidateErrors.size ||
            baselineErrors.any { !it.isFinite() || it < 0.0 } ||
            candidateErrors.any { !it.isFinite() || it < 0.0 }
        ) {
            return CalibrationVerdict(CalibrationAction.KEEP_EXISTING, 0.0, 0.0)
        }
        val oldRms = rms(baselineErrors)
        val newRms = rms(candidateErrors)
        val oldMax = baselineErrors.max()
        val newMax = candidateErrors.max()
        val maxSlack = max(0.5, 0.25 * safeDensity.toDouble())
        val requiredGain = max(0.15, oldRms * 0.08)
        val improved = newRms + requiredGain < oldRms && newMax <= oldMax + maxSlack
        val action = when {
            proposalAccepted && improved -> CalibrationAction.APPLY_CANDIDATE
            !proposalAccepted && hasExistingProfile && improved -> CalibrationAction.RESET_STALE_PROFILE
            else -> CalibrationAction.KEEP_EXISTING
        }
        return CalibrationVerdict(action, oldRms, newRms)
    }

    fun resolveSnapshotInputSize(
        snapWidth: Int,
        snapHeight: Int,
        authoritativeWidth: Int?,
        authoritativeHeight: Int?,
        bitmapWidth: Int,
        bitmapHeight: Int,
    ): Pair<Int, Int> {
        val authW = authoritativeWidth?.takeIf { it > 0 }
        val authH = authoritativeHeight?.takeIf { it > 0 }
        if (authW != null && authH != null) return authW to authH
        val baseW = snapWidth.takeIf { it > 0 }
        val baseH = snapHeight.takeIf { it > 0 }
        if (baseW != null && baseH != null) {
            if (bitmapWidth > 0 && bitmapHeight > 0 && (bitmapWidth > bitmapHeight) != (baseW > baseH)) {
                return baseH to baseW
            }
            return baseW to baseH
        }
        return bitmapWidth.coerceAtLeast(1) to bitmapHeight.coerceAtLeast(1)
    }
}
