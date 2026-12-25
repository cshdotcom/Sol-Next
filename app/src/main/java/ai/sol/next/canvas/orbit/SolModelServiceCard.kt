// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

private enum class ModelConfirmation { ACTIVATE, SELECT }
private enum class ModelNotice { REFRESH, VERIFY_ACTIVATION, RETRY_PORTAL, BALANCE, SIGN_IN }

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
                Surface(
                    shape = RoundedCornerShape(18.dp), color = palette.surface,
                    border = BorderStroke(0.7.dp, palette.hairline), modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(SolModelServiceProtocol.DISPLAY_MODEL, Modifier.weight(1f),
                                color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            TextButton(enabled = enabled, onClick = { panel.refresh(scope) }) {
                                Text(solTr("刷新", "Refresh"))
                            }
                        }
                        if (panel.busy) {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue)
                            if (status == null)
                                Text(solTr("正在核实账号状态…", "Checking your account…"), color = palette.ink2, fontSize = 13.sp)
                        }
                        panel.problem?.let { issue ->
                            Text(when (issue) {
                                StatusProblem.NETWORK -> solTr("无法连接模型服务。请检查网络后刷新。", "Cannot reach the model service. Check your connection and retry.")
                                StatusProblem.TIMEOUT -> solTr("账号查询超时，请稍后刷新。", "The account check timed out. Refresh in a moment.")
                                StatusProblem.SECURE_CONNECTION -> solTr("无法建立安全连接，请检查网络和系统时间。", "Could not establish a secure connection. Check your network and device clock.")
                                StatusProblem.RATE_LIMIT -> solTr("查询过于频繁，请稍后刷新。", "Too many checks. Wait a moment before refreshing.")
                                StatusProblem.SERVER -> solTr("模型服务暂时繁忙，请稍后刷新。", "The model service is busy. Try again shortly.")
                                StatusProblem.RESPONSE -> solTr("账号信息格式异常，请刷新或检查应用更新。", "Unexpected account response. Refresh or check for an app update.")
                            }, color = palette.ink2, fontSize = 13.sp)
                        }
                        panel.notice?.let { info ->
                            Text(when (info) {
                                ModelNotice.REFRESH -> solTr("暂时无法核实账号状态，请刷新。", "Refresh to verify your account.")
                                ModelNotice.VERIFY_ACTIVATION -> solTr("开通结果待确认，请刷新查看。", "Refresh to check activation.")
                                ModelNotice.RETRY_PORTAL -> solTr("未能打开 Sub2，请重试。", "Unable to open Sub2. Try again.")
                                ModelNotice.BALANCE -> solTr("可用余额不足，请查看 Sub2 账号。", "Check your available balance in Sub2.")
                                ModelNotice.SIGN_IN -> solTr("当前登录未通过验证，请重新登录后再试。", "This session could not be verified. Sign in again to continue.")
                            }, color = palette.ink2, fontSize = 13.sp)
                        }
                        if (status != null) {
                            ModelServiceOffer(palette)
                            ModelBenchmarks(palette)
                        }
                        if (status != null && !status.linked) {
                            Text(solTr(
                                "手机上无需自备密钥。开通后即可查看额度与优惠。首次充值核实到账后，可在这里创建独立 API 密钥。",
                                "No key needed on your phone. Activate to see your credit and offers. Once your first top-up is verified, you can create a separate API key here.",
                            ),
                                color = palette.ink2, fontSize = 13.sp)
                            Button(enabled = enabled, onClick = { panel.confirm = ModelConfirmation.ACTIVATE },
                                modifier = Modifier.fillMaxWidth()) {
                                Text(solTr("开通体验", "Get started"))
                            }
                        } else if (status != null) {
                            val balanceLabel = when {
                                status.trialOnly -> if (status.creditAvailable)
                                    solTr("体验额度可用", "Trial credit available")
                                else solTr("体验额度已用完", "Trial credit used up")
                                status.hideBalance || status.balanceUsd == null -> if (status.creditAvailable)
                                    solTr("额度可用", "Credit available")
                                else solTr("暂无可用额度", "No credit available")
                                else -> solTr("账号余额（USD）", "Account balance (USD)") + "  " + status.balanceUsd
                            }
                            Text(balanceLabel, color = palette.ink, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            if (selected != null) {
                                Text(solTr("已用于对话", "Selected for chat"), color = palette.blue)
                                if (status.selectable) ModelTaskSample(palette, enabled)
                            } else if (status.selectable) {
                                Button(enabled = enabled, onClick = { panel.confirm = ModelConfirmation.SELECT },
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(solTr("用于对话", "Use for chat"))
                                }
                            }
                            SolExternalKeysCard(app = app, palette = palette)
                            status.sub2UserId?.let { id ->
                                val copied = solTr("已复制编号", "ID copied")
                                val failed = solTr("复制失败，请重试", "Could not copy the ID. Try again.")
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(solTr("Sub2 用户编号", "Sub2 user ID") + "  " + id, Modifier.weight(1f),
                                        color = palette.ink, fontSize = 14.sp)
                                    TextButton(enabled = enabled, onClick = {
                                        val ok = runCatching {
                                            status.copyUserId({
                                                client.current() && panel.status === status &&
                                                    lifecycle.currentState == Lifecycle.State.RESUMED
                                            }) { digits ->
                                                val clip = ClipData.newPlainText("Sub2 ID", digits)
                                                clip.description.extras = PersistableBundle().apply {
                                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                                }
                                                checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                                            }
                                        }.isSuccess
                                        if (!ok || Build.VERSION.SDK_INT < 33)
                                            Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
                                    }) { Text(solTr("复制编号", "Copy ID")) }
                                }
                            }
                            Text(solTr("额度和价格以 Sub2 服务页面为准。", "See Sub2 for current credit and pricing."),
                                color = palette.ink2, fontSize = 13.sp)
                            if (status.allows(ModelPortalPage.TOPUP)) {
                                Text(solTr("付款后将打码截图和 Sub2 用户编号发给 QQ 1462254559，核实到账后人工加额度，不自动续费。",
                                    "After paying, send a redacted screenshot and your Sub2 user ID to QQ 1462254559. Credit is added manually after payment is verified. No auto-renewal."),
                                    color = palette.ink2, fontSize = 13.sp)
                            } else if (status.allows(ModelPortalPage.PURCHASE)) {
                                Text(solTr("充值为单次支付，不自动续费。请在 Sub2 收银台确认实付币种和最终到账金额。",
                                    "Top-ups are one-time payments with no automatic renewal. Check the payment currency and final credit at Sub2 checkout."),
                                    color = palette.ink2, fontSize = 13.sp)
                            }
                            val pages = ModelPortalPage.entries.filter(status::allows)
                            pages.chunked(2).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { page ->
                                        OutlinedButton(
                                            enabled = enabled, modifier = Modifier.weight(1f),
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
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
                                            Text(when (page) {
                                                ModelPortalPage.DASHBOARD -> solTr("额度与优惠", "Credit & offers")
                                                ModelPortalPage.PURCHASE -> solTr("充值", "Top up")
                                                ModelPortalPage.ORDERS -> solTr("订单", "Orders")
                                                ModelPortalPage.USAGE -> solTr("用量", "Usage")
                                                ModelPortalPage.TOPUP -> solTr("充值 · 人工核账", "Top up · Manual verification")
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val action = panel.confirm
                if (action != null && enabled && status != null) {
                    val activate = action == ModelConfirmation.ACTIVATE
                    AlertDialog(
                        onDismissRequest = { panel.confirm = null },
                        title = { Text(if (activate) solTr("开通 codex go 模型服务", "Activate codex go model service")
                            else solTr("切换对话模型", "Switch chat model")) },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Text(if (activate) solTr(
                                    "开通后，当前登录账号将绑定新建的 Sub2 账号。Sub2 管理额度和优惠并负责结算。是否用于对话由你决定。",
                                    "A new Sub2 account will be linked to this login. Sub2 manages credit, offers and billing. You choose whether to use it for chat.")
                                else solTr(
                                    "切换到 DeepSeek V4.1 Flash 1214 后，请求会转发给模型提供方处理，可能包含对话、附件、工具结果或任务截图。费用由 Sub2 结算。",
                                    "Use DeepSeek V4.1 Flash 1214. Messages, attachments, tool results and task screenshots may be forwarded to the model provider. Sub2 handles billing."))
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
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
                            }) { Text(if (activate) solTr("确认开通", "Activate") else solTr("同意并使用", "Agree and use")) }
                        },
                        dismissButton = { TextButton(onClick = { panel.confirm = null }) { Text(solTr("取消", "Cancel")) } },
                    )
                }
            }
        }
        render
    }
}

