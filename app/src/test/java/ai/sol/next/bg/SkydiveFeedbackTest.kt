// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveFeedback.Update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class SkydiveFeedbackTest {
    @Test fun cornerDigitsAreReadableButCannotBecomeButtonsOrCheckboxes() {
        for (text in listOf("8-", "2", "8", "12+", "３")) {
            assertTrue(SkydiveFeedback.cornerFragment(text, 22, 956, 66, 984))
            assertTrue(SkydiveFeedback.cornerFragment(text, 926, 7, 943, 28))
            assertFalse(SkydiveFeedback.cornerFragment(text, 471, 570, 521, 602))
            assertFalse(SkydiveFeedback.cornerFragment(text, 0, 902, 185, 999))
            val caption = node(text).copy(role = "ocr", nl = 22, nt = 956, nr = 66, nb = 984)
            assertEquals(listOf(caption), SkydiveCanvasTargets.attach(
                listOf(caption), "s1", 720, 1600, 720, 1600) { _, _ -> error("no inferred checkbox") })
            val line = SkydiveVirtualCore.formatItemLineStatic(caption)
            assertTrue(text in line && "[1]" !in line)
        }
        for (text in listOf("2倍", "A8", "取消", "下一步", "+")) {
            assertFalse(SkydiveFeedback.cornerFragment(text, 22, 956, 66, 984))
        }
    }

    @Test fun isolatedCornerGlyphsStayReadableWithoutTapOrCheckboxTargets() {
        for (label in listOf("S", "８", " |Ｂ-", "角", "e\u0301", "𝑌")) {
            for (x in listOf(31, 968)) for (y in listOf(29, 970)) {
                val fragment = SkydiveFeedback.cornerFragment(label, x - 18, y - 12, x + 18, y + 12)
                assertTrue(label, fragment)
                val caption = node(label).copy(role = "ocr", nx = x, ny = y,
                    nl = x - 18, nt = y - 12, nr = x + 18, nb = y + 12,
                    clickable = SkydiveFeedback.ocrTapCandidate(label) && !fragment)
                assertEquals(listOf(caption), SkydiveCanvasTargets.attach(
                    listOf(caption), "s1", 720, 1600, 720, 1600) { _, _ -> error("no inferred checkbox") })
                val line = SkydiveVirtualCore.formatItemLineStatic(caption)
                assertTrue(label in line && "[1]" !in line && "@(" !in line)
            }
        }
    }

    @Test fun singleGlyphControlsSurviveOutsideTinyOcrCornersAndOnNativeButtons() {
        for (label in listOf("S", "角", "𝑌")) {
            assertTrue(SkydiveFeedback.ocrTapCandidate(label))
            assertFalse(SkydiveFeedback.cornerFragment(label, 0, 948, 98, 992))
            assertFalse(SkydiveFeedback.cornerFragment(label, 10, 940, 52, 999))
            assertFalse(SkydiveFeedback.cornerFragment(label, 10, 470, 52, 495))
            assertFalse(SkydiveFeedback.cornerFragment(label, 460, 958, 502, 982))
            val native = node(label).copy(clickable = true, nx = 31, ny = 970,
                nl = 13, nt = 958, nr = 49, nb = 982)
            val line = SkydiveVirtualCore.formatItemLineStatic(native)
            assertTrue("[1]" in line && "(C)" in line)
        }
    }

    @Test fun tinyClippedBadgesRemainPassiveEvenIfOcrReadsLetters() {
        for (s in listOf("活的理理", "version", "副本")) {
            assertTrue(SkydiveFeedback.cornerFragment(s, 2, 979, 80, 999))
            assertTrue(SkydiveFeedback.cornerFragment(s, 934, 0, 998, 20))
            assertFalse(SkydiveFeedback.cornerFragment(s, 200, 979, 260, 999))
            assertFalse(SkydiveFeedback.cornerFragment(s, 2, 882, 80, 904))
            assertFalse(SkydiveFeedback.cornerFragment(s, 2, 960, 80, 999))
            assertTrue(SkydiveFeedback.ocrTapCandidate(s))
        }
    }

    @Test fun signInTargetsDistinguishOptOutAndPartiallyReadProviderButtons() {
        for (label in listOf("微信登录", "免微信录", "8Qa登录", "Sign in with Example", "登录 ›"))
            assertTrue(label, SkydiveFeedback.signInControl(label))
        for (label in listOf("离线模式", "暂不登录", "跳过登录", "退出登录", "无需登录", "已阅读并同意"))
            assertFalse(label, SkydiveFeedback.signInControl(label))
        assertFalse(SkydiveFeedback.ocrTapCandidate("|我已阅读并同意《使用条款》"))
    }

    @Test fun feedbackCoalescesBurstsAndCanBeCancelledWithoutAnotherFrame() = runBlocking {
        val frames = MutableStateFlow(18L)
        SkydiveFeedback.awaitNextFrame(frames, 0L)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            SkydiveFeedback.awaitNextFrame(frames, 700L)
        }
        assertTrue(waiting.isActive)
        frames.value = 19L
        frames.value = 20L
        waiting.join()
        assertFalse(waiting.isCancelled)
        val stopped = launch(start = CoroutineStart.UNDISPATCHED) {
            SkydiveFeedback.awaitNextFrame(frames, 700L)
        }
        stopped.cancelAndJoin()
        assertTrue(stopped.isCancelled)
        SkydiveFeedback.awaitNextFrame(frames, 1L)
        assertEquals(20L, frames.value)
    }

    private fun node(text: String) = SkydiveVirtualCore.UiItem(
        1, "txt", text, "", "", "TextView", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = false, editable = false, checkable = false, checked = false,
        scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val editor = node("稍后再聊").copy(editable = true, focused = true)
    private val send = node("发送").copy(clickable = true)
    private val before = listOf(editor, send, node("已送达"), node("稍后再聊"))
    private val cleared = before.map { if (it.editable) it.copy(label = "") else it }
    private val message = SkydiveFeedback.Message(before)

    private val choice = node("继续").copy(id = 4, role = "ocr", clickable = true)
    private val passive = node("8").copy(id = 10, role = "ocr")
    private val canvas = SkydiveVirtualCore.ScreenRead(7, "demo", 720, 1600, listOf(choice, passive),
        hasWebView = false, sparse = true, formattedTree = "[4] 继续", stateId = "s29")

    @Test fun sparseLoadingCanvasRequiresAnExplicitCenteredStatus() {
        val mark = choice.copy(id = 1001, label = "将", nx = 493, ny = 170)
        val status = choice.copy(id = 1002, label = "正在加载中(00%)..", nx = 498, ny = 721)
        assertTrue(SkydiveFeedback.loadingCanvas(listOf(mark, status)))
        val badge = choice.copy(label = "8-", clickable = false, nx = 39, ny = 981,
            nl = 10, nr = 68, nt = 969, nb = 993)
        val almost = status.copy(label = "正在加载中(99%)..", clickable = false)
        assertTrue(SkydiveFeedback.loadingCanvas(listOf(mark, almost, badge, badge.copy(label = "3"))))
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(mark, almost, badge.copy(clickable = true))))
        assertFalse(SkydiveFeedback.ocrTapCandidate(almost.label))
        assertTrue(SkydiveFeedback.ocrTapCandidate("点击重新加载"))
        assertTrue(SkydiveFeedback.loadingCanvas(listOf(status, mark.copy(label = "图"))))
        for (s in listOf("加载中…", " 正在加载（８０％） ", "正在載入中", "Loading...", "loading 100%")) {
            assertTrue(s, SkydiveFeedback.loadingCanvas(listOf(status.copy(label = s, clickable = false))))
        }
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(mark)))
        assertFalse(SkydiveFeedback.loadingCanvas(emptyList()))
    }

    @Test fun loadingMentionsControlsAndOverlaysCannotHideAnActionableScreen() {
        val status = choice.copy(label = "正在加载中(00%)..", nx = 498, ny = 721)
        for (s in listOf("加载", "Loading", "点击加载更多", "我刚才一直在加载中", "广告正在加载中",
            "加载中断，请重试", "正在加载中(101%)", "Loading failed", "继续", "重试")) {
            assertFalse(s, SkydiveFeedback.loadingCanvas(listOf(status.copy(label = s))))
        }
        for (other in listOf("广告", "跳过", "关闭", "X", "继续", "取消", "确认", "登录", "下一步")) {
            assertFalse(other, SkydiveFeedback.loadingCanvas(listOf(status, choice.copy(label = other, nx = 493, ny = 170))))
        }
        for (bad in listOf(status.copy(nx = 115), status.copy(ny = 125), status.copy(role = "txt"),
            status.copy(checkable = true), status.copy(editable = true), status.copy(isWebView = true))) {
            assertFalse(SkydiveFeedback.loadingCanvas(listOf(bad)))
        }
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(status, editor)))
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(status, choice, passive)))
    }

    @Test fun repeatingAnInvalidElementPausesEvenWhenPassiveOcrAndStateIdsChange() {
        val guard = SkydiveInvalidElementGuard()
        val feed = VirtualScreenFeed()
        val first = requireNotNull(guard.rejected(feed, 1L, canvas, "win", 10))
        assertTrue(first.startsWith("SCREEN_UNVERIFIED:") && "element=10" in first && "[4]" in first)
        assertFalse("[10]" in first)
        repeat(4) { i ->
            val page = canvas.copy(stateId = "s${30 + i}", items = listOf(passive.copy(label = "v$i"), choice))
            val next = requireNotNull(guard.rejected(feed, 1L, page, "win", 10))
            assertTrue(next.startsWith("ELEMENT_RETRY_PAUSED:") && "已暂停" in next && "未执行" in next)
            assertFalse("[4]" in next)
        }
    }

    @Test fun retryHistoryIsIsolatedByDisplayOwnerWindowAndGeometry() {
        val guard = SkydiveInvalidElementGuard()
        val feed = VirtualScreenFeed()
        fun first(page: SkydiveVirtualCore.ScreenRead = canvas, window: String = "win",
                  ticket: Long = 1L, source: VirtualScreenFeed = feed) =
            requireNotNull(guard.rejected(source, ticket, page, window, 10)).startsWith("SCREEN_UNVERIFIED:")
        assertTrue(first())
        assertTrue(first(source = VirtualScreenFeed()))
        assertFalse(first())
        assertTrue(first(ticket = 2L))
        assertTrue(first())
        assertTrue(first(window = "popup"))
        assertTrue(first())
        for (page in listOf(canvas.copy(pkg = "another"), canvas.copy(displayId = 8),
            canvas.copy(width = 800), canvas.copy(height = 1440))) {
            assertTrue(first(page))
            assertTrue(first())
        }
        guard.clear(feed)
        assertTrue(first())
    }

    @Test fun changedTargetsAndDifferentRequestsReleaseThePreviousPause() {
        val guard = SkydiveInvalidElementGuard()
        val feed = VirtualScreenFeed()
        fun first(page: SkydiveVirtualCore.ScreenRead = canvas, id: Int = 10) =
            requireNotNull(guard.rejected(feed, 1L, page, "win", id)).startsWith("SCREEN_UNVERIFIED:")
        assertTrue(first())
        assertFalse(first())
        assertTrue(first(id = 11))
        assertTrue(first())
        for (item in listOf(choice.copy(id = 5), choice.copy(label = "提交"),
            choice.copy(enabled = false), choice.copy(nl = 22))) {
            assertTrue(first(canvas.copy(items = listOf(item))))
            assertTrue(first())
        }
        assertNull(guard.rejected(feed, 1L, canvas, "win", choice.id))
        assertTrue(first())
        val recovered = canvas.copy(items = listOf(choice, passive.copy(clickable = true)))
        assertNull(guard.rejected(feed, 1L, recovered, "win", 10))
        assertTrue(first())
    }

    @Test fun missingIdOnEmptyCanvasPausesButOtherRefusalsKeepStandardRecovery() {
        val guard = SkydiveInvalidElementGuard()
        val feed = VirtualScreenFeed()
        val empty = canvas.copy(items = emptyList(), formattedTree = "")
        assertTrue(requireNotNull(guard.rejected(feed, 1L, empty, "win", 9)).startsWith("SCREEN_UNVERIFIED:"))
        assertTrue(requireNotNull(guard.rejected(feed, 1L, empty, "win", 9)).startsWith("ELEMENT_RETRY_PAUSED:"))
        assertNull(guard.rejected(feed, 1L, empty, "win", null))
        assertTrue(requireNotNull(guard.rejected(feed, 1L, empty, "win", 9)).startsWith("SCREEN_UNVERIFIED:"))
        assertNull(guard.rejected(feed, 1L, canvas.copy(items = listOf(editor)), "win", 10))
        assertNull(guard.rejected(feed, 1L, canvas.copy(items = listOf(passive.copy(isPassword = true))), "win", 10))
    }

    @Test fun captionsStayReadableWithoutCreatingClickableMidpoints() {
        for (label in listOf("请勾选同意下方的用户协议和隐私政策,即可进入游戏",
            "我已阅读并同意《服务协议》", "条款》《第三方信息共享清单）",
            "《第一章》、 《第二章》", "Please tick the box before continuing")) {
            val caption = node(label).copy(role = "ocr", clickable = SkydiveFeedback.ocrTapCandidate(label))
            assertFalse(label, caption.clickable)
            val line = SkydiveVirtualCore.formatItemLineStatic(caption)
            assertTrue(label in line)
            assertFalse("[1]" in line || "@(" in line)
            val nativeButton = SkydiveVirtualCore.formatItemLineStatic(node(label).copy(clickable = true))
            assertTrue("[1]" in nativeButton && "(C)" in nativeButton)
        }
        for (label in listOf("离线模式", "全选", "《第一章》", "查看协议", "Check status")) {
            assertTrue(label, SkydiveFeedback.ocrTapCandidate(label))
        }
    }

    @Test fun captionFragmentsCannotTurnIntoTargetsAndSmallChangesInvalidateTheBinding() {
        val caption = node("我已阅读并同意《条款》").copy(role = "ocr", nl = 282, nt = 465, nr = 724, nb = 534)
        val part = caption.copy(id = 2, label = "条款", nl = 540, nr = 671, clickable = true)
        val other = caption.copy(id = 3, label = "继续", nt = 700, nb = 760, clickable = true)
        val luma = { x: Int, y: Int -> if (x in 64..83 && y in 73..92) 80 else 151 }
        val out = SkydiveCanvasTargets.attach(listOf(caption, part, other), "s1", 320, 160, 640, 320, luma)
        assertTrue(caption in out && part !in out && other in out)
        val target = out.single { it.visual != null }
        assertTrue(target.clickable && !target.checkable && !target.checked)
        assertTrue(target.nx in 224..240 && target.ny in 503..530)
        assertTrue("state unknown" in SkydiveVirtualCore.formatItemLineStatic(target))
        val bound = requireNotNull(target.visual)
        assertTrue(bound.current("s1", 320, 160, luma))
        assertFalse(bound.current("s2", 320, 160, luma))
        assertFalse(bound.current("s1", 640, 320, luma))
        assertFalse(bound.current("s1", 320, 160) { x, y ->
            if (x in 71..75 && y in 80..85) 198 else luma(x, y)
        })
        assertTrue(SkydiveCanvasTargets.attach(listOf(caption, node("Native")), "s1",
            320, 160, 320, 160, luma).none { it.visual != null })
        assertTrue(SkydiveCanvasTargets.attach(listOf(caption), "s1",
            320, 160, 320, 160) { _, _ -> 150 }.none { it.visual != null })
    }

    @Test fun ocrHeaderDoesNotHideTheSingleUseProofForOtherCanvasTargets() {
        val guard = SkydiveScreenGuard()
        val items = listOf(node("Header").copy(role = "ocr", clickable = true))
        val pixels = ByteArray(64) { (it * 3).toByte() }
        val observation = NocaObservationLedger.Observation(
            "s27", 15, "app", "win", "", 1L, pixels, 720, 1600, 0L)
        fun issue() = requireNotNull(SkydiveFeedback.canvasCode(guard, 15, "s27", items, 324, 720, true))
        fun admit(code: String, window: String = "win", image: Boolean = true) =
            guard.admit(15, observation, "app", window, 720, 1600, pixels, true, image, code, false)

        val code = issue()
        val tree = SkydiveVirtualCore.formatStructuredTree("app", 720, 1600, items, ocrAdded = 1, stateId = "s27")
        assertTrue("frame_code" in tree && "Header" in tree)
        assertFalse(code in tree)
        assertTrue(admit(code))
        assertFalse(admit(code))
        assertFalse(admit(issue(), image = false))
        val changed = issue()
        assertFalse(admit(changed, window = "dialog"))
        assertFalse(admit(changed))
    }

    @Test fun onlyReadableEmptyOrOcrOnlyFramesGetACode() {
        val guard = SkydiveScreenGuard()
        val ocr = node("Header").copy(role = "ocr", clickable = true)
        fun code(items: List<SkydiveVirtualCore.UiItem>, readable: Boolean = true, width: Int = 324,
                 height: Int = 720, state: String = "s27", display: Int = 15) =
            SkydiveFeedback.canvasCode(guard, display, state, items, width, height, readable)
        assertNotNull(code(emptyList()))
        assertNotNull(code(listOf(ocr, ocr.copy(id = 2))))
        assertNull(code(listOf(ocr, send)))
        assertNull(code(listOf(editor)))
        assertNull(code(listOf(ocr.copy(isPassword = true))))
        assertNull(code(listOf(ocr), readable = false))
        assertNull(code(listOf(ocr), width = 127))
        assertNull(code(listOf(ocr), height = 63))
        assertNull(code(listOf(ocr), state = ""))
        assertNull(code(listOf(ocr), display = 0))
        val native = SkydiveVirtualCore.formatStructuredTree("app", 720, 1600, listOf(ocr, editor), ocrAdded = 1)
        assertFalse("frame_code" in native)
    }

    @Test fun replacedOrObstructedSenderIsNotTheOriginalTarget() {
        assertTrue(SkydiveFeedback.liveSend(listOf(send), send.copy(id = 301)))
        assertTrue(SkydiveFeedback.liveSend(listOf(send), null))
        assertFalse(SkydiveFeedback.liveSend(emptyList(), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(label = "取消")), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(enabled = false)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(resId = "other")), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send), editor))
        assertFalse(SkydiveFeedback.liveSend(listOf(send, send.copy(id = 21)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send, node("取消").copy(clickable = true)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(role = "ocr")), send))
    }

    @Test fun focusNeverSubmitsTheOldDraftOrTypesIntoAnotherField() {
        val field = editor.copy(resId = "draft", focused = false)
        assertTrue(SkydiveFeedback.canFocus(listOf(field), field, 50, 20))
        assertTrue(SkydiveFeedback.canFocus(listOf(field), null, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field, send), null, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(send), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field.copy(resId = "recipient")), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field.copy(isPassword = true)), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field, editor), null, 50, 20))
    }

    @Test fun lostImeResponseCannotTriggerASecondEnter() {
        for (fail in listOf(false, true)) {
            var calls = 0
            val result = SkydiveFeedback.ime(true) {
                calls++
                if (fail) error("lost binder response")
                false
            }
            if (result == CliSingleInput.UNSUPPORTED) calls++
            assertEquals(1, calls)
            assertEquals(CliSingleInput.UNCERTAIN, result)
        }
        assertEquals(CliSingleInput.UNSUPPORTED, SkydiveFeedback.ime(false) { error("unsupported") })
        assertEquals(CliSingleInput.ACCEPTED, SkydiveFeedback.ime(true) { true })
    }

    @Test fun receiptFastPathKeepsVisualAndUncertainPagesOnNormalRead() {
        val screen = SkydiveVirtualCore.ScreenRead(2, "chat", 480, 960, listOf(node("已送达 42")),
            hasWebView = false, sparse = true, formattedTree = "已送达 42")
        assertTrue(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.PENDING, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.FAILED, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(hasWebView = true)))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(hasCanvasSurface = true)))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(items = listOf(editor))))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(items = listOf(node("已读").copy(role = "ocr")))))
    }

    @Test fun clippedEditorIsNotAReadyConversation() {
        val row = listOf(node("Title").copy(nl = 410, nr = 995), editor.copy(nl = 415, nr = 999))
        assertTrue(SkydiveFeedback.slidingEditor(row))
        assertFalse(SkydiveFeedback.slidingEditor(row + send))
        assertFalse(SkydiveFeedback.slidingEditor(listOf(node("Title"), editor.copy(nl = 40, nr = 999))))
        assertFalse(SkydiveFeedback.slidingEditor(listOf(node("Title"), node("Text"))))
    }

    @Test fun freshListCannotRebindOldBatchNumber() {
        val a = send.copy(id = 5)
        val b = node("甲").copy(id = 2)
        val original = listOf(a, b)
        assertTrue(SkydiveFeedback.sameBatchTarget(original, listOf(a.copy(focused = true), b), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, listOf(a, b.copy(label = "乙")), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, listOf(a.copy(label = "删除"), b), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, original + a, 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, original, 6))
        assertFalse(SkydiveFeedback.sameBatchTarget(emptyList(), original, 5))
        val ocr = listOf(a.copy(role = "ocr"))
        assertFalse(SkydiveFeedback.sameBatchTarget(ocr, ocr, 5))
    }

    @Test fun singleTapOnReusedListRowChecksTheOtherLabelEvenWhenTheButtonIsIdentical() {
        val action = node("打开").copy(clickable = true, id = 15, resId = "open", nx = 890)
        val peer = node("工作区甲").copy(id = 14, nx = 110)
        val outside = node("状态 1").copy(id = 16, nt = 41, nb = 60)
        val old = listOf(peer, action, outside)
        val fresh = action.copy(id = 21)
        fun same(vararg items: SkydiveVirtualCore.UiItem) =
            SkydiveFeedback.sameRow(action, old, items.toList(), fresh.id)
        assertTrue(SkydiveFeedback.sameHit(action, listOf(fresh)))
        assertTrue(same(peer.copy(id = 20), fresh, outside.copy(label = "状态 2")))
        assertFalse(same(peer.copy(id = 20, label = "工作区乙"), fresh))
        assertFalse(same(fresh))
        assertFalse(same(peer, fresh, peer.copy(id = 25, label = "新控件")))
    }

    @Test fun tapRequiresOneUnchangedClickableAtThePoint() {
        val action = send.copy(label = "编辑")
        assertTrue(SkydiveFeedback.sameHit(action, listOf(action.copy(id = 20), node("说明"))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(label = "删除"))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action, send)))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(enabled = false))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(leftPx = 40))))
    }

    @Test fun waitEventsAreScopedAndCannotComeFromAnEarlierRead() {
        assertTrue(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "one", 55))
        assertTrue(SkydiveFeedback.wakeForEvent(4, "", 55, 4, "two", 56))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 0, "one", 55))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "two", 55))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "one", 54))
    }

    @Test fun launchCannotClaimSuccessAfterRedirectOrLossOfOwnership() {
        assertTrue(SkydiveFeedback.launchMatches("abc", "abc", true, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "def", true, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "abc", false, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "abc", true, false))
        assertFalse(SkydiveFeedback.launchMatches("", "", true, true))
    }

    @Test fun finalLaunchReadDetectsNativeAndPaintedTargetsOutOfSync() {
        val normal = listOf(node("本地测试甲"), send, send.copy(label = "更换目标")).map {
            it.copy(nl = 332, nr = 999, nx = 666, ny = 378)
        }
        val painted = send.copy(role = "ocr", nx = 503, ny = 381)
        assertTrue(SkydiveFeedback.launchDisagreement(normal + painted))
        assertTrue(SkydiveFeedback.launchDisagreement(normal.map { it.copy(nl = 0, nr = 666, nx = 333) } + painted))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(nx = 664)))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(ny = 590)))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(label = "不同按钮")))
        assertFalse(SkydiveFeedback.launchDisagreement(normal))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted + painted))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + node("左侧锚点") + painted))
    }

    @Test fun shiftedButtonColumnWaitsForStableGeometry() {
        val column = listOf(node("本地测试甲"), send, send.copy(label = "标记甲"))
        val moving = column.map { it.copy(nl = 465, nr = 999, nx = 732) }
        assertTrue(SkydiveFeedback.offsetControls(moving))
        assertTrue(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 119, nx = 559) }))
        assertFalse(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 69, nr = 931, nx = 500) }))
        assertFalse(SkydiveFeedback.offsetControls(column))
        assertFalse(SkydiveFeedback.offsetControls(column.map { it.copy(nl = 899, nr = 999, nx = 949) }))
        assertTrue(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 0, nr = 875, nx = 437) }))
        assertFalse(SkydiveFeedback.offsetControls(moving + node("左侧标题")))
        assertFalse(SkydiveFeedback.offsetControls(moving.take(2)))
    }

    @Test fun transientTabContentsRequireReadOnlyRecheck() {
        val selected = node("Clock").copy(role = "view", ny = 956)
        val target = selected.copy(clickable = true, role = "item")
        val other = target.copy(label = "Stopwatch")
        val stale = listOf(node("Stopwatch"), selected, other)
        assertTrue(SkydiveFeedback.conflictingTab(stale, target))
        val unchanged = listOf(node("Stopwatch"), target, other.copy(clickable = false))
        assertTrue(SkydiveFeedback.conflictingTab(unchanged, target))
        assertFalse(SkydiveFeedback.conflictingTab(unchanged.dropLast(1) + other.copy(role = "ocr"), target))
        assertFalse(SkydiveFeedback.conflictingTab(unchanged.dropLast(1) + other.copy(ny = 510), target))
        assertFalse(SkydiveFeedback.conflictingTab(listOf(node("Clock"), selected, other), target))
        assertFalse(SkydiveFeedback.conflictingTab(stale, target.copy(ny = 340)))
        assertFalse(SkydiveFeedback.conflictingTab(listOf(node("Stopwatch"), selected), target))
        assertFalse(SkydiveFeedback.conflictingTab(stale, target.copy(role = "ocr")))
    }

    @Test fun sendOnlyMatchesWholeControlNames() {
        for (name in listOf("发送", "发 送", " Send Message ", "SEND", "傳送")) {
            assertTrue(SkydiveFeedback.sendControl(node(name)))
        }
        assertTrue(SkydiveFeedback.sendControl(node("").copy(resId = "app:id/btn_send")))
        for (other in listOf("取消发送", "发送验证码", "Send money", "确认付款", "发送红包", "搜索")) {
            assertFalse(SkydiveFeedback.sendControl(node(other).copy(resId = "send")))
        }
        assertFalse(SkydiveFeedback.sendControl(send.copy(editable = true)))
    }

    @Test fun wrappedButtonsRequireARealHierarchyCheckNotAHitBySize() {
        val parent = node("").copy(id = 11, clickable = true, className = "android.widget.FrameLayout",
            rightPx = 720, bottomPx = 800)
        val inner = parent.copy(id = 13, className = "android.widget.LinearLayout", bottomPx = 160)
        for (leaf in listOf(send, send.copy(label = "归档"), send.copy(label = "条目 2"))) {
            val hits = listOf(parent, inner, leaf)
            assertFalse(SkydiveFeedback.sameHit(leaf, hits))
            assertFalse(SkydiveFeedback.liveSend(hits, leaf))
            assertEquals(leaf, SkydiveFeedback.wrappedTarget(hits, leaf))
            assertNull(SkydiveFeedback.wrappedTarget(hits, leaf.copy(label = "旧内容")))
            assertNull(SkydiveFeedback.wrappedTarget(hits + leaf.copy(id = 12), leaf))
            for (cover in listOf(parent.copy(label = "其它"), parent.copy(editable = true),
                parent.copy(checkable = true), parent.copy(rightPx = 73), parent.copy(isWebView = true))) {
                assertNull(SkydiveFeedback.wrappedTarget(hits + cover, leaf))
            }
        }
        for (leaf in listOf(send.copy(checkable = true), send.copy(enabled = false), send.copy(role = "ocr"),
            send.copy(isPassword = true), send.copy(isWebView = true))) {
            assertNull(SkydiveFeedback.wrappedTarget(listOf(parent, leaf), leaf))
        }
    }

    @Test fun sendRequiresTheSameUnambiguousNativeComposerAndExactButton() {
        val draft = editor.copy(label = "甲\n乙", resId = "input")
        val product = send.copy(label = "发送商品", id = 44)
        val items = listOf(draft, product, send)
        assertEquals(send, SkydiveFeedback.sender(items))
        assertNull(SkydiveFeedback.sender(items + send.copy(id = 9)))
        assertNull(SkydiveFeedback.sender(listOf(product, send.copy(enabled = false))))
        assertTrue(SkydiveFeedback.sameDraft(items, listOf(draft.copy(label = "甲 乙", focused = false))))
        for (other in listOf(draft.copy(resId = "search"), draft.copy(label = "甲  乙"),
            draft.copy(label = ""), draft.copy(isPassword = true), draft.copy(hint = draft.label),
            draft.copy(label = "x".repeat(96)))) {
            assertFalse(SkydiveFeedback.sameDraft(items, listOf(other)))
        }
        assertFalse(SkydiveFeedback.sameDraft(items, items + editor))
    }

    @Test fun lateMultilineBubbleConfirmsExactlyOneNewCopy() = runBlocking {
        val prior = listOf(editor.copy(label = "甲\n乙"), node("甲 乙"), send)
        val pending = listOf(editor.copy(label = ""), node("甲 乙"))
        val message = SkydiveFeedback.Message(prior)
        var now = 0L
        val outcome = SkydiveFeedback.awaitMessage(message, 1500L, { now }, { true }, {
            if (now < 1250L) pending else pending + node("甲\n乙")
        }, { now += it })
        assertEquals(Update.VISIBLE, outcome)
        assertTrue(now in 1250L..1320L)
        assertEquals(Update.PENDING, message.update(pending))
        assertEquals(Update.PENDING, message.update(pending + node("甲  乙")))
    }

    @Test fun cursorRemovalOrOldBubblesDoNotVerifyAnotherSend() {
        assertEquals(Update.PENDING, message.update(cleared))
        assertEquals(Update.PENDING, message.update(cleared + node("已送达").copy(role = "ocr")))
        assertEquals(Update.PENDING, message.update(cleared + node("发送中")))
        assertEquals(Update.VISIBLE, message.update(cleared + node("稍后再聊")))
        assertEquals(Update.FAILED, message.update(cleared + node("稍后再聊") + node("发送失败，请重试")))
        val protected = SkydiveFeedback.Message(listOf(editor.copy(isPassword = true)))
        assertEquals(Update.PENDING, protected.update(listOf(node("稍后再聊"))))
    }

    @Test fun delayedReceiptNeedsOneBoundedReadLoop() = runBlocking {
        var now = 0L
        var reads = 0
        val result = SkydiveFeedback.awaitMessage(message, 780L, { now }, { true }, {
            reads++
            if (now < 350L) cleared else cleared + node("已送达 42")
        }, { now += minOf(350L - now, it) })
        assertEquals(Update.VISIBLE, result)
        assertEquals(350L, now)
        assertEquals(6, reads)
    }

    @Test fun missingOrReplacedScreenIsNotReportedAsSuccess() = runBlocking {
        var now = 0L
        var reads = 0
        assertEquals(Update.PENDING, SkydiveFeedback.awaitMessage(message, 780, { now }, { true },
            { reads++; cleared }, { now += it }))
        assertEquals(780L, now)
        assertEquals(13, reads)
        assertEquals(Update.INTERRUPTED, SkydiveFeedback.awaitMessage(message, 1000, { now }, { true },
            { null }, { error("must stop on screen change") }))
        assertEquals(Update.INTERRUPTED, SkydiveFeedback.awaitMessage(message, 1000, { now }, { false },
            { error("must stop on takeover") }, { error("must stop on takeover") }))
    }

    @Test fun newFrameIsNotANewDisplayButLostOwnershipOrWindowIs() {
        assertTrue(SkydiveFeedback.sameSurface(true, 101, 103, "a", "a"))
        assertTrue(SkydiveFeedback.sameSurface(true, 103, 103, "", ""))
        assertFalse(SkydiveFeedback.sameSurface(true, 103, 1, "a", "a"))
        assertFalse(SkydiveFeedback.sameSurface(false, 101, 103, "a", "a"))
        assertFalse(SkydiveFeedback.sameSurface(true, 101, 103, "a", "b"))
    }

    @Test fun launchAnimationCannotProvideUsableElementPositions() {
        val clipped = before.map { it.copy(nx = 993) }
        assertTrue(SkydiveFeedback.clippedLaunch(clipped))
        assertTrue(SkydiveFeedback.clippedLaunch(before.map { it.copy(nx = 5) }))
        assertFalse(SkydiveFeedback.clippedLaunch(clipped + editor.copy(nx = 325)))
        assertFalse(SkydiveFeedback.clippedLaunch(listOf(send.copy(nx = 990))))
    }

    @Test fun stableControlsIgnoreMovingBoundsAndFocus() {
        val old = listOf(node("秒表").copy(clickable = true))
        val live = old.map { it.copy(nx = 950, id = 123, focused = true) }
        assertFalse(SkydiveFeedback.controlsChanged(old, live))
        assertFalse(SkydiveFeedback.controlsChanged(old, emptyList()))
        assertTrue(SkydiveFeedback.controlsChanged(old, listOf(node("时钟").copy(clickable = true))))
    }

    @Test fun earlyAnimationExitNeedsNetVisualChangeAndNewControls() = runBlocking {
        suspend fun sample(difference: Boolean, changed: Boolean): Pair<Long, Int> {
            var time = -20L
            var probes = 0
            val frames = MutableStateFlow(0L)
            val result = SkydiveFrameGrid.awaitSettle(1, ByteArray(64), minWaitMs = 40L, quietWindowMs = 60L,
                maxWaitMs = 240L, frameSequence = frames, nowMs = { time += 20; time },
                snapshotProvider = { frames.value++; frames.value + 1 to ByteArray(64) { if (difference) 100 else 0 } },
                controlsChanged = { probes++; changed })
            return result.elapsedMs to probes
        }
        val quick = sample(true, true)
        assertTrue(quick.first < 150 && quick.second == 1)
        assertEquals(240L to 2, sample(true, false))
        assertEquals(0, sample(false, true).second)
    }

    @Test fun anUnrelatedCoverNeverQualifiesAsTheParentOfTheCurrentButton() {
        fun parse(kind: String, text: String, id: String, box: String, witness: String) =
            requireNotNull(SkydiveVirtualCore.parseShellItem(listOf(
                "android.widget.$kind", text, "", "", id, "1", "0", "0", "0", "0", "0", "1", "0",
                "500", "500", "100", "b=$box,0", "a=$witness"), 720, 1600, 3))
        val wrapper = parse("LinearLayout", "", "", "0,0,720,1600", "-23")
        val button = parse("Button", "Next", "next", "50,600,670,1000", "23")
        fun checkHit(parent: SkydiveVirtualCore.UiItem, leaf: SkydiveVirtualCore.UiItem = button) =
            SkydiveFeedback.sameHit(button, listOf(parent, leaf))
        assertTrue(checkHit(wrapper))
        assertFalse(checkHit(wrapper.copy(shellContainer = -24)))
        assertFalse(checkHit(wrapper.copy(label = "Dismiss")))
        assertFalse(checkHit(wrapper.copy(shellContainer = 0)))
        assertFalse(checkHit(wrapper.copy(isPassword = true)))
        assertFalse(checkHit(wrapper, button.copy(shellContainer = 0)))
        assertFalse(checkHit(wrapper, button.copy(leftPx = 40)))
        assertFalse(SkydiveFeedback.sameHit(button, listOf(wrapper, button, wrapper)))
    }

    @Test fun progressBarEdgesAreNotMenuChoices() {
        val line=choice.copy(label="检查资源是否最新, 请稍后..",role="ocr",nx=500,ny=670,nl=272,nr=728,clickable=false)
        val logo=line.copy(label="图",ny=169,clickable=true)
        for(edge in listOf("|", " ｜ ", "丨")) {
            val caption=line.copy(label=edge+line.label)
            assertTrue(SkydiveFeedback.loadingCanvas(listOf(logo,caption,line)))
            assertFalse(SkydiveFeedback.ocrTapCandidate(caption.label))
            assertFalse(SkydiveFeedback.loadingCanvas(listOf(logo,caption,line.copy(label="取消",clickable=true))))
            assertTrue(SkydiveFeedback.ocrTapCandidate(edge+"稍后提醒"))
        }
    }

    @Test fun loadingFragmentsAreCaptionsUntilTheNextPage() {
        val line=choice.copy(label="检查数据是否最新, 请稍后...",role="ocr",nx=500,ny=670,nl=272,nr=728,clickable=false)
        val left=line.copy(label="检查数据是否最新,",nx=427,nr=548)
        val right=line.copy(label="请稍后...",nx=657,nl=555)
        assertFalse(SkydiveFeedback.ocrTapCandidate(line.label))
        assertFalse(SkydiveFeedback.ocrTapCandidate(right.label))
        assertTrue(SkydiveFeedback.loadingCanvas(listOf(left,line,right)))
        assertTrue(SkydiveFeedback.loadingCanvas(listOf(line.copy(label="Please wait…"))))
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(line,right.copy(ny=720))))
        assertFalse(SkydiveFeedback.loadingCanvas(listOf(line,left.copy(label="跳过",clickable=true))))
        assertTrue(SkydiveFeedback.ocrTapCandidate("稍后提醒"))
        assertTrue(SkydiveFeedback.ocrTapCandidate("重试"))
    }
}
