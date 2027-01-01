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

    private val running=slot.copy(contentReady=true,taskActive=true,controlEpoch=8)
    private val screen=dockScreens(listOf(running)).single()
    private val monitor=DockState(open=true,grid=true,monitor=screen,screens=listOf(screen))

    @Test fun onlyAnExplicitVisibleSelectionCanShowFramesOrReceiveTypedGuidance(){
        assertEquals(screen,monitor.currentMonitor())
        assertTrue(monitor.protectPanel(false))
        assertFalse(monitor.canSubmitFromKeyboard)
        assertTrue(screen.guidance)
        assertTrue(screen.canRender(running))
        for(s in listOf(monitor.copy(monitor=null),monitor.copy(grid=false),monitor.copy(open=false),
            monitor.copy(sharing=true),monitor.copy(control=true),monitor.copy(confirm=true),
            monitor.copy(working=true),monitor.copy(screens=emptyList())))assertNull(s.currentMonitor())
    }

    @Test fun secureOrStaleFramesAreRejectedEvenBeforeTheSelectionRefreshes(){
        for(current in listOf(running.copy(isSecureProtected=true),running.copy(contentReady=false),
            running.copy(previewEpoch=3),running.copy(controlEpoch=10),running.copy(humanTakeover=true),
            running.copy(displayId=0),running.copy(backendMode="worker_screen"),running.copy(id="other")))
            assertFalse(screen.canRender(current))
        assertFalse(screen.canRender(null))
        val protectedScreen=dockScreens(listOf(running.copy(isSecureProtected=true))).single()
        assertFalse(protectedScreen.canRender(running))
        assertFalse(protectedScreen.guidance)
        assertFalse(dockScreens(listOf(running.copy(waitingForConfirmation=true))).single().guidance)
        assertFalse(dockScreens(listOf(running.copy(acceptsGuidance=false))).single().guidance)
    }

    @Test fun foldedMonitorOnlyFollowsTheExplicitActiveTaskAndDoesNotExposeItsContents(){
        val folded=DockState(tracked=screen,screens=listOf(screen))
        assertEquals(screen,folded.currentTracked())
        assertFalse(folded.compactLabel.contains("private"))
        assertFalse(folded.protectPanel(false))
        val next=running.copy(lastStep="第 8/90 步 · private text",frameVersion=44)
        assertEquals("第 8 步",folded.copy(screens=dockScreens(listOf(next))).currentTracked()?.status)
        assertTrue(screen.canStop(next))
        assertNull(folded.copy(open=true).currentTracked())
        assertNull(folded.copy(listening=true).currentTracked())
        for(current in listOf(running.copy(taskActive=false),running.copy(status="done"),
            running.copy(controlEpoch=9),running.copy(humanTakeover=true),running.copy(previewEpoch=3),
            running.copy(displayId=15),running.copy(id="another"))) {
            assertFalse(screen.canStop(current))
            assertNull(folded.copy(screens=dockScreens(listOf(current))).currentTracked())
        }
    }

    @Test fun liveVoiceRequiresAQuietSurfaceAndExplicitTargetInThePicker(){
        assertTrue(DockState(open=true).canStartSkydive)
        assertTrue(monitor.canStartSkydive)
        for(blocked in listOf(monitor.copy(open=false),monitor.copy(monitor=null),
            monitor.copy(confirm=true),monitor.copy(sharing=true),monitor.copy(working=true),
            monitor.copy(control=true),monitor.copy(preparingVoice=true),monitor.copy(listening=true),
            monitor.copy(speaking=true),monitor.copy(monitor=screen.copy(manual=true)),
            monitor.copy(monitor=screen.copy(shielded=true)),monitor.copy(monitor=screen.copy(waiting=true)))) {
            assertFalse(blocked.canStartSkydive)
        }
    }

    @Test fun foldedLiveVoiceRetainsAnExitAndUsesNoTranscriptAsItsCaption(){
        val voice=DockSkydiveState(active=true,listening=true,target=screen,statusText="private")
        val panel=monitor.copy(liveVoice=voice)
        assertTrue(panel.voiceActive)
        assertTrue(panel.needsStop)
        assertTrue(panel.protectPanel(false))
        assertFalse(panel.canStartSkydive)
        assertFalse(panel.canSubmitFromKeyboard)
        val folded=panel.copy(open=false,grid=false,monitor=null)
        val visibility=DockVisibility().apply { update(true,true) }
        assertTrue(visibility.visible(folded))
        assertEquals("正在听",folded.compactLabel)
        assertEquals("已静音",folded.copy(liveVoice=voice.copy(muted=true)).compactLabel)
        assertFalse(folded.protectPanel(false))
        assertFalse(visibility.visible(folded.copy(liveVoice=DockSkydiveState())))
    }

    @Test fun newlyAssignedVoiceDisplayNeverFollowsFocusOrAnOlderLease(){
        val assigned=screen.copy(key="voice",number=2,display=44)
        val call=monitor.copy(liveVoice=DockSkydiveState(active=true,target=assigned))
        assertNull(call.currentMonitor())
        val screens=listOf(screen,assigned)
        assertEquals(assigned,call.copy(screens=screens).currentMonitor())
        assertNull(call.copy(screens=listOf(screen,assigned.copy(revision=100))).currentMonitor())
        assertNull(call.copy(screens=screens,open=false).currentMonitor())
        assertNull(call.copy(liveVoice=DockSkydiveState(active=true)).currentMonitor())
    }
}
