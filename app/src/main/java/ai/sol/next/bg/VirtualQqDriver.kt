// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.ClickOriginProof
import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.currentCoroutineContext

/** A single dispatch. Implement only the phone operations used by the level page.
 * Other operations use the unsupported defaults, never the unscoped driver. */
internal class VirtualQqDriver(
    private val io: OsDriverPort,
    private val evidence: VirtualQqEvidence,
    private val owns: () -> Boolean,
) : OsDriverPort, SolGroundedAgent.ScopedTools {
    override val allowedTools = setOf("ui_click","ui_scroll","ui_navigate","ui_inspect","ask_user","task_finish")
    private fun stopped() = GroundedActionResult(false,"请先读取当前 QQ 画面，按编号选择允许的入口或任务。未执行点击。","qq_scope")
    private fun accept(frame: UiSnapshot?): UiSnapshot? =
        if (owns() && frame != null) evidence.scopedFrame(frame) else null
    fun resetEvidence() = evidence.resetEvidence()
    fun restrict(goal: String) = evidence.restrict(goal)
    fun canClick(frame: UiSnapshot, id: Int) = owns() && evidence.canClick(frame,id)
    fun canContinueReadOnlyScan(frame: UiSnapshot) = owns() && evidence.canContinueReadOnlyScan(frame)
    fun rowHint(frame: UiSnapshot) = if (owns()) evidence.rowHint(frame) else ""
    override fun isConnected() = io.isConnected() && owns()
    override fun isBackgroundDisplayActive() = true
    override fun isZeroAnimationActive() = io.isZeroAnimationActive()
    override fun currentForegroundPackage() = if (owns()) VirtualQqEvidence.PKG else ""
    override fun currentFrameSignature() = if (owns()) io.currentFrameSignature() else ""
    override fun readUiGraphSummary() = "" // Never read across the dedicated screen.
    override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean) =
        captureGroundedSnapshot(includeAnnotatedImage,includeAnnotatedImage)
    override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot? {
        evidence.invalidate()
        return if (owns()) accept(io.captureGroundedSnapshot(includeAnnotatedImage,false)) else null
    }
    override suspend fun captureControlPage(): UiSnapshot? {
        evidence.invalidate()
        return if (owns()) accept(io.captureControlPage()) else null
    }
    override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?,
        longPress: Boolean, longPressDurationMs: Long): GroundedActionResult {
        val proof = currentCoroutineContext()[ClickOriginProof] ?: return stopped()
        if (longPress || id == null || text != null || xNorm != null || yNorm != null || !owns() ||
            !evidence.allowClick(id, proof) || !owns()) return stopped()
        // A free-form label or point could otherwise cause fallback to a different control.
        return io.groundedClick(id, null, null, null, false, longPressDurationMs)
    }
    override suspend fun groundedScroll(direction: String, id: Int?, findText: String?, maxPages: Int): GroundedActionResult {
        if (!owns() || !findText.isNullOrBlank() || direction !in listOf("up","down") ||
            !evidence.allowMove("scroll",id,currentCoroutineContext()[ClickOriginProof])) return stopped()
        var moved = false
        try {
            if (!owns()) return stopped()
            val result = io.groundedScroll(direction,id,null,1)
            moved = result.ok && result.scrollState != "AT_EDGE" && owns()
            return result
        } finally {
            if (!moved) evidence.cancelScroll()
        }
    }
    override suspend fun groundedNavigate(action: String) = groundedNavigate(action, 650L)
    override suspend fun groundedNavigate(action: String,durationMs: Long): GroundedActionResult {
        if (!owns() || action !in listOf("back","wait") ||
            !evidence.allowMove(action,null,currentCoroutineContext()[ClickOriginProof]) || !owns()) return stopped()
        return io.groundedNavigate(action,durationMs)
    }
    override suspend fun requestUserConfirmation(title: String, detail: String) =
        owns() && io.requestUserConfirmation(title,detail)
    override suspend fun awaitForegroundChange(timeoutMs: Long) = io.awaitForegroundChange(timeoutMs)
    override suspend fun globalAction(action: String) = groundedNavigate(action).summary
    override suspend fun tap(xNorm: Int,yNorm: Int) = "执行失败：请按本屏控件编号点击。"
    override suspend fun swipe(x1: Int,y1: Int,x2: Int,y2: Int,durationMs: Long) = "执行失败：请用 ui_scroll 翻页。"
    override suspend fun openApp(query: String) = "执行失败：请留在当前 QQ 屏幕。"

    suspend fun finish(): VirtualQqEvidence.Verdict {
        evidence.invalidate()
        if (!owns()) return VirtualQqEvidence.Verdict(false, VirtualQqEvidence.LOST)
        val native = io.captureControlPage()
        if (!owns() || !evidence.matches(native)) return VirtualQqEvidence.Verdict(false,VirtualQqEvidence.LOST)
        val proof = evidence.verdict(native,true)
        if (!owns()) return VirtualQqEvidence.Verdict(false, VirtualQqEvidence.LOST)
        if (proof.verified || proof.summary == VirtualQqEvidence.LOST || !evidence.needsVisualProof()) return proof
        // Hybrid QQ pages sometimes expose only a WebView. Read fresh OCR once, never send an image.
        val visual = io.captureGroundedSnapshot(true,false)
        return evidence.verdict(visual,owns())
    }
}
