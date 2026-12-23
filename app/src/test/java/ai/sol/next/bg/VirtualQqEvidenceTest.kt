// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.MobileQqLevel
import ai.sol.next.bridge.MobileQqLevel.Intent
import ai.sol.next.core.agent.ClickOriginProof
import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/** Synthetic controls only. These are independent from the CLI parser tests. */
class VirtualQqEvidenceTest {
    private fun evidence(doIt: Boolean=true, claim: Boolean=false, goal: String="QQ等级任务") =
        VirtualQqEvidence(7,Intent(doIt,claim),goal)

    private fun page(vararg rows:String, seq:Long=1):UiSnapshot {
        val list = mutableListOf<UiElement>()
        rows.forEachIndexed { row, line ->
            line.split('|').forEachIndexed { col, value ->
                list += UiElement(list.size+1, "text", value, bounds=UiBounds(
                    20+350*col,20+85*row,300+350*col,70+85*row), clickable = true)
            }
        }
        return UiSnapshot(seq,7,pkg=VirtualQqEvidence.PKG,elements=list)
    }

    @Test fun realLevelAndCurrentOwnerRequired() {
        val ok = page("QQ等级","今日任务1/1","每日签到|已完成")
        assertTrue(evidence().verdict(ok,true).verified)
        for (bad in listOf(null,ok.copy(pkg="com.tencent.mtt"),ok.copy(displayId=0),ok.copy(displayId=8),
            ok.copy(activity="com.tencent.mobileqq.activity.ChatActivity"),page("QQ","消息","全部完成"),
            page("QQ等级","会员等级","全部完成"),page("群等级","全部完成"),
            page("QQ等级","安全验证","全部完成"),page("QQ等级","密码登录","全部完成"))) {
            assertFalse(evidence().verdict(bad,true).verified)
        }
        assertFalse(evidence().verdict(ok,false).verified)
        val observed=evidence()
        assertTrue(observed.observe(ok))
        assertFalse(observed.verdict(ok,true).verified)
    }

    @Test fun queryNeedsTheRequestedDataAndDoesNotAct() {
        val check = evidence(false,goal="查QQ等级")
        assertTrue(check.observe(page("我的头像","消息")))
        assertTrue(check.allowClick(1))
        assertFalse(check.verdict(page("QQ等级",seq=2),true).verified)
        val verified = check.verdict(page("QQ等級","當前等級：LV.67","活躍天數：100天",seq=3),true)
        assertTrue(verified.verified)
        assertTrue(verified.summary.contains("67"))
        val tasks = evidence(false)
        assertTrue(tasks.observe(page("等级中心","每日签到|去完成","在线任务|立即领取")))
        assertFalse(tasks.allowClick(3))
        assertFalse(tasks.allowClick(5))
        assertTrue(tasks.verdict(page("等级中心","每日签到|去完成",seq=2),true).verified)
        assertFalse(evidence(false).verdict(page("等级中心","LV.37"),true).verified)
    }

    private fun query(goal: String): VirtualQqEvidence {
        val scope = requireNotNull(MobileQqLevel.intent(goal))
        assertEquals(goal, Intent(false, false), scope)
        return VirtualQqEvidence(7, scope, goal)
    }

    @Test fun remainingAndWholeListQuestionsNeedEveryRowButVisibleOnlyStaysLocal() {
        val first = page("QQ等级","今日任务2/5","每日签到|已完成","阅读任务|已完成")
        val all = page("QQ等级","今日任务2/5","每日签到|已完成","阅读任务|已完成",
            "在线任务|去完成","浏览任务|去完成","听歌任务|去完成",seq=3)
        for (goal in listOf("在虚拟屏打开 QQ，查看我今天的等级任务还差什么，只查看，不做任务，不领奖",
            "查看QQ今天的等级任务还差什么","查看全部QQ等级任务","查看QQ等级任务清单","查看QQ等级任务还有哪些未完成")) {
            val e = query(goal)
            val frame = e.scopedFrame(first)!!
            assertTrue(goal,e.canContinueReadOnlyScan(frame))
            assertTrue(goal,"scan_available=true" in e.rowHint(frame))
            val partial = e.verdict(first.copy(snapshotId=2),true)
            assertFalse(goal,partial.verified)
            assertTrue(partial.summary,"2/5" in partial.summary && "3 项未核对" in partial.summary)
            val complete = e.verdict(all,true)
            assertTrue(complete.summary,complete.verified)
            assertTrue("5/5" in complete.summary && "待完成 3 项" in complete.summary && "听歌待完成" in complete.summary)
            assertFalse(e.canContinueReadOnlyScan(all))
            assertFalse(e.allowClick(8))
        }
        for (goal in listOf("查看QQ当前可见的等级任务","只查看QQ这一屏的全部等级任务","查看全部QQ等级任务，不要翻页")) {
            val e = query(goal)
            val frame = e.scopedFrame(first)!!
            assertFalse(goal,e.canContinueReadOnlyScan(frame))
            assertFalse(goal,"可翻页" in e.rowHint(frame))
            val result = e.verdict(first.copy(snapshotId=2),true)
            assertTrue(result.summary,result.verified && "仅核对当前可见的 2 项" in result.summary)
            val last = e.verdict(page("QQ等级","在线任务|去完成",seq=3),true)
            assertTrue(last.summary,last.verified && "在线待完成" in last.summary && "签到" !in last.summary)
        }
    }

    @Test fun aNamedQueryRequiresEachRequestedTaskAndNoOtherAction() {
        val e = query("查看QQ等级任务里的签到和阅读任务")
        val first = page("QQ等级","今日任务1/5","每日签到|已完成","在线任务|去完成")
        val partial = e.verdict(first,true)
        assertFalse(partial.verified)
        assertTrue("阅读" in partial.summary && "在线" !in partial.summary)
        assertFalse(e.canContinueReadOnlyScan(first))
        val result = e.verdict(page("QQ等级","阅读任务|可领取",seq=2),true)
        assertTrue(result.summary,result.verified && "阅读待领取" in result.summary && "签到已完成" in result.summary)
        assertFalse(e.allowClick(3))
        assertFalse(query("查看QQ等级的阅读任务").verdict(first,true).verified)
    }

