/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallDirection
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.personal.TwinTaskStatus
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * Proactive Messaging & System Notification Engine for Sol Next Personal Assistant (`个人助理`).
 *
 * Delivers timely, high-signal proactive assistant messages directly inside「个人助理」AND pushes
 * real high-importance Android system notifications (`sol_personal_assistant_proactive`) across:
 * 1. Urgent non-OTP captured notifications (meetings, flights, deliveries, deadlines, reminders)
 * 2. Delegated background virtual-phone task completions & failures
 * 3. Completed AI phone calls (with post-call AI summary when available)
 * 4. Low-battery unplugged care alert (`<= 20%`)
 * 5. Smart periodic time-segment check-ins & on-demand proactive pulse
 */
class SolPersonalProactiveEngine(
    private val app: SolNextApp,
    private val postMessage: (text: String, kind: String, taskId: String?) -> Unit,
) {
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val notifSeq = AtomicInteger(92_000)
    private val dedupLock = Any()
    private val emittedKeys = LinkedHashMap<String, Long>()
    @Volatile private var batteryLowNotifiedInCycle = false
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        ensureChannels()

        // 1. Watch live perception snapshots for low-battery care alerts
        app.appScope.launch(Dispatchers.Default) {
            app.personalPerception.livePerception.collect { snap ->
                handlePerceptionUpdate(snap)
            }
        }

        // 2. Smart periodic check-in loop (respects time segments & quiet hours 23:00–07:00)
        app.appScope.launch(Dispatchers.Default) {
            delay(45_000L)
            while (true) {
                runCatching { runPeriodicCheckIn() }
                delay(PERIODIC_INTERVAL_MS)
            }
        }
    }

    data class NotificationDispatchResult(
        val posted: Boolean,
        val failureReason: String? = null,
    )

    /** Sends a direct system notification from the Personal Assistant (callable by tools & proactive triggers). */
    fun pushSystemNotification(
        title: String,
        body: String,
        urgent: Boolean = false,
        openCalls: Boolean = false,
    ): Boolean = pushSystemNotificationDetailed(
        title = title,
        body = body,
        urgent = urgent,
        openCalls = openCalls,
        ignoreUserToggle = false,
    ).posted

    /**
     * Detailed system notification dispatcher returning the exact failure cause (in-app toggle OFF vs
     * missing `POST_NOTIFICATIONS` permission vs disabled OS app/channel notifications vs runtime error)
     * so callers NEVER falsely blame system notification permission.
     */
    fun pushSystemNotificationDetailed(
        title: String,
        body: String,
        urgent: Boolean = false,
        openCalls: Boolean = false,
        ignoreUserToggle: Boolean = false,
    ): NotificationDispatchResult {
        if (!ignoreUserToggle && !app.settings.personalProactiveNotifications.value) {
            return NotificationDispatchResult(false, "应用内「主动系统通知」开关未开启")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return NotificationDispatchResult(false, "未授予系统通知权限（POST_NOTIFICATIONS）")
        }
        val manager = nm ?: return NotificationDispatchResult(false, "系统通知服务不可用")
        if (!runCatching { manager.areNotificationsEnabled() }.getOrDefault(true)) {
            return NotificationDispatchResult(false, "系统设置中已关闭 Sol Next 通知总开关")
        }
        ensureChannels()
        val channelId = if (urgent) CHANNEL_URGENT else CHANNEL_PROACTIVE
        val channelImportance = runCatching { manager.getNotificationChannel(channelId)?.importance }.getOrNull()
        if (channelImportance == NotificationManager.IMPORTANCE_NONE) {
            return NotificationDispatchResult(false, "系统设置中已禁用「个人助理」通知渠道")
        }
        val notifId = notifSeq.incrementAndGet()
        val launchIntent = Intent(app, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (openCalls) {
                putExtra(SolCanvasActivity.EXTRA_OPEN_CALLS, true)
            } else {
                putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
            }
        }
        val pending = PendingIntent.getActivity(
            app,
            notifId,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title.take(60))
            .setContentText(body.take(120))
            .setStyle(Notification.BigTextStyle().bigText(body.take(400)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(if (urgent) Notification.CATEGORY_REMINDER else Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        return runCatching {
            manager.notify(notifId, notif)
            NotificationDispatchResult(true, null)
        }.getOrElse { err ->
            NotificationDispatchResult(false, "通知发送异常：${err.message ?: err.javaClass.simpleName}")
        }
    }

    /** Triggered in real time when SolNoticeListenerService captures a safe urgent notification. */
    fun onUrgentNotificationCaptured(appLabel: String, detail: String) {
        if (!app.settings.personalProactiveMessages.value && !app.settings.personalProactiveNotifications.value) return
        val key = "urgent|${appLabel.lowercase()}|${detail.take(40).lowercase()}"
        if (!claimDedup(key, COOLDOWN_URGENT_MS)) return

        app.appScope.launch(Dispatchers.IO) {
            val fallbackText = "收到来自「$appLabel」的重要提醒：$detail。我已帮你记入个人记忆，如需进一步处理直接告诉我即可。"
            val composed = composeConciseProactiveReply(
                trigger = "手机刚收到一条重要通知（$appLabel）：$detail",
                fallback = fallbackText,
                userInitiated = false,
            )
            emitProactive(
                title = "个人助理 · 重要提醒（$appLabel）",
                message = composed,
                kind = KIND_URGENT_NOTICE,
                urgent = true,
            )
        }
    }

    /** Triggered when a background virtual phone task delegated by the Personal Assistant completes or fails. */
    fun onDelegatedTaskFinished(taskId: String, title: String, status: TwinTaskStatus, summary: String) {
        if (!app.settings.personalProactiveMessages.value && !app.settings.personalProactiveNotifications.value) return
        val key = "task|$taskId|${status.name}"
        if (!claimDedup(key, COOLDOWN_TASK_MS)) return

        val ok = status == TwinTaskStatus.COMPLETED
        val cleanSummary = summary.trim().take(200).ifBlank { if (ok) "已顺利完成" else "执行遇到异常" }
        val text = if (status==TwinTaskStatus.PARTIAL) {
            "后台代办「$title」部分完成，已保留结果。$cleanSummary"
        } else if (ok) {
            "后台代办「$title」已完成：$cleanSummary"
        } else {
            "后台代办「$title」未能完成：$cleanSummary（点击可查看详情或让我重试）"
        }
        emitProactive(
            title = if(status==TwinTaskStatus.PARTIAL) "个人助理 · 部分完成" else if (ok) "个人助理 · 代办已完成" else "个人助理 · 代办需关注",
            message = text,
            kind = KIND_TASK_DONE,
            taskId = taskId,
            urgent = !ok,
        )
    }

    /** Triggered when an AI phone call finishes. */
    fun onAiCallFinished(
        number: String,
        direction: CallDirection,
        result: String,
        summary: String?,
        transcriptCount: Int,
    ) {
        if (!app.settings.personalProactiveMessages.value && !app.settings.personalProactiveNotifications.value) return
        val dirLabel = if (direction == CallDirection.INCOMING) "来电代接" else "AI 拨出"
        val body = buildString {
            append("$dirLabel（$number）已结束：$result。")
            if (!summary.isNullOrBlank()) {
                append("\n通话要点：$summary")
            } else if (transcriptCount > 0) {
                append(" 共记录 $transcriptCount 轮转写，可在 AI 电话记录中查看全文。")
            }
        }
        emitProactive(
            title = "个人助理 · $dirLabel 汇报",
            message = body,
            kind = KIND_CALL_SUMMARY,
            urgent = true,
            openCalls = true,
        )
    }

    /**
     * Manual or scheduled smart check-in: inspects real perception + memory + notifications,
     * posts a helpful proactive message in「个人助理」, AND pushes a system notification.
     */
    suspend fun triggerProactiveCheckInNow(manual: Boolean = true): String {
        val snap = withContext(Dispatchers.Default) {
            app.personalPerception.refreshLivePerception(app.personalTwin.factStrings())
        }
        val facts = app.personalTwin.factStrings().takeLast(6)
        val contextSummary = buildString {
            appendLine(snap.toPromptContext("all"))
            if (facts.isNotEmpty()) {
                appendLine("- 已记住主人偏好：${facts.joinToString("；")}")
            }
        }.trim()

        val fallback = buildString {
            val seg = snap.timeSegment.ifBlank { "当前" }
            val bat = if (snap.batteryPct in 0..100) "电量 ${snap.batteryPct}%（${if (snap.isCharging) "充电中" else "未充电"}）" else "电量正常"
            append("${seg}好！主动同步一下当前状态：$bat · 网络 ${snap.networkType} · 响铃 ${snap.ringerMode}。")
            if (snap.recentNotifications.isNotEmpty()) {
                append(" 近期捕捉到 ${snap.recentNotifications.size} 条安全通知（最新：${snap.recentNotifications.first().take(48)}）。")
            } else if (snap.todayTopApps.isNotEmpty()) {
                append(" 今日高频应用：${snap.todayTopApps.take(3).joinToString("、")}。")
            } else {
                append(" 全维感知在线守护中，有重要通知、低电量或代办结果我会第一时间主动提醒你。")
            }
        }

        val composed = composeConciseProactiveReply(
            trigger = "主动巡检当前手机状态，向主人发一条 1–2 句自然、精炼、真正有价值的主动关怀或提醒消息：\n$contextSummary",
            fallback = fallback,
            userInitiated = manual,
        )
        val (msgError, notifResult) = emitProactiveDetailed(
            title = if (manual) "个人助理 · 主动状态简报" else "个人助理 · ${snap.timeSegment.ifBlank { "定时" }}贴心提醒",
            message = composed,
            kind = KIND_CHECK_IN,
            urgent = manual,
            forceWhenManual = manual,
        )
        return when {
            msgError != null && notifResult.posted -> "已推送系统通知，但写入主动消息流失败（$msgError）"
            msgError != null -> "主动问候发送失败：$msgError" + (notifResult.failureReason?.let { "；系统通知未弹出（$it）" } ?: "")
            notifResult.posted -> "已发送主动消息并推送系统通知"
            else -> "已发送主动消息（系统通知未弹出：${notifResult.failureReason ?: "原因未知"}）"
        }
    }

    private fun handlePerceptionUpdate(snap: SolPerceptionSnapshot) {
        if (snap.batteryPct !in 1..100) return
        if (snap.isCharging || snap.batteryPct > 25) {
            batteryLowNotifiedInCycle = false
            return
        }
        if (snap.batteryPct <= 20 && !snap.isCharging && !batteryLowNotifiedInCycle) {
            batteryLowNotifiedInCycle = true
            if (!claimDedup("battery_low", COOLDOWN_BATTERY_MS)) return
            emitProactive(
                title = "个人助理 · 低电量提醒（${snap.batteryPct}%）",
                message = "当前手机电量仅剩 ${snap.batteryPct}% 且未在充电，建议尽快充电；如果需要，我可以在后台直接帮你开启省电模式。",
                kind = KIND_BATTERY,
                urgent = true,
            )
        }
    }

    private suspend fun runPeriodicCheckIn() {
        if (!app.settings.personalProactiveMessages.value) return
        val hour = java.time.LocalTime.now().hour
        if (hour !in 8..22) return // Respect quiet night hours
        val snap = app.personalPerception.refreshLivePerception(app.personalTwin.factStrings())
        val hasSignal = snap.recentNotifications.isNotEmpty() || snap.todayEventCount >= 3 || app.personalTwin.factStrings().isNotEmpty()
        if (!hasSignal) return
        val bucket = when (hour) {
            in 8..11 -> "morning"
            in 12..17 -> "afternoon"
            else -> "evening"
        }
        val key = "checkin|${LocalDate.now()}|$bucket"
        if (!claimDedup(key, COOLDOWN_CHECKIN_MS)) return
        triggerProactiveCheckInNow(manual = false)
    }

    private suspend fun composeConciseProactiveReply(
        trigger: String,
        fallback: String,
        userInitiated: Boolean = false,
    ): String {
        // Never fire background cloud LLM calls when no endpoint is configured (Public Zero-Key),
        // or silently burn user-paid BYOK tokens unless explicitly triggered by the user!
        if (!app.mesh.hasUsableChatEndpoint()) return fallback
        if (!userInitiated) {
            if (!app.settings.personalProactiveMessages.value) return fallback
            if (app.settings.customApiKey.value.isNotBlank()) return fallback
        }
        val completion = withContext(Dispatchers.IO) {
            runCatching {
                app.mesh.streamChat(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = listOf(
                        SolMeshClient.ChatMessage(
                            "system",
                            "你是用户的贴身「Sol Next 个人助理」。请基于给定的真实手机状态或通知，用 1–2 句自然、温暖、不啰嗦的中文主动发消息提醒主人（不超过 90 字，绝不编造信息，绝不输出验证码或密码）。",
                        ),
                        SolMeshClient.ChatMessage("user", trigger),
                    ),
                    taskHint = "personal_proactive",
                    reasoningEffort = "low",
                )
            }.getOrNull()
        }
        return completion?.text?.trim()?.takeIf { it.isNotBlank() }?.take(220) ?: fallback
    }

    private fun emitProactive(
        title: String,
        message: String,
        kind: String,
        taskId: String? = null,
        urgent: Boolean = false,
        openCalls: Boolean = false,
        forceWhenManual: Boolean = false,
    ): Boolean = emitProactiveDetailed(
        title = title,
        message = message,
        kind = kind,
        taskId = taskId,
        urgent = urgent,
        openCalls = openCalls,
        forceWhenManual = forceWhenManual,
    ).second.posted

    private fun emitProactiveDetailed(
        title: String,
        message: String,
        kind: String,
        taskId: String? = null,
        urgent: Boolean = false,
        openCalls: Boolean = false,
        forceWhenManual: Boolean = false,
    ): Pair<String?, NotificationDispatchResult> {
        val allowMsg = forceWhenManual || app.settings.personalProactiveMessages.value
        val allowNotif = forceWhenManual || app.settings.personalProactiveNotifications.value
        var msgError: String? = null
        if (allowMsg) {
            runCatching {
                postMessage(message, kind, taskId)
            }.onFailure { err ->
                msgError = err.message ?: err.javaClass.simpleName
            }
        }
        val notifResult = if (allowNotif) {
            pushSystemNotificationDetailed(
                title = title,
                body = message,
                urgent = urgent,
                openCalls = openCalls,
                ignoreUserToggle = forceWhenManual,
            )
        } else {
            NotificationDispatchResult(false, "应用内「主动系统通知」开关未开启")
        }
        return msgError to notifResult
    }

    private fun claimDedup(key: String, cooldownMs: Long): Boolean = synchronized(dedupLock) {
        val now = System.currentTimeMillis()
        val prev = emittedKeys[key]
        if (prev != null && now - prev in 0L until cooldownMs) return false
        emittedKeys[key] = now
        if (emittedKeys.size > 120) {
            val oldest = emittedKeys.keys.firstOrNull()
            if (oldest != null) emittedKeys.remove(oldest)
        }
        true
    }

    private fun ensureChannels() {
        val manager = nm ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROACTIVE,
                "个人助理主动消息与简报",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "个人助理根据手机状态、日程与任务主动发送的消息与贴心简报"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_URGENT,
                "个人助理重要提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "重要日程通知、低电量关怀、AI 电话与后台代办完成提醒"
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    companion object {
        const val CHANNEL_PROACTIVE = "sol_personal_assistant_proactive"
        const val CHANNEL_URGENT = "sol_personal_assistant_urgent"

        const val KIND_URGENT_NOTICE = "urgent_notice"
        const val KIND_TASK_DONE = "task_done"
        const val KIND_CALL_SUMMARY = "call_summary"
        const val KIND_BATTERY = "battery"
        const val KIND_CHECK_IN = "check_in"

        private const val PERIODIC_INTERVAL_MS = 20L * 60L * 1_000L
        private const val COOLDOWN_URGENT_MS = 10L * 60L * 1_000L
        private const val COOLDOWN_TASK_MS = 60L * 1_000L
        private const val COOLDOWN_BATTERY_MS = 45L * 60L * 1_000L
        private const val COOLDOWN_CHECKIN_MS = 3L * 60L * 60L * 1_000L
    }
}
