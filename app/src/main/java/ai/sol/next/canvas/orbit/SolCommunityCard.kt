// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*

/** Public, fixed resources only. Never accept a launch URI or alternate host from the manifest. */
internal object SolCommunityInvite {
    const val QQ_GROUP = "1121142613"
    const val QQ_FILE = "codex-go-qq-$QQ_GROUP.jpg"
    private const val ORIGIN = "https://api.solnext.app"
    private const val IMAGE = "/go/community.png"
    const val XHS_PACKAGE = "com.xingin.xhs"
    const val XHS_SCAN = "xhsdiscover://scan"
    const val X_GROUP_URL = "https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l"
    const val X_PROFILE_URL = "https://x.com/sqr5u4"
    const val REPOSITORY = "https://github.com/chongyangzhang92-hub/codex-go"
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
        .withZone(ZoneOffset.ofHours(8))

    enum class Asset(val path: String, val mime: String, val maxBytes: Long) {
        MANIFEST("/go/community.json", "application/json", 4096L),
        PNG(IMAGE, "image/png", 6L * 1024 * 1024),
    }

    fun request(asset: Asset): Request = Request.Builder().url(ORIGIN + asset.path)
        .header("Accept", asset.mime).header("Cache-Control", "no-store, no-cache").get().build()

    fun expiry(json: String): Long {
        val obj = Json.parseToJsonElement(json).jsonObject
        require(obj["image"] == JsonPrimitive(IMAGE) && obj["name"] == JsonPrimitive("codex go 用户群"))
        val value = obj.getValue("expires_at_ms").jsonPrimitive
        require(!value.isString && Regex("[1-9][0-9]{12}").matches(value.content))
        return value.long
    }

    fun beijingTime(ms: Long): String = time.format(Instant.ofEpochMilli(ms))
    // A stale phone clock must not extend a code beyond the server's deadline.
    fun lifetime(expiresAt: Long, now: Long, serverTime: Long?): Long =
        if (now <= 0) 0L else (expiresAt - maxOf(now, serverTime ?: now)).coerceAtLeast(0L)

    fun acceptable(asset: Asset, status: Int, type: String?, length: Long): Boolean =
        status == 200 && type?.substringBefore(';')?.trim().equals(asset.mime, ignoreCase = true) &&
            (length == -1L || length in 1..asset.maxBytes)

    fun validDimensions(width: Int, height: Int): Boolean =
        width in 1..4096 && height in 1..4096 && width.toLong() * height <= 8_000_000L

    // This client never shares the application's login, interceptors, cookie jar or HTTP cache.
    private val http by lazy {
        OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
    }

    class Download(val bytes: ByteArray, val serverTime: Long?) {
        fun deadline(expires: Long): Long = SystemClock.elapsedRealtime() +
            lifetime(expires, System.currentTimeMillis(), serverTime)
    }

    suspend fun fetch(asset: Asset): Download = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request(asset))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(IOException())
            }

            override fun onResponse(call: Call, response: Response) {
                val download = try {
                    response.use { reply ->
                        val body = reply.body ?: throw IOException()
                        require(acceptable(asset, reply.code, reply.header("Content-Type"), body.contentLength()))
                        val source = body.source()
                        require(!source.request(asset.maxBytes + 1))
                        val bytes = source.readByteArray()
                        require(bytes.isNotEmpty())
                        Download(bytes, reply.headers.getDate("Date")?.time)
                    }
                } catch (_: Exception) {
                    continuation.resumeWithException(IOException())
                    return
                }
                continuation.resume(download)
            }
        })
    }
}

private sealed interface CommunityState {
    object Loading : CommunityState
    object Unavailable : CommunityState
    object Expired : CommunityState
    sealed class Ready(val bytes: ByteArray, val image: ImageBitmap, val fileName: String, val mime: String) : CommunityState {
        open fun active() = true
    }
    class QQ(bytes: ByteArray, image: ImageBitmap) :
        Ready(bytes, image, SolCommunityInvite.QQ_FILE, "image/jpeg")
    class RedNote(val expires: Long, private val deadline: Long, bytes: ByteArray, image: ImageBitmap) :
        Ready(bytes, image, "codex-go-$expires.png", "image/png") {
        fun remaining() = minOf(expires - System.currentTimeMillis(), deadline - SystemClock.elapsedRealtime())
        override fun active() = remaining() > 0L
    }
}

