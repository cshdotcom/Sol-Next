/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import java.io.InputStream

/** Read at most [maxBytes] even on older Android versions. The caller owns the stream. */
internal fun InputStream.readSkydiveUtf8(maxBytes: Int): String {
    require(maxBytes >= 0)
    val buffer = ByteArray(maxBytes)
    var offset = 0
    while (offset < maxBytes) {
        val count = read(buffer, offset, maxBytes - offset)
        if (count < 0) break
        if (count == 0) {
            val next = read()
            if (next < 0) break
            buffer[offset++] = next.toByte()
        } else {
            offset += count
        }
    }
    return String(buffer, 0, offset, Charsets.UTF_8)
}
