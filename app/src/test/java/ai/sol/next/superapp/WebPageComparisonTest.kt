package ai.sol.next.superapp
import org.junit.Assert.*
import org.junit.Test
class WebPageComparisonTest {
    private fun page(text:String)=WebPageComparison.Page("https://example.test","Page",0,text)
    @Test fun differencesAndUniqueSameUnitNumbers() {
        val r=WebPageComparison.compare(page("Same\nPrice: 10 USD\nA"),page("Same\nPrice: 12 USD\nB"))
        assertEquals(listOf("Same"),r.common);assertEquals(2,r.onlyA.size);assertTrue(r.numbers.single().contains("Δ 2"))
    }
    @Test fun ambiguousFieldsAndDifferentUnitsAreNotCompared() {
        assertTrue(WebPageComparison.compare(page("Price: 10 USD\nPrice: 15 USD"),page("Price: 12 USD")).numbers.isEmpty())
        assertTrue(WebPageComparison.compare(page("Price: 10 USD"),page("Price: 12 EUR")).numbers.isEmpty())
    }
    @Test fun reportContainsBothSourcesAndTimes() {
        val a=page("A");val b=WebPageComparison.Page("https://second.test","B",1000,"B")
        val report=WebPageComparison.report(a,b,"ru")
        assertTrue(report.contains("https://second.test"));assertTrue(report.contains("1970-01-01T00:00:01Z"));assertTrue(report.contains("Только A"))
    }
    @Test fun multiPageResearchKeepsEverySourceDifferencesAndFailures() {
        val pages=listOf(
            WebPageComparison.Page("https://a.test · #a","A",1000,"Common\nPrice: 10 USD\nStock: Yes"),
            WebPageComparison.Page("https://b.test · #b","B",2000,"Common\nPrice: 12 USD\nStock: No"),
            WebPageComparison.Page("https://c.test · #c","C",3000,"Common\nPrice: 11 USD\nStock: Yes"))
        val failed=WebPageComparison.Failure("https://failed.test","Failed",4000,"capture_unverified")
        val report=WebPageComparison.researchReport(WebPageComparison.Research(pages,listOf(failed)),"en")
        assertTrue(report.contains("Captured 3; unavailable 1"));assertTrue(report.contains("P3: 11 USD"))
        assertTrue(report.contains("Δ 2"));assertTrue(report.contains("capture_unverified"))
        (pages.map {it.source}+failed.source).forEach {assertTrue(report.contains(it))}
        assertTrue(report.contains("1970-01-01T00:00:04Z"))
    }
    @Test fun singlePageDoesNotClaimCrossPageComparison() {
        val report=WebPageComparison.researchReport(WebPageComparison.Research(listOf(page("one")),emptyList()),"ru")
        assertTrue(report.contains("Меньше двух"));assertTrue(report.contains("one"))
    }
    @Test fun multiPageAmbiguousFieldsDoNotBecomeStructuredComparisons() {
        val a=page("Price: 10 USD\nPrice: 20 USD")
        val b=page("Price: 30 USD")
        val report=WebPageComparison.researchReport(WebPageComparison.Research(listOf(a,b),emptyList()),"en")
        assertFalse(report.contains("Price · P1:"));assertFalse(report.contains("Δ"))
    }
    @Test fun failedOnlyResearchKeepsUnfinishedEvidence() {
        val failure=WebPageComparison.Failure("https://a.test","A",0,"capture_unverified")
        val report=WebPageComparison.researchReport(WebPageComparison.Research(emptyList(),listOf(failure)),"zh")
        assertTrue(report.contains("已采集 0 页；未采集 1 页"));assertTrue(report.contains("未完成项"))
    }

}
