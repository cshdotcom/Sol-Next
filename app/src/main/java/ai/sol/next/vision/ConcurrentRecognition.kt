package ai.sol.next.vision

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Deduplicate only requests of the exact same raster, scale, recognition and script settings. */
internal class ConcurrentRecognition<T:Any>(private val waitMs:Long=3000L) {
    private val jobs=ConcurrentHashMap<String,CompletableDeferred<T?>>()
    inner class Work(private val id:String,private val gate:CompletableDeferred<T?>) {
        fun publish(value:T?) {
            jobs.remove(id,gate)
            gate.complete(value)
        }
    }
    data class Ticket<T,W>(val result:T?,val work:W?,val pending:Boolean=false)
    suspend fun acquire(id:String,cached:()->T?):Ticket<T,Work> {
        while(true) {
            cached()?.let {return Ticket(it,null)}
            val gate=CompletableDeferred<T?>()
            val other=jobs.putIfAbsent(id,gate)
            if(other!=null) {
                // Cancelling a waiter never cancels the producer. Retry ownership if the producer stopped.
                val completed=withTimeoutOrNull(waitMs){true to other.await()}
                    ?: return Ticket(null,null,pending=true)
                completed.second?.let {return Ticket(it,null)}
            } else {
                val work=Work(id,gate)
                try {
                    val hit=cached()
                    if(hit!=null){work.publish(hit);return Ticket(hit,null)}
                    return Ticket(null,work)
                } catch(t:Throwable){work.publish(null);throw t}
            }
        }
    }
}
