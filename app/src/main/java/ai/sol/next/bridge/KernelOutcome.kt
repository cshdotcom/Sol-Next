package ai.sol.next.bridge

import ai.sol.next.session.SolSessionHub.TurnOutcome
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Subscribe before dispatch, including when a local action finishes inline. Text is not a receipt. */
internal suspend fun awaitKernelOutcome(
    outcomes: SharedFlow<TurnOutcome>,
    submit: ((String) -> Unit, (String, String?) -> Unit) -> Unit,
): TurnOutcome = coroutineScope {
    val assigned = AtomicReference<String?>(null)
    val terminal = CompletableDeferred<TurnOutcome>()
    val listener = launch(start = CoroutineStart.UNDISPATCHED) {
        terminal.complete(outcomes.first { it.turnId == assigned.get() })
    }
    try {
        submit(assigned::set) { reply, error ->
            // Queue rejection can happen without ever assigning an ID or emitting an outcome.
            if (assigned.get() == null && error != null) {
                terminal.complete(TurnOutcome("", "", reply, verified = false, error = error))
            }
        }
        terminal.await()
    } finally {
        listener.cancel()
    }
}
