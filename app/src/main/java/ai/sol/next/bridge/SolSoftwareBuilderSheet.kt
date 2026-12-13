/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.hyper.SolBuilderModelSelector
import ai.sol.next.ui.theme.SolType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Dedicated Software-Builder & Full-Permission Chat Workbench Model Configuration Sheet.
 *
 * Lets the user pin any configured model for software building & engineering inside Normal Chat,
 * or leave on Auto (which forcibly picks the #1 strongest model in their configured list at maximum
 * reasoning depth), and shows live connected Image & Video generation models!
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolSoftwareBuilderSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onOpenMediaGenConfig: () -> Unit,
    onRequestAddCustomModel: () -> Unit,
) {
    val palette = rememberOrbitPalette(isDark)
    val selectedProfileId by app.settings.softwareBuilderProfileId.collectAsState()
    val selectedEffort by app.settings.softwareBuilderEffort.collectAsState()
    val autoConsentAgreed by app.settings.softwareBuilderAutoConsent.collectAsState()
    val customProfiles by app.settings.customModelProfiles.collectAsState()
    val ccState by app.ccSwitch.state.collectAsState()

    val candidates = remember(customProfiles, ccState) {
        app.workbenchRuntime.collectBuilderCandidates()
            .sortedByDescending { SolBuilderModelSelector.scoreModelCapability(it.modelId, it.displayName) }
    }
    val resolvedRoute = remember(selectedProfileId, selectedEffort, candidates) {
        SolBuilderModelSelector.selectForSoftwareBuilder(
            configuredBuilderProfileId = selectedProfileId,
            configuredBuilderEffort = selectedEffort,
            candidates = candidates,
        )
    }
    val mediaStatus = remember(ccState) {
        app.workbenchRuntime.formatConnectedMediaModelsStatus()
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("做软件专用模型与全权限工作台"),
                style = SolType.LargeTitle.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                color = palette.ink,
            )
            Text(
                text = ai.sol.next.i18n.SolLabels.show("在普通对话中开发软件、写网页/脚本、调用全权限终端与生图生视频时优先使用此处模型。若未单独配置，将自动强制使用你模型列表中的最强模型与最高推理深度。"),
                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = palette.ink2,
            )

            // Live Effective Status Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.surface,
                border = BorderStroke(1.dp, palette.blue.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (resolvedRoute == null) {
                            "尚未添加可用模型 · 请先添加自定义模型"
                        } else if (resolvedRoute.autoStrongestFallback) {
                            "⚡ 当前生效：自动最强模型「${resolvedRoute.label}」· 最高推理深度"
                        } else {
                            "✓ 当前指定：「${resolvedRoute.label}」· 推理深度 ${resolvedRoute.effort.uppercase()}"
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (resolvedRoute != null) palette.blue else palette.amber,
                    )
                    Text(
                        text = "多模态素材引擎：$mediaStatus",
                        fontSize = 12.sp,
                        color = palette.ink2,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                onDismiss()
                                onOpenMediaGenConfig()
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("配置生图/生视频"), fontSize = 12.5.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                onDismiss()
                                onRequestAddCustomModel()
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("添加更多模型"), fontSize = 12.5.sp)
                        }
                    }
                }
            }

            // Option 0: Auto Strongest Model + Maximum Effort (Default)
            val isAuto = selectedProfileId.isBlank()
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isAuto) palette.blueContainer.copy(alpha = 0.55f) else palette.surface,
                border = BorderStroke(if (isAuto) 1.3.dp else 0.8.dp, if (isAuto) palette.blue else palette.border),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        app.settings.setSoftwareBuilderModel("", "max")
                        app.settings.setSoftwareBuilderAutoConsent(true)
                        app.workbenchRuntime.syncFullPermissionRuntimeConfig(app.workbenchRuntime.resolveActiveBuilderRoute())
                    },
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "自动选择最强模型 + 最高推理深度${if (isAuto && autoConsentAgreed) "（已同意启用 ✓）" else "（推荐）"}",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.ink,
                    )
                    Text(
                        text = candidates.firstOrNull()?.let { top ->
                            "当前模型列表中自动胜出：${top.displayName} (${top.modelId}) · 若未指定模型也未同意默认，将无法做软件"
                        } ?: "添加任意模型后自动挑选其中最强者并开启最高推理深度",
                        fontSize = 12.sp,
                        color = palette.ink3,
                    )
                }
            }

            // Explicit model choices from user's configured list
            if (candidates.isNotEmpty()) {
                Text(ai.sol.next.i18n.SolLabels.show("或指定专属做软件模型（按能力排序）"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.ink2)
                candidates.forEach { c ->
                    val chosen = selectedProfileId == c.profileId
                    val score = SolBuilderModelSelector.scoreModelCapability(c.modelId, c.displayName)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (chosen) palette.blueContainer.copy(alpha = 0.55f) else palette.surface,
                        border = BorderStroke(if (chosen) 1.3.dp else 0.8.dp, if (chosen) palette.blue else palette.border),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                app.settings.setSoftwareBuilderModel(c.profileId, selectedEffort.ifBlank { "max" })
                                app.workbenchRuntime.syncFullPermissionRuntimeConfig(app.workbenchRuntime.resolveActiveBuilderRoute())
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = c.displayName,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${c.modelId} · 工程评分 $score",
                                    fontSize = 12.sp,
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = if (chosen) "已选 ✓" else "选择",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (chosen) palette.blue else palette.ink3,
                            )
                        }
                    }
                }
            }

            // Reasoning depth selector (only editable when explicit model selected; Auto always forces max!)
            if (!isAuto) {
                Text(ai.sol.next.i18n.SolLabels.show("推理深度"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.ink2)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("max" to "最高", "high" to "深度", "medium" to "均衡").forEach { (id, label) ->
                        FilterChip(
                            selected = selectedEffort == id,
                            onClick = {
                                app.settings.setSoftwareBuilderModel(selectedProfileId, id)
                                app.workbenchRuntime.syncFullPermissionRuntimeConfig(app.workbenchRuntime.resolveActiveBuilderRoute())
                            },
                            label = { Text(label, fontSize = 12.5.sp) },
                        )
                    }
                }
            }

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("完成"), fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
