/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkydiveLiveExchangeTest {
    private class Socket : WebSocket, WebSocket.Factory {
        val sent = mutableListOf<String>()
        var canceled = false
        var finished = false
        var onSend: (String) -> Unit = {}
        private lateinit var listener: WebSocketListener
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            receive("""{"type":"session.updated","setupComplete":{}}""")
            return this
        }
        fun receive(text: String) = listener.onMessage(this, text)
        override fun request(): Request = error("unexpected request")
        override fun send(text: String): Boolean {
            sent.add(text)
            onSend(text)
            return true
        }
        override fun send(bytes: ByteString): Boolean = error("unexpected binary send")
        var buffered = 0L
        override fun queueSize() = buffered
        override fun close(code: Int, reason: String?): Boolean {
            finished = true
            return true
        }
        override fun cancel() { canceled = true }
    }

    private suspend fun Socket.open(backend: LiveVideoBackend = LiveVideoBackend.OPENAI_REALTIME) =
        SkydiveLiveVideoChannel(backend, "https://test.invalid", "dummy", "model", "system", this)
            .also { assertTrue(it.connect()) }

    @Test fun lastSmallChangeIsPacedDuringWorkWithoutStreamingIdleNoise() = runBlocking {
        for (backend in LiveVideoBackend.entries) {
            val socket = Socket()
            val channel = socket.open(backend)
            val interval = if (backend == LiveVideoBackend.OPENAI_REALTIME) 200L else 333L
            assertTrue(channel.maybePushFrame(1000, 1, 64, true, true) { "YQ==" })
            assertFalse(channel.maybePushFrame(1100, 2, 1, false, false) { error("idle noise") })
            assertEquals(interval - 100, channel.remainingFrameDelay(1100, 2, 1, false, true))
            assertFalse(channel.maybePushFrame(1100, 2, 1, false, true) { error("too soon") })
            assertTrue(channel.maybePushFrame(1000 + interval, 2, 1, false, true) { "Yg==" })
            assertFalse(channel.maybePushFrame(2200, 2, 1, false, true) { error("duplicate") })
            assertFalse(channel.maybePushFrame(2300, 3, 0, false, true) { error("unchanged") })
            channel.close()
        }
    }

    @Test fun newestFrameCarriesForwardDirtyRegionAndDropsRevokedLease() = runBlocking {
        val queue = LiveFrameQueue<Any>()
        val owner = Any()
        queue.offer(owner, 1, 42, true)
        queue.await()
        val old = queue.peek()!!
        for (frame in 2L..144L) queue.offer(owner, frame, 0, false)
        assertFalse(queue.take(old))
        val last = queue.peek()!!
        assertTrue(last.major)
        assertEquals(42, last.cells)
        assertEquals(144L, last.epoch)
        assertTrue(queue.take(last))
        queue.offer(owner, 145, 0, false)
        queue.clear()
        assertFalse(queue.valid(last))
        assertNull(queue.peek())
        queue.offer(Any(), 1L, 2, false)
        queue.await()
        assertFalse(queue.peek()!!.major)
    }

    @Test fun sceneChangeInsidePacingWindowDoesNotNeedAnotherTick() = runBlocking {
        val ws = Socket()
        val video = ws.open()
        assertTrue(video.maybePushFrame(2_000, 10, 10, true, false) { "YQ==" })
        assertEquals(165L, video.remainingFrameDelay(2_015, 11, 10, true, false))
        assertEquals(185L, video.remainingFrameDelay(2_015, 11, 10, false, true))
        assertEquals(105L, video.remainingFrameDelay(2_015, 11, 10, true, true))
        ws.buffered = 1L
        assertEquals(318L, video.remainingFrameDelay(2_015, 11, 10, false, true))
        assertEquals(165L, video.remainingFrameDelay(2_015, 11, 10, true, true))
        ws.buffered = 0L
        assertEquals(485L, video.remainingFrameDelay(2_015, 11, 10, false, false))
        assertEquals(0L, video.remainingFrameDelay(2_180, 11, 10, true, false))
        assertTrue(video.maybePushFrame(2_180, 11, 10, true, false) { "Yg==" })
        assertFalse(video.maybePushFrame(3_000, 9, 10, true, true) { fail("old epoch"); null })
        assertEquals(2L, video.pushedFrameCount.get())
        video.close()
    }

    @Test fun motionlessFinalScreenSurvivesCongestionAndDoesNotReplayOldFrames() = runBlocking {
        val ws = Socket()
        val video = ws.open()
        val queue = LiveFrameQueue<SkydiveLiveVideoChannel>()
        queue.offer(video, 1, 34, true)
        queue.await()
        val a = queue.peek()!!
        assertTrue(queue.take(a))
        ws.buffered = SkydiveLiveVideoProtocol.MAX_SOCKET_QUEUE_BYTES
        assertFalse(video.maybePushFrame(1_000, 1, 34, true, true, onBackpressure = {
            assertTrue(queue.defer(a))
        }) { fail("must not encode when blocked"); null })
        queue.await()
        val b = queue.peek()!!
        assertTrue(queue.take(b))
        ws.buffered = 0
        assertFalse(video.maybePushFrame(1_020, 1, 34, true, true, onBackpressure = {
            assertTrue(queue.defer(b))
        }) {
            for (i in 2L..144L) queue.offer(video, i, 2, false)
            ws.buffered = SkydiveLiveVideoProtocol.MAX_SOCKET_QUEUE_BYTES
            "b2xk"
        })
        val latest = queue.peek()!!
        assertTrue(latest.major)
        assertEquals(144L, latest.epoch)
        assertTrue(queue.take(latest))
        ws.buffered = 0
        assertTrue(video.maybePushFrame(1_050, latest.epoch, latest.cells, latest.major, true) { "bmV3" })
        assertEquals(1L, video.pushedFrameCount.get())
        assertFalse(ws.sent.any { "b2xk" in it })
        queue.clear()
        assertFalse(queue.defer(latest))
        assertNull(queue.peek())
        video.close()
    }

    @Test fun priorityWakeInterruptsPacingWithoutDependingOnFurtherFrames() = runBlocking {
        val q = LiveFrameQueue<Any>()
        val session = Any()
        q.offer(session, 10, 2, false)
        q.await()
        val wait = async(start = CoroutineStart.UNDISPATCHED) { q.awaitPriorityChange(2_000L) }
        q.offer(session, 11, 2, false)
        assertFalse(wait.isCompleted)
        q.offer(session, 12, 40, true)
        kotlinx.coroutines.withTimeout(700L) { wait.await() }
        val old = q.peek()!!
        assertEquals(12L, old.epoch)
        q.offer(Any(), 1, 3, false)
        assertFalse(q.defer(old))
        assertFalse(q.peek()!!.major)
    }

    @Test fun fasterPacingOnlyForActiveDrainedRealtimeSockets() = runBlocking {
        for (backend in listOf(LiveVideoBackend.OPENAI_REALTIME, LiveVideoBackend.GEMINI_LIVE)) {
            val ws = Socket()
            val video = ws.open(backend)
            assertTrue(video.maybePushFrame(1_000, 1, 8, true, false) { "YQ==" })
            val realtime = backend == LiveVideoBackend.OPENAI_REALTIME
            assertFalse(video.maybePushFrame(1_119, 2, 30, true, true) { "YQ==" })
            assertEquals(realtime, video.maybePushFrame(1_120, 2, 30, true, true) { "YQ==" })
            assertFalse(video.maybePushFrame(1_220, 3, 6, false, true) { "YQ==" })
            assertEquals(realtime, video.maybePushFrame(1_320, 3, 6, false, true) { "YQ==" })
            ws.buffered = 5L
            assertEquals(!realtime, video.maybePushFrame(1_460, 4, 30, true, true) { "YQ==" })
            video.close()
        }
    }

    @Test fun overlappingTakeoverCloseAndBackpressureDropEncodedFrames() = runBlocking {
        val ws = Socket()
        val video = ws.open()
        val start = ws.sent.size
        var allowed = true
        assertFalse(video.maybePushFrame(1_000, 1, 5, false, true, { allowed }) {
            allowed = false
            "YQ=="
        })
        assertFalse(video.maybePushFrame(1_100, 2, 5, false, true) {
            ws.buffered = SkydiveLiveVideoProtocol.MAX_SOCKET_QUEUE_BYTES
            "YQ=="
        })
        ws.buffered = 0L
        assertFalse(video.maybePushFrame(1_200, 3, 5, true, true) {
            video.close()
            "YQ=="
        })
        assertEquals(start, ws.sent.size)
        assertEquals(0L, video.pushedFrameCount.get())
    }

    @Test fun timeoutAndCancellationRetireSocketBeforeNextGoal() = runBlocking {
        val old = Socket()
        val a = old.open()
        assertNull(a.executeTurn("A", 15))
        assertTrue(old.canceled)
        assertNull(a.executeTurn("B"))
        val fresh = Socket()
        val b = fresh.open()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { b.executeTurn("B") }
        old.receive("""{"type":"response.output_text.delta","delta":"stale"}""")
        old.receive("""{"type":"response.done"}""")
        assertNull(b.executeTurn("conflict"))
        fresh.receive("""{"type":"response.output_text.delta","delta":"fresh"}""")
        fresh.receive("""{"type":"response.done"}""")
        assertEquals("fresh", waiting.await()?.text)
        val canceled = async(start = CoroutineStart.UNDISPATCHED) { b.executeTurn("cancel") }
        canceled.cancelAndJoin()
        assertTrue(fresh.canceled)
        assertFalse(b.isReady)
    }

    @Test fun realtimeRepliesToEveryIdAndWaitsBeforeRequestingOneContinuation() = runBlocking {
        val ws = Socket()
        val channel = ws.open()
        val initial = async(start = CoroutineStart.UNDISPATCHED) { channel.executeTurn("goal") }
        ws.receive("""{"type":"response.function_call_arguments.done","name":"phone_action","call_id":"a","arguments":"{}"}""")
        ws.receive("""{"type":"response.done","response":{"status":"completed","output":[
            {"type":"function_call","name":"phone_action","call_id":"a","arguments":"{}"},
            {"type":"function_call","name":"phone_action","call_id":"b","arguments":"{}"}]}}""")
        val calls = initial.await()!!.toolCalls
        assertEquals(listOf("a", "b"), calls.map { it.callId })
        ws.sent.clear()
        ws.onSend = {
            if (JSONObject(it).getString("type") == "response.create") {
                ws.receive("""{"type":"response.output_text.delta","delta":"next"}""")
                ws.receive("""{"type":"response.done"}""")
            }
        }
        assertEquals("next", channel.awaitAfterToolResponse(calls, true, "ok", 1, 500)?.text)
        assertEquals(3, ws.sent.size)
        for ((i, call) in calls.withIndex()) {
            val item = JSONObject(ws.sent[i]).getJSONObject("item")
            assertEquals(call.callId, item.getString("call_id"))
            assertEquals(i == 0, JSONObject(item.getString("output")).getBoolean("ok"))
        }
        assertEquals("response.create", JSONObject(ws.sent.last()).getString("type"))
        channel.close()
    }

    @Test fun geminiBatchesEveryToolAndFlushesTerminalOutputs() = runBlocking {
        val ws = Socket()
        val channel = ws.open(LiveVideoBackend.GEMINI_LIVE)
        val first = async(start = CoroutineStart.UNDISPATCHED) { channel.executeTurn("goal") }
        ws.receive("""{"toolCall":{"functionCalls":[{"name":"phone_action","id":"g1","args":{}},
            {"name":"phone_action","id":"g2","args":{}}]}}""")
        val calls = first.await()!!.toolCalls
        assertEquals(listOf("g1", "g2"), calls.map { it.callId })
        channel.finishTools(calls, true, "done", 3)
        assertTrue(ws.finished)
        assertFalse(channel.isReady)
        assertEquals(2, ws.sent.size)
        val replies = JSONObject(ws.sent.last()).getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(2, replies.length())
        for ((i, call) in calls.withIndex()) {
            assertEquals(call.callId, replies.getJSONObject(i).getString("id"))
            assertEquals(i == 0, replies.getJSONObject(i).getJSONObject("response").getBoolean("ok"))
        }
    }

    @Test fun incompleteResponseDoesNotDispatchPartialTool() = runBlocking {
        val ws = Socket()
        val channel = ws.open()
        val turn = async(start = CoroutineStart.UNDISPATCHED) { channel.executeTurn("goal") }
        ws.receive("""{"type":"response.function_call_arguments.done","name":"phone_action","call_id":"a","arguments":"{}"}""")
        ws.receive("""{"type":"response.done","response":{"status":"cancelled"}}""")
        assertNull(turn.await())
        assertFalse(channel.isReady)
    }
}
