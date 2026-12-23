// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*

/** The calling CLI supplies checkpoints with its first tool call. They select evidence
 * from the original goal, never extra actions or assertions that a step has succeeded. */
internal class CliScreenPlan private constructor(val briefing: String) {
    companion object {
        private const val MAX_STEPS = 8
        private const val MAX_CHARS = 96

        /** Preserve CLI checkpoints verbatim. Task guidance supplies no additional milestones. */
        fun forDispatch(goal: String, plan: CliScreenPlan?): CliScreenPlan? {
            val guidance = MobileQqLevel.briefing(goal) ?: return plan
            if (plan == null) return CliScreenPlan(guidance)
            if (plan.briefing.endsWith(guidance)) return plan
            return CliScreenPlan("${plan.briefing}\n$guidance")
        }

        fun schema() = buildJsonObject {
            put("type", "array")
            put("minItems", 2)
            put("maxItems", MAX_STEPS)
            put("items", buildJsonObject {
                put("type", "string")
                put("minLength", 2)
                put("maxLength", MAX_CHARS)
            })
            put("description", "Only for multi-step goals. Select 2-8 short, ordered, verbatim clauses of the goal to verify separately. Never add steps or rewrite them. Omit for a single action.")
        }

        fun parse(goal: String, value: JsonElement?): CliScreenPlan? {
            val entries = value as? JsonArray ?: return null
            if (entries.size !in 2..MAX_STEPS) return null
            var offset = 0
            // A substring such as “付款” inside “不要付款” is never an execution criterion.
            fun boundary(at: Int, direction: Int): Boolean {
                var i = at
                while (i in goal.indices && (goal[i] == ' ' || goal[i] == '\t')) i += direction
                return i !in goal.indices || goal[i] in "，。；、！？,;.!?\r\n"
            }
            val steps = entries.map { element ->
                val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
                if (text.length !in 2..MAX_CHARS || text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
                val at = goal.indexOf(text, offset)
                if (at < 0 || !boundary(at - 1, -1) || !boundary(at + text.length, 1)) return null
                offset = at + text.length
                text
            }
            return CliScreenPlan(buildString {
                appendLine("【CLI 分步核验】按原目标顺序核对以下未验证事项。保留原文全部限制，不能把计划当作结果。")
                steps.forEachIndexed { i, text -> appendLine("${i+1}. 核对「$text」") }
                append("仅以本屏最新证据确认。已完成的步骤不重复，缺项或结果不明须如实返回。")
            })
        }
    }
}
