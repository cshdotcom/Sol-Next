// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class MobileVoiceRulesTest {
    @Test fun stopSharingAndTakingBackControlNeverBecomeModelPrompts() {
        for (s in listOf("停止共享", "请结束屏幕共享。", "关闭共享屏幕！", "Stop screen sharing", "stop sharing my screen")) {
            assertEquals(s, DockVoiceExit.SHARE, MobileVoiceRules.dockExit(s))
            assertEquals(MobileUtterance.REJECT, MobileVoiceRules.parse(s))
        }
        for (s in listOf("停止接管", "立即接回", "接回控制", "接回控制权", "结束主屏接管", "take back control")) {
            assertEquals(s, DockVoiceExit.CONTROL, MobileVoiceRules.dockExit(s))
            assertNotEquals(MobileUtterance.STEER, MobileVoiceRules.parse(s))
        }
        for (s in listOf("怎么停止共享？", "不要停止接管", "结束语音", "暂停", "How do I stop sharing?")) {
            assertEquals(s, null, MobileVoiceRules.dockExit(s))
        }
        assertEquals(MobileUtterance.END, MobileVoiceRules.parse("停止语音。"))
    }

    private val screen=SlotView("a",1,"A","read","field",15,"shell_vd","running",false,"",
        previewEpoch=3,controlEpoch=5,taskActive=true)
    @Test fun userMayEndVoiceWithoutStoppingTheTask() {
        for (s in listOf(" 结束语音。","关掉麦克风","STOP listening.")) assertEquals(MobileUtterance.END,MobileVoiceRules.parse(s))
        for (s in listOf("停！","别动","停止执行","stop now")) assertEquals(MobileUtterance.STOP,MobileVoiceRules.parse(s))
        assertNotEquals(MobileUtterance.STOP,MobileVoiceRules.parse("不要停止，改找下一项"))
        assertEquals(MobileUtterance.PAUSE,MobileVoiceRules.parse("等一下"))
        assertEquals(MobileUtterance.RESUME,MobileVoiceRules.parse("继续执行"))
        assertEquals(MobileUtterance.STEER,MobileVoiceRules.parse("只看近三天的数据"))
        assertEquals(MobileUtterance.STOP,MobileVoiceRules.parse("  stop\n\t now  "))
    }
    @Test fun noCrossDisplayOrVoiceConfirmation() {
        for (s in listOf("停止二号屏","让第2屏继续","切换屏幕","停掉所有虚拟屏","把结果发给老板","确认","付款","yes"," "))
            assertEquals(s,MobileUtterance.REJECT,MobileVoiceRules.parse(s))
    }
    @Test fun delayedResultNeverMovesToAnotherWorkerOrDisplay() {
        assertTrue(MobileVoiceRules.sameTurn(screen.copy(frameVersion=41,lastStep="new"),screen))
        for(s in listOf(screen.copy(id="b"),screen.copy(displayId=0),screen.copy(displayId=3),
            screen.copy(previewEpoch=6),screen.copy(controlEpoch=6),screen.copy(waitingForConfirmation=true),
            screen.copy(humanTakeover=true),screen.copy(isSecureProtected=true),screen.copy(taskActive=false),
            screen.copy(task="different"),screen.copy(status="done")))
            assertFalse(MobileVoiceRules.sameTurn(s,screen))
    }
    @Test fun noActionFromReadback() {
        assertTrue(MobileVoiceRules.echo("点击发送。","现在要点击发送"))
        assertTrue(MobileVoiceRules.echo("这块屏幕上有一个文件","这个屏幕上有一个文件。"))
        assertFalse(MobileVoiceRules.echo("等一下","已找到三个文件"))
        assertFalse(MobileVoiceRules.echo("停止",""))
    }
    @Test fun onlyChangedFramesAdvanceAfterSuccess() {
        val d=MobileFrameDelta()
        val a=IntArray(16){127}
        assertTrue(d.changed(a));assertTrue(d.changed(a))
        d.sent(a); assertFalse(d.changed(a))
        a[1]=105; a[3]=145; assertFalse(d.changed(a))
        a[1]=25; a[2]=20; a[3]=22; assertTrue(d.changed(a))
        d.sent(a);assertFalse(d.changed(a))
    }
}
