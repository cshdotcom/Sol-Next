/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.R
import ai.sol.next.bg.WirelessPairingGuide.Message
import ai.sol.next.bg.WirelessPairingGuide.ReplyAccess
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.i18n.SolI18n
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolAndroid17Compat
import ai.sol.next.core.adb.AdbConnectPort
import ai.sol.next.core.adb.AdbConnection
import ai.sol.next.core.adb.AdbConnectionException
import ai.sol.next.core.adb.AdbIdentity
import ai.sol.next.core.adb.AdbIdentitySource
import ai.sol.next.core.adb.AdbKeyStore
import ai.sol.next.core.adb.AdbPairing
import ai.sol.next.core.adb.AdbPairingException
import ai.sol.next.core.adb.AdbServiceFinder
import ai.sol.next.core.adb.AdbServiceTypes
import ai.sol.next.core.adb.AdbTls
import ai.sol.next.core.adb.KeyingMaterialExporter
import ai.sol.next.core.adb.PortCache
import ai.sol.next.core.adb.WrappedKeyFile
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ssl.SSLSockets
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.SSLException

/** Pair this device on request. The user owns all system and developer settings. */
class SolWirelessAdb(
    context: Context,
    private val hub: SolBgHelperHub,
    private val script: SolUsbStartScript,
) {
    data class WirelessUiState(
        val busy: Boolean = false,
        val paired: Boolean = false,
        val autoWatching: Boolean = false,
        val discoveredPairingPort: Int? = null,
        val discoveredConnectPort: Int? = null,
        val devOptionsEnabled: Boolean = true,
        val usbDebuggingEnabled: Boolean = true,
        val wifiConnected: Boolean = true,
        val wirelessSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        val statusMessage: String = "在系统无线调试中配对本机，连接独立虚拟屏。",
        val isError: Boolean = false,
        internal val helperOnline: Boolean = false,
    ) {
        internal fun withHelperStatus(online: Boolean, sdk: Int, text: (Message) -> String): WirelessUiState {
            // The first false from StateFlow is not a disconnect. Keep any active setup guidance.
            if (!online && (!helperOnline || busy || autoWatching)) return copy(helperOnline = false)
            val message = when {
                online && paired -> Message.DONE
                online -> Message.HELPER_ONLINE
                paired -> Message.PAIRED_OFFLINE
                !WirelessPairingGuide.canPair(sdk) -> Message.NEEDS_ANDROID_12
                else -> Message.HELPER_OFFLINE
            }
            return copy(helperOnline = online, busy = false, statusMessage = text(message), isError = false)
        }
    }

    data class PairingScreenReading(
        val code: String?,
        val port: Int?,
        val host: String? = null,
        val candidatePorts: List<Int> = emptyList(),
    ) {
        override fun toString() = "PairingScreenReading(redacted)"
    }

    private data class ResolvedEndpoint(val port: Int, val host: String?)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val keyFile = File(app.noBackupFilesDir, "adb/sol_next_adbkey.bin")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-next-nsd").apply { isDaemon = true }
    }

    private val watchGeneration = AtomicLong(SystemClock.elapsedRealtimeNanos())
    @Volatile private var replyDeadlineMs = 0L
    private val pairingInFlight = AtomicBoolean(false)
    private val wifiMonitorStarted = AtomicBoolean(false)
    private val connectMutex = Mutex()
    private val activeWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val triedAutoCodes = Collections.synchronizedSet(LinkedHashSet<String>())
    @Volatile
    private var autoWatchJob: Job? = null
    private val observerStarted = AtomicBoolean(false)
    private val monitorRetryPending = AtomicBoolean(false)
    private val connectionSerial = AtomicLong()
    @Volatile private var pairingResultUntilMs = 0L
    private val returnedFromSettings = AtomicBoolean(false)
    private val recovery = WirelessRecovery(
        scope = scope,
        nowMs = SystemClock::elapsedRealtime,
        eligible = ::canRecover,
        connect = { current -> connectOnce(null, silent = true, current = current) },
        exhausted = ::onRecoveryExhausted,
    )
    @Volatile
    private var cachedLivePairingPort: Int? = null
    @Volatile
    private var cachedLivePairingHost: String? = null
    @Volatile
    private var pendingAutoCode: String? = null
    @Volatile
    private var pendingAutoHost: String? = null
    @Volatile
    private var pendingAutoCodeAtMs: Long = 0L

    private fun initialState(): WirelessUiState {
        val saved = prefs.getBoolean(KEY_PAIRED, false)
        val paired = saved && keyFile.isFile
        if (saved && !paired) prefs.edit().remove(KEY_PAIRED).remove(KEY_LAST_PORT).apply()
        val needsUpgrade = !paired && !WirelessPairingGuide.canPair(Build.VERSION.SDK_INT)
        return WirelessUiState(
            paired = paired,
            devOptionsEnabled = isDeveloperOptionsEnabled(),
            usbDebuggingEnabled = isUsbDebuggingEnabled(),
            wifiConnected = isWifiConnected(),
            wirelessSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            statusMessage = when {
                paired -> "已配对本机无线调试，可重新连接独立虚拟屏。"
                needsUpgrade -> pairingText(Message.NEEDS_ANDROID_12)
                saved -> pairingText(Message.REVOKED)
                else -> "在系统无线调试中选择「使用配对码配对设备」，保持弹窗打开。"
            },
            isError = needsUpgrade || (saved && !paired),
        )
    }

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<WirelessUiState> = _state.asStateFlow()

    fun isDeveloperOptionsEnabled(): Boolean = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    }.getOrDefault(false)

    /** Read-only status. USB debugging is not a prerequisite for wireless pairing. */
    fun isUsbDebuggingEnabled(): Boolean = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    }.getOrDefault(false)

    fun isWifiConnected(): Boolean = runCatching {
        if (activeWifiNetworks.isNotEmpty()) return@runCatching true
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val active = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(true)

    private fun isActiveNetworkWifiExcluding(cm: ConnectivityManager, lostNetwork: Network): Boolean = runCatching {
        if (activeWifiNetworks.isNotEmpty()) return@runCatching true
        val active = cm.activeNetwork ?: return@runCatching false
        if (active == lostNetwork) return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    fun refreshEnvironmentStatus() {
        val devOn = isDeveloperOptionsEnabled()
        val usbOn = isUsbDebuggingEnabled()
        val wifiOn = isWifiConnected()
        _state.update { it.copy(
            devOptionsEnabled = devOn,
            usbDebuggingEnabled = usbOn,
            wifiConnected = wifiOn,
            wirelessSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        ) }
    }

    private fun canRecover(): Boolean {
        val state = _state.value
        return state.paired && state.wifiConnected && state.wirelessSupported &&
            !state.autoWatching && !state.busy && !pairingInFlight.get() && !hub.connected.value
    }

    private fun onRecoveryExhausted() {
        val hint = pairingText(Message.PAIRED_OFFLINE)
        _state.update { if (canRecover()) it.copy(statusMessage = hint, isError = true) else it }
    }

    /** This monitor is started after the app's startup protection delay, including on slow devices. */
    fun startNetworkResilienceMonitor() {
        if (observerStarted.compareAndSet(false, true)) {
            scope.launch {
                hub.connected.collect { online ->
                    // The helper can arrive after the launch timeout (or independently via USB).
                    if (online && helperReady()) {
                        synchronized(this@SolWirelessAdb) {
                            if (markReady(watchGeneration.get())) recovery.invalidate()
                        }
                    } else {
                        synchronized(this@SolWirelessAdb) {
                            if (!hub.connected.value) {
                                _state.update { it.withHelperStatus(false, Build.VERSION.SDK_INT, ::pairingText) }
                            }
                        }
                        recovery.request()
                    }
                }
            }
        }
        ensureNetworkCallback()
        onNetworkChanged()
    }

    private fun ensureNetworkCallback(retry: Boolean = true) {
        if (!wifiMonitorStarted.compareAndSet(false, true)) return
        try {
            val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val switched = activeWifiNetworks.isNotEmpty() && network !in activeWifiNetworks
                    activeWifiNetworks.add(network)
                    onWifiStateChanged(connected = true, changedNetwork = switched)
                }

                override fun onLost(network: Network) {
                    val removed = activeWifiNetworks.remove(network)
                    onWifiStateChanged(isActiveNetworkWifiExcluding(cm, network), changedNetwork = removed)
                }
            })
        } catch (_: Exception) {
            wifiMonitorStarted.set(false)
            Log.w(TAG, "Wi-Fi callbacks unavailable, checking on foreground and network changes")
            if (retry && monitorRetryPending.compareAndSet(false, true)) scope.launch {
                try {
                    delay(5_000L)
                    ensureNetworkCallback(retry = false)
                    onNetworkChanged()
                } finally {
                    monitorRetryPending.set(false)
                }
            }
        }
    }

    /** Called off the UI thread. Returning from wireless settings can end a cooldown early. */
    fun onHostResumed() {
        val before = _state.value.wifiConnected
        refreshEnvironmentStatus()
        val fromSettings = returnedFromSettings.getAndSet(false)
        if (!observerStarted.get() && !fromSettings) return
        if (observerStarted.get() && !monitorRetryPending.get()) ensureNetworkCallback()
        if (before != _state.value.wifiConnected || (fromSettings && canRecover())) recovery.invalidate()
        if (helperReady() && markReady(watchGeneration.get())) return
        recovery.request()
    }

    fun onNetworkChanged() {
        onWifiStateChanged(isWifiConnected())
    }

    @Synchronized
    private fun onWifiStateChanged(connected: Boolean, changedNetwork: Boolean = false) {
        val changed = changedNetwork || connected != _state.value.wifiConnected
        if (changed) recovery.invalidate()
        _state.update { it.copy(wifiConnected = connected) }
        if (connected) {
            recovery.request()
        } else if (changed && _state.value.paired && !_state.value.autoWatching) {
            scope.launch {
                val live = hub.connected.value && hub.ping()
                val hint = if (live) "Wi-Fi 已断开，虚拟屏助手当前仍在线。" else pairingText(Message.PAIRED_OFFLINE)
                _state.update {
                    if (it.wifiConnected || !it.paired || it.busy || it.autoWatching || live != hub.connected.value) it
                    else it.copy(statusMessage = hint, isError = false)
                }
            }
        }
    }

    @Volatile
    private var identitySource: AdbIdentitySource? = null

    private val exporter = KeyingMaterialExporter { socket, label, length ->
        if (android.os.Build.VERSION.SDK_INT < 31) throw SSLException("TLS export requires Android 12 or newer")
        SSLSockets.exportKeyingMaterial(socket, label, ByteArray(0), length)
            ?: throw SSLException("TLS keying material export failed")
    }

    private fun identities(): AdbIdentitySource = identitySource ?: synchronized(this) {
        identitySource ?: AdbIdentitySource(keyStore(), { "solnext@${Build.MODEL}" }) { msg, e ->
            Log.w(TAG, msg, e)
        }.also { identitySource = it }
    }

    private fun keyStore(): AdbKeyStore {
        val wrapped = WrappedKeyFile(keyFile) { wrappingKey() }
        return object : AdbKeyStore by wrapped {
            override fun clear() {
                wrapped.clear()
                runCatching { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(WRAP_ALIAS) }
            }
        }
    }

    private fun wrappingKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private val portCache = object : PortCache {
        override fun load(): Int? = prefs.getInt(KEY_LAST_PORT, -1).takeIf { it in 1..65535 }
        override fun save(port: Int) {
            prefs.edit().putInt(KEY_LAST_PORT, port).apply()
        }
    }

    private fun pairingHost(context: Context): SolCanvasActivity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is SolCanvasActivity) return current
            current = current.baseContext ?: break
        }
        return null
    }

    /** Dialogs and secondary screens must use the same user permission flow. */
    fun startAutoPairingAndOpenSettings(context: Context) {
        pairingHost(context)?.requestNotificationsAndStartWirelessPairing()
    }

    /** Called on IO. Only the final, foreground Settings launch belongs on Main. */
    internal suspend fun preparePairingAndOpenSettings(host: SolCanvasActivity) {
        currentCoroutineContext().ensureActive()
        val generation = beginAutoPairingWatch() ?: return
        var launched = false
        try {
            if (SolPermissionBootstrap.missingWirelessAdbPermissions(app).isNotEmpty()) return
            withContext(Dispatchers.Main.immediate) {
                if (activePairingTicket() == generation) {
                    launched = launchWirelessSettings(host, _state.value.devOptionsEnabled)
                }
            }
        } finally {
            // A pause before handoff must not leave a notification or cancel a newer watch.
            if (!launched) synchronized(this) {
                if (generation == watchGeneration.get() && !pairingInFlight.get()) stopAutoPairingWatch()
            }
        }
    }

    private fun canStartNewPairing(): Boolean {
        if (WirelessPairingGuide.canPair(Build.VERSION.SDK_INT)) return true
        updateState(false, pairingText(Message.NEEDS_ANDROID_12), true)
        return false
    }

    @Synchronized
    private fun beginAutoPairingWatch(): Long? {
        if (pairingInFlight.get() || _state.value.busy || hub.connected.value) return null
        if (!canStartNewPairing()) return null
        recovery.invalidate()
        pairingResultUntilMs = 0L
        val generation = watchGeneration.incrementAndGet()
        refreshEnvironmentStatus()
        triedAutoCodes.clear()
        cachedLivePairingPort = null
        cachedLivePairingHost = null
        pendingAutoCode = null
        pendingAutoHost = null
        pendingAutoCodeAtMs = 0L
        autoWatchJob?.cancel()
        val devOn = _state.value.devOptionsEnabled
        val wifiOn = _state.value.wifiConnected
        val localNetOk = SolAndroid17Compat.hasLocalNetworkPermission(app)
        val startMsg = when {
            !localNetOk -> LOCAL_NETWORK_PERMISSION_HINT
            !wifiOn -> "请先连接 Wi-Fi，再打开系统「无线调试」点「使用配对码配对设备」即可自动配对"
            !devOn -> "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，再开启「无线调试」自动配对"
            else -> pairingText(if (pairingReplyAccess() == ReplyAccess.AVAILABLE) Message.GUIDE else Message.NO_REPLY)
        }
        val deadline = SystemClock.elapsedRealtime() + WirelessPairingGuide.WINDOW_MS
        replyDeadlineMs = deadline
        _state.update { it.copy(
            autoWatching = true,
            discoveredPairingPort = null,
            devOptionsEnabled = devOn,
            wifiConnected = wifiOn,
            isError = !localNetOk,
            statusMessage = startMsg,
        ) }
        postPairingNotification(
            mode = NotifyMode.WAITING,
            port = null,
            detail = if (!localNetOk) {
                LOCAL_NETWORK_PERMISSION_HINT
            } else {
                pairingText(Message.WAITING)
            },
        )

        autoWatchJob = scope.launch {
            val mgr = nsd
            val found = Channel<NsdServiceInfo>(Channel.BUFFERED)
            val discoveryActive = AtomicBoolean(false)
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) { found.trySend(info) }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                    Log.w(TAG, "Persistent pairing NSD start failed: code=$errorCode")
                    discoveryActive.set(false)
                    found.close()
                }
                override fun onStopDiscoveryFailed(type: String, errorCode: Int) {}
            }
            if (mgr != null && SolAndroid17Compat.hasLocalNetworkPermission(app)) {
                val started = runCatching {
                    mgr.discoverServices(AdbServiceTypes.PAIRING, NsdManager.PROTOCOL_DNS_SD, listener)
                    true
                }.getOrDefault(false)
                discoveryActive.set(started)
            }
            try {
                while (isWatching(generation) && SystemClock.elapsedRealtime() < deadline && !hub.connected.value) {
                    if (discoveryActive.get() && mgr != null) {
                        val rem = (deadline - SystemClock.elapsedRealtime()).coerceIn(1L, 4_000L)
                        val info = withTimeoutOrNull(rem) { found.receiveCatching().getOrNull() }
                        if (info != null) {
                            val ep = runCatching { resolveLocalEndpoint(mgr, info) }.getOrNull()
                            if (ep != null) {
                                onLivePairingEndpointDiscovered(generation, ep.port, ep.host)
                            }
                        } else if (found.isClosedForReceive) {
                            discoveryActive.set(false)
                        }
                    } else {
                        // Fallback slow poll only if persistent NSD registration failed AND local network permission is granted
                        if (SolAndroid17Compat.hasLocalNetworkPermission(app)) {
                            val ep = runCatching { findLocalEndpoints(AdbServiceTypes.PAIRING, 2_500L).firstOrNull() }.getOrNull()
                            if (ep != null) {
                                onLivePairingEndpointDiscovered(generation, ep.port, ep.host)
                            }
                        }
                        delay(1_800L)
                    }
                }
            } finally {
                if (mgr != null && discoveryActive.compareAndSet(true, false)) {
                    runCatching { mgr.stopServiceDiscovery(listener) }
                }
                finishWatch(generation)
            }
        }
        return generation
    }

    private fun isWatching(generation: Long) =
        generation == watchGeneration.get() && _state.value.autoWatching &&
            SystemClock.elapsedRealtime() < replyDeadlineMs

    /** Pass this ticket through asynchronous Settings callbacks to drop late events. */
    internal fun activePairingTicket(): Long? = watchGeneration.get().takeIf {
        isWatching(it) && !pairingInFlight.get() && !hub.connected.value
    }

    @Synchronized
    private fun finishWatch(generation: Long) {
        if (generation != watchGeneration.get() || !_state.value.autoWatching) return
        stopAutoPairingWatch()
        if (!hub.connected.value) {
            val expired = pairingText(Message.EXPIRED)
            updateState(false, expired, true)
            postPairingNotification(NotifyMode.EXPIRED, null, expired)
        }
    }

    @Synchronized
    private fun onLivePairingEndpointDiscovered(generation: Long, port: Int, host: String?) {
        if (!isWatching(generation)) return
        val changed = port != cachedLivePairingPort || (host != null && host != cachedLivePairingHost)
        cachedLivePairingPort = port
        if (!host.isNullOrBlank()) cachedLivePairingHost = host
        if (changed) {
            _state.update { it.copy(discoveredPairingPort = port) }
            if (!pairingInFlight.get()) {
                postPairingNotification(
                    mode = NotifyMode.FOUND_PORT,
                    port = port,
                    detail = pairingText(Message.FOUND),
                )
            }
        }
        // Zero-race handshake: if Accessibility already read the 6-digit code before mDNS resolved, pair immediately!
        val pending = pendingAutoCode
        val fresh = pending != null && (SystemClock.elapsedRealtime() - pendingAutoCodeAtMs) in 0L..45_000L
        if (fresh && pending != null && pending !in triedAutoCodes && !pairingInFlight.get() && !hub.connected.value) {
            val preferredHost = pendingAutoHost ?: host
            pendingAutoCode = null
            pendingAutoHost = null
            launchAutoPair(generation, pending, listOf(port), preferredHost)
        }
    }

    @Synchronized
    fun stopAutoPairingWatch() = endWatch(connecting = false)

    private fun endWatch(connecting: Boolean) {
        watchGeneration.incrementAndGet()
        replyDeadlineMs = 0L
        triedAutoCodes.clear()
        cachedLivePairingPort = null
        cachedLivePairingHost = null
        autoWatchJob?.cancel()
        autoWatchJob = null
        pendingAutoCode = null
        pendingAutoHost = null
        pendingAutoCodeAtMs = 0L
        pairingResultUntilMs = 0L
        _state.update { it.copy(busy = connecting, autoWatching = false, discoveredPairingPort = null) }
        if (!connecting) cancelPairingNotification()
    }

    /** Accept only the system pairing dialog of the user's current on-device setup session. */
    @Synchronized
    internal fun onSettingsWindowTexts(generation: Long, texts: List<String>): Boolean {
        if (activePairingTicket() != generation || texts.none { PAIRING_LABEL_HINT.containsMatchIn(it) }) return false
        val reading = extractPairingScreen(texts)
        val code = reading.code ?: return false
        if (code in triedAutoCodes) return true

        // The focused dialog describes this ticket. A delayed service callback may describe the previous one.
        val candidatePorts = listOfNotNull(reading.port ?: cachedLivePairingPort)
        val preferredHost = reading.host ?: cachedLivePairingHost

        if (candidatePorts.isEmpty()) {
            if (pendingAutoCode == code && SystemClock.elapsedRealtime() - pendingAutoCodeAtMs < 3_000L) return true
            pendingAutoCode = code
            pendingAutoHost = preferredHost
            pendingAutoCodeAtMs = SystemClock.elapsedRealtime()
            _state.value = _state.value.copy(
                statusMessage = "已读取到 6 位配对码，正在自动探测本机配对端口…",
                isError = false,
            )
            scope.launch {
                val discovered = runCatching { findLocalEndpoints(AdbServiceTypes.PAIRING, 2_500L) }.getOrDefault(emptyList())
                val first = discovered.firstOrNull()
                if (first != null) {
                    onLivePairingEndpointDiscovered(generation, first.port, first.host ?: preferredHost)
                }
            }
            return true
        }

        launchAutoPair(generation, code, candidatePorts, preferredHost)
        return true
    }

    private fun launchAutoPair(generation: Long, code: String, candidatePorts: List<Int>, preferredHost: String?) {
        if (!isWatching(generation) || code in triedAutoCodes) return
        if (!pairingInFlight.compareAndSet(false, true)) return
        synchronized(triedAutoCodes) {
            if (triedAutoCodes.size >= MAX_TRIED_AUTO_CODES) {
                triedAutoCodes.iterator().let { it.next(); it.remove() }
            }
            triedAutoCodes += code
        }
        val primaryPort = candidatePorts.firstOrNull()

        scope.launch {
            try {
                if (!isWatching(generation)) return@launch
                postPairingNotification(
                    mode = NotifyMode.WORKING,
                    port = primaryPort,
                    detail = pairingText(Message.WORKING),
                    generation = generation,
                )
                val ok = pairAndStartInternal(
                    cleanCode = code,
                    manualPairingPort = primaryPort,
                    extraPairingPorts = candidatePorts.drop(1),
                    preferredHost = preferredHost,
                    manualConnectPort = null,
                    generation = generation,
                    fromNotificationOrAuto = true,
                )
                if (!ok && isWatching(generation)) {
                    postPairingNotification(
                        mode = NotifyMode.WAITING,
                        port = primaryPort,
                        detail = pairingText(Message.RETRY),
                        generation = generation,
                    )
                }
            } finally {
                pairingInFlight.set(false)
            }
        }
    }

    /** Called directly from [SolPairingCodeReceiver] when user replies in the notification shade (no app switch!). */
    suspend fun handleNotificationCode(rawCode: String, portHint: Int?, generation: Long) {
        if (!isWatching(generation) || hub.connected.value) return
        val reply = VirtualWirelessInput.reply(rawCode)
        if (reply == null) {
            postPairingNotification(
                mode = NotifyMode.WAITING,
                port = portHint ?: cachedLivePairingPort,
                detail = pairingText(Message.HINT),
                generation = generation,
            )
            return
        }
        if (!pairingInFlight.compareAndSet(false, true)) return
        try {
            if (!isWatching(generation)) return
            val effectivePort = reply.pairingPort ?: cachedLivePairingPort ?: portHint
            postPairingNotification(
                mode = NotifyMode.WORKING,
                port = effectivePort,
                detail = pairingText(Message.WORKING),
                generation = generation,
            )
            val ok = pairAndStartInternal(
                cleanCode = reply.code,
                manualPairingPort = effectivePort,
                extraPairingPorts = emptyList(),
                preferredHost = cachedLivePairingHost,
                manualConnectPort = null,
                generation = generation,
                fromNotificationOrAuto = true,
                explicitPairingPort = reply.pairingPort != null,
            )
            if (!ok && isWatching(generation)) {
                postPairingNotification(
                    mode = NotifyMode.WAITING,
                    port = effectivePort,
                    detail = pairingText(Message.RETRY),
                    generation = generation,
                )
            }
        } finally {
            pairingInFlight.set(false)
        }
    }

    /** Opens Android's Wireless Debugging / Developer Options (or About Phone when Developer Options is off). */
    fun openWirelessDebuggingSettings(context: Context) {
        val host = pairingHost(context) ?: return
        if (host.lifecycle.currentState != Lifecycle.State.RESUMED) return
        host.lifecycleScope.launch {
            val devOn = withContext(Dispatchers.IO) { isDeveloperOptionsEnabled() }
            launchWirelessSettings(host, devOn)
        }
    }

    private fun launchWirelessSettings(host: SolCanvasActivity, devOn: Boolean): Boolean {
        if (host.lifecycle.currentState != Lifecycle.State.RESUMED || host.isFinishing || host.isDestroyed) return false
        // Clear any stale Settings page (e.g. About phone / Wi-Fi from previous wizard step) unless split-screened.
        val flags = if (host.isInMultiWindowMode) {
            Intent.FLAG_ACTIVITY_NEW_TASK
        } else {
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        if (!devOn) {
            _state.update { it.copy(
                devOptionsEnabled = false,
                statusMessage = "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，返回后再点此进入「无线调试」",
                isError = false,
            ) }
            val aboutCandidates = listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            for (i in aboutCandidates) {
                i.addFlags(flags)
                if (runCatching { host.startActivity(i) }.isSuccess) return true
            }
            return false
        }

        val devHighlighted = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            putExtra(
                ":settings:show_fragment_args",
                Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") },
            )
        }
        val candidates = listOf(
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
            devHighlighted,
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in candidates) {
            i.addFlags(flags)
            if (runCatching { host.startActivity(i) }.isSuccess) {
                returnedFromSettings.set(true)
                return true
            }
        }
        return false
    }

    /** Actively scan mDNS for pairing & connect ports. */
    suspend fun discoverPorts(): Pair<Int?, Int?> = withContext(Dispatchers.IO) {
        val localNetOk = SolAndroid17Compat.hasLocalNetworkPermission(app)
        val pairPort = if (localNetOk && WirelessPairingGuide.canPair(Build.VERSION.SDK_INT)) {
            runCatching { findLocalPorts(AdbServiceTypes.PAIRING, 1_800L).firstOrNull() }.getOrNull()
        } else {
            null
        }
        val connPort = runCatching {
            readSysPropTlsPort() ?: if (localNetOk) {
                findLocalPorts(AdbServiceTypes.CONNECT, 1_800L).firstOrNull()
            } else {
                null
            }
        }.getOrNull()
        if (pairPort != null) cachedLivePairingPort = pairPort
        _state.value = _state.value.copy(
            discoveredPairingPort = pairPort,
            discoveredConnectPort = connPort,
            statusMessage = if (!localNetOk && pairPort == null && connPort == null) {
                LOCAL_NETWORK_PERMISSION_HINT
            } else {
                _state.value.statusMessage
            },
            isError = if (!localNetOk && pairPort == null && connPort == null) true else _state.value.isError,
        )
        pairPort to connPort
    }

    /** Manual or UI-button pairing entry. */
    suspend fun pairAndStart(
        pairingCode: String,
        manualPairingPort: Int? = null,
        manualConnectPort: Int? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!canStartNewPairing()) return@withContext false
        val cleanCode = VirtualWirelessInput.code(pairingCode)
        if (cleanCode == null) {
            updateState(busy = false, msg = "请输入无线调试页面显示的 6 位数字配对码", error = true)
            return@withContext false
        }
        if (!VirtualWirelessInput.validPorts(manualPairingPort, manualConnectPort)) {
            updateState(false, "请分别输入配对弹窗的配对端口和无线调试主页的连接端口，两者不能相同。", true)
            return@withContext false
        }
        if (!pairingInFlight.compareAndSet(false, true)) return@withContext false
        try {
            pairAndStartInternal(
                cleanCode = cleanCode,
                manualPairingPort = manualPairingPort ?: cachedLivePairingPort,
                extraPairingPorts = emptyList(),
                preferredHost = cachedLivePairingHost,
                manualConnectPort = manualConnectPort,
                generation = watchGeneration.get(),
                fromNotificationOrAuto = false,
                explicitPairingPort = manualPairingPort != null,
            )
        } finally {
            pairingInFlight.set(false)
        }
    }

    private suspend fun pairAndStartInternal(
        cleanCode: String,
        manualPairingPort: Int?,
        extraPairingPorts: List<Int>,
        preferredHost: String?,
        manualConnectPort: Int?,
        generation: Long,
        fromNotificationOrAuto: Boolean,
        explicitPairingPort: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        fun current() = generation == watchGeneration.get() && (!fromNotificationOrAuto || isWatching(generation))
        if (!current()) return@withContext false
        recovery.invalidate()
        updateState(busy = true, msg = "正在连接本机无线调试配对端口…", error = false)
        try {
            val id = identities().forPairing()
            val pairing = AdbPairing(AdbTls(id, exporter))
            var pairedOk = false
            var lastErr: Throwable? = null
            var stopPairing = false

            val candidateHosts = buildCandidateHosts(preferredHost)
            val initialPorts = LinkedHashSet<Int>().apply {
                manualPairingPort?.takeIf { it in 1..65535 }?.let(::add)
                extraPairingPorts.filter { it in 1..65535 }.forEach(::add)
            }
            val triedPorts = LinkedHashSet<Int>()

            suspend fun tryPairPort(port: Int, hostOverride: String? = null): Boolean {
                if (port == manualConnectPort) return false
                triedPorts += port
                val hosts = if (!hostOverride.isNullOrBlank() && hostOverride !in candidateHosts) {
                    candidateHosts + hostOverride
                } else {
                    candidateHosts
                }
                for (host in hosts) {
                    currentCoroutineContext().ensureActive()
                    if (!current()) return false
                    updateState(busy = true, msg = "正在连接本机配对端口…", error = false)
                    try {
                        pairing.pair(host, port, cleanCode, timeoutMs = 6_500)
                        return true
                    } catch (e: AdbPairingException) {
                        lastErr = e
                        // Only a failed connection before the handshake permits a new endpoint.
                        // Once pairing data might have reached Android, a blind replay is unsafe.
                        if (e.reason != AdbPairingException.Reason.CONNECT_FAILED) {
                            stopPairing = true
                            return false
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastErr = e
                        stopPairing = true
                        return false
                    }
                }
                return false
            }

            // Fast path: pair known screen-read or cached ports immediately (zero 3.5s mDNS wait!)
            for (port in initialPorts) {
                if (tryPairPort(port)) {
                    pairedOk = true
                    break
                }
                if (stopPairing) break
            }

            // Fallback: discover live mDNS `_adb-tls-pairing._tcp` endpoints if direct port wasn't provided or failed
            if (!current()) return@withContext false
            if (!pairedOk && !stopPairing && !explicitPairingPort) {
                val discovered = findLocalEndpoints(AdbServiceTypes.PAIRING, 3_500L)
                    .filter { it.port !in triedPorts }
                if (!current()) return@withContext false
                if (discovered.isEmpty() && triedPorts.isEmpty()) {
                    val hint = when {
                        !SolAndroid17Compat.hasLocalNetworkPermission(app) -> LOCAL_NETWORK_PERMISSION_HINT
                        fromNotificationOrAuto ->
                            "未发现活跃配对端口：请确保「使用配对码配对设备」弹窗保持打开且已连接 Wi-Fi"
                        else ->
                            "未发现配对端口：切回本应用会关闭系统配对弹窗！请点「一键自动配对」，在无线调试页自动读码或通过顶部通知栏输入"
                    }
                    updateState(busy = false, msg = hint, error = true)
                    return@withContext false
                }
                for (ep in discovered) {
                    if (tryPairPort(ep.port, ep.host)) {
                        pairedOk = true
                        break
                    }
                    if (stopPairing) break
                }
            }

            if (!current()) return@withContext false
            if (!pairedOk) {
                val hint = when {
                    (lastErr as? AdbPairingException)?.reason == AdbPairingException.Reason.WRONG_CODE ->
                        "配对码不正确或已刷新，请核对最新 6 位数字"
                    else -> "配对失败。请保持配对码弹窗打开，核对弹窗中的配对端口和最新 6 位配对码。"
                }
                updateState(busy = false, msg = hint, error = true)
                return@withContext false
            }

            // Android has accepted our local identity. End discovery and retire the reply
            // action immediately, but keep the connection outcome visible in Settings.
            val ticket = synchronized(this@SolWirelessAdb) {
                if (!current()) return@withContext false
                prefs.edit().putBoolean(KEY_PAIRED, true).remove(KEY_LAST_PORT).apply()
                endWatch(connecting = true)
                val hint = pairingText(Message.CONNECTING)
                _state.update { it.copy(paired = true, busy = true, isError = false, statusMessage = hint) }
                if (fromNotificationOrAuto) {
                    pairingResultUntilMs = SystemClock.elapsedRealtime() + 90_000L
                    postPairingNotification(NotifyMode.CONNECTING, null, hint)
                } else {
                    cancelPairingNotification()
                }
                watchGeneration.get()
            }
            try {
                for (wait in listOf(400L, 950L, 2_500L)) {
                    delay(wait)
                    if (ticket != watchGeneration.get() || !_state.value.paired || !isWifiConnected()) break
                    if (connectOnce(manualConnectPort, silent = true, afterPairing = true, generation = ticket)) {
                        return@withContext true
                    }
                    if (manualConnectPort != null) break
                }
                false
            } finally {
                synchronized(this@SolWirelessAdb) {
                    if (ticket == watchGeneration.get() && _state.value.busy) {
                        val outcome = if (_state.value.paired) Message.PAIRED_OFFLINE else Message.REVOKED
                        updateState(false, pairingText(outcome), true)
                        notifyPairingOutcome(outcome)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (current()) updateState(false, "已取消配对", false)
            throw e
        } catch (_: Exception) {
            if (current()) updateState(false, "配对中断，请检查 Wi-Fi 和无线调试后使用新配对码重试。", true)
            false
        }
    }

    private fun notifyPairingOutcome(outcome: Message) {
        if (SystemClock.elapsedRealtime() >= pairingResultUntilMs) return
        val done = outcome == Message.DONE
        postPairingNotification(if (done) NotifyMode.DONE else NotifyMode.OFFLINE, null, pairingText(outcome))
        // An immediate recovery can replace an offline notice with a verified success.
        if (outcome != Message.PAIRED_OFFLINE) pairingResultUntilMs = 0L
    }

    private fun buildCandidateHosts(preferredHost: String? = null): List<String> = buildList {
        add("127.0.0.1")
        preferredHost?.trim()?.takeIf { host ->
            isValidIpv4(host) && runCatching { isOwnAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        }?.let(::add)
        detectLocalWifiIpv4()?.takeIf { it != "127.0.0.1" }?.let(::add)
    }.distinct()

    private fun detectLocalWifiIpv4(): String? = runCatching {
        val nics = NetworkInterface.getNetworkInterfaces()?.asSequence()?.toList().orEmpty()
        val preferred = nics.filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
        val ordered = preferred + nics.filter { it.isUp && !it.isLoopback && it !in preferred }
        ordered.asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /** Connect to already-paired local Android Wireless Debugging and start `SolBgHelperMain`. */
    suspend fun connectAndLaunchHelper(
        manualConnectPort: Int? = null,
        silent: Boolean = false,
    ): Boolean = connectOnce(manualConnectPort, silent)

    private suspend fun connectOnce(
        manualConnectPort: Int?,
        silent: Boolean,
        current: () -> Boolean = { true },
        afterPairing: Boolean = false,
        generation: Long = watchGeneration.get(),
    ): Boolean {
        val serial = connectionSerial.get()
        return withContext(Dispatchers.IO) {
            val ctx = currentCoroutineContext()
            fun valid() = ctx.isActive && current() && generation == watchGeneration.get() &&
                !_state.value.autoWatching && (afterPairing || !pairingInFlight.get())
            connectMutex.withLock {
                if (!valid()) return@withLock false
                // A waiting caller shares the previous attempt's result. An explicit
                // port remains authoritative when a concurrent automatic attempt fails.
                if (helperReady()) return@withLock markReady(generation)
                if (serial != connectionSerial.get() && manualConnectPort == null && !afterPairing) {
                    return@withLock false
                }
                if (!_state.value.paired) {
                    if (!silent && valid()) updateState(false, pairingText(repairMessage()), true)
                    return@withLock false
                }
                if (!keyFile.isFile) {
                    synchronized(this@SolWirelessAdb) {
                        if (valid() && _state.value.paired && !keyFile.isFile && !hub.connected.value) clearPairingRecord()
                    }
                    return@withLock false
                }
                try {
                    connectAndLaunchHelperUnlocked(manualConnectPort, silent, afterPairing, generation, ::valid)
                } finally {
                    connectionSerial.incrementAndGet()
                }
            }
        }
    }

    private fun helperReady(): Boolean = hub.connected.value && hub.ping()

    private fun repairMessage() =
        if (WirelessPairingGuide.canPair(Build.VERSION.SDK_INT)) Message.REVOKED else Message.NEEDS_ANDROID_12

    /** Called under the owner lock only after rechecking the attempt. Never delete a locked key. */
    private fun clearPairingRecord() {
        prefs.edit().remove(KEY_PAIRED).remove(KEY_LAST_PORT).apply()
        val outcome = repairMessage()
        val hint = pairingText(outcome)
        _state.update { it.copy(paired = false, busy = false, discoveredConnectPort = null, statusMessage = hint, isError = true) }
        notifyPairingOutcome(outcome)
    }

    @Synchronized
    private fun markReady(generation: Long): Boolean {
        if (generation != watchGeneration.get() || !hub.connected.value) return false
        if (_state.value.autoWatching) endWatch(connecting = false)
        _state.update { it.withHelperStatus(true, Build.VERSION.SDK_INT, ::pairingText) }
        notifyPairingOutcome(Message.DONE)
        return true
    }

    private suspend fun connectAndLaunchHelperUnlocked(
        manualConnectPort: Int?,
        silent: Boolean,
        afterPairing: Boolean,
        generation: Long,
        valid: () -> Boolean,
    ): Boolean {
        // A late Binder handoff must win over progress and timeout messages from this attempt.
        fun report(busy: Boolean, msg: String, error: Boolean) {
            if (silent) return
            synchronized(this@SolWirelessAdb) {
                if (valid() && !hub.connected.value) updateState(busy, msg, error)
            }
        }
        if (!VirtualWirelessInput.validPorts(cachedLivePairingPort, manualConnectPort)) {
            report(false, "请输入无线调试主页的连接端口，不要使用配对弹窗的端口。", true)
            return false
        }
        val wifiOnNow = isWifiConnected()
        _state.update { it.copy(wifiConnected = wifiOnNow) }
        if (!wifiOnNow) {
            report(false, "请连接 Wi-Fi，确认系统无线调试已开启，再点「连接」。", true)
            return false
        }
        // Zero-touch auto-recovery: if WRITE_SECURE_SETTINGS was granted once by our helper or Shizuku,
        // automatically turn Wireless Debugging back on if Android disabled it after Wi-Fi change or reboot!
        val autoFlippedAdbWifi = runCatching {
            val hasSecureWrite = androidx.core.content.ContextCompat.checkSelfPermission(
                app, android.Manifest.permission.WRITE_SECURE_SETTINGS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasSecureWrite && Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) != 1) {
                Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
                true
            } else false
        }.getOrDefault(false)
        if (autoFlippedAdbWifi) {
            report(busy = true, msg = "已自动恢复开启无线调试，正在连接…", error = false)
            delay(450L)
        }
        report(busy = true, msg = "正在发现本机无线调试连接端口…", error = false)
        val advertised = mutableSetOf<Int>()
        val rejected = mutableMapOf<Int, Int>()
        fun rejectedLivePort() = advertised.isNotEmpty() && advertised.all { (rejected[it] ?: 0) >= 2 }
        return try {
            if (!valid()) return false
            val id: AdbIdentity = runCatching { identities().forConnect() }.getOrElse {
                // Keystore may be temporarily unavailable, e.g. before the first unlock.
                report(false, pairingText(Message.PAIRED_OFFLINE), true)
                return false
            }
            val tls = AdbTls(id, exporter)
            val candidateHosts = buildCandidateHosts(cachedLivePairingHost)

            var connectedPort: Int? = null
            val livePorts = advertised
            fun openAt(port: Int): AdbConnection {
                var lastOpenErr: Throwable? = null
                for (h in candidateHosts) {
                    try {
                        check(valid() && _state.value.paired && isWifiConnected())
                        return AdbConnection.open(h, port, tls, timeoutMs = 5_500, requireTls = true)
                            .also { connectedPort = port }
                    } catch (e: AdbConnectionException) {
                        if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                            rejected[port] = (rejected[port] ?: 0) + 1
                            throw e
                        }
                        if (e.reason == AdbConnectionException.Reason.NOT_LOCAL) throw e
                        lastOpenErr = e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastOpenErr = e
                    }
                }
                throw lastOpenErr ?: IllegalStateException("本机连接失败")
            }

            // User-entered ports are authoritative. Never scan or fall back to legacy TCP.
            val conn = if (manualConnectPort != null) {
                openAt(manualConnectPort)
            } else {
                AdbConnectPort(
                    property = { readSysPropTlsPort()?.also { livePorts.add(it) } },
                    finder = AdbServiceFinder { type, timeout ->
                        findLocalPorts(type, timeout).also { livePorts.addAll(it) }
                    },
                    // Save the port only after checking this connection is still current.
                    cache = object : PortCache by portCache {
                        override fun save(port: Int) = Unit
                    },
                    mdnsTimeoutMs = if (silent) 1_800L else 3_400L,
                ).connect { _, port -> openAt(port) }
            }
            conn.use { adb ->
                if (!valid()) return false
                if (helperReady()) return markReady(generation)
                if (!isWifiConnected() || !script.refreshNow()) {
                    report(false, pairingText(Message.PAIRED_OFFLINE), true)
                    return false
                }
                synchronized(this) {
                    if (!valid() || !_state.value.paired) return false
                    connectedPort?.let { portCache.save(it) }
                    _state.update { it.copy(discoveredConnectPort = connectedPort) }
                }
                report(true, pairingText(Message.CONNECTING), false)
                if (!valid() || !isWifiConnected()) {
                    report(false, pairingText(Message.PAIRED_OFFLINE), true)
                    return false
                }
                if (helperReady()) return markReady(generation)
                val cmd = "sh '${script.scriptPath().replace("'", "'\\''")}'"
                // The launch script detaches the helper. Its stdout can outlive the
                // command on some ROMs, so wait for the actual Binder instead of EOF.
                adb.exec(cmd).use {
                    withTimeoutOrNull(6_500L) {
                        hub.connected.first { online -> online && helperReady() }
                    }
                    if (!valid()) return false
                    if (helperReady()) return markReady(generation)
                }
            }
            report(false, pairingText(Message.PAIRED_OFFLINE), true)
            false
        } catch (e: CancellationException) {
            synchronized(this) {
                if (!silent && generation == watchGeneration.get() && !hub.connected.value) updateState(false, "已取消连接", false)
            }
            throw e
        } catch (e: AdbConnectionException) {
            if (!valid()) return false
            if (helperReady()) return markReady(generation)
            // A stale cache, an incorrect manually entered port or adbd restarting
            // just after pairing must not erase an otherwise valid saved pairing.
            if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED &&
                !afterPairing && manualConnectPort == null && rejectedLivePort() && isWifiConnected()
            ) {
                synchronized(this) {
                    if (!valid() || hub.connected.value) return false
                    clearPairingRecord()
                }
            } else if (!silent) {
                val hint = if (!SolAndroid17Compat.hasLocalNetworkPermission(app)) LOCAL_NETWORK_PERMISSION_HINT
                    else pairingText(Message.PAIRED_OFFLINE)
                report(false, hint, true)
            }
            false
        } catch (_: Exception) {
            if (valid() && helperReady()) return markReady(generation)
            report(false, pairingText(Message.PAIRED_OFFLINE), true)
            false
        }
    }

    /** Explicit legacy compatibility only. Never assume a debugging port or change it. */
    suspend fun connectHarmonyNoPairing(
        manualPort: Int? = null,
        silent: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            connectHarmonyNoPairingUnlocked(manualPort = manualPort, silent = silent)
        }
    }

    private suspend fun connectHarmonyNoPairingUnlocked(
        manualPort: Int?,
        silent: Boolean,
    ): Boolean {
        if (helperReady()) {
            if (!silent) updateState(busy = false, msg = "后台虚拟手机助手已在线", error = false)
            return true
        }
        // Background jobs may reuse an active helper, never request new legacy authorization.
        if (silent) return false
        val legacyPort = manualPort ?: readSysPropLegacyTcpPort()
        if (legacyPort == null || legacyPort !in 1..65535) {
            updateState(false, "未配置本机兼容调试端口，请使用系统无线调试配对。", true)
            return false
        }
        updateState(true, "正在连接本机兼容调试端口…", false)
        return try {
            script.refreshNow()
            val id = runCatching { identities().forConnect() }.getOrElse { identities().forPairing() }
            val candidatePorts = listOf(legacyPort)
            var connectedPort: Int? = null
            val promptTimeout = if (silent) 2_000 else 25_000
            for (p in candidatePorts) {
                try {
                    updateState(true, "请在系统提示中确认是否允许本机调试。", false)
                    AdbConnection.openLegacyTcp("127.0.0.1", p, id, timeoutMs = 2_000, userPromptTimeoutMs = promptTimeout).use { adb ->
                        val cmd = "sh '${script.scriptPath().replace("'", "'\\''")}'"
                        adb.exec(cmd).use {
                            withTimeoutOrNull(6_500L) { hub.connected.first { online -> online && helperReady() } }
                        }
                    }
                    connectedPort = p
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Report a local, actionable error below without exposing handshake details.
                }
            }
            if (connectedPort == null) {
                if (!silent) {
                    updateState(
                        busy = false,
                        msg = "本机端口未连接，请检查系统无线调试后重新配对。",
                        error = true,
                    )
                }
                return false
            }
            val ok = helperReady()
            if (ok) {
                _state.update { it.copy(discoveredConnectPort = connectedPort) }
                updateState(busy = false, msg = "⚡ 鸿蒙免配对码直连成功（端口 $connectedPort）！后台虚拟手机已上线", error = false)
            } else if (!silent) {
                updateState(busy = false, msg = "已通过端口 $connectedPort 下发启动命令，等待助手回连…", error = false)
            }
            ok
        } catch (ce: CancellationException) {
            if (!silent) updateState(busy = false, msg = "已取消连接", error = false)
            throw ce
        } catch (t: Throwable) {
            if (!silent) updateState(false, "本机兼容调试中断，请使用系统无线调试配对。", true)
            false
        }
    }

    private fun readSysPropLegacyTcpPort(): Int? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val getInt = cls.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
        val p1 = getInt.invoke(null, "service.adb.tcp.port", -1) as? Int ?: -1
        if (p1 in 1..65535) return@runCatching p1
        val p2 = getInt.invoke(null, "persist.adb.tcp.port", -1) as? Int ?: -1
        p2.takeIf { it in 1..65535 }
    }.getOrNull()

    @Synchronized
    fun forgetPairing() {
        stopAutoPairingWatch()
        recovery.invalidate()
        runCatching { identities().forget() }
        prefs.edit()
            .remove(KEY_PAIRED)
            .remove(KEY_LAST_PORT)
            .remove(KEY_TCPIP_DISABLED)
            .remove(KEY_TCPIP_COOLDOWN_UNTIL)
            .apply()
        _state.value = WirelessUiState(
            paired = false,
            statusMessage = "已清除本机配对记录。可重新配对。",
        )
        scope.launch {
            // Only tear down this app's helper. Never change the user's system debugging mode.
            runCatching {
                if (hub.connected.value) {
                    hub.resetAndDisconnect()
                }
            }
            script.refreshNow()
        }
    }

    private enum class NotifyMode { WAITING, FOUND_PORT, WORKING, CONNECTING, DONE, OFFLINE, EXPIRED }

    private fun pairingText(message: Message): String {
        val saved = (app as? ai.sol.next.SolNextApp)?.settings?.appLanguage?.value
        return message.text(SolI18n.resolveForContext(app, saved).code)
    }

    /** Check both switches without creating a new channel or changing a user setting. */
    internal fun pairingReplyAccess(): ReplyAccess = runCatching {
        val nm = app.getSystemService(NotificationManager::class.java)
        WirelessPairingGuide.replyAccess(
            granted = SolPermissionBootstrap.hasNotificationPermission(app),
            appEnabled = nm.areNotificationsEnabled(),
            channelEnabled = nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE,
        )
    }.getOrDefault(ReplyAccess.APP_SETTINGS)

    internal fun openPairingNotificationSettings(context: Context, channel: Boolean) {
        val action = if (channel) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS
        val intent = Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (channel) intent.putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
        runCatching { context.startActivity(intent) }
            .onFailure { SolPermissionBootstrap.openAppPermissionsSettings(context) }
    }

    private fun ensurePairingChannel(): String {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                pairingText(Message.TITLE),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        return CHANNEL_ID
    }

    @Synchronized
    private fun postPairingNotification(mode: NotifyMode, port: Int?, detail: String, generation: Long = watchGeneration.get()) {
        if (generation != watchGeneration.get()) return
        runCatching {
            val remaining = WirelessPairingGuide.remaining(replyDeadlineMs, SystemClock.elapsedRealtime())
            if (remaining == 0L && (mode == NotifyMode.WAITING || mode == NotifyMode.FOUND_PORT || mode == NotifyMode.WORKING)) return
            val nm = app.getSystemService(NotificationManager::class.java)
            val chId = ensurePairingChannel()
            val openIntent = PendingIntent.getActivity(
                app,
                10,
                Intent(app, SolCanvasActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val builder = Notification.Builder(app, chId)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentTitle(pairingText(Message.TITLE))
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setContentText(detail)

            when (mode) {
                NotifyMode.WAITING, NotifyMode.FOUND_PORT -> {
                    val remoteInput = RemoteInput.Builder(KEY_NOTIFY_CODE)
                        .setLabel(pairingText(Message.HINT))
                        .setAllowFreeFormInput(true)
                        .build()
                    val replyIntent = Intent(app, SolPairingCodeReceiver::class.java).apply {
                        action = "ai.sol.next.PAIRING_REPLY." + generation
                        putExtra(EXTRA_NOTIFY_GENERATION, generation)
                        if (port != null) putExtra(EXTRA_NOTIFY_PORT, port)
                    }
                    val replyPi = PendingIntent.getBroadcast(
                        app,
                        11,
                        replyIntent,
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    val action = Notification.Action.Builder(null, pairingText(Message.REPLY), replyPi)
                        .addRemoteInput(remoteInput)
                        .setAllowGeneratedReplies(false)
                        .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        action.setAuthenticationRequired(true)
                    }
                    // Do not switch away from Settings on a tap. The pairing dialog owns
                    // the pending authorization and the explicit inline reply is sufficient.
                    builder.setOngoing(true)
                        .setOnlyAlertOnce(mode == NotifyMode.WAITING)
                        .setTimeoutAfter(remaining)
                        .addAction(action.build())
                }
                NotifyMode.WORKING, NotifyMode.CONNECTING -> {
                    builder.setTimeoutAfter(if (mode == NotifyMode.CONNECTING) 90_000L else remaining)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setProgress(0, 0, true)
                }
                NotifyMode.DONE, NotifyMode.OFFLINE, NotifyMode.EXPIRED -> {
                    builder.setContentIntent(openIntent)
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(false)
                        .setTimeoutAfter(if (mode == NotifyMode.DONE) 30_000L else 60_000L)
                }
            }
            nm.notify(NOTIFY_ID, builder.build())
        }.onFailure { Log.w(TAG, "postPairingNotification failed: ${it.message}") }
    }

    private fun cancelPairingNotification() {
        runCatching { app.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID) }
    }

    private fun updateState(busy: Boolean, msg: String, error: Boolean) {
        _state.update { it.copy(busy = busy, statusMessage = msg, isError = error) }
    }

    private fun readSysPropTlsPort(): Int? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val getInt = cls.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
        val p = getInt.invoke(null, "service.adb.tls.port", -1) as? Int ?: -1
        p.takeIf { it in 1..65535 }
    }.getOrNull()

    private suspend fun findLocalPorts(serviceType: String, timeoutMs: Long): List<Int> =
        findLocalEndpoints(serviceType, timeoutMs).map { it.port }.distinct()

    private suspend fun findLocalEndpoints(serviceType: String, timeoutMs: Long): List<ResolvedEndpoint> {
        if (!SolAndroid17Compat.hasLocalNetworkPermission(app)) {
            Log.w(TAG, "Skipping NSD/mDNS discovery ($serviceType) on Android 17+: ACCESS_LOCAL_NETWORK denied")
            if (!_state.value.statusMessage.contains("本地网络")) {
                updateState(busy = _state.value.busy, msg = LOCAL_NETWORK_PERMISSION_HINT, error = false)
            }
            return emptyList()
        }
        val mgr = nsd ?: return emptyList()
        val found = Channel<NsdServiceInfo>(Channel.BUFFERED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { found.trySend(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) { found.close() }
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) {}
        }
        runCatching { mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { return emptyList() }
        val endpoints = LinkedHashMap<Int, ResolvedEndpoint>()
        try {
            withTimeoutOrNull(timeoutMs) {
                var settleUntil = Long.MAX_VALUE
                while (System.currentTimeMillis() < settleUntil) {
                    val rem = (settleUntil - System.currentTimeMillis()).coerceAtMost(timeoutMs).coerceAtLeast(1L)
                    val info = withTimeoutOrNull(rem) { found.receiveCatching().getOrNull() } ?: break
                    resolveLocalEndpoint(mgr, info)?.let { ep ->
                        endpoints[ep.port] = ep
                        if (settleUntil == Long.MAX_VALUE) settleUntil = System.currentTimeMillis() + 350L
                    }
                }
            }
        } finally {
            runCatching { mgr.stopServiceDiscovery(listener) }
        }
        return endpoints.values.toList()
    }

    private suspend fun resolveLocalEndpoint(mgr: NsdManager, info: NsdServiceInfo): ResolvedEndpoint? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val done = Channel<ResolvedEndpoint?>(1)
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { done.trySend(null) }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    val port = serviceInfo.port
                    if (port !in 1..65535) return
                    val addrs = serviceInfo.hostAddresses
                    if (addrs.isEmpty()) return // Android 14-16 often sends an initial update before hostAddresses resolve!
                    val ownAddrs = addrs.filter { isOwnAddress(it) }
                    if (ownAddrs.isEmpty()) return // Wait for subsequent update carrying this device's IPv4/IPv6!
                    val ipv4 = ownAddrs.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
                        ?: ownAddrs.firstOrNull()?.hostAddress
                    done.trySend(ResolvedEndpoint(port, ipv4))
                }
                override fun onServiceLost() { done.trySend(null) }
                override fun onServiceInfoCallbackUnregistered() {}
            }
            val registered = runCatching {
                mgr.registerServiceInfoCallback(info, nsdExecutor, cb)
                true
            }.getOrDefault(false)
            if (registered) {
                return try {
                    withTimeoutOrNull(1_600L) { done.receive() }
                } finally {
                    runCatching { mgr.unregisterServiceInfoCallback(cb) }
                }
            }
        }
        val done = Channel<ResolvedEndpoint?>(1)
        @Suppress("DEPRECATION")
        mgr.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { done.trySend(null) }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host = serviceInfo.host
                val port = serviceInfo.port
                if (port in 1..65535 && isOwnAddress(host)) {
                    done.trySend(ResolvedEndpoint(port, (host as? Inet4Address)?.hostAddress))
                } else {
                    done.trySend(null)
                }
            }
        })
        return withTimeoutOrNull(1_600L) { done.receive() }
    }

    private fun isOwnAddress(host: InetAddress?): Boolean {
        if (host == null) return false
        if (host.isLoopbackAddress) return true
        val targetBytes = normalizeAddressBytes(host)
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
                .any { nic ->
                    nic.inetAddresses.asSequence().any { addr ->
                        addr == host || normalizeAddressBytes(addr).contentEquals(targetBytes)
                    }
                }
        }.getOrDefault(false)
    }

    private fun normalizeAddressBytes(addr: InetAddress): ByteArray {
        val raw = addr.address
        // Unwrap IPv4-mapped IPv6 addresses (::ffff:a.b.c.d) so they match wlan0 IPv4 cleanly
        if (addr is Inet6Address && raw.size == 16 &&
            raw.sliceArray(0..9).all { it == 0.toByte() } &&
            raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()
        ) {
            return raw.sliceArray(12..15)
        }
        return raw
    }

    companion object {
        private const val TAG = "SolWirelessAdb"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val WRAP_ALIAS = "sol_next_adb_key_wrap"
        private const val PREFS_NAME = "sol_next_wireless_adb"
        private const val KEY_PAIRED = "paired"
        private const val KEY_LAST_PORT = "last_connect_port"
        private const val KEY_TCPIP_DISABLED = "tcpip_5555_disabled"
        private const val KEY_TCPIP_COOLDOWN_UNTIL = "tcpip_5555_cooldown_until"
        private const val TCPIP_COOLDOWN_MS = 10L * 60_000L
        private const val MAX_TRIED_AUTO_CODES = 32
        private const val CHANNEL_ID = "sol_next_wireless_pairing_v2"
        private const val NOTIFY_ID = 4421

        const val KEY_NOTIFY_CODE = "sol_pairing_code"
        const val EXTRA_NOTIFY_PORT = "sol_pairing_port"
        const val EXTRA_NOTIFY_GENERATION = "sol_pairing_generation"
        const val LOCAL_NETWORK_PERMISSION_HINT = "Android 17 需先授予「本地网络」权限以自动发现无线调试端口"

        private val CODE_6 = Regex("""\d{6}""")
        private val LABELED_CODE_6 = Regex("""(?:配对码|配對碼|pairing\s*code)[\s:：]*([0-9](?:[\s\-]*[0-9]){5})(?![0-9.])""", RegexOption.IGNORE_CASE)
        private val PAIRING_LABEL_HINT = Regex("""(?:配对码|配對碼|配对设备|配對裝置|配對設備|pairing\s*code|pair\s*with\s*device)""", RegexOption.IGNORE_CASE)
        private val IPV4_PORT = Regex("""(?<![\w.:])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\s*:\s*(\d{1,5})(?![\w.:])""")
        private val IPV6_PORT = Regex("""\[[0-9A-Fa-f]*:[0-9A-Fa-f:.]*(?:%[\w.]+)?]:(\d{1,5})(?![\w.:])""")

        private fun isValidIpv4(ip: String): Boolean {
            val parts = ip.split('.')
            return parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 }
        }

        /**
         * Pure parser for Android's Wireless Debugging pairing dialog texts across Pixel / HyperOS / ColorOS /
         * OriginOS / OneUI / MagicOS:
         * - Extracts standalone OR OEM label-prefixed 6-digit pairing codes (`WLAN 配对码：482913`)
         * - Extracts IPv4/IPv6 port + IPv4 host, disambiguating multi-port screens by proximity to pairing labels!
         */
        fun extractPairingScreen(texts: List<String>): PairingScreenReading {
            val labeledCodes = LinkedHashSet<String>()
            val standaloneCodes = LinkedHashSet<String>()
            var codeAnchorIdx = -1
            var labelAnchorIdx = -1

            texts.forEachIndexed { idx, t ->
                if (labelAnchorIdx < 0 && PAIRING_LABEL_HINT.containsMatchIn(t)) {
                    labelAnchorIdx = idx
                }
                val compact = t.filterNot { it.isWhitespace() || it == '-' }
                if (CODE_6.matches(compact)) {
                    standaloneCodes += compact
                    if (codeAnchorIdx < 0) codeAnchorIdx = idx
                } else {
                    LABELED_CODE_6.findAll(t).forEach { m ->
                        val digits = m.groupValues[1].filter(Char::isDigit)
                        if (digits.length == 6) {
                            labeledCodes += digits
                            if (codeAnchorIdx < 0) codeAnchorIdx = idx
                        }
                    }
                }
            }

            // Never guess when overlapping dialog nodes disagree.
            val code = (labeledCodes + standaloneCodes).singleOrNull()

            data class PortHit(val port: Int, val host: String?, val idx: Int)
            val hits = mutableListOf<PortHit>()
            texts.forEachIndexed { idx, text ->
                IPV4_PORT.findAll(text).forEach { m ->
                    val octetsOk = (1..4).all { (m.groupValues[it].toIntOrNull() ?: 999) <= 255 }
                    val port = m.groupValues[5].toIntOrNull()
                    if (octetsOk && port != null && port in 1..65535) {
                        val ip = "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}.${m.groupValues[4]}"
                        hits += PortHit(port, ip, idx)
                    }
                }
                IPV6_PORT.findAll(text).forEach { m ->
                    val port = m.groupValues[1].toIntOrNull()
                    if (port != null && port in 1..65535) {
                        hits += PortHit(port, null, idx)
                    }
                }
            }

            val uniqueByPort = LinkedHashMap<Int, PortHit>()
            for (h in hits) {
                if (h.port !in uniqueByPort || (uniqueByPort[h.port]?.host == null && h.host != null)) {
                    uniqueByPort[h.port] = h
                }
            }

            val anchor = if (codeAnchorIdx >= 0) codeAnchorIdx else labelAnchorIdx
            val orderedHits = if (anchor >= 0 && uniqueByPort.size > 1) {
                uniqueByPort.values.sortedWith(
                    compareBy<PortHit> { kotlin.math.abs(it.idx - anchor) }
                        .thenByDescending { it.idx > anchor },
                )
            } else {
                uniqueByPort.values.toList()
            }

            val primaryHit = when {
                orderedHits.size == 1 -> orderedHits.first()
                orderedHits.size > 1 && anchor >= 0 -> orderedHits.first()
                else -> null
            }
            return PairingScreenReading(
                code = code,
                port = primaryHit?.port,
                host = primaryHit?.host ?: orderedHits.firstOrNull { it.host != null }?.host,
                candidatePorts = orderedHits.map { it.port },
            )
        }
    }
}
