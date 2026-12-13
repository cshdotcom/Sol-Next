/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VisionOS Liquid-Glass Settings Sheet for Sol Next's Built-In **GKD 智能跳过广告引擎**.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitGkdAdSkipSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val cfg by app.gkdAdSkip.state.collectAsState()
    val a11yConnected by SolOsAccessibilityService.connected.collectAsState()

    var subInput by remember(cfg.subscriptionUrl) { mutableStateOf(cfg.subscriptionUrl) }
    var excludeInput by remember { mutableStateOf(cfg.excludedPackages.sorted().joinToString(", ")) }
    var importing by remember { mutableStateOf(false) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var feedbackMsg by remember { mutableStateOf("") }
    var feedbackOk by remember { mutableStateOf(true) }
    var coverage by remember { mutableStateOf(0 to 0) }

    LaunchedEffect(cfg.customRules.size) {
        coverage = withContext(Dispatchers.IO) {
            app.gkdAdSkip.countInstalledAppCoverage()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("orbit-gkd-adskip-sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("GKD 智能跳过广告"),
                        style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("毫秒级无障碍跳过 · 零输入法打扰 · 兼容完整 GKD 规则订阅与自动更新"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                Switch(
                    checked = cfg.enabled,
                    onCheckedChange = { app.gkdAdSkip.setEnabled(it) },
                )
            }

            // Live Accessibility Service Runtime Status Banner
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (a11yConnected) palette.greenSoft else palette.amberSoft,
                border = BorderStroke(
                    0.8.dp,
                    if (a11yConnected) palette.green.copy(alpha = 0.35f) else palette.amber.copy(alpha = 0.45f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-gkd-a11y-status"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (a11yConnected) {
                                if (cfg.enabled) "✓ 跳过引擎运行中" else "无障碍已开启（总开关已暂停）"
                            } else {
                                "⚠ 请先开启无障碍服务，GKD 规则才会生效"
                            },
                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                            color = if (a11yConnected) palette.green else palette.amber,
                        )
                        Text(
                            text = if (a11yConnected) {
                                if (cfg.customRules.isNotEmpty() && coverage.second > 0) {
                                    "已匹配本机 ${coverage.second} 个应用（${coverage.first} 条规则生效中）"
                                } else {
                                    "打开任意应用时将自动匹配开屏与弹窗跳过规则"
                                }
                            } else {
                                "导入规则后必须在系统「无障碍」中开启 Sol Next 服务才能自动点击跳过"
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.ink2,
                        )
                    }
                    if (!a11yConnected) {
                        Button(
                            onClick = {
                                runCatching {
                                    app.startActivity(
                                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("去开启"), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Live Stats Banner
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.7.dp, palette.border),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(ai.sol.next.i18n.SolLabels.show("今日已跳过"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                        Text(
                            text = "${cfg.todaySkipCount} 次",
                            style = SolType.Title.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                            color = palette.blue,
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.7.dp, palette.border),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(ai.sol.next.i18n.SolLabels.show("累计跳过 / 规则数"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                        Text(
                            text = "${cfg.totalSkipCount} 次 · ${cfg.customRules.size + 45}+ 条",
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = palette.green,
                        )
                    }
                }
            }

            // Category Toggles
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.7.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GkdToggleRow(
                        palette = palette,
                        title = "规则订阅自动更新",
                        subtitle = "定时自动检测已导入的订阅链接并静默更新，始终保持最新跳过规则",
                        checked = cfg.autoUpdateEnabled,
                        onCheckedChange = { app.gkdAdSkip.setAutoUpdateEnabled(it) },
                    )
                    GkdToggleRow(
                        palette = palette,
                        title = "开屏广告毫秒级跳过",
                        subtitle = "仅在进入应用前 6.5 秒内触发，精准避开正文误触",
                        checked = cfg.splashAdEnabled,
                        onCheckedChange = { app.gkdAdSkip.setSplashAdEnabled(it) },
                    )
                    GkdToggleRow(
                        palette = palette,
                        title = "青少年模式弹窗自动关闭",
                        subtitle = "自动点掉各 App 首次启动的青少年/未成年人提示",
                        checked = cfg.teenModeEnabled,
                        onCheckedChange = { app.gkdAdSkip.setTeenModeEnabled(it) },
                    )
                    GkdToggleRow(
                        palette = palette,
                        title = "版本更新 / 好评弹窗自动跳过",
                        subtitle = "遇到「发现新版本」「以后再说」「暂不升级」自动收起",
                        checked = cfg.updateDialogEnabled,
                        onCheckedChange = { app.gkdAdSkip.setUpdateDialogEnabled(it) },
                    )
                    GkdToggleRow(
                        palette = palette,
                        title = "跳过时轻量提示",
                        subtitle = "成功跳过广告时在底部短暂提示已跳过规则名",
                        checked = cfg.showToastOnSkip,
                        onCheckedChange = { app.gkdAdSkip.setShowToastOnSkip(it) },
                    )
                }
            }

            // Standard GKD Subscription Import + Auto-Update Status
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.7.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("GKD 规则订阅（支持自动更新）"),
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                    )
                    if (cfg.customRules.isNotEmpty()) {
                        val verStr = if (cfg.subscriptionVersion > 0) " v${cfg.subscriptionVersion}" else ""
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = palette.greenSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "✓ 已加载「${cfg.subscriptionName.ifBlank { "自定义订阅" }}」$verStr 共 ${cfg.customRules.size} 条规则",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.green,
                                )
                                val statusLine = buildString {
                                    if (cfg.lastUpdateStatus.isNotBlank()) append(cfg.lastUpdateStatus)
                                    if (cfg.subscriptionUrl.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(if (cfg.autoUpdateEnabled) "自动更新已开启" else "自动更新已关闭")
                                    }
                                }
                                if (statusLine.isNotBlank()) {
                                    Text(
                                        text = statusLine,
                                        style = SolType.Micro.copy(fontSize = 11.sp),
                                        color = palette.ink2,
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = subInput,
                        onValueChange = { subInput = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("粘贴 GKD 订阅链接或规则正文"), fontSize = 12.sp) },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (importing || checkingUpdate) return@Button
                                importing = true
                                feedbackMsg = "正在拉取并解析 GKD 规则…"
                                feedbackOk = true
                                scope.launch {
                                    val (ok, msg) = app.gkdAdSkip.importSubscription(subInput)
                                    feedbackOk = ok
                                    feedbackMsg = msg
                                    importing = false
                                }
                            },
                            enabled = !importing && !checkingUpdate,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (importing) "解析中…" else "导入 / 同步订阅", fontSize = 13.sp)
                        }
                        if (cfg.subscriptionUrl.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    if (importing || checkingUpdate) return@OutlinedButton
                                    checkingUpdate = true
                                    feedbackMsg = "正在检查订阅最新版本…"
                                    feedbackOk = true
                                    scope.launch {
                                        val (ok, msg) = app.gkdAdSkip.checkAndAutoUpdate(force = true)
                                        feedbackOk = ok
                                        feedbackMsg = msg
                                        checkingUpdate = false
                                    }
                                },
                                enabled = !importing && !checkingUpdate,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.8.dp, palette.border),
                            ) {
                                Text(if (checkingUpdate) "更新中…" else "检查更新", fontSize = 13.sp, color = palette.blue)
                            }
                        }
                        if (cfg.customRules.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    app.gkdAdSkip.clearCustomSubscription()
                                    subInput = ""
                                    feedbackOk = true
                                    feedbackMsg = "已清空外部订阅（内置规则继续生效）"
                                },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.8.dp, palette.border),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("清空"), fontSize = 13.sp, color = palette.ink2)
                            }
                        }
                    }
                }
            }

            // Whitelist / Exclusions (local draft state — never mutate/re-sort on every keystroke!)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.7.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val saveExcludeDraft: () -> Unit = {
                    app.gkdAdSkip.setExcludedPackagesFromText(excludeInput)
                    val savedCount = app.gkdAdSkip.state.value.excludedPackages.size
                    excludeInput = app.gkdAdSkip.state.value.excludedPackages.sorted().joinToString(", ")
                    feedbackOk = true
                    feedbackMsg = if (savedCount == 0) {
                        "✓ 已清空白名单"
                    } else {
                        "✓ 已保存白名单（$savedCount 个应用不跳过广告）"
                    }
                }
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("应用白名单（不执行跳广告的包名，逗号分隔）"),
                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                        color = palette.ink,
                    )
                    OutlinedTextField(
                        value = excludeInput,
                        onValueChange = { excludeInput = it },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如 com.tencent.mm, com.eg.android.AlipayGphone"), fontSize = 12.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { saveExcludeDraft() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已生效：${cfg.excludedPackages.size} 个应用",
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.ink3,
                        )
                        OutlinedButton(
                            onClick = saveExcludeDraft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.8.dp, palette.border),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("保存白名单"), fontSize = 12.5.sp, color = palette.blue, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            if (feedbackMsg.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (feedbackOk) palette.greenSoft else Color(0x18EF4444),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = feedbackMsg,
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = if (feedbackOk) palette.green else Color(0xFFDC2626),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            // Recent Skip Logs
            if (cfg.recentLogs.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.7.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("最近跳过记录"),
                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                            color = palette.ink,
                        )
                        cfg.recentLogs.take(8).forEach { entry ->
                            Text(
                                text = "[${entry.timestampLabel}] ${entry.pkg.substringAfterLast('.')} · ${entry.ruleName}（${entry.matchedLabel}）",
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink2,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GkdToggleRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink)
            Text(subtitle, style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
