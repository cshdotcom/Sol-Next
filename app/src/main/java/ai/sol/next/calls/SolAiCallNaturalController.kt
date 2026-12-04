/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.calls

import ai.sol.next.SolNextApp
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.RunView
import ai.sol.next.core.v2.SolLocalFrontendPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * **Sol Rock-Solid AI Phone Call Natural Controller (`SolAiCallNaturalController`)**
 *
 * Bridges our full native Telecom `SolInCallService` + [SolCallRuntime] directly into
 * effortless natural voice & text conversation (zero cluttered Home buttons!):
 *  - **AI Outbound Calls** with contact resolution, emergency lockout, and policy enforcement.
 *  - **AI Auto-Answer & Anti-Harassment Screening** (enable/disable/pause/resume/all-incoming).
 *  - **Live Mid-Call Control**: AI instant pickup, attach AI to active call, 1-phrase human takeover,
 *    live whisper coaching (`injectLiveWhisper`), IVR DTMF keypad tones, speakerphone, hangup.
 *  - **Readiness Diagnostics & Encrypted Call History/Transcript Summaries** synced to daily logs.
 */
class SolAiCallNaturalController(private val app: SolNextApp) {

    suspend fun tryHandle(
        run: RunView,
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val clean = task.trim()
        if (clean.isEmpty()) return false

        return try {
            tryHandleInternal(run, clean, controller, t0)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            android.util.Log.w("SolAiCallCtrl", "AI call command failed safely: ${t.message}", t)
            val errMsg = "AI 通话操作遇到异常，已安全中止：${t.message?.take(120) ?: t.javaClass.simpleName}"
            finishInstant(controller, t0, "ai_call_err", "⚠️ AI 通话操作异常", errMsg, ok = false)
            true
        }
    }

