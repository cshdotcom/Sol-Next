// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ModelServiceModel
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.i18n.solTr
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Selecting a row only changes the preview. The caller owns the separate consent action. */
@Composable
internal fun ManagedModelPicker(
    palette: OrbitPalette,
    models: List<ModelServiceModel>,
    preview: ModelServiceModel?,
    active: ModelServiceSelection?,
    enabled: Boolean,
    onPreview: (String) -> Unit,
) {
    var browsing by remember(models, enabled) { mutableStateOf(false) }
    val showList = models.size > 1 || (models.isNotEmpty() && preview == null)
    val shape = RoundedCornerShape(16.dp)
    val available = remember(models) { models.count { it.canChoose } }
    val browse = if (available == 0) solTr("查看模型目录", "Browse catalog")
        else solTr("切换模型 · $available 款可用", "Browse models · $available available")
    Surface(
        color = palette.surface,
        shape = shape,
        border = BorderStroke(1.dp, palette.blue.copy(alpha = if (palette.isDark) .34f else .19f)),
        modifier = Modifier.fillMaxWidth().clip(shape).then(
            if (showList) Modifier.clickable(enabled, onClickLabel = browse, role = Role.Button) { browsing = true }
            else Modifier,
        ).testTag("managed-model-preview"),
    ) {
        Column(
            Modifier.background(Brush.linearGradient(listOf(
                palette.blue.copy(alpha = if (palette.isDark) .15f else .075f),
                palette.surface, palette.green.copy(alpha = .045f),
            ))).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (preview != null) {
                ManagedModelInfo(palette, preview, active = active?.model == preview.id)
            } else {
                Text(
                    when {
                        models.none { it.canChoose } -> solTr("暂无可选模型，请稍后刷新。", "No models available. Refresh later.")
                        active != null && models.none { it.id == active.model } ->
                            solTr("当前模型已不在列表中，请重新选择。", "Your current model is no longer listed. Choose another.")
                        else -> solTr("模型列表已更新，请重新选择。", "The list changed. Choose a model again.")
                    },
                    color = palette.ink2, fontSize = 14.sp, lineHeight = 20.sp,
                )
            }
            if (active != null && active.model != preview?.id) {
                Text(solTr("已选对话模型 · ${active.displayName}", "Current chat model · ${active.displayName}"),
                    color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp)
            }
            if (showList) {
                HorizontalDivider(color = palette.hairline)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(browse, color = palette.blue, fontSize = 14.sp, lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.blue, 15.dp)
                }
            }
        }
    }
    if (browsing) {
        ManagedModelList(palette, models, preview?.id, active?.model, onDismiss = { browsing = false }) {
            browsing = false
            onPreview(it)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ManagedModelInfo(
    palette: OrbitPalette, model: ModelServiceModel, active: Boolean = false, checked: Boolean = false,
    compact: Boolean = false,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SolServiceBrandBadge(
            brandId = when (model.family) {
                ManagedFamily.GPT -> "openai"
                ManagedFamily.CLAUDE -> "claude"
                ManagedFamily.GROK -> "xai"
                else -> inferProviderBrandId(model.displayName, modelId = model.id)
            },
            size = if (compact) 34.dp else 40.dp, isDark = palette.isDark,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(model.displayName, color = if (model.canChoose) palette.ink else palette.ink2,
                fontSize = if (compact) 16.sp else 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
            if (active || model.recommended || !model.canChoose) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (active) {
                        Surface(shape = CircleShape, color = palette.greenSoft) {
                            Text(solTr("当前对话", "Current"), color = palette.green, fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                    }
                    if (!model.canChoose) {
                        Text(if (model.available) solTr("暂未提供价格", "Price unavailable") else solTr("暂不可用", "Unavailable"),
                            color = palette.amber, fontSize = 12.sp, lineHeight = 18.sp)
                    } else if (model.recommended) {
                        Surface(shape = CircleShape, color = palette.blueContainer) {
                            Text(solTr("精选推荐", "Featured"), color = palette.onBlueContainer,
                                fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                    }
                }
            }
        }
        if (checked) OrbitIcon(OrbitIconKind.CHECK, palette.blue, 19.dp)
    }
    if (model.canChoose && model.capabilityTier != ManagedCapabilityTier.UNKNOWN) {
        val features = model.managedCapabilities()
        val tier = when (model.capabilityTier) {
            ManagedCapabilityTier.FLAGSHIP -> solTr("旗舰", "Flagship")
            ManagedCapabilityTier.ADVANCED -> solTr("进阶", "Advanced")
            ManagedCapabilityTier.STANDARD -> solTr("通用", "General")
            ManagedCapabilityTier.SPECIALIST -> solTr("专项", "Specialist")
            ManagedCapabilityTier.LIGHT -> solTr("轻量", "Light")
            ManagedCapabilityTier.UNKNOWN -> ""
        }
        Text(listOfNotNull(tier, solTr("文本对话", "Text"),
            if (ManagedModality.IMAGE in features.inputs) solTr("看图", "Image input") else null,
            if (features.toolsVerified) solTr("工具调用", "Tools") else null).joinToString("  ·  "),
            color = palette.ink2, fontSize = 12.sp, lineHeight = 18.sp)
    }
    if (model.canChoose && model.hasRates) {
        val comparison = remember(model) { model.rateComparison() }
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (comparison != null) {
                ModelComparisonLabel(palette, comparison)
            }
            RateRow(palette, solTr("美元 / 百万 Token", "USD / 1M tokens"),
                solTr("输入单价", "Input"), solTr("输出单价", "Output"))
            RateRow(palette, solTr("内置单价", "Built-in"), "$${model.inputUsdPerMillion}",
                "$${model.outputUsdPerMillion}", primary = true)
            if (comparison != null) {
                RateRow(palette, solTr("官方标准价", "Official API"), "$${model.officialInputUsdPerMillion}",
                    "$${model.officialOutputUsdPerMillion}")
            }
            if (!compact) model.cachedUsdPerMillion?.let { amount ->
                Text(solTr("缓存命中  $$amount / 百万 Token", "Cached input  $$amount / 1M tokens"),
                    color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
        if (!compact) {
            RelayTerms(palette, comparison != null)
        }
    } else if (model.canChoose) {
        Text(solTr("具体价格请查看 Sub2。", "See Sub2 for prices."),
            color = palette.ink2, fontSize = 13.sp, lineHeight = 18.sp)
        if (!compact) RelayTerms(palette, comparison = false)
    }
}

@Composable
private fun RelayTerms(palette: OrbitPalette, comparison: Boolean) {
    val basis = if (comparison) solTr("仅比较同名模型官方 API 短上下文标准输入、输出价，整单折扣可能不同。",
        "Compared with standard input and output API rates for the same model. Total savings vary.") else ""
    val billing = solTr("中转服务按完整上下文计费，含系统和工具 Token。",
        "Requests use a third-party relay. Charges cover the full context, including system and tool tokens.")
    Text(listOf(basis, billing).filter { it.isNotEmpty() }.joinToString(" "),
        color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
private fun RateRow(palette: OrbitPalette, label: String, input: String, output: String, primary: Boolean = false) {
    val color = if (primary) palette.ink else palette.ink2
    val style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum", lineHeight = 17.sp,
        fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
        fontSize = if (primary) 14.sp else 12.sp)
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = color, style = style, modifier = Modifier.weight(1.45f))
        Text(input, color = color, style = style, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
        Text(output, color = color, style = style, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun deltaLabel(delta: ManagedRateDelta): String {
    if (delta.direction == 0) return solTr("同价", "same price")
    val amount = if (delta.magnitude == "0") "<0.1%" else "${delta.magnitude}%"
    return if (delta.direction > 0) solTr("低 $amount", "$amount lower")
        else solTr("高 $amount", "$amount higher")
}

@Composable
private fun ModelComparisonLabel(palette: OrbitPalette, comparison: ManagedRateComparison) {
    val (input, output) = comparison
    val inputLabel = deltaLabel(input)
    val outputLabel = deltaLabel(output)
    val label = when {
        input != output -> solTr("较官方标准价 · 输入$inputLabel · 输出$outputLabel",
            "vs official API · Input $inputLabel · Output $outputLabel")
        input.direction == 0 -> solTr("与官方标准价相同", "Same as official API rates")
        else -> solTr("比官方标准价$inputLabel", "$inputLabel than official API rates")
    }
    val cheaper = input.direction > 0 && output.direction > 0
    Surface(shape = RoundedCornerShape(8.dp), color = if (cheaper) palette.greenSoft else palette.blueContainer) {
        Text(label, color = if (cheaper) palette.green else palette.onBlueContainer,
            fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 17.sp,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ManagedModelList(
    palette: OrbitPalette, models: List<ModelServiceModel>, previewId: String?, activeId: String?,
    onDismiss: () -> Unit, onPreview: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var family by remember { mutableStateOf<ManagedFamily?>(null) }
    var onlyAvailable by remember { mutableStateOf(models.any { it.canChoose }) }
    var order by remember { mutableStateOf(ManagedModelOrder.CAPABILITY) }
    val families = remember(models) { models.map { it.family }.distinct().sorted() }
    val hasComparison = remember(models) { models.any { it.canChoose && it.rateComparison() != null } }
    val results = remember(models, query, order, family, onlyAvailable) {
        val source = if (onlyAvailable) models.filter { it.canChoose } else models
        source.modelResults(query, order, family)
    }
    val list = rememberLazyListState()
    val close = solTr("关闭", "Close")
    val search = solTr("搜索模型名称或 ID", "Search name or ID")
    val showFamilies = models.size > 5 && families.size > 1
    LaunchedEffect(query, order, family, searching, onlyAvailable) { list.scrollToItem(0) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(24.dp), color = palette.sheetBg,
            modifier = Modifier.imePadding().padding(14.dp).widthIn(max = 520.dp).fillMaxWidth().testTag("managed-model-list"),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(solTr("选择内置模型", "Choose a built-in model"), color = palette.ink,
                        fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 25.sp, modifier = Modifier.weight(1f))
                    if (models.size >= 5) {
                        IconButton(onClick = { searching = !searching; query = "" },
                            modifier = Modifier.testTag("managed-search-toggle").semantics { contentDescription = search }) {
                            OrbitIcon(OrbitIconKind.SEARCH, if (searching) palette.blue else palette.ink2, 19.dp)
                        }
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = close }) {
                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink2, 16.dp)
                    }
                }
                if (showFamilies) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FamilyFilter(palette, solTr("全部", "All"), family == null) { family = null }
                        families.forEach { option ->
                            val label = if (option == ManagedFamily.OTHER) solTr("其他", "Other") else option.label
                            FamilyFilter(palette, label, family == option) { family = option }
                        }
                    }
                }
                LazyColumn(
                    state = list, modifier = Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
                    contentPadding = PaddingValues(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (searching) {
                        item {
                            OutlinedTextField(
                                value = query, onValueChange = { query = it.take(96) }, singleLine = true,
                                placeholder = { Text(search) },
                                leadingIcon = { OrbitIcon(OrbitIconKind.SEARCH, palette.ink2, 17.dp) },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().testTag("managed-model-search"),
                            )
                        }
                    }
                    if (models.count { it.canChoose && it.hasRates } >= 2) {
                        item {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                ManagedModelOrder.entries.forEach { option ->
                                    val selected = option == order
                                    Text(when (option) {
                                        ManagedModelOrder.CAPABILITY -> solTr("综合能力", "Capability")
                                        ManagedModelOrder.RECOMMENDED -> solTr("精选排序", "Featured")
                                        ManagedModelOrder.INPUT -> solTr("输入价 ↑", "Input ↑")
                                        ManagedModelOrder.OUTPUT -> solTr("输出价 ↑", "Output ↑")
                                    }, fontSize = 13.sp, lineHeight = 18.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (selected) palette.blue else palette.ink2,
                                        modifier = Modifier.selectable(selected) { order = option }.padding(vertical = 9.dp))
                                }
                            }
                        }
                    }
                    if (order == ManagedModelOrder.CAPABILITY) item {
                        Text(solTr("按产品定位分组，能力标记以接入测试为准。", "Grouped by product tier. Labels reflect tested features."),
                            color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (models.any { !it.canChoose }) {
                        item {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(solTr("仅看可用 · ${results.size} 项", "Available only · ${results.size} results"),
                                    fontSize = 13.sp, color = palette.ink2, modifier = Modifier.weight(1f))
                                val toggle = solTr("仅看可用", "Available only")
                                Switch(checked = onlyAvailable, onCheckedChange = { onlyAvailable = it },
                                    modifier = Modifier.testTag("managed-only-available").semantics { contentDescription = toggle })
                            }
                        }
                    }
                    item { RelayTerms(palette, hasComparison) }
                    if (results.isEmpty()) {
                        item {
                            Text(solTr("没有匹配的模型", "No matching models"), color = palette.ink2, fontSize = 14.sp)
                            TextButton(onClick = { query = ""; family = null; onlyAvailable = false }) { Text(solTr("清除筛选", "Clear filters"), color = palette.blue) }
                        }
                    }
                    items(results, key = { it.id }) { model ->
                        val checked = previewId == model.id
                        val shape = RoundedCornerShape(16.dp)
                        Surface(
                            color = if (checked) palette.blue.copy(alpha = .08f) else palette.surface,
                            shape = shape,
                            border = if (checked) BorderStroke(1.2.dp, palette.blue) else BorderStroke(.7.dp, palette.hairline),
                            modifier = Modifier.fillMaxWidth().clip(shape).testTag("managed-model-${model.id}")
                                .selectable(selected = checked, enabled = model.canChoose, role = Role.RadioButton) {
                                    onPreview(model.id)
                                },
                        ) {
                            Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                ManagedModelInfo(palette, model, activeId == model.id, checked, compact = true)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FamilyFilter(palette: OrbitPalette, label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = CircleShape,
        color = if (selected) palette.blue else palette.surfaceHigh,
        modifier = Modifier.padding(vertical = 4.dp).clip(CircleShape)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick),
    ) {
        Text(label, color = if (selected) palette.onBlue else palette.ink,
            fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp))
    }
}
