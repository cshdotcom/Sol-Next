package ai.sol.next.personal

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolRoutineRecoveryTest {
    @get:Rule val tmp=TemporaryFolder()
    private fun goal(id: String="r",prompt: String="读取电量") =
        SolRoutine(id,"长期任务",prompt,9,0,mode=SolRoutine.MODE_GOAL,targetDays=3650)
    private fun store(file: File)=SolRoutineStore(file,cipherAlias="recovery-test")

    @Test fun durableOwnerStopsDuplicateDispatchAndStaleCompletion() {
        val file=File(tmp.root,"lease")
        var s=store(file)
        s.upsert(goal())
        val a=s.beginAttempt("r","process-a",1000)!!
        assertNull(s.beginAttempt("r","process-a",1001))
        s=store(file)
        assertNull(s.beginAttempt("r","process-a",1002))
        val b=s.beginAttempt("r","process-b",1003)!!
        assertNotEquals(a.attemptId,b.attemptId)
        assertNull(s.markRan("r","old completion",1004,attemptId=a.attemptId))
        assertNull(s.recordTransientFailure("r","old failure",1004,attemptId=a.attemptId))
        assertEquals(0,s.getById("r")!!.completedRuns)
        assertEquals(1,s.markRan("r","verified",1005,attemptId=b.attemptId)!!.completedRuns)
        assertNull(s.markRan("r","duplicate",1006,attemptId=b.attemptId))
        assertEquals(1,store(file).getById("r")!!.completedRuns)
    }

    @Test fun interruptedSideEffectRequiresReadbackBeforeAnotherAttempt() {
        val file=File(tmp.root,"side-effect")
        val s=store(file)
        assertTrue(s.upsert(goal(prompt="每天发送天气提醒")) is SolRoutineStore.UpsertResult.Saved)
        val first=s.beginAttempt("r","old",1000)!!
        val restarted=store(file)
        assertNull(restarted.beginAttempt("r","new",2000))
        assertFalse(restarted.getById("r")!!.enabled)
        assertEquals(first.attemptId,restarted.getById("r")!!.attemptId)
        restarted.toggle("r",true)
        assertNotNull(restarted.beginAttempt("r","new",2001))
    }

    @Test fun lateCompletionCannotCreditDisabledOrChangedTask() {
        val s=store(File(tmp.root,"change"))
        s.upsert(goal())
        val a=s.beginAttempt("r","process",1000)!!
        s.toggle("r",false)
        assertNull(s.markRan("r","late",1001,attemptId=a.attemptId))
        s.toggle("r",true)
        val b=s.beginAttempt("r","process",1002)!!
        s.upsert(s.getById("r")!!.copy(prompt="读取存储"))
        assertNull(s.markRan("r","wrong goal",1003,attemptId=b.attemptId))
    }

    @Test fun submissionFailureAfterDispatchKeepsTheWriteUncertain() {
        val file=File(tmp.root,"dispatch-exception")
        val s=store(file)
        s.upsert(goal(prompt="发送天气提醒"))
        val write=s.beginAttempt("r","process",1000)!!
        assertNull(SolRoutineReceiver.recordSubmissionFailure(s,write,"network timeout",true))
        assertEquals(write.attemptId,store(file).getById("r")!!.attemptId)
        assertEquals(0,store(file).getById("r")!!.completedRuns)
        assertNull(s.beginAttempt("r","process",2000))

        s.upsert(goal("read"))
        val read=s.beginAttempt("read","process",1000)!!
        assertNotNull(SolRoutineReceiver.recordSubmissionFailure(s,read,"network timeout",true))
        assertEquals("",s.getById("read")!!.attemptId)
        assertNotNull(s.beginAttempt("read","process",2000))

        s.upsert(goal("rejected",prompt="发送天气提醒"))
        val unsubmitted=s.beginAttempt("rejected","process",1000)!!
        assertNotNull(SolRoutineReceiver.recordSubmissionFailure(s,unsubmitted,"服务暂时不可用",false))
        assertEquals("",s.getById("rejected")!!.attemptId)
        assertNull(SolRoutineReceiver.recordSubmissionFailure(s,unsubmitted,"late exception",false))
    }

    @Test fun futureRetryPreventsWatchdogAndDuplicateAlarmDispatch() {
        val s=store(File(tmp.root,"future"))
        val r=goal().copy(lastSuccessMs=1000,nextTriggerAtMs=99_000_000,intervalMinutes=15)
        s.upsert(r)
        assertFalse(SolRoutineScheduler.isMissed(r,98_000_000))
        assertNull(s.beginAttempt("r","owner",98_000_000))
        assertNotNull(s.beginAttempt("r","owner",99_000_000))
    }

    @Test fun intervalCadenceSurvivesThreeYearsOfDelayedDelivery() {
        val period=60*60_000L
        var target=1_800_000_000_000L
        val original=target
        repeat(365*3*24) { i ->
            val r=goal().copy(intervalMinutes=60,nextTriggerAtMs=target)
            // Operating system delays vary each time. They cannot move the cadence.
            target=SolRoutineScheduler.computeRoutineTriggerAtMs(r,target+(i%19)*1000,false)
            assertEquals(original+(i+1)*period,target)
        }
        val overdue=goal().copy(nextTriggerAtMs=1000)
        assertEquals(61_000L,SolRoutineScheduler.computeRoutineTriggerAtMs(overdue,60_000,true))
    }

    @Test fun calendarScheduleHandlesZoneChangeAndDstWithoutHourDrift() {
        val now=Instant.parse("2028-03-12T08:00:00Z").toEpochMilli()
        val ny=TimeZone.getTimeZone("America/New_York")
        val next=SolRoutineScheduler.computeNextTriggerAtMs(2,30,now,ny)
        assertEquals("2028-03-13T06:30:00Z",Instant.ofEpochMilli(next).toString())
        val future=goal().copy(nextTriggerAtMs=now+86_400_000, scheduleZoneId="Asia/Shanghai")
        assertEquals(SolRoutineScheduler.computeNextTriggerAtMs(9,0,now,ny),
            SolRoutineScheduler.computeRoutineTriggerAtMs(future,now,true,ny))
    }

    @Test fun accountingDaysStayInTheOriginalZoneAcrossDeviceTravel() {
        val originalZone=TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val file=File(tmp.root,"travel")
            val s=store(file)
            s.upsert(goal())
            s.markRan("r","first",Instant.parse("2028-01-01T16:01:00Z").toEpochMilli())
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
            val resumed=store(file)
            resumed.markRan("r","later",Instant.parse("2028-01-02T12:00:00Z").toEpochMilli())
            assertEquals(1,resumed.getById("r")!!.completedDays)
            resumed.markRan("r","next day",Instant.parse("2028-01-02T16:01:00Z").toEpochMilli())
            assertEquals(2,resumed.getById("r")!!.completedDays)
        } finally { TimeZone.setDefault(originalZone) }
    }

    @Test fun upgradeDoesNotConvertHundredsOfRunsIntoHundredsOfDays() {
        val file=File(tmp.root,"old")
        val old="""[{"id":"r","title":"目标","prompt":"读取电量","hour":9,"minute":0,
          "enabled":true,"mode":"goal","completedRuns":500,"lastRunMs":1800000000000}]"""
        file.writeBytes(SolLocalCipher("recovery-test").encrypt(old.toByteArray()))
        val r=store(file).getById("r")!!
        assertEquals(500,r.completedRuns)
        assertEquals(1,r.completedDays)
        assertEquals(ZoneId.systemDefault().id,r.accountingZoneId)
    }
}
