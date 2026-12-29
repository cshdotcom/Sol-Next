/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.BuildConfig
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Official Shizuku 1-tap bootstrap bridge (prioritized Shizuku auto-grant flow).
 *
 * When Shizuku is installed and running:
 * 1. User taps once and accepts Shizuku's standard permission dialog ("允许").
 * 2. Binds [SolShizukuBootstrapService] inside Shizuku's `uid=2000`/`uid=0` process.
 * 3. Executes our existing nonce-authenticated `usb-start.sh` to start [SolBgHelperMain]
 *    with ZERO Wireless Debugging pairing code (and works on mobile data / offline too!).
 * 4. Once [SolBgHelperHub.connected] turns `true`, [SolMultiVirtualScreenPool] automatically
 *    configures all declared permissions (including `WRITE_SECURE_SETTINGS`, Accessibility,
 *    notifications, battery whitelist, and anti-auto-revoke) and pre-warms the Skydive screen!
 */
class SolShizukuBridge(
    private val app: Context,
    private val hub: SolBgHelperHub,
    private val script: SolUsbStartScript,
    private val scope: CoroutineScope,
) {
    data class ShizukuUiState(
        val installed: Boolean = false,
        val running: Boolean = false,
        val permissionGranted: Boolean = false,
        val busy: Boolean = false,
        val statusMessage: String = "",
        val uid: Int = -1,
    )

    private val _state = MutableStateFlow(ShizukuUiState())
    val state: StateFlow<ShizukuUiState> = _state.asStateFlow()

    internal val permissionReview = WirelessAdminReview()
    private val started = AtomicBoolean(false)
    private val launchMutex = Mutex()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
        if (isReadyToLaunch() && !hub.connected.value) {
            scope.launch(Dispatchers.IO) { launchHelperViaShizuku(silent = true) }
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        permissionReview.clear()
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
        val granted = grantResult == PackageManager.PERMISSION_GRANTED
        refreshStatus()
        if (granted) {
            // Only a fresh interactive grant may start a foreground permission review.
            permissionReview.paired(android.os.SystemClock.elapsedRealtime())
            scope.launch(Dispatchers.IO) {
                if (launchHelperViaShizuku(silent = false) && hub.connected.value) {
                    permissionReview.connected(android.os.SystemClock.elapsedRealtime())
                } else permissionReview.clear()
            }
        } else {
            permissionReview.clear()
            _state.update { it.copy(busy = false, statusMessage = "Shizuku 授权未通过，可点击重试或改用内置无线调试") }
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) {
            refreshStatus()
            return
        }
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure {
            Log.w(TAG, "Shizuku listener registration failed: ${it.message}")
        }
        refreshStatus()
        if (isReadyToLaunch() && !hub.connected.value) {
            scope.launch(Dispatchers.IO) { launchHelperViaShizuku(silent = true) }
        }
    }

    fun isShizukuInstalled(): Boolean = runCatching {
        app.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    fun isReadyToLaunch(): Boolean {
        val st = _state.value
        return st.running && st.permissionGranted
    }

    fun refreshStatus(): ShizukuUiState {
        val installed = isShizukuInstalled()
        val running = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)
        val granted = running && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = if (running) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val msg = when {
            hub.connected.value && granted -> "Shizuku 已授权 · 助手已连接"
            running && granted -> "Shizuku 运行中 · 已授权"
            running -> "Shizuku 运行中 · 授权后自动配置可用权限"
            installed -> "已安装 Shizuku（未启动）· 点此打开 Shizuku"
            else -> "未安装 Shizuku（可直接使用内置无线调试）"
        }
        val next = ShizukuUiState(
            installed = installed,
            running = running,
            permissionGranted = granted,
            busy = _state.value.busy,
            statusMessage = msg,
            uid = uid,
        )
        _state.value = next
        return next
    }

    /** Primary 1-tap UI entry point: requests Shizuku permission, opens Shizuku, or launches helper directly. */
    fun requestOrStart(context: Context) {
        val st = refreshStatus()
        when {
            st.running && st.permissionGranted -> {
                scope.launch(Dispatchers.IO) { launchHelperViaShizuku(silent = false) }
            }
            st.running -> {
                val ok = runCatching {
                    Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                    true
                }.getOrDefault(false)
                if (!ok) {
                    _state.update { it.copy(statusMessage = "无法拉起 Shizuku 授权弹窗，请打开 Shizuku 手动授权") }
                }
            }
            st.installed -> {
                runCatching {
                    val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launch != null) context.startActivity(launch)
                }
            }
            else -> {
                _state.update { it.copy(statusMessage = "未检测到 Shizuku，可直接使用下方内置无线调试配对") }
            }
        }
    }

    /**
     * Launches our built-in `SolBgHelperMain` via Shizuku's `UserService` (`uid=2000` / `uid=0`),
     * then waits for `SolBgHelperHub.connected` so all permissions auto-configure in <1s.
     */
    suspend fun launchHelperViaShizuku(silent: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        launchMutex.withLock {
            if (hub.connected.value) return@withLock true
            val st = refreshStatus()
            if (!st.running || !st.permissionGranted) return@withLock false

            if (!silent) {
                _state.update { it.copy(busy = true, statusMessage = "正在通过 Shizuku 启动后台引擎并配齐权限…") }
            }
            val args = Shizuku.UserServiceArgs(
                ComponentName(app.packageName, SolShizukuBootstrapService::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("shizuku_boot")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)

            val bound = CompletableDeferred<ISolShizukuBootstrap?>()
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (!bound.isCompleted) {
                        bound.complete(service?.let { ISolShizukuBootstrap.Stub.asInterface(it) })
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (!bound.isCompleted) bound.complete(null)
                }
            }

            try {
                if (!script.refreshNow()) {
                    if (!silent) _state.update { it.copy(busy = false, statusMessage = "启动脚本准备失败，请重试") }
                    return@withLock false
                }
                val bindOk = runCatching {
                    Shizuku.bindUserService(args, conn)
                    true
                }.getOrDefault(false)
                if (!bindOk) {
                    if (!silent) _state.update { it.copy(busy = false, statusMessage = "Shizuku 服务绑定失败，请确认 Shizuku 正在运行") }
                    return@withLock false
                }
                val svc = withTimeoutOrNull(5_000L) { bound.await() }
                if (svc == null) {
                    if (!silent) _state.update { it.copy(busy = false, statusMessage = "等待 Shizuku 响应超时，请重试") }
                    return@withLock false
                }
                val quotedPath = script.scriptPath().replace("'", "'\\''")
                runCatching { svc.runCommand("sh '$quotedPath'") }
                val online = hub.connected.value || (withTimeoutOrNull(6_500L) {
                    hub.connected.first { it }
                } == true)
                _state.update {
                    it.copy(
                        busy = false,
                        statusMessage = if (online) "✓ 已通过 Shizuku 一键启动，正在检查可用权限"
                        else "Shizuku 启动后台引擎超时，请重试或使用无线调试",
                    )
                }
                online
            } catch (t: Throwable) {
                Log.w(TAG, "launchHelperViaShizuku error: ${t.message}")
                if (!silent) _state.update { it.copy(busy = false, statusMessage = "Shizuku 启动异常：${t.message ?: "请重试"}") }
                false
            } finally {
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            }
        }
    }

    companion object {
        private const val TAG = "SolShizukuBridge"
        const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 10811
    }
}
