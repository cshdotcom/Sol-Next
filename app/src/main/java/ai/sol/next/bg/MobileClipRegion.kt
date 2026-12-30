// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only a missing crop field means Whole. An invalid request or failed crop returns null.
 * Call jpeg() with the already authorized, upright and privacy-checked source JPEG. */
internal class MobileClipRegion private constructor(private val bounds: Bounds?) {
    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
    internal data class Plan(val left: Int, val top: Int, val right: Int, val bottom: Int, val sample: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    val cropped: Boolean get() = bounds != null
    val label: String get() = bounds?.let { "[${it.left},${it.top},${it.right},${it.bottom}]" }.orEmpty()

    /** Round inward so no partially selected row or column is added to the attachment. */
    internal fun plan(width: Int, height: Int): Plan? {
        val b = bounds ?: return null
        if (width !in MIN_EDGE..MAX_SOURCE_EDGE || height !in MIN_EDGE..MAX_SOURCE_EDGE ||
            width.toLong() * height > MAX_SOURCE_PIXELS) return null
        val left = (b.left * width + 999) / 1000
        val top = (b.top * height + 999) / 1000
        val right = b.right * width / 1000
        val bottom = b.bottom * height / 1000
        val w = right - left
        val h = bottom - top
        if (w < MIN_EDGE || h < MIN_EDGE) return null
        var sample = 1
        while (ceilDiv(w, sample).toLong() * ceilDiv(h, sample) > MAX_DECODE_PIXELS) sample *= 2
        if (minOf(w, h) / sample < MIN_EDGE) return null
        return Plan(left, top, right, bottom, sample)
    }

    @Suppress("DEPRECATION") // The four-argument decoder factory is available on API 29 and 30.
    fun jpeg(source: ByteArray): ByteArray? {
        if (!isJpeg(source)) return null
        if (!cropped) return source
        return try {
            val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(source, 0, source.size, header)
            if (header.outMimeType != "image/jpeg") return null
            val region = plan(header.outWidth, header.outHeight) ?: return null
            val decoder = BitmapRegionDecoder.newInstance(source, 0, source.size, false) ?: return null
            try {
                if (decoder.width != header.outWidth || decoder.height != header.outHeight) return null
                val rect = Rect(region.left, region.top, region.right, region.bottom)
                val options = BitmapFactory.Options().apply {
                    inScaled = false
                    inSampleSize = region.sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val image = decoder.decodeRegion(rect, options) ?: return null
                try {
                    if (image.width !in region.width / region.sample..ceilDiv(region.width, region.sample) ||
                        image.height !in region.height / region.sample..ceilDiv(region.height, region.sample)) return null
                    boundedJpeg { quality, out -> image.compress(Bitmap.CompressFormat.JPEG, quality, out) }
                } finally {
                    image.recycle()
                }
            } finally {
                decoder.recycle()
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    companion object {
        val Whole = MobileClipRegion(null)
        private const val MAX_BYTES = 512 * 1024
        private const val MIN_EDGE = 8
        private const val MAX_SOURCE_EDGE = 8192
        private const val MAX_SOURCE_PIXELS = 16_777_216L
        private const val MAX_DECODE_PIXELS = 2_097_152L
        private val integer = Regex("0|[1-9][0-9]{0,2}|1000")

        fun parse(args: JsonObject): MobileClipRegion? {
            val crop = args["crop"] ?: return Whole
            if (args["op"] != JsonPrimitive("save_screenshot") || crop !is JsonArray || crop.size != 4) return null
            val values = crop.map {
                if (it !is JsonPrimitive || it.isString || !integer.matches(it.content)) return null
                it.content.toInt()
            }
            val (left, top, right, bottom) = values
            if (left >= right || top >= bottom) return null
            return MobileClipRegion(Bounds(left, top, right, bottom))
        }

        fun schema(): JsonObject = buildJsonObject {
            put("type", "array")
            put("minItems", 4)
            put("maxItems", 4)
            put("items", buildJsonObject {
                put("type", "integer")
                put("minimum", 0)
                put("maximum", 1000)
            })
            put("description", "Optional only for save_screenshot. [left, top, right, bottom] in 0..1000 " +
                "relative to the visible screen. Right and bottom are exclusive. Each side must cover at least " +
                "8 full pixels. Omit for a whole screen. Never retry a failed crop as a whole screen.")
        }

        private fun ceilDiv(n: Int, divisor: Int) = (n + divisor - 1) / divisor

        private fun isJpeg(bytes: ByteArray) = bytes.size in 4..MAX_BYTES &&
            bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
            bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte()

        /** A compressor may finish after the cap is reached. Never return a truncated prefix. */
        private class LimitedStream : ByteArrayOutputStream(MAX_BYTES) {
            var exceeded = false
                private set
            override fun write(value: Int) {
                if (count >= MAX_BYTES) exceeded = true
                if (!exceeded) super.write(value)
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (length > MAX_BYTES - count) exceeded = true
                if (!exceeded) super.write(buffer, offset, length)
            }
            override fun reset() {
                super.reset()
                exceeded = false
            }
        }

        internal fun boundedJpeg(encode: (Int, OutputStream) -> Boolean): ByteArray? {
            val out = LimitedStream()
            for (quality in intArrayOf(92, 80, 66, 50, 36)) {
                out.reset()
                if (!encode(quality, out)) return null
                if (!out.exceeded) return out.toByteArray().takeIf(::isJpeg)
            }
            return null
        }
    }
}
