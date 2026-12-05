/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.interaction

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Structured live execution phase & milestone progress model — surfaces truthful real-time
 * execution progress across Main Task UI, Floating Capsule, and Foreground Notification.
 */
enum class TaskPhase(val labelZh: String) {
    UNDERSTANDING("理解目标"),
    PLANNING("规划路径"),
    NAVIGATING("进入页面"),
    OPERATING("精准操控"),
    VERIFYING("核验结果"),
    WAITING_USER("等待你的回复"),
    SUMMARIZING("汇总汇报"),
    DONE("已完成"),
    FAILED("已中断"),
}

data class TaskMilestoneProgress(
    val index: Int,
    val title: String,
    val status: String, // pending | active | done | blocked
)

data class TaskProgressSnapshot(
    val phase: TaskPhase = TaskPhase.UNDERSTANDING,
    val phaseLabel: String = phase.labelZh,
    val currentStepIndex: Int = 0,
    val totalStepsEstimate: Int = 1,
    val currentActionSummary: String = "",
    val milestones: List<TaskMilestoneProgress> = emptyList(),
    val activeModelName: String = "",
    val lastActionLatencyMs: Long = 0L,
    val startedAtMs: Long = SystemClock.elapsedRealtime(),
    val waitingForUser: Boolean = false,
)

enum class TaskInteractionOptionKind {
    REPLY,
    STOP_TASK,
}

data class TaskInteractionOption(
    val label: String,
    val kind: TaskInteractionOptionKind = TaskInteractionOptionKind.REPLY,
)

/**
 * Rich mid-task interactive prompt (`ask_user` / manual takeover / choice / long-running interaction).
 */
data class TaskInteractionPrompt(
    val id: String = "ask_${UUID.randomUUID().toString().take(8)}",
    val turnId: String = "",
    val taskTitle: String = "Sol 任务进行中",
    val question: String,
    val options: List<String> = emptyList(),
    val allowFreeText: Boolean = true,
    val needManualAction: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val remindedCount: Int = 0,
    val typedOptions: List<TaskInteractionOption> = options.map { label ->
        TaskInteractionOption(
            label = label,
            kind = if (SolTaskInteractionHub.isStopOption(label)) {
                TaskInteractionOptionKind.STOP_TASK
            } else {
                TaskInteractionOptionKind.REPLY
            },
        )
    },
)

data class TaskInteractionReply(
    val promptId: String,
    val text: String,
    val cancelled: Boolean = false,
    val source: String = "app", // app | capsule | notification_reply | notification_action | voice
)

/**
 * **Sol Long-Running Continuous Task Interaction Hub & Unanswered Notification Escalator**
 *
 * Enables multi-minute / multi-turn human-in-the-loop interaction WITHOUT terminating the task:
 *  1. Suspends the running agent cleanly on a zero-CPU `CompletableDeferred` (up to 30 min default).
 *  2. Publishes [activePrompt] to BOTH the in-app Task UI and the cross-app Floating Capsule
 *     (and automatically lets [SolTouchGuardOverlay] yield touch control when waiting for user!).
 *  3. If the user does not reply within **15s (backgrounded)** or **45s (foreground idle)**,
 *     automatically posts a high-priority Android system notification with:
 *       - Direct `RemoteInput` inline reply right from the notification shade / lockscreen,
 *       - Up to 2 clickable quick-option action buttons + a "停止任务" button,
 *       - Gentle second follow-up reminder at 5 minutes (then stays quietly without spamming).
 *  4. Cancels the notification immediately the instant the user replies from ANY surface!
 */
object SolTaskInteractionHub {

    const val CHANNEL_ID = "sol_task_interaction_v1"
    const val NOTIFICATION_ID = 49_551
    const val KEY_REMOTE_REPLY = "sol_key_task_interaction_reply"
    const val ACTION_REPLY = "ai.sol.next.action.TASK_INTERACTION_REPLY"
    const val ACTION_OPTION = "ai.sol.next.action.TASK_INTERACTION_OPTION"
    const val ACTION_STOP = "ai.sol.next.action.TASK_INTERACTION_STOP"
    const val EXTRA_PROMPT_ID = "extra_prompt_id"
    const val EXTRA_OPTION_TEXT = "extra_option_text"

    private const val BG_REMINDER_DELAY_MS = 15_000L
    private const val FG_REMINDER_DELAY_MS = 45_000L
    private const val FOLLOWUP_REMINDER_DELAY_MS = 5 * 60_000L
    const val DEFAULT_LONG_WAIT_TIMEOUT_MS = 30 * 60_000L

    private val scopeExceptionHandler = CoroutineExceptionHandler { _, t ->
        android.util.Log.e("SolTaskInteraction", "Uncaught interaction hub coroutine failure", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + scopeExceptionHandler)
    private val lock = Any()
    private var activeDeferred: CompletableDeferred<TaskInteractionReply>? = null
    private var reminderJob: Job? = null
    @Volatile private var appContext: Context? = null
    @Volatile var onStopTaskRequested: ((turnId: String) -> Unit)? = null

    private val _activePrompt = MutableStateFlow<TaskInteractionPrompt?>(null)
    val activePrompt: StateFlow<TaskInteractionPrompt?> = _activePrompt.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureNotificationChannel(context.applicationContext)
    }

