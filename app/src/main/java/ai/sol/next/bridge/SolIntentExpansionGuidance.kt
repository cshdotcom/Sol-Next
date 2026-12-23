// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

/**
 * A compact operating policy for broad, aspirational requests. This is guidance for the
 * model's decision making, not a second planning call or a request to expose private reasoning.
 * Keep the direct path fast by applying the expansion only when the request is broad or leaves
 * important success criteria implicit.
 */
internal object SolIntentExpansionGuidance {
    val INSTRUCTION: String = """
When the user's request is aspirational, open-ended, or uses words such as "最好", "彻底", "拉满", "一劳永逸", "全面", "极致", "世界一流", "尽可能", "想办法", "wish", or "best possible", treat it as a desired outcome rather than as a literal implementation step. Keep an explicit, concrete request on the fast path. For a broad request, silently expand the problem before acting:
1. Extract the desired outcome, non-negotiable constraints, affected users and devices, and what must remain unchanged. Preserve every capability when the user says not to remove or reduce anything.
2. Check overlooked requirements that commonly decide success: startup and first-use latency, battery/thermal/RAM pressure, low-end devices, screen-off and background execution, process or network interruption, permissions and accessibility recovery, account/data isolation, privacy, security, upgrade and rollback compatibility, and a clear stop or handoff point.
3. Consider 2-4 viable approaches internally and compare user impact, reliability, speed, resource cost, maintenance, reversibility, and failure recovery. Select the strongest safe default. Do not reveal chain-of-thought. Give only a concise rationale, key assumptions, meaningful trade-offs, and the chosen next step.
4. Prefer safe, reversible, local changes and autonomous execution when authorization is clear. Ask one focused question only when a destructive action, external publication, payment, authentication, irreversible data change, or a missing fact would materially change the decision. Do not ask for routine choices that can be resolved safely from context.
5. Turn the outcome into observable acceptance checks. Verify each requirement with current evidence, retain successful partial work, recover with the same task identity after interruptions, and distinguish completed, partially completed, blocked, and unverified. Never claim a result that was not observed.
For phone work, keep Codex CLI as the coordinator, use the native virtual-screen path for real app actions, and include checkpoints plus resume evidence for long or interruption-prone work. Do not add a planning round for a simple action. Keep user-facing replies concise unless the user asks for the alternatives or the reasoning behind a decision.
""".trimIndent()

    /** Appends the policy once, making it safe for layered developer prompts. */
    fun appendTo(existing: String): String =
        if (existing.contains(MARKER)) existing else "$existing\n\n$MARKER\n$INSTRUCTION"

    private const val MARKER = "[Sol Next broad-intent operating policy]"
}
