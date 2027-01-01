// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.i18n.solTr
import ai.sol.next.superapp.ModelSetupAdvisor
import ai.sol.next.superapp.CustomSetup
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ai.sol.next.superapp.ModelSetupAdvisor.Provider
import ai.sol.next.superapp.ModelSetupFlow as Flow
import ai.sol.next.superapp.ModelSetupProbe
import ai.sol.next.superapp.ModelSetupWire
import ai.sol.next.ui.theme.SolType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*

@Composable
internal fun ModelSetupEntry(palette: OrbitPalette, onClick: () -> Unit) {
    Surface(
        onClick = onClick, color = palette.blue.copy(alpha = if (palette.isDark) .13f else .055f),
        border = BorderStroke(1.dp, palette.blue.copy(alpha = .19f)),
        shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth().testTag("model-setup-entry"),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = CircleShape, color = palette.blue, modifier = Modifier.size(40.dp)) {
                Box(contentAlignment = Alignment.Center) { OrbitIcon(OrbitIconKind.GEM, palette.onBlue, 21.dp) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(solTr("AI 模型配置助手", "AI model setup"), color = palette.ink,
                    style = SolType.Body.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
                Text(solTr("自动推荐，或填写自定义模型", "Get a recommendation or add a custom model."),
                    color = palette.ink2, style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp))
            }
            OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.blue, 16.dp)
        }
    }
}

@Composable
internal fun issueText(issue: Flow.Issue, free: Boolean): String = when (issue) {
    Flow.Issue.CREDENTIAL -> solTr("服务商未接受密钥。请检查密钥和访问权限。", "Check the key and its access to this provider.")
    Flow.Issue.ACCESS -> solTr("服务商拒绝了请求（HTTP 403）。请检查模型与接口的访问权限。", "The provider declined the request (HTTP 403). Check model and endpoint access.")
    Flow.Issue.QUOTA -> solTr("服务商限流或额度不足。请稍后重试。", "Rate or quota limit reached. Try again later.")
    Flow.Issue.NETWORK -> solTr("试聊没有收到回复，请检查网络。", "No reply. Check your connection.")
    Flow.Issue.CATALOG -> solTr("无法获取模型列表，请检查网络和服务商。", "Couldn't retrieve models. Check the network and provider.")
    Flow.Issue.NO_MATCH -> if (free) solTr("列表中没有明确标注免费的模型。未发起试聊。", "No model marked free. No test message sent.")
        else solTr("列表中没有符合要求的聊天模型。可更改需求或手动添加。", "No eligible chat model. Change your preference or add one manually.")
    Flow.Issue.CHAT -> solTr("模型未通过试聊。请检查模型权限或稍后再试。", "Chat test failed. Check model access or try again later.")
    Flow.Issue.CHANGED -> solTr("账号或模型设置已变化，请重新配置。", "The account or model changed. Start again.")
    Flow.Issue.STORE -> solTr("未能启用新模型。请检查存储状态后重试。", "Couldn't activate this model. Check storage and try again.")
}

