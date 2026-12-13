package ai.sol.next.personal

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class SolDutyDeskTest {
    private val target=SolDutyDesk.Target("app.messaging","user0","exact-key","客户会话","工作号")
    @Test fun scriptPreviewWorksWithoutAnyNotificationOrAccount() {
        val rules=SolDutyDesk.parseRules("营业时间 => 工作日九点至六点\n地址 => 请查看店铺详情中的地址")
        val preview=SolDutyDesk.preview(rules,"请问营业时间")
        assertEquals("工作日九点至六点",preview.draft)
        assertEquals("draft",preview.status)
        assertEquals("营业时间",preview.matchedKeyword)
    }
    @Test fun ambiguousRulesAndSensitiveMessagesNeverProduceAutoReplyTemplates() {
        val rules=SolDutyDesk.parseRules("你好 => 你好，很高兴为您服务\n帮助 => 请告诉我具体问题")
        assertNull(SolDutyDesk.preview(rules,"你好，需要帮助").draft)
        for(text in listOf("帮我退款","请转账","验证码123456","refund please"))
            assertEquals("human",SolDutyDesk.preview(rules,text).status)
        assertNull(SolDutyDesk.preview(listOf(SolDutyDesk.Rule("你好","请发送密码")), "你好").draft)
    }
    @Test fun automaticRepliesRequireExactTargetTimeAndReviewedTemplateSource() {
        val now=System.currentTimeMillis()
        val c=SolDutyDesk.Config(true,target,listOf(SolDutyDesk.Rule("你好","您好")),now+60000)
        assertTrue(SolDutyDesk.automaticAllowed(c,target,"template","draft",now))
        assertFalse(SolDutyDesk.automaticAllowed(c,target,"model","draft",now))
        assertFalse(SolDutyDesk.automaticAllowed(c,target,"template","sent_unverified",now))
        assertFalse(SolDutyDesk.automaticAllowed(c.copy(enabled=false),target,"template","draft",now))
        assertFalse(SolDutyDesk.automaticAllowed(c.copy(autoUntilMs=now),target,"template","draft",now))
        for(other in listOf(target.copy(pkg="another"),target.copy(userKey="work-profile"),
            target.copy(notificationKey="other-key"),target.copy(conversation="相似会话"),target.copy(account="私人号")))
            assertFalse(SolDutyDesk.automaticAllowed(c,other,"template","draft",now))
        assertFalse(SolDutyDesk.Config().enabled)
        assertEquals(0L,SolDutyDesk.Config().autoUntilMs)
    }
    @Test fun overnightWindowUsesLocalTimeAndDoesNotExtendOutsideTheWindow() {
        val zone=ZoneId.of("Asia/Shanghai")
        val c=SolDutyDesk.Config(startMinute=22*60,endMinute=6*60)
        assertTrue(SolDutyDesk.withinWindow(c,Instant.parse("2026-12-12T15:00:00Z").toEpochMilli(),zone))
        assertTrue(SolDutyDesk.withinWindow(c,Instant.parse("2026-12-12T21:00:00Z").toEpochMilli(),zone))
        assertFalse(SolDutyDesk.withinWindow(c,Instant.parse("2026-12-13T02:00:00Z").toEpochMilli(),zone))
    }
    @Test fun invalidScriptIsRejectedWithoutPartiallyDroppingLines() {
        assertTrue(runCatching {SolDutyDesk.parseRules("你好 => 您好\ninvalid")}.isFailure)
        assertTrue(runCatching {SolDutyDesk.parseRules("你好 => ")}.isFailure)
    }

    @Test fun ownReplyEchoIsNotTreatedAsANewCustomerMessage() {
        assertTrue(SolDutyDesk.looksLikeOwnReply("您好","您好"))
        assertTrue(SolDutyDesk.looksLikeOwnReply("你：您好","您好"))
        assertTrue(SolDutyDesk.looksLikeOwnReply("You: 您好","您好"))
        assertFalse(SolDutyDesk.looksLikeOwnReply("客户：您好","您好"))
        assertFalse(SolDutyDesk.looksLikeOwnReply("您好，请问营业时间","您好"))
    }
}
