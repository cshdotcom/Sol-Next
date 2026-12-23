/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.interaction

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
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
    val immediateChoice: Boolean = false,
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
    private data class Pending(val prompt:TaskInteractionPrompt, val context:Context, val foreground:()->Boolean)
    private val requests = InteractionReplyQueue<Pending, TaskInteractionReply>()
    private val _pendingPrompts = MutableStateFlow<List<TaskInteractionPrompt>>(emptyList())
    val pendingPrompts: StateFlow<List<TaskInteractionPrompt>> = _pendingPrompts.asStateFlow()
    private var reminderJob: Job? = null
    @Volatile private var appContext: Context? = null
    @Volatile var onStopTaskRequested: ((turnId: String) -> Unit)? = null

    private val _activePrompt = MutableStateFlow<TaskInteractionPrompt?>(null)
    val activePrompt: StateFlow<TaskInteractionPrompt?> = _activePrompt.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        // Keep the context available synchronously. awaitUserReply also ensures
        // the channel before publishing, even if a task starts before this job.
        scope.launch(Dispatchers.IO) { ensureNotificationChannel(ctx) }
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
        immediateChoice: Boolean = false,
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
            immediateChoice = immediateChoice,
        )
        val entry = synchronized(lock) {
            requests.enqueue(prompt.id, turnId, Pending(prompt,ctx,isAppInForeground)).also {
                publishHeadLocked()
            }
        }
        return try {
            // A queued question gets its full response interval once it is displayed.
            entry.visible.await()
            withTimeoutOrNull(timeoutMs) { entry.reply.await() }
                ?: TaskInteractionReply(prompt.id, "", cancelled=true, source="timeout")
        } finally {
            synchronized(lock) {
                requests.remove(prompt.id)
                if (!entry.reply.isCompleted) entry.reply.cancel()
                publishHeadLocked()
            }
        }
    }

    /** Must run under lock so an old reminder cannot replace or cancel a newer question's notice. */
    private fun publishHeadLocked() {
        val next = requests.head()
        _pendingPrompts.value = requests.entries().map { it.prompt.prompt }
        if (_activePrompt.value?.id == next?.id) return
        reminderJob?.cancel()
        reminderJob = null
        appContext?.let(::cancelNotification)
        _activePrompt.value = next?.prompt?.prompt
        if (next == null) return
        if (next.prompt.prompt.immediateChoice) {
            // Short decisions must be reachable before their timeout, including over another dialog.
            postEscalationNotification(next.prompt.context,next.prompt.prompt,isFollowup=false)
            return
        }
        reminderJob = scope.launch {
            val initialDelay = if(next.prompt.foreground()) FG_REMINDER_DELAY_MS else BG_REMINDER_DELAY_MS
            delay(initialDelay)
            remindIfCurrent(next.id, 1)
            delay(FOLLOWUP_REMINDER_DELAY_MS)
            remindIfCurrent(next.id, 2)
        }
    }

    private fun remindIfCurrent(id:String, count:Int) = synchronized(lock) {
        val entry=requests.head()?.takeIf { it.id==id && !it.reply.isCompleted } ?: return@synchronized
        val prompt=entry.prompt.prompt.copy(remindedCount=count)
        _activePrompt.value=prompt
        postEscalationNotification(entry.prompt.context,prompt,isFollowup=count>1)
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
     * Typed stop options complete the matching question as cancelled and notify its owning task.
     */
    fun deliverReply(
        text: String,
        promptId: String? = null,
        cancelled: Boolean = false,
        source: String = "app",
    ): Boolean {
        val clean = text.trim()
        var stoppedTurn:String?=null
        val completed=synchronized(lock) {
            val entry=requests.find(promptId) ?: return false
            val prompt=entry.prompt.prompt
            val stop = !cancelled && (isStopOption(clean) || prompt.typedOptions.any {
                it.kind==TaskInteractionOptionKind.STOP_TASK && it.label.equals(clean,true)
            })
            if (!cancelled && !stop && clean.isEmpty()) return false
            if (!cancelled && !stop && !prompt.allowFreeText && clean !in prompt.options) return false
            if(stop && !prompt.immediateChoice) stoppedTurn=entry.owner
            val completed=requests.complete(entry.id,TaskInteractionReply(entry.id,clean,cancelled || stop,source))
            publishHeadLocked()
            completed
        }
        stoppedTurn?.takeIf { !it.startsWith("takeover_") && !it.startsWith("wb_") }?.let {
            runCatching { onStopTaskRequested?.invoke(it) }
        }
        return completed
    }

    /** Stop applies to this question's owning task. Other owners retain their own waits. */
    fun cancelPrompt(promptId:String?=null, reason:String="stop_option", text:String=""):Boolean {
        val owner:String
        val stopOwner:Boolean
        val completed=synchronized(lock) {
            val entry=requests.find(promptId) ?: return false
            owner=entry.owner
            stopOwner=!entry.prompt.prompt.immediateChoice
            val result=requests.complete(entry.id,TaskInteractionReply(entry.id,text.trim(),true,reason))
            publishHeadLocked()
            result
        }
        if(completed && stopOwner && !owner.startsWith("takeover_") && !owner.startsWith("wb_")) {
            runCatching { onStopTaskRequested?.invoke(owner) }
        }
        return completed
    }

    /** Clear only the visible question for callers without task ownership information. */
    fun cancelActive(reason:String="stopped") = synchronized(lock) {
        requests.head()?.let { requests.complete(it.id,TaskInteractionReply(it.id,"",true,reason)) }
        publishHeadLocked()
    }

    fun cancelTurn(turnId:String, reason:String="stopped") = synchronized(lock) {
        requests.entries().filter { it.owner==turnId }.forEach {
            requests.complete(it.id,TaskInteractionReply(it.id,"",true,reason))
        }
        publishHeadLocked()
    }

    fun cancelAll(reason:String="stopped") = synchronized(lock) {
        requests.entries().forEach { requests.complete(it.id,TaskInteractionReply(it.id,"",true,reason)) }
        publishHeadLocked()
    }

    fun notifyImmediatelyIfPending(context: Context? = appContext) = synchronized(lock) {
        val ctx=context?.applicationContext ?: return@synchronized
        val cur=_activePrompt.value ?: return@synchronized
        ensureNotificationChannel(ctx)
        postEscalationNotification(ctx,cur,isFollowup=false)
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

        val copy=ai.sol.next.i18n.SolLabels
        val title = if (prompt.immediateChoice) copy.show(prompt.taskTitle) else if (isFollowup) {
            "⏰ 任务仍在等待回复 · ${prompt.taskTitle.take(24)}"
        } else {
            "💬 Sol 需要你的回复 · ${prompt.taskTitle.take(24)}"
        }

        val publicNotification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Sol Next")
            .setContentText(ai.sol.next.i18n.SolLabels.show("Sol Next 需要你的确认"))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .apply {
                if (contentPi != null) setContentIntent(contentPi)
            }
            .build()

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(copy.show(prompt.question))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(if(prompt.immediateChoice) prompt.question else copy.show(prompt.question)+"\n"+copy.show("可直接在通知栏回复或点击快捷按钮，任务将原地继续执行。")),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(false)
            .setOnlyAlertOnce(prompt.immediateChoice)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .apply {
                if (contentPi != null) setContentIntent(contentPi)
            }

        if (prompt.immediateChoice) {
            // Each PendingIntent is bound to both the prompt and the actual option. No fixed STOP
            // action is added because cancelling this choice must leave its parent task running.
            prompt.options.take(3).forEachIndexed { index, option ->
                val optionIntent=Intent(context,SolTaskInteractionReceiver::class.java).apply {
                    action=ACTION_OPTION
                    data=Uri.parse("solnext://interaction/"+prompt.id+"/choice/"+index)
                    putExtra(EXTRA_PROMPT_ID,prompt.id)
                    putExtra(EXTRA_OPTION_TEXT,option)
                }
                val optionPi=PendingIntent.getBroadcast(context,49560+index,optionIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(0,copy.show(option),optionPi)
            }
            runCatching { nm.notify(NOTIFICATION_ID,builder.build()) }
            return
        }

        // 1. Direct inline RemoteInput reply right from notification shade / smartwatch!
        if (prompt.allowFreeText) {
            val remoteInput = RemoteInput.Builder(KEY_REMOTE_REPLY)
                .setLabel("输入回复让任务继续…")
                .build()
            val replyIntent = Intent(context, SolTaskInteractionReceiver::class.java).apply {
                action = ACTION_REPLY
            data = Uri.parse("solnext://interaction/" + prompt.id + "/reply")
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
                data = Uri.parse("solnext://interaction/" + prompt.id + "/option")
                putExtra(EXTRA_PROMPT_ID, prompt.id)
                putExtra(EXTRA_OPTION_TEXT, firstOpt)
            }
            val optPi = PendingIntent.getBroadcast(
                context,
                49552,
                optIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, copy.show(firstOpt), optPi)
        }

        // 3. Stop-task safety button (or second option if non-stop)
        val stopIntent = Intent(context, SolTaskInteractionReceiver::class.java).apply {
            action = ACTION_STOP
            data = Uri.parse("solnext://interaction/" + prompt.id + "/stop")
            putExtra(EXTRA_PROMPT_ID, prompt.id)
        }
        val stopPi = PendingIntent.getBroadcast(
            context,
            49553,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(0, copy.show("停止任务"), stopPi)

        runCatching { nm.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun cancelNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }
}
