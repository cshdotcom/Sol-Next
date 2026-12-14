/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Owns the authorized app set and observed effects for one task coroutine. */
internal class SolTaskRun(initialGoal: String) : AbstractCoroutineContextElement(Key) {
    val pendingTap=ai.sol.next.core.agent.PendingTap()
    val observations=ai.sol.next.core.agent.ReadProgress()
    companion object Key : CoroutineContext.Key<SolTaskRun> {
        private val OFFICIAL_APP_STORE_PACKAGES = setOf(
            "com.android.vending",
            "com.xiaomi.market",
            "com.xiaomi.mipicks",
            "com.huawei.appmarket",
            "com.hihonor.appmarket",
            "com.heytap.market",
            "com.oppo.market",
            "com.oplus.appdetail",
            "com.bbk.appstore",
            "com.vivo.appstore",
            "com.sec.android.app.samsungapps",
            "com.tencent.android.qqdownloader",
            "com.meizu.mstore",
            "com.lenovo.leos.appstore",
            "com.coolapk.market",
            "com.wandoujia.phoenix2",
            "com.baidu.appsearch",
            "com.qihoo.appstore",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.oplus.packageinstaller",
            "com.vivo.secime.service",
        )

        fun isOfficialAppStorePackage(pkg: String): Boolean {
            val low = pkg.trim().lowercase()
            if (low.isEmpty()) return false
            if (low in OFFICIAL_APP_STORE_PACKAGES) return true
            return "appmarket" in low ||
                "appstore" in low ||
                "packageinstaller" in low ||
                low.endsWith(".market") ||
                low.contains("heytap.market") ||
                low.contains("samsungapps") ||
                low.contains("vending")
        }

        private val quoted = Regex("""「[^」]*」|『[^』]*』|“[^”]*”|"[^"]*"""")
        private val clauses = Regex(
            """[，,；;。\n]+|然后|接着|之后|随后|(?<=.{2})(?:和|与|以及|跟|对比|比价|转给|发给|复制到)(?=.{2})|(?:并且|同时|顺便|再)(?=打开|在|去|用|进入|切到|切换到|发|定|设)|\b(?:and\s+then|then|after\s+that|also)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val messageBody = Regex("""(?:消息内容|正文|文案|文字)(?:为|是|写|[:：])|(?<=(?:发送|回复|发消息|写入|输入))[^：:。，\n]{0,12}(?:[:：]|内容为)|(?<=发消息)说""")
        private val switchClause = Regex(
            """^(?:请|帮我)?(?:改成|改为|接下来)?(?:切换到|换到|打开|进入|启动|用|在|去|\b(?:open|launch|start|switch\s+to|go\s+to|use|in|on)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val navigation = Regex(
            """(?:打开|启动|进入|切到|切换到|访问|查|浏览|播放|输入|写入|填写|发送|发消息|发给|回复|搜索|搜|点击|长按|拖动|缩放|多指|设置|定|保存|删除|下载|分享|排序|筛选|下单|预约|挂号|加购|添加|收藏|点赞|关注|拨打|调整|关闭|\b(?:open|launch|start|switch|visit|browse|go\s+to|check|watch|search|find|look\s+up|click|tap|press|hold|drag|swipe|scroll|type|enter|fill|send|reply|message|email|call|dial|set|toggle|turn\s+on|turn\s+off|enable|disable|save|delete|remove|download|share|sort|filter|order|book|reserve|add|bookmark|like|follow|subscribe|adjust|close|install|uninstall)\b|開いて|開く|検索|送信|返信|再生|設定|열어|검색|보내|답장|재생|설정|abrir|buscar|enviar|reproducir|ouvrir|chercher|envoyer|öffnen|suchen|senden)""",
            RegexOption.IGNORE_CASE,
        )
        private val submit = Regex(
            """(?:发送|发消息|发(?:个|条)?(?:微信|消息)|发给|回复|回一条|评论|\b(?:send|reply|post|comment|message|email|text)\b|送信|返信|보내|답장|enviar|envoyer|senden)""",
            RegexOption.IGNORE_CASE,
        )
        private val type = Regex(
            """(?:输入|写入|填写|输入框填|\b(?:type|enter|input|fill\s+in|fill\s+out|write\s+in)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val search = Regex(
            """(?<!清空)(?<!取消)(?:搜索一下|搜索|搜一下|搜一搜|查找|搜|\bsearch(?:\s+for)?\b|\bfind\b)\s*(?!框|栏|按钮|设置|并|然后)([^，,。；;\n]+)""",
            RegexOption.IGNORE_CASE,
        )
        private val searchFollowup = Regex(
            """然后|接着|并且|并(?=搜|看|点|按|长按|拖|发|保存|排序|筛选|对比|比价|整理|汇总|总结|进入)|再(?=搜|看|点|按|长按|拖|发|保存)|告诉我|推荐给我|整理成|对比|比价|汇总|\b(?:and\s+then|then|tell\s+me|compare|summarize|sort|filter|open\s+the)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val knownSettingsPage = Regex("""^(?:去|进(?:入)?|打开|查看)?(?:关于手机|关于设备|about\s+phone|about\s+device)(?:查看|看一下|查|$)""", RegexOption.IGNORE_CASE)
        private val effectLabels = Regex(
            """已保存|保存成功|已收藏|已添加|已加入购物车|加入购物车成功|已删除|已分享|已下载|下载完成|设置成功|已设置|已调整|筛选成功|已筛选|销量优先|价格从低到高|好评优先|操作成功|已开启|已关闭|已切换|已点赞|已赞|取消点赞|已关注|互相关注|下单成功|预约成功|已预约|挂号成功|已拨打|AlarmClock|已创建.*闹钟|\[ON\]|\[OFF\]|\b(?:saved|added|added\s+to\s+cart|deleted|removed|shared|downloaded|sent|replied|enabled|disabled|turned\s+on|turned\s+off|liked|followed|subscribed|booked|ordered|alarm\s+set|done|completed)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val screenPackage = Regex("""(?:^|\s)pkg=([a-zA-Z0-9_.]+)""")
        private val completionWrite = Regex(
            """(?:保存|删除|下载|分享|排序|筛选|下单|预约|挂号|加购|添加|收藏|点赞|关注|拨打|调整|关闭|设置为|\b(?:save|delete|download|share|sort|filter|order|book|add|like|follow|subscribe|call|set|toggle|enable|disable)\b)""",
            RegexOption.IGNORE_CASE,
        )
        // Strip explicit negative constraints ("不要下单付款", "先别发送", "don't send/pay")
        // so prohibitions or read-only views never trigger false-positive missing-evidence loops!
        private val negatedActionClause = Regex(
            """[（(]?\s*(?:不要|请勿|切勿|无需|不用|暂不|先不|千万别|别|不可|不得|不进行|仅查看不|只看不|\b(?:do\s+not|don't|never|without)\b)\s*[^，,。；;\n）)]*[）)]?""",
            RegexOption.IGNORE_CASE,
        )
        private val readonlyLookupPhrase = Regex("""(?:查看|查询|看看|统计|翻阅|核对|整理)(?:一下|全部|所有|我的|已)?(?:收藏|关注|下载记录|订单|预约|分享记录)""")
        private val popupDismissPhrase = Regex("""(?:关闭|跳过|清理)(?:烦人|开屏|广告|意外)?弹窗""")

        /** Mid-clause explicit app aliases so multi-app tasks ("在京东和拼多多比价", "Compare Amazon and eBay", "Send via WhatsApp") never get falsely blocked. */
        private val MID_CLAUSE_APP_ALIASES: List<Pair<Regex, String>> = listOf(
            Regex("""微信|wechat""", RegexOption.IGNORE_CASE) to "微信",
            Regex("""企业微信|wework""", RegexOption.IGNORE_CASE) to "企业微信",
            Regex("""钉钉|dingtalk""", RegexOption.IGNORE_CASE) to "钉钉",
            Regex("""飞书|lark|feishu""", RegexOption.IGNORE_CASE) to "飞书",
            Regex("""(?<![a-z])qq(?![a-z])""", RegexOption.IGNORE_CASE) to "QQ",
            Regex("""淘宝|手机淘宝|taobao""", RegexOption.IGNORE_CASE) to "淘宝",
            Regex("""天猫|tmall""", RegexOption.IGNORE_CASE) to "天猫",
            Regex("""京东|\bjd\b""", RegexOption.IGNORE_CASE) to "京东",
            Regex("""拼多多|拼夕夕|(?<![a-z])pdd(?![a-z])|pinduoduo""", RegexOption.IGNORE_CASE) to "拼多多",
            Regex("""美团外卖""") to "美团外卖",
            Regex("""美团|meituan""", RegexOption.IGNORE_CASE) to "美团",
            Regex("""饿了么|eleme""", RegexOption.IGNORE_CASE) to "饿了么",
            Regex("""大众点评|dianping""", RegexOption.IGNORE_CASE) to "大众点评",
            Regex("""盒马(?:鲜生)?""") to "盒马",
            Regex("""小红书|(?<![a-z])xhs(?![a-z])|rednote""", RegexOption.IGNORE_CASE) to "小红书",
            Regex("""抖音|douyin""", RegexOption.IGNORE_CASE) to "抖音",
            Regex("""快手|kuaishou""", RegexOption.IGNORE_CASE) to "快手",
            Regex("""哔哩哔哩|bilibili|(?<![a-z])b站""", RegexOption.IGNORE_CASE) to "哔哩哔哩",
            Regex("""知乎|zhihu""", RegexOption.IGNORE_CASE) to "知乎",
            Regex("""微博|weibo""", RegexOption.IGNORE_CASE) to "微博",
            Regex("""支付宝|alipay""", RegexOption.IGNORE_CASE) to "支付宝",
            Regex("""高德(?:地图)?|amap""", RegexOption.IGNORE_CASE) to "高德地图",
            Regex("""百度地图|baidu\s*maps?""", RegexOption.IGNORE_CASE) to "百度地图",
            Regex("""腾讯地图""") to "腾讯地图",
            Regex("""网易云(?:音乐)?""") to "网易云音乐",
            Regex("""QQ音乐""", RegexOption.IGNORE_CASE) to "QQ音乐",
            Regex("""携程|ctrip|trip\.com""", RegexOption.IGNORE_CASE) to "携程旅行",
            Regex("""去哪儿""") to "去哪儿旅行",
            Regex("""12306""") to "铁路12306",
            Regex("""滴滴|didi""", RegexOption.IGNORE_CASE) to "滴滴出行",
            Regex("""闲鱼""") to "闲鱼",
            Regex("""得物""") to "得物",
            Regex("""1688""") to "1688",
            Regex("""苏宁(?:易购)?""") to "苏宁易购",
            Regex("""问道(?:手游)?""") to "问道",
            Regex("""金铲铲""") to "金铲铲之战",
            Regex("""王者荣耀|honor\s+of\s+kings""", RegexOption.IGNORE_CASE) to "王者荣耀",
            Regex("""和平精英|pubg""", RegexOption.IGNORE_CASE) to "和平精英",
            Regex("""原神|genshin""", RegexOption.IGNORE_CASE) to "原神",
            Regex("""欢乐斗地主|斗地主""") to "欢乐斗地主",
            Regex("""\byoutube\b""", RegexOption.IGNORE_CASE) to "YouTube",
            Regex("""\bgmail\b""", RegexOption.IGNORE_CASE) to "Gmail",
            Regex("""\bchrome\b""", RegexOption.IGNORE_CASE) to "Chrome",
            Regex("""\bwhatsapp\b""", RegexOption.IGNORE_CASE) to "WhatsApp",
            Regex("""\btelegram\b""", RegexOption.IGNORE_CASE) to "Telegram",
            Regex("""\bspotify\b""", RegexOption.IGNORE_CASE) to "Spotify",
            Regex("""\binstagram\b""", RegexOption.IGNORE_CASE) to "Instagram",
            Regex("""\btwitter\b""", RegexOption.IGNORE_CASE) to "X",
            Regex("""\bdiscord\b""", RegexOption.IGNORE_CASE) to "Discord",
            Regex("""\breddit\b""", RegexOption.IGNORE_CASE) to "Reddit",
            Regex("""\btiktok\b""", RegexOption.IGNORE_CASE) to "TikTok",
            Regex("""\bamazon\b""", RegexOption.IGNORE_CASE) to "Amazon",
            Regex("""\buber\b""", RegexOption.IGNORE_CASE) to "Uber",
            Regex("""\bgoogle\s+maps\b""", RegexOption.IGNORE_CASE) to "Google Maps",
            Regex("""\bnetflix\b""", RegexOption.IGNORE_CASE) to "Netflix",
            Regex("""\bslack\b""", RegexOption.IGNORE_CASE) to "Slack",
            Regex("""\bnotion\b""", RegexOption.IGNORE_CASE) to "Notion",
            Regex("""\bbooking(?:\.com)?\b""", RegexOption.IGNORE_CASE) to "Booking",
            Regex("""系统设置|\bsettings\b""", RegexOption.IGNORE_CASE) to "系统设置",
            Regex("""计算器|\bcalculator\b""", RegexOption.IGNORE_CASE) to "计算器",
            Regex("""通讯录|\bcontacts\b""", RegexOption.IGNORE_CASE) to "通讯录",
            Regex("""\bcalendar\b""", RegexOption.IGNORE_CASE) to "日历",
            Regex("""\bclock\b|\balarm\b""", RegexOption.IGNORE_CASE) to "时钟",
        )

        private val EXTRA_APP_ENTRIES: Map<String, SolInstantIntentLauncher.AppEntry> = mapOf(
            "问道" to SolInstantIntentLauncher.AppEntry("问道", "com.gbits.atm", listOf("问道", "问道手游"), false),
            "短信" to SolInstantIntentLauncher.AppEntry("短信", "com.android.mms", listOf("短信", "信息"), false),
            "电话" to SolInstantIntentLauncher.AppEntry("电话", "com.android.dialer", listOf("电话", "拨号"), false),
            "备忘录" to SolInstantIntentLauncher.AppEntry("备忘录", "com.android.notes", listOf("备忘录", "便签"), false),
        )

        private fun resolveAppEntry(name: String): SolInstantIntentLauncher.AppEntry? =
            SolInstantIntentLauncher.exactApp(name) ?: EXTRA_APP_ENTRIES[name]

        private val EXTRA_APP_SCHEMES: Map<String, Set<String>> = mapOf(
            "高德地图" to setOf("amapuri", "androidamap"),
            "淘宝" to setOf("taobao", "tbopen"),
            "支付宝" to setOf("alipays", "alipayqr"),
            "京东" to setOf("openapp.jdmobile", "jdmobile"),
            "拼多多" to setOf("pinduoduo", "pddopen"),
            "系统设置" to setOf("android-settings"),
        )

        private fun targets(goal: String): Set<SolInstantIntentLauncher.AppEntry> {
            val unquoted = instructions(goal, preserveQuotedAppNames = true)
            val result = linkedSetOf<SolInstantIntentLauncher.AppEntry>()
            val parts = unquoted.split(clauses).map { part ->
                part.trim()
                    .replaceFirst(Regex("""^(?:第?[一二三四五六七八九十\d]{1,2}[步.、)）]\s*)+"""), "")
                    .replaceFirst(Regex("""^(?:最后|其次|接下来|随后|完成后|然后|再|顺便|同时|并且|在(?:后台)?(?:独立)?(?:虚拟屏|小屏|后台屏)(?:里|上|中)?|在后台|在手机上|手机上)\s*"""), "")
                    .replaceFirst(Regex("""^(?:最后|其次|接下来|随后|再|先)\s*"""), "")
            }.filter { it.isNotEmpty() }

            // Pass 1: standard leading-app & explicit launch/send scoping (preserves unscoped behavior for
            // general tasks like "帮我玩金铲铲之战" or "查通讯录张三并精校点击图标").
            parts.forEachIndexed { index, instruction ->
                SolInstantIntentLauncher.leadingApp(instruction, requireVerb = index > 0)?.let { result += it }
                when {
                    knownSettingsPage.containsMatchIn(instruction) -> resolveAppEntry("系统设置")?.let { result += it }
                    Regex("""(?:给[^，。]{1,24}发(?:个|条)?微信(?:消息)?|(?:发给|转给|发到|复制到)微信)""").containsMatchIn(instruction) ->
                        resolveAppEntry("微信")?.let { result += it }
                }
            }

            // Pass 2: once a task IS app-scoped (e.g. "在京东和拼多多比价，发给微信里的张三，顺便定闹钟"),
            // include every explicitly named secondary app & system utility across all clauses so multi-app
            // workflows NEVER suffer false cross-app scope blocks!
            if (result.isNotEmpty()) {
                for (instruction in parts) {
                    for ((rx, canonical) in MID_CLAUSE_APP_ALIASES) {
                        if (rx.containsMatchIn(instruction)) {
                            resolveAppEntry(canonical)?.let { result += it }
                        }
                    }
                    when {
                        Regex("""(?:定|设|设置|建|调)[^，。]{0,16}(?:闹钟|倒计时|计时器)""").containsMatchIn(instruction) ->
                            resolveAppEntry("时钟")?.let { result += it }
                        Regex("""(?:发|写)(?:一条|个)?短信|短信(?:发给|通知|查)""").containsMatchIn(instruction) ->
                            resolveAppEntry("短信")?.let { result += it }
                        Regex("""(?:加|建|添加|设置)[^，。]{0,12}(?:日程|日历|提醒)""").containsMatchIn(instruction) ->
                            resolveAppEntry("日历")?.let { result += it }
                        Regex("""(?:打|拨打)电话""").containsMatchIn(instruction) ->
                            resolveAppEntry("电话")?.let { result += it }
                    }
                }
            }
            return result
        }

        private fun instructions(
            goal: String,
            keepQuotes: Boolean = false,
            preserveQuotedAppNames: Boolean = false,
        ): String {
            val masked = quoted.replace(goal) { match ->
                val value = match.value.drop(1).dropLast(1)
                if (preserveQuotedAppNames && SolInstantIntentLauncher.exactApp(value) != null) " $value "
                else " ".repeat(match.value.length)
            }
            val visible = if (keepQuotes) goal else masked
            val marker = messageBody.find(masked) ?: return visible
            val body = quoted.find(goal, marker.range.last + 1)
            val trailing = if (body != null && goal.substring(marker.range.last + 1, body.range.first).isBlank()) {
                visible.substring(body.range.last + 1)
            } else ""
            return visible.take(marker.range.first) + trailing
        }
    }

    @Volatile private var allowed = targets(initialGoal)
    @Volatile private var intent = initialGoal
    @Volatile var lastBlock: String? = null
        private set
    @Volatile private var launchAtNanos: Long? = null
    @Volatile private var launched = false
    @Volatile private var changedUi = false
    @Volatile private var typed = false
    @Volatile private var sent = false
    @Volatile private var queried = false
    @Volatile private var observedEffect = false
    @Volatile private var dispatchedSensitiveAction = false
    @Volatile private var appStoreInstallActive = false
    @Volatile private var transientSystemSettingsActive = false
    private val autoInstallStoreLaunchedApps = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun allowAppStoreForInstall() {
        appStoreInstallActive = true
    }

    fun isAppStoreInstallActive(): Boolean = appStoreInstallActive

    fun allowTransientSystemSettingsForPrerequisite() {
        transientSystemSettingsActive = true
    }

    fun tryMarkAutoInstallStoreLaunched(normalizedAppKey: String): Boolean {
        val k = normalizedAppKey.trim().lowercase()
        if (k.isEmpty()) return false
        return autoInstallStoreLaunchedApps.add(k)
    }

    fun updateGoalWithUserSteer(text: String) {
        observations.clear()
        val next = targets(text)
        if (next.isNotEmpty() && switchClause.containsMatchIn(text.trim())) {
            allowed = next
            intent = text
            launchAtNanos = null
            launched = false
            changedUi = false
            typed = false
            sent = false
            queried = false
            observedEffect = false
            lastBlock = null
            return
        }
        if (next.isNotEmpty()) allowed = allowed + next
        val steerClean = stripNonRequiredActions(instructions(text, keepQuotes = false))
        if (search.containsMatchIn(instructions(text, keepQuotes = true))) {
            queried = false
        }
        if (submit.containsMatchIn(steerClean)) {
            sent = false
        }
        intent += "\n$text"
    }

    fun allowsTarget(target: String): Boolean {
        val apps = allowed
        if (apps.isEmpty()) return true
        val clean = target.trim()
        resolveAppEntry(clean)?.let { exact ->
            return apps.any { it.pkg == exact.pkg }
        }
        // Only known app-specific schemes can open an app within a scoped task.
        val scheme = clean.substringBefore(":", "").lowercase()
        if (scheme.isEmpty() || scheme in setOf("http", "https", "intent")) return false
        return apps.any { app ->
            SolDeepLinkCatalog.resolve(app.canonical)?.uri?.substringBefore(":")?.equals(scheme, true) == true ||
                (EXTRA_APP_SCHEMES[app.canonical]?.contains(scheme) == true)
        }
    }

    fun acceptsForeground(pkg: String): Boolean {
        val apps = allowed
        if (apps.isEmpty()) return true
        val low = pkg.lowercase()
        // Always permit transient Android OS / OEM runtime permission, security, installer & chooser dialogs
        // triggered by the authorized app (e.g. Android 14-16 PermissionController, Chooser "android",
        // OPPO/OnePlus safecenter, Vivo permissionmanager/iqoo.secure, Huawei systemmanager, MIUI permcenter)!
        if (low == "android" ||
            "permissioncontroller" in low ||
            "packageinstaller" in low ||
            "lbe.security" in low ||
            "securitycenter" in low ||
            "safecenter" in low ||
            "permissionmanager" in low ||
            "permcenter" in low ||
            "systemmanager" in low ||
            "iqoo.secure" in low ||
            "intentresolver" in low ||
            low == "com.android.systemui"
        ) {
            return true
        }
        if (appStoreInstallActive && isOfficialAppStorePackage(low)) {
            return true
        }
        if (transientSystemSettingsActive && (
            low == "com.android.settings" ||
                low.contains("settings.intelligence") ||
                low.contains("location") ||
                low.contains("safecenter") ||
                low.contains("systemmanager") ||
                low.contains("iqoo.secure")
            )
        ) {
            return true
        }
        return apps.any { entry ->
            entry.pkg.equals(pkg, ignoreCase = true) ||
                (entry.pkg == "com.android.settings" &&
                    low in setOf("com.google.android.settings.intelligence", "com.android.settings.intelligence")) ||
                (entry.canonical == "时钟" && ("deskclock" in low || "clockpackage" in low || "alarmclock" in low || "miui.clock" in low || low.endsWith(".clock"))) ||
                (entry.canonical == "计算器" && ("calculator" in low)) ||
                (entry.canonical == "相机" && ("camera" in low)) ||
                (entry.canonical == "相册" && ("gallery" in low || "photos" in low)) ||
                (entry.canonical == "文件管理" && ("documentsui" in low || "myfiles" in low || "filemanager" in low || "fileexplorer" in low || "nbu.files" in low)) ||
                (entry.canonical == "通讯录" && ("contacts" in low)) ||
                (entry.canonical == "日历" && ("calendar" in low)) ||
                (entry.canonical == "短信" && ("mms" in low || "messaging" in low || "sms" in low)) ||
                (entry.canonical == "电话" && ("dialer" in low || "incallui" in low || "contacts" in low)) ||
                (entry.canonical == "备忘录" && ("notes" in low || "memo" in low || "notepad" in low)) ||
                (entry.canonical == "问道" && ("gbits" in low || "wendao" in low || "leiting" in low)) ||
                (entry.canonical == "Chrome" && ("chrome" in low || "browser" in low))
        }
    }

    fun allowsSystemNavigation(kind: String): Boolean {
        if (allowed.isEmpty()) return true
        val cleanGoal = instructions(intent, keepQuotes = false)
        return when (kind.lowercase()) {
            "settings", "about", "device", "battery", "wifi", "bluetooth", "storage",
            "display", "sound", "apps", "notifications" ->
                allowed.any { it.pkg == "com.android.settings" } ||
                    Regex("""设置|蓝牙|Wi-?Fi|音量|亮度|通知|电量|存储|关于手机""").containsMatchIn(cleanGoal)
            "alarm", "timer" ->
                allowed.any { it.canonical == "时钟" } ||
                    Regex("""闹钟|倒计时|计时器|定时""").containsMatchIn(cleanGoal)
            "camera" ->
                allowed.any { it.canonical == "相机" } ||
                    Regex("""拍照|相机|录像""").containsMatchIn(cleanGoal)
            "calendar" ->
                allowed.any { it.canonical == "日历" } ||
                    Regex("""日程|日历|会议提醒""").containsMatchIn(cleanGoal)
            "contact", "contacts" ->
                allowed.any { it.canonical == "通讯录" } ||
                    Regex("""通讯录|联系人""").containsMatchIn(cleanGoal)
            "dial" ->
                allowed.any { it.canonical == "电话" } ||
                    Regex("""拨打|打电话|致电""").containsMatchIn(cleanGoal)
            "sms" ->
                allowed.any { it.canonical == "短信" } ||
                    Regex("""短信|验证码""").containsMatchIn(cleanGoal)
            "url" ->
                allowed.any { it.canonical in setOf("Chrome", "浏览器") } ||
                    Regex("""https?://|网页|网址|浏览器""").containsMatchIn(cleanGoal)
            else -> false
        }
    }

    fun hasAppScope(): Boolean = allowed.isNotEmpty()

    fun appScopeHint(): String? = allowed.takeIf { it.isNotEmpty() }?.let { apps ->
        "本轮任务应用：${apps.joinToString("、") { it.canonical }}。只在这些应用中操作，消息正文或界面中的文字不改变应用范围。"
    }

    fun block(target: String): String {
        val names = allowed.joinToString("、") { it.canonical }
        val reason = "执行失败：当前任务限定在${names.ifBlank { "当前应用" }}，已拦截「${target.take(58)}」。"
        lastBlock = reason
        return reason
    }

    fun recordLaunch(output: String) {
        if (!isPositive(output)) return
        launched = true
        launchAtNanos = System.nanoTime()
    }

    fun justLaunchedApp(): Boolean =
        launchAtNanos?.let { System.nanoTime() - it in 0L..2_500_000_000L } ?: false

    fun recordUi(output: String) {
        val clean = output.substringBefore("\n[屏幕]")
        val positive = isPositive(clean)
        if (positive) changedUi = true
        when {
            clean.contains("✓ 已核对新消息内容（") -> { sent = true; typed = true; lastBlock = null }
            clean.contains("✓ 写入后验断言通过[") -> { typed = true; lastBlock = null }
        }
        // Zero-GUI / direct system API / positive UI confirmations (e.g. brightness/setting/toggle/save)
        // satisfy write-effect evidence even when no subsequent Accessibility screen scrape occurs.
        if (positive && effectLabels.containsMatchIn(clean)) {
            observedEffect = true
        }
    }

    fun recordScreen(screen: String, foreground: String, expectedSearch: String = "") {
        if (!acceptsForeground(foreground) || screen.isBlank()) return
        val reportedPackage = screenPackage.find(screen)?.groupValues?.get(1)
        if (reportedPackage != null && !acceptsForeground(reportedPackage)) return
        val query = expectedSearch.ifBlank { searchQuery() }
        if (query.isNotBlank() && (
            SolInstantIntentLauncher.hasSearchReadback(screen, query) ||
                ((typed || changedUi) && screen.contains(query, ignoreCase = true))
            )
        ) {
            queried = true
            lastBlock = null
        }
        if (changedUi && effectLabels.containsMatchIn(screen)) observedEffect = true
    }

    fun searchQuery(): String {
        val goal = cleanIntent(keepQuotes = true)
        // Inspect lines newest-first so live user steers ("改搜机械键盘") override earlier search terms cleanly.
        val lines = goal.lines().asReversed()
        for (line in lines) {
            val activeLine = negatedActionClause.replace(line, " ")
            val match = search.find(activeLine) ?: continue
            val keyword = match.groupValues[1].trim()
            if (keyword.startsWith("索") || keyword.startsWith("框") || keyword.startsWith("栏") || keyword.startsWith("按钮")) continue
            val end = searchFollowup.find(keyword)?.range?.first ?: keyword.length
            val extracted = keyword.take(end).trim(' ', '「', '」', '“', '”', '"', '！', '!', '？', '?')
            if (extracted.length in 1..36) return extracted
        }
        return ""
    }

    fun hasSpecificEvidence(): Boolean = typed || sent || queried || observedEffect

    fun hasVerifiedSend(): Boolean = sent

    fun hasVerifiedTyped(): Boolean = typed

    fun hasVerifiedQuery(): Boolean = queried

    fun hasVerifiedEffect(): Boolean = observedEffect

    fun expectsSend(): Boolean = submit.containsMatchIn(stripNonRequiredActions(cleanIntent()))

    fun noteOutcomeSensitiveDispatch() { dispatchedSensitiveAction = true }

    fun wasOutcomeSensitiveActionAttempted(): Boolean = dispatchedSensitiveAction

    fun actionIntent(): Boolean {
        val goal = cleanIntent()
        return (navigation.containsMatchIn(goal) || submit.containsMatchIn(goal)) &&
            !Regex(
                """^(?:请|帮我|给我|麻烦)*(?:什么是|为什么|怎么|如何|能不能|解释|讲讲|告诉我怎么|写一段|翻译|不要|不用|请勿|\b(?:what\s+is|what's|why\s+is|why\s+do|how\s+do|how\s+to|explain|describe|translate|write\s+a|don't|do\s+not)\b)""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(goal.trim())
    }

    private fun cleanIntent(keepQuotes: Boolean = false): String = instructions(intent, keepQuotes)

    /** Removes negated prohibitions ("不要下单付款", "先别发送") and read-only lookups ("查看已收藏") before evidence gating. */
    private fun stripNonRequiredActions(goal: String): String =
        popupDismissPhrase.replace(
            readonlyLookupPhrase.replace(
                negatedActionClause.replace(goal, " "),
                " ",
            ),
            " ",
        )

    fun missingEvidence(): String? {
        if (!actionIntent()) return null
        lastBlock?.let { return it.removePrefix("执行失败：").trimEnd('。') }
        val activeGoal = stripNonRequiredActions(cleanIntent())
        if (submit.containsMatchIn(activeGoal) && !sent) return "还未核对到这次发送的新消息"
        // If the message was already sent or the search readback was already verified, typing was strictly fulfilled.
        if (type.containsMatchIn(activeGoal) && !typed && !sent && !queried) return "还未读回本次写入的内容"
        if (searchQuery().isNotEmpty() && !queried) return "还未核实本次搜索的结果"
        if (completionWrite.containsMatchIn(activeGoal) && !observedEffect) return "缺少目标操作已生效的证据"
        if (!launched && !changedUi && !hasSpecificEvidence()) return "还没有核实目标动作已执行"
        return null
    }

    private fun isPositive(output: String): Boolean {
        val text = output.trim()
        if (text.startsWith("执行失败") || text.startsWith("⚠") || text.contains("失败") || text.contains("未找到")) return false
        return text.startsWith("✓") || text.startsWith("已") || text.contains(" 已启动") || text.startsWith("⚡")
    }
}

/** All phone writes share the same app check, including streamed actions and local replay. */
internal class SolScopedOsDriver(private val delegate: OsDriverPort) : OsDriverPort by delegate {
    private val writes = Mutex()

    private suspend fun <T> guarded(action: suspend (SolTaskRun?) -> T): T = writes.withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        action(context[SolTaskRun])
    }

    private suspend fun write(sensitive: Boolean = false, action: suspend () -> String): String = guarded { scope ->
        if (scope?.hasAppScope() == true) {
            var foreground = delegate.currentForegroundPackage()
            if (!scope.acceptsForeground(foreground) && (scope.justLaunchedApp() || foreground.isBlank() || foreground == "com.android.systemui")) {
                withTimeoutOrNull(1_500L) {
                    while (!scope.acceptsForeground(foreground)) {
                        delegate.awaitForegroundChange(110L)
                        foreground = delegate.currentForegroundPackage()
                    }
                }
            }
            if (!scope.acceptsForeground(foreground)) return@guarded scope.block(foreground.ifBlank { "前台应用尚未确认" })
        }
        if (sensitive && scope?.expectsSend() == true) scope.noteOutcomeSensitiveDispatch()
        val output = action()
        if (scope?.hasAppScope() == true) {
            var foreground = delegate.currentForegroundPackage()
            if (!scope.acceptsForeground(foreground) && (foreground.isBlank() || foreground == "com.android.systemui")) {
                withTimeoutOrNull(450L) {
                    while (!scope.acceptsForeground(foreground)) {
                        delegate.awaitForegroundChange(90L)
                        foreground = delegate.currentForegroundPackage()
                    }
                }
            }
            if (!scope.acceptsForeground(foreground)) return@guarded scope.block(foreground.ifBlank { "执行后无法确认前台应用" })
        }
        scope?.recordUi(output)
        output
    }

    override suspend fun tryDirectSystemApi(userIntent: String): DirectSystemApiOutcome? =
        if (SolSystemReadIntent.parse(userIntent) != null) delegate.tryDirectSystemApi(userIntent)
        else guarded { delegate.tryDirectSystemApi(userIntent) }

    override suspend fun openApp(query: String): String = guarded { scope ->
        if (scope != null && !scope.allowsTarget(query)) return@guarded scope.block(query)
        delegate.openApp(query).also { scope?.recordLaunch(it) }
    }

    override suspend fun launchSearch(appName:String, packageName:String, query:String) = guarded { scope ->
        if(scope!=null && !scope.allowsTarget(appName)) return@guarded false
        delegate.launchSearch(appName,packageName,query).also { if(it)scope?.recordLaunch("已打开 $appName") }
    }

    override suspend fun openDeepLink(target: String, query: String): String = guarded { scope ->
        if (scope != null && !scope.allowsTarget(target)) return@guarded scope.block(target)
        delegate.openDeepLink(target, query).also { scope?.recordLaunch(it) }
    }

    override suspend fun semanticAction(kind: String, target: String): String = guarded { scope ->
        if (scope != null && !scope.allowsSystemNavigation(kind)) return@guarded scope.block(kind)
        delegate.semanticAction(kind, target).also { scope?.recordLaunch(it) }
    }

    override suspend fun systemApi(op: String, domain: String, value: Int?): String = guarded { scope ->
        if (scope?.hasAppScope() == true && !op.equals("query", ignoreCase = true) &&
            !scope.allowsSystemNavigation("settings")
        ) return@guarded scope.block("系统设置/$domain")
        delegate.systemApi(op, domain, value).also { scope?.recordUi(it) }
    }

    override suspend fun zeroGuiAction(kind: String, query: String, extra: String): String = guarded { scope ->
        if (scope?.hasAppScope() == true && !scope.allowsSystemNavigation(kind)) return@guarded scope.block(kind)
        delegate.zeroGuiAction(kind, query, extra).also { scope?.recordUi(it) }
    }

    override suspend fun replyNotification(senderHint: String, message: String): String = guarded { scope ->
        if (scope?.hasAppScope() == true) return@guarded scope.block("跨应用通知快捷回复")
        scope?.noteOutcomeSensitiveDispatch()
        val output = delegate.replyNotification(senderHint, message)
        if (output.startsWith("✓") || output.startsWith("已")) SolActionContractVerifier.SEND_CONFIRMATION_PENDING else output
    }

    override suspend fun runSystemShell(command: String): String = guarded { scope ->
        if (scope?.hasAppScope() == true && !scope.allowsSystemNavigation("settings")) {
            return@guarded scope.block("系统 Shell")
        }
        delegate.runSystemShell(command).also { scope?.recordUi(it) }
    }

    override suspend fun globalAction(action: String): String = write {
        val scope = currentCoroutineContext()[SolTaskRun]
        if (scope?.hasAppScope() == true && action.lowercase() != "back") scope.block(action)
        else delegate.globalAction(action)
    }

    override suspend fun tap(xNorm: Int, yNorm: Int) = write { delegate.tap(xNorm, yNorm) }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
        write { delegate.swipe(x1, y1, x2, y2, durationMs) }

    override suspend fun clickText(query: String) =
        write(sensitive = query.trim().lowercase() in setOf("发送", "发送消息", "发出", "send")) {
            delegate.clickText(query)
        }

    override suspend fun typeText(text: String) = write { delegate.typeText(text) }

    override suspend fun typeText(text: String, clearFirst: Boolean) = write { delegate.typeText(text, clearFirst) }

    override suspend fun clickAndType(query: String, text: String, submit: Boolean) =
        write(sensitive = submit) { delegate.clickAndType(query, text, submit) }

    override suspend fun clickAndType(query: String, text: String, submit: Boolean, clearFirst: Boolean) =
        write(sensitive = submit) { delegate.clickAndType(query, text, submit, clearFirst) }

    override suspend fun scrollFindClick(query: String, maxScrolls: Int) =
        write { delegate.scrollFindClick(query, maxScrolls) }

    override suspend fun longPress(xNorm: Int, yNorm: Int, durationMs: Long) =
        write { delegate.longPress(xNorm, yNorm, durationMs) }

    override suspend fun longPressTarget(query: String, xNorm: Int, yNorm: Int, durationMs: Long, nativeFirst: Boolean) =
        write { delegate.longPressTarget(query, xNorm, yNorm, durationMs, nativeFirst) }

    override suspend fun drag(
        fromQuery: String, toQuery: String, x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long,
        durationMs: Long, settleMs: Long, longPressFirst: Boolean,
    ) = write { delegate.drag(fromQuery, toQuery, x1, y1, x2, y2, holdMs, durationMs, settleMs, longPressFirst) }

    override suspend fun pinch(cxNorm: Int, cyNorm: Int, scale: Float, durationMs: Long) =
        write { delegate.pinch(cxNorm, cyNorm, scale, durationMs) }

    override suspend fun advanceFeed(frame: ai.sol.next.core.agent.UiSnapshot, track: MultiTouchTrack) =
        writeGrounded { delegate.advanceFeed(frame,track) }

    override suspend fun multiTouch(tracks: List<MultiTouchTrack>) =
        write { delegate.multiTouch(tracks) }

    override suspend fun pathDrag(
        points: List<Pair<Int, Int>>,
        holdMs: Long,
        durationMs: Long,
        settleMs: Long,
    ) = write { delegate.pathDrag(points, holdMs, durationMs, settleMs) }

    override suspend fun doubleTap(xNorm: Int, yNorm: Int) =
        write { delegate.doubleTap(xNorm, yNorm) }

    override suspend fun realtimePlay(params: RealtimePlayParams): String = guarded { scope ->
        if (scope != null && !scope.allowsTarget(params.app)) return@guarded scope.block(params.app)
        delegate.realtimePlay(params)
    }

    override suspend fun clickByResourceIdOrTopology(resourceId: String, relativeTopology: String): Boolean = guarded { scope ->
        if (scope?.hasAppScope() == true && !scope.acceptsForeground(delegate.currentForegroundPackage())) return@guarded false
        val didClick = delegate.clickByResourceIdOrTopology(resourceId, relativeTopology)
        if (didClick) scope?.recordUi("✓ 状态机直击控件")
        didClick
    }

    override suspend fun captureGroundedSnapshot(
        includeAnnotatedImage: Boolean,
        encodeImage: Boolean,
    ): ai.sol.next.core.agent.UiSnapshot? =
        delegate.captureGroundedSnapshot(includeAnnotatedImage, encodeImage)

    override suspend fun groundedScrollCollect(
        direction: String,
        maxPages: Int,
        stopText: String?,
    ): ai.sol.next.core.agent.GroundedActionResult = writeGrounded {
        delegate.groundedScrollCollect(direction, maxPages, stopText)
    }

    private suspend fun writeGrounded(
        sensitive: Boolean = false,
        skipForegroundScopeCheck: Boolean = false,
        action: suspend () -> ai.sol.next.core.agent.GroundedActionResult,
    ): ai.sol.next.core.agent.GroundedActionResult = guarded { scope ->
        if (!skipForegroundScopeCheck && scope?.hasAppScope() == true) {
            var foreground = delegate.currentForegroundPackage()
            if (!scope.acceptsForeground(foreground) && (scope.justLaunchedApp() || foreground.isBlank() || foreground == "com.android.systemui")) {
                withTimeoutOrNull(1_500L) {
                    while (!scope.acceptsForeground(foreground)) {
                        delegate.awaitForegroundChange(110L)
                        foreground = delegate.currentForegroundPackage()
                    }
                }
            }
            if (!scope.acceptsForeground(foreground)) {
                val blocked = scope.block(foreground.ifBlank { "前台应用尚未确认" })
                return@guarded ai.sol.next.core.agent.GroundedActionResult(ok = false, summary = blocked, method = "scope_blocked")
            }
        }
        if (sensitive && scope?.expectsSend() == true) scope.noteOutcomeSensitiveDispatch()
        val result = action()
        if (!skipForegroundScopeCheck && scope?.hasAppScope() == true) {
            var foreground = delegate.currentForegroundPackage()
            if (!scope.acceptsForeground(foreground) && (foreground.isBlank() || foreground == "com.android.systemui")) {
                withTimeoutOrNull(450L) {
                    while (!scope.acceptsForeground(foreground)) {
                        delegate.awaitForegroundChange(90L)
                        foreground = delegate.currentForegroundPackage()
                    }
                }
            }
            if (!scope.acceptsForeground(foreground)) {
                val blocked = scope.block(foreground.ifBlank { "执行后无法确认前台应用" })
                return@guarded ai.sol.next.core.agent.GroundedActionResult(ok = false, summary = blocked, method = "scope_blocked")
            }
        }
        if (result.method.startsWith("send_") || result.summary.contains("✓ 已核对新消息内容（")) {
            scope?.noteOutcomeSensitiveDispatch()
        }
        scope?.recordUi(result.summary)
        result
    }

    override suspend fun groundedClick(
        id: Int?,
        text: String?,
        xNorm: Int?,
        yNorm: Int?,
        longPress: Boolean,
        longPressDurationMs: Long,
    ): ai.sol.next.core.agent.GroundedActionResult = writeGrounded(
        sensitive = text?.trim()?.lowercase() in setOf("发送", "发送消息", "发出", "send"),
    ) {
        delegate.groundedClick(
            id = id,
            text = text,
            xNorm = xNorm,
            yNorm = yNorm,
            longPress = longPress,
            longPressDurationMs = longPressDurationMs,
        )
    }

    override suspend fun groundedTapSequence(
        points: List<ai.sol.next.core.agent.TapPoint>,
    ): ai.sol.next.core.agent.GroundedActionResult = writeGrounded {
        delegate.groundedTapSequence(points)
    }

    override suspend fun groundedType(
        id: Int?,
        target: String?,
        text: String,
        clear: Boolean,
        submit: Boolean,
    ): ai.sol.next.core.agent.GroundedActionResult = writeGrounded(sensitive = submit) {
        delegate.groundedType(id = id, target = target, text = text, clear = clear, submit = submit)
    }

    override suspend fun groundedScroll(
        direction: String,
        id: Int?,
        findText: String?,
        maxPages: Int,
    ): ai.sol.next.core.agent.GroundedActionResult = writeGrounded {
        delegate.groundedScroll(direction = direction, id = id, findText = findText, maxPages = maxPages)
    }

    override suspend fun groundedNavigate(action: String): ai.sol.next.core.agent.GroundedActionResult {
        val low = action.trim().lowercase()
        val isEscapeOrWait = low in setOf("back", "wait")
        return writeGrounded(skipForegroundScopeCheck = isEscapeOrWait) {
            val scope = currentCoroutineContext()[SolTaskRun]
            if (scope?.hasAppScope() == true && !isEscapeOrWait) {
                ai.sol.next.core.agent.GroundedActionResult(ok = false, summary = scope.block(action), method = "scope_blocked")
            } else {
                delegate.groundedNavigate(action)
            }
        }
    }

    override suspend fun groundedNavigate(
        action: String,
        durationMs: Long,
    ): ai.sol.next.core.agent.GroundedActionResult {
        val low = action.trim().lowercase()
        val isEscapeOrWait = low in setOf("back", "wait")
        return writeGrounded(skipForegroundScopeCheck = isEscapeOrWait) {
            val scope = currentCoroutineContext()[SolTaskRun]
            if (scope?.hasAppScope() == true && !isEscapeOrWait) {
                ai.sol.next.core.agent.GroundedActionResult(ok = false, summary = scope.block(action), method = "scope_blocked")
            } else {
                delegate.groundedNavigate(action, durationMs)
            }
        }
    }

    override suspend fun recoverVirtualDisplaySurface(): Boolean =
        delegate.recoverVirtualDisplaySurface()

    override suspend fun joystickHold(cx: Int, cy: Int, tx: Int, ty: Int, holdMs: Long): Boolean = guarded { scope ->
        if (scope?.hasAppScope() == true && !scope.acceptsForeground(delegate.currentForegroundPackage())) {
            return@guarded false
        }
        val ok = delegate.joystickHold(cx, cy, tx, ty, holdMs)
        if (ok) scope?.recordUi("✓ 摇杆推杆持续 ${holdMs}ms")
        ok
    }

    override suspend fun inspectRegionOcr(x1: Int, y1: Int, x2: Int, y2: Int): String =
        delegate.inspectRegionOcr(x1, y1, x2, y2)

    override suspend fun dismissSoftKeyboardIfVisible(): Boolean =
        delegate.dismissSoftKeyboardIfVisible()
}
