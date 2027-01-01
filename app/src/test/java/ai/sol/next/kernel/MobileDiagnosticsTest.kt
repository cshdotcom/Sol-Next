// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.kernel

import ai.sol.next.kernel.DiagnosticJournal.Companion.event
import ai.sol.next.kernel.MobileExitPolicy.Cause
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileDiagnosticsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val store = DiagnosticJournal()
    private val root by lazy { tmp.newFolder() }
    private val cache by lazy { tmp.newFolder() }
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L
    private val owner = "first/account@example.invalid"
    private fun add(at: Long, code: String, user: String? = owner, status: Int = 0, attempt: Int = 0) =
        store.add(root, user, checkNotNull(event(at, 1117, 35, code, status, attempt)))

    @Test fun distinguishesRefusalCategoriesWithoutAcceptingProviderText() {
        val categories = ai.sol.next.bridge.ResponsesRelayPolicy.Refusal.entries.map { it.diagnostic } + "chat_refused"
        for (category in categories) add(now, category, status = 403)
        add(now, "chat_timeout", status = 524)
        val report = store.preview(root, owner, now)
        for (category in categories) assertTrue(report.contains("$category http=403"))
        assertTrue(report.contains("chat_timeout http=524"))
        assertNull(event(now, 1125, 37, "chat_refused confidential", 403))
    }

    @Test fun filtersUnknownCodesAndMalformedOrInjectedRows() {
        for (v in listOf("", "CHAT_HTTP", "chat_http\nretry", "chat_timeout ", "https://example.invalid", "file.kt", "Bearer secret")) {
            assertNull(event(now, 1117, 35, v))
        }
        add(now, "chat_http", status = 987654, attempt = -42)
        val f = File(root, "mobile-diagnostics").listFiles()!!.single()
        assertFalse(f.name.contains("first"))
        assertFalse(f.readText().contains(owner))
        f.appendText("\n$now 1117 35 chat_http 502 1 - 1 arbitrary\n$now 1117 35 leaked 502 1 - 1")
        val preview = store.preview(root, owner, now)
        assertTrue(preview.contains("chat_http"))
        for (s in listOf(owner, "arbitrary", "987654", "attempt=-42", "leaked", "http=502")) assertFalse(preview.contains(s))
        f.writeText("x".repeat(16_385))
        assertEquals("", store.preview(root, owner, now))
    }

    @Test fun coalescesBriefBurstsButKeepsDistinctAttemptsAndEnforcesRetention() {
        add(now, "chat_http", status = 502, attempt = 1)
        add(now+1, "chat_http", status = 502, attempt = 2)
        add(now+2, "chat_http", status = 502, attempt = 1)
        add(now+31_000, "chat_http", status = 502, attempt = 1)
        val lines = store.preview(root, owner, now+31_000).lines()
        assertEquals(4, lines.size)
        assertTrue(lines[2].contains("http=502 attempt=1 count=2"))
        assertTrue(lines[3].contains("attempt=2 count=1"))
        repeat(95) { add(now+60_000L*(it+1), "retry") }
        val bounded = store.preview(root, owner, now+day)
        assertEquals(81, bounded.lines().size)
        assertTrue(bounded.toByteArray().size <= 16_384)
        store.prune(root, cache, now+8*day)
        assertEquals("", store.preview(root, owner, now+8*day))
        assertTrue(File(root, "mobile-diagnostics").listFiles()!!.isEmpty())
    }

    @Test fun onlyAnExactRecentPreviewCanBeSharedAndClearIsAccountScoped() {
        add(now, "voice_error", null)
        add(now, "screen_error", "other")
        add(now, "retry")
        assertEquals("", store.preview(root, "stranger", now))
        val other = store.preview(root, "other", now)
        val theirFile = checkNotNull(store.export(cache, "other", other, now))
        // An adjacent export must not invalidate a file still being shared.
        assertTrue(theirFile.setLastModified(now + 1000))
        val report = store.preview(root, owner, now)
        assertFalse(report.contains("voice_error") || report.contains("screen_error"))
        assertNull(store.export(cache, "other", report, now))
        assertNull(store.export(cache, owner, "$report\nextra", now))
        add(now+1, "recovered")
        val file = checkNotNull(store.export(cache, owner, report, now+1))
        assertEquals(report, file.readText())
        assertTrue(file.path.contains("exports/mobile-diagnostics/"))
        assertNull(store.export(cache, owner, report, now+600_001))
        store.clear(root, cache, owner)
        assertFalse(file.exists())
        assertNull(store.export(cache, owner, report, now+2))
        assertEquals("", store.preview(root, owner, now+2))
        assertEquals(other, theirFile.readText())
        assertTrue(store.preview(root, null, now).contains("voice_error"))
        store.prune(root, cache, now+day+5000L)
        assertFalse(theirFile.exists())
    }

    @Test fun onlyKnownAbnormalExitsCanCarryACause() {
        for (cause in Cause.values()) {
            val value = event(now, 1117, 37, "app_exit", cause = cause)
            if (cause in setOf(Cause.JAVA_CRASH, Cause.NATIVE_CRASH, Cause.NOT_RESPONDING, Cause.LOW_MEMORY, Cause.MEMORY_LIMIT)) {
                store.add(root, owner, checkNotNull(value))
            } else assertNull(value)
            assertNull(event(now, 1117, 37, "retry", cause = cause))
        }
        val report = store.preview(root, owner, now)
        assertEquals(6, report.lines().size)
        assertTrue(report.contains("app_exit cause=NATIVE_CRASH"))
        assertFalse(report.contains("USER_STOPPED"))
    }

    @Test fun refusesExportSubdirectoryLinksAndDoesNotOverwriteOtherReports() {
        add(now, "browser_error")
        val report = store.preview(root, owner, now)
        val outside = tmp.newFolder()
        val existing = File(outside, "keep").apply { writeText("keep") }
        Files.createSymbolicLink(File(cache, "exports").toPath(), outside.toPath())
        assertTrue(runCatching { store.export(cache, owner, report, now) }.isFailure)
        assertEquals(listOf(existing), outside.listFiles()!!.toList())
    }
}
