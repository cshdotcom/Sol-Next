// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.missingMobilePermissions
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.os.MobilePermissionEntry
import ai.sol.next.os.MobilePermissionInventory
import ai.sol.next.os.SolAndroid17Compat
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun String.localized(cn: String, tw: String, en: String): String {
    val resolved = ai.sol.next.i18n.SolLanguage.fromCodeOrNull(this) ?: ai.sol.next.i18n.SolLanguage.EN
    return when (resolved) {
        ai.sol.next.i18n.SolLanguage.ZH_CN -> cn
        ai.sol.next.i18n.SolLanguage.ZH_TW, ai.sol.next.i18n.SolLanguage.ZH_HK ->
            ai.sol.next.i18n.SolCodexLocalePacks.lookup(resolved, cn) ?: tw
        else -> ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(resolved, cn, en)
    }
}

@Composable
internal fun mobilePermissionLabel(id: String): String =
    mobilePermissionLabelFor(id, LocalSolLanguage.current.code)

internal fun mobilePermissionLabelFor(id: String, language: String): String = with(language) {
    when (id) {
        "microphone" -> localized("麦克风", "麥克風", "Microphone")
        "notifications" -> localized("发送通知", "傳送通知", "Send notifications")
        "bluetooth" -> localized("附近设备与蓝牙", "附近裝置與藍牙", "Nearby devices and Bluetooth")
        "call_phone" -> localized("拨打电话", "撥打電話", "Make calls")
        "phone_state" -> localized("读取通话状态", "讀取通話狀態", "Read call status")
        "answer_calls" -> localized("接听电话", "接聽電話", "Answer calls")
        "contacts" -> localized("读取通讯录", "讀取聯絡人", "Read contacts")
        "local_network" -> localized("本地网络", "區域網路", "Local network")
        "storage" -> localized("读取共享文件", "讀取共用檔案", "Read shared files")
        "a11y" -> localized("无障碍服务", "無障礙服務", "Accessibility")
        "notice" -> localized("读取通知", "讀取通知", "Notification access")
        "overlay" -> localized("显示在其他应用上层", "顯示在其他應用程式上層", "Display over other apps")
        "battery" -> localized("忽略电池优化", "忽略電池最佳化", "Battery optimization exemption")
        "install" -> localized("安装未知应用", "安裝未知應用程式", "Install unknown apps")
        "all_files" -> localized("管理所有文件", "管理所有檔案", "Manage all files")
        "write_settings" -> localized("修改系统设置", "修改系統設定", "Modify system settings")
        "usage_stats" -> localized("使用情况访问权", "使用情況存取權", "Usage access")
        "dnd_policy" -> localized("勿扰模式", "勿擾模式", "Do Not Disturb")
        "device_admin" -> localized("设备管理器", "裝置管理員", "Device administrator")
        "exact_alarm" -> localized("闹钟和提醒", "鬧鐘與提醒", "Alarms and reminders")
        "promoted_notifications" -> localized("实时动态通知", "即時動態通知", "Live updates")
        "location" -> localized("位置信息", "位置資訊", "Location")
        "media_visual" -> localized("照片和视频", "相片和影片", "Photos and videos")
        "media_audio" -> localized("音乐和音频", "音樂與音訊", "Music and audio")
        "calendar" -> localized("日历", "日曆", "Calendar")
        "camera" -> localized("相机", "相機", "Camera")
        else -> localized("系统权限", "系統權限", "System permission")
    }
}