    private suspend fun tryHandleInternal(
        @Suppress("UNUSED_PARAMETER") run: RunView,
        clean: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // 1. Live active call controls (highest priority when a call is live or ringing!)
        if (Regex("""^(用\s*ai\s*接听|让\s*ai\s*接电话|ai\s*代接)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val res = app.calls.answerWithAi()
            val ok = !isCallActionFailure(res)
            finishInstant(controller, t0, "ai_call", if (ok) "📞 AI 代接来电" else "⚠️ 无法 AI 代接", res, ok = ok)
            return true
        }
        if (Regex("""^(让\s*ai\s*介入通话|ai\s*接管当前通话|把通话交给\s*ai)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val res = app.calls.attachAiToActiveCall()
            val ok = !isCallActionFailure(res)
            finishInstant(controller, t0, "ai_call", if (ok) "📞 AI 已接入当前通话" else "⚠️ 无法接入当前通话", res, ok = ok)
            return true
        }
        if (Regex("""^(我来接管电话|人工接管通话|我自己接电话|接管通话)$""").matches(clean)) {
            val res = app.calls.takeover()
            val ok = !isCallActionFailure(res)
            finishInstant(controller, t0, "ai_call", if (ok) "👤 已切回本人接听" else "⚠️ 人工接管未生效", res, ok = ok)
            return true
        }
        if (Regex("""^(挂断电话|挂电话|结束通话)$""").matches(clean)) {
            val res = app.calls.hangup()
            val ok = !isCallActionFailure(res)
            finishInstant(controller, t0, "ai_call", if (ok) "📵 已挂断通话" else "⚠️ 未能挂断通话", res, ok = ok)
            return true
        }
        if (Regex("""^(开启免提|关闭免提|关免提|切换免提|开免提)$""").matches(clean)) {
            val desired = when {
                clean.contains("关") -> false
                clean.contains("开") -> true
                else -> !app.calls.state.value.speakerOn
            }
            val ok = app.calls.setSpeakerphone(desired)
            if (!ok) {
                val st = app.calls.state.value
                val hasLiveCall = st.activeCallId != null &&
                    st.phase != CallPhase.IDLE &&
                    st.phase != CallPhase.DISCONNECTING
                val detail = if (!hasLiveCall) {
                    "当前没有进行中的通话，未能切换免提音频通路。"
                } else {
                    "未能切换免提音频通路，请检查当前通话音频设备状态后重试。"
                }
                finishInstant(controller, t0, "ai_call", "⚠️ 未能切换免提音频通路", detail, ok = false)
            } else {
                val nowOn = app.calls.state.value.speakerOn
                finishInstant(
                    controller,
                    t0,
                    "ai_call",
                    if (nowOn) "🔊 免提已开启" else "🔈 免提已关闭",
                    if (nowOn) "已切换为外放免提。" else "已切回听筒模式。",
                )
            }
            return true
        }

        // 2. Live Mid-Call Whisper Coaching ("跟电话里说：明天下午三点可以")
        Regex("""^(?:跟电话里说|告诉通话对方|电话耳语|悄悄告诉\s*ai)\s*[:：]?\s*(.+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val instruction = m.groupValues[1].trim()
            if (instruction.isNotBlank()) {
                val res = app.calls.injectLiveWhisper(instruction)
                val ok = !isCallActionFailure(res)
                finishInstant(
                    controller,
                    t0,
                    "ai_call_whisper",
                    if (ok) "🗣️ 已实时传达通话指令" else "⚠️ 无法传达通话指令",
                    res,
                    ok = ok,
                )
                return true
            }
        }

        // 3. IVR DTMF Keypad ("通话按键 1" / "按 0 转人工" / "按井号键")
        Regex("""^(?:通话)?按键\s*([0-9*#]{1,8})$""").find(clean)?.let { m ->
            val digits = m.groupValues[1]
            val sent = app.calls.sendDtmfDigits(digits)
            if (!sent) {
                val st = app.calls.state.value
                val hasActiveCall = st.activeCallId != null && st.phase == CallPhase.ACTIVE
                val detail = if (!hasActiveCall) {
                    "当前没有进行中的通话，无法发送按键。"
                } else {
                    "发送 DTMF 按键 `$digits` 失败（通话状态变化或按键通道繁忙），请稍后重试。"
                }
                finishInstant(controller, t0, "ai_call_dtmf", "⚠️ 无法发送按键 $digits", detail, ok = false)
            } else {
                finishInstant(controller, t0, "ai_call_dtmf", "🔢 已发送按键 $digits", "已向当前通话发送 DTMF 按键 `$digits`。")
            }
            return true
        }

        // 4. AI Auto-Answer & Anti-Harassment Settings
        if (Regex("""(开启|打开).{0,8}(ai\s*自动接|自动接电话|ai\s*代接|陌生来电代接|防骚扰代接)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            app.calls.settings.setEnabled(true)
            app.calls.settings.setAutoAnswer(true)
            if (clean.contains("所有") || clean.contains("全部")) {
                app.calls.settings.setAllowAllIncoming(true)
            }
            app.calls.settings.setSummaryEnabled(true)
            app.calls.settings.setBackgroundStandbyEnabled(true)
            val check = withContext(Dispatchers.IO) {
                runCatching { app.calls.prepareTelecom(silent = true) }.getOrElse { "电话伴侣检查暂未完成：${it.message}" }
            }
            finishInstant(
                controller, t0, "ai_call_cfg", "🛡️ AI 自动代接已开启",
                "✓ **AI 来电自动代接与防骚扰筛查已开启**（挂断后自动生成通话要点总结，遇疑似诈骗/索要验证码或转账词自动触发红色预警提醒你）。\n\n$check\n\n> 随时说「暂停自动接听 60 分钟」或「关闭 AI 自动接电话」即可调整。",
            )
            return true
        }
        if (Regex("""(关闭|停用|取消).{0,8}(ai\s*自动接|自动接电话|ai\s*代接)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            app.calls.settings.setAutoAnswer(false)
            finishInstant(controller, t0, "ai_call_cfg", "✓ AI 自动接听已关闭", "已关闭 AI 来电自动代接，来电将恢复由你本人接听。")
            return true
        }
        Regex("""暂停自动接听\s*(\d{1,3})\s*分钟""").find(clean)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull()?.coerceIn(5, 720) ?: 60
            val res = app.calls.pauseAutoAnswer(mins)
            finishInstant(controller, t0, "ai_call_cfg", "⏸️ 已暂停自动接听 ${mins} 分钟", res)
            return true
        }
        if (Regex("""^(恢复自动接听|恢复\s*ai\s*接电话)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val res = app.calls.resumeAutoAnswer()
            finishInstant(controller, t0, "ai_call_cfg", "✓ 已恢复 AI 自动接听", res)
            return true
        }

        // 5. Call Diagnostics & Readiness Check
        if (Regex("""(检查|检测|查看).{0,8}(ai\s*打电话|ai\s*接电话|通话权限|通话音频|电话状态)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "ai_call_check", target = "🔍 正在检测 Telecom 权限与双工音频链路…"), totalEstimate = 1)
            val report = withContext(Dispatchers.IO) { app.calls.runFullSetupCheck() }
            val stateText = app.calls.formatAgentState()
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "ai_call_check", target = "✓ AI 通话体检完成", durationMs = elapsedMs(t0)))
            val body = "### 📞 AI 接打电话体检报告\n\n$report\n\n**当前状态**：\n$stateText"
            runCatching { app.omniCompetitor.rememberLastReply(body) }
            controller.finish("done", LocalizedText.literal(body))
            return true
        }

        // 6. Recent AI Call History & Transcript Summaries
        if (Regex("""(看看|查看).{0,6}(通话记录|ai\s*通话|来电记录)|刚才那通电话聊了什么""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            withContext(Dispatchers.IO) { app.calls.history.load() }
            val list = app.calls.history.state.value
            val body = if (list.isEmpty()) {
                "暂无 AI 通话记录。直接说「开启 AI 自动接电话」或「帮我给 10086 打电话查本月话费套餐」即可体验全自动 AI 通话与录音总结。"
            } else {
                val df = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                "### 📞 最近 AI 通话记录与总结（${list.size} 条）\n\n" +
                    list.take(6).joinToString("\n\n") { rec ->
                        val dir = if (rec.direction == CallDirection.INCOMING) "来电代接" else "AI 去电"
                        val durSec = ((rec.endedAtMs - rec.startedAtMs) / 1000L).coerceAtLeast(0L)
                        val sum = rec.summary?.conclusion?.takeIf { it.isNotBlank() }
                            ?: rec.summary?.purpose?.takeIf { it.isNotBlank() }
                            ?: rec.transcript.takeLast(2).joinToString(" / ") { "${it.role}: ${it.text}" }.ifBlank { rec.result }
                        "- **${rec.number ?: "未知号码"}**（$dir · ${df.format(Date(rec.startedAtMs))} · ${durSec}s）\n  摘要：$sum"
                    }
            }
            finishInstant(controller, t0, "ai_call_hist", "📞 最近 ${list.size} 条通话记录", body)
            return true
        }

        // 7. AI Outbound Phone Call ("帮我给 张总/10086 打电话 确认下午开会") — anchored + strict negation/question/past/reminder guards!
        val dialIntent = parseOutboundDialIntent(clean)
        if (dialIntent != null) {
            val (targetRaw, goalRaw) = dialIntent

            val resolved = withContext(Dispatchers.IO) {
                runCatching { app.calls.lookupContactNumber(targetRaw) }.getOrNull()
            }
            val displayTarget = if (resolved != null) {
                if (!resolved.second.isNullOrBlank()) "${resolved.second} (${resolved.first})" else resolved.first
            } else {
                targetRaw
            }
            val dialNumber = resolved?.first ?: targetRaw

            controller.updateStep(
                RunStepView(index = 0, state = "ok", op = "ai_call_prep", target = "📞 正在直接发起 AI 外呼：$displayTarget", durationMs = elapsedMs(t0)),
                totalEstimate = 2,
            )

            val s0 = System.nanoTime()
            val brief = CallTaskBrief(
                goal = goalRaw.take(380),
                context = "由机主通过 Sol Next 发起，请礼貌简洁沟通，不承诺任何付款或泄露隐私密码。",
                constraints = "绝不透露验证码、密码或银行卡；涉及付款必须交由机主亲自确认。",
            )
            val outcome = app.calls.dialWithOutcome(number = dialNumber, taskBrief = brief)
            val dur = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L)
            val ok = outcome.ok
            val res = outcome.message
            controller.updateStep(
                RunStepView(index = 1, state = if (ok) "ok" else "failed", op = "ai_call_dial", target = res.take(90), durationMs = dur),
            )
            if (ok) {
                runCatching { app.markdownMemory.appendDailyEntry("AI去电", "致电 $displayTarget：$goalRaw") }
            }
            val finalMsg = if (ok) {
                "📞 **AI 已发起外呼：$displayTarget**\n- **沟通目标**：$goalRaw\n- **状态**：$res\n\n通话中随时可以说「跟电话里说：…」「我来接管电话」或「挂断电话」，挂断后自动生成文字纪要。"
            } else {
                res
            }
            runCatching { app.omniCompetitor.rememberLastReply(finalMsg) }
            controller.finish(
                if (ok) "done" else "failed",
                LocalizedText.literal(finalMsg),
            )
            return true
        }

        return false
    }

    private fun isCallActionFailure(res: String): Boolean {
        val clean = res.trim()
        if (clean.isEmpty()) return true
        return clean.startsWith("当前没有") ||
            clean.startsWith("通话编号不匹配") ||
            clean.startsWith("当前通话状态不是") ||
            clean.startsWith("通话尚未接通") ||
            clean.startsWith("需要先授予") ||
            clean.startsWith("请输入") ||
            clean.contains("失败")
    }

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

    private fun finishInstant(
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        op: String,
        target: String,
        body: String,
        ok: Boolean = true,
    ) {
        controller.updateStep(
            RunStepView(index = 0, state = if (ok) "ok" else "failed", op = op, target = target, durationMs = elapsedMs(t0)),
            totalEstimate = 1,
        )
        runCatching { app.omniCompetitor.rememberLastReply(body) }
        controller.finish(if (ok) "done" else "failed", LocalizedText.literal(body))
    }

    companion object {
        private val DIAL_EXCLUSION_REGEX = Regex(
            """(?:不要|别|不用|不必|无须|无需|取消|怎么|如何|能不能|可以吗|要不要|谁|刚才|刚刚|昨天|前天|上次|之前|打过|没打|提醒|记得|明天|后天|定时|几点|[?？]$|(?:吗|呢)[。!！?？]?$)""",
            RegexOption.IGNORE_CASE,
        )

        private val OUTBOUND_DIAL_GIVE_REGEX = Regex(
            """^(?:(?:请|麻烦)?(?:帮我|替我|给我|现在|立刻|马上)?\s*(?:让\s*ai\s*|用\s*ai\s*)?)?(?:给|向)\s*([^\s，,。打]{1,18})\s*(?:打个?电话|去个?电话|致电|拨打)(?:[,，：:\s]*(.*))?$""",
            RegexOption.IGNORE_CASE,
        )

        private val OUTBOUND_DIAL_DIRECT_REGEX = Regex(
            """^(?:(?:请|麻烦)?(?:帮我|替我|给我|现在|立刻|马上)?\s*)?(?:ai\s*拨打|打电话给|拨打电话给|致电)\s*([^\s，,。]{1,18})(?:[,，：:\s]*(.*))?$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Parses an explicit immediate outbound call request while strictly excluding negations,
         * questions, past-tense queries, and future/scheduled reminders so Sol NEVER dials unintentionally.
         */
        internal fun parseOutboundDialIntent(raw: String): Pair<String, String>? {
            val clean = raw.trim()
            if (clean.isEmpty()) return null
            if (DIAL_EXCLUSION_REGEX.containsMatchIn(clean)) return null
            val match = OUTBOUND_DIAL_GIVE_REGEX.matchEntire(clean)
                ?: OUTBOUND_DIAL_DIRECT_REGEX.matchEntire(clean)
                ?: return null
            val targetRaw = match.groupValues[1].trim()
            if (targetRaw.isBlank() || DIAL_EXCLUSION_REGEX.containsMatchIn(targetRaw)) return null
            val goalRaw = match.groupValues.getOrNull(2)?.trim().orEmpty()
                .ifBlank { "礼貌沟通并确认用户安排事项，记录对方回复重点" }
            return targetRaw to goalRaw
        }
    }
}
