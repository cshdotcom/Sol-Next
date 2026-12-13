package ai.sol.next.personal

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class AssistantBriefingTest {
    private val zone=ZoneId.of("Asia/Shanghai")
    private fun tick(s:String)=Instant.parse(s).toEpochMilli()
    private val now=tick("2026-12-12T12:00:00Z")
    private fun routine(id:String,hour:Int,enabled:Boolean=true)=
        SolRoutine(id,id,"读取电量",hour,0,enabled=enabled,createdAtMs=tick("2026-12-10T00:00:00Z"))
    private fun reply(text:String,r:List<SolRoutine> = emptyList(),t:List<AssistantBriefing.Task> = emptyList()) =
        AssistantBriefing.render(text,r,t,now,zone)!!

    @Test fun tomorrowUsesLocalCalendarDateAndRetainsAllPlans() {
        val rows=(0..23).map { routine("安排$it",it) }
        val r=reply("明天有什么安排",rows)
        assertTrue(r.contains("2026-12-13"))
        assertTrue(r.contains("Asia/Shanghai"))
        assertEquals(24,r.lines().count { it.startsWith("•") })
        assertTrue("安排23" in r && "23:00" in r)
    }

    @Test fun disabledTemplatesDoNotAppearAsRealSchedules() {
        val r=reply("今天有什么安排",listOf(routine("默认模板",9,false)))
        assertFalse("默认模板" in r)
        assertTrue("没有已登记" in r)
    }

    @Test fun completionNeedsActualSuccessAndCannotBeInferredFromAttempt() {
        val success=routine("已验证",9).copy(lastSuccessMs=tick("2026-12-12T02:00:00Z"),completedRuns=1)
        val failed=routine("待核验",10).copy(lastAttemptMs=now-1000,consecutiveFailures=1)
        val r=reply("今天有什么安排",listOf(success,failed))
        assertTrue(r.lines().any { "已验证" in it && "已核验完成" in it })
        assertFalse(r.lines().any { "待核验" in it && "已核验完成" in it })
        assertTrue(r.contains("上轮失败"))
    }

    @Test fun oneShotDoesNotRepeatTomorrowAndSameTimeConflictsAreVisible() {
        val one=routine("单次",9).copy(repeatDaily=false,nextTriggerAtMs=tick("2026-12-12T01:00:00Z"))
        val second=routine("日常",9)
        assertFalse("单次" in reply("明天有什么安排",listOf(one,second)))
        assertTrue("同一时间安排了 2 项任务" in reply("今天有什么安排",listOf(one,second)))
    }

    @Test fun pendingIncludesScheduledWorkAndFailedTasksButNotCompletedOnes() {
        val tasks=listOf(AssistantBriefing.Task("a","已完成搜索","done",now),
            AssistantBriefing.Task("b","网络重试任务","error",now),
            AssistantBriefing.Task("c","长游戏","running",now),
            AssistantBriefing.Task("d","已中止任务","cancelled",now))
        val r=reply("最近有什么待办",listOf(routine("明早计划",9)),tasks)
        assertTrue("明早计划" in r && "待执行" in r)
        assertFalse("已完成搜索" in r)
        assertTrue("网络重试任务" in r && "执行中断" in r)
        assertTrue("长游戏" in r && "执行中" in r)
        assertTrue("已中止任务" in r && "已停止" in r)
    }

    @Test fun noDataAndLockedStoreStayExplicitAndUnknownRequestsFallThrough() {
        val locked=AssistantBriefing.render("我的日程",emptyList(),emptyList(),now,zone,true)!!
        assertTrue("不完整" in locked)
        assertFalse("没有已登记" in locked)
        assertNull(AssistantBriefing.kind("明天有什么安排，然后帮我购买车票"))
        assertNull(AssistantBriefing.kind("删除我的日程"))
        assertEquals(AssistantBriefing.Kind.TODAY,AssistantBriefing.kind("请帮我看看今天有什么安排？"))
    }

    @Test fun intervalScheduleReportsRemainingRunsWithoutClaimingAllDone() {
        val r=routine("每小时检查",9).copy(intervalMinutes=60,nextTriggerAtMs=now+3600000,lastSuccessMs=now-1000)
        val output=reply("今天有什么安排",listOf(r))
        assertTrue("还有 3 次计划" in output)
        assertFalse("已核验完成" in output)
    }
}
