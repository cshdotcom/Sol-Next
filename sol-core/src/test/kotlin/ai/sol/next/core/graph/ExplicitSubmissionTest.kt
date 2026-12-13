package ai.sol.next.core.graph

import ai.sol.next.core.graph.ExplicitSubmission.Action
import ai.sol.next.core.graph.UnifiedInput.Route
import org.junit.Assert.*
import org.junit.Test

class ExplicitSubmissionTest {
    private fun classify(text:String) = ExplicitSubmission.classify(text,false,emptySet())
    private fun chat(text:String) = ExplicitSubmission.decide(false,false,false,classify(text))

    @Test fun chatCannotExecuteEvenWhenTheModelSaysTask() {
        for (prediction in Route.entries) {
            assertTrue(ExplicitSubmission.decide(false,false,false,prediction) in
                listOf(Action.TALK, Action.OFFER_TASK))
        }
        assertEquals(Action.OFFER_TASK,chat("打开设置检查亮度"))
        assertEquals(Action.TALK,chat("怎么打开设置检查亮度？"))
        assertEquals(Action.TALK,chat("只解释，不要操作，打开设置有什么用？"))
    }

    @Test fun selectedTaskCannotBeSilentlyDowngradedByAClassifier() {
        for (prediction in Route.entries) {
            assertEquals(Action.START,ExplicitSubmission.decide(true,false,false,prediction))
            assertEquals(Action.ADD,ExplicitSubmission.decide(true,true,false,prediction))
        }
    }

    @Test fun appOnlyTravelIsAnOfferEvenWhenTheRequestedOutputIsAPlan() {
        val request="我明天从南通出发去北京，去北京天安门玩，然后在那住一晚，然后从北京回南通，"+
            "然后再从南通去上海，然后再从上海回到南通，然后再从南通去无锡，然后再从无锡回到南通，"+
            "然后再从南通到南京，然后再从南京再到南通，每到一个地方都要住一晚上，然后玩的话，无锡到太湖，南京到夫子庙。"+
            "帮我规划大交通、小交通，然后帮我规划住宿、吃饭，小交通用高德 App，大交通用去哪儿 App，到一个新地方都要留一晚上，不是当天就来回，只用app规划"
        for (raw in listOf(request,request+"，给我整理一份行程表",request.replace("出发去","出发，去"))) {
            assertEquals(Action.OFFER_TASK,chat(raw))
            assertEquals(Action.START,ExplicitSubmission.decide(true,false,false,classify(raw)))
        }
        assertEquals(Action.TALK,chat("只解释，不要执行。"+request))
    }

    @Test fun longInputDoesNotHideAnActionInTheMiddle() {
        val text="背景信息。".repeat(330)+"打开手机上的设置，查看当前屏幕亮度。"+"附加内容。".repeat(168)
        assertEquals(Action.OFFER_TASK,chat(text))
        assertEquals(Action.TALK,chat("请解释下面这段话，不要执行。"+text))
    }

    @Test fun onlyCommandsForTheCurrentThreadCanControlTheActiveTask() {
        assertNull(ExplicitSubmission.control("停止任务",false,false))
        assertEquals(Action.STOP,ExplicitSubmission.control("停止任务",true,false))
        assertEquals(Action.PAUSE,ExplicitSubmission.control("暂停",true,false))
        assertNull(ExplicitSubmission.control("继续",true,false))
        assertEquals(Action.RESUME,ExplicitSubmission.control("继续",true,true))
        assertEquals(Action.STEER,ExplicitSubmission.control("切回单屏",true,false))
        assertEquals(Action.ADD,ExplicitSubmission.decide(true,true,true,Route.ADD))
        assertEquals(Action.STEER,ExplicitSubmission.decide(true,true,true,Route.STEER))
        assertEquals(Action.TALK,ExplicitSubmission.decide(false,true,true,Route.STEER))
        assertEquals(Action.OFFER_TASK,ExplicitSubmission.decide(false,true,true,Route.STEER,true))
    }

    @Test fun retryIsExplicitAndDoesNotHijackAQuestion() {
        assertEquals(Action.OFFER_TASK,chat("继续未完成的行程"))
        assertEquals(Action.OFFER_TASK,chat("只重试未完成项"))
        assertEquals(Action.TALK,chat("怎么继续未完成的行程？"))
    }
}
