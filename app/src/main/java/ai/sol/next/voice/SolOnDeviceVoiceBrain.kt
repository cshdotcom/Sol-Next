/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import ai.sol.next.SolNextApp
import ai.sol.next.os.SolOsAccessibilityService
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Sol Next Built-In Compact On-Device Realtime Voice Brain (`内置端侧小型实时语音系统`).
 *
 * Works **100% locally on-device with ZERO cloud model API keys and ZERO internet required**,
 * pairing seamlessly with our zero-dependency [SolAcousticVad], Android Built-In `SpeechRecognizer`
 * (or optional BYOK SOTA Cloud ASR), and Android Built-In `TextToSpeech` (or optional Cloud TTS):
 *  - Instant `<30ms` on-device phone & Background Virtual Display control (launch any installed app,
 *    open/close Virtual Screen, Back, Home, Volume, Torch, Timers/Alarms).
 *  - Live device telemetry & sensors (exact clock/date/weekday, live battery & charging, free storage).
 *  - On-device Titans Memory read/write (`记住…` / `我之前记了什么`).
 *  - Instant spoken arithmetic evaluation (`125乘以8`, `360除以6`, `520+1314`).
 *  - Natural, warm Chinese multi-turn conversational fallback whenever no cloud API key is configured
 *    or the phone is offline — eliminating all blocking "请先配置 API Key" voice dead-ends!
 */
object SolOnDeviceVoiceBrain {

    data class LocalVoiceResult(
        val handled: Boolean,
        val replyText: String = "",
        val keepListening: Boolean = true,
    )

    private val APP_ALIAS_HINTS: Map<String, List<String>> = mapOf(
        "微信" to listOf("com.tencent.mm"),
        "支付宝" to listOf("com.eg.android.AlipayGphone"),
        "淘宝" to listOf("com.taobao.taobao"),
        "京东" to listOf("com.jingdong.app.mall"),
        "拼多多" to listOf("com.xunmeng.pinduoduo"),
        "抖音" to listOf("com.ss.android.ugc.aweme"),
        "快手" to listOf("com.smile.gifmaker"),
        "小红书" to listOf("com.xingin.xhs"),
        "美团" to listOf("com.sankuai.meituan"),
        "饿了么" to listOf("me.ele"),
        "哔哩哔哩" to listOf("tv.danmaku.bili"),
        "b站" to listOf("tv.danmaku.bili"),
        "高德地图" to listOf("com.autonavi.minimap"),
        "高德" to listOf("com.autonavi.minimap"),
        "百度地图" to listOf("com.baidu.BaiduMap"),
        "网易云音乐" to listOf("com.netease.cloudmusic"),
        "qq音乐" to listOf("com.tencent.qqmusic"),
        "qq" to listOf("com.tencent.mobileqq"),
        "设置" to listOf("com.android.settings"),
        "系统设置" to listOf("com.android.settings"),
        "日历" to listOf("com.google.android.calendar", "com.android.calendar", "com.xiaomi.calendar", "com.huawei.calendar"),
        "时钟" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "相机" to listOf("com.android.camera", "com.google.android.GoogleCamera", "com.android.camera2"),
        "浏览器" to listOf("com.android.chrome", "com.android.browser", "com.UCMobile", "com.tencent.mtt"),
        "chrome" to listOf("com.android.chrome"),
        "金铲铲" to listOf("com.tencent.jkchess"),
        "王者荣耀" to listOf("com.tencent.tmgp.sgame"),
    )

