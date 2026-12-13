package ai.sol.next.core.graph

import ai.sol.next.core.agent.HostedGameEntry
import org.junit.Assert.*
import org.junit.Test

class GameLaunchIntentTest {
    @Test fun naturalPlayRequestsKeepTheGameAndRoundCount() {
        for(text in listOf("玩一把问道","我让他玩一把问道","请你帮我玩一局问道手游","你给我玩两把《森林探险》")) {
            val game=SolInstantIntentLauncher.gameRequest(text)
            assertNotNull(text,game)
            assertEquals(text,game!!.originalTask)
            assertFalse(SolInstantIntentLauncher.isGameExplanation(text))
            assertTrue(text,SolInstantIntentLauncher.plan(text,"ai.sol.next") is SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm)
        }
        assertEquals("一把",SolInstantIntentLauncher.gameRequest("我让他玩一把问道")!!.rounds)
        assertEquals("两把",SolInstantIntentLauncher.gameRequest("你给我玩两把《森林探险》")!!.rounds)
        assertEquals("森林探险",SolInstantIntentLauncher.gameRequest("你给我玩两把《森林探险》")!!.appQuery)
    }
    @Test fun installedAppResolverGetsTheExplicitNameOfAnUnlistedGame() {
        val p=SolInstantIntentLauncher.plan("玩三轮《星际拼图实验室》","ai.sol.next")
        assertTrue(p is SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm)
        p as SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertEquals("星际拼图实验室",p.app)
        assertEquals("",p.searchDeepLinkQuery)
        assertTrue(p.label.contains("三轮"))
    }
    @Test fun knownAliasesUseOneAppLaunchAndNeverFinishTheGameAtLaunch() {
        val p=SolInstantIntentLauncher.plan("玩一把问道","ai.sol.next") as SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertEquals("问道手游",p.app)
        assertNull(SolInstantIntentLauncher.plan("我让他玩一把问道","com.gbits.atm"))
        assertEquals("com.gbits.atm",SolInstantIntentLauncher.leadingApp("玩一把问道",true)!!.pkg)
        val request=SolInstantIntentLauncher.gameRequest("玩一把问道，然后帮我完成师门任务")!!
        assertEquals("问道",request.appQuery)
        assertEquals("玩一把问道，然后帮我完成师门任务",request.originalTask)
    }
    @Test fun gameQuestionsRemainQuestions() {
        for(text in listOf("问道怎么玩","问道攻略","怎么玩一把问道","如何玩一把问道","请介绍问道玩法","玩一把问道攻略")) {
            assertNull(text,SolInstantIntentLauncher.gameRequest(text))
            assertTrue(text,SolInstantIntentLauncher.isGameExplanation(text))
            assertNull(text,SolInstantIntentLauncher.plan(text,"ai.sol.next"))
        }
        for(text in listOf("不要玩一把问道","玩一把问道，不要操作","玩一把游戏","打一个电话"))
            assertNull(text,SolInstantIntentLauncher.gameRequest(text))
    }
    @Test fun hostedGameRequestsStayInsideTheirHost() {
        val text="打开微信玩一把斗地主"
        assertNull(SolInstantIntentLauncher.gameRequest(text))
        assertEquals("com.tencent.mm",HostedGameEntry.parse(text)!!.packageName)
        val p=SolInstantIntentLauncher.plan(text,"ai.sol.next") as SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertEquals("微信",p.app)
    }
}
