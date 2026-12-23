// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.SolNextApp
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.security.MessageDigest

/** No shell, tap emulation, or permission grant. Android owns the final decision. */
internal object IdleInstallPolicy {
    fun canStage(sdk: Int, automatic: Boolean, idleInstall: Boolean, permitted: Boolean, interactive: Boolean,
                 busy: Boolean, newer: Boolean, attempted: Boolean): Boolean =
        sdk >= 31 && automatic && idleInstall && permitted && !interactive && !busy && newer && !attempted
}

internal const val IDLE_RESULT = "ai.sol.next.OTA_INSTALL_RESULT"
internal const val IDLE_PREF = "sol_idle_install"
internal const val IDLE_SESSION = "session"

class IdleInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != IDLE_RESULT) return
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val prefs = context.getSharedPreferences(IDLE_PREF, Context.MODE_PRIVATE)
        if (id < 0 || prefs.getInt(IDLE_SESSION, -1) != id) return
        prefs.edit().remove(IDLE_SESSION).apply()
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_SUCCESS) return
        // Do not open confirmation UI over another app. Keep the original verified
        // APK for a subsequent explicit tap through the existing installer.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        }
        (context.applicationContext as? SolNextApp)?.otaManager?.onIdleInstallDeclined()
    }
}

@RequiresApi(31)
internal fun submitIdleUpdate(app: SolNextApp, apk: File, digest: String, allowed: () -> Boolean): Boolean {
    if (!allowed()) return false
    val installer = app.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(app.packageName)
        setSize(apk.length())
        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
    }
    val id = installer.createSession(params)
    val prefs = app.getSharedPreferences(IDLE_PREF, Context.MODE_PRIVATE)
    var submitted = false
    try {
        installer.openSession(id).use { session ->
            val sha = MessageDigest.getInstance("SHA-256")
            session.openWrite("base.apk", 0, apk.length()).use { stream ->
                apk.inputStream().use { input ->
                    val bytes = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        sha.update(bytes, 0, count)
                        stream.write(bytes, 0, count)
                    }
                }
                session.fsync(stream)
            }
            val actual = sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (actual != digest || !allowed()) return false
            val callback = PendingIntent.getBroadcast(
                app, id, Intent(app, IdleInstallReceiver::class.java).setAction(IDLE_RESULT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            if (!prefs.edit().putInt(IDLE_SESSION, id).putString("attempt", digest).commit()) return false
            session.commit(callback.intentSender)
            submitted = true
        }
        return true
    } finally {
        if (!submitted) {
            runCatching { installer.abandonSession(id) }
            if (prefs.getInt(IDLE_SESSION, -1) == id) prefs.edit().remove(IDLE_SESSION).apply()
        }
    }
}
