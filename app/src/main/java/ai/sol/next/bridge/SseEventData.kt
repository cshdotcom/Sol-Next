// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import okio.BufferedSource

/**
 * The caller checks wire byte budgets and has already located the LF with indexOf. Decode
 * directly from a reusable small byte buffer and reject malformed UTF-8 even on comments.
 * Avoid a second decoded payload on single-line events. Only real multi-line events are joined.
 */
internal class SseEventData {
    private val bytes = ByteArray(1024)
    private var first: String? = null
    private var joined: StringBuilder? = null
    var offset = 0
        private set
    val length: Int get() = joined?.length ?: ((first?.length ?: 0) - offset)
    fun isEmpty() = first == null

    fun readLine(source: BufferedSource, size: Long): String {
        if (size == 0L) {
            source.skip(1)
            return ""
        }
        val n = size.toInt()
        val data = if (n <= bytes.size) bytes else ByteArray(n)
        var filled = 0
        while (filled < n) {
            val count = source.read(data, filled, n - filled)
            check(count > 0)
            filled += count
        }
        source.skip(1)
        val end = if (data[n - 1] == 13.toByte()) n - 1 else n
        return if (end == 0) "" else data.decodeToString(0, end, throwOnInvalidSequence = true)
    }

    fun append(line: String) {
        val start = if (line.getOrNull(5) == ' ') 6 else 5
        val head = first
        if (head == null) {
            first = line
            offset = start
        } else {
            val buffer = joined ?: StringBuilder().append(head, offset, head.length).also {
                joined = it
                offset = 0
            }
            buffer.append('\n').append(line, start, line.length)
        }
    }

    fun take(): String {
        val result = joined?.toString() ?: checkNotNull(first)
        joined = null
        first = null
        offset = 0
        return result
    }
}