// Keep the source bytes intact for Photos. Both preview and zoom share the same decoded bitmap.
private suspend fun loadQqCode(app: SolNextApp): CommunityState.QQ = withContext(Dispatchers.IO) {
    val bytes = app.resources.openRawResource(R.drawable.sol_community_qq).use { it.readBytes() }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IOException()
    CommunityState.QQ(bytes, bitmap.asImageBitmap())
}

private suspend fun loadRedNoteCode(): CommunityState = withContext(Dispatchers.IO) {
    val source = SolCommunityInvite
    val manifest = source.fetch(SolCommunityInvite.Asset.MANIFEST)
    val expires = source.expiry(manifest.bytes.decodeToString())
    val deadline = manifest.deadline(expires)
    if (deadline <= SystemClock.elapsedRealtime()) return@withContext CommunityState.Expired
    val picture = source.fetch(SolCommunityInvite.Asset.PNG)
    val validUntil = minOf(deadline, picture.deadline(expires))
    if (validUntil <= SystemClock.elapsedRealtime()) return@withContext CommunityState.Expired
    val bytes = picture.bytes
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outMimeType == "image/png" && source.validDimensions(bounds.outWidth, bounds.outHeight))
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IOException()
    if (validUntil <= SystemClock.elapsedRealtime()) return@withContext CommunityState.Expired
    CommunityState.RedNote(expires, validUntil, bytes, bitmap.asImageBitmap())
}

// Scoped storage on API 29+. Publish only a complete, still-current copy of the original image.
private suspend fun saveCommunityCode(app: SolNextApp, code: CommunityState.Ready) = withContext(Dispatchers.IO) {
    check(code.active())
    val resolver = app.contentResolver
    val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, code.fileName)
        put(MediaStore.Images.Media.MIME_TYPE, code.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/codex go")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(images, values) ?: throw IOException()
    var published = false
    try {
        val output = resolver.openOutputStream(uri) ?: throw IOException()
        output.use { it.write(code.bytes) }
        currentCoroutineContext().ensureActive()
        check(code.active())
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        check(resolver.update(uri, values, null, null) == 1)
        published = true
    } finally {
        if (!published) runCatching { resolver.delete(uri, null, null) }
    }
}

