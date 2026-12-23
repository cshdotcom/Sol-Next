// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.blocksAutomaticDispatch
import ai.sol.next.bg.canReceiveTask
import ai.sol.next.bg.idleForNewTask

// The phone's overview labels a screen with SlotView.index. Reordering the grid
// or replacing a display must not redirect "屏 3" to a different slot.
private val screenNumber = Regex(
    """(?:(?:(?:virtual\s+)?screen|虚拟屏|屏幕|屏)\s*#?\s*|#\s*|第\s*)?([1-9][0-9]*)(?:\s*号?屏)?""",
    RegexOption.IGNORE_CASE,
)

internal fun mobileScreenId(slots: List<SlotView>, raw: String): String {
    val input = raw.trim()
    if (input.isEmpty() || slots.any { it.id == input }) return input
    val index = screenNumber.matchEntire(input)?.groupValues?.get(1)?.toIntOrNull() ?: return input
    // Keep the request key stable before and after provisioning (e.g. "2" -> "v2").
    return slots.singleOrNull { it.index == index }?.id ?: "v$index"
}

internal fun SlotView.mobileBlocker(): String? = when {
    backendMode != "shell_vd" || displayId <= 0 -> "独立屏未连接"
    isSecureProtected -> "受保护页面"
    humanTakeover || status == "human_takeover" -> "等待用户交回"
    waitingForConfirmation -> "等待用户确认"
    status == "paused" -> "任务暂停中"
    taskActive || status == "running" -> "任务运行中"
    !canReceiveTask(this) -> "屏幕状态变化中"
    else -> null
}

internal sealed interface MobileScreenSelection {
    data object CreateFirst : MobileScreenSelection
    data class CreateNext(val index: Int) : MobileScreenSelection
    data class Use(val slot: SlotView) : MobileScreenSelection
    data class Refused(val reason: String) : MobileScreenSelection
}

internal fun selectMobileScreen(
    slots: List<SlotView>, screen: String, connected: Boolean, nextIndex: Int? = null,
    allowParallel: Boolean = false,
): MobileScreenSelection {
    if (!connected) return MobileScreenSelection.Refused("虚拟屏助手未连接，请在「权限与连接」中恢复连接。")
    if (screen.isBlank() && slots.isEmpty()) return MobileScreenSelection.CreateFirst

    fun options() = slots.joinToString("、") { "${it.id}（屏 ${it.index}，${it.mobileBlocker() ?: "空闲"}）" }
    if (screen.isBlank() && !allowParallel && slots.any { it.blocksAutomaticDispatch() })
        return MobileScreenSelection.Refused("已有虚拟屏任务正在进行。请等待任务回执后再自动派发。${options()}。")
    if (screen.isNotBlank()) {
        val selected = slots.singleOrNull { it.id == screen }
        if (selected == null) {
            if (nextIndex != null && screen == "v$nextIndex" && slots.none { it.index == nextIndex }) {
                return MobileScreenSelection.CreateNext(nextIndex)
            }
            val available = if (slots.isEmpty()) "当前没有独立屏，省略 screen 可创建第一块。" else "当前有${options()}。"
            val next = nextIndex?.let { "next_screen=$it，可省略 screen 自动创建，或仅指定该编号。" }.orEmpty()
            return MobileScreenSelection.Refused("指定屏不存在。$available$next 请告知用户，不要改用其他屏或系统命令。")
        }
        val reason = selected.mobileBlocker()
        if (reason != null) return MobileScreenSelection.Refused("指定屏 ${selected.id} 暂不可用，$reason。当前有${options()}。")
        return MobileScreenSelection.Use(selected)
    }

    val usable = slots.filter { it.mobileBlocker() == null }
    if (usable.isEmpty()) {
        if (nextIndex != null && slots.none { it.index == nextIndex })
            return MobileScreenSelection.CreateNext(nextIndex)
        return MobileScreenSelection.Refused("当前没有可用独立屏。${options()}。")
    }

    // Prefer a spare surface over replacing a task's visible result. Snapshot
    // order and Android display IDs may change while a request is in flight.
    return MobileScreenSelection.Use(usable.minWith(screenPreference))
}

private val screenPreference = compareBy<SlotView> { it.status != "idle" && it.status != "standby" }
    .thenBy { it.index }.thenBy { it.id }

/** Restore at most one previous display on a new request, even with the task card closed. */
internal suspend fun selectMobileScreenForTask(
    slots: List<SlotView>, screen: String, connected: Boolean, nextIndex: Int? = null,
    allowParallel: Boolean = false,
    restore: suspend (SlotView) -> List<SlotView>?,
): MobileScreenSelection {
    val pick = selectMobileScreen(slots, screen, connected, nextIndex, allowParallel)
    if (!connected || (!allowParallel && screen.isBlank() && slots.any { it.blocksAutomaticDispatch() }) ||
        (pick !is MobileScreenSelection.Refused &&
            !(screen.isBlank() && pick is MobileScreenSelection.CreateNext))) return pick
    val lost = slots.filter {
        (screen.isBlank() || it.id == screen) && it.previewEpoch > 0 &&
            it.displayId <= 0 && it.backendMode == "worker_screen" && it.idleForNewTask()
    }.minWithOrNull(screenPreference) ?: return pick
    val changed = MobileScreenSelection.Refused("独立屏未恢复或任务已变化，未执行。请核对原屏。")
    val now = restore(lost) ?: return changed
    val ready = now.singleOrNull { it.id == lost.id } ?: return changed
    if (ready.previewEpoch <= lost.previewEpoch || ready.controlEpoch != lost.controlEpoch ||
        ready.status != lost.status || ready.task != lost.task || ready.mobileBlocker() != null) return changed
    if (!allowParallel && screen.isBlank() && now.any { it.blocksAutomaticDispatch() }) return changed
    return MobileScreenSelection.Use(ready)
}
