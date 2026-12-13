package ai.sol.next.personal

import ai.sol.next.personal.AssistantFollowUps.Candidate
import ai.sol.next.personal.AssistantFollowUps.STALE_MS
import ai.sol.next.personal.AssistantFollowUps.Store
import java.io.File
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantFollowUpsTest {
    @get:Rule val tmp=TemporaryFolder()
    private val file get()=File(tmp.root,"follow.enc")
    private var account="alice"
    private fun store(owner:String="alice")=Store(file,owner) { account }
    private fun new()=store().save(null,"售后团队","等待报价单",5_000L,1_000L)
    private fun event()=SolDutyDesk.Event("source1",SolDutyDesk.Target("shop.app","profile0","key1","售后团队","店铺"),
        preview="报价单已备好",draft="这是拟给对方的答复",status="draft",at=2500L)

    @Test fun waitingAndDeadlineAreIndependentAndClosedItemsDisappearFromAttention() {
        val first=new()
        assertFalse(first.overdue(4_999))
        assertTrue(first.overdue(5_000))
        assertFalse(first.stale(999 + STALE_MS))
        assertTrue(first.stale(1_000 + STALE_MS))
        val reviewed=store().record(first,Candidate("还需核对",2_000),2_000)
        assertTrue(reviewed.overdue(8_000))
        assertFalse(reviewed.stale(1_000 + STALE_MS))
        assertFalse(reviewed.closed)
        val stats=AssistantFollowUps.totals(store().list(),8_000L)
        assertEquals(AssistantFollowUps.Totals(1,1,0,1,0), stats)
        val closed=store().close(reviewed,9_000,true)
        assertFalse(closed.overdue(9_001))
        assertEquals(AssistantFollowUps.Totals(0,0,0,0,1),AssistantFollowUps.totals(store().list(),9_001))
    }

    @Test fun manualConfirmationAndTheExactCandidateAreRequired() {
        val db=store()
        val first=new()
        assertTrue(runCatching { db.close(first,3000,true) }.isFailure)
        val old=db.record(first,Candidate("旧答复",2500),2500)
        assertTrue(runCatching { db.close(old,3000,false) }.isFailure)
        val current=db.record(old,Candidate("新答复",3500),3500)
        assertTrue(runCatching { db.close(old,4000,true) }.exceptionOrNull() is AssistantFollowUps.Stale)
        assertTrue(runCatching { db.delete(old) }.exceptionOrNull() is AssistantFollowUps.Stale)
        assertEquals(current,store().list().single())
        val closed=db.close(current,4000,true)
        assertTrue(runCatching { db.record(closed,Candidate("误改",5000),5000) }.isFailure)
        val reopened=db.reopen(closed,5000)
        assertFalse(reopened.closed)
        assertNull(reopened.candidate)
        assertEquals(5000L,reopened.waitingSince)
        db.delete(reopened)
        assertTrue(store().list().isEmpty())
    }

    @Test fun rejectingAnUnrelatedReplyDoesNotArtificiallyResetTheClock() {
        val db=store()
        val first=new()
        val result=db.reject(db.record(first,Candidate("无关",2_000),2_000))
        assertTrue(result.stale(STALE_MS+1_000))
        assertEquals(first.waitingSince,result.waitingSince)
        assertNull(result.candidate)
    }

    @Test fun changeDeadlinePreservesCandidateButChangingRecipientOrSubjectClearsIt() {
        val db=store()
        val first=db.record(new(),Candidate("已备好",2_000),2_000)
        val later=db.save(first,first.who,first.subject,9_000,4_000)
        assertEquals(first.candidate,later.candidate)
        assertEquals(first.createdAt,later.createdAt)
        assertEquals(1_000L,later.waitingSince)
        val moved=db.save(later,"采购",later.subject,9_000,6_000)
        assertEquals(6_000L,moved.waitingSince)
        assertNull(moved.candidate)
        val second=db.record(moved,Candidate("收到",7_000),7_000)
        val revised=db.save(second,"采购","等待交期",0,8_000)
        assertNull(revised.candidate)
        assertFalse(revised.overdue(1_000_000))
        assertEquals(8_000L,revised.waitingSince)
    }

    @Test fun incomingCandidatesAreSpecificFreshAndNeverTheOutgoingDraft() {
        val row=new()
        val event=event()
        val first=checkNotNull(AssistantFollowUps.fromEvent(row,event,3000))
        assertEquals(event.preview,first.text)
        assertFalse(event.draft in first.toString())
        assertNull(AssistantFollowUps.fromEvent(row,event.copy(status="human"),3000))
        assertNull(AssistantFollowUps.fromEvent(row,event.copy(at=999),3000))
        assertNull(AssistantFollowUps.fromEvent(row,event.copy(at=3001),3000))
        assertNull(AssistantFollowUps.fromEvent(row,event.copy(target=event.target.copy(conversation="售后团队二")),3000))
        assertTrue(store().list().single().candidate==null)
        val differentProfile=AssistantFollowUps.fromEvent(row,event.copy(target=event.target.copy(userKey="profile1")),3000)
        assertNotEquals(first.eventKey,differentProfile?.eventKey)
        val second=store().save(null,row.who,"另一个问题",0L,2000L)
        store().record(row,first,3000)
        assertTrue(runCatching { store().record(second,first,3000) }.exceptionOrNull() is AssistantFollowUps.Duplicate)
        assertNull(store().list().single { it.id==second.id }.candidate)
    }

    @Test fun encryptedRecordsSurviveReloadAndCannotBeReadOrChangedAcrossAccounts() {
        val db=store()
        val item=db.record(new(),Candidate("蓝色文件",2_000),2_000)
        val encrypted=file.readBytes()
        for(text in listOf(item.who,item.subject,"蓝色文件")) assertFalse(text in encrypted.decodeToString())
        assertEquals(item,store().list().single())
        account="bob"
        assertTrue(runCatching { db.list() }.isFailure)
        assertTrue(runCatching { db.delete(item) }.isFailure)
        assertTrue(runCatching { store("bob").list() }.isFailure)
        assertArrayEquals(encrypted,file.readBytes())
        account="alice"
        file.writeBytes(encrypted.copyOf(8))
        assertTrue(runCatching { new() }.isFailure)
        assertEquals(8L,file.length())
    }

    @Test fun rejectsBadOrSensitiveEditsWithoutOverwritingTheCurrentItem() {
        val db=store()
        val old=new()
        for(value in listOf("","密码 123456","验证码 987654","13800001234","пароль: abc","a".repeat(601))) {
            assertTrue(runCatching { db.save(old,"小陈",value,0L,1000L) }.isFailure)
            assertTrue(runCatching { db.record(old,Candidate(value,2000),2000) }.isFailure)
        }
        assertEquals(old,db.list().single())
    }

    @Test fun strictLocalDeadlineRejectsNonexistentAndAmbiguousTimes() {
        val zone=ZoneId.of("America/New_York")
        assertNull(AssistantFollowUps.due("2027-03-14 02:30",zone))
        assertNull(AssistantFollowUps.due("2027-11-07 01:30",zone))
        assertNull(AssistantFollowUps.due("2027-02-29 12:00",zone))
        val text="2028-02-29 12:20"
        assertEquals(text,AssistantFollowUps.date(checkNotNull(AssistantFollowUps.due(text,zone)),zone))
        assertEquals(0L,AssistantFollowUps.due("",zone))
    }

    @Test fun existingWaitCanBeBackdatedButNeverIntoTheFutureOrByEditingAnExistingCandidate() {
        val db=store()
        val now=STALE_MS+1000L
        val row=db.save(null,"出纳","确认收件",0L,now,1_000L)
        assertTrue(row.stale(now))
        assertEquals(now,row.createdAt)
        assertTrue(runCatching { db.save(null,"出纳","确认收件",0L,now,now+1) }.isFailure)
        assertTrue(runCatching { db.save(row,"出纳","确认收件",0L,now,2500L) }.isFailure)
        assertEquals(row,db.list().single())
    }
}
