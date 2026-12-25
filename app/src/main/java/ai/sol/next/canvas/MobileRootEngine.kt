// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

internal enum class BootImageProvenance {
    /** Extracted from an AOSP CrAU payload.bin whose manifest SHA-256 hash matched the extracted bytes. */
    VERIFIED_PAYLOAD_FACTORY,
    /** Extracted from a ZIP/TAR/LZ4 container without a signed/manifest partition digest. */
    EXTRACTED_ARCHIVE_UNVERIFIED,
    /** Standalone raw .img file imported directly. */
    IMPORTED_RAW_IMAGE,
    /** Live partition read via `su` from an already-rooted device (may contain patched ramdisk). */
    LIVE_SU_BACKUP,
    /** User-selected Magisk/KernelSU/APatch patched image. */
    PATCHED_USER,
}

internal data class AndroidBootImageInfo(
    val headerVersion: Int,
    val kernelSize: Long,
    val ramdiskSize: Long,
    val pageSize: Int,
    val osVersionText: String,
    val osPatchLevel: String,
    val guessedPartition: String,
    val fileSize: Long,
    val sha256: String,
) {
    /** Only kernel-carrying boot images can be passed to `fastboot boot`; ramdisk-only init_boot cannot. */
    val supportsTempBoot: Boolean
        get() = kernelSize > 0L && guessedPartition == "boot"
}

