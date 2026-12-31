// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MobileScreenStepsTest {
    private val live = SlotView("s1", 1, "Screen", "Read", "app", 12, "shell_vd", "running",
        false, "", previewEpoch = 3, controlEpoch = 7, taskActive = true)

    @Test fun controlAndConnectionChangesRetireFramesWithoutPublishingPreviousControls() = runTest {
        val helper = Any()
        val initial = live.frameGeneration(helper, true)!!
        for (next in listOf(
            live.copy(controlEpoch = 9).frameGeneration(helper, true),
            live.copy(previewEpoch = 4).frameGeneration(helper, true),
            live.copy(displayId = 22).frameGeneration(helper, true),
            live.frameGeneration(Any(), true),
        )) {
            var current: MobileScreenSteps.Generation? = initial
            var writes = 0
            val session = MobileScreenSteps("account", "req", "thread", beforeAction = { writes++ })
            session.bindGeneration(initial) { current }
            val calls = mutableListOf<String>()
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serve("#1 OLD", {}, "do not send") {
                    calls += it.op
                    "#2 NEW" to null
                }
            }
            val old = session.current("thread")!!
            assertTrue(session.batchFrame("thread")!!.observation.contains("#1 OLD"))
            current = null
            assertNull(session.current("thread"))
            assertNull(session.batchFrame("thread"))
            assertFalse(session.submit(command(old), "thread").first)
            current = next
            assertNull(session.batchFrame("thread"))
            val renew = session.current("thread")!!
            assertNotEquals(old.substringBefore('\n'), renew.substringBefore('\n'))
            assertTrue("do not send" in renew && "observe" in renew && "OLD" !in renew)
            assertNull(session.current("other"))
            assertNull(session.batchFrame(null))
            assertFalse(session.submit(command(old, "observe"), "thread").first)
            assertFalse(session.submit(command(renew, "finish"), "thread").first)
            assertFalse(session.submit(command(renew), "thread").first)
            assertEquals(0, writes)
            assertEquals(renew, session.current("thread"))
            val fresh = session.submit(command(renew, "observe"), "thread")
            assertTrue(fresh.first && fresh.second.endsWith("#2 NEW"))
            assertEquals(fresh.second, session.current("thread"))
            assertTrue(session.batchFrame("thread")!!.observation.endsWith("#2 NEW"))
            assertEquals(listOf("observe"), calls)
            worker.cancelAndJoin()
        }
    }

    @Test fun blockedAndUnownedScreensNeverYieldAFrameGeneration() {
        val helper = Any()
        assertNull(live.frameGeneration(null, true))
        assertNull(live.frameGeneration(helper, false))
        for (row in listOf(live.copy(humanTakeover = true), live.copy(status = "paused"),
            live.copy(status = "human_takeover"), live.copy(waitingForConfirmation = true),
            live.copy(isSecureProtected = true), live.copy(taskActive = false),
            live.copy(displayId = 0), live.copy(backendMode = "worker_screen"))) {
            assertNull(row.frameGeneration(helper, true))
        }
        assertTrue(live.frameGeneration(helper, true)!!.matches(live.copy(
            frameVersion = 328, logVersion = 33, lastStep = "more progress",
        ).frameGeneration(helper, true)))
    }

    // Readers run on real threads. A virtual scheduler can skip the worker's entire
    // idle timeout while those readers are still queued on Dispatchers.Default.
    @Test(timeout = 10_000) fun staleSubmissionNeverEnqueuesAndConcurrentReadersReuseOneRecoveryToken() = runBlocking {
        val helper = Any()
        var gen = live.frameGeneration(helper, true)
        val session = MobileScreenSteps("account", "req", "thread")
        session.bindGeneration(gen) { gen }
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("OLD", {}) { error("must not dispatch") }
        }
        val old = session.current("thread")!!
        gen = live.copy(controlEpoch = 11).frameGeneration(helper, true)
        val invented = session.submit(command("frame=wrong"), "thread")
        assertFalse(invented.first || "frame=" in invented.second)
        val refused = session.submit(command(old), "thread") { fail("must not accept") }
        assertFalse(refused.first)
        assertFalse("OLD" in refused.second)
        assertFalse("frame=" in session.submit(command(old), "thread").second)
        val reads = List(32) { async(Dispatchers.Default) { session.current("thread") } }.awaitAll()
        assertEquals(setOf(refused.second), reads.toSet())
        worker.cancelAndJoin()
    }

    @Test fun generationChangesDuringObservationCannotPublishOldResultsAsCurrent() = runTest {
        val helper = Any()
        var generation = live.frameGeneration(helper, true)
        val session = MobileScreenSteps("account", "req", "thread")
        session.bindGeneration(generation) { generation }
        generation = live.copy(controlEpoch = 9).frameGeneration(helper, true)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("before handback", { assertFalse("before handback" in it) }) {
                generation = live.copy(controlEpoch = 11).frameGeneration(helper, true)
                "during handback" to null
            }
        }
        val first = session.current("thread")!!
        assertFalse("before handback" in first)
        val reply = session.submit(command(first, "observe"), "thread")
        assertTrue(reply.first)
        assertTrue("observe" in reply.second && "during handback" !in reply.second)
        assertNull(session.batchFrame("thread"))
        worker.cancelAndJoin()
    }

    @Test fun launchLayoutChangeBeforeFirstReadDoesNotRequireAnExtraObservation() = runTest {
        val helper = Any()
        val session = MobileScreenSteps("account", "req", "thread")
        val launched = live.copy(previewEpoch = 4).frameGeneration(helper, true)!!
        session.bindGeneration(live.frameGeneration(helper, true)) { launched }
        var reads = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serveFresh({ reads++; "#1 launched" }, {}) { cmd ->
                assertTrue(launched.matches(cmd.generation))
                "after click" to null
            }
        }
        assertEquals(1, reads)
        val initial = session.current("thread")!!
        assertTrue(initial.endsWith("#1 launched"))
        assertTrue(session.submit(command(initial), "thread").first)
        worker.cancelAndJoin()
    }

    @Test fun firstReadLayoutChangeRefreshesOnceAndOnlyPublishesTheNewControls() = runTest {
        val helper = Any()
        val session = MobileScreenSteps("account", "req", "thread")
        var current = live.frameGeneration(helper, true)!!
        session.bindGeneration(current) { current }
        val published = mutableListOf<String>()
        var reads = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serveFresh(observe = {
                assertFalse(session.ready)
                if (++reads == 1) {
                    current = live.copy(previewEpoch = 4).frameGeneration(helper, true)!!
                    "#1 old"
                } else "#1 fresh"
            }, onReady = { published += it }, initialGuidance = "do not send") { cmd ->
                assertTrue(current.matches(cmd.generation))
                assertEquals("click", cmd.op)
                "next" to null
            }
        }
        assertEquals(2, reads)
        val wire = published.single()
        assertEquals(wire, session.current("thread"))
        assertTrue(wire.endsWith("do not send\n#1 fresh") && "#1 old" !in wire)
        assertTrue(session.batchFrame("thread")!!.observation.endsWith("#1 fresh"))
        assertTrue(session.submit(command(wire), "thread").first)
        assertFalse(session.submit(command(wire), "thread") { fail("replayed token") }.first)
        worker.cancelAndJoin()
    }

    @Test fun secondLayoutChangeRequiresExplicitObserveAndRejectsStaleTokens() = runTest {
        val helper = Any()
        var current = live.frameGeneration(helper, true)
        val session = MobileScreenSteps("account", "req", "thread", beforeAction = { fail("unexpected write") })
        session.bindGeneration(current) { current }
        var reads = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serveFresh(observe = {
                check(++reads <= 2)
                current = live.copy(previewEpoch = 3L + reads).frameGeneration(helper, true)
                "#1 stale $reads"
            }, onReady = {}, initialGuidance = "do not send") { cmd ->
                assertEquals("observe", cmd.op)
                "#1 stable" to null
            }
        }
        assertEquals(2, reads)
        val recovery = session.current("thread")!!
        assertTrue("do not send" in recovery && "observe" in recovery && "#1" !in recovery)
        assertNull(session.batchFrame("thread"))
        assertFalse(session.submit(command(recovery), "thread") { fail("unverified controls") }.first)
        val fresh = session.submit(command(recovery, "observe"), "thread")
        assertTrue(fresh.first && fresh.second.endsWith("#1 stable"))
        current = live.copy(previewEpoch = 6).frameGeneration(helper, true)
        assertFalse(session.submit(command(fresh.second), "thread") { fail("retired token") }.first)
        assertFalse(session.submit(command(fresh.second, "observe"), "thread").first)
        assertFalse("#1 stable" in session.current("thread")!!)
        worker.cancelAndJoin()
    }

    @Test fun initialRefreshNeverCrossesHandbackDisplayOrHelperChanges() = runTest {
        data class Helper(val name: String)
        val helper = Helper("same")
        val resized = live.copy(previewEpoch = 4)
        for (replacement in listOf(
            resized.copy(controlEpoch = 9).frameGeneration(helper, true),
            resized.copy(displayId = 22).frameGeneration(helper, true),
            resized.frameGeneration(helper.copy(), true),
            resized.copy(humanTakeover = true).frameGeneration(helper, true),
        )) for (beforeRead in listOf(true, false)) {
            val session = MobileScreenSteps("account", "req", "thread")
            var current = live.frameGeneration(helper, true)
            session.bindGeneration(current) { current }
            if (beforeRead) current = replacement
            var reads = 0
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serveFresh(observe = {
                    reads++
                    current = replacement
                    "#1 stale"
                }, onReady = { assertFalse("#1 stale" in it) }) { error("unexpected command") }
            }
            assertEquals(1, reads)
            assertNull(session.batchFrame("thread"))
            if (replacement == null) {
                assertNull(session.current("thread"))
                current = resized.copy(controlEpoch = 9).frameGeneration(helper, true)
            }
            val renewal = session.current("thread")!!
            assertTrue("observe" in renewal && "#1" !in renewal)
            assertFalse(session.submit(command(renewal), "thread") { fail("new owner") }.first)
            worker.cancelAndJoin()
        }
    }

    @Test fun cancellingEitherInitialReadNeverPublishesAPartialFrame() = runTest {
        for (cancelAt in 1..2) {
            val helper = Any()
            var current = live.frameGeneration(helper, true)
            val session = MobileScreenSteps("account", "req", "thread")
            session.bindGeneration(current) { current }
            var reads = 0
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serveFresh(observe = {
                    if (++reads == cancelAt) awaitCancellation()
                    current = live.copy(previewEpoch = 4).frameGeneration(helper, true)
                    "#1 partial"
                }, onReady = { fail("published during cancellation") }) { error("unexpected action") }
            }
            assertEquals(cancelAt, reads)
            assertFalse(session.ready)
            worker.cancelAndJoin()
            assertNull(session.current("thread"))
            assertNull(session.batchFrame("thread"))
            assertFalse(session.ready)
        }
    }

    private fun command(wire: String, op: String = "click", request: String = "req") = buildJsonObject {
        put("request_id", request)
        put("frame", wire.substringAfter("frame=").substringBefore('\n'))
        put("op", op)
        if (op == "click") put("id", 1)
        if (op == "finish") put("text", "12")
    }

    @Test fun conflictingClickSelectorsExplainTheHandleAndNeverSpendTheFrame() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val seen = mutableListOf<Int?>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("#1 click OCR box=[365,100,501,200]", {}) {
                seen += it.id
                "Next" to null
            }
        }
        try {
            val wire = session.current("thread")!!
            val invalid = JsonObject(command(wire) + mapOf("id" to JsonPrimitive(365), "text" to JsonPrimitive("private label")))
            val denied = session.submit(invalid, "thread")
            assertFalse(denied.first)
            assertTrue("id=" in denied.second && "坐标" in denied.second && "text" in denied.second)
            assertFalse("private label" in denied.second)
            assertEquals(wire, session.current("thread"))
            assertTrue(seen.isEmpty())
            assertTrue(session.submit(command(wire), "thread").first)
            assertEquals(listOf(1), seen)
            assertFalse(session.submit(invalid, "thread").second.contains("坐标"))
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test fun controlObservationRequiresTheOriginalAccountRequestAndChat() = runTest {
        for (source in listOf("thread", null)) {
            val session = MobileScreenSteps("account", "req", source)
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serve("OLD", {}) { error("unbound control reached the worker") }
            }
            val old = session.current(source)
            assertNotNull(old)
            assertNull(session.refreshAfterControl("other", "req", "thread"))
            assertNull(session.refreshAfterControl("account", "wrong", "thread"))
            assertNull(session.refreshAfterControl("account", "req", "other"))
            assertNull(session.refreshAfterControl("account", "req", null))
            if (source == null) assertNull(session.refreshAfterControl("account", "req", "thread"))
            assertEquals(old, session.current(source))
            worker.cancelAndJoin()
        }
    }

    @Test fun handbackOrCorrectionReturnsOneFreshReadAndRetiresTheOldControls() = runTest {
        val helper = Any()
        for (handback in listOf(false, true)) {
            var current = live.frameGeneration(helper, true)
            val session = MobileScreenSteps("account", "req", "thread", beforeAction = { error("write") })
            session.bindGeneration(current) { current }
            val calls = mutableListOf<String>()
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serve("#1 OLD", {}) {
                    calls += it.op
                    it.guidance = "只查看第二行"
                    "#3 NEW" to null
                }
            }
            val old = session.current("thread")!!
            if (handback) current = live.copy(controlEpoch = 9).frameGeneration(helper, true)
            val next = session.refreshAfterControl("account", "req", "thread")!!
            assertTrue(next.endsWith("只查看第二行\n#3 NEW"))
            assertFalse(next.contains("OLD"))
            assertEquals(next, session.current("thread"))
            assertFalse(session.submit(command(old), "thread").first)
            assertEquals(listOf("observe"), calls)
            worker.cancelAndJoin()
        }
    }

    @Test fun controlTimeoutAndConcurrentQueriesNeverResubmitOrHideTheLateFrame() = runTest {
        val reply = CompletableDeferred<Unit>()
        val session = MobileScreenSteps("account", "req", "thread")
        var count = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("OLD", {}) {
                count++
                assertEquals("observe", it.op)
                reply.await()
                "LATE" to null
            }
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { session.refreshAfterControl("account", "req", "thread") }
        assertNull(session.refreshAfterControl("account", "req", "thread"))
        assertNull(first.await())
        assertEquals(1, count)
        assertNull(session.current("thread"))
        reply.complete(Unit)
        yield()
        assertTrue(session.current("thread")!!.endsWith("LATE"))
        assertEquals(1, count)
        worker.cancelAndJoin()
    }

    @Test fun losingTheScreenDuringAControlReadDoesNotLeakItsResult() = runTest {
        val helper = Any()
        var current = live.frameGeneration(helper, true)
        val session = MobileScreenSteps("account", "req", "thread")
        session.bindGeneration(current) { current }
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("OLD", {}) {
                current = null
                "SECRET PAGE" to null
            }
        }
        assertNull(session.refreshAfterControl("account", "req", "thread"))
        assertNull(session.current("thread"))
        worker.cancelAndJoin()
    }

    @Test fun pinnedLaunchCanRecoverOnlyALayoutChangeAndRequiresFreshObservation() = runTest {
        val helper = Any()
        var current = live.frameGeneration(helper, true)
        val session = MobileScreenSteps("account", "req", null, beforeAction = { fail("stale click") })
        session.bindGeneration(current) { current }
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serveFresh({ "#1 OLD" }, {}, "keep restrictions") { cmd ->
                assertEquals("observe", cmd.op)
                "#2 NEW" to null
            }
        }
        val first = session.pinnedFrame()!!
        assertTrue(first.endsWith("#1 OLD"))
        current = live.copy(previewEpoch = 5).frameGeneration(helper, true)
        val recovery = session.pinnedFrame()!!
        assertNotEquals(first.substringBefore('\n'), recovery.substringBefore('\n'))
        assertTrue("keep restrictions" in recovery && "observe" in recovery && "OLD" !in recovery)
        assertEquals(recovery, session.pinnedFrame())
        assertFalse("frame=" in session.submit(command(first), null).second)
        assertFalse(session.submit(command(recovery), null).first)
        assertTrue(session.submit(command(recovery, "observe"), null).second.endsWith("#2 NEW"))
        worker.cancelAndJoin()
        assertNull(session.pinnedFrame())
    }

    @Test fun pinnedLaunchRejectsUnboundChatAndReplacedOwners() = runTest {
        data class Helper(val id: Int)
        val helper = Helper(42)
        val initial = live.frameGeneration(helper, true)!!
        for (kind in listOf("unbound", "no-owner", "chat")) {
            val session = MobileScreenSteps("account", "req", "thread".takeIf { kind == "chat" })
            var current: MobileScreenSteps.Generation? = initial
            if (kind != "unbound") session.bindGeneration(initial.takeUnless { kind == "no-owner" }) { current }
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serve("OLD", {}) { error("cannot execute") }
            }
            assertNull(session.pinnedFrame())
            worker.cancelAndJoin()
        }
        val session = MobileScreenSteps("account", "req", null)
        var current: MobileScreenSteps.Generation? = initial
        session.bindGeneration(initial) { current }
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("OLD", {}) { error("cannot execute") }
        }
        assertTrue(session.pinnedFrame()!!.endsWith("OLD"))
        for (owner in listOf(
            null, live.frameGeneration(helper.copy(), true),
            live.copy(controlEpoch = 8).frameGeneration(helper, true),
            live.copy(displayId = 33).frameGeneration(helper, true),
        )) {
                current = owner
                assertNull(session.pinnedFrame())
        }
        worker.cancelAndJoin()
    }

    @Test fun lastValidationRefreshesOnlyTheValidOfferedTokenOnce() = runTest {
        val helper = Any()
        val initial = live.frameGeneration(helper, true)!!
        val resized = live.copy(previewEpoch = 4).frameGeneration(helper, true)!!
        var checks = 0
        var validating = false
        val session = MobileScreenSteps("account", "req", null)
        session.bindGeneration(initial) { if (validating && ++checks >= 2) resized else initial }
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("OLD", {}) { error("unexpected command") }
        }
        val first = session.pinnedFrame()!!
        validating = true
        assertFalse("frame=" in session.submit(command(first, "bad-op"), null).second)
        assertFalse("frame=" in session.submit(command(first, request = "other"), null).second)
        assertEquals(0, checks)
        val result = session.submit(command(first), null) { fail("stale admission") }
        assertFalse(result.first)
        assertEquals(2, checks)
        assertTrue("observe" in result.second && "OLD" !in result.second)
        assertEquals(result.second, session.pinnedFrame())
        assertFalse("frame=" in session.submit(command(first), null).second)
        worker.cancelAndJoin()
    }

    @Test fun layoutChangeWhileQueuedOrJournalingCannotDispatchOldSelectors() = runTest {
        for (changeDuringWrite in listOf(false, true)) {
            val helper = Any()
            var current = live.frameGeneration(helper, true)
            val resized = live.copy(previewEpoch = 4).frameGeneration(helper, true)
            var writes = 0
            val session = MobileScreenSteps("account", "req", "thread", beforeAction = {
                writes++
                yield()
                if (changeDuringWrite) current = resized
            })
            session.bindGeneration(current) { current }
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                session.serve("#1 OLD", {}, "keep restrictions") { cmd ->
                    assertEquals("observe", cmd.op)
                    "#2 NEW" to null
                }
            }
            val first = session.current("thread")!!
            val result = session.submit(command(first), "thread") {
                if (!changeDuringWrite) current = resized
            }
            assertEquals(if (changeDuringWrite) 1 else 0, writes)
            val recovery = result.second
            assertTrue("keep restrictions" in recovery && "observe" in recovery && "OLD" !in recovery)
            assertEquals(recovery, session.current("thread"))
            assertNull(session.batchFrame("thread"))
            assertFalse("frame=" in session.submit(command(first), "thread").second)
            assertFalse(session.submit(command(recovery), "thread").first)
            assertTrue(session.submit(command(recovery, "observe"), "thread").second.endsWith("#2 NEW"))
            worker.cancelAndJoin()
        }
    }

    @Test fun losingAnAdmittedLeaseEndsOnlyItsOwnWaitWithoutTheIdleTimeout() = runTest {
        val helper = Any()
        val initial = live.frameGeneration(helper, true)!!
        val replacements = listOf(
            live.copy(humanTakeover = true).frameGeneration(helper, true),
            live.copy(controlEpoch = 9).frameGeneration(helper, true),
            live.copy(displayId = 22).frameGeneration(helper, true),
            live.frameGeneration(Any(), true),
            live.copy(previewEpoch = 2).frameGeneration(helper, true),
        )
        val other = MobileScreenSteps("account", "other", "thread")
        val otherWorker = launch(start = CoroutineStart.UNDISPATCHED) {
            other.serve("#1 OTHER", {}) { "#2 OTHER" to null }
        }
        val otherFrame = other.current("thread")!!
        try {
            for (thread in listOf("thread", null)) for (duringWrite in listOf(false, true)) {
                for (replacement in replacements) {
                    var current: MobileScreenSteps.Generation? = initial
                    var writes = 0
                    val session = MobileScreenSteps("account", "req", thread, beforeAction = {
                        writes++
                        yield()
                        if (duringWrite) current = replacement
                    })
                    session.bindGeneration(initial) { current }
                    val worker = async(start = CoroutineStart.UNDISPATCHED) {
                        session.serve("#1 OLD", {}) { error("lost lease must not dispatch") }
                    }
                    val first = session.current(thread)!!
                    val reply = session.submit(command(first), thread) {
                        if (!duringWrite) current = replacement
                    }
                    val end = worker.await()
                    assertEquals(0L, testScheduler.currentTime)
                    assertEquals(if (duringWrite) 1 else 0, writes)
                    assertFalse(end.verified)
                    assertEquals(false to end.summary, reply)
                    assertTrue("未执行" in reply.second && "frame=" !in reply.second)
                    current = initial
                    assertNull(session.current(thread))
                    assertFalse(session.submit(command(first), thread).first)
                    assertEquals(otherFrame, other.current("thread"))
                }
            }
            assertTrue(other.submit(command(otherFrame, "observe", "other"), "thread").first)
        } finally {
            otherWorker.cancelAndJoin()
        }
    }

    @Test fun aFullInitialFrameIsDeliveredIntactAtTheBudgetBoundary() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val guidance = "只查询，禁止付款"
        val page = "#1 click 查看".padStart(6500 - guidance.length - 1, '界')
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve(page, {}, initialGuidance = guidance) { "next" to null }
        }
        val wire = session.current("thread")!!
        assertTrue(wire.endsWith("$guidance\n$page"))
        assertTrue(session.submit(command(wire), "thread").first)
        worker.cancelAndJoin()
    }

    @Test fun oversizedFirstFrameAndNewGuidanceRequireFreshObservationBeforeAnyAction() = runTest {
        val actions = mutableListOf<Int>()
        val session = MobileScreenSteps("account", "req", "thread", beforeAction = { actions += it })
        val plan = "核验目标".repeat(140) + "禁止付款"
        val update = "按原顺序查看\n".repeat(970) + "禁止发送，禁止领取"
        val densePage = "#1 click 查看\n" + "内容".repeat(3050) + "\n#96 click 末项"
        val calls = mutableListOf<String>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve(densePage, {}, initialGuidance = plan) { cmd ->
                calls += cmd.op
                if (calls.size == 1) cmd.guidance = update
                densePage to null
            }
        }
        var wire = session.current("thread")!!
        for (instructions in listOf(plan, update)) {
            assertTrue(instructions in wire)
            assertTrue("observe" in wire && "#1" !in wire && "#96" !in wire)
            for (op in listOf("click", "finish", "back", "wait")) {
                assertFalse(session.submit(command(wire, op), "thread") { fail("unexpected admission") }.first)
                assertEquals(wire, session.current("thread"))
            }
            val fresh = session.submit(command(wire, "observe"), "thread")
            assertTrue(fresh.first)
            assertFalse(session.submit(command(wire), "thread").first)
            wire = fresh.second
        }
        assertTrue(wire.endsWith(densePage))
        assertTrue(session.submit(command(wire), "thread").first)
        assertEquals(listOf("observe", "observe", "click"), calls)
        assertEquals(listOf(1), actions)
        worker.cancelAndJoin()
    }

    @Test fun anOversizeStandaloneObservationDoesNotExposePartialControlsAndCanBeAborted() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            session.serve("#1 click " + "x".repeat(6500), {}) {
                assertEquals("abort", it.op)
                "" to MobileScreenSteps.End(false, "stopped")
            }
        }
        val wire = session.current("thread")!!
        assertFalse("#1" in wire)
        assertFalse(session.submit(command(wire), "thread").first)
        val abort = JsonObject(command(wire, "abort") + ("text" to JsonPrimitive("stop")))
        assertTrue(session.submit(abort, "thread").first)
        assertFalse(worker.await().verified)
    }

    @Test fun schemaAndFrameValidationAllowReadOnlyLookupAndBoundedConditions() = runTest {
        val schema = MobileScreenSteps.schema()
        val operations = schema.getValue("op").jsonObject.getValue("enum").jsonArray
        assertTrue(JsonPrimitive("find") in operations && JsonPrimitive("wait_for") in operations)
        assertEquals(JsonPrimitive(5000), schema.getValue("timeout_ms").jsonObject["maximum"])
        val session = MobileScreenSteps("account", "req", "thread")
        val seen = mutableListOf<MobileScreenSteps.Command>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("first", {}) { cmd ->
                seen.add(cmd)
                "next" to null
            }
        }
        fun args(wire: String, body: String) = JsonObject(
            command(wire, "observe") + Json.parseToJsonElement(body).jsonObject)
        val first = session.current("thread")!!
        for (body in listOf(
            """{"op":"find","id":2,"text":"任务"}""",
            """{"op":"find","text":"任务","direction":"down"}""",
            """{"op":"find","text":" "}""",
            """{"op":"find","text":"任务","diff":"true"}""",
            """{"op":"wait_for","text":"任务","id":1}""",
            """{"op":"wait_for","state":"window_changed","text":"任务"}""",
            """{"op":"wait_for","state":"unknown","id":1}""",
            """{"op":"wait_for","text":"任务","timeout_ms":5001}""",
            """{"op":"wait_for","text":"任务","timeout_ms":0}""",
            """{"op":"wait_for","text":"任务","timeout_ms":"100"}""",
            """{"op":"click","id":1,"wait_for":{"text":"完成","op":"click"}}""",
            """{"op":"click","id":1,"wait_for":{"id":"1","state":"checked"}}""",
            """{"op":"observe","wait_for":{"text":"完成"}}""",
            """{"op":"type","text":"a","state":"enabled"}""",
        )) {
            assertFalse(body, session.submit(args(first, body), "thread").first)
            assertEquals(first, session.current("thread"))
        }
        val find = args(first, """{"op":"find","text":"去完成","diff":true}""")
        val second = session.submit(find, "thread").second
        assertTrue(seen.single().diff)
        assertEquals("去完成", seen.single().text)
        assertFalse(session.submit(find, "thread").first)
        val third = session.submit(args(second, """{"op":"wait_for","state":"window_changed"}"""), "thread").second
        assertEquals(ScreenCondition(state = "window_changed"), seen.last().condition)
        val fourth = session.submit(args(third, """{"op":"wait_for","text":"已完成","timeout_ms":5000}"""), "thread").second
        assertEquals(ScreenCondition(text = "已完成", timeoutMs = 5000), seen.last().condition)
        assertTrue(session.submit(args(fourth,
            """{"op":"click","id":7,"wait_for":{"id":8,"state":"checked"}}"""), "thread").first)
        assertEquals(7, seen.last().id)
        assertEquals(ScreenCondition(id = 8, state = "checked"), seen.last().condition)
        assertEquals(4, seen.size)
        worker.cancelAndJoin()
    }

    @Test fun qqInspectionHasNoParametersAndCannotSurviveHelperReplacement() = runTest {
        val op = MobileScreenSteps.SCAN_QQ
        assertTrue(JsonPrimitive(op) in MobileScreenSteps.schema().getValue("op").jsonObject.getValue("enum").jsonArray)
        val actions = mutableListOf<Int>()
        val session = MobileScreenSteps("account", "req", "thread", beforeAction = { actions += it })
        var owner = live.frameGeneration(Any(), true)
        session.bindGeneration(owner) { owner }
        var calls = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("first", {}) { cmd ->
                assertEquals(listOf(1), actions)
                assertEquals(op, cmd.op)
                assertTrue(session.currentScan(cmd))
                owner = live.frameGeneration(Any(), true)
                assertFalse(session.currentScan(cmd))
                calls++
                "next" to null
            }
        }
        val first = session.current("thread")!!
        val scan = command(first, op)
        for (extra in listOf("""{"id":1}""", """{"text":""}""", """{"direction":"down"}""",
            """{"diff":true}""", """{"op2":"click"}""", """{"wait_for":{"text":"完成"}}""", """{"max_pages":4}""")) {
            assertFalse(session.submit(JsonObject(scan + Json.parseToJsonElement(extra).jsonObject), "thread").first)
            assertEquals(first, session.current("thread"))
        }
        assertTrue(actions.isEmpty())
        assertFalse(session.submit(scan, "other").first)
        session.submit(scan, "thread")
        assertEquals(1, calls)
        assertFalse(session.submit(scan, "thread").first)
        assertEquals(listOf(1), actions)
        worker.cancelAndJoin()
    }

    @Test fun sameCardWaitUsesOnlyOneActionAndRejectsAnyAmbiguousSelector() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val cmds = mutableListOf<MobileScreenSteps.Command>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("first", {}) { cmd -> cmds.add(cmd); "next" to null }
        }
        fun commandFor(wire: String, body: String) = JsonObject(command(wire, "observe") + Json.parseToJsonElement(body).jsonObject)
        val first = session.current("thread")!!
        for (bad in listOf(
            """{"op":"observe","card_id":1}""",
            """{"op":"wait_for","card_id":1,"id":2}""",
            """{"op":"wait_for","card_id":0,"text":"结果"}""",
            """{"op":"wait_for","card_id":1,"state":"window_changed"}""",
            """{"op":"wait_for","card_id":"1","text":"结果"}""",
            """{"op":"scroll","direction":"down","wait_for":{"card_id":1,"text":"结果"}}""",
            """{"op":"click","id":4,"card_id":1,"wait_for":{"text":"结果"}}""",
            """{"op":"click","id":4,"wait_for":{"card_id":1,"text":"验证码"}}"""
        )) {
            assertFalse(bad, session.submit(commandFor(first, bad), "thread").first)
            assertEquals(first, session.current("thread"))
        }
        val click = commandFor(first, """{"op":"click","id":4,"diff":true,"wait_for":{"card_id":1,"text":"已收藏"}}""")
        val next = session.submit(click, "thread")
        assertTrue(next.first)
        assertEquals(ScreenCondition("已收藏", cardId=1), cmds.single().condition)
        assertFalse(session.submit(click, "thread").first)
        assertTrue(session.submit(commandFor(next.second, """{"op":"wait_for","card_id":1,"any_text":["完成","支付失败"]}"""), "thread").first)
        assertEquals(1, cmds.last().condition?.cardId)
        assertEquals(2, cmds.size)
        worker.cancelAndJoin()
    }

    @Test fun alternativeWaitSharesAFrameWithItsActionAndCannotEnqueueASecondStep() = runTest {
        val actions = mutableListOf<Int>()
        val seen = mutableListOf<MobileScreenSteps.Command>()
        val session = MobileScreenSteps("account", "req", "thread", beforeAction = { actions += it })
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("first", {}) { cmd -> seen += cmd; "next" to null }
        }
        val first = session.current("thread")!!
        val alternatives = buildJsonObject { putJsonArray("any_text") { add("成功"); add("售罄") } }
        for (op in listOf("observe", "click", "back", "find", "finish")) {
            assertFalse(session.submit(JsonObject(command(first, op) + alternatives), "thread").first)
            assertEquals(first, session.current("thread"))
        }
        val wait = JsonObject(command(first, "wait_for") + alternatives)
        val second = session.submit(wait, "thread").second
        assertTrue(actions.isEmpty())
        assertFalse(session.submit(wait, "thread").first)
        val click = JsonObject(command(second) + ("wait_for" to alternatives))
        assertTrue(session.submit(click, "thread").first)
        assertFalse(session.submit(click, "thread").first)
        assertEquals(listOf(1), actions)
        assertEquals(listOf("wait_for", "click"), seen.map { it.op })
        assertTrue(seen.all { it.condition?.anyText == listOf("成功", "售罄") && it.text.isEmpty() })
        worker.cancelAndJoin()
    }

    @Test fun oneFrameAllowsOneActionAndOnlyTheOriginalThreadCanReadOrSubmit() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val executions = AtomicInteger()
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            session.serve("1", {}) { cmd ->
                executions.incrementAndGet()
                "12" to if (cmd.op == "finish") MobileScreenSteps.End(true, "12") else null
            }
        }
        assertNull(session.current(null))
        assertNull(session.current("other"))
        val initial = session.current("thread")!!
        val click = command(initial)
        assertFalse(session.submit(click, "other").first)
        assertFalse(session.submit(command(initial, request = "other"), "thread").first)
        assertFalse(session.submit(JsonObject(click - "id"), "thread").first)
        assertFalse(session.submit(JsonObject(click + ("id" to JsonPrimitive("1"))), "thread").first)
        assertFalse(session.submit(command(initial, "type"), "thread").first)
        assertEquals(initial, session.current("thread"))
        val all = List(32) { async { session.submit(click, "thread") } }.awaitAll()
        val next = all.single { it.first }.second
        assertTrue(next.endsWith("\n12"))
        assertEquals(next, session.current("thread"))
        assertFalse(session.submit(click, "thread").first)
        assertEquals(1, executions.get())
        val last = session.submit(command(next, "finish"), "thread")
        assertTrue(last.second.contains("state=closing verified=false"))
        assertTrue(worker.await().verified)
        assertNull(session.current("thread"))
        assertFalse(session.submit(command(next, "finish"), "thread").first)
        assertEquals(2, executions.get())
    }

    @Test fun cancellingWorkerReleasesInflightToolAndMakesTheFrameUnusable() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val started = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.serve("screen", {}) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val click = command(session.current("thread")!!)
        val caller = async { session.submit(click, "thread") }
        started.await()
        worker.cancelAndJoin()
        assertFalse(caller.await().first)
        assertFalse(session.ready)
        assertFalse(session.submit(click, "thread").first)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun lostCallerDoesNotRepeatAnActionAndCanReadTheNextObservation() = runTest {
        val session = MobileScreenSteps("account", "req", "thread")
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        var count = 0
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            session.serve("screen", {}) {
                count++
                started.complete(Unit)
                proceed.await()
                completed.complete(Unit)
                "changed" to null
            }
        }
        val click = command(session.current("thread")!!)
        val caller = async { session.submit(click, "thread") }
        started.await()
        caller.cancelAndJoin()
        proceed.complete(Unit)
        completed.await()
        assertTrue(session.current("thread")!!.endsWith("changed"))
        assertFalse(session.submit(click, "thread").first)
        session.endInput()
        assertFalse(worker.await().verified)
        assertFalse(session.ready)
        assertEquals(1, count)
    }

    @Test fun readinessReleasesSingleAndGroupWaitersWithoutAProgressTimerOrReplay() = runTest {
        val runs = MobileScreenRuns(backgroundScope, MutableSharedFlow(), { "account" },
            { MobileScreenProgress("page", awaitingStep = true) })
        val first = runs.dispatch("account", "read", "req", 90_000) { assign, _ -> assign("turn") }
        assertTrue(first.second.contains("state=awaiting_step"))
        assertEquals(first, runs.query("account", "req", 90_000))
        assertEquals(first, runs.dispatch("account", "read", "req2", 90_000) { _, _ -> fail("duplicate") })
        for (all in listOf(false, true)) {
            val group = runs.group("account", listOf("req"), 90_000, all)
            assertTrue(group.second.contains("\"state\":\"awaiting_step\""))
            assertTrue(group.second.contains("\"terminal\":false"))
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun pinnedSessionExposesOnlyOneToolAndRejectsAllOtherCallsAtTheRpcBoundary() {
        fun rpc(method: String, params: String): JsonObject {
            val raw = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(
                """{"id":1,"method":"$method","params":$params}""", Json, null,
                observe = { error("frame disclosure") }, stepOnly = true,
            ) { _, _, _, _ -> error("unexpected tool execution") }
            return Json.parseToJsonElement(raw!!).jsonObject["result"]!!.jsonObject
        }
        val only = rpc("tools/list", "{}")["tools"]!!.jsonArray.single().jsonObject
        assertEquals(MobileScreenSteps.TOOL, only["name"]!!.jsonPrimitive.content)
        val denied = rpc("tools/call", """{"name":"sol_vscreen_exec","arguments":{}}""")
        assertTrue(denied["isError"]!!.jsonPrimitive.boolean)
    }
}
