// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.session.SolSessionHub.TurnOutcome
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A mobile CLI process may reconnect or stop waiting while the virtual display is still working.
 * One application-scoped listener per accepted job, never one per waiter. No disk copies of goals,
 * screenshots, keys or replies. The account + sign-in generation is part of the lookup key.
 */
internal class MobileScreenRuns(
    private val scope: CoroutineScope,
    private val outcomes: SharedFlow<TurnOutcome>,
    private val owner: () -> String?,
    private val progress: (String) -> MobileScreenProgress?,
    private val maxEntries: Int = 64,
    private val updates: Flow<Unit> = emptyFlow(),
    private val connected: () -> Boolean = { true },
    sessionChanges: Flow<*> = emptyFlow<Unit>(),
    private val abandon: (String) -> Unit = {},
    private val journal: MobileRunJournal? = null,
) {
    // Binding and completion are separate from the pool snapshot. In particular
    // the pool can publish its last step before the worker actually finishes.
    private val revision = MutableStateFlow(0L)

    // Wake CLI waiters on their own dispatcher, without queueing a frame behind
    // appScope's shared UI updates. A wakeup never carries a frame or a capability.
    // Each waiter must recheck its own account, worker and current generation.
    fun frameChanged() { revision.update { it + 1 } }

    private data class Receipt(val state: String, val verified: Boolean, val text: String, val retryable: Boolean) {
        fun response() = verified to text
    }
    private inner class Run(val id: String, val goal: String, val target: String, val thread: String? = null) {
        private val initiallyConnected = connected()
        @Volatile var monitor: Job? = null
        @Volatile var turn: String? = null
        @Volatile var reportedStep: String? = null
        @Volatile var final: Receipt? = null
        // Access only under lock. No page contents or tokens survive a batch.
        var skippedBatches = 0L
        fun bind(value: String, assign: (String) -> Unit): Boolean {
            // A cancellation can race the callback from a different dispatcher.
            // Either the cancellation sees this turn or the caller must release it.
            synchronized(this) {
                if (monitor?.isActive != true || final != null) return false
                assign(value)
                turn = value
            }
            revision.update { it + 1 }
            return true
        }
        fun finish(result: Receipt) {
            synchronized(this) { final = result }
            revision.update { it + 1 }
        }
        fun live(): MobileScreenProgress? {
            if (final != null) return null
            turn?.let { return progress(it) }
            // Allocation may be suspended creating a display. Report a lost
            // connection, but never turn it into proof of pre-dispatch refusal.
            return if (initiallyConnected && !connected())
                MobileScreenProgress("原任务仍待受理回执", MobileScreenBlock.DISCONNECTED)
            else null
        }
    }
    private val lock = Any()
    private val admissionLock = Mutex()
    private val runs = linkedMapOf<Pair<String, String>, Run>()
    // Keep only the ID when evicting an accepted or uncertain receipt. A late retry
    // from the same signed-in CLI must not become a new task after 64 other calls.
    private var retiredOwner: String? = null
    private val retired = mutableSetOf<String>()
    private val validId = Regex("[A-Za-z0-9_-]{1,80}")
    private fun missing() = false to "未找到本次登录的任务编号。请核对进展，不能据此重发操作。"
    private fun unavailable() = false to "无法核对本次登录的任务记录。请检查本机存储，不要重发。"

    private fun recovered(row: MobileRunJournal.Entry): Run {
        // A historical receipt does not confer ownership of a running job or an old frame.
        val restored = Run(row.id, "", "")
        val ok = row.state == "completed"
        val text = buildString {
            append(header(restored, row.state))
            append(" verified=$ok recovered=true last_action=${row.action} updated_ms=${row.time}")
            if (row.retryable) append(" submitted=false retryable=true")
            appendLine()
            append(when {
                ok -> "原任务曾收到核验完成回执，未重复执行。本机未保存画面或回复正文。"
                row.retryable -> "原任务在派发前被拒绝。可在修复问题后使用原编号和原目标重试。"
                else -> "原任务结果未完全核验，记录的步骤不代表执行成功。请核对实际进展，不要重发。"
            })
        }
        restored.final = Receipt(row.state, ok, text, row.retryable)
        return restored
    }

    private suspend fun historical(account: String, ids: List<String>? = null): List<Run>? {
        if (owner() != account) return emptyList()
        return try {
            journal?.receipts(account).orEmpty().asReversed().asSequence()
                .filter { ids == null || it.id in ids }
                .take(if (ids == null) 16 else ids.size).map(::recovered).toList()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }

    init {
        // No CLI waiter is required for logout to retire a session. Re-read the
        // current generation so a delayed emission cannot cancel a newer login.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            sessionChanges.collect { refreshSession() }
        }
    }

    private fun refreshSession() {
        val stale = synchronized(lock) {
            val current = owner()
            if (retiredOwner == current) return
            retiredOwner = current
            retired.clear()
            runs.values.toList().also { runs.clear() }
        }
        // Completion can take the pool lock and wake arbitrary waiters.
        stale.forEach { it.monitor?.cancel() }
        if (stale.isNotEmpty()) revision.update { it + 1 }
    }

    suspend fun dispatch(
        account: String, goal: String, id: String, waitMs: Long, target: String = "",
        awaitFirstFrame: Boolean = false, thread: String? = null,
        submit: suspend ((String) -> Unit, (String, String?) -> Unit) -> Unit,
    ): Pair<Boolean, String> {
        val clean = goal.trim()
        if (clean.isEmpty() || clean.length > 16_384) return false to "请提供 1 至 16384 个字符的执行目标"
        if (id.isNotEmpty() && !validId.matches(id)) return false to "request_id 仅接受 1 至 80 个英文字母、数字、下划线或连字符"
        refreshSession()
        var start = false
        val run = admissionLock.withLock {
            var evict: Pair<String, String>? = null
            val candidate = synchronized(lock) {
                if (account != owner() || account != retiredOwner) return missing()
                if (id in retired) return false to "原任务回执已过期。请先核对实际进展，不要重放。"
                val previous = runs[account to id]
                if (previous != null && previous.thread != thread) return missing()
                val existing = previous?.takeUnless { it.final?.retryable == true }
                if (previous != null && (previous.goal != clean || (existing != null && existing.target != target)))
                    return false to "这个 request_id 已用于不同目标，未执行。"
                // A second request may arrive before submit has even assigned the actual turn.
                val busy = runs.entries.firstOrNull {
                    it.key.first == account && it.value.final == null && it.value.goal == clean
                }?.value
                // Preserve duplicate-side-effect protection across chats, but never
                // hand another chat its peer's receipt or interactive request ID.
                if (existing == null && busy != null && busy.thread != thread)
                    return false to "相同目标正在另一个对话中执行，未重复派发。"
                // Never bind a screen-specific request to another screen's worker.
                if (existing == null && busy != null && target.isNotEmpty() && busy.target != target)
                    return false to "相同目标已在另一屏或自动选屏任务中执行，未重复派发。请先 inspect 核对任务。"
                existing ?: busy ?: run {
                    if (previous == null && runs.size >= maxEntries) {
                        evict = runs.entries.firstOrNull { it.value.final != null }?.key
                            ?: return false to "运行任务已满，先检查进行中的任务。"
                    }
                    start = true
                    Run(id.ifEmpty { UUID.randomUUID().toString() }, clean, target, thread)
                }
            }
            if (start) {
                val prior = try {
                    journal?.reserve(account, candidate.id, clean, target)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: MobileRunJournal.Conflict) {
                    return false to "此编号或目标已有其他任务记录。请核对进展，未重复派发。"
                } catch (_: Exception) { return unavailable() }
                synchronized(lock) {
                    if (account != owner() || account != retiredOwner) return missing()
                    if (prior != null) return checkNotNull(recovered(prior).final).response()
                    evict?.let { key ->
                        val evicted = runs.remove(key)
                        if (journal == null && evicted?.final?.retryable != true) retired.add(key.second)
                    }
                    runs[account to candidate.id] = candidate
                }
            }
            candidate
        }
        if (start) {
            // Register synchronously, before the fast path can emit a result in submit().
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val monitor = coroutineContext.job
                synchronized(lock) {
                    if (runs[account to run.id] !== run) return@launch
                    run.monitor = monitor
                }
                // Only an unacknowledged allocation expires. Once the pool has
                // bound a worker, its invokeOnCompletion receipt ends this watch.
                val pending = AtomicBoolean(true)
                val deadline = launch {
                    delay(300_000L)
                    if (pending.compareAndSet(true, false)) monitor.cancel()
                }
                var admission: Job? = null
                try {
                    ensureActive()
                    val outcome = awaitKernelOutcome(outcomes) { assign, reject ->
                        admission = launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                ensureActive()
                                if (owner() != account) reject("", "账号已切换，未执行")
                                else submit({ turn ->
                                    if (pending.compareAndSet(true, false)) {
                                        deadline.cancel()
                                        if (owner() != account || !run.bind(turn, assign)) {
                                            monitor.cancel()
                                            abandon(turn)
                                        }
                                    } else if (run.turn != turn) abandon(turn)
                                }, { reply, error ->
                                    if (error != null && pending.compareAndSet(true, false)) {
                                        deadline.cancel()
                                        reject(reply, error)
                                    }
                                })
                            } catch (_: Exception) {
                                // A lost submit acknowledgement cannot authorize replay.
                                // Once bound, even a late transport failure cannot replace
                                // the original worker's terminal result.
                                if (pending.compareAndSet(true, false)) monitor.cancel()
                            }
                        }
                    }
                    val receipt = result(run, outcome)
                    try {
                        journal?.finish(account, run.id, receipt.state, receipt.retryable)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // The original reservation remains in place. An undurable refusal
                        // must never be presented as permission to retry.
                        if (receipt.retryable) {
                            run.finish(result(run, null))
                            return@launch
                        }
                    }
                    run.finish(receipt)
                } catch (e: CancellationException) {
                    run.finish(result(run, null))
                    run.turn?.let(abandon)
                    throw e
                } catch (_: Exception) {
                    run.finish(result(run, null))
                    run.turn?.let(abandon)
                } finally {
                    pending.set(false)
                    deadline.cancel()
                    admission?.cancel()
                    run.monitor = null
                }
            }
        }
        // A progress-only reply makes the originating CLI spend a model turn asking
        // for the first frame. Apply this only to the caller that submitted a new
        // worker. Reconnects, coalesced goals and independent queries keep progress.
        return read(account, run, waitMs, reportProgress = !(start && awaitFirstFrame))
    }

    suspend fun query(account: String, id: String, waitMs: Long): Pair<Boolean, String> {
        if (owner() != account || !validId.matches(id)) return missing()
        val run = synchronized(lock) { runs[account to id] }
            ?: (historical(account, listOf(id)) ?: return unavailable()).firstOrNull() ?: return missing()
        return read(account, run, waitMs)
    }

    /** Only the final receipt can complete a job. A blocked worker instead needs
     * a prompt response, including when it is the last member of wait_all.
     * For a single wait, coalesce steps and never return the same progress twice
     * before the deadline. No timer loop or per-frame reads while the job runs. */
    private suspend fun await(
        account: String, selected: List<Run>, waitMs: Long, all: Boolean, reportProgress: Boolean,
    ) {
        val deadline = waitMs.coerceAtMost(300_000)
        fun done() = if (all) selected.all { it.final != null } else selected.any { it.final != null }
        if (deadline <= 0 || done()) return
        val previous = selected.first().reportedStep
        val grace = if (previous == null) 8_000L else 40_000L
        fun ready(allowProgress: Boolean) = owner() != account || done() || selected.any { run ->
            val live = run.live() ?: return@any false
            live.blocker != null || live.awaitingStep || (allowProgress && live.step != null && live.step != previous)
        }
        // Capture the revision BEFORE checking: a publish between the check and
        // subscription must still wake us. An already-ready frame needs no collectors.
        currentCoroutineContext().ensureActive()
        val initialRevision = revision.value
        if (ready(false)) return
        withTimeoutOrNull(deadline) {
            val timer = if (reportProgress && deadline > grace) flow { delay(grace); emit(true) }
                else emptyFlow()
            var allowProgress = false
            val changes = revision.dropWhile { it == initialRevision }.map { false }
            merge(changes, updates.map { false }, timer).first { elapsed ->
                if (elapsed) allowProgress = true
                ready(allowProgress)
            }
        }
    }

    /** A single deadline and one listener per worker, even when a slow screen
     * is listed first. Interrupted waiters cannot cancel or resubmit a worker. */
    suspend fun group(
        account: String, ids: List<String>, waitMs: Long, all: Boolean,
        readyFrame: ((String, String) -> MobileScreenSteps.BatchFrame?)? = null,
    ): Pair<Boolean, String> {
        if (ids.size !in 1..4 || ids.distinct().size != ids.size || ids.any { !validId.matches(it) })
            return false to "请指定一至四个不同的 request_id。"
        val liveRuns = synchronized(lock) {
            if (owner() != account) return missing()
            ids.map { runs[account to it] }
        }
        val previous = if (null in liveRuns) historical(account, ids) ?: return unavailable() else emptyList()
        val selected = liveRuns.mapIndexed { i, run ->
            run ?: previous.firstOrNull { it.id == ids[i] } ?: return missing()
        }
        await(account, selected, waitMs, all, reportProgress = false)
        if (owner() != account) return missing()
        // Get at most one candidate per member. Encode before taking the short
        // scheduling lock, since a single escaped page may exceed the whole budget.
        val candidates = selected.map { run ->
            val live = run.live()
            val turn = run.turn
            val page = if (readyFrame != null && live?.awaitingStep == true && live.blocker == null &&
                turn != null && run.final == null && owner() == account) readyFrame(run.id, turn) else null
            val cost = if (page != null && page.observation.length <= VIEW_BUDGET && page.token.length <= VIEW_BUDGET)
                JsonPrimitive(page.observation).toString().length + JsonPrimitive(page.token).toString().length + 30
            else VIEW_BUDGET + 1
            BatchItem(run, turn, live, page, cost)
        }
        if (owner() != account) return missing()
        // Recheck the immutable token after collecting other displays. Never call
        // the pool or an external callback while holding the receipt lock.
        val eligible = candidates.filter { it.cost <= VIEW_BUDGET && it.page?.stillCurrent?.invoke() == true }
            .sortedBy { it.cost }
        val selectedPages = synchronized(lock) {
            if (owner() != account) return missing()
            val waiting = eligible.filter { it.current() }
            // On the first call, cheapest-first fits the most whole pages. Reserve
            // space for the longest-deferred job next time, then fill the remainder
            // the same way. A stable group of N ready jobs is served in at most N
            // calls, even if only one view fits and the request order changes.
            val oldest = waiting.maxByOrNull { it.run.skippedBatches }?.takeIf { it.run.skippedBatches > 0 }
            val chosen = mutableSetOf<BatchItem>()
            var remaining = VIEW_BUDGET
            if (oldest != null) {
                chosen.add(oldest)
                remaining -= oldest.cost
            }
            for (item in waiting) {
                if (item !== oldest && item.cost <= remaining) {
                    chosen.add(item)
                    remaining -= item.cost
                }
                item.run.skippedBatches = if (item in chosen) 0L else item.run.skippedBatches + 1
            }
            chosen
        }
        val delivered = mutableListOf<MobileScreenSteps.BatchFrame>()
        val items = candidates.map { item ->
            val run = item.run
            val live = item.live
            val final = run.final
            val state = final?.state ?: liveState(run, live)
            buildJsonObject {
                put("request_id", run.id)
                put("state", state)
                put("terminal", final != null)
                put("verified", final?.verified == true)
                if (final?.retryable == true) put("retryable", true)
                if (run.target.isNotBlank()) put("screen", run.target)
                run.turn?.let { put("turn", it) }
                if (final != null) put("result", final.text.substringAfter('\n', ""))
                else {
                    put("progress", live?.text.orEmpty().take(420))
                    live?.blocker?.let { put("action", it.message) }
                    if (item in selectedPages && item.current()) {
                        val page = checkNotNull(item.page)
                        put("frame", page.token)
                        put("observation", page.observation)
                        delivered += page
                    }
                }
            }
        }
        val payload = JsonArray(items).toString()
        if (owner() != account) return missing()
        delivered.forEach { it.delivered() }
        // The tool read succeeded. Task success belongs to individual receipts.
        return true to payload
    }

    private inner class BatchItem(
        val run: Run, val turn: String?, val live: MobileScreenProgress?,
        val page: MobileScreenSteps.BatchFrame?, val cost: Int,
    ) {
        fun current() = run.final == null && turn != null && run.turn == turn
    }

    private companion object { const val VIEW_BUDGET = 6500 }

    /** Summaries are for reconnect discovery only. Never substitute a different task's report. */
    suspend fun list(account: String): String {
        val current = synchronized(lock) {
            if (owner() != account) return ""
            runs.entries.filter { it.key.first == account }.map { it.value }.asReversed()
                .sortedBy { it.final != null }.take(8)
        }
        val history = if (current.size < 8) historical(account) else emptyList()
        val selected = (current + history.orEmpty()).distinctBy { it.id }.take(8)
        // Do not take the pool's lock while holding the receipt lock.
        val summary = selected.joinToString("\n") {
            val live = it.live()
            val state = it.final?.text?.lineSequence()?.firstOrNull()
                ?: header(it, liveState(it, live))
            state + (if (it.target.isNotBlank()) " screen=" + it.target else "") +
                (if (it.goal.isNotBlank()) " goal=" + it.goal.replace('\n', ' ').take(72) else "")
        } + (if (history == null) "\n" + unavailable().second else "")
        return if (owner() == account) summary else ""
    }

    fun currentTurn(account: String, id: String): String? = synchronized(lock) {
        if (account == owner()) runs[account to id]?.takeIf { it.final == null }?.turn else null
    }

    fun ownsTurn(account: String, id: String, turnId: String): Boolean = synchronized(lock) {
        account == owner() && turnId.isNotBlank() &&
            runs[account to id]?.let { it.final == null && it.turn == turnId } == true
    }

    private suspend fun read(
        account: String, run: Run, waitMs: Long, reportProgress: Boolean = true,
    ): Pair<Boolean, String> {
        if (owner() != account) return missing()
        await(account, listOf(run), waitMs, all = false, reportProgress = reportProgress)
        if (owner() != account) return missing()
        run.final?.let { return it.response() }
        val live = run.live()
        if (owner() != account) return missing()
        // If completion raced with live progress retrieval, return the terminal receipt.
        return run.final?.response() ?: (true to buildString {
            val blocker = live?.blocker
            appendLine(header(run, liveState(run, live)) + " verified=false")
            val status = live?.text.orEmpty().take(420)
            if (status.isNotBlank()) appendLine(status)
            if (blocker != null) append(blocker.message)
            else if (live?.awaitingStep == true) append("原 CLI 会话需按编号读取画面后继续 sol_vscreen_step。")
            else {
                if (live?.step != null) run.reportedStep = live.step
                append("任务未完成。调用 sol_task_bridge(op=wait, request_id=" + run.id + ") 等待同一任务，不要重新派发。")
            }
        })
    }

    private fun liveState(run: Run, live: MobileScreenProgress?) = live?.blocker?.state ?: when {
        live?.awaitingStep == true -> "awaiting_step"
        run.turn == null -> "queued"
        else -> "running"
    }

    private fun header(run: Run, state: String) =
        "request_id=" + run.id + " state=" + state + " turn=" + (run.turn ?: "-")

    private fun result(run: Run, out: TurnOutcome?): Receipt {
        val state = when {
            out == null -> "unconfirmed"
            out.succeeded -> "completed"
            out.partial -> "partial"
            out.error != null -> "failed"
            else -> "unconfirmed"
        }
        val ok = state == "completed"
        // awaitKernelOutcome synthesizes an empty turn only for an explicit
        // rejection before onBound. Timeouts, exceptions and worker failures
        // cannot prove that nothing was sent.
        val retryable = run.turn == null && out?.turnId == "" && out.error != null
        return Receipt(state, ok, buildString {
            appendLine(header(run, state) + " verified=" + ok + " partial=" + (out?.partial == true) +
                if (retryable) " submitted=false retryable=true" else "")
            if (out != null && out.reply.isNotBlank()) appendLine(out.reply.take(4000))
            out?.error?.let { appendLine("[error] " + it.take(400)) }
            if (retryable) append("未派发。解决上述问题后可用相同 request_id 和原目标重试。")
            else if (!ok) append("未核验全部目标。先核对当前画面和已完成步骤，不要重放已完成或结果不确定的操作。")
        }.trim(), retryable)
    }
}
