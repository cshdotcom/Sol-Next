/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.plugins

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive

/**
 * 100% Original, Zero-Dependency ISO/IEC 18004 QR Code Engine (Encoder, Styled Vector Renderer,
 * and Error-Correcting Decoder) built natively for Sol Next with zero external QR libraries.
 *
 * Highlights:
 * - **Pure JVM ISO/IEC 18004 Byte-Mode (UTF-8) Encoder** supporting **Versions 1..40** (covers
 *   Versions 1..20 plus extended dense symbols up to 2,953 bytes / 850+ bytes at ECC M / 660+ bytes
 *   at ECC Q) across all four ECC levels (`L`, `M`, `Q`, `H`).
 * - **Exact GF(256) (`0x11D`) Reed-Solomon** encoder & Group 1/Group 2 block interleaving.
 * - **All 8 ISO Mask Patterns (`0..7`)** evaluated with full `N1 + N2 + N3 + N4` penalty scoring,
 *   automatically selecting the lowest-penalty mask for maximum camera acquisition speed.
 * - **Exact 15-bit BCH Format Info** (`0x537` XOR `0x5412`) and **18-bit Golay Version Info**
 *   (`0x1F25`, Versions 7..40).
 * - **Superior Anti-Aliased Styled Canvas Renderer** (`renderStyledQrBitmap`) with rounded finder
 *   eyes, subtle rounded data modules, and optional high-contrast center pill badge (automatically
 *   upgrading ECC to `H` so center occlusion remains 100% camera-scannable).
 * - **Pure-Kotlin ISO/IEC 18004 QR Decoder** (`decodeQrMatrix`, `decodeQrPixels`, `decodeQrBitmap`)
 *   with adaptive block & Otsu binarization, `1:1:3:1:1` finder detection, 4-point projective
 *   homography & affine grid sampling, BCH/Golay metadata recovery, Berlekamp-Massey + Chien +
 *   Forney GF(256) Reed-Solomon error correction, and Numeric/Alphanumeric/Byte/ECI/Kanji decoding.
 */
object SolQrEngine {

    const val MIN_VERSION = 1
    const val MAX_VERSION = 40

    /** ISO/IEC 18004 Error Correction Levels and their 2-bit format indicators (Table 12). */
    enum class EccLevel(val formatBits: Int) {
        /** ~7% codeword recovery capacity. */
        L(0b01),

        /** ~15% codeword recovery capacity. */
        M(0b00),

        /** ~25% codeword recovery capacity. */
        Q(0b11),

        /** ~30% codeword recovery capacity (required for center-badge occlusion). */
        H(0b10),
        ;

        companion object {
            fun fromFormatBits(bits: Int): EccLevel = when (bits and 0b11) {
                0b01 -> L
                0b00 -> M
                0b11 -> Q
                0b10 -> H
                else -> M
            }
        }
    }

    /** Pure-JVM immutable QR symbol matrix (module `(x, y)` is dark when `get(x, y) == true`). */
    data class QrMatrix(
        val version: Int,
        val size: Int,
        val eccLevel: EccLevel,
        val maskPattern: Int,
        val modules: BooleanArray,
    ) {
        fun get(x: Int, y: Int): Boolean {
            if (x !in 0 until size || y !in 0 until size) return false
            return modules[y * size + x]
        }

        fun toAsciiArt(dark: String = "██", light: String = "  ", quietZone: Int = 2): String {
            val qz = quietZone.coerceAtLeast(0)
            val total = size + qz * 2
            val sb = StringBuilder(total * (total * 2 + 1))
            for (y in -qz until size + qz) {
                for (x in -qz until size + qz) {
                    sb.append(if (get(x, y)) dark else light)
                }
                if (y < size + qz - 1) sb.append('\n')
            }
            return sb.toString()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is QrMatrix) return false
            return version == other.version &&
                size == other.size &&
                eccLevel == other.eccLevel &&
                maskPattern == other.maskPattern &&
                modules.contentEquals(other.modules)
        }

