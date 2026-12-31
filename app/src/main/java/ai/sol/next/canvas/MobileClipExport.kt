// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.ComputerUseObservation
import ai.sol.next.bg.MobileScreenClip
import ai.sol.next.bg.MobileClipRegion
import ai.sol.next.bg.SkydiveVirtualCore.ToolResult
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.Intent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicReference

/** A recording can be requested only by the visible local chat. The user
 * authorizes a specific display and chooses the destination in Android. */
internal object MobileClipExport {
    class Surface(val owner: String, val thread: String)
    class Request(val target: Surface, val screen: Int, val pkg: String, val video: Boolean, val region: MobileClipRegion) {
        val consent = CompletableDeferred<Boolean>()
        val media = MutableStateFlow<String?>(null)
    }
    val surface = AtomicReference<Surface?>()
    val pending = MutableStateFlow<Request?>(null)
    class Refresh(val owner: String) { val posted = java.util.concurrent.atomic.AtomicBoolean() }
    val refresh = MutableStateFlow<Refresh?>(null)

    suspend fun capture(app: SolNextApp, owner: String, thread: String, screen: String,
                        video: Boolean, region: MobileClipRegion, current: () -> Boolean): ToolResult {
        fun failed(reason: String) = ToolResult(false,
            "Capture stopped ($reason). Nothing attached or sent. Do not repeat automatically.")
        if (!MobileScreenClip.validRequest(owner,thread,screen)) return failed("explicit screen required")
        if (!current()) return failed("model or task changed")
        val target = surface.get() ?: run {
            val ticket = Refresh(owner)
            if (!refresh.compareAndSet(null, ticket)) return failed("another capture is pending")
            try {
                withTimeoutOrNull(1500L) {
                    while (current() && surface.get() == null) delay(30)
                    surface.get()
                } ?: return failed(if (ticket.posted.get()) "chat route not available" else "return to the active chat")
            } finally {
                refresh.compareAndSet(ticket, null)
            }
        }
        if (target.owner != owner || target.thread != thread) return failed("different conversation")
        val pool = app.vscreenPool
        val (id,display) = pool.observationSlot(screen, ai.sol.next.bg.MobileScreenOwner(owner, thread)) ?: return failed("screen disconnected")
        fun slot() = pool.snapshotStates().singleOrNull { it.id == id }
        val initial = slot()?.takeIf { it.displayId == display.displayId } ?: return failed("display changed")
        if (!ComputerUseObservation.eligible(initial)) return failed(when {
            initial.taskActive -> "screen busy"
            initial.humanTakeover -> "user in control"
            !initial.contentReady -> "waiting for visual content"
            initial.appPkg.isBlank() -> "no active application"
            else -> "screen not shareable"
        })
        val window = app.skydiveCore.quickWindowSig(display.displayId).takeIf { it.isNotBlank() }
            ?: return failed("check accessibility connection")
        val req = Request(target,initial.index,initial.appPkg,video,region)
        if (!pending.compareAndSet(null,req)) return failed("attachment already pending")
        var offered = false
        fun valid() = surface.get() === target && pending.value === req && current() &&
            pool.ownsSkydiveDisplay(id,display) && pool.availableToConversation(id, ai.sol.next.bg.MobileScreenOwner(owner, thread)) && slot()?.let { ComputerUseObservation.sameTarget(initial,it) } == true
        try {
            if (withTimeoutOrNull(45_000L) { req.consent.await() } != true ||
                !valid() || window != app.skydiveCore.quickWindowSig(display.displayId)) return failed("permission or screen changed")
            var stage = "capture busy or unsupported"
            val media = MobileScreenClip.capture(app,owner,thread,id,video,region,::valid) { stage = it }
                ?: return failed(stage)
            if (!valid()) {
                MobileScreenClip.discard(app,owner,thread,media.id)
                return failed("permission or screen changed")
            }
            req.media.value = media.id
            offered = true
            return ToolResult(true, "Local capture ready in this chat (" + media.mime + ", " + media.frames +
                " frames). Android sharing is up to the user. Nothing has been attached or sent.")
        } finally {
            if (!offered) pending.compareAndSet(req,null)
        }
    }
}