internal fun mobilePermissionPurpose(id: String, language: String): String = with(language) {
    when (id) {
        "microphone" -> localized("用于语音输入和实时对话。关闭后仍可打字。",
            "用於語音輸入與即時對話。關閉後仍可打字。",
            "Use dictation and voice chat. You can still type without it.")
        "notifications" -> localized("显示任务进度、完成提醒和配对入口。关闭后请回应用查看进度。",
            "顯示任務進度、完成提醒與配對入口。關閉後請回到應用程式查看進度。",
            "Show progress, completion alerts and pairing prompts. Without alerts, check progress in the app.")
        "bluetooth" -> localized("连接已配对的蓝牙设备。关闭后可能无法使用蓝牙耳机通话。",
            "連接已配對的藍牙裝置。關閉後可能無法使用藍牙耳機通話。",
            "Connect to paired Bluetooth devices. Headsets may be unavailable for calls without it.")
        "call_phone" -> localized("允许直接拨打电话，通话可能产生费用。关闭后请用拨号器拨打。",
            "允許直接撥打電話，通話可能產生費用。關閉後請用撥號器撥打。",
            "Place calls directly. Carrier charges may apply. Otherwise, make calls from the dialer.")
        "phone_state" -> localized("判断来电、接通和挂断状态。关闭后可能无法及时更新通话进度。",
            "判斷來電、接通與掛斷狀態。關閉後可能無法即時更新通話進度。",
            "Detect incoming, connected and ended calls. Call status may be out of date without it.")
        "answer_calls" -> localized("允许接听来电。关闭后请在系统电话界面接听。",
            "允許接聽來電。關閉後請在系統電話畫面接聽。",
            "Answer incoming calls. Otherwise, answer them in the Phone app.")
        "contacts" -> localized("按姓名查找电话号码。关闭后可直接输入号码。",
            "依姓名查詢電話號碼。關閉後可直接輸入號碼。",
            "Find numbers by name. Without access, enter the number yourself.")
        "local_network" -> localized("在局域网中发现和连接设备。关闭后无线调试配对可能失败。",
            "在區域網路中尋找並連接裝置。關閉後無線偵錯配對可能失敗。",
            "Find and connect to nearby devices on your network. Wireless debugging may fail to pair without it.")
        "storage" -> localized("允许终端读取共享文件。关闭后仍可用系统文件选择器添加附件。",
            "允許終端機讀取共用檔案。關閉後仍可用系統檔案選擇器新增附件。",
            "Let the terminal read shared files. You can still attach files using the system picker.")
        "a11y" -> localized("在无障碍设置中选择 codex go。开启后可自动读取无线调试配对码、极速读取虚拟屏界面并直达点击。",
            "在無障礙設定中選擇 codex go。開啟後可自動讀取無線偵錯配對碼、極速讀取虛擬螢幕畫面並直達點選。",
            "Select codex go in Accessibility to auto-read Wireless Debugging pairing codes and accelerate virtual-screen control.")
        "notice" -> localized("读取其他应用的通知，内容可能包括私信和验证码。关闭后无法通过通知快捷回复。",
            "讀取其他應用程式的通知，內容可能包含私人訊息與驗證碼。關閉後無法透過通知快速回覆。",
            "Read notifications from other apps, including private messages and codes. Quick replies via notification access require it.")
        "overlay" -> localized("切换应用后仍可使用悬浮窗。关闭后请回应用操作。共享和接管需分别确认。",
            "切換應用程式後仍可使用浮動視窗。關閉後請回到應用程式操作。分享與接管需分別確認。",
            "Use floating controls over other apps. Otherwise, return to the app. Sharing and control each need confirmation.")
        "battery" -> localized("减少长任务在后台被暂停的情况，可能增加耗电。关闭后系统可限制后台运行。",
            "減少長任務在背景暫停的情況，可能增加耗電。關閉後系統可限制背景執行。",
            "Reduce interruptions to background tasks. This may use more battery. Otherwise, Android can pause them.")
        "install" -> localized("允许从此应用启动安装程序。关闭后无法在应用内安装更新。",
            "允許從此應用程式啟動安裝程式。關閉後無法在應用程式內安裝更新。",
            "Start the Android package installer from here. In-app update installation requires this access.")
        "all_files" -> localized("允许终端读写共享存储中的文件，变更后请重新连接。关闭后仍可用系统文件选择器添加附件。",
            "允許終端機讀寫共用儲存空間的檔案，變更後請重新連線。關閉後仍可用系統檔案選擇器新增附件。",
            "Let the terminal read and write shared files. Reconnect after changes. The file picker still works without this access.")
        "write_settings" -> localized("允许调整亮度、旋转和息屏时间。关闭后请在系统设置中调整。",
            "允許調整亮度、旋轉與螢幕逾時。關閉後請在系統設定中調整。",
            "Change brightness, rotation and screen timeout. Otherwise, adjust them in Android settings.")
        "usage_stats" -> localized("查看应用使用记录。关闭后可能无法判断当前和最近使用的应用。",
            "查看應用程式使用紀錄。關閉後可能無法判斷目前與最近使用的應用程式。",
            "Read app usage history. Identifying the current or recently used apps may fail without it.")
        "dnd_policy" -> localized("允许调整勿扰规则，可能影响来电和通知提示。关闭后请手动调整。",
            "允許調整勿擾規則，可能影響來電與通知提示。關閉後請手動調整。",
            "Adjust interruption rules for calls and alerts. Otherwise, manage Do Not Disturb yourself.")
        "device_admin" -> localized("允许通过设备管理器锁屏。关闭后请手动锁屏。卸载前需先取消激活。",
            "允許透過裝置管理員鎖定螢幕。關閉後請手動鎖定。解除安裝前需先停用。",
            "Allow device administrator access to lock the screen. Otherwise, lock it manually. Deactivate before uninstalling.")
        "exact_alarm" -> localized("让定时任务按指定时间启动。关闭后提醒或执行可能延迟。",
            "讓排程任務依指定時間啟動。關閉後提醒或執行可能延遲。",
            "Schedule tasks at a precise time. Reminders and tasks may run late without it.")
        "promoted_notifications" -> localized("让系统突出显示进行中的任务。关闭后仍可接收已允许的普通通知。",
            "讓系統醒目顯示進行中的任務。關閉後仍可接收已允許的一般通知。",
            "Highlight ongoing tasks. Regular notifications still work if allowed.")
        "location" -> localized("用于定位。仅授权大致位置时，定位精度较低。",
            "用於定位。僅允許約略位置時，定位精確度較低。", "Find your location. Approximate access reduces accuracy.")
        "media_visual" -> localized("读取照片和视频。部分授权时只能访问选中的内容。",
            "讀取相片和影片。部分授權時只能存取選取的內容。", "Read photos and videos. Limited access covers selected items only.")
        "media_audio" -> localized("读取本机音频。关闭后无法浏览本机音频库。",
            "讀取本機音訊。關閉後無法瀏覽本機音樂庫。", "Read local audio files. Browsing the music library requires access.")
        "calendar" -> localized("读取日历。关闭后无法查询日程。",
            "讀取日曆。關閉後無法查詢行程。", "Read your calendar. Looking up events requires access.")
        "camera" -> localized("用于拍摄。关闭后无法打开相机拍照。",
            "用於拍攝。關閉後無法開啟相機拍照。", "Use the camera. Taking photos requires access.")
        else -> localized("请在系统设置中查看此权限的用途和影响。", "請在系統設定中查看此權限的用途與影響。",
            "Check the purpose and scope of this permission in Android settings.")
    }
}