internal object BootImageValidator {
    private val ANDROID_MAGIC = byteArrayOf('A'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(), 'O'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), '!'.code.toByte())
    private val VALID_LEGACY_PAGE_SIZES = setOf(2048, 4096, 8192, 16384, 32768, 65536)
    internal const val MIN_BOOT_IMAGE_BYTES = 64L * 1024L
    internal const val MAX_BOOT_IMAGE_BYTES = 256L * 1024L * 1024L

    fun hasAndroidMagic(header: ByteArray): Boolean =
        header.size >= ANDROID_MAGIC.size && ANDROID_MAGIC.indices.all { header[it] == ANDROID_MAGIC[it] }

    private fun pageAlign(size: Long, pageSize: Long): Long {
        if (size <= 0L) return 0L
        val rem = size % pageSize
        return if (rem == 0L) size else size + (pageSize - rem)
    }

    fun inspect(file: File): AndroidBootImageInfo? {
        if (!file.isFile) return null
        val size = file.length()
        if (size < MIN_BOOT_IMAGE_BYTES || size > MAX_BOOT_IMAGE_BYTES) return null
        val head = ByteArray(2048)
        val n = file.inputStream().use { inp -> readExact(inp, head, 0, head.size) }
        if (n < 1660 || !hasAndroidMagic(head)) return null
        val parsed = parseHeader(head, size, "") ?: return null
        return parsed.copy(sha256 = sha256File(file))
    }

    internal fun parseHeader(head: ByteArray, fileSize: Long, sha256: String): AndroidBootImageInfo? {
        if (fileSize < MIN_BOOT_IMAGE_BYTES || fileSize > MAX_BOOT_IMAGE_BYTES) return null
        if (head.size < 1660 || !hasAndroidMagic(head)) return null
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val kernelSize = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val word12 = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val word16 = bb.getInt(16).toLong() and 0xFFFFFFFFL
        val word20 = bb.getInt(20).toLong() and 0xFFFFFFFFL
        val word24 = bb.getInt(24).toLong() and 0xFFFFFFFFL
        val word36 = bb.getInt(36).toLong() and 0xFFFFFFFFL
        val headerVersion = bb.getInt(40)
        val word44 = bb.getInt(44).toLong() and 0xFFFFFFFFL

        val ramdiskSize: Long
        val pageSize: Int
        val osVersionRaw: Long
        val minRequiredBytes: Long

        if (headerVersion in 3..4) {
            // boot_img_hdr_v3 (exact size 1580) / v4 (exact size 1584)
            ramdiskSize = word12
            osVersionRaw = word16
            pageSize = 4096
            val headerSize = word20
            val expectedHeaderSize = if (headerVersion == 4) 1584L else 1580L
            if (headerSize != expectedHeaderSize) return null
            if (kernelSize == 0L && ramdiskSize == 0L) return null
            val sigSize = if (headerVersion == 4) (bb.getInt(1580).toLong() and 0xFFFFFFFFL) else 0L
            minRequiredBytes = 4096L +
                pageAlign(kernelSize, 4096L) +
                pageAlign(ramdiskSize, 4096L) +
                pageAlign(sigSize, 4096L)
        } else if (headerVersion in 0..2) {
            // boot_img_hdr_v0..v2: [8]=kernel_size, [16]=ramdisk_size, [24]=second_size, [36]=page_size, [40]=header_version, [44]=os_version
            ramdiskSize = word16
            val secondSize = word24
            val rawPageSize = word36.toInt()
            if (rawPageSize !in VALID_LEGACY_PAGE_SIZES) return null
            pageSize = rawPageSize
            osVersionRaw = word44
            if (kernelSize == 0L && ramdiskSize == 0L) return null
            val p = pageSize.toLong()
            val recoveryDtboSize = if (headerVersion >= 1) (bb.getInt(1632).toLong() and 0xFFFFFFFFL) else 0L
            val preDtboEnd = p +
                pageAlign(kernelSize, p) +
                pageAlign(ramdiskSize, p) +
                pageAlign(secondSize, p)
            if (headerVersion >= 1) {
                val legacyHdrSize = bb.getInt(1644).toLong() and 0xFFFFFFFFL
                val expectedLegacyHdrSize = if (headerVersion == 2) 1660L else 1648L
                if (legacyHdrSize != expectedLegacyHdrSize) return null
                if (recoveryDtboSize > 0L) {
                    val recoveryDtboOffset = bb.getLong(1636)
                    // Must sit page-aligned at or after header+kernel+ramdisk+second and stay within file bounds.
                    if (recoveryDtboOffset < preDtboEnd ||
                        (recoveryDtboOffset % p) != 0L ||
                        recoveryDtboOffset > fileSize ||
                        recoveryDtboSize > fileSize - recoveryDtboOffset
                    ) {
                        return null
                    }
                }
            }
            val dtbSize = if (headerVersion >= 2) (bb.getInt(1648).toLong() and 0xFFFFFFFFL) else 0L
            minRequiredBytes = preDtboEnd +
                pageAlign(recoveryDtboSize, p) +
                pageAlign(dtbSize, p)
        } else {
            return null
        }

        if (minRequiredBytes > fileSize || minRequiredBytes > MAX_BOOT_IMAGE_BYTES) return null

        val (osText, patchText) = decodeOsVersion(osVersionRaw)
        val guessedPart = if (headerVersion >= 4 && kernelSize == 0L && ramdiskSize > 0L) "init_boot" else "boot"
        return AndroidBootImageInfo(
            headerVersion = headerVersion,
            kernelSize = kernelSize,
            ramdiskSize = ramdiskSize,
            pageSize = pageSize,
            osVersionText = osText,
            osPatchLevel = patchText,
            guessedPartition = guessedPart,
            fileSize = fileSize,
            sha256 = sha256,
        )
    }

    internal fun decodeOsVersion(raw: Long): Pair<String, String> {
        if (raw == 0L) return "" to ""
        val ver = (raw ushr 11) and 0x1FFFFFL
        val major = (ver ushr 14) and 0x7FL
        val minor = (ver ushr 7) and 0x7FL
        val patch = ver and 0x7FL
        val level = raw and 0x7FFL
        val year = 2000 + (level ushr 4).toInt()
        val month = (level and 0xFL).toInt()
        val osStr = if (major > 0L) "$major.$minor.$patch" else ""
        val patchStr = if (year in 2015..2099 && month in 1..12) "%04d-%02d".format(Locale.US, year, month) else ""
        return osStr to patchStr
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(128 * 1024)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

/**
 * Pure-Kotlin standard LZ4 Frame (0x184D2204) decompressor for Samsung AP_*.tar.md5 boot.img.lz4 / init_boot.img.lz4.
 */
internal object Lz4FrameDecompressor {
    private const val LZ4_FRAME_MAGIC = 0x184D2204
    private const val MAX_BLOCK_SIZE = 4 * 1024 * 1024
    private const val WINDOW_MASK = (64 * 1024) - 1

    fun decompress(input: InputStream, output: OutputStream, maxOutputBytes: Long = BootImageValidator.MAX_BOOT_IMAGE_BYTES): Long {
        val inp = BufferedInputStream(input, 65536)
        val magic = readLe32(inp)
        if (magic != LZ4_FRAME_MAGIC) throw IOException("Not an LZ4 frame (magic=0x${magic.toUInt().toString(16)})")
        val flg = readByteChecked(inp)
        val bd = readByteChecked(inp)
        val version = (flg ushr 6) and 0x3
        if (version != 1) throw IOException("Unsupported LZ4 frame version: $version")
        val blockIndep = ((flg ushr 5) and 1) != 0
        val hasBlockChecksum = ((flg ushr 4) and 1) != 0
        val hasContentSize = ((flg ushr 3) and 1) != 0
        val hasContentChecksum = ((flg ushr 2) and 1) != 0
        val hasDictId = (flg and 1) != 0
        val maxBlockIdx = (bd ushr 4) and 0x7
        val blockCap = when (maxBlockIdx) {
            4 -> 64 * 1024
            5 -> 256 * 1024
            6 -> 1024 * 1024
            7 -> 4 * 1024 * 1024
            else -> throw IOException("Invalid LZ4 block max size code: $maxBlockIdx")
        }
        if (hasContentSize) skipExact(inp, 8L)
        if (hasDictId) skipExact(inp, 4L)
        readByteChecked(inp) // header checksum

        val dict = ByteArray(64 * 1024)
        var dictPos = 0
        var totalWritten = 0L
        var compressedBuf = ByteArray(minOf(blockCap, 256 * 1024))
        var blockOut = ByteArray(minOf(blockCap, 256 * 1024))

        while (true) {
            val blockHeader = readLe32(inp)
            if (blockHeader == 0) break // EndMark
            val uncompressed = (blockHeader and Int.MIN_VALUE) != 0
            val blockSize = blockHeader and 0x7FFFFFFF
            if (blockSize < 0 || blockSize > blockCap || blockSize > MAX_BLOCK_SIZE) {
                throw IOException("Invalid LZ4 block size: $blockSize (cap=$blockCap)")
            }
            if (compressedBuf.size < blockSize) compressedBuf = ByteArray(blockSize)
            if (readExact(inp, compressedBuf, 0, blockSize) < blockSize) {
                throw EOFException("Truncated LZ4 block")
            }
            if (hasBlockChecksum) skipExact(inp, 4L)

            if (uncompressed) {
                totalWritten += blockSize
                if (totalWritten > maxOutputBytes) throw IOException("LZ4 output exceeds limit")
                output.write(compressedBuf, 0, blockSize)
                if (!blockIndep) {
                    for (i in 0 until blockSize) {
                        dict[dictPos and WINDOW_MASK] = compressedBuf[i]
                        dictPos++
                    }
                }
            } else {
                var outLen = 0
                fun ensureOut(needed: Int) {
                    if (needed < 0 || needed > blockCap - outLen) {
                        throw IOException("LZ4 decoded block exceeds declared capacity ($blockCap)")
                    }
                    val required = outLen + needed
                    if (required <= blockOut.size) return
                    var next = blockOut.size.coerceAtLeast(65536)
                    while (next < required) {
                        next = if (next >= blockCap / 2) blockCap else next * 2
                    }
                    blockOut = blockOut.copyOf(next)
                }
                var pos = 0
                while (pos < blockSize) {
                    val token = compressedBuf[pos++].toInt() and 0xFF
                    var litLen = token ushr 4
                    if (litLen == 15) {
                        var add: Int
                        do {
                            if (pos >= blockSize) throw IOException("Corrupt LZ4 literal length")
                            add = compressedBuf[pos++].toInt() and 0xFF
                            litLen += add
                            if (litLen > blockCap) throw IOException("Corrupt LZ4 literal length overflow")
                        } while (add == 255)
                    }
                    if (pos + litLen > blockSize) throw IOException("Corrupt LZ4 literal span")
                    ensureOut(litLen)
                    System.arraycopy(compressedBuf, pos, blockOut, outLen, litLen)
                    outLen += litLen
                    if (!blockIndep) {
                        for (i in 0 until litLen) {
                            dict[dictPos and WINDOW_MASK] = compressedBuf[pos + i]
                            dictPos++
                        }
                    }
                    pos += litLen
                    if (pos >= blockSize) break // Last sequence ends after literals

                    if (pos + 2 > blockSize) throw IOException("Corrupt LZ4 match offset")
                    val offset = (compressedBuf[pos].toInt() and 0xFF) or ((compressedBuf[pos + 1].toInt() and 0xFF) shl 8)
                    pos += 2
                    if (offset == 0) throw IOException("Invalid LZ4 zero match offset")

                    var matchLen = (token and 0x0F) + 4
                    if ((token and 0x0F) == 15) {
                        var add: Int
                        do {
                            if (pos >= blockSize) throw IOException("Corrupt LZ4 match length")
                            add = compressedBuf[pos++].toInt() and 0xFF
                            matchLen += add
                            if (matchLen > blockCap) throw IOException("Corrupt LZ4 match length overflow")
                        } while (add == 255)
                    }
                    ensureOut(matchLen)
                    if (blockIndep) {
                        if (offset > outLen) throw IOException("LZ4 match offset out of range: $offset > $outLen")
                        var srcIdx = outLen - offset
                        for (i in 0 until matchLen) {
                            blockOut[outLen++] = blockOut[srcIdx++]
                        }
                    } else {
                        for (i in 0 until matchLen) {
                            val b = dict[(dictPos - offset) and WINDOW_MASK]
                            blockOut[outLen++] = b
                            dict[dictPos and WINDOW_MASK] = b
                            dictPos++
                        }
                    }
                }
                totalWritten += outLen
                if (totalWritten > maxOutputBytes) throw IOException("LZ4 output exceeds limit")
                output.write(blockOut, 0, outLen)
            }
        }
        if (hasContentChecksum) runCatching { skipExact(inp, 4L) }
        output.flush()
        return totalWritten
    }

    private fun readByteChecked(inp: InputStream): Int {
        val v = inp.read()
        if (v < 0) throw EOFException("Unexpected EOF in LZ4 stream")
        return v
    }

    private fun readLe32(inp: InputStream): Int {
        val b0 = readByteChecked(inp)
        val b1 = readByteChecked(inp)
        val b2 = readByteChecked(inp)
        val b3 = readByteChecked(inp)
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }
}

/**
 * Streaming AOSP Android A/B OTA `payload.bin` (CrAU v2) extractor using canonical
 * `system/update_engine/update_metadata.proto` field numbers and InstallOperation.Type enums.
 */
internal object PayloadBinExtractor {
    private val CRAU_MAGIC = byteArrayOf('C'.code.toByte(), 'r'.code.toByte(), 'A'.code.toByte(), 'U'.code.toByte())

    // Canonical AOSP InstallOperation.Type enum values from system/update_engine/update_metadata.proto
    const val OP_REPLACE = 0
    const val OP_REPLACE_BZ = 1
    const val OP_ZERO = 6
    const val OP_DISCARD = 7
    const val OP_REPLACE_XZ = 8
    const val OP_REPLACE_ZSTD = 14

    internal data class Extent(val startBlock: Long, val numBlocks: Long)
    internal data class InstallOp(
        val type: Int,
        val dataOffset: Long,
        val dataLength: Long,
        val dstExtents: List<Extent>,
    )
    internal data class PartitionSpec(
        val name: String,
        val size: Long,
        val sha256Hex: String?,
        val operations: List<InstallOp>,
    )
    internal data class Manifest(
        val blockSize: Int,
        val partitions: List<PartitionSpec>,
    )

    internal data class ExtractedPartition(
        val partitionName: String,
        val outputFile: File,
        val sha256: String,
        val manifestHashVerified: Boolean,
    )

    fun extractFirstMatching(
        payloadStream: InputStream,
        preferredPartitions: List<String>,
        outputDir: File,
        decompressOp: (opType: Int, compressed: ByteArray) -> ByteArray,
        onProgress: (String) -> Unit = {},
    ): ExtractedPartition {
        val inp = BufferedInputStream(payloadStream, 131072)
        val hdr = ByteArray(24)
        if (readExact(inp, hdr, 0, 24) < 24) throw IOException("payload.bin 文件头不完整")
        if (!CRAU_MAGIC.indices.all { hdr[it] == CRAU_MAGIC[it] }) {
            throw IOException("不是有效的 Android payload.bin (缺少 CrAU 头)")
        }
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        val formatVersion = bb.getLong(4)
        if (formatVersion != 2L) throw IOException("不支持的 payload.bin 格式版本: $formatVersion")
        val manifestSize = bb.getLong(12)
        val metadataSigSize = bb.getInt(20).toLong() and 0xFFFFFFFFL
        if (manifestSize <= 0L || manifestSize > 64L * 1024L * 1024L) {
            throw IOException("payload.bin 清单大小异常: $manifestSize")
        }

        val manifestBytes = ByteArray(manifestSize.toInt())
        if (readExact(inp, manifestBytes, 0, manifestBytes.size) < manifestBytes.size) {
            throw EOFException("payload.bin 清单读取中断")
        }
        if (metadataSigSize > 0L) skipExact(inp, metadataSigSize)

        val manifest = parseManifest(manifestBytes)
        val target = preferredPartitions.firstNotNullOfOrNull { wanted ->
            manifest.partitions.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
        } ?: throw IOException(
            "payload.bin 中未找到 ${preferredPartitions.joinToString("/")} 分区（包含：${manifest.partitions.take(8).joinToString { it.name }}）",
        )
        if (target.size > BootImageValidator.MAX_BOOT_IMAGE_BYTES) {
            throw IOException("目标分区 ${target.name} 体积超出引导分区安全上限 (${target.size} bytes)")
        }
        if (target.operations.isEmpty()) {
            throw IOException("payload.bin 中 ${target.name} 分区不包含任何有效写入操作")
        }

        // Validate every operation type upfront before touching disk.
        val supportedTypes = setOf(OP_REPLACE, OP_REPLACE_BZ, OP_ZERO, OP_DISCARD, OP_REPLACE_XZ, OP_REPLACE_ZSTD)
        for (op in target.operations) {
            if (op.type !in supportedTypes) {
                throw IOException("暂不支持增量/特殊操作类型 type=${op.type}（请使用完整官方全量包而非增量 OTA 包）")
            }
        }

        onProgress("正在从 payload.bin 提取 ${target.name}.img…")
        outputDir.mkdirs()
        val outFile = File(outputDir, "${target.name}.img")
        if (outFile.exists()) outFile.delete()

        val blockSize = manifest.blockSize.coerceIn(512, 65536).toLong()
        val dataOps = target.operations.filter { it.dataLength > 0L }.sortedBy { it.dataOffset }
        val zeroOps = target.operations.filter { it.dataLength == 0L }
        var streamPos = 0L

        RandomAccessFile(outFile, "rw").use { raf ->
            if (target.size > 0L) raf.setLength(target.size)
            for (op in zeroOps) {
                if (op.type == OP_ZERO || op.type == OP_DISCARD) {
                    writeZeroExtents(raf, op.dstExtents, blockSize)
                } else {
                    throw IOException("操作 type=${op.type} 缺少数据载荷")
                }
            }
            val totalOps = dataOps.size.coerceAtLeast(1)
            dataOps.forEachIndexed { idx, op ->
                if (op.dataOffset < streamPos) {
                    throw IOException("payload.bin 数据块偏移乱序 (${op.dataOffset} < $streamPos)")
                }
                val skipBytes = op.dataOffset - streamPos
                if (skipBytes > 0L) {
                    skipExact(inp, skipBytes)
                    streamPos += skipBytes
                }
                if (op.dataLength > 64L * 1024L * 1024L) {
                    throw IOException("单个分区数据块过大: ${op.dataLength}")
                }
                val raw = ByteArray(op.dataLength.toInt())
                if (readExact(inp, raw, 0, raw.size) < raw.size) {
                    throw EOFException("读取 ${target.name} 数据块中断")
                }
                streamPos += raw.size
                val decoded = when (op.type) {
                    OP_REPLACE -> raw
                    OP_ZERO, OP_DISCARD -> ByteArray(0)
                    OP_REPLACE_BZ, OP_REPLACE_XZ, OP_REPLACE_ZSTD -> decompressOp(op.type, raw)
                    else -> throw IOException("不支持的操作类型 type=${op.type}")
                }
                if (op.type == OP_ZERO || op.type == OP_DISCARD) {
                    writeZeroExtents(raf, op.dstExtents, blockSize)
                } else {
                    writeExtents(raf, op.dstExtents, blockSize, decoded)
                }
                if (idx % 4 == 0 || idx == totalOps - 1) {
                    onProgress("正在提取 ${target.name}.img (${idx + 1}/$totalOps)…")
                }
            }
            if (target.size > 0L) raf.setLength(target.size)
        }

        val actualSha = BootImageValidator.sha256File(outFile)
        val expectedSha = target.sha256Hex?.lowercase(Locale.US)
        if (expectedSha != null && expectedSha != actualSha) {
            outFile.delete()
            throw IOException("提取后的 ${target.name}.img SHA-256 校验失败，已中止以防损坏")
        }
        return ExtractedPartition(
            partitionName = target.name,
            outputFile = outFile,
            sha256 = actualSha,
            manifestHashVerified = expectedSha != null,
        )
    }

    private fun writeExtents(raf: RandomAccessFile, extents: List<Extent>, blockSize: Long, data: ByteArray) {
        var offset = 0
        for (ext in extents) {
            val byteLen = (ext.numBlocks * blockSize).toInt().coerceAtMost(data.size - offset)
            if (byteLen <= 0) break
            raf.seek(ext.startBlock * blockSize)
            raf.write(data, offset, byteLen)
            offset += byteLen
        }
    }

    private fun writeZeroExtents(raf: RandomAccessFile, extents: List<Extent>, blockSize: Long) {
        val zeros = ByteArray(65536)
        for (ext in extents) {
            var remaining = ext.numBlocks * blockSize
            raf.seek(ext.startBlock * blockSize)
            while (remaining > 0L) {
                val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                raf.write(zeros, 0, chunk)
                remaining -= chunk
            }
        }
    }

    internal fun parseManifest(bytes: ByteArray): Manifest {
        val r = ProtoReader(bytes, 0, bytes.size)
        var blockSize = 4096
        val partitions = ArrayList<PartitionSpec>()
        while (r.hasMore()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when {
                field == 3 && wire == 0 -> blockSize = r.readVarint().toInt()
                field == 13 && wire == 2 -> partitions.add(parsePartition(r.readBytes()))
                else -> r.skip(wire)
            }
        }
        return Manifest(blockSize = blockSize, partitions = partitions)
    }

    private fun parsePartition(bytes: ByteArray): PartitionSpec {
        // Canonical AOSP PartitionUpdate: 1=partition_name, 7=new_partition_info, 8=operations
        val r = ProtoReader(bytes, 0, bytes.size)
        var name = ""
        var size = 0L
        var hashHex: String? = null
        val ops = ArrayList<InstallOp>()
        while (r.hasMore()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when {
                field == 1 && wire == 2 -> name = String(r.readBytes(), Charsets.UTF_8)
                field == 7 && wire == 2 -> {
                    val info = parsePartitionInfo(r.readBytes())
                    size = info.first
                    hashHex = info.second
                }
                field == 8 && wire == 2 -> ops.add(parseInstallOp(r.readBytes()))
                else -> r.skip(wire)
            }
        }
        return PartitionSpec(name = name, size = size, sha256Hex = hashHex, operations = ops)
    }

    private fun parsePartitionInfo(bytes: ByteArray): Pair<Long, String?> {
        val r = ProtoReader(bytes, 0, bytes.size)
        var size = 0L
        var hash: ByteArray? = null
        while (r.hasMore()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when {
                field == 1 && wire == 0 -> size = r.readVarint()
                field == 2 && wire == 2 -> hash = r.readBytes()
                else -> r.skip(wire)
            }
        }
        val hex = hash?.takeIf { it.size == 32 }?.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return size to hex
    }

    private fun parseInstallOp(bytes: ByteArray): InstallOp {
        val r = ProtoReader(bytes, 0, bytes.size)
        var type = 0
        var dataOffset = 0L
        var dataLength = 0L
        val extents = ArrayList<Extent>()
        while (r.hasMore()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when {
                field == 1 && wire == 0 -> type = r.readVarint().toInt()
                field == 2 && wire == 0 -> dataOffset = r.readVarint()
                field == 3 && wire == 0 -> dataLength = r.readVarint()
                field == 6 && wire == 2 -> extents.add(parseExtent(r.readBytes()))
                else -> r.skip(wire)
            }
        }
        return InstallOp(type = type, dataOffset = dataOffset, dataLength = dataLength, dstExtents = extents)
    }

    private fun parseExtent(bytes: ByteArray): Extent {
        val r = ProtoReader(bytes, 0, bytes.size)
        var start = 0L
        var num = 0L
        while (r.hasMore()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when {
                field == 1 && wire == 0 -> start = r.readVarint()
                field == 2 && wire == 0 -> num = r.readVarint()
                else -> r.skip(wire)
            }
        }
        return Extent(startBlock = start, numBlocks = num)
    }

    private class ProtoReader(private val buf: ByteArray, private var pos: Int, private val end: Int) {
        fun hasMore(): Boolean = pos < end
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= end) throw EOFException("Truncated protobuf varint")
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IOException("Malformed protobuf varint")
        }
        fun readBytes(): ByteArray {
            val len = readVarint().toInt()
            if (len < 0 || pos + len > end) throw EOFException("Truncated protobuf length-delimited field")
            val out = buf.copyOfRange(pos, pos + len)
            pos += len
            return out
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> readVarint()
                1 -> { if (pos + 8 > end) throw EOFException(); pos += 8 }
                2 -> { val len = readVarint().toInt(); if (len < 0 || pos + len > end) throw EOFException(); pos += len }
                5 -> { if (pos + 4 > end) throw EOFException(); pos += 4 }
                else -> throw IOException("Unsupported protobuf wire type $wire")
            }
        }
    }
}