    @Test fun aFooterOrSuccessBannerCannotSupplyAMissingTaskTotal() {
        for (last in listOf("没有更多任务","全部完成","今日奖励1/1","已领取1/1","已显示全部任务")) {
            val e = query("查看QQ等级任务还差什么")
            val sample = page("QQ等级","每日签到|已完成",last)
            val result = e.verdict(sample,true)
            assertFalse(last,result.verified)
            assertTrue(result.summary,"总数不明" in result.summary && "签到已完成" in result.summary)
            assertFalse(e.canContinueReadOnlyScan(sample))
        }
    }

    @Test fun aReadOnlyListCannotMergeConflictingTotalsStatesOrDuplicateRows() {
        for (bad in listOf(
            page("QQ等级","今日任务1/3","阅读任务|去完成",seq=2),
            page("QQ等级","今日奖励1/2","阅读任务|去完成",seq=2),
            page("QQ等级","今日任务2/2","阅读任务|已完成",seq=2),
            page("QQ等级","今日任务1/2","阅读任务|已完成",seq=2),
            page("QQ等级","今日任务1/2","签到任务|去完成","阅读任务|已完成",seq=2),
            page("QQ等级","今日任务1/2","阅读任务|去完成","每日阅读|去完成",seq=2),
            page("QQ等级","阅读任务|去完成","在线任务|去完成",seq=2))) {
            val e = query("查看QQ等级任务还差什么")
            assertTrue(e.observe(page("QQ等级","今日任务1/2","每日签到|已完成")))
            val result = e.verdict(bad,true)
            assertFalse(result.summary,result.verified)
            assertTrue(result.summary,"冲突" in result.summary)
            assertFalse(e.canContinueReadOnlyScan(bad))
        }
    }

    @Test fun clickingOrClaimingAloneCannotProveTheWholeList() {
        for (status in listOf("去完成","倒计时10秒","未完成","已点击","还需20分钟","1/3","已完成待到账","领取失败")) {
            val frame = page("QQ等级","今日任务2/2","每日签到|已完成","在线任务|$status")
            assertFalse(status,evidence().verdict(frame,true).verified)
        }
        assertFalse(evidence().verdict(page("我的等级","今日任务1/2","每日签到|已完成"),true).verified)
        assertFalse(evidence().verdict(page("我的等级","每日签到|已完成"),true).verified)
        assertFalse(evidence().verdict(page("我的等级","今日任务2/2","每日签到|已完成","每日签到|已完成"),true).verified)
    }

    @Test fun claimAndPerformAreIndependentActionsAndReplaysAreBlocked() {
        val start=page("QQ等级","今日任务0/1","每日签到|去完成")
        val ready=page("QQ等级","今日任务1/1","每日签到|可领取",seq=2)
        val done=page("QQ等级","今日任务1/1","每日签到|已领取",seq=3)
        val perform=evidence()
        perform.observe(start)
        assertTrue(perform.allowClick(4))
        assertFalse(perform.allowClick(4))
        perform.observe(start.copy(snapshotId=5))
        assertFalse(perform.allowClick(4))
        assertTrue(perform.verdict(ready,true).verified)
        assertFalse(perform.allowClick(4))
        val claim=evidence(false,true)
        claim.observe(start)
        assertFalse(claim.allowClick(4))
        assertFalse(claim.verdict(ready,true).verified)
        assertTrue(claim.allowClick(4))
        assertTrue(claim.verdict(done,true).verified)
        val both=evidence(true,true)
        both.observe(start)
        assertTrue(both.allowClick(4))
        assertFalse(both.verdict(ready,true).verified)
        assertTrue(both.allowClick(4))
        assertTrue(both.verdict(done,true).verified)
    }

    @Test fun aFlatRowWithTwoTaskTitlesCannotLendAnActionOrSuccessToTheOtherTask() {
        for (row in listOf("每日签到|阅读任务|去完成","每日签到|阅读任务|立即领取")) {
            val e = evidence(true,true,"只做QQ等级签到任务并领取签到奖励")
            val frame = e.scopedFrame(page("QQ等级",row))!!
            assertFalse(row,e.canClick(frame,4))
            assertFalse(row,e.allowClick(4))
        }
        val e = evidence(true, false, "只做QQ等级阅读任务")
        val result = e.verdict(page("QQ等级","每日签到|已完成|阅读任务"),true)
        assertFalse(result.summary,result.verified)
        assertFalse("阅读已完成" in result.summary)
    }

    private fun pairedCards(left: String, leftState: String, right: String, rightState: String,
                            seq: Long = 1, titleOffset: Int = 0): UiSnapshot {
        val base = page("QQ等级","今日任务0/2",seq=seq)
        val cards = listOf(left,leftState,right,rightState).mapIndexed { i, label ->
            val action = i % 2 == 1
            val x = 20 + i / 2 * 490 + i % 2 * 220
            val y = if (action) 220 else 220 + titleOffset
            UiElement(3+i,"text",label,bounds=UiBounds(x,y,x+200,y+60),clickable=action)
        }
        return base.copy(elements=CliTreeElements.complete(base.elements + cards, listOf(0,0,10,10,18,18)))
    }

    @Test fun provenSideBySideCardsKeepRepeatedButtonsAndPermissionsSeparate() {
        for (offset in listOf(0,24)) {
            val source = pairedCards("每日签到","去完成","阅读任务","去完成",titleOffset=offset)
            val e = evidence(true,false,"只做QQ等级阅读任务")
            val frame = e.scopedFrame(source)!!
            assertFalse(e.canClick(frame,4))
            assertTrue(e.rowHint(frame),e.canClick(frame,6))
            assertTrue("阅读可做#6" in e.rowHint(frame))
            assertTrue(frame.elements is CliTreeElements)
            assertTrue(e.allowClick(6))
            val refreshed = e.scopedFrame(pairedCards("阅读任务","去完成","每日签到","去完成",2,offset))!!
            assertFalse(e.canClick(refreshed,4))
            assertFalse(e.canClick(refreshed,6))
        }
    }

