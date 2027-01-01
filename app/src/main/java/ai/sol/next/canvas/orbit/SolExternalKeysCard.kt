// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.*
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class KeysMessage { REFRESH, UNCERTAIN, DENIED, INVALID, CONFLICT, REMOVED, GONE, HIDDEN }

@Composable
private fun keysCopy(palette: OrbitPalette, title: String, value: String) {
    val context = LocalContext.current
    val copied = solTr("已复制", "Copied")
    val failed = solTr("复制失败，请重试。", "Could not copy. Try again.")
    var justCopied by remember(value) { mutableStateOf(false) }
    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(1800)
            justCopied = false
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = palette.ink3,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = value,
                color = palette.ink,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        }
        Surface(
            onClick = {
                val ok = runCatching {
                    checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        .setPrimaryClip(ClipData.newPlainText(title, value))
                }.isSuccess
                if (ok) justCopied = true
                if (!ok || Build.VERSION.SDK_INT < 33)
                    Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
            },
            shape = CircleShape,
            color = if (justCopied) palette.greenSoft else palette.surfaceHigh,
            border = BorderStroke(
                0.6.dp,
                if (justCopied) palette.green.copy(alpha = 0.40f) else palette.hairline,
            ),
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OrbitIcon(
                    kind = if (justCopied) OrbitIconKind.CHECK else OrbitIconKind.COPY,
                    tint = if (justCopied) palette.green else palette.blue,
                    size = 13.dp,
                )
                Text(
                    text = if (justCopied) copied else solTr("复制", "Copy"),
                    color = if (justCopied) palette.green else palette.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun externalCapabilityLabel(capability: String): String = when (capability) {
    "chat" -> solTr("对话", "Chat")
    "image" -> solTr("生图", "Image")
    "video" -> solTr("视频", "Video")
    "speech" -> solTr("语音合成", "Speech")
    "transcription" -> solTr("语音转写", "Transcription")
    else -> capability
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExternalEndpointCard(list: ExternalKeyList, palette: OrbitPalette) {
    var browse by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.8.dp, palette.hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            keysCopy(palette, "Base URL", list.baseUrl)
            var protocols by remember { mutableStateOf(false) }
            TextButton(onClick = { protocols = !protocols }) {
                Text(if (protocols) solTr("收起接入地址", "Hide endpoints") else solTr("各协议接入地址", "Protocol endpoints"))
            }
            if (protocols) {
                keysCopy(palette, "Chat Completions", list.baseUrl.trimEnd('/') + "/chat/completions")
                keysCopy(palette, "Responses", list.baseUrl.trimEnd('/') + "/responses")
                keysCopy(palette, "Messages", list.baseUrl.trimEnd('/') + "/messages")
            }
            HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 11.dp))
            keysCopy(palette, solTr("默认对话模型 ID", "Default chat model ID"), list.model)
            if (list.models.size > 1) {
                Surface(
                    onClick = { browse = true },
                    color = palette.blueContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                ) {
                    Row(
                        Modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OrbitIcon(OrbitIconKind.GRID_LIBRARY, palette.onBlueContainer, 17.dp)
                        Text(
                            solTr("查看全部模型 ID", "Browse model IDs") + " · " + list.models.size,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.onBlueContainer,
                            modifier = Modifier.weight(1f),
                        )
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.onBlueContainer, 14.dp)
                    }
                }
            }
        }
    }
    if (browse) {
        var filter by remember { mutableStateOf("") }
        val options = remember(list.models) { list.models.map { it.capability }.distinct() }
        val matches = remember(list.models, filter) {
            list.models.filter { filter.isEmpty() || it.capability == filter }
        }
        AlertDialog(
            onDismissRequest = { browse = false },
            containerColor = palette.sheetBg,
            title = {
                Text(solTr("外接模型 ID", "Model IDs"), color = palette.ink,
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            },
            text = {
                key(filter) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (options.size > 1) item {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                (listOf("") + options).forEach { capability ->
                                    Surface(
                                        onClick = { filter = capability },
                                        color = if (filter == capability) palette.blue else palette.surfaceHigh,
                                        shape = RoundedCornerShape(11.dp),
                                    ) {
                                        Text(
                                            if (capability.isEmpty()) solTr("全部", "All") else externalCapabilityLabel(capability),
                                            color = if (filter == capability) palette.onBlue else palette.ink2,
                                            fontWeight = FontWeight.Medium, fontSize = 12.sp,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }
                        }
                        items(matches, key = { it.capability + "/" + it.id }) { model ->
                            Surface(
                                shape = RoundedCornerShape(14.dp), color = palette.surface,
                                border = BorderStroke(0.75.dp, palette.hairline),
                            ) {
                                val tag = externalCapabilityLabel(model.capability)
                                val prefix = if (model.recommended) solTr("推荐 · ", "Recommended · ") else ""
                                keysCopy(palette, prefix + tag + " · " + model.displayName, model.id)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { browse = false }) { Text(solTr("完成", "Done"), color = palette.blue) }
            },
        )
    }
}

@Composable
internal fun SolExternalKeysCard(app: SolNextApp, palette: OrbitPalette) {
    val account by app.auth.account.collectAsState()
    val owner = account ?: return
    val client = remember(app, owner) { SolModelServiceClient(app, owner) }
    key(client) { ExternalKeysContent(client, palette) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExternalKeysContent(client: SolModelServiceClient, palette: OrbitPalette) {
    val life = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var listing by remember { mutableStateOf<ExternalKeyList?>(null) }
    var name by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<KeysMessage?>(null) }
    var pending by remember { mutableStateOf<ExternalKeyInfo?>(null) }
    // No SavedState, automatic retries, clipboard reads or rendering secrets in the window tree.
    var issued by remember { mutableStateOf<IssuedExternalKey?>(null) }
    var copied by remember { mutableStateOf(false) }
    fun forget() {
        issued?.close()
        issued = null
        copied = false
    }
    DisposableEffect(client) { onDispose { forget(); client.close() } }
    fun query(createName: String? = null, revoke: ExternalKeyInfo? = null, offset: Int = listing?.offset ?: 0) {
        if (!client.current() || waiting || !expanded || issued != null) return
        waiting = true
        message = null
        pending = null
        val mutation = createName != null || revoke != null
        scope.launch {
            try {
                if (createName != null) {
                    val result = client.createExternalKey(createName)
                    if (!client.current() || !expanded || !life.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        result.close()
                        message = KeysMessage.HIDDEN
                    } else {
                        copied = false
                        issued = result
                    }
                    name = ""
                } else if (revoke != null) {
                    client.revokeExternalKey(revoke.id)
                    message = KeysMessage.REMOVED
                }
                listing = null
                // Newest keys are first. A revocation can also remove the last row on a page.
                var value = client.externalKeys(if (createName == null) offset else 0)
                if (value.offset > 0 && value.keys.isEmpty() && client.current() && expanded) {
                    val last = (value.total - 1).coerceAtLeast(0) / SolExternalKeys.PAGE_SIZE
                    value = client.externalKeys(last * SolExternalKeys.PAGE_SIZE)
                }
                if (client.current() && expanded) listing = value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure !is ExternalKeyInvalid) listing = null
                message = when (failure) {
                    is ExternalKeyInvalid -> KeysMessage.INVALID
                    is ModelServiceDenied -> KeysMessage.DENIED
                    is ExternalKeyConflict -> KeysMessage.CONFLICT
                    is ExternalKeyNotFound -> KeysMessage.GONE
                    else -> if (mutation && issued == null && message == null) KeysMessage.UNCERTAIN else KeysMessage.REFRESH
                }
            } finally { waiting = false }
        }
    }
    DisposableEffect(life) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (issued != null) message = KeysMessage.HIDDEN
                forget()
                pending = null
            }
            if (event == Lifecycle.Event.ON_RESUME && expanded && !waiting && issued == null) {
                if (message != KeysMessage.HIDDEN) query()
            }
        }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer) }
    }
    if (!client.current()) return

    val toggleState = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    fun toggleExpanded() {
        if (waiting) return
        expanded = !expanded
        if (expanded) {
            query()
        } else {
            listing = null
            name = ""
            message = null
            pending = null
            forget()
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surfaceHigh.copy(alpha = 0.65f),
        border = BorderStroke(0.7.dp, palette.hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // ── Collapsible External API Keys Header ──
            Surface(
                onClick = ::toggleExpanded,
                enabled = !waiting,
                shape = RoundedCornerShape(16.dp),
                color = Color.Transparent,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = toggleState },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 54.dp)
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.blueContainer,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            OrbitIcon(OrbitIconKind.LAYERS, palette.onBlueContainer, 17.dp)
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = solTr("在电脑和其他应用中使用", "Use on other devices"),
                            color = palette.ink,
                            fontSize = 14.5.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = solTr(
                                "为不同应用创建独立密钥，共用账户余额。",
                                "Create separate keys for your apps. They share your balance.",
                            ),
                            color = palette.ink2,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = palette.surface,
                        border = BorderStroke(0.6.dp, palette.hairline),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (expanded) solTr("收起", "Close") else solTr("接入 API", "Set up API"),
                                color = palette.blue,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                            OrbitIcon(
                                kind = if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                                tint = palette.blue,
                                size = 13.dp,
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = palette.hairline)

                    val current = listing
                    if (current != null) {
                        Text(
                            text = solTr(
                                "对话支持 Chat Completions、无状态 Responses 和 Messages。客户端自动补 /v1 时只填域名，使用完整对话历史。",
                                "Chat Completions, stateless Responses and Messages. Send the full history. Omit /v1 if added automatically.",
                            ),
                            color = palette.ink2, fontSize = 12.5.sp, lineHeight = 18.sp,
                        )
                        ExternalEndpointCard(current, palette)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "API Keys",
                            color = palette.ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        current?.let { list ->
                            val atLimit = list.atLimit
                            Surface(
                                shape = CircleShape,
                                color = if (atLimit) palette.amberSoft else palette.blueContainer,
                            ) {
                                Text(
                                    text = list.limit?.let { "${list.total} / $it" } ?: list.total.toString(),
                                    color = if (atLimit) palette.amber else palette.onBlueContainer,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Surface(
                            enabled = !waiting,
                            onClick = { query() },
                            shape = CircleShape,
                            color = palette.surface,
                            border = BorderStroke(0.6.dp, palette.hairline),
                        ) {
                            Row(
                                modifier = Modifier
                                    .heightIn(min = 32.dp)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                OrbitIcon(
                                    kind = OrbitIconKind.REFRESH,
                                    tint = if (!waiting) palette.ink2 else palette.ink3.copy(alpha = 0.5f),
                                    size = 13.dp,
                                )
                                Text(
                                    text = solTr("刷新列表", "Refresh keys"),
                                    color = if (!waiting) palette.ink else palette.ink3.copy(alpha = 0.5f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    if (waiting) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape),
                            color = palette.blue,
                            trackColor = palette.blueContainer.copy(alpha = 0.45f),
                        )
                    }

                    // ── Tonal Status / Error Feedback Banner ──
                    message?.let { msg ->
                        val isSuccess = msg == KeysMessage.REMOVED
                        val bannerBg = if (isSuccess) palette.greenSoft else palette.amberSoft
                        val bannerAccent = if (isSuccess) palette.green else palette.amber
                        val retryable = msg == KeysMessage.REFRESH || msg == KeysMessage.UNCERTAIN || msg == KeysMessage.DENIED
                        val text = when (msg) {
                            KeysMessage.DENIED -> solTr("请确认已登录并核实充值状态，再刷新列表。", "Check sign-in and top-up status, then refresh.")
                            KeysMessage.INVALID -> solTr("请填写 1 至 32 个可见字符，勿粘贴密钥。", "Enter 1–32 visible characters. Never use a key as its name.")
                            KeysMessage.CONFLICT -> solTr("请求有冲突，请刷新列表核对。", "Request conflict. Refresh to check your keys.")
                            KeysMessage.GONE -> solTr("该密钥已不存在，请刷新。", "This key no longer exists. Refresh to check.")
                            KeysMessage.REMOVED -> solTr("密钥已撤销。", "Key revoked.")
                            KeysMessage.HIDDEN -> solTr("离开页面后密钥已隐藏。未保存时请撤销并重新创建。", "The key was hidden when you left. If unsaved, revoke it and create a new one.")
                            KeysMessage.UNCERTAIN -> solTr("操作结果待核实。先刷新列表，未保存的密钥请撤销后重新创建。", "Check the list before retrying. Revoke any unsaved key first.")
                            KeysMessage.REFRESH -> solTr("暂时无法更新列表，请刷新。", "Could not load your keys. Refresh to try again.")
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = bannerBg,
                            border = BorderStroke(0.7.dp, bannerAccent.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 11.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = text,
                                    color = palette.ink,
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                if (retryable) {
                                    Surface(
                                        enabled = !waiting,
                                        onClick = { query() },
                                        shape = CircleShape,
                                        color = palette.surface,
                                        border = BorderStroke(0.6.dp, bannerAccent.copy(alpha = 0.42f)),
                                    ) {
                                        Text(
                                            text = solTr("立即重试", "Retry"),
                                            color = if (!waiting) bannerAccent else palette.ink3,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // ── Key Creation & Key Cards List ──
                    if (current != null) {
                        if (!current.eligible) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.blueContainer.copy(alpha = if (palette.isDark) 0.38f else 0.58f),
                                border = BorderStroke(0.6.dp, palette.blue.copy(alpha = 0.25f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = solTr(
                                        "首次充值核实到账后可创建密钥。已到账可稍后刷新。",
                                        "Keys unlock after your first verified top-up. Refresh shortly if credited.",
                                    ),
                                    color = palette.onBlueContainer,
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                                )
                            }
                        } else if (!current.atLimit) {
                            if (current.limit == null) {
                                Text(
                                    solTr("密钥数量不限。可为每台设备或应用单独创建，随时撤销。",
                                        "Create as many keys as you need. Revoke them individually."),
                                    color = palette.ink2, fontSize = 12.5.sp, lineHeight = 18.sp,
                                )
                            }
                            val pastedKey = name.trim().startsWith("sk-")
                            val count = name.codePointCount(0, name.length)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = name,
                                    onValueChange = {
                                        if (it.codePointCount(0, it.length) <= 32 && it.none { ch -> ch.isISOControl() }) name = it
                                    },
                                    singleLine = true,
                                    enabled = !waiting,
                                    isError = pastedKey,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(solTr("用途，例如我的电脑", "Name, e.g. My laptop")) },
                                    supportingText = {
                                        Row(Modifier.fillMaxWidth()) {
                                            Text(
                                                text = if (pastedKey) {
                                                    solTr("请勿粘贴密钥作为名称", "Do not paste a key as the name")
                                                } else "",
                                                modifier = Modifier.weight(1f),
                                                fontSize = 11.5.sp,
                                            )
                                            Text(
                                                text = "$count / 32",
                                                fontSize = 11.5.sp,
                                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                            )
                                        }
                                    },
                                )
                                Button(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 44.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.blue,
                                        contentColor = palette.onBlue,
                                        disabledContainerColor = palette.blue.copy(alpha = 0.35f),
                                        disabledContentColor = palette.onBlue.copy(alpha = 0.65f),
                                    ),
                                    enabled = !waiting && name.isNotBlank() && !pastedKey,
                                    onClick = { query(createName = name.trim()) },
                                ) {
                                    OrbitIcon(OrbitIconKind.PLUS, LocalContentColor.current, 15.dp)
                                    Spacer(Modifier.width(7.dp))
                                    Text(
                                        text = solTr("创建独立密钥", "Create API key"),
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.amberSoft,
                                border = BorderStroke(0.6.dp, palette.amber.copy(alpha = 0.32f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = solTr("已达到上限，撤销不用的密钥可腾出名额。", "Revoke an unused key to make room."),
                                    color = palette.ink,
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                                )
                            }
                        }

                        if (current.keys.isEmpty() && current.eligible) {
                            Text(
                                text = solTr("暂无已创建的外部密钥", "No external keys yet"),
                                color = palette.ink3,
                                fontSize = 12.5.sp,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        } else {
                            if (current.offset > 0 || current.hasNext) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    TextButton(enabled = !waiting && current.offset > 0,
                                        onClick = { query(offset = current.offset - SolExternalKeys.PAGE_SIZE) }) {
                                        Text(solTr("上一页", "Previous"))
                                    }
                                    Text("${current.offset + 1}–${current.offset + current.keys.size}",
                                        color = palette.ink2, fontSize = 12.sp)
                                    TextButton(enabled = !waiting && current.hasNext,
                                        onClick = { query(offset = current.offset + SolExternalKeys.PAGE_SIZE) }) {
                                        Text(solTr("下一页", "Next"))
                                    }
                                }
                            }
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(current.keys, key = { it.id }) { item ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.surface,
                                        border = BorderStroke(0.7.dp, palette.hairline),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Text(
                                                    text = item.name,
                                                    color = palette.ink,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Surface(
                                                        shape = RoundedCornerShape(6.dp),
                                                        color = palette.surfaceHigh,
                                                        border = BorderStroke(0.5.dp, palette.hairline),
                                                        modifier = Modifier.align(Alignment.CenterVertically),
                                                    ) {
                                                        Text(
                                                            text = "••••" + item.suffix,
                                                            color = palette.ink,
                                                            fontSize = 12.sp,
                                                            fontFamily = FontFamily.Monospace,
                                                            fontWeight = FontWeight.Medium,
                                                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                        )
                                                    }
                                                    Text(
                                                        text = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(item.createdAtMs)),
                                                        color = palette.ink3,
                                                        fontSize = 11.5.sp,
                                                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                                        modifier = Modifier.align(Alignment.CenterVertically),
                                                    )
                                                }
                                            }
                                            TextButton(
                                                enabled = !waiting,
                                                onClick = { pending = item },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            ) {
                                                OrbitIcon(
                                                    kind = OrbitIconKind.TRASH,
                                                    tint = if (!waiting) palette.red else palette.ink3.copy(alpha = 0.5f),
                                                    size = 14.dp,
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(
                                                    text = solTr("撤销", "Revoke"),
                                                    color = if (!waiting) palette.red else palette.ink3.copy(alpha = 0.5f),
                                                    fontSize = 12.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = solTr(
                            "每个工具单独创建密钥。它可消耗你的余额，请勿发到群聊、截图或公开仓库。",
                            "Use a separate key per tool. Anyone with it can spend your balance. Keep it out of chats, screenshots and public repositories.",
                        ),
                        color = palette.ink3,
                        fontSize = 11.5.sp,
                        lineHeight = 17.sp,
                    )
                }
            }
        }
    }

    pending?.let { item ->
        AlertDialog(
            onDismissRequest = { pending = null },
            shape = RoundedCornerShape(22.dp),
            title = { Text(solTr("撤销此密钥？", "Revoke this key?"), fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.surfaceHigh,
                        border = BorderStroke(0.6.dp, palette.hairline),
                    ) {
                        Text(
                            text = item.name + "  ••••" + item.suffix,
                            color = palette.ink,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    Text(
                        text = solTr(
                            "使用它的工具将无法发起新请求。手机对话和其他密钥不受影响。",
                            "Clients with this key will lose access. Your phone and other keys will keep working.",
                        ),
                        lineHeight = 20.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = !waiting, onClick = { query(revoke = item) }) {
                    Text(solTr("确认撤销", "Revoke"), color = palette.red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(solTr("取消", "Cancel")) }
            },
        )
    }

    issued?.let { secret ->
        val context = LocalContext.current
        val failed = solTr("未能复制，请重新确认账号状态。", "Unable to copy. Check the account.")
        AlertDialog(
            properties = DialogProperties(
                securePolicy = SecureFlagPolicy.SecureOn,
                dismissOnClickOutside = false,
                dismissOnBackPress = false,
            ),
            shape = RoundedCornerShape(22.dp),
            onDismissRequest = {},
            title = { Text(solTr("现在保存密钥", "Save your key now"), fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.surfaceHigh,
                        border = BorderStroke(0.6.dp, palette.hairline),
                    ) {
                        Text(
                            text = secret.name + "  ••••" + secret.suffix,
                            color = palette.ink,
                            fontSize = 13.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    Text(
                        text = solTr(
                            "仅此一次可以复制。关闭窗口或切到后台后将无法再次查看。请粘贴到可信工具的 API Key 栏。",
                            "Copy it now. Closing or leaving the app hides the key permanently. Paste it in a trusted API Key field.",
                        ),
                        lineHeight = 20.sp,
                    )
                }
            },
            confirmButton = {
                Button(
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (copied) palette.greenSoft else palette.blue,
                        contentColor = if (copied) palette.green else palette.onBlue,
                    ),
                    border = if (copied) BorderStroke(0.8.dp, palette.green.copy(alpha = 0.42f)) else null,
                    onClick = {
                        val ok = runCatching {
                            check(client.current() && issued === secret && life.currentState == Lifecycle.State.RESUMED)
                            val clip = ClipData.newPlainText("API Key", secret.key)
                            if (Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                            checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                        }.isSuccess
                        if (ok) copied = true else Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
                    },
                ) {
                    OrbitIcon(
                        kind = if (copied) OrbitIconKind.CHECK else OrbitIconKind.COPY,
                        tint = LocalContentColor.current,
                        size = 15.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (copied) solTr("已复制，再复制", "Copy again") else solTr("复制密钥", "Copy key"))
                }
            },
            dismissButton = {
                TextButton(onClick = { if (!copied) message = KeysMessage.HIDDEN; forget() }) {
                    Text(if (copied) solTr("完成", "Done") else solTr("放弃保存", "Discard"))
                }
            },
        )
    }
}