/**
 * Pure-JVM AOSP Fastboot wire protocol client (works over Android USB-OTG Bulk Endpoints or unit-test mocks).
 */
internal interface FastbootTransport : AutoCloseable {
    fun write(data: ByteArray, length: Int = data.size, timeoutMs: Int = 15_000): Int
    fun read(buffer: ByteArray, timeoutMs: Int = 15_000): Int
}

internal data class FastbootDeviceInfo(
    val product: String,
    val unlocked: String,
    val currentSlot: String,
    val maxDownloadSize: Long,
    val serialNo: String,
) {
    fun targetPartitionFor(basePartition: String): String {
        val cleanSlot = currentSlot.trim().removePrefix("_")
        return if (cleanSlot == "a" || cleanSlot == "b") "${basePartition}_$cleanSlot" else basePartition
    }
}

internal data class FastbootResponse(
    val ok: Boolean,
    val message: String,
    val infos: List<String>,
)

internal class FastbootProtocolClient(private val transport: FastbootTransport) {
    companion object {
        private val SAFE_PARTITION_RE = Regex("^(init_boot|boot|vendor_boot)(_[ab])?$")
        private val DATA_PACKET_RE = Regex("^DATA([0-9a-fA-F]{8})$")
        private const val DEFAULT_MAX_DOWNLOAD = 256L * 1024L * 1024L

        fun isSafeBootPartition(partition: String): Boolean = SAFE_PARTITION_RE.matches(partition)
        fun basePartitionOf(partition: String): String = partition.removeSuffix("_a").removeSuffix("_b")
    }

    private fun writeAll(bytes: ByteArray, length: Int, timeoutMs: Int) {
        var offset = 0
        val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        while (offset < length) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw IOException("Fastboot USB 写入超时")
            val slice = if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, length)
            val n = transport.write(slice, slice.size, remainingMs)
            if (n <= 0) throw IOException("Fastboot USB 写入失败 (written=$n)")
            offset += n
        }
    }

    fun command(cmd: String, timeoutMs: Int = 30_000, onInfo: (String) -> Unit = {}): FastbootResponse {
        val raw = cmd.toByteArray(Charsets.UTF_8)
        writeAll(raw, raw.size, timeoutMs)
        return readResponse(expectData = false, expectedDataSize = 0L, timeoutMs = timeoutMs, onInfo = onInfo).first
    }

    fun getVar(name: String): String {
        val res = command("getvar:$name", timeoutMs = 10_000)
        return if (res.ok) res.message.trim() else ""
    }

    fun probeDeviceInfo(): FastbootDeviceInfo {
        val product = getVar("product")
        val unlocked = getVar("unlocked")
        val slot = getVar("current-slot")
        val maxRaw = getVar("max-download-size")
        val serial = getVar("serialno")
        val maxSize = parseHexOrDecSize(maxRaw) ?: DEFAULT_MAX_DOWNLOAD
        return FastbootDeviceInfo(
            product = product,
            unlocked = unlocked,
            currentSlot = slot,
            maxDownloadSize = maxSize,
            serialNo = serial,
        )
    }

    fun flashingUnlock(onInfo: (String) -> Unit = {}): FastbootResponse =
        command("flashing unlock", timeoutMs = 60_000, onInfo = onInfo)

    fun getAllVars(onInfo: (String) -> Unit = {}): FastbootResponse =
        command("getvar:all", timeoutMs = 20_000, onInfo = onInfo)

    fun setActiveSlot(slot: String, onInfo: (String) -> Unit = {}): FastbootResponse {
        val clean = slot.trim().lowercase(Locale.US).removePrefix("_")
        require(clean == "a" || clean == "b") { "仅支持切换 A/B 槽位 (a 或 b)，已拒绝：$slot" }
        return command("set_active:$clean", timeoutMs = 15_000, onInfo = onInfo)
    }

    fun reboot(): FastbootResponse = command("reboot", timeoutMs = 15_000)

    fun downloadImage(
        imageFile: File,
        maxDownloadSize: Long = DEFAULT_MAX_DOWNLOAD,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
        onInfo: (String) -> Unit = {},
    ): FastbootResponse {
        val info = BootImageValidator.inspect(imageFile)
            ?: throw IllegalArgumentException("镜像未通过 ANDROID! 引导头完整校验，已禁止发送以防变砖")
        val total = info.fileSize
        if (total > maxDownloadSize) {
            throw IllegalArgumentException("镜像大小 ($total) 超过设备 max-download-size ($maxDownloadSize)")
        }
        val cmd = "download:%08x".format(Locale.US, total)
        val rawCmd = cmd.toByteArray(Charsets.UTF_8)
        writeAll(rawCmd, rawCmd.size, 15_000)

        val (handshake, gotData) = readResponse(expectData = true, expectedDataSize = total, timeoutMs = 20_000, onInfo = onInfo)
        if (!gotData) return handshake

        val chunk = ByteArray(16 * 1024)
        var sent = 0L
        FileInputStream(imageFile).use { fis ->
            while (sent < total) {
                val n = fis.read(chunk)
                if (n < 0) throw EOFException("读取镜像提前结束 ($sent / $total)")
                writeAll(chunk, n, 20_000)
                sent += n
                onProgress(sent, total)
            }
        }
        if (sent != total) throw IOException("发送字节数不完整 ($sent != $total)")
        return readResponse(expectData = false, expectedDataSize = 0L, timeoutMs = 30_000, onInfo = onInfo).first
    }

    fun flashBootImage(
        partition: String,
        imageFile: File,
        maxDownloadSize: Long = DEFAULT_MAX_DOWNLOAD,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
        onInfo: (String) -> Unit = {},
    ): FastbootResponse {
        require(isSafeBootPartition(partition)) {
            "仅允许刷入安全引导分区 (init_boot / boot / vendor_boot)，已拒绝：$partition"
        }
        val dl = downloadImage(imageFile, maxDownloadSize, onProgress, onInfo)
        if (!dl.ok) return dl
        return command("flash:$partition", timeoutMs = 60_000, onInfo = onInfo)
    }

    fun tempBootImage(
        imageFile: File,
        maxDownloadSize: Long = DEFAULT_MAX_DOWNLOAD,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
        onInfo: (String) -> Unit = {},
    ): FastbootResponse {
        val info = BootImageValidator.inspect(imageFile)
            ?: throw IllegalArgumentException("镜像未通过 ANDROID! 完整校验")
        require(info.supportsTempBoot) {
            "仅包含内核的 boot.img 支持 fastboot boot 临时试启动；init_boot 仅含 ramdisk，请直接刷入"
        }
        val dl = downloadImage(imageFile, maxDownloadSize, onProgress, onInfo)
        if (!dl.ok) return dl
        return command("boot", timeoutMs = 45_000, onInfo = onInfo)
    }

    private fun readResponse(
        expectData: Boolean,
        expectedDataSize: Long,
        timeoutMs: Int,
        onInfo: (String) -> Unit,
    ): Pair<FastbootResponse, Boolean> {
        val buf = ByteArray(512)
        val infos = ArrayList<String>()
        val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        while (true) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw IOException("Fastboot 读取响应总超时")
            val n = transport.read(buf, remainingMs)
            if (n < 4) throw IOException("Fastboot 读取响应超时或连接断开")
            val text = String(buf, 0, n, Charsets.UTF_8)
            val prefix = text.substring(0, 4)
            val payload = text.substring(4)
            when (prefix) {
                "INFO", "TEXT" -> {
                    infos.add(payload)
                    onInfo(payload)
                }
                "DATA" -> {
                    if (!expectData) throw IOException("意外收到 Fastboot DATA 握手: $text")
                    val m = DATA_PACKET_RE.matchEntire(text)
                        ?: throw IOException("无效的 Fastboot DATA 长度格式: $text")
                    val advertised = m.groupValues[1].toLong(16)
                    if (advertised != expectedDataSize) {
                        throw IOException("Fastboot DATA 声明长度 ($advertised) 与镜像大小 ($expectedDataSize) 不一致")
                    }
                    return FastbootResponse(true, payload, infos) to true
                }
                "OKAY" -> {
                    if (expectData) throw IOException("期望 DATA 握手，却收到 OKAY$payload")
                    return FastbootResponse(true, payload, infos) to false
                }
                "FAIL" -> return FastbootResponse(false, payload, infos) to false
                else -> throw IOException("无法识别的 Fastboot 响应: $text")
            }
        }
    }

    private fun parseHexOrDecSize(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        return if (s.startsWith("0x")) s.removePrefix("0x").toLongOrNull(16) else s.toLongOrNull()
    }
}

/**
 * Real Android USB-OTG Host Fastboot transport (`class=0xFF, subclass=0x42, protocol=0x03`).
 * Zero root required on the host phone.
 */
internal object AndroidUsbFastboot {
    private const val ACTION_USB_PERMISSION = "ai.sol.next.action.ROOT_FASTBOOT_USB_PERMISSION"
    private const val FASTBOOT_CLASS = 0xFF
    private const val FASTBOOT_SUBCLASS = 0x42
    private const val FASTBOOT_PROTOCOL = 0x03

    data class UsbFastbootTarget(
        val device: UsbDevice,
        val iface: UsbInterface,
        val outEp: UsbEndpoint,
        val inEp: UsbEndpoint,
    )

