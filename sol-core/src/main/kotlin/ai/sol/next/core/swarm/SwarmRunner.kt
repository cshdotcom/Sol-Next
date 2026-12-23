package ai.sol.next.core.swarm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** No side effects in model roles. The phone executor must return a terminal session receipt. */
sealed interface Receipt {
    data class Result(val text: String, val source: String, val tokens: Long? = null) : Receipt
    data class Failure(val reason: String, val uncertain: Boolean = false, val source: String = "") : Receipt
}

/**
 * One coroutine owns each graph; children never mutate/persist their own results. The claim,
 * including its request budget, is persisted before a child may call a model or phone.
 */
class SwarmRunner(
    private val paused: StateFlow<Boolean>,
    private val currentOwner: () -> Boolean,
    private val capacity: () -> Int,
    private val persist: suspend (Work) -> Unit,
    private val execute: suspend (Assignment, List<Record>) -> Receipt,
) {
    private suspend fun checkOwner() {
        currentCoroutineContext().ensureActive()
        if (!currentOwner()) throw CancellationException("Owner changed")
    }

    private suspend fun runTask(task: Assignment, parents: List<Record>): Receipt {
        return try {
            when (task.role) {
                Role.CALCULATE, Role.SUM -> Receipt.Result(LocalArithmetic.compute(task, parents), "Decimal128")
                else -> withTimeout(if (task.role == Role.PHONE) 900_000L else 150_000L) {
                    paused.first { !it }
                    checkOwner()
                    execute(task, parents)
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Receipt.Failure("步骤超时，请核对实际结果。", task.role == Role.PHONE)
        } catch (cancel: CancellationException) {
            // A child cancelled independently must still release its slot.
            currentCoroutineContext().ensureActive()
            Receipt.Failure("步骤已中断。", task.role == Role.PHONE)
        } catch (_: Exception) {
            Receipt.Failure(when (task.role) {
                Role.CALCULATE -> "检查括号、数字和除数，仅支持四则运算。"
                Role.SUM -> "合计只能引用已完成的计算。"
                Role.PHONE -> "回到会话核对手机操作。"
                else -> "模型请求失败，请检查所选模型或网络。"
            }, task.role == Role.PHONE)
        }
    }

    private fun finish(row: Record, receipt: Receipt): Record {
        val phone = row.task.role == Role.PHONE
        val now = System.currentTimeMillis()
        if (receipt is Receipt.Result && receipt.source.isNotBlank() && receipt.text.isNotBlank()) {
            return row.copy(
                phase = if (row.task.role.model) Phase.REVIEW else Phase.VERIFIED,
                source = receipt.source, result = receipt.text, at = now, tokens = receipt.tokens,
            )
        }
        val failure = receipt as? Receipt.Failure ?: Receipt.Failure("没有可核验的结果。", phone)
        return row.copy(
            phase = if (failure.uncertain) Phase.UNKNOWN else Phase.FAILED,
            note = failure.reason.take(500), source = failure.source, at = now,
        )
    }

    suspend fun run(initial: Work): Work {
        require(initial.approved && !initial.stopped && !initial.delivered && initial.active == 0)
        require(initial.requiredCalls + initial.reserved <= initial.limits.requests)
        var state = initial
        suspend fun save(next: Work) {
            withContext(NonCancellable) {
                persist(next)
                state = next
            }
        }
        try {
            coroutineScope {
                val done = Channel<Pair<Int, Receipt>>(initial.limits.workers)
                while (true) {
                    checkOwner()
                    // Keep collecting already-finished results even while admissions are paused.
                    if (!paused.value && state.active < capacity().coerceIn(1, state.limits.workers)) {
                        val phoneBusy = state.rows.any { it.phase == Phase.RUNNING && it.task.role == Role.PHONE }
                        val row = state.rows.firstOrNull {
                            it.phase == Phase.READY && state.eligible(it.task) && (!phoneBusy || it.task.role != Role.PHONE)
                        }
                        if (row != null) {
                            val task = row.task
                            val parents = state.predecessors(task)
                            val claim = row.copy(phase = Phase.RUNNING, attempts = row.attempts + 1)
                            val reserved = state.reserved + if (task.role.model) 1 else 0
                            save(state.replace(claim).copy(reserved = reserved))
                            checkOwner()
                            launch {
                                val receipt = runTask(task, parents)
                                done.send(task.id to receipt)
                            }
                            continue
                        }
                    }
                    if (state.active == 0) {
                        if (!state.canRun) break
                        paused.first { !it }
                        continue
                    }
                    val (id, receipt) = done.receive()
                    checkOwner()
                    val row = state.rows[id - 1]
                    check(row.phase == Phase.RUNNING)
                    save(state.replace(finish(row, receipt)))
                }
            }
        } finally {
            if (state.active > 0 || !currentCoroutineContext().job.isActive) save(state.interrupted())
        }
        return state
    }
}
