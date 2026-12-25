// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class RootAssistantAndTerminalTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** Builds a structurally valid >=64 KiB Android boot/init_boot image matching AOSP bootimg.h. */
    private fun makeAndroidBootImage(
        headerVersion: Int = 4,
        kernelSize: Int = 0,
        ramdiskSize: Int = 65536,
        pageSize: Int = 4096,
        totalSize: Int = 4096 + ((kernelSize + 4095) / 4096) * 4096 + ((ramdiskSize + 4095) / 4096) * 4096,
    ): ByteArray {
        val bytes = ByteArray(totalSize)
        val magic = "ANDROID!".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, bytes, 0, magic.size)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(8, kernelSize)
        if (headerVersion >= 3) {
            bb.putInt(12, ramdiskSize)
            val osRaw = ((15 shl 14) shl 11) or ((26 shl 4) or 12)
            bb.putInt(16, osRaw)
            bb.putInt(20, if (headerVersion == 4) 1584 else 1580) // header_size
            bb.putInt(40, headerVersion)
        } else {
            bb.putInt(16, ramdiskSize)
            bb.putInt(36, pageSize)
            bb.putInt(40, headerVersion)
        }
        for (i in 2048 until totalSize) bytes[i] = ((i * 31) and 0xFF).toByte()
        return bytes
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private fun writeFieldVarint(out: ByteArrayOutputStream, field: Int, value: Long) {
        writeVarint(out, ((field shl 3) or 0).toLong())
        writeVarint(out, value)
    }

    private fun writeFieldBytes(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
        writeVarint(out, ((field shl 3) or 2).toLong())
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    /**
     * Builds a canonical AOSP CrAU v2 payload.bin matching `system/update_engine/update_metadata.proto`:
     * - DeltaArchiveManifest: field 3 = block_size, field 13 = repeated PartitionUpdate partitions
     * - PartitionUpdate: field 1 = partition_name, field 4 = filesystem_type ("ext4"),
     *                    field 7 = new_partition_info, field 8 = repeated InstallOperation operations
     * - InstallOperation: field 1 = type (0=REPLACE, 6=ZERO, 7=DISCARD, 11=ZUCCHINI),
     *                     field 2 = data_offset, field 3 = data_length, field 6 = dst_extents
     */
    private fun buildCanonicalAospPayloadBin(
        partName: String,
        partData: ByteArray,
        opTypeOverride: Int? = null,
        extraDummyPrefix: ByteArray = ByteArray(1024),
    ): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256").digest(partData)
        val partInfo = ByteArrayOutputStream().apply {
            writeFieldVarint(this, 1, partData.size.toLong())
            writeFieldBytes(this, 2, sha)
        }.toByteArray()
        val numBlocks = ((partData.size + 4095) / 4096).toLong()
        val ops = mutableListOf<ByteArray>()
        if (opTypeOverride != null) {
            val extent = ByteArrayOutputStream().apply {
                writeFieldVarint(this, 1, 0L)
                writeFieldVarint(this, 2, numBlocks)
            }.toByteArray()
            ops.add(
                ByteArrayOutputStream().apply {
                    writeFieldVarint(this, 1, opTypeOverride.toLong())
                    writeFieldVarint(this, 2, extraDummyPrefix.size.toLong())
                    writeFieldVarint(this, 3, partData.size.toLong())
                    writeFieldBytes(this, 6, extent)
                }.toByteArray(),
            )
        } else {
            // Mix REPLACE (0) for first blocks and ZERO (6) / DISCARD (7) if trailing blocks are all zero.
            val extent = ByteArrayOutputStream().apply {
                writeFieldVarint(this, 1, 0L)
                writeFieldVarint(this, 2, numBlocks)
            }.toByteArray()
            ops.add(
                ByteArrayOutputStream().apply {
                    writeFieldVarint(this, 1, 0L) // REPLACE = 0
                    writeFieldVarint(this, 2, extraDummyPrefix.size.toLong())
                    writeFieldVarint(this, 3, partData.size.toLong())
                    writeFieldBytes(this, 6, extent)
                }.toByteArray(),
            )
        }
        val part = ByteArrayOutputStream().apply {
            writeFieldBytes(this, 1, partName.toByteArray(Charsets.UTF_8))
            // Canonical field 4 is filesystem_type (string), NOT operations!
            writeFieldBytes(this, 4, "raw".toByteArray(Charsets.UTF_8))
            writeFieldBytes(this, 7, partInfo)
            // Canonical field 8 is repeated InstallOperation operations!
            for (op in ops) writeFieldBytes(this, 8, op)
        }.toByteArray()
        val manifest = ByteArrayOutputStream().apply {
            writeFieldVarint(this, 3, 4096L)
            writeFieldBytes(this, 13, part)
        }.toByteArray()

        val hdr = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        hdr.put("CrAU".toByteArray(Charsets.US_ASCII))
        hdr.putLong(2L)
        hdr.putLong(manifest.size.toLong())
        hdr.putInt(0)

        return ByteArrayOutputStream().apply {
            write(hdr.array())
            write(manifest)
            write(extraDummyPrefix)
            write(partData)
        }.toByteArray()
    }

    private fun buildSyntheticLz4Frame(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x04, 0x22, 0x4D, 0x18))
        out.write(byteArrayOf(0x60, 0x70, 0x00)) // blockIndep=1, maxBlock=4MB
        val rawBlockHdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(plain.size or Int.MIN_VALUE).array()
        out.write(rawBlockHdr)
        out.write(plain)
        out.write(byteArrayOf(0, 0, 0, 0))
        return out.toByteArray()
    }

    private fun buildCompressedLz4BlockFrame(): Pair<ByteArray, ByteArray> {
        val expected = "ANDROID!ANDROID!ANDR".toByteArray(Charsets.US_ASCII)
        val block = ByteArrayOutputStream().apply {
            write(0x88) // litLen=8, matchLen=8+4=12
            write("ANDROID!".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf(0x08, 0x00)) // offset = 8 LE
        }.toByteArray()
        val frame = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x04, 0x22, 0x4D, 0x18))
            write(byteArrayOf(0x60, 0x40, 0x00)) // maxBlock=64KB
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(block.size).array())
            write(block)
            write(byteArrayOf(0, 0, 0, 0))
        }.toByteArray()
        return frame to expected
    }

    private fun buildSingleEntryTar(fileName: String, content: ByteArray): ByteArray {
        val header = ByteArray(512)
        val nameBytes = fileName.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
        val sizeStr = "%011o\u0000".format(content.size).toByteArray(Charsets.US_ASCII)
        System.arraycopy(sizeStr, 0, header, 124, sizeStr.size)
        val pad = (512 - (content.size % 512)) % 512
        return ByteArrayOutputStream().apply {
            write(header)
            write(content)
            write(ByteArray(pad))
            write(ByteArray(1024))
        }.toByteArray()
    }

    @Test
    fun bootImageValidatorEnforcesStructuralCompletenessAndRejectsTruncatedOrInvalidImages() {
        val validInitBoot = makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)
        val file = temp.newFile("init_boot.img").apply { writeBytes(validInitBoot) }
        val info = BootImageValidator.inspect(file)
        assertNotNull(info)
        assertEquals(4, info!!.headerVersion)
        assertEquals("init_boot", info.guessedPartition)
        assertFalse(info.supportsTempBoot) // ramdisk-only init_boot cannot use `fastboot boot`
        assertEquals("15.0.0", info.osVersionText)
        assertEquals("2026-12", info.osPatchLevel)

        // Real kernel-carrying boot.img supports `fastboot boot`
        val validKernelBoot = makeAndroidBootImage(headerVersion = 4, kernelSize = 65536, ramdiskSize = 4096)
        val bootFile = temp.newFile("boot.img").apply { writeBytes(validKernelBoot) }
        val bootInfo = BootImageValidator.inspect(bootFile)
        assertNotNull(bootInfo)
        assertEquals("boot", bootInfo!!.guessedPartition)
        assertTrue(bootInfo.supportsTempBoot)

        // Truncated right after header (even if >= 64 KiB declared in header) MUST be rejected!
        val truncated = temp.newFile("truncated.img").apply {
            writeBytes(validInitBoot.copyOf(65536)) // header declares 4096 + 65536 = 69632 bytes!
        }
        assertNull(BootImageValidator.inspect(truncated))

        // Tiny 64-byte header-only file MUST be rejected!
        val tiny = temp.newFile("tiny.img").apply { writeBytes(validInitBoot.copyOf(64)) }
        assertNull(BootImageValidator.inspect(tiny))

        // Invalid legacy page size (e.g. 12345) MUST be rejected instead of silently defaulted!
        val badPageBytes = makeAndroidBootImage(headerVersion = 0, kernelSize = 65536, ramdiskSize = 0, pageSize = 12345, totalSize = 131072)
        val badPage = temp.newFile("bad_page.img").apply { writeBytes(badPageBytes) }
        assertNull(BootImageValidator.inspect(badPage))

        // Exact probes reproduced by Codex CLI 6.3:
        // 1) v4 header declaring v3 header_size (1580 instead of 1584) MUST be rejected!
        val badV4HdrSize = makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(20, 1580)
        }
        assertNull(BootImageValidator.inspect(temp.newFile("bad_v4_hdr.img").apply { writeBytes(badV4HdrSize) }))

        // 2) v1 header with recovery_dtbo_offset 1 MiB beyond a 73,728-byte image MUST be rejected!
        val badV1Dtbo = makeAndroidBootImage(headerVersion = 1, kernelSize = 65536, ramdiskSize = 0, pageSize = 4096, totalSize = 73728).also {
            val bb = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(1632, 4096) // recovery_dtbo_size
            bb.putLong(1636, 1024L * 1024L) // recovery_dtbo_offset beyond EOF
            bb.putInt(1644, 1648) // v1 header_size
        }
        assertNull(BootImageValidator.inspect(temp.newFile("bad_v1_dtbo.img").apply { writeBytes(badV1Dtbo) }))

        // 3) v2 header with out-of-bounds recovery_dtbo_offset MUST be rejected!
        val badV2Dtbo = makeAndroidBootImage(headerVersion = 2, kernelSize = 65536, ramdiskSize = 0, pageSize = 4096, totalSize = 73728).also {
            val bb = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(1632, 4096)
            bb.putLong(1636, 1024L * 1024L)
            bb.putInt(1644, 1660) // v2 header_size
        }
        assertNull(BootImageValidator.inspect(temp.newFile("bad_v2_dtbo.img").apply { writeBytes(badV2Dtbo) }))

        // 4) v1/v2 header with recovery_dtbo_offset overlapping the kernel (4096) or unaligned (4097) MUST be rejected!
        for (badOff in listOf(4096L, 4097L)) {
            val overlappingV1 = makeAndroidBootImage(headerVersion = 1, kernelSize = 65536, ramdiskSize = 0, pageSize = 4096, totalSize = 73728).also {
                val bb = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                bb.putInt(1632, 4096)
                bb.putLong(1636, badOff)
                bb.putInt(1644, 1648)
            }
            assertNull(BootImageValidator.inspect(temp.newFile("overlap_v1_$badOff.img").apply { writeBytes(overlappingV1) }))
        }
        // Valid v1 recovery_dtbo_offset right after header (4096) + kernel (65536) = 69632 MUST pass!
        val validV1Dtbo = makeAndroidBootImage(headerVersion = 1, kernelSize = 65536, ramdiskSize = 0, pageSize = 4096, totalSize = 73728).also {
            val bb = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(1632, 4096)
            bb.putLong(1636, 69632L)
            bb.putInt(1644, 1648)
        }
        assertNotNull(BootImageValidator.inspect(temp.newFile("valid_v1_dtbo.img").apply { writeBytes(validV1Dtbo) }))
    }

    @Test
    fun payloadBinExtractorMatchesCanonicalAospField8SchemaAndRejectsZucchini() {
        val initBoot = makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)
        val payload = buildCanonicalAospPayloadBin("init_boot", initBoot)
        val outDir = temp.newFolder("payload_out")
        val extracted = PayloadBinExtractor.extractFirstMatching(
            payloadStream = ByteArrayInputStream(payload),
            preferredPartitions = listOf("init_boot", "boot"),
            outputDir = outDir,
            decompressOp = { _, bytes -> bytes },
        )
        assertEquals("init_boot", extracted.partitionName)
        assertTrue(extracted.manifestHashVerified)
        assertArrayEquals(initBoot, extracted.outputFile.readBytes())
        assertNotNull(BootImageValidator.inspect(extracted.outputFile))

        // Canonical OP_DISCARD is 7; OP_ZUCCHINI (11) MUST be rejected!
        assertEquals(7, PayloadBinExtractor.OP_DISCARD)
        val zucchiniPayload = buildCanonicalAospPayloadBin("init_boot", initBoot, opTypeOverride = 11)
        try {
            PayloadBinExtractor.extractFirstMatching(
                payloadStream = ByteArrayInputStream(zucchiniPayload),
                preferredPartitions = listOf("init_boot"),
                outputDir = temp.newFolder("zucchini_out"),
                decompressOp = { _, bytes -> bytes },
            )
            fail("Expected OP_ZUCCHINI (11) to be rejected")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test(timeout = 5_000)
    fun lz4DecompressorRejectsOversizedBlockWithoutLoopingAndExtractsSamsungTar() {
        val (compressedFrame, expected) = buildCompressedLz4BlockFrame()
        val decoded = ByteArrayOutputStream()
        Lz4FrameDecompressor.decompress(ByteArrayInputStream(compressedFrame), decoded)
        assertArrayEquals(expected, decoded.toByteArray())

        // Craft an LZ4 block that declares 64 KiB max block (BD=0x40) but emits > 64 KiB match length.
        val bombBlock = ByteArrayOutputStream().apply {
            write(0x1F) // litLen=1, matchLen=15+4 + extra bytes
            write('A'.code)
            write(byteArrayOf(0x01, 0x00)) // offset=1
            repeat(260) { write(255) } // 260 * 255 = 66,300 > 65,536!
            write(0)
        }.toByteArray()
        val bombFrame = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x04, 0x22, 0x4D, 0x18))
            write(byteArrayOf(0x60, 0x40, 0x00))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bombBlock.size).array())
            write(bombBlock)
            write(byteArrayOf(0, 0, 0, 0))
        }.toByteArray()
        try {
            Lz4FrameDecompressor.decompress(ByteArrayInputStream(bombFrame), ByteArrayOutputStream())
            fail("Expected oversized LZ4 block to throw IOException immediately")
        } catch (_: IOException) {
            // Expected — terminates immediately without looping
        }

        val bootImg = makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)
        val lz4Boot = buildSyntheticLz4Frame(bootImg)
        val tar = buildSingleEntryTar("init_boot.img.lz4", lz4Boot)
        val (file, part) = FirmwareBootWorkbench.extractFromTarStream(
            ByteArrayInputStream(tar),
            listOf("init_boot", "boot"),
            temp.newFolder("tar_out"),
        )
        assertEquals("init_boot", part)
        assertArrayEquals(bootImg, file.readBytes())
    }

    @Test
    fun fastbootProtocolHandlesInfoTextDataLengthValidationAndShortWrites() {
        val initBootBytes = makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)
        val img = temp.newFile("magisk_patched.img").apply { writeBytes(initBootBytes) }
        val expectedHex = "%08x".format(initBootBytes.size)
        var downloadedBytes = 0
        var expectPayload = false
        val responses = ArrayDeque<String>()

        val mockTransport = object : FastbootTransport {
            override fun write(data: ByteArray, length: Int, timeoutMs: Int): Int {
                if (expectPayload) {
                    // Simulate short USB writes (max 4096 bytes per bulk transfer)
                    val chunk = minOf(length, 4096)
                    downloadedBytes += chunk
                    if (downloadedBytes >= initBootBytes.size) {
                        expectPayload = false
                        responses.addLast("TEXTTransfer complete")
                        responses.addLast("OKAY")
                    }
                    return chunk
                }
                val cmd = String(data, 0, length, Charsets.UTF_8)
                when {
                    cmd == "getvar:product" -> responses.addLast("OKAYshiba")
                    cmd == "getvar:unlocked" -> responses.addLast("OKAYyes")
                    cmd == "getvar:current-slot" -> responses.addLast("OKAYa")
                    cmd == "getvar:max-download-size" -> responses.addLast("OKAY0x10000000")
                    cmd == "getvar:serialno" -> responses.addLast("OKAYTEST123")
                    cmd.startsWith("download:") -> {
                        expectPayload = true
                        responses.addLast("INFOPreparing buffer")
                        responses.addLast("TEXTReady")
                        responses.addLast("DATA$expectedHex")
                    }
                    cmd == "flash:init_boot_a" -> {
                        responses.addLast("INFOSending init_boot_a")
                        responses.addLast("OKAY")
                    }
                    cmd == "reboot" -> responses.addLast("OKAY")
                    else -> responses.addLast("FAILunknown")
                }
                return length
            }

            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                val msg = responses.removeFirst().toByteArray(Charsets.UTF_8)
                System.arraycopy(msg, 0, buffer, 0, msg.size)
                return msg.size
            }

            override fun close() {}
        }

        val client = FastbootProtocolClient(mockTransport)
        val info = client.probeDeviceInfo()
        assertEquals("init_boot_a", info.targetPartitionFor("init_boot"))
        assertEquals("boot", info.copy(currentSlot = "").targetPartitionFor("boot"))

        val flashRes = client.flashBootImage("init_boot_a", img, info.maxDownloadSize)
        assertTrue(flashRes.ok)
        assertEquals(initBootBytes.size, downloadedBytes)
        assertTrue(client.reboot().ok)

        // Temp boot MUST reject ramdisk-only init_boot!
        try {
            client.tempBootImage(img, info.maxDownloadSize)
            fail("Expected tempBootImage to reject ramdisk-only init_boot")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Mismatched DATA length MUST throw IOException!
        val badDataClient = FastbootProtocolClient(object : FastbootTransport {
            override fun write(data: ByteArray, length: Int, timeoutMs: Int) = length
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                val msg = "DATA00000010".toByteArray()
                System.arraycopy(msg, 0, buffer, 0, msg.size)
                return msg.size
            }
            override fun close() {}
        })
        try {
            badDataClient.downloadImage(img, 0x10000000L)
            fail("Expected mismatched DATA length to throw")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test(timeout = 5_000)
    fun runBoundedCommandTerminatesHungProcessOnTimeout() {
        try {
            FirmwareBootWorkbench.runBoundedCommand(
                cmd = listOf("/bin/sh", "-c", "sleep 10"),
                envExtra = emptyMap(),
                stdinBytes = null,
                timeoutMs = 300L,
                maxStdoutBytes = 1024L,
            )
            fail("Expected timeout IOException")
        } catch (_: IOException) {
            // Expected — process killed cleanly
        }
    }

    @Test
    fun pcScriptsRejectMismatchedStockPartitionAndVerifyStockSha() {
        val snap = DeviceRootSnapshot(
            manufacturer = "Google", brand = "google", model = "Pixel 8", deviceCodename = "shiba",
            hardware = "shiba", androidRelease = "15", sdkInt = 35, securityPatch = "2026-12-05",
            abi = "arm64-v8a", kernelVersion = "6.1.75-android14-11", gkiKmi = "android14-6.1",
            isGkiKernel = true, abPartition = true, activeSlot = "_a", recommendedPartition = "init_boot",
            bootloaderStatus = BootloaderStatus.LOCKED, verifiedBootState = "green",
            devOptionsEnabled = true, usbDebuggingEnabled = true, oemUnlockAllowed = true,
            suBinaryPath = null, installedManagers = emptyList(), wirelessHelperOnline = true,
        )
        val initFile = temp.newFile("patched_init_boot.img").apply { writeBytes(makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)) }
        val initInfo = BootImageValidator.inspect(initFile)!!
        val patchedInit = PreparedBootImage("init_boot", "patched_init_boot.img", initFile, "Downloads/codex-root/patched_init_boot.img", initInfo, BootImageProvenance.PATCHED_USER)
        val factoryInit = PreparedBootImage("init_boot", "stock_init_boot_shiba.img", initFile, "Downloads/codex-root/stock_init_boot_shiba.img", initInfo, BootImageProvenance.VERIFIED_PAYLOAD_FACTORY, verifiedByManifest = true)
        val factoryBoot = PreparedBootImage("boot", "stock_boot_shiba.img", initFile, "Downloads/codex-root/stock_boot_shiba.img", initInfo, BootImageProvenance.VERIFIED_PAYLOAD_FACTORY, verifiedByManifest = true)
        val liveBackup = factoryInit.copy(provenance = BootImageProvenance.LIVE_SU_BACKUP, verifiedByManifest = false)

        // Mismatched stock/patched partitions MUST throw!
        try {
            FirmwareBootWorkbench.buildPcFlashScripts(snap, patchedInit, factoryBoot)
            fail("Expected mismatched stock/patched partitions to throw")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Live su backup, unverified archive, AND unverified raw .img MUST NOT generate stock restore scripts!
        val withoutRestore = FirmwareBootWorkbench.buildPcFlashScripts(snap, patchedInit, liveBackup)
        assertFalse(withoutRestore.containsKey("restore-stock-mac-linux.sh"))
        assertFalse(withoutRestore.containsKey("restore-stock-windows.bat"))
        val rawImport = factoryInit.copy(provenance = BootImageProvenance.IMPORTED_RAW_IMAGE, verifiedByManifest = false)
        assertFalse(FirmwareBootWorkbench.buildPcFlashScripts(snap, patchedInit, rawImport).containsKey("restore-stock-mac-linux.sh"))
        val archiveUnverified = factoryInit.copy(provenance = BootImageProvenance.EXTRACTED_ARCHIVE_UNVERIFIED, verifiedByManifest = false)
        assertFalse(FirmwareBootWorkbench.buildPcFlashScripts(snap, patchedInit, archiveUnverified).containsKey("restore-stock-mac-linux.sh"))

        // Manual Fastboot commands MUST use patched.partitionName rather than host snapshot.recommendedPartition!
        val bootFile = temp.newFile("patched_boot.img").apply { writeBytes(makeAndroidBootImage(headerVersion = 4, kernelSize = 65536, ramdiskSize = 4096)) }
        val bootInfo = BootImageValidator.inspect(bootFile)!!
        val patchedBoot = PreparedBootImage("boot", "patched_boot.img", bootFile, "Downloads/codex-root/patched_boot.img", bootInfo, BootImageProvenance.PATCHED_USER)
        val cmds = RootGuideAdvisor.buildFastbootCommands(snap, patchedBoot)
        assertTrue(cmds.any { it.contains("fastboot flash boot_a patched_boot.img") })
        assertFalse(cmds.any { it.contains("init_boot_a patched_boot.img") })

        // Matching verified factory stock generates SHA-256 verified restore scripts that stop on error!
        val withRestore = FirmwareBootWorkbench.buildPcFlashScripts(snap, patchedInit, factoryInit)
        assertTrue(withRestore["restore-stock-mac-linux.sh"]!!.contains("ACTUAL_SHA"))
        assertTrue(withRestore["restore-stock-mac-linux.sh"]!!.contains("EXPECTED_PRODUCT"))
        assertTrue(withRestore["restore-stock-windows.bat"]!!.contains("Get-FileHash"))
        assertTrue(withRestore["restore-stock-windows.bat"]!!.contains("|| (pause & exit /b 1)"))
    }

    @Test
    fun codexTerminalRouterParsesChatShellAndSlashCommands() {
        assertEquals(CodexTerminalAction.AskCodex("检查 git status"), CodexTerminalRouter.parse("检查 git status", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.RunShell("ls -la"), CodexTerminalRouter.parse("!ls -la", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.SwitchMode(CodexTerminalMode.SHELL), CodexTerminalRouter.parse("/sh", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.SwitchMode(CodexTerminalMode.CODEX), CodexTerminalRouter.parse("/codex", CodexTerminalMode.SHELL))
        assertEquals(CodexTerminalAction.NewChat, CodexTerminalRouter.parse("/new", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.Clear, CodexTerminalRouter.parse("/clear", CodexTerminalMode.SHELL))
        assertEquals(CodexTerminalAction.ShowModel, CodexTerminalRouter.parse("/model", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.Help, CodexTerminalRouter.parse("/help", CodexTerminalMode.CODEX))
        assertEquals(CodexTerminalAction.RunShell("git status"), CodexTerminalRouter.parse("git status", CodexTerminalMode.SHELL))
        assertEquals(CodexTerminalAction.RunShell("codex --version"), CodexTerminalRouter.parse("codex --version", CodexTerminalMode.SHELL))
        assertEquals(CodexTerminalAction.AskCodex("帮我修复构建失败"), CodexTerminalRouter.parse("codex 帮我修复构建失败", CodexTerminalMode.SHELL))
        assertEquals(CodexTerminalAction.SwitchMode(CodexTerminalMode.CODEX), CodexTerminalRouter.parse("codex", CodexTerminalMode.SHELL))
        assertNull(CodexTerminalRouter.parse("   ", CodexTerminalMode.CODEX))
    }

    @Test
    fun rootStrategyAdvisorAndTempRootScriptsSupportPermanentAndZeroFlashTempRoot() {
        val gkiPixel = DeviceRootSnapshot(
            manufacturer = "Google", brand = "google", model = "Pixel 9", deviceCodename = "tokay",
            hardware = "tokay", androidRelease = "15", sdkInt = 35, securityPatch = "2026-12-05",
            abi = "arm64-v8a", kernelVersion = "6.1.99-android14-11-g1234", gkiKmi = "android14-6.1",
            isGkiKernel = true, abPartition = true, activeSlot = "_a", recommendedPartition = "init_boot",
            bootloaderStatus = BootloaderStatus.UNLOCKED, verifiedBootState = "orange",
            devOptionsEnabled = true, usbDebuggingEnabled = true, oemUnlockAllowed = true,
            suBinaryPath = null, installedManagers = emptyList(), wirelessHelperOnline = true,
        )
        val gkiPlan = RootStrategyAdvisor.plan(gkiPixel)
        assertEquals(OfficialRootManager.KERNELSU_NEXT, gkiPlan.recommendedManager)
        assertTrue(gkiPlan.tempRootSupported)
        assertTrue(gkiPlan.gkiArtifactHint.contains("android14-6.1"))
        assertTrue(gkiPlan.tempRootCommands.any { it.contains("fastboot boot") })

        val samsung = gkiPixel.copy(manufacturer = "Samsung", brand = "samsung", model = "SM-S9380")
        val samsungPlan = RootStrategyAdvisor.plan(samsung)
        assertEquals(OfficialRootManager.MAGISK, samsungPlan.recommendedManager)
        assertFalse(samsungPlan.tempRootSupported)
        assertTrue(samsungPlan.tempRootCommands.isEmpty())

        // GKI kernel with empty KMI must stay consistent (GKI 2.0 wording, never contradicting as Non-GKI)
        val unknownKmiGki = gkiPixel.copy(kernelVersion = "6.1.99-gki", gkiKmi = "", isGkiKernel = true)
        val unknownKmiPlan = RootStrategyAdvisor.plan(unknownKmiGki)
        assertEquals(OfficialRootManager.KERNELSU, unknownKmiPlan.recommendedManager)
        assertTrue(unknownKmiPlan.permanentSummaryZh.contains("GKI 2.0"))
        assertFalse(unknownKmiPlan.permanentSummaryZh.contains("非 GKI"))
        assertTrue(unknownKmiPlan.permanentSummaryEn.contains("GKI 2.0"))
        assertFalse(unknownKmiPlan.permanentSummaryEn.contains("Non-GKI"))

        // Kernel-carrying boot.img generates zero-flash temp-root scripts; ramdisk-only init_boot does NOT.
        val bootFile = temp.newFile("temp_boot.img").apply { writeBytes(makeAndroidBootImage(headerVersion = 4, kernelSize = 65536, ramdiskSize = 4096)) }
        val bootImg = PreparedBootImage("boot", "temp_boot.img", bootFile, "Downloads/codex-root/temp_boot.img", BootImageValidator.inspect(bootFile)!!, BootImageProvenance.PATCHED_USER)
        val bootScripts = FirmwareBootWorkbench.buildPcFlashScripts(gkiPixel, bootImg, null)
        assertTrue(bootScripts["temp-root-mac-linux.sh"]!!.contains("fastboot boot"))
        assertTrue(bootScripts["temp-root-windows.bat"]!!.contains("fastboot boot"))

        // Dedicated temp-root bundle builder outputs ONLY temp-root scripts (never permanent flash scripts!)
        // and works cleanly even when device recommendedPartition is init_boot.
        val tempOnly = FirmwareBootWorkbench.buildTempRootPcScripts(gkiPixel, bootImg)
        assertEquals(setOf("temp-root-mac-linux.sh", "temp-root-windows.bat"), tempOnly.keys)
        assertTrue(tempOnly["temp-root-mac-linux.sh"]!!.contains("fastboot boot"))
        assertFalse(tempOnly["temp-root-mac-linux.sh"]!!.contains("fastboot flash"))

        // Disjoint cache prefixes prevent KernelSU_Next_ from colliding with KernelSU_
        assertFalse(OfficialRootManager.KERNELSU.cachePrefix == OfficialRootManager.KERNELSU_NEXT.cachePrefix)
        assertFalse(OfficialRootManager.KERNELSU_NEXT.cachePrefix.startsWith(OfficialRootManager.KERNELSU.cachePrefix))

        val initFile = temp.newFile("only_init.img").apply { writeBytes(makeAndroidBootImage(headerVersion = 4, kernelSize = 0, ramdiskSize = 65536)) }
        val initImg = PreparedBootImage("init_boot", "only_init.img", initFile, "Downloads/codex-root/only_init.img", BootImageValidator.inspect(initFile)!!, BootImageProvenance.PATCHED_USER)
        val initScripts = FirmwareBootWorkbench.buildPcFlashScripts(gkiPixel, initImg, null)
        assertFalse(initScripts.containsKey("temp-root-mac-linux.sh"))
        assertFalse(initScripts.containsKey("temp-root-windows.bat"))
        try {
            FirmwareBootWorkbench.buildTempRootPcScripts(gkiPixel, initImg)
            fail("Expected ramdisk-only init_boot to be rejected for temp-root bundle")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // setActiveSlot rejects non-a/b slots cleanly
        val dummyTransport = object : FastbootTransport {
            override fun write(data: ByteArray, length: Int, timeoutMs: Int): Int = length
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                val ok = "OKAY".toByteArray()
                System.arraycopy(ok, 0, buffer, 0, ok.size)
                return ok.size
            }
            override fun close() {}
        }
        val fb = FastbootProtocolClient(dummyTransport)
        assertTrue(fb.setActiveSlot("a").ok)
        assertTrue(fb.setActiveSlot("_b").ok)
        try {
            fb.setActiveSlot("c")
            fail("Expected invalid slot to throw")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
