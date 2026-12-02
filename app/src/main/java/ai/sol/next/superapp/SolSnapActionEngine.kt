/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar
import java.util.UUID

/**
 * **4-Team Consensus Killer Feature #1 — 「分享/截屏一眼办妥」（Snap & Share Instant Action）**
 *
 * Unanimously selected by Antigravity + Gemini 4 Carbon + Claude Opus 5.5 + Codex GPT-6.2 Astra:
 *  1. **群通知/截图 → 免权限一键存系统日历**: Extracts title, date/time, location, and items to bring;
 *     launches `Intent.ACTION_INSERT` (`CalendarContract.Events.CONTENT_URI`) with ZERO calendar
 *     permissions required (Codex Round-2 rule: tells user to confirm save in Calendar editor!).
 *  2. **快递短信/通知 → 大号取件码核销清单**: Extracts station & pickup codes while strictly filtering
 *     out SMS OTP/验证码 codes; supports persistent check-off state at the pickup locker.
 *  3. **长语音/碎念 → 一键整理为可发送微信/邮件回复**: Cleans spoken filler words while preserving
 *     exact dates, times, numbers, and questions for 1-tap copy or system share.
 */
class SolSnapActionEngine(context: Context) {

    @Serializable
    data class CalendarDraft(
        val title: String,
        val beginTimeMs: Long,
        val endTimeMs: Long,
        val timeLabel: String,
        val location: String = "",
        val itemsToBring: String = "",
        val sourceExcerpt: String = "",
        val dateAmbiguous: Boolean = false,
    )

