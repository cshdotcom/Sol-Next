/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.superapp.CustomSetup
import ai.sol.next.superapp.ModelSetupProbe
import ai.sol.next.superapp.ModelSetupWire
import ai.sol.next.auth.SolSubscriptionOAuthManager
import ai.sol.next.bridge.ResponsesRelayPolicy
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.plugins.SolGuidedServiceCatalog
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.skydive.SolOfficialSkydiveService
import ai.sol.next.skydive.SolOpenAiPkceLogin
import ai.sol.next.skydive.SolSkydiveLaunchActivity
import ai.sol.next.skydive.OfficialSkydiveStatus
import ai.sol.next.skydive.accountBadge
import ai.sol.next.ui.graphics.Sol3DFloatingPill
import ai.sol.next.ui.graphics.Sol3DSegmentedTrack
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.graphics.sol3DFresnelRimBrush
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.core.content.ContextCompat
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Sol Next Top-Left Anchored Material 3 Model Dropdown Card.
 * Supports built-in DeepSeek Flash/Pro, custom Sub2API / New API / BYOK profiles,
 * 1-tap "只换模型名字" (model-name-only switch without re-entering URL/Key), and editing.
 */
@Composable
internal fun OrbitModelDropdownMenu(
    expanded: Boolean,
    palette: OrbitPalette,
    activeProfileId: String,
    customProfiles: List<SolSettingsStore.CustomModelProfile>,
    deepseekEffort: String,
    onDismiss: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onSelectEffort: (String) -> Unit,
    onRequestAddCustomModel: () -> Unit,
    onOpenAdvancedModelSettings: () -> Unit,
    onQuickSwitchModelId: (profileId: String, newModelId: String) -> Unit = { _, _ -> },
    onEditCustomProfile: (SolSettingsStore.CustomModelProfile) -> Unit = {},
    trialRemainingLabel: String = "",
    onOpenTrialCredit: () -> Unit = {},
) {
    var effortExpanded by remember(expanded) { mutableStateOf(false) }
    var quickSwitchTarget by remember { mutableStateOf<SolSettingsStore.CustomModelProfile?>(null) }

    val activeCustom = remember(activeProfileId, customProfiles) {
        customProfiles.firstOrNull { it.id == activeProfileId }
    }

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        offset = DpOffset(x = 0.dp, y = 6.dp),
        shape = RoundedCornerShape(24.dp),
        containerColor = palette.menuBg,
        shadowElevation = 10.dp,
        modifier = Modifier
            .widthIn(min = 278.dp, max = 324.dp)
            .testTag("orbit-model-picker-sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        ) {
            if (customProfiles.isEmpty()) {
                Sol3DSpatialCard(
                    onClick = {
                        onDismiss()
                        onRequestAddCustomModel()
                    },
                    shape = RoundedCornerShape(20.dp),
                    containerColor = palette.blueContainer.copy(alpha = 0.56f),
                    borderColor = palette.blue,
                    isDark = palette.isDark,
                    accentTint = palette.blue,
                    elevation = 5.dp,
                    interactiveTilt = true,
                    maxTiltDeg = 4.5f,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("orbit-configure-model-option"),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                            OrbitSparkleMark(size = 15.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = solTr("配置您的 AI 模型", "Configure Your AI Model"),
                                style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = solTr("点击接入自有 API Key、模型套餐或本地模型", "Connect your API key, subscription, or local model"),
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (customProfiles.isNotEmpty()) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(vertical = 5.dp),
                    color = palette.hairline,
                )
                customProfiles.forEach { profile ->
                    OrbitDropdownModelRow(
                        palette = palette,
                        brandId = inferProviderBrandId(profile.displayName, profile.baseUrl, profile.modelId),
                        title = profile.displayName,
                        subtitle = profile.modelId,
                        badge = profileBadgeLabel(profile),
                        selected = activeProfileId == profile.id,
                        onQuickSwapModel = {
                            onDismiss()
                            quickSwitchTarget = profile
                        },
                        onEdit = {
                            onDismiss()
                            onEditCustomProfile(profile)
                        },
                        onDelete = { onDeleteCustomProfile(profile.id) },
                        onClick = {
                            onSelectProfile(profile.id)
                            onDismiss()
                        },
                    )
                }
            }

            // 1-Tap "只换模型名字" bar when a custom/Sub2API/New API profile is active
            if (activeCustom != null) {
                Sol3DSpatialCard(
                    onClick = {
                        onDismiss()
                        quickSwitchTarget = activeCustom
                    },
                    shape = RoundedCornerShape(16.dp),
                    containerColor = palette.blueContainer.copy(alpha = 0.52f),
                    borderColor = palette.blue.copy(alpha = 0.35f),
                    isDark = palette.isDark,
                    accentTint = palette.blue,
                    elevation = 4.dp,
                    contentPadding = PaddingValues(horizontal = 13.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("orbit-quick-swap-model-btn"),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OrbitIcon(OrbitIconKind.LAYERS, palette.blue, 15.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = solTr("只换模型名字（保留当前接口与 Key）", "Swap Model ID Only (Keep URL & Key)"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.blue,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${solTr("当前", "Current")}: ${activeCustom.modelId}",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.blue, 14.dp)
                    }
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                modifier = Modifier.padding(vertical = 6.dp),
                color = palette.hairline,
            )

            val normalizedMode = when (deepseekEffort.trim().lowercase()) {
                "medium", "balanced" -> "medium"
                "high", "deep", "max" -> "high"
                else -> "low"
            }
            val responseModeLabel = when (normalizedMode) {
                "medium" -> solTr("标准模式", "Balanced")
                "high" -> solTr("深度模式", "Deep")
                else -> solTr("极速模式", "Fast")
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { effortExpanded = !effortExpanded }
                    .padding(start = 46.dp, end = 18.dp, top = 10.dp, bottom = 10.dp)
                    .testTag("orbit-effort-toggle"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = solTr("响应模式", "Response Mode"),
                    style = SolType.Body.copy(fontSize = 15.sp, fontWeight = FontWeight.Normal),
                    color = palette.ink,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = responseModeLabel,
                    style = SolType.Micro.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                )
                Spacer(Modifier.width(6.dp))
                OrbitIcon(
                    kind = if (effortExpanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    tint = palette.ink2,
                    size = 15.dp,
                )
            }

            AnimatedVisibility(visible = effortExpanded) {
                Column(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                    OrbitEffortOptionRow(
                        palette = palette,
                        label = solTr("极速模式（默认 · 响应最快）", "Fast (Default · Lowest latency)"),
                        selected = normalizedMode == "low",
                        onClick = {
                            onSelectEffort("low")
                            onDismiss()
                        },
                    )
                    OrbitEffortOptionRow(
                        palette = palette,
                        label = solTr("标准模式（速度与质量平衡）", "Balanced (Speed & quality)"),
                        selected = normalizedMode == "medium",
                        onClick = {
                            onSelectEffort("medium")
                            onDismiss()
                        },
                    )
                    OrbitEffortOptionRow(
                        palette = palette,
                        label = solTr("深度模式（复杂规划与代码分析）", "Deep (Complex planning & code)"),
                        selected = normalizedMode == "high",
                        onClick = {
                            onSelectEffort("high")
                            onDismiss()
                        },
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                modifier = Modifier.padding(vertical = 6.dp),
                color = palette.hairline,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onDismiss()
                        onRequestAddCustomModel()
                    }
                    .padding(horizontal = 16.dp, vertical = 11.dp)
                    .testTag("orbit-add-custom-model-btn"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    OrbitIcon(OrbitIconKind.PLUS, palette.blue, 18.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = solTr("添加模型服务商", "Add AI Provider"),
                        style = SolType.Body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                    )
                    Text(
                        text = solTr("支持兼容聚合中转 · 深度链接导入 · OAuth", "Supports gateways · Deep-link import · OAuth"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onDismiss()
                        onOpenAdvancedModelSettings()
                    }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    OrbitIcon(OrbitIconKind.LAYERS, palette.ink2, 16.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = solTr("CC-Switch 模型中枢 · JEV 引擎", "CC-Switch Model Hub · JEV Engine"),
                        style = SolType.Micro.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                    Text(
                        text = solTr("7 模块独立槽位 · 生图/生视频/视觉/本地模型/JEV", "7 Independent Slots · Image / Video / Vision / Local / JEV"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    quickSwitchTarget?.let { target ->
        OrbitQuickModelIdDialog(
            palette = palette,
            profile = target,
            onDismiss = { quickSwitchTarget = null },
            onConfirmModelId = { newModel ->
                quickSwitchTarget = null
                onQuickSwitchModelId(target.id, newModel)
            },
        )
    }
}

/** New API and Sub2API describe provider families, not a fixed transport. */
internal fun providerHint(kind: String?, saved: String?): String {
    val hint = SolProviderGateway.normalizeProtocol(saved)
    if (hint == SolProviderGateway.PROTO_AUTO_CHAT || hint == SolProviderGateway.PROTO_AUTO_RESPONSES) return hint
    val family = SolProviderGateway.normalizeProtocol(kind)
    return if (family == SolProviderGateway.PROTO_SUB2API || family == SolProviderGateway.PROTO_NEWAPI) family else hint
}

internal fun SolSettingsStore.CustomModelProfile.modelProtocol(model: String = modelId): String =
    if (authMode == "subscription_oauth") protocol
    else SolProviderGateway.automaticProtocol(baseUrl, protocol, model)

internal fun SolSettingsStore.CustomModelProfile.probeMetadata(): SolProviderGateway.ModelMetadata? =
    if (authMode == "subscription_oauth") null
    else SolProviderGateway.catalogMetadata(baseUrl, modelId, modelMetadata)

internal fun profileBadgeLabel(profile: SolSettingsStore.CustomModelProfile): String {
    if (profile.authMode == "subscription_oauth") return "订阅"
    return when (SolProviderGateway.normalizeProtocol(profile.protocol)) {
        SolProviderGateway.PROTO_SUB2API -> "聚合中转"
        SolProviderGateway.PROTO_NEWAPI -> "标准中转"
        SolProviderGateway.PROTO_ANTHROPIC -> "Claude"
        SolProviderGateway.PROTO_GEMINI -> "Gemini"
        else -> "API"
    }
}

/**
 * Accurately matches a provider preset by authoritative host/path first, then protocol (`sub2api`/`newapi`/`anthropic`/`gemini`),
 * then brand ID — preventing all 13 OpenAI-compatible presets from collapsing onto the first `PROTO_OPENAI` preset.
 */
internal fun matchProviderPreset(
    baseUrl: String,
    protocol: String = "",
    displayName: String = "",
    modelId: String = "",
): SolProviderGateway.ProviderPreset? {
    val cleanUrl = baseUrl.trim().lowercase()
    val normProto = SolProviderGateway.normalizeProtocol(protocol)

    // 1. Exact path/host matching (disambiguates volc_coding_plan vs volc_agent_plan, cloudflare, groq, etc.)
    if (cleanUrl.isNotEmpty()) {
        when {
            "volces.com" in cleanUrl && "/coding" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "volc_coding_plan" }?.let { return it }
            "volces.com" in cleanUrl && "/plan" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "volc_agent_plan" }?.let { return it }
            "volces.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "volc_coding_plan" }?.let { return it }
            "cloudflare.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "cloudflare_workers_ai" }?.let { return it }
            "api.groq.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "groq" }?.let { return it }
            "api.x.ai" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "xai_grok" }?.let { return it }
            "moonshot." in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "kimi" }?.let { return it }
            "bigmodel.cn" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "zhipu_glm" }?.let { return it }
            "together.xyz" in cleanUrl || "together.ai" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "together" }?.let { return it }
            "dashscope.aliyuncs.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "qwen" }?.let { return it }
            "siliconflow." in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "siliconflow" }?.let { return it }
            "openrouter.ai" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "openrouter" }?.let { return it }
            "api.deepseek.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "deepseek" }?.let { return it }
            "api.openai.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "openai" }?.let { return it }
            "api.anthropic.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "claude" }?.let { return it }
            "generativelanguage.googleapis.com" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "gemini" }?.let { return it }
            ":11434" in cleanUrl || ":1234" in cleanUrl || "ollama" in cleanUrl ->
                SolProviderGateway.PRESETS.firstOrNull { it.id == "ollama" }?.let { return it }
        }
    }

    // 2. Explicit non-generic wire protocol matching
    when (normProto) {
        SolProviderGateway.PROTO_SUB2API -> SolProviderGateway.PRESETS.firstOrNull { it.id == "sub2api" }?.let { return it }
        SolProviderGateway.PROTO_NEWAPI -> SolProviderGateway.PRESETS.firstOrNull { it.id == "newapi" }?.let { return it }
        SolProviderGateway.PROTO_ANTHROPIC -> SolProviderGateway.PRESETS.firstOrNull { it.id == "claude" }?.let { return it }
        SolProviderGateway.PROTO_GEMINI -> SolProviderGateway.PRESETS.firstOrNull { it.id == "gemini" }?.let { return it }
    }

    // 3. Brand inference fallback (respects displayName/modelId without colliding on PROTO_OPENAI)
    val brand = inferProviderBrandId(displayName, baseUrl, modelId)
    val presetId = when (brand) {
        "volc" -> if ("agent" in displayName.lowercase() || "plan" in cleanUrl) "volc_agent_plan" else "volc_coding_plan"
        "cloudflare" -> "cloudflare_workers_ai"
        "xai" -> "xai_grok"
        "zhipu" -> "zhipu_glm"
        else -> brand
    }
    return SolProviderGateway.PRESETS.firstOrNull { it.id == presetId }
}

internal fun isPlaceholderOrTemplateUrl(rawUrl: String): Boolean {
    val low = rawUrl.trim().lowercase()
    if (low.isEmpty()) return true
    if (ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(low)) return true
    return "your-sub2api.example.com" in low ||
        "your-newapi.example.com" in low ||
        "your-gateway.com" in low ||
        "{account_id}" in low ||
        "%7baccount_id%7d" in low ||
        ".example.com" in low ||
        ".example/" in low
}

internal fun extractCloudflareAccountId(url: String): String {
    val m = Regex("""/accounts/([A-Za-z0-9_-]{8,64})/ai""", RegexOption.IGNORE_CASE).find(url)
    val found = m?.groupValues?.getOrNull(1).orEmpty()
    return if (found.equals("account_id", ignoreCase = true)) "" else found
}

@Composable
private fun OrbitDropdownModelRow(
    palette: OrbitPalette,
    brandId: String = "ai_generic",
    title: String,
    subtitle: String,
    badge: String?,
    selected: Boolean,
    onQuickSwapModel: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hasActions = onQuickSwapModel != null || onEdit != null || onDelete != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SolServiceBrandBadge(
                brandId = brandId,
                size = 28.dp,
                isDark = palette.isDark,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = SolType.Body.copy(
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!badge.isNullOrBlank()) {
                        Text(
                            text = solTr(badge),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(palette.surface)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                OrbitIcon(OrbitIconKind.CHECK, palette.blue, 16.dp)
            }
        }

        if (hasActions) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 36.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onQuickSwapModel != null) {
                    val swapDesc = solTr("只换模型名", "Swap Model ID")
                    Surface(
                        onClick = onQuickSwapModel,
                        shape = SolShapes.Pill,
                        color = palette.blueContainer.copy(alpha = 0.62f),
                        modifier = Modifier.semantics { contentDescription = "$swapDesc $title" },
                    ) {
                        Text(
                            text = solTr("换模型", "Swap"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.blue,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (onEdit != null) {
                    val editDesc = solTr("编辑服务商", "Edit provider")
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier
                            .size(28.dp)
                            .semantics { contentDescription = "$editDesc $title" },
                    ) {
                        OrbitIcon(OrbitIconKind.EDIT, palette.ink3, 14.dp)
                    }
                }
                if (onDelete != null) {
                    val delDesc = solTr("删除自定义模型", "Delete model")
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .size(28.dp)
                            .semantics { contentDescription = "$delDesc $title" },
                    ) {
                        OrbitIcon(OrbitIconKind.TRASH, palette.ink3, 14.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitEffortOptionRow(
    palette: OrbitPalette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 14.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                OrbitIcon(OrbitIconKind.CHECK, palette.blue, 15.dp)
            }
        }
        Text(
            text = label,
            style = SolType.Micro.copy(
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (selected) palette.blue else palette.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Instant Model-Name-Only Switcher Dialog (`只换模型名`):
 * Keeps the provider and credentials while resolving the transport for the selected model.
 * Supports searching cached/preset models AND 1-tap live `/v1/models` refresh for Sub2API / New API.
 */
@Composable
internal fun OrbitQuickModelIdDialog(
    palette: OrbitPalette,
    profile: SolSettingsStore.CustomModelProfile,
    onDismiss: () -> Unit,
    onConfirmModelId: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var modelInput by remember(profile.id) { mutableStateOf(profile.modelId) }
    var quickCatalog by remember(profile) { mutableStateOf<List<String>?>(null) }
    val fetchedModels = quickCatalog ?: remember(profile) {
        val presetModels = matchProviderPreset(
            baseUrl = profile.baseUrl,
            protocol = profile.protocol,
            displayName = profile.displayName,
            modelId = profile.modelId,
        )?.quickModels.orEmpty()
        SolProviderGateway.filterAllowedModels(profile.cachedModels + presetModels, profile.baseUrl)
    }
    var fetching by remember { mutableStateOf(false) }
    var fetchMsg by remember { mutableStateOf<String?>(null) }

    val filteredModels = remember(modelInput, fetchedModels) {
        val q = modelInput.trim()
        val list = if (q.isEmpty() || fetchedModels.any { it.equals(q, ignoreCase = true) }) {
            fetchedModels
        } else {
            fetchedModels.filter { it.contains(q, ignoreCase = true) }
        }
        list.take(16)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.sheetBg,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = solTr("只换模型名字", "Swap Model ID"),
                    style = SolType.Title.copy(fontSize = 18.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = "${profile.displayName} · ${solTr("保留接口与 API Key 不变", "Keep URL & API Key unchanged")}",
                    style = SolType.Micro.copy(fontSize = 12.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 390.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("orbit-quick-model-id-dialog"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = { modelInput = it },
                    label = { Text(solTr("输入或选择 Model ID", "Enter or select Model ID")) },
                    placeholder = { Text("claude-sonnet-4-6 / gpt-5.4 / deepseek-flash") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("orbit-quick-model-id-input"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = fetchMsg ?: solTr("点选下方模型或从网关实时拉取", "Pick a model below or fetch from gateway"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = if (fetchMsg?.startsWith("✓") == true) palette.green else palette.ink3,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            if (fetching) return@OutlinedButton
                            fetching = true
                            fetchMsg = "Fetching /v1/models…"
                            scope.launch {
                                val res = fetchGatewayModelsSafely(
                                    baseUrl = profile.baseUrl,
                                    apiKey = profile.apiKey,
                                    protocol = profile.modelProtocol(),
                                )
                                fetching = false
                                fetchMsg = res.message
                                quickCatalog = res.models
                            }
                        },
                        enabled = !fetching,
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("orbit-quick-model-fetch-btn"),
                    ) {
                        Text(if (fetching) solTr("拉取中…", "Fetching…") else solTr("拉取模型", "Fetch Models"), fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }

                if (filteredModels.isNotEmpty()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        filteredModels.forEach { mdl ->
                            val selected = modelInput.trim().equals(mdl, ignoreCase = true)
                            Surface(
                                onClick = { modelInput = mdl },
                                shape = RoundedCornerShape(13.dp),
                                color = if (selected) palette.blueContainer.copy(alpha = 0.65f) else palette.surface,
                                border = BorderStroke(
                                    0.75.dp,
                                    if (selected) palette.blue else palette.border,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = mdl,
                                        style = SolType.Micro.copy(
                                            fontSize = 12.5.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                        color = if (selected) palette.onBlueContainer else palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (selected) {
                                        OrbitIcon(OrbitIconKind.CHECK, palette.blue, 14.dp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(solTr("取消", "Cancel")) }
        },
        confirmButton = {
            TextButton(
                enabled = !fetching && selectableCustomChatModel(modelInput, profile.baseUrl, quickCatalog),
                onClick = { onConfirmModelId(modelInput.trim()) },
                modifier = Modifier.testTag("orbit-quick-model-confirm-btn"),
            ) {
                Text(solTr("立即切换", "Switch Now"), fontWeight = FontWeight.SemiBold, color = palette.blue)
            }
        },
    )
}

/**
 * Mature Sol Next Native Model & Provider Studio Bottom Sheet:
 * 1. **中转与 API (`Sub2API` / `New API` / `DeepSeek` / `OpenAI` / `Claude` / `Ollama`)**:
 *    - Provider presets with automatic endpoint detection
 *    - Live `/v1/models` catalog discovery with searchable chips (supports model-name-only editing!)
 *    - Live connectivity test + latency ms + New API / Sub2API quota balance lookup
 * 2. **一键导入 (`Deep-Link` Deep-Link / JSON)**:
 *    - Paste `ccswitch://v1/import?...`, `solnext://v1/import?...`, or JSON config to auto-fill everything.
 * 3. **订阅 OAuth (`OpenRouter PKCE` / `GitHub Models` / Subscription Token)**
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitAddCustomModelDialog(
    palette: OrbitPalette,
    subscriptionOAuth: SolSubscriptionOAuthManager,
    editingProfile: SolSettingsStore.CustomModelProfile? = null,
    onDismiss: () -> Unit,
    onLaunchedExternalOAuth: (String) -> Unit,
    onSave: (
        displayName: String,
        baseUrl: String,
        modelId: String,
        apiKey: String,
        effort: String,
        authMode: String,
        subscriptionProvider: String,
        protocol: String,
        cachedModels: List<String>,
        modelMetadata: List<SolProviderGateway.ModelMetadata>,
    ) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isEditing = editingProfile != null
    val language = LocalSolLanguage.current
    fun trMsg(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val authRev by SolOpenAiPkceLogin.authRevision.collectAsState()
    val authSyncResult by SolOpenAiPkceLogin.lastAuthSyncResult.collectAsState()
    val chatGptAuthSnapshot by produceState(
        initialValue = Pair(false, null as String?),
        key1 = context,
        key2 = authRev,
    ) {
        value = withContext(Dispatchers.IO) {
            val signed = SolOpenAiPkceLogin.hasOfficialChatGptAuth(context)
            val ws = if (signed) SolOpenAiPkceLogin(context).currentWorkspaceId() else null
            signed to ws
        }
    }
    val chatGptSignedIn = chatGptAuthSnapshot.first
    val chatGptWorkspaceId = chatGptAuthSnapshot.second
    var retryingAuthSync by remember { mutableStateOf(false) }
    val skydiveState by SolOfficialSkydiveService.state.collectAsState()
    val solApp = remember(context) { context.applicationContext as? SolNextApp }

    var modeTab by remember(editingProfile?.id) {
        mutableStateOf(
            if (editingProfile?.authMode == "subscription_oauth") "subscription" else "api_key",
        )
    } // "api_key" | "import" | "subscription"

    var selectedSub by remember(editingProfile?.id) {
        mutableStateOf(
            SolSubscriptionOAuthManager.PROVIDERS.firstOrNull { it.id == editingProfile?.subscriptionProvider }
                ?: SolSubscriptionOAuthManager.PROVIDERS.first(),
        )
    }
    val isChatGptOfficial = modeTab == "subscription" && selectedSub.id == "chatgpt_plus"
    var displayName by remember(editingProfile?.id) { mutableStateOf(editingProfile?.displayName.orEmpty()) }
    var baseUrl by remember(editingProfile?.id) {
        mutableStateOf(editingProfile?.baseUrl?.ifBlank { "https://api.deepseek.com/v1" } ?: "https://api.deepseek.com/v1")
    }
    var modelId by remember(editingProfile?.id) { mutableStateOf(editingProfile?.modelId.orEmpty()) }
    var apiKey by remember(editingProfile?.id) { mutableStateOf(editingProfile?.apiKey.orEmpty()) }
    var subAccountId by remember(editingProfile?.id) {
        mutableStateOf(extractCloudflareAccountId(editingProfile?.baseUrl.orEmpty()))
    }
    var protocolHint by remember(editingProfile?.id) { mutableStateOf(editingProfile?.protocol) }
    fun currentProtocol() = SolProviderGateway.automaticProtocol(baseUrl, protocolHint, modelId)
    val protocol = remember(baseUrl, protocolHint, modelId) { currentProtocol() }
    fun changeService(next: String, hint: String?) {
        if (baseUrl != next && ccOrigin(baseUrl) != ccOrigin(next)) apiKey = ""
        baseUrl = next
        protocolHint = hint
    }
    var selectedPresetId by remember(editingProfile?.id) {
        mutableStateOf(
            matchProviderPreset(
                baseUrl = editingProfile?.baseUrl?.ifBlank { "https://api.deepseek.com/v1" } ?: "https://api.deepseek.com/v1",
                protocol = editingProfile?.protocol.orEmpty(),
                displayName = editingProfile?.displayName.orEmpty(),
                modelId = editingProfile?.modelId.orEmpty(),
            )?.id,
        )
    }
    var fetchedCatalog by remember(baseUrl, apiKey, protocol) { mutableStateOf<List<String>?>(null) }
    var fetchedModelMetadata by remember(baseUrl, apiKey, protocol) {
        mutableStateOf<List<SolProviderGateway.ModelMetadata>?>(null)
    }
    val commonEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
    val discoveredModels = fetchedCatalog ?: editingProfile?.takeIf {
        it.baseUrl == baseUrl && it.apiKey == apiKey &&
            SolProviderGateway.automaticProtocol(it.baseUrl, it.protocol, it.modelId) == protocol
    }?.cachedModels.orEmpty()
    val discoveredModelMetadata = fetchedModelMetadata ?: editingProfile?.takeIf {
        it.baseUrl == baseUrl && it.apiKey == apiKey &&
            SolProviderGateway.automaticProtocol(it.baseUrl, it.protocol, it.modelId) == protocol
    }?.modelMetadata.orEmpty()
    val catalogId = SolProviderGateway.catalogId(modelId, baseUrl)
    val selectedModelMetadata = discoveredModelMetadata.firstOrNull { it.id == catalogId }
    val reportedEfforts = SolProviderGateway.routeEfforts(catalogId, selectedModelMetadata,
        SolProviderGateway.resolveCodexWireProtocol(baseUrl, protocol, catalogId, selectedModelMetadata) ==
            SolProviderGateway.PROTO_OPENAI_RESPONSES)
    val availableEfforts = when {
        reportedEfforts.isNotEmpty() -> reportedEfforts
        selectedModelMetadata?.supportsReasoning == false -> listOf("none")
        else -> commonEfforts
    }
    var modelSearch by remember(baseUrl, apiKey, protocol) { mutableStateOf("") }
    var importRaw by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var effortChosen by remember(editingProfile?.id) { mutableStateOf(editingProfile != null) }
    var effort by remember(editingProfile?.id) { mutableStateOf(editingProfile?.effort ?: ai.sol.next.settings.defaultChatEffort) }
    val effectiveEffort = selectedModelMetadata?.preferredEffort(effort) ?: effort
    var customThinkingLevel by remember(editingProfile?.id) {
        mutableStateOf(editingProfile?.effort?.takeUnless { it in availableEfforts }.orEmpty())
    }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    var fetchingModels by remember { mutableStateOf(false) }
    var fetchModelsMsg by remember { mutableStateOf<String?>(null) }
    var testingConn by remember { mutableStateOf(false) }
    var testResultOk by remember { mutableStateOf<Boolean?>(null) }
    var testResultMsg by remember { mutableStateOf<String?>(null) }
    var rememberProbe by remember(editingProfile?.id) { mutableStateOf<(() -> Unit)?>(null) }

    val activePreset = remember(selectedPresetId, protocol, baseUrl, displayName, modelId) {
        selectedPresetId?.let { sid -> SolProviderGateway.PRESETS.firstOrNull { it.id == sid } }
            ?: matchProviderPreset(baseUrl, protocol, displayName, modelId)
    }
    val candidateModels = remember(discoveredModels, activePreset, modelSearch, baseUrl, fetchedCatalog) {
        val merged = SolProviderGateway.filterAllowedModels(
            fetchedCatalog ?: (discoveredModels + activePreset?.quickModels.orEmpty()),
            baseUrl,
        )
        val q = modelSearch.trim()
        if (q.isEmpty()) merged.take(30) else merged.filter { it.contains(q, ignoreCase = true) }.take(30)
    }

    val revision by androidx.compose.runtime.rememberUpdatedState(
        remember(editingProfile, displayName, modeTab, baseUrl, protocolHint, apiKey, modelId, effort,
            effortChosen, customThinkingLevel, selectedSub, subAccountId) { Any() },
    )
    // The legacy settings sheet uses the same catalog-only selection as the primary editor.
    suspend fun selectedChatModel(url: String, credential: String, subscription: Boolean): String? {
        val explicit = modelId.trim().ifBlank { if (subscription) selectedSub.defaultModel else "" }
        if (explicit.isNotBlank()) {
            if (selectableCustomChatModel(explicit, url, if (subscription) null else fetchedCatalog)) return explicit
            errorMsg = "请从最新目录中选择可用模型，或重新获取模型。"
            return null
        }
        if (subscription || ccOrigin(url) == null ||
            (!url.startsWith("https://", true) && !ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(url))) {
            errorMsg = "请检查服务地址或填写模型 ID。"
            return null
        }
        val guard = solApp?.let { ModelSetupGuard(it) }
        val start = revision
        fetchingModels = true
        return try {
            val result = if (fetchedCatalog == null) fetchGatewayModelsSafely(url, credential, currentProtocol()) else null
            val ids = result?.models ?: fetchedCatalog.orEmpty()
            val metadata = result?.modelMetadata ?: fetchedModelMetadata.orEmpty()
            val choice = withContext(Dispatchers.Default) { ModelCatalogChoice.choose(url, "chat", ids, metadata) }
            if (start !== revision || guard?.current() == false || modelId.isNotBlank() ||
                SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) != url ||
                SolSettingsStore.normalizeApiKey(apiKey) != credential) return null
            if (result?.catalogReceived == true) {
                fetchedCatalog = result.models
                fetchedModelMetadata = result.modelMetadata
            }
            if (result?.ok == false || choice == null || credential.isNotEmpty() && credential in choice) {
                errorMsg = "未找到可用对话模型，请核对服务地址、密钥或填写模型 ID。"
                return null
            }
            modelId = choice
            if (!effortChosen) effort = ai.sol.next.superapp.ModelSetupAdvisor.recommendedEffort(url, choice, metadata)
            choice
        } finally {
            fetchingModels = false
        }
    }

    fun resolveSubscriptionUrl(): String {
        val tpl = selectedSub.baseUrl.trim()
        if (!tpl.contains("{account_id}", ignoreCase = true)) return tpl
        val cleanId = subAccountId.trim()
        if (cleanId.isEmpty()) return ""
        return SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl(cleanId)
            .ifBlank { tpl.replace("{account_id}", cleanId, ignoreCase = true) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = palette.sheetBg,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp)
                .testTag("orbit-model-studio-sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SolOrbitLogoMark(size = 38.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = if (isEditing) solTr("编辑模型服务商", "Edit AI Provider") else solTr("添加模型服务商", "Add AI Provider"),
                        style = SolType.Title.copy(fontSize = 19.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = solTr("深度适配兼容聚合中转 · OpenAI · Claude · 一键导入", "Gateways · OpenAI · Claude · 1-Tap Import"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(solTr("关闭", "Close"), color = palette.ink2)
                }
            }

            // 3-Tab Studio Switch: 中转与 API | 深度链接导入 | 订阅 OAuth
            Sol3DSegmentedTrack(
                isDark = palette.isDark,
                trackColor = palette.surface,
                borderColor = palette.border,
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf(
                    "api_key" to solTr("中转与 API", "API & Gateways"),
                    "import" to solTr("一键导入", "1-Tap Import"),
                    "subscription" to solTr("订阅 OAuth", "OAuth"),
                ).forEach { (id, lbl) ->
                    val sel = modeTab == id
                    Surface(
                        onClick = { modeTab = id; errorMsg = null },
                        shape = SolShapes.Pill,
                        color = if (sel) (if (palette.isDark) palette.surfaceHigh else palette.menuBg) else Color.Transparent,
                        border = if (sel) {
                            BorderStroke(0.85.dp, sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.border))
                        } else {
                            null
                        },
                        shadowElevation = if (sel && !palette.isDark) 3.dp else 0.dp,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("orbit-model-tab-$id"),
                    ) {
                        Text(
                            text = lbl,
                            style = SolType.Micro.copy(
                                fontSize = 13.sp,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (sel) palette.ink else palette.ink3,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 9.dp),
                        )
                    }
                }
            }

            when (modeTab) {
                "import" -> {
                    Sol3DSpatialCard(
                        shape = RoundedCornerShape(20.dp),
                        containerColor = palette.blueContainer.copy(alpha = 0.50f),
                        borderColor = palette.blue.copy(alpha = 0.28f),
                        isDark = palette.isDark,
                        accentTint = palette.blue,
                        elevation = 4.dp,
                        contentPadding = PaddingValues(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("粘贴导入链接或 JSON 配置，自动识别接口地址、密钥与默认模型。"),
                            style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = palette.ink,
                        )
                    }
                    Sol3DSpatialCard(
                        shape = RoundedCornerShape(22.dp),
                        containerColor = palette.surface,
                        borderColor = palette.border,
                        isDark = palette.isDark,
                        elevation = if (palette.isDark) 5.dp else 8.dp,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            OutlinedTextField(
                                value = importRaw,
                                onValueChange = { importRaw = it; errorMsg = null },
                                label = { Text(ai.sol.next.i18n.SolLabels.show("粘贴导入链接或 JSON 配置")) },
                                placeholder = { Text("ccswitch://v1/import?name=MyGateway&endpoint=https://.../v1&apiKey=...") },
                                minLines = 3,
                                maxLines = 5,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("orbit-ccswitch-import-input"),
                            )
                            Sol3DFloatingPill(
                                onClick = {
                                    val parsed = SolProviderGateway.parseCcSwitchImport(importRaw)
                                    if (parsed == null) {
                                        errorMsg = "未能识别该配置，请确认粘贴的是完整的 ccswitch:// 链接或 JSON 对象"
                                    } else {
                                        displayName = parsed.displayName
                                        changeService(parsed.baseUrl.ifBlank { baseUrl }, parsed.protocol)
                                        if (parsed.apiKey.isNotBlank()) apiKey = parsed.apiKey
                                        modelId = parsed.modelId
                                        selectedPresetId = matchProviderPreset(baseUrl, currentProtocol(), displayName, modelId)?.id
                                        errorMsg = null
                                        testResultOk = true
                                        testResultMsg = "✓ 已解析配置「${parsed.displayName}」，核对后可测试或直接保存"
                                        modeTab = "api_key"
                                    }
                                },
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                                isDark = palette.isDark,
                                extruded = true,
                                contentPadding = PaddingValues(vertical = 13.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("orbit-ccswitch-parse-btn"),
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("解析并填充到服务商配置"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                )
                            }
                        }
                    }
                }

                "subscription" -> {
                    Text(
                        text = solTr(
                            "选择官方账号或 API 接入（ChatGPT 支持官方一键登录）",
                            "Choose an official account or API connection (ChatGPT supports one-tap sign-in)",
                        ),
                        style = SolType.Micro.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SolSubscriptionOAuthManager.PROVIDERS.forEach { spec ->
                            val sel = selectedSub.id == spec.id
                            val isChatGptRow = spec.id == "chatgpt_plus"
                            Sol3DSpatialCard(
                                onClick = {
                                    selectedSub = spec
                                    displayName = trMsg(spec.name, spec.nameEn)
                                    changeService(spec.baseUrl, spec.protocol)
                                    modelId = SolProviderGateway.enforceDeepSeekV41Flash(spec.defaultModel, spec.baseUrl)
                                    selectedPresetId = matchProviderPreset(baseUrl, currentProtocol(), displayName, modelId)?.id
                                    errorMsg = null
                                    testResultMsg = null
                                },
                                shape = RoundedCornerShape(18.dp),
                                containerColor = if (sel) palette.blueContainer.copy(alpha = 0.58f) else palette.surface,
                                borderColor = if (sel) palette.blue else palette.border,
                                isDark = palette.isDark,
                                accentTint = if (sel) palette.blue else Color.Unspecified,
                                elevation = if (sel) 6.dp else 4.dp,
                                interactiveTilt = true,
                                maxTiltDeg = 4.5f,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    SolServiceBrandBadge(
                                        brandId = inferProviderBrandId(spec.id, spec.baseUrl, spec.defaultModel),
                                        size = 34.dp,
                                        isDark = palette.isDark,
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(
                                            text = solTr(spec.name, spec.nameEn),
                                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = solTr(spec.subtitle, spec.subtitleEn),
                                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                            color = palette.ink3,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    val badgeConnected = isChatGptRow && chatGptSignedIn
                                    Text(
                                        text = if (badgeConnected) {
                                            skydiveState.accountBadge()
                                        } else {
                                            solTr(spec.badge, spec.badgeEn)
                                        },
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (badgeConnected) palette.green else palette.onBlueContainer,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(if (badgeConnected) palette.greenSoft else palette.blueContainer)
                                            .padding(horizontal = 9.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (selectedSub.id == "chatgpt_plus") {
                        Sol3DSpatialCard(
                            shape = RoundedCornerShape(22.dp),
                            containerColor = palette.surface,
                            borderColor = if (chatGptSignedIn) palette.green.copy(alpha = 0.55f) else palette.border,
                            isDark = palette.isDark,
                            elevation = if (palette.isDark) 5.dp else 7.dp,
                            contentPadding = PaddingValues(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    text = if (chatGptSignedIn) {
                                        val ws = chatGptWorkspaceId?.take(12)?.let { " · $it" }.orEmpty()
                                        solTr("ChatGPT 已登录", "Signed in to ChatGPT") + ws
                                    } else {
                                        solTr(
                                            "浏览器一键登录，启动时检查官方 Skydive 访问权限",
                                            "Sign in via browser. Skydive access is checked when you start a session.",
                                        )
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                    color = if (chatGptSignedIn) palette.green else palette.ink2,
                                )

                                if (chatGptSignedIn) {
                                    if (solApp != null) CodexSubscriptionChoice(solApp, palette, onLaunchedExternalOAuth)
                                    OfficialSkydiveStatus(skydiveState, palette.blue, palette.red)
                                }
                                val failedHomes = authSyncResult?.failedHomes.orEmpty()
                                if (chatGptSignedIn && failedHomes.isNotEmpty()) {
                                    val warnBg = if (palette.isDark) Color(0xFF2D2212) else Color(0xFFFFF4E5)
                                    val warnInk = if (palette.isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = warnBg,
                                        border = BorderStroke(0.8.dp, warnInk.copy(alpha = 0.45f)),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = solTr("部分 Codex 目录登录态同步失败", "Some Codex directories failed to sync auth") + " (${failedHomes.size})",
                                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                color = warnInk,
                                            )
                                            Text(
                                                text = solTr(
                                                    "点击重试同步以修复 Codex CLI/Web 登录态。",
                                                    "Tap Retry sync to restore Codex CLI/Web sign-in.",
                                                ),
                                                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                                color = palette.ink2,
                                            )
                                            OutlinedButton(
                                                enabled = !retryingAuthSync,
                                                onClick = {
                                                    if (retryingAuthSync) return@OutlinedButton
                                                    retryingAuthSync = true
                                                    scope.launch {
                                                        val res = withContext(Dispatchers.IO) {
                                                            SolOpenAiPkceLogin.retrySyncCodexAuthHomes(context)
                                                        }
                                                        retryingAuthSync = false
                                                        onLaunchedExternalOAuth(
                                                            if (res.allSucceeded) {
                                                                trMsg("Codex 目录同步已恢复", "Codex directory sync recovered")
                                                            } else {
                                                                trMsg("部分 Codex 目录仍同步失败，请稍后重试", "Some Codex directories still failed to sync. Try again later.")
                                                            },
                                                        )
                                                    }
                                                },
                                                shape = SolShapes.Pill,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(
                                                    text = if (retryingAuthSync) solTr("同步中…", "Syncing…") else solTr("重试同步", "Retry sync"),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = warnInk,
                                                )
                                            }
                                        }
                                    }
                                }

                                if (!chatGptSignedIn) {
                                    Sol3DFloatingPill(
                                        onClick = {
                                            SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = false)
                                            onLaunchedExternalOAuth(
                                                trMsg(
                                                    "正在打开 ChatGPT 官方登录",
                                                    "Opening ChatGPT sign-in",
                                                ),
                                            )
                                        },
                                        containerColor = palette.blue,
                                        contentColor = palette.onBlue,
                                        isDark = palette.isDark,
                                        extruded = true,
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = solTr("官方 ChatGPT 一键登录", "Sign In with ChatGPT"),
                                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        )
                                    }
                                } else {
                                    Sol3DFloatingPill(
                                        onClick = {
                                            if (skydiveState.canStop) {
                                                SolOfficialSkydiveService.stop(context)
                                                onLaunchedExternalOAuth(
                                                    trMsg("已停止官方原生 Skydive", "Official Native Skydive stopped"),
                                                )
                                            } else {
                                                val helperConnected = solApp?.bgHelper?.connected?.value == true
                                                val micGranted = ContextCompat.checkSelfPermission(
                                                    context,
                                                    Manifest.permission.RECORD_AUDIO,
                                                ) == PackageManager.PERMISSION_GRANTED
                                                when {
                                                    helperConnected && micGranted && solApp != null -> {
                                                        SolOfficialSkydiveService.startOnVirtualScreen(solApp)
                                                    }
                                                    helperConnected -> {
                                                        context.startActivity(
                                                            Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                                                                action = SolSkydiveLaunchActivity.ACTION_START_SMART
                                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                            },
                                                        )
                                                    }
                                                    else -> {
                                                        SolSkydiveLaunchActivity.launchSkydive(context)
                                                    }
                                                }
                                                onDismiss()
                                            }
                                        },
                                        containerColor = palette.blue,
                                        contentColor = palette.onBlue,
                                        isDark = palette.isDark,
                                        extruded = true,
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = if (skydiveState.canStop) {
                                                solTr("停止官方原生 Skydive", "Stop Official Native Skydive")
                                            } else {
                                                solTr("启动官方原生 Skydive", "Start Official Native Skydive")
                                            },
                                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = true)
                                            },
                                            shape = SolShapes.Pill,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(solTr("切换工作区", "Switch Workspace"), fontSize = 12.5.sp)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                SolOfficialSkydiveService.stop(context)
                                                scope.launch {
                                                    withContext(Dispatchers.IO) {
                                                        SolOpenAiPkceLogin(context).signOut(SolOpenAiPkceLogin.resolveAllCodexHomes(context))
                                                    }
                                                    onLaunchedExternalOAuth(
                                                        trMsg("已退出 ChatGPT 官方账号", "Signed out of ChatGPT official account"),
                                                    )
                                                }
                                            },
                                            shape = SolShapes.Pill,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(solTr("退出官方账号", "Sign Out"), fontSize = 12.5.sp, color = palette.red)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val selectedSubName = solTr(selectedSub.name, selectedSub.nameEn)
                        Sol3DFloatingPill(
                            onClick = {
                                val opened = subscriptionOAuth.openProviderPortal(context, selectedSub)
                                if (opened) {
                                    val tip = if (selectedSub.supportsDirectPkce) {
                                        trMsg(
                                            "已打开 OpenRouter 网页授权，登录确认后将自动回调保存模型",
                                            "Opened OpenRouter web OAuth — model will be saved and activated automatically after approval",
                                        )
                                    } else {
                                        trMsg(
                                            "已打开官方 API 页面，获取访问令牌后粘贴到下方即可",
                                            "Opened the official API page — paste your access token below",
                                        )
                                    }
                                    onLaunchedExternalOAuth(tip)
                                    if (selectedSub.supportsDirectPkce) onDismiss()
                                } else {
                                    errorMsg = trMsg(
                                        "无法打开系统浏览器，请手动粘贴官方访问令牌",
                                        "Unable to open system browser. Please paste your official token manually.",
                                    )
                                }
                            },
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                            isDark = palette.isDark,
                            extruded = true,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (selectedSub.supportsDirectPkce) {
                                    solTr("一键网页 OAuth 登录", "1-Tap Web OAuth Sign-In") + " · " + selectedSubName
                                } else {
                                    solTr("打开官方 API 页面获取令牌", "Get a token from the official API page") + " · " + selectedSubName
                                },
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Sol3DSpatialCard(
                            shape = RoundedCornerShape(22.dp),
                            containerColor = palette.surface,
                            borderColor = palette.border,
                            isDark = palette.isDark,
                            elevation = if (palette.isDark) 5.dp else 7.dp,
                            contentPadding = PaddingValues(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (selectedSub.id == "cloudflare_workers_ai" || selectedSub.baseUrl.contains("{account_id}", ignoreCase = true)) {
                                    OutlinedTextField(
                                        value = subAccountId,
                                        onValueChange = { subAccountId = it.trim(); errorMsg = null },
                                        label = { Text(solTr("Cloudflare 32 位 Account ID", "Cloudflare Account ID")) },
                                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如 8f4a2c...（在 Cloudflare Workers AI 控制台右侧复制）")) },
                                        singleLine = true,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("orbit-sub-cloudflare-account-id"),
                                    )
                                }
                                OutlinedTextField(
                                    value = apiKey,
                                    onValueChange = { apiKey = it; errorMsg = null },
                                    label = { Text(solTr("订阅 OAuth Token / 访问令牌（本地硬件加密）", "Subscription OAuth Token (Encrypted)")) },
                                    singleLine = true,
                                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        TextButton(onClick = { showSecret = !showSecret }) {
                                            Text(
                                                if (showSecret) solTr("隐藏", "Hide") else solTr("显示", "Show"),
                                                fontSize = 12.sp,
                                                color = palette.blue,
                                            )
                                        }
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = modelId,
                                    onValueChange = { modelId = it },
                                    label = { Text(solTr("默认模型 ID（可随时只改模型名）", "Default Model ID")) },
                                    placeholder = { Text(selectedSub.defaultModel) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                else -> {
                    // Card 1: Provider presets
                    Sol3DSpatialCard(
                        shape = RoundedCornerShape(22.dp),
                        containerColor = palette.surface,
                        borderColor = palette.border,
                        isDark = palette.isDark,
                        elevation = if (palette.isDark) 5.dp else 8.dp,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = solTr("主流网关与服务商预设", "Popular Gateways & Presets"),
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SolProviderGateway.PRESETS.forEach { preset ->
                                    val selected = selectedPresetId == preset.id
                                    Surface(
                                        onClick = {
                                            selectedPresetId = preset.id
                                            displayName = preset.label
                                            changeService(preset.defaultBaseUrl, preset.protocol)
                                            modelId = preset.defaultModel
                                            modelSearch = ""
                                            errorMsg = null
                                            testResultMsg = null
                                            fetchModelsMsg = null
                                        },
                                        shape = SolShapes.Pill,
                                        color = if (selected) palette.blue else palette.surfaceHigh.copy(alpha = 0.72f),
                                        border = BorderStroke(
                                            0.85.dp,
                                            if (selected) palette.blue else palette.border,
                                        ),
                                        modifier = Modifier.testTag("orbit-preset-${preset.id}"),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                                        ) {
                                            SolServiceBrandBadge(
                                                brandId = inferProviderBrandId(preset.id, preset.defaultBaseUrl, preset.defaultModel),
                                                size = 22.dp,
                                                isDark = palette.isDark,
                                            )
                                            Text(
                                                text = "${preset.label} · ${preset.badge}",
                                                style = SolType.Micro.copy(
                                                    fontSize = 12.sp,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) palette.onBlue else palette.ink,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        }
                                    }
                                }
                            }

                            activePreset?.let { preset ->
                                Text(
                                    text = preset.hint,
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                    color = palette.ink3,
                                )
                            }

                        }
                    }

                    // Card 2: Credentials & Live `/v1/models` Discovery
                    Sol3DSpatialCard(
                        shape = RoundedCornerShape(22.dp),
                        containerColor = palette.surface,
                        borderColor = palette.border,
                        isDark = palette.isDark,
                        elevation = if (palette.isDark) 5.dp else 8.dp,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = displayName,
                                onValueChange = { displayName = it; errorMsg = null },
                                label = { Text(solTr("服务商名称（如我的聚合中转）", "Provider Name")) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = baseUrl,
                                onValueChange = { nextUrl ->
                                    val family = providerHint(selectedPresetId, null)
                                    if (ccOrigin(nextUrl) != ccOrigin(baseUrl) && modelId == activePreset?.defaultModel) modelId = ""
                                    changeService(nextUrl, family)
                                    selectedPresetId = matchProviderPreset(nextUrl, currentProtocol(), displayName, modelId)?.id
                                    errorMsg = null
                                    testResultMsg = null
                                    fetchModelsMsg = null
                                },
                                label = { Text(solTr("API Base URL（自动补全 /v1）", "API Base URL")) },
                                placeholder = { Text("https://your-gateway.com/v1") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = apiKey,
                                onValueChange = { apiKey = it; errorMsg = null },
                                label = { Text(solTr("API Key（硬件加密保存）", "API Key (Hardware Encrypted)")) },
                                singleLine = true,
                                visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { showSecret = !showSecret }) {
                                        Text(if (showSecret) solTr("隐藏", "Hide") else solTr("显示", "Show"), fontSize = 12.sp, color = palette.blue)
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            // Model ID + 1-Tap Live `/v1/models` Discovery
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = modelId,
                                    onValueChange = { modelId = it; errorMsg = null },
                                    label = { Text(solTr("模型 ID（留空自动选择）", "Model ID (optional)")) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = {
                                        if (fetchingModels) return@OutlinedButton
                                        val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                                        val cleanKey = SolSettingsStore.normalizeApiKey(apiKey)
                                        if (cleanUrl.isBlank()) {
                                            fetchModelsMsg = "Please enter API Base URL first"
                                            return@OutlinedButton
                                        }
                                        fetchingModels = true
                                        fetchModelsMsg = "Fetching /v1/models…"
                                        val requestProtocol = protocol
                                        scope.launch {
                                            val res = fetchGatewayModelsSafely(cleanUrl, cleanKey, requestProtocol)
                                            fetchingModels = false
                                            if (SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) != cleanUrl ||
                                                SolSettingsStore.normalizeApiKey(apiKey) != cleanKey || currentProtocol() != requestProtocol) {
                                                fetchModelsMsg = null
                                                return@launch
                                            }
                                            fetchModelsMsg = res.message
                                            if (res.catalogReceived) {
                                                fetchedCatalog = res.models
                                                fetchedModelMetadata = res.modelMetadata
                                                if (modelId.isBlank() && res.ok) {
                                                    val choice = ModelCatalogChoice.choose(cleanUrl, "chat", res.models, res.modelMetadata)
                                                    if (choice != null && (cleanKey.isEmpty() || cleanKey !in choice)) {
                                                        modelId = choice
                                                        if (!effortChosen) effort = ai.sol.next.superapp.ModelSetupAdvisor
                                                            .recommendedEffort(cleanUrl, choice, res.modelMetadata)
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    enabled = !fetchingModels,
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 13.dp, vertical = 12.dp),
                                    modifier = Modifier.testTag("orbit-fetch-models-btn"),
                                ) {
                                    Text(if (fetchingModels) solTr("拉取中…", "Fetching…") else solTr("拉取模型", "Fetch Models"), fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                                }
                            }

                            if (!fetchModelsMsg.isNullOrBlank()) {
                                Text(
                                    text = fetchModelsMsg.orEmpty(),
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = if (fetchModelsMsg?.startsWith("✓") == true) palette.green else palette.ink3,
                                )
                            }

                            // A miss must leave the search field available to clear or refine the query.
                            if (candidateModels.isNotEmpty() || modelSearch.isNotEmpty()) {
                                if (discoveredModels.size > 6 || modelSearch.isNotEmpty()) {
                                    OutlinedTextField(
                                        value = modelSearch,
                                        onValueChange = { modelSearch = it },
                                        placeholder = { Text("筛选模型名（共 ${discoveredModels.size} 个）") },
                                        singleLine = true,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                // Clean single-row horizontal rail instead of a dense multi-row pill wall
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    candidateModels.forEach { mdl ->
                                        val selected = catalogId == mdl
                                        Surface(
                                            onClick = { modelId = mdl },
                                            shape = SolShapes.Pill,
                                            color = if (selected) palette.blueContainer else palette.surfaceHigh.copy(alpha = 0.65f),
                                            border = BorderStroke(0.75.dp, if (selected) palette.blue else palette.border),
                                        ) {
                                            Text(
                                                text = mdl,
                                                style = SolType.Micro.copy(
                                                    fontSize = 12.sp,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = if (selected) palette.onBlueContainer else palette.ink2,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            selectedModelMetadata?.let { metadata ->
                val facts = buildList {
                    metadata.contextWindow?.let { size ->
                        add(if (size >= 1_000_000) "${size / 100_000 / 10.0}M context" else "${size / 1_000}K context")
                    }
                    if ("image" in metadata.inputModalities) add(solTr("支持图片输入", "Image input"))
                    if (metadata.supportsReasoning == true) add(solTr("支持推理", "Reasoning"))
                    if (metadata.reasoningEfforts.isNotEmpty()) add(metadata.reasoningEfforts.joinToString(" / "))
                }
                if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = SolType.Micro, color = palette.ink2)
            }

            if (modeTab != "import" && !isChatGptOfficial) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        solTr("思考强度（优先使用上游支持的等级）", "Thinking level (uses the provider's supported values)"),
                        style = SolType.Micro.copy(fontSize = 12.5.sp),
                        color = palette.ink2,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        availableEfforts.forEach { level ->
                            val label = modelEffortLabel(level)
                            FilterChip(
                                selected = customThinkingLevel.isBlank() && effectiveEffort == level,
                                onClick = { effort = level; customThinkingLevel = ""; effortChosen = true },
                                label = { Text(label, fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    if (reportedEfforts.isNotEmpty() && customThinkingLevel.isBlank() && effort != effectiveEffort) {
                        Text(
                            solTr("该模型将使用 $effectiveEffort 等级。", "This model will use $effectiveEffort."),
                            style = SolType.Micro,
                            color = palette.ink2,
                        )
                    }
                    if (selectedModelMetadata?.supportsReasoning == false) {
                        Text(
                            solTr("服务商报告此模型不支持思考等级。", "The provider reports that this model does not support adjustable reasoning."),
                            style = SolType.Micro,
                            color = palette.ink3,
                        )
                    } else {
                        OutlinedTextField(
                            value = customThinkingLevel,
                            onValueChange = { customThinkingLevel = it.take(64); effortChosen = true },
                            label = { Text(solTr("上游自定义等级（可选）", "Provider-specific value (optional)")) },
                            placeholder = { Text("reasoning level") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            supportingText = {
                                Text(solTr("仅接受字母、数字、点、下划线和连字符。", "Use letters, digits, dots, underscores, or hyphens."))
                            },
                            modifier = Modifier.fillMaxWidth().testTag("orbit-thinking-level-custom"),
                        )
                    }
                }

                // 1-Tap Live Connectivity, Latency & New API / Sub2API Balance Probe
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = solTr("保存前可测速并自动检测中转网关余额", "Test speed & check gateway balance before saving"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            val cleanKey = SolSettingsStore.normalizeApiKey(apiKey)
                            val isSub = modeTab == "subscription"
                            val rawUrl = (if (isSub) resolveSubscriptionUrl() else baseUrl).trim()
                            if (isSub && selectedSub.baseUrl.contains("{account_id}", ignoreCase = true) && subAccountId.trim().isEmpty()) {
                                testResultOk = false
                                testResultMsg = "请先填写 Cloudflare 32 位 Account ID"
                                return@OutlinedButton
                            }
                            if (isPlaceholderOrTemplateUrl(rawUrl)) {
                                testResultOk = false
                                testResultMsg = "请先将示例占位地址（如 your-sub2api.example.com / {account_id}）替换为你的真实服务地址"
                                return@OutlinedButton
                            }
                            val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(rawUrl)
                            val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
                            if (cleanUrl.isBlank()) {
                                testResultOk = false
                                testResultMsg = "请先填写 API Base URL"
                                return@OutlinedButton
                            }
                            if (cleanKey.isBlank() && !isLocal) {
                                testResultOk = false
                                testResultMsg = if (isSub) "请先粘贴订阅授权令牌后再测试" else "请先填写 API Key 后再测试"
                                return@OutlinedButton
                            }
                            if (testingConn || fetchingModels) return@OutlinedButton
                            errorMsg = null
                            testResultOk = null
                            testResultMsg = null
                            rememberProbe = null
                            scope.launch {
                                val cleanModel = selectedChatModel(cleanUrl, cleanKey, isSub) ?: return@launch
                                val mode = if (isSub) selectedSub.protocol else currentProtocol()
                                testingConn = true
                                val fact = if (isSub) null else SolProviderGateway.catalogMetadata(
                                    cleanUrl, cleanModel, fetchedModelMetadata ?: discoveredModelMetadata,
                                )
                                val owner = solApp?.auth?.account?.value
                                var wire: String? = null
                                val result = probeProfileConnectivityAndBalance(cleanUrl, cleanModel, cleanKey, mode, fact) { wire = it }
                                testingConn = false
                                if (SolSettingsStore.normalizeApiKey(apiKey) != cleanKey ||
                                    solApp?.auth?.account?.value !== owner || (!isSub && currentProtocol() != mode) ||
                                    (modeTab == "subscription") != isSub || modelId.trim().ifBlank { selectedSub.defaultModel } != cleanModel ||
                                    SolProviderGateway.normalizeGatewayBaseUrl(if (isSub) resolveSubscriptionUrl() else baseUrl) != cleanUrl)
                                    return@launch
                                if (!isSub && solApp != null && result.first) wire?.let { verified ->
                                    val probe = ModelSetupWire(cleanUrl, cleanKey, cleanModel, verified)
                                    rememberProbe = {
                                        if (currentProtocol() == mode && modelId.trim() == cleanModel &&
                                            SolSettingsStore.normalizeApiKey(apiKey) == cleanKey &&
                                            SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) == cleanUrl)
                                            probe.save(solApp, owner, solApp.settings.activeModelProfileId.value, ccSwitch = false)
                                    }
                                }
                                testResultOk = result.first
                                testResultMsg = result.second
                            }
                        },
                        enabled = !testingConn && !fetchingModels,
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("orbit-custom-model-test-btn"),
                    ) {
                        if (testingConn) {
                            CircularProgressIndicator(strokeWidth = 1.8.dp, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(
                            text = if (testingConn) solTr("测速查余额中…", "Testing…") else solTr("测试并查余额", "Test & Balance"),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            if (!testResultMsg.isNullOrBlank()) {
                val ok = testResultOk == true
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (ok) palette.greenSoft else palette.redSoft,
                    border = BorderStroke(0.75.dp, if (ok) palette.green.copy(alpha = 0.45f) else palette.red.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = testResultMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp, fontFeatureSettings = "tnum"),
                        color = if (ok) palette.green else palette.red,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            if (!errorMsg.isNullOrBlank()) {
                Text(
                    text = errorMsg.orEmpty(),
                    style = SolType.Micro.copy(fontSize = 12.sp),
                    color = palette.red,
                )
            }

            if (modeTab != "import" && !isChatGptOfficial) {
                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = SolShapes.Pill,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("取消"), color = palette.ink2)
                    }
                    Sol3DFloatingPill(
                        onClick = {
                            val cleanKey = SolSettingsStore.normalizeApiKey(apiKey)
                            val isSub = modeTab == "subscription"
                            val rawUrl = (if (isSub) resolveSubscriptionUrl() else baseUrl).trim()
                            if (isSub && selectedSub.baseUrl.contains("{account_id}", ignoreCase = true) && subAccountId.trim().isEmpty()) {
                                errorMsg = "请填写 Cloudflare 32 位 Account ID"
                                return@Sol3DFloatingPill
                            }
                            if (isPlaceholderOrTemplateUrl(rawUrl)) {
                                errorMsg = "请先将示例占位地址（如 your-sub2api.example.com / {account_id}）替换为真实接口地址"
                                return@Sol3DFloatingPill
                            }
                            val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(rawUrl)
                            if (cleanUrl.isBlank()) {
                                errorMsg = "请填写 API Base URL"
                                return@Sol3DFloatingPill
                            }
                            val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
                            if (cleanKey.isBlank() && !isLocal) {
                                errorMsg = if (isSub) "请粘贴订阅授权令牌，或先点击上方一键网页登录" else "请填写 API Key（本机或局域网私有推理服务可留空）"
                                return@Sol3DFloatingPill
                            }
                            if (fetchingModels || testingConn) return@Sol3DFloatingPill
                            errorMsg = null
                            scope.launch {
                                val cleanModel = selectedChatModel(cleanUrl, cleanKey, isSub) ?: return@launch
                                val metadata = if (isSub) emptyList() else fetchedModelMetadata ?: discoveredModelMetadata
                                val facts = metadata.firstOrNull { it.id == SolProviderGateway.catalogId(cleanModel, cleanUrl) }
                                val effectiveProtocol = if (isSub) selectedSub.protocol else currentProtocol()
                                val requestedThinkingLevel = if (facts?.supportsReasoning == false) "none"
                                    else customThinkingLevel.trim().ifBlank { effort }
                                if (SolProviderGateway.validEffort(requestedThinkingLevel) == null) {
                                    errorMsg = trMsg(
                                        "思考等级只能包含字母、数字、点、下划线或连字符",
                                        "Use only letters, digits, dots, underscores, or hyphens for the thinking level.",
                                    )
                                    return@launch
                                }
                                val normalizedThinkingLevel = ai.sol.next.settings.normalizeModelThinkingLevel(requestedThinkingLevel)
                                val matched = facts?.matchEffort(requestedThinkingLevel)
                                if (customThinkingLevel.isNotBlank() && !facts?.supportedLevels.isNullOrEmpty() && matched == null) {
                                    errorMsg = trMsg("自定义等级不在服务商目录中，请选择支持的等级。", "Choose a reasoning level supported by the provider.")
                                    return@launch
                                }
                                val cleanThinkingLevel = matched ?: facts?.preferredEffort(normalizedThinkingLevel)
                                    ?: normalizedThinkingLevel
                                onSave(
                                    displayName.trim().ifBlank { if (isSub) trMsg(selectedSub.name, selectedSub.nameEn) else cleanModel.ifBlank { trMsg("自定义模型", "Custom Model") } },
                                    cleanUrl,
                                    cleanModel,
                                    cleanKey,
                                    cleanThinkingLevel,
                                    if (isSub) "subscription_oauth" else "api_key",
                                    if (isSub) selectedSub.id else "",
                                    effectiveProtocol,
                                    fetchedCatalog ?: discoveredModels,
                                    metadata,
                                )
                                if (!isSub) rememberProbe?.invoke()
                            }
                        },
                        containerColor = palette.blue,
                        contentColor = palette.onBlue,
                        isDark = palette.isDark,
                        extruded = true,
                        contentPadding = PaddingValues(vertical = 13.dp),
                        modifier = Modifier
                            .weight(1.4f)
                            .testTag("orbit-custom-model-save-btn"),
                    ) {
                        Text(
                            text = when {
                                fetchingModels -> solTr("正在获取模型…", "Loading models…")
                                modeTab == "api_key" && modelId.isBlank() -> solTr("自动配置并启用", "Set up and activate")
                                isEditing -> solTr("保存修改并启用", "Save & Activate")
                                else -> solTr("保存并切换", "Save & Switch")
                            },
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Sanitizes an API key/token for HTTP header safety by stripping control chars, whitespace,
 * and non-ASCII characters so OkHttp `.header(...)` can never throw [IllegalArgumentException].
 */
private fun sanitizeHttpHeaderToken(raw: String): String =
    raw.trim().filter { ch -> ch.code in 0x21..0x7E }

/**
 * Safe wrapper around [SolProviderGateway.fetchGatewayModels]: validates the endpoint URL with
 * [toHttpUrlOrNull], sanitizes API key header characters, and catches all exceptions so malformed
 * user inputs never crash the app.
 */
private suspend fun fetchGatewayModelsSafely(
    baseUrl: String,
    apiKey: String,
    protocol: String,
): SolProviderGateway.ModelsFetchResult = withContext(Dispatchers.IO) {
    val cleanBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
    if (cleanBase.isBlank()) {
        return@withContext SolProviderGateway.ModelsFetchResult(false, message = "请先填写 API Base URL")
    }
    val endpoint = "${cleanBase.trimEnd('/')}/models"
    if (endpoint.toHttpUrlOrNull() == null) {
        return@withContext SolProviderGateway.ModelsFetchResult(false, message = "API Base URL 格式无效，请检查地址后重试")
    }
    val rawKey = apiKey.trim()
    val safeKey = sanitizeHttpHeaderToken(rawKey)
    if (rawKey.isNotBlank() && safeKey.isBlank()) {
        return@withContext SolProviderGateway.ModelsFetchResult(false, message = "API Key 包含非法或非 ASCII 字符，请核对后重试")
    }
    runCatching {
        SolProviderGateway.fetchGatewayModels(cleanBase, safeKey, protocol)
    }.getOrElse { err ->
        val safeReason = sanitizeSecretFromMessage(err.message.orEmpty(), rawKey)
            .ifBlank { err.javaClass.simpleName }
            .take(80)
        SolProviderGateway.ModelsFetchResult(false, message = "拉取模型列表失败：$safeReason")
    }
}

internal fun probeGatewayBalanceSafely(
    baseUrl: String,
    apiKey: String,
): SolProviderGateway.BalanceProbeResult {
    val cleanBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
    if (cleanBase.isBlank() || cleanBase.toHttpUrlOrNull() == null) {
        return SolProviderGateway.BalanceProbeResult(available = false, summary = "")
    }
    val safeKey = sanitizeHttpHeaderToken(apiKey)
    if (safeKey.isBlank()) {
        return SolProviderGateway.BalanceProbeResult(available = false, summary = "")
    }
    return runCatching {
        SolProviderGateway.probeGatewayBalance(cleanBase, safeKey)
    }.getOrDefault(SolProviderGateway.BalanceProbeResult(available = false, summary = ""))
}

/**
 * Combined 1-tap connectivity + multi-vendor live balance probe shared across Model Settings & Studio.
 */
internal suspend fun probeProfileConnectivityAndBalance(
    baseUrl: String,
    modelId: String,
    apiKey: String,
    protocol: String = SolProviderGateway.PROTO_AUTO,
    modelMetadata: SolProviderGateway.ModelMetadata? = null,
    onVerified: ((String) -> Unit)? = null,
): Pair<Boolean, String> = coroutineScope {
    val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
    val cleanKey = SolSettingsStore.normalizeApiKey(apiKey)
    val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(cleanUrl)
    if (cleanUrl.isBlank()) return@coroutineScope false to "请先填写 API Base URL"
    if (cleanKey.isBlank() && !isLocal) return@coroutineScope false to "请先填写 API Key 或订阅令牌"
    val cleanModel = modelId.trim().ifBlank { SolSettingsStore.defaultModelForBaseUrl(cleanUrl) }
    val c = async { probeCustomModelConnectivity(baseUrl, cleanModel, cleanKey, protocol, modelMetadata, onVerified = onVerified) }
    val b = async(Dispatchers.IO) {
        if (cleanKey.isNotBlank() && !isLocal) probeGatewayBalanceSafely(cleanUrl, cleanKey)
        else SolProviderGateway.BalanceProbeResult(false)
    }
    val connRes = c.await()
    val balRes = b.await()
    val combined = if (balRes.available && balRes.summary.isNotBlank()) {
        "${connRes.second} · ${balRes.summary}"
    } else if (connRes.first) {
        "${connRes.second} · 该接口未公开余额查询"
    } else {
        connRes.second
    }
    connRes.first to combined
}

/** A private relay may deliberately omit a user-supplied alias from its public catalog. */
internal fun selectableCustomChatModel(model: String, base: String, catalog: List<String>?): Boolean =
    SolProviderGateway.selectableModel(model, base, catalog) ||
        (CustomSetup.validBase(base) && CustomSetup.validModel(model.trim()) &&
            SolProviderGateway.isAllowedDeepSeekModel(model, base))

/** Match ordinary Codex chat. Never infer a second authentication scheme from a model name. */
internal fun modelProbeWires(
    base: String, mode: String, model: String, modelMetadata: SolProviderGateway.ModelMetadata? = null,
): List<String> {
    val primary = SolProviderGateway.resolveCodexWireProtocol(base, mode, model, modelMetadata)
    val host = SolProviderGateway.normalizeGatewayBaseUrl(base).toHttpUrlOrNull()?.host
    if (mode !in SolProviderGateway.automaticModes || host == "api.openai.com" ||
        host == "generativelanguage.googleapis.com") return listOf(primary)
    val alternate = when (primary) {
        SolProviderGateway.PROTO_OPENAI_RESPONSES -> SolProviderGateway.PROTO_OPENAI
        SolProviderGateway.PROTO_OPENAI -> SolProviderGateway.PROTO_OPENAI_RESPONSES
        else -> return listOf(primary)
    }
    return listOf(primary, alternate)
}

/**
 * Executes a lightweight real round-trip probe against OpenAI Chat (with automatic
 * `max_completion_tokens` handling & 1-shot HTTP 400 retry for reasoning/GPT-5 models),
 * OpenAI Responses (`/responses`), Anthropic Messages (`/messages`), or native Google Gemini
 * (`:generateContent` with `x-goog-api-key`).
 */
internal suspend fun probeCustomModelConnectivity(
    baseUrl: String,
    modelId: String,
    apiKey: String,
    explicitProtocol: String = SolProviderGateway.PROTO_AUTO,
    modelMetadata: SolProviderGateway.ModelMetadata? = null,
    transport: okhttp3.Call.Factory? = null,
    onVerified: ((String) -> Unit)? = null,
): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    if (!SolProviderGateway.isAllowedDeepSeekModel(modelId, baseUrl)) {
        return@withContext false to "模型 ID 无效，未发送测试请求"
    }
    if (isPlaceholderOrTemplateUrl(baseUrl)) {
        return@withContext false to "API Base URL 仍是占位示例地址，请替换为真实地址后再测试"
    }
    val base = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
    val cleanModel = modelId.trim()
    val lowerModel = cleanModel.lowercase()
    val candidateWires = modelProbeWires(baseUrl, explicitProtocol, cleanModel, modelMetadata)
    val preferMaxCompletionTokens = lowerModel.startsWith("o1") ||
        lowerModel.startsWith("o3") ||
        lowerModel.startsWith("o4") ||
        lowerModel.startsWith("gpt-5") ||
        "/o1" in lowerModel ||
        "/o3" in lowerModel ||
        "/o4" in lowerModel ||
        "/gpt-5" in lowerModel

    fun buildOpenAiChatPayload(useMaxCompletionTokens: Boolean): String = buildJsonObject {
        put("model", cleanModel)
        if (useMaxCompletionTokens) {
            put("max_completion_tokens", 96)
        } else {
            put("max_tokens", 96)
        }
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                put("content", "Reply only with 1.")
            }
        }
    }.toString()

    val rawKey = apiKey.trim()
    val safeKey = sanitizeHttpHeaderToken(rawKey)
    if (rawKey.isNotBlank() && safeKey.isBlank()) {
        return@withContext false to "API Key 包含非法或非 ASCII 字符，请核对后重试"
    }

    fun endpointAndPayload(wire: String): Pair<String, String> = when (wire) {
        SolProviderGateway.PROTO_GEMINI -> {
            val geminiModel = cleanModel.removePrefix("models/")
            "$base/models/$geminiModel:generateContent" to buildJsonObject {
                putJsonArray("contents") {
                    addJsonObject {
                        putJsonArray("parts") {
                            addJsonObject { put("text", "Reply only with 1.") }
                        }
                    }
                }
                putJsonObject("generationConfig") {
                    put("maxOutputTokens", 96)
                }
            }.toString()
        }

        SolProviderGateway.PROTO_ANTHROPIC -> "$base/messages" to buildJsonObject {
            put("model", cleanModel)
            put("max_tokens", 96)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    put("content", "Reply only with 1.")
                }
            }
        }.toString()

        SolProviderGateway.PROTO_OPENAI_RESPONSES -> "$base/responses" to buildJsonObject {
            put("model", cleanModel)
            put("max_output_tokens", 96)
            put("input", "Reply only with 1.")
        }.toString()

        else -> "$base/chat/completions" to buildOpenAiChatPayload(preferMaxCompletionTokens)
    }

    fun buildRequest(wire: String, parsedUrl: okhttp3.HttpUrl, bodyJson: String): Request {
        val reqBuilder = Request.Builder()
            .url(parsedUrl)
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
        when (wire) {
            SolProviderGateway.PROTO_GEMINI -> {
                if (safeKey.isNotBlank()) {
                    reqBuilder.header("x-goog-api-key", safeKey)
                }
            }
            SolProviderGateway.PROTO_ANTHROPIC -> {
                if (safeKey.isNotBlank()) {
                    reqBuilder.header("x-api-key", safeKey)
                }
                reqBuilder.header("anthropic-version", "2023-06-01")
                if (safeKey.isNotBlank() && !base.contains("api.anthropic.com", ignoreCase = true)) {
                    reqBuilder.header("Authorization", "Bearer $safeKey")
                }
            }
            else -> {
                if (safeKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer $safeKey")
                }
                reqBuilder.header("HTTP-Referer", "https://solnext.ai")
            }
        }
        return reqBuilder.build()
    }

    val firstEndpoint = endpointAndPayload(candidateWires.first()).first
    if (firstEndpoint.toHttpUrlOrNull() == null) {
        return@withContext false to "API Base URL 格式无效，请检查地址是否包含有效域名与协议（http/https）"
    }

    val t0 = System.nanoTime()
    runCatching {
        val client = transport ?: SolSharedHttp.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .build()

        var statusCode = 0
        var respBody = ""
        var complete = false
        var refusal: ResponsesRelayPolicy.Refusal? = null
        for (wire in candidateWires) {
            val (endpoint, initialPayload) = endpointAndPayload(wire)
            val parsedUrl = endpoint.toHttpUrlOrNull() ?: break
            var payload = initialPayload
            var tryAlternate = false
            while (true) {
                ensureActive()
                val retryTokenLimit = client.newCall(buildRequest(wire, parsedUrl, payload)).execute().use { response ->
                    statusCode = response.code
                    val checked = if (statusCode == 403) ResponsesRelayPolicy.probeOnce(response) else response
                    tryAlternate = wire != candidateWires.last() && ResponsesRelayPolicy.rejectedProbePath(checked)
                    if (tryAlternate) return@use false
                    if (statusCode == 403) {
                        refusal = ResponsesRelayPolicy.refusal(checked)
                        return@use false
                    }
                    val body = response.peekBody(32_769L)
                    respBody = body.string()
                    complete = body.contentLength() <= 32_768L &&
                        ModelSetupProbe.completedChat(wire, cleanModel, statusCode, respBody)
                    if (complete && candidateWires.size == 2 && safeKey == rawKey) onVerified?.invoke(wire)
                    val canRetry = ResponsesRelayPolicy.canNegotiate(response) && body.contentLength() <= 32_768L
                    canRetry && statusCode == 400 && wire == SolProviderGateway.PROTO_OPENAI &&
                        payload == initialPayload && (respBody.contains("max_tokens", true) ||
                        respBody.contains("max_completion_tokens", true))
                }
                if (!retryTokenLimit) break
                payload = buildOpenAiChatPayload(!preferMaxCompletionTokens)
            }
            if (!tryAlternate) break
        }

        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val detail = extractSanitizedUpstreamError(respBody, rawKey)
        val detailSuffix = if (detail.isNotBlank()) "：$detail" else ""
        when {
            statusCode in 200..299 && !complete -> false to "接口已连接，但没有收到完整的模型回复。请检查当前模型和服务。"
            statusCode in 200..299 -> true to "✓ 连接成功 · ${ms} ms（$cleanModel）"
            statusCode == 401 -> false to "身份验证失败（HTTP 401），请检查密钥或令牌。"
            statusCode == 403 -> false to when (refusal) {
                ResponsesRelayPolicy.Refusal.AUTH -> "身份验证失败（HTTP 403），请核对密钥。"
                ResponsesRelayPolicy.Refusal.QUOTA -> "可用额度不足（HTTP 403），请检查服务余额。"
                ResponsesRelayPolicy.Refusal.LIMIT -> "服务限流（HTTP 403），请稍后重试。"
                ResponsesRelayPolicy.Refusal.MODEL -> "服务未开放当前模型（HTTP 403），请检查模型权限。"
                ResponsesRelayPolicy.Refusal.SIZE -> "输入过长（HTTP 403），请检查模型限制。"
                ResponsesRelayPolicy.Refusal.REGION -> "当前地区不可用（HTTP 403）。"
                ResponsesRelayPolicy.Refusal.POLICY -> "服务策略拒绝了本次请求（HTTP 403）。"
                ResponsesRelayPolicy.Refusal.CHANNEL -> "当前模型暂无可用通道（HTTP 403）。"
                null -> "服务商拒绝了请求（HTTP 403），未说明具体访问限制。"
            }
            statusCode == 404 -> false to "接口或模型不存在 (HTTP 404)${detailSuffix.ifBlank { "：请检查接口地址与模型 ID" }}"
            statusCode == 429 -> false to "已连通但触发限流或余额不足 (HTTP 429 · ${ms} ms)$detailSuffix"
            else -> false to "服务返回异常状态 (HTTP $statusCode · ${ms} ms)$detailSuffix"
        }
    }.getOrElse { err ->
        val safeReason = sanitizeSecretFromMessage(err.message.orEmpty(), rawKey)
            .ifBlank { err.javaClass.simpleName }
            .take(96)
        false to "网络连接失败：$safeReason"
    }
}

private fun extractSanitizedUpstreamError(rawBody: String, secret: String): String {
    val trimmed = rawBody.trim()
    if (trimmed.isEmpty()) return ""
    val parsedMsg = runCatching {
        val el = Json { ignoreUnknownKeys = true; isLenient = true }.parseToJsonElement(trimmed)
        val obj = el as? JsonObject
        val nestedErr = obj?.get("error") as? JsonObject
        nestedErr?.get("message")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("message")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("error")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("detail")?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.trim().orEmpty()
    val rawCandidate = parsedMsg.ifBlank {
        if (trimmed.startsWith("<")) "" else trimmed.replace(Regex("""\s+"""), " ")
    }
    return sanitizeSecretFromMessage(rawCandidate, secret).trim().take(120)
}

private fun sanitizeSecretFromMessage(raw: String, secret: String): String {
    var out = raw
    if (secret.length >= 4) {
        out = out.replace(secret, "***")
    }
    out = out.replace(Regex("""(?i)bearer\s+[A-Za-z0-9._\-]+"""), "Bearer ***")
    out = out.replace(Regex("""sk-[A-Za-z0-9_\-]{6,}"""), "sk-***")
    return out
}

@Composable
internal fun modelEffortLabel(level: String) = when (level) {
    "auto" -> solTr("智能", "Auto")
    "none" -> solTr("关闭", "None")
    "minimal" -> solTr("极低", "Minimal")
    "low" -> solTr("低", "Low")
    "medium" -> solTr("中", "Medium")
    "high" -> solTr("高", "High")
    "xhigh" -> solTr("极高", "Extra high")
    "max" -> "Max"
    "ultra" -> "Ultra"
    "persistent" -> solTr("持续工作", "Persistent")
    else -> level
}