    fun findConnectedDevice(context: Context): UsbFastbootTarget? {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        for (dev in manager.deviceList.values) {
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                if (iface.interfaceClass == FASTBOOT_CLASS &&
                    iface.interfaceSubclass == FASTBOOT_SUBCLASS &&
                    iface.interfaceProtocol == FASTBOOT_PROTOCOL
                ) {
                    var outEp: UsbEndpoint? = null
                    var inEp: UsbEndpoint? = null
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
                            else if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                        }
                    }
                    if (outEp != null && inEp != null) {
                        return UsbFastbootTarget(dev, iface, outEp, inEp)
                    }
                }
            }
        }
        return null
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    suspend fun ensurePermission(context: Context, device: UsbDevice): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        if (manager.hasPermission(device)) return true
        val granted = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val ok = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                granted.complete(ok)
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        return try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags)
            manager.requestPermission(device, pi)
            withTimeoutOrNull(30_000L) { granted.await() } == true
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    suspend fun <T> withClient(
        context: Context,
        target: UsbFastbootTarget,
        block: (FastbootProtocolClient) -> T,
    ): T = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: throw IOException("此设备不支持 USB Host")
        val conn: UsbDeviceConnection = manager.openDevice(target.device)
            ?: throw IOException("无法打开 USB Fastboot 设备（请重新插拔 OTG 线并允许权限）")
        if (!conn.claimInterface(target.iface, true)) {
            conn.close()
            throw IOException("无法占用 Fastboot USB 接口")
        }
        val transport = object : FastbootTransport {
            override fun write(data: ByteArray, length: Int, timeoutMs: Int): Int =
                conn.bulkTransfer(target.outEp, data, length, timeoutMs)

            override fun read(buffer: ByteArray, timeoutMs: Int): Int =
                conn.bulkTransfer(target.inEp, buffer, buffer.size, timeoutMs)

            override fun close() {
                runCatching { conn.releaseInterface(target.iface) }
                runCatching { conn.close() }
            }
        }
        transport.use { block(FastbootProtocolClient(it)) }
    }
}

internal enum class OfficialRootManager(
    val displayName: String,
    val packageName: String,
    val repoPath: String,
    val assetPrefix: String,
    val cachePrefix: String,
) {
    MAGISK("Magisk", "com.topjohnwu.magisk", "topjohnwu/Magisk", "Magisk-v", "magisk_official_"),
    KERNELSU_NEXT("KernelSU Next", "com.rifsxd.ksunext", "KernelSU-Next/KernelSU-Next", "KernelSU_Next_", "kernelsu_next_"),
    KERNELSU("KernelSU", "me.weishu.kernelsu", "tiann/KernelSU", "KernelSU_", "kernelsu_classic_"),
    APATCH("APatch", "me.bmax.apatch", "bmax121/APatch", "APatch_", "apatch_official_"),
}

internal data class RootStrategyPlan(
    val recommendedManager: OfficialRootManager,
    val gkiArtifactHint: String,
    val permanentSummaryZh: String,
    val permanentSummaryEn: String,
    val tempRootSupported: Boolean,
    val tempRootModeLabelZh: String,
    val tempRootModeLabelEn: String,
    val tempRootSummaryZh: String,
    val tempRootSummaryEn: String,
    val tempRootStepsZh: List<String>,
    val tempRootStepsEn: List<String>,
    val tempRootCommands: List<String>,
)

/**
 * Pure, deterministic Root & Temporary-Root planner based on real device hardware telemetry.
 * Strictly grounded in real Android Bootloader / GKI / Fastboot architecture (zero fake claims).
 */
internal object RootStrategyAdvisor {
    fun plan(snap: DeviceRootSnapshot, patchedBoot: PreparedBootImage? = null): RootStrategyPlan {
        val isSamsung = "samsung" in "${snap.manufacturer} ${snap.brand}".lowercase(Locale.US)
        val hasKmi = snap.isGkiKernel && snap.gkiKmi.isNotBlank()
        val recommended = when {
            isSamsung -> OfficialRootManager.MAGISK
            hasKmi -> OfficialRootManager.KERNELSU_NEXT
            snap.isGkiKernel -> OfficialRootManager.KERNELSU
            else -> OfficialRootManager.MAGISK
        }
        val kmiHint = if (hasKmi) {
            "${snap.gkiKmi} GKI (${snap.gkiKmi}-boot.img / LKM)"
        } else if (snap.isGkiKernel) {
            "GKI 2.0 (${snap.recommendedPartition}.img)"
        } else {
            "Non-GKI (${snap.recommendedPartition}.img · Magisk / APatch)"
        }
        val permZh = when {
            isSamsung -> "三星机型无标准 Fastboot，推荐使用 Magisk 修补同版本五件套 AP_*.tar.md5 后经 Odin 刷入（需先解 BL，会触发 Knox）。"
            hasKmi && snap.recommendedPartition == "init_boot" ->
                "本机为 Android ${snap.androidRelease} GKI 2.0（KMI ${snap.gkiKmi} · init_boot 分区）。首选 KernelSU Next / KernelSU（LKM 模式修补 init_boot.img，内核级隐蔽性强），或用 Magisk 通用修补 init_boot.img。"
            hasKmi ->
                "本机为 GKI 2.0（KMI ${snap.gkiKmi} · boot 分区）。推荐 KernelSU Next / KernelSU（支持 GKI 内核替换或 LKM 修补 boot.img）或 Magisk。"
            snap.isGkiKernel ->
                "本机为 GKI 2.0 内核（未识别到具体 KMI 字符串，目标分区 ${snap.recommendedPartition}.img）。推荐 KernelSU / KernelSU Next（LKM 模式修补 ${snap.recommendedPartition}.img，或核对内核版本后选择 GKI 镜像），亦可使用 Magisk 通用修补。"
            else ->
                "本机为非 GKI 架构（目标分区 ${snap.recommendedPartition}.img），首选 Magisk 通用修补（或 APatch 内核补丁）。"
        }
        val permEn = when {
            isSamsung -> "Samsung uses Odin Download Mode (no standard Fastboot). Patch the matching AP_*.tar.md5 with Magisk and flash via Odin."
            hasKmi -> "GKI 2.0 (${snap.gkiKmi}, partition ${snap.recommendedPartition}). KernelSU Next / KernelSU LKM or Magisk patching is recommended."
            snap.isGkiKernel -> "GKI 2.0 kernel (exact KMI string not reported, partition ${snap.recommendedPartition}). KernelSU / KernelSU Next LKM or Magisk patching is recommended."
            else -> "Non-GKI device (${snap.recommendedPartition}.img). Magisk (or APatch) patching is recommended."
        }
        val tempFile = patchedBoot?.takeIf { it.info.supportsTempBoot }?.displayName
            ?: if (hasKmi) "kernelsu_${snap.gkiKmi}_boot.img" else "patched_boot.img"

        val (tempSupported, modeZh, modeEn, tempSummaryZh, tempSummaryEn, stepsZh, stepsEn) = when {
            isSamsung -> TempSpec(
                supported = false,
                modeZh = "三星无标准 fastboot boot",
                modeEn = "No fastboot boot on Samsung",
                summaryZh = "三星手机使用 Odin Download 模式，不支持标准 fastboot boot 内存临时启动；如需 Root 请切换到「永久 Root」页使用 Magisk + Odin。",
                summaryEn = "Samsung Download Mode does not support standard fastboot boot RAM booting. Use Permanent Root (Magisk + Odin).",
                stepsZh = listOf(
                    "三星机型无法零刷写临时启动；若只需免 Root 自动化，直接使用本应用的「免 Root 无线调试」即可。",
                    "若需真机 Root，请切换到「永久 Root」页按 Magisk + Odin AP 修补流程操作。",
                ),
                stepsEn = listOf(
                    "Samsung devices do not support RAM-only fastboot boot; use Wireless Debugging for no-root automation.",
                    "For real root, switch to the Permanent Root tab and follow Magisk + Odin AP patching.",
                ),
            )
            snap.recommendedPartition == "boot" -> TempSpec(
                supported = true,
                modeZh = "原生支持 · 零刷写 fastboot boot",
                modeEn = "Native · Zero-flash fastboot boot",
                summaryZh = "本机使用 boot.img（含完整内核与 ramdisk），已解锁 Bootloader 后可直接执行 fastboot boot 在内存中临时启动 Root——完全不改写闪存分区，重启即 100% 恢复官方原厂系统且保留 OTA！",
                summaryEn = "This device uses boot.img (kernel + ramdisk). With unlocked Bootloader, fastboot boot runs Root purely in RAM without touching flash; reboot restores 100% stock!",
                stepsZh = listOf(
                    "确认 Bootloader 已解锁（未解锁时无法使用 fastboot boot）。",
                    "从官方全量包提取同版本原厂 boot.img，用 Magisk / KernelSU Next / APatch 修补得到 $tempFile。",
                    "在本页加载该 boot.img（确认通过「支持临时启动」内核头校验）。",
                    "手机进入 Fastboot 模式，点下方「USB-OTG 临时 Root 试启动」或导出电脑一键临时 Root 脚本运行 fastboot boot。",
                    "开机后即拥有完整临时 Root（uid=0），用完重启手机立刻恢复无痕原厂状态！",
                ),
                stepsEn = listOf(
                    "Ensure Bootloader is unlocked (required for fastboot boot).",
                    "Extract stock boot.img and patch it with Magisk / KernelSU Next / APatch to produce $tempFile.",
                    "Load the patched boot.img below (must pass kernel header temp-boot check).",
                    "Boot into Fastboot and tap USB-OTG Temp Boot or run the exported temp-root PC script.",
                    "Enjoy full temporary root (uid=0); a normal reboot restores 100% untouched stock!",
                ),
            )
            hasKmi -> TempSpec(
                supported = true,
                modeZh = "GKI 内核支持 · fastboot boot (${snap.gkiKmi})",
                modeEn = "GKI Temp Boot (${snap.gkiKmi})",
                summaryZh = "本机日常永久 Root 在 init_boot，但 Android GKI 2.0 同样支持零刷写临时 Root！只需下载与本机 KMI（${snap.gkiKmi}）一致的官方 KernelSU / KernelSU Next GKI boot.img，通过 fastboot boot 直接内存启动——不改写任何分区，重启立刻还原原厂！",
                summaryEn = "Although permanent Magisk uses init_boot, GKI 2.0 (${snap.gkiKmi}) supports zero-flash Temporary Root using a KMI-matching KernelSU / KernelSU Next GKI boot.img via fastboot boot!",
                stepsZh = listOf(
                    "确认 Bootloader 已解锁，并核对本机内核 KMI：${snap.gkiKmi}。",
                    "前往 KernelSU Next / KernelSU 官方 Releases 下载匹配 ${snap.gkiKmi} 的 GKI boot.img（注意：不要选 init_boot.img，因为 init_boot 不含内核无法 fastboot boot）。",
                    "在本页加载该 GKI boot.img，本助手会自动校验其 ANDROID! 内核头与 supportsTempBoot 标志。",
                    "进入 Fastboot 后通过 USB-OTG「临时 Root 试启动」或导出电脑 temp-root 一键脚本执行 fastboot boot。",
                    "开机打开 KernelSU Next / KernelSU 即可临时使用 Root，重启手机即 100% 恢复原厂无痕迹！",
                ),
                stepsEn = listOf(
                    "Ensure Bootloader is unlocked and confirm exact KMI: ${snap.gkiKmi}.",
                    "Download the matching ${snap.gkiKmi} GKI boot.img from KernelSU Next / KernelSU Releases (do NOT use init_boot for fastboot boot).",
                    "Load that GKI boot.img here to verify its ANDROID! kernel header.",
                    "Enter Fastboot and run USB-OTG Temp Boot or the exported temp-root PC script.",
                    "Use temporary root until next reboot — rebooting restores 100% stock!",
                ),
            )
            else -> TempSpec(
                supported = true,
                modeZh = "需含内核 boot.img · fastboot boot",
                modeEn = "Requires kernel boot.img",
                summaryZh = "init_boot.img 仅含 ramdisk 无法单独 fastboot boot；如需零刷写临时 Root，请加载包含内核的修补版 boot.img 后再执行 fastboot boot。",
                summaryEn = "Ramdisk-only init_boot cannot be passed to fastboot boot. Load a kernel-carrying patched boot.img for RAM-only temporary root.",
                stepsZh = listOf(
                    "确认 Bootloader 已解锁。",
                    "准备含内核的修补版 boot.img（非 init_boot.img）并在下方加载校验。",
                    "进入 Fastboot 执行 fastboot boot $tempFile 内存临时启动。",
                ),
                stepsEn = listOf(
                    "Ensure Bootloader is unlocked.",
                    "Load a kernel-carrying patched boot.img (not init_boot.img) below.",
                    "Enter Fastboot and execute fastboot boot $tempFile.",
                ),
            )
        }
        val tempCmds = if (isSamsung) emptyList() else listOf(
            "# 零刷写临时 Root（仅加载到内存，重启 100% 恢复原厂，不改写分区！）",
            "adb reboot bootloader",
            "fastboot devices",
            "fastboot boot $tempFile",
        )
        return RootStrategyPlan(
            recommendedManager = recommended,
            gkiArtifactHint = kmiHint,
            permanentSummaryZh = permZh,
            permanentSummaryEn = permEn,
            tempRootSupported = tempSupported,
            tempRootModeLabelZh = modeZh,
            tempRootModeLabelEn = modeEn,
            tempRootSummaryZh = tempSummaryZh,
            tempRootSummaryEn = tempSummaryEn,
            tempRootStepsZh = stepsZh,
            tempRootStepsEn = stepsEn,
            tempRootCommands = tempCmds,
        )
    }

