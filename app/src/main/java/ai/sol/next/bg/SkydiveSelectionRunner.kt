// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SkydiveListSelection.Receipt
import ai.sol.next.bg.SkydiveListSelection.Step
import ai.sol.next.bg.SkydiveVirtualCore.ToolResult
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.ViewConfiguration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** A single live, turn-owned selection. No file I/O, submit, commit button, or input replay. */
internal class SkydiveSelectionRunner(
    private val core: SkydiveVirtualCore, private val app: SolNextApp, private val slot: String,
    private val vd: SolVirtualDisplay, private val feed: VirtualScreenFeed, private val ticket: Long,
    private val pkg: String,
) {
    private val display = vd.displayId
    private val w = vd.inputWidth
    private val h = vd.inputHeight
    private val verbose = Log.isLoggable("SolSelection", Log.VERBOSE)
    private fun now() = SystemClock.uptimeMillis()
    private fun fresh() = core.readScreenTree(vd, recordState = false, refreshNodes = true, sequenceRead = true)
    private fun tap(hit: UiItem, valid: () -> Boolean) = vd.cliTapInside(hit.nx, hit.ny, true, w, h,
        SolTapSnap.Box(hit.leftPx, hit.topPx, hit.rightPx, hit.bottomPx), valid)

    suspend fun execute(plan: SkydiveListSelection): ToolResult {
        val context = currentCoroutineContext()
        val end = now() + 240_000L
        val window = core.quickWindowSig(display)
        var selected = 0
        var scrolls = 0
        var attempts = 0
        val surface = app.getSystemService(DisplayManager::class.java)?.getDisplay(display)
        val config = ViewConfiguration.get(surface?.let { app.createDisplayContext(it) } ?: app)
        val slop = config.scaledDoubleTapSlop
        var nextNear = 0L
        val hold = maxOf(620L, ViewConfiguration.getLongPressTimeout().toLong() + 120L)
        fun pause(why: String) = ToolResult(false, "已核对选中 $selected/${plan.count} 个文件。$why，已停止，未提交。")
        fun active() = context.isActive && now() < end && display > 0 && vd.displayId == display &&
            vd.inputWidth == w && vd.inputHeight == h && feed.valid(ticket, now()) &&
            app.vscreenPool.ownsSkydiveDisplay(slot, vd) && !app.vscreenPool.isSlotHumanTakeover(slot) &&
            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE && !vd.isSecureProtected &&
            core.quickWindowSig(display) == window && vd.topPackage().trim() == pkg
        if (hold > 1200L || !active() || !vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE))
            return pause("触控环境不可用")

        // Only the named folder may precede selection. Preserve the current view mode.
        var entered = false
        var until = now() + 1750
        var session: SkydiveListSelection.Session? = null
        var last = fresh()
        while (active() && now() < until) {
            // During a directory transition the new root may not be attached yet.
            // Wait only for fresh evidence. Never repeat the folder action.
            if (window.isBlank() && last.shellWindowId == null) {
                delay(20)
                last = fresh()
                continue
            }
            session = plan.start(last, pkg)
            if (session != null) {
                // Loading and layout can overlap. Bind only after two complete copies.
                val initial = session.next(last)
                delay(24)
                val next = fresh()
                if (initial !is Step.Stop && session.next(next) == initial && active()) {
                    last = next
                    break
                }
                session = null
                last = next
                continue
            }
            val option = if (!entered) plan.folderTarget(last, pkg) else null
            if (option != null) {
                // Do not reuse the pre-animation hit location or an old window.
                delay(42)
                val sent = vd.withSkydiveInputFocus {
                    val check = fresh()
                    val live = plan.folderTarget(check, pkg)
                    if (live != option || check.shellWindowId != last.shellWindowId || !active()) null
                    else tap(live, ::active)
                }
                // Only a failed comparison before dispatch may be sampled again.
                if (sent == null) {
                    last = fresh()
                    continue
                }
                if (sent != CliSingleInput.ACCEPTED) return pause("无法确认目录或视图")
                entered = true
                until = now() + 1950
                delay(140)
            } else delay(25)
            last = fresh()
        }
        val work = session ?: return pause("没有确认指定目录中的可选文件列表")
        // The fresh receipt for one operation can authorize its successor while we
        // still hold the input lock. There is never more than one outstanding gesture.
        // Waits release focus. Any delay forces another preflight under the lock.
        var pending: Step? = null
        var epoch = Long.MAX_VALUE
        var deadline = 0L
        while (active()) {
            val prior = pending
            if (prior != null) {
                if (now() >= deadline) return pause("未确认本次操作结果")
                if (vd.frameEpoch <= epoch) vd.requestImmediateFrameAndAwait(35)
                if (vd.frameEpoch <= epoch) { delay(6); continue }
            }
            var sleep = 0L
            val terminal = vd.withSkydiveInputFocus {
                val check = fresh()
                if (!active()) return@withSkydiveInputFocus pause("应用或窗口发生变化")
                if (prior != null) {
                    if (now() >= deadline) return@withSkydiveInputFocus pause("未确认本次操作结果")
                    if (check.items.isEmpty() && check.shellWindowId == null &&
                        (check.pkg.isEmpty() || check.pkg == pkg)) {
                        sleep = 12L
                        return@withSkydiveInputFocus null
                    }
                    when (work.accept(last, check)) {
                        Receipt.WAIT -> {
                            sleep = if (prior == Step.Scroll) 18L else 8L
                            return@withSkydiveInputFocus null
                        }
                        Receipt.STOP -> return@withSkydiveInputFocus pause("当前选择或列表变化与预期不符")
                        Receipt.COMMITTED -> {
                            pending = null
                            selected = work.verified
                            if (verbose) Log.v("SolSelection", "display=$display action=$attempts selected=$selected scrolls=$scrolls time=${now()}")
                        }
                    }
                }
                val proposal = work.next(check)
                val path = when (proposal) {
                    Step.Done -> {
                        if (work.next(fresh()) != Step.Done || !active())
                            return@withSkydiveInputFocus pause("最终选择状态有变化")
                        return@withSkydiveInputFocus ToolResult(true, "已按当前顺序选中并核对 $selected 个文件，未提交。")
                    }
                    is Step.Stop -> return@withSkydiveInputFocus pause(proposal.reason)
                    Step.Scroll -> work.scrollPath(check) ?: return@withSkydiveInputFocus pause("没有安全的滑动起点")
                    is Step.Tap -> null
                }
                val near = if (path != null) work.nearLastTap(path[0], path[1], slop)
                    else proposal is Step.Tap && work.nearLastTap(proposal.item.nx, proposal.item.ny, slop)
                if (near && now() < nextNear) {
                    sleep = nextNear - now()
                    return@withSkydiveInputFocus null
                }
                if (!active() || !feed.nextStep(ticket, now())) return@withSkydiveInputFocus pause("操作已中断")
                last = check
                epoch = vd.frameEpoch
                attempts++
                val sent = when {
                    proposal is Step.Tap -> {
                        val hit = proposal.item
                        if (!proposal.longPress) tap(hit, ::active)
                        else vd.selectionGesture(intArrayOf(hit.nx, hit.ny, hit.nx, hit.ny), w, h, hold, ::active)
                    }
                    path != null -> {
                        if (++scrolls > 240) return@withSkydiveInputFocus pause("滚动次数已达上限")
                        vd.selectionGesture(path, w, h, 0L, ::active)
                    }
                    else -> CliSingleInput.BLOCKED
                }
                if (sent != CliSingleInput.ACCEPTED) return@withSkydiveInputFocus pause("无法核实触控投递")
                if (proposal is Step.Tap) nextNear = now() + ViewConfiguration.getDoubleTapTimeout() + 4L
                deadline = now() + 1400
                pending = proposal
                if (proposal == Step.Scroll) sleep = 16L
                null
            }
            if (terminal != null) return terminal
            if (sleep > 0) delay(sleep)
        }
        return pause("操作已中断")
    }
}
