/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.os.SolHyperExecBridge
import ai.sol.next.os.SolHyperSystemBus
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SolBlackTechSuiteTest {

    @Test
    fun hyperExecTileDeltaClassifiesStaticModalShimmerScrollAndTransition() {
        val w = 64
        val h = 64
        val base = ByteArray(w * h) { 200.toByte() }

        val rStatic = SolHyperExecBridge.analyzeLumaTileDelta(base, base, w, h)
        assertEquals("STATIC", rStatic.classification)
        assertTrue(rStatic.settledReady)

        // Modal dialog: outer ring dimmed 200 -> 90, center bright box 200 -> 250
        val modal = ByteArray(w * h) { 90.toByte() }
        for (y in 20 until 44) {
            for (x in 16 until 48) {
                modal[y * w + x] = 250.toByte()
            }
        }
        val rModal = SolHyperExecBridge.analyzeLumaTileDelta(base, modal, w, h)
        assertEquals("POPUP_MODAL", rModal.classification)
        assertTrue(rModal.outerDimRatio >= 0.42f)
        assertTrue(rModal.formatTagZh().contains("弹窗拦截"))

        // Localized spinner shimmer in center
        val shimmer = base.copyOf()
        for (y in 28 until 36) {
            for (x in 28 until 36) {
                shimmer[y * w + x] = 40.toByte()
            }
        }
        val rShimmer = SolHyperExecBridge.analyzeLumaTileDelta(base, shimmer, w, h)
        assertEquals("LOADING_SHIMMER", rShimmer.classification)
        assertFalse(rShimmer.settledReady)
        assertTrue(rShimmer.formatTagZh().contains("加载中"))

        // Vertical scroll shift by +2 tiles (8 px on 64px height)
        val scrollPrev = ByteArray(w * h) { 20.toByte() }
        val scrollCurr = ByteArray(w * h) { 20.toByte() }
        for (y in 16 until 32) {
            for (x in 0 until w) scrollPrev[y * w + x] = 220.toByte()
        }
        for (y in 24 until 40) {
            for (x in 0 until w) scrollCurr[y * w + x] = 220.toByte()
        }
        val rScroll = SolHyperExecBridge.analyzeLumaTileDelta(scrollPrev, scrollCurr, w, h)
        assertEquals("SCROLL_SHIFT", rScroll.classification)
        assertEquals(2, rScroll.scrollDyTiles)
        assertTrue(rScroll.formatTagZh().contains("列表滚动"))
    }

    @Test
    fun hyperExecRankerUsesRowAnchorPenalizesAdTrapsAndClampsSafeEdges() {
        val candidates = listOf(
            SolHyperExecBridge.UiCandidate(
                id = 1, label = "工业搬运机器人厂家", role = "TextView",
                l = 40, t = 400, r = 520, b = 470, clickable = false,
            ),
            SolHyperExecBridge.UiCandidate(
                id = 2, label = "立即询价", desc = "广告推广", role = "Button",
                l = 700, t = 180, r = 999, b = 250, clickable = true,
            ),
            SolHyperExecBridge.UiCandidate(
                id = 3, label = "立即询价", role = "Button",
                l = 700, t = 405, r = 999, b = 468, clickable = true,
            ),
        )
        val report = SolHyperExecBridge.rankUiTargets(
            query = "立即询价",
            candidates = candidates,
            nearText = "工业搬运机器人厂家",
        )
        assertEquals(3, report.bestId)
        assertTrue("Row-anchored non-ad button should win deterministically", report.deterministic)
        val winner = report.hits.first()
        assertTrue("Safe X should be clamped inside [14, 985]", winner.safeX in 14..985)
        assertTrue("Safe Y should be clamped inside [14, 985]", winner.safeY in 14..985)
    }

    @Test
    fun hyperExecCausalVerifierDistinguishesPopupLoadingDeadTapAndNavAway() {
        val staticDelta = SolHyperExecBridge.TileDeltaReport(classification = "STATIC")
        assertEquals(
            "DEAD_TAP_NO_EFFECT",
            SolHyperExecBridge.verifyActionCausality("tap", staticDelta, 100L, 100L).verdict,
        )

        val modalDelta = SolHyperExecBridge.TileDeltaReport(classification = "POPUP_MODAL", outerDimRatio = 0.8f)
        assertEquals(
            "POPUP_INTERCEPTED",
            SolHyperExecBridge.verifyActionCausality("tap", modalDelta, 100L, 101L).verdict,
        )

        val shimmerDelta = SolHyperExecBridge.TileDeltaReport(classification = "LOADING_SHIMMER", settledReady = false)
        val loadRes = SolHyperExecBridge.verifyActionCausality("tap", shimmerDelta, 100L, 100L)
        assertEquals("LOADING_IN_PROGRESS", loadRes.verdict)
        assertTrue(loadRes.recommendedWaitMs >= 200)

        val fullDelta = SolHyperExecBridge.TileDeltaReport(classification = "FULL_TRANSITION")
        assertEquals(
            "NAVIGATED_AWAY",
            SolHyperExecBridge.verifyActionCausality(
                action = "tap",
                tileDelta = fullDelta,
                preTreeHash = 1L,
                postTreeHash = 2L,
                prePkg = "com.taobao.taobao",
                postPkg = "com.eg.android.AlipayGphone",
                expectedPkg = "com.taobao.taobao",
            ).verdict,
        )
        assertEquals(
            "CAUSAL_CONFIRMED",
            SolHyperExecBridge.verifyActionCausality("tap", fullDelta, 1L, 2L, "com.a", "com.a", "com.a").verdict,
        )
    }

    @Test
    fun planningPreservesWholeGoalsWithoutGuessingTargetsOrDisclosingUnrelatedApps() {
        listOf(
            "不要打开淘宝，先在京东搜索工厂搬运机器人并对比价格",
            "先打开淘宝查看订单，然后在京东搜索无线耳机并对比价格",
            "请打开企业微信，查找研发部并汇总会议时间",
            "先用高德地图规划路线，然后用去哪儿搜索北京酒店",
            "在淘宝搜索并联机器人，然后整理链接",
        ).forEach { goal ->
            assertNull(goal, ai.sol.next.core.graph.SolInstantIntentLauncher.directAction(goal))
            val input = SolCodexTaskArchitect.buildPlannerRequestText(
                goal, "virtual", "com.unrelated.privateapp",
                SolCodexTaskArchitect.AppProbeResult(emptyList(), emptyList()), null, emptyList(), "",
            )
            assertTrue(input.contains("用户任务：$goal"))
            assertFalse(input.contains("com.unrelated.privateapp"))
        }
    }

    @Test
    fun jitSkillCompilerMaterializesBuiltInsCompilesCustomAndProtectsCore() {
        val tmpDir = Files.createTempDirectory("sol-jit-test").toFile()
        try {
            val jit = SolSkillJitCompiler(termuxEnv = null, skillsRootProvider = { tmpDir })
            val builtIns = jit.ensureBuiltInSkills()
            val ids = builtIns.map { it.id }.toSet()
            assertTrue(ids.containsAll(setOf("sdcard-radar", "data-forge", "doc-digest", "local-web-studio")))
            assertTrue(File(tmpDir, "sdcard-radar.py").isFile)
            assertTrue(File(tmpDir, "registry.json").isFile)
            assertTrue(jit.formatCatalog().contains("sdcard-radar"))

            // Compile custom skill
            val (okCompile, msgCompile) = jit.compileSkill(
                rawId = "price_compare",
                runtime = "python3",
                description = "Compare vendor quotes",
                code = "import sys\nprint('ok', sys.argv[1:])",
            )
            assertTrue(okCompile)
            assertTrue(msgCompile.contains("price_compare"))
            assertTrue(File(tmpDir, "price_compare.py").isFile)
            assertTrue(jit.listSkills().any { it.id == "price_compare" && !it.builtIn && it.sha256.length == 64 })

            // Invalid ID & runtime rejected
            assertFalse(jit.compileSkill("../escape", "python3", "bad", "print(12345678)").first)
            assertFalse(jit.compileSkill("valid_id", "ruby", "bad", "puts 12345678").first)

            // Built-in protected; custom deletable
            assertFalse(jit.deleteSkill("sdcard-radar").first)
            assertTrue(jit.deleteSkill("price_compare").first)
            assertFalse(File(tmpDir, "price_compare.py").exists())

            // Safe shell quoting
            assertEquals("'hello'\"'\"'world; rm -rf /'", SolSkillJitCompiler.shellQuote("hello'world; rm -rf /"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun hyperSystemBusThermalGovernorAndMcpExposuresWorkCorrectly() {
        val turbo = SolHyperSystemBus.computeThermalPacing(PowerManager.THERMAL_STATUS_NONE, 85, charging = false)
        assertEquals("TURBO", turbo.mode)
        assertEquals(30, turbo.recommendedCaptureFps)

        val balancedLowBat = SolHyperSystemBus.computeThermalPacing(PowerManager.THERMAL_STATUS_NONE, 12, charging = false)
        assertEquals("BALANCED", balancedLowBat.mode)
        assertEquals(12, balancedLowBat.recommendedCaptureFps)

        val chargingLowBat = SolHyperSystemBus.computeThermalPacing(PowerManager.THERMAL_STATUS_NONE, 12, charging = true)
        assertEquals("TURBO", chargingLowBat.mode)

        val cool = SolHyperSystemBus.computeThermalPacing(PowerManager.THERMAL_STATUS_SEVERE, 90, charging = true)
        assertEquals("THERMAL_COOL", cool.mode)
        assertEquals(4, cool.recommendedCaptureFps)

        val snap = SolHyperSystemBus.HyperContextSnapshot(
            virtualScreenActive = true,
            adminGrantedCount = 10,
            adminTotalCount = 10,
            hasAllFilesAccess = true,
            termuxToolsCount = 24,
            jitSkillsCount = 4,
            thermal = turbo,
        )
        val brief = snap.formatCompactBrief()
        assertTrue(brief.contains("TURBO"))
        assertFalse(brief.contains("quote.xlsx"))
        assertFalse(brief.contains("近期活跃"))
        assertFalse(brief.contains("最近下载"))
        assertTrue(snap.javaClass.declaredFields.none { it.type == String::class.java || it.type == List::class.java })
        assertTrue(brief.contains("10/10"))

        val toolsJson = SolEmbeddedAgentRuntime.buildMcpToolsList().toString()
        assertTrue(toolsJson.contains("sol_jit_skill"))
        assertTrue(toolsJson.contains("sol_hyper_context"))

        val devPrompt = SolEmbeddedAgentRuntime.buildDeveloperInstructions(
            systemPrompt = "test",
            mediaStatus = "",
            liveTaskSummary = "",
            termuxBrief = "python3 ready",
            hyperContextBrief = brief,
        )
        assertTrue(devPrompt.contains("sol_jit_skill"))
        assertTrue(devPrompt.contains("sol_hyper_context"))
        assertFalse(devPrompt.contains("quote.xlsx"))

        val architectReq = SolCodexTaskArchitect.buildPlannerRequestText(
            goal = "分析刚下载的报价单",
            kernelLabel = "后台独立虚拟屏内核",
            foregroundPkg = "ai.sol.next",
            appProbe = SolCodexTaskArchitect.AppProbeResult(emptyList(), emptyList()),
            sysAudit = null,
            termuxTools = listOf("python3", "bun"),
            existingBrief = "",
            hyperContextBrief = brief,
        )
        assertFalse(architectReq.contains("quote.xlsx"))
        assertTrue(architectReq.contains("Sol Hyper System Bus"))
    }
}