internal enum class MobilePermissionTarget { REQUEST, SPECIAL, APP_SETTINGS, SYSTEM_SETTINGS }

internal data class MobilePermissionRow(
    val entry: MobilePermissionEntry,
    val missing: Boolean,
    val denied: Boolean,
    val blocked: Boolean,
    val unavailable: Boolean,
) {
    val target: MobilePermissionTarget
        get() = when {
            unavailable -> MobilePermissionTarget.SYSTEM_SETTINGS
            entry.permissions.isEmpty() -> MobilePermissionTarget.SPECIAL
            !missing || blocked -> MobilePermissionTarget.APP_SETTINGS
            else -> MobilePermissionTarget.REQUEST
        }
}

// Pairing has no reason to ask for calls, contacts, storage, audio or any
// special settings. Match BOTH the inventory row and the platform permission.
private val wirelessRuntime = mapOf(
    "notifications" to Manifest.permission.POST_NOTIFICATIONS,
    "local_network" to SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK,
)

internal fun wirelessGrantBatch(
    rows: List<MobilePermissionRow>,
    needed: Collection<String>,
    previouslySeen: Set<String>,
): List<String> = rows.mapNotNull { row ->
    val permission = wirelessRuntime[row.entry.id] ?: return@mapNotNull null
    permission.takeIf {
        row.missing && !row.entry.granted && !row.entry.partial && !row.denied && !row.blocked &&
            row.target == MobilePermissionTarget.REQUEST && it in row.entry.permissions &&
            it in needed && it !in previouslySeen
    }
}.distinct()

