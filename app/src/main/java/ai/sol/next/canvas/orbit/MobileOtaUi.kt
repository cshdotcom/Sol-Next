// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.kernel.MobileExitPolicy
import ai.sol.next.kernel.SolCrashGuard
import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallPhase
import ai.sol.next.canvas.MobileScreenShare
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.i18n.solTr
import ai.sol.next.interaction.SolTaskInteractionHub
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.ui.theme.SolType
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** The compact login action never takes focus from the sign-in form. */
@Composable
internal fun MobileUpdateEntry(app: SolNextApp, palette: OrbitPalette, compact: Boolean = false) {
    val manager = app.otaManager
    if (!manager.updateUiEnabled) {
        if (!compact) Text("codex go " + BuildConfig.VERSION_NAME + " · " +
            solTr("私测版，使用同签名安装包升级", "Test build. Install a matching signed APK."),
            color = palette.ink2, style = SolType.Micro)
        if (!compact && BuildConfig.SOL_CODEX_MOBILE) MobileStartupReport(palette)
        return
    }
    val ota by manager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var show by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val latest = solTr("已是最新版本", "Up to date")
    val unavailable = solTr("检查更新失败，请检查网络后重试", "Couldn't check for updates. Check your connection and retry.")
    fun view() {
        manager.reopenUpdatePopup()
        show = true
    }
    fun check() {
        if (ota.checking || ota.downloading) return
        failed = false
        scope.launch {
            val result = try {
                manager.checkForUpdates(manual = true)
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { null }
            failed = result == null || !result.ok || (result.isNewer && !manager.state.value.hasAvailableUpdate)
            if (!failed && result?.isNewer == true) view()
            else Toast.makeText(app, if (failed) unavailable else latest, Toast.LENGTH_SHORT).show()
        }
    }
    val error = failed || ota.info?.ok == false
    val percent = ota.progressPct.coerceIn(0, 100)
    val action = when {
        ota.downloading -> solTr("下载中 $percent%", "Downloading $percent%")
        !ota.downloadedApkPath.isNullOrBlank() -> solTr("更新已就绪", "Update ready")
        ota.waitingForUnmetered -> solTr("等待非计费网络", "Waiting for Wi-Fi")
        ota.meteredPlan != null -> solTr("确认下载流量", "Review data use")
        ota.hasAvailableUpdate -> solTr("查看更新", "View update")
        ota.checking -> solTr("检查中…", "Checking…")
        error -> solTr("重新检查", "Retry check")
        else -> solTr("检查更新", "Check updates")
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!compact) {
            val auto by app.settings.autoOtaUpdate.collectAsState()
            OrbitSwitchRow(palette, solTr("自动下载更新", "Auto-download updates"),
                solTr("优先下载补丁，必要时下载完整包。Wi-Fi 或移动数据可用，可能产生流量费。",
                    "Prefer patches, with a full download if needed. Wi-Fi or mobile data. Data charges may apply."),
                auto, app.settings::setAutoOtaUpdate)
            val metered by manager.meteredAllowed.collectAsState()
            OrbitSwitchRow(palette, solTr("允许在计费网络下载大更新", "Allow large updates on metered networks"),
                solTr("关闭时，单次下载达到 50 MiB 前会先询问。自动下载开关仍然生效。",
                    "Ask before downloading 50 MiB or more when off. Your auto-download setting still applies."),
                metered, manager::setMeteredAllowed)
            MobileInstallOptions(app, palette, auto)
            Text(
                if (manager.isSourceBuild) {
                    "codex go ${BuildConfig.VERSION_NAME} · " + solTr("源码编译版（支持一键升级官方最新版）", "Source build (upgrades to official release)")
                } else {
                    "codex go ${BuildConfig.VERSION_NAME} · Build ${manager.resolveInstalledVersionCode()}"
                },
                style = SolType.BodyStrong, color = palette.ink,
            )
            if (BuildConfig.SOL_CODEX_MOBILE || Build.VERSION.SDK_INT >= 37) MobileStartupReport(palette)
            val status = when {
                ota.checking -> solTr("正在检查更新…", "Checking for updates…")
                error -> unavailable
                ota.hasAvailableUpdate -> "v${ota.info?.latestVersion} · Build ${ota.info?.latestVersionCode}"
                ota.info?.ok == true -> latest
                else -> null
            }
            if (status != null) Text(status, style = SolType.Micro, color = if (error) palette.red else palette.ink2)
            if (ota.downloading) LinearProgressIndicator(progress = { percent / 100f },
                modifier = Modifier.fillMaxWidth(), color = palette.blue)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                enabled = !ota.checking || ota.hasAvailableUpdate,
                onClick = { if (ota.hasAvailableUpdate) view() else check() },
                modifier = Modifier.weight(1f, fill = false).testTag("solnext-mobile-update"),
            ) {
                Text(action, color = palette.blue, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!compact && ota.hasAvailableUpdate && !ota.downloading) {
                TextButton(enabled = !ota.checking, onClick = ::check) {
                    Text(solTr("重新检查", "Check again"), color = palette.ink2)
                }
            }
        }
    }
    if (show && ota.hasAvailableUpdate) MobileUpdatePrompt(app, palette, onClose = { show = false })
}

