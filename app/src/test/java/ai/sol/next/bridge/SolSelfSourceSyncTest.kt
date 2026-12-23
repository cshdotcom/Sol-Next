/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class SolSelfSourceSyncTest {

    @Test
    fun isSafeRelativeEntryPathRejectsTraversalAndAbsolutePaths() {
        assertTrue(SolSelfSourceSync.isSafeRelativeEntryPath("app/build.gradle.kts"))
        assertTrue(SolSelfSourceSync.isSafeRelativeEntryPath("./scripts/self-build-on-device.sh"))
        assertFalse(SolSelfSourceSync.isSafeRelativeEntryPath(""))
        assertFalse(SolSelfSourceSync.isSafeRelativeEntryPath("/etc/passwd"))
        assertFalse(SolSelfSourceSync.isSafeRelativeEntryPath("../escape.txt"))
        assertFalse(SolSelfSourceSync.isSafeRelativeEntryPath("app/../../escape.txt"))
        assertFalse(SolSelfSourceSync.isSafeRelativeEntryPath("app/foo\u0000bar"))
    }

    @Test
    fun extractTarGzExtractsFilesPreservesExecBitsHandlesPaxUtf8AndBlocksZipSlip() {
        val tarGz = buildTarGz(
            listOf(
                TarSpec("scripts/self-build-on-device.sh", "#!/usr/bin/env bash\necho ok\n", mode = 0b111101101),
                TarSpec("app/src/main/说明/中文路径测试.txt", "hello-codex-go", mode = 0b110100100, usePax = true),
                TarSpec("../evil-escape.txt", "should-not-write", mode = 0b110100100),
                TarSpec("/abs-evil.txt", "should-not-write", mode = 0b110100100),
            ),
        )
        val tmpRoot = Files.createTempDirectory("sol-self-source-test").toFile()
        val dest = File(tmpRoot, "repo")
        try {
            val count = SolSelfSourceSync.extractTarGz(ByteArrayInputStream(tarGz), dest)
            assertEquals(2, count)

            val script = File(dest, "scripts/self-build-on-device.sh")
            assertTrue(script.isFile)
            assertTrue("Expected executable bit preserved", script.canExecute())
            assertTrue(script.readText().contains("echo ok"))

            val utf8File = File(dest, "app/src/main/说明/中文路径测试.txt")
            assertTrue(utf8File.isFile)
            assertEquals("hello-codex-go", utf8File.readText())

            assertFalse(File(tmpRoot, "evil-escape.txt").exists())
            assertFalse(File(dest, "abs-evil.txt").exists())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun extractRealGradleGeneratedSourceArchiveWhenPresent() {
        val candidates = listOf(
            File("build/generated/solSelfSource/assets/codex-go-source/source.tgz"),
            File("app/build/generated/solSelfSource/assets/codex-go-source/source.tgz"),
        )
        val realArchive = candidates.firstOrNull { it.isFile } ?: return
        val tmpRoot = Files.createTempDirectory("sol-real-source-test").toFile()
        try {
            val count = realArchive.inputStream().use { SolSelfSourceSync.extractTarGz(it, tmpRoot) }
            assertTrue("Expected >=1400 extracted files from real archive, got $count", count >= 1400)
            assertTrue(File(tmpRoot, "settings.gradle.kts").isFile)
            val gradlew = File(tmpRoot, "gradlew")
            assertTrue(gradlew.isFile)
            assertTrue(gradlew.canExecute())
            val selfBuild = File(tmpRoot, "scripts/self-build-on-device.sh")
            assertTrue(selfBuild.isFile)
            assertTrue(selfBuild.canExecute())
            assertTrue(File(tmpRoot, "app/src/main/java/ai/sol/next/canvas/orbit/SolCcSwitchStudioSheet.kt").isFile)
            assertTrue(File(tmpRoot, "app/src/main/java/ai/sol/next/bridge/SolSelfSourceSync.kt").isFile)
            assertFalse(File(tmpRoot, "app/src/main/assets/tinyclip.onnx").exists())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private data class TarSpec(
        val path: String,
        val content: String,
        val mode: Int = 0b110100100,
        val usePax: Boolean = false,
    )

    private fun buildTarGz(entries: List<TarSpec>): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            for (e in entries) {
                val payload = e.content.toByteArray(Charsets.UTF_8)
                if (e.usePax) {
                    val body = "path=${e.path}\n".toByteArray(Charsets.UTF_8)
                    val recordLen = body.size + 1 + (body.size + 4).toString().length
                    val paxLine = "$recordLen ".toByteArray(Charsets.US_ASCII) + body
                    val exactLen = paxLine.size.let { len ->
                        val candidate = "$len ".toByteArray(Charsets.US_ASCII) + body
                        if (candidate.size == len) candidate
                        else "${candidate.size} ".toByteArray(Charsets.US_ASCII) + body
                    }
                    gz.write(tarHeader("PaxHeader", exactLen.size.toLong(), 0b110100100, 'x'))
                    gz.write(exactLen)
                    pad512(gz, exactLen.size)
                    gz.write(tarHeader("truncated.txt", payload.size.toLong(), e.mode, '0'))
                } else {
                    gz.write(tarHeader(e.path, payload.size.toLong(), e.mode, '0'))
                }
                gz.write(payload)
                pad512(gz, payload.size)
            }
            gz.write(ByteArray(1024))
        }
        return baos.toByteArray()
    }

    private fun pad512(out: GZIPOutputStream, size: Int) {
        val rem = size % 512
        if (rem != 0) out.write(ByteArray(512 - rem))
    }

    private fun tarHeader(name: String, size: Long, mode: Int, typeFlag: Char): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
        writeOctal(header, 100, 8, mode.toLong())
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, size)
        writeOctal(header, 136, 12, 1700000000L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(header, 263)
        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF)
        writeOctal(header, 148, 7, sum)
        header[155] = ' '.code.toByte()
        return header
    }

    private fun writeOctal(buf: ByteArray, off: Int, len: Int, value: Long) {
        val s = value.toString(8).padStart(len - 1, '0')
        val bytes = s.toByteArray(Charsets.US_ASCII)
        bytes.copyInto(buf, off, 0, minOf(bytes.size, len - 1))
        buf[off + len - 1] = 0
    }
}