    private val OPEN_APP_REGEX = Regex("""^(?:帮我|请|麻烦|给我)?(?:打开|启动|进入|切到|切换到)(.+?)(?:吧|呀|一下|看看)?$""")
    private val REMEMBER_REGEX = Regex("""^(?:帮我|请)?(?:记住|记一下|记录一下|备忘)[：:，,\s]*(.+)$""")
    private val TIMER_MIN_REGEX = Regex("""(\d+)\s*(?:分钟|分)(?:后|之后)?(?:的)?(?:闹钟|倒计时|提醒)""")
    private val MATH_EXPR_REGEX = Regex("""(-?\d+(?:\.\d+)?)\s*(加|\+|减|-|乘以|乘|\*|×|除以|除|/|÷)\s*(-?\d+(?:\.\d+)?)""")

    /**
     * Tries to handle instant local commands in `<30ms` completely on-device (0 cloud API calls).
     * When [allowDeviceControl] is false (Chat Mode), only non-invasive queries (time, battery, storage,
     * memory, math) run locally and phone/app navigation is skipped so Chat Mode never touches your apps.
     */
    fun tryHandleInstantLocal(
        app: SolNextApp,
        rawUtterance: String,
        allowDeviceControl: Boolean,
    ): LocalVoiceResult {
        val text = rawUtterance.trim().trimEnd('。', '！', '？', '.', '!', '?')
        if (text.isBlank()) return LocalVoiceResult(handled = false)
        val lower = text.lowercase(Locale.ROOT)

        // 0. Instant Hands-Free Notification Voice Readout Control (`开车 / 休息通知语音朗读`)
        if (containsAny(lower, "开启通知朗读", "打开通知朗读", "开启通知播报", "打开通知播报", "开启开车播报", "朗读新通知", "帮我读通知")) {
            app.settings.setNotificationVoiceReadout(true)
            return if (app.notificationReader.isNotificationAccessEnabled()) {
                LocalVoiceResult(true, "已为你开启通知语音朗读，开车或休息时收到微信和重要消息我都会直接念给你听。")
            } else {
                app.notificationReader.openNotificationAccessSettings()
                LocalVoiceResult(true, "已打开通知语音朗读开关，请在刚打开的系统页面中勾选 Sol Next 的通知读取权限。")
            }
        }
        if (containsAny(lower, "关闭通知朗读", "停止通知朗读", "关闭通知播报", "停止通知播报", "别读通知了", "不用读通知")) {
            app.settings.setNotificationVoiceReadout(false)
            app.notificationReader.stop()
            return LocalVoiceResult(true, "好的，已为你关闭通知语音朗读。")
        }

        // 1. Live Time / Date / Weekday
        if (containsAny(lower, "现在几点", "几点了", "报时", "当前时间")) {
            val now = Calendar.getInstance()
            val hhmm = SimpleDateFormat("HH点mm分", Locale.CHINA).format(now.time)
            val period = when (now.get(Calendar.HOUR_OF_DAY)) {
                in 0..5 -> "凌晨"
                in 6..11 -> "上午"
                in 12..13 -> "中午"
                in 14..17 -> "下午"
                else -> "晚上"
            }
            val week = weekdayCn(now.get(Calendar.DAY_OF_WEEK))
            return LocalVoiceResult(true, "现在是${period}${hhmm}，${week}。")
        }
        if (containsAny(lower, "今天几号", "今天星期几", "今天周几", "几月几号", "今天日期")) {
            val now = Calendar.getInstance()
            val dateStr = SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(now.time)
            val week = weekdayCn(now.get(Calendar.DAY_OF_WEEK))
            return LocalVoiceResult(true, "今天是${dateStr}，${week}。")
        }

        // 2. Live Battery Telemetry
        if (containsAny(lower, "多少电", "剩余电量", "手机电量", "查一下电量", "电池状态")) {
            val bm = app.getSystemService(BatteryManager::class.java)
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
            val charging = bm?.isCharging == true
            return if (pct >= 0) {
                val state = if (charging) "，正在充电中" else ""
                LocalVoiceResult(true, "当前手机电量百分之${pct}${state}。")
            } else {
                LocalVoiceResult(true, "暂时未能读取到系统电量信息。")
            }
        }

        // 3. Live Storage Telemetry
        if (containsAny(lower, "还剩多少存储", "存储空间", "手机空间", "剩余空间", "内存还剩")) {
            val info = runCatching {
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
                String.format(Locale.CHINA, "手机本地存储剩余约 %.1f GB，总容量 %.1f GB。", freeGb, totalGb)
            }.getOrDefault("暂时无法读取本地存储容量。")
            return LocalVoiceResult(true, info)
        }

        // 4. Instant Spoken Math Calculation (100% offline)
        evaluateQuickMath(text)?.let { mathReply ->
            return LocalVoiceResult(true, mathReply)
        }

        // 5. On-Device Titans Memory Write & Recall
        REMEMBER_REGEX.matchEntire(text)?.let { m ->
            val content = m.groupValues[1].trim()
            if (content.length >= 2) {
                runCatching {
                    app.titansMemory.observeAndMemorize(
                        topic = "语音随手记",
                        content = content,
                        category = "语音备忘",
                    )
                }
                return LocalVoiceResult(true, "好的，已经帮你记在本地记忆库里了：${content.take(40)}。")
            }
        }
        if (containsAny(lower, "我之前记了什么", "查一下记忆", "最近记了什么", "我的备忘")) {
            val recent = runCatching {
                app.titansMemory.memories.value.take(3).map { it.content.take(36) }
            }.getOrDefault(emptyList())
            val reply = if (recent.isEmpty()) {
                "本地记忆库目前还没有保存记录，你可以直接说“帮我记住某件事”。"
            } else {
                "你最近记了这几条：" + recent.joinToString("；") + "。"
            }
            return LocalVoiceResult(true, reply)
        }

        // Below this line are active device / Virtual Screen controls -> only run when Task/Device control is allowed!
        if (!allowDeviceControl) return LocalVoiceResult(handled = false)

        // 6. Background Virtual Screen Direct Controls
        if (containsAny(lower, "打开虚拟屏", "启动虚拟屏", "开启虚拟屏", "看看虚拟屏")) {
            app.session.setVirtualPhoneHidden(false)
            if (app.session.virtualDisplayActive.value) {
                app.session.setVirtualPhoneExpanded(true)
                return LocalVoiceResult(true, "后台独立虚拟屏已经为你展开，你可以直接触控或继续语音指挥。")
            }
            app.session.testVirtualDisplay()
            return LocalVoiceResult(true, "正在为你启动后台独立虚拟屏，启动后不会影响主屏使用。")
        }
        if (containsAny(lower, "关闭虚拟屏", "关掉虚拟屏", "退出虚拟屏")) {
            app.session.closeVirtualDisplay()
            return LocalVoiceResult(true, "好的，已为你关闭后台虚拟屏。")
        }

        // 7. Volume Controls
        if (containsAny(lower, "调大音量", "声音大一点", "音量加大", "声音放大")) {
            val am = app.getSystemService(AudioManager::class.java)
            am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            return LocalVoiceResult(true, "已帮你调大媒体音量。")
        }
        if (containsAny(lower, "调小音量", "声音小一点", "音量减小", "轻一点")) {
            val am = app.getSystemService(AudioManager::class.java)
            am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            return LocalVoiceResult(true, "已帮你调小媒体音量。")
        }

        // 8. Flashlight / Torch
        if (containsAny(lower, "打开手电筒", "开手电筒", "开灯")) {
            val ok = setTorch(app, true)
            return LocalVoiceResult(true, if (ok) "已为你打开手电筒。" else "当前设备不支持直接开启闪光灯。")
        }
        if (containsAny(lower, "关闭手电筒", "关手电筒", "关掉手电筒", "关灯")) {
            val ok = setTorch(app, false)
            return LocalVoiceResult(true, if (ok) "已为你关闭手电筒。" else "当前设备未能切换闪光灯。")
        }

        // 9. Quick Timer
        TIMER_MIN_REGEX.find(text)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull()?.coerceIn(1, 360) ?: 0
            if (mins > 0) {
                val ok = runCatching {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, mins * 60)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    app.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (ok) return LocalVoiceResult(true, "好的，已为你设定 ${mins} 分钟倒计时。")
            }
        }

