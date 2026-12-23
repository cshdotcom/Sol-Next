// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.freefall

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FreefallCommandsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun python(): String {
        val pinned = System.getProperty("freefall.test.python")
        val candidates = if (pinned != null) listOf(pinned) else listOf(
            "/opt/homebrew/bin/python3.12", "/usr/local/bin/python3.12",
            "/usr/bin/python3.12", "/usr/local/bin/python3", "/usr/bin/python3")
        val found = candidates.firstOrNull { path ->
            File(path).canExecute() && runCatching {
                val process = ProcessBuilder(path, "-P", "-s", "-B", "-S", "-V").start()
                process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0
            }.getOrDefault(false)
        }
        // Host integration needs a Python with safe-path support. The pure
        // grammar, transport comparison and missing-runtime checks always run.
        if (pinned != null) assertEquals(pinned, found) else assumeNotNull(found)
        return checkNotNull(found)
    }

    private fun signedLayout(includeCommands: Boolean = true): File {
        val root = File(System.getProperty("freefall.sourceRoot") ?: ".")
        val assets = listOf(File(root, "app/src/main/assets"), File(root, "src/main/assets"))
            .first { File(it, "freefall_py/freefall/commands.py").isFile }
        val zip = tmp.newFile("test Android base.apk")
        ZipOutputStream(zip.outputStream()).use { output ->
            for (name in listOf("__init__.py", "commands.py", "draw.py", "open_links.py", "act/__init__.py", "act/keys.py")) {
                if (!includeCommands && name == "commands.py") continue
                val path = "freefall_py/freefall/$name"
                output.putNextEntry(ZipEntry("assets/$path"))
                output.write(File(assets, path).readBytes())
                output.closeEntry()
            }
        }
        return zip
    }

    @Test fun sameInterpreterRunsTheActualUpstreamFromCompressedApkForEachLine() = runBlocking {
        val host = python()
        val apk = signedLayout()
        var starts = 0
        lateinit var proc: Process
        val session = FreefallCommandSession {
            starts++
            FreefallCommandSession.builder(listOf(host), apk).apply {
                directory(tmp.root)
                assertEquals(setOf("LC_ALL", "PYTHONUTF8"), environment().keys)
                assertTrue(command().containsAll(listOf("-P", "-s", "-B", "-S", "-u", "-c")))
            }.start().also { proc = it }
        }
        session.use {
            assertTrue(it.open())
            assertTrue(it.open())
            val cases = listOf(
                "click 0 999", "CLICK(13, 504)", "click 33 22 left x1", "click 22 77\r\n",
                "drag 990 14 0 999", "scroll 430 71 0 -85", "scroll(90,25,0,899)",
                "scroll(90, 25, 0, -1000 )", "press esc", "key escape", "press home", "wait 300",
                "sleep 2000", "type \"你好，Freefall\"", "write 'two words'", "type “春日散步”",
                "type \" Here is \\\"tea\\\" 🍵 \"", "say \"请自行确认付款\"", "finish \"已打开\"",
                "type \"" + "柠檬".repeat(1000) + "\"",
            )
            for (line in cases) {
                val plan = checkNotNull(FreefallPlan.parse(line))
                assertEquals(plan, it.parse(line))
            }
            for (raw in listOf("click 0 1000", "type \"123456\"", "click 1 2\npress home",
                "press cmd+q", "click 3 4 right", "open \"Settings\"", "wait 800 extra")) {
                assertNull(it.parse(raw))
            }
            assertEquals(FreefallStep("home"), it.parse("press home"))
            assertEquals(1, starts)
        }
        assertTrue(proc.waitFor(2, TimeUnit.SECONDS))
        assertFalse(session.open())
        assertNull(session.parse("press home"))
    }

    @Test fun rejectionOnDifferentDecodedTextDoesNotRestartTheParser() = runBlocking {
        val host = python()
        val apk = signedLayout()
        val parser = FreefallCommandSession { FreefallCommandSession.builder(listOf(host), apk).start() }
        parser.use {
            assertTrue(it.open())
            // Upstream normalizes smart quotes even inside a literal. Android
            // preserves them. Neither spelling may be typed on disagreement.
            val line = "type \"用户说‘好’\""
            assertNotNull(FreefallPlan.parse(line))
            assertNull(it.parse(line))
            assertFalse(it.open())
            assertNull(it.parse("press home"))
        }
    }

    @Test fun missingAndroidRuntimeOrAssetNeverFallsBack() = runBlocking {
        val missing = FreefallCommandSession { throw IOException() }
        assertFalse(missing.open())
        assertNull(missing.parse("press home"))
        val unopened = FreefallCommandSession { error("must not self-start") }
        assertNull(unopened.parse("click 0 0"))
        unopened.close()
    }

    @Test fun incompleteZipFailsPreflight() = runBlocking {
        val host = python()
        val apk = signedLayout(includeCommands = false)
        FreefallCommandSession { FreefallCommandSession.builder(listOf(host), apk).start() }.use {
            assertFalse(it.open())
            assertNull(it.parse("press home"))
        }
    }

    @Test fun comparisonRequiresExactIdentityArgumentsAndTypes() {
        val step = checkNotNull(FreefallPlan.parse("scroll 4 5 0 -90"))
        val expected = FreefallCommandSession.expected(7, step, "scroll 4 5 0 -90")
        val reference = """[7,"scroll",{"dx":0,"dy":-90,"x":4,"y":5}]"""
        assertEquals(Json.parseToJsonElement(reference), expected)
        for (bad in listOf(
            reference.replace("[7", "[6"), reference.replace("-90", "90"),
            reference.replace("-90", "-91"), reference.replace(":4", ":\"4\""),
            reference.replace(":5", ":6"), reference.replace("scroll", "drag"),
            reference.replace("}", ",\"extra\":1}"),
        )) assertNotEquals(Json.parseToJsonElement(bad), expected)
    }

    @Test fun closeOrCancellationInterruptsAStalledProcessWithoutReplaying() = runBlocking {
        val host = python()
        val child = ProcessBuilder(host, "-P", "-s", "-B", "-S", "-u", "-c",
            "import time;print('freefall-ready-v1');time.sleep(10)").start()
        val parser = FreefallCommandSession { child }
        parser.use {
            assertTrue(it.open())
            val blocked = async(start = CoroutineStart.UNDISPATCHED) { it.parse("press home") }
            assertNull(it.parse("click 9 8"))
            withTimeout(2_000) { blocked.cancelAndJoin() }
            assertTrue(blocked.isCancelled)
            assertTrue(child.waitFor(2, TimeUnit.SECONDS))
            assertFalse(it.open())
        }
    }

    @Test fun timedOutChildIsDestroyedAndCannotReturnALateStep() = runBlocking {
        val child = ProcessBuilder(python(), "-P", "-s", "-B", "-S", "-u", "-c",
            "import time;print('freefall-ready-v1');time.sleep(10)").start()
        val parser = FreefallCommandSession { child }
        parser.use {
            assertTrue(it.open())
            withTimeout(4_000) { assertNull(it.parse("click 9 8")) }
            assertTrue(child.waitFor(2, TimeUnit.SECONDS))
            assertFalse(it.open())
            assertNull(it.parse("press home"))
        }
    }
}
