// Copyright 2026 Codex Go Contributors. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPackReplayTest {
    @get:Rule val temp = TemporaryFolder()

    private val assets by lazy { temp.newFolder("assets").canonicalFile }
    private val sessions by lazy { temp.newFolder("sessions").canonicalFile }
    private var loggedIn = true
    private fun open() = LocalPackReplay(assets, sessions) { loggedIn }
    private fun LocalPackReplay.fetch(path: String, token: String? = entryUrl.substringAfter("#session=")) =
        request("https://replay.invalid$path", "GET", token, false)

    @Test
    fun scopesRoutesByViewOwnerAndMethod() {
        val view = open()
        File(assets, "index.html").writeText("""<link rel="preconnect" href="https://fonts.gstatic.com"><p>Local</p>""")
        File(assets, "global.css").writeText("body{}")
        assertEquals("<p>Local</p>", view.request(view.entryUrl, "GET", null, true)?.bytes?.decodeToString())
        assertEquals("text/css", view.fetch("/global.css", null)?.mime)
        assertNull(view.fetch("/global.css?upload=1"))
        assertNull(view.request("https://replay.invalid:444/global.css", "GET", null, false))
        assertNull(view.request("http://127.0.0.1:41740/", "GET", null, true))
        assertNull(view.request("https://replay.invalid@other.example/global.css", "GET", null, false))
        assertNull(view.request("file:///global.css", "GET", null, false))
        assertNull(view.request(view.entryUrl, "POST", null, true))
        assertNull(view.fetch("/__backend/other"))
        assertNull(view.fetch(LocalPackReplay.LIST, null))
        assertNull(view.fetch(LocalPackReplay.LIST, open().entryUrl.substringAfter("#session=")))
        assertNotNull(view.fetch(LocalPackReplay.LIST))
        loggedIn = false
        assertNull(view.fetch(LocalPackReplay.LIST))
        assertNull(view.fetch("/global.css"))
        loggedIn = true
        view.close()
        assertNull(view.fetch(LocalPackReplay.LIST))
    }

    @Test
    fun sessionMustBeListedRegularAndInScope() {
        val view = open()
        val nested = File(sessions, "2026/12/24").apply { mkdirs() }
        val session = File(nested, "one.jsonl").apply { writeText("""{"message":"</pre><script>test()</script>"}""") }
        val outside = temp.newFile("other.jsonl").apply { writeText("other") }
        File(nested, "readme.txt").writeText("hidden")
        Files.createSymbolicLink(File(sessions, "link.jsonl").toPath(), outside.toPath())
        Files.createSymbolicLink(File(assets, "other.js").toPath(), outside.toPath())
        Files.createSymbolicLink(File(assets, "dirs").toPath(), outside.parentFile.toPath())
        File(outside.parentFile, "other.js").writeText("other")
        val route = LocalPackReplay.SESSION + "?rel=2026%2F12%2F24%2Fone.jsonl"
        assertNull(view.fetch(route))
        val rows = JSONObject(view.fetch(LocalPackReplay.LIST)!!.bytes.decodeToString()).getJSONArray("sessions")
        assertEquals(1, rows.length())
        val rel = rows.getJSONObject(0).getString("rel")
        assertEquals("2026/12/24/one.jsonl", rel)
        assertEquals(session.readText(), view.fetch(route)?.bytes?.decodeToString())
        assertNull(view.fetch(route, "wrong"))
        assertNull(view.fetch(route + "&extra=1"))
        assertNull(view.fetch(LocalPackReplay.SESSION + "?rel=..%2Fother.jsonl"))
        assertNull(view.fetch("/other.js"))
        assertNull(view.fetch("/dirs/other.js"))
        assertNull(view.fetch("/../other.js"))
        val html = view.exportHtml(rel)
        assertTrue(html.contains("&lt;script&gt;"))
        assertFalse(html.contains("<script>"))
        session.delete()
        Files.createSymbolicLink(session.toPath(), outside.toPath())
        assertNull(view.fetch(route))
        assertTrue(runCatching { view.exportHtml(rel) }.isFailure)
    }

    @Test
    fun capsListSessionAndRenderedExport() {
        val view = open()
        repeat(LocalPackReplay.MAX_FILES + 2) { File(sessions, "$it.jsonl").writeText("{}") }
        val huge = File(sessions, "huge.jsonl")
        RandomAccessFile(huge, "rw").use { it.setLength(LocalPackReplay.MAX_SESSION_BYTES + 1L) }
        val rows = JSONObject(view.fetch(LocalPackReplay.LIST)!!.bytes.decodeToString()).getJSONArray("sessions")
        assertEquals(LocalPackReplay.MAX_FILES, rows.length())
        assertNull(view.fetch(LocalPackReplay.SESSION + "?rel=huge.jsonl"))
        val rel = rows.getJSONObject(0).getString("rel")
        val file = File(sessions, rel)
        file.writeText("&".repeat(2 * 1024 * 1024))
        assertTrue(runCatching { view.exportHtml(rel) }.isFailure)
        RandomAccessFile(file, "rw").use { it.setLength(LocalPackReplay.MAX_SESSION_BYTES + 1L) }
        assertNull(view.fetch(LocalPackReplay.SESSION + "?rel=$rel"))
    }
}