    private data class TempSpec(
        val supported: Boolean,
        val modeZh: String,
        val modeEn: String,
        val summaryZh: String,
        val summaryEn: String,
        val stepsZh: List<String>,
        val stepsEn: List<String>,
    )
}

internal data class DownloadedManagerApk(
    val manager: OfficialRootManager,
    val versionTag: String,
    val file: File,
    val sha256: String,
)

internal object RootManagerInstaller {
    private val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    internal fun isAllowedUrl(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https" && parsed.host.lowercase(Locale.US) in ALLOWED_HOSTS
    }

    fun isValidApkZip(file: File): Boolean {
        if (!file.isFile || file.length() < 4096L) return false
        val magic = ByteArray(4)
        val n = runCatching { file.inputStream().use { readExact(it, magic, 0, 4) } }.getOrDefault(0)
        return n == 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
    }

    private fun matchesCachedFilename(fileName: String, manager: OfficialRootManager): Boolean {
        if (!fileName.endsWith(".apk", ignoreCase = true)) return false
        if (fileName.startsWith(manager.cachePrefix, ignoreCase = true)) return true
        // Legacy cache filename compatibility while preventing KernelSU_Next_ from colliding with KernelSU_.
        if (manager == OfficialRootManager.KERNELSU &&
            fileName.startsWith(OfficialRootManager.KERNELSU_NEXT.assetPrefix, ignoreCase = true)
        ) {
            return false
        }
        return fileName.startsWith(manager.assetPrefix, ignoreCase = true)
    }

    private fun verifyApkPackageIdentity(context: Context, apkFile: File, expectedPackage: String): Boolean {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        }.getOrNull() ?: return false
        return pkgInfo.packageName == expectedPackage
    }

    fun findCachedApk(app: SolNextApp, manager: OfficialRootManager): DownloadedManagerApk? {
        val dir = File(app.cacheDir, "sol-updates")
        if (!dir.isDirectory) return null
        val match = dir.listFiles()
            ?.filter { it.isFile && matchesCachedFilename(it.name, manager) }
            ?.sortedByDescending { it.lastModified() }
            ?.firstOrNull { isValidApkZip(it) && verifyApkPackageIdentity(app, it, manager.packageName) }
            ?: return null
        val ver = match.nameWithoutExtension
            .removePrefix(manager.cachePrefix)
            .removePrefix(manager.assetPrefix)
            .ifBlank { "cached" }
        return DownloadedManagerApk(
            manager = manager,
            versionTag = ver,
            file = match,
            sha256 = BootImageValidator.sha256File(match),
        )
    }

    suspend fun downloadLatestApk(
        app: SolNextApp,
        manager: OfficialRootManager,
        onProgress: (String) -> Unit,
    ): DownloadedManagerApk = withContext(Dispatchers.IO) {
        val apiUrl = "https://api.github.com/repos/${manager.repoPath}/releases/latest"
        onProgress("正在查询 ${manager.displayName} 官方最新版本…")
        val releaseJson = fetchUtf8(apiUrl)
        val obj = JSONObject(releaseJson)
        val tag = obj.optString("tag_name", "latest").trim()
        val assets = obj.optJSONArray("assets")
            ?: throw IOException("未找到 ${manager.displayName} 官方 APK 附件")
        var apkUrl = ""
        var apkName = ""
        var expectedSize = -1L
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            val dl = a.optString("browser_download_url", "")
            if (name.endsWith(".apk", ignoreCase = true) &&
                !name.contains("debug", ignoreCase = true) &&
                !name.contains("stub", ignoreCase = true) &&
                isAllowedUrl(dl)
            ) {
                if (name.startsWith(manager.assetPrefix, ignoreCase = true) || apkUrl.isEmpty()) {
                    apkUrl = dl
                    apkName = name
                    expectedSize = a.optLong("size", -1L)
                    if (name.startsWith(manager.assetPrefix, ignoreCase = true)) break
                }
            }
        }
        if (apkUrl.isEmpty()) throw IOException("官方发布页未包含可安装的 ${manager.displayName} APK")

        val dir = File(app.cacheDir, "sol-updates").apply { mkdirs() }
        val rawSafe = apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeName = if (rawSafe.startsWith(manager.cachePrefix, ignoreCase = true)) rawSafe else "${manager.cachePrefix}$rawSafe"
        val target = File(dir, safeName)
        if (isValidApkZip(target) && (expectedSize <= 0L || target.length() == expectedSize) &&
            verifyApkPackageIdentity(app, target, manager.packageName)
        ) {
            return@withContext DownloadedManagerApk(
                manager = manager,
                versionTag = tag,
                file = target,
                sha256 = BootImageValidator.sha256File(target),
            )
        }
        val tmp = File(dir, "$safeName.part")
        onProgress("正在下载 ${manager.displayName} $tag…")
        downloadFileWithSafeRedirects(apkUrl, tmp, expectedSize) { done, total ->
            val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else -1
            onProgress(
                if (pct >= 0) "正在下载 ${manager.displayName} $tag · $pct%"
                else "正在下载 ${manager.displayName} $tag · ${done / 1024} KB",
            )
        }
        if (!isValidApkZip(tmp) || !verifyApkPackageIdentity(app, tmp, manager.packageName)) {
            tmp.delete()
            throw IOException("下载的 ${manager.displayName} 文件校验失败（包名或 APK 格式不匹配）")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        val sha = BootImageValidator.sha256File(target)
        DownloadedManagerApk(manager = manager, versionTag = tag, file = target, sha256 = sha)
    }

    fun launchSystemInstaller(context: Context, apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val perm = Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(perm)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        return true
    }

    fun launchManagerApp(context: Context, manager: OfficialRootManager): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(manager.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }

    private fun fetchUtf8(url: String): String {
        var current = url
        repeat(6) {
            if (!isAllowedUrl(current)) throw SecurityException("拒绝非官方域名: $current")
            val req = Request.Builder()
                .url(current)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "codex-go-root-assistant")
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.code in 301..308) {
                    val loc = resp.header("Location") ?: throw IOException("重定向缺少 Location")
                    current = resp.request.url.resolve(loc)?.toString() ?: throw IOException("无效重定向地址")
                    return@repeat
                }
                if (!resp.isSuccessful) throw IOException("GitHub API HTTP ${resp.code}")
                return resp.body?.string() ?: throw IOException("响应为空")
            }
        }
        throw IOException("重定向次数过多")
    }

    private suspend fun downloadFileWithSafeRedirects(
        startUrl: String,
        dest: File,
        expectedSize: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        var current = startUrl
        repeat(6) {
            if (!isAllowedUrl(current)) throw SecurityException("拒绝非官方下载域名: $current")
            val req = Request.Builder()
                .url(current)
                .header("User-Agent", "codex-go-root-assistant")
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.code in 301..308) {
                    val loc = resp.header("Location") ?: throw IOException("下载重定向缺少 Location")
                    current = resp.request.url.resolve(loc)?.toString() ?: throw IOException("无效下载重定向")
                    return@repeat
                }
                if (!resp.isSuccessful) throw IOException("下载失败 HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("下载响应体为空")
                val total = body.contentLength().takeIf { it > 0L } ?: expectedSize
                val buf = ByteArray(64 * 1024)
                var written = 0L
                FileOutputStream(dest).use { out ->
                    body.byteStream().use { inp ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (written > 128L * 1024L * 1024L) throw IOException("APK 超出安全体积上限")
                            onProgress(written, total)
                        }
                    }
                }
                return
            }
        }
        throw IOException("下载重定向次数过多")
    }
}

internal data class PreparedBootImage(
    val partitionName: String,
    val displayName: String,
    val localFile: File,
    val downloadsPath: String,
    val info: AndroidBootImageInfo,
    val provenance: BootImageProvenance,
    val verifiedByManifest: Boolean = false,
)

/**
 * Unified firmware extractor & patched-image scanner + PC flash/unbrick script generator.
 */
internal object FirmwareBootWorkbench {
    const val DOWNLOADS_SUBDIR = "codex-root"

    fun workbenchDir(app: SolNextApp): File =
        File(app.filesDir, "root_workbench").apply { mkdirs() }

    suspend fun extractStockBootImage(
        app: SolNextApp,
        uri: Uri,
        preferredPartition: String,
        deviceCodename: String,
        onProgress: (String) -> Unit,
    ): PreparedBootImage = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(app, uri).ifBlank { "firmware" }
        val lower = displayName.lowercase(Locale.US)
        val workDir = workbenchDir(app)
        val preferred = if (preferredPartition == "init_boot") listOf("init_boot", "boot") else listOf("boot", "init_boot")
        val extractedFile: File
        val partName: String
        var manifestVerified = false
        var provenance = BootImageProvenance.EXTRACTED_ARCHIVE_UNVERIFIED

