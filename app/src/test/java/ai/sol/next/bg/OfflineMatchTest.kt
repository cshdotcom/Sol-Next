// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.VirtualScreenFeed.Frame
import org.junit.Assert.*
import org.junit.Test

class OfflineMatchTest {
    private val title = UiItem(12,"txt","本局已结束","","message","TextView",
        100,120,300,170,500,435,250,360,750,510,
        clickable=false, editable=false, checkable=false, checked=false, scrollable=false,
        focused=false, isPassword=false, isWebView=false)

    private fun screen(id: String, vararg labels: UiItem) =
        ScreenRead(9,"practice",400,334,labels.toList(),false,sparse=false,formattedTree="",
            stateId=id,shellWindowId=11)

    private fun frame(n: Long) = Frame(n, 250*n, ByteArray(64))

    private fun twice(vararg labels: UiItem): Boolean {
        val proof=OfflineMatch.EndSheetProof()
        assertFalse(proof.observe(screen("a",*labels),frame(1),frame(1)))
        return proof.observe(screen("b",*labels),frame(2),frame(2))
    }

    @Test fun acceptsOnlyIndependentObservationsOfExplicitResults() {
        for (msg in listOf("本局已结束","对局结束！","Game over","Match has ended.")) {
            assertTrue(msg,twice(title.copy(label=msg)))
        }
        for (msg in listOf("失败","和棋","胜利","获胜","你输了","Draw","Checkmate","Defeat","Victory","Match over?")) {
            assertFalse(msg,twice(title.copy(label=msg)))
        }
    }

    @Test fun sameFrameSameReadOrBackwardsProducerCannotConfirm() {
        for (next in listOf(frame(2),frame(1),frame(3).copy(atMs=frame(2).atMs))) {
            val proof=OfflineMatch.EndSheetProof()
            assertFalse(proof.observe(screen("a",title),frame(2),frame(2)))
            assertFalse(proof.observe(screen("b",title),next,next))
        }
        val proof=OfflineMatch.EndSheetProof()
        assertFalse(proof.observe(screen("a",title),frame(1),frame(2)))
        assertFalse(proof.observe(screen("b",title),frame(2),frame(3)))
        assertFalse(proof.observe(screen("b",title),frame(4),frame(4)))
        assertTrue(proof.observe(screen("c",title.copy(id=5)),frame(5),frame(5)))
    }

    @Test fun networkErrorsRetryHintsAndCredentialPromptsVetoTheWholeSheet() {
        for (warning in listOf("网络异常","连 接 失 败","请重试","Network unavailable",
            "Sign in","Retry","Connection error","请求超时","支付失败","请登录")) {
            val other=title.copy(id=2,label=warning,ny=950,nt=920,nb=980)
            assertFalse(warning,twice(title,other))
            assertFalse(warning,twice(title,other.copy(label="message",hint=warning)))
        }
    }

    @Test fun interactiveTextOverlappingButtonsAndAmbiguousResultsFailClosed() {
        for (button in listOf(title.copy(role="btn"),title.copy(clickable=true),title.copy(editable=true),
            title.copy(role="ocr",clickable=true),title.copy(checkable=true),title.copy(scrollable=true),
            title.copy(enabled=false),title.copy(isPassword=true),title.copy(isWebView=true))) {
            assertFalse(twice(button))
        }
        assertFalse(twice(title,title.copy(id=13,label="Game over")))
        assertFalse(twice(title,title.copy(id=13,label="action",clickable=true)))
    }

    @Test fun interruptionOrLayoutChangeRequiresTwoNewSamples() {
        val b=screen("b",title)
        for (changed in listOf(null,b.copy(translatedRoot=true),b.copy(pkg="other"),b.copy(displayId=88),
            b.copy(shellWindowId=12),b.copy(width=256),screen("b",title.copy(leftPx=123)),
            screen("b",title.copy(label="网络错误")))) {
            val proof=OfflineMatch.EndSheetProof()
            assertFalse(proof.observe(screen("a",title),frame(1),frame(1)))
            assertFalse(proof.observe(changed,frame(2),frame(2)))
            assertFalse(proof.observe(screen("c",title),frame(3),frame(3)))
            assertTrue(proof.observe(screen("d",title),frame(4),frame(4)))
        }
    }

    @Test fun changingOrMissingPixelsCannotBindAResultToItsObservation() {
        for (after in listOf(frame(4).copy(grid=null), frame(4).copy(grid=ByteArray(64){80}),frame(2))) {
            val proof=OfflineMatch.EndSheetProof()
            assertFalse(proof.observe(screen("a",title),frame(1),frame(1)))
            assertFalse(proof.observe(screen("b",title),frame(3),after))
            assertFalse(proof.observe(screen("c",title),frame(5),frame(5)))
        }
    }
}
