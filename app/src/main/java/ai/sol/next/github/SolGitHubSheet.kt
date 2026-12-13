/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Native GitHub Hub UI)
 */

package ai.sol.next.github

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private data class ReleaseApkAsset(
    val name: String,
    val downloadUrl: String,
)

private data class ParsedReleaseInfo(
    val repo: String,
    val tag: String,
    val apkAssets: List<ReleaseApkAsset>,
    val otherAssetCount: Int,
    val emptyMessage: String? = null,
)

/**
 * Native GitHub Collaboration & Release APK Installer Sheet inside Sol Next:
 * - Hardware-encrypted GitHub Token connection
 * - Friendly Repositories, Issues & PRs cards with 1-tap Desktop CLI handoff
 * - Built-in Release APK check & 1-tap verified HTTPS installer powered by `app.universalInstaller`
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolGitHubSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onHandoffToDesktopCli: (String) -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val state by app.githubHub.state.collectAsState()
    val scope = rememberCoroutineScope()

    var tokenDraft by remember { mutableStateOf("") }
    var quickReleaseRepoDraft by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    var checkingReleaseRepo by remember { mutableStateOf<String?>(null) }
    var activeRelease by remember { mutableStateOf<ParsedReleaseInfo?>(null) }
    var installingAssetUrl by remember { mutableStateOf<String?>(null) }

    fun showBanner(msg: String, isError: Boolean = false, toast: Boolean = false) {
        feedback = msg
        feedbackIsError = isError
        if (toast) {
            runCatching { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    fun checkLatestRelease(rawRepo: String) {
        val repo = normalizeGitHubRepoSlug(rawRepo)
        if (repo.isBlank()) {
            showBanner("请输入完整的仓库名，例如 owner/repo 或 GitHub 仓库链接", isError = true)
            return
        }
        checkingReleaseRepo = repo
        feedback = null
        scope.launch {
            val raw = runCatching {
                app.githubHub.handleAgentToolCall(
                    op = "latest_release",
                    repo = repo,
                    title = "",
                    body = "",
                    number = null,
                    query = "",
                )
            }.getOrElse { "" }
            val parsed = parseReleaseLookupResult(repo, raw)
            activeRelease = parsed
            checkingReleaseRepo = null
            if (parsed.apkAssets.isNotEmpty()) {
                showBanner(
                    "已找到 $repo ${parsed.tag} 的 ${parsed.apkAssets.size} 个安装包，点一下即可安全安装",
                    isError = false,
                )
            } else {
                showBanner(
                    parsed.emptyMessage ?: "暂未检测到 $repo 的 Android 安装包",
                    isError = false,
                )
            }
        }
    }

    fun installApkAsset(repoName: String, asset: ReleaseApkAsset) {
        if (installingAssetUrl != null) return
        installingAssetUrl = asset.downloadUrl
        showBanner("正在安全下载 ${asset.name}，请稍候…", isError = false, toast = true)
        scope.launch {
            val result = runCatching {
                app.universalInstaller.downloadAndLaunchInstaller(
                    rawUrl = asset.downloadUrl,
                    displayName = asset.name.removeSuffix(".apk").ifBlank { repoName.substringAfter('/') },
                )
            }.getOrElse {
                "下载过程遇到一点小问题，请检查网络后再试一次"
            }
            installingAssetUrl = null
            val friendly = humanizeInstallMessage(result)
            val isErr = friendly.startsWith("安装暂时") || friendly.contains("未能") || friendly.contains("网络")
            showBanner(friendly, isError = isErr, toast = true)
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
                .padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("GitHub 仓库与安装包中心"),
                        style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                    Text(
                        text = if (state.connected) {
                            "已关联 @${state.username} · 随时看仓库、修 Issue、装最新 APK"
                        } else {
                            "连上你的 GitHub 账号，管理仓库、交电脑修代码，也能一键装开源 APK"
                        },
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                    )
                }
                if (state.connected) {
                    TextButton(onClick = {
                        app.githubHub.disconnect()
                        activeRelease = null
                        showBanner("已安全断开 GitHub 关联")
                    }) {
                        Text(ai.sol.next.i18n.SolLabels.show("解绑"), color = palette.red, fontSize = 12.sp)
                    }
                }
            }

            if (!state.connected) {
                // Warm Token Connection Card
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("2 步安全关联你的 GitHub"),
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("在 GitHub 设置 › Developer settings › Personal access tokens 生成密钥（勾选 repo 与 read:user）。密钥由手机硬件加密保存，仅用于与你自己的仓库通信。"),
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink2,
                        )
                        OutlinedTextField(
                            value = tokenDraft,
                            onValueChange = { tokenDraft = it.trim(); feedback = null },
                            label = { Text(ai.sol.next.i18n.SolLabels.show("粘贴访问令牌 (ghp_ / github_pat_)")) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                enabled = !state.loading && tokenDraft.length >= 16,
                                onClick = {
                                    scope.launch {
                                        val res = app.githubHub.connectWithToken(tokenDraft)
                                        res.onSuccess { user ->
                                            tokenDraft = ""
                                            showBanner("✓ 欢迎回来 @$user，仓库列表已同步", isError = false, toast = true)
                                        }.onFailure {
                                            showBanner("验证没有通过，请确认令牌未过期且网络畅通", isError = true)
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (state.loading) "正在验证…" else "立即安全关联")
                            }
                            OutlinedButton(
                                onClick = {
                                    val clipRes = runCatching {
                                        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clipData = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                        clipData?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty().trim()
                                    }
                                    clipRes.onSuccess { clip ->
                                        if (clip.length >= 16) {
                                            tokenDraft = clip
                                            showBanner("已从剪贴板填入，点击「立即安全关联」即可")
                                        } else {
                                            showBanner("剪贴板里还没有检测到有效令牌哦", isError = true)
                                        }
                                    }.onFailure {
                                        showBanner("当前无法读取系统剪贴板，请长按输入框手动粘贴", isError = true)
                                    }
                                },
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("粘贴"), fontSize = 12.5.sp)
                            }
                        }
                    }
                }

                // Even without signing in, let users check any public repo's APK release in 1 tap!
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("免登录 · 检查开源仓库最新安装包"),
                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("输入任意公开仓库名或粘贴链接，自动查找最新版本的 Android 安装包并安全拉起安装。"),
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink2,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = quickReleaseRepoDraft,
                                onValueChange = { quickReleaseRepoDraft = it },
                                placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如 owner/repo 或仓库链接"), fontSize = 12.5.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                enabled = quickReleaseRepoDraft.isNotBlank() && checkingReleaseRepo == null,
                                onClick = { checkLatestRelease(quickReleaseRepoDraft) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                            ) {
                                Text(
                                    text = if (checkingReleaseRepo != null) "检查中…" else "检查安装包",
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            } else {
                // Connected Repositories Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "最近活跃仓库（${state.repos.size}）",
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = palette.ink,
                    )
                    OutlinedButton(
                        enabled = !state.loading,
                        onClick = {
                            scope.launch {
                                app.githubHub.refreshAccountAndReposWithStatus()
                                    .onSuccess { repos ->
                                        showBanner("已同步最新仓库动态（共 ${repos.size} 个）", isError = false)
                                    }
                                    .onFailure { err ->
                                        showBanner(err.message ?: "同步仓库失败，请检查网络连接", isError = true)
                                    }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(if (state.loading) "同步中…" else "刷新仓库", fontSize = 12.sp)
                    }
                }

                if (state.repos.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("还没有读取到仓库记录，点右上角「刷新仓库」试试吧。"),
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                            color = palette.ink2,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                } else {
                    state.repos.take(8).forEach { repo ->
                        val selected = repo.fullName == state.selectedRepo
                        val isCheckingThis = checkingReleaseRepo == repo.fullName
                        Surface(
                            onClick = {
                                scope.launch {
                                    app.githubHub.loadRepoIssuesWithStatus(repo.fullName)
                                        .onFailure { err ->
                                            showBanner(err.message ?: "拉取 ${repo.fullName} 动态失败，请检查网络连接", isError = true)
                                        }
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = if (selected) palette.blueContainer else palette.surface,
                            border = BorderStroke(
                                if (selected) 1.2.dp else 0.75.dp,
                                if (selected) palette.blue else palette.border,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = repo.fullName,
                                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                        color = if (selected) palette.onBlueContainer else palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = if (repo.isPrivate) "私有" else "公开",
                                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                                        color = if (selected) palette.onBlueContainer else palette.ink2,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(if (selected) palette.surface.copy(alpha = 0.55f) else palette.surfaceHigh)
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                                if (repo.description.isNotBlank()) {
                                    Text(
                                        text = repo.description,
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                        color = if (selected) palette.onBlueContainer.copy(alpha = 0.85f) else palette.ink2,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = buildString {
                                            append("★ ${repo.stars}")
                                            if (repo.language.isNotBlank()) append(" · ${repo.language}")
                                            if (repo.openIssues > 0) append(" · ${repo.openIssues} 待办")
                                        },
                                        style = SolType.Micro.copy(fontSize = 11.sp),
                                        color = if (selected) palette.onBlueContainer.copy(alpha = 0.85f) else palette.ink2,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(
                                        enabled = checkingReleaseRepo == null,
                                        onClick = { checkLatestRelease(repo.fullName) },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            text = if (isCheckingThis) "检查中…" else "检查安装包",
                                            fontSize = 11.5.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Release APK Installer Card (shown whenever user checked any repo's latest release)
            activeRelease?.let { rel ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(1.dp, if (rel.apkAssets.isNotEmpty()) palette.green.copy(alpha = 0.45f) else palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "版本安装包 · ${rel.repo}",
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (rel.tag.isNotBlank()) "最新发布版本：${rel.tag} · HTTPS 校验安全安装" else "最新版本检查结果",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink2,
                                )
                            }
                            TextButton(
                                onClick = { activeRelease = null },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("收起"), fontSize = 11.5.sp, color = palette.ink2)
                            }
                        }

                        if (rel.apkAssets.isEmpty()) {
                            Text(
                                text = rel.emptyMessage ?: "这个版本暂未附带可直接安装的 Android APK 文件。",
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = palette.ink2,
                            )
                        } else {
                            rel.apkAssets.forEach { asset ->
                                val isDownloading = installingAssetUrl == asset.downloadUrl
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = palette.greenSoft,
                                    border = BorderStroke(0.75.dp, palette.green.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = asset.name,
                                                style = SolType.BodyStrong.copy(fontSize = 12.5.sp),
                                                color = palette.ink,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = if (isDownloading) "正在校验并下载，完成后将呼出系统安装器…" else "下载后自动校验完整性并拉起系统安装确认",
                                                style = SolType.Micro.copy(fontSize = 11.sp),
                                                color = palette.ink2,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Button(
                                            enabled = installingAssetUrl == null,
                                            onClick = { installApkAsset(rel.repo, asset) },
                                            shape = SolShapes.Pill,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        ) {
                                            if (isDownloading) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(14.dp),
                                                    strokeWidth = 2.dp,
                                                    color = palette.onBlue,
                                                )
                                            } else {
                                                Text(
                                                    text = ai.sol.next.i18n.SolLabels.show("安装此版本 APK"),
                                                    fontSize = 11.5.sp,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Selected Repo Issues & PRs
            if (state.connected && state.selectedRepo.isNotBlank()) {
                val visibleIssues = state.issues.filter {
                    it.repoFullName.isBlank() || it.repoFullName == state.selectedRepo
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${state.selectedRepo} · 待处理动态（${visibleIssues.size}）",
                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = checkingReleaseRepo == null,
                        onClick = { checkLatestRelease(state.selectedRepo) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("查最新 APK"), fontSize = 11.5.sp, color = palette.blue)
                    }
                }
                if (visibleIssues.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (state.loading) {
                                "正在加载 ${state.selectedRepo} 的待处理 Issue 与 PR…"
                            } else {
                                "太棒了，当前仓库没有待处理的 Issue 或 PR。点击上方其他仓库可随时切换查看。"
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink2,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                } else {
                    visibleIssues.take(6).forEach { issue ->
                        val issueRepo = issue.repoFullName.ifBlank { state.selectedRepo }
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
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = if (issue.isPr) "PR" else "Issue",
                                            style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (issue.isPr) palette.green else palette.onBlueContainer,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(if (issue.isPr) palette.greenSoft else palette.blueContainer)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        )
                                        Text(
                                            text = "#${issue.number} · @${issue.author}",
                                            style = SolType.Micro.copy(fontSize = 11.sp),
                                            color = palette.ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = issue.title,
                                        style = SolType.BodyStrong.copy(fontSize = 13.sp),
                                        color = palette.ink,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (issue.bodySnippet.isNotBlank()) {
                                        Text(
                                            text = issue.bodySnippet.replace('\n', ' ').trim(),
                                            style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 15.sp),
                                            color = palette.ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        val taskPrompt = "请针对 GitHub 仓库 $issueRepo 的 #${issue.number}（${issue.title}）进行代码排查与修复并运行测试。详情：${issue.bodySnippet.take(180)}"
                                        onDismiss()
                                        onHandoffToDesktopCli(taskPrompt)
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("交电脑修复"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }

            val rawTip = feedback ?: state.statusMessage.takeIf { it.isNotBlank() }
            if (!rawTip.isNullOrBlank()) {
                val isErr = feedbackIsError || rawTip.contains("失败") || rawTip.contains("未通过")
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isErr) palette.redSoft else palette.greenSoft,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = rawTip,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = if (isErr) palette.red else palette.green,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

private fun normalizeGitHubRepoSlug(raw: String): String {
    val clean = raw.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .removePrefix("www.")
        .removePrefix("github.com/")
        .trim('/')
    val parts = clean.split('/').filter { it.isNotBlank() }
    if (parts.size < 2) return ""
    val owner = parts[0].trim()
    val repo = parts[1].substringBefore('?').substringBefore('#').removeSuffix(".git").trim()
    return if (owner.isNotBlank() && repo.isNotBlank()) "$owner/$repo" else ""
}

private fun parseReleaseLookupResult(repo: String, raw: String): ParsedReleaseInfo {
    val text = raw.trim()
    if (text.isBlank()) {
        return ParsedReleaseInfo(
            repo = repo,
            tag = "",
            apkAssets = emptyList(),
            otherAssetCount = 0,
            emptyMessage = "暂时未能连上仓库信息，请稍后再试一次",
        )
    }
    if (text.startsWith("ERROR:", ignoreCase = true)) {
        return ParsedReleaseInfo(
            repo = repo,
            tag = "",
            apkAssets = emptyList(),
            otherAssetCount = 0,
            emptyMessage = "请输入「作者/仓库名」格式，例如 owner/repo",
        )
    }
    if (text.startsWith("未找到")) {
        return ParsedReleaseInfo(
            repo = repo,
            tag = "",
            apkAssets = emptyList(),
            otherAssetCount = 0,
            emptyMessage = "这个仓库还没有发布正式版本哦",
        )
    }
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val firstLine = lines.firstOrNull().orEmpty()
    val tag = firstLine
        .removePrefix("最新版本：")
        .trim()
        .removePrefix(repo)
        .trim()
    val apks = mutableListOf<ReleaseApkAsset>()
    var otherCount = 0
    lines.drop(1).forEach { ln ->
        val body = ln.removePrefix("•").trim()
        val sep = body.indexOf(" -> ")
        if (sep > 0) {
            val name = body.substring(0, sep).trim()
            val url = body.substring(sep + 4).trim()
            if (url.startsWith("https://", ignoreCase = true)) {
                if (name.endsWith(".apk", ignoreCase = true) || url.substringBefore('?').endsWith(".apk", ignoreCase = true)) {
                    apks += ReleaseApkAsset(name = name, downloadUrl = url)
                } else {
                    otherCount++
                }
            }
        }
    }
    val emptyMsg = when {
        apks.isNotEmpty() -> null
        otherCount > 0 -> "最新版本 ${tag.ifBlank { "" }} 中未包含 Android 安装包（.apk）".trim()
        else -> "最新版本暂未附带可直接安装的安装包"
    }
    return ParsedReleaseInfo(
        repo = repo,
        tag = tag,
        apkAssets = apks,
        otherAssetCount = otherCount,
        emptyMessage = emptyMsg,
    )
}

private fun humanizeInstallMessage(raw: String): String {
    val clean = raw.trim()
    return when {
        clean.startsWith("✓") -> clean
        clean.contains("允许来自此来源") -> clean
        clean.contains("HTTP 404") || clean.contains("HTTP 403") ->
            "安装包地址暂时无法访问，可能已被作者移除或需要登录权限"
        clean.contains("timeout", ignoreCase = true) || clean.contains("Unable to resolve", ignoreCase = true) ->
            "网络连接不太稳定，请稍后再试一次"
        clean.startsWith("安装失败：") ->
            "安装暂时没有完成：${clean.removePrefix("安装失败：").replace(Regex("""\(HTTP \d+\)"""), "").trim()}"
        else -> clean.ifBlank { "已完成下载，请留意系统的安装确认弹窗" }
    }
}
