// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolWebWorkspaceTest {
    @get:Rule val temp = TemporaryFolder()
    private val legacy by lazy { temp.newFolder("sol_workbench").canonicalFile }
    private fun home(uid: String) = SolEmbeddedAgentRuntime.webHome(temp.root, uid)
    private fun open(home: File) = SolWebWorkspace.resolve(home, legacy).also {
        SolEmbeddedAgentRuntime.configureWebDesktop(File(home, ".codex"), it)
    }

    @Test fun separateNewAccountsDoNotSeeEachOthersDefaultFilesOrTasks() {
        val a = open(home("a"))
        val file = File(a, ".uploads/test.txt").apply { writeText("private") }
        val b = open(home("b"))
        assertNotEquals(a, b)
        assertNotEquals(legacy, a)
        assertNotEquals(legacy, b)
        assertTrue(File(b, "tasks").isDirectory)
        assertFalse(File(b, ".uploads/test.txt").exists())
        assertEquals(a, SolEmbeddedAgentRuntime.resolveTermuxCwd(b, a.path))
        assertTrue(runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(b, a.path, allowDevicePath = false) }.isFailure)
        assertEquals(a, open(home("a")))
        assertEquals("private", file.readText())
    }

    @Test fun singlePreviouslyConfiguredUserKeepsTheirFilesEvenIfAnotherUserSignsInFirst() {
        val prior = home("old")
        SolEmbeddedAgentRuntime.configureWebDesktop(File(prior, ".codex"), legacy)
        File(legacy, "notes.txt").writeText("original")
        val other = open(home("new"))
        assertNotEquals(legacy, other)
        assertFalse(File(other, "notes.txt").exists())
        assertEquals(legacy, open(prior))
        assertEquals("original", File(open(prior), "notes.txt").readText())
    }

    @Test fun ambiguousUpgradeDoesNotAssignTheDeviceDirectoryOrDiscardUserPreferences() {
        val oldA = home("a")
        val oldB = home("b")
        val untouched = File(legacy, "shared.txt").apply { writeText("history") }
        for(p in listOf(oldA, oldB)) {
            val config = File(p, ".codex/config.toml")
            SolEmbeddedAgentRuntime.configureWebDesktop(config.parentFile!!, legacy)
            config.appendText("custom = \"$legacy\"\n")
            File(p, ".codex/.codex-global-state.json").writeText(
                """{"active-workspace-roots":["$legacy"],"electron-saved-workspace-roots":["$legacy","other"],"electron-workspace-root-labels":{"$legacy":"手机工作区"},"local-projects":{"mine":{"rootPaths":["$legacy"]}},"custom":"$legacy"}""",
            )
        }
        val a = open(oldA)
        val b = open(oldB)
        assertNotEquals(a, b)
        assertNotEquals(legacy, a)
        assertNotEquals(legacy, b)
        assertEquals("history", untouched.readText())
        val prefs = File(oldA, ".codex/config.toml").readText()
        assertTrue(prefs.contains("projectlessWorkspaceRoot = \"$a/tasks\""))
        assertTrue(prefs.contains("custom = \"$legacy\""))
        val state = File(oldA, ".codex/.codex-global-state.json").readText()
        assertTrue(state.contains(""""active-workspace-roots":["$a"]"""))
        assertTrue(state.contains(""""rootPaths":["$a"]"""))
        assertTrue(state.contains(""""custom":"$legacy""""))
        assertTrue(state.contains("\"other\""))
        assertEquals(a, open(oldA))
    }

    @Test fun rejectsLinkedWorkspaceAndUploadDirectory() {
        val owner = home("a")
        val root = open(owner)
        val uploads = File(root, ".uploads")
        assertTrue(uploads.delete())
        Files.createSymbolicLink(uploads.toPath(), legacy.toPath())
        try {
            assertTrue(runCatching { open(owner) }.isFailure)
        } finally { Files.delete(uploads.toPath()) }
        val other = home("b")
        val linked = File(other, "sol_workbench").toPath()
        Files.createSymbolicLink(linked,root.toPath())
        try {
            assertTrue(runCatching { open(other) }.isFailure)
        } finally { Files.delete(linked) }
    }
}
