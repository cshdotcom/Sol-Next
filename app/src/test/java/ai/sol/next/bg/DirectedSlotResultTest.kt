package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectedSlotResultTest {
    @Test fun screenCountDoesNotDispatchACommandToTheLastScreen() {
        listOf("打开两个虚拟屏", "打开4块空白虚拟屏", "打开 3 个虚拟屏幕",
            "打开两个虚拟屏，一个打开淘宝，一个打开京东", "打开1个全屏应用").forEach {
            assertNull(it, SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic(it))
        }
        assertEquals("focus", SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("打开2号虚拟屏")?.actionKind)
    }

    @Test fun numberedRequestWaitsForTheActualCheckEvenAfterLaunch() = runBlocking {
        val command = requireNotNull(SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic(
            "在1号屏打开行程样例，确认显示不存在的条目98736"))
        assertEquals("run", command.actionKind)
        val run = DirectedSlotRun("屏 1")
        val job = Job()
        val reported = CompletableDeferred<String>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            run.await(job, { reported.complete(it) }, { false }, {
                DirectedSlotResult("incomplete", "未找到条目 98736")
            })
        }
        run.update("已打开行程样例")
        assertTrue(withTimeout(2_000L) { reported.await() }.contains("已打开"))
        assertFalse(result.isCompleted)
        job.complete()
        val outcome = result.await()
        assertFalse(outcome.verified)
        assertTrue(outcome.message.contains("98736"))
        assertEquals("incomplete", outcome.status)
    }

    @Test fun terminalStatesRequireEvidenceAndCurrentOwnership() = runBlocking {
        val job = Job().apply { complete() }
        suspend fun read(result: DirectedSlotResult?) =
            DirectedSlotRun("屏 2").await(job, {}, { false }, { result })
        assertEquals("cancelled", read(null).status)
        assertEquals("failed", read(DirectedSlotResult("error", "启动失败")).status)
        for (status in listOf("idle", "running", "human_takeover", "queued", "incomplete")) {
            assertFalse(read(DirectedSlotResult(status, "已打开")).verified)
        }
        assertFalse(read(DirectedSlotResult("done", " ")).verified)
        val proof = DirectedSlotResult("done", "已核对行程")
        assertEquals(proof, read(proof))
    }

    @Test fun cancelledWorkerCannotReportReplacementEvidence() = runBlocking {
        val old = Job().apply { cancel() }
        val result = DirectedSlotRun("屏 1").await(old, {}, { false }, {
            error("A cancelled request cannot claim the new task's result")
        })
        assertEquals("cancelled", result.status)
    }

    @Test fun cancellingTheTurnCancelsOnlyItsOwnWorker() = runBlocking {
        val worker = Job()
        val other = Job()
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            DirectedSlotRun("屏 3").await(worker, {}, { false }, { null })
        }
        caller.cancelAndJoin()
        assertTrue(worker.isCancelled)
        assertTrue(other.isActive)
        other.cancel()
    }

    @Test fun pausedWorkerGetsAnotherWindowButAStallIsNotSuccess() = runBlocking {
        val job = Job()
        var checks = 0
        val result = DirectedSlotRun("屏 4").await(job, {}, { ++checks == 1 },
            { error("A timeout must not read a terminal snapshot") }, idleTimeoutMs = 10L)
        assertEquals(2, checks)
        assertTrue(job.isCancelled)
        assertEquals("incomplete", result.status)
    }
}