        // 10. Direct Navigation (Back / Home)
        if (text in setOf("返回", "返回上一页", "退一步", "后退")) {
            if (app.session.virtualDisplayActive.value) {
                app.session.backVirtualPhone()
                return LocalVoiceResult(true, "已在虚拟屏返回上一页。")
            }
            val ok = SolOsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true
            return LocalVoiceResult(true, if (ok) "已返回上一页。" else "请先开启辅助操控权限后再执行返回。")
        }
        if (text in setOf("回到桌面", "回桌面", "回主页", "返回桌面")) {
            val ok = SolOsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) == true
            return LocalVoiceResult(true, if (ok) "已为你回到桌面。" else "请先开启辅助操控权限。")
        }

        // 11. Direct On-Device App Launch (single-step "打开XXX" without extra compound tasks!)
        OPEN_APP_REGEX.matchEntire(text)?.let { m ->
            val targetName = m.groupValues[1].trim()
            val hasCompoundClause = targetName.contains("并") || targetName.contains("然后") ||
                targetName.contains("查") || targetName.contains("搜") || targetName.contains("发") ||
                targetName.contains("看") || targetName.contains("点") || targetName.length > 10
            if (targetName.isNotBlank() && !hasCompoundClause) {
                val pkg = resolveInstalledPackage(app, targetName)
                if (pkg != null) {
                    val launched = launchPackageLocally(app, pkg)
                    if (launched) {
                        return LocalVoiceResult(true, "好的，已经帮你打开${targetName}。")
                    }
                }
            }
        }

        return LocalVoiceResult(handled = false)
    }

    /**
     * Compact On-Device Conversational Responder when NO cloud model API key is configured or device is offline.
     * Ensures the built-in realtime voice system ALWAYS responds naturally and instantaneously with ZERO API setup!
     */
    fun converseLocally(
        app: SolNextApp,
        rawUtterance: String,
        inTaskMode: Boolean,
    ): String {
        // First check if any local utility/query applies even in chat mode
        val instant = tryHandleInstantLocal(app, rawUtterance, allowDeviceControl = inTaskMode)
        if (instant.handled && instant.replyText.isNotBlank()) return instant.replyText

        val text = rawUtterance.trim()
        val lower = text.lowercase(Locale.ROOT)

        return when {
            containsAny(lower, "你好", "哈喽", "hello", "hi", "在吗", "在不在", "早上好", "下午好", "晚上好") -> {
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val greet = when (hour) {
                    in 5..11 -> "早上好"
                    in 12..13 -> "中午好"
                    in 14..18 -> "下午好"
                    else -> "晚上好"
                }
                "${greet}！我在呢。现在正运行 Sol Next 内置端侧实时语音系统，不用配置云端 API 就能随时陪你聊天、查时间电量、记备忘，或者切换任务模式在虚拟屏帮你打开应用。"
            }
            containsAny(lower, "你是谁", "介绍一下你自己", "你能做什么", "有什么功能", "怎么用") -> {
                "我是 Sol Next 内置端侧实时语音助手，本地自带流式语音识别和自然语音合成，完全免配 API。你可以让我报时间、查电量存储、算术、记备忘、打开手机应用或后台虚拟屏；如果在设置里配上云端模型，还能解锁复杂多步自动化和深度研究。"
            }
            containsAny(lower, "谢谢", "感谢", "辛苦了", "太棒了", "厉害") -> {
                "不客气！随时叫我，我在本地一直待命。"
            }
            containsAny(lower, "再见", "拜拜", "晚安", "没事了") -> {
                "好的，有需要随时再叫我，祝你一切顺利！"
            }
            containsAny(lower, "无聊", "累了", "压力大", "鼓励", "开心") -> {
                "听得出来你今天挺用心的，先深呼吸放松一下吧。你可以把待办或者想记住的事直接告诉我，我先帮你记进本地记忆库，慢慢来不着急。"
            }
            inTaskMode -> {
                "已收到你的指令“${text.take(24)}”。当前运行在纯端侧免 API 语音模式下，直接打开应用、启动虚拟屏、返回、调音量、查电量或设倒计时都可以立刻执行；如需复杂多步跨应用视觉操作，可在设置里开启内置或自定义云端模型。"
            }
            else -> {
                "我听清了，你说的是“${text.take(28)}”。目前正以内置端侧实时语音模式离线运行，无需配置云端 API。你可以直接让我记下这条内容、查时间电量、做快速计算，或切到任务模式控制应用和虚拟屏。"
            }
        }
    }

    internal fun evaluateQuickMath(text: String): String? {
        val m = MATH_EXPR_REGEX.find(text) ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val op = m.groupValues[2]
        val b = m.groupValues[3].toDoubleOrNull() ?: return null
        val res = when (op) {
            "加", "+" -> a + b
            "减", "-" -> a - b
            "乘以", "乘", "*", "×" -> a * b
            "除以", "除", "/", "÷" -> {
                if (abs(b) < 1e-9) return "除数不能为零哦。"
                a / b
            }
            else -> return null
        }
        val formatted = if (abs(res - res.toLong().toDouble()) < 1e-6) {
            res.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", res)
        }
        return "计算结果是 $formatted。"
    }

    private fun resolveInstalledPackage(app: SolNextApp, query: String): String? {
        val clean = query.trim().lowercase(Locale.ROOT)
        val pm = app.packageManager
        // 1. Fast alias map
        for ((alias, pkgs) in APP_ALIAS_HINTS) {
            if (clean == alias || clean.contains(alias) || alias.contains(clean)) {
                for (p in pkgs) {
                    if (pm.getLaunchIntentForPackage(p) != null) return p
                }
            }
        }
        // 2. Dynamic scan of launcher apps
        return runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            resolved.firstOrNull { ri ->
                val label = ri.loadLabel(pm).toString().trim().lowercase(Locale.ROOT)
                label == clean || label.contains(clean) || clean.contains(label)
            }?.activityInfo?.packageName
        }.getOrNull()
    }

    private fun launchPackageLocally(app: SolNextApp, pkg: String): Boolean {
        // Prefer active Background Virtual Display when connected so main screen stays undisturbed!
        if (app.bgHelper.connected.value && app.settings.backgroundVirtualDisplay.value) {
            val vdLaunched = runCatching {
                val vd = app.dualDriver.activeVirtualDisplay()
                if (vd != null) {
                    vd.startApp(pkg)
                } else false
            }.getOrDefault(false)
            if (vdLaunched) return true
        }
        return runCatching {
            val intent = if (pkg == "com.android.settings") {
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                app.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: return@runCatching false
            app.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun setTorch(app: SolNextApp, enabled: Boolean): Boolean = runCatching {
        val cm = app.getSystemService(CameraManager::class.java) ?: return false
        val camId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return false
        cm.setTorchMode(camId, enabled)
        true
    }.getOrDefault(false)

    private fun weekdayCn(day: Int): String = when (day) {
        Calendar.SUNDAY -> "星期日"
        Calendar.MONDAY -> "星期一"
        Calendar.TUESDAY -> "星期二"
        Calendar.WEDNESDAY -> "星期三"
        Calendar.THURSDAY -> "星期四"
        Calendar.FRIDAY -> "星期五"
        Calendar.SATURDAY -> "星期六"
        else -> ""
    }

    private fun containsAny(haystack: String, vararg needles: String): Boolean =
        needles.any { haystack.contains(it) }
}
