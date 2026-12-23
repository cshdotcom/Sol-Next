// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class MobileWebFilesTest {
    private val page = "https://example.org/files/index".toHttpUrl()

    @Test fun sameOriginAndEveryRedirect() {
        val initial = webDownloadTarget(page, "https://example.org:443/assets/a.pdf?q=1#section")
        assertEquals("https://example.org/assets/a.pdf?q=1", initial.toString())
        assertEquals("https://example.org/file", webDownloadTarget(page, "../file", initial).toString())
        for (raw in listOf("//other.example.org/a", "https://example.org:8443/file", "http://example.org/x",
            "https://other.example.org/file", "https://example.org@other.example.org/file", "https://u:p@example.org/file",
            "https://127.0.0.1/a", "https://localhost/a", "https://[::1]/a", "file:///a", "content://test/a",
            "blob:https://example.org/x", "data:text/plain,test", "a\rb", "a\\b", "")) {
            assertNull(raw, webDownloadTarget(page, raw))
            assertNull(raw, webDownloadTarget(page, raw, initial))
        }
    }

    @Test fun mimeListsAndFileExtensions() {
        val mime: (String) -> String? = { if (it == "pdf") "application/pdf" else null }
        assertEquals(listOf("image/*", "application/pdf"), webAcceptTypes(arrayOf("IMAGE/*, .PDF", "image/*"), mime))
        assertTrue(webAcceptTypes(emptyArray(), mime).isEmpty())
        assertTrue(webAcceptTypes(arrayOf("*/*", "image/png"), mime).isEmpty())
        assertTrue(webAcceptTypes(arrayOf(".unknown"), mime).isEmpty())
        assertTrue(webAcceptTypes(arrayOf("not a mime"), mime).isEmpty())
    }

    @Test fun safeDocumentTitle() {
        assertEquals("report.pdf", webFileName("../../folder/report.pdf"))
        assertEquals("test.pdf", webFileName("x\\te\u202est.pdf"))
        assertEquals("download", webFileName(".."))
        assertTrue(webFileName("a".repeat(500)).length <= 96)
    }
}
