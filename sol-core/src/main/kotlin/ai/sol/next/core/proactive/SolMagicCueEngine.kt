/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.proactive

/**
 * Android 16/17 "Magic Cue 2.0" On-Device Contextual Proactive Engine.
 *
 * Strictly local (`< 0.1ms`, 0 cloud calls, 0 configuration): inspects transient signals
 * (recent notification text, clipboard snippet, or low battery) across 12 high-value everyday
 * contexts and surfaces at most ONE whisper-quiet 1-tap action pill directly above the composer.
 */
object SolMagicCueEngine {

    enum class CueActionKind {
        COPY_TEXT,
        RUN_PROMPT,
        OPEN_CALL_WITH_NUMBER,
    }

    data class MagicCue(
        val badge: String,
        val label: String,
        val kind: CueActionKind,
        val payload: String,
    )

    private val OTP_REGEX = Regex("""(?:验证码|校验码|动态码|动态口令|code|otp)[^\d]{0,10}(\d{4,8})\b""", RegexOption.IGNORE_CASE)
    private val OTP_BEFORE_REGEX = Regex("""(?<!\d)(\d{4,8})\s*(?:为|是)(?:您|你)?的?[^\n，,。；;]{0,8}(?:验证码|校验码|动态码|动态口令)""")
    private val TRACKING_REGEX = Regex("""\b((?:SF|JD|YT|ZTO|YTO|STO|JT|EMS)\d{10,16})\b""", RegexOption.IGNORE_CASE)
    private val FLIGHT_TRAIN_REGEX = Regex("""(?<![A-Za-z0-9-])((?:CA|MU|CZ|HU|ZH|MF|3U|SC|HO|9C|GS|FM)\d{3,4}|[GDCZTK]\d{1,4})\b""")
    private val TRAVEL_CONTEXT_REGEX = Regex("""(航班|值机|登机|起飞|高铁|动车|列车|车次|检票|火车|机票|机场|车站)""")
    private val STRICT_FLIGHT_REGEX = Regex("""^(?:CA|MU|CZ|HU|ZH|MF|3U|SC|HO|9C|GS|FM)\d{3,4}$""")
    private val ECOM_LINK_REGEX = Regex("""(?:taobao\.com|tmall\.com|jd\.com|pinduoduo\.com|yangkeduo\.com|tb\.cn|3\.cn|[￥$€][A-Za-z0-9]{8,14}[￥$€])""", RegexOption.IGNORE_CASE)
    private val MEETING_TIME_REGEX = Regex("""((?:今天|明天|后天|周[一二三四五六日天]|星期[一二三四五六日天]|\d{1,2}月\d{1,2}[日号]).{0,6}(?:上午|下午|晚上|明早)?\d{1,2}[:点时]\d{0,2}.{0,14}(?:开会|会议|面试|提醒|约|出发|值机|打卡))""")
    private val CURRENCY_REGEX = Regex("""(\$\s?\d+(?:[.,]\d+)?|€\s?\d+(?:[.,]\d+)?|£\s?\d+(?:[.,]\d+)?|\d+(?:[.,]\d+)?\s?(?:USD|EUR|GBP|JPY|HKD))""", RegexOption.IGNORE_CASE)
    private val CN_MOBILE_REGEX = Regex("""(?<!\d)(1[3-9]\d{9})(?!\d)""")
    private val SERVICE_HOTLINE_REGEX = Regex("""(?<!\d)(10086|10010|10000|95\d{3}|400\d{7})(?!\d)""")
    private val URL_REGEX = Regex("""https?://[^\s\u4e00-\u9fa5]{8,180}""", RegexOption.IGNORE_CASE)
    private val ADDRESS_HINT_REGEX = Regex("""(?:省|市|区|县|路|街|大道|广场|大厦|酒店|餐厅|医院|机场|火车站).{2,18}(?:号|楼|店|室|站|口)""")

