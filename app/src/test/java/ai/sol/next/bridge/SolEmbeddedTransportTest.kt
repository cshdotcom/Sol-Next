// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolSharedHttp
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class SolEmbeddedTransportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun response(code: Int, body: ResponseBody): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/v1/responses").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body)
        .build()

    private val stepLeaf = """{"type":"function","name":"sol_vscreen_step"}"""
    private val stepGroup = """{"type":"namespace","name":"mcp__sol_bridge","tools":[$stepLeaf]}"""
    private val stepFlat = stepLeaf.replace("sol_vscreen_step", "mcp__sol_bridge__sol_vscreen_step")
    private val stepCall = """{"type":"function_call","name":"sol_vscreen_step","id":"fc_1","call_id":"call_1","arguments":"{\"note\":\"中文\"}"}"""
    private val stepFrame = "data: {\"type\":\"response.output_item.done\",\"item\":$stepCall}\n\n"

    private fun screenRequest(tools: String) =
        Json.parseToJsonElement("""{"stream":true,"input":"test","tools":[$tools]}""").jsonObject

    private fun screenWire(tools: String, wire: String): String {
        val out = ByteArrayOutputStream()
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "", "model", "openai_responses")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        var sends = 0
        assertTrue(session.forward(screenRequest(tools), route, out, true) {
            sends++
            response(200, wire.toResponseBody())
        })
        assertEquals(1, sends)
        return out.toString("UTF-8").substringAfter("\r\n\r\n")
    }

    private fun completePrefix(tools: String, wire: String): String {
        val terminal = completed + "\n\n"
        val body = screenWire(tools, wire + terminal)
        assertTrue(body.endsWith(terminal))
        return body.removeSuffix(terminal)
    }

    private val completed = """data: {"type":"response.completed","response":{"id":"resp_42","status":"completed","output":[]}}"""
    private val delta = """data: {"type":"response.output_text.delta","delta":"part 中文"}""" + "\n\n"

    private fun nativeBody(input: InputStream, out: ByteArrayOutputStream, tools: String = ""): String {
        var posts = 0
        val handled = SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(tools)) {
            posts++
            response(200, input.source().buffer().asResponseBody("text/event-stream".toMediaType()))
                .newBuilder().header("Content-Type", "text/event-stream").build()
        }
        assertTrue(handled)
        assertEquals(1, posts)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200 "))
        assertFalse("HTTP/1.1" in wire.substringAfter("\r\n\r\n"))
        return wire.substringAfter("\r\n\r\n")
    }

    @Test fun cleanEofOnlyDelimitsRealUpstreamTerminalsWithOrWithoutTools() {
        for (tools in listOf("", stepGroup)) for (end in listOf("", "\r", "\n", "\r\n", "\n\n")) {
            val actual = nativeBody((delta + completed + end).byteInputStream(), ByteArrayOutputStream(), tools)
            assertEquals(delta + completed, actual.trimEnd())
            assertTrue("missing event delimiter", actual.endsWith("\n\n") || actual.endsWith("\r\n\r\n"))
        }
    }

    @Test fun lostNativeCompletionIsExplicitAndCannotReissueWork() {
        for (tools in listOf("", stepGroup)) for (tail in listOf(
            "", "data: [DONE]\n\n", "data: {\"type\":\"response.completed\"",
            """data: {"type":"response.completed","response":{"id":"resp_42","status":"failed"}}""",
            """data: {"type":"response.output_item.done","item":{"type":"function_call","arguments":"{}"}}""",
            """data: {"type":"response.output_text.delta","delta":"response.completed"}""" + "\n\n"
        )) {
            val actual = nativeBody((delta + tail).byteInputStream(), ByteArrayOutputStream(), tools)
            assertTrue(actual.startsWith(delta))
            assertFalse("\"type\":\"response.completed\"" in actual)
            assertFalse("function_call" in actual)
            assertTrue("missing response.failed", actual.endsWith("\n\n"))
            val events = actual.lineSequence().filter { it.startsWith("data: ") }
                .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
            assertEquals(1, events.count { it["type"] == JsonPrimitive("response.failed") })
            assertEquals(JsonPrimitive("failed"), events.last()["response"]?.jsonObject?.get("status"))
        }
    }

    @Test fun responseTerminalStopsUpstreamReadsAndPreservesOriginalFailure() {
        for (last in listOf(completed,
            """data: {"type":"response.failed","response":{"id":"resp_42","status":"failed","error":{"code":"declined","message":"no"}}}""",
            """data: {"type":"response.incomplete","response":{"id":"resp_42","status":"incomplete"}}""")) {
            val wire = delta + last + "\n\n"
            val input = object : InputStream() {
                val bytes = wire.byteInputStream()
                override fun read(b: ByteArray, off: Int, len: Int) =
                    bytes.read(b, off, 1).also { assertTrue("waited past terminal", it > 0) }
                override fun read(): Int = error("bulk only")
            }
            assertEquals(wire, nativeBody(input, ByteArrayOutputStream()))
        }
    }

    @Test fun interruptedNativeStreamNeverPromotesAnUnframedTailOrExposesTheCause() {
        val stream = object : InputStream() {
            val bytes = (delta + completed).byteInputStream()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                bytes.read(b, off, len).takeIf { it >= 0 } ?: throw IOException("private upstream failure")
            override fun read(): Int = error("bulk only")
        }
        val actual = nativeBody(stream, ByteArrayOutputStream())
        assertTrue(actual.startsWith(delta))
        assertTrue("response.failed" in actual)
        assertFalse("response.completed" in actual || "private" in actual)
    }

    @Test fun mismatchedIdsStatusAndErrorCannotCompleteANativeResponse() {
        val created = """data: {"type":"response.created","response":{"id":"resp_42","status":"in_progress"}}""" + "\n\n"
        for (tail in listOf(completed.replace("resp_42", "resp_other"),
            completed.replace("\"status\":\"completed\"", "\"status\":\"incomplete\""),
            completed.replace("\"output\":[]", "\"error\":{\"code\":\"no\"}"),
            completed.replace("\"output\":[]", "\"incomplete_details\":{\"reason\":\"length\"}"),
            "event: response.failed\n$completed", "data: [DONE]", "data: {\"type\":\"response.completed\"}")) {
            val body = nativeBody((created + tail + "\n\n").byteInputStream(), ByteArrayOutputStream())
            assertTrue(body.startsWith(created))
            assertFalse("response.completed" in body)
            val failure = Json.parseToJsonElement(body.substringAfterLast("data: ")).jsonObject
            assertEquals(JsonPrimitive("response.failed"), failure["type"])
            assertEquals(JsonPrimitive("resp_42"), failure["response"]?.jsonObject?.get("id"))
        }
    }

    private fun jsonReply(payload: String, type: String?, request: JsonObject = screenRequest("")): String {
        val out = ByteArrayOutputStream()
        var posts = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = request) {
            posts++
            response(200, payload.toResponseBody()).newBuilder().apply {
                if (type != null) header("Content-Type", type)
            }.build()
        })
        assertEquals(1, posts)
        return out.toString("UTF-8")
    }

    @Test fun fullJsonIsTranslatedOnlyForClientsThatRequestedAStream() {
        val message = """{"type":"message","role":"assistant","id":"msg_1","content":[{"type":"output_text","text":"完成🌟"}]}"""
        val payload = """{"object":"response","id":"resp_42","status":"completed","output":[$message],"usage":{"input_tokens":1,"output_tokens":3,"total_tokens":4}}"""
        for (type in listOf("application/json", "text/plain", "text/event-stream", null)) {
            for (body in listOf(payload, """{"type":"response.completed","response":$payload}""")) {
                val wire = jsonReply("\uFEFF \n$body", type)
                assertTrue("Content-Type: text/event-stream" in wire)
                val data = wire.lineSequence().filter { it.startsWith("data: ") }
                    .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
                assertEquals(JsonPrimitive("response.created"), data.first()["type"])
                assertEquals(Json.parseToJsonElement(message),
                    data.single { it["type"] == JsonPrimitive("response.output_item.done") }["item"])
                assertEquals(JsonPrimitive("response.completed"), data.last()["type"])
                assertEquals(Json.parseToJsonElement(payload), data.last()["response"])
                assertEquals(1, wire.lines().count { it == "event: response.completed" })
            }
        }
        val raw = jsonReply(payload, "application/json", buildJsonObject { put("stream", false) })
        assertTrue("Content-Type: application/json" in raw)
        assertEquals(payload, raw.substringAfter("\r\n\r\n"))
    }

    @Test fun jsonToolsRequireDeclaredNamesAndAtomicValidationBeforeDispatch() {
        fun doc(items: String) = """{"object":"response","id":"resp_42","status":"completed","output":[$items]}"""
        val request = screenRequest(stepGroup)
        val valid = jsonReply(doc(stepCall), "application/json", request)
        assertTrue("event: response.completed" in valid)
        assertTrue(""""namespace":"mcp__sol_bridge"""" in valid)
        for (bad in listOf("", "not an event", doc(stepCall).dropLast(1), doc(stepCall) + "{}",
                doc(stepCall).replace("completed", "incomplete"), doc(stepCall).replace("completed", "failed"),
                doc(stepCall).replace("resp_42", ""), doc(stepCall).replace("sol_vscreen_step", "undeclared"),
                doc(stepCall).replaceFirst("{", """{"error":{"message":"private"},"""), doc("$stepCall,$stepCall"),
                doc("$stepCall,{}"), doc("""{"type":"computer_call","call_id":"x"}"""),
                doc(stepCall.replace("""arguments":"{""", """arguments":"[""")))) {
            val wire = jsonReply(bad, "application/json", request)
            assertFalse(wire.startsWith("HTTP/1.1 200"))
            assertFalse("response.completed" in wire || "private" in wire || "function_call" in wire)
        }
    }

    @Test fun downstreamWriteFailureCannotTriggerAnotherWriteOrPost() {
        var attempts = 0
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (size() > 0) {
                    attempts++
                    throw IOException("downstream already gone")
                }
                super.write(b, off, len)
            }
        }
        assertEquals("", nativeBody((delta + completed + "\n\n").byteInputStream(), out))
        assertEquals(1, attempts)
    }

    @Test fun nativeScreenNamesMatchTheAdvertisedToolAtEveryStage() {
        for (name in listOf("sol_vscreen_exec", "sol_vscreen_step", "sol_task_bridge", "sol_vscreen_observe")) {
            val group = stepGroup.replace("sol_vscreen_step", name)
            for (returned in listOf(name, "mcp__sol_bridge__$name")) {
                val call = stepCall.replace("sol_vscreen_step", returned)
                val wire = "event: response.output_item.added\r\ndata: {\"type\":\"response.output_item.added\",\r\ndata: \"item\":$call}\r\n\r\n" +
                    stepFrame.replace(stepCall, call) +
                    "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_42\",\"status\":\"completed\",\"output\":[$call],\"usage\":{\"input_tokens\":7}}}\n\n"
                val events = screenWire(group, wire).lineSequence().filter { it.startsWith("data:") }
                    .map { Json.parseToJsonElement(it.substringAfter("data:")).jsonObject }.toList()
                val expected = JsonObject(Json.parseToJsonElement(call).jsonObject +
                    mapOf("namespace" to JsonPrimitive("mcp__sol_bridge"), "name" to JsonPrimitive(name)))
                assertEquals(3, events.size)
                assertEquals(expected, events[0]["item"])
                assertEquals(expected, events[1]["item"])
                val response = events[2].getValue("response").jsonObject
                assertEquals(expected, response.getValue("output").jsonArray.single())
                assertEquals(JsonPrimitive(7), response.getValue("usage").jsonObject["input_tokens"])
            }
        }
        assertEquals(stepFrame.replace("sol_vscreen_step", "mcp__sol_bridge__sol_vscreen_step"), completePrefix(stepFlat, stepFrame))
    }

    @Test fun nativeScreenNamesNeverGuessAcrossConflictingOrAbsentDeclarations() {
        val other = stepGroup.replace("mcp__sol_bridge", "mcp__external")
        for (tools in listOf("", stepLeaf, other, "$stepGroup,$other", "$stepGroup,$stepGroup",
            "$stepGroup,$stepFlat", "$stepGroup,$stepLeaf", "$stepGroup," + stepLeaf.replace("function", "custom"))) {
            assertEquals(tools, stepFrame, completePrefix(tools, stepFrame))
        }
        for (wire in listOf(stepFrame.replace("sol_vscreen_step", "sol_vscreen_exec"),
            stepFrame.replace("sol_vscreen_step", "mcp__other__sol_vscreen_step"),
            stepFrame.replace("function_call", "message"), stepFrame.replace("function_call", "function_call\",\"namespace\":\"mcp__other"),
            "event: response.output_text.delta\n$stepFrame", "data: broken function_call\n\n")) {
            assertEquals(wire, completePrefix(stepGroup, wire))
        }
    }

    @Test fun nativeScreenStreamForwardsOversizedEventsAndResumesAfterTheNextBlankLine() {
        val huge = stepFrame.replace("中文", "a".repeat(330_000))
        val prefix = ": heartbeat\r\n\r\n" + huge + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"中文\"}\n\n"
        val tail = "data: incomplete"
        val wire = screenWire(stepGroup, prefix + stepFrame + tail)
        assertEquals(prefix + completePrefix(stepGroup, stepFrame), wire.substringBefore("event: response.failed"))
        assertTrue("event: response.failed" in wire)
        assertFalse(tail in wire)
    }

    @Test fun mislabeledNativeStreamPreservesTheFirstEventAndRestoresTheAdvertisedScreenTool() {
        val out = ByteArrayOutputStream()
        var sends = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(stepGroup)) {
            sends++
            response(200, stepFrame.toResponseBody()).newBuilder()
                .header("Content-Type", "application/json").build()
        })
        val wire = out.toString("UTF-8")
        assertEquals(1, sends)
        assertTrue("Content-Type: text/event-stream" in wire.substringBefore("\r\n\r\n"))
        assertEquals(screenWire(stepGroup, stepFrame), wire.substringAfter("\r\n\r\n"))
    }

    @Test fun nativeScreenStreamFlushesBeforeNextReadEvenOnFragmentedInputAndDisconnect() {
        val out = ByteArrayOutputStream()
        val stream = object : InputStream() {
            val data = stepFrame.replace("\n", "\r\n").byteInputStream()
            override fun read(bytes: ByteArray, off: Int, len: Int): Int = data.read(bytes, off, 1)
                .takeIf { it > 0 } ?: run {
                    assertTrue("mcp__sol_bridge" in out.toString("UTF-8"))
                    throw IOException("disconnect")
                }
            override fun read(): Int = error("bulk reads only")
        }
        var sends = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(stepGroup)) {
            sends++
            response(200, stream.source().buffer().asResponseBody("text/event-stream".toMediaType()))
        })
        assertEquals(1, sends)
        val wire = out.toString("UTF-8").substringAfter("\r\n\r\n")
        assertEquals(completePrefix(stepGroup, stepFrame).replace("\n", "\r\n"), wire.substringBefore("event: response.failed"))
        assertTrue("event: response.failed" in wire)
    }

    @Test fun partialSseCannotStartAnotherInferenceOrAppendAnErrorHeader() {
        val prefix = "data: {\"type\":\"response.output_item.done\"}\n\n"
        val source = object : InputStream() {
            val bytes = prefix.byteInputStream()
            override fun read(): Int = bytes.read().takeIf { it >= 0 } ?: throw IOException("disconnect")
        }
        val out = ByteArrayOutputStream()
        var sends = 0
        val handled = SolEmbeddedAgentRuntime.forwardNativeResponse(out) {
            sends++
            response(200, source.source().buffer().asResponseBody("text/event-stream".toMediaType()))
        }
        assertTrue(handled)
        assertEquals(1, sends)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200"))
        assertEquals(prefix, wire.substringAfter("\r\n\r\n"))
    }

    @Test fun transportFailureBeforeHeadersIsRedactedAndNeverRetriedAsChat() {
        val out = ByteArrayOutputStream()
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { throw IOException("private") })
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 502"))
        assertFalse("private" in wire)
    }

    @Test fun translatedFailuresHaveDistinctActionableMessagesAndNeverExposeExceptions() {
        for ((failure, code, kind) in listOf(
            Triple(IOException("private"), 502, "upstream_disconnected"),
            Triple(java.net.SocketTimeoutException("private"), 504, "upstream_timeout"),
            Triple(java.net.UnknownHostException("private"), 502, "upstream_dns"),
            Triple(java.net.UnknownServiceException("CLEARTEXT private"), 502, "upstream_tls"),
            Triple(javax.net.ssl.SSLHandshakeException("private"), 502, "upstream_tls"),
            Triple(IllegalStateException("private"), 502, "upstream_format"),
            Triple(SolEmbeddedAgentRuntime.UpstreamStatus(502), 502, "upstream_error"),
            Triple(SolEmbeddedAgentRuntime.UpstreamStatus(429), 429, "upstream_error"),
        )) {
            val out = ByteArrayOutputStream()
            SolEmbeddedAgentRuntime.writeInferenceFailure(out, failure)
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 $code "))
            val data = Json.parseToJsonElement(wire.substringAfter("\r\n\r\n")).jsonObject.getValue("error").jsonObject
            assertEquals(JsonPrimitive(kind), data["type"])
            assertFalse("private" in wire)
            if (failure is SolEmbeddedAgentRuntime.UpstreamStatus) assertTrue("HTTP $code" in wire)
        }
    }

    @Test fun onlyUnsupportedEndpointsAllowFallbackBeforeWritingToTheClient() {
        for ((code, text) in listOf(
            404 to """{"detail":"Not Found"}""",
            404 to "Cannot POST /v1/responses",
            404 to "<!DOCTYPE html><html><body><pre>Cannot POST /v1/responses</pre></body></html>",
            404 to """<!DOCTYPE HTML>
<html><head><title>Error response</title></head>
<body><p>Error code: 404</p><p>Message: Not Found.</p>
<p>Error code explanation: 404 - Nothing matches the given URI.</p></body></html>""",
            400 to """{"error":{"code":"unsupported_endpoint"}}""",
            405 to "", 501 to "",
        )) {
            val out = ByteArrayOutputStream()
            assertFalse(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            assertEquals(0, out.size())
        }
        for ((code, text) in listOf(
            400 to "invalid request",
            401 to "unauthorized",
            403 to """{"error":{"code":"unsupported_endpoint"}}""",
            404 to "",
            404 to """{"error":"not found"}""",
            404 to "<!DOCTYPE HTML><title>Error response</title><p>Error code: 404</p><p>Message: Model missing.</p>",
            404 to "<!DOCTYPE html><body><pre>Cannot POST /v1/chat/completions</pre></body>",
            404 to """{"error":{"code":"model_not_found","message":"Not Found"}}""",
            404 to """{"error":{"message":"previous response not found"}}""",
            405 to """{"error":{"code":"model_not_found"}}""",
            422 to """{"error":{"type":"invalid_request_error"}}""",
            429 to "rate limit", 500 to "server error", 501 to "missing model",
            502 to """{"error":{"code":"unsupported_endpoint"}}""", 503 to "gateway unavailable",
        )) {
            val out = ByteArrayOutputStream()
            assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 $code "))
            val responseBody = wire.substringAfter("\r\n\r\n")
            if (code in 500..599 || code in listOf(401, 403, 429)) {
                assertFalse("Provider details should be redacted", text in responseBody)
                assertTrue("upstream_error" in responseBody && "HTTP $code" in responseBody)
            } else {
                assertEquals(text, responseBody)
            }
        }
    }

    @Test fun autoDowngradeIsBoundToTheSessionCredentialAndExpires() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "a", "6.3 Astra", "auto")
        var now = 0L
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route) { now }
        val request = Json.parseToJsonElement("""{"input":"test","stream":true}""").jsonObject
        var calls = 0
        fun send(selected: SolMeshClient.PrimaryRouteSnapshot) {
            val out = ByteArrayOutputStream()
            assertFalse(session.forward(request, selected, out, true) {
                calls++
                assertEquals("/v1/responses", it.url.encodedPath)
                assertEquals("Bearer " + selected.apiKey, it.header("Authorization"))
                response(405, "".toResponseBody())
            })
            assertEquals(0, out.size())
        }
        send(route)
        send(route)
        assertEquals(1, calls)
        assertTrue(SolEmbeddedAgentRuntime.ResponsesSession(route).usesNative(route))
        send(route.copy(apiKey = "b"))
        assertEquals(2, calls)
        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        send(route)
        assertEquals(3, calls)
    }

    @Test fun nativeRequestsRetainToolsEffortImagesAndHistoryWithoutRewritingTheModelAlias() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/custom/v1/responses", "a", "relay/gpt-6.3-astra", "sub2")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        val req = Json.parseToJsonElement("""
            {"model":"stale","reasoning":{"effort":"persistent"},"stream":true,
            "tools":[{"type":"function","name":"lookup"}],
            "input":[{"role":"assistant","content":"earlier"},
                {"role":"user","content":[{"type":"input_image","image_url":"$dataUrl"}]}]}
        """).jsonObject
        val out = ByteArrayOutputStream()
        val body = completed + "\n\n"
        assertTrue(session.forward(req, route, out, true) { request ->
            assertEquals("/custom/v1/responses", request.url.encodedPath)
            assertEquals("text/event-stream", request.header("Accept"))
            assertTrue(request.body!!.isOneShot())
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals(JsonObject((req - "reasoning") + ("model" to JsonPrimitive(route.model))), Json.parseToJsonElement(posted))
            response(200, body.toResponseBody())
        })
        assertEquals(body, out.toString("UTF-8").substringAfter("\r\n\r\n"))
    }

    @Test fun strictResponsesAndServerSideContinuationsNeverSwitchProtocols() {
        for ((protocol, payload) in listOf(
            "openai_responses" to """{"input":"test"}""",
            "auto" to """{"previous_response_id":"previous","input":"more"}""",
            "sub2api" to """{"conversation":"conversation-id","input":"more"}""",
        )) {
            val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "", "model", protocol)
            val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
            val out = ByteArrayOutputStream()
            assertTrue(session.forward(Json.parseToJsonElement(payload).jsonObject, route, out, true) {
                response(404, "Cannot POST /v1/responses".toResponseBody())
            })
            assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 404"))
            assertTrue(session.usesNative(route))
        }
    }

    @Test fun cwdResolvesDeviceWidePathsAndRejectsMissingOrInvalidTargets() {
        val root = temp.newFolder("work")
        val dir = File(root, "child folder").apply { mkdir() }
        val outside = temp.newFolder("work-other")
        File(root, "file").createNewFile()
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        assertEquals(root.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, ""))
        assertEquals(dir.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, dir.name))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, outside.path))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, "../work-other"))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, "escape"))
        for (bad in listOf(" ", "file", "missing", "missing/..", "bad\u0000path")) {
            val failure = runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(root, bad) }.exceptionOrNull()
            assertTrue(bad, failure is IllegalArgumentException && "cwd" in failure.message.orEmpty())
        }
        // Opt-in strict confinement mode still enforces workspace boundary when explicitly requested.
        for (confined in listOf("../work-other", outside.path, "escape")) {
            val failure = runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(root, confined, allowDevicePath = false) }.exceptionOrNull()
            assertTrue(confined, failure is IllegalArgumentException && "cwd" in failure.message.orEmpty())
        }
    }

    @Test fun childProcessChecksTheActualWorkingDirectoryBeforeUserCode() {
        val root = temp.newFolder("work")
        val dir = File(root, "child folder").apply { mkdir() }
        val command = SolEmbeddedAgentRuntime.guardedTermuxCommand("printf ran")
        fun execute(cwd: File): Pair<Int, String> {
            val pb = ProcessBuilder("/bin/sh", "-c", command).directory(cwd).redirectErrorStream(true)
            pb.environment()["SOL_EXPECTED_CWD"] = dir.canonicalPath
            val process = pb.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            return process.waitFor() to output
        }
        assertEquals(0 to "ran", execute(dir))
        val (exit, output) = execute(root)
        assertEquals(125, exit)
        assertTrue("cwd" in output && "ran" !in output)
    }

    private val dataUrl = "data:image/png;base64,AABB+/=="
    private fun translate(items: String, replay: ToolReasoningCache.Route? = null): JsonArray {
        val req = Json.parseToJsonElement("""{"input":[$items]}""").jsonObject
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "deepseek-flash", "high", replay)
            .getValue("messages").jsonArray
    }

    @Test fun mixedImagePromptRetainsOrderDetailAndContinuationHistory() {
        val replay = ToolReasoningCache().Route("u", "https://example.invalid/v1", "deepseek-flash")
        replay.remember(listOf("call1"), JsonPrimitive("state"))
        val messages = translate("""
            {"role":"user","content":[{"type":"input_text","text":"before"},
                {"type":"input_image","image_url":"$dataUrl","detail":"high"},
                {"type":"input_text","text":"after"}]},
            {"role":"assistant","content":"checking"},
            {"type":"function_call","name":"read","call_id":"call1","arguments":"{}"},
            {"type":"function_call_output","call_id":"call1","output":"done"}
        """, replay)
        assertEquals(3, messages.size)
        val parts = messages[0].jsonObject.getValue("content").jsonArray
        assertEquals(JsonPrimitive("before"), parts[0].jsonObject["text"])
        assertEquals(JsonPrimitive("image_url"), parts[1].jsonObject["type"])
        val image = parts[1].jsonObject.getValue("image_url").jsonObject
        assertEquals(JsonPrimitive(dataUrl), image["url"])
        assertEquals(JsonPrimitive("high"), image["detail"])
        assertEquals(JsonPrimitive("after"), parts[2].jsonObject["text"])
        val assistant = messages[1].jsonObject
        assertEquals(JsonPrimitive("state"), assistant["reasoning_content"])
        assertEquals(JsonPrimitive("checking"), assistant["content"])
        assertEquals(JsonPrimitive("call1"), assistant.getValue("tool_calls").jsonArray.single().jsonObject["id"])
        assertEquals(JsonPrimitive("call1"), messages[2].jsonObject["tool_call_id"])
        assertEquals(JsonPrimitive("done"), messages[2].jsonObject["content"])
        assertEquals(JsonPrimitive("read"), messages[2].jsonObject["name"])
        for (gemini in listOf(false, true)) {
            val native = SolEmbeddedAgentRuntime.providerImageBlocks(parts, gemini)
            assertEquals(JsonPrimitive("before"), native[0].jsonObject["text"])
            val payload = native[1].jsonObject.getValue(if (gemini) "inlineData" else "source").jsonObject
            assertEquals(JsonPrimitive("image/png"), payload[if (gemini) "mimeType" else "media_type"])
            assertEquals(JsonPrimitive(dataUrl.substringAfter(',')), payload["data"])
            assertEquals(JsonPrimitive("after"), native[2].jsonObject["text"])
        }
    }

    @Test fun imageOnlyMessagesSurviveAndPlainTextKeepsItsFormat() {
        val messages = translate("""
            {"role":"user","content":[{"type":"image_url","image_url":{"url":"$dataUrl"}}]},
            {"role":"assistant","content":[{"type":"output_text","text":"a"},{"type":"output_text","text":"b"}]}
        """)
        val image = messages.first().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(dataUrl), image.getValue("image_url").jsonObject["url"])
        assertEquals(JsonPrimitive("a\nb"), messages.last().jsonObject["content"])
    }

    @Test fun unsupportedAttachmentsAreRejectedWithoutExposingTheirContents() {
        val file = """{"type":"input_file","file_data":"private"}"""
        for (input in listOf(
            file,
            """{"role":"user","content":[{"type":"input_text","text":"hi"},$file]}""",
            """{"role":"user","content":[{"type":"input_image","file_id":"private"}]}""",
            """{"type":"input_image","image_url":"file:///private"}""",
            """{"type":"function_call_output","call_id":"x","output":[$file]}""",
        )) {
            val failure = runCatching { translate(input) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue("附件" in failure?.message.orEmpty())
            assertFalse("private" in failure?.message.orEmpty())
        }
    }

    @Test fun autoModeDetectsInvalidResponsesUrlAndCachesNativeFallbackForClaudeAndGemini() {
        for ((code, text) in listOf(
            404 to """{"error":{"message":"Invalid URL (POST /v1/responses)","type":"invalid_request_error"}}""",
            400 to """{"error":{"message":"Responses API is not supported on this gateway"}}""",
        )) {
            val out = ByteArrayOutputStream()
            assertFalse(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            assertEquals(0, out.size())
        }
        var now = 0L
        val claudeRoute = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "k", "claude-sonnet-4-6", "auto")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(claudeRoute) { now }
        assertTrue(session.canAutoProbeNativeFallback(claudeRoute, 404))
        assertEquals("anthropic", session.inferNativeFallbackWire("claude-sonnet-4-6"))
        assertEquals("gemini", session.inferNativeFallbackWire("gemini-2.5-pro"))
        assertEquals(null, session.inferNativeFallbackWire("gpt-5.4"))
        session.rememberAutoFallbackWire(claudeRoute, "anthropic")
        assertEquals("anthropic", session.effectiveFallbackWire(claudeRoute))
        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        assertEquals("openai_responses", session.effectiveFallbackWire(claudeRoute))
    }

    @Test fun responsesSessionCachesPerRouteCapabilitiesAndClearsOnRotationOrExpiry() {
        var now = 0L
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "k1", "qwen3-coder", "chat_completions")
        val rotated = route.copy(apiKey = "k2")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route) { now }
        assertTrue(session.supportsChatEffort(route))
        assertTrue(session.supportsStream(route))
        assertTrue(session.supportsAnthropicCacheControl(route))
        assertTrue(session.supportsParallelToolCalls(route))

        session.rememberChatEffortUnsupported(route)
        session.rememberStreamUnsupported(route)
        session.rememberAnthropicCacheControlUnsupported(route)
        session.rememberParallelToolCallsUnsupported(route)

        assertFalse(session.supportsChatEffort(route))
        assertFalse(session.supportsStream(route))
        assertFalse(session.supportsAnthropicCacheControl(route))
        assertFalse(session.supportsParallelToolCalls(route))
        // Rotated key must re-probe cleanly.
        assertTrue(session.supportsChatEffort(rotated))
        assertTrue(session.supportsStream(rotated))
        assertTrue(session.supportsAnthropicCacheControl(rotated))
        assertTrue(session.supportsParallelToolCalls(rotated))

        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        assertTrue(session.supportsChatEffort(route))
        assertTrue(session.supportsStream(route))
        assertTrue(session.supportsAnthropicCacheControl(route))
        assertTrue(session.supportsParallelToolCalls(route))
    }

    @Test fun resilientDnsCachesIpv4FirstResultsAndClearsOnEviction() {
        SolSharedHttp.clearDnsCache()
        var now = 0L
        var lookups = 0
        val v6 = java.net.InetAddress.getByName("2001:db8::1")
        val v4 = java.net.InetAddress.getByName("203.0.113.10")
        val dns = SolSharedHttp.cachedDns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                lookups++
                return listOf(v6, v4)
            }
        }) { now }

        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(listOf(v4, v6), dns.lookup("API.EXAMPLE.INVALID"))
        assertEquals(1, lookups)

        // Localhost and IP literals are never cached.
        dns.lookup("localhost")
        dns.lookup("127.0.0.1")
        assertEquals(3, lookups)

        // Network handoff eviction clears cache immediately.
        SolSharedHttp.evictIdleConnections()
        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(4, lookups)

        // TTL expiry refreshes automatically.
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(61)
        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(5, lookups)

        // Fastest healthy IPv4 address rises ahead of slower / failed edge IPs.
        val slowV4 = java.net.InetAddress.getByName("203.0.113.20")
        val fastV4 = java.net.InetAddress.getByName("203.0.113.21")
        val deadV4 = java.net.InetAddress.getByName("203.0.113.22")
        SolSharedHttp.recordConnectSuccess(slowV4, 240L) { now }
        SolSharedHttp.recordConnectSuccess(fastV4, 28L) { now }
        SolSharedHttp.recordConnectFailure(deadV4) { now }
        assertEquals(
            listOf(fastV4, slowV4, v6, deadV4),
            SolSharedHttp.orderAddressesPreferIpv4(listOf(v6, deadV4, slowV4, fastV4)) { now },
        )
        SolSharedHttp.clearDnsCache()
    }

    @Test fun toolReasoningCachePreservesAnthropicThinkingAndGeminiSignaturesWithoutLeakingToStream() {
        val cache = ToolReasoningCache()
        val route = cache.Route("user1", "https://api.anthropic.com/v1", "claude-sonnet-4-6")
        val blocks = listOf(
            buildJsonObject {
                put("type", "thinking")
                put("thinking", "deep-plan")
                put("signature", "sig_abc123")
            },
        )
        route.rememberAnthropicThinking(listOf("toolu_1", "toolu_2"), blocks)
        assertEquals(blocks, route.restoreAnthropicThinking(listOf("toolu_2")))
        assertNull(cache.Route("user2", "https://api.anthropic.com/v1", "claude-sonnet-4-6").restoreAnthropicThinking(listOf("toolu_2")))

        val gemRoute = cache.Route("user1", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-pro")
        gemRoute.rememberGeminiSignature("call_g1", "thought_sig_xyz")
        assertEquals("thought_sig_xyz", gemRoute.geminiSignature("call_g1"))
        assertNull(cache.Route("user1", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash").geminiSignature("call_g1"))
    }
}
