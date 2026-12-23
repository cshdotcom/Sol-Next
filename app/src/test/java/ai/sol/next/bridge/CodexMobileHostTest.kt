// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexMobileHostTest {
    private fun session() = SolEmbeddedAgentRuntime.WebSession(
        emptyMap(), emptyList(), "test", File("."), release = {},
    )

    // The process ignores graceful shutdown and keeps the reader blocked until forced out.
    private class StuckProcess : Process() {
        private val stdout = PipedInputStream()
        private val writer = PipedOutputStream(stdout)
        var terminated = false
        var forced = false
        init { writer.write("SOL_LISTEN 12345\nSOL_WINDOW_READY\n".toByteArray()) }
        override fun getInputStream() = stdout
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor() = error("Unexpected unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit) = forced
        override fun exitValue() = if (forced) 0 else throw IllegalThreadStateException()
        override fun destroy() { terminated = true }
        override fun destroyForcibly(): Process {
            forced = true
            writer.close()
            return this
        }
    }

    @Test
    fun logoutStopsAnUnresponsiveProcessEvenWhenStdoutNeverEnds() = runBlocking {
        val child = StuckProcess()
        val active = session()
        var port = 0
        val error = runCatching {
            withTimeout(3_000) {
                CodexMobileHost.serve(active, "test", { true }, {
                    port = it.port
                    active.close()
                }) { child }
            }
        }.exceptionOrNull()
        assertEquals("本机 codex go 已断开，请重新连接", error?.message)
        assertEquals(12345, port)
        assertTrue(child.terminated && child.forced)
    }

    @Test
    fun switchedAccountCannotPublishThePreviousEndpoint() = runBlocking {
        val child = StuckProcess()
        var owned = true
        var published = false
        val error = runCatching {
            withTimeout(3_000) {
                CodexMobileHost.serve(session(), "test", { owned }, { published = true }) {
                    owned = false
                    child
                }
            }
        }.exceptionOrNull()
        assertEquals("本机登录会话已关闭", error?.message)
        assertFalse(published)
        assertTrue(child.forced)
    }

    @Test
    fun appServerTurnMarkersHoldBackgroundLeaseOnlyDuringTheTurn() = runBlocking {
        val out = PipedOutputStream()
        val input = PipedInputStream(out)
        val child = object : Process() {
            @Volatile var forced = false
            override fun getInputStream() = input
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun waitFor() = error("Unexpected unbounded wait")
            override fun waitFor(timeout: Long, unit: TimeUnit) = forced
            override fun exitValue() = if (forced) 0 else throw IllegalThreadStateException()
            override fun destroy() { }
            override fun destroyForcibly(): Process {
                forced = true
                out.close()
                return this
            }
        }
        val active = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        var ready = false
        val run = launch {
            runCatching {
                CodexMobileHost.serve(session(), "test", { true }, { ready = true }, { active.add(it) }) { child }
            }
        }
        out.write("SOL_LISTEN 12345\nSOL_WINDOW_READY\n".toByteArray())
        out.flush()
        withTimeout(2_000) { while (!ready) kotlinx.coroutines.yield() }
        out.write("SOL_TURN_ACTIVE\n".toByteArray()); out.flush()
        withTimeout(2_000) { while (active.lastOrNull() != true) kotlinx.coroutines.yield() }
        out.write("SOL_TURN_IDLE\n".toByteArray()); out.flush()
        withTimeout(2_000) { while (active.lastOrNull() != false) kotlinx.coroutines.yield() }
        child.destroyForcibly()
        run.join()
        assertEquals(listOf(true, false, false), active)
    }

    @Test
    fun closedSessionDoesNotLaunchAChild() = runBlocking {
        var started = false
        val closed = session().also { it.close() }
        val error = runCatching {
            CodexMobileHost.serve(closed, "test", { true }, {}) {
                started = true
                error("Unexpected launch")
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertFalse(started)
    }

    @Test
    fun preferredLoopbackPortIsDeterministicAndInSafeRange() {
        val a1 = CodexMobileHost.preferredLoopbackPort("ai.sol.next", "user-1")
        val a2 = CodexMobileHost.preferredLoopbackPort("ai.sol.next", "user-1")
        val b = CodexMobileHost.preferredLoopbackPort("ai.sol.next", "user-2")
        assertEquals(a1, a2)
        assertTrue(a1 in 49152..59999)
        assertTrue(b in 49152..59999)
        assertTrue(a1 != b)
    }
}
