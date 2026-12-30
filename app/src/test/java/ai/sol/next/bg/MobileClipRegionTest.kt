// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class MobileClipRegionTest {
    private fun region(crop: String, op: String = "save_screenshot") =
        MobileClipRegion.parse(Json.parseToJsonElement("""{"op":"$op","crop":$crop}""").jsonObject)
    private val jpeg = byteArrayOf(-1, -40, 1, 2, -1, -39)

    @Test fun omissionAloneAllowsWholeScreen() {
        for (op in listOf("save_screenshot", "record_clip", "read_screen")) {
            val parsed = MobileClipRegion.parse(JsonObject(mapOf("op" to JsonPrimitive(op))))!!
            assertSame(MobileClipRegion.Whole, parsed)
            assertFalse(parsed.cropped)
            assertSame(jpeg, parsed.jpeg(jpeg))
        }
        val explicit = region("[0,0,1000,1000]")!!
        assertTrue(explicit.cropped)
        assertEquals("[0,0,1000,1000]", explicit.label)
        assertNotSame(MobileClipRegion.Whole, explicit)
    }

    @Test fun onlyScreenshotAcceptsTheFourCoordinates() {
        for (op in listOf("record_clip", "screenshot", "read_screen", "do_steps", "zoom", "SAVE_SCREENSHOT", "")) {
            assertNull(op, region("[0,0,1000,1000]", op))
        }
        assertNull(MobileClipRegion.parse(Json.parseToJsonElement("""{"crop":[0,0,500,500]}""").jsonObject))
    }

    @Test fun rejectNullCoercionsInvalidOrderingAndOutOfRangeCoordinates() {
        for (bad in listOf(
            "null", "true", "17", "{}", "\"0,0,1,1\"", "[]", "[0,0,1]", "[0,0,1,1,1]",
            "[null,0,900,900]", "[false,0,900,900]", "[{},0,900,900]", "[[1],0,900,900]",
            "[0,\"0\",900,900]", "[0.0,0,900,900]", "[0,0,9e2,900]", "[0,0,999.5,900]",
            "[-1,0,900,900]", "[0,-1,900,900]", "[0,0,1001,900]", "[0,0,900,1001]",
            "[0,0,2147483648,900]", "[1,1,1,2]", "[1,1,2,1]", "[20,0,10,10]", "[0,20,10,10]",
        )) assertNull(bad, region(bad))
    }

    @Test fun portraitAndLandscapeCoordinatesAreExclusive() {
        val crop = region("[250,125,750,875]")!!
        assertEquals(MobileClipRegion.Plan(270, 240, 810, 1680, 1), crop.plan(1080, 1920))
        assertEquals(MobileClipRegion.Plan(480, 135, 1440, 945, 1), crop.plan(1920, 1080))
        assertEquals(MobileClipRegion.Plan(0, 0, 100, 160, 1), region("[0,0,1000,1000]")!!.plan(100, 160))
    }

    @Test fun fractionalEdgesRoundInwardAndCannotLeakANeighboringPixel() {
        val crop = region("[1,1,999,999]")!!
        assertEquals(MobileClipRegion.Plan(1, 1, 100, 202, 1), crop.plan(101, 203))
        for (width in listOf(100, 333, 720, 1080, 1440, 2561, 4096)) {
            for (left in 0..900 step 13) {
                val right = left + 100
                val p = region("[$left,0,$right,1000]")!!.plan(width, 100)!!
                assertTrue(p.left * 1000 >= left * width)
                assertTrue(p.right * 1000 <= right * width)
                assertTrue(p.width >= 8)
            }
        }
    }

    @Test fun minimumSideIsMeasuredInPixelsOnTheCheckedSource() {
        val crop = region("[100,100,180,180]")!!
        assertEquals(MobileClipRegion.Plan(10,10,18,18,1), crop.plan(100,100))
        assertNull(crop.plan(99,100))
        assertNull(crop.plan(100,99))
        assertNull(region("[0,0,1,1]")!!.plan(1280,720))
        assertNull(region("[0,0,1000,1000]")!!.plan(7,72))
        assertEquals(MobileClipRegion.Plan(0,0,8,8,1), region("[0,0,1000,1000]")!!.plan(8,8))
    }

    @Test fun decodeBudgetIsCheckedBeforeAllocatingBitmapAndOnlyForTheSelectedArea() {
        val full = region("[0,0,1000,1000]")!!
        assertNull(full.plan(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(full.plan(0, 100))
        assertNull(full.plan(4097, 4096))
        assertNull(full.plan(8193, 100))
        assertEquals(1, full.plan(2048, 1024)!!.sample)
        assertEquals(2, full.plan(2048, 1025)!!.sample)
        assertEquals(4, full.plan(4096, 4096)!!.sample)
        assertEquals(1, region("[250,250,500,500]")!!.plan(4096,4096)!!.sample)
    }

    @Test fun rejectBadOrOversizedInputBeforeCallingAndroidDecoder() {
        val crop = region("[0,0,500,500]")!!
        assertNull(crop.jpeg(byteArrayOf()))
        assertNull(crop.jpeg(jpeg.copyOf(5)))
        assertNull(crop.jpeg(ByteArray(524289).apply {
            this[0] = -1; this[1] = -40; this[lastIndex - 1] = -1; this[lastIndex] = -39
        }))
    }

    @Test fun oversizedEncodingCannotPublishEvenAValidLookingTruncatedPrefix() {
        val limit = ByteArray(512 * 1024).apply {
            this[0] = -1; this[1] = -40; this[lastIndex - 1] = -1; this[lastIndex] = -39
        }
        assertArrayEquals(limit, MobileClipRegion.boundedJpeg { _, out -> out.write(limit); true })
        val qualities = mutableListOf<Int>()
        val result = MobileClipRegion.boundedJpeg { quality, out ->
            qualities += quality
            if (qualities.size == 1) {
                out.write(limit)
                out.write(0)
            } else {
                out.write(jpeg)
            }
            true
        }
        assertArrayEquals(jpeg, result)
        assertEquals(2, qualities.size)
        assertTrue(qualities[1] < qualities[0])
        assertNull(MobileClipRegion.boundedJpeg { _, out -> out.write(limit); out.write(jpeg); true })
    }

    @Test fun failedOrMalformedCompressionProducesNoAttachment() {
        assertNull(MobileClipRegion.boundedJpeg { _, out -> out.write(jpeg); false })
        assertNull(MobileClipRegion.boundedJpeg { _, out -> out.write(jpeg.copyOf(4)); true })
        assertNull(MobileClipRegion.boundedJpeg { _, _ -> true })
    }
}
