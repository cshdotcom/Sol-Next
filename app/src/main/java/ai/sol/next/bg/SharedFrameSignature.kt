// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Same result as IntArray.contentHashCode, with four pixels per dependent step. */
private fun pixelHash(pixels: IntArray, start: Int, end: Int, initial: Int = 1): Int {
    var hash = initial
    var i = start
    while (i <= end - 4) {
        // Expand four applications of hash = 31 * hash + pixel using the
        // same Int overflow. All four ARGB channels of every pixel contribute.
        hash = hash * 923521 + pixels[i] * 29791 + pixels[i + 1] * 961 +
            pixels[i + 2] * 31 + pixels[i + 3]
        i += 4
    }
    while (i < end) hash = hash * 31 + pixels[i++]
    return hash
}

/** Bitmap reads and action verification retain one bounded strip per invocation. */
internal inline fun sharedStripSignature(width: Int, height: Int, read: (IntArray, Int, Int) -> Unit): Long {
    val strip = IntArray(width * 16)
    var signature = (width.toLong() shl 32) or height.toLong()
    for (y in 0 until height step 16) {
        read(strip, y, minOf(16, height - y))
        signature = signature * 1_000_003L + pixelHash(strip, 0, strip.size)
    }
    return signature
}

/** The passive reader already owns a full frame. Read it in place before QR scanning. */
internal fun sharedArgbSignature(pixels: IntArray, width: Int, height: Int): Long {
    require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
    var signature = (width.toLong() shl 32) or height.toLong()
    for (y in 0 until height step 16) {
        val rows = minOf(16, height - y)
        var hash = pixelHash(pixels, y * width, (y + rows) * width)
        // A short Bitmap.getPixels read leaves the previous strip's tail
        // intact. For images shorter than 16 rows the tail is initially zero.
        if (rows < 16) {
            if (y == 0) repeat((16 - rows) * width) { hash *= 31 }
            else hash = pixelHash(pixels, (height - 16) * width, y * width, hash)
        }
        signature = signature * 1_000_003L + hash
    }
    return signature
}
