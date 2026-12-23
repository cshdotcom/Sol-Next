// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileFrameApprovalTest {
    private val jpeg = byteArrayOf(-1, -40, 1, 2, 3, -1, -39)

    @Test fun oneApprovalForTheExactPreviewAndGeneration() = runTest {
        val gate = MobileFrameApproval()
        assertNull(gate.read("a", 1, { true }) { error("background capture") })
        val close = gate.bind("a")
        assertNull(gate.read("b", 1, { true }) { error("different account") })
        val first = async { gate.read("a", 1, { true }) { jpeg } }
        val prompt = gate.preview.filterNotNull().first()
        assertFalse(first.isCompleted)
        assertSame(jpeg, prompt.jpeg)
        assertNull(gate.read("a", 2, { true }) { error("concurrent preview") })
        prompt.decide(true)
        assertSame(jpeg, first.await())
        assertNull(gate.preview.value)
        val second = async { gate.read("a", 2, { true }) { jpeg } }
        val next = gate.preview.filterNotNull().first()
        assertNotSame(prompt, next)
        assertFalse(prompt.decide(true))
        close()
        assertNull(second.await())
    }

    @Test fun accountChangeStaleScreenFailureOrTimeoutReturnsNoPixels() = runTest {
        val gate = MobileFrameApproval()
        val close = gate.bind("a")
        val close2 = gate.bind("b")
        close()
        var live = true
        val next = async { gate.read("b", 1, { live }) { jpeg } }
        val request = gate.preview.filterNotNull().first()
        live = false
        request.decide(true)
        assertNull(next.await())
        assertNull(gate.read("b", 1, { true }) { null })
        assertNull(gate.read("b", 1, { true }) { delay(3001); jpeg })
        val timeout = async { gate.read("b", 1, { true }) { jpeg } }
        val stale = gate.preview.filterNotNull().first()
        advanceTimeBy(45_001)
        assertNull(timeout.await())
        assertNull(gate.preview.value)
        val retry = async { gate.read("b", 1, { true }) { jpeg } }
        val current = gate.preview.filterNotNull().first()
        stale.decide(true)
        current.decide(false)
        assertNull(retry.await())
        close2()
    }

    @Test fun metadataAndModelSupportAreRequiredAndImageHasItsOwnContentType() {
        fun invoke(thread: String, arguments: String, callback: ((String) -> ByteArray?)?): JsonObject {
            val request = """{"method":"tools/call","id":2,"params":{"name":"sol_vscreen_observe",
                "_meta":{"threadId":"abc","sessionId":"s","callId":"c","x-codex-turn-metadata":{
                "thread_id":"$thread","session_id":"s","turn_id":"x"}},"arguments":$arguments}}"""
            val response = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(request, Json, null, callback) { _, _, _, _ ->
                error("no generic command fallback")
            }
            return Json.parseToJsonElement(checkNotNull(response)).jsonObject.getValue("result").jsonObject
        }
        val screen = """{"screen":"v1"}"""
        for (invalid in listOf("{}", """{"screen":"0"}""", """{"screen":"v1","tap":true}""",
                """{"screen":"host"}""", """{"screen":1}""")) {
            assertEquals(JsonPrimitive(true), invoke("abc", invalid) { error("invalid capture") }["isError"])
        }
        assertEquals(JsonPrimitive(true), invoke("spoof", screen) { error("mismatched thread") }["isError"])
        assertEquals(JsonPrimitive(true), invoke("abc", screen, null)["isError"])
        assertEquals(JsonPrimitive(true), invoke("abc", screen) { byteArrayOf(0, 0, 0, 0) }["isError"])
        val ok = invoke("abc", screen) { assertEquals("v1", it); jpeg }
        assertEquals(JsonPrimitive(false), ok["isError"])
        val parts = ok.getValue("content").jsonArray
        assertEquals(2, parts.size)
        assertEquals(JsonPrimitive("image/jpeg"), parts[1].jsonObject["mimeType"])
        assertArrayEquals(jpeg, java.util.Base64.getDecoder().decode(parts[1].jsonObject.getValue("data").jsonPrimitive.content))
        assertFalse("sol_vscreen_observe" in SolEmbeddedAgentRuntime.buildMcpToolsList().toString())
        assertTrue("sol_vscreen_observe" in SolEmbeddedAgentRuntime.buildMcpToolsList(true).toString())
    }
}
