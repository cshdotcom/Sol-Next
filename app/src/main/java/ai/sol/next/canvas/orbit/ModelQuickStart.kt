// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupFlow as Flow
import ai.sol.next.superapp.ModelSetupProbe
import ai.sol.next.superapp.ModelSetupWire
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ai.sol.next.auth.ModelServiceStatus
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.SolType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Snapshot the selected route before a suspension. An older result may never take
 * priority over a more recent account, subscription, local profile or managed choice. */
internal class ModelSetupGuard(private val app: SolNextApp) {
    private val owner = app.auth.account.value
    private val subscription = app.settings.codexSubscriptionOwner.value
    private val config = app.settings.primaryRouteConfig.value
    private val state = app.ccSwitch.state.value
    val managed = app.activeManagedModel()
    private val profile = state.profiles.firstOrNull { it.id == state.activeChatProfileId }
    val local = profile?.takeIf { p ->
        managed == null && !app.settings.usesCodexSubscription(owner?.uid.orEmpty()) &&
            runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()?.let { route ->
                p.apiKey.isNotBlank() && p.apiKey == route.apiKey && p.chatModel == route.model &&
                    p.baseUrl.trimEnd('/') == route.baseUrl.trimEnd('/') &&
                    Gateway.automaticProtocol(p.baseUrl, p.protocol, p.chatModel) ==
                        Gateway.automaticProtocol(route.baseUrl, route.protocol, route.model)
            } == true
    }
    fun current(): Boolean {
        val now = app.ccSwitch.state.value
        return app.auth.account.value === owner && app.activeManagedModel() === managed &&
            app.settings.codexSubscriptionOwner.value == subscription && app.settings.primaryRouteConfig.value == config &&
            now.activeChatProfileId == state.activeChatProfileId &&
            now.profiles.firstOrNull { it.id == now.activeChatProfileId } == profile && !app.ccSwitch.isStorageLoadFailed()
    }
}

@Composable
private fun ModelConnectionCheck(app: SolNextApp, palette: OrbitPalette, route: ModelSetupGuard) {
    val profile = route.local ?: return
    val official = Flow.savedProvider(profile)
    val custom = Flow.savedCustom(profile)
    if (official == null && custom == null) return
    val model = Gateway.catalogId(profile.chatModel, profile.baseUrl)
    val scope = rememberCoroutineScope()
    var checking by remember(route) { mutableStateOf(false) }
    var outcome by remember(route) { mutableStateOf<Flow.Outcome?>(null) }
    var elapsed by remember(route) { mutableLongStateOf(0L) }
    val host = profile.baseUrl.toHttpUrlOrNull()?.host ?: return
    val report = outcome
    if (report != null) {
        Text(when (val issue = report.issue) {
            null -> solTr("试聊通过 · ${elapsed} 毫秒", "Chat test passed · ${elapsed} ms")
            Flow.Issue.NO_MATCH -> solTr("当前模型不可用，请重新选模或检查权限。", "Model unavailable. Check access or choose another model.")
            else -> issueText(issue, false)
        }, color = if (report.issue == null) palette.green else palette.red, style = SolType.Body)
    }
    Text(solTr("向 $host 发一条短消息测试，可能消耗额度。不会发送聊天记录或切换模型。",
        "One short test to $host may use credit. No chat history is sent and your model stays selected."),
        color = palette.ink2, style = SolType.Caption.copy(lineHeight = 18.sp))
    OutlinedButton(onClick = {
        checking = true
        outcome = null
        scope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            val owner = app.auth.account.value
            try {
                val checked = Flow.diagnose(model, route::current) { ids ->
                    val fact = Gateway.catalogMetadata(profile.baseUrl, model, profile.modelMetadata)
                    if (official != null) ModelSetupProbe.check(official, profile.apiKey, ids, "balanced", fact)
                    else ModelSetupProbe.checkCustom(profile.baseUrl, checkNotNull(custom).protocol,
                        profile.apiKey, ids, "balanced", route::current, fact)
                }
                outcome = checked
                if (custom != null && route.current()) checked.verifiedProtocol?.let { verified ->
                    ModelSetupWire(profile.baseUrl, profile.apiKey, model, verified)
                        .save(app, owner, profile.id, ccSwitch = true)
                }
                elapsed = android.os.SystemClock.elapsedRealtime() - start
            } finally { checking = false }
        }
    }, enabled = !checking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("model-check"),
        shape = RoundedCornerShape(15.dp), border = BorderStroke(1.dp, palette.border)) {
        Text(if (checking) solTr("正在试聊…", "Testing…") else solTr("体检当前模型", "Test current model"), color = palette.blue)
    }
}

