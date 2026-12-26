/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Process-wide hub for the Android 16 Background Shell Helper (`ISolBgShell`).
 *
 * Accepts Binder handoffs exclusively from `Process.SHELL_UID` (2000) or `0` (root)
 * bearing a matching one-time nonce and matching APK path, verifies remote identity,
 * rotates to a fresh resume nonce, and auto-cleans via [IBinder.linkToDeath].
 */
class SolBgHelperHub(context: Context) {
    data class HelperStatus(
        val connected: Boolean = false,
        val helperUid: Int = -1,
        val helperPid: Int = -1,
        val connectedAtMs: Long = 0L,
        val lastRejection: String? = null,
    )

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appToken = Binder()
    private val nonceLock = Any()

    private val _shell = MutableStateFlow<ISolBgShell?>(null)
    val shell: StateFlow<ISolBgShell?> = _shell.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _status = MutableStateFlow(HelperStatus())
    val status: StateFlow<HelperStatus> = _status.asStateFlow()

    private val _nonceVersion = MutableStateFlow(0)
    val nonceVersion: StateFlow<Int> = _nonceVersion.asStateFlow()

    fun currentShell(): ISolBgShell? = _shell.value

    /** Executes an Android `uid=2000` shell system command (e.g. `svc`, `cmd`, `settings`, `am`) in ~10-20ms. */
    fun runShellCommand(command: String): Pair<Int, String>? {
        val sh = _shell.value ?: return null
        val raw = try {
            sh.runShellCommand(command)
        } catch (dead: android.os.DeadObjectException) {
            Log.w(TAG, "Shell helper binder died during command; clearing stale reference")
            clearShellIfSame(sh)
            return null
        } catch (t: Throwable) {
            Log.w(TAG, "runShellCommand failed: ${t.message}")
            if (!sh.asBinder().isBinderAlive) clearShellIfSame(sh)
            return null
        } ?: return null
        return when {
            raw.startsWith("OK:") -> 0 to raw.removePrefix("OK:")
            raw.startsWith("ERR:") -> {
                val rest = raw.removePrefix("ERR:")
                val sep = rest.indexOf(':')
                val code = if (sep > 0) rest.substring(0, sep).toIntOrNull() ?: -1 else -1
                val msg = if (sep > 0) rest.substring(sep + 1) else rest
                code to msg
            }
            else -> 0 to raw
        }
    }

    fun ping(): Boolean {
        val sh = _shell.value ?: return false
        // Only death of this specific Binder invalidates the verified handoff. A failed IPC
        // still fails this operation, but it must not tear down all running displays.
        val alive = try {
            sh.ping()
        } catch (_: android.os.DeadObjectException) {
            clearShellIfSame(sh)
            return false
        } catch (_: Exception) {
            false
        }
        if (!alive && !sh.asBinder().isBinderAlive) clearShellIfSame(sh)
        return alive && _shell.value === sh && _connected.value
    }

