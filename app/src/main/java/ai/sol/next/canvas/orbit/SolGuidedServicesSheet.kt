/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.plugins.SolGuidedServiceCatalog
import ai.sol.next.core.plugins.SolRemoteMcpOAuthClient
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Built-in Guided Service Integration Hub (`内置服务接入与官方远程授权`):
 *  - Authentic brand logos ([SolServiceBrandBadge]) for Notion, Sentry, GitHub, Cloudflare Workers AI,
 *    Cloudflare MCP, Linear, Figma, Supabase, Vercel, Stripe, Groq Cloud AI, Slack.
 *  - Official Remote OAuth 2.1 + PKCE (`S256`) + RFC 9728/8414/7591 discovery -> browser authorization ->
 *    `solnext://auth/mcp-oauth` auto-callback -> AES-256 encrypted storage + live tool discovery!
 *  - Step-by-step guided onboarding for Cloudflare Workers AI (`Account ID + API Token + Edge Models`)
 *    and fallback manual Token setup whenever an enterprise server restricts mobile DCR.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SolGuidedServicesSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenGitHubHub: () -> Unit = {},
    initialHighlightServiceId: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mcpState by app.mcpA2aStore.state.collectAsState()
    val githubState by app.githubHub.state.collectAsState()
    val customProfiles by app.settings.customModelProfiles.collectAsState()

    var selectedCategory by remember { mutableStateOf(SolGuidedServiceCatalog.Category.ALL) }
    var expandedServiceId by remember(initialHighlightServiceId) { mutableStateOf(initialHighlightServiceId) }
    var highlightedId by remember(initialHighlightServiceId) { mutableStateOf(initialHighlightServiceId) }
    var busyServiceId by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    // Guided onboarding fields for expanded service
    var accountIdInput by remember(expandedServiceId) { mutableStateOf("") }
    var tokenInput by remember(expandedServiceId) { mutableStateOf("") }
    var selectedModel by remember(expandedServiceId) {
        val spec = expandedServiceId?.let { SolGuidedServiceCatalog.findById(it) }
        mutableStateOf(spec?.defaultModel.orEmpty())
    }
    var showTokenPlain by remember { mutableStateOf(false) }
    var showManualFallback by remember(expandedServiceId) { mutableStateOf(false) }

    LaunchedEffect(initialHighlightServiceId) {
        if (!initialHighlightServiceId.isNullOrBlank()) {
            expandedServiceId = initialHighlightServiceId
            highlightedId = initialHighlightServiceId
            delay(2_600L)
            highlightedId = null
        }
    }

    val filteredServices = remember(selectedCategory) {
        when (selectedCategory) {
            SolGuidedServiceCatalog.Category.ALL -> SolGuidedServiceCatalog.SERVICES
            SolGuidedServiceCatalog.Category.OFFICIAL_OAUTH -> SolGuidedServiceCatalog.SERVICES.filter {
                it.authKind == SolGuidedServiceCatalog.AuthKind.REMOTE_MCP_OAUTH ||
                    it.authKind == SolGuidedServiceCatalog.AuthKind.GITHUB_OAUTH
            }
            else -> SolGuidedServiceCatalog.SERVICES.filter { it.category == selectedCategory }
        }
    }

    fun isServiceConnected(spec: SolGuidedServiceCatalog.ServiceSpec): Pair<Boolean, String> {
        return when (spec.authKind) {
            SolGuidedServiceCatalog.AuthKind.CLOUD_AI_GUIDED -> {
                val hostHint = if (spec.id == "cloudflare_workers_ai") "api.cloudflare.com" else "api.groq.com"
                val matched = customProfiles.firstOrNull { it.baseUrl.contains(hostHint, ignoreCase = true) }
                if (matched != null) true to "已接入 · ${matched.modelId.take(20)}" else false to "引导接入"
            }
            else -> {
                val srv = mcpState.mcpServers.firstOrNull {
                    it.enabled && (it.endpointUrl.equals(spec.endpointUrl, ignoreCase = true) ||
                        it.name.equals(spec.name, ignoreCase = true))
                }
                when {
                    srv != null -> true to "已连接 · ${srv.discoveredTools.size} 工具"
                    spec.id == "github_mcp" && githubState.connected && githubState.username.isNotBlank() ->
                        false to "1 键复用 @${githubState.username}"
                    else -> false to spec.authKind.badgeZh
                }
            }
        }
    }

    fun launchBrowserUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            Toast.makeText(context, "无法打开浏览器：$url", Toast.LENGTH_SHORT).show()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "内置服务接入与官方授权",
                        style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = "Notion / Sentry / GitHub / Cloudflare 等官方远程 OAuth 与引导配置",
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text("完成", color = palette.blue, fontWeight = FontWeight.SemiBold)
                }
            }

            // Category filter strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SolGuidedServiceCatalog.Category.entries.forEach { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = cat },
                        label = { Text(cat.labelZh, fontSize = 12.sp) },
                    )
                }
            }

            statusBanner?.let { (ok, msg) ->
                Text(
                    text = msg,
                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                    color = if (ok) palette.green else Color(0xFFDC2626),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (ok) palette.greenSoft else Color(0x18DC2626))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                filteredServices.forEach { spec ->
                    val (connected, statusPill) = isServiceConnected(spec)
                    val isExpanded = expandedServiceId == spec.id
                    val isHighlighted = highlightedId == spec.id
                    val borderColor by animateColorAsState(
                        targetValue = when {
                            isHighlighted -> palette.blue
                            isExpanded -> palette.blue.copy(alpha = 0.55f)
                            connected -> palette.green.copy(alpha = 0.45f)
                            else -> palette.border
                        },
                        animationSpec = tween(350),
                        label = "serviceBorder",
                    )
                    val cardBg by animateColorAsState(
                        targetValue = if (isHighlighted) palette.blueContainer.copy(alpha = 0.42f) else palette.surface,
                        animationSpec = tween(350),
                        label = "serviceBg",
                    )

                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(if (isHighlighted) 2.dp else 1.dp, borderColor),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        expandedServiceId = if (isExpanded) null else spec.id
                                        statusBanner = null
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                SolServiceBrandBadge(
                                    brandId = spec.brandId,
                                    size = 42.dp,
                                    isDark = palette.isDark,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = spec.name,
                                            style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = statusPill,
                                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (connected) palette.green else palette.onBlueContainer,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(if (connected) palette.greenSoft else palette.blueContainer)
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                    Text(
                                        text = spec.tagline,
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink3,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = if (isExpanded) "收起" else "接入 ›",
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                )
                            }

                            AnimatedVisibility(visible = isExpanded) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    // Step-by-step guided onboarding checklist
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(palette.surfaceHigh)
                                            .padding(11.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Text(
                                            text = "接入引导",
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink2,
                                        )
                                        spec.guideSteps.forEachIndexed { idx, step ->
                                            Text(
                                                text = "${idx + 1}. $step",
                                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                                color = palette.ink3,
                                            )
                                        }
                                    }

                                    when (spec.authKind) {
                                        SolGuidedServiceCatalog.AuthKind.REMOTE_MCP_OAUTH -> {
                                            val isBusy = busyServiceId == spec.id
                                            Button(
                                                enabled = !isBusy,
                                                onClick = {
                                                    busyServiceId = spec.id
                                                    statusBanner = true to "正在探测 ${spec.name} 官方 OAuth 2.1 授权端点…"
                                                    scope.launch {
                                                        val res = SolRemoteMcpOAuthClient.discoverAndPrepareAuthorization(spec)
                                                        busyServiceId = null
                                                        if (res.ok && res.authorizationUrl.isNotBlank()) {
                                                            statusBanner = true to res.message
                                                            launchBrowserUrl(res.authorizationUrl)
                                                        } else {
                                                            statusBanner = false to res.message
                                                            showManualFallback = true
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                                colors = ButtonDefaults.buttonColors(containerColor = palette.blue),
                                            ) {
                                                Text(
                                                    text = if (isBusy) "正在连接官方授权服务器…" else "前往 ${spec.name} 官方远程授权 (OAuth 2.1)",
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                TextButton(onClick = { launchBrowserUrl(spec.officialPortalUrl) }) {
                                                    Text("打开官方密钥页 ↗", fontSize = 12.sp, color = palette.blue)
                                                }
                                                TextButton(onClick = { showManualFallback = !showManualFallback }) {
                                                    Text(
                                                        if (showManualFallback) "隐藏 Token 手动接入" else "改用官方 Token 接入",
                                                        fontSize = 12.sp,
                                                        color = palette.ink3,
                                                    )
                                                }
                                            }
                                            AnimatedVisibility(visible = showManualFallback) {
                                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    OutlinedTextField(
                                                        value = tokenInput,
                                                        onValueChange = { tokenInput = it },
                                                        label = { Text(spec.tokenLabel, fontSize = 12.sp) },
                                                        placeholder = { Text(spec.tokenPlaceholder, fontSize = 12.sp) },
                                                        singleLine = true,
                                                        visualTransformation = if (showTokenPlain) VisualTransformation.None else PasswordVisualTransformation(),
                                                        modifier = Modifier.fillMaxWidth(),
                                                    )
                                                    OutlinedButton(
                                                        enabled = tokenInput.isNotBlank() && busyServiceId == null,
                                                        onClick = {
                                                            busyServiceId = spec.id
                                                            scope.launch {
                                                                val (ok, msg) = app.mcpA2aStore.addAndSyncMcpServer(
                                                                    name = spec.name,
                                                                    endpointUrl = spec.endpointUrl,
                                                                    bearerToken = tokenInput.trim(),
                                                                )
                                                                busyServiceId = null
                                                                statusBanner = ok to msg
                                                                if (ok) tokenInput = ""
                                                            }
                                                        },
                                                        modifier = Modifier.fillMaxWidth(),
                                                    ) {
                                                        Text("验证并接入 ${spec.name} MCP")
                                                    }
                                                }
                                            }
                                        }

                                        SolGuidedServiceCatalog.AuthKind.GITHUB_OAUTH -> {
                                            val ghTok = remember(githubState) {
                                                runCatching { app.githubHub.currentTokenForPrivateOta() }.getOrDefault("")
                                            }
                                            if (ghTok.isNotBlank()) {
                                                Button(
                                                    enabled = busyServiceId == null,
                                                    onClick = {
                                                        busyServiceId = spec.id
                                                        scope.launch {
                                                            val (ok, msg) = app.mcpA2aStore.addAndSyncMcpServer(
                                                                name = "GitHub",
                                                                endpointUrl = spec.endpointUrl,
                                                                bearerToken = ghTok,
                                                            )
                                                            busyServiceId = null
                                                            statusBanner = ok to msg
                                                        }
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue),
                                                ) {
                                                    Text("一键复用 GitHub 官方授权接入 (@${githubState.username})")
                                                }
                                            } else {
                                                Button(
                                                    onClick = {
                                                        onDismiss()
                                                        onOpenGitHubHub()
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue),
                                                ) {
                                                    Text("前往 GitHub 官方远程登录授权")
                                                }
                                            }
                                        }

                                        SolGuidedServiceCatalog.AuthKind.CLOUD_AI_GUIDED -> {
                                            if (spec.requiresAccountId) {
                                                OutlinedTextField(
                                                    value = accountIdInput,
                                                    onValueChange = { accountIdInput = it },
                                                    label = { Text("Cloudflare Account ID", fontSize = 12.sp) },
                                                    placeholder = { Text(spec.accountIdPlaceholder, fontSize = 12.sp) },
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                            OutlinedTextField(
                                                value = tokenInput,
                                                onValueChange = { tokenInput = it },
                                                label = { Text(spec.tokenLabel, fontSize = 12.sp) },
                                                placeholder = { Text(spec.tokenPlaceholder, fontSize = 12.sp) },
                                                singleLine = true,
                                                visualTransformation = if (showTokenPlain) VisualTransformation.None else PasswordVisualTransformation(),
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                            if (spec.quickModels.isNotEmpty()) {
                                                Text(
                                                    text = "推荐模型（点选切换）",
                                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                    color = palette.ink2,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    spec.quickModels.forEach { m ->
                                                        FilterChip(
                                                            selected = selectedModel == m,
                                                            onClick = { selectedModel = m },
                                                            label = {
                                                                Text(
                                                                    m.substringAfterLast('/'),
                                                                    fontSize = 11.5.sp,
                                                                    maxLines = 1,
                                                                )
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                OutlinedButton(
                                                    onClick = { launchBrowserUrl(spec.officialPortalUrl) },
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text("打开官网获取 ↗", fontSize = 12.5.sp)
                                                }
                                                Button(
                                                    enabled = tokenInput.isNotBlank() && (!spec.requiresAccountId || accountIdInput.isNotBlank()),
                                                    onClick = {
                                                        val resolvedBase = if (spec.id == "cloudflare_workers_ai") {
                                                            SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl(accountIdInput)
                                                        } else {
                                                            spec.endpointUrl
                                                        }
                                                        if (resolvedBase.isBlank()) {
                                                            statusBanner = false to "请填写有效的 Cloudflare Account ID"
                                                            return@Button
                                                        }
                                                        val modelToUse = selectedModel.ifBlank { spec.defaultModel }
                                                        scope.launch {
                                                            withContext(Dispatchers.IO) {
                                                                app.settings.addCustomModelProfile(
                                                                    displayName = spec.name,
                                                                    baseUrl = resolvedBase,
                                                                    modelId = modelToUse,
                                                                    apiKey = tokenInput.trim(),
                                                                    effort = "low",
                                                                    activateNow = true,
                                                                    authMode = "api_key",
                                                                    subscriptionProvider = spec.id,
                                                                )
                                                            }
                                                            statusBanner = true to "✓ 已接入并启用 ${spec.name}（$modelToUse）"
                                                            tokenInput = ""
                                                        }
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue),
                                                ) {
                                                    Text("保存并启用", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}
