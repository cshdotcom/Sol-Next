/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.i18n.SolI18n
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolOtaManager
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class OtaVisualStage(val stepIndex: Int, val label: String) {
    READY_TO_DOWNLOAD(0, "版本就绪"),
    DOWNLOADING(1, "高速下载"),
    VERIFYING(2, "签名校验"),
    READY_TO_INSTALL(3, "一键安装"),
}

internal data class OtaScrollThumb(val top: Float, val height: Float)

internal fun otaScrollThumb(
    viewport: Float, inset: Float, minHeight: Float, value: Int, maxValue: Int,
): OtaScrollThumb? {
    // ScrollState reports Int.MAX_VALUE until the first measurement.
    if (maxValue <= 0 || maxValue == Int.MAX_VALUE || viewport <= inset * 2) return null
    val track = viewport - inset * 2
    val height = (track * viewport / (viewport + maxValue)).coerceAtLeast(minHeight).coerceAtMost(track)
    val progress = value.coerceIn(0, maxValue).toFloat() / maxValue
    return OtaScrollThumb(inset + (track - height) * progress, height)
}

internal sealed interface OtaChangelogEntry {
    data class Section(val title: String) : OtaChangelogEntry
    data class Bullet(val lead: String, val body: String) : OtaChangelogEntry
    data class Paragraph(val text: String) : OtaChangelogEntry
    data class Checksum(val text: String) : OtaChangelogEntry
}

internal fun computeOtaVisualStage(
    downloading: Boolean,
    progressPct: Int,
    apkReady: Boolean,
    statusText: String?,
): OtaVisualStage = when {
    apkReady -> OtaVisualStage.READY_TO_INSTALL
    downloading && (progressPct >= 99 || statusText?.contains("校验") == true) -> OtaVisualStage.VERIFYING
    downloading -> OtaVisualStage.DOWNLOADING
    else -> OtaVisualStage.READY_TO_DOWNLOAD
}

internal fun otaSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.2f GiB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.2f MiB", bytes / 1048576.0)
    bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KiB", bytes / 1024.0)
    else -> "${bytes.coerceAtLeast(0)} B"
}

internal fun formatOtaEta(downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long): String {
    if (speedBytesPerSec <= 0L || totalBytes <= downloadedBytes) return ""
    val remSec = ((totalBytes - downloadedBytes) / speedBytesPerSec).coerceAtLeast(1L)
    return when {
        remSec < 60L -> "预计剩余 ${remSec} 秒"
        remSec < 3_600L -> "预计剩余 ${remSec / 60} 分 ${remSec % 60} 秒"
        else -> "预计剩余 ${remSec / 3_600} 小时+"
    }
}

/**
 * Parses Markdown release notes into clean structured entries so long changelogs render with
 * clear hierarchy, bold lead-ins, and zero raw `###` / `**` noise inside the scrollable OTA sheet.
 */
internal fun parseOtaChangelog(rawNotes: String): List<OtaChangelogEntry> {
    if (rawNotes.isBlank()) return emptyList()
    val out = ArrayList<OtaChangelogEntry>()
    val shaLineRegex = Regex("""[a-fA-F0-9]{48,}""")
    for (rawLine in rawNotes.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line == "---" || line == "***") continue
        if (line.startsWith("#")) {
            val heading = line.trimStart('#').trim().replace("**", "")
            if (heading.isNotEmpty() && !heading.startsWith("Sol Next v", ignoreCase = true)) {
                out += OtaChangelogEntry.Section(heading)
            }
            continue
        }
        if (shaLineRegex.containsMatchIn(line)) {
            out += OtaChangelogEntry.Checksum(line.removePrefix("-").removePrefix("*").trim().replace("`", ""))
            continue
        }
        val bulletMatch = Regex("""^(?:[-*•]|\d+[.)、])\s*(.+)$""").matchEntire(line)
        if (bulletMatch != null) {
            val content = bulletMatch.groupValues[1].trim()
            val boldLead = Regex("""^\*\*(.+?)\*\*[：:\s—-]*(.*)$""").matchEntire(content)
            if (boldLead != null) {
                out += OtaChangelogEntry.Bullet(
                    lead = boldLead.groupValues[1].trim(),
                    body = boldLead.groupValues[2].replace("**", "").replace("`", "").trim(),
                )
            } else {
                val colonIdx = content.indexOfFirst { it == '：' || it == ':' }
                if (colonIdx in 2..24) {
                    out += OtaChangelogEntry.Bullet(
                        lead = content.substring(0, colonIdx).replace("**", "").trim(),
                        body = content.substring(colonIdx + 1).replace("**", "").replace("`", "").trim(),
                    )
                } else {
                    out += OtaChangelogEntry.Bullet(
                        lead = "",
                        body = content.replace("**", "").replace("`", "").trim(),
                    )
                }
            }
            continue
        }
        out += OtaChangelogEntry.Paragraph(line.replace("**", "").replace("`", ""))
    }
    return out
}