/** A dated comparison, independent of the account's trial credit and current balance. */
@Composable
private fun ModelServiceOffer(palette: OrbitPalette) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val disclosure = if (expanded) solTr("收起价格对比", "Hide rate comparison")
        else solTr("查看价格对比", "Compare rates")
    val state = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(14.dp),
        color = palette.blueContainer,
        contentColor = palette.onBlueContainer,
        modifier = Modifier.fillMaxWidth().semantics { stateDescription = state },
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                solTr("一份余额，手机和外部工具都能用", "One balance for your phone and other tools"),
                fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
            )
            Text(
                solTr(
                    "全天同价。比 DeepSeek 官方空闲价省 25%，高峰价省 62.5%。",
                    "One rate all day. Save 25% off DeepSeek’s off-peak price and 62.5% off its peak price.",
                ),
                fontSize = 13.sp, lineHeight = 18.sp,
            )
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HorizontalDivider(color = palette.onBlueContainer.copy(alpha = 0.18f))
                    Text(
                        solTr(
                            "按 DeepSeek 同模型官方人民币 Token 单价比较",
                            "Compared with DeepSeek’s official CNY token rates for the same model",
                        ),
                        fontSize = 12.sp, lineHeight = 17.sp,
                    )
                    Text(
                        solTr("官方空闲价 0.75× · 省 25%", "Off-peak 0.75× · Save 25%"),
                        fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium,
                    )
                    Text(
                        solTr("官方高峰价 0.375× · 省 62.5%", "Peak 0.375× · Save 62.5%"),
                        fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$disclosure · 2026-12-16", Modifier.weight(1f),
                    fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
                )
                OrbitIcon(
                    if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    palette.onBlueContainer, 16.dp,
                )
            }
        }
    }
}

