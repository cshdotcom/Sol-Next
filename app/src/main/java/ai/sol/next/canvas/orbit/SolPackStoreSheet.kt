// Copyright 2026 Codex Go Contributors. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolPackRepository
import ai.sol.next.personal.SolReportExporter
import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private fun formatPackBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return if (mb < 10.0) String.format(Locale.US, "%.1f MB", mb) else String.format(Locale.US, "%.0f MB", mb)
}

@Composable
internal fun SolPackStoreSheet(
    app: SolNextApp,
    palette: OrbitPalette,
    onBack: () -> Unit,
    onUsePrompt: (String) -> Unit = {},
    onReloadHost: () -> Boolean = { false },
    modifier: Modifier = Modifier,
) {
    val automatic by app.packManager.automatic.collectAsState()
    val metered by app.packManager.metered.collectAsState()
    val catalog by app.packManager.catalog.collectAsState()
    val installedMap by app.packManager.installed.collectAsState()
    val transfers by app.packManager.transfers.collectAsState()
    val refreshing by app.packManager.refreshing.collectAsState()
    val lastError by app.packManager.lastError.collectAsState()
    val account by app.auth.account.collectAsState()

    var selectedCategory by rememberSaveable { mutableStateOf("all") }
    var uninstallTarget by remember { mutableStateOf<SolPackRepository.PackSpec?>(null) }
    var activeWebViewer by remember { mutableStateOf<ReplayOwner?>(null) }
    var pendingReloadHint by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        app.packManager.refreshCatalog(force = false)
    }

    BackHandler {
        if (activeWebViewer != null) {
            activeWebViewer = null
        } else {
            onBack()
        }
    }

    val viewer = activeWebViewer
    if (viewer != null) {
        if (account?.uid == viewer.uid && account?.loggedInAtMs == viewer.login) {
            PackWebAppOverlay(app, palette, viewer, onClose = { activeWebViewer = null })
        } else {
            LaunchedEffect(viewer) { activeWebViewer = null }
        }
        return
    }

    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    fun localizePackText(zh: String, en: String): String =
        if (zh.isNotBlank()) ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, zh, en.ifBlank { zh })
        else en
    val reloadingHostText = solTr("正在重载本机服务…", "Reloading local host…")
    val taskRunningText = solTr("当前有任务运行中，任务结束后自动生效", "Task running; activates after reconnect")
    val connectFirstText = solTr("请先登录再查看本机会话", "Sign in to view local sessions")
    val reloadedPluginsText = solTr("已重载最新官方插件市场", "Reloading latest plugins")
    val willActivateLaterText = solTr("将在当前任务完成后自动生效", "Will activate after current task")
    val remotePacks = catalog?.packs.orEmpty()
    val allPacks = remember(remotePacks, installedMap) {
        val list = ArrayList<SolPackRepository.PackSpec>(remotePacks)
        val seen = remotePacks.map { it.id }.toHashSet()
        for (inst in installedMap.values) {
            if (inst.id !in seen) {
                list.add(
                    SolPackRepository.PackSpec(
                        id = inst.id,
                        name = inst.id,
                        nameZh = inst.id,
                        summary = "Installed locally (offline).",
                        summaryZh = "已安装（离线可见）。",
                        category = inst.kind,
                        kind = inst.kind,
                        version = inst.version,
                        sizeBytes = inst.sizeBytes,
                        sha256 = inst.sha256,
                        minVersionCode = 1,
                        urls = emptyList(),
                        entrypoint = inst.entrypoint,
                        binCommand = inst.binCommand,
                        binRuntime = inst.binRuntime,
                        webMountPath = inst.webMountPath,
                        restartRequired = inst.restartRequired,
                    ),
                )
            }
        }
        list
    }
    val filteredPacks = remember(allPacks, selectedCategory) {
        when (selectedCategory) {
            "plugins" -> allPacks.filter { it.kind == SolPackRepository.KIND_MARKETPLACE || it.category == "plugins" }
            "cli" -> allPacks.filter { it.kind == SolPackRepository.KIND_CLI_TOOL }
            "web" -> allPacks.filter { it.kind == SolPackRepository.KIND_WEB_APP }
            else -> allPacks
        }
    }
    val totalInstalledBytes = installedMap.values.sumOf { it.sizeBytes }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = palette.surface,
                border = BorderStroke(1.dp, palette.border),
                modifier = Modifier
                    .size(38.dp)
                    .clickable { onBack() },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("←", color = palette.ink, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = solTr("扩展与工具包", "Extension Packs"),
                    color = palette.ink,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (installedMap.isEmpty()) {
                        solTr("尚未安装扩展包", "No packs installed")
                    } else {
                        solTr(
                            "已安装 %d 个 · 占用 %s",
                            "%d installed · %s",
                        )
                            .replace("%d", installedMap.size.toString())
                            .replace("%s", formatPackBytes(totalInstalledBytes))
                    },
                    color = palette.ink2,
                    fontSize = 12.sp,
                )
            }
            OutlinedButton(
                onClick = { app.packManager.refreshCatalog(force = true) },
                enabled = !refreshing,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, palette.border),
            ) {
                if (refreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = palette.blue,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(solTr("刷新", "Refresh"), color = palette.ink, fontSize = 13.sp)
            }
        }

        // Category Filter Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val tabs = listOf(
                "all" to solTr("全部", "All"),
                "plugins" to solTr("插件市场", "Plugins"),
                "cli" to solTr("CLI 工具", "CLI Tools"),
                "web" to solTr("网页组件", "Web Apps"),
            )
            for ((key, label) in tabs) {
                val active = selectedCategory == key
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (active) palette.blueContainer else palette.surface,
                    border = BorderStroke(1.dp, if (active) palette.blue else palette.border),
                    modifier = Modifier.clickable { selectedCategory = key },
                ) {
                    Text(
                        text = label,
                        color = if (active) palette.onBlueContainer else palette.ink2,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Security & Persistence info card
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.surface,
                border = BorderStroke(1.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = solTr("空闲时自动更新扩展包", "Update packs when idle"),
                            modifier = Modifier.weight(1f),
                            color = palette.ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Switch(checked = automatic, onCheckedChange = app.packManager::setAutomatic)
                    }
                    if (automatic) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = solTr("允许使用计费网络（含移动数据）", "Allow metered networks and cellular data"),
                                modifier = Modifier.weight(1f),
                                color = palette.ink,
                                fontSize = 13.sp,
                            )
                            Switch(checked = metered, onCheckedChange = app.packManager::setMetered)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = solTr(
                            "开启后，登录并空闲时自动下载插件市场、回放器和已安装扩展的更新。CLI 工具需先手动安装。取消或卸载后，手动安装可恢复自动更新。",
                            "When enabled, the marketplace, replay viewer and installed packs update while signed in and idle. Install CLI tools manually first. Canceling or removing a pack pauses its updates until you install it again.",
                        ),
                        color = palette.ink2,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                }
            }

            if (pendingReloadHint) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.amberSoft,
                    border = BorderStroke(1.dp, palette.amber),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = solTr(
                                "官方插件市场已热更新，重载本机服务后立即生效。",
                                "Official plugins marketplace updated. Reload local host to activate.",
                            ),
                            color = palette.ink,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val ok = onReloadHost()
                                pendingReloadHint = false
                                Toast.makeText(
                                    app,
                                    if (ok) reloadingHostText else taskRunningText,
                                    Toast.LENGTH_SHORT,
                                ).show()
                                if (ok) onBack()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(solTr("立即重载", "Reload"), fontSize = 12.sp)
                        }
                    }
                }
            }

            if (!lastError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.redSoft,
                    border = BorderStroke(1.dp, palette.red),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = lastError.orEmpty(),
                        color = palette.ink,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (filteredPacks.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.surface,
                    border = BorderStroke(1.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (refreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), color = palette.blue)
                            Spacer(Modifier.height(10.dp))
                            Text(solTr("正在拉取官方扩展清单…", "Loading extension catalog…"), color = palette.ink2, fontSize = 13.sp)
                        } else {
                            Text(solTr("暂无可显示的扩展包", "No packs available"), color = palette.ink2, fontSize = 14.sp)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { app.packManager.refreshCatalog(force = true) }) {
                                Text(solTr("重新加载清单", "Retry catalog"), color = palette.blue)
                            }
                        }
                    }
                }
            }

            for (spec in filteredPacks) {
                val installed = installedMap[spec.id]
                val transfer = transfers[spec.id]
                val isBusy = transfer != null && transfer.phase in setOf(
                    SolPackRepository.Phase.DOWNLOADING,
                    SolPackRepository.Phase.VERIFYING,
                    SolPackRepository.Phase.EXTRACTING,
                )
                val hasUpdate = installed != null && installed.sha256 != spec.sha256 && spec.urls.isNotEmpty()

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.surface,
                    border = BorderStroke(1.dp, if (installed != null) palette.blue.copy(alpha = 0.35f) else palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = localizePackText(spec.nameZh, spec.name),
                                    color = palette.ink,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.height(3.dp))
                                val meta = buildString {
                                    append("v${spec.version}")
                                    append(" · ")
                                    append(formatPackBytes(spec.sizeBytes))
                                    when {
                                        !spec.binCommand.isNullOrBlank() -> append(" · CLI `${spec.binCommand}`")
                                        !spec.webMountPath.isNullOrBlank() -> append(" · Web `${spec.webMountPath}`")
                                        spec.kind == SolPackRepository.KIND_MARKETPLACE -> append(solTr(" · 官方插件热更", " · Hot Marketplace"))
                                    }
                                }
                                Text(text = meta, color = palette.ink3, fontSize = 12.sp)
                            }
                            Spacer(Modifier.width(8.dp))
                            val (badgeText, badgeBg, badgeFg) = when {
                                hasUpdate -> Triple(solTr("可热更新", "Update"), palette.amberSoft, palette.amber)
                                installed != null -> Triple(solTr("已安装", "Installed"), palette.greenSoft, palette.green)
                                else -> Triple(solTr("未安装", "Available"), palette.surfaceHigh, palette.ink2)
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = badgeBg,
                            ) {
                                Text(
                                    text = badgeText,
                                    color = badgeFg,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = localizePackText(spec.summaryZh, spec.summary),
                            color = palette.ink2,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )

                        if (isBusy && transfer != null) {
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = {
                                    if (transfer.phase == SolPackRepository.Phase.DOWNLOADING) transfer.progress else 1f
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = palette.blue,
                                trackColor = palette.surfaceHigh,
                            )
                            Spacer(Modifier.height(6.dp))
                            val phaseText = when (transfer.phase) {
                                SolPackRepository.Phase.DOWNLOADING -> {
                                    val speed = if (transfer.speedBytesPerSec > 0L) {
                                        " · ${formatPackBytes(transfer.speedBytesPerSec)}/s"
                                    } else ""
                                    val host = transfer.activeHost.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
                                    solTr(
                                        "下载中 %1\$s / %2\$s",
                                        "Downloading %1\$s / %2\$s",
                                    )
                                        .replace("%1\$s", formatPackBytes(transfer.downloadedBytes))
                                        .replace("%2\$s", formatPackBytes(transfer.totalBytes)) + speed + host
                                }
                                SolPackRepository.Phase.VERIFYING -> solTr("正在校验 SHA-256 完整性…", "Verifying SHA-256…")
                                SolPackRepository.Phase.EXTRACTING -> solTr("正在原子解压并激活…", "Extracting & activating…")
                                else -> ""
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(phaseText, color = palette.ink2, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = { app.packManager.cancel(spec.id) }) {
                                    Text(solTr("取消", "Cancel"), color = palette.red, fontSize = 12.sp)
                                }
                            }
                        } else if (transfer?.phase == SolPackRepository.Phase.ERROR && !transfer.errorMessage.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = transfer.errorMessage.orEmpty(),
                                color = palette.red,
                                fontSize = 12.sp,
                            )
                        }

                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (installed == null || hasUpdate) {
                                Button(
                                    onClick = {
                                        app.packManager.install(spec) { res ->
                                            res.onSuccess {
                                                if (spec.restartRequired) pendingReloadHint = true
                                            }
                                        }
                                    },
                                    enabled = !isBusy && spec.urls.isNotEmpty(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (hasUpdate) palette.amber else palette.blue,
                                        contentColor = Color.White,
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = when {
                                            isBusy -> solTr("处理中…", "Installing…")
                                            hasUpdate -> solTr("更新 (%s)", "Update (%s)").replace("%s", formatPackBytes(spec.sizeBytes))
                                            else -> solTr("一键下载 (%s)", "Install (%s)").replace("%s", formatPackBytes(spec.sizeBytes))
                                        },
                                        fontSize = 13.sp,
                                    )
                                }
                            } else {
                                // Installed and up-to-date primary action
                                val primaryAction: Pair<String, () -> Unit>? = when {
                                    installed.id == SolPackRepository.PACK_ID_EUPHONY &&
                                        installed.webMountPath == "/euphony/" -> {
                                        solTr("打开回放器", "Open Viewer") to {
                                            val owner = app.auth.account.value
                                            if (owner != null && owner.uid.isNotBlank()) {
                                                activeWebViewer = ReplayOwner(
                                                    localizePackText(spec.nameZh, spec.name), owner.uid, owner.loggedInAtMs,
                                                )
                                            } else {
                                                Toast.makeText(app, connectFirstText, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                    spec.restartRequired -> {
                                        solTr("重载插件市场", "Reload Plugins") to {
                                            val ok = onReloadHost()
                                            Toast.makeText(
                                                app,
                                                if (ok) reloadedPluginsText else willActivateLaterText,
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            if (ok) onBack()
                                        }
                                    }
                                    !spec.binCommand.isNullOrBlank() -> {
                                        val prompt = when {
                                            !spec.samplePromptZh.isNullOrBlank() || !spec.samplePromptEn.isNullOrBlank() ->
                                                localizePackText(
                                                    spec.samplePromptZh.orEmpty(),
                                                    spec.samplePromptEn.orEmpty(),
                                                )
                                            else -> solTr(
                                                "请使用已安装的 `%s` 工具帮我检查当前工作区并展示用法。",
                                                "Use the installed `%s` CLI tool on the current workspace.",
                                            ).replace("%s", spec.binCommand)
                                        }
                                        solTr("在对话中试用", "Try in Chat") to {
                                            onUsePrompt(prompt)
                                            onBack()
                                        }
                                    }
                                    else -> null
                                }
                                if (primaryAction != null) {
                                    Button(
                                        onClick = primaryAction.second,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.blue,
                                            contentColor = palette.onBlue,
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(primaryAction.first, fontSize = 13.sp)
                                    }
                                }
                            }

                            if (installed != null && !isBusy) {
                                OutlinedButton(
                                    onClick = { uninstallTarget = spec },
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, palette.border),
                                ) {
                                    Text(solTr("卸载", "Remove"), color = palette.red, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    val confirmUninstall = uninstallTarget
    if (confirmUninstall != null) {
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text(solTr("卸载扩展包？", "Remove pack?")) },
            text = {
                Text(
                    solTr(
                        "将删除「%1\$s」并释放 %2\$s 空间，后续可随时重新下载。",
                        "Remove %1\$s and free %2\$s. You can re-install anytime.",
                    )
                        .replace("%1\$s", localizePackText(confirmUninstall.nameZh, confirmUninstall.name))
                        .replace("%2\$s", formatPackBytes(confirmUninstall.sizeBytes)),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = confirmUninstall.id
                        val needsReload = confirmUninstall.restartRequired
                        uninstallTarget = null
                        app.packManager.uninstall(id) {
                            if (needsReload) pendingReloadHint = true
                        }
                    },
                ) {
                    Text(solTr("确认卸载", "Remove"), color = palette.red)
                }
            },
            dismissButton = {
                TextButton(onClick = { uninstallTarget = null }) {
                    Text(solTr("取消", "Cancel"))
                }
            },
        )
    }
}

private data class ReplayOwner(val title: String, val uid: String, val login: Long)

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PackWebAppOverlay(
    app: SolNextApp,
    palette: OrbitPalette,
    owner: ReplayOwner,
    onClose: () -> Unit,
) {
    val exportFailedText = solTr("导出失败或内容超过 8 MiB", "Export failed or exceeds 8 MiB")
    val failedText = solTr("无法打开本机回放器", "Local replay unavailable")
    val scope = rememberCoroutineScope()
    var replay by remember(owner) { mutableStateOf<LocalPackReplay?>(null) }
    var selected by remember(owner) { mutableStateOf<String?>(null) }
    var confirmation by remember(owner) { mutableStateOf<String?>(null) }
    var exporting by remember(owner) { mutableStateOf(false) }

    LaunchedEffect(owner) {
        try {
            replay = withContext(Dispatchers.IO) {
                val assets = checkNotNull(app.packManager.activeWebMountDir("/euphony/"))
                val home = SolEmbeddedAgentRuntime.webHome(app.noBackupFilesDir, owner.uid)
                LocalPackReplay(assets, File(home, ".codex/sessions")) {
                    val current = app.auth.account.value
                    current?.uid == owner.uid && current.loggedInAtMs == owner.login
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Toast.makeText(app, failedText, Toast.LENGTH_SHORT).show()
            onClose()
        }
    }
    val local = replay
    DisposableEffect(local) { onDispose { local?.close() } }
    val pending = confirmation
    if (local != null && pending != null) {
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(solTr("导出本机会话？", "Export local session?")) },
            text = {
                Text(
                    solTr(
                        "将把「%s」的完整记录保存到下载目录。内容可能包含私人信息、工具输入和输出。",
                        "Save the full record of %s in Downloads? It may include private messages, tool inputs and outputs.",
                    ).replace("%s", pending.substringAfterLast('/')),
                )
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(solTr("取消", "Cancel")) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    if (!exporting && local.active()) {
                        exporting = true
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    val html = local.exportHtml(pending)
                                    check(local.active())
                                    SolReportExporter.exportToDownloads(
                                        context = app,
                                        fileName = "codex-session-${System.currentTimeMillis()}.html",
                                        mimeType = "text/html",
                                        content = html,
                                    )
                                }
                                if (local.active()) {
                                    val message = if (result.ok && result.uri != null) result.displayPath else exportFailedText
                                    Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                Toast.makeText(app, exportFailedText, Toast.LENGTH_SHORT).show()
                            } finally {
                                exporting = false
                            }
                        }
                    }
                }) { Text(solTr("确认导出", "Export")) }
            },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = palette.surface,
                border = BorderStroke(1.dp, palette.border),
                modifier = Modifier
                    .size(36.dp)
                    .clickable { onClose() },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("←", color = palette.ink, fontSize = 18.sp)
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = owner.title,
                color = palette.ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                enabled = selected != null && !exporting,
                onClick = { confirmation = selected },
            ) { Text(solTr("导出 HTML", "Export HTML"), color = if (selected == null) palette.ink2 else palette.blue) }
        }
        if (local == null) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
            return@Column
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.setGeolocationEnabled(false)
                    settings.setSupportMultipleWindows(false)
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    setDownloadListener { _, _, _, _, _ -> }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                            val token = request.requestHeaders.entries.firstOrNull {
                                it.key.equals("x-sol-session", ignoreCase = true)
                            }?.value
                            val response = local.request(request.url.toString(), request.method, token, request.isForMainFrame)
                                ?: return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                                    LocalPackReplay.headers, ByteArray(0).inputStream())
                            response.session?.let { rel ->
                                view.post { if (local.active()) selected = rel }
                            }
                            val encoding = if (response.mime.startsWith("text/") ||
                                response.mime.startsWith("application/")) "UTF-8" else null
                            return WebResourceResponse(response.mime, encoding, 200, "OK",
                                LocalPackReplay.headers, response.bytes.inputStream())
                        }
                    }
                    loadUrl(local.entryUrl)
                }
            },
            onRelease = { web ->
                local.close()
                web.stopLoading()
                web.destroy()
            },
        )
    }
}