/**
 * Flagship Material 3 OTA Upgrade Bottom Sheet (`发现新版本`).
 *
 * Upgrades the previous cramped non-scrolling `AlertDialog` into a full product-grade release card:
 * - Hero version transition header (`vCurrent → vLatest`), ABI/16KB/size badges, SHA-256 trust pill
 * - 4-stage visual upgrade progress stepper (`版本就绪 → 高速下载 → 签名校验 → 一键安装`)
 * - Real-time parallel download telemetry card (speed, MB/total, active streams, mirror host, ETA)
 * - Smoothly **scrollable structured changelog** (`verticalScroll` with scroll cue) so users can
 *   always read every single release highlight without clipping!
 * - Background download / Later / 1-tap Install controls.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolOtaUpdateSheet(
    palette: OrbitPalette,
    otaState: SolOtaManager.OtaState,
    onDismiss: () -> Unit,
    onStartOrInstall: () -> Unit,
    installing: Boolean = false,
    onWaitForUnmetered: (() -> Unit)? = null,
    onAllowMetered: (() -> Unit)? = null,
    autoDownload: Boolean = false,
    isSourceBuild: Boolean = false,
    currentVersionCode: Int = BuildConfig.VERSION_CODE,
) {
    val info = otaState.info ?: return
    val i18n = ai.sol.next.i18n.LocalSolStrings.current
    val apkReady = !otaState.downloadedApkPath.isNullOrBlank()
    val mobile = BuildConfig.SOL_CODEX_MOBILE
    val plan = otaState.meteredPlan?.takeIf { mobile && !apkReady && !otaState.downloading }
    val freeSpace = remember(otaState.freeSpaceBytes) { otaSize(otaState.freeSpaceBytes) }
    val installFeedback = otaState.installMessage?.takeIf { (mobile || isSourceBuild) && it.isNotBlank() }
    val stage = remember(otaState.downloading, otaState.progressPct, apkReady, otaState.statusText) {
        computeOtaVisualStage(otaState.downloading, otaState.progressPct, apkReady, otaState.statusText)
    }
    val totalBytes = plan?.bytes ?: if (otaState.totalBytes > 0L || otaState.patchStage != null)
        otaState.totalBytes else info.arm64SizeBytes
    val sizeLabel = remember(totalBytes) { SolI18n.formatSizeMb(totalBytes) }
    val abiBadge = if (info.selectedAbi.equals("universal", ignoreCase = true)) {
        solTr("通用架构", "Universal ABI")
    } else {
        "ARM64 · 16KB"
    }
    val rawNotes = info.releaseNotes.ifBlank { info.summary }.ifBlank { i18n.otaDefaultNotes }
    val parsedNotes = remember(rawNotes) { parseOtaChangelog(rawNotes) }
    val hasError = !otaState.downloading && !apkReady && !otaState.statusText.isNullOrBlank() &&
        (otaState.statusText!!.contains("失败") || otaState.statusText!!.contains("拦截") || otaState.statusText!!.contains("不匹配"))

    val notesScroll = rememberScrollState()
    val animatedProgress by animateFloatAsState(
        targetValue = when {
            apkReady -> 1f
            otaState.downloading -> (otaState.progressPct / 100f).coerceIn(if (mobile) 0f else 0.03f, 1f)
            else -> 0f
        },
        animationSpec = tween(220),
        label = "ota-progress",
    )

    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = if (palette.isDark) palette.sheetBg else Color.White,
        contentColor = palette.ink,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(palette.ink3.copy(alpha = 0.25f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(top = 6.dp, bottom = 22.dp)
                .testTag("sol-ota-update-sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Apple iOS Software Update-Style Clean Hero Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(66.dp)
                        .background(
                            brush = Brush.radialGradient(
                                0.0f to palette.blue.copy(alpha = if (palette.isDark) 0.24f else 0.14f),
                                1.0f to Color.Transparent,
                            ),
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    SolOrbitLogoMark(size = 52.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (mobile) "codex go v${info.latestVersion}" else "Sol Next v${info.latestVersion}",
                            style = SolType.Title.copy(
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.4).sp,
                            ),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Text(
                            text = if (apkReady) solTr("已就绪", "Ready") else solTr("新版本", "Update"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = if (apkReady) palette.green else palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(if (apkReady) palette.greenSoft else palette.blueContainer.copy(alpha = 0.85f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val versionTransitionText = if (isSourceBuild) {
                            solTr(
                                "源码编译版 → 官方正式版 Build ${info.latestVersionCode}",
                                "Source build → Official Build ${info.latestVersionCode}",
                            )
                        } else if (mobile) {
                            "Build $currentVersionCode → ${info.latestVersionCode}"
                        } else if (
                            BuildConfig.VERSION_NAME == info.latestVersion &&
                            info.latestVersionCode > currentVersionCode
                        ) {
                            "v${BuildConfig.VERSION_NAME} ($currentVersionCode) → v${info.latestVersion} (${info.latestVersionCode})"
                        } else {
                            "v${BuildConfig.VERSION_NAME} → v${info.latestVersion}"
                        }
                        Text(
                            text = versionTransitionText,
                            style = SolType.Micro.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = palette.ink2,
                        )
                        if (sizeLabel.isNotBlank()) {
                            Text("·", color = palette.ink3, fontSize = 12.sp)
                            Text(
                                text = sizeLabel,
                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontFeatureSettings = "tnum"),
                                color = palette.ink3,
                            )
                        }
                        Text("·", color = palette.ink3, fontSize = 12.sp)
                        Text(
                            text = abiBadge,
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                        )
                    }
                }
            }

            // 2. Clean Minimal 4-Stage Visual Stepper
            OtaStageStepperRow(palette = palette, activeStage = stage)

            if (plan != null && onWaitForUnmetered != null && onAllowMetered != null) {
                Surface(shape = RoundedCornerShape(16.dp), color = palette.blueContainer,
                    modifier = Modifier.fillMaxWidth().testTag("sol-ota-metered-choice")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val kind = if (plan.patch) solTr("补丁", "Patch") else solTr("完整安装包", "Full APK")
                        Text("$kind · ${otaSize(plan.bytes)}", color = palette.onBlueContainer, style = SolType.BodyStrong)
                        Text(solTr("当前网络按流量计费。可用空间 $freeSpace。",
                            "Data charges may apply. Free space $freeSpace."),
                            color = palette.onBlueContainer, style = SolType.Body)
                        Text(solTr("仅允许本次下载时，切换至更大的安装包会再次询问。",
                            "One-time permission requires another confirmation for a larger download."),
                            color = palette.onBlueContainer, style = SolType.Micro)
                        TextButton(onClick = onWaitForUnmetered, enabled = !installing,
                            modifier = Modifier.testTag("sol-ota-unmetered-once")) {
                            Text(if (autoDownload) solTr("本次等非计费网络（如 Wi-Fi）", "Wait for unmetered Wi-Fi this time")
                                else solTr("本次等 Wi-Fi 后手动下载", "Download manually on Wi-Fi"),
                                color = palette.onBlueContainer)
                        }
                        TextButton(onClick = onAllowMetered, enabled = !installing,
                            modifier = Modifier.testTag("sol-ota-metered-always")) {
                            Text(if (autoDownload) solTr("立即更新，以后允许计费网络自动下载", "Update now and allow future metered downloads")
                                else solTr("立即更新，以后不再询问流量", "Update now and remember my data preference"),
                                color = palette.onBlueContainer)
                        }
                    }
                }
            } else if (mobile && !apkReady) {
                Text(
                    solTr("优先下载补丁，可使用 Wi-Fi 或移动数据。系统要求时需确认安装。",
                        "Patches use Wi-Fi or mobile data. Charges may apply. Android may ask for confirmation."),
                    style = SolType.Micro, color = palette.ink2,
                )
            }

            // 3. Live Download Telemetry Card with Crisp Slim Linear Progress Bar
            AnimatedVisibility(visible = otaState.downloading) {
                val speedTxt = SolI18n.formatSpeed(otaState.speedBytesPerSec)
                val dlMb = SolI18n.formatSizeMb(otaState.downloadedBytes)
                val etaTxt = formatOtaEta(otaState.downloadedBytes, totalBytes, otaState.speedBytesPerSec)
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, palette.blue.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val dlTitle = when (otaState.patchStage) {
                                "检查本机版本" -> solTr("检查本机版本", "Checking version")
                                "下载分块索引" -> solTr("下载分块索引", "Getting patch index")
                                "计算变化" -> solTr("计算变化", "Comparing versions")
                                "下载补丁", "下载变化部分" -> solTr("下载补丁", "Downloading patch")
                                "合成安装包" -> solTr("合成安装包", "Rebuilding update")
                                "校验更新" -> solTr("校验更新", "Verifying update")
                                else -> solTr("正在下载更新", "Downloading update")
                            }
                            val parallelSuffix = if (otaState.activeStreams > 1) " · ${otaState.activeStreams}×" else ""
                            Text(
                                text = buildString {
                                    append(dlTitle)
                                    append(parallelSuffix)
                                    if (speedTxt.isNotBlank()) append(" · $speedTxt")
                                },
                                style = SolType.Micro.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${otaState.progressPct}%",
                                style = SolType.BodyStrong.copy(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                                color = palette.blue,
                            )
                        }
                        if (mobile) {
                            val received = otaSize(otaState.downloadedBytes)
                            val target = if (totalBytes > 0L) " / ${otaSize(totalBytes)}" else ""
                            Text(solTr("已传输 $received$target · 可用空间 $freeSpace",
                                "Transferred $received$target · Free space $freeSpace"),
                                style = SolType.Micro, color = palette.ink2,
                                modifier = Modifier.testTag("sol-ota-bytes"))
                        }
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(SolShapes.Pill),
                            color = palette.blue,
                            trackColor = palette.ink.copy(alpha = if (palette.isDark) 0.12f else 0.08f),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val connectingFallback = solTr("正在建立高速镜像连接…", "Connecting to high-speed mirror…")
                            Text(
                                text = buildString {
                                    if (!mobile && dlMb.isNotBlank() && sizeLabel.isNotBlank()) append("$dlMb / $sizeLabel")
                                    if (otaState.activeMirrorHost.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(otaState.activeMirrorHost)
                                    }
                                }.ifBlank { connectingFallback },
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (etaTxt.isNotBlank()) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = solTr(etaTxt, etaTxt),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            if (installFeedback != null && !otaState.downloading) {
                val notice = when {
                    installFeedback.startsWith("请先开启") -> solTr(
                        "请允许 codex go 安装应用，再返回这里确认。", "Allow installs from codex go, then return to confirm.")
                    installFeedback.startsWith("请在系统安装器") -> solTr(
                        "请在系统安装器中确认。若已取消，可再次点击安装。", "Confirm in the system installer. If you cancelled, tap Install again.")
                    installFeedback.contains("安装权限设置") -> solTr(
                        "无法打开安装权限。请在系统设置中允许 codex go 安装应用后重试。",
                        "Allow installs from codex go in system settings and retry.")
                    installFeedback.contains("非官方签名") || installFeedback.contains("下载/codex-go") || installFeedback.contains("dl.solnext.app/fast") -> installFeedback
                    installFeedback.startsWith("未安装") -> solTr(
                        "尚未安装。再次点击安装后，请允许 codex go 安装应用。", "Not installed. Tap Install again and allow installs from codex go.")
                    else -> solTr("安装未完成。请检查系统安装权限和可用空间后重试。",
                        "Installation did not finish. Check installation permissions and free space, then retry.")
                }
                Text(notice, color = palette.ink, style = SolType.Body, modifier = Modifier.testTag("solnext-update-install-message"))
            } else if (apkReady) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.greenSoft,
                    border = BorderStroke(0.5.dp, palette.green.copy(alpha = 0.30f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OrbitIcon(OrbitIconKind.CHECK, palette.green, 16.dp)
                        Text(
                            text = when {
                                isSourceBuild -> solTr(
                                    "官方安装包已通过 SHA-256 与签名校验。若当前包名与官方正式版签名不同，请先备份数据并按导出提示切换安装。",
                                    "Official package passed SHA-256 & signature verification. Back up local data if migrating from a differently signed source build.",
                                )
                                mobile -> solTr(
                                    "安装包和签名已验证。如系统提示，请确认安装。",
                                    "Package and signature verified. Confirm installation if Android asks.",
                                )
                                else -> solTr(
                                    "安装包已通过 SHA-256 与官方证书一致性校验，点击下方按钮立即无损覆盖升级",
                                    "Package passed SHA-256 & official signature verification. Tap below to upgrade seamlessly.",
                                )
                            },
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium, lineHeight = 18.sp),
                            color = palette.green,
                        )
                    }
                }
            } else if (hasError) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.redSoft,
                    border = BorderStroke(0.5.dp, palette.red.copy(alpha = 0.30f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (mobile) solTr("更新包下载或校验失败，请检查网络和可用空间后重试。",
                            "Download or verification failed. Check your connection and storage, then retry.")
                            else otaState.statusText.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = palette.red,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }

            // 4. Clean Spacious Scrollable Changelog Card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = palette.surface,
                border = BorderStroke(0.5.dp, hairlineColor),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = solTr("本版本更新内容", "What's New"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = if (mobile) solTr("SHA-256 校验", "SHA-256 check")
                                else solTr("SHA-256 签名保护", "SHA-256 Verified"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = palette.green,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(palette.greenSoft)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 124.dp, max = 304.dp)
                            .drawBehind {
                                // Draw inside the 16 dp side padding, clear of the release notes.
                                val thumb = otaScrollThumb(
                                    size.height, 12.dp.toPx(), 24.dp.toPx(), notesScroll.value, notesScroll.maxValue,
                                ) ?: return@drawBehind
                                val width = 3.dp.toPx()
                                val edge = 5.dp.toPx()
                                val x = if (layoutDirection == LayoutDirection.Rtl) edge else size.width - edge - width
                                drawRoundRect(
                                    color = palette.ink3.copy(alpha = 0.55f),
                                    topLeft = Offset(x, thumb.top),
                                    size = Size(width, thumb.height),
                                    cornerRadius = CornerRadius(width / 2),
                                )
                            },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(notesScroll)
                                .padding(16.dp)
                                .testTag("sol-ota-changelog-scroll"),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (parsedNotes.isEmpty()) {
                                Text(
                                    text = rawNotes,
                                    style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 20.5.sp),
                                    color = palette.ink,
                                )
                            } else {
                                parsedNotes.forEach { entry ->
                                    when (entry) {
                                        is OtaChangelogEntry.Section -> {
                                            Text(
                                                text = entry.title,
                                                style = SolType.BodyStrong.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.blue,
                                                modifier = Modifier.padding(top = 4.dp),
                                            )
                                        }
                                        is OtaChangelogEntry.Bullet -> {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalAlignment = Alignment.Top,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .padding(top = 8.dp)
                                                        .size(4.5.dp)
                                                        .clip(CircleShape)
                                                        .background(palette.blue.copy(alpha = 0.85f)),
                                                )
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                                ) {
                                                    if (entry.lead.isNotBlank()) {
                                                        Text(
                                                            text = entry.lead,
                                                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                                                            color = palette.ink,
                                                        )
                                                    }
                                                    if (entry.body.isNotBlank()) {
                                                        Text(
                                                            text = entry.body,
                                                            style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.5.sp),
                                                            color = if (entry.lead.isNotBlank()) palette.ink2 else palette.ink,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        is OtaChangelogEntry.Paragraph -> {
                                            Text(
                                                text = entry.text,
                                                style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.5.sp),
                                                color = palette.ink2,
                                            )
                                        }
                                        is OtaChangelogEntry.Checksum -> {
                                            Text(
                                                text = entry.text,
                                                style = SolType.Micro.copy(
                                                    fontSize = 10.5.sp,
                                                    lineHeight = 15.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                ),
                                                color = palette.ink3,
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                        }

                    }
                }
            }

            // 5. Generous 52dp Primary Download/Install Pill & Clean Hairline Secondary Action
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = SolShapes.Pill,
                    border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.16f else 0.12f)),
                    modifier = Modifier.weight(0.38f).height(52.dp),
                ) {
                    Text(
                        text = if (otaState.downloading) solTr("后台下载", "Background") else i18n.otaLater,
                        style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Surface(
                    onClick = { if (!otaState.downloading && !installing) onStartOrInstall() },
                    enabled = !installing && !otaState.downloading,
                    shape = SolShapes.Pill,
                    color = when {
                        apkReady -> palette.green
                        otaState.downloading -> palette.blueContainer
                        else -> palette.blue
                    },
                    modifier = Modifier
                        .weight(0.62f)
                        .height(52.dp)
                        .testTag("sol-ota-primary-action-btn"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = when {
                                otaState.downloading -> solTr("高速下载中 ${otaState.progressPct}%", "Downloading ${otaState.progressPct}%")
                                installing -> solTr("正在准备…", "Preparing…")
                                plan != null -> solTr("仅本次下载并安装", "Update once")
                                mobile && apkReady -> solTr("安装更新", "Install update")
                                mobile && hasError -> solTr("重新下载", "Retry download")
                                mobile -> solTr("下载并安装", "Download & install")
                                apkReady -> solTr("校验通过 · 立即安装", "Verified · Install Now")
                                hasError -> solTr("切换节点重试更新", "Retry Update")
                                else -> solTr("立即下载并更新", "Download & Update")
                            },
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                            color = when {
                                apkReady -> if (palette.isDark) Color(0xFF0E1310) else Color.White
                                otaState.downloading -> palette.onBlueContainer
                                else -> palette.onBlue
                            },
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OtaStageStepperRow(
    palette: OrbitPalette,
    activeStage: OtaVisualStage,
) {
    val stages = OtaVisualStage.entries
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        stages.forEachIndexed { idx, st ->
            val completed = idx < activeStage.stepIndex || (activeStage == OtaVisualStage.READY_TO_INSTALL && idx <= 2)
            val active = idx == activeStage.stepIndex
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                completed -> palette.green
                                active -> palette.blue
                                else -> palette.ink.copy(alpha = if (palette.isDark) 0.12f else 0.07f)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (completed) {
                        OrbitIcon(OrbitIconKind.CHECK, if (palette.isDark) Color(0xFF0E1310) else Color.White, 11.dp)
                    } else {
                        Text(
                            text = "${idx + 1}",
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = if (active) palette.onBlue else palette.ink3,
                        )
                    }
                }
                Text(
                    text = if (BuildConfig.SOL_CODEX_MOBILE) when (st) {
                        OtaVisualStage.READY_TO_DOWNLOAD -> solTr("新版本", "Update")
                        OtaVisualStage.DOWNLOADING -> solTr("下载", "Download")
                        OtaVisualStage.VERIFYING -> solTr("校验", "Verify")
                        OtaVisualStage.READY_TO_INSTALL -> solTr("安装", "Install")
                    } else solTr(st.label, st.label),
                    style = SolType.Micro.copy(
                        fontSize = 11.sp,
                        fontWeight = if (active || completed) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = when {
                        completed -> palette.green
                        active -> palette.blue
                        else -> palette.ink3
                    },
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (idx < stages.lastIndex) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp)
                        .padding(bottom = 17.dp)
                        .height(1.5.dp)
                        .clip(SolShapes.Pill)
                        .background(
                            if (idx < activeStage.stepIndex) palette.green
                            else palette.ink.copy(alpha = if (palette.isDark) 0.12f else 0.08f),
                        ),
                )
            }
        }
    }
}
