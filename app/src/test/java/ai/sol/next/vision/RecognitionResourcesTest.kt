package ai.sol.next.vision

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class RecognitionResourcesTest {
    private class Queued:CoroutineDispatcher() {
        var pending:Runnable?=null
        override fun dispatch(context:CoroutineContext,block:Runnable){pending=block}
    }
    @Test fun cancellationBeforeWorkerStartsStillReleasesTheOwnedResource()=runBlocking {
        val queue=Queued();var released=0;var executed=false
        val job=launch(start=CoroutineStart.UNDISPATCHED) {
            withRecognitionResource(queue,{released++}) {executed=true}
        }
        assertNotNull(queue.pending)
        job.cancel();queue.pending!!.run();job.join()
        assertFalse(executed);assertEquals(1,released)
    }
    @Test fun successFailureAndInFlightCancellationEachReleaseExactlyOnce()=runBlocking {
        var released=0
        assertEquals("ok",withRecognitionResource(Dispatchers.Unconfined,{released++}){"ok"})
        assertEquals(1,released)
        try{withRecognitionResource(Dispatchers.Unconfined,{released++}){error("fixture")};fail()}
        catch(_:IllegalStateException){}
        assertEquals(2,released)
        val started=CompletableDeferred<Unit>()
        val job=launch {withRecognitionResource(Dispatchers.Unconfined,{released++}){started.complete(Unit);awaitCancellation()}}
        started.await();job.cancelAndJoin()
        assertEquals(3,released)
    }
}
