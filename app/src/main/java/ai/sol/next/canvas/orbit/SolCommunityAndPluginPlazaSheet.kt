/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import ai.sol.next.hub.SolSharePosterEngine
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.solTr
import ai.sol.next.plugins.SolQrEngine
import ai.sol.next.social.SolSocialAndPlazaStore
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.TimeUnit

private val BUMP_FRIEND_URI_REGEX = Regex("""solnext://friend\?[^\s"'<>]+""", RegexOption.IGNORE_CASE)

private fun extractBumpFriendUri(raw: String): String? =
    BUMP_FRIEND_URI_REGEX.find(raw.trim())?.value?.trim()?.trimEnd('.', ',', ';', ')', ']', '}', '。', '，', '！', '!')

/**
 * **Sol Open-Source Plugin Plaza (`开源插件广场`)**:
 * Browse, search, 1-tap install & run open-source community plugins integrated natively into Sol Next's
 * Agent + MCP host, AND submit new open-source plugins (`sol-plugin.json` v1) directly to the Plaza!
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolPluginPlazaSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onRunPluginPrompt: (String) -> Unit = {},
    onSharePluginToSquare: (SolPluginPlazaSpec.SolPluginManifest) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeLang = LocalSolLanguage.current
    val isZh = activeLang == SolLanguage.ZH_CN || activeLang == SolLanguage.ZH_TW
    val socialState by app.socialPlaza.state.collectAsState()
    val pluginHostState by app.universalPlugins.persisted.collectAsState()
    val installedIds = remember(pluginHostState) {
        pluginHostState.plazaManifests.map { it.id }.toSet()
    }

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("all") }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }
    var submitDialogOpen by remember { mutableStateOf(false) }
    val installingIds = remember { mutableStateMapOf<String, Boolean>() }
    var openHub by remember { mutableStateOf(false) }
    if(openHub)SolExtensionHub(app,ExtensionRequest(tab=1),palette.isDark,
        onClose={openHub=false},
        onDraft={ text ->
            openHub=false
            onDismiss()
            SolComposerPrefillBus.requestPrefill(text)
        },
        onPlaza={openHub=false})

    LaunchedEffect(Unit) {
        app.socialPlaza.refreshPluginPlaza()
    }

    val displayedPlugins = remember(
        socialState.plazaPlugins,
        pluginHostState.plazaManifests,
        searchQuery,
        selectedCategory,
        installedIds,
    ) {
        val mergedById = LinkedHashMap<String, SolPluginPlazaSpec.SolPluginManifest>()
        socialState.plazaPlugins.forEach { mergedById[it.id] = it }
        pluginHostState.plazaManifests.forEach { local ->
            if (selectedCategory=="installed" || !mergedById.containsKey(local.id)) {
                mergedById[local.id] = local
            }
        }
        val q = searchQuery.trim().lowercase()
        mergedById.values.filter { p ->
            val catOk = when (selectedCategory) {
                "all" -> true
                "installed" -> p.id in installedIds
                else -> p.category.equals(selectedCategory, ignoreCase = true)
            }
            val qOk = q.isEmpty() ||
                p.name.lowercase().contains(q) ||
                p.tagline.lowercase().contains(q) ||
                p.id.lowercase().contains(q) ||
                p.authorName.lowercase().contains(q) ||
                p.slashCommands.any { it.lowercase().contains(q) }
            catOk && qOk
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("sol-plugin-plaza-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = solTr("开源插件广场", "Open-Source Plugin Plaza"),
                        style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = solTr(
                            "Apache-2.0 开放插件生态 · 一键安装即与对话/任务/MCP深度集成",
                            "Apache-2.0 open plugin ecosystem · 1-tap install into chat, tasks & MCP",
                        ),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { submitDialogOpen = true },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("+ ${solTr("提交开源插件", "Submit")}", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }

            OutlinedButton(onClick={openHub=true},modifier=Modifier.fillMaxWidth()) {
                Text(solTr("导入与管理插件 · 应用互联","Import, manage and connect apps"))
            }

            if (socialState.plazaLoading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(SolShapes.Pill),
                    color = palette.blue,
                    trackColor = palette.blueContainer.copy(alpha = 0.4f),
                )
            }

            // Developer Ecosystem Callout Banner
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.blueContainer.copy(alpha = 0.45f),
                border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SolServiceBrandBadge("github", 32.dp, palette.isDark)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = solTr("欢迎全球开发者为 Sol Next 共建开源插件", "Build open-source plugins for Sol Next"),
                            style = SolType.BodyStrong.copy(fontSize = 13.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = solTr(
                                "只需 1 个 sol-plugin.json（支持 MCP、斜杠指令、四屏工作流）即可提交上线插件广场",
                                "Just 1 sol-plugin.json (MCP, slash commands, multi-screen workflows) to publish",
                            ),
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.ink3,
                        )
                    }
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(SolPluginPlazaSpec.GITHUB_PLUGIN_CONTRIBUTE_URL))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(solTr("SDK 文档 ›", "SDK Docs ›"), fontSize = 11.5.sp, color = palette.blue, maxLines = 1, softWrap = false)
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        solTr("搜索插件名、指令（如 /比价、Notion、代码、MCP…）", "Search plugins, slash commands, MCP…"),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SolPluginPlazaSpec.CATEGORIES.forEach { (catId, label) ->
                    val countSuffix = if (catId == "installed") " (${installedIds.size})" else ""
                    FilterChip(
                        selected = selectedCategory == catId,
                        onClick = { selectedCategory = catId },
                        label = { Text("${solTr(label)}$countSuffix", fontSize = 12.sp, maxLines = 1, softWrap = false) },
                    )
                }
            }

            if (!feedbackMsg.isNullOrBlank()) {
                val bannerBg = if (feedbackIsError) palette.redSoft else palette.greenSoft
                val bannerFg = if (feedbackIsError) palette.red else palette.green
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = bannerBg,
                    border = BorderStroke(0.75.dp, bannerFg.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = feedbackMsg!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = bannerFg,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "✕",
                            color = bannerFg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clickable { feedbackMsg = null }
                                .padding(start = 8.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                        )
                    }
                }
            }

            if (displayedPlugins.isEmpty() && !socialState.plazaLoading) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (selectedCategory == "installed" && searchQuery.isBlank()) {
                                solTr("还没有安装任何插件", "No plugins installed yet")
                            } else {
                                solTr("未找到匹配的开源插件", "No matching plugins found")
                            },
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = if (selectedCategory == "installed" && searchQuery.isBlank()) {
                                solTr("切换到「全部」浏览社区插件，或点击右上角提交你的开源插件", "Browse All plugins or submit your own open-source plugin")
                            } else {
                                solTr("尝试更换关键词、切换分类，或点击右上角提交新插件", "Try another keyword or category, or submit a new plugin")
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                            textAlign = TextAlign.Center,
                        )
                        if (selectedCategory != "all" || searchQuery.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    selectedCategory = "all"
                                    searchQuery = ""
                                },
                                shape = SolShapes.Pill,
                            ) {
                                Text(solTr("查看全部插件", "Show all plugins"), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            displayedPlugins.forEach { plugin ->
                val isInstalled = plugin.id in installedIds
                val isInstalling = installingIds[plugin.id] == true
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(
                        if (isInstalled) 1.dp else 0.75.dp,
                        if (isInstalled) palette.green.copy(alpha = 0.55f) else palette.border,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (plugin.brandId.isNotBlank()) {
                                SolServiceBrandBadge(plugin.brandId, 40.dp, palette.isDark)
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(palette.blueContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(plugin.iconEmoji, fontSize = 20.sp)
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(
                                        text = plugin.name,
                                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (plugin.verified) {
                                        Text(
                                            text = solTr("官方认证", "Verified"),
                                            style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.onBlueContainer,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(palette.blueContainer)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "${plugin.authorName} (${plugin.authorHandle}) · v${plugin.version} · ↓${plugin.downloads} · ★${plugin.stars}",
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Text(
                            text = plugin.tagline,
                            style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                            color = palette.ink2,
                        )

                        if (plugin.slashCommands.isNotEmpty() || plugin.mcpEndpointUrl.isNotBlank()) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                plugin.slashCommands.forEach { cmd ->
                                    Text(
                                        text = cmd,
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.onBlueContainer,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.blueContainer.copy(alpha = 0.65f))
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                if (plugin.mcpEndpointUrl.isNotBlank()) {
                                    Text(
                                        text = solTr("MCP 远端集成", "Remote MCP"),
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.green,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.greenSoft)
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        val sharePluginPosterPill: @Composable () -> Unit = {
                            Surface(
                                onClick = {
                                    scope.launch {
                                        val shared = SolSharePosterEngine.sharePluginPosterAsync(context, plugin, isZh)
                                        if (!shared) {
                                            feedbackIsError = true
                                            feedbackMsg = if (isZh) "未找到可用的系统分享应用" else "No share target available"
                                        }
                                    }
                                },
                                shape = SolShapes.Pill,
                                color = palette.sheetBg,
                                border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.45f)),
                            ) {
                                Text(
                                    text = solTr("分享海报", "Share"),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }

                        if (isInstalled) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        app.universalPlugins.uninstallPlazaPlugin(plugin.id)
                                        feedbackIsError = false
                                        feedbackMsg = "已卸载插件「${plugin.name}」"
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(solTr("已安装 · 卸载", "Uninstall"), fontSize = 11.5.sp, color = palette.ink2, maxLines = 1, softWrap = false)
                                }
                                pluginHostState.plazaManifests.firstOrNull { it.id==plugin.id }
                                    ?.takeIf { installed->pluginHostState.customPlugins.any { it.id==installed.id && it.enabled } }
                                    ?.quickActions?.firstOrNull()?.let { qa ->
                                    Button(
                                        onClick = {
                                            onDismiss()
                                            onRunPluginPrompt(qa.prompt)
                                        },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("▶ ${qa.label}", fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = { onSharePluginToSquare(plugin) },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(solTr("安利到广场", "Post to Square"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                                sharePluginPosterPill()
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    enabled = !isInstalling,
                                    onClick = {
                                        if (installingIds[plugin.id] == true) return@Button
                                        installingIds[plugin.id] = true
                                        scope.launch {
                                            try {
                                                val (ok, msg) = app.universalPlugins.installPlazaPlugin(plugin)
                                                feedbackIsError = !ok
                                                feedbackMsg = msg
                                            } finally {
                                                installingIds.remove(plugin.id)
                                            }
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = if (isInstalling) solTr("安装中…", "Installing…") else solTr("一键安装", "Install"),
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onSharePluginToSquare(plugin) },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(solTr("安利到广场", "Post"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                                sharePluginPosterPill()
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }

    if (submitDialogOpen) {
        SolSubmitPluginWizardDialog(
            palette = palette,
            app = app,
            onDismiss = { submitDialogOpen = false },
            onSubmitted = { ok, msg ->
                submitDialogOpen = false
                feedbackIsError = !ok
                feedbackMsg = msg
            },
        )
    }
}

@Composable
private fun SolSubmitPluginWizardDialog(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onSubmitted: (Boolean, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val profile = app.socialPlaza.state.value.profile
    val submitCategories = remember {
        SolPluginPlazaSpec.CATEGORIES.filterNot { it.first == "all" || it.first == "installed" }
    }
    val defaultSuffix = remember { (System.currentTimeMillis() % 10000L).toString().padStart(4, '0') }
    val safeHandle = remember(profile.handle) {
        profile.handle.removePrefix("@").lowercase().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "user" }
    }
    var idDraft by remember { mutableStateOf("dev.$safeHandle.plugin-$defaultSuffix") }
    var nameDraft by remember { mutableStateOf("") }
    var taglineDraft by remember { mutableStateOf("") }
    var categoryDraft by remember { mutableStateOf(submitCategories.firstOrNull()?.first ?: "productivity") }
    var repoDraft by remember { mutableStateOf("https://github.com/") }
    var mcpDraft by remember { mutableStateOf("") }
    var cmdDraft by remember { mutableStateOf("/mytool") }
    var ruleDraft by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var errText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = palette.sheetBg,
        title = {
            Text(
                solTr("提交开源插件到插件广场", "Submit Open-Source Plugin"),
                style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = solTr(
                        "提交后将立即可在本机与 Sol 插件广场展示，支持其他用户一键安装集成！",
                        "Once submitted, your plugin is listed in the Plaza and ready for 1-tap install!",
                    ),
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = palette.ink3,
                )
                Text(
                    text = solTr("插件分类", "Category"),
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    submitCategories.forEach { (catId, label) ->
                        FilterChip(
                            selected = categoryDraft == catId,
                            onClick = { if (!submitting) categoryDraft = catId },
                            label = { Text(solTr(label), fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                        )
                    }
                }
                OutlinedTextField(value = idDraft, onValueChange = { idDraft = it }, enabled = !submitting, label = { Text(solTr("插件唯一 ID (如 dev.you.tool)", "Plugin ID (e.g. dev.you.tool)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, enabled = !submitting, label = { Text(solTr("插件名称", "Plugin Name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = taglineDraft, onValueChange = { taglineDraft = it }, enabled = !submitting, label = { Text(solTr("一句话介绍", "Tagline")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = repoDraft, onValueChange = { repoDraft = it }, enabled = !submitting, label = { Text(solTr("开源仓库 URL (GitHub / Gitee)", "Repository URL (GitHub / Gitee)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = mcpDraft, onValueChange = { mcpDraft = it }, enabled = !submitting, label = { Text(solTr("可选 MCP 端点 (https://...)", "Optional MCP Endpoint (https://...)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = cmdDraft, onValueChange = { cmdDraft = it }, enabled = !submitting, label = { Text(solTr("触发斜杠指令（逗号分隔）", "Slash Commands (comma-separated)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = ruleDraft, onValueChange = { ruleDraft = it }, enabled = !submitting, label = { Text(solTr("集成到 Sol 智能体的能力规则", "Agent Capability Prompt Rule")) }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
                if (errText != null) {
                    Text(errText!!, color = palette.red, fontSize = 11.5.sp)
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) {
                Text(solTr("取消", "Cancel"))
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting,
                onClick = {
                    val trimmedRepo = repoDraft.trim()
                    val cleanRepo = if (
                        trimmedRepo.isBlank() ||
                        trimmedRepo.equals("https://github.com/", ignoreCase = true) ||
                        trimmedRepo.equals("https://github.com", ignoreCase = true)
                    ) {
                        ""
                    } else {
                        trimmedRepo
                    }
                    val manifest = SolPluginPlazaSpec.SolPluginManifest(
                        id = idDraft.trim().lowercase(),
                        name = nameDraft.trim(),
                        tagline = taglineDraft.trim(),
                        authorName = profile.displayName,
                        authorHandle = profile.handle,
                        category = categoryDraft,
                        kind = if (mcpDraft.isNotBlank()) "mcp" else "skill_pack",
                        repoUrl = cleanRepo,
                        mcpEndpointUrl = mcpDraft.trim(),
                        slashCommands = cmdDraft.split(',', '，', ' ').map { it.trim() }.filter { it.isNotEmpty() },
                        systemPromptRule = ruleDraft.trim().ifBlank { taglineDraft.trim() },
                    )
                    val validation = SolPluginPlazaSpec.validateManifest(manifest)
                    if (validation != null) {
                        errText = validation
                        return@TextButton
                    }
                    submitting = true
                    errText = null
                    scope.launch {
                        try {
                            val res = app.socialPlaza.submitPluginToPlaza(manifest)
                            if(res.ok)onSubmitted(true,res.message) else errText=res.message
                        } finally {
                            submitting = false
                        }
                    }
                },
            ) {
                Text(
                    if (submitting) solTr("提交中…", "Submitting…") else solTr("发布上线", "Publish"),
                    fontWeight = FontWeight.SemiBold,
                    color = palette.blue,
                )
            }
        },
    )
}

/**
 * **Sol Global Square & Phone-to-Phone "碰一碰交友" (`Sol 全球广场 · 类 X 全球社区`)**:
 * - Full X-style tabs: `推荐 (For You)` · `关注 (Following)` · `插件 (Plugins)` · `碰一碰好友 (Friends)`
 * - Real posts, replies, likes, reposts, follows, embedded 1-tap installable plugin cards, report/block
 * - Animated NFC + BLE + QR Phone-to-Phone "碰一碰交友" radar modal!
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolGlobalSocialSquareSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    initialPreAttachedPlugin: SolPluginPlazaSpec.SolPluginManifest? = null,
    onOpenPluginPlaza: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeLang = LocalSolLanguage.current
    val isZh = activeLang == SolLanguage.ZH_CN || activeLang == SolLanguage.ZH_TW
    val state by app.socialPlaza.state.collectAsState()
    val installedIds by app.universalPlugins.persisted.collectAsState()
    val installedSet = remember(installedIds) { installedIds.plazaManifests.map { it.id }.toSet() }

    var activeTab by remember { mutableStateOf("for_you") }
    var activeAttachedPlugin by remember(initialPreAttachedPlugin?.id) { mutableStateOf(initialPreAttachedPlugin) }
    var composeOpen by remember { mutableStateOf(initialPreAttachedPlugin != null) }
    var replyTarget by remember { mutableStateOf<SolSocialSquareClient.SocialPost?>(null) }
    var bumpModalOpen by remember { mutableStateOf(false) }
    var profileEditOpen by remember { mutableStateOf(false) }
    var toastMsg by remember { mutableStateOf<String?>(null) }
    var toastIsError by remember { mutableStateOf(false) }
    val installingIds = remember { mutableStateMapOf<String, Boolean>() }
    val expandedReplies = remember { mutableStateMapOf<String, Boolean>() }
    val loadingReplyIds = remember { mutableStateMapOf<String, Boolean>() }
    val loadedReplies = remember { mutableStateMapOf<String, List<SolSocialSquareClient.SocialPost>>() }

    LaunchedEffect(activeTab) {
        app.socialPlaza.syncIdentityFromAccount()
        app.socialPlaza.refreshFeed(tab = activeTab)
    }

    val socialRepliesHttp = remember(app) {
        val solApiHost = SolSocialSquareClient.DEFAULT_SOCIAL_API_BASE.toHttpUrlOrNull()?.host.orEmpty()
        SolSharedHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val isSolApiHost = solApiHost.isNotEmpty() &&
                    req.url.scheme.equals("https", ignoreCase = true) &&
                    req.url.host.equals(solApiHost, ignoreCase = true)
                val token = if (isSolApiHost) {
                    app.auth.sessionToken().replace("\r", "").replace("\n", "").trim()
                } else {
                    ""
                }
                val authed = if (token.isNotBlank() && req.header("Authorization") == null) {
                    req.newBuilder().header("Authorization", "Bearer $token").build()
                } else {
                    req
                }
                chain.proceed(authed)
            }
            .build()
    }

    fun loadRepliesForPost(postId: String) {
        if (loadingReplyIds[postId] == true) return
        loadingReplyIds[postId] = true
        expandedReplies[postId] = true
        val viewerUid = runCatching { app.auth.account.value?.uid?.trim().orEmpty() }
            .getOrDefault("")
            .ifBlank { state.profile.uid }
        scope.launch {
            try {
                val remote = SolSocialSquareClient.fetchReplies(
                    postId = postId,
                    viewerUid = viewerUid,
                    client = socialRepliesHttp,
                )
                loadedReplies[postId] = remote
            } finally {
                loadingReplyIds.remove(postId)
            }
        }
    }

    val filteredPosts = remember(state.feedPosts, activeTab, state.followingUids, state.friends) {
        val friendUids = state.friends.map { it.uid }.toSet()
        when (activeTab) {
            "following" -> state.feedPosts.filter { it.authorUid in state.followingUids || it.followingAuthor }
            "plugins" -> state.feedPosts.filter { it.pluginCard != null || it.tags.any { t -> t.contains("插件", true) || t.contains("plugin", true) } }
            "friends" -> state.feedPosts.filter { it.authorUid in friendUids }
            else -> state.feedPosts
        }.filter { it.parentPostId.isBlank() }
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .testTag("sol-global-social-square-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // X-Style Global Square Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(palette.blueContainer)
                        .clickable { profileEditOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = state.profile.displayName.take(1).uppercase(),
                        fontWeight = FontWeight.Bold,
                        color = palette.onBlueContainer,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = solTr("Sol 全球广场", "Sol Global Square"),
                        style = SolType.Title.copy(fontSize = 18.5.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${state.profile.displayName} ${state.profile.handle} · ${state.friends.size} ${solTr("位碰一碰好友", "bump friends")}",
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    onClick = { bumpModalOpen = true },
                    shape = SolShapes.Pill,
                    color = palette.blue,
                ) {
                    Text(
                        text = "📡 ${solTr("碰一碰交友", "Bump")}",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlue,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    )
                }
            }

            if (state.feedLoading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(SolShapes.Pill),
                    color = palette.blue,
                    trackColor = palette.blueContainer.copy(alpha = 0.4f),
                )
            }

            // Bump Success / Warning Banner
            if (!state.lastBumpBanner.isNullOrBlank()) {
                val bumpIsError = state.lastBumpBanner!!.contains("失败") ||
                    state.lastBumpBanner!!.contains("自己") ||
                    state.lastBumpBanner!!.contains("错误")
                val bBg = if (bumpIsError) palette.redSoft else palette.greenSoft
                val bFg = if (bumpIsError) palette.red else palette.green
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bBg,
                    border = BorderStroke(0.8.dp, bFg.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            state.lastBumpBanner!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = bFg,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "✕",
                            color = bFg,
                            modifier = Modifier
                                .clickable { app.socialPlaza.clearLastBumpBanner() }
                                .padding(4.dp),
                        )
                    }
                }
            }

            if (!toastMsg.isNullOrBlank()) {
                val tBg = if (toastIsError) palette.redSoft else palette.blueContainer.copy(alpha = 0.55f)
                val tFg = if (toastIsError) palette.red else palette.onBlueContainer
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = tBg,
                    border = BorderStroke(0.75.dp, tFg.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            toastMsg!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = if (toastIsError) FontWeight.Medium else FontWeight.Normal),
                            color = tFg,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "✕",
                            color = tFg,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clickable { toastMsg = null }
                                .padding(start = 8.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                        )
                    }
                }
            }

            // X-Style 4-Tab Bar + Quick Compose Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        "for_you" to solTr("为你推荐", "For You"),
                        "following" to solTr("正在关注", "Following"),
                        "plugins" to solTr("插件安利", "Plugins"),
                        "friends" to "${solTr("碰一碰好友", "Friends")} (${state.friends.size})",
                    ).forEach { (tabId, label) ->
                        FilterChip(
                            selected = activeTab == tabId,
                            onClick = { activeTab = tabId },
                            label = { Text(label, fontSize = 12.sp, maxLines = 1, softWrap = false) },
                        )
                    }
                }
                Surface(
                    onClick = { composeOpen = true },
                    shape = CircleShape,
                    color = palette.ink,
                ) {
                    Text(
                        text = "+ ${solTr("发帖", "Post")}",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.bg,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    )
                }
            }

            // Friends Tab Directory Card
            if (activeTab == "friends") {
                if (state.friends.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                solTr("📱🤝📱 两台手机贴一贴即可互加好友", "📱🤝📱 Tap phones to befriend instantly"),
                                style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                color = palette.ink,
                            )
                            Text(
                                solTr(
                                    "支持近场蓝牙雷达自动感应、面对面二维码扫码与链接分享，秒交换名片与彼此常用的开源插件！",
                                    "Supports Nearby BLE radar, face-to-face QR scan & share links to exchange profiles and plugins!",
                                ),
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                textAlign = TextAlign.Center,
                            )
                            Button(onClick = { bumpModalOpen = true }, shape = SolShapes.Pill) {
                                Text(solTr("立即开启碰一碰交友雷达", "Start Bump Radar"))
                            }
                        }
                    }
                } else {
                    state.friends.forEach { f ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surface,
                            border = BorderStroke(0.75.dp, palette.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    Modifier.size(38.dp).clip(CircleShape).background(palette.greenSoft),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(f.displayName.take(1).uppercase(), fontWeight = FontWeight.Bold, color = palette.green)
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${f.displayName}  ${f.handle}",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val metViaPrefix = solTr("通过", "Met via")
                                    val bumpViaLabel = solTr("碰一碰结识", "Bump")
                                    val favPluginLabel = solTr("常用插件", "Plugin")
                                    Text(
                                        text = buildString {
                                            append("$metViaPrefix ${f.via.uppercase()} $bumpViaLabel")
                                            if (f.featuredPluginName.isNotBlank()) append(" · $favPluginLabel ${f.featuredPluginName}")
                                        },
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    solTr("互为好友 ✓", "Friends ✓"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.green,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // Empty-state cards for social tabs when no posts match
            if (filteredPosts.isEmpty() && !state.feedLoading && activeTab != "friends") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val (emptyTitle, emptyDesc) = when (activeTab) {
                            "following" -> solTr("关注列表暂时空空如也", "No posts from followed creators") to
                                solTr("先去「为你推荐」关注感兴趣的 Sol 玩家与开源作者吧", "Follow Sol creators in For You to see their updates here")
                            "plugins" -> solTr("暂无插件安利动态", "No plugin posts yet") to
                                solTr("去开源插件广场挑一个插件分享到广场，或直接发布新帖", "Share a favorite plugin from the Plaza or publish a new post")
                            else -> solTr("广场暂时没有动态", "No posts in the feed yet") to
                                solTr("点击「+ 发帖」发出你的第一条 Sol 全球广场动态吧！", "Tap + Post to share your first update with the community!")
                        }
                        Text(emptyTitle, style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = palette.ink)
                        Text(emptyDesc, style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3, textAlign = TextAlign.Center)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (activeTab != "for_you") {
                                OutlinedButton(onClick = { activeTab = "for_you" }, shape = SolShapes.Pill) {
                                    Text(solTr("看看为你推荐", "Browse For You"), fontSize = 12.sp)
                                }
                            }
                            if (activeTab == "plugins") {
                                Button(onClick = onOpenPluginPlaza, shape = SolShapes.Pill) {
                                    Text(solTr("去逛插件广场", "Open Plugin Plaza"), fontSize = 12.sp)
                                }
                            } else {
                                Button(onClick = { composeOpen = true }, shape = SolShapes.Pill) {
                                    Text(solTr("发布第一条动态", "Create Post"), fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            // X-Style Timeline Posts
            filteredPosts.forEach { post ->
                val localReplies = remember(state.feedPosts, post.id) {
                    state.feedPosts.filter { it.parentPostId == post.id }
                }
                val fetchedReplies = loadedReplies[post.id].orEmpty()
                val mergedReplies = remember(localReplies, fetchedReplies) {
                    val map = LinkedHashMap<String, SolSocialSquareClient.SocialPost>()
                    localReplies.forEach { map[it.id] = it }
                    fetchedReplies.forEach { map[it.id] = it }
                    map.values.toList()
                }
                val repliesExpanded = expandedReplies[post.id] == true
                val repliesLoading = loadingReplyIds[post.id] == true
                var postMenuExpanded by remember(post.id) { mutableStateOf(false) }

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(palette.blueContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(post.authorName.take(1).uppercase(), fontWeight = FontWeight.Bold, color = palette.onBlueContainer)
                            }
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(
                                        post.authorName,
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (post.authorVerified) {
                                        Text(
                                            "✓",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Black,
                                            color = palette.onBlue,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.clip(CircleShape).background(palette.blue).padding(horizontal = 4.dp),
                                        )
                                    }
                                    if (post.authorBadge.isNotBlank()) {
                                        Text(
                                            post.authorBadge,
                                            style = SolType.Micro.copy(fontSize = 10.sp),
                                            color = palette.onBlueContainer,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.clip(SolShapes.Pill).background(palette.blueContainer).padding(horizontal = 6.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "${post.authorHandle} · ${SolSocialSquareClient.formatRelativeTime(post.createdAtMs)}",
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (post.authorUid != state.profile.uid) {
                                Surface(
                                    onClick = { scope.launch { app.socialPlaza.toggleFollow(post.authorUid) } },
                                    shape = SolShapes.Pill,
                                    color = if (post.followingAuthor) palette.surfaceHigh else palette.ink,
                                ) {
                                    Text(
                                        text = if (post.followingAuthor) solTr("已关注", "Following") else solTr("关注", "Follow"),
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (post.followingAuthor) palette.ink2 else palette.bg,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }

                        Text(
                            text = post.content,
                            style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                            color = palette.ink,
                        )

                        // Embedded 1-Tap Installable Plugin Card inside X Post!
                        post.pluginCard?.let { card ->
                            val isInst = card.id in installedSet
                            val isCardInstalling = installingIds[card.id] == true
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = palette.bg.copy(alpha = 0.7f),
                                border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                                ) {
                                    if (card.brandId.isNotBlank()) {
                                        SolServiceBrandBadge(card.brandId, 34.dp, palette.isDark)
                                    } else {
                                        Text(card.iconEmoji, fontSize = 22.sp)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            card.name,
                                            style = SolType.BodyStrong.copy(fontSize = 13.sp),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            card.tagline,
                                            style = SolType.Micro.copy(fontSize = 11.sp),
                                            color = palette.ink3,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    OutlinedButton(
                                        enabled = !isCardInstalling,
                                        onClick = {
                                            if (isInst) {
                                                onOpenPluginPlaza()
                                            } else {
                                                if (installingIds[card.id] == true) return@OutlinedButton
                                                installingIds[card.id] = true
                                                val full = state.plazaPlugins.firstOrNull { it.id == card.id }
                                                    ?: SolPluginPlazaSpec.SolPluginManifest(
                                                        id = card.id,
                                                        name = card.name,
                                                        tagline = card.tagline,
                                                        version = card.version,
                                                        brandId = card.brandId,
                                                        iconEmoji = card.iconEmoji,
                                                        systemPromptRule = card.tagline,
                                                    )
                                                scope.launch {
                                                    try {
                                                        val (ok, msg) = app.universalPlugins.installPlazaPlugin(full)
                                                        toastIsError = !ok
                                                        toastMsg = msg
                                                    } finally {
                                                        installingIds.remove(card.id)
                                                    }
                                                }
                                            }
                                        },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = when {
                                                isCardInstalling -> solTr("安装中…", "Installing…")
                                                isInst -> solTr("已安装 ✓", "Installed ✓")
                                                else -> solTr("装插件", "Install")
                                            },
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }

                        // X-Style Action Bar (Reply / Repost / Like / More Menu)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        if (post.replyCount > 0 && !repliesExpanded) {
                                            loadRepliesForPost(post.id)
                                        }
                                        replyTarget = post
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text("💬 ${post.replyCount}", fontSize = 12.sp, color = palette.ink2)
                                }
                                if (post.replyCount > 0) {
                                    TextButton(
                                        onClick = {
                                            if (repliesExpanded) {
                                                expandedReplies[post.id] = false
                                            } else {
                                                loadRepliesForPost(post.id)
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            if (repliesExpanded) solTr("收起回复", "Hide") else solTr("查看回复", "Replies"),
                                            fontSize = 11.sp,
                                            color = palette.blue,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                            TextButton(onClick = { scope.launch { app.socialPlaza.toggleRepost(post.id) } }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                                Text("🔁 ${post.repostCount}", fontSize = 12.sp, color = if (post.repostedByMe) palette.green else palette.ink2)
                            }
                            TextButton(onClick = { scope.launch { app.socialPlaza.toggleLike(post.id) } }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                                Text(if (post.likedByMe) "❤️ ${post.likeCount}" else "🤍 ${post.likeCount}", fontSize = 12.sp, color = if (post.likedByMe) palette.red else palette.ink2)
                            }
                            Surface(
                                onClick = {
                                    scope.launch {
                                        val shared = SolSharePosterEngine.shareSquarePostPosterAsync(context, post, isZh)
                                        if (!shared) {
                                            toastIsError = true
                                            toastMsg = if (isZh) "未找到可用的系统分享应用" else "No share target available"
                                        }
                                    }
                                },
                                shape = SolShapes.Pill,
                                color = palette.sheetBg,
                                border = BorderStroke(0.7.dp, palette.blue.copy(alpha = 0.4f)),
                            ) {
                                Text(
                                    text = solTr("分享海报", "Share"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                )
                            }
                            Box {
                                TextButton(
                                    onClick = { postMenuExpanded = true },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text("⋯", fontSize = 14.sp, color = palette.ink3)
                                }
                                DropdownMenu(
                                    expanded = postMenuExpanded,
                                    onDismissRequest = { postMenuExpanded = false },
                                    containerColor = palette.sheetBg,
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(solTr("复制文案", "Copy text"), color = palette.ink, fontSize = 13.sp) },
                                        onClick = {
                                            postMenuExpanded = false
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Sol Post", post.content))
                                            toastIsError = false
                                            toastMsg = "✓ 已复制动态文案到剪贴板"
                                        },
                                    )
                                    if (post.authorUid != state.profile.uid) {
                                        DropdownMenuItem(
                                            text = { Text(solTr("屏蔽作者", "Block author"), color = palette.ink, fontSize = 13.sp) },
                                            onClick = {
                                                postMenuExpanded = false
                                                app.socialPlaza.blockUser(post.authorUid)
                                                toastIsError = false
                                                toastMsg = "✓ 已屏蔽「${post.authorName}」，后续不再显示该作者动态"
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(solTr("举报动态", "Report post"), color = palette.red, fontSize = 13.sp) },
                                            onClick = {
                                                postMenuExpanded = false
                                                scope.launch {
                                                    val ok = app.socialPlaza.reportPost(post.id, "user_report")
                                                    toastIsError = !ok
                                                    toastMsg = if (ok) {
                                                        "已收到反馈，社区安全系统将审核该动态"
                                                    } else {
                                                        "举报提交失败，请检查网络后重试"
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        if (repliesLoading) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp)
                                    .clip(SolShapes.Pill),
                                color = palette.blue,
                                trackColor = palette.blueContainer.copy(alpha = 0.3f),
                            )
                        }
                        if (repliesExpanded || mergedReplies.isNotEmpty()) {
                            if (mergedReplies.isNotEmpty()) {
                                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)
                                mergedReplies.take(if (repliesExpanded) 12 else 3).forEach { r ->
                                    Text(
                                        text = "${r.authorName}：${r.content}",
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink2,
                                    )
                                }
                            } else if (repliesExpanded && !repliesLoading) {
                                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)
                                Text(
                                    text = solTr("暂无可展示的回复，点击 💬 抢先留言", "No replies loaded yet — tap 💬 to reply"),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink3,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    // Compose Post / Reply Dialog
    if (composeOpen || replyTarget != null) {
        val currentAttached = if (replyTarget == null) activeAttachedPlugin else null
        var draft by remember(replyTarget?.id, currentAttached?.id) {
            mutableStateOf(
                if (currentAttached != null && replyTarget == null) {
                    "推荐一个超好用的 Sol Next 开源插件「${currentAttached.name}」：${currentAttached.tagline} #SolNext #开源插件"
                } else "",
            )
        }
        var posting by remember { mutableStateOf(false) }
        val dismissCompose: () -> Unit = {
            if (!posting) {
                composeOpen = false
                replyTarget = null
                activeAttachedPlugin = null
            }
        }
        AlertDialog(
            onDismissRequest = dismissCompose,
            containerColor = palette.sheetBg,
            title = {
                Text(
                    text = if (replyTarget != null) "${solTr("回复", "Reply to")} ${replyTarget!!.authorName}" else solTr("发布全球广场动态", "New Global Square Post"),
                    style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (currentAttached != null) {
                        Surface(
                            shape = SolShapes.Pill,
                            color = palette.blueContainer.copy(alpha = 0.65f),
                            border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "${solTr("附带插件卡片", "Plugin")}: ${currentAttached.name}",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.onBlueContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = "✕",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.onBlueContainer,
                                    modifier = Modifier
                                        .clickable(enabled = !posting) { activeAttachedPlugin = null }
                                        .padding(2.dp),
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        enabled = !posting,
                        placeholder = { Text(solTr("分享你的 Sol 自动化玩法、开源插件或想法（支持 #话题 标签）…", "Share your Sol automation, plugin or idea (#tags supported)…")) },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !posting, onClick = dismissCompose) {
                    Text(solTr("取消", "Cancel"))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draft.trim().isNotEmpty() && !posting,
                    onClick = {
                        posting = true
                        val parentId = replyTarget?.id.orEmpty()
                        val attachedForPublish = if (parentId.isBlank()) activeAttachedPlugin else null
                        scope.launch {
                            try {
                                val res = app.socialPlaza.publishPost(
                                    content = draft.trim(),
                                    parentPostId = parentId,
                                    attachedPlugin = attachedForPublish,
                                )
                                toastIsError = !res.ok
                                toastMsg = res.message
                                if (res.ok) {
                                    if (parentId.isNotBlank()) {
                                        val posted = res.data
                                        if (posted != null) {
                                            loadedReplies[parentId] = (loadedReplies[parentId].orEmpty() + posted).distinctBy { it.id }
                                            expandedReplies[parentId] = true
                                        }
                                        loadRepliesForPost(parentId)
                                    }
                                    composeOpen = false
                                    replyTarget = null
                                    activeAttachedPlugin = null
                                }
                            } finally {
                                posting = false
                            }
                        }
                    },
                ) {
                    Text(
                        if (posting) solTr("发布中…", "Posting…") else solTr("立即发布", "Publish"),
                        fontWeight = FontWeight.SemiBold,
                        color = palette.blue,
                    )
                }
            },
        )
    }

    // Profile Editor Dialog
    if (profileEditOpen) {
        var nameDraft by remember { mutableStateOf(state.profile.displayName) }
        var handleDraft by remember { mutableStateOf(state.profile.handle) }
        var bioDraft by remember { mutableStateOf(state.profile.bio) }
        AlertDialog(
            onDismissRequest = { profileEditOpen = false },
            containerColor = palette.sheetBg,
            title = { Text(solTr("编辑我的 Sol 广场名片", "Edit My Square Profile"), style = SolType.Title.copy(fontSize = 17.sp), color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, label = { Text(solTr("昵称", "Display Name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = handleDraft, onValueChange = { handleDraft = it }, label = { Text(solTr("ID (@handle)", "Handle (@handle)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = bioDraft, onValueChange = { bioDraft = it }, label = { Text(solTr("个人签名", "Bio")) }, maxLines = 3, modifier = Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(onClick = { profileEditOpen = false }) { Text(solTr("取消", "Cancel")) } },
            confirmButton = {
                TextButton(onClick = {
                    app.socialPlaza.updateProfile(nameDraft, handleDraft, bioDraft)
                    profileEditOpen = false
                    toastIsError = false
                    toastMsg = "✓ 名片已更新，碰一碰与广场发帖同步生效"
                }) { Text(solTr("保存", "Save"), color = palette.blue, fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    // Phone-to-Phone Animated BLE + QR "碰一碰交友" Radar Modal!
    if (bumpModalOpen) {
        SolBumpToBefriendModal(
            palette = palette,
            app = app,
            onDismiss = { bumpModalOpen = false },
        )
    }
}

@Composable
private fun SolBumpToBefriendModal(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val state by app.socialPlaza.state.collectAsState()
    var radarNote by remember { mutableStateOf("正在开启近场蓝牙交友雷达…") }
    var pasteFriendLink by remember { mutableStateOf("") }
    var pasteFeedbackError by remember { mutableStateOf<String?>(null) }
    val myBumpUri = remember(state.profile) { app.socialPlaza.buildMyBumpUri() }
    val extractedFriendUri = remember(pasteFriendLink) { extractBumpFriendUri(pasteFriendLink) }
    val qrBitmap by produceState<Bitmap?>(initialValue = null, key1 = myBumpUri) {
        value = withContext(Dispatchers.Default) {
            SolQrEngine.renderStyledQrBitmap(content = myBumpUri, sizePx = 420, centerLabel = "SOL")
        }
    }

    val btPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val (_, msg) = app.socialPlaza.startBumpRadar()
        radarNote = msg
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            btPermLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN,
                ),
            )
        } else {
            val (_, msg) = app.socialPlaza.startBumpRadar()
            radarNote = msg
        }
    }
    DisposableEffect(Unit) {
        onDispose { app.socialPlaza.stopBumpRadar() }
    }

    val pulseTrans = rememberInfiniteTransition(label = "bumpRadarPulse")
    val wave by pulseTrans.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_800, easing = LinearEasing), RepeatMode.Restart),
        label = "wave",
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.sheetBg,
        title = {
            Text(
                "📡 ${solTr("手机碰一碰交友", "Bump to Befriend")}",
                style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                color = palette.ink,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Concentric Animated BLE Radar
                Box(Modifier.size(120.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize()) {
                        val c = Offset(size.width * 0.5f, size.height * 0.5f)
                        val maxR = size.minDimension * 0.48f
                        for (i in 0..2) {
                            val t = (wave + i * 0.33f) % 1f
                            drawCircle(
                                color = palette.blue.copy(alpha = (1f - t) * 0.55f),
                                radius = maxR * (0.25f + t * 0.75f),
                                center = c,
                                style = Stroke(width = 2.4.dp.toPx()),
                            )
                        }
                    }
                    Surface(shape = CircleShape, color = palette.blue, modifier = Modifier.size(48.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("🤝", fontSize = 22.sp)
                        }
                    }
                }

                Text(
                    text = radarNote,
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = palette.blue,
                    textAlign = TextAlign.Center,
                )

                // Live Nearby BLE Sol Friends Discovered!
                if (state.nearbyPeers.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            solTr("附近感应到的 Sol 好友（点击秒加）：", "Nearby Sol friends detected (tap to add):"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.green,
                        )
                        state.nearbyPeers.forEach { peer ->
                            Surface(
                                onClick = {
                                    app.socialPlaza.befriendNearbyPeer(peer)
                                    onDismiss()
                                },
                                shape = RoundedCornerShape(14.dp),
                                color = palette.greenSoft,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(peer.displayName, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${peer.handle} · 信号 ${peer.rssi} dBm", style = SolType.Micro.copy(fontSize = 11.sp), color = palette.ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        solTr("碰一下加好友 ›", "Add ›"),
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                                        color = palette.green,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }

                // Pure On-Device QR Card for Instant Face-to-Face Scan (rasterized off Main thread)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White,
                    border = BorderStroke(1.dp, palette.border),
                ) {
                    val bmp = qrBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = ai.sol.next.i18n.SolLabels.show("Sol 碰一碰好友二维码"),
                            modifier = Modifier
                                .size(156.dp)
                                .padding(8.dp),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(156.dp)
                                .padding(8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                solTr("生成二维码中…", "Generating QR…"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = Color(0xFF475569),
                            )
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Sol Friend Card", myBumpUri))
                            radarNote = "✓ 已复制我的碰一碰名片链接，发给好友点击即加！"
                        },
                        shape = SolShapes.Pill,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(solTr("复制名片链接", "Copy Link"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = {
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, "和我用 Sol Next 碰一碰加好友：$myBumpUri")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { context.startActivity(Intent.createChooser(share, "分享我的 Sol 名片").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        },
                        shape = SolShapes.Pill,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(solTr("系统分享", "Share"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                    }
                }

                // Paste friend's `solnext://friend?...` URI or full share text directly
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = pasteFriendLink,
                        onValueChange = {
                            pasteFriendLink = it
                            pasteFeedbackError = null
                        },
                        placeholder = { Text(solTr("粘贴好友分享文案或 solnext://friend 链接", "Paste share text or solnext://friend link"), fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = extractedFriendUri != null,
                        onClick = {
                            val uri = extractedFriendUri
                            if (uri == null) {
                                pasteFeedbackError = "未识别到有效的 solnext://friend 名片链接"
                                return@Button
                            }
                            val parsed = SolSocialSquareClient.parseBumpFriendUri(uri, via = "link")
                            if (parsed == null) {
                                pasteFeedbackError = "名片链接格式无效或信息不完整，请让好友重新分享"
                                return@Button
                            }
                            if (SolSocialAndPlazaStore.isSameSocialUid(parsed.uid, state.profile.uid)) {
                                pasteFeedbackError = "这是你自己的名片哦，请粘贴或扫描好友的链接 ✨"
                                return@Button
                            }
                            val added = app.socialPlaza.handleIncomingFriendUri(uri, via = "link")
                            if (added != null) {
                                pasteFriendLink = ""
                                pasteFeedbackError = null
                                onDismiss()
                            } else {
                                pasteFeedbackError = app.socialPlaza.state.value.lastBumpBanner
                                    ?: "添加好友失败，请检查名片链接是否完整"
                            }
                        },
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(solTr("添加", "Add"), fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }
                if (!pasteFeedbackError.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.redSoft,
                        border = BorderStroke(0.75.dp, palette.red.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = pasteFeedbackError!!,
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.red,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "✕",
                                color = palette.red,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clickable { pasteFeedbackError = null }
                                    .padding(start = 6.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(solTr("完成", "Done")) }
        },
    )
}