private const val UPDATE_CHANNEL = "sol_next_ota_updates"

private data class InstallAccess(
    val sourceAllowed: Boolean,
    val notificationsOff: Boolean,
    val channelOff: Boolean,
    val restricted: Boolean,
    val batterySaver: Boolean,
)

private fun readInstallAccess(app: SolNextApp): InstallAccess {
    val notifications = app.getSystemService(NotificationManager::class.java)
    return InstallAccess(
        sourceAllowed = SolPermissionBootstrap.hasInstallPackagesPermission(app),
        notificationsOff = !SolPermissionBootstrap.hasNotificationPermission(app) ||
            runCatching { notifications?.areNotificationsEnabled() == false }.getOrDefault(false),
        channelOff = runCatching {
            notifications?.getNotificationChannel(UPDATE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        }.getOrDefault(false),
        restricted = runCatching {
            app.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        }.getOrDefault(false),
        batterySaver = runCatching {
            app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true &&
                !SolPermissionBootstrap.hasBatteryOptimizationIgnored(app)
        }.getOrDefault(false),
    )
}

/** The onboarding and settings screens share this section. No permission is required to continue. */
@Composable
private fun MobileInstallOptions(app: SolNextApp, palette: OrbitPalette, autoDownload: Boolean) {
    val manager = app.otaManager
    val enabled by manager.idleInstallEnabled.collectAsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var access by remember(app) { mutableStateOf(readInstallAccess(app)) }
    DisposableEffect(lifecycle, app) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) access = readInstallAccess(app)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val uri = remember(app) { Uri.fromParts("package", app.packageName, null) }
    val unavailable = solTr("请在系统设置中打开 codex go 应用信息。", "Open codex go app info in Settings.")
    fun open(intent: Intent) {
        fun launch(target: Intent) = runCatching {
            if (context !is Activity) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(target)
        }.isSuccess
        if (!launch(intent) && !launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))) {
            Toast.makeText(context, unavailable, Toast.LENGTH_SHORT).show()
        }
    }
    if (manager.isSourceBuild) {
        Text(
            solTr(
                "源码自编译版暂不支持空闲自动安装，请下载完成后按提示手动安装官方正式版。",
                "Source-compiled builds require manual installation of the official package.",
            ),
            color = palette.ink2,
            style = SolType.Micro,
        )
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        OrbitSwitchRow(palette, solTr("空闲时自动安装", "Install when idle"), when {
            !enabled -> solTr("下载完成后，由你手动安装。", "Install updates manually after download.")
            !autoDownload -> solTr("自动下载已关。开启自动下载后生效。",
                "Auto-download is off. Turn it on to enable idle installation.")
            !access.sourceAllowed -> solTr("需要允许此来源安装应用。也可以稍后设置。",
                "Allow installs from this source. You can do this later.")
            else -> solTr("空闲时尝试安装。系统仍可能要求确认。",
                "Installation runs when idle. Android may still ask for confirmation.")
        }, enabled, manager::setIdleInstallEnabled)
    } else {
        Text(solTr("Android 10 和 11 需手动确认安装。", "Android 10 and 11 require manual confirmation."),
            color = palette.ink2, style = SolType.Micro)
    }
    if (!access.sourceAllowed) {
        TextButton(onClick = { open(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, uri)) },
            modifier = Modifier.testTag("solnext-update-source")) {
            Text(solTr("允许此来源安装应用", "Allow installs from this source"), color = palette.blue)
        }
    }
    if (access.notificationsOff || access.channelOff) {
        TextButton(onClick = {
            val settings = if (access.notificationsOff) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, UPDATE_CHANNEL)
            open(settings.putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }, modifier = Modifier.testTag("solnext-update-notifications")) {
            Text(solTr("开启更新通知（可选）", "Enable update notifications (optional)"), color = palette.blue)
        }
    }
    if (autoDownload && (access.restricted || access.batterySaver)) {
        TextButton(onClick = {
            open(if (access.restricted) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
                else Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        }, modifier = Modifier.testTag("solnext-update-battery")) {
            Text(if (access.restricted) solTr("后台运行受限，查看电池设置", "Background restricted. Review battery settings")
                else solTr("省电模式可能延迟更新，查看设置", "Battery Saver may delay updates. View settings"),
                color = palette.blue)
        }
    }
}

