package ai.sol.next.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket

class SolTermuxEnvironmentTest {

    @Test
    fun ansiTerminalBufferHandlesColorsCarriageReturnBackspaceAndClear() {
        val buf = SolAnsiTerminalBuffer(maxLines = 50)
        buf.append("\u001B[1;32msol@android\u001B[0m:~$ echo hi\r\n")
        buf.append("progress 10%\rprogress 100%\n")
        buf.append("abx\bc\n")
        val text = buf.snapshotText()
        assertTrue(text.contains("sol@android:~$ echo hi"))
        assertTrue(text.contains("progress 100%"))
        assertFalse(text.contains("progress 10%"))
        assertTrue(text.contains("abc"))

        buf.append("\u001B[2Jfresh\n")
        assertEquals("fresh\n", buf.snapshotText())
    }

    @Test
    fun netProxyAuthorityParserAndSsrfGuardEnforcePolicy() {
        assertEquals("github.com" to 443, SolTermuxNetProxy.parseAuthority("github.com:443", 443))
        assertEquals("pypi.org" to 443, SolTermuxNetProxy.parseAuthority("pypi.org", 443))
        assertEquals(null, SolTermuxNetProxy.parseAuthority("user@evil.com:443", 443))
        assertEquals(null, SolTermuxNetProxy.parseAuthority("evil.com/path", 443))

        assertTrue(SolTermuxNetProxy.isAllowedHost("github.com", 443))
        assertTrue(SolTermuxNetProxy.isAllowedHost("pypi.org", 443))
        assertFalse(SolTermuxNetProxy.isAllowedHost("169.254.169.254", 80))
        assertFalse(SolTermuxNetProxy.isAllowedHost("metadata.google.internal", 80))
        assertFalse(SolTermuxNetProxy.isAllowedHost("127.0.0.1", 8080))
        assertFalse(SolTermuxNetProxy.isAllowedHost("localhost", 8080))
    }

    @Test
    fun netProxyDisablesCompressionOnlyForEventStreams() {
        val stream = SolTermuxNetProxy.withIdentityForEventStream(
            listOf("Accept" to "application/json, text/event-stream", "Accept-Encoding" to "gzip"),
        )
        assertEquals(listOf("Accept" to "application/json, text/event-stream", "Accept-Encoding" to "identity"), stream)
        val json = listOf("Accept" to "application/json", "Accept-Encoding" to "gzip")
        assertEquals(json, SolTermuxNetProxy.withIdentityForEventStream(json))
    }

    @Test
    fun netProxyForwardsChunkedBodiesWithoutWaitingForConnectionClose() {
        val input = ByteArrayInputStream("6;ext=x\r\n你好\r\n0\r\nX-Trace: 1\r\n\r\n".toByteArray(Charsets.UTF_8))
        val output = ByteArrayOutputStream()
        SolTermuxNetProxy.copyChunkedBody(input.buffered(), output)
        assertEquals("6;ext=x\r\n你好\r\n0\r\nX-Trace: 1\r\n\r\n", output.toString(Charsets.UTF_8))
    }

    @Test
    fun netProxyRejectsUnauthenticatedRequestsAndRedactsToken() {
        SolTermuxNetProxy().use { proxy ->
            assertTrue(proxy.port in 1..65535)
            val redacted = proxy.redact("HTTP_PROXY=${proxy.address}")
            assertFalse(redacted.contains(proxy.address.substringAfter("sol:").substringBefore("@")))

            Socket("127.0.0.1", proxy.port).use { sock ->
                sock.soTimeout = 3000
                sock.getOutputStream().write("CONNECT github.com:443 HTTP/1.1\r\nHost: github.com:443\r\n\r\n".toByteArray())
                sock.getOutputStream().flush()
                val resp = sock.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("Expected 407, got: $resp", resp.contains("407"))
            }
        }
    }

    @Test
    fun tarExtractorExtractsFilesAndBlocksPathTraversal() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "sol-tar-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val tarBytes = buildMinimalTar(
                listOf(
                    "pkg/hello.py" to "print('ok')\n".toByteArray(),
                    "../escape.txt" to "nope".toByteArray(),
                ),
            )
            SolTermuxEnvironment.extractTarStream(ByteArrayInputStream(tarBytes), tmpDir)
            val extracted = File(tmpDir, "pkg/hello.py")
            assertTrue(extracted.isFile)
            assertEquals("print('ok')\n", extracted.readText())
            assertFalse(File(tmpDir.parentFile, "escape.txt").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun embeddedRuntimeExposesTermuxMcpToolsAndBrief() {
        val tools = SolEmbeddedAgentRuntime.buildMcpToolsList().toString()
        assertTrue(tools.contains("sol_termux_exec"))
        assertTrue(tools.contains("sol_termux_status"))

        val instructions = SolEmbeddedAgentRuntime.buildDeveloperInstructions(
            systemPrompt = "",
            mediaStatus = "",
            liveTaskSummary = "",
            termuxBrief = "## Built-in On-Device Linux / Termux Workstation\n- tools: bash, python3/pip, bun/node/npm/ts, git",
        )
        assertTrue(instructions.contains("Built-in On-Device Linux / Termux Workstation"))
        assertTrue(instructions.contains("sol_termux_exec"))
    }

    private fun buildMinimalTar(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, content) in entries) {
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
            val mode = "0000644\u0000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(mode, 0, header, 100, mode.size)
            val sizeOctal = String.format("%011o\u0000", content.size).toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeOctal, 0, header, 124, sizeOctal.size)
            header[156] = '0'.code.toByte()
            val ustar = "ustar\u000000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            val csum = header.sumOf { it.toInt() and 0xFF }
            val csumStr = String.format("%06o\u0000 ", csum).toByteArray(Charsets.US_ASCII)
            System.arraycopy(csumStr, 0, header, 148, csumStr.size)
            out.write(header)
            out.write(content)
            val pad = (512 - (content.size % 512)) % 512
            if (pad > 0) out.write(ByteArray(pad))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }
}
