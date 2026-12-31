// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.core.v2.ApprovalView
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.superapp.SolScreenTakeoverEngine
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

internal fun PoolSnapshot.blocksPhoneControl() = activeCount > 0 ||
    slots.any { it.taskActive || it.humanTakeover || it.status == "running" }

// An allocated, idle virtual display can stay warm after a task. Only its
// running work or a human handoff competes with the physical screen lease.
internal fun phoneControlBusy(live:Boolean, pending:Boolean, paused:Boolean, manual:Boolean) =
    live || pending || paused || manual

/** The engine detects mid-plan corrections by list growth. Never evict or reuse prior entries. */
internal class MobileScreenDirections {
    @Volatile private var messages = emptyList<String>()
    @Synchronized fun append(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || messages.size >= 64 || clean.length + messages.sumOf { it.length } > 12_000) return false
        messages = messages + clean
        return true
    }
    fun snapshot(): List<String> = messages
}

internal fun mobileControlResult(status: String, text: String?): String {
    val report = text?.trim().orEmpty()
    if (status == "cancelled") return "已停止接管，屏幕已交还给你。"
    if (report.isEmpty()) return "屏幕已交还，未收到可核验的执行结果。"
    return when (status) {
        "done", "need_user" -> report
        "incomplete" -> "任务尚未完成。\n$report"
        else -> "未能确认任务完成。\n$report"
    }
}

/** Only invoked after a separate user confirmation in the physical-screen overlay.
 * Never enter the shared session router: it can replace a user turn or select a virtual display. */
internal class MobileScreenControl(private val app: SolNextApp) {
    private val busy = MutableStateFlow(false)
    val active: StateFlow<Boolean> = busy.asStateFlow()
    private val current = AtomicReference<Run?>(null)

    suspend fun execute(goal: String, freefallTarget: String? = null): String = supervisorScope {
        val command = goal.trim()
        if (command.isEmpty()) return@supervisorScope "请输入要在当前屏幕执行的操作。"
        val run = Run(freefallTarget)
        if (!current.compareAndSet(null, run)) return@supervisorScope "当前屏幕已有接管任务，请补充指令或先接回。"
        val worker = async(Dispatchers.IO, start = CoroutineStart.LAZY) { run.execute(this, command) }
        run.worker = worker
        busy.value = true
        try {
            worker.await()
        } catch (cancelled: CancellationException) {
            // The native handback button cancels only the owned child. Parent cancellation
            // (overlay dismissed, session ended) must still propagate to the caller.
            currentCoroutineContext().ensureActive()
            run.interruption.get() ?: mobileControlResult("cancelled", null)
        } catch (_: Exception) {
            "接管已中断，未能确认操作结果。请检查当前屏幕。"
        } finally {
            run.stop()
            busy.value = false
            current.compareAndSet(run, null)
        }
    }

    fun steer(text: String): Boolean = current.get()?.steer(text) == true
    fun stop() { current.get()?.stop() }

    private inner class Run(override val freefallTarget: String?) : SolScreenTakeoverEngine.ExclusiveController {
        @Volatile var worker: Job? = null
        private val stopped = AtomicBoolean()
        private val id = AtomicLong()
        private val frontendId = "takeover_" + UUID.randomUUID()
        private val directions = MobileScreenDirections()
        private val result = AtomicReference<String?>(null)
        val interruption = AtomicReference<String?>(null)
        private var resume: (suspend (Boolean) -> Unit)? = null
        private var approval: Job? = null
        private lateinit var scope: CoroutineScope
        private lateinit var service: SolOsAccessibilityService
        private lateinit var initialPackage: String

        private fun ownsScreen(): Boolean = !stopped.get() && worker?.isActive == true &&
            current.get() === this && id.get() > 0L && app.screenTakeover.currentTakeoverRunId() == id.get()

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            val owned = id.get()
            if (owned > 0L) app.screenTakeover.handbackToUser(onlyRunId = owned)
            worker?.cancel()
        }

        fun steer(text: String): Boolean = ownsScreen() && result.get() == null && directions.append(text)

        private fun occupied() = phoneControlBusy(
            app.session.liveTurn.value?.active == true, app.session.pendingConfirmation.value != null,
            app.session.paused.value, app.session.humanTakeover.value,
        ) || app.vscreenPool.snapshot.value.blocksPhoneControl()

