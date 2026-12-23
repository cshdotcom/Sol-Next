// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileTaskTextControlTest {
    private val running = SlotView(
        id = "v1", index = 1, title = "虚拟屏 1", task = "搜索耳机",
        appPkg = "com.example", displayId = 12, backendMode = "shell_vd",
        status = "running", humanTakeover = false, lastStep = "执行中",
        taskActive = true, controlEpoch = 4,
    )

    private fun request(text: String) = CodexScreenRequest("m1", text, "target")

    @Test fun exactCommittedTextMapsToOneControlOnly() {
        assertEquals(MobileTaskTextControl.PAUSE, request("暂停").textControl("target", manual = false))
        assertEquals(MobileTaskTextControl.PAUSE, request("暂停。").textControl("target", manual = false))
        assertEquals(MobileTaskTextControl.STOP, request("停止当前任务").textControl("target", manual = false))
        assertEquals(MobileTaskTextControl.STOP, request("stop task").textControl("target", manual = false))
    }

    @Test fun quotedCompoundAndReferenceTextRemainOrdinaryGuidance() {
        for (text in listOf(
            "引用：停止当前任务", "停止当前任务，然后打开QQ", "“停止”", "停止一下并告诉我原因",
            "请停止当前任务", "停止当前任务？",
        )) assertNull(request(text).textControl("target", manual = false))
        assertNull(request("停止").textControl("other", manual = false))
        assertNull(request("停止").textControl("target", manual = true))
    }

    @Test fun capturedSlotMustStillBeTheSameRunningVirtualTask() {
        assertTrue(request("停止").canControlTask("target", "v1", running, running))
        assertFalse(request("停止").canControlTask("target", "v2", running, running))
        assertFalse(request("停止").canControlTask("target", "v1", running, running.copy(controlEpoch = 5)))
        assertFalse(request("停止").canControlTask("target", "v1", running, running.copy(displayId = -1)))
        assertFalse(request("停止").canControlTask("target", "v1", running, running.copy(status = "done", taskActive = false)))
        assertFalse(request("停止").canControlTask("target", "v1", running.copy(humanTakeover = true), running))
    }
}
