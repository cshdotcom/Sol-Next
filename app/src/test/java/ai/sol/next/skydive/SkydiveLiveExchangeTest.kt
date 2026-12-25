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
        override fun queueSize() = 0L
        override fun close(code: Int, reason: String?): Boolean {
            finished = true
            return true
        }
        override fun cancel() { canceled = true }
    }

    private suspend fun Socket.open(backend: LiveVideoBackend = LiveVideoBackend.OPENAI_REALTIME) =
        SkydiveLiveVideoChannel(backend, "https://test.invalid", "dummy", "model", "system", this)
            .also { assertTrue(it.connect()) }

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
