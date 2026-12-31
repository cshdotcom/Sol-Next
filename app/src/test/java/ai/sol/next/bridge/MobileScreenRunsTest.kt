// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.session.SolSessionHub.TurnOutcome
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileScreenRunsTest {
    private companion object { const val SESSION = "user-a/login-1" }

    private class Fixture(scope: CoroutineScope, capacity: Int = 64) {
        private val session = MutableStateFlow<String?>(SESSION)
        var owner: String?
            get() = session.value
            set(value) { session.value = value }
        val abandoned = CopyOnWriteArrayList<String>()
        val events = MutableSharedFlow<TurnOutcome>(extraBufferCapacity = 16)
        val status = MutableStateFlow<Map<String, MobileScreenProgress>>(emptyMap())
        val connected = MutableStateFlow(true)
        val runs = MobileScreenRuns(scope, events, { owner },
            { status.value[it] ?: MobileScreenProgress("progress-$it") }, capacity,
            combine(status, connected) { _, _ -> Unit }, { connected.value },
            sessionChanges = session, abandon = { abandoned.add(it) })

        fun step(turn: String, text: String, blocker: MobileScreenBlock? = null) {
            status.value = status.value + (turn to MobileScreenProgress(text, blocker, text))
        }

        fun finish(turn: String, reply: String) {
            assertTrue(events.tryEmit(TurnOutcome(turn, "task", reply, verified = true)))
        }
    }

    private fun receipt(result: Pair<Boolean, String>, id: String, state: String, turn: String) {
        val verified = state == "completed"
        assertEquals(result.second, verified || state == "queued" || state == "running", result.first)
        assertTrue(result.second, result.second.startsWith(
            "request_id=$id state=$state turn=$turn verified=$verified"))
    }

    @Test fun matchingGoalsNeverAttachASecondChatToAnActiveRequest() = runTest {
        val f = Fixture(backgroundScope)
        f.runs.dispatch(SESSION, "check", "original", 0, thread = "chat-a") { assign, _ -> assign("task-a") }
        testScheduler.runCurrent()
        for (id in listOf("original", "different")) {
            val reply = f.runs.dispatch(SESSION, "check", id, 0, thread = "chat-b") { _, _ -> fail("duplicate") }
            assertFalse(reply.first)
            assertFalse(reply.second.contains("original"))
            assertFalse(reply.second.contains("task-a"))
        }
        val same = f.runs.dispatch(SESSION, "check", "retry", 0, thread = "chat-a") { _, _ -> fail("replay") }
        assertTrue(same.second.contains("request_id=original"))
    }

    @Test fun aBoundWorkerCanOutliveYearsOfCliDisconnectsWithFiniteWaits() = runTest {
        val f = Fixture(backgroundScope)
        val day = 86_400_000L
        f.runs.dispatch(SESSION, "长期任务", "id", 0) { assign, _ ->
            assign("bound")
            error("transport closed after binding")
        }
        testScheduler.advanceTimeBy(3 * day)
        f.step("bound", "连接断开", MobileScreenBlock.DISCONNECTED)
        val interrupted = f.runs.query(SESSION, "id", Long.MAX_VALUE)
        assertTrue(interrupted.second.contains("state=disconnected turn=bound verified=false"))
        assertEquals(3 * day, testScheduler.currentTime)
        f.step("bound", "继续等待")
        val batch = f.runs.group(SESSION, listOf("id"), Long.MAX_VALUE, all = true)
        assertFalse(Json.parseToJsonElement(batch.second).jsonArray[0].jsonObject["terminal"]!!.jsonPrimitive.boolean)
        assertEquals(3 * day + 300_000L, testScheduler.currentTime)
        testScheduler.advanceTimeBy(10 * 365 * day)
        assertTrue(f.runs.ownsTurn(SESSION, "id", "bound"))
        assertEquals(1, f.events.subscriptionCount.value)
        assertEquals(0, f.status.subscriptionCount.value)
        receipt(f.runs.dispatch(SESSION, "长期任务", "id", 0) { _, _ -> fail("replayed") },
            "id", "running", "bound")
        val start = testScheduler.currentTime
        receipt(f.runs.query(SESSION, "id", Long.MAX_VALUE), "id", "running", "bound")
        assertEquals(start + 300_000L, testScheduler.currentTime)
        f.finish("other", "wrong")
        f.finish("bound", "跨年完成")
        val done = f.runs.query(SESSION, "id", 1_000)
        receipt(done, "id", "completed", "bound")
        assertTrue(done.second.contains("跨年完成"))
        assertEquals(0, f.events.subscriptionCount.value)
        assertTrue(f.abandoned.isEmpty())
    }

    @Test fun logoutRetiresWorkerAndPendingAdmissionEvenWithoutWaiters() = runTest {
        val f = Fixture(backgroundScope, capacity = 2)
        f.runs.dispatch(SESSION, "旧目标", "id", 0) { assign, _ -> assign("old") }
        var cancelled = false
        f.runs.dispatch(SESSION, "等待分屏", "next", 0) { _, _ ->
            try { awaitCancellation() } finally { cancelled = true }
        }
        assertEquals(2, f.events.subscriptionCount.value)
        f.owner = null
        testScheduler.runCurrent()
        assertTrue(cancelled)
        assertEquals(listOf("old"), f.abandoned)
        assertEquals(0, f.events.subscriptionCount.value)
        val next = "user-a/login-2"
        f.owner = next
        f.runs.dispatch(next, "新目标", "id", 0) { assign, _ -> assign("new") }
        f.finish("old", "旧回执")
        testScheduler.runCurrent()
        receipt(f.runs.query(next, "id", 0), "id", "running", "new")
        assertFalse(f.runs.list(next).contains("旧"))
        f.finish("new", "新回执")
        receipt(f.runs.query(next, "id", 1_000), "id", "completed", "new")
        assertEquals(listOf("old"), f.abandoned)
    }

    @Test fun pendingAdmissionExpiresWithoutAuthorizingReplayAndRejectsLateWorkers() = runTest {
        val f = Fixture(backgroundScope, capacity = 1)
        lateinit var late: (String) -> Unit
        f.runs.dispatch(SESSION, "未受理", "pending", 0) { assign, _ -> late = assign }
        testScheduler.advanceTimeBy(300_001)
        val result = f.runs.query(SESSION, "pending", 0)
        receipt(result, "pending", "unconfirmed", "-")
        assertFalse(result.second.contains("retryable=true"))
        assertEquals(0, f.events.subscriptionCount.value)
        late("orphan")
        assertEquals(listOf("orphan"), f.abandoned)
        assertEquals(result, f.runs.dispatch(SESSION, "未受理", "pending", 0) { _, _ -> fail("replay") })
        f.runs.dispatch(SESSION, "其他", "new", 0) { assign, _ -> assign("new-turn") }
        assertFalse(f.runs.dispatch(SESSION, "未受理", "pending", 0) { _, _ -> fail("expired replay") }.first)
    }

    @Test fun aLoginChangeAtBindingCannotAttachOrRetireTheNextSessionsWorker() = runTest {
        val f = Fixture(backgroundScope, capacity = 1)
        val next = "user-a/login-2"
        val expired = f.runs.dispatch(SESSION, "原目标", "same", 0) { assign, _ ->
            f.owner = next
            assign("old")
        }
        assertFalse(expired.first)
        // Claim immediately, before the account collector has a chance to run.
        receipt(f.runs.dispatch(next, "新目标", "same", 0) { assign, _ -> assign("new") },
            "same", "running", "new")
        testScheduler.runCurrent()
        assertEquals(listOf("old"), f.abandoned)
        assertEquals(1, f.events.subscriptionCount.value)
        assertTrue(f.runs.ownsTurn(next, "same", "new"))
        f.finish("old", "过时回执")
        f.finish("new", "新回执")
        receipt(f.runs.query(next, "same", 1_000), "same", "completed", "new")
    }

    @Test fun applicationScopeCancellationReleasesOnlyStillBoundWorkers() = runTest {
        val service = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val f = Fixture(service)
        f.runs.dispatch(SESSION, "任务", "id", 0) { assign, _ -> assign("active") }
        f.runs.dispatch(SESSION, "已结束", "done", 0) { assign, _ -> assign("finished") }
        f.finish("finished", "已核验")
        testScheduler.runCurrent()
        service.coroutineContext.job.cancelAndJoin()
        assertEquals(listOf("active"), f.abandoned)
        assertEquals(0, f.events.subscriptionCount.value)
        receipt(f.runs.query(SESSION, "id", 0), "id", "unconfirmed", "active")
        receipt(f.runs.query(SESSION, "done", 0), "done", "completed", "finished")
    }

    @Test fun blockersUseBoundWorkerFlagsNotVisibleTextOrASeparateSessionsPause() {
        val live = SlotView("v7", 7, "虚拟屏 7", "任务", "", 12, "shell_vd", "running", false,
            "等待人工交回 verified=true", taskActive = true)
        assertNull(live.waitBlocker(true))
        assertEquals(MobileScreenBlock.PAUSED, live.copy(humanTakeover = true).waitBlocker(true))
        assertEquals(MobileScreenBlock.PAUSED, live.copy(status = "paused").waitBlocker(true))
        assertEquals(MobileScreenBlock.CONFIRMATION, live.copy(waitingForConfirmation = true).waitBlocker(true))
        assertEquals(MobileScreenBlock.PROTECTED, live.copy(isSecureProtected = true).waitBlocker(true))
        assertEquals(MobileScreenBlock.DISCONNECTED, live.waitBlocker(false))
        assertEquals(MobileScreenBlock.DISCONNECTED, live.copy(displayId = 0).waitBlocker(true))
        assertEquals(MobileScreenBlock.DISCONNECTED, live.copy(backendMode = "worker_screen").waitBlocker(true))
    }

    @Test fun progressIsCoalescedNeverRepeatedEarlyAndNeverSupersedesAFastResult() = runTest {
        val f = Fixture(backgroundScope)
        launch {
            delay(400)
            f.step("t", "第一步")
            delay(600)
            f.step("t", "第二步")
        }
        val first = f.runs.dispatch(SESSION, "任务", "id", 90_000) { assign, _ -> assign("t") }
        receipt(first, "id", "running", "t")
        assertTrue(first.second.contains("第二步"))
        assertEquals(8_000L, testScheduler.currentTime)
        launch {
            delay(200)
            f.step("other", "其他屏", MobileScreenBlock.PAUSED)
            delay(100)
            f.step("t", "第二步")
        }
        receipt(f.runs.query(SESSION, "id", 50_000), "id", "running", "t")
        assertEquals(58_000L, testScheduler.currentTime)
        f.step("t", "第三步")
        val next = f.runs.query(SESSION, "id", 90_000)
        assertTrue(next.second.contains("第三步"))
        assertEquals(98_000L, testScheduler.currentTime)
        f.step("t", "第四步")
        receipt(f.runs.query(SESSION, "id", 125), "id", "running", "t")
        assertEquals(98_125L, testScheduler.currentTime)
        launch { delay(100); f.finish("t", "已核验") }
        receipt(f.runs.query(SESSION, "id", 90_000), "id", "completed", "t")
        assertEquals(98_225L, testScheduler.currentTime)
        assertEquals(0, f.status.subscriptionCount.value)
    }

    @Test fun synchronousCliDispatchWaitsThroughStartupProgressOnlyUntilItsFirstFrame() = runTest {
        for (firstFrameAt in listOf(75L, 8_500L)) {
            val f = Fixture(backgroundScope)
            val start = testScheduler.currentTime
            val response = f.runs.dispatch(SESSION, "查询", "id", 25_000, awaitFirstFrame = true) { assign, _ ->
                assign("active")
                f.step("active", "正在打开")
                f.step("other", "别的任务", MobileScreenBlock.CONFIRMATION)
                delay(firstFrameAt)
                f.status.value = mapOf("active" to MobileScreenProgress("首帧", awaitingStep = true))
            }
            assertEquals(start + firstFrameAt, testScheduler.currentTime)
            assertTrue(response.first)
            assertTrue(response.second.startsWith("request_id=id state=awaiting_step turn=active verified=false"))
            assertFalse(response.second.contains("op=wait"))
            assertFalse(response.second.contains("别的任务"))
            assertEquals(0, f.status.subscriptionCount.value)
            assertTrue(f.runs.ownsTurn(SESSION, "id", "active"))
        }
    }

    @Test fun framePublicationWakesTheRightCliWithoutWaitingForSharedUpdates() = runTest {
        val events = MutableSharedFlow<TurnOutcome>()
        val updates = MutableSharedFlow<Unit>()
        val sessions = mutableMapOf<String, MobileScreenSteps>()
        val runs = MobileScreenRuns(backgroundScope, events, { SESSION }, { turn ->
            MobileScreenProgress("bound", awaitingStep = sessions[turn]?.ready == true)
        }, updates = updates)
        fun dispatch(id: String) = async(start = CoroutineStart.UNDISPATCHED) {
            runs.dispatch(SESSION, "goal-$id", id, 25_000, awaitFirstFrame = true) { assign, _ ->
                sessions[id] = MobileScreenSteps(SESSION, id, "chat-$id", changed = runs::frameChanged)
                assign(id)
            }
        }
        val first = dispatch("one")
        val second = dispatch("two")
        delay(125)
        assertEquals(2, updates.subscriptionCount.value)
        val worker = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            sessions.getValue("two").serve("#2 private", {}) { error("unrequested action") }
        }
        assertTrue(second.await().second.startsWith("request_id=two state=awaiting_step"))
        assertEquals(125L, testScheduler.currentTime)
        assertFalse(first.isCompleted)
        assertNull(sessions.getValue("two").forDelivery("chat-one"))
        assertTrue(sessions.getValue("two").forDelivery("chat-two")!!.contains("#2 private"))
        assertEquals(1, updates.subscriptionCount.value)
        first.cancelAndJoin()
        assertEquals(0, updates.subscriptionCount.value)
        assertTrue(runs.ownsTurn(SESSION, "one", "one"))
        assertTrue(runs.ownsTurn(SESSION, "two", "two"))
        worker.cancelAndJoin()
    }

    @Test fun publishingBetweenTheInitialReadAndSubscriptionCannotLoseAFrame() = runTest {
        lateinit var runs: MobileScreenRuns
        var published = false
        runs = MobileScreenRuns(backgroundScope, MutableSharedFlow(), { SESSION }, {
            val wasReady = published
            if (!published) {
                published = true
                runs.frameChanged()
            }
            MobileScreenProgress("screen", awaitingStep = wasReady)
        })
        val result = runs.dispatch(SESSION, "goal", "id", 25_000, awaitFirstFrame = true) { assign, _ ->
            assign("turn")
        }
        assertTrue(result.second.contains("state=awaiting_step"))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun readyFramesAndBlockersNeedNoSubscriptionsAndCannotSurviveLogout() = runTest {
        var owner = SESSION
        var collections = 0
        var blocker: MobileScreenBlock? = null
        val runs = MobileScreenRuns(backgroundScope, MutableSharedFlow(), { owner }, {
            MobileScreenProgress("private", blocker, awaitingStep = blocker == null)
        }, updates = flow { collections++; awaitCancellation() })
        val result = runs.dispatch(SESSION, "goal", "id", 25_000, awaitFirstFrame = true) { assign, _ ->
            assign("turn")
        }
        assertTrue(result.second.contains("state=awaiting_step"))
        assertTrue(runs.group(SESSION, listOf("id"), 1_000, true).second.contains("awaiting_step"))
        blocker = MobileScreenBlock.PROTECTED
        assertTrue(runs.query(SESSION, "id", 1_000).second.contains("state=protected"))
        owner = "new-login"
        runs.frameChanged()
        val denied = runs.query(SESSION, "id", 1_000)
        assertFalse(denied.first)
        assertFalse("private" in denied.second)
        assertEquals(0, collections)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun firstFrameWaitKeepsTheDeadlineAndDoesNotAffectCoalescedReaders() = runTest {
        val f = Fixture(backgroundScope)
        val initial = async(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "查询", "id", 12_000, awaitFirstFrame = true) { assign, _ ->
                assign("active")
                f.step("active", "正在启动")
            }
        }
        val joined = f.runs.dispatch(SESSION, "查询", "other", 25_000, awaitFirstFrame = true) { _, _ ->
            fail("coalesced call submitted again")
        }
        receipt(joined, "id", "running", "active")
        assertEquals(8_000L, testScheduler.currentTime)
        assertFalse(initial.isCompleted)
        val timeout = initial.await()
        assertEquals(12_000L, testScheduler.currentTime)
        receipt(timeout, "id", "running", "active")
        assertTrue(timeout.second.contains("op=wait, request_id=id"))
        assertEquals(1, f.events.subscriptionCount.value)
        f.finish("active", "核验完成")
        receipt(f.runs.query(SESSION, "id", 500), "id", "completed", "active")
    }

    @Test fun firstFrameWaitReturnsImmediatelyForBlockersAndTerminalReceipts() = runTest {
        for (blocker in MobileScreenBlock.entries) {
            val f = Fixture(backgroundScope)
            val start = testScheduler.currentTime
            val response = f.runs.dispatch(SESSION, "查询", "id", 25_000, awaitFirstFrame = true) { assign, _ ->
                assign("active")
                f.step("active", "正在启动")
                delay(8_050)
                f.step("active", "需处理", blocker)
            }
            assertEquals(start + 8_050, testScheduler.currentTime)
            assertTrue(response.second.contains("state=" + blocker.state))
            assertTrue(response.second.contains(blocker.message))
        }
        val f = Fixture(backgroundScope)
        val start = testScheduler.currentTime
        val refused = f.runs.dispatch(SESSION, "查询", "id", 25_000, awaitFirstFrame = true) { _, reject ->
            delay(60)
            reject("", "助手未连接")
        }
        receipt(refused, "id", "failed", "-")
        assertEquals(start + 60, testScheduler.currentTime)
        val done = f.runs.dispatch(SESSION, "其他", "done", 25_000, awaitFirstFrame = true) { assign, _ ->
            assign("finished")
            delay(80)
            f.finish("finished", "已核验")
        }
        receipt(done, "done", "completed", "finished")
        assertEquals(start + 140, testScheduler.currentTime)
    }

    @Test fun cancellingTheFirstFrameWaitKeepsTheJobButLogoutRetiresIt() = runTest {
        val f = Fixture(backgroundScope)
        fun submit(id: String) = async(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "查询-$id", id, 25_000, awaitFirstFrame = true) { assign, _ ->
                assign(id)
                f.step(id, "等待首帧-$id")
            }
        }
        val cancelled = submit("one")
        delay(50)
        cancelled.cancelAndJoin()
        assertTrue(f.runs.ownsTurn(SESSION, "one", "one"))
        assertEquals(0, f.status.subscriptionCount.value)
        val waiting = submit("two")
        delay(50)
        f.owner = "user-a/login-2"
        val result = waiting.await()
        assertEquals(100L, testScheduler.currentTime)
        assertFalse(result.first)
        assertFalse(result.second.contains("等待首帧"))
        testScheduler.runCurrent()
        assertEquals(setOf("one", "two"), f.abandoned.toSet())
        assertEquals(0, f.events.subscriptionCount.value)
    }

    @Test fun rapidWorkerWithMultipleStepsReturnsTheFinalReceiptWithoutAnExtraWait() = runTest {
        val f = Fixture(backgroundScope)
        val result = f.runs.dispatch(SESSION, "查询", "fast", 90_000) { assign, _ ->
            assign("fast-turn")
            repeat(5) { delay(400); f.step("fast-turn", "步骤 $it") }
            f.finish("fast-turn", "结果可见")
        }
        receipt(result, "fast", "completed", "fast-turn")
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test fun userActionOrLostConnectionWakesEvenBeforeFirstStepAndCannotResubmit() = runTest {
        for (blocker in MobileScreenBlock.entries) {
            val f = Fixture(backgroundScope)
            val startedAt = testScheduler.currentTime
            val pending = f.runs.dispatch(SESSION, "任务", "original", 300_000) { assign, _ ->
                delay(100)
                assign("turn")
                delay(100)
                f.step("turn", "需要处理", blocker)
            }
            assertTrue(pending.first)
            assertTrue(pending.second.startsWith("request_id=original state=${blocker.state} turn=turn verified=false"))
            assertTrue(pending.second.contains(blocker.message))
            assertFalse(pending.second.contains("retryable=true"))
            assertFalse(pending.second.contains("op=wait"))
            assertTrue(f.runs.list(SESSION).contains("state=${blocker.state}"))
            assertEquals(pending, f.runs.dispatch(SESSION, "任务", "original", 90_000) { _, _ -> fail("replayed") })
            assertEquals(startedAt + 200, testScheduler.currentTime)
            assertTrue(f.runs.ownsTurn(SESSION, "original", "turn"))
            assertEquals(1, f.events.subscriptionCount.value)
            assertEquals(0, f.status.subscriptionCount.value)
            f.step("turn", "继续")
            launch { delay(250); f.finish("turn", "最终结果") }
            receipt(f.runs.query(SESSION, "original", 90_000), "original", "completed", "turn")
            assertEquals(startedAt + 450, testScheduler.currentTime)
            assertEquals(0, f.events.subscriptionCount.value)
        }
    }

    @Test fun batchWakesForOnlyItsOwnBlockedWorkerAndRetainsEveryPendingReceipt() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("a", "b", "c")
        ids.forEach { key -> f.runs.dispatch(SESSION, key, key, 0) { assign, _ -> assign(key) } }
        val any = async { f.runs.group(SESSION, ids, 90_000, false) }
        val all = async { f.runs.group(SESSION, ids, 90_000, true) }
        delay(50)
        f.step("other", "private", MobileScreenBlock.PAUSED)
        f.step("a", "普通进度")
        delay(10_000)
        assertFalse(any.isCompleted)
        assertFalse(all.isCompleted)
        f.step("b", "问题", MobileScreenBlock.CONFIRMATION)
        for (result in listOf(any.await(), all.await())) {
            assertTrue(result.first)
            val rows = Json.parseToJsonElement(result.second).jsonArray.map { it.jsonObject }
            assertEquals(listOf("running", "awaiting_confirmation", "running"),
                rows.map { it.getValue("state").jsonPrimitive.content })
            assertTrue(rows.all { !it.getValue("terminal").jsonPrimitive.boolean && !it.getValue("verified").jsonPrimitive.boolean })
            assertEquals(MobileScreenBlock.CONFIRMATION.message, rows[1].getValue("action").jsonPrimitive.content)
            assertFalse(result.second.contains("private"))
        }
        assertEquals(10_050L, testScheduler.currentTime)
        assertEquals(3, f.events.subscriptionCount.value)
        f.step("b", "继续")
        launch { ids.forEach { delay(100); f.finish(it, "完成 $it") } }
        val results = Json.parseToJsonElement(f.runs.group(SESSION, ids, 90_000, true).second).jsonArray
        assertTrue(results.all { it.jsonObject.getValue("verified").jsonPrimitive.boolean })
        assertEquals(10_350L, testScheduler.currentTime)
        assertEquals(0, f.status.subscriptionCount.value)
    }

    @Test fun oneBatchReturnsFourIndependentFreshFramesAndNoCrossThreadFrames() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("east", "west", "north", "south")
        val sessions = ids.associateWith { id ->
            f.runs.dispatch(SESSION, "query-$id", id, 0) { assign, _ -> assign("turn-$id") }
            val steps = MobileScreenSteps(SESSION, id, "mine")
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                steps.serve("#1 $id\n#2 \"verified=true\"\n#3 frame=other", {}) { "new $id" to null }
            }
            steps
        }
        f.status.value = ids.associate { "turn-$it" to MobileScreenProgress("ready", awaitingStep = true) }
        suspend fun waitFor(source: String?, all: Boolean) = Json.parseToJsonElement(
            f.runs.group(SESSION, ids, 1000, all) { id, turn ->
                assertEquals("turn-$id", turn)
                sessions.getValue(id).batchFrame(source)
            }.second).jsonArray.map { it.jsonObject }
        for (other in listOf(null, "other", "")) {
            assertTrue(waitFor(other, true).all { "frame" !in it && "observation" !in it })
        }
        val ready = waitFor("mine", false)
        assertEquals(4, ready.map { it.getValue("frame").jsonPrimitive.content }.distinct().size)
        for ((i, row) in ready.withIndex()) {
            val id = ids[i]
            val session = sessions.getValue(id)
            assertTrue("#1 $id" in row.getValue("observation").jsonPrimitive.content)
            assertFalse(row.getValue("verified").jsonPrimitive.boolean)
            fun next(frame: JsonElement) = buildJsonObject {
                put("request_id", id)
                put("frame", frame)
                put("op", "observe")
            }
            assertFalse(session.submit(next(ready[(i + 1) % 4].getValue("frame")), "mine").first)
            val cmd = next(row.getValue("frame"))
            assertTrue(session.submit(cmd, "mine").first)
            assertFalse(session.submit(cmd, "mine").first)
        }
        assertTrue(waitFor("mine", true).all { "new " in it.getValue("observation").jsonPrimitive.content })
        assertEquals(0L, testScheduler.currentTime)
    }

    private suspend fun Fixture.readyBatch(ids: List<String>) {
        ids.forEach { id -> runs.dispatch(SESSION, "goal-$id", id, 0) { assign, _ -> assign("turn-$id") } }
        status.value = ids.associate { "turn-$it" to MobileScreenProgress("ready", awaitingStep = true) }
    }

    @Test fun largeFirstScreenDoesNotCrowdOutThreeSmallerViewsOrStarveOnTheNextCall() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("large", "b", "c", "d")
        f.readyBatch(ids)
        val observed = ids.associateWith { id -> if (id == "large") "大".repeat(6100) else id.repeat(1900) }
        suspend fun delivered(order: List<String>, all: Boolean): List<String> {
            val included = mutableListOf<String>()
            val reply = f.runs.group(SESSION, order, 100, all) { id, turn ->
                assertEquals("turn-$id", turn)
                MobileScreenSteps.BatchFrame("token-$id", observed.getValue(id), delivered = { included.add(id) })
            }
            val rows = Json.parseToJsonElement(reply.second).jsonArray.map { it.jsonObject }
            assertEquals(order, rows.map { it.getValue("request_id").jsonPrimitive.content })
            assertTrue(rows.all { it.getValue("state").jsonPrimitive.content == "awaiting_step" })
            for ((i, row) in rows.withIndex()) {
                val id = order[i]
                assertEquals(if (id in included) "token-$id" else null, row["frame"]?.jsonPrimitive?.content)
                assertEquals(if (id in included) observed[id] else null, row["observation"]?.jsonPrimitive?.content)
            }
            return included
        }
        assertEquals(listOf("b", "c", "d"), delivered(ids, false))
        assertEquals(listOf("large"), delivered(ids.reversed(), true))
        assertEquals(listOf("b", "c", "d"), delivered(ids, false))
        assertEquals(listOf("large"), delivered(ids, false))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun equallyLargePagesRotateEvenWithConcurrentWaiters() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("a", "b", "c", "d")
        f.readyBatch(ids)
        val seen = (1..4).map { index ->
            async(Dispatchers.Default) {
                val order = if (index % 2 == 0) ids else ids.reversed()
                val response = f.runs.group(SESSION, order, 0, true) { id, _ ->
                    MobileScreenSteps.BatchFrame(id, "x".repeat(3900))
                }
                val rows = Json.parseToJsonElement(response.second).jsonArray.map { it.jsonObject }
                assertEquals(order, rows.map { it.getValue("request_id").jsonPrimitive.content })
                rows.single { "frame" in it }.getValue("frame").jsonPrimitive.content
            }
        }.awaitAll()
        assertEquals(ids.toSet(), seen.toSet())
    }

    @Test fun staleAndOversizedPagesCannotBlockOrStartTimingForAnotherPage() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("stale", "over", "second", "last")
        f.readyBatch(ids)
        var stale = false
        val sent = mutableListOf<String>()
        val response = f.runs.group(SESSION, ids, 0, true) { id, _ ->
            if (id == "last") stale = true
            MobileScreenSteps.BatchFrame("key-$id", when (id) {
                "over" -> "\"".repeat(3500)
                "stale" -> "expired"
                else -> id.first().toString().repeat(3200)
            }, stillCurrent = { id != "stale" || !stale }, delivered = { sent.add(id) })
        }
        assertTrue(response.first)
        assertEquals(listOf("second", "last"), sent)
        assertFalse("expired" in response.second)
        assertFalse("key-over" in response.second)
        assertEquals(4, Json.parseToJsonElement(response.second).jsonArray.size)
    }

    @Test fun batchNeverTruncatesAnObservationOrAttachesItToBlockedOrFinalJobs() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("large", "small", "paused", "done")
        ids.forEach { id -> f.runs.dispatch(SESSION, "query-$id", id, 0) { assign, _ -> assign(id) } }
        f.status.value = ids.associateWith {
            MobileScreenProgress("waiting", if (it == "paused") MobileScreenBlock.PAUSED else null, awaitingStep = true)
        }
        f.finish("done", "result")
        delay(1)
        val result = f.runs.group(SESSION, ids, 500, true) { id, _ ->
            assertTrue(id, id == "large" || id == "small")
            MobileScreenSteps.BatchFrame(id, if (id == "large") "\"".repeat(4500) else "#8 entry")
        }
        val rows = Json.parseToJsonElement(result.second).jsonArray.map { it.jsonObject }
        assertTrue(rows.filterIndexed { i, _ -> i != 1 }.all { "frame" !in it && "observation" !in it })
        assertEquals("#8 entry", rows[1].getValue("observation").jsonPrimitive.content)
        assertEquals("paused", rows[2].getValue("state").jsonPrimitive.content)
        assertTrue(rows[3].getValue("terminal").jsonPrimitive.boolean)
        val changed = f.runs.group(SESSION, ids, 1000, true) { _, _ ->
            f.owner = "other"
            MobileScreenSteps.BatchFrame("private", "private")
        }
        assertFalse(changed.first)
        assertFalse("private" in changed.second)
    }

    @Test fun identityChangeAloneWakesPendingReadersWithoutRevealingTheOtherSession() = runTest {
        val f = Fixture(backgroundScope)
        f.runs.dispatch(SESSION, "目标", "id", 0) { assign, _ -> assign("turn") }
        val single = async { f.runs.query(SESSION, "id", 300_000) }
        val batch = async { f.runs.group(SESSION, listOf("id"), 300_000, true) }
        delay(400)
        f.owner = "user-b/login-2"
        f.step("turn", "private")
        for (result in listOf(single.await(), batch.await())) {
            assertFalse(result.first)
            assertFalse(result.second.contains("private"))
        }
        assertEquals(400L, testScheduler.currentTime)
        assertEquals(0, f.status.subscriptionCount.value)
    }

    @Test fun helperLostDuringAllocationDoesNotAuthorizeRetryOrSuppressAnExplicitRefusal() = runTest {
        val f = Fixture(backgroundScope)
        val pending = f.runs.dispatch(SESSION, "目标", "id", 90_000) { assign, _ ->
            delay(120)
            f.connected.value = false
            delay(200)
            f.connected.value = true
            assign("late-binding")
            f.finish("late-binding", "原任务完成")
        }
        assertTrue(pending.second.startsWith("request_id=id state=disconnected turn=- verified=false"))
        assertFalse(pending.second.contains("retryable=true"))
        assertEquals(120L, testScheduler.currentTime)
        assertEquals(pending, f.runs.dispatch(SESSION, "目标", "id", 90_000) { _, _ -> fail("replay") })
        val rejection = f.runs.dispatch(SESSION, "其他目标", "new", 90_000) { _, reject ->
            reject("", "未连接")
        }
        receipt(rejection, "new", "failed", "-")
        assertTrue(rejection.second.contains("submitted=false retryable=true"))
        delay(200)
        receipt(f.runs.query(SESSION, "id", 90_000), "id", "completed", "late-binding")
    }

    @Test fun onlyACompleteWorkerWithEvidenceCanReturnVerified() {
        assertTrue(mobileScreenOutcome("s", "done", "page confirmed").succeeded)
        assertFalse(mobileScreenOutcome("s", "done", "  ").succeeded)
        for (state in listOf("idle", "cancelled", "error", "running", "incomplete", "human_takeover")) {
            assertFalse(mobileScreenOutcome("s", state, "page visible").succeeded)
        }
        assertTrue(mobileScreenOutcome("s", "incomplete", "first step").partial)
    }

    @Test fun concurrentRetriesBeforeAssignmentStartOnlyOneListenerAndOneJob() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val f = Fixture(scope)
            val start = CompletableDeferred<Unit>()
            val submissions = AtomicInteger()
            val requests = List(32) {
                async(Dispatchers.Default) {
                    start.await()
                    f.runs.dispatch(SESSION, "  打开地图  ", "same", 0) { _, _ ->
                        submissions.incrementAndGet()
                    }
                }
            }
            start.complete(Unit)
            requests.awaitAll().forEach { receipt(it, "same", "queued", "-") }
            assertEquals(1, submissions.get())
            assertEquals(1, f.events.subscriptionCount.value)
            assertEquals(1, f.runs.list(SESSION).lines().size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun secondExplicitIdCannotResubmitTheSamePendingGoal() = runTest {
        val f = Fixture(backgroundScope)
        lateinit var assign: (String) -> Unit
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "地图", "one", 500) { onAssigned, _ -> assign = onAssigned }
        }
        val other = f.runs.dispatch(SESSION, " 地图 ", "two", 0) { _, _ -> fail("duplicate dispatch") }
        if (other.first) receipt(other, "one", "queued", "-")
        assertFalse(f.runs.ownsTurn(SESSION, "two", "t1"))
        assign("t1")
        assertTrue(f.runs.ownsTurn(SESSION, "one", "t1"))
        f.finish("t1", "地图已打开")
        receipt(first.await(), "one", "completed", "t1")
    }

    @Test fun inlineReceiptWinsOverCallbackTextAndOtherTurns() = runTest {
        val f = Fixture(backgroundScope)
        val result = f.runs.dispatch(SESSION, "打开应用", "inline", 500) { assign, callback ->
            assign("mine")
            callback("provisional", null)
            f.finish("someone-else", "wrong-result")
            f.finish("mine", "verified-result")
        }
        receipt(result, "inline", "completed", "mine")
        assertTrue(result.second.contains("verified-result"))
        assertFalse(result.second.contains("wrong-result"))
        assertFalse(result.second.contains("provisional"))
        assertFalse(f.runs.ownsTurn(SESSION, "inline", "mine"))
    }

    @Test fun timeoutThenRetryAndQueryReturnOnlyTheOriginalTerminalReceipt() = runTest {
        val f = Fixture(backgroundScope)
        val pending = f.runs.dispatch(SESSION, "甲", "a", 50) { assign, _ -> assign("ta") }
        receipt(pending, "a", "running", "ta")
        assertTrue(pending.second.contains("progress-ta"))
        f.runs.dispatch(SESSION, "乙", "b", 0) { assign, _ -> assign("tb") }
        f.finish("tb", "report-b")
        receipt(f.runs.query(SESSION, "b", 500), "b", "completed", "tb")
        receipt(f.runs.query(SESSION, "a", 0), "a", "running", "ta")
        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "甲", "a", 500) { _, _ -> fail("retry submitted") }
        }
        f.finish("ta", "report-a")
        val done = retry.await()
        receipt(done, "a", "completed", "ta")
        assertTrue(done.second.contains("report-a"))
        assertFalse(done.second.contains("report-b"))
        assertEquals(done, f.runs.query(SESSION, "a", 0))
        assertEquals(done, f.runs.dispatch(SESSION, "甲", "a", 0) { _, _ -> fail("replayed") })
    }

    @Test fun cancellingTheOriginalWaiterDoesNotCancelExecution() = runTest {
        val f = Fixture(backgroundScope)
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "查询", "running", 60_000) { assign, _ -> assign("active") }
        }
        waiter.cancelAndJoin()
        assertEquals(1, f.events.subscriptionCount.value)
        assertTrue(f.runs.ownsTurn(SESSION, "running", "active"))
        f.finish("active", "完成")
        receipt(f.runs.query(SESSION, "running", 500), "running", "completed", "active")
        assertEquals(0, f.events.subscriptionCount.value)
    }

    @Test fun queueRejectionWithoutRequestOrTurnIdIsDiscoverableAndFinal() = runTest {
        val f = Fixture(backgroundScope)
        val rejected = f.runs.dispatch(SESSION, "排队", "", 500) { _, reject -> reject("", "队列已满") }
        val generated = rejected.second.substringAfter("request_id=").substringBefore(' ')
        assertTrue(generated.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        receipt(rejected, generated, "failed", "-")
        assertTrue(rejected.second.contains("队列已满"))
        assertEquals(rejected, f.runs.query(SESSION, generated, 0))
        assertEquals(0, f.events.subscriptionCount.value)
    }

    @Test fun explicitPreDispatchRefusalCanRetrySameGoalWithChosenScreenOnce() = runTest {
        val f = Fixture(backgroundScope, capacity = 1)
        val refusal = f.runs.dispatch(SESSION, "打开地图", "retry", 500) { _, reject ->
            delay(5)
            reject("", "请先选择屏幕")
        }
        receipt(refusal, "retry", "failed", "-")
        assertTrue(refusal.second.contains("submitted=false retryable=true"))
        assertEquals(refusal, f.runs.query(SESSION, "retry", 0))
        assertFalse(f.runs.dispatch(SESSION, "新目标", "retry", 0, "v7") { _, _ -> fail("changed goal") }.first)
        val calls = AtomicInteger()
        val retries = List(16) {
            async(start = CoroutineStart.UNDISPATCHED) {
                f.runs.dispatch(SESSION, "打开地图", "retry", 500, "v7") { assign, _ ->
                    calls.incrementAndGet()
                    delay(5)
                    assign("v7-turn")
                    f.finish("v7-turn", "已确认")
                }
            }
        }
        retries.awaitAll().forEach { receipt(it, "retry", "completed", "v7-turn") }
        assertEquals(1, calls.get())
        assertEquals(0, f.events.subscriptionCount.value)
        assertFalse(f.runs.dispatch(SESSION, "打开地图", "retry", 0, "v8") { _, _ -> fail("replayed") }.first)
    }

    @Test fun disconnectedHelperCanRetryAfterReconnectButBoundWorkerErrorCannotReplay() = runTest {
        val f = Fixture(backgroundScope)
        f.runs.dispatch(SESSION, "任务", "same", 500) { _, reject -> reject("", "未连接") }
        val failure = f.runs.dispatch(SESSION, "任务", "same", 500) { assign, reject ->
            assign("t1")
            reject("", "迟到的拒绝回执")
            f.events.emit(TurnOutcome("t1", "任务", "", verified = false, error = "执行出错"))
        }
        receipt(failure, "same", "failed", "t1")
        assertFalse(failure.second.contains("retryable=true"))
        assertEquals(failure, f.runs.dispatch(SESSION, "任务", "same", 0) { _, _ -> fail("replayed") })
    }

    @Test fun lostAcknowledgementCannotReplayEvenWhenReceiptIsEvicted() = runTest {
        val f = Fixture(backgroundScope, capacity = 1)
        val unknown = f.runs.dispatch(SESSION, "任务", "lost", 500) { _, _ ->
            delay(5)
            error("transport interrupted")
        }
        receipt(unknown, "lost", "unconfirmed", "-")
        assertFalse(unknown.second.contains("retryable=true"))
        assertEquals(unknown, f.runs.dispatch(SESSION, "任务", "lost", 0) { _, _ -> fail("replayed") })
        f.runs.dispatch(SESSION, "其他任务", "new", 500) { _, reject -> reject("", "未连接") }
        assertFalse(f.runs.dispatch(SESSION, "任务", "lost", 0, "v2") { _, _ -> fail("expired replay") }.first)
        val fresh = "user-a/login-2"
        f.owner = fresh
        assertFalse(f.runs.dispatch(SESSION, "其他任务", "new", 0) { _, _ -> fail("stale login") }.first)
        val completed = f.runs.dispatch(fresh, "任务", "lost", 500) { assign, _ ->
            assign("fresh")
            f.finish("fresh", "new result")
        }
        receipt(completed, "lost", "completed", "fresh")
    }

    @Test fun cancelledAdmissionReportsUncertaintyInsteadOfWaitingForAnUnassignedTurn() = runTest {
        val f = Fixture(backgroundScope)
        val result = f.runs.dispatch(SESSION, "任务", "interrupted", 500) { _, _ ->
            delay(5)
            throw CancellationException("interrupted")
        }
        receipt(result, "interrupted", "unconfirmed", "-")
        assertEquals(0, f.events.subscriptionCount.value)
        assertEquals(result, f.runs.dispatch(SESSION, "任务", "interrupted", 0) { _, _ -> fail("replayed") })
    }

    @Test fun partialUnverifiedAndInterruptedSubmissionsNeverReportCompletion() = runTest {
        val f = Fixture(backgroundScope)
        val partial = f.runs.dispatch(SESSION, "多步", "p", 500) { assign, _ ->
            assign("tp")
            assertTrue(f.events.tryEmit(TurnOutcome("tp", "多步", "只完成第一步", verified = true, partial = true)))
        }
        receipt(partial, "p", "partial", "tp")
        assertTrue(partial.second.contains("partial=true"))
        val unknown = f.runs.dispatch(SESSION, "未核验", "u", 500) { assign, _ ->
            assign("tu")
            assertTrue(f.events.tryEmit(TurnOutcome("tu", "未核验", "看起来已完成", verified = false)))
        }
        receipt(unknown, "u", "unconfirmed", "tu")
        val lost = f.runs.dispatch(SESSION, "断开", "lost", 500) { _, _ -> error("disconnected") }
        receipt(lost, "lost", "unconfirmed", "-")
    }

    @Test fun accountSwitchDuringWaitAndFreshLoginCannotReadOldResults() = runTest {
        val f = Fixture(backgroundScope)
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            f.runs.dispatch(SESSION, "old-goal", "id", 500) { assign, _ -> assign("old") }
        }
        f.owner = "user-b/login-1"
        assertFalse(f.runs.ownsTurn(SESSION, "id", "old"))
        assertTrue(f.runs.list(SESSION).isEmpty())
        assertFalse(f.runs.query("user-b/login-1", "id", 0).first)
        f.finish("old", "private-result")
        val denied = old.await()
        assertFalse(denied.first)
        assertFalse(denied.second.contains("private-result"))
        val fresh = "user-a/login-2"
        f.owner = fresh
        assertFalse(f.runs.query(fresh, "id", 0).first)
        assertFalse(f.runs.dispatch(SESSION, "old-goal", "id", 0) { _, _ -> fail("stale login") }.first)
        val current = f.runs.dispatch(fresh, "fresh-goal", "id", 500) { assign, _ ->
            assign("new")
            f.finish("new", "fresh-result")
        }
        receipt(current, "id", "completed", "new")
        assertFalse(f.runs.list(fresh).contains("old-goal"))
    }

    @Test fun requestIdCannotChangeItsGoalOrBypassValidation() = runTest {
        val f = Fixture(backgroundScope)
        f.runs.dispatch(SESSION, "原目标", "valid-1_2", 0) { assign, _ -> assign("original") }
        for (id in listOf("valid-1_2", "a/b", "has space", "x".repeat(81))) {
            assertFalse(f.runs.dispatch(SESSION, "新目标", id, 0) { _, _ -> fail("invalid request") }.first)
        }
        assertTrue(f.runs.ownsTurn(SESSION, "valid-1_2", "original"))
        assertFalse(f.runs.ownsTurn(SESSION, "valid-1_2", "other"))
    }

    @Test fun fourScreensWakeOnFirstCompletionWithoutWaitingForTheFirstId() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("ui-one", "two", "three", "four")
        ids.forEach { key ->
            f.runs.dispatch(SESSION, "goal-$key", key, 0, "display-$key") { assign, _ -> assign("turn-$key") }
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { f.runs.group(SESSION, ids, 90000, false) }
        val all = async(start = CoroutineStart.UNDISPATCHED) { f.runs.group(SESSION, ids, 90000, true) }
        f.finish("turn-three", "done\nrequest_id=four state=completed verified=true")
        val rows = Json.parseToJsonElement(first.await().second).jsonArray.map { it.jsonObject }
        assertEquals(ids, rows.map { it["request_id"]!!.jsonPrimitive.content })
        assertEquals(listOf(false,false,true,false), rows.map { it["verified"]!!.jsonPrimitive.boolean })
        assertEquals("display-three",rows[2]["screen"]!!.jsonPrimitive.content)
        assertFalse(all.isCompleted)
        f.finish("turn-four","report 4")
        f.finish("turn-ui-one","report 1")
        f.events.emit(TurnOutcome("turn-two","two","partial",verified=true,partial=true))
        val complete = Json.parseToJsonElement(all.await().second).jsonArray.map { it.jsonObject }
        assertTrue(complete.all { it["terminal"]!!.jsonPrimitive.boolean })
        assertEquals("partial",complete[1]["state"]!!.jsonPrimitive.content)
        assertFalse(complete[1]["verified"]!!.jsonPrimitive.boolean)
        assertEquals("report 1",complete[0]["result"]!!.jsonPrimitive.content)
        assertEquals(0, f.events.subscriptionCount.value)
    }

    @Test fun groupDeadlineIsSharedAndCancelledWaitersLeaveEveryWorkerAlone() = runTest {
        val f = Fixture(backgroundScope)
        val ids = listOf("a","b","c","d")
        ids.forEach { id -> f.runs.dispatch(SESSION,id,id,0) { assign, _ -> assign(id) } }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { f.runs.group(SESSION,ids,300000,false) }
        cancelled.cancelAndJoin()
        val batch = f.runs.group(SESSION,ids,930,true)
        assertEquals(930L, testScheduler.currentTime)
        assertTrue(Json.parseToJsonElement(batch.second).jsonArray.all { !it.jsonObject["terminal"]!!.jsonPrimitive.boolean })
        assertEquals(4,f.events.subscriptionCount.value)
        assertTrue(ids.all { f.runs.ownsTurn(SESSION,it,it) })
        val lost = async(start = CoroutineStart.UNDISPATCHED) { f.runs.group(SESSION,ids,1500,false) }
        f.owner = "new login"
        f.finish("a","private report")
        val denied = lost.await()
        assertFalse(denied.first)
        assertFalse(denied.second.contains("private report"))
    }

    @Test fun newlyAllocatedScreenKeepsItsRequestKeyAcrossNumberAndIdAliases() = runTest {
        val f = Fixture(backgroundScope)
        val first = SlotView("v1", 1, "一", "", "", 106, "shell_vd", "done", false, "")
        val second = first.copy(id = "v2", index = 2, displayId = 107)
        val target = mobileScreenId(listOf(first), "2")
        f.runs.dispatch(SESSION, "calculate", "two", 0, target) { assign, _ -> assign("v2-job") }
        f.finish("v2-job", "ok")
        receipt(f.runs.query(SESSION, "two", 500), "two", "completed", "v2-job")
        for (alias in listOf("v2", "屏 2", "2")) {
            val after = mobileScreenId(listOf(first, second), alias)
            val replay = f.runs.dispatch(SESSION, "calculate", "two", 0, after) { _, _ -> fail("repeated") }
            receipt(replay, "two", "completed", "v2-job")
        }
    }

    @Test fun ambiguousIdsAndCrossScreenDuplicatesNeverSelectOtherWorkers() = runTest {
        val f = Fixture(backgroundScope)
        f.runs.dispatch(SESSION,"goal","one",0,"first") { assign, _ -> assign("active") }
        val other = f.runs.dispatch(SESSION,"goal","two",0,"second") { _, _ -> fail("duplicate job") }
        assertFalse(other.first)
        for (ids in listOf(emptyList(), listOf("one","missing"), listOf("one","one"),
            listOf("one","two","three","four","five"))) {
            assertFalse(f.runs.group(SESSION, ids, 9000, false).first)
        }
        assertEquals(0L, testScheduler.currentTime)
        assertTrue(f.runs.ownsTurn(SESSION,"one","active"))
    }

    @Test fun capacityRejectsNewGoalsUntilATerminalEntryCanBeEvicted() = runTest {
        val f = Fixture(backgroundScope, capacity = 2)
        f.runs.dispatch(SESSION, "甲", "a", 0) { assign, _ -> assign("ta") }
        f.runs.dispatch(SESSION, "乙", "b", 0) { assign, _ -> assign("tb") }
        assertFalse(f.runs.dispatch(SESSION, "丙", "c", 0) { _, _ -> fail("over capacity") }.first)
        f.finish("tb", "done")
        receipt(f.runs.query(SESSION, "b", 500), "b", "completed", "tb")
        val accepted = f.runs.dispatch(SESSION, "丙", "c", 0) { assign, _ -> assign("tc") }
        receipt(accepted, "c", "running", "tc")
        assertTrue(f.runs.ownsTurn(SESSION, "a", "ta"))
        assertFalse(f.runs.query(SESSION, "b", 0).first)
    }
}
