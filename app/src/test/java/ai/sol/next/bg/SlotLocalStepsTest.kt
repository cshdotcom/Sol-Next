// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.LocalActionRanker
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.LocalScreenAgent.Outcome
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SlotLocalStepsTest {
    private val policy = SolSensitiveGuard.SensitivePolicy()
    private val parts = checkNotNull(LocalScreenAgent.sequence("打开日历，读取页面，再打开时钟，读取页面"))
    private val packages = mapOf("日历" to "test.calendar", "时钟" to "test.clock")

    @Test fun explicitVirtualScreenAndCourtesyPrefixesPreserveTheGoalAndApp() {
        for (goal in listOf("在虚拟屏上打开日历，读取页面", "麻烦你帮我在虚拟屏里打开日历，读取页面",
            "请你替我在手机上打开日历，读取页面", "先打开日历，读取页面")) {
            val plan = checkNotNull(SlotLocalSteps.parse(goal)) { goal }
            assertEquals(goal, plan.goal)
            assertEquals(parts.first().steps, plan.steps)
            assertTrue(goal, SlotLocalSteps.eligible(plan))
            assertNull(goal, SlotLocalSteps.searchOnly(plan))
        }
        assertNull(SlotLocalSteps.parse("在虚拟屏上不要打开日历，读取页面"))
        assertNull(SlotLocalSteps.parse("请解释在虚拟屏上打开日历，读取页面"))
    }

    @Test fun scopedMultiAppSeriesKeepsBothAppsOnTheOwnedDisplay() {
        val scoped = checkNotNull(SlotLocalSteps.sequence(
            "请帮我在虚拟屏上打开日历，读取页面，再打开时钟，读取页面",
        ))
        assertEquals(2, scoped.size)
        assertEquals(listOf("日历", "时钟"), scoped.map { it.steps.first().target })
        assertEquals(4, scoped.sumOf { it.steps.size })
        assertNull(SlotLocalSteps.sequence("在虚拟屏上如果打开日历，再打开时钟，读取页面"))
    }

    @Test fun dedicatedSearchRequiresOneCompleteUnconditionalRequest() {
        for ((goal, term) in listOf(
            "在虚拟屏上打开淘宝搜索耳机" to "耳机", "请帮我在淘宝上搜索微信" to "微信",
            "麻烦打开日历后搜索开会" to "开会", "打开京东，然后搜索 USB C" to "USB C",
            "please open Maps and search for Central Park" to "Central Park",
            "Search for Coffee" to "Coffee", "搜一下天文" to "天文", "检索周末" to "周末",
        )) {
            val plan = checkNotNull(SlotLocalSteps.parse(goal)) { goal }
            assertEquals(goal, term, SlotLocalSteps.searchOnly(plan))
            assertFalse(goal, SlotLocalSteps.eligible(plan))
            if (plan.steps.size == 2) assertEquals(goal, term, plan.directQuery)
            else assertNull(goal, plan.directQuery)
        }
        for (goal in listOf("打开淘宝，不要搜索耳机", "打开淘宝不要搜索耳机", "只说如何搜索耳机",
            "在虚拟屏上打开淘宝，搜索耳机吗？", "搜索耳机如果没有就返回", "搜索耳机并读取页面",
            "在淘宝里搜索耳机并点击第一个", "搜索耳机，帮我分析前三名", "打开淘宝，搜索耳机，付款",
            "open Maps, do not search for Coffee", "search for Coffee if available", "search for Coffee and tap Home")) {
            val plan = SlotLocalSteps.parse(goal)
            assertNull(goal, plan?.directQuery)
            assertNull(goal, SlotLocalSteps.searchOnly(plan))
            assertFalse(goal, SlotLocalSteps.eligible(plan))
        }
    }

    @Test fun aSearchWithMoreStepsCannotFinishAtSearchOrUseDirectLaunch() {
        for (goal in listOf("打开淘宝，搜索耳机，读取页面", "打开淘宝搜索耳机后查看页面",
            "点击商场，然后搜索耳机", "open Maps, search for Coffee, read screen")) {
            val plan = checkNotNull(SlotLocalSteps.parse(goal)) { goal }
            assertTrue(goal, SlotLocalSteps.eligible(plan))
            assertNull(goal, plan.directQuery)
            assertNull(goal, SlotLocalSteps.searchOnly(plan))
        }
    }

    @Test fun singleStepWorksWithDedicatedSearchAndOpenLeftAlone() {
        for (goal in listOf("读取页面", "点击日程", "返回", "确认显示日程", "打开日历，读取页面")) {
            assertTrue(goal, SlotLocalSteps.eligible(LocalScreenAgent.parse(goal)))
        }
        for (goal in listOf("打开日历", "搜索日程", "打开日历，搜索日程", "帮我安排一次旅行")) {
            assertFalse(goal, SlotLocalSteps.eligible(LocalScreenAgent.parse(goal)))
        }
    }

    private class TwoApps : OsDriverPort {
        var pkg = "test.calendar"
        var reads = 0L
        val started = mutableListOf<String>()
        override fun isConnected() = true
        override fun currentForegroundPackage() = pkg
        override fun readUiGraphSummary() = ""
        override suspend fun tap(xNorm: Int, yNorm: Int): String = error("unexpected tap")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = error("unexpected swipe")
        override suspend fun openApp(query: String): String = error("launch must be claimed by the slot")
        override suspend fun globalAction(action: String): String = error("unexpected action")
        override suspend fun awaitForegroundChange(timeoutMs: Long): Unit = error("no need to wait for current data")
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
            check(!includeAnnotatedImage && !encodeImage)
            val title = if (pkg == "test.calendar") "本月日程" else "世界时间"
            return UiSnapshot(++reads, 7, pkg = pkg, activity = "Main", elements =
                listOf(title, "更多信息").mapIndexed { i, label ->
                    UiElement(i + 1, "text", label, bounds = UiBounds(100, i * 100 + 50, 650, i * 100 + 120))
                })
        }
    }

    @Test fun twoAppsUseOneDisplayTwoReadbacksAndOneAdditionalLaunch() = runBlocking {
        val port = TwoApps()
        val progress = mutableListOf<String>()
        val result = SlotLocalSteps.runSeries(parts, port.pkg, 7, packages::get, policy, { true },
            { progress += it }, { app, expected ->
                port.started += app
                port.pkg = expected
                true
            }) { part, expected, step ->
            LocalScreenAgent.run(part, port, LocalActionRanker(), policy, expected, 7, true, step = step)
        }
        assertTrue(result.reply, result.verified)
        assertEquals(4, result.completed)
        assertTrue(result.reply.contains("本月日程"))
        assertTrue(result.reply.contains("世界时间"))
        assertEquals(listOf("时钟"), port.started)
        assertEquals(2L, port.reads)
        assertTrue(progress.last().startsWith("4/4"))
    }

    @Test fun invalidDisplayTargetOrPackageIsRejectedBeforeAnyLeg() = runBlocking {
        for ((initial, id, names) in listOf(
            Triple("test.calendar", 0, packages), Triple("test.wrong", 7, packages),
            Triple("test.calendar", 7, packages - "时钟"), Triple("test.calendar", 7, packages + ("时钟" to "com.android.systemui"))
        )) {
            val result = SlotLocalSteps.runSeries(parts, initial, id, names::get, policy,
                { true }, {}, { _, _ -> error("unexpected launch") }) { _, _, _ -> error("unexpected leg") }
            assertFalse(result.verified)
        }
    }

    @Test fun noSecondLaunchAfterLostScreenUnknownDispatchOrTakeover() = runBlocking {
        for (issue in listOf("display", "package", "stopped", "missing", "uncertain")) {
            var owns = true
            val result = SlotLocalSteps.runSeries(parts, "test.calendar", 7, packages::get,
                policy, { owns }, {}, { _, _ -> error("unexpected start after $issue") }) { _, pkg, _ ->
                if (issue == "stopped") owns = false
                if (issue == "missing") null else Outcome(issue != "uncertain", "result", 2,
                    if (issue == "display") 8 else 7, packageName = if (issue == "package") "wrong" else pkg)
            }
            assertFalse(result.verified)
            assertFalse(result.canContinue)
        }
    }

    @Test fun laterMissCanHandOffOnlyTheUnfinishedClauseInItsActualApp() = runBlocking {
        val result = SlotLocalSteps.runSeries(parts, "test.calendar", 7, packages::get,
            policy, { true }, {}, { _, _ -> true }) { _, pkg, _ ->
            if (pkg == "test.calendar") Outcome(true, "已读取日程", 2, 7)
            else Outcome(false, "未读取时钟", 1, 7, true, "已打开时钟", pkg)
        }
        val next = checkNotNull(LocalScreenAgent.continuation(parts.flatMap { it.steps }, result))
        assertEquals("test.clock", next.packageName)
        assertEquals(3, next.completed)
        assertEquals(7, next.displayId)
        assertTrue(next.report("已读取时间").contains("已读取日程"))
        assertFalse(next.remaining.contains("打开"))
    }
}
