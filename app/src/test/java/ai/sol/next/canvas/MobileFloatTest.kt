// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class MobileFloatTest {
    private val slot=SlotView("w",1,"hidden","private","example",11,"shell_vd","running",false,
        "第 3/90 步 · private",resultSummary="private",previewEpoch=2)
    @Test fun onlyLiveDistinctOffscreenDisplaysAndNoPrivateLabels(){
        val cards=dockScreens(listOf(slot,slot.copy(id="copy"),slot.copy(displayId=0),slot.copy(displayId=4,backendMode="worker_screen")))
        assertEquals(1,cards.size)
        assertFalse(cards.single().status.contains("private"))
        assertTrue(cards.single().matches(slot.copy(frameVersion=8,logVersion=4)))
        assertFalse(cards.single().matches(slot.copy(previewEpoch=3)))
        assertFalse(cards.single().matches(slot.copy(displayId=0)))
    }
    @Test fun changingFrameNeverRebuildsTheExternalControl(){
        assertEquals(dockScreens(listOf(slot)),dockScreens(listOf(slot.copy(frameVersion=112,logVersion=23))))
        assertEquals("系统保护",dockScreens(listOf(slot.copy(isSecureProtected=true))).single().status)
    }
    @Test fun onlyLiveStatesIndicateListeningOrControl(){
        assertEquals("",DockState().compactLabel)
        assertEquals("接回控制",DockState(control=true,working=true).compactLabel)
        assertEquals("共享中",DockState(sharing=true).compactLabel)
        assertEquals("正在听",DockState(listening=true,sharing=true).compactLabel)
    }
}
