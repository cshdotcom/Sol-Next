/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class SkydiveVirtualCoreTest {

    @Test fun expiredScreenOrNewObservationCannotGrantSecondInput() {
        val guard = SkydiveVirtualCore.SingleOrderGuard()
        val feed = VirtualScreenFeed()
        val owner = Triple(Any(), "thread", "model")
        val ticket = feed.open(owner, 100, 9, operation = true)
        assertFalse(guard.blocked(owner, "turn", "open_app"))
        assertTrue(guard.claim(owner, "turn"))
        feed.finish(ticket, 200)
        assertFalse(feed.valid(ticket, 16_000))
        assertNotEquals(ticket, feed.open(owner, 16_001, 10))
        assertFalse(guard.blocked(owner, "turn", "read_screen"))
        feed.clear()
        val modelChange = owner.copy(third = "other")
        VirtualScreenFeed().open(modelChange, 17_000, 1)
        for (op in SkydiveScreenGuard.guardedOps + listOf("open_app", "open_url", "run_sequence",
            "do_steps", "collect", "moba_training", "future_input")) {
            assertTrue(op, guard.blocked(modelChange, "turn", op))
        }
        assertFalse(guard.claim(modelChange, "turn"))
    }

    @Test fun countedBatchesRequireTheExactNextReceiptAndRejectReplay() {
        val guard = SkydiveVirtualCore.SingleOrderGuard()
        val owner = Triple(Any(), "t", "firstModel")
        assertTrue(guard.sequenceAllowed(owner, "A", false, "s1", "s1"))
        assertFalse(guard.sequenceAllowed(owner, "A", true, "s1", "s1"))
        assertTrue(guard.claim(owner, "A"))
        assertFalse(guard.sequenceAllowed(owner, "A", false, null, "s1"))
        assertFalse(guard.sequenceAllowed(owner, "A", true, "s2", "s1"))
        assertFalse(guard.sequenceAllowed(owner, "A", true, "s2", ""))
        assertTrue(guard.sequenceAllowed(owner, "A", true, "s2", "s2"))
        assertFalse(guard.sequenceAllowed(owner, "A", true, "s3", "s2"))
        assertFalse(guard.sequenceAllowed(owner.copy(third = "other"), "A", false, null, "s2"))
        assertFalse(guard.sequenceAllowed(owner, "B", true, "s2", "s2"))
        assertTrue(guard.sequenceAllowed(owner, "B", false, null, "s2"))
    }

    @Test fun newOrdersAndOtherThreadsAreIndependentWithoutRearmingAnOlderOrder() {
        val guard = SkydiveVirtualCore.SingleOrderGuard()
        val owner = Triple(Any(), "thread", "model")
        assertFalse(guard.claim(owner, null))
        assertFalse(guard.claim(owner, " "))
        assertTrue(guard.claim(owner, "first"))
        // A cancellation immediately after dispatch must not permit a retry.
        assertFalse(guard.claim(owner, "first"))
        assertTrue(guard.claim(owner.copy(second = "parallel"), "first"))
        assertTrue(guard.claim(owner.copy(first = Any()), "first"))
        for (i in 0..128) {
            assertFalse(guard.blocked(owner, "next-$i", "tap"))
            assertTrue(guard.claim(owner, "next-$i"))
        }
        assertTrue(guard.blocked(owner, "first", "open_app"))
        assertFalse(guard.claim(owner, "first"))
        for (read in listOf("read_screen", "list_apps", "screenshot", "zoom", "find", "wait_for", "annotate_screen")) {
            assertFalse(guard.blocked(owner, "first", read))
        }
        assertFalse(guard.blocked(owner, "new", "tap"))
    }

    @Test
    fun sampleRgbaBufferHandlesAdrenoMaliRowPaddingAndDetectsDiffs() {
        val w = 32
        val h = 32
        val pixelStride = 4
        val rowStride = w * pixelStride + 32 // padded GPU stride (e.g. Adreno 64-byte alignment)
        val bufA = ByteBuffer.allocate(rowStride * h)
        val bufB = ByteBuffer.allocate(rowStride * h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = y * rowStride + x * pixelStride
                bufA.put(off, 40.toByte())
                bufA.put(off + 1, 40.toByte())
                bufA.put(off + 2, 40.toByte())
                bufA.put(off + 3, 255.toByte())

                // Make top half bright on bufB
                val v = if (y < h / 2) 220 else 40
                bufB.put(off, v.toByte())
                bufB.put(off + 1, v.toByte())
                bufB.put(off + 2, v.toByte())
                bufB.put(off + 3, 255.toByte())
            }
        }

        val gridA = ByteArray(SkydiveFrameGrid.GRID_SIZE)
        val gridB = ByteArray(SkydiveFrameGrid.GRID_SIZE)
        assertTrue(SkydiveFrameGrid.sampleRgbaBuffer(bufA, w, h, rowStride, pixelStride, gridA))
        assertTrue(SkydiveFrameGrid.sampleRgbaBuffer(bufB, w, h, rowStride, pixelStride, gridB))

        val hashA = SkydiveFrameGrid.hashGrid(gridA)
        val hashB = SkydiveFrameGrid.hashGrid(gridB)
        assertNotEquals(0L, hashA)
        assertNotEquals(hashA, hashB)
        assertEquals(32, SkydiveFrameGrid.gridDiff(gridA, gridB))
    }

    @Test
    fun awaitSettleIgnoresSingleCellRippleAndDetectsRealUiChange() = runTest {
        val baseGrid = ByteArray(SkydiveFrameGrid.GRID_SIZE) { 50.toByte() }
        val baseHash = SkydiveFrameGrid.hashGrid(baseGrid)

        // Single-cell transient touch ripple (< MIN_CHANGED_CELLS = 2)
        val rippleGrid = baseGrid.copyOf().also { it[10] = 120.toByte() }
        val rippleHash = SkydiveFrameGrid.hashGrid(rippleGrid)
        assertEquals(1, SkydiveFrameGrid.gridDiff(baseGrid, rippleGrid))

        var curHash = rippleHash
        var curGrid: ByteArray? = rippleGrid
        var clock = 0L
        val seq = MutableStateFlow(1L)

        // Ripple only -> must NOT report changed=true
        val rippleResult = SkydiveFrameGrid.awaitSettle(
            beforeHash = baseHash,
            beforeGrid = baseGrid,
            minWaitMs = 30L,
            quietWindowMs = 70L,
            maxWaitMs = 350L,
            frameSequence = seq,
            snapshotProvider = {
                clock += 25L
                curHash to curGrid
            },
            nowMs = { clock },
        )
        assertFalse(rippleResult.changed)
        assertTrue(rippleResult.settled)

        // Real multi-cell UI transition -> must settle cleanly with changed=true
        val nextGrid = baseGrid.copyOf().also {
            it[0] = 200.toByte()
            it[1] = 200.toByte()
            it[2] = 200.toByte()
            it[3] = 200.toByte()
        }
        val nextHash = SkydiveFrameGrid.hashGrid(nextGrid)
        curHash = nextHash
        curGrid = nextGrid
        clock = 0L
        val updater = launch {
            seq.value = 2L
        }
        val changeResult = SkydiveFrameGrid.awaitSettle(
            beforeHash = baseHash,
            beforeGrid = baseGrid,
            minWaitMs = 30L,
            quietWindowMs = 70L,
            maxWaitMs = 550L,
            frameSequence = seq,
            snapshotProvider = {
                clock += 20L
                curHash to curGrid
            },
            nowMs = { clock },
        )
        updater.join()
        assertTrue(changeResult.changed)
        assertTrue(changeResult.settled)
        assertEquals(4, changeResult.diffCells)
        assertEquals(nextHash, changeResult.finalHash)
    }

    @Test
    fun skydiveTapPacketPreservesMidpointMoveAnd58msDwell() {
        val packet = CliSingleInput.tapPacket(rotation = 0, width = 1080, height = 2400, x = 540, y = 1200, durationMs = 58L)
        assertNotNull(packet)
        val plan = requireNotNull(SolTouchTimeline.decode(requireNotNull(packet)))
        val events = mutableListOf<SolTouchTimeline.Kind>()
        var elapsed = 0L
        val ok = SolTouchTimeline.play(plan, { elapsed }, { elapsed += it }, { true }) {
            events += it.kind
            true
        }
        assertTrue(ok)
        assertEquals(listOf(SolTouchTimeline.Kind.DOWN, SolTouchTimeline.Kind.MOVE, SolTouchTimeline.Kind.UP), events)
        assertEquals(58L, elapsed)
    }

    @Test
    fun mcpListsSkydiveToolAndReturnsTextPlusSetOfMarkImageBlock() {
        val tools = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }
        val skydiveTool = tools.firstOrNull { it["name"]?.jsonPrimitive?.content == SkydiveVirtualCore.TOOL_NAME }
        assertNotNull("sol_vscreen_skydive must be registered in MCP tools list", skydiveTool)

        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        val req = """{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"sol_vscreen_skydive","arguments":{"op":"screenshot"}}}"""
        val respRaw = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(
            bodyText = req,
            json = json,
            webModel = "deepseek-flash",
            skydiveExecutor = {
                SkydiveVirtualCore.ToolResult(
                    ok = true,
                    text = "Screenshot (SoM=true)",
                    imageBase64Jpeg = "/9j/4AAQSkZJRg==",
                )
            },
            toolExecutor = { _, _, _, _ -> error("should dispatch to skydiveExecutor") },
        )
        assertNotNull(respRaw)
        val content = json.parseToJsonElement(requireNotNull(respRaw))
            .jsonObject.getValue("result")
            .jsonObject.getValue("content")
            .jsonArray
        assertEquals(2, content.size)
        assertEquals("text", content[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("image", content[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("image/jpeg", content[1].jsonObject["mimeType"]?.jsonPrimitive?.content)
        assertEquals("/9j/4AAQSkZJRg==", content[1].jsonObject["data"]?.jsonPrimitive?.content)
    }

    @Test
    fun fastAppAliasAndGoalExtractionHandleCommonChineseGoals() {
        assertEquals("com.tencent.mm", SkydiveVirtualCore.lookupFastAppAlias("微信"))
        assertEquals("com.taobao.taobao", SkydiveVirtualCore.lookupFastAppAlias("淘宝"))
        assertEquals("com.autonavi.minimap", SkydiveVirtualCore.lookupFastAppAlias("高德地图"))
        assertEquals("微信", SkydiveVirtualCore.extractTargetAppFromGoal("打开微信玩一把斗地主"))
        assertEquals("微信", SkydiveVirtualCore.extractTargetAppFromGoal("打开微信玩一把欢乐斗地主"))
        assertEquals("淘宝", SkydiveVirtualCore.extractTargetAppFromGoal("帮我在淘宝搜索5090显卡"))
        assertEquals("高德地图", SkydiveVirtualCore.extractTargetAppFromGoal("用高德地图导航去首都机场"))
        assertEquals("企业微信", SkydiveVirtualCore.extractTargetAppFromGoal("打开企业微信看看消息"))
        assertEquals("美团", SkydiveVirtualCore.extractTargetAppFromGoal("打开美团外卖点咖啡".replace("美团外卖", "美团")))
        assertEquals("美团外卖", SkydiveVirtualCore.extractTargetAppFromGoal("打开美团外卖点咖啡"))
    }

    @Test
    fun hotelAliasesResolveHotelGroupsAndInternationalBookingApps() {
        assertEquals("com.htinns", SkydiveVirtualCore.lookupFastAppAlias("华住会"))
        assertEquals("com.atour.life", SkydiveVirtualCore.lookupFastAppAlias("亚朵"))
        assertEquals("com.plateno.botaoota", SkydiveVirtualCore.lookupFastAppAlias("锦江荟"))
        assertEquals("com.airbnb.android", SkydiveVirtualCore.lookupFastAppAlias("爱彼迎"))
        assertEquals("com.airbnb.android", SkydiveVirtualCore.lookupFastAppAlias("Airbnb"))
        assertEquals("com.booking", SkydiveVirtualCore.lookupFastAppAlias("Booking.com"))
        assertEquals("com.expedia.bookings", SkydiveVirtualCore.lookupFastAppAlias("Expedia"))
        assertEquals("com.marriott.mrt", SkydiveVirtualCore.lookupFastAppAlias("万豪"))
        assertEquals("com.hilton.android.hhonors", SkydiveVirtualCore.lookupFastAppAlias("希尔顿"))
        assertEquals("com.ihg.apps.android", SkydiveVirtualCore.lookupFastAppAlias("IHG"))
    }

    @Test
    fun hotelGoalExtractionChoosesFirstPositivePlatformAndSkipsExcludedApps() {
        assertEquals("华住会", SkydiveVirtualCore.extractTargetAppFromGoal("只查华住会，不要用美团"))
        assertEquals("华住会", SkydiveVirtualCore.extractTargetAppFromGoal("用华住会和携程给全季酒店比价"))
        assertEquals("亚朵", SkydiveVirtualCore.extractTargetAppFromGoal("在亚朵和美团比价"))
        assertEquals("携程", SkydiveVirtualCore.extractTargetAppFromGoal("不要用美团，改用携程查酒店"))
        assertEquals("美团", SkydiveVirtualCore.extractTargetAppFromGoal("用美团查酒店，不要打开携程"))
    }

    @Test
    fun hotelNameBeforeTheRequestedPlatformDoesNotLaunchTheBrandApp() {
        assertEquals("携程", SkydiveVirtualCore.extractTargetAppFromGoal("北京王府井希尔顿酒店，用携程查房价"))
        assertEquals("飞猪", SkydiveVirtualCore.extractTargetAppFromGoal("想住在万豪酒店，在飞猪查一下"))
        assertEquals("booking.com", SkydiveVirtualCore.extractTargetAppFromGoal("去亚朵酒店，打开Booking.com比价"))
        assertEquals("希尔顿", SkydiveVirtualCore.extractTargetAppFromGoal("用希尔顿和携程查王府井酒店"))
        assertEquals("携程", SkydiveVirtualCore.extractTargetAppFromGoal("先打开携程，再打开希尔顿"))
    }

    @Test
    fun exclusionSpansAListOfAppsButStopsAtAnExplicitRequest() {
        assertEquals("飞猪", SkydiveVirtualCore.extractTargetAppFromGoal("不要用美团和携程，改用飞猪查酒店"))
        assertEquals("携程", SkydiveVirtualCore.extractTargetAppFromGoal("排除亚朵酒店、Booking.com和去哪儿，查携程"))
        assertEquals("expedia", SkydiveVirtualCore.extractTargetAppFromGoal("Don't use Booking.com or Airbnb, use Expedia"))
        assertNull(SkydiveVirtualCore.extractTargetAppFromGoal("不要打开美团和携程"))
        assertNull(SkydiveVirtualCore.extractTargetAppFromGoal("排除去哪儿和企业微信"))
    }

    @Test
    fun hotelAppDiscoveryFindsOtasAndHotelGroupsWithoutUnrelatedTravelApps() {
        val apps = listOf(
            "com.MobileTicket" to "铁路12306",
            "com.tencent.mm" to "微信",
            "ctrip.android.view" to "携程旅行",
            "com.Qunar" to "去哪儿旅行",
            "com.tongcheng.android" to "同程旅行",
            "com.taobao.trip" to "飞猪旅行",
            "com.htinns" to "华住会",
            "com.atour.life" to "亚朵酒店",
            "com.plateno.botaoota" to "锦江荟",
            "com.sankuai.meituan" to "美团",
            "com.booking" to "Booking.com",
            "com.airbnb.android" to "Airbnb",
            "com.expedia.bookings" to "Expedia",
            "com.autonavi.minimap" to "高德地图",
        )

        val matched = SkydiveVirtualCore.filterInstalledApps(apps, "酒店比价", limit = 30)

        assertEquals(
            listOf(
                "ctrip.android.view", "com.Qunar", "com.tongcheng.android", "com.taobao.trip",
                "com.htinns", "com.atour.life", "com.plateno.botaoota", "com.sankuai.meituan",
                "com.booking", "com.airbnb.android", "com.expedia.bookings",
            ),
            matched.map { it.first },
        )
        assertTrue(matched.none { it.first == "com.MobileTicket" || it.first == "com.tencent.mm" })
    }

    @Test
    fun eagerizePhoneBridgeToolsRemovesDeferLoadingOnlyFromSolBridge() {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        val req = json.parseToJsonElement(
            """
            {
              "model": "gpt-6.3-astra",
              "tools": [
                {
                  "type": "namespace",
                  "name": "mcp__sol_bridge",
                  "defer_loading": true,
                  "tools": [
                    {"type": "function", "name": "sol_vscreen_skydive", "defer_loading": true},
                    {"type": "function", "name": "sol_vscreen_exec", "defer_loading": true}
                  ]
                },
                {
                  "type": "namespace",
                  "name": "mcp__other_server",
                  "defer_loading": true,
                  "tools": [
                    {"type": "function", "name": "other_tool", "defer_loading": true}
                  ]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val out = SolEmbeddedAgentRuntime.eagerizePhoneBridgeTools(req)
        val tools = out.getValue("tools").jsonArray
        val bridge = tools[0].jsonObject
        assertFalse("mcp__sol_bridge namespace must not be deferred", "defer_loading" in bridge)
        val bridgeTools = bridge.getValue("tools").jsonArray
        assertTrue(bridgeTools.all { "defer_loading" !in it.jsonObject })
        // Non-bridge MCP server keeps deferred loading untouched
        val other = tools[1].jsonObject
        assertTrue("defer_loading" in other)
        assertTrue("defer_loading" in other.getValue("tools").jsonArray[0].jsonObject)
    }

    @Test
    fun vscreenExecFastRouteReturnsTextAndImageAndResolvesSkydiveShortName() {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        val req = """{"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"sol_vscreen_exec","arguments":{"goal":"打开微信玩一把斗地主","request_id":"wechat_ddz_one"}}}"""
        val respRaw = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(
            bodyText = req,
            json = json,
            webModel = "gpt-6.3-astra",
            vscreenExecFast = {
                SkydiveVirtualCore.ToolResult(
                    ok = true,
                    text = "Goal=\"打开微信玩一把斗地主\" | Already open: 微信 (com.tencent.mm)",
                    imageBase64Jpeg = "/9j/4AAQSkZJRg==",
                )
            },
            toolExecutor = { _, _, _, _ -> error("must not fall back to MobileRunJournal lockout when fast-path succeeds") },
        )
        assertNotNull(respRaw)
        val result = json.parseToJsonElement(requireNotNull(respRaw)).jsonObject.getValue("result").jsonObject
        assertEquals(false, result["isError"]?.jsonPrimitive?.content?.toBoolean())
        val content = result.getValue("content").jsonArray
        assertEquals(2, content.size)
        assertTrue(content[0].jsonObject["text"]!!.jsonPrimitive.content.contains("com.tencent.mm"))
        assertEquals("image/jpeg", content[1].jsonObject["mimeType"]?.jsonPrimitive?.content)

        // Chat Completions short-name resolution includes sol_vscreen_skydive
        val catalogReq = json.parseToJsonElement(
            """{"tools":[{"type":"namespace","name":"mcp__sol_bridge","tools":[{"type":"function","name":"sol_vscreen_skydive"}]}]}""",
        ).jsonObject
        val catalog = SolEmbeddedAgentRuntime.toolCatalog(catalogReq)
        val resolved = SolEmbeddedAgentRuntime.resolveWireTool(catalog, SkydiveVirtualCore.TOOL_NAME)
        assertNotNull(resolved)
        assertEquals("mcp__sol_bridge", resolved?.group)
        assertEquals(SkydiveVirtualCore.TOOL_NAME, resolved?.name)
    }
}
