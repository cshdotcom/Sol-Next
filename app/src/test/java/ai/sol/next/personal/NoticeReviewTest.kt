package ai.sol.next.personal

import org.junit.Assert.*
import org.junit.Test

class NoticeReviewTest {
    @Test fun explicitDateAndTitleAreOnlySuggestionsUntilUserConfirms() {
        val s=NoticeReview.suggest("【项目例会】改至2027年2月3日 9点30分，请知悉")
        assertEquals("项目例会",s.title)
        assertEquals("2027-02-03 09:30",s.localTime)
        assertFalse(s.cancel)
        assertTrue(NoticeReview.suggest("【项目例会】会议已取消").cancel)
    }
    @Test fun InvalidAndRelativeDatesAreNotSilentlyInvented() {
        assertEquals("",NoticeReview.suggest("【例会】改至2027-02-30 09:30").localTime)
        assertEquals("",NoticeReview.suggest("【例会】改到明天下午").localTime)
        assertFalse(NoticeReview.suggest("【例会】会议未取消").cancel)
        assertEquals("",NoticeReview.suggest("普通消息").title)
    }
}
