/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.core.graph.ExecutionPolicy
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.UUID

data class SolRoutine(
    val id: String,
    val title: String,
    val prompt: String,
    val hour: Int,
    val minute: Int,
    val repeatDaily: Boolean = true,
    val enabled: Boolean = true,
    val lastRunMs: Long = 0L,
    val lastSummary: String = "",
    /** `"schedule"` (native recurring timed automation) or `"goal"` (multi-day autonomous goal mode). */
    val mode: String = MODE_SCHEDULE,
    /** When > 0, runs periodically every N minutes (e.g. 60/120/240) instead of once daily at hour:minute. */
    val intervalMinutes: Int = 0,
    /** Multi-year goal duration (0 = continuous multi-year indefinitely, or 1..3650 days). */
    val targetDays: Int = 0,
    /** Total autonomous runs completed so far. */
    val completedRuns: Int = 0,
    val completedDays: Int = 0,
    val lastCreditDay: Long = Long.MIN_VALUE,
    /** Rolling bounded checkpoint memory (<= 480 chars — zero context bloat even after years!). */
    val checkpointMemory: String = "",
    /** Consecutive transient failures (resets to 0 on next success; never disables multi-year goals!). */
    val consecutiveFailures: Int = 0,
    /** Timestamp of last successful run for self-healing watchdog recovery. */
    val lastSuccessMs: Long = 0L,
    /** Creation epoch timestamp so brand-new routines that miss their very first run are detected by watchdog. */
    val createdAtMs: Long = 0L,
    /** Persisted next scheduled AlarmManager trigger epoch so watchdog never starves >=6h interval routines. */
    val nextTriggerAtMs: Long = 0L,
    /** Timestamp of the most recent attempt (success or transient failure) without clobbering lastRunMs. */
    val lastAttemptMs: Long = 0L,
    /** Bounded exponential retry counter for the current missed/failed run (0..3). */
    val retryCount: Int = 0,
    val accountingZoneId: String = java.time.ZoneId.systemDefault().id,
    val scheduleZoneId: String = "",
    val attemptId: String = "",
    val attemptOwner: String = "",
) {
    val isGoalMode: Boolean get() = mode == MODE_GOAL

    fun formattedTime(): String =
        if (intervalMinutes > 0) {
            if (intervalMinutes >= 60 && intervalMinutes % 60 == 0) "每 ${intervalMinutes / 60} 小时"
            else "每 $intervalMinutes 分钟"
        } else {
            String.format(Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        }

    fun badgeLabel(): String = buildString {
        append(if (isGoalMode) "长期 Goal" else "自动化")
        when {
            targetDays > 0 -> append(" · ${completedDays}/${targetDays}天")
            isGoalMode && completedRuns > 0 -> append(" · 长期不间断 · 第${completedRuns}轮")
            isGoalMode -> append(" · 长期不间断")
            completedRuns > 0 -> append(" · 已稳定运行${completedRuns}次")
        }
    }

    companion object {
        const val MODE_SCHEDULE = "schedule"
        const val MODE_GOAL = "goal"
    }
}

/**
 * Encrypted on-device store for user-defined Smart Routines (`定时/循环自动任务`).
 *
 * Persisted as hardware-backed Android KeyStore AES-256-GCM ciphertext in
 * `<filesDir>/personal/routines_v1.enc`, ships with starter templates,
 * and rejects autonomous payment/checkout/purchase/recharge/withdraw prompts at creation time.
 */
class SolRoutineStore internal constructor(
    private val file: File,
    cipherAlias: String = DEFAULT_CIPHER_ALIAS,
) {
    constructor(context: Context) : this(
        file = File(File(context.applicationContext.filesDir, "personal"), FILE_NAME),
    )

    sealed class UpsertResult {
        data class Saved(val routine: SolRoutine) : UpsertResult()
        data class Rejected(val reason: String) : UpsertResult()
    }

    data class ParsedScheduleRequest(
        val title: String,
        val prompt: String,
        val hour: Int,
        val minute: Int,
        val repeatDaily: Boolean,
    )

    private val cipher = SolLocalCipher(cipherAlias)
    private val lock = Any()

    @Volatile
    var loadFailed: Boolean = false
        private set

    private val _keyStoreLocked = MutableStateFlow(false)
    val keyStoreLocked: StateFlow<Boolean> = _keyStoreLocked.asStateFlow()

    private val _routines = MutableStateFlow<List<SolRoutine>>(loadOrSeedInternal())
    val routines: StateFlow<List<SolRoutine>> = _routines.asStateFlow()

    fun getById(id: String): SolRoutine? = _routines.value.firstOrNull { it.id == id }

    fun upsert(routine: SolRoutine): UpsertResult {
        val cleanTitle = SolPrivacyRedactor.redact(routine.title.trim()).take(48)
        val cleanPrompt = SolPrivacyRedactor.redact(routine.prompt.trim()).take(320)
        if (cleanPrompt.isEmpty()) {
            return UpsertResult.Rejected("请填写定时任务要执行的内容")
        }
        val riskReason = validateSafePrompt(cleanPrompt) ?: validateSafePrompt(cleanTitle)
        if (riskReason != null) {
            return UpsertResult.Rejected(riskReason)
        }
        if (routine.hour !in 0..23 || routine.minute !in 0..59) {
            return UpsertResult.Rejected("执行时间无效，请选择 00:00 至 23:59")
        }

        val resolvedTitle = cleanTitle.ifBlank {
            cleanPrompt.take(18)
        }
        val normalized = routine.copy(
            id = routine.id.trim().ifBlank { "rt_${UUID.randomUUID().toString().take(8)}" },
            title = resolvedTitle,
            prompt = cleanPrompt,
            accountingZoneId = validZone(routine.accountingZoneId),
            hour = routine.hour,
            minute = routine.minute,
            lastSummary = SolPrivacyRedactor.redact(routine.lastSummary.trim()).take(160),
            createdAtMs = if (routine.createdAtMs > 0L) routine.createdAtMs else System.currentTimeMillis(),
        )

        val saved = synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) {
                return UpsertResult.Rejected("定时任务加密库暂时无法解锁，已阻止覆写以保护原有任务")
            }
            val current = _routines.value
            val idx = current.indexOfFirst { it.id == normalized.id }
            val savedItem = if (idx >= 0) {
                val previous = current[idx]
                val sameGoal = previous.prompt == normalized.prompt
                normalized.copy(
                    completedRuns = previous.completedRuns,
                    completedDays = previous.completedDays,
                    lastCreditDay = previous.lastCreditDay,
                    accountingZoneId = previous.accountingZoneId,
                    lastRunMs = previous.lastRunMs, lastSuccessMs = previous.lastSuccessMs,
                    lastAttemptMs = previous.lastAttemptMs,
                    checkpointMemory = if (sameGoal) previous.checkpointMemory else "",
                    attemptId = if (sameGoal && normalized.enabled) previous.attemptId else "",
                    attemptOwner = if (sameGoal && normalized.enabled) previous.attemptOwner else "",
                )
            } else normalized
            val updated = if (idx >= 0) {
                current.toMutableList().apply { this[idx] = savedItem }
            } else {
                (listOf(normalized) + current).take(MAX_ROUTINES)
            }
            if (!persistInternal(updated)) {
                return UpsertResult.Rejected("定时任务加密写入失败，已保留原有任务")
            }
            _routines.value = updated
            savedItem
        }
        return UpsertResult.Saved(saved)
    }

    fun toggle(id: String, enabled: Boolean): SolRoutine? = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized null
        val current = _routines.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val target = current[idx]
        if (enabled && (validateSafePrompt(target.prompt) != null || validateSafePrompt(target.title) != null)) {
            return@synchronized null
        }
        val updatedItem = target.copy(enabled = enabled, attemptId = "", attemptOwner = "")
        val updated = current.toMutableList().apply { this[idx] = updatedItem }
        if (!persistInternal(updated)) return@synchronized null
        _routines.value = updated
        updatedItem
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized false
        val current = _routines.value
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return@synchronized false
        if (!persistInternal(updated)) return@synchronized false
        _routines.value = updated
        true
    }

    /** Persist ownership before any dispatch so process death cannot erase an uncertain action. */
    fun beginAttempt(id: String, owner: String, atMs: Long = System.currentTimeMillis()): SolRoutine? = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized null
        val current = _routines.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val target = current[idx]
        if (!target.enabled || owner.isBlank()) return@synchronized null
        if (target.attemptId.isNotEmpty()) {
            if (target.attemptOwner == owner) return@synchronized null
            if (ExecutionPolicy.risky(target.prompt)) {
                val paused = target.copy(enabled=false, lastSummary="上轮执行中断，需核对实际结果后重新启用")
                val updated = current.toMutableList().apply { this[idx]=paused }
                if (persistInternal(updated)) _routines.value=updated
                return@synchronized null
            }
        }
        if (target.nextTriggerAtMs > atMs + 60_000L) return@synchronized null
        val claimed=target.copy(attemptId=UUID.randomUUID().toString(), attemptOwner=owner, lastAttemptMs=atMs)
        val updated=current.toMutableList().apply { this[idx]=claimed }
        if (!persistInternal(updated)) return@synchronized null
        _routines.value=updated
        claimed
    }

    /** A timed-out or cancelled run keeps its token until explicit readback or restart recovery. */
    fun markRan(
        id: String,
        summary: String,
        ranAtMs: Long = System.currentTimeMillis(),
        disableIfOneShot: Boolean = false,
        attemptId: String? = null,
    ): SolRoutine? = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized null
        val current = _routines.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val target = current[idx]
        if (attemptId != null && target.attemptId != attemptId) return@synchronized null
        val nextRuns = (target.completedRuns.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val day = java.time.Instant.ofEpochMilli(ranAtMs).atZone(java.time.ZoneId.of(target.accountingZoneId)).toLocalDate().toEpochDay()
        val nextDays = target.completedDays + if (day > target.lastCreditDay) 1 else 0
        val reachedGoalDays = target.isGoalMode && target.targetDays > 0 && nextDays >= target.targetDays
        val nextEnabled = when {
            reachedGoalDays -> false
            disableIfOneShot && !target.repeatDaily && target.intervalMinutes <= 0 -> false
            else -> target.enabled
        }
        val cleanSum = SolPrivacyRedactor.redact(summary.trim()).take(180)
        val nextCheckpoint = if (cleanSum.isNotBlank()) {
            listOf(target.checkpointMemory.takeLast(240), "第${nextRuns}轮：$cleanSum")
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .takeLast(420)
        } else {
            target.checkpointMemory
        }
        val updatedItem = target.copy(
            enabled = nextEnabled,
            lastRunMs = ranAtMs,
            lastSuccessMs = ranAtMs,
            lastAttemptMs = ranAtMs,
            consecutiveFailures = 0,
            retryCount = 0,
            lastSummary = cleanSum,
            completedRuns = nextRuns,
            completedDays = nextDays,
            lastCreditDay = maxOf(day,target.lastCreditDay),
            checkpointMemory = nextCheckpoint,
            attemptId = "",
            attemptOwner = "",
        )
        val updated = current.toMutableList().apply { this[idx] = updatedItem }
        if (!persistInternal(updated)) return@synchronized null
        _routines.value = updated
        updatedItem
    }

    /** Persists the exact scheduled AlarmManager trigger epoch so 6h watchdog preserves >=6h interval countdowns. */
    fun updateNextTriggerAt(id: String, triggerAtMs: Long, zoneId: String = java.time.ZoneId.systemDefault().id): SolRoutine? = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized null
        val current = _routines.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val target = current[idx]
        if (target.nextTriggerAtMs == triggerAtMs && target.scheduleZoneId == zoneId) return@synchronized target
        val updatedItem = target.copy(nextTriggerAtMs = triggerAtMs.coerceAtLeast(0L), scheduleZoneId = zoneId)
        val updated = current.toMutableList().apply { this[idx] = updatedItem }
        if (!persistInternal(updated)) return@synchronized null
        _routines.value = updated
        updatedItem
    }

    /** Records a transient run error without overwriting `lastRunMs`/`lastSuccessMs` or disabling continuous goals. */
    fun recordTransientFailure(
        id: String,
        reason: String,
        atMs: Long = System.currentTimeMillis(),
        attemptId: String? = null,
        releaseAttempt: Boolean = true,
    ): SolRoutine? = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized null
        val current = _routines.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val target = current[idx]
        if (attemptId != null && target.attemptId != attemptId) return@synchronized null
        val updatedItem = target.copy(
            attemptId = if (releaseAttempt) "" else target.attemptId,
            attemptOwner = if (releaseAttempt) "" else target.attemptOwner,
            lastAttemptMs = atMs,
            lastSummary = SolPrivacyRedactor.redact(reason.trim()).take(160),
            consecutiveFailures = target.consecutiveFailures + 1,
            retryCount = (target.retryCount + 1).coerceAtMost(9),
        )
        val updated = current.toMutableList().apply { this[idx] = updatedItem }
        if (!persistInternal(updated)) return@synchronized null
        _routines.value = updated
        updatedItem
    }

    private fun tryRecoverIfLoadFailedLocked(): Boolean {
        val reloaded = loadOrSeedInternal()
        if (loadFailed) return false
        _routines.value = reloaded
        return true
    }

    private fun loadOrSeedInternal(): List<SolRoutine> = synchronized(lock) {
        if (!file.isFile) {
            loadFailed = false
            _keyStoreLocked.value = false
            val templates = defaultStarterTemplates()
            persistInternal(templates)
            return@synchronized templates
        }
        val rawBytes = try {
            file.readBytes()
        } catch (_: Throwable) {
            loadFailed = true
            _keyStoreLocked.value = true
            return@synchronized emptyList()
        }
        if (rawBytes.isEmpty()) {
            loadFailed = false
            _keyStoreLocked.value = false
            val templates = defaultStarterTemplates()
            persistInternal(templates)
            return@synchronized templates
        }
        runCatching {
            val plain = cipher.decrypt(rawBytes).toString(Charsets.UTF_8)
            val arr: JsonArray = routineJson.parseToJsonElement(plain).jsonArray
            val parsed = buildList(arr.size) {
                for (i in arr.indices) {
                    val obj: JsonObject = runCatching { arr[i].jsonObject }.getOrNull() ?: continue
                    val prompt = (obj["prompt"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (prompt.isEmpty()) continue
                    add(
                        SolRoutine(
                            id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: "rt_$i",
                            title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: prompt.take(18),
                            prompt = prompt,
                            hour = ((obj["hour"] as? JsonPrimitive)?.intOrNull ?: 8).coerceIn(0, 23),
                            minute = ((obj["minute"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, 59),
                            repeatDaily = (obj["repeatDaily"] as? JsonPrimitive)?.booleanOrNull ?: true,
                            enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
                            lastRunMs = (obj["lastRunMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            lastSummary = (obj["lastSummary"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull?.ifBlank { SolRoutine.MODE_SCHEDULE } ?: SolRoutine.MODE_SCHEDULE,
                            intervalMinutes = ((obj["intervalMinutes"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, 1440),
                            targetDays = ((obj["targetDays"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, 3650),
                            completedDays = ((obj["completedDays"] as? JsonPrimitive)?.intOrNull
                                ?: if (((obj["lastSuccessMs"] ?: obj["lastRunMs"]) as? JsonPrimitive)?.longOrNull?.let { it > 0L } == true) 1 else 0).coerceAtLeast(0),
                            lastCreditDay = (obj["lastCreditDay"] as? JsonPrimitive)?.longOrNull
                                ?: (obj["lastRunMs"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let {
                                    java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()
                                } ?: Long.MIN_VALUE,
                            completedRuns = ((obj["completedRuns"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                            checkpointMemory = (obj["checkpointMemory"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            consecutiveFailures = ((obj["consecutiveFailures"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                            lastSuccessMs = (obj["lastSuccessMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            createdAtMs = (obj["createdAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            nextTriggerAtMs = (obj["nextTriggerAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            lastAttemptMs = (obj["lastAttemptMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            retryCount = ((obj["retryCount"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                            accountingZoneId = validZone((obj["accountingZoneId"] as? JsonPrimitive)?.contentOrNull),
                            scheduleZoneId = (obj["scheduleZoneId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            attemptId = (obj["attemptId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            attemptOwner = (obj["attemptOwner"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        ),
                    )
                }
            }
            loadFailed = false
            _keyStoreLocked.value = false
            parsed
        }.getOrElse {
            // Existing non-empty encrypted routines file failed to decrypt/parse — fail CLOSED and block overwrites!
            loadFailed = true
            _keyStoreLocked.value = true
            emptyList()
        }
    }

    private fun persistInternal(items: List<SolRoutine>): Boolean {
        if (loadFailed) return false
        return runCatching {
            val arr = buildJsonArray {
                for (item in items) {
                    add(
                        buildJsonObject {
                            put("id", item.id)
                            put("title", item.title)
                            put("prompt", item.prompt)
                            put("hour", item.hour)
                            put("minute", item.minute)
                            put("repeatDaily", item.repeatDaily)
                            put("enabled", item.enabled)
                            put("lastRunMs", item.lastRunMs)
                            put("lastSummary", item.lastSummary)
                            put("mode", item.mode)
                            put("intervalMinutes", item.intervalMinutes)
                            put("targetDays", item.targetDays)
                            put("completedRuns", item.completedRuns)
                            put("completedDays",item.completedDays)
                            put("lastCreditDay",item.lastCreditDay)
                            put("checkpointMemory", item.checkpointMemory)
                            put("consecutiveFailures", item.consecutiveFailures)
                            put("lastSuccessMs", item.lastSuccessMs)
                            put("createdAtMs", item.createdAtMs)
                            put("nextTriggerAtMs", item.nextTriggerAtMs)
                            put("lastAttemptMs", item.lastAttemptMs)
                            put("retryCount", item.retryCount)
                            put("accountingZoneId", item.accountingZoneId)
                            put("scheduleZoneId", item.scheduleZoneId)
                            put("attemptId", item.attemptId)
                            put("attemptOwner", item.attemptOwner)
                        },
                    )
                }
            }
            val enc = cipher.encrypt(arr.toString().toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(file, enc)
            true
        }.getOrDefault(false)
    }

    companion object {
        private fun validZone(zone: String?): String =
            runCatching { java.time.ZoneId.of(zone).id }.getOrDefault(java.time.ZoneId.systemDefault().id)

        private val routineJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val FILE_NAME = "routines_v1.enc"
        private const val DEFAULT_CIPHER_ALIAS = "sol-next-routines-aes"
        private const val MAX_ROUTINES = 120

        // Payment-only confirmation policy: allow non-payment delete/clear/cleanup routines while
        // strictly blocking unattended autonomous payment, checkout, purchase, recharge, and withdrawal routines.
        private val PAYMENT_KEYWORD_REGEX = Regex(
            """(支付(?!宝)|付款|转账|汇款|打款|发红包|扣款|结账|结算|买单|下单|立即购买|确认购买|购买|抢购|充值|提现|缴费|续费|代付|还款|\b(?:pay|payment|transfer|checkout|purchase|buy|recharge|top[- ]?up|withdraw|withdrawal|wire\s+money|send\s+money)\b)""",
            RegexOption.IGNORE_CASE,
        )

        private val READ_ONLY_QUERY_REGEX = Regex(
            """(查看|查询|统计|汇总|总结|对比|查一下|账单明细|账单|明细|流水|余额|价格|比价|行情|进度|状态|\b(?:summarize|check|view|report|review|list|show|track|status|balance)\b)""",
            RegexOption.IGNORE_CASE,
        )

        private val EXPLICIT_PAYMENT_EXECUTION_REGEX = Regex(
            """((?:立即|自动|帮我|给我|替我|去|直接|完成|确认|发起|执行|进行|定时|每天|每日)\s*(?:支付(?!宝)|付款|转账|汇款|打款|发红包|扣款|结账|结算|买单|下单|购买|抢购|充值|提现|缴费|续费|代付|还款)|(?:给|向)[^，。,\s的]{1,12}(?:转账|汇款|打款|付款|发红包|充值)|(?:支付(?!宝)|付款|转账|汇款|打款|发红包|扣款|结账|结算|买单|下单|购买|充值|提现|缴费|还款)\s*\d|\b(?:pay\s+(?:for|now|bill|invoice|\$?\d)|transfer\s+(?:money|funds|\$?\d|to\b)|send\s+money|wire\s+money|auto[- ]?(?:pay|checkout|purchase|buy|recharge|withdraw)|checkout\s+(?:now|cart|order)|purchase\s+\w+|buy\s+\w+|recharge\s+\w+|top[- ]?up\s+\w+|withdraw\s+(?:money|funds|cash|\$?\d))\b)""",
            RegexOption.IGNORE_CASE,
        )

        private fun findHighRiskTrigger(text: String): String? {
            if (text.isBlank()) return null
            // Follow payment-only policy: only block autonomous payment/checkout/purchase/recharge/withdraw routines.
            val payHit = PAYMENT_KEYWORD_REGEX.find(text) ?: return null
            // Block whenever an actual payment/checkout/purchase/recharge/withdraw execution is requested
            // (even alongside read-only verbs).
            if (EXPLICIT_PAYMENT_EXECUTION_REGEX.containsMatchIn(text)) {
                return payHit.value
            }
            // Exclude read-only query/report prompts (e.g. "查看微信支付账单", "check pay report").
            if (READ_ONLY_QUERY_REGEX.containsMatchIn(text)) {
                return null
            }
            // Bare payment/checkout/purchase/recharge/withdraw command without read-only query intent.
            return payHit.value
        }

        /** Rejects autonomous payment/checkout/purchase/recharge/withdraw prompts so unattended routines stay payment-safe. */
        fun isHighRiskPrompt(text: String): Boolean = findHighRiskTrigger(text) != null

        fun validateSafePrompt(text: String): String? {
            if (text.isBlank()) return null
            val hit = findHighRiskTrigger(text) ?: return null
            return "出于支付安全保护，定时自动任务不支持包含「$hit」的自主付款、下单、购买、充值或提现操作"
        }

        fun defaultStarterTemplates(): List<SolRoutine> = listOf(
            SolRoutine(
                id = "tpl_xhs_creator_goal",
                title = "小红书垂直赛道 14 天养号与选题",
                prompt = "打开小红书浏览我关注的科技与效率垂直领域内容，自然阅读高赞优质笔记并学习爆款标题结构与评论痛点，提炼今日 3 条原创选题与封面文案存入我的闪念盒（遵守平台健康互动规范，不做异常刷量）",
                hour = 10,
                minute = 0,
                repeatDaily = true,
                enabled = false,
                mode = SolRoutine.MODE_GOAL,
                targetDays = 14,
            ),
            SolRoutine(
                id = "tpl_douyin_creator_goal",
                title = "抖音/B站创作者每日热点与脚本",
                prompt = "巡检抖音和B站同赛道最新热门榜单，分析高完播视频前 3 秒开场钩子与评论区高频需求，结合昨日进度生成 1 份今日原创短视频口播脚本并沉淀到长期目标",
                hour = 19,
                minute = 30,
                repeatDaily = true,
                enabled = false,
                mode = SolRoutine.MODE_GOAL,
                targetDays = 30,
            ),
            SolRoutine(
                id = "tpl_morning_brief",
                title = "早安播报 · 电量日程与行业快讯",
                prompt = "帮我查一下当前电量、今日长期目标进度与最新科技行业重点动态，生成 30 秒简洁早安简报",
                hour = 8,
                minute = 30,
                repeatDaily = true,
                enabled = false,
                mode = SolRoutine.MODE_SCHEDULE,
            ),
            SolRoutine(
                id = "tpl_evening_review",
                title = "晚间自媒体复盘与明日内容计划",
                prompt = "回顾今天已记录的闪念灵感、自媒体草稿与长期目标推进情况，汇总今日复盘结论并排出明天 3 件最值得先做的运营行动项",
                hour = 21,
                minute = 30,
                repeatDaily = true,
                enabled = false,
                mode = SolRoutine.MODE_GOAL,
                targetDays = 30,
            ),
            SolRoutine(
                id = "tpl_jcc_daily",
                title = "金铲铲每日自动领取",
                prompt = "帮我打开金铲铲之战并领取每日登录与活动奖励",
                hour = 12,
                minute = 30,
                repeatDaily = true,
                enabled = false,
                mode = SolRoutine.MODE_SCHEDULE,
            ),
        )

        private val PLAIN_ALARM_REGEX = Regex("""^(?:帮我|给我|请)?(?:设|定|新建|创建|添加)?(?:一个)?.*闹钟[。！!]?$""")

        private val SCHEDULE_TRIGGER_REGEX = Regex(
            """(?<freq>每天|每日|定时|明天|今晚|今天)?\s*(?<period>凌晨|清晨|早上|早晨|上午|中午|下午|傍晚|晚上|晚间|夜里)?\s*(?<hour>\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*(?:(?::|：)\s*(?<colonMin>\d{1,2})|(?:点|时)(?:\s*(?<half>半)|(?:\s*(?<zhMin>\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*分?))?)\s*(?<verb>帮我|给我|替我|请帮我|提醒我|自动帮我|自动|准时|定时)(?<task>.+)""",
        )

        /**
         * Parses natural Chinese scheduled-routine voice requests such as:
         * - `"每天早上8点帮我查电量"`
         * - `"每天21点30分提醒我打开金铲铲"`
         * - `"每天晚上九点半自动检查电量"`
         *
         * Returns `null` for plain clock alarms or non-scheduled requests.
         */
        fun parseNaturalScheduleRequest(utterance: String): ParsedScheduleRequest? {
            val clean = utterance.trim().trimEnd('。', '！', '!', '.', '？', '?')
            if (clean.length < 6) return null
            if (PLAIN_ALARM_REGEX.matches(clean)) return null
            val hasScheduleCue = clean.contains("每天") ||
                clean.contains("每日") ||
                clean.contains("定时") ||
                (clean.contains("提醒我") && (clean.contains("点") || clean.contains(":") || clean.contains("：")))
            if (!hasScheduleCue) return null

            val m = SCHEDULE_TRIGGER_REGEX.find(clean) ?: return null
            val freq = m.groups["freq"]?.value.orEmpty()
            val period = m.groups["period"]?.value.orEmpty()
            val rawHour = parseCnOrArabicInt(m.groups["hour"]?.value.orEmpty()) ?: return null
            val rawMin = when {
                !m.groups["colonMin"]?.value.isNullOrBlank() -> m.groups["colonMin"]!!.value.toIntOrNull()
                !m.groups["half"]?.value.isNullOrBlank() -> 30
                !m.groups["zhMin"]?.value.isNullOrBlank() -> parseCnOrArabicInt(m.groups["zhMin"]!!.value)
                else -> 0
            } ?: return null
            if (rawMin !in 0..59) return null

            val hour = adjustHourForPeriod(rawHour, period) ?: return null
            val verb = m.groups["verb"]?.value.orEmpty()
            val rawTask = m.groups["task"]?.value.orEmpty().trim()
            if (rawTask.length < 2) return null

            val prompt = when {
                verb.startsWith("提醒") -> "帮我$rawTask"
                verb.startsWith("帮") || verb.startsWith("给") || verb.startsWith("替") || verb.startsWith("请") -> "帮我$rawTask"
                else -> rawTask
            }.trim()
            val repeatDaily = freq == "每天" || freq == "每日" || (freq.isEmpty() && clean.contains("每天"))
            val prefix = if (repeatDaily) "每日" else "定时"
            val timeStr = String.format(Locale.US, "%02d:%02d", hour, rawMin)
            val title = "$prefix $timeStr · ${rawTask.take(14)}"
            return ParsedScheduleRequest(
                title = title,
                prompt = prompt,
                hour = hour,
                minute = rawMin,
                repeatDaily = repeatDaily,
            )
        }

        private fun adjustHourForPeriod(rawHour: Int, period: String): Int? {
            if (rawHour !in 0..23) return null
            return when (period) {
                "下午", "傍晚", "晚上", "晚间", "夜里" -> if (rawHour in 1..11) rawHour + 12 else rawHour
                "中午" -> if (rawHour in 1..4) rawHour + 12 else rawHour
                "凌晨" -> if (rawHour == 12) 0 else rawHour
                else -> rawHour
            }
        }

        internal fun parseCnOrArabicInt(token: String): Int? {
            val t = token.trim()
            if (t.isEmpty()) return null
            t.toIntOrNull()?.let { return it }
            val digits = mapOf(
                '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
                '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
            )
            if (t == "十") return 10
            val tenIdx = t.indexOf('十')
            if (tenIdx >= 0) {
                val tens = if (tenIdx == 0) 1 else (digits[t[0]] ?: return null)
                val ones = if (tenIdx == t.lastIndex) 0 else (digits[t[tenIdx + 1]] ?: return null)
                return tens * 10 + ones
            }
            if (t.length == 1) return digits[t[0]]
            return null
        }
    }
}