        override fun claimed(runId: Long): Boolean {
            if (!id.compareAndSet(0L, runId)) return false
            return ownsScreen() && !occupied() && SolOsAccessibilityService.instance === service &&
                service.foregroundPackageOnDefaultDisplay() == initialPackage
        }

        suspend fun execute(owner: CoroutineScope, goal: String): String {
            scope = owner
            if (stopped.get()) return mobileControlResult("cancelled", null)
            val account = app.auth.account.value ?: return "请先登录 codex go。"
            service = SolOsAccessibilityService.instance ?: return "请先开启无障碍辅助服务。"
            if (occupied() || app.screenTakeover.currentTakeoverRunId() != 0L) {
                return "已有任务或虚拟屏正在使用，未接管当前屏幕。"
            }
            initialPackage = service.foregroundPackageOnDefaultDisplay().orEmpty()
            if (freefallTarget!=null && (freefallTarget!=initialPackage ||
                !ai.sol.next.freefall.FreefallBoundary.validTarget(initialPackage,app.packageName))) {
                return "目标应用已变化，未操作屏幕。"
            }
            if (initialPackage.isBlank() || initialPackage == app.packageName || initialPackage == "com.android.systemui") {
                return "请先打开要操作的应用，再确认接管当前屏幕。"
            }
            val watcher = owner.launch(start = CoroutineStart.UNDISPATCHED) {
                combine(
                    combine(app.session.liveTurn, app.session.pendingConfirmation,
                        app.session.paused, app.session.humanTakeover) { turn, pending, paused, manual ->
                        phoneControlBusy(turn?.active == true, pending != null, paused, manual)
                    }.distinctUntilChanged(),
                    app.vscreenPool.snapshot.map { it.blocksPhoneControl() }.distinctUntilChanged(),
                    app.auth.account,
                    SolOsAccessibilityService.connected,
                ) { occupied, pooled, signedIn, connected ->
                    occupied || pooled || !connected || signedIn?.uid != account.uid ||
                        signedIn?.loggedInAtMs != account.loggedInAtMs
                }.first { it }
                interruption.set("有其他任务启动、账号变化或无障碍连接中断，已停止接管。")
                stop()
            }
            return try {
                owner.ensureActive()
                app.screenTakeover.runTakeover(
                    task = goal, controller = this, t0 = System.nanoTime(), targetAppHint = initialPackage,
                    autoHandbackLabel = "屏幕控制权已交还给你。", consumeSteering = directions::snapshot,
                    frontendRunId = frontendId,
                )
                result.get() ?: mobileControlResult("incomplete", null)
            } finally {
                watcher.cancel()
                approval?.cancel()
                resume = null
            }
        }

        override fun updateStep(step: RunStepView, totalEstimate: Int?) = Unit
        override fun finish(status: String, summary: LocalizedText) {
            result.compareAndSet(null, mobileControlResult(status, summary.text))
        }
        override fun registerApprovalResume(onDecision: suspend (Boolean) -> Unit) { resume = onDecision }
        override fun requestApproval(approval: ApprovalView) {
            val respond = resume ?: return
            resume = null
            this.approval?.cancel()
            val planned = directions.snapshot()
            this.approval = scope.launch {
                val accepted = try {
                    ownsScreen() && approval.runId == frontendId && approval.status == "pending" &&
                        approval.requiresPresence && confirm(approval)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { false }
                respond(accepted && ownsScreen() && directions.snapshot() === planned)
            }
        }

        private suspend fun confirm(request: ApprovalView): Boolean {
            val pkg = service.foregroundPackageOnDefaultDisplay().orEmpty()
            if (pkg.isBlank() || pkg == app.packageName || pkg == "com.android.systemui") return false
            val title = request.action.text?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val detail = request.facts.joinToString("\n") { "${it.label.text.orEmpty()} · ${it.value}" }
            if (!app.session.requestConfirmation(title, detail.ifBlank { title }) || !ownsScreen()) return false
            // Confirmation may have opened the host Activity. Never direct the old tap at
            // the confirmation UI or a different foreground app when returning to Display 0.
            if (app.session.appInForeground.value) app.session.backgroundForCaptureIfNeeded()
            return withTimeoutOrNull(1_800L) {
                while (isActive && ownsScreen() && SolOsAccessibilityService.instance === service) {
                    val now = service.foregroundPackageOnDefaultDisplay()
                    if (now == pkg) return@withTimeoutOrNull true
                    if (!now.isNullOrBlank() && now != app.packageName) break
                    delay(100L)
                }
                false
            } == true
        }
    }
}
