package ai.sol.next.bg

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** A slot can already be serving a different command when its previous job finishes. */
internal data class DirectedSlotResult(val status: String, val message: String) {
    val verified: Boolean get() = status == "done"
}

/** Progress is advisory. Only a terminal snapshot of this exact job can verify a request. */
internal class DirectedSlotRun(private val label: String) {
    private val updates = Channel<String>(Channel.CONFLATED)

    fun update(message: String) {
        updates.trySend(message)
    }

    suspend fun await(
        job: Job,
        onProgress: (String) -> Unit,
        waitingForUser: () -> Boolean,
        terminal: () -> DirectedSlotResult?,
        idleTimeoutMs: Long = 120_000L,
    ): DirectedSlotResult {
        try {
            while (!job.isCompleted) {
                val update = withTimeoutOrNull(idleTimeoutMs) {
                    select<String> {
                        job.onJoin { "" }
                        updates.onReceive { it }
                    }
                }
                if (update == null) {
                    if (job.isCompleted || waitingForUser()) continue
                    job.cancel()
                    val stopped = withTimeoutOrNull(3_000L) { job.join() } != null
                    return DirectedSlotResult("incomplete", if (stopped) "$label 长时间无进展，已停止，结果未核验。"
                        else "$label 长时间无进展，停止请求待确认，请先检查该屏。")
                }
                if (update.isNotBlank() && !job.isCompleted) onProgress("$label · $update")
            }
            currentCoroutineContext().ensureActive()
            val result = if (job.isCancelled) null else terminal()
            return when {
                result == null || result.status == "cancelled" ->
                    DirectedSlotResult("cancelled", "$label 原任务已停止或被替换。")
                result.verified && result.message.isNotBlank() -> result
                result.status == "error" || result.status == "failed" ->
                    DirectedSlotResult("failed", result.message.ifBlank { "$label 执行失败。" })
                else -> DirectedSlotResult("incomplete", "$label 尚未核验完成。" + result.message)
            }
        } finally {
            // The pool owns the coroutine. Never cancel by slot ID, which can be reused.
            if (!job.isCompleted) job.cancel()
            updates.close()
        }
    }
}