/** Preserve the same missing list as the workspace, including a disconnected accessibility service. */
internal fun mobilePermissionRows(
    entries: List<MobilePermissionEntry>,
    accessibility: AccessibilityHealth,
    missingRuntime: Set<String>,
    requested: Set<String>,
    rationale: Set<String>,
): List<MobilePermissionRow> {
    val missing = missingMobilePermissions(entries, accessibility)
    val all = entries.associateBy { it.id }
    return (missing + (all.keys - missing.toSet())).map { id ->
        val entry = all[id] ?: MobilePermissionEntry(id, false)
        val absent = entry.permissions.filter { it in missingRuntime }
        MobilePermissionRow(
            entry, id in missing, denied = absent.any { it in requested },
            blocked = SolPermissionBootstrap.shouldRedirectToAppSettings(absent, requested) { it in rationale },
            unavailable = id !in all,
        )
    }
}

// Share request history with SolCanvasActivity so changing entry points cannot repeat blocked prompts.
private const val HISTORY = "sol_perm_ux_v1"
private const val REQUESTED = "rt_perm_req_"
private const val REVIEWED = "wireless_reviewed_"
private const val BATCH = "wireless_runtime_batch"

private fun inspectPermissionRows(context: Context, accessibility: AccessibilityHealth, full: Boolean): List<MobilePermissionRow> {
    val entries = MobilePermissionInventory.inspect(context, full = full)
    if (entries.isEmpty()) return emptyList()
    val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    val missing = entries.flatMap { it.permissions }.filterTo(linkedSetOf()) {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    val prefs = context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE)
    // A previously observed grant may later be revoked in Android settings.
    // Keep this separate from the manual request history and retry behavior.
    val granted = SolPermissionBootstrap.wirelessAdbRuntimePermissions().filter {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("$REVIEWED$it", false)
    }
    if (granted.isNotEmpty()) {
        val editor = prefs.edit()
        granted.forEach { editor.putBoolean("$REVIEWED$it", true) }
        editor.apply()
    }
    val requested = missing.filterTo(linkedSetOf()) {
        prefs.getBoolean("$REQUESTED$it", false) ||
            (it == Manifest.permission.RECORD_AUDIO && prefs.getBoolean("mic_requested_once", false))
    }
    val rationale = requested.filterTo(linkedSetOf()) {
        activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
    }
    return mobilePermissionRows(entries, accessibility, missing, requested, rationale)
}

internal fun mobilePermissionSummary(
    missing: List<String>, language: String, virtualReady: Boolean = false, full: Boolean = false,
): String = with(language) {
    if (virtualReady) return@with localized("虚拟屏已就绪", "虛擬螢幕已就緒", "Virtual screen ready")
    if (full) return@with localized("按需管理权限", "按需管理權限", "Manage permissions as needed")
    val n = missing.size
    when (n) {
        0 -> localized("权限已全部开启", "權限已全部開啟", "All permissions enabled")
        1 -> {
            val name = mobilePermissionLabelFor(missing.single(), language)
            "${localized("还有 1 项未开启", "還有 1 項未開啟", "1 permission left")} · $name"
        }
        else -> localized("还有 %d 项未开启", "還有 %d 項未開啟", "%d permissions left")
            .let { ai.sol.next.i18n.SolI18n.safeFormat(it, n) }
    }
}

