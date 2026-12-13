package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class LocalTeachingTest {
    @Test fun recordedNaturalStepsRequireReviewAndPreserveIntendedRepetition() {
        val draft=LocalTeaching.parse("skill","owner","教你一个流程：核对\n1. 打开应用读取页面\n2. 打开应用读取页面")!!
        assertEquals(2,draft.instructions.size)
        assertThrows(IllegalArgumentException::class.java) { LocalTeaching.instantiate(draft,"owner","run") }
        val confirmed=LocalTeaching.confirm(draft,"owner",LocalTeaching.digest(draft))
        val run=LocalTeaching.instantiate(confirmed,"owner","run")
        assertEquals(2,run.steps.map { it.definition.id }.distinct().size)
        assertEquals(listOf("skill/0"),run.steps[1].definition.dependsOn)
        assertEquals(run.steps[0].definition.instruction,run.steps[1].definition.instruction)
    }
    @Test fun editsInvalidateOldConfirmationAndPublicationFailureDoesNotBreakLocalReuse() {
        val draft=TaughtSkill("skill","owner","test",listOf("读取页面"))
        val digest=LocalTeaching.digest(draft)
        val confirmed=LocalTeaching.confirm(draft,"owner",digest)
        val edited=LocalTeaching.record(confirmed,"核对结果")
        assertThrows(IllegalArgumentException::class.java) { LocalTeaching.confirm(edited,"owner",digest) }
        assertThrows(IllegalArgumentException::class.java) { LocalTeaching.instantiate(confirmed,"other","run") }
        val failed=LocalTeaching.publicationFailed(confirmed,"network unavailable")
        assertEquals("failed",failed.publicationState)
        assertEquals("run2",LocalTeaching.instantiate(failed,"owner","run2").id)
    }
}
