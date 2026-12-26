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
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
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

    /** Pure policy check: keep the detached helper alive across app restarts off Wi-Fi when UID watching or wakeup IPC is active. */
    @JvmOverloads
    internal fun shouldStayAliveOnAppDeath(
        mobileMode: Boolean,
        packageStillInstalled: Boolean,
        uidWatcherRegistered: Boolean,
        wakeupSocketActive: Boolean = false,
    ): Boolean {
        if (!packageStillInstalled) return false
        return if (mobileMode) (uidWatcherRegistered || wakeupSocketActive) else true
    }

    /** Conservative fallback mapping from AOSP `PROCESS_STATE_*` to `RunningAppProcessInfo.IMPORTANCE_*`. */
    internal fun fallbackImportanceFromProcState(procState: Int): Int = when {
        procState < 0 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
        procState <= 2 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        procState <= 5 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
        procState <= 6 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        procState <= 10 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
        procState <= 19 -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        else -> ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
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
        private var redeliverGen = 0L
        private var lastDeliverAttemptAtMs = 0L
        private var dormantCheckScheduled = false
        private var uidWatcherRegistered = false
        private var uidWatcherStrongRef: Any? = null
        @Volatile
        private var wakeupServer: LocalServerSocket? = null
        @Volatile
        private var wakeupSocketActive = false
        @Volatile
        private var latestUidImportance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE

        private val dormantReattachTick = Runnable {
            dormantCheckScheduled = false
            if (appToken != null) return@Runnable
            if (!isPackageStillInstalled()) {
                Log.i(TAG, "$packageName uninstalled; exiting helper")
                exitHelper(0)
            }
            when (deliver(nextNonce)) {
                DeliveryOutcome.ACCEPTED -> {
                    retrying = false
                }
                DeliveryOutcome.REJECTED -> exitHelper(0)
                DeliveryOutcome.FAILED -> scheduleDormantReattach()
            }
        }

        private fun scheduleDormantReattach() {
            if (appToken != null || dormantCheckScheduled) return
            dormantCheckScheduled = true
            worker.postDelayed(dormantReattachTick, 6_000L)
        }

        private fun exitHelper(code: Int): Nothing {
            wakeupSocketActive = false
            val server = wakeupServer
            wakeupServer = null
            runCatching { server?.close() }
            exitProcess(code)
        }

        private enum class DeliveryOutcome { ACCEPTED, REJECTED, FAILED }

        fun start(initialNonce: String) {
            worker.post {
                when (deliver(initialNonce)) {
                    DeliveryOutcome.ACCEPTED -> {
                        killOlderHelpers()
                        wakeupSocketActive = startWakeupServer()
                        uidWatcherRegistered = watchAppUid()
                    }
                    DeliveryOutcome.REJECTED -> exitHelper(0)
                    DeliveryOutcome.FAILED -> exitHelper(1)
                }
            }
        }

        private fun startWakeupServer(): Boolean {
            val socketName = SolBgHandoff.wakeupSocketName(packageName)
            var server: LocalServerSocket? = null
            // Give the kernel a brief window to reap any older helper killed just above.
            for (delayMs in longArrayOf(0L, 60L, 150L, 300L, 600L)) {
                if (delayMs > 0L) runCatching { Thread.sleep(delayMs) }
                val opened = runCatching { LocalServerSocket(socketName) }.getOrNull()
                if (opened != null) {
                    server = opened
                    break
                }
            }
            if (server == null) {
                Log.w(TAG, "Wakeup LocalServerSocket(@$socketName) unavailable")
                return false
            }
            wakeupServer = server
            wakeupSocketActive = true
            Thread({
                try {
                    while (!Thread.currentThread().isInterrupted) {
                        val client = try {
                            server.accept()
                        } catch (t: Throwable) {
                            if (wakeupServer === server) {
                                Log.w(TAG, "Wakeup socket accept stopped: ${t.message}")
                            }
                            break
                        } ?: continue
                        handleWakeupClient(client)
                    }
                } finally {
                    if (wakeupServer === server) {
                        wakeupSocketActive = false
                        wakeupServer = null
                    }
                    runCatching { server.close() }
                }
            }, "sol-bg-wakeup").apply {
                isDaemon = true
            }.start()
            Log.i(TAG, "Wakeup LocalServerSocket listening on @$socketName for uid=$appUid")
            return true
        }

        private fun handleWakeupClient(client: LocalSocket) {
            try {
                client.soTimeout = 500
                // Kernel SO_PEERCRED check: silently drop any connection not from the pinned app UID.
                val peerUid = runCatching { client.peerCredentials?.uid }.getOrNull()
                if (peerUid != appUid) return
                runCatching { client.inputStream.read() }
                runCatching {
                    client.outputStream.write(1)
                    client.outputStream.flush()
                }
                worker.post {
                    val existing = appToken
                    if (existing != null && !existing.isBinderAlive) {
                        onAppProcessDied(existing)
                    }
                    if (appToken == null) {
                        if (!isPackageStillInstalled()) {
                            Log.i(TAG, "$packageName uninstalled; exiting helper")
                            exitHelper(0)
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (!retrying || now - lastDeliverAttemptAtMs >= 400L) {
                            Log.i(TAG, "Wakeup ping from uid=$appUid; triggering immediate zero-WiFi Binder reconnect")
                            redeliver(0, ++redeliverGen, fromWakeup = true)
                        }
                    }
                }
            } finally {
                runCatching { client.close() }
            }
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun deliver(nonce: String?): DeliveryOutcome {
            if (nonce.isNullOrBlank()) return DeliveryOutcome.REJECTED
            if (!verifyPinnedCertificate()) {
                Log.e(TAG, "Certificate pin verification failed for $packageName; refusing handoff")
                runCatching { service.destroyAll() }
                exitHelper(0)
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
            if (!shouldStayAliveOnAppDeath(mobileMode, installed, uidWatcherRegistered, wakeupSocketActive)) {
                Log.i(TAG, "$packageName ended (installed=$installed, watcher=$uidWatcherRegistered, wakeup=$wakeupSocketActive); exiting helper")
                exitHelper(0)
            }
            if (mobileMode) {
                // Stay quietly dormant without polling ContentProvider so a crashed/force-stopped app
                // is never resurrected, while reopening the app off Wi-Fi re-attaches via Binder immediately.
                // Also reconcile fast-restart races where foreground onUidImportance arrived before Binder death.
                if (shouldReconnectImmediatelyAfterDeath(mobileMode = true, latestUidImportance, retrying)) {
                    Log.i(TAG, "$packageName already foreground on death callback; scheduling immediate Binder reconnect")
                    worker.postDelayed({ if (appToken == null && !retrying) redeliver(0, ++redeliverGen, fromWakeup = false) }, 150L)
                } else {
                    Log.i(TAG, "$packageName process ended; waiting via watcher=$uidWatcherRegistered wakeup=$wakeupSocketActive for zero-WiFi Binder reconnect")
                }
                return
            }
            Log.i(TAG, "$packageName process ended; staying alive for zero-WiFi Binder reconnect")
            scheduleDormantReattach()
        }

        private fun onObservedUidImportance(importance: Int) {
            latestUidImportance = importance
            if (importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE) {
                worker.post {
                    if (appToken == null && !isPackageStillInstalled()) {
                        Log.i(TAG, "$packageName uninstalled; exiting helper")
                        exitHelper(0)
                    }
                }
            } else if (shouldRedeliverForUidImportance(importance, ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)) {
                worker.post {
                    if (appToken == null && !retrying) {
                        redeliver(0, ++redeliverGen, fromWakeup = false)
                    }
                }
            }
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun watchAppUid(): Boolean {
            if (watchAppUidViaActivityManager(useSystemService = false)) return true
            if (watchAppUidViaActivityManager(useSystemService = true)) return true
            if (watchAppUidViaIActivityManager()) return true
            val detail = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                if (wakeupSocketActive) {
                    "UID watcher unavailable; relying on kernel-authenticated wakeup socket for zero-WiFi reconnect"
                } else {
                    "UID watcher unavailable; helper will exit if app terminates"
                }
            } else {
                "UID watcher unavailable; helper will remain alive until restarted"
            }
            Log.w(TAG, detail)
            return false
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun watchAppUidViaActivityManager(useSystemService: Boolean): Boolean = runCatching {
            val manager = if (useSystemService) {
                context.getSystemService(ActivityManager::class.java)
                    ?: error("ActivityManager system service unavailable")
            } else {
                ActivityManager::class.java
                    .getDeclaredConstructor(Context::class.java, Handler::class.java)
                    .apply { isAccessible = true }
                    .newInstance(context, worker)
            }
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
                            onObservedUidImportance(importance)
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
            uidWatcherStrongRef = Pair(manager, listener)
            true
        }.onFailure {
            Log.d(TAG, "ActivityManager UID watcher (systemService=$useSystemService) failed: ${it.message}")
        }.getOrDefault(false)

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun watchAppUidViaIActivityManager(): Boolean = runCatching {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                ?: return@runCatching false
            val iUidObserverClass = Class.forName("android.app.IUidObserver")
            val stubClass = Class.forName("android.app.IUidObserver\$Stub")
            val descriptor = runCatching {
                stubClass.getDeclaredField("DESCRIPTOR").apply { isAccessible = true }.get(null) as? String
            }.getOrNull() ?: "android.app.IUidObserver"
            fun readTxCode(name: String): Int = runCatching {
                stubClass.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
            }.getOrDefault(-1)
            val txStateChanged = readTxCode("TRANSACTION_onUidStateChanged")
            val txGone = readTxCode("TRANSACTION_onUidGone")
            val txActive = readTxCode("TRANSACTION_onUidActive")
            val mobileMode = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
            if (txStateChanged < 0 && (mobileMode || txActive < 0)) return@runCatching false

            fun readAmConst(name: String, fallback: Int): Int = runCatching {
                ActivityManager::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
            }.getOrDefault(fallback)
            val flagProcState = readAmConst("UID_OBSERVER_PROCSTATE", 1)
            val flagGone = readAmConst("UID_OBSERVER_GONE", 2)
            val flagActive = readAmConst("UID_OBSERVER_ACTIVE", 8)
            val cutpoint = readAmConst("PROCESS_STATE_UNKNOWN", -1)
            val which = if (mobileMode) {
                flagProcState or flagGone
            } else {
                flagProcState or flagGone or flagActive
            }
            val amToImportance = runCatching {
                ActivityManager::class.java
                    .getDeclaredMethod("processStateAmToImportance", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            }.getOrNull()
            fun procStateToImportance(procState: Int): Int {
                val mapped = amToImportance?.let { m ->
                    runCatching { m.invoke(null, procState) as? Int }.getOrNull()
                }
                return mapped ?: fallbackImportanceFromProcState(procState)
            }

            val observerBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    when (code) {
                        txStateChanged -> {
                            data.enforceInterface(descriptor)
                            val uid = data.readInt()
                            val procState = data.readInt()
                            if (uid == appUid) {
                                onObservedUidImportance(procStateToImportance(procState))
                            }
                            return true
                        }
                        txGone -> {
                            data.enforceInterface(descriptor)
                            val uid = data.readInt()
                            if (uid == appUid) {
                                onObservedUidImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE)
                            }
                            return true
                        }
                        txActive -> {
                            data.enforceInterface(descriptor)
                            val uid = data.readInt()
                            if (uid == appUid && !mobileMode) {
                                onObservedUidImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
                            }
                            return true
                        }
                        IBinder.INTERFACE_TRANSACTION -> {
                            reply?.writeString(descriptor)
                            return true
                        }
                        else -> return super.onTransact(code, data, reply, flags)
                    }
                }
            }
            val observerProxy = Proxy.newProxyInstance(
                SolBgHelperMain::class.java.classLoader,
                arrayOf(iUidObserverClass),
            ) { proxy, method, argv ->
                when (method.name) {
                    "asBinder" -> observerBinder
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === argv?.getOrNull(0)
                    "toString" -> "SolBgIUidObserver"
                    else -> null
                }
            }
            (observerProxy as? IInterface)?.let { observerBinder.attachInterface(it, descriptor) }

            val token: Any? = runCatching {
                val forUids = am.javaClass.getMethod(
                    "registerUidObserverForUids",
                    iUidObserverClass,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    IntArray::class.java,
                )
                forUids.invoke(am, observerProxy, which, cutpoint, SolShellContext.SHELL_PACKAGE, intArrayOf(appUid))
            }.getOrElse {
                val reg = am.javaClass.getMethod(
                    "registerUidObserver",
                    iUidObserverClass,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
                reg.invoke(am, observerProxy, which, cutpoint, SolShellContext.SHELL_PACKAGE)
            }
            uidWatcherStrongRef = Triple(observerBinder, observerProxy, token)
            Log.i(TAG, "Registered IActivityManager.registerUidObserver fallback for uid=$appUid")
            true
        }.onFailure {
            Log.d(TAG, "IActivityManager.registerUidObserver fallback failed: ${it.message}")
        }.getOrDefault(false)

        private fun redeliver(attempt: Int, gen: Long, fromWakeup: Boolean) {
            if (gen != redeliverGen || appToken != null) return
            if (attempt > 0 && !fromWakeup && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE &&
                !shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)
            ) {
                retrying = false
                return
            }
            lastDeliverAttemptAtMs = SystemClock.elapsedRealtime()
            when (deliver(nextNonce)) {
                DeliveryOutcome.ACCEPTED -> retrying = false
                DeliveryOutcome.REJECTED -> exitHelper(0)
                DeliveryOutcome.FAILED -> {
                    retrying = attempt + 1 < RETRY_DELAYS_MS.size
                    if (retrying) {
                        worker.postDelayed({ redeliver(attempt + 1, gen, fromWakeup) }, RETRY_DELAYS_MS[attempt + 1])
                    } else if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                        // If the app is still foreground after transient startup failures, retry once more after 15s.
                        if (shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)) {
                            worker.postDelayed({
                                if (gen == redeliverGen && appToken == null && !retrying &&
                                    shouldRedeliverForUidImportance(latestUidImportance, mobileMode = true)
                                ) {
                                    redeliver(0, ++redeliverGen, fromWakeup = false)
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
