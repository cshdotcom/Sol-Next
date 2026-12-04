/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent Tests)
 */

package ai.sol.next.core.hyper

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolHyperAgentV950Test {

    @Test
    fun browserSafetyGuardBlocksSsrfAndDetectsCaptchaPaymentRateLimit() {
        assertEquals("SSRF_BLOCKED", SolBrowserSafetyGuard.validateUrl("http://127.0.0.1:8080/admin")?.kind)
        assertEquals("SSRF_BLOCKED", SolBrowserSafetyGuard.validateUrl("http://localhost/secret")?.kind)
        assertEquals("SSRF_BLOCKED", SolBrowserSafetyGuard.validateUrl("http://192.168.1.1/router")?.kind)
        assertEquals("SSRF_BLOCKED", SolBrowserSafetyGuard.validateUrl("file:///etc/passwd")?.kind)
        assertEquals("SSRF_BLOCKED", SolBrowserSafetyGuard.validateUrl("javascript:alert(1)")?.kind)
        assertNull(SolBrowserSafetyGuard.validateUrl("https://github.com/chongyangzhang92-hub/Sol-Next"))

        assertEquals(
            "CAPTCHA_DETECTED",
            SolBrowserSafetyGuard.inspectPageContent("https://example.com", "Verify", "请进行安全验证 拖动滑块完成拼图")?.kind,
        )
        assertEquals(
            "CAPTCHA_DETECTED",
            SolBrowserSafetyGuard.inspectPageContent("https://example.com", "Check", "Cloudflare cf-turnstile verify you are human")?.kind,
        )
        assertEquals(
            "PAYMENT_SENSITIVE",
            SolBrowserSafetyGuard.inspectPageContent("https://pay.example.com", "Pay", "请输入支付密码完成付款")?.kind,
        )
        assertEquals(
            "RATE_LIMITED",
            SolBrowserSafetyGuard.inspectPageContent("https://api.example.com", "429", "Rate limit reached, try again later")?.kind,
        )
        assertNull(SolBrowserSafetyGuard.inspectPageContent("https://example.com", "Docs", "Sol Next fast Android agent"))
    }

    @Test
    fun fastHttpBrowserFetchesCleansHtmlExtractsLinksAndRespectsBlockers() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody(
                        """
                        <html><head><title>Sol Next v9.5.0 Docs</title><script>var x=1;</script></head>
                        <body><h1>Hyper-Agent</h1><p>Fast protocol-first browser.</p>
                        <a href="https://github.com/chongyangzhang92-hub/Sol-Next">GitHub Repo</a></body></html>
                        """.trimIndent(),
                    ),
            )
            server.enqueue(MockResponse().setResponseCode(429).setBody("Too Many Requests"))

            val port = SolFastHttpBrowserPort(allowLoopbackForTests = true)
            val okRes = port.executeBatch(
                BrowserBatchRequest(
                    tabId = "t1",
                    steps = listOf(
                        BrowserStep(op = "http_fetch", url = server.url("/docs").toString()),
                        BrowserStep(op = "extract_links", maxItems = 10),
                    ),
                ),
            )
            assertTrue(okRes.ok)
            assertTrue(okRes.usedHttpFastPath)
            assertNull(okRes.blocker)
            assertEquals("Sol Next v9.5.0 Docs", okRes.title)
            assertTrue(okRes.domSummary.contains("Hyper-Agent"))
            assertFalse(okRes.domSummary.contains("var x=1"))
            assertTrue(okRes.extractedJson.contains("GitHub Repo"))

            val rateRes = port.executeBatch(
                BrowserBatchRequest(
                    tabId = "t2",
                    steps = listOf(BrowserStep(op = "http_fetch", url = server.url("/limited").toString())),
                ),
            )
            assertFalse(rateRes.ok)
            assertEquals("RATE_LIMITED", rateRes.blocker?.kind)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun hyperOrchestratorExecutesWorkersConcurrentlyAndIsolatesFailures() = runBlocking {
        val fakeBrowser = object : SolHyperBrowserPort {
            override suspend fun executeBatch(request: BrowserBatchRequest): BrowserBatchResult {
                delay(160L)
                val url = request.steps.firstOrNull()?.url.orEmpty()
                if (url.contains("captcha")) {
                    return BrowserBatchResult(
                        ok = false,
                        tabId = request.tabId,
                        finalUrl = url,
                        blocker = BrowserBlocker("CAPTCHA_DETECTED", "滑块验证"),
                        elapsedMs = 160L,
                    )
                }
                return BrowserBatchResult(
                    ok = true,
                    tabId = request.tabId,
                    finalUrl = url,
                    title = "Page $url",
                    domSummary = "Price 19999 for $url",
                    elapsedMs = 160L,
                )
            }
        }

        val orchestrator = SolHyperOrchestrator(browser = fakeBrowser, maxParallel = 4)
        val tasks = listOf(
            SolHyperOrchestrator.SubagentTaskSpec(id = "b1", role = "browser", goal = "查价1", url = "https://shop1.example.com"),
            SolHyperOrchestrator.SubagentTaskSpec(id = "b2", role = "browser", goal = "查价2", url = "https://shop2.example.com"),
            SolHyperOrchestrator.SubagentTaskSpec(id = "b3", role = "browser", goal = "触发滑块", url = "https://captcha.example.com"),
            SolHyperOrchestrator.SubagentTaskSpec(id = "p1", role = "protocol", goal = "算总价", computeExpr = "19999 * 2"),
        )

        val report = orchestrator.fanOutAndSynthesize(
            overallGoal = "并行比价并计算总价",
            tasks = tasks,
            synthesizeWithLlm = false,
        )

        assertEquals(4, report.workers.size)
        assertEquals(3, report.workers.count { it.ok })
        assertEquals("CAPTCHA_DETECTED", report.workers.first { it.id == "b3" }.blockerKind)
        assertTrue("Protocol compute failed: ${report.workers.first { it.id == "p1" }.output}", report.workers.first { it.id == "p1" }.output.contains("39998"))
        assertTrue("Expected true parallel speedup >= 1.5x, got wall=${report.wallMs}ms sum=${report.sumWorkerMs}ms", report.speedupRatio >= 1.5f)
        assertTrue(report.toCompactToolOutput().contains("3/4 成功"))
    }

    @Test
    fun protocolFastRouterClassifiesUrlsParallelAndCompoundSearch() {
        val multiUrl = SolProtocolFastRouter.classify("帮我对比 https://a.com/x 和 https://b.com/y 的参数")
        assertEquals(SolProtocolFastRouter.RouteLane.PARALLEL_FANOUT, multiUrl.lane)
        assertEquals(2, multiUrl.extractedUrls.size)

        val singleUrl = SolProtocolFastRouter.classify("读取一下 https://chongyangzhang92-hub.github.io/Sol-Next/ 的更新内容")
        assertEquals(SolProtocolFastRouter.RouteLane.DIRECT_BROWSER_HTTP, singleUrl.lane)

        val compound = SolProtocolFastRouter.classify("打开淘宝搜索5090显卡")
        assertEquals(SolProtocolFastRouter.RouteLane.COMPOUND_APP_SEARCH, compound.lane)
        assertEquals("淘宝", compound.compoundApp)
        assertEquals("5090显卡", compound.compoundQuery)

        val parallelText = SolProtocolFastRouter.classify("帮我同时查一下北京天气，顺便算一下今年总消费")
        assertEquals(SolProtocolFastRouter.RouteLane.PARALLEL_FANOUT, parallelText.lane)
    }

    @Test
    fun modelTierRouterAndBlockerStateMachineBehaveDeterministically() {
        val fast = SolModelTierRouter.selectForStep(primaryModelAlias = "deepseek-flash", strongModelAlias = "deepseek-pro")
        assertEquals(SolModelTierRouter.Tier.FAST_FLASH, fast.tier)
        assertEquals("deepseek-flash", fast.modelAlias)
        assertEquals("low", fast.reasoningEffort)

        val deep = SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-flash",
            strongModelAlias = "deepseek-pro",
            noChangeStreak = 1,
        )
        assertEquals(SolModelTierRouter.Tier.DEEP_PRO, deep.tier)
        assertEquals("deepseek-pro", deep.modelAlias)
        assertEquals("high", deep.reasoningEffort)

        assertEquals(
            SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER,
            SolBlockerStateMachine.assess("请拖动滑块完成拼图安全验证").action,
        )
        assertEquals(
            SolBlockerStateMachine.RecoveryAction.GRACEFUL_BACKOFF,
            SolBlockerStateMachine.assess("HTTP 429 操作过于频繁").action,
        )
        assertEquals(
            SolBlockerStateMachine.RecoveryAction.ESCALATE_AND_REGROUND,
            SolBlockerStateMachine.assess("普通页面", recentActionSignatures = listOf("click#3", "click#3"), noChangeStreak = 2).action,
        )
        assertNotNull(SolBrowserStepParser.parseSteps("""[{"op":"open","url":"https://example.com"},{"op":"dom_snapshot"}]""").firstOrNull())
    }

    @Test
    fun skillBookProgressiveDisclosureSelfLearningAndPostAuditorWorkEndToEnd() {
        val tmpFile = java.io.File.createTempFile("sol_skill_book_v950_", ".json")
        tmpFile.deleteOnExit()
        tmpFile.delete()

        val sb = SolSkillBookEngine(tmpFile)
        val baseCount = SolSkillBookEngine.BUILT_IN_SKILLS.size
        assertTrue("Expected >= 9 built-in skills", baseCount >= 9)
        assertEquals(baseCount, sb.allSkills().size)

        // Progressive disclosure selects web_batch_operator & parallel_price_compare on demand
        val matched = sb.matchSkillsForIntent("帮我同时对比 https://a.com 和 https://b.com 两个网页哪个便宜", topK = 2)
        assertTrue(matched.any { it.id == "web_batch_operator" })
        assertTrue(matched.any { it.id == "parallel_price_compare" })
        assertTrue(sb.formatMatchedPlaybookBlock("打开网页批量填表").contains("web_batch_operator"))

        // /learn persistent custom skill round-trip across disk reload
        val learnedMsg = sb.handleToolCall(
            op = "learn",
            skillId = "morning_briefing_pro",
            title = "晨间极速简报",
            triggersCsv = "晨报,早安简报",
            summary = "并发查天气与热点并生成3条要点",
            playbook = "用 parallel_subagents 同时拉取天气与新闻，汇总为3条精炼要点。",
        )
        assertTrue(learnedMsg.startsWith("✓"))

        val reloaded = SolSkillBookEngine(tmpFile)
        assertEquals(baseCount + 1, reloaded.allSkills().size)
        assertEquals("morning_briefing_pro", reloaded.matchSkillsForIntent("给我一份早安简报", topK = 1).first().id)
        assertTrue(reloaded.deleteCustomSkill("morning_briefing_pro"))
        assertEquals(baseCount, reloaded.allSkills().size)

        // Post-Action Auditor redacts accidentally echoed keys & detects placeholders
        val syntheticKey = "sk-" + "1234567890abcdefghijklmnop"
        val audited = SolPostActionAuditor.auditFinalText("完成！Key=$syntheticKey，其余 [待补充]")
        assertEquals(1, audited.redactedSecretsCount)
        assertFalse(audited.sanitizedText.contains("abcdefghijklmnop"))
        assertTrue(audited.sanitizedText.contains("[REDACTED]"))
        assertTrue(audited.hasUnfinishedPlaceholder)
    }

    @Test
    fun tokenSaverEngineZeroTokenUtilitiesCacheCompactorAndUiDeltaWorkCleanly() {
        val saver = SolTokenSaverEngine()

        // 1. Zero-token math, discount & unit conversions
        val mathAns = saver.tryZeroTokenAnswer("算一下 (128 + 36) * 1.15")
        assertNotNull(mathAns)
        assertTrue(mathAns!!.contains("188.6"))

        val discAns = saver.tryZeroTokenAnswer("2999元打85折是多少")
        assertNotNull(discAns)
        assertTrue(discAns!!.contains("2549.15"))

        val unitAns = saver.tryZeroTokenAnswer("180cm转米")
        assertNotNull(unitAns)
        assertTrue(unitAns!!.contains("1.8"))

        val tempAns = saver.tryZeroTokenAnswer("25摄氏度转华氏度")
        assertNotNull(tempAns)
        assertTrue(tempAns!!.contains("77"))

        // 2. Semantic LRU Q&A cache hits cleanly & skips volatile live requests
        saver.storeCache("什么是量子计算？", "量子计算利用量子叠加与纠缠实现并行计算。")
        assertEquals("量子计算利用量子叠加与纠缠实现并行计算。", saver.lookupCache("什么是量子计算"))
        saver.storeCache("打开抖音搜雷军", "不应缓存")
        assertEquals(null, saver.lookupCache("打开抖音搜雷军"))

        // 3. ContextBudget watermark compaction trims bloated history while pinning system + goal + tail
        val bigHistory = buildList {
            add(ai.sol.next.core.net.SolMeshClient.ChatMessage("system", "System prompt"))
            add(ai.sol.next.core.net.SolMeshClient.ChatMessage("user", "Goal: compare phones"))
            repeat(20) { i ->
                add(ai.sol.next.core.net.SolMeshClient.ChatMessage("assistant", "Step $i " + "详细中间内容".repeat(120)))
                add(ai.sol.next.core.net.SolMeshClient.ChatMessage("tool", "Tool log $i " + "页面文本".repeat(180)))
            }
        }
        val compacted = saver.compactMessagesToBudget(bigHistory, contextWindow = 6_000, goalMessageIndex = 1, keepTailCount = 4)
        assertTrue(compacted.compacted)
        assertTrue(compacted.tokensAfter < compacted.tokensBefore)
        assertEquals("System prompt", compacted.messages.first().content)
        assertEquals("Goal: compare phones", compacted.messages[1].content)

        // 4. Differential UI Snapshot Delta compression omits unchanged nodes
        val prev = (1..20).map { "#$it 按钮$it" }
        val curr = (1..18).map { "#$it 按钮$it" } + listOf("#19 新价格¥299", "#20 立即下单")
        val delta = saver.compressSnapshotDelta(prev, curr)
        assertTrue(delta.contains("差分屏压缩"))
        assertTrue(delta.contains("#19 新价格¥299"))
        assertFalse(delta.contains("#1 按钮1"))
        assertTrue(saver.stats.value.estimatedTokensSaved > 0L)
    }

    @Test
    fun superHubGoalsSparkNotesClipboardAndHumanNarratorWorkEndToEnd() {
        val dir = java.io.File.createTempFile("sol_superhub_v950_", "")
        dir.delete()
        dir.mkdirs()
        try {
            val hub = SolSuperHubEngine(dir)
            val captured = hub.tryQuickCaptureNote("记一下：明天下午3点产品评审 #工作 #重要")
            assertNotNull(captured)
            assertTrue(captured!!.contains("#工作"))
            assertEquals(1, hub.searchNotes("#工作").size)

            val g = hub.addGoal("发布 Sol Next v9.5.0", listOf("瘦身APK", "跑通全量测试", "推送OTA"))
            assertFalse(g.completed)
            val adv1 = hub.advanceGoal(g.id)
            assertEquals(1, adv1!!.doneSteps)
            assertFalse(adv1.completed)
            val done = hub.advanceGoal(g.id, completed = true)
            assertTrue(done!!.completed)

            // Smart Clipboard Intelligence (0-token)
            assertEquals("url", SolSuperHubEngine.analyzeClipboard("看看这个 https://example.com/report")?.kind)
            assertEquals("tracking", SolSuperHubEngine.analyzeClipboard("顺丰单号 SF1234567890123")?.kind)
            assertEquals("otp", SolSuperHubEngine.analyzeClipboard("【短信】您的验证码是 849201，5分钟内有效")?.kind)
            assertEquals("translate", SolSuperHubEngine.analyzeClipboard("Sol Next runs ultra-fast multi-agent workflows natively on Android.")?.kind)

            // Natural-language step narrator strips ALL raw code, JSON, IDs, and package names!
            val step1 = SolHumanStepNarrator.humanize("ui_click id=12 x=500,y=300 {\"foo\":\"bar\"} com.ss.android.ugc.aweme 搜索")
            assertFalse(step1.headline.contains("ui_click"))
            assertFalse(step1.headline.contains("com.ss.android.ugc.aweme"))
            assertFalse(step1.headline.contains("{"))
            assertTrue(step1.headline.contains("抖音"))

            val step2 = SolHumanStepNarrator.humanize("⚡ 已智能拆解并派出 4 位分身同步并行处理")
            assertTrue(step2.isParallel)
            assertEquals("并行协作", step2.stageTag)

            // Universal Model Adapter repairs third-party malformed tool JSON & strips <think> tags
            val healed = ai.sol.next.core.net.SolUniversalModelAdapter.repairToolArgsJson("```json\n{\"id\": \"#12\", \"text\": \"hello\",}\n```")
            assertEquals("{\"id\": 12, \"text\": \"hello\"}", healed)
            assertEquals("最终答案", ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags("<think>内部推理过程</think>\n最终答案"))

            // Complete 120+ Mainstream App Full-Lifecycle Atlas progressive disclosure
            assertTrue("Expected 120+ covered apps, got ${SolAppPlaybookAtlas.totalCoveredAppsCount}", SolAppPlaybookAtlas.totalCoveredAppsCount >= 120)
            val dyBlock = SolAppPlaybookAtlas.formatPlaybookBlock("打开抖音搜雷军并看评论")
            assertTrue(dyBlock.contains("抖音") && dyBlock.contains("评论"))
            val bankBlock = SolAppPlaybookAtlas.formatPlaybookBlock("查一下招商银行账单和支付宝余额")
            assertTrue(bankBlock.contains("招商银行") && bankBlock.contains("支付宝"))
            assertEquals("小红书", SolAppPlaybookAtlas.resolveAppName("com.xingin.xhs"))
            assertEquals("铁路12306", SolAppPlaybookAtlas.resolveAppName("com.MobileTicket"))
            assertEquals("", SolAppPlaybookAtlas.formatPlaybookBlock("介绍一下相对论的基本概念"))

            // Universal t=0ms Speculative Deep-Query Teleport extraction across ALL mainstream apps
            assertEquals("5090", SolProtocolFastRouter.extractSpeculativeSearchQuery("去淘宝上找个卖5090的商家，讲价", "淘宝"))
            assertEquals("雷军", SolProtocolFastRouter.extractSpeculativeSearchQuery("打开抖音帮我搜一下雷军最新的视频并看评论", "抖音"))
            assertEquals("成都三日游", SolProtocolFastRouter.extractSpeculativeSearchQuery("去小红书找成都三日游避坑攻略总结给我", "小红书"))
            assertEquals("黄焖鸡", SolProtocolFastRouter.extractSpeculativeSearchQuery("在美团找一家附近评分最高的黄焖鸡外卖", "美团"))
            assertEquals("北京南站", SolProtocolFastRouter.extractSpeculativeSearchQuery("用高德地图导航去北京南站", "高德地图"))
            assertEquals("", SolProtocolFastRouter.extractSpeculativeSearchQuery("去微信找张三发消息", "微信"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
