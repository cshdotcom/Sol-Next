package ai.sol.next.personal

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantMemoryTest {
    @get:Rule val tmp=TemporaryFolder()
    private fun store(file:File,owner:String="alice")=AssistantMemory.Store(file,owner,"memory-test")
    @Test fun expirationPhysicallyPurgesContentAndNeverReturnsItToContext() {
        val file=File(tmp.root,"expiry.enc");val s=store(file)
        val entry=s.add("出差预算300元","工作","memory",1000,expiresAt=2000)
        assertTrue(entry.id in s.recall("工作",1999))
        assertEquals("",s.recall("工作",2000))
        val decoded=SolLocalCipher("memory-test").decrypt(file.readBytes()).decodeToString()
        assertFalse("出差预算" in decoded)
        assertTrue(store(file).list(3000).isEmpty())
    }
    @Test fun accountMismatchCannotReadUpdateDeleteOrAdoptAnotherOwnersRecords() {
        val file=File(tmp.root,"account.enc");val s=store(file)
        val e=s.add("只吃清淡食物","生活","memory",1000)
        val before=file.readBytes()
        for(action in listOf<()->Unit>(
            {store(file,"bob").list(1001)},
            {store(file,"bob").remove(e.id,1001)},
            {store(file,"bob").update(e.id,1001){it.copy(text="新内容")}},
            {store(file,"bob").add("新偏好","通用","memory",1001)})) {
            assertTrue(runCatching(action).isFailure)
            assertArrayEquals(before,file.readBytes())
        }
    }
    @Test fun correctionKeepsIdScopeAndExpiryAndRecallNeverCrossesScopes() {
        val s=store(File(tmp.root,"edit.enc"))
        val e=s.add("住宿预算300元","工作出行","memory",1000,expiresAt=5000)
        assertEquals("",s.recall("生活",2000))
        val msg=AssistantMemory.execute("纠正记忆：${e.id}；住宿预算500元",s,2000)
        assertTrue("已处理" in msg)
        val changed=s.list(2000).single()
        assertEquals(e.id,changed.id);assertEquals(5000L,changed.expiresAt);assertEquals("工作出行",changed.scope)
        assertEquals(2,changed.revision)
        assertTrue("500元" in s.recall("工作出行",2000))
        AssistantMemory.execute("撤回记忆：${e.id}",s,2001)
        assertEquals("",s.recall("工作出行",2002))
    }
    @Test fun reminderCanBePostponedCompletedOrCancelledWithoutExecutingTheText() {
        val s=store(File(tmp.root,"reminder.enc"))
        AssistantMemory.execute("30分钟后提醒我提交报销",s,1000)
        val e=s.list(1000).single()
        assertEquals(1801000L,e.dueAt)
        AssistantMemory.execute("延后提醒：${e.id}；1小时",s,2000)
        assertEquals(3602000L,s.list(2000).single().dueAt)
        assertFalse(s.list(2000).single().done)
        AssistantMemory.execute("完成提醒：${e.id}",s,2001)
        assertTrue(s.list(2001).single().done)
        assertFalse(e.id in AssistantMemory.execute("查看提醒",s,2001))
        AssistantMemory.execute("取消提醒：${e.id}",s,2002)
        assertTrue(s.list(2002).isEmpty())
    }
    @Test fun temporaryLanguageStoresBoundedExpiryAndDefaultsAreExplicit() {
        val s=store(File(tmp.root,"parse.enc"))
        AssistantMemory.execute("记住工作出行记忆7天：住宿预算300元",s,1000)
        assertEquals("工作出行",s.list(1000).single().scope)
        assertEquals(1000+7*86400000L,s.list(1000).single().expiresAt)
        assertFalse(AssistantMemory.matches("记住我的偏好：喜欢靠窗"))
        assertTrue(AssistantMemory.matches("临时记住2小时：会议在东楼"))
        assertFalse(AssistantMemory.matches("30分钟后提醒我提交报销，然后付款"))
        assertTrue(AssistantMemory.matches("添加待办：整理资料"))
    }
    @Test fun secretAndOversizedMemoriesCannotBeWritten() {
        val s=store(File(tmp.root,"secrets.enc"))
        for(text in listOf("密码是 abc123","验证码 123456","sk-" + "abcdefghijklmnopqrstuvwxyz12345","长".repeat(501))) {
            assertTrue(runCatching {s.add(text,"通用","memory",1000)}.isFailure)
        }
        assertTrue(s.list(1000).isEmpty())
    }
    @Test fun simultaneousStoreInstancesPreserveAllUpdates() {
        val file=File(tmp.root,"shared.enc");val a=store(file);val b=store(file)
        val one=a.add("早起","生活","memory",1000)
        b.add("靠窗","工作","memory",1001)
        a.update(one.id,1002){it.copy(text="早睡早起")}
        assertEquals(setOf("早睡早起","靠窗"),store(file).list(1003).map {it.text}.toSet())
    }

    @Test fun reviewedNoticeUpdatesOneItemAndDuplicateDoesNotCreateAnother() {
        val file=File(tmp.root,"notices.enc");val s=store(file)
        val original=s.add("团队会议","工作","reminder",1000,dueAt=2000)
        val untouched=s.add("整理资料","工作","todo",1000)
        val notice="【团队会议】改到2027-01-02 09:30"
        val updated=s.applyNotice(original.id,notice,"团队会议",9999,false,1500)
        assertEquals(original.id,updated.id)
        assertEquals(9999L,updated.dueAt)
        assertEquals(2,updated.revision)
        assertEquals(untouched,s.list(1500).first {it.id==untouched.id})
        val duplicate=store(file).applyNotice(null,notice,"团队会议",9999,false,1501)
        assertEquals(original.id,duplicate.id)
        assertEquals(2,s.list(1501).size)
        val corrected=s.applyNotice(original.id,notice,"团队会议",10000,false,1501)
        assertEquals(10000L,corrected.dueAt)
        assertEquals(3,corrected.revision)
        assertTrue(runCatching { s.applyNotice(untouched.id,notice,"错误目标",10000,false,1501) }.isFailure)
        val cancelled=s.applyNotice(original.id,"【团队会议】会议已取消","团队会议",9999,true,1502)
        assertTrue(cancelled.cancelled)
        assertTrue(cancelled.done)
    }

    @Test fun noticeCannotCancelAnUnknownRecordOrSilentlyCreateOnAnInvalidTarget() {
        val s=store(File(tmp.root,"invalid-notice.enc"))
        assertTrue(runCatching {s.applyNotice("missing","取消会议","会议",0,true,1000)}.isFailure)
        assertTrue(runCatching {s.applyNotice(null,"取消会议","会议",0,true,1000)}.isFailure)
        assertTrue(s.list(1000).isEmpty())
    }
}
