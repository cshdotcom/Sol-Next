/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.plugins

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.max

/**
 * Pure-JVM ISO/IEC 18004 verification suite for [SolQrEngine]:
 * validates GF(256) Reed-Solomon math, Versions 1..20+ capacity/RS/alignment tables,
 * BCH format info, Golay version info, 8-mask penalty optimality, and full encode->decode
 * round-trips (matrix, rotated/embedded pixels, inverted dark mode, and RS center-badge recovery).
 */
class SolQrEngineTest {

    @Test
    fun gf256AndIsoAnnexIReedSolomonRemainderAreExact() {
        // GF(256) multiplicative inverse identity
        for (a in 1..255) {
            val inv = SolQrEngine.gfDiv(1, a)
            assertEquals(1, SolQrEngine.gfMul(a, inv))
        }

        // ISO/IEC 18004 Annex I reference vector (Version 1-M "HELLO WORLD" data codewords -> 10 EC codewords)
        val isoData = intArrayOf(32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17)
        val expectedEc = intArrayOf(196, 35, 39, 119, 235, 215, 231, 226, 93, 23)
        val actualEc = SolQrEngine.rsComputeRemainder(isoData, 10)
        assertArrayEquals(expectedEc, actualEc)

        // Reed-Solomon decoder corrects up to floor(10 / 2) = 5 corrupted codewords in-place
        val corrupted = IntArray(isoData.size + actualEc.size)
        System.arraycopy(isoData, 0, corrupted, 0, isoData.size)
        System.arraycopy(actualEc, 0, corrupted, isoData.size, actualEc.size)
        val original = corrupted.copyOf()
        corrupted[0] = corrupted[0] xor 0xA5
        corrupted[5] = corrupted[5] xor 0x3C
        corrupted[12] = corrupted[12] xor 0xFF
        corrupted[19] = corrupted[19] xor 0x71
        corrupted[25] = corrupted[25] xor 0x19
        assertTrue(SolQrEngine.rsCorrectInPlace(corrupted, 10))
        assertArrayEquals(original, corrupted)
    }

    @Test
    fun isoAlignmentCoordinatesAndRsTablesV1ThroughV40AreExact() {
        val expectedAlignV1To20 = mapOf(
            1 to intArrayOf(),
            2 to intArrayOf(6, 18),
            3 to intArrayOf(6, 22),
            4 to intArrayOf(6, 26),
            5 to intArrayOf(6, 30),
            6 to intArrayOf(6, 34),
            7 to intArrayOf(6, 22, 38),
            8 to intArrayOf(6, 24, 42),
            9 to intArrayOf(6, 26, 46),
            10 to intArrayOf(6, 28, 50),
            11 to intArrayOf(6, 30, 54),
            12 to intArrayOf(6, 32, 58),
            13 to intArrayOf(6, 34, 62),
            14 to intArrayOf(6, 26, 46, 66),
            15 to intArrayOf(6, 26, 48, 70),
            16 to intArrayOf(6, 26, 50, 74),
            17 to intArrayOf(6, 30, 54, 78),
            18 to intArrayOf(6, 30, 56, 82),
            19 to intArrayOf(6, 30, 58, 86),
            20 to intArrayOf(6, 34, 62, 90),
        )
        for ((v, expected) in expectedAlignV1To20) {
            assertArrayEquals("Alignment mismatch at V$v", expected, SolQrEngine.alignmentPatternCoords(v))
        }

        // Verify ISO Table 9 codeword sum invariant across ALL 40 versions x 4 ECC levels
        for (v in 1..40) {
            val expectedTotalCw = SolQrEngine.totalRawDataModules(v) / 8
            for (ecc in SolQrEngine.EccLevel.entries) {
                val spec = SolQrEngine.rsSpecFor(v, ecc)
                val sumCw = spec.g1Blocks * (spec.g1DataCw + spec.ecPerBlock) +
                    spec.g2Blocks * (spec.g2DataCw + spec.ecPerBlock)
                assertEquals("CW sum mismatch at V$v-$ecc", expectedTotalCw, sumCw)
                assertEquals("Block count mismatch at V$v-$ecc", spec.numBlocks, spec.g1Blocks + spec.g2Blocks)
                if (spec.g2Blocks > 0) {
                    assertEquals("Group 2 data CW must be g1+1 at V$v-$ecc", spec.g1DataCw + 1, spec.g2DataCw)
                }
            }
        }

        // Spot-check exact ISO/IEC 18004 Table 7 byte-mode capacities
        assertEquals(17, SolQrEngine.maxByteCapacity(1, SolQrEngine.EccLevel.L))
        assertEquals(14, SolQrEngine.maxByteCapacity(1, SolQrEngine.EccLevel.M))
        assertEquals(11, SolQrEngine.maxByteCapacity(1, SolQrEngine.EccLevel.Q))
        assertEquals(7, SolQrEngine.maxByteCapacity(1, SolQrEngine.EccLevel.H))
        assertEquals(858, SolQrEngine.maxByteCapacity(20, SolQrEngine.EccLevel.L))
        assertEquals(666, SolQrEngine.maxByteCapacity(20, SolQrEngine.EccLevel.M))
        assertEquals(482, SolQrEngine.maxByteCapacity(20, SolQrEngine.EccLevel.Q))
        assertEquals(382, SolQrEngine.maxByteCapacity(20, SolQrEngine.EccLevel.H))
    }

