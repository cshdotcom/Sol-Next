/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File

/**
 * Maintains `<externalFilesDir>/usb-start.sh` so the user can activate Sol Next's Android 16
 * Background Virtual Display Helper with a single ADB command:
 *   `adb shell sh /storage/emulated/0/Android/data/ai.sol.next/files/usb-start.sh`
 *
 * When disconnected, writes an atomic script containing a fresh one-time nonce and exact APK
 * cert pin. Once connected, replaces the file with a no-nonce stub so no secret lingers on disk.
 */
class SolUsbStartScript(
    context: Context,
    private val hub: SolBgHelperHub,
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var started = false

    fun scriptFile(): File? = app.getExternalFilesDir(null)?.let { File(it, SolBgHandoff.USB_SCRIPT_NAME) }

    fun scriptPath(): String =
        scriptFile()?.absolutePath
            ?: "/storage/emulated/0/Android/data/${app.packageName}/files/${SolBgHandoff.USB_SCRIPT_NAME}"

    fun command(): String = SolBgHandoff.usbCommand(scriptPath())

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(hub.connected, hub.nonceVersion) { isConnected, _ -> isConnected }
                .collect { isConnected -> writeScript(isConnected) }
        }
    }

    fun refresh() {
        scope.launch {
            writeScript(hub.connected.value)
        }
    }

    @Synchronized
    private fun writeScript(connected: Boolean) {
        val target = scriptFile() ?: return
        val content = runCatching {
            if (connected) {
                SolBgHandoff.buildConnectedStubScript(app.packageName, target.absolutePath)
            } else {
                SolBgHandoff.buildUsbStartScript(
                    apkPath = app.applicationInfo.sourceDir,
                    packageName = app.packageName,
                    appUid = Process.myUid(),
                    certPin = SolBgHandoff.ownCertPin(app),
                    nonce = hub.usbNonce(),
                    scriptPath = target.absolutePath,
                )
            }
        }.getOrElse { t ->
            Log.w(TAG, "Unable to construct ${target.name}", t)
            return
        }

        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                check(tmp.renameTo(target)) { "Atomic rename failed for ${target.absolutePath}" }
            }
        }.onFailure { t ->
            Log.w(TAG, "Unable to write ${target.absolutePath}", t)
        }
    }

    companion object {
        private const val TAG = "SolUsbStartScript"
    }
}
