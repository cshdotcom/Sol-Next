/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.lang.reflect.Proxy
import kotlin.system.exitProcess

/**
 * Pure clean-slate `app_process` entry point for Sol Next's Android 16 Background Virtual Display Helper.
 *
 * Usage:
 * `CLASSPATH=<apk> app_process /system/bin --nice-name=ai.sol.next:helper ai.sol.next.bg.SolBgHelperMain <pkg> <uid> <certSha256>`
 * Reads the one-time handoff nonce from stdin, validates the target APK signing certificate pin,
 * delivers [SolBgShellService] via `IActivityManager.getContentProviderExternal("<pkg>.helper", ...)` `call("attach", ...)`,
 * cleans up previous helper instances, and remains alive watching app lifecycle to reconnect seamlessly.
 */
object SolBgHelperMain {
    private const val TAG = "SolBgHelperMain"
    private const val PER_USER_RANGE = 100_000
    private val RETRY_DELAYS_MS = longArrayOf(0L, 1_000L, 3_000L, 8_000L)

    /** Cutpoint passed to addOnUidImportanceListener so background->foreground transitions always trigger. */
    internal fun uidImportanceCutpoint(mobileMode: Boolean): Int =
        if (mobileMode) {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } else {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        }

    /** Pure policy check: in mobile mode only re-attach when the user opens the app (never on cached/dead states). */
    internal fun shouldRedeliverForUidImportance(importance: Int, mobileMode: Boolean): Boolean =
        if (mobileMode) {
            importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } else {
            importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
        }

    /** Pure policy check: reconcile foreground status if UID importance fired before Binder death. */
    internal fun shouldReconnectImmediatelyAfterDeath(
        mobileMode: Boolean,
        latestImportance: Int,
        alreadyRetrying: Boolean,
    ): Boolean = mobileMode && !alreadyRetrying && shouldRedeliverForUidImportance(latestImportance, mobileMode = true)

    /** Pure policy check: keep the detached helper alive across app restarts off Wi-Fi when UID watching is active. */
    internal fun shouldStayAliveOnAppDeath(
        mobileMode: Boolean,
        packageStillInstalled: Boolean,
        uidWatcherRegistered: Boolean,
    ): Boolean {
        if (!packageStillInstalled) return false
        return if (mobileMode) uidWatcherRegistered else true
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 3) {
            Log.e(TAG, "Usage: SolBgHelperMain <package> <uid> <certSha256> (nonce on stdin)")
            exitProcess(2)
        }
        val packageName = args[0].trim()
        val appUid = args[1].toIntOrNull() ?: exitProcess(2)
        val certPin = args[2].trim()
        val launchNonce = runCatching { System.`in`.bufferedReader().readLine()?.trim() }.getOrNull()
        runCatching { System.`in`.close() }
        if (launchNonce.isNullOrEmpty()) {
            Log.e(TAG, "Missing one-time handoff nonce on stdin")
            exitProcess(2)
        }

