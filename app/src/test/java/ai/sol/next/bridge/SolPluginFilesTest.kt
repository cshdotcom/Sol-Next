package ai.sol.next.bridge

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolPluginFilesTest {
    @get:Rule val tmp=TemporaryFolder()
    private val spec=SolPluginFiles.Spec("plugins/demo/SKILL.md","b6fc4c620b67d95f953a5c1c1230aaab5db5a1b0",5)
    @Test fun verifiesTheGitHeaderAndExactBlobBytes() {
        val root=tmp.newFolder()
        SolPluginFiles.write(root,spec,"hello".byteInputStream())
        assertTrue(SolPluginFiles.verify(root,spec))
        assertEquals("hello",SolPluginFiles.target(root,spec.path).readText())
        SolPluginFiles.target(root,spec.path).writeText("hellO")
        assertFalse(SolPluginFiles.verify(root,spec))
    }
    @Test fun failedDownloadsNeverPublishAnIncompleteFile() {
        for(bytes in listOf("hell","helloo","hellO")) {
            val root=tmp.newFolder()
            assertThrows(IllegalStateException::class.java) { SolPluginFiles.write(root,spec,bytes.byteInputStream()) }
            assertFalse(SolPluginFiles.target(root,spec.path).exists())
            assertTrue(root.walkTopDown().none { it.name.contains(".part-") })
        }
    }
    @Test fun rejectsEscapesAndDoesNotFollowSymlinksDuringCleanup() {
        val root=tmp.newFolder();val external=tmp.newFolder()
        for(path in listOf("../x","/x","a/../../x","a//x","a\\x","a/./x")) assertThrows(IllegalArgumentException::class.java) { SolPluginFiles.target(root,path) }
        val evidence=File(external,"keep").apply { writeText("untouched") }
        java.nio.file.Files.createSymbolicLink(File(root,"link").toPath(),external.toPath())
        assertThrows(IllegalArgumentException::class.java) { SolPluginFiles.target(root,"link/keep") }
        SolPluginFiles.removeTree(root)
        assertEquals("untouched",evidence.readText())
    }
}
