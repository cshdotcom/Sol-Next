package ai.sol.next.core

import ai.sol.next.core.hyper.SolSkillBookEngine
import ai.sol.next.core.rsi.JccSkillPack
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.rsi.RsiSkillCompiler.SkillStep
import ai.sol.next.core.rsi.SolUniversalRsiSkillAtlas
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Verification suite for Google 2026 RSI 3.0 Triad:
 *  1. Dream-RSI (`arXiv:2609.14858`): shortest-path trajectory compression & off-policy replay simulator
 *  2. RRSI (`arXiv:2609.24972`): anti-overfitting critic, ROI pruner & temporally annealed mutation budgets
 *  3. SIM & CRSI (Nov 2026): continual cross-model memory transfer & negative-transfer regression quarantine
 *  4. SolUniversalRsiSkillAtlas tool grounding alignment & SolSkillBookEngine zero-bloat SIM wiring
 */
class SolGoogleRsi3UpgradeTest {

    @Test
    fun dreamRsiCompressesDetourCyclesStripsNoOpsAndPreservesInputAndSameScreenSteps() {
        val dir = Files.createTempDirectory("sol-rsi3-compress").toFile()
        try {
            val rsi = RsiSkillCompiler(File(dir, "sim.json"))

            // 1. Pre-state cycle elimination: S0(H0)->S1(H1: wrong detour)->S2(H2: back)->S3(H1: winning exit)->S4(H3)
            //    collapses detour [S1, S2] cleanly to [S0(H0), S3(H1), S4(H3)] (physically consistent with pre-state hashes!)
            val detourSteps = listOf(
                SkillStep("os_open_app", """{"app":"设置"}""", expectedHierarchyHash = "H0"),
                SkillStep("os_click_text", """{"query":"声音与振动"}""", expectedHierarchyHash = "H1"),
                SkillStep("os_global_action", """{"action":"back"}""", expectedHierarchyHash = "H2"),
                SkillStep("os_click_text", """{"query":"电池"}""", expectedHierarchyHash = "H1"),
            )
            val compressedDetour = rsi.compressTrajectoryDreamRsi(detourSteps)
            assertEquals("Pre-state detour H0->H1->H2->H1 must collapse to 2-step shortest path", 2, compressedDetour.size)
            assertEquals("os_open_app", compressedDetour[0].tool)
            assertEquals("H0", compressedDetour[0].expectedHierarchyHash)
            assertEquals("os_click_text", compressedDetour[1].tool)
            assertTrue("Winning exit transition '电池' must be preserved", compressedDetour[1].argsJson.contains("电池"))
            assertEquals("H1", compressedDetour[1].expectedHierarchyHash)

            // 2. Parameter-carrying input step inside a pre-state cycle MUST be preserved while redundant back is pruned
            val cycleWithInput = listOf(
                SkillStep("os_open_app", """{"app":"登记表"}""", expectedHierarchyHash = "H0"),
                SkillStep("os_type_text", """{"text":"codex go"}""", expectedHierarchyHash = "H1"),
                SkillStep("os_global_action", """{"action":"back"}""", expectedHierarchyHash = "H2"),
                SkillStep("os_click_text", """{"query":"提交"}""", expectedHierarchyHash = "H1"),
            )
            val preservedInput = rsi.compressTrajectoryDreamRsi(cycleWithInput)
            assertEquals(3, preservedInput.size)
            assertEquals("os_type_text", preservedInput[1].tool)
            assertTrue(preservedInput[1].argsJson.contains("codex go"))
            assertTrue(preservedInput[2].argsJson.contains("提交"))

            // 3. Legitimate adjacent same-screen steps (type + send on ChattingUI hashA) MUST NOT be collapsed
            val sameScreenChat = listOf(
                SkillStep("os_type_text", """{"text":"明天见"}""", expectedActivity = "ChattingUI", expectedHierarchyHash = "HASH_CHAT"),
                SkillStep("os_click_text", """{"query":"发送"}""", expectedActivity = "ChattingUI", expectedHierarchyHash = "HASH_CHAT"),
            )
            assertEquals(2, rsi.compressTrajectoryDreamRsi(sameScreenChat).size)

            // 4. Meaningless wait/inspect/observe stripping + duplicate consecutive action collapsing
            val noisySteps = listOf(
                SkillStep("ui_inspect", "{}"),
                SkillStep("os_open_app", """{"app":"设置"}""", expectedHierarchyHash = "H0"),
                SkillStep("ui_wait", """{"ms":500}"""),
                SkillStep("os_wait", """{"ms":300}"""),
                SkillStep("os_observe", "{}"),
                SkillStep("os_click_text", """{"query":"电池"}""", expectedHierarchyHash = "H1"),
                SkillStep("os_click_text", """{"query":"电池"}""", expectedHierarchyHash = "H1"),
                SkillStep("ui_inspect", "{}"),
            )
            val cleaned = rsi.compressTrajectoryDreamRsi(noisySteps)
            assertEquals(2, cleaned.size)
            assertEquals("os_open_app", cleaned[0].tool)
            assertEquals("os_click_text", cleaned[1].tool)

            // 5. Automatic compression during recordExecution & distillTrajectory tracks stepsPrunedCount & discoveryEdges
            rsi.recordExecution("打开设置看电池", "cloud", "deepseek-flash", 480L, true, false, noisySteps)
            val compiled = rsi.recordExecution("打开设置看电池", "cloud", "deepseek-flash", 420L, true, false, detourSteps)
            assertNotNull("Noisy run + detour run should compress to identical 2-step skill and compile!", compiled)
            assertEquals(2, compiled!!.steps.size)
            assertTrue("stepsPrunedCount must reflect pruned no-ops and detour steps", rsi.snapshot.value.stepsPrunedCount >= 8)
            assertTrue("discoveryEdges must be persisted", rsi.discoveryEdgesSnapshot().isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dreamRsiReplaySimulatorPromotesWithAnnealedBudgetNonRegressionGateAndRoiPruner() {
        val dir = Files.createTempDirectory("sol-rsi3-dream-evolve").toFile()
        try {
            // 1. Clean fast workload: promotes TimingGenome & decays annealStepScale across generations
            val rsi = RsiSkillCompiler(File(dir, "dream_fast.json"))
            val cleanSteps = listOf(
                SkillStep("os_open_app", """{"app":"设置"}""", expectedHierarchyHash = "S1"),
                SkillStep("os_click_text", """{"query":"WLAN"}""", expectedHierarchyHash = "S2"),
                SkillStep("os_click_text", """{"query":"高级"}""", expectedHierarchyHash = "S3"),
            )
            val baseline = rsi.recommendHarnessPolicy("cloud", "deepseek-flash")
            assertEquals(1, baseline.generation)
            assertEquals(1.0f, baseline.annealStepScale, 0.001f)

            repeat(4) {
                rsi.recordExecution("检查无线网络配置", "cloud", "deepseek-flash", 380L, true, false, cleanSteps)
            }
            val gen2Policy = rsi.recommendHarnessPolicy("cloud", "deepseek-flash")
            assertTrue("Replay simulator must promote clean fast policy (gen=${gen2Policy.generation})", gen2Policy.generation >= 2)
            assertTrue("Promoted fitness must exceed default 0.55f", gen2Policy.fitness > 0.70f)
            assertTrue("Anneal scale must decay strictly below 1.0f on gen >= 2", gen2Policy.annealStepScale < 1.0f)
            assertTrue("dreamReplaysRun must increment", rsi.snapshot.value.dreamReplaysRun >= 1)
            // Fallback for unknown model family resolves cleanly to lane policy
            val laneFallback = rsi.recommendHarnessPolicy("cloud", "never-seen-model")
            assertEquals("lane:cloud", laneFallback.signature)
            assertTrue(laneFallback.generation >= 2)

            // Shift workload latency to drive a subsequent generation and verify further annealing decay
            repeat(10) {
                rsi.recordExecution("检查无线网络配置", "cloud", "deepseek-flash", 2400L, true, false, cleanSteps)
            }
            rsi.evolveDreamRsi()
            val gen3Policy = rsi.recommendHarnessPolicy("cloud", "deepseek-flash")
            assertTrue("Expected further promotion to gen >= 3 (got ${gen3Policy.generation})", gen3Policy.generation >= 3)
            assertTrue(
                "Anneal step scale must strictly decrease as generation matures (${gen3Policy.annealStepScale} < ${gen2Policy.annealStepScale})",
                gen3Policy.annealStepScale < gen2Policy.annealStepScale,
            )

            // 2. AlphaEvolve Non-Regression Gate on mixed clusters (reliable Cluster A + flaky Cluster B)
            val rsiMixed = RsiSkillCompiler(File(dir, "dream_mixed.json"))
            val reliableSteps = listOf(
                SkillStep("os_open_app", """{"app":"设置"}"""),
                SkillStep("os_click_text", """{"query":"电池"}"""),
            )
            val flakySteps = listOf(
                SkillStep("ui_scroll", """{"direction":"down"}"""),
                SkillStep("os_click_and_type", """{"query":"过滤","text":"测试"}"""),
            )
            // Interleave Cluster A successes and Cluster B failures
            rsiMixed.recordExecution("打开设置查电池", "mixed", "deepseek-flash", 320L, true, false, reliableSteps)
            rsiMixed.recordExecution("动态页面筛选列表", "mixed", "deepseek-flash", 2100L, false, false, flakySteps)
            rsiMixed.recordExecution("动态页面筛选列表", "mixed", "deepseek-flash", 2200L, false, false, flakySteps)
            rsiMixed.recordExecution("打开设置查电池", "mixed", "deepseek-flash", 340L, true, false, reliableSteps)
            rsiMixed.recordExecution("动态页面筛选列表", "mixed", "deepseek-flash", 2150L, false, false, flakySteps)
            rsiMixed.recordExecution("打开设置查电池", "mixed", "deepseek-flash", 310L, true, false, reliableSteps)
            rsiMixed.evolveDreamRsi()

            val mixedPolicy = rsiMixed.recommendHarnessPolicy("mixed")
            assertTrue(
                "Non-regression gate must block aggressive fast-settle (<160ms) that regresses flaky Cluster B (got ${mixedPolicy.stepSettleMs}ms)",
                mixedPolicy.stepSettleMs >= 160L,
            )
            assertTrue(
                "Non-regression gate must keep conservative batching (<=2) when flaky cluster present (got ${mixedPolicy.maxBatchActions})",
                mixedPolicy.maxBatchActions <= 2,
            )

            // 3. RRSI ROI Pruner: protects 0-failure seed skills & healthy skills while pruning bloated low-ROI skills
            val rsiPrune = RsiSkillCompiler(File(dir, "rrsi_prune.json"))
            assertEquals(11, JccSkillPack.seed(rsiPrune))
            val healthy = rsiPrune.distillTrajectory(
                "打开系统电池页面",
                listOf(SkillStep("os_open_app", """{"app":"设置"}"""), SkillStep("os_click_text", """{"query":"电池"}""")),
                forcePromote = true,
            )
            assertNotNull(healthy)
            val bloatedSteps = (1..12).map { i -> SkillStep("os_click_text", """{"query":"步骤$i"}""") }
            val bloated = rsiPrune.distillTrajectory("冗长低效多步测试流程", bloatedSteps, forcePromote = true)
            assertNotNull(bloated)

            // Healthy skill: 4/4 successes -> high ROI
            repeat(4) {
                rsiPrune.recordExecution("打开系统电池页面", "system0", "sol-rsi-skill", 40L, true, true, healthy!!.steps)
            }
            // Bloated 12-step skill: alternating 2/4 (50%) -> survives immediate demotion, then pruned by RRSI ROI sweep
            rsiPrune.recordExecution("冗长低效多步测试流程", "system0", "sol-rsi-skill", 600L, true, true, bloated!!.steps)
            rsiPrune.recordExecution("冗长低效多步测试流程", "system0", "sol-rsi-skill", 600L, false, true, bloated.steps)
            rsiPrune.recordExecution("冗长低效多步测试流程", "system0", "sol-rsi-skill", 600L, true, true, bloated.steps)
            rsiPrune.recordExecution("冗长低效多步测试流程", "system0", "sol-rsi-skill", 600L, false, true, bloated.steps)

            rsiPrune.evolveDreamRsi()

            assertNotNull("Healthy high-ROI skill must remain", rsiPrune.matchCompiledSkill("打开系统电池页面"))
            assertNotNull("Zero-failure JCC seed skills must NEVER be pruned", rsiPrune.matchCompiledSkill("金铲铲刷新商店"))
            assertNull("Bloated low-ROI 12-step skill must be pruned by RRSI Pruner", rsiPrune.matchCompiledSkill("冗长低效多步测试流程"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rrsiCriticRejectsSensitiveBloatedAndBrittlePixelOnlyButApprovesCleanSemanticSkills() {
        val dir = Files.createTempDirectory("sol-rsi3-critic").toFile()
        try {
            val rsi = RsiSkillCompiler(File(dir, "critic.json"))

            // 1. Sensitive/financial intent -> REJECTED
            val payVerdict = rsi.criticAuditSkillCandidate(
                "帮我确认支付转账 500 元给张三",
                listOf(SkillStep("os_click_text", """{"query":"确认支付"}""")),
            )
            assertFalse("Sensitive payment intent must be rejected", payVerdict.approved)
            assertTrue(payVerdict.reason.contains("SENSITIVE"))

            // 2. Bloated > 14-step trajectory -> REJECTED
            val bloated15 = (1..15).map { i -> SkillStep("os_click_text", """{"query":"菜单项$i"}""") }
            val bloatedVerdict = rsi.criticAuditSkillCandidate("执行超长十五步操作流程", bloated15)
            assertFalse("Trajectory with >14 steps must be rejected", bloatedVerdict.approved)
            assertTrue(bloatedVerdict.reason.contains("BLOATED"))

            // 3. Brittle raw pixel-only trajectory (zero semantic target/text/resourceId/topology/DSL) -> REJECTED
            val pixelOnly = listOf(
                SkillStep("os_tap", """{"x":420,"y":880}"""),
                SkillStep("ui_click", """{"x":512,"y":640}"""),
            )
            val pixelVerdict = rsi.criticAuditSkillCandidate("在淘宝搜索并查看蓝牙耳机", pixelOnly)
            assertFalse("Brittle pixel-only shortcut must be rejected by RRSI Critic", pixelVerdict.approved)
            assertTrue(pixelVerdict.reason.contains("BRITTLE_PIXEL_ONLY"))
            // Also blocked from automatic recordExecution compilation
            repeat(3) {
                assertNull(
                    "Brittle pixel-only workflow must NOT auto-compile via recordExecution",
                    rsi.recordExecution("在淘宝搜索并查看蓝牙耳机", "cloud", "deepseek-flash", 350L, true, false, pixelOnly),
                )
            }
            // Explicit forcePromote = true still works when intentionally forced
            val forced = rsi.distillTrajectory("在淘宝搜索并查看蓝牙耳机", pixelOnly, forcePromote = true)
            assertNotNull("Explicit forcePromote = true must bypass brittle pixel rejection", forced)

            // 4. Clean semantic workflow -> APPROVED with high complexity-penalized score
            val cleanSemantic = listOf(
                SkillStep("os_open_app", """{"app":"设置"}""", expectedActivity = "Settings"),
                SkillStep("os_click_text", """{"query":"电池"}""", targetResourceId = "android:id/title"),
            )
            val goodVerdict = rsi.criticAuditSkillCandidate("打开设置查看电池", cleanSemantic)
            assertTrue("Clean semantic workflow must be approved: ${goodVerdict.reason}", goodVerdict.approved)
            assertTrue("Clean semantic workflow score should be >= 0.75 (got ${goodVerdict.score})", goodVerdict.score >= 0.75f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crsiSimTransfersLessonsAcrossModelsQuarantinesRegressionsAndWiresIntoSkillBook() {
        val dir = Files.createTempDirectory("sol-rsi3-crsi-sim").toFile()
        try {
            val file = File(dir, "sim_v3.json")
            val rsi = RsiSkillCompiler(file)

            // 1. Lesson discovered on Claude transfers seamlessly to DeepSeek / Qwen / Local
            val claudeLesson = rsi.recordSimLesson(
                problemCluster = "com.taobao.taobao:rsi_search_compare",
                rootCause = "首页大促弹窗遮挡顶栏搜索框",
                strategy = "先关闭首页浮窗再直达顶栏搜索并按销量排序",
                prePrediction = "直达搜索省去3次误点弹窗",
                observedOutcome = "2步直达搜索结果页",
                modelFamily = "claude-sonnet-4",
                success = true,
                stepSavings = 3,
            )
            assertEquals("claude", claudeLesson.sourceModelFamily)
            assertEquals(listOf("claude"), claudeLesson.verifiedModelFamilies)
            assertFalse(claudeLesson.quarantined)

            // DeepSeek retrieves Claude's lesson cleanly
            val forDeepSeek = rsi.retrieveCrossModelSimLessons(
                intent = "去淘宝搜索最便宜的机械键盘并按销量排序",
                currentPkg = "com.taobao.taobao",
                targetModelFamily = "deepseek-flash",
            )
            assertEquals(1, forDeepSeek.size)
            assertEquals(claudeLesson.id, forDeepSeek.first().id)

            // 2. DeepSeek confirms the same strategy -> refines existing entry & upgrades verifiedModelFamilies (no duplicate!)
            val confirmed = rsi.recordSimLesson(
                problemCluster = "com.taobao.taobao:rsi_search_compare",
                rootCause = "首页大促弹窗遮挡顶栏搜索框",
                strategy = "先关闭首页浮窗再直达顶栏搜索并按销量排序",
                prePrediction = "复用跨模型最优路径",
                observedOutcome = "DeepSeek 2步成功",
                modelFamily = "deepseek-flash",
                success = true,
                stepSavings = 3,
            )
            assertEquals("Recurring strategy must refine existing SIM entry instead of duplicating", claudeLesson.id, confirmed.id)
            assertEquals(listOf("claude", "deepseek"), confirmed.verifiedModelFamilies)
            assertEquals(2, confirmed.successes)

            // Add a single-model lower-savings lesson on the same cluster -> cross-model verified entry must rank #1!
            rsi.recordSimLesson(
                problemCluster = "com.taobao.taobao:rsi_search_compare",
                rootCause = "列表广告混排",
                strategy = "手动翻页逐个比价",
                prePrediction = "逐条看价",
                observedOutcome = "成功但较慢",
                modelFamily = "local-llama",
                success = true,
                stepSavings = 0,
            )
            val forQwen = rsi.retrieveCrossModelSimLessons(
                intent = "淘宝搜索机械键盘比价",
                currentPkg = "com.taobao.taobao",
                targetModelFamily = "qwen-max",
                limit = 2,
            )
            assertEquals(2, forQwen.size)
            assertEquals("Cross-model verified high-savings lesson must rank #1 for Qwen/Local", confirmed.id, forQwen[0].id)

            // 3. Compact formatSimGuidanceBlock strictly respects maxChars & integrates cleanly into SolSkillBookEngine
            val simBlock = rsi.formatSimGuidanceBlock(
                intent = "淘宝搜索机械键盘比价",
                currentPkg = "com.taobao.taobao",
                targetModelFamily = "qwen-max",
                maxChars = 220,
            )
            assertTrue(simBlock.startsWith("[CRSI-SIM 跨模型自进化记忆]"))
            assertTrue("SIM block must stay strictly within maxChars (${simBlock.length} <= 220)", simBlock.length <= 220)
            assertTrue(simBlock.contains("2模型验证"))

            val skillBook = SolSkillBookEngine(backingFile = null, rsiCompiler = rsi)
            val turn0 = skillBook.formatMatchedPlaybookBlock(
                intent = "淘宝搜索机械键盘比价",
                currentPkg = "com.taobao.taobao",
                targetModelFamily = "qwen-max",
            )
            assertTrue("SolSkillBookEngine must include adaptive RSI block", turn0.contains("RSI"))
            assertTrue("SolSkillBookEngine must include compact CRSI-SIM block", turn0.contains("[CRSI-SIM 跨模型自进化记忆]"))
            assertTrue("Turn-0 block must respect default maxChars budget", turn0.length <= 1_850)

            // 4. Regression quarantine: repeated regressions automatically set quarantined = true (zero negative transfer!)
            val badLesson = rsi.recordSimLesson(
                problemCluster = "com.xunmeng.pinduoduo:rsi_checkin_coupon",
                rootCause = "转盘弹窗结构变动",
                strategy = "盲点屏幕正中领红包",
                prePrediction = "点中间关闭",
                observedOutcome = "首次偶然成功",
                modelFamily = "qwen",
                success = true,
                stepSavings = 1,
            )
            assertFalse(badLesson.quarantined)
            val reg1 = rsi.recordSimLesson(
                problemCluster = "com.xunmeng.pinduoduo:rsi_checkin_coupon",
                rootCause = "误点推广页",
                strategy = "盲点屏幕正中领红包",
                prePrediction = "点中间关闭",
                observedOutcome = "跳进广告页失败",
                modelFamily = "deepseek",
                success = false,
            )
            assertFalse("Single regression (1 < 2) must not quarantine yet", reg1.quarantined)
            val reg2 = rsi.recordSimLesson(
                problemCluster = "com.xunmeng.pinduoduo:rsi_checkin_coupon",
                rootCause = "再次误点推广页",
                strategy = "盲点屏幕正中领红包",
                prePrediction = "点中间关闭",
                observedOutcome = "再次失败",
                modelFamily = "local",
                success = false,
            )
            assertTrue("regressions >= 2 && regressions >= successes MUST quarantine automatically", reg2.quarantined)
            assertTrue(
                "Quarantined lesson must NEVER be retrieved (zero negative transfer)",
                rsi.retrieveCrossModelSimLessons("拼多多签到领红包", "com.xunmeng.pinduoduo").none { it.id == badLesson.id },
            )

            // 5. Persistence round-trip & legacy v2.0 JSON backward compatibility
            val reloaded = RsiSkillCompiler(file)
            assertEquals(1, reloaded.retrieveCrossModelSimLessons("在淘宝搜索键盘", "com.taobao.taobao").count { it.id == confirmed.id })
            assertTrue(reloaded.simMemoriesSnapshot().any { it.id == badLesson.id && it.quarantined })

            val legacyFile = File(dir, "legacy_v2.json")
            legacyFile.writeText(
                """{"version":"sol-next-rsi-2.0","generation":4,"promotions":2,"tokensSavedEstimate":3600,"skills":{},"genomes":{"lane:cloud":{"signature":"lane:cloud","generation":2,"fitness":0.82,"samples":6,"leadMs":24.0,"stepSettleMs":120}},"episodes":[]}""",
                Charsets.UTF_8,
            )
            val loadedLegacy = RsiSkillCompiler(legacyFile)
            assertEquals(4, loadedLegacy.snapshot.value.generation)
            assertEquals(0, loadedLegacy.snapshot.value.stepsPrunedCount)
            assertEquals(0, loadedLegacy.snapshot.value.dreamReplaysRun)
            assertEquals(2, loadedLegacy.timingGenome("lane:cloud").maxBatchActions)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun universalRsiSkillAtlasAlignsGameCanvasToolsAndPreservesAllBehaviorsAndApps() {
        assertTrue("Must keep >= 12 universal behaviors", SolUniversalRsiSkillAtlas.UNIVERSAL_BEHAVIORS.size >= 12)
        assertTrue("Must keep >= 24 mainstream app blueprints", SolUniversalRsiSkillAtlas.MAINSTREAM_APP_SKILLS.size >= 24)

        val gameSkill = SolUniversalRsiSkillAtlas.UNIVERSAL_BEHAVIORS.firstOrNull { it.id == "rsi_game_canvas" }
        assertNotNull("rsi_game_canvas behavior skill must exist", gameSkill)
        val plan = gameSkill!!.directGoalPlan
        for (fakeTool in listOf("tap_xy", "multi_tap_xy", "long_press_xy", "swipe_xy", "drag_xy")) {
            assertFalse("rsi_game_canvas must NOT emit fake DSL tool '$fakeTool': $plan", plan.contains(fakeTool))
        }
        assertTrue("Must reference real grounded ui_click(x,y)", plan.contains("ui_click(x,y)"))
        assertTrue("Must reference real grounded ui_gesture", plan.contains("ui_gesture"))
        assertTrue("Must reference real grounded ui_tap_sequence", plan.contains("ui_tap_sequence"))

        val blockWithSim = SolUniversalRsiSkillAtlas.formatAdaptiveRsiBlock(
            intent = "帮我玩这个微信小程序消消乐",
            currentPkg = "com.tencent.mm",
            maxChars = 620,
            simGuidance = "[CRSI-SIM 跨模型自进化记忆]\n• [claude·省2步] 优先消除底部连击并避开广告复活",
        )
        assertTrue(blockWithSim.contains("RSI"))
        assertTrue(blockWithSim.contains("禁止过拟合"))
        assertTrue(blockWithSim.contains("[CRSI-SIM 跨模型自进化记忆]"))
        assertTrue(blockWithSim.length <= 620)
        assertFalse(blockWithSim.contains("tap_xy"))
    }
}