/** A fresh pairing ticket allows one foreground runtime batch. Special settings always require a tap. */
@Composable
internal fun MobilePermissionRows(
    palette: OrbitPalette,
    app: SolNextApp,
    permissionRefreshTick: Int,
    accessibility: AccessibilityHealth,
    onChange: () -> Unit,
    onDevices: () -> Unit,
    full: Boolean = false,
    automaticReview: Boolean = false,
    onReviewFinished: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val language = LocalSolLanguage.current.code
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val helper by app.bgHelper.status.collectAsState()
    val virtual by app.session.virtualScreenStatus.collectAsState()
    val virtualReady = helper.connected && (virtual.active || virtual.helperConnected && virtual.enabled)
    val reviewSession = rememberSaveable(automaticReview) { helper.connectedAtMs }
    var batchStarted by rememberSaveable(automaticReview) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(-1) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var returned by rememberSaveable { mutableStateOf<String?>(null) }
    var unavailable by rememberSaveable { mutableStateOf<String?>(null) }
    var cancelled by rememberSaveable { mutableStateOf<String?>(null) }
    var missingOpen by rememberSaveable(full, virtualReady) { mutableStateOf(!full && !virtualReady) }
    var grantedOpen by rememberSaveable(virtualReady) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var rows by remember(full, automaticReview) { mutableStateOf<List<MobilePermissionRow>?>(null) }

    fun finish() {
        returned = pending
        pending = null
        refresh++
        onChange()
    }

    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isEmpty()) {
            cancelled = pending
        } else {
            val editor = context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE).edit()
            result.keys.forEach { editor.putBoolean("$REQUESTED$it", true) }
            editor.apply()
            app.calls.refreshReadiness(probeShellAudio = false)
        }
        finish()
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Android settings may return RESULT_CANCELED even after a successful grant.
        finish()
    }
    LaunchedEffect(context, lifecycle, permissionRefreshTick, refresh, accessibility, full, automaticReview) {
        if (lifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
        val current = try {
            withContext(Dispatchers.IO) { inspectPermissionRows(context, accessibility, full) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        rows = current
        revision = refresh
        val id = returned ?: return@LaunchedEffect
        returned = null
        val reviewed = current.firstOrNull { it.entry.id == id } ?: return@LaunchedEffect
        if (!reviewed.missing) {
            val name = mobilePermissionLabelFor(id, language)
            Toast.makeText(context, "${language.localized("已开启", "已開啟", "Enabled")} · $name",
                Toast.LENGTH_SHORT).show()
        } else if (unavailable != id) cancelled = id
    }

    fun select(row: MobilePermissionRow) {
        if (pending != null || returned != null || lifecycle != Lifecycle.State.RESUMED) return
        val item = row.entry
        pending = item.id
        cancelled = null
        val launched = runCatching {
            when (row.target) {
                MobilePermissionTarget.SPECIAL ->
                    SolPermissionBootstrap.launchSpecialPermission(context, item.id) { settings.launch(it) }
                MobilePermissionTarget.REQUEST -> {
                    // A dismissed manual request is also a user decision. Do not
                    // repeat it automatically if a new pairing ticket arrives.
                    wirelessRuntime[item.id]?.takeIf { it in item.permissions }?.let { permission ->
                        context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE).edit()
                            .putBoolean("$REVIEWED$permission", true).apply()
                    }
                    runtime.launch(item.permissions.toTypedArray())
                    true
                }
                MobilePermissionTarget.APP_SETTINGS -> {
                    settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    true
                }
                MobilePermissionTarget.SYSTEM_SETTINGS -> {
                    settings.launch(Intent(Settings.ACTION_SETTINGS))
                    true
                }
            }
        }.getOrDefault(false)
        if (!launched) {
            unavailable = item.id
            pending = null
            refresh++
        }
    }

    // Consume a single foreground review. A cancelled or partially granted
    // Android dialog must never chain into another dialog or settings screen.
    LaunchedEffect(automaticReview, lifecycle, rows, revision, refresh, pending, returned) {
        if (!automaticReview) return@LaunchedEffect
        val current = rows ?: return@LaunchedEffect
        if (revision != refresh || lifecycle != Lifecycle.State.RESUMED || pending != null || returned != null)
            return@LaunchedEffect
        val live = app.bgHelper.status.value
        if (batchStarted || !live.connected || live.connectedAtMs != reviewSession ||
            !app.wirelessAdb.state.value.paired || current.isEmpty()) {
            onReviewFinished(current.isNotEmpty() && live.connected)
            return@LaunchedEffect
        }
        batchStarted = true
        val prefs = context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE)
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
        val needed = SolPermissionBootstrap.missingWirelessAdbPermissions(context)
        val seen = needed.filterTo(mutableSetOf()) {
            prefs.getBoolean("$REVIEWED$it", false) || prefs.getBoolean("$REQUESTED$it", false) ||
                activity == null || activity.isFinishing || activity.isDestroyed ||
                ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
        }
        val batch = wirelessGrantBatch(current, needed, seen)
        if (batch.isEmpty()) {
            onReviewFinished(true)
            return@LaunchedEffect
        }
        // Record before launching so cancellation, rotation and process
        // recreation cannot cause another automatic request for this group.
        val editor = prefs.edit()
        batch.forEach { editor.putBoolean("$REVIEWED$it", true) }
        editor.apply()
        pending = BATCH
        runCatching { runtime.launch(batch.toTypedArray()) }.onFailure {
            pending = null
            refresh++
        }
    }

    val list = rows
    if (list == null) {
        Text(language.localized("正在检查权限…", "正在檢查權限…", "Checking permissions…"),
            style = SolType.Body, color = palette.ink2)
        return
    }
    if (list.isEmpty()) {
        Text(language.localized("无法读取权限。可重试，或在系统设置中查看应用权限。",
            "無法讀取權限。可重試，或在系統設定中查看應用程式權限。",
            "Couldn’t check permissions. Retry or check app permissions in Android settings."),
            style = SolType.Body, color = palette.ink2)
        Row {
            TextButton(onClick = { refresh++ }) { Text(language.localized("重试", "重試", "Retry"), color = palette.blue) }
            TextButton(onClick = { SolPermissionBootstrap.openAppPermissionsSettings(context) }) {
                Text(language.localized("系统设置", "系統設定", "Settings"), color = palette.blue)
            }
        }
        return
    }
    val missing = list.filter { it.missing }
    val granted = list.size - missing.size
    Surface(
        shape = RoundedCornerShape(20.dp), color = palette.surface,
        modifier = Modifier.fillMaxWidth().testTag("mobile-permission-summary"),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 15.dp)) {
            Text(mobilePermissionSummary(missing.map { it.entry.id }, language, virtualReady, full), style = SolType.Title, color = palette.ink)
            Text(if (virtualReady || full) language.localized(
                "其他权限按需开启。设备管理器仅用于锁屏。",
                "其他權限依需求開啟。裝置管理員僅用於鎖定螢幕。",
                "Enable other permissions as needed. Device admin is only for locking the screen.")
            else language.localized("按需逐项开启，可随时跳过。聊天和编程无需额外权限。",
                "依需求逐項開啟，可隨時略過。聊天與程式設計無需額外權限。",
                "Enable only what you need. Chat and coding work without extra permissions."),
                modifier = Modifier.padding(top = 5.dp), color = palette.ink2, style = SolType.Caption)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (missing.isNotEmpty()) TextButton(
                    onClick = { missingOpen = !missingOpen }, modifier = Modifier.testTag("mobile-permission-toggle"),
                ) {
                    Text(if (missingOpen) language.localized("收起未开启项", "收起未開啟項目", "Collapse list")
                        else if (virtualReady || full) language.localized("查看可选权限", "查看選用權限", "Optional permissions")
                        else language.localized("查看未开启项", "查看未開啟項目", "Review permissions"), color = palette.blue)
                }
                TextButton(onClick = {
                    missingOpen = false
                    grantedOpen = false
                    onDevices()
                }, modifier = Modifier.testTag("mobile-permission-devices")) {
                    Text(language.localized("设备连接", "裝置連線", "Device setup"), color = palette.blue)
                }
            }
        }
    }
    @Composable
    fun show(row: MobilePermissionRow) {
        val effective = if (unavailable == row.entry.id) row.copy(unavailable = true) else row
        key(row.entry.id) {
            MobilePermissionCard(palette, effective, accessibility, language, cancelled == row.entry.id,
                enabled = pending == null && returned == null, onClick = { select(effective) })
        }
    }
    if (missingOpen || missing.size == 1 && returned != null && returned != BATCH) missing.forEach { show(it) }
    if (granted > 0) {
        TextButton(onClick = { grantedOpen = !grantedOpen },
            modifier = Modifier.fillMaxWidth().testTag("mobile-permission-granted")) {
            Text(if (grantedOpen) language.localized("收起已开启项", "收起已開啟項目", "Hide enabled permissions")
                else ai.sol.next.i18n.SolI18n.safeFormat(
                    language.localized("查看已开启的 %d 项", "查看已開啟的 %d 項", "View enabled permissions (%d)"),
                    granted,
                ),
                color = palette.blue)
        }
        if (grantedOpen) list.filterNot { it.missing }.forEach { show(it) }
    }
}

