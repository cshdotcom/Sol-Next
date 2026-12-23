// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.MobileQqLevel.Intent
import ai.sol.next.bridge.MobileQqLevel.Mode
import ai.sol.next.bg.VirtualAppRequest
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class MobileQqLevelTest {
    @Test fun personalDailyRequestsKeepTheRealAppAndOnlyTheRequestedActions() {
        val read = Intent(false, false)
        val perform = Intent(true, false)
        val claim = Intent(false, true)
        val both = Intent(true, true)
        val cases = listOf(
            "把今天QQ全套等级任务都做了，能领的也领了" to both,
            "QQ全套等级任务" to read,
            "帮我查查QQ等级任务进度" to read,
            "QQ个人等级加速任务清单" to read,
            "QQ等级任务，只领奖不做任务" to claim,
            "帮我做QQ全部等级任务，不花钱、不分享、不领奖" to perform,
            "帮我做QQ全套等级任务，不发消息、不分享、不付费、不领奖" to perform,
            "继续完成QQ等级任务并领取免费奖励" to both,
            "今天QQ等级任务清单" to read,
            "把QQ今天的等级加速任务都做完" to perform,
            "今天帮我把 QQ 的全部等级任务做完，能领的都领一下" to both,
            "继续做QQ等级日常任务，奖励先不要领" to perform,
            "帮我做完QQ个人等级的全部免费任务，奖励别领" to perform,
            "QQ 等级任务，能领取的奖励也帮我领取" to claim,
            "查看今天的QQ全套等级任务，能领的也别领" to read,
            "請幫我繼續完成ＱＱ個人等級加速任務，並領取免費獎勵" to both,
            "查查扣扣今日等级加速任务列表" to read,
            "帮我做一个QQ等级任务" to perform,
            "QQ全套等级任务，只领取已经完成的奖励" to claim,
        )
        for ((goal, scope) in cases) {
            assertEquals(goal, scope, MobileQqLevel.intent(goal))
            assertTrue(goal, MobileQqLevel.targetsApp(goal))
            assertEquals(goal, VirtualAppRequest("QQ", false), VirtualAppRequest.parse(goal, emptyList()))
        }
    }

    @Test fun claimOnlySelectsThePersonalAppEvenWhenAQualifierFollowsTheTaskName() {
        for (goal in listOf(
            "只领取QQ等级任务可领奖励", "只领取 QQ 等级任务的免费奖励，不做新任务",
            "帮我领取 QQ 等级任务已完成的奖励", "只领 QQ 等级任务的可领取奖励",
            "只领取 QQ 等级任务能领的免费奖励", "只领取 QQ 等级任务目前可领的奖励",
            "只领QQ等级任务中的签到奖励", "只領取ＱＱ等級任務的免費獎勵",
        )) {
            assertEquals(goal, Intent(false, true), MobileQqLevel.intent(goal))
            assertTrue(goal, MobileQqLevel.targetsApp(goal))
            assertEquals(goal, VirtualAppRequest("QQ", false),
                VirtualAppRequest.parse(goal, listOf("QQ邮箱", "QQ音乐", "QQ")))
        }
        for (goal in listOf("QQ等级任务助手", "QQ等级任务的免费奖励攻略", "如何领取QQ等级任务可领奖励")) {
            assertFalse(goal, MobileQqLevel.targetsApp(goal))
        }
    }

    @Test fun freeRewardsAreExplicitAndARestrictionStillWins() {
        for (goal in listOf(
            "帮我完成今天 QQ 全套等级任务，能领的免费奖励也领了，不花钱、不分享",
            "帮我全自主完成今天的QQ等级任务，能领取的免费奖励也领一下",
            "一键做完QQ等级任务，可领的免费奖励都领了",
            "请帮我在 QQ 里把今天的等级任务全部做完，并领取所有免费奖励，别分享，别花钱",
            "請幫我自動完成今日ＱＱ等級任務，能領的免費獎勵也領了",
            "把今天QQ全套等级任务全做完，顺便把能领的奖励领了",
        )) {
            assertEquals(goal, Intent(true, true), MobileQqLevel.intent(goal))
            assertTrue(goal, MobileQqLevel.targetsApp(goal))
            assertEquals(goal, VirtualAppRequest("QQ", false), VirtualAppRequest.parse(goal, emptyList()))
        }
        for (goal in listOf(
            "完成今天QQ全套等级任务，能领的免费奖励也别领",
            "帮我完成QQ全套等级任务，不要把能领的免费奖励也领了",
            "帮我做QQ等级任务，可领取的免费奖励都不要自动领取",
            "帮我做QQ等级任务，能领的免费奖励也领了，但不要替我领取",
            "只做QQ等级任务，免费奖励先不领",
            "帮我做QQ等级任务，免费奖励我自己领",
            "帮我做QQ等级任务并领奖，奖励留给我自己来领",
        )) assertEquals(goal, Intent(true, false), MobileQqLevel.intent(goal))
        for (goal in listOf(
            "QQ等级任务能领的免费奖励也领了吗",
            "今天QQ全套等级任务已经做完了，能领的免费奖励也领了",
            "能不能全自主完成QQ等级任务并领取免费奖励",
            "只看今天QQ的等级任务，能领的免费奖励也不要领",
        )) assertNotEquals(goal, Mode.EXECUTE, MobileQqLevel.mode(goal))
    }

    @Test fun questionsAndCompletionReportsNeverAuthorizeASecondClause() {
        for (goal in listOf(
            "可以帮我做QQ等级任务并领奖吗", "能不能做QQ等级任务，再领免费奖励",
            "QQ全套等级任务做完没，奖励领了吗？", "帮我查查QQ等级任务做完没有，能不能领奖",
            "QQ等级任务做完以后怎么领取奖励？", "QQ全套等级任务已经都做了，奖励也领了",
            "我今天做了QQ等级任务并领取了奖励", "请问完成QQ全套等级任务并领奖需要多久",
            "QQ等级任务是不是都做了", "QQ等级任务能领的也领了没",
            "你能帮我完成QQ等级任务并领奖", "您可以替我做QQ全套等级任务并领奖",
        )) assertNotEquals(goal, Mode.EXECUTE, MobileQqLevel.mode(goal))
    }

    @Test fun adviceSkillDevelopmentAndQuotedTasksAreNotLivePhoneRequests() {
        for (goal in listOf(
            "做一个QQ全套等级任务技能", "帮我开发可以做QQ等级任务并领奖的技能",
            "做个可以完成QQ个人等级任务的 skill", "QQ等级任务攻略", "写份完成QQ等级任务的教程",
            "帮我写能做QQ等级任务的程序", "能不能增加做QQ全套等级任务并领奖的能力",
            "教我完成QQ等级任务并领奖", "模拟完成QQ等级任务后领奖", "翻译“做QQ等级任务并领奖”",
            "在微信里告诉小王把QQ全套等级任务做了", "在淘宝搜索QQ全套等级任务",
            "幫我開發完成ＱＱ等級任務的技能", "给QQ音乐全套等级任务做个技能",
            "如果帮我做QQ全套等级任务并领奖", "做个QQ等级任务助手", "转告他帮我做QQ等级任务",
        )) {
            assertNull(goal, MobileQqLevel.intent(goal))
            assertFalse(goal, MobileQqLevel.targetsApp(goal))
            assertNull(goal, CliScreenPlan.forDispatch(goal, null))
        }
    }

    @Test fun explicitRestrictionsOutrankSuggestionsInOtherClauses() {
        for (goal in listOf(
            "做QQ全套等级任务，能领的也领了，但不要领奖",
            "QQ等级任务帮我做完，奖励都领一下，先别领任何奖励",
            "帮我做QQ等级任务并领取免费奖励，禁止领取",
            "帮我做QQ全部等级任务，不分享，奖励一个都不要领",
            "帮我完成QQ全部等级任务，奖励都领了，但不得领取",
        )) assertEquals(goal, Intent(true, false), MobileQqLevel.intent(goal))
        assertEquals(Intent(false, true), MobileQqLevel.intent("QQ等级任务只领奖，不做新任务"))
        assertEquals(Intent(false, true), MobileQqLevel.intent("QQ等级任务做完并领奖，任务我自己做"))
        assertEquals(Intent(false, false), MobileQqLevel.intent("QQ全套等级任务只查进度，暂时不要做也不要领奖"))
    }

    @Test fun queriesAreNotPermissionToPerformOrClaim() {
        for (goal in listOf(
            "看看我的 QQ 等级", "打开QQ等级任务", "我的qq几级了", "查看 QQ 活跃天数",
            "QQ等级任务完成了没", "帮我查一下 QQ 等级任务哪些可以领取？",
            "查QQ等级奖励领取规则", "QQ等级任务领取条件",
            "查QQ等级任务完成条件", "告诉我QQ等级任务完成的条件", "仅告诉我QQ等级任务做完还要多久",
            "QQ等级任务都做完了没", "我今天QQ等级任务做完了", "QQ等级任务领取资格", "QQ等级任务做完了",
            "只看ＱＱ等級任務進度，別領獎", "查扣扣活跃天数",
            "只看QQ等级任务，禁止自动做任务和领取", "QQ 等级任务，不要再帮我去做，也别领奖",
            "在 QQ 里查今天的等级加速进度，不要自动领取", "QQ 等级任务奖励领取了吗",
        )) {
            assertEquals(goal, Intent(false, false), MobileQqLevel.intent(goal))
            assertEquals(goal, Mode.READ_ONLY, MobileQqLevel.mode(goal))
            assertTrue(goal, "只读" in CliScreenPlan.forDispatch(goal, null)!!.briefing)
        }
    }

    @Test fun doingAndClaimingAreIndependentlyScoped() {
        for (goal in listOf(
            "打开QQ做等级任务", "帮我完成今天的 QQ 等级加速任务", "在qq里执行升级任务",
            "做完 QQ 等级任务，不要领奖", "把QQ等级任务都做了，别帮我自动领取",
            "打开QQ，查看等级任务，然后做免费任务，不要付费",
            "請幫我完成ＱＱ等級任務，別領獎", "帮我把QQ等级任务都给完成了",
            "打开扣扣做等级任务", "QQ等级任务做完，不要打开浏览器",
        )) {
            assertEquals(goal, Intent(true, false), MobileQqLevel.intent(goal))
            assertEquals(goal, Mode.EXECUTE, MobileQqLevel.mode(goal))
        }
        assertEquals(Intent(false, true), MobileQqLevel.intent("只领取 QQ 等级任务的免费奖励，不做新任务"))
        assertEquals(Intent(false, true), MobileQqLevel.intent("只领QQ等级奖励"))
        assertEquals(Intent(false, true), MobileQqLevel.intent("只領取QQ等級獎勵，不做新任務"))
        assertEquals(Intent(true, true), MobileQqLevel.intent("帮我做 QQ 等级任务并领取免费奖励"))
        assertEquals(Intent(true, true), MobileQqLevel.intent("打开 QQ，完成等级加速任务，再领奖"))
        assertEquals(Intent(true, true), MobileQqLevel.intent("完成QQ等级任务后领取全部奖励"))
        assertTrue("不做新任务" in MobileQqLevel.briefing("帮我领取QQ等级奖励")!!)
        assertTrue("未授权领奖" in MobileQqLevel.briefing("做QQ等级任务")!!)
    }

    @Test fun dispatchUsesTheRealAppWithoutMistakingTheLevelGoalForTheAppName() {
        fun parse(goal: String) = VirtualAppRequest.parse(goal, listOf("qq音乐", "qq邮箱", "qq", "微信"))
        for (goal in listOf(
            "打开QQ做等级任务", "帮我打开 QQ 等级任务", "打开QQ后完成今天的等级任务",
            "帮我做QQ等级任务", "在qq里做等级加速任务", "查QQ等级", "只领QQ等级奖励",
            "进入QQ的活跃天数", "打开 QQ 的等级加速页面",
            "請幫我打開ＱＱ做等級任務", "查看扣扣等級",
            "打开QQ进入我的等级页面", "打开ＱＱ，查看等级任务",
        )) assertEquals(goal, VirtualAppRequest("QQ", false), parse(goal))
        assertEquals(VirtualAppRequest("QQ", true), parse("打开QQ"))
        assertEquals(VirtualAppRequest("QQ音乐", true), parse("打开QQ音乐"))
        assertEquals(VirtualAppRequest("QQ等级任务助手", true), parse("打开QQ等级任务助手"))
        assertEquals(VirtualAppRequest("样例甲", false), parse("打开样例甲，查看QQ等级"))
        assertEquals(VirtualAppRequest("", false), parse("不要打开QQ做等级任务"))
        assertEquals(VirtualAppRequest("", false), parse("打开QQ做等级任务？"))
        assertNull(parse("搜索QQ等级任务"))
        assertNull(parse("点击QQ等级"))
    }

    @Test fun unrelatedRequestsStayOnTheirUsualPath() {
        for (goal in listOf(
            "打开QQ", "打开QQ看未读消息", "查QQ群等级", "QQ音乐等级任务", "打开QQ邮箱查看等级",
            "做QQ飞车等级任务", "查询QQ会员等级", "看看我的淘宝等级任务",
            "如何完成QQ等级任务", "写一个QQ等级任务脚本", "另外提高他处理QQ 等级任务的能力",
            "不要打开QQ做等级任务", "別幫我打開ＱＱ領取等級獎勵", "QQ音樂等級任務",
            "不要在QQ里做等级任务", "不要把QQ等级任务做了",
            "打开淘宝搜索QQ等级任务", "给朋友发消息说QQ等级任务完成了", "输入「完成QQ等级任务」",
        )) {
            assertNull(goal, MobileQqLevel.mode(goal))
            assertNull(goal, CliScreenPlan.forDispatch(goal, null))
        }
    }

    @Test fun dispatchPreservesOriginalCheckpointsWithoutAddingActions() {
        val clauses = listOf("打开QQ", "做等级任务", "不要领取")
        val goal = clauses.joinToString("，")
        val plan = CliScreenPlan.parse(goal, JsonArray(clauses.map { JsonPrimitive(it) }))!!
        val combined = CliScreenPlan.forDispatch(goal, plan)!!
        assertTrue(combined.briefing.startsWith(plan.briefing))
        assertSame(combined, CliScreenPlan.forDispatch(goal, combined))
        assertEquals(clauses.map { "核对「$it」" },
            SolWorkbenchCliEngine.extractCodexBlueprintMilestones(combined.briefing))
        assertTrue("未授权领奖" in combined.briefing)
        assertTrue("勿重复提交" in combined.briefing)
        val ordinaryGoal = "打开设置，读取页面"
        val ordinary = CliScreenPlan.parse(ordinaryGoal, JsonArray(ordinaryGoal.split("，").map { JsonPrimitive(it) }))!!
        assertSame(ordinary, CliScreenPlan.forDispatch(ordinaryGoal, ordinary))
    }

    @Test fun bothCliEntrypointsKeepLevelTasksOnOneAccountAndOneScreen() {
        val web = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "medium", 34567, File("workspace").absoluteFile)
            .single { it.startsWith("developer_instructions=") }
        val native = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "")
        for (prompt in listOf(web, native)) {
            assertTrue(MobileQqLevel.CLI_RULE in prompt)
            assertTrue("qq-level-tasks" in prompt)
            assertTrue("Keep QQ personal level tasks on one screen." in prompt)
            assertTrue("Queries are read-only." in prompt)
        }
    }

    @Test fun onlyAvailableCliToolsAndPersonalLevelAreRequested() {
        val tools = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertFalse("task_note" in tools)
        assertTrue("sol_vscreen_step" in tools)
        for (goal in listOf("僅查詢ＱＱ個人等級，不是會員等級", "只看QQ等级任务，排除QQ会员等级", "只查询QQ等级任务，做完了吗")) {
            assertEquals(goal, Intent(false, false), MobileQqLevel.intent(goal))
            val prompt = CliScreenPlan.forDispatch(goal, null)!!.briefing
            assertTrue("sol_vscreen_step" in prompt && "task_note" !in prompt)
        }
        assertTrue(MobileQqLevel.targetsApp("僅查詢ＱＱ個人等級，不是會員等級"))
        assertNull(MobileQqLevel.intent("查看QQ个人等级和会员等级"))
        assertNull(MobileQqLevel.intent("不要看QQ會員等級"))
    }
}
