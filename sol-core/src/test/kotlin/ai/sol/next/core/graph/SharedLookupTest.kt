package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class SharedLookupTest {
    @Test fun missingProductStillPreservesBothAppsForOneSharedQuestion() {
        val p=SharedLookup.parse("去京东和淘宝上询价")!!
        assertEquals("",p.subject)
        assertEquals(listOf("打开京东询价","打开淘宝询价"),p.tasks())
        assertEquals(listOf("打开京东询价5090","打开淘宝询价5090"),p.tasks("5090"))
    }
    @Test fun sharedPriceQueriesRetainModelBudgetAndSourceOrder() {
        val p=SharedLookup.parse("去京东和淘宝上询价5090")!!
        assertEquals(listOf("打开京东询价5090","打开淘宝询价5090"),p.tasks())
        assertEquals(listOf("打开淘宝询价5090","打开京东询价5090"),SharedLookup.parse("查淘宝和京东上5090多少钱")!!.tasks())
        val rich=SharedLookup.parse("请在京东、淘宝和拼多多上查询RTX 5090 32GB，预算20000元，然后汇总")!!
        assertEquals(3,rich.apps.size)
        assertEquals("RTX 5090 32GB，预算20000元",rich.subject)
        assertTrue(rich.tasks().all { "RTX 5090 32GB，预算20000元" in it })
    }
    @Test fun writesExtraActionsAndAliasDuplicatesCannotEnterSharedReads() {
        for(text in listOf("去京东和淘宝询价5090然后下单","去京东和淘宝询价5090联系卖家", "去京东和淘宝询价5090然后发给朋友", "去京东和JD上询价5090", "去淘宝和taobao上搜索耳机", "去京东上询价5090", "去京东和淘宝上支付100元", "查淘宝和京东上5090多少钱，然后删除订单")) {
            assertNull(text,SharedLookup.parse(text))
        }
    }
    @Test fun optionalSummaryDoesNotBecomeTheProductOrDiscardItsConstraints() {
        assertEquals("5090",SharedLookup.parse("去京东和淘宝上询价5090，然后汇总")!!.subject)
        assertEquals("",SharedLookup.parse("去京东和淘宝上询价，然后汇总")!!.subject)
        assertNull(SharedLookup.parse("去京东和淘宝上询价5090，然后汇总发送给小王"))
    }
    @Test(timeout=3000) fun pastedWhitespaceWithoutSummaryDoesNotBacktrack() {
        val spaces=" ".repeat(1800)
        assertNull(SharedLookup.parse("帮我"+spaces+"整理记录"))
        assertNull(SharedLookup.parse("查"+spaces+"商品名"))
        assertEquals("5090",SharedLookup.parse("帮我"+spaces+"京东和淘宝上搜索5090")!!.subject)
    }
    @Test(timeout=3000) fun longSummaryWhitespaceIsRemovedWithoutChangingTheQuery() {
        val p=SharedLookup.parse("去京东和淘宝上查询5090，"+" ".repeat(1750)+"然后汇总")!!
        assertEquals(listOf("京东","淘宝"),p.apps)
        assertEquals("5090",p.subject)
        val body="配置参数".repeat(400)
        assertEquals(body,SharedLookup.parse("去京东和淘宝上搜索"+body+"，最后整理结果")!!.subject)
    }
    @Test(timeout=3000) fun repeatedPolitePrefixUsesConstantCallStack() {
        val text="请".repeat(1500)+"去京东和淘宝上询价5090"
        var result:SharedLookup?=null
        var failure:Throwable?=null
        val thread=Thread(null,Runnable {
            try {result=SharedLookup.parse(text)}catch(t:Throwable){failure=t}
        },"shared-lookup-small-stack",256L*1024)
        thread.start();thread.join()
        failure?.let{throw AssertionError("Pasted prefixes exhausted the parser stack",it)}
        assertEquals("5090",result!!.subject)
        assertEquals(listOf("京东","淘宝"),result!!.apps)
    }
    @Test fun literalSeparatorsAndSummaryKeepExistingReadOnlyMeaning() {
        assertEquals(listOf("京东","淘宝"),SharedLookup.parse("在京东App and 淘宝App上查找显示器，最后汇总结果")!!.apps)
        assertEquals("RTX 5090",SharedLookup.parse("查京东和淘宝上 RTX 5090 价格是多少？")!!.subject)
        assertNull(SharedLookup.parse("去京东和淘宝上查询5090，然后发送汇总"))
    }
}
