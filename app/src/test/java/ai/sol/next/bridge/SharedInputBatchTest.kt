// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SharedScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedInputBatchTest {
    private val first = SharedScreen("start", null, 32, 44, 5, 64, 88, 64, 88, emptyMap(), 100, 7, "")
    private val next = first.copy(nodes = "next", visualSignature = 8, frameEpoch = 6, capturedAtUptimeMs = 140)
    private val tap = SharedScreenAction("tap")
    private val node = SharedScreenAction("node_click", nodeId = 4)
    private val wait = SharedScreenAction("wait", durationMs = 0L)
    private val shot = SharedScreenAction("screenshot")

    @Test fun timedInputCannotOutliveObservationEvenIfAProbeReturnsTrue() {
        val gesture = SharedScreenAction("gesture")
        for (scenario in listOf("expired", "future", "slow probe", "during batch")) {
            var now = when (scenario) { "expired" -> 30_101L; "future" -> 99L; else -> 101L }
            val dispatched = mutableListOf<String>()
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    val actions = if (scenario == "during batch") listOf(tap, wait, gesture) else listOf(gesture)
                    SharedInputBatch.run(actions, first, { now }, { true }, {
                        if (scenario == "slow probe") now += SharedInputBatch.MAX_AGE_MS
                        true
                    }, { fail("stale frame must not be reused"); next }) { action, _ ->
                        dispatched += action.action
                        now += SharedInputBatch.MAX_AGE_MS
                        true
                    }
                }
            }
            assertEquals(if (scenario == "during batch") listOf("tap") else emptyList(), dispatched)
        }
    }

    @Test fun orderSelectionChangesTheScreenAndTheNextTwoInputsAreNotSent() = runBlocking {
        val dispatched = mutableListOf<SharedScreenAction>()
        var reads = 0
        val result = SharedInputBatch.run(listOf(node, wait, tap, node), first, { 155 }, { true },
            { assertSame(first, it); dispatched.isEmpty() }, { reads++; next }) { action, frame ->
            assertSame(first, frame)
            dispatched.add(action)
        }
        assertEquals(listOf(node), dispatched)
        assertEquals(1, reads)
        assertTrue(result.stopped)
        assertSame(next, result.screen)
        assertTrue(result.report.contains("dispatched=1 skipped=2 verified=false"))
    }

    @Test fun staleFirstInputReturnsANewDecisionWithoutDispatch() = runBlocking {
        val result = SharedInputBatch.run(listOf(wait, tap, shot), first, { 155 }, { true }, { false },
            { next }) { _, _ -> error("unexpected dispatch") }
        assertTrue(result.stopped)
        assertTrue(result.report.contains("dispatched=0 skipped=1"))
    }

    @Test fun aReadOnlyBatchNeverClaimsToHaveSentInput() = runBlocking {
        val result = SharedInputBatch.run(listOf(wait, shot), null, { 155 }, { true }, { false },
            { next }) { _, _ -> error("unexpected dispatch") }
        assertSame(next, result.screen)
        assertFalse(result.stopped)
        assertTrue(result.report.isEmpty())
    }

    @Test fun successfulDispatchNeverImpliesTaskCompletion() = runBlocking {
        for (current in listOf(first, next, next.copy(visualSignature = first.visualSignature))) {
            val result = SharedInputBatch.run(listOf(shot, tap, wait), first, { 155 }, { true }, { true },
                { current }) { _, _ -> true }
            assertFalse(result.stopped)
            assertTrue(result.report.contains("dispatched=1"))
            assertTrue(result.report.contains("verified=false"))
            assertTrue(result.report.contains("ui_changed=${first.nodes != current.nodes}"))
            assertTrue(result.report.contains("visual_changed=${first.visualSignature != current.visualSignature}"))
        }
    }

    @Test fun neverAuthorizeAnAmbiguousOrChangedViewportRead() {
        for (invalid in listOf(next.copy(frameEpoch = first.frameEpoch), next.copy(capturedAtUptimeMs = 90),
            next.copy(visualSignature = first.visualSignature), next.copy(sourceWidth = 63),
            next.copy(inputHeight = 87), next.copy(width = 31), next.copy(rotation = 2))) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    SharedInputBatch.run(listOf(tap), first, { 155 }, { true }, { false }, { invalid }) { _, _ ->
                        fail("unexpected dispatch"); false
                    }
                }
            }
        }
    }

    @Test fun expiredRevokedOrProtectedReadsFailClosed() {
        for (reason in listOf("expired", "revoked", "protected")) {
            var active = true
            var reads = 0
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    SharedInputBatch.run(listOf(tap), first, { if (reason == "expired") 30_101 else 155 },
                        { active }, { false }, {
                            reads++
                            check(reason != "protected")
                            if (reason == "revoked") active = false
                            next
                        }) { _, _ -> fail("unexpected dispatch"); false }
                }
            }
            assertEquals(if (reason == "expired") 0 else 1, reads)
        }
    }

    @Test fun aFailedInputIsNeverRetriedOrDescribedAsDrift() {
        var calls = 0
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                SharedInputBatch.run(listOf(tap, node, tap), first, { 155 }, { true }, { true },
                    { fail("unexpected recovery"); next }) { _, _ -> ++calls == 1 }
            }
        }
        assertEquals(2, calls)
        assertTrue(error.message!!.contains("派发结果未知"))
    }

    @Test fun aReadFailureAfterInputRetainsTheCountAndDoesNotExposePageDetails() {
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                SharedInputBatch.run(listOf(tap, wait), first, { 155 }, { true }, { true },
                    { throw IllegalArgumentException("private") }) { _, _ -> true }
            }
        }
        assertTrue(failure.message!!.contains("已派发 1 项输入"))
        assertFalse(failure.message!!.contains("private"))
    }

    @Test fun cancelledInputCannotBeTurnedIntoAnErrorReplyOrRecovery() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                SharedInputBatch.run(listOf(tap), first, { 155 }, { true }, { true },
                    { fail("unexpected recovery"); next }) { _, _ -> throw CancellationException() }
            }
        }
    }
}
