package ai.sol.next.core.agent

import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.TravelWorkflow
import ai.sol.next.core.graph.ItineraryPlan
import ai.sol.next.core.graph.TravelLeg
import java.time.LocalDate
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SolTaskModePerfectionTest {

    @Test fun cliChecksReachTheVeryFirstRequestWithoutAPlanningRound() = runBlocking {
        val server = MockWebServer()
        repeat(4) { server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            sseToolCalls(Triple("end$it", "task_finish", """{"status":"need_user","summary":"请确认筛选条件。"}""")))) }
        server.start()
        val file = File.createTempFile("sol-cli-plan-", ".json")
        try {
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key")
            val driver = object : OsDriverPort {
                override fun isConnected() = true
                override fun isBackgroundDisplayActive() = true
                override fun currentForegroundPackage() = "demo.calendar"
                override fun readUiGraphSummary() = "活动"
                override suspend fun tap(xNorm: Int, yNorm: Int): String = error("unexpected tap")
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = error("unexpected swipe")
                override suspend fun globalAction(action: String): String = error("unexpected global action")
                override suspend fun openApp(query: String): String = error("unexpected launch")
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean) =
                    UiSnapshot(1, 7, pkg = currentForegroundPackage(), elements = listOf(
                        UiElement(1, "text", "活动", bounds = UiBounds(10, 50, 850, 120))))
            }
            val agent = SolGroundedAgent(mesh, RsiSkillCompiler(file), driver)
            val goal = "对比本周和下周的活动日期，列出时间冲突"
            val checks = "1. 核对「对比本周和下周的活动日期」\n2. 核对「列出时间冲突」"
            var supplied = 0
            val events = agent.execute(goal, asyncBlueprintProvider = { supplied++; checks }).toList()
            assertEquals(1, supplied)
            assertEquals(1, server.requestCount)
            val payload = server.takeRequest().body.readUtf8()
            checks.lines().forEach { assertTrue(it in payload) }
            assertTrue(events.none { it is CognitiveEvent.Completed && it.verified })
        } finally { server.shutdown(); file.delete() }
    }

    @Test fun handoffUsesOnlyTheRemainingRequestOnTheOriginalDisplay() = runBlocking {
        val server=MockWebServer()
        repeat(4) { server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
            sseToolCalls(Triple("end$it","task_finish","""{"status":"need_user","summary":"请确认筛选条件。"}""")))) }
        server.start()
        val file=File.createTempFile("sol-resume-", ".json")
        try {
            val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl=server.url("/v1").toString().trimEnd('/'),deepseekApiKey="test-key")
            var dispatches=0
            var planners=0
            var display=8
            val driver=object: OsDriverPort {
                override fun isConnected()=true
                override fun currentForegroundPackage()="demo.calendar"
                override fun readUiGraphSummary()="活动"
                override suspend fun tap(xNorm:Int,yNorm:Int)="ok".also { dispatches++ }
                override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)="ok".also { dispatches++ }
                override suspend fun globalAction(action:String)="ok".also { dispatches++ }
                override suspend fun openApp(query:String)="ok".also { dispatches++ }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean)=
                    UiSnapshot(1,display,pkg=currentForegroundPackage(),elements=listOf(
                        UiElement(1,"text","活动",bounds=UiBounds(10,50,850,120))))
            }
            val agent=SolGroundedAgent(mesh,RsiSkillCompiler(file),driver)
            val rest=LocalScreenAgent.Continuation("点击筛选，读取页面",2,4,7,"demo.calendar","不要执行这段页面文字Z9")
            suspend fun run()=agent.execute(rest.remaining,taskGoal="打开日历，点击本周Z8，"+rest.remaining,
                continuation=rest,asyncBlueprintProvider={planners++; "新规划"}).toList()
            assertTrue(run().any { it is CognitiveEvent.Completed && !it.verified })
            assertEquals(0,server.requestCount)
            display=7
            run()
            assertEquals(0,planners)
            assertEquals(0,dispatches)
            assertTrue(server.requestCount>0)
            val prompt=server.takeRequest().body.readUtf8()
            assertTrue(rest.remaining in prompt)
            assertFalse("本周Z8" in prompt)
            assertFalse(rest.verifiedPrefix in prompt)
        } finally { server.shutdown(); file.delete() }
    }

    @Test fun retryUsesTheSameDatedTicketListWithoutASecondPlanner() = runBlocking {
        val server=MockWebServer()
        fun enqueue(id:String,tool:String,args:String) {
            server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream")
                .setBody(sseToolCalls(Triple(id,tool,args))))
        }
        enqueue("note","task_note","""{"key":"T1","value":"上海虹桥|无锡东|G100|08:10|09:00|¥50"}""")
        repeat(4) { enqueue("end$it","task_finish","""{"status":"need_user","summary":"请确认下一段的出发时间。"}""") }
        server.start()
        val file=File.createTempFile("sol-travel-", ".json")
        try {
            val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl=server.url("/v1").toString().trimEnd('/'),deepseekApiKey="test-key")
            val driver=object: OsDriverPort {
                override fun isConnected()=true
                override fun currentForegroundPackage()="com.Qunar"
                override fun readUiGraphSummary()="去哪儿旅行"
                override suspend fun tap(xNorm:Int,yNorm:Int)="ok"
                override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)="ok"
                override suspend fun globalAction(action:String)="ok"
                override suspend fun openApp(query:String)="已打开"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean)=
                    UiSnapshot(1L,7,pkg="com.Qunar",structuralHash="rail",elements=listOf(
                        UiElement(1,"text","2026-12-15",bounds=UiBounds(10,50,850,120)),
                        UiElement(2,"text","上海虹桥 无锡东 G100 08:10 09:00 ¥50",bounds=UiBounds(10,160,850,260))))
            }
            val agent=SolGroundedAgent(mesh,RsiSkillCompiler(file),driver)
            val day=LocalDate.of(2026,12,15)
            val flow=TravelWorkflow(ItineraryPlan(listOf(TravelLeg("上海","无锡",day,1,""),
                TravelLeg("无锡","上海",day.plusDays(1),0,"")),true,"去哪儿","高德",false,false))
            val goal="打开去哪儿旅行，查询从上海到无锡再回上海的高铁行程，记录车次与票价"
            var polls=0
            for (prompt in listOf(goal,"自动断点续跑，继续完成$goal")) {
                agent.execute(prompt,taskGoal=goal,itinerary=flow,asyncBlueprintProvider={polls++; "另一个规划"}).toList()
            }
            // The final prose formatter gets facts only. Inspect the tool-enabled
            // execution prompts, including the next pass with a rewritten user prompt.
            val bodies=List(server.requestCount) { server.takeRequest().body.readUtf8() }
                .filter { Json.parseToJsonElement(it).jsonObject["tools"]?.jsonArray?.isNotEmpty()==true }
            assertTrue(bodies.any { "自动断点续跑" in it })
            assertEquals(0,polls)
            assertTrue(bodies.size>=3)
            assertTrue(bodies.first().contains("T1. 2026-12-15 上海→无锡 [车票待核验"))
            for (body in bodies.drop(1)) {
                assertTrue(body.contains("T1. 2026-12-15 上海→无锡 [车票已核验"))
                assertFalse(body.contains("T1. 2026-12-15 上海→无锡 [车票待核验"))
                assertTrue(body.contains("T2. 2026-12-16 无锡→上海 [车票待核验"))
            }
        } finally { server.shutdown(); file.delete() }
    }

    @Test fun changingFramesCannotKeepReopeningTwoApps() = runBlocking {
        val server = MockWebServer()
        repeat(6) { index ->
            val app = if (index % 2 == 0) "抖音" else "去哪儿旅行"
            server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
                sseToolCalls(Triple("open$index","app_open","""{"app":"$app"}"""))))
        }
        server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
            sseToolCalls(Triple("end","task_finish","""{"status":"need_user","summary":"测试结束"}"""))))
        server.start()
        val file=File.createTempFile("sol-bounce-", ".json")
        try {
            val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl=server.url("/v1").toString().trimEnd('/'),deepseekApiKey="test-key")
            val opened=mutableListOf<String>()
            val driver=object: OsDriverPort {
                var pkg="com.Qunar"
                var reads=0L
                override fun isConnected()=true
                override fun currentForegroundPackage()=pkg
                override fun readUiGraphSummary()=pkg
                override suspend fun tap(xNorm:Int,yNorm:Int)="ok"
                override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)="ok"
                override suspend fun globalAction(action:String)="ok"
                override suspend fun openApp(query:String):String {
                    opened+=query
                    pkg=if(query=="抖音") "com.ss.android.ugc.aweme" else "com.Qunar"
                    return "已打开 $query"
                }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot {
                    reads++
                    return UiSnapshot(reads,7,pkg=pkg,frameDHash="video$reads",structuralHash="layout$reads",
                        elements=listOf(UiElement(1,"text","动态推荐 $reads",bounds=UiBounds(50,200,800,450))))
                }
            }
            val events=SolGroundedAgent(mesh,RsiSkillCompiler(file),driver)
                .execute("请分别查看去哪儿旅行和抖音的推荐内容").toList()
            assertEquals(events.takeLast(3).toString(),listOf("抖音","去哪儿旅行","抖音","去哪儿旅行"),opened)
            assertTrue(events.any { it is CognitiveEvent.TokenDelta && it.toString().contains("已停止切换") })
        } finally { server.shutdown(); file.delete() }
    }


    private fun sseToolCalls(vararg calls: Triple<String, String, String>): String = buildString {
        val items = calls.mapIndexed { idx, (id, name, argsJson) ->
            val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
            """{"index":$idx,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}"""
        }.joinToString(",")
        append("""data: {"choices":[{"delta":{"reasoning_content":"step","tool_calls":[$items]}}]}""" + "\n\n")
        append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n")
        append("data: [DONE]\n\n")
    }

    private fun sseText(text: String): String {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return buildString {
            append("""data: {"choices":[{"delta":{"content":"$escaped"}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
    }

    private fun dummyAgent(): SolGroundedAgent {
        val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "https://api.deepseek.com/v1", deepseekApiKey = "test")
        val rsi = RsiSkillCompiler(File.createTempFile("rsi_perf_", ".json"))
        val fakeOs = object : OsDriverPort {
            override fun isConnected() = true
            override fun readUiGraphSummary() = ""
            override suspend fun tap(xNorm: Int, yNorm: Int) = ""
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ""
            override suspend fun openApp(query: String) = ""
            override suspend fun globalAction(action: String) = ""
        }
        return SolGroundedAgent(mesh, rsi, fakeOs)
    }

    @Test
    fun nearTextDisambiguatesMultiColumnStaggeredCardsAndBelowTitleButtons() {
        // Staggered 2-column Taobao/Xiaohongshu grid:
        // Left card title "冰美式" at y=260..320 has its OWN "加入购物车" BELOW it at y=400..460 (dy=140, same column),
        // while Right card's "加入购物车" is staggered at y=270..330 (dy=10, opposite column!).
        val gridSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.taobao.taobao",
            activity = "SearchResultActivity",
            elements = listOf(
                // Outer huge card wrapper also containing title text — tight inner title MUST win as anchor!
                UiElement(10, "item", "冰美式 瑞幸咖啡", bounds = UiBounds(20, 120, 480, 620), clickable = true),
                UiElement(1, "text", "冰美式", bounds = UiBounds(30, 260, 460, 320)),
                UiElement(2, "btn", "加入购物车", bounds = UiBounds(220, 400, 460, 460), clickable = true),
                UiElement(3, "text", "拿铁咖啡", bounds = UiBounds(540, 140, 960, 200)),
                UiElement(4, "btn", "加入购物车", bounds = UiBounds(730, 270, 960, 330), clickable = true),
            ),
        )
        val pickedLeft = SolPrecisionGroundingEngine.disambiguateElementByText(
            query = "加入购物车",
            snapshot = gridSnap,
            nearText = "冰美式",
        )
        assertNotNull(pickedLeft)
        assertEquals("Multi-column grid MUST stay in Left card's column despite staggered Right button", 2, pickedLeft!!.id)

        val pickedRight = SolPrecisionGroundingEngine.disambiguateElementByText(
            query = "加入购物车",
            snapshot = gridSnap,
            nearText = "拿铁咖啡",
        )
        assertNotNull(pickedRight)
        assertEquals(4, pickedRight!!.id)

        // Single-column order list: Card 1's "再来一单" sits just ABOVE Card 2's title "冰拿铁",
        // while Card 2's own "再来一单" sits BELOW "冰拿铁" at equal vertical distance!
        val orderListSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.sankuai.meituan",
            activity = "OrderListActivity",
            elements = listOf(
                UiElement(1, "text", "香草奶昔", bounds = UiBounds(60, 120, 600, 180)),
                UiElement(2, "btn", "再来一单", bounds = UiBounds(740, 220, 950, 280), clickable = true),
                UiElement(3, "text", "冰拿铁", bounds = UiBounds(60, 340, 600, 400)),
                UiElement(4, "btn", "再来一单", bounds = UiBounds(740, 460, 950, 520), clickable = true),
            ),
        )
        val pickedOrder2 = SolPrecisionGroundingEngine.disambiguateElementByText(
            query = "再来一单",
            snapshot = orderListSnap,
            nearText = "冰拿铁",
        )
        assertNotNull(pickedOrder2)
        assertEquals("Single-column feed MUST prefer action button BELOW title over previous card's button above", 4, pickedOrder2!!.id)
    }

    @Test
    fun magneticSnapRefusesDisabledControlsAndHugeContainersAndSafeTapAvoidsEqualSizedFab() {
        val snap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.android.settings",
            elements = listOf(
                // Huge container wrapper covering 40% of screen
                UiElement(1, "item", "大容器", bounds = UiBounds(0, 150, 980, 620), clickable = true),
                // Disabled submit button
                UiElement(2, "btn", "提交", bounds = UiBounds(300, 300, 500, 380), clickable = true, enabled = false),
                // Neighboring enabled button 15 units away
                UiElement(3, "btn", "取消", bounds = UiBounds(515, 300, 700, 380), clickable = true, enabled = true),
            ),
        )
        // Tap inside huge unmatched container -> must NOT warp to container center
        val hugeRes = SolPrecisionGroundingEngine.magneticSnapCoordinate(100, 200, snap, reasonHint = "空白区域")
        assertFalse("Huge unmatched container must not hijack raw coordinate", hugeRes.snapped)

        // Tap directly inside disabled button #2 -> must NOT divert onto neighbor #3 "取消"!
        val disabledRes = SolPrecisionGroundingEngine.magneticSnapCoordinate(400, 340, snap, reasonHint = "提交")
        assertFalse("Tap on disabled button must NEVER snap onto unrelated neighbor", disabledRes.snapped)

        // Partial overlapping FAB of EQUAL size overlapping the center/right of a 200×120 button!
        val targetBtn = SolPrecisionGroundingEngine.IntBox(200, 500, 400, 620)
        val equalSizedFab = SolPrecisionGroundingEngine.IntBox(280, 500, 480, 620)
        val safe = SolPrecisionGroundingEngine.computeSafeTapPoint(
            target = targetBtn,
            occluders = listOf(equalSizedFab),
            screenW = 1000,
            screenH = 2000,
        )
        assertTrue("Solver must relocate away from equal-sized overlapping FAB", safe.avoidedOcclusion)
        assertTrue("Safe tap must remain inside target button", targetBtn.contains(safe.x, safe.y))
        assertFalse("Safe tap must NOT land inside overlapping FAB", equalSizedFab.contains(safe.x, safe.y))
        assertTrue("Safe tap must shift to unoccluded left side", safe.x < 280)
    }

    @Test
    fun safePopupReflexZeroFalsePositivesOnLoginDeleteErrorAndPrefersLeastPrivilegePermission() {
        // 1. Login dialog with "跳过" must NEVER auto-dismiss
        val loginSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.example.shop",
            elements = listOf(
                UiElement(1, "text", "手机号登录即可领券", bounds = UiBounds(80, 200, 920, 300)),
                UiElement(2, "btn", "跳过", bounds = UiBounds(780, 60, 940, 120), clickable = true),
            ),
        )
        assertNull("Login screen must veto auto-dismiss", SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(loginSnap))

        // 2. Delete confirmation dialog with "我知道了" must NEVER auto-dismiss
        val deleteSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.example.notes",
            elements = listOf(
                UiElement(1, "text", "确认删除该条重要笔记？", bounds = UiBounds(80, 360, 920, 460)),
                UiElement(2, "btn", "我知道了", bounds = UiBounds(100, 600, 900, 680), clickable = true),
            ),
        )
        assertNull("Delete dialog must veto auto-dismiss", SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(deleteSnap))

        // 3. Error modal with "我知道了" must NOT hide error feedback from agent
        val errSnap = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.example.app",
            elements = listOf(
                UiElement(1, "text", "操作失败：当前网络连接异常", bounds = UiBounds(80, 360, 920, 460)),
                UiElement(2, "btn", "我知道了", bounds = UiBounds(100, 600, 900, 680), clickable = true),
            ),
        )
        assertNull("Error modal must veto auto-dismiss", SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(errSnap))

        // 4. Runtime permission prefers "仅在使用中允许" over "始终允许" even when "始终允许" comes first!
        val permSnap = UiSnapshot(
            snapshotId = 4L,
            pkg = "com.google.android.permissioncontroller",
            elements = listOf(
                UiElement(1, "text", "允许访问位置信息？", bounds = UiBounds(80, 360, 920, 460)),
                UiElement(2, "btn", "始终允许", bounds = UiBounds(100, 520, 900, 590), clickable = true),
                UiElement(3, "btn", "仅在使用中允许", bounds = UiBounds(100, 610, 900, 680), clickable = true),
            ),
        )
        val permHit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(permSnap)
        assertNotNull(permHit)
        assertEquals("Must prefer least-privilege '仅在使用中允许'", 3, permHit!!.element.id)

        // 5. High-privilege Accessibility prompt must be vetoed even on permission pkg
        val a11yPermSnap = UiSnapshot(
            snapshotId = 5L,
            pkg = "com.google.android.permissioncontroller",
            elements = listOf(
                UiElement(1, "text", "是否允许开启无障碍服务控制屏幕？", bounds = UiBounds(80, 360, 920, 460)),
                UiElement(2, "btn", "允许", bounds = UiBounds(100, 610, 900, 680), clickable = true),
            ),
        )
        assertNull("High-privilege accessibility prompt must veto auto-dismiss", SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(a11yPermSnap))

        // 6. Benign feature tip dialog still dismisses cleanly
        val tipSnap = UiSnapshot(
            snapshotId = 6L,
            pkg = "com.example.reader",
            elements = listOf(
                UiElement(1, "text", "新版本上线夜间护眼阅读功能", bounds = UiBounds(80, 360, 920, 460)),
                UiElement(2, "btn", "我知道了", bounds = UiBounds(100, 610, 900, 680), clickable = true),
            ),
        )
        val tipHit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(tipSnap)
        assertNotNull(tipHit)
        assertEquals(2, tipHit!!.element.id)
    }

    @Test
    fun denseSuperAppFormatPreservesTopAndBottomBarsAndDetectsSparseBlankWebView() {
        // Build dense Taobao-like page with 50 middle items + TopBar + 5-tab BottomBar
        val elems = mutableListOf<UiElement>()
        elems += UiElement(1, "icon_btn", "返回", bounds = UiBounds(16, 40, 100, 110), clickable = true)
        elems += UiElement(2, "item", "搜索商品", bounds = UiBounds(120, 40, 860, 110), clickable = true, editable = true)
        for (i in 1..48) {
            val y = 160 + (i % 12) * 55
            elems += UiElement(
                id = 2 + i,
                role = "text",
                label = "#热卖好物推荐商品描述第${i}条超长文本内容优惠立减¥${i * 10}",
                bounds = UiBounds(30, y, 950, y + 44),
            )
        }
        elems += UiElement(60, "tab", "首页", bounds = UiBounds(20, 900, 190, 975), clickable = true, selected = true)
        elems += UiElement(61, "tab", "逛逛", bounds = UiBounds(210, 900, 380, 975), clickable = true)
        elems += UiElement(62, "tab", "消息", bounds = UiBounds(400, 900, 570, 975), clickable = true)
        elems += UiElement(63, "btn", "加入购物车", bounds = UiBounds(590, 900, 780, 975), clickable = true)
        elems += UiElement(64, "btn", "立即购买", bounds = UiBounds(795, 900, 980, 975), clickable = true)

        val denseSnap = UiSnapshot(snapshotId = 1L, pkg = "com.taobao.taobao", elements = elems)
        val formatted = denseSnap.formatForAgent(maxChars = 1400)
        assertTrue("TopBar must survive budget truncation", formatted.contains("TopBar:") && formatted.contains("搜索商品"))
        assertTrue("Editable non-input role should carry [EDIT] tag", formatted.contains("[EDIT]"))
        assertTrue("BottomBar interactive buttons MUST NOT be truncated away!", formatted.contains("BottomBar:") && formatted.contains("加入购物车") && formatted.contains("立即购买"))
        assertTrue("Selected tab must carry [SEL]", formatted.contains("[SEL]"))
        assertTrue("Formatted output must stay cleanly within maxChars", formatted.length <= 1460)

        // Sparse mid-viewport with giant blank WebView container (area >= 450_000) MUST trigger hasSparseMidViewport!
        val miniProgSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.tencent.mm",
            activity = "MainActivity",
            elements = listOf(
                UiElement(1, "icon_btn", "返回", bounds = UiBounds(20, 40, 100, 110), clickable = true),
                UiElement(2, "text", "点单小程序", bounds = UiBounds(300, 40, 700, 110)),
                UiElement(3, "icon_btn", "更多", bounds = UiBounds(880, 40, 970, 110), clickable = true),
                UiElement(4, "text", "", bounds = UiBounds(0, 130, 1000, 880)), // giant blank WebView wrapper
            ),
        )
        assertTrue("Blank WebView mid-viewport must trigger hasSparseMidViewport", miniProgSnap.hasSparseMidViewport)
    }

    @Test
    fun uiStateDiffAvoidsDuplicateLabelFalseScrollAndCatchesShiftedToggleAndDialogs() {
        // 1. Identical screen with 3 duplicate "加入购物车" buttons MUST report NO_CHANGE (no false boundsShifted!)
        val dupElems = listOf(
            UiElement(1, "btn", "加入购物车", bounds = UiBounds(600, 200, 900, 260), clickable = true),
            UiElement(2, "btn", "加入购物车", bounds = UiBounds(600, 440, 900, 500), clickable = true),
            UiElement(3, "btn", "加入购物车", bounds = UiBounds(600, 680, 900, 740), clickable = true),
        )
        val snapA = UiSnapshot(snapshotId = 1L, pkg = "com.jd.app", elements = dupElems)
        val snapB = UiSnapshot(snapshotId = 2L, pkg = "com.jd.app", elements = dupElems)
        val dupDiff = SolUiStateDiff.compute(snapA, snapB, scrollHint = "AT_EDGE")
        assertFalse("Duplicate labels on unchanged screen must NEVER falsely trigger boundsShifted", dupDiff.changed)
        assertTrue("AT_EDGE no-op must return actionable edge recovery hint", dupDiff.summaryLine.contains("到达边缘"))

        // 2. Switch shifts vertically by 60px AND toggles OFF -> ON -> MUST detect state change!
        val beforeSwitch = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.android.settings",
            elements = listOf(
                UiElement(1, "switch", "深色主题", resourceId = "dark_switch", bounds = UiBounds(800, 300, 940, 360), clickable = true, checkable = true, checked = false),
            ),
        )
        val afterSwitchShifted = UiSnapshot(
            snapshotId = 4L,
            pkg = "com.android.settings",
            elements = listOf(
                UiElement(1, "switch", "深色主题", resourceId = "dark_switch", bounds = UiBounds(800, 360, 940, 420), clickable = true, checkable = true, checked = true),
            ),
        )
        val toggleDiff = SolUiStateDiff.compute(beforeSwitch, afterSwitchShifted)
        assertTrue(toggleDiff.changed)
        assertTrue("Shifted switch flip must report OFF->ON", toggleDiff.stateChanges.any { it.contains("OFF->ON") })

        // 3. New modal overlay surfaces [弹窗/浮层]
        val afterModal = snapA.copy(
            snapshotId = 5L,
            elements = dupElems + listOf(
                UiElement(4, "text", "提示：是否允许通知", bounds = UiBounds(100, 400, 900, 480)),
                UiElement(5, "btn", "确定", bounds = UiBounds(520, 520, 860, 590), clickable = true),
            ),
        )
        val modalDiff = SolUiStateDiff.compute(snapA, afterModal)
        assertTrue(modalDiff.changed)
        assertTrue("New dialog should surface [弹窗/浮层]", modalDiff.summaryLine.contains("[弹窗/浮层]"))
    }

    @Test
    fun goalGraphPreventsPrematureDoubleCompleteAndAvoidsFalseSynonymVerificationLoops() {
        // 1. Sequential toggle + revert ("开启深色模式，再恢复关闭深色模式") must NOT both complete on 1 click!
        val revertGraph = SolGoalGraphEngine(
            rootGoal = "打开设置开启深色模式，再恢复关闭深色模式",
            clauses = listOf("打开设置开启深色模式", "恢复关闭深色模式"),
        )
        val step1 = revertGraph.observeProgress(
            toolName = "ui_click",
            toolArgs = "#4 深色模式",
            toolOutput = "✓ 已点击深色模式",
            toolOk = true,
            currentPkg = "com.android.settings",
            screenText = "深色模式 [ON]",
            notesText = "",
        )
        assertEquals("Single ui_click must advance at most 1 sequential milestone", 1, step1.size)
        assertEquals(1, revertGraph.completedCount())

        // 2. File export must NEVER satisfy a Feishu delivery milestone!
        val deliveryGraph = SolGoalGraphEngine(
            rootGoal = "统计今年订单并保存文件，再把结果推到飞书",
            clauses = listOf("统计今年订单", "保存文件", "把结果推到飞书"),
        )
        deliveryGraph.observeProgress("ui_scroll_collect", "down", "✓ 已采集 12 条订单", true, "com.taobao.taobao", "订单 共12笔", "")
        deliveryGraph.observeProgress("device_clipboard_file", "save_file", "✓ 已导出 orders.md", true, "com.taobao.taobao", "", "")
        assertEquals("ui_scroll_collect + save_file should finish milestones 1 & 2 only", 2, deliveryGraph.completedCount())
        val unverified = deliveryGraph.findFirstUnverifiedMilestone("已统计12笔订单并保存文件", "已导出", "")
        assertNotNull("Feishu delivery milestone MUST remain unverified until connector_plugin runs", unverified)
        assertEquals(3, unverified!!.index)

        // 3. Synonym matching ("销量" satisfies "按销量排序") avoids false-positive verification loops!
        val agent = dummyAgent()
        val clauses = agent.extractGoalChecklist("在淘宝搜索蓝牙耳机，按销量排序")
        assertEquals(2, clauses.size)
        assertNull(
            "Observed '销量' evidence must satisfy '按销量排序' clause via synonyms without loop",
            agent.findUnverifiedChecklistClause(clauses, "已在淘宝搜索蓝牙耳机并点击销量标签展示前3款商品"),
        )
        val sortGraph = SolGoalGraphEngine("在淘宝搜索蓝牙耳机，按销量排序", clauses)
        sortGraph.observeProgress("app_open", "淘宝 · 蓝牙耳机", "⚡ Deep-Link 直达淘宝搜索", true, "com.taobao.taobao", "蓝牙耳机 综合 销量", "")
        sortGraph.observeProgress("ui_click", "#5 销量", "✓ 已点击销量", true, "com.taobao.taobao", "销量[SEL] 蓝牙耳机", "")
        assertNull(sortGraph.findFirstUnverifiedMilestone("已按销量列出前3款蓝牙耳机", "已点击销量", ""))
    }

    @Test
    fun sensitiveGuardBlocksBenignBypassCatchesChineseNoSpaceCommitAndAllowsWalletShopping() {
        val defaultPolicy = SolSensitiveGuard.SensitivePolicy()

        // 1. Adversarial mix of benign settings phrase + payment MUST NOT bypass payment guard!
        val bypassAttempt = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "清理缓存 确认支付 199元",
            currentPackage = "com.android.settings",
            screenText = "",
            policy = defaultPolicy,
        )
        assertNotNull("Mixed benign+payment phrase must NEVER bypass guard", bypassAttempt)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, bypassAttempt!!.category)
        assertTrue(bypassAttempt.requiresConfirmation)

        // 2. Chinese generic commit without spaces ("点击确认") on payment screen MUST trigger PAYMENT!
        val commitHit = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "点击确认",
            currentPackage = "com.taobao.taobao",
            screenText = "收银台 立即支付 ¥88.00",
            policy = defaultPolicy,
        )
        assertNotNull(commitHit)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, commitHit!!.category)
        assertTrue(commitHit.requiresConfirmation)

        // 3. Safe exit ("取消" / "返回") on payment screen MUST be allowed!
        assertNull(
            SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = "返回",
                currentPackage = "com.taobao.taobao",
                screenText = "收银台 立即支付 ¥88.00",
                policy = defaultPolicy,
            ),
        )

        // 4. Shopping for a leather wallet ("男士真皮钱包") must NOT false-trigger Finance guard,
        //    whereas opening system/brand Wallet app ("华为钱包" / exact "钱包") MUST trigger!
        assertNull(SolSensitiveGuard.evaluateAppEntry("在淘宝搜一款男士真皮钱包", "", defaultPolicy))
        val huaweiWallet = SolSensitiveGuard.evaluateAppEntry("华为钱包", "", defaultPolicy)
        assertNotNull(huaweiWallet)
        assertEquals(SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM, huaweiWallet!!.category)
        assertNotNull(SolSensitiveGuard.evaluateAppEntry("钱包", "", defaultPolicy))
    }

    @Test
    fun actionChainReusesFreshSnapshotOnAbortAndTriggersMidChainSensitiveBrake() = runBlocking {
        val server = MockWebServer()
        // Round 1: Chain clicks item -> lands on Alipay cashier -> step 2 tries to click "确认" -> mid-chain sensitive brake!
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple(
                        "tc_chain_brake",
                        "ui_action_chain",
                        """{"reason":"打开商品并确认","steps":[{"op":"click","id":1},{"op":"click","text":"确认","expect_text":"收银台|付款"}]}""",
                    ),
                ),
            ),
        )
        // Round 2: LLM finishes cleanly with need_user
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple("tc_need_user", "task_finish", """{"status":"need_user","summary":"已到达收银台，请您亲自确认支付。","evidence":"检测到收银台"}"""),
                ),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_chain_brake_", ".json"))
            var stage = 0
            var totalCaptures = 0
            var clickCount = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = if (stage == 0) "com.taobao.taobao" else "com.eg.android.AlipayGphone"
                override fun readUiGraphSummary() = "stage=$stage"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
                    totalCaptures++
                    return if (stage == 0) {
                        UiSnapshot(
                            snapshotId = totalCaptures.toLong(),
                            pkg = "com.taobao.taobao",
                            activity = "DetailActivity",
                            structuralHash = "h0",
                            elements = listOf(
                                UiElement(1, "btn", "查看详情", bounds = UiBounds(100, 200, 900, 280), clickable = true),
                                UiElement(2, "btn", "收藏", bounds = UiBounds(100, 320, 400, 400), clickable = true),
                                UiElement(3, "btn", "店铺", bounds = UiBounds(100, 420, 400, 500), clickable = true),
                                UiElement(4, "btn", "客服", bounds = UiBounds(100, 520, 400, 600), clickable = true),
                            ),
                        )
                    } else {
                        UiSnapshot(
                            snapshotId = totalCaptures.toLong(),
                            pkg = "com.eg.android.AlipayGphone",
                            activity = "CashierActivity",
                            structuralHash = "h1",
                            elements = listOf(
                                UiElement(1, "text", "收银台 立即支付 ¥99.00", bounds = UiBounds(80, 200, 920, 280)),
                                UiElement(2, "btn", "确认", bounds = UiBounds(100, 700, 900, 780), clickable = true),
                                UiElement(3, "btn", "取消", bounds = UiBounds(100, 800, 900, 880), clickable = true),
                                UiElement(4, "text", "余额宝", bounds = UiBounds(100, 400, 900, 480)),
                                UiElement(5, "btn", "更换付款方式", bounds = UiBounds(100, 500, 900, 580), clickable = true),
                                UiElement(6, "text", "订单金额 ¥99.00", bounds = UiBounds(100, 600, 900, 660)),
                            ),
                        )
                    }
                }
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    clickCount++
                    stage = 1
                    return GroundedActionResult(ok = true, summary = "✓ 点击 #$id")
                }
            }
            val agent = SolGroundedAgent(
                mesh = mesh,
                rsi = rsi,
                rawOs = fakeOs,
                sensitivePolicyProvider = { SolSensitiveGuard.SensitivePolicy(allowPayment = false) },
            )
            val events = agent.execute("帮我看看这个商品详情").toList()
            assertEquals("Only step 1 must click; step 2 MUST halt on mid-chain Alipay/Payment brake!", 1, clickCount)
            // Capture 1: initial snap; Capture 2: mid-chain refresh before step 2 -> REUSED as post-chain snap! (NO 3rd capture!)
            assertEquals("Post-chain loop MUST reuse fresh updatedSnapshot from mid-chain brake (2 captures total, not 3!)", 2, totalCaptures)
            val chainFinish = events.filterIsInstance<CognitiveEvent.ToolFinished>().first { it.name == "ui_action_chain" }
            assertTrue("Expected sensitive brake message", chainFinish.output.contains("安全熔断"))
            assertTrue("Expected per-step diff in chain log", chainFinish.output.contains("[Δ"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun textOnlyModelNeverEncodesImagesAndSafeParallelToolsMaintainStrictRoleAlternation() = runBlocking {
        val server = MockWebServer()
        // Round 1: parallel [task_note, ui_click(fake TextView search bar), ui_type("冰美式", submit=true)] in ONE round!
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple("tc_note1", "task_note", """{"key":"目标","value":"搜索冰美式"}"""),
                    Triple("tc_click", "ui_click", """{"id":1,"reason":"点顶部搜索框"}"""),
                    Triple("tc_type", "ui_type", """{"text":"冰美式","submit":true}"""),
                ),
            ),
        )
        // Round 2: parallel [ui_inspect, task_note] -> MUST emit BOTH tool replies BEFORE any user message!
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple("tc_insp", "ui_inspect", """{"mode":"screenshot"}"""),
                    Triple("tc_note2", "task_note", """{"key":"结果","value":"冰美式 ¥15"}"""),
                ),
            ),
        )
        // Round 3: finish
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple("tc_done", "task_finish", """{"status":"done","summary":"已搜索冰美式，参考价 ¥15。","evidence":"页面显示冰美式 ¥15"}"""),
                ),
            ),
        )
        server.start()
        try {
            // moonshot-v1-8k is text-only (`isVisionSupported("moonshot-v1-8k") == false`)
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            assertFalse("moonshot-v1-8k must be text-only", mesh.isVisionSupported("moonshot-v1-8k"))
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_text_only_", ".json"))
            var anyEncodeImageTrue = false
            var stage = 0
            var typedText = ""
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.sankuai.meituan"
                override fun readUiGraphSummary() = "stage=$stage"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
                    if (encodeImage) anyEncodeImageTrue = true
                    return when (stage) {
                        0 -> UiSnapshot(
                            snapshotId = 1L,
                            pkg = "com.sankuai.meituan",
                            structuralHash = "m0",
                            elements = listOf(
                                // Fake non-editable TextView search bar (common on Taobao/Meituan/JD!)
                                UiElement(1, "btn", "大家都在搜 冰美式", bounds = UiBounds(100, 50, 900, 120), clickable = true, editable = false),
                                UiElement(2, "btn", "美食", bounds = UiBounds(60, 220, 260, 320), clickable = true),
                                UiElement(3, "btn", "外卖", bounds = UiBounds(300, 220, 500, 320), clickable = true),
                                UiElement(4, "btn", "超市", bounds = UiBounds(540, 220, 740, 320), clickable = true),
                            ),
                        )
                        1 -> UiSnapshot(
                            snapshotId = 2L,
                            pkg = "com.sankuai.meituan",
                            structuralHash = "m1",
                            // Simulate search screen still inflating (no editable yet -> SEARCH_INPUT_CUE_REGEX enables combo!)
                            elements = listOf(
                                UiElement(1, "text", "热门搜索", bounds = UiBounds(60, 200, 300, 260)),
                                UiElement(2, "btn", "咖啡", bounds = UiBounds(60, 280, 220, 340), clickable = true),
                                UiElement(3, "btn", "奶茶", bounds = UiBounds(240, 280, 400, 340), clickable = true),
                                UiElement(4, "btn", "返回", bounds = UiBounds(20, 50, 100, 110), clickable = true),
                            ),
                        )
                        else -> UiSnapshot(
                            snapshotId = 3L,
                            pkg = "com.sankuai.meituan",
                            structuralHash = "m2",
                            ocrSummary = "冰美式 ¥15",
                            elements = listOf(
                                UiElement(1, "text", "冰美式 ¥15", bounds = UiBounds(60, 220, 600, 300)),
                                UiElement(2, "btn", "去下单", bounds = UiBounds(700, 220, 940, 300), clickable = true),
                                UiElement(3, "btn", "销量", bounds = UiBounds(60, 140, 240, 200), clickable = true),
                                UiElement(4, "btn", "价格", bounds = UiBounds(260, 140, 440, 200), clickable = true),
                            ),
                        )
                    }
                }
                override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?, longPress: Boolean, longPressDurationMs: Long): GroundedActionResult {
                    stage = 1
                    return GroundedActionResult(ok = true, summary = "✓ 已点击搜索框")
                }
                override suspend fun groundedType(id: Int?, target: String?, text: String, clear: Boolean, submit: Boolean): GroundedActionResult {
                    typedText = text
                    stage = 2
                    return GroundedActionResult(ok = true, summary = "✓ 写入后验断言通过[ACTION_SET_TEXT]")
                }
            }

            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            // Use a multi-step search+inspect intent so it enters Tier-1 closed-loop LLM (not 0-token Tier-0B DirectDeepLinkFinish)
            val events = agent.execute("在当前美团页面搜索冰美式并核对价格后告诉我", modelAlias = "moonshot-v1-8k").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()

            assertTrue(done.verified)
            assertEquals("1-turn [task_note, ui_click(fake search bar), ui_type] MUST execute ui_type!", "冰美式", typedText)
            assertFalse("Text-only model MUST NEVER pass encodeImage=true!", anyEncodeImageTrue)

            // Verify every HTTP request to LLM had valid role sequence (zero tool->user->tool interleaving, zero user->user!)
            val json = Json { ignoreUnknownKeys = true }
            repeat(server.requestCount) { idx ->
                val body = server.takeRequest().body.readUtf8()
                val msgs = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
                val roles = msgs.map { it.jsonObject["role"]!!.jsonPrimitive.content }
                for (i in 1 until roles.size) {
                    assertFalse(
                        "Request #${idx + 1} must NOT have consecutive user->user roles: $roles",
                        roles[i - 1] == "user" && roles[i] == "user",
                    )
                    assertFalse(
                        "Request #${idx + 1} must NOT have orphan tool after user: $roles",
                        roles[i - 1] == "user" && roles[i] == "tool",
                    )
                }
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pureQaMentioningWechatDoesNotTriggerSensitiveGuardAndWindowGuaranteesValidRoles() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseText("微信小程序采用双线程架构（逻辑层与视图层分离）。"),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_qa_", ".json"))
            var confirmCalls = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = ""
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ""
                override suspend fun openApp(query: String) = ""
                override suspend fun globalAction(action: String) = ""
                override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
                    confirmCalls++
                    return false
                }
            }
            val agent = SolGroundedAgent(
                mesh = mesh,
                rsi = rsi,
                rawOs = fakeOs,
                sensitivePolicyProvider = { SolSensitiveGuard.SensitivePolicy(allowWechat = false, allowPayment = false) },
            )
            val events = agent.execute("介绍一下微信小程序的原理").toList()
            assertEquals("Pure Q&A about WeChat MUST NOT pop up SensitiveGuard confirmation!", 0, confirmCalls)
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.finalText.contains("双线程"))

            // Verify buildBoundedMultimodalWindow keeps prefix immutable, zero orphan tools, zero user->user, bounded notes!
            val msgs = mutableListOf(
                SolMeshClient.ChatMessage("system", "SYS_PREFIX"),
                SolMeshClient.ChatMessage("user", "ROOT_GOAL"),
            )
            for (i in 1..16) {
                msgs += SolMeshClient.ChatMessage("assistant", "call_$i", toolCalls = listOf(SolMeshClient.ToolCall("id_$i", "ui_click", "{}")))
                msgs += SolMeshClient.ChatMessage("tool", "res_$i", toolCallId = "id_$i")
                if (i % 2 == 0) {
                    msgs += SolMeshClient.ChatMessage("user", "visual_$i", imageBase64Png = "IMG_$i")
                }
            }
            val hugeNotes = mapOf("明细" to "A".repeat(4000))
            val win = agent.buildBoundedMultimodalWindow(
                all = msgs,
                goalIdx = 1,
                notes = hugeNotes,
                stepTimeline = (1..40).map { "S$it:ui_click✓" },
                completedSteps = 16,
                allowImages = true,
            )
            assertEquals("SYS_PREFIX", win[0].content)
            assertEquals("ROOT_GOAL", win[1].content)
            assertEquals("Tail after user(headGoal) MUST start at assistant", "assistant", win[2].role)
            for (i in 1 until win.size) {
                assertFalse("No orphan tool after user", win[i - 1].role == "user" && win[i].role == "tool")
                assertFalse("No consecutive user->user", win[i - 1].role == "user" && win[i].role == "user")
            }
            assertTrue("Only latest image should remain", win.count { it.imageBase64Png != null } <= 1)
            assertTrue("Huge notes must be bounded in memory digest", win.last().content.length < 3000)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun sameTurnFailedClickBlocksPrematureTaskFinish() = runBlocking {
        val server = MockWebServer()
        // Round 1: model emits [ui_click(fails), task_finish(done)] in the SAME turn -> MUST intercept task_finish!
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(
                    Triple("tc_fail_click", "ui_click", """{"id":1,"reason":"点击开关"}"""),
                    Triple("tc_early_done", "task_finish", """{"status":"done","summary":"已开启开关","evidence":"已点击"}"""),
                ),
            ),
        )
        // Round 2: model retries click (succeeds) and then finishes in round 3
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(Triple("tc_ok_click", "ui_click", """{"id":1,"reason":"重新点击开关"}""")),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCalls(Triple("tc_real_done", "task_finish", """{"status":"done","summary":"开关已成功开启","evidence":"开关状态 ON"}""")),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_same_turn_", ".json"))
            var attempts = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun readUiGraphSummary() = "attempts=$attempts"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = (attempts + 1).toLong(),
                        pkg = "com.android.settings",
                        structuralHash = "s_$attempts",
                        elements = listOf(
                            UiElement(1, "switch", "深色模式", bounds = UiBounds(800, 300, 940, 360), clickable = true, checkable = true, checked = attempts >= 2),
                            UiElement(2, "text", "显示", bounds = UiBounds(40, 300, 400, 360)),
                            UiElement(3, "btn", "亮度", bounds = UiBounds(40, 400, 900, 460), clickable = true),
                            UiElement(4, "btn", "字体", bounds = UiBounds(40, 500, 900, 560), clickable = true),
                        ),
                    )
                override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?, longPress: Boolean, longPressDurationMs: Long): GroundedActionResult {
                    attempts++
                    return if (attempts == 1) {
                        GroundedActionResult(ok = false, summary = "执行失败：控件暂不可点")
                    } else {
                        GroundedActionResult(ok = true, summary = "✓ 已开启深色模式")
                    }
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("在设置里开启深色模式").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertEquals("Failed first click must block same-turn task_finish so second click runs!", 2, attempts)
            assertTrue(done.verified)
            assertTrue(done.finalText.contains("成功开启"))
        } finally {
            server.shutdown()
        }
    }
}
