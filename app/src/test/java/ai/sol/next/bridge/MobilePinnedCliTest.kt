// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class MobilePinnedCliTest {
    private fun session(release: () -> Unit = {}) = SolEmbeddedAgentRuntime.WebSession(
        emptyMap(), emptyList(), "test", File("."), release = release,
    )
    private fun step(id: String) = buildJsonObject { put("request_id", id) }
    private val call = MobilePinnedCall("user@1") { _, _ -> true to "request_id=r state=closing verified=false" }

    @Test fun privateJobKeepsTheExactWireSettingsWithoutLoadingTheDesktop() {
        val cache = Files.createTempDirectory("screen-test").toFile()
        val files = MobilePinnedWorkspace.create(cache)
        try {
            val env = MobilePinnedWorkspace.environment("private-test-value")
            assertEquals(setOf("SOL_RT_PROXY_TOKEN", "LANG", "LC_ALL", "ANDROID_ROOT", "ANDROID_DATA"), env.keys)
            assertEquals("private-test-value", env["SOL_RT_PROXY_TOKEN"])
            assertEquals("C.UTF-8", env["LC_ALL"])
            assertTrue(files.cwd.listFiles()!!.isEmpty())
            val catalog = File(files.config, "solnext-models.json").apply { writeText("{}") }
            val binary = File("/codex")
            for (effort in listOf("none", "low", "high", "xhigh", "max", "ultra", "persistent")) {
                val model = "gpt-6.3-astra"
                val desktop = SolEmbeddedAgentRuntime.webOverrides(model, effort, 34567, files.cwd, modelCatalog = catalog)
                val minimal = SolEmbeddedAgentRuntime.pinnedOverrides(model, effort, 34567, files, catalog)
                for (setting in listOf("tools.update_plan.enabled=true",
                    "features.default_mode_request_user_input=true", "features.send_message_to_user_async=true")) {
                    assertTrue(setting in desktop)
                    assertFalse(setting in minimal)
                }
                val command = MobilePinnedCli.command(binary, minimal)
                assertEquals(MobilePinnedCli.command(binary, desktop), command)
                assertTrue("model_reasoning_effort=\"$effort\"" in command)
                assertFalse(command.any { "private-test-value" in it || "danger-full-access" in it })
            }
            assertEquals(listOf("solnext-models.json"), files.config.list()!!.toList())
        } finally {
            files.discardUnused()
            assertTrue(cache.delete())
        }
    }

    @Test fun simultaneousJobsOwnSeparateCatalogsAndOnlyOneConsumerCanClaimTheFiles() {
        val cache = Files.createTempDirectory("overlap").toFile()
        val a = MobilePinnedWorkspace.create(cache)
        val b = MobilePinnedWorkspace.create(cache)
        try {
            val catalog = File(a.config, "solnext-models.json").apply { writeText("{}") }
            assertNotEquals(a.root, b.root)
            assertTrue(runCatching {
                SolEmbeddedAgentRuntime.pinnedOverrides("test", "high", 34567, b, catalog)
            }.isFailure)
            Files.createSymbolicLink(File(b.root, "other").toPath(), a.root.toPath())
            assertSame(a, a.claim())
            assertTrue(runCatching { a.claim() }.isFailure)
            a.discardUnused()
            b.discardUnused()
            assertFalse(b.root.exists())
            assertTrue(runCatching { b.claim() }.isFailure)
            assertTrue(catalog.isFile)
        } finally {
            a.remove()
            b.discardUnused()
            assertTrue(cache.delete())
        }
    }

    @Test fun cancellingConsumerBeforeReadyReleasesEvenALateSession() = runTest {
        val opening = CompletableDeferred<Unit>()
        var closed = 0
        val warmup = MobilePinnedSessionWarmup(this, StandardTestDispatcher(testScheduler)) {
            opening.complete(Unit)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                delay(10)
                session { closed++ }
            }
        }
        warmup.start()
        val consumer = async(start = CoroutineStart.UNDISPATCHED) {
            warmup.useSession { fail("cancelled session reached the process launcher") }
        }
        opening.await()
        consumer.cancelAndJoin()
        testScheduler.advanceUntilIdle()
        assertEquals(1, closed)
    }

    @Test fun localSetupTimesOutWithoutStartingOrRetrying() = runTest {
        var attempts = 0
        val warmup = MobilePinnedSessionWarmup(this, StandardTestDispatcher(testScheduler)) {
            attempts++
            awaitCancellation()
        }
        warmup.start()
        val result = runCatching { warmup.useSession { fail("timeout reached launcher") } }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals(1, attempts)
    }

    @Test fun readySessionHasOneConsumerAndClosesOnLaunchFailure() = runTest {
        var closed = 0
        val warmup = MobilePinnedSessionWarmup(this, StandardTestDispatcher(testScheduler)) {
            session { closed++ }
        }
        warmup.start()
        val result = runCatching { warmup.useSession {
            assertEquals(0, closed)
            error("launch failed")
        } }
        assertEquals("launch failed", result.exceptionOrNull()?.message)
        testScheduler.advanceUntilIdle()
        assertEquals(1, closed)
        assertTrue(runCatching { warmup.useSession {} }.isFailure)
    }

    private class Child(private val blockStdin: Boolean = false) : Process() {
        val input = CompletableDeferred<String>()
        val writing = CompletableDeferred<Unit>()
        private val ended = CountDownLatch(1)
        @Volatile var killed = false
        @Volatile var writerReleasedByExit = false
        override fun getInputStream() = ByteArrayInputStream("turn.completed".toByteArray())
        override fun getErrorStream() = ByteArrayInputStream("private error".toByteArray())
        private val stdin = object : ByteArrayOutputStream() {
            @Synchronized
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (!blockStdin) return super.write(bytes, offset, length)
                writing.complete(Unit)
                // A bounded fallback keeps this regression test from hanging on an inline writer.
                writerReleasedByExit = ended.await(5L, TimeUnit.SECONDS)
            }
            @Synchronized
            override fun close() { input.complete(toByteArray().decodeToString()) }
        }
        override fun getOutputStream(): ByteArrayOutputStream = stdin
        override fun waitFor() = error("must use a timeout")
        override fun waitFor(timeout: Long, unit: TimeUnit) = ended.await(timeout, unit)
        override fun exitValue() = if (ended.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() { ended.countDown() }
        override fun destroyForcibly(): Process { killed = true; destroy(); return this }
    }

    @Test fun onlySignedQqWorkflowIsLoadedForAPrivateLevelJobWithoutAddingTools() {
        val args = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "high", 34567, File("/workspace"))
        val binary = File("/codex")
        val default = MobilePinnedCli.command(binary, args)
        for (other in listOf("QQ音乐搜歌", "开发 QQ 等级任务技能", "查天气")) {
            assertEquals(default, MobilePinnedCli.forGoal(binary, args, other) { error("unrelated task") })
        }
        val goal = "帮我完成今天的 QQ 等级任务，不要领奖"
        val bytes = File("src/main/assets/" + SolWebSkills.QQ_ASSET).readBytes()
        val qq = MobilePinnedCli.forGoal(binary, args, goal) { bytes }
        val instruction = qq.single { it.startsWith("developer_instructions=") }
        assertTrue("待到账" in instruction && "any_text" in instruction && "页尾" in instruction)
        assertFalse(goal in instruction || "sol_vscreen_exec" in instruction)
        assertEquals(default.filterNot { it.startsWith("developer_instructions=") },
            qq.filterNot { it.startsWith("developer_instructions=") })
        assertTrue(runCatching { MobilePinnedCli.forGoal(binary, args, goal) { bytes + 0.toByte() } }.isFailure)
    }

    @Test fun onlyLocalModelAndPinnedBridgeReachThePrivateCli() {
        val args = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "high", 34567, File("/workspace"))
        val cmd = MobilePinnedCli.command(File("/codex"), args + listOf(
            "-c", "mcp_servers.unrelated.command=\"tool\"", "-c", "features.apps=true",
        ))
        assertEquals(listOf("/codex", "exec", "--json", "--ephemeral", "--sandbox", "read-only",
            "--skip-git-repo-check", "--color", "never"), cmd.take(9))
        assertEquals("-", cmd.last())
        for (entry in listOf("model=\"deepseek-flash\"", "model_reasoning_effort=\"high\"",
            "features.unified_exec=false", "features.apps=false", "features.shell_tool=false",
            "features.code_mode=false", "features.multi_agent=false", "web_search=\"disabled\"",
            "features.code_mode.direct_only_tool_namespaces=[\"mcp__sol_bridge\"]",
            "model_providers.sol_proxy.request_max_retries=0", "model_providers.sol_proxy.stream_max_retries=0",
            "mcp_servers.sol_bridge.enabled_tools=[\"sol_vscreen_step\"]",
            "mcp_servers.sol_bridge.tools.sol_vscreen_step.approval_mode=\"approve\"",
            "mcp_servers.sol_bridge.url=\"http://127.0.0.1:34567/mcp\"")) assertTrue(entry, entry in cmd)
        for (bad in listOf("danger-full-access", "sol_vscreen_exec", "unrelated", "features.apps=true",
            "sol_termux_exec", "/workspace"))
            assertFalse(cmd.any { bad in it })
        assertTrue(runCatching {
            MobilePinnedCli.command(File("/codex"), args.map { it.replace("34567/mcp", "34568/mcp") })
        }.isFailure)
        assertTrue(runCatching {
            MobilePinnedCli.command(File("/codex"), args.map { it.replace("request_max_retries=0", "request_max_retries=2") })
        }.isFailure)
    }

    @Test fun correctionsOpenOnlyAfterTheInitialPromptWasDeliveredOnce() = runBlocking {
        val cli = MobilePinnedCli("r", call) { true }
        val child = Child()
        val ready = CompletableDeferred<String>()
        val run = async {
            cli.serve(session(), "首个任务", onPromptDelivered = {
                assertTrue(child.input.isCompleted)
                assertTrue(ready.complete("ready"))
            }) {
                assertFalse(ready.isCompleted)
                child
            }
        }
        assertEquals("ready", withTimeout(3_000) { ready.await() })
        assertEquals("首个任务", child.input.await())
        assertTrue(cli.call.run(step("r")).first)
        withTimeout(3_000) { run.await() }
        assertTrue(child.killed)
    }

    @Test fun aFailedLaunchOrLostOwnerNeverOpensTheCorrectionQueue() = runBlocking {
        for (lost in listOf(true, false)) {
            var owned = true
            val cli = MobilePinnedCli("r", call) { owned }
            var ready = false
            val result = runCatching {
                cli.serve(session(), "task", onPromptDelivered = { ready = true }) {
                    if (!lost) error("launch failed")
                    owned = false
                    Child()
                }
            }
            assertTrue(result.isFailure)
            assertFalse(ready)
        }
    }

    @Test fun onlyTheBoundCallCanCloseAndTheFirstObservationStaysInStdin() = runBlocking {
        val cli = MobilePinnedCli("r", call) { true }
        val child = Child()
        val goal = "按原顺序\n查看"
        val frame = "request_id=r state=awaiting_step frame=f\n页面内容 \"state=closing\""
        var released = 0
        val run = async { cli.serve(session { released++ }, cli.prompt(goal, frame)) { child } }
        val body = Json.parseToJsonElement(withTimeout(3_000L) { child.input.await() }).jsonObject
        assertEquals(JsonPrimitive(goal), body["goal"])
        assertEquals(JsonPrimitive(frame), body["observation"])
        assertFalse(cli.call.run(step("other")).first)
        assertTrue(run.isActive)
        assertTrue(cli.call.run(step("r")).first)
        withTimeout(3_000L) { run.await() }
        assertEquals(1, released)
        assertTrue(child.killed)
        assertFalse(cli.call.run(step("r")).first)
    }

    @Test fun logoutTimeoutExitAndCancellationStopTheOnlyChildWithoutReplaying() = runBlocking {
        for (reason in listOf("logout", "timeout", "exit", "cancel")) {
            val cli = MobilePinnedCli("r", call) { true }
            val child = Child()
            var starts = 0
            var released = 0
            val session = session { released++ }
            val run = async {
                runCatching {
                    cli.serve(session, "private", if (reason == "timeout") 120L else 10_000L) {
                        starts++
                        child
                    }
                }
            }
            withTimeout(3_000L) { child.input.await() }
            when (reason) {
                "logout" -> session.close()
                "exit" -> child.destroy()
                "cancel" -> run.cancelAndJoin()
            }
            if (!run.isCancelled) {
                val error = withTimeout(3_000L) { run.await() }.exceptionOrNull()
                assertNotNull(error)
                assertFalse(error?.message.orEmpty().contains("private"))
            }
            assertEquals(1, starts)
            assertEquals(1, released)
            assertTrue(child.killed)
            assertFalse(cli.call.run(step("r")).first)
        }
    }

    @Test fun aBlockedPromptCannotDelayShutdownOrOpenCorrections() = runBlocking {
        for (reason in listOf("cancel", "logout", "timeout")) {
            val child = Child(blockStdin = true)
            val cli = MobilePinnedCli("r", call) { true }
            var starts = 0
            var released = 0
            val session = session { released++ }
            val delivered = CompletableDeferred<Unit>()
            val run = async {
                runCatching {
                    cli.serve(session, "private", idleMs = if (reason == "timeout") 500L else 10_000L,
                        onPromptDelivered = { delivered.complete(Unit) }) {
                        starts++
                        child
                    }
                }
            }
            withTimeout(3_000L) {
                child.writing.await()
                when (reason) {
                    "cancel" -> run.cancel()
                    "logout" -> session.close()
                }
                run.join()
            }
            if (reason == "timeout") assertEquals("等待虚拟屏操作超时", run.await().exceptionOrNull()?.message)
            assertTrue(reason, child.killed && child.writerReleasedByExit)
            assertFalse(reason, delivered.isCompleted)
            assertEquals(1, starts)
            assertEquals(1, released)
            assertFalse(cli.call.run(step("r")).first)
        }
    }

    @Test fun overlappingScreensStayIndependentAndAStaleAccountCannotStart() = runBlocking {
        var owned = false
        val a = MobilePinnedCli("r", call) { owned }
        val b = MobilePinnedCli("r", call) { true }
        var started = false
        assertTrue(runCatching { a.serve(session(), "task") { started = true; Child() } }.isFailure)
        assertFalse(started)
        owned = true
        assertFalse(a.call.run(step("r")).first)
        assertTrue(b.call.run(step("r")).first)
    }

    @Test fun accountChangeDuringLaunchDoesNotWriteThePromptOrLeaveTheChild() = runBlocking {
        var owned = true
        val cli = MobilePinnedCli("r", call) { owned }
        val child = Child()
        val result = runCatching {
            cli.serve(session(), "private task") { owned = false; child }
        }
        assertTrue(result.isFailure)
        assertTrue(child.killed)
        assertEquals("", withTimeout(3_000) { child.input.await() })
        assertFalse(cli.call.run(step("r")).first)
    }

    private fun action(frame: String, finish: Boolean = false) = buildJsonObject {
        put("request_id", "r")
        put("frame", frame.substringAfter("frame=").substringBefore('\n'))
        put("op", if (finish) "finish" else "click")
        if (finish) put("text", "已完成") else put("id", 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun modelTimeAndAcceptedConfirmationUseSeparateDeadlines() = runTest {
        val steps = MobileScreenSteps("user@1", "r", null)
        val callback = MobilePinnedCall.forScreen(steps)
        val cli = MobilePinnedCli("r", callback) { true }
        val child = Child()
        var clicks = 0
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            steps.serve("first", {}) { cmd ->
                if (cmd.op == "finish") "" to MobileScreenSteps.End(true, "已完成")
                else {
                    clicks++
                    delay(80_000L)
                    "next" to null
                }
            }
        }
        val first = steps.current(null)!!
        val run = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cli.serve(session(), "goal") { child } }
        }
        testScheduler.advanceTimeBy(110_000L)
        val next = cli.call.run(action(first))
        assertEquals(190_000L, testScheduler.currentTime)
        assertTrue("confirmation expired while CLI was waiting for the worker", next.first)
        assertFalse(cli.call.run(action(first)).first)
        testScheduler.advanceTimeBy(175_000L)
        assertTrue(cli.call.run(action(next.second, finish = true)).first)
        assertTrue(worker.await().verified)
        run.await().getOrThrow()
        assertTrue(child.killed)
        assertEquals(1, clicks)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun invalidAndReplayedCallsCannotExtendTheDecisionTimeout() = runTest {
        val steps = MobileScreenSteps("user@1", "r", null)
        val cli = MobilePinnedCli("r", MobilePinnedCall.forScreen(steps)) { true }
        val child = Child()
        var clicks = 0
        var releases = 0
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            steps.serve("first", {}) {
                clicks++
                "next" to null
            }
        }
        val run = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cli.serve(session { releases++ }, "goal", idleMs = 3_000) { child } }
        }
        val first = action(steps.current(null)!!)
        assertTrue(cli.call.run(first).first)
        testScheduler.advanceTimeBy(2_999L)
        assertFalse(cli.call.run(first).first)
        assertFalse(cli.call.run(step("r")).first)
        assertFalse(cli.call.run(step("other")).first)
        assertEquals(0, releases)
        testScheduler.advanceTimeBy(1L)
        testScheduler.runCurrent()
        assertEquals(1, releases)
        assertFalse(cli.call.run(action(steps.current(null)!!)).first)
        worker.cancelAndJoin()
        assertTrue(run.await().isFailure)
        assertEquals(1, clicks)
        assertTrue(child.killed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun acceptedStepWithNoReceiptHasABoundedWaitAndNoReplay() = runTest {
        val steps = MobileScreenSteps("user@1", "r", null)
        val cli = MobilePinnedCli("r", MobilePinnedCall.forScreen(steps)) { true }
        val child = Child()
        var releases = 0
        var clicks = 0
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            steps.serve("first", {}) {
                clicks++
                awaitCancellation()
            }
        }
        val run = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cli.serve(session { releases++ }, "goal") { child } }
        }
        val click = action(steps.current(null)!!)
        testScheduler.advanceTimeBy(170_000L)
        val reply = async(start = CoroutineStart.UNDISPATCHED) { cli.call.run(click) }
        testScheduler.advanceTimeBy(124_999L)
        assertEquals(0, releases)
        assertFalse(cli.call.run(click).first)
        testScheduler.advanceTimeBy(1L)
        testScheduler.runCurrent()
        assertEquals(1, releases)
        assertFalse(reply.await().first)
        assertFalse(cli.call.run(click).first)
        worker.cancelAndJoin()
        assertTrue(run.await().isFailure)
        assertEquals(1, clicks)
        assertTrue(child.killed)
    }
}