private fun openCommunityScanner(app: SolNextApp, fallback: String, missing: String) {
    fun open(intent: Intent): Boolean = try {
        app.startActivity(intent.setPackage(SolCommunityInvite.XHS_PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) {
        false
    }
    if (open(Intent(Intent.ACTION_VIEW, Uri.parse(SolCommunityInvite.XHS_SCAN)))) return
    val launched = open(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
    Toast.makeText(app, if (launched) fallback else missing, Toast.LENGTH_LONG).show()
}

internal enum class CommunityChannel { QQ, X, REDNOTE }

internal fun defaultCommunityChannel(languageTag: String = Locale.getDefault().toLanguageTag()): CommunityChannel =
    if (languageTag.startsWith("zh", ignoreCase = true)) CommunityChannel.QQ else CommunityChannel.X

internal fun openCommunityExternalUrl(app: SolNextApp, url: String, errorMessage: String): Boolean = try {
    app.startActivity(
        Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
} catch (_: RuntimeException) {
    Toast.makeText(app, errorMessage, Toast.LENGTH_LONG).show()
    false
}

internal fun openCommunityRepository(app: SolNextApp): Boolean {
    val lang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
    val error = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(
        lang,
        "未能打开 GitHub，请确认已安装浏览器。",
        "Couldn’t open GitHub. Check your browser.",
    )
    return openCommunityExternalUrl(app, SolCommunityInvite.REPOSITORY, error)
}

@Composable
internal fun SolHomeCommunityRow(
    app: SolNextApp,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
) {
    var showCommunity by remember { mutableStateOf(false) }
    val chipShape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = { showCommunity = true },
            shape = chipShape,
            color = palette.surfaceHigh.copy(alpha = 0.65f),
            border = BorderStroke(0.6.dp, palette.hairline),
        ) {
            Text(
                text = solTr("加入交流群", "Join community"),
                color = palette.ink2,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
        Surface(
            onClick = { openCommunityRepository(app) },
            shape = chipShape,
            color = palette.surfaceHigh.copy(alpha = 0.65f),
            border = BorderStroke(0.6.dp, palette.hairline),
        ) {
            Text(
                text = solTr("☆ 给作者点个 Star", "☆ Star on GitHub"),
                color = palette.ink2,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
    if (showCommunity) CommunityInviteDialog(app, palette) { showCommunity = false }
}

@Composable
internal fun SolCommunityCard(app: SolNextApp, palette: OrbitPalette) {
    var show by remember { mutableStateOf(false) }
    Surface(
        onClick = { show = true }, modifier = Modifier.fillMaxWidth(), color = palette.surface,
        shape = RoundedCornerShape(18.dp), border = BorderStroke(0.7.dp, palette.hairline),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(solTr("加入 codex go 用户群", "Join the codex go community"),
                color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(solTr("QQ 群 · X 交流群 · 小红书", "X Group · QQ · RedNote"),
                color = palette.blue, fontSize = 13.sp)
        }
    }
    if (show) CommunityInviteDialog(app, palette) { show = false }
}

@Composable
internal fun CommunityInviteDialog(app: SolNextApp, palette: OrbitPalette, dismiss: () -> Unit) {
    val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val isZhLocale = activeLang.code.startsWith("zh", ignoreCase = true)
    var channel by rememberSaveable { mutableStateOf(defaultCommunityChannel(activeLang.code)) }
    var revision by remember { mutableIntStateOf(0) }
    var localCode by remember(app) { mutableStateOf<CommunityState.QQ?>(null) }
    // Reset the displayed code synchronously on a tab change, before launching the next loader.
    var state by remember(channel) { mutableStateOf<CommunityState>(CommunityState.Loading) }
    var zoom by remember(channel) { mutableStateOf(false) }
    LaunchedEffect(app, channel, phase, revision) {
        zoom = false
        if (channel == CommunityChannel.X) return@LaunchedEffect
        state = CommunityState.Loading
        if (phase != Lifecycle.State.RESUMED) return@LaunchedEffect
        val loaded = try {
            if (channel == CommunityChannel.QQ) localCode ?: loadQqCode(app).also { localCode = it }
            else loadRedNoteCode()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CommunityState.Unavailable
        }
        state = loaded
        if (loaded is CommunityState.RedNote) {
            while (loaded.active()) delay(loaded.remaining().coerceIn(1L, 15_000L))
            state = CommunityState.Expired
            zoom = false
        }
    }
    val code = (state as? CommunityState.Ready)?.takeIf {
        channel != CommunityChannel.X && it.active() && phase == Lifecycle.State.RESUMED
    }
    val title = solTr("codex go 用户群", "codex go community")
    val tabs = if (isZhLocale) {
        listOf(CommunityChannel.QQ, CommunityChannel.X, CommunityChannel.REDNOTE)
    } else {
        listOf(CommunityChannel.X, CommunityChannel.QQ, CommunityChannel.REDNOTE)
    }
    Dialog(
        onDismissRequest = { if (zoom) zoom = false else dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        if (zoom && code != null) {
            CommunityOriginal(code.image, title) { zoom = false }
        } else {
            Surface(
                modifier = Modifier.padding(16.dp).widthIn(max = 440.dp).fillMaxWidth(),
                color = palette.surface, shape = RoundedCornerShape(22.dp),
            ) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), color = palette.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = dismiss) { Text(solTr("关闭", "Close")) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        tabs.forEach { tab ->
                            val tabLabel = when (tab) {
                                CommunityChannel.QQ -> solTr("QQ 群", "QQ")
                                CommunityChannel.X -> solTr("X 交流群", "X Group")
                                CommunityChannel.REDNOTE -> solTr("小红书", "RedNote")
                            }
                            FilterChip(channel == tab, { channel = tab }, label = { Text(tabLabel, maxLines = 1) })
                        }
                    }
                    when (channel) {
                        CommunityChannel.X -> XGroupSection(app, palette)
                        CommunityChannel.QQ, CommunityChannel.REDNOTE -> {
                            val isQq = channel == CommunityChannel.QQ
                            if (isQq) QqGroupNumber(app, palette)
                            when {
                                code != null -> CommunityActions(app, palette, code) { zoom = true }
                                state === CommunityState.Loading -> {
                                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue)
                                    Text(solTr("正在获取群二维码…", "Getting the group QR code…"), color = palette.ink2)
                                }
                                else -> {
                                    Text(if (isQq) solTr("图片暂时无法显示，可在 QQ 中搜索上方群号。",
                                        "The image is unavailable. Search for the group number in QQ.")
                                    else if (state === CommunityState.Unavailable)
                                        solTr("暂时无法获取群二维码，请检查网络后重试。", "Couldn’t load the code. Check your connection and try again.")
                                    else solTr("这个群二维码已过期，请稍后刷新获取新码。", "This code expired. Check back later for a new one."),
                                        color = palette.ink2)
                                    OutlinedButton(onClick = { revision++ }, modifier = Modifier.fillMaxWidth()) {
                                        Text(solTr("刷新群码", "Refresh code"))
                                    }
                                }
                            }
                        }
                    }
                    // Only open the public project page. Starring is a separate choice on GitHub.
                    TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        openCommunityRepository(app)
                    }) {
                        Text(solTr("☆ 喜欢 codex go？去 GitHub 给作者点个 Star", "☆ Enjoying codex go? Star on GitHub"), maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun XGroupSection(app: SolNextApp, palette: OrbitPalette) {
    val inviteUrl = SolCommunityInvite.X_GROUP_URL
    val copied = solTr("已复制 X 交流群邀请链接", "X group invite link copied")
    val copyFailed = solTr("复制失败，请直接点击上方按钮打开。", "Couldn’t copy. Tap Join above to open directly.")
    val openError = solTr("未能打开 X，请确认已安装 X 或浏览器。", "Couldn’t open X. Check your X app or browser.")
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = palette.surfaceHigh.copy(alpha = 0.72f),
        border = BorderStroke(0.6.dp, palette.hairline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = solTr("codex go · 官方 X 用户交流群", "codex go · Official X User Group"),
                color = palette.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            Text(
                text = solTr(
                    "全球用户与作者 @sqr5u4 实时交流：分享玩法、反馈 Bug、抢先体验新版本。",
                    "Chat directly with builders & creator @sqr5u4 — share workflows, report issues, and preview new releases.",
                ),
                color = palette.ink2,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
            )
        }
    }
    Button(
        modifier = Modifier.fillMaxWidth(),
        onClick = { openCommunityExternalUrl(app, inviteUrl, openError) },
    ) {
        Text(solTr("打开 X 用户交流群", "Join X User Group"))
    }
    OutlinedButton(
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            val ok = runCatching {
                checkNotNull(app.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("codex go X Group", inviteUrl))
            }.isSuccess
            if (!ok || Build.VERSION.SDK_INT < 33) {
                Toast.makeText(app, if (ok) copied else copyFailed, Toast.LENGTH_SHORT).show()
            }
        },
    ) {
        Text(solTr("复制入群链接", "Copy invite link"))
    }
    TextButton(
        modifier = Modifier.fillMaxWidth(),
        onClick = { openCommunityExternalUrl(app, SolCommunityInvite.X_PROFILE_URL, openError) },
    ) {
        Text(solTr("关注作者 X (@sqr5u4)", "Follow creator @sqr5u4 on X"), maxLines = 1)
    }
}

@Composable
private fun QqGroupNumber(app: SolNextApp, palette: OrbitPalette) {
    val number = SolCommunityInvite.QQ_GROUP
    val copied = solTr("已复制群号", "Group number copied")
    val failed = solTr("复制失败，请在 QQ 中输入群号。", "Couldn’t copy. Enter the group number in QQ.")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(number, Modifier.weight(1f), color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        TextButton(onClick = {
            val ok = runCatching {
                checkNotNull(app.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("codex go QQ", number))
            }.isSuccess
            if (!ok || Build.VERSION.SDK_INT < 33) {
                Toast.makeText(app, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
            }
        }) { Text(solTr("复制群号", "Copy number")) }
    }
}

@Composable
private fun CommunityActions(app: SolNextApp, palette: OrbitPalette, code: CommunityState.Ready, zoom: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember(code) { mutableStateOf(false) }
    var saved by remember(code) { mutableStateOf(false) }
    val saveError = solTr("未能保存图片，请检查可用空间后重试。", "Couldn’t save the image. Check free space and try again.")
    val enlarge = solTr("查看原图", "View original")
    Text(if (code is CommunityState.QQ)
        solTr("在 QQ 中搜索群号，或保存原图后用 QQ 扫一扫从相册识别。",
            "Search for the group number in QQ, or save the image and select it in QQ’s scanner.")
    else solTr("先保存群码，再打开小红书扫一扫，从相册选择刚保存的图片。",
        "Save the code, open Scan in RedNote and select the saved image from Photos."),
        color = palette.ink2, fontSize = 14.sp)
    Image(bitmap = code.image, contentDescription = enlarge, contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().height(240.dp).clickable(onClickLabel = enlarge) { if (code.active()) zoom() })
    Text(if (code is CommunityState.RedNote)
        solTr("点图放大 · 失效时间（北京时间）", "Tap to zoom · Expires (UTC+8) ") +
            SolCommunityInvite.beijingTime(code.expires)
    else solTr("点图放大", "Tap to zoom"), color = palette.ink2, fontSize = 12.sp)
    OutlinedButton(enabled = !saving && !saved, modifier = Modifier.fillMaxWidth(), onClick = {
        if (!code.active() || saving || saved) return@OutlinedButton
        saving = true
        scope.launch {
            try {
                saveCommunityCode(app, code)
                saved = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(app, saveError, Toast.LENGTH_LONG).show()
            } finally {
                saving = false
            }
        }
    }) {
        Text(when {
            saved -> solTr("原图已保存到相册", "Saved to Photos")
            saving -> solTr("正在保存…", "Saving…")
            else -> solTr("保存原图到相册", "Save original to Photos")
        })
    }
    if (code is CommunityState.RedNote) {
        val manual = solTr("请在小红书中打开扫一扫，从相册选择群码。", "In RedNote, open Scan and choose the code from Photos.")
        val missing = solTr("无法打开小红书，请确认已安装。", "Couldn’t open RedNote. Check that it’s installed.")
        Button(enabled = !saving, onClick = { if (code.active()) openCommunityScanner(app, manual, missing) },
            modifier = Modifier.fillMaxWidth()) {
            Text(solTr("打开小红书扫一扫", "Open Scan in RedNote"))
        }
    }
}

@Composable
private fun CommunityOriginal(image: ImageBitmap, label: String, back: () -> Unit) {
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize().clipToBounds()) {
            Image(image, contentDescription = label, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().pointerInput(image) {
                    detectTransformGestures { _, pan, factor, _ ->
                        scale = (scale * factor).coerceIn(1f, 4f)
                        val x = size.width * (scale - 1f) / 2f
                        val y = size.height * (scale - 1f) / 2f
                        offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
                    }
                }.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                })
            Button(onClick = back, modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)) {
                Text(solTr("返回", "Back"))
            }
        }
    }
}
