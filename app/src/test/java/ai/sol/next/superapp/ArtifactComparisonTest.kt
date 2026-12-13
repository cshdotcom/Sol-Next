package ai.sol.next.superapp

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactComparisonTest {
    @get:Rule val temp=TemporaryFolder()
    private val root by lazy {temp.newFolder("files")}
    private val dir by lazy {temp.newFolder("history")}
    private val history by lazy {ArtifactHistory(root,dir)}
    private fun version(name:String,text:String,store:ArtifactHistory=history):String {
        val file=File(root,name).apply {writeText(text)}
        return store.save(name,file,"docs","text/plain","private note").id
    }
    @Test fun alignsInsertedLinesAndReportsBothCoordinates() {
        val a=version("a.md","title\nalpha\nbeta\nend")
        val b=version("a.md","title\nnew\nalpha\nB\nend")
        val result=history.compare(a,b)
        assertEquals(ArtifactComparison.Mode.TEXT,result.mode)
        assertEquals(2,result.total)
        assertEquals(ArtifactComparison.Edit(null,2,null,null,"new"),result.edits.first())
        assertEquals(ArtifactComparison.Edit(3,4,null,"beta","B"),result.edits.last())
        assertEquals(ArtifactComparison.Edit(2,null,null,"new",null),history.compare(b,a).edits.first())
        assertThrows(IllegalArgumentException::class.java){history.compare(a,a)}
    }
    @Test fun csvRespectsQuotedCellsBlankRowsAndMultilineRecords() {
        val a=version("a.csv","\uFEFFid,info,cost\r\n\r\nA,\"one,\ntwo\",10\r\n")
        val b=version("a.csv","id,info,cost\n\nA,\"one,\ntwo\",15\n")
        val result=history.compare(a,b)
        assertEquals(ArtifactComparison.Mode.CSV,result.mode)
        assertEquals(ArtifactComparison.Edit(3,3,3,"10","15"),result.edits.single())
        val c=version("a.csv","id,info,cost\nA,\"unterminated")
        assertEquals(ArtifactComparison.Mode.INVALID,history.compare(a,c).mode)
    }
    @Test fun exportsLocationsWithoutValuesOrSourceNamesAndNeverOverwrites() {
        val a=version("confidential.txt","sensitive-a")
        val b=version("confidential.txt","sensitive-b")
        val result=history.compare(a,b)
        for(language in listOf("zh","en","ru")) {
            val text=history.exportComparison(result,language){true}.readText()
            assertFalse(listOf("sensitive","confidential","private note").any(text::contains))
            assertTrue(a in text && b in text && result.a.sha256 in text && result.edits.first().location() in text)
        }
        assertEquals(3,File(root,"docs").listFiles()!!.size)
        assertEquals("sensitive-b",File(root,"confidential.txt").readText())
        var allowed=true
        assertThrows(IllegalStateException::class.java){history.exportComparison(result,"en"){allowed.also {allowed=false}}}
        assertEquals(3,File(root,"docs").listFiles()!!.size)
    }
    @Test fun legacyAndAccountArchivesAreSeparateAndBinaryRestoreIsACopy() {
        val user=history.forAccount("alice")
        val other=history.forAccount("bob")
        val legacy=version("doc.bin","legacy")
        val a=version("doc.bin","first",user)
        val b=version("doc.bin","new",user)
        assertTrue(other.list().isEmpty())
        assertEquals(listOf(legacy),history.list().map {it.id})
        assertEquals(2,history.forAccount("alice").list().size)
        assertThrows(java.io.IOException::class.java){other.compare(a,b)}
        val diff=user.compare(a,b)
        assertEquals(ArtifactComparison.Mode.BINARY,diff.mode)
        assertEquals(5L,diff.a.size)
        assertNotEquals(diff.a.sha256,diff.b.sha256)
        val copy=user.restoreCopy(a){true}
        assertEquals("first",copy.readText())
        assertNotEquals(copy,user.restoreCopy(a){true})
        assertEquals("new",File(root,"doc.bin").readText())
        assertThrows(IllegalStateException::class.java){user.restoreCopy(a){false}}
    }
    @Test fun tamperingStopsCompareRestoreAndExport() {
        val a=version("a.txt","first");val b=version("a.txt","other")
        val result=history.compare(a,b)
        File(dir,"$a.bin").writeText("WRONG")
        assertThrows(IllegalStateException::class.java){history.compare(a,b)}
        assertThrows(IllegalStateException::class.java){history.exportComparison(result,"en"){true}}
        assertThrows(IllegalStateException::class.java){history.restoreCopy(a){true}}
    }
    @Test fun boundsWorkAndReportsTruncation() {
        val a=version("a.txt","repeat\n".repeat(1200));val b=version("a.txt","other\n".repeat(1200))
        val diff=history.compare(a,b)
        assertTrue(diff.positional)
        assertEquals(1200,diff.total)
        assertEquals(250,diff.edits.size)
        assertTrue("250" in diff.summary("en"))
        assertEquals(ArtifactComparison.Mode.LARGE,history.compare(a,version("a.txt","x".repeat(524289))).mode)
        assertEquals(ArtifactComparison.Mode.SAME,history.compare(a,version("a.txt","repeat\n".repeat(1200))).mode)
    }
}
