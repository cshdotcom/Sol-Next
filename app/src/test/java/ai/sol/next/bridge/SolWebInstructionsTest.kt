// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.rules.TemporaryFolder

class SolWebInstructionsTest {
    @get:Rule val temp = TemporaryFolder()

    private val instruction = SolWebInstructions.PARALLEL_AGENTS_INSTRUCTION

    private val v2 = "始终主动寻找方法，在有益的情况下最多并行启动 128 个子代理，以更快地完成任务，无需等待明确请求，也不牺牲质量。"
    private val v1 = v2.replace(" 128 ", "128")

    private fun markInstalled(file: File, version: Int) {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes(file.name))
            .take(8).joinToString("") { "%02x".format(it) }
        File(file.parentFile, ".solnext-global-instructions-v$version-$hash").writeText("installed\n")
    }

    @Test fun upgrades1116RuleInPlaceOnceInActiveOverrideWithMixedLineEndings() {
        assertEquals("发散思维，不要偷懒，始终主动寻找方法，在有益的情况下最多并行启动 128 个子代理，以更快地完成任务，无需等待明确请求，也不牺牲质量。", instruction)
        val account = temp.newFolder("upgrade").canonicalFile
        val home = File(account, "other/codex").apply { mkdirs() }
        val env = mapOf("CODEX_HOME" to home.path)
        val file = File(home, "AGENTS.override.md")
        val regular = File(home, "AGENTS.md").apply { writeText("regular") }
        val before = "\uFEFF私有规则 🦋\n\r\n"
        val after = "\r\nanother rule\nno trailing newline"
        file.writeText(before + v2 + after)
        markInstalled(file, 2)

        assertTrue(SolWebInstructions.install(env, account))
        assertArrayEquals(bytes(before + instruction + after), file.readBytes())
        assertEquals("regular", regular.readText())
        assertFalse(SolWebInstructions.install(env, account))
        file.writeText(v2)
        assertFalse(SolWebInstructions.install(env, account))
        assertEquals(v2, file.readText())
    }

    @Test fun upgradeDirectlyFromV1ReplacesOnlyTheUnmodifiedRule() {
        val account = temp.newFolder("upgrade-v1").canonicalFile
        val home = File(account, ".codex").apply { mkdirs() }
        val file = File(home, "AGENTS.md").apply { writeText("base\n$v1") }
        markInstalled(file, 1)
        assertTrue(SolWebInstructions.install(emptyMap(), account))
        assertEquals("base\n$instruction", file.readText())
        assertFalse(SolWebInstructions.install(emptyMap(), account))
    }

    @Test fun upgradePreservesEditsAndRemovalsIncludingAnOlderRuleLeftBy1116() {
        val cases = listOf(
            1 to "my own rules", 2 to "", 2 to "only if asked: $v2", 2 to "$v2 我另有要求。",
            2 to v2.replace("128", "4"), 2 to "$v2\n$v2", 2 to v1, 2 to instruction,
        )
        cases.forEachIndexed { index, (version, original) ->
            val account = temp.newFolder("removed-$index").canonicalFile
            val home = File(account, ".codex").apply { mkdirs() }
            val file = File(home, "AGENTS.md").apply { writeText(original) }
            markInstalled(file, version)
            if (original == v1) markInstalled(file, 1)
            repeat(2) { assertFalse(SolWebInstructions.install(emptyMap(), account)) }
            assertEquals(original, file.readText())
            file.writeText(v2)
            assertFalse(SolWebInstructions.install(emptyMap(), account))
            assertEquals(v2, file.readText())
        }
    }

    @Test fun upgradeNeverRecreatesADeleted1116File() {
        val account = temp.newFolder("deleted").canonicalFile
        val home = File(account, ".codex").apply { mkdirs() }
        val file = File(home, "AGENTS.md")
        markInstalled(file, 2)
        repeat(2) { assertFalse(SolWebInstructions.install(emptyMap(), account)) }
        assertFalse(file.exists())
    }

    private fun bytes(text: String) = text.toByteArray(StandardCharsets.UTF_8)
    private fun count(text: String, token: String): Int =
        Regex(Regex.escape(token)).findAll(text).count()

    @Test fun usesDefaultCodexHomeAndPreservesOriginalBytesAndCrLf() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, ".codex").apply { mkdirs() }
        val file = File(codex, "AGENTS.md")
        val original = bytes("# account rules\r\nkeep exact bytes\r\n")
        file.writeBytes(original)

        assertTrue(SolWebInstructions.install(mapOf("HOME" to account.path), account))
        val installed = file.readBytes()
        assertTrue(installed.copyOfRange(0, original.size).contentEquals(original))
        assertEquals(1, count(String(installed, StandardCharsets.UTF_8), instruction))
        assertTrue(String(installed, StandardCharsets.UTF_8).endsWith(instruction + "\r\n"))
        assertFalse(SolWebInstructions.install(mapOf("HOME" to account.path), account))
        assertArrayEquals(installed, file.readBytes())
    }

    @Test fun firstInstallCreatesRegularGlobalFileAndRemembersTheCompletedWrite() {
        val account = temp.newFolder("empty-account").canonicalFile
        val codex = File(account, "custom/codex").apply { mkdirs() }
        val override = File(codex, "AGENTS.override.md").apply { writeBytes(byteArrayOf()) }
        val regular = File(codex, "AGENTS.md")
        val env = mapOf("CODEX_HOME" to codex.path)

        assertTrue(SolWebInstructions.install(env, account))
        assertTrue(regular.isFile)
        assertEquals(1, count(regular.readText(), instruction))
        assertArrayEquals(byteArrayOf(), override.readBytes())
        assertTrue(File(codex, ".solnext-global-instructions.lock").isFile)
        assertEquals(1, codex.listFiles().orEmpty().count { it.name.startsWith(".solnext-global-instructions-v3-") })
        assertFalse(SolWebInstructions.install(env, account))
        assertEquals(1, count(regular.readText(), instruction))
    }

    @Test fun racingCreationAndSimultaneousFirstLaunchNeverReplaceAnExistingFile() {
        val account = temp.newFolder("first-use").canonicalFile
        val env = mapOf("HOME" to account.path)
        val workers = Executors.newFixedThreadPool(4)
        try {
            assertEquals(1, workers.invokeAll((1..6).map {
                Callable { SolWebInstructions.install(env, account) }
            }).count { it.get() })
        } finally {
            workers.shutdownNow()
        }
        val file = File(account, ".codex/AGENTS.md")
        assertEquals(instruction + "\n", file.readText())
        file.writeText("user rules")
        assertTrue(runCatching {
            SolWebInstructions.createNewInstructions(file.toPath(), bytes(instruction))
        }.exceptionOrNull() is java.nio.file.FileAlreadyExistsException)
        assertEquals("user rules", file.readText())
        assertTrue(file.delete())
        assertFalse(SolWebInstructions.install(env, account))
        assertFalse(file.exists())
    }

    @Test fun appendsToFirstNonEmptyOverrideAndLeavesOtherGlobalFileUntouched() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, "custom/codex").apply { mkdirs() }
        val override = File(codex, "AGENTS.override.md").apply { writeText("override guidance") }
        val regular = File(codex, "AGENTS.md").apply { writeText("regular guidance\n") }
        val overrideOriginal = override.readBytes()
        val regularOriginal = regular.readBytes()

        assertTrue(SolWebInstructions.install(mapOf("CODEX_HOME" to codex.path), account))
        assertTrue(override.readBytes().copyOfRange(0, overrideOriginal.size).contentEquals(overrideOriginal))
        assertEquals("regular guidance\n", regular.readText())
        assertTrue(regular.readBytes().contentEquals(regularOriginal))
        assertEquals(1, count(override.readText(), instruction))
    }

    @Test fun emptyOverrideFallsBackToRegularFileWithoutChangingOverride() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, "chosen-home").apply { mkdirs() }
        val override = File(codex, "AGENTS.override.md").apply { writeBytes(bytes(" \r\n\t")) }
        val originalOverride = override.readBytes()
        val regular = File(codex, "AGENTS.md").apply { writeText("regular") }

        assertTrue(SolWebInstructions.install(mapOf("CODEX_HOME" to codex.path), account))
        assertArrayEquals(originalOverride, override.readBytes())
        assertEquals(1, count(regular.readText(), instruction))
    }

    @Test fun userDeletionIsRememberedAndDoesNotCauseReinstallation() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, ".codex").apply { mkdirs() }
        val file = File(codex, "AGENTS.md").apply { writeText("existing") }
        val env = mapOf("CODEX_HOME" to codex.path)

        assertTrue(SolWebInstructions.install(env, account))
        file.writeText("user edited guidance\n")
        assertFalse(SolWebInstructions.install(env, account))
        assertEquals("user edited guidance\n", file.readText())
    }

    @Test fun rejectsCodexHomeOutsideAccountWithoutCreatingAnythingThere() {
        val account = temp.newFolder("account").canonicalFile
        val otherAccount = temp.newFolder("other-account").canonicalFile
        val custom = File(otherAccount, "custom-codex")

        assertFalse(SolWebInstructions.install(mapOf("CODEX_HOME" to custom.path), account))
        assertFalse(custom.exists())
        assertFalse(File(account, ".codex").exists())
    }

    @Test fun rejectsSymlinkedGlobalInstructionFile() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, ".codex").apply { mkdirs() }
        val external = temp.newFile("external-agents.md").apply { writeText("external") }
        val override = File(codex, "AGENTS.override.md")
        try {
            Files.createSymbolicLink(override.toPath(), external.toPath())
        } catch (_: Exception) {
            assumeTrue("symbolic links are supported", false)
        }

        assertFalse(SolWebInstructions.install(mapOf("CODEX_HOME" to codex.path), account))
        assertEquals("external", external.readText())
        assertFalse(File(codex, "AGENTS.md").exists())
    }

    @Test fun concurrentInstallsAppendOnlyOneInstruction() {
        val account = temp.newFolder("account").canonicalFile
        val codex = File(account, ".codex").apply { mkdirs() }
        val file = File(codex, "AGENTS.md").apply { writeText("concurrent base\n") }
        val env = mapOf("CODEX_HOME" to codex.path)
        val executor = Executors.newFixedThreadPool(8)
        try {
            val calls = (1..8).map { Callable { SolWebInstructions.install(env, account) } }
            val results = executor.invokeAll(calls).map { it.get() }
            assertEquals(1, results.count { it })
            assertEquals(1, count(file.readText(), instruction))
        } finally {
            executor.shutdownNow()
        }
    }
}
