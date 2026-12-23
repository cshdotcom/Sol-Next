// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.freefall

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FreefallDriverTest {
    private class Fixture {
        var available = true
        var responses = 0
        var reads = 0
        val steps = mutableListOf<String>()
        var revision = 0
        var steer = listOf<String>()
        var onRead: (Int) -> Unit = {}
        var output: suspend (Int)->String = { "click 100 300" }
        var dispatch: (FreefallStep) -> Boolean = { true }
        var canRead = true
        var parser: suspend (String)->FreefallStep? = { FreefallPlan.parse(it) }
        suspend fun run(): FreefallResult = FreefallDriver(
            {available},{steer},{
                onRead(++reads)
                if (canRead) FreefallFrame("jpeg", revision.toString(), false) else null
            },{ _,_,_ -> output(++responses) }, {parser(it)}, {action, expected, corrections ->
                check(expected==revision.toString() && corrections==steer)
                steps.add(action.op)
                dispatch(action)
            },{}
        ).run("在当前应用查看详情，不发布")
    }

    @Test fun checksTheResultOnANewFrame() = runBlocking {
        val f=Fixture()
        f.output={if (it==1) "click 100 300" else "done \"已打开详情\""}
        f.dispatch={ f.revision++; true }
        assertEquals("done", f.run().state)
        assertEquals(listOf("tap_xy"),f.steps)
        assertEquals(4,f.reads)
    }
    @Test fun neverTrustAnUnchangedReceiptOrDoubleTap() = runBlocking {
        for (line in listOf("click 100 300","click 119 310","done \"已打开详情\"","type \"test\"")) {
            val f=Fixture()
            f.output={if(it==1)"click 100 300" else line}
            assertEquals("need_user",f.run().state)
            assertEquals(1, f.steps.size)
        }
    }
    @Test fun staleAndMovingTargets() = runBlocking {
        val f=Fixture()
        f.onRead={f.revision++}
        assertEquals("need_user", f.run().state)
        assertEquals(3, f.responses)
        assertTrue(f.steps.isEmpty())
    }
    @Test fun rejectStaleModelOnEveryBoundary() = runBlocking {
        for (phase in 0..4) {
            val f=Fixture()
            if(phase==0) f.available=false
            if(phase==1||phase==4) f.onRead={if (it==phase.coerceAtMost(2)) f.available=false}
            if(phase==2) f.output={f.available=false;"click 100 300"}
            if(phase==3) f.parser={f.available=false;FreefallPlan.parse(it)}
            assertEquals("need_user",f.run().state)
            assertTrue(f.steps.isEmpty())
        }
    }
    @Test fun handbackCancelsOutstandingModel() = runBlocking {
        val f=Fixture()
        val started=CompletableDeferred<Unit>()
        f.output={started.complete(Unit); awaitCancellation()}
        val task=async { f.run() }
        started.await()
        task.cancelAndJoin()
        assertEquals(1,f.responses)
        assertTrue(f.steps.isEmpty())
    }
    @Test fun newInstructionReplacesOutstandingClick() = runBlocking {
        val f=Fixture()
        f.output={if(it==1){ f.steer=listOf("停止");"click 100 300" } else "say \"请接回\""}
        f.run()
        assertTrue(f.steps.isEmpty())
        assertEquals(2,f.responses)
    }
    @Test fun noRetryWhenStatusIsUnknown() = runBlocking {
        val f=Fixture()
        f.dispatch={false}
        assertEquals("need_user",f.run().state)
        assertEquals(1,f.responses)
        assertEquals(1,f.steps.size)
        val offline=Fixture()
        offline.output={error("transport")}
        assertEquals("need_user",offline.run().state)
        assertEquals(1,offline.responses)
    }
    @Test fun protectedScreenAndProtocolFailureNeverAct() = runBlocking {
        val guarded=Fixture()
        guarded.canRead=false
        guarded.run()
        assertEquals(0,guarded.responses)
        for (bad in listOf("press home","click 42 60\nclick 22 29", "wait 50", "launch \"Settings\"")) {
            val f=Fixture()
            f.output={bad}
            assertEquals("need_user",f.run().state)
            assertTrue(f.steps.isEmpty())
        }
        assertFalse(FreefallBoundary.pageSafe("验证码"))
        assertFalse(FreefallBoundary.targetSafe("确认发布"))
        assertTrue(FreefallBoundary.targetSafe("下一页"))
    }
    @Test fun noEndlessWait() = runBlocking {
        val f=Fixture()
        f.output={"wait 400"}
        assertEquals("need_user",f.run().state)
        assertEquals(4,f.responses)
        assertTrue(f.steps.isEmpty())
    }
}
