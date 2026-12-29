// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.solAnimationsOff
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.util.Locale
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

private enum class ModelConfirmation { ACTIVATE, SELECT }
private enum class ModelNotice { REFRESH, VERIFY_ACTIVATION, RETRY_PORTAL, BALANCE, SIGN_IN }

@Composable
internal fun BuiltInBillingNotice(palette: OrbitPalette) {
    Text(
        text = solTr(
            "内置模型对话按用量计费。搜索、语音等功能继续免费。",
            "Built-in model chats are billed by usage. Search and voice remain free.",
        ),
        modifier = Modifier.fillMaxWidth(),
        color = palette.ink2,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    )
}

private data class ServiceStatusBadgeSpec(
    val label: String,
    val containerColor: Color,
    val contentColor: Color,
    val borderColor: Color,
    val showDot: Boolean = true,
)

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
        val render: @Composable () -> Unit = {
            val status = panel.status
            if (client.current() && panel.visible) {
                val enabled = !panel.busy && phase == Lifecycle.State.RESUMED
                val showBillingNotice = status != null && (!status.linked || status.trialOnly) &&
                    (selected != null || ai.sol.next.os.SolPermissionBootstrap.mobileChatModel(app).isBlank())
                val cardBorder = if (selected != null) {
                    BorderStroke(1.dp, palette.green.copy(alpha = if (palette.isDark) 0.50f else 0.42f))
                } else {
                    BorderStroke(0.8.dp, palette.hairline)
                }
                val badge: ServiceStatusBadgeSpec? = when {
                    selected != null -> ServiceStatusBadgeSpec(
                        label = solTr("已用于对话 ✓", "Active for chat ✓"),
                        containerColor = palette.greenSoft,
                        contentColor = palette.green,
                        borderColor = palette.green.copy(alpha = 0.35f),
                        showDot = false,
                    )
                    status != null && !status.linked -> ServiceStatusBadgeSpec(
                        label = solTr("待开通", "Not activated"),
                        containerColor = palette.surfaceHigh,
                        contentColor = palette.ink2,
                        borderColor = palette.hairline,
                    )
                    status != null && status.creditAvailable -> ServiceStatusBadgeSpec(
                        label = solTr("额度可用", "Credit available"),
                        containerColor = palette.blueContainer,
                        contentColor = palette.onBlueContainer,
                        borderColor = palette.blue.copy(alpha = 0.28f),
                    )
                    status != null -> ServiceStatusBadgeSpec(
                        label = solTr("额度已用完", "Credit depleted"),
                        containerColor = palette.amberSoft,
                        contentColor = palette.amber,
                        borderColor = palette.amber.copy(alpha = 0.35f),
                    )
                    else -> null
                }

                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = palette.surface,
                    border = cardBorder,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // ── Flagship Header: Brand Mark + Title + Status Badge Pill + Refresh ──
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SolServiceBrandBadge(
                                brandId = "deepseek",
                                size = 40.dp,
                                isDark = palette.isDark,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = solTr("codex go 官方模型服务", "codex go official model service"),
                                    color = palette.ink3,
                                    fontSize = 11.5.sp,
                                    lineHeight = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = SolModelServiceProtocol.DISPLAY_MODEL,
                                    color = palette.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.5.sp,
                                    lineHeight = 21.sp,
                                )
                                badge?.let { pill ->
                                    Surface(
                                        shape = CircleShape,
                                        color = pill.containerColor,
                                        border = BorderStroke(0.6.dp, pill.borderColor),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            if (pill.showDot) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(pill.contentColor),
                                                )
                                            }
                                            Text(
                                                text = pill.label,
                                                color = pill.contentColor,
                                                fontSize = 11.5.sp,
                                                lineHeight = 15.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                            Surface(
                                onClick = { panel.refresh(scope) },
                                enabled = enabled,
                                shape = CircleShape,
                                color = palette.surfaceHigh,
                                border = BorderStroke(0.7.dp, palette.hairline),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .heightIn(min = 34.dp)
                                        .padding(horizontal = 11.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    OrbitIcon(
                                        kind = OrbitIconKind.REFRESH,
                                        tint = if (enabled) palette.ink2 else palette.ink3.copy(alpha = 0.5f),
                                        size = 14.dp,
                                    )
                                    Text(
                                        text = solTr("刷新", "Refresh"),
                                        color = if (enabled) palette.ink else palette.ink3.copy(alpha = 0.5f),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                }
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
                                showRetry = info != ModelNotice.SIGN_IN,
                                enabled = enabled,
                                onRetry = { panel.refresh(scope) },
                            )
                        }

                        if (status != null && !status.linked) {
                            // ── Unlinked Flow: Value & Benchmarks First, Then Crisp Activation Hero ──
                            ModelServiceOffer(palette)
                            ModelBenchmarks(palette)
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = palette.surfaceHigh,
                                border = BorderStroke(0.7.dp, palette.hairline),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (showBillingNotice) BuiltInBillingNotice(palette)
                                    Text(
                                        text = solTr(
                                            "手机上无需自备密钥。首次充值核实到账后，可在这里创建独立 API 密钥。",
                                            "No key needed on your phone. Once your first top-up is verified, you can create a separate API key here.",
                                        ),
                                        color = palette.ink2,
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                    )
                                    Button(
                                        enabled = enabled,
                                        onClick = { panel.confirm = ModelConfirmation.ACTIVATE },
                                        shape = RoundedCornerShape(14.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.blue,
                                            contentColor = palette.onBlue,
                                            disabledContainerColor = palette.blue.copy(alpha = 0.35f),
                                            disabledContentColor = palette.onBlue.copy(alpha = 0.65f),
                                        ),
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp),
                                    ) {
                                        OrbitSparkleMark(size = 15.dp, tint = LocalContentColor.current)
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = solTr("开通体验", "Get started"),
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        } else if (status != null) {
                            // ── Linked Flow: 1. Hero Status & Balance Card ──
                            val exactBalance = if (!status.trialOnly && !status.hideBalance) status.balanceUsd else null
                            val heroBg = when {
                                selected != null -> palette.greenSoft.copy(alpha = if (palette.isDark) 0.50f else 0.72f)
                                !status.creditAvailable -> palette.amberSoft.copy(alpha = if (palette.isDark) 0.42f else 0.62f)
                                else -> palette.surfaceHigh
                            }
                            val heroBorder = when {
                                selected != null -> palette.green.copy(alpha = 0.36f)
                                !status.creditAvailable -> palette.amber.copy(alpha = 0.35f)
                                else -> palette.hairline
                            }

                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = heroBg,
                                border = BorderStroke(0.8.dp, heroBorder),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (exactBalance != null) {
                                        val formattedAmount = if (exactBalance.startsWith("-")) {
                                            "-$" + exactBalance.removePrefix("-")
                                        } else {
                                            "$$exactBalance"
                                        }
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = solTr("账号余额（USD）", "Account balance (USD)"),
                                                color = palette.ink2,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = formattedAmount,
                                                color = palette.ink,
                                                fontSize = 28.sp,
                                                lineHeight = 34.sp,
                                                fontWeight = FontWeight.Bold,
                                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                            )
                                        }
                                    } else {
                                        val creditHeadline = if (status.creditAvailable) {
                                            solTr("额度可用", "Credit available")
                                        } else {
                                            solTr("暂无可用额度", "No credit available")
                                        }
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = solTr("当前额度状态", "Credit status"),
                                                color = palette.ink2,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = creditHeadline,
                                                color = palette.ink,
                                                fontSize = 19.sp,
                                                lineHeight = 25.sp,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                        if (showBillingNotice) BuiltInBillingNotice(palette)
                                    }

                                    if (selected != null) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = palette.green.copy(alpha = if (palette.isDark) 0.22f else 0.14f),
                                            border = BorderStroke(0.6.dp, palette.green.copy(alpha = 0.36f)),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                OrbitIcon(OrbitIconKind.CHECK, palette.green, 16.dp)
                                                Text(
                                                    text = solTr("当前已用于对话", "Active for chat"),
                                                    color = palette.green,
                                                    fontSize = 13.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                        if (status.selectable) {
                                            ModelTaskSample(palette, enabled)
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                enabled = phase == Lifecycle.State.RESUMED,
                                                onClick = { app.clearManagedModel(selected) },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    text = solTr("切回自有模型", "Switch back to my own model"),
                                                    color = palette.ink2,
                                                    fontSize = 12.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                            }
                                        }
                                    } else if (status.selectable) {
                                        Button(
                                            enabled = enabled,
                                            onClick = { panel.confirm = ModelConfirmation.SELECT },
                                            shape = RoundedCornerShape(14.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = palette.blue,
                                                contentColor = palette.onBlue,
                                                disabledContainerColor = palette.blue.copy(alpha = 0.35f),
                                                disabledContentColor = palette.onBlue.copy(alpha = 0.65f),
                                            ),
                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp),
                                        ) {
                                            OrbitSparkleMark(size = 15.dp, tint = LocalContentColor.current)
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = solTr("一键用于对话", "Use for chat"),
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    } else {
                                        Text(
                                            text = solTr(
                                                "额度不足，可前往下方 Sub2 查看或充值。",
                                                "Credit is low. Check or top up in Sub2 below.",
                                            ),
                                            color = palette.ink2,
                                            fontSize = 12.5.sp,
                                            lineHeight = 18.sp,
                                        )
                                    }
                                }
                            }

                            // ── Linked Flow: 2. Structured 2-Column Sub2 Portal Action Grid ──
                            val pages = ModelPortalPage.entries.filter(status::allows)
                            if (pages.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = solTr("Sub2 账户与额度管理", "Sub2 account & credit"),
                                            color = palette.ink,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = solTr("额度和价格以 Sub2 服务页面为准。", "See Sub2 for current credit and pricing."),
                                            color = palette.ink3,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                        )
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
                                                        panel.act(scope, ModelNotice.RETRY_PORTAL) {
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
                                                                ModelPortalPage.DASHBOARD -> solTr("额度与优惠", "Credit & offers")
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

                            // ── Linked Flow: 3. Clean Sub2 User ID Pill Row ──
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

                            // ── Linked Flow: 4. External API Keys Section ──
                            SolExternalKeysCard(app = app, palette = palette)

                            // ── Linked Flow: 5. Enhanced Value & Benchmarks ──
                            ModelServiceOffer(palette)
                            ModelBenchmarks(palette)
                        }
                    }
                }

                val action = panel.confirm
                if (action != null && enabled && status != null) {
                    val activate = action == ModelConfirmation.ACTIVATE
                    AlertDialog(
                        onDismissRequest = { panel.confirm = null },
                        shape = RoundedCornerShape(22.dp),
                        title = {
                            Text(
                                text = if (activate) solTr("开通 codex go 模型服务", "Activate codex go model service")
                                else solTr("切换对话模型", "Switch chat model"),
                                fontWeight = FontWeight.SemiBold,
                            )
                        },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (activate) BuiltInBillingNotice(palette)
                                Text(
                                    text = if (activate) solTr(
                                        "开通后，当前登录账号将绑定新建的 Sub2 账号。Sub2 管理额度和优惠并负责结算。是否用于对话由你决定。",
                                        "A new Sub2 account will be linked to this login. Sub2 manages credit, offers and billing. You choose whether to use it for chat.",
                                    ) else solTr(
                                        "切换到 DeepSeek V4.1 Flash 1214 后，请求会转发给模型提供方处理，可能包含对话、附件、工具结果或任务截图。费用由 Sub2 结算。",
                                        "Use DeepSeek V4.1 Flash 1214. Messages, attachments, tool results and task screenshots may be forwarded to the model provider. Sub2 handles billing.",
                                    ),
                                    lineHeight = 21.sp,
                                )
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
                                    if (activate) {
                                        panel.act(scope, ModelNotice.VERIFY_ACTIVATION) { this.status = client.activate() }
                                    } else {
                                        val before = app.managedModelChoice.value
                                        panel.act(scope, ModelNotice.REFRESH) {
                                            val verified = client.status()
                                            this.status = verified
                                            if (!verified.selectable) notice = ModelNotice.BALANCE
                                            else if (app.managedModelChoice.value === before && !select(client.selection(verified)))
                                                throw ModelServiceDenied()
                                        }
                                    }
                                },
                            ) {
                                Text(if (activate) solTr("确认开通", "Activate") else solTr("同意并使用", "Agree and use"))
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

/** A dated comparison, independent of the account's trial credit and current balance. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelServiceOffer(palette: OrbitPalette) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val disclosure = if (expanded) solTr("收起价格对比", "Hide rate comparison")
        else solTr("查看价格对比", "Compare rates")
    val state = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(16.dp),
        color = palette.blueContainer,
        contentColor = palette.onBlueContainer,
        border = BorderStroke(0.7.dp, palette.blue.copy(alpha = if (palette.isDark) 0.32f else 0.18f)),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { stateDescription = state },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = palette.blue,
                ) {
                    Text(
                        text = solTr("省 62.5%", "Save 62.5%"),
                        color = palette.onBlue,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = palette.blue.copy(alpha = if (palette.isDark) 0.28f else 0.16f),
                ) {
                    Text(
                        text = solTr("省 25%", "Save 25%"),
                        color = palette.onBlueContainer,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = palette.surface.copy(alpha = if (palette.isDark) 0.26f else 0.62f),
                ) {
                    Text(
                        text = solTr("全天同价", "Flat rate 24/7"),
                        color = palette.onBlueContainer,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
            }
            Text(
                text = solTr("一份余额，手机和外部工具都能用", "One balance for your phone and other tools"),
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = solTr(
                    "全天同价。比 DeepSeek 官方空闲价省 25%，高峰价省 62.5%。",
                    "One rate all day. Save 25% off DeepSeek’s off-peak price and 62.5% off its peak price.",
                ),
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = palette.onBlueContainer.copy(alpha = 0.16f))
                    Text(
                        text = solTr(
                            "按 DeepSeek 同模型官方人民币 Token 单价比较",
                            "Compared with DeepSeek’s official CNY token rates for the same model",
                        ),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.surface.copy(alpha = if (palette.isDark) 0.24f else 0.62f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = solTr("官方空闲价 0.75× · 省 25%", "Off-peak 0.75× · Save 25%"),
                                fontSize = 13.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                            )
                            Text(
                                text = solTr("官方高峰价 0.375× · 省 62.5%", "Peak 0.375× · Save 62.5%"),
                                fontSize = 13.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                            )
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "$disclosure · 2026-12-16",
                    modifier = Modifier.weight(1f),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                )
                OrbitIcon(
                    if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    palette.onBlueContainer,
                    16.dp,
                )
            }
        }
    }
}

private data class ModelBenchmarkMetric(
    val name: String,
    val currentLabel: String,
    val previousLabel: String,
    val currentScore: Float,
    val previousScore: Float,
)

private val flashBenchmarks = listOf(
    ModelBenchmarkMetric("Terminal Bench 4.1", "61.1", "38.9", 61.1f, 38.9f),
    ModelBenchmarkMetric("Terminal Bench Science 0.1", "46.5", "11.3", 46.5f, 11.3f),
    ModelBenchmarkMetric("SWE-sweep", "13.1", "4.9", 13.1f, 4.9f),
    ModelBenchmarkMetric("OSWorld V2.1", "83.3", "74.9", 83.3f, 74.9f),
    ModelBenchmarkMetric("THU-ResearchMath", "65.7", "42.7", 65.7f, 42.7f),
)

@Composable
private fun ModelBenchmarks(palette: OrbitPalette) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val state = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    val context = LocalContext.current
    val reduceMotion = remember(context) { solAnimationsOff(context) }

    Column(Modifier.fillMaxWidth()) {
        Surface(
            onClick = { expanded = !expanded },
            shape = RoundedCornerShape(14.dp),
            color = palette.surfaceHigh,
            contentColor = palette.ink,
            border = BorderStroke(0.7.dp, palette.hairline),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { stateDescription = state },
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OrbitSparkleMark(size = 14.dp, tint = palette.blue)
                Text(
                    text = solTr("1214 和 1017 的五项基准对比", "1214 vs 1017 · 5 benchmarks"),
                    modifier = Modifier.weight(1f),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OrbitIcon(
                    if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    palette.ink2,
                    16.dp,
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            var revealed by remember { mutableStateOf(reduceMotion) }
            LaunchedEffect(Unit) { revealed = true }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = solTr(
                        "1214 分数来自 DeepSeek 官方更新，1017 分数来自项目方提供的参考截图。这些分数并非手机实测结果。",
                        "DeepSeek published the 1214 scores. The 1017 scores come from a reference screenshot supplied by the project team. Neither set measures performance on a phone.",
                    ),
                    color = palette.ink2,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.blue),
                        )
                        Text(
                            text = "1214",
                            color = palette.blue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.ink3.copy(alpha = 0.55f)),
                        )
                        Text(
                            text = "1017",
                            color = palette.ink2,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                }
                for (metric in flashBenchmarks) {
                    val delta = String.format(Locale.US, "+%.1f", metric.currentScore - metric.previousScore)
                    val currentFraction by animateFloatAsState(
                        targetValue = if (revealed) (metric.currentScore / 100f).coerceIn(0.02f, 1f) else 0f,
                        animationSpec = if (reduceMotion) snap() else tween(320, easing = FastOutSlowInEasing),
                        label = "bench_1214_${metric.name}",
                    )
                    val previousFraction by animateFloatAsState(
                        targetValue = if (revealed) (metric.previousScore / 100f).coerceIn(0.02f, 1f) else 0f,
                        animationSpec = if (reduceMotion) snap() else tween(320, easing = FastOutSlowInEasing),
                        label = "bench_1017_${metric.name}",
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = palette.surfaceHigh.copy(alpha = 0.58f),
                        border = BorderStroke(0.6.dp, palette.hairline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = true) {},
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = metric.name,
                                    color = palette.ink,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = palette.greenSoft,
                                ) {
                                    Text(
                                        text = delta,
                                        color = palette.green,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            // 1214 accent bar
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "1214",
                                    color = palette.blue,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.widthIn(min = 34.dp),
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(8.dp)
                                        .clip(CircleShape)
                                        .background(palette.blueContainer.copy(alpha = if (palette.isDark) 0.45f else 0.70f)),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(currentFraction)
                                            .clip(CircleShape)
                                            .background(palette.blue),
                                    )
                                }
                                Text(
                                    text = metric.currentLabel,
                                    color = palette.blue,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.End,
                                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.widthIn(min = 38.dp),
                                )
                            }
                            // 1017 muted reference bar
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "1017",
                                    color = palette.ink3,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.widthIn(min = 34.dp),
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(6.dp)
                                        .clip(CircleShape)
                                        .background(palette.hairline.copy(alpha = if (palette.isDark) 0.55f else 0.65f)),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(previousFraction)
                                            .clip(CircleShape)
                                            .background(palette.ink3.copy(alpha = 0.58f)),
                                    )
                                }
                                Text(
                                    text = metric.previousLabel,
                                    color = palette.ink2,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.End,
                                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.widthIn(min = 38.dp),
                                )
                            }
                        }
                    }
                }
                Text(
                    text = solTr(
                        "1214 的编程评测使用 Claude Code 框架。OSWorld 采用官方 82 题离线子集，THU-ResearchMath 采用清华大学的 65 题私有测试集。",
                        "For 1214, coding tests used Claude Code. OSWorld used the official 82-task offline subset. THU-ResearchMath used a private set of 65 problems from Tsinghua University.",
                    ),
                    color = palette.ink2,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
                val language = if (LocalSolLanguage.current.code.startsWith("zh")) "zh" else "en"
                val failed = solTr("无法打开说明，请检查浏览器。", "Could not open the details. Check your browser.")
                OutlinedButton(
                    onClick = {
                        val link = Uri.parse("https://solnext.app/model-pricing.html?lang=$language#benchmarks")
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE))
                        }.onFailure { Toast.makeText(context, failed, Toast.LENGTH_SHORT).show() }
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.7.dp, palette.hairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp),
                ) {
                    Text(
                        text = solTr("查看完整说明和来源", "View methodology and sources"),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.width(6.dp))
                    OrbitIcon(OrbitIconKind.POP_OUT, LocalContentColor.current, 13.dp)
                }
            }
        }
    }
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
