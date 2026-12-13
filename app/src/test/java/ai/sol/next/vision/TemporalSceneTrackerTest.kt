package ai.sol.next.vision

import org.junit.Assert.*
import org.junit.Test

class TemporalSceneTrackerTest {
    private fun frame(x:Int?=null,color:Int=0xffff0000.toInt())=IntArray(64*36) {i->
        if(x!=null && i%64 in x until x+5 && i/64 in 12..16)color else 0xff000000.toInt()
    }
    @Test fun movingRegionHasDirectionWithoutSemanticOrActionClaims() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",1080,2400,1000,frame(10))
        val moved=tracker.observe(1,"game.a",1080,2400,1100,frame(14))
        assertTrue(moved.notes.any {"向右" in it})
        assertTrue(moved.change>0)
        assertTrue("不能据此认定对象" in moved.summary())
        assertFalse(moved.notes.any {"敌人" in it || "胜利" in it || "点击" in it})
    }
    @Test fun disappearanceAndReappearanceStayUncertain() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",100,200,1000,frame(10))
        val hidden=tracker.observe(1,"game.a",100,200,1100,frame())
        assertTrue(hidden.notes.any {"暂不可见" in it && "可能遮挡" in it})
        val restored=tracker.observe(1,"game.a",100,200,1200,frame(12))
        assertTrue(restored.notes.any {"相似区域重现" in it && "尚未确认" in it})
    }
    @Test fun displayAndApplicationDoNotShareTracks() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",100,200,1000,frame(10))
        assertTrue(tracker.observe(2,"game.a",100,200,1100,frame(14)).notes.all {"向右" !in it})
        val other=tracker.observe(1,"game.b",100,200,1100,frame(14))
        assertTrue(other.reset)
        assertFalse(other.notes.any {"向右" in it})
    }
    @Test fun geometryTimeAndSceneChangesDiscardOldAssociations() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",100,200,1000,frame(10))
        assertTrue(tracker.observe(1,"game.a",200,100,1100,frame(14)).reset)
        assertTrue(tracker.observe(1,"game.a",200,100,5000,frame(16)).reset)
        val cut=tracker.observe(1,"game.a",200,100,5100,IntArray(64*36){0xffffffff.toInt()})
        assertTrue(cut.reset)
        assertFalse(cut.notes.any {"向" in it})
    }
    @Test fun duplicateFramesAndLongOcclusionNeverReviveAnOldTrackAsCertain() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",100,200,1000,frame(10))
        assertTrue(tracker.observe(1,"game.a",100,200,1000,frame(14)).notes.any {"过期" in it})
        tracker.observe(1,"game.a",100,200,1300,frame())
        val later=tracker.observe(1,"game.a",100,200,1900,frame(15))
        assertFalse(later.notes.any {"重现" in it})
        assertTrue(later.notes.any {"身份未知" in it})
    }

    @Test fun observationIdentifiersCannotBeConfusedWithUiElementHandles() {
        val tracker=TemporalSceneTracker()
        tracker.observe(1,"game.a",100,200,1000,frame(10))
        val moved=tracker.observe(1,"game.a",100,200,1100,frame(14))
        val lost=tracker.observe(1,"game.a",100,200,1200,frame())
        val returned=tracker.observe(1,"game.a",100,200,1300,frame(15))
        for(observation in listOf(moved,lost,returned)) {
            assertTrue(observation.notes.any {"视觉片段 T" in it})
            assertTrue("不是可点击控件编号" in observation.summary())
            assertTrue("不可作为操作目标" in observation.summary())
            assertFalse(Regex("#[0-9]+").containsMatchIn(observation.summary()))
        }
    }
}
