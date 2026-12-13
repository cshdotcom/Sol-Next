package ai.sol.next.vision

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ConcurrentRecognitionTest {
    @Test fun identicalRequestsShareOneResultAndSeparatePixelsDoNotWait()=runBlocking {
        val pool=ConcurrentRecognition<String>()
        val a=checkNotNull(pool.acquire("a"){null}.work)
        val readers=List(5){async(start=CoroutineStart.UNDISPATCHED){pool.acquire("a"){null}}}
        val b=checkNotNull(pool.acquire("b"){null}.work)
        b.publish("different")
        assertTrue(readers.none{it.isCompleted})
        readers.first().cancel()
        a.publish("value")
        for(ticket in readers.drop(1).awaitAll())assertEquals("value",ticket.result)
    }
    @Test fun cancelledOwnerReleasesWaitersAndCacheHitsSkipTheJob()=runBlocking {
        val pool=ConcurrentRecognition<String>()
        val a=checkNotNull(pool.acquire("a"){null}.work)
        val next=async(start=CoroutineStart.UNDISPATCHED){pool.acquire("a"){null}}
        a.publish(null)
        withTimeout(2000){checkNotNull(next.await().work).publish("fresh")}
        assertEquals("cached",pool.acquire("a"){"cached"}.result)
    }
}
