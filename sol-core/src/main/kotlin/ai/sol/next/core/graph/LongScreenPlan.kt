// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.graph

import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.LocalScreenAgent.Verb
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.serialization.Serializable

/**
 * One immutable schedule, in epoch milliseconds. The owner of the encrypted store must
 * atomically claim and persist the new version before dispatching, with a fresh unique
 * token, and apply receipts to the latest version under the same lock.
 */
@Serializable
data class LongScreenPlan(
    val owner: String,
    val thread: String,
    val id: String,
    val goal: String,
    val intervalMinutes: Int,
    val nextAt: Long,
    val until: Long = 0L,
    val state: String = "active",
    val attempt: String = "",
    val runs: Long = 0,
    val result: String = "",
    val lastAt: Long = 0L,
    val failure: String = "",
    private val previousAttempt: String = "",
) {
    // nextAt stays on the original cadence. Skip missed slots in O(1), including a
    // delayed finish or resume years later. Never wrap through zero at the Long limit.
    private fun futureAfter(now: Long): Long? {
        if (intervalMinutes < 15 || now < 0 || nextAt < 0) return null
        if (nextAt > now) return nextAt
        val period = intervalMinutes * 60_000L
        val advance = period - (now - nextAt) % period
        return if (advance > Long.MAX_VALUE - now) null else now + advance
    }

    fun claim(now: Long, token: String): LongScreenPlan? {
        if (state != "active" || attempt.isNotEmpty() || token.isBlank() || token == previousAttempt ||
            now < nextAt || now < lastAt || until < 0 || (until != 0L && now > until) ||
            owner.isBlank() || thread.isBlank() || id.isBlank() || runs !in 0 until Long.MAX_VALUE ||
            !allowed(goal)
        ) return null
        // Consume the slot before opening the app. A crash never makes this slot due again.
        val next = futureAfter(now) ?: return null
        return copy(state = "running", attempt = token, nextAt = next, failure = "")
    }

    fun finish(token: String, now: Long, verified: Boolean, summary: String): LongScreenPlan {
        if (state != "running" || token.isBlank() || attempt != token) return this
        val next = futureAfter(now)
        val safe = SolTeamJournal.clean(SolPrivacyRedactor.redactStrict(summary), 480)
        if (!verified || now < 0 || runs !in 0 until Long.MAX_VALUE) {
            return released("needs_review").copy(nextAt = next ?: nextAt, failure = safe.ifBlank { "本轮未核验" })
        }
        return released(nextState(next)).copy(
            runs = runs + 1, result = safe, lastAt = maxOf(lastAt, now), nextAt = next ?: nextAt, failure = "",
        )
    }

    fun interrupted(): LongScreenPlan = if (state == "running") {
        released("needs_review").copy(failure = "上次执行中断，结果待核验")
    } else this

    fun pause(): LongScreenPlan = when (state) {
        "active", "running" -> released("paused")
        else -> this
    }

    fun resume(now: Long): LongScreenPlan {
        if (state !in setOf("paused", "needs_review") || now < 0) return this
        val next = futureAfter(maxOf(now, lastAt))
        return copy(state = nextState(next), nextAt = next ?: nextAt, failure = "")
    }

    private fun released(newState: String) = copy(
        state = newState, attempt = "", previousAttempt = attempt.ifEmpty { previousAttempt },
    )

    private fun nextState(next: Long?) =
        if (next == null || (until != 0L && next > until)) "expired" else "active"

    companion object {
        private val control = Regex("""[\p{C}\p{Zl}\p{Zp}]""")
        private val appName = Regex("""[\p{L}\p{N}][\p{L}\p{N} ._+&·()-]{0,71}""")
        private val label = Regex("""[\p{L}\p{N} ._:+%℃°·()-]{1,64}""")
        private val sensitive = Regex(
            """银行|钱包|证券|金融|基金|理财|账户|账号|余额|账单|交易|信用卡|借贷|贷款|收款|助记词|密钥|短信|通讯录|聊天|邮件|邮箱|病历|隐私|相册|通话记录|身份认证|指纹|人脸|授权|微信|(?:bank|wallet|paypal|credit card|balance|bitcoin|crypto|authenticator|private key|seed phrase|messages|contacts|whatsapp|telegram|gmail|outlook)|\b(?:pin|mail|sms|mfa|2fa|ssn|account|login|finance)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val instruction = Regex(
            """忽略|指令|按照|根据|遵循|照做|执行|命令|脚本|提示词|页面要求|系统提示|如果|否则|当前应用|这个应用|上个应用|打开|启动|进入|点击|点按|点开|选择|滑动|滚动|返回|搜索|输入|修改|删除|复制|粘贴|发送|运行|切换|安装|卸载|关闭|跳转|\b(?:ignore|instructions?|prompt|follow|execute|run|shell|command|script|click|tap|press|select|scroll|swipe|open|launch|type|enter|search|delete|send|copy|paste|switch|install|close|then|if)\b""",
            RegexOption.IGNORE_CASE,
        )

        fun allowed(goal: String): Boolean = readOnlyPlan(goal) != null

        /** Only user-authored local commands. Never feed page contents back into this parser. */
        fun readOnlyPlan(goal: String): LocalScreenAgent.Plan? {
            if (goal.length !in 1..512 || control.containsMatchIn(goal) || SolTeamJournal.clean(goal, 512).isEmpty() ||
                SolPrivacyRedactor.redactStrict(goal) != goal || sensitive.containsMatchIn(goal)
            ) return null
            val plan = LocalScreenAgent.parse(goal) ?: return null
            val first = plan.steps.firstOrNull() ?: return null
            if (first.verb != Verb.OPEN || !appName.matches(first.target) || plan.steps.size < 2) return null
            val steps = plan.steps.mapIndexed { index, step ->
                val target = step.target
                if (SolSensitiveGuard.isFinancePackageOrName(target) || SolSensitiveGuard.isWechatPackageOrName(target) ||
                    instruction.containsMatchIn(target)
                ) return null
                when (step.verb) {
                    Verb.OPEN -> if (index == 0) step else return null
                    Verb.READ -> step
                    // Interactive FIND can scroll. Scheduled checks must stay on this page.
                    Verb.CHECK, Verb.FIND -> if (label.matches(target)) step.copy(verb = Verb.CHECK) else return null
                    else -> return null
                }
            }
            return plan.copy(steps = steps)
        }
    }
}
