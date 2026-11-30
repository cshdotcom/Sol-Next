/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.net

/**
 * Pure-JVM & Rust-backed incremental SSE JSON extractor for `os_batch_actions`.
 *
 * Extracts every complete, balanced `{ ... }` step object inside `"steps": [ ... ]`
 * as SSE chunks stream in, enabling Step 1 execution on the virtual display while the
 * LLM is still generating Steps 2..N.
 */
object SolStreamActionExtractor {
    fun extractCompletedBatchSteps(partialJson: String): List<String> {
        // Only engage Micro-DSL extraction when `"dsl"` is a genuine JSON key (not text inside a step string).
        if (findKeyValueStart(partialJson, "\"dsl\"", '"') != null) {
            val dslSteps = ai.sol.next.core.graph.SolMicroDsl.extractStreamedDsl(partialJson)
            if (dslSteps.isNotEmpty()) return dslSteps
        }
        val len = partialJson.length
        val arrayStart = findKeyValueStart(partialJson, "\"steps\"", '[') ?: return emptyList()
        val out = ArrayList<String>(6)
        var i = arrayStart + 1
        var inString = false
        var escaped = false
        var depth = 0
        var objStart = -1

        while (i < len) {
            val ch = partialJson[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                i++
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val slice = partialJson.substring(objStart, i + 1).trim()
                            if (slice.contains("\"tool\"") || slice.contains("\"op\"")) {
                                out += slice
                            }
                            objStart = -1
                        }
                    }
                }
                ']' -> if (depth == 0) break
            }
            i++
        }
        return out
    }

    private fun findKeyValueStart(s: String, needle: String, expectedOpenChar: Char): Int? {
        val len = s.length
        if (len < needle.length + 2) return null
        var inString = false
        var escaped = false
        var i = 0
        while (i < len) {
            val ch = s[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                i++
                continue
            }
            if (ch == '"') {
                if (i + needle.length <= len && s.regionMatches(i, needle, 0, needle.length)) {
                    var j = i + needle.length
                    while (j < len && s[j].isWhitespace()) j++
                    if (j < len && s[j] == ':') {
                        j++
                        while (j < len && s[j].isWhitespace()) j++
                        if (j < len && s[j] == expectedOpenChar) return j
                    }
                }
                inString = true
            }
            i++
        }
        return null
    }
}

/**
 * Pluggable HTTP/3 (QUIC 0-RTT + Connection Migration) transport contract implemented on Android 14+
 * using the built-in system `android.net.http.HttpEngine` (Chromium Cronet QUIC stack).
 */
interface SolQuicTransportPort {
    val isAvailable: Boolean
    val engineLabel: String

    data class StreamResponse(
        val statusCode: Int,
        val protocol: String,
        val headers: Map<String, String>,
        val bodyText: String = "",
    )

    /** Lightweight 0-RTT link pre-warm probe (returns negotiated protocol & RTT ms). */
    suspend fun warmEndpoint(url: String, headers: Map<String, String>): Pair<String, Long>?

    /** Streams a POST request over HTTP/3 QUIC, invoking [onLine] per SSE line as packets arrive. */
    suspend fun streamPostLines(
        url: String,
        headers: Map<String, String>,
        bodyUtf8: ByteArray,
        readTimeoutMs: Long = 90_000L,
        onHeaders: ((statusCode: Int, protocol: String, headers: Map<String, String>) -> Unit)? = null,
        onLine: (String) -> Unit,
    ): StreamResponse
}
