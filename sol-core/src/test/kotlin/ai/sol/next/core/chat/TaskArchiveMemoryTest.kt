package ai.sol.next.core.chat

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

class TaskArchiveMemoryTest {
    private val alice="a".repeat(24)
    private val bob="b".repeat(24)
    private fun file()=Files.createTempDirectory("sol-report-memory").toFile().resolve("archive.json")
    @Test fun completedEvidenceAndSourcesSurviveRestartAndThreadChanges() {
        val f=file();try {
            val store=SolTaskReportStore(f){alice}
            val text="已核对耳机到手价为123元。来源 https://example.com/item。"
            store.upsertReport("r1","old-chat","查询耳机价格",text,verified=true,taskState="verified",ownerKey=alice)
            val reopened=SolTaskReportStore(f){alice}
            val hits=reopened.recallCompleted("还记得上次查的耳机价格吗","new-chat")
            assertEquals(listOf("r1"),hits.map {it.id})
            assertEquals(text,hits.single().reportText)
            assertEquals(listOf("https://example.com/item"),hits.single().sources)
            assertTrue(reopened.buildRecallContext("上次耳机价格结果","new-chat").contains("已核验完成"))
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun everyReadAndMutationUsesTheCurrentAccountScope() {
        val f=file();try {
            var who=alice;val store=SolTaskReportStore(f){who}
            store.upsertReport("same-id","same-thread","Alice task","Alice private result",taskState="verified",ownerKey=alice)
            who=bob;store.refreshOwner()
            assertTrue(store.reports.value.isEmpty());assertNull(store.getById("same-id"))
            assertTrue(store.allReports().isEmpty());assertTrue(store.search("private").isEmpty())
            assertFalse(store.deleteById("same-id"));assertNull(store.updateReport("same-id","edit","replace"))
            assertNull(store.upsertReport("late","same-thread","late","Alice late result",taskState="verified",ownerKey=alice))
            store.upsertReport("same-id","same-thread","Bob task","Bob private result",taskState="verified",ownerKey=bob)
            assertEquals("Bob private result",store.getById("same-id")!!.reportText)
            who=alice;store.refreshOwner();assertEquals("Alice private result",store.getById("same-id")!!.reportText)
            assertFalse(store.buildCompactIndexForPrompt("same-thread").contains("Bob"))
            who=bob;store.deleteForThread("same-thread")
            assertEquals("Alice private result",SolTaskReportStore(f){alice}.getById("same-id")!!.reportText)
            assertTrue(SolTaskReportStore(f){bob}.allReports().isEmpty())
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun anUnavailableAccountNeverExposesLegacyOrOtherAccountReports() {
        val f=file();try {
            SolTaskReportStore(f).upsertReport("old","thread","Old result","Legacy body")
            val locked=SolTaskReportStore(f){""}
            assertTrue(locked.allReports().isEmpty())
            assertNull(locked.upsertReport("new","thread","new","body"))
            assertEquals(1,SolTaskReportStore(f).allReports().size)
        }finally{f.parentFile.deleteRecursively()}
    }
    private fun legacyJson(count:Int=1,owner:String="")=buildJsonObject {
        put("version",1)
        put("reports",buildJsonArray {repeat(count){i->add(buildJsonObject {
            put("id","legacy-$i");put("threadId",if(i==0)"selected" else "other")
            put("roundIndex",i+1);put("title","历史耳机报告$i");put("reportText","完整旧结果 $i https://example.com/$i")
            put("createdAtMs",1000L+i);put("verified",true);if(owner.isNotEmpty())put("ownerKey",owner)
        })}})
    }.toString()
    @Test fun legacyOwnershipIsExplicitThreadScopedAndPreservesOriginalBytes() {
        val f=file();try {
            val original=legacyJson(2);f.writeText(original)
            val a=SolTaskReportStore(f){alice}
            assertTrue(a.allReports().isEmpty());assertEquals(1,a.legacyCount("selected"))
            assertEquals(0,a.claimLegacy("selected",bob));assertEquals(original,f.readText())
            assertEquals(1,a.claimLegacy("selected",alice))
            assertEquals(original,java.io.File(f.parentFile,"archive.json.legacy-original").readText())
            assertEquals("完整旧结果 0 https://example.com/0",a.getById("legacy-0")!!.reportText)
            assertFalse(a.getById("legacy-0")!!.verified)
            assertEquals("unverified",a.getById("legacy-0")!!.taskState)
            assertEquals(1,a.legacyCount("other"));assertEquals(0,a.claimLegacy("selected",alice))
            val b=SolTaskReportStore(f){bob}
            assertNull(b.getById("legacy-0"));assertEquals(0,b.claimLegacy("selected",bob))
            assertEquals(1,b.claimLegacy("other",bob));assertNull(SolTaskReportStore(f){alice}.getById("legacy-1"))
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun oldRecordsAreNoLongerDroppedAtThreeHundredEntries() {
        val f=file();try {
            f.writeText(legacyJson(302,alice))
            val s=SolTaskReportStore(f){alice}
            assertEquals(302,s.allReports().size);assertNotNull(s.getById("legacy-0"))
            s.upsertReport("new","new","新结果","另一份完整结果",taskState="verified",ownerKey=alice)
            assertEquals(303,SolTaskReportStore(f){alice}.allReports().size)
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun nonTasksAreExcludedAndTerminalOutcomesKeepTheirOwnState() {
        val f=file();try {
            val s=SolTaskReportStore(f){alice}
            for(state in listOf("running","chat","recall"))assertNull(s.upsertReport(state,"t","任务","本轮文本",taskState=state,ownerKey=alice))
            for(state in listOf("verified","partial","failed","stopped","unverified"))s.upsertReport(state,"t","耳机任务",state+" 耳机结果",verified=true,taskState=state,ownerKey=alice)
            assertEquals(5,s.allReports().size)
            assertEquals(listOf("verified"),s.allReports().filter {it.verified}.map {it.id})
            val context=s.buildRecallContext("之前耳机任务结果","t")
            for(label in listOf("已核验完成","部分完成","执行失败","已停止","结果待核验"))assertTrue(label,context.contains(label))
            assertTrue(context.contains("不要重复执行"))
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun yesterdayAndSpecificProductNumbersDoNotReturnDifferentPrices() {
        val f=file();try {
            val zone=ZoneId.systemDefault();val today=LocalDate.of(2026,12,13).atStartOfDay(zone).toInstant().toEpochMilli()
            val s=SolTaskReportStore(f){alice}
            s.upsertReport("yesterday","t1","RTX 5090 价格","昨天RTX 5090结果100元",createdAtMs=today-3600_000,taskState="verified",ownerKey=alice)
            s.upsertReport("different","t1","RTX 4090 价格","昨天RTX 4090结果50元",createdAtMs=today-3600_000,taskState="verified",ownerKey=alice)
            s.upsertReport("today","t2","RTX 5090 价格","今天RTX 5090结果120元",createdAtMs=today+1000,taskState="verified",ownerKey=alice)
            assertEquals(listOf("yesterday"),s.recallCompleted("昨天RTX 5090价格是多少","new",nowMs=today+3_600_000).map {it.id})
            assertNull(s.tryBuildDirectRecallReply("上次的报告重新执行一次","new"))
            assertFalse(SolTaskReportStore.isDirectReportRecallIntent("昨天比赛结果是什么"))
        }finally{f.parentFile.deleteRecursively()}
    }
    @Test fun backfillDoesNotTurnRunningChatOrStoppedWorkIntoVerifiedSuccess() {
        val f=file();try {
            val s=SolTaskReportStore(f){alice}
            val turns=listOf("running","chat","recall","verified","partial","failed","stopped","unverified").map {state->
                SolConversationStore.PersistedTurn(id=state,intentText="耳机任务",replyText="本轮有一份足够完整的结果用于持久化检查",taskState=state,ownerKey=alice)
            }+SolConversationStore.PersistedTurn(id="other",intentText="other",replyText="other account private reply",taskState="verified",ownerKey=bob)
            val threads=listOf(SolConversationStore.ConversationThread(id="t",title="test",turns=turns,updatedAtMs=1))
            assertEquals(5,s.backfillFromConversations(threads))
            assertEquals(0,s.backfillFromConversations(threads))
            assertNull(s.getById("other"));assertNull(s.getById("chat"))
            assertFalse(s.getById("stopped")!!.verified);assertEquals("stopped",s.getById("stopped")!!.taskState)
        }finally{f.parentFile.deleteRecursively()}
    }
}