@Composable
internal fun MobileClipConsent(app: SolNextApp, owner: String, path: String) {
    if (!path.startsWith("/thread/") || mobileChatPath(path).isEmpty()) return
    val context = LocalContext.current
    val target = remember(owner,path) { MobileClipExport.Surface(owner,path.removePrefix("/thread/")) }
    DisposableEffect(target) {
        MobileClipExport.surface.set(target)
        onDispose {
            MobileClipExport.surface.compareAndSet(target,null)
            MobileClipExport.pending.value?.takeIf { it.target === target }?.let {
                it.consent.complete(false)
                MobileClipExport.pending.compareAndSet(it,null)
            }
        }
    }
    val active by MobileClipExport.pending.collectAsState()
    val req = active?.takeIf { it.target === target } ?: return
    val mediaId by req.media.collectAsState()
    var recording by remember(req) { mutableStateOf(false) }
    var failed by remember(req) { mutableStateOf(false) }
    fun clear(shared: Boolean = false) {
        if (!shared) mediaId?.let { id ->
            app.appScope.launch(Dispatchers.IO) { MobileScreenClip.discard(app,owner,target.thread,id) }
        }
        req.consent.complete(false)
        MobileClipExport.pending.compareAndSet(req,null)
    }
    val title = if (req.video) solTr("录制 3 秒无声视频", "Record a 3-second silent clip")
        else if (req.region.cropped) solTr("保存选区截图", "Capture selected area")
        else solTr("保存虚拟屏截图", "Capture virtual screen")
    val ready = mediaId != null
    LaunchedEffect(req,ready) { if (ready) { delay(900_000); clear() } }
    AlertDialog(onDismissRequest = { clear() },
        title = { Text(if (ready) solTr("可分享的临时附件","Temporary attachment") else title) },
        text = {
            Text(solTr("第 ${req.screen} 屏","Screen ${req.screen}") + " · " + req.pkg + "\n" + when {
                failed -> solTr("无法打开分享，请检查附件是否过期。","Sharing unavailable. Check whether this attachment has expired.")
                ready -> solTr("已保存在本机，15 分钟内可分享。请核对接收人。","Stored locally for up to 15 minutes. Check the recipient before sending.")
                recording -> solTr("正在采集…","Capturing…")
                req.region.cropped -> solTr("仅保存所选区域。左、上、右、下边界（千分比）", "Save only the selected area. Left, top, right, bottom in thousandths ") + req.region.label
                else -> solTr("只采集这块虚拟屏，不录音。文件临时保存在本机，由你选择是否分享。","Only this virtual display will be captured, without audio. You choose whether to share the local file.")
            })
        },
        confirmButton = {
            TextButton(enabled = !recording || ready, onClick = {
                val id = mediaId
                if (id == null) {
                    recording = true
                    req.consent.complete(true)
                } else {
                    failed = runCatching {
                        check(MobileClipExport.surface.get() === target && MobileClipExport.pending.value === req)
                        val media = checkNotNull(MobileScreenClip.resolve(app,owner,target.thread,id))
                        val uri = FileProvider.getUriForFile(context,context.packageName+".updatefiles",media.file)
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = media.mime
                            clipData = ClipData.newRawUri("Codex Go",uri)
                            putExtra(Intent.EXTRA_STREAM,uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent,null))
                        clear(shared = true)
                    }.isFailure
                }
            }) { Text(if (ready) solTr("分享…","Share…") else solTr("允许一次","Allow once")) }
        },
        dismissButton = { TextButton(onClick = { clear() }) { Text(if (ready) solTr("关闭","Close") else solTr("取消","Cancel")) } })
}