    @Test fun lossOfCardEvidenceCannotAuthorizeAnOldButtonAsAFlatTarget() {
        val original = pairedCards("每日签到","去完成","阅读任务","去完成")
        val e = evidence(true,false,"只做QQ等级阅读任务")
        val frame = e.scopedFrame(original)!!
        assertTrue(e.canClick(frame,6))
        assertFalse(e.canClick(frame.copy(elements=frame.elements.toList()),6))
        val degraded = e.scopedFrame(original.copy(snapshotId=2,elements=frame.elements.toList()))!!
        assertFalse(e.canClick(degraded,6))
        assertFalse(e.allowClick(6))
        assertTrue(e.canClick(e.scopedFrame(original.copy(snapshotId=3))!!,6))
    }

    @Test fun aPassiveCompletionCardDoesNotAffectItsActiveNeighbour() {
        val source = pairedCards("每日签到","已完成","阅读任务","去完成",titleOffset=24)
        val nodes = source.elements.map { when (it.id) {
            2 -> it.copy(label="今日任务1/2")
            4 -> it.copy(clickable=false)
            else -> it
        }}
        val frame = source.copy(elements=CliTreeElements.complete(nodes,listOf(0,0,10,10,18,18)))
        val e = evidence()
        val scoped = e.scopedFrame(frame)!!
        val hint = e.rowHint(scoped)
        assertTrue(hint,"签到已完成" in hint && "阅读可做#6" in hint)
        assertFalse(e.canClick(scoped,4))
        assertTrue(e.canClick(scoped,6))
        assertFalse(e.verdict(frame.copy(snapshotId=2),true).verified)
        val read = query("查看QQ等级任务还差什么").verdict(frame,true)
        assertTrue(read.summary,read.verified && "签到已完成" in read.summary && "阅读待完成" in read.summary)
    }

    @Test fun currentPageOnlyGuidanceBlocksManualScrollAndNextPageButtonsToo() = runBlocking {
        val goal = "查看全部QQ等级任务"
        for (policy in listOf(query("查看QQ当前可见的等级任务"),query(goal).apply { restrict("$goal\n只看这一屏") })) {
            val io = Fake(page("QQ等级","今日任务1/2","每日签到|已完成","下一页"))
            val driver = VirtualQqDriver(io,policy) { true }
            val current = driver.captureControlPage()!!
            assertFalse(driver.canClick(current,5))
            withContext(ClickOriginProof.from(current,null)) { assertFalse(driver.groundedScroll("down").ok) }
            assertEquals(0,io.scrolls)
            io.initial = io.initial.copy(snapshotId=2)
            val result = driver.finish()
            assertTrue(result.summary,result.verified && "仅核对当前可见" in result.summary)
        }
    }

    @Test fun anUnrequestedReplacementOfTheVisiblePageCannotCompleteAnOldList() {
        val e = query("查看全部QQ等级任务")
        assertTrue(e.observe(page("QQ等级","今日任务1/3","每日签到|已完成")))
        val result = e.verdict(page("QQ等级","今日任务1/3","阅读任务|去完成","在线任务|去完成",seq=2),true)
        assertFalse(result.summary,result.verified)
        assertFalse("签到已完成" in result.summary)
    }

    @Test fun taskRowsCannotBorrowStatusOrPrivileges() {
        for (name in listOf("邀请好友","分享任务","购买会员","观看广告","发送消息","签到并授权","充值奖励")) {
            val e=evidence(true,true)
            e.observe(page("等级任务","$name|去完成","$name|可领取"))
            assertFalse(name,e.allowClick(3))
            assertFalse(name,e.allowClick(5))
        }
        val e=evidence(true,false,"只做QQ等级签到任务")
        e.observe(page("等级加速","每日签到|去完成","浏览任务|去完成"))
        assertFalse(e.allowClick(5))
        assertTrue(e.allowClick(3))
        assertFalse(e.verdict(page("等级加速","浏览任务|已完成",seq=2),true).verified)
        assertTrue(e.verdict(page("等级加速","每日签到|已完成",seq=3),true).verified)
    }

    @Test fun hiddenOutstandingRowsAndUnrelatedProgressAreNotSuccess() {
        val e=evidence()
        e.observe(page("等级任务","今日任务0/2","在线任务|去完成"))
        assertFalse(e.verdict(page("等级任务","今日任务2/2","每日签到|已完成",seq=2),true).verified)
        assertTrue(e.verdict(page("等级任务","今日任务2/2","在线任务|已完成",seq=3),true).verified)
        val changed=evidence()
        changed.observe(page("等级任务","今日任务0/2","每日签到|去完成"))
        assertFalse(changed.verdict(page("等级任务","今日任务1/1","每日签到|已完成",seq=2),true).verified)
    }

    @Test fun ocrFallbackUsesOnlyIndependentLevelLines() {
        val page=page().copy(ocrSummary="QQ等級\n今日任務1/1\n每日簽到已完成")
        assertTrue(evidence().verdict(page,true).verified)
        assertFalse(evidence().verdict(page.copy(ocrSummary="消息\n今日任务1/1\n每日签到已完成"),true).verified)
    }

    @Test fun unsupportedClaimsCannotTurnIntoReceipts() {
        assertFalse(evidence().verdict(page("QQ等级","全部完成"),true).verified)
        assertFalse(evidence(false,goal="查看QQ等级").verdict(page("QQ等级","活跃天数123天"),true).verified)
        assertFalse(evidence(false,goal="查看QQ活跃天数").verdict(page("QQ等级","LV.12"),true).verified)
        val e = evidence()
        val old = page("QQ等级","今日任务1/1","每日签到|已完成",seq=1)
        e.observe(old)
        e.observe(page("QQ等级","今日任务0/1","每日签到|去完成",seq=2))
        assertFalse(e.verdict(old,true).verified)
    }