@Composable
private fun MobilePermissionCard(
    palette: OrbitPalette,
    row: MobilePermissionRow,
    accessibility: AccessibilityHealth,
    language: String,
    cancelled: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val id = row.entry.id
    val status = with(language) {
        when {
            id == "a11y" && accessibility == AccessibilityHealth.CONNECTING ->
                localized("正在连接", "正在連線", "Connecting")
            !row.missing -> localized("已开启", "已開啟", "Enabled")
            row.entry.partial -> localized("部分授权", "部分授權", "Limited access")
            id == "a11y" && accessibility == AccessibilityHealth.DISCONNECTED ->
                localized("已断开", "已中斷", "Disconnected")
            row.blocked || row.denied -> localized("已拒绝", "已拒絕", "Declined")
            else -> localized("未开启", "未開啟", "Off")
        }
    }
    val help = with(language) {
        when {
            row.unavailable -> localized("系统未提供直接入口。请在系统设置中搜索上方权限名称，也可跳过。",
                "系統未提供直接入口。請在系統設定中搜尋上方權限名稱，也可略過。",
                "No direct link is available. Search Android settings for this permission or skip it.")
            !row.missing -> null
            row.blocked -> localized("系统可能不再弹出授权框。请打开应用信息，选择「权限」后单独调整。",
                "系統可能不再顯示授權視窗。請開啟應用程式資訊，選擇「權限」後個別調整。",
                "Android may no longer ask. Open App info and choose Permissions to change this entry.")
            row.entry.partial -> localized("可保留当前范围，或点按此项调整。", "可保留目前範圍，或點選此項調整。",
                "Keep the current access or tap to adjust it.")
            id == "a11y" && accessibility == AccessibilityHealth.DISCONNECTED ->
                localized("请在无障碍设置中关闭再开启 codex go。", "請在無障礙設定中關閉再開啟 codex go。",
                    "Turn codex go off and on in Accessibility settings.")
            row.denied || cancelled -> localized("本次未开启。可以稍后再试，其他功能仍可使用。",
                "這次未開啟。可以稍後再試，其他功能仍可使用。",
                "Access is still off. Retry later or keep using other features.")
            else -> null
        }
    }
    val action = with(language) {
        when {
            row.unavailable -> localized("系统设置", "系統設定", "Settings")
            !row.missing -> localized("管理", "管理", "Manage")
            row.blocked || row.target == MobilePermissionTarget.SPECIAL -> localized("去设置", "前往設定", "Settings")
            row.entry.partial -> localized("调整", "調整", "Adjust")
            row.denied || cancelled -> localized("重试", "重試", "Retry")
            else -> localized("申请", "申請", "Request")
        }
    }
    Surface(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(18.dp), color = palette.surface,
        modifier = Modifier.fillMaxWidth().testTag("mobile-permission-$id")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(mobilePermissionLabel(id), modifier = Modifier.weight(1f), style = SolType.BodyStrong, color = palette.ink)
                Text(status, color = if (row.missing) palette.ink2 else palette.green, style = SolType.Caption)
                Text(action, color = palette.blue, style = SolType.Label)
            }
            Text(mobilePermissionPurpose(id, language), color = palette.ink2, style = SolType.Caption)
            if (help != null) Text(help, color = palette.ink, style = SolType.Caption)
        }
    }
}
