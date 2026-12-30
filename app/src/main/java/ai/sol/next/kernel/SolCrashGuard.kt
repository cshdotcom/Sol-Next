/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.kernel

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android handles mobile crashes. Only abnormal exit categories enter the local journal.
 * Raw crash reports belong to legacy non-mobile builds.
 */
object SolCrashGuard {
    private const val TAG = "SolCrashGuard"
    private const val CRASH_FILE_NAME = "last-crash.txt"

    @Volatile
    private var installed = false

    @Volatile
    internal var lastMobileExit = MobileExitPolicy.Decision()
        private set

    @androidx.annotation.WorkerThread
    internal fun inspectMobileExit(app: Application): MobileExitPolicy.Decision {
        val decision = try {
            MobileExitHistory.inspect(app)
        } catch (_: RuntimeException) {
            // An unavailable system service must not prevent a normal launch.
            MobileExitPolicy.Decision()
        }
        lastMobileExit = decision
        if (decision.cause in DiagnosticJournal.abnormal && app is SolNextApp) {
            // Already on the startup IO worker. Never pass exception text or OS descriptions.
            runCatching { MobileDiagnostics.exit(app, app.auth.account.value?.uid, decision.cause) }
        }
        return decision
    }

    fun install(context: Context) {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            MobileDiagnostics.start(context)
            return
        }
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { recordCrash(app, thread.name, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun recordNonFatal(context: Context, tag: String, throwable: Throwable) {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            val app = context.applicationContext as? SolNextApp
            if (app != null && app.mobileAccountRead.ready) {
                MobileDiagnostics.record(app, app.auth.account.value?.uid, "runtime_error")
            }
            Log.w(TAG, "Non-fatal application error")
            return
        }
        runCatching {
            Log.w(TAG, "Non-fatal [$tag]: ${throwable.javaClass.simpleName}: ${throwable.message}", throwable)
        }
        runCatching {
            val app = context.applicationContext
            writeReport(app, "NON_FATAL [$tag]", throwable)
        }
    }

    fun readLastCrash(context: Context): String? = runCatching {
        if (BuildConfig.SOL_CODEX_MOBILE) return@runCatching when (val cause = lastMobileExit.cause) {
            MobileExitPolicy.Cause.JAVA_CRASH, MobileExitPolicy.Cause.NATIVE_CRASH -> cause.name
            else -> null
        }
        val f = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
        if (f.isFile) f.readText(Charsets.UTF_8).take(4000) else null
    }.getOrNull()

    fun clearLastCrash(context: Context) {
        lastMobileExit = MobileExitPolicy.Decision()
        runCatching { File(context.applicationContext.filesDir, CRASH_FILE_NAME).delete() }
        runCatching { context.applicationContext.getExternalFilesDir(null)?.let { File(it, CRASH_FILE_NAME).delete() } }
    }

    private fun recordCrash(app: Context, threadName: String, throwable: Throwable) {
        Log.e(TAG, "Uncaught exception on thread=$threadName", throwable)
        writeReport(app, "FATAL thread=$threadName", throwable)
    }

    private fun writeReport(app: Context, header: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER}/${Build.SOC_MODEL}" else Build.HARDWARE
        val abis = runCatching { Build.SUPPORTED_ABIS.joinToString(",") }.getOrDefault("")
        val report = buildString {
            appendLine("=== Sol Next Crash Report ===")
            appendLine("time=$ts")
            appendLine("event=$header")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}, SoC=$soc, ABIs=$abis)")
            appendLine(sw.toString())
        }
        runCatching { File(app.filesDir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8) }
        runCatching {
            app.getExternalFilesDir(null)?.let { dir ->
                dir.mkdirs()
                File(dir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8)
            }
        }
    }
}
