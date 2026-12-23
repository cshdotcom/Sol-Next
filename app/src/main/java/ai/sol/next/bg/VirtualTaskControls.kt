// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.core.graph.LiveSteerBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private val standbyInstruction = Regex("""(?:待命|独立虚拟屏|(?:独立)?虚拟屏(?:\s*#?\d+)?\s*待命)[。！!]?""")

internal fun isStandbyInstruction(goal: String): Boolean = standbyInstruction.matches(goal.trim())

internal fun SlotView.hasTaskResult(): Boolean = !humanTakeover && resultSummary.isNotBlank() &&
    status in setOf("done", "error", "incomplete", "cancelled", "idle")

// A frame or progress message is not a change of target. Reusing the same screen for an
// identical instruction, handing it back, or replacing the display is a change of target.
internal fun SlotView.matchesTarget(expected: SlotView): Boolean =
    id == expected.id && displayId == expected.displayId && previewEpoch == expected.previewEpoch &&
        controlEpoch == expected.controlEpoch && humanTakeover == expected.humanTakeover &&
        task == expected.task && status == expected.status

internal fun SlotView.canReceiveTask(expected: SlotView): Boolean =
    matchesTarget(expected) && backendMode == "shell_vd" && displayId > 0 && idleForNewTask()

internal fun SlotView.idleForNewTask(): Boolean =
    !humanTakeover && !taskActive && !isSecureProtected && !waitingForConfirmation &&
        status in setOf("idle", "standby", "done", "error", "incomplete", "cancelled")

internal fun SlotView.blocksAutomaticDispatch(): Boolean =
    taskActive || waitingForConfirmation || status == "running" || status == "paused"

/** Scheduled reads yield to existing jobs. An explicitly delegated CLI dispatch may use another slot. */
internal fun shouldBlockAutomaticDispatch(request: SlotRequestContext?, peerSlots: Sequence<SlotView>): Boolean =
    request?.automatic == true && !request.allowParallel && peerSlots.any { it.blocksAutomaticDispatch() }

internal fun SlotView.canStopTask(expected: SlotView): Boolean =
    matchesTarget(expected) && taskActive && (status == "running" || humanTakeover)

// LiveSteerBus.enqueue trims to 300 characters. Never clear a longer mobile draft.
internal const val MOBILE_GUIDANCE_LIMIT = 300

internal fun SlotView.mobileGuidanceRejection(text: String): String? = when {
    humanTakeover -> "手动接管中，未应用补充"
    waitingForConfirmation -> "正在等待用户确认或回复，未应用补充"
    isSecureProtected || displayId <= 0 || backendMode != "shell_vd" -> "画面受保护或不可用，未应用补充"
    !taskActive || status != "running" -> "任务已变化，未应用补充"
    !acceptsGuidance -> "当前步骤暂不能补充，未应用"
    text.trim().length !in 1..MOBILE_GUIDANCE_LIMIT -> "补充需 1 至 ${MOBILE_GUIDANCE_LIMIT} 字，未应用"
    else -> null
}

/** Local executors do not consume the bus. They treat pending input as a reason
 * to abort, so only advertise and accept corrections while the agent owns it. */
internal class MobileSlotGuidance(private val bus: LiveSteerBus) {
    @Volatile var accepting = false
        private set

    @Synchronized fun setConsumer(active: Boolean) { accepting = active }

    @Synchronized fun offer(text: String): Boolean =
        accepting && text.trim().length in 1..MOBILE_GUIDANCE_LIMIT && bus.enqueue(text) != null
}

/** The input queue is asynchronous. Acceptance alone must never acknowledge a WebView draft. */
internal suspend fun awaitSlotInput(
    enqueue: (run: suspend () -> Unit, dropped: () -> Unit) -> Boolean,
    deliver: () -> Boolean,
): Boolean {
    val receipt = CompletableDeferred<Boolean>()
    try {
        val queued = enqueue({
            if (receipt.isActive) receipt.complete(runCatching(deliver).getOrDefault(false))
        }, { receipt.complete(false) })
        if (!queued) return false
        return withTimeoutOrNull(8_000L) { receipt.await() } ?: false
    } finally {
        receipt.cancel()
    }
}
