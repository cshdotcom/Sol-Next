/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgTaskService
import ai.sol.next.canvas.SolCanvasActivity
import android.Manifest
import android.app.KeyguardManager
import ai.sol.next.core.graph.ExecutionPolicy
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Receives scheduled [SolRoutine] alarms (`exported="false"` in `AndroidManifest.xml`).
 *
 * Safety-first lockscreen handling:
 * - Checks [KeyguardManager.isKeyguardLocked]. If the phone is locked and no Background Virtual
 *   Display is connected, NEVER attempts blind Display-0 taps — posts a clean Dawn Orbit
 *   notification with a 1-tap launch CTA instead.
 * - If unlocked OR Background Virtual Display is connected, dispatches cleanly via [SolSessionHub].
 */
class SolRoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if(AssistantMemory.handles(intent)) {
            val app=context.applicationContext as? SolNextApp ?: return
            val pending=goAsync()
            app.appScope.launch(Dispatchers.IO) {
                try { runCatching { AssistantMemory.receive(app,checkNotNull(intent)) } }
                finally { pending.finish() }
            }
            return
        }
        if (intent?.action != SolRoutineScheduler.ACTION_RUN_ROUTINE) return
        val routineId = intent.getStringExtra(SolRoutineScheduler.EXTRA_ROUTINE_ID)?.trim().orEmpty()
        if (routineId.isEmpty()) return
        val app = context.applicationContext as? SolNextApp ?: return
        val routine = app.routineStore.getById(routineId) ?: return
        dispatchRoutineRun(app, routine, triggeredByWatchdog = false)
    }

    companion object {
        const val CHANNEL_ROUTINES = "sol_smart_routines"

        private val SCREEN_UI_REQUIRED_REGEX = Regex(
            "(游戏|遊戲|对局|打赢|通关|play game|play a game|ゲーム|게임|打开|点击|领取|滑动|刷视频|进应用|启动|点开|进入\\s*(?:小红书|抖音|微信|淘宝|京东|美团|金铲铲|快手|B站))",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Self-healing multi-year execution dispatcher shared by AlarmManager and
         * [SolRoutineWatchdogJobService]. Always re-arms the next occurrence FIRST so even a
         * transient error or OEM kill can never break a multi-year continuous goal!
         */
        fun dispatchRoutineRun(
            app: SolNextApp,
            routine: SolRoutine,
            triggeredByWatchdog: Boolean = false,
        ) {
            val routine = app.routineStore.beginAttempt(routine.id, processOwner) ?: return
            if (SolRoutineStore.isHighRiskPrompt(routine.prompt)) {
                app.routineStore.toggle(routine.id, false)
                SolRoutineScheduler.cancel(app, routine.id)
                return
            }

            // Re-arm next cycle FIRST for recurring/goal routines so multi-year tasks NEVER break even if execution
            // fails or process dies. Only apply +60s grace to daily wall-clock routines so interval routines suffer
            // ZERO cumulative drift!
            // CRITICAL: NEVER disable one-shot routines before API-key & lockscreen checks pass — otherwise a
            // one-shot routine firing while locked or unconfigured is permanently lost and cannot retry.
            // One-shot routines are disabled only on verified completion via `markRan(..., disableIfOneShot = true)`.
            val isRecurring = routine.repeatDaily || routine.intervalMinutes > 0 || routine.isGoalMode
            if (isRecurring) {
                val baseNow = System.currentTimeMillis()
                SolRoutineScheduler.schedule(
                    app,
                    routine,
                    nowMs = if (routine.intervalMinutes > 0) baseNow else baseNow + 60_000L,
                )
            }

            val km = runCatching { app.getSystemService(KeyguardManager::class.java) }.getOrNull()
            val isLocked = km?.isKeyguardLocked == true
            val vdReady = app.bgHelper.connected.value && app.settings.backgroundVirtualDisplay.value

            val nativeRead=app.dualDriver.isNativeRead(routine.prompt)
            val localPlan=ai.sol.next.core.agent.LocalScreenAgent.parse(routine.prompt)
            if (!nativeRead && localPlan==null && !app.hasConfiguredModelApi()) {
                postRoutineNotification(
                    app = app,
                    routine = routine,
                    body = "定时任务「${routine.title}」已到点，请先配置模型 API Key 后点击执行。",
                    openSettings = true,
                )
                app.routineStore.recordTransientFailure(routine.id, "待配置模型 API Key", attemptId=routine.attemptId)
                return
            }

            val effectivePrompt = if (nativeRead || (localPlan!=null && !app.hasConfiguredModelApi()))
                routine.prompt else buildGoalEffectivePrompt(routine, triggeredByWatchdog)

            // Scoped Doze keep-alive WakeLock + FGS token so screen-off headless & background routines never get frozen!
            val routineKeepAliveToken = "rt_${routine.id}_${routine.attemptId}"
            val wakeLock = runCatching {
                app.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SolNext:Routine_${routine.id.take(12)}")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire(15L * 60_000L)
                    }
            }.getOrNull()
            val released = java.util.concurrent.atomic.AtomicBoolean()
            fun releaseRoutineKeepAlive() {
                if (!released.compareAndSet(false,true)) return
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                runCatching { SolBgTaskService.stop(app, routineKeepAliveToken) }
            }
            fun scheduleTransientRetry(updated: SolRoutine?) {
                val retries = updated?.retryCount ?: return
                if (retries in 1..MAX_TRANSIENT_RETRIES && updated?.enabled == true) {
                    val delayMs = RETRY_BACKOFF_MS.getOrElse(retries - 1) { RETRY_BACKOFF_MS.last() }
                    SolRoutineScheduler.scheduleRetry(app, updated, delayMs)
                }
            }

            fun handleTransientRetry(reason: String) {
                scheduleTransientRetry(app.routineStore.recordTransientFailure(routine.id, reason, attemptId=routine.attemptId))
            }

            // Multi-year lockscreen resilience: BOTH Goal Mode AND headless Schedule routines (research / summary /
            // creator planning / GitHub / PC-bridge) execute directly while the phone is locked!
            val needsForegroundScreen = localPlan!=null || SCREEN_UI_REQUIRED_REGEX.containsMatchIn(routine.prompt)
            if (isLocked && !vdReady && !nativeRead) {
                if (!needsForegroundScreen) {
                    SolBgTaskService.start(app, routineKeepAliveToken, routine.title, "正在锁屏后台稳定执行定时任务…")
                    app.parallelTasks.launchConcurrentTask(
                        rawPrompt = effectivePrompt,
                        titleOverride = routine.title,
                    ) { ok, resultText ->
                        try {
                            if (ok) {
                                val brief = resultText.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: "后台自主推进完成"
                                app.routineStore.markRan(routine.id, brief, disableIfOneShot = true, attemptId=routine.attemptId) ?: return@launchConcurrentTask
                                // Crystallize recurring multi-year learning into zero-bloat compiled skill!
                                if (resultText.length >= 40) {
                                    runCatching {
                                        app.knowledgeCompiler.addAndCompileKnowledge(
                                            title = "长期目标沉淀 · ${routine.title.take(18)}",
                                            rawContent = resultText.take(1_200),
                                            explicitTriggersCsv = routine.title.take(16),
                                        )
                                    }
                                }
                                postRoutineNotification(
                                    app = app,
                                    routine = routine,
                                    body = "第 ${routine.completedRuns + 1} 轮已完成：$brief",
                                    openSettings = false,
                                    autoLaunchPrompt = false,
                                )
                            } else {
                                if (ExecutionPolicy.shouldRetryScheduled(resultText, routine.prompt, true)) {
                                    handleTransientRetry(resultText.take(80))
                                } else {
                                    app.routineStore.recordTransientFailure(routine.id, "执行结果待核验",
                                        attemptId=routine.attemptId, releaseAttempt=!ExecutionPolicy.risky(routine.prompt))
                                }
                            }
                        } finally {
                            releaseRoutineKeepAlive()
                        }
                    }
                    return
                }
                releaseRoutineKeepAlive()
                postRoutineNotification(
                    app = app,
                    routine = routine,
                    body = "锁屏保护中 · 解锁后将自动重试，或轻点立即执行：${routine.prompt.take(56)}",
                    openSettings = false,
                )
                handleTransientRetry("锁屏保护 · 已发送提醒并安排自动重试")
                return
            }

            // Verified Outcome-Driven Execution: NEVER markRan() before execution completes!
            // Subscribe to `app.session.turnOutcomes` and AWAIT `watcherReady` BEFORE calling `submitIntent`,
            // AND pass `conversationalCallback` so full-queue rejections or synchronous fast paths resolve
            // immediately instead of hanging for 14 minutes with a held WakeLock.
            app.appScope.launch(Dispatchers.Default) {
                val assignedTurnId = AtomicReference<String?>(null)
                val watcherReady = CompletableDeferred<Unit>()
                val callbackResult = CompletableDeferred<Pair<String, String?>>()
                val resolvedOutcome = CompletableDeferred<RoutineResolvedOutcome>()

                val outcomeCollectorJob = launch(Dispatchers.Default) {
                    val out = app.session.turnOutcomes
                        .onSubscription { watcherReady.complete(Unit) }
                        .firstOrNull { candidate ->
                            val tid = assignedTurnId.get()
                            tid != null && candidate.turnId == tid
                        }
                    if (out != null) {
                        resolvedOutcome.complete(
                            RoutineResolvedOutcome(
                                verified = out.verified && out.error == null,
                                reply = out.reply,
                                error = out.error,
                                partial = out.partial,
                            ),
                        )
                    }
                }

                val callbackBridgeJob = launch(Dispatchers.Default) {
                    val (reply, err) = callbackResult.await()
                    if (assignedTurnId.get() != null) {
                        // Allow primary turnOutcomes collector a brief window to deliver verified flag.
                        delay(600L)
                    }
                    if (!resolvedOutcome.isCompleted) {
                        // A callback may contain just a queue or dispatch acknowledgement.
                        resolvedOutcome.complete(
                            RoutineResolvedOutcome(
                                verified = false,
                                reply = reply,
                                error = err ?: "未收到本轮任务的核验结果",
                            ),
                        )
                    }
                }

                try {
                    // Wait until turnOutcomes collector is actually subscribed BEFORE submitting intent.
                    if (withTimeoutOrNull(2_000L) { watcherReady.await() } == null) {
                        handleTransientRetry("等待运行状态超时")
                        return@launch
                    }

                    try {
                        app.session.submitIntent(
                            text = effectivePrompt,
                            speakReply = false,
                            cancelRunning = false,
                            onTurnAssigned = { tid -> assignedTurnId.set(tid) },
                            conversationalCallback = { reply, err ->
                                callbackResult.complete(reply to err)
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        val reason = "触发波动：${err.message?.take(48) ?: "结果待核验"}"
                        scheduleTransientRetry(recordSubmissionFailure(
                            app.routineStore, routine, reason, assignedTurnId.get() != null,
                        ))
                        return@launch
                    }

                    val rejectedBeforeStart = assignedTurnId.get() == null && callbackResult.isCompleted
                    if (!rejectedBeforeStart && !app.session.appInForeground.value) {
                        postRoutineNotification(
                            app = app,
                            routine = routine,
                            body = if (vdReady) "已在后台虚拟屏开始执行，轻点查看实时进度" else "已开始执行，轻点查看进度",
                            openSettings = false,
                            autoLaunchPrompt = false,
                        )
                    }

                    var outcome: RoutineResolvedOutcome? = null
                    while (outcome == null) {
                        outcome = withTimeoutOrNull(14L * 60_000L) { resolvedOutcome.await() }
                        if (outcome != null) break
                        val active = app.session.liveTurn.value
                        if (active == null || active.id != assignedTurnId.get() || !active.active) break
                        // Continue observing this turn through long games and research runs.
                        // Renewal never submits the task again.
                        wakeLock?.acquire(15L * 60_000L)
                        SolBgTaskService.renewLocks(app, routineKeepAliveToken)
                    }
                    val finalOutcome = outcome
                    if (finalOutcome != null && ExecutionPolicy.taskVerified(finalOutcome.verified,finalOutcome.error,false,false)) {
                        val realBrief = finalOutcome.reply.lineSequence().firstOrNull { it.isNotBlank() }?.take(140)
                            ?: if (triggeredByWatchdog) "自愈守护补跑完成" else "已按时高质量完成"
                        app.routineStore.markRan(routine.id, realBrief, disableIfOneShot = true, attemptId=routine.attemptId) ?: return@launch
                        if (finalOutcome.reply.length >= 40) {
                            runCatching {
                                app.knowledgeCompiler.addAndCompileKnowledge(
                                    title = "定时自动化沉淀 · ${routine.title.take(18)}",
                                    rawContent = finalOutcome.reply.take(1_200),
                                    explicitTriggersCsv = routine.title.take(16),
                                )
                            }
                        }
                        if (!app.session.appInForeground.value) {
                            postRoutineNotification(
                                app = app,
                                routine = routine,
                                body = "✓ 已完成：$realBrief",
                                openSettings = false,
                                autoLaunchPrompt = false,
                            )
                        }
                    } else {
                        val failReason = finalOutcome?.error?.take(96)
                            ?: finalOutcome?.reply?.take(96)?.ifBlank { null }
                            ?: "执行超时或未核验完成，已自动安排重试"
                        if (finalOutcome != null && !finalOutcome.partial && ExecutionPolicy.shouldRetryScheduled(
                                failReason, routine.prompt, assignedTurnId.get() != null
                            )) {
                            handleTransientRetry(failReason)
                        } else {
                            val note = if (finalOutcome?.partial == true) "部分完成，已保留核验结果。仅需处理剩余项。"
                                else finalOutcome?.error ?: "待核验，已停止自动重试"
                            app.routineStore.recordTransientFailure(routine.id, note,
                                attemptId=routine.attemptId, releaseAttempt=false)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    outcomeCollectorJob.cancel()
                    callbackBridgeJob.cancel()
                    releaseRoutineKeepAlive()
                }
            }.invokeOnCompletion { releaseRoutineKeepAlive() }
        }

        internal fun recordSubmissionFailure(
            store: SolRoutineStore, routine: SolRoutine, reason: String, dispatched: Boolean,
        ): SolRoutine? {
            val retry = ExecutionPolicy.shouldRetryScheduled(reason, routine.prompt, dispatched)
            val updated = store.recordTransientFailure(routine.id, reason,
                attemptId=routine.attemptId, releaseAttempt=retry)
            return updated?.takeIf { retry }
        }

        private data class RoutineResolvedOutcome(
            val verified: Boolean,
            val reply: String,
            val error: String?,
            val partial: Boolean = false,
        )

        private val processOwner = java.util.UUID.randomUUID().toString()
        private const val MAX_TRANSIENT_RETRIES = 3
        private val RETRY_BACKOFF_MS = longArrayOf(5L * 60_000L, 15L * 60_000L, 45L * 60_000L)

        private fun buildGoalEffectivePrompt(routine: SolRoutine, triggeredByWatchdog: Boolean): String {
            if (!routine.isGoalMode) return routine.prompt
            return buildString {
                append("[长期自主 Goal 模式 · 第 ${routine.completedRuns + 1} 轮")
                if (routine.targetDays > 0) append(" / 已核验 ${routine.completedDays} 天，共 ${routine.targetDays} 天") else append(" · 长期不间断")
                if (triggeredByWatchdog) append(" · 守护自愈补跑")
                appendLine("]")
                appendLine("目标任务：${routine.prompt}")
                if (routine.checkpointMemory.isNotBlank()) {
                    appendLine("过往精炼里程碑记忆：\n${routine.checkpointMemory}")
                }
                append("先核对上轮进度与当前真实状态，仅推进未完成项。不要重复提交。历史记录只作参考，不能替代本轮证据。列出本轮新结果、阻碍和下一步。严格遵守平台规则，禁止支付、删改或刷量。")
            }
        }

        private fun postRoutineNotification(
            app: SolNextApp,
            routine: SolRoutine,
            body: String,
            openSettings: Boolean,
            autoLaunchPrompt: Boolean = true,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ROUTINES,
                    "定时与长期目标提醒",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "自动化任务、长期目标推进摘要及锁屏一键执行入口"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
            val launchIntent = Intent(app, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (openSettings) {
                    putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_SETTINGS)
                } else {
                    putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_TASKS)
                    putExtra(SolCanvasActivity.EXTRA_TASK_MODE, true)
                    if (autoLaunchPrompt) {
                        putExtra(SolCanvasActivity.EXTRA_INITIAL_INTENT, routine.prompt)
                    }
                }
            }
            val notifId = SolRoutineScheduler.requestCodeFor(routine.id)
            val pending = PendingIntent.getActivity(
                app,
                notifId,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notif = Notification.Builder(app, CHANNEL_ROUTINES)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle("${if (routine.isGoalMode) "长期目标" else "定时任务"} · ${routine.title.take(36)}")
                .setContentText(body.take(120))
                .setStyle(Notification.BigTextStyle().bigText(body.take(320)))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
            runCatching { nm.notify(notifId, notif) }
        }
    }
}
