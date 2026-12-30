/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgShellService
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.net.SolSharedHttp
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Mobile releases are served directly. A GitHub fallback or third-party proxy can mix editions. */
internal object MobileOtaPolicy {
    private const val PUBLIC = "ai.sol.next"
    private const val PRIVATE = "ai.sol.next.dev"
    private const val PUBLIC_ROOT = "https://dl.solnext.app/"
    private const val PRIVATE_ROOT = "https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/"
    private val apkPath = Regex("""(?:v?[0-9][A-Za-z0-9._-]{0,96}/)?[a-zA-Z0-9][A-Za-z0-9._-]{0,160}\.apk""")
    private val versionName = Regex("""[0-9][0-9A-Za-z._-]{0,63}""")
    private val digest = Regex("[a-f0-9]{64}")

    fun enabled(mobile: Boolean, debug: Boolean, pkg: String, publicEdition: Boolean, feed: String): Boolean =
        mobile && !debug && when (pkg) {
            PUBLIC -> publicEdition && feed == PUBLIC_ROOT + "latest.json"
            PRIVATE -> !publicEdition && feed == PRIVATE_ROOT + "latest"
            else -> false
        }

    fun allowedApk(pkg: String, url: String): Boolean {
        val root = when (pkg) {
            PUBLIC -> PUBLIC_ROOT
            PRIVATE -> PRIVATE_ROOT + "download/"
            else -> return false
        }
        return url.startsWith(root) && apkPath.matches(url.substring(root.length))
    }

    fun parse(
        body: String,
        pkg: String,
        abis: List<String>,
        current: String,
        installedCode: Int,
    ): SolReleaseUpdater.UpdateInfo {
        val root = Json.parseToJsonElement(body) as JsonObject
        val entry = when (pkg) {
            PRIVATE -> if ("dev" in root) root.getValue("dev") as JsonObject else root
            PUBLIC -> root
            else -> error("Unsupported edition")
        }
        fun field(key: String) = (entry[key] as? JsonPrimitive)?.content.orEmpty().trim()
        require(field("packageName") == pkg)
        require(field("draft") != "true" && field("prerelease") != "true")
        val version = field("versionName").removePrefix("v")
        val code = field("versionCode").toInt()
        require(versionName.matches(version) && code > 0)
        val abi = abis.mapNotNull {
            when (it) {
                "arm64-v8a" -> "arm64"
                "x86_64" -> "x86_64"
                else -> null
            }
        }.plus("universal").first { field(it + "Url").isNotEmpty() }
        val url = field(abi + "Url")
        val hash = field(abi + "Sha256").lowercase()
        val size = field(abi + "SizeBytes").toLong()
        require(allowedApk(pkg, url) && digest.matches(hash) && size in 1_000_000L..2_147_483_647L)
        val notes = SolReleaseUpdater.formatReleaseNotes(field("notes"))
        return SolReleaseUpdater.UpdateInfo(
            ok = true, currentVersion = current, latestVersion = version, latestVersionCode = code,
            latestTag = field("tag").ifBlank { "v$version" }, isNewer = code > installedCode,
            arm64DownloadUrl = url, arm64Sha256 = hash, arm64SizeBytes = size,
            selectedAbi = abi, summary = notes.take(280), releaseNotes = notes,
            downloadMirrors = listOf(url), sourceChannel = if (pkg == PUBLIC) "公开版" else "开发版",
        )
    }

    /** Stream budget for permitted transfers. The actual plan is authorized separately. */
    fun automaticStreams(enabled: Boolean, online: Boolean, unmetered: Boolean): Int = when {
        !enabled || !online -> 0
        unmetered -> 8
        else -> 4
    }

    fun matchesRelease(
        installed: Long, archive: Long, expected: Int, debuggable: Boolean,
        installedSigners: Set<String>, archiveSigners: Set<String>,
    ): Boolean = !debuggable && archive > installed && archive == expected.toLong() &&
        installedSigners.isNotEmpty() && installedSigners == archiveSigners
}

/**
 * Cryptographically pinned upgrade policy allowing source-compiled / custom-signed / debug / lab
 * builds (`ai.sol.next.dev`, `ai.sol.next.coretest`, `ai.sol.next.aurora`, or self-signed `ai.sol.next`)
 * to verify and upgrade to the official signed `ai.sol.next` release without relaxing security on
 * official release installs.
 */
internal object SourceBuildUpgradePolicy {
    const val OFFICIAL_PUBLIC_PACKAGE = "ai.sol.next"
    const val OFFICIAL_PUBLIC_FEED_URL = "https://dl.solnext.app/latest.json"
    const val OFFICIAL_PUBLIC_REPO = "chongyangzhang92-hub/codex-go"
    const val OFFICIAL_PUBLIC_DIRECT_BASE = "https://dl.solnext.app/"
    // Pinned official release certificate SHA-256 digests (matching scripts/solnext-release-check.mjs).
    const val OFFICIAL_SIGNER_SDK33_PLUS =
        "0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4"
    const val OFFICIAL_SIGNER_LINEAGE_LEGACY =
        "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478"
    val OFFICIAL_PUBLIC_SIGNERS = setOf(
        OFFICIAL_SIGNER_SDK33_PLUS,
        OFFICIAL_SIGNER_LINEAGE_LEGACY,
    )

    fun isSourceCompiledBuild(
        packageName: String,
        isDebug: Boolean,
        isPrivateMobileChannel: Boolean,
        installedSigners: Set<String>,
    ): Boolean {
        if (isPrivateMobileChannel) return false
        if (isDebug) return true
        if (packageName != OFFICIAL_PUBLIC_PACKAGE) return true
        return installedSigners.none { it in OFFICIAL_PUBLIC_SIGNERS }
    }

    fun requiresUninstallBeforeOfficialInstall(
        currentPackageName: String,
        installedSigners: Set<String>,
    ): Boolean =
        currentPackageName == OFFICIAL_PUBLIC_PACKAGE &&
            installedSigners.none { it in OFFICIAL_PUBLIC_SIGNERS }

