// Copyright 2026 Codex Go Contributors. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Per-view read capability. Never shares a cookie, port or credential with the local agent. */
internal class LocalPackReplay(
    private val assets: File,
    private val sessions: File,
    private val stillOwner: () -> Boolean,
) {
    companion object {
        const val ORIGIN = "https://replay.invalid/"
        const val LIST = "/__backend/packs/sessions"
        const val SESSION = "/__backend/packs/session"
        const val MAX_FILES = 200
        const val MAX_SESSION_BYTES = 4 * 1024 * 1024
        const val MAX_HTML_BYTES = 8 * 1024 * 1024
        private const val MAX_SCANNED = 4096
        private const val MAX_ASSET_BYTES = 8 * 1024 * 1024
        private const val CSP = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: blob:; font-src 'self' data:; worker-src 'self'; connect-src 'self'; " +
            "base-uri 'none'; object-src 'none'; frame-ancestors 'none'; frame-src 'none'; form-action 'none'"
        val headers = mapOf(
            "Content-Security-Policy" to CSP, "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Permissions-Policy" to "camera=(), microphone=(), geolocation=()",
        )
        private val types = mapOf(
            "js" to "text/javascript", "css" to "text/css", "svg" to "image/svg+xml",
            "png" to "image/png", "ico" to "image/x-icon", "woff2" to "font/woff2",
            "woff" to "font/woff", "ttf" to "font/ttf",
        )
    }

    data class Response(val mime: String, val bytes: ByteArray, val session: String? = null)

    private val token = UUID.randomUUID().toString()
    val entryUrl = ORIGIN + "#session=" + token
    @Volatile private var closed = false
    @Volatile private var listed = emptySet<String>()

    fun active() = !closed && stillOwner()
    fun close() {
        closed = true
        listed = emptySet()
    }

    fun request(url: String, method: String, credential: String?, main: Boolean): Response? = runCatching {
        if (!active() || method != "GET" || url.length > 4096) return null
        val uri = URI(url)
        if (uri.scheme != "https" || uri.rawAuthority != "replay.invalid") return null
        val path = uri.rawPath ?: return null
        if (main && path != "/") return null
        if (uri.rawFragment != null && (!main || url != entryUrl)) return null
        val result = when (path) {
            LIST -> {
                if (credential != token || uri.rawQuery != null) return null
                Response("application/json", listSessions())
            }
            SESSION -> {
                val query = uri.rawQuery ?: return null
                if (credential != token || !query.startsWith("rel=") || '&' in query) return null
                val rel = URLDecoder.decode(query.substring(4), "UTF-8")
                Response("application/x-ndjson", readSession(rel), rel)
            }
            else -> {
                if (uri.rawQuery != null) return null
                if (path == "/" && main) {
                    val html = read(assets, "index.html", 256 * 1024).decodeToString()
                        .replace(Regex("""<link\b[^>]*https?://[^>]*>""", RegexOption.IGNORE_CASE), "")
                    Response("text/html", html.toByteArray())
                } else {
                    val name = path.removePrefix("/")
                    val mime = types[name.substringAfterLast('.')] ?: return null
                    val bytes = read(assets, name, MAX_ASSET_BYTES)
                    Response(mime, if (name == "codex-go-sessions.js") adaptViewer(bytes) else bytes)
                }
            }
        }
        result.takeIf { active() }
    }.getOrNull()

    private fun adaptViewer(bytes: ByteArray): ByteArray {
        // This build reads preferences during its first Lit render. Keep them only for this view.
        val memoryStorage = """
            (() => {
              const data = new Map();
              const store = {getItem:k=>data.get(String(k))??null,
                setItem:(k,v)=>data.set(String(k),String(v)), removeItem:k=>data.delete(String(k)),
                clear:()=>data.clear(), key:i=>[...data.keys()][i]??null, get length(){return data.size}};
              Object.defineProperty(window,"localStorage",{value:store});
            })();
        """.trimIndent()
        val script = bytes.decodeToString()
            .replace("bar.append(title, select, exportBtn);", "bar.append(title, select);")
            .replace("document.querySelector('input[type=\"file\"]')",
                "document.querySelector('euphony-app')?.shadowRoot?.querySelector('#local-file-input')")
        return (memoryStorage + "\n" + script).toByteArray()
    }

    private fun listSessions(): ByteArray {
        val files = ArrayList<File>()
        if (sessions.isDirectory && sessions.absoluteFile == sessions.canonicalFile) {
            Files.walk(sessions.toPath(), 5).use { stream ->
                val iterator = stream.limit(MAX_SCANNED.toLong()).iterator()
                while (iterator.hasNext() && active()) {
                    val path = iterator.next()
                    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue
                    val file = path.toFile()
                    if (file.extension == "jsonl" && file.length() in 1..MAX_SESSION_BYTES.toLong() &&
                        file.absoluteFile == file.canonicalFile && safe(file.relativeTo(sessions).path)) files.add(file)
                }
            }
        }
        val rows = JSONArray()
        val names = LinkedHashSet<String>()
        for (file in files.sortedByDescending { it.lastModified() }.take(MAX_FILES)) {
            val rel = file.relativeTo(sessions).path
            names.add(rel)
            rows.put(JSONObject().put("rel", rel).put("name", file.name)
                .put("size", file.length()).put("mtimeMs", file.lastModified()))
        }
        listed = names
        return JSONObject().put("sessions", rows).toString().toByteArray()
    }

    private fun safe(relative: String) = relative.length in 1..512 &&
        relative.none { it == '\\' || it.isISOControl() } &&
        relative.split('/').none { it.isBlank() || it.startsWith('.') }

    private fun read(root: File, relative: String, maxBytes: Int): ByteArray {
        check(active() && safe(relative) && root.absoluteFile == root.canonicalFile)
        var file = root
        for (part in relative.split('/')) {
            file = File(file, part)
            check(!Files.isSymbolicLink(file.toPath()))
        }
        check(file.absoluteFile == file.canonicalFile && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        check(file.length() in 1..maxBytes.toLong())
        return Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { input ->
            val out = ByteArrayOutputStream()
            val scratch = ByteArray(32 * 1024)
            while (true) {
                check(active())
                val count = input.read(scratch)
                if (count < 0) break
                check(out.size() + count <= maxBytes)
                out.write(scratch, 0, count)
            }
            check(active())
            out.toByteArray()
        }
    }

    private fun readSession(relative: String): ByteArray {
        check(active() && relative in listed && relative.endsWith(".jsonl"))
        return read(sessions, relative, MAX_SESSION_BYTES)
    }

    /** Build a passive standalone document from the approved file, never from script-provided HTML. */
    fun exportHtml(relative: String): String {
        val text = readSession(relative).decodeToString()
        val html = StringBuilder("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Codex Go Replay</title><style>body{max-width:54rem;margin:auto;padding:1rem;font:15px system-ui}
            pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#f2f5fa;padding:1rem;border-radius:10px}
            </style></head><body><h1>Codex Go Replay</h1><p>""")
        fun escaped(value: String) {
            for (ch in value) {
                when (ch) {
                    '&' -> html.append("&amp;")
                    '<' -> html.append("&lt;")
                    '>' -> html.append("&gt;")
                    else -> html.append(ch)
                }
                check(html.length <= MAX_HTML_BYTES)
            }
        }
        escaped(relative.substringAfterLast('/'))
        html.append("</p>")
        text.lineSequence().filter { it.isNotBlank() }.forEach {
            html.append("<pre>")
            escaped(it)
            html.append("</pre>")
        }
        html.append("</body></html>")
        return html.toString().also { check(active() && it.toByteArray().size <= MAX_HTML_BYTES) }
    }
}
