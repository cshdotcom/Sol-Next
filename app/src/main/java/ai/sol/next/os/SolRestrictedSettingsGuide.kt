/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Video asset `sol_allow_restricted_settings.mp4` and Samsung guide logic adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.os

import ai.sol.next.R
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Android 13+ Restricted Settings & OEM-specific Accessibility setup helper.
 *
 * Addresses the #1 sideloaded APK onboarding blocker: Android 13+ greys out the Accessibility
 * toggle until the user opens App Info -> top-right `•••` -> "Allow restricted settings".
 */
object SolRestrictedSettingsGuide {

    enum class Profile {
        LEGACY_PRE_13,
        SAMSUNG_13,
        SAMSUNG_14,
        SAMSUNG_15,
        SAMSUNG_16_PLUS,
        XIAOMI_HYPEROS,
        HUAWEI_HONOR,
        OPPO_FAMILY,
        VIVO_FAMILY,
        STOCK_ANDROID_13_PLUS,
    }

    data class GuideCopy(
        val title: String,
        val steps: List<String>,
        val needsRestrictedSettingsUnlock: Boolean,
    )

    fun detectProfile(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Profile {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) return Profile.LEGACY_PRE_13
        val vendor = "${manufacturer.lowercase()} ${brand.lowercase()}"
        return when {
            "samsung" in vendor -> when {
                sdkInt <= 33 -> Profile.SAMSUNG_13
                sdkInt == 34 -> Profile.SAMSUNG_14
                sdkInt == 35 -> Profile.SAMSUNG_15
                else -> Profile.SAMSUNG_16_PLUS
            }
            "xiaomi" in vendor || "redmi" in vendor || "poco" in vendor -> Profile.XIAOMI_HYPEROS
            "huawei" in vendor || "honor" in vendor -> Profile.HUAWEI_HONOR
            "oppo" in vendor || "oneplus" in vendor || "realme" in vendor -> Profile.OPPO_FAMILY
            "vivo" in vendor || "iqoo" in vendor -> Profile.VIVO_FAMILY
            else -> Profile.STOCK_ANDROID_13_PLUS
        }
    }