    /**
     * Suspends the calling task until the user responds via App UI, Floating Capsule, Voice,
     * or Notification Shade (`RemoteInput` / Quick Action), supporting long-running continuous
     * interaction with automatic unanswered notification escalation.
     */
    suspend fun awaitUserReply(
        context: Context,
        turnId: String,
        taskTitle: String,
        question: String,
        options: List<String> = emptyList(),
        allowFreeText: Boolean = true,
        needManualAction: Boolean = false,
        isAppInForeground: () -> Boolean = { false },
        timeoutMs: Long = DEFAULT_LONG_WAIT_TIMEOUT_MS,
    ): TaskInteractionReply {
        val ctx = context.applicationContext
        appContext = ctx
        ensureNotificationChannel(ctx)

        val cleanOptions = options
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty {
                if (needManualAction) listOf("我已处理，继续", "跳过此步")
                else listOf("继续执行", "停止任务")
            }
            .take(4)

        val prompt = TaskInteractionPrompt(
            turnId = turnId,
            taskTitle = taskTitle.trim().ifBlank { "Sol 任务等待回复" }.take(48),
            question = question.trim().ifBlank { "请确认下一步操作" }.take(360),
            options = cleanOptions,
            allowFreeText = allowFreeText,
            needManualAction = needManualAction,
        )
        val deferred = CompletableDeferred<TaskInteractionReply>()

        synchronized(lock) {
            activeDeferred?.complete(
                TaskInteractionReply(
                    promptId = _activePrompt.value?.id.orEmpty(),
                    text = "",
                    cancelled = true,
                    source = "superseded",
                ),
            )
            reminderJob?.cancel()
            activeDeferred = deferred
            _activePrompt.value = prompt
            reminderJob = scope.launch {
                val initialDelay = if (isAppInForeground()) FG_REMINDER_DELAY_MS else BG_REMINDER_DELAY_MS
                delay(initialDelay)
                if (!deferred.isCompleted && _activePrompt.value?.id == prompt.id) {
                    val updated1 = prompt.copy(remindedCount = 1)
                    _activePrompt.value = updated1
                    postEscalationNotification(ctx, updated1, isFollowup = false)
                }
                delay(FOLLOWUP_REMINDER_DELAY_MS)
                if (!deferred.isCompleted && _activePrompt.value?.id == prompt.id) {
                    val updated2 = prompt.copy(remindedCount = 2)
                    _activePrompt.value = updated2
                    postEscalationNotification(ctx, updated2, isFollowup = true)
                }
            }
        }

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: TaskInteractionReply(
                    promptId = prompt.id,
                    text = "",
                    cancelled = true,
                    source = "timeout",
                )
        } finally {
            val owned = synchronized(lock) {
                if (_activePrompt.value?.id == prompt.id) {
                    _activePrompt.value = null
                    activeDeferred = null
                    reminderJob?.cancel()
                    reminderJob = null
                    true
                } else {
                    false
                }
            }
            if (owned) {
                cancelNotification(ctx)
            }
        }
    }

    private val STOP_OPTION_REGEX = Regex(
        """^(?:停止任务|终止任务|取消任务|结束任务|停止执行|停止|stop\s+task|cancel\s+task|stop)$""",
        RegexOption.IGNORE_CASE,
    )

    /** Returns true when [text] represents a typed task-stop/cancel option rather than a continuation reply. */
    fun isStopOption(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return STOP_OPTION_REGEX.matches(clean)
    }

    /**
     * Delivers a user reply from ANY surface (App UI, Floating Capsule, Notification Shade, Voice).
     * Automatically routes typed stop/cancel options (e.g. `"停止任务"`) to [cancelPrompt] so selecting
     * Stop ALWAYS cancels with `cancelled = true` instead of resuming execution!
     */
    fun deliverReply(
        text: String,
        promptId: String? = null,
        cancelled: Boolean = false,
        source: String = "app",
    ): Boolean {
        val clean = text.trim()
        if (!cancelled) {
            val active = _activePrompt.value
            val matchesTypedStop = active != null &&
                (promptId.isNullOrBlank() || active.id == promptId) &&
                active.typedOptions.any {
                    it.kind == TaskInteractionOptionKind.STOP_TASK && it.label.equals(clean, ignoreCase = true)
                }
            if (isStopOption(clean) || matchesTypedStop) {
                return cancelPrompt(promptId = promptId, reason = source, text = clean)
            }
        }
        val reply: TaskInteractionReply
        val target: CompletableDeferred<TaskInteractionReply>?
        synchronized(lock) {
            val cur = _activePrompt.value ?: return false
            if (!promptId.isNullOrBlank() && cur.id != promptId) return false
            reply = TaskInteractionReply(
                promptId = cur.id,
                text = clean,
                cancelled = cancelled,
                source = source,
            )
            target = activeDeferred
            _activePrompt.value = null
            activeDeferred = null
            reminderJob?.cancel()
            reminderJob = null
        }
        appContext?.let { cancelNotification(it) }
        return target?.complete(reply) == true
    }

    /**
     * Cancels the matching active prompt with `cancelled = true` and stops the owning task directly
     * when applicable (preventing `"停止任务"` from ever being delivered as a continuation reply).
     */
    fun cancelPrompt(
        promptId: String? = null,
        reason: String = "stop_option",
        text: String = "",
    ): Boolean {
        val target: CompletableDeferred<TaskInteractionReply>?
        val reply: TaskInteractionReply
        val turnId: String
        synchronized(lock) {
            val cur = _activePrompt.value ?: return false
            if (!promptId.isNullOrBlank() && cur.id != promptId) return false
            turnId = cur.turnId
            reply = TaskInteractionReply(
                promptId = cur.id,
                text = text.trim(),
                cancelled = true,
                source = reason,
            )
            target = activeDeferred
            _activePrompt.value = null
            activeDeferred = null
            reminderJob?.cancel()
            reminderJob = null
        }
        appContext?.let { cancelNotification(it) }
        val completed = target?.complete(reply) == true
        if (completed && !turnId.startsWith("takeover_") && !turnId.startsWith("wb_")) {
            runCatching { onStopTaskRequested?.invoke(turnId) }
        }
        return completed
    }

    /** Cancels any active waiting prompt (e.g. when the user stops the task). */
    fun cancelActive(reason: String = "stopped") {
        val target: CompletableDeferred<TaskInteractionReply>?
        val pid: String
        synchronized(lock) {
            val cur = _activePrompt.value
            pid = cur?.id.orEmpty()
            target = activeDeferred
            _activePrompt.value = null
            activeDeferred = null
            reminderJob?.cancel()
            reminderJob = null
        }
        appContext?.let { cancelNotification(it) }
        if (target != null && !target.isCompleted) {
            target.complete(TaskInteractionReply(promptId = pid, text = "", cancelled = true, source = reason))
        }
    }

    /** Immediately posts the escalation notification (useful for urgent manual actions like login/captcha). */
    fun notifyImmediatelyIfPending(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        val cur = _activePrompt.value ?: return
        ensureNotificationChannel(ctx)
        postEscalationNotification(ctx, cur, isFollowup = false)
    }

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "任务交互与等待回复提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "当长任务执行中途需要你确认、选择或人工接手，且长时间未回复时及时在通知栏提醒并支持直接回复"
            enableVibration(true)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        runCatching { nm.createNotificationChannel(ch) }
    }

    private fun postEscalationNotification(
        context: Context,
        prompt: TaskInteractionPrompt,
        isFollowup: Boolean,
    ) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_PROMPT_ID, prompt.id)
        }
        val contentPi = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                49550,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val title = if (isFollowup) {
            "⏰ 任务仍在等待回复 · ${prompt.taskTitle.take(24)}"
        } else {
            "💬 Sol 需要你的回复 · ${prompt.taskTitle.take(24)}"
        }

        val publicNotification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Sol Next")
            .setContentText("Sol Next 需要你的确认")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .apply {
                if (contentPi != null) setContentIntent(contentPi)
            }
            .build()

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(prompt.question)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("${prompt.question}\n\n可直接在通知栏回复或点击快捷按钮，任务将原地继续执行。"),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .apply {
                if (contentPi != null) setContentIntent(contentPi)
            }

        // 1. Direct inline RemoteInput reply right from notification shade / smartwatch!
        if (prompt.allowFreeText) {
            val remoteInput = RemoteInput.Builder(KEY_REMOTE_REPLY)
                .setLabel("输入回复让任务继续…")
                .build()
            val replyIntent = Intent(context, SolTaskInteractionReceiver::class.java).apply {
                action = ACTION_REPLY
                putExtra(EXTRA_PROMPT_ID, prompt.id)
            }
            val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val replyPi = PendingIntent.getBroadcast(context, 49551, replyIntent, replyFlags)
            builder.addAction(
                NotificationCompat.Action.Builder(
                    android.R.drawable.ic_menu_send,
                    "直接回复",
                    replyPi,
                ).addRemoteInput(remoteInput).setAllowGeneratedReplies(true).build(),
            )
        }

        // 2. Primary clickable non-stop option button (e.g. "我已处理，继续" / option 1)
        prompt.typedOptions.firstOrNull { it.kind != TaskInteractionOptionKind.STOP_TASK }?.label?.let { firstOpt ->
            val optIntent = Intent(context, SolTaskInteractionReceiver::class.java).apply {
                action = ACTION_OPTION
                putExtra(EXTRA_PROMPT_ID, prompt.id)
                putExtra(EXTRA_OPTION_TEXT, firstOpt)
            }
            val optPi = PendingIntent.getBroadcast(
                context,
                49552,
                optIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, firstOpt.take(14), optPi)
        }

        // 3. Stop-task safety button (or second option if non-stop)
        val stopIntent = Intent(context, SolTaskInteractionReceiver::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_PROMPT_ID, prompt.id)
        }
        val stopPi = PendingIntent.getBroadcast(
            context,
            49553,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(0, "停止任务", stopPi)

        runCatching { nm.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun cancelNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }
}
