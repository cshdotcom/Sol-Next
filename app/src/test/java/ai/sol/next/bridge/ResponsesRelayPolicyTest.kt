// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.SolEmbeddedAgentRuntime.ResponsesSession
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ResponsesRelayPolicyTest {
    private val route = PrimaryRouteSnapshot("https://relay.invalid/g/v1","test-a","team/vendor/model","newapi")
    private val request = Json.parseToJsonElement("""{"stream":true,"store":false,"input":"hello"}""").jsonObject
    private val missing = """{"error":{"code":"unsupported_endpoint","message":"Responses API is not supported"}}"""
    private val failure = """{"error":{"type":"server_error","message":"Temporary failure"}}"""
    private val json = "application/json".toMediaType()

    @get:org.junit.Rule val dir = org.junit.rules.TemporaryFolder()

    @Test fun confirmedFallbackPersistsAcrossCliProcessesAndSelfCorrectsWhenTheProviderChanges() {
        for (status in listOf(404, 503)) {
            val cache = VerifiedRelayRoutes(dir.newFolder())
            fun selection() = cache.Selection("uid/profile", route)
            val first = ResponsesSession(route)
            var complete: ((Boolean) -> Unit)? = null
            assertFalse(first.forward(request, route, ByteArrayOutputStream(), false,
                routeHint = selection(), onChatTrial = { complete = it }) { reply(it, status) })
            assertNull(selection().preferred)
            checkNotNull(complete)(true)
            assertEquals(Gateway.PROTO_OPENAI, selection().preferred)
            val next = ResponsesSession(route)
            val chat = selection()
            assertFalse(next.forward(request, route, ByteArrayOutputStream(), false, routeHint = chat) {
                error("A verified Chat route must not probe Responses on restart")
            })
            for (key in listOf("previous_response_id", "conversation")) {
                val state = JsonObject(request + (key to JsonPrimitive("existing")))
                assertTrue(next.forward(state, route, ByteArrayOutputStream(), false, routeHint = chat) {
                    assertTrue(it.url.encodedPath.endsWith("/responses"))
                    reply(it)
                })
            }
            val other = route.copy(apiKey = "test-b")
            assertTrue(ResponsesSession(other).forward(request, other, ByteArrayOutputStream(), false, routeHint = chat) {
                reply(it, 401)
            })
            assertEquals(Gateway.PROTO_OPENAI, selection().preferred)
            chat.rejected(Gateway.PROTO_OPENAI)
            assertNull(selection().preferred)
            val done = """{"id":"resp_12","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
            assertTrue(next.forward(request, route, ByteArrayOutputStream(), false,
                afterChatRejection = true, routeHint = chat) { reply(it, 200, done) })
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, selection().preferred)
            assertTrue(first.forward(request, route, ByteArrayOutputStream(), false, routeHint = selection()) {
                reply(it, 200, done)
            })
        }
    }

    @Test fun catalogEvidenceIsModelSpecificAndAmbiguousErrorsDoNotBecomeLongTermDecisions() {
        val cache = VerifiedRelayRoutes(dir.newFolder())
        val declared = Gateway.ModelMetadata(route.model, advertisedWire = Gateway.PROTO_OPENAI)
        val session = ResponsesSession(route)
        fun selection() = cache.Selection("uid/profile", route)
        assertFalse(session.forward(request, route, ByteArrayOutputStream(), false, declared, routeHint = selection()) {
            error("The catalog explicitly declared Chat")
        })
        assertTrue(session.forward(request, route, ByteArrayOutputStream(), false, declared.copy(id = "model"),
            turnId = "first", routeHint = selection()) { reply(it, text = failure) })
        assertFalse(session.forward(request, route, ByteArrayOutputStream(), false, turnId = "second",
            routeHint = selection(), onChatTrial = { it(true) }) { error("Expected one unverified Chat trial") })
        assertNull(selection().preferred)
        val fresh = ResponsesSession(route)
        assertFalse(fresh.forward(request, route, ByteArrayOutputStream(), false, routeHint = selection(),
            onChatTrial = { it(false) }) { reply(it) })
        assertNull(selection().preferred)
    }

    @Test fun onlyExplicitRejectionOfTheRequestedPathAllowsAnotherAdapter() {
        val chat = post.newBuilder().url(route.baseUrl + "/chat/completions").build()
        val miss = "Cannot POST /g/v1/chat/completions"
        assertFalse(ResponsesRelayPolicy.missingPath(404, miss))
        assertFalse(ResponsesRelayPolicy.missingPath(404, "Cannot POST /g/v1/responses", chat = true))
        reply(chat, 404, miss).use { assertTrue(ResponsesRelayPolicy.missingChatEndpoint(it)) }
        reply(chat, 404, miss).newBuilder().header("Retry-After", "60").build().use {
            assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it))
        }
        for (body in listOf(
            """{"error":{"code":"model_not_found"}}""",
            """{"usage":{},"error":{"code":"route_not_found"}}""",
            """{"error":{"accepted":true,"code":"unsupported_endpoint"}}""",
            "Not Found", "No access", "Cannot POST /g/v1/responses",
        )) reply(chat, 404, body).use { assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it)) }
    }

    @Test fun chatFirstCanRecoverToResponsesButOnlyCachesACompleteReplyForTheSameRoute() {
        val typed = route.copy(protocol = "auto_chat")
        val done = """{"id":"resp_12","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
        val terminal = "data: {\"type\":\"response.completed\",\"response\":$done}\n\n"
        for ((body, valid) in listOf(
            done to true, terminal to true,
            "data: {\"type\":\"response.failed\",\"response\":{\"id\":\"resp_12\",\"status\":\"failed\"}}\n\n" to false,
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n" to false,
        )) {
            var now = 0L
            val session = ResponsesSession(typed) { now }
            assertFalse(session.usesNative(typed))
            assertTrue(session.forward(request, typed, ByteArrayOutputStream(), false, afterChatRejection = true) {
                assertEquals("/g/v1/responses", it.url.encodedPath)
                reply(it, 200, body, if (body == done) "application/json" else "text/event-stream")
            })
            assertEquals(valid, session.usesNative(typed))
            assertFalse(session.usesNative(typed.copy(apiKey = "another")))
            now = TimeUnit.MINUTES.toNanos(5)
            assertFalse(session.usesNative(typed))
        }
    }
    private val post = Request.Builder().url(route.baseUrl + "/responses").post(request.toString().toRequestBody(json)).build()
    private fun reply(req: Request = post, code: Int = 500, text: String = missing, mime: String = "application/json") =
        Response.Builder().request(req).code(code).message("fixture").protocol(Protocol.HTTP_1_1)
            .body(text.toResponseBody(mime.toMediaType())).build()

    @Test fun distinguishesPathRejectionsFromAmbiguousFailuresAndDoesNotConsumeBody() {
        for (status in listOf(500, 502, 503)) {
            reply(code = status).use {
                assertTrue(ResponsesRelayPolicy.rejectedPath(it))
                assertEquals(missing, it.body!!.string())
            }
            reply(code = status, text = failure).use {
                assertEquals(ResponsesRelayPolicy.Decision.NEXT_TURN, ResponsesRelayPolicy.classify(it))
            }
            reply(code = status, text = "Cannot POST /v1/responses", mime = "text/plain").use {
                assertTrue(ResponsesRelayPolicy.rejectedPath(it))
            }
        }
        for (body in listOf(
            """{"error":{"code":"unsupported_endpoint","message":"upstream failed after action"}}""",
            """{"error":{"code":"unsupported_endpoint","param":"tools[1]"}}""",
            """{"error":{"code":"unsupported_endpoint","message":"insufficient quota"}}""",
            """{"error":{"type":"server_error","message":"权限不足"}}""",
            """{"error":{"code":"server_error","retryable":false}}""",
            """{"error":{"code":"unsupported_endpoint","charged":true}}""",
            """{"error":{"code":"unsupported_endpoint","accepted":true}}""",
            """{"output":[],"error":{"code":"unsupported_endpoint"}}""",
            """{"error":{"code":"unsupported_endpoint","usage":{}}}""",
            """{"error":{"code":"unsupported_endpoint","partial":"no"}}""",
            """{"status":"completed","error":{"code":"unsupported_endpoint"}}""",
            """{"error":{"message":"Responses API is unavailable"}}""",
            "<h1>Unsupported endpoint</h1>", "invalid", "", " ".repeat(16500) + missing,
        )) reply(text = body).use { assertEquals(body.take(100), ResponsesRelayPolicy.Decision.KEEP, ResponsesRelayPolicy.classify(it)) }
        for (r in listOf(reply(code = 429), reply(code = 401), reply(code = 504),
            reply(mime = "text/event-stream"), reply(post.newBuilder().url(route.baseUrl+"/chat/completions").build()),
            reply().newBuilder().header("Retry-After","1").build(),
            reply().newBuilder().header("x-should-retry","false").build())) {
            r.use { assertEquals(ResponsesRelayPolicy.Decision.KEEP, ResponsesRelayPolicy.classify(it)) }
        }
    }

    @Test fun relaySwitchesOnlyAfterAProvenRejectionAndLearnsOnlyFromCompleteReplies() {
        for (mode in listOf("auto", "newapi", "sub2api")) {
            var now = 0L
            val selected = route.copy(protocol = mode)
            val session = ResponsesSession(selected) { now }
            var posts = 0
            fun attempt(current: PrimaryRouteSnapshot, expectNative: Boolean, ok: Boolean) {
                val out = ByteArrayOutputStream()
                var result: ((Boolean) -> Unit)? = null
                val n = posts
                assertFalse(session.forward(request,current,out,false,onChatTrial = { result = it }) {
                    posts++
                    assertEquals("/g/v1/responses", it.url.encodedPath)
                    reply(it)
                })
                assertEquals(if (expectNative) 1 else 0, posts - n)
                assertEquals(0,out.size())
                checkNotNull(result)(ok)
            }
            attempt(selected,true,false)
            attempt(selected,true,true)
            attempt(selected,false,true)
            assertTrue(session.usesNative(selected))
            now = TimeUnit.MINUTES.toNanos(5)
            attempt(selected,true,true)
            attempt(selected.copy(apiKey = "test-b"),true,true)
            attempt(selected,true,true)
            assertTrue(ResponsesSession(selected).usesNative(selected))
        }
    }

    @Test fun serverErrorDoesNotResendAndOnlyTriesChatOnADifferentUserTurn() {
        var now = 0L
        val session = ResponsesSession(route) { now }
        var calls = 0
        fun requestTurn(turn: String?, doc: JsonObject, native: Boolean) {
            val out = ByteArrayOutputStream()
            val before = calls
            var finish: ((Boolean) -> Unit)? = null
            assertEquals(native,session.forward(doc, route, out, false, turnId = turn, onChatTrial = { finish = it }) {
                calls++
                reply(it, text = failure)
            })
            assertEquals(if (native) 1 else 0, calls - before)
            if (native) {
                assertNull(finish)
                assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 500"))
            } else checkNotNull(finish)(true)
        }
        requestTurn(null, request, true)
        requestTurn("t1", request, true)
        requestTurn("t1", request, true)
        requestTurn("tool", Json.parseToJsonElement("""{"input":[{"type":"function_call_output","output":"ok"}]}""").jsonObject,true)
        requestTurn("t2", request, false)
        requestTurn("t3", request, false)
        now += TimeUnit.MINUTES.toNanos(6)
        requestTurn("t4", request, true)
        now += TimeUnit.SECONDS.toNanos(61)
        requestTurn("t5", request, true)
    }

    @Test fun neverConvertsExplicitOrStatefulNativeRequests() {
        val session = ResponsesSession(route)
        var finish: ((Boolean) -> Unit)? = null
        assertFalse(session.forward(request,route,ByteArrayOutputStream(),false,onChatTrial = {finish=it}) { reply(it) })
        checkNotNull(finish)(true)
        for (extra in listOf(
            """"previous_response_id":"resp_x"""", """"conversation":"c"""", """"background":true""",
            """"store":true""", """"prompt":{"id":"p"}""", """"tool_choice":"none"""",
            """"tool_choice":{"type":"function","name":"read"}""",
            """"input":[{"type":"computer_call_output"}]""", """"input":[{"type":"item_reference"}]""",
        )) {
            val doc = JsonObject(request + Json.parseToJsonElement("{$extra}").jsonObject)
            for (s in listOf(session, ResponsesSession(route)))
                assertTrue(extra,s.forward(doc,route,ByteArrayOutputStream(),false) { reply(it) })
        }
        for (r in listOf(route.copy(protocol = "openai_responses"),route.copy(isBuiltInCharity = true),
            route.copy(baseUrl = "https://api.openai.com/v1"))) {
            assertTrue(ResponsesSession(r).forward(request,r,ByteArrayOutputStream(),false) { reply(it) })
        }
    }

    @Test fun explicitRefusalDoesNotMultiplyTransportRetries() {
        var posts = 0
        MobileModelRecovery.sendWithDelay(post,{true},{_,_,_->},{fail("unnecessary delay")}) {
            posts++
            reply(it,502,"""{"error":{"code":"unsupported_endpoint","sent":false}}""")
        }.use { assertTrue(ResponsesRelayPolicy.rejectedPath(it)) }
        assertEquals(1,posts)
    }

    @Test fun onlyOneConcurrentTurnClaimsAWeakSuggestion() {
        val prefs = RelayChatPreference { 10L }
        val key = ResponsesSession.RouteKey.of(route)
        prefs.suggestNext(key,"original")
        val winners = AtomicInteger()
        val start = CountDownLatch(1)
        val workers = List(24) { n -> thread {
            start.await()
            if (prefs.preferChat(key,"t$n",request) { }) winners.incrementAndGet()
        } }
        start.countDown()
        workers.forEach { it.join(3000); assertFalse(it.isAlive) }
        assertEquals(1,winners.get())
        val stale = prefs.begin(key)
        val live = prefs.begin(key)
        live(true)
        stale(false)
        assertTrue(prefs.preferChat(key,"next",request) {})
        for (other in listOf(route.copy(baseUrl="https://relay.invalid/other/v1"),route.copy(model="other/vendor/model"),
            route.copy(apiKey="new"),route.copy(protocol="auto")))
            assertFalse(prefs.preferChat(ResponsesSession.RouteKey.of(other),"next",request) {})
    }

    @Test fun truncatedStreamIsNotProofThatTheChatAdapterWorks() {
        val prefix = """data: {"choices":[{"index":0,"delta":{"content":"part"},"finish_reason":null}]}""" + "\n\n"
        val end = """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
        for (complete in listOf(false,true)) {
            val delivery = ManagedResponsesStream.Delivery()
            val out = ByteArrayOutputStream()
            ManagedResponsesStream.forwardChat(Buffer().writeUtf8(prefix + if(complete) end else ""),
                out, route.model, request, delivery)
            assertEquals(complete,delivery.completed)
            assertTrue((if (complete) "response.completed" else "response.failed") in out.toString("UTF-8"))
        }
    }
}
