// Copyright 2026 Codex Go Contributors. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolTermuxEnvironment
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM, Android-independent core engine for Codex Go's hot-pluggable on-demand extension packs.
 *
 * Security invariants:
 * - Only pinned HTTPS hosts may serve manifests and `.solpack` archives (with manual redirect validation).
 * - Every archive is SHA-256 verified against the manifest before extraction.
 * - Zip extraction enforces canonical path containment, rejects symlinks / `..` / NUL bytes / oversized trees.
 * - Activation is atomic (`.tmp` -> `versions/<ver>` -> `current.txt` + `installed.json` rename) so
 *   interrupted downloads or crashes never corrupt an active pack.
 * - CLI tools never execute downloaded ELF binaries (Android 10-16 W^X compliant): they register
 *   a 2-line descriptor (`<runtime>\n<scriptPath>`) consumed by `libsol_t_exec.so`.
 */
class SolPackRepository(
    val rootDir: File,
    private val currentVersionCode: Int,
    private val client: OkHttpClient = defaultHttpClient(),
    private val manifestUrls: List<String> = DEFAULT_MANIFEST_URLS,
    private val allowLoopbackHttp: Boolean = false,
) {
    data class PackSpec(
        val id: String,
        val name: String,
        val nameZh: String,
        val summary: String,
        val summaryZh: String,
        val category: String,
        val kind: String,
        val version: String,
        val sizeBytes: Long,
        val sha256: String,
        val minVersionCode: Int,
        val urls: List<String>,
        val entrypoint: String,
        val binCommand: String? = null,
        val binRuntime: String? = null,
        val webMountPath: String? = null,
        val restartRequired: Boolean = false,
        val samplePromptZh: String? = null,
        val samplePromptEn: String? = null,
    )

    data class PackCatalog(
        val schemaVersion: Int,
        val updatedAt: String,
        val packs: List<PackSpec>,
    )

    data class InstalledPack(
        val id: String,
        val version: String,
        val sha256: String,
        val sizeBytes: Long,
        val installedAtMs: Long,
        val kind: String,
        val installDir: String,
        val entrypoint: String,
        val binCommand: String? = null,
        val binRuntime: String? = null,
        val webMountPath: String? = null,
        val restartRequired: Boolean = false,
    ) {
        fun rootFile(): File = File(installDir)
        fun entryFile(): File = File(installDir, entrypoint)
    }

    enum class Phase { IDLE, DOWNLOADING, VERIFYING, EXTRACTING, INSTALLED, ERROR }

    data class TransferState(
        val packId: String,
        val phase: Phase = Phase.IDLE,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val speedBytesPerSec: Long = 0L,
        val activeHost: String = "",
        val errorMessage: String? = null,
    ) {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    private val mutex = Mutex()
    private val stagingDir get() = safeDir(rootDir, ".staging")
    private val manifestCacheFile get() = File(rootDir, "manifest-cache.json")
    private val installedFile get() = File(rootDir, "installed.json")

    companion object {
        const val PUBLIC_MANIFEST_URL = "https://dl.solnext.app/packs/manifest.json"
        const val FALLBACK_MANIFEST_URL =
            "https://github.com/chongyangzhang92-hub/codex-go/releases/download/packs-v1/manifest.json"
        val DEFAULT_MANIFEST_URLS = listOf(PUBLIC_MANIFEST_URL, FALLBACK_MANIFEST_URL)

        const val KIND_MARKETPLACE = "marketplace"
        const val KIND_CLI_TOOL = "cli-tool"
        const val KIND_WEB_APP = "web-app"

        const val PACK_ID_PLUGINS = "openai-plugins-latest"
        const val PACK_ID_SECURITY = "codex-security"
        const val PACK_ID_EUPHONY = "euphony"
        const val PACK_ID_TUNNEL = "mcp-tunnel"

        private const val MAX_MANIFEST_BYTES = 512L * 1024L
        private const val MAX_ARCHIVE_BYTES = 128L * 1024L * 1024L
        private const val MAX_UNPACKED_BYTES = 256L * 1024L * 1024L
        private const val MAX_ZIP_ENTRIES = 16_000
        private const val MAX_REDIRECTS = 5

        private val PACK_ID_RE = Regex("^[a-z0-9][a-z0-9-]{1,47}$")
        private val VERSION_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$")
        private val SHA256_RE = Regex("^[0-9a-f]{64}$")
        private val BIN_CMD_RE = Regex("^[a-z][a-z0-9_-]{0,31}$")
        private val WEB_MOUNT_RE = Regex("^/[a-z0-9-]+/$")
        private val ALLOWED_RUNTIMES = setOf("bun", "node", "python3", "bash")
        private val RESERVED_BIN_COMMANDS = setOf(
            "codex", "bun", "bunx", "node", "npm", "npx",
            "python", "python3", "python3.12", "pip", "pip3", "pip3.12", "pkg",
            "git", "bash", "sh", "ash", "busybox", "curl", "rg", "fd", "jq",
            "sqlite3", "sol-run", "sol-exec", "sol_t_exec",
        ) + SolTermuxEnvironment.BUSYBOX_APPLETS
        private val ALLOWED_HOSTS = setOf(
            "dl.solnext.app",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "raw.githubusercontent.com",
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        internal fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(128 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        internal fun removeTreeSafely(tree: File) {
            val path = tree.toPath()
            if (!Files.exists(path, NOFOLLOW_LINKS)) return
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
                return
            }
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        internal fun writeTextAtomic(target: File, text: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(target)) throw IOException("无法原子写入 ${target.name}")
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    internal fun isAllowedUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        if (allowLoopbackHttp && parsed.scheme == "http" && (parsed.host == "127.0.0.1" || parsed.host == "localhost")) {
            return true
        }
        return parsed.scheme == "https" && parsed.host.lowercase() in ALLOWED_HOSTS
    }

    internal fun parseCatalog(rawJson: String): PackCatalog {
        val root = JSONObject(rawJson)
        val schemaVersion = root.optInt("schemaVersion", 0)
        require(schemaVersion == 1) { "Unsupported pack manifest schemaVersion=$schemaVersion" }
        val updatedAt = root.optString("updatedAt", "").trim()
        val array = root.optJSONArray("packs") ?: JSONArray()
        val packs = ArrayList<PackSpec>(array.length())
        val seenIds = HashSet<String>()
        val commands = HashSet<String>()
        val mounts = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val version = obj.optString("version", "").trim()
            val sha256 = obj.optString("sha256", "").trim().lowercase()
            val kind = obj.optString("kind", "").trim()
            val entrypoint = obj.optString("entrypoint", "").trim()
            val sizeBytes = obj.optLong("sizeBytes", -1L)
            val minVersionCode = obj.optInt("minVersionCode", 1)
            if (!PACK_ID_RE.matches(id) || id in seenIds) continue
            if (!VERSION_RE.matches(version) || version.contains("..")) continue
            if (!SHA256_RE.matches(sha256)) continue
            if (sizeBytes !in 1L..MAX_ARCHIVE_BYTES) continue
            if (kind !in setOf(KIND_MARKETPLACE, KIND_CLI_TOOL, KIND_WEB_APP)) continue
            if (!isSafeRelativePath(entrypoint)) continue

            val urlsArray = obj.optJSONArray("urls") ?: JSONArray()
            val urls = ArrayList<String>(urlsArray.length())
            for (u in 0 until urlsArray.length()) {
                val url = urlsArray.optString(u, "").trim()
                if (isAllowedUrl(url)) urls.add(url)
            }
            if (urls.isEmpty()) continue

            val binCommand = obj.optString("binCommand", "").trim().takeIf { it.isNotEmpty() }
            val binRuntime = obj.optString("binRuntime", "").trim().takeIf { it.isNotEmpty() }
            if (kind == KIND_CLI_TOOL) {
                if (binCommand == null || !BIN_CMD_RE.matches(binCommand) || binCommand in RESERVED_BIN_COMMANDS) continue
                if (binRuntime == null || binRuntime !in ALLOWED_RUNTIMES) continue
            }
            val webMountPath = obj.optString("webMountPath", "").trim().takeIf { it.isNotEmpty() }
            if (kind == KIND_WEB_APP) {
                if (webMountPath == null || !WEB_MOUNT_RE.matches(webMountPath)) continue
            }
            if (kind != KIND_CLI_TOOL && (binCommand != null || binRuntime != null)) continue
            if (kind != KIND_WEB_APP && webMountPath != null) continue
            if (binCommand != null && !commands.add(binCommand)) continue
            if (webMountPath != null && !mounts.add(webMountPath)) continue
            seenIds.add(id)
            packs.add(
                PackSpec(
                    id = id,
                    name = obj.optString("name", id).trim().ifEmpty { id },
                    nameZh = obj.optString("nameZh", obj.optString("name", id)).trim().ifEmpty { id },
                    summary = obj.optString("summary", "").trim(),
                    summaryZh = obj.optString("summaryZh", obj.optString("summary", "")).trim(),
                    category = obj.optString("category", kind).trim(),
                    kind = kind,
                    version = version,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                    minVersionCode = minVersionCode,
                    urls = urls,
                    entrypoint = entrypoint,
                    binCommand = binCommand,
                    binRuntime = binRuntime,
                    webMountPath = webMountPath,
                    restartRequired = obj.optBoolean("restartRequired", false),
                    samplePromptZh = obj.optString("samplePromptZh", "").trim().takeIf { it.isNotEmpty() },
                    samplePromptEn = obj.optString("samplePromptEn", "").trim().takeIf { it.isNotEmpty() },
                ),
            )
        }
        return PackCatalog(schemaVersion = schemaVersion, updatedAt = updatedAt, packs = packs)
    }

    private fun isSafeRelativePath(rel: String): Boolean {
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains('\\') || rel.any { it.isISOControl() }) return false
        return rel.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun validate(spec: PackSpec) {
        require(PACK_ID_RE.matches(spec.id) && VERSION_RE.matches(spec.version) && ".." !in spec.version)
        require(SHA256_RE.matches(spec.sha256) && spec.sizeBytes in 1..MAX_ARCHIVE_BYTES)
        require(isSafeRelativePath(spec.entrypoint) && spec.entrypoint != ".ready")
        require(spec.kind in setOf(KIND_MARKETPLACE, KIND_CLI_TOOL, KIND_WEB_APP))
        if (spec.kind == KIND_CLI_TOOL) {
            require(validCommand(spec.binCommand) && spec.binRuntime in ALLOWED_RUNTIMES)
        } else require(spec.binCommand == null && spec.binRuntime == null)
        if (spec.kind == KIND_WEB_APP) require(WEB_MOUNT_RE.matches(spec.webMountPath.orEmpty()))
        else require(spec.webMountPath == null)
        check(currentVersionCode >= spec.minVersionCode) { "需要升级到 Build ${spec.minVersionCode}" }
    }

    private fun validCommand(name: String?) = name != null &&
        BIN_CMD_RE.matches(name) && name !in RESERVED_BIN_COMMANDS

    private fun safeDir(parent: File, name: String): File {
        val result = File(parent, name)
        require(!Files.isSymbolicLink(result.toPath()) && (result.mkdirs() || result.isDirectory))
        return result
    }

    fun loadCachedCatalog(): PackCatalog? {
        if (!manifestCacheFile.isFile || manifestCacheFile.length() !in 1..MAX_MANIFEST_BYTES) return null
        return runCatching { parseCatalog(manifestCacheFile.readText(Charsets.UTF_8)) }.getOrNull()
    }

    suspend fun fetchCatalog(): PackCatalog = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        for (url in manifestUrls) {
            if (!isAllowedUrl(url)) continue
            try {
                val raw = fetchUtf8WithRedirects(url, MAX_MANIFEST_BYTES)
                val parsed = parseCatalog(raw)
                rootDir.mkdirs()
                writeTextAtomic(manifestCacheFile, raw)
                return@withContext parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                lastError = e
            }
        }
        throw IOException("无法获取扩展包清单：${lastError?.message ?: "网络不可用"}", lastError)
    }

    fun loadInstalled(): Map<String, InstalledPack> {
        if (!installedFile.isFile || installedFile.length() !in 1..MAX_MANIFEST_BYTES) return emptyMap()
        return runCatching {
            val root = JSONObject(installedFile.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("installed") ?: JSONArray()
            val result = LinkedHashMap<String, InstalledPack>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val version = obj.optString("version", "")
                val installDir = obj.optString("installDir", "")
                val entrypoint = obj.optString("entrypoint", "")
                val dir = File(installDir)
                val readyMarker = File(dir, ".ready")
                val entry = File(dir, entrypoint)
                if (!PACK_ID_RE.matches(id) || !VERSION_RE.matches(version)) continue
                val sha = obj.optString("sha256", "")
                val parent = File(rootDir, "$id/versions")
                if (!SHA256_RE.matches(sha) || !isSafeRelativePath(entrypoint) || entrypoint == ".ready") continue
                if (dir.parentFile != parent.absoluteFile || dir.name !in setOf(version, "$version-$sha")) continue
                if (dir.canonicalFile != File(rootDir.canonicalFile, "$id/versions/${dir.name}")) continue
                if (!Files.isRegularFile(readyMarker.toPath(), NOFOLLOW_LINKS) || readyMarker.length() > 256L ||
                    readyMarker.readText() != "$id\n$version\n$sha\n" || !entry.isFile ||
                    !entry.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                result[id] = InstalledPack(
                    id = id,
                    version = version,
                    sha256 = obj.optString("sha256", ""),
                    sizeBytes = obj.optLong("sizeBytes", 0L),
                    installedAtMs = obj.optLong("installedAtMs", 0L),
                    kind = obj.optString("kind", ""),
                    installDir = dir.absolutePath,
                    entrypoint = entrypoint,
                    binCommand = obj.optString("binCommand", "").takeIf { it.isNotEmpty() },
                    binRuntime = obj.optString("binRuntime", "").takeIf { it.isNotEmpty() },
                    webMountPath = obj.optString("webMountPath", "").takeIf { it.isNotEmpty() },
                    restartRequired = obj.optBoolean("restartRequired", false),
                )
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun saveInstalledLocked(map: Map<String, InstalledPack>) {
        rootDir.mkdirs()
        val arr = JSONArray()
        for (p in map.values.sortedBy { it.id }) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("version", p.version)
                    .put("sha256", p.sha256)
                    .put("sizeBytes", p.sizeBytes)
                    .put("installedAtMs", p.installedAtMs)
                    .put("kind", p.kind)
                    .put("installDir", p.installDir)
                    .put("entrypoint", p.entrypoint)
                    .put("binCommand", p.binCommand.orEmpty())
                    .put("binRuntime", p.binRuntime.orEmpty())
                    .put("webMountPath", p.webMountPath.orEmpty())
                    .put("restartRequired", p.restartRequired),
            )
        }
        val payload = JSONObject()
            .put("schemaVersion", 1)
            .put("installed", arr)
            .toString(2)
        writeTextAtomic(installedFile, payload)
    }

    suspend fun installPack(
        spec: PackSpec,
        bytesPerSecond: Long = 0,
        onState: (TransferState) -> Unit = {},
    ): InstalledPack = withContext(Dispatchers.IO) {
        validate(spec)
        loadInstalled()[spec.id]?.takeIf { it.sha256 == spec.sha256 }?.let { return@withContext it }
        val partFile = File(stagingDir, "${spec.id}-${spec.sha256.take(16)}.part")
        require(!Files.isSymbolicLink(partFile.toPath()))
        var lastErr: Throwable? = null
        var downloaded = false

        for (rawUrl in spec.urls) {
            if (!isAllowedUrl(rawUrl)) continue
            val host = rawUrl.toHttpUrlOrNull()?.host.orEmpty()
            try {
                downloadWithRangeResume(
                    rawUrl = rawUrl,
                    partFile = partFile,
                    expectedSize = spec.sizeBytes,
                    bytesPerSecond = bytesPerSecond,
                    onProgress = { got, total, speed ->
                        onState(
                            TransferState(
                                packId = spec.id,
                                phase = Phase.DOWNLOADING,
                                downloadedBytes = got,
                                totalBytes = if (total > 0L) total else spec.sizeBytes,
                                speedBytesPerSec = speed,
                                activeHost = host,
                            ),
                        )
                    },
                )
                downloaded = true
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                lastErr = e
            }
        }
        if (!downloaded) {
            val msg = lastErr?.message ?: "全部下载源均失败"
            onState(TransferState(spec.id, Phase.ERROR, errorMessage = msg))
            throw IOException("下载 ${spec.nameZh} 失败：$msg", lastErr)
        }

        try {
            onState(
                TransferState(
                    packId = spec.id,
                    phase = Phase.VERIFYING,
                    downloadedBytes = partFile.length(),
                    totalBytes = spec.sizeBytes,
                ),
            )
            val actualSha = sha256File(partFile)
            if (actualSha != spec.sha256) {
                partFile.delete()
                throw SecurityException("SHA-256 校验失败，已自动清理损坏文件")
            }

            onState(
                TransferState(
                    packId = spec.id,
                    phase = Phase.EXTRACTING,
                    downloadedBytes = spec.sizeBytes,
                    totalBytes = spec.sizeBytes,
                ),
            )
            val installed = activateArchive(spec, partFile)
            partFile.delete()
            onState(
                TransferState(
                    packId = spec.id,
                    phase = Phase.INSTALLED,
                    downloadedBytes = spec.sizeBytes,
                    totalBytes = spec.sizeBytes,
                ),
            )
            installed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onState(TransferState(spec.id, Phase.ERROR, errorMessage = e.message ?: "安装失败"))
            throw e
        }
    }

    /** Offline import from a local `.solpack` file stream, enforcing the exact same SHA-256 and zip safety rules. */
    suspend fun importLocalArchive(
        spec: PackSpec,
        input: InputStream,
        onState: (TransferState) -> Unit = {},
    ): InstalledPack = withContext(Dispatchers.IO) {
        validate(spec)
        val partFile = File(stagingDir, "${spec.id}-import-${UUID.randomUUID()}.part")
        try {
            var written = 0L
            val buf = ByteArray(128 * 1024)
            FileOutputStream(partFile).use { out ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    written += n
                    require(written <= MAX_ARCHIVE_BYTES) { "扩展包超出大小限制" }
                    out.write(buf, 0, n)
                    onState(TransferState(spec.id, Phase.DOWNLOADING, written, spec.sizeBytes, activeHost = "local"))
                }
            }
            onState(TransferState(spec.id, Phase.VERIFYING, written, spec.sizeBytes, activeHost = "local"))
            val actualSha = sha256File(partFile)
            if (actualSha != spec.sha256) {
                throw SecurityException("本地扩展包 SHA-256 校验失败")
            }
            onState(TransferState(spec.id, Phase.EXTRACTING, spec.sizeBytes, spec.sizeBytes, activeHost = "local"))
            val installed = activateArchive(spec, partFile)
            onState(TransferState(spec.id, Phase.INSTALLED, spec.sizeBytes, spec.sizeBytes, activeHost = "local"))
            installed
        } finally {
            partFile.delete()
        }
    }

    suspend fun uninstallPack(packId: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(PACK_ID_RE.matches(packId))
            val current = loadInstalled().toMutableMap()
            val removed = current.remove(packId) != null
            saveInstalledLocked(current)
            removeTreeSafely(File(rootDir, packId))
            removed
        }
    }

    private suspend fun activateArchive(spec: PackSpec, archiveFile: File): InstalledPack = mutex.withLock {
        val map = loadInstalled().toMutableMap()
        check(map.values.none { it.id != spec.id &&
            (spec.binCommand != null && spec.binCommand == it.binCommand ||
                spec.webMountPath != null && spec.webMountPath == it.webMountPath) }) { "命令或网页路径已被其他扩展占用" }
        val packDir = safeDir(rootDir, spec.id)
        val versionsDir = safeDir(packDir, "versions")
        val activeDir = map[spec.id]?.rootFile()
        // Never touch the current directory while staging a republished version.
        val base = File(versionsDir, spec.version)
        val targetDir = if (base.absoluteFile == activeDir) File(versionsDir, "${spec.version}-${spec.sha256}") else base
        val tmpDir = File(versionsDir, ".unpack-${spec.version}-${UUID.randomUUID()}")
        removeTreeSafely(tmpDir)
        check(tmpDir.mkdirs()) { "无法创建扩展包解压目录" }

        try {
            extractZipSafely(archiveFile, tmpDir)
            val entryFile = File(tmpDir, spec.entrypoint)
            check(entryFile.isFile && entryFile.length() > 0L) {
                "扩展包缺少入口文件：${spec.entrypoint}"
            }
            File(tmpDir, ".ready").writeText("${spec.id}\n${spec.version}\n${spec.sha256}\n", Charsets.UTF_8)
            currentCoroutineContext().ensureActive()

            removeTreeSafely(targetDir)
            check(tmpDir.renameTo(targetDir)) { "无法原子启用扩展包 ${spec.id}" }

            val installed = InstalledPack(
                id = spec.id,
                version = spec.version,
                sha256 = spec.sha256,
                sizeBytes = spec.sizeBytes,
                installedAtMs = System.currentTimeMillis(),
                kind = spec.kind,
                installDir = targetDir.absolutePath,
                entrypoint = spec.entrypoint,
                binCommand = spec.binCommand,
                binRuntime = spec.binRuntime,
                webMountPath = spec.webMountPath,
                restartRequired = spec.restartRequired,
            )
            map[spec.id] = installed
            saveInstalledLocked(map)
            runCatching { writeTextAtomic(File(packDir, "current.txt"), targetDir.name + "\n") }
            updateCurrentSymlink(packDir, targetDir)

            // Prune stale versions safely after commit.
            versionsDir.listFiles()?.forEach { child ->
                if (child != targetDir) {
                    runCatching { removeTreeSafely(child) }
                }
            }
            installed
        } finally {
            removeTreeSafely(tmpDir)
        }
    }

    private fun updateCurrentSymlink(packDir: File, targetDir: File) {
        val link = File(packDir, "current").toPath()
        val tmpLink = File(packDir, ".current-${UUID.randomUUID()}").toPath()
        runCatching {
            val relTarget = packDir.toPath().relativize(targetDir.toPath())
            Files.createSymbolicLink(tmpLink, relTarget)
            try {
                Files.move(
                    tmpLink,
                    link,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.deleteIfExists(link)
                Files.move(tmpLink, link, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure {
            runCatching { Files.deleteIfExists(tmpLink) }
        }
    }

    private suspend fun extractZipSafely(archive: File, destination: File) {
        val prefix = destination.canonicalPath + File.separator
        val verifiedDirs = HashSet<String>(256)
        verifiedDirs.add(destination.path)
        var totalWritten = 0L
        var entryCount = 0
        val scratch = ByteArray(128 * 1024)

        ZipInputStream(archive.inputStream().buffered(256 * 1024)).use { zip ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zip.nextEntry ?: break
                entryCount++
                check(entryCount <= MAX_ZIP_ENTRIES) { "扩展包文件数量超出安全上限" }
                val name = entry.name
                check(name.isNotEmpty() && !name.startsWith("/") && !name.contains('\\') && !name.contains('\u0000')) {
                    "扩展包内存在非法路径：$name"
                }
                val file = File(destination, name)
                val dir = if (entry.isDirectory) file else file.parentFile!!
                if (!verifiedDirs.contains(dir.path)) {
                    check(file.canonicalPath.startsWith(prefix)) { "检测到路径穿越：$name" }
                    check(dir.mkdirs() || dir.isDirectory) { "无法创建目录：${dir.name}" }
                    check((dir.canonicalPath + File.separator).startsWith(prefix)) { "检测到路径穿越：$name" }
                    verifiedDirs.add(dir.path)
                } else {
                    check(!name.contains("..") && !Files.isSymbolicLink(file.toPath())) { "检测到非法链接或路径：$name" }
                }
                if (!entry.isDirectory) {
                    check(!Files.isSymbolicLink(file.toPath())) { "检测到符号链接：$name" }
                    FileOutputStream(file).use { out ->
                        while (true) {
                            val n = zip.read(scratch)
                            if (n < 0) break
                            totalWritten += n
                            check(totalWritten <= MAX_UNPACKED_BYTES) { "扩展包解压体积超出安全上限" }
                            out.write(scratch, 0, n)
                            currentCoroutineContext().ensureActive()
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private suspend fun <T> withSafeRedirects(
        rawUrl: String,
        rangeOffset: Long = 0L,
        consume: suspend (okhttp3.Response) -> T,
    ): T = coroutineScope {
        var currentUrl = rawUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedUrl(currentUrl)) {
                throw SecurityException("拦截不受信任的下载地址：$currentUrl")
            }
            val builder = Request.Builder()
                .url(currentUrl)
                .header("Accept-Encoding", "identity")
                .header("User-Agent", "CodexGo-PackManager/$currentVersionCode")
            if (rangeOffset > 0L) {
                builder.header("Range", "bytes=$rangeOffset-")
            }
            currentCoroutineContext().ensureActive()
            val call = client.newCall(builder.build())
            // Interrupt blocking connect/read as soon as the foreground scope is cancelled.
            val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    if (response.code !in setOf(301, 302, 303, 307, 308)) return@coroutineScope consume(response)
                    val loc = response.header("Location")
                    val resolved: HttpUrl? = loc?.let { response.request.url.resolve(it) }
                    currentUrl = resolved?.toString() ?: throw IOException("重定向目标无效")
                }
            } finally {
                watcher.cancel()
            }
        }
        throw IOException("重定向次数过多")
    }

    private suspend fun fetchUtf8WithRedirects(rawUrl: String, maxBytes: Long): String =
        withSafeRedirects(rawUrl) { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("空响应体")
            val len = body.contentLength()
            if (len > maxBytes) throw IOException("清单文件过大")
            val bytes = body.byteStream().use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("清单文件过大")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            bytes.toString(Charsets.UTF_8)
        }

    private suspend fun downloadWithRangeResume(
        rawUrl: String,
        partFile: File,
        expectedSize: Long,
        bytesPerSecond: Long,
        onProgress: (downloaded: Long, total: Long, speedBytesPerSec: Long) -> Unit,
    ) {
        val existingOffset = if (partFile.isFile && partFile.length() in 1L until expectedSize) {
            partFile.length()
        } else if (partFile.isFile && partFile.length() == expectedSize) {
            onProgress(expectedSize, expectedSize, 0L)
            return
        } else {
            partFile.delete()
            0L
        }

        withSafeRedirects(rawUrl, rangeOffset = existingOffset) { response ->
            if (response.code == 416 && existingOffset > 0L) {
                partFile.delete()
                throw IOException("断点范围已失效，请重试")
            }
            val append = response.code == 206 && existingOffset > 0L
            if (append) {
                val rangeHeader = response.header("Content-Range").orEmpty()
                if (!rangeHeader.startsWith("bytes $existingOffset-")) {
                    partFile.delete()
                    throw IOException("服务器返回的续传范围不匹配")
                }
            } else if (response.code != 200) {
                throw IOException("HTTP ${response.code}")
            }

            val body = response.body ?: throw IOException("响应体为空")
            val contentLen = body.contentLength()
            val total = when {
                append && contentLen > 0L -> existingOffset + contentLen
                !append && contentLen > 0L -> contentLen
                else -> expectedSize
            }
            require(total == expectedSize) { "扩展包大小与清单不符" }

            var written = if (append) existingOffset else 0L
            var windowBytes = 0L
            var lastTickNs = System.nanoTime()
            val startNs = lastTickNs
            val startOffset = written
            var speed = 0L
            val buf = ByteArray(64 * 1024)

            FileOutputStream(partFile, append).use { out ->
                body.byteStream().use { input ->
                    onProgress(written, total, 0L)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        windowBytes += n
                        require(written <= expectedSize) { "下载体积超出上限" }
                        if (bytesPerSecond > 0L) {
                            val budgetMs = (written - startOffset) * 1000L / bytesPerSecond
                            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            if (budgetMs > elapsedMs) delay(budgetMs - elapsedMs)
                        }
                        val nowNs = System.nanoTime()
                        val elapsedNs = nowNs - lastTickNs
                        if (elapsedNs >= 200_000_000L) {
                            speed = ((windowBytes * 1_000_000_000L) / elapsedNs).coerceAtLeast(0L)
                            windowBytes = 0L
                            lastTickNs = nowNs
                            onProgress(written, total, speed)
                        }
                    }
                }
            }
            if (written != expectedSize) throw IOException("下载尚未完成")
            onProgress(written, total, speed)
        }
    }

    fun activeMarketplaceRoot(): File? {
        val pack = loadInstalled()[PACK_ID_PLUGINS] ?: return null
        val root = pack.rootFile()
        val catalog = File(root, ".agents/plugins/marketplace.json")
        return if (root.isDirectory && catalog.isFile && catalog.length() > 0L) root else null
    }

    fun activeWebMountDir(mountPath: String): File? {
        val pack = loadInstalled().values.firstOrNull {
            it.kind == KIND_WEB_APP && it.webMountPath == mountPath
        } ?: return null
        val dir = pack.rootFile()
        return if (dir.isDirectory && pack.entryFile().isFile) dir else null
    }

    fun installedCliTools(): List<InstalledPack> =
        loadInstalled().values.filter {
            it.kind == KIND_CLI_TOOL &&
                validCommand(it.binCommand) &&
                it.binRuntime in ALLOWED_RUNTIMES &&
                it.entryFile().isFile
        }.sortedBy { it.binCommand }

    internal fun ownedDispatcher(link: Path, dispatcher: File): Boolean = runCatching {
        if (!Files.isSymbolicLink(link)) return false
        val target = Files.readSymbolicLink(link)
        target == dispatcher.absoluteFile.toPath() ||
            (target.isAbsolute && target.fileName.toString() == dispatcher.name &&
                target.startsWith("/data/app") && !Files.exists(link))
    }.getOrDefault(false)

    @Synchronized
    fun syncPackBinDescriptors(libexecDir: File, binDir: File, execDispatcherPath: String) {
        check(!Files.isSymbolicLink(libexecDir.toPath()) && !Files.isSymbolicLink(binDir.toPath()))
        val descriptors = safeDir(libexecDir, "pack-bins")
        val tools = installedCliTools().associateBy { it.binCommand!! }
        val dispatcher = File(execDispatcherPath).absoluteFile
        fun ours(link: Path): Boolean = ownedDispatcher(link, dispatcher)

        for (file in descriptors.listFiles().orEmpty()) {
            if (!validCommand(file.name) || file.name in tools || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue
            val link = File(binDir, file.name).toPath()
            if (ours(link)) Files.deleteIfExists(link)
            file.delete()
        }
        if (!dispatcher.isFile) return
        for ((cmd, pack) in tools) {
            val descriptor = File(descriptors, cmd)
            val link = File(binDir, cmd).toPath()
            if (Files.isSymbolicLink(descriptor.toPath())) continue
            if (Files.exists(link, NOFOLLOW_LINKS)) {
                if (!ours(link) || !Files.isRegularFile(descriptor.toPath(), NOFOLLOW_LINKS)) continue
                // APK upgrades can relocate the native library. Repair only our own dangling links.
                if (!Files.exists(link)) Files.deleteIfExists(link)
            }
            val content = "${pack.binRuntime}\n${pack.entryFile().absolutePath}\n"
            if (!descriptor.isFile || descriptor.length() > 8192 || descriptor.readText() != content) {
                writeTextAtomic(descriptor, content)
            }
            if (!Files.exists(link, NOFOLLOW_LINKS)) {
                // createSymbolicLink fails atomically if a different command appeared in the meantime.
                runCatching { Files.createSymbolicLink(link, dispatcher.toPath()) }
            }
        }
    }

    fun promptContextSummary(): String? {
        val all = loadInstalled()
        if (all.isEmpty()) return null
        val parts = ArrayList<String>()
        all[PACK_ID_SECURITY]?.takeIf { it.entryFile().isFile }?.let {
            parts.add("`cs` (Codex Security CLI v${it.version})")
        }
        all[PACK_ID_TUNNEL]?.takeIf { it.entryFile().isFile }?.let {
            parts.add("`sol-tunnel` (OpenAI Secure MCP Tunnel client v${it.version} — run `sol-tunnel --help`)")
        }
        all[PACK_ID_PLUGINS]?.takeIf { activeMarketplaceRoot() != null }?.let {
            parts.add("Hot-updated OpenAI Plugins Marketplace v${it.version} (66 plugins incl. daybreak-red-team, codex-security, openai-codemod)")
        }
        all[PACK_ID_EUPHONY]?.takeIf { it.entryFile().isFile }?.let {
            parts.add("Euphony Session Replay mounted at `/euphony/`")
        }
        for (other in all.values) {
            if (other.id !in setOf(PACK_ID_SECURITY, PACK_ID_TUNNEL, PACK_ID_PLUGINS, PACK_ID_EUPHONY) &&
                !other.binCommand.isNullOrBlank()
            ) {
                parts.add("`${other.binCommand}` (${other.id} v${other.version})")
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }
}

/**
 * Application-scoped manager exposing reactive pack catalog, install/update/uninstall actions,
 * and automatic synchronization with `SolTermuxEnvironment`.
 */
internal object PackAutoUpdatePolicy {
    const val INTERVAL_MS = 12L * 60 * 60 * 1000
    const val RATE_BYTES_PER_SEC = 4L * 1024L * 1024

    fun due(now: Long, last: Long, build: Int, lastBuild: Int, login: Long, lastLogin: Long): Boolean =
        last <= 0 || last > now || now - last >= INTERVAL_MS || build != lastBuild || login != lastLogin

    fun eligible(
        spec: SolPackRepository.PackSpec,
        existing: SolPackRepository.InstalledPack?,
        build: Int,
        optedOut: Boolean,
    ): Boolean {
        if (optedOut || spec.minVersionCode > build || spec.urls.isEmpty() || spec.sha256 == existing?.sha256) return false
        if (existing == null) {
            // Extension packs are managed automatically inside the app with no manual store UI.
            return spec.kind in setOf(
                SolPackRepository.KIND_MARKETPLACE,
                SolPackRepository.KIND_CLI_TOOL,
                SolPackRepository.KIND_WEB_APP,
            )
        }
        return existing.id == spec.id && existing.kind == spec.kind && existing.binCommand == spec.binCommand &&
            existing.binRuntime == spec.binRuntime && existing.webMountPath == spec.webMountPath
    }
}

class SolPackManager(private val app: SolNextApp) {
    val rootDir: File by lazy { File(app.noBackupFilesDir, "codex-packs").apply { mkdirs() } }
    val repository: SolPackRepository by lazy {
        SolPackRepository(
            rootDir = rootDir,
            currentVersionCode = BuildConfig.VERSION_CODE,
        )
    }

    private val _catalog = MutableStateFlow<SolPackRepository.PackCatalog?>(null)
    val catalog: StateFlow<SolPackRepository.PackCatalog?> = _catalog.asStateFlow()

    private val _installed = MutableStateFlow<Map<String, SolPackRepository.InstalledPack>>(emptyMap())
    val installed: StateFlow<Map<String, SolPackRepository.InstalledPack>> = _installed.asStateFlow()

    private val _transfers = MutableStateFlow<Map<String, SolPackRepository.TransferState>>(emptyMap())
    val transfers: StateFlow<Map<String, SolPackRepository.TransferState>> = _transfers.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val serial = Mutex()
    private val checkLock = Mutex()
    private val prefs = app.getSharedPreferences("extension_updates_v1", Context.MODE_PRIVATE)
    private val _automatic = MutableStateFlow(true)
    val automatic = _automatic.asStateFlow()
    private val _metered = MutableStateFlow(true)
    val metered = _metered.asStateFlow()

    fun setAutomatic(value: Boolean) {
        prefs.edit().putBoolean("auto", value).remove("last").apply()
        _automatic.value = value
    }

    fun setMetered(value: Boolean) {
        prefs.edit().putBoolean("metered", value).remove("last").apply()
        _metered.value = value
    }

    init {
        app.appScope.launch(Dispatchers.IO) {
            _catalog.compareAndSet(null, repository.loadCachedCatalog())
            serial.withLock { _installed.value = repository.loadInstalled() }
        }
    }

    private suspend fun refresh(): SolPackRepository.PackCatalog? {
        if (!_refreshing.compareAndSet(false, true)) return null
        return try {
            _lastError.value = null
            repository.fetchCatalog().also { _catalog.value = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _lastError.value = e.message ?: "刷新扩展包目录失败"
            null
        } finally {
            _refreshing.value = false
        }
    }

    fun refreshCatalog(force: Boolean = false) {
        if (!force && _refreshing.value) return
        app.appScope.launch(Dispatchers.IO) {
            refresh()
            serial.withLock { _installed.value = repository.loadInstalled() }
        }
    }

    private fun ready(login: Long): Boolean = runCatching {
        if (!_automatic.value || app.auth.account.value?.loggedInAtMs != login ||
            app.otaManager.state.value.downloading ||
            app.codexMobileService.state.value.busy) return false
        val power = app.getSystemService(PowerManager::class.java) ?: return false
        if (!power.isInteractive || power.isPowerSaveMode ||
            Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return false
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (_metered.value || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }.getOrDefault(false)

    // Called automatically after entering the logged-in app. Leaving the foreground cancels
    // in-flight HTTP requests; partial archives resume cleanly via HTTP Range next time.
    suspend fun autoUpdateWhileIdle() = withContext(Dispatchers.IO) {
        checkLock.lock()
        try {
            delay(3_000)
            while (isActive) {
                val login = app.auth.account.value?.loggedInAtMs ?: break
                val cachedMissing = repository.loadCachedCatalog()?.packs?.any { eligible(it) } == true
                val due = cachedMissing || PackAutoUpdatePolicy.due(System.currentTimeMillis(), prefs.getLong("last", 0),
                    BuildConfig.VERSION_CODE, prefs.getInt("build", 0), login, prefs.getLong("login", 0))
                if (!due || !ready(login) || activeJobs.isNotEmpty()) {
                    delay(20_000)
                    continue
                }
                val completed = supervisorScope {
                    val worker = async {
                        val catalog = refresh() ?: return@async false
                        var success = true
                        for (spec in catalog.packs) {
                            if (!ready(login)) return@async false
                            if (eligible(spec)) {
                                if (transfer(spec, automatic = true) == null) success = false
                                delay(2_000)
                            }
                        }
                        success
                    }
                    while (!worker.isCompleted) {
                        delay(1_000)
                        if (!ready(login)) worker.cancel()
                    }
                    try { worker.await() } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        false
                    } catch (e: Exception) {
                        _lastError.value = e.message
                        false
                    }
                }
                if (completed && ready(login)) {
                    prefs.edit().putLong("last", System.currentTimeMillis())
                        .putInt("build", BuildConfig.VERSION_CODE).putLong("login", login).apply()
                }
                delay(if (completed) 30_000L else 5 * 60_000L)
            }
        } finally {
            checkLock.unlock()
        }
    }

    private fun eligible(spec: SolPackRepository.PackSpec) = PackAutoUpdatePolicy.eligible(
        spec, repository.loadInstalled()[spec.id], BuildConfig.VERSION_CODE, optedOut = false,
    )

    private suspend fun transfer(
        spec: SolPackRepository.PackSpec,
        automatic: Boolean,
        onDone: ((Result<SolPackRepository.InstalledPack>) -> Unit)? = null,
    ): SolPackRepository.InstalledPack? = coroutineScope {
        val job = currentCoroutineContext()[Job]!!
        if (activeJobs.putIfAbsent(spec.id, job) != null) return@coroutineScope null
        try {
            if (!automatic) prefs.edit().remove("skip.${spec.id}").apply()
            _transfers.update { it + (spec.id to SolPackRepository.TransferState(
                packId = spec.id, phase = SolPackRepository.Phase.DOWNLOADING, totalBytes = spec.sizeBytes)) }
            val result = serial.withLock {
                if (automatic && !eligible(spec)) return@withLock null
                if (spec.binCommand != null) {
                    val env = app.termuxEnv
                    val path = File(env.binDir, spec.binCommand).toPath()
                    val owned = repository.ownedDispatcher(path, File(env.nativeLibDirFile(), SolTermuxEnvironment.LIB_EXEC)) &&
                        Files.isRegularFile(File(env.libexecDir, "pack-bins/${spec.binCommand}").toPath(), NOFOLLOW_LINKS)
                    check(!Files.exists(path, NOFOLLOW_LINKS) || owned) { "命令 ${spec.binCommand} 已存在" }
                }
                try {
                    repository.installPack(spec, if (automatic) PackAutoUpdatePolicy.RATE_BYTES_PER_SEC else 0L) { state ->
                        _transfers.update { it + (spec.id to state) }
                    }
                } finally {
                    _installed.value = repository.loadInstalled()
                    syncInstalledBins(app.termuxEnv)
                }
            }
            if (result != null && onDone != null) withContext(Dispatchers.Main) { onDone(Result.success(result)) }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _transfers.update {
                it + (spec.id to SolPackRepository.TransferState(
                    packId = spec.id, phase = SolPackRepository.Phase.ERROR, errorMessage = e.message ?: "安装失败"))
            }
            if (onDone != null) withContext(Dispatchers.Main) { onDone(Result.failure(e)) }
            null
        } finally {
            _transfers.update { if (it[spec.id]?.phase == SolPackRepository.Phase.ERROR) it else it - spec.id }
            activeJobs.remove(spec.id, job)
        }
    }

    fun install(spec: SolPackRepository.PackSpec, onDone: ((Result<SolPackRepository.InstalledPack>) -> Unit)? = null) {
        app.appScope.launch(Dispatchers.IO) { transfer(spec, automatic = false, onDone) }
    }

    fun cancel(packId: String) {
        prefs.edit().putBoolean("skip.$packId", true).apply()
        activeJobs[packId]?.cancel()
        _transfers.update { it - packId }
    }

    fun uninstall(packId: String, onDone: (() -> Unit)? = null) {
        cancel(packId)
        app.appScope.launch(Dispatchers.IO) {
            try {
                serial.withLock {
                    repository.uninstallPack(packId)
                    _installed.value = repository.loadInstalled()
                    _transfers.update { it - packId }
                    syncInstalledBins(app.termuxEnv)
                }
                if (onDone != null) withContext(Dispatchers.Main) { onDone() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lastError.value = e.message ?: "卸载失败"
            }
        }
    }

    fun activeMarketplaceRoot(): File? = repository.activeMarketplaceRoot()

    fun activeWebMountDir(mountPath: String): File? = repository.activeWebMountDir(mountPath)

    fun isInstalled(packId: String): Boolean = repository.loadInstalled().containsKey(packId)

    fun installedTotalBytes(): Long = _installed.value.values.sumOf { it.sizeBytes }

    fun syncInstalledBins(termux: SolTermuxEnvironment) {
        runCatching {
            val execPath = File(termux.nativeLibDirFile(), SolTermuxEnvironment.LIB_EXEC).absolutePath
            repository.syncPackBinDescriptors(termux.libexecDir, termux.binDir, execPath)
        }
    }

    fun promptContextSummary(): String? = repository.promptContextSummary()
}
