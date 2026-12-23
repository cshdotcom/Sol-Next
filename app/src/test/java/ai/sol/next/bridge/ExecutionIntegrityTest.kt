package ai.sol.next.bridge

import ai.sol.next.canvas.orbit.ExecutionResultLabel
import ai.sol.next.core.chat.SolConversationStore.PersistedTurn
import ai.sol.next.session.SolSessionHub.TurnOutcome
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test

class ExecutionIntegrityTest {
    @Test fun terminalReceiptWinsInBothOrders() = runBlocking {
        withTimeout(2500) {
            val flow = MutableSharedFlow<TurnOutcome>(extraBufferCapacity = 4)
            val failed = TurnOutcome("mine", "task", "已有文本", false, error = "失败")
            for (textFirst in listOf(true, false)) {
                val result = awaitKernelOutcome(flow) { assign, callback ->
                    assign("mine")
                    if (textFirst) callback("看起来完成了", null)
                    assertTrue(flow.tryEmit(failed.copy(turnId = "other", verified = true, error = null)))
                    assertTrue(flow.tryEmit(failed))
                    if (!textFirst) callback("看起来完成了", null)
                }
                assertEquals(failed, result)
                assertFalse(result.succeeded)
                assertEquals(0, flow.subscriptionCount.value)
            }
            assertFalse(failed.copy(error = null).succeeded)
            assertFalse(failed.copy(verified = true).succeeded)
            assertFalse(failed.copy(verified = true, error = null, partial = true).succeeded)
            assertTrue(failed.copy(verified = true, error = null).succeeded)
            assertEquals("队列已满", awaitKernelOutcome(flow) { _, cb -> cb("", "队列已满") }.error)
            assertNull(withTimeoutOrNull(80) {
                awaitKernelOutcome(flow) { assign, cb -> assign("mine"); cb("只是文本", null) }
            })
            assertEquals(0, flow.subscriptionCount.value)
        }
    }

    @Test fun oldAndNewShellTurnsCannotTurnGreenOnFailure() {
        val old = PersistedTurn("c_1", "$ false", routeInfo = "CLI · Termux 直跑", taskState = "chat",
            replyText = "text\n_exit=1 · 15ms · 内置 Termux Linux 工作站_")
        assertEquals(ExecutionResultLabel("failed", 1), ExecutionResultLabel.from(old))
        assertEquals("verified", ExecutionResultLabel.from(old.copy(taskState = "verified", exitCode = 0)).state)
        assertEquals("failed", ExecutionResultLabel.from(old.copy(taskState = "verified", exitCode = 124)).state)
        assertEquals("unverified", ExecutionResultLabel.from(old.copy(replyText = "OK")).state)
        assertEquals("chat", ExecutionResultLabel.from(old.copy(routeInfo = "CLI")).state)
        for (state in listOf("stopped", "partial", "unverified")) {
            assertEquals(state, ExecutionResultLabel.from(old.copy(routeInfo = "", taskState = state)).state)
        }
    }

    private suspend fun command(script: String, budget: Long = 5000, onLine: (String) -> Unit = {}) =
        CommandSupervisor.run(ProcessBuilder("/bin/sh", "-c", script), budget, { it.replace("PRIVATE_FIXTURE","***") }, onLine)

    @Test fun timeoutAndNonzeroRemainDistinct() = runBlocking {
        val t0 = System.nanoTime()
        val result = command("echo before; exec sleep 3", 1000)
        val elapsed = (System.nanoTime() - t0) / 1_000_000
        assertTrue("elapsed=$elapsed", elapsed in 900..2200)
        assertTrue(result.timedOut)
        assertEquals(124, result.code)
        assertEquals("before", result.stdout)
        assertEquals(1, command("false").code)
        assertFalse(command("exit 124").timedOut)
    }

    @Test fun streamsAreBoundedAndRedacted() = runBlocking {
        val lines = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val result = command("printf 'PRIVATE_FIXTURE\\n'; head -c 300000 /dev/zero >&2; echo done", onLine = { lines.add(it) })
        assertEquals(0, result.code)
        assertEquals("***\ndone", result.stdout)
        assertFalse(lines.any { it.contains("PRIVATE_FIXTURE") })
        assertTrue(result.stderr.length <= CommandSupervisor.LIMIT)
        assertTrue(result.stderr.endsWith("[输出已截断]"))
    }

    @Test fun cancelDuringSilentCommandStopsChild() = runBlocking {
        val pid = CompletableDeferred<Long>()
        val job = launch { command("echo ${'$'}${'$'}; exec sleep 10") { pid.complete(it.toLong()) } }
        val child = withTimeout(3000) { pid.await() }
        withTimeout(1500) { job.cancelAndJoin() }
        assertTrue(ProcessBuilder("kill", "-0", child.toString()).start().waitFor() != 0)
    }
}
