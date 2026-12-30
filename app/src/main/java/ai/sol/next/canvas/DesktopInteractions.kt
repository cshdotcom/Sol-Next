// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.app.Activity
import android.content.ClipData
import android.view.DragEvent
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import ai.sol.next.i18n.solTr
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.*

// An action posted after the drawer closes must still belong to this route.
internal fun currentDesktopAccessoryPath(requested: Any?, current: String): Boolean =
    requested is String && requested == current && mobileChatPath(requested).isNotEmpty()

// A null file path opens the Android picker. A desktop drag supplies its own path.
internal class DesktopDragRequest(val path: String? = null)

// Files are imported into the account's workspace, which can be a parent
// of the open Git project. A relative @mention searches only the project.
internal fun mobileImportReference(relative: String) = "\$SOL_WORKSPACE/$relative"

// Routing is separate from validation. The v2 parser and explicit confirmation
// remain mandatory before the bridge is allowed to connect.
internal fun mobileDesktopPairLink(action: String?, scheme: String?, authority: String?): Boolean =
    action == android.content.Intent.ACTION_VIEW && scheme.equals("solbridge", true) && authority.equals("v2", true)

internal fun desktopShortcut(code: Int, ctrl: Boolean, shift: Boolean, other: Boolean): String? {
    if (!ctrl || other) return null
    return when {
        code == KeyEvent.KEYCODE_P -> if (shift) "commands" else "files"
        !shift && code == KeyEvent.KEYCODE_COMMA -> "settings"
        !shift && code == KeyEvent.KEYCODE_GRAVE -> "terminal"
        !shift && code == KeyEvent.KEYCODE_0 -> "fit"
        else -> null
    }
}

// Copy a regular, visible workspace file into the existing private FileProvider
// cache. Never expose a workspace tree, symlink target, file:// URL or write grant.
private fun desktopWorkspaceEntry(workspace: File, path: String): File {
    require(path.length in 1..4096 && path.none { it.isISOControl() || it == '\\' })
    require(!Files.isSymbolicLink(workspace.toPath()))
    val root = workspace.canonicalFile
    val relative = if (File(path).isAbsolute) {
        val prefix = listOf(root, workspace.absoluteFile).map { it.path + "/" }.first { path.startsWith(it) }
        path.removePrefix(prefix)
    } else path
    var file = root
    for (part in relative.split('/')) {
        require(part.isNotEmpty() && !part.startsWith('.'))
        file = File(file, part)
        require(!Files.isSymbolicLink(file.toPath()))
    }
    require(file.canonicalFile == file && file.canRead())
    return file
}

internal fun desktopSourceFile(workspace: File, path: String): File =
    desktopWorkspaceEntry(workspace, path).also { require(it.isFile) }

private const val MAX_DRAG_BYTES = 100L * 1024 * 1024

internal data class DesktopDragEntry(val name: String, val folder: Boolean, val size: Long)

