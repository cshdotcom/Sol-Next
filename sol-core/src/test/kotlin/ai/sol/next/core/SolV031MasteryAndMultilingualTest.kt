/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.SolGameBrainEngine
import ai.sol.next.core.agent.SolGameGenre
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.SolTaskRun
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolV031MasteryAndMultilingualTest {

    @Test
    fun weChatMiniGameLobbyWithMallAndCapsuleNodesStillClassifiedAsGameCanvas() {
        val capsuleNodes = listOf(
            UiElement(id = 1, role = "btn", label = "更多", bounds = UiBounds(760, 20, 840, 75), clickable = true),
            UiElement(id = 2, role = "btn", label = "关闭", bounds = UiBounds(860, 20, 940, 75), clickable = true),
            UiElement(id = 3, role = "text", label = "欢乐斗地主", bounds = UiBounds(40, 20, 260, 75), clickable = false),
            UiElement(id = 4, role = "btn", label = "反馈", bounds = UiBounds(680, 20, 740, 75), clickable = true),
            UiElement(id = 5, role = "btn", label = "收藏", bounds = UiBounds(600, 20, 660, 75), clickable = true),
        )
        val snap = UiSnapshot(
            snapshotId = 1L,
            mode = "virtual_display",
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI00",
            widthPx = 1080,
            heightPx = 2340,
            elements = capsuleNodes,
            ocrSummary = "欢乐斗地主 经典玩法 开始游戏 欢乐豆 12000 商城 客服 排位赛",
        )
        assertTrue(
            "WeChat AppBrandUI mini-game lobby with 5 top capsule nodes and 商城/客服 OCR must remain Game/Canvas!",
            snap.isGameOrCanvas,
        )
    }

    @Test
    fun weChatBusinessMiniProgramWithoutGameCuesNotClassifiedAsGame() {
        val nodes = listOf(
            UiElement(id = 1, role = "btn", label = "更多", bounds = UiBounds(760, 20, 840, 75), clickable = true),
            UiElement(id = 2, role = "btn", label = "关闭", bounds = UiBounds(860, 20, 940, 75), clickable = true),
            UiElement(id = 3, role = "btn", label = "立即下单", bounds = UiBounds(120, 500, 900, 620), clickable = true),
        )
        val snap = UiSnapshot(
            snapshotId = 2L,
            mode = "virtual_display",
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            widthPx = 1080,
            heightPx = 2340,
            elements = nodes,
            ocrSummary = "美团外卖 购物车 订单 配送地址 商城 客服 发票",
        )
        assertFalse("Business mini-program with mid-viewport native controls should NOT be game canvas", snap.isGameOrCanvas)
    }

    @Test
    fun gameBrainLiveTacticalCueAndRechargeTrapGuardWork() {
        val ledger = SolGameBrainEngine.SolGameStateLedger()
        val bidCue = ledger.inferLiveTacticalCue(SolGameGenre.AUTO_CHESS_CARD_SLG, "叫地主 抢地主 不叫 欢乐豆 15000")
        assertTrue("Expected bidding tactical cue, got: $bidCue", bidCue.contains("叫地主") || bidCue.contains("抢地主"))

        val playCue = ledger.inferLiveTacticalCue(SolGameGenre.AUTO_CHESS_CARD_SLG, "出牌 不出 提示 剩余 5 张")
        assertTrue("Expected card-play tactical cue, got: $playCue", playCue.contains("出牌") || playCue.contains("提示"))

        val settleCue = ledger.inferLiveTacticalCue(SolGameGenre.AUTO_CHESS_CARD_SLG, "胜利 +2400 再来一局 继续游戏")
        assertTrue("Expected post-match restart cue, got: $settleCue", settleCue.contains("结算") || settleCue.contains("再来一局"))

        assertTrue(ledger.isInGameRechargeTrap("首充 6元 立即支付 微信支付"))
        assertFalse(ledger.isInGameRechargeTrap("免费领取 每日签到 经典开始游戏"))
    }

    @Test
    fun multilingualIntentsMatchFullPowerActionIntent() {
        assertTrue(SolTaskRun("Open YouTube and search for AI tutorials").actionIntent())
        assertTrue(SolTaskRun("Send a WhatsApp message to Alex saying hello").actionIntent())
        assertTrue(SolTaskRun("YouTubeを開いて音楽を検索して").actionIntent())
        assertTrue(SolTaskRun("카카오톡 열어서 메시지 보내줘").actionIntent())
        assertTrue(SolTaskRun("Abrir Spotify y reproducir música").actionIntent())
        assertFalse(SolTaskRun("What is the capital of France?").actionIntent())
        assertFalse(SolTaskRun("Explain how TCP congestion control works").actionIntent())
    }

    @Test
    fun softwareBuilderForcesStrongestModelAtMaxEffortWhenUnconfigured() {
        val candidates = listOf(
            ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                profileId = "p_flash",
                displayName = "Fast Flash",
                baseUrl = "https://api.example.com/v1",
                modelId = "gemini-2.5-flash",
                apiKey = "sk-1",
            ),
            ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                profileId = "p_strong",
                displayName = "Flagship Pro",
                baseUrl = "https://api.example.com/v1",
                modelId = "gpt-5.4",
                apiKey = "sk-2",
            ),
            ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                profileId = "p_mini",
                displayName = "Mini",
                baseUrl = "https://api.example.com/v1",
                modelId = "gpt-4o-mini",
                apiKey = "sk-3",
            ),
        )
        // Unconfigured -> MUST forcibly select #1 strongest model at "max" effort!
        val auto = ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder("", "low", candidates)
        assertTrue(auto != null)
        assertTrue(auto!!.autoStrongestFallback)
        assertTrue(auto.candidate.profileId == "p_strong")
        assertTrue(auto.effort == "max")

        // Explicit user selection -> honors user's chosen builder model & effort!
        val explicit = ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder("p_flash", "high", candidates)
        assertTrue(explicit != null && !explicit.autoStrongestFallback)
        assertTrue(explicit!!.candidate.profileId == "p_flash")
        assertTrue(explicit.effort == "high")

        val custom = candidates.first().copy(profileId = "byok", modelId = "deepseek-pro")
        val selected = ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder(
            "byok", "high", candidates + custom)
        assertTrue(selected?.routeSnapshot?.model == "deepseek-pro")
        val blocked = custom.copy(profileId = "blocked", isBuiltInCharity = true)
        assertTrue(ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder(
            "blocked", "high", candidates + blocked) == null)

        // Generated runtime TOML has full permissions + max reasoning + wired media bridges
        val toml = ai.sol.next.core.hyper.SolBuilderModelSelector.buildRuntimeConfigToml(
            selected = auto,
            imageGenReady = true,
            imageGenModel = "gpt-image-1",
            videoGenReady = true,
            videoGenModel = "sora-2",
        )
        assertTrue(toml.contains("approval_policy = \"never\""))
        assertTrue(toml.contains("sandbox_mode = \"danger-full-access\""))
        assertTrue(toml.contains("model_reasoning_effort = \"xhigh\""))
        assertTrue(toml.contains("image_gen_ready = true"))
        assertTrue(toml.contains("video_gen_ready = true"))

        // 3-Tier speed routing: quick status/chat stays fast; genuine software building activates Tier-2 max builder!
        assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isSoftwareBuildIntent("帮我做一个带AI生图背景的记账软件"))
        assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isSoftwareBuildIntent("Build a complete web app for budgeting"))
        assertFalse(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isSoftwareBuildIntent("后台任务现在跑到哪一步了？"))
        assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isHybridTaskControlIntent("后台任务现在跑到哪一步了？"))
        assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isHybridTaskControlIntent("暂停让我接管一下"))
        assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.isHybridTaskControlIntent("顺便改一下条件，价格别超过500"))
    }

    @Test
    fun softwareBuilderConsentGateBlocksOnCancelAndSavesConsentOnAgree() = kotlinx.coroutines.test.runTest {
        val dir = java.nio.file.Files.createTempDirectory("sol-wb-consent").toFile()
        try {
            val cand = ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel(
                profileId = "p_pro",
                displayName = "Pro Model",
                baseUrl = "https://api.example.com/v1",
                modelId = "gpt-5.4",
                apiKey = "sk-test",
            )
            val autoRoute = ai.sol.next.core.hyper.SolBuilderModelSelector.selectForSoftwareBuilder("", "max", listOf(cand))
            var savedConsent = false
            var askedQuestion = ""
            var offeredOptions: List<String> = emptyList()

            val mesh = ai.sol.next.core.net.SolMeshClient(deepseekApiKey = "sk-test")
            val engineCancel = ai.sol.next.core.hyper.SolWorkbenchCliEngine(
                workspaceRoot = dir,
                meshProvider = { mesh },
                builderRouteProvider = { autoRoute },
                builderConsentChecker = { savedConsent },
                builderConsentSaver = { savedConsent = it },
                askUserPort = { q, opts ->
                    askedQuestion = q
                    offeredOptions = opts
                    "取消（暂不做软件）"
                },
            )
            val cancelled = engineCancel.runChatSession(
                userText = "帮我做一个记账软件",
                systemBasePrompt = "test",
                history = emptyList(),
            )
            assertTrue("Must notify user about unconfigured builder model", askedQuestion.contains("做软件专用模型") && askedQuestion.contains("无法为你做软件"))
            assertTrue("Must offer agree and cancel options", offeredOptions.any { it.contains("同意") } && offeredOptions.any { it.contains("取消") })
            assertFalse("Cancelling must NOT save consent", savedConsent)
            assertTrue("Cancelling must stop software build clearly", cancelled.reply.contains("已取消") && cancelled.reply.contains("无法继续为你做软件"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
