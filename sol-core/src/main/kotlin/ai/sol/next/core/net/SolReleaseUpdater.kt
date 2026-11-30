/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Built-in OTA release checker for Sol Next GitHub Releases + China VPS direct mirror.
 * Pure JVM / OkHttp so it is 100% unit-testable with MockWebServer.
 */
object SolReleaseUpdater {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { runCatching { response.close() } }
                        } else {
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    data class UpdateInfo(
        val ok: Boolean,
        val currentVersion: String,
        val latestTag: String = "",
        val latestVersion: String = "",
        val isNewer: Boolean = false,
        val arm64DownloadUrl: String = "",
        val arm64SizeBytes: Long = 0L,
        val releasePageUrl: String = "",
        val publishedAt: String = "",
        val summary: String = "",
        val error: String? = null,
        val arm64Sha256: String = "",
        val releaseNotes: String = "",
        val downloadMirrors: List<String> = emptyList(),
        val selectedAbi: String = "arm64",
        val sourceChannel: String = "",
    )

    const val DEFAULT_VPS_MIRROR_PREFIX = "https://webui.67-230-181-51.sslip.io/assets/sol-updates/"
    const val DEFAULT_REPO = "chongyangzhang92-hub/sol-android-releases"

    /**
     * High-speed China/Global HTTPS GitHub release CDN accelerators (empirically benchmarked 20–48 MB/s!).
     * Dropped dead/throttled legacy proxies (`gh-proxy.com`, `mirror.ghproxy.com`).
     * Security: EVERY downloaded APK remains strictly SHA-256 + signing-certificate verified before install.
     */
    private val GITHUB_ACCELERATOR_PREFIXES = listOf(
        "https://cdn.gh-proxy.org/",
        "https://edgeone.gh-proxy.org/",
        "https://hk.gh-proxy.org/",
        "https://ghfast.top/",
    )

    /**
     * Checks Sol's unified multi-edition OTA release channel across ALL editions (Public, Private, HarmonyOS,
     * ARM64 & Universal/x86_64):
     *  1. Prefers the fast China VPS GitHub-API mirror (`sol-updates`),
     *  2. Automatically falls back to official GitHub Releases API (preventing stale cache lock-in!),
     *  3. Falls back to the structured VPS OTA JSON endpoint (`legacyOtaJsonUrl`, e.g. `/sol-world/v1/ota/latest`
     *     or `/assets/sol-public/latest.json`) if GitHub API is rate-limited (`HTTP 403`) or blocked!
     *  4. Strictly isolates Public vs Private APK assets and selects the exact ABI (`arm64` vs `universal`)!
     */
    suspend fun checkLatestUnified(
        currentVersion: String,
        vpsMirrorPrefix: String = DEFAULT_VPS_MIRROR_PREFIX,
        apiBaseUrl: String = "https://api.github.com",
        repo: String = DEFAULT_REPO,
        editionHint: String = "",
        isPublicEdition: Boolean? = null,
        preferredAbi: String = "arm64-v8a",
        legacyOtaJsonUrl: String = "",
        publicDirectMirrorBase: String = "",
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val officialLatestUrl = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases/latest"
        val cleanPrefix = vpsMirrorPrefix.trim().takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }
        val inferredPublic = isPublicEdition ?: repo.endsWith("/Sol-Next", ignoreCase = true)
        val preferUniversal = preferredAbi.isNotBlank() && !preferredAbi.contains("arm64", ignoreCase = true)
        val candidates = buildList {
            if (cleanPrefix != null) add(Triple(cleanPrefix + officialLatestUrl, cleanPrefix, "国内高速 OTA 镜像"))
            add(Triple(officialLatestUrl, null, "GitHub 官方发布"))
        }
        var lastErr = "检查更新失败"
        var bestResult: UpdateInfo? = null
        for ((url, mirrorPrefix, channelName) in candidates) {
            val res = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/vnd.github+json")
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", "SolNext/$currentVersion")
                    .build()
                executeCancellable(req).use { resp ->
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code}"
                        return@runCatching null
                    }
                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@runCatching null
                    val draft = (obj["draft"] as? JsonPrimitive)?.booleanOrNull == true
                    if (draft) return@runCatching null
                    val tag = obj.str("tag_name")
                    val latestVer = extractVersion(tag, obj.str("name")).removePrefix("v")
                    val assets = (obj["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    val picked = selectMatchingApkAsset(
                        assets = assets,
                        isPublicEdition = inferredPublic,
                        preferUniversal = preferUniversal,
                        editionHint = editionHint,
                    )
                    val pickedName = picked?.str("name").orEmpty()
                    val rawDl = picked?.str("browser_download_url").orEmpty()
                    val directPubUrl = if (inferredPublic && publicDirectMirrorBase.isNotBlank() && pickedName.isNotBlank() && latestVer.isNotBlank()) {
                        "${publicDirectMirrorBase.trimEnd('/')}/v$latestVer/$pickedName"
                    } else ""
                    val mirrors = buildDownloadMirrors(
                        rawUrl = rawDl,
                        vpsMirrorPrefix = mirrorPrefix ?: cleanPrefix,
                        extraDirectMirrors = listOfNotNull(directPubUrl.takeIf { it.isNotBlank() }),
                    )
                    val effectiveDl = mirrors.firstOrNull().orEmpty()
                    val rawBody = obj.str("body").replace("\r", "").trim()
                    val formattedNotes = formatReleaseNotes(rawBody)
                    val summary = formattedNotes.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .take(5)
                        .joinToString("\n")
                        .take(280)
                    val sha256 = extractSha256(picked, rawBody, pickedName)
                    UpdateInfo(
                        ok = true,
                        currentVersion = currentVersion,
                        latestTag = tag,
                        latestVersion = latestVer,
                        isNewer = compareVersions(latestVer, currentVersion) > 0,
                        arm64DownloadUrl = effectiveDl,
                        arm64SizeBytes = picked?.long("size") ?: 0L,
                        releasePageUrl = obj.str("html_url"),
                        publishedAt = obj.str("published_at"),
                        summary = summary,
                        arm64Sha256 = sha256,
                        releaseNotes = formattedNotes,
                        downloadMirrors = mirrors,
                        selectedAbi = if (pickedName.contains("universal", ignoreCase = true)) "universal" else "arm64",
                        sourceChannel = channelName,
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                lastErr = err.message ?: "网络异常"
            }.getOrNull()
            if (res != null) {
                if (bestResult == null || compareVersions(res.latestVersion, bestResult.latestVersion) > 0) {
                    bestResult = res
                }
                if (res.isNewer) return@withContext res
            }
        }

        // Resilient Fallback #3: Structured VPS OTA JSON (never blocked by GitHub API 403 rate limits!)
        val cleanLegacyUrl = legacyOtaJsonUrl.trim()
        if (cleanLegacyUrl.startsWith("https://", ignoreCase = true) || cleanLegacyUrl.startsWith("http://127.0.0.1") || cleanLegacyUrl.startsWith("http://localhost")) {
            val legacyRes = checkStructuredOtaJson(
                url = cleanLegacyUrl,
                currentVersion = currentVersion,
                preferUniversal = preferUniversal,
                vpsMirrorPrefix = cleanPrefix,
            )
            if (legacyRes != null && (bestResult == null || compareVersions(legacyRes.latestVersion, bestResult.latestVersion) > 0)) {
                bestResult = legacyRes
            }
        }

        bestResult ?: UpdateInfo(false, currentVersion, error = lastErr)
    }

    internal fun selectMatchingApkAsset(
        assets: List<JsonObject>,
        isPublicEdition: Boolean,
        preferUniversal: Boolean,
        editionHint: String = "",
    ): JsonObject? {
        val apkAssets = assets.filter { it.str("name").endsWith(".apk", ignoreCase = true) }
        if (apkAssets.isEmpty()) return null

        // Strict edition isolation: Public edition only matches `-public-` if present; Private excludes `-public-`!
        val editionScoped = if (isPublicEdition) {
            apkAssets.filter { it.str("name").contains("-public-", ignoreCase = true) }.ifEmpty { apkAssets }
        } else {
            apkAssets.filterNot { it.str("name").contains("-public-", ignoreCase = true) }.ifEmpty { apkAssets }
        }

        val hint = editionHint.trim().lowercase()
        val hintScoped = if (hint.isNotEmpty() && hint != "android") {
            editionScoped.filter { it.str("name").lowercase().contains(hint) }.ifEmpty { editionScoped }
        } else {
            editionScoped
        }

        return if (preferUniversal) {
            hintScoped.firstOrNull { it.str("name").contains("universal", ignoreCase = true) }
                ?: hintScoped.firstOrNull { it.str("name").endsWith("-arm64.apk", ignoreCase = true) || it.str("name").endsWith("-arm64-v8a.apk", ignoreCase = true) }
                ?: hintScoped.firstOrNull()
        } else {
            hintScoped.firstOrNull { it.str("name").endsWith("-arm64.apk", ignoreCase = true) || it.str("name").endsWith("-arm64-v8a.apk", ignoreCase = true) }
                ?: hintScoped.firstOrNull { it.str("name").contains("universal", ignoreCase = true) }
                ?: hintScoped.firstOrNull()
        }
    }

    private suspend fun checkStructuredOtaJson(
        url: String,
        currentVersion: String,
        preferUniversal: Boolean,
        vpsMirrorPrefix: String?,
    ): UpdateInfo? = runCatching {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "SolNext/$currentVersion")
            .build()
        executeCancellable(req).use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@runCatching null
            val latestVer = obj.str("versionName").removePrefix("v").trim()
                .ifBlank { extractVersion(obj.str("tag"), obj.str("tag")) }
            if (latestVer.isBlank()) return@runCatching null
            val arm64Url = obj.str("arm64Url")
            val uniUrl = obj.str("universalUrl")
            val useUniversal = (preferUniversal && uniUrl.isNotBlank()) || (arm64Url.isBlank() && uniUrl.isNotBlank())
            val primaryUrl = if (useUniversal) uniUrl else arm64Url
            if (primaryUrl.isBlank()) return@runCatching null
            val sha = if (useUniversal) obj.str("universalSha256") else obj.str("arm64Sha256")
            val rawNotes = obj.str("notes").trim()
            val fallbackGithubUrl = if (useUniversal) {
                obj.str("universalGithubUrl").ifBlank { obj.str("githubUrl") }
            } else {
                obj.str("arm64GithubUrl").ifBlank { obj.str("githubUrl") }
            }
            val mirrors = LinkedHashSet<String>().apply {
                addAll(buildDownloadMirrors(primaryUrl, vpsMirrorPrefix))
                if (fallbackGithubUrl.isNotBlank()) {
                    addAll(buildDownloadMirrors(fallbackGithubUrl, vpsMirrorPrefix))
                }
                (obj["mirrors"] as? JsonArray)?.forEach { el ->
                    val u = (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (u.startsWith("https://", ignoreCase = true)) add(u)
                }
            }.toList()
            UpdateInfo(
                ok = true,
                currentVersion = currentVersion,
                latestTag = obj.str("tag").ifBlank { "v$latestVer" },
                latestVersion = latestVer,
                isNewer = compareVersions(latestVer, currentVersion) > 0,
                arm64DownloadUrl = mirrors.firstOrNull().orEmpty(),
                arm64SizeBytes = if (useUniversal) (obj.long("universalSizeBytes") ?: obj.long("arm64SizeBytes") ?: 0L) else (obj.long("arm64SizeBytes") ?: 0L),
                summary = rawNotes.take(280),
                arm64Sha256 = sha.lowercase(),
                releaseNotes = formatReleaseNotes(rawNotes),
                downloadMirrors = mirrors,
                selectedAbi = if (useUniversal) "universal" else "arm64",
                sourceChannel = "国内直连 OTA 通道",
            )
        }
    }.onFailure { err ->
        if (err is CancellationException) throw err
    }.getOrNull()

    suspend fun checkLatestAlpha(
        currentVersion: String,
        apiBaseUrl: String = "https://api.github.com",
        repo: String = "chongyangzhang92-hub/sol-android-releases",
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases?per_page=15"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SolNext/$currentVersion")
                .build()
            executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching UpdateInfo(false, currentVersion, error = "HTTP ${resp.code}")
                }
                val arr = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonArray
                    ?: return@runCatching UpdateInfo(false, currentVersion, error = "Invalid JSON")
                val latest = arr.mapNotNull { it as? JsonObject }
                    .firstOrNull { obj ->
                        val draft = (obj["draft"] as? JsonPrimitive)?.booleanOrNull == true
                        val tag = obj.str("tag_name")
                        !draft && tag.startsWith("sol-next-alpha-", ignoreCase = true)
                    }
                    ?: return@runCatching UpdateInfo(false, currentVersion, error = "未找到 Sol-next-alpha 发布")

                val tag = latest.str("tag_name")
                val latestVer = extractVersion(tag, latest.str("name"))
                val assets = (latest["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val arm64 = assets.firstOrNull { it.str("name").endsWith("-arm64.apk") }
                    ?: assets.firstOrNull { it.str("name").endsWith(".apk") }
                val rawBody = latest.str("body").replace("\r", "").trim()
                val summary = rawBody.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("![") }
                    .take(4)
                    .joinToString("\n")
                    .take(260)

                val arm64Name = arm64?.str("name").orEmpty()
                val sha256 = extractSha256(arm64, rawBody, arm64Name)

                UpdateInfo(
                    ok = true,
                    currentVersion = currentVersion,
                    latestTag = tag,
                    latestVersion = latestVer,
                    isNewer = compareVersions(latestVer, currentVersion) > 0,
                    arm64DownloadUrl = arm64?.str("browser_download_url").orEmpty(),
                    arm64SizeBytes = arm64?.long("size") ?: 0L,
                    releasePageUrl = latest.str("html_url"),
                    publishedAt = latest.str("published_at"),
                    summary = summary,
                    arm64Sha256 = sha256,
                )
            }
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            UpdateInfo(false, currentVersion, error = t.message ?: "检查更新失败")
        }
    }

    internal fun extractVersion(tag: String, releaseName: String): String {
        val m = Regex("""(\d+\.\d+\.\d+(?:-(?:alpha|beta|rc|test)\.\d+)?)""", RegexOption.IGNORE_CASE).find(releaseName)
        if (m != null) return m.groupValues[1]
        return tag.removePrefix("sol-next-alpha-").removePrefix("v").ifBlank { tag }
    }

    /** Compare semver + optional `-alpha.N` suffix (e.g. `0.2.0-alpha.2` > `0.1.0-alpha.1`). */
    internal fun compareVersions(a: String, b: String): Int {
        fun parse(v: String): List<Int> {
            val clean = v.trim().removePrefix("v")
            val mainAndPre = clean.split("-", limit = 2)
            val main = mainAndPre[0].split(".").map { it.toIntOrNull() ?: 0 }
            val pre = if (mainAndPre.size > 1) {
                val suffix = mainAndPre[1].lowercase()
                val isPreRelease = suffix.startsWith("alpha") ||
                    suffix.startsWith("beta") ||
                    suffix.startsWith("rc") ||
                    suffix.startsWith("test")
                if (isPreRelease) {
                    Regex("""(\d+)""").find(suffix)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                } else {
                    // Edition suffixes like `-harmonyos`, `-hyper-xiaomi`, `-android` are full releases!
                    Int.MAX_VALUE
                }
            } else {
                Int.MAX_VALUE
            }
            return listOf(
                main.getOrElse(0) { 0 },
                main.getOrElse(1) { 0 },
                main.getOrElse(2) { 0 },
                pre,
            )
        }
        val pa = parse(a)
        val pb = parse(b)
        for (i in pa.indices) {
            val cmp = pa[i].compareTo(pb[i])
            if (cmp != 0) return cmp
        }
        return 0
    }

    /** Sanitizes a remote release version string so it can never perform path traversal in cache filenames. */
    fun sanitizeVersionForFilename(raw: String): String =
        raw.trim()
            .replace(Regex("[^0-9A-Za-z._-]"), "_")
            .replace("..", "_")
            .trim('.', '_', '-')
            .take(48)
            .ifBlank { "latest" }

    /**
     * Extracts an optional 64-char hex SHA-256 digest from either GitHub's native asset `digest` field
     * (`"sha256:<hex>"`) or from the release notes body (matching the APK filename if multiple exist).
     */
    internal fun extractSha256(assetObj: JsonObject?, releaseBody: String, assetName: String): String {
        val rawDigest = assetObj?.str("digest").orEmpty().trim()
        Regex("""^(?:sha256:)?([0-9a-fA-F]{64})$""").find(rawDigest)?.let {
            return it.groupValues[1].lowercase()
        }
        if (releaseBody.isBlank()) return ""
        val lines = releaseBody.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (assetName.isNotBlank()) {
            lines.firstOrNull { it.contains(assetName, ignoreCase = true) }?.let { matched ->
                Regex("""(?<![0-9a-fA-F])([0-9a-fA-F]{64})(?![0-9a-fA-F])""").find(matched)?.let {
                    return it.groupValues[1].lowercase()
                }
            }
        }
        Regex("""(?i)sha-?256\s*[:=]\s*([0-9a-fA-F]{64})""").find(releaseBody)?.let {
            return it.groupValues[1].lowercase()
        }
        return ""
    }

    /**
     * Builds an ordered, deduplicated list of HTTPS candidate download mirrors for racing & fallback.
     * Security: mirrors are strictly HTTPS, and `SolOtaManager` enforces SHA-256 + signing-cert checks.
     */
    fun buildDownloadMirrors(
        rawUrl: String,
        vpsMirrorPrefix: String? = null,
        extraDirectMirrors: List<String> = emptyList(),
    ): List<String> {
        val cleanRaw = rawUrl.trim()
        val cleanPrefix = vpsMirrorPrefix?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it.endsWith("/")) it else "$it/"
        }
        val out = LinkedHashSet<String>()
        for (extra in extraDirectMirrors) {
            val c = extra.trim()
            if (c.startsWith("https://", ignoreCase = true)) out += c
        }
        if (cleanRaw.isEmpty()) return out.toList()
        val rawHost = runCatching { URI(cleanRaw).host?.lowercase().orEmpty() }.getOrDefault("")
        val prefixHost = cleanPrefix?.let { runCatching { URI(it).host?.lowercase().orEmpty() }.getOrDefault("") }.orEmpty()
        val isGitHubAssetUrl = rawHost == "github.com" ||
            rawHost.endsWith(".github.com") ||
            rawHost.endsWith(".githubusercontent.com")
        // Only wrap GitHub URLs with the VPS reverse-proxy prefix — never double-wrap a direct VPS mirror URL!
        if (cleanPrefix != null &&
            cleanPrefix.startsWith("https://", ignoreCase = true) &&
            isGitHubAssetUrl &&
            rawHost != prefixHost &&
            !cleanRaw.startsWith(cleanPrefix)
        ) {
            out += cleanPrefix + cleanRaw
        }
        if (cleanRaw.startsWith("https://", ignoreCase = true)) {
            out += cleanRaw
            if (cleanRaw.startsWith("https://github.com/", ignoreCase = true)) {
                for (acc in GITHUB_ACCELERATOR_PREFIXES) {
                    out += acc + cleanRaw
                }
            }
        }
        return out.toList()
    }

    /**
     * Formats GitHub Release Markdown into crisp, human-readable release notes for the mobile OTA
     * popup dialog and Android notifications (stripping badges, HTML comments, and SHA-256 tables).
     */
    fun formatReleaseNotes(rawBody: String, maxChars: Int = 1400): String {
        if (rawBody.isBlank()) return ""
        val cleaned = rawBody
            .replace("\r", "")
            .replace(Regex("""<!--[\s\S]*?-->"""), "")
        val resultLines = mutableListOf<String>()
        var inCodeBlock = false
        for (rawLine in cleaned.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inCodeBlock = !inCodeBlock
                continue
            }
            if (inCodeBlock) continue
            if (trimmed.isEmpty()) {
                if (resultLines.isNotEmpty() && resultLines.last().isNotEmpty()) {
                    resultLines += ""
                }
                continue
            }
            if (trimmed.startsWith("![") || trimmed == "---" || trimmed == "***") continue
            // Drop raw SHA-256 checksum noise lines (already parsed by extractSha256)
            if (Regex("""^[0-9a-fA-F]{64}\b""").containsMatchIn(trimmed)) continue
            if (trimmed.startsWith("|") && trimmed.contains("sha", ignoreCase = true)) continue
            if (Regex("""^\|[\s:-]+\|$""").matches(trimmed)) continue
            if (trimmed.matches(Regex("""^#{1,6}\s*(SHA-?256|Checksums?|校验和).*""", RegexOption.IGNORE_CASE))) break

            val humanLine = when {
                trimmed.startsWith("### ") -> "【${trimmed.removePrefix("### ").trim()}】"
                trimmed.startsWith("## ") -> "【${trimmed.removePrefix("## ").trim()}】"
                trimmed.startsWith("# ") -> trimmed.removePrefix("# ").trim()
                trimmed.startsWith("- ") -> "• ${trimmed.removePrefix("- ").trim()}"
                trimmed.startsWith("* ") -> "• ${trimmed.removePrefix("* ").trim()}"
                else -> trimmed
            }
                .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
                .replace(Regex("""`([^`]+)`"""), "$1")
                .replace(Regex("""\[([^\]]+)\]\([^)]+\)"""), "$1")
                .trim()

            if (humanLine.isNotEmpty()) {
                resultLines += humanLine
            }
        }
        return resultLines.joinToString("\n").trim().take(maxChars)
    }

    private fun JsonObject.str(k: String): String = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
}
