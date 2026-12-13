package ai.sol.next.assist

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class AssistCatalogTest {
    @Test fun seventeenUniqueToolsAreAddressableInAllSupportedLabelSets(){
        assertEquals(17,AssistCatalog.all.size)
        assertEquals(17,AssistCatalog.byId.size)
        for(item in AssistCatalog.all)for(code in listOf("zh-CN","zh-Hant","ru","en")){
            val alias=item.title.inLanguage(code)
            assertEquals(alias,item.id,AssistCatalog.match(alias)?.id)
            assertEquals(item.id,AssistCatalog.match("/"+item.id)?.id)
        }
    }
    @Test fun exactEntryNamesNeverHijackOrdinaryRequests() {
        assertEquals(AssistCatalog.Request("write","不改变合同金额"),AssistCatalog.match("帮我打开写作助手：不改变合同金额"))
        assertEquals("brief",AssistCatalog.match("Now Brief")?.id)
        assertEquals("assist",AssistCatalog.match("打开个人助理")?.id)
        assertNull(AssistCatalog.match("会议助手能做什么"))
        assertNull(AssistCatalog.match("请查这家店的营业时间"))
        assertNull(AssistCatalog.match("别打开剪贴板"))
        assertNull(AssistCatalog.match("通话助手：立即拨打"))
    }
    @Test fun actionableItemsRankBeforeFutureSuggestionsWithoutDuplicates(){
        val normal=BriefLine("calendar","Event",12_000)
        val late=BriefLine("memory","Late",999,urgent=true)
        val follow=BriefLine("followups","Check reply",verify=true)
        val ordered=BriefAgenda.rank(listOf(normal,late,normal,follow),1000,ZoneId.of("Asia/Shanghai"))
        assertEquals(listOf(follow,late,normal),ordered)
        assertEquals("followups",BriefAgenda.suggestion(ordered,22))
        assertEquals("notes",BriefAgenda.suggestion(emptyList(),22))
    }
}
