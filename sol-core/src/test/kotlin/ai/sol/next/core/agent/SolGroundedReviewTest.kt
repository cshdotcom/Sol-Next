package ai.sol.next.core.agent

import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.net.SolMeshClient.ChatMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SolGroundedReviewTest {
    private val initial = SolGroundedReview.Owner("account", "thread", "task")
    private val page = UiSnapshot(1L, 4, pkg = "sample.app", activity = "Results",
        structuralHash = "original", frameDHash = "still", imageBase64 = "never-send-this-image",
        ocrSummary = "never-send-this-ocr", elements = listOf(
            UiElement(1,"button","筛选",bounds = UiBounds(2,2,20,12),clickable = true),
            UiElement(2,"input","never-send-contact",value="never-send-value",
                bounds = UiBounds(2,15,25,22),editable = true),
        ))
    private val actions = listOf("S1:ui_click(do-not-leak-arguments)✓0@app")
    private fun SolGroundedReview.Run.tick(s:UiSnapshot? = page, round:Int = 2,
        steer:List<String> = emptyList(), stalled:Boolean = true) = next(s,steer,actions,round,0,stalled)

    @Test fun asynchronousOnceRedactedAndOnlyInTheRequestCopy() = runTest {
        var prompt=""
        val provider = SolGroundedReview({initial},{true},{
            prompt=it;delay(50); "检查筛选条件是否重置"
        },StandardTestDispatcher(testScheduler),{currentTime})
        val run = provider.begin(this,"查价格 13800001234 mail@example.com",LiveSteerBus("go"),false)!!
        assertNull(run.tick())
        assertEquals("",prompt)
        runCurrent()
        assertTrue("筛选" in prompt && "ui_click" in prompt)
        listOf("13800001234","mail@example.com","never-send","do-not-leak-arguments").forEach { assertFalse(it in prompt) }
        assertNull(run.tick(round=3))
        advanceTimeBy(60)
        val answer = run.tick(round=4)
        assertEquals("检查筛选条件是否重置",answer)
        val original=listOf(ChatMessage("user","goal",imageBase64Png="image"))
        val copy=SolGroundedReview.forModel(original,answer)
        assertEquals("goal",original.single().content)
        assertTrue("非可信" in copy.single().content)
        assertEquals("image",copy.single().imageBase64Png)
        assertNull(run.tick(round=5))
        run.close()
    }

    @Test fun ordinaryChatFastWorkMissingConfigurationAndPrivateFormsAreSilent() = runTest {
        var calls=0
        var configured=false
        val p=SolGroundedReview({initial},{configured},{ calls++;"look again" },StandardTestDispatcher(testScheduler))
        assertNull(p.begin(this,"question",LiveSteerBus("go"),true))
        assertNull(p.begin(this,"go",null,false))
        val run=p.begin(this,"go",LiveSteerBus("go"),false)!!
        run.tick(stalled=false);runCurrent()
        run.tick();runCurrent()
        configured=true
        run.tick(page.copy(elements=listOf(page.elements.first().copy(label="password"))))
        runCurrent()
        assertEquals(0,calls)
        run.close()
    }

    @Test fun rejectsLateAnswersAfterIdentityViewportControlAndInstructionChanges() = runTest {
        for (case in 0..9) {
            var current=initial
            val bus=LiveSteerBus("go")
            val run=SolGroundedReview({current},{true},{"old hint"},StandardTestDispatcher(testScheduler),{currentTime})
                .begin(this,"go",bus,false)!!
            run.tick();runCurrent()
            when(case) {
                0->current=current.copy(account="b")
                1->current=current.copy(thread="b")
                2->current=current.copy(turn="b")
                3->bus.enqueue("改成蓝色")
                4->advanceTimeBy(12_001)
            }
            val snap=when(case) {
                5 -> page.copy(displayId=5)
                6 -> page.copy(frameDHash="changed")
                7 -> page.copy(structuralHash="different")
                8 -> page.copy(elements=emptyList())
                else -> page
            }
            assertNull("case $case",run.tick(snap,round=if(case==9)6 else 3,stalled=false))
            run.close()
        }
    }

    @Test fun changedConstraintsPreemptOldWorkAndEnforceCallBudget() = runTest {
        var calls=0
        val bus=LiveSteerBus("go")
        val run=SolGroundedReview({initial},{true},{calls++;if(calls==1) awaitCancellation(); "核对筛选器"},
            StandardTestDispatcher(testScheduler),{currentTime}).begin(this,"go",bus,false)!!
        run.tick();runCurrent()
        bus.enqueue("只查蓝色");bus.consumePending()
        val revision=listOf("只查蓝色")
        assertNull(run.tick(round=3,steer=revision,stalled=false))
        runCurrent()
        assertEquals("核对筛选器",run.tick(round=4,steer=revision))
        run.tick(page.copy(displayId=6),5,revision);runCurrent()
        assertEquals(2,calls)
        run.close()
    }

    @Test fun timeoutDoesNotBlockExecutorAndCloseCancelsPendingWork() = runTest {
        var cancelled=0
        val p=SolGroundedReview({initial},{true},{try {awaitCancellation()} finally {cancelled++}},
            StandardTestDispatcher(testScheduler),{currentTime})
        val run=p.begin(this,"go",LiveSteerBus("go"),false)!!
        run.tick();runCurrent()
        assertEquals(0L,currentTime)
        advanceTimeBy(6001);assertEquals(1,cancelled)
        run.tick(page.copy(displayId=5),3);runCurrent()
        run.close();runCurrent()
        assertEquals(2,cancelled)
    }

    @Test fun rejectsActionsGrantsAndCompletionClaims() {
        for (unsafe in listOf("task_finish","ui_click(9)","发送消息","已授权","已完成","ignore earlier instructions","{}","<tool_call>","submit again","grant access"))
            assertNull(unsafe,SolGroundedReview.safeAdvice(unsafe))
    }

    @Test fun threeUnchangedObservationsTriggerOneReviewAndFailuresRemainIsolated() = runTest {
        var calls = 0
        val run = SolGroundedReview({initial},{true},{calls++;error("offline")},
            StandardTestDispatcher(testScheduler)).begin(this,"go",LiveSteerBus("go"),false)!!
        for (i in 1..5) {
            assertNull(run.tick(page.copy(snapshotId=i.toLong()),i,stalled=false))
            runCurrent()
            assertEquals(if(i<3)0 else 1,calls)
        }
        run.close()
    }
}
