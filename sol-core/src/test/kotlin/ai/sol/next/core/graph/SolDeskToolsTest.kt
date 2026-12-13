package ai.sol.next.core.graph
import org.junit.Assert.*
import org.junit.Test
class SolDeskToolsTest {
    @Test fun updatingAnOvernightTaskKeepsItsOriginalTimestampAfterReload() {
        val dir=java.nio.file.Files.createTempDirectory("turn-clock").toFile()
        try {
            val file=java.io.File(dir,"turns.json")
            val store=ai.sol.next.core.chat.SolConversationStore(file)
            val id=store.activeThread().id
            val turn=ai.sol.next.core.chat.SolConversationStore.PersistedTurn(
                id="trip",intentText="明天出发",replyText="",createdAtMs=1_000L)
            store.upsertTurn(id,turn)
            store.upsertTurn(id,turn.copy(replyText="完成",createdAtMs=86_402_000L))
            val saved=ai.sol.next.core.chat.SolConversationStore(file).activeThread().turns.single()
            assertEquals(1_000L,saved.createdAtMs)
            assertEquals("完成",saved.replyText)
        } finally {dir.deleteRecursively()}
    }
    @Test fun exportWithoutCredentialAndControlCharacters() {
        assertNull(SolDeskTools.origin("file:///a"))
        assertNull(SolDeskTools.origin("https://bob:abc@example.org/"))
        val data=SolDeskTools.table("https://example.org/path?a=secret#frag","Test",123,
            listOf(listOf("名称","金额"),listOf("\t=HYPERLINK(\"foo\")","3,001")))
        assertTrue("example.org" in data)
        assertFalse("secret" in data)
        assertFalse("/path" in data)
        assertTrue("'=HYPERLINK" in data && "\"3,001\"" in data)
        assertTrue("1970-01-01" in data)
    }
    @Test fun partialWinsAndDraftIsBounded() {
        val text=SolDeskTools.handoff("test","travel",true,true,"a".repeat(4000))
        assertTrue("部分完成" in text && text.length<2400 && "已核验" !in text)
    }
    @Test fun checkRequirementsSeparately() {
        assertEquals(4,SolDeskTools.readiness(true,false,false,false,false).size)
        assertTrue(SolDeskTools.readiness(false,false,false,true,true).isEmpty())
    }
    @Test fun manualTapScoresActualDistances() {
        val samples=listOf(SolDeskTools.Sample(26f,28f,20f,20f),SolDeskTools.Sample(1f,1f,1f,1f))
        assertTrue("1/2" in SolDeskTools.calibration(samples,9f))
        assertTrue("2/2" in SolDeskTools.calibration(samples,10f))
    }
}
