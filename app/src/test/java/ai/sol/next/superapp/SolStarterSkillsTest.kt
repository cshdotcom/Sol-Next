package ai.sol.next.superapp

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SolStarterSkillsTest {
    private fun starters():List<SolStarterSkills.Entry> {
        val asset=listOf(File("src/main/assets/sol_starter_skills.json"),File("app/src/main/assets/sol_starter_skills.json"))
            .first {it.isFile}
        return SolStarterSkills.parse(asset.readText())
    }
    @Test fun twelveBundledRecipesRemainCompleteSingleGoals() {
        val rows=starters();assertEquals(12,rows.size)
        rows.forEach {row->
            val keys=SkillReuseReview.parameters(row.prompt)
            assertTrue(keys.isNotEmpty())
            val values=keys.associateWith {"value $it"}
            assertTrue(SkillTemplateExecution.ready(row.prompt,values))
            val result=SkillTemplateExecution.steps(row.prompt,values,true).single()
            assertFalse(result.contains('\n'))
            listOf("执行条件","执行步骤","验收","缺项处理","边界").forEach {assertTrue(result.contains(it))}
            SkillReuseReview.render(row.prompt,values).lines().filter(String::isNotBlank).forEach {assertTrue(result.contains(it))}
            assertTrue(row.name("en").isNotBlank());assertTrue(row.name("ru").isNotBlank())
            assertNotEquals(row.title,row.name("en"));assertNotEquals(row.title,row.name("ru"))
        }
    }
    @Test fun multilineValuesDoNotCreateStepsOrAnotherTemplatePass() {
        val template="Read {{value}}\nConditions\nAsk before writing."
        val value="first\n{{nested}}\r\n${'$'}{second}\u2028last ${'$'}5\\raw"
        val values=mapOf("value" to value)
        assertTrue(SkillTemplateExecution.ready(template,values))
        val result=SkillTemplateExecution.steps(template,values,true).single()
        assertTrue(result.contains("{{nested}}"));assertTrue(result.contains("${'$'}{second}"))
        assertTrue(result.contains("${'$'}5\\raw"));assertTrue(result.contains("Ask before writing."))
        assertFalse(result.any {it=='\n'||it=='\r'||it=='\u2028'})
    }
    @Test fun recordedStepsRetainBoundariesAndIntentionalRepetition() {
        val steps=SkillTemplateExecution.steps("Inspect {{item}}\nInspect {{item}}",mapOf("item" to "A\nB"),false)
        assertEquals(listOf("Inspect A；B","Inspect A；B"),steps)
    }
    @Test fun blankParametersStillBlockReviewAndRevisionRemainsReusable() {
        val template="Read {{object}}\nVerify {{check}}"
        assertFalse(SkillTemplateExecution.ready(template,mapOf("object" to "test","check" to " ")))
        val saved=SkillTemplateExecution.steps(template,emptyMap(),true).single()
        assertEquals(listOf("object","check"),SkillReuseReview.parameters(saved))
    }
    @Test fun invalidCatalogDoesNotSilentlyExposeBrokenEntries() {
        try {SolStarterSkills.parse("{\"items\":[{}]}");fail("Expected invalid catalog rejection")}
        catch(expected:IllegalArgumentException) { /* Missing fields are rejected. */ }
        catch(expected:NoSuchElementException) { /* Missing fields are rejected. */ }
    }
}