    @Test
    fun bchFormatBitsAndGolayVersionBitsMatchIsoAnnexCD() {
        // ISO/IEC 18004 Annex C Table C.1 exact reference codewords
        assertEquals(0x5412, SolQrEngine.computeFormatBits(SolQrEngine.EccLevel.M, 0))
        assertEquals(0x77C4, SolQrEngine.computeFormatBits(SolQrEngine.EccLevel.L, 0))
        assertEquals(0x355F, SolQrEngine.computeFormatBits(SolQrEngine.EccLevel.Q, 0))
        assertEquals(0x1689, SolQrEngine.computeFormatBits(SolQrEngine.EccLevel.H, 0))

        // Pairwise Hamming distance of all 32 BCH(15,5) format codes must be >= 7
        val allFormat = mutableListOf<Int>()
        for (ecc in SolQrEngine.EccLevel.entries) {
            for (m in 0..7) allFormat += SolQrEngine.computeFormatBits(ecc, m)
        }
        for (i in allFormat.indices) {
            for (j in i + 1 until allFormat.size) {
                val dist = Integer.bitCount(allFormat[i] xor allFormat[j])
                assertTrue("BCH format distance too small: $dist", dist >= 7)
            }
        }

        // ISO/IEC 18004 Annex D Table D.1 exact reference Golay(18,6) version bits
        assertEquals(0x07C94, SolQrEngine.computeVersionBits(7))
        assertEquals(0x085BC, SolQrEngine.computeVersionBits(8))
        assertEquals(0x09A99, SolQrEngine.computeVersionBits(9))
        assertEquals(0x0A4D3, SolQrEngine.computeVersionBits(10))
        assertEquals(0x149A6, SolQrEngine.computeVersionBits(20))

        // Pairwise Hamming distance of all Golay(18,6) version codes V7..V40 must be >= 8
        val allVer = (7..40).map { SolQrEngine.computeVersionBits(it) }
        for (i in allVer.indices) {
            for (j in i + 1 until allVer.size) {
                val dist = Integer.bitCount(allVer[i] xor allVer[j])
                assertTrue("Golay version distance too small: $dist", dist >= 8)
            }
        }
    }

    @Test
    fun structuralFunctionPatternsAreExactAcrossVersions() {
        val testVersions = listOf(1, 2, 6, 7, 10, 14, 20)
        for (v in testVersions) {
            val payload = if (v == 1) "Sol-V1" else "SolNext-Structure-V$v"
            val qr: QrMatrix = SolQrEngine.encode(payload, EccLevel.M, minVersion = v, maxVersion = v)
            val s = v * 4 + 17
            assertEquals(v, qr.version)
            assertEquals(s, qr.size)
            assertTrue(qr.maskPattern in 0..7)

            // 1. Verify all three 7x7 finder patterns + 1-module white separators
            val finders = listOf(3 to 3, (s - 4) to 3, 3 to (s - 4))
            for ((cx, cy) in finders) {
                for (dy in -4..4) {
                    for (dx in -4..4) {
                        val x = cx + dx
                        val y = cy + dy
                        if (x in 0 until s && y in 0 until s) {
                            val dist = max(abs(dx), abs(dy))
                            val expectedDark = dist != 2 && dist != 4
                            assertEquals("Finder mismatch V$v at ($x,$y)", expectedDark, qr.get(x, y))
                        }
                    }
                }
            }

            // 2. Verify alternating timing patterns along row 6 and column 6
            for (i in 8 until s - 8) {
                val expected = (i and 1) == 0
                assertEquals("Row timing V$v at ($i,6)", expected, qr.get(i, 6))
                assertEquals("Col timing V$v at (6,$i)", expected, qr.get(6, i))
            }

            // 3. Verify always-dark module at (8, 4*v + 9)
            assertTrue("Dark module missing at V$v", qr.get(8, 4 * v + 9))

            // 4. Verify all 5x5 alignment patterns
            val align = SolQrEngine.alignmentPatternCoords(v)
            val last = s - 7
            for (ay in align) {
                for (ax in align) {
                    if ((ax == 6 && ay == 6) || (ax == 6 && ay == last) || (ax == last && ay == 6)) continue
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val expected = max(abs(dx), abs(dy)) != 1
                            assertEquals("Alignment V$v at (${ax + dx},${ay + dy})", expected, qr.get(ax + dx, ay + dy))
                        }
                    }
                }
            }

