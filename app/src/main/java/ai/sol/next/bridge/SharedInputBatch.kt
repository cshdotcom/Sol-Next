// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SharedScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** A batch may only act on the frame the caller saw. A replacement is for the next decision. */
internal object SharedInputBatch {
    const val MAX_AGE_MS = 30_000L

    class Result(val screen: SharedScreen, val stopped: Boolean, val report: String)

    private fun confirmedDrift(before: SharedScreen, after: SharedScreen): Boolean =
        after.frameEpoch > before.frameEpoch && after.capturedAtUptimeMs > before.capturedAtUptimeMs &&
            after.rotation == before.rotation &&
            after.width == before.width && after.height == before.height &&
            after.sourceWidth == before.sourceWidth && after.sourceHeight == before.sourceHeight &&
            after.inputWidth == before.inputWidth && after.inputHeight == before.inputHeight &&
            after.visualSignature != before.visualSignature

    suspend fun run(
        actions: List<SharedScreenAction>,
        frame: SharedScreen?,
        now: () -> Long,
        active: () -> Boolean,
        usable: (SharedScreen) -> Boolean,
        read: suspend () -> SharedScreen,
        dispatch: suspend (SharedScreenAction, SharedScreen) -> Boolean,
    ): Result {
        val total = actions.count { it.action != "wait" && it.action != "screenshot" }
        var sent = 0
        fun stopped() = "共享状态已变化，已派发 $sent 项输入。请核对进度，勿重放。"
        suspend fun checkedRead(): SharedScreen = try {
            read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error("无法安全回读画面，已派发 $sent 项输入。请核对进度，勿重放。")
        }
        for ((index, action) in actions.withIndex()) {
            check(active()) { stopped() }
            when (action.action) {
                "wait" -> delay(action.durationMs.coerceIn(0L, SharedScreenAction.MAX_WAIT_MS))
                "screenshot" -> Unit
                else -> {
                    checkNotNull(frame) { "未执行输入，请重新观察。" }
                    fun freshFrame() = now() - frame.capturedAtUptimeMs in 0L..MAX_AGE_MS
                    check(freshFrame()) { stopped() }
                    if (!usable(frame)) {
                        // A rejected gate is not evidence of drift. Require a fresh, independently
                        // protected read on the same lease. Never recover a failed dispatch here.
                        check(active() && freshFrame()) { stopped() }
                        val fresh = checkedRead()
                        check(active() && confirmedDrift(frame, fresh)) { stopped() }
                        return Result(fresh, true,
                            "status=screen_changed dispatched=$sent skipped=${total - sent} verified=false\n" +
                                "画面已变化，已停止本批。根据新画面判断下一步，勿重放已派发的输入。\n")
                    }
                    // Recheck after the potentially slow safety/viewport probe, including
                    // the first action and every action following a wait or long gesture.
                    check(active() && freshFrame()) { stopped() }
                    val accepted = try {
                        dispatch(action, frame)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    check(accepted) {
                        "第 ${index + 1} 步的派发结果未知，此前已派发 $sent 项输入。请核对进度，勿重放。"
                    }
                    sent++
                }
            }
        }
        check(active()) { stopped() }
        val after = checkedRead()
        check(active()) { stopped() }
        if (sent == 0 || frame == null) return Result(after, false, "")
        val ui = frame.nodes != after.nodes
        val visual = frame.visualSignature != after.visualSignature
        val hint = if (ui || visual) "请核对目标状态，画面变化不代表任务完成。"
            else "暂未观察到变化。请先等待或观察，勿重复输入。"
        return Result(after, false,
            "status=dispatched dispatched=$sent ui_changed=$ui visual_changed=$visual verified=false\n$hint\n")
    }
}
