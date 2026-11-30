/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.kernel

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
 * Process-wide crash guard & persistent breadcrumb recorder.
 *
 * Writes exact uncaught JVM/Kotlin crash stack traces (along with SoC/SDK/ABI and last active
 * NPU probe stage) to both internal `filesDir/last_crash.txt` and external
 * `/storage/emulated/0/Android/data/ai.sol.next/files/last-crash.txt` for instant diagnosis.
 */
object SolCrashGuard {
    private const val TAG = "SolCrashGuard"
    private const val CRASH_FILE_NAME = "last-crash.txt"

    @Volatile
    private var installed = false

    fun install(context: Context) {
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
        runCatching {
            Log.w(TAG, "Non-fatal [$tag]: ${throwable.javaClass.simpleName}: ${throwable.message}", throwable)
        }
        runCatching {
            val app = context.applicationContext
            writeReport(app, "NON_FATAL [$tag]", throwable)
        }
    }

    fun readLastCrash(context: Context): String? = runCatching {
        val f = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
        if (f.isFile) f.readText(Charsets.UTF_8).take(4000) else null
    }.getOrNull()

    fun clearLastCrash(context: Context) {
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
