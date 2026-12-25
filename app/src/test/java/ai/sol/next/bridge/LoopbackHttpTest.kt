// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LoopbackHttpTest {
    private val start = "POST /v1/responses HTTP/1.1\r\n"
    private val chunked = start + "Transfer-Encoding: Chunked\r\n\r\n"

    private fun read(wire: String) = LoopbackHttp.read(wire.byteInputStream().buffered()) { true }

    private fun rejected(wire: String, status: Int = 400) {
        val failure = assertThrows(LoopbackHttp.Failure::class.java) { read(wire) }
        assertEquals(status, failure.status)
        assertEquals("HTTP $status", failure.message)
    }

    @Test fun fixedLengthUsesBytesAndDoesNotConsumeTheNextMessage() {
        val payload = """{"input":"文档"}"""
        val n = payload.toByteArray().size
        val wire = start + "Content-Length: $n\r\nAuThOrIzAtIoN:\tBearer test \r\n\r\n" + payload + "!"
        val input = BufferedInputStream(wire.byteInputStream(), 3)
        val request = checkNotNull(LoopbackHttp.read(input) { it["authorization"] == "Bearer test" })
        assertEquals("POST", request.method)
        assertEquals("/v1/responses", request.path)
        assertEquals(payload, request.body.decodeToString())
        assertEquals('!'.code, input.read())
    }

    @Test fun cleanDisconnectAndBodylessMcpAreDistinctFromTruncatedHeaders() {
        assertNull(read(""))
        val get = checkNotNull(read("GET /mcp?test HTTP/1.1\r\nHost: localhost\r\n\r\n"))
        assertEquals("GET", get.method)
        assertEquals("/mcp?test", get.path)
        assertTrue(get.body.isEmpty())
        for (wire in listOf("P", start, start + "Host: x\r", start + "Host: x\n\n", start + "Host: x\r\n\r")) {
            rejected(wire)
        }
    }

    @Test fun authorizationPrecedesAnyBodyReadForBothEncodings() {
        for (header in listOf("Content-Length: 16777216", "Transfer-Encoding: chunked")) {
            val raw = (start + header + "\r\n\r\n" + "data").byteInputStream()
            val input = BufferedInputStream(raw, 1)
            val failure = assertThrows(LoopbackHttp.Failure::class.java) {
                LoopbackHttp.read(input) { false }
            }
            assertEquals(401, failure.status)
            assertEquals(4, raw.available())
        }
    }

    @Test fun chunkExtensionsAndTrailersRemainSupportedAcrossBufferSegments() {
        val payload = "z".repeat(8193)
        val wire = chunked + "2001;id=first\r\n$payload\r\n3\r\n屏\r\n0\r\nX-Test: ok\r\n\r\n"
        assertEquals(payload + "屏", checkNotNull(read(wire)).body.decodeToString())
    }

    @Test fun completeJsonPrefixIsNeverDispatchedWithoutItsWholeFrame() {
        rejected(start + "Content-Length: 3\r\n\r\n{}")
        for (suffix in listOf(
            "3\r\n{}", "2\r\n{}", "2\r\n{}\n0\r\n\r\n", "2\r\n{}\r\n",
            "2\r\n{}\r\n0\r\n", "2\r\n{}\r\n0\r\nX-Test: missing-end\r\n",
            "2\r\n{}\r\n0\r\nAuthorization: changed\r\n\r\n",
            "2\r\n{}\r\n0\r\nContent-Length: 2\r\n\r\n",
        )) rejected(chunked + suffix)
    }

    @Test fun rejectsAmbiguousHeadersAndMalformedNumbers() {
        for (field in listOf(
            "Content-Length: 1\r\ncontent-length: 2", "Authorization: a\r\nAUTHORIZATION: b",
            "Content-Length: 0\r\nTransfer-Encoding: chunked", "Transfer-Encoding: gzip, chunked",
            "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked", "Content-Length : 0",
            " broken", "Content-Length: -1", "Content-Length: +0", "Content-Length: 0x10",
        )) rejected(start + field + "\r\n\r\n")
        for (size in listOf("-1", "+1", "0x2", "1g", "")) rejected(chunked + size + "\r\n")
    }

    @Test fun headerAndTrailerBudgetsIncludeLineDelimiters() {
        val room = 65536 - start.length - "X: \r\n\r\n".length
        val header = start + "X: " + "a".repeat(room)
        assertTrue(checkNotNull(read(header + "\r\n\r\n")).body.isEmpty())
        rejected(header + "a\r\n\r\n", 431)
        rejected(chunked + "1;" + "a".repeat(65536), 431)
        rejected(chunked + "0\r\nX: " + "a".repeat(65536), 431)
    }

    @Test fun limitsApplyBeforeAllocationAndAcrossAllChunks() {
        rejected(start + "Content-Length: 16777217\r\n\r\n", 413)
        rejected(start + "Content-Length: 99999999999999999999999\r\n\r\n", 413)
        rejected(chunked + "1000001\r\n", 413)
        rejected(chunked + "1\r\na\r\n1000000\r\n", 413)
    }

    @Test fun originalSixteenMiBLimitIsInclusive() {
        val max = 16 * 1024 * 1024
        val head = (start + "Content-Length: $max\r\n\r\n").byteInputStream()
        val data = object : InputStream() {
            var remaining = max
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len, remaining)
                bytes.fill(0, off, off + n)
                remaining -= n
                return n
            }
        }
        val request = LoopbackHttp.read(SequenceInputStream(head, data).buffered()) { true }
        assertEquals(max, checkNotNull(request).body.size)
        assertEquals(0, data.remaining)
    }

    @Test fun concurrentSocketsKeepAuthAndBodiesSeparate() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..64).map { i ->
                pool.submit<String> {
                    val body = "$i".repeat(100)
                    val wire = start + "Authorization: Bearer $i\r\nContent-Length: ${body.length}\r\n\r\n" + body
                    val req = LoopbackHttp.read(wire.byteInputStream().buffered()) {
                        it["authorization"] == "Bearer $i"
                    }
                    checkNotNull(req).body.decodeToString()
                }
            }
            tasks.forEachIndexed { index, task ->
                assertEquals((index + 1).toString().repeat(100), task.get(5, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }
    @Test fun concurrentLargeBodiesDoNotBlockControlAndReturnCapacityOnFailure() {
        val quota = LoopbackHttp.BodyBudget(64)
        val large = start + "Content-Length: 131072\r\n\r\n" + "z".repeat(131072)
        fun parse(wire: String) = quota.Lease().use { lease ->
            LoopbackHttp.read(wire.byteInputStream().buffered(), lease) { true }
        }
        quota.Lease().use { first ->
            assertNotNull(LoopbackHttp.read(large.byteInputStream().buffered(), first) { true })
            assertEquals(429, assertThrows(LoopbackHttp.Failure::class.java) { parse(large) }.status)
            assertEquals(429, assertThrows(LoopbackHttp.Failure::class.java) {
                parse(chunked + "10000\r\n" + "z".repeat(65536) + "\r\n1\r\nx\r\n0\r\n\r\n")
            }.status)
            assertNotNull(parse(start + "Content-Length: 2\r\n\r\n{}"))
        }
        assertEquals(400, assertThrows(LoopbackHttp.Failure::class.java) { parse(large.dropLast(1)) }.status)
        assertNotNull(parse(large))
    }
}
