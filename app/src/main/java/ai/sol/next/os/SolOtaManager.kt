/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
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
            get() = info != null && info.ok && info.isNewer && info.arm64DownloadUrl.isNotBlank()

        val shouldShowBanner: Boolean
            get() = hasAvailableUpdate && info?.latestVersion != bannerDismissedVersion

        /** Automatically pops up the in-app version update dialog whenever OTA detects a new release! */
        val shouldShowPopup: Boolean
            get() = hasAvailableUpdate && info?.latestVersion != popupDismissedVersion
    }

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

    @Volatile
    private var pendingAutoInstallAfterPermission = false

    /**
     * Smoothly resumes pending APK installation automatically on Android 11–16 as soon as the user
     * returns from granting `ACTION_MANAGE_UNKNOWN_APP_SOURCES`.
     */
    fun onHostActivityResumed(activity: android.app.Activity) {
        if (!pendingAutoInstallAfterPermission) return
        if (!app.packageManager.canRequestPackageInstalls()) return
        pendingAutoInstallAfterPermission = false
        val apkPath = _state.value.downloadedApkPath ?: return
        val apkFile = File(apkPath).takeIf { it.isFile && it.length() >= MIN_APK_BYTES } ?: return
        app.appScope.launch(Dispatchers.IO) {
            val expectedSha = _state.value.info?.arm64Sha256.orEmpty()
            if (verifyDownloadedApk(apkFile, expectedSha) == null) {
                withContext(Dispatchers.Main) {
                    val err = launchInstaller(activity, apkFile)
                    _state.update {
                        it.copy(statusText = err ?: "✓ 已开启安装权限，正在调起系统安装器…")
                    }
                }
            }
        }
    }

    fun startAutonomousChecks() {
        if (periodicStarted) return
        periodicStarted = true
        app.appScope.launch(Dispatchers.IO) {
            delay(3_500L)
            while (isActive) {
                if (app.settings.autoOtaUpdate.value) {
                    runCatching { checkForUpdates(manual = false) }
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    fun dismissBannerForCurrentUpdate() {
        val ver = _state.value.info?.latestVersion ?: return
        _state.update { it.copy(bannerDismissedVersion = ver) }
    }

    fun dismissPopupForCurrentUpdate() {
        val ver = _state.value.info?.latestVersion ?: return
        _state.update { it.copy(popupDismissedVersion = ver) }
    }

    fun reopenUpdatePopup() {
        _state.update { it.copy(popupDismissedVersion = null) }
    }

    suspend fun checkForUpdates(manual: Boolean = false): SolReleaseUpdater.UpdateInfo {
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
            existingApkFile(res.latestVersion)
                ?.takeIf { verifyDownloadedApk(it, res.arm64Sha256) == null }
        } else null
        val targetPartName = if (res.ok && res.isNewer && res.latestVersion.isNotBlank()) {
            "sol-next-${SolReleaseUpdater.sanitizeVersionForFilename(res.latestVersion)}.apk.part"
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
                it.copy(
                    checking = false,
                    info = res,
                    downloadedApkPath = cachedApk?.absolutePath,
                    bannerDismissedVersion = if (manual) null else it.bannerDismissedVersion,
                    popupDismissedVersion = if (manual) null else it.popupDismissedVersion,
                    statusText = status,
                )
            }
        }

        if (res.ok && res.isNewer && res.arm64DownloadUrl.isNotBlank()) {
            val autoOn = app.settings.autoOtaUpdate.value
            if (autoOn && cachedApk == null && isUnmeteredNetwork()) {
                // Auto-download quietly on Wi-Fi using multi-mirror parallel accelerator so upgrade is 1-tap instant!
                app.appScope.launch(Dispatchers.IO) {
                    val err = downloadApkInternal(
                        mirrors = res.downloadMirrors.ifEmpty { listOf(res.arm64DownloadUrl) },
                        version = res.latestVersion,
                        expectedSha256 = res.arm64Sha256,
                        launchInstaller = false,
                    )
                    postUpdateNotification(res, readyToInstall = err == null)
                }
            } else {
                postUpdateNotification(res, readyToInstall = cachedApk != null)
            }
        }
        return res
    }

    suspend fun downloadAndInstallNow(context: Context): String? {
        val info = _state.value.info ?: return "请先检查更新"
        if (!info.ok || !info.isNewer || info.arm64DownloadUrl.isBlank()) return "当前无可用更新包"

        val existing = _state.value.downloadedApkPath?.let { File(it) }?.takeIf { it.exists() && it.length() > MIN_APK_BYTES }
        if (existing != null) {
            val verifyErr = withContext(Dispatchers.IO) { verifyDownloadedApk(existing, info.arm64Sha256) }
            if (verifyErr == null) {
                val launchErr = launchInstaller(context, existing)
                if (launchErr != null) {
                    _state.update { it.copy(statusText = launchErr) }
                }
                return launchErr
            } else {
                existing.delete()
                _state.update { it.copy(downloadedApkPath = null) }
            }
        }
        return downloadApkInternal(
            mirrors = info.downloadMirrors.ifEmpty { listOf(info.arm64DownloadUrl) },
            version = info.latestVersion,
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
    ): String? = withContext(Dispatchers.IO) {
        if (!downloadGuard.compareAndSet(false, true)) return@withContext null
        val httpsMirrors = mirrors.map { it.trim() }.filter { it.startsWith("https://", ignoreCase = true) }.distinct()
        if (httpsMirrors.isEmpty()) {
            downloadGuard.set(false)
            val msg = "更新链接非 HTTPS 安全协议，已拦截下载"
            _state.update { it.copy(statusText = "更新失败：$msg") }
            return@withContext msg
        }
        val safeVersion = SolReleaseUpdater.sanitizeVersionForFilename(version)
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
            val partFile = File(outDir, "sol-next-$safeVersion.apk.part")
            val finalFile = File(outDir, "sol-next-$safeVersion.apk")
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
                if (!signedPrivateUrl.isNullOrBlank()) add(signedPrivateUrl)
                addAll(httpsMirrors)
            }.distinct()

            val dlRes = ai.sol.next.core.net.SolOtaDownloader.downloadAccelerated(
                mirrors = effectiveMirrors,
                partFile = partFile,
                client = downloadClient,
                minBytes = MIN_APK_BYTES,
                maxStreams = 6,
                allowLocalhostForTest = false,
            ) { p ->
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
            if (!dlRes.ok) {
                runCatching { if (partFile.exists()) partFile.delete() }
                errMsg = dlRes.error ?: "下载失败"
                return@withContext errMsg
            }
            if (partFile.length() < MIN_APK_BYTES) {
                partFile.delete()
                errMsg = "更新包体积异常，已取消安装"
                return@withContext errMsg
            }
            val verifyErr = verifyDownloadedApk(partFile, expectedSha256)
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
            if (launchInstaller) {
                val installErr = launchInstaller(installContext, finalFile)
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
     * Verifies integrity, package identity, monotonic versionCode, and signing certificate continuity
     * before Android's package installer is ever invoked. Returns `null` when valid, or a Chinese reason.
     */
    internal fun verifyDownloadedApk(apkFile: File, expectedSha256: String = ""): String? {
        if (!apkFile.isFile || apkFile.length() < MIN_APK_BYTES) {
            return "更新包文件损坏或体积异常"
        }
        val cleanExpected = expectedSha256.trim().lowercase()
        if (cleanExpected.length == 64) {
            val actual = runCatching { sha256Hex(apkFile) }.getOrNull().orEmpty()
            if (!actual.equals(cleanExpected, ignoreCase = true)) {
                return "更新包 SHA-256 校验不匹配，已拒绝安装"
            }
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

    private fun existingApkFile(version: String): File? {
        val safeVersion = SolReleaseUpdater.sanitizeVersionForFilename(version)
        val outDir = File(app.cacheDir, "ota")
        val f = File(outDir, "sol-next-$safeVersion.apk")
        val inside = runCatching { f.canonicalPath.startsWith(outDir.canonicalPath + File.separator) }.getOrDefault(false)
        return if (inside && f.exists()) f else null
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
            if (!outDir.isDirectory) return
            val files = outDir.listFiles() ?: return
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
    }

    private fun isUnmeteredNetwork(): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun postUpdateNotification(info: SolReleaseUpdater.UpdateInfo, readyToInstall: Boolean) {
        val notifyKey = "${info.latestVersion}:${if (readyToInstall) "ready" else "avail"}"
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
                putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_SETTINGS)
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
        private const val OTA_CHANNEL_ID = "sol_next_ota_updates"
        private const val OTA_NOTIF_ID = 9201
        private const val MIN_APK_BYTES = 1_000_000L
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1_000L
    }
}