        override fun hashCode(): Int {
            var result = version
            result = 31 * result + size
            result = 31 * result + eccLevel.hashCode()
            result = 31 * result + maskPattern
            result = 31 * result + modules.contentHashCode()
            return result
        }
    }

    // =============================================================================================
    // 1. Galois Field GF(256) Arithmetic (Primitive Polynomial x^8 + x^4 + x^3 + x^2 + 1 = 0x11D)
    // =============================================================================================

    private const val GF_PRIMITIVE = 0x11D
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    // Precomputed 32 valid 15-bit BCH format codewords indexed by `(eccFormatBits shl 3) or mask`.
    private val VALID_FORMAT_CODES = IntArray(32)

    // Precomputed 18-bit Golay version codewords for Versions 7..40.
    private val VALID_VERSION_CODES = IntArray(MAX_VERSION + 1)

    init {
        var v = 1
        for (i in 0 until 255) {
            GF_EXP[i] = v
            GF_EXP[i + 255] = v
            GF_LOG[v] = i
            v = v shl 1
            if ((v and 0x100) != 0) v = v xor GF_PRIMITIVE
        }
        for (data5 in 0 until 32) {
            VALID_FORMAT_CODES[data5] = computeFormatBitsRaw(data5)
        }
        for (ver in 7..MAX_VERSION) {
            VALID_VERSION_CODES[ver] = computeVersionBits(ver)
        }
    }

    internal fun gfMul(a: Int, b: Int): Int {
        val x = a and 0xFF
        val y = b and 0xFF
        return if (x == 0 || y == 0) 0 else GF_EXP[GF_LOG[x] + GF_LOG[y]]
    }

    internal fun gfDiv(a: Int, b: Int): Int {
        val x = a and 0xFF
        val y = b and 0xFF
        require(y != 0) { "Division by zero in GF(256)" }
        if (x == 0) return 0
        var diff = GF_LOG[x] - GF_LOG[y]
        if (diff < 0) diff += 255
        return GF_EXP[diff]
    }

    /** Generates Reed-Solomon generator polynomial `prod_{i=0..degree-1} (x - alpha^i)`. */
    internal fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val root = GF_EXP[i]
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    /** Computes `ecCount` Reed-Solomon remainder codewords for [data] in GF(256). */
    internal fun rsComputeRemainder(data: IntArray, ecCount: Int, gen: IntArray = rsGeneratorPoly(ecCount)): IntArray {
        val rem = IntArray(ecCount)
        for (b in data) {
            val factor = (b and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (factor != 0) {
                for (i in 0 until ecCount) {
                    rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
                }
            }
        }
        return rem
    }

    // =============================================================================================
    // 2. ISO/IEC 18004 Specification Tables (Versions 1..40, ECC L / M / Q / H)
    // =============================================================================================

    // Exact ISO/IEC 18004 Table 9: EC codewords per block, indexed by [eccOrdinal][version - 1].
    private val EC_CODEWORDS_PER_BLOCK: Array<IntArray> = arrayOf(
        // L
        intArrayOf(
            7, 10, 15, 20, 26, 18, 20, 24, 30, 18,
            20, 24, 26, 30, 22, 24, 28, 30, 28, 28,
            28, 28, 30, 30, 26, 28, 30, 30, 30, 30,
            30, 30, 30, 30, 30, 30, 30, 30, 30, 30,
        ),
        // M
        intArrayOf(
            10, 16, 26, 18, 24, 16, 18, 22, 22, 26,
            30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28,
            28, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        ),
        // Q
        intArrayOf(
            13, 22, 18, 26, 18, 24, 18, 22, 20, 24,
            28, 26, 24, 20, 30, 24, 28, 28, 26, 30,
            28, 30, 30, 30, 30, 28, 30, 30, 30, 30,
            30, 30, 30, 30, 30, 30, 30, 30, 30, 30,
        ),
        // H
        intArrayOf(
            17, 28, 22, 16, 22, 28, 26, 26, 24, 28,
            24, 28, 22, 24, 24, 30, 28, 28, 26, 28,
            30, 24, 30, 30, 30, 30, 30, 30, 30, 30,
            30, 30, 30, 30, 30, 30, 30, 30, 30, 30,
        ),
    )

    // Exact ISO/IEC 18004 Table 9: Total RS blocks (Group 1 + Group 2), indexed by [eccOrdinal][version - 1].
    private val NUM_RS_BLOCKS: Array<IntArray> = arrayOf(
        // L
        intArrayOf(
            1, 1, 1, 1, 1, 2, 2, 2, 2, 4,
            4, 4, 4, 4, 6, 6, 6, 6, 7, 8,
            8, 9, 9, 10, 12, 12, 12, 13, 14, 15,
            16, 17, 18, 19, 19, 20, 21, 22, 24, 25,
        ),
        // M
        intArrayOf(
            1, 1, 1, 2, 2, 4, 4, 4, 5, 5,
            5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29,
            31, 33, 35, 37, 38, 40, 43, 45, 47, 49,
        ),
        // Q
        intArrayOf(
            1, 1, 2, 2, 4, 4, 6, 6, 8, 8,
            8, 10, 12, 16, 12, 17, 16, 18, 21, 20,
            23, 23, 25, 27, 29, 34, 34, 35, 38, 40,
            43, 45, 48, 51, 53, 56, 59, 62, 65, 68,
        ),
        // H
        intArrayOf(
            1, 1, 2, 4, 4, 4, 5, 6, 8, 8,
            11, 11, 16, 16, 18, 16, 19, 21, 25, 25,
            25, 34, 30, 32, 35, 37, 40, 42, 45, 48,
            51, 54, 57, 60, 63, 66, 70, 74, 77, 81,
        ),
    )

    internal data class RsSpec(
        val totalCodewords: Int,
        val totalDataCodewords: Int,
        val ecPerBlock: Int,
        val numBlocks: Int,
        val g1Blocks: Int,
        val g1DataCw: Int,
        val g2Blocks: Int,
        val g2DataCw: Int,
    )

    internal fun rsSpecFor(version: Int, eccLevel: EccLevel): RsSpec {
        require(version in MIN_VERSION..MAX_VERSION) { "Unsupported QR version: $version" }
        val totalCw = totalRawDataModules(version) / 8
        val ec = EC_CODEWORDS_PER_BLOCK[eccLevel.ordinal][version - 1]
        val nb = NUM_RS_BLOCKS[eccLevel.ordinal][version - 1]
        val totalData = totalCw - ec * nb
        val g1Data = totalData / nb
        val g2Count = totalData % nb
        val g1Count = nb - g2Count
        val g2Data = if (g2Count > 0) g1Data + 1 else 0
        return RsSpec(
            totalCodewords = totalCw,
            totalDataCodewords = totalData,
            ecPerBlock = ec,
            numBlocks = nb,
            g1Blocks = g1Count,
            g1DataCw = g1Data,
            g2Blocks = g2Count,
            g2DataCw = g2Data,
        )
    }

    /** Exact number of non-function (data + EC + remainder) bit modules for [version]. */
    fun totalRawDataModules(version: Int): Int {
        require(version in MIN_VERSION..MAX_VERSION) { "Unsupported QR version: $version" }
        val s = version * 4 + 17
        var modules = s * s - 192 - 2 * (s - 16) - 31
        if (version >= 2) {
            val k = version / 7 + 2
            modules -= (k * k - 3) * 25 - 10 * (k - 2)
        }
        if (version >= 7) {
            modules -= 36
        }
        return modules
    }

    /** Exact ISO/IEC 18004 Annex E alignment pattern coordinates for [version] (`1..40`). */
    fun alignmentPatternCoords(version: Int): IntArray {
        require(version in MIN_VERSION..MAX_VERSION) { "Unsupported QR version: $version" }
        if (version == 1) return IntArray(0)
        val count = version / 7 + 2
        val step = if (version == 32) {
            26
        } else {
            ((version * 4 + count * 2 + 1) / (count * 2 - 2)) * 2
        }
        val coords = IntArray(count)
        coords[0] = 6
        var pos = version * 4 + 10
        for (i in count - 1 downTo 1) {
            coords[i] = pos
            pos -= step
        }
        return coords
    }

    /** Maximum UTF-8 byte-mode payload length for [version] and [eccLevel]. */
    fun maxByteCapacity(version: Int, eccLevel: EccLevel): Int {
        val spec = rsSpecFor(version, eccLevel)
        val headerBits = 4 + if (version <= 9) 8 else 16
        return (spec.totalDataCodewords * 8 - headerBits) / 8
    }

    /** Computes the 15-bit BCH format info codeword (`0x537` generator, masked with `0x5412`). */
    fun computeFormatBits(eccLevel: EccLevel, maskPattern: Int): Int {
        require(maskPattern in 0..7) { "Invalid QR mask pattern: $maskPattern" }
        return VALID_FORMAT_CODES[(eccLevel.formatBits shl 3) or maskPattern]
    }

    private fun computeFormatBitsRaw(data5: Int): Int {
        var rem = data5 shl 10
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) {
                rem = rem xor (0x537 shl (i - 10))
            }
        }
        return ((data5 shl 10) or rem) xor 0x5412
    }

    /** Computes the 18-bit Golay version info codeword (`0x1F25` generator) for Versions `7..40`. */
    fun computeVersionBits(version: Int): Int {
        require(version in 7..MAX_VERSION) { "Version info applies only to versions 7..$MAX_VERSION" }
        var rem = version shl 12
        for (i in 17 downTo 12) {
            if (((rem ushr i) and 1) != 0) {
                rem = rem xor (0x1F25 shl (i - 12))
            }
        }
        return (version shl 12) or rem
    }

    // =============================================================================================
    // 3. ISO/IEC 18004 Byte-Mode QR Encoder (Full Optimal Masking N1 + N2 + N3 + N4)
    // =============================================================================================

    /**
     * Encodes [content] as a standards-compliant ISO/IEC 18004 UTF-8 Byte-Mode [QrMatrix],
     * automatically choosing the smallest fitting QR version in `[minVersion, maxVersion]`
     * and the lowest-penalty mask pattern across all 8 ISO masks (`0..7`).
     */
    fun encode(
        content: String,
        eccLevel: EccLevel = EccLevel.M,
        minVersion: Int = MIN_VERSION,
        maxVersion: Int = MAX_VERSION,
    ): QrMatrix {
        require(content.isNotEmpty()) { "QR content must not be empty" }
        require(minVersion in MIN_VERSION..MAX_VERSION && maxVersion in minVersion..MAX_VERSION) {
            "Invalid version range: $minVersion..$maxVersion"
        }
        val payload = content.toByteArray(StandardCharsets.UTF_8)
        var chosenVersion = -1
        for (v in minVersion..maxVersion) {
            if (payload.size <= maxByteCapacity(v, eccLevel)) {
                chosenVersion = v
                break
            }
        }
        require(chosenVersion != -1) {
            "Payload of ${payload.size} UTF-8 bytes exceeds QR v$maxVersion-$eccLevel capacity " +
                "(${maxByteCapacity(maxVersion, eccLevel)} bytes)"
        }
        return encodeBytesAtVersion(payload, chosenVersion, eccLevel)
    }

    private fun encodeBytesAtVersion(payload: ByteArray, version: Int, eccLevel: EccLevel): QrMatrix {
        val spec = rsSpecFor(version, eccLevel)
        val dataCodewords = buildByteModeDataCodewords(payload, version, spec.totalDataCodewords)
        val interleaved = buildInterleavedCodewords(dataCodewords, spec)

        val size = version * 4 + 17
        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)
        placeFunctionPatterns(baseModules, isFunction, version, size)
        placeDataCodewords(baseModules, isFunction, size, interleaved)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = BooleanArray(0)

        for (mask in 0..7) {
            val candidate = baseModules.copyOf()
            applyMask(candidate, isFunction, size, mask)
            writeFormatBits(candidate, size, eccLevel, mask)
            val score = computePenalty(candidate, size)
            if (score < bestPenalty) {
                bestPenalty = score
                bestMask = mask
                bestModules = candidate
            }
        }

        return QrMatrix(
            version = version,
            size = size,
            eccLevel = eccLevel,
            maskPattern = bestMask,
            modules = bestModules,
        )
    }

    private fun buildByteModeDataCodewords(payload: ByteArray, version: Int, totalDataCw: Int): IntArray {
        val capacityBits = totalDataCw * 8
        val bitBuf = BitWriter(capacityBits)
        // Mode indicator: Byte mode = 0100
        bitBuf.appendBits(0b0100, 4)
        // Character count indicator: 8 bits (v1..9) or 16 bits (v10..40)
        val countBits = if (version <= 9) 8 else 16
        bitBuf.appendBits(payload.size, countBits)
        for (b in payload) {
            bitBuf.appendBits(b.toInt() and 0xFF, 8)
        }
        // Terminator (up to 4 zero bits)
        val termBits = min(4, capacityBits - bitBuf.bitLength)
        bitBuf.appendBits(0, termBits)
        // Byte alignment padding zeros
        val padZeroBits = (8 - (bitBuf.bitLength and 7)) and 7
        bitBuf.appendBits(0, padZeroBits)

        val codewords = IntArray(totalDataCw)
        val byteLen = bitBuf.bitLength / 8
        for (i in 0 until byteLen) {
            codewords[i] = bitBuf.getByte(i)
        }
        // Alternating ISO pad bytes 0xEC, 0x11
        var padIdx = 0
        for (i in byteLen until totalDataCw) {
            codewords[i] = if ((padIdx and 1) == 0) 0xEC else 0x11
            padIdx++
        }
        return codewords
    }

    private fun buildInterleavedCodewords(dataCodewords: IntArray, spec: RsSpec): IntArray {
        val gen = rsGeneratorPoly(spec.ecPerBlock)
        val dataBlocks = Array(spec.numBlocks) { IntArray(0) }
        val ecBlocks = Array(spec.numBlocks) { IntArray(0) }

        var offset = 0
        for (b in 0 until spec.numBlocks) {
            val blockDataLen = if (b < spec.g1Blocks) spec.g1DataCw else spec.g2DataCw
            val block = IntArray(blockDataLen)
            System.arraycopy(dataCodewords, offset, block, 0, blockDataLen)
            offset += blockDataLen
            dataBlocks[b] = block
            ecBlocks[b] = rsComputeRemainder(block, spec.ecPerBlock, gen)
        }

        val out = IntArray(spec.totalCodewords)
        var outIdx = 0
        val maxDataLen = if (spec.g2Blocks > 0) spec.g2DataCw else spec.g1DataCw
        for (i in 0 until maxDataLen) {
            for (b in 0 until spec.numBlocks) {
                val blk = dataBlocks[b]
                if (i < blk.size) out[outIdx++] = blk[i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.numBlocks) {
                out[outIdx++] = ecBlocks[b][i]
            }
        }
        return out
    }

    private fun placeFunctionPatterns(
        modules: BooleanArray,
        isFunction: BooleanArray,
        version: Int,
        size: Int,
    ) {
        fun setFn(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                val idx = y * size + x
                modules[idx] = dark
                isFunction[idx] = true
            }
        }

        // 1. Timing patterns (row 6 and column 6)
        for (i in 0 until size) {
            val dark = (i and 1) == 0
            setFn(6, i, dark)
            setFn(i, 6, dark)
        }

        // 2. Three 7x7 finder patterns + 1-module white separators
        val finderCenters = arrayOf(
            intArrayOf(3, 3),
            intArrayOf(size - 4, 3),
            intArrayOf(3, size - 4),
        )
        for (c in finderCenters) {
            val cx = c[0]
            val cy = c[1]
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = max(abs(dx), abs(dy))
                    setFn(cx + dx, cy + dy, dist != 2 && dist != 4)
                }
            }
        }

        // 3. Alignment patterns (5x5) for Versions 2..40
        val align = alignmentPatternCoords(version)
        val lastAlign = size - 7
        for (ay in align) {
            for (ax in align) {
                if ((ax == 6 && ay == 6) ||
                    (ax == 6 && ay == lastAlign) ||
                    (ax == lastAlign && ay == 6)
                ) {
                    continue
                }
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        setFn(ax + dx, ay + dy, max(abs(dx), abs(dy)) != 1)
                    }
                }
            }
        }

        // 4. Reserve format information modules + dark module (8, 4*V + 9 = size - 8)
        for (i in 0..8) {
            if (i != 6) {
                setFn(8, i, false)
                setFn(i, 8, false)
            }
        }
        for (i in 0 until 8) {
            setFn(size - 1 - i, 8, false)
            setFn(8, size - 1 - i, false)
        }
        setFn(8, size - 8, true)

        // 5. 18-bit Golay Version Information (Versions 7..40)
        if (version >= 7) {
            val vBits = VALID_VERSION_CODES[version]
            for (i in 0 until 18) {
                val bit = ((vBits ushr i) and 1) != 0
                val a = i / 3
                val b = size - 11 + (i % 3)
                setFn(a, b, bit) // Bottom-left 6x3
                setFn(b, a, bit) // Top-right 3x6
            }
        }
    }

    private fun placeDataCodewords(
        modules: BooleanArray,
        isFunction: BooleanArray,
        size: Int,
        codewords: IntArray,
    ) {
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5 // Skip vertical timing pattern column
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val x = right - dx
                    val idx = y * size + x
                    if (!isFunction[idx]) {
                        val bit = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false // ISO remainder bits (masked along with data)
                        }
                        bitIdx++
                        modules[idx] = bit
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun maskCondition(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> ((y + x) and 1) == 0
        1 -> (y and 1) == 0
        2 -> (x % 3) == 0
        3 -> ((y + x) % 3) == 0
        4 -> (((y / 2) + (x / 3)) and 1) == 0
        5 -> ((y * x) and 1) + ((y * x) % 3) == 0
        6 -> ((((y * x) and 1) + ((y * x) % 3)) and 1) == 0
        7 -> ((((y + x) and 1) + ((y * x) % 3)) and 1) == 0
        else -> false
    }

    private fun applyMask(modules: BooleanArray, isFunction: BooleanArray, size: Int, mask: Int) {
        for (y in 0 until size) {
            val rowOff = y * size
            for (x in 0 until size) {
                val idx = rowOff + x
                if (!isFunction[idx] && maskCondition(mask, x, y)) {
                    modules[idx] = !modules[idx]
                }
            }
        }
    }

    private fun writeFormatBits(modules: BooleanArray, size: Int, eccLevel: EccLevel, mask: Int) {
        val bits = computeFormatBits(eccLevel, mask)
        // Copy 1 (around top-left finder): MSB at (0, 8) -> LSB at (8, 0)
        for (i in 0 until 6) modules[8 * size + i] = ((bits ushr (14 - i)) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
        for (i in 0 until 6) modules[(5 - i) * size + 8] = ((bits ushr (5 - i)) and 1) != 0

        // Copy 2 (bottom-left vertical + top-right horizontal): MSB at (8, size-1) -> LSB at (size-1, 8)
        for (i in 0 until 7) {
            modules[(size - 1 - i) * size + 8] = ((bits ushr (14 - i)) and 1) != 0
        }
        modules[(size - 8) * size + 8] = true // Always-dark module
        for (i in 0 until 8) {
            modules[8 * size + (size - 8 + i)] = ((bits ushr (7 - i)) and 1) != 0
        }
    }

    /** Computes full ISO/IEC 18004 Table 11 penalty (`N1 + N2 + N3 + N4`) for a masked symbol. */
    fun computePenalty(modules: BooleanArray, size: Int): Int {
        var penalty = 0

        // Rule N1: 5+ consecutive same-color modules in rows & columns -> 3 + (run - 5) = run - 2
        for (y in 0 until size) {
            val rowOff = y * size
            var runColor = modules[rowOff]
            var runLen = 1
            for (x in 1 until size) {
                val c = modules[rowOff + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += runLen - 2
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += runLen - 2
        }
        for (x in 0 until size) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += runLen - 2
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += runLen - 2
        }

        // Rule N2: Every 2x2 same-color block adds 3
        for (y in 0 until size - 1) {
            val r0 = y * size
            val r1 = r0 + size
            for (x in 0 until size - 1) {
                val c = modules[r0 + x]
                if (c == modules[r0 + x + 1] && c == modules[r1 + x] && c == modules[r1 + x + 1]) {
                    penalty += 3
                }
            }
        }

        // Rule N3: 11-module finder-like pattern `10111010000` or `00001011101` in rows & cols (+40 each)
        val pat1 = 0b10111010000
        val pat2 = 0b00001011101
        val winMask = (1 shl 11) - 1
        for (y in 0 until size) {
            val rowOff = y * size
            var bits = 0
            for (x in 0 until size) {
                bits = ((bits shl 1) or if (modules[rowOff + x]) 1 else 0) and winMask
                if (x >= 10 && (bits == pat1 || bits == pat2)) penalty += 40
            }
        }
        for (x in 0 until size) {
            var bits = 0
            for (y in 0 until size) {
                bits = ((bits shl 1) or if (modules[y * size + x]) 1 else 0) and winMask
                if (y >= 10 && (bits == pat1 || bits == pat2)) penalty += 40
            }
        }

        // Rule N4: Dark module balance deviation from 50% in 5% steps (+10 per 5% band)
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = size * size
        val k = abs(darkCount * 20 - total * 10) / total
        penalty += k * 10

        return penalty
    }

    // =============================================================================================
    // 4. Superior Visual Rendering (Anti-Aliased Rounded Eyes, Rounded Modules, Center Pill Badge)
    // =============================================================================================

    /**
     * Renders a crisp, camera-optimized QR code [Bitmap] via Android [Canvas]:
     * - Automatically upgrades [eccLevel] to [EccLevel.H] whenever [centerLabel] is non-blank so
     *   the center badge stays well inside the 30% Reed-Solomon recovery budget.
     * - When [roundedStyle] is `true`, draws smooth concentric rounded finder eyes (preserving the
     *   exact `1:1:3:1:1` horizontal/vertical/diagonal scan profile) and subtly rounded data modules.
     */
    fun renderStyledQrBitmap(
        content: String,
        sizePx: Int = 640,
        eccLevel: EccLevel = EccLevel.M,
        quietZoneModules: Int = 4,
        foregroundColor: Int = Color.BLACK,
        backgroundColor: Int = Color.WHITE,
        roundedStyle: Boolean = true,
        centerLabel: String = "",
    ): Bitmap? {
        val clean = content.trim()
        if (clean.isEmpty() || sizePx <= 0) return null
        val badgeText = centerLabel.trim().take(8)
        val effectiveEcc = if (badgeText.isNotEmpty()) EccLevel.H else eccLevel
        val matrix = runCatching { encode(clean, effectiveEcc) }.getOrNull() ?: return null

        return runCatching {
            val qz = quietZoneModules.coerceAtLeast(1)
            val totalModules = matrix.size + qz * 2
            val modulePx = sizePx.toFloat() / totalModules.toFloat()
            val origin = (sizePx - matrix.size * modulePx) * 0.5f

            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(backgroundColor)

            val useRounded = roundedStyle && modulePx >= 3.2f
            val fgPaint = Paint(if (useRounded) Paint.ANTI_ALIAS_FLAG else 0).apply {
                color = foregroundColor
                style = Paint.Style.FILL
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = backgroundColor
                style = Paint.Style.FILL
            }

            val rect = RectF()
            val s = matrix.size
            val moduleInset = if (useRounded) modulePx * 0.02f else 0f
            val moduleRadius = if (useRounded) modulePx * 0.22f else 0f
            val crispOverlap = if (useRounded) 0f else 0.35f

            // 1. Draw all data / alignment / timing / format / version modules (skip 3 finder 7x7 areas when rounded)
            for (y in 0 until s) {
                for (x in 0 until s) {
                    if (!matrix.get(x, y)) continue
                    if (useRounded && isInsideFinderBox(x, y, s)) continue
                    val left = origin + x * modulePx + moduleInset
                    val top = origin + y * modulePx + moduleInset
                    val right = origin + (x + 1) * modulePx - moduleInset + crispOverlap
                    val bottom = origin + (y + 1) * modulePx - moduleInset + crispOverlap
                    rect.set(left, top, right, bottom)
                    if (useRounded) {
                        canvas.drawRoundRect(rect, moduleRadius, moduleRadius, fgPaint)
                    } else {
                        canvas.drawRect(rect, fgPaint)
                    }
                }
            }

            // 2. Draw crisp concentric rounded finder eyes preserving exact outer corners & 1:1:3:1:1 scan profile
            if (useRounded) {
                val finderOrigins = arrayOf(
                    intArrayOf(0, 0),
                    intArrayOf(s - 7, 0),
                    intArrayOf(0, s - 7),
                )
                for (f in finderOrigins) {
                    val fx = origin + f[0] * modulePx
                    val fy = origin + f[1] * modulePx
                    // Outer 7x7 dark ring (gentle rounding keeps strict tangent geometry for all camera scanners)
                    rect.set(fx, fy, fx + 7f * modulePx, fy + 7f * modulePx)
                    canvas.drawRoundRect(rect, modulePx * 0.38f, modulePx * 0.38f, fgPaint)
                    // Inner 5x5 light cutout
                    rect.set(fx + modulePx, fy + modulePx, fx + 6f * modulePx, fy + 6f * modulePx)
                    canvas.drawRoundRect(rect, modulePx * 0.30f, modulePx * 0.30f, bgPaint)
                    // Core 3x3 dark pupil (smooth pill-rounded center dot)
                    rect.set(fx + 2f * modulePx, fy + 2f * modulePx, fx + 5f * modulePx, fy + 5f * modulePx)
                    canvas.drawRoundRect(rect, modulePx * 0.58f, modulePx * 0.58f, fgPaint)
                }
            }

            // 3. Optional high-contrast center pill badge (strictly bounded within ECC H recovery budget)
            if (badgeText.isNotEmpty()) {
                val qrInnerPx = s * modulePx
                val maxPillW = qrInnerPx * 0.27f
                val maxPillH = qrInnerPx * 0.165f
                val centerX = sizePx * 0.5f
                val centerY = sizePx * 0.5f

                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = backgroundColor
                    typeface = Typeface.DEFAULT_BOLD
                    textAlign = Paint.Align.CENTER
                    textSize = (maxPillH * 0.58f).coerceAtLeast(10f)
                }
                val hPad = maxPillH * 0.36f
                val rawTextW = textPaint.measureText(badgeText)
                val maxTextW = (maxPillW - hPad * 2f).coerceAtLeast(12f)
                if (rawTextW > maxTextW && rawTextW > 0f) {
                    textPaint.textSize = (textPaint.textSize * (maxTextW / rawTextW)).coerceAtLeast(8f)
                }
                val measuredW = textPaint.measureText(badgeText)
                val pillW = (measuredW + hPad * 2f).coerceIn(maxPillH * 1.25f, maxPillW)
                val pillH = maxPillH
                val haloPad = (modulePx * 0.55f).coerceIn(2f, pillH * 0.18f)

                // Outer background halo separating pill cleanly from dark data modules
                rect.set(
                    centerX - pillW * 0.5f - haloPad,
                    centerY - pillH * 0.5f - haloPad,
                    centerX + pillW * 0.5f + haloPad,
                    centerY + pillH * 0.5f + haloPad,
                )
                canvas.drawRoundRect(rect, (pillH + haloPad * 2f) * 0.5f, (pillH + haloPad * 2f) * 0.5f, bgPaint)

                // Inner high-contrast pill
                rect.set(
                    centerX - pillW * 0.5f,
                    centerY - pillH * 0.5f,
                    centerX + pillW * 0.5f,
                    centerY + pillH * 0.5f,
                )
                canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, fgPaint)

                // Vertically centered label text
                val fm = textPaint.fontMetrics
                val baselineY = centerY - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(badgeText, centerX, baselineY, textPaint)
            }

            bitmap
        }.getOrNull()
    }

    /** Pure-JVM pixel rasterizer (ARGB `IntArray`) for tests and headless pipelines. */
    fun renderMatrixToPixels(
        matrix: QrMatrix,
        sizePx: Int,
        quietZoneModules: Int = 4,
        foregroundColor: Int = 0xFF000000.toInt(),
        backgroundColor: Int = 0xFFFFFFFF.toInt(),
    ): IntArray {
        require(sizePx > 0) { "sizePx must be positive" }
        val qz = quietZoneModules.coerceAtLeast(1)
        val totalModules = matrix.size + qz * 2
        val pixels = IntArray(sizePx * sizePx) { backgroundColor }
        val scale = sizePx.toDouble() / totalModules.toDouble()
        for (py in 0 until sizePx) {
            val my = (py / scale).toInt() - qz
            if (my !in 0 until matrix.size) continue
            val rowOff = py * sizePx
            for (px in 0 until sizePx) {
                val mx = (px / scale).toInt() - qz
                if (mx in 0 until matrix.size && matrix.get(mx, my)) {
                    pixels[rowOff + px] = foregroundColor
                }
            }
        }
        return pixels
    }

    private fun isInsideFinderBox(x: Int, y: Int, size: Int): Boolean {
        val topLeft = x < 7 && y < 7
        val topRight = x >= size - 7 && y < 7
        val bottomLeft = x < 7 && y >= size - 7
        return topLeft || topRight || bottomLeft
    }

    // =============================================================================================
    // 5. Zero-Dependency ISO/IEC 18004 QR Decoder (Berlekamp-Massey + Chien + Forney RS Recovery)
    // =============================================================================================

    /** Decodes a [QrMatrix] directly via ISO/IEC 18004 format/version recovery, unmasking, and GF(256) RS. */
    fun decodeQrMatrix(matrix: QrMatrix): String? = decodeRawGrid(matrix.modules, matrix.size)

    /** Decodes a QR code from an Android [Bitmap] completely offline with zero external libraries. */
    fun decodeQrBitmap(bitmap: Bitmap): String? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return decodeQrPixels(pixels, w, h)
    }

    // At most two additional scans on the shared scheduler.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val passiveWorkers by lazy { Dispatchers.IO.limitedParallelism(2) }

    /** Takes ownership of an exact-size ARGB copy. Failures must abort screen delivery. */
    internal suspend fun containsPassiveQrInPlace(pixels: IntArray, width: Int, height: Int): Boolean {
        val parent = currentCoroutineContext()
        parent.ensureActive()
        require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
        if (width < 21 || height < 21) return false
        // Use the same luma formula as decodeQrPixels, without another full-size IntArray.
        for (i in pixels.indices) {
            if ((i and 65535) == 0) parent.ensureActive()
            val c = pixels[i]
            pixels[i] = (306 * ((c ushr 16) and 255) + 601 * ((c ushr 8) and 255) + 117 * (c and 255)) ushr 10
        }
        // From here luma and hybrid are immutable. Joining all children propagates
        // cancellation and decoder errors before the caller can release the frame.
        return coroutineScope {
            ensureActive()
            val otsu = async(passiveWorkers) {
                val bits = binarizeOtsu(pixels, width, height)
                ensureActive()
                decodeBinarizedImage(bits, width, height) != null
            }
            val hybrid = binarizeHybrid(pixels, width, height)
            ensureActive()
            val inverted = async(passiveWorkers) {
                val bits = BooleanArray(hybrid.size) { !hybrid[it] }
                ensureActive()
                decodeBinarizedImage(bits, width, height) != null
            }
            val normalFound = decodeBinarizedImage(hybrid, width, height) != null
            val otsuFound = otsu.await()
            val invertedFound = inverted.await()
            ensureActive()
            normalFound || otsuFound || invertedFound
        }
    }

    /**
     * Pure-JVM QR image decoder from ARGB [pixels] (`width * height`).
     * Supports arbitrary rotation (`0°/90°/180°/270°`), mild perspective distortion (via 4-point
     * alignment homography), gallery screenshots containing surrounding UI, dark-mode inverted QRs,
     * and full GF(256) Reed-Solomon error correction (including center-badge occlusion recovery).
     */
    fun decodeQrPixels(pixels: IntArray, width: Int, height: Int): String? {
        if (width < 21 || height < 21 || pixels.size < width * height) return null
        val luma = IntArray(width * height)
        for (i in 0 until width * height) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            luma[i] = (306 * r + 601 * g + 117 * b) ushr 10
        }

        // Strategy 0: Hybrid block min/max adaptive binarizer (handles lighting gradients & screenshots)
        val hybrid = binarizeHybrid(luma, width, height)
        decodeBinarizedImage(hybrid, width, height)?.let { return it }

        // Strategy 1: Global Otsu binarizer (optimal for crisp digital/rendered QR screenshots)
        val otsu = binarizeOtsu(luma, width, height)
        decodeBinarizedImage(otsu, width, height)?.let { return it }

        // Strategy 2: Inverted polarity (white-on-black dark-mode QR codes)
        val inverted = BooleanArray(hybrid.size) { !hybrid[it] }
        return decodeBinarizedImage(inverted, width, height)
    }

    private fun binarizeOtsu(luma: IntArray, width: Int, height: Int): BooleanArray {
        val hist = IntArray(256)
        for (v in luma) hist[v]++
        val total = width * height
        var sumAll = 0.0
        for (t in 0..255) sumAll += t * hist[t]

        var sumB = 0.0
        var wB = 0
        var maxVar = -1.0
        var threshold = 128
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val diff = mB - mF
            val between = wB.toDouble() * wF.toDouble() * diff * diff
            if (between > maxVar) {
                maxVar = between
                threshold = t
            }
        }
        return BooleanArray(total) { luma[it] <= threshold }
    }

    private fun binarizeHybrid(luma: IntArray, width: Int, height: Int): BooleanArray {
        val blockSize = 8
        val bxCount = (width + blockSize - 1) / blockSize
        val byCount = (height + blockSize - 1) / blockSize
        if (bxCount < 5 || byCount < 5) return binarizeOtsu(luma, width, height)

        val blockThresh = IntArray(bxCount * byCount)
        val minDynamicRange = 24

        for (by in 0 until byCount) {
            val yStart = min(by * blockSize, height - blockSize).coerceAtLeast(0)
            val yEnd = min(yStart + blockSize, height)
            for (bx in 0 until bxCount) {
                val xStart = min(bx * blockSize, width - blockSize).coerceAtLeast(0)
                val xEnd = min(xStart + blockSize, width)
                var sum = 0
                var minV = 255
                var maxV = 0
                var count = 0
                for (y in yStart until yEnd) {
                    val rowOff = y * width
                    for (x in xStart until xEnd) {
                        val v = luma[rowOff + x]
                        sum += v
                        if (v < minV) minV = v
                        if (v > maxV) maxV = v
                        count++
                    }
                }
                var avg = if (count > 0) sum / count else 128
                if (maxV - minV <= minDynamicRange) {
                    avg = if (minV < 128) min(255, minV + 16) else minV / 2
                    if (by > 0 && bx > 0) {
                        val neighborAvg = (
                            blockThresh[(by - 1) * bxCount + bx] +
                                2 * blockThresh[by * bxCount + (bx - 1)] +
                                blockThresh[(by - 1) * bxCount + (bx - 1)]
                            ) / 4
                        if (minV < neighborAvg) avg = neighborAvg
                    }
                }
                blockThresh[by * bxCount + bx] = avg
            }
        }

        val out = BooleanArray(width * height)
        for (by in 0 until byCount) {
            val cy = by.coerceIn(2, byCount - 3)
            val yStart = by * blockSize
            val yEnd = min(yStart + blockSize, height)
            for (bx in 0 until bxCount) {
                val cx = bx.coerceIn(2, bxCount - 3)
                var tSum = 0
                for (dy in -2..2) {
                    val row = (cy + dy) * bxCount
                    for (dx in -2..2) {
                        tSum += blockThresh[row + cx + dx]
                    }
                }
                val thresh = tSum / 25
                val xStart = bx * blockSize
                val xEnd = min(xStart + blockSize, width)
                for (y in yStart until yEnd) {
                    val rowOff = y * width
                    for (x in xStart until xEnd) {
                        out[rowOff + x] = luma[rowOff + x] <= thresh
                    }
                }
            }
        }
        return out
    }

    private data class FinderCandidate(
        var cx: Double,
        var cy: Double,
        var moduleSize: Double,
        var count: Int,
    )

    private fun decodeBinarizedImage(bits: BooleanArray, width: Int, height: Int): String? {
        val candidates = detectFinderPatterns(bits, width, height)
        if (candidates.size < 3) return null

        val top = candidates.sortedByDescending { it.count }.take(12)
        data class TripleCand(
            val tl: FinderCandidate,
            val tr: FinderCandidate,
            val bl: FinderCandidate,
            val score: Double,
        )

        val triples = mutableListOf<TripleCand>()
        for (i in 0 until top.size) {
            for (j in i + 1 until top.size) {
                for (k in j + 1 until top.size) {
                    val a = top[i]
                    val b = top[j]
                    val c = top[k]
                    val minU = min(a.moduleSize, min(b.moduleSize, c.moduleSize))
                    val maxU = max(a.moduleSize, max(b.moduleSize, c.moduleSize))
                    if (maxU > minU * 1.55) continue

                    val dAB = hypot(a.cx - b.cx, a.cy - b.cy)
                    val dBC = hypot(b.cx - c.cx, b.cy - c.cy)
                    val dCA = hypot(c.cx - a.cx, c.cy - a.cy)
                    val tl: FinderCandidate
                    val p1: FinderCandidate
                    val p2: FinderCandidate
                    val leg1: Double
                    val leg2: Double
                    val hyp: Double
                    when {
                        dAB >= dBC && dAB >= dCA -> {
                            tl = c; p1 = a; p2 = b; leg1 = dCA; leg2 = dBC; hyp = dAB
                        }
                        dBC >= dAB && dBC >= dCA -> {
                            tl = a; p1 = b; p2 = c; leg1 = dAB; leg2 = dCA; hyp = dBC
                        }
                        else -> {
                            tl = b; p1 = a; p2 = c; leg1 = dAB; leg2 = dBC; hyp = dCA
                        }
                    }
                    if (leg1 < 10.0 || leg2 < 10.0) continue
                    val legRatio = max(leg1, leg2) / min(leg1, leg2)
                    if (legRatio > 1.30) continue
                    val idealHyp = sqrt(leg1 * leg1 + leg2 * leg2)
                    val hypRatio = hyp / idealHyp
                    if (hypRatio !in 0.82..1.20) continue

                    // Cross product in screen coords (x right, y down): (TR - TL) x (BL - TL) > 0
                    val cross = (p1.cx - tl.cx) * (p2.cy - tl.cy) - (p1.cy - tl.cy) * (p2.cx - tl.cx)
                    val tr = if (cross > 0.0) p1 else p2
                    val bl = if (cross > 0.0) p2 else p1

                    val geomError = abs(legRatio - 1.0) + abs(hypRatio - 1.0)
                    val score = (a.count + b.count + c.count).toDouble() / (1.0 + geomError * 12.0)
                    triples += TripleCand(tl, tr, bl, score)
                }
            }
        }

        triples.sortByDescending { it.score }
        for (triple in triples.take(4)) {
            decodeFromFinderTriple(bits, width, height, triple.tl, triple.tr, triple.bl)?.let { return it }
        }
        return null
    }

    private fun detectFinderPatterns(bits: BooleanArray, width: Int, height: Int): List<FinderCandidate> {
        val candidates = mutableListOf<FinderCandidate>()
        val rowSkip = (min(width, height) / 180).coerceIn(1, 3)
        val counts = IntArray(5)

        var y = 0
        while (y < height) {
            counts.fill(0)
            var state = 0
            val rowOff = y * width
            for (x in 0 until width) {
                if (bits[rowOff + x]) {
                    if ((state and 1) == 1) state++
                    counts[state]++
                } else {
                    if ((state and 1) == 0) {
                        if (state == 4) {
                            if (matchesFinderRatio(counts)) {
                                confirmAndClusterFinder(bits, width, height, counts, y, x, candidates)
                                counts.fill(0)
                                state = 0
                            } else {
                                counts[0] = counts[2]
                                counts[1] = counts[3]
                                counts[2] = counts[4]
                                counts[3] = 1
                                counts[4] = 0
                                state = 3
                            }
                        } else {
                            state++
                            counts[state]++
                        }
                    } else {
                        counts[state]++
                    }
                }
            }
            if (state == 4 && matchesFinderRatio(counts)) {
                confirmAndClusterFinder(bits, width, height, counts, y, width, candidates)
            }
            y += rowSkip
        }
        return candidates
    }

    private fun matchesFinderRatio(c: IntArray): Boolean {
        val total = c[0] + c[1] + c[2] + c[3] + c[4]
        if (total < 7) return false
        val unit = total / 7.0
        val maxVar = unit * 0.55
        return abs(unit - c[0]) < maxVar &&
            abs(unit - c[1]) < maxVar &&
            abs(3.0 * unit - c[2]) < 3.0 * maxVar &&
            abs(unit - c[3]) < maxVar &&
            abs(unit - c[4]) < maxVar
    }

    private fun confirmAndClusterFinder(
        bits: BooleanArray,
        width: Int,
        height: Int,
        rowCounts: IntArray,
        row: Int,
        endCol: Int,
        out: MutableList<FinderCandidate>,
    ) {
        val rowTotal = rowCounts[0] + rowCounts[1] + rowCounts[2] + rowCounts[3] + rowCounts[4]
        val initCx = endCol - rowCounts[4] - rowCounts[3] - rowCounts[2] * 0.5
        val cxInt = initCx.roundToInt().coerceIn(0, width - 1)
        val maxCount = rowCounts[2]

        val cy = crossCheckVertical(bits, width, height, row, cxInt, maxCount, rowTotal)
        if (cy.isNaN()) return
        val cyInt = cy.roundToInt().coerceIn(0, height - 1)

        val cx = crossCheckHorizontal(bits, width, height, cxInt, cyInt, maxCount, rowTotal)
        if (cx.isNaN()) return

        if (!crossCheckDiagonal(bits, width, height, cx.roundToInt(), cyInt)) return

        val unit = rowTotal / 7.0
        for (existing in out) {
            val thresh = max(unit, existing.moduleSize) * 1.6
            if (abs(existing.cx - cx) <= thresh &&
                abs(existing.cy - cy) <= thresh &&
                abs(existing.moduleSize - unit) <= max(1.2, existing.moduleSize * 0.35)
            ) {
                val n = existing.count + 1
                existing.cx = (existing.cx * existing.count + cx) / n
                existing.cy = (existing.cy * existing.count + cy) / n
                existing.moduleSize = (existing.moduleSize * existing.count + unit) / n
                existing.count = n
                return
            }
        }
        out += FinderCandidate(cx = cx, cy = cy, moduleSize = unit, count = 1)
    }

    private fun crossCheckVertical(
        bits: BooleanArray,
        width: Int,
        height: Int,
        startY: Int,
        cx: Int,
        maxCount: Int,
        origTotal: Int,
    ): Double {
        val c = IntArray(5)
        var y = startY
        while (y >= 0 && bits[y * width + cx]) { c[2]++; y-- }
        if (y < 0) return Double.NaN
        while (y >= 0 && !bits[y * width + cx] && c[1] <= maxCount) { c[1]++; y-- }
        if (y < 0 || c[1] > maxCount) return Double.NaN
        while (y >= 0 && bits[y * width + cx] && c[0] <= maxCount) { c[0]++; y-- }
        if (c[0] > maxCount) return Double.NaN

        y = startY + 1
        while (y < height && bits[y * width + cx]) { c[2]++; y++ }
        if (y == height) return Double.NaN
        while (y < height && !bits[y * width + cx] && c[3] <= maxCount) { c[3]++; y++ }
        if (y == height || c[3] > maxCount) return Double.NaN
        while (y < height && bits[y * width + cx] && c[4] <= maxCount) { c[4]++; y++ }
        if (c[4] > maxCount) return Double.NaN

        val total = c[0] + c[1] + c[2] + c[3] + c[4]
        if (5 * abs(total - origTotal) >= 2 * origTotal) return Double.NaN
        if (!matchesFinderRatio(c)) return Double.NaN
        return y - c[4] - c[3] - c[2] * 0.5
    }

    private fun crossCheckHorizontal(
        bits: BooleanArray,
        width: Int,
        height: Int,
        startX: Int,
        cy: Int,
        maxCount: Int,
        origTotal: Int,
    ): Double {
        if (cy !in 0 until height) return Double.NaN
        val rowOff = cy * width
        val c = IntArray(5)
        var x = startX
        while (x >= 0 && bits[rowOff + x]) { c[2]++; x-- }
        if (x < 0) return Double.NaN
        while (x >= 0 && !bits[rowOff + x] && c[1] <= maxCount) { c[1]++; x-- }
        if (x < 0 || c[1] > maxCount) return Double.NaN
        while (x >= 0 && bits[rowOff + x] && c[0] <= maxCount) { c[0]++; x-- }
        if (c[0] > maxCount) return Double.NaN

        x = startX + 1
        while (x < width && bits[rowOff + x]) { c[2]++; x++ }
        if (x == width) return Double.NaN
        while (x < width && !bits[rowOff + x] && c[3] <= maxCount) { c[3]++; x++ }
        if (x == width || c[3] > maxCount) return Double.NaN
        while (x < width && bits[rowOff + x] && c[4] <= maxCount) { c[4]++; x++ }
        if (c[4] > maxCount) return Double.NaN

        val total = c[0] + c[1] + c[2] + c[3] + c[4]
        if (5 * abs(total - origTotal) >= 2 * origTotal) return Double.NaN
        if (!matchesFinderRatio(c)) return Double.NaN
        return x - c[4] - c[3] - c[2] * 0.5
    }

    private fun crossCheckDiagonal(bits: BooleanArray, width: Int, height: Int, cx: Int, cy: Int): Boolean {
        val c = IntArray(5)
        var i = 0
        while (cx - i >= 0 && cy - i >= 0 && bits[(cy - i) * width + (cx - i)]) { c[2]++; i++ }
        if (c[2] == 0) return false
        while (cx - i >= 0 && cy - i >= 0 && !bits[(cy - i) * width + (cx - i)]) { c[1]++; i++ }
        if (c[1] == 0) return false
        while (cx - i >= 0 && cy - i >= 0 && bits[(cy - i) * width + (cx - i)]) { c[0]++; i++ }
        if (c[0] == 0) return false

        i = 1
        while (cx + i < width && cy + i < height && bits[(cy + i) * width + (cx + i)]) { c[2]++; i++ }
        while (cx + i < width && cy + i < height && !bits[(cy + i) * width + (cx + i)]) { c[3]++; i++ }
        if (c[3] == 0) return false
        while (cx + i < width && cy + i < height && bits[(cy + i) * width + (cx + i)]) { c[4]++; i++ }
        if (c[4] == 0) return false

        val total = c[0] + c[1] + c[2] + c[3] + c[4]
        if (total < 7) return false
        val unit = total / 7.0
        val maxVar = unit * 0.72
        return abs(unit - c[0]) < maxVar &&
            abs(unit - c[1]) < maxVar &&
            abs(3.0 * unit - c[2]) < 3.0 * maxVar &&
            abs(unit - c[3]) < maxVar &&
            abs(unit - c[4]) < maxVar
    }

    private fun decodeFromFinderTriple(
        bits: BooleanArray,
        width: Int,
        height: Int,
        tl: FinderCandidate,
        tr: FinderCandidate,
        bl: FinderCandidate,
    ): String? {
        val avgUnit = (tl.moduleSize + tr.moduleSize + bl.moduleSize) / 3.0
        val distTop = hypot(tr.cx - tl.cx, tr.cy - tl.cy)
        val distLeft = hypot(bl.cx - tl.cx, bl.cy - tl.cy)
        val estDim = (((distTop + distLeft) * 0.5) / avgUnit).roundToInt() + 7
        val estVersion = ((estDim - 17 + 2) / 4).coerceIn(MIN_VERSION, MAX_VERSION)

        val candidateVersions = listOf(estVersion, estVersion - 1, estVersion + 1)
            .filter { it in MIN_VERSION..MAX_VERSION }
            .distinct()

        for (ver in candidateVersions) {
            val size = ver * 4 + 17
            // 1. Try 4-point projective homography with bottom-right alignment pattern (v >= 2)
            if (ver >= 2) {
                val frac = (size - 10.0) / (size - 7.0)
                val predX = tl.cx + (tr.cx - tl.cx) * frac + (bl.cx - tl.cx) * frac
                val predY = tl.cy + (tr.cy - tl.cy) * frac + (bl.cy - tl.cy) * frac
                val alignPt = findAlignmentCenter(bits, width, height, predX, predY, avgUnit)
                if (alignPt != null) {
                    val hMat = computeHomography(
                        doubleArrayOf(3.5, 3.5, size - 3.5, 3.5, 3.5, size - 3.5, size - 6.5, size - 6.5),
                        doubleArrayOf(tl.cx, tl.cy, tr.cx, tr.cy, bl.cx, bl.cy, alignPt.first, alignPt.second),
                    )
                    if (hMat != null) {
                        val grid = sampleGridHomography(bits, width, height, size, hMat, majority = false)
                        decodeRawGrid(grid, size)?.let { return it }
                        val gridMaj = sampleGridHomography(bits, width, height, size, hMat, majority = true)
                        decodeRawGrid(gridMaj, size)?.let { return it }
                    }
                }
            }
            // 2. Pure 3-point affine sampling (exact for digital screenshots, flat scans, and Version 1)
            val affineGrid = sampleGridAffine(bits, width, height, size, tl, tr, bl, majority = false)
            decodeRawGrid(affineGrid, size)?.let { return it }
            val affineGridMaj = sampleGridAffine(bits, width, height, size, tl, tr, bl, majority = true)
            decodeRawGrid(affineGridMaj, size)?.let { return it }
        }
        return null
    }

    private fun findAlignmentCenter(
        bits: BooleanArray,
        width: Int,
        height: Int,
        predX: Double,
        predY: Double,
        unit: Double,
    ): Pair<Double, Double>? {
        val radius = (unit * 3.0).roundToInt().coerceIn(4, 48)
        val minX = (predX.roundToInt() - radius).coerceIn(0, width - 1)
        val maxX = (predX.roundToInt() + radius).coerceIn(0, width - 1)
        val minY = (predY.roundToInt() - radius).coerceIn(0, height - 1)
        val maxY = (predY.roundToInt() + radius).coerceIn(0, height - 1)
        val c = IntArray(3) // White(1) - Black(1) - White(1) around alignment center dot
        val maxVar = unit * 0.75
        var bestDist = Double.MAX_VALUE
        var bestPt: Pair<Double, Double>? = null

        for (y in minY..maxY) {
            c.fill(0)
            var state = 0 // 0=white, 1=black center, 2=white
            val rowOff = y * width
            for (x in minX..maxX) {
                val dark = bits[rowOff + x]
                if (!dark) {
                    if (state == 1) state = 2
                    c[state]++
                } else {
                    if (state == 0) {
                        if (c[0] > 0) { state = 1; c[1] = 1 }
                    } else if (state == 1) {
                        c[1]++
                    } else {
                        // Finished White - Black - White (1:1:1), now entering right dark border
                        if (abs(c[0] - unit) < maxVar && abs(c[1] - unit) < maxVar && abs(c[2] - unit) < maxVar) {
                            val cx = x - c[2] - c[1] * 0.5
                            val cxInt = cx.roundToInt().coerceIn(0, width - 1)
                            val cy = crossCheckAlignmentVertical(bits, width, height, y, cxInt, unit)
                            if (!cy.isNaN()) {
                                val dist = hypot(cx - predX, cy - predY)
                                if (dist < bestDist) {
                                    bestDist = dist
                                    bestPt = cx to cy
                                }
                            }
                        }
                        c[0] = c[2]; c[1] = 1; c[2] = 0; state = 1
                    }
                }
            }
        }
        return bestPt
    }

    private fun crossCheckAlignmentVertical(
        bits: BooleanArray,
        width: Int,
        height: Int,
        startY: Int,
        cx: Int,
        unit: Double,
    ): Double {
        val maxRun = (unit * 2.2).roundToInt().coerceAtLeast(3)
        var bCount = 0
        var wUp = 0
        var wDown = 0
        var y = startY
        while (y >= 0 && bits[y * width + cx] && bCount <= maxRun) { bCount++; y-- }
        if (y < 0 || bCount > maxRun) return Double.NaN
        while (y >= 0 && !bits[y * width + cx] && wUp <= maxRun) { wUp++; y-- }
        if (y < 0 || wUp == 0 || wUp > maxRun) return Double.NaN
        if (!bits[y * width + cx]) return Double.NaN // Expect top dark border

        y = startY + 1
        while (y < height && bits[y * width + cx] && bCount <= maxRun) { bCount++; y++ }
        if (y == height || bCount > maxRun) return Double.NaN
        val bottomOfCenter = y
        while (y < height && !bits[y * width + cx] && wDown <= maxRun) { wDown++; y++ }
        if (y == height || wDown == 0 || wDown > maxRun) return Double.NaN
        if (!bits[y * width + cx]) return Double.NaN // Expect bottom dark border

        val maxVar = unit * 0.75
        if (abs(wUp - unit) >= maxVar || abs(bCount - unit) >= maxVar || abs(wDown - unit) >= maxVar) {
            return Double.NaN
        }
        return bottomOfCenter - bCount * 0.5
    }

    private fun sampleGridAffine(
        bits: BooleanArray,
        width: Int,
        height: Int,
        size: Int,
        tl: FinderCandidate,
        tr: FinderCandidate,
        bl: FinderCandidate,
        majority: Boolean,
    ): BooleanArray {
        val span = (size - 7).toDouble()
        val ux = (tr.cx - tl.cx) / span
        val uy = (tr.cy - tl.cy) / span
        val vx = (bl.cx - tl.cx) / span
        val vy = (bl.cy - tl.cy) / span
        val ox = tl.cx - 3.5 * ux - 3.5 * vx
        val oy = tl.cy - 3.5 * uy - 3.5 * vy

        val grid = BooleanArray(size * size)
        for (my in 0 until size) {
            val rowOff = my * size
            val gy = my + 0.5
            for (mx in 0 until size) {
                val gx = mx + 0.5
                grid[rowOff + mx] = if (!majority) {
                    val px = (ox + gx * ux + gy * vx).roundToInt()
                    val py = (oy + gx * uy + gy * vy).roundToInt()
                    px in 0 until width && py in 0 until height && bits[py * width + px]
                } else {
                    var dark = 0
                    for (dy in arrayOf(-0.18, 0.0, 0.18)) {
                        for (dx in arrayOf(-0.18, 0.0, 0.18)) {
                            val px = (ox + (gx + dx) * ux + (gy + dy) * vx).roundToInt()
                            val py = (oy + (gx + dx) * uy + (gy + dy) * vy).roundToInt()
                            if (px in 0 until width && py in 0 until height && bits[py * width + px]) dark++
                        }
                    }
                    dark >= 5
                }
            }
        }
        return grid
    }

    private fun sampleGridHomography(
        bits: BooleanArray,
        width: Int,
        height: Int,
        size: Int,
        h: DoubleArray,
        majority: Boolean,
    ): BooleanArray {
        val grid = BooleanArray(size * size)
        fun sample(gx: Double, gy: Double): Boolean {
            val denom = h[6] * gx + h[7] * gy + 1.0
            if (abs(denom) < 1e-9) return false
            val px = ((h[0] * gx + h[1] * gy + h[2]) / denom).roundToInt()
            val py = ((h[3] * gx + h[4] * gy + h[5]) / denom).roundToInt()
            return px in 0 until width && py in 0 until height && bits[py * width + px]
        }
        for (my in 0 until size) {
            val rowOff = my * size
            val gy = my + 0.5
            for (mx in 0 until size) {
                val gx = mx + 0.5
                grid[rowOff + mx] = if (!majority) {
                    sample(gx, gy)
                } else {
                    var dark = 0
                    for (dy in arrayOf(-0.18, 0.0, 0.18)) {
                        for (dx in arrayOf(-0.18, 0.0, 0.18)) {
                            if (sample(gx + dx, gy + dy)) dark++
                        }
                    }
                    dark >= 5
                }
            }
        }
        return grid
    }

    /** Solves exact 4-point projective homography `src[4] -> dst[4]` via Gaussian elimination. */
    private fun computeHomography(src: DoubleArray, dst: DoubleArray): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = src[i * 2]
            val y = src[i * 2 + 1]
            val u = dst[i * 2]
            val v = dst[i * 2 + 1]
            val r0 = a[i * 2]
            r0[0] = x; r0[1] = y; r0[2] = 1.0; r0[6] = -u * x; r0[7] = -u * y; r0[8] = u
            val r1 = a[i * 2 + 1]
            r1[3] = x; r1[4] = y; r1[5] = 1.0; r1[6] = -v * x; r1[7] = -v * y; r1[8] = v
        }
        for (col in 0 until 8) {
            var pivot = col
            var maxAbs = abs(a[col][col])
            for (r in col + 1 until 8) {
                val v = abs(a[r][col])
                if (v > maxAbs) { maxAbs = v; pivot = r }
            }
            if (maxAbs < 1e-10) return null
            if (pivot != col) {
                val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp
            }
            val diag = a[col][col]
            for (c in col..8) a[col][c] /= diag
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col]
                if (f != 0.0) {
                    for (c in col..8) a[r][c] -= f * a[col][c]
                }
            }
        }
        return DoubleArray(8) { a[it][8] }
    }

    /** Decodes a sampled boolean `size x size` QR grid with BCH/Golay metadata + GF(256) RS recovery. */
    internal fun decodeRawGrid(grid: BooleanArray, size: Int): String? {
        if (size < 21 || (size - 17) % 4 != 0 || grid.size != size * size) return null
        var version = (size - 17) / 4
        if (version !in MIN_VERSION..MAX_VERSION) return null

        // Confirm version via 18-bit Golay version info (if v >= 7)
        if (version >= 7) {
            val decodedVer = readVersionInfo(grid, size)
            if (decodedVer in 7..MAX_VERSION && decodedVer * 4 + 17 == size) {
                version = decodedVer
            }
        }

        // Decode 15-bit BCH format info (handles up to 3 bit errors across either copy)
        val (eccLevel, maskPattern) = readFormatInfo(grid, size) ?: return null
        val spec = rsSpecFor(version, eccLevel)

        // Rebuild exact function-pattern mask to skip non-data modules
        val dummyModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)
        placeFunctionPatterns(dummyModules, isFunction, version, size)

        // Unmask and read interleaved codewords in exact zigzag order
        val interleaved = IntArray(spec.totalCodewords)
        val totalBits = spec.totalCodewords * 8
        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1 && bitIdx < totalBits) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val x = right - dx
                    val idx = y * size + x
                    if (!isFunction[idx] && bitIdx < totalBits) {
                        var bit = grid[idx]
                        if (maskCondition(maskPattern, x, y)) bit = !bit
                        if (bit) {
                            interleaved[bitIdx ushr 3] = interleaved[bitIdx ushr 3] or (1 shl (7 - (bitIdx and 7)))
                        }
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }

        // De-interleave Group 1 and Group 2 data + EC blocks
        val blocks = Array(spec.numBlocks) { b ->
            val dLen = if (b < spec.g1Blocks) spec.g1DataCw else spec.g2DataCw
            IntArray(dLen + spec.ecPerBlock)
        }
        var inIdx = 0
        val maxDataLen = if (spec.g2Blocks > 0) spec.g2DataCw else spec.g1DataCw
        for (i in 0 until maxDataLen) {
            for (b in 0 until spec.numBlocks) {
                val dLen = if (b < spec.g1Blocks) spec.g1DataCw else spec.g2DataCw
                if (i < dLen) blocks[b][i] = interleaved[inIdx++]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.numBlocks) {
                val dLen = if (b < spec.g1Blocks) spec.g1DataCw else spec.g2DataCw
                blocks[b][dLen + i] = interleaved[inIdx++]
            }
        }

        // Reed-Solomon error correction per block + concatenate corrected data codewords
        val correctedData = ByteArray(spec.totalDataCodewords)
        var dataPos = 0
        for (b in 0 until spec.numBlocks) {
            val blk = blocks[b]
            if (!rsCorrectInPlace(blk, spec.ecPerBlock)) return null
            val dLen = if (b < spec.g1Blocks) spec.g1DataCw else spec.g2DataCw
            for (i in 0 until dLen) {
                correctedData[dataPos++] = blk[i].toByte()
            }
        }

        return decodePayloadBitstream(correctedData, version)
    }

    private fun readFormatInfo(grid: BooleanArray, size: Int): Pair<EccLevel, Int>? {
        var copy1 = 0
        for (i in 0 until 6) copy1 = (copy1 shl 1) or if (grid[8 * size + i]) 1 else 0
        copy1 = (copy1 shl 1) or if (grid[8 * size + 7]) 1 else 0
        copy1 = (copy1 shl 1) or if (grid[8 * size + 8]) 1 else 0
        copy1 = (copy1 shl 1) or if (grid[7 * size + 8]) 1 else 0
        for (i in 5 downTo 0) copy1 = (copy1 shl 1) or if (grid[i * size + 8]) 1 else 0

        var copy2 = 0
        for (i in 0 until 7) copy2 = (copy2 shl 1) or if (grid[(size - 1 - i) * size + 8]) 1 else 0
        for (i in 0 until 8) copy2 = (copy2 shl 1) or if (grid[8 * size + (size - 8 + i)]) 1 else 0

        var bestIdx = -1
        var bestDist = Int.MAX_VALUE
        for (idx in 0 until 32) {
            val valid = VALID_FORMAT_CODES[idx]
            val d1 = Integer.bitCount(copy1 xor valid)
            val d2 = Integer.bitCount(copy2 xor valid)
            val d = min(d1, d2)
            if (d < bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        if (bestIdx < 0 || bestDist > 3) return null
        val ecc = EccLevel.fromFormatBits(bestIdx ushr 3)
        val mask = bestIdx and 0b111
        return ecc to mask
    }

    private fun readVersionInfo(grid: BooleanArray, size: Int): Int {
        var blBits = 0
        var trBits = 0
        for (i in 17 downTo 0) {
            val a = i / 3
            val b = size - 11 + (i % 3)
            blBits = (blBits shl 1) or if (grid[b * size + a]) 1 else 0
            trBits = (trBits shl 1) or if (grid[a * size + b]) 1 else 0
        }
        var bestVer = -1
        var bestDist = Int.MAX_VALUE
        for (v in 7..MAX_VERSION) {
            val valid = VALID_VERSION_CODES[v]
            val d = min(Integer.bitCount(blBits xor valid), Integer.bitCount(trBits xor valid))
            if (d < bestDist) {
                bestDist = d
                bestVer = v
            }
        }
        return if (bestDist <= 3) bestVer else -1
    }

    /**
     * Full GF(256) Reed-Solomon in-place error correction:
     * Syndromes -> Berlekamp-Massey -> Chien Search -> Forney Formula -> Syndrome re-verification.
     */
    internal fun rsCorrectInPlace(block: IntArray, ecCount: Int): Boolean {
        val n = block.size
        val synd = IntArray(ecCount)
        var anyNonZero = false
        for (i in 0 until ecCount) {
            val alphaI = GF_EXP[i]
            var s = 0
            for (j in 0 until n) {
                s = gfMul(s, alphaI) xor (block[j] and 0xFF)
            }
            synd[i] = s
            if (s != 0) anyNonZero = true
        }
        if (!anyNonZero) return true

        // Berlekamp-Massey algorithm for minimal error-locator polynomial Lambda(x)
        var cPoly = IntArray(ecCount + 1).also { it[0] = 1 }
        var bPoly = IntArray(ecCount + 1).also { it[0] = 1 }
        var errCount = 0
        var step = 1
        var lastDisc = 1

        for (k in 0 until ecCount) {
            var disc = synd[k]
            for (i in 1..errCount) {
                disc = disc xor gfMul(cPoly[i], synd[k - i])
            }
            if (disc == 0) {
                step++
            } else {
                val temp = cPoly.copyOf()
                val factor = gfDiv(disc, lastDisc)
                for (i in 0..(ecCount - step)) {
                    if (bPoly[i] != 0) {
                        cPoly[i + step] = cPoly[i + step] xor gfMul(factor, bPoly[i])
                    }
                }
                if (2 * errCount <= k) {
                    errCount = k + 1 - errCount
                    bPoly = temp
                    lastDisc = disc
                    step = 1
                } else {
                    step++
                }
            }
        }
        if (errCount == 0 || errCount > ecCount / 2) return false

        // Chien search for error positions (root x_inv = alpha^(-pos) of Lambda(x))
        val errorPositions = IntArray(errCount)
        var found = 0
        for (pos in 0 until n) {
            val xInv = GF_EXP[(255 - pos) % 255]
            var eval = cPoly[0]
            var xPow = xInv
            for (i in 1..errCount) {
                eval = eval xor gfMul(cPoly[i], xPow)
                xPow = gfMul(xPow, xInv)
            }
            if (eval == 0) {
                if (found >= errCount) return false
                errorPositions[found++] = pos
            }
        }
        if (found != errCount) return false

        // Error evaluator polynomial Omega(x) = (S(x) * Lambda(x)) mod x^ecCount
        val omega = IntArray(ecCount)
        for (i in 0 until ecCount) {
            var acc = 0
            val maxJ = min(i, errCount)
            for (j in 0..maxJ) {
                acc = acc xor gfMul(synd[i - j], cPoly[j])
            }
            omega[i] = acc
        }

        // Forney's formula (FCR = 0): e_j = X_j * Omega(X_j^-1) / Lambda'(X_j^-1)
        for (pos in errorPositions) {
            val x = GF_EXP[pos % 255]
            val xInv = GF_EXP[(255 - pos) % 255]
            val xInvSq = gfMul(xInv, xInv)

            var num = 0
            var xPow = 1
            for (i in 0 until ecCount) {
                num = num xor gfMul(omega[i], xPow)
                xPow = gfMul(xPow, xInv)
            }

            var den = 0
            var oddPow = 1
            var i = 1
            while (i <= errCount) {
                den = den xor gfMul(cPoly[i], oddPow)
                oddPow = gfMul(oddPow, xInvSq)
                i += 2
            }
            if (den == 0) return false
            val mag = gfMul(x, gfDiv(num, den))
            block[n - 1 - pos] = (block[n - 1 - pos] and 0xFF) xor mag
        }

        // Verify all syndromes are strictly zero after correction
        for (i in 0 until ecCount) {
            val alphaI = GF_EXP[i]
            var s = 0
            for (j in 0 until n) {
                s = gfMul(s, alphaI) xor (block[j] and 0xFF)
            }
            if (s != 0) return false
        }
        return true
    }

    private const val ALPHANUMERIC_TABLE = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ \$%*+-./:"

    private fun decodePayloadBitstream(data: ByteArray, version: Int): String? {
        val reader = BitReader(data)
        val out = StringBuilder()
        var currentCharset: Charset = StandardCharsets.UTF_8

        while (reader.bitsRemaining >= 4) {
            val mode = reader.readBits(4)
            when (mode) {
                0b0000 -> break // Terminator

                0b0001 -> { // Numeric
                    val countBits = when {
                        version <= 9 -> 10
                        version <= 26 -> 12
                        else -> 14
                    }
                    if (reader.bitsRemaining < countBits) return null
                    var remaining = reader.readBits(countBits)
                    while (remaining >= 3) {
                        if (reader.bitsRemaining < 10) return null
                        val v = reader.readBits(10)
                        if (v >= 1000) return null
                        out.append('0' + (v / 100))
                        out.append('0' + ((v / 10) % 10))
                        out.append('0' + (v % 10))
                        remaining -= 3
                    }
                    if (remaining == 2) {
                        if (reader.bitsRemaining < 7) return null
                        val v = reader.readBits(7)
                        if (v >= 100) return null
                        out.append('0' + (v / 10))
                        out.append('0' + (v % 10))
                    } else if (remaining == 1) {
                        if (reader.bitsRemaining < 4) return null
                        val v = reader.readBits(4)
                        if (v >= 10) return null
                        out.append('0' + v)
                    }
                }

                0b0010 -> { // Alphanumeric
                    val countBits = when {
                        version <= 9 -> 9
                        version <= 26 -> 11
                        else -> 13
                    }
                    if (reader.bitsRemaining < countBits) return null
                    var remaining = reader.readBits(countBits)
                    while (remaining >= 2) {
                        if (reader.bitsRemaining < 11) return null
                        val v = reader.readBits(11)
                        val c1 = v / 45
                        val c2 = v % 45
                        if (c1 >= ALPHANUMERIC_TABLE.length || c2 >= ALPHANUMERIC_TABLE.length) return null
                        out.append(ALPHANUMERIC_TABLE[c1])
                        out.append(ALPHANUMERIC_TABLE[c2])
                        remaining -= 2
                    }
                    if (remaining == 1) {
                        if (reader.bitsRemaining < 6) return null
                        val v = reader.readBits(6)
                        if (v >= ALPHANUMERIC_TABLE.length) return null
                        out.append(ALPHANUMERIC_TABLE[v])
                    }
                }

                0b0100 -> { // Byte mode
                    val countBits = if (version <= 9) 8 else 16
                    if (reader.bitsRemaining < countBits) return null
                    val len = reader.readBits(countBits)
                    if (reader.bitsRemaining < len * 8) return null
                    val bytes = ByteArray(len)
                    for (i in 0 until len) bytes[i] = reader.readBits(8).toByte()
                    out.append(String(bytes, currentCharset))
                }

                0b0111 -> { // ECI assignment
                    if (reader.bitsRemaining < 8) return null
                    val b0 = reader.readBits(8)
                    val eci = when {
                        (b0 and 0x80) == 0 -> b0 and 0x7F
                        (b0 and 0xC0) == 0x80 -> {
                            if (reader.bitsRemaining < 8) return null
                            ((b0 and 0x3F) shl 8) or reader.readBits(8)
                        }
                        (b0 and 0xE0) == 0xC0 -> {
                            if (reader.bitsRemaining < 16) return null
                            ((b0 and 0x1F) shl 16) or reader.readBits(16)
                        }
                        else -> return null
                    }
                    currentCharset = resolveEciCharset(eci)
                }

                0b1000 -> { // Kanji (Shift_JIS)
                    val countBits = when {
                        version <= 9 -> 8
                        version <= 26 -> 10
                        else -> 12
                    }
                    if (reader.bitsRemaining < countBits) return null
                    val count = reader.readBits(countBits)
                    if (reader.bitsRemaining < count * 13) return null
                    val buf = ByteArrayOutputStream(count * 2)
                    for (i in 0 until count) {
                        val two = reader.readBits(13)
                        val assembled = ((two / 0xC0) shl 8) or (two % 0xC0)
                        val sjis = assembled + if (assembled < 0x1F00) 0x8140 else 0xC140
                        buf.write((sjis ushr 8) and 0xFF)
                        buf.write(sjis and 0xFF)
                    }
                    val sjisCharset = runCatching { Charset.forName("Shift_JIS") }.getOrDefault(StandardCharsets.UTF_8)
                    out.append(String(buf.toByteArray(), sjisCharset))
                }

                0b0101, 0b1001 -> { /* FNC1 first/second position */ }

                0b0011 -> { // Structured Append header (skip 16 bits)
                    if (reader.bitsRemaining < 16) return null
                    reader.readBits(16)
                }

                else -> return null
            }
        }
        return out.toString()
    }

    private fun resolveEciCharset(eci: Int): Charset = runCatching {
        when (eci) {
            26 -> StandardCharsets.UTF_8
            1, 3 -> StandardCharsets.ISO_8859_1
            20 -> Charset.forName("Shift_JIS")
            29 -> Charset.forName("GB18030")
            else -> StandardCharsets.UTF_8
        }
    }.getOrDefault(StandardCharsets.UTF_8)

    private class BitWriter(maxBits: Int) {
        private val bytes = ByteArray((maxBits + 7) / 8)
        var bitLength: Int = 0
            private set

        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if (((value ushr i) and 1) != 0) {
                    val idx = bitLength ushr 3
                    bytes[idx] = (bytes[idx].toInt() or (1 shl (7 - (bitLength and 7)))).toByte()
                }
                bitLength++
            }
        }

        fun getByte(index: Int): Int = bytes[index].toInt() and 0xFF
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0
        val bitsRemaining: Int
            get() = data.size * 8 - bitPos

        fun readBits(count: Int): Int {
            var acc = 0
            for (i in 0 until count) {
                val b = data[bitPos ushr 3].toInt() and 0xFF
                val bit = (b ushr (7 - (bitPos and 7))) and 1
                acc = (acc shl 1) or bit
                bitPos++
            }
            return acc
        }
    }
}

typealias EccLevel = SolQrEngine.EccLevel
typealias QrMatrix = SolQrEngine.QrMatrix
