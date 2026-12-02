/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.R
import ai.sol.next.canvas.SolCanvasActivity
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
import ai.sol.next.core.adb.LocalPortScan
import ai.sol.next.core.adb.NioPortScanner
import ai.sol.next.core.adb.PortCache
import ai.sol.next.core.adb.WrappedKeyFile
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.SSLException

/**
 * Sol Next 2.2 Fully Automatic Zero-Switch Android Wireless Debugging Pairing & Connector:
 *
 * Solves Android's native restriction (where leaving the Wireless Debugging pairing dialog closes the port):
 *  1. **100% Fully Automatic Pairing (Zero Typing, Zero Switching)**: When Accessibility is active,
 *     automatically reads the 6-digit pairing code + IP:port straight from the live System Settings
 *     pairing dialog via [onSettingsWindowTexts] and immediately pairs + starts `SolBgHelperMain`!
 *  2. **Zero-Switch Notification Reply Backup**: Posts a high-priority ongoing notification with
 *     `RemoteInput` so even without Accessibility, the user types the 6 digits right from the shade
 *     without leaving the Settings dialog.
 *  3. **Android 14–17 Safe mDNS Discovery**: Uses `NsdManager.registerServiceInfoCallback` on API 34+
 *     with automatic fallback to `resolveService`, checks Android 17 `ACCESS_LOCAL_NETWORK` before
 *     mDNS discovery, and supports immediate direct `host:port` / `127.0.0.1` connect fallback.
 */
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
        val statusMessage: String = "支持本机无线调试免插电脑全自动配对并直连后台虚拟手机",
        val isError: Boolean = false,
    )

    data class PairingScreenReading(
        val code: String?,
        val port: Int?,
        val host: String? = null,
        val candidatePorts: List<Int> = emptyList(),
    )

    private data class ResolvedEndpoint(val port: Int, val host: String?)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val keyFile = File(app.noBackupFilesDir, "adb/sol_next_adbkey.bin")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-next-nsd").apply { isDaemon = true }
    }

    private val pairingInFlight = AtomicBoolean(false)
    private val wifiMonitorStarted = AtomicBoolean(false)
    private val connectMutex = Mutex()
    private val activeWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val triedAutoCodes = Collections.synchronizedSet(LinkedHashSet<String>())
    @Volatile
    private var autoWatchJob: Job? = null
    @Volatile
    private var networkReconnectJob: Job? = null
    @Volatile
    private var helperRecoveryJob: Job? = null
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

    private val _state = MutableStateFlow(
        WirelessUiState(
            paired = prefs.getBoolean(KEY_PAIRED, false) && keyFile.isFile,
            devOptionsEnabled = isDeveloperOptionsEnabled(),
            usbDebuggingEnabled = isUsbDebuggingEnabled(),
            wifiConnected = isWifiConnected(),
            wirelessSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            statusMessage = if (prefs.getBoolean(KEY_PAIRED, false) && keyFile.isFile) {
                "已配对本机无线调试，点击一键启动后台虚拟手机"
            } else {
                "点击「一键自动配对」打开无线调试，点开配对码即可自动读码完成（无需切后台）"
            },
        ),
    )
    val state: StateFlow<WirelessUiState> = _state.asStateFlow()

    fun isDeveloperOptionsEnabled(): Boolean = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    }.getOrDefault(false)

    /**
     * Reads `Settings.Global.ADB_ENABLED` ("USB 调试").
     *
     * On AOSP Android 11–17, `AdbService.stopAdbd()` ONLY calls `ctl.stop=adbd` when BOTH
     * `mIsAdbUsbEnabled` AND `mIsAdbWifiEnabled` are false. Keeping `adb_enabled=1` ensures that
     * turning off Wi-Fi (which flips `adb_wifi_enabled` to 0) NEVER triggers `ctl.stop=adbd` /
     * `KillProcessGroup(adbd)`, so `SolBgHelperMain` stays 100% online with Wi-Fi OFF!
     */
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
        _state.value = _state.value.copy(
            devOptionsEnabled = devOn,
            usbDebuggingEnabled = usbOn,
            wifiConnected = wifiOn,
            wirelessSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        )
    }

    private fun probeLocalTcpPort(port: Int, timeoutMs: Int = 250): Boolean = runCatching {
        java.net.Socket().use { sock ->
            sock.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    }.getOrDefault(false)

    /**
     * Wi-Fi Off / On Resilience Guardian:
     *  1. When Wi-Fi turns OFF: keeps the already-running `uid=2000` Binder Shell Helper online without Wi-Fi;
     *     if OEM `adbd` stopped it, immediately heals over local loopback `127.0.0.1:5555` (zero Wi-Fi required!).
     *  2. When Wi-Fi turns BACK ON: automatically restores Android's `adb_wifi_enabled=1` via `uid=2000`
     *     (so the system Wireless Debugging toggle doesn't stay stuck OFF!) and auto-reconnects if offline.
     */
    fun startNetworkResilienceMonitor() {
        if (!wifiMonitorStarted.compareAndSet(false, true)) return
        runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        activeWifiNetworks.add(network)
                        onWifiStateChanged(connected = true)
                    }

                    override fun onLost(network: Network) {
                        activeWifiNetworks.remove(network)
                        onWifiStateChanged(connected = isActiveNetworkWifiExcluding(cm, network))
                    }
                },
            )
        }.onFailure { Log.w(TAG, "Wi-Fi monitor registration failed: ${it.message}") }

        // Watch for unexpected helper Binder death while paired and auto-heal seamlessly!
        scope.launch {
            var wasConnected = hub.connected.value
            hub.connected.collect { nowConnected ->
                if (wasConnected && !nowConnected && _state.value.paired && !pairingInFlight.get()) {
                    helperRecoveryJob?.cancel()
                    helperRecoveryJob = scope.launch {
                        delay(600L)
                        if (hub.connected.value) return@launch
                        if (!isWifiConnected()) {
                            // Wi-Fi is off -> try zero-Wi-Fi loopback 127.0.0.1:5555 immediately!
                            healWhenWifiOff()
                        } else {
                            connectAndLaunchHelper(silent = true)
                        }
                    }
                }
                wasConnected = nowConnected
            }
        }
    }

    /** Called on Wi-Fi <-> 5G handoffs so state and wireless debugging recover cleanly. */
    fun onNetworkChanged() {
        onWifiStateChanged(connected = isWifiConnected())
    }

    private fun onWifiStateChanged(connected: Boolean) {
        val prevWifi = _state.value.wifiConnected
        val usbOn = isUsbDebuggingEnabled()
        _state.value = _state.value.copy(
            wifiConnected = connected,
            usbDebuggingEnabled = usbOn,
        )
        if (!connected) {
            networkReconnectJob?.cancel()
            networkReconnectJob = scope.launch {
                if (hub.connected.value) {
                    delay(550L)
                    val stillAlive = runCatching { hub.ping() }.getOrDefault(false)
                    if (stillAlive) {
                        updateState(
                            busy = false,
                            msg = "已脱离 Wi-Fi 持续在线 · 关 Wi-Fi / 切移动网络不断连",
                            error = false,
                        )
                        delay(2_200L)
                        if (!runCatching { hub.ping() }.getOrDefault(false) && _state.value.paired) {
                            healWhenWifiOff()
                        }
                    } else if (_state.value.paired) {
                        healWhenWifiOff()
                    }
                } else if (_state.value.paired) {
                    healWhenWifiOff()
                }
            }
        } else if (!prevWifi || !hub.connected.value) {
            networkReconnectJob?.cancel()
            networkReconnectJob = scope.launch {
                if (hub.connected.value) {
                    if (_state.value.paired) {
                        delay(900L)
                        restoreWirelessDebuggingToggleViaHelper()
                    }
                    updateState(
                        busy = false,
                        msg = "Wi-Fi 已恢复 · 后台虚拟手机与无线调试保持在线",
                        error = false,
                    )
                } else if (_state.value.paired && !pairingInFlight.get()) {
                    delay(1_200L)
                    if (!hub.connected.value && isWifiConnected()) {
                        val ok = connectAndLaunchHelper(silent = true)
                        if (!ok && !hub.connected.value && isWifiConnected()) {
                            delay(3_200L)
                            if (!hub.connected.value && isWifiConnected()) {
                                connectAndLaunchHelper(silent = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun healWhenWifiOff() {
        if (hub.connected.value || !_state.value.paired) return
        var ok = connectHarmonyNoPairing(manualPort = 5555, silent = true)
        if (!ok && !hub.connected.value) {
            delay(1_100L)
            if (!hub.connected.value && !isWifiConnected()) {
                ok = connectHarmonyNoPairing(manualPort = 5555, silent = true)
            }
        }
        val usbOn = isUsbDebuggingEnabled()
        _state.value = _state.value.copy(usbDebuggingEnabled = usbOn)
        if (ok && hub.connected.value) {
            updateState(
                busy = false,
                msg = "已通过本机 5555 回环秒级续连 · 脱离 Wi-Fi 持续在线",
                error = false,
            )
        } else {
            val hint = if (!usbOn) {
                "系统未开启「USB 调试」，关 Wi-Fi 时系统停用了 adbd：连回 Wi-Fi 将自动重连，建议在开发者选项打开「USB 调试」即可彻底防断连"
            } else {
                "Wi-Fi 已关闭 · 重新连接 Wi-Fi 后将自动秒连无线调试（主屏任务可正常使用）"
            }
            updateState(busy = false, msg = hint, error = false)
        }
    }

    /** Restores Android's `adb_wifi_enabled=1` via `uid=2000` shell when Wi-Fi returns so wireless debugging stays on. */
    fun restoreWirelessDebuggingToggleViaHelper(): Boolean {
        if (!hub.connected.value || !_state.value.paired || !isWifiConnected()) return false
        val current = runCatching {
            hub.runShellCommand("settings get global adb_wifi_enabled")?.second?.trim()
        }.getOrNull()
        if (current == "1") return true
        val res = runCatching { hub.runShellCommand("settings put global adb_wifi_enabled 1") }.getOrNull()
        val ok = res?.first == 0
        if (ok) {
            Log.i(TAG, "Restored global adb_wifi_enabled=1 via uid=2000 shell helper after Wi-Fi reconnect")
        }
        return ok
    }

    @Volatile
    private var identitySource: AdbIdentitySource? = null

    private val exporter = KeyingMaterialExporter { socket, label, length ->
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

    private val serviceFinder = AdbServiceFinder { serviceType, timeoutMs ->
        findLocalPorts(serviceType, timeoutMs)
    }

    /**
     * Starts 100% fully automatic zero-switch pairing watch (5 min window):
     *  - Activates live Accessibility auto-reader for the Settings pairing dialog
     *  - Holds ONE persistent mDNS `_adb-tls-pairing._tcp` discovery listener (zero 450ms thrashing!)
     *  - Posts a high-priority ongoing notification with `RemoteInput` backup (no app switch needed!)
     *  - Opens system Wireless Debugging settings (or About Phone if Developer Options is still off)
     */
    fun startAutoPairingAndOpenSettings(context: Context) {
        refreshEnvironmentStatus()
        beginAutoPairingWatch()
        openWirelessDebuggingSettings(context)
    }

    fun beginAutoPairingWatch() {
        refreshEnvironmentStatus()
        triedAutoCodes.clear()
        cachedLivePairingPort = null
        cachedLivePairingHost = null
        pendingAutoCode = null
        pendingAutoHost = null
        pendingAutoCodeAtMs = 0L
        autoWatchJob?.cancel()
        val devOn = isDeveloperOptionsEnabled()
        val wifiOn = isWifiConnected()
        val localNetOk = SolAndroid17Compat.hasLocalNetworkPermission(app)
        val startMsg = when {
            !localNetOk -> LOCAL_NETWORK_PERMISSION_HINT
            !wifiOn -> "请先连接 Wi-Fi，再打开系统「无线调试」点「使用配对码配对设备」即可自动配对"
            !devOn -> "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，再开启「无线调试」自动配对"
            else -> "全自动配对已就绪：进入「无线调试」点「使用配对码配对设备」即可自动读码完成（也可直接在顶部通知栏输入）"
        }
        _state.value = _state.value.copy(
            autoWatching = true,
            devOptionsEnabled = devOn,
            wifiConnected = wifiOn,
            isError = !localNetOk,
            statusMessage = startMsg,
        )
        postPairingNotification(
            mode = NotifyMode.WAITING,
            port = null,
            detail = if (!localNetOk) {
                "$LOCAL_NETWORK_PERMISSION_HINT（仍支持无障碍读屏直连或手动输入端口）"
            } else {
                "点开「使用配对码配对设备」后将自动读码配对；也可点下方直接输入 6 位码（无需切后台）"
            },
        )

        autoWatchJob = scope.launch {
            val deadline = System.currentTimeMillis() + AUTO_WATCH_WINDOW_MS
            val mgr = nsd
            val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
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
                while (System.currentTimeMillis() < deadline && !hub.connected.value) {
                    if (discoveryActive.get() && mgr != null) {
                        val rem = (deadline - System.currentTimeMillis()).coerceAtMost(4_000L).coerceAtLeast(1L)
                        val info = withTimeoutOrNull(rem) { found.receiveCatching().getOrNull() }
                        if (info != null) {
                            val ep = runCatching { resolveLocalEndpoint(mgr, info) }.getOrNull()
                            if (ep != null) {
                                onLivePairingEndpointDiscovered(ep.port, ep.host)
                            }
                        } else if (found.isClosedForReceive) {
                            discoveryActive.set(false)
                        }
                    } else {
                        // Fallback slow poll only if persistent NSD registration failed AND local network permission is granted
                        if (SolAndroid17Compat.hasLocalNetworkPermission(app)) {
                            val ep = runCatching { findLocalEndpoints(AdbServiceTypes.PAIRING, 2_500L).firstOrNull() }.getOrNull()
                            if (ep != null) {
                                onLivePairingEndpointDiscovered(ep.port, ep.host)
                            }
                        }
                        delay(1_800L)
                    }
                }
            } finally {
                if (mgr != null && discoveryActive.compareAndSet(true, false)) {
                    runCatching { mgr.stopServiceDiscovery(listener) }
                }
                _state.value = _state.value.copy(autoWatching = false)
                if (!hub.connected.value) {
                    cancelPairingNotification()
                }
            }
        }
    }

    private fun onLivePairingEndpointDiscovered(port: Int, host: String?) {
        val changed = port != cachedLivePairingPort || (host != null && host != cachedLivePairingHost)
        cachedLivePairingPort = port
        if (!host.isNullOrBlank()) cachedLivePairingHost = host
        if (changed) {
            _state.value = _state.value.copy(discoveredPairingPort = port)
            if (!pairingInFlight.get()) {
                postPairingNotification(
                    mode = NotifyMode.FOUND_PORT,
                    port = port,
                    detail = "已发现配对端口 $port！无障碍将自动读取配对码，或直接点下方输入 6 位数字",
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
            launchAutoPair(pending, listOf(port), preferredHost)
        }
    }

    fun stopAutoPairingWatch() {
        autoWatchJob?.cancel()
        autoWatchJob = null
        pendingAutoCode = null
        pendingAutoHost = null
        _state.value = _state.value.copy(autoWatching = false)
        cancelPairingNotification()
    }

    /**
     * Called live by [ai.sol.next.os.SolOsAccessibilityService] whenever a System Settings window updates.
     * Automatically detects the 6-digit pairing code + IP:port right on screen and pairs with ZERO user typing!
     *
     * @return `true` if a 6-digit pairing code was recognized in [texts].
     */
    fun onSettingsWindowTexts(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        if (hub.connected.value) return false
        if (pairingInFlight.get()) return false
        // Auto-pair whenever auto-watch is active OR device is not yet paired!
        val shouldWatch = _state.value.autoWatching || !_state.value.paired
        if (!shouldWatch) return false

        val reading = extractPairingScreen(texts)
        val code = reading.code ?: return false
        if (code in triedAutoCodes) return true

        val candidatePorts = buildList {
            reading.port?.let(::add)
            addAll(reading.candidatePorts)
            cachedLivePairingPort?.let(::add)
        }.distinct()
        val preferredHost = reading.host ?: cachedLivePairingHost

        if (candidatePorts.isEmpty()) {
            // Do NOT drop the code if the pairing dialog hasn't revealed the port yet or mDNS is still resolving!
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
                    onLivePairingEndpointDiscovered(first.port, first.host ?: preferredHost)
                }
            }
            return true
        }

        launchAutoPair(code, candidatePorts, preferredHost)
        return true
    }

    private fun launchAutoPair(code: String, candidatePorts: List<Int>, preferredHost: String?) {
        if (code in triedAutoCodes) return
        if (!pairingInFlight.compareAndSet(false, true)) return
        synchronized(triedAutoCodes) {
            if (triedAutoCodes.size >= MAX_TRIED_AUTO_CODES) {
                triedAutoCodes.iterator().let { it.next(); it.remove() }
            }
            triedAutoCodes += code
        }
        val primaryPort = candidatePorts.firstOrNull()
        Log.i(TAG, "Auto-detected Wireless Debugging pairing code (ports=$candidatePorts, host=$preferredHost); pairing automatically!")

        scope.launch {
            try {
                postPairingNotification(
                    mode = NotifyMode.WORKING,
                    port = primaryPort,
                    detail = "已自动读取配对码，正在秒级配对端口 ${primaryPort ?: ""} 并启动后台 Shell 助手…",
                )
                val ok = pairAndStartInternal(
                    cleanCode = code,
                    manualPairingPort = primaryPort,
                    extraPairingPorts = candidatePorts.drop(1),
                    preferredHost = preferredHost,
                    manualConnectPort = null,
                    fromNotificationOrAuto = true,
                )
                if (ok) {
                    stopAutoPairingWatch()
                    postPairingNotification(
                        mode = NotifyMode.DONE,
                        port = null,
                        detail = "无线调试已全自动配对成功！后台虚拟屏与 AI 高清通话助手已在线，可直接返回 Sol Next。",
                    )
                } else {
                    // Allow retrying the same code if only port discovery was momentarily busy (not wrong code!)
                    if ("配对码不正确" !in _state.value.statusMessage) {
                        triedAutoCodes.remove(code)
                    }
                    postPairingNotification(
                        mode = NotifyMode.WAITING,
                        port = primaryPort,
                        detail = _state.value.statusMessage,
                    )
                }
            } finally {
                pairingInFlight.set(false)
            }
        }
    }

    /** Called directly from [SolPairingCodeReceiver] when user replies in the notification shade (no app switch!). */
    suspend fun handleNotificationCode(rawCode: String, portHint: Int?) {
        val cleanCode = rawCode.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            postPairingNotification(
                mode = NotifyMode.WAITING,
                port = portHint ?: cachedLivePairingPort,
                detail = "请输入正确的 6 位数字配对码（刚才输入了 ${cleanCode.length} 位）",
            )
            return
        }
        if (!pairingInFlight.compareAndSet(false, true)) return
        try {
            val effectivePort = portHint ?: cachedLivePairingPort
            postPairingNotification(
                mode = NotifyMode.WORKING,
                port = effectivePort,
                detail = "正在使用通知栏输入的配对码连接无线调试并启动后台 Shell 助手…",
            )
            val ok = pairAndStartInternal(
                cleanCode = cleanCode,
                manualPairingPort = effectivePort,
                extraPairingPorts = emptyList(),
                preferredHost = cachedLivePairingHost,
                manualConnectPort = null,
                fromNotificationOrAuto = true,
            )
            if (ok) {
                stopAutoPairingWatch()
                postPairingNotification(
                    mode = NotifyMode.DONE,
                    port = null,
                    detail = "无线调试配对并启动成功！后台虚拟屏与 AI 高清通话助手已在线。",
                )
            } else {
                postPairingNotification(
                    mode = NotifyMode.WAITING,
                    port = effectivePort,
                    detail = _state.value.statusMessage,
                )
            }
        } finally {
            pairingInFlight.set(false)
        }
    }

    /** Opens Android's Wireless Debugging / Developer Options (or About Phone when Developer Options is off). */
    fun openWirelessDebuggingSettings(context: Context) {
        val devOn = isDeveloperOptionsEnabled()
        if (!devOn) {
            _state.value = _state.value.copy(
                devOptionsEnabled = false,
                statusMessage = "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，返回后再点此进入「无线调试」",
                isError = false,
            )
            val aboutCandidates = listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            for (i in aboutCandidates) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching {
                    if (i.resolveActivity(context.packageManager) != null) {
                        context.startActivity(i)
                        true
                    } else false
                }.getOrDefault(false)
                if (ok) return
            }
            return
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
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching {
                if (i.resolveActivity(context.packageManager) != null) {
                    context.startActivity(i)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (ok) return
        }
    }

    /** Actively scan mDNS for pairing & connect ports. */
    suspend fun discoverPorts(): Pair<Int?, Int?> = withContext(Dispatchers.IO) {
        val localNetOk = SolAndroid17Compat.hasLocalNetworkPermission(app)
        val pairPort = if (localNetOk) {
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
        val cleanCode = pairingCode.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            updateState(busy = false, msg = "请输入无线调试页面显示的 6 位数字配对码", error = true)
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
                fromNotificationOrAuto = false,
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
        fromNotificationOrAuto: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        updateState(busy = true, msg = "正在连接本机无线调试配对端口…", error = false)
        try {
            val id = identities().forPairing()
            val pairing = AdbPairing(AdbTls(id, exporter))
            var pairedOk = false
            var lastErr: Throwable? = null
            var wrongCodeDetected = false

            val candidateHosts = buildCandidateHosts(preferredHost)
            val initialPorts = LinkedHashSet<Int>().apply {
                manualPairingPort?.takeIf { it in 1..65535 }?.let(::add)
                extraPairingPorts.filter { it in 1..65535 }.forEach(::add)
            }
            val triedPorts = LinkedHashSet<Int>()

            suspend fun tryPairPort(port: Int, hostOverride: String? = null): Boolean {
                triedPorts += port
                val hosts = if (!hostOverride.isNullOrBlank() && hostOverride !in candidateHosts) {
                    candidateHosts + hostOverride
                } else {
                    candidateHosts
                }
                for (host in hosts) {
                    updateState(busy = true, msg = "正在通过 TLS 1.3 + SPAKE2 配对 $host:$port…", error = false)
                    try {
                        pairing.pair(host, port, cleanCode, timeoutMs = 6_500)
                        return true
                    } catch (e: AdbPairingException) {
                        lastErr = e
                        if (e.reason == AdbPairingException.Reason.WRONG_CODE) {
                            wrongCodeDetected = true
                            return false
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        lastErr = e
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
                if (wrongCodeDetected) break
            }

            // Fallback: discover live mDNS `_adb-tls-pairing._tcp` endpoints if direct port wasn't provided or failed
            if (!pairedOk && !wrongCodeDetected) {
                val discovered = findLocalEndpoints(AdbServiceTypes.PAIRING, 3_500L)
                    .filter { it.port !in triedPorts }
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
                    if (wrongCodeDetected) break
                }
            }

            if (!pairedOk) {
                val hint = when {
                    wrongCodeDetected || (lastErr as? AdbPairingException)?.reason == AdbPairingException.Reason.WRONG_CODE ->
                        "配对码不正确或已刷新，请核对最新 6 位数字"
                    else -> "无线调试配对失败：${lastErr?.message ?: "请保持系统配对码弹窗打开并确认已连 Wi-Fi 后重试"}"
                }
                updateState(busy = false, msg = hint, error = true)
                return@withContext false
            }

            prefs.edit().putBoolean(KEY_PAIRED, true).apply()
            _state.value = _state.value.copy(paired = true)
            updateState(busy = true, msg = "配对成功！正在自动通过无线调试启动后台 Shell 助手…", error = false)
            // Brief settle for adbd to authorize the newly paired RSA key; retry once if TLS port is still restarting!
            delay(400L)
            if (connectAndLaunchHelper(manualConnectPort = manualConnectPort, silent = false)) {
                return@withContext true
            }
            updateState(busy = true, msg = "配对已生效，正在等待系统无线调试端口刷新并重连…", error = false)
            delay(950L)
            connectAndLaunchHelper(manualConnectPort = manualConnectPort, silent = false)
        } catch (e: CancellationException) {
            updateState(busy = false, msg = "已取消配对", error = false)
            throw e
        } catch (e: Throwable) {
            updateState(busy = false, msg = "配对异常：${e.message ?: e.javaClass.simpleName}", error = true)
            false
        }
    }

    private fun buildCandidateHosts(preferredHost: String? = null): List<String> = buildList {
        add("127.0.0.1")
        preferredHost?.trim()?.takeIf { isValidIpv4(it) && it != "127.0.0.1" }?.let(::add)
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
    ): Boolean = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            connectAndLaunchHelperUnlocked(manualConnectPort = manualConnectPort, silent = silent)
        }
    }

    private suspend fun connectAndLaunchHelperUnlocked(
        manualConnectPort: Int?,
        silent: Boolean,
    ): Boolean {
        if (hub.connected.value) {
            if (!silent) updateState(busy = false, msg = "后台虚拟手机助手已在线", error = false)
            return true
        }
        // Fast Wi-Fi-OFF path: skip 5s Wi-Fi mDNS timeout and reconnect directly via local loopback 127.0.0.1:5555!
        val wifiOnNow = isWifiConnected()
        _state.value = _state.value.copy(wifiConnected = wifiOnNow)
        if (!wifiOnNow) {
            if (connectHarmonyNoPairingUnlocked(manualPort = manualConnectPort, silent = true)) {
                updateState(busy = false, msg = "已通过本机回环直连 · 脱离 Wi-Fi 持续在线", error = false)
                return true
            }
            if (!silent) {
                updateState(
                    busy = false,
                    msg = "当前 Wi-Fi 已关闭：连回 Wi-Fi 后将自动秒连无线调试并开启防断连保护",
                    error = false,
                )
            }
            return false
        }
        if (!silent) updateState(busy = true, msg = "正在发现本机无线调试连接端口…", error = false)
        return try {
            script.refreshNow()

            val id: AdbIdentity = runCatching { identities().forConnect() }.getOrElse {
                if (!silent) updateState(busy = false, msg = "尚未完成无线调试配对，请点击「一键全自动配对」", error = true)
                return false
            }
            val tls = AdbTls(id, exporter)
            val candidateHosts = buildCandidateHosts(cachedLivePairingHost)

            suspend fun openTlsConnection(mdnsMs: Long, allowScan: Boolean): AdbConnection {
                val connector = AdbConnectPort(
                    property = { readSysPropTlsPort() },
                    finder = serviceFinder,
                    cache = portCache,
                    mdnsTimeoutMs = mdnsMs,
                    scan = if (allowScan) LocalPortScan(NioPortScanner(), { candidateHosts }) else null,
                    manual = { manualConnectPort?.takeIf { it in 1..65535 } },
                    scanning = { scanning ->
                        if (scanning && !silent) {
                            updateState(busy = true, msg = "正在安全扫描本机无线调试端口…", error = false)
                        }
                    },
                )
                return connector.connect { host, port ->
                    var lastOpenErr: Throwable? = null
                    val openHosts = if (host == "127.0.0.1") candidateHosts else listOf(host) + candidateHosts
                    var opened: AdbConnection? = null
                    for (h in openHosts.distinct()) {
                        try {
                            opened = AdbConnection.open(h, port, tls, timeoutMs = 5_500, identity = id)
                            break
                        } catch (e: AdbConnectionException) {
                            lastOpenErr = e
                            if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) throw e
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            lastOpenErr = e
                        }
                    }
                    opened ?: throw (lastOpenErr ?: IllegalStateException("无法连接无线调试端口 $port"))
                }
            }

            var conn: AdbConnection = try {
                openTlsConnection(
                    mdnsMs = if (silent) 1_800L else 3_400L,
                    allowScan = !silent,
                )
            } catch (e: AdbConnectionException) {
                // On OEM ROMs where mDNS silently misses after Wi-Fi return, give silent reconnect ONE bounded port-scan chance!
                if (silent && e.reason != AdbConnectionException.Reason.UNAUTHORIZED) {
                    openTlsConnection(mdnsMs = 600L, allowScan = true)
                } else {
                    throw e
                }
            }

            // Anti-Wi-Fi-Drop Persistence (2-Layer Kernel/AOSP Protection — BEFORE launching SolBgHelperMain!):
            //
            // Root Cause #1 (AOSP AdbService.stopAdbd):
            //   When Wi-Fi turns OFF, AdbDebuggingManager flips `adb_wifi_enabled` -> 0.
            //   AdbService.stopAdbd() then runs `if (!mIsAdbUsbEnabled && !mIsAdbWifiEnabled) ctl.stop=adbd`,
            //   and `init` executes `KillProcessGroup(adbd)` on `/sys/fs/cgroup/system/uid_0/pid_<adbd>`,
            //   instantly SIGKILL-ing BOTH `SolBgHelperMain` AND TCP `:5555`!
            //   Locking `adb_enabled=1` via `uid=2000` (which holds WRITE_SECURE_SETTINGS) BEFORE starting the
            //   helper sets `mIsAdbUsbEnabled=true` so Wi-Fi OFF NEVER stops `adbd` or kills the helper cgroup!
            //
            // Root Cause #2 (SELinux `adbd_config_prop`):
            //   `untrusted_app` CANNOT read `service.adb.tcp.port` via SystemProperties. Query it via `uid=2000`
            //   shell so we arm `tcpip:5555` ONLY ONCE (never cycling `adbd` unnecessarily on reconnects!).
            var adbEnabledNow = if (isUsbDebuggingEnabled()) "1" else "0"
            var tcpPortNow: Int? = readSysPropLegacyTcpPort()
            val preflightOut = runCatching {
                conn.exec(
                    "printf 'ADB=%s\\nTCP=%s\\n' " +
                        "\"\$(settings get global adb_enabled 2>/dev/null)\" " +
                        "\"\$(getprop service.adb.tcp.port 2>/dev/null)\"; " +
                        "settings put global adb_allowed_connection_time 0 >/dev/null 2>&1; " +
                        "settings put global settings_enable_monitor_phantom_procs false >/dev/null 2>&1; " +
                        "device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1",
                ).use { it.readText() }
            }.getOrDefault("")
            preflightOut.lineSequence().forEach { line ->
                when {
                    line.startsWith("ADB=") -> adbEnabledNow = line.removePrefix("ADB=").trim()
                    line.startsWith("TCP=") -> line.removePrefix("TCP=").trim().toIntOrNull()?.takeIf { it in 1..65535 }?.let { tcpPortNow = it }
                }
            }

            if (adbEnabledNow != "1") {
                if (!silent) updateState(busy = true, msg = "正在开启 Wi-Fi 关闭不断连保护（锁定底层 adbd 防杀）…", error = false)
                val enableOut = runCatching {
                    conn.exec("settings put global adb_enabled 1 2>/dev/null; settings get global adb_enabled 2>/dev/null")
                        .use { it.readText().trim() }
                }.getOrDefault("")
                if (enableOut.endsWith("1") || isUsbDebuggingEnabled()) {
                    adbEnabledNow = "1"
                    Log.i(TAG, "Armed global adb_enabled=1 before helper launch so Wi-Fi OFF never calls ctl.stop=adbd")
                    // UsbDeviceManager may momentarily cycle sys.usb.config (`none -> adb`) when adb_enabled flips 0 -> 1.
                    // Wait briefly and verify our ADB connection survived; reconnect if adbd cycled!
                    delay(650L)
                    val stillAlive = runCatching {
                        conn.exec("echo SOL_OK").use { it.readText().contains("SOL_OK") }
                    }.getOrDefault(false)
                    if (!stillAlive) {
                        runCatching { conn.close() }
                        prefs.edit().remove(KEY_LAST_PORT).apply()
                        delay(450L)
                        conn = runCatching {
                            openTlsConnection(mdnsMs = 2_400L, allowScan = true)
                        }.getOrElse {
                            delay(700L)
                            openTlsConnection(mdnsMs = 2_800L, allowScan = true)
                        }
                    }
                } else {
                    Log.w(TAG, "OEM blocked uid=2000 settings put global adb_enabled 1 (out='$enableOut')")
                }
            }

            val alreadyTcpArmed = tcpPortNow != null || probeLocalTcpPort(5555)
            var tcpArmed = alreadyTcpArmed
            val tcpCooldownUntil = prefs.getLong(KEY_TCPIP_COOLDOWN_UNTIL, 0L)
            val tcpAllowedNow = System.currentTimeMillis() >= tcpCooldownUntil
            if (!alreadyTcpArmed && tcpAllowedNow) {
                val armed = runCatching {
                    val reply = conn.open("tcpip:5555").use { it.readText() }
                    reply.contains("5555") || reply.contains("restarting", ignoreCase = true)
                }.getOrDefault(false)
                if (armed) {
                    runCatching { conn.close() }
                    // Restarting adbd assigns a fresh ephemeral TLS port; clear stale cache before reconnecting!
                    prefs.edit().remove(KEY_LAST_PORT).apply()
                    if (!silent) updateState(busy = true, msg = "正在开启本机回环 5555 通道（关 Wi-Fi 也能秒连）…", error = false)
                    delay(900L)
                    val reconnected: AdbConnection? =
                        // 1. Fast path (~20ms): direct loopback 127.0.0.1:5555 if paired RSA key is already trusted
                        runCatching {
                            AdbConnection.openLegacyTcp("127.0.0.1", 5555, id, timeoutMs = 1_800, userPromptTimeoutMs = 1_800)
                        }.getOrNull()
                            // 2. TLS mDNS / port-scan path (zero popup, already TLS paired!)
                            ?: runCatching {
                                openTlsConnection(mdnsMs = 2_400L, allowScan = false)
                            }.getOrNull()
                            ?: runCatching {
                                delay(600L)
                                openTlsConnection(mdnsMs = 2_800L, allowScan = true)
                            }.getOrNull()
                    if (reconnected != null) {
                        conn = reconnected
                        tcpArmed = true
                        prefs.edit().remove(KEY_TCPIP_COOLDOWN_UNTIL).apply()
                    } else {
                        prefs.edit().putLong(KEY_TCPIP_COOLDOWN_UNTIL, System.currentTimeMillis() + TCPIP_COOLDOWN_MS).apply()
                        conn = openTlsConnection(mdnsMs = 2_800L, allowScan = true)
                    }
                }
            }

            conn.use { adb ->
                val cmd = "sh '${script.scriptPath().replace("'", "'\\''")}'"
                if (!silent) updateState(busy = true, msg = "无线调试已连通，正在拉起后台虚拟手机助手…", error = false)
                adb.exec(cmd).use { stream ->
                    runCatching { stream.readText() }
                }
            }

            val deadline = System.currentTimeMillis() + 4_500L
            while (!hub.connected.value && System.currentTimeMillis() < deadline) {
                delay(120L)
            }
            val ok = hub.connected.value
            val usbOnAfter = adbEnabledNow == "1" || isUsbDebuggingEnabled()
            _state.value = _state.value.copy(usbDebuggingEnabled = usbOnAfter)
            if (ok) {
                prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                _state.value = _state.value.copy(paired = true, autoWatching = false)
                val finalTcpArmed = tcpArmed || probeLocalTcpPort(5555)
                val readyMsg = when {
                    usbOnAfter && finalTcpArmed ->
                        "无线调试已直连 · 已开启 Wi-Fi 关闭不断连保护（关闭 Wi-Fi / 切 5G 均持续在线）"
                    usbOnAfter ->
                        "无线调试已直连 · 关闭 Wi-Fi 不会断连（已锁定底层防断连）"
                    else ->
                        "无线调试已直连 · 提示：请在开发者选项顺手打开「USB 调试」，可彻底防止关 Wi-Fi 时系统停用 adbd"
                }
                updateState(busy = false, msg = readyMsg, error = false)
            } else if (!silent) {
                updateState(busy = false, msg = "已执行启动脚本，等待助手回连中…请稍候或点击「检测助手」", error = false)
            }
            ok
        } catch (e: CancellationException) {
            if (!silent) updateState(busy = false, msg = "已取消连接", error = false)
            throw e
        } catch (e: AdbConnectionException) {
            // HarmonyOS / EMUI Zero-Pairing Fallback: automatically try classic TCP 5555 RSA AUTH before giving up!
            if (connectHarmonyNoPairingUnlocked(manualPort = manualConnectPort, silent = true)) {
                return true
            }
            val msg = when (e.reason) {
                AdbConnectionException.Reason.UNAUTHORIZED -> {
                    prefs.edit().putBoolean(KEY_PAIRED, false).apply()
                    _state.value = _state.value.copy(paired = false)
                    "无线调试授权已失效，请点击「一键全自动配对」重新配对一次"
                }
                else -> when {
                    !SolAndroid17Compat.hasLocalNetworkPermission(app) -> LOCAL_NETWORK_PERMISSION_HINT
                    ai.sol.next.os.SolRomAdapter.detect().isHarmonyOs ->
                        "当前鸿蒙未检测到 ADB TCP 端口：可直接点击下方「免无线调试开启本地虚拟屏」即刻享受满血版！"
                    else ->
                        "未检测到无线调试端口：请确认系统「无线调试」开关已打开（需连接 Wi-Fi）"
                }
            }
            if (!silent) updateState(busy = false, msg = msg, error = true)
            false
        } catch (e: Throwable) {
            if (!silent) updateState(busy = false, msg = "无线连接失败：${e.message ?: e.javaClass.simpleName}", error = true)
            false
        }
    }

    /**
     * 鸿蒙 HarmonyOS / EMUI 免配对码直连（无需 6 位无线调试配对码！）：
     * 直接探测 `service.adb.tcp.port` 与本机 `127.0.0.1:5555`（及 `5556/5557`），走经典 ADB RSA AUTH 握手。
     * 首次连接时鸿蒙会弹出系统标准「是否允许 USB 调试？」，点「始终允许」即可永久直连！
     */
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
        if (hub.connected.value) {
            if (!silent) updateState(busy = false, msg = "后台虚拟手机助手已在线", error = false)
            return true
        }
        if (!silent) updateState(busy = true, msg = "正在进行鸿蒙免配对码 TCP 5555 直连探测…", error = false)
        return try {
            script.refreshNow()
            val id = runCatching { identities().forConnect() }.getOrElse { identities().forPairing() }
            val candidatePorts = LinkedHashSet<Int>().apply {
                manualPort?.takeIf { it in 1..65535 }?.let { add(it) }
                readSysPropLegacyTcpPort()?.let { add(it) }
                add(5555)
                add(5556)
                add(5557)
                portCache.load()?.let { add(it) }
            }
            var connectedPort: Int? = null
            var lastErr: Throwable? = null
            val promptTimeout = if (silent) 2_000 else 25_000
            for (p in candidatePorts) {
                try {
                    if (!silent) updateState(busy = true, msg = "正在免配对码握手 127.0.0.1:$p（如系统弹出授权框请点「始终允许」）…", error = false)
                    AdbConnection.openLegacyTcp("127.0.0.1", p, id, timeoutMs = 2_000, userPromptTimeoutMs = promptTimeout).use { adb ->
                        val cmd = "sh '${script.scriptPath().replace("'", "'\\''")}'"
                        adb.exec(cmd).use { stream -> runCatching { stream.readText() } }
                    }
                    connectedPort = p
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
            if (connectedPort == null) {
                if (!silent) {
                    updateState(
                        busy = false,
                        msg = "未检测到本机 5555 调试端口（${lastErr?.message ?: "未开启 tcpip 5555"}）。无需电脑！直接点「免无线调试开启本地虚拟屏」即可享受满血版！",
                        error = true,
                    )
                }
                return false
            }
            val deadline = System.currentTimeMillis() + 4_000L
            while (!hub.connected.value && System.currentTimeMillis() < deadline) {
                delay(120L)
            }
            val ok = hub.connected.value
            if (ok) {
                prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                _state.value = _state.value.copy(paired = true, autoWatching = false, discoveredConnectPort = connectedPort)
                updateState(busy = false, msg = "⚡ 鸿蒙免配对码直连成功（端口 $connectedPort）！后台虚拟手机已上线", error = false)
            } else if (!silent) {
                updateState(busy = false, msg = "已通过端口 $connectedPort 下发启动命令，等待助手回连…", error = false)
            }
            ok
        } catch (ce: CancellationException) {
            if (!silent) updateState(busy = false, msg = "已取消连接", error = false)
            throw ce
        } catch (t: Throwable) {
            if (!silent) updateState(busy = false, msg = "鸿蒙免配对码直连异常：${t.message ?: t.javaClass.simpleName}", error = true)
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

    fun forgetPairing() {
        stopAutoPairingWatch()
        networkReconnectJob?.cancel()
        networkReconnectJob = null
        helperRecoveryJob?.cancel()
        helperRecoveryJob = null
        val savedId = runCatching { identities().forConnect() }.getOrNull()
        runCatching { identities().forget() }
        prefs.edit()
            .remove(KEY_PAIRED)
            .remove(KEY_LAST_PORT)
            .remove(KEY_TCPIP_DISABLED)
            .remove(KEY_TCPIP_COOLDOWN_UNTIL)
            .apply()
        _state.value = WirelessUiState(
            paired = false,
            statusMessage = "已清除本机无线调试配对密钥并关闭本地 TCP 通道，可重新一键全自动配对",
        )
        scope.launch {
            // 1. Cleanly close lingering tcpip:5555 daemon back to USB-only mode if it was armed.
            if (savedId != null) {
                val tcpPort = readSysPropLegacyTcpPort() ?: if (probeLocalTcpPort(5555)) 5555 else null
                if (tcpPort != null) {
                    runCatching {
                        AdbConnection.openLegacyTcp(
                            host = "127.0.0.1",
                            port = tcpPort,
                            identity = savedId,
                            timeoutMs = 1_500,
                            userPromptTimeoutMs = 1_000,
                        ).use { adb ->
                            adb.open("usb:").use { it.readText() }
                        }
                        Log.i(TAG, "Disabled lingering tcpip:$tcpPort via adb usb: during forgetPairing")
                    }.onFailure { err ->
                        Log.w(TAG, "Could not disable tcpip:$tcpPort on forgetPairing: ${err.message}")
                    }
                }
            }
            // 2. Tear down active uid=2000 helper displays & revoke nonces so no daemon lingers.
            runCatching {
                if (hub.connected.value) {
                    hub.resetAndDisconnect()
                }
            }
            // 3. Atomically overwrite usb-start.sh so no stale nonce remains on disk.
            script.refreshNow()
        }
    }

    private enum class NotifyMode { WAITING, FOUND_PORT, WORKING, DONE }

    private fun ensurePairingChannel(): String {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Sol Next 无线调试全自动配对",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        return CHANNEL_ID
    }

    private fun postPairingNotification(mode: NotifyMode, port: Int?, detail: String) {
        runCatching {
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
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentIntent(openIntent)
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setContentText(detail)

            when (mode) {
                NotifyMode.WAITING, NotifyMode.FOUND_PORT -> {
                    val remoteInput = RemoteInput.Builder(KEY_NOTIFY_CODE)
                        .setLabel("输入 6 位配对码（无需切回 App）")
                        .setAllowFreeFormInput(true)
                        .build()
                    val replyIntent = Intent(app, SolPairingCodeReceiver::class.java).apply {
                        if (port != null) putExtra(EXTRA_NOTIFY_PORT, port)
                    }
                    val replyPi = PendingIntent.getBroadcast(
                        app,
                        11,
                        replyIntent,
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    val action = Notification.Action.Builder(null, "直接输入配对码", replyPi)
                        .addRemoteInput(remoteInput)
                        .setAllowGeneratedReplies(false)
                        .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        action.setAuthenticationRequired(false)
                    }
                    builder.setContentTitle(
                        if (mode == NotifyMode.FOUND_PORT) "已找到无线调试配对端口 ($port)" else "Sol Next 无线调试全自动配对中",
                    )
                        .setOngoing(true)
                        .setOnlyAlertOnce(mode == NotifyMode.WAITING)
                        .setTimeoutAfter(AUTO_WATCH_WINDOW_MS)
                        .addAction(action.build())
                }
                NotifyMode.WORKING -> {
                    builder.setContentTitle("正在全自动配对无线调试…")
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setProgress(0, 0, true)
                }
                NotifyMode.DONE -> {
                    builder.setContentTitle("✓ 无线调试已全自动配对成功")
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(false)
                        .setTimeoutAfter(12_000L)
                }
            }
            nm.notify(NOTIFY_ID, builder.build())
        }.onFailure { Log.w(TAG, "postPairingNotification failed: ${it.message}") }
    }

    private fun cancelPairingNotification() {
        runCatching { app.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID) }
    }

    private fun updateState(busy: Boolean, msg: String, error: Boolean) {
        _state.value = _state.value.copy(
            busy = busy,
            statusMessage = msg,
            isError = error,
        )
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
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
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
        private const val AUTO_WATCH_WINDOW_MS = 5L * 60_000L

        const val KEY_NOTIFY_CODE = "sol_pairing_code"
        const val EXTRA_NOTIFY_PORT = "sol_pairing_port"
        const val LOCAL_NETWORK_PERMISSION_HINT = "Android 17 需先授予「本地网络」权限以自动发现无线调试端口"

        private val CODE_6 = Regex("""\d{6}""")
        private val LABELED_CODE_6 = Regex("""(?:配对码|pairing\s*code)\D{0,10}(\d[\d\s\-]{4,8}\d)""", RegexOption.IGNORE_CASE)
        private val PAIRING_LABEL_HINT = Regex("""(?:配对码|配对设备|pairing\s*code|pair\s*with\s*device)""", RegexOption.IGNORE_CASE)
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

            val code = when {
                labeledCodes.size == 1 -> labeledCodes.first()
                labeledCodes.size > 1 -> null
                standaloneCodes.size == 1 -> standaloneCodes.first()
                else -> null
            }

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
