/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.core.graph.DirectSystemApiOutcome
import ai.sol.next.core.graph.SolInstantIntentLauncher
import ai.sol.next.core.graph.SolSystemReadIntent
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.Settings
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Sol Next 2.2 Direct Native Android System Interface + `uid=2000` System Shell Compiler.
 *
 * Processes single AND compound multi-command tasks directly at the Android OS layer in 1–30 ms
 * with ZERO LLM latency, ZERO local-model overhead, and ZERO UI tapping:
 *  - Native OS Services (`BatteryManager`, `ConnectivityManager`, `WifiManager`, `StatFs`, `ActivityManager`,
 *    `AudioManager`, `BluetoothManager`, `CameraManager`, `Settings.System`)
 *  - `Settings.System.canWrite` guarded writes (shell fallback when not granted)
 *  - Official `uid=2000` Shell system interfaces (`svc`, `cmd`, `settings`, `am`)
 *  - Direct Android Intent / Deep-Link / Alarm / Timer / Built-in Phone Assistant / App Launch & Force-Stop
 */
class SolSystemApiBridge(
    context: Context,
    private val shellRunner: ((String) -> Pair<Int, String>?) = { null },
    private val launchAppPreferringBg: ((String) -> String?)? = null,
    private val launchUriPreferringBg: ((String, String?) -> Boolean)? = null,
) {
    private val app = context.applicationContext
    val zeroGui = SolZeroGuiContentProvider(app, shellRunner = { cmd -> shellRunner(cmd) })

    private val statusAliases = mapOf(
        "电量" to "battery", "电池" to "battery", "battery" to "battery",
        "网络" to "network", "网络状态" to "network", "network" to "network",
        "存储" to "storage", "可用空间" to "storage", "storage" to "storage",
        "内存" to "memory", "运行内存" to "memory", "ram" to "memory",
        "音量" to "audio", "volume" to "audio", "屏幕亮度" to "display", "亮度" to "display",
        "屏幕" to "display", "display" to "display", "蓝牙" to "bluetooth",
        "设备信息" to "device", "机型" to "device", "device" to "device",
        "日期" to "weekday","星期" to "weekday","date" to "weekday",
        "温度" to "thermal","芯片" to "soc","处理器" to "soc","soc" to "soc",
        "充电状态" to "battery","省电模式" to "saver","系统运行时间" to "uptime","uptime" to "uptime"
    )
    private val statusPrefix = Regex("""^(?:请|帮我|请帮我)?(?:看一下|查一下|查看|查询|检查|读出|读取|报告|看看|告诉我|check |show |read )?(?:当前|现在|手机的|手机|本机的|本机)*""")
    private val statusSeparator = Regex("""\s*(?:[，,、；;+]|以及|和|与| and )\s*""")
    private val overview = setOf("设备体检","手机体检","系统状态","查看系统状态","手机状态","本机状态","device status","system status")
    private val readFailure = Regex("读取异常|无法读取|未支持|无法获取|需要授权|无法访问|不可用|读取失败")
    data class NativeResult(val text:String,val verified:Boolean,val domains:List<String>)
    private fun requestedStatus(raw:String):List<String>? {
        val normalized=raw.trim().lowercase(Locale.ROOT).trimEnd('。','？','?')
        if (normalized in overview) return listOf("device","soc","battery","thermal","network","memory","storage","display")
        val parts=statusSeparator.split(normalized)
        if (parts.size !in 1..10) return null
        val requested=parts.map { part -> statusAliases[statusPrefix.replaceFirst(part,"").trim()] }
        if (requested.all { it!=null }) return requested.filterNotNull().distinct()
        return SolSystemReadIntent.parse(raw)
    }

    internal fun isNativeRead(raw:String) = raw.length in 2..260 &&
        SolInstantIntentLauncher.permitsLocalExecution(raw) && requestedStatus(raw)!=null

    /** Strict, read-only fast lane. Avoids model setup, ADB pairing, virtual displays and OCR. */
    suspend fun localRead(raw:String):NativeResult? {
        if(raw.length !in 2..260 || !SolInstantIntentLauncher.permitsLocalExecution(raw)) return null
        val domains=requestedStatus(raw)
        if(domains==null) {
            val (expr,value)=parseDirectMathExpression(raw) ?: return null
            return NativeResult("$expr = **$value**",true,listOf("calculator"))
        }
        val rows=kotlinx.coroutines.coroutineScope {
            domains.map { key ->
                async(Dispatchers.IO) {
                    try { when(key) {
                        "thermal" -> {
                            val pm=app.getSystemService(PowerManager::class.java)
                            "系统热状态 · "+listOf("正常","轻微","中等","严重","过热","紧急","即将关机")
                                .getOrElse(pm.currentThermalStatus) { "未知" }
                        }
                        "soc" -> DeviceBudget.deviceLabel()
                        "saver" -> "省电模式 · "+if(app.getSystemService(PowerManager::class.java).isPowerSaveMode)"已开启" else "已关闭"
                        "uptime" -> "开机时长 · ${android.os.SystemClock.elapsedRealtime()/60000} 分钟"
                        else -> readDomain(key)
                    }} catch(e:kotlinx.coroutines.CancellationException) { throw e }
                    catch(_:Exception) { "$key · 无法读取" }
                }
            }.map { it.await() }
        }
        return NativeResult(rows.joinToString("\n"),rows.isNotEmpty() && rows.none { it.isBlank() || readFailure.containsMatchIn(it) },domains)
    }

    suspend fun tryDirectResolve(userIntent: String): DirectSystemApiOutcome? = withContext(Dispatchers.IO) {
        val raw = userIntent.trim()
        if (raw.length !in 2..260 || !SolInstantIntentLauncher.permitsLocalExecution(raw)) return@withContext null
        val started = System.nanoTime()
        val domains = SolSystemReadIntent.parse(raw)
        if (domains != null) {
            val body = domains.joinToString("\n", transform = ::readDomain)
            val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            return@withContext DirectSystemApiOutcome(
                title = domains.joinToString(" + ", transform = ::domainLabel),
                summary = "$body\n（Android 本机读取 · ${ms}ms）",
                domains = domains,
                elapsedMs = ms,
            )
        }
        // Compound pure-OS executor (< 60ms, 0 LLM): executes locally ONLY if EVERY clause resolves to a
        // pure OS read/control/alarm/timer/calc/clipboard op (never half-executes mixed app+OS tasks!).
        if (COMPOUND_SPLIT_REGEX.containsMatchIn(raw)) {
            val clauses = raw.split(COMPOUND_SPLIT_REGEX)
                .map { it.trim().trim('，', ',', '。', '；', ';', '、') }
                .filter { it.length >= 2 }
            if (clauses.size in 2..5) {
                val planned = clauses.map { c -> planPureOsClause(c) }
                if (planned.all { it != null }) {
                    val results = mutableListOf<Triple<String, String, List<String>>>()
                    var allOk = true
                    for (action in planned) {
                        val r = action?.invoke()
                        if (r == null) {
                            allOk = false
                            break
                        }
                        results += r
                    }
                    if (allOk && results.size == clauses.size) {
                        val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                        return@withContext DirectSystemApiOutcome(
                            title = results.joinToString(" + ") { it.first },
                            summary = results.joinToString("\n") { "• ${it.second}" } + "\n（Android 系统底层组合直操 · ${ms}ms）",
                            domains = results.flatMap { it.third }.distinct(),
                            elapsedMs = ms,
                        )
                    }
                }
            }
            return@withContext null
        }
        tryDirectSingle(raw)?.let { (title, summary, resolvedDomains) ->
            val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            DirectSystemApiOutcome(title, "$summary（Android 系统底层接口直操 · ${ms}ms）", resolvedDomains, ms)
        }
    }

    /** Dry-plans a single clause strictly for pure OS operations (no UI app navigation). */
    private fun planPureOsClause(clause: String): (suspend () -> Triple<String, String, List<String>>?)? {
        val readDomains = SolSystemReadIntent.parse(clause)
        if (readDomains != null) {
            return {
                Triple(
                    readDomains.joinToString(" + ", transform = ::domainLabel),
                    readDomains.joinToString("\n", transform = ::readDomain),
                    readDomains,
                )
            }
        }
        parseDirectMathExpression(clause)?.let { (expr, ans) ->
            return { Triple("极速计算", "$expr = **$ans**", listOf("calculator")) }
        }
        if (NOTIFICATION_SUMMARY_QUERY_REGEX.matches(clause)) {
            return { readRecentNotificationsSummary()?.let { Triple("通知栏直读", it, listOf("notifications")) } }
        }
        if (CLIPBOARD_READ_QUERY_REGEX.matches(clause)) {
            return { Triple("剪贴板直读", control("clipboard_read"), listOf("clipboard")) }
        }
        parseDirectSystemOperation(clause)?.let { (action, value, title) ->
            return {
                val res = control(action, value)
                if (!res.startsWith("需要") && !res.startsWith("不支持") && !res.startsWith("未找到")) {
                    Triple(title, res, listOf("control"))
                } else null
            }
        }
        parseDirectAudioControl(clause)?.let { (action, value, title) ->
            return {
                val res = control(action, value)
                if (res.startsWith("已")) Triple(title, res, listOf("audio")) else null
            }
        }
        parseAlarmSpec(clause)?.let { spec ->
            return { executeAlarmSpec(spec)?.let { (t, s) -> Triple(t, s, listOf("alarm")) } }
        }
        return null
    }

    private suspend fun tryDirectSingle(raw: String): Triple<String, String, List<String>>? {
        // -1A. Zero-UI Notification RemoteInput Instant Reply (15ms, 0 LLM, 0 screen open!)
        parseDirectNotificationReply(raw)?.let { (sender, msg) ->
            ai.sol.next.personal.SolNoticeListenerService.replyToNotification(app, sender, msg)?.let { out ->
                return Triple("通知零界面直回 → $sender", out, listOf("notification_reply"))
            }
        }

        // -1A2. <1ms Instant Local Calculator & Chinese Discount Evaluator (0 UI, 0 LLM!)
        parseDirectMathExpression(raw)?.let { (expr, ans) ->
            return Triple("本机极速计算", "$expr = **$ans**", listOf("calculator"))
        }

        // -1A3. <20ms Direct Active Notifications Summary Read
        if (NOTIFICATION_SUMMARY_QUERY_REGEX.matches(raw)) {
            readRecentNotificationsSummary()?.let { out ->
                return Triple("通知栏直读", out, listOf("notifications"))
            }
        }

        // -1A4. <15ms Direct Clipboard Read
        if (CLIPBOARD_READ_QUERY_REGEX.matches(raw)) {
            val clipOut = control("clipboard_read")
            return Triple("剪贴板直读", clipOut, listOf("clipboard"))
        }

        // -1B. Zero-UI Direct OTP Verification Code Read (Notification + SMS ContentProvider, <10ms, offline!)
        if (OTP_DIRECT_QUERY_REGEX.containsMatchIn(raw)) {
            val otpOut = zeroGui.readOtpUnified()
            if (otpOut.startsWith("✓")) {
                return Triple("验证码直读", otpOut, listOf("otp"))
            }
        }

        // -1C. Zero-GUI ContentProvider Direct Reads (Contacts / Calendar / SMS — 100% offline, 0 LLM, 0 UI!)
        parseDirectContactQuery(raw)?.let { nameQ ->
            val out = zeroGui.queryContacts(nameQ)
            if (out.startsWith("✓")) return Triple("零界面直查通讯录", out, listOf("contacts"))
        }
        if (CALENDAR_DIRECT_QUERY_REGEX.containsMatchIn(raw)) {
            val days = if (raw.contains("本周") || raw.contains("一周") || raw.contains("这周")) 7 else 3
            val out = zeroGui.queryCalendarEvents(daysAhead = days)
            if (out.startsWith("✓") || out.contains("暂无日历日程")) {
                return Triple("零界面直查日程", out, listOf("calendar"))
            }
        }
        if (SMS_DIRECT_QUERY_REGEX.containsMatchIn(raw)) {
            val out = zeroGui.readRecentSms()
            if (out.startsWith("✓")) return Triple("零界面直读短信", out, listOf("sms"))
        }

        // 0. Direct OS switches, hardware controls, lock screen, timer, built-in assistant
        parseDirectSystemOperation(raw)?.let { (action, value, title) ->
            val res = control(action, value)
            if (!res.startsWith("需要") && !res.startsWith("不支持") && !res.startsWith("未找到")) {
                return Triple(title, res, listOf("control"))
            }
        }

        // 1. Direct Alarm ("设个明天7点半的闹钟") — AlarmClock EXTRA_SKIP_UI=true
        parseDirectAlarmIntent(raw)?.let { (title, summary) ->
            return Triple(title, summary, listOf("alarm"))
        }

        // 2. Direct Deep-Link / Dial / Map / URL / App Search URI
        parseDirectDeepLinkIntent(raw)?.let { (title, summary) ->
            return Triple(title, summary, listOf("deeplink"))
        }

        // 3. Direct App Launch / Force-Stop / Settings Sub-Page
        parseDirectAppOrSettingsIntent(raw)?.let { (title, summary) ->
            return Triple(title, summary, listOf("app"))
        }

        parseDirectAudioControl(raw)?.let { (action, value, title) ->
            val res = control(action, value)
            if (res.startsWith("已")) return Triple(title, res, listOf("audio"))
        }
        return null
    }

    suspend fun query(domains: List<String>): String = withContext(Dispatchers.IO) {
        val clean = domains.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct()
        val resolved = if (clean.isEmpty() || "all" in clean) {
            listOf("battery", "network", "storage", "memory", "audio", "display", "bluetooth", "device", "admin")
        } else {
            clean.mapNotNull(::canonicalDomain).distinct().ifEmpty { listOf("battery", "network", "storage", "device") }
        }
        resolved.joinToString("\n", transform = ::readDomain)
    }

    suspend fun control(action: String, value: Int? = null): String = withContext(Dispatchers.IO) {
        val act = action.trim().lowercase(Locale.ROOT)
        val outcome = when (act) {
            "wifi_on" -> runShellToggle("svc wifi enable", "已通过系统底层接口开启 Wi-Fi")
            "wifi_off" -> runShellToggle("svc wifi disable", "已通过系统底层接口关闭 Wi-Fi")
            "bluetooth_on" -> runShellToggleWithFallback(
                primaryCmd = "cmd bluetooth_manager enable",
                fallbackCmd = "svc bluetooth enable",
                successMsg = "已通过系统底层接口开启蓝牙",
            )
            "bluetooth_off" -> runShellToggleWithFallback(
                primaryCmd = "cmd bluetooth_manager disable",
                fallbackCmd = "svc bluetooth disable",
                successMsg = "已通过系统底层接口关闭蓝牙",
            )
            "data_on" -> runShellToggle("svc data enable", "已通过系统底层接口开启移动数据")
            "data_off" -> runShellToggle("svc data disable", "已通过系统底层接口关闭移动数据")
            "airplane_on" -> runShellToggle("cmd connectivity airplane-mode enable", "已通过系统底层接口开启飞行模式")
            "airplane_off" -> runShellToggle("cmd connectivity airplane-mode disable", "已通过系统底层接口关闭飞行模式")
            "dark_mode_on" -> runShellToggle("cmd uimode night yes", "已通过系统底层接口切换为深色模式")
            "dark_mode_off" -> runShellToggle("cmd uimode night no", "已通过系统底层接口切换为浅色模式")
            "dnd_on" -> {
                val nm = app.getSystemService(NotificationManager::class.java)
                if (nm != null && nm.isNotificationPolicyAccessGranted) {
                    runCatching {
                        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                        "已通过系统管理权限原生开启免打扰模式"
                    }.getOrElse { runShellToggle("cmd notification set_dnd on", "已通过系统底层接口开启免打扰模式") }
                } else {
                    runShellToggle("cmd notification set_dnd on", "已通过系统底层接口开启免打扰模式")
                }
            }
            "dnd_off" -> {
                val nm = app.getSystemService(NotificationManager::class.java)
                if (nm != null && nm.isNotificationPolicyAccessGranted) {
                    runCatching {
                        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                        "已通过系统管理权限原生关闭免打扰模式"
                    }.getOrElse { runShellToggle("cmd notification set_dnd off", "已通过系统底层接口关闭免打扰模式") }
                } else {
                    runShellToggle("cmd notification set_dnd off", "已通过系统底层接口关闭免打扰模式")
                }
            }
            "screen_timeout_set" -> {
                val secs = (value ?: 60).coerceIn(15, 1800)
                val msVal = secs * 1000
                val label = if (secs >= 60 && secs % 60 == 0) "${secs / 60} 分钟" else "${secs} 秒"
                writeSystemSettingOrShell(
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    msVal,
                    "settings put system screen_off_timeout $msVal",
                    "已通过系统管理权限将自动息屏时间设为 $label",
                )
            }
            "power_saver_on" -> runShellToggle("settings put global low_power 1", "已通过系统底层接口开启省电模式")
            "power_saver_off" -> runShellToggle("settings put global low_power 0", "已通过系统底层接口关闭省电模式")
            "auto_rotate_on" -> writeSystemSettingOrShell(Settings.System.ACCELEROMETER_ROTATION, 1, "settings put system accelerometer_rotation 1", "已通过系统底层接口开启屏幕自动旋转")
            "auto_rotate_off" -> writeSystemSettingOrShell(Settings.System.ACCELEROMETER_ROTATION, 0, "settings put system accelerometer_rotation 0", "已通过系统底层接口关闭屏幕自动旋转")
            "auto_brightness_on" -> writeSystemSettingOrShell(Settings.System.SCREEN_BRIGHTNESS_MODE, 1, "settings put system screen_brightness_mode 1", "已通过系统底层接口开启自动亮度")
            "auto_brightness_off" -> writeSystemSettingOrShell(Settings.System.SCREEN_BRIGHTNESS_MODE, 0, "settings put system screen_brightness_mode 0", "已通过系统底层接口切换为手动亮度")
            "brightness_set" -> {
                val pct = (value ?: 60).coerceIn(1, 100)
                val rawVal = (pct * 255.0 / 100.0).roundToInt().coerceIn(1, 255)
                if (Settings.System.canWrite(app)) {
                    runCatching {
                        Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                        Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, rawVal)
                        "已通过系统 Settings.System 原生接口将屏幕亮度设为 $pct%"
                    }.getOrElse {
                        runShellToggle(
                            "settings put system screen_brightness_mode 0 && settings put system screen_brightness $rawVal",
                            "已通过系统底层接口将屏幕亮度设为 $pct%",
                        )
                    }
                } else {
                    runShellToggle(
                        "settings put system screen_brightness_mode 0 && settings put system screen_brightness $rawVal",
                        "已通过系统底层接口将屏幕亮度设为 $pct%",
                    )
                }
            }
            "brightness_up", "brightness_down" -> {
                val curRaw = runCatching {
                    Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                }.getOrDefault(128).coerceIn(1, 255)
                val curPct = (curRaw * 100.0 / 255.0).roundToInt().coerceIn(1, 100)
                val delta = if (act == "brightness_up") 20 else -20
                val nextPct = (curPct + delta).coerceIn(5, 100)
                control("brightness_set", nextPct)
            }
            "lock_screen" -> {
                when {
                    SolDeviceAdminReceiver.tryLockScreenNow(app) ->
                        "已通过系统设备管理器原生硬件接口立即锁屏"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        SolOsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) == true ->
                        "已通过系统无障碍全局锁屏接口立即锁屏"
                    else -> runShellToggle("input keyevent 26", "已通过系统底层按键接口锁屏")
                }
            }
            "torch_on", "flashlight_on" -> toggleTorch(true)
            "torch_off", "flashlight_off" -> toggleTorch(false)
            "assist", "system_assistant" -> launchBuiltInSystemAssistant()
            "quick_settings" -> {
                val ok = SolOsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS) == true
                if (ok) "已复用系统无障碍接口展开快捷设置面板" else "需要开启无障碍服务以展开快捷设置面板"
            }
            "notifications_shade" -> {
                val ok = SolOsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) == true
                if (ok) "已复用系统无障碍接口展开通知栏" else "需要开启无障碍服务以展开通知栏"
            }
            "timer_seconds" -> setDirectClockTimer((value ?: 60).coerceIn(1, 86_400))
            "clipboard_read" -> readClipboard()
            else -> runCatching { controlAudio(act, value) }.getOrElse {
                if (it is SecurityException) "系统拒绝调整音量/响铃模式（可能处于免打扰），该功能已在精简权限版中受限"
                else "系统音量控制异常：${it.javaClass.simpleName}"
            }
        }
        if (!outcome.startsWith("已")) return@withContext outcome
        val resolver=app.contentResolver
        fun observed():Boolean? = try {
            val expected=act.endsWith("_on")
            when(act) {
                "brightness_set" -> {
                    val expectedRaw=((value ?: 60).coerceIn(1,100)*255.0/100.0).roundToInt()
                    Settings.System.getInt(resolver,Settings.System.SCREEN_BRIGHTNESS_MODE)==Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL &&
                        kotlin.math.abs(Settings.System.getInt(resolver,Settings.System.SCREEN_BRIGHTNESS)-expectedRaw)<=1
                }
                "auto_rotate_on","auto_rotate_off" ->
                    (Settings.System.getInt(resolver,Settings.System.ACCELEROMETER_ROTATION)==1)==expected
                "wifi_on","wifi_off" -> app.getSystemService(WifiManager::class.java).isWifiEnabled==expected
                "airplane_on","airplane_off" -> (Settings.Global.getInt(resolver,Settings.Global.AIRPLANE_MODE_ON)==1)==expected
                "power_saver_on","power_saver_off" -> app.getSystemService(PowerManager::class.java).isPowerSaveMode==expected
                else -> null
            }
        } catch(_:Exception) { false }
        if(observed()!=false) return@withContext outcome
        for(ms in longArrayOf(50L,110L,200L,350L,500L)) {
            kotlinx.coroutines.delay(ms)
            if(observed()==true) return@withContext outcome
        }
        "状态待核验：系统已接收 $act，未读到目标状态，请先检查系统设置。"
    }

    private fun writeSystemSettingOrShell(key: String, intVal: Int, shellCmd: String, successMsg: String): String {
        if (Settings.System.canWrite(app)) {
            val ok = runCatching { Settings.System.putInt(app.contentResolver, key, intVal) }.getOrDefault(false)
            if (ok) return successMsg
        }
        return runShellToggle(shellCmd, successMsg)
    }

    private fun runShellToggle(cmd: String, successMsg: String): String {
        val res = shellRunner(cmd) ?: return "需要开启无线调试/后台助手以执行底层系统开关（$cmd）"
        return if (res.first == 0) successMsg
        else "系统底层指令返回码 ${res.first}：${res.second.take(120)}"
    }

    private fun runShellToggleWithFallback(primaryCmd: String, fallbackCmd: String, successMsg: String): String {
        val res = shellRunner(primaryCmd) ?: return "需要开启无线调试/后台助手以执行底层系统开关（$primaryCmd）"
        if (res.first == 0) return successMsg
        val fb = shellRunner(fallbackCmd)
        return if (fb != null && fb.first == 0) successMsg
        else "系统底层指令返回码 ${res.first}：${res.second.take(120)}"
    }

    private fun controlAudio(act: String, value: Int?): String {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "系统 AudioManager 不可用"
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return when (act) {
            "volume_up" -> {
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val step = ((value ?: 15).coerceIn(5, 50) * maxVol / 100.0).roundToInt().coerceAtLeast(1)
                val next = (cur + step).coerceAtMost(maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC)!=next) return "状态待核验：系统音量与目标值不符"
                "已调高媒体音量至 ${(next * 100f / maxVol).roundToInt()}%（$next/$maxVol）"
            }
            "volume_down" -> {
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val step = ((value ?: 15).coerceIn(5, 50) * maxVol / 100.0).roundToInt().coerceAtLeast(1)
                val next = (cur - step).coerceAtLeast(0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC)!=next) return "状态待核验：系统音量与目标值不符"
                "已调低媒体音量至 ${(next * 100f / maxVol).roundToInt()}%（$next/$maxVol）"
            }
            "volume_set" -> {
                val pct = (value ?: 50).coerceIn(0, 100)
                val next = (pct * maxVol / 100.0).roundToInt().coerceIn(0, maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC)!=next) return "状态待核验：系统音量与目标值不符"
                "已将媒体音量设为 ${pct}%（$next/$maxVol）"
            }
            "mute" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                runCatching { am.ringerMode = AudioManager.RINGER_MODE_SILENT }
                "已静音并切换静音模式"
            }
            "unmute", "ringer_normal" -> {
                runCatching { am.ringerMode = AudioManager.RINGER_MODE_NORMAL }
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (cur == 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 0.5f).roundToInt().coerceAtLeast(1), 0)
                "已恢复响铃模式（媒体音量 ${(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / maxVol).roundToInt()}%）"
            }
            "vibrate" -> {
                runCatching { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE }
                "已切换为振动模式"
            }
            else -> "不支持的系统底层控制指令：$act"
        }
    }

    private data class AlarmSpec(
        val hour: Int,
        val minute: Int,
        val label: String,
        val days: ArrayList<Int>?,
    )

    private fun startActivitySafely(intent: Intent, preferBg: Boolean = false): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (preferBg) {
            val uriStr = intent.dataString.orEmpty()
            if (uriStr.isNotBlank() && launchUriPreferringBg?.invoke(intent.action ?: Intent.ACTION_VIEW, uriStr) == true) {
                return true
            }
        }
        // Android 14-17 BAL-safe: AccessibilityService context is exempt when active, falling back to Application
        val a11y = SolOsAccessibilityService.instance
        if (a11y != null && runCatching { a11y.startActivity(intent); true }.getOrDefault(false)) return true
        return runCatching { app.startActivity(intent); true }.getOrDefault(false)
    }

    private fun parseCnOrArabicInt(token: String): Int? {
        val clean = token.trim()
        clean.toIntOrNull()?.let { return it }
        if (clean.isEmpty()) return null
        if (clean == "十") return 10
        if ('十' in clean) {
            val parts = clean.split('十', limit = 2)
            val tens = if (parts[0].isEmpty()) 1 else (CN_NUM_MAP[parts[0][0]] ?: return null)
            val ones = if (parts[1].isEmpty()) 0 else (CN_NUM_MAP[parts[1][0]] ?: return null)
            return tens * 10 + ones
        }
        var acc = 0
        for (ch in clean) {
            val d = CN_NUM_MAP[ch] ?: return null
            acc = acc * 10 + d
        }
        return acc
    }

    private fun parseAlarmSpec(raw: String): AlarmSpec? {
        val m = Regex(
            "^(?:请|帮我|给我|麻烦)?(?:设|设置|定|调|建|新建|加)(?:一个|个)?\\s*" +
                "((?:明天|明早|明晚|今天|今早|今晚|后天|每天|工作日|周末|早上|早晨|清晨|上午|凌晨|中午|下午|傍晚|晚上){0,3})\\s*" +
                "([0-9一二两三四五六七八九十]{1,3})\\s*(?:[:：点时])\\s*(半|一刻|三刻|[0-9零〇一二两三四五六七八九十]{1,3})?分?" +
                "(?:的)?\\s*([^，,。；;！!]{0,16}?)\\s*(?:的)?闹钟[。！!]?$",
        ).find(raw.trim()) ?: return null

        val dayPart = m.groupValues[1]
        var hour = parseCnOrArabicInt(m.groupValues[2]) ?: return null
        val minToken = m.groupValues[3]
        val label = m.groupValues[4].trim().removePrefix("叫我").removePrefix("提醒我").trim()
        val minute = when (minToken) {
            "半" -> 30
            "一刻" -> 15
            "三刻" -> 45
            "" -> 0
            else -> parseCnOrArabicInt(minToken) ?: return null
        }
        val isPm = dayPart.contains("下午") || dayPart.contains("晚上") || dayPart.contains("明晚") ||
            dayPart.contains("今晚") || dayPart.contains("傍晚")
        val isNoon = dayPart.contains("中午")
        if ((isPm && hour in 1..11) || (isNoon && hour in 1..5)) hour += 12
        if (dayPart.contains("凌晨") && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) return null

        val days = when {
            dayPart.contains("工作日") -> arrayListOf(
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY,
            )
            dayPart.contains("每天") -> arrayListOf(
                Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY,
            )
            else -> null
        }
        return AlarmSpec(hour, minute, label, days)
    }

    private fun executeAlarmSpec(spec: AlarmSpec): Pair<String, String>? {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, spec.hour)
            putExtra(AlarmClock.EXTRA_MINUTES, spec.minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (spec.label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, spec.label)
            if (spec.days != null) putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, spec.days)
        }
        if (!startActivitySafely(intent)) return null
        val hhmm = String.format(Locale.US, "%02d:%02d", spec.hour, spec.minute)
        val labelSuffix = if (spec.label.isNotBlank()) "（标签：${spec.label}）" else ""
        return "设置闹钟 $hhmm" to "已通过系统 AlarmClock 接口创建 $hhmm 闹钟$labelSuffix"
    }

    private fun parseDirectAlarmIntent(raw: String): Pair<String, String>? =
        parseAlarmSpec(raw)?.let(::executeAlarmSpec)

    private fun parseDirectDeepLinkIntent(raw: String): Pair<String, String>? {
        val clean = raw.trim()
        val dialMatch = Regex("^(?:请|帮我)?(?:给|拨打|打电话给?)\\s*([+\\d][\\d\\s-]{2,16})(?:打电话)?[。！!]?$").find(clean)
        if (dialMatch != null) {
            val num = dialMatch.groupValues[1].filter { it.isDigit() || it == '+' }
            if (num.length >= 3 && startActivitySafely(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))) {
                return "拨号 $num" to "已通过系统 ACTION_DIAL 接口调起拨号盘 ($num)"
            }
        }
        val navMatch = Regex(
            "^(?:请|帮我)?(?:用|打开)?(高德(?:地图)?|百度(?:地图)?|腾讯(?:地图)?)?(?:直接)?(?:导航到|导航去|开车去|路线规划到|去往|地图搜索|搜路线)(.{2,36}?)[。！!]?$",
        ).find(clean)
        if (navMatch != null) {
            val mapVendor = navMatch.groupValues[1]
            val place = navMatch.groupValues[2].trim()
            val encoded = URLEncoder.encode(place, "UTF-8")
            val uri = when {
                mapVendor.startsWith("百度") -> "baidumap://map/direction?destination=$encoded&mode=driving&src=sol.next"
                mapVendor.startsWith("腾讯") -> "qqmap://map/routeplan?type=drive&to=$encoded&referer=solnext"
                mapVendor.startsWith("高德") || resolvePackageWithBridgeAliases("高德地图") != null ->
                    "amapuri://route/plan/?sourceApplication=solnext&dname=$encoded&dev=0&t=0"
                else -> "geo:0,0?q=$encoded"
            }
            if (startActivitySafely(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), preferBg = true)) {
                val label = if (mapVendor.isNotBlank()) "$mapVendor 导航 → $place" else "地图导航 → $place"
                return label to "已通过路由 Deep-Link 直达导航至「$place」($uri)"
            }
        }
        val urlMatch = Regex("^(?:请|帮我)?(?:打开网址|访问网址|打开网页|访问)\\s*(https?://\\S+|[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/\\S*)?)[。！!]?$", RegexOption.IGNORE_CASE).find(clean)
        if (urlMatch != null) {
            val rawUrl = urlMatch.groupValues[1].trim()
            val fullUrl = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) rawUrl else "https://$rawUrl"
            if (startActivitySafely(Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl)), preferBg = true)) {
                return "打开网页" to "已通过系统 ACTION_VIEW 接口直达 $fullUrl"
            }
        }
        return null
    }

    /**
     * Resolves package names including missing aliases (`问道`, `盒马` -> `com.wudaokou.hippo`, `拼夕夕`, `b站`,
     * `xhs`, `高德`, `美团外卖`, OEM Clock / SMS / Dialer / Notes) before falling back to Accessibility service.
     */
    private fun resolvePackageWithBridgeAliases(rawTarget: String): Pair<String, String>? {
        val clean = rawTarget.trim()
        val low = clean.lowercase(Locale.ROOT)
        val directCandidates = BRIDGE_APP_ALIAS_CANDIDATES[low]
        if (directCandidates != null) {
            val pm = app.packageManager
            for ((pkg, display) in directCandidates) {
                val installed = runCatching { pm.getPackageInfo(pkg, 0) != null }.getOrDefault(false)
                if (installed) return pkg to display
            }
        }
        val canonicalAlias = BRIDGE_CANONICAL_REMAP[low] ?: clean
        return SolOsAccessibilityService.resolveInstalledPackage(app, canonicalAlias, allowPartial = false)
    }

    private fun parseDirectAppOrSettingsIntent(raw: String): Pair<String, String>? {
        val stopMatch = Regex("^(?:请|帮我)?(?:强制关闭|强行停止|杀掉|结束|关闭)(.{1,16}?)(?:应用|app)?[。！!]?$", RegexOption.IGNORE_CASE).find(raw)
        if (stopMatch != null) {
            val target = stopMatch.groupValues[1].trim()
            if (target.lowercase(Locale.ROOT) !in SYSTEM_TOGGLE_WORDS) {
                val pkg = resolvePackageWithBridgeAliases(target)
                if (pkg != null && pkg.first != app.packageName && SAFE_PACKAGE_NAME_REGEX.matches(pkg.first)) {
                    val res = shellRunner("am force-stop ${pkg.first}")
                    if (res != null && res.first == 0) {
                        return "强制关闭 ${pkg.second}" to "已通过系统 am force-stop 接口关闭「${pkg.second}」(${pkg.first})"
                    }
                }
            }
        }

        val settingsMap = mapOf(
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?(?:wifi|wi-fi|wlan|网络)设置(?:页面?)?[。！!]?$", RegexOption.IGNORE_CASE) to (Settings.ACTION_WIFI_SETTINGS to "Wi-Fi 设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?蓝牙设置(?:页面?)?[。！!]?$") to (Settings.ACTION_BLUETOOTH_SETTINGS to "蓝牙设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?电池设置(?:页面?)?[。！!]?$") to (Intent.ACTION_POWER_USAGE_SUMMARY to "电池设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?存储设置(?:页面?)?[。！!]?$") to (Settings.ACTION_INTERNAL_STORAGE_SETTINGS to "存储设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?显示设置(?:页面?)?[。！!]?$") to (Settings.ACTION_DISPLAY_SETTINGS to "显示设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?声音设置(?:页面?)?[。！!]?$") to (Settings.ACTION_SOUND_SETTINGS to "声音设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?(?:应用管理|应用列表|应用设置)(?:页面?)?[。！!]?$") to (Settings.ACTION_APPLICATION_SETTINGS to "应用管理"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?(?:通知设置|通知管理)(?:页面?)?[。！!]?$") to (Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS to "通知设置"),
            Regex("^(?:请|帮我)?(?:打开|进入)(?:系统)?设置(?:首页|页面?)?[。！!]?$") to (Settings.ACTION_SETTINGS to "系统设置"),
        )
        for ((rx, pair) in settingsMap) {
            if (rx.matches(raw)) {
                val (act, label) = pair
                val bgOk = launchUriPreferringBg?.invoke(act, null) == true
                if (bgOk) return "打开 $label" to "已在后台虚拟屏通过系统 Intent 接口直达「$label」"
                val ok = runCatching {
                    app.startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
                if (ok) return "打开 $label" to "已通过系统 Intent 接口直接打开「$label」"
            }
        }

        val openMatch = Regex("^(?:请|帮我)?(?:打开|启动)(.{1,16}?)[。！!]?$").find(raw)
        if (openMatch != null) {
            val target = openMatch.groupValues[1].trim()
            if (target.isNotEmpty() && target.lowercase(Locale.ROOT) !in SYSTEM_TOGGLE_WORDS &&
                !target.contains("并") && !target.contains("然后") && !target.contains("查") && !target.contains("看")
            ) {
                val resolved = resolvePackageWithBridgeAliases(target)
                if (resolved != null) {
                    val bgMsg = launchAppPreferringBg?.invoke(resolved.first)
                    if (!bgMsg.isNullOrBlank()) {
                        return "启动 ${resolved.second}" to bgMsg
                    }
                    val intent = app.packageManager.getLaunchIntentForPackage(resolved.first)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val ok = runCatching { app.startActivity(intent); true }.getOrDefault(false)
                        if (ok) return "启动 ${resolved.second}" to "已通过系统 PackageManager 接口直接启动「${resolved.second}」(${resolved.first})"
                    }
                }
            }
        }
        return null
    }

    private fun toggleTorch(on: Boolean): String = runCatching {
        val cam = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "设备不支持 CameraManager 手电筒接口"
        val id = cam.cameraIdList.firstOrNull { cid ->
            cam.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "当前设备未检测到闪光灯硬件"
        cam.setTorchMode(id, on)
        if (on) "已通过系统底层 CameraManager 接口打开手电筒" else "已通过系统底层 CameraManager 接口关闭手电筒"
    }.getOrElse { "手电筒控制异常：${it.javaClass.simpleName}" }

    private fun launchBuiltInSystemAssistant(): String = runCatching {
        val actions = listOf(Intent.ACTION_VOICE_COMMAND, Intent.ACTION_ASSIST)
        for (act in actions) {
            val intent = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = app.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolved != null && resolved.activityInfo?.packageName != app.packageName) {
                app.startActivity(intent)
                val label = runCatching { resolved.loadLabel(app.packageManager).toString() }.getOrDefault("系统自带 AI 助手")
                return "已复用手机系统接口直达「$label」($act)"
            }
        }
        "未检测到手机自带系统语音助手组件"
    }.getOrElse { "调用系统自带助手异常：${it.javaClass.simpleName}" }

    private fun setDirectClockTimer(seconds: Int): String = runCatching {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        if (!startActivitySafely(intent)) return "调用系统时钟倒计时接口失败"
        val label = if (seconds >= 60 && seconds % 60 == 0) "${seconds / 60} 分钟" else "${seconds} 秒"
        "已直接调用手机系统时钟接口创建 $label 倒计时（跳过冗余界面）"
    }.getOrElse { "调用系统时钟倒计时接口失败：${it.javaClass.simpleName}" }

    private fun readClipboard(): String = runCatching {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val txt = cm?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString()?.trim().orEmpty()
        if (txt.isNotBlank()) return "当前剪贴板内容：${txt.take(240)}"
        val shellClip = shellRunner("service call clipboard 2 i32 0")?.takeIf { it.first == 0 }?.second.orEmpty()
        val parsed = Regex("""'([^']{1,160})'""").findAll(shellClip).joinToString("") { it.groupValues[1] }
            .replace(".", "").trim()
        if (parsed.isNotBlank()) "当前剪贴板内容：${parsed.take(240)}"
        else "系统剪贴板当前为空或受后台隐私保护限制"
    }.getOrElse { "剪贴板读取异常" }

    private fun readRecentNotificationsSummary(): String? = runCatching {
        val senders = ai.sol.next.personal.SolNoticeListenerService.listReplyableSenders()
        val latest = ai.sol.next.personal.SolNoticeListenerService.peekLatestNoticeHint().trim()
        val parts = mutableListOf<String>()
        if (latest.isNotBlank()) parts += "• 最新通知：$latest"
        if (senders.isNotEmpty()) parts += "• 可快速回复联系人：${senders.take(6).joinToString("、")}"
        if (parts.isNotEmpty()) return parts.joinToString("\n")
        val connected = ai.sol.next.personal.SolNoticeListenerService.connected.value
        if (connected) return "当前通知栏暂无新的未读消息通知。"
        null
    }.getOrNull()

    /**
     * `< 1ms` local BigDecimal calculator supporting arithmetic (`+ - * / × ÷ () %`) and
     * natural Chinese discounts (`"3580打85折是多少"` / `"199打8折"`).
     */
    private fun parseDirectMathExpression(raw: String): Pair<String, String>? {
        val clean = raw.trim()
        val discountMatch = Regex(
            """^(?:请|帮我)?(?:算一下|计算|求)?\s*(\d+(?:\.\d+)?)\s*(?:元|块)?\s*打\s*(\d+(?:\.\d+)?)\s*折(?:是多少|等于多少|多少钱)?[？?。！!]?$""",
        ).find(clean)
        if (discountMatch != null) {
            val price = discountMatch.groupValues[1].toBigDecimalOrNull() ?: return null
            val rawDisc = discountMatch.groupValues[2]
            val discVal = rawDisc.toBigDecimalOrNull() ?: return null
            val factor = when {
                discVal > BigDecimal.ZERO && discVal < BigDecimal.TEN -> discVal.divide(BigDecimal.TEN, MathContext.DECIMAL64)
                discVal >= BigDecimal.TEN && discVal < BigDecimal(100) -> discVal.divide(BigDecimal(100), MathContext.DECIMAL64)
                else -> return null
            }
            val result = price.multiply(factor, MathContext.DECIMAL64)
                .setScale(2, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString()
            return "${price.toPlainString()} × ${rawDisc}折" to result
        }

        val mathMatch = Regex(
            """^(?:请|帮我)?(?:算一下|计算|算|求)(?:一下)?\s*([0-9.+\-*/×÷()（）%\s]{3,80})(?:等于多少|是多少|=)?[？?。！!]?$""",
        ).find(clean) ?: return null
        val exprRaw = mathMatch.groupValues[1].trim()
        if (!Regex("[+\\-*/×÷%]").containsMatchIn(exprRaw)) return null
        val normalized = exprRaw
            .replace('×', '*')
            .replace('÷', '/')
            .replace('（', '(')
            .replace('）', ')')
            .replace(" ", "")
        val evaluated = evalBigDecimalExpr(normalized) ?: return null
        val formatted = evaluated.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        return exprRaw to formatted
    }

    private class BigDecimalExprParser(private val expr: String) {
        private var pos = 0
        private fun peek(): Char = if (pos < expr.length) expr[pos] else '\u0000'
        fun parseAll(): BigDecimal? {
            val res = parseExpr()
            return if (pos != expr.length) null else res
        }
        private fun parseExpr(): BigDecimal {
            var left = parseTerm()
            while (peek() == '+' || peek() == '-') {
                val op = expr[pos++]
                val right = parseTerm()
                left = if (op == '+') left.add(right, MathContext.DECIMAL64) else left.subtract(right, MathContext.DECIMAL64)
            }
            return left
        }
        private fun parseTerm(): BigDecimal {
            var left = parseFactor()
            while (peek() == '*' || peek() == '/') {
                val op = expr[pos++]
                val right = parseFactor()
                left = if (op == '*') left.multiply(right, MathContext.DECIMAL64)
                else {
                    if (right.compareTo(BigDecimal.ZERO) == 0) throw ArithmeticException("div0")
                    left.divide(right, MathContext.DECIMAL64)
                }
            }
            return left
        }
        private fun parseFactor(): BigDecimal {
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '-') { pos++; return parseFactor().negate() }
            var v = if (peek() == '(') {
                pos++
                val inner = parseExpr()
                if (peek() != ')') throw IllegalArgumentException("unclosed")
                pos++
                inner
            } else {
                val start = pos
                while (peek().isDigit() || peek() == '.') pos++
                if (pos == start) throw IllegalArgumentException("nan")
                BigDecimal(expr.substring(start, pos))
            }
            if (peek() == '%') {
                pos++
                v = v.divide(BigDecimal(100), MathContext.DECIMAL64)
            }
            return v
        }
    }

    private fun evalBigDecimalExpr(expr: String): BigDecimal? = runCatching {
        BigDecimalExprParser(expr).parseAll()
    }.getOrNull()

    private fun parseNaturalTimerSeconds(raw: String): Int? {
        val clean = raw.trim()
        if (Regex("^(?:请|帮我)?(?:设|设置|定|开|来)(?:一个|个)?\\s*半\\s*小时(?:的)?(?:倒计时|计时器|后叫我|后提醒我)[。！!]?$").matches(clean)) {
            return 1800
        }
        val m = Regex(
            """^(?:请|帮我)?(?:(?:设|设置|定|开|来|开启)(?:一个|个)?\s*)?([0-9一二两三四五六七八九十]{1,3})\s*(小时|分钟|分|秒)(半)?(?:(?:零)?([0-9一二两三四五六七八九十]{1,3})\s*(分钟|分|秒))?(?:钟)?(?:(?:的)?(?:倒计时|计时器|定时)|后(?:叫我|提醒我))[。！!]?$""",
        ).find(clean) ?: return null
        val v1 = parseCnOrArabicInt(m.groupValues[1]) ?: return null
        val u1 = m.groupValues[2]
        val hasHalf = m.groupValues[3] == "半"
        var total = when (u1) {
            "小时" -> v1 * 3600 + if (hasHalf) 1800 else 0
            "分钟", "分" -> v1 * 60 + if (hasHalf) 30 else 0
            "秒" -> v1
            else -> return null
        }
        val v2Tok = m.groupValues[4]
        val u2 = m.groupValues[5]
        if (v2Tok.isNotBlank() && u2.isNotBlank()) {
            val v2 = parseCnOrArabicInt(v2Tok) ?: return null
            total += when (u2) {
                "分钟", "分" -> v2 * 60
                "秒" -> v2
                else -> 0
            }
        }
        return total.takeIf { it in 1..86_400 }
    }

    private fun parseDirectSystemOperation(raw: String): Triple<String, Int?, String>? {
        val timeoutMatch = Regex("^(?:请|帮我)?(?:把|将)?(?:自动)?(?:息屏|休眠|锁屏)时间(?:调到|设为|设置为|调整到|调至)\\s*(\\d{1,3})\\s*(分钟|分|秒)[。！!]?$").find(raw)
        if (timeoutMatch != null) {
            val n = timeoutMatch.groupValues[1].toIntOrNull() ?: return null
            val secs = if (timeoutMatch.groupValues[2].startsWith("分")) n * 60 else n
            if (secs in 15..1800) return Triple("screen_timeout_set", secs, "自动息屏设为 ${timeoutMatch.groupValues[1]}${timeoutMatch.groupValues[2]}")
        }
        val brightMatch = Regex("^(?:请|帮我)?(?:把|将)?(?:屏幕)?亮度(?:调到|设为|设置为|调整到|调至)\\s*(\\d{1,3})%?[。！!]?$").find(raw)
        if (brightMatch != null) {
            val pct = brightMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 100) ?: return null
            return Triple("brightness_set", pct, "亮度设为 $pct%")
        }
        parseNaturalTimerSeconds(raw)?.let { secs ->
            val label = if (secs >= 60 && secs % 60 == 0) "${secs / 60}分钟" else "${secs}秒"
            return Triple("timer_seconds", secs, "原生倒计时 $label")
        }
        return when {
            Regex("^(?:请|帮我)?(?:打开|开启|开)(?:wifi|wi-fi|wlan|无线网络)[。！!]?$", RegexOption.IGNORE_CASE).matches(raw) -> Triple("wifi_on", null, "开启 Wi-Fi")
            Regex("^(?:请|帮我)?(?:关闭|关掉|关)(?:wifi|wi-fi|wlan|无线网络)[。！!]?$", RegexOption.IGNORE_CASE).matches(raw) -> Triple("wifi_off", null, "关闭 Wi-Fi")
            Regex("^(?:请|帮我)?(?:打开|开启|开)蓝牙[。！!]?$").matches(raw) -> Triple("bluetooth_on", null, "开启蓝牙")
            Regex("^(?:请|帮我)?(?:关闭|关掉|关)蓝牙[。！!]?$").matches(raw) -> Triple("bluetooth_off", null, "关闭蓝牙")
            Regex("^(?:请|帮我)?(?:打开|开启|开)(?:移动数据|流量|蜂窝网络)[。！!]?$").matches(raw) -> Triple("data_on", null, "开启移动数据")
            Regex("^(?:请|帮我)?(?:关闭|关掉|关)(?:移动数据|流量|蜂窝网络)[。！!]?$").matches(raw) -> Triple("data_off", null, "关闭移动数据")
            Regex("^(?:请|帮我)?(?:打开|开启|开)飞行模式[。！!]?$").matches(raw) -> Triple("airplane_on", null, "开启飞行模式")
            Regex("^(?:请|帮我)?(?:关闭|关掉|关)飞行模式[。！!]?$").matches(raw) -> Triple("airplane_off", null, "关闭飞行模式")
            Regex("^(?:请|帮我)?(?:打开|开启|切到|切换为?)(?:深色模式|暗黑模式|夜间模式)[。！!]?$").matches(raw) -> Triple("dark_mode_on", null, "开启深色模式")
            Regex("^(?:请|帮我)?(?:关闭|关掉)(?:深色模式|暗黑模式|夜间模式)[。！!]?$").matches(raw) -> Triple("dark_mode_off", null, "切换浅色模式")
            Regex("^(?:请|帮我)?(?:打开|开启|切到|切换为?)(?:浅色模式|日间模式|亮色模式)[。！!]?$").matches(raw) -> Triple("dark_mode_off", null, "切换浅色模式")
            Regex("^(?:请|帮我)?(?:打开|开启)免打扰(?:模式)?[。！!]?$").matches(raw) -> Triple("dnd_on", null, "开启免打扰")
            Regex("^(?:请|帮我)?(?:关闭|关掉)免打扰(?:模式)?[。！!]?$").matches(raw) -> Triple("dnd_off", null, "关闭免打扰")
            Regex("^(?:请|帮我)?(?:打开|开启)省电模式[。！!]?$").matches(raw) -> Triple("power_saver_on", null, "开启省电模式")
            Regex("^(?:请|帮我)?(?:关闭|关掉)省电模式[。！!]?$").matches(raw) -> Triple("power_saver_off", null, "关闭省电模式")
            Regex("^(?:请|帮我)?(?:打开|开启)自动旋转[。！!]?$").matches(raw) -> Triple("auto_rotate_on", null, "开启自动旋转")
            Regex("^(?:请|帮我)?(?:关闭|关掉)自动旋转[。！!]?$").matches(raw) -> Triple("auto_rotate_off", null, "关闭自动旋转")
            Regex("^(?:请|帮我)?(?:把)?(?:屏幕)?亮度(?:调高|调亮|加大|升高)(?:一点)?[。！!]?$").matches(raw) -> Triple("brightness_up", null, "调高亮度")
            Regex("^(?:请|帮我)?(?:把)?(?:屏幕)?亮度(?:调低|调暗|减小|降低)(?:一点)?[。！!]?$").matches(raw) -> Triple("brightness_down", null, "调低亮度")
            Regex("^(?:请|帮我)?(?:把)?(?:屏幕)?亮度(?:调到最高|最亮|拉满)[。！!]?$").matches(raw) -> Triple("brightness_set", 100, "亮度设为 100%")
            Regex("^(?:请|帮我)?(?:打开|开启)自动亮度[。！!]?$").matches(raw) -> Triple("auto_brightness_on", null, "开启自动亮度")
            Regex("^(?:请|帮我)?(?:关闭|关掉)自动亮度[。！!]?$").matches(raw) -> Triple("auto_brightness_off", null, "关闭自动亮度")
            Regex("^(?:请|帮我)?(?:打开|开启)手电筒[。！!]?$").matches(raw) -> Triple("torch_on", null, "打开手电筒")
            Regex("^(?:请|帮我)?(?:关闭|关掉)手电筒[。！!]?$").matches(raw) -> Triple("torch_off", null, "关闭手电筒")
            Regex("^(?:请|帮我)?(?:立即)?(?:锁屏|锁定屏幕)[。！!]?$").matches(raw) -> Triple("lock_screen", null, "立即锁屏")
            Regex("^(?:请|帮我)?(?:呼出|打开|调用|唤醒)(?:手机自带)?(?:系统助手|语音助手|小爱同学|小布助手|蓝心小V|YOYO|Bixby)[。！!]?$", RegexOption.IGNORE_CASE).matches(raw) ->
                Triple("assist", null, "调用手机自带助手")
            Regex("^(?:请|帮我)?(?:展开|打开|下拉)(?:快捷设置|控制中心)[。！!]?$").matches(raw) ->
                Triple("quick_settings", null, "展开快捷设置")
            Regex("^(?:请|帮我)?(?:展开|打开|下拉)通知栏[。！!]?$").matches(raw) ->
                Triple("notifications_shade", null, "展开通知栏")
            else -> null
        }
    }

    private fun readDomain(domain: String): String = when (domain) {
        "battery" -> readBattery()
        "network" -> readNetwork()
        "storage" -> readStorage()
        "memory" -> readMemory()
        "audio" -> readAudio()
        "display" -> readDisplay()
        "bluetooth" -> readBluetooth()
        "device" -> readDevice()
        "apps" -> readInstalledAppsSummary()
        "usage" -> readRecentAppUsage()
        "admin" -> readAdminCapabilities()
        "weekday" -> {
            val now = java.time.LocalDate.now()
            "- **日期**：$now，${now.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.SIMPLIFIED_CHINESE)}"
        }
        else -> "- $domain: 未支持"
    }

    /** Queries the real latest foreground package using `PACKAGE_USAGE_STATS` (fallback when Accessibility is idle). */
    fun queryLatestForegroundPackageViaUsageStats(windowMs: Long = 120_000L): String {
        if (!SolPermissionBootstrap.hasUsageStatsPermission(app)) return ""
        return runCatching {
            val usm = app.getSystemService(UsageStatsManager::class.java) ?: return ""
            val now = System.currentTimeMillis()
            val events = usm.queryEvents((now - windowMs).coerceAtLeast(0L), now) ?: return ""
            val ev = UsageEvents.Event()
            var latestPkg = ""
            var latestTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                @Suppress("DEPRECATION")
                val isFg = ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                if (isFg && !ev.packageName.isNullOrBlank() && ev.timeStamp >= latestTs) {
                    latestPkg = ev.packageName
                    latestTs = ev.timeStamp
                }
            }
            latestPkg
        }.getOrDefault("")
    }

    private fun readRecentAppUsage(): String {
        if (!SolPermissionBootstrap.hasUsageStatsPermission(app)) {
            return "- **应用使用情况**：尚未授权使用情况访问权限（可在权限设置中一键开启）"
        }
        return runCatching {
            val usm = app.getSystemService(UsageStatsManager::class.java) ?: return "- **应用使用情况**：系统服务不可用"
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 24L * 3600L * 1000L, now)
                .orEmpty()
                .filter { it.totalTimeInForeground >= 60_000L }
                .sortedByDescending { it.totalTimeInForeground }
                .take(6)
            val fgNow = queryLatestForegroundPackageViaUsageStats()
            val pm = app.packageManager
            fun labelOf(pkg: String): String = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            val topText = stats.joinToString(" · ") { st ->
                val mins = (st.totalTimeInForeground / 60_000L).coerceAtLeast(1L)
                "${labelOf(st.packageName)}(${mins}分钟)"
            }.ifBlank { "暂无明显使用记录" }
            val fgPart = if (fgNow.isNotBlank()) "当前/最近活跃：${labelOf(fgNow)}($fgNow) | " else ""
            "- **应用使用情况**：${fgPart}近 24 小时常用：$topText"
        }.getOrElse { "- **应用使用情况**：读取异常" }
    }

    private fun readAdminCapabilities(): String {
        val sys = SolPermissionBootstrap.systemManagementAudit(app)
        val grantedLabels = sys.items.filter { it.granted }.map { it.title }
        val missingLabels = sys.items.filter { !it.granted }.map { it.title }
        val secureTag = if (sys.hasWriteSecureSettings) "WRITE_SECURE_SETTINGS ✓" else "WRITE_SECURE_SETTINGS 未授权"
        val shellTag = if (shellRunner("id") != null) "uid=2000 后台虚拟屏通道在线 ✓" else "uid=2000 未连接"
        return buildString {
            append("- **安卓系统管理权限（${sys.grantedCount}/${sys.totalCount}）**：")
            if (grantedLabels.isNotEmpty()) append("已就绪：").append(grantedLabels.joinToString("、"))
            if (missingLabels.isNotEmpty()) {
                if (grantedLabels.isNotEmpty()) append(" | ")
                append("待开启：").append(missingLabels.joinToString("、"))
            }
            append(" | ").append(secureTag).append(" · ").append(shellTag)
        }
    }

    private fun readBattery(): String = runCatching {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100f / scale).roundToInt()
        else bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1

        val statusCode = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val statusText = when {
            statusCode == BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
            statusCode == BatteryManager.BATTERY_STATUS_FULL -> "已充满"
            statusCode == BatteryManager.BATTERY_STATUS_DISCHARGING -> "未充电（使用电池中）"
            statusCode == BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未在充电"
            runCatching { bm?.isCharging == true }.getOrDefault(false) -> "充电中"
            else -> "未知"
        }
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugText = when {
            plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "交流电源"
            plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "USB 供电"
            plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "无线充电"
            else -> ""
        }
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempPart = if (tempTenths > -500 && tempTenths < 1200) " · 温度 ${String.format(Locale.US, "%.1f", tempTenths / 10.0)}°C" else ""
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val saveMode = if (pm?.isPowerSaveMode == true) " · 省电模式已开启" else ""
        val plugSuffix = if (plugText.isNotEmpty()) "（$plugText）" else ""
        val pctStr = if (pct >= 0) "$pct%" else "未知"
        "- **电池电量**：$pctStr · $statusText$plugSuffix$tempPart$saveMode"
    }.getOrElse { "- **电池电量**：读取异常（${it.javaClass.simpleName}）" }

    private fun readNetwork(): String = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wm = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val airplane = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)
        val wifiEnabled = runCatching { wm?.isWifiEnabled == true }.getOrDefault(false)

        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val transports = mutableListOf<String>()
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports += "Wi-Fi"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports += "蜂窝移动网络"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports += "以太网"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports += "VPN"
        }
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val downMbps = caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 }?.let { it / 1000 }

        @Suppress("DEPRECATION")
        val wifiInfo = runCatching { wm?.connectionInfo }.getOrNull()
        val rawSsid = wifiInfo?.ssid?.trim('"')?.takeIf {
            it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true)
        }
        val linkSpeed = wifiInfo?.linkSpeed?.takeIf { it > 0 }

        val parts = mutableListOf<String>()
        parts += if (transports.isNotEmpty()) "已连接 ${transports.joinToString("+")}" else "当前无活跃网络连接"
        if (validated) parts += "互联网已连通" else if (hasInternet) parts += "已接入网络"
        parts += if (wifiEnabled) "Wi-Fi 已开启" else "Wi-Fi 已关闭"
        if (rawSsid != null) parts += "SSID：$rawSsid"
        if (linkSpeed != null) parts += "链路 ${linkSpeed} Mbps"
        else if (downMbps != null) parts += "下行带宽约 ${downMbps} Mbps"
        if (airplane) parts += "飞行模式已开启"
        "- **网络状态**：${parts.joinToString(" · ")}"
    }.getOrElse { "- **网络状态**：读取异常（${it.javaClass.simpleName}）" }

    private fun readStorage(): String = runCatching {
        val stat = StatFs(Environment.getDataDirectory().path)
        val totalBytes = stat.totalBytes.coerceAtLeast(1L)
        val freeBytes = stat.availableBytes.coerceAtLeast(0L)
        val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
        val gb = 1024.0 * 1024.0 * 1024.0
        val usedPct = (usedBytes * 100.0 / totalBytes).roundToInt()
        "- **存储空间**：已用 ${String.format(Locale.US, "%.1f", usedBytes / gb)} GB / 总计 ${String.format(Locale.US, "%.1f", totalBytes / gb)} GB（剩余 ${String.format(Locale.US, "%.1f", freeBytes / gb)} GB · 使用率 $usedPct%）"
    }.getOrElse { "- **存储空间**：读取异常" }

    private fun readMemory(): String = runCatching {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return "- **运行内存**：不可用"
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.totalMem <= 0L) return "- **运行内存**：未知"
        val gb = 1024.0 * 1024.0 * 1024.0
        val total = info.totalMem / gb
        val avail = info.availMem / gb
        val used = (info.totalMem - info.availMem).coerceAtLeast(0L) / gb
        val low = if (info.lowMemory) " · 内存紧张" else " · 流畅充裕"
        "- **运行内存 (RAM)**：可用 ${String.format(Locale.US, "%.2f", avail)} GB / 总计 ${String.format(Locale.US, "%.2f", total)} GB（已用 ${String.format(Locale.US, "%.2f", used)} GB$low）"
    }.getOrElse { "- **运行内存**：读取异常" }

    private fun readAudio(): String = runCatching {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "- **音量与声音**：不可用"
        fun pct(stream: Int): Int {
            val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            return (am.getStreamVolume(stream) * 100f / max).roundToInt()
        }
        val ringer = when (am.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "静音"
            AudioManager.RINGER_MODE_VIBRATE -> "振动"
            else -> "响铃"
        }
        "- **声音与音量**：模式 $ringer · 媒体 ${pct(AudioManager.STREAM_MUSIC)}% · 铃声 ${pct(AudioManager.STREAM_RING)}% · 闹钟 ${pct(AudioManager.STREAM_ALARM)}%"
    }.getOrElse { "- **声音与音量**：读取异常" }

    private fun readDisplay(): String = runCatching {
        val raw = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        val mode = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
        val pct = if (raw in 0..255) "${(raw * 100f / 255f).roundToInt()}%" else "未知"
        val autoText = if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) "自动亮度已开启" else "手动亮度"
        "- **屏幕显示**：当前亮度 $pct · $autoText"
    }.getOrElse { "- **屏幕显示**：读取异常" }

    private fun readBluetooth(): String {
        val adapterState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled
            }.getOrNull()
        } else {
            null
        }
        val stateText = when (adapterState) {
            true -> "已开启"
            false -> "已关闭"
            null -> {
                val globalVal = runCatching {
                    Settings.Global.getInt(app.contentResolver, Settings.Global.BLUETOOTH_ON, -1)
                }.getOrDefault(-1)
                when {
                    globalVal > 0 -> "已开启"
                    globalVal == 0 -> "已关闭"
                    else -> "设备不支持蓝牙或状态未知"
                }
            }
        }
        return "- **蓝牙状态**：$stateText"
    }

    private fun readDevice(): String =
        "- **设备信息**：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · 安全补丁 ${Build.VERSION.SECURITY_PATCH}"

    private fun readInstalledAppsSummary(): String = runCatching {
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val count = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL).size
        "- **已安装应用**：共检测到 $count 个可启动应用"
    }.getOrElse { "- **已安装应用**：读取异常" }

    private fun parseDirectAudioControl(raw: String): Triple<String, Int?, String>? {
        val lower = raw.lowercase(Locale.ROOT)
        if ("闹钟" in lower || "定时" in lower || "提醒" in lower) return null
        val setMatch = Regex("^(?:请|帮我)?(?:把|将)?(?:媒体)?音量(?:调到|设为|设置为|调整到|调至)\\s*(\\d{1,3})%?[。！!]?$").matchEntire(raw)
        if (setMatch != null) {
            val pct = setMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return Triple("volume_set", pct, "设置音量 $pct%")
        }
        return when {
            Regex("^(?:请|帮我)?(?:把手机|手机)?(?:开启|设为|切到|切换为?)?静音(?:模式)?[。！!]?$").matches(raw) ->
                Triple("mute", null, "一键静音")
            Regex("^(?:请|帮我)?(?:取消静音|恢复响铃|打开声音|恢复声音)[。！!]?$").matches(raw) ->
                Triple("unmute", null, "恢复响铃")
            Regex("^(?:请|帮我)?(?:切到|切换为?|开启)?振动(?:模式)?[。！!]?$").matches(raw) ->
                Triple("vibrate", null, "切换振动")
            Regex("^(?:请|帮我)?(?:把)?(?:媒体)?音量(?:调高|调大|加大|升高)(?:一点)?[。！!]?$").matches(raw) ->
                Triple("volume_up", 15, "调高音量")
            Regex("^(?:请|帮我)?(?:把)?(?:媒体)?音量(?:调低|调小|减小|降低)(?:一点)?[。！!]?$").matches(raw) ->
                Triple("volume_down", 15, "调低音量")
            Regex("^(?:请|帮我)?(?:把)?(?:媒体)?音量(?:调到最大|最大|拉满)[。！!]?$").matches(raw) ->
                Triple("volume_set", 100, "音量设为 100%")
            Regex("^(?:请|帮我)?(?:把)?(?:媒体)?音量(?:调到最小|最小)[。！!]?$").matches(raw) ->
                Triple("volume_set", 0, "音量设为 0%")
            else -> null
        }
    }

    private fun canonicalDomain(raw: String): String? = when (raw) {
        "battery", "电池", "电量" -> "battery"
        "network", "wifi", "wlan", "网络" -> "network"
        "storage", "存储" -> "storage"
        "memory", "ram", "内存" -> "memory"
        "audio", "sound", "volume", "音量", "声音" -> "audio"
        "display", "brightness", "亮度", "显示" -> "display"
        "bluetooth", "蓝牙" -> "bluetooth"
        "device", "about", "设备", "型号" -> "device"
        "apps", "应用" -> "apps"
        "usage", "使用情况", "使用时长", "活跃应用" -> "usage"
        "admin", "管理员", "系统管理", "权限" -> "admin"
        else -> null
    }

    private fun domainLabel(domain: String): String = when (domain) {
        "battery" -> "电池电量"
        "network" -> "网络状态"
        "storage" -> "存储空间"
        "memory" -> "运行内存"
        "audio" -> "音量模式"
        "display" -> "屏幕亮度"
        "bluetooth" -> "蓝牙状态"
        "device" -> "设备信息"
        "apps" -> "已装应用"
        "admin" -> "系统管理员权限"
        "weekday" -> "日期"
        else -> domain
    }

    private fun parseDirectContactQuery(raw: String): String? {
        val m = CONTACT_DIRECT_QUERY_REGEX.matchEntire(raw.trim()) ?: return null
        return m.groupValues[1].trim().trim('"', '“', '”', '「', '」', '的', ' ')
    }

    private fun parseDirectNotificationReply(raw: String): Pair<String, String>? {
        val m = DIRECT_REPLY_REGEX.matchEntire(raw.trim()) ?: return null
        val sender = m.groupValues[1].trim().trim('"', '“', '”', '「', '」', ' ')
        val msg = m.groupValues[2].trim().trim('"', '“', '”', '「', '」')
        if (sender.length !in 1..20 || msg.isEmpty() || msg.length > 200) return null
        return sender to msg
    }

    companion object {
        private val CONTACT_DIRECT_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:查一下|查询|查找|看看|告诉我)?([^\s电话号码联系]{1,12})?(?:的)?(?:手机号|电话号码|联系方式|通讯录电话)(?:是多少|是什么)?[？?]?$""",
        )
        private val CALENDAR_DIRECT_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:查一下|查看|看看|告诉我)?(?:今天|今日|明天|近期|本周|这周|一周)?(?:有什么|的)?(?:日程|日历|会议安排|待办日程)[？?]?$""",
        )
        private val SMS_DIRECT_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:读一下|读取|查看|看看)?(?:最新|最近|刚才)?(?:几条)?(?:短信|收件箱短信)[？?]?$""",
        )
        private val DIRECT_REPLY_REGEX = Regex(
            """^(?:请|帮我|麻烦)?(?:直接)?(?:回复|回一下|回个消息给|给)([^\s：:说回复]{1,18})(?:回复|回消息|说)?[：:\s]+(.+)$""",
        )
        private val OTP_DIRECT_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:读取|查看|获取|告诉我|查一下)?(?:最新|刚才|刚刚)?(?:短信|通知)?(?:验证码|校验码|动态码|otp)(?:是多少|是什么)?[？?]?$""",
            RegexOption.IGNORE_CASE,
        )
        private val CN_NUM_MAP = mapOf(
            '零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
            '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        private val NOTIFICATION_SUMMARY_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:看|查看|读|念|查)(?:一下)?(?:最新|最近|手机)?通知(?:栏)?(?:有什么(?:新)?消息|消息|内容)?[。？?]?$""",
        )
        private val CLIPBOARD_READ_QUERY_REGEX = Regex(
            """^(?:请|帮我)?(?:看|查|读|查看|读取)(?:一下)?(?:我的)?(?:剪贴板|剪切板)(?:里|内容)?(?:是什么|有什么)?[？?。]?$""",
        )
        private val BRIDGE_APP_ALIAS_CANDIDATES: Map<String, List<Pair<String, String>>> = mapOf(
            "问道" to listOf("com.gbits.atm" to "问道"),
            "问道手游" to listOf("com.gbits.atm" to "问道"),
            "盒马" to listOf("com.wudaokou.hippo" to "盒马"),
            "盒马鲜生" to listOf("com.wudaokou.hippo" to "盒马"),
            "时钟" to listOf(
                "com.google.android.deskclock" to "时钟",
                "com.miui.clock" to "时钟",
                "com.oplus.alarmclock" to "时钟",
                "com.coloros.alarmclock" to "时钟",
                "com.hihonor.deskclock" to "时钟",
                "com.huawei.deskclock" to "时钟",
                "com.sec.android.app.clockpackage" to "时钟",
                "com.meizu.flyme.alarmclock" to "时钟",
                "com.android.deskclock" to "时钟",
            ),
            "闹钟" to listOf(
                "com.google.android.deskclock" to "时钟",
                "com.miui.clock" to "时钟",
                "com.oplus.alarmclock" to "时钟",
                "com.coloros.alarmclock" to "时钟",
                "com.hihonor.deskclock" to "时钟",
                "com.huawei.deskclock" to "时钟",
                "com.sec.android.app.clockpackage" to "时钟",
                "com.meizu.flyme.alarmclock" to "时钟",
                "com.android.deskclock" to "时钟",
            ),
            "短信" to listOf(
                "com.google.android.apps.messaging" to "短信",
                "com.android.mms" to "短信",
                "com.samsung.android.messaging" to "短信",
                "com.miui.mms" to "短信",
                "com.huawei.message" to "短信",
            ),
            "信息" to listOf(
                "com.google.android.apps.messaging" to "短信",
                "com.android.mms" to "短信",
                "com.samsung.android.messaging" to "短信",
                "com.miui.mms" to "短信",
                "com.huawei.message" to "短信",
            ),
            "电话" to listOf(
                "com.google.android.dialer" to "电话",
                "com.android.dialer" to "电话",
                "com.samsung.android.dialer" to "电话",
                "com.android.contacts" to "电话",
            ),
            "拨号" to listOf(
                "com.google.android.dialer" to "电话",
                "com.android.dialer" to "电话",
                "com.samsung.android.dialer" to "电话",
            ),
            "备忘录" to listOf(
                "com.miui.notes" to "备忘录",
                "com.coloros.note" to "备忘录",
                "com.huawei.notepad" to "备忘录",
                "com.hihonor.notepad" to "备忘录",
                "com.samsung.android.app.notes" to "备忘录",
                "com.google.android.keep" to "备忘录",
            ),
            "便签" to listOf(
                "com.miui.notes" to "便签",
                "com.coloros.note" to "便签",
                "com.huawei.notepad" to "便签",
                "com.hihonor.notepad" to "便签",
            ),
        )
        private val BRIDGE_CANONICAL_REMAP: Map<String, String> = mapOf(
            "拼夕夕" to "拼多多",
            "b站" to "哔哩哔哩",
            "小破站" to "哔哩哔哩",
            "xhs" to "小红书",
            "高德" to "高德地图",
            "美团外卖" to "美团外卖",
            "闲鱼" to "闲鱼",
            "日历" to "日历",
        )
        private val SAFE_PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")
        private val COMPOUND_SPLIT_REGEX = Regex(
            "\\s*(?:[，,;；、]|并且|然后|同时|顺便|以及|(?<=.{2})并(?=(?:把|将|开|打|关|调|设|定|静|切|查|看|读|按|在|告诉))|再(?=(?:打开|开启|查看|查|关闭|关掉|静音|调|设|定))|\\band\\b)\\s*",
            RegexOption.IGNORE_CASE,
        )
        private val SYSTEM_TOGGLE_WORDS = setOf(
            "wifi", "wi-fi", "wlan", "蓝牙", "手电筒", "飞行模式", "移动数据", "流量",
            "深色模式", "暗黑模式", "浅色模式", "免打扰", "省电模式", "自动旋转", "自动亮度",
            "无线网络", "蜂窝网络", "静音", "振动", "锁屏",
        )
    }
}
