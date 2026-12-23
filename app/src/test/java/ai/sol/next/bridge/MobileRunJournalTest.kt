// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.personal.LoginRecoveryFile
import ai.sol.next.session.SolSessionHub.TurnOutcome
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileRunJournalTest {
    @get:Rule val dir = TemporaryFolder()
    private val login = "signed-in-user@1001"
    private val goal = "原始目标不写磁盘"
    private val id = "sensitive-request-id"
    private fun stored() = dir.root.walkTopDown().single { it.extension == "enc" }

    @Test fun concurrentDispatchAndColdStartNeverReattachOrSubmitAnUnconfirmedJob() = runBlocking {
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fun newRuns(owner: String = login) = MobileScreenRuns(service, MutableSharedFlow(), { owner },
                { error("stale worker") }, journal = MobileRunJournal(dir.root))
            val submitted = AtomicInteger()
            val jobs = List(12) { index ->
                async(Dispatchers.Default) {
                    newRuns().dispatch(login, goal, if (index == 0) id else "$id-$index", 0) { _, _ ->
                        submitted.incrementAndGet()
                    }
                }
            }.awaitAll()
            assertEquals(1, submitted.get())
            val original = jobs.single { it.first }.second.substringAfter("request_id=").substringBefore(' ')
            assertTrue(jobs.filterNot { it.first }.all { "request_id=$original state=unconfirmed" in it.second })
            MobileRunJournal(dir.root).beforeAction(login, original, 1)
            val restarted = newRuns()
            val report = restarted.query(login, original, 999)
            assertFalse(report.first)
            assertTrue("last_action=1" in report.second)
            assertTrue("state=unconfirmed" in report.second)
            assertFalse("retryable=true" in report.second)
            assertNull(restarted.currentTurn(login, original))
            assertFalse(restarted.ownsTurn(login, original, "any"))
            assertFalse(restarted.dispatch(login, goal, original, 0) { _, _ -> fail() }.first)
            assertFalse(restarted.dispatch(login, goal, "new-id", 0, "v3") { _, _ -> fail() }.first)
            assertFalse(restarted.dispatch(login, "changed", original, 0) { _, _ -> fail() }.first)
            assertTrue(original in restarted.list(login))
            assertFalse(goal in restarted.list(login))
            val other = "signed-in-user@1002"
            assertTrue(newRuns(other).list(other).isEmpty())
            for (raw in listOf(login, goal, original)) {
                assertFalse(stored().readBytes().decodeToString().contains(raw))
                assertFalse(stored().name.contains(raw))
            }
            val decrypted = LoginRecoveryFile(dir.root, "screen-v1").edit(login) { text.orEmpty() }
            assertFalse(goal in decrypted)
            assertFalse(login in decrypted)
        } finally {
            service.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun durableFinalReceiptsPreserveStatusWithoutReplayingOrLeakingTheOriginalContent() = runBlocking {
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val events = MutableSharedFlow<TurnOutcome>(extraBufferCapacity = 4)
            fun restart() = MobileScreenRuns(service, events, { login }, { null },
                journal = MobileRunJournal(dir.root))
            val run = restart()
            val done = run.dispatch(login, goal, id, 5000, "private-screen") { assign, _ ->
                assign("private-turn")
                events.emit(TurnOutcome("private-turn", goal, "私密结果", verified = true))
            }
            assertTrue(done.second, done.first)
            val next = restart()
            val cold = next.query(login, id, 0)
            assertTrue(cold.first && "state=completed" in cold.second)
            assertEquals(cold, next.dispatch(login, goal, id, 0, "private-screen") { _, _ -> fail() })
            val cleared = LoginRecoveryFile(dir.root, "screen-v1").edit(login) { text.orEmpty() }
            for (secret in listOf(goal, "private-turn", "private-screen", "私密结果"))
                assertFalse(secret in cold.second || secret in cleared)
            val refused = next.dispatch(login, "other", "other", 5000) { _, reject -> reject("", "busy") }
            assertTrue(refused.second, "retryable=true" in refused.second)
            val later = restart()
            val batch = later.group(login, listOf(id, "other"), 5000, true)
            assertTrue(batch.first && "\"verified\":true" in batch.second && "\"retryable\":true" in batch.second)
            val submissions = AtomicInteger()
            later.dispatch(login, "other", "other", 0, "v2") { _, _ -> submissions.incrementAndGet() }
            assertEquals(1, submissions.get())
        } finally {
            service.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun terminalFailuresAfterOneActionStillBlockAnotherIdAcrossRestartAndEviction() = runBlocking {
        for (state in listOf("partial", "failed")) {
            var time = 5L
            val account = "$login-$state"
            val journal = MobileRunJournal(dir.root) { time }
            assertNull(journal.reserve(account, id, goal, "v1"))
            journal.beforeAction(account, id, 1)
            journal.finish(account, id, state, false)
            val restarted = MobileRunJournal(dir.root) { time }
            val old = restarted.reserve(account, "another-id", goal, "v2")
            assertEquals(id, old?.id)
            assertEquals(state, old?.state)
            assertNull(restarted.reserve(account, "different", "只核对目前进度", "v1"))
            time += LoginRecoveryFile.RETENTION + 1
            assertTrue(restarted.receipts(account).isEmpty())
            assertTrue(runCatching { restarted.reserve(account, "later", goal, "") }
                .exceptionOrNull() is MobileRunJournal.Conflict)
        }
    }

    @Test fun verifiedOrNeverStartedWorkDoesNotLockOutFutureRequests() = runBlocking {
        val journal = MobileRunJournal(dir.root)
        assertNull(journal.reserve(login, id, goal, "v1"))
        journal.finish(login, id, "failed", false)
        assertNull(journal.reserve(login, "another-id", goal, "v1"))
        journal.beforeAction(login, "another-id", 1)
        journal.finish(login, "another-id", "completed", false)
        assertNull(journal.reserve(login, "new-job", goal, "v2"))
    }

    @Test fun corruptStorageAndExpiredUnconfirmedReceiptsNeverPermitReplay() = runBlocking {
        var time = 5L
        val old = MobileRunJournal(dir.root) { time }
        assertNull(old.reserve(login, id, goal, ""))
        time += LoginRecoveryFile.RETENTION + 1
        assertTrue(old.receipts(login).isEmpty())
        assertTrue(runCatching { old.reserve(login, id, "other", "") }.exceptionOrNull() is MobileRunJournal.Conflict)
        assertTrue(runCatching { old.reserve(login, "other-id", goal, "") }.exceptionOrNull() is MobileRunJournal.Conflict)
        stored().writeBytes(byteArrayOf(1, 2))
        val run = MobileScreenRuns(this, MutableSharedFlow(), { login }, { null }, journal = old)
        assertFalse(run.dispatch(login, "other", "other", 0) { _, _ -> fail() }.first)
        assertArrayEquals(byteArrayOf(1, 2), stored().readBytes())
    }

    @Test fun actionMarkerPrecedesTheWorkerAndAStorageFailureStopsBeforeExecution() = runBlocking {
        val order = mutableListOf<String>()
        val session = MobileScreenSteps(login, id, "owner", beforeAction = {
            order += "step-$it"
            throw java.io.IOException()
        })
        val ready = CompletableDeferred<String>()
        val worker = async {
            runCatching {
                session.serve("screen", { ready.complete(it) }) {
                    order += "executed"
                    "" to MobileScreenSteps.End(false, "stop")
                }
            }
        }
        val frame = ready.await().substringAfter("frame=").substringBefore('\n')
        val args = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"request_id":"$id","frame":"$frame","op":"click","id":1}"""
        ) as kotlinx.serialization.json.JsonObject
        assertFalse(session.submit(args, "owner").first)
        assertTrue(worker.await().isFailure)
        assertEquals(listOf("step-1"), order)
    }
}
