package ai.sol.next.core.graph

import ai.sol.next.core.agent.GameResultProof
import ai.sol.next.core.agent.GameResultProof.Outcome
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class GameResultProofTest {
    @Test fun requireCorroboration() {
        val a=UiSnapshot(1,5,pkg="sample.arcade",ocrSummary="Victory!")
        val b=a.copy(snapshotId=2)
        assertEquals(Outcome.WON,GameResultProof.corroborate(a,b))
        for(other in listOf(a,b.copy(displayId=2),b.copy(pkg="other"),b.copy(ocrSummary="Defeat"),
            b.copy(ocrSummary="Victory\nDefeat"),b.copy(ocrSummary="Victory\n充值"),b.copy(ocrSummary="How to win?"))) {
            assertEquals(Outcome.UNCONFIRMED,GameResultProof.corroborate(a,other))
        }
        assertEquals(Outcome.DRAW,GameResultProof.classify(listOf("平局")))
        assertEquals(Outcome.LOST,GameResultProof.classify(listOf("战斗失败")))
        assertEquals(Outcome.WON,GameResultProof.classify(listOf("Victoire !")))
        assertTrue(GameResultProof.wantsWin("赢得这场游戏",true))
        assertFalse(GameResultProof.wantsWin("查找胜利广场",false))
    }
}