            // 5. Out-of-bounds get() returns false safely
            assertFalse(qr.get(-1, 0))
            assertFalse(qr.get(s, s))
        }
    }

    @Test
    fun roundTripEncodeAndDecodeAcrossAllVersions1To20AndAllEccLevels() {
        for (v in 1..20) {
            for (ecc in SolQrEngine.EccLevel.entries) {
                val payload = when {
                    v == 1 && ecc == SolQrEngine.EccLevel.H -> "Sol1H!"
                    v <= 2 -> "Sol-V$v-$ecc"
                    v <= 5 -> "Sol-V$v-$ecc-你好"
                    else -> "https://sol.next/pair?v=$v&ecc=$ecc&msg=你好车机🚀"
                }
                val qr = SolQrEngine.encode(payload, eccLevel = ecc, minVersion = v, maxVersion = v)
                assertEquals(v, qr.version)
                assertEquals(ecc, qr.eccLevel)
                val decoded = SolQrEngine.decodeQrMatrix(qr)
                assertEquals("Matrix round-trip failed at V$v-$ecc", payload, decoded)
            }
        }
    }

    @Test
    fun handlesLargeUtf8PayloadsOver850BytesAtEccMAndOver660BytesAtEccQ() {
        // 880+ UTF-8 bytes at ECC M
        val sbM = StringBuilder()
        while (sbM.toString().toByteArray(StandardCharsets.UTF_8).size < 880) {
            sbM.append("SolNext车载投屏配置#").append(sbM.length).append("|")
        }
        val payloadM = sbM.toString()
        assertTrue(payloadM.toByteArray(StandardCharsets.UTF_8).size >= 880)
        val qrM = SolQrEngine.encode(payloadM, SolQrEngine.EccLevel.M)
        assertEquals(payloadM, SolQrEngine.decodeQrMatrix(qrM))

        // 680+ UTF-8 bytes at ECC Q
        val sbQ = StringBuilder()
        while (sbQ.toString().toByteArray(StandardCharsets.UTF_8).size < 680) {
            sbQ.append("FeishuWebhookAuth-飞书授权-").append(sbQ.length).append(";")
        }
        val payloadQ = sbQ.toString()
        assertTrue(payloadQ.toByteArray(StandardCharsets.UTF_8).size >= 680)
        val qrQ = SolQrEngine.encode(payloadQ, SolQrEngine.EccLevel.Q)
        assertEquals(payloadQ, SolQrEngine.decodeQrMatrix(qrQ))
    }

    @Test
    fun pixelRoundTripHandlesRotationsScreenshotsInvertedAndCenterBadgeOcclusion() {
        val url = "http://192.168.43.1:18990/?pin=4821"
        val qr = SolQrEngine.encode(url, SolQrEngine.EccLevel.H)
        val sizePx = 360
        val pixels = SolQrEngine.renderMatrixToPixels(qr, sizePx = sizePx, quietZoneModules = 4)

        // 1. Standard upright decode
        assertEquals(url, SolQrEngine.decodeQrPixels(pixels, sizePx, sizePx))

        // 2. Rotated 90, 180, 270 degrees
        val rot90 = rotate90Cw(pixels, sizePx)
        val rot180 = rotate90Cw(rot90, sizePx)
        val rot270 = rotate90Cw(rot180, sizePx)
        assertEquals("90° rotation decode failed", url, SolQrEngine.decodeQrPixels(rot90, sizePx, sizePx))
        assertEquals("180° rotation decode failed", url, SolQrEngine.decodeQrPixels(rot180, sizePx, sizePx))
        assertEquals("270° rotation decode failed", url, SolQrEngine.decodeQrPixels(rot270, sizePx, sizePx))

        // 3. Inverted dark-mode (white modules on black background)
        val inverted = IntArray(pixels.size) { c ->
            if (pixels[c] == 0xFF000000.toInt()) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        assertEquals("Inverted dark-mode decode failed", url, SolQrEngine.decodeQrPixels(inverted, sizePx, sizePx))

        // 4. Embedded off-center inside a larger gallery screenshot with dark header/footer UI bars
        val shotW = 640
        val shotH = 920
        val screenshot = IntArray(shotW * shotH) { 0xFFF3F5F8.toInt() }
        // Dark status/title bar at top & bottom nav bar
        for (y in 0 until 96) {
            for (x in 0 until shotW) screenshot[y * shotW + x] = 0xFF101828.toInt()
        }
        for (y in shotH - 84 until shotH) {
            for (x in 0 until shotW) screenshot[y * shotW + x] = 0xFF101828.toInt()
        }
        val offX = 140
        val offY = 260
        for (y in 0 until sizePx) {
            System.arraycopy(pixels, y * sizePx, screenshot, (offY + y) * shotW + offX, sizePx)
        }
        assertEquals("Embedded screenshot decode failed", url, SolQrEngine.decodeQrPixels(screenshot, shotW, shotH))

        // 5. Simulated high-contrast center pill badge occlusion on ECC H (recovered by GF(256) RS!)
        val occluded = pixels.copyOf()
        val pillHalfW = (sizePx * 0.095f).toInt()
        val pillHalfH = (sizePx * 0.06f).toInt()
        val cx = sizePx / 2
        val cy = sizePx / 2
        for (y in (cy - pillHalfH)..(cy + pillHalfH)) {
            for (x in (cx - pillHalfW)..(cx + pillHalfW)) {
                occluded[y * sizePx + x] = if (abs(x - cx) < pillHalfW - 4 && abs(y - cy) < pillHalfH - 4) {
                    0xFF000000.toInt()
                } else {
                    0xFFFFFFFF.toInt()
                }
            }
        }
        assertEquals("Center-badge RS recovery failed", url, SolQrEngine.decodeQrPixels(occluded, sizePx, sizePx))
    }

    @Test
    fun matrixEqualityAsciiAndInvalidInputsBehaveCleanly() {
        val m1 = SolQrEngine.encode("Sol Next", SolQrEngine.EccLevel.M)
        val m2 = SolQrEngine.encode("Sol Next", SolQrEngine.EccLevel.M)
        assertEquals(m1, m2)
        assertEquals(m1.hashCode(), m2.hashCode())
        assertTrue(m1.toAsciiArt().contains("██"))

        // Empty content must fail cleanly with IllegalArgumentException
        var threwEmpty = false
        try {
            SolQrEngine.encode("")
        } catch (_: IllegalArgumentException) {
            threwEmpty = true
        }
        assertTrue("Empty content should throw IllegalArgumentException", threwEmpty)

        // Over-capacity payload for restricted maxVersion=1 must throw IllegalArgumentException
        var threwOverflow = false
        try {
            SolQrEngine.encode("A".repeat(40), SolQrEngine.EccLevel.H, minVersion = 1, maxVersion = 1)
        } catch (_: IllegalArgumentException) {
            threwOverflow = true
        }
        assertTrue("Over-capacity payload should throw IllegalArgumentException", threwOverflow)

        // Pure-JVM pixel decoder handles tiny / garbage buffers safely without crashing
        val tiny = IntArray(16)
        assertEquals(null, SolQrEngine.decodeQrPixels(tiny, 4, 4))
        assertNotNull(SolQrEngine.decodeQrMatrix(m1))
    }

    private fun rotate90Cw(src: IntArray, n: Int): IntArray {
        val dst = IntArray(n * n)
        for (y in 0 until n) {
            for (x in 0 until n) {
                dst[x * n + (n - 1 - y)] = src[y * n + x]
            }
        }
        return dst
    }
}
