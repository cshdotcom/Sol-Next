/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

const val HEADER_SOL_REGION = "X-Sol-Region"
private val ANONYMOUS_ISO_REGION_REGEX = Regex("^[A-Z]{2}$")

/**
 * Returns a privacy-safe anonymized 2-letter uppercase ISO country code from [Locale.getDefault]
 * (strictly matching `^[A-Z]{2}$`), or `null` when unavailable/invalid.
 * ZERO IP address, ZERO device ID, ZERO PII.
 */
fun resolveAnonymousRegionCode(locale: Locale = Locale.getDefault()): String? {
    val raw = locale.country?.trim()?.uppercase(Locale.ROOT).orEmpty()
    return raw.takeIf { ANONYMOUS_ISO_REGION_REGEX.matches(it) }
}

/** Attaches the anonymized `X-Sol-Region` header when [resolveAnonymousRegionCode] is non-null. */
fun Request.Builder.withAnonymousRegionHeader(locale: Locale = Locale.getDefault()): Request.Builder = apply {
    resolveAnonymousRegionCode(locale)?.let { header(HEADER_SOL_REGION, it) }
}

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
        /** GitHub REST API asset URL (`https://api.github.com/repos/.../releases/assets/<id>`) for authenticated private-repo downloads. */
        val privateAssetApiUrl: String = "",
        /** Monotonic Android `versionCode` advertised by OTA metadata when present (takes precedence over semver reset). */
        val latestVersionCode: Int = 0,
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

    private val ABI_UNIVERSAL_RE = Regex("""(?:^|[-_.])universal(?=[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)
    private val ABI_X86_64_RE = Regex("""(?:^|[-_.])(?:x86[-_]?64|amd64)(?=[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)
    private val ABI_ARM64_RE = Regex("""(?:^|[-_.])(?:arm64(?:[-_]?v8a)?|aarch64)(?=[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)
    private val ABI_ARMEABI_V7A_RE = Regex("""(?:^|[-_.])(?:armeabi(?:[-_]?v7a)?|arm32|armv7a?)(?=[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)
    private val ABI_X86_RE = Regex("""(?:^|[-_.])(?:x86|i686)(?=[-_.]|\.apk$)""", RegexOption.IGNORE_CASE)

    private fun canonicalAbi(raw: String): String {
        val clean = raw.trim().lowercase()
        return when {
            clean.isEmpty() -> ""
            clean == "arm64" || clean == "arm64-v8a" || clean == "arm64_v8a" || clean == "aarch64" -> "arm64-v8a"
            clean == "x86_64" || clean == "x86-64" || clean == "amd64" -> "x86_64"
            clean == "armeabi-v7a" || clean == "armeabi_v7a" || clean == "armeabi" || clean == "arm32" || clean == "armv7" || clean == "armv7a" -> "armeabi-v7a"
            clean == "x86" || clean == "i686" -> "x86"
            clean == "universal" -> "universal"
            else -> clean
        }
    }

    private fun normalizeSupportedAbis(preferredAbi: String, supportedAbis: List<String>): List<String> {
        val normalized = supportedAbis.map { canonicalAbi(it) }.filter { it.isNotEmpty() }.distinct()
        if (normalized.isNotEmpty()) return normalized
        val pref = canonicalAbi(preferredAbi)
        return if (pref.isNotEmpty()) listOf(pref) else listOf("arm64-v8a")
    }

    internal fun detectApkAssetAbi(fileName: String): String? {
        val clean = fileName.trim().substringAfterLast('/')
        if (clean.isEmpty()) return null
        return when {
            ABI_UNIVERSAL_RE.containsMatchIn(clean) -> "universal"
            ABI_X86_64_RE.containsMatchIn(clean) -> "x86_64"
            ABI_ARM64_RE.containsMatchIn(clean) -> "arm64-v8a"
            ABI_ARMEABI_V7A_RE.containsMatchIn(clean) -> "armeabi-v7a"
            ABI_X86_RE.containsMatchIn(clean) -> "x86"
            else -> null
        }
    }

    private fun displaySelectedAbi(assetName: String): String = when (detectApkAssetAbi(assetName)) {
        "universal", null -> "universal"
        "arm64-v8a" -> "arm64"
        "x86_64" -> "x86_64"
        "armeabi-v7a" -> "armeabi-v7a"
        "x86" -> "x86"
        else -> "universal"
    }

    /**
     * Checks Sol's unified multi-edition OTA release channel across ALL editions (Public, Private, HarmonyOS,
     * ARM64 & Universal/x86_64):
     *  1. Prefers the fast China VPS GitHub-API mirror (`sol-updates`),
     *  2. Automatically falls back to official GitHub Releases API (preventing stale cache lock-in!),
     *  3. Falls back to the structured VPS OTA JSON endpoint (`legacyOtaJsonUrl`, e.g. `/sol-world/v1/ota/latest`
     *     or `/assets/sol-public/latest.json`) if GitHub API is rate-limited (`HTTP 403`), blocked, or assetless!
     *  4. Strictly isolates Public vs Private APK assets and selects ONLY compatible ABIs (`supportedAbis` -> `universal`)!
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
        githubToken: String = "",
        currentVersionCode: Int = 0,
        supportedAbis: List<String> = emptyList(),
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val officialLatestUrl = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases/latest"
        val cleanPrefix = vpsMirrorPrefix.trim().takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }
        val cleanToken = githubToken.trim()
        val inferredPublic = isPublicEdition ?: repo.endsWith("/Sol-Next", ignoreCase = true)
        val isPrivateRepo = !inferredPublic || cleanToken.isNotBlank()
        val effectiveSupportedAbis = normalizeSupportedAbis(preferredAbi, supportedAbis)
        val preferUniversal = "arm64-v8a" !in effectiveSupportedAbis
        val candidates = buildList {
            // If user configured a GitHub token for a PRIVATE repo, query GitHub official API directly FIRST
            // (NEVER forward Authorization headers or private repo paths to third-party public proxies!).
            if (cleanToken.isNotBlank() && !inferredPublic) {
                add(Triple(officialLatestUrl, null, "私有仓库直连 OTA"))
            }
            if (cleanPrefix != null) add(Triple(cleanPrefix + officialLatestUrl, cleanPrefix, "国内高速 OTA 镜像"))
            if (cleanToken.isBlank() || inferredPublic) {
                add(Triple(officialLatestUrl, null, "GitHub 官方发布"))
            }
        }
        var lastErr = "检查更新失败"
        var lastHttpCode = 0
        var bestResult: UpdateInfo? = null
        val collectedMirrorsByRelease = linkedMapOf<String, LinkedHashSet<String>>()
        fun recordMirrors(info: UpdateInfo) {
            if (info.arm64DownloadUrl.isBlank()) return
            val rk = "${info.latestVersion}#${info.latestVersionCode}"
            val set = collectedMirrorsByRelease.getOrPut(rk) { linkedSetOf() }
            info.downloadMirrors.forEach { if (it.isNotBlank()) set += it }
            set += info.arm64DownloadUrl
        }
        fun mergeCollectedMirrors(info: UpdateInfo): UpdateInfo {
            val rk = "${info.latestVersion}#${info.latestVersionCode}"
            val merged = collectedMirrorsByRelease[rk]?.toList().orEmpty()
            return if (merged.size > info.downloadMirrors.size) {
                info.copy(downloadMirrors = merged)
            } else {
                info
            }
        }
        for ((url, mirrorPrefix, channelName) in candidates) {
            val res = runCatching {
                val rb = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/vnd.github+json")
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", "SolNext/$currentVersion")
                    .withAnonymousRegionHeader()
                // Strictly attach GitHub Bearer token ONLY on direct official GitHub API requests!
                if (cleanToken.isNotBlank() && mirrorPrefix == null && isDirectOfficialGitHubApiUrl(url)) {
                    rb.header("Authorization", "Bearer $cleanToken")
                }
                executeCancellable(rb.build()).use { resp ->
                    if (!resp.isSuccessful) {
                        lastHttpCode = resp.code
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
                        supportedAbis = effectiveSupportedAbis,
                    )
                    val pickedName = picked?.str("name").orEmpty()
                    val pickedApiUrl = picked?.str("url").orEmpty()
                    val rawDl = picked?.str("browser_download_url").orEmpty()
                    val directPubUrl = if (inferredPublic && publicDirectMirrorBase.isNotBlank() && pickedName.isNotBlank() && latestVer.isNotBlank()) {
                        "${publicDirectMirrorBase.trimEnd('/')}/v$latestVer/$pickedName"
                    } else ""
                    val mirrors = buildDownloadMirrors(
                        rawUrl = rawDl,
                        vpsMirrorPrefix = mirrorPrefix ?: cleanPrefix,
                        extraDirectMirrors = listOfNotNull(directPubUrl.takeIf { it.isNotBlank() }),
                        allowPublicProxies = !isPrivateRepo,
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
                    val remoteVersionCode = extractVersionCode(obj, rawBody)
                    UpdateInfo(
                        ok = true,
                        currentVersion = currentVersion,
                        latestTag = tag,
                        latestVersion = latestVer,
                        isNewer = isReleaseNewer(
                            latestVersion = latestVer,
                            currentVersion = currentVersion,
                            latestVersionCode = remoteVersionCode,
                            currentVersionCode = currentVersionCode,
                        ),
                        arm64DownloadUrl = effectiveDl,
                        arm64SizeBytes = picked?.long("size") ?: 0L,
                        releasePageUrl = obj.str("html_url"),
                        publishedAt = obj.str("published_at"),
                        summary = summary,
                        arm64Sha256 = sha256,
                        releaseNotes = formattedNotes,
                        downloadMirrors = mirrors,
                        selectedAbi = if (pickedName.isNotBlank()) displaySelectedAbi(pickedName) else "",
                        sourceChannel = channelName,
                        privateAssetApiUrl = pickedApiUrl,
                        latestVersionCode = remoteVersionCode,
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                lastErr = err.message ?: "网络异常"
            }.getOrNull()
            if (res != null) {
                val hasDownloadableAsset = res.arm64DownloadUrl.isNotBlank()
                if (res.isNewer && !hasDownloadableAsset) {
                    // Do NOT let an assetless or ABI-incompatible release shadow working fallback mirrors!
                    lastErr = "发布 ${res.latestTag.ifBlank { res.latestVersion }} 未包含适配当前架构的 APK 更新包"
                } else {
                    recordMirrors(res)
                    if (bestResult == null || compareReleases(res, bestResult) > 0) {
                        bestResult = res
                    }
                    // If GitHub Release already advertises a newer monotonic versionCode + asset, return fast
                    // (except when legacyOtaJsonUrl is configured, which we also probe below if versionCode is missing!).
                    if (res.isNewer && hasDownloadableAsset && res.latestVersionCode > 0 && legacyOtaJsonUrl.isBlank()) {
                        return@withContext mergeCollectedMirrors(res)
                    }
                }
            }
        }

        // Resilient Fallback #3: Structured VPS OTA JSON (never blocked by GitHub API 403 rate limits,
        // stale CDN caches, or assetless releases — ALWAYS probed when configured so the highest versionCode
        // wins AND its direct VPS APK mirror is merged into downloadMirrors!)
        val cleanLegacyUrl = legacyOtaJsonUrl.trim()
        val parsedLegacy = cleanLegacyUrl.toHttpUrlOrNull()
        val legacyHost = parsedLegacy?.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase().orEmpty()
        val isAllowedLegacyUrl = parsedLegacy != null && (
            parsedLegacy.scheme.equals("https", ignoreCase = true) ||
                (parsedLegacy.scheme.equals("http", ignoreCase = true) &&
                    (legacyHost == "localhost" || legacyHost == "127.0.0.1" || legacyHost == "::1"))
            )
        if (isAllowedLegacyUrl) {
            val legacyRes = checkStructuredOtaJson(
                url = cleanLegacyUrl,
                currentVersion = currentVersion,
                supportedAbis = effectiveSupportedAbis,
                vpsMirrorPrefix = cleanPrefix,
                currentVersionCode = currentVersionCode,
            )
            if (legacyRes != null && (!legacyRes.isNewer || legacyRes.arm64DownloadUrl.isNotBlank())) {
                recordMirrors(legacyRes)
                if (bestResult == null || compareReleases(legacyRes, bestResult) > 0) {
                    bestResult = legacyRes
                }
            }
        }

        // Resilient Fallback #4 (Public Edition Zero-Single-Point-of-Failure Mirror):
        // If BOTH VPS and GitHub API failed or missed a newer release, pull static `docs/ota/latest.json`
        // directly from GitHub Raw + CDN accelerators (never hits GitHub API rate limits!).
        val isOfficialApi = apiBaseUrl.trimEnd('/').equals("https://api.github.com", ignoreCase = true)
        if (inferredPublic && isOfficialApi && (bestResult == null || !bestResult.isNewer || bestResult.arm64DownloadUrl.isBlank())) {
            val rawLatestUrl = "https://raw.githubusercontent.com/$repo/main/docs/ota/latest.json"
            val staticMirrors = listOf(
                "https://cdn.gh-proxy.org/$rawLatestUrl",
                "https://ghfast.top/$rawLatestUrl",
                rawLatestUrl,
            )
            for (staticUrl in staticMirrors) {
                val staticRes = checkStructuredOtaJson(
                    url = staticUrl,
                    currentVersion = currentVersion,
                    supportedAbis = effectiveSupportedAbis,
                    vpsMirrorPrefix = cleanPrefix,
                    currentVersionCode = currentVersionCode,
                )
                if (staticRes != null && (!staticRes.isNewer || staticRes.arm64DownloadUrl.isNotBlank())) {
                    recordMirrors(staticRes)
                    if (bestResult == null || compareReleases(staticRes, bestResult) > 0) {
                        bestResult = staticRes.copy(sourceChannel = "公开镜像兜底通道")
                    }
                    if (staticRes.isNewer && staticRes.arm64DownloadUrl.isNotBlank()) break
                }
            }
        }

        val friendlyErr = when {
            !inferredPublic && cleanToken.isBlank() && (lastHttpCode == 404 || lastHttpCode == 401 || lastHttpCode == 403) ->
                "私有发布仓库需要 GitHub 授权（$lastErr）：请先在「设置 → GitHub」绑定具备该仓库读取权限的 Token 后再检查更新"
            !inferredPublic && cleanToken.isNotBlank() && (lastHttpCode == 401 || lastHttpCode == 403 || lastHttpCode == 404) ->
                "私有发布仓库授权校验失败（$lastErr）：请检查绑定的 GitHub Token 是否过期或已授予 repo 读取权限"
            else -> lastErr
        }
        bestResult?.let(::mergeCollectedMirrors) ?: UpdateInfo(false, currentVersion, error = friendlyErr)
    }

    internal fun selectMatchingApkAsset(
        assets: List<JsonObject>,
        isPublicEdition: Boolean,
        preferUniversal: Boolean = false,
        editionHint: String = "",
        supportedAbis: List<String> = emptyList(),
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

        val normalizedAbis = supportedAbis
            .map { canonicalAbi(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { if (preferUniversal) listOf("universal") else listOf("arm64-v8a") }

        fun pickCompatible(pool: List<JsonObject>): JsonObject? {
            // 1. Exact split APK for any supported device ABI (in OS priority order)
            for (abi in normalizedAbis) {
                if (abi == "universal") continue
                pool.firstOrNull { detectApkAssetAbi(it.str("name")) == abi }?.let { return it }
            }
            // 2. Universal APK works on all ABIs
            pool.firstOrNull { detectApkAssetAbi(it.str("name")) == "universal" }?.let { return it }
            // 3. Unqualified APK (no explicit ABI tag); NEVER select an incompatible ABI split!
            return pool.firstOrNull { detectApkAssetAbi(it.str("name")) == null }
        }

        return pickCompatible(hintScoped)
            ?: if (hintScoped !== editionScoped) pickCompatible(editionScoped) else null
    }

    private suspend fun checkStructuredOtaJson(
        url: String,
        currentVersion: String,
        supportedAbis: List<String>,
        vpsMirrorPrefix: String?,
        currentVersionCode: Int = 0,
    ): UpdateInfo? = runCatching {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "SolNext/$currentVersion")
            .withAnonymousRegionHeader()
            .build()
        executeCancellable(req).use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@runCatching null
            val latestVer = obj.str("versionName").removePrefix("v").trim()
                .ifBlank { extractVersion(obj.str("tag"), obj.str("tag")) }
            if (latestVer.isBlank()) return@runCatching null
            val remoteVersionCode = extractVersionCode(obj, obj.str("notes"))

            data class StructuredCandidate(
                val primaryUrl: String,
                val sha256: String,
                val sizeBytes: Long,
                val githubUrl: String,
                val selectedAbi: String,
            )

            val normalizedAbis = supportedAbis.map { canonicalAbi(it) }.filter { it.isNotEmpty() }.distinct()
            val genericGithubUrl = obj.str("githubUrl").takeIf { gh ->
                if (gh.isBlank()) false
                else {
                    val ghAbi = detectApkAssetAbi(gh)
                    ghAbi == null || ghAbi == "universal" || ghAbi in normalizedAbis
                }
            }.orEmpty()

            var chosen: StructuredCandidate? = null
            for (abi in normalizedAbis) {
                val cand = when (abi) {
                    "arm64-v8a" -> obj.str("arm64Url").takeIf { it.isNotBlank() }?.let { u ->
                        StructuredCandidate(
                            primaryUrl = u,
                            sha256 = obj.str("arm64Sha256"),
                            sizeBytes = obj.long("arm64SizeBytes") ?: 0L,
                            githubUrl = obj.str("arm64GithubUrl").ifBlank { genericGithubUrl },
                            selectedAbi = "arm64",
                        )
                    }
                    "x86_64" -> obj.str("x86_64Url").ifBlank { obj.str("x8664Url") }.takeIf { it.isNotBlank() }?.let { u ->
                        StructuredCandidate(
                            primaryUrl = u,
                            sha256 = obj.str("x86_64Sha256").ifBlank { obj.str("x8664Sha256") },
                            sizeBytes = obj.long("x86_64SizeBytes") ?: obj.long("x8664SizeBytes") ?: 0L,
                            githubUrl = obj.str("x86_64GithubUrl").ifBlank { obj.str("x8664GithubUrl") }.ifBlank { genericGithubUrl },
                            selectedAbi = "x86_64",
                        )
                    }
                    "armeabi-v7a" -> obj.str("armeabiV7aUrl").ifBlank { obj.str("arm32Url") }.takeIf { it.isNotBlank() }?.let { u ->
                        StructuredCandidate(
                            primaryUrl = u,
                            sha256 = obj.str("armeabiV7aSha256").ifBlank { obj.str("arm32Sha256") },
                            sizeBytes = obj.long("armeabiV7aSizeBytes") ?: obj.long("arm32SizeBytes") ?: 0L,
                            githubUrl = obj.str("armeabiV7aGithubUrl").ifBlank { obj.str("arm32GithubUrl") }.ifBlank { genericGithubUrl },
                            selectedAbi = "armeabi-v7a",
                        )
                    }
                    "x86" -> obj.str("x86Url").takeIf { it.isNotBlank() }?.let { u ->
                        StructuredCandidate(
                            primaryUrl = u,
                            sha256 = obj.str("x86Sha256"),
                            sizeBytes = obj.long("x86SizeBytes") ?: 0L,
                            githubUrl = obj.str("x86GithubUrl").ifBlank { genericGithubUrl },
                            selectedAbi = "x86",
                        )
                    }
                    else -> null
                }
                if (cand != null) {
                    chosen = cand
                    break
                }
            }
            if (chosen == null) {
                val uniUrl = obj.str("universalUrl")
                if (uniUrl.isNotBlank()) {
                    chosen = StructuredCandidate(
                        primaryUrl = uniUrl,
                        sha256 = obj.str("universalSha256"),
                        sizeBytes = obj.long("universalSizeBytes") ?: obj.long("arm64SizeBytes") ?: 0L,
                        githubUrl = obj.str("universalGithubUrl").ifBlank { genericGithubUrl },
                        selectedAbi = "universal",
                    )
                }
            }
            if (chosen == null || chosen.primaryUrl.isBlank()) return@runCatching null

            val rawNotes = obj.str("notes").trim()
            val mirrors = LinkedHashSet<String>().apply {
                addAll(buildDownloadMirrors(chosen.primaryUrl, vpsMirrorPrefix))
                if (chosen.githubUrl.isNotBlank()) {
                    addAll(buildDownloadMirrors(chosen.githubUrl, vpsMirrorPrefix))
                }
                (obj["mirrors"] as? JsonArray)?.forEach { el ->
                    val u = (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val mirrorAbi = detectApkAssetAbi(u)
                    val mirrorCompatible = mirrorAbi == null || mirrorAbi == "universal" || mirrorAbi in normalizedAbis
                    if (u.startsWith("https://", ignoreCase = true) && mirrorCompatible) add(u)
                }
            }.toList()
            UpdateInfo(
                ok = true,
                currentVersion = currentVersion,
                latestTag = obj.str("tag").ifBlank { "v$latestVer" },
                latestVersion = latestVer,
                isNewer = isReleaseNewer(
                    latestVersion = latestVer,
                    currentVersion = currentVersion,
                    latestVersionCode = remoteVersionCode,
                    currentVersionCode = currentVersionCode,
                ),
                arm64DownloadUrl = mirrors.firstOrNull().orEmpty(),
                arm64SizeBytes = chosen.sizeBytes,
                summary = rawNotes.take(280),
                arm64Sha256 = chosen.sha256.lowercase(),
                releaseNotes = formatReleaseNotes(rawNotes),
                downloadMirrors = mirrors,
                selectedAbi = chosen.selectedAbi,
                sourceChannel = "国内直连 OTA 通道",
                latestVersionCode = remoteVersionCode,
            )
        }
    }.onFailure { err ->
        if (err is CancellationException) throw err
    }.getOrNull()

    suspend fun checkLatestAlpha(
        currentVersion: String,
        apiBaseUrl: String = "https://api.github.com",
        repo: String = "chongyangzhang92-hub/sol-android-releases",
        currentVersionCode: Int = 0,
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases?per_page=15"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SolNext/$currentVersion")
                .withAnonymousRegionHeader()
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
                val remoteVersionCode = extractVersionCode(latest, rawBody)

                UpdateInfo(
                    ok = true,
                    currentVersion = currentVersion,
                    latestTag = tag,
                    latestVersion = latestVer,
                    isNewer = isReleaseNewer(
                        latestVersion = latestVer,
                        currentVersion = currentVersion,
                        latestVersionCode = remoteVersionCode,
                        currentVersionCode = currentVersionCode,
                    ),
                    arm64DownloadUrl = arm64?.str("browser_download_url").orEmpty(),
                    arm64SizeBytes = arm64?.long("size") ?: 0L,
                    releasePageUrl = latest.str("html_url"),
                    publishedAt = latest.str("published_at"),
                    summary = summary,
                    arm64Sha256 = sha256,
                    latestVersionCode = remoteVersionCode,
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

    private fun majorVersionOf(v: String): Int =
        v.trim().removePrefix("v").substringBefore('.').toIntOrNull() ?: 0

    private fun isLegacyNineSeriesWithoutCode(version: String, versionCode: Int): Boolean =
        versionCode == 0 && majorVersionOf(version) >= 9

    /**
     * Authoritative release comparison: when both [latestVersionCode] and [currentVersionCode] are > 0,
     * compares monotonic Android `versionCode` first so display-version resets (e.g. `9.5.4` -> `0.3.0`
     * with `versionCode 954 -> 1005`) NEVER invert upgrade/downgrade ordering. Also guards against
     * legacy `9.x.x` releases (`versionCode == 0`) triggering a downgrade loop over modern `0.x.x`
     * builds (`currentVersionCode >= 1000`).
     */
    fun isReleaseNewer(
        latestVersion: String,
        currentVersion: String,
        latestVersionCode: Int = 0,
        currentVersionCode: Int = 0,
    ): Boolean {
        if (latestVersionCode > 0 && currentVersionCode > 0) {
            return latestVersionCode > currentVersionCode
        }
        // Prevent legacy 9.5.4 (versionCode == 0) from downgrading modern 0.3.x builds (versionCode >= 1000)!
        if (currentVersionCode >= 1000 && isLegacyNineSeriesWithoutCode(latestVersion, latestVersionCode)) {
            return false
        }
        return compareVersions(latestVersion, currentVersion) > 0
    }

    internal fun compareReleases(a: UpdateInfo, b: UpdateInfo): Int {
        if (a.latestVersionCode > 0 && b.latestVersionCode > 0) {
            val cmp = a.latestVersionCode.compareTo(b.latestVersionCode)
            if (cmp != 0) return cmp
        }
        // Always prefer a modern release (versionCode >= 1000) over a legacy 9.x.x release lacking versionCode!
        val aLegacy = isLegacyNineSeriesWithoutCode(a.latestVersion, a.latestVersionCode)
        val bLegacy = isLegacyNineSeriesWithoutCode(b.latestVersion, b.latestVersionCode)
        if (a.latestVersionCode >= 1000 && bLegacy) return 1
        if (b.latestVersionCode >= 1000 && aLegacy) return -1
        val verCmp = compareVersions(a.latestVersion, b.latestVersion)
        if (verCmp != 0) return verCmp
        if (a.isNewer != b.isNewer) return if (a.isNewer) 1 else -1
        if (a.latestVersionCode != b.latestVersionCode) return a.latestVersionCode.compareTo(b.latestVersionCode)
        return 0
    }

    internal fun extractVersionCode(obj: JsonObject, releaseBody: String = ""): Int {
        val direct = (obj["versionCode"] as? JsonPrimitive)?.longOrNull
            ?: (obj["version_code"] as? JsonPrimitive)?.longOrNull
            ?: (obj["versionCode"] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()
            ?: (obj["version_code"] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()
        if (direct != null && direct in 1L..Int.MAX_VALUE.toLong()) {
            return direct.toInt()
        }
        if (releaseBody.isNotBlank()) {
            val matched = Regex("""(?i)\bversion[_ -]?code\s*[:=]\s*(\d{1,9})\b""").find(releaseBody)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (matched != null && matched > 0) return matched
        }
        return 0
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
        allowPublicProxies: Boolean = true,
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
            if (allowPublicProxies && cleanRaw.startsWith("https://github.com/", ignoreCase = true)) {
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

    /**
     * Resolves a GitHub private release asset API URL (`https://api.github.com/repos/.../releases/assets/<id>`)
     * into its short-lived pre-signed HTTPS CDN URL via `Accept: application/octet-stream` + `Authorization: Bearer`,
     * so `SolOtaDownloader` can accelerate the download across 6 streams WITHOUT ever forwarding the GitHub token!
     */
    suspend fun resolvePrivateAssetSignedUrl(
        assetApiUrl: String,
        githubToken: String,
    ): String? = withContext(Dispatchers.IO) {
        val cleanUrl = assetApiUrl.trim()
        val cleanToken = githubToken.trim()
        if (cleanToken.isEmpty() || !isDirectOfficialGitHubApiUrl(cleanUrl)) return@withContext null
        runCatching {
            val noRedirectClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
            val req = Request.Builder()
                .url(cleanUrl)
                .get()
                .header("Accept", "application/octet-stream")
                .header("Authorization", "Bearer $cleanToken")
                .header("User-Agent", "SolNext-OTA")
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                if (resp.code in 301..308) {
                    resp.header("Location")?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
                } else null
            }
        }.getOrNull()
    }

    internal fun isDirectOfficialGitHubApiUrl(
        url: String,
        allowLocalhostForTest: Boolean = false,
    ): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.lowercase()
        if (host == "api.github.com") {
            return parsed.scheme.equals("https", ignoreCase = true)
        }
        if (allowLocalhostForTest && (host == "127.0.0.1" || host == "localhost")) {
            return parsed.scheme.equals("http", ignoreCase = true) || parsed.scheme.equals("https", ignoreCase = true)
        }
        return false
    }

    private fun JsonObject.str(k: String): String = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
}