    /**
     * Zero-Wi-Fi local IPC wakeup: pings a surviving `uid=2000` [SolBgHelperMain] daemon over its
     * kernel-authenticated (`SO_PEERCRED`) abstract Unix domain socket so it immediately re-attaches
     * via Binder without needing Wi-Fi or ADB. Fails fast (<5ms) when no helper daemon is listening.
     */
    suspend fun tryWakeHelperAndAwait(timeoutMs: Long = 1_800L): Boolean = withContext(Dispatchers.IO) {
        if (_connected.value && ping()) return@withContext true
        val socketName = SolBgHandoff.wakeupSocketName(app.packageName)
        val pinged = try {
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                socket.soTimeout = 500
                socket.outputStream.write(1)
                socket.outputStream.flush()
                runCatching { socket.inputStream.read() }
                true
            }
        } catch (_: IOException) {
            // No helper daemon listening (ECONNREFUSED / ENOENT) or blocked — fail fast without waiting.
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Local wakeup socket ping failed: ${t.message}")
            false
        }
        if (!pinged) return@withContext _connected.value && ping()
        if (_connected.value && ping()) return@withContext true
        val clampedTimeout = timeoutMs.coerceAtLeast(100L)
        val online = withTimeoutOrNull(clampedTimeout) {
            connected.first { it }
        } == true
        online && ping()
    }

    fun probeCallAudio(mode: Int): Bundle? {
        val sh = _shell.value ?: return null
        return try {
            sh.probeCallAudio(mode)
        } catch (dead: android.os.DeadObjectException) {
            clearShellIfSame(sh)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "probeCallAudio failed: ${t.message}")
            null
        }
    }

    fun openCallAudio(mode: Int, owner: IBinder): Bundle? {
        val sh = _shell.value ?: return null
        return try {
            sh.openCallAudio(mode, owner)
        } catch (dead: android.os.DeadObjectException) {
            clearShellIfSame(sh)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "openCallAudio failed: ${t.message}")
            null
        }
    }

    fun stopCallAudio(owner: IBinder) {
        val sh = _shell.value ?: return
        runCatching { sh.stopCallAudio(owner) }
    }

    fun flushCallAudio(owner: IBinder): Boolean {
        val sh = _shell.value ?: return false
        return runCatching { sh.flushCallAudio(owner) }.getOrDefault(false)
    }

    fun callAudioStats(owner: IBinder): Bundle? {
        val sh = _shell.value ?: return null
        return runCatching { sh.callAudioStats(owner) }.getOrNull()
    }

    /** Returns an active USB start-script nonce (rotating after half of its 24h TTL). */
    fun usbNonce(): String = synchronized(nonceLock) {
        val now = System.currentTimeMillis()
        val existing = prefs.getString(KEY_USB_NONCE, null)
        val issuedAt = prefs.getLong(KEY_USB_ISSUED_AT, 0L)
        if (!existing.isNullOrBlank() && (now - issuedAt) in 0L..(USB_NONCE_TTL_MS / 2L)) {
            return@synchronized existing
        }
        val fresh = SolBgHandoff.randomNonce()
        prefs.edit()
            .putString(KEY_USB_NONCE, fresh)
            .putLong(KEY_USB_ISSUED_AT, now)
            .commit()
        fresh
    }

    /** Issues a short-lived launch nonce for direct exec startup. */
    fun issueLaunchNonce(): String = synchronized(nonceLock) {
        val fresh = SolBgHandoff.randomNonce()
        prefs.edit()
            .putString(KEY_LAUNCH_NONCE, fresh)
            .putLong(KEY_LAUNCH_ISSUED_AT, SystemClock.elapsedRealtime())
            .commit()
        fresh
    }

    /** Revokes all outstanding nonces and drops the active helper reference. */
    fun resetAndDisconnect() {
        val prev = synchronized(this) {
            synchronized(nonceLock) {
                prefs.edit().clear().commit()
                _nonceVersion.value += 1
            }
            val previous = _shell.value
            _shell.value = null
            _connected.value = false
            _status.value = HelperStatus()
            previous
        }
        // A remote call may block or trigger a death callback. Never hold the handoff lock here.
        runCatching { prev?.destroyAll() }
    }

    @Synchronized
    fun offer(extras: Bundle?, callingUid: Int, callingPid: Int): Bundle {
        if (!SolBgHandoff.isAllowedCallerUid(callingUid)) {
            return reject("NotShell(uid=$callingUid)")
        }
        if (extras == null) return reject("MissingExtras")

        val reportedUid = extras.getInt(SolBgHandoff.KEY_UID, -1)
        val reportedPid = extras.getInt(SolBgHandoff.KEY_PID, -1)
        if (reportedUid != callingUid || reportedPid != callingPid) {
            return reject("IdentityMismatch")
        }
        val helperApk = extras.getString(SolBgHandoff.KEY_APK)
        val myApk = app.applicationInfo.sourceDir
        if (!helperApk.isNullOrBlank() && !myApk.isNullOrBlank() && helperApk != myApk) {
            return reject("StaleApk")
        }
        val binder = extras.getBinder(SolBgHandoff.KEY_BINDER) ?: return reject("NoBinder")
        val nonce = extras.getString(SolBgHandoff.KEY_NONCE)
        if (!matchesNonce(nonce)) {
            return reject("BadNonce")
        }

        val remote = ISolBgShell.Stub.asInterface(binder) ?: return reject("InvalidInterface")
        val ids = runCatching { remote.identity() }.getOrNull()
        if (ids == null || ids.size < 2 || ids[0] != callingUid || ids[1] != callingPid) {
            return reject("RemoteIdentityMismatch")
        }

        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && ids.getOrNull(2) != ai.sol.next.BuildConfig.VERSION_CODE) {
            return reject("StaleHelper")
        }
        // Do not publish a transient or already-dead Binder as an online helper.
        if (!runCatching { remote.ping() }.getOrDefault(false)) return reject("HelperNotReady")
        val nextResumeNonce = consumeAndRotateNonce(nonce) ?: return reject("NonceConsumed")
        try {
            binder.linkToDeath({ clearShellIfSame(remote) }, 0)
        } catch (_: Throwable) {
            return reject("BinderDead")
        }

        _shell.value = remote
        _connected.value = true
        // Recovery and full automatic permission setup must run immediately on connect,
        // even during first-run onboarding before the lazy virtual-screen pool is initialized.
        CoroutineScope(Dispatchers.IO).launch {
            if (_shell.value === remote) VirtualScreenAudio.reconnect(app, remote)
            if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && _shell.value === remote) {
                runCatching {
                    ai.sol.next.os.SolRomAdapter.applyCodexMobileAutoAllShellSetup(app) { cmd ->
                        runShellCommand(cmd)
                    }
                }
                runCatching {
                    (app as? ai.sol.next.SolNextApp)?.permissionGuardian?.checkAndHealOnce(force = true)
                }
                // Second verification pass after 2.5s so Settings/AppOps/Accessibility settle reliably on MIUI/ColorOS/OneUI.
                kotlinx.coroutines.delay(2_500L)
                if (_shell.value === remote) {
                    runCatching {
                        ai.sol.next.os.SolRomAdapter.applyCodexMobileAutoAllShellSetup(app, force = true) { cmd ->
                            runShellCommand(cmd)
                        }
                    }
                    runCatching {
                        (app as? ai.sol.next.SolNextApp)?.permissionGuardian?.checkAndHealOnce(force = true)
                    }
                }
            }
        }
        _status.value = HelperStatus(
            connected = true,
            helperUid = callingUid,
            helperPid = callingPid,
            connectedAtMs = System.currentTimeMillis(),
            lastRejection = null,
        )
        Log.i(TAG, "Background shell helper attached (uid=$callingUid, pid=$callingPid)")
        return Bundle().apply {
            putBoolean(SolBgHandoff.KEY_ACCEPTED, true)
            putString(SolBgHandoff.KEY_NEXT_NONCE, nextResumeNonce)
            putBinder(SolBgHandoff.KEY_APP_TOKEN, appToken)
        }
    }

    private fun matchesNonce(candidate: String?): Boolean = synchronized(nonceLock) {
        if (candidate.isNullOrBlank()) return@synchronized false
        val resume = prefs.getString(KEY_RESUME_NONCE, null)
        val launch = prefs.getString(KEY_LAUNCH_NONCE, null)
        val launchAt = prefs.getLong(KEY_LAUNCH_ISSUED_AT, 0L)
        val launchValid = launch?.takeIf { (SystemClock.elapsedRealtime() - launchAt) in 0L..LAUNCH_NONCE_TTL_MS }
        val usb = prefs.getString(KEY_USB_NONCE, null)
        val usbAt = prefs.getLong(KEY_USB_ISSUED_AT, 0L)
        val usbValid = usb?.takeIf { (System.currentTimeMillis() - usbAt) in 0L..USB_NONCE_TTL_MS }
        SolBgHandoff.constantTimeEquals(candidate, resume) ||
            SolBgHandoff.constantTimeEquals(candidate, launchValid) ||
            SolBgHandoff.constantTimeEquals(candidate, usbValid)
    }

    private fun consumeAndRotateNonce(candidate: String?): String? = synchronized(nonceLock) {
        if (!matchesNonce(candidate)) return@synchronized null
        val fresh = SolBgHandoff.randomNonce()
        prefs.edit()
            .clear()
            .putString(KEY_RESUME_NONCE, fresh)
            .commit()
        fresh
    }

    @Synchronized
    private fun clearShellIfSame(target: ISolBgShell) {
        if (_shell.value === target) {
            _shell.value = null
            _connected.value = false
            _status.value = _status.value.copy(connected = false)
            Log.i(TAG, "Background shell helper disconnected")
        }
    }

    private fun reject(reason: String): Bundle {
        Log.w(TAG, "Rejected helper handoff: $reason")
        _status.value = _status.value.copy(lastRejection = reason)
        return Bundle().apply {
            putBoolean(SolBgHandoff.KEY_ACCEPTED, false)
            putString(SolBgHandoff.KEY_REASON, reason)
        }
    }

    companion object {
        private const val TAG = "SolBgHelperHub"
        private const val PREFS_NAME = "sol_next_bg_helper"
        private const val KEY_RESUME_NONCE = "resume_nonce"
        private const val KEY_LAUNCH_NONCE = "launch_nonce"
        private const val KEY_LAUNCH_ISSUED_AT = "launch_issued_at"
        private const val KEY_USB_NONCE = "usb_nonce"
        private const val KEY_USB_ISSUED_AT = "usb_issued_at"
        private const val LAUNCH_NONCE_TTL_MS = 30_000L
        private const val USB_NONCE_TTL_MS = 24L * 60L * 60L * 1000L

        @Volatile
        private var instance: SolBgHelperHub? = null

        fun get(context: Context): SolBgHelperHub {
            return instance ?: synchronized(this) {
                instance ?: SolBgHelperHub(context.applicationContext).also { instance = it }
            }
        }
    }
}
