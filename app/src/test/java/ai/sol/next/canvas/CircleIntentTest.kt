package ai.sol.next.canvas
import org.junit.Assert.*
import org.junit.Test
class CircleIntentTest {
    @Test fun generalObjectLookupsAreDistinctFromDeviceControl() {
        for(text in listOf("把画面中的那个黄色的树搜搜是什么树","查一下图片里左侧的建筑","Identify this object on screen","Найди цветок на фото","即圈即搜","/circle"))
            assertTrue(text,CircleIntent.requested(text,false))
        for(text in listOf("点击画面上的搜索框","打开高德搜索公司","北京明天的天气如何","怎么用即圈即搜","这棵树要浇水","Search for red shoes","截图保存到手机"))
            assertFalse(text,CircleIntent.requested(text,false))
        assertTrue(CircleIntent.requested("这是什么品种",true))
        assertEquals("blue car",CircleIntent.subject("/circle blue car"))
    }
}
