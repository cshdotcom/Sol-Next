/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.personal

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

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
            "(打开|点击|领取|滑动|刷视频|进应用|启动|点开|进入\\s*(?:小红书|抖音|微信|淘宝|京东|美团|金铲铲|快手|B站))",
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
            if (!routine.enabled) return
            if (SolRoutineStore.isHighRiskPrompt(routine.prompt)) {
                app.routineStore.toggle(routine.id, false)
                SolRoutineScheduler.cancel(app, routine.id)
                return
            }

            // Re-arm next cycle FIRST so multi-year tasks NEVER break even if execution fails or process dies.
            if (routine.repeatDaily || routine.intervalMinutes > 0 || routine.isGoalMode) {
                SolRoutineScheduler.schedule(
                    app,
                    routine,
                    nowMs = System.currentTimeMillis() + 60_000L,
                )
            } else {
                app.routineStore.toggle(routine.id, false)
            }

            val km = runCatching { app.getSystemService(KeyguardManager::class.java) }.getOrNull()
            val isLocked = km?.isKeyguardLocked == true
            val vdReady = app.bgHelper.connected.value && app.settings.backgroundVirtualDisplay.value

            if (!app.hasConfiguredModelApi()) {
                postRoutineNotification(
                    app = app,
                    routine = routine,
                    body = "定时任务「${routine.title}」已到点，请先配置模型 API Key 后点击执行。",
                    openSettings = true,
                )
                app.routineStore.recordTransientFailure(routine.id, "待配置模型 API Key")
                return
            }

            val effectivePrompt = buildGoalEffectivePrompt(routine, triggeredByWatchdog)

            // Multi-year lockscreen resilience: for headless research / creator-planning / review / GitHub / PC-bridge goals,
            // run directly in an isolated unbounded parallel agent lane even while the phone is locked!
            val needsForegroundScreen = SCREEN_UI_REQUIRED_REGEX.containsMatchIn(routine.prompt)
            if (isLocked && !vdReady) {
                if (routine.isGoalMode && !needsForegroundScreen) {
                    app.parallelTasks.launchConcurrentTask(
                        rawPrompt = effectivePrompt,
                        titleOverride = routine.title,
                    ) { ok, resultText ->
                        if (ok) {
                            val brief = resultText.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: "后台自主推进完成"
                            app.routineStore.markRan(routine.id, brief, disableIfOneShot = true)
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
                            app.routineStore.recordTransientFailure(routine.id, resultText.take(80))
                        }
                    }
                    return
                }
                postRoutineNotification(
                    app = app,
                    routine = routine,
                    body = "锁屏保护中 · 轻点立即执行：${routine.prompt.take(64)}",
                    openSettings = false,
                )
                app.routineStore.recordTransientFailure(routine.id, "锁屏保护 · 已发送一键执行提醒")
                return
            }

            runCatching {
                app.session.submitIntent(
                    text = effectivePrompt,
                    speakReply = false,
                    cancelRunning = false,
                )
                app.routineStore.markRan(
                    id = routine.id,
                    summary = when {
                        triggeredByWatchdog -> "自愈守护已补跑推进本轮"
                        vdReady -> "已在后台虚拟屏触发执行"
                        else -> "已按时触发执行"
                    },
                    disableIfOneShot = true,
                )
                if (!app.session.appInForeground.value) {
                    postRoutineNotification(
                        app = app,
                        routine = routine,
                        body = if (vdReady) "已在后台虚拟屏开始执行，轻点查看实时进度" else "已开始执行，轻点查看进度",
                        openSettings = false,
                        autoLaunchPrompt = false,
                    )
                }
            }.onFailure { err ->
                app.routineStore.recordTransientFailure(routine.id, "触发波动：${err.message?.take(48) ?: "已待下轮重试"}")
            }
        }

        private fun buildGoalEffectivePrompt(routine: SolRoutine, triggeredByWatchdog: Boolean): String {
            if (!routine.isGoalMode) return routine.prompt
            return buildString {
                append("[长期自主 Goal 模式 · 第 ${routine.completedRuns + 1} 轮")
                if (routine.targetDays > 0) append(" / 共 ${routine.targetDays} 天") else append(" · 长期不间断")
                if (triggeredByWatchdog) append(" · 守护自愈补跑")
                appendLine("]")
                appendLine("目标任务：${routine.prompt}")
                if (routine.checkpointMemory.isNotBlank()) {
                    appendLine("过往精炼里程碑记忆：\n${routine.checkpointMemory}")
                }
                append("请可按需无上限并发派生多个子智能体同时调研与执行，基于历史里程碑推进本轮高质量成果，输出清晰摘要与下轮建议，严格遵守平台合规规范，严禁支付、删改或任何违规刷量。")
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
