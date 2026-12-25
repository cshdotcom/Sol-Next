// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class FreefallDockTest {
    @Test fun displaysDescribeTheScopeOfControl() {
        val app=DockState(open=true,freefall=true)
        val prompt=app.copy(confirm=true).dockNotice
        val running=app.copy(control=true).dockNotice
        assertTrue(prompt.contains("只操作当前应用"))
        assertTrue(running.contains("当前应用"))
        assertTrue(running.contains("随时接回"))
        assertTrue(app.copy(freefall=false,control=true).dockNotice.contains("主屏"))
        assertFalse(listOf(prompt,running).any { it.contains("freefall", ignoreCase=true) })
    }

    @Test fun selectingFreefallIsNotConsentToExecute() {
        val ready=DockState(open=true)
        assertTrue(ready.showFreefall)
        assertFalse(ready.freefall)
        val selected=ready.copy(confirm=true,freefall=true)
        assertFalse(selected.control)
        assertFalse(selected.showFreefall)
        assertFalse(selected.canSubmitFromKeyboard)
        assertEquals(DockPhase.WAITING,selected.phase)
        for (word in listOf("点箭头","当前屏幕画面","所选模型","操作当前应用","产生用量","随时接回"))
            assertTrue(word,selected.dockNotice.contains(word))
        val ordinary=selected.copy(freefall=false)
        assertTrue(ordinary.canSubmitFromKeyboard)
        assertTrue(ordinary.dockNotice.contains("整个手机主屏"))
        assertFalse(ordinary.dockNotice.contains("Freefall"))
    }

    @Test fun takeoverKeepsHandbackWhileListeningOrSteering() {
        val active=DockState(control=true,working=true,freefall=true)
        for(open in listOf(true,false)) for(listening in listOf(true,false)) {
            val state=active.copy(open=open,listening=listening)
            assertTrue(state.needsStop)
            assertFalse(state.showFreefall)
            assertEquals("接回控制",state.compactLabel)
            assertEquals(if(listening)DockPhase.LISTENING else DockPhase.WORKING,state.phase)
            assertEquals(!listening,state.canSubmitFromKeyboard)
        }
    }

    @Test fun voiceAndSharingStayDistinctFromFreefall() {
        assertTrue(DockState(sharing=true).showFreefall)
        assertFalse(DockState(listening=true).showFreefall)
        val connecting = DockState(preparingVoice=true)
        assertFalse(connecting.showFreefall)
        assertTrue(connecting.needsStop)
        assertFalse(connecting.canSubmitFromKeyboard)
        assertFalse(connecting.copy(confirm=true,freefall=true).canSubmitFromKeyboard)
        assertEquals(DockPhase.WAITING, connecting.phase)
        assertEquals(DockPhase.ERROR, DockState(status=MobileDockVoice.DOWNLOAD_ASR).phase)
        assertTrue(DockState(sharing=true).needsStop)
        assertTrue(DockState(working=true).needsStop)
        assertFalse(DockState().needsStop)
    }

    @Test fun visualPhasesRepresentRealDockSignals() {
        assertEquals(DockPhase.IDLE,DockState().phase)
        assertEquals(DockPhase.THINKING,DockState(working=true).phase)
        assertEquals(DockPhase.WORKING,DockState(control=true).phase)
        assertEquals(DockPhase.PAUSED,DockState(answer="已停止接管").phase)
        assertEquals(DockPhase.ERROR,DockState(answer="未取得回答，请检查连接").phase)
        assertEquals(DockPhase.DONE,DockState(answer="已打开周计划").phase)
        assertFalse(DockState(answer="private reply").compactLabel.contains("private"))
    }
}
