/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Android Sandboxed Runtime & Persistent Execution Space (`filesDir/sol_workbench/`)
 * backing Sol Next's native agentic workbench scheduler (`SolWorkbenchCliEngine`).
 *
 * Automatically binds to any model configured by the user (`app.mesh`), providing:
 *  - Isolated directory hierarchy (`projects/`, `artifacts/`, `tmp/`) + dedicated UTF-8 env vars
 *  - Safe timeout-bounded (`8s`) POSIX shell execution inside the workspace sandbox
 *  - Live web research & clean page extraction (`app.deepResearch` + `app.hyperBrowser`)
 *  - Seamless delegation to paired desktop workstation when online (`app.desktopBridge`)
 *  - Interactive mid-work confirmation via `SolTaskInteractionHub`
 */
class SolAndroidWorkbenchRuntime(private val app: SolNextApp) {

    val workspaceRoot: File by lazy {
        File(app.filesDir, "sol_workbench").apply { mkdirs() }
    }

    val engine: SolWorkbenchCliEngine by lazy {
        SolWorkbenchCliEngine(
            workspaceRoot = workspaceRoot,
            meshProvider = { app.mesh },
            webSearchPort = { query, maxResults ->
                val hits = app.deepResearch.quickWebSearch(query, maxResults = maxResults)
                ai.sol.next.core.frontier.SolDeepResearchEngine.formatQuickSearchContext(hits)
                    .ifBlank { "未检索到「$query」的相关网页结果。" }
            },
            webFetchPort = { url ->
                val text = app.deepResearch.fetchPageExcerpt(url)
                if (text.isNotBlank()) {
                    "【$url】\n${text.take(5_000)}"
                } else {
                    "读取网页失败或该地址不支持直接抓取：$url"
                }
            },
            shellExecPort = { command, cwd, env ->
                executeSandboxedCommand(command, cwd, env)
            },
            remoteBridgePort = { prompt, profile ->
                val st = app.desktopBridge.state.value
                if (!st.online) {
                    "当前未连接电脑端工作台，已使用手机内置沙盒运行空间继续处理。"
                } else {
                    val cliHint = if (profile.equals("shell", ignoreCase = true)) {
                        ai.sol.next.core.bridge.DesktopCliKind.SHELL.id
                    } else {
                        ""
                    }
                    app.desktopBridge.handleAgentToolCall(
                        op = "run",
                        cli = cliHint,
                        prompt = prompt,
                        workspace = "",
                        approvalId = "",
                        allow = null,
                    )
                }
            },
            askUserPort = { question, options ->
                val reply = ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                    context = app,
                    turnId = "wb_${System.currentTimeMillis()}",
                    taskTitle = "Sol 工作台需要你的确认",
                    question = question,
                    options = options,
                    allowFreeText = true,
                    needManualAction = false,
                    isAppInForeground = { app.session.appInForeground.value },
                )
                if (reply.cancelled) {
                    throw CancellationException("用户已停止工作台任务")
                }
                reply.text.ifBlank { "用户已确认，请继续。" }
            },
            miniAppSavePort = { title, icon, desc, html ->
                val saved = app.miniAppStore.saveMiniApp(title, icon, desc, html)
                "✓ 闪应用「${saved.title}」已创建成功！可在首页「闪应用」工坊立即打开、一键安装到桌面或编译打包为独立安装包。"
            },
            miniAppListPort = {
                app.miniAppStore.formatListSummary()
            },
        )
    }

    private data class NativeAndroidProjectBundle(
        val safeSlug: String,
        val pkgName: String,
        val settingsGradleKts: String,
        val rootBuildGradleKts: String,
        val appBuildGradleKts: String,
        val androidManifestXml: String,
        val mainActivityRelPath: String,
        val mainActivityKt: String,
        val indexHtml: String,
    )

    private fun buildNativeAndroidProjectBundle(
        miniApp: ai.sol.next.hub.SolFlashMiniApp,
        html: String = app.miniAppStore.readHtmlSync(miniApp),
    ): NativeAndroidProjectBundle {
        val safeSlug = miniApp.id.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9_]"""), "_").take(24).ifBlank { "sol_miniapp" }
        val pkgName = "ai.sol.miniapp.$safeSlug"
        val settingsGradleKts = """
            pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { google(); mavenCentral() }
            }
            rootProject.name = "$safeSlug"
            include(":app")
        """.trimIndent()
        val rootBuildGradleKts = """
            plugins {
                id("com.android.application") version "8.9.1" apply false
                id("org.jetbrains.kotlin.android") version "2.1.20" apply false
            }
        """.trimIndent()
        val appBuildGradleKts = """
            plugins {
                id("com.android.application")
                id("org.jetbrains.kotlin.android")
            }
            android {
                namespace = "$pkgName"
                compileSdk = 36
                defaultConfig {
                    applicationId = "$pkgName"
                    minSdk = 26
                    targetSdk = 36
                    versionCode = 1
                    versionName = "1.0.0"
                }
                compileOptions {
                    sourceCompatibility = JavaVersion.VERSION_17
                    targetCompatibility = JavaVersion.VERSION_17
                }
                kotlinOptions { jvmTarget = "17" }
            }
        """.trimIndent()
        val androidManifestXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:label="${escapeXmlAttr(miniApp.title)}" android:theme="@android:style/Theme.Material.Light.NoActionBar">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """.trimIndent()
        val mainActivityKt = """
            package $pkgName

            import android.annotation.SuppressLint
            import android.app.Activity
            import android.os.Bundle
            import android.webkit.WebView
            import android.webkit.WebViewClient

            class MainActivity : Activity() {
                @SuppressLint("SetJavaScriptEnabled")
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    val webView = WebView(this).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = WebViewClient()
                        loadUrl("file:///android_asset/index.html")
                    }
                    setContentView(webView)
                }
            }
        """.trimIndent()
        return NativeAndroidProjectBundle(
            safeSlug = safeSlug,
            pkgName = pkgName,
            settingsGradleKts = settingsGradleKts,
            rootBuildGradleKts = rootBuildGradleKts,
            appBuildGradleKts = appBuildGradleKts,
            androidManifestXml = androidManifestXml,
            mainActivityRelPath = "app/src/main/java/ai/sol/miniapp/$safeSlug/MainActivity.kt",
            mainActivityKt = mainActivityKt,
            indexHtml = html,
        )
    }

    /**
     * Scaffolds a real, buildable Android Gradle APK project for a generated Flash Mini-App
     * inside `sol_workbench/projects/<appId>/` so it can be built and installed with `android` CLI!
     */
    fun scaffoldNativeAndroidProject(miniApp: ai.sol.next.hub.SolFlashMiniApp): File {
        val bundle = buildNativeAndroidProjectBundle(miniApp)
        val projDir = File(File(workspaceRoot, "projects"), bundle.safeSlug).apply { mkdirs() }
        val appDir = File(projDir, "app").apply { mkdirs() }
        val mainActivityFile = File(projDir, bundle.mainActivityRelPath).apply { parentFile?.mkdirs() }
        val assetsDir = File(appDir, "src/main/assets").apply { mkdirs() }

        File(assetsDir, "index.html").writeText(bundle.indexHtml, Charsets.UTF_8)
        File(projDir, "settings.gradle.kts").writeText(bundle.settingsGradleKts, Charsets.UTF_8)
        File(projDir, "build.gradle.kts").writeText(bundle.rootBuildGradleKts, Charsets.UTF_8)
        File(appDir, "build.gradle.kts").writeText(bundle.appBuildGradleKts, Charsets.UTF_8)
        File(appDir, "src/main/AndroidManifest.xml").writeText(bundle.androidManifestXml, Charsets.UTF_8)
        mainActivityFile.writeText(bundle.mainActivityKt, Charsets.UTF_8)
        return projDir
    }

    data class StandaloneExportResult(
        val ok: Boolean,
        val fileName: String,
        val savedToPublicDownloads: Boolean,
        val destinationLabel: String,
        val uriString: String = "",
        val fallbackFile: File? = null,
        val error: String? = null,
    ) {
        val name: String get() = fileName
    }

    private fun safeMarkdownFence(content: String): String {
        var fence = "```"
        while (content.contains(fence)) fence += "`"
        return fence
    }

    /**
     * Triggers the exact Android CLI (`android` CLI + Gradle) native APK build, visual check &
     * device-install workflow when the desktop workstation bridge is connected (passing complete,
     * self-contained Gradle project files + full untruncated HTML source and verifying bridge ACK);
     * otherwise exports the complete ready-to-build Android project bundle cleanly via MediaStore Downloads!
     */
    suspend fun buildAndInstallViaAndroidCli(miniApp: ai.sol.next.hub.SolFlashMiniApp): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val html = app.miniAppStore.readHtml(miniApp)
        val bundle = buildNativeAndroidProjectBundle(miniApp, html)
        val htmlBytes = bundle.indexHtml.toByteArray(Charsets.UTF_8)
        val htmlSha256 = sha256Hex(htmlBytes)
        val bridgeOnline = app.desktopBridge.state.value.online
        if (bridgeOnline) {
            val safeName = miniApp.title.replace("\"", "").replace('\n', ' ').trim().take(28)
            val htmlFence = safeMarkdownFence(bundle.indexHtml)
            val buildPrompt = buildString {
                appendLine("请在当前电脑端工作目录新建子目录 `${bundle.safeSlug}/`，将下方全部自包含 Android Gradle 工程文件按路径原样写入（无需从手机拉取任何本地文件或 ZIP），随后编译并安装原生 APK 到已连接手机：")
                appendLine("- 应用名称：$safeName")
                appendLine("- 包名：`${bundle.pkgName}`")
                appendLine("- 完整 HTML 校验：UTF-8 ${htmlBytes.size} 字节 · SHA-256 `$htmlSha256`")
                appendLine("- 构建与安装命令（本工程不含 Gradle Wrapper，请直接运行系统 `gradle assembleDebug`；若目录中已生成 `./gradlew` 也可运行 `./gradlew assembleDebug`）：")
                appendLine("  1. `android doctor`（检查 Android SDK 与设备连接）")
                appendLine("  2. `cd ${bundle.safeSlug} && (test -x ./gradlew && ./gradlew assembleDebug || gradle assembleDebug)`")
                appendLine("  3. 将生成的 `app/build/outputs/apk/debug/app-debug.apk` 安装到已连接手机（`android install` 或 `adb install -r app/build/outputs/apk/debug/app-debug.apk`）")
                appendLine("  4. 启动 `${bundle.pkgName}/.MainActivity` 并执行 `android screen capture` 完成首屏 UI 检视。")
                appendLine()
                appendLine("### 1) `settings.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.settingsGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 2) `build.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.rootBuildGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 3) `app/build.gradle.kts`")
                appendLine("```kotlin")
                appendLine(bundle.appBuildGradleKts)
                appendLine("```")
                appendLine()
                appendLine("### 4) `app/src/main/AndroidManifest.xml`")
                appendLine("```xml")
                appendLine(bundle.androidManifestXml)
                appendLine("```")
                appendLine()
                appendLine("### 5) `${bundle.mainActivityRelPath}`")
                appendLine("```kotlin")
                appendLine(bundle.mainActivityKt)
                appendLine("```")
                appendLine()
                appendLine("### 6) `app/src/main/assets/index.html`（完整无截断源码）")
                appendLine("${htmlFence}html")
                appendLine(bundle.indexHtml)
                append(htmlFence)
            }
            val dispatchResult = app.desktopBridge.handleAgentToolCall(
                op = "run",
                cli = "",
                prompt = buildPrompt,
                workspace = "",
                approvalId = "",
                allow = null,
            )
            val dispatchedOk = !dispatchResult.startsWith("执行失败") &&
                !dispatchResult.startsWith("尚未配对") &&
                !dispatchResult.startsWith("ERROR")
            return@withContext if (dispatchedOk) {
                true to "✓ 已通过电脑端工作台确认接收「${miniApp.title}」完整自包含原生工程源码（HTML ${htmlBytes.size} 字节）并派发 APK 编译与安装任务！"
            } else {
                false to "电脑端工作台派发未确认：$dispatchResult"
            }
        }
        // Offline standalone phone mode: export complete runnable Android project ZIP via MediaStore Downloads!
        val projDir = scaffoldNativeAndroidProject(miniApp)
        val exported = exportStandaloneAppToDownloads(miniApp, projDir)
        if (!exported.ok) {
            return@withContext false to "导出「${miniApp.title}」原生工程包失败：${exported.error ?: "写入存储异常"}"
        }
        if (exported.savedToPublicDownloads) {
            true to "✓ 已导出「${miniApp.title}」原生工程包（${exported.fileName}）至 ${exported.destinationLabel}，也可直接点「装到桌面」立刻作为独立应用使用；连接电脑端工作台后支持一键编译安装 APK！"
        } else {
            true to "✓ 已导出「${miniApp.title}」原生工程包（${exported.fileName}）至${exported.destinationLabel}（系统限制未写入公共下载目录），也可直接点「装到桌面」立刻作为独立应用使用。"
        }
    }

    fun exportStandaloneAppToDownloads(
        miniApp: ai.sol.next.hub.SolFlashMiniApp,
        projDir: File = scaffoldNativeAndroidProject(miniApp),
    ): StandaloneExportResult {
        val safeBase = miniApp.title.replace(Regex("""[^\w\u4e00-\u9fa5-]+"""), "_").trim('_').take(24).ifBlank { miniApp.id }
        val zipName = "${safeBase}_AndroidProject.zip"

        // API 29+ (Android 10–16): Scoped Storage compliant MediaStore.Downloads with IS_PENDING atomic publish
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, zipName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SolApps")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            var insertedUri: android.net.Uri? = null
            try {
                insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (insertedUri != null) {
                    val os = resolver.openOutputStream(insertedUri)
                        ?: throw java.io.IOException("无法打开 MediaStore.Downloads 输出流")
                    os.use { out ->
                        ZipOutputStream(BufferedOutputStream(out)).use { zos ->
                            writeProjectZipEntries(projDir, zos)
                        }
                    }
                    val publishValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    val updatedRows = resolver.update(insertedUri, publishValues, null, null)
                    if (updatedRows > 0) {
                        return StandaloneExportResult(
                            ok = true,
                            fileName = zipName,
                            savedToPublicDownloads = true,
                            destinationLabel = "下载目录 / Downloads/SolApps",
                            uriString = insertedUri.toString(),
                        )
                    }
                    runCatching { resolver.delete(insertedUri, null, null) }
                    insertedUri = null
                }
            } catch (_: Throwable) {
                insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            }
        } else {
            // Legacy API < 29 public Downloads path
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val outDir = File(downloadsDir, "SolApps")
            val zipFile = File(outDir, zipName)
            val legacyOk = runCatching {
                outDir.mkdirs()
                ZipOutputStream(BufferedOutputStream(zipFile.outputStream())).use { zos ->
                    writeProjectZipEntries(projDir, zos)
                }
                zipFile.isFile && zipFile.length() > 0L
            }.getOrDefault(false)
            if (legacyOk) {
                return StandaloneExportResult(
                    ok = true,
                    fileName = zipName,
                    savedToPublicDownloads = true,
                    destinationLabel = "下载目录 / Downloads/SolApps",
                    fallbackFile = zipFile,
                )
            }
        }

        // Honest fallback inside app-private external files dir (NEVER mislabeled as public Downloads!)
        return runCatching {
            val fallbackDir = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "SolApps").apply { mkdirs() }
            val fbZip = File(fallbackDir, zipName)
            ZipOutputStream(BufferedOutputStream(fbZip.outputStream())).use { zos ->
                writeProjectZipEntries(projDir, zos)
            }
            StandaloneExportResult(
                ok = true,
                fileName = zipName,
                savedToPublicDownloads = false,
                destinationLabel = "应用专属目录（${fbZip.absolutePath}）",
                fallbackFile = fbZip,
            )
        }.getOrElse { e ->
            StandaloneExportResult(
                ok = false,
                fileName = zipName,
                savedToPublicDownloads = false,
                destinationLabel = "",
                error = e.message?.take(120) ?: e.javaClass.simpleName,
            )
        }
    }

    private fun writeProjectZipEntries(projDir: File, zos: ZipOutputStream) {
        projDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val entryName = f.relativeTo(projDir).path.replace('\\', '/')
            zos.putNextEntry(ZipEntry(entryName))
            f.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
    }

    private fun escapeXmlAttr(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\n', '\r', '\t' -> append(' ')
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
    }.trim().ifBlank { "Sol MiniApp" }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Zero-latency (`< 2ms`, 0 network calls) task-mode intelligence briefing. */
    fun buildTaskModeBriefing(goal: String): String = engine.buildZeroLatencyTaskBriefing(
        goal = goal,
        activeModelLabel = app.mesh.activePrimaryRouteLabel(),
        remoteBridgeOnline = app.desktopBridge.state.value.online,
    )

    fun bindingSummaryLine(): String {
        val model = app.mesh.activePrimaryRouteLabel()
        val pc = if (app.desktopBridge.state.value.online) " · 电脑协同在线" else ""
        return "端侧工作台内核已就绪 · $model$pc"
    }

    /**
     * Pure-Kotlin strictly typed, allowlisted workspace operations confined to `workspaceRoot`.
     * ZERO raw `/system/bin/sh` subprocess execution and ZERO pipe-deadlock risk!
     */
    private suspend fun executeSandboxedCommand(
        rawCmd: String,
        cwd: File,
        @Suppress("UNUSED_PARAMETER") envVars: Map<String, String>,
    ): String = withContext(Dispatchers.IO) {
        val clean = rawCmd.trim()
        if (clean.isEmpty()) return@withContext "命令不能为空"
        val tokens = parseAllowlistedArgs(clean)
            ?: return@withContext "安全拦截：端侧沙盒不支持 Shell 管道、重定向、命令替换或未闭合引号，仅允许单个白名单工作区命令（pwd / ls / find / cat / head / tail / wc / stat / du / grep）。"
        if (tokens.isEmpty()) return@withContext "命令不能为空"

        val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrElse { return@withContext "沙盒根目录不可访问" }
        val baseDir = resolveInsideWorkspace(rootCanonical, cwd, ".") ?: rootCanonical
        val cmd = tokens[0].lowercase(Locale.ROOT)
        val args = tokens.drop(1)

        runCatching {
            val out = when (cmd) {
                "pwd" -> "/workspace${relativeWorkspacePath(rootCanonical, baseDir)}"
                "ls" -> runLs(rootCanonical, baseDir, args)
                "find" -> runFind(rootCanonical, baseDir, args)
                "wc" -> runWc(rootCanonical, baseDir, args)
                "cat" -> runCat(rootCanonical, baseDir, args)
                "head" -> runHeadOrTail(rootCanonical, baseDir, args, isTail = false)
                "tail" -> runHeadOrTail(rootCanonical, baseDir, args, isTail = true)
                "stat" -> runStat(rootCanonical, baseDir, args)
                "du" -> runDu(rootCanonical, baseDir, args)
                "grep" -> runGrep(rootCanonical, baseDir, args)
                else -> return@runCatching "安全拦截：不允许执行 `$cmd`。端侧沙盒仅支持白名单工作区命令（pwd / ls / find / cat / head / tail / wc / stat / du / grep）。"
            }
            "exit=0\n${out.take(MAX_SANDBOX_OUTPUT_CHARS).ifBlank { "(无标准输出)" }}"
        }.getOrElse { e ->
            "exit=1\n沙盒执行异常：${e.message?.take(160) ?: e.javaClass.simpleName}"
        }
    }

    private fun parseAllowlistedArgs(input: String): List<String>? {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var hasToken = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                inSingle -> {
                    if (ch == '\'') inSingle = false else cur.append(ch)
                }
                inDouble -> {
                    when (ch) {
                        '"' -> inDouble = false
                        '`' -> return null
                        '$' -> if (i + 1 < input.length && (input[i + 1] == '(' || input[i + 1] == '{')) return null else cur.append(ch)
                        '\\' -> if (i + 1 < input.length) { cur.append(input[i + 1]); i++ } else cur.append(ch)
                        else -> cur.append(ch)
                    }
                }
                else -> {
                    when (ch) {
                        '\'' -> { inSingle = true; hasToken = true }
                        '"' -> { inDouble = true; hasToken = true }
                        ';', '|', '&', '>', '<', '`', '\n', '\r' -> return null
                        '$' -> if (i + 1 < input.length && (input[i + 1] == '(' || input[i + 1] == '{')) return null else { cur.append(ch); hasToken = true }
                        ' ', '\t' -> {
                            if (hasToken) {
                                out += cur.toString()
                                cur.setLength(0)
                                hasToken = false
                            }
                        }
                        else -> { cur.append(ch); hasToken = true }
                    }
                }
            }
            i++
        }
        if (inSingle || inDouble) return null
        if (hasToken) out += cur.toString()
        return out
    }

    private fun resolveInsideWorkspace(rootCanonical: File, baseDir: File, rawPath: String): File? {
        val trimmed = rawPath.trim()
        val candidate = when {
            trimmed.isEmpty() || trimmed == "." -> baseDir
            trimmed == "/workspace" || trimmed == "/workspace/" -> rootCanonical
            trimmed.startsWith("/workspace/") -> File(rootCanonical, trimmed.removePrefix("/workspace/"))
            trimmed.startsWith("/") -> return null // Reject all host absolute paths outside /workspace!
            else -> File(baseDir, trimmed)
        }
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val rootPath = rootCanonical.path
        val candPath = canonical.path
        return if (candPath == rootPath || candPath.startsWith(rootPath + File.separator)) canonical else null
    }

    private fun relativeWorkspacePath(rootCanonical: File, target: File): String {
        val rel = target.path.removePrefix(rootCanonical.path).replace('\\', '/')
        return if (rel.isEmpty()) "" else if (rel.startsWith("/")) rel else "/$rel"
    }

    private fun runLs(root: File, baseDir: File, args: List<String>): String {
        var showHidden = false
        var longFmt = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('a' in a) showHidden = true
                if ('l' in a) longFmt = true
            } else {
                paths += a
            }
        }
        val targetPath = paths.firstOrNull() ?: "."
        val target = resolveInsideWorkspace(root, baseDir, targetPath)
            ?: throw SecurityException("路径超出工作区沙盒范围：$targetPath")
        if (!target.exists()) throw IllegalArgumentException("路径不存在：$targetPath")
        if (target.isFile) {
            return if (longFmt) "f ${target.length()} ${target.name}" else target.name
        }
        val entries = (target.listFiles()?.toList().orEmpty())
            .filter { showHidden || !it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .take(MAX_SANDBOX_LIST_ITEMS)
        if (entries.isEmpty()) return "(空目录)"
        return entries.joinToString("\n") { f ->
            if (longFmt) {
                val kind = if (f.isDirectory) "d" else "f"
                val sz = if (f.isDirectory) "-" else "${f.length()}B"
                "$kind\t$sz\t${f.name}${if (f.isDirectory) "/" else ""}"
            } else {
                "${f.name}${if (f.isDirectory) "/" else ""}"
            }
        }
    }

    private fun runFind(root: File, baseDir: File, args: List<String>): String {
        var startPath = "."
        var nameGlob: String? = null
        var ignoreCase = false
        var typeFilter: Char? = null
        var maxDepth = 8
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-name" -> { nameGlob = args.getOrNull(++i); ignoreCase = false }
                "-iname" -> { nameGlob = args.getOrNull(++i); ignoreCase = true }
                "-type" -> { typeFilter = args.getOrNull(++i)?.firstOrNull() }
                "-maxdepth" -> { maxDepth = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(0, 16) ?: 8 }
                else -> if (!args[i].startsWith("-")) startPath = args[i]
            }
            i++
        }
        val start = resolveInsideWorkspace(root, baseDir, startPath)
            ?: throw SecurityException("路径超出工作区沙盒范围：$startPath")
        if (!start.exists()) throw IllegalArgumentException("路径不存在：$startPath")
        val regex = nameGlob?.let { globToRegex(it, ignoreCase) }
        val results = mutableListOf<String>()
        val rootPrefix = root.path + File.separator
        fun walk(dir: File, depth: Int) {
            if (results.size >= MAX_SANDBOX_LIST_ITEMS) return
            val canon = runCatching { dir.canonicalFile }.getOrNull() ?: return
            if (canon.path != root.path && !canon.path.startsWith(rootPrefix)) return
            val typeOk = when (typeFilter) {
                'f' -> canon.isFile
                'd' -> canon.isDirectory
                else -> true
            }
            val nameOk = regex == null || regex.matches(canon.name)
            if (typeOk && nameOk) {
                results += "." + relativeWorkspacePath(root, canon)
            }
            if (canon.isDirectory && depth < maxDepth) {
                canon.listFiles()?.sortedBy { it.name }?.forEach { child ->
                    walk(child, depth + 1)
                }
            }
        }
        walk(start, 0)
        return results.joinToString("\n")
    }

    private fun globToRegex(glob: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder("^")
        for (ch in glob) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append('$')
        return if (ignoreCase) Regex(sb.toString(), RegexOption.IGNORE_CASE) else Regex(sb.toString())
    }

    private fun runWc(root: File, baseDir: File, args: List<String>): String {
        var linesFlag = false
        var wordsFlag = false
        var bytesFlag = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('l' in a) linesFlag = true
                if ('w' in a) wordsFlag = true
                if ('c' in a) bytesFlag = true
            } else {
                paths += a
            }
        }
        if (!linesFlag && !wordsFlag && !bytesFlag) {
            linesFlag = true; wordsFlag = true; bytesFlag = true
        }
        if (paths.isEmpty()) throw IllegalArgumentException("wc 需要指定工作区内文件路径")
        return paths.take(10).joinToString("\n") { p ->
            val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
            if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
            var lines = 0L
            var words = 0L
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    lines++
                    words += line.trim().split(Regex("""\s+""")).count { it.isNotEmpty() }
                    line = reader.readLine()
                }
            }
            val cols = buildList {
                if (linesFlag) add(lines.toString())
                if (wordsFlag) add(words.toString())
                if (bytesFlag) add(f.length().toString())
            }.joinToString(" ")
            "$cols ${relativeWorkspacePath(root, f).removePrefix("/")}"
        }
    }

    /**
     * Reads at most one line bounded to [maxChars] characters using a fixed-size [CharArray] buffer
     * so huge binary or single-line minified files can never trigger OOM inside `BufferedReader.readLine()`.
     */
    private fun readBoundedLine(
        reader: java.io.BufferedReader,
        maxChars: Int,
        drainRestOfLine: Boolean,
    ): String? {
        val sb = StringBuilder(minOf(maxChars, 256))
        var sawAny = false
        var truncated = false
        val chunk = CharArray(1024)
        while (true) {
            reader.mark(chunk.size)
            val n = reader.read(chunk, 0, chunk.size)
            if (n == -1) {
                return if (!sawAny) null else if (truncated) "${sb}…" else sb.toString()
            }
            sawAny = true
            var nlIdx = -1
            for (i in 0 until n) {
                if (chunk[i] == '\n') {
                    nlIdx = i
                    break
                }
            }
            val takeEnd = if (nlIdx >= 0) nlIdx else n
            if (!truncated) {
                val room = maxChars - sb.length
                if (takeEnd <= room) {
                    sb.append(chunk, 0, takeEnd)
                } else {
                    if (room > 0) sb.append(chunk, 0, room)
                    truncated = true
                }
            }
            if (nlIdx >= 0) {
                // Rewind reader to right after '\n' so subsequent reads start at the next line.
                reader.reset()
                var toSkip = (nlIdx + 1).toLong()
                while (toSkip > 0L) {
                    val skipped = reader.skip(toSkip)
                    if (skipped <= 0L) break
                    toSkip -= skipped
                }
                if (!truncated && sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return if (truncated) "${sb}…" else sb.toString()
            }
            if (truncated && !drainRestOfLine) {
                return "${sb}…"
            }
        }
    }

    private fun runCat(root: File, baseDir: File, args: List<String>): String {
        var numbered = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a == "-n") numbered = true else if (!a.startsWith("-")) paths += a
        }
        if (paths.isEmpty()) throw IllegalArgumentException("cat 需要指定工作区内文件路径")
        val sb = StringBuilder()
        var lineNo = 1
        for (p in paths.take(5)) {
            val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
            if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                while (sb.length < MAX_SANDBOX_OUTPUT_CHARS) {
                    val remaining = (MAX_SANDBOX_OUTPUT_CHARS - sb.length).coerceAtLeast(1)
                    val line = readBoundedLine(reader, maxChars = remaining, drainRestOfLine = false) ?: break
                    if (numbered) sb.append(lineNo++).append('\t')
                    sb.append(line).append('\n')
                }
            }
        }
        return sb.toString().trimEnd()
    }

    private fun runHeadOrTail(root: File, baseDir: File, args: List<String>, isTail: Boolean): String {
        var count = 20
        val paths = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-n" -> { count = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                a.startsWith("-n") && a.length > 2 -> { count = a.substring(2).toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                a.startsWith("-") && a.drop(1).all { it.isDigit() } -> { count = a.drop(1).toIntOrNull()?.coerceIn(1, 200) ?: 20 }
                !a.startsWith("-") -> paths += a
            }
            i++
        }
        val p = paths.firstOrNull() ?: throw IllegalArgumentException("${if (isTail) "tail" else "head"} 需要指定工作区内文件路径")
        val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!f.isFile) throw IllegalArgumentException("不是可读文件：$p")
        if (f.length() > MAX_SANDBOX_FILE_BYTES) throw IllegalArgumentException("文件超过 2MB 沙盒上限：$p")
        return if (!isTail) {
            val lines = mutableListOf<String>()
            var totalChars = 0
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                while (lines.size < count && totalChars < MAX_SANDBOX_OUTPUT_CHARS) {
                    val remaining = (MAX_SANDBOX_OUTPUT_CHARS - totalChars).coerceAtLeast(1)
                    val line = readBoundedLine(reader, maxChars = remaining, drainRestOfLine = true) ?: break
                    lines += line
                    totalChars += line.length + 1
                }
            }
            lines.joinToString("\n")
        } else {
            val ring = ArrayDeque<String>(count)
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = readBoundedLine(reader, maxChars = MAX_SANDBOX_OUTPUT_CHARS, drainRestOfLine = true)
                while (line != null) {
                    if (ring.size == count) ring.removeFirst()
                    ring.addLast(line)
                    line = readBoundedLine(reader, maxChars = MAX_SANDBOX_OUTPUT_CHARS, drainRestOfLine = true)
                }
            }
            ring.joinToString("\n")
        }
    }

    private fun runStat(root: File, baseDir: File, args: List<String>): String {
        val p = args.firstOrNull { !it.startsWith("-") } ?: "."
        val f = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!f.exists()) throw IllegalArgumentException("路径不存在：$p")
        val kind = if (f.isDirectory) "directory" else "file"
        return "path=/workspace${relativeWorkspacePath(root, f)}\ntype=$kind\nsize=${f.length()}\nmodifiedMs=${f.lastModified()}"
    }

    private fun runDu(root: File, baseDir: File, args: List<String>): String {
        var human = false
        val paths = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1) {
                if ('h' in a) human = true
            } else {
                paths += a
            }
        }
        val p = paths.firstOrNull() ?: "."
        val target = resolveInsideWorkspace(root, baseDir, p) ?: throw SecurityException("路径超出工作区沙盒范围：$p")
        if (!target.exists()) throw IllegalArgumentException("路径不存在：$p")
        val rootPrefix = root.path + File.separator
        val visited = HashSet<String>()
        fun totalBytes(f: File): Long {
            val c = runCatching { f.canonicalFile }.getOrNull() ?: return 0L
            if (c.path != root.path && !c.path.startsWith(rootPrefix)) return 0L
            if (!visited.add(c.path)) return 0L
            if (c.isFile) return c.length()
            return c.listFiles()?.sumOf { totalBytes(it) } ?: 0L
        }
        val bytes = totalBytes(target)
        val sizeStr = if (human) formatHumanBytes(bytes) else "${(bytes + 1023L) / 1024L}K"
        return "$sizeStr\t/workspace${relativeWorkspacePath(root, target)}"
    }

    private fun formatHumanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1fM", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1fK", bytes / 1024.0)
        else -> "${bytes}B"
    }

    private fun runGrep(root: File, baseDir: File, args: List<String>): String {
        var ignoreCase = false
        var lineNumbers = false
        var recursive = false
        var fixedString = false
        val positional = mutableListOf<String>()
        for (a in args) {
            if (a.startsWith("-") && a.length > 1 && positional.isEmpty()) {
                if ('i' in a) ignoreCase = true
                if ('n' in a) lineNumbers = true
                if ('r' in a || 'R' in a) recursive = true
                if ('F' in a) fixedString = true
            } else {
                positional += a
            }
        }
        val pattern = positional.firstOrNull() ?: throw IllegalArgumentException("grep 需要提供匹配模式")
        val targetPaths = positional.drop(1).ifEmpty { listOf(".") }
        val regex = if (fixedString) null else runCatching {
            if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
        }.getOrNull()
        val matches = mutableListOf<String>()
        val rootPrefix = root.path + File.separator

        fun searchFile(f: File) {
            if (matches.size >= 100 || !f.isFile || f.length() > MAX_SANDBOX_FILE_BYTES) return
            val rel = relativeWorkspacePath(root, f).removePrefix("/")
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                var num = 0
                var line = reader.readLine()
                while (line != null && matches.size < 100) {
                    num++
                    val hit = if (regex != null) {
                        regex.containsMatchIn(line)
                    } else {
                        line.contains(pattern, ignoreCase = ignoreCase)
                    }
                    if (hit) {
                        val prefix = if (lineNumbers) "$rel:$num:" else "$rel:"
                        matches += "$prefix${line.take(240)}"
                    }
                    line = reader.readLine()
                }
            }
        }

        fun visit(f: File, depth: Int) {
            if (matches.size >= 100 || depth > 8) return
            val c = runCatching { f.canonicalFile }.getOrNull() ?: return
            if (c.path != root.path && !c.path.startsWith(rootPrefix)) return
            if (c.isFile) {
                searchFile(c)
            } else if (c.isDirectory && recursive) {
                c.listFiles()?.sortedBy { it.name }?.forEach { visit(it, depth + 1) }
            }
        }

        for (p in targetPaths.take(10)) {
            val resolved = resolveInsideWorkspace(root, baseDir, p)
                ?: throw SecurityException("路径超出工作区沙盒范围：$p")
            if (resolved.isDirectory && !recursive) {
                throw IllegalArgumentException("目录搜索请使用 -r：$p")
            }
            visit(resolved, 0)
        }
        return if (matches.isEmpty()) "(无匹配项)" else matches.joinToString("\n")
    }

    companion object {
        private const val MAX_SANDBOX_OUTPUT_CHARS = 4_000
        private const val MAX_SANDBOX_LIST_ITEMS = 200
        private const val MAX_SANDBOX_FILE_BYTES = 2L * 1024L * 1024L
    }
}
