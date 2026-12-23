// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.matchesTarget

internal enum class MobileTaskTextControl { PAUSE, STOP }

// Only a committed task-card message may be a shortcut. Keep quotes, question marks,
// Markdown and compound instructions intact. A manual editor always sends literal text.
internal fun CodexScreenRequest.textControl(targetToken: String, manual: Boolean): MobileTaskTextControl? {
    if (manual || targetToken.isBlank() || target != targetToken) return null
    val raw = text.trim()
    if (raw.length !in 1..32) return null
    val command = if (raw.last() in "。！!.") raw.dropLast(1) else raw
    return when (command.lowercase()) {
        "暂停", "先暂停", "暂停一下", "暂停任务", "暂停当前任务", "暂停执行", "立即暂停",
        "pause", "pause task", "pause current task" -> MobileTaskTextControl.PAUSE
        "停止", "停止任务", "停止当前任务", "立即停止", "停止执行", "结束任务", "结束当前任务",
        "取消任务", "取消当前任务", "stop", "stop task", "stop current task", "cancel task" -> MobileTaskTextControl.STOP
        else -> null
    }
}

/** Recheck the captured editor and slot after waiting for the capability. The pool
 * validates that same capability and expected slot atomically with the mutation. */
internal fun CodexScreenRequest.canControlTask(
    targetToken: String, selected: String?, expected: SlotView?, current: SlotView?,
): Boolean = targetToken.isNotBlank() && target == targetToken && expected != null &&
    selected == expected.id && expected.status == "running" && expected.taskActive && !expected.humanTakeover &&
    !expected.isSecureProtected && !expected.waitingForConfirmation &&
    current != null && current.matchesTarget(expected) && current.taskActive &&
    current.backendMode == "shell_vd" && current.displayId > 0 &&
    !current.isSecureProtected && !current.waitingForConfirmation
