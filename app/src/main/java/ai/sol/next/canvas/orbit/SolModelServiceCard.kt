// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.*
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

private class ModelConfirmation(val route: ModelSetupGuard, val model: ModelServiceModel?)
private enum class ModelNotice { REFRESH, VERIFY_ACTIVATION, RETRY_PORTAL, BALANCE, SIGN_IN, CHANGED }

@Composable
internal fun BuiltInBillingNotice(palette: OrbitPalette) {
    Text(
        text = solTr(
            "按实际用量计费，不会自动充值。",
            "Pay only for usage. No automatic top-ups.",
        ),
        color = palette.ink2, fontSize = 13.sp, lineHeight = 19.sp,
    )
}

/** This card never credits funds. Only the authenticated service can report an updated balance. */
@Composable
internal fun rememberModelServiceCard(
    app: SolNextApp,
    palette: OrbitPalette,
    onSelect: (ModelServiceSelection) -> Boolean,
): @Composable () -> Unit {
    val account by app.auth.account.collectAsState()
    val owner = account ?: return {}
    if (owner.uid.isBlank() || owner.sessionToken.isBlank()) return {}
    val client = remember(app, owner) { SolModelServiceClient(app, owner) }
    return key(client) {
        val panel = remember { ModelPanel(app, client) }
        val scope = rememberCoroutineScope()
        val select by rememberUpdatedState(onSelect)
        val choice by app.managedModelChoice.collectAsState()
        val selected = choice?.takeIf { it.isCurrent(app) }
        LaunchedEffect(selected) {
            panel.confirm = null
            panel.draftId = null
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val phase by lifecycle.currentStateAsState()
        val context = LocalContext.current
        DisposableEffect(client) { onDispose { client.close() } }
        LaunchedEffect(phase, panel) {
            if (phase != Lifecycle.State.RESUMED) return@LaunchedEffect
            snapshotFlow { panel.busy }.first { !it }
            panel.resume(scope)
            modelNetworkRecoveries(context.applicationContext).collect {
                delay(350)
                snapshotFlow { panel.busy }.first { !it }
                if (lifecycle.currentState == Lifecycle.State.RESUMED) panel.reconnected(scope)
            }
        }
        var portalView by remember { mutableStateOf<Pair<ModelPortalPage, String>?>(null) }
        fun openInside(page: ModelPortalPage) {
            val status = panel.status ?: return
            panel.act(scope, ModelNotice.RETRY_PORTAL) {
                client.openPortal(page, status) { link ->
                    if (lifecycle.currentState != Lifecycle.State.RESUMED || !client.current())
                        throw ModelServiceUnavailable()
                    portalView = page to link
                    recovery.afterPortal()
                }
            }
        }
        portalView?.let { (page, link) ->
            key(link) {
                ManagedDashboard(palette, link,
                    onDismiss = { portalView = null; panel.refresh(scope) },
                    onRenew = { portalView = null; openInside(page) })
            }
        }
        val render: @Composable () -> Unit = {
            val status = panel.status
            if (client.current() && panel.visible) {
                val enabled = !panel.busy && phase == Lifecycle.State.RESUMED
                val preview = status?.models?.previewModel(panel.draftId, selected?.model)
                val switching = selected != null && preview != null && selected.model != preview.id
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = palette.surface,
                    border = BorderStroke(0.8.dp, palette.hairline),
                    modifier = Modifier.fillMaxWidth().testTag("managed-service"),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(color = palette.blueContainer, shape = RoundedCornerShape(12.dp)) {
                                Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                                    OrbitSparkleMark(20.dp, tint = palette.onBlueContainer)
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(solTr("codex go 官方模型服务", "codex go model service"),
                                    color = palette.ink, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold)
                                if (status != null) ManagedCredit(palette, status)
                            }
                            val refresh = solTr("刷新模型和额度", "Refresh models and credit")
                            IconButton(
                                enabled = enabled, onClick = { panel.refresh(scope) },
                                modifier = Modifier.testTag("managed-refresh").semantics { contentDescription = refresh },
                            ) {
                                OrbitIcon(OrbitIconKind.REFRESH, palette.ink2, 17.dp)
                            }
                        }

                        // ── Progress / Initial Account Verification State ──
                        if (panel.busy) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(CircleShape),
                                    color = palette.blue,
                                    trackColor = palette.blueContainer.copy(alpha = 0.45f),
                                )
                                if (status == null) {
                                    Text(
                                        text = solTr("正在核实账号状态…", "Checking your account…"),
                                        color = palette.ink2,
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                    )
                                }
                            }
                        }

                        // ── Graceful Error / Offline Recovery Banner ──
                        panel.problem?.let { issue ->
                            val problemMessage = when (issue) {
                                StatusProblem.NETWORK -> solTr("无法连接模型服务。请检查网络后刷新。", "Cannot reach the model service. Check your connection and retry.")
                                StatusProblem.TIMEOUT -> solTr("账号查询超时，请稍后刷新。", "The account check timed out. Refresh in a moment.")
                                StatusProblem.SECURE_CONNECTION -> solTr("无法建立安全连接，请检查网络和系统时间。", "Could not establish a secure connection. Check your network and device clock.")
                                StatusProblem.RATE_LIMIT -> solTr("查询过于频繁，请稍后刷新。", "Too many checks. Wait a moment before refreshing.")
                                StatusProblem.SERVER -> solTr("模型服务暂时繁忙，请稍后刷新。", "The model service is busy. Try again shortly.")
                                StatusProblem.RESPONSE -> solTr("账号信息格式异常，请刷新或检查应用更新。", "Unexpected account response. Refresh or check for an app update.")
                            }
                            ModelRecoveryBanner(
                                message = problemMessage,
                                palette = palette,
                                isWarning = true,
                                showRetry = true,
                                enabled = enabled,
                                onRetry = { panel.refresh(scope) },
                            )
                        }

                        panel.notice?.let { info ->
                            val noticeMessage = when (info) {
                                ModelNotice.CHANGED -> solTr("模型、价格或当前设置已变化。请重新核对后再选择。", "The model, pricing or current settings changed. Review before confirming again.")
                                ModelNotice.REFRESH -> solTr("暂时无法核实账号状态，请刷新。", "Refresh to verify your account.")
                                ModelNotice.VERIFY_ACTIVATION -> solTr("开通结果待确认，请刷新查看。", "Refresh to check activation.")
                                ModelNotice.RETRY_PORTAL -> solTr("未能打开 Sub2，请重试。", "Unable to open Sub2. Try again.")
                                ModelNotice.BALANCE -> solTr("可用余额不足，请查看 Sub2 账号。", "Check your available balance in Sub2.")
                                ModelNotice.SIGN_IN -> solTr("当前登录未通过验证，请重新登录后再试。", "This session could not be verified. Sign in again to continue.")
                            }
                            ModelRecoveryBanner(
                                message = noticeMessage,
                                palette = palette,
                                isWarning = info == ModelNotice.BALANCE || info == ModelNotice.SIGN_IN,
                                showRetry = info != ModelNotice.SIGN_IN && info != ModelNotice.CHANGED && info != ModelNotice.BALANCE,
                                enabled = enabled,
                                onRetry = { panel.refresh(scope) },
                            )
                        }

                        if (status != null) {
                            if (status.linked && status.allows(ModelPortalPage.DASHBOARD)) {
                                Surface(
                                    onClick = { openInside(ModelPortalPage.DASHBOARD) }, enabled = enabled,
                                    color = palette.blueContainer, shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().testTag("managed-dashboard"),
                                ) {
                                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        OrbitIcon(OrbitIconKind.HISTORY, palette.onBlueContainer, 20.dp)
                                        Column(Modifier.weight(1f)) {
                                            Text(solTr("Sub2 服务看板", "Sub2 dashboard"), color = palette.onBlueContainer,
                                                fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                            Text(solTr("用量趋势 · API 密钥 · 充值 · 邀请", "Usage · API keys · Top up · Invite"),
                                                color = palette.onBlueContainer, fontSize = 12.sp, lineHeight = 18.sp)
                                        }
                                        Text("›", color = palette.onBlueContainer, fontSize = 22.sp)
                                    }
                                }
                            }
                            ManagedModelPicker(palette, status.models, preview, selected, enabled) { id ->
                                panel.draftId = id.takeUnless { it == selected?.model }
                                if (panel.notice == ModelNotice.CHANGED) panel.notice = null
                            }
                            if (!status.linked) {
                                Text(solTr("无需 API 密钥。一次确认对话和未指定用途的模型与价格。", "Review chat and unassigned features together. No API key needed."),
                                    color = palette.ink2, fontSize = 13.sp, lineHeight = 19.sp)
                            }
                            if (preview?.canChoose == true && (!status.linked || (status.selectable && selected?.model != preview.id))) {
                                Button(
                                    enabled = enabled,
                                    onClick = {
                                        panel.confirm = ModelConfirmation(ModelSetupGuard(app), preview.takeIf { status.linked })
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("managed-use"),
                                ) {
                                    Text(when {
                                        !status.linked -> solTr("开通内置服务", "Activate service")
                                        switching -> solTr("切换到此模型", "Switch to this model")
                                        else -> solTr("用于对话", "Use for chat")
                                    }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (switching || (panel.draftId != null && preview == null)) {
                                TextButton(onClick = { panel.draftId = null }, enabled = enabled,
                                    modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                    Text(solTr("取消选择", "Cancel selection"), color = palette.ink2)
                                }
                            }
                        }
                        ManagedMediaCard(app, palette, client, status, enabled) { verified ->
                            if (panel.status === status && !panel.busy) panel.status = verified
                        }
                        if (status != null && status.linked) {
                            var showAccount by remember(status.creditAvailable) { mutableStateOf(!status.creditAvailable) }
                            val expandedState = if (showAccount) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
                            Surface(
                                onClick = { showAccount = !showAccount },
                                shape = RoundedCornerShape(14.dp),
                                color = palette.surfaceHigh,
                                modifier = Modifier.fillMaxWidth().semantics { stateDescription = expandedState }
                                    .testTag("managed-credit"),
                            ) {
                                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    OrbitIcon(OrbitIconKind.HISTORY, palette.ink2, 16.dp)
                                    Text(solTr("Sub2 余额与用量", "Sub2 credit and usage"),
                                        color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f))
                                    OrbitIcon(if (showAccount) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                                        palette.ink2, 15.dp)
                                }
                            }
                            if (showAccount) {
                                val pages = ModelPortalPage.entries.filter(status::allows)
                                if (pages.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            text = solTr("实际扣费和可用额度以 Sub2 为准。", "See Sub2 for final charges and credit."),
                                            color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp,
                                        )
                                        val noBrowser = solTr("无法打开 X，请搜索 @sqr5u4", "Could not open X. Search for @sqr5u4.")
                                        TextButton(onClick = {
                                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://x.com/sqr5u4"))) }
                                                .onFailure { Toast.makeText(context, noBrowser, Toast.LENGTH_LONG).show() }
                                        }) {
                                            Text(solTr("境外用户可用支付宝，先在 X 私信 @sqr5u4 确认金额和方式。请勿发送密码、密钥或验证码。",
                                                "Alipay outside China · Message @sqr5u4 on X first. Never share passwords, keys or verification codes."),
                                                fontSize = 13.sp, lineHeight = 19.sp)
                                        }
                                        pages.chunked(2).forEach { row ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                row.forEach { page ->
                                                    val isTopup = page == ModelPortalPage.PURCHASE || page == ModelPortalPage.TOPUP
                                                    OutlinedButton(
                                                        enabled = enabled,
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .heightIn(min = 44.dp),
                                                        shape = RoundedCornerShape(13.dp),
                                                        border = BorderStroke(
                                                            width = 0.85.dp,
                                                            color = if (isTopup) palette.blue.copy(alpha = 0.42f) else palette.hairline,
                                                        ),
                                                        colors = ButtonDefaults.outlinedButtonColors(
                                                            containerColor = if (isTopup) {
                                                                palette.blueContainer.copy(alpha = if (palette.isDark) 0.42f else 0.56f)
                                                            } else {
                                                                palette.surfaceHigh.copy(alpha = 0.68f)
                                                            },
                                                            contentColor = if (isTopup) palette.onBlueContainer else palette.ink,
                                                        ),
                                                        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 9.dp),
                                                        onClick = {
                                                            if (page != ModelPortalPage.DASHBOARD) openInside(page)
                                                            else panel.act(scope, ModelNotice.RETRY_PORTAL) {
                                                                client.openPortal(page, status) { link ->
                                                                    if (lifecycle.currentState != Lifecycle.State.RESUMED || !client.current())
                                                                        throw ModelServiceUnavailable()
                                                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                                                        .addCategory(Intent.CATEGORY_BROWSABLE)
                                                                        .addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                                                                    context.startActivity(intent)
                                                                    recovery.afterPortal()
                                                                }
                                                            }
                                                        },
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        ) {
                                                            Text(
                                                                text = when (page) {
                                                                    ModelPortalPage.DASHBOARD -> solTr("浏览器打开", "Web fallback")
                                                                    ModelPortalPage.PURCHASE -> solTr("充值", "Top up")
                                                                    ModelPortalPage.ORDERS -> solTr("订单", "Orders")
                                                                    ModelPortalPage.USAGE -> solTr("用量", "Usage")
                                                                    ModelPortalPage.TOPUP -> solTr("充值 · 人工核账", "Top up · Manual verification")
                                                                },
                                                                modifier = Modifier.weight(1f),
                                                                fontSize = 13.sp,
                                                                lineHeight = 17.sp,
                                                                fontWeight = if (isTopup) FontWeight.SemiBold else FontWeight.Medium,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                            OrbitIcon(
                                                                kind = OrbitIconKind.POP_OUT,
                                                                tint = LocalContentColor.current.copy(alpha = 0.72f),
                                                                size = 13.dp,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (status.allows(ModelPortalPage.TOPUP)) {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = palette.surfaceHigh.copy(alpha = 0.58f),
                                                border = BorderStroke(0.6.dp, palette.hairline),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(
                                                    text = solTr(
                                                        "付款后将打码截图和 Sub2 用户编号发给 QQ 1462254559，核实到账后人工加额度，不自动续费。",
                                                        "After paying, send a redacted screenshot and your Sub2 user ID to QQ 1462254559. Credit is added manually after payment is verified. No auto-renewal.",
                                                    ),
                                                    color = palette.ink2,
                                                    fontSize = 12.sp,
                                                    lineHeight = 18.sp,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                                )
                                            }
                                        } else if (status.allows(ModelPortalPage.PURCHASE)) {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = palette.surfaceHigh.copy(alpha = 0.58f),
                                                border = BorderStroke(0.6.dp, palette.hairline),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(
                                                    text = solTr(
                                                        "充值为单次支付，不自动续费。请在 Sub2 收银台确认实付币种和最终到账金额。",
                                                        "Top-ups are one-time payments with no automatic renewal. Check the payment currency and final credit at Sub2 checkout.",
                                                    ),
                                                    color = palette.ink2,
                                                    fontSize = 12.sp,
                                                    lineHeight = 18.sp,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    Text(
                                        text = solTr("额度和价格以 Sub2 服务页面为准。", "See Sub2 for current credit and pricing."),
                                        color = palette.ink2,
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                    )
                                }

                                status.sub2UserId?.let { id ->
                                    val copied = solTr("已复制编号", "ID copied")
                                    val failed = solTr("复制失败，请重试", "Could not copy the ID. Try again.")
                                    var idCopied by remember(id) { mutableStateOf(false) }
                                    LaunchedEffect(idCopied) {
                                        if (idCopied) {
                                            delay(1800)
                                            idCopied = false
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = palette.surfaceHigh.copy(alpha = 0.72f),
                                        border = BorderStroke(0.7.dp, palette.hairline),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = solTr("Sub2 用户编号", "Sub2 user ID"),
                                                    color = palette.ink3,
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = palette.surface,
                                                    border = BorderStroke(0.6.dp, palette.hairline),
                                                ) {
                                                    Text(
                                                        text = id.toString(),
                                                        color = palette.ink,
                                                        fontSize = 13.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        fontFamily = FontFamily.Monospace,
                                                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                            Surface(
                                                enabled = enabled,
                                                onClick = {
                                                    val ok = runCatching {
                                                        status.copyUserId({
                                                            client.current() && panel.status === status &&
                                                                lifecycle.currentState == Lifecycle.State.RESUMED
                                                        }) { digits ->
                                                            val clip = ClipData.newPlainText("Sub2 ID", digits)
                                                            if (Build.VERSION.SDK_INT >= 24) {
                                                                clip.description.extras = PersistableBundle().apply {
                                                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                                                }
                                                            }
                                                            checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                                                        }
                                                    }.isSuccess
                                                    if (ok) idCopied = true
                                                    if (!ok || Build.VERSION.SDK_INT < 33)
                                                        Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
                                                },
                                                shape = CircleShape,
                                                color = if (idCopied) palette.greenSoft else palette.surface,
                                                border = BorderStroke(
                                                    0.7.dp,
                                                    if (idCopied) palette.green.copy(alpha = 0.40f) else palette.hairline,
                                                ),
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .heightIn(min = 34.dp)
                                                        .padding(horizontal = 11.dp, vertical = 6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                ) {
                                                    OrbitIcon(
                                                        kind = if (idCopied) OrbitIconKind.CHECK else OrbitIconKind.COPY,
                                                        tint = if (idCopied) palette.green else palette.blue,
                                                        size = 14.dp,
                                                    )
                                                    Text(
                                                        text = if (idCopied) solTr("已复制", "Copied") else solTr("复制编号", "Copy ID"),
                                                        color = if (idCopied) palette.green else palette.ink,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            SolExternalKeysCard(app = app, palette = palette)
                            if (selected != null && preview?.id == selected.model && preview.canChoose && status.selectable) {
                                ModelTaskSample(palette, enabled)
                            }
                        }
                    }
                }

                val action = panel.confirm
                if (action != null && enabled && status != null) {
                    val linking = !status.linked
                    val model = action.model ?: preview?.takeIf { linking && it.canChoose }
                    val media = rememberChatMedia(app, status)
                    var includeMedia by remember(action) { mutableStateOf(true) }
                    val proposal = media.forChat(includeMedia && model != null)
                    AlertDialog(
                        onDismissRequest = { panel.confirm = null },
                        shape = RoundedCornerShape(22.dp),
                        containerColor = palette.sheetBg,
                        title = {
                            Text(if (linking) solTr("开通 codex go 模型服务", "Activate codex go model service")
                                else solTr("确认模型与价格", "Review models and rates"),
                                color = palette.ink, fontWeight = FontWeight.SemiBold)
                        },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (linking) {
                                    Text(solTr(
                                        "开通后，当前账号将使用同一余额结算所选服务。",
                                        "Selected services share this account's balance after activation.",
                                    ), color = palette.ink2, lineHeight = 21.sp)
                                }
                                if (model != null) {
                                    ManagedModelInfo(palette, model)
                                    HorizontalDivider(color = palette.hairline)
                                    ChatMediaConsent(palette, media, includeMedia, enabled) { includeMedia = it }
                                    BuiltInBillingNotice(palette)
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                ),
                                onClick = {
                                    panel.confirm = null
                                    if (!action.route.current() || !client.current() || status.linked != (action.model != null)) {
                                        panel.notice = ModelNotice.CHANGED
                                    } else if (model == null) {
                                        panel.act(scope, ModelNotice.VERIFY_ACTIVATION) { this.status = client.activate() }
                                    } else {
                                        panel.act(scope, if (linking) ModelNotice.VERIFY_ACTIVATION else ModelNotice.REFRESH) {
                                            val verified = if (linking) client.activate() else client.status()
                                            this.status = verified
                                            when {
                                                !verified.linked || !verified.models.stillOffers(model) ||
                                                    !action.route.current() || !client.current() ||
                                                    lifecycle.currentState != Lifecycle.State.RESUMED -> notice = ModelNotice.CHANGED
                                                !verified.selectable -> notice = ModelNotice.BALANCE
                                                !applyChatSelection(app, verified, proposal,
                                                    current = { action.route.current() && client.current() &&
                                                        lifecycle.currentState == Lifecycle.State.RESUMED },
                                                    select = { select(client.selection(verified, model.id)) },
                                                ) -> notice = ModelNotice.CHANGED
                                                else -> draftId = null
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("managed-confirm"),
                            ) {
                                Text(when {
                                    model == null -> solTr("确认开通", "Activate")
                                    linking -> solTr("同意开通并启用", "Agree, activate and use")
                                    proposal != null -> solTr("同意并自动配置", "Agree and set up")
                                    else -> solTr("同意并使用", "Agree and use")
                                })
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { panel.confirm = null }) {
                                Text(solTr("取消", "Cancel"))
                            }
                        },
                    )
                }
            }
        }
        render
    }
}

@Composable
private fun ModelRecoveryBanner(
    message: String,
    palette: OrbitPalette,
    isWarning: Boolean,
    showRetry: Boolean,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    val container = if (isWarning) palette.amberSoft else palette.blueContainer.copy(alpha = 0.65f)
    val accent = if (isWarning) palette.amber else palette.blue
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = container,
        border = BorderStroke(0.8.dp, accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = message,
                color = palette.ink,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f),
            )
            if (showRetry) {
                Surface(
                    enabled = enabled,
                    onClick = onRetry,
                    shape = CircleShape,
                    color = palette.surface,
                    border = BorderStroke(0.7.dp, accent.copy(alpha = 0.42f)),
                ) {
                    Text(
                        text = solTr("立即重试", "Retry"),
                        color = if (enabled) accent else palette.ink3,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ManagedCredit(palette: OrbitPalette, status: ModelServiceStatus) {
    val amount = status.balanceUsd?.takeIf { status.linked && !status.trialOnly && !status.hideBalance }
    val balance = amount?.let { if (it.startsWith("-")) "-$" + it.removePrefix("-") else "$$it" }
    val label = when {
        !status.linked -> solTr("使用当前账号开通", "Activate with your account")
        balance != null && !status.creditAvailable -> solTr("余额 $balance · 暂不可用", "Balance $balance · Unavailable")
        balance != null -> solTr("余额 $balance", "Balance $balance")
        status.creditAvailable -> solTr("额度可用", "Credit available")
        else -> solTr("暂无可用额度", "No credit available")
    }
    Text(label, color = when {
        !status.linked -> palette.ink2
        status.creditAvailable -> palette.green
        else -> palette.amber
    }, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
}

@Composable
private fun ModelTaskSample(palette: OrbitPalette, enabled: Boolean) {
    val context = LocalContext.current
    val sample = solTr(
        "请把这份晨会记录整理成三行待办表，列出任务、负责人和截止时间，缺失项写“待确认”。小林周三前交初稿，小周负责校对，周五发布。",
        "Turn these meeting notes into a three-row table with task, owner and deadline. Mark missing details as TBD. Lin will draft by Wednesday. Zhou will proofread. Publish on Friday.",
    )
    val copied = solTr("已复制，回到对话粘贴即可", "Copied. Paste it in chat.")
    val failed = solTr("复制失败，请重试。", "Could not copy. Try again.")
    var justCopied by remember { mutableStateOf(false) }
    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(1800)
            justCopied = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        OutlinedButton(
            enabled = enabled,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(
                0.8.dp,
                if (justCopied) palette.green.copy(alpha = 0.45f) else palette.hairline,
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = palette.surface,
                contentColor = if (justCopied) palette.green else palette.ink,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp),
            onClick = {
                val ok = runCatching {
                    checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        .setPrimaryClip(ClipData.newPlainText("codex go", sample))
                }.isSuccess
                if (ok) justCopied = true
                if (!ok || Build.VERSION.SDK_INT < 33)
                    Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
            },
        ) {
            OrbitIcon(
                kind = if (justCopied) OrbitIconKind.CHECK else OrbitIconKind.COPY,
                tint = LocalContentColor.current,
                size = 15.dp,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (justCopied) solTr("已复制", "Copied") else solTr("复制试用任务", "Copy a sample task"),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        Text(
            text = solTr(
                "试试把晨会记录整理成待办表。回到对话粘贴，发送后才会使用额度。",
                "Turn meeting notes into a task list. Paste it in chat. Credit is used only when you send it.",
            ),
            color = palette.ink2,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

// Observe network edges while the sheet is in the foreground. Never gate a manual
// check on Android's connectivity probe, which may be unavailable on a working VPN.
private fun modelNetworkRecoveries(context: Context) = callbackFlow<Unit> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        close()
        return@callbackFlow
    }
    fun usable(caps: NetworkCapabilities?) =
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
    val initial = runCatching { manager.activeNetwork }.getOrNull()
    val networks = ModelNetworkRecovery(initial, usable(initial?.let {
        runCatching { manager.getNetworkCapabilities(it) }.getOrNull()
    }))
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = networks.available(network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (networks.changed(network, usable(caps))) trySend(Unit)
        }
        override fun onLost(network: Network) = networks.lost(network)
    }
    if (runCatching { manager.registerDefaultNetworkCallback(callback) }.isFailure) {
        close()
        return@callbackFlow
    }
    awaitClose { runCatching { manager.unregisterNetworkCallback(callback) } }
}.conflate().flowOn(Dispatchers.IO)

private class ModelPanel(private val app: SolNextApp, private val client: SolModelServiceClient) {
    var visible by mutableStateOf(true)
    var busy by mutableStateOf(false)
    var status by mutableStateOf<ModelServiceStatus?>(null)
    var confirm by mutableStateOf<ModelConfirmation?>(null)
    var draftId by mutableStateOf<String?>(null)
    var notice by mutableStateOf<ModelNotice?>(null)
    var problem by mutableStateOf<StatusProblem?>(null)
    val recovery = ModelStatusRecovery()

    fun resume(scope: CoroutineScope) {
        if (!busy && recovery.onResume()) refresh(scope, automatic = true)
    }

    fun reconnected(scope: CoroutineScope) {
        if (!busy && recovery.onReconnect()) refresh(scope, automatic = true)
    }

    fun refresh(scope: CoroutineScope, automatic: Boolean = false) {
        if (busy || !client.current()) return
        if (!automatic) recovery.reset()
        act(scope, ModelNotice.REFRESH) {
            status = client.status()
            visible = true
        }
    }

    fun act(scope: CoroutineScope, failure: ModelNotice, block: suspend ModelPanel.() -> Unit) {
        if (busy || !client.current()) return
        val priorSelection = app.activeManagedModel()
        fun invalidate(login: Boolean) {
            if (!client.current()) return
            recovery.reset()
            status = null
            visible = login
            notice = if (login) ModelNotice.SIGN_IN else null
            priorSelection?.let(app::clearManagedModel)
        }
        busy = true
        confirm = null
        notice = null
        problem = null
        scope.launch {
            try {
                block()
                if (failure != ModelNotice.RETRY_PORTAL) recovery.reset()
                if (client.current() && status?.linked == false) priorSelection?.let(app::clearManagedModel)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (denied: ModelServiceDenied) {
                if (!denied.needsLogin && failure == ModelNotice.RETRY_PORTAL) notice = failure
                else invalidate(denied.needsLogin)
            }
            catch (_: ModelServiceOfferChanged) { invalidate(false) }
            catch (failed: ModelStatusFailure) {
                status = null
                problem = failed.problem
                recovery.onFailure(failed.problem)
            }
            catch (_: Exception) {
                if (failure != ModelNotice.RETRY_PORTAL) status = null
                notice = failure
            }
            finally { busy = false }
        }
    }
}