    fun isOfficialReleaseNewerForSourceBuild(
        installedOfficialVersionCode: Long,
        latestVersionCode: Int,
        latestVersion: String,
        currentVersion: String,
    ): Boolean {
        if (installedOfficialVersionCode <= 0L && latestVersionCode > 0) return true
        return SolReleaseUpdater.isReleaseNewer(
            latestVersion = latestVersion,
            currentVersion = currentVersion,
            latestVersionCode = latestVersionCode,
            currentVersionCode = installedOfficialVersionCode.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    fun exportDisplayNameForOfficialApk(
        latestVersion: String,
        latestVersionCode: Int,
        selectedAbi: String,
    ): String {
        val ver = SolReleaseUpdater.sanitizeVersionForFilename(latestVersion.ifBlank { "latest" })
        val abi = SolReleaseUpdater.sanitizeVersionForFilename(selectedAbi.trim().ifBlank { "arm64" })
            .ifBlank { "arm64" }
        return if (latestVersionCode > 0) {
            "Sol-Next-v$ver-build.$latestVersionCode-$abi.apk"
        } else {
            "Sol-Next-v$ver-$abi.apk"
        }
    }

    fun isOfficialReleaseArchiveValid(
        archivePackageName: String?,
        archiveVersionCode: Long,
        expectedVersionCode: Int,
        installedOfficialVersionCode: Long,
        archiveDebuggable: Boolean,
        sdkInt: Int,
        archiveApkContentsSigners: Set<String>,
        archiveHistorySigners: Set<String>,
    ): Boolean {
        if (archivePackageName != OFFICIAL_PUBLIC_PACKAGE) return false
        if (archiveDebuggable) return false
        if (archiveVersionCode <= 0L) return false
        if (expectedVersionCode > 0 && archiveVersionCode != expectedVersionCode.toLong()) return false
        if (installedOfficialVersionCode > 0L && archiveVersionCode <= installedOfficialVersionCode) return false
        if (archiveApkContentsSigners.size != 1) return false
        val activeSigner = archiveApkContentsSigners.first()
        return if (sdkInt >= 33) {
            activeSigner == OFFICIAL_SIGNER_SDK33_PLUS
        } else {
            activeSigner in OFFICIAL_PUBLIC_SIGNERS &&
                (archiveHistorySigners.isEmpty() || archiveHistorySigners.all { it in OFFICIAL_PUBLIC_SIGNERS })
        }
    }
}

/**
 * Autonomous Background OTA Upgrade & Push Notification Manager for Sol Next.
 *
 * Security-hardened lifecycle:
 *  1. Checks the mobile edition feed or legacy unified OTA channel over HTTPS.
 *  2. Sanitizes remote version strings so cache paths can never escape `cacheDir/ota`.
 *  3. Verifies EVERY downloaded APK before offering installation:
 *     - File size sanity + mandatory SHA-256 digest match from release metadata
 *     - Exact `packageName == app.packageName`
 *     - Monotonic `longVersionCode >= currentVersionCode` (prevents downgrade attacks)
 *     - Exact signing certificate match against the installed app (`GET_SIGNING_CERTIFICATES`)
 *  4. Uses the manifest-declared FileProvider authority (`${app.packageName}.updatefiles`),
 *     guards `canRequestPackageInstalls()`, and guarantees `downloading = false` in `finally`.
 */
class SolOtaManager(private val app: SolNextApp) {
    val mobileChannelAvailable = MobileOtaPolicy.enabled(
        BuildConfig.SOL_CODEX_MOBILE, BuildConfig.DEBUG, app.packageName,
        BuildConfig.SOL_PUBLIC_EDITION, BuildConfig.SOL_UPDATE_FALLBACK_JSON,
    )
    private val isPrivateMobileChannel = mobileChannelAvailable && app.packageName == "ai.sol.next.dev" && !BuildConfig.SOL_PUBLIC_EDITION
    val isSourceBuild: Boolean by lazy {
        val installedSigners = readPackageSigningDigests(app.packageName, useHistory = true)
        SourceBuildUpgradePolicy.isSourceCompiledBuild(
            packageName = app.packageName,
            isDebug = BuildConfig.DEBUG,
            isPrivateMobileChannel = isPrivateMobileChannel,
            installedSigners = installedSigners,
        )
    }
    val sourceUpgradeAvailable: Boolean get() = isSourceBuild
    val updateUiEnabled: Boolean get() = mobileChannelAvailable || sourceUpgradeAvailable
    private val meteredGateEnabled: Boolean get() = BuildConfig.SOL_CODEX_MOBILE && updateUiEnabled
    private val effectiveOtaPackage: String
        get() = if (isSourceBuild) SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_PACKAGE else app.packageName
    private val effectiveOtaFeedUrl: String
        get() = if (isSourceBuild) SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_FEED_URL else BuildConfig.SOL_UPDATE_FALLBACK_JSON
    private val manualDistribution: Boolean
        get() = !sourceUpgradeAvailable && (
            BuildConfig.APPLICATION_ID == "ai.sol.next.coretest" ||
                (BuildConfig.SOL_CODEX_MOBILE && !mobileChannelAvailable)
            )

    data class OtaState(
        val checking: Boolean = false,
        val lastCheckCompletedMs: Long? = null,
        val lastCheckFailed: Boolean = false,
        val downloading: Boolean = false,
        val progressPct: Int = 0,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val speedBytesPerSec: Long = 0L,
        val activeStreams: Int = 1,
        val activeMirrorHost: String = "",
        val patchStage: String? = null,
        val meteredPlan: MeteredOtaPlan? = null,
        val waitingForUnmetered: Boolean = false,
        val freeSpaceBytes: Long = 0L,
        val info: SolReleaseUpdater.UpdateInfo? = null,
        val downloadedApkPath: String? = null,
        val bannerDismissedVersion: String? = null,
        val popupDismissedVersion: String? = null,
        val statusText: String? = null,
        val installMessage: String? = null,
    ) {
        val hasAvailableUpdate: Boolean
            get() = info != null && info.ok && info.isNewer &&
                (info.arm64DownloadUrl.isNotBlank() || !downloadedApkPath.isNullOrBlank())

        val shouldShowBanner: Boolean
            get() {
                val i = info ?: return false
                return hasAvailableUpdate && releaseKey(i.latestVersion, i.latestVersionCode) != bannerDismissedVersion
            }

        /** Automatically pops up the in-app version update dialog whenever OTA detects a new release! */
        val shouldShowPopup: Boolean
            get() {
                val i = info ?: return false
                return hasAvailableUpdate && releaseKey(i.latestVersion, i.latestVersionCode) != popupDismissedVersion
            }
    }

    /** Optional verified uid=2000 shell executor wired by host runtime for silent self-OTA upgrades. */
    @Volatile
    var silentShellExecutor: (suspend (String) -> String?)? = null
        set(value) { field = if (BuildConfig.SOL_CODEX_MOBILE) null else value }

    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(OtaState())
    val state: StateFlow<OtaState> = _state.asStateFlow()

    private val _meteredAllowed = MutableStateFlow(prefs.getBoolean(K_METERED_ALLOWED, false))
    val meteredAllowed = _meteredAllowed.asStateFlow()

    fun setMeteredAllowed(allowed: Boolean) {
        prefs.edit().putBoolean(K_METERED_ALLOWED, allowed).apply()
        _meteredAllowed.value = allowed
        if (allowed && BuildConfig.SOL_CODEX_MOBILE && updateUiEnabled &&
            app.settings.autoOtaUpdate.value && _state.value.meteredPlan != null
        ) triggerNetworkAutoResume(settingsChanged = true)
    }

    fun waitForUnmetered(plan: MeteredOtaPlan) {
        val current = _state.value
        val info = current.info ?: return
        if (current.meteredPlan != plan || current.downloading || info.arm64Sha256 != plan.releaseSha) return
        if (manualSha == plan.releaseSha) manualSha = null
        prefs.edit().putString(K_WAIT_UNMETERED, plan.releaseSha).apply()
        _state.update {
            if (it.meteredPlan != plan) it else it.copy(
                waitingForUnmetered = true,
                popupDismissedVersion = releaseKey(info.latestVersion, info.latestVersionCode),
                statusText = "本次更新等待非计费网络",
            )
        }
    }

    // Propagates through both the Java patch reader and the parallel downloader without retrying.
    private class MeteredPause(val plan: MeteredOtaPlan) : kotlinx.coroutines.CancellationException()

    private fun requireTransferPermission(plan: MeteredOtaPlan, once: MeteredOtaPlan?) {
        if (!hasValidatedInternet()) throw java.io.IOException("网络已断开，请联网后继续更新")
        if (plan.requiresChoice(isUnmeteredNetwork(), _meteredAllowed.value, once,
                prefs.getString(K_WAIT_UNMETERED, null))) throw MeteredPause(plan)
    }

    private fun meteredPauseNeeded(): Boolean {
        val current = _state.value
        return meteredGateEnabled && (current.waitingForUnmetered ||
            current.meteredPlan != null && !_meteredAllowed.value) && !isUnmeteredNetwork()
    }

    private val idlePrefs = app.getSharedPreferences(IDLE_PREF, Context.MODE_PRIVATE)
    private val _idleInstallEnabled = MutableStateFlow(idlePrefs.getBoolean("enabled", true))
    val idleInstallEnabled = _idleInstallEnabled.asStateFlow()
    private val idleStaging = AtomicBoolean()
    @Volatile internal var chatBusy = false
    @Volatile internal var chatView: java.lang.ref.WeakReference<android.webkit.WebView>? = null
    @Volatile private var manualSha: String? = null

    fun setIdleInstallEnabled(value: Boolean) {
        idlePrefs.edit().putBoolean("enabled", value).apply()
        _idleInstallEnabled.value = value
    }

    private fun idleForUpdate(info: SolReleaseUpdater.UpdateInfo): Boolean = runCatching {
        if (!mobileChannelAvailable || isSourceBuild || app.packageName != "ai.sol.next" ||
            Build.VERSION.SDK_INT < 31 || manualSha == info.arm64Sha256 ||
            _state.value.info?.arm64Sha256 != info.arm64Sha256 ||
            _state.value.downloading || _state.value.checking ||
            app.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false) return false
        val pool = app.vscreenPool.snapshot.value
        val busy = chatBusy || app.session.liveTurn.value?.active == true ||
            app.session.pendingConfirmation.value != null ||
            ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.value != null ||
            ai.sol.next.bg.SolBgTaskService.activeTokenCount() > 0 ||
            app.parallelTasks.activeRunningCount > 0 || app.workbenchRuntime.embeddedRuntime.isBusy() ||
            pool.activeCount > 0 || pool.slots.any { it.taskActive || it.humanTakeover || it.status == "running" } ||
            app.calls.state.value.phase != ai.sol.next.calls.CallPhase.IDLE ||
            ai.sol.next.canvas.MobileScreenShare.active.value || app.screenTakeover.takeoverState.value.active
        IdleInstallPolicy.canStage(
            Build.VERSION.SDK_INT, app.settings.autoOtaUpdate.value, idleInstallEnabled.value,
            app.packageManager.canRequestPackageInstalls(), false, busy, info.isNewer,
            idlePrefs.getString("attempt", "") == info.arm64Sha256,
        )
    }.getOrDefault(false)

    internal suspend fun rendererIdle(renderer: android.webkit.WebView? = chatView?.get()): Boolean = withContext(Dispatchers.Main) {
        val view = renderer ?: return@withContext true
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        runCatching {
            view.evaluateJavascript("""document.readyState==="complete" && !Array.from(document.querySelectorAll('button[aria-label^="停止"],button[aria-label^="Stop"],[role="dialog"],dialog[open]')).some(e=>e.getClientRects().length&&!e.closest('[inert],[aria-hidden="true"],[hidden],[data-state="closed"]'))""") {
                result.complete(it == "true")
            }
        }.onFailure { result.complete(false) }
        kotlinx.coroutines.withTimeoutOrNull(1800L) { result.await() } ?: false
    }

    /** Only wakes when a verified update is cached. Recheck after idle grace, before writing and at commit. */
    private fun watchIdleInstall() {
        if (!mobileChannelAvailable || isSourceBuild || app.packageName != "ai.sol.next" || Build.VERSION.SDK_INT < 31) return
        app.appScope.launch(Dispatchers.IO) {
            while (isActive) {
                val snapshot = state.first { it.hasAvailableUpdate && it.downloadedApkPath != null &&
                    idlePrefs.getString("attempt", "") != it.info?.arm64Sha256 }
                delay(30_000)
                val info = snapshot.info ?: continue
                val file = File(snapshot.downloadedApkPath ?: continue)
                if (!file.isFile || !idleForUpdate(info) || !rendererIdle()) continue
                delay(12_000)
                if (!idleForUpdate(info) || !hasValidatedInternet()) continue
                val latest = runCatching { checkMobileFeed(Build.SUPPORTED_ABIS.toList()) }.getOrNull() ?: continue
                if (latest.arm64Sha256 != info.arm64Sha256 || latest.latestVersionCode != info.latestVersionCode ||
                    !latest.isNewer || latest.arm64SizeBytes != file.length() ||
                    verifyDownloadedApk(file, info.arm64Sha256, info.latestVersionCode) != null ||
                    !rendererIdle() || !idleStaging.compareAndSet(false, true)) continue
                try {
                    submitIdleUpdate(app, file, info.arm64Sha256) { idleForUpdate(info) }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    idlePrefs.edit().putString("attempt", info.arm64Sha256).apply()
                    onIdleInstallDeclined()
                } finally {
                    idleStaging.set(false)
                }
            }
        }
    }

    internal fun onIdleInstallDeclined() {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        if (snapshot.downloadedApkPath == null || info.arm64Sha256 != idlePrefs.getString("attempt", "")) return
        _state.update { it.copy(statusText = "更新已就绪，请点按安装", popupDismissedVersion = null) }
        postUpdateNotification(info, readyToInstall = true)
    }

    private val downloadClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .apply {
                if (BuildConfig.SOL_CODEX_MOBILE) {
                    // The common range downloader re-enables redirects on its derived clients.
                    followRedirects(false)
                    followSslRedirects(false)
                    addNetworkInterceptor { chain ->
                        val url = chain.request().url.toString()
                        val allowedFeed = effectiveOtaFeedUrl
                        val allowedPkg = effectiveOtaPackage
                        if (!updateUiEnabled || (url != allowedFeed &&
                                !MobileOtaPolicy.allowedApk(allowedPkg, url))) {
                            throw java.io.IOException("更新地址不属于当前版本")
                        }
                        val response = chain.proceed(chain.request())
                        if (response.isRedirect) {
                            response.close()
                            throw java.io.IOException("更新地址不允许重定向")
                        }
                        response
                    }
                }
            }
            .build()
    }

    @Volatile private var patchFeed: String? = null

    @Volatile private var cachedInstalledVersionCode: Int? = null

    /**
     * Resolves the running package's actual `versionCode` from [PackageManager] (`longVersionCode`),
     * falling back to [BuildConfig.VERSION_CODE] only if PackageManager lookup fails or returns `<= 0`.
     * Prevents stale compile-time inlined `BuildConfig.VERSION_CODE` constants from triggering false
     * update detection or self-update loops.
     */
    internal fun resolveInstalledVersionCode(): Int {
        cachedInstalledVersionCode?.let { return it }
        val runtimeCode = runCatching {
            val pm = app.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(app.packageName, 0)
            }
            info.longVersionCode
        }.getOrNull()
        val resolved = resolveInstalledVersionCode(
            packageVersionProvider = { runtimeCode },
            buildConfigVersionCode = BuildConfig.VERSION_CODE,
        )
        if (runtimeCode != null && runtimeCode > 0L) {
            cachedInstalledVersionCode = resolved
        }
        return resolved
    }

    private data class OfficialSlotStatus(
        val installedOfficialVersionCode: Long,
        val hasForeignSignedOfficialSlot: Boolean,
    )