/** The account lookup is read-only. Account linking and chat routing share one explicit disclosure. */
@Composable
internal fun ModelQuickStart(
    app: SolNextApp, palette: OrbitPalette, setup: Boolean, currentModel: String,
    onUseKey: () -> Unit, onCustom: () -> Unit, onDetails: () -> Unit, onReady: (String) -> Unit,
) {
    val account by app.auth.account.collectAsState()
    val owner = account
    val client = remember(owner) { owner?.takeIf { it.sessionToken.isNotBlank() }?.let { SolModelServiceClient(app, it) } }
    DisposableEffect(client) { onDispose { client?.close() } }
    val scope = rememberCoroutineScope()
    var attempt by remember(client) { mutableIntStateOf(0) }
    var status by remember(client) { mutableStateOf<ModelServiceStatus?>(null) }
    var reading by remember(client) { mutableStateOf(true) }
    var applying by remember(client) { mutableStateOf(false) }
    var failed by remember(client) { mutableStateOf(false) }
    var changed by remember(client) { mutableStateOf(false) }
    val choice by app.managedModelChoice.collectAsState()
    val selected = choice?.takeIf { it.isCurrent(app) }
    val subscriptionOwner by app.settings.codexSubscriptionOwner.collectAsState()
    val subscription = app.settings.usesCodexSubscription(owner?.uid.orEmpty())
    val config by app.settings.primaryRouteConfig.collectAsState()
    val profiles by app.ccSwitch.state.collectAsState()
    val route = remember(owner, selected, subscriptionOwner, config, profiles) { ModelSetupGuard(app) }
    val existing = currentModel.isNotBlank() || selected != null || subscription
    // Independent media consent must not reset a pending chat preview or switch the visible page.
    var showService by remember(owner, selected, subscriptionOwner, config, profiles.activeChatProfileId) { mutableStateOf(false) }
    var draftId by remember(owner, selected, subscriptionOwner, config, profiles.activeChatProfileId) { mutableStateOf<String?>(null) }
    val currentOnly = existing && !showService && selected == null
    val readyMessage = solTr("已选择对话模型", "Chat model selected")
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(client, attempt, currentOnly) {
        if (currentOnly || client == null) { reading = false; return@LaunchedEffect }
        reading = true
        failed = false
        changed = false
        try { status = client.status() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = null; failed = true }
        finally { reading = false }
    }
    val offer = status
    val preview = offer?.models?.previewModel(draftId, selected?.model)
    val linking = offer?.linked == false
    val noCredit = offer?.linked == true && !offer.creditAvailable
    val media = rememberChatMedia(app, offer)
    var includeMedia by remember(client) { mutableStateOf(true) }
    val canChoose = !currentOnly && preview?.canChoose == true && (linking || offer?.selectable == true)
    val proposal = media.forChat(includeMedia && canChoose)
    val sameChat = selected != null && draftId == null && offer?.selectable == true && preview?.canChoose == true
    val keeping = currentOnly || (selected != null && draftId == null && offer == null) || (sameChat && proposal == null)
    val canStart = !keeping && canChoose
    val busy = reading || applying
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (currentOnly) {
            Text(solTr("当前对话模型", "Current chat model"),
                color = palette.ink, style = SolType.Title.copy(fontSize = 21.sp, lineHeight = 27.sp))
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.blue.copy(alpha = .07f),
                border = BorderStroke(1.dp, palette.blue.copy(alpha = .18f))) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    OrbitIcon(OrbitIconKind.CHECK, palette.green, 18.dp)
                    Text(if (subscription) "ChatGPT" else currentModel,
                        color = palette.ink, style = SolType.Body.copy(fontWeight = FontWeight.SemiBold))
                }
            }
            key(route) { ModelConnectionCheck(app, palette, route) }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(solTr("codex go 内置模型", "Built-in models"),
                        color = palette.ink, style = SolType.Title.copy(fontSize = 19.sp, lineHeight = 25.sp))
                    if (offer != null) ManagedCredit(palette, offer)
                }
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = palette.blue, strokeWidth = 2.dp)
                else if (client != null && (offer != null || selected != null)) {
                    val refresh = solTr("刷新模型和额度", "Refresh models and credit")
                    IconButton(onClick = { attempt++ },
                        modifier = Modifier.testTag("quick-managed-refresh").semantics { contentDescription = refresh }) {
                        OrbitIcon(OrbitIconKind.REFRESH, palette.ink2, 17.dp)
                    }
                }
            }
            when {
                offer != null -> {
                    ManagedModelPicker(palette, offer.models, preview, selected, !busy) { id ->
                        draftId = id.takeUnless { it == selected?.model }
                        failed = false
                        changed = false
                    }
                    if (canChoose) {
                        if (linking) Text(solTr("开通后，当前账号将使用同一余额结算所选服务。",
                            "Selected services share this account's balance after activation."),
                            style = SolType.Caption.copy(lineHeight = 18.sp), color = palette.ink2)
                        ChatMediaConsent(palette, media, includeMedia, !busy) { includeMedia = it }
                        if (canStart) BuiltInBillingNotice(palette)
                    } else if (noCredit) {
                        Text(solTr("可在模型设置中查看 Sub2 余额和充值方式，或使用自己的模型。",
                            "Check credit and top-up options in model settings, or connect your own model."),
                            color = palette.ink2, style = SolType.Caption.copy(lineHeight = 18.sp))
                    }
                }
                reading -> Text(solTr("正在查询模型和可用额度…", "Checking models and credit…"),
                    color = palette.ink2, style = SolType.Body)
                client == null -> Text(solTr("登录后可查看内置模型，也可以直接接入自己的服务。",
                    "Sign in to see built-in models, or connect your own provider."),
                    color = palette.ink2, style = SolType.Body)
                selected != null -> Text(selected.displayName, color = palette.ink, style = SolType.Body)
            }
        }
        if (failed && !reading) Text(solTr("未能完成检查，请重试。当前选择未变。", "Couldn't complete verification. Your selection hasn't changed."),
            color = palette.red, style = SolType.Caption)
        if (changed) Text(solTr("模型、价格或当前设置已变化。请核对后重新确认。",
            "The model, pricing or current settings changed. Review before confirming again."),
            color = palette.amber, style = SolType.Caption.copy(lineHeight = 18.sp))
        val label = when {
            applying -> solTr("正在启用…", "Connecting…")
            reading -> solTr("正在检查…", "Checking…")
            keeping -> if (setup) solTr("进入聊天", "Start chatting") else solTr("继续使用", "Keep current model")
            noCredit -> solTr("查看余额与充值方式", "View credit and top-ups")
            !canStart -> solTr("重新检查", "Check again")
            linking -> solTr("同意开通并启用", "Agree, activate and use")
            proposal != null -> solTr("同意并自动配置", "Agree and set up")
            selected != null -> solTr("同意并切换模型", "Agree and switch")
            setup -> solTr("同意并开始聊天", "Agree and start chatting")
            else -> solTr("同意并启用", "Agree and use")
        }
        if (currentOnly || client != null) Button(onClick = {
            if (applying || reading) return@Button
            if (!route.current() || offer !== status) { changed = true; return@Button }
            if (keeping) { onReady(readyMessage); return@Button }
            if (noCredit) { onDetails(); return@Button }
            if (client == null || !canStart || preview == null) { attempt++; return@Button }
            if (!client.current()) return@Button
            applying = true
            failed = false
            changed = false
            scope.launch {
                try {
                    val verified = if (linking) client.activate() else client.status()
                    status = verified
                    when {
                        !client.current() || !route.current() || !verified.linked ||
                            lifecycle.currentState != Lifecycle.State.RESUMED || !verified.models.stillOffers(preview) -> changed = true
                        !verified.selectable -> Unit // Show the Sub2 credit action without starting chat.
                        applyChatSelection(app, verified, proposal,
                            current = { route.current() && client.current() && lifecycle.currentState == Lifecycle.State.RESUMED },
                            select = { sameChat || app.selectManagedModel(client.selection(verified, preview.id)) },
                        ) -> onReady(readyMessage)
                        else -> changed = true
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    // An activation may have reached the service. Require a fresh read before retrying.
                    status = null
                    failed = true
                } finally { applying = false }
            }
        }, enabled = !busy, shape = RoundedCornerShape(15.dp),
            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("auto-model-start")) {
            Text(label, fontWeight = FontWeight.SemiBold)
        }
        if (!currentOnly && client != null) {
            ManagedMediaCard(app, palette, client, offer, !busy) { verified ->
                if (status === offer && !applying && !reading) status = verified
            }
        }
        if (existing && selected == null && client != null) {
            TextButton(onClick = {
                showService = !showService
                failed = false
                changed = false
                status = null
                draftId = null
            }, enabled = !applying, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(if (showService) solTr("返回当前模型", "Back to current model") else solTr("查看内置模型和额度", "Check built-in models and credit"),
                    color = palette.blue)
            }
        } else if (draftId != null && selected != null) {
            TextButton(onClick = { draftId = null; changed = false }, enabled = !applying,
                modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(solTr("返回当前模型", "Back to current model"), color = palette.blue)
            }
        }
        OutlinedButton(onClick = onUseKey, enabled = !applying,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(15.dp),
            border = BorderStroke(1.dp, palette.border)) {
            Text(solTr("自动接入自有 API 或第三方服务", "Connect an API key or custom service"), color = palette.ink)
        }
        OutlinedButton(onClick = onCustom, enabled = !applying,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("setup-custom-model"),
            shape = RoundedCornerShape(15.dp), border = BorderStroke(1.dp, palette.border)) {
            Text(solTr("自定义模型", "Custom model"), color = palette.ink)
        }
        TextButton(onClick = onDetails, enabled = !applying, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text(solTr("查看全部模型设置", "All model settings"), color = palette.ink2)
        }
    }
}