private val flashBenchmarks = listOf(
    Triple("Terminal Bench 4.1", "61.1", "38.9"),
    Triple("Terminal Bench Science 0.1", "46.5", "11.3"),
    Triple("SWE-sweep", "13.1", "4.9"),
    Triple("OSWorld V2.1", "83.3", "74.9"),
    Triple("THU-ResearchMath", "65.7", "42.7"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelBenchmarks(palette: OrbitPalette) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val state = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    Column(Modifier.fillMaxWidth()) {
        Surface(
            onClick = { expanded = !expanded },
            shape = RoundedCornerShape(12.dp),
            color = palette.surfaceHigh,
            contentColor = palette.ink,
            modifier = Modifier.fillMaxWidth().semantics { stateDescription = state },
        ) {
            Row(
                Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    solTr("1214 和 1017 的五项基准对比", "1214 vs 1017 · 5 benchmarks"),
                    Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium,
                )
                OrbitIcon(
                    if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    palette.ink2, 16.dp,
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    solTr(
                        "1214 分数来自 DeepSeek 官方更新，1017 分数来自项目方提供的参考截图。这些分数并非手机实测结果。",
                        "DeepSeek published the 1214 scores. The 1017 scores come from a reference screenshot supplied by the project team. Neither set measures performance on a phone.",
                    ),
                    color = palette.ink2, fontSize = 13.sp, lineHeight = 19.sp,
                )
                for ((name, current, previous) in flashBenchmarks) {
                    HorizontalDivider(color = palette.hairline)
                    Column(Modifier.semantics(mergeDescendants = true) {}) {
                        Text(name, color = palette.ink, fontSize = 13.sp, lineHeight = 19.sp)
                        // Keep each score beside its version, even when large text wraps the row.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Text("1214   $current", color = palette.blue, fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp, lineHeight = 21.sp)
                            Text("1017   $previous", color = palette.ink2, fontSize = 14.sp, lineHeight = 21.sp)
                        }
                    }
                }
                Text(
                    solTr(
                        "1214 的编程评测使用 Claude Code 框架。OSWorld 采用官方 82 题离线子集，THU-ResearchMath 采用清华大学的 65 题私有测试集。",
                        "For 1214, coding tests used Claude Code. OSWorld used the official 82-task offline subset. THU-ResearchMath used a private set of 65 problems from Tsinghua University.",
                    ),
                    color = palette.ink2, fontSize = 12.sp, lineHeight = 18.sp,
                )
                val context = LocalContext.current
                val language = if (LocalSolLanguage.current.code.startsWith("zh")) "zh" else "en"
                val failed = solTr("无法打开说明，请检查浏览器。", "Could not open the details. Check your browser.")
                TextButton(
                    onClick = {
                        val link = Uri.parse("https://solnext.app/model-pricing.html?lang=$language#benchmarks")
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE))
                        }.onFailure { Toast.makeText(context, failed, Toast.LENGTH_SHORT).show() }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(solTr("查看完整说明和来源", "View methodology and sources")) }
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
    OutlinedButton(
        enabled = enabled, modifier = Modifier.fillMaxWidth(),
        onClick = {
            val ok = runCatching {
                checkNotNull(context.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("codex go", sample))
            }.isSuccess
            if (!ok || Build.VERSION.SDK_INT < 33)
                Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
        },
    ) {
        OrbitIcon(OrbitIconKind.COPY, LocalContentColor.current, 16.dp)
        Spacer(Modifier.width(8.dp))
        Text(solTr("复制试用任务", "Copy a sample task"))
    }
    Text(
        solTr(
            "试试把晨会记录整理成待办表。回到对话粘贴，发送后才会使用额度。",
            "Turn meeting notes into a task list. Paste it in chat. Credit is used only when you send it.",
        ),
        color = palette.ink2, fontSize = 12.sp, lineHeight = 18.sp,
    )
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
}.conflate().flowOn(kotlinx.coroutines.Dispatchers.IO)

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