    @Test fun deniedOrUnsettledActionCannotBeDispatched() {
        val e = evidence(true,true,"做QQ等级任务，不要浏览")
        e.observe(page("QQ等级","浏览任务|去完成","每日签到|待到账|去完成","在线任务|领取失败|可领取"))
        for (id in listOf(3,6,9)) assertFalse(e.allowClick(id))
        val proof = evidence().verdict(page("QQ等级","今日任务1/1","测试昵称123456每日签到|已完成"),true)
        assertTrue(proof.verified)
        assertTrue("签到已完成" in proof.summary)
        assertFalse("昵称" in proof.summary || "123456" in proof.summary)
    }

    @Test fun repeatableRowsRequireStrictlyIncreasingProgressForEachFurtherAction() {
        fun progress(value: String, seq: Long) = page("QQ等级","今日任务0/1","阅读任务|$value|去阅读",seq=seq)
        val e = evidence()
        e.observe(progress("1/3",1))
        assertTrue(e.allowClick(5))
        for ((index, value) in listOf("1/3","0/3","2/5","2/0","未完成").withIndex()) {
            e.observe(progress(value,index+2L))
            assertFalse(value,e.allowClick(5))
        }
        val second = e.scopedFrame(progress("2/3",7))!!
        assertTrue(e.rowHint(second).contains("2/3可做#5"))
        assertTrue(e.allowClick(5))
        e.observe(progress("2/3",8))
        assertFalse(e.allowClick(5))
        assertTrue(e.verdict(page("QQ等级","今日任务1/1","阅读任务|3/3|已完成",seq=9),true).verified)
    }

    @Test fun changingButtonTextAndNumberDoesNotResetAttemptsButClaimIsIndependent() {
        val e=evidence(true,true)
        e.observe(page("QQ等级","每日阅读|去阅读"))
        assertTrue(e.allowClick(3))
        e.observe(page("QQ等级","等级规则","每日阅读|去完成",seq=2))
        assertFalse(e.allowClick(4))
        val ready=e.scopedFrame(page("QQ等级","今日任务1/1","每日阅读|可领取",seq=3))!!
        assertTrue("可领#4" in e.rowHint(ready))
        assertTrue(e.allowClick(4))
        e.resetEvidence()
        e.observe(page("QQ等级","每日阅读|领取奖励",seq=4))
        assertFalse(e.allowClick(3))
        assertTrue(e.verdict(page("QQ等级","今日任务1/1","每日阅读|已领取",seq=5),true).verified)
    }

    @Test fun timersNeedReadbackAndContradictoryRowsCannotActOrVerify() {
        for (status in listOf("倒计时10秒|去完成","00:03|去阅读","已完成待到账|领取奖励","已领取失败|立即领取",
            "已领取|立即领取","已完成|去完成","3/3|去完成","2/0|去阅读","1/3|已领取","未完成|已领取")) {
            val e=evidence(true,true)
            val frame=page("等级任务","今日任务1/1","阅读任务|$status")
            assertFalse(status,e.verdict(frame,true).verified)
            assertFalse(status,e.allowClick(5))
        }
        val timer=evidence()
        val waiting=timer.scopedFrame(page("等级任务","每日阅读|剩余10秒|去阅读"))!!
        assertTrue("待更新" in timer.rowHint(waiting))
        assertFalse(timer.allowClick(4))
        assertTrue(timer.verdict(page("等级任务","今日任务1/1","每日阅读|已完成",seq=2),true).verified)
    }

    @Test fun identicalTasksAndManualRowsDoNotPreventOtherAuthorizedFreeTasks() {
        val e=evidence(true,true)
        val frame=e.scopedFrame(page("等级任务","每日签到|去完成","每日签到|去完成","观看广告|去观看",
            "签到并分享|去完成","阅读任务|去阅读"))!!
        for (id in listOf(3,5,7,9)) assertFalse(e.allowClick(id))
        val hint=e.rowHint(frame)
        assertTrue("需人工" in hint)
        assertTrue("可做#11" in hint)
        assertFalse("可做#11" in e.rowHint(frame.copy(elements=frame.elements.dropLast(1))))
        assertFalse(e.canClick(frame.copy(snapshotId=3),11))
        assertTrue(e.allowClick(11))
    }

    @Test fun shortTitlesAndHiddenOrDisabledControlsAreHandledSeparately() {
        for (name in listOf("签到","打卡")) {
            val e=evidence()
            e.observe(page("等级任务","$name|去完成"))
            assertTrue(name,e.allowClick(3))
        }
        val disabled=page("等级任务","今日任务1/1","每日签到|已完成")
        assertTrue(evidence().verdict(disabled.copy(elements=disabled.elements.map {
            if (it.id==4) it.copy(enabled=false) else it }),true).verified)
        for (unsafe in listOf("昵称123456每日签到","每日签到并送红包","每日签到付费","每日签到购买会员")) {
            val e=evidence()
            e.observe(page("等级任务","$unsafe|去完成"))
            assertFalse(unsafe,e.allowClick(3))
        }
    }

    @Test fun claimOnlyReportsAlreadyAvailableRewardsSeparatelyFromUnfinishedWork() {
        val e=evidence(false,true,"只领取QQ等级任务可领奖励")
        val first=page("等级任务","今日任务1/2","每日签到|可领取","每日阅读|去阅读")
        e.observe(first)
        assertFalse(e.allowClick(6))
        assertTrue(e.allowClick(4))
        val verdict=e.verdict(page("等级任务","今日任务1/2","每日签到|已领取","每日阅读|去阅读",seq=2),true)
        assertTrue(verdict.summary,verdict.verified)
        assertTrue("待完成" in verdict.summary && "已领取" in verdict.summary)
        assertFalse("全部完成" in verdict.summary)
    }

    @Test fun fullListCoverageIsCumulativeAndNeedsAnIndependentScope() {
        val e=evidence()
        val first=e.scopedFrame(page("等级任务","今日任务2/2","每日签到|已完成"))!!
        assertTrue("可翻页" in e.rowHint(first))
        val end=page("等级任务","在线任务|已完成","没有更多任务",seq=2)
        val result=e.verdict(end,true)
        assertTrue(result.summary,result.verified)
        assertTrue("签到已完成" in result.summary && "在线已完成" in result.summary)
        assertTrue("已到页尾" in e.rowHint(end))
        assertFalse(evidence().verdict(end,true).verified)
        val query=evidence(false,false,"查看QQ全部等级任务")
        assertFalse(query.verdict(first,true).verified)
        assertTrue(query.verdict(end,true).verified)
    }

