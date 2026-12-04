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
        // Deterministic ergonomic pacing (zero anti-bot evasion/randomization):
        assertEquals(1, strictDelays.toSet().size)
        assertEquals(1, lowDelays.toSet().size)
        // Faster where safe: lightweight utility apps settle faster than complex dynamic apps
        assertTrue(lowDelays.average() < strictDelays.average())
        // Fast overall: stays well below legacy 500ms fixed sleeps
        assertTrue(strictDelays.average() < 240.0)

        // Exact widget center targeting (zero randomized coordinate jitter)
        for (i in 1..10) {
            val (px, py) = SolHumanAntiRiskEngine.sampleBoundedPointPx(100, 200, 300, 280, rng)
            assertEquals(200f, px, 0.01f)
            assertEquals(240f, py, 0.01f)
        }
        assertEquals(500 to 600, SolHumanAntiRiskEngine.sampleJitteredNormPoint(500, 600, radius = 4, rng = rng))

        // Deterministic ergonomic tap duration & straight Fitts-scaled swipe
        val tapDurs = (1..10).map { SolHumanAntiRiskEngine.sampleTapDurationMs("com.xingin.xhs", rng) }
        assertTrue(tapDurs.all { it in 34L..92L })
        assertEquals(1, tapDurs.toSet().size)

        val (swipeDur, swipeArc) = SolHumanAntiRiskEngine.sampleSwipeDynamics(720f, 260L, "com.ss.android.ugc.aweme", rng)
        assertTrue(swipeDur in 165L..950L)
        assertEquals(0f, swipeArc, 0.0001f)
    }
}
