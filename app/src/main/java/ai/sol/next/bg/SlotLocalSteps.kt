// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.LocalScreenAgent.Outcome
import ai.sol.next.core.agent.LocalScreenAgent.Plan
import ai.sol.next.core.agent.LocalScreenAgent.Verb
import ai.sol.next.core.agent.SolSensitiveGuard

/** Explicit commands on a single owned virtual display. Launch and direct search have dedicated verifiers. */
internal object SlotLocalSteps {
    // Recognize the same leading scope as VirtualAppRequest, only after the pool has
    // selected a virtual display. A main-screen executor must never strip this scope.
    private val scope = Regex(
        """^(?:请你?|麻烦你?|你|please\s+)?\s*(?:帮我|帮忙|给我|替我)?\s*(?:先\s*)?(?:在(?:手机|虚拟屏)(?:里|上|中)?\s*)?""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(goal: String): Plan? {
        val original = goal.trim()
        if (original.length > 512) return null
        val command = scope.replaceFirst(original, "")
        val plan = LocalScreenAgent.parse(command) ?: return null
        return if (command == original) plan else plan.copy(goal = original)
    }

    fun sequence(goal: String): List<Plan>? {
        val original = goal.trim()
        if (original.length > 512) return null
        val command = scope.replaceFirst(original, "")
        return LocalScreenAgent.sequence(command)
    }

    /** Only a complete SEARCH or OPEN + SEARCH can use the dedicated search executor. */
    fun searchOnly(plan: Plan?): String? = plan?.directQuery
        ?: plan?.steps?.singleOrNull()?.takeIf { it.verb == Verb.SEARCH }?.target

    fun eligible(plan: Plan?): Boolean {
        return plan != null && plan.steps.any { it.verb != Verb.OPEN } && searchOnly(plan) == null
    }

    suspend fun runSeries(
        parts: List<Plan>,
        initialPackage: String,
        display: Int,
        resolve: (String) -> String?,
        policy: SolSensitiveGuard.SensitivePolicy,
        gate: suspend () -> Boolean,
        progress: (String) -> Unit,
        activate: suspend (String, String) -> Boolean,
        execute: suspend (Plan, String, (String) -> Unit) -> Outcome?,
    ): Outcome {
        fun rejected() = Outcome(false, "未能确认连续任务的应用或虚拟屏，已停止后续操作。", 0, display)
        if (display <= 0 || initialPackage.isBlank()) return rejected()
        // Resolve the entire series before touching another app. The pool has already
        // launched the first app. Never launch it a second time or fall back to display 0.
        return LocalScreenAgent.runSequence(parts, resolve, policy, gate, progress) { part, expected, previous, step ->
            if (previous == null) {
                if (initialPackage != expected) return@runSequence null
            } else if (previous != display || !gate() || !activate(part.steps.first().target, expected)) {
                return@runSequence null
            }
            if (!gate()) return@runSequence null
            execute(part, expected, step)?.takeIf {
                it.displayId == display && (it.packageName.isBlank() || it.packageName == expected)
            }
        } ?: rejected()
    }
}
