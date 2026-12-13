package ai.sol.next.vision

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FrameRecognitionTest {
    @Test fun identicalFrameAndDisplayReuseTheCompletedValue() {
        val cache=FrameRecognition<List<String>>(usable={it.isNotEmpty()})
        val a=cache.begin(7,"frame-a:portrait:zh")
        cache.publish(a,listOf("确定"))
        val b=cache.begin(7,"frame-a:portrait:zh")
        assertEquals(a,b);assertEquals(listOf("确定"),cache.cached(b))
    }
    @Test fun changedFrameLosesCurrentHitButRetainsOnlyAnIncrementalBaseline() {
        val cache=FrameRecognition<String>()
        val a=cache.begin(4,"image-a");cache.publish(a,"old text")
        val b=cache.begin(4,"image-b")
        assertNull(cache.cached(b));assertEquals("old text",cache.previous(b))
        assertFalse(cache.current(a))
        cache.publish(b,"new text")
        assertEquals("new text",cache.cached(b))
    }
    @Test fun oldCompletionsCannotOverwriteTheNewFrameOrRecycledDisplay() {
        val cache=FrameRecognition<String>()
        val a=cache.begin(4,"image-a");val b=cache.begin(4,"image-b")
        cache.publish(b,"new");cache.publish(a,"late old")
        assertEquals("new",cache.cached(b))
        cache.clear(4);val c=cache.begin(4,"image-b")
        cache.publish(b,"previous display")
        assertNull(cache.cached(c));assertNotEquals(b.generation,c.generation)
    }
    @Test fun identicalPixelsOnDifferentDisplaysNeverShareAnEntry() {
        val cache=FrameRecognition<String>()
        val a=cache.begin(2,"same pixels");val b=cache.begin(3,"same pixels")
        cache.publish(a,"screen 2")
        assertNull(cache.cached(b));assertNotEquals(a.key,b.key)
        cache.publish(b,"screen 3");cache.clear(2)
        assertEquals("screen 3",cache.cached(b))
    }
    @Test fun languageScaleAndRecognitionModeInvalidateTheFrameHit() {
        val cache=FrameRecognition<String>()
        val a=cache.begin(2,"raster:1080:2400:zh:normal")
        cache.publish(a,"old")
        for(key in listOf("raster:1080:2400:ja:normal","raster:2400:1080:zh:normal","raster:1080:2400:zh:high")) {
            assertNull(cache.cached(cache.begin(2,key)))
        }
    }
    @Test fun emptyRecognitionDoesNotCacheOrRetainThePriorFrameAsComplete() {
        val cache=FrameRecognition<List<String>>(usable={it.isNotEmpty()})
        val a=cache.begin(2,"old");cache.publish(a,listOf("old"))
        val b=cache.begin(2,"new");cache.publish(b,emptyList())
        assertNull(cache.cached(b));assertNull(cache.previous(b))
        assertEquals(b,cache.begin(2,"new"))
        cache.publish(b,listOf("recovered"));assertEquals(listOf("recovered"),cache.cached(b))
    }
    @Test fun failedOwnerAllowsANewRecognitionAndClearAllInvalidatesPendingWrites() {
        val cache=FrameRecognition<String>()
        val a=cache.begin(2,"same");cache.publish(a,null)
        assertNull(cache.cached(a));cache.clear()
        val b=cache.begin(2,"same");cache.publish(a,"late")
        assertNull(cache.cached(b));assertFalse(cache.current(a))
    }
    @Test fun cacheEvictionDoesNotLetAnOldDisplayGenerationPublish() {
        val cache=FrameRecognition<String>(capacity=2)
        val old=cache.begin(1,"same")
        cache.begin(2,"same");cache.begin(3,"same")
        val fresh=cache.begin(1,"same");cache.publish(old,"old")
        assertNull(cache.cached(fresh));assertFalse(cache.current(old))
    }
    @Test fun concurrentReadersShareOneProducerAndAChangedScreenDoesNotJoinIt()=runBlocking {
        val cache=FrameRecognition<String>();val workers=ConcurrentRecognition<String>()
        val a=cache.begin(1,"old")
        val producer=workers.acquire(a.key){cache.cached(a)}.work!!
        val waiting=List(8){async(start=CoroutineStart.UNDISPATCHED){workers.acquire(a.key){cache.cached(a)}}}
        val b=cache.begin(1,"new")
        val newer=workers.acquire(b.key){cache.cached(b)}.work!!
        cache.publish(b,"new");newer.publish("new")
        cache.publish(a,"old");producer.publish("old")
        assertEquals(List(8){"old"},waiting.awaitAll().map{it.result})
        assertEquals("new",cache.cached(b))
    }
    @Test fun delayedNativeCompletionDoesNotSpawnAnotherProducerAfterWaitTimeout()=runBlocking {
        val workers=ConcurrentRecognition<String>(waitMs=20)
        val first=workers.acquire("frame"){null}.work!!
        val timed=workers.acquire("frame"){null}
        assertTrue(timed.pending);assertNull(timed.work)
        first.publish(null)
        val retry=workers.acquire("frame"){null}
        assertFalse(retry.pending);assertNotNull(retry.work)
        retry.work!!.publish("fresh")
    }
    @Test fun partialRecognizerFailureCannotBecomeACompleteFrameCache() {
        val cache=FrameRecognition<Pair<List<String>,Boolean>>(usable={it.first.isNotEmpty() && it.second})
        val frame=cache.begin(1,"same pixels")
        cache.publish(frame,listOf("12.00") to false)
        assertNull(cache.cached(frame))
        cache.publish(frame,listOf("价格", "12.00") to true)
        assertEquals(listOf("价格","12.00"),cache.cached(frame)!!.first)
    }
}
