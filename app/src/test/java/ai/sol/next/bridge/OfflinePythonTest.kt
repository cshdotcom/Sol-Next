// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflinePythonTest {
    @get:Rule val tmp = TemporaryFolder()
    private val archive = File("src/codexMobile/assets/termux/python312_ensurepip.tar")
    private fun install() = OfflinePython.ensure(tmp.root) { archive.inputStream() }

    @Test fun repairsManagedModuleAndWheelWithoutTouchingUserPackages() {
        install()
        val module = File(tmp.root, "ensurepip")
        val wheel = File(module, "_bundled/pip-26.1.2-py3-none-any.whl")
        val expected = wheel.readBytes()
        val user = File(module, "personal.py").apply { writeText("custom") }
        val pkg = tmp.newFile("other.py").apply { writeText("my package") }
        OfflinePython.ensure(tmp.root) { error("warm start must not unpack again") }
        wheel.writeBytes(expected.clone().apply { this[0] = 0 })
        install()
        assertArrayEquals(expected, wheel.readBytes())
        wheel.writeBytes(expected.copyOf(32))
        val main = File(module, "__main__.py")
        assertTrue(main.delete())
        install()
        assertArrayEquals(expected, wheel.readBytes())
        assertTrue(main.length() > 0)
        assertEquals("custom", user.readText())
        assertEquals("my package", pkg.readText())
    }

    @Test fun respectsUnmarkedDirectoriesAndLinkedWheelFolders() {
        val existing = tmp.newFolder("ensurepip")
        val local = File(existing, "__main__.py").apply { writeText("custom") }
        OfflinePython.ensure(tmp.root) { error("do not replace a user module") }
        assertEquals("custom", local.readText())
        File(existing, ".solnext-mobile").writeText("3.12.13")
        val user = tmp.newFolder("wheels")
        Files.createSymbolicLink(File(existing, "_bundled").toPath(), user.toPath())
        OfflinePython.ensure(tmp.root) { error("do not write through a symlink") }
        assertTrue(user.listFiles()!!.isEmpty())
    }

    @Test fun interruptedReadNeverPublishesPartialModuleAndNextOpenRetries() {
        val broken = archive.inputStream().use { it.readNBytes(65536) }
        assertTrue(runCatching { OfflinePython.ensure(tmp.root) { broken.inputStream() } }.isFailure)
        assertTrue(tmp.root.listFiles()!!.isEmpty())
        install()
        assertTrue(File(tmp.root, "ensurepip/.solnext-mobile").isFile)
    }
}
