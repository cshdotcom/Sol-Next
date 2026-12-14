/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Universal App Installer)
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig

import ai.sol.next.core.graph.SolInstantIntentLauncher
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolSharedHttp
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * **Sol Next v9.5.0 — Universal App Installation Engine (`SolUniversalAppInstaller`)**
 *
 * Gives Sol Next clean, safe, OS-compliant installation for **ANY Android application worldwide**:
 *  1. **Already-Installed Check (<1ms)**: Never re-installs an app that's already on the phone.
 *  2. **220+ Global & China App Store Instant Deep-Link (`market://details?id=<pkg>` / `market://search?q=...`)**:
 *     Works natively on Google Play, Xiaomi GetApps, Huawei AppGallery, OPPO/OnePlus, vivo, Honor, Samsung!
 *  3. **Verified HTTPS / GitHub Release APK Installer**:
 *     SSRF-validated HTTPS streaming download -> SHA-256 verification -> Android official `FileProvider`
 *     system package installer (always respecting Android unknown-sources permission & user confirmation).
 *  4. **Local Downloaded APK Discovery**:
 *     Finds `.apk` files in `Downloads` or app cache and launches Android's official installer cleanly.
 */
class SolUniversalAppInstaller(
    context: Context,
    private val displayUriLauncher: (suspend (uri: String) -> Boolean)? = null,
) {
    private val appContext = context.applicationContext
    private val downloadClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun isPackageInstalled(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return runCatching {
            appContext.packageManager.getLaunchIntentForPackage(pkg) != null ||
                appContext.packageManager.getApplicationInfo(pkg, 0) != null
        }.getOrDefault(false)
    }

    private fun normalizeAppQuery(raw: String): String =
        raw.trim()
            .replace(Regex("""\s*(?:app|应用|软件|客户端)\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { raw.trim() }

    fun resolvePackage(appName: String, explicitPkg: String = ""): String {
        if (explicitPkg.isNotBlank()) return explicitPkg.trim()
        val raw = appName.trim()
        val normalized = normalizeAppQuery(raw)
        return SolInstantIntentLauncher.resolvePackageName(raw)
            ?: SolInstantIntentLauncher.resolvePackageName(normalized)
            ?: ""
    }

    suspend fun handleAgentToolCall(
        op: String,
        appName: String,
        packageName: String,
        apkUrl: String,
        expectedSha256: String = "",
    ): String = withContext(Dispatchers.IO) {
        when (op.lowercase()) {
            "check_installed" -> {
                val pkg = resolvePackage(appName, packageName)
                if (pkg.isBlank()) "未在内置目录找到「$appName」的已知包名，可直接用 install_store 搜索商店安装。"
                else if (isPackageInstalled(pkg)) "「${appName.ifBlank { pkg }}」($pkg) 已安装在手机上，可以直接打开使用。"
                else "「${appName.ifBlank { pkg }}」($pkg) 尚未安装。"
            }
            "install_store" -> openStoreToInstallOnActiveDisplay(appName, packageName)
            "install_apk_url" -> downloadAndLaunchInstaller(apkUrl, appName, expectedSha256)
            "list_local_apks" -> listLocalApks()
            "install_local_apk" -> installLocalApk(apkUrl.ifBlank { appName })
            else -> openStoreToInstallOnActiveDisplay(appName, packageName)
        }
    }

    private fun buildStoreCandidateUris(cleanName: String, pkg: String): List<String> = buildList {
        if (pkg.isNotBlank()) add("market://details?id=$pkg")
        if (cleanName.isNotBlank()) {
            val q = runCatching { URLEncoder.encode(cleanName, "UTF-8") }.getOrDefault(cleanName)
            add("market://search?q=$q")
            add("https://play.google.com/store/search?q=$q&c=apps")
        }
    }

    suspend fun openStoreToInstallOnActiveDisplay(appName: String, explicitPkg: String = ""): String {
        val cleanName = normalizeAppQuery(appName)
        val pkg = resolvePackage(cleanName, explicitPkg)
        if (pkg.isNotBlank() && isPackageInstalled(pkg)) {
            return "「${cleanName.ifBlank { pkg }}」已经安装在手机上了，无需重复安装，可直接打开！"
        }
        val uris = buildStoreCandidateUris(cleanName, pkg)
        val activeLauncher = displayUriLauncher
        if (activeLauncher != null) {
            for (u in uris) {
                val launched = runCatching { activeLauncher(u) }.getOrDefault(false)
                if (launched) {
                    return "已直达手机应用商店安装页（${cleanName.ifBlank { pkg }}），请接着点击页面中的「安装 / 获取 / 下载 / Install」按钮完成安装！"
                }
            }
        }
        return openStoreToInstall(cleanName, explicitPkg)
    }

    fun openStoreToInstall(appName: String, explicitPkg: String = ""): String {
        val cleanName = normalizeAppQuery(appName)
        val pkg = resolvePackage(cleanName, explicitPkg)
        if (pkg.isNotBlank() && isPackageInstalled(pkg)) {
            return "「${cleanName.ifBlank { pkg }}」已经安装在手机上了，无需重复安装，可直接打开！"
        }
        val launcherCtx: Context = SolOsAccessibilityService.instance ?: appContext
        val uris = buildStoreCandidateUris(cleanName, pkg)
        for (u in uris) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(u)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val started = runCatching {
                launcherCtx.startActivity(intent)
                true
            }.getOrElse {
                runCatching {
                    appContext.startActivity(intent)
                    true
                }.getOrDefault(false)
            }
            if (started) {
                return "已直达手机应用商店安装页（${cleanName.ifBlank { pkg }}），请接着点击页面中的「安装 / 获取 / Install」按钮完成安装！"
            }
        }
        return "安装失败：手机未找到可用的应用商店，可提供官方 HTTPS APK 下载链接或 GitHub Release 仓库名让我为你下载安装。"
    }

    suspend fun downloadAndLaunchInstaller(
        rawUrl: String,
        displayName: String = "",
        expectedSha256: String = "",
    ): String = withContext(Dispatchers.IO) {
        val trimmedUrl = rawUrl.trim()
        val parsedInitial = trimmedUrl.toHttpUrlOrNull()
            ?: return@withContext "安装失败：APK 下载链接格式无效。"
        if (!parsedInitial.scheme.equals("https", ignoreCase = true)) {
            return@withContext "安装失败：为保护设备安全，仅允许通过 HTTPS 加密通道下载 APK。"
        }
        val cleanUrl = parsedInitial.newBuilder().fragment(null).build().toString()
        val blocker = SolBrowserSafetyGuard.validateUrl(cleanUrl)
        if (blocker != null) return@withContext "安装失败：${blocker.reason}"

        // Resolve and enforce a real 64-char hex SHA-256 checksum (explicit parameter, #sha256=/query param,
        // or companion .sha256 file on the same HTTPS origin) BEFORE launching the system installer.
        val inlineSha = extractEmbeddedSha256(parsedInitial)
        val explicitRaw = expectedSha256.trim().ifBlank { inlineSha }
        val targetSha256 = if (explicitRaw.isNotBlank()) {
            val norm = normalizeSha256Hex(explicitRaw)
                ?: return@withContext "安装失败：提供的 SHA-256 校验值格式无效（需为 64 位十六进制摘要）。"
            norm
        } else {
            fetchCompanionSha256(cleanUrl)
                ?: return@withContext "安装失败：缺少官方 SHA-256 校验摘要，为防止 APK 被篡改已拒绝安装（请提供 64 位 SHA-256 校验值，或改用官方应用商店安装）。"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appContext.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}"),
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            runCatching { (SolOsAccessibilityService.instance ?: appContext).startActivity(permIntent) }
            return@withContext "请先在系统弹出的页面中开启「允许来自此来源的应用」安装权限，开启后再次告诉我即可自动继续安装。"
        }
        val outDir = File(appContext.cacheDir, "sol-updates").apply { mkdirs() }
        val safeBase = displayName.replace(Regex("[^A-Za-z0-9._-]"), "").take(24).ifBlank { "app" }
        val outFile = File(outDir, "install_${safeBase}_${System.currentTimeMillis()}.apk")
        val sha = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        val dlOk = runCatching {
            executeValidatedHttpsGet(cleanUrl).use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("空响应体")
                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            bytes += n
                            if (bytes > MAX_APK_BYTES) error("APK 超过 450MB 安全限制")
                            sha.update(buf, 0, n)
                            fos.write(buf, 0, n)
                        }
                    }
                }
            }
            true
        }.getOrElse { err ->
            outFile.delete()
            return@withContext "安装失败：下载 APK 出错（${err.message}）"
        }
        if (!dlOk || !outFile.exists() || bytes < 10_000L) {
            outFile.delete()
            return@withContext "安装失败：下载文件不完整或不是有效 APK 安装包。"
        }
        val actualDigestBytes = sha.digest()
        val actualHex = actualDigestBytes.joinToString("") { "%02x".format(it) }
        val expectedDigestBytes = hexToBytes(targetSha256)
        if (expectedDigestBytes == null || !MessageDigest.isEqual(actualDigestBytes, expectedDigestBytes)) {
            outFile.delete()
            return@withContext "安装失败：APK SHA-256 完整性校验未通过（实际 ${actualHex.take(16)}… ≠ 期望 ${targetSha256.take(16)}…），已删除可疑文件！"
        }
        val shortDigest = actualHex.take(16)
        val launchErr = launchSystemPackageInstaller(outFile)
        if (launchErr != null) {
            "APK 已下载并通过 SHA-256 校验（${bytes / (1024 * 1024)} MB · SHA256:$shortDigest…），但拉起系统安装器失败：$launchErr"
        } else {
            "✓ APK 已安全下载并通过 SHA-256 校验（${(bytes / 1048576.0).let { "%.1f".format(it) }} MB · SHA256:$shortDigest…），已拉起系统官方安装确认界面，请确认安装！"
        }
    }

    /**
     * Executes an HTTPS GET while manually validating EVERY redirect hop (max [MAX_REDIRECTS]) against:
     *  - HTTPS-only scheme (strictly blocks HTTPS->HTTP redirect downgrade and non-HTTPS schemes)
     *  - [SolBrowserSafetyGuard.validateUrl] hostname/literal rules
     *  - Resolved DNS IP checks (blocks loopback, RFC1918, link-local 169.254/16, CGNAT 100.64/10,
     *    IPv6 ULA/link-local, IPv4-mapped private IPv6) with per-hop DNS pinning against rebinding.
     */
    private fun executeValidatedHttpsGet(initialUrl: String): Response {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            val httpUrl = currentUrl.toHttpUrlOrNull()
                ?: error("无效的下载 URL：$currentUrl")
            if (!httpUrl.scheme.equals("https", ignoreCase = true)) {
                error("安全策略已拦截非 HTTPS 下载或 HTTPS→HTTP 降级重定向：${httpUrl.scheme}")
            }
            val blocker = SolBrowserSafetyGuard.validateUrl(httpUrl.toString())
            if (blocker != null) {
                error("安全策略已拦截 SSRF 地址：${blocker.reason}")
            }
            val host = httpUrl.host
                .removePrefix("[")
                .removeSuffix("]")
                .substringBefore('%')
                .trimEnd('.')
                .lowercase(Locale.ROOT)
            val resolved = InetAddress.getAllByName(host).toList()
            if (resolved.isEmpty() || resolved.any { isBlockedPrivateOrSpecialAddress(it) }) {
                error("安全策略已拦截指向内网或保留 IP 的下载地址：$host")
            }
            val pinnedClient = downloadClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val norm = hostname.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)
                        if (norm != host) {
                            throw UnknownHostException("Blocked unexpected DNS lookup for $hostname")
                        }
                        return resolved
                    }
                })
                .build()
            val req = Request.Builder()
                .url(httpUrl)
                .header("User-Agent", "SolNext-Installer/${BuildConfig.VERSION_NAME}")
                .get()
                .build()
            val resp = pinnedClient.newCall(req).execute()
            if (!resp.isRedirect) {
                return resp
            }
            val location = resp.header("Location")?.trim().orEmpty()
            resp.close()
            if (location.isEmpty()) {
                error("重定向响应缺少 Location 地址")
            }
            val nextUrl = httpUrl.resolve(location)
                ?: error("无法解析重定向地址：$location")
            if (!nextUrl.scheme.equals("https", ignoreCase = true)) {
                error("安全策略已拦截 HTTPS→${nextUrl.scheme.uppercase(Locale.ROOT)} 降级重定向")
            }
            if (hop == MAX_REDIRECTS) {
                error("下载重定向次数超过安全上限 ($MAX_REDIRECTS)")
            }
            currentUrl = nextUrl.toString()
        }
        error("下载重定向失败")
    }

    private fun fetchCompanionSha256(apkUrl: String): String? {
        val parsed = apkUrl.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        if (!path.endsWith(".apk", ignoreCase = true)) return null
        val baseNoQuery = parsed.newBuilder().query(null).fragment(null).build().toString()
        for (suffix in listOf(".sha256", ".sha256sum")) {
            val digest = runCatching {
                executeValidatedHttpsGet(baseNoQuery + suffix).use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.byteStream()?.use { ins ->
                        val buf = ByteArray(4096)
                        val n = ins.read(buf)
                        if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                    }.orEmpty()
                    extractSha256FromChecksumText(raw)
                }
            }.getOrNull()
            if (digest != null) return digest
        }
        return null
    }

    private fun extractEmbeddedSha256(url: HttpUrl): String {
        val q = url.queryParameter("sha256")?.trim().orEmpty()
        if (q.isNotEmpty()) return q
        val frag = url.fragment?.trim().orEmpty()
        if (frag.startsWith("sha256=", ignoreCase = true)) {
            return frag.substringAfter('=').substringBefore('&').trim()
        }
        return ""
    }

    private fun extractSha256FromChecksumText(raw: String): String? {
        val m = SHA256_TOKEN_REGEX.find(raw) ?: return null
        return m.value.lowercase(Locale.ROOT)
    }

    private fun normalizeSha256Hex(raw: String): String? {
        val clean = raw.trim().removePrefix("sha256:").removePrefix("SHA256:").trim().lowercase(Locale.ROOT)
        return if (clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }) clean else null
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length != 64) return null
        return runCatching {
            ByteArray(32) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private fun isBlockedPrivateOrSpecialAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val b = addr.address
        return when (b.size) {
            4 -> isBlockedIpv4Bytes(
                b[0].toInt() and 0xFF,
                b[1].toInt() and 0xFF,
                b[2].toInt() and 0xFF,
            )
            16 -> {
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                if ((b0 and 0xFE) == 0xFC) return true
                if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
                if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
                if (b0 == 0xFF) return true
                val prefixZero10 = (0 until 10).all { b[it] == 0.toByte() }
                val isMapped = prefixZero10 && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
                val isCompat = prefixZero10 && b[10] == 0.toByte() && b[11] == 0.toByte()
                if (isMapped || isCompat) {
                    isBlockedIpv4Bytes(
                        b[12].toInt() and 0xFF,
                        b[13].toInt() and 0xFF,
                        b[14].toInt() and 0xFF,
                    )
                } else {
                    false
                }
            }
            else -> true
        }
    }

    private fun isBlockedIpv4Bytes(b0: Int, b1: Int, b2: Int): Boolean =
        b0 == 0 ||
            b0 == 10 ||
            b0 == 127 ||
            (b0 == 100 && b1 in 64..127) ||
            (b0 == 169 && b1 == 254) ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) ||
            (b0 == 198 && b1 in 18..19) ||
            b0 >= 224

    fun listLocalApks(): String {
        val dirs = listOfNotNull(
            File(appContext.cacheDir, "sol-updates"),
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
        )
        val apks = dirs.flatMap { d -> d.listFiles()?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }.orEmpty() }
            .sortedByDescending { it.lastModified() }
            .take(10)
        if (apks.isEmpty()) return "未在下载目录找到本地 APK 文件。"
        return apks.joinToString("\n") { f -> "• ${f.name} (${"%.1f".format(f.length() / 1048576.0)} MB)" }
    }

    fun installLocalApk(nameOrPath: String): String {
        val clean = nameOrPath.trim()
        val dirs = listOfNotNull(
            File(appContext.cacheDir, "sol-updates"),
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
        )
        val target = dirs.flatMap { d -> d.listFiles()?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }.orEmpty() }
            .sortedByDescending { it.lastModified() }
            .firstOrNull { clean.isBlank() || it.name.contains(clean, ignoreCase = true) }
            ?: return "未找到匹配的本地 APK 文件：$clean"
        val err = launchSystemPackageInstaller(target)
        return if (err == null) "✓ 已拉起系统安装器安装「${target.name}」，请确认安装！" else "拉起安装器失败：$err"
    }

    private fun launchSystemPackageInstaller(apkFile: File): String? {
        return runCatching {
            val updatesDir = File(appContext.cacheDir, "sol-updates").apply { mkdirs() }
            val updatesCanonical = updatesDir.canonicalPath
            val apkCanonical = runCatching { apkFile.canonicalPath }.getOrDefault(apkFile.absolutePath)
            val staged = if (apkCanonical.startsWith(updatesCanonical + File.separator)) {
                apkFile
            } else {
                val safeName = apkFile.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "install.apk" }
                val dst = File(updatesDir, safeName)
                apkFile.copyTo(dst, overwrite = true)
                dst
            }
            val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.updatefiles", staged)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = android.content.ClipData.newRawUri("apk", uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val launcherCtx: Context = SolOsAccessibilityService.instance ?: appContext
            runCatching { launcherCtx.startActivity(intent) }.onFailure { appContext.startActivity(intent) }
            null
        }.getOrElse { it.message ?: "未知错误" }
    }

    companion object {
        fun isOfficialAppStorePackage(pkg: String): Boolean {
            val low = pkg.trim().lowercase(Locale.ROOT)
            if (low.isEmpty()) return false
            return low in setOf(
                "com.android.vending",
                "com.xiaomi.market",
                "com.xiaomi.mipicks",
                "com.huawei.appmarket",
                "com.hihonor.appmarket",
                "com.heytap.market",
                "com.oppo.market",
                "com.oplus.appdetail",
                "com.bbk.appstore",
                "com.vivo.appstore",
                "com.sec.android.app.samsungapps",
                "com.tencent.android.qqdownloader",
                "com.meizu.mstore",
                "com.lenovo.leos.appstore",
                "com.coolapk.market",
                "com.android.packageinstaller",
                "com.google.android.packageinstaller",
                "com.miui.packageinstaller",
            ) || "appmarket" in low || "appstore" in low || "packageinstaller" in low || low.endsWith(".market")
        }

        private const val MAX_APK_BYTES = 450L * 1024L * 1024L
        private const val MAX_REDIRECTS = 5
        private val SHA256_TOKEN_REGEX = Regex("""\b[0-9a-fA-F]{64}\b""")
    }
}