/** Share the same idle checks for optional foreground dialogs. */
@Composable
internal fun mobilePromptBlocked(app: SolNextApp): Boolean {
    val blocked by remember(app) {
        val task = combine(app.session.liveTurn, app.session.pendingConfirmation,
            SolTaskInteractionHub.activePrompt, app.vscreenPool.snapshot) { turn, confirm, prompt, pool ->
            turn?.active == true || confirm != null || prompt != null || pool.activeCount > 0 ||
                pool.slots.any { it.taskActive || it.humanTakeover || it.status == "running" }
        }.distinctUntilChanged()
        combine(task, MobileScreenShare.active, app.screenTakeover.takeoverState, app.calls.state) {
            running, sharing, control, calls -> running || sharing || control.active || calls.phase != CallPhase.IDLE
        }.distinctUntilChanged()
    }.collectAsState(initial = true)
    return blocked
}

@Composable
internal fun MobileUpdatePrompt(
    app: SolNextApp, palette: OrbitPalette, web: WebView? = null, onClose: (() -> Unit)? = null,
) {
    val manager = app.otaManager
    if (!manager.updateUiEnabled) return
    val activity = LocalContext.current as? Activity ?: return
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val ota by manager.state.collectAsState()
    if (!ota.shouldShowPopup || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return
    if (web != null && WindowInsets.ime.getBottom(LocalDensity.current) > 0) return
    if (mobilePromptBlocked(app)) {
        if (onClose != null) Text(solTr("任务、通话或屏幕共享结束后可安装", "Finish tasks, calls or sharing before installing."),
            color = palette.ink2, style = SolType.Micro)
        return
    }
    // The web chat has its own streaming state. Sample only when an update is about to
    // appear, with no observer or timer attached to the renderer.
    if (web != null) {
        var idle by remember(web, ota.info?.latestVersionCode) { mutableStateOf(false) }
        DisposableEffect(web, ota.info?.latestVersionCode) {
            var active = true
            runCatching {
                web.evaluateJavascript("""!Array.from(document.querySelectorAll('button[aria-label^="停止"],button[aria-label^="Stop"],[role="dialog"],dialog[open]')).some(e=>e.getClientRects().length&&!e.closest('[inert],[aria-hidden="true"],[hidden],[data-state="closed"]'))""") {
                    if (active) idle = it == "true"
                }
            }
            onDispose { active = false }
        }
        if (!idle) return
    }
    val scope = rememberCoroutineScope()
    var launching by remember { mutableStateOf(false) }
    val failure = solTr("暂时无法安装，请重试", "Could not start installation. Retry.")
    val autoDownload by app.settings.autoOtaUpdate.collectAsState()
    fun start(rememberChoice: Boolean) {
        if (!launching && !ota.downloading) {
            val plan = ota.meteredPlan
            if (rememberChoice && plan != null && manager.state.value.meteredPlan == plan) manager.setMeteredAllowed(true)
            launching = true
            scope.launch {
                try {
                    val result = manager.downloadAndInstallNow(activity, plan)
                    if (result != null && manager.state.value.installMessage == null)
                        Toast.makeText(app, failure, Toast.LENGTH_SHORT).show()
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { Toast.makeText(app, failure, Toast.LENGTH_SHORT).show() }
                finally { launching = false }
            }
        }
    }
    SolOtaUpdateSheet(palette, ota, onDismiss = {
        manager.dismissPopupForCurrentUpdate()
        onClose?.invoke()
    }, onStartOrInstall = { start(false) }, installing = launching,
        onWaitForUnmetered = {
            ota.meteredPlan?.let(manager::waitForUnmetered)
            onClose?.invoke()
        },
        onAllowMetered = { start(true) },
        autoDownload = autoDownload,
        isSourceBuild = manager.isSourceBuild,
        currentVersionCode = manager.resolveInstalledVersionCode(),
    )
}

@Composable
internal fun MobileStartupReport(palette: OrbitPalette, dialog: Boolean = false) {
    var show by remember { mutableStateOf(false) }
    TextButton({ show = !show }, modifier = Modifier.testTag("startup-report")) {
        Text(if (show) solTr("收起启动诊断", "Hide startup report") else solTr("查看启动诊断", "Startup report"))
    }
    if (!show) return
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { current -> (current as? ContextWrapper)?.baseContext?.takeUnless { it === current } }
            .filterIsInstance<SolCanvasActivity>().firstOrNull()
    }
    if (dialog) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text(solTr("启动与流畅度", "Startup and frame timing"), color = palette.ink) },
            containerColor = palette.bg,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MobileStartupDetails(palette, activity)
                }
            },
            confirmButton = { TextButton({ show = false }) { Text(solTr("关闭", "Close")) } },
        )
    } else MobileStartupDetails(palette, activity)
}