@Composable
private fun stageText(stage: Flow.Stage) = when (stage) {
    Flow.Stage.CATALOG -> solTr("正在获取可用模型", "Finding available models")
    Flow.Stage.CHAT -> solTr("正在试聊并选择模型", "Testing chat and choosing a model")
    Flow.Stage.VERIFY -> solTr("正在验证推荐模型", "Verifying the recommendation")
    Flow.Stage.SAVE -> solTr("正在保存并启用", "Saving and activating")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelSetupDialog(
    app: SolNextApp, palette: OrbitPalette, setup: Boolean, currentModel: String, onDismiss: () -> Unit,
    onManual: () -> Unit, onSuccess: (String) -> Unit,
) {
    val store = app.ccSwitch
    val state by store.state.collectAsState()
    val account by app.auth.account.collectAsState()
    // Credentials only live in a non-saveable dialog state. The SDK requests are pinned
    // to the selected service. No clipboard polling, screenshots, prompt logging or suggestions.
    var quick by remember(account?.uid) { mutableStateOf(true) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = if (quick) SecureFlagPolicy.Inherit else SecureFlagPolicy.SecureOn),
    ) {
        key(account?.uid) {
            val scope = rememberCoroutineScope()
            val focus = LocalFocusManager.current
            var direct by remember { mutableStateOf(false) }
            var modelId by remember { mutableStateOf("") }
            var pasted by remember { mutableStateOf("") }
            var preference by remember { mutableStateOf("") }
            var chosen by remember { mutableStateOf<Provider?>(null) }
            var savedId by remember { mutableStateOf<String?>(null) }
            var undo by remember { mutableStateOf<(() -> Boolean)?>(null) }
            var undoFailed by remember { mutableStateOf(false) }
            var stage by remember { mutableStateOf<Flow.Stage?>(null) }
            var result by remember { mutableStateOf<Flow.Outcome?>(null) }
            val context = LocalContext.current
            var baseField by remember { mutableStateOf("") }
            var additionalKey by remember { mutableStateOf("") }
            var addBase by remember { mutableStateOf(false) }
            var pasteNow by remember { mutableStateOf(false) }
            var noClip by remember { mutableStateOf(false) }
            val saved = remember(state.profiles) { state.profiles.filter {
                it.apiKey !in it.chatModel && (Flow.savedProvider(it) != null || Flow.savedCustom(it) != null)
            } }
            val reuse = saved.firstOrNull { it.id == savedId }
            val input = remember(pasted) { ModelSetupAdvisor.parse(pasted) }
            val goal = remember(preference) { ModelSetupAdvisor.parse(preference) }
            val hint = reuse?.let(Flow::savedProvider) ?: input.provider ?: goal.provider
            val exact = modelId.trim().takeIf { direct }
            val custom = remember(pasted, baseField, additionalKey, reuse, exact) {
                if (exact != null) CustomSetup.fromFields(baseField, pasted, exact)
                else if (reuse != null) Flow.savedCustom(reuse) else CustomSetup.parse(listOf(baseField, pasted, additionalKey).filter { it.isNotBlank() }.joinToString("\n"))
            }
            val provider = when {
                custom != null -> null
                direct -> Flow.officialProvider(baseField, pasted.trim())
                else -> hint ?: chosen
            }
            val credential = if (direct) pasted.trim() else custom?.key ?: reuse?.apiKey ?: input.key
            val conflict = goal.conflict || goal.key.isNotBlank() || (custom == null &&
                (input.conflict || baseField.isNotBlank() || (goal.provider != null && goal.provider != hint)))
            val pref = when {
                direct -> "balanced"
                goal.preference != "balanced" -> goal.preference
                else -> custom?.preference ?: input.preference
            }
            val local = direct && CustomSetup.keylessLocal(baseField.trim())
            val ready = if (direct) CustomSetup.validModel(modelId.trim()) && (provider != null || custom != null) &&
                (credential.isNotEmpty() || local)
            else !conflict && (provider != null || custom != null) && credential.isNotBlank()
            val busy = stage != null
            val done = result?.takeIf { it.issue == null }
            val primary = rememberOrbitEditorialPalette(palette.isDark)
            val back = solTr("返回", "Back")
            val success = solTr("对话已切换", "Chat updated")
            fun leave() {
                focus.clearFocus(force = true)
                if (quick || done != null || stage != null) onDismiss() else {
                    pasted = ""; baseField = ""; additionalKey = ""; savedId = null; preference = ""; result = null
                    direct = false; modelId = ""; chosen = null; addBase = false; pasteNow = false; noClip = false
                    quick = true
                }
            }
            fun configure() {
                if (!ready || stage != null || quick) return
                val vendor = provider
                val base = custom?.baseUrl ?: vendor?.baseUrl ?: return
                val requestedProtocol = custom?.protocol ?: vendor?.protocol ?: return
                val label = vendor?.label ?: base.toHttpUrlOrNull()?.host ?: return
                focus.clearFocus(force = true)
                val guard = ModelSetupGuard(app)
                val probeOwner = app.auth.account.value
                val previous = guard.managed
                val prior = guard.local
                val before = state.profiles
                result = null
                undo = null
                undoFailed = false
                stage = if (direct) Flow.Stage.CHAT else Flow.Stage.CATALOG
                scope.launch {
                    fun current() = guard.current() &&
                        (reuse == null || store.state.value.profiles.any { it.id == reuse.id &&
                            it.baseUrl == reuse.baseUrl && it.apiKey == reuse.apiKey && it.chatModel == reuse.chatModel &&
                            it.protocol == reuse.protocol })
                    try {
                        // Scope evidence to this credential and this run. A second recommendation
                        // may have a different endpoint even when both share one gateway.
                        var metadata = emptyList<Gateway.ModelMetadata>()
                        val answer = Flow.run(vendor, credential, pref, ::current, { stage = it },
                            fetch = { withContext(Dispatchers.IO) {
                                Gateway.fetchGatewayModels(base, credential, requestedProtocol)
                            }.also { if (it.ok) metadata = it.modelMetadata } },
                            custom = custom, exactModel = exact,
                            check = { candidates ->
                                val fact = Gateway.catalogMetadata(base, candidates.first(), metadata)
                                if (vendor != null) ModelSetupProbe.check(vendor, credential, candidates, pref, fact)
                                else ModelSetupProbe.checkCustom(base, requestedProtocol, credential, candidates, pref, ::current, fact)
                            },
                            save = { model, catalog, wire ->
                                withContext(Dispatchers.IO + NonCancellable) {
                                    if (!current()) return@withContext false
                                    // Checking an existing automatic profile must not pin a single protocol
                                    // or accidentally activate another profile with the same credentials.
                                    val match = if (reuse != null && custom != null) {
                                        if (reuse.chatModel != model || !store.isProfileConfigured(reuse) ||
                                            !store.state.value.profiles.contains(reuse)) return@withContext false
                                        reuse
                                    } else before.firstOrNull { it.baseUrl.trimEnd('/') == base.trimEnd('/') &&
                                        Gateway.automaticProtocol(it.baseUrl, it.protocol, model) ==
                                            Gateway.automaticProtocol(base, wire, model) && !it.builtInRelay &&
                                        it.apiKey == credential && it.chatModel == model && store.isProfileConfigured(it) &&
                                        store.state.value.profiles.contains(it) }
                                    val profile = if (match != null) store.activateCheckedChat(match, catalog.takeUnless { direct })
                                    else store.upsertProfile(
                                        id = null, name = label + " · " + model,
                                        kind = if (vendor == Provider.GOOGLE) "gemini" else vendor?.name?.lowercase() ?: "custom",
                                        category = "chat", baseUrl = base, protocol = wire,
                                        apiKey = credential, chatModel = model, activateFor = "chat",
                                        fetchedModels = catalog.models, modelMetadata = catalog.modelMetadata,
                                        thinkingEffort = ModelSetupAdvisor.recommendedEffort(base, model, catalog.modelMetadata, pref),
                                    )
                                    val ok = profile != null && store.lastPersistError.value.isNullOrBlank() &&
                                        store.state.value.activeChatProfileId == profile.id &&
                                        store.isProfileConfigured(profile) && profile.chatModel == model
                                    if (ok) previous?.let(app::clearManagedModel)
                                    ok
                                }
                            })
                        result = answer
                        if (answer.issue == null) {
                            answer.verifiedProtocol?.let { verified ->
                                ModelSetupWire(base, credential, answer.model, verified)
                                    .save(app, probeOwner, store.state.value.activeChatProfileId, ccSwitch = true)
                            }
                            val after = ModelSetupGuard(app)
                            if (!setup && after.local?.chatModel == answer.model && after.local.apiKey == credential &&
                                after.local.baseUrl.trimEnd('/') == base.trimEnd('/') &&
                                (previous != null || prior != null && prior.id != after.local.id)) {
                                undo = {
                                    when {
                                        !after.current() -> false
                                        previous != null -> app.selectManagedModel(previous.renewed())
                                        prior != null && prior in store.state.value.profiles ->
                                            store.activateProfile(prior.id, "chat") != null &&
                                                store.lastPersistError.value.isNullOrBlank() && ModelSetupGuard(app).local == prior
                                        else -> false
                                    }
                                }
                            }
                            pasted = ""; baseField = ""; additionalKey = ""; savedId = null; preference = ""
                            if (setup) onSuccess(success + " · " + answer.model)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        result = Flow.Outcome(if (stage == Flow.Stage.SAVE) Flow.Issue.STORE else Flow.Issue.NETWORK)
                    } finally {
                        stage = null
                    }
                }
            }
            LaunchedEffect(pasteNow) {
                if (pasteNow) {
                    pasteNow = false
                    // An imported third-party host is shown first, never trusted just because
                    // someone supplied text on the clipboard.
                    if (custom == null && ready && !quick) configure()
                }
            }
            Surface(color = palette.sheetBg, shape = RoundedCornerShape(26.dp),
                modifier = Modifier.imePadding().padding(14.dp).widthIn(max = 520.dp).fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OrbitIcon(OrbitIconKind.GEM, palette.blue, 22.dp)
                        Text(if (direct) solTr("自定义模型", "Custom model") else solTr("AI 模型配置助手", "AI model setup"), color = palette.ink,
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.weight(1f))
                        IconButton(onClick = ::leave, enabled = stage != Flow.Stage.SAVE,
                            modifier = Modifier.size(40.dp).semantics { contentDescription = back }) {
                            OrbitIcon(if (!quick && done == null) OrbitIconKind.CHAT_BACK else OrbitIconKind.CLOSE, palette.ink2, 16.dp)
                        }
                    }
                    if (quick) {
                        ModelQuickStart(app, palette, setup, currentModel, onUseKey = { quick = false },
                            onCustom = { direct = true; quick = false }, onDetails = onDismiss, onReady = onSuccess)
                    } else Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when {
                            done != null -> {
                                Text(solTr("已启用对话模型", "Chat model active"), color = palette.green,
                                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
                                Text(done.model, color = palette.ink, style = SolType.Body)
                                Text(if (direct) solTr("试聊成功，已保存并启用指定模型。", "Chat test passed. Your custom model is active.")
                                    else solTr("已获取 ${done.count} 个模型，试聊成功。原有配置仍可使用。",
                                    "Found ${done.count} models. Chat test passed. Your previous profiles are still available."),
                                    color = palette.ink2, style = SolType.Caption)
                                val restored = solTr("已恢复上一个对话模型", "Previous chat model restored")
                                undo?.let { restore ->
                                    TextButton(enabled = !busy && !undoFailed, onClick = {
                                        stage = Flow.Stage.SAVE
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO + NonCancellable) { runCatching(restore).getOrDefault(false) }
                                            stage = null
                                            if (ok) onSuccess(restored) else undoFailed = true
                                        }
                                    }) { Text(solTr("恢复上一个模型", "Restore previous model"), color = palette.blue) }
                                }
                                if (undoFailed) Text(solTr("无法恢复，请在模型设置中检查当前选择。", "Couldn’t restore. Check the current selection in model settings."),
                                    color = palette.red, style = SolType.Caption)
                            }
                            direct -> {
                                Text(solTr("填写完整模型 ID，助手会自动选择接口，无需获取模型列表。",
                                    "Enter the exact model ID. I’ll choose the API format without listing models."),
                                    color = palette.ink2, style = SolType.Caption)
                                OutlinedTextField(value = baseField, onValueChange = {
                                    baseField = it; result = null
                                }, label = { Text(solTr("API 地址", "API URL")) },
                                    placeholder = { Text("https://api.example.com/v1") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                                    modifier = Modifier.fillMaxWidth().testTag("setup-custom-url"), enabled = !busy,
                                    singleLine = true, shape = RoundedCornerShape(14.dp))
                                OutlinedTextField(value = pasted, onValueChange = {
                                    pasted = it; result = null
                                }, label = { Text(if (local) solTr("API 密钥（本机可选）", "API key (optional on device)") else solTr("API 密钥", "API key")) },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                    modifier = Modifier.fillMaxWidth().testTag("setup-custom-key"), enabled = !busy,
                                    singleLine = true, shape = RoundedCornerShape(14.dp))
                                OutlinedTextField(value = modelId, onValueChange = {
                                    modelId = it; result = null
                                }, label = { Text(solTr("模型 ID", "Model ID")) },
                                    placeholder = { Text("vendor/model-name") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                                    modifier = Modifier.fillMaxWidth().testTag("setup-custom-id"), enabled = !busy,
                                    singleLine = true, shape = RoundedCornerShape(14.dp))
                                if (modelId.isNotBlank() && !CustomSetup.validModel(modelId.trim())) {
                                    Text(solTr("请填写完整的模型 ID，不要填写密钥或网址。", "Enter a model ID, not a key or URL."),
                                        color = palette.red, style = SolType.Caption)
                                } else if (!ready && baseField.isNotBlank() && modelId.isNotBlank() && (local || pasted.isNotBlank())) {
                                    Text(solTr("请核对地址和密钥。非本机地址需使用 HTTPS。", "Check your URL and key. Remote services require HTTPS."),
                                        color = palette.red, style = SolType.Caption)
                                }
                                val host = (custom?.baseUrl ?: provider?.baseUrl)?.toHttpUrlOrNull()?.host
                                if (ready && host != null) Text(solTr("将向 $host 试聊，可能消耗额度。通过后切换对话模型。",
                                    "Test with $host and switch chat models on success. Usage charges may apply."),
                                    style = SolType.Caption, color = palette.ink2)
                                result?.issue?.let { issue ->
                                    val text = when {
                                        issue == Flow.Issue.CREDENTIAL && credential.isEmpty() ->
                                            solTr("本机服务拒绝访问，请检查是否需要密钥或模型授权。",
                                                "The local service denied access. Check whether it requires a key or model permission.")
                                        issue == Flow.Issue.NO_MATCH ->
                                            solTr("请核对模型 ID 和服务地址是否匹配。", "Check the model ID and service URL.")
                                        else -> issueText(issue, false)
                                    }
                                    Text(text, color = palette.red, style = SolType.Caption)
                                }
                            }
                            else -> {
                                Text(solTr("粘贴官方密钥，或第三方服务商的地址与密钥。我会帮你选好模型并测试连接。",
                                    "Paste an official API key or your provider’s URL and key. I’ll choose a model and test the connection."),
                                    color = palette.ink2, style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp))
                                if (reuse == null) {
                                    OutlinedTextField(value = pasted, onValueChange = {
                                        if (it.length <= 8192) { pasted = it; additionalKey = ""; chosen = null; result = null; noClip = false }
                                    }, modifier = Modifier.fillMaxWidth().testTag("setup-key"), enabled = !busy,
                                        label = { Text(solTr("API 密钥或配置文本", "API key or configuration")) },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                        singleLine = true, shape = RoundedCornerShape(14.dp))
                                } else {
                                    Surface(shape = RoundedCornerShape(14.dp), color = palette.blueContainer) {
                                        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(solTr("使用已保存的密钥", "Using saved key"), color = palette.onBlueContainer,
                                                modifier = Modifier.weight(1f), style = SolType.Caption)
                                            TextButton(enabled = !busy, onClick = { savedId = null; result = null }) {
                                                Text(solTr("更换", "Change"))
                                            }
                                        }
                                    }
                                }
                                if (additionalKey.isNotEmpty() || custom != null && custom.key.isBlank() && baseField.isBlank()) {
                                    OutlinedTextField(value = additionalKey, onValueChange = {
                                        additionalKey = it.take(1024); result = null
                                    }, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                                        label = { Text(solTr("第三方 API 密钥", "Custom API key")) },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                        singleLine = true, shape = RoundedCornerShape(14.dp))
                                }
                                if (noClip) Text(solTr("未找到可用的剪贴板文字，请手动粘贴。", "Clipboard text unavailable. Paste your key in the field."),
                                    color = palette.red, style = SolType.Caption)
                                if (reuse == null && (custom == null || addBase) && !pasted.contains("://")) {
                                    if (addBase) OutlinedTextField(value = baseField, onValueChange = {
                                        baseField = it.take(2048); result = null; chosen = null
                                    }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                                        label = { Text(solTr("第三方 API 地址", "Custom API URL")) },
                                        placeholder = { Text("https://api.example.com/v1") },
                                        shape = RoundedCornerShape(14.dp))
                                    else TextButton(enabled = !busy, onClick = { addBase = true }) {
                                        Text(solTr("单独填写第三方地址", "Enter custom URL separately"), color = palette.blue)
                                    }
                                }
                                if (pasted.isBlank() && baseField.isBlank() && saved.isNotEmpty() && reuse == null) {
                                    Text(solTr("也可以复用已保存的密钥", "Or reuse a saved key"), color = palette.ink2, style = SolType.Caption)
                                    saved.forEachIndexed { i, item ->
                                        val source = Flow.savedProvider(item)?.label ?: item.baseUrl.toHttpUrlOrNull()?.host ?: return@forEachIndexed
                                        Surface(onClick = { savedId = item.id; chosen = null; result = null; pasteNow = false }, enabled = !busy,
                                            shape = RoundedCornerShape(12.dp), color = palette.surfaceHigh) {
                                            Text("${i+1}  ·  ${source}   ${item.chatModel.take(36)}",
                                                modifier = Modifier.fillMaxWidth().padding(12.dp), color = palette.ink, style = SolType.Caption)
                                        }
                                    }
                                }
                                if (hint == null && custom == null && credential.isNotBlank() && !conflict) {
                                    Text(solTr("这把密钥可能来自多个平台，请选签发它的服务商。", "Which provider issued this key?"),
                                        color = palette.ink2, style = SolType.Caption)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Provider.entries.forEach { vendor ->
                                            FilterChip(selected = provider == vendor, enabled = !busy,
                                                onClick = { chosen = vendor; result = null; pasteNow = true }, label = { Text(vendor.label) })
                                        }
                                    }
                                }
                                if (custom != null && !conflict) {
                                    Text(solTr("密钥只会发送至", "Send this key only to") + " " + custom.baseUrl.toHttpUrlOrNull()?.let {
                                        it.scheme + "://" + it.host + if (it.port == 443) "" else ":" + it.port
                                    }, style = SolType.Body.copy(fontWeight = FontWeight.SemiBold), color = palette.blue)
                                }
                                if (provider != null && !conflict) {
                                    Text(provider.label + "  ·  " + provider.baseUrl.removePrefix("https://").substringBefore('/'),
                                        color = palette.blue, style = SolType.Caption)
                                }
                                OutlinedTextField(value = preference, onValueChange = { preference = it.take(160); result = null },
                                    label = { Text(solTr("主要用途（可选）", "What do you need? (optional)")) },
                                    placeholder = { Text(solTr("例如，帮我选一个读屏快的模型", "For example, fast screen reading")) },
                                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, shape = RoundedCornerShape(14.dp))
                                if (conflict || (pasted.isNotBlank() && credential.isBlank())) {
                                    Text(if (conflict) solTr("请检查服务地址和密钥，只填写一个服务。",
                                        "Check your endpoint and key. Use one service at a time.")
                                        else solTr("未识别到完整密钥，请检查后重新粘贴。", "Paste the complete API key."),
                                        color = palette.red, style = SolType.Caption)
                                }
                                result?.issue?.let { Text(issueText(it, pref == "free"), color = palette.red, style = SolType.Body) }
                                Text(solTr("密钥仅用于向所选服务认证。将发送最多两条简短试聊，可能消耗该服务的额度。成功后切换对话模型。",
                                    "Your key authenticates only with this provider. Up to two short chat tests may use its quota. Success switches your chat model."),
                                    color = palette.ink2, style = SolType.Caption.copy(lineHeight = 18.sp))
                            }
                        }
                    }
                    if (!quick) {
                        val clipboard = !direct && pasted.isBlank() && reuse == null && baseField.isBlank() && done == null
                        val canStart = ready || done != null || clipboard
                        Surface(onClick = {
                            if (done != null) onSuccess(success + " · " + done.model)
                            else if (clipboard) {
                                val value = runCatching {
                                    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                                    if (clip?.itemCount == 1) clip.getItemAt(0).text?.toString() else null
                                }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 8192 }
                                noClip = value == null
                                if (value != null) { pasted = value; additionalKey = ""; chosen = null; result = null; pasteNow = true }
                            } else configure()
                        }, enabled = !busy && canStart,
                            color = if (canStart) primary.obsidianBg else primary.segmentTrack,
                            shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth().testTag("setup-activate")) {
                            Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically) {
                                if (busy) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = primary.obsidianFg, strokeWidth = 2.dp)
                                    Spacer(Modifier.width(9.dp))
                                }
                                Text(stage?.let {
                                    if (direct && it == Flow.Stage.CHAT) solTr("正在测试指定模型", "Testing your model")
                                    else stageText(it)
                                } ?: if (done != null) solTr("完成", "Done")
                                    else if (direct) solTr("测试并启用", "Test and activate")
                                    else if (clipboard) solTr("粘贴并自动配置", "Paste and set up")
                                    else solTr("自动配置并启用", "Set up and activate"),
                                    color = if (canStart) primary.obsidianFg else palette.ink3,
                                    style = SolType.Body.copy(fontWeight = FontWeight.SemiBold))
                            }
                        }
                        if (done == null && !busy) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                if (direct || account != null) TextButton(onClick = {
                                    leave()
                                }) { Text(solTr("返回智能配置", "Back to automatic setup"), color = palette.blue) }
                                TextButton(onClick = onManual) { Text(if (direct) solTr("高级设置", "Advanced setup") else solTr("手动添加", "Manual setup"), color = palette.ink2) }
                            }
                        }
                    }
                }
            }
        }
    }
}