    private fun inspectOfficialSlot(): OfficialSlotStatus {
        val pm = app.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_PACKAGE,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_PACKAGE,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            }
        }.getOrNull() ?: return OfficialSlotStatus(0L, false)
        val signers = extractSigningDigests(info.signingInfo, forceHistory = true)
        val isOfficialSigned = signers.any { it in SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_SIGNERS }
        return if (isOfficialSigned) {
            OfficialSlotStatus(info.longVersionCode, false)
        } else {
            OfficialSlotStatus(0L, true)
        }
    }

    private fun checkMobileFeed(abis: List<String>): SolReleaseUpdater.UpdateInfo {
        check(updateUiEnabled)
        val feedUrl = effectiveOtaFeedUrl
        val targetPkg = effectiveOtaPackage
        val baseCode = if (isSourceBuild) {
            inspectOfficialSlot().installedOfficialVersionCode.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        } else {
            resolveInstalledVersionCode()
        }
        val request = Request.Builder().url(feedUrl)
            .header("Cache-Control", "no-cache").build()
        return downloadClient.newCall(request).apply {
            timeout().timeout(20, TimeUnit.SECONDS)
        }.execute().use { response ->
            check(response.code == 200)
            val source = checkNotNull(response.body).source()
            check(!source.request(512L * 1024 + 1))
            val body = source.readUtf8()
            MobileOtaPolicy.parse(
                body, targetPkg, abis, BuildConfig.VERSION_NAME, baseCode,
            ).let { parsed ->
                if (isSourceBuild) parsed.copy(sourceChannel = "官方正式版通道") else parsed
            }.also { info ->
                patchFeed = body.takeIf {
                    !isSourceBuild && info.isNewer && app.packageName == "ai.sol.next" && info.selectedAbi == "arm64" &&
                        (Json.parseToJsonElement(body) as? JsonObject)?.get("patchV1") is JsonObject
                }
            }
        }
    }

    @Volatile
    private var periodicStarted = false

    private val downloadGuard = AtomicBoolean(false)

    private val pendingInstallOnComplete = AtomicBoolean(false)

    @Volatile
    private var pendingInstallContextRef: java.lang.ref.WeakReference<Context>? = null

    @Volatile
    private var lastInteractiveInstallAtMs = 0L

    @Volatile
    private var pendingAutoInstallAfterPermission = false

    private var pendingMobileInstallSha: String? = null

    @Volatile
    private var lastResumeCheckAtMs = 0L

    @Volatile
    private var lastNetworkCallbackTriggerMs = 0L

    @Volatile
    private var networkCallbackRegistered = false

    private fun isAllAutomationIdle(): Boolean {
        val mainIdle = runCatching { app.session.liveTurn.value?.active != true }.getOrDefault(false)
        val poolIdle = runCatching { app.vscreenPool.snapshot.value.activeCount == 0 }.getOrDefault(false)
        return mainIdle && poolIdle
    }

    /** Hydrates an already-downloaded verified APK from previous session so offline startup stays App-Store reliable. */
    private fun hydratePersistedReadyUpdate() {
        runCatching {
            val ver = prefs.getString(K_CACHED_VER, "").orEmpty().trim()
            val vc = prefs.getInt(K_CACHED_VC, 0)
            val dlUrl = prefs.getString(K_CACHED_URL, "").orEmpty().trim()
            val sha = prefs.getString(K_CACHED_SHA, "").orEmpty().trim()
            val notes = prefs.getString(K_CACHED_NOTES, "").orEmpty()
            val abi = prefs.getString(K_CACHED_ABI, "arm64").orEmpty()
            val path = prefs.getString(K_CACHED_PATH, "").orEmpty().trim()
            if (ver.isBlank() || path.isBlank()) return
            if (BuildConfig.SOL_CODEX_MOBILE && (!updateUiEnabled ||
                    !MobileOtaPolicy.allowedApk(effectiveOtaPackage, dlUrl) ||
                    existingApkFile(ver, vc)?.absolutePath != path)) return
            val isNewer = if (isSourceBuild) {
                SourceBuildUpgradePolicy.isOfficialReleaseNewerForSourceBuild(
                    installedOfficialVersionCode = inspectOfficialSlot().installedOfficialVersionCode,
                    latestVersionCode = vc,
                    latestVersion = ver,
                    currentVersion = BuildConfig.VERSION_NAME,
                )
            } else {
                SolReleaseUpdater.isReleaseNewer(
                    latestVersion = ver,
                    currentVersion = BuildConfig.VERSION_NAME,
                    latestVersionCode = vc,
                    currentVersionCode = resolveInstalledVersionCode(),
                )
            }
            if (!isNewer) {
                clearPersistedUpdateMeta()
                return
            }
            val apk = File(path)
            if (!apk.isFile || verifyDownloadedApk(apk, sha, vc) != null) return
            val restored = SolReleaseUpdater.UpdateInfo(
                ok = true,
                currentVersion = BuildConfig.VERSION_NAME,
                latestTag = "v$ver",
                latestVersion = ver,
                isNewer = true,
                arm64DownloadUrl = dlUrl.takeIf { isDirectApkDownloadUrl(it) }.orEmpty(),
                arm64SizeBytes = apk.length(),
                arm64Sha256 = sha,
                releasePageUrl = "https://github.com/${BuildConfig.SOL_UPDATE_REPO}/releases/latest",
                summary = notes.take(280),
                releaseNotes = notes,
                selectedAbi = abi,
                sourceChannel = "本地已验证缓存",
                latestVersionCode = vc,
            )
            _state.update { cur ->
                if (cur.info?.ok == true) cur
                else cur.copy(
                    info = restored,
                    downloadedApkPath = apk.absolutePath,
                    progressPct = 100,
                    statusText = "新版本 v$ver 已自动下载就绪，点击立即安装",
                )
            }
        }
    }

    private fun persistUpdateMeta(info: SolReleaseUpdater.UpdateInfo, downloadedApkPath: String?) {
        runCatching {
            prefs.edit()
                .putString(K_CACHED_VER, info.latestVersion)
                .putInt(K_CACHED_VC, info.latestVersionCode)
                .putString(K_CACHED_URL, info.arm64DownloadUrl)
                .putString(K_CACHED_SHA, info.arm64Sha256)
                .putString(K_CACHED_NOTES, info.releaseNotes.ifBlank { info.summary }.take(1_200))
                .putString(K_CACHED_ABI, info.selectedAbi)
                .putString(K_CACHED_PATH, downloadedApkPath.orEmpty())
                .apply()
        }
    }

    private fun clearPersistedUpdateMeta() {
        runCatching {
            prefs.edit()
                .remove(K_CACHED_VER)
                .remove(K_CACHED_VC)
                .remove(K_CACHED_URL)
                .remove(K_CACHED_SHA)
                .remove(K_CACHED_NOTES)
                .remove(K_CACHED_ABI)
                .remove(K_CACHED_PATH)
                .apply()
        }
    }

    private fun registerNetworkAutoResumeCallback() {
        if (networkCallbackRegistered) return
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                if (!BuildConfig.SOL_CODEX_MOBILE) {
                    triggerNetworkAutoResume()
                    return
                }
                // Some Wi-Fi networks can reach the feed but block Android's validation probe.
                // Allow the validated callback to win, then recheck only the same default network.
                app.appScope.launch(Dispatchers.IO) {
                    delay(1_500L)
                    if (cm.activeNetwork == network && hasValidatedInternet() &&
                        cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true
                    ) triggerNetworkAutoResume()
                }
            }

            override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    triggerNetworkAutoResume()
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallbackRegistered = true
        }
    }

    private fun automaticMobileStreams() = MobileOtaPolicy.automaticStreams(
        app.settings.autoOtaUpdate.value, hasValidatedInternet(), isUnmeteredNetwork(),
    )

    private fun OtaState.mobileCheckDue(now: Long, resumed: Boolean = false, reconnected: Boolean = false) =
        !checking && !downloading && !downloadGuard.get() && MobileOtaRefresh.due(
            now, lastCheckCompletedMs, lastCheckFailed, !downloadedApkPath.isNullOrBlank(),
            resumed = resumed, reconnected = reconnected,
        )

    /** The activity owns only the timer. Downloads and in-flight checks survive a pause. */
    internal suspend fun watchMobileForeground() {
        if (!updateUiEnabled || !BuildConfig.SOL_CODEX_MOBILE) return
        while (currentCoroutineContext().isActive) {
            delay(MobileOtaRefresh.FOREGROUND_TICK_MS)
            if (_state.value.mobileCheckDue(android.os.SystemClock.elapsedRealtime())) {
                app.appScope.launch(Dispatchers.IO) {
                    if (hasValidatedInternet() && _state.value.mobileCheckDue(android.os.SystemClock.elapsedRealtime()))
                        runCatching { checkForUpdates(manual = false) }
                }
            }
        }
    }

    private fun triggerNetworkAutoResume(settingsChanged: Boolean = false) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val st = _state.value
        val becameFree = (st.waitingForUnmetered || st.meteredPlan != null) && isUnmeteredNetwork()
        if (!becameFree && !settingsChanged && lastNetworkCallbackTriggerMs > 0L &&
            nowMs - lastNetworkCallbackTriggerMs < NETWORK_RESUME_DEBOUNCE_MS) return
        val allowAutoOnCurrentNet = !meteredPauseNeeded() &&
            (!isSourceBuild || BuildConfig.SOL_CODEX_MOBILE || isUnmeteredNetwork())
        val needsResumeDownload = app.settings.autoOtaUpdate.value && allowAutoOnCurrentNet &&
            st.hasAvailableUpdate &&
            st.downloadedApkPath.isNullOrBlank() &&
            !st.downloading &&
            !downloadGuard.get()
        val needsFreshCheck = if (BuildConfig.SOL_CODEX_MOBILE)
            st.mobileCheckDue(nowMs, reconnected = true)
        else st.info?.ok != true && !st.checking
        if (!needsResumeDownload && !needsFreshCheck) return
        lastNetworkCallbackTriggerMs = nowMs
        app.appScope.launch(Dispatchers.IO) {
            delay(1_200L)
            if (!hasValidatedInternet()) {
                if (lastNetworkCallbackTriggerMs == nowMs) lastNetworkCallbackTriggerMs = 0L
                return@launch
            }
            if (needsResumeDownload && (!BuildConfig.SOL_CODEX_MOBILE || !needsFreshCheck)) {
                if (BuildConfig.SOL_CODEX_MOBILE &&
                    (automaticMobileStreams() == 0 || meteredPauseNeeded() || _state.value.checking ||
                        !_state.value.hasAvailableUpdate || !_state.value.downloadedApkPath.isNullOrBlank())) return@launch
                val info = _state.value.info ?: return@launch
                val err = downloadApkInternal(
                    mirrors = filterDirectApkMirrors(
                        mirrors = info.downloadMirrors.ifEmpty { listOf(info.arm64DownloadUrl) },
                        releasePageUrl = info.releasePageUrl,
                    ),
                    version = info.latestVersion,
                    versionCode = info.latestVersionCode,
                    expectedSha256 = info.arm64Sha256,
                    launchInstaller = false,
                )
                if (err == null) {
                    handleBackgroundDownloadReady(info)
                }
            } else {
                if (BuildConfig.SOL_CODEX_MOBILE && !_state.value.mobileCheckDue(
                        android.os.SystemClock.elapsedRealtime(), reconnected = true)) return@launch
                runCatching { checkForUpdates(manual = false) }
            }
        }
    }

    private suspend fun handleBackgroundDownloadReady(info: SolReleaseUpdater.UpdateInfo) {
        val downloadedFile = _state.value.downloadedApkPath?.let { File(it) }
            ?.takeIf { it.isFile && it.length() >= MIN_APK_BYTES }
        persistUpdateMeta(info, downloadedFile?.absolutePath)
        // If user already tapped "立即更新" during the background download and deferred install
        // just ran on completion, do not double-trigger silent install or redundant notifications.
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (lastInteractiveInstallAtMs > 0L && nowMs - lastInteractiveInstallAtMs < 15_000L) {
            return
        }
        if (downloadedFile != null &&
            silentShellExecutor != null &&
            isAllAutomationIdle() &&
            verifyDownloadedApk(downloadedFile, info.arm64Sha256, info.latestVersionCode) == null &&
            trySilentShellInstall(downloadedFile)
        ) {
            _state.update { it.copy(statusText = "✓ 已在后台静默更新并刷新 Sol Next") }
            return
        }
        // Surface ready-to-install popup & update notification immediately so upgrade is 1-tap instant!
        if (!BuildConfig.SOL_CODEX_MOBILE) _state.update { it.copy(popupDismissedVersion = null) }
        postUpdateNotification(info, readyToInstall = downloadedFile != null)
    }

    /**
     * Smoothly resumes pending APK installation automatically on Android 11–16 as soon as the user
     * returns from granting `ACTION_MANAGE_UNKNOWN_APP_SOURCES`, AND triggers a lightweight
     * rate-limited update check whenever the user returns to the Home screen so any newly
     * published release immediately pops up [ai.sol.next.canvas.orbit.SolOtaUpdateSheet].
     */
    fun onHostActivityResumed(activity: android.app.Activity) {
        if (manualDistribution) return
        if (BuildConfig.SOL_CODEX_MOBILE && pendingMobileInstallSha != null) {
            // Consume this consent once. A denied permission, new build or process restart requires a new tap.
            val approved = pendingMobileInstallSha
            pendingMobileInstallSha = null
            val snapshot = _state.value
            val info = snapshot.info
            val path = snapshot.downloadedApkPath
            if (info == null || info.arm64Sha256 != approved || path == null ||
                !app.packageManager.canRequestPackageInstalls()) {
                reportMobileInstall("未安装更新，可重新确认安装")
                return
            }
            app.appScope.launch(Dispatchers.IO) {
                val file = File(path)
                val problem = verifyDownloadedApk(file, info.arm64Sha256, info.latestVersionCode)
                    ?: prepareSourceBuildMigrationIfNeeded(file)
                withContext(Dispatchers.Main) {
                    val error = problem ?: launchInstaller(activity, file, info.arm64Sha256)
                    reportMobileInstall(error)
                }
            }
            return
        }
        if (!BuildConfig.SOL_CODEX_MOBILE && pendingAutoInstallAfterPermission &&
            app.packageManager.canRequestPackageInstalls()) {
            pendingAutoInstallAfterPermission = false
            val apkPath = _state.value.downloadedApkPath
            val apkFile = apkPath?.let { File(it) }?.takeIf { it.isFile && it.length() >= MIN_APK_BYTES }
            if (apkFile != null) {
                app.appScope.launch(Dispatchers.IO) {
                    val info = _state.value.info
                    val expectedSha = info?.arm64Sha256.orEmpty()
                    val minVersionCode = info?.latestVersionCode ?: 0
                    if (verifyDownloadedApk(apkFile, expectedSha, minVersionCode) == null) {
                        val migrationMsg = prepareSourceBuildMigrationIfNeeded(apkFile)
                        withContext(Dispatchers.Main) {
                            val err = migrationMsg ?: launchInstaller(activity, apkFile)
                            _state.update {
                                it.copy(
                                    statusText = err ?: "✓ 已开启安装权限，正在调起系统安装器…",
                                    installMessage = if (isSourceBuild) err else it.installMessage,
                                )
                            }
                        }
                    }
                }
            }
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val due = if (BuildConfig.SOL_CODEX_MOBILE) _state.value.mobileCheckDue(nowMs, resumed = true)
            else !_state.value.checking && (lastResumeCheckAtMs == 0L || nowMs - lastResumeCheckAtMs >= RESUME_CHECK_COOLDOWN_MS)
        if (due) {
            lastResumeCheckAtMs = nowMs
            app.appScope.launch(Dispatchers.IO) {
                runCatching { checkForUpdates(manual = false) }
            }
        }
    }

    fun startAutonomousChecks() {
        if (manualDistribution) return
        if (periodicStarted) return
        periodicStarted = true
        watchIdleInstall()
        registerNetworkAutoResumeCallback()
        if (BuildConfig.SOL_CODEX_MOBILE) {
            app.appScope.launch(Dispatchers.IO) {
                app.settings.autoOtaUpdate.drop(1).collect { enabled ->
                    if (enabled) triggerNetworkAutoResume(settingsChanged = true)
                }
            }
        }
        app.appScope.launch(Dispatchers.IO) {
            hydratePersistedReadyUpdate()
            delay(1_500L)
            while (isActive) {
                // Always check for new releases so Home immediately pops up SolOtaUpdateSheet;
                // `settings.autoOtaUpdate` still strictly gates silent background download/install!
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (!BuildConfig.SOL_CODEX_MOBILE || _state.value.mobileCheckDue(nowMs)) {
                    lastResumeCheckAtMs = nowMs
                    runCatching { checkForUpdates(manual = false) }
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
        if (BuildConfig.SOL_CODEX_MOBILE) return
        // If verified uid=2000 shell helper connects later while a verified APK is already cached & all
        // tasks/virtual screens are idle, apply the silent update automatically!
        app.appScope.launch(Dispatchers.IO) {
            app.bgHelper.connected.collect { connected ->
                if (!connected || !app.settings.autoOtaUpdate.value || silentShellExecutor == null) return@collect
                delay(2_500L)
                if (!isAllAutomationIdle()) return@collect
                val st = _state.value
                val info = st.info ?: return@collect
                if (!st.hasAvailableUpdate) return@collect
                val apkFile = st.downloadedApkPath?.let { File(it) }
                    ?.takeIf { it.isFile && it.length() >= MIN_APK_BYTES } ?: return@collect
                if (verifyDownloadedApk(apkFile, info.arm64Sha256, info.latestVersionCode) == null &&
                    trySilentShellInstall(apkFile)
                ) {
                    _state.update { it.copy(statusText = "✓ 已在后台静默更新并刷新 Sol Next") }
                }
            }
        }
    }

    fun dismissBannerForCurrentUpdate() {
        val info = _state.value.info ?: return
        val key = releaseKey(info.latestVersion, info.latestVersionCode)
        if (key.isBlank()) return
        _state.update { it.copy(bannerDismissedVersion = key) }
    }

    fun dismissPopupForCurrentUpdate() {
        val info = _state.value.info ?: return
        val key = releaseKey(info.latestVersion, info.latestVersionCode)
        if (key.isBlank()) return
        _state.update { it.copy(popupDismissedVersion = key) }
    }

    fun reopenUpdatePopup() {
        _state.update { it.copy(popupDismissedVersion = null) }
    }

    suspend fun checkForUpdates(manual: Boolean = false): SolReleaseUpdater.UpdateInfo {
        if (manualDistribution) {
            val notice = if (BuildConfig.SOL_CODEX_MOBILE) "此版本仅支持手动安装同包名、同签名的新版 APK"
                else "Sol Next 内测版请从私有 GitHub Releases 更新。 / Update this test build from private GitHub Releases."
            if (manual) _state.update { it.copy(statusText = notice) }
            return SolReleaseUpdater.UpdateInfo(false, BuildConfig.VERSION_NAME, error = notice)
        }
        synchronized(downloadGuard) {
            if (_state.value.checking || (BuildConfig.SOL_CODEX_MOBILE && downloadGuard.get())) {
                return _state.value.info ?: SolReleaseUpdater.UpdateInfo(false, BuildConfig.VERSION_NAME, error = "正在检查中…")
            }
            _state.update { it.copy(checking = true, statusText = if (manual) "正在检查最新版本…" else it.statusText) }
        }
        if (!BuildConfig.SOL_CODEX_MOBILE) return performCheck(manual)
        return try {
            withContext(Dispatchers.IO) { performCheck(manual) }
        } catch (error: Throwable) {
            _state.update { it.copy(checking = false) }
            throw error
        }
    }

    private suspend fun performCheck(manual: Boolean): SolReleaseUpdater.UpdateInfo {
        val deviceAbis = Build.SUPPORTED_ABIS.toList().map { it.trim() }.filter { it.isNotEmpty() }
        val deviceAbi = deviceAbis.firstOrNull().orEmpty().ifBlank { "arm64-v8a" }
        val res = runCatching {
            if (BuildConfig.SOL_CODEX_MOBILE) return@runCatching checkMobileFeed(deviceAbis)
            if (isSourceBuild) {
                val direct = runCatching { checkMobileFeed(deviceAbis) }.getOrNull()
                if (direct != null && direct.ok) return@runCatching direct
                val installedOfficial = inspectOfficialSlot().installedOfficialVersionCode
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                return@runCatching SolReleaseUpdater.checkLatestUnified(
                    currentVersion = BuildConfig.VERSION_NAME,
                    currentVersionCode = installedOfficial,
                    vpsMirrorPrefix = BuildConfig.SOL_UPDATE_VPS_MIRROR,
                    repo = SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_REPO,
                    editionHint = BuildConfig.SOL_EDITION,
                    isPublicEdition = true,
                    preferredAbi = deviceAbi,
                    supportedAbis = deviceAbis,
                    legacyOtaJsonUrl = SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_FEED_URL,
                    publicDirectMirrorBase = SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_DIRECT_BASE,
                    githubToken = "",
                ).let { unified ->
                    if (unified.ok) {
                        val newer = SourceBuildUpgradePolicy.isOfficialReleaseNewerForSourceBuild(
                            installedOfficialVersionCode = installedOfficial.toLong(),
                            latestVersionCode = unified.latestVersionCode,
                            latestVersion = unified.latestVersion,
                            currentVersion = BuildConfig.VERSION_NAME,
                        )
                        unified.copy(isNewer = newer, sourceChannel = "官方正式版通道")
                    } else unified
                }
            }
            val ghToken = runCatching { app.githubHub.currentTokenForPrivateOta() }.getOrDefault("")
            SolReleaseUpdater.checkLatestUnified(
                currentVersion = BuildConfig.VERSION_NAME,
                currentVersionCode = resolveInstalledVersionCode(),
                vpsMirrorPrefix = BuildConfig.SOL_UPDATE_VPS_MIRROR,
                repo = BuildConfig.SOL_UPDATE_REPO,
                editionHint = BuildConfig.SOL_EDITION,
                isPublicEdition = BuildConfig.SOL_PUBLIC_EDITION,
                preferredAbi = deviceAbi,
                supportedAbis = deviceAbis,
                legacyOtaJsonUrl = BuildConfig.SOL_UPDATE_FALLBACK_JSON,
                publicDirectMirrorBase = BuildConfig.SOL_PUBLIC_DIRECT_MIRROR,
                githubToken = ghToken,
            )
        }.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) {
                _state.update { it.copy(checking = false) }
                throw err
            }
            SolReleaseUpdater.UpdateInfo(
                ok = false,
                currentVersion = BuildConfig.VERSION_NAME,
                error = if (BuildConfig.SOL_CODEX_MOBILE) "当前更新通道不可用或清单校验失败" else err.message ?: "网络异常",
            )
        }
        val cachedApk = if (res.ok && res.isNewer) {
            existingApkFile(res.latestVersion, res.latestVersionCode)
                ?.takeIf { verifyDownloadedApk(it, res.arm64Sha256, res.latestVersionCode) == null }
        } else null
        val targetPartName = if (res.ok && res.isNewer && res.latestVersion.isNotBlank()) {
            "${apkFileName(res.latestVersion, res.latestVersionCode)}.part"
        } else null
        // Clean up older/stale APK downloads ONLY after a successful remote check confirms
        // the current target/latest version (never wipe cached APKs on offline/network failure!).
        if (res.ok && !downloadGuard.get()) {
            pruneStaleCachedApks(
                keepFileName = cachedApk?.name,
                keepPartFileName = targetPartName,
            )
        }

        val abiTag = when {
            res.selectedAbi.equals("universal", ignoreCase = true) -> "通用版"
            res.selectedAbi.equals("x86_64", ignoreCase = true) -> "x86_64"
            res.selectedAbi.equals("x86", ignoreCase = true) -> "x86"
            res.selectedAbi.equals("armeabi-v7a", ignoreCase = true) -> "ARM32"
            else -> "ARM64"
        }
        val channelTag = res.sourceChannel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        val status = when {
            !res.ok -> if (manual) "检查失败：${res.error ?: "网络异常"}" else _state.value.statusText
            res.isNewer && res.arm64DownloadUrl.isBlank() ->
                if (manual) "发现新版本 v${res.latestVersion}，但暂无适配当前设备架构的安装包" else _state.value.statusText
            res.isNewer && cachedApk != null -> "新版本 v${res.latestVersion} ($abiTag) 已自动下载就绪，点击立即安装"
            res.isNewer -> "发现新版本 v${res.latestVersion} ($abiTag$channelTag)！"
            else -> "当前已是最新版本 (v${BuildConfig.VERSION_NAME}$channelTag)"
        }
        val waiting = res.ok && res.isNewer && cachedApk == null && updateUiEnabled &&
            res.arm64Sha256 == prefs.getString(K_WAIT_UNMETERED, null)
        val freeBytes = app.cacheDir.usableSpace
        _state.update {
            if (!res.ok) {
                // Retain previously downloaded APK and valid release info across transient offline checks.
                val retainedPath = it.downloadedApkPath?.takeIf { path ->
                    File(path).let { f -> f.isFile && f.length() >= MIN_APK_BYTES }
                }
                it.copy(
                    checking = false,
                    lastCheckCompletedMs = android.os.SystemClock.elapsedRealtime(),
                    lastCheckFailed = true,
                    info = if (it.info?.ok == true) it.info else res,
                    downloadedApkPath = retainedPath,
                    statusText = status,
                )
            } else {
                val expectedApkName = if (res.isNewer && res.latestVersion.isNotBlank()) {
                    apkFileName(res.latestVersion, res.latestVersionCode)
                } else null
                val preservedPath = cachedApk?.absolutePath
                    ?: it.downloadedApkPath?.takeIf { path ->
                        !BuildConfig.SOL_CODEX_MOBILE && expectedApkName != null &&
                            File(path).let { f -> f.name == expectedApkName && f.isFile && f.length() >= MIN_APK_BYTES }
                    }
                it.copy(
                    checking = false,
                    lastCheckCompletedMs = android.os.SystemClock.elapsedRealtime(),
                    lastCheckFailed = false,
                    info = res,
                    patchStage = null,
                    meteredPlan = it.meteredPlan?.takeIf { plan -> preservedPath == null && plan.releaseSha == res.arm64Sha256 },
                    waitingForUnmetered = waiting,
                    freeSpaceBytes = freeBytes,
                    downloadedBytes = 0,
                    totalBytes = 0,
                    downloadedApkPath = preservedPath,
                    installMessage = it.installMessage.takeIf { _ -> preservedPath != null && it.info?.arm64Sha256 == res.arm64Sha256 },
                    bannerDismissedVersion = if (manual) null else it.bannerDismissedVersion,
                    popupDismissedVersion = when {
                        manual -> null
                        waiting -> releaseKey(res.latestVersion, res.latestVersionCode)
                        else -> it.popupDismissedVersion
                    },
                    statusText = if (it.downloading) it.statusText else status,
                )
            }
        }

        if (res.ok && !res.isNewer) {
            clearPersistedUpdateMeta()
        }
        val effectiveApkMirrors = if (res.ok && res.isNewer) {
            filterDirectApkMirrors(
                mirrors = res.downloadMirrors.ifEmpty { listOf(res.arm64DownloadUrl) },
                releasePageUrl = res.releasePageUrl,
            )
        } else emptyList()
        val effectiveCachedPath = _state.value.downloadedApkPath
        if (res.ok && res.isNewer && (effectiveApkMirrors.isNotEmpty() || !effectiveCachedPath.isNullOrBlank())) {
            persistUpdateMeta(res, effectiveCachedPath)
            val autoOn = app.settings.autoOtaUpdate.value
            val allowAutoOnCurrentNet = !meteredPauseNeeded() &&
                (!isSourceBuild || BuildConfig.SOL_CODEX_MOBILE || isUnmeteredNetwork())
            if (autoOn && effectiveCachedPath.isNullOrBlank() && effectiveApkMirrors.isNotEmpty() &&
                hasValidatedInternet() && allowAutoOnCurrentNet) {
                // Both Wi-Fi and cellular use the same signed release, checksum and resumable partial file.
                app.appScope.launch(Dispatchers.IO) {
                    val err = downloadApkInternal(
                        mirrors = effectiveApkMirrors,
                        version = res.latestVersion,
                        versionCode = res.latestVersionCode,
                        expectedSha256 = res.arm64Sha256,
                        launchInstaller = false,
                    )
                    if (err == null) {
                        handleBackgroundDownloadReady(res)
                    } else if (err != DOWNLOAD_IN_PROGRESS_SENTINEL && err != DOWNLOAD_IN_PROGRESS_INSTALL_MSG) {
                        postUpdateNotification(res, readyToInstall = false)
                    }
                }
            } else if (autoOn &&
                cachedApk != null &&
                silentShellExecutor != null &&
                isAllAutomationIdle()
            ) {
                app.appScope.launch(Dispatchers.IO) {
                    if (verifyDownloadedApk(cachedApk, res.arm64Sha256, res.latestVersionCode) == null &&
                        trySilentShellInstall(cachedApk)
                    ) {
                        _state.update { it.copy(statusText = "✓ 已在后台静默更新并刷新 Sol Next") }
                        return@launch
                    }
                    postUpdateNotification(res, readyToInstall = true)
                }
            } else {
                postUpdateNotification(res, readyToInstall = !effectiveCachedPath.isNullOrBlank())
            }
        }
        return res
    }

    private fun reportMobileInstall(error: String?) {
        if (!BuildConfig.SOL_CODEX_MOBILE) return
        val message = error ?: "请在系统安装器中确认更新"
        _state.update { it.copy(statusText = message, installMessage = message) }
    }

    suspend fun downloadAndInstallNow(context: Context, approved: MeteredOtaPlan? = null): String? {
        if (manualDistribution) return "此版本仅支持手动安装同包名、同签名的新版 APK"
        val info = _state.value.info ?: return "请先检查更新"
        if (!info.ok || !info.isNewer) return "当前无可用更新包"
        if (approved != null) {
            if (approved != _state.value.meteredPlan || approved.releaseSha != info.arm64Sha256)
                return "更新信息已变化，请重新确认"
            prefs.edit().remove(K_WAIT_UNMETERED).apply()
        }
        if (idleStaging.get()) return "正在准备系统安装，请稍候"
        if (updateUiEnabled) manualSha = info.arm64Sha256

        val existing = _state.value.downloadedApkPath?.let { File(it) }?.takeIf { it.exists() && it.length() >= MIN_APK_BYTES }
        if (existing != null) {
            val verifyErr = withContext(Dispatchers.IO) {
                verifyDownloadedApk(existing, info.arm64Sha256, info.latestVersionCode)
            }
            if (verifyErr == null) {
                if (silentShellExecutor != null) {
                    _state.update { it.copy(statusText = "正在通过后台安全通道静默更新 v${info.latestVersion}…") }
                    if (trySilentShellInstall(existing)) {
                        _state.update { it.copy(statusText = "✓ 已在后台静默更新并刷新 Sol Next") }
                        return null
                    }
                    _state.update { it.copy(statusText = "✓ v${info.latestVersion} 校验通过，正在调起系统安装器…") }
                }
                val migrationMsg = prepareSourceBuildMigrationIfNeeded(existing)
                val launchErr = migrationMsg ?: withContext(Dispatchers.Main) {
                    launchInstaller(context, existing, info.arm64Sha256)
                }
                if (BuildConfig.SOL_CODEX_MOBILE) reportMobileInstall(launchErr)
                else if (launchErr != null) {
                    _state.update {
                        it.copy(
                            statusText = launchErr,
                            installMessage = if (isSourceBuild) launchErr else it.installMessage,
                        )
                    }
                }
                return launchErr
            } else {
                existing.delete()
                _state.update { it.copy(downloadedApkPath = null) }
            }
        }
        val directMirrors = filterDirectApkMirrors(
            mirrors = info.downloadMirrors.ifEmpty { listOf(info.arm64DownloadUrl) },
            releasePageUrl = info.releasePageUrl,
        )
        if (directMirrors.isEmpty()) return "当前无可用的 APK 直接下载链接"
        if (BuildConfig.SOL_CODEX_MOBILE) {
            // Closing the sheet lets the transfer continue, but cancels its permission to open
            // the installer. Only the still-active foreground caller can perform that final step.
            val caller = currentCoroutineContext()
            val result = app.appScope.async(Dispatchers.IO) {
                val error = downloadApkInternal(
                    mirrors = directMirrors,
                    version = info.latestVersion,
                    versionCode = info.latestVersionCode,
                    expectedSha256 = info.arm64Sha256,
                    launchInstaller = false,
                    interactiveDownload = true,
                    approved = approved,
                )
                if (error == null && !caller.isActive) handleBackgroundDownloadReady(info)
                error
            }.await()
            if (result == METERED_PAUSED) return null
            if (result == DOWNLOAD_IN_PROGRESS_SENTINEL) return "更新包正在后台下载，完成后请点击安装"
            if (result != null) return result
            val path = _state.value.downloadedApkPath ?: return "未找到已校验的更新包"
            val readyFile = File(path)
            val migrationMsg = prepareSourceBuildMigrationIfNeeded(readyFile)
            if (migrationMsg != null) {
                reportMobileInstall(migrationMsg)
                return migrationMsg
            }
            return withContext(Dispatchers.Main) {
                launchInstaller(context, readyFile, info.arm64Sha256).also(::reportMobileInstall)
            }
        }
        return downloadApkInternal(
            mirrors = directMirrors,
            version = info.latestVersion,
            versionCode = info.latestVersionCode,
            expectedSha256 = info.arm64Sha256,
            launchInstaller = true,
            installContext = context,
            interactiveDownload = true,
        )
    }

    private suspend fun tryReconstruction(
        feed: String, offer: SolReleaseUpdater.UpdateInfo, part: File, automatic: Boolean,
        approved: MeteredOtaPlan?,
    ): Boolean {
        val job = currentCoroutineContext()
        val listener = object : SolPatchTransfer.Listener {
            var lastStage = ""
            var lastTime = 0L
            var lastBytes = 0L

            override fun cancelled(): Boolean = !job.isActive ||
                (automatic && !app.settings.autoOtaUpdate.value) ||
                _state.value.info?.arm64Sha256 != offer.arm64Sha256

            override fun progress(phase: String, bytes: Long, total: Long) {
                val now = android.os.SystemClock.elapsedRealtime()
                val elapsed = now - lastTime
                if (phase == lastStage && elapsed < 160 && bytes != total) return
                if (total > bytes && phase in listOf("下载补丁", "下载变化部分", "下载分块索引")) {
                    requireTransferPermission(MeteredOtaPlan(offer.arm64Sha256, total, patch = true), approved)
                }
                val speed = if (phase == lastStage && elapsed > 0)
                    (bytes - lastBytes).coerceAtLeast(0L) * 1000 / elapsed else 0L
                val pct = when {
                    phase == "校验更新" || phase == "合成安装包" -> 99
                    total <= 0L -> 0
                    else -> (bytes * 100 / total).toInt().coerceIn(0, 98)
                }
                lastStage = phase
                lastTime = now
                lastBytes = bytes
                _state.update { it.copy(
                    patchStage = phase, progressPct = pct, downloadedBytes = bytes, totalBytes = total,
                    freeSpaceBytes = app.cacheDir.usableSpace,
                    speedBytesPerSec = speed, activeStreams = 1, activeMirrorHost = "dl.solnext.app",
                    statusText = phase,
                ) }
            }
        }
        try {
            val built = SolPatchTransfer.fetchPinned(
                File(app.applicationInfo.sourceDir), resolveInstalledVersionCode(), File(app.cacheDir, "ota-patch"),
                listener, feed, offer.latestVersionCode, offer.arm64Sha256, offer.arm64SizeBytes, offer.arm64DownloadUrl,
            )
            if (listener.cancelled()) {
                built.delete()
                throw java.io.InterruptedIOException("已暂停更新")
            }
            // Atomically replace any partial full download only after validating the complete target.
            if (!built.renameTo(part)) {
                built.delete()
                throw java.io.IOException("无法保存合成结果")
            }
            return true
        } catch (e: java.io.IOException) {
            if (listener.cancelled() || !hasValidatedInternet()) throw e
            // A patch approval never covers a larger fallback. Check before probing the full APK.
            requireTransferPermission(MeteredOtaPlan(offer.arm64Sha256, offer.arm64SizeBytes, patch = false), approved)
            _state.update { it.copy(
                patchStage = null, progressPct = 0, downloadedBytes = 0L, totalBytes = offer.arm64SizeBytes,
                speedBytesPerSec = 0L, statusText = "补丁不可用，正在下载完整安装包",
            ) }
            return false
        }
    }

    private suspend fun downloadApkInternal(
        mirrors: List<String>,
        version: String,
        expectedSha256: String,
        launchInstaller: Boolean,
        installContext: Context = app,
        versionCode: Int = 0,
        interactiveDownload: Boolean = false,
        approved: MeteredOtaPlan? = null,
    ): String? = withContext(Dispatchers.IO) {
        val acquired = synchronized(downloadGuard) {
            if (BuildConfig.SOL_CODEX_MOBILE) {
                val current = _state.value
                val info = current.info
                if (!interactiveDownload && meteredPauseNeeded()) return@withContext METERED_PAUSED
                if (current.checking || !updateUiEnabled || info == null || !current.hasAvailableUpdate ||
                    info.arm64Sha256 != expectedSha256 || info.latestVersionCode != versionCode ||
                    info.latestVersion != version || mirrors != listOf(info.arm64DownloadUrl) ||
                    !MobileOtaPolicy.allowedApk(effectiveOtaPackage, info.arm64DownloadUrl)) {
                    return@withContext "更新信息已变化，请重新检查"
                }
            }
            downloadGuard.compareAndSet(false, true)
        }
        if (!acquired) {
            if (launchInstaller) {
                pendingInstallContextRef = java.lang.ref.WeakReference(installContext)
                pendingInstallOnComplete.set(true)
                _state.update { it.copy(statusText = DOWNLOAD_IN_PROGRESS_INSTALL_MSG) }
                return@withContext DOWNLOAD_IN_PROGRESS_INSTALL_MSG
            }
            return@withContext DOWNLOAD_IN_PROGRESS_SENTINEL
        }
        val releasePageUrl = _state.value.info?.releasePageUrl.orEmpty()
        val httpsMirrors = filterDirectApkMirrors(mirrors, releasePageUrl)
        if (httpsMirrors.isEmpty()) {
            pendingInstallOnComplete.set(false)
            pendingInstallContextRef = null
            downloadGuard.set(false)
            val msg = "更新链接无效或非 HTTPS 安装包直链，已拦截下载"
            _state.update { it.copy(statusText = "更新失败：$msg") }
            return@withContext msg
        }
        val targetApkName = apkFileName(version, versionCode)
        _state.update {
            it.copy(
                downloading = true,
                meteredPlan = null,
                waitingForUnmetered = false,
                freeSpaceBytes = app.cacheDir.usableSpace,
                installMessage = null,
                progressPct = 0,
                downloadedBytes = 0L,
                totalBytes = it.info?.arm64SizeBytes ?: 0L,
                speedBytesPerSec = 0L,
                activeStreams = 1,
                patchStage = null,
                statusText = "正在匹配最快下载通道 v$version…",
            )
        }
        var finishedCleanly = false
        var errMsg: String? = null
        try {
            val outDir = File(app.cacheDir, "ota").apply { mkdirs() }
            val canonicalOutDir = outDir.canonicalPath
            val partFile = File(outDir, "$targetApkName.part")
            val finalFile = File(outDir, targetApkName)
            require(
                partFile.canonicalPath.startsWith(canonicalOutDir + File.separator) &&
                    finalFile.canonicalPath.startsWith(canonicalOutDir + File.separator),
            ) { "非法的更新包路径" }

            val privateApiUrl = _state.value.info?.privateAssetApiUrl.orEmpty()
            val ghToken = if (BuildConfig.SOL_CODEX_MOBILE) "" else
                runCatching { app.githubHub.currentTokenForPrivateOta() }.getOrDefault("")
            val signedPrivateUrl = if (privateApiUrl.isNotBlank() && ghToken.isNotBlank()) {
                SolReleaseUpdater.resolvePrivateAssetSignedUrl(privateApiUrl, ghToken)
            } else null
            val effectiveMirrors = buildList {
                if (!signedPrivateUrl.isNullOrBlank() && isDirectApkDownloadUrl(signedPrivateUrl, releasePageUrl)) {
                    add(signedPrivateUrl)
                }
                addAll(httpsMirrors)
            }.distinct()

            val automaticMobile = BuildConfig.SOL_CODEX_MOBILE && !interactiveDownload
            val nonMobileAutoSource = !BuildConfig.SOL_CODEX_MOBILE && isSourceBuild && !interactiveDownload
            val fullPlan = MeteredOtaPlan(expectedSha256, _state.value.info?.arm64SizeBytes ?: 0L, patch = false)
            // Re-check the user preference on range requests, including after a Wi-Fi/cellular handoff.
            val transferClient = if (meteredGateEnabled || nonMobileAutoSource) {
                downloadClient.newBuilder().addNetworkInterceptor { chain ->
                    // OkHttp interceptors must throw IOException, never a coroutine cancellation.
                    if (meteredGateEnabled && fullPlan.requiresChoice(isUnmeteredNetwork(), _meteredAllowed.value, approved,
                            prefs.getString(K_WAIT_UNMETERED, null))) throw java.io.IOException("计费网络下载需要确认")
                    if (nonMobileAutoSource && !isUnmeteredNetwork()) {
                        throw java.io.IOException("计费网络已暂停自动下载，请切回 Wi-Fi 或手动点击下载")
                    }
                    if (automaticMobile && automaticMobileStreams() == 0) throw java.io.IOException("自动下载已暂停，请检查网络或自动更新设置")
                    chain.proceed(chain.request())
                }.build()
            } else downloadClient
            val adaptiveStreams = if (automaticMobile) automaticMobileStreams() else if (isUnmeteredNetwork()) 8 else 4
            if (adaptiveStreams == 0 || (nonMobileAutoSource && !isUnmeteredNetwork())) {
                errMsg = if (nonMobileAutoSource) "计费网络已暂停自动下载，请切回 Wi-Fi 或手动点击下载" else "自动下载已暂停，请检查网络或自动更新设置"
                return@withContext errMsg
            }
            val onDlProgress: (ai.sol.next.core.net.SolOtaDownloader.DownloadProgress) -> Unit = { p ->
                if (meteredGateEnabled && p.downloadedBytes < p.totalBytes) requireTransferPermission(fullPlan, approved)
                if (nonMobileAutoSource && !isUnmeteredNetwork()) {
                    throw java.io.IOException("计费网络已暂停自动下载，请切回 Wi-Fi 或手动点击下载")
                }
                val speedTxt = ai.sol.next.i18n.SolI18n.formatSpeed(p.speedBytesPerSec)
                val speedPart = if (speedTxt.isNotBlank()) " · $speedTxt" else ""
                _state.update {
                    it.copy(
                        progressPct = p.percent,
                        freeSpaceBytes = app.cacheDir.usableSpace,
                        downloadedBytes = p.downloadedBytes,
                        totalBytes = p.totalBytes,
                        speedBytesPerSec = p.speedBytesPerSec,
                        activeStreams = p.activeStreams,
                        activeMirrorHost = p.activeMirrorHost,
                        statusText = "正在高速下载 v$version · ${p.percent}%$speedPart",
                    )
                }
            }
            // A verified reconstruction joins the exact same package/ABI/signer checks as a full APK.
            val offer = _state.value.info
            val feed = patchFeed
            val patched = if (BuildConfig.SOL_CODEX_MOBILE && mobileChannelAvailable && !isSourceBuild &&
                offer != null && feed != null && approved?.patch != false && app.packageName == "ai.sol.next" &&
                offer.latestVersionCode == versionCode && offer.arm64Sha256 == expectedSha256
            ) tryReconstruction(feed, offer, partFile, automaticMobile, approved) else false
            if (!patched) {
                if (meteredGateEnabled) requireTransferPermission(fullPlan, approved)
                var dlRes = ai.sol.next.core.net.SolOtaDownloader.downloadAccelerated(
                    mirrors = effectiveMirrors,
                    partFile = partFile,
                    client = transferClient,
                    minBytes = MIN_APK_BYTES,
                    maxStreams = adaptiveStreams,
                    allowLocalhostForTest = false,
                    expectedSha256 = expectedSha256,
                    resumeExisting = true,
                    onProgress = onDlProgress,
                )
                if (!dlRes.ok && meteredGateEnabled) requireTransferPermission(fullPlan, approved)
                // Automatic 1-shot exponential-backoff Range resume retry for brief Wi-Fi ↔ 5G drops!
                if (!dlRes.ok && (!automaticMobile || automaticMobileStreams() > 0) &&
                    (!nonMobileAutoSource || isUnmeteredNetwork()) &&
                    hasValidatedInternet() && !(dlRes.error.orEmpty().contains("SHA-256") || dlRes.error.orEmpty().contains("HTTPS"))) {
                    _state.update { it.copy(statusText = "网络波动，正在断点续传重试 v$version…") }
                    delay(2_500L)
                    dlRes = ai.sol.next.core.net.SolOtaDownloader.downloadAccelerated(
                        mirrors = effectiveMirrors,
                        partFile = partFile,
                        client = transferClient,
                        minBytes = MIN_APK_BYTES,
                        maxStreams = if (isUnmeteredNetwork()) 6 else 4,
                        allowLocalhostForTest = false,
                        expectedSha256 = expectedSha256,
                        resumeExisting = true,
                        onProgress = onDlProgress,
                    )
                }
                if (!dlRes.ok) {
                    // Preserve valid partial `.part` on transient network drops so next network callback resumes from byte N!
                    if (dlRes.error.orEmpty().contains("SHA-256") || dlRes.error.orEmpty().contains("416")) {
                        runCatching { if (partFile.exists()) partFile.delete() }
                    }
                    errMsg = dlRes.error ?: "下载失败"
                    return@withContext errMsg
                }
            }
            if (partFile.length() < MIN_APK_BYTES ||
                (BuildConfig.SOL_CODEX_MOBILE && partFile.length() != _state.value.info?.arm64SizeBytes)) {
                partFile.delete()
                errMsg = "更新包体积异常，已取消安装"
                return@withContext errMsg
            }
            _state.update { it.copy(patchStage = "校验更新", speedBytesPerSec = 0L,
                progressPct = 99, freeSpaceBytes = app.cacheDir.usableSpace, statusText = "校验更新") }
            val verifyErr = verifyDownloadedApk(partFile, expectedSha256, versionCode)
            if (verifyErr != null) {
                partFile.delete()
                errMsg = verifyErr
                return@withContext errMsg
            }
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            pruneStaleCachedApks(keepFileName = finalFile.name, preserveActiveParts = false)
            _state.value.info?.let { persistUpdateMeta(it, finalFile.absolutePath) }
            finishedCleanly = true
            _state.update {
                it.copy(
                    downloading = false,
                    progressPct = 100,
                    speedBytesPerSec = 0L,
                    downloadedApkPath = finalFile.absolutePath,
                    statusText = "✓ v$version 校验通过，准备安装",
                )
            }
            val deferredInstall = pendingInstallOnComplete.getAndSet(false)
            val deferredCtx = pendingInstallContextRef?.get()
            pendingInstallContextRef = null
            val shouldInstall = launchInstaller || deferredInstall
            val targetInstallCtx = if (launchInstaller) installContext else (deferredCtx ?: app)
            if (shouldInstall) {
                lastInteractiveInstallAtMs = android.os.SystemClock.elapsedRealtime()
                if (silentShellExecutor != null) {
                    _state.update { it.copy(statusText = "正在通过后台安全通道静默更新 v$version…") }
                    if (trySilentShellInstall(finalFile)) {
                        _state.update { it.copy(statusText = "✓ 已在后台静默更新并刷新 Sol Next") }
                        return@withContext null
                    }
                    _state.update { it.copy(statusText = "✓ v$version 校验通过，正在调起系统安装器…") }
                }
                val migrationMsg = prepareSourceBuildMigrationIfNeeded(finalFile)
                val installErr = migrationMsg ?: withContext(Dispatchers.Main) {
                    launchInstaller(targetInstallCtx, finalFile, expectedSha256)
                }
                if (installErr != null) {
                    errMsg = installErr
                }
                installErr
            } else {
                null
            }
        } catch (pause: MeteredPause) {
            _state.update { it.copy(
                meteredPlan = pause.plan, totalBytes = pause.plan.bytes,
                waitingForUnmetered = prefs.getString(K_WAIT_UNMETERED, null) == pause.plan.releaseSha,
                statusText = "正在使用计费网络，等待确认下载",
            ) }
            METERED_PAUSED
        } catch (t: Throwable) {
            Log.w(TAG, "OTA download failed: ${t.message}")
            errMsg = t.message ?: "下载失败"
            errMsg
        } finally {
            if (!finishedCleanly) {
                pendingInstallOnComplete.set(false)
                pendingInstallContextRef = null
            }
            downloadGuard.set(false)
            // Guaranteed unlock even on early returns or cancellation (prevents permanent downloading deadlock!)
            if (!finishedCleanly) {
                _state.update {
                    it.copy(
                        downloading = false,
                        speedBytesPerSec = 0L,
                        statusText = if (errMsg != null) "更新失败：$errMsg" else it.statusText,
                    )
                }
            } else if (errMsg != null) {
                _state.update {
                    it.copy(
                        downloading = false,
                        speedBytesPerSec = 0L,
                        statusText = errMsg,
                        installMessage = if (isSourceBuild) errMsg else it.installMessage,
                    )
                }
            }
        }
    }

    /**
     * Attempts silent verified self-OTA installation through the connected uid=2000 shell service.
     * Precondition: [apkFile] has ALREADY passed [verifyDownloadedApk] (packageName, monotonic
     * versionCode, SHA-256, and signing certificate continuity).
     */
    private suspend fun trySilentShellInstall(apkFile: File): Boolean = withContext(Dispatchers.IO) {
        if (BuildConfig.SOL_CODEX_MOBILE || isSourceBuild) return@withContext false
        val exec = silentShellExecutor ?: return@withContext false
        if (!apkFile.isFile || apkFile.length() < MIN_APK_BYTES) return@withContext false
        val extOtaDir = app.getExternalFilesDir("ota") ?: return@withContext false
        if (!extOtaDir.exists() && !extOtaDir.mkdirs()) return@withContext false
        val staged = File(extOtaDir, STAGED_SELF_OTA_FILENAME)
        try {
            val sha = sha256Hex(apkFile)
            if (sha.length != 64) return@withContext false
            FileInputStream(apkFile).use { input ->
                FileOutputStream(staged).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
            val cmd = "${SolBgShellService.INTERNAL_SELF_OTA_INSTALL_CMD_PREFIX}$sha:${staged.absolutePath}"
            val resp = runCatching { exec(cmd) }.getOrNull().orEmpty().trim()
            val ok = resp.startsWith("OK:")
            if (!ok) {
                Log.w(TAG, "Silent shell OTA install declined/failed: ${resp.ifBlank { "<empty>" }}")
            }
            ok
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Silent shell OTA install error: ${t.message}")
            false
        } finally {
            runCatching { if (staged.exists()) staged.delete() }
        }
    }

    /**
     * Verifies integrity, package identity, monotonic versionCode, and signing certificate continuity
     * before Android's package installer is ever invoked. Returns `null` when valid, or a Chinese reason.
     */
    internal fun verifyDownloadedApk(
        apkFile: File,
        expectedSha256: String = "",
        expectedMinVersionCode: Int = 0,
    ): String? {
        if (!apkFile.isFile || apkFile.length() < MIN_APK_BYTES) {
            return "更新包文件损坏或体积异常"
        }
        val cleanExpected = expectedSha256.trim().lowercase()
        if (!SHA256_HEX_REGEX.matches(cleanExpected)) {
            return "更新包缺少有效 SHA-256 校验摘要，已拒绝安装"
        }
        val actual = runCatching { sha256Hex(apkFile) }.getOrNull().orEmpty()
        if (!actual.equals(cleanExpected, ignoreCase = true)) {
            return "更新包 SHA-256 校验不匹配，已拒绝安装"
        }
        val pm = app.packageManager
        @Suppress("DEPRECATION")
        val archiveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull() ?: return "无法解析更新包签名信息，已拒绝安装"

        if (isSourceBuild) {
            val flags = archiveInfo.applicationInfo?.flags ?: return "无法读取安装包属性"
            val debuggable = (flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val activeCerts = extractSigningDigests(archiveInfo.signingInfo, forceContents = true)
            val historyCerts = extractSigningDigests(archiveInfo.signingInfo, forceHistory = true)
            val officialSlot = inspectOfficialSlot()
            val valid = SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                archivePackageName = archiveInfo.packageName,
                archiveVersionCode = archiveInfo.longVersionCode,
                expectedVersionCode = expectedMinVersionCode,
                installedOfficialVersionCode = officialSlot.installedOfficialVersionCode,
                archiveDebuggable = debuggable,
                sdkInt = Build.VERSION.SDK_INT,
                archiveApkContentsSigners = activeCerts,
                archiveHistorySigners = historyCerts,
            )
            return if (valid) null else "官方安装包证书、包名或版本号校验失败，已拒绝安装"
        }

        if (archiveInfo.packageName != app.packageName) {
            return "更新包包名不匹配（${archiveInfo.packageName}），已拒绝安装"
        }
        val installedInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    app.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull() ?: return "无法读取当前应用签名信息"

        if (archiveInfo.longVersionCode < installedInfo.longVersionCode) {
            return "更新包版本号低于当前版本，已阻止降级安装"
        }
        if (expectedMinVersionCode > 0 && archiveInfo.longVersionCode < expectedMinVersionCode.toLong()) {
            return "更新包构建号低于目标版本，需重新下载最新构建"
        }
        val installedCerts = extractSigningDigests(installedInfo.signingInfo)
        val archiveCerts = extractSigningDigests(archiveInfo.signingInfo)
        if (BuildConfig.SOL_CODEX_MOBILE) {
            val flags = archiveInfo.applicationInfo?.flags ?: return "无法读取安装包属性"
            val valid = MobileOtaPolicy.matchesRelease(
                installedInfo.longVersionCode, archiveInfo.longVersionCode, expectedMinVersionCode,
                (flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                installedCerts, archiveCerts,
            )
            return if (mobileChannelAvailable && valid) null else "安装包签名、构建号或发布渠道不匹配，已拒绝安装"
        }
        val hasMultiple = installedInfo.signingInfo?.hasMultipleSigners() == true ||
            archiveInfo.signingInfo?.hasMultipleSigners() == true
        val certsMatch = if (hasMultiple) {
            installedCerts.isNotEmpty() && installedCerts == archiveCerts
        } else {
            installedCerts.isNotEmpty() && archiveCerts.isNotEmpty() && installedCerts.intersect(archiveCerts).isNotEmpty()
        }
        if (!certsMatch) {
            return "更新包签名证书与当前应用不一致，已拒绝安装"
        }
        return null
    }

    private fun readPackageSigningDigests(pkgName: String, useHistory: Boolean): Set<String> {
        val pm = app.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    pkgName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull() ?: return emptySet()
        return extractSigningDigests(info.signingInfo, forceHistory = useHistory)
    }

    private fun extractSigningDigests(
        signingInfo: SigningInfo?,
        forceContents: Boolean = false,
        forceHistory: Boolean = false,
    ): Set<String> {
        if (signingInfo == null) return emptySet()
        val sigs = when {
            forceContents -> signingInfo.apkContentsSigners
            forceHistory -> if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners
            }
            BuildConfig.SOL_CODEX_MOBILE || signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
            else -> signingInfo.signingCertificateHistory
        } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private val exportLock = Any()

    private fun resolvePublishedDownloadDisplayName(uri: android.net.Uri): String? {
        val resolver = app.contentResolver
        return runCatching {
            resolver.query(
                uri,
                arrayOf(
                    android.provider.MediaStore.Downloads.DISPLAY_NAME,
                    android.provider.OpenableColumns.DISPLAY_NAME,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                        ?: cursor.getString(1)?.takeIf { it.isNotBlank() }
                } else null
            }
        }.getOrNull()
    }

    /**
     * Transactionally exports a verified official APK into `Download/codex-go/` via MediaStore.
     * Persists the published URI & actual display name across process restarts so retries are
     * idempotent and never report an unverified filename.
     */
    private fun exportVerifiedApkToPublicDownloads(apkFile: File, displayName: String, expectedSha256: String): String? = synchronized(exportLock) {
        val resolver = app.contentResolver
        val relPath = "${android.os.Environment.DIRECTORY_DOWNLOADS}/codex-go/"
        val key = "${expectedSha256.lowercase()}:${apkFile.length()}:$displayName"
        val prevKey = prefs.getString("source_export_key", null)
        val prevUri = prefs.getString("source_export_uri", null)?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        val prevName = prefs.getString("source_export_name", null)
        if (prevKey == key && prevUri != null && !prevName.isNullOrBlank()) {
            val stillValid = runCatching {
                val lenOk = resolver.openAssetFileDescriptor(prevUri, "r")?.use { it.length == apkFile.length() } == true
                if (!lenOk) return@runCatching false
                val digest = resolver.openInputStream(prevUri)?.use { inp ->
                    val md = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                    md.digest().joinToString("") { "%02x".format(it) }
                }
                digest.equals(expectedSha256, ignoreCase = true)
            }.getOrDefault(false)
            if (stillValid) {
                return@synchronized resolvePublishedDownloadDisplayName(prevUri) ?: prevName
            }
        }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return@synchronized null
        return@synchronized try {
            var copied = 0L
            resolver.openOutputStream(uri, "w")?.use { out ->
                FileInputStream(apkFile).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        copied += n
                    }
                    out.flush()
                }
            } ?: throw java.io.IOException("openOutputStream returned null")
            if (copied != apkFile.length()) throw java.io.IOException("short copy $copied != ${apkFile.length()}")
            val commit = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
            }
            if (resolver.update(uri, commit, null, null) <= 0) {
                throw java.io.IOException("MediaStore commit failed")
            }
            val actualName = resolvePublishedDownloadDisplayName(uri)
                ?: throw java.io.IOException("Unable to verify exported MediaStore display name")
            if (prevUri != null && prevUri != uri) {
                runCatching { resolver.delete(prevUri, null, null) }
            }
            prefs.edit()
                .putString("source_export_key", key)
                .putString("source_export_uri", uri.toString())
                .putString("source_export_name", actualName)
                .apply()
            actualName
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to export official APK to Downloads: ${t.message}")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private enum class WorkspaceBackupStatus { EMPTY, EXPORTED, TOO_LARGE, FAILED }
    private data class WorkspaceBackupResult(val status: WorkspaceBackupStatus, val displayName: String? = null)

    /**
     * Archives user-created non-secret files under the actual workspace (`files/sol_workbench`,
     * plus legacy `files/workspace` if present) into `Download/codex-go/` so uninstalling a
     * self-signed source build preserves local coding workspaces while intentionally excluding
     * sensitive credential/key files from shared storage. Never silently truncates oversized workspaces.
     */
    private fun exportRedactedWorkspaceBackupToDownloads(versionTag: String): WorkspaceBackupResult = synchronized(exportLock) {
        val candidateRoots = listOf(
            "sol_workbench" to File(app.filesDir, "sol_workbench"),
            "workspace" to File(app.filesDir, "workspace"),
        ).filter { (_, dir) -> dir.isDirectory }
        if (candidateRoots.isEmpty()) return@synchronized WorkspaceBackupResult(WorkspaceBackupStatus.EMPTY)
        val secretFilePatterns = listOf(".env", "auth.json", "secrets", "credentials", "id_rsa", "id_ed25519")
        val secretExts = setOf("key", "pem", "p12", "pfx", "jks", "keystore")
        fun isSensitivePath(rel: String, name: String): Boolean {
            val lowerRel = rel.lowercase()
            val lowerName = name.lowercase()
            if (secretFilePatterns.any { lowerName == it || lowerName.startsWith("$it.") || lowerRel.contains("/.git/config") }) return true
            val ext = lowerName.substringAfterLast('.', "")
            if (ext in secretExts) return true
            return lowerName.contains("token") || lowerName.contains("secret") || lowerName.contains("apikey")
        }
        val files = ArrayList<Pair<File, String>>()
        var totalBytes = 0L
        var exceededLimit = false
        val maxBackupBytes = 200L * 1024L * 1024L
        fun scan(canonicalRoot: File, dir: File, prefix: String) {
            if (exceededLimit) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                val canon = runCatching { child.canonicalFile }.getOrNull() ?: continue
                if (!canon.path.startsWith(canonicalRoot.path + File.separator)) continue // skip symlinks outside workspace
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (child.name == ".uploads" || child.name == "node_modules" || child.name == ".gradle" || child.name == ".cache") continue
                    scan(canonicalRoot, child, rel)
                } else if (child.isFile && !isSensitivePath(rel, child.name)) {
                    totalBytes += child.length()
                    if (totalBytes > maxBackupBytes) {
                        exceededLimit = true
                        return
                    }
                    files.add(child to rel)
                }
            }
        }
        for ((rootLabel, dir) in candidateRoots) {
            val canonicalRoot = runCatching { dir.canonicalFile }.getOrNull() ?: continue
            scan(canonicalRoot, dir, rootLabel)
            if (exceededLimit) break
        }
        if (exceededLimit) return@synchronized WorkspaceBackupResult(WorkspaceBackupStatus.TOO_LARGE)
        if (files.isEmpty()) return@synchronized WorkspaceBackupResult(WorkspaceBackupStatus.EMPTY)

        val resolver = app.contentResolver
        val relPath = "${android.os.Environment.DIRECTORY_DOWNLOADS}/codex-go/"
        val safeVer = SolReleaseUpdater.sanitizeVersionForFilename(versionTag.ifBlank { "latest" })
        val backupName = "codex-go-workspace-backup-$safeVer-${System.currentTimeMillis() / 1000L}.zip"
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, backupName)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return@synchronized WorkspaceBackupResult(WorkspaceBackupStatus.FAILED)
        return@synchronized try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out)).use { zos ->
                    val buf = ByteArray(32 * 1024)
                    for ((file, rel) in files) {
                        zos.putNextEntry(java.util.zip.ZipEntry(rel))
                        FileInputStream(file).use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                zos.write(buf, 0, n)
                            }
                        }
                        zos.closeEntry()
                    }
                }
            } ?: throw java.io.IOException("openOutputStream returned null")
            val commit = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
            }
            if (resolver.update(uri, commit, null, null) <= 0) throw java.io.IOException("commit failed")
            val actualBackupName = resolvePublishedDownloadDisplayName(uri) ?: backupName
            WorkspaceBackupResult(WorkspaceBackupStatus.EXPORTED, actualBackupName)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to export workspace backup: ${t.message}")
            runCatching { resolver.delete(uri, null, null) }
            WorkspaceBackupResult(WorkspaceBackupStatus.FAILED)
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Runs on [Dispatchers.IO] before entering [launchInstaller] so PackageManager signing queries,
     * workspace archival, and MediaStore APK exports (~150+ MB copy) never block the Android UI thread.
     */
    private suspend fun prepareSourceBuildMigrationIfNeeded(apkFile: File): String? {
        if (!isSourceBuild) return null
        return withContext(Dispatchers.IO) {
            val ownSigners = readPackageSigningDigests(app.packageName, useHistory = true)
            val ownConflict = SourceBuildUpgradePolicy.requiresUninstallBeforeOfficialInstall(
                app.packageName, ownSigners,
            )
            val slotConflict = inspectOfficialSlot().hasForeignSignedOfficialSlot
            if (!ownConflict && !slotConflict) return@withContext null
            val info = _state.value.info
            val exportName = SourceBuildUpgradePolicy.exportDisplayNameForOfficialApk(
                latestVersion = info?.latestVersion.orEmpty(),
                latestVersionCode = info?.latestVersionCode ?: 0,
                selectedAbi = info?.selectedAbi.orEmpty(),
            )
            val expectedSha = info?.arm64Sha256.orEmpty().ifBlank { sha256Hex(apkFile) }
            val actualName = exportVerifiedApkToPublicDownloads(apkFile, exportName, expectedSha)
            val targetPkgLabel = SourceBuildUpgradePolicy.OFFICIAL_PUBLIC_PACKAGE
            if (actualName == null) {
                return@withContext "当前设备上存在非官方签名的 $targetPkgLabel，且导出官方安装包到「下载/codex-go/」失败，请勿直接卸载！请先检查存储权限与剩余空间后重试，或先前往 https://dl.solnext.app/fast/ 下载并保存官方安装包、备份重要数据后再手动切换。"
            }
            if (ownConflict) {
                val backup = exportRedactedWorkspaceBackupToDownloads(info?.latestVersion.orEmpty())
                when (backup.status) {
                    WorkspaceBackupStatus.TOO_LARGE ->
                        "已将官方安装包导出到「下载/codex-go/$actualName」，但本地工作区（sol_workbench）体积超过 200 MB，未自动打包，请勿直接卸载！请先手动导出/备份全部工作区文件、对话记录与 API Key 后再卸载切换。"
                    WorkspaceBackupStatus.FAILED ->
                        "已将官方安装包导出到「下载/codex-go/$actualName」，但自动备份本地工作区失败，请勿直接卸载！请先手动备份工作区文件、对话记录与 API Key 后再卸载切换。"
                    WorkspaceBackupStatus.EXPORTED ->
                        "当前为非官方签名的 $targetPkgLabel，已将官方安装包保存到「下载/codex-go/$actualName」，并将本地工作区文件安全归档到「下载/codex-go/${backup.displayName}」（已自动排除密钥文件）。⚠️ 卸载旧版会清空应用私有配置与登录态，请确认已记下 API Key，再卸载旧版、从文件管理器安装该官方包并按需解压恢复工作区。"
                    WorkspaceBackupStatus.EMPTY ->
                        "当前为非官方签名的 $targetPkgLabel，已将官方安装包保存到「下载/codex-go/$actualName」（本地工作区暂无待备份文件）。⚠️ 卸载旧版会清空应用私有配置与对话记录，请确认已记录重要信息与 API Key 后，再卸载旧版并从文件管理器安装该官方包。"
                }
            } else {
                "当前设备上另存在非官方签名的 $targetPkgLabel，无法直接覆盖安装官方正式版。已将校验通过的官方安装包保存到「下载/codex-go/$actualName」。⚠️ 卸载旧版 $targetPkgLabel 会清空其应用私有数据，请先确认已备份其内部数据，再卸载该冲突包并从文件管理器安装官方包。"
            }
        }
    }

    private fun launchInstaller(context: Context, apkFile: File, approvedSha: String = ""): String? {
        val isActivityCtx = context is android.app.Activity
        if (BuildConfig.SOL_CODEX_MOBILE) {
            val current = _state.value
            if (!updateUiEnabled || approvedSha.isBlank() || current.info?.arm64Sha256 != approvedSha ||
                current.downloadedApkPath != apkFile.absolutePath) return "更新信息已变化，请重新确认"
            if (context !is androidx.activity.ComponentActivity || context.isFinishing || context.isDestroyed ||
                !context.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                return "安装包已准备好，请返回应用确认安装"
            }
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            if (BuildConfig.SOL_CODEX_MOBILE) pendingMobileInstallSha = approvedSha
            else pendingAutoInstallAfterPermission = true
            runCatching {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}"),
                ).apply {
                    if (!isActivityCtx) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(permIntent)
            }.onFailure {
                pendingMobileInstallSha = null
                pendingAutoInstallAfterPermission = false
                return "无法打开安装权限设置，请在系统设置中手动允许安装"
            }
            return "请先开启「允许安装未知应用」，返回后在系统安装器中确认"
        }
        pendingMobileInstallSha = null
        pendingAutoInstallAfterPermission = false
        return runCatching {
            val uri: Uri = FileProvider.getUriForFile(app, "${app.packageName}.updatefiles", apkFile)
            @Suppress("DEPRECATION")
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = android.content.ClipData.newRawUri("apk", uri)
                if (!BuildConfig.SOL_CODEX_MOBILE) putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_RETURN_RESULT, false)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (!isActivityCtx) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            null
        }.getOrElse { it.message ?: "无法调起系统安装器" }
    }

    private fun existingApkFile(version: String, versionCode: Int = 0): File? {
        val outDir = File(app.cacheDir, "ota")
        val canonicalDir = runCatching { outDir.canonicalPath }.getOrNull() ?: return null
        fun resolveInside(name: String): File? {
            val f = File(outDir, name)
            val inside = runCatching { f.canonicalPath.startsWith(canonicalDir + File.separator) }.getOrDefault(false)
            return if (inside && f.exists()) f else null
        }
        resolveInside(apkFileName(version, versionCode))?.let { return it }
        if (versionCode > 0) {
            val safeVersion = SolReleaseUpdater.sanitizeVersionForFilename(version)
            resolveInside("sol-next-$safeVersion.apk")?.let { return it }
        }
        return null
    }

    /**
     * Automatically deletes older cached OTA APKs & stale `.part` files to keep device storage lean,
     * while preserving [keepFileName], any active download, and any valid resumable [keepPartFileName].
     */
    private fun pruneStaleCachedApks(
        keepFileName: String? = null,
        keepPartFileName: String? = null,
        preserveActiveParts: Boolean = true,
    ) {
        runCatching {
            val outDir = File(app.cacheDir, "ota")
            if (outDir.isDirectory) {
                val files = outDir.listFiles().orEmpty()
                for (f in files) {
                    if (keepFileName != null && f.name == keepFileName) continue
                    if (f.name.endsWith(".apk.part")) {
                        if (preserveActiveParts && downloadGuard.get()) continue
                        if (keepPartFileName != null && f.name == keepPartFileName && f.length() > 0L) continue
                        f.delete()
                    } else if (f.name.endsWith(".apk")) {
                        f.delete()
                    }
                }
            }
            // Clean up any leftover staged self-OTA APK left behind if an earlier silent upgrade restarted the process.
            val extOtaDir = app.getExternalFilesDir("ota")
            if (extOtaDir != null && extOtaDir.isDirectory) {
                val leftover = File(extOtaDir, STAGED_SELF_OTA_FILENAME)
                if (leftover.exists()) leftover.delete()
            }
        }
    }

    private fun isUnmeteredNetwork(): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    private fun hasValidatedInternet(): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun postUpdateNotification(info: SolReleaseUpdater.UpdateInfo, readyToInstall: Boolean) {
        val notifyKey = "${releaseKey(info.latestVersion, info.latestVersionCode)}:${if (readyToInstall) "ready" else "avail"}"
        if (prefs.getString(K_LAST_NOTIFIED, "") == notifyKey) return

        // Check notification permission & enabled state BEFORE posting and BEFORE persisting K_LAST_NOTIFIED
        // so denied/blocked notifications will properly fire once the user grants permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nmCompat = NotificationManagerCompat.from(app)
        if (!nmCompat.areNotificationsEnabled()) return
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        if (nm.getNotificationChannel(OTA_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return

        val posted = runCatching {
            if (nm.getNotificationChannel(OTA_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    OTA_CHANNEL_ID,
                    "${ai.sol.next.clientDisplayName} 版本更新提醒",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "发现 ${ai.sol.next.clientDisplayName} 新版本或自动下载完成后推送升级通知"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(app, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(SolCanvasActivity.EXTRA_OPEN_OTA_POPUP, true)
                putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
            }
            val pi = PendingIntent.getActivity(
                app,
                OTA_NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notes = info.releaseNotes.ifBlank { info.summary }
            val versionLabel = if (BuildConfig.SOL_CODEX_MOBILE && info.latestVersionCode > 0)
                "v${info.latestVersion} · Build ${info.latestVersionCode}" else "v${info.latestVersion}"
            val title = if (readyToInstall) {
                "${ai.sol.next.clientDisplayName} $versionLabel 已下载就绪"
            } else {
                "发现 ${ai.sol.next.clientDisplayName} 新版本 $versionLabel"
            }
            val body = if (readyToInstall) {
                "点击打开 ${ai.sol.next.clientDisplayName} 立即安装\n$notes".trim()
            } else {
                notes.ifBlank { "点击打开 ${ai.sol.next.clientDisplayName} 查看版本说明并升级到 v${info.latestVersion}" }
            }
            val notif = Notification.Builder(app, OTA_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle(title)
                .setContentText(body.lineSequence().firstOrNull().orEmpty().take(120))
                .setStyle(Notification.BigTextStyle().bigText(body.take(500)))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nmCompat.notify(OTA_NOTIF_ID, notif)
        }.isSuccess

        if (posted) {
            prefs.edit().putString(K_LAST_NOTIFIED, notifyKey).apply()
        }
    }

    companion object {
        private const val TAG = "SolOtaManager"
        private const val PREFS_NAME = "sol_next_ota_prefs"
        private const val K_METERED_ALLOWED = "allow_large_metered_updates"
        private const val K_WAIT_UNMETERED = "wait_unmetered_release_sha"
        private const val METERED_PAUSED = "METERED_PAUSED"
        private const val K_LAST_NOTIFIED = "last_notified_key"
        private const val K_CACHED_VER = "cached_update_ver"
        private const val K_CACHED_VC = "cached_update_vc"
        private const val K_CACHED_URL = "cached_update_url"
        private const val K_CACHED_SHA = "cached_update_sha"
        private const val K_CACHED_NOTES = "cached_update_notes"
        private const val K_CACHED_ABI = "cached_update_abi"
        private const val K_CACHED_PATH = "cached_update_path"
        private const val OTA_CHANNEL_ID = "sol_next_ota_updates"
        private const val OTA_NOTIF_ID = 9201
        private const val MIN_APK_BYTES = 1_000_000L
        private const val CHECK_INTERVAL_MS = 30L * 60L * 1_000L
        private const val NETWORK_RESUME_DEBOUNCE_MS = 12_000L
        internal const val RESUME_CHECK_COOLDOWN_MS = 10L * 60L * 1_000L
        private const val STAGED_SELF_OTA_FILENAME = "sol-next-self-ota.apk"
        private const val DOWNLOAD_IN_PROGRESS_SENTINEL = "DOWNLOAD_IN_PROGRESS"
        private const val DOWNLOAD_IN_PROGRESS_INSTALL_MSG = "更新包正在后台高速下载中，完成后将自动调起安装…"
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        internal fun isDirectApkDownloadUrl(url: String, releasePageUrl: String = ""): Boolean {
            val clean = url.trim()
            if (!clean.startsWith("https://", ignoreCase = true)) return false
            val normalizedReleasePage = releasePageUrl.trim().trimEnd('/')
            if (normalizedReleasePage.isNotEmpty() && clean.trimEnd('/').equals(normalizedReleasePage, ignoreCase = true)) {
                return false
            }
            val lowerPath = clean.substringBefore('?').substringBefore('#').lowercase()
            if (lowerPath.endsWith("/releases/latest") ||
                lowerPath.endsWith("/releases") ||
                lowerPath.contains("/releases/tag/") ||
                lowerPath.endsWith(".html") ||
                lowerPath.endsWith(".htm")
            ) {
                return false
            }
            return true
        }

        internal fun filterDirectApkMirrors(mirrors: List<String>, releasePageUrl: String = ""): List<String> =
            mirrors.map { it.trim() }
                .filter { isDirectApkDownloadUrl(it, releasePageUrl) }
                .distinct()

        internal fun resolveInstalledVersionCode(
            packageVersionProvider: () -> Long?,
            buildConfigVersionCode: Int = BuildConfig.VERSION_CODE,
        ): Int {
            val runtimeCode = runCatching { packageVersionProvider() }.getOrNull()
            return runtimeCode
                ?.takeIf { it > 0L }
                ?.coerceAtMost(Int.MAX_VALUE.toLong())
                ?.toInt()
                ?: buildConfigVersionCode
        }

        internal fun releaseKey(version: String, versionCode: Int): String =
            if (versionCode > 0) "$version#$versionCode" else version

        internal fun apkFileName(version: String, versionCode: Int): String {
            val safeVersion = SolReleaseUpdater.sanitizeVersionForFilename(version)
            return "sol-next-${safeVersion}${if (versionCode > 0) "-b$versionCode" else ""}.apk"
        }
    }
}
