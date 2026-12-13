package ai.sol.next.core.agent

import org.junit.Assert.*
import org.junit.Test

class GameDecisionWindowTest {
    private fun frame(seconds:String="3",timerId:String="turn_countdown",epoch:Long=1)=UiSnapshot(epoch,7,
        pkg="example.game",activity="Arena",osDeclaredGame=true,elements=listOf(
            UiElement(1,"text",seconds,resourceId=timerId,bounds=UiBounds(450,80,540,140)),
            UiElement(2,"button","确认选择",resourceId="choice_accept",bounds=UiBounds(300,600,500,700),clickable=true),
            UiElement(3,"text","当前装备：蓝色盾牌",resourceId="equipment",bounds=UiBounds(200,300,700,400))))
    private fun window()=GameDecisionWindow.observe(frame(),1000,true)!!
    @Test fun onlyExplicitGameCountdownsCreateAWindow() {
        assertEquals(3,window().seconds)
        assertEquals(4,GameDecisionWindow.observe(frame("剩余 4 秒",""),1000,true)!!.seconds)
        assertEquals(6,GameDecisionWindow.observe(frame("Time left: 6 seconds",""),1000,true)!!.seconds)
        assertNull(GameDecisionWindow.observe(frame("3","score"),1000,true))
        assertNull(GameDecisionWindow.observe(frame("03:12","clock"),1000,true))
        assertNull(GameDecisionWindow.observe(frame("30","turn_countdown"),1000,true))
        assertNull(GameDecisionWindow.observe(frame(),1000,false))
    }
    @Test fun adsDialogsAndMultiplePlayerTimersAreNotActionWindows() {
        assertNull(GameDecisionWindow.observe(frame().copy(elements=frame().elements+
            UiElement(8,"text","观看视频领取奖励",bounds=UiBounds(30,700,700,800))),1000,true))
        assertNull(GameDecisionWindow.observe(frame().copy(elements=frame().elements+
            UiElement(9,"text","2",resourceId="opponent_countdown",bounds=UiBounds(200,80,280,140))),1000,true))
        assertNull(GameDecisionWindow.observe(frame().copy(imeVisible=true),1000,true))
    }
    @Test fun aCurrentDecisionIsReboundToTheObservedTarget() {
        val w=window()
        val target=GameDecisionWindow.target(w,id=2)!!
        val fresh=frame("2",epoch=2).copy(elements=frame("2",epoch=2).elements.map {if(it.id==2)it.copy(id=22) else it})
        val checked=GameDecisionWindow.check(w,fresh,target,1500)
        assertTrue(checked.reason,checked.allowed)
        assertEquals(22,checked.element!!.id)
    }
    @Test fun expiredAndResetTimersCannotReuseAnOldDecision() {
        val w=window();val t=GameDecisionWindow.target(w,text="确认选择")
        assertFalse(GameDecisionWindow.check(w,frame("2",epoch=2),t,4100).allowed)
        assertFalse(GameDecisionWindow.check(w,frame("5",epoch=2),t,1300).allowed)
        assertFalse(GameDecisionWindow.check(w,frame("2",epoch=2),t,999).allowed)
        assertFalse(GameDecisionWindow.check(w,frame("","",2),t,1300).allowed)
    }
    @Test fun changedEquipmentMovedTargetAndDifferentDisplayRequireANewDecision() {
        val w=window();val t=GameDecisionWindow.target(w,x=400,y=650)
        val next=frame("2",epoch=2)
        assertFalse(GameDecisionWindow.check(w,next.copy(displayId=10),t,1300).allowed)
        assertFalse(GameDecisionWindow.check(w,next.copy(elements=next.elements.map {if(it.id==3)it.copy(label="当前装备：红色长剑") else it}),t,1300).allowed)
        assertFalse(GameDecisionWindow.check(w,next.copy(elements=next.elements.map {if(it.id==2)it.copy(bounds=UiBounds(600,600,900,700)) else it}),t,1300).allowed)
    }
    @Test fun targetIsChosenByTheCallerAndNeverInventedFromTheTimer() {
        val w=window()
        assertNull(GameDecisionWindow.target(w,id=1))
        assertNull(GameDecisionWindow.target(w,x=100,y=100))
        assertNull(GameDecisionWindow.target(w,text="无此按钮"))
        assertFalse(GameDecisionWindow.check(w,frame("2",epoch=2),null,1200).allowed)
    }
    @Test fun shortWindowWaitsUseSmallObservationsInsteadOfSeconds() {
        assertEquals(80,window().waitMs(2400,1000))
        assertEquals(20,window().waitMs(20,1000))
        assertEquals(0,window().waitMs(2400,5000))
        assertTrue(window().waitMs(2400,3800)<80)
        assertEquals(0,window().waitMs(-5,1000))
    }
}
