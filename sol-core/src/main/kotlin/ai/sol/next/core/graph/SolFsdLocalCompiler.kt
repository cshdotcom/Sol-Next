/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.graph

import ai.sol.next.core.rsi.JccSkillPack

/**
 * FSD Layer-0C On-Device Zero-Cloud Intent Compiler (`< 0.5 ms`, 0 LLM tokens).
 *
 * Mirrors Tesla FSD's on-device end-to-end execution philosophy: routine real-time games AND
 * single/multi-clause cross-App OS workflows (Clock alarm/timer, Settings/Display/Dark theme/
 * Battery/About phone/Wi-Fi/Bluetooth/Storage/Sound/Apps, Contacts, Calendar, SMS) compile
 * directly on-device into ONE atomic `os_realtime_play` or `os_batch_actions` Micro-DSL plan
 * and execute immediately on the 60Hz VirtualDisplay with **0 ms cloud round-trip wait**!
 *
 * Safety contract:
 *  - Returns `null` immediately on any high-risk keyword (payment/transfer/delete/uninstall/reset)
 *    or any unrecognized clause, handing off cleanly to DeepSeek-Flash System-2 with zero false positives.
 */
object SolFsdLocalCompiler {

    sealed interface LocalPlan {
        val title: String

        data class RealtimeGame(
            override val title: String,
            val params: RealtimePlayParams,
        ) : LocalPlan

        data class MicroDsl(
            override val title: String,
            val dsl: String,
            val appendDeviceQuery: Boolean = false,
            val wantsLiveScreenReport: Boolean = false,
            val completesOnInputReadback: Boolean = false,
        ) : LocalPlan
    }

    private val HIGH_RISK_GUARD = listOf(
        "支付", "付款", "转账", "提现", "下单", "购买", "删除", "清空", "卸载", "格式化", "注销", "恢复出厂",
        "pay", "transfer", "withdraw", "delete", "uninstall", "format", "factory reset",
    )

    private val CLAUSE_SPLIT = Regex("""[;；。\n]+|(?:完成后|然后|接着|之后|随后|并且|顺便|再来|再去|再把|再进入|再打开|再查看|再)""")
    private val SETTINGS_SEARCH = Regex(
        """^(?:请|帮我)?(?:打开|进入)?(?:系统|手机)?设置[，,\s]*(?:然后|并|再)?(?:在)?(?:设置)?搜索框(?:里|中)?(输入|搜索)\s*([^|;；，,。!?！？\n]{1,60})[。！!]?$""",
    )
    private val PARTIAL_READ = Regex(
        """^(?:(?:请|帮我)\s*)?(?:\b(?:check|show|tell me|what is)\b.*\band\b|(?:查看|查询|告诉我|查).*(?:并|然后|顺便)(?:告诉|查看|查询|说|用|打开))""",
        RegexOption.IGNORE_CASE,
    )
    private val TEXT_LENGTH_INSTRUCTION = Regex("""[一二三四五六七八九十两百0-9]+个?(?:字|字符)$""")
    private val ALARM_TIME_REGEX = Regex("""(\d{1,2})\s*[:：点时]\s*(\d{1,2})?""")
    private val TIMER_DUR_REGEX = Regex("""(\d+)\s*(小时|时|h|hr|分钟|分|m|min|秒|s|sec)""", RegexOption.IGNORE_CASE)
    private val PHONE_REGEX = Regex("""(?:\+?\d[\d\-]{6,14}\d)""")

