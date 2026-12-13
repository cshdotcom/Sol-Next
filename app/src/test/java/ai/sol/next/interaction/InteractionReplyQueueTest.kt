package ai.sol.next.interaction

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InteractionReplyQueueTest {
    @Test fun fourWorkersWaitIndependentlyAndRepliesResumeOnlyTheirOwners() = runTest {
        val queue=InteractionReplyQueue<String,String>()
        val resumed=mutableListOf<String>()
        val workers=(1..4).map { n -> async(start=CoroutineStart.UNDISPATCHED) {
            val entry=queue.enqueue("q$n","slot$n","question $n")
            entry.visible.await()
            resumed += "slot$n="+entry.reply.await()
        } }
        var unrelatedDone=false
        launch { unrelatedDone=true }
        runCurrent()
        assertTrue(unrelatedDone)
        assertEquals(4,queue.entries().size)
        assertEquals("q1",queue.head()?.id)
        assertTrue(resumed.isEmpty())
        // An explicitly targeted answer may arrive from a notification or task view.
        assertTrue(queue.complete("q3","hotel"))
        runCurrent()
        assertEquals(listOf("slot3=hotel"),resumed)
        assertEquals("q1",queue.head()?.id)
        assertFalse(queue.complete("q3","duplicate"))
        assertTrue(queue.complete("q1","train"))
        runCurrent()
        assertEquals("q2",queue.head()?.id)
        assertEquals(listOf("slot3=hotel","slot1=train"),resumed)
        assertTrue(queue.complete("q2","bus"))
        assertTrue(queue.complete("q4","dinner"))
        workers.awaitAll()
        assertEquals(4,resumed.size)
        assertNull(queue.head())
        println("INTERACTION_QUEUE workers=4 independentCompleted=true replies=4 duplicateAccepted=false manualResumeActions=0")
    }

    @Test fun queuedQuestionsReceiveTheirFullTimeoutAfterBecomingVisible() = runTest {
        val queue=InteractionReplyQueue<String,String>()
        queue.enqueue("first","slot1","long wait")
        val entry=queue.enqueue("second","slot2","choice")
        val waiting=async { entry.visible.await(); withTimeoutOrNull(1000) { entry.reply.await() } }
        advanceTimeBy(10_000)
        runCurrent()
        assertFalse(waiting.isCompleted)
        queue.complete("first","answer")
        runCurrent()
        advanceTimeBy(999)
        assertFalse(waiting.isCompleted)
        queue.complete("second","answer 2")
        assertEquals("answer 2",waiting.await())
    }

    @Test fun cancelledCallerRemovesOnlyItsOwnQuestionAndRevealsNext() = runTest {
        val queue=InteractionReplyQueue<String,String>()
        val first=async(start=CoroutineStart.UNDISPATCHED) {
            val item=queue.enqueue("first","slot1","question")
            try { item.visible.await();item.reply.await() }
            finally { queue.remove(item.id);item.reply.cancel() }
        }
        val next=queue.enqueue("second","slot2","another")
        first.cancelAndJoin()
        assertEquals("second",queue.head()?.id)
        assertTrue(next.visible.isCompleted)
        assertFalse(next.reply.isCompleted)
        assertFalse(queue.complete("first","late reply"))
        queue.complete("second","ok")
        assertEquals("ok",next.reply.await())
    }

    @Test fun concurrentNotificationsCannotCompleteTheSameQuestionTwice() = runBlocking {
        val queue=InteractionReplyQueue<String,String>()
        val tickets=(1..64).map { n -> queue.enqueue("q$n","slot${n%4}","question $n") }
        val accepted=java.util.concurrent.atomic.AtomicInteger()
        coroutineScope {
            repeat(2) {
                tickets.forEach { ticket -> launch(Dispatchers.Default) {
                    if(queue.complete(ticket.id,"answer "+ticket.id)) accepted.incrementAndGet()
                } }
            }
        }
        assertEquals(64,accepted.get())
        tickets.forEach { assertEquals("answer "+it.id,it.reply.await()) }
        assertTrue(queue.entries().isEmpty())
    }
}
