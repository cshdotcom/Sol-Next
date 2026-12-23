// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import java.text.Normalizer
import java.time.LocalDate
import java.time.Month
import java.time.MonthDay
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID

data class DotAlert(val id: String, val source: String, val text: String, val createdMs: Long)

/** Local, bounded classifications. A record never contains notification content or a notification key. */
internal object DotAlertRules {
    const val DAY = 86_400_000L
    enum class Source { GMAIL, CALENDAR, OUTLOOK }
    enum class Kind { DYNADOT, CONTACT, DEADLINE, RESCHEDULE, CANCEL }
    data class DateHint(val year: Int, val month: Int, val day: Int) {
        init {
            if (year == 0) MonthDay.of(month, day) else {
                require(year in 1900..2199)
                LocalDate.of(year, month, day)
            }
        }
        fun label(zh: Boolean): String = if (zh) {
            (if (year != 0) "$year 年 " else "") + "$month 月 $day 日"
        } else {
            Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " $day" +
                if (year != 0) ", $year" else ""
        }
    }

    data class Fact(val source: Source, val kind: Kind, val date: DateHint?, val before: Boolean = false) {
        fun message(zh: Boolean): String {
            val label = date?.label(zh)
            val whenDue = when {
                label == null -> if (zh) "未看到明确的截止日期" else "No clear deadline was shown"
                zh -> if (before) "要求在 ${label}前处理" else "截止日期为 $label"
                else -> if (before) "Action is requested before $label" else "The deadline shown is $label"
            }
            return when (kind) {
                Kind.DYNADOT -> if (zh)
                    "收到 Dynadot 联系人验证提醒，$whenDue。还不能确认是否已验证，也无法确定涉及哪个域名。请直接登录 Dynadot 官方后台，查看对应联系人的 gTLD Verified 状态。"
                else "A notification mentions Dynadot contact verification. $whenDue. The verification status and domain are unknown. Sign in to Dynadot directly and check gTLD Verified for the relevant contact."
                Kind.CONTACT -> if (zh)
                    "收到联系人验证提醒，$whenDue。是否已通过还不确定，请直接在服务商的官方后台核对。"
                else "A notification requests contact verification. $whenDue. Check the provider’s official dashboard to see whether the contact is verified."
                Kind.DEADLINE -> if (zh)
                    "收到截止提醒，$whenDue。还不确定事情是否已办完，请打开来源应用核对。"
                else "A deadline reminder arrived. $whenDue. Completion is unknown. Open the source app to check."
                Kind.RESCHEDULE, Kind.CANCEL -> {
                    val cancel = kind == Kind.CANCEL
                    if (zh) {
                        val change = if (cancel) "会议取消" else "会议变更"
                        val hint = label?.let { "，通知提到了 $it" }.orEmpty()
                        "收到${change}提醒$hint。最新安排仍需确认，请打开日历核对。"
                    } else {
                        val change = if (cancel) "cancellation" else "change"
                        val hint = label?.let { " It mentions $it." }.orEmpty()
                        "A meeting $change notice arrived.$hint Check your calendar for the latest arrangements."
                    }
                }
            }
        }
    }

    data class Record(val fact: Fact, val created: Long, val dismissed: Boolean = false,
                      val id: String = UUID.randomUUID().toString()) {
        fun display(zh: Boolean): DotAlert {
            val source = when (fact.source) {
                Source.GMAIL -> "Gmail"
                Source.CALENDAR -> if (zh) "Google 日历" else "Google Calendar"
                Source.OUTLOOK -> "Outlook"
            }
            return DotAlert(id, source, fact.message(zh), created)
        }
        fun encode(): String = with(fact) {
            listOf(id, source.name, kind.name, date?.year ?: 0, date?.month ?: 0, date?.day ?: 0,
                before, created, dismissed).joinToString("|")
        }
    }

