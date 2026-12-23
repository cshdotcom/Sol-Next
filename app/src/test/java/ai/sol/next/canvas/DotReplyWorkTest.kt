// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DotReplyWorkTest {
    private val item = DotItem("task", "整理周报", "", "pending", 1L)
    private val original = DotBoard("Dot", "", listOf(item))
    private val complete = original.copy(tasks = listOf(item.copy(state = "answered", answer = "周报")))
    private val receipt = DotPendingSave("task", "整理周报", "周报")

    @Test fun closingAndReopeningWindowUsesOneRequest() = runTest {
        val user = Any()
        val work = DotReplyWork(backgroundScope, MutableStateFlow(user))
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val ticket = work.send(user, item.text) { _, onStage ->
            calls++
            onStage(DotStage.THINK)
            sent.complete(Unit)
            release.await()
            complete
        }
        val firstWindow = launch { ticket.result.await() }
        sent.await()
        firstWindow.cancelAndJoin()
        assertTrue(ticket.result.isActive)
        assertEquals(DotStage.THINK, ticket.stage.value)
        assertSame(ticket, work.pending(user))
        assertThrows(DotProblem::class.java) { work.send(user, item.text) { _, _ -> error("duplicate") } }
        release.complete(Unit)
        assertEquals(complete, work.pending(user)!!.result.await())
        work.acknowledge(ticket)
        assertNull(work.pending(user))
        assertEquals(1, calls)
    }

    @Test fun switchAndStopInvalidateOnlyTheRightJob() = runTest {
        val a = Any()
        val b = Any()
        val account = MutableStateFlow<Any?>(a)
        val work = DotReplyWork(backgroundScope, account)
        val old = work.send(a, "first") { _, _ -> awaitCancellation() }
        account.value = b
        old.result.join()
        assertTrue(old.result.isCancelled)
        assertNull(work.pending(a))
        assertThrows(DotProblem::class.java) { work.send(a, "late") { _, _ -> complete } }
        val next = work.send(b, "second") { _, _ -> awaitCancellation() }
        work.stop(old)
        assertTrue(next.result.isActive)
        work.stop()
        assertTrue(next.result.isCancelled)
        assertNull(work.pending(b))
    }

    @Test fun accountChangeDuringGenerationDiscardsEvenAnImmediateAnswer() = runTest {
        val owner = Any()
        val account = MutableStateFlow<Any?>(owner)
        val work = DotReplyWork(backgroundScope, account)
        val old = work.send(owner, item.text) { _, _ ->
            account.value = null
            complete
        }
        old.result.join()
        assertTrue(old.result.isCancelled)
        assertNull(work.pending(owner))
        assertTrue(coroutineContext.job.isActive)
    }

    @Test fun denialCanBeAcknowledgedBeforeReopeningWithSameLocalLogin() = runTest {
        val owner = Any()
        val supervisor = SupervisorJob(backgroundScope.coroutineContext.job)
        val work = DotReplyWork(backgroundScope + supervisor, MutableStateFlow(owner))
        try {
            val failed = work.send(owner, item.text) { _, _ -> throw DotProblem("account") }
            val failure = runCatching { failed.result.await() }.exceptionOrNull()
            assertEquals("account", (failure as DotProblem).code)
            work.acknowledge(failed)
            assertNull(work.pending(owner))
            val retry = work.send(owner, "new") { _, _ -> complete }
            work.acknowledge(failed)
            assertSame(retry, work.pending(owner))
            assertEquals(complete, retry.result.await())
        } finally {
            supervisor.cancel()
        }
    }

    @Test fun lostSaveReceiptNeverGeneratesOrDuplicatesAnAnswer() = runTest {
        var saves = 0
        suspend fun finish(id: String, answer: String): DotBoard {
            assertEquals(item.id, id)
            assertEquals("周报", answer)
            saves++
            return complete
        }
        assertEquals(complete, receipt.save(original, ::finish))
        assertEquals(complete, receipt.save(complete, ::finish))
        assertEquals(1, saves)
        val gate = DotRequestGate()
        assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.OPEN, true)), "unsaved"))
        assertNull(gate.begin(DotAction.ASK, true))
        assertTrue(gate.finish(checkNotNull(gate.begin(DotAction.SAVE_REPLY, true))))
        assertFalse(gate.needsRefresh)
    }

    @Test fun cancelledReplacedAndConflictingResponsesRemainUntouched() = runTest {
        for (row in listOf(item.copy(state="cancelled"), item.copy(text="另一条消息"),
                item.copy(state="done", answer="不同的回复"), item.copy(id="other"))) {
            val err = runCatching { receipt.save(original.copy(tasks=listOf(row))) { _, _ -> error("write") } }
            assertTrue(err.exceptionOrNull() is DotProblem)
        }
        val failure = runCatching { receipt.save(original) { _, _ -> original } }
        assertEquals("uncertain", (failure.exceptionOrNull() as DotProblem).code)
    }
}
