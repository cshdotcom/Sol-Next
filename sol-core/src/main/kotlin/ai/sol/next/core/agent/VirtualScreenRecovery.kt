// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** SolMeshClient already retries transport errors and walks the configured routes.
 * At the agent layer only a different configured model can add a new recovery path. */
internal class VirtualModelAttempts(primary: String, backup: String) {
    var candidate = primary
        private set
    private val alternate = backup.trim().takeIf { it.isNotBlank() && !it.equals(primary.trim(), true) }

    fun switchAfter(error: Throwable, streamed: Boolean): Boolean {
        if (streamed || alternate == null || candidate == alternate || !SolMeshClient.isTransientFailure(error)) {
            return false
        }
        candidate = alternate
        return true
    }
}

/** Called only for a rejected action on a virtual display. No OS operation is
 * retried here. Observe the actual page before spending another model round. */
internal class VirtualScreenRecovery(goal: String = "", multiStep: Boolean = false) {
    val reasoning = VirtualTaskReasoning(goal, multiStep)
    val unchangedTarget: Boolean get() = repeats > 0
    data class Result(val frame: UiSnapshot?, val failure: String? = null)

    var rejectedTarget: String? = null
    var failure: String? = null
    private var lastTarget: String? = null
    private var lastMilestone = -1
    private var lastPage = 0
    private var repeats = 0

    fun reset() {
        rejectedTarget = null
        failure = null
        lastTarget = null
        repeats = 0
    }

    suspend fun observe(
        target: String?,
        before: UiSnapshot?,
        milestone: Int,
        loading: (UiSnapshot) -> Boolean,
        capture: suspend () -> UiSnapshot?,
    ): Result? {
        if (target == null || before == null || before.displayId <= 0 || before.isGameOrCanvas) {
            reset()
            return null
        }
        val fresh = try {
            capture()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (fresh == null || fresh.displayId != before.displayId || fresh.mode != before.mode) {
            reset()
            return Result(null, "无法重新核对原虚拟屏，已停止操作。请检查连接和当前页面。")
        }
        // A fresh capture can reveal delayed navigation or new data in the same list.
        // Never count normal paging, animations, a loader or another milestone as a repeat.
        if (fresh.isGameOrCanvas || before.hasContinuousFrameFlux || fresh.hasContinuousFrameFlux ||
            loading(before) || loading(fresh) || !ObservedTarget.stillSame(before, fresh) ||
            before.frameDHash != fresh.frameDHash || before.ocrSummary != fresh.ocrSummary ||
            before.elements != fresh.elements || before.focusedInput != fresh.focusedInput) {
            reset()
            return Result(fresh)
        }
        val page = listOf(fresh.displayId, fresh.mode, fresh.pkg, fresh.activity, fresh.widthPx, fresh.heightPx,
            fresh.structuralHash, fresh.frameDHash, fresh.ocrSummary, fresh.elements, fresh.focusedInput).hashCode()
        repeats = if (lastTarget == target && lastMilestone == milestone && lastPage == page) repeats + 1 else 1
        lastTarget = target
        lastMilestone = milestone
        lastPage = page
        return if (repeats >= 3) {
            Result(fresh, "多次核对虚拟屏后，仍无法确认操作目标。已拦截重复操作，请核对页面或接管后继续。")
        } else Result(fresh)
    }
}
