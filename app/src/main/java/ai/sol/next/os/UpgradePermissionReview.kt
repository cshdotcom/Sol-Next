/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp

/**
 * Tracks whether the user has reviewed and re-configured system permissions for the current
 * installed build. After every app update (versionCode change), Android / OEM ROMs may disconnect
 * the Accessibility Service (even while the Settings toggle still appears ON) or drop background
 * helper / overlay / keep-alive permissions. Aurora checks the selected feature at use. Editions
 * with a startup wizard continue to review their existing setup once per build.
 */
internal object UpgradePermissionReview {
    private const val PREFS_NAME = "sol_permission_review"
    private const val KEY_REVIEWED_BUILD = "reviewed_build"

    enum class GuideStep {
        RUNTIME,
        ACCESSIBILITY,
        OVERLAY,
        BATTERY,
        WIRELESS,
        COMPLETE,
    }

    private fun prefs(app: SolNextApp) = app.getSharedPreferences(PREFS_NAME, 0)

    fun required(previous: Int, current: Int, existingInstall: Boolean, onDemand: Boolean = false): Boolean =
        !onDemand && previous != current && (previous > 0 || existingInstall)

    fun nextGuideStep(
        runtimeGranted: Boolean,
        accessibilityConnected: Boolean,
        overlayGranted: Boolean,
        batteryGranted: Boolean,
        wirelessNeeded: Boolean,
        wirelessConnected: Boolean,
    ): GuideStep = when {
        !runtimeGranted -> GuideStep.RUNTIME
        !accessibilityConnected -> GuideStep.ACCESSIBILITY
        !overlayGranted -> GuideStep.OVERLAY
        !batteryGranted -> GuideStep.BATTERY
        wirelessNeeded && !wirelessConnected -> GuideStep.WIRELESS
        else -> GuideStep.COMPLETE
    }

    @Suppress("DEPRECATION")
    fun pending(app: SolNextApp): Boolean {
        val previous = prefs(app).getInt(KEY_REVIEWED_BUILD, 0)
        if (previous == BuildConfig.VERSION_CODE) return false
        val existing = previous > 0 ||
            app.settings.onboardingCompletedOnce.value ||
            app.settings.mandatoryPermsVerified.value ||
            runCatching {
                val info = app.packageManager.getPackageInfo(app.packageName, 0)
                info.lastUpdateTime > info.firstInstallTime
            }.getOrDefault(false)
        return required(previous, BuildConfig.VERSION_CODE, existing, SolPermissionBootstrap.permissionsOnDemand())
    }

    fun acknowledge(app: SolNextApp) {
        if (prefs(app).getInt(KEY_REVIEWED_BUILD, 0) != BuildConfig.VERSION_CODE) {
            prefs(app).edit().putInt(KEY_REVIEWED_BUILD, BuildConfig.VERSION_CODE).apply()
        }
    }
}
