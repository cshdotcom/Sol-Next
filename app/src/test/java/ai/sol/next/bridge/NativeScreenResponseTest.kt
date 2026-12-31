// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class NativeScreenResponseTest {
    private val android = "mcp__android_computer_use"
    private val legacy = "mcp__sol_bridge"
    private fun fn(name: String) = """{"type":"function","name":"$name"}"""
    private fun group(name: String, vararg tools: String) =
        """{"type":"namespace","name":"$name","tools":[${tools.joinToString { fn(it) }}]}"""
    private fun call(name: String, namespace: String? = null) = buildJsonObject {
        put("type", "function_call")
        put("name", name)
        put("arguments", "{}")
        put("call_id", "c")
        if (namespace != null) put("namespace", namespace)
    }

    private fun forwarder() = checkNotNull(NativeScreenResponse.forRequest(
        Json.parseToJsonElement("""{"tools":[${group(android, "computer")}]}""").jsonObject
    ))

    @Test fun onlyExplicitInterruptSuppressesFailureWhenLeaseEndsDuringRead() {
        for (kind in listOf("interrupt", "steer", "shutdown")) for (lost in listOf(false, true)) {
            val actions = MobileTurnActions()
            val lease = actions.claim("thread", "turn")
            val out = ByteArrayOutputStream()
            val socket = object : java.net.Socket() {
                override fun getOutputStream() = out
            }
            val reply = LoopbackReply(socket, "".byteInputStream().buffered())
            reply.inference = lease
            val created = """data: {"type":"response.created","response":{"id":"resp_A"}}""" + "\n\n"
            val event = """data: {"type":"response.completed","response":{"id":"resp_A"}}""" + "\n\n"
            val source = object : Source {
                var reads = 0
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (++reads == 1) return Buffer().writeUtf8(created).read(sink, byteCount)
                    check(reads == 2)
                    if (kind == "shutdown") actions.close()
                    else actions.receive("SOL_ACTION $kind ${actions.key("thread", "turn")}")
                    if (lost) throw java.io.IOException("private transport error")
                    return Buffer().writeUtf8(event).read(sink, byteCount)
                }
            }
            lease.use { forwarder().forward(source.buffer(), reply, requireTerminal = true) }
            reply.finishStream()
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith(created))
            if (kind == "interrupt") assertEquals(created, wire)
            else assertEquals(created + ManagedResponsesStream.contextChanged("resp_A").decodeToString(), wire)
        }
    }

    @Test fun leaseCancelledBeforeFirstFrameCannotPublishSuccess() {
        val out = ByteArrayOutputStream()
        val socket = object : java.net.Socket() {
            override fun getOutputStream() = out
        }
        val reply = LoopbackReply(socket, "".byteInputStream().buffered())
        val lease = MobileTurnActions().claim("thread", "turn")
        reply.inference = lease
        val event = """data: {"type":"response.completed","response":{"id":"resp_A"}}""" + "\n\n"
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                lease.job.cancel()
                return Buffer().writeUtf8(event).read(sink, byteCount)
            }
        }
        lease.use {
            forwarder().forward(source.buffer(), reply, requireTerminal = true)
            reply.flush()
            val wire = out.toString("UTF-8")
            assertTrue("stream_context_changed" in wire)
            assertFalse("response.completed" in wire)
        }
    }

    @Test fun malformedTerminalEnvelopeCannotHideFailureOrEndAsSuccessful() {
        for (tail in listOf("\"delta\":{}", "\"text\":[]", "\"item_id\":1", "\"call_id\":false",
                "\"summary_index\":0.5", "\"content_index\":\"0\"", "\"content_index\":9223372036854775808",
                "\"response_id\":\"resp_B\"", "\"status\":\"failed\"", "\"incomplete_details\":{}")) {
            for (end in listOf("", "\n\n")) {
                val out = ByteArrayOutputStream()
                val invalid = """data: {"type":"response.completed","response":{"id":"resp_A"},$tail}"""
                forwarder().forward(Buffer().writeUtf8(invalid + end), out, requireTerminal = true)
                val wire = out.toString("UTF-8")
                assertTrue("response.failed" in wire)
                assertFalse("response.completed" in wire)
            }
        }
    }

    @Test fun validTerminalWithNullableEnvelopeFlushesOnceOnSocket() {
        val out = ByteArrayOutputStream()
        val reply = LoopbackReply(object : java.net.Socket() {
            override fun getOutputStream() = out
        }, "".byteInputStream().buffered())
        val event = """data: {"type":"response.completed","response":{"id":"a"},"response_id":"a","text":null,"delta":null,"summary_index":0,"content_index":1}"""
        forwarder().forward(Buffer().writeUtf8(event), reply, requireTerminal = true)
        reply.finishStream()
        assertEquals(event + "\n\n", out.toString("UTF-8"))
    }

    @Test fun firstEventIsImmediateAndBufferedBurstDrainsBeforePartialRead() {
        for (eol in listOf("\n", "\r\n", "\r")) {
            val first = ": ping$eol$eol"
            val delta = """data: {"type":"response.function_call_arguments.delta","delta":"你😀"}""" + eol + eol
            val burst = first + delta.repeat(32)
            val prefix = Buffer().writeUtf8(burst + "data:")
            val snapshots = mutableListOf<String>()
            val out = object : ByteArrayOutputStream() {
                override fun flush() { snapshots += toString("UTF-8") }
            }
            val upstream = object : Source {
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!prefix.exhausted()) return prefix.read(sink, byteCount)
                    assertEquals(listOf(first, burst), snapshots)
                    return -1L
                }
            }
            forwarder().forward(upstream.buffer(), out)
            assertEquals(burst + "data:", snapshots.last())
        }
    }

    @Test fun byteFragmentsPreserveSeparatorsUtf8AndMultilineToolRepair() {
        for (eol in listOf("\r\n", "\r", "\n")) {
            val head = "\uFEFF: 中😀${eol}id: 12${eol}event: response.output_item.done$eol"
            val item = """{"type":"response.output_item.done","item":"""
            val tail = eol + eol + ": keep$eol$eol" + "data: unfinished"
            val raw = Buffer().writeUtf8(head + "data: $item${eol}data: ${call("computer")}}" + tail)
            val upstream = object : Source {
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
                override fun read(sink: Buffer, byteCount: Long) = raw.read(sink, 1L)
            }
            val out = ByteArrayOutputStream()
            forwarder().forward(upstream.buffer(), out)
            assertEquals(head + "data: $item${call("computer", android)}}" + tail, out.toString("UTF-8"))
        }
    }

    @Test fun oversizedMalformedAndMismatchedEventsStayRawThenRepairResumes() {
        val head = """data: {"type":"response.output_item.added","item":"""
        val body = "$head${call("computer")}}\r\n\r\n"
        val oversized = ":" + "x".repeat(270_000) + "\r\n" + body
        val mismatch = "event: response.completed\r\n" + body
        val bad = head.toByteArray() + byteArrayOf(0xff.toByte()) + body.toByteArray()
        val raw = (oversized + mismatch).toByteArray() + bad
        val out = ByteArrayOutputStream()
        forwarder().forward(Buffer().write(raw).writeUtf8(body), out)
        assertArrayEquals(raw + "$head${call("computer", android)}}\r\n\r\n".toByteArray(), out.toByteArray())
    }

    private fun expect(tools: String, returned: JsonObject, expected: JsonObject = returned) {
        val request = Json.parseToJsonElement("""{"tools":[$tools]}""").jsonObject
        val input = listOf(
            """{"type":"response.output_item.added","item":$returned}""",
            """{"type":"response.output_item.done","item":$returned}""",
            """{"type":"response.completed","response":{"output":[$returned]}}""",
        ).joinToString("") { "data: $it\n\n" }
        val out = ByteArrayOutputStream()
        NativeScreenResponse.forRequest(request)?.forward(Buffer().writeUtf8(input), out)
            ?: out.write(input.toByteArray())
        val events = out.toString("UTF-8").lineSequence().filter { it.startsWith("data:") }
            .map { Json.parseToJsonElement(it.substringAfter("data:")).jsonObject }.toList()
        assertEquals(3, events.size)
        assertEquals(expected, events[0]["item"])
        assertEquals(expected, events[1]["item"])
        assertEquals(expected, events[2].getValue("response").jsonObject.getValue("output").jsonArray.single())
    }

    @Test fun dedicatedShortAndQualifiedCallsFollowAdvertisedShape() {
        for (name in listOf("computer", "status", "stop")) {
            val qualified = "${android}__$name"
            for (wire in listOf(name, qualified)) {
                expect(group(android, name), call(wire), call(name, android))
                expect(fn(qualified), call(wire), call(qualified))
            }
            expect(group(android, name), call(name, "other"))
            expect(group(android, name), call("${legacy}__$name"))
            expect(group("other", name), call(name))
        }
    }

    @Test fun shortConflictsDoNotCrossNamespaces() {
        val both = group(legacy, "computer", "sol_vscreen_share") + "," + group(android, "computer", "stop")
        expect(both, call("computer"))
        expect(both, call("${android}__computer"), call("computer", android))
        expect(both, call("${legacy}__computer"), call("computer", legacy))
        expect(both, call("stop"), call("stop", android))
        expect(both, call("sol_vscreen_share"), call("sol_vscreen_share", legacy))
        expect(both + "," + fn("stop"), call("stop"))
        expect(both + "," + group("other", "stop"), call("stop"))
        expect(both + "," + fn("${android}__computer"), call("${android}__computer"))
        expect(group(legacy, "status", "stop"), call("status"))
        expect(group(android, "sol_vscreen_share"), call("sol_vscreen_share"))
    }
}
