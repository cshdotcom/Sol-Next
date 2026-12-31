// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupFlow as Flow
import ai.sol.next.superapp.ModelSetupProbe
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ai.sol.next.auth.ModelServiceStatus
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.auth.SolModelServiceProtocol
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
            try {
                outcome = Flow.diagnose(model, route::current) { ids ->
                    val fact = Gateway.catalogMetadata(profile.baseUrl, model, profile.modelMetadata)
                    if (official != null) ModelSetupProbe.check(official, profile.apiKey, ids, "balanced", fact)
                    else ModelSetupProbe.checkCustom(profile.baseUrl, checkNotNull(custom).protocol,
                        profile.apiKey, ids, "balanced", route::current, fact)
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
    onUseKey: () -> Unit, onDetails: () -> Unit, onReady: (String) -> Unit,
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
    val selected = app.activeManagedModel()
    val subscription = app.settings.usesCodexSubscription(owner?.uid.orEmpty())
    val config by app.settings.primaryRouteConfig.collectAsState()
    val profiles by app.ccSwitch.state.collectAsState()
    val route = remember(owner, selected, subscription, config, profiles) { ModelSetupGuard(app) }
    val existing = currentModel.isNotBlank() || selected != null || subscription
    var showService by remember(route) { mutableStateOf(false) }
    val hasRoute = existing && !showService
    val readyMessage = solTr("已选择对话模型", "Chat model selected")
    LaunchedEffect(client, attempt, hasRoute) {
        if (hasRoute && selected == null || client == null) { reading = false; return@LaunchedEffect }
        reading = true
        failed = false
        try { status = client.status() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { reading = false }
    }
    val offer = status
    val linking = offer?.linked == false
    val available = offer?.selectable == true
    val busy = reading || applying
    val name = when {
        !hasRoute || selected != null -> SolModelServiceProtocol.DISPLAY_MODEL
        subscription -> "ChatGPT"
        hasRoute -> currentModel
        else -> SolModelServiceProtocol.DISPLAY_MODEL
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(when {
            hasRoute -> solTr("当前对话模型", "Current chat model")
            reading -> solTr("正在检查账号和可用额度…", "Checking your account and available credit…")
            available -> solTr("可以直接开始聊天", "You're ready to chat")
            linking -> solTr("使用当前账号开始", "Get started with your account")
            offer != null -> solTr("内置额度暂不可用", "No built-in credit available")
            else -> solTr("暂时无法检查内置服务", "Couldn’t check the built-in service")
        }, color = palette.ink, style = SolType.Title.copy(fontSize = 21.sp, lineHeight = 27.sp))
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.blue.copy(alpha = .07f),
            border = BorderStroke(1.dp, palette.blue.copy(alpha = .18f))) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = palette.blue, strokeWidth = 2.dp)
                    else OrbitIcon(if (available) OrbitIconKind.CHECK else OrbitIconKind.BRAIN,
                        if (available) palette.green else palette.blue, 18.dp)
                    Text(if (!hasRoute && !reading && offer == null) solTr("内置模型服务", "Built-in service") else name,
                        color = palette.ink, style = SolType.Body.copy(fontWeight = FontWeight.SemiBold))
                }
                Text(when {
                    hasRoute && selected != null && reading -> solTr("正在检查内置服务…", "Checking service…")
                    hasRoute && selected != null && available -> solTr("账号可用，已核对额度。", "Account and credit checked.")
                    hasRoute && selected != null -> solTr("暂时无法确认内置额度。", "Couldn’t confirm available credit.")
                    hasRoute -> solTr("已保留当前设置。", "Your current settings are preserved.")
                    available && offer?.trialOnly == true -> solTr("额度可用，无需 API 密钥。", "Credit available. No API key needed.")
                    available || linking -> solTr("无需填写密钥、选模型或设置接口。", "No key, model choice or endpoint required.")
                    else -> solTr("也可以导入自己的模型服务。", "You can also connect your own provider.")
                }, color = palette.ink2, style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp))
                if ((!hasRoute || selected != null) && (linking || offer?.trialOnly == true)) {
                    BuiltInBillingNotice(palette)
                }
            }
        }
        if (hasRoute) key(route) { ModelConnectionCheck(app, palette, route) }
        if (!hasRoute && (available || linking)) {
            if (linking) Text(solTr("开通会为当前登录账号新建并绑定 Sub2 账号。", "Activation creates and links a Sub2 account to this login."),
                style = SolType.Caption, color = palette.ink2)
            Text(solTr("启用后，对话、附件、工具结果和任务截图可能发送给模型服务商，费用由 Sub2 结算。不会自动充值。",
                "Messages, files, tool results and task screenshots may reach the provider. Sub2 handles billing. No automatic top-ups."),
                style = SolType.Caption.copy(lineHeight = 18.sp), color = palette.ink2)
        }
        if (failed && !reading) Text(solTr("未能完成检查，请重试。当前选择未变。", "Couldn't complete verification. Your selection hasn't changed."),
            color = palette.red, style = SolType.Caption)
        val label = when {
            applying -> solTr("正在启用…", "Connecting…")
            reading -> solTr("正在检查…", "Checking…")
            hasRoute -> if (setup) solTr("进入聊天", "Start chatting") else solTr("继续使用", "Keep current model")
            linking -> solTr("同意开通并启用", "Agree, activate and use")
            available -> if (setup) solTr("同意并开始聊天", "Agree and start chatting") else solTr("同意并启用", "Agree and use")
            else -> solTr("重新检查", "Check again")
        }
        Button(onClick = {
            if (!route.current()) { failed = true; return@Button }
            if (hasRoute) { onReady(readyMessage); return@Button }
            if (client == null || (!available && !linking)) { attempt++; return@Button }
            if (app.activeManagedModel() != null || !client.current()) return@Button
            applying = true
            failed = false
            scope.launch {
                try {
                    val verified = if (linking) client.activate() else client.status()
                    status = verified
                    if (verified.selectable && client.current() && route.current() &&
                        app.selectManagedModel(client.selection(verified))) onReady(readyMessage)
                    else failed = verified.selectable
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    // Activation may have reached the service. Re-read before exposing another action.
                    if (linking) status = null
                    failed = true
                } finally { applying = false }
            }
        }, enabled = !busy && (hasRoute || client != null), shape = RoundedCornerShape(15.dp),
            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("auto-model-start")) {
            Text(label, fontWeight = FontWeight.SemiBold)
        }
        if (existing && selected == null && client != null) {
            TextButton(onClick = { showService = !showService; failed = false; status = null }, enabled = !applying,
                modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(if (showService) solTr("返回当前模型", "Back to current model") else solTr("查看内置服务和额度", "Check built-in service and credit"),
                    color = palette.blue)
            }
        }
        OutlinedButton(onClick = onUseKey, enabled = !applying,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(15.dp),
            border = BorderStroke(1.dp, palette.border)) {
            Text(solTr("自动接入自有 API 或第三方服务", "Connect an API key or custom service"), color = palette.ink)
        }
        TextButton(onClick = onDetails, enabled = !applying, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text(solTr("查看全部模型设置", "All model settings"), color = palette.ink2)
        }
    }
}
