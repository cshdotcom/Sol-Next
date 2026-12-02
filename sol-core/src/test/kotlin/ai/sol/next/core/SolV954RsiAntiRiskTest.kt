package ai.sol.next.core

import ai.sol.next.core.hyper.SolHumanAntiRiskEngine
import ai.sol.next.core.hyper.SolSkillBookEngine
import ai.sol.next.core.rsi.SolUniversalRsiSkillAtlas
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SolV954RsiAntiRiskTest {

    @Test
    fun mainstreamAppAndUniversalBehaviorRsiSkillsCoverAllKeyWorkflows() {
        assertTrue(SolUniversalRsiSkillAtlas.UNIVERSAL_BEHAVIORS.size >= 12)
        assertTrue(SolUniversalRsiSkillAtlas.MAINSTREAM_APP_SKILLS.size >= 24)

        val wechatSkill = SolUniversalRsiSkillAtlas.matchAppSkill("帮我玩微信小程序里的小游戏", "com.tencent.mm")
        assertNotNull(wechatSkill)
        assertEquals("app_wechat", wechatSkill?.id)

        val taobaoSkill = SolUniversalRsiSkillAtlas.matchAppSkill("在淘宝搜机械键盘按销量排序", "com.taobao.taobao")
        assertNotNull(taobaoSkill)
        assertEquals(SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT, taobaoSkill?.riskTier)

        val behaviors = SolUniversalRsiSkillAtlas.matchUniversalBehaviors("在小红书生成图片发布笔记并加话题", topK = 2)
        assertTrue(behaviors.any { it.id == "rsi_create_publish" })

        val block = SolUniversalRsiSkillAtlas.formatAdaptiveRsiBlock("接管这个微信小程序游戏帮我玩完", "com.tencent.mm")
        assertTrue(block.contains("RSI"))
        assertTrue(block.contains("禁止过拟合"))

        // Integrated into SolSkillBookEngine Turn-0 progressive disclosure
        val skillBook = SolSkillBookEngine()
        val turn0 = skillBook.formatMatchedPlaybookBlock("去拼多多比价最便宜的蓝牙耳机", "com.xunmeng.pinduoduo")
        assertTrue(turn0.contains("拼多多"))
        assertTrue(turn0.contains("泛化搜索"))
    }

    @Test
    fun humanAntiRiskEngineIsFastNonMetronomicAndStrictlyBounded() {
        assertEquals(SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT, SolHumanAntiRiskEngine.classifyRiskTier("com.taobao.taobao"))
        assertEquals(SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT, SolHumanAntiRiskEngine.classifyRiskTier("com.MobileTicket"))
        assertEquals(SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL, SolHumanAntiRiskEngine.classifyRiskTier("tv.danmaku.bili"))
        assertEquals(SolHumanAntiRiskEngine.RiskTier.LOW_UTILITY, SolHumanAntiRiskEngine.classifyRiskTier("com.android.settings"))

        val rng = Random(42)
        val strictDelays = (1..25).map { SolHumanAntiRiskEngine.sampleInterActionDelayMs("com.taobao.taobao", rng = rng) }
        val lowDelays = (1..25).map { SolHumanAntiRiskEngine.sampleInterActionDelayMs("com.android.settings", rng = rng) }
        // Non-metronomic entropy check: must NOT produce constant intervals!
        assertTrue("Expected varied human delays, got distinct=${strictDelays.toSet().size}", strictDelays.toSet().size >= 8)
        // Faster where safe: low-risk utility apps average significantly faster than strict anti-bot apps
        assertTrue(lowDelays.average() < strictDelays.average())
        // Fast overall: even strict anti-bot apps stay well below legacy 500ms fixed sleeps
        assertTrue(strictDelays.average() < 240.0)

        // 2D Gaussian dispersion stays 100% strictly inside widget rect bounds
        for (i in 1..40) {
            val (px, py) = SolHumanAntiRiskEngine.sampleBoundedPointPx(100, 200, 300, 280, rng)
            assertTrue("x=$px out of safe inner rect", px in 105f..295f)
            assertTrue("y=$py out of safe inner rect", py in 205f..275f)
        }

        // Human tap duration & Fitts's Law curved swipe
        val tapDurs = (1..20).map { SolHumanAntiRiskEngine.sampleTapDurationMs("com.xingin.xhs", rng) }
        assertTrue(tapDurs.all { it in 34L..92L })
        assertTrue(tapDurs.toSet().size >= 6)

        val (swipeDur, swipeArc) = SolHumanAntiRiskEngine.sampleSwipeDynamics(720f, 260L, "com.ss.android.ugc.aweme", rng)
        assertTrue(swipeDur in 165L..950L)
        assertTrue(kotlin.math.abs(swipeArc) in 0.025f..0.07f)
    }
}
