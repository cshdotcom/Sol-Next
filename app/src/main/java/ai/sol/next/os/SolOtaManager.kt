/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Autonomous Background OTA Upgrade & Push Notification Manager for Sol Next.
 *
 * Security-hardened lifecycle:
 *  1. Checks Sol's unified OTA channel (VPS mirror -> GitHub Releases fallback) over HTTPS.
 *  2. Sanitizes remote version strings so cache paths can never escape `cacheDir/ota`.
 *  3. Verifies EVERY downloaded APK before offering installation:
 *     - File size sanity + optional SHA-256 digest match from release metadata
 *     - Exact `packageName == app.packageName`
 *     - Monotonic `longVersionCode >= currentVersionCode` (prevents downgrade attacks)
 *     - Exact signing certificate match against the installed app (`GET_SIGNING_CERTIFICATES`)
 *  4. Uses the manifest-declared FileProvider authority (`${app.packageName}.updatefiles`),
 *     guards `canRequestPackageInstalls()`, and guarantees `downloading = false` in `finally`.
 */
class SolOtaManager(private val app: SolNextApp) {
    // The isolated Sol Next test package has no compatible automatic update feed.
    private val manualDistribution = BuildConfig.APPLICATION_ID == "ai.sol.next.coretest"

    data class OtaState(
        val checking: Boolean = false,
        val downloading: Boolean = false,
        val progressPct: Int = 0,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val speedBytesPerSec: Long = 0L,
        val activeStreams: Int = 1,
        val activeMirrorHost: String = "",
        val info: SolReleaseUpdater.UpdateInfo? = null,
        val downloadedApkPath: String? = null,
        val bannerDismissedVersion: String? = null,
        val popupDismissedVersion: String? = null,
        val statusText: String? = null,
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

    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(OtaState())
    val state: StateFlow<OtaState> = _state.asStateFlow()

    private val downloadClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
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
            val isNewer = SolReleaseUpdater.isReleaseNewer(
                latestVersion = ver,
                currentVersion = BuildConfig.VERSION_NAME,
                latestVersionCode = vc,
                currentVersionCode = BuildConfig.VERSION_CODE,
            )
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
                triggerNetworkAutoResume()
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

    private fun triggerNetworkAutoResume() {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastNetworkCallbackTriggerMs < NETWORK_RESUME_DEBOUNCE_MS) return
        val st = _state.value
        val needsResumeDownload = app.settings.autoOtaUpdate.value &&
            st.hasAvailableUpdate &&
            st.downloadedApkPath.isNullOrBlank() &&
            !st.downloading &&
            !downloadGuard.get()
        val needsFreshCheck = st.info?.ok != true && !st.checking
        if (!needsResumeDownload && !needsFreshCheck) return
        lastNetworkCallbackTriggerMs = nowMs
        app.appScope.launch(Dispatchers.IO) {
            delay(1_200L)
            if (!hasValidatedInternet()) return@launch
            if (needsResumeDownload) {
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
        _state.update { it.copy(popupDismissedVersion = null) }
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
        if (pendingAutoInstallAfterPermission && app.packageManager.canRequestPackageInstalls()) {
            pendingAutoInstallAfterPermission = false
            val apkPath = _state.value.downloadedApkPath
            val apkFile = apkPath?.let { File(it) }?.takeIf { it.isFile && it.length() >= MIN_APK_BYTES }
            if (apkFile != null) {
                app.appScope.launch(Dispatchers.IO) {
                    val info = _state.value.info
                    val expectedSha = info?.arm64Sha256.orEmpty()
                    val minVersionCode = info?.latestVersionCode ?: 0
                    if (verifyDownloadedApk(apkFile, expectedSha, minVersionCode) == null) {
                        withContext(Dispatchers.Main) {
                            val err = launchInstaller(activity, apkFile)
                            _state.update {
                                it.copy(statusText = err ?: "✓ 已开启安装权限，正在调起系统安装器…")
                            }
                        }
                    }
                }
            }
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (!_state.value.checking && (lastResumeCheckAtMs == 0L || nowMs - lastResumeCheckAtMs >= RESUME_CHECK_COOLDOWN_MS)) {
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
        registerNetworkAutoResumeCallback()
        app.appScope.launch(Dispatchers.IO) {
            hydratePersistedReadyUpdate()
            delay(1_500L)
            while (isActive) {
                // Always check for new releases so Home immediately pops up SolOtaUpdateSheet;
                // `settings.autoOtaUpdate` still strictly gates silent background download/install!
                lastResumeCheckAtMs = android.os.SystemClock.elapsedRealtime()
                runCatching { checkForUpdates(manual = false) }
                delay(CHECK_INTERVAL_MS)
            }
        }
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
            val notice = "Sol Next 内测版请从私有 GitHub Releases 更新。 / Update this test build from private GitHub Releases."
            if (manual) _state.update { it.copy(statusText = notice) }
            return SolReleaseUpdater.UpdateInfo(false, BuildConfig.VERSION_NAME, error = notice)
        }
        if (_state.value.checking) {
            return _state.value.info ?: SolReleaseUpdater.UpdateInfo(false, BuildConfig.VERSION_NAME, error = "正在检查中…")
        }
        _state.update { it.copy(checking = true, statusText = if (manual) "正在检查最新版本…" else it.statusText) }
        val deviceAbis = Build.SUPPORTED_ABIS.toList().map { it.trim() }.filter { it.isNotEmpty() }
        val deviceAbi = deviceAbis.firstOrNull().orEmpty().ifBlank { "arm64-v8a" }
        val ghToken = runCatching { app.githubHub.currentTokenForPrivateOta() }.getOrDefault("")
        val res = runCatching {
            SolReleaseUpdater.checkLatestUnified(
                currentVersion = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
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
                error = err.message ?: "网络异常",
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
        _state.update {
            if (!res.ok) {
                // Retain previously downloaded APK and valid release info across transient offline checks.
                val retainedPath = it.downloadedApkPath?.takeIf { path ->
                    File(path).let { f -> f.isFile && f.length() >= MIN_APK_BYTES }
                }
                it.copy(
                    checking = false,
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
                        expectedApkName != null &&
                            File(path).let { f -> f.name == expectedApkName && f.isFile && f.length() >= MIN_APK_BYTES }
                    }
                it.copy(
                    checking = false,
                    info = res,
                    downloadedApkPath = preservedPath,
                    bannerDismissedVersion = if (manual) null else it.bannerDismissedVersion,
                    popupDismissedVersion = if (manual) null else it.popupDismissedVersion,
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
            if (autoOn && effectiveCachedPath.isNullOrBlank() && effectiveApkMirrors.isNotEmpty() && hasValidatedInternet()) {
                // Auto-download smoothly over BOTH Wi-Fi (8-stream) AND 4G/5G Mobile Data (4-stream)
                // with full HTTP Range resume so upgrade is 1-tap instant (or auto-applies silently when idle!).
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

    suspend fun downloadAndInstallNow(context: Context): String? {
        val info = _state.value.info ?: return "请先检查更新"
        if (!info.ok || !info.isNewer) return "当前无可用更新包"

        val existing = _state.value.downloadedApkPath?.let { File(it) }?.takeIf { it.exists() && it.length() > MIN_APK_BYTES }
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
                val launchErr = withContext(Dispatchers.Main) {
                    launchInstaller(context, existing)
                }
                if (launchErr != null) {
                    _state.update { it.copy(statusText = launchErr) }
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
        return downloadApkInternal(
            mirrors = directMirrors,
            version = info.latestVersion,
            versionCode = info.latestVersionCode,
            expectedSha256 = info.arm64Sha256,
            launchInstaller = true,
            installContext = context,
        )
    }

    private suspend fun downloadApkInternal(
        mirrors: List<String>,
        version: String,
        expectedSha256: String,
        launchInstaller: Boolean,
        installContext: Context = app,
        versionCode: Int = 0,
    ): String? = withContext(Dispatchers.IO) {
        if (!downloadGuard.compareAndSet(false, true)) {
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
                progressPct = 0,
                downloadedBytes = 0L,
                totalBytes = it.info?.arm64SizeBytes ?: 0L,
                speedBytesPerSec = 0L,
                activeStreams = 1,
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
            val ghToken = runCatching { app.githubHub.currentTokenForPrivateOta() }.getOrDefault("")
            val signedPrivateUrl = if (privateApiUrl.isNotBlank() && ghToken.isNotBlank()) {
                SolReleaseUpdater.resolvePrivateAssetSignedUrl(privateApiUrl, ghToken)
            } else null
            val effectiveMirrors = buildList {
                if (!signedPrivateUrl.isNullOrBlank() && isDirectApkDownloadUrl(signedPrivateUrl, releasePageUrl)) {
                    add(signedPrivateUrl)
                }
                addAll(httpsMirrors)
            }.distinct()

            val adaptiveStreams = if (isUnmeteredNetwork()) 8 else 4
            val onDlProgress: (ai.sol.next.core.net.SolOtaDownloader.DownloadProgress) -> Unit = { p ->
                val speedTxt = ai.sol.next.i18n.SolI18n.formatSpeed(p.speedBytesPerSec)
                val speedPart = if (speedTxt.isNotBlank()) " · $speedTxt" else ""
                _state.update {
                    it.copy(
                        progressPct = p.percent,
                        downloadedBytes = p.downloadedBytes,
                        totalBytes = p.totalBytes,
                        speedBytesPerSec = p.speedBytesPerSec,
                        activeStreams = p.activeStreams,
                        activeMirrorHost = p.activeMirrorHost,
                        statusText = "正在高速下载 v$version · ${p.percent}%$speedPart",
                    )
                }
            }
            var dlRes = ai.sol.next.core.net.SolOtaDownloader.downloadAccelerated(
                mirrors = effectiveMirrors,
                partFile = partFile,
                client = downloadClient,
                minBytes = MIN_APK_BYTES,
                maxStreams = adaptiveStreams,
                allowLocalhostForTest = false,
                expectedSha256 = expectedSha256,
                resumeExisting = true,
                onProgress = onDlProgress,
            )
            // Automatic 1-shot exponential-backoff Range resume retry for brief Wi-Fi ↔ 5G drops!
            if (!dlRes.ok && hasValidatedInternet() && !(dlRes.error.orEmpty().contains("SHA-256") || dlRes.error.orEmpty().contains("HTTPS"))) {
                _state.update { it.copy(statusText = "网络波动，正在断点续传重试 v$version…") }
                delay(2_500L)
                dlRes = ai.sol.next.core.net.SolOtaDownloader.downloadAccelerated(
                    mirrors = effectiveMirrors,
                    partFile = partFile,
                    client = downloadClient,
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
            if (partFile.length() < MIN_APK_BYTES) {
                partFile.delete()
                errMsg = "更新包体积异常，已取消安装"
                return@withContext errMsg
            }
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
                val installErr = withContext(Dispatchers.Main) {
                    launchInstaller(targetInstallCtx, finalFile)
                }
                if (installErr != null) {
                    errMsg = installErr
                }
                installErr
            } else {
                null
            }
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
                _state.update { it.copy(downloading = false, speedBytesPerSec = 0L, statusText = errMsg) }
            }
        }
    }

    /**
     * Attempts silent verified self-OTA installation through the connected uid=2000 shell service.
     * Precondition: [apkFile] has ALREADY passed [verifyDownloadedApk] (packageName, monotonic
     * versionCode, SHA-256, and signing certificate continuity).
     */
    private suspend fun trySilentShellInstall(apkFile: File): Boolean = withContext(Dispatchers.IO) {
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

    private fun extractSigningDigests(signingInfo: SigningInfo?): Set<String> {
        if (signingInfo == null) return emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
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

    private fun launchInstaller(context: Context, apkFile: File): String? {
        val isActivityCtx = context is android.app.Activity
        if (!app.packageManager.canRequestPackageInstalls()) {
            pendingAutoInstallAfterPermission = true
            runCatching {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}"),
                ).apply {
                    if (!isActivityCtx) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(permIntent)
            }
            return "请先开启「允许安装未知应用」，返回后将自动继续安装"
        }
        pendingAutoInstallAfterPermission = false
        return runCatching {
            val uri: Uri = FileProvider.getUriForFile(app, "${app.packageName}.updatefiles", apkFile)
            @Suppress("DEPRECATION")
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = android.content.ClipData.newRawUri("apk", uri)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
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

        val posted = runCatching {
            if (nm.getNotificationChannel(OTA_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    OTA_CHANNEL_ID,
                    "Sol Next 版本更新提醒",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "发现 Sol Next 新版本或自动下载完成后推送升级通知"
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
            val title = if (readyToInstall) {
                "Sol Next v${info.latestVersion} 已下载就绪"
            } else {
                "发现 Sol Next 新版本 v${info.latestVersion}"
            }
            val body = if (readyToInstall) {
                "点击打开 Sol Next 立即安装\n$notes".trim()
            } else {
                notes.ifBlank { "点击打开 Sol Next 查看版本说明并升级到 v${info.latestVersion}" }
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

        internal fun releaseKey(version: String, versionCode: Int): String =
            if (versionCode > 0) "$version#$versionCode" else version

        internal fun apkFileName(version: String, versionCode: Int): String {
            val safeVersion = SolReleaseUpdater.sanitizeVersionForFilename(version)
            return "sol-next-${safeVersion}${if (versionCode > 0) "-b$versionCode" else ""}.apk"
        }
    }
}
