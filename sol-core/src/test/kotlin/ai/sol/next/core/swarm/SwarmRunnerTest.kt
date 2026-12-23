package ai.sol.next.core.swarm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SwarmRunnerTest {
    private fun local() = SwarmRunner(MutableStateFlow(false), { true }, { 3 }, {}) { _, _ ->
        error("Local tasks must not invoke external executors")
    }

    @Test fun offlineDeliveryAndRevisionPreserveIndependentEvidence() = runTest {
        val original = SwarmPlan.draft("计算：120 × 3\n计算：80 + 5\n合计", Limits(requests = 0))
        val done = local().run(original.copy(approved = true))
        assertEquals(listOf("360", "85", "445"), done.rows.map { it.result })
        assertEquals(done, Json.decodeFromString<Work>(Json.encodeToString(done)))
        assertTrue(done.complete)
        assertFalse(done.delivered)
        val revised = done.copy(delivered = true).revise("计算：120 × 2\n计算：80 + 5\n合计", done.limits)
        assertEquals(1, revised.verified)
        assertFalse(revised.delivered)
        assertFalse(revised.approved)
        assertSame(done.rows[1], revised.rows[1])
        assertEquals("325", local().run(revised.copy(approved = true)).rows.last().result)
    }

    @Test fun independentFailureBlocksOnlyItsOwnDescendants() = runTest {
        val draft = SwarmPlan.draft("12/0\n(7 + 5) / 2\n[after:2] 合计\n[after:1,2] 合计")
        val done = local().run(draft.copy(approved = true))
        assertEquals(listOf(Phase.FAILED, Phase.VERIFIED, Phase.VERIFIED, Phase.READY), done.rows.map { it.phase })
        assertEquals("6", done.rows[2].result)
        assertFalse(done.canRun)
        assertFalse(done.complete)
        val retry = done.retry(1)
        assertEquals(Phase.READY, retry.rows.first().phase)
        assertEquals(2, retry.verified)
        assertThrows(IllegalArgumentException::class.java) { done.retry(2) }
    }

    @Test fun all128OccurrencesRetainedAndInvalidPlansAreRejected() = runTest {
        val text = List(127) { "0.1 + 0.2" }.joinToString("\n") + "\n合计"
        val done = local().run(SwarmPlan.draft(text).copy(approved = true))
        assertEquals(128, done.verified)
        assertEquals("38.1", done.rows.last().result)
        for (bad in listOf(text + "\n1", "[after:1] 5+5", "3\n[after:1,1] 合计", "手机：支付订单")) {
            assertThrows(IllegalArgumentException::class.java) { SwarmPlan.draft(bad) }
        }
    }

    @Test fun dependencyNeedsReviewAndRequestsAreChargedBeforeExecution() = runTest {
        var journal: Work? = null
        val seen = mutableListOf<Pair<Role, List<Int>>>()
        val runner = SwarmRunner(MutableStateFlow(false), { true }, { 2 }, { journal = it }) { task, parents ->
            val persisted = checkNotNull(journal)
            assertEquals(task.id, persisted.reserved)
            assertEquals(Phase.RUNNING, persisted.rows[task.id - 1].phase)
            seen += task.role to parents.map { it.task.id }
            Receipt.Result("answer ${task.id}", "model")
        }
        val draft = SwarmPlan.draft("如何缩短通勤时间？", Limits(requests = 3))
        val answer = runner.run(draft.copy(approved = true))
        assertEquals(Phase.REVIEW, answer.rows.first().phase)
        assertNull(answer.rows.first().tokens)
        assertFalse(answer.canRun)
        assertEquals(1, seen.size)
        val review = runner.run(answer.review(1, true))
        val delivery = runner.run(review.review(2, true))
        assertFalse(delivery.complete)
        assertTrue(delivery.review(3, true).complete)
        assertEquals(listOf(Role.ANALYST to emptyList(), Role.CRITIC to listOf(1), Role.EDITOR to listOf(1, 2)), seen)
        val rejected = delivery.review(3, false).retry(3)
        assertEquals(3, rejected.reserved)
        val retry = runCatching { runner.run(rejected.copy(approved = true)) }
        assertTrue(retry.exceptionOrNull() is IllegalArgumentException)
        assertEquals(3, seen.size)
    }

    @Test fun pausedWorkDoesNotStartNewCallsAndCancellationNeverReplaysThePhone() = runTest {
        val paused = MutableStateFlow(true)
        val claimed = CompletableDeferred<Unit>()
        val finalized = CompletableDeferred<Unit>()
        var journal: Work? = null
        val runner = SwarmRunner(paused, { true }, { 1 }, { journal = it }) { _, _ ->
            claimed.complete(Unit)
            try { awaitCancellation() } finally { finalized.complete(Unit) }
        }
        val work = SwarmPlan.draft("2+2\n打开时钟\n打开设置").copy(approved = true)
        val operation = async { runner.run(work) }
        yield()
        assertNull(journal)
        paused.value = false
        claimed.await()
        operation.cancelAndJoin()
        val interrupted = checkNotNull(journal)
        assertTrue(finalized.isCompleted)
        assertTrue(interrupted.stopped)
        assertEquals(listOf(Phase.VERIFIED, Phase.UNKNOWN, Phase.READY), interrupted.rows.map { it.phase })
        assertThrows(IllegalArgumentException::class.java) { interrupted.retry(2) }
        val replay = Json.decodeFromString<Work>(Json.encodeToString(interrupted))
        val calls = mutableListOf<String>()
        val resume = SwarmRunner(paused, { true }, { 2 }, {}) { task, _ ->
            calls += task.instruction
            Receipt.Result("Settings", "turn")
        }
        val resumed = resume.run(replay.copy(stopped = false))
        assertEquals(listOf("打开设置"), calls)
        assertEquals(2, resumed.verified)
        assertFalse(resumed.complete)
    }

    @Test fun phoneCallsSerializeWhileApprovedModelBranchesOverlap() = runTest {
        val text = "手机：打开时钟\n手机：打开设置\n分析：甲\n分析：乙\n分析：丙"
        var phones = 0
        var total = 0
        var ceiling = 0
        val runner = SwarmRunner(MutableStateFlow(false), { true }, { 2 }, {}) { task, _ ->
            if (task.role == Role.PHONE) assertEquals(1, ++phones)
            ceiling = maxOf(ceiling, ++total)
            delay(20)
            if (task.role == Role.PHONE) phones--
            total--
            Receipt.Result("result", "receipt")
        }
        val result = runner.run(SwarmPlan.draft(text).copy(approved = true))
        assertEquals(2, ceiling)
        assertEquals(2, result.verified)
        assertEquals(3, result.rows.count { it.phase == Phase.REVIEW })
    }

    @Test fun noDispatchBeforePersistenceAndNoApprovalByAcknowledgement() = runTest {
        val plan = SwarmPlan.draft("手机：打开地图")
        var dispatched = false
        val runner = SwarmRunner(MutableStateFlow(false), { true }, { 1 }, { error("storage error") }) { _, _ ->
            dispatched = true
            Receipt.Result("ok", "device")
        }
        assertTrue(runCatching { runner.run(plan) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { runner.run(plan.copy(approved = true)) }.exceptionOrNull() is IllegalStateException)
        assertFalse(dispatched)
        val empty = SwarmRunner(MutableStateFlow(false), { true }, { 1 }, {}) { _, _ -> Receipt.Result("", "turn-id") }
        assertEquals(Phase.UNKNOWN, empty.run(plan.copy(approved = true)).rows.single().phase)
    }
}