    fun decode(serial: String, now: Long): List<Record> = serial.lineSequence().take(20).mapNotNull { line ->
        if (line.length !in 1..150) return@mapNotNull null
        runCatching {
            val p = line.split('|')
            require(p.size == 9 && UUID.fromString(p[0]).toString() == p[0])
            val date = if (p[4] == "0") null else DateHint(p[3].toInt(), p[4].toInt(), p[5].toInt())
            val fact = Fact(Source.valueOf(p[1]), Kind.valueOf(p[2]), date, p[6].toBooleanStrict())
            val record = Record(fact, p[7].toLong(), p[8].toBooleanStrict(), p[0])
            val age = now - record.created
            require(record.created > 0 && age >= 0 && age < (if (record.dismissed) DAY else 7 * DAY))
            record
        }.getOrNull()
    }.toList()

    fun accept(existing: List<Record>, fact: Fact, now: Long): List<Record>? {
        val recent = existing.filter { now - it.created in 0 until DAY }
        if (recent.size >= 6 || recent.any { it.fact == fact }) return null
        return listOf(Record(fact, now)) + existing.take(19)
    }

    fun source(pkg: String): Source? = when (pkg) {
        "com.google.android.gm" -> Source.GMAIL
        "com.google.android.calendar" -> Source.CALENDAR
        "com.microsoft.office.outlook" -> Source.OUTLOOK
        else -> null
    }

    fun eligible(granted: String?, current: String?, since: Long, connectedAt: Long, posted: Long,
                 now: Long, sameProfile: Boolean, systemAllowed: Boolean): Boolean =
        !current.isNullOrBlank() && current == granted && sameProfile && systemAllowed &&
            since > 0 && connectedAt > 0 && posted in maxOf(since, connectedAt, now - 120_000L)..now