    @Serializable
    data class PickupItem(
        val id: String,
        val code: String,
        val station: String,
        val sourceExcerpt: String,
        val pickedUp: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class SnapAnalysisResult(
        val kind: String, // "calendar" | "pickup" | "reply" | "general"
        val headline: String,
        val calendarDraft: CalendarDraft? = null,
        val pickups: List<PickupItem> = emptyList(),
        val polishedReply: String = "",
        val bullets: List<String> = emptyList(),
    )

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pickupFile = File(File(appContext.filesDir, "snap"), "pickup_checklist_v1.json")
    private val lock = Any()

    fun analyzeText(rawText: String, preferredMode: String = "auto"): SnapAnalysisResult {
        val clean = rawText.trim()
        if (clean.isEmpty()) {
            return SnapAnalysisResult(
                kind = "general",
                headline = "请粘贴或分享一段通知、短信或语音内容",
                bullets = listOf("支持家长群通知一键转日历、快递取件码自动汇总、长语音润色微信回复"),
            )
        }

        val pickups = extractPickupCodes(clean)
        val calDraft = extractCalendarDraft(clean)
        val reply = polishSpokenReply(clean)

        val chosenKind = when (preferredMode.lowercase()) {
            "calendar" -> "calendar"
            "pickup" -> "pickup"
            "reply" -> "reply"
            else -> when {
                pickups.isNotEmpty() -> "pickup"
                calDraft != null -> "calendar"
                clean.length >= 16 && Regex("""(不行|可以|问下|回他|回复|跟他说|告诉他|帮我回|周[一二三四五六日天])""").containsMatchIn(clean) -> "reply"
                else -> "general"
            }
        }

        if (pickups.isNotEmpty()) {
            mergePickups(pickups)
        }

        return when (chosenKind) {
            "pickup" -> SnapAnalysisResult(
                kind = "pickup",
                headline = if (pickups.isNotEmpty()) "已识别 ${pickups.size} 个取件码（已自动过滤验证码）" else "未检测到取件码（已排除验证码短信）",
                pickups = pickups,
                bullets = pickups.map { "${it.code} · ${it.station}" },
            )
            "calendar" -> {
                val draft = calDraft ?: fallbackCalendarDraft(clean)
                SnapAnalysisResult(
                    kind = "calendar",
                    headline = "已提取日程：${draft.title}",
                    calendarDraft = draft,
                    bullets = buildList {
                        add("时间：${draft.timeLabel}")
                        if (draft.location.isNotBlank()) add("地点：${draft.location}")
                        if (draft.itemsToBring.isNotBlank()) add("需携带：${draft.itemsToBring}")
                    },
                )
            }
            "reply" -> SnapAnalysisResult(
                kind = "reply",
                headline = "已整理为可直接发送的回复（保留全部日期与数字）",
                polishedReply = reply,
                bullets = listOf(reply),
            )
            else -> SnapAnalysisResult(
                kind = "general",
                headline = "一眼办妥 · 已提炼核心要点",
                calendarDraft = calDraft,
                pickups = pickups,
                polishedReply = reply,
                bullets = clean.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(5),
            )
        }
    }

    fun analyzeTextJson(rawText: String, preferredMode: String = "auto"): String =
        json.encodeToString(analyzeText(rawText, preferredMode))

    /**
     * Opens the native Android Calendar event editor via `Intent.ACTION_INSERT` (`Events.CONTENT_URI`).
     * Requires ZERO runtime calendar permissions!
     * Follows Codex Round-2 UX rule: returns a reminder for user to confirm Save in Calendar.
     */
    fun openCalendarDraftIntent(
        title: String,
        beginTimeMs: Long,
        endTimeMs: Long,
        location: String,
        description: String,
    ): Pair<Boolean, String> = runCatching {
        val safeBegin = if (beginTimeMs > 0L) beginTimeMs else System.currentTimeMillis() + 3_600_000L
        val safeEnd = if (endTimeMs > safeBegin) endTimeMs else safeBegin + 3_600_000L
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title.ifBlank { "Sol 日程提醒" })
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, safeBegin)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, safeEnd)
            if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
        true to "已为您填好日程草稿，请在系统日历中确认保存"
    }.getOrElse {
        false to "未能拉起系统日历：${it.message.orEmpty()}"
    }

    fun listPickups(): List<PickupItem> = synchronized(lock) {
        if (!pickupFile.isFile) return emptyList()
        runCatching { json.decodeFromString<List<PickupItem>>(pickupFile.readText()) }.getOrDefault(emptyList())
    }

    fun listPickupsJson(): String = json.encodeToString(listPickups())

    fun togglePickupDone(id: String): String {
        synchronized(lock) {
            val updated = listPickups().map { if (it.id == id) it.copy(pickedUp = !it.pickedUp) else it }
            savePickupsLocked(updated)
            return json.encodeToString(updated)
        }
    }

    fun clearDonePickups(): String {
        synchronized(lock) {
            val rem = listPickups().filterNot { it.pickedUp }
            savePickupsLocked(rem)
            return json.encodeToString(rem)
        }
    }

    private fun mergePickups(newItems: List<PickupItem>) {
        synchronized(lock) {
            val cur = listPickups().toMutableList()
            val existingCodes = cur.map { it.code.uppercase() }.toMutableSet()
            for (it in newItems) {
                if (existingCodes.add(it.code.uppercase())) {
                    cur.add(0, it)
                }
            }
            savePickupsLocked(cur.take(30))
        }
    }

    private fun savePickupsLocked(items: List<PickupItem>) {
        runCatching {
            pickupFile.parentFile?.mkdirs()
            pickupFile.writeText(json.encodeToString(items))
        }
    }

    /** Extracts pickup codes while strictly excluding SMS OTP / 验证码 lines! */
    fun extractPickupCodes(text: String): List<PickupItem> {
        val out = mutableListOf<PickupItem>()
        val seen = mutableSetOf<String>()
        val otpPattern = Regex("""(验证码|动态码|校验码|登录码|安全码|verification\s*code|otp)""", RegexOption.IGNORE_CASE)
        val pickupHint = Regex("""(取件码|提货码|取货码|凭码|驿站|丰巢|快递柜|菜鸟|兔喜|妈妈驿站|极兔|顺丰|京东快递|代收点)""")
        val codeRegex = Regex("""(?:取件码|提货码|取货码|凭码|取件)[：:\s为是]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,5}){1,3}|[0-9]{4,8})""")
        val dashCodeRegex = Regex("""\b([0-9]{1,2}-[0-9]{1,2}-[0-9]{3,5}|[A-Za-z][0-9]?-?[0-9]{2,5})\b""")
        val stationRegex = Regex("""【([^】]{2,20})】|(?:至|到|在|已到)([^，,。.\s]{2,18}(?:驿站|丰巢|快递柜|代收点|超市|门卫|自提点))""")

        val blocks = text.split(Regex("""\n{2,}|(?=【)""")).map { it.trim() }.filter { it.isNotEmpty() }
        for (block in blocks) {
            if (otpPattern.containsMatchIn(block) && !pickupHint.containsMatchIn(block)) continue
            if (!pickupHint.containsMatchIn(block)) continue

            val station = stationRegex.find(block)?.let { m ->
                m.groupValues[1].ifBlank { m.groupValues[2] }
            }?.trim()?.ifBlank { "快递驿站" } ?: "快递驿站"

            val matches = buildList {
                codeRegex.findAll(block).forEach { add(it.groupValues[1]) }
                if (isEmpty()) dashCodeRegex.findAll(block).forEach { add(it.groupValues[1]) }
            }
            for (rawCode in matches) {
                val c = rawCode.trim().uppercase()
                if (c.length < 4 || !seen.add(c)) continue
                out += PickupItem(
                    id = "pk_" + UUID.randomUUID().toString().take(8),
                    code = c,
                    station = station,
                    sourceExcerpt = block.take(90),
                )
            }
        }
        return out
    }

    fun extractCalendarDraft(text: String): CalendarDraft? {
        val timeHint = Regex("""(今天|明天|后天|大后天|本周|下周|周[一二三四五六日天]|星期[一二三四五六日天]|\d{1,2}月\d{1,2}[日号]|\d{1,2}[:：点]\d{0,2})""")
        if (!timeHint.containsMatchIn(text)) return null

        val cal = Calendar.getInstance()
        var ambiguous = true

        // Day offset
        val mdMatch = Regex("""(\d{1,2})月(\d{1,2})[日号]""").find(text)
        when {
            mdMatch != null -> {
                val m = mdMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 12) ?: (cal.get(Calendar.MONTH) + 1)
                val d = mdMatch.groupValues[2].toIntOrNull()?.coerceIn(1, 31) ?: cal.get(Calendar.DAY_OF_MONTH)
                cal.set(Calendar.MONTH, m - 1)
                cal.set(Calendar.DAY_OF_MONTH, d)
                ambiguous = false
            }
            text.contains("大后天") -> { cal.add(Calendar.DAY_OF_YEAR, 3); ambiguous = false }
            text.contains("后天") -> { cal.add(Calendar.DAY_OF_YEAR, 2); ambiguous = false }
            text.contains("明天") -> { cal.add(Calendar.DAY_OF_YEAR, 1); ambiguous = false }
            text.contains("今天") -> { ambiguous = false }
            else -> {
                val wdMatch = Regex("""(?:下?周|星期)([一二三四五六日天])""").find(text)
                if (wdMatch != null) {
                    val targetDow = when (wdMatch.groupValues[1]) {
                        "一" -> Calendar.MONDAY
                        "二" -> Calendar.TUESDAY
                        "三" -> Calendar.WEDNESDAY
                        "四" -> Calendar.THURSDAY
                        "五" -> Calendar.FRIDAY
                        "六" -> Calendar.SATURDAY
                        else -> Calendar.SUNDAY
                    }
                    val nextWeek = wdMatch.value.startsWith("下")
                    var diff = (targetDow - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7
                    if (diff == 0 || nextWeek) diff += 7
                    cal.add(Calendar.DAY_OF_YEAR, diff)
                    ambiguous = false
                }
            }
        }

        // Hour / minute
        val hmMatch = Regex("""(?:(上午|早上|下午|晚上|中午)\s*)?(\d{1,2})[:：点](\d{1,2}|半)?""").find(text)
        if (hmMatch != null) {
            val period = hmMatch.groupValues[1]
            var h = hmMatch.groupValues[2].toIntOrNull() ?: 9
            val minRaw = hmMatch.groupValues[3]
            val min = when {
                minRaw == "半" -> 30
                minRaw.isNotEmpty() -> minRaw.toIntOrNull()?.coerceIn(0, 59) ?: 0
                else -> 0
            }
            if ((period == "下午" || period == "晚上") && h in 1..11) h += 12
            cal.set(Calendar.HOUR_OF_DAY, h.coerceIn(0, 23))
            cal.set(Calendar.MINUTE, min)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            ambiguous = false
        } else {
            cal.set(Calendar.HOUR_OF_DAY, 9)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
        }

        val loc = Regex("""(?:地点|在|前往|地址)[：:\s]*([^，,。.\n]{2,24})""").find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val bring = Regex("""(?:请?带好?|携带|准备)[：:\s]*([^，,。.\n]{2,28})""").find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val firstLine = text.lines().firstOrNull { it.trim().length >= 4 }?.trim().orEmpty()
        val title = firstLine.replace(Regex("""^(通知|群通知|提醒|各位家长)[：:\s]*"""), "").take(28).ifBlank { "群通知日程" }
        val timeLabel = "%d月%d日 %02d:%02d".format(
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
        return CalendarDraft(
            title = title,
            beginTimeMs = cal.timeInMillis,
            endTimeMs = cal.timeInMillis + 3_600_000L,
            timeLabel = timeLabel,
            location = loc,
            itemsToBring = bring,
            sourceExcerpt = text.take(160),
            dateAmbiguous = ambiguous,
        )
    }

    private fun fallbackCalendarDraft(clean: String): CalendarDraft {
        val cal = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1); set(Calendar.MINUTE, 0) }
        return CalendarDraft(
            title = clean.take(26),
            beginTimeMs = cal.timeInMillis,
            endTimeMs = cal.timeInMillis + 3_600_000L,
            timeLabel = "%d月%d日 %02d:00（请核对时间）".format(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.HOUR_OF_DAY)),
            sourceExcerpt = clean.take(160),
            dateAmbiguous = true,
        )
    }

    /** Cleans spoken filler words and wrapper instructions cleanly without fabricating artificial prefixes. */
    fun polishSpokenReply(raw: String): String {
        var s = raw.trim()
            .replace(Regex("""^(?:帮我|请)?(?:润色(?:一下)?(?:回复|这段话|这条消息)?|回复|回一下|跟他说|告诉他|整理一下|发给[^：:，,\s]{1,12})[：:，,\s]*"""), "")
            .replace(Regex("""(?:^|(?<=[，,。！？\s]))(那个|呃+|嗯+|就是说|然后呢|怎么说呢)[，,\s]*"""), "")
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
        if (s.isEmpty()) return raw.trim()
        if (s.contains("问下") || s.contains("问一下")) {
            s = s.replace("问下", "请问").replace("问一下", "请问")
        }
        val hasCjk = s.any { it.code in 0x4E00..0x9FFF }
        if (hasCjk && !s.endsWith("。") && !s.endsWith("？") && !s.endsWith("?") && !s.endsWith("！") && !s.endsWith("!") && !s.endsWith(".")) {
            s += if (Regex("""(吗|呢|还是|请问|可以吗|方便吗)$""").containsMatchIn(s)) "？" else "。"
        }
        return s
    }
}