/** Only the current level is listed. Never descend into a linked or hidden tree. */
internal suspend fun desktopDragEntries(workspace: File, relative: String): List<DesktopDragEntry> =
    withContext(Dispatchers.IO) {
        require(!File(relative).isAbsolute && !Files.isSymbolicLink(workspace.toPath()))
        val dir = if (relative.isEmpty()) workspace.canonicalFile else desktopWorkspaceEntry(workspace, relative)
        require(dir.isDirectory)
        val entries = mutableListOf<DesktopDragEntry>()
        Files.newDirectoryStream(dir.toPath()).use { paths ->
            for (child in paths) {
                ensureActive()
                val name = child.fileName.toString()
                if (name.startsWith('.') || name.any { it.isISOControl() || it == '\\' }) continue
                val props = try {
                    Files.readAttributes(child, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: java.io.IOException) { continue }
                if ((!props.isDirectory && !props.isRegularFile) || !Files.isReadable(child)) continue
                entries += DesktopDragEntry(name, props.isDirectory, props.size())
            }
        }
        require(dir.canonicalFile == dir && !Files.isSymbolicLink(dir.toPath()))
        entries.sortedWith(compareByDescending<DesktopDragEntry> { it.folder }.thenBy { it.name.lowercase() })
    }

@Composable
private fun DesktopDragPicker(workspace: File, dismiss: () -> Unit, select: (String) -> Unit) {
    var folder by remember(workspace) { mutableStateOf("") }
    val up = { folder = folder.substringBeforeLast('/', "") }
    val root = solTr("工作区", "Workspace")
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(solTr("拖出文件", "Drag out a file")) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (folder.isNotEmpty()) TextButton(onClick = up) { Text(solTr("上一级", "Up")) }
                    Text(if (folder.isEmpty()) root else folder, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                key(folder) {
                    var rows by remember { mutableStateOf<List<DesktopDragEntry>?>(null) }
                    var failed by remember { mutableStateOf(false) }
                    LaunchedEffect(workspace, folder) {
                        try { rows = desktopDragEntries(workspace, folder) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failed = true }
                    }
                    val list = rows
                    when {
                        failed -> Text(solTr("无法读取此目录", "Cannot read this folder"))
                        list == null -> Text(solTr("正在读取文件", "Loading files"))
                        list.isEmpty() -> Text(solTr("此目录没有可选文件", "No files available here"))
                        else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(list, key = { it.name }) { entry ->
                                val allowed = entry.folder || entry.size <= MAX_DRAG_BYTES
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = allowed) {
                                        val path = if (folder.isEmpty()) entry.name else folder + "/" + entry.name
                                        if (entry.folder) folder = path else select(path)
                                    }.padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(entry.name, Modifier.weight(1f))
                                    if (entry.folder) Text("  ›")
                                    else if (!allowed) Text("  > 100 MiB")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(solTr("取消", "Cancel")) } },
    )
}

internal suspend fun prepareDesktopDrag(workspace: File, cache: File, path: String): File {
    val source = desktopSourceFile(workspace, path)
    require(source.length() <= MAX_DRAG_BYTES)
    val exports = File(cache.canonicalFile, "exports/desktop-drag")
    check(exports.canonicalFile == exports && (exports.isDirectory || exports.mkdirs()))
    // Recipients may still be reading at ACTION_DRAG_ENDED. Retire only this
    // feature's old snapshots, without following links or touching other exports.
    val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
    exports.listFiles()?.forEach { old ->
        if (old.lastModified() < cutoff && !Files.isSymbolicLink(old.toPath()) && old.isDirectory) {
            old.listFiles()?.forEach { it.delete() }
            old.delete()
        }
    }
    val directory = File(exports, UUID.randomUUID().toString())
    check(directory.mkdir() && directory.canonicalFile == directory)
    val destination = File(directory, source.name)
    try {
        check(destination.createNewFile())
        Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            check(desktopSourceFile(workspace, path) == source)
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = MAX_DRAG_BYTES
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    remaining -= read
                    require(remaining >= 0)
                    output.write(buffer, 0, read)
                }
            }
        }
        return destination
    } catch (e: Throwable) {
        destination.delete()
        directory.delete()
        throw e
    }
}

