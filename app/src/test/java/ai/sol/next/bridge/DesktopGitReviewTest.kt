package ai.sol.next.bridge

import org.junit.Assert.*
import org.junit.Test

class DesktopGitReviewTest {
    private val patch = """
        diff --git a/src/a file.kt b/src/a file.kt
        index 1111111..2222222 100644
        --- a/src/a file.kt
        +++ b/src/a file.kt
        @@ -4,2 +4,3 @@ do-not-include @@
         same
        -gone
        +new
        +another
        @@ -20 +21 @@
        ---removed
        +++added
        diff --git a/b.kt b/b.kt
        deleted file mode 100644
        --- a/b.kt
        +++ /dev/null
        @@ -1 +0,0 @@
        -obsolete
    """.trimIndent()

    @Test fun pathsHunkStatisticsAndLineNumbersComeFromActualDiff() {
        val report = DesktopGitReview.parse(patch)
        assertEquals(listOf("src/a file.kt","b.kt"),report.files.map { it.path })
        assertEquals(listOf(0),report.filter("A FILE"))
        assertEquals(3,report.added)
        assertEquals(3,report.removed)
        assertTrue(report.exact)
        val first = report.files[0].hunks[0]
        assertEquals(listOf(4,5,null,null),first.rows.map { it.old })
        assertEquals(listOf(4,null,5,6),first.rows.map { it.new })
        assertEquals(2,report.files[0].hunks.size)
        assertEquals("D",report.files.last().status)
    }

    @Test fun statusAndCompressedStatDoNotInventLineCounts() {
        val s=DesktopGitReview.parse("【Git 状态】\n## main\n M a.kt\n?? b.kt\nR  old -> c.kt\n【变更统计】\n a.kt | 58 ++++---\n【最近提交】\nM not-a-file")
        assertEquals(listOf("a.kt","b.kt","c.kt"),s.files.map{it.path})
        assertEquals(listOf(1),s.filter("??"))
        assertNull(s.files.first().added)
        assertFalse(s.exact)
    }

    @Test fun binaryAddDeleteAndIncompleteRepliesHaveHonestCounts() {
        val stat=DesktopGitReview.parse("5\t3\tsrc/main.kt\n-\t-\tphoto.jpg")
        assertEquals(5,stat.added)
        assertEquals(3,stat.removed)
        assertFalse(stat.exact)
        val add=DesktopGitReview.parse("--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1,2 @@\n+one\n+two")
        assertEquals("A",add.files.single().status)
        assertEquals(2,add.added)
        val partial=DesktopGitReview.parse("--- a/test\n+++ b/test\n@@ -2,5 +2,4 @@\n-only")
        assertTrue(partial.clipped)
        assertFalse(partial.exact)
        assertTrue(DesktopGitReview.parse("(工作区干净，无变更)").files.isEmpty())
    }

    @Test fun generatedDraftOmitsPatchInstructionsAndPreservesUserInput() {
        val f=DesktopGitReview.parse(patch).files.first()
        for (lang in listOf("en","ru-RU","zh-CN")) {
            val draft=DesktopGitReview.brief(f,0,lang)
            assertTrue(draft.contains("src/a file.kt"))
            assertTrue(draft.contains("-4,2 +4,3"))
            assertTrue(draft.contains("(+2 / -1)"))
            assertFalse(draft.contains("do-not-include"))
            assertFalse(draft.contains("another"))
            assertFalse(draft.contains("-20 +21"))
            val appended=DesktopGitReview.append("first request",draft)
            assertEquals("first request\n\n"+draft,appended)
            assertEquals(appended,DesktopGitReview.append(appended,draft))
        }
    }

    @Test fun changingAccountMachineOrDirectoryInvalidatesReview() {
        val target=DesktopReviewTarget("a","host","/src")
        assertTrue(target.matches(target.copy()))
        assertFalse(target.matches(target.copy(account="b")))
        assertFalse(target.matches(target.copy(machine="other")))
        assertFalse(target.matches(target.copy(workspace="/elsewhere")))
        assertFalse(DesktopReviewTarget(null,"host","").matches(DesktopReviewTarget(null,"host","")))
    }
}
