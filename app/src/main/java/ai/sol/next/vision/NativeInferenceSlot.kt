package ai.sol.next.vision

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A timed-out consumer and a completed native operation have different lifetimes.
 * Hold the input and the slot until the native completion callback, even when the
 * consumer has gone away. Queued callers can cancel without submitting any work.
 */
internal class NativeInferenceSlot {
    private val permit=Semaphore(1)

    suspend fun <T:Any> run(
        retain:()->Boolean,
        release:()->Unit,
        submit:(finish:(T?)->Unit)->Unit,
    ):T? {
        permit.acquire()
        val held=try {
            currentCoroutineContext().ensureActive()
            retain()
        } catch(t:Throwable) {
            permit.release()
            throw t
        }
        if(!held) { permit.release();return null }
        val result=CompletableDeferred<T?>()
        val finished=AtomicBoolean()
        fun finish(value:T?) {
            if(!finished.compareAndSet(false,true)) return
            try { release() } finally {
                permit.release()
                result.complete(value)
            }
        }
        try { submit(::finish) }
        catch(t:Throwable) { finish(null);throw t }
        return result.await()
    }
}