        Looper.prepareMainLooper()
        val service = SolBgShellService(allowedUid = appUid)
        val host = HelperHost(service, packageName, appUid, certPin)
        host.start(launchNonce)
        Looper.loop()
    }

    private class HelperHost(
        private val service: SolBgShellService,
        private val packageName: String,
        private val appUid: Int,
        private val certPin: String,
    ) {
        private val context: Context = SolShellContext.create()
        private val authority: String = SolBgHandoff.authority(packageName)
        private val userId: Int = appUid / PER_USER_RANGE
        private val worker = Handler(HandlerThread("sol-bg-handoff").apply { start() }.looper)

        private var nextNonce: String? = null
        private var appToken: IBinder? = null
        private var retrying = false
        private var dormantCheckScheduled = false
        private var uidWatcherRegistered = false
        @Volatile
        private var latestUidImportance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE

        private val dormantReattachTick = Runnable {
            dormantCheckScheduled = false
            if (appToken != null) return@Runnable
            if (!isPackageStillInstalled()) {
                Log.i(TAG, "$packageName uninstalled; exiting helper")
                exitProcess(0)
            }
            when (deliver(nextNonce)) {
                DeliveryOutcome.ACCEPTED -> {
                    retrying = false
                }
                DeliveryOutcome.REJECTED -> exitProcess(0)
                DeliveryOutcome.FAILED -> scheduleDormantReattach()
            }
        }

        private fun scheduleDormantReattach() {
            if (appToken != null || dormantCheckScheduled) return
            dormantCheckScheduled = true
            worker.postDelayed(dormantReattachTick, 6_000L)
        }

        private enum class DeliveryOutcome { ACCEPTED, REJECTED, FAILED }

        fun start(initialNonce: String) {
            worker.post {
                when (deliver(initialNonce)) {
                    DeliveryOutcome.ACCEPTED -> {
                        killOlderHelpers()
                        uidWatcherRegistered = watchAppUid()
                    }
                    DeliveryOutcome.REJECTED -> exitProcess(0)
                    DeliveryOutcome.FAILED -> exitProcess(1)
                }
            }
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun deliver(nonce: String?): DeliveryOutcome {
            if (nonce.isNullOrBlank()) return DeliveryOutcome.REJECTED
            if (!verifyPinnedCertificate()) {
                Log.e(TAG, "Certificate pin verification failed for $packageName; refusing handoff")
                runCatching { service.destroyAll() }
                exitProcess(0)
            }
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                ?: return DeliveryOutcome.FAILED
            val externalToken = Binder()
            val holder = try {
                am.javaClass.getMethod(
                    "getContentProviderExternal",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    IBinder::class.java,
                    String::class.java,
                ).invoke(am, authority, userId, externalToken, TAG)
            } catch (t: Throwable) {
                Log.w(TAG, "getContentProviderExternal($authority) failed", t)
                return DeliveryOutcome.FAILED
            } ?: return DeliveryOutcome.FAILED

            try {
                val info = holder.javaClass.getField("info").get(holder) as? ProviderInfo
                if (info == null || info.packageName != packageName || info.applicationInfo?.uid != appUid) {
                    Log.e(TAG, "Provider $authority does not belong to $packageName/$appUid")
                    return DeliveryOutcome.REJECTED
                }
                val provider = holder.javaClass.getField("provider").get(holder) ?: return DeliveryOutcome.FAILED
                val extras = Bundle().apply {
                    putString(SolBgHandoff.KEY_NONCE, nonce)
                    putBinder(SolBgHandoff.KEY_BINDER, service)
                    putInt(SolBgHandoff.KEY_UID, Process.myUid())
                    putInt(SolBgHandoff.KEY_PID, Process.myPid())
                    putString(SolBgHandoff.KEY_APK, System.getProperty("java.class.path"))
                }
                val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Api31ProviderCaller.callWithAttribution(provider, authority, extras)
                } else {
                    null
                } ?: callLegacyProvider(provider, authority, extras)

                if (result?.getBoolean(SolBgHandoff.KEY_ACCEPTED) != true) {
                    Log.w(TAG, "Handoff rejected: ${result?.getString(SolBgHandoff.KEY_REASON)}")
                    return DeliveryOutcome.REJECTED
                }
                val token = result.getBinder(SolBgHandoff.KEY_APP_TOKEN) ?: return DeliveryOutcome.REJECTED
                nextNonce = result.getString(SolBgHandoff.KEY_NEXT_NONCE)
                appToken = token
                try {
                    token.linkToDeath({ worker.post { onAppProcessDied(token) } }, 0)
                } catch (_: Throwable) {
                    worker.post { onAppProcessDied(token) }
                }
                Log.i(TAG, "Successfully handed off SolBgShellService to $packageName (uid=$appUid)")
                return DeliveryOutcome.ACCEPTED
            } catch (t: Throwable) {
                Log.w(TAG, "Handoff call failed", t)
                return DeliveryOutcome.FAILED
            } finally {
                runCatching {
                    am.javaClass.getMethod(
                        "removeContentProviderExternalAsUser",
                        String::class.java,
                        IBinder::class.java,
                        Int::class.javaPrimitiveType,
                    ).invoke(am, authority, externalToken, userId)
                }
            }
        }

        private fun onAppProcessDied(deadToken: IBinder) {
            if (appToken !== deadToken) return
            appToken = null
            runCatching { service.destroyAll() }
            val installed = isPackageStillInstalled()
            val mobileMode = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
            if (!shouldStayAliveOnAppDeath(mobileMode, installed, uidWatcherRegistered)) {
                Log.i(TAG, "$packageName ended (installed=$installed, watcher=$uidWatcherRegistered); exiting helper")
                exitProcess(0)
            }
            if (mobileMode) {
                // Stay quietly dormant without polling ContentProvider so a crashed/force-stopped app
                // is never resurrected, while reopening the app off Wi-Fi re-attaches via Binder immediately.
                // Also reconcile fast-restart races where foreground onUidImportance arrived before Binder death.
                if (shouldReconnectImmediatelyAfterDeath(mobileMode = true, latestUidImportance, retrying)) {
                    Log.i(TAG, "$packageName already foreground on death callback; scheduling immediate Binder reconnect")
                    worker.postDelayed({ if (appToken == null && !retrying) redeliver(0) }, 150L)
                } else {
                    Log.i(TAG, "$packageName process ended; waiting via UID watcher for zero-WiFi Binder reconnect")
                }
                return
            }
            Log.i(TAG, "$packageName process ended; staying alive for zero-WiFi Binder reconnect")
            scheduleDormantReattach()
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun watchAppUid(): Boolean = runCatching {
            val manager = ActivityManager::class.java
                .getDeclaredConstructor(Context::class.java, Handler::class.java)
                .apply { isAccessible = true }
                .newInstance(context, worker)
            val listenerClass = Class.forName("android.app.ActivityManager\$OnUidImportanceListener")
            val listener = Proxy.newProxyInstance(
                SolBgHelperMain::class.java.classLoader,
                arrayOf(listenerClass),
            ) { proxy, method, argv ->
                when (method.name) {
                    "onUidImportance" -> {
                        val uid = argv[0] as Int
                        val importance = argv[1] as Int
                        if (uid == appUid) {
                            latestUidImportance = importance
                            if (importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE) {
                                worker.post {
                                    if (appToken == null && !isPackageStillInstalled()) {
                                        Log.i(TAG, "$packageName uninstalled; exiting helper")
                                        exitProcess(0)
                                    }
                                }
                            } else if (shouldRedeliverForUidImportance(importance, ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)) {
                                worker.post {
                                    if (appToken == null && !retrying) redeliver(0)
                                }
                            }
                        }
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === argv?.getOrNull(0)
                    "toString" -> "SolBgUidWatcher"
                    else -> null
                }
            }
            ActivityManager::class.java
                .getMethod("addOnUidImportanceListener", listenerClass, Int::class.javaPrimitiveType)
                .invoke(manager, listener, uidImportanceCutpoint(ai.sol.next.BuildConfig.SOL_CODEX_MOBILE))
            true
        }.onFailure {
            val detail = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                "UID watcher unavailable; helper will exit if app terminates"
            } else {
                "UID watcher unavailable; helper will remain alive until restarted"
            }
            Log.w(TAG, detail, it)
        }.getOrDefault(false)

        private fun redeliver(attempt: Int) {
            if (appToken != null) return
            if (attempt > 0 && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE &&
                !shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)
            ) {
                retrying = false
                return
            }
            when (deliver(nextNonce)) {
                DeliveryOutcome.ACCEPTED -> retrying = false
                DeliveryOutcome.REJECTED -> exitProcess(0)
                DeliveryOutcome.FAILED -> {
                    retrying = attempt + 1 < RETRY_DELAYS_MS.size
                    if (retrying) {
                        worker.postDelayed({ redeliver(attempt + 1) }, RETRY_DELAYS_MS[attempt + 1])
                    } else if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                        // If the app is still foreground after transient startup failures, retry once more after 15s.
                        if (shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)) {
                            worker.postDelayed({
                                if (appToken == null && !retrying &&
                                    shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)
                                ) {
                                    redeliver(0)
                                }
                            }, 15_000L)
                        }
                    } else {
                        scheduleDormantReattach()
                    }
                }
            }
        }

        @SuppressLint("DiscouragedPrivateApi")
        private fun verifyPinnedCertificate(): Boolean = runCatching {
            val pm = context.packageManager
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val info = if (userId == 0) {
                pm.getPackageInfo(packageName, flags)
            } else {
                pm.javaClass.getMethod(
                    "getPackageInfoAsUser",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(pm, packageName, flags, userId) as PackageInfo
            }
            val signers = info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            info.applicationInfo?.uid == appUid && SolBgHandoff.certPin(signers) == certPin
        }.getOrDefault(false)

        @SuppressLint("DiscouragedPrivateApi")
        private fun isPackageStillInstalled(): Boolean = runCatching {
            context.packageManager.javaClass.getMethod(
                "getPackageUidAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(context.packageManager, packageName, 0, userId)
            true
        }.getOrElse { t ->
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            cause !is PackageManager.NameNotFoundException
        }

        private fun killOlderHelpers() {
            val myPid = Process.myPid()
            val expected = SolBgHandoff.processName(packageName)
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val raw = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@forEach
                val argv0 = String(raw.takeWhile { it != 0.toByte() }.toByteArray(), Charsets.UTF_8)
                if (argv0 == expected) {
                    Log.i(TAG, "Stopping older Sol helper pid=$pid")
                    Process.killProcess(pid)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31ProviderCaller {
        fun callWithAttribution(provider: Any, authority: String, extras: Bundle): Bundle? {
            val callMethod = provider.javaClass.methods.firstOrNull { m ->
                m.name == "call" && m.parameterTypes.size == 5 &&
                    m.parameterTypes[0] == AttributionSource::class.java
            } ?: return null
            val caller = AttributionSource.Builder(Process.myUid())
                .setPackageName(SolShellContext.SHELL_PACKAGE)
                .build()
            return callMethod.invoke(provider, caller, authority, SolBgHandoff.METHOD_ATTACH, null, extras) as Bundle?
        }
    }

    private fun callLegacyProvider(provider: Any, authority: String, extras: Bundle): Bundle? {
        // API 29-30 IContentProvider.call signatures:
        //  - API 30 (5 params): call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras) [6 params]
        //  - API 29 (5 params): call(String callingPkg, String authority, String method, String arg, Bundle extras)
        val sixParam = provider.javaClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 6 && it.parameterTypes[0] == String::class.java
        }
        if (sixParam != null) {
            return sixParam.invoke(
                provider,
                SolShellContext.SHELL_PACKAGE,
                null,
                authority,
                SolBgHandoff.METHOD_ATTACH,
                null,
                extras,
            ) as Bundle?
        }
        val fiveParam = provider.javaClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == String::class.java
        } ?: provider.javaClass.methods.first {
            it.name == "call" && it.parameterTypes.size == 5
        }
        return fiveParam.invoke(
            provider,
            SolShellContext.SHELL_PACKAGE,
            authority,
            SolBgHandoff.METHOD_ATTACH,
            null,
            extras,
        ) as Bundle?
    }
}
