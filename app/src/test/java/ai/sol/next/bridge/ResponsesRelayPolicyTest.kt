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
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class ResponsesRelayPolicyTest {
    private val route = PrimaryRouteSnapshot("https://relay.invalid/g/v1","test-a","team/vendor/model","newapi")
    private val request = Json.parseToJsonElement("""{"stream":true,"store":false,"input":"hello"}""").jsonObject
    private val missing = """{"error":{"code":"unsupported_endpoint","message":"Responses API is not supported"}}"""
    private val failure = """{"error":{"type":"server_error","message":"Temporary failure"}}"""
    private val json = "application/json".toMediaType()

    @get:org.junit.Rule val dir = org.junit.rules.TemporaryFolder()

    @Test fun rotatingCredentialsRelearnsTheWireWithoutRestartingOrMixingCatalogSlots() {
        val sessions = SolEmbeddedAgentRuntime.RouteSessions()
        val old = route.copy(protocol = Gateway.PROTO_AUTO_CHAT)
        val rotated = old.copy(apiKey = "test-b")
        val denied = SolEmbeddedAgentRuntime.UpstreamStatus(404, missingChatEndpoint = true)
        val hints = VerifiedRelayRoutes(dir.newFolder("rotated"))
        val hint = hints.Selection("owner", old)
        hint.confirmed(Gateway.PROTO_OPENAI_RESPONSES)
        val stale = hints.Selection("owner", old)
        assertEquals(Gateway.PROTO_OPENAI_RESPONSES, stale.preferred)
        val untouched = sessions.forRequest("other", old)
        for (slot in listOf(null, "relay")) {
            val first = sessions.forRequest(slot, old)
            first.rememberStreamUnsupported(old)
            assertFalse(sessions.forRequest(slot, old).supportsStream(old))
            val next = sessions.forRequest(slot, rotated)
            assertNotSame(first, next)
            assertTrue(next.supportsStream(rotated))
            assertTrue(next.canLearn(rotated))
            assertFalse(next.canLearn(old))
            assertEquals(Gateway.PROTO_OPENAI, next.firstWire(rotated, null, stale))
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, next.afterChatMiss(rotated, next.wire, false, denied))
            assertNull(first.afterChatMiss(rotated, first.wire, false, denied))
            // An MCP list call can still see the original catalog after the hot swap.
            assertFalse(sessions.usesNative(slot, old))
            assertSame(next, sessions.forRequest(slot, rotated))
        }
        assertSame(untouched, sessions.forRequest("other", old))
        assertNotSame(sessions.forRequest(null, rotated), sessions.forRequest("relay", rotated))
    }

    @Test fun refusalPreservesSpecificCodesWithoutDisclosingDetailsOrReplaying() {
        for ((tag, label) in listOf(
            "unknown" to "访问限制", "invalid_api_key" to "身份验证失败", "model_not_allowed" to "未开放当前模型",
            "insufficient_quota" to "额度不足", "rate_limit_exceeded" to "已限流", "context_length_exceeded" to "输入过长",
        )) {
            var sent = 0
            val out = ByteArrayOutputStream()
            assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = request) {
                sent++
                Response.Builder().request(Request.Builder().url("https://relay.invalid/v1/responses").build())
                    .code(403).protocol(Protocol.HTTP_1_1).message("Forbidden")
                    .body("""{"error":{"code":"$tag","message":"private-content insufficient_quota"}}""".toResponseBody(json)).build()
            })
            val wire = out.toString("UTF-8")
            assertEquals(1, sent)
            assertTrue(wire.startsWith("HTTP/1.1 403"))
            assertTrue(label, label in wire)
            assertFalse("private-content" in wire)
        }
    }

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

    @Test fun protocol403NeedsTheMatchingHandlerAndIndependentProofOfNonDispatch() {
        val chat = post.newBuilder().url(route.baseUrl + "/chat/completions").build()
        val proof = """{"error":{"code":"unsupported_protocol","submitted":false,"message":"Responses API is not supported"}}"""
        val other = proof.replace("Responses API", "Chat Completions API")
        reply(code = 403, text = proof).use {
            assertTrue(ResponsesRelayPolicy.rejectedPath(it))
            assertEquals(proof, it.body!!.string())
        }
        reply(chat, 403, other).use { assertTrue(ResponsesRelayPolicy.missingChatEndpoint(it)) }
        reply(chat, 403, proof).use { assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it)) }
        for (body in listOf(
            other, missing, proof.replace("false", "true"), proof.replace("submitted", "accepted"),
            proof.replace("submitted", "charged"), proof.replace("unsupported_protocol", "invalid_api_key"),
            proof.replace("false", "true,\"submitted\":false"), proof.replace("false", "false,\"retryable\":false"),
            proof.replace("false", "false,\"accepted\":true"), proof.replace("false", "false,\"usage\":{}"),
            proof.replace("false", "false,\"charged\":1"), proof.replace("false", "false,\"id\":\"x\""),
            proof.replace("Responses API is not supported", "permission denied"),
            proof.replace("Responses API is not supported", "Responses API is not supported for your region"),
        )) reply(code = 403, text = body).use { assertFalse(body, ResponsesRelayPolicy.rejectedPath(it)) }
        for (name in listOf("X-Charged", "X-Request-ID", "X-Usage", "Retry-After", "Transfer-Encoding", "Content-Encoding",
            "www-authenticate", "Content-Length")) {
            reply(code = 403, text = proof).newBuilder().header(name,"1").build().use {
                assertFalse(name, ResponsesRelayPolicy.rejectedPath(it))
            }
        }
        reply(code = 403, text = proof).newBuilder().addHeader("x-should-retry","false")
            .addHeader("x-should-retry","true").build().use { assertFalse(ResponsesRelayPolicy.rejectedPath(it)) }
        reply(code = 403, text = proof, mime = "text/event-stream").use { assertFalse(ResponsesRelayPolicy.rejectedPath(it)) }
    }

    @Test fun mixedRelayUsesTheSelectedNativeOperationWithoutPostingToResponsesFirst() {
        val metadata = Gateway.parseModelMetadataResponse("""
            {"data":[{"id":"a","endpoints":["/v1/messages"]},{"id":"b","supported_apis":["models.generateContent"]}]}
        """.trimIndent(), route.baseUrl)
        val sessions = SolEmbeddedAgentRuntime.RouteSessions()
        for ((model, expected) in listOf("a" to Gateway.PROTO_ANTHROPIC, "b" to Gateway.PROTO_GEMINI)) {
            val selected = route.copy(model = model)
            val session = sessions.forRequest(null, selected)
            val facts = metadata.single { it.id == model }
            val first = session.firstWire(selected, facts, null)
            assertEquals(expected, first)
            assertFalse(session.forward(request, selected, ByteArrayOutputStream(), false, facts) {
                error("unexpected native Responses call")
            })
            assertEquals(expected, session.effectiveFallbackWire(selected, first))
            session.rememberAutoFallbackWire(selected, expected)
            assertEquals(Gateway.PROTO_OPENAI,
                session.effectiveFallbackWire(selected, Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI))
        }
    }

    @Test fun routeEvidenceRequiresAgreementAndARefusalBeforeDispatch() {
        val chat = post.newBuilder().url(route.baseUrl + "/chat/completions").build()
        for ((req, endpoint, api) in listOf(
            Triple(post, "/v1/responses", "responses"), Triple(chat, "/v1/chat/completions", "chat_completions"),
        )) {
            val isChat = req == chat
            val denied = if (isChat) "Chat Completions API" else "Responses API"
            val other = if (isChat) "Responses API" else "Chat Completions API"
            for (field in listOf(
                """"code":"unsupported_endpoint","endpoint":"$endpoint"""",
                """"code":"${api}_api_not_supported"""",
                """"code":"unsupported_protocol","message":"This model does not support the $denied. Please use $other instead."""",
                """"code":"unsupported_endpoint","message":"当前模型不支持 $denied，请使用 $other 接口。"""",
            )) {
                for (mime in listOf("application/json", "application/problem+json")) {
                    val proof = """{"error":{$field,"dispatched":false}}"""
                    reply(req, 403, proof, mime).use {
                        assertTrue(proof, ResponsesRelayPolicy.rejectedProbePath(it))
                        assertEquals(proof, it.body!!.string())
                    }
                    val wrong = if (isChat) "/v1/responses" else "/v1/chat/completions"
                    for (conflict in listOf(
                        "", ""","dispatched":true""", ""","sent":false,"id":"already-started"""",
                        ""","sent":false,"path":"$wrong"""", ""","sent":false,"path":"https://invalid.example$endpoint"""",
                        ""","sent":false,"type":"model_access_denied"""", ""","sent":false,"charged":true""",
                    )) reply(req, 403, """{"error":{$field$conflict}}""", mime).use {
                        assertFalse("$field $conflict", ResponsesRelayPolicy.rejectedProbePath(it))
                    }
                }
            }
        }
    }

    @Test fun terminalNativeErrorsAreReportedOnceAndNeverExposeUpstreamBodies() {
        for ((status, tag, kind) in listOf(
            Triple(403, "region_restricted", "chat_region"),
            Triple(403, "policy_denied", "chat_policy"),
            Triple(403, "no_available_channel", "chat_channel"),
            Triple(403, "unclassified", "chat_refused"),
            Triple(402, "account_status", "chat_quota"),
            Triple(429, "quota_exhausted", "chat_quota"),
        )) {
            val reports = mutableListOf<Pair<String, Int>>()
            val out = ByteArrayOutputStream()
            var sent = 0
            assertTrue(ResponsesSession(route).forward(request, route, out, false,
                onHttpFailure = { reports.add(it.diagnostic to it.status) }) {
                sent++
                reply(it, status, """{"error":{"code":"$tag","message":"sensitive data"}}""")
            })
            assertEquals(1, sent)
            assertEquals(listOf(kind to status), reports)
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 $status"))
            assertFalse(wire.contains("sensitive data"))
        }
    }

    @Test fun requiredStateAndAnUnconfirmedAttemptNeverLearnAProtocol() {
        val proof = """{"error":{"code":"unsupported_api_type","dispatched":false,"message":"Unsupported endpoint /g/v1/responses"}}"""
        val routes = VerifiedRelayRoutes(dir.newFolder())
        fun hint() = routes.Selection("one", route)
        var attempts = 0
        for (doc in listOf(request, JsonObject(request + ("previous_response_id" to JsonPrimitive("r"))))) {
            val stateful = "previous_response_id" in doc
            var trial: ((Boolean) -> Unit)? = null
            val out = ByteArrayOutputStream()
            val handled = ResponsesSession(route).forward(doc, route, out, false, routeHint = hint(),
                onChatTrial = { trial = it }) { attempts++; reply(it, 403, proof) }
            assertEquals(stateful, handled)
            if (stateful) {
                assertNull(trial)
                assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 403"))
            } else {
                assertEquals(0, out.size())
                checkNotNull(trial)(false)
            }
            assertNull(hint().preferred)
        }
        assertEquals(2, attempts)
    }

    @Test fun negotiationIgnoresInvalidOrAmbiguousValidationErrors() {
        val miss = """{"error":{"code":"unsupported_protocol","message":"The /v1/responses endpoint is not supported. Please use /v1/chat/completions instead."}}"""
        for (code in listOf(400, 404, 422)) {
            assertTrue(ResponsesRelayPolicy.missingPath(code, miss))
            assertFalse(ResponsesRelayPolicy.missingPath(code, miss, chat = true))
            assertTrue(ResponsesRelayPolicy.missingPath(code, miss.replace("responses", "temp")
                .replace("chat/completions", "responses").replace("temp", "chat/completions"), chat = true))
        }
        for (field in listOf("\"usage\":{}", "\"accepted\":true", "\"cost\":0.1", "\"submitted\":true",
            "\"dispatched\":true", "\"retryable\":false", "\"accepted\":true,\"accepted\":false")) {
            val bad = miss.replace("{\"error\":", "{$field,\"error\":")
            assertNull(ModelParameterError.decode(bad))
            assertFalse(ResponsesRelayPolicy.missingPath(400, bad))
        }
        val options = """{"status":400,"error":{"type":"invalid_request_error","code":"unsupported_parameter","param":"stream_options","message":"stream_options is not accepted by this model"}}"""
        assertNotNull(ModelParameterError.decode(options))
        val withTrace = options.replace("{\"status\":", "{\"request_id\":\"max_tokens\",\"status\":")
        assertEquals(ModelParameterError.decode(options, 400, chat = true),
            ModelParameterError.decode(withTrace, 400, chat = true))
        assertTrue(ChatToolPacking.canAdjustParameter(options, 400))
        assertNull(ModelParameterError.decode(options.replace("this model", "this model. Request accepted.")))
        val error = """{"error":{"message":"Unsupported parameter reasoning","param":"reasoning"}}"""
        assertNotNull(ModelParameterError.decode(error))
        assertNull(ModelParameterError.decode(error.dropLast(1)))
        assertNull(ModelParameterError.decode(error.replace("param", "usage")))
        assertFalse(ResponsesRelayPolicy.missingPath(404, "Invalid URL (POST /v1/responses) after an action"))
        assertFalse(ResponsesRelayPolicy.missingPath(400, """{"error":{"code":"unsupported_protocol","type":"authentication_error"}}"""))
    }

    @Test fun reverseRouteAndVendorFallbackStayBoundToTheSelectedAdapter() {
        val chat = post.newBuilder().url(route.baseUrl + "/chat/completions").build()
        for (status in listOf(405, 501)) {
            reply(chat, status, "").use { assertTrue(ResponsesRelayPolicy.missingChatEndpoint(it)) }
        }
        reply(chat, 404, "").use { assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it)) }
        val rejection = "Invalid URL (POST /v1/chat/completions)"
        val traced = reply(chat, 404, rejection).newBuilder().header("X-Request-ID","abc-123").build()
        traced.use {
            assertTrue(ResponsesRelayPolicy.missingChatEndpoint(it))
            assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it.newBuilder().addHeader("X-Request-ID","def").build()))
        }
        for ((model, wire) in listOf("claude-sonnet" to Gateway.PROTO_ANTHROPIC, "gemini-3" to Gateway.PROTO_GEMINI)) {
            val typed = route.copy(model = model)
            val session = ResponsesSession(typed)
            fun choose(code: Int, trial: Boolean, preferResponses: Boolean = false) =
                session.afterChatMiss(typed, Gateway.PROTO_OPENAI, trial,
                    SolEmbeddedAgentRuntime.UpstreamStatus(code, missingChatEndpoint = true, requiresResponses = preferResponses))
            assertEquals(wire, choose(404, true))
            assertNull(choose(403, true))
            assertNull(choose(404, true, true))
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, choose(403, false))
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, choose(400, false, true))
        }
        assertTrue(ResponsesRelayPolicy.missingPath(400, """{"error":{"message":"当前网关不支持 Responses API 接口。"}}"""))
        assertFalse(ResponsesRelayPolicy.missingPath(400, """{"error":{"message":"该账号无权限，当前网关不支持 Responses API 接口。"}}"""))
    }

    @Test fun ambiguousThinkingErrorsDoNotTriggerAnotherInference() {
        val doc = Json.parseToJsonElement("""{"reasoning":{"effort":"high","summary":"auto"}}""").jsonObject
        for (reason in listOf(
            """{"error":{"message":"reasoning failed after tool execution"}}""",
            """{"error":{"message":"invalid value 'high' for reasoning.effort","code":"authentication_error"}}""",
            """{"error":{"message":"reasoning unavailable"}}""",
            """{"error":{"message":"summary processing failed"}}""",
            """{"error":{"message":"reasoning.effort failed with 'high'"}}""",
        )) assertEquals(SolEmbeddedAgentRuntime.NativeReasoningErrorKind.NONE,
            SolEmbeddedAgentRuntime.classifyNativeReasoningError(reason, doc))
        assertEquals(SolEmbeddedAgentRuntime.NativeReasoningErrorKind.EFFORT_VALUE,
            SolEmbeddedAgentRuntime.classifyNativeReasoningError("invalid value 'high' for reasoning.effort", doc))
    }

    @Test fun failedChatTrialDoesNotPoisonTheNextTurn() {
        val hints = VerifiedRelayRoutes(dir.newFolder())
        val session = ResponsesSession(route)
        var requests = 0
        repeat(2) {
            var finish: ((Boolean) -> Unit)? = null
            assertFalse(session.forward(request, route, ByteArrayOutputStream(), false, routeHint = hints.Selection("one", route),
                onChatTrial = { finish = it }) { requests++; reply(it, 404, "Cannot POST /v1/responses") })
            checkNotNull(finish)(false)
            assertTrue(session.usesNative(route))
        }
        assertEquals(2, requests)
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

    private fun chatError(source: Source, size: Long = -1, mime: String = "application/json"): Response {
        val chat = post.newBuilder().url(route.baseUrl + "/chat/completions").build()
        return reply(chat, 422).newBuilder().body(source.buffer().asResponseBody(mime.toMediaType(), size)).build()
    }

    @Test fun nativeErrorCannotHoldTheSocketOrSelectAnotherWireWithAPartialBody() {
        val out = ByteArrayOutputStream()
        var reads = 0
        val limit = Timeout()
        val slow = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                reads++
                assertTrue(limit.hasDeadline())
                assertTrue(limit.deadlineNanoTime() - System.nanoTime() <= TimeUnit.SECONDS.toNanos(2))
                throw java.io.InterruptedIOException("diagnostic timeout")
            }
            override fun timeout() = limit
            override fun close() = Unit
        }
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = request) {
            reply(code = 422).newBuilder().body(slow.buffer().asResponseBody(json)).build()
        })
        assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 422"))
        assertEquals(1, reads)
        assertFalse(limit.hasDeadline())
    }

    @Test fun chunkedRefusalsInformButNeverAuthorizeAnotherPost() {
        val denial = """{"error":{"code":"insufficient_quota","submitted":false}}"""
        for (raw in listOf(denial, denial.dropLast(1), denial + " ".repeat(17000),
            """{"error":{"code":"insufficient_quota","type":"authentication_error"}}""")) {
            val response = chatError(Buffer().writeUtf8(raw)).newBuilder()
                .code(403).header("Transfer-Encoding","chunked").build()
            CcSwitchChatFailover.checkRejection(response, true).use {
                assertEquals(if (raw == denial) ResponsesRelayPolicy.Refusal.QUOTA else null, ResponsesRelayPolicy.refusal(it))
                assertEquals(raw, it.body!!.string())
            }
        }
    }

    @Test fun errorStreamsBlockedHeadersAndOversizedBodiesAreNeverRead() {
        val unreadable = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = error("unexpected body read")
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }
        for (response in listOf(
            chatError(unreadable, mime = "text/event-stream"),
            chatError(unreadable).newBuilder().header("Content-Type", "Text/Event-Stream; charset=utf-8").build(),
            chatError(unreadable, 16_385),
            chatError(unreadable).newBuilder().header("Retry-After", "1").build(),
            chatError(unreadable).newBuilder().header("x-should-retry", "false").build(),
        )) response.use {
            assertNull(ResponsesRelayPolicy.chatErrorText(it))
            assertFalse(ResponsesRelayPolicy.missingChatEndpoint(it))
        }
    }

    @Test fun onlyCompleteBoundedChatErrorsCanSelectAnotherRequest() {
        val raw = """{"error":{"param":"stream_options","message":"stream_options is not accepted by this model"}}"""
        val exact = raw.padEnd(16_384)
        chatError(Buffer().writeUtf8(exact)).use {
            assertEquals(exact, ResponsesRelayPolicy.chatErrorText(it))
            assertEquals(exact, it.body!!.string())
        }
        for (response in listOf(
            chatError(Buffer().writeUtf8(exact + " ")),
            chatError(Buffer().writeUtf8(raw), raw.length + 1L),
            chatError(Buffer().writeUtf8(raw).writeByte(255)),
            chatError(Buffer().writeUtf8("data: $raw\n\n")),
        )) response.use { assertNull(ResponsesRelayPolicy.chatErrorText(it)) }
    }

    @Test fun slowChatErrorHasOneDeadlineAndNeverExtendsAShorterOne() {
        for (previous in listOf(null, System.nanoTime() + TimeUnit.SECONDS.toNanos(1))) {
            val timeout = Timeout()
            if (previous != null) timeout.deadlineNanoTime(previous)
            var attempted = false
            val stalled = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    attempted = true
                    assertTrue(timeout.hasDeadline())
                    val limit = timeout.deadlineNanoTime()
                    assertTrue(limit - System.nanoTime() <= TimeUnit.SECONDS.toNanos(2))
                    if (previous != null) assertEquals(previous, limit)
                    throw java.io.InterruptedIOException("no body")
                }
                override fun timeout() = timeout
                override fun close() = Unit
            }
            chatError(stalled).use { assertNull(ResponsesRelayPolicy.chatErrorText(it)) }
            assertTrue(attempted)
            assertEquals(previous, if (timeout.hasDeadline()) timeout.deadlineNanoTime() else null)
        }
    }

    @Test fun slowOrAmbiguousNativeErrorsKeepTheOriginalStatusAndRoute() {
        for (code in listOf(500, 502, 503)) {
            val timeout = Timeout()
            val earlier = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            timeout.deadlineNanoTime(earlier)
            var reads = 0
            val stalled = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    reads++
                    assertEquals(earlier, timeout.deadlineNanoTime())
                    throw java.io.InterruptedIOException("body timed out")
                }
                override fun timeout() = timeout
                override fun close() = Unit
            }
            reply(code = code).newBuilder().body(stalled.buffer().asResponseBody(json, 50L)).build().use {
                assertEquals(ResponsesRelayPolicy.Decision.KEEP, ResponsesRelayPolicy.classify(it))
                assertEquals(code, it.code)
                assertEquals(1, reads)
                assertEquals(earlier, timeout.deadlineNanoTime())
            }
            reply(code = code, text = """{"error":{"submitted":true,"submitted":false,"code":"unsupported_endpoint"}}""").use {
                assertFalse(ResponsesRelayPolicy.rejectedPath(it))
            }
        }
    }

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
