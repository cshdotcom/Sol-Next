package ai.sol.next.dsh

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class DshClientTest {
    private class Host : Dispatcher() {
        val calls = CopyOnWriteArrayList<String>()
        val submitted = CompletableDeferred<Unit>()
        var wrongId = false
        var wrongCookie = false
        var wrongModel = false
        var approve = false
        var waitForCancel = false
        var empty = false
        private lateinit var socket: WebSocket
        private lateinit var events: String
        private lateinit var follow: String
        var decision = ""
        private fun frame(stream: String, json: String) {
            socket.send("""{"type":"item","streamId":"$stream","value":$json}""")
        }
        private fun event(seq: Int, type: String, data: String) {
            frame(follow, """{"type":"event","event":{"type":"$type","seq":$seq,"data":$data}}""")
        }
        fun end(kind: String) = event(3, "turn/end", """{"reason":{"kind":"$kind"}}""")
        private fun finish() {
            if (!empty) {
                frame(follow, """{"type":"assistant-stream","frame":{"chunk":{"type":"text-delta","text":"draft"}}}""")
                event(2, "assistant/message", """{"message":{"content":[{"type":"text","text":"final"}]}}""")
            }
            end("completed")
        }
        private val mux = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val item = Json.parseToJsonElement(text).jsonObject
                val stream = item.getValue("streamId").jsonPrimitive.content
                when (val endpoint = item.getValue("endpoint").jsonPrimitive.content) {
                    "\$events" -> {
                        events = stream
                        calls.add(endpoint)
                        frame(events, """{"type":"ready","clientId":"client"}""")
                    }
                    "session/follow" -> {
                        follow = stream
                        calls.add(endpoint)
                        frame(follow, """{"type":"snapshot"}""")
                    }
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/?token=my-token") {
                calls.add("auth")
                val name = if (wrongCookie) "other" else "dsh-auth-test"
                return MockResponse().setResponseCode(303)
                    .setHeader("Set-Cookie", "$name=test; Path=/; HttpOnly; SameSite=Strict")
                    .setHeader("Location", "http://untrusted.invalid/")
            }
            if (request.getHeader("Cookie") != "dsh-auth-test=test") return MockResponse().setResponseCode(401)
            if (request.path == "/api/remote.mux") return MockResponse().withWebSocketUpgrade(mux)
            val rpc = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            val method = rpc.getValue("method").jsonPrimitive.content
            if (request.path != "/api/$method") return MockResponse().setResponseCode(404)
            calls.add(method)
            val id = if (wrongId) "wrong" else rpc.getValue("rpcId").jsonPrimitive.content
            val value = when (method) {
                "session/create" -> """{"sessionId":"one"}"""
                "session/selectModel" -> if (wrongModel) """{"selected":{"provider":"unknown","model":"m"}}"""
                    else """{"selected":{"provider":"sol-studio","model":"m"}}"""
                "session/list" -> """{"items":[{},{}]}"""
                "session/modelCatalog" -> """{"groups":[{"id":"local","models":[{"id":"model"}]}]}"""
                "session/prompt" -> {
                    submitted.complete(Unit)
                    event(1, "turn/start", "{}")
                    event(1, "turn/start", "{}")
                    if (approve) {
                        frame(events, """{"type":"waterfall","agentId":"one","event":"approval/request","eventId":"evt","request":{"toolName":"publish","reason":"Export?"}}""")
                    } else if (!waitForCancel) finish()
                    """{"accepted":true}"""
                }
                "\$events/result" -> {
                    decision = rpc.getValue("payload").jsonObject.getValue("args").jsonObject
                        .getValue("outcome").jsonObject.getValue("value").jsonPrimitive.content
                    finish()
                    "{}"
                }
                "session/cancel" -> """{"accepted":true}"""
                else -> return MockResponse().setResponseCode(404)
            }
            return MockResponse().setBody("""{"type":"server-response","rpcId":"$id","result":{"ok":true,"value":$value}}""")
        }
    }

    private fun checkHost(test: suspend (Host, DshClient) -> Unit) {
        MockWebServer().use { server ->
            val host = Host()
            server.dispatcher = host
            server.start()
            DshClient("http://127.0.0.1:" + server.port + "/", "my-token").use { client ->
                runBlocking { withTimeout(8_000) { test(host, client) } }
            }
        }
    }

    @Test fun sessionAndModelQueriesReuseCookieAndValidateRpcId() = checkHost { host, api ->
        assertEquals(2, api.sessions())
        assertEquals("local/model", api.models())
        assertEquals(listOf("auth", "session/list", "session/modelCatalog"), host.calls)
        host.wrongId = true
        assertTrue(runCatching { api.sessions() }.exceptionOrNull() is IOException)
    }

    @Test fun unrelatedCookieDoesNotAuthenticate() = checkHost { host, api ->
        host.wrongCookie = true
        assertTrue(runCatching { api.sessions() }.exceptionOrNull() is IOException)
        assertEquals(listOf("auth"), host.calls)
    }

    @Test fun refusesUnexpectedModelBeforePrompting() = checkHost { host, api ->
        host.wrongModel = true
        assertTrue(runCatching { api.run("private task", "m") }.exceptionOrNull() is IOException)
        assertFalse(host.calls.contains("session/prompt"))
    }

    @Test fun rejectsNonLoopbackBeforeSendingCredentials() {
        for (url in listOf("http://192.0.2.5", "http://127.0.0.1@outside.invalid/", "http://127.0.0.1/?token=foo")) {
            assertTrue(runCatching { DshClient(url, "my-token") }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun subscribesBeforePromptAndUsesDurableResultInsteadOfDraft() = checkHost { host, api ->
        val progress = mutableListOf<String>()
        var delta = ""
        val result = api.run("give a plan", "m", onDelta = { delta += it }, onEvent = { progress.add(it) })
        assertEquals("draft", delta)
        assertEquals("final", result)
        assertEquals(listOf("turn/start"), progress)
        assertEquals(listOf("auth", "session/create", "session/selectModel", "\$events", "session/follow", "session/prompt"), host.calls)
    }

    @Test fun onlyApprovesAnExplicitDecisionOnce() = checkHost { host, api ->
        host.approve = true
        api.run("export", approve = { tool, reason -> tool == "publish" && reason == "Export?" })
        assertEquals("allowed-once", host.decision)
    }

    @Test fun unattendedApprovalIsRejected() = checkHost { host, api ->
        host.approve = true
        api.run("export")
        assertEquals("rejected", host.decision)
    }

    @Test fun receiptAndEndWithoutTextAreNotAnAnswer() = checkHost { host, api ->
        host.empty = true
        assertTrue(runCatching { api.run("empty") }.exceptionOrNull() is IOException)
    }

    @Test fun cancellationRequiresDurableEndRatherThanReceipt() = checkHost { host, api ->
        host.waitForCancel = true
        coroutineScope {
            val turn = async { runCatching { api.run("wait") } }
            host.submitted.await()
            assertTrue(api.cancel())
            assertTrue(api.cancel())
            assertEquals(1, host.calls.count { it == "session/cancel" })
            assertTrue(turn.isActive)
            host.end("aborted")
            assertTrue(turn.await().exceptionOrNull() is CancellationException)
            assertFalse(api.cancel())
        }
    }

    @Test fun stopInterruptsAnOpenApprovalWithoutAuthorizingIt() = checkHost { host, api ->
        host.approve = true
        val shown = CompletableDeferred<Unit>()
        coroutineScope {
            val turn = async {
                runCatching { api.run("export", approve = { _, _ -> shown.complete(Unit); awaitCancellation() }) }
            }
            shown.await()
            assertTrue(api.cancel())
            host.end("aborted")
            assertTrue(turn.await().exceptionOrNull() is CancellationException)
            assertEquals("", host.decision)
        }
    }
}
