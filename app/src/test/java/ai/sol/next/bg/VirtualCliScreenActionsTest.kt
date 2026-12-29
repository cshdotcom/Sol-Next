// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.MobileQqLevel
import ai.sol.next.bridge.ScreenCondition
import ai.sol.next.core.agent.ClickOriginProof
import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VirtualCliScreenActionsTest {
    private val search = UiElement(7, "button", "搜索", bounds = UiBounds(100, 50, 250, 120), clickable = true)
    private fun page(vararg controls: UiElement) =
        UiSnapshot(1, displayId = 7, pkg = "app.example", activity = "Home", elements = controls.toList())

    private class Driver(var frame: UiSnapshot) : OsDriverPort {
        var seq = 0L
        var foreground = frame.pkg
        var owns = true
        var visual: UiSnapshot? = null
        var last: UiSnapshot? = null
        var confirms = 0
        var consent: () -> Boolean = { false }
        var afterClick: () -> Unit = {}
        var afterType: () -> Unit = {}
        var afterScroll: suspend () -> GroundedActionResult = { GroundedActionResult(true, "") }
        var helperMissing = false
        var backUncertain = false
        var onWait: suspend (Long) -> Unit = { delay(it) }
        var wakes = 0
        var foregroundReads = 0
        var signature = ""
        var signatureReads = 0
        var visualReads = 0
        var inlineVisual = false
        var onNative: () -> Unit = {}
        var onVisual: () -> Unit = {}
        val readModes = mutableListOf<Boolean>()
        val actions = mutableListOf<String>()
        var attempts = 0
        fun target(port: OsDriverPort = this) =
            CliScreenActions(port, 7, frame.pkg, { owns }, { attempts++ })
        override fun isConnected() = true
        override fun isBackgroundDisplayActive() = true
        override fun currentForegroundPackage() = foreground.also { foregroundReads++ }
        override fun currentFrameSignature() = signature.also { signatureReads++ }
        override suspend fun awaitForegroundChange(timeoutMs: Long) {
            wakes++
            onWait(timeoutMs)
        }
        override fun readUiGraphSummary() = error("unscoped read")
        override suspend fun captureControlPage(): UiSnapshot? {
            val scope = requireNotNull(currentCoroutineContext()[CliDisplayScope])
            assertEquals(7, scope.displayId)
            assertFalse(scope.claimClick())
            readModes += scope.expanded
            val native = frame.copy(snapshotId = ++seq)
            onNative()
            if (inlineVisual) when (scope.inspectNative(native)) {
                CliDisplayScope.Read.BLOCKED -> return null
                CliDisplayScope.Read.VISUAL -> {
                    visualReads++
                    onVisual()
                    return visual?.copy(snapshotId = native.snapshotId).also { last = it }
                }
                else -> Unit
            }
            return native.also { last = it }
        }
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot? {
            assertTrue(includeAnnotatedImage)
            assertFalse(encodeImage)
            visualReads++
            return visual?.copy(snapshotId = ++seq).also { last = it }
        }
        override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
            confirms++
            return consent()
        }
        override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?,
            longPress: Boolean, longPressDurationMs: Long): GroundedActionResult {
            assertTrue(text == null && xNorm == null && yNorm == null && !longPress)
            val page = requireNotNull(last)
            val scope = requireNotNull(currentCoroutineContext()[CliDisplayScope])
            assertTrue(scope.accepts(true, page.displayId, false))
            assertTrue(scope.claimClick())
            assertFalse("An implicit fallback must not receive a second permit", scope.claimClick())
            val proof = currentCoroutineContext()[ClickOriginProof]
            assertTrue(proof?.matches(page.snapshotId, page.displayId, page.pkg, page.activity,
                page.widthPx, page.heightPx, id, page.elements.single { it.id == id }) == true)
            actions += "click #$id"
            afterClick()
            return GroundedActionResult(true, "driver-private")
        }
        private suspend fun checkDispatch(id: Int?, typing: Boolean) {
            val page = requireNotNull(last)
            val scope = requireNotNull(currentCoroutineContext()[CliDisplayScope])
            assertTrue(scope.accepts(true, page.displayId, false))
            assertEquals(if (typing) page.focusedInput else null, scope.expectedFocus)
            val proof = requireNotNull(currentCoroutineContext()[ClickOriginProof])
            assertTrue(proof.matches(page.snapshotId, page.displayId, page.pkg, page.activity, page.widthPx,
                page.heightPx, id, page.elements.singleOrNull { it.id == id }))
            assertFalse(proof.matches(page.snapshotId + 1, page.displayId, page.pkg, page.activity,
                page.widthPx, page.heightPx, id, page.elements.singleOrNull { it.id == id }))
            assertTrue(scope.claimClick())
            assertFalse(scope.claimClick())
        }
        override suspend fun groundedType(id: Int?, target: String?, text: String, clear: Boolean,
            submit: Boolean): GroundedActionResult {
            if (helperMissing) return GroundedActionResult(false, "private", method = "cli_helper_required")
            assertTrue(id == null && target == null && clear && !submit)
            checkDispatch(requireNotNull(last?.focusedInput?.elementId), typing = true)
            actions += "type"
            frame = frame.copy(focusedInput = frame.focusedInput?.copy(text = text),
                elements = frame.elements.map { it.copy(label = text, value = text) })
            afterType()
            return GroundedActionResult(true, text, verifiedReadback = text)
        }
        override suspend fun groundedScroll(direction: String, id: Int?, findText: String?, maxPages: Int): GroundedActionResult {
            assertNull(findText)
            assertEquals(1, maxPages)
            checkDispatch(id, typing = false)
            actions += direction
            return afterScroll()
        }
        override suspend fun groundedNavigate(action: String): GroundedActionResult {
            if (action == "back") {
                if (helperMissing) return GroundedActionResult(false, "private", method = "cli_helper_required")
                checkDispatch(null, typing = false)
            }
            actions += action
            if (action == "back" && backUncertain)
                return GroundedActionResult(false, "private", method = "cli_back_uncertain")
            return GroundedActionResult(true, "")
        }
        override suspend fun tap(xNorm: Int, yNorm: Int) = error("raw coordinates")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = error("raw swipe")
        override suspend fun openApp(query: String) = error("unexpected launch")
        override suspend fun globalAction(action: String) = error("unscoped action")
    }

    private suspend fun CliScreenActions.step(op: String, id: Int? = null, text: String = "", dir: String = "") =
        run(op, id, text, dir)

    private suspend fun CliScreenActions.await(condition: ScreenCondition, diff: Boolean = false) =
        run("wait_for", condition.id, condition.text, "", condition, diff)

    @Test fun singleUseClickCannotBeRetriedEvenIfAuthorizationFailsOrThrows() {
        var valid = false
        val scope = CliDisplayScope(7, "app.example", true) { valid }
        assertFalse(scope.accepts(true, 0, false))
        assertFalse(scope.accepts(true, null, false))
        assertFalse(scope.accepts(true, 8, false))
        assertFalse(scope.accepts(false, 7, false))
        assertFalse(scope.accepts(true, 7, true))
        assertTrue(scope.accepts(true, 7, false))
        assertFalse(scope.claimClick())
        valid = true
        assertFalse(scope.claimClick())
        val lost = CliDisplayScope(7, "app.example", false) { error("disconnected") }
        assertThrows(IllegalStateException::class.java) { lost.claimClick() }
        assertFalse(lost.claimClick())
    }

    @Test fun shellFallbackIndexesLongListsAndDropsPrivateAndInvisibleRows() {
        fun raw(index: Int, visible: Int = 1, password: Int = 0, editable: Int = 0) =
            listOf("TextView", "item-$index", "", "", "app:id/row", 1, editable, 0, 0, 0, 0,
                visible, password, 100, index, 1200).joinToString("\t")
        val input = ((1..160).map { raw(it) } + listOf(raw(161, password = 1), raw(162, visible = 0),
            raw(163, editable = 1), raw(1005))).joinToString("\n")
        val rows = CliShellIndex.read(input)
        assertEquals(161, rows.size)
        assertEquals("item-160", rows[159].label)
        assertEquals(160, rows[159].index)
        assertTrue(rows.last().label.isBlank())
        assertTrue(rows.none { it.label in setOf("item-161", "item-162", "item-163", "item-1005") })
    }

    @Test fun longListSearchUsesOneExpandedReadAndNoVisualCaptureOrPerNodeForegroundCalls() = runTest {
        val controls = (1..1_200).map {
            val y = it % 480 * 2
            search.copy(id = it, label = if (it == 1_200) "内容".repeat(60) + "末尾目标" else "条目$it",
                bounds = UiBounds(100, y, 400, y + 8))
        }
        val io = Driver(page(*controls.toTypedArray()))
        val cli = io.target()
        cli.step("observe")
        val result = cli.step("find", text = "末尾目标")
        assertTrue(result, result.length <= 6500 && "matches=1" in result && "#1200 " in result && "末尾目标" in result)
        assertEquals(listOf(false, true), io.readModes)
        assertEquals(2, io.foregroundReads)
        assertEquals(0, io.visualReads)
        assertEquals(0, io.attempts)
        assertTrue("dispatched" in cli.step("click", 1200))
        assertEquals(listOf(false, true, true, true), io.readModes)
        assertEquals(listOf("click #1200"), io.actions)
    }

    @Test fun stableVisualWaitReusesTheFrameBetweenBoundedChecks() = runTest {
        val io = Driver(page(search.copy(label = "WebView")))
        io.signature = "device-frame-stable"
        io.visual = page(search.copy(fromOcr = true)).copy(frameDHash = "stable")
        val cli = io.target()
        cli.step("observe")
        val result = cli.await(ScreenCondition(text = "还未出现", timeoutMs = 1000))
        assertTrue("condition=timeout" in result && "#7 " in result)
        assertEquals(1000L, testScheduler.currentTime)
        assertTrue(io.wakes >= 4)
        assertEquals(3, io.visualReads)
        assertEquals(io.wakes - 2, io.signatureReads) // timeout and forced re-read need no signature
        assertTrue(io.actions.isEmpty())
    }

    @Test fun oneTreePerSparseReadAndAFreshReadAfterClick() = runTest {
        val io = Driver(page(search.copy(label = "WebView")))
        io.inlineVisual = true
        io.visual = page(search.copy(fromOcr = true))
        val cli = io.target()
        assertTrue("#7" in cli.step("observe"))
        assertEquals(1L, io.seq)
        assertEquals(1, io.visualReads)
        io.afterClick = { io.frame = page(search.copy(id = 8, label = "结果")) }
        val result = cli.step("click", 7)
        assertTrue(result, "dispatched" in result && "#8" in result)
        assertEquals(listOf("click #7"), io.actions)
        assertEquals(3L, io.seq)
        assertEquals(2, io.visualReads)
        assertEquals(2, cli.timing.reads)
    }

    @Test fun sparseReadCannotRetryAgainstProtectedReplacedOrMissingContent() = runTest {
        for (event in listOf("password", "takeover", "foreground", "loss", "other", "secret", "empty")) {
            val io = Driver(page(search.copy(label = "WebView")))
            io.inlineVisual = true
            io.visual = page(search.copy(label = "private", fromOcr = true))
            val cli = io.target()
            when (event) {
                "password" -> io.frame = io.frame.copy(activity = "PasswordDialog")
                "takeover" -> io.onNative = { io.owns = false }
                "foreground" -> io.onNative = { io.foreground = "elsewhere" }
                "loss" -> io.onVisual = { io.owns = false }
                "other" -> io.visual = io.visual?.copy(displayId = 8)
                "secret" -> io.visual = io.visual?.copy(ocrSummary = "密码")
                "empty" -> io.visual = null
            }
            val result = cli.step("observe")
            assertTrue(event, "blocked" in result && "private" !in result && "#7" !in result)
            assertEquals(event, 1L, io.seq)
            assertEquals(event, if (event in setOf("password", "takeover", "foreground")) 0 else 1, io.visualReads)
            assertTrue("blocked" in cli.step("click", 7))
            assertTrue(io.actions.isEmpty())
        }
    }

    @Test fun oneLiveProbeAtEntryAndAnIndependentProbeAfterCapture() = runTest {
        val io = Driver(page(search))
        var topProbes = 0
        val cli = CliScreenActions(io, 7, io.frame.pkg,
            owns = { topProbes++; io.owns && io.foreground == io.frame.pkg },
            beforeAction = { io.attempts++ }, boundForeground = { io.owns && io.currentForegroundPackage() == io.frame.pkg })
        assertTrue("#7" in cli.step("observe"))
        assertEquals(1, io.foregroundReads)
        assertEquals(1, topProbes)
        io.onNative = { io.foreground = "elsewhere" }
        assertTrue("blocked" in cli.step("click", 7))
        assertEquals(2, io.foregroundReads)
        assertEquals(2, topProbes)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun timingContainsOnlyFixedTokensAndNumbers() {
        val timing = CliScreenActions.Timing()
        val fields = timing.fields("private", "status=observed condition=private\n#1 private")
        assertFalse("private" in fields)
        assertTrue("op=unknown" in fields && "condition=none" in fields)
        val wait = timing.fields("wait_for", "status=observed condition=matched matches=1\n#8 private")
        assertTrue("condition=matched" in wait && "private" !in wait)
    }

    @Test fun findUsesTheFullPageAndReturnsDistinctRowContextsWithoutScrolling() = runTest {
        val filler = (1..110).map { search.copy(id = it, label = "条目$it", bounds = UiBounds(0, 10, 20, 30)) }
        val tasks = listOf(
            search.copy(id = 201, label = "每日签到", bounds = UiBounds(10, 210, 210, 270)),
            search.copy(id = 202, label = "0/1", bounds = UiBounds(220, 210, 310, 270)),
            search.copy(id = 203, label = "去完成", bounds = UiBounds(600, 210, 900, 270)),
            search.copy(id = 204, label = "阅读", bounds = UiBounds(10, 410, 210, 470)),
            search.copy(id = 205, label = "1/3", bounds = UiBounds(220, 410, 310, 470)),
            search.copy(id = 206, label = "去完成", bounds = UiBounds(600, 410, 900, 470)),
        )
        val io = Driver(page(*(filler + tasks).toTypedArray()))
        val cli = io.target()
        assertFalse("去完成" in cli.step("observe"))
        val result = cli.step("find", text = "去完成")
        assertTrue(result, "matches=2 scrolled=false" in result)
        val first = result.lines().single { it.startsWith("#203 ") }
        val second = result.lines().single { it.startsWith("#206 ") }
        assertTrue(first, "每日签到" in first && "0/1" in first && "阅读" !in first)
        assertTrue(second, "阅读" in second && "1/3" in second && "每日签到" !in second)
        assertEquals(0, io.attempts)
        assertTrue(io.actions.isEmpty())
        io.frame = page(*(filler + tasks.map { if (it.id == 204) it.copy(label = "其他任务") else it }).toTypedArray())
        assertTrue("blocked" in cli.step("click", 206))
        assertTrue(io.actions.isEmpty())
        assertTrue("matches=0" in cli.step("find", text = "页面不存在的目标"))
        assertTrue(io.actions.isEmpty())
    }

    @Test fun findDiffAndWaitOnlyUseDisclosedLabelsAndNeverExposeEditorValues() = runTest {
        val editor = search.copy(id = 2, editable = true, focused = true, label = "private-draft")
        val mail = search.copy(id = 3, label = "private@example.com")
        val io = Driver(page(search, editor, mail))
        val cli = io.target()
        assertFalse("diff " in cli.step("observe"))
        io.frame = page(search, editor.copy(value = "new-private-draft"), mail)
        val found = cli.run("find", null, "private", "", diff = true)
        assertTrue(found, "matches=0" in found && "changed=0" in found)
        assertFalse("private" in found || "example.com" in found)
        val timeout = cli.await(ScreenCondition(text = "private", timeoutMs = 100))
        assertTrue("condition=timeout" in timeout && "private" !in timeout)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun oneClickReturnsTheActualAlternativeWithoutEchoingOrChoosingAnotherAction() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.afterClick = { io.frame = page(search.copy(id = 8, label = "请稍等")) }
        io.onWait = {
            delay(23)
            io.frame = page(search.copy(id = 9, label = "暂停发售"), search.copy(id = 10, label = "返回"))
        }
        val result = cli.run("click", 7, "", "", ScreenCondition(anyText = listOf("已下单", "暂停发售")), diff = true)
        assertTrue(result, "condition=matched matches=1" in result && "added=2[9,10]" in result)
        assertTrue(result.lineSequence().single { it.startsWith("#9 ") }.contains("matched_any=2 \"暂停发售\""))
        assertFalse("已下单" in result || "verified=true" in result)
        assertEquals(listOf("click #7"), io.actions)
        assertEquals(1, io.wakes)
        assertEquals(1, io.attempts)
        assertEquals(3, cli.timing.reads)
        assertTrue(testScheduler.currentTime < 100)
    }

    @Test fun allSixAlternativesShareOneTimeoutAndOneCaptureAtATime() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        val alternatives = (1..6).map { "结果$it" }
        val result = cli.await(ScreenCondition(anyText = alternatives, timeoutMs = 100))
        assertTrue(result, "condition=timeout matches=0" in result && "matched_any=" !in result)
        assertTrue(alternatives.none { it in result })
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(1, cli.timing.reads)
        assertEquals(1, io.wakes)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun visibleAlternativeAvoidsOcrAndMissingAlternativesShareOneWebViewRead() = runTest {
        val bar = (1..4).map { search.copy(id = it, label = "工具$it") }
        val web = search.copy(id = 10, label = "WebView", className = "android.webkit.WebView")
        val io = Driver(page(*(bar + web).toTypedArray()))
        io.inlineVisual = true
        io.visual = page(search.copy(id = 18, fromOcr = true, label = "售罄"))
        val cli = io.target()
        cli.step("observe")
        val native = cli.await(ScreenCondition(anyText = listOf("找不到", "工具3", "售罄")))
        assertTrue(native, "matched_any=2 \"工具3\"" in native && "售罄" !in native)
        assertEquals(0, io.visualReads)
        val visual = cli.await(ScreenCondition(anyText = listOf("已到达", "售罄", "不可用")))
        assertTrue(visual, "matched_any=2 \"售罄\"" in visual && "#18 " in visual)
        assertEquals(1, io.visualReads)
        assertEquals(1, cli.timing.reads)
        assertTrue(io.readModes.takeLast(2).all { it })
        assertTrue(io.actions.isEmpty())
    }

    @Test fun disabledNativeAlternativeCannotHideAUsableResultInTheWebView() = runTest {
        val bar = (1..4).map { search.copy(id = it, label = "工具$it", enabled = false) }
        val io = Driver(page(*(bar + search.copy(label = "WebView")).toTypedArray()))
        io.inlineVisual = true
        io.visual = page(search.copy(id = 18, fromOcr = true, label = "已开放"))
        val cli = io.target()
        cli.step("observe")
        val result = cli.await(ScreenCondition(anyText = listOf("工具2", "已开放"), state = "enabled"))
        assertTrue(result, "matched_any=2 \"已开放\"" in result && "matched_any=1" !in result)
        assertEquals(1, io.visualReads)
        assertEquals(0, io.wakes)
    }

    @Test fun privateSelectorOrLostOwnershipCannotDispatchOrDiscloseAlternatives() = runTest {
        for (secret in listOf("验证码", "contact@example.org", "123456", "[已隐藏]")) {
            val io = Driver(page(search))
            val cli = io.target()
            cli.step("observe")
            val result = cli.run("click", 7, "", "", ScreenCondition(anyText = listOf("搜索", secret)))
            assertTrue(result, "blocked" in result && secret !in result)
            assertEquals(0, io.attempts)
            assertEquals(0, cli.timing.reads)
        }
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.onNative = { io.owns = false }
        val result = cli.await(ScreenCondition(anyText = listOf("搜索", "返回")))
        assertTrue(result, "blocked" in result && "搜索" !in result && "matched_any" !in result)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun clickThenWaitDispatchesExactlyOnceAndReportsOnlyObservedDifferences() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.afterClick = { io.frame = page(search.copy(id = 8, label = "加载中")) }
        io.onWait = {
            delay(45)
            io.frame = page(search.copy(id = 9, label = "查询结果"))
        }
        val result = cli.run("click", 7, "", "", ScreenCondition(text = "查询结果"), diff = true)
        assertTrue(result, result.startsWith("status=dispatched op=click") && "condition=matched" in result)
        assertTrue("added=1[9]" in result && "removed=1[7]" in result && "加载中" !in result)
        assertTrue("#9 " in result && "verified=true" !in result)
        assertEquals(1, io.attempts)
        assertEquals(listOf("click #7"), io.actions)
        assertEquals(1, io.wakes)
        assertTrue(testScheduler.currentTime < 1_500)
    }

    @Test fun waitForStateNeverAcceptsAReusedIdAndWakesImmediatelyForAnExistingMatch() = runTest {
        val box = search.copy(label = "提醒", checkable = true)
        val io = Driver(page(box))
        val cli = io.target()
        cli.step("observe")
        assertTrue("condition=matched" in cli.await(ScreenCondition(id = 7, state = "unchecked")))
        assertEquals(0, io.wakes)
        io.frame = page(box.copy(checked = true))
        val checked = cli.await(ScreenCondition(id = 7, state = "checked"), diff = true)
        assertTrue(checked, "condition=matched" in checked && "changed=1[7]" in checked)
        io.frame = page(box.copy(label = "已被复用", checked = true))
        val recycled = cli.await(ScreenCondition(id = 7, state = "checked"))
        assertTrue(recycled, "condition=target_changed" in recycled && "condition=matched" !in recycled)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun waitForWindowStaysOnTheOriginalAppAndStopsOnTakeoverOrProtectedContent() = runTest {
        for (scenario in listOf("window", "app", "secure", "takeover", "display")) {
            val io = Driver(page(search))
            val cli = io.target()
            cli.step("observe")
            io.onWait = {
                when (scenario) {
                    "window" -> io.frame = page(search.copy(label = "详情")).copy(activity = "Details")
                    "app" -> io.foreground = "outside"
                    "secure" -> io.frame = page(search.copy(label = "验证码 private"))
                    "takeover" -> io.owns = false
                    "display" -> io.frame = page(search.copy(label = "private")).copy(displayId = 0)
                }
            }
            val result = cli.await(ScreenCondition(state = "window_changed"), diff = true)
            if (scenario == "window") {
                assertTrue(result, "condition=matched" in result && "window_changed=true" in result)
            } else {
                assertTrue(result, "status=blocked" in result && "private" !in result && "#7" !in result)
            }
            assertEquals(1, io.wakes)
            assertTrue(io.actions.isEmpty())
        }
    }

    @Test fun timeoutReturnsTheLastActualPageWithoutReplayAndCancellationDropsHandles() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.afterClick = { io.frame = page(search.copy(id = 8, label = "仍在加载")) }
        val timeout = cli.run("click", 7, "", "", ScreenCondition(text = "已更新"))
        assertTrue(timeout, "condition=timeout" in timeout && "仍在加载" in timeout && "已更新" !in timeout)
        assertEquals(1_500L, testScheduler.currentTime)
        assertEquals(listOf("click #7"), io.actions)
        val started = CompletableDeferred<Unit>()
        io.onWait = { started.complete(Unit); awaitCancellation() }
        val waiting = launch { cli.await(ScreenCondition(text = "新页面")) }
        started.await()
        waiting.cancelAndJoin()
        assertTrue("blocked" in cli.step("click", 8))
        assertEquals(listOf("click #7"), io.actions)
    }

    @Test fun oneDispatchUsesTheFreshProofAndReturnsOnlyTheNextScreen() = runBlocking {
        val io = Driver(page(search))
        val cli = io.target()
        assertTrue("blocked" in cli.step("click", 7))
        assertTrue("#7" in cli.step("observe"))
        io.afterClick = { io.frame = page(search.copy(id = 9, label = "结果")) }
        val result = cli.step("click", 7)
        assertTrue(result, result.startsWith("status=dispatched") && "#9" in result && "结果" in result)
        assertFalse("#7" in result || "driver-private" in result || "verified=true" in result)
        assertEquals(listOf("click #7"), io.actions)
        assertEquals(1, io.attempts)
    }

    @Test fun staleAmbiguousReplacedOrProtectedTargetsNeverDispatch() = runBlocking {
        val start = page(search)
        for (other in listOf(
            start.copy(displayId = 0), start.copy(displayId = 10), start.copy(pkg = "foreign"),
            start.copy(activity = "Other"), start.copy(widthPx = 320), page(search, search),
            page(search.copy(label = "删除")), page(search.copy(enabled = false)),
            page(search.copy(bounds = UiBounds(400, 0, 500, 120))),
            start.copy(focusedInput = FocusedInputSnapshot(7, isPassword = true)),
            start.copy(ocrSummary = "安全验证"),
        )) {
            val io = Driver(start)
            val cli = io.target()
            cli.step("observe")
            io.frame = other
            assertTrue("blocked" in cli.step("click", 7))
            assertEquals(0, io.attempts)
            assertTrue(io.actions.isEmpty())
        }
    }

    @Test fun recycledRowCannotReuseAnIdenticalButton() = runBlocking {
        val title = search.copy(id = 1, label = "第一项", bounds = UiBounds(10, 50, 95, 120))
        val button = search.copy(label = "查看")
        val io = Driver(page(title, button))
        val cli = io.target()
        cli.step("observe")
        io.frame = page(title.copy(label = "第二项"), button)
        val changed = cli.step("click", 7)
        assertTrue("blocked" in changed && "第二项" in changed)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun staleForegroundOrLostOwnershipCannotFallBackToAnotherScreen() = runBlocking {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.foreground = "foreign"
        assertTrue("blocked" in cli.step("back"))
        io.foreground = io.frame.pkg
        val changed = CliScreenActions(io, 7, io.frame.pkg, { io.owns }, { io.owns = false })
        changed.step("observe")
        assertTrue("blocked" in changed.step("click", 7))
        assertTrue(io.actions.isEmpty())
        io.owns = true
        cli.step("observe")
        io.afterClick = { io.owns = false }
        assertTrue("uncertain" in cli.step("click", 7))
        assertTrue("blocked" in cli.step("click", 7))
        assertEquals(listOf("click #7"), io.actions)
    }

    @Test fun protectedOperationsNeedFreshConsentAndAnUnchangedPage() = runBlocking {
        for (caption in listOf("发送", "分享", "发布", "确认付款", "Pay now", "转账", "删除")) {
            val button = search.copy(label = caption)
            val io = Driver(page(button))
            val cli = io.target()
            cli.step("observe")
            assertTrue(caption, "blocked" in cli.step("click", 7))
            assertEquals(1, io.confirms)
            io.consent = { io.frame = page(button, search.copy(id = 2, label = "金额已变")); true }
            cli.step("observe")
            assertTrue("blocked" in cli.step("click", 7))
            assertTrue(io.actions.isEmpty())
            io.consent = { true }
            cli.step("observe")
            assertTrue("dispatched" in cli.step("click", 7))
            assertEquals(3, io.confirms)
            assertEquals(listOf("click #7"), io.actions)
        }
    }

    @Test fun focusedTypeDoesNotSubmitEchoOrRefocus() = runBlocking {
        val edit = search.copy(label = "draft-private", value = "draft-private", focused = true, editable = true)
        val page = page(edit).copy(focusedInput = FocusedInputSnapshot(7, "draft-private"))
        val io = Driver(page)
        val cli = io.target()
        assertFalse("draft-private" in cli.step("observe"))
        val result = cli.step("type", 7, "new-private")
        assertTrue("dispatched" in result)
        assertFalse("new-private" in result)
        io.frame = page.copy(focusedInput = null)
        assertTrue("blocked" in cli.step("type", text = "later"))
        cli.step("observe")
        assertTrue("blocked" in cli.step("type", text = "line\nbreak"))
        assertEquals(listOf("type"), io.actions)
    }

    @Test fun typeVerifiesTheEditorEvenIfTheNewPageReusesItsNumberAndText() = runTest {
        val field = search.copy(focused = true, editable = true, resourceId = "city", className = "EditText")
        val input = "河南许昌🌸"
        val changes = listOf<(UiSnapshot) -> UiSnapshot>(
            { it.copy(activity = "Other") },
            { it.copy(widthPx = it.widthPx + 1) },
            { p -> p.copy(elements = p.elements.map { it.copy(resourceId = "destination") }) },
            { p -> p.copy(elements = p.elements.map { it.copy(className = "Other") }) },
            { p -> p.copy(elements = p.elements.map { it.copy(bounds = UiBounds(250, 60, 500, 120)) }) },
            { p -> p.copy(elements = p.elements.map { it.copy(value = "不同内容") }) },
            { p -> p.copy(elements = p.elements + search) },
        )
        for (change in changes) {
            val io = Driver(page(field).copy(focusedInput = FocusedInputSnapshot(7)))
            io.afterType = { io.frame = change(io.frame) }
            val cli = io.target()
            cli.step("observe")
            val result = cli.step("type", text = input)
            assertTrue(result, result.startsWith("status=uncertain"))
            assertFalse(input in result)
            assertEquals(listOf("type"), io.actions)
        }
    }

    @Test fun repeatedUnicodeReplacementOnlyObservesAndStillChecksTheWaitCondition() = runTest {
        val input = "河南许昌🌸".repeat(15)
        val field = search.copy(focused = true, editable = true)
        val io = Driver(page(field).copy(focusedInput = FocusedInputSnapshot(7)))
        io.afterType = {
            io.frame = io.frame.copy(elements = io.frame.elements.map { it.copy(value = input.take(64)) } +
                search.copy(id = 8, label = "已就绪"))
        }
        val cli = io.target()
        cli.step("observe")
        assertTrue(cli.step("type", 7, input).startsWith("status=dispatched"))
        val skipped = cli.step("type", text = input)
        assertTrue(skipped, skipped.startsWith("status=observed"))
        assertFalse("河南" in skipped)
        val waited = cli.run("type", 7, input, "", ScreenCondition("已就绪"))
        assertTrue(waited, "condition=matched" in waited && "河南" !in waited)
        val timeout = cli.run("type", 7, input, "", ScreenCondition("尚未出现", timeoutMs = 180))
        assertTrue(timeout, "condition=timeout" in timeout && "河南" !in timeout)
        assertEquals(listOf("type"), io.actions)
        assertEquals(1, io.attempts)
    }

    @Test fun aCommonPreviewCannotHideDifferentTextBeyondTheFirst64Units() = runTest {
        val prefix = "位置".repeat(32)
        val edit = search.copy(focused = true, editable = true, value = prefix)
        val io = Driver(page(edit).copy(focusedInput = FocusedInputSnapshot(7, prefix + "甲")))
        val cli = io.target()
        cli.step("observe")
        assertTrue(cli.step("type", text = prefix + "乙").startsWith("status=dispatched"))
        assertEquals(listOf("type"), io.actions)
    }

    @Test fun passwordFieldsCannotShortCircuitOrReceiveWrites() = runTest {
        val field = search.copy(focused = true, editable = true, value = "测试")
        val io = Driver(page(field).copy(focusedInput = FocusedInputSnapshot(7, "测试", isPassword = true)))
        val cli = io.target()
        assertTrue(cli.step("observe").startsWith("status=blocked"))
        assertTrue(cli.step("type", 7, "测试").startsWith("status=blocked"))
        assertTrue(io.actions.isEmpty())
    }

    @Test fun hintsAndMaskGlyphsCannotProveAnInputAlreadyMatches() = runTest {
        for ((value, text) in listOf("" to "郑州", "••••" to "••••", "＊＊＊" to "＊＊＊")) {
            val field = search.copy(focused = true, editable = true, value = value, hint = text)
            val io = Driver(page(field).copy(focusedInput = FocusedInputSnapshot(7, text)))
            val cli = io.target()
            cli.step("observe")
            val result = cli.step("type", 7, text)
            assertEquals(listOf("type"), io.actions)
            if (value.isNotEmpty()) assertTrue(result, result.startsWith("status=uncertain"))
        }
    }

    @Test fun webViewNeedsOnlyOcrControlsAndNeverExportsRawEvidence() = runBlocking {
        val io = Driver(page(
            search.copy(id = 1, label = "返回"),
            search.copy(id = 2, label = "", resourceId = "view_container"),
            search.copy(label = "WebView"),
        ))
        io.visual = page(search.copy(fromOcr = true), search.copy(id = 2, label = "a@example.com"))
            .copy(ocrSummary = "private-body", imageBase64 = "private-image", qrCodes = listOf("private-link"))
        val cli = io.target()
        val result = cli.step("observe")
        assertEquals("A sparse WebView needs one native read followed by one OCR read", 2L, io.seq)
        assertTrue(result, "#7" in result && "OCR" in result)
        assertFalse("private" in result || "example.com" in result)
        cli.step("click", 7)
        assertEquals(listOf("click #7"), io.actions)
    }

    @Test fun qqDriverStillOwnsReadOnlyAndFreeTaskPolicy() = runBlocking {
        val header = search.copy(id = 1, label = "QQ等级")
        val task = search.copy(id = 2, label = "每日签到", bounds = UiBounds(50, 300, 250, 365))
        val button = search.copy(label = "去完成", bounds = UiBounds(600, 300, 790, 365))
        val account = search.copy(id = 8, label = "昵称和会话内容")
        for (allowed in listOf(false, true)) {
            val io = Driver(page(header, task, button, account).copy(pkg = VirtualQqEvidence.PKG))
            val policy = VirtualQqEvidence(7, MobileQqLevel.Intent(allowed, false), "QQ等级任务")
            val cli = io.target(VirtualQqDriver(io, policy) { io.owns })
            val result = cli.step("observe")
            assertTrue("去完成" in result && "昵称" !in result)
            cli.step("click", 7)
            assertEquals(if (allowed) 1 else 0, io.actions.size)
            cli.step("click", 7)
            assertEquals(if (allowed) 1 else 0, io.actions.size)
            assertTrue("blocked" in cli.step("type", 7, "abc"))
        }
    }

    @Test fun missingHelperHandshakeNeverFallsThroughToAWriteOrKey() = runTest {
        for (op in listOf("type", "back")) {
            val editor = search.copy(editable = true, focused = true)
            val io = Driver(page(editor).copy(focusedInput = FocusedInputSnapshot(7)))
            io.helperMissing = true
            val cli = io.target()
            cli.step("observe")
            val input = if (op == "type") "contact" else ""
            val result = cli.step(op, text = input)
            assertTrue(result, "status=blocked" in result && "重新连接" in result && "private" !in result)
            io.helperMissing = false
            assertTrue("blocked" in cli.step(op, text = input))
            assertTrue(io.actions.isEmpty())
        }
    }

    @Test fun lostBackReplySkipsTheAttachedConditionAndDoesNotPressAgain() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.backUncertain = true
        val result = cli.run("back", null, "", "", ScreenCondition(text = "搜索"))
        assertTrue(result, result.startsWith("status=uncertain") && "matched" !in result)
        assertEquals(0, io.wakes)
        assertEquals(listOf("back"), io.actions)
    }

    @Test fun acknowledgementLossRequiresNewConsentOnlyOnTheSameScreen() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.backUncertain = true
        assertTrue("uncertain" in cli.step("back"))
        io.backUncertain = false
        io.frame = page(search.copy(id = 17))
        cli.step("observe")
        assertTrue("blocked" in cli.step("back"))
        assertEquals(listOf("back"), io.actions)
        assertEquals(1, io.confirms)
        io.frame = page(search.copy(label = "帮助页面"))
        cli.step("observe")
        assertTrue("dispatched" in cli.step("back"))
        assertEquals(1, io.confirms)
        io.frame = page(search)
        cli.step("observe")
        io.consent = { true }
        assertTrue("dispatched" in cli.step("back"))
        assertEquals(2, io.confirms)
        assertEquals(3, io.actions.size)
    }

    @Test fun confirmedHelperRefusalDoesNotCountAsAnUncertainPress() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        io.helperMissing = true
        assertTrue("blocked" in cli.step("back"))
        io.helperMissing = false
        cli.step("observe")
        assertTrue("dispatched" in cli.step("back"))
        assertEquals(0, io.confirms)
        assertEquals(listOf("back"), io.actions)
    }

    @Test fun unchangedFrameCannotRearmAnAcknowledgedClick() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        cli.step("observe")
        assertTrue("dispatched" in cli.step("click", 7))
        cli.step("observe")
        assertTrue("blocked" in cli.step("click", 7))
        assertEquals(listOf("click #7"), io.actions)
    }

    @Test fun navigationOnlyPerformsOneRequestedOperation() = runBlocking {
        val io = Driver(page(search.copy(scrollable = true)))
        val cli = io.target()
        cli.step("observe")
        cli.step("scroll", 7, dir = "down")
        cli.step("wait")
        cli.step("back")
        assertTrue("blocked" in cli.step("open_app"))
        assertTrue("blocked" in cli.step("scroll", dir = "unknown"))
        assertEquals(listOf("down", "wait", "back"), io.actions)
        assertEquals(2, io.attempts)
    }

    @Test fun clippedAdLabelStillInvalidatesTheResult() = runTest {
        val clock = search.copy(id = 1, label = "09:32", clickable = false)
        val banner = clock.copy(id = 200, label = "广告")
        val middle = (2..160).map { search.copy(id = it, label = "工具$it", bounds = UiBounds(10, 300, 150, 370)) }
        val io = Driver(page(*((listOf(clock) + middle + banner).toTypedArray())))
        val cli = io.target()
        val observed = cli.step("observe")
        assertTrue("09:32" in observed && "广告" !in observed && "truncated" in observed)
        assertFalse(cli.finish("查看时间", clock.label).verified)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun duplicatePricesNeedOneMatchingRowOnBothFrames() = runTest {
        fun row(id: Int, name: String, y: Int) = search.copy(id = id, label = name, clickable = false,
            bounds = UiBounds(20, y, 155, y + 32))
        val coffee = row(1, "咖啡", 10)
        val tea = row(3, "茶", 100)
        val price = row(2, "￥18.90", 10).copy(bounds = UiBounds(210, 10, 322, 42))
        val other = price.copy(id = 4, bounds = UiBounds(210, 100, 322, 132))
        val io = Driver(page(coffee, price, tea, other))
        val cli = io.target()
        cli.step("observe")
        assertTrue(cli.finish("查询咖啡价格", price.label).verified)
        cli.step("observe")
        assertFalse(cli.finish("查询价格", price.label).verified)
        cli.step("observe")
        io.frame = page(coffee, price, tea.copy(label = "咖啡"), other)
        assertFalse(cli.finish("查询咖啡价格", price.label).verified)
        cli.step("observe")
        assertFalse(cli.finish("查询咖啡价格", price.label).verified)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun findAdvancesOverDenseIdenticalLabelsOnlyOnAnUnchangedView() = runTest {
        val list = (1..195).map { search.copy(id = it, label = "查看详情",
            bounds = UiBounds(10, it * 5, 110, it * 5 + 4)) }
        val io = Driver(page(*list.toTypedArray()))
        val cli = io.target()
        cli.step("observe")
        val visible = mutableSetOf<Int>()
        for (index in 1..12) {
            val result = cli.step("find", text = "查看详情")
            assertTrue("matches=195 scrolled=false" in result && result.length <= 6500)
            val batch = result.lines().filter { it.startsWith("#") }.map { it.drop(1).substringBefore(" ").toInt() }
            assertTrue(batch.isNotEmpty() && batch.all { visible.add(it) })
            if ("more=true" !in result) break
        }
        assertEquals((1..195).toSet(), visible)
        assertTrue("range=1-" in cli.step("find", text = "查看详情"))
        io.frame = page(*list.map { if (it.id == 1) it.copy(selected = true) else it }.toTypedArray())
        assertTrue("range=1-" in cli.step("find", text = "查看详情"))
        assertTrue(io.actions.isEmpty())
        assertEquals(0, io.visualReads)
    }

    @Test fun findCanSeeWebContentBehindNativeToolbarWithoutReadingProtectedEditors() = runTest {
        val bar = (1..4).map { search.copy(id = it, label = "工具$it") }
        val web = search.copy(id = 10, label = "WebView", className = "android.webkit.WebView")
        for (state in listOf("plain", "input", "blocked", "switched", "other", "private", "native")) {
            val io = Driver(page(*(bar + web).toTypedArray()))
            io.inlineVisual = true
            io.visual = page(search.copy(id = 18, fromOcr = true, label = "下方内容"))
            val cli = io.target()
            cli.step("observe")
            assertEquals(0, io.visualReads)
            when (state) {
                "input" -> io.frame = page(*(bar + web + search.copy(editable = true)).toTypedArray())
                "blocked" -> io.frame = io.frame.copy(ocrSummary = "密码")
                "switched" -> io.onVisual = { io.owns = false }
                "other" -> io.visual = io.visual!!.copy(displayId = 8)
                "private" -> io.visual = io.visual!!.copy(ocrSummary = "验证码")
            }
            val result = cli.step("find", text = if (state == "native") "工具3" else "下方内容")
            assertEquals(state, if (state in setOf("native","input","blocked")) 0 else 1, io.visualReads)
            assertEquals(state, state == "plain", "#18 " in result)
            if (state == "native") assertTrue("matches=1" in result)
            assertTrue(io.actions.isEmpty())
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun delayedWebPageWakesWithoutEventsAndStillRequiresANewTargetRead() = runTest {
        for (mode in listOf("ordinary", "changed", "foreign", "unchanged", "takeover", "stale", "zero")) {
            val io = Driver(page(search))
            val seq = kotlinx.coroutines.flow.MutableStateFlow(0L)
            val port = object : OsDriverPort by io {
                override suspend fun captureControlPage(): UiSnapshot? {
                    val scope = requireNotNull(currentCoroutineContext()[CliDisplayScope])
                    val origin = LiveScreenObservation(1L, 1L, 101L)
                    if (mode != "ordinary") scope.wake?.arm(if (mode == "foreign") 9 else 7,
                        seq, origin, 16L) {
                        origin.changed(io.owns, if (mode == "stale") 1 else 1 + seq.value, when (mode) {
                            "zero" -> 0L
                            "unchanged" -> 101L
                            else -> 101L + seq.value
                        })
                    }
                    return io.captureControlPage()
                }
            }
            val cli = io.target(port)
            cli.step("observe")
            val start = testScheduler.currentTime
            launch {
                delay(22)
                if (mode == "takeover") io.owns = false
                io.frame = page(search.copy(id = 9, label = "已就绪"))
                seq.value = 1
            }
            val result = cli.await(ScreenCondition(text = "已就绪"))
            // The worker also paces sub-16 ms wall-clock wakes. A virtual clock
            // advances its delay even when no wall-clock time has elapsed.
            val elapsed = testScheduler.currentTime - start
            val expected = if (mode == "changed") 38L else 175L
            assertTrue("$mode elapsed=$elapsed", elapsed in expected..(expected + 16L))
            if (mode == "takeover") {
                assertTrue(result, "blocked" in result && "已就绪" !in result)
            } else {
                assertTrue(result, "condition=matched" in result && "#9 " in result)
                assertEquals(2, cli.timing.reads)
            }
            assertEquals(0, seq.subscriptionCount.value)
            assertTrue(io.actions.isEmpty())
        }
    }

    @Test fun earlyWakeIsConsumedOnceAndCannotProveSuccess() = runTest {
        val seq = kotlinx.coroutines.flow.MutableStateFlow(1L)
        val wake = CliFrameWake(7)
        val origin = LiveScreenObservation(1L, 1, 11L)
        wake.arm(7, seq, origin, 16L) { origin.changed(true, 2, 12) }
        var cancelled = false
        wake.await { try { delay(175) } finally { cancelled = true } }
        assertTrue(cancelled)
        var ordinary = false
        wake.await { ordinary = true }
        assertTrue(ordinary)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun textWaitSeesOpaqueWebBodyImmediatelyWithoutReplayingClick() = runTest {
        val bar = (1..4).map { search.copy(id = it, label = "工具$it") }
        val web = search.copy(id = 10, label = "WebView", className = "android.webkit.WebView")
        for (withClick in listOf(false, true)) {
            val io = Driver(page(*(bar + web).toTypedArray()))
            io.inlineVisual = true
            io.visual = page(search.copy(id = 18, fromOcr = true, label = "已到达"))
            val cli = io.target()
            cli.step("observe")
            val condition = ScreenCondition(text = "已到达")
            val result = if (withClick) cli.run("click", 1, "", "", condition) else cli.await(condition)
            assertTrue(result, "condition=matched" in result && "#18 " in result)
            assertEquals(0, io.wakes)
            assertEquals(1, io.visualReads)
            assertEquals(if (withClick) listOf("click #1") else emptyList<String>(), io.actions)
            assertEquals(if (withClick) 2 else 1, cli.timing.reads)
        }
    }

    @Test fun visibleNativeWaitNeverStartsOcrAndDoesNotReusePreviousProtectedData() = runTest {
        val bar = (1..4).map { search.copy(id = it, label = "工具$it") }
        val web = search.copy(id = 10, label = "WebView", className = "android.webkit.WebView")
        val io = Driver(page(*(bar + web).toTypedArray()))
        io.inlineVisual = true
        io.visual = page(search.copy(id = 18, fromOcr = true, label = "不应出现"))
        val cli = io.target()
        cli.step("observe")
        assertTrue("condition=matched" in cli.await(ScreenCondition(text = "工具2")))
        io.frame = io.frame.copy(ocrSummary = "验证码")
        assertTrue("blocked" in cli.await(ScreenCondition(text = "不应出现")))
        assertEquals(0, io.visualReads)
        assertEquals(0, io.wakes)
    }

    @Test fun refusedNativeReadCannotRetryThroughVisualFallback() = runTest {
        val io = Driver(page(search))
        io.visual = page(search.copy(fromOcr = true))
        val blocked = object : OsDriverPort by io {
            override suspend fun captureControlPage(): UiSnapshot? =
                requireNotNull(currentCoroutineContext()[CliDisplayScope]).blockRead()
        }
        val cli = io.target(blocked)
        assertTrue("blocked" in cli.step("observe"))
        assertEquals(0, io.visualReads)
        assertTrue(io.actions.isEmpty())
    }

    @Test fun offsetTitleMustRemainStableWhenReusingAnActionButton() = runTest {
        val title = search.copy(id = 1, label = "第一项", bounds = UiBounds(10, 63, 95, 133))
        val io = Driver(page(title, search))
        val cli = io.target()
        cli.step("observe")
        io.frame = page(title.copy(label = "第二项"), search)
        val response = cli.step("click", 7)
        assertTrue(response, "blocked" in response && "第二项" in response)
        assertTrue(io.actions.isEmpty())
        assertTrue("dispatched" in cli.step("click", 7))
        assertEquals(listOf("click #7"), io.actions)
    }

    @Test fun uncertainDispatchNeedsFreshConsentEvenAcrossObserveAndRenumbering() = runTest {
        for (mode in listOf("reply", "exception", "lost", "timeout")) {
            val io = Driver(page(search))
            val port = object : OsDriverPort by io {
                override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?,
                    longPress: Boolean, longPressDurationMs: Long): GroundedActionResult {
                    val result = io.groundedClick(id, text, xNorm, yNorm, longPress, longPressDurationMs)
                    if (io.actions.size > 1) return result
                    when (mode) {
                        "exception" -> error("lost after injection")
                        "lost" -> io.owns = false
                        "reply" -> return GroundedActionResult(false, "", method = "cli_click_uncertain")
                    }
                    return result
                }
            }
            val cli = io.target(port)
            cli.step("observe")
            val result = if (mode == "timeout") cli.run("click", 7, "", "", ScreenCondition(text = "等待结果"))
                else cli.step("click", 7)
            assertTrue(result, "uncertain" in result || "timeout" in result)
            io.owns = true
            io.frame = page(search.copy(id = 19))
            cli.step("observe")
            cli.step("find", text = "搜索")
            assertTrue("blocked" in cli.step("click", 19))
            assertEquals(mode, 1, io.confirms)
            assertEquals(listOf("click #7"), io.actions)
            io.consent = { true }
            cli.step("observe")
            assertTrue("dispatched" in cli.step("click", 19))
            assertEquals(mode, 2, io.confirms)
            assertEquals(listOf("click #7", "click #19"), io.actions)
        }
    }

    @Test fun reusedLabelsNeverHideFieldChangesOrExposeAnEditorValue() = runTest {
        val io = Driver(page(search))
        val cli = io.target()
        assertTrue("搜索" in cli.step("observe"))
        io.frame = page(search.copy(label = "开始"))
        assertTrue("开始" in cli.step("find", text = "开始"))
        io.frame = page(search.copy(label = "编辑隐私", editable = true))
        val input = cli.step("observe")
        assertTrue(input, "开始" !in input && "编辑隐私" !in input && "#7 input" in input)
        io.frame = page(search.copy(value = "验证码"))
        assertTrue("blocked" in cli.step("observe"))
    }

    @Test fun finishRequiresStableResultContentRelevantToTheQuestion() = runBlocking {
        for ((goal, answer) in listOf(
            "查看北京天气" to "北京 晴 24℃",
            "打开时钟，查看当前时间" to "09:32",
            "检查版本号" to "版本号 3.2.1",
            "查询咖啡价格" to "咖啡 ￥18.90",
            "查看物流" to "已签收",
            "查询积分" to "积分 83",
        )) {
            val io = Driver(page(search.copy(label = answer, clickable = false)))
            val cli = io.target()
            cli.step("observe")
            val receipt = cli.finish(goal, answer)
            assertTrue("$goal $receipt", receipt.verified && answer in receipt.summary)
            assertTrue(io.actions.isEmpty())
            assertEquals(2L, io.seq)
            assertFalse(cli.finish(goal, answer).verified)
        }
    }

    @Test fun finishRejectsControlsUnrelatedResultsAndPartialCoverage() = runBlocking {
        for ((goal, answer) in listOf(
            "提交订单" to "提交",
            "发送消息" to "发送",
            "给小明转账" to "支付成功",
            "领取奖励" to "领取成功",
            "查看北京天气" to "上海 晴 24℃",
            "查看天气" to "天气",
            "查看时间" to "09:32",
            "查看价格" to "立即支付 ￥18",
            "查询咖啡价格" to "咖啡",
            "查询咖啡价格" to "茶 ￥18.90",
            "查看时间" to "天气 22℃",
            "查看积分" to "积分加载中 80",
            "查看积分并领取奖励" to "积分 80",
            "查看时间，然后设置闹钟" to "09:32",
            "1. 查看时间\n2. 查看天气" to "09:32",
            "查看天气和时间" to "晴 24℃",
        )) {
            val clickable = answer in setOf("提交", "发送", "天气", "09:32", "立即支付 ￥18")
            val cli = Driver(page(search.copy(label = answer, clickable = clickable))).target()
            cli.step("observe")
            assertFalse(goal, cli.finish(goal, answer).verified)
        }
        val cli = Driver(page(search.copy(label = "积分 80", clickable = false))).target()
        cli.step("observe")
        val partial = cli.finish("查看积分并领取奖励", "积分 80")
        assertFalse(partial.verified)
        assertTrue("积分 80" in partial.summary)
    }

    @Test fun finishRejectsChangedRowsUnobservedTextHintsAndLostOwnership() = runBlocking {
        val item = search.copy(id = 1, label = "咖啡", clickable = false)
        val cost = search.copy(label = "￥18.90", clickable = false)
        val io = Driver(page(item, cost))
        val cli = io.target()
        suspend fun verify() = cli.finish("查询咖啡价格", cost.label)
        cli.step("observe")
        assertTrue(verify().verified)
        cli.step("observe")
        io.frame = page(item.copy(label = "茶"), cost)
        assertFalse(verify().verified)
        io.frame = page(item, cost.copy(label = "", hint = cost.label))
        cli.step("observe")
        assertFalse(verify().verified)
        io.frame = page(item, cost)
        cli.step("observe")
        io.frame = io.frame.copy(activity = "Other")
        assertFalse(verify().verified)
        cli.step("observe")
        io.owns = false
        assertFalse(verify().verified)
    }

    @Test fun finishRequiresAMatchingAcknowledgedWriteAndANewReceipt() = runBlocking {
        val signIn = search.copy(label = "立即签到")
        val signed = search.copy(id = 8, label = "签到成功", clickable = false)
        suspend fun attempt(goal: String, initial: UiSnapshot, reset: Boolean = false): CliFrameEvidence.Verdict {
            val io = Driver(initial)
            io.consent = { true }
            io.afterClick = { io.frame = page(signed) }
            val cli = io.target()
            cli.step("observe")
            assertTrue("dispatched" in cli.step("click", 7))
            if (reset) cli.resetEvidence()
            cli.step("observe")
            val result = cli.finish(goal, signed.label)
            assertEquals(listOf("click #7"), io.actions)
            return result
        }
        assertTrue(attempt("完成今日签到", page(signIn)).verified)
        assertFalse(attempt("签到", page(signIn, signed)).verified)
        assertFalse(attempt("签到", page(search)).verified)
        assertFalse(attempt("领取奖励", page(signIn)).verified)
        assertFalse(attempt("签到并领取奖励", page(signIn)).verified)
        assertFalse(attempt("签到", page(signIn), reset = true).verified)
    }

    @Test fun qqUsesFreshRowsToPerformThenClaimWithoutClickingALookalike() = runTest {
        fun snapshot(n: Int, action: String): UiSnapshot {
            val labels = listOf("QQ等级", "今日任务$n/2", "每日签到", action, "邀请好友", "去完成", "消息内容不会透出")
            return page(*labels.mapIndexed { i, s ->
                val row = if (i < 2) i else i / 2 + 1
                val x = if (i >= 2 && i % 2 == 1) 450 else 40
                search.copy(id=i+1,label=s,bounds=UiBounds(x,120*row+20,x+260,120*row+86))
            }.toTypedArray()).copy(pkg=VirtualQqEvidence.PKG)
        }
        val goal = "帮我完成今天 QQ 全套等级任务，能领的也领了"
        val scope = requireNotNull(MobileQqLevel.intent(goal))
        assertTrue(scope.perform && scope.claim)
        val io = Driver(snapshot(0,"去完成"))
        val evidence = VirtualQqEvidence(7, scope, goal)
        val qq = VirtualQqDriver(io, evidence) { io.owns }
        val cli = io.target(qq)
        val first = cli.step("observe")
        assertTrue(first, "可做#4" in first && "消息内容" !in first && "可做#6" !in first)
        assertTrue("blocked" in cli.step("click",6))
        assertTrue(io.actions.isEmpty())
        io.afterClick = { io.frame = snapshot(1,if (io.actions.size == 1) "立即领取" else "已领取") }
        val ready = cli.run("click", 4, "", "", ScreenCondition(anyText = listOf("立即领取","已完成")))
        assertTrue(ready, "matched" in ready && "可领#4" in ready)
        val claimed = cli.step("click",4)
        assertTrue(claimed,"已领取" in claimed && "可领#4" !in claimed)
        assertTrue("blocked" in cli.step("click", 4))
        assertEquals(listOf("click #4","click #4"), io.actions)
        assertEquals(0,io.confirms)
        assertFalse(evidence.verdict(io.frame.copy(snapshotId = ++io.seq), true).verified)
    }

    private fun taskList(vararg rows: Int, total: Int = 5): UiSnapshot {
        val tasks = listOf("每日签到", "阅读任务", "在线任务", "浏览任务", "听歌任务", "观看任务", "访问任务")
        val nodes = mutableListOf<UiElement>()
        fun cell(label: String, y: Int, x: Int = 20) {
            nodes += search.copy(id = nodes.size + 1, label = label, bounds = UiBounds(x, y, x + 280, y + 50))
        }
        cell("QQ等级", 20)
        cell("今日任务2/$total", 105)
        rows.forEachIndexed { index, i ->
            cell(tasks[i], 190 + index * 85)
            cell(if (i < 2) "已完成" else "去完成", 190 + index * 85, 370)
        }
        return page(*nodes.toTypedArray()).copy(pkg = VirtualQqEvidence.PKG, activity = "Level")
    }

    private fun Driver.inspection(goal: String = "在虚拟屏打开 QQ，查看我今天的等级任务还差什么，只查看，不做任务，不领奖"):
        Pair<CliScreenActions, VirtualQqEvidence> {
        val policy = VirtualQqEvidence(7, requireNotNull(MobileQqLevel.intent(goal)), goal)
        return target(VirtualQqDriver(this, policy) { owns }) to policy
    }

    private suspend fun CliScreenActions.scan(lease: () -> Boolean = { true }) =
        run("scan_qq_tasks", null, "", "", scanCurrent = lease)

    @Test fun oneQqListCommandInspectsEachNewPageExactlyOnceAndDoesNotClaimCompletion() = runTest {
        val io = Driver(taskList(0, 1))
        val (cli, policy) = io.inspection()
        assertTrue("scan_available=true" in cli.step("observe"))
        io.afterScroll = {
            val n = io.actions.size
            io.frame = taskList(n, n + 1)
            GroundedActionResult(true, "private", scrollState = "MOVED")
        }
        val result = cli.scan()
        assertTrue(result, "status=observed" in result && "scrolls=3" in result && "听歌" in result)
        assertFalse("scan_available" in result || "verified=true" in result || "private" in result)
        assertEquals(listOf("down", "down", "down"), io.actions)
        assertEquals(3, io.attempts)
        assertEquals(4, cli.timing.reads)
        assertTrue(policy.verdict(io.frame.copy(snapshotId = ++io.seq), true).verified)
        assertTrue("blocked" in cli.scan())
        assertEquals(3, io.attempts)
    }

    @Test fun qqListScanCapsTurnsAndStopsOnNoProgressEdgeChangedWindowOrInterruption() = runTest {
        for (mode in listOf("limit", "repeat", "edge", "window", "owner", "helper", "failed", "timeout", "conflict")) {
            val io = Driver(taskList(0, 1, total = 7))
            val (cli, _) = io.inspection()
            var valid = true
            assertTrue("scan_available=true" in cli.step("observe"))
            io.afterScroll = {
                val n = io.actions.size
                if (mode != "repeat") io.frame = taskList(n, n + 1, total = if (mode == "conflict") 8 else 7)
                when (mode) {
                    "window" -> io.frame = io.frame.copy(activity = "Other")
                    "owner" -> io.owns = false
                    "helper" -> valid = false
                    "timeout" -> delay(5_000)
                }
                GroundedActionResult(mode != "failed", "private", scrollState = if (mode == "edge") "AT_EDGE" else "MOVED")
            }
            val result = cli.scan { valid }
            assertEquals(mode, List(if (mode == "limit") 3 else 1) { "down" }, io.actions)
            assertEquals(mode, mode == "limit", "scan_available=true" in result)
            if (mode in listOf("window", "owner", "helper", "failed", "timeout"))
                assertTrue(result, "uncertain" in result)
            assertFalse("private" in result || "verified=true" in result)
        }
    }

    @Test fun qqListScanRejectsNoLeaseWrongScopeOrUnseenListAndFencesUnknownScroll() = runTest {
        for (goal in listOf("查看QQ当前可见的等级任务", "帮我完成今天 QQ 全套等级任务，能领的也领了")) {
            val io = Driver(taskList(0, 1))
            val (cli, _) = io.inspection(goal)
            assertFalse("scan_available=true" in cli.step("observe"))
            assertTrue("blocked" in cli.scan())
            assertTrue(io.actions.isEmpty())
        }
        val io = Driver(taskList(0, 1))
        val (cli, _) = io.inspection()
        assertTrue("blocked" in cli.scan())
        cli.step("observe")
        assertTrue("blocked" in cli.scan { false })
        cli.step("observe")
        io.frame = taskList(1, 2)
        assertTrue("blocked" in cli.scan())
        assertTrue(io.actions.isEmpty())
        cli.step("observe")
        io.afterScroll = { GroundedActionResult(false, "private") }
        assertTrue("uncertain" in cli.scan())
        cli.step("observe")
        assertTrue("blocked" in cli.step("scroll", dir = "down"))
        assertEquals(1, io.confirms)
        assertEquals(listOf("down"), io.actions)
    }

    @Test fun compactReplyOnlyAuthorizesTheDisplayedCardAndObserveRestoresAllHandles() = runTest {
        fun cards(title: String): UiSnapshot {
            val elements = listOf(
                search.copy(id = 1, clickable = false, label = title),
                search.copy(id = 2, label = "查看", bounds = UiBounds(260, 50, 360, 120)),
                search.copy(id = 3, clickable = false, label = "商品乙", bounds = UiBounds(490, 50, 640, 120)),
                search.copy(id = 4, label = "查看", bounds = UiBounds(650, 50, 750, 120)))
            return page().copy(elements = CliTreeElements.attach(elements, listOf(1, 1, 2, 2)))
        }
        val io = Driver(cards("商品甲"))
        val cli = io.target()
        assertTrue("#4" in cli.step("observe"))
        io.frame = cards("商品甲已更新")
        val response = cli.run("observe", null, "", "", diff = true)
        assertTrue(response, "card_only=true" in response && "#1" in response && "#2" in response)
        assertFalse("#4" in response || "商品乙" in response)
        assertTrue("blocked" in cli.step("click", 4))
        assertTrue(io.actions.isEmpty())
        assertTrue("#4" in cli.step("observe"))
        assertTrue("dispatched" in cli.step("click", 4))
        assertEquals(listOf("click #4"), io.actions)
    }

    private fun pairOfCards(
        left: String = "未完成", right: String = "已完成", title: String = "任务甲",
        grouped: Boolean = true, other: String = "任务乙",
    ): UiSnapshot {
        fun node(i: Int, x: Int, text: String, click: Boolean = false) =
            search.copy(id = i, bounds = UiBounds(x, 120, x+110, 165), label = text, clickable = click)
        val items = listOf(node(1,25,title),node(2,158,left),node(3,300,"查看",true),
            node(4,510,other),node(5,650,right),node(6,800,"查看",true))
        return page().copy(elements = if (grouped) CliTreeElements.attach(items, listOf(1,1,1,2,2,2)) else items)
    }

    @Test fun cardWaitIgnoresReadyNeighbourAndCapturesNewLocalStateInOneClick() = runTest {
        for (scope in listOf(1, null)) {
            val io = Driver(pairOfCards())
            val cli = io.target()
            val start = cli.step("observe")
            assertTrue(start, "card=[1,2,3]" in start)
            io.onWait = {
                delay(20)
                io.frame = pairOfCards(left="已完成")
            }
            val response = cli.run("click",3,"","", ScreenCondition("已完成", cardId = scope), diff = true)
            assertTrue(response, "condition=matched matches=1" in response)
            assertEquals(listOf("click #3"),io.actions)
            assertEquals(1,io.wakes)
            assertEquals(3,cli.timing.reads)
            if (scope != null) {
                assertTrue(response, "card_only=true" in response && "#2 " in response && "#5 " !in response)
                assertTrue(io.readModes.none { it })
            }
        }
    }

    @Test fun cardWaitNeedsExactTextFreshTitleAndCompleteUniqueGroup() = runTest {
        for (frame in listOf(pairOfCards(grouped=false), pairOfCards(title="任务乙"))) {
            val io = Driver(frame)
            val cli = io.target()
            cli.step("observe")
            assertTrue("blocked" in cli.run("click",3,"","",ScreenCondition("已完成",cardId=1)))
            assertEquals(0,io.attempts)
        }
        val io = Driver(pairOfCards())
        val cli = io.target()
        for (id in listOf(4, 3, 199)) {
            cli.step("observe")
            assertTrue("blocked" in cli.run("click",3,"","", ScreenCondition("已完成",cardId=id)))
        }
        cli.step("observe")
        val result = cli.await(ScreenCondition("完成",cardId=1,timeoutMs=180))
        assertTrue(result, "condition=timeout" in result)
        assertEquals(0,io.attempts)
        io.frame = pairOfCards(left="已完成")
        cli.step("observe")
        val blocked = cli.run("click",3,"","",ScreenCondition("已完成",cardId=1))
        assertTrue(blocked, "blocked" in blocked && "未重复点击" in blocked)
        assertEquals(0,io.attempts)
    }

    @Test fun passiveResultStillMatchesTheOriginalTitleWithoutGrantingAnotherAction() = runTest {
        val io = Driver(pairOfCards())
        val cli = io.target()
        cli.step("observe")
        io.afterClick = {
            val labels = io.frame.elements.map { if (it.id == 3) it.copy(label="已完成",clickable=false) else it }
            io.frame = io.frame.copy(elements=CliTreeElements.attach(labels,listOf(1,1,1,2,2,2)))
        }
        val reply = cli.run("click",3,"","",ScreenCondition("已完成",cardId=1))
        assertTrue(reply,"condition=matched matches=1" in reply)
        assertTrue("blocked" in cli.step("click",3))
        assertEquals(listOf("click #3"),io.actions)
    }

    @Test fun lostCardAndMovedTitleStopTheWaitWithoutClickingTwice() = runTest {
        for (after in listOf(pairOfCards(left="已完成",title="另一项"), pairOfCards(grouped=false),
                pairOfCards(left="已完成").copy(activity = "Other"), pairOfCards(left="已完成").copy(imeVisible=true))) {
            val io = Driver(pairOfCards())
            val cli = io.target()
            cli.step("observe")
            io.afterClick = { io.frame = after }
            val result = cli.run("click",3,"","",ScreenCondition(anyText=listOf("已完成","已领取"),cardId=1))
            assertTrue(result, "condition=target_changed" in result && "condition=matched" !in result)
            assertEquals(0,io.wakes)
            assertEquals(listOf("click #3"), io.actions)
        }
    }

    @Test fun consecutiveDeltasRemainCompactButNeverRetainHiddenHandles() = runTest {
        val io = Driver(pairOfCards())
        val cli = io.target()
        cli.step("observe")
        var left = "未完成"
        var right = "已完成"
        repeat(12) { index ->
            if (index % 2 == 0) left = "进度$index" else right = "进度$index"
            io.frame = pairOfCards(left,right)
            val reply = cli.run("observe",null,"","",diff=true)
            assertTrue(reply,"card_only=true" in reply)
            assertEquals(index % 2 == 0, "#3 " in reply)
            assertEquals(index % 2 == 1, "#6 " in reply)
        }
        assertTrue("blocked" in cli.step("click",3))
        assertTrue(io.actions.isEmpty())
        io.frame = pairOfCards("开始","继续")
        assertFalse("card_only=true" in cli.run("observe",null,"","",diff=true))
        assertTrue("#3 " in cli.step("observe"))
    }

    private suspend fun favoriteReceipt(resultTitle: String, delayed: Boolean): CliFrameEvidence.Verdict {
        fun card(title: String, state: String): UiSnapshot {
            val base = pairOfCards(left = state, title = title)
            val items = base.elements.map { if (it.id == 3) it.copy(label = "收藏") else it }
            return base.copy(elements = CliTreeElements.attach(items, listOf(1, 1, 1, 2, 2, 2)))
        }
        val io = Driver(card("商品甲", "可操作"))
        io.consent = { true }
        val result = card(resultTitle, "已收藏")
        io.afterClick = { io.frame = if (delayed) card("商品甲", "处理中") else result }
        val cli = io.target()
        val start = cli.step("observe")
        assertTrue(start, "card=[1,2,3]" in start)
        val reply = cli.run("click", 3, "", "", diff = true)
        assertTrue(reply, "status=dispatched" in reply)
        if (delayed) {
            assertTrue(reply, "处理中" in reply)
            io.frame = result
            val refresh = cli.run("observe", null, "", "", diff = true)
            assertTrue(refresh, "已收藏" in refresh && resultTitle in refresh)
        }
        val verdict = cli.finish("收藏", "已收藏")
        assertEquals(listOf("click #3"), io.actions)
        return verdict
    }

    @Test fun sameCardCanAcknowledgeAFavoriteImmediatelyOrAfterRefresh() = runTest {
        for (delayed in listOf(false, true)) {
            val verdict = favoriteReceipt("商品甲", delayed)
            assertTrue("delayed=$delayed $verdict", verdict.verified)
        }
    }

    @Test fun recycledCardCannotSupplyAFavoriteReceiptOnTheClickFrame() = runTest {
        val verdict = favoriteReceipt("商品乙", delayed = false)
        assertFalse(verdict.summary, verdict.verified)
    }

    @Test fun recycledCardCannotSupplyAFavoriteReceiptOnALaterObservation() = runTest {
        val verdict = favoriteReceipt("商品乙", delayed = true)
        assertFalse(verdict.summary, verdict.verified)
    }

    @Test fun fixedBadgeCannotHideARecycledOrTemporarilyAmbiguousTitleDuringWait() = runTest {
        fun cards(state: String, title: String = "商品甲", neighbour: String = "商品丙"): UiSnapshot {
            val labels = listOf("精选", title, state, "收藏", neighbour, "查看")
            val items = labels.mapIndexed { i, name ->
                val x = 10 + i * 150
                search.copy(id = i + 1, label = name, clickable = i == 3 || i == 5,
                    bounds = UiBounds(x, 120, x + 120, 160))
            }
            return page().copy(elements = CliTreeElements.attach(items, listOf(1, 1, 1, 1, 2, 2)))
        }
        suspend fun attempt(intermediate: UiSnapshot): Boolean {
            val io = Driver(cards("可操作"))
            io.consent = { true }
            io.afterClick = { io.frame = intermediate }
            io.onWait = { delay(20); io.frame = cards("已收藏") }
            val cli = io.target()
            val start = cli.step("observe")
            assertTrue(start, "card=[1,2,3,4]" in start)
            val reply = cli.run("click", 4, "", "", ScreenCondition("已收藏"), diff = true)
            assertTrue(reply, "status=dispatched" in reply)
            val verified = cli.finish("收藏", "已收藏").verified
            assertEquals(listOf("click #4"), io.actions)
            return verified
        }
        assertTrue(attempt(cards("处理中")))
        assertFalse(attempt(cards("处理中", title = "商品乙")))
        assertFalse(attempt(cards("处理中", neighbour = "商品甲")))
    }

    @Test fun onlyAnUnrelatedRefreshDoesNotClearTheUncertainClickFence() = runTest {
        val io = Driver(pairOfCards())
        val cli = io.target()
        cli.step("observe")
        io.afterClick = { io.frame = pairOfCards(right="其他") }
        cli.step("click",3)
        val second = cli.step("click",3)
        assertTrue(second, "blocked" in second)
        assertEquals(1,io.confirms)
        assertEquals(listOf("click #3"),io.actions)
    }

    @Test fun qqLevelCannotUseGenericFinishEvenForVisibleMetrics() = runBlocking {
        val header = search.copy(label = "QQ等级 36", clickable = false)
        val io = Driver(page(header).copy(pkg = VirtualQqEvidence.PKG))
        val policy = VirtualQqEvidence(7, MobileQqLevel.Intent(false, false), "查看QQ等级")
        val cli = io.target(VirtualQqDriver(io, policy) { io.owns })
        cli.step("observe")
        assertFalse(cli.finish("查看QQ等级", header.label).verified)
    }
}