    private class Fake(var initial:UiSnapshot): OsDriverPort {
        var clicks=0
        var scrolls=0
        var visualReads=0
        var visual:UiSnapshot?=null
        override fun isConnected()=true
        override fun readUiGraphSummary()="unused"
        override suspend fun captureControlPage()=initial
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot? {
            check(!encodeImage)
            visualReads++
            return visual
        }
        override suspend fun groundedScroll(direction:String,id:Int?,findText:String?,maxPages:Int):GroundedActionResult {
            check(direction in setOf("up","down") && findText==null && maxPages==1)
            scrolls++
            return GroundedActionResult(true,"","scroll",scrollState="MOVED")
        }
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,
                                           longPressDurationMs:Long):GroundedActionResult {
            check(text==null && xNorm==null && yNorm==null && !longPress)
            clicks++
            return GroundedActionResult(true,"")
        }
        override suspend fun tap(xNorm:Int,yNorm:Int)=error("unguarded tap")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)=error("unguarded swipe")
        override suspend fun openApp(query:String)=error("app switch")
        override suspend fun globalAction(action:String)=error("global action")
    }

    @Test fun readOnlyScanRequiresFreshTaskRowsAndStopsOnReorderingOrLostOwnership() = runBlocking {
        val first = page("QQ等级","今日任务2/5","每日签到|已完成","阅读任务|已完成")
        val io = Fake(first)
        var owns = true
        val driver = VirtualQqDriver(io,query("查看QQ今天的等级任务还差什么")) { owns }
        val shown = driver.captureControlPage()!!
        assertTrue(driver.canContinueReadOnlyScan(shown))
        assertFalse(driver.canContinueReadOnlyScan(shown.copy(snapshotId=88)))
        assertFalse(driver.canContinueReadOnlyScan(shown.copy(elements=shown.elements.take(2))))
        assertFalse(driver.canContinueReadOnlyScan(shown.copy(elements=shown.elements.map {
            if (it.id == 3) it.copy(label="已改变") else it
        })))
        owns = false
        assertFalse(driver.canContinueReadOnlyScan(shown))
        assertEquals("",driver.rowHint(shown))
        owns = true
        io.initial = first.copy(snapshotId=2)
        val fresh = driver.captureControlPage()!!
        assertFalse(driver.canContinueReadOnlyScan(shown))
        assertTrue(driver.canContinueReadOnlyScan(fresh))
        assertEquals(0,io.scrolls)
        withContext(ClickOriginProof.from(fresh,null)) { assertTrue(driver.groundedScroll("down").ok) }
        assertFalse(driver.canContinueReadOnlyScan(fresh))
        io.initial = page("阅读任务|已完成","签到任务|已完成",seq=3)
        val repeated = driver.captureControlPage()!!
        assertFalse(driver.canContinueReadOnlyScan(repeated))
        assertFalse("scan_available=true" in driver.rowHint(repeated))
        io.initial = io.initial.copy(snapshotId=4)
        val result = driver.finish()
        assertFalse(result.verified)
        assertTrue(result.summary,"2/5" in result.summary)
        assertEquals(1,io.scrolls)
        assertEquals(0,io.clicks)
    }

    @Test fun readOnlyScanContinuesAcrossOverlappingPagesAndStopsAtTheLastRow() = runBlocking {
        val io = Fake(page("QQ等级","今日任务2/5","每日签到|已完成","阅读任务|已完成"))
        val driver = VirtualQqDriver(io,query("查看全部QQ等级任务")) { true }
        val first = driver.captureControlPage()!!
        withContext(ClickOriginProof.from(first,null)) { assertTrue(driver.groundedScroll("down").ok) }
        io.initial = page("阅读任务|已完成","在线任务|去完成","浏览任务|去完成",seq=2)
        val second = driver.captureControlPage()!!
        assertTrue(driver.canContinueReadOnlyScan(second))
        assertTrue("scan_available=true" in driver.rowHint(second))
        assertTrue("已查看4/5项" in driver.rowHint(second))
        assertFalse(driver.canClick(second,4))
        withContext(ClickOriginProof.from(second,null)) { assertTrue(driver.groundedScroll("down").ok) }
        io.initial = page("浏览任务|去完成","听歌任务|去完成",seq=3)
        val last = driver.captureControlPage()!!
        assertFalse(driver.canContinueReadOnlyScan(last))
        io.initial = io.initial.copy(snapshotId=4)
        val proof = driver.finish()
        assertTrue(proof.summary,proof.verified && "5/5" in proof.summary && "待完成 3 项" in proof.summary)
        assertEquals(2,io.scrolls)
        assertEquals(0,io.clicks)
    }

    @Test fun noBatchScanForUnprovenListsWritesChangedGuidanceOrSecurityPrompts() {
        val goal = "查看全部QQ等级任务"
        val first = page("QQ等级","今日任务1/3","每日签到|已完成")
        for (e in listOf(evidence(true,true,"做QQ等级全部任务并领奖"),evidence(false,true,"只领全部QQ等级奖励"),
            query("查看QQ等级"),query(goal).apply { restrict("$goal\n只看这一屏") })) {
            val frame = e.scopedFrame(first)!!
            assertFalse(e.canContinueReadOnlyScan(frame))
            assertFalse("scan_available=true" in e.rowHint(frame))
        }
        for (p in listOf(page("QQ等级","今日任务1/3"), page("QQ等级","每日签到|已完成"),
            page("QQ等级","今日任务1/3","每日签到|已完成","没有更多任务"),
            page("QQ等级","今日任务1/3","每日签到|已完成","签到任务|已完成"))) {
            val e = query(goal)
            assertFalse(e.canContinueReadOnlyScan(e.scopedFrame(p)!!))
        }
        val e = query(goal)
        val frame = e.scopedFrame(first)!!
        e.cancelScroll()
        assertFalse(e.canContinueReadOnlyScan(frame))
        assertNull(e.scopedFrame(page("QQ等级","身份验证",seq=2)))
        assertFalse(e.canContinueReadOnlyScan(frame))
    }

    @Test fun dispatchNeedsOriginAndVisibleControlAndLiveOwnership() = runBlocking {
        val screen=page("等级任务","每日签到|去完成")
        val io=Fake(screen)
        var owns=true
        val driver=VirtualQqDriver(io,evidence()){ owns }
        assertFalse("ui_type" in driver.allowedTools)
        assertFalse("ui_action_chain" in driver.allowedTools)
        assertNotNull(driver.captureControlPage())
        assertFalse(driver.groundedClick(3).ok)
        assertFalse(driver.groundedClick(xNorm=30,yNorm=100).ok)
        withContext(ClickOriginProof.from(screen,3)) {
            assertFalse(driver.groundedClick(3,longPress=true).ok)
            assertTrue(driver.groundedClick(3).ok)
            assertFalse(driver.groundedClick(3).ok)
        }
        assertEquals(1,io.clicks)
        owns=false
        assertNull(driver.captureControlPage())
        assertFalse(driver.finish().verified)
        assertEquals(1,io.clicks)
    }

    @Test fun finalPageMayUseOcrWithoutEncodingAnImage() = runBlocking {
        val io=Fake(page("WebView"))
        io.visual=page("等级任务","每日签到|已完成","今日任务1/1",seq=2)
        assertTrue(VirtualQqDriver(io,evidence()){true}.finish().verified)
        io.visual=io.visual!!.copy(displayId=0)
        assertFalse(VirtualQqDriver(io,evidence()){true}.finish().verified)
    }

    @Test fun narrowerGuidanceInvalidatesTheOldObservationAndCannotExpandOriginalConsent() = runBlocking {
        val goal="做QQ等级全部任务并领奖"
        val frame=page("等级任务","每日签到|可领取","每日阅读|可领取","在线任务|去完成")
        val io=Fake(frame)
        val driver=VirtualQqDriver(io,evidence(true,true,goal)){true}
        val old=driver.captureControlPage()!!
        assertTrue(driver.canClick(old,5))
        val claim="$goal\n只领签到奖励"
        driver.restrict(claim)
        assertFalse(driver.canClick(old,3))
        io.initial=frame.copy(snapshotId=2)
        val fresh=driver.captureControlPage()!!
        assertTrue(driver.canClick(fresh,3))
        assertFalse(driver.canClick(fresh,5))
        assertFalse(driver.canClick(fresh,7))
        driver.restrict("$claim\n做所有任务并领全部")
        io.initial=frame.copy(snapshotId=3)
        val next=driver.captureControlPage()!!
        assertFalse(driver.canClick(next,5))
        assertFalse(driver.canClick(next,7))
        val restricted=evidence(true,false,"只做QQ等级签到任务")
        restricted.restrict("只做QQ等级签到任务\n只领签到奖励")
        restricted.observe(frame)
        assertFalse(restricted.allowClick(3))
        assertFalse(restricted.allowClick(5))
        assertFalse(restricted.allowClick(7))
    }

    @Test fun aClaimSubsetDoesNotGrantOtherRewardsOrUnrelatedTaskActions() {
        val e=evidence(true,true,"做QQ等级全部任务，但只领取签到奖励")
        val frame=e.scopedFrame(page("等级任务","每日签到|可领取","每日阅读|可领取","在线任务|去完成"))!!
        assertTrue(e.canClick(frame,3))
        assertFalse(e.canClick(frame,5))
        assertTrue(e.canClick(frame,7))
        val mixed=evidence(true,true,"做QQ等级阅读任务，领签到奖励")
        val other=mixed.scopedFrame(page("等级任务","每日签到|去完成","每日阅读|可领取"))!!
        assertFalse(mixed.canClick(other,3))
        assertFalse(mixed.canClick(other,5))
    }

    @Test fun onlyASuccessfulScrollCanContinueAnOffscreenHeaderInTheSameWindow() = runBlocking {
        val first=page("等级任务","今日任务2/2","每日签到|已完成")
        val last=page("在线任务|已完成","没有更多任务",seq=2)
        val io=Fake(first)
        val driver=VirtualQqDriver(io,evidence()){true}
        assertFalse(driver.groundedScroll("down").ok)
        val shown=driver.captureControlPage()!!
        withContext(ClickOriginProof.from(shown,null)) {
            assertFalse(driver.groundedScroll("left").ok)
            assertFalse(driver.groundedScroll("down",findText="阅读").ok)
            assertTrue(driver.groundedScroll("down").ok)
            assertFalse(driver.groundedScroll("down").ok)
        }
        assertEquals(1,io.scrolls)
        io.initial=last
        val offscreen=driver.captureControlPage()!!
        assertTrue("已到页尾" in driver.rowHint(offscreen))
        io.initial=last.copy(snapshotId=3)
        assertTrue(driver.finish().verified)
        io.initial=last.copy(snapshotId=4,activity="OtherPage")
        assertFalse(driver.finish().verified)
        assertFalse(evidence().verdict(last,true).verified)
    }

    @Test fun ownershipProtectedScreensAndNativeEvidencePrecedeOcr() = runBlocking {
        val io=Fake(page("等级任务","每日签到|去完成","今日任务0/1"))
        val visual=page("等级任务","每日签到|已完成","今日任务1/1",seq=2)
        io.visual=visual
        var owns=true
        val driver=VirtualQqDriver(io,evidence()){owns}
        assertFalse(driver.finish().verified)
        assertEquals(0,io.visualReads)
        io.initial=page("消息","联系人","WebView",seq=3)
        assertFalse(driver.finish().verified)
        assertEquals(0,io.visualReads)
        io.initial=page("等级任务","每日签到|去完成",seq=4)
        val shown=driver.captureControlPage()!!
        withContext(ClickOriginProof.from(shown.copy(snapshotId=44),3)) {
            assertFalse(driver.groundedClick(3).ok)
        }
        owns=false
        assertFalse(driver.canClick(shown,3))
        assertEquals("",driver.rowHint(shown))
        owns=true
        io.initial=page("等级任务","身份验证",seq=5)
        assertNull(driver.captureControlPage())
        driver.resetEvidence()
        io.initial=visual.copy(snapshotId=6)
        assertNull(driver.captureControlPage())
        assertFalse(driver.groundedNavigate("back").ok)
        assertFalse(driver.groundedScroll("down").ok)
    }

    @Test fun profileRoutesAndPrivateTextAreSeparated() = runBlocking {
        val io = Fake(page("我的頭像", "個人資料卡", "会话正文").copy(ocrSummary = "聊天内容", imageBase64 = "hidden"))
        val driver = VirtualQqDriver(io, evidence(false)) { true }
        val frame = driver.captureControlPage()!!
        assertEquals(listOf(1, 2), frame.elements.map { it.id })
        assertTrue(frame.ocrSummary.isEmpty())
        assertNull(frame.imageBase64)
        assertFalse("task_note" in driver.allowedTools)
        assertTrue(evidence(false,goal="查看QQ活躍天數").verdict(
            page("我的QQ等級","活躍天數：100天"),true).verified)
        val e = evidence()
        e.observe(page("等級任務","每日簽到","去完成","瀏覽任務|已完成"))
        assertFalse(e.allowClick(3))
        assertFalse(e.verdict(page("等级任务","今日任务2/2","每日签到","已完成","浏览任务|已完成",seq=2),true).verified)
    }

    @Test fun adjacentWarningsAndRegressionsRemoveOnlyTheAffectedAction() {
        val source=page("等级任务","每日签到|去完成","每日阅读|去阅读")
        val warning=UiElement(6,"text","赠送需支付1元",bounds=UiBounds(20,148,270,182),enabled=false)
        val e=evidence()
        val guarded=e.scopedFrame(source.copy(elements=source.elements + warning))!!
        assertFalse(e.canClick(guarded,3))
        assertTrue(e.canClick(guarded,5))
        val regressed=evidence(true,true)
        regressed.observe(page("等级任务","每日签到|已领取奖励","阅读任务|已完成"))
        regressed.observe(page("等级任务","每日签到|去领取","阅读任务|去完成",seq=2))
        assertFalse(regressed.allowClick(3))
        assertFalse(regressed.allowClick(5))
        assertTrue(evidence(true,true).verdict(page("等级任务","今日任务1/1","每日签到|已领取奖励"),true).verified)
    }

    @Test fun partialNegativeAndAmbiguousInstructionsNeverBecomeBroaderConsent() {
        val goal="做QQ等级全部任务并领奖"
        val e=evidence(true,true,goal)
        e.restrict("$goal\n别做阅读")
        e.observe(page("等级任务","每日签到|去完成","每日阅读|去阅读"))
        assertFalse(e.allowClick(5))
        assertTrue(e.allowClick(3))
        val unknown=evidence(true,true,goal)
        unknown.restrict("$goal\n只领纪念徽章")
        unknown.observe(page("等级任务","每日签到|可领取","每日阅读|去阅读"))
        assertFalse(unknown.allowClick(3))
        assertFalse(unknown.allowClick(5))
    }

    @Test fun aNewWindowOrConflictingTotalsCannotReuseAnOldFullList() {
        val e=evidence()
        e.observe(page("等级任务","今日任务2/2","每日签到|已完成"))
        assertFalse(e.verdict(page("等级任务","在线任务|已完成","没有更多任务",seq=2)
            .copy(activity="UnexpectedOtherActivity"),true).verified)
        assertFalse(evidence().verdict(page("等级任务","今日任务0/1","今日任务1/1","每日签到|已完成"),true).verified)
        val nav=evidence()
        nav.observe(page("个人资料","LV.65","查看详情"))
        assertFalse(nav.allowClick(3))
        assertTrue(nav.allowClick(2))
    }

    @Test fun privacyFilteringCannotHideProtectedFieldsOrTreatMessagesAsLevelPages() {
        val inbox = page("我的头像","消息","QQ等级","每日签到|去完成")
        val e = evidence()
        assertEquals(listOf(1), e.scopedFrame(inbox)!!.elements.map { it.id })
        assertFalse(e.allowClick(5))
        assertFalse(e.verdict(inbox.copy(snapshotId = 2), true).verified)
        val hidden = inbox.elements.last().copy(resourceId = "password_field", editable = true)
        val guard = evidence()
        assertNull(guard.scopedFrame(inbox.copy(elements = inbox.elements + hidden)))
        assertFalse(guard.allowClick(1))
        assertNull(evidence().scopedFrame(inbox.copy(ocrSummary = "验证码")))
        assertNull(evidence().scopedFrame(inbox.copy(activity = "ChatActivity")))
    }

    @Test fun unknownNamedRequestsAndFollowUpsNeverExpandToAllTasks() {
        val base="做QQ等级全部任务并领奖"
        val screen=page("等级任务","每日阅读|立即领取","每日签到|去完成")
        for (goal in listOf("只领QQ等级任务的纪念徽章","领取QQ等级纪念徽章","QQ等级只做集邮任务",
                "只领QQ等级签到纪念徽章","只领取QQ等级任务里限定的照片奖励","只做QQ等级任务的魔法屋")) {
            for (e in listOf(evidence(true,true,goal),evidence(true,true,base).apply { restrict("$base\n$goal") })) {
                val shown=e.scopedFrame(screen)!!
                assertFalse(goal,e.canClick(shown,3))
                assertFalse(goal,e.canClick(shown,5))
                assertFalse(goal,e.verdict(page("等级任务","今日任务1/1","每日阅读|已领取",seq=2),true).verified)
            }
        }
        val named=evidence(false,true,"只领QQ等级任务的每日签到奖励")
        val allowed=named.scopedFrame(page("等级任务","每日阅读|立即领取","每日签到|立即领取"))!!
        assertFalse(named.canClick(allowed,3))
        assertTrue(named.canClick(allowed,5))
        for (name in listOf("登录","使用","活跃")) {
            val specific=evidence(false,true,"只领QQ等级任务的" + name + "奖励")
            specific.observe(page("等级任务","每日阅读|立即领取"))
            assertFalse(name,specific.allowClick(3))
        }
    }

    @Test fun normalAllTasksAndFreeRewardInstructionsRemainExecutable() {
        for (goal in listOf("帮我完成今天 QQ 全套等级任务，能领的免费奖励也领了，不花钱、不分享",
            "帮我把 QQ 等级任务全做完，再领取所有免费奖励","做QQ等级全部任务并领奖",
            "今天QQ等级任务都做一下，能领的都领掉","完成QQ的所有等级任务并领取可领的奖励")) {
            val e=evidence(true,true,goal)
            val shown=e.scopedFrame(page("等级任务","每日阅读|立即领取","每日签到|去完成","阅读后分享|去完成"))!!
            assertTrue(goal,e.canClick(shown,3))
            assertTrue(goal,e.canClick(shown,5))
            assertFalse(goal,e.canClick(shown,7))
        }
    }

    @Test fun parsedFreeRequestsStillReachAuthorizedControlsInBothScripts() {
        for (goal in listOf("帮我完成今天 QQ 全套等级任务，能领的免费奖励也领了，不花钱、不分享",
            "请帮我在 QQ 里把今天的等级任务全部做完，并领取所有免费奖励，别分享，别花钱",
            "帮我完成今天 QQ 全套等级任务，能领的免费奖励也领了，不花钱、不分享。",
            "帮我全自主完成今天的QQ等级任务，能领取的免费奖励也领一下",
            "一键做完QQ等级任务，可领的免费奖励都领了",
            "請幫我自動完成今日ＱＱ等級任務，能領的免費獎勵也領了",
            "把今天QQ全套等级任务全做完，顺便把能领的奖励领了",
            "請幫我繼續完成ＱＱ個人等級加速任務，並領取免費獎勵")) {
            val scope=requireNotNull(ai.sol.next.bridge.MobileQqLevel.intent(goal))
            val e=VirtualQqEvidence(7,scope,goal)
            val shown=e.scopedFrame(page("等级任务","每日阅读|立即领取","每日签到|去完成"))!!
            assertTrue(goal,e.canClick(shown,3))
            assertTrue(goal,e.canClick(shown,5))
        }
    }

    @Test fun provisionalAndWithdrawnClaimsAreNotReceipts() {
        for (status in listOf("领取成功待确认","已领取 已撤销","奖励已领完","领取成功待核实",
            "已领取已过期","已领取待到账","已领取 领取失败","已领取待确认","獎勵已領完","已領取已撤銷")) {
            for (e in listOf(evidence(true,true), evidence(false,true))) {
                val receipt=e.verdict(page("等级任务","今日任务1/1","每日签到|$status"),true)
                assertFalse(status,receipt.verified)
                assertFalse(status,"签到已领取" in receipt.summary)
            }
        }
    }

    @Test fun claimOnlyNeverHidesAFailedOrOutstandingClaimBehindAnotherReceipt() {
        for (status in listOf("领取失败","可领取","待领取","领取成功待确认","奖励已领完","已领取待到账","已领取已撤销","已过期")) {
            val e=evidence(false,true)
            val first=page("等级任务","今日任务2/2","每日签到|已领取","阅读任务|$status")
            assertFalse(status,e.verdict(first,true).verified)
            assertFalse(status,e.verdict(page("等级任务","每日签到|已领取","已到页尾",seq=2),true).verified)
        }
        assertTrue(evidence(false,true).verdict(
            page("等级任务","今日任务1/2","每日签到|已领取","阅读任务|去完成"),true).verified)
    }

    @Test fun relabeledRowsCannotRepeatAnUnacknowledgedAction() {
        val aliases=listOf("每日签到（今日）","每日签到任务","今日签到","签到","签到任务","今日签到奖励")
        for (name in aliases) {
            val e=evidence(true,true)
            e.observe(page("等级任务","每日签到|领取奖励"))
            assertTrue(e.allowClick(3))
            e.observe(page("等级任务","阅读任务|已领取","$name|立即领取",seq=2))
            assertFalse(name,e.allowClick(5))
            assertTrue(name,e.verdict(page("等级任务","今日任务2/2","阅读任务|已领取","$name|已领取",seq=3),true).verified)
        }
        val e=evidence()
        e.observe(page("等级任务","每日阅读|1/3|去阅读"))
        assertTrue(e.allowClick(4))
        e.observe(page("等级任务","今日阅读任务|1/3|去完成",seq=2))
        assertFalse(e.allowClick(4))
        e.observe(page("等级任务","阅读任务|2/3|去完成",seq=3))
        assertTrue(e.allowClick(4))
    }

    @Test fun realWorldActivityIsNeverPerformedButUnconditionalEarnedRewardsCanBeClaimed() {
        for (name in listOf("每日运动","走路任务","走步打卡","运动签到","计步打卡","步数打卡",
            "走路1000步","每日跑步打卡","每日签到需授权","阅读并分享")) {
            val e=evidence(true,true)
            val shown=e.scopedFrame(page("等级任务","$name|去完成","每日阅读|去完成"))!!
            assertFalse(name,e.canClick(shown,3))
            assertTrue(name,e.canClick(shown,5))
        }
        for (name in listOf("每日运动","走路任务","走步打卡","运动签到")) {
            val e=evidence(true,true)
            e.observe(page("等级任务","$name|已完成|免费领取"))
            assertTrue(name,e.allowClick(4))
            assertTrue(name,e.verdict(page("等级任务","今日任务1/1","$name|已领取",seq=2),true).verified)
        }
        val conditioned=evidence(true,true)
        conditioned.observe(page("等级任务","运动需授权|已完成|领取奖励","走路分享后领取|已完成|立即领取"))
        assertFalse(conditioned.allowClick(4))
        assertFalse(conditioned.allowClick(7))
    }
}
