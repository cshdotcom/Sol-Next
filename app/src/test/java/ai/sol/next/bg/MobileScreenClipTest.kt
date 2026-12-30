// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileScreenClipTest {
    @get:Rule val temp = TemporaryFolder()
    private val clips = MobileScreenClip
    private val store = MobileScreenClip.Store()
    private val owner = "a@session1"
    private val thread = "t1"
    private val jpeg = byteArrayOf(-1, -40, 12, -1, -39)
    private val root get() = File(temp.root, "exports/screen-clips")
    private fun save(now: Long = 0, valid: () -> Boolean = { true }) =
        store.put(temp.root, owner, thread, 1, jpeg, now, valid)

    @Test fun requireExplicitNonPrimaryScreenAndNonemptyOwnerAndThread() {
        for (screen in listOf("v1", "1", "v13", "99"))
            assertTrue(clips.validRequest(owner, thread, screen))
        for (screen in listOf("", "  ", "v0", "0", "V01", "-1", "v1 ", "v1/v2", "v100", "v1\n"))
            assertFalse(screen, clips.validRequest(owner, thread, screen))
        assertFalse(clips.validRequest(" ", thread, "1"))
        assertFalse(clips.validRequest(owner, "", "v1"))
    }

    @Test fun onlyOneObservedFrameForAStill() = runBlocking {
        var reads = 0
        val result = clips.sample(false, { true }, { 10L }, { error("No waits") }) { reads++; jpeg }
        assertArrayEquals(jpeg, result!!.single().jpeg)
        assertEquals(1, reads)
        assertNull(clips.sample(false, { false }, { 0L }) { error("No authorization") })
        assertNull(clips.sample(false, { true }, { 0L }) { jpeg.copyOf(3) })
        assertNull(clips.sample(false, { true }, { 0L }) { jpeg.copyOf(512 * 1024 + 1) })
    }

    @Test fun videoUsesRealTimestampsFromEverySingleCheckedRead() = runBlocking {
        var now = 100L
        var seen = 0
        val samples = clips.sample(true, { true }, { now }, { now += it }) {
            jpeg.copyOf().apply { this[2] = (++seen).toByte() }
        }!!
        assertEquals(12, seen)
        assertEquals((0..11).map { it * 250L }, samples.map { it.ms })
        assertEquals((1..12).toList(), samples.map { it.jpeg[2].toInt() })
        assertEquals(3_100L, now)
    }

    @Test fun sparseReadsLostAuthorizationOrOneFailedFrameCancelTheWholeVideo() = runBlocking {
        var now = 0L
        assertNull(clips.sample(true, { true }, { now }, { now += it }) { now += 1100; jpeg })
        now = 0L
        var reads = 0
        assertNull(clips.sample(true, { true }, { now }, { now += it }) { if (++reads == 6) null else jpeg })
        assertEquals(6, reads)
        reads = 0
        assertNull(clips.sample(true, { reads < 5 }, { now }, { now += it }) { reads++; jpeg })
        assertEquals(5, reads)
        var active = true
        assertNull(clips.sample(false, { active }, { now }) { active = false; jpeg })
    }

    @Test fun fileAccessRequiresExactAccountGenerationThreadAndOpaqueId() {
        val media = save()!!
        assertEquals("image/jpeg", media.mime)
        assertEquals(0, media.durationMs)
        assertEquals(1, media.frames)
        assertEquals(root.canonicalFile, media.file.parentFile)
        assertArrayEquals(jpeg, media.file.readBytes())
        assertNull(store.get("a@session2", thread, media.id, 1L))
        assertNull(store.get(owner, "other", media.id, 1L))
        assertNull(store.get(owner, thread, media.file.path, 1L))
        assertNull(store.get(owner, thread, "../" + media.id, 1L))
        store.drop(owner, "other", media.id)
        assertEquals(media, store.get(owner, thread, media.id, clips.TTL_MS - 1))
        assertNull(store.get(owner, thread, media.id, clips.TTL_MS))
        assertFalse(media.file.exists())
    }

    @Test fun interruptedCommitRemovesBothStagingAndRenamedFiles() {
        for (failure in 1..4) {
            var checks = 0
            assertNull(save { ++checks != failure })
            assertTrue(root.listFiles().isNullOrEmpty())
        }
        var checks = 0
        try {
            save { if (++checks == 4) throw CancellationException("session changed"); true }
            fail()
        } catch (_: CancellationException) {}
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test fun evictionAndExplicitRemovalReleaseFilesAndTimers() {
        val first = save()!!
        val timer = Job()
        store.bindExpiry(first.id, timer)
        repeat(4) { save(it + 1L)!! }
        assertFalse(first.file.exists())
        assertTrue(timer.isCancelled)
        assertEquals(4, root.listFiles()!!.size)
        val next = save(5L)!!
        store.drop(owner, thread, next.id)
        assertFalse(next.file.exists())
        assertNull(store.get(owner, thread, next.id, 6L))
    }

    @Test fun truncatedFilesAndOrphansCannotReturnToAnotherSession() {
        val damaged = save()!!
        damaged.file.writeBytes(jpeg.copyOf(2))
        assertNull(store.get(owner, thread, damaged.id, 1))
        assertFalse(damaged.file.exists())
        val previous = save(2L)!!
        val unrelated = File(root, "keep").apply { writeText("other") }
        val restarted = MobileScreenClip.Store()
        assertNull(restarted.get(owner, thread, previous.id, 3))
        assertNotNull(restarted.put(temp.root, "a@session2", thread, 1, jpeg, 4) { true })
        assertFalse(previous.file.exists())
        assertEquals("other", unrelated.readText())
    }

    @Test fun incompleteOrOversizedExportsCannotBePublished() {
        for (frames in listOf(0, 2, 3, 13)) {
            assertNull(store.put(temp.root, owner, thread, frames, jpeg, 0) { true })
        }
        assertNull(store.put(temp.root, owner, thread, 4, ByteArray(4 * 1024 * 1024 + 1), 0) { true })
        assertNull(store.put(temp.root, owner, thread, 1, jpeg.copyOf(4), 0) { true })
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test fun rejectRedirectedParentAndDoNotDeleteOtherFiles() {
        val other = temp.newFolder("outside")
        val sentinel = File(other, "screen-clips/keep").apply { parentFile.mkdirs(); writeText("private") }
        val link = File(temp.root, "exports")
        Files.createSymbolicLink(link.toPath(), other.toPath())
        try {
            assertNull(save())
            assertEquals("private", sentinel.readText())
        } finally {
            link.delete()
        }
    }
}