    private val sensitive = Regex(
        """验证码|验证代码|校验码|口令|动态码|登录|密码|安全码|安全代码|取件码|提取码|授权码|确认码|密钥|私钥|令牌|银行|账户安全|信用卡|银行卡|转账|账单|余额|贷款|汇款|收款|支付|退款|付款|交易|金融|理财|钱包|保险|发票|还款|转款|证券|提现|消费提醒|""" +
            """\b(?:otp|pin|2fa|mfa|pass(?:word|code)|code|one[- ]?time|security|authentication|authenticator|token|secret|sign[- ]?in|log[- ]?in|bank\w*|payment|wallet|invoice|payroll|pay(?:pal)?|balance|card|loan|debit|credit|transaction|refund|transfer|deposit|withdrawal|crypto\w*)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val digits = Regex("""\d(?:[ \t.-]?\d){3,}""")
    private val mixedCode = Regex("""\b(?=[A-Za-z0-9]{5,16}\b)(?=[A-Za-z0-9]*[0-9])[A-Za-z0-9]+\b""")
    private val addresses = Regex("""(?i)(?:https?://|www\.|mailto:)\S+|[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,255}""")
    private val contact = Regex(
        """联系人(?:资料|信息|邮箱|邮件地址)?(?:需要|尚未|待|请|的)?(?:验证|核验|确认)|(?:核验|验证|确认)(?:您的?)?(?:域名)?联系人|""" +
            """\b(?:contact(?: information| info| details| record| email| address)? (?:verification|validation|must be verified|needs verification)|(?:verify|validate|confirm)(?: your| the)? (?:domain )?contact)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val completed = Regex(
        """已(?:经)?(?:完成验证|通过验证|验证成功|验证|核验)|验证(?:已)?(?:完成|成功|通过)|无需(?:操作|验证)|(?:未|没有)(?:取消|变更|改期)|""" +
            """\b(?:already verified|successfully verified|verification (?:complete[d]?|successful)|no action (?:is )?required|not (?:cancell?ed|rescheduled|changed))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val meeting = Regex("""会议|日程|活动|邀请|\b(meeting|event|invitation|appointment)\b""", RegexOption.IGNORE_CASE)
    private val cancel = Regex("""取消|作废|\bcancell?(?:ed|ation)\b""", RegexOption.IGNORE_CASE)
    private val moved = Regex("""调整|变更|更改|更新|改期|推迟|延后|提前|\b(?:rescheduled|updated|changed|postponed|moved|new time)\b""", RegexOption.IGNORE_CASE)
    private val dynadot = Regex("""(?<![a-z0-9])dynadot(?![a-z0-9.])""", RegexOption.IGNORE_CASE)
    private const val MON = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private val datePattern = Regex(
        """(?<!\d)(?:(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]|(\d{4})[-/](\d{1,2})[-/](\d{1,2})|""" +
            """\b($MON)\.?\s+(\d{1,2})(?:st|nd|rd|th)?(?:(?:,\s*|\s+)(\d{4}))?|\b(\d{1,2})(?:st|nd|rd|th)?\s+(?:of\s+)?($MON)\.?(?:(?:,\s*|\s+)(\d{4}))?|今天|明天|\btoday\b|\btomorrow\b)(?!\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val duePrefix = Regex("""(?:截止(?:时间|日期)?|截至|到期(?:日)?)(?:是|为|到|至)?[\s:：]*$|\b(?:by|before|due(?: date)?|deadline)(?:\s+(?:is|on|of|by))?[\s:：]*$""", RegexOption.IGNORE_CASE)
    private val dueSuffix = Regex("""^\s*(?:之前|以前|前|截止|到期)""")

    private fun parseDate(match: MatchResult, today: LocalDate): DateHint? = runCatching {
        val g = match.groupValues
        fun year(i: Int) = g[i].toIntOrNull() ?: 0
        fun month(i: Int) = Month.values().first {
            it.name.take(3).equals(g[i].take(3), ignoreCase = true)
        }.value
        when {
            g[2].isNotEmpty() -> DateHint(year(1), g[2].toInt(), g[3].toInt())
            g[4].isNotEmpty() -> DateHint(year(4), g[5].toInt(), g[6].toInt())
            g[7].isNotEmpty() -> DateHint(year(9), month(7), g[8].toInt())
            g[10].isNotEmpty() -> DateHint(year(12), month(11), g[10].toInt())
            else -> {
                val day = if (match.value == "明天" || match.value.equals("tomorrow", true)) today.plusDays(1) else today
                DateHint(day.year, day.monthValue, day.dayOfMonth)
            }
        }
    }.getOrNull()

    private fun clean(value: CharSequence?, max: Int): String? {
        if (value == null) return ""
        if (value.length > max) return null
        val line = Normalizer.normalize(value, Normalizer.Form.NFKC).filterNot { it.category == CharCategory.FORMAT }
        if (sensitive.containsMatchIn(line)) return null
        val stripped = addresses.replace(line, " ").trim()
        val nonDate = datePattern.replace(stripped, " ")
        if (digits.containsMatchIn(nonDate) || mixedCode.containsMatchIn(nonDate)) return null
        return stripped
    }

    /** Inspect the subject first. Never request further fields after a sensitive match. */
    fun detect(source: Source, title: CharSequence?, short: () -> CharSequence?, expanded: () -> CharSequence?,
               today: LocalDate): Fact? {
        val heading = clean(title, 180) ?: return null
        val brief = clean(short(), 768) ?: return null
        val detail = clean(expanded(), 2048) ?: return null
        val message = listOf(heading, brief, detail).distinct().joinToString("\n")
        if (completed.containsMatchIn(message)) return null
        val mentions = datePattern.findAll(message).mapNotNull { match ->
            val date = parseDate(match, today) ?: return@mapNotNull null
            val left = message.substring(maxOf(0, match.range.first - 28), match.range.first)
            val right = message.substring(match.range.last + 1).take(12)
            val due = duePrefix.containsMatchIn(left) || dueSuffix.containsMatchIn(right)
            val before = left.trimEnd().endsWith("before", true) || right.trimStart().startsWith("前") ||
                right.trimStart().startsWith("之前") || right.trimStart().startsWith("以前")
            Triple(date, due, before)
        }.distinct().toList()
        val bound = mentions.filter { it.second }.singleOrNull()
        if (contact.containsMatchIn(message)) {
            val kind = if (dynadot.containsMatchIn(message)) Kind.DYNADOT else Kind.CONTACT
            return Fact(source, kind, bound?.first, bound?.third == true)
        }
        if (meeting.containsMatchIn(message)) {
            val kind = when {
                cancel.containsMatchIn(message) -> Kind.CANCEL
                moved.containsMatchIn(message) -> Kind.RESCHEDULE
                else -> null
            }
            if (kind != null) return Fact(source, kind, mentions.map { it.first }.distinct().singleOrNull())
        }
        return bound?.let { Fact(source, Kind.DEADLINE, it.first, it.third) }
    }
}
