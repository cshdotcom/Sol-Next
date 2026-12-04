/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import ai.sol.next.i18n.solTr
import ai.sol.next.plugins.SolQrEngine
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableStateOf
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
import kotlinx.coroutines.launch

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
    val socialState by app.socialPlaza.state.collectAsState()
    val pluginHostState by app.universalPlugins.persisted.collectAsState()
    val installedIds = remember(pluginHostState) {
        pluginHostState.plazaManifests.map { it.id }.toSet()
    }

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("all") }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }
    var submitDialogOpen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        app.socialPlaza.refreshPluginPlaza()
    }

    val displayedPlugins = remember(socialState.plazaPlugins, searchQuery, selectedCategory, installedIds) {
        val q = searchQuery.trim().lowercase()
        socialState.plazaPlugins.filter { p ->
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
                        text = "Apache-2.0 开放插件生态 · 一键安装即与对话/任务/MCP深度集成",
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                Button(
                    onClick = { submitDialogOpen = true },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("+ ${solTr("提交开源插件", "Submit")}", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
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
                            text = "欢迎全球开发者为 Sol Next 共建开源插件",
                            style = SolType.BodyStrong.copy(fontSize = 13.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = "只需 1 个 sol-plugin.json（支持 MCP、斜杠指令、四屏工作流）即可提交上线插件广场",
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
                        Text("SDK 文档 ›", fontSize = 11.5.sp, color = palette.blue)
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索插件名、指令（如 /比价、Notion、代码、MCP…）", fontSize = 13.sp) },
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
                        label = { Text("$label$countSuffix", fontSize = 12.sp, maxLines = 1, softWrap = false) },
                    )
                }
            }

            if (!feedbackMsg.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.greenSoft,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = feedbackMsg!!,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.green,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            displayedPlugins.forEach { plugin ->
                val isInstalled = plugin.id in installedIds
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
                                    )
                                    if (plugin.verified) {
                                        Text(
                                            text = "官方认证",
                                            style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.blue,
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
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.blueContainer.copy(alpha = 0.65f))
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                if (plugin.mcpEndpointUrl.isNotBlank()) {
                                    Text(
                                        text = "MCP 远端集成",
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.green,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.greenSoft)
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isInstalled) {
                                OutlinedButton(
                                    onClick = {
                                        app.universalPlugins.uninstallPlazaPlugin(plugin.id)
                                        feedbackMsg = "已卸载插件「${plugin.name}」"
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text("已安装 · 卸载", fontSize = 11.5.sp, color = palette.ink2)
                                }
                                plugin.quickActions.firstOrNull()?.let { qa ->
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
                            } else {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val (_, msg) = app.universalPlugins.installPlazaPlugin(plugin)
                                            feedbackMsg = msg
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 5.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(solTr("一键安装", "Install"), fontSize = 12.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = { onSharePluginToSquare(plugin) },
                                shape = SolShapes.Pill,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("安利到广场", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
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
            onSubmitted = { msg ->
                submitDialogOpen = false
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
    onSubmitted: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val profile = app.socialPlaza.state.value.profile
    var idDraft by remember { mutableStateOf("dev.${profile.handle.removePrefix("@")}.my-plugin") }
    var nameDraft by remember { mutableStateOf("") }
    var taglineDraft by remember { mutableStateOf("") }
    var categoryDraft by remember { mutableStateOf("productivity") }
    var repoDraft by remember { mutableStateOf("https://github.com/") }
    var mcpDraft by remember { mutableStateOf("") }
    var cmdDraft by remember { mutableStateOf("/mytool") }
    var ruleDraft by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var errText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.sheetBg,
        title = {
            Text("提交开源插件到插件广场", style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "提交后将立即可在本机与 Sol 插件广场展示，支持其他用户一键安装集成！",
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = palette.ink3,
                )
                OutlinedTextField(value = idDraft, onValueChange = { idDraft = it }, label = { Text("插件唯一 ID (如 dev.you.tool)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, label = { Text("插件名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = taglineDraft, onValueChange = { taglineDraft = it }, label = { Text("一句话介绍") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = repoDraft, onValueChange = { repoDraft = it }, label = { Text("开源仓库 URL (GitHub / Gitee)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = mcpDraft, onValueChange = { mcpDraft = it }, label = { Text("可选 MCP 端点 (https://...)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = cmdDraft, onValueChange = { cmdDraft = it }, label = { Text("触发斜杠指令（逗号分隔）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = ruleDraft, onValueChange = { ruleDraft = it }, label = { Text("集成到 Sol 智能体的能力规则") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
                if (errText != null) {
                    Text(errText!!, color = palette.red, fontSize = 11.5.sp)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = !submitting,
                onClick = {
                    val manifest = SolPluginPlazaSpec.SolPluginManifest(
                        id = idDraft.trim().lowercase(),
                        name = nameDraft.trim(),
                        tagline = taglineDraft.trim(),
                        authorName = profile.displayName,
                        authorHandle = profile.handle,
                        category = categoryDraft,
                        kind = if (mcpDraft.isNotBlank()) "mcp" else "skill_pack",
                        repoUrl = repoDraft.trim().takeIf { it.length > 19 }.orEmpty(),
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
                        val res = app.socialPlaza.submitPluginToPlaza(manifest)
                        // Also auto-install locally for instant verification!
                        app.universalPlugins.installPlazaPlugin(res.plugin ?: manifest)
                        submitting = false
                        onSubmitted(res.message)
                    }
                },
            ) {
                Text(if (submitting) "提交中…" else "发布上线", fontWeight = FontWeight.SemiBold, color = palette.blue)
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
    val scope = rememberCoroutineScope()
    val state by app.socialPlaza.state.collectAsState()
    val installedIds by app.universalPlugins.persisted.collectAsState()
    val installedSet = remember(installedIds) { installedIds.plazaManifests.map { it.id }.toSet() }

    var activeTab by remember { mutableStateOf("for_you") }
    var composeOpen by remember { mutableStateOf(initialPreAttachedPlugin != null) }
    var replyTarget by remember { mutableStateOf<SolSocialSquareClient.SocialPost?>(null) }
    var bumpModalOpen by remember { mutableStateOf(false) }
    var profileEditOpen by remember { mutableStateOf(false) }
    var toastMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeTab) {
        app.socialPlaza.syncIdentityFromAccount()
        app.socialPlaza.refreshFeed(tab = activeTab)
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
                        text = "Sol 全球广场",
                        style = SolType.Title.copy(fontSize = 18.5.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                    Text(
                        text = "${state.profile.displayName} ${state.profile.handle} · ${state.friends.size} 位碰一碰好友",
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
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    )
                }
            }

            // Bump Success Banner
            if (!state.lastBumpBanner.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.greenSoft,
                    border = BorderStroke(0.8.dp, palette.green.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(state.lastBumpBanner!!, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = palette.green, modifier = Modifier.weight(1f))
                        Text("✕", color = palette.green, modifier = Modifier.clickable { app.socialPlaza.clearLastBumpBanner() }.padding(4.dp))
                    }
                }
            }

            if (!toastMsg.isNullOrBlank()) {
                Surface(shape = RoundedCornerShape(12.dp), color = palette.blueContainer.copy(alpha = 0.55f), modifier = Modifier.fillMaxWidth()) {
                    Text(toastMsg!!, style = SolType.Micro.copy(fontSize = 12.sp), color = palette.onBlueContainer, modifier = Modifier.padding(10.dp))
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
                        "for_you" to "为你推荐",
                        "following" to "正在关注",
                        "plugins" to "插件安利",
                        "friends" to "碰一碰好友 (${state.friends.size})",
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
                        text = "+ 发帖",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.bg,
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
                            Text("📱🤝📱 两台手机贴一贴即可互加好友", style = SolType.BodyStrong.copy(fontSize = 15.sp), color = palette.ink)
                            Text("支持 NFC 碰一碰、近场蓝牙雷达自动感应、面对面二维码扫码，秒交换名片与彼此常用的开源插件！", style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3, textAlign = TextAlign.Center)
                            Button(onClick = { bumpModalOpen = true }, shape = SolShapes.Pill) {
                                Text("立即开启碰一碰交友雷达")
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
                                    Text("${f.displayName}  ${f.handle}", style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink)
                                    Text(
                                        text = buildString {
                                            append("通过 ${f.via.uppercase()} 碰一碰结识")
                                            if (f.featuredPluginName.isNotBlank()) append(" · 常用插件「${f.featuredPluginName}」")
                                        },
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                Text("互为好友 ✓", style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold), color = palette.green)
                            }
                        }
                    }
                }
            }

            // X-Style Timeline Posts
            filteredPosts.forEach { post ->
                val replies = remember(state.feedPosts, post.id) {
                    state.feedPosts.filter { it.parentPostId == post.id }
                }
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
                                    Text(post.authorName, style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink, maxLines = 1)
                                    if (post.authorVerified) {
                                        Text("✓", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Color.White, modifier = Modifier.clip(CircleShape).background(palette.blue).padding(horizontal = 4.dp))
                                    }
                                    if (post.authorBadge.isNotBlank()) {
                                        Text(post.authorBadge, style = SolType.Micro.copy(fontSize = 10.sp), color = palette.blue, modifier = Modifier.clip(SolShapes.Pill).background(palette.blueContainer).padding(horizontal = 6.dp, vertical = 1.dp))
                                    }
                                }
                                Text(
                                    text = "${post.authorHandle} · ${formatRelativeTimeZh(post.createdAtMs)}",
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = palette.ink3,
                                )
                            }
                            if (post.authorUid != state.profile.uid) {
                                Surface(
                                    onClick = { scope.launch { app.socialPlaza.toggleFollow(post.authorUid) } },
                                    shape = SolShapes.Pill,
                                    color = if (post.followingAuthor) palette.surfaceHigh else palette.ink,
                                ) {
                                    Text(
                                        text = if (post.followingAuthor) "已关注" else "关注",
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (post.followingAuthor) palette.ink2 else palette.bg,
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
                                        Text(card.name, style = SolType.BodyStrong.copy(fontSize = 13.sp), color = palette.ink)
                                        Text(card.tagline, style = SolType.Micro.copy(fontSize = 11.sp), color = palette.ink3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            if (isInst) {
                                                onOpenPluginPlaza()
                                            } else {
                                                val full = state.plazaPlugins.firstOrNull { it.id == card.id }
                                                    ?: SolPluginPlazaSpec.SolPluginManifest(
                                                        id = card.id,
                                                        name = card.name,
                                                        tagline = card.tagline,
                                                        version = card.version,
                                                        brandId = card.brandId,
                                                        iconEmoji = card.iconEmoji,
                                                    )
                                                scope.launch {
                                                    val (_, msg) = app.universalPlugins.installPlazaPlugin(full)
                                                    toastMsg = msg
                                                }
                                            }
                                        },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                                    ) {
                                        Text(if (isInst) "已安装 ✓" else "装插件", fontSize = 11.sp)
                                    }
                                }
                            }
                        }

                        // X-Style Action Bar (Reply / Repost / Like / Report)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { replyTarget = post }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                                Text("💬 ${post.replyCount}", fontSize = 12.sp, color = palette.ink2)
                            }
                            TextButton(onClick = { scope.launch { app.socialPlaza.toggleRepost(post.id) } }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                                Text("🔁 ${post.repostCount}", fontSize = 12.sp, color = if (post.repostedByMe) palette.green else palette.ink2)
                            }
                            TextButton(onClick = { scope.launch { app.socialPlaza.toggleLike(post.id) } }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                                Text(if (post.likedByMe) "❤️ ${post.likeCount}" else "🤍 ${post.likeCount}", fontSize = 12.sp, color = if (post.likedByMe) palette.red else palette.ink2)
                            }
                            if (post.authorUid != state.profile.uid) {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            app.socialPlaza.reportPost(post.id, "user_report")
                                            toastMsg = "已收到反馈，社区安全系统将审核该动态"
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text("⋯", fontSize = 14.sp, color = palette.ink3)
                                }
                            }
                        }

                        if (replies.isNotEmpty()) {
                            HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)
                            replies.take(3).forEach { r ->
                                Text(
                                    text = "${r.authorName}：${r.content}",
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink2,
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
        var draft by remember(replyTarget?.id, initialPreAttachedPlugin?.id) {
            mutableStateOf(
                if (initialPreAttachedPlugin != null && replyTarget == null) {
                    "推荐一个超好用的 Sol Next 开源插件「${initialPreAttachedPlugin.name}」：${initialPreAttachedPlugin.tagline} #SolNext #开源插件"
                } else "",
            )
        }
        var posting by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { composeOpen = false; replyTarget = null },
            containerColor = palette.sheetBg,
            title = {
                Text(
                    text = if (replyTarget != null) "回复 ${replyTarget!!.authorName}" else "发布全球广场动态",
                    style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
            },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("分享你的 Sol 自动化玩法、开源插件或想法（支持 #话题 标签）…") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            dismissButton = { TextButton(onClick = { composeOpen = false; replyTarget = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = draft.trim().isNotEmpty() && !posting,
                    onClick = {
                        posting = true
                        val parentId = replyTarget?.id.orEmpty()
                        scope.launch {
                            val res = app.socialPlaza.publishPost(
                                content = draft.trim(),
                                parentPostId = parentId,
                                attachedPlugin = if (parentId.isBlank()) initialPreAttachedPlugin else null,
                            )
                            posting = false
                            composeOpen = false
                            replyTarget = null
                            toastMsg = res.message
                        }
                    },
                ) {
                    Text(if (posting) "发布中…" else "立即发布", fontWeight = FontWeight.SemiBold, color = palette.blue)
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
            title = { Text("编辑我的 Sol 广场名片", style = SolType.Title.copy(fontSize = 17.sp), color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, label = { Text("昵称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = handleDraft, onValueChange = { handleDraft = it }, label = { Text("ID (@handle)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = bioDraft, onValueChange = { bioDraft = it }, label = { Text("个人签名") }, maxLines = 3, modifier = Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(onClick = { profileEditOpen = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    app.socialPlaza.updateProfile(nameDraft, handleDraft, bioDraft)
                    profileEditOpen = false
                    toastMsg = "✓ 名片已更新，碰一碰与广场发帖同步生效"
                }) { Text("保存", color = palette.blue, fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    // Phone-to-Phone Animated NFC + BLE + QR "碰一碰交友" Radar Modal!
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
    var radarNote by remember { mutableStateOf("正在开启 NFC + 近场蓝牙双通道雷达…") }
    var pasteFriendLink by remember { mutableStateOf("") }
    val myBumpUri = remember(state.profile) { app.socialPlaza.buildMyBumpUri() }
    val qrBitmap = remember(myBumpUri) {
        SolQrEngine.renderStyledQrBitmap(content = myBumpUri, sizePx = 460, centerLabel = "SOL")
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
            Text("📡 手机碰一碰交友", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold), color = palette.ink)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Concentric Animated NFC/BLE Radar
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
                        Text("附近感应到的 Sol 好友（点击秒加）：", style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.green)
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
                                    Column {
                                        Text(peer.displayName, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink)
                                        Text("${peer.handle} · 信号 ${peer.rssi} dBm", style = SolType.Micro.copy(fontSize = 11.sp), color = palette.ink3)
                                    }
                                    Text("碰一下加好友 ›", style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = palette.green)
                                }
                            }
                        }
                    }
                }

                // Pure On-Device QR Card for Instant Face-to-Face Scan
                if (qrBitmap != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.White,
                        border = BorderStroke(1.dp, palette.border),
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Sol 碰一碰好友二维码",
                            modifier = Modifier
                                .size(156.dp)
                                .padding(8.dp),
                        )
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
                        Text("复制名片链接", fontSize = 11.5.sp)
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
                        Text("系统分享", fontSize = 11.5.sp)
                    }
                }

                // Paste friend's `solnext://friend?...` URI directly
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = pasteFriendLink,
                        onValueChange = { pasteFriendLink = it },
                        placeholder = { Text("粘贴好友 solnext://friend 链接", fontSize = 11.5.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = pasteFriendLink.trim().startsWith("solnext://friend", ignoreCase = true),
                        onClick = {
                            val added = app.socialPlaza.handleIncomingFriendUri(pasteFriendLink.trim(), via = "link")
                            if (added != null) {
                                pasteFriendLink = ""
                                onDismiss()
                            }
                        },
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text("添加", fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

private fun formatRelativeTimeZh(tsMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3600L -> "${diffSec / 60L}分钟前"
        diffSec < 86400L -> "${diffSec / 3600L}小时前"
        else -> "${diffSec / 86400L}天前"
    }
}
