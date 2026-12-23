// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Only the signed-in owner can reattach to a reply. No Activity, view, or UI callbacks
 * are retained while the original window is gone. The server stores completed answers. */
internal class DotReplyWork(
    private val scope: CoroutineScope,
    private val account: StateFlow<Any?>,
) {
    internal class Ticket(val owner: Any, val prompt: String) {
        val stage = MutableStateFlow(DotStage.SYNC)
        lateinit var result: Deferred<DotBoard>
    }
    private var ticket: Ticket? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            account.collect {
                synchronized(this@DotReplyWork) {
                    ticket?.takeIf { it.owner !== account.value }?.let { stop(it) }
                }
            }
        }
    }

    @Synchronized fun pending(owner: Any): Ticket? =
        ticket?.takeIf { it.owner === owner && owner === account.value }

    /** Reattach to the live ticket first. A restored answer is only offered for explicit
     * reconciliation with the original server row, never submitted as another prompt. */
    suspend fun recover(owner: Any, recovery: DotReplyRecovery): DotPendingSave? {
        if (account.value !== owner) throw DotProblem("account")
        if (pending(owner)?.result?.isActive == true) throw DotProblem("busy")
        val answer = recovery.restore()
        if (account.value !== owner) throw DotProblem("account")
        if (pending(owner)?.result?.isActive == true) throw DotProblem("busy")
        return answer
    }

    @Synchronized fun send(
        owner: Any, prompt: String,
        generate: suspend (String, (DotStage) -> Unit) -> DotBoard,
    ): Ticket {
        if (owner !== account.value) throw DotProblem("account")
        ticket?.let {
            if (it.owner === owner) throw DotProblem("busy")
            stop(it)
        }
        val next = Ticket(owner, prompt)
        next.result = scope.async(start = CoroutineStart.LAZY) {
            // A login change can race both dispatch and completion, before the
            // StateFlow collector runs. Treat it just like stop(), not a failure.
            fun checkLogin() {
                ensureActive()
                if (account.value !== owner) throw CancellationException("Dot login changed")
            }
            checkLogin()
            try {
                generate(prompt) { next.stage.value = it }.also { checkLogin() }
            } catch (e: DotProblem) {
                checkLogin()
                throw e
            }
        }
        ticket = next
        next.result.start()
        return next
    }

    @Synchronized fun acknowledge(expected: Ticket) {
        if (ticket === expected && expected.result.isCompleted) ticket = null
    }

    @Synchronized fun stop() = stop(ticket?.takeIf { it.result.isActive })

    @Synchronized fun stop(expected: Ticket?) {
        if (expected != null && expected === ticket) {
            ticket = null
            expected.result.cancel()
        }
    }
}

/** Retry only the previously generated answer. A lost acknowledgement may already
 * have committed it. Missing, replaced or cancelled tasks must stay that way. */
internal class DotPendingSave(
    val id: String, val prompt: String, val answer: String,
    val taskCreated: Long? = null, val loginKey: String? = null,
    @Volatile var retained: Boolean = false,
) {
    private fun matches(board: DotBoard): Boolean {
        val original = board.tasks.singleOrNull {
            it.id == id && it.text == prompt && (taskCreated == null || it.createdMs == taskCreated)
        }
            ?: throw DotProblem("missing")
        return when {
            original.state == "pending" && original.answer.isEmpty() -> false
            original.state in setOf("answered", "done") && original.answer == answer -> true
            else -> throw DotProblem("conflict")
        }
    }

    suspend fun save(board: DotBoard, finish: suspend (String,String) -> DotBoard): DotBoard {
        if (matches(board)) return board
        val saved = finish(id, answer)
        if (!matches(saved)) throw DotProblem("uncertain")
        return saved
    }
}
