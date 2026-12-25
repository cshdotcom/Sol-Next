// Copyright 2026 Codex Go Contributors. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolPackRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun enforcesHttpsHostAllowlistAndReservedCommands() {
        val repo = SolPackRepository(temp.newFolder("packs"), currentVersionCode = 1094)
        assertTrue(repo.isAllowedUrl("https://dl.solnext.app/packs/manifest.json"))
        assertTrue(repo.isAllowedUrl("https://github.com/chongyangzhang92-hub/codex-go/releases/download/packs-v1/a.solpack"))
        assertFalse(repo.isAllowedUrl("http://dl.solnext.app/packs/manifest.json"))
        assertFalse(repo.isAllowedUrl("https://evil.example.com/packs/a.solpack"))

        val fakeSha = "a".repeat(64)
        val raw = """
            {
              "schemaVersion": 1,
              "updatedAt": "2026-12-23T10:00:00Z",
              "packs": [
                {
                  "id": "valid-cli",
                  "name": "Valid CLI",
                  "nameZh": "合法工具",
                  "kind": "cli-tool",
                  "version": "1.0.0",
                  "sizeBytes": 1234,
                  "sha256": "$fakeSha",
                  "minVersionCode": 1094,
                  "urls": ["https://dl.solnext.app/packs/valid-cli.solpack"],
                  "entrypoint": "bin/tool.mjs",
                  "binCommand": "cs",
                  "binRuntime": "bun"
                },
                {
                  "id": "shadow-codex",
                  "name": "Shadow Codex",
                  "kind": "cli-tool",
                  "version": "1.0.0",
                  "sizeBytes": 1234,
                  "sha256": "$fakeSha",
                  "minVersionCode": 1094,
                  "urls": ["https://dl.solnext.app/packs/shadow.solpack"],
                  "entrypoint": "bin/codex.mjs",
                  "binCommand": "codex",
                  "binRuntime": "bun"
                },
                {
                  "id": "untrusted-host",
                  "name": "Untrusted",
                  "kind": "web-app",
                  "version": "1.0.0",
                  "sizeBytes": 1234,
                  "sha256": "$fakeSha",
                  "minVersionCode": 1094,
                  "urls": ["https://evil.example.com/a.solpack"],
                  "entrypoint": "index.html",
                  "webMountPath": "/euphony/"
                }
              ]
            }
        """.trimIndent()

        val catalog = repo.parseCatalog(raw)
        assertEquals(1, catalog.packs.size)
        assertEquals("valid-cli", catalog.packs.single().id)
    }

    @Test
    fun downloadsResumesVerifiesExtractsUpgradesSyncsBinsAndUninstalls() = runBlocking {
        val archiveV1 = buildZip(
            mapOf(
                "bin/cs.mjs" to "console.log('cs-v1');\n".toByteArray(),
                "package.json" to """{"name":"codex-security","version":"0.16.0"}""".toByteArray(),
            ),
        )
        val shaV1 = sha256(archiveV1)
        val archiveV2 = buildZip(
            mapOf(
                "bin/cs.mjs" to "console.log('cs-v2');\n".toByteArray(),
                "package.json" to """{"name":"codex-security","version":"0.16.1"}""".toByteArray(),
            ),
        )
        val shaV2 = sha256(archiveV2)

        var currentArchive = archiveV1
        var currentVersion = "0.16.0"
        var currentSha = shaV1
        var rangeHits = 0

        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = thread(isDaemon = true) {
            while (running.get()) {
                val sock = try { serverSocket.accept() } catch (_: Exception) { break }
                try {
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val reqLine = reader.readLine() ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(":").trim()
                            }
                        }
                        val out = s.getOutputStream()
                        when (path) {
                            "/packs/manifest.json" -> {
                                val body = """
                                    {
                                      "schemaVersion": 1,
                                      "updatedAt": "2026-12-23T10:00:00Z",
                                      "packs": [
                                        {
                                          "id": "codex-security",
                                          "name": "Codex Security",
                                          "nameZh": "Codex Security",
                                          "kind": "cli-tool",
                                          "version": "$currentVersion",
                                          "sizeBytes": ${currentArchive.size},
                                          "sha256": "$currentSha",
                                          "minVersionCode": 1094,
                                          "urls": ["http://127.0.0.1:$port/packs/cs.solpack"],
                                          "entrypoint": "bin/cs.mjs",
                                          "binCommand": "cs",
                                          "binRuntime": "bun"
                                        }
                                      ]
                                    }
                                """.trimIndent().toByteArray(Charsets.UTF_8)
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                                out.flush()
                            }
                            "/packs/cs.solpack" -> {
                                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                    val start = rangeHeader.removePrefix("bytes=").substringBefore("-").toInt()
                                    val slice = currentArchive.copyOfRange(start, currentArchive.size)
                                    rangeHits++
                                    out.write(
                                        "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-${currentArchive.size - 1}/${currentArchive.size}\r\nContent-Length: ${slice.size}\r\nConnection: close\r\n\r\n"
                                            .toByteArray(),
                                    )
                                    out.write(slice)
                                    out.flush()
                                } else {
                                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${currentArchive.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.write(currentArchive)
                                    out.flush()
                                }
                            }
                            else -> {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            val root = temp.newFolder("codex-packs")
            val repo = SolPackRepository(
                rootDir = root,
                currentVersionCode = 1094,
                manifestUrls = listOf("http://127.0.0.1:$port/packs/manifest.json"),
                allowLoopbackHttp = true,
            )

            // Seed a partial file to verify HTTP 206 Range resume works!
            val staging = File(root, ".staging").apply { mkdirs() }
            val half = archiveV1.size / 2
            File(staging, "codex-security-${shaV1.take(16)}.part").writeBytes(archiveV1.copyOfRange(0, half))

            val catalog1 = repo.fetchCatalog()
            assertEquals(1, catalog1.packs.size)
            val installed1 = repo.installPack(catalog1.packs.single())
            assertEquals("0.16.0", installed1.version)
            assertEquals(1, rangeHits)
            assertEquals("console.log('cs-v1');\n", installed1.entryFile().readText())
            assertEquals("0.16.0", File(root, "codex-security/current.txt").readText().trim())

            // Sync W^X pack-bins descriptors & symlinks.
            val libexec = temp.newFolder("libexec")
            val binDir = temp.newFolder("bin")
            val fakeExec = temp.newFile("libsol_t_exec.so").apply { writeText("elf") }
            repo.syncPackBinDescriptors(libexec, binDir, fakeExec.absolutePath)
            val desc = File(libexec, "pack-bins/cs")
            assertTrue(desc.isFile)
            assertEquals("bun\n${installed1.entryFile().absolutePath}\n", desc.readText())
            assertEquals(fakeExec.absolutePath, Files.readSymbolicLink(File(binDir, "cs").toPath()).toString())

            // Upgrade to v2 atomically and verify old version is pruned.
            currentArchive = archiveV2
            currentVersion = "0.16.1"
            currentSha = shaV2
            val catalog2 = repo.fetchCatalog()
            val installed2 = repo.installPack(catalog2.packs.single())
            assertEquals("0.16.1", installed2.version)
            assertEquals("console.log('cs-v2');\n", installed2.entryFile().readText())
            assertFalse(File(root, "codex-security/versions/0.16.0").exists())

            repo.syncPackBinDescriptors(libexec, binDir, fakeExec.absolutePath)
            assertEquals("bun\n${installed2.entryFile().absolutePath}\n", desc.readText())

            // Uninstall and verify clean removal of descriptors and symlinks.
            assertTrue(repo.uninstallPack("codex-security"))
            assertTrue(repo.loadInstalled().isEmpty())
            assertFalse(File(root, "codex-security").exists())
            repo.syncPackBinDescriptors(libexec, binDir, fakeExec.absolutePath)
            assertFalse(desc.exists())
            assertFalse(Files.exists(File(binDir, "cs").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { serverThread.join(1000) }
        }
    }

    @Test
    fun rejectsShaMismatchAndZipSlip() = runBlocking {
        val evilZip = buildZip(mapOf("../escape.txt" to "pwned".toByteArray(), "bin/ok.mjs" to "ok".toByteArray()))
        val evilSha = sha256(evilZip)
        val root = temp.newFolder("packs-sec")
        val repo = SolPackRepository(root, currentVersionCode = 1094)

        val badShaSpec = SolPackRepository.PackSpec(
            id = "bad-sha",
            name = "Bad SHA",
            nameZh = "坏校验",
            summary = "",
            summaryZh = "",
            category = "cli",
            kind = SolPackRepository.KIND_CLI_TOOL,
            version = "1.0.0",
            sizeBytes = evilZip.size.toLong(),
            sha256 = "0".repeat(64),
            minVersionCode = 1094,
            urls = listOf("https://dl.solnext.app/packs/bad.solpack"),
            entrypoint = "bin/ok.mjs",
            binCommand = "cs",
            binRuntime = "bun",
        )
        try {
            repo.importLocalArchive(badShaSpec, evilZip.inputStream())
            fail("Expected SecurityException on SHA mismatch")
        } catch (_: SecurityException) {
            // expected
        }

        val zipSlipSpec = badShaSpec.copy(id = "zip-slip", sha256 = evilSha)
        try {
            repo.importLocalArchive(zipSlipSpec, evilZip.inputStream())
            fail("Expected IllegalStateException on zip-slip")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertFalse(File(root, "escape.txt").exists())
        assertTrue(repo.loadInstalled().isEmpty())
    }

    private fun specFor(archive: ByteArray) = SolPackRepository.PackSpec(
        id = "sample-tool", name = "Sample", nameZh = "测试", summary = "", summaryZh = "",
        category = "cli", kind = SolPackRepository.KIND_CLI_TOOL, version = "1.0",
        sizeBytes = archive.size.toLong(), sha256 = sha256(archive), minVersionCode = 1094,
        urls = listOf("https://dl.solnext.app/packs/sample.solpack"), entrypoint = "bin/sample.mjs",
        binCommand = "sample", binRuntime = "bun",
    )

    @Test
    fun checksFirstLoginUpgradeIntervalAndAutoSelection() = runBlocking {
        val now = 100_000_000L
        val policy = PackAutoUpdatePolicy
        assertTrue(policy.due(now, 0, 1095, 0, 7, 0))
        assertTrue(policy.due(now, now - 1, 1095, 1094, 7, 7))
        assertTrue(policy.due(now, now - 1, 1095, 1095, 8, 7))
        assertTrue(policy.due(now, now - policy.INTERVAL_MS, 1095, 1095, 7, 7))
        assertFalse(policy.due(now, now - 1, 1095, 1095, 7, 7))

        val zip = buildZip(mapOf("bin/sample.mjs" to "sample".toByteArray()))
        val spec = specFor(zip)
        val market = spec.copy(id = SolPackRepository.PACK_ID_PLUGINS, kind = SolPackRepository.KIND_MARKETPLACE,
            binCommand = null, binRuntime = null)
        assertTrue(policy.eligible(market, null, 1094, false))
        assertFalse(policy.eligible(market, null, 1094, true))
        assertFalse(policy.eligible(market, null, 1093, false))
        assertTrue(policy.eligible(spec, null, 1094, false))
        assertFalse(policy.eligible(spec, null, 1094, true))
        val repo = SolPackRepository(temp.newFolder(), 1094)
        val installed = repo.importLocalArchive(spec, zip.inputStream())
        val update = spec.copy(sha256 = "a".repeat(64))
        assertTrue(policy.eligible(update, installed, 1094, false))
        assertFalse(policy.eligible(update, installed, 1094, true))
        assertFalse(policy.eligible(update.copy(binCommand = "renamed"), installed, 1094, false))
        assertFalse(policy.eligible(spec.copy(version = "2.0"), installed, 1094, false))
        // This must hit the installed SHA and complete without a network source.
        assertEquals(installed, repo.installPack(spec.copy(urls = emptyList())))
    }

    @Test
    fun republishedVersionStagesSeparatelyAndPreservesWorkingEntryOnFailure() = runBlocking {
        val repo = SolPackRepository(temp.newFolder(), 1094)
        val old = buildZip(mapOf("bin/sample.mjs" to "before".toByteArray()))
        val bad = buildZip(mapOf("bin/missing.mjs" to "invalid".toByteArray()))
        val newer = buildZip(mapOf("bin/sample.mjs" to "after".toByteArray()))
        val original = repo.importLocalArchive(specFor(old), old.inputStream())
        try {
            repo.importLocalArchive(specFor(bad), bad.inputStream())
            fail("Expected missing entrypoint")
        } catch (_: IllegalStateException) {}
        assertEquals("before", repo.loadInstalled().values.single().entryFile().readText())
        val replaced = repo.importLocalArchive(specFor(newer), newer.inputStream())
        assertNotEquals(original.installDir, replaced.installDir)
        assertEquals("after", repo.loadInstalled().values.single().entryFile().readText())
        assertFalse(original.rootFile().exists())
    }

    @Test
    fun preservesExistingCommandsAndRejectsReservedOrInvalidNames() = runBlocking {
        val repo = SolPackRepository(temp.newFolder(), 1094)
        val zip = buildZip(mapOf("bin/sample.mjs" to "sample".toByteArray()))
        val spec = specFor(zip)
        for (bad in listOf(spec.copy(binCommand = "ls"), spec.copy(binCommand = "tar"),
            spec.copy(binCommand = "codex"), spec.copy(binCommand = "../other"), spec.copy(id = "../other"),
            spec.copy(entrypoint = "../sample"), spec.copy(version = "../other"))) {
            try {
                repo.importLocalArchive(bad, zip.inputStream())
                fail("Should reject invalid or reserved entry")
            } catch (_: IllegalArgumentException) {}
        }
        repo.importLocalArchive(spec, zip.inputStream())
        val libexec = temp.newFolder()
        val bin = temp.newFolder()
        val exec = temp.newFile()
        val link = File(bin, "sample")
        link.writeText("user command")
        repo.syncPackBinDescriptors(libexec, bin, exec.absolutePath)
        assertEquals("user command", link.readText())
        assertFalse(File(libexec, "pack-bins/sample").exists())
        link.delete()
        repo.syncPackBinDescriptors(libexec, bin, exec.absolutePath)
        assertEquals(exec.toPath(), Files.readSymbolicLink(link.toPath()))
        // An in-place APK upgrade changes the absolute native library directory.
        link.delete()
        Files.createSymbolicLink(link.toPath(), File("/data/app/old-install/lib/arm64", exec.name).toPath())
        repo.syncPackBinDescriptors(libexec, bin, exec.absolutePath)
        assertEquals(exec.toPath(), Files.readSymbolicLink(link.toPath()))
        val custom = temp.newFile()
        link.delete()
        Files.createSymbolicLink(link.toPath(), custom.toPath())
        repo.uninstallPack(spec.id)
        repo.syncPackBinDescriptors(libexec, bin, exec.absolutePath)
        assertEquals(custom.toPath(), Files.readSymbolicLink(link.toPath()))
        try {
            repo.uninstallPack("../other")
            fail("Expected invalid pack id")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun cancellingBlockedRequestClosesConnectionPromptly() = runBlocking {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val request = kotlinx.coroutines.CompletableDeferred<Unit>()
        val observed = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val thread = thread(isDaemon = true) {
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrBlank()) { }
                request.complete(Unit)
                observed.complete(reader.read() < 0)
            }
        }
        try {
            val repo = SolPackRepository(temp.newFolder(), 1094,
                manifestUrls = listOf("http://127.0.0.1:${server.localPort}/manifest.json"), allowLoopbackHttp = true)
            val job = launch { repo.fetchCatalog() }
            kotlinx.coroutines.withTimeout(2500) {
                request.await()
                job.cancel()
                job.join()
                assertTrue(observed.await())
            }
        } finally {
            server.close()
            thread.join(1000)
        }
    }
}
