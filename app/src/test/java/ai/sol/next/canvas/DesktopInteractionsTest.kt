// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.view.KeyEvent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DesktopInteractionsTest {
    @Test fun sidebarAccessoriesRejectStaleOrUnboundPages() {
        val thread = "/thread/test-1"
        assertTrue(currentDesktopAccessoryPath(thread, thread))
        assertTrue(currentDesktopAccessoryPath("/", "/"))
        for (path in listOf(null, 123, "", "/", "/thread/test-2", "/thread/test-1?stale")) {
            assertFalse(currentDesktopAccessoryPath(path, thread))
        }
        for (path in listOf("", "/settings", "/thread/../", "/thread/" + "z".repeat(161))) {
            assertFalse(currentDesktopAccessoryPath(path, path))
        }
    }

    @Test fun onlyMatchingBoundedRasterImagesAreAttached() {
        assertEquals("image/jpeg", mobileShareImageType("image/JPEG; x=y", "1-photo.JPG"))
        assertEquals("image/webp", mobileShareImageType("application/octet-stream", "1-photo.webp"))
        assertEquals("image/png", mobileShareImageType("image/png", "1-photo"))
        assertNull(mobileShareImageType("image/png", "1-photo.jpg"))
        assertNull(mobileShareImageType("text/plain", "1-photo.png"))
        assertNull(mobileShareImageType("image/svg+xml", "1-image.svg"))
        assertTrue(mobileShareImageAllowed("image/png", "image/png", 100, 200, 20_000))
        assertFalse(mobileShareImageAllowed("image/png", "image/png", 100, 200, 19_999))
        assertFalse(mobileShareImageAllowed("image/png", "image/jpeg", 100, 200, 20_000))
        assertFalse(mobileShareImageAllowed("image/png", null, 100, 200, 20_000))
        assertFalse(mobileShareImageAllowed("image/png", "image/png", -1, -1, 20_000))
        assertFalse(mobileShareImageAllowed("image/png", "image/png", 10000, 1, 20_000))
        assertFalse(mobileShareImageAllowed("image/png", "image/png", 5000, 5000, 32_000_000))
    }

    @Test fun mixedDraftRetainsNonImagesAndFallsBackToAllOriginals() {
        val image = MobileInlineImage("1-art.png", "image/png", listOf("YQ=="))
        val draft = MobileShareDraft("owner", "/thread/abc", "draft", listOf(
            MobileImportedFile("shared-abc/1-art.png", image), MobileImportedFile("shared-abc/2-notes.txt", null)
        ))
        assertEquals("owner", draft.item.owner)
        assertEquals("/thread/abc", draft.item.path)
        assertEquals(listOf(image), draft.images)
        assertEquals("draft\n\$SOL_WORKSPACE/shared-abc/2-notes.txt", draft.caption)
        assertEquals("draft\n\$SOL_WORKSPACE/shared-abc/1-art.png\n\$SOL_WORKSPACE/shared-abc/2-notes.txt", draft.item.text)
    }


    @Test fun referencesWorkFromNestedProjectsWithoutEmbeddingAccountPaths() {
        val ref = mobileImportReference("shared-abcd1234-123/1-weekly.txt")
        assertEquals("\$SOL_WORKSPACE/shared-abcd1234-123/1-weekly.txt", ref)
    }

    @Test fun onlyForegroundRendererDeathsRetryOnceAndThenFallBackToHome() {
        val policy = MobileRendererRecovery()
        assertEquals(MobileRendererRecovery.Next.PAUSE, policy.next(RendererFault.PROVIDER, 10, true))
        assertEquals(MobileRendererRecovery.Next.PAUSE, policy.next(RendererFault.OPERATION, 11, true))
        assertEquals(MobileRendererRecovery.Next.PAUSE, policy.next(RendererFault.PROCESS, 12, false))
        assertEquals(MobileRendererRecovery.Next.RESUME, policy.next(RendererFault.PROCESS, 13, true))
        assertEquals(MobileRendererRecovery.Next.HOME, policy.next(RendererFault.PROCESS, 8000, true))
        assertEquals(MobileRendererRecovery.Next.PAUSE, policy.next(RendererFault.PROCESS, 8400, true))
        assertEquals(MobileRendererRecovery.Next.RESUME, policy.next(RendererFault.PROCESS, 90013, true))
    }

    @Test fun shortcutMapDoesNotOwnTypingClipboardOrSystemCombinations() {
        assertEquals("commands", desktopShortcut(KeyEvent.KEYCODE_P, true, true, false))
        assertEquals("fit", desktopShortcut(KeyEvent.KEYCODE_0, true, false, false))
        assertNull(desktopShortcut(KeyEvent.KEYCODE_0, true, true, false))
        assertEquals("files", desktopShortcut(KeyEvent.KEYCODE_P, true, false, false))
        assertEquals("terminal", desktopShortcut(KeyEvent.KEYCODE_GRAVE, true, false, false))
        assertEquals("settings", desktopShortcut(KeyEvent.KEYCODE_COMMA, true, false, false))
        for (code in listOf(KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_ESCAPE)) {
            for (shift in listOf(true, false)) assertNull(desktopShortcut(code, true, shift, false))
        }
        assertNull(desktopShortcut(KeyEvent.KEYCODE_P, false, false, false))
        assertNull(desktopShortcut(KeyEvent.KEYCODE_P, true, false, true))
        assertNull(desktopShortcut(KeyEvent.KEYCODE_GRAVE, true, true, false))
    }

    @Test fun onlyRegularFilesInThisWorkspaceBecomeReadOnlySnapshots() = runBlocking {
        val root = Files.createTempDirectory("desktop-dnd").toFile().canonicalFile
        try {
            val workspace = File(root,"workspace").apply { mkdir() }
            val cache = File(root, "cache")
            val folder = File(workspace,"资料").apply { mkdir() }
            val source = File(folder,"日程 5.txt").apply { writeText("original") }
            assertEquals(source, desktopSourceFile(workspace, "资料/日程 5.txt"))
            assertEquals(source, desktopSourceFile(workspace, source.absolutePath))
            val uploaded = File(workspace, ".uploads/abc/notes.pdf")
            uploaded.parentFile!!.mkdirs()
            uploaded.writeText("uploaded")
            assertTrue(runCatching { desktopSourceFile(workspace, ".uploads/abc/notes.pdf") }.isFailure)
            val copy = prepareDesktopDrag(workspace, cache, "资料/日程 5.txt")
            source.writeText("edited")
            assertEquals("original", copy.readText())
            assertEquals(source.name, copy.name)
            assertTrue(copy.toPath().startsWith(File(cache, "exports/desktop-drag").toPath()))
            val other = File(root,"workspace-other").apply { mkdir() }
            val private = File(other, "outside").apply { writeText("private") }
            File(workspace,".env").writeText("private")
            Files.createSymbolicLink(File(workspace,"redirect").toPath(), other.toPath())
            Files.createSymbolicLink(File(workspace,"link").toPath(), source.toPath())
            for (path in listOf("资料", ".env", private.path, "../workspace-other/outside", "资料/../资料/日程 5.txt",
                "redirect/outside", "link", "file://" + source.path, "content://docs/item", "missing", "")) {
                assertTrue(path, runCatching { desktopSourceFile(workspace, path) }.isFailure)
            }
        } finally {
            File(root, "workspace/redirect").delete()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun touchPickerListsOneLevelAndRejectsSubstitutedDirectories() = runBlocking {
        val root = Files.createTempDirectory("desktop-pick").toFile().canonicalFile
        val work = File(root, "current").apply { mkdir() }
        val other = File(root, "other").apply { mkdir() }
        val folder = File(work, "文件").apply { mkdir() }
        val redirect = File(work, "linked")
        try {
            File(folder, "nested.md").writeText("ok")
            File(work, "image.jpg").writeText("abc")
            File(work, ".env").writeText("private")
            File(work, ".uploads").mkdir()
            File(other, "document.md").writeText("other")
            Files.createSymbolicLink(redirect.toPath(), other.toPath())
            Files.createSymbolicLink(File(work, "file-link").toPath(), File(work, "image.jpg").toPath())
            val items = desktopDragEntries(work, "")
            assertEquals(listOf("文件", "image.jpg"), items.map { it.name })
            assertTrue(items[0].folder)
            assertEquals(3L, items[1].size)
            assertEquals("nested.md", desktopDragEntries(work, "文件").single().name)
            for (path in listOf("linked", ".uploads", "文件/..", "../other", other.path, folder.path, "image.jpg")) {
                assertTrue(path, runCatching { desktopDragEntries(work, path) }.isFailure)
            }
            folder.deleteRecursively()
            Files.createSymbolicLink(folder.toPath(), other.toPath())
            assertTrue(runCatching { desktopDragEntries(work, "文件") }.isFailure)
            assertTrue(runCatching { prepareDesktopDrag(work, root, "文件/document.md") }.isFailure)
        } finally {
            if (Files.isSymbolicLink(folder.toPath())) folder.delete()
            redirect.delete()
            root.deleteRecursively()
        }
        Unit
    }
    @Test fun onlyExplicitDesktopV2ViewLinksReachPairing() {
        val view = android.content.Intent.ACTION_VIEW
        assertTrue(mobileDesktopPairLink(view, "solbridge", "v2"))
        assertTrue(mobileDesktopPairLink(view, "SOLBRIDGE", "V2"))
        for (authority in listOf(null, "v1", "v2:80", "user@v2", "v2.other"))
            assertFalse(mobileDesktopPairLink(view, "solbridge", authority))
        assertFalse(mobileDesktopPairLink(android.content.Intent.ACTION_SEND, "solbridge", "v2"))
        assertFalse(mobileDesktopPairLink(view, "https", "v2"))
    }
}
