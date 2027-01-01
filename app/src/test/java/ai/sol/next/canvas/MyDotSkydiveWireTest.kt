// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class MyDotSkydiveWireTest {
    private val alias = PrimaryRouteSnapshot(
        "https://models.example.invalid/v1", "synthetic-credential", "deepseek-r1", Gateway.PROTO_OPENAI,
        suppressCloudFallback = true,
    )

    @Test fun exactByokAliasWorksInDotAndUniversalSkydiveAndRetainsTransportGuards() {
        assertEquals(MyDotWire.endpointForSkydive(alias), MyDotWire.endpoint(alias))
        assertEquals("/v1/responses", MyDotWire.endpoint(alias.copy(protocol = Gateway.PROTO_AUTO_RESPONSES)).encodedPath)
        assertEquals("/v1/chat/completions", MyDotWire.endpointForSkydive(alias).encodedPath)
        for (invalid in listOf(
            alias.copy(isBuiltInCharity = true), alias.copy(apiKey = ""),
            alias.copy(baseUrl = "https://models.example.invalid/v2/trial/v1"),
            alias.copy(baseUrl = "https://user:key@models.example.invalid/v1"),
            alias.copy(baseUrl = "http://127.0.0.1:11434/v1", allowKeylessLocal = true),
            alias.copy(baseUrl = "http://models.example.invalid", allowKeylessLocal = true, apiKey = ""),
        )) {
            assertTrue(runCatching { MyDotWire.endpointForSkydive(invalid) }.isFailure)
            assertTrue(runCatching { MyDotWire.endpoint(invalid) }.isFailure)
        }
    }

    @Test fun unsupportedImageEnvelopesKeepOnlyTheRetryCategory() {
        val raw = """{"error":{"message":"This model does not support images. ${alias.apiKey}"}}"""
        for ((protocol, body) in listOf(
            Gateway.PROTO_OPENAI to raw,
            Gateway.PROTO_OPENAI to "data: $raw\n\n",
            Gateway.PROTO_OPENAI_RESPONSES to "event: response.failed\ndata: " +
                """{"type":"response.failed","response":{"error":{"code":"unsupported_image"}}}""" + "\n\n",
            Gateway.PROTO_ANTHROPIC to "event: error\ndata: " +
                """{"type":"error","error":{"message":"image_url is only supported by some models"}}""" + "\n\n",
            Gateway.PROTO_GEMINI to "data: " + """{"error":{"message":"该模型不支持图像输入"}}""" + "\n\n",
        )) {
            val deltas = mutableListOf<String>()
            val failure = runCatching {
                MyDotWire.read(Buffer().writeUtf8(body), protocol, listOf(alias.apiKey),
                    managedModel = "go-assistant".takeIf { protocol == Gateway.PROTO_OPENAI },
                    onDelta = { deltas += it.toString() })
            }.exceptionOrNull() as ModelServiceUnavailable
            assertTrue(failure.rejectedPayload)
            assertFalse(failure.transientStream)
            assertNull(failure.message)
            assertNull(failure.cause)
            assertTrue(deltas.isEmpty())
        }
    }

    @Test fun nonstandardImageFailureCanDowngradeButNeverAuthQuotaOrOfferFailures() {
        fun classify(code: Int, error: String): ModelServiceUnavailable = Response.Builder()
            .request(Request.Builder().url(alias.baseUrl).build())
            .code(code).protocol(Protocol.HTTP_1_1).message("").body(error.toResponseBody()).build()
            .use { ModelServiceUnavailable.http(it) }
        for (code in listOf(404, 406, 500, 502)) {
            val result = classify(code, "unsupported_image_input ${alias.apiKey}")
            assertTrue(result.rejectedPayload)
            assertFalse(result.transientStream)
            assertNull(result.message)
            assertNull(result.cause)
        }
        for (code in listOf(302, 401, 402, 403, 409, 429)) {
            assertFalse(classify(code, "unsupported image").rejectedPayload)
        }
        assertTrue(classify(503, "service unavailable").transientStream)
        assertFalse(classify(500, "unrelated error").rejectedPayload)
    }

    @Test fun finalOnlyDeltasAreVisibleExactlyOnceAndNeverExposeThoughtBlocks() {
        for ((protocol, raw) in listOf(
            Gateway.PROTO_GEMINI to """{"candidates":[{"content":{"parts":[{"thought":true,"text":"hidden"},{"text":"yes"}]},"finishReason":"STOP"}]}""",
            Gateway.PROTO_OPENAI_RESPONSES to """{"type":"response.completed","response":{"status":"completed","output_text":"yes"}}""",
        )) {
            val deltas = mutableListOf<String>()
            val reply = MyDotWire.read(Buffer().writeUtf8("data: $raw\n\n"), protocol, onDelta = { deltas += it.toString() })
            assertEquals("yes", reply)
            assertEquals(listOf("yes"), deltas)
        }
        val blocked = """{"candidates":[{"content":{"parts":[{"text":"hidden"}]},"finishReason":"SAFETY"}]}"""
        val deltas = mutableListOf<String>()
        assertTrue(runCatching {
            MyDotWire.read(Buffer().writeUtf8("data: $blocked\n\n"), Gateway.PROTO_GEMINI,
                onDelta = { deltas += it.toString() })
        }.isFailure)
        assertTrue(deltas.isEmpty())
    }

    @Test fun geminiMetadataAndHiddenDeltasStayOutOfTheCumulativeAnswer() {
        val start = """{"responseId":"a","usageMetadata":{"promptTokenCount":8}}"""
        val hidden = """{"responseId":"a","candidates":[{"index":0,"content":{"parts":[{"thought":true,"text":"private"}]}}]}"""
        val visible = """{"responseId":"a","candidates":[{"index":0,"content":{"parts":[{"text":"OK"}]}}]}"""
        val stop = """{"responseId":"a","candidates":[{"index":0,"finishReason":"STOP"}]}"""
        fun wire(vararg events: String) = Buffer().apply {
            for (event in events) writeUtf8("data: $event\n\n")
        }
        for (fast in listOf(true, false)) {
            val deltas = mutableListOf<String>()
            val reply = MyDotWire.read(wire(start, hidden, visible, stop), Gateway.PROTO_GEMINI,
                onDelta = { deltas += it.toString() }, useDeltaFastPath = fast)
            assertEquals("OK", reply)
            assertEquals(listOf("OK"), deltas)
            for (invalid in listOf(hidden.replace("true", "\"true\""), visible.replace("\"a\"", "\"b\""),
                visible.replace("index\":0", "index\":1"))) {
                val result = runCatching {
                    MyDotWire.read(wire(start, invalid, visible, stop), Gateway.PROTO_GEMINI,
                        onDelta = { deltas += it.toString() }, useDeltaFastPath = fast)
                }
                assertTrue(result.isFailure)
                assertEquals(listOf("OK"), deltas)
            }
        }
    }
}
