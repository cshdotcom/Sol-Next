package ai.sol.next.canvas.orbit

import org.junit.Assert.*
import org.junit.Test

class LongTextPagesTest {
    @Test fun pagesPreserveEveryCharacterAndParagraph() {
        val original=("任务内容\n"+"甲".repeat(1900)+"🙂\n").repeat(120)
        val pages=LongTextPages(original)
        assertEquals(original,(0 until pages.count).joinToString(""){pages.page(it)})
        for(i in 0 until pages.count) {
            val page=pages.page(i)
            assertTrue(page.length<=1601)
            assertTrue(page.count {it=='\n'}<=64)
            assertFalse(Character.isLowSurrogate(page.first()))
            assertFalse(Character.isHighSurrogate(page.last()))
        }
    }
    @Test fun newlineOnlyMessagesCannotCreateAnUnboundedParagraph() {
        val original="\n".repeat(40_000)
        val pages=LongTextPages(original)
        assertEquals(625,pages.count)
        assertEquals(original,(0 until pages.count).joinToString(""){pages.page(it)})
        assertEquals(64,pages.page(0).length)
    }
    @Test fun previewNeverSplitsAnEmojiOrChangesSource() {
        val original="甲".repeat(1199)+"🙂"+"乙".repeat(3000)
        assertEquals("甲".repeat(1199),LongTextPages.preview(original))
        assertTrue(original.contains("🙂"))
        val edge="x".repeat(1599)+"🙂z"
        val pages=LongTextPages(edge)
        assertEquals("x".repeat(1599)+"🙂",pages.page(0))
        assertEquals("z",pages.page(1))
    }
    @Test fun ordinaryMessagesStayWholeAndEmptyTextNeedsNoPage() {
        val normal="去地图查南京南站到夫子庙的路线"
        assertEquals(normal,LongTextPages.preview(normal))
        assertEquals(normal,LongTextPages(normal).page(0))
        assertEquals(0,LongTextPages("").count)
        assertEquals("",LongTextPages.preview(""))
    }
}