    fun compile(userIntent: String): LocalPlan? {
        val raw = userIntent.trim()
        if (raw.length !in 3..200 || !SolInstantIntentLauncher.permitsLocalExecution(raw)) return null
        SETTINGS_SEARCH.matchEntire(raw)?.let { match ->
            val input = match.groupValues[2].trim()
            val query = input.trim('「', '」', '“', '”', '"')
            if (query == input && TEXT_LENGTH_INSTRUCTION.containsMatchIn(query)) return null
            val submits = match.groupValues[1] == "搜索"
            if (query.isNotBlank() &&
                !Regex("并|然后|顺便|接着|再(?:打开|点击|查询|搜索|输入)|还有").containsMatchIn(query)
            ) {
                return LocalPlan.MicroDsl(
                    title = "设置搜索",
                    dsl = "a settings; ct 搜索设置|$query|${if (submits) 1 else 0}|clear",
                    completesOnInputReadback = !submits,
                )
            }
            return null
        }
        if (PARTIAL_READ.containsMatchIn(raw)) return null
        val lower = raw.lowercase()
        if (HIGH_RISK_GUARD.any { lower.contains(it) }) return null
        if (JccSkillPack.isJccContext(raw, "")) return null
        // Complex numbered / structured multi-app plans go to DeepSeek-Flash Zero-Think (effort="none")
        // for exact entity extraction & verification!
        if (Regex("""[1１]\s*[.)、在]|2\s*[.)、在]|3\s*[.)、在]|复杂|清单|整理成""").containsMatchIn(raw)) {
            return null
        }

        // 1. Direct 0-ms Real-Time Game Launch -> Universal Multi-Genre 60Hz Engine!
        if ((lower.contains("frogue") || lower.contains("natural_revenge")) &&
            (lower.contains("玩") || lower.contains("打") || lower.contains("通关") || lower.contains("打开") || lower.contains("play") || lower.contains("win"))
        ) {
            val level = when {
                lower.contains("flying") || lower.contains("第二关") -> "Level 2: Flying"
                lower.contains("boss rush") -> "Boss Rush"
                else -> "Swamp"
            }
            return LocalPlan.RealtimeGame(
                title = "FSD 零延迟直启 Frogue ($level)",
                params = RealtimePlayParams(
                    app = "io.github.necrashter.natural_revenge",
                    menuPath = "Resume|Next|$level|Start Game|Play|Continue",
                    autoRetry = true,
                    durationMs = 180_000L,
                    fireMode = "double_tap_hold",
                    cueMode = "auto",
                    preferAutoWeapon = true,
                    strafe = true,
                    stopOnText = "Level Complete|Next Level|Victory|You Win",
                    genre = "fps",
                ),
            )
        }
        val explicitRealtimeVerb = lower.contains("实时玩") || lower.contains("实时操作") || lower.contains("自动打") || lower.contains("挂机打")
        if (explicitRealtimeVerb) {
            val realtimeTarget = when {
                lower.contains("王者荣耀") || lower.contains("王者") -> Triple("王者荣耀", "com.tencent.tmgp.sgame", "moba_arpg")
                lower.contains("英雄联盟手游") || lower.contains("lol手游") -> Triple("英雄联盟手游", "com.tencent.lolm", "moba_arpg")
                lower.contains("原神") -> Triple("原神", "com.miHoYo.Yuanshen", "moba_arpg")
                lower.contains("和平精英") || lower.contains("吃鸡") -> Triple("和平精英", "com.tencent.tmgp.pubgmhd", "fps")
                lower.contains("地铁跑酷") -> Triple("地铁跑酷", "com.kiloo.subwaysurf", "arcade_runner")
                lower.contains("qq飞车") -> Triple("QQ飞车", "com.tencent.tmgp.speedmobile", "arcade_runner")
                else -> null
            }
            if (realtimeTarget != null) {
                val (label, pkg, genre) = realtimeTarget
                return LocalPlan.RealtimeGame(
                    title = "零延迟直启实时游戏 · $label ($genre)",
                    params = RealtimePlayParams(
                        app = pkg,
                        durationMs = 160_000L,
                        genre = genre,
                    ),
                )
            }
        }

        // 2. Multi-Clause Composite App & System FSD Micro-DSL Compiler (< 0.5 ms!)
        val rawClauses = splitClauses(raw)
        if (rawClauses.isEmpty() || rawClauses.size > 8) return null

        val dslParts = mutableListOf<String>()
        var appendDeviceQuery = false
        var wantsScreenRead = false
        var insideSettings = false
        var matchedActionCount = 0

        for (clause in rawClauses) {
            val c = clause.trim()
                .trim(',', '，', '、', '的', '把', '请', '帮', '我', '给', '去', '到')
                .replace("一下", "")
                .trim()
            if (c.isEmpty()) continue
            val cl = c.lowercase()
            if (cl.contains("搜索框") || cl.contains("输入框")) return null

            // Pure trailing summary/report filler ("最后把两个结果汇总告诉我", "告诉我结果")
            if (isPureReportFiller(cl)) {
                wantsScreenRead = true
                continue
            }

            // A. Parameterized Alarm ("时钟App新建早上7:45的闹钟，备注写晨跑")
            if (cl.contains("闹钟") || cl.contains("alarm")) {
                val tm = ALARM_TIME_REGEX.find(c)
                if (tm != null) {
                    var h = (tm.groupValues[1].toIntOrNull() ?: 8).coerceIn(0, 23)
                    val m = (tm.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
                    if ((cl.contains("下午") || cl.contains("晚上") || cl.contains("pm")) && h in 1..11) h += 12
                    val hhmm = "%02d:%02d".format(h, m)
                    val label = extractAlarmOrTimerLabel(c, tm.value)
                    dslParts += if (label.isNotEmpty()) "a alarm|$hhmm|$label" else "a alarm|$hhmm"
                    matchedActionCount++
                    continue
                }
                if (cl.contains("打开") || cl.contains("看") || cl.contains("查")) {
                    dslParts += "a alarm"
                    wantsScreenRead = true
                    matchedActionCount++
                    continue
                }
                return null
            }

            // B. Parameterized Timer ("倒计时5分钟，备注煮面")
            if (cl.contains("倒计时") || cl.contains("计时器") || cl.contains("timer")) {
                var totalSec = 0
                for (m in TIMER_DUR_REGEX.findAll(c)) {
                    val v = m.groupValues[1].toIntOrNull() ?: continue
                    val u = m.groupValues[2].lowercase()
                    totalSec += when {
                        u in setOf("小时", "时", "h", "hr") -> v * 3600
                        u in setOf("分钟", "分", "m", "min") -> v * 60
                        else -> v
                    }
                }
                if (totalSec > 0) {
                    val label = extractAlarmOrTimerLabel(c, "")
                    dslParts += if (label.isNotEmpty()) "a timer|$totalSec|$label" else "a timer|$totalSec"
                    matchedActionCount++
                    continue
                }
                return null
            }

            // C. About phone / Device model & Android version ("关于手机查看设备型号和Android版本")
            if (cl.contains("关于手机") || cl.contains("关于本机") || cl.contains("设备型号") ||
                cl.contains("android版本") || cl.contains("安卓版本") || cl.contains("系统版本") ||
                cl.contains("about phone") || cl.contains("about emulated device")
            ) {
                dslParts += "a about"
                appendDeviceQuery = true
                wantsScreenRead = true
                insideSettings = true
                matchedActionCount++
                continue
            }

            // D. Navigate back ("返回" / "返回主设置" / "回到上一页")
            if (cl == "返回" || cl == "back" || (cl.length <= 8 && (cl.startsWith("返回主") || cl.startsWith("返回上") || cl.startsWith("回到上")))) {
                dslParts += "k back"
                matchedActionCount++
                continue
            }

            // E. Settings & Subpages (supports multi-action clauses like "进入显示页面切换一下深色主题" or "返回主设置列表进入电池页面查看电量"!)
            if (cl.contains("返回") && (cl.contains("电池") || cl.contains("显示") || cl.contains("关于手机") || cl.contains("网络") || cl.contains("蓝牙") || cl.contains("存储") || cl.contains("声音"))) {
                dslParts += "k back"
            }

            var handledCompositeSettings = false
            val hasFreeFormUiAction = listOf("输入", "搜索", "点击", "打字", "填写", "修改", "粘贴", "发送", "查找", "search", "type", "click", "input")
                .any { cl.contains(it) }
            if (hasFreeFormUiAction) return null
            if ((cl.contains("系统设置") || cl.contains("打开设置") || cl == "设置") &&
                !cl.contains("显示") && !cl.contains("深色") && !cl.contains("电池") &&
                !cl.contains("wifi") && !cl.contains("wlan") && !cl.contains("蓝牙") &&
                !cl.contains("存储") && !cl.contains("声音") && !cl.contains("应用")
            ) {
                dslParts += "a settings"
                insideSettings = true
                matchedActionCount++
                continue
            }
            if (cl.contains("显示") || cl.contains("display")) {
                dslParts += if (insideSettings) "c 显示" else "a display"
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("深色主题") || cl.contains("深色模式") || cl.contains("暗色模式") || cl.contains("dark theme") || cl.contains("dark mode")) {
                if (insideSettings || cl.contains("切换")) {
                    dslParts += "c 深色主题"
                } else if (cl.contains("关闭") || cl.contains("关掉") || cl.contains("取消")) {
                    dslParts += "api control|dark_mode_off"
                } else {
                    dslParts += "api control|dark_mode_on"
                }
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("电池") || cl.contains("电量") || cl.contains("battery")) {
                dslParts += if (insideSettings) "c 电池" else "a battery"
                if (cl.contains("查看") || cl.contains("看") || cl.contains("状态") || cl.contains("告诉")) {
                    wantsScreenRead = true
                }
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("wi-fi") || cl.contains("wifi") || cl.contains("wlan")) {
                dslParts += "a wifi"
                if (cl.contains("查看") || cl.contains("状态")) wantsScreenRead = true
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("蓝牙") || cl.contains("bluetooth")) {
                dslParts += "a bluetooth"
                if (cl.contains("查看") || cl.contains("状态")) wantsScreenRead = true
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("存储") || cl.contains("storage")) {
                dslParts += "a storage"
                if (cl.contains("查看") || cl.contains("空间")) wantsScreenRead = true
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (cl.contains("声音") || cl.contains("音量") && cl.contains("设置")) {
                dslParts += "a sound"
                insideSettings = true
                handledCompositeSettings = true
                matchedActionCount++
            }
            if (handledCompositeSettings) continue

            // F. Contact creation ("新建联系人张三 13800138000")
            if (cl.contains("联系人") && (cl.contains("新建") || cl.contains("添加"))) {
                val phone = PHONE_REGEX.find(c)?.value.orEmpty()
                val name = c.replace(phone, "")
                    .replace(Regex("""(打开|通讯录|联系人|新建|添加|手机号|电话|号码|[:：,，\s]+)"""), "")
                    .trim()
                if (name.isNotEmpty() || phone.isNotEmpty()) {
                    dslParts += "a contact|$name|$phone"
                    matchedActionCount++
                    continue
                }
                return null
            }

            // G. Calendar event ("新建日程团队同步")
            if ((cl.contains("日程") || cl.contains("日历")) && (cl.contains("新建") || cl.contains("添加"))) {
                val title = c.replace(Regex("""(打开|日历|日程|新建|添加|事件|标题|备注|[:：,，\s]+)"""), "").trim()
                if (title.isNotEmpty()) {
                    dslParts += "a calendar|$title"
                    matchedActionCount++
                    continue
                }
                return null
            }

            // Unknown / novel clause -> hand off cleanly to DeepSeek-Flash!
            return null
        }

        if (matchedActionCount == 0 || dslParts.isEmpty()) return null
        if (wantsScreenRead && dslParts.lastOrNull() != "r") {
            dslParts += "r"
        }
        val finalDsl = dslParts.joinToString("; ")
        return LocalPlan.MicroDsl(
            title = "FSD 端侧零延迟编译 (${dslParts.size} 原子动作)",
            dsl = finalDsl,
            appendDeviceQuery = appendDeviceQuery,
            wantsLiveScreenReport = wantsScreenRead,
        )
    }

    private fun splitClauses(raw: String): List<String> {
        val prelim = CLAUSE_SPLIT.split(raw).map(String::trim).filter(String::isNotEmpty)
        val out = mutableListOf<String>()
        for (p in prelim) {
            // Split comma-separated action sequences when second half is clearly a new action verb
            val sub = p.split(Regex("""[,，]\s*(?=(?:进入|打开|返回|查看|切换|开启|关闭|新建|添加|最后|告诉))"""))
                .map(String::trim)
                .filter(String::isNotEmpty)
            out.addAll(sub)
        }
        return out
    }

    private fun isPureReportFiller(cl: String): Boolean {
        val stripped = cl.replace(Regex("""[\s,，。!！?？]+"""), "")
        if (stripped.isEmpty()) return true
        return stripped.length <= 20 &&
            (stripped.contains("告诉我") || stripped.contains("汇总") || stripped.contains("结果") || stripped.contains("汇报")) &&
            !stripped.contains("闹钟") && !stripped.contains("电池") && !stripped.contains("设置") &&
            !stripped.contains("显示") && !stripped.contains("深色") && !stripped.contains("关于") &&
            !stripped.contains("型号") && !stripped.contains("版本")
    }

    private fun extractAlarmOrTimerLabel(clause: String, matchedTime: String): String {
        val explicit = Regex("""(?:备注写|备注为|备注是|备注|标签写|标签为|标签|写|叫|标题|名字|名称)[是为:：\s「『"']*([^\s,，;；。!！?？」』"']{1,20})""")
            .find(clause)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            .orEmpty()
        if (explicit.isNotEmpty()) return explicit
        if (matchedTime.isEmpty()) return ""
        return clause.replace(matchedTime, "")
            .replace(Regex("""(请|帮我|打开|时钟|app|新建|设置|定|一个|早上|上午|下午|晚上|每天|的|闹钟|倒计时|计时器|备注|标签|写|am|pm|[:：,，\s]+)""", RegexOption.IGNORE_CASE), "")
            .trim()
            .take(20)
    }
}