    fun evaluate(
        latestNoticeText: String = "",
        clipboardText: String = "",
        batteryPct: Int = 100,
    ): MagicCue? {
        // Priority 1: Fresh OTP / verification code in latest notification -> 1-tap copy!
        if (latestNoticeText.isNotBlank()) {
            val otpMatch = OTP_REGEX.find(latestNoticeText) ?: OTP_BEFORE_REGEX.find(latestNoticeText)
            otpMatch?.let { m ->
                val code = m.groupValues[1]
                return MagicCue(
                    badge = "Magic Cue",
                    label = "一键复制验证码 · $code",
                    kind = CueActionKind.COPY_TEXT,
                    payload = code,
                )
            }
            // Priority 1b: Meeting / flight cue inside fresh notification
            FLIGHT_TRAIN_REGEX.find(latestNoticeText)?.let { m ->
                val no = m.groupValues[1].uppercase()
                if (TRAVEL_CONTEXT_REGEX.containsMatchIn(latestNoticeText)) {
                    return MagicCue(
                        badge = "Magic Cue",
                        label = "查行程动态 · $no",
                        kind = CueActionKind.RUN_PROMPT,
                        payload = "帮我查询航班或车次 $no 的最新正晚点状态、登机口或检票口信息",
                    )
                }
            }
        }

        val clip = clipboardText.trim()
        if (clip.length in 3..500) {
            // Priority 2: Express tracking number on clipboard -> 1-tap parcel lookup!
            TRACKING_REGEX.find(clip)?.let { m ->
                val no = m.groupValues[1].uppercase()
                return MagicCue(
                    badge = "Magic Cue",
                    label = "查快递进度 · ${no.take(12)}",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "帮我查询快递单号 $no 的最新物流进度",
                )
            }
            // Priority 3: E-commerce share link / Taokouling -> 1-tap cross-platform price comparison!
            if (ECOM_LINK_REGEX.containsMatchIn(clip)) {
                return MagicCue(
                    badge = "Magic Cue",
                    label = "全网三平台同款比价",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "帮我识别这段商品链接或口令对应的商品，并在淘宝、京东和拼多多比价汇总最划算价格：\n$clip",
                )
            }
            // Priority 4: Flight / High-speed train number -> 1-tap itinerary check!
            // Require either a 2-letter airline code (e.g. CA1831), standalone short code, or explicit travel context
            // so tech snippets like "USB-C1" or "K2 model" never false-trigger!
            FLIGHT_TRAIN_REGEX.find(clip)?.let { m ->
                val code = m.groupValues[1].uppercase()
                val looksLikeTravel = STRICT_FLIGHT_REGEX.matches(code) ||
                    clip.equals(code, ignoreCase = true) ||
                    TRAVEL_CONTEXT_REGEX.containsMatchIn(clip)
                if (looksLikeTravel && clip.length <= 80 && !URL_REGEX.containsMatchIn(clip)) {
                    return MagicCue(
                        badge = "Magic Cue",
                        label = "查航班/车次 · $code",
                        kind = CueActionKind.RUN_PROMPT,
                        payload = "帮我查询航班或高铁车次 $code 的实时动态、出发到达时间与检票/登机口信息",
                    )
                }
            }
            // Priority 5: Meeting / Reminder text -> 1-tap calendar / alarm setup!
            MEETING_TIME_REGEX.find(clip)?.let { m ->
                val hint = m.groupValues[1].take(16)
                return MagicCue(
                    badge = "Magic Cue",
                    label = "一键建日程提醒 · $hint",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "请根据这段信息帮我设置系统日程或闹钟提醒：$clip",
                )
            }
            // Priority 6: Phone number or customer service hotline on clipboard -> 1-tap AI Call!
            val phoneMatch = CN_MOBILE_REGEX.find(clip)?.groupValues?.get(1)
                ?: SERVICE_HOTLINE_REGEX.find(clip)?.groupValues?.get(1)
            if (phoneMatch != null && clip.length <= 36) {
                return MagicCue(
                    badge = "Magic Cue",
                    label = "AI 帮我拨打 · $phoneMatch",
                    kind = CueActionKind.OPEN_CALL_WITH_NUMBER,
                    payload = phoneMatch,
                )
            }
            // Priority 7: Address on clipboard -> 1-tap Amap navigation!
            if (clip.length <= 64 && ADDRESS_HINT_REGEX.containsMatchIn(clip)) {
                return MagicCue(
                    badge = "Magic Cue",
                    label = "高德导航 · ${clip.take(14)}",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "打开高德地图搜索并导航前往 $clip",
                )
            }
            // Priority 8: Foreign currency price -> 1-tap RMB conversion!
            CURRENCY_REGEX.find(clip)?.let { m ->
                val amt = m.groupValues[1].trim()
                if (clip.length <= 80 && !URL_REGEX.containsMatchIn(clip)) {
                    return MagicCue(
                        badge = "Magic Cue",
                        label = "换算人民币 · $amt",
                        kind = CueActionKind.RUN_PROMPT,
                        payload = "请帮我把「$amt」换算为人民币，并简洁说明相关价格背景：$clip",
                    )
                }
            }
            // Priority 9: Web URL -> 1-tap AI deep summary!
            URL_REGEX.find(clip)?.let { m ->
                val url = m.groupValues[0]
                return MagicCue(
                    badge = "Magic Cue",
                    label = "AI 精读总结链接内容",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "帮我打开并精读这个网页链接的核心内容，提炼结构化要点报告：$url",
                )
            }
            // Priority 10: Long foreign-language English snippet -> 1-tap translation!
            val asciiLetters = clip.count { it in 'a'..'z' || it in 'A'..'Z' }
            val cjkChars = clip.count { it in '\u4e00'..'\u9fa5' }
            if (clip.length >= 24 && asciiLetters >= 16 && cjkChars == 0) {
                return MagicCue(
                    badge = "Magic Cue",
                    label = "翻译剪贴板英文内容",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "请将以下内容准确简洁地翻译为中文，并提炼 3 条核心要点：\n$clip",
                )
            }
            // Priority 11: Multi-line shopping / todo checklist -> 1-tap action plan!
            val nonEmptyLines = clip.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (nonEmptyLines.size >= 3 && clip.length <= 300) {
                return MagicCue(
                    badge = "Magic Cue",
                    label = "整理清单并安排执行 (${nonEmptyLines.size} 项)",
                    kind = CueActionKind.RUN_PROMPT,
                    payload = "请帮我把剪贴板里的这份清单整理成优先级明确的执行计划，并说明哪些项可以交给你直接自动完成：\n$clip",
                )
            }
        }

        // Priority 12: Low battery proactive care
        if (batteryPct in 1..18) {
            return MagicCue(
                badge = "Magic Cue",
                label = "电量仅 ${batteryPct}% · 一键省电调暗屏幕",
                kind = CueActionKind.RUN_PROMPT,
                payload = "把屏幕亮度调低到 25%，然后帮我打开系统设置查看电池耗电情况",
            )
        }
        return null
    }
}
