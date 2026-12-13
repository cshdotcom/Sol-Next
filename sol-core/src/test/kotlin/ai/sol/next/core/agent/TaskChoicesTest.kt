package ai.sol.next.core.agent
import org.junit.Assert.*
import org.junit.Test

class TaskChoicesTest {
    private val options=listOf("列表","表格")
    @Test fun decisionsAreOnlyDraftFormatting(){
        val choices=TaskChoices()
        assertEquals("表格",choices.choose("输出格式？",options,false,"整理结果")?.selection)
        assertEquals("列表",choices.choose("输出格式？",options,false,"用列表整理")?.selection)
        assertNull(choices.choose("输出格式？",options,false,"先问我"))
        assertNull(choices.choose("确认发送格式？",options,false,"整理结果"))
        assertNull(choices.choose("输出格式？",listOf("表格","发布"),false,"整理结果"))
        assertNull(choices.choose("输出格式？",options,true,"整理结果"))
        assertNull(choices.choose("是否付款",options,false,"整理结果"))
        assertNull(choices.choose("出发城市？",listOf("巴黎","罗马"),false,"查航班"))
    }
    @Test fun priorExplicitChoiceMustMatchQuestionScopeAndOptions(){
        val choices=TaskChoices()
        val cities=listOf("巴黎","罗马")
        choices.retain("出发城市？",cities,"巴黎",false)
        assertEquals("巴黎",choices.choose("出发城市？",cities,false,"")?.selection)
        assertNull(choices.choose("目的城市？",cities,false,""))
        assertNull(choices.choose("出发城市？",cities.reversed(),false,""))
        assertNull(TaskChoices().choose("出发城市？",cities,false,""))
        choices.invalidate()
        assertNull(choices.choose("出发城市？",cities,false,""))
    }
    @Test fun freeTextAndManualRepliesAreNeverReplayed(){
        val choices=TaskChoices()
        val city=listOf("上海","南京")
        for(manual in listOf(false,true))choices.retain("出发城市？",city,"上海ABC",manual)
        choices.retain("出发城市？",city,"南京",true)
        assertNull(choices.choose("出发城市？",city,false,""))
    }
}
