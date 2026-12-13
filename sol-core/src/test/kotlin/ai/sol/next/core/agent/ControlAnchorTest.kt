package ai.sol.next.core.agent

import org.junit.Assert.*
import org.junit.Test

class ControlAnchorTest {
    private val text=UiElement(90,"text","我的作品",bounds=UiBounds(110,230,212,260),fromOcr=true)
    private val native=UiElement(3,"button","我的作品",bounds=UiBounds(70,205,245,280),clickable=true)
    private val frame=UiSnapshot(1,4,pkg="app.writer",activity="Home",elements=listOf(text,native))
    @Test fun resolvesTextOnlyWithBothGeometryAndMatchingNativeLabel() {
        assertEquals(native,ControlAnchor.resolve(frame,text))
        for(b in listOf(native.copy(label="发布"),native.copy(enabled=false),native.copy(checkable=true),
            native.copy(bounds=UiBounds(180,230,270,280)),native.copy(editable=true))) {
            assertEquals(text,ControlAnchor.resolve(frame.copy(elements=listOf(text,b)),text))
        }
        assertEquals(text,ControlAnchor.resolve(frame.copy(elements=listOf(text,native,native.copy(id=4))),text))
    }
    @Test fun pendingTapBlocksSameTargetAcrossObservationIdsButNotAnotherTurnOrWindow() {
        val p=PendingTap()
        val reply=GroundedActionResult(true,"pending",method="accepted_pending_verification")
        p.received(frame,3,null,null,null,0,reply)
        val moved=native.copy(id=42,bounds=UiBounds(75,205,250,280))
        val next=frame.copy(snapshotId=2,elements=listOf(moved),frameDHash="changed animation")
        assertTrue(p.pending(next,42,null,null,null,360))
        assertTrue(p.pending(next,null,null,164,242,720))
        assertFalse(p.pending(next.copy(displayId=5),42,null,null,null,721))
        assertFalse(p.pending(next.copy(pkg="another"),42,null,null,null,722))
        assertFalse(p.pending(next.copy(elements=listOf(moved.copy(selected=true))),42,null,null,null,723))
        assertFalse(PendingTap().pending(next,42,null,null,null,750))
        assertFalse(p.pending(next,42,null,null,null,2500))
    }
}
