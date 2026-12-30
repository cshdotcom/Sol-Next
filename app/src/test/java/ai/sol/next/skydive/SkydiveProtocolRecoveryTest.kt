/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import ai.sol.next.skydive.SolPeerConnectionRecovery.Decision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveProtocolRecoveryTest {
    private class Fixture {
        var activity = 0
        var sequence = 0L
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val receipts = mutableListOf<JSONObject>()
        var dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit = { _, _, done -> done(true) }
        val engine = SolSkydiveProtocolEngine(
            send = { raw -> JSONObject(raw).optJSONArray("results")?.getJSONObject(0)?.let(receipts::add) },
            activate = {}, end = { error("unexpected termination: $it") },
            dispatch = { method, params, done -> calls += method to params; dispatch(method, params, done) },
            scheduleDelay = { _, _ -> ({}) }, activity = { activity++ },
        )

        suspend fun connect() {
            engine.start("voice", "", true)
            engine.onDataChannelMessage("""{"type":"session.created","session":{"id":"voice"}}""")
            engine.onFrame(7, 100, 100, 540, 1200)
        }

        suspend fun batch(vararg commands: JSONObject, stamp: Long? = 100L) {
            val updates = JSONArray()
            commands.forEachIndexed { i, command ->
                val update = JSONObject().put("op", "ready").put("command_id", "$sequence-$i").put("command", command)
                if (stamp != null) update.put("input_video_capture_ntp_ms", stamp)
                updates.put(update)
            }
            engine.onDataChannelMessage(JSONObject().put("type", "computer.commands").put("batch_seq", sequence++)
                .put("updates", updates).toString())
        }
    }

    private fun typing() = JSONObject().put("type", "computer.text").put("text", "上海")

    @Test fun telemetryDoesNotResetIdleButSpeechAndCommandsDo() = runBlocking {
        val f = Fixture()
        f.connect()
        repeat(10) { f.engine.onDataChannelMessage("""{"type":"telemetry.frame"}""") }
        assertEquals(0, f.activity)
        f.engine.onDataChannelMessage("""{"type":"input_audio_buffer.speech_started"}""")
        f.engine.onDataChannelMessage("""{"type":"output_audio_buffer.started"}""")
        f.batch(typing())
        assertEquals(3, f.activity)
        assertEquals(1, f.calls.size)
    }

    @Test fun explicitStaleOrMissingFramesCannotBorrowAnotherWindow() = runBlocking {
        val f = Fixture()
        f.connect()
        f.engine.onFrame(8, 101, 101, 540, 1200)
        f.batch(typing(), stamp = 100L)
        f.batch(typing(), stamp = -1L)
        f.engine.interrupt()
        f.batch(typing(), stamp = null)
        assertTrue(f.calls.isEmpty())
        assertEquals(3, f.receipts.size)
        assertTrue(f.receipts.all { it.getString("code") == "stale_context" })
        f.engine.onFrame(8, 102, 102, 540, 1200)
        f.batch(typing(), stamp = 102L)
        assertEquals(8L, f.calls.single().second.getLong("input_window"))
    }

    @Test fun clickCountSurvivesDispatchAndNoReactionStopsDependentSteps() = runBlocking {
        val f = Fixture()
        f.connect()
        f.dispatch = { method, params, done ->
            if (method == "click") params.put("action_diagnostic", "no_ui_change")
            done(method != "click")
        }
        val move = JSONObject("""{"type":"computer.move","x":{"absolute":20},"y":{"absolute":35}}""")
        f.batch(move, JSONObject().put("type", "computer.click").put("click_count", 2), typing())
        assertEquals(listOf("skydive_cursor", "click"), f.calls.map { it.first })
        assertEquals(2, f.calls.last().second.getInt("clicks"))
        assertEquals(7L, f.calls.last().second.getLong("input_window"))
        assertEquals("failed", f.receipts[1].getString("status"))
        assertEquals("no_ui_change", f.receipts[1].getString("code"))
        assertEquals("stale_context", f.receipts[2].getString("code"))
    }

    @Test fun pointerDriftInvalidatesTheBatchAndOldFramesUntilAReobservation() = runBlocking {
        val f = Fixture()
        f.connect()
        f.dispatch = { method, params, done ->
            if (method == "click") params.put("action_diagnostic", "pointer_target_changed")
            done(method != "click")
        }
        val move = JSONObject("""{"type":"computer.move","x":{"absolute":80},"y":{"absolute":125}}""")
        f.batch(move, JSONObject().put("type", "computer.click"), typing())
        f.batch(typing(), stamp = 100L)
        assertEquals(listOf("skydive_cursor", "click"), f.calls.map { it.first })
        assertEquals(4, f.receipts.size)
        assertTrue(f.receipts.drop(1).all { it.getString("code") == "stale_context" })
        f.engine.onFrame(7, 101, 101, 540, 1200)
        f.batch(move, stamp = 101L)
        assertEquals(3, f.calls.size)
        assertEquals("succeeded", f.receipts.last().getString("status"))
    }

    @Test fun nextBatchWaitsForReadbackAndIsInvalidatedByWindowChange() = runBlocking {
        val f = Fixture()
        f.connect()
        val release = CompletableDeferred<(Boolean) -> Unit>()
        f.dispatch = { _, _, done -> if (!release.complete(done)) done(true) }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { f.batch(typing()) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { f.batch(typing()) }
        assertEquals(1, f.calls.size)
        f.engine.onFrame(9, 101, 101, 540, 1200)
        release.await().invoke(true)
        first.join()
        second.join()
        assertEquals(1, f.calls.size)
        assertEquals("stale_context", f.receipts.last().getString("code"))
    }

    @Test fun transportFailureCannotSkipGraceOrObtainTwoAttempts() {
        assertEquals(Decision.KEEP, SolPeerConnectionRecovery.onState("FAILED", true))
        assertEquals(Decision.KEEP, SolPeerConnectionRecovery.onState("CLOSED", true))
        assertEquals("CLOSED", SolPeerConnectionRecovery.effectiveState("CONNECTED", true))
        for (state in listOf("FAILED", "CLOSED", "DISCONNECTED", "CONNECTING")) {
            assertEquals(Decision.RECONNECT, SolPeerConnectionRecovery.onGraceExpired(state))
            assertEquals(Decision.FAIL, SolPeerConnectionRecovery.onGraceExpired(state, true))
            assertTrue(SolPeerConnectionRecovery.canAttemptReconnect(state, false, true, true, false))
            assertFalse(SolPeerConnectionRecovery.canAttemptReconnect(state, true, true, true, false))
            assertFalse(SolPeerConnectionRecovery.canAttemptReconnect(state, false, true, true, true))
        }
    }
}
