/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.lang.reflect.Method

/**
 * Forward-compatible **Android 17 (API 37 / Cinnamon Bun)** & **Android 16 (API 36)** runtime helpers.
 *
 * Compiles cleanly against `compileSdk = 36` using string permission constants, numeric API 37 gates,
 * and cached reflection so Sol Next unlocks 100% native Android 17 capabilities at runtime with zero
 * compile or linkage errors on earlier Android versions (Android 10–17 / API 29–37).
 */
object SolAndroid17Compat {
    const val ANDROID_16_API = 36
    const val ANDROID_17_API = 37

    /** Android 17 runtime permission gating LAN / mDNS / NSD discovery (`ACCESS_LOCAL_NETWORK`). */
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Android 16/17 permission for Live Updates promoted ongoing status-bar chips. */
    const val PERMISSION_POST_PROMOTED_NOTIFICATIONS = "android.permission.POST_PROMOTED_NOTIFICATIONS"

    /** Android 16/17 `Notification` extra opting an ongoing Live Update into promoted status-bar chips. */
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    /** Supported Android range label for diagnostics & settings copy. */
    const val SUPPORTED_ANDROID_RANGE_LABEL = "Android 10–17"

    /** Pure JVM-testable check for Android 17 (API 37+). */
    fun isAndroid17OrAbove(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= ANDROID_17_API

    /** Pure JVM-testable check for whether `ACCESS_LOCAL_NETWORK` runtime permission applies. */
    fun requiresLocalNetworkPermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= ANDROID_17_API

    /** Pure JVM-testable check for whether boot-receiver FGS launches must be deferred (Android 17+). */
    fun shouldDeferBootForegroundService(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= ANDROID_17_API

    /**
     * Pure JVM-testable ADPF frame-budget calculation for any display max refresh rate (`60..240Hz`).
     * Clamps output cleanly to `[4_166_666ns (240Hz), 16_666_666ns (60Hz)]`.
     */
    fun computeTargetWorkDurationNs(refreshHz: Int): Long {
        val clampedHz = refreshHz.coerceIn(60, 240)
        return (1_000_000_000L / clampedHz.toLong()).coerceIn(4_166_666L, 16_666_666L)
    }

    /**
     * Pure JVM-testable trim-level filter for Android 17 `MemoryLimiter:AnonSwap` cache trimming.
     * Matches `TRIM_MEMORY_RUNNING_LOW` (10), `TRIM_MEMORY_RUNNING_CRITICAL` (15),
     * `TRIM_MEMORY_UI_HIDDEN` (20), `TRIM_MEMORY_BACKGROUND` (40), `TRIM_MEMORY_MODERATE` (60),
     * and `TRIM_MEMORY_COMPLETE` (80).
     */
    fun shouldTrimTransientCaches(level: Int): Boolean = level >= 10

    /**
     * Pure JVM-testable trim-level filter for releasing idle standby virtual screens.
     * Triggers on genuine memory pressure or cached backgrounding (`10, 15, 40, 60, 80`)
     * while avoiding unnecessary teardown on routine UI backgrounding (`TRIM_MEMORY_UI_HIDDEN = 20`).
     */
    @Suppress("DEPRECATION")
    fun shouldTrimIdleVirtualScreens(level: Int): Boolean =
        level >= 10 && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

    /**
     * Returns `true` when Sol Next may perform local-network / mDNS / NSD discovery.
     * Always returns `true` on Android <= 16; on Android 17 (API 37+), checks `ACCESS_LOCAL_NETWORK`.
     */
    fun hasLocalNetworkPermission(context: Context): Boolean {
        if (!requiresLocalNetworkPermission()) return true
        return runCatching {
            ContextCompat.checkSelfPermission(context, PERMISSION_ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private val canPostPromotedMethod: Method? by lazy {
        runCatching {
            NotificationManager::class.java.getMethod("canPostPromotedNotifications")
        }.getOrNull()
    }

    /**
     * Checks Android 16/17 (`API 36+`) `NotificationManager.canPostPromotedNotifications()` via cached
     * reflection. Returns `false` on API < 36 or if explicitly denied; degrades safely on any OEM error.
     */
    fun canPostPromotedNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < ANDROID_16_API) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val method = canPostPromotedMethod ?: return true
        return runCatching {
            (method.invoke(nm) as? Boolean) == true
        }.getOrDefault(false)
    }
}
