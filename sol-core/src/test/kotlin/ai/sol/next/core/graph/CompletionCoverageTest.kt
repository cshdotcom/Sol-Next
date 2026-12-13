package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class CompletionCoverageTest {
    private val goal="请逐项完成\n1. 归档蓝色样本\n2. 校准仪器甲\n3. 整理物料乙"
    private val items=CompletionCoverage.items(goal)
    private fun receipt(index:Int)=CompletionCoverage.Receipt("runA",items[index].key,"result/$index","observed $index",true)

    @Test fun oneSuccessfulSubtaskCannotCompleteAnUnfamiliarThreeItemWorkflow() {
        val partial=CompletionCoverage.evaluate(goal,"runA",listOf(receipt(0)))
        assertTrue(partial.applicable)
        assertFalse(partial.complete)
        assertEquals(listOf(2,3),partial.missing.map { it.number })
        assertTrue(partial.blocker()!!.contains("1/3"))
        val all=CompletionCoverage.evaluate(goal,"runA",items.indices.map(::receipt))
        assertTrue(all.complete)
        assertNull(all.blocker())
    }

    @Test fun copiedChecklistAndDispatchAcknowledgementsDoNotCreateExecutionEvidence() {
        for(kind in listOf(CompletionCoverage.EvidenceKind.MODEL_CLAIM,CompletionCoverage.EvidenceKind.DISPATCH_ACKNOWLEDGEMENT)) {
            val claims=items.indices.map { receipt(it).copy(observedResult=goal,kind=kind) }
            assertEquals(3,CompletionCoverage.evaluate(goal,"runA",claims).missing.size)
        }
        val invalid=listOf(receipt(0).copy(verified=false),receipt(1).copy(evidenceId=""),receipt(2).copy(observedResult=""))
        assertEquals(3,CompletionCoverage.evaluate(goal,"runA",invalid).missing.size)
    }

    @Test fun oldRunsRevisedRequirementsAndDuplicateReceiptsCannotInflateCoverage() {
        assertEquals(0,CompletionCoverage.evaluate(goal,"runB",items.indices.map(::receipt)).covered)
        assertEquals(1,CompletionCoverage.evaluate(goal,"runA",List(10) { receipt(0) }).covered)
        val revised=goal.replace("仪器甲","仪器丙")
        val result=CompletionCoverage.evaluate(revised,"runA",items.indices.map(::receipt))
        assertEquals(listOf(2),result.missing.map { it.number })
        assertFalse(CompletionCoverage.evaluate(goal,"",items.indices.map(::receipt)).complete)
    }

    @Test fun unnumberedRequestsQaDataAndNonconsecutiveListsAreUnaffected() {
        for(g in listOf("打开任意应用完成一个复杂任务","价格 1.25 元，2.50 元", "1.25 元\n2.50 元", "1. 核对项目\n3. 核对另一个", "1. first\n1. nested")) {
            assertFalse(g,CompletionCoverage.evaluate(g,"runA",emptyList()).applicable)
        }
        assertFalse(CompletionCoverage.evaluate(goal,"runA",emptyList(),executionTask=false).applicable)
    }

    @Test fun numberedSyntaxKeepsContinuationTextAndDoesNotDropTheFifthItem() {
        val chinese="1、第一件；2、第二件；3、第三件；4、第四件；5、第五件"
        assertEquals(5,CompletionCoverage.items(chinese).size)
        val bracket="[1] collect alpha\n   keep the original units\n[2] examine beta"
        assertEquals(2,CompletionCoverage.items(bracket).size)
        assertTrue(CompletionCoverage.items(bracket).first().description.contains("original units"))
        assertEquals(2,CompletionCoverage.items("(1) task alpha\n(2) task beta").size)
        assertEquals(2,CompletionCoverage.items("（1）处理甲\n（2）处理乙").size)
        assertEquals(2,CompletionCoverage.items("1) prepare alpha\n2) retain beta").size)
    }

    @Test fun longNumberedListsAreNeverSilentlyTruncatedAtAnOrdinalBoundary() {
        val long=(1..1001).joinToString("\n") { "$it. task-$it" }
        val parsed=CompletionCoverage.items(long)
        assertEquals(1001,parsed.size)
        assertEquals(1000,parsed[999].number)
        assertEquals("task-1001",parsed.last().description)
    }
}
