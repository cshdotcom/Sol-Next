// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolSkillArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val md = "---\nname: demo-kit\ndescription: Testing\n---\nCheck references."
    private fun unpack(vararg files: Pair<String,String>): File {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            files.forEach { (name, text) ->
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return SolSkillArchive.unpack(bytes.toByteArray().inputStream(),temp.newFolder())
    }
    @Test fun preservesResourcesAndScripts() {
        val folder = unpack("demo/SKILL.md" to md, "demo/scripts/check.sh" to "echo ok", "demo/references/test.md" to "example")
        assertEquals("demo-kit",SolSkillArchive.name(File(folder,"SKILL.md").readText()))
        assertEquals("echo ok",File(folder,"scripts/check.sh").readText())
        assertEquals("example",File(folder,"references/test.md").readText())
    }
    @Test fun rejectsTraversalAndAmbiguousBundles() {
        for (bad in listOf("../outside", "/file", "demo/../../outside", "demo\\bad","other/SKILL.md"))
            assertTrue(runCatching { unpack("demo/SKILL.md" to md, bad to md) }.isFailure)
        assertFalse(File(temp.root,"outside").exists())
    }
    @Test fun rejectsOversizedMarkdownAndFakeHeader() {
        assertTrue(runCatching { unpack("SKILL.md" to "a".repeat(1024*1024+1)) }.isFailure)
        assertTrue(runCatching { SolSkillArchive.name("---\ndescription: test\n---\nname: fake") }.isFailure)
    }
}