@Composable
internal fun DesktopInteractions(
    activity: Activity, browser: WebView, workspace: File,
    export: DesktopDragRequest?, dismiss: () -> Unit,
    ready: () -> Boolean, dropTarget: () -> String?, insert: (List<MobileImportedFile>) -> Unit,
    shortcut: (String) -> Unit, modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val isReady by rememberUpdatedState(ready)
    val currentTarget by rememberUpdatedState(dropTarget)
    val onInsert by rememberUpdatedState(insert)
    val dispatch by rememberUpdatedState(shortcut)
    val dropFailure = solTr("无法导入拖入的文件，请用附件按钮重新选择", "Could not import files. Use the attachment button.")
    val exportFailure = solTr("无法拖出，请选择工作区内不超过 100 MiB 的文件", "Choose a workspace file up to 100 MiB.")
    fun warn(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    DisposableEffect(browser, activity, workspace) {
        var importing = false
        val held = mutableSetOf<Pair<Int, Int>>()
        val host = activity as? SolCanvasActivity
        val processKey: (KeyEvent) -> Boolean = handle@{ event ->
            val key = event.keyCode
            val id = event.deviceId to key
            if (event.action == KeyEvent.ACTION_UP) return@handle held.remove(id)
            if (event.action != KeyEvent.ACTION_DOWN || !browser.isShown || !browser.hasWindowFocus() ||
                !isReady() || !event.isFromSource(InputDevice.SOURCE_KEYBOARD) ||
                event.device?.isVirtual != false || event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0
            ) return@handle false
            if (event.repeatCount > 0) return@handle id in held
            val action = desktopShortcut(key, event.isCtrlPressed, event.isShiftPressed,
                event.isAltPressed || event.isMetaPressed || event.isFunctionPressed || event.isSymPressed)
                ?: return@handle false
            held.add(id)
            dispatch(action)
            true
        }
        if (host != null) host.desktopKeyHandler = processKey
        else browser.setOnKeyListener { _, _, event -> processKey(event) }
        browser.setOnDragListener { view, event ->
            val destination = currentTarget()
            if (event.localState != null || !view.isShown || !isReady() || destination == null || importing)
                return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> event.clipDescription != null
                DragEvent.ACTION_DROP -> {
                    val clip = event.clipData ?: return@setOnDragListener false
                    if (clip.itemCount !in 1..20) { warn(dropFailure); return@setOnDragListener true }
                    val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                    if (uris.isEmpty()) return@setOnDragListener false // normal WebView text drop
                    if (uris.size != clip.itemCount || uris.any {
                        it.scheme != "content" || it.authority.isNullOrBlank() ||
                            it.authority?.substringAfterLast('@') == activity.packageName + ".updatefiles"
                    }) { warn(dropFailure); return@setOnDragListener true }
                    val grant = runCatching { activity.requestDragAndDropPermissions(event) }.getOrNull()
                    if (grant == null) { warn(dropFailure); return@setOnDragListener true }
                    importing = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val refs = importChatShares(activity.applicationContext, workspace, uris)
                            ensureActive()
                            if (isReady() && currentTarget() == destination)
                                onInsert(refs)
                            else warn(dropFailure)
                        } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { warn(dropFailure) }
                        finally { importing = false; grant.release() }
                    }
                    true
                }
                else -> false
            }
        }
        onDispose {
            if (host == null) browser.setOnKeyListener(null)
            else if (host.desktopKeyHandler === processKey) host.desktopKeyHandler = null
            browser.setOnDragListener(null)
        }
    }
    if (export == null) return
    key(export) {
        var selection by remember { mutableStateOf(export.path) }
        val path = selection
        if (!isReady()) {
            LaunchedEffect(Unit) { dismiss() }
        } else if (path == null) {
            DesktopDragPicker(workspace, dismiss) { selected ->
                if (isReady()) selection = selected else dismiss()
            }
        } else {
            DesktopDragPreview(workspace, activity, path, export, modifier, { isReady() }, dismiss) { warn(exportFailure) }
        }
    }
}

@Composable
private fun DesktopDragPreview(
    workspace: File, activity: Activity, path: String, export: DesktopDragRequest,
    modifier: Modifier, isReady: () -> Boolean, dismiss: () -> Unit, failed: () -> Unit,
) {
    var snapshot by remember { mutableStateOf<File?>(null) }
    val hint = solTr("长按拖出文件", "Hold to drag file")
    val waiting = solTr("正在准备文件", "Preparing file")
    LaunchedEffect(export) {
        try {
            if (!isReady()) { dismiss(); return@LaunchedEffect }
            snapshot = withContext(Dispatchers.IO) { prepareDesktopDrag(workspace, activity.cacheDir, path) }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { failed(); dismiss() }
    }
    Surface(modifier = modifier, shape = MaterialTheme.shapes.medium, shadowElevation = 6.dp) {
        Row(Modifier.widthIn(max = 400.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val file = snapshot
            if (file == null) Text(waiting, Modifier.weight(1f))
            else AndroidView(modifier = Modifier.weight(1f), factory = { context ->
                android.widget.Button(context).apply {
                    isAllCaps = false
                    text = hint + "\n" + file.name
                    maxLines = 3
                    setOnLongClickListener { handle ->
                        if (!isReady()) return@setOnLongClickListener false
                        val launched = runCatching {
                            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".updatefiles", file)
                            handle.startDragAndDrop(
                                ClipData.newUri(activity.contentResolver, file.name, uri), View.DragShadowBuilder(handle),
                                export, View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ,
                            )
                        }.getOrDefault(false)
                        if (launched) dismiss() else failed()
                        true
                    }
                }
            })
            TextButton(onClick = dismiss) { Text(solTr("关闭", "Close")) }
        }
    }
}
