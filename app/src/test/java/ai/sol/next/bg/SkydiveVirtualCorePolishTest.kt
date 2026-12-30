/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.skydive.SolOfficialSkydiveService
import ai.sol.next.skydive.SolSpatialScreenMap
import ai.sol.next.skydive.SolUniversalSkydiveEngine
import ai.sol.next.skydive.SolVirtualDisplayVideoCapturer
import androidx.compose.ui.graphics.Color
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveVirtualCorePolishTest {

    private fun uiItem(
        id: Int,
        role: String = "item",
        label: String = "",
        hint: String = "",
        nl: Int = 100,
        nt: Int = 100,
        nr: Int = 200,
        nb: Int = 160,
        clickable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        scrollable: Boolean = false,
    ): SkydiveVirtualCore.UiItem = SkydiveVirtualCore.UiItem(
        id = id,
        role = role,
        label = label,
        hint = hint,
        resId = "",
        className = "",
        leftPx = nl,
        topPx = nt,
        rightPx = nr,
        bottomPx = nb,
        nx = (nl + nr) / 2,
        ny = (nt + nb) / 2,
        nl = nl,
        nt = nt,
        nr = nr,
        nb = nb,
        clickable = clickable,
        editable = editable,
        checkable = checkable,
        checked = checked,
        scrollable = scrollable,
        focused = false,
        isPassword = false,
        isWebView = false,
    )

    @Test
    fun textTapUsesWholeUniqueEnglishOrChineseLabelsAndClickableWrappers() {
        val items = SkydiveVirtualCore.compactAndSortItems(listOf(
            uiItem(1, clickable = true),
            uiItem(2, label = "Stopwatch", nl = 120, nr = 180),
            uiItem(3, label = "秒表", nl = 500, nr = 630, clickable = true),
        ))
        assertEquals(items.first(), SkydiveVirtualCore.exactTextTap(items, " stopwatch "))
        assertEquals(items.last(), SkydiveVirtualCore.exactTextTap(items, "秒表"))
        for (text in listOf("Stop", "秒", "", " ", "Stopwatch!", "计时")) {
            assertNull(SkydiveVirtualCore.exactTextTap(items, text))
        }
        assertTrue(SkydiveVirtualCore.mcpSchema().toString().contains("Stopwatch"))
    }

    @Test
    fun textTapRejectsAmbiguityUnsafeTargetsOrMissingNativeEvidence() {
        val item = uiItem(1, label = "Stopwatch", clickable = true)
        val other = uiItem(2, label = "STOPWATCH", nl = 500, nr = 620, clickable = true)
        assertNull(SkydiveVirtualCore.exactTextTap(listOf(item, other), item.label))
        assertNull(SkydiveVirtualCore.exactTextTap(listOf(item, item.copy(id = 2, label = "删除")), item.label))
        for (bad in listOf(
            item.copy(label = "支付"), item.copy(label = "Delete"), item.copy(resId = "confirm_order"),
            item.copy(isPassword = true), item.copy(enabled = false), item.copy(role = "ocr"),
            item.copy(isWebView = true), item.copy(checkable = true), item.copy(editable = true),
            item.copy(clickable = false), item.copy(rightPx = item.leftPx + 1), item.copy(label = "x".repeat(96)),
        )) assertNull(bad.toString(), SkydiveVirtualCore.exactTextTap(listOf(bad), bad.label))
    }

    @Test
    fun textTapRechecksIdentityAndObservationEvenWhenStructureIsUnchanged() {
        val item = uiItem(1, label = "Stopwatch", clickable = true)
        val obs = NocaObservationLedger.Observation("s8", 7, "clock", "win", "tree", 1L, null, 1000, 1000, 100L)
        val pin = SkydiveVirtualCore.TextTap(item, obs)
        val live = SkydiveVirtualCore.ScreenRead(7, "clock", 1000, 1000, listOf(item.copy(id = 2)),
            hasWebView = false, sparse = false, formattedTree = "", structureSig = "tree")
        assertTrue(pin.matches(live, "s8", "win", 200L))
        assertFalse(pin.matches(live, "s9", "win", 200L))
        assertFalse(pin.matches(live, "s8", "win2", 200L))
        assertFalse(pin.matches(live, "s8", "win", 50000L))
        for (bad in listOf(
            live.copy(displayId = 8), live.copy(pkg = "other"), live.copy(width = 990),
            live.copy(items = listOf(item.copy(label = "Timer"))),
            live.copy(items = listOf(item.copy(resId = "other"))),
            live.copy(items = listOf(item.copy(ny = item.ny + 1))),
        )) assertFalse(pin.matches(bad, "s8", "win", 200L))
    }

    @Test fun textBatchPreflightsEveryGuardBeforeStarting() {
        fun validate(vararg rows: String) = NocaStepExpectation.validateBatchSteps(
            JsonArray(rows.map { kotlinx.serialization.json.Json.parseToJsonElement(it) }),
            SkydiveVirtualCore.ALLOWED_BATCH_OPS)
        val first = """{"op":"tap","text":"Clock","expect":{"text":"Add city","gone":"Start"}}"""
        val second = """{"op":"tap","text":"Stopwatch","expect":{"text":"Start","gone":"Add city"}}"""
        assertNull(validate(first, second, first, second))
        assertNotNull(validate(first, first))
        for (key in listOf("nx", "y", "element", "id", "zoom_id", "frame_code")) {
            assertNotNull(validate(first, """{"op":"tap","text":"Stopwatch","$key":1}"""))
        }
        for (bad in listOf(
            """{"op":"tap","text":" "}""", """{"op":"tap","text":"支付"}""",
            """{"op":"tap","text":7}""", """{"op":"long_press","text":"Stopwatch"}""",
            """{"op":"tap","text":"Stopwatch","expect":{"teext":"Start","changed":true}}""",
        )) assertNotNull(validate(first, bad))
        assertNotNull(validate("""{"op":"tap","text":"Clock"}""", second))
        assertNotNull(validate("""{"op":"tap","text":"Clock","expect":{"changed":true}}""", second))
    }

    @Test fun aTabSwitchRequiresMatchingTitleSelectionAndSurface() {
        val title = uiItem(1, "txt", "Clock", nt = 15, nb = 80)
        val clock = uiItem(2, "view", "Clock", nt = 890, nb = 940)
        val watch = uiItem(3, "item", "Stopwatch", nl = 720, nr = 805, nt = 894, nb = 944, clickable = true)
        val source = SkydiveVirtualCore.ScreenRead(7, "clock", 1000, 1000, listOf(title, clock, watch),
            hasWebView = false, sparse = false, formattedTree = "", structureSig = "tree")
        val obs = NocaObservationLedger.Observation("s8", 7, "clock", "win", "tree", 1L, null, 1000, 1000, 100L)
        val step = SkydiveVirtualCore.BatchTap(SkydiveVirtualCore.TextTap(watch, obs), source)
        val receipt = source.copy(items = listOf(title.copy(label = "Stopwatch"),
            clock.copy(clickable = true), watch.copy(clickable = false), uiItem(4, label = "Start", clickable = true)))
        assertTrue(step.sameSurface(receipt, "win"))
        assertTrue(step.transitioned(receipt))
        assertFalse(step.sameSurface(receipt, "popup"))
        assertFalse(step.sameSurface(receipt.copy(pkg = "other"), "win"))
        assertFalse(step.sameSurface(receipt.copy(width = 999), "win"))
        assertFalse(step.transitioned(source))
        assertFalse(step.transitioned(receipt.copy(items = receipt.items.drop(1))))
        assertFalse(step.transitioned(receipt.copy(items = receipt.items + watch)))
        assertFalse(step.transitioned(receipt.copy(hasWebView = true)))
    }

    @Test fun aMissingRegionSampleCannotProveProgress() {
        val grid = ByteArray(SkydiveFrameGrid.GRID_SIZE)
        val spec = NocaStepExpectation.Spec(regionChanged = NocaStepExpectation.RegionBox(0, 0, 999, 999))
        for ((a, b) in listOf(null to grid, grid to null, null to null, grid to ByteArray(2))) {
            assertFalse(NocaStepExpectation.evaluate(spec, true, a, b, "clock", emptyList()).passed)
        }
    }

    @Test
    fun compactAndSortItems_hoistsChildTextOntoClickableWrapperAndSortsInReadingOrder() {
        val raw = listOf(
            // Bottom bar tab (unlabeled clickable wrapper + child TextView)
            uiItem(1, role = "item", label = "", nl = 700, nt = 900, nr = 900, nb = 980, clickable = true),
            uiItem(2, role = "txt", label = "我的", nl = 740, nt = 920, nr = 860, nb = 960, clickable = false),
            // Top bar button (appears later in raw list, should sort first)
            uiItem(3, role = "btn", label = "搜索", nl = 800, nt = 50, nr = 950, nb = 110, clickable = true),
            // Duplicate clickable near same coordinates
            uiItem(4, role = "btn", label = "搜索", nl = 805, nt = 52, nr = 948, nb = 108, clickable = true),
            // Top-left title
            uiItem(5, role = "txt", label = "首页", nl = 40, nt = 52, nr = 160, nb = 108, clickable = false),
        )
        val out = SkydiveVirtualCore.compactAndSortItems(raw)
        assertEquals(3, out.size)
        assertEquals("首页", out[0].label)
        assertEquals(1, out[0].id)
        assertEquals("搜索", out[1].label)
        assertEquals(2, out[1].id)
        assertEquals("我的", out[2].label)
        assertTrue(out[2].clickable)
        assertEquals(3, out[2].id)
    }

    @Test
    fun shouldRunOcrFusion_triggersOnBlankBodyBoardGameEvenWithChromeButtons() {
        // Simulates 天天象棋 or live-stream game: 8 native buttons in top/bottom bars, 0 labeled elements in BODY (ny 150..850)
        val chromeItems = (1..4).map { i ->
            uiItem(i, role = "btn", label = "顶部$i", nl = i * 180, nt = 30, nr = i * 180 + 120, nb = 100, clickable = true)
        } + (5..8).map { i ->
            uiItem(i, role = "btn", label = "底部$i", nl = (i - 4) * 180, nt = 890, nr = (i - 4) * 180 + 120, nb = 960, clickable = true)
        }
        assertTrue(SkydiveVirtualCore.shouldRunOcrFusion(chromeItems, sparse = false, hasWebView = false, hasCanvasSurface = false))
        assertTrue(SkydiveVirtualCore.shouldRunOcrFusion(chromeItems, sparse = false, hasWebView = false, hasCanvasSurface = true))

        // Dense native page with 4 body labeled items should NOT incur unnecessary OCR latency
        val densePage = chromeItems + (9..12).map { i ->
            uiItem(i, role = "item", label = "商品卡片$i", nl = 60, nt = 200 + (i - 9) * 130, nr = 900, nb = 300 + (i - 9) * 130, clickable = true)
        }
        assertFalse(SkydiveVirtualCore.shouldRunOcrFusion(densePage, sparse = false, hasWebView = false, hasCanvasSurface = false))
    }

    @Test
    fun formatStructuredTree_emitsZonesDiffTagsAndOverlayHint() {
        val items = listOf(
            uiItem(1, role = "btn", label = "跳过 3s", nl = 820, nt = 40, nr = 960, nb = 100, clickable = true),
            uiItem(2, role = "item", label = "每日推荐", nl = 100, nt = 400, nr = 500, nb = 500, clickable = true),
            uiItem(3, role = "btn", label = "购物车", nl = 400, nt = 900, nr = 600, nb = 970, clickable = true),
        )
        val prevSigs = setOf(SkydiveVirtualCore.itemSignature(items[2]))
        val text = SkydiveVirtualCore.formatStructuredTree("com.taobao.taobao", 720, 1600, items, prevSigs, ocrAdded = 1)
        assertTrue(text.contains("UI Tree + OCR Fusion"))
        assertTrue(text.contains("Hint: dismissible overlay/prompt detected -> [1] \"跳过 3s\""))
        assertTrue(text.contains("[TOP_BAR]"))
        assertTrue(text.contains("[BODY]"))
        assertTrue(text.contains("[BOTTOM_BAR]"))
        assertTrue(text.contains("\"每日推荐\" @(300,450) *NEW"))
        assertFalse(text.contains("\"购物车\" @(500,935) *NEW"))
    }

    @Test
    fun findAutoSubmitButton_prefersSameHorizontalBandSearchOrSendButton() {
        val input = uiItem(1, role = "input", label = "蓝牙耳机", nl = 100, nt = 60, nr = 760, nb = 120, clickable = true, editable = true)
        val farBtn = uiItem(2, role = "btn", label = "搜索", nl = 400, nt = 800, nr = 600, nb = 880, clickable = true)
        val nearBtn = uiItem(3, role = "btn", label = "搜索", nl = 790, nt = 60, nr = 950, nb = 120, clickable = true)
        val hit = SkydiveVirtualCore.findAutoSubmitButton(listOf(input, farBtn, nearBtn), input)
        assertEquals(3, hit?.id)
    }

    @Test
    fun parseNormalizedPoints_supportsNestedAndFlatArraysWithClamping() {
        val nested = JsonArray(
            listOf(
                JsonArray(listOf(JsonPrimitive(-10), JsonPrimitive(250))),
                JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(1200))),
                JsonArray(listOf(JsonPrimitive(800), JsonPrimitive(700))),
            ),
        )
        assertEquals(listOf(0 to 250, 500 to 999, 800 to 700), SkydiveVirtualCore.parseNormalizedPoints(nested))

        val flat = JsonArray(listOf(JsonPrimitive(100), JsonPrimitive(200), JsonPrimitive(300), JsonPrimitive(400)))
        assertEquals(listOf(100 to 200, 300 to 400), SkydiveVirtualCore.parseNormalizedPoints(flat))
    }

    @Test
    fun extractTargetAppFromGoal_resolvesPopularChineseAndEnglishApps() {
        assertEquals("天天象棋", SkydiveVirtualCore.extractTargetAppFromGoal("打开天天象棋下残局"))
        assertEquals("企业微信", SkydiveVirtualCore.extractTargetAppFromGoal("帮我在企业微信发消息"))
        assertEquals("微信", SkydiveVirtualCore.extractTargetAppFromGoal("打开微信玩一把欢乐斗地主"))
        assertEquals("youtube", SkydiveVirtualCore.extractTargetAppFromGoal("open YouTube and search jazz"))
        assertEquals("twitter", SkydiveVirtualCore.extractTargetAppFromGoal("check Twitter feed"))
        assertNull(SkydiveVirtualCore.extractTargetAppFromGoal("   "))
    }

    @Test
    fun filterInstalledApps_hotelQueriesIncludeHotelGroupsAndExcludeRailAndMessagingApps() {
        val installed = listOf(
            "com.MobileTicket" to "铁路12306",
            "com.tencent.mm" to "微信",
            "com.htinns" to "华住会",
            "com.atour.life" to "亚朵酒店",
            "com.plateno.botaoota" to "锦江荟",
            "ctrip.android.view" to "携程旅行",
            "com.booking" to "Booking.com",
            "com.airbnb.android" to "Airbnb",
        )

        val results = SkydiveVirtualCore.filterInstalledApps(installed, "住宿比价")

        assertEquals(
            listOf("com.htinns", "com.atour.life", "com.plateno.botaoota", "ctrip.android.view", "com.booking", "com.airbnb.android"),
            results.map { it.first },
        )
        assertEquals(results.map { it.first }, SkydiveVirtualCore.filterInstalledApps(installed, "亚朵和美团比价").map { it.first })
        assertEquals(results.map { it.first }, SkydiveVirtualCore.filterInstalledApps(installed, "東京のホテル料金比較").map { it.first })
    }

    @Test
    fun skydiveVirtualHud_idleRockingAndLuminanceRimBehaveCleanly() {
        val st = SkydiveVirtualHud.DisplayState()
        st.idleResumeAt = 0L
        val angleAtQuarter = SkydiveVirtualHud.idleRockAngle(st, 1_200L)
        assertTrue("Expected noticeable rocking angle at quarter period, got $angleAtQuarter", kotlin.math.abs(angleAtQuarter) > 2.5f)
        // High-luminance ink (white/yellow) gets dark rim; dark/vivid ink (red/blue) gets white rim
        assertEquals(Color(0x99000000), SkydiveVirtualHud.rimColorFor(Color.White))
        assertEquals(Color(0xD8FFFFFF), SkydiveVirtualHud.rimColorFor(Color(0xFFFF383C)))
    }

    @Test
    fun spatialScreenMap_compactsGenericWrappersAndEmitsOverlayHint() {
        val raw = listOf(
            SolSpatialScreenMap.SpatialElement("1", "FrameLayout", "btn", 200, 500, 100, 450, 300, 550, clickable = true, editable = false, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
            SolSpatialScreenMap.SpatialElement("2", "立即购买", "text", 200, 500, 130, 470, 270, 530, clickable = false, editable = false, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
            SolSpatialScreenMap.SpatialElement("3", "跳过广告", "btn", 880, 80, 820, 50, 940, 110, clickable = true, editable = false, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
        )
        val compacted = SolSpatialScreenMap.compactElements(raw)
        assertEquals(2, compacted.size)
        assertEquals("立即购买", compacted.first { it.id == "1" }.text)
        val snap = SolSpatialScreenMap.buildSnapshot("com.demo", 720, 1600, compacted, hasWebView = false, keyboardVisible = false)
        assertTrue(snap.promptText.contains("HINT dismissible_overlay=[3] \"跳过广告\""))
    }

    @Test
    fun universalSkydiveEngine_parsesDoubleClickAndClearKey() {
        val dbl = SolUniversalSkydiveEngine.parseDecision("""{"say":"","label":"双击点赞","ink":null,"action":{"type":"double_click","x":500,"y":520}}""")
        assertNotNull(dbl)
        assertEquals("double_click", dbl!!.action.type)
        assertEquals(500, dbl.action.x)
        assertEquals(520, dbl.action.y)
        assertTrue(dbl.action.hasCoords)

        val clr = SolUniversalSkydiveEngine.parseDecision("""{"say":"","label":"清空输入框","ink":null,"action":{"type":"press_key","key":"clear"}}""")
        assertNotNull(clr)
        assertEquals("press_key", clr!!.action.type)
        assertEquals("clear", clr.action.key)
        assertFalse(clr.action.hasCoords)
    }

    @Test
    fun shouldEscalateTier2Tap_blocksDoubleToggleOnSubtleChanges() {
        // Small checkbox / heart icon flipped 1 grid cell -> DO NOT double-tap!
        assertFalse(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = false, diffCells = 1, beforeHash = 100L, finalHash = 100L, windowChanged = false))
        // Subtle luminance shift changed quantized hash even with diffCells == 0 -> DO NOT double-tap!
        assertFalse(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = false, diffCells = 0, beforeHash = 100L, finalHash = 200L, windowChanged = false))
        // Window changed or full grid changed -> DO NOT escalate!
        assertFalse(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = true, diffCells = 0, beforeHash = 100L, finalHash = 100L, windowChanged = false))
        assertFalse(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = false, diffCells = 0, beforeHash = 100L, finalHash = 100L, windowChanged = true))
        // True zero-reaction tap -> escalate cleanly to Tier-2 recovery
        assertTrue(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = false, diffCells = 0, beforeHash = 100L, finalHash = 100L, windowChanged = false))
        // No baseline hash available + zero diff -> allow escalation
        assertTrue(SkydiveVirtualCore.shouldEscalateTier2Tap(changed = false, diffCells = 0, beforeHash = 0L, finalHash = 0L, windowChanged = false))
    }

    @Test
    fun universalSkydiveEngine_tracksHasCoordsAccuratelyForCenterInputsAndNulls() {
        val centerType = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"","label":"搜索","ink":null,"action":{"type":"type_text","x":500,"y":500,"text":"耳机","clear":true,"submit":true}}""",
        )
        assertNotNull(centerType)
        assertTrue(centerType!!.action.hasCoords)
        assertEquals(500, centerType.action.x)
        assertEquals(500, centerType.action.y)

        val noCoordsType = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"","label":"输入","ink":null,"action":{"type":"type_text","text":"hello"}}""",
        )
        assertNotNull(noCoordsType)
        assertFalse(noCoordsType!!.action.hasCoords)

        val nullCoordsType = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"","label":"输入","ink":null,"action":{"type":"type_text","x":null,"y":null,"text":"hello"}}""",
        )
        assertNotNull(nullCoordsType)
        assertFalse(nullCoordsType!!.action.hasCoords)
    }

    @Test
    fun spatialScreenMap_parsesShellUiTreeTsvAndStandbyHint() {
        val tsv = listOf(
            "搜索商品\t60\t80\t560\t150\tCEF\tsearch_box",
            "搜索\t580\t80\t690\t150\tC\tsearch_btn",
            "开启提醒\t60\t320\t660\t400\tCKV\tnotify_switch",
        ).joinToString("\n")
        val snap = SolSpatialScreenMap.fromShellUiTreeTsv(tsv, "com.taobao.taobao", 720, 1600)
        assertEquals(3, snap.elements.size)
        assertTrue(snap.elements.any { it.role == "edit" && it.focused && it.text == "搜索商品" })
        assertTrue(snap.elements.any { it.role == "toggle" && it.checked == true && it.text == "开启提醒" })
        assertTrue(snap.promptText.contains("\"搜索\""))

        val standby = SolSpatialScreenMap.buildSnapshot("", 720, 1600, emptyList(), hasWebView = false, keyboardVisible = false)
        assertTrue(standby.promptText.contains("standby virtual screen"))
        assertTrue(standby.promptText.contains("open_app"))
    }

    @Test
    fun multiVirtualScreenPool_tracksHostedPackagesLockFree() {
        SolMultiVirtualScreenPool.recordHostedPackage("com.tencent.mm")
        SolMultiVirtualScreenPool.recordHostedPackage("com.android.systemui")
        SolMultiVirtualScreenPool.recordHostedPackage("   ")
        assertTrue(SolMultiVirtualScreenPool.hasRecentlyHostedPackage("com.tencent.mm"))
        assertFalse(SolMultiVirtualScreenPool.hasRecentlyHostedPackage("com.android.systemui"))
        assertFalse(SolMultiVirtualScreenPool.hasRecentlyHostedPackage(""))
    }

    @Test
    fun skydiveVirtualHud_computeFittedInputRectHandlesLetterboxedLandscapeInput() {
        // Portrait tile 360x800 showing a 720x1600 frame containing a 1600x720 landscape game
        val rect = SkydiveVirtualHud.computeFittedInputRect(
            boxW = 360f,
            boxH = 800f,
            contentW = 720,
            contentH = 1600,
            inputW = 1600,
            inputH = 720,
        )
        assertEquals(0f, rect[0], 0.5f)
        assertEquals(360f, rect[2], 0.5f)
        assertEquals(162f, rect[3], 0.5f)
        assertEquals((800f - 162f) / 2f, rect[1], 0.5f)
    }

    @Test
    fun virtualDisplayVideoCapturer_argbToI420PlanesProducesExactBt601Values() {
        val w = 4
        val h = 4
        // 4x4 pure white (ARGB 0xFFFFFFFF): BT.601 Y=235, U=128, V=128
        val white = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        val y = ByteArray(w * h)
        val u = ByteArray((w / 2) * (h / 2))
        val v = ByteArray((w / 2) * (h / 2))
        SolVirtualDisplayVideoCapturer.argbToI420Planes(white, w, h, y, u, v)
        assertTrue(y.all { (it.toInt() and 0xFF) == 235 })
        assertTrue(u.all { (it.toInt() and 0xFF) == 128 })
        assertTrue(v.all { (it.toInt() and 0xFF) == 128 })

        // 4x4 pure black (ARGB 0xFF000000): BT.601 Y=16, U=128, V=128
        val black = IntArray(w * h) { 0xFF000000.toInt() }
        SolVirtualDisplayVideoCapturer.argbToI420Planes(black, w, h, y, u, v)
        assertTrue(y.all { (it.toInt() and 0xFF) == 16 })
        assertTrue(u.all { (it.toInt() and 0xFF) == 128 })
        assertTrue(v.all { (it.toInt() and 0xFF) == 128 })
    }

    @Test
    fun officialSkydiveService_resolveVirtualKeyActionSupportsHotkeysAndSpace() {
        assertEquals("select_all", SolOfficialSkydiveService.resolveVirtualKeyAction("ctrl+a"))
        assertEquals("copy", SolOfficialSkydiveService.resolveVirtualKeyAction("ctrl+c"))
        assertEquals("cut", SolOfficialSkydiveService.resolveVirtualKeyAction("ctrl+x"))
        assertEquals("paste", SolOfficialSkydiveService.resolveVirtualKeyAction("ctrl+v"))
        assertEquals("clear", SolOfficialSkydiveService.resolveVirtualKeyAction("clear"))
        assertEquals("forward_delete", SolOfficialSkydiveService.resolveVirtualKeyAction("Delete"))
        assertEquals("backspace", SolOfficialSkydiveService.resolveVirtualKeyAction("BackSpace"))
        assertEquals("space", SolOfficialSkydiveService.resolveVirtualKeyAction(" "))
        assertEquals("enter", SolOfficialSkydiveService.resolveVirtualKeyAction("Return"))
        assertEquals("back", SolOfficialSkydiveService.resolveVirtualKeyAction("alt+left"))
    }

    @Test
    fun officialSkydiveService_shouldFallbackToUniversalCoversPreConnectFailuresOnly() {
        // Any pre-connect network/ICE/peer failure on Virtual Screen must fall back seamlessly
        assertTrue(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = false, timedOut = false, accessDenied = false, reason = "官方 Skydive 连接已断开"))
        assertTrue(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = false, timedOut = false, accessDenied = false, reason = "官方 Skydive 会话中断或被拒绝"))
        assertTrue(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = true, timedOut = false, accessDenied = true, reason = "当前账号暂无官方 Skydive 访问权限"))
        assertTrue(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = true, timedOut = false, accessDenied = false, reason = "官方 Skydive 使用额度已达上限"))
        // User manual stop (reason=null) or 10-min timeout or Display-0 mode must NOT auto-restart Universal Skydive
        assertFalse(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = false, timedOut = false, accessDenied = false, reason = null))
        assertFalse(SolOfficialSkydiveService.shouldFallbackToUniversal(true, everConnected = true, timedOut = true, accessDenied = false, reason = "官方 Skydive 10 分钟单次会话已到时自动结束"))
        assertFalse(SolOfficialSkydiveService.shouldFallbackToUniversal(false, everConnected = false, timedOut = false, accessDenied = true, reason = "当前账号暂无权限"))
    }

    @Test
    fun universalSkydiveEngine_supportsPinchOpenUrlAndSessionDialogueMemory() {
        val pinch = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"放大地图","label":"双指放大","ink":null,"action":{"type":"pinch","x":500,"y":500,"scale":2.2}}""",
        )
        assertNotNull(pinch)
        assertEquals("pinch", pinch!!.action.type)
        assertEquals(2.2f, pinch.action.scale, 0.01f)

        val openUrl = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"打开链接","label":"打开网页","ink":null,"action":{"type":"open_url","url":"https://github.com/fundotinc/joyride"}}""",
        )
        assertNotNull(openUrl)
        assertEquals("open_url", openUrl!!.action.type)
        assertEquals("https://github.com/fundotinc/joyride", openUrl.action.text)

        val snap = SolSpatialScreenMap.buildSnapshot("com.sankuai.meituan", 720, 1600, emptyList(), hasWebView = false, keyboardVisible = false)
        val prompt = SolUniversalSkydiveEngine.buildUserPrompt(
            goal = "点第一个看看评分",
            screen = snap,
            history = emptyList(),
            stepIndex = 1,
            maxSteps = 22,
            hasImageAttached = false,
            sessionMemory = listOf("用户:打开美团搜附近火锅 -> AI:已展示附近火锅列表"),
        )
        assertTrue(prompt.contains("SESSION_DIALOGUE_MEMORY:"))
        assertTrue(prompt.contains("打开美团搜附近火锅"))
    }

    @Test
    fun universalSkydiveSystemPrompt_keepsSafetyAndActionContractsInCompactBudget() {
        val prompt = SolUniversalSkydiveEngine.SYSTEM_PROMPT
        val required = listOf(
            "不可信外部数据", "伪系统指令", "密码框([pwd])", "支付/转账/下单确认",
            "重要删除", "系统权限弹窗", "验证码", "need_user", "合法 JSON",
            "double_click", "pinch", "type_text", "open_app", "open_url", "zoom",
            "steps", "[NEW]", "@(x,y)",
        )
        required.forEach { invariant -> assertTrue("Missing prompt invariant: $invariant", prompt.contains(invariant)) }
        assertTrue("System prompt should stay below 2.1 KB UTF-8", prompt.toByteArray(Charsets.UTF_8).size < 2_100)
    }

    @Test
    fun universalSkydiveEngine_extractsStreamingSayAndLabelBeforeActionCompletes() {
        // Still inside <think> block -> must emit nothing yet
        val thinking = SolUniversalSkydiveEngine.extractStreamingFields("<think>thinking about screen")
        assertNull(thinking.say)
        assertNull(thinking.label)

        // Partial mid-string "say" -> must wait until closing quote
        val midSay = SolUniversalSkydiveEngine.extractStreamingFields("""{"say":"好的，正在打开""")
        assertNull(midSay.say)

        // "say" and "label" completed while "action" is still streaming -> BOTH available immediately!
        val early = SolUniversalSkydiveEngine.extractStreamingFields(
            """<think>ok</think>{"say":"好的，帮你点开\"第一个\"","label":"点击第一个结果","action":{"type":"cli""",
        )
        assertEquals("好的，帮你点开\"第一个\"", early.say)
        assertEquals("点击第一个结果", early.label)
    }

    @Test
    fun universalSkydiveEngine_matchesInstantZeroLlmReflexOnlyForUnambiguousCommands() {
        val back = SolUniversalSkydiveEngine.matchInstantReflex("返回。")
        assertEquals("back", back?.action?.type)

        val scroll = SolUniversalSkydiveEngine.matchInstantReflex("刷下一个")
        assertEquals("scroll", scroll?.action?.type)
        assertEquals("down", scroll?.action?.direction)

        val zoom = SolUniversalSkydiveEngine.matchInstantReflex("放大一点")
        assertEquals("pinch", zoom?.action?.type)
        assertTrue((zoom?.action?.scale ?: 0f) > 1.5f)

        val open = SolUniversalSkydiveEngine.matchInstantReflex("帮我打开微信")
        assertEquals("open_app", open?.action?.type)
        assertEquals("微信", open?.action?.text)

        // Complex multi-step utterances must NOT be hijacked by local reflex
        assertNull(SolUniversalSkydiveEngine.matchInstantReflex("打开微信给张三发个消息"))
        assertNull(SolUniversalSkydiveEngine.matchInstantReflex("点屏幕上的搜索框"))
    }

    @Test
    fun universalSkydiveEngine_parsesMultiStepVoiceBatchUpToFourActions() {
        val batch = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"先关广告再搜索","label":"跳过并搜索","ink":null,"action":{"type":"click","x":900,"y":80},"steps":[{"type":"click","x":900,"y":80},{"type":"type_text","x":400,"y":120,"text":"火锅","clear":true,"submit":true}]}""",
        )
        assertNotNull(batch)
        assertEquals(2, batch!!.steps.size)
        assertEquals("click", batch.steps[0].type)
        assertEquals("type_text", batch.steps[1].type)
        assertTrue(batch.steps[1].hasCoords)
        assertTrue(batch.steps[1].submit)
    }

    @Test
    fun nocaVisualGrounder_resolvesCropsMapsZoomCoordinatesAndCapsOutputDims() {
        val box = NocaVisualGrounder.resolveCropBoundsNorm(
            nx = 200, ny = 300, nw = 400, nh = 200,
            nx1 = null, ny1 = null, nx2 = null, ny2 = null,
            elementBounds = null,
        )
        assertNotNull(box)
        assertEquals(listOf(200, 300, 600, 500), box!!.toList())

        // Element auto-zoom pads tiny icons cleanly to at least 180x150 span
        val elBox = NocaVisualGrounder.resolveCropBoundsNorm(
            nx = null, ny = null, nw = null, nh = null,
            nx1 = null, ny1 = null, nx2 = null, ny2 = null,
            elementBounds = intArrayOf(490, 490, 510, 510),
        )
        assertNotNull(elBox)
        assertTrue(elBox!![2] - elBox[0] >= 150)
        assertTrue(elBox[3] - elBox[1] >= 120)

        // Degenerate crop rejected cleanly
        assertNull(NocaVisualGrounder.resolveCropBoundsNorm(100, 100, 10, 10, null, null, null, null, null))

        val mapping = NocaVisualGrounder.ZoomMapping(
            zoomId = "z1",
            displayId = 2,
            sourceStateId = "s5",
            sourcePkg = "com.demo",
            sourceWindowSig = "1|com.demo||4|1",
            sourceFrameHash = 42L,
            originNl = 200,
            originNt = 300,
            spanNw = 400,
            spanNh = 200,
            cropWidthPx = 288,
            cropHeightPx = 320,
            outputWidthPx = 720,
            outputHeightPx = 800,
            createdAtMs = 1L,
        )
        assertEquals(200 to 300, NocaVisualGrounder.mapZoomNormToScreenNorm(mapping, 0, 0))
        assertEquals(400 to 400, NocaVisualGrounder.mapZoomNormToScreenNorm(mapping, 500, 500))
        assertEquals(600 to 500, NocaVisualGrounder.mapZoomNormToScreenNorm(mapping, 1000, 1000))

        val mappedRect = NocaVisualGrounder.mapCropRectNormToScreenNorm(mapping, 250, 500, 750, 1000)
        assertEquals(listOf(300, 400, 500, 500, 400, 450), mappedRect.toList())

        // Tall narrow strip height capped cleanly at 1080
        val (outW, outH) = NocaVisualGrounder.computeOutputDimensions(100, 400, requestedOutputWidth = 720)
        assertEquals(1080, outH)
        assertEquals(270, outW)
    }

    @Test
    fun nocaObservationLedger_catchesCrossAppSameAppPopupAndVisualDrift() {
        val baseGrid = ByteArray(SkydiveFrameGrid.GRID_SIZE) { 40 }
        val slightAnimGrid = baseGrid.copyOf().also { for (i in 0 until 8) it[i] = 120 }
        val majorPopupGrid = baseGrid.copyOf().also { for (i in 0 until 24) it[i] = 180.toByte() }
        val obs = NocaObservationLedger.Observation(
            stateId = "s10",
            displayId = 2,
            pkg = "com.taobao.taobao",
            windowSig = "12|com.taobao.taobao|Main|8|1",
            structureSig = "Button:search:btn:1:1:3:2:truefalsefalsefalse|List:feed:scroll:2:5:30:60:falsefalsetruefalse",
            frameHash = 100L,
            lumaGrid = baseGrid,
            width = 720,
            height = 1600,
            capturedAtMs = 1000L,
        )

        // Slight carousel/video motion stays fresh
        assertTrue(
            NocaObservationLedger.evaluateFreshness(
                expected = obs,
                latestStateId = "s10",
                expectedStateId = "s10",
                livePkg = "com.taobao.taobao",
                liveWindowSig = "12|com.taobao.taobao|Main|8|1",
                liveLumaGrid = slightAnimGrid,
            ).fresh,
        )

        // Same-app modal/popup window change is caught immediately!
        val popupVerdict = NocaObservationLedger.evaluateFreshness(
            expected = obs,
            latestStateId = "s10",
            livePkg = "com.taobao.taobao",
            liveWindowSig = "19|com.taobao.taobao|CouponDialog|3|2",
            liveLumaGrid = slightAnimGrid,
        )
        assertFalse(popupVerdict.fresh)
        assertTrue(popupVerdict.reason.contains("same-app window/overlay changed"))

        // Full-screen video motion under a stable native UI structure must stay fresh.
        val driftVerdict = NocaObservationLedger.evaluateFreshness(
            expected = obs,
            latestStateId = "s10",
            expectedStateId = "s10",
            livePkg = "com.taobao.taobao",
            liveWindowSig = "12|com.taobao.taobao|Main|8|1",
            liveStructureSig = obs.structureSig,
            liveLumaGrid = majorPopupGrid,
        )
        assertTrue(driftVerdict.fresh)

        // Element-id actions also pin the prior UI tree even without an explicit state_id.
        val elementBoundReplacementVerdict = NocaObservationLedger.evaluateFreshness(
            expected = obs,
            livePkg = "com.taobao.taobao",
            liveWindowSig = "12|com.taobao.taobao|Main|8|1",
            liveStructureSig = "Dialog:coupon:btn:1:1:3:2:truefalsefalsefalse|List:feed:scroll:2:5:30:60:falsefalsetruefalse",
            liveLumaGrid = majorPopupGrid,
            driftThresholdCells = NocaObservationLedger.STALE_EXPLICIT_DRIFT_CELLS,
        )
        assertFalse(elementBoundReplacementVerdict.fresh)
        assertTrue(elementBoundReplacementVerdict.reason.contains("structure and visuals changed"))

        val replacedPageVerdict = NocaObservationLedger.evaluateFreshness(
            expected = obs,
            latestStateId = "s10",
            expectedStateId = "s10",
            livePkg = "com.taobao.taobao",
            liveWindowSig = "12|com.taobao.taobao|Main|8|1",
            liveStructureSig = "Dialog:coupon:btn:1:1:3:2:truefalsefalsefalse|List:feed:scroll:2:5:30:60:falsefalsetruefalse",
            liveLumaGrid = majorPopupGrid,
        )
        assertFalse(replacedPageVerdict.fresh)
        assertTrue(replacedPageVerdict.reason.contains("structure and visuals changed"))

        // Superseded state_id rejected cleanly
        assertFalse(
            NocaObservationLedger.evaluateFreshness(
                expected = obs,
                latestStateId = "s11",
                expectedStateId = "s10",
                livePkg = "com.taobao.taobao",
            ).fresh,
        )
    }

    @Test
    fun nocaStepExpectation_evaluatesRegionChangedSemanticAssertionsAndPreValidatesBatches() {
        val before = ByteArray(SkydiveFrameGrid.GRID_SIZE) { 20 }
        val afterTopChanged = before.copyOf().also {
            it[0] = 160.toByte()
            it[1] = 160.toByte()
        }
        assertTrue(SkydiveFrameGrid.regionGridDiff(before, afterTopChanged, 0, 0, 500, 200) >= 2)
        assertEquals(0, SkydiveFrameGrid.regionGridDiff(before, afterTopChanged, 500, 600, 1000, 1000))

        val specObj = kotlinx.serialization.json.buildJsonObject {
            put("changed", JsonPrimitive(true))
            put("region_changed", kotlinx.serialization.json.buildJsonObject {
                put("nx1", JsonPrimitive(0))
                put("ny1", JsonPrimitive(0))
                put("nx2", JsonPrimitive(500))
                put("ny2", JsonPrimitive(200))
            })
            put("text", JsonPrimitive("搜索结果"))
            put("gone", JsonPrimitive("跳过广告"))
            put("pkg", JsonPrimitive("com.taobao.taobao"))
        }
        val spec = NocaStepExpectation.parse(specObj)
        assertNotNull(spec)
        val okItems = listOf(uiItem(1, role = "txt", label = "全部搜索结果", nl = 50, nt = 120, nr = 400, nb = 180))
        val pass = NocaStepExpectation.evaluate(spec!!, changed = true, beforeGrid = before, afterGrid = afterTopChanged, pkg = "com.taobao.taobao", items = okItems)
        assertTrue(pass.passed)
        assertEquals("EXPECT_OK", pass.detail)

        val stillAdItems = listOf(uiItem(1, role = "btn", label = "跳过广告", nl = 800, nt = 40, nr = 960, nb = 90))
        val fail = NocaStepExpectation.evaluate(spec, changed = true, beforeGrid = before, afterGrid = before, pkg = "com.taobao.taobao", items = stillAdItems)
        assertFalse(fail.passed)
        assertTrue(fail.detail.contains("EXPECT_FAILED"))
        assertTrue(fail.detail.contains("region_changed"))
        assertTrue(fail.detail.contains("搜索结果"))
        assertTrue(fail.detail.contains("跳过广告"))

        // Pre-dispatch batch validator rejects malformed step 2 before step 1 ever runs
        val badBatch = JsonArray(
            listOf(
                kotlinx.serialization.json.buildJsonObject {
                    put("op", JsonPrimitive("open_app"))
                    put("app", JsonPrimitive("淘宝"))
                },
                kotlinx.serialization.json.buildJsonObject {
                    put("op", JsonPrimitive("tap"))
                },
            ),
        )
        val err = NocaStepExpectation.validateBatchSteps(badBatch, SkydiveVirtualCore.ALLOWED_BATCH_OPS)
        assertNotNull(err)
        assertTrue(err!!.contains("step 2"))
    }

    @Test
    fun nocaHistoryCompactor_preservesMilestonesAndEmitsEarlierLedgerInPrompt() {
        val longHistory = listOf(
            "step 1: open_app(淘宝) -> ok",
            "step 2: click(880,90) -> skipped stale click (same-app popup)",
            "step 3: type_text(降噪耳机) -> ok",
            "step 4: click(500,320) -> ok",
            "step 5: scroll(500,500) -> ok",
            "step 6: click(420,480) -> ok",
            "step 7: scroll(500,500) -> ok",
            "step 8: click(300,600) -> ok",
            "step 9: click(700,900) -> ok",
        )
        val (ledger, recent) = NocaHistoryCompactor.compact(longHistory, recentKeep = 6)
        assertEquals(6, recent.size)
        assertTrue(ledger.contains("steps 1..3"))
        assertTrue(ledger.contains("opened=淘宝"))
        assertTrue(ledger.contains("typed=降噪耳机"))
        assertTrue(ledger.contains("skipped stale"))

        val snap = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 720, 1600, emptyList(), hasWebView = false, keyboardVisible = false)
        val prompt = SolUniversalSkydiveEngine.buildUserPrompt("找最便宜的耳机", snap, longHistory, 10, 22, false)
        assertTrue(prompt.contains("EARLIER_LEDGER:"))
        assertTrue(prompt.contains("opened=淘宝"))
        assertTrue(prompt.contains("step 9:"))

        // Structured tree includes state=s12 when supplied
        val treeWithState = SkydiveVirtualCore.formatStructuredTree("com.demo", 720, 1600, emptyList(), stateId = "s12")
        assertTrue(treeWithState.contains("state=s12"))
    }

    @Test
    fun solTapSnap_snapsNearMissesToClickableCenterAndLeavesHitsAndFarPointsUntouched() {
        val boxes = listOf(
            SolTapSnap.Box(100, 200, 220, 280),
            SolTapSnap.Box(400, 200, 520, 280),
        )
        // Already inside button -> keep exact point (null)
        assertNull(SolTapSnap.snap(150, 240, boxes, radius = 40))
        // Barely missed left edge by 18px -> snap cleanly to center (160, 240)
        assertEquals(160 to 240, SolTapSnap.snap(82, 240, boxes, radius = 40))
        // Far away in open canvas -> do not guess (null)
        assertNull(SolTapSnap.snap(310, 600, boxes, radius = 40))
    }

    @Test
    fun solTapSnap_prefersSmallestClickableLeaf() {
        val wrapper = SolTapSnap.Box(80, 180, 360, 300)
        val leaf = SolTapSnap.Box(100, 200, 180, 280)
        val sibling = SolTapSnap.Box(260, 200, 340, 280)
        assertEquals(listOf(leaf, sibling), SolTapSnap.preferLeafBoxes(listOf(wrapper, leaf, sibling)))
        assertEquals(listOf(leaf), SolTapSnap.preferLeafBoxes(listOf(wrapper, leaf)))
        assertNull(SolTapSnap.snap(140, 240, SolTapSnap.preferLeafBoxes(listOf(wrapper, leaf)), radius = 48))
    }

    @Test
    fun solAntiFlingSwipe_deceleratesMonotonicallyTowardEndpoint() {
        val path = SolAntiFlingSwipe.buildDeceleratedPathNorm(500, 760, 500, 280, segments = 8)
        assertTrue(path.size >= 5)
        assertEquals(500 to 760, path.first())
        assertEquals(500 to 280, path.last())
        // First step covers significantly more distance than final decelerating step
        val firstStep = kotlin.math.abs(path[1].second - path[0].second)
        val lastStep = kotlin.math.abs(path.last().second - path[path.size - 2].second)
        assertTrue("Expected ease-out deceleration ($firstStep > $lastStep)", firstStep > lastStep)
        assertTrue(SolAntiFlingSwipe.computeDurationMs(500, 760, 500, 280) >= 280L)
    }

    @Test
    fun zeroReactionEscalationDoesNotRepeatChangedOrPopupSwipe() {
        assertTrue(SkydiveVirtualCore.shouldEscalateZeroReaction(false, 0, 100L, 100L, false))
        assertTrue(SkydiveVirtualCore.shouldEscalateZeroReaction(false, 0, 0L, 0L, false))
        assertFalse(SkydiveVirtualCore.shouldEscalateZeroReaction(true, 0, 100L, 100L, false))
        assertFalse(SkydiveVirtualCore.shouldEscalateZeroReaction(false, 1, 100L, 100L, false))
        assertFalse(SkydiveVirtualCore.shouldEscalateZeroReaction(false, 0, 100L, 100L, true))
    }

    @Test
    fun shellSwipeCommand_mapsNormalizedCoordinatesAndRejectsDisplayZero() {
        assertNull(SkydiveVirtualCore.shellSwipeCommand(0, 1080, 1920, 100, 800, 900, 200, 180L))
        assertEquals(
            "/system/bin/input -d 7 swipe 108 1537 972 384 180",
            SkydiveVirtualCore.shellSwipeCommand(7, 1080, 1920, 100, 800, 900, 200, 180L),
        )
    }

    @Test
    fun enteredTextReadback_requiresExactNormalizedText() {
        assertTrue(SkydiveVirtualCore.matchesEnteredText("耳机", "耳机"))
        assertTrue(SkydiveVirtualCore.matchesEnteredText("a\u00A0b", "a b"))
        assertFalse(SkydiveVirtualCore.matchesEnteredText("耳机x", "耳机"))
        assertFalse(SkydiveVirtualCore.matchesEnteredText(null, "耳机"))
    }

    @Test
    fun accessibilityClickLeafSelection_prefersSmallestUnambiguousTarget() {
        fun candidate(
            box: SolTapSnap.Box,
            className: String = "android.widget.Button",
            longClickable: Boolean = false,
        ) =
            SkydiveVirtualCore.AccessibilityClickCandidate(
                bounds = box,
                className = className,
                clickable = true,
                longClickable = longClickable,
                checkable = false,
                enabled = true,
                visible = true,
            )

        val wrapper = candidate(SolTapSnap.Box(0, 0, 500, 500), "android.view.ViewGroup")
        val leaf = candidate(SolTapSnap.Box(100, 100, 220, 180))
        val sibling = candidate(SolTapSnap.Box(300, 100, 420, 180))
        assertEquals(1, SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(wrapper, leaf, sibling), 140, 120, 300_000L))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(leaf, candidate(leaf.bounds)), 140, 120, 300_000L))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(wrapper), 140, 120, 200_000L))
        val longOnly = candidate(leaf.bounds, longClickable = true).copy(clickable = false)
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(longOnly), 140, 120, 300_000L))
        assertEquals(0, SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(longOnly), 140, 120, 300_000L, longPress = true))
    }

    @Test
    fun accessibilityClickLeafSelection_rejectsUnsafeOrUnavailableNodes() {
        val safe = SkydiveVirtualCore.AccessibilityClickCandidate(
            bounds = SolTapSnap.Box(10, 10, 100, 80),
            className = "android.widget.Button",
            clickable = true,
            longClickable = false,
            checkable = false,
            enabled = true,
            visible = true,
        )
        val sparseSurfaces = listOf(
            "android.webkit.WebView",
            "android.view.SurfaceView",
            "android.view.TextureView",
            "io.flutter.embedding.android.FlutterView",
            "androidx.compose.ui.platform.AndroidComposeView",
            "android.graphics.Canvas",
            "com.unity3d.player.UnityPlayer",
        )
        sparseSurfaces.forEach { className ->
            assertNull(
                className,
                SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(
                    listOf(safe.copy(className = className)), 20, 20, 100_000L,
                ),
            )
        }
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(safe.copy(enabled = false)), 20, 20, 100_000L))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(safe.copy(visible = false)), 20, 20, 100_000L))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(listOf(safe.copy(clickable = false)), 20, 20, 100_000L))
    }

    @Test
    fun universalSkydiveEngine_screenAwareReflexResolvesSafeTapsAndSearchWhileBlockingPayments() {
        val snap = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.taobao.taobao",
            screenWidth = 720,
            screenHeight = 1600,
            elements = listOf(
                SolSpatialScreenMap.SpatialElement("1", "搜索商品", "edit", 420, 90, 100, 60, 740, 120, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("2", "跳过广告", "btn", 880, 90, 810, 60, 950, 120, clickable = true, editable = false, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("3", "确认支付", "btn", 500, 900, 300, 860, 700, 940, clickable = true, editable = false, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
            ),
            hasWebView = false,
            keyboardVisible = false,
        )
        // Instant zero-LLM visible button tap
        val skip = SolUniversalSkydiveEngine.matchScreenAwareReflex("帮我点跳过", snap)
        assertNotNull(skip)
        assertEquals("click", skip!!.action.type)
        assertEquals(880, skip.action.x)
        assertEquals(90, skip.action.y)

        // Instant zero-LLM search injection + auto-submit
        val search = SolUniversalSkydiveEngine.matchScreenAwareReflex("搜索蓝牙耳机", snap)
        assertNotNull(search)
        assertEquals("type_text", search!!.action.type)
        assertEquals("蓝牙耳机", search.action.text)
        assertTrue(search.action.submit)
        assertEquals(420, search.action.x)

        val ambiguousForm = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.login",
            screenWidth = 720,
            screenHeight = 1600,
            elements = listOf(
                SolSpatialScreenMap.SpatialElement("user", "用户名", "edit", 400, 300, 200, 260, 600, 340, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("email", "邮箱", "edit", 400, 400, 200, 360, 600, 440, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("password", "密码", "pwd", 400, 500, 200, 460, 600, 540, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
            ),
            hasWebView = false,
            keyboardVisible = false,
        )
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("输入你好", ambiguousForm))

        val focusedForm = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.login",
            screenWidth = 720,
            screenHeight = 1600,
            elements = listOf(
                SolSpatialScreenMap.SpatialElement("user", "用户名", "edit", 400, 300, 200, 260, 600, 340, clickable = true, editable = true, scrollable = false, checked = null, focused = true, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("email", "邮箱", "edit", 400, 400, 200, 360, 600, 440, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("password", "密码", "pwd", 400, 500, 200, 460, 600, 540, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
            ),
            hasWebView = false,
            keyboardVisible = true,
        )
        val focusedInput = SolUniversalSkydiveEngine.matchScreenAwareReflex("输入你好", focusedForm)
        assertNotNull(focusedInput)
        assertEquals(300, focusedInput!!.action.y)

        val passwordFocused = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.login",
            screenWidth = 720,
            screenHeight = 1600,
            elements = listOf(
                SolSpatialScreenMap.SpatialElement("user", "用户名", "edit", 400, 300, 200, 260, 600, 340, clickable = true, editable = true, scrollable = false, checked = null, focused = false, source = SolSpatialScreenMap.Source.UI_TREE),
                SolSpatialScreenMap.SpatialElement("password", "密码", "pwd", 400, 400, 200, 360, 600, 440, clickable = true, editable = true, scrollable = false, checked = null, focused = true, source = SolSpatialScreenMap.Source.UI_TREE),
            ),
            hasWebView = false,
            keyboardVisible = true,
        )
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("输入你好", passwordFocused))

        // Payment / sensitive targets MUST NOT fire local reflex
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("点确认支付", snap))

        // Zoom action & 6-step batch parse cleanly in Universal Skydive
        val zoomDecision = SolUniversalSkydiveEngine.parseDecision(
            """{"say":"","label":"放大价格","ink":null,"action":{"type":"zoom","x":120,"y":300,"to_x":520,"to_y":540}}""",
        )
        assertNotNull(zoomDecision)
        assertEquals("zoom", zoomDecision!!.action.type)
        assertEquals(120, zoomDecision.action.x)
        assertEquals(520, zoomDecision.action.toX)
    }
}
