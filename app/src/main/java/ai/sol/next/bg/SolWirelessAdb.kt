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
import android.database.ContentObserver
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
        // null means this ROM hides the switch. An explicit false always blocks wireless startup.
        val wirelessEnabled: Boolean? = null,
        val wirelessSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        val statusMessage: String = "在系统无线调试中配对本机，连接独立虚拟屏。",
        val isError: Boolean = false,
        internal val helperOnline: Boolean = false,
        internal val recovering: Boolean = false,
    ) {
        internal val reconnectAction: Message get() = when {
            !wifiConnected -> Message.OPEN_WIFI
            wirelessEnabled == false -> Message.OPEN_WIRELESS
            else -> Message.RECONNECT
        }

        internal val pairingPrerequisite: Message? get() = when {
            !autoWatching -> null
            !wifiConnected -> Message.PAIR_NEEDS_WIFI
            wirelessEnabled == false -> Message.PAIR_NEEDS_WIRELESS
            else -> null
        }

        internal fun canRecover(online: Boolean, pairing: Boolean): Boolean =
            paired && reconnectAction == Message.RECONNECT && wirelessSupported &&
                !autoWatching && (!busy || recovering) && !pairing && !online

        // Keep existing UI entry points busy during backoff without blocking the worker itself.
        internal fun withRecovery(active: Boolean): WirelessUiState = when {
            active && !busy -> copy(busy = true, recovering = true, isError = false)
            !active && recovering -> copy(busy = false, recovering = false)
            else -> this
        }

        internal fun pairedStatus(online: Boolean = helperOnline): Message = when {
            online && (!wifiConnected || wirelessEnabled == false) -> Message.LOCAL_ONLINE
            online -> Message.DONE
            !wifiConnected -> Message.WAIT_WIFI
            wirelessEnabled == false -> Message.WAIT_WIRELESS
            else -> Message.PAIRED_OFFLINE
        }

        internal fun withNetwork(
            wifi: Boolean, enabled: Boolean?, online: Boolean, text: (Message) -> String,
        ): WirelessUiState {
            val next = copy(wifiConnected = wifi, wirelessEnabled = enabled,
                discoveredPairingPort = discoveredPairingPort.takeIf { wifi && enabled != false },
                discoveredConnectPort = discoveredConnectPort.takeIf { wifi && enabled != false })
            if (!paired || (busy && !recovering) || autoWatching) return next
            if (next == this && helperOnline == online) return this
            return next.copy(helperOnline = online, statusMessage = text(next.pairedStatus(online)), isError = false)
        }

        internal fun withHelperStatus(online: Boolean, sdk: Int, text: (Message) -> String): WirelessUiState {
            // The first false from StateFlow is not a disconnect. Keep any active setup guidance.
            if (!online && (!helperOnline || busy || autoWatching)) return copy(helperOnline = false)
            val message = when {
                paired -> pairedStatus(online)
                online -> Message.HELPER_ONLINE
                !WirelessPairingGuide.canPair(sdk) -> Message.NEEDS_ANDROID_12
                else -> Message.HELPER_OFFLINE
            }
            return copy(helperOnline = online, busy = false, recovering = false, statusMessage = text(message), isError = false)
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
    private val switchMonitorStarted = AtomicBoolean(false)
    private var pendingTransportRecovery = false
    private val connectMutex = Mutex()
    private val activeWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val triedAutoCodes = Collections.synchronizedSet(LinkedHashSet<String>())
    @Volatile
    private var autoWatchJob: Job? = null
    private val observerStarted = AtomicBoolean(false)
    private val monitorRetryPending = AtomicBoolean(false)
    private val zeroWifiReattachInFlight = AtomicBoolean(false)
    private val connectionSerial = AtomicLong()
    @Volatile private var pairingResultUntilMs = 0L
    @Volatile private var shouldAutoReturnToApp = false
    @Volatile private var lastSecurityYieldNoticeMs = 0L
    @Volatile private var masterSwitchAutoToggleArmedAtMs = 0L
    @Volatile private var masterSwitchAutoToggleTicket = 0L
    private val returnedFromSettings = AtomicBoolean(false)
    // Only the generation that actually completed pairing may request a passive retry.
    private var awaitServiceTicket: Long? = null
    private val recovery = WirelessRecovery(
        scope = scope,
        nowMs = SystemClock::elapsedRealtime,
        eligible = ::canRecover,
        connect = { current -> connectOnce(null, silent = true, current = current) },
        exhausted = ::onRecoveryExhausted,
        onActiveChanged = ::onRecoveryActiveChanged,
        serviceReady = ::wirelessServiceReady,
        canWait = ::canWaitForWirelessService,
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
        val wifi = isWifiConnected()
        val enabled = wirelessSetting()
        return WirelessUiState(
            paired = paired,
            devOptionsEnabled = isDeveloperOptionsEnabled(),
            usbDebuggingEnabled = isUsbDebuggingEnabled(),
            wifiConnected = wifi,
            wirelessEnabled = enabled,
            wirelessSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            statusMessage = when {
                paired && !wifi -> pairingText(Message.WAIT_WIFI)
                paired && enabled == false -> pairingText(Message.WAIT_WIRELESS)
                paired -> pairingText(Message.PAIRED_OFFLINE)
                needsUpgrade -> pairingText(Message.NEEDS_ANDROID_12)
                saved -> pairingText(Message.REVOKED)
                else -> tr("在系统无线调试中选择「使用配对码配对设备」，保持弹窗打开。", "In Wireless debugging, select Pair device with pairing code and keep the dialog open.")
            },
            isError = needsUpgrade || (saved && !paired),
        )
    }

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<WirelessUiState> = _state.asStateFlow()
    internal val adminReview = WirelessAdminReview()
    private val freshActivityPair = AtomicLong(0)
    internal val activityProfile = WirelessActivityProfile(
        WirelessActivityProfile.Mode.entries.firstOrNull { it.name == prefs.getString("activity_profile_v1", null) }
            ?: WirelessActivityProfile.Mode.AUTO,
    ) { prefs.edit().putString("activity_profile_v1", it.name).commit() }

    internal fun protectActivities(enabled: Boolean) {
        scope.launch { checkActivityProfile(enable = enabled) }
    }

    private fun checkActivityProfile(enable: Boolean? = null) {
        if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) return
        val shell = hub.currentShell()
        val status = hub.status.value
        fun authorized() = shell != null && hub.currentShell() === shell &&
            hub.status.value == status && status.connected && status.helperUid == 2000 &&
            hub.connected.value && _state.value.paired && keyFile.isFile && userUnlocked(app)
        if (!authorized()) {
            if (enable != null) activityProfile.reconcile(enable)
            return
        }
        val stamp = freshActivityPair.getAndSet(0)
        val fresh = stamp > 0 && SystemClock.elapsedRealtime() - stamp in 0L..300_000L
        activityProfile.reconcile(enable, fresh) { cmd ->
            if (authorized()) hub.runShellCommand(cmd) else null
        }
    }

    fun isDeveloperOptionsEnabled(): Boolean = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    }.getOrDefault(false)

    /** Read-only status. USB debugging is not a prerequisite for wireless pairing. */
    fun isUsbDebuggingEnabled(): Boolean = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    }.getOrDefault(false)

    fun isWifiConnected(): Boolean = runCatching {
        if (activeWifiNetworks.isNotEmpty()) return@runCatching true
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val active = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    private fun isActiveNetworkWifiExcluding(cm: ConnectivityManager, lostNetwork: Network): Boolean = runCatching {
        if (activeWifiNetworks.isNotEmpty()) return@runCatching true
        val active = cm.activeNetwork ?: return@runCatching false
        if (active == lostNetwork) return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    private fun wirelessSetting(): Boolean? = runCatching {
        when (Settings.Global.getInt(app.contentResolver, WIRELESS_SETTING, -1)) {
            0 -> false
            1 -> true
            else -> null
        }
    }.getOrNull()

    fun refreshEnvironmentStatus() {
        val devOn = isDeveloperOptionsEnabled()
        val usbOn = isUsbDebuggingEnabled()
        _state.update { it.copy(devOptionsEnabled = devOn, usbDebuggingEnabled = usbOn) }
        updateTransport(isWifiConnected(), requestIfUnchanged = false)
        if (shouldAttemptZeroWifiWakeup(hub.connected.value, _state.value.autoWatching, pairingInFlight.get())) {
            tryZeroWifiReattachAsync()
        }
    }

    private fun canRecover() = _state.value.canRecover(hub.connected.value, pairingInFlight.get()) &&
        userUnlocked(app) && SolAndroid17Compat.hasLocalNetworkPermission(app)

    private fun canWaitForWirelessService(): Boolean =
        keyFile.isFile && SolAndroid17Compat.hasLocalNetworkPermission(app) &&
            isWifiConnected() && wirelessSetting() != false

    private suspend fun wirelessServiceReady(allowDiscovery: Boolean): Boolean {
        if (readSysPropTlsPort() != null) return true
        return allowDiscovery && findLocalPorts(AdbServiceTypes.CONNECT, 1_200L).isNotEmpty()
    }

    private fun onRecoveryActiveChanged(active: Boolean) {
        _state.update { it.withRecovery(active) }
    }

    /** Re-enabling Wireless debugging on an already connected network has no network callback. */
    private fun ensureSwitchObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !switchMonitorStarted.compareAndSet(false, true)) return
        try {
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(WIRELESS_SETTING), false, object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        scope.launch { onNetworkChanged() }
                    }
                },
            )
        } catch (_: Exception) {
            switchMonitorStarted.set(false)
            Log.w(TAG, "Wireless setting not observable. Checking on resume and network changes.")
        }
    }

    private fun onRecoveryExhausted() {
        val hint = pairingText(Message.PAIRED_OFFLINE)
        _state.update { if (canRecover()) it.copy(statusMessage = hint, isError = true) else it }
    }

    /** Called after the first unlock, or when returning to the app. No settings
     * navigation or permission requests belong in this path. */
    internal fun resumeSavedMonitoring() {
        if (!_state.value.paired || !keyFile.isFile || !userUnlocked(app)) return
        ensureObservers()
        updateTransport(isWifiConnected())
    }

    private fun ensureObservers() {
        if (observerStarted.compareAndSet(false, true)) {
            // Status is published after the helper identity and binder are verified.
            scope.launch {
                hub.status.collect { status ->
                    if (status.connected && status.helperUid == 2000 && _state.value.paired) {
                        runCatching { checkActivityProfile() }
                    }
                }
            }
            scope.launch {
                hub.connected.collect { online ->
                    // The helper can arrive after the launch timeout (or independently via USB).
                    if (online && hub.connected.value) {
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
        ensureSwitchObserver()
        if (!monitorRetryPending.get()) ensureNetworkCallback()
    }

    fun startNetworkResilienceMonitor() {
        ensureObservers()
        onNetworkChanged()
        if (shouldAttemptZeroWifiWakeup(hub.connected.value, _state.value.autoWatching, pairingInFlight.get())) {
            tryZeroWifiReattachAsync()
        }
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
                    updateTransport(connected = true, changedNetwork = switched)
                }

                override fun onLost(network: Network) {
                    val removed = activeWifiNetworks.remove(network)
                    updateTransport(isActiveNetworkWifiExcluding(cm, network), changedNetwork = removed)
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
        refreshEnvironmentStatus()
        val fromSettings = returnedFromSettings.getAndSet(false)
        // A saved pairing does not have to wait for unrelated optional warm-up.
        if (observerStarted.get() || _state.value.paired && userUnlocked(app)) ensureObservers()
        if (hub.connected.value && markReady(watchGeneration.get())) return
        if (!observerStarted.get() && !fromSettings) return
        if (fromSettings) recovery.request(skipCooldown = true) else recovery.onForeground()
    }

    /** Reattach an already-running helper only. A Wi-Fi outage is not
     * authorization to start another debugging route or change system settings. */
    private fun tryZeroWifiReattachAsync() {
        if (!shouldAttemptZeroWifiWakeup(hub.connected.value, _state.value.autoWatching, pairingInFlight.get())) return
        if (!zeroWifiReattachInFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val generation = watchGeneration.get()
                if (hub.connected.value) {
                    _state.update { it.withNetwork(isWifiConnected(), wirelessSetting(), true, ::pairingText) }
                    synchronized(this@SolWirelessAdb) {
                        if (markReady(generation)) recovery.invalidate()
                    }
                    return@launch
                }
                if (hub.tryWakeHelperAndAwait(timeoutMs = 1_500L)) {
                    _state.update { it.withNetwork(isWifiConnected(), wirelessSetting(), hub.connected.value, ::pairingText) }
                    synchronized(this@SolWirelessAdb) {
                        if (markReady(generation)) recovery.invalidate()
                    }
                    return@launch
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.d(TAG, "Zero-Wi-Fi reattach skipped: ${t.message}")
            } finally {
                zeroWifiReattachInFlight.set(false)
            }
        }
    }

    fun onNetworkChanged() {
        updateTransport(isWifiConnected())
    }

    @Synchronized
    private fun updateTransport(
        connected: Boolean, changedNetwork: Boolean = false, requestIfUnchanged: Boolean = true,
    ) {
        val enabled = wirelessSetting()
        val before = _state.value
        val changed = changedNetwork || connected != before.wifiConnected || enabled != before.wirelessEnabled
        if (changed) recovery.invalidate()
        _state.update { previous ->
            previous.withNetwork(connected, enabled, hub.connected.value, ::pairingText)
        }
        val state = _state.value
        if (state.autoWatching && before.pairingPrerequisite != state.pairingPrerequisite) {
            if (state.pairingPrerequisite != null) {
                cachedLivePairingPort = null
                cachedLivePairingHost = null
                pendingAutoCode = null
                pendingAutoHost = null
            }
            if (!pairingInFlight.get()) {
                postPairingNotification(NotifyMode.WAITING, null, pairingText(Message.WAITING))
            }
        }
        // Don't miss a network that returns while an old manual attempt is unwinding.
        if (changed) pendingTransportRecovery = connected && enabled != false &&
            (_state.value.busy || pairingInFlight.get())
        if (requestIfUnchanged || changed && observerStarted.get()) recovery.request()
    }

    @Synchronized
    private fun resumePendingRecovery() {
        if (!pendingTransportRecovery || pairingInFlight.get() || _state.value.busy) return
        pendingTransportRecovery = false
        recovery.request()
    }

    @Synchronized
    private fun finishPairing() {
        pairingInFlight.set(false)
        val ticket = awaitServiceTicket
        awaitServiceTicket = null
        resumePendingRecovery()
        if (ticket != null && ticket == watchGeneration.get() && canRecover()) recovery.awaitService()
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

    private val pairingOverlay by lazy {
        SolWirelessPairingOverlay(
            app = app,
            scope = scope,
            onSubmitCode = { raw, portHint, gen -> handleNotificationCode(raw, portHint, gen) },
            onDismissRequested = { stopAutoPairingWatch() },
        )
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
        shouldAutoReturnToApp = true
        lastSecurityYieldNoticeMs = 0L
        val generation = watchGeneration.incrementAndGet()
        val armedAgeMs = SystemClock.elapsedRealtime() - masterSwitchAutoToggleArmedAtMs
        masterSwitchAutoToggleTicket = if (masterSwitchAutoToggleArmedAtMs > 0L && armedAgeMs in 0L..15_000L) generation else 0L
        masterSwitchAutoToggleArmedAtMs = 0L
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
            !localNetOk -> localNetworkPermissionHint()
            !wifiOn -> tr(
                "请先连接 Wi-Fi，再打开系统「无线调试」点「使用配对码配对设备」即可自动配对",
                "Connect to Wi-Fi first, then open Wireless debugging and tap Pair device with pairing code.",
            )
            !devOn -> tr(
                "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，再开启「无线调试」自动配对",
                "Tap Build number 7 times in About phone to enable Developer options, then enable Wireless debugging.",
            )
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
                localNetworkPermissionHint()
            } else {
                pairingText(Message.WAITING)
            },
        )
        val a11yReady = ai.sol.next.os.SolOsAccessibilityService.instance != null
        pairingOverlay.show(
            generation = generation,
            initialStatus = if (a11yReady) {
                tr(
                    "全自动配对已启动：正在自动定位「无线调试」并识别配对码（若弹出系统允许窗请点一次「允许」）",
                    "Auto-pairing started: opening Wireless debugging and reading the pairing code (tap Allow if prompted).",
                )
            } else {
                tr(
                    "请点系统「使用配对码配对设备」，点下方自动识别或直接输入 6 位码",
                    "Tap Pair device with pairing code in Settings, then auto-detect or enter the 6-digit code below.",
                )
            },
            port = null,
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
        if (_state.value.pairingPrerequisite != null) {
            // Some devices deliver service discovery before the switch observer, or omit it.
            updateTransport(isWifiConnected(), requestIfUnchanged = false)
            if (_state.value.pairingPrerequisite != null) return
        }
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
                pairingOverlay.update(
                    generation = generation,
                    status = tr(
                        "已自动发现配对端口 %d，可点「自动识别」或直接输入 6 位配对码",
                        "Pairing port %d found. Tap Auto-detect or enter the 6-digit code.",
                    ).replace("%d", port.toString()),
                    port = port,
                    busy = false,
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
        awaitServiceTicket = null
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
        masterSwitchAutoToggleTicket = 0L
        masterSwitchAutoToggleArmedAtMs = 0L
        if (!connecting) shouldAutoReturnToApp = false
        _state.update { it.copy(busy = connecting, autoWatching = false, discoveredPairingPort = null) }
        pairingOverlay.dismiss()
        if (!connecting) cancelPairingNotification()
    }

    /**
     * Explicit user opt-in from the "开启无线调试并配对" button: allows the bounded
     * Settings navigator to toggle Android's Wireless Debugging master switch ON for this
     * single pairing session only (expires after 15s if pairing never starts).
     */
    @Synchronized
    fun armMasterSwitchAutoToggleOnce() {
        masterSwitchAutoToggleArmedAtMs = SystemClock.elapsedRealtime()
    }

    internal fun isMasterSwitchAutoToggleAuthorized(generation: Long): Boolean =
        generation != 0L && generation == masterSwitchAutoToggleTicket && isWatching(generation)

    internal fun setPairingOverlayTemporarilyHidden(generation: Long, hidden: Boolean) {
        pairingOverlay.setTemporarilyHidden(generation, hidden)
    }

    internal fun updatePairingOverlayHint(generation: Long, message: String) {
        if (!isWatching(generation) || pairingInFlight.get()) return
        pairingOverlay.update(generation, message, cachedLivePairingPort, busy = false)
    }

    internal fun notifySecurityDialogYield(generation: Long) {
        if (!isWatching(generation) || pairingInFlight.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSecurityYieldNoticeMs < 4_000L) return
        lastSecurityYieldNoticeMs = now
        val hint = tr(
            "系统安全确认窗已弹出，请轻点一次「允许」，随后将全自动完成配对。",
            "System security dialog opened. Tap Allow once to finish pairing automatically.",
        )
        postPairingNotification(NotifyMode.WAITING, cachedLivePairingPort, hint, generation)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(app, hint, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Explicit user-initiated action (NEVER called silently in the background):
     * when the device already granted `WRITE_SECURE_SETTINGS` during initial setup and is on Wi-Fi,
     * toggles Android's Wireless Debugging switch ON directly and immediately reconnects the helper.
     * Returns `true` if the switch turned on (or helper connected), `false` if blocked by OEM policy.
     */
    suspend fun enableWirelessAndReconnectByUserAction(autoConnect: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        if (!isWifiConnected() || !SolPermissionBootstrap.hasWriteSecureSettingsPermission(app)) {
            return@withContext false
        }
        val wrote = runCatching {
            Settings.Global.putInt(app.contentResolver, WIRELESS_SETTING, 1)
        }.getOrDefault(false)
        if (!wrote) return@withContext false
        var enabledNow = false
        repeat(10) {
            if (wirelessSetting() == true) {
                enabledNow = true
                return@repeat
            }
            delay(250L)
        }
        refreshEnvironmentStatus()
        if (!enabledNow) return@withContext false
        if (autoConnect && _state.value.paired && !hub.connected.value) {
            connectAndLaunchHelper(silent = false)
        }
        true
    }

    internal enum class PairingScanOutcome {
        PAIRING_STARTED,
        WAITING_FOR_PORT,
        ALREADY_IN_PROGRESS,
        ALREADY_TRIED,
        NOT_FOUND,
    }

    internal fun isPairingOverlayVisible(): Boolean = pairingOverlay.isVisible()

    internal fun isPairingOverlayInputFocused(): Boolean = pairingOverlay.isInputFocused()

    private var pendingAutoDiscoverySeq: Long = 0L

    /** Accept only the system pairing dialog of the user's current on-device setup session. */
    @Synchronized
    internal fun onSettingsWindowTexts(generation: Long, texts: List<String>): Boolean {
        val outcome = onSettingsWindowTextsDetailed(generation, texts)
        return outcome == PairingScanOutcome.PAIRING_STARTED ||
            outcome == PairingScanOutcome.WAITING_FOR_PORT ||
            outcome == PairingScanOutcome.ALREADY_IN_PROGRESS ||
            outcome == PairingScanOutcome.ALREADY_TRIED
    }

    @Synchronized
    internal fun onSettingsWindowTextsDetailed(generation: Long, texts: List<String>): PairingScanOutcome {
        if (activePairingTicket() != generation || texts.none { PAIRING_LABEL_HINT.containsMatchIn(it) }) {
            return PairingScanOutcome.NOT_FOUND
        }
        val reading = extractPairingScreen(texts)
        val code = reading.code ?: return PairingScanOutcome.NOT_FOUND
        if (code in triedAutoCodes) return PairingScanOutcome.ALREADY_TRIED

        // The focused dialog describes this ticket. A delayed service callback may describe the previous one.
        val candidatePorts = listOfNotNull(reading.port ?: cachedLivePairingPort)
        val preferredHost = reading.host ?: cachedLivePairingHost

        if (candidatePorts.isEmpty()) {
            if (pendingAutoCode == code && SystemClock.elapsedRealtime() - pendingAutoCodeAtMs < 3_500L) {
                return PairingScanOutcome.WAITING_FOR_PORT
            }
            val attemptSeq = ++pendingAutoDiscoverySeq
            pendingAutoCode = code
            pendingAutoHost = preferredHost
            pendingAutoCodeAtMs = SystemClock.elapsedRealtime()
            _state.value = _state.value.copy(
                statusMessage = tr(
                    "已读取到 6 位配对码，正在自动探测本机配对端口…",
                    "6-digit pairing code detected. Probing local pairing port…",
                ),
                isError = false,
            )
            scope.launch {
                val discovered = runCatching { findLocalEndpoints(AdbServiceTypes.PAIRING, 3_200L) }.getOrDefault(emptyList())
                val first = discovered.firstOrNull()
                if (first != null) {
                    val stillOwnAttempt = synchronized(this@SolWirelessAdb) {
                        pendingAutoDiscoverySeq == attemptSeq && pendingAutoCode == code
                    }
                    if (stillOwnAttempt) {
                        onLivePairingEndpointDiscovered(generation, first.port, first.host ?: preferredHost)
                    }
                } else if (isWatching(generation) && !hub.connected.value && !pairingInFlight.get()) {
                    val stillOwnAttempt = synchronized(this@SolWirelessAdb) {
                        if (pendingAutoDiscoverySeq == attemptSeq && pendingAutoCode == code) {
                            pendingAutoCode = null
                            pendingAutoHost = null
                            true
                        } else false
                    }
                    if (stillOwnAttempt) {
                        pairingOverlay.update(
                            generation = generation,
                            status = tr(
                                "已识别配对码 %s，但未探测到配对端口；请重新打开系统配对码弹窗重试，或输入「配对码 端口」（如 123456 37891）",
                                "Pairing code %s detected, but the pairing port was not found. Reopen the dialog or enter \"code port\" (e.g. 123456 37891).",
                            ).replace("%s", code),
                            port = cachedLivePairingPort,
                            busy = false,
                        )
                    }
                }
            }
            return PairingScanOutcome.WAITING_FOR_PORT
        }

        return if (launchAutoPair(generation, code, candidatePorts, preferredHost)) {
            PairingScanOutcome.PAIRING_STARTED
        } else {
            PairingScanOutcome.ALREADY_IN_PROGRESS
        }
    }

    private fun launchAutoPair(generation: Long, code: String, candidatePorts: List<Int>, preferredHost: String?): Boolean {
        if (!isWatching(generation) || code in triedAutoCodes) return false
        if (!pairingInFlight.compareAndSet(false, true)) return false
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
                    pairingOverlay.update(
                        generation = generation,
                        status = tr("配对未成功，请核对最新 6 位配对码后重试", "Pairing failed. Check the latest 6-digit code and retry."),
                        port = primaryPort,
                        busy = false,
                    )
                }
            } finally {
                finishPairing()
            }
        }
        return true
    }

    /** Called directly from [SolPairingCodeReceiver] or [SolWirelessPairingOverlay] when user enters a code. */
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
            pairingOverlay.update(
                generation = generation,
                status = tr(
                    "配对码格式无效，请输入 6 位数字配对码（或「配对码 端口」，如 123456 37891）",
                    "Invalid pairing code format. Enter 6 digits (or \"code port\", e.g. 123456 37891).",
                ),
                port = portHint ?: cachedLivePairingPort,
                busy = false,
            )
            return
        }
        if (!pairingInFlight.compareAndSet(false, true)) {
            pairingOverlay.update(
                generation = generation,
                status = tr("已有配对任务正在执行，请稍候…", "A pairing task is already running. Please wait…"),
                port = cachedLivePairingPort ?: portHint,
                busy = false,
            )
            return
        }
        try {
            if (!isWatching(generation)) return
            val effectivePort = reply.pairingPort ?: cachedLivePairingPort ?: portHint
            postPairingNotification(
                mode = NotifyMode.WORKING,
                port = effectivePort,
                detail = pairingText(Message.WORKING),
                generation = generation,
            )
            pairingOverlay.update(
                generation = generation,
                status = tr("正在验证配对码并启动无线调试保活…", "Verifying pairing code and starting local helper…"),
                port = effectivePort,
                busy = true,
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
                pairingOverlay.update(
                    generation = generation,
                    status = tr("配对未成功，请核对最新 6 位配对码后重试", "Pairing failed. Check the latest 6-digit code and retry."),
                    port = effectivePort,
                    busy = false,
                )
            }
        } finally {
            finishPairing()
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
                statusMessage = tr(
                    "请先在「关于手机」连续点击 7 次版本号开启「开发者选项」，返回后再点此进入「无线调试」",
                    "Tap Build number 7 times in About phone to enable Developer options, then return here for Wireless debugging.",
                ),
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
                localNetworkPermissionHint()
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
            updateState(busy = false, msg = tr("请输入无线调试页面显示的 6 位数字配对码", "Enter the 6-digit pairing code shown in Wireless debugging."), error = true)
            return@withContext false
        }
        if (!VirtualWirelessInput.validPorts(manualPairingPort, manualConnectPort)) {
            updateState(false, tr("请分别输入配对弹窗的配对端口和无线调试主页的连接端口，两者不能相同。", "Enter separate pairing and connection ports; they cannot be identical."), true)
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
            finishPairing()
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
        updateState(busy = true, msg = tr("正在连接本机无线调试配对端口…", "Connecting to local Wireless debugging pairing port…"), error = false)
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
                    updateState(busy = true, msg = tr("正在连接本机配对端口…", "Connecting to local pairing port…"), error = false)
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
                        !SolAndroid17Compat.hasLocalNetworkPermission(app) -> localNetworkPermissionHint()
                        fromNotificationOrAuto -> tr(
                            "未发现活跃配对端口：请确保「使用配对码配对设备」弹窗保持打开且已连接 Wi-Fi",
                            "No active pairing port found. Keep the pairing code dialog open on Wi-Fi.",
                        )
                        else -> tr(
                            "未发现配对端口：切回本应用会关闭系统配对弹窗！请点「一键自动配对」，在无线调试页自动读码或通过顶部通知栏输入",
                            "No pairing port found. Leaving Settings closes the pairing dialog—use auto-pairing or the notification reply.",
                        )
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
                        tr("配对码不正确或已刷新，请核对最新 6 位数字", "Incorrect or refreshed pairing code. Check the latest 6 digits.")
                    else -> tr("配对失败。请保持配对码弹窗打开，核对弹窗中的配对端口和最新 6 位配对码。", "Pairing failed. Keep the dialog open and verify the pairing port and 6-digit code.")
                }
                updateState(busy = false, msg = hint, error = true)
                return@withContext false
            }

            // Android has accepted our local identity. End discovery and retire the reply
            // action immediately, but keep the connection outcome visible in Settings.
            val ticket = synchronized(this@SolWirelessAdb) {
                if (!current()) return@withContext false
                prefs.edit().putBoolean(KEY_PAIRED, true).remove(KEY_LAST_PORT).apply()
                freshActivityPair.set(SystemClock.elapsedRealtime())
                adminReview.paired(SystemClock.elapsedRealtime())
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
                    if (ticket != watchGeneration.get() || !_state.value.paired ||
                        !isWifiConnected() || wirelessSetting() == false
                    ) break
                    if (connectOnce(manualConnectPort, silent = true, afterPairing = true, generation = ticket)) {
                        return@withContext true
                    }
                    if (manualConnectPort != null) break
                }
                synchronized(this@SolWirelessAdb) {
                    if (manualConnectPort == null && ticket == watchGeneration.get() &&
                        _state.value.paired && !hub.connected.value) awaitServiceTicket = ticket
                }
                false
            } finally {
                synchronized(this@SolWirelessAdb) {
                    if (ticket == watchGeneration.get() && _state.value.busy) {
                        val outcome = if (_state.value.paired) _state.value.pairedStatus(false) else Message.REVOKED
                        updateState(false, pairingText(outcome), true)
                        notifyPairingOutcome(outcome)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (current()) updateState(false, tr("已取消配对", "Pairing cancelled"), false)
            throw e
        } catch (_: Exception) {
            if (current()) updateState(false, tr("配对中断，请检查 Wi-Fi 和无线调试后使用新配对码重试。", "Pairing interrupted. Check Wi-Fi and Wireless debugging, then retry with a new code."), true)
            false
        }
    }

    private fun notifyPairingOutcome(outcome: Message) {
        if (SystemClock.elapsedRealtime() >= pairingResultUntilMs) return
        val done = outcome == Message.DONE
        postPairingNotification(if (done) NotifyMode.DONE else NotifyMode.OFFLINE, null, pairingText(outcome))
        // An immediate recovery can replace an offline notice with a verified success.
        if (done || outcome == Message.REVOKED || outcome == Message.NEEDS_ANDROID_12) pairingResultUntilMs = 0L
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
    ): Boolean {
        if (manualConnectPort == null && recovery.joinIfActive()) return hub.connected.value
        val waiting = recovery.pauseWaiting()
        return try {
            connectOnce(manualConnectPort, silent)
        } finally {
            if (waiting != null && currentCoroutineContext().isActive) recovery.resumeWaiting(waiting)
        }
    }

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
                    resumePendingRecovery()
                }
            }
        }
    }

    private fun helperReady(): Boolean = hub.connected.value && hub.ping()

    private fun repairMessage() =
        if (WirelessPairingGuide.canPair(Build.VERSION.SDK_INT)) Message.REVOKED else Message.NEEDS_ANDROID_12

    /** Called under the owner lock only after rechecking the attempt. Never delete a locked key. */
    private fun clearPairingRecord() {
        adminReview.clear()
        prefs.edit().remove(KEY_PAIRED).remove(KEY_LAST_PORT).apply()
        val outcome = repairMessage()
        val hint = pairingText(outcome)
        _state.update { it.copy(paired = false, busy = false, recovering = false, discoveredConnectPort = null, statusMessage = hint, isError = true) }
        notifyPairingOutcome(outcome)
    }

    @Synchronized
    private fun markReady(generation: Long): Boolean {
        if (generation != watchGeneration.get() || !hub.connected.value) return false
        if (_state.value.paired) adminReview.connected(SystemClock.elapsedRealtime())
        val autoReturn = shouldAutoReturnToApp
        shouldAutoReturnToApp = false
        if (_state.value.autoWatching) endWatch(connecting = false)
        _state.update { it.withHelperStatus(true, Build.VERSION.SDK_INT, ::pairingText) }
        notifyPairingOutcome(Message.DONE)
        if (autoReturn) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    val intent = Intent(app, SolCanvasActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                        )
                    }
                    app.startActivity(intent)
                }
                runCatching {
                    android.widget.Toast.makeText(
                        app,
                        tr(
                            "配对已保存，本机助手已连接。",
                            "Pairing saved. Local helper connected.",
                        ),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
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
                if (valid() && !hub.connected.value) {
                    val state = _state.value
                    if (!busy && state.paired && state.reconnectAction != Message.RECONNECT) {
                        updateState(false, pairingText(state.pairedStatus(false)), false)
                    } else {
                        updateState(busy, msg, error)
                    }
                }
            }
        }
        if (!VirtualWirelessInput.validPorts(cachedLivePairingPort, manualConnectPort)) {
            report(false, tr("请输入无线调试主页的连接端口，不要使用配对弹窗的端口。", "Enter the connection port from the Wireless debugging main page, not the pairing dialog port."), true)
            return false
        }
        // Zero-Wi-Fi fast path BEFORE checking Wi-Fi/Wireless Debugging state:
        // wake a surviving uid=2000 helper daemon over its abstract LocalServerSocket (<30ms, <5ms miss).
        if (manualConnectPort == null && !hub.connected.value) {
            if (hub.tryWakeHelperAndAwait(timeoutMs = 1_500L) && valid() && helperReady()) {
                _state.update { it.withNetwork(isWifiConnected(), wirelessSetting(), true, ::pairingText) }
                return markReady(generation)
            }
        }
        val wifiOnNow = isWifiConnected()
        val enabled = wirelessSetting()
        _state.update { it.withNetwork(wifiOnNow, enabled, hub.connected.value, ::pairingText) }
        if (!wifiOnNow || enabled == false) {
            if (!silent && manualConnectPort == null &&
                tryZeroWifiLocalBootstrapUnlocked(silent = silent, generation = generation, valid = valid)
            ) {
                return true
            }
            report(false, pairingText(if (!wifiOnNow) Message.WAIT_WIFI else Message.WAIT_WIRELESS), false)
            return false
        }
        // Android controls this switch. A saved pairing is never consent to turn it on.
        fun transportReady() = isWifiConnected() && wirelessSetting() != false &&
            userUnlocked(app) && SolAndroid17Compat.hasLocalNetworkPermission(app)
        report(busy = true, msg = tr("正在发现本机无线调试连接端口…", "Discovering local Wireless debugging connection port…"), error = false)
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
                        check(valid() && _state.value.paired && transportReady())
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
                if (!transportReady() || !script.refreshNow()) {
                    report(false, pairingText(Message.PAIRED_OFFLINE), true)
                    return false
                }
                synchronized(this) {
                    if (!valid() || !_state.value.paired) return false
                    connectedPort?.let { portCache.save(it) }
                    _state.update { it.copy(discoveredConnectPort = connectedPort) }
                }
                report(true, pairingText(Message.CONNECTING), false)
                if (!valid() || !transportReady()) {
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
                if (!silent && generation == watchGeneration.get() && !hub.connected.value) updateState(false, tr("已取消连接", "Connection cancelled"), false)
            }
            throw e
        } catch (e: AdbConnectionException) {
            if (!valid()) return false
            if (helperReady()) return markReady(generation)
            // A stale cache, an incorrect manually entered port or adbd restarting
            // just after pairing must not erase an otherwise valid saved pairing.
            if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED &&
                !afterPairing && manualConnectPort == null && rejectedLivePort() && transportReady()
            ) {
                synchronized(this) {
                    if (!valid() || hub.connected.value) return false
                    clearPairingRecord()
                }
            } else if (!silent) {
                val hint = if (!SolAndroid17Compat.hasLocalNetworkPermission(app)) localNetworkPermissionHint()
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

    /**
     * Off-Wi-Fi local helper bootstrap fallbacks (never enables `tcpip 5555` unilaterally):
     * 1. Already-listening loopback ADB TCP port (`127.0.0.1:<port>`) with saved paired identity.
     * 2. Already-authorized and running Shizuku daemon (works 100% without Wi-Fi).
     */
    private suspend fun tryZeroWifiLocalBootstrapUnlocked(
        silent: Boolean,
        generation: Long,
        valid: () -> Boolean,
    ): Boolean {
        if (!valid()) return false
        if (helperReady()) {
            _state.update { it.withNetwork(isWifiConnected(), wirelessSetting(), true, ::pairingText) }
            return markReady(generation)
        }
        val tcpPort = readSysPropLegacyTcpPort()
        if (tcpPort != null && tcpPort in 1..65535 && keyFile.isFile) {
            val id = runCatching { identities().forConnect() }.getOrNull()
            if (id != null && valid() && script.refreshNow()) {
                val ok = try {
                    val promptTimeout = zeroWifiLoopbackPromptTimeoutMs(silent)
                    AdbConnection.openLegacyTcp(
                        host = "127.0.0.1",
                        port = tcpPort,
                        identity = id,
                        timeoutMs = 1_800,
                        userPromptTimeoutMs = promptTimeout,
                    ).use { adb ->
                        if (!valid()) return false
                        if (helperReady()) return markReady(generation)
                        val cmd = "sh '${script.scriptPath().replace("'", "'\\''")}'"
                        adb.exec(cmd).use {
                            withTimeoutOrNull(6_500L) {
                                hub.connected.first { online -> online && helperReady() }
                            }
                        }
                    }
                    valid() && helperReady()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.d(TAG, "Zero-Wi-Fi loopback TCP($tcpPort) skipped: ${t.message}")
                    false
                }
                if (ok) {
                    synchronized(this) {
                        if (valid() && _state.value.paired) {
                            _state.update {
                                it.withNetwork(isWifiConnected(), wirelessSetting(), true, ::pairingText)
                                    .copy(discoveredConnectPort = tcpPort)
                            }
                        }
                    }
                    return markReady(generation)
                }
            }
        }
        if (!valid()) return false
        val shizuku = (app as? ai.sol.next.SolNextApp)?.shizukuBridge
        if (shizuku != null) {
            val st = runCatching { shizuku.refreshStatus() }.getOrNull()
            if (st != null && st.running && st.permissionGranted) {
                val launched = try {
                    shizuku.launchHelperViaShizuku(silent = silent)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.d(TAG, "Zero-Wi-Fi Shizuku fallback skipped: ${t.message}")
                    false
                }
                if (launched && valid() && helperReady()) {
                    _state.update { it.withNetwork(isWifiConnected(), wirelessSetting(), true, ::pairingText) }
                    return markReady(generation)
                }
            }
        }
        return false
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
            if (!silent) updateState(busy = false, msg = tr("后台虚拟手机助手已在线", "Background virtual phone helper is online"), error = false)
            return true
        }
        // Background jobs may reuse an active helper, never request new legacy authorization.
        if (silent) return false
        val legacyPort = manualPort ?: readSysPropLegacyTcpPort()
        if (legacyPort == null || legacyPort !in 1..65535) {
            updateState(false, tr("未配置本机兼容调试端口，请使用系统无线调试配对。", "No local legacy debugging port found. Use Wireless debugging pairing."), true)
            return false
        }
        updateState(true, tr("正在连接本机兼容调试端口…", "Connecting to local debugging port…"), false)
        return try {
            script.refreshNow()
            val id = runCatching { identities().forConnect() }.getOrElse { identities().forPairing() }
            val candidatePorts = listOf(legacyPort)
            var connectedPort: Int? = null
            val promptTimeout = if (silent) 2_000 else 25_000
            for (p in candidatePorts) {
                try {
                    updateState(true, tr("请在系统提示中确认是否允许本机调试。", "Confirm local debugging authorization in the system dialog."), false)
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
                        msg = tr("本机端口未连接，请检查系统无线调试后重新配对。", "Local port unavailable. Check Wireless debugging and pair again."),
                        error = true,
                    )
                }
                return false
            }
            val ok = helperReady()
            if (ok) {
                _state.update { it.copy(discoveredConnectPort = connectedPort) }
                updateState(
                    busy = false,
                    msg = tr("⚡ 鸿蒙免配对码直连成功（端口 %d）！后台虚拟手机已上线", "⚡ Connected directly (port %d)! Virtual screen helper is online.").replace("%d", connectedPort.toString()),
                    error = false,
                )
            } else if (!silent) {
                updateState(
                    busy = false,
                    msg = tr("已通过端口 %d 下发启动命令，等待助手回连…", "Launch command sent on port %d, waiting for helper…").replace("%d", connectedPort.toString()),
                    error = false,
                )
            }
            ok
        } catch (ce: CancellationException) {
            if (!silent) updateState(busy = false, msg = tr("已取消连接", "Connection cancelled"), error = false)
            throw ce
        } catch (t: Throwable) {
            if (!silent) updateState(false, tr("本机兼容调试中断，请使用系统无线调试配对。", "Local debugging interrupted. Pair using Wireless debugging."), true)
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
        freshActivityPair.set(0)
        stopAutoPairingWatch()
        pendingTransportRecovery = false
        awaitServiceTicket = null
        adminReview.clear()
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
            statusMessage = tr("已清除本机配对记录。可重新配对。", "Local pairing cleared. You can pair again."),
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

    private fun activeLanguage(): ai.sol.next.i18n.SolLanguage {
        val saved = (app as? ai.sol.next.SolNextApp)?.settings?.appLanguage?.value
        return SolI18n.resolveForContext(app, saved)
    }

    private fun tr(zh: String, en: String): String =
        ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLanguage(), zh, en)

    private fun localNetworkPermissionHint(): String = tr(
        LOCAL_NETWORK_PERMISSION_HINT,
        "Android 17 requires Local Network permission to discover Wireless debugging ports automatically.",
    )

    private fun pairingText(message: Message): String = message.text(activeLanguage().code)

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
        val title = pairingText(Message.TITLE)
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null || existing.name?.toString() != title) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                title,
                existing?.importance ?: NotificationManager.IMPORTANCE_HIGH,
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
            // Keep inline reply available if this ROM cannot observe the switch while Settings is open.
            val guidance = if (mode == NotifyMode.WAITING || mode == NotifyMode.FOUND_PORT) {
                _state.value.pairingPrerequisite?.let(::pairingText) ?: detail
            } else detail
            val builder = Notification.Builder(app, chId)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentTitle(pairingText(Message.TITLE))
                .setStyle(Notification.BigTextStyle().bigText(guidance))
                .setContentText(guidance)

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
            val hint = localNetworkPermissionHint()
            if (_state.value.statusMessage != hint) {
                updateState(busy = _state.value.busy, msg = hint, error = false)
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

    init {
        if (shouldAttemptZeroWifiWakeup(hub.connected.value, _state.value.autoWatching, pairingInFlight.get())) {
            tryZeroWifiReattachAsync()
        }
    }

    companion object {
        internal const val ZERO_WIFI_LOOPBACK_TCP_PROMPT_TIMEOUT_MS = 2_000

        /**
         * Fast local Unix-socket wakeup (`tryWakeHelperAndAwait`) fails in <5ms on ECONNREFUSED when
         * no daemon is listening, so it must NOT be gated on `_state.value.paired` — USB-only
         * bootstrapped helpers re-attach immediately across app restarts with zero Wi-Fi.
         */
        internal fun shouldAttemptZeroWifiWakeup(
            helperConnected: Boolean,
            autoWatching: Boolean,
            pairingInFlight: Boolean,
        ): Boolean = !helperConnected && !autoWatching && !pairingInFlight

        /** Silent off-Wi-Fi loopback TCP recovery always uses a short non-interactive timeout. */
        internal fun zeroWifiLoopbackPromptTimeoutMs(silent: Boolean): Int {
            @Suppress("UNUSED_VARIABLE")
            val ignored = silent
            return ZERO_WIFI_LOOPBACK_TCP_PROMPT_TIMEOUT_MS
        }
        private const val WIRELESS_SETTING = "adb_wifi_enabled"
        private const val TAG = "SolWirelessAdb"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val WRAP_ALIAS = "sol_next_adb_key_wrap"
        private fun userUnlocked(context: Context): Boolean = runCatching {
            context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == true
        }.getOrDefault(false)

        // Inspect the marker before constructing the wireless stack at cold boot.
        internal fun hasSavedPairing(context: Context): Boolean =
            userUnlocked(context) &&
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false) &&
                File(context.noBackupFilesDir, "adb/sol_next_adbkey.bin").isFile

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