@Composable
private fun MobileStartupDetails(palette: OrbitPalette, activity: SolCanvasActivity?) {
    if (BuildConfig.SOL_CODEX_MOBILE) {
        val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
        var frames by remember(activity, phase) { mutableStateOf(activity?.frameSnapshot()) }
        val data = frames
        val percentiles = remember(data) { activity?.framePercentiles().orEmpty() }
        val details = if (data == null) solTr("暂时无法读取帧数据", "Frame metrics unavailable") else {
            val seconds = data.elapsedMs / 1000
            fun ms(nanos: Long) = if (nanos < 0L) "—" else "${nanos / 1_000_000}.${nanos / 100_000 % 10} ms"
            val first = if (data.firstDrawNs == 0L) "—" else ms(data.firstDrawNs)
            val longest = if (data.samples == 0L) "—" else ms(data.longestNs)
            val ratio = "${data.late}/${data.samples}"
            solTr("主窗口本次前台 ${seconds} 秒 · 首帧绘制 $first",
                "Main window · $seconds s since start · First draw $first") + "\n" +
                solTr("不含首绘 · 超时 $ratio · 超过 100 ms 共 ${data.over100} 帧 · 最长 $longest",
                    "Excluding first draws · Late $ratio · Over 100 ms ${data.over100} · Longest $longest") + "\n" +
                percentiles + "\n" +
                solTr("最慢帧 · 布局 ${ms(data.layoutNs)} · 绘制 ${ms(data.drawNs)} · 提交 ${ms(data.commandsNs)} · GPU ${ms(data.gpuNs)}",
                    "Slowest frame · Layout ${ms(data.layoutNs)} · Draw ${ms(data.drawNs)} · Issue ${ms(data.commandsNs)} · GPU ${ms(data.gpuNs)}") + "\n" +
                solTr("起始延迟 ${ms(data.delayNs)} · 动画 ${ms(data.animationNs)} · 同步 ${ms(data.syncNs)}",
                    "Start delay ${ms(data.delayNs)} · Animation ${ms(data.animationNs)} · Sync ${ms(data.syncNs)}") + "\n" +
                solTr("按系统逐帧时限统计，${data.fallback} 帧使用 16.67 ms 估算。缺失 ${data.lostReports} 条采样。",
                    "System frame deadlines, 16.67 ms estimate for ${data.fallback} frames. Missing reports ${data.lostReports}.")
        }
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(details, style = SolType.BodyStrong, color = palette.ink)
        }
        TextButton({ frames = activity?.frameSnapshot() }, modifier = Modifier.testTag("frame-refresh")) {
            Text(solTr("刷新帧统计", "Refresh frame metrics"))
        }
    }
    if (Build.VERSION.SDK_INT < 37) {
        Text(solTr("仅保存在本次前台运行的内存中，可长按复制。",
            "Kept in memory for this foreground session. Touch and hold to copy."),
            style = SolType.Micro, color = palette.ink2)
        return
    }
    val snapshot = SolCrashGuard.lastMobileExit
    val cause = when (snapshot.cause) {
        MobileExitPolicy.Cause.JAVA_CRASH -> solTr("应用异常退出", "App crash")
        MobileExitPolicy.Cause.NATIVE_CRASH -> solTr("原生代码异常退出", "Native crash")
        MobileExitPolicy.Cause.LOW_MEMORY -> solTr("系统内存不足", "Low system memory")
        MobileExitPolicy.Cause.MEMORY_LIMIT -> solTr("进程达到内存限制", "Process memory limit")
        MobileExitPolicy.Cause.NOT_RESPONDING -> solTr("应用无响应", "App not responding")
        MobileExitPolicy.Cause.USER_STOPPED, MobileExitPolicy.Cause.USER_REQUESTED ->
            solTr("用户或系统请求停止", "Stop requested")
        MobileExitPolicy.Cause.UPDATED -> solTr("软件更新", "Package updated")
        MobileExitPolicy.Cause.UNKNOWN -> solTr("暂无明确记录", "No conclusive record")
    }
    val protection = when (snapshot.protection) {
        MobileExitPolicy.Protection.MEMORY_PRESSURE -> solTr("内存压力，已减少预加载", "Reduced preloading due to memory pressure")
        MobileExitPolicy.Protection.CRASH_LOOP -> solTr("连续崩溃，已减少预加载", "Reduced preloading after repeated crashes")
        MobileExitPolicy.Protection.NONE -> solTr("常规启动", "Standard startup")
    }
    val installedBuild = (LocalContext.current.applicationContext as? SolNextApp)
        ?.otaManager?.resolveInstalledVersionCode() ?: BuildConfig.VERSION_CODE
    val report = "codex go " + installedBuild + " · Android " + Build.VERSION.RELEASE +
        " (API " + Build.VERSION.SDK_INT + ")\n" +
        solTr("上次主进程退出 · ", "Previous process exit · ") + cause + "\n" +
        solTr("本次启动 · ", "This start · ") + protection
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(report, style = SolType.BodyStrong, color = palette.ink)
    }
    Text(solTr("只在本机显示。可长按复制，反馈时附上出问题的步骤。上次退出可能来自旧版本。",
        "Local only. Touch and hold to copy. Include the steps when reporting an issue. The last exit may be from an older build."),
        style = SolType.Micro, color = palette.ink2)
}
