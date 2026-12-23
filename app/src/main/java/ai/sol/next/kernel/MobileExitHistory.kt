// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.kernel

import ai.sol.next.BuildConfig
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.WorkerThread

/** On API 37+, called once on Dispatchers.IO. Only inspect our own main Android process. */
internal object MobileExitHistory {
    @WorkerThread
    fun inspect(app: Application): MobileExitPolicy.Decision {
        if (!BuildConfig.SOL_CODEX_MOBILE || Build.VERSION.SDK_INT < 37 ||
            Application.getProcessName() != app.packageName) return MobileExitPolicy.Decision()
        val manager = app.getSystemService(ActivityManager::class.java) ?: return MobileExitPolicy.Decision()
        val startedAt = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
        val version = BuildConfig.VERSION_CODE
        // This is a per-process diagnostic marker, not a system setting. One call per process.
        try {
            manager.setProcessStateSummary(MobileExitPolicy.marker(version, startedAt))
        } catch (_: RuntimeException) {
            // A missing marker cannot trigger crash-loop protection.
        }
        val pressure = underPressure(manager)
        val uid = Process.myUid()
        val records = try {
            manager.getHistoricalProcessExitReasons(app.packageName, 0, 12).asSequence()
                .filter { it.processName == app.packageName && it.realUid == uid && it.packageUid == uid }
                .map { exit ->
                    val details = if (exit.reason == ApplicationExitInfo.REASON_OTHER) exit.description else null
                    MobileExitPolicy.Exit(MobileExitPolicy.classify(exit.reason, details), exit.timestamp,
                        MobileExitPolicy.readMarker(exit.processStateSummary))
                }.toList()
        } catch (_: RuntimeException) {
            emptyList()
        }
        return MobileExitPolicy.decide(records, version, startedAt, pressure)
    }

    @WorkerThread
    fun underPressure(app: Application): Boolean = try {
        app.getSystemService(ActivityManager::class.java)?.let(::underPressure) == true
    } catch (_: RuntimeException) {
        false
    }

    private fun underPressure(manager: ActivityManager): Boolean = try {
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        MobileExitPolicy.currentPressure(info.lowMemory, info.availMem, info.threshold)
    } catch (_: RuntimeException) {
        false
    }
}
