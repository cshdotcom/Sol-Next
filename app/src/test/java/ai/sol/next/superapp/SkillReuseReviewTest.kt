package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Test

class SkillReuseReviewTest {
    @Test fun namedParametersAreDistinctAndLiteral() {
        val source="Find {{ 商品 }} in ${'$'}{app}, then {{ 商品 }}"
        assertEquals(listOf("商品","app"),SkillReuseReview.parameters(source))
        assertEquals("Find "+"$"+"5\\item in JD, then "+"$"+"5\\item",SkillReuseReview.render(source,mapOf("商品" to "${'$'}5\\item","app" to "JD")))
    }
    @Test fun missingAndNestedParametersRemainUnresolved() {
        assertEquals("{{target}}",SkillReuseReview.render("{{target}}",mapOf("target" to "")))
        assertEquals(listOf("second"),SkillReuseReview.parameters(SkillReuseReview.render("{{first}}",mapOf("first" to "{{second}}"))))
        assertTrue(SkillReuseReview.parameters("{\"amount\": 12}").isEmpty())
    }
    @Test fun duplicateLabelsDoNotPickAnApp() {
        val apps=listOf(SkillReuseReview.Installed("Maps","app.maps"),SkillReuseReview.Installed("Maps","app.work.maps"))
        assertEquals(2,SkillReuseReview.matches("Maps",apps).size)
        assertEquals("app.maps",SkillReuseReview.matches("app.maps",apps).single().pkg)
        assertTrue(SkillReuseReview.matches("Map",apps).isEmpty())
    }
    @Test fun packageDuplicatesAreOneTargetAndRequestsKeepOrder() {
        val app=SkillReuseReview.Installed("地图","app.maps")
        assertEquals(1,SkillReuseReview.matches("地图",listOf(app,app)).size)
        assertEquals(listOf("地图","app.shop"),SkillReuseReview.requests("地图，app.shop,地图"))
    }
}
