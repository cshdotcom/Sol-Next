/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Bundled **Sol File Assistant (`Sol 文件助手`)** storage & sharing engine.
 *
 * Installed directly alongside Sol Next (with its own Home-Screen launcher icon `Sol 文件助手`
 * AND in-app view inside Tools + direct media cards in Thread):
 * - Organizes generated images, videos, docs, downloads, and sandbox outputs cleanly under
 *   `filesDir/sol_files/{images,videos,docs,downloads,sandbox}`.
 * - Serves media to the WebView shell via `https://sol.local/sol-files/{folder}/{name}`.
 * - 1-tap Save to Phone Gallery (`Pictures/SolNext`, `Movies/SolNext`, `Download/SolNext`)
 *   via Android `MediaStore` (zero legacy storage permissions needed on Android 10–16).
 * - Direct `FileProvider` `ACTION_SEND` sharing to Douyin, Xiaohongshu, WeChat, Bilibili, or system chooser.
 */
class SolFileAssistantManager(context: Context) {

    @Serializable
    data class SolFileEntry(
        val id: String,
        val name: String,
        val folder: String, // images | videos | docs | downloads | sandbox
        val mime: String,
        val sizeBytes: Long,
        val createdAtMs: Long,
        val localUrl: String, // https://sol.local/sol-files/{folder}/{name}
        val filePath: String,
        val displayLocation: String, // Human-friendly guide so users always know where to find it
        val savedToGallery: Boolean = false,
        val galleryPath: String = "",
        val caption: String = "",
    )

    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, "sol_files").apply { mkdirs() }
    private val indexFile = File(rootDir, "index_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private val _files = MutableStateFlow<List<SolFileEntry>>(emptyList())
    val files: StateFlow<List<SolFileEntry>> = _files.asStateFlow()

    init {
        FOLDERS.forEach { File(rootDir, it).mkdirs() }
        refreshIndex()
    }

    val resultHistory by lazy { ArtifactHistory(rootDir,File(appContext.filesDir,"sol_result_versions")) }

    private fun ownedEntry(id:String):Pair<SolFileEntry,File> {
        val entry=files.value.firstOrNull { it.id==id } ?: error("文件不在成果索引中")
        val file=File(entry.filePath).canonicalFile
        require(file.path.startsWith(rootDir.canonicalPath+File.separator) && file.isFile) { "文件不在 Sol 成果目录内" }
        return entry to file
    }
    suspend fun checkpointResult(id:String,source:String,accept:Boolean=false):ArtifactHistory.Revision = withContext(Dispatchers.IO) {
        val (entry,file)=ownedEntry(id)
        val r=resultHistory.save(entry.id,file,entry.folder,entry.mime,source.ifBlank { entry.caption })
        if(accept) resultHistory.accept(r.id) else r
    }
    suspend fun resultText(id:String):String = withContext(Dispatchers.IO) {
        val (_,file)=ownedEntry(id)
        require(file.length()<=2_000_000) { "预览与表格核对限 2 MB 文本" }
        Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(file.readBytes())).toString()
    }
    suspend fun restoreResult(version:String):SolFileEntry = withContext(Dispatchers.IO) {
        val (r,bytes)=resultHistory.bytes(version)
        val ext=r.name.substringAfterLast('.',"bin").lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: "bin"
        saveBytes(r.folder,"恢复_"+r.name.substringBeforeLast('.'),ext,bytes,r.mime,
            caption="恢复自 ${r.name} · 版本 ${r.id.take(8)} · ${r.source}",autoSaveToGallery=false)
    }
    suspend fun auditResult(id:String):ExpenseCsvAudit.Audit = withContext(Dispatchers.IO) {
        val (entry,_)=ownedEntry(id)
        require(entry.name.endsWith(".csv",true)) { "本次核对支持 UTF-8 CSV，请先从表格工具导出 CSV" }
        ExpenseCsvAudit.audit(resultText(id))
    }
    suspend fun importSelectedDocument(uri:Uri):SolFileEntry = withContext(Dispatchers.IO) {
        require(uri.scheme=="content") { "请选择系统文件选择器中的文件" }
        val name=appContext.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0) else null
        }.orEmpty().ifBlank { "用户选择的文件" }
        val ext=name.substringAfterLast('.',"bin").lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: "bin"
        val bytes=appContext.contentResolver.openInputStream(uri)?.use { input ->
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(65536)
            while(true) { val count=input.read(buffer);if(count<0)break
                require(output.size()+count<=20*1024*1024) { "单次导入最多 20 MiB" };output.write(buffer,0,count) }
            output.toByteArray()
        } ?: error("无法读取所选文件")
        saveBytes("docs",name.substringBeforeLast('.'),ext,bytes,
            appContext.contentResolver.getType(uri) ?: "application/octet-stream",
            caption="用户通过系统文件选择器导入 · $name",autoSaveToGallery=false)
    }

    fun folderDir(folder: String): File {
        val safe = if (folder in FOLDERS) folder else "downloads"
        return File(rootDir, safe).apply { mkdirs() }
    }

    fun resolveWebAssetFile(relativePath: String): File? {
        val clean = relativePath.trimStart('/')
        if (clean.contains("..") || clean.contains("\\")) return null
        val target = File(rootDir, clean)
        val canonicalRoot = runCatching { rootDir.canonicalPath }.getOrNull() ?: return null
        val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!canonicalTarget.startsWith(canonicalRoot + File.separator)) return null
        return target.takeIf { it.isFile && it.exists() }
    }

    fun saveBytes(
        folder: String,
        prefix: String,
        ext: String,
        bytes: ByteArray,
        mime: String,
        caption: String = "",
        autoSaveToGallery: Boolean = true,
    ): SolFileEntry {
        val safeFolder = if (folder in FOLDERS) folder else "downloads"
        val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifBlank { "bin" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortId = UUID.randomUUID().toString().replace("-", "").take(6)
        val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5-]"), "_").take(24).ifBlank { "sol" }
        val fileName = "${safePrefix}_${stamp}_${shortId}.$cleanExt"
        val outFile = File(folderDir(safeFolder), fileName)
        outFile.writeBytes(bytes)
        return registerSavedFile(
            outFile = outFile,
            shortId = shortId,
            fileName = fileName,
            safeFolder = safeFolder,
            mime = mime,
            caption = caption,
            autoSaveToGallery = autoSaveToGallery,
        )
    }

    fun importExistingFile(
        source: File,
        folder: String = "downloads",
        caption: String = "",
        autoSaveToGallery: Boolean = false,
    ): SolFileEntry? {
        if (!source.isFile || !source.exists()) return null
        val safeFolder = if (folder in FOLDERS) folder else "downloads"
        val cleanExt = source.extension.trimStart('.').lowercase(Locale.ROOT).ifBlank { "bin" }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(cleanExt)
            ?: "application/octet-stream"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortId = UUID.randomUUID().toString().replace("-", "").take(6)
        val safePrefix = source.nameWithoutExtension
            .replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5-]"), "_")
            .take(24)
            .ifBlank { "sol" }
        val fileName = "${safePrefix}_${stamp}_${shortId}.$cleanExt"
        val outFile = File(folderDir(safeFolder), fileName)
        try {
            source.inputStream().use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            }
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
        return registerSavedFile(
            outFile = outFile,
            shortId = shortId,
            fileName = fileName,
            safeFolder = safeFolder,
            mime = mime,
            caption = caption,
            autoSaveToGallery = autoSaveToGallery,
        )
    }

    private fun registerSavedFile(
        outFile: File,
        shortId: String,
        fileName: String,
        safeFolder: String,
        mime: String,
        caption: String,
        autoSaveToGallery: Boolean,
    ): SolFileEntry {
        val folderZh = folderLabelZh(safeFolder)
        var gallerySaved = false
        var galleryPath = ""
        if (autoSaveToGallery && (safeFolder == "images" || safeFolder == "videos")) {
            val gRes = runCatching { exportFileToMediaStore(outFile, mime, safeFolder) }.getOrNull()
            if (gRes != null) {
                gallerySaved = true
                galleryPath = gRes
            }
        }

        val entry = SolFileEntry(
            id = "file_$shortId",
            name = fileName,
            folder = safeFolder,
            mime = mime,
            sizeBytes = outFile.length(),
            createdAtMs = System.currentTimeMillis(),
            localUrl = "https://sol.local/sol-files/$safeFolder/$fileName",
            filePath = outFile.absolutePath,
            displayLocation = buildDisplayLocation(folderZh, fileName, gallerySaved, galleryPath),
            savedToGallery = gallerySaved,
            galleryPath = galleryPath,
            caption = caption.take(240),
        )
        synchronized(lock) {
            val next = (listOf(entry) + _files.value.filterNot { it.filePath == entry.filePath }).take(300)
            _files.value = next
            persistIndexLocked(next)
        }
        return entry
    }

    suspend fun saveEntryToPhoneGallery(fileId: String): Result<SolFileEntry> = withContext(Dispatchers.IO) {
        val cur = _files.value.firstOrNull { it.id == fileId }
            ?: return@withContext Result.failure(IllegalArgumentException("未找到该文件"))
        val file = File(cur.filePath)
        if (!file.exists()) return@withContext Result.failure(IllegalStateException("本地文件不存在"))
        runCatching {
            val galleryPath = exportFileToMediaStore(file, cur.mime, cur.folder)
            val updated = cur.copy(
                savedToGallery = true,
                galleryPath = galleryPath,
                displayLocation = buildDisplayLocation(folderLabelZh(cur.folder), cur.name, true, galleryPath),
            )
            synchronized(lock) {
                val next = _files.value.map { if (it.id == fileId) updated else it }
                _files.value = next
                persistIndexLocked(next)
            }
            updated
        }
    }

    fun deleteFile(fileId: String): Boolean {
        val target = _files.value.firstOrNull { it.id == fileId } ?: return false
        runCatching { File(target.filePath).delete() }
        synchronized(lock) {
            val next = _files.value.filterNot { it.id == fileId }
            _files.value = next
            persistIndexLocked(next)
        }
        return true
    }

    fun contentUriFor(file: File): Uri = FileProvider.getUriForFile(
        appContext,
        "${appContext.packageName}.updatefiles",
        file,
    )

    /**
     * Shares a generated image/video/file directly into Douyin, Xiaohongshu, WeChat, Bilibili,
     * or Android's native Share sheet using `FileProvider` URI permissions.
     */
    fun shareEntry(
        fileId: String,
        targetApp: String = "",
        caption: String = "",
    ): Pair<Boolean, String> {
        val entry = _files.value.firstOrNull { it.id == fileId }
            ?: return false to "未找到要分享的文件"
        val file = File(entry.filePath)
        if (!file.exists()) return false to "文件已不存在"

        // Ensure MediaStore copy exists so target apps (e.g. Douyin picker) also see it immediately.
        if (!entry.savedToGallery && (entry.folder == "images" || entry.folder == "videos")) {
            runCatching { exportFileToMediaStore(file, entry.mime, entry.folder) }
        }

        val uri = runCatching { contentUriFor(file) }.getOrElse {
            return false to "生成分享链接失败：${it.message}"
        }

        val targetPkg = resolveTargetPackage(targetApp)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = entry.mime.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, caption.take(60))
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (targetPkg != null && isPackageInstalled(targetPkg)) {
                setPackage(targetPkg)
            }
        }

        val startedTargeted = targetPkg != null && isPackageInstalled(targetPkg) && runCatching {
            appContext.startActivity(shareIntent)
        }.isSuccess

        if (startedTargeted) {
            return true to "已携带文件打开 ${friendlyAppLabel(targetApp)}（文件也已同步到相册与 Sol 文件助手）"
        }

        // Graceful fallback to system share sheet (user can pick Douyin / WeChat / Xiaohongshu / Save)
        val fallbackIntent = Intent(Intent.ACTION_SEND).apply {
            type = entry.mime.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            if (caption.isNotBlank()) putExtra(Intent.EXTRA_TEXT, caption)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(fallbackIntent, "分享或发布到应用").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(chooser)
            true to "已打开系统分享面板（文件保存在「Sol 文件助手」与手机相册）"
        }.getOrElse { e ->
            false to "打开分享失败：${e.message}"
        }
    }

    fun openEntryExternally(fileId: String): Pair<Boolean, String> {
        val entry = _files.value.firstOrNull { it.id == fileId } ?: return false to "未找到文件"
        val file = File(entry.filePath)
        if (!file.exists()) return false to "文件已不存在"
        val uri = runCatching { contentUriFor(file) }.getOrElse { return false to (it.message ?: "无法打开") }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, entry.mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            true to "已打开 ${entry.name}"
        }.getOrElse {
            shareEntry(fileId)
        }
    }

    fun refreshIndex(): List<SolFileEntry> = synchronized(lock) {
        val saved = runCatching {
            if (indexFile.exists()) json.decodeFromString<List<SolFileEntry>>(indexFile.readText()) else emptyList()
        }.getOrDefault(emptyList()).filter { File(it.filePath).exists() }

        val byPath = saved.associateBy { it.filePath }.toMutableMap()
        FOLDERS.forEach { folder ->
            folderDir(folder).listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.forEach { f ->
                if (!byPath.containsKey(f.absolutePath)) {
                    val ext = f.extension.lowercase(Locale.ROOT)
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                    val id = "file_" + f.name.hashCode().toUInt().toString(16).take(8)
                    byPath[f.absolutePath] = SolFileEntry(
                        id = id,
                        name = f.name,
                        folder = folder,
                        mime = mime,
                        sizeBytes = f.length(),
                        createdAtMs = f.lastModified(),
                        localUrl = "https://sol.local/sol-files/$folder/${f.name}",
                        filePath = f.absolutePath,
                        displayLocation = buildDisplayLocation(folderLabelZh(folder), f.name, false, ""),
                    )
                }
            }
        }
        val sorted = byPath.values.sortedByDescending { it.createdAtMs }.take(300)
        _files.value = sorted
        persistIndexLocked(sorted)
        sorted
    }

    fun snapshotJson(): String {
        val list = refreshIndex()
        val summary = buildString {
            append("""{"guideZh":"所有生成的图片、视频、文档与沙箱产物都会自动保存到「Sol 文件助手」。你可以在手机桌面直接点击「Sol 文件助手」图标，或在 Sol Next「工具 → 文件助手」中随时查看、分享或一键存至系统相册（Pictures/SolNext、Movies/SolNext）。",""")
            append(""""guideEn":"All generated images, videos, docs, and sandbox outputs are saved automatically in Sol File Assistant. Open the Sol File Assistant icon on your home screen or Tools → File Assistant anytime to view, share, or save to Photos.",""")
            append(""""rootPath":"${rootDir.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")}",""")
            append(""""counts":{"images":${list.count { it.folder == "images" }},"videos":${list.count { it.folder == "videos" }},"docs":${list.count { it.folder == "docs" }},"downloads":${list.count { it.folder == "downloads" }},"sandbox":${list.count { it.folder == "sandbox" }}},""")
            append(""""files":${json.encodeToString(list)}}""")
        }
        return summary
    }

    private fun exportFileToMediaStore(file: File, mime: String, folder: String): String {
        val resolver = appContext.contentResolver
        val (collection, relDir) = when {
            mime.startsWith("image/") || folder == "images" -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                uri to "${Environment.DIRECTORY_PICTURES}/SolNext"
            }
            mime.startsWith("video/") || folder == "videos" -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                uri to "${Environment.DIRECTORY_MOVIES}/SolNext"
            }
            else -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Files.getContentUri("external")
                }
                uri to "${Environment.DIRECTORY_DOWNLOADS}/SolNext"
            }
        }
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
            put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
            put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec)
            if (mime.startsWith("image/") || folder == "images") {
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            } else if (mime.startsWith("video/") || folder == "videos") {
                put(MediaStore.Video.Media.DATE_TAKEN, nowMs)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val itemUri = resolver.insert(collection, values)
            ?: throw IllegalStateException("无法写入手机相册/下载目录")
        try {
            resolver.openOutputStream(itemUri)?.use { out ->
                file.inputStream().use { inp -> inp.copyTo(out) }
            } ?: throw IllegalStateException("打开媒体输出流失败")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(itemUri, done, null, null)
            }
        } catch (t: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw t
        }
        return "$relDir/${file.name}"
    }

    private fun persistIndexLocked(list: List<SolFileEntry>) {
        runCatching {
            val tmp = File(rootDir, "index_v1.json.tmp")
            tmp.writeText(json.encodeToString(list))
            tmp.renameTo(indexFile)
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        appContext.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun resolveTargetPackage(appHint: String): String? {
        val low = appHint.lowercase(Locale.ROOT)
        return when {
            low.contains("douyin") || low.contains("抖音") -> "com.ss.android.ugc.aweme"
            low.contains("tiktok") -> "com.zhiliaoapp.musically"
            low.contains("xiaohongshu") || low.contains("xhs") || low.contains("小红书") -> "com.xingin.xhs"
            low.contains("wechat") || low.contains("weixin") || low.contains("微信") -> "com.tencent.mm"
            low.contains("bilibili") || low.contains("b站") || low.contains("哔哩") -> "tv.danmaku.bili"
            low.contains("kuaishou") || low.contains("快手") -> "com.smile.gifmaker"
            low.contains("weibo") || low.contains("微博") -> "com.sina.weibo"
            else -> null
        }
    }

    private fun friendlyAppLabel(appHint: String): String {
        val low = appHint.lowercase(Locale.ROOT)
        return when {
            low.contains("douyin") || low.contains("抖音") -> "抖音"
            low.contains("xiaohongshu") || low.contains("xhs") || low.contains("小红书") -> "小红书"
            low.contains("wechat") || low.contains("微信") -> "微信"
            low.contains("bilibili") || low.contains("b站") -> "哔哩哔哩"
            else -> appHint.ifBlank { "目标应用" }
        }
    }

    private fun folderLabelZh(folder: String): String = when (folder) {
        "images" -> "图片"
        "videos" -> "视频"
        "docs" -> "文档"
        "sandbox" -> "沙箱产物"
        else -> "下载"
    }

    private fun buildDisplayLocation(folderZh: String, name: String, inGallery: Boolean, galleryPath: String): String {
        return if (inGallery && galleryPath.isNotBlank()) {
            "Sol 文件助手 / $folderZh / $name（已同步手机相册：$galleryPath）"
        } else {
            "Sol 文件助手 / $folderZh / $name"
        }
    }

    companion object {
        val FOLDERS = listOf("images", "videos", "docs", "downloads", "sandbox")
    }
}