        when {
            lower.endsWith(".img") -> {
                if (lower.startsWith("live_backup_") || lower.startsWith("magisk_patched") ||
                    lower.startsWith("kernelsu_patched") || lower.startsWith("apatch_patched")
                ) {
                    throw IOException("请不要将实时备份或已修补镜像作为官方原厂固件导入")
                }
                onProgress("正在校验 $displayName…")
                val out = File(workDir, "stock_imported.img")
                app.contentResolver.openInputStream(uri)?.use { inp ->
                    copyStreamLimited(inp, out, BootImageValidator.MAX_BOOT_IMAGE_BYTES)
                } ?: throw IOException("无法读取所选文件")
                val info = BootImageValidator.inspect(out)
                    ?: run {
                        out.delete()
                        throw IOException("该文件不是完整有效的 Android boot/init_boot 镜像")
                    }
                extractedFile = out
                partName = info.guessedPartition
                // Standalone .img lacks an enclosing official container/manifest; do not mark as factory-verified recovery.
                provenance = BootImageProvenance.IMPORTED_RAW_IMAGE
            }
            lower.endsWith(".lz4") -> {
                onProgress("正在解压 LZ4 镜像 $displayName…")
                val out = File(workDir, "stock_lz4.img")
                app.contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(out).use { fos -> Lz4FrameDecompressor.decompress(inp, fos) }
                } ?: throw IOException("无法读取 LZ4 文件")
                val info = BootImageValidator.inspect(out)
                    ?: run {
                        out.delete()
                        throw IOException("LZ4 解压结果不是完整有效的 Android 引导镜像")
                    }
                extractedFile = out
                partName = if ("init_boot" in lower) "init_boot" else info.guessedPartition
            }
            lower == "payload.bin" || lower.endsWith(".bin") -> {
                app.contentResolver.openInputStream(uri)?.use { inp ->
                    val res = PayloadBinExtractor.extractFirstMatching(
                        payloadStream = inp,
                        preferredPartitions = preferred,
                        outputDir = workDir,
                        decompressOp = { opType, bytes -> decompressPayloadOp(app, opType, bytes) },
                        onProgress = onProgress,
                    )
                    extractedFile = res.outputFile
                    partName = res.partitionName
                    manifestVerified = res.manifestHashVerified
                    if (manifestVerified) provenance = BootImageProvenance.VERIFIED_PAYLOAD_FACTORY
                } ?: throw IOException("无法打开 payload.bin")
            }
            lower.endsWith(".tar") || lower.endsWith(".tar.md5") -> {
                onProgress("正在扫描三星固件 TAR 包…")
                val res = app.contentResolver.openInputStream(uri)?.use { inp ->
                    extractFromTarStream(inp, preferred, workDir, onProgress)
                } ?: throw IOException("无法读取 TAR 固件包")
                extractedFile = res.first
                partName = res.second
            }
            lower.endsWith(".zip") -> {
                onProgress("正在扫描官方刷机包 ZIP（支持直接镜像 / Pixel 嵌套包 / payload.bin）…")
                val res = app.contentResolver.openInputStream(uri)?.use { inp ->
                    extractFromZipStream(inp, preferred, workDir, app, onProgress)
                } ?: throw IOException("无法读取 ZIP 刷机包")
                extractedFile = res.first
                partName = res.second
                manifestVerified = res.third
                if (manifestVerified) provenance = BootImageProvenance.VERIFIED_PAYLOAD_FACTORY
            }
            else -> throw IOException("不支持的文件类型：$displayName（请选择官方 .zip / payload.bin / .tar.md5 / .img.lz4 / .img）")
        }

        val info = BootImageValidator.inspect(extractedFile)
            ?: run {
                extractedFile.delete()
                throw IOException("提取到的镜像未通过 ANDROID! 完整引导头校验")
            }
        val safeCodename = deviceCodename.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { "android" }
        val finalName = "stock_${partName}_${safeCodename}.img"
        val finalLocal = File(workDir, finalName)
        if (extractedFile.canonicalFile != finalLocal.canonicalFile) {
            extractedFile.copyTo(finalLocal, overwrite = true)
            extractedFile.delete()
        }
        val downloadsPath = saveFileToDownloadsRoot(app, finalLocal, finalName, "application/octet-stream")
        PreparedBootImage(
            partitionName = partName,
            displayName = finalName,
            localFile = finalLocal,
            downloadsPath = downloadsPath,
            info = info,
            provenance = provenance,
            verifiedByManifest = manifestVerified,
        )
    }

    suspend fun importPatchedBootImage(
        app: SolNextApp,
        uri: Uri,
        fallbackPartition: String,
    ): PreparedBootImage = withContext(Dispatchers.IO) {
        val rawName = queryDisplayName(app, uri).ifBlank { "patched_${fallbackPartition}.img" }
        val workDir = workbenchDir(app)
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .let { if (it.endsWith(".img", ignoreCase = true)) it else "$it.img" }
        val local = File(workDir, safeName)
        app.contentResolver.openInputStream(uri)?.use { inp ->
            copyStreamLimited(inp, local, BootImageValidator.MAX_BOOT_IMAGE_BYTES)
        } ?: throw IOException("无法读取已修补的镜像文件")
        val info = BootImageValidator.inspect(local)
            ?: run {
                local.delete()
                throw IOException("所选文件不是完整有效的 Android 引导镜像，已禁止刷入")
            }
        // Strictly trust the parsed binary header; reject contradictory filenames instead of letting them override!
        val lowerName = safeName.lowercase(Locale.US)
        if ("vendor_boot" in lowerName) {
            local.delete()
            throw IOException("暂不支持将 vendor_boot 镜像作为 Root 启动镜像直接刷入")
        }
        val inspectedPart = info.guessedPartition
        if ("init_boot" in lowerName && inspectedPart != "init_boot") {
            local.delete()
            throw IOException("文件名标注为 init_boot，但镜像二进制头包含内核（属于 boot 分区），已拒绝以防错刷")
        }
        val downloadsPath = saveFileToDownloadsRoot(app, local, safeName, "application/octet-stream")
        PreparedBootImage(
            partitionName = inspectedPart,
            displayName = safeName,
            localFile = local,
            downloadsPath = downloadsPath,
            info = info,
            provenance = BootImageProvenance.PATCHED_USER,
        )
    }

    /** Auto-discovers the newest Magisk / KernelSU / APatch patched image saved in Downloads. */
    suspend fun scanLatestPatchedInDownloads(
        app: SolNextApp,
        fallbackPartition: String,
    ): PreparedBootImage? = withContext(Dispatchers.IO) {
        val resolver = app.contentResolver
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.DATE_MODIFIED,
            MediaStore.Downloads.SIZE,
        )
        val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
        val foundUri: Uri? = runCatching {
            resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, null, null, sort)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    val size = cursor.getLong(sizeCol)
                    val lower = name.lowercase(Locale.US)
                    if (lower.endsWith(".img") &&
                        size in BootImageValidator.MIN_BOOT_IMAGE_BYTES..BootImageValidator.MAX_BOOT_IMAGE_BYTES &&
                        (lower.startsWith("magisk_patched") || lower.startsWith("kernelsu_patched") ||
                            lower.startsWith("kernelsu_next") || lower.startsWith("ksu_patched") ||
                            lower.startsWith("apatch_patched"))
                    ) {
                        return@use Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(idCol).toString())
                    }
                }
                null
            }
        }.getOrNull()
        foundUri?.let { runCatching { importPatchedBootImage(app, it, fallbackPartition) }.getOrNull() }
    }

    fun buildPcFlashScripts(
        snapshot: DeviceRootSnapshot,
        patched: PreparedBootImage,
        stock: PreparedBootImage?,
    ): Map<String, String> {
        val slotSuffix = if (snapshot.abPartition && snapshot.activeSlot.startsWith("_")) snapshot.activeSlot else ""
        val patchedTargetPart = "${patched.partitionName}$slotSuffix"
        require(FastbootProtocolClient.isSafeBootPartition(patchedTargetPart)) {
            "非法的目标分区：$patchedTargetPart"
        }
        val factoryStock = stock?.takeIf { it.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY }
        if (factoryStock != null && factoryStock.partitionName != patched.partitionName) {
            throw IllegalArgumentException(
                "原厂镜像分区 (${factoryStock.partitionName}) 与修补镜像分区 (${patched.partitionName}) 不一致，已拒绝生成脚本以防错刷",
            )
        }

        val codename = snapshot.deviceCodename.ifBlank { "unknown" }
        val patchedName = patched.displayName
        val patchedSha = patched.info.sha256

        val shFlash = """
            |#!/usr/bin/env bash
            |# codex go Root 助手自动生成的安全刷机脚本 (macOS / Linux)
            |# 目标机型：${snapshot.manufacturer} ${snapshot.model} ($codename)
            |# 目标分区：$patchedTargetPart
            |set -euo pipefail
            |
            |PATCHED="$patchedName"
            |EXPECTED_SHA="$patchedSha"
            |EXPECTED_PRODUCT="$codename"
            |TARGET_PART="$patchedTargetPart"
            |
            |command -v fastboot >/dev/null 2>&1 || {
            |  echo "未检测到 fastboot，请先下载官方 Android Platform-Tools："
            |  echo "https://developer.android.com/tools/releases/platform-tools"
            |  exit 1
            |}
            |[ -f "${'$'}PATCHED" ] || { echo "找不到镜像文件：${'$'}PATCHED（请确认脚本与镜像在同一目录）"; exit 1; }
            |
            |echo "[1/4] 校验修补镜像 SHA-256..."
            |if command -v sha256sum >/dev/null 2>&1; then
            |  ACTUAL_SHA=${'$'}(sha256sum "${'$'}PATCHED" | awk '{print ${'$'}1}')
            |else
            |  ACTUAL_SHA=${'$'}(shasum -a 256 "${'$'}PATCHED" | awk '{print ${'$'}1}')
            |fi
            |if [ "${'$'}ACTUAL_SHA" != "${'$'}EXPECTED_SHA" ]; then
            |  echo "错误：SHA-256 不一致！文件可能在传输中损坏，已中止刷入。"
            |  exit 1
            |fi
            |echo "SHA-256 校验通过：${'$'}ACTUAL_SHA"
            |
            |echo "[2/4] 检查 Fastboot 设备连接（如手机在系统里可先执行 adb reboot bootloader）..."
            |fastboot devices
            |PROD=${'$'}(fastboot getvar product 2>&1 | awk -F': ' '/product:/{print ${'$'}2; exit}' | tr -d '\r')
            |echo "已连接设备代号：${'$'}{PROD:-unknown}"
            |if [ -n "${'$'}PROD" ] && [ "${'$'}EXPECTED_PRODUCT" != "unknown" ] && [ "${'$'}PROD" != "${'$'}EXPECTED_PRODUCT" ]; then
            |  echo "警告：设备代号 (${'$'}PROD) 与生成脚本时的手机 (${'$'}EXPECTED_PRODUCT) 不一致！已安全中止。"
            |  exit 1
            |fi
            |
            |UNLOCKED=${'$'}(fastboot getvar unlocked 2>&1 | awk -F': ' '/unlocked:/{print ${'$'}2; exit}' | tr -d '\r')
            |if [ "${'$'}UNLOCKED" != "yes" ]; then
            |  echo "当前 Bootloader 状态：${'$'}{UNLOCKED:-unknown}。解锁 Bootloader 会清空手机全部数据！"
            |  read -r -p "如确认执行 fastboot flashing unlock 请输入 YES：" CONFIRM
            |  if [ "${'$'}CONFIRM" = "YES" ]; then
            |    fastboot flashing unlock
            |    echo "请在手机屏幕按音量键确认解锁，重启并重新进入 Fastboot 后再次运行本脚本。"
            |    exit 0
            |  else
            |    echo "已取消解锁。"
            |    exit 1
            |  fi
            |fi
            |
            |echo "[3/4] 刷入修补镜像到 ${'$'}TARGET_PART ..."
            |fastboot flash "${'$'}TARGET_PART" "${'$'}PATCHED"
            |echo "[4/4] 重启手机，开机后打开 Magisk / KernelSU / Root 助手验证授权！"
            |fastboot reboot
        """.trimMargin() + "\n"

        val batFlash = """
            |@echo off
            |chcp 65001 >nul
            |setlocal
            |REM codex go Root 助手自动生成的安全刷机脚本 (Windows)
            |REM 目标机型：${snapshot.manufacturer} ${snapshot.model} ($codename)
            |set PATCHED=$patchedName
            |set EXPECTED_SHA=$patchedSha
            |set TARGET_PART=$patchedTargetPart
            |
            |where fastboot >nul 2>nul || (
            |  echo 未检测到 fastboot，请先下载官方 Android Platform-Tools 并解压到本目录：
            |  echo https://developer.android.com/tools/releases/platform-tools
            |  pause & exit /b 1
            |)
            |if not exist "%PATCHED%" (
            |  echo 找不到修补镜像：%PATCHED%
            |  pause & exit /b 1
            |)
            |echo [1/3] 校验修补镜像 SHA-256...
            |for /f "usebackq delims=" %%H in (`powershell -NoProfile -Command "(Get-FileHash -Algorithm SHA256 '%PATCHED%').Hash.ToLower()"`) do set ACTUAL_SHA=%%H
            |if /i not "%ACTUAL_SHA%"=="%EXPECTED_SHA%" (
            |  echo 错误：镜像 SHA-256 不一致，已中止刷入！
            |  pause & exit /b 1
            |)
            |echo SHA-256 校验通过：%ACTUAL_SHA%
            |echo [2/3] 请确认手机已进入 Fastboot 模式并用数据线连接电脑...
            |fastboot devices
            |echo 即将刷入 %PATCHED% 到 %TARGET_PART%（如尚未解锁 Bootloader，请先按官方工具解锁）
            |pause
            |fastboot flash %TARGET_PART% "%PATCHED%" || (pause & exit /b 1)
            |echo [3/3] 刷入成功！正在重启手机...
            |fastboot reboot || (pause & exit /b 1)
            |pause
        """.trimMargin() + "\r\n"

        val scripts = linkedMapOf(
            "flash-root-mac-linux.sh" to shFlash,
            "flash-root-windows.bat" to batFlash,
        )
        if (patched.info.supportsTempBoot) {
            scripts.putAll(buildTempRootPcScripts(snapshot, patched))
        }
        if (factoryStock != null) {
            val stockTargetPart = "${factoryStock.partitionName}$slotSuffix"
            require(FastbootProtocolClient.isSafeBootPartition(stockTargetPart)) {
                "非法的原厂还原分区：$stockTargetPart"
            }
            val stockName = factoryStock.displayName
            val stockSha = factoryStock.info.sha256
            scripts["restore-stock-mac-linux.sh"] = """
                |#!/usr/bin/env bash
                |# codex go 原厂引导救砖还原脚本 (macOS / Linux)
                |# 目标机型：${snapshot.manufacturer} ${snapshot.model} ($codename)
                |# 还原分区：$stockTargetPart
                |set -euo pipefail
                |STOCK="$stockName"
                |EXPECTED_SHA="$stockSha"
                |EXPECTED_PRODUCT="$codename"
                |TARGET_PART="$stockTargetPart"
                |command -v fastboot >/dev/null 2>&1 || { echo "未检测到 fastboot"; exit 1; }
                |[ -f "${'$'}STOCK" ] || { echo "找不到原厂镜像：${'$'}STOCK"; exit 1; }
                |if command -v sha256sum >/dev/null 2>&1; then
                |  ACTUAL_SHA=${'$'}(sha256sum "${'$'}STOCK" | awk '{print ${'$'}1}')
                |else
                |  ACTUAL_SHA=${'$'}(shasum -a 256 "${'$'}STOCK" | awk '{print ${'$'}1}')
                |fi
                |if [ "${'$'}ACTUAL_SHA" != "${'$'}EXPECTED_SHA" ]; then
                |  echo "错误：原厂镜像 SHA-256 校验失败，已中止刷入。"
                |  exit 1
                |fi
                |PROD=${'$'}(fastboot getvar product 2>&1 | awk -F': ' '/product:/{print ${'$'}2; exit}' | tr -d '\r')
                |if [ -n "${'$'}PROD" ] && [ "${'$'}EXPECTED_PRODUCT" != "unknown" ] && [ "${'$'}PROD" != "${'$'}EXPECTED_PRODUCT" ]; then
                |  echo "错误：设备代号 (${'$'}PROD) 与目标机型 (${'$'}EXPECTED_PRODUCT) 不一致，已中止。"
                |  exit 1
                |fi
                |fastboot flash "${'$'}TARGET_PART" "${'$'}STOCK"
                |fastboot reboot
            """.trimMargin() + "\n"
            scripts["restore-stock-windows.bat"] = """
                |@echo off
                |chcp 65001 >nul
                |setlocal
                |REM codex go 原厂引导救砖还原脚本 (Windows)
                |set STOCK=$stockName
                |set EXPECTED_SHA=$stockSha
                |set TARGET_PART=$stockTargetPart
                |where fastboot >nul 2>nul || (echo 未检测到 fastboot & pause & exit /b 1)
                |if not exist "%STOCK%" (echo 找不到原厂镜像：%STOCK% & pause & exit /b 1)
                |for /f "usebackq delims=" %%H in (`powershell -NoProfile -Command "(Get-FileHash -Algorithm SHA256 '%STOCK%').Hash.ToLower()"`) do set ACTUAL_SHA=%%H
                |if /i not "%ACTUAL_SHA%"=="%EXPECTED_SHA%" (
                |  echo 错误：原厂镜像 SHA-256 校验失败，已中止！
                |  pause & exit /b 1
                |)
                |fastboot flash %TARGET_PART% "%STOCK%" || (pause & exit /b 1)
                |fastboot reboot || (pause & exit /b 1)
                |pause
            """.trimMargin() + "\r\n"
        }
        return scripts
    }

    /**
     * Builds strictly temporary-boot-only scripts (`fastboot boot`, zero flash writes) for a
     * kernel-carrying image. Independent of any permanent `init_boot` stock image so a user with
     * stock `init_boot` + temporary GKI `boot.img` never gets blocked or handed permanent flash scripts.
     */
    fun buildTempRootPcScripts(
        snapshot: DeviceRootSnapshot,
        tempBoot: PreparedBootImage,
    ): Map<String, String> {
        require(tempBoot.info.supportsTempBoot) {
            "${tempBoot.displayName} 不包含内核（${tempBoot.partitionName}），不支持 fastboot boot 零刷写临时 Root"
        }
        val codename = snapshot.deviceCodename.ifBlank { "unknown" }
        val patchedName = tempBoot.displayName
        val patchedSha = tempBoot.info.sha256
        val shTemp = """
            |#!/usr/bin/env bash
            |# codex go Root 助手自动生成的「零刷写临时 Root」脚本 (macOS / Linux)
            |# 原理：使用 fastboot boot 将镜像加载至内存启动，不改写任何闪存分区，重启即 100% 恢复原厂！
            |# 目标机型：${snapshot.manufacturer} ${snapshot.model} ($codename)
            |set -euo pipefail
            |
            |PATCHED="$patchedName"
            |EXPECTED_SHA="$patchedSha"
            |EXPECTED_PRODUCT="$codename"
            |
            |command -v fastboot >/dev/null 2>&1 || { echo "未检测到 fastboot，请先安装 Android Platform-Tools"; exit 1; }
            |[ -f "${'$'}PATCHED" ] || { echo "找不到镜像文件：${'$'}PATCHED"; exit 1; }
            |
            |echo "[1/3] 校验临时 Root 镜像 SHA-256..."
            |if command -v sha256sum >/dev/null 2>&1; then
            |  ACTUAL_SHA=${'$'}(sha256sum "${'$'}PATCHED" | awk '{print ${'$'}1}')
            |else
            |  ACTUAL_SHA=${'$'}(shasum -a 256 "${'$'}PATCHED" | awk '{print ${'$'}1}')
            |fi
            |[ "${'$'}ACTUAL_SHA" = "${'$'}EXPECTED_SHA" ] || { echo "SHA-256 校验失败，已安全中止！"; exit 1; }
            |
            |echo "[2/3] 校验已连接 Fastboot 设备..."
            |fastboot devices
            |PROD=${'$'}(fastboot getvar product 2>&1 | awk -F': ' '/product:/{print ${'$'}2; exit}' | tr -d '\r')
            |if [ -n "${'$'}PROD" ] && [ "${'$'}EXPECTED_PRODUCT" != "unknown" ] && [ "${'$'}PROD" != "${'$'}EXPECTED_PRODUCT" ]; then
            |  echo "警告：设备代号 (${'$'}PROD) 与目标机型 (${'$'}EXPECTED_PRODUCT) 不一致，已中止。"
            |  exit 1
            |fi
            |
            |echo "[3/3] 执行零刷写内存临时启动 (fastboot boot)... 重启手机即可恢复原厂！"
            |fastboot boot "${'$'}PATCHED"
        """.trimMargin() + "\n"

        val batTemp = """
            |@echo off
            |chcp 65001 >nul
            |setlocal
            |REM codex go Root 助手自动生成的「零刷写临时 Root」脚本 (Windows)
            |REM 仅加载至内存运行，不改写闪存分区，重启即 100% 恢复原厂！
            |set PATCHED=$patchedName
            |set EXPECTED_SHA=$patchedSha
            |
            |where fastboot >nul 2>nul || (echo 未检测到 fastboot，请先安装 Android Platform-Tools & pause & exit /b 1)
            |if not exist "%PATCHED%" (echo 找不到镜像：%PATCHED% & pause & exit /b 1)
            |for /f "usebackq delims=" %%H in (`powershell -NoProfile -Command "(Get-FileHash -Algorithm SHA256 '%PATCHED%').Hash.ToLower()"`) do set ACTUAL_SHA=%%H
            |if /i not "%ACTUAL_SHA%"=="%EXPECTED_SHA%" (echo SHA-256 校验失败，已中止！ & pause & exit /b 1)
            |fastboot devices
            |echo 即将执行零刷写临时 Root (fastboot boot "%PATCHED%")...
            |pause
            |fastboot boot "%PATCHED%" || (pause & exit /b 1)
            |echo 临时 Root 启动成功！开机即可使用 Root，重启手机自动恢复原厂。
            |pause
        """.trimMargin() + "\r\n"

        return linkedMapOf(
            "temp-root-mac-linux.sh" to shTemp,
            "temp-root-windows.bat" to batTemp,
        )
    }

    suspend fun exportTempRootBundleToDownloads(
        app: SolNextApp,
        snapshot: DeviceRootSnapshot,
        tempBoot: PreparedBootImage,
    ): String = withContext(Dispatchers.IO) {
        val bundleSubDir = "$DOWNLOADS_SUBDIR/temp-root-${System.currentTimeMillis() / 1000L}"
        val scripts = buildTempRootPcScripts(snapshot, tempBoot)
        val bundleItems = ArrayList<Triple<File, String, String>>()
        bundleItems.add(Triple(tempBoot.localFile, tempBoot.displayName, "application/octet-stream"))
        val work = workbenchDir(app)
        for ((name, content) in scripts) {
            val tmp = File(work, name)
            tmp.writeText(content, Charsets.UTF_8)
            bundleItems.add(Triple(tmp, name, "text/plain"))
        }
        val published = saveBundleToDownloadsRoot(app, bundleItems, subDir = bundleSubDir)
        "Downloads/$bundleSubDir/ (已原子发布 ${published.size} 个临时 Root 文件：仅含 fastboot boot 脚本 + 镜像)"
    }

    suspend fun exportFlashBundleToDownloads(
        app: SolNextApp,
        snapshot: DeviceRootSnapshot,
        patched: PreparedBootImage,
        stock: PreparedBootImage?,
    ): String = withContext(Dispatchers.IO) {
        val bundleSubDir = "$DOWNLOADS_SUBDIR/flash-bundle-${System.currentTimeMillis() / 1000L}"
        val scripts = buildPcFlashScripts(snapshot, patched, stock)
        val bundleItems = ArrayList<Triple<File, String, String>>()
        bundleItems.add(Triple(patched.localFile, patched.displayName, "application/octet-stream"))
        val factoryStock = stock?.takeIf { it.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY }
        if (factoryStock != null) {
            if (!factoryStock.localFile.isFile) {
                throw IOException("已校验的原厂镜像缓存文件已丢失（${factoryStock.displayName}），请重新提取后再导出完整刷机包")
            }
            bundleItems.add(Triple(factoryStock.localFile, factoryStock.displayName, "application/octet-stream"))
        }
        val work = workbenchDir(app)
        for ((name, content) in scripts) {
            val tmp = File(work, name)
            tmp.writeText(content, Charsets.UTF_8)
            bundleItems.add(Triple(tmp, name, "text/plain"))
        }
        val published = saveBundleToDownloadsRoot(app, bundleItems, subDir = bundleSubDir)
        "Downloads/$bundleSubDir/ (已校验并原子发布 ${published.size} 个文件：${scripts.size} 个脚本 + 校验镜像)"
    }

    internal fun extractFromTarStream(
        input: InputStream,
        preferredPartitions: List<String>,
        workDir: File,
        onProgress: (String) -> Unit = {},
    ): Pair<File, String> {
        val inp = BufferedInputStream(input, 65536)
        val header = ByteArray(512)
        val wantedNames = preferredPartitions.flatMap { listOf("$it.img", "$it.img.lz4") }
        var fallback: Pair<File, String>? = null
        while (true) {
            if (readExact(inp, header, 0, 512) < 512) break
            if (header.all { it == 0.toByte() }) break
            val name = String(header, 0, 100, Charsets.UTF_8).substringBefore('\u0000').trim()
            val sizeOctal = String(header, 124, 12, Charsets.UTF_8).substringBefore('\u0000').trim()
            val entrySize = sizeOctal.toLongOrNull(8) ?: 0L
            val base = name.substringAfterLast('/').lowercase(Locale.US)
            val pad = (512L - (entrySize % 512L)) % 512L
            if (base in wantedNames && entrySize in 64L..BootImageValidator.MAX_BOOT_IMAGE_BYTES) {
                val part = if (base.startsWith("init_boot")) "init_boot" else "boot"
                onProgress("正在从 TAR 提取 $base…")
                val out = File(workDir, "${part}_tar.img")
                val limited = BoundedInputStream(inp, entrySize)
                if (base.endsWith(".lz4")) {
                    FileOutputStream(out).use { fos -> Lz4FrameDecompressor.decompress(limited, fos) }
                } else {
                    copyStreamLimited(limited, out, BootImageValidator.MAX_BOOT_IMAGE_BYTES)
                }
                limited.drainRemaining()
                if (pad > 0L) skipExact(inp, pad)
                if (part == preferredPartitions.first()) return out to part
                if (fallback == null) fallback = out to part
            } else {
                skipExact(inp, entrySize + pad)
            }
        }
        return fallback ?: throw IOException("TAR 包中未找到 init_boot.img(.lz4) 或 boot.img(.lz4)")
    }

    private fun extractFromZipStream(
        input: InputStream,
        preferredPartitions: List<String>,
        workDir: File,
        app: SolNextApp,
        onProgress: (String) -> Unit,
    ): Triple<File, String, Boolean> {
        val zis = ZipInputStream(BufferedInputStream(input, 131072))
        var fallback: Triple<File, String, Boolean>? = null
        while (true) {
            val entry = zis.nextEntry ?: break
            if (entry.isDirectory) continue
            val base = entry.name.substringAfterLast('/').lowercase(Locale.US)
            when {
                base == "init_boot.img" || base == "boot.img" -> {
                    val part = base.removeSuffix(".img")
                    onProgress("发现 $base，正在提取…")
                    val out = File(workDir, "${part}_zip.img")
                    copyStreamLimited(zis, out, BootImageValidator.MAX_BOOT_IMAGE_BYTES)
                    if (part == preferredPartitions.first()) return Triple(out, part, false)
                    if (fallback == null) fallback = Triple(out, part, false)
                }
                base == "payload.bin" -> {
                    onProgress("发现 Android OTA payload.bin，正在流式提取目标分区…")
                    val res = PayloadBinExtractor.extractFirstMatching(
                        payloadStream = zis,
                        preferredPartitions = preferredPartitions,
                        outputDir = workDir,
                        decompressOp = { opType, bytes -> decompressPayloadOp(app, opType, bytes) },
                        onProgress = onProgress,
                    )
                    return Triple(res.outputFile, res.partitionName, res.manifestHashVerified)
                }
                base.startsWith("image-") && base.endsWith(".zip") -> {
                    onProgress("发现 Pixel 嵌套镜像包 $base，正在深入提取…")
                    return extractFromZipStream(zis, preferredPartitions, workDir, app, onProgress)
                }
            }
        }
        return fallback ?: throw IOException("ZIP 包中未找到 payload.bin、init_boot.img 或 boot.img")
    }

    internal fun runBoundedCommand(
        cmd: List<String>,
        envExtra: Map<String, String>,
        stdinBytes: ByteArray?,
        timeoutMs: Long,
        maxStdoutBytes: Long,
    ): ByteArray {
        val pb = ProcessBuilder(cmd).apply {
            envExtra.forEach { (k, v) -> environment()[k] = v }
        }
        val proc = pb.start()
        val stdout = ByteArrayOutputStream(minOf(maxStdoutBytes, 65536L).toInt())
        val stderr = ByteArrayOutputStream()
        val ioErr = AtomicReference<Throwable?>(null)

        val writer = Thread({
            try {
                proc.outputStream.use { os ->
                    if (stdinBytes != null) os.write(stdinBytes)
                }
            } catch (_: Throwable) {
                // Broken pipe if child exited early; checked via exitCode.
            }
        }, "root-proc-in").apply { isDaemon = true; start() }

        val outReader = Thread({
            try {
                val buf = ByteArray(65536)
                var total = 0L
                proc.inputStream.use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxStdoutBytes) {
                            ioErr.compareAndSet(null, IOException("解压输出超过安全体积上限 ($maxStdoutBytes)"))
                            proc.destroyForcibly()
                            break
                        }
                        stdout.write(buf, 0, n)
                    }
                }
            } catch (t: Throwable) {
                ioErr.compareAndSet(null, t)
            }
        }, "root-proc-out").apply { isDaemon = true; start() }

        val errReader = Thread({
            runCatching {
                val buf = ByteArray(4096)
                var total = 0
                proc.errorStream.use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (total < 16384) {
                            val keep = minOf(n, 16384 - total)
                            stderr.write(buf, 0, keep)
                            total += keep
                        }
                    }
                }
            }
        }, "root-proc-err").apply { isDaemon = true; start() }

        try {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            var finished = false
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw IOException("命令已取消：${cmd.firstOrNull()}")
                }
                val remMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtMost(100L)
                if (remMs <= 0L) break
                try {
                    if (proc.waitFor(remMs, TimeUnit.MILLISECONDS)) {
                        finished = true
                        break
                    }
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("命令已取消：${cmd.firstOrNull()}", ie)
                }
            }
            if (!finished) {
                throw IOException("命令执行超时（>${timeoutMs}ms）：${cmd.firstOrNull()}")
            }
            outReader.join(5_000)
            errReader.join(2_000)
            writer.join(2_000)
            if (outReader.isAlive || errReader.isAlive || writer.isAlive) {
                throw IOException("命令 I/O 线程未在规定时间内结束：${cmd.firstOrNull()}")
            }
            ioErr.get()?.let { throw if (it is IOException) it else IOException(it.message, it) }
            if (proc.exitValue() != 0) {
                throw IOException("命令失败 (${proc.exitValue()}): ${stderr.toString("UTF-8").take(160)}")
            }
            return stdout.toByteArray()
        } finally {
            proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching { proc.outputStream.close() }
            runCatching { outReader.join(1_000) }
            runCatching { errReader.join(1_000) }
            runCatching { writer.join(1_000) }
        }
    }

    private fun decompressPayloadOp(app: SolNextApp, opType: Int, data: ByteArray): ByteArray {
        val tool = when (opType) {
            PayloadBinExtractor.OP_REPLACE_XZ -> "unxz"
            PayloadBinExtractor.OP_REPLACE_BZ -> "bunzip2"
            PayloadBinExtractor.OP_REPLACE_ZSTD -> "zstd"
            else -> throw IOException("不支持的压缩类型 $opType")
        }
        val bin = File(app.termuxEnv.binDir, tool)
        val cmd = if (bin.exists()) {
            if (tool == "zstd") listOf(bin.absolutePath, "-d", "-c") else listOf(bin.absolutePath, "-c")
        } else {
            if (tool == "zstd") listOf("/system/bin/sh", "-c", "zstd -d -c") else listOf("/system/bin/sh", "-c", "$tool -c")
        }
        return runBoundedCommand(
            cmd = cmd,
            envExtra = mapOf(
                "PATH" to "${app.termuxEnv.binDir.absolutePath}:${System.getenv("PATH").orEmpty()}",
                "LD_LIBRARY_PATH" to app.termuxEnv.nativeLibDirFile().absolutePath,
            ),
            stdinBytes = data,
            timeoutMs = 30_000L,
            maxStdoutBytes = 64L * 1024L * 1024L,
        )
    }

    /** Stages all items as IS_PENDING=1, verifies copy counts, publishes all atomically, and rolls back all on any error. */
    fun saveBundleToDownloadsRoot(
        app: SolNextApp,
        items: List<Triple<File, String, String>>,
        subDir: String = DOWNLOADS_SUBDIR,
    ): List<String> {
        val rel = "${Environment.DIRECTORY_DOWNLOADS}/$subDir"
        val resolver = app.contentResolver
        val oldIds = ArrayList<Long>()
        for ((_, displayName, _) in items) {
            runCatching {
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                    arrayOf(displayName, "$rel/"),
                    null,
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    while (c.moveToNext()) oldIds.add(c.getLong(idCol))
                }
            }
        }
        val stagedUris = ArrayList<Pair<Uri, String>>()
        try {
            for ((src, displayName, mime) in items) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, rel)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("系统拒绝写入 Downloads/$subDir/$displayName")
                stagedUris.add(uri to displayName)
                var copied = 0L
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { inp -> copied = inp.copyTo(out, 65536) }
                } ?: throw IOException("无法打开下载目录输出流：$displayName")
                if (copied != src.length()) {
                    throw IOException("写入 Downloads/$subDir/$displayName 字节不完整 ($copied != ${src.length()})")
                }
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            for ((uri, displayName) in stagedUris) {
                val updated = resolver.update(uri, done, null, null)
                if (updated <= 0) {
                    throw IOException("发布下载目录文件失败：$displayName")
                }
            }
        } catch (t: Throwable) {
            for ((uri, _) in stagedUris) runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        for (oldId in oldIds) {
            runCatching {
                resolver.delete(
                    Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, oldId.toString()),
                    null,
                    null,
                )
            }
        }
        return stagedUris.map { (uri, fallbackName) ->
            val actual = queryDisplayName(app, uri).ifBlank { fallbackName }
            "Downloads/$subDir/$actual"
        }
    }

    fun saveFileToDownloadsRoot(app: SolNextApp, src: File, displayName: String, mime: String): String =
        saveBundleToDownloadsRoot(app, listOf(Triple(src, displayName, mime))).single()

    fun saveTextToDownloadsRoot(app: SolNextApp, displayName: String, text: String): String {
        val tmp = File(workbenchDir(app), displayName)
        tmp.writeText(text, Charsets.UTF_8)
        return saveFileToDownloadsRoot(app, tmp, displayName, "text/plain")
    }

    private fun queryDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }

    private fun copyStreamLimited(inp: InputStream, dest: File, maxBytes: Long) {
        val buf = ByteArray(65536)
        var total = 0L
        FileOutputStream(dest).use { out ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    dest.delete()
                    throw IOException("文件超过引导分区体积上限 ($maxBytes bytes)")
                }
                out.write(buf, 0, n)
            }
        }
    }
}

private class BoundedInputStream(private val delegate: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0L) return -1
        val b = delegate.read()
        if (b >= 0) remaining--
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val n = delegate.read(b, off, toRead)
        if (n > 0) remaining -= n
        return n
    }
    fun drainRemaining() {
        if (remaining > 0L) skipExact(delegate, remaining)
        remaining = 0L
    }
}

internal fun readExact(inp: InputStream, buf: ByteArray, offset: Int, len: Int): Int {
    var total = 0
    while (total < len) {
        val n = inp.read(buf, offset + total, len - total)
        if (n < 0) break
        total += n
    }
    return total
}

internal fun skipExact(inp: InputStream, bytes: Long) {
    var remaining = bytes
    val scratch = ByteArray(65536)
    while (remaining > 0L) {
        val skipped = inp.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
        } else {
            val n = inp.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (n < 0) throw EOFException("Unexpected EOF while skipping $bytes bytes")
            remaining -= n
        }
    }
}
