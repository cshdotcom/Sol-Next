// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileDesktopBundleTest {
    @get:Rule val temp = TemporaryFolder()
    private val base get() = temp.root
    private fun payload(
        vararg extra: String,
        omit: String? = null,
        content: (String) -> ByteArray = { "test:$it".toByteArray() },
    ): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            val files = listOf("web.pack", "web.index.json", "boot.cjs", "access.cjs", "pty.cjs", "sqlite.cjs",
                "src/server/main.ts", "src/server/mobile-config.ts", "src/server/electron/index.ts",
                "node_modules/electron/index.js", "skills.sha256", "skills/local/SKILL.md",
                "marketplace/.agents/plugins/marketplace.json") +
                listOf("index.html", "assets/preload.js", "session.js", "i18n.js", "boot-connection.js", "mobile.js",
                    "identity.js", "phone.js", "personal.js", "native-browser.js", "phone.css", "identity.css",
                    "mobile.css").map { "scratch/asar/webview/$it" } + extra
            for (name in files.filterNot { it == omit }) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content(name))
                zip.closeEntry()
            }
        }
        return result.toByteArray()
    }
    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun groupedEntriesAndRevisitedDirectoriesKeepAllFilesAndValidateEveryPath() = runBlocking {
        val names = listOf("group/a/", "group/a/one", "group/a/two", "group/b/three", "group/a/four")
        val data = payload(*names.toTypedArray())
        val dir = MobileDesktopBundle(base, hash(data), data.size.toLong()) { data.inputStream() }.ensure()
        names.drop(1).forEach { assertEquals("test:$it", File(dir, it).readText()) }
        val invalid = payload(*names.toTypedArray(), "group/a/../../../outside")
        val broken = MobileDesktopBundle(base, hash(invalid), invalid.size.toLong()) { invalid.inputStream() }
        assertTrue(runCatching { broken.ensure() }.isFailure)
        assertFalse(File(base, "outside").exists())
        assertFalse(File(base, "unpacking").exists())
        assertTrue(dir.exists())
    }

    @Test fun shortReadsCoalesceWithoutLeakingBytesAcrossEntries() = runBlocking {
        val block = 128 * 1024
        val random = kotlin.random.Random(1070)
        val files = linkedMapOf(
            "web.pack" to random.nextBytes(block * 2 + 17),
            "empty" to byteArrayOf(),
            "one" to byteArrayOf(0x21),
            "short" to random.nextBytes(block - 1),
            "exact" to random.nextBytes(block),
            "multiple" to random.nextBytes(block * 2),
            "tail" to random.nextBytes(block + 1),
        )
        val bytes = payload(*files.keys.drop(1).toTypedArray()) { files[it] ?: it.toByteArray() }
        val progress = mutableListOf<Long>()
        val dir = MobileDesktopBundle(base, hash(bytes), bytes.size.toLong()) { bytes.inputStream() }
            .ensure { progress.add(it) }
        assertEquals(listOf(block.toLong()), progress)
        files.forEach { (name, expected) -> assertArrayEquals(name, expected, File(dir, name).readBytes()) }
    }

    @Test fun progressCountsWrittenBlocksAcrossEntries() = runBlocking {
        val interval = 8 * 1024 * 1024
        val bytes = payload {
            when (it) {
                "web.pack" -> byteArrayOf(1)
                "web.index.json" -> ByteArray(interval - 5)
                else -> it.toByteArray()
            }
        }
        val progress = mutableListOf<Long>()
        MobileDesktopBundle(base, hash(bytes), bytes.size.toLong()) { bytes.inputStream() }
            .ensure { progress.add(it) }
        assertEquals(listOf(1L, 1L + interval - 5 + "boot.cjs".length), progress)
    }

    @Test fun cancellationDuringShortReadsAbortsBeforeFirstFlushAndCanRetry() = runBlocking {
        val first = kotlin.random.Random(1070).nextBytes(160 * 1024)
        val bytes = payload { if (it == "web.pack") first else it.toByteArray() }
        val cancel = Job()
        var reads = 0
        val bundle = MobileDesktopBundle(base, hash(bytes), bytes.size.toLong()) {
            object : ByteArrayInputStream(bytes) {
                override fun read(data: ByteArray, offset: Int, length: Int): Int {
                    val n = super.read(data, offset, minOf(length, 1024))
                    if (++reads == 4) cancel.cancel()
                    return n
                }
            }
        }
        val progress = mutableListOf<Long>()
        val task = launch(cancel) { bundle.ensure { progress.add(it) } }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(4, reads)
        assertTrue(progress.isEmpty())
        assertFalse(File(base, "unpacking").exists())
        assertFalse(File(base, hash(bytes)).exists())
        assertArrayEquals(first, File(bundle.ensure(), "web.pack").readBytes())
    }

    @Test fun concurrentOpenAndWarmupShareInstallAndRepairMissingOrTruncatedFiles() = runBlocking {
        val bytes = payload()
        val count = java.util.concurrent.atomic.AtomicInteger()
        val bundle = MobileDesktopBundle(base, hash(bytes), bytes.size.toLong()) {
            count.incrementAndGet()
            bytes.inputStream()
        }
        val dir = List(4) { async(Dispatchers.IO) { bundle.ensure() } }.awaitAll().distinct().single()
        assertEquals(1, count.get())
        File(dir, "web.pack").writeText("x")
        assertEquals("test:web.pack", File(bundle.ensure(), "web.pack").readText())
        assertTrue(File(dir, "src/server/main.ts").delete())
        assertTrue(File(bundle.ensure(), "src/server/main.ts").isFile)
        File(dir, ".ready").writeText("partial")
        bundle.ensure()
        assertEquals(4, count.get())
    }

    @Test fun invalidUpdateNeverReplacesWorkingVersionOrTouchesAccountFiles() = runBlocking {
        val old = File(base, "a".repeat(64)).apply { mkdir() }
        val data = File(base, "workspace").apply { writeText("user content") }
        for ((index, bytes) in listOf(payload("../outside"), payload(omit = "web.index.json"), payload()).withIndex()) {
            val digest = if (index == 2) "b".repeat(64) else hash(bytes)
            val bundle = MobileDesktopBundle(base, digest, bytes.size.toLong()) { bytes.inputStream() }
            assertTrue(runCatching { bundle.ensure() }.isFailure)
            assertTrue(old.isDirectory)
            assertFalse(File(base, digest).exists())
            assertFalse(File(base, "unpacking").exists())
            assertFalse(File(base, "outside").exists())
            assertEquals("user content", data.readText())
        }
    }

    @Test fun cancellationAndStaleStagingCanRecoverWithoutFollowingLinks() = runBlocking {
        val data = File(base, "workspace").apply { mkdir() }
        val note = File(data, "note").apply { writeText("draft") }
        val stage = File(base, "unpacking").apply { mkdir() }
        java.nio.file.Files.createSymbolicLink(File(stage, "link").toPath(), data.toPath())
        val bytes = payload()
        val bundle = MobileDesktopBundle(base, hash(bytes), bytes.size.toLong()) { bytes.inputStream() }
        val job = launch { bundle.ensure { cancel() } }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(stage.exists())
        assertFalse(File(base, hash(bytes)).exists())
        assertTrue(File(bundle.ensure(), ".ready").isFile)
        assertEquals("draft", note.readText())
    }

    @Test fun upgradeDoesNotBlockOnOldCacheAndNextStartCanFinishCleanup() = runBlocking {
        val old = File(base, "a".repeat(64)).apply { mkdir() }
        File(old, "web.pack").writeText("old renderer")
        val account = File(base, "workspace").apply { mkdir() }
        val draft = File(account, "draft").apply { writeText("my draft") }
        java.nio.file.Files.createSymbolicLink(File(old, "link").toPath(), account.toPath())
        val bytes = payload()
        val hash = hash(bytes)
        val bundle = MobileDesktopBundle(base, hash, bytes.size.toLong()) { bytes.inputStream() }
        bundle.prunePreviousVersions()
        assertTrue(old.isDirectory)
        val dir = bundle.ensure()
        assertTrue(old.isDirectory)
        assertTrue(File(dir, ".ready").isFile)

        val resumed = MobileDesktopBundle(base, hash, bytes.size.toLong()) { error("must reuse") }
        assertEquals(dir, resumed.ensure())
        resumed.prunePreviousVersions()
        assertFalse(old.exists())
        assertEquals("my draft", draft.readText())
        assertEquals(dir, resumed.ensure())
    }
}