    fun copyFor(profile: Profile, english: Boolean, language: ai.sol.next.i18n.SolLanguage? = null): GuideCopy {
        val lang = language ?: if (english) ai.sol.next.i18n.SolLanguage.EN else ai.sol.next.i18n.SolLanguage.ZH_CN
        fun l(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(lang, zh, en)
        if (profile == Profile.LEGACY_PRE_13) {
            return GuideCopy(
                title = l("开启无障碍服务", "Enable Accessibility Service"),
                steps = listOf(
                    l("打开系统「无障碍」设置。", "Open Accessibility settings."),
                    l("在「已下载的应用 / 已安装的服务」中找到 codex go 并开启开关。", "Find codex go under Downloaded / Installed apps and turn it on."),
                ),
                needsRestrictedSettingsUnlock = false,
            )
        }
        return when (profile) {
            Profile.SAMSUNG_13, Profile.SAMSUNG_14, Profile.SAMSUNG_15, Profile.SAMSUNG_16_PLUS -> GuideCopy(
                title = l("三星手机：开关置灰时先「允许受限设置」", "Samsung Galaxy: Unlock Restricted Settings first"),
                steps = listOf(
                    l("点下方「打开应用信息」→ 点击右上角 ⋮ 菜单 → 选择「允许受限设置」。", "Tap \"Open App Info\" below, then tap the top-right ⋮ menu → Allow restricted settings."),
                    l("再打开「无障碍 → 已安装的应用 → codex go」开启顶部开关即可。", "Go to Settings → Accessibility → Installed apps → codex go and turn on the top switch."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
            Profile.XIAOMI_HYPEROS -> GuideCopy(
                title = l("小米 / 澎湃 OS：开关置灰时先「允许受限设置」", "Xiaomi / HyperOS: Unlock Restricted Settings"),
                steps = listOf(
                    l("点下方「打开应用信息」→ 滑到底部（或右上角 ⋮）开启「允许受限设置」。", "Tap \"Open App Info\" below → scroll down (or tap ⋮) → Allow restricted settings."),
                    l("再进入「更多设置 → 无障碍 → 已下载的应用 → codex go」打开开关。", "Then open Accessibility → Downloaded apps → codex go and enable it."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
            Profile.OPPO_FAMILY -> GuideCopy(
                title = l("OPPO / 一加 / 真我：先开启「允许受限设置」", "OPPO / OnePlus / Realme: Unlock Restricted Settings"),
                steps = listOf(
                    l("点下方「打开应用信息」→ 点击右上角 ⋮ → 选择「允许受限设置」。", "Tap \"Open App Info\" below → tap top-right ⋮ → Allow restricted settings."),
                    l("再进入「无障碍 → 已下载的应用 → codex go」打开开关。", "Then open Accessibility → Downloaded apps → codex go and turn it on."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
            Profile.VIVO_FAMILY -> GuideCopy(
                title = l("vivo / iQOO：先开启「允许受限设置」", "vivo / iQOO: Unlock Restricted Settings"),
                steps = listOf(
                    l("点下方「打开应用信息」→ 点击右上角 ⋮ 或权限设置 → 选择「允许受限设置」。", "Tap \"Open App Info\" below → tap ⋮ / Permissions → Allow restricted settings."),
                    l("再进入「快捷与辅助 → 无障碍 → 已下载的应用 → codex go」打开开关。", "Then open Shortcuts & Accessibility → Accessibility → Downloaded apps → codex go."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
            Profile.HUAWEI_HONOR -> GuideCopy(
                title = l("华为 / 荣耀：先解除受限设置再开无障碍", "Huawei / Honor: Enable Installed Service"),
                steps = listOf(
                    l("如无障碍开关置灰，先点下方「打开应用信息」→ 右上角 ⋮ 开启「允许受限设置」。", "If Accessibility is greyed out, open App Info → ⋮ → Allow restricted settings (or Pure Mode)."),
                    l("再进入「辅助功能 → 无障碍 → 已安装的服务 → codex go」打开开关。", "Open Accessibility features → Accessibility → Installed services → codex go."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
            else -> GuideCopy(
                title = l("Android 13+ 开关置灰？先点右上角「允许受限设置」", "Android 13+: Unlock Restricted Settings if greyed out"),
                steps = listOf(
                    l("点下方「打开应用信息」→ 点击右上角 ⋮ 菜单 → 选择「允许受限设置」。", "Tap \"Open App Info\" below → tap the top-right ⋮ menu → Allow restricted settings."),
                    l("随后返回「无障碍 → 已下载的应用 → codex go」即可正常开启。", "Return to Accessibility settings → Downloaded apps → codex go and enable it."),
                ),
                needsRestrictedSettingsUnlock = true,
            )
        }
    }

    fun openAppDetails(context: Context): Boolean = runCatching {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

/**
 * Interactive Android 13+ Restricted Settings card with an embedded 206 KB looping visual guide
 * (`R.raw.sol_allow_restricted_settings`, MIT from fun.inc Joyride).
 */
@Composable
fun SolRestrictedSettingsGuideCard(
    english: Boolean,
    surfaceColor: Color,
    inkColor: Color,
    mutedInkColor: Color,
    accentColor: Color,
    onOpenAccessibility: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val profile = remember { SolRestrictedSettingsGuide.detectProfile() }
    val copy = remember(profile, english, activeLang) { SolRestrictedSettingsGuide.copyFor(profile, english, activeLang) }
    var showVideo by remember { mutableStateOf(copy.needsRestrictedSettingsUnlock) }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = surfaceColor,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = copy.title,
                color = inkColor,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            copy.steps.forEachIndexed { idx, step ->
                Text(
                    text = "${idx + 1}. $step",
                    color = mutedInkColor,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            if (copy.needsRestrictedSettingsUnlock && showVideo) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(172.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF10131C)),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(172.dp),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val uri = Uri.parse("android.resource://${ctx.packageName}/${R.raw.sol_allow_restricted_settings}")
                                setVideoURI(uri)
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    mp.setVolume(0f, 0f)
                                    start()
                                }
                                setOnErrorListener { _, _, _ -> true }
                            }
                        },
                        onRelease = { view ->
                            runCatching { view.stopPlayback() }
                        },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (copy.needsRestrictedSettingsUnlock) {
                    Button(
                        onClick = { SolRestrictedSettingsGuide.openAppDetails(context) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(ai.sol.next.i18n.solTr("打开应用信息", "Open App Info"))
                    }
                }
                OutlinedButton(
                    onClick = onOpenAccessibility,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(ai.sol.next.i18n.solTr("打开无障碍", "Accessibility"))
                }
            }
            if (copy.needsRestrictedSettingsUnlock) {
                TextButton(onClick = { showVideo = !showVideo }) {
                    Text(
                        text = if (showVideo) {
                            ai.sol.next.i18n.solTr("收起 3 秒演示", "Hide 3s demo")
                        } else {
                            ai.sol.next.i18n.solTr("查看 3 秒操作演示", "Watch 3s demo")
                        },
                        color = accentColor,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
