// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolRomAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

/** Fixed read-only diagnostics allowlist. No arbitrary shell input from renderer, model, or extensions. */
internal enum class DeviceReading(val command: String, val zh: String, val en: String) {
    VERIFY(
        "/system/bin/uname -r && /system/bin/getprop ro.boot.verifiedbootstate && (/system/bin/getenforce 2>/dev/null || true) && (magisk -v 2>/dev/null || ksud -V 2>/dev/null || apd -V 2>/dev/null || true)",
        "验证 Root 授权与框架版本",
        "Verify root & framework version",
    ),
    INTEGRITY(
        "echo \"SELinux: \$(/system/bin/getenforce 2>/dev/null || echo unknown)\" && echo \"VerifiedBoot: \$(/system/bin/getprop ro.boot.verifiedbootstate)\" && echo \"Slot: \$(/system/bin/getprop ro.boot.slot_suffix)\" && echo \"VBMeta: \$(/system/bin/getprop ro.boot.vbmeta.device_state)\" && (ls -d /data/adb/ksu /data/adb/magisk /data/adb/ap 2>/dev/null || true)",
        "Root 隐蔽性与分区完整性体检",
        "Root integrity & SELinux audit",
    ),
    MODULES(
        "ls -1 /data/adb/modules 2>/dev/null || echo \"(当前未安装模块)\"",
        "列出已安装 Magisk / KernelSU 模块",
        "List installed root modules",
    ),
    MEMORY("/system/bin/cat /proc/meminfo", "内存详情", "Memory details"),
    THERMAL("/system/bin/dumpsys thermalservice", "温控服务", "Thermal service"),
    BATTERY("/system/bin/dumpsys battery", "电池状态", "Battery status"),
}

internal enum class BootloaderStatus { UNLOCKED, LOCKED, UNKNOWN }

internal enum class UnlockPolicy { OFFICIAL_DIRECT, OFFICIAL_APPLY, PARTIAL_OR_REGION, RESTRICTED, GENERIC }

internal data class RootLink(
    val titleZh: String,
    val titleEn: String,
    val url: String,
)

internal data class BrandRootGuidance(
    val brandLabelZh: String,
    val brandLabelEn: String,
    val policy: UnlockPolicy,
    val summaryZh: String,
    val summaryEn: String,
    val unlockStepsZh: List<String>,
    val unlockStepsEn: List<String>,
    val officialLinks: List<RootLink>,
)

internal data class DeviceRootSnapshot(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val deviceCodename: String,
    val hardware: String,
    val androidRelease: String,
    val sdkInt: Int,
    val securityPatch: String,
    val abi: String,
    val kernelVersion: String,
    val gkiKmi: String,
    val isGkiKernel: Boolean,
    val abPartition: Boolean,
    val activeSlot: String,
    val recommendedPartition: String,
    val bootloaderStatus: BootloaderStatus,
    val verifiedBootState: String,
    val devOptionsEnabled: Boolean,
    val usbDebuggingEnabled: Boolean,
    val oemUnlockAllowed: Boolean?,
    val suBinaryPath: String?,
    val installedManagers: List<String>,
    val wirelessHelperOnline: Boolean,
)

internal object RootGuideAdvisor {
    val OPEN_SOURCE_TOOLS = listOf(
        RootLink("Magisk 官方发布页（通用修补）", "Magisk Official Releases", "https://github.com/topjohnwu/Magisk/releases"),
        RootLink("KernelSU 官方文档（GKI 内核级 Root）", "KernelSU Official Docs (GKI)", "https://kernelsu.org/"),
        RootLink("APatch 官方发布页（内核补丁方案）", "APatch Official Releases", "https://github.com/bmax121/APatch/releases"),
        RootLink("Android Platform Tools（ADB / Fastboot）", "Android Platform Tools (ADB / Fastboot)", "https://developer.android.com/tools/releases/platform-tools"),
    )

    fun detectBootloaderStatus(flashLockedProp: String, verifiedBootProp: String): BootloaderStatus {
        val locked = flashLockedProp.trim().lowercase(Locale.US)
        val vb = verifiedBootProp.trim().lowercase(Locale.US)
        return when {
            locked == "0" || vb == "orange" -> BootloaderStatus.UNLOCKED
            locked == "1" || vb == "green" || vb == "yellow" -> BootloaderStatus.LOCKED
            else -> BootloaderStatus.UNKNOWN
        }
    }

    fun isGkiKernelVersion(kernelVersion: String): Boolean {
        val m = Regex("""(\d+)\.(\d+)""").find(kernelVersion) ?: return false
        val major = m.groupValues[1].toIntOrNull() ?: return false
        val minor = m.groupValues[2].toIntOrNull() ?: return false
        val versionOk = major > 5 || (major == 5 && minor >= 10)
        if (!versionOk) return false
        val lower = kernelVersion.lowercase(Locale.US)
        return lower.contains("android12") ||
            lower.contains("android13") ||
            lower.contains("android14") ||
            lower.contains("android15") ||
            lower.contains("android16") ||
            lower.contains("gki") ||
            major >= 6
    }

    fun parseGkiKmi(kernelVersion: String): String {
        val verMatch = Regex("""(\d+\.\d+)\.\d+-(android\d+)""").find(kernelVersion.lowercase(Locale.US))
        if (verMatch != null) return "${verMatch.groupValues[2]}-${verMatch.groupValues[1]}"
        val shortMatch = Regex("""(android\d+)-(\d+\.\d+)""").find(kernelVersion.lowercase(Locale.US))
        if (shortMatch != null) return "${shortMatch.groupValues[1]}-${shortMatch.groupValues[2]}"
        return ""
    }

    fun detectRecommendedPartition(
        sdkInt: Int,
        kernelVersion: String,
        initBootSupportedHint: Boolean? = null,
    ): String {
        if (initBootSupportedHint != null) return if (initBootSupportedHint) "init_boot" else "boot"
        return if (sdkInt >= 33 && isGkiKernelVersion(kernelVersion)) "init_boot" else "boot"
    }

    fun brandGuidance(manufacturer: String, brand: String, model: String): BrandRootGuidance {
        val key = "$manufacturer $brand $model".lowercase(Locale.US)
        return when {
            "google" in key || "pixel" in key -> BrandRootGuidance(
                brandLabelZh = "Google Pixel",
                brandLabelEn = "Google Pixel",
                policy = UnlockPolicy.OFFICIAL_DIRECT,
                summaryZh = "官方原生支持 Bootloader 解锁（非运营商合约锁版本），可直接提取官方镜像并用本助手修补与刷入。",
                summaryEn = "Officially supports direct Bootloader unlock (non-carrier-locked units) with official factory images.",
                unlockStepsZh = listOf(
                    "在「开发者选项」开启「OEM 解锁」和「USB 调试」。",
                    "下载与当前版本号一致的 Pixel 原厂包（.zip），直接交给下方「第 2 步」自动提取启动镜像。",
                    "用下方「第 1 步」直装 Magisk / KernelSU 并修补提取出的镜像。",
                    "重启进入 Fastboot（支持无线调试一键重启），通过「第 4 步」USB-OTG 手机直刷或导出电脑一键脚本完成解锁与刷入。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and USB debugging in Developer options.",
                    "Download the matching Pixel factory .zip and extract its boot image in Step 2 below.",
                    "Install Magisk / KernelSU in Step 1 and patch the extracted image.",
                    "Reboot to Fastboot and unlock/flash via USB-OTG Fastboot or the exported PC one-click bundle in Step 4.",
                ),
                officialLinks = listOf(
                    RootLink("Google Pixel 官方原厂镜像站", "Google Pixel Factory Images", "https://developers.google.com/android/images"),
                ),
            )
            "xiaomi" in key || "redmi" in key || "poco" in key -> BrandRootGuidance(
                brandLabelZh = "小米 / Redmi / POCO",
                brandLabelEn = "Xiaomi / Redmi / POCO",
                policy = UnlockPolicy.OFFICIAL_APPLY,
                summaryZh = "需通过小米官方通道申请并解锁 Bootloader，解锁后可用本助手直接解析官方全量包 payload.bin、修补并刷入。",
                summaryEn = "Requires official Xiaomi Bootloader unlock approval; once unlocked, extract payload.bin, patch, and flash directly here.",
                unlockStepsZh = listOf(
                    "在「开发者选项」→「设备解锁状态」绑定小米账号，并开启「OEM 解锁」与「USB 调试」。",
                    "通过小米社区 / 官方 Mi Unlock 工具完成解锁资格申请与 Bootloader 解锁（将清空数据）。",
                    "下载与当前系统版本一致的官方卡刷全量包（含 payload.bin）或线刷包，用下方「第 2 步」本机直接提取启动镜像。",
                    "用「第 1 步」直装 Magisk / KernelSU 修补镜像，再通过「第 4 步」USB-OTG 手机直刷或导出电脑一键刷机包完成 Root。",
                ),
                unlockStepsEn = listOf(
                    "Bind your Xiaomi account under Developer options -> Mi Unlock status and enable OEM unlocking + USB debugging.",
                    "Complete official Xiaomi Community / Mi Unlock Bootloader unlock (wipes user data).",
                    "Download the matching official full ROM zip (with payload.bin) and extract init_boot/boot directly in Step 2.",
                    "Patch with Magisk / KernelSU, then flash via USB-OTG or the exported PC script bundle in Step 4.",
                ),
                officialLinks = listOf(
                    RootLink("小米官方 Bootloader 解锁说明", "Xiaomi Official Unlock Portal", "https://www.miui.com/unlock/index.html"),
                ),
            )
            "oneplus" in key -> BrandRootGuidance(
                brandLabelZh = "一加 OnePlus",
                brandLabelEn = "OnePlus",
                policy = UnlockPolicy.OFFICIAL_DIRECT,
                summaryZh = "零售版支持开启「OEM 解锁」后直接通过 Fastboot 解锁，本助手可直接解析全量包 payload.bin 并支持 USB-OTG 直刷。",
                summaryEn = "Retail models allow direct Fastboot unlock after enabling OEM unlocking; extract payload.bin and flash right here.",
                unlockStepsZh = listOf(
                    "开启「开发者选项」中的「OEM 解锁」与「USB 调试」。",
                    "下载与当前版本一致的一加全量包（.zip），使用下方「第 2 步」免电脑直提 payload.bin 中的启动镜像。",
                    "直装 Magisk / KernelSU 修补镜像后，进入 Fastboot 用「第 4 步」USB-OTG 直刷或电脑一键脚本解锁并刷入。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and USB debugging in Developer options.",
                    "Download the exact matching OnePlus full OTA .zip and extract its boot image from payload.bin in Step 2.",
                    "Patch with Magisk / KernelSU and unlock/flash in Fastboot using Step 4.",
                ),
                officialLinks = listOf(
                    RootLink("一加官方支持中心", "OnePlus Official Support", "https://www.oneplus.com/support"),
                ),
            )
            "nothing" in key || "cmf" in key -> BrandRootGuidance(
                brandLabelZh = "Nothing / CMF",
                brandLabelEn = "Nothing / CMF",
                policy = UnlockPolicy.OFFICIAL_DIRECT,
                summaryZh = "支持标准 Fastboot 解锁与 payload.bin 启动镜像提取，可全程在本助手完成提取、修补与刷入。",
                summaryEn = "Supports standard Fastboot unlock and payload.bin boot extraction end-to-end.",
                unlockStepsZh = listOf(
                    "开启「OEM 解锁」与「USB 调试」。",
                    "下载同版本官方 OTA 全量包，用下方「第 2 步」提取 init_boot.img / boot.img。",
                    "使用「第 1 步」直装 Magisk / KernelSU 修补后，在「第 4 步」执行解锁与刷入。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and USB debugging.",
                    "Extract init_boot.img / boot.img from the matching full OTA package in Step 2.",
                    "Patch with Magisk / KernelSU and flash in Step 4.",
                ),
                officialLinks = listOf(
                    RootLink("Nothing 官方支持", "Nothing Official Support", "https://nothing.tech/pages/support-centre"),
                ),
            )
            "motorola" in key || "moto" in key -> BrandRootGuidance(
                brandLabelZh = "Motorola 摩托罗拉",
                brandLabelEn = "Motorola",
                policy = UnlockPolicy.OFFICIAL_APPLY,
                summaryZh = "支持通过摩托罗拉官方解锁门户获取解锁码后进行 Fastboot 解锁。",
                summaryEn = "Supports Bootloader unlock via Motorola's official unlock code portal.",
                unlockStepsZh = listOf(
                    "开启「OEM 解锁」与「USB 调试」，进入 Fastboot 运行 fastboot oem get_unlock_data。",
                    "登录摩托罗拉官方解锁门户提交数据获取解锁码并执行 fastboot oem unlock <解锁码>。",
                    "用下方「第 2 步」从官方固件包提取启动镜像，修补后在「第 4 步」刷入。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and USB debugging, then run fastboot oem get_unlock_data.",
                    "Request your unlock key from Motorola's official portal and run fastboot oem unlock <KEY>.",
                    "Extract the matching boot image in Step 2, patch it, and flash in Step 4.",
                ),
                officialLinks = listOf(
                    RootLink("Motorola 官方解锁门户", "Motorola Official Unlock Portal", "https://en-us.support.motorola.com/app/standalone/bootloader/unlock-your-device-a"),
                ),
            )
            "sony" in key -> BrandRootGuidance(
                brandLabelZh = "Sony Xperia",
                brandLabelEn = "Sony Xperia",
                policy = UnlockPolicy.OFFICIAL_APPLY,
                summaryZh = "符合条件的零售版可通过 Sony Open Devices 门户申请官方解锁码。",
                summaryEn = "Eligible retail models can request an official unlock code from Sony Open Devices.",
                unlockStepsZh = listOf(
                    "在拨号盘确认 Bootloader unlock allowed 为 Yes，并开启「OEM 解锁」。",
                    "前往 Sony Open Devices 门户获取解锁码，进入 Fastboot 完成解锁。",
                    "在下方提取并修补同版本启动镜像后通过 Fastboot 刷入。",
                ),
                unlockStepsEn = listOf(
                    "Verify Bootloader unlock allowed is Yes and enable OEM unlocking.",
                    "Obtain an official unlock code from Sony Open Devices and unlock via Fastboot.",
                    "Extract, patch, and flash the matching boot image below.",
                ),
                officialLinks = listOf(
                    RootLink("Sony Open Devices 官方解锁页", "Sony Open Devices Unlock", "https://developer.sony.com/open-source/aosp-on-xperia-open-devices/get-started/unlock-bootloader"),
                ),
            )
            "samsung" in key -> BrandRootGuidance(
                brandLabelZh = "三星 Samsung",
                brandLabelEn = "Samsung",
                policy = UnlockPolicy.PARTIAL_OR_REGION,
                summaryZh = "部分地区零售版支持解锁（会永久熔断 Knox 0x1）。本助手原生支持解析三星 AP_*.tar.md5 中的 boot.img.lz4 / init_boot.img.lz4！",
                summaryEn = "Select regional units allow unlocking (permanently trips Knox 0x1). Step 2 natively decompresses Samsung AP_*.tar.md5 .lz4 boot images!",
                unlockStepsZh = listOf(
                    "在「开发者选项」开启「OEM 解锁」，进入 Download 模式长按音量上键解锁 Bootloader（清空数据并触发 Knox）。",
                    "下载同版本三星五件套中的 AP_*.tar.md5，可用下方「第 2 步」直接解压校验启动镜像，或按 Magisk 官方文档直接修补整个 AP 包。",
                    "电脑端使用 Odin 将修补后的镜像刷入 AP 槽位。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and unlock in Download mode (wipes data and trips Knox).",
                    "Use Step 2 to inspect/extract AP_*.tar.md5 .lz4 boot images, or patch the full AP archive in Magisk.",
                    "Flash the patched AP package via Odin.",
                ),
                officialLinks = listOf(
                    RootLink("三星官方技术支持", "Samsung Official Support", "https://www.samsung.com/support/"),
                ),
            )
            "huawei" in key || "honor" in key || "vivo" in key || "iqoo" in key || "oppo" in key || "realme" in key || "meizu" in key -> BrandRootGuidance(
                brandLabelZh = "$manufacturer / $brand",
                brandLabelEn = "$manufacturer / $brand",
                policy = UnlockPolicy.RESTRICTED,
                summaryZh = "该品牌多数国行机型官方已关闭或严格限制 Bootloader 解锁。若你的机型已通过深度测试/海外官方解锁，仍可直接使用下方全套提取、修补与刷入工具。",
                summaryEn = "Most regional models from this brand restrict Bootloader unlocking. If your model has official deep-testing/unlock support, you can still use the full extractor & flasher below.",
                unlockStepsZh = listOf(
                    "核对当前具体机型是否在官方深度测试 / 解锁支持名单内（部分 realme/一加/海外机型另有官方通道）。",
                    "如已解锁 Bootloader，可直接使用下方第 1–4 步完成提取官方镜像、修补与刷入。",
                    "如官方未开放解锁，切勿安装来历不明的「免解锁一键 Root」软件；日常虚拟屏和自动化直接用「免 Root 无线调试」即可。",
                ),
                unlockStepsEn = listOf(
                    "Verify whether your exact model is covered by an official manufacturer unlock or deep-testing program.",
                    "If unlocked, proceed directly with Steps 1–4 below to extract, patch, and flash.",
                    "If Bootloader unlock is unavailable, avoid untrusted one-click root apps; use No-root Wireless Debugging instead.",
                ),
                officialLinks = emptyList(),
            )
            else -> BrandRootGuidance(
                brandLabelZh = manufacturer.ifBlank { brand }.ifBlank { "Android 设备" },
                brandLabelEn = manufacturer.ifBlank { brand }.ifBlank { "Android device" },
                policy = UnlockPolicy.GENERIC,
                summaryZh = "按下方 4 步即可完成真机 Root：装管理器 → 提取原厂镜像 → 修补 → USB-OTG 直刷或电脑一键刷入。",
                summaryEn = "Follow the 4 real steps below: install manager -> extract stock image -> patch -> flash via USB-OTG or PC script.",
                unlockStepsZh = listOf(
                    "在「开发者选项」开启「OEM 解锁」和「USB 调试」。",
                    "使用下方「第 2 步」从同版本官方刷机包提取启动镜像，并用「第 1 步」直装 Magisk / KernelSU 修补。",
                    "在「第 4 步」通过 USB-OTG 手机直刷或导出电脑一键刷机包完成 Bootloader 解锁与镜像刷入。",
                ),
                unlockStepsEn = listOf(
                    "Enable OEM unlocking and USB debugging in Developer options.",
                    "Extract the matching stock boot image in Step 2 and patch it with Magisk / KernelSU.",
                    "Unlock and flash via USB-OTG Fastboot or the exported PC script bundle in Step 4.",
                ),
                officialLinks = emptyList(),
            )
        }
    }

    fun buildFastbootCommands(snapshot: DeviceRootSnapshot, patched: PreparedBootImage? = null): List<String> {
        val basePart = patched?.partitionName ?: snapshot.recommendedPartition
        val part = if (snapshot.abPartition && snapshot.activeSlot.startsWith("_")) {
            "$basePart${snapshot.activeSlot}"
        } else {
            basePart
        }
        val imgName = patched?.displayName ?: "patched_$basePart.img"
        return buildList {
            add("# 1. 进入 Fastboot 模式 / Reboot to bootloader")
            add("adb reboot bootloader")
            add("fastboot devices")
            if (snapshot.bootloaderStatus != BootloaderStatus.UNLOCKED) {
                add("# 2. 解锁 Bootloader（会清空手机全部数据！部分品牌需用官方工具）")
                add("fastboot flashing unlock")
            }
            add("# 3. 刷入已修补的镜像到 $part")
            add("fastboot flash $part $imgName")
            add("# 4. 重启手机并回到 Root 助手验证授权")
            add("fastboot reboot")
        }
    }

    fun buildCodexRootPrompt(
        snapshot: DeviceRootSnapshot,
        english: Boolean,
        stock: PreparedBootImage? = null,
        patched: PreparedBootImage? = null,
    ): String {
        val bl = when (snapshot.bootloaderStatus) {
            BootloaderStatus.UNLOCKED -> if (english) "Unlocked" else "已解锁"
            BootloaderStatus.LOCKED -> if (english) "Locked" else "已锁定"
            BootloaderStatus.UNKNOWN -> if (english) "Unknown" else "未知（需在开发者选项或 Fastboot 确认）"
        }
        val slot = if (snapshot.abPartition) {
            if (snapshot.activeSlot.isNotBlank()) "A/B (${snapshot.activeSlot})" else "A/B"
        } else {
            if (english) "Single slot" else "单分区"
        }
        val rootNow = snapshot.suBinaryPath?.let { if (english) "Detected ($it)" else "已检测到 ($it)" }
            ?: if (english) "Not detected" else "未检测到"
        val extra = buildString {
            if (snapshot.gkiKmi.isNotBlank()) append("\n- GKI KMI: ${snapshot.gkiKmi}")
            if (stock != null) append("\n- Extracted stock image: ${stock.downloadsPath} (v${stock.info.headerVersion}, sha256=${stock.info.sha256.take(16)}…)")
            if (patched != null) append("\n- Patched image ready: ${patched.downloadsPath} (v${patched.info.headerVersion}, sha256=${patched.info.sha256.take(16)}…)")
        }
        return if (english) {
            """
            |Help me complete or troubleshoot rooting this exact Android phone safely using official tools:
            |- Device: ${snapshot.manufacturer} ${snapshot.model} (brand: ${snapshot.brand}, codename: ${snapshot.deviceCodename}, hardware: ${snapshot.hardware})
            |- OS: Android ${snapshot.androidRelease} (API ${snapshot.sdkInt}, patch: ${snapshot.securityPatch}, ABI: ${snapshot.abi})
            |- Kernel: ${snapshot.kernelVersion} (GKI 2.0: ${snapshot.isGkiKernel})
            |- Partition: $slot · target: ${snapshot.recommendedPartition}.img
            |- Bootloader: $bl · verifiedbootstate: ${snapshot.verifiedBootState.ifBlank { "unknown" }}
            |- Current root: $rootNow$extra
            |
            |Give me exact ROM download guidance for this build, any device-specific vbmeta/avb caveats, and safe recovery steps if anything fails.
            """.trimMargin()
        } else {
            """
            |请根据这台手机的真实硬件信息，帮我核对并完成安全、官方的 Root 方案（若该机型存在特殊 vbmeta / 解锁限制也请明确指出）：
            |- 机型：${snapshot.manufacturer} ${snapshot.model}（品牌：${snapshot.brand}，代号：${snapshot.deviceCodename}，硬件：${snapshot.hardware}）
            |- 系统：Android ${snapshot.androidRelease}（API ${snapshot.sdkInt}，安全补丁：${snapshot.securityPatch}，架构：${snapshot.abi}）
            |- 内核：${snapshot.kernelVersion}（GKI 2.0：${if (snapshot.isGkiKernel) "是" else "否"}）
            |- 分区与目标镜像：$slot · 建议修补 ${snapshot.recommendedPartition}.img
            |- Bootloader 状态：$bl · verifiedbootstate：${snapshot.verifiedBootState.ifBlank { "未知" }}
            |- 当前 Root 状态：$rootNow$extra
            |
            |请给出：1）当前版本官方全量包的准确获取方式；2）是否需要关闭 vbmeta 校验或注意特定坑点；3）刷入后的验证与救砖还原方案。
            """.trimMargin()
        }
    }
}

internal object LocalAdmin {
    private val locations = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su",
        "/su/bin/su", "/vendor/bin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su",
    )

    private val knownManagerPackages = listOf(
        "com.topjohnwu.magisk" to "Magisk",
        "io.github.huskydg.magisk" to "Kitsune Mask",
        "me.weishu.kernelsu" to "KernelSU",
        "com.rifsxd.ksunext" to "KernelSU Next",
        "me.bmax.apatch" to "APatch",
    )

    fun detect(): String? = locations.firstOrNull { path ->
        val file = File(path)
        file.isFile && file.canExecute()
    }

    fun isPackageInstalled(context: Context, pkg: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
        }
        true
    }.getOrDefault(false)

    fun detectManagers(context: Context): List<String> = knownManagerPackages.mapNotNull { (pkg, label) ->
        if (isPackageInstalled(context, pkg)) label else null
    }

    private fun readSysProp(key: String): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")

    fun probeDevice(app: SolNextApp): DeviceRootSnapshot {
        fun prop(key: String): String {
            val direct = readSysProp(key)
            if (direct.isNotEmpty()) return direct
            if (app.bgHelper.connected.value) {
                val res = app.bgHelper.runShellCommand("getprop $key")
                if (res != null && res.first == 0 && res.second.trim().isNotEmpty()) {
                    return res.second.trim()
                }
            }
            return ""
        }

        val kernel = runCatching { File("/proc/version").readText().lineSequence().firstOrNull()?.trim() }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: System.getProperty("os.version").orEmpty().ifBlank { "unknown" }
        val flashLocked = prop("ro.boot.flash.locked")
        val verifiedBoot = prop("ro.boot.verifiedbootstate")
        val slotSuffix = prop("ro.boot.slot_suffix")
        val abUpdate = prop("ro.build.ab_update").equals("true", ignoreCase = true) || slotSuffix.isNotEmpty()
        val oemAllowed = when (prop("sys.oem_unlock_allowed")) {
            "1" -> true
            "0" -> false
            else -> null
        }
        val devOn = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val usbOn = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)

        // When Wireless Debugging helper (uid=2000) is online, inspect actual block device list for init_boot!
        val initBootBlockHint: Boolean? = if (app.bgHelper.connected.value) {
            runCatching {
                val res = app.bgHelper.runShellCommand("ls /dev/block/by-name 2>/dev/null")
                if (res != null && res.first == 0 && res.second.isNotBlank()) {
                    val names = res.second.lineSequence().map { it.trim() }.toSet()
                    if (names.any { it == "init_boot" || it == "init_boot_a" || it == "init_boot_b" }) true
                    else if (names.any { it == "boot" || it == "boot_a" || it == "boot_b" }) false
                    else null
                } else null
            }.getOrNull()
        } else null

        val gki = RootGuideAdvisor.isGkiKernelVersion(kernel)
        val kmi = RootGuideAdvisor.parseGkiKmi(kernel)
        val recPart = RootGuideAdvisor.detectRecommendedPartition(Build.VERSION.SDK_INT, kernel, initBootBlockHint)
        return DeviceRootSnapshot(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            deviceCodename = Build.DEVICE.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64-v8a" },
            kernelVersion = kernel.take(120),
            gkiKmi = kmi,
            isGkiKernel = gki,
            abPartition = abUpdate,
            activeSlot = slotSuffix,
            recommendedPartition = recPart,
            bootloaderStatus = RootGuideAdvisor.detectBootloaderStatus(flashLocked, verifiedBoot),
            verifiedBootState = verifiedBoot,
            devOptionsEnabled = devOn,
            usbDebuggingEnabled = usbOn,
            oemUnlockAllowed = oemAllowed,
            suBinaryPath = detect(),
            installedManagers = detectManagers(app),
            wirelessHelperOnline = app.bgHelper.connected.value,
        )
    }

    suspend fun backupCurrentBootPartitionViaSu(app: SolNextApp, snapshot: DeviceRootSnapshot): PreparedBootImage =
        withContext(Dispatchers.IO) {
            val su = checkNotNull(detect()) { "未检测到 su" }
            val slot = if (snapshot.abPartition && snapshot.activeSlot.startsWith("_")) snapshot.activeSlot else ""
            val part = snapshot.recommendedPartition
            require(FastbootProtocolClient.isSafeBootPartition("$part$slot")) { "非法分区名称" }
            val safeCodename = snapshot.deviceCodename.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { "android" }
            val tmpOut = File(FirmwareBootWorkbench.workbenchDir(app), "live_backup_${part}${slot}_${safeCodename}.img")
            if (tmpOut.exists()) tmpOut.delete()
            val srcNode = "/dev/block/by-name/$part$slot"
            val proc = ProcessBuilder(su, "-c", "/system/bin/dd if=$srcNode bs=1048576")
                .redirectErrorStream(false)
                .start()
            val ioErr = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val errBuf = StringBuilder()
            val outThread = Thread({
                try {
                    var total = 0L
                    val buf = ByteArray(65536)
                    FileOutputStream(tmpOut).use { fos ->
                        proc.inputStream.use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > BootImageValidator.MAX_BOOT_IMAGE_BYTES) {
                                    ioErr.compareAndSet(null, java.io.IOException("分区体积超过安全上限"))
                                    proc.destroyForcibly()
                                    break
                                }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    ioErr.compareAndSet(null, t)
                }
            }, "root-su-backup-out").apply { isDaemon = true; start() }
            val errThread = Thread({
                runCatching {
                    proc.errorStream.bufferedReader().use { br ->
                        val c = CharArray(1024)
                        while (errBuf.length < 4096) {
                            val n = br.read(c)
                            if (n < 0) break
                            errBuf.append(c, 0, n)
                        }
                    }
                }
            }, "root-su-backup-err").apply { isDaemon = true; start() }
            try {
                proc.outputStream.close()
                val deadlineMs = android.os.SystemClock.elapsedRealtime() + 30_000L
                while (!proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                    ensureActive()
                    if (android.os.SystemClock.elapsedRealtime() > deadlineMs) {
                        throw java.io.IOException("读取 $srcNode 超时")
                    }
                }
                outThread.join(3_000)
                errThread.join(1_000)
                if (outThread.isAlive) {
                    throw java.io.IOException("读取 $srcNode 输出流未在规定时间内结束")
                }
                ioErr.get()?.let { throw it }
                if (proc.exitValue() != 0) {
                    throw java.io.IOException("读取 $srcNode 失败（可能未授予 Root 权限）${errBuf.toString().trim().take(120)}")
                }
                val info = BootImageValidator.inspect(tmpOut)
                    ?: throw java.io.IOException("备份出的文件未通过 ANDROID! 完整引导头校验")
                val dlPath = FirmwareBootWorkbench.saveFileToDownloadsRoot(
                    app, tmpOut, tmpOut.name, "application/octet-stream",
                )
                PreparedBootImage(
                    partitionName = part,
                    displayName = tmpOut.name,
                    localFile = tmpOut,
                    downloadsPath = dlPath,
                    info = info,
                    provenance = BootImageProvenance.LIVE_SU_BACKUP,
                )
            } catch (e: Throwable) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                outThread.join(1_000)
                errThread.join(1_000)
                tmpOut.delete()
                throw e
            } finally {
                proc.destroyForcibly()
            }
        }

    suspend fun read(action: DeviceReading): String = withContext(Dispatchers.IO) {
        val su = checkNotNull(detect())
        val process = ProcessBuilder(su, "-c", "/system/bin/id -u && " + action.command)
            .redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val output = async(Dispatchers.IO) {
                process.inputStream.bufferedReader().use { stream ->
                    val text = StringBuilder()
                    val buf = CharArray(1024)
                    while (text.length < 65536) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        text.append(buf, 0, n)
                    }
                    text.toString()
                }
            }
            val started = android.os.SystemClock.elapsedRealtime()
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                ensureActive()
                check(android.os.SystemClock.elapsedRealtime() - started < 20000)
            }
            val data = output.await()
            check(process.exitValue() == 0 && data.substringBefore('\n').trim() == "0")
            val body = data.substringAfter('\n', "").trim().take(6000)
            if (action == DeviceReading.VERIFY) {
                "uid=0 (root) · 已通过授权\n$body".trim()
            } else {
                body.also { check(it.isNotEmpty()) }
            }
        } finally {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
    }
}

private enum class RootWorkbenchTab(val zh: String, val en: String) {
    OVERVIEW("设备体检", "Overview"),
    PERMANENT("永久 Root", "Permanent"),
    TEMPORARY("临时 Root", "Temp Root"),
    USB_FASTBOOT("USB 直刷 & 救砖", "USB & Unbrick"),
}

private enum class FastbootConfirmAction {
    UNLOCK, TEMP_BOOT, FLASH_PATCHED, FLASH_STOCK, SET_SLOT_A, SET_SLOT_B, GETVAR_ALL, REBOOT, REBOOT_SELF_BOOTLOADER
}

/** Immutable frozen snapshot captured at confirmation time so target/partition/image can never drift. */
private data class PendingFastbootOp(
    val action: FastbootConfirmAction,
    val target: AndroidUsbFastboot.UsbFastbootTarget? = null,
    val deviceInfo: FastbootDeviceInfo? = null,
    val partition: String? = null,
    val image: PreparedBootImage? = null,
)

private fun openTrustedExternalUrl(context: Context, url: String, errorHint: String) {
    val parsed = runCatching { Uri.parse(url) }.getOrNull()
    if (parsed == null || parsed.scheme != "https") {
        Toast.makeText(context, errorHint, Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, parsed).addCategory(Intent.CATEGORY_BROWSABLE))
    }.onFailure {
        Toast.makeText(context, errorHint, Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun MobileSystemTools(
    app: SolNextApp,
    dark: Boolean,
    onDismiss: () -> Unit,
    onPermissions: () -> Unit,
    onDraft: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<DeviceRootSnapshot?>(null) }
    var detail by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf("") }
    var confirmReading by remember { mutableStateOf<DeviceReading?>(null) }
    var confirmFastboot by remember { mutableStateOf<PendingFastbootOp?>(null) }
    var activeTab by remember { mutableStateOf(RootWorkbenchTab.OVERVIEW) }
    var tick by remember { mutableIntStateOf(0) }

    // Real workbench state (strictly separating manifest-verified factory images from unverified archives / live su backups)
    var stockImage by remember { mutableStateOf<PreparedBootImage?>(null) }
    var liveBackupImage by remember { mutableStateOf<PreparedBootImage?>(null) }
    var patchedImage by remember { mutableStateOf<PreparedBootImage?>(null) }
    var extractTargetPart by remember { mutableStateOf<String?>(null) }
    var cachedManagers by remember { mutableStateOf<Map<OfficialRootManager, DownloadedManagerApk>>(emptyMap()) }
    var exportedBundleInfo by remember { mutableStateOf("") }

    // Real USB-OTG Fastboot state (strictly isolated from host device snapshot!)
    var usbTarget by remember { mutableStateOf<AndroidUsbFastboot.UsbFastbootTarget?>(null) }
    var fastbootInfo by remember { mutableStateOf<FastbootDeviceInfo?>(null) }
    var usbPartition by remember { mutableStateOf<String?>(null) }
    var fastbootLog by remember { mutableStateOf("") }

    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val english = activeLang != ai.sol.next.i18n.SolLanguage.ZH_CN && activeLang != ai.sol.next.i18n.SolLanguage.ZH_TW && activeLang != ai.sol.next.i18n.SolLanguage.ZH_HK
    fun t(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, zh, en)

    fun syncUsbPartitionForTarget(info: FastbootDeviceInfo?, img: PreparedBootImage?) {
        if (info == null) {
            usbPartition = null
            return
        }
        val base = img?.partitionName
        usbPartition = if (base != null) info.targetPartitionFor(base) else null
    }

    LaunchedEffect(tick) {
        snapshot = withContext(Dispatchers.IO) { LocalAdmin.probeDevice(app) }
        val cached = withContext(Dispatchers.IO) {
            OfficialRootManager.entries.mapNotNull { mgr ->
                RootManagerInstaller.findCachedApk(app, mgr)?.let { mgr to it }
            }.toMap()
        }
        cachedManagers = cached
    }

    val effectiveExtractPart = extractTargetPart ?: (if (fastbootInfo != null) "init_boot" else snapshot?.recommendedPartition ?: "init_boot")

    val pickStockLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snap = snapshot ?: return@rememberLauncherForActivityResult
        val preferredPart = effectiveExtractPart
        val labelCodename = fastbootInfo?.product?.ifBlank { null } ?: snap.deviceCodename
        busy = true
        statusBanner = t("正在解析官方固件包并提取 $preferredPart 镜像…", "Extracting $preferredPart boot image…")
        scope.launch {
            try {
                val res = FirmwareBootWorkbench.extractStockBootImage(
                    app = app,
                    uri = uri,
                    preferredPartition = preferredPart,
                    deviceCodename = labelCodename,
                    onProgress = { msg -> scope.launch(Dispatchers.Main.immediate) { statusBanner = msg } },
                )
                stockImage = res
                if (patchedImage == null) syncUsbPartitionForTarget(fastbootInfo, res)
                statusBanner = if (res.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY) {
                    t("官方 payload.bin 清单校验通过！${res.partitionName}.img 已保存至 ${res.downloadsPath}", "Verified factory ${res.partitionName}.img -> ${res.downloadsPath}")
                } else {
                    t("已提取 ${res.partitionName}.img 至 ${res.downloadsPath}（容器未含官方清单哈希，请人工核对固件来源）", "Extracted ${res.partitionName}.img -> ${res.downloadsPath} (unverified container; verify firmware source)")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                statusBanner = "${t("提取失败：", "Extraction failed: ")}${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val pickPatchedLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snap = snapshot ?: return@rememberLauncherForActivityResult
        busy = true
        statusBanner = t("正在校验已修补的镜像文件…", "Verifying patched boot image…")
        scope.launch {
            try {
                val res = FirmwareBootWorkbench.importPatchedBootImage(app, uri, snap.recommendedPartition)
                patchedImage = res
                syncUsbPartitionForTarget(fastbootInfo, res)
                statusBanner = t(
                    "修补镜像校验通过（ANDROID! v${res.info.headerVersion} · ${res.info.fileSize / 1024} KB）",
                    "Verified patched image (ANDROID! v${res.info.headerVersion})",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                statusBanner = "${t("镜像校验失败：", "Verification failed: ")}${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val snap = snapshot
    val guidance = remember(snap?.manufacturer, snap?.brand, snap?.model) {
        snap?.let { RootGuideAdvisor.brandGuidance(it.manufacturer, it.brand, it.model) }
    }
    val strategy = remember(snap, patchedImage) {
        snap?.let { RootStrategyAdvisor.plan(it, patchedImage) }
    }
    val fastbootLines = remember(snap, patchedImage) {
        snap?.let { RootGuideAdvisor.buildFastbootCommands(it, patchedImage) }.orEmpty()
    }

    fun scanUsbFastboot() {
        busy = true
        fastbootLog = t("正在扫描 USB-OTG Fastboot 设备…", "Scanning USB-OTG Fastboot devices…")
        scope.launch {
            try {
                val found = AndroidUsbFastboot.findConnectedDevice(context)
                if (found == null) {
                    usbTarget = null
                    fastbootInfo = null
                    fastbootLog = t(
                        "未检测到 Fastboot USB 设备。请将目标手机关机按「电源 + 音量下」进入 Fastboot，并用双头 Type-C / OTG 线连接本机后重试。",
                        "No USB Fastboot device detected. Boot the target phone into Fastboot and connect via USB-C / OTG cable.",
                    )
                    return@launch
                }
                val ok = AndroidUsbFastboot.ensurePermission(context, found.device)
                if (!ok) {
                    fastbootLog = t("未获得 USB 设备授权，请点击允许后重试。", "USB permission denied. Please grant access and retry.")
                    return@launch
                }
                val info = AndroidUsbFastboot.withClient(context, found) { client ->
                    client.probeDeviceInfo()
                }
                usbTarget = found
                fastbootInfo = info
                syncUsbPartitionForTarget(info, patchedImage ?: stockImage)
                fastbootLog = buildString {
                    appendLine(t("已连接 USB-OTG Fastboot 设备：", "Connected USB-OTG Fastboot device:"))
                    appendLine("  product=${info.product.ifBlank { "unknown" }}  serial=${info.serialNo.ifBlank { "—" }}")
                    appendLine("  unlocked=${info.unlocked.ifBlank { "unknown" }}  slot=${info.currentSlot.ifBlank { "A-only" }}")
                    append("  max-download=${info.maxDownloadSize / (1024 * 1024)} MiB")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                usbTarget = null
                fastbootInfo = null
                usbPartition = null
                fastbootLog = "${t("USB Fastboot 探测失败：", "USB Fastboot probe failed: ")}${e.message}"
            } finally {
                busy = false
            }
        }
    }

    fun runUsbFastbootOp(op: PendingFastbootOp) {
        if (op.action == FastbootConfirmAction.REBOOT_SELF_BOOTLOADER) {
            busy = true
            scope.launch(Dispatchers.IO) {
                val res = app.bgHelper.runShellCommand("svc power reboot bootloader || reboot bootloader")
                withContext(Dispatchers.Main) {
                    busy = false
                    statusBanner = if (res != null && res.first == 0) {
                        t("已发送重启进入 Bootloader 指令。", "Rebooting to Bootloader…")
                    } else {
                        t("无线调试触发重启未成功，请手动按「电源 + 音量下」或电脑执行 adb reboot bootloader。", "Could not reboot via helper; use Power+VolDown or adb reboot bootloader.")
                    }
                }
            }
            return
        }
        val target = op.target ?: return
        val maxSize = op.deviceInfo?.maxDownloadSize ?: (256L * 1024L * 1024L)
        busy = true
        scope.launch {
            try {
                val logs = StringBuilder()
                var probedAfterSlotSwitch: FastbootDeviceInfo? = null
                val res = AndroidUsbFastboot.withClient(context, target) { client ->
                    when (op.action) {
                        FastbootConfirmAction.UNLOCK -> {
                            client.flashingUnlock { line ->
                                logs.appendLine("INFO: $line")
                                scope.launch(Dispatchers.Main.immediate) { fastbootLog = logs.toString() }
                            }
                        }
                        FastbootConfirmAction.TEMP_BOOT -> {
                            val img = checkNotNull(op.image) { "缺少试启动镜像" }
                            client.tempBootImage(
                                imageFile = img.localFile,
                                maxDownloadSize = maxSize,
                                onProgress = { sent, total ->
                                    val pct = if (total > 0L) (sent * 100L / total).toInt() else 0
                                    scope.launch(Dispatchers.Main.immediate) {
                                        fastbootLog = "正在通过 USB-OTG 发送试启动镜像… $pct% (${sent / 1024} / ${total / 1024} KB)"
                                    }
                                },
                                onInfo = { logs.appendLine("INFO: $it") },
                            )
                        }
                        FastbootConfirmAction.FLASH_PATCHED -> {
                            val img = checkNotNull(op.image) { "缺少已修补镜像" }
                            val part = checkNotNull(op.partition) { "未选择目标分区" }
                            require(FastbootProtocolClient.basePartitionOf(part) == img.partitionName) {
                                "镜像分区 (${img.partitionName}) 与目标分区 ($part) 不一致，已禁止刷入"
                            }
                            val liveInfo = client.probeDeviceInfo()
                            val confirmedSlot = op.deviceInfo?.currentSlot?.trim()?.removePrefix("_").orEmpty()
                            val liveSlot = liveInfo.currentSlot.trim().removePrefix("_")
                            if (confirmedSlot.isNotEmpty() && !confirmedSlot.equals(liveSlot, ignoreCase = true)) {
                                throw java.io.IOException("设备实时活动槽位 (${liveSlot.ifBlank { "未知/读取失败" }}) 与确认时 (_$confirmedSlot) 不一致，已中止刷入以防错刷槽位")
                            }
                            client.flashBootImage(
                                partition = part,
                                imageFile = img.localFile,
                                maxDownloadSize = maxSize,
                                onProgress = { sent, total ->
                                    val pct = if (total > 0L) (sent * 100L / total).toInt() else 0
                                    scope.launch(Dispatchers.Main.immediate) {
                                        fastbootLog = "正在刷入 $part… $pct% (${sent / 1024} / ${total / 1024} KB)"
                                    }
                                },
                                onInfo = { logs.appendLine("INFO: $it") },
                            )
                        }
                        FastbootConfirmAction.FLASH_STOCK -> {
                            val img = checkNotNull(op.image) { "缺少原厂镜像" }
                            require(img.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY) {
                                "仅允许刷入经 payload.bin 清单 SHA-256 校验通过的官方原厂镜像"
                            }
                            val part = checkNotNull(op.partition) { "未选择目标分区" }
                            require(FastbootProtocolClient.basePartitionOf(part) == img.partitionName) {
                                "原厂镜像分区 (${img.partitionName}) 与目标分区 ($part) 不一致，已禁止刷入"
                            }
                            val liveInfo = client.probeDeviceInfo()
                            val confirmedSlot = op.deviceInfo?.currentSlot?.trim()?.removePrefix("_").orEmpty()
                            val liveSlot = liveInfo.currentSlot.trim().removePrefix("_")
                            if (confirmedSlot.isNotEmpty() && !confirmedSlot.equals(liveSlot, ignoreCase = true)) {
                                throw java.io.IOException("设备实时活动槽位 (${liveSlot.ifBlank { "未知/读取失败" }}) 与确认时 (_$confirmedSlot) 不一致，已中止还原")
                            }
                            client.flashBootImage(
                                partition = part,
                                imageFile = img.localFile,
                                maxDownloadSize = maxSize,
                                onProgress = { sent, total ->
                                    val pct = if (total > 0L) (sent * 100L / total).toInt() else 0
                                    scope.launch(Dispatchers.Main.immediate) {
                                        fastbootLog = "正在救砖还原原厂镜像到 $part… $pct%"
                                    }
                                },
                                onInfo = { logs.appendLine("INFO: $it") },
                            )
                        }
                        FastbootConfirmAction.SET_SLOT_A,
                        FastbootConfirmAction.SET_SLOT_B -> {
                            val nextSlot = if (op.action == FastbootConfirmAction.SET_SLOT_A) "a" else "b"
                            val setRes = client.setActiveSlot(nextSlot) { logs.appendLine("INFO: $it") }
                            if (setRes.ok) {
                                probedAfterSlotSwitch = runCatching { client.probeDeviceInfo() }.getOrNull()
                            }
                            setRes
                        }
                        FastbootConfirmAction.GETVAR_ALL -> client.getAllVars { logs.appendLine(it) }
                        FastbootConfirmAction.REBOOT -> client.reboot()
                        FastbootConfirmAction.REBOOT_SELF_BOOTLOADER -> FastbootResponse(true, "", emptyList())
                    }
                }
                val summary = buildString {
                    if (logs.isNotEmpty()) append(logs)
                    append(if (res.ok) "OKAY ${res.message}".trim() else "FAIL ${res.message}".trim())
                }
                fastbootLog = summary
                if (res.ok && op.action == FastbootConfirmAction.FLASH_PATCHED) {
                    statusBanner = t("已成功刷入 ${op.partition}！请点击「重启手机」开机验证 Root。", "Flashed ${op.partition}! Tap Reboot to verify Root.")
                } else if (res.ok && op.action == FastbootConfirmAction.TEMP_BOOT) {
                    statusBanner = t("⚡ 临时 Root 试启动指令已下发！手机正在内存中启动临时 Root（重启即恢复原厂）。", "Temp Root fastboot boot succeeded! Reboot restores stock.")
                } else if (res.ok && (op.action == FastbootConfirmAction.SET_SLOT_A || op.action == FastbootConfirmAction.SET_SLOT_B)) {
                    val slotName = if (op.action == FastbootConfirmAction.SET_SLOT_A) "a" else "b"
                    val verified = probedAfterSlotSwitch?.takeIf {
                        it.currentSlot.trim().removePrefix("_").equals(slotName, ignoreCase = true)
                    }
                    // Always invalidate stale partition selection; never fabricate slot state if re-probe fails or disagrees!
                    usbPartition = null
                    if (verified != null) {
                        fastbootInfo = verified
                        statusBanner = t("✓ 已切换并实时校验活动槽位为 _$slotName，目标分区已重置，请核对后再操作。", "Verified active slot switch to _$slotName and reset partition selection.")
                    } else {
                        fastbootInfo = null
                        statusBanner = t("⚠ 已发送切换槽位指令，但重新探测到的实时槽位与 _$slotName 不符或读取失败；已锁定刷入，请点击「扫描 USB-OTG 设备」重新确认。", "Slot switch sent, but fresh probe failed or disagreed with _$slotName. Flashing locked; tap Scan USB Fastboot to re-verify.")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                fastbootLog = "${t("USB Fastboot 执行失败：", "Fastboot error: ")}${e.message}"
            } finally {
                busy = false
            }
        }
    }

    BackHandler(onBack = onDismiss)
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .testTag("root-assistant-screen"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                // Sticky Professional Top App Bar + 4-Tab Workbench Strip (never clipped on OneUI/Android 15!)
                Surface(
                    tonalElevation = 2.dp,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    t("Root 助手 Pro", "Root Assistant Pro"),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    t("永久 Root · 零刷写临时 Root · GKI KMI 匹配 · USB-OTG 直刷与救砖", "Permanent & Temp Root · GKI KMI · USB-OTG Fastboot & Unbrick"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = onDismiss) { Text(t("完成", "Done")) }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            RootWorkbenchTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = activeTab == tab,
                                    onClick = { activeTab = tab },
                                    label = { Text(t(tab.zh, tab.en), fontSize = 12.5.sp, fontWeight = if (activeTab == tab) FontWeight.SemiBold else FontWeight.Normal) },
                                )
                            }
                        }
                    }
                }

                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (statusBanner.isNotBlank()) {
                        Surface(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = if (dark) Color(0xFF132A1E) else Color(0xFFEAF7EE),
                            border = BorderStroke(1.dp, if (dark) Color(0xFF238636) else Color(0xFF82D69A)),
                        ) {
                            Text(statusBanner, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    // ══ TAB 1: 设备体检 (Hardware Probe + Smart Strategy + Brand Policy + Post-Root Audit) ══
                    if (activeTab == RootWorkbenchTab.OVERVIEW) {
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(t("本机 Root 环境实时探测", "Live Device & Bootloader Status"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            if (snap == null) {
                                Text(t("正在检测机型、分区表、内核 KMI 与 Bootloader 状态…", "Probing device, partition layout, kernel KMI and bootloader…"))
                            } else {
                                val blText = when (snap.bootloaderStatus) {
                                    BootloaderStatus.UNLOCKED -> t("已解锁（可直接刷入修补镜像或临时 Root）", "Unlocked (ready to flash or temp-boot)")
                                    BootloaderStatus.LOCKED -> t("已锁定（需先解锁 Bootloader）", "Locked (Bootloader unlock required)")
                                    BootloaderStatus.UNKNOWN -> t("系统隐藏（请在开发者选项或 Fastboot 确认）", "Hidden by ROM (check Dev options / Fastboot)")
                                }
                                val blColor = when (snap.bootloaderStatus) {
                                    BootloaderStatus.UNLOCKED -> Color(0xFF1A7F37)
                                    BootloaderStatus.LOCKED -> Color(0xFFB45309)
                                    BootloaderStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                val rootStateText = when {
                                    snap.suBinaryPath != null -> t("已 Root · 检测到 su（${snap.suBinaryPath}）", "Rooted · su detected (${snap.suBinaryPath})")
                                    snap.installedManagers.isNotEmpty() -> t("已装管理器（${snap.installedManagers.joinToString(" / ")}）· 尚未刷入镜像", "Manager installed (${snap.installedManagers.joinToString(" / ")}) · not yet flashed")
                                    else -> t("未 Root（支持永久 Root 或零刷写临时 Root）", "Not rooted (Permanent or Temp Root available)")
                                }
                                RootInfoRow(t("机型 / 代号", "Model / Code"), "${snap.manufacturer} ${snap.model} (${snap.deviceCodename})")
                                RootInfoRow(t("系统 / 补丁", "OS / Patch"), "Android ${snap.androidRelease} (API ${snap.sdkInt}) · ${snap.securityPatch.ifBlank { "—" }} · ${snap.abi}")
                                RootInfoRow(t("Bootloader", "Bootloader"), blText, valueColor = blColor)
                                RootInfoRow(
                                    t("分区 / 目标", "Partition"),
                                    "${if (snap.abPartition) "A/B${snap.activeSlot}" else t("单分区", "A-only")} · ${snap.recommendedPartition}.img",
                                )
                                RootInfoRow(
                                    t("内核 / KMI", "Kernel / KMI"),
                                    buildString {
                                        append(if (snap.isGkiKernel) "GKI 2.0" else t("非 GKI", "Non-GKI"))
                                        if (snap.gkiKmi.isNotBlank()) append(" (${snap.gkiKmi})")
                                        append("\n${snap.kernelVersion}")
                                    },
                                )
                                RootInfoRow(t("Root 状态", "Root status"), rootStateText)
                            }
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(onClick = { tick++; detail = "" }, enabled = !busy) { Text(t("重新检测", "Refresh")) }
                                OutlinedButton(onClick = {
                                    if (snap?.devOptionsEnabled == true) SolRomAdapter.openDeveloperOptionsRoot(context)
                                    else SolRomAdapter.openAboutPhoneSettings(context)
                                }) {
                                    Text(if (snap?.devOptionsEnabled == true) t("开发者选项", "Dev options") else t("开启开发者", "About phone"))
                                }
                                if (snap?.wirelessHelperOnline == true) {
                                    OutlinedButton(
                                        onClick = { confirmFastboot = PendingFastbootOp(FastbootConfirmAction.REBOOT_SELF_BOOTLOADER) },
                                        enabled = !busy,
                                    ) { Text(t("本机进 Fastboot", "Reboot Fastboot")) }
                                }
                                TextButton(onClick = onPermissions) { Text(t("免 Root 无线调试", "No-root ADB")) }
                            }
                        }
                    }

                    // Smart Strategy Recommendation Card (Permanent + Temp Root + GKI KMI)
                    if (strategy != null) {
                        Card(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (dark) Color(0xFF141E2E) else Color(0xFFF0F6FF),
                            ),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(t("智能 Root 方案诊断", "Smart Root Strategy"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                RootInfoRow(t("首选方案", "Recommended"), strategy.recommendedManager.displayName, valueColor = MaterialTheme.colorScheme.primary)
                                RootInfoRow(t("内核匹配", "Kernel Target"), strategy.gkiArtifactHint)
                                RootInfoRow(
                                    t("临时 Root", "Temp Root"),
                                    t(strategy.tempRootModeLabelZh, strategy.tempRootModeLabelEn),
                                    valueColor = if (strategy.tempRootSupported) Color(0xFF1A7F37) else Color(0xFFB45309),
                                )
                                Text(t(strategy.permanentSummaryZh, strategy.permanentSummaryEn), style = MaterialTheme.typography.bodySmall)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { activeTab = RootWorkbenchTab.PERMANENT },
                                        modifier = Modifier.weight(1f),
                                    ) { Text(t("开始永久 Root", "Permanent Root")) }
                                    OutlinedButton(
                                        onClick = { activeTab = RootWorkbenchTab.TEMPORARY },
                                        modifier = Modifier.weight(1f),
                                    ) { Text(t("零刷写临时 Root", "Temp Root")) }
                                }
                            }
                        }
                    }
                    } // end OVERVIEW top

                    // ══ TAB 2: 永久 Root (Step 1 Managers + Step 2 Extract + Step 3 Patch + Anti-Brick Checklist + Step 4B PC Bundle) ══
                    if (activeTab == RootWorkbenchTab.PERMANENT) {
                    // Step 1: Real In-App Official Root Manager Download & Install
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(t("第 1 步 · 应用内直装官方 Root 管理器", "Step 1 · Install Official Root Manager"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                t("直接从官方 GitHub Releases 校验下载并调起系统安装器；支持 Magisk、KernelSU Next、KernelSU 与 APatch。", "Downloads official APKs directly from GitHub Releases (Magisk, KernelSU Next, KernelSU, APatch)."),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OfficialRootManager.entries.forEach { mgr ->
                                val installed = LocalAdmin.isPackageInstalled(context, mgr.packageName)
                                val recommended = strategy?.recommendedManager == mgr
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            buildString {
                                                append(mgr.displayName)
                                                if (recommended) append(t("（本机推荐）", " (Recommended)"))
                                            },
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp,
                                        )
                                        Text(
                                            when (mgr) {
                                                OfficialRootManager.MAGISK -> t("最通用，支持修补 init_boot / boot / 三星 AP", "Universal boot / init_boot / Samsung AP patcher")
                                                OfficialRootManager.KERNELSU_NEXT -> t("新一代 GKI 2.0 内核 Root，强隐蔽性与活跃维护", "Next-gen GKI 2.0 kernel root with strong stealth")
                                                OfficialRootManager.KERNELSU -> t("官方 GKI 2.0 内核级 Root（LKM / GKI 模式）", "Official GKI 2.0 kernel-level root (LKM / GKI)")
                                                OfficialRootManager.APATCH -> t("基于内核补丁的开源方案，支持任意 ARM64 内核", "Open-source kernel patch root for ARM64")
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    if (installed) {
                                        FilledTonalButton(
                                            onClick = {
                                                if (!RootManagerInstaller.launchManagerApp(context, mgr)) {
                                                    Toast.makeText(context, t("请从桌面打开 ${mgr.displayName}", "Open ${mgr.displayName} from launcher"), Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            enabled = !busy,
                                        ) { Text(t("打开", "Open")) }
                                    } else {
                                        val cached = cachedManagers[mgr]?.takeIf { RootManagerInstaller.isValidApkZip(it.file) }
                                        Button(
                                            onClick = {
                                                if (cached != null) {
                                                    val started = RootManagerInstaller.launchSystemInstaller(context, cached.file)
                                                    statusBanner = if (started) {
                                                        t("正在使用已缓存的 ${mgr.displayName} ${cached.versionTag} 安装，请在系统弹窗确认。", "Installing cached ${mgr.displayName} ${cached.versionTag}…")
                                                    } else {
                                                        t("请先开启「允许安装未知应用」，返回后再点「安装」即可离线直装。", "Allow installing unknown apps, then tap Install to resume offline.")
                                                    }
                                                    return@Button
                                                }
                                                busy = true
                                                scope.launch {
                                                    try {
                                                        val dl = RootManagerInstaller.downloadLatestApk(app, mgr) { msg ->
                                                            scope.launch(Dispatchers.Main.immediate) { statusBanner = msg }
                                                        }
                                                        cachedManagers = cachedManagers + (mgr to dl)
                                                        val started = RootManagerInstaller.launchSystemInstaller(context, dl.file)
                                                        statusBanner = if (started) {
                                                            t("已下载 ${mgr.displayName} ${dl.versionTag}，请在系统弹窗确认安装。", "Downloaded ${mgr.displayName} ${dl.versionTag}; confirm Android install.")
                                                        } else {
                                                            t("已缓存 ${mgr.displayName} ${dl.versionTag}！请开启「允许安装未知应用」，返回后再点「安装」即可直接离线安装。", "Cached ${mgr.displayName} ${dl.versionTag}. Allow unknown apps, then tap Install without redownloading.")
                                                        }
                                                    } catch (ce: CancellationException) {
                                                        throw ce
                                                    } catch (e: Exception) {
                                                        statusBanner = "${t("下载失败：", "Download failed: ")}${e.message}"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            enabled = !busy,
                                        ) { Text(if (cached != null) t("安装", "Install") else t("直装", "Get")) }
                                    }
                                }
                            }
                        }
                    }

                    // Step 2: Real On-Device Stock Boot Image Extraction
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(t("第 2 步 · 本机提取原厂启动镜像（免电脑）", "Step 2 · Extract Stock Boot Image On-Device"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                t(
                                    "直接选择手机里下载的同版本官方刷机包（支持小米/一加/Nothing/Pixel 的 payload.bin .zip、Pixel 工厂包、三星 AP_*.tar.md5 的 .lz4、或裸 .img），本助手自动流式提取 ${snap?.recommendedPartition ?: "init_boot"}.img 并校验 ANDROID! 头与 SHA-256。",
                                    "Select your matching official ROM (.zip with payload.bin, Pixel factory zip, Samsung AP_*.tar.md5 .lz4, or raw .img). Extracts and SHA-256 verifies ${snap?.recommendedPartition ?: "init_boot"}.img right on the phone.",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("init_boot", "boot").forEach { candidatePart ->
                                    FilterChip(
                                        selected = effectiveExtractPart == candidatePart,
                                        onClick = { extractTargetPart = candidatePart },
                                        label = { Text(t("优先提取 $candidatePart", "Prefer $candidatePart"), fontFamily = FontFamily.Monospace, fontSize = 11.5.sp) },
                                    )
                                }
                            }
                            Button(
                                onClick = { pickStockLauncher.launch(arrayOf("*/*")) },
                                enabled = snap != null && !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(t("选择官方刷机包 / payload.bin / .tar.md5 提取", "Pick official ROM / payload.bin / .tar.md5"))
                            }
                            if (snap?.suBinaryPath != null) {
                                OutlinedButton(
                                    onClick = {
                                        busy = true
                                        statusBanner = t("正在通过 su 备份当前手机实时启动分区…", "Backing up live boot partition via su…")
                                        scope.launch {
                                            try {
                                                val res = LocalAdmin.backupCurrentBootPartitionViaSu(app, snap)
                                                liveBackupImage = res
                                                statusBanner = t("实时分区备份已保存至 ${res.downloadsPath}（注：已 Root 设备的实时备份包含修补内容，不等同于官方原厂救砖镜像）", "Saved live partition backup -> ${res.downloadsPath} (note: live backup on a rooted phone is not an unmodified factory stock image)")
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (e: Exception) {
                                                statusBanner = "${t("备份失败：", "Backup failed: ")}${e.message}"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(t("备份当前手机实时 ${snap.recommendedPartition} 分区（非原厂救砖包）", "Backup live ${snap.recommendedPartition} partition via su (not factory stock)"))
                                }
                            }
                            liveBackupImage?.let { img ->
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (dark) Color(0xFF2D2212) else Color(0xFFFFF8E6),
                                ) {
                                    Text(
                                        "实时分区备份（非官方原厂提取）：${img.displayName}\n  SHA-256: ${img.info.sha256.take(24)}… · ${img.downloadsPath}",
                                        Modifier.padding(10.dp),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }
                            stockImage?.let { img ->
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                ) {
                                    Text(
                                        buildString {
                                            appendLine("✓ ${img.displayName} (${img.info.fileSize / 1024} KB · ANDROID! v${img.info.headerVersion})")
                                            if (img.info.osVersionText.isNotBlank() || img.info.osPatchLevel.isNotBlank()) {
                                                appendLine("  OS ${img.info.osVersionText} · patch ${img.info.osPatchLevel}")
                                            }
                                            appendLine("  SHA-256: ${img.info.sha256.take(24)}…${if (img.verifiedByManifest) " (payload 清单已校验)" else ""}")
                                            append("  保存位置: ${img.downloadsPath}")
                                        },
                                        Modifier.padding(10.dp),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }
                        }
                    }

                    // Step 3: Patch & Auto-Detect Patched Boot Image
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(t("第 3 步 · 修补镜像并加载校验", "Step 3 · Patch & Load Verified Image"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                t(
                                    "在 Magisk / KernelSU / APatch 中点击「安装 → 选择并修补一个文件」，选中 Downloads/codex-root/ 里的原厂镜像完成修补，然后回来点下方「自动扫描修补镜像」。",
                                    "In Magisk / KernelSU / APatch, tap Install -> Select and Patch a File -> choose the extracted stock image in Downloads/codex-root/, then return and tap Auto-scan.",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        val s = snap ?: return@Button
                                        busy = true
                                        scope.launch {
                                            try {
                                                val found = FirmwareBootWorkbench.scanLatestPatchedInDownloads(app, s.recommendedPartition)
                                                if (found != null) {
                                                    patchedImage = found
                                                    syncUsbPartitionForTarget(fastbootInfo, found)
                                                    statusBanner = t("已自动发现并校验：${found.displayName}", "Auto-detected & verified: ${found.displayName}")
                                                } else {
                                                    statusBanner = t("未在 Downloads 中发现 magisk_patched / kernelsu_patched / apatch_patched 镜像，可手动选择。", "No patched image found in Downloads yet; pick manually.")
                                                }
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = snap != null && !busy,
                                    modifier = Modifier.weight(1f),
                                ) { Text(t("自动扫描修补镜像", "Auto-scan Downloads")) }
                                OutlinedButton(
                                    onClick = { pickPatchedLauncher.launch(arrayOf("*/*")) },
                                    enabled = snap != null && !busy,
                                    modifier = Modifier.weight(1f),
                                ) { Text(t("手动选择 .img", "Pick .img")) }
                            }
                            patchedImage?.let { img ->
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                ) {
                                    Text(
                                        "✓ 就绪：${img.displayName}\n  分区: ${img.partitionName} · ANDROID! v${img.info.headerVersion} · ${img.info.fileSize / 1024} KB\n  临时启动: ${if (img.info.supportsTempBoot) "支持 fastboot boot" else "仅支持 flash 刷入"}\n  SHA-256: ${img.info.sha256.take(28)}…",
                                        Modifier.padding(10.dp),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }
                        }
                    }

                    // Pre-Flight Anti-Brick Safety Checklist
                    if (snap != null) {
                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(t("刷前防变砖 4 项安全核检", "Pre-Flight Anti-Brick Checklist"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                val blOk = snap.bootloaderStatus == BootloaderStatus.UNLOCKED
                                val imgOk = patchedImage != null
                                val partMatch = patchedImage == null || patchedImage!!.partitionName == snap.recommendedPartition
                                val stockReady = stockImage?.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY
                                RootInfoRow(t("1. BL 解锁", "1. Bootloader"), if (blOk) t("✓ 已解锁", "✓ Unlocked") else t("⚠ 未确认解锁（刷前务必解锁）", "⚠ Unlock BL before flashing"), valueColor = if (blOk) Color(0xFF1A7F37) else Color(0xFFB45309))
                                RootInfoRow(t("2. 引导头校验", "2. Boot Header"), if (imgOk) t("✓ ANDROID! 完整通过", "✓ Verified ANDROID! image") else t("待第 3 步加载修补镜像", "Pending Step 3"), valueColor = if (imgOk) Color(0xFF1A7F37) else MaterialTheme.colorScheme.onSurfaceVariant)
                                RootInfoRow(t("3. 分区匹配", "3. Partition"), if (partMatch) t("✓ 与 ${snap.recommendedPartition} 一致", "✓ Matches ${snap.recommendedPartition}") else t("⚠ 镜像为 ${patchedImage?.partitionName}，本机推荐 ${snap.recommendedPartition}", "⚠ Partition mismatch"), valueColor = if (partMatch) Color(0xFF1A7F37) else Color(0xFFB45309))
                                RootInfoRow(t("4. 原厂救砖包", "4. Stock Backup"), if (stockReady) t("✓ 已就绪（payload 清单已校验）", "✓ Factory stock ready") else t("建议第 2 步提取同版本原厂包留底", "Recommended in Step 2"), valueColor = if (stockReady) Color(0xFF1A7F37) else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    } // end PERMANENT part 1

                    // ══ TAB 3: 临时 Root (Zero-Flash fastboot boot Workbench) ══
                    if (activeTab == RootWorkbenchTab.TEMPORARY && snap != null && strategy != null) {
                        Card(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (dark) Color(0xFF14241B) else Color(0xFFEEF9F2),
                            ),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(t("⚡ 零刷写临时 Root（fastboot boot）", "Zero-Flash Temporary Root (fastboot boot)"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                RootInfoRow(
                                    t("本机支持度", "Compatibility"),
                                    t(strategy.tempRootModeLabelZh, strategy.tempRootModeLabelEn),
                                    valueColor = if (strategy.tempRootSupported) Color(0xFF1A7F37) else Color(0xFFB45309),
                                )
                                RootInfoRow(t("内核 KMI", "Kernel KMI"), strategy.gkiArtifactHint)
                                Text(t(strategy.tempRootSummaryZh, strategy.tempRootSummaryEn), style = MaterialTheme.typography.bodySmall)
                            }
                        }

                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(t("临时 Root 实操步骤（重启即恢复原厂）", "Temp Root Steps (100% Stock on Reboot)"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                val tempRootStepCount = maxOf(strategy.tempRootStepsZh.size, strategy.tempRootStepsEn.size)
                                for (idx in 0 until tempRootStepCount) {
                                    val zhStep = strategy.tempRootStepsZh.getOrElse(idx) { strategy.tempRootStepsEn[idx] }
                                    val enStep = strategy.tempRootStepsEn.getOrElse(idx) { zhStep }
                                    Text("${idx + 1}. ${t(zhStep, enStep)}", style = MaterialTheme.typography.bodySmall, lineHeight = 19.sp)
                                }
                                if (strategy.tempRootSupported) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { openTrustedExternalUrl(context, "https://github.com/KernelSU-Next/KernelSU-Next/releases", t("无法打开浏览器", "No browser")) },
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("KernelSU Next GKI", "KernelSU Next GKI"), fontSize = 12.sp) }
                                        OutlinedButton(
                                            onClick = { openTrustedExternalUrl(context, "https://github.com/tiann/KernelSU/releases", t("无法打开浏览器", "No browser")) },
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("KernelSU 官方 GKI", "KernelSU GKI"), fontSize = 12.sp) }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { pickPatchedLauncher.launch(arrayOf("*/*")) },
                                            enabled = !busy,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("加载 boot.img 校验", "Load boot.img")) }
                                        OutlinedButton(
                                            onClick = { activeTab = RootWorkbenchTab.USB_FASTBOOT },
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("去 USB-OTG 试启动", "USB-OTG Boot")) }
                                    }
                                    patchedImage?.let { img ->
                                        val ok = img.info.supportsTempBoot
                                        Surface(
                                            Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (ok) (if (dark) Color(0xFF132A1E) else Color(0xFFEAF7EE)) else (if (dark) Color(0xFF2D2212) else Color(0xFFFFF8E6)),
                                        ) {
                                            Text(
                                                if (ok) {
                                                    t("✓ ${img.displayName} 包含完整内核（${img.info.kernelSize / 1024} KB），已通过 fastboot boot 零刷写临时 Root 校验！", "✓ ${img.displayName} carries a valid kernel (${img.info.kernelSize / 1024} KB) and supports fastboot boot!")
                                                } else {
                                                    t("⚠ ${img.displayName} 属于 ${img.partitionName}（无内核），不能用于 fastboot boot；请加载含内核的 boot.img（如 ${snap.gkiKmi.ifBlank { "GKI" }} boot.img）。", "⚠ ${img.displayName} is ${img.partitionName} (no kernel) and cannot be fastboot booted. Load a kernel-carrying boot.img.")
                                                },
                                                Modifier.padding(10.dp),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        if (ok) {
                                            Button(
                                                onClick = {
                                                    busy = true
                                                    scope.launch {
                                                        try {
                                                            exportedBundleInfo = FirmwareBootWorkbench.exportTempRootBundleToDownloads(app, snap, img)
                                                            statusBanner = t("已导出零刷写临时 Root 专用包（仅含 temp-root-mac-linux.sh / temp-root-windows.bat）至 $exportedBundleInfo", "Exported temp-root-only PC bundle to $exportedBundleInfo")
                                                        } catch (ce: CancellationException) {
                                                            throw ce
                                                        } catch (e: Exception) {
                                                            statusBanner = "${t("导出失败：", "Export failed: ")}${e.message}"
                                                        } finally {
                                                            busy = false
                                                        }
                                                    }
                                                },
                                                enabled = !busy,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) { Text(t("导出电脑一键临时 Root 脚本 (.sh / .bat)", "Export Temp-Root PC Scripts (.sh / .bat)")) }
                                        }
                                    }
                                    if (strategy.tempRootCommands.isNotEmpty()) {
                                        val cmdText = strategy.tempRootCommands.joinToString("\n")
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(t("手动临时 Root 命令", "Manual Temp-Root Commands"), style = MaterialTheme.typography.labelLarge)
                                            TextButton(onClick = {
                                                val cm = context.getSystemService(ClipboardManager::class.java)
                                                cm?.setPrimaryClip(ClipData.newPlainText("fastboot-temp-root", cmdText))
                                                Toast.makeText(context, t("已复制临时 Root 命令", "Temp-root commands copied"), Toast.LENGTH_SHORT).show()
                                            }) { Text(t("复制", "Copy")) }
                                        }
                                        Surface(
                                            Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                        ) {
                                            Text(cmdText, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 17.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ══ TAB 4: USB 直刷 & 救砖 (Real Phone-to-Phone USB-OTG Hardware Fastboot Pro) ══
                    if (activeTab == RootWorkbenchTab.USB_FASTBOOT) {
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(t("USB-OTG 手机直刷 Fastboot Pro（免电脑）", "USB-OTG Hardware Fastboot Pro (No PC)"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                t(
                                    "用双头 Type-C / OTG 线把这台手机连接到进入 Fastboot 模式的待 Root 手机，直接支持 getvar all 诊断、A/B 槽位切换、解锁 BL、零刷写临时 Root、永久刷入与救砖还原。",
                                    "Connect a target Android phone in Fastboot mode via USB-C/OTG cable for getvar all, A/B slot switch, unlock, Temp Root boot, permanent flash & unbrick.",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { scanUsbFastboot() },
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(t("扫描 USB-OTG 设备", "Scan USB Fastboot"))
                                }
                                if (usbTarget != null && fastbootInfo != null) {
                                    OutlinedButton(
                                        onClick = {
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.GETVAR_ALL,
                                                target = usbTarget,
                                                deviceInfo = fastbootInfo,
                                            )
                                        },
                                        enabled = !busy,
                                    ) { Text("getvar all", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                                }
                            }

                            if (usbTarget != null && fastbootInfo != null) {
                                val targetInfo = fastbootInfo!!
                                if (targetInfo.currentSlot.isNotBlank()) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                confirmFastboot = PendingFastbootOp(
                                                    action = FastbootConfirmAction.SET_SLOT_A,
                                                    target = usbTarget,
                                                    deviceInfo = targetInfo,
                                                )
                                            },
                                            enabled = !busy,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("切换槽位 A", "Set Slot A")) }
                                        OutlinedButton(
                                            onClick = {
                                                confirmFastboot = PendingFastbootOp(
                                                    action = FastbootConfirmAction.SET_SLOT_B,
                                                    target = usbTarget,
                                                    deviceInfo = targetInfo,
                                                )
                                            },
                                            enabled = !busy,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(t("切换槽位 B", "Set Slot B")) }
                                    }
                                }
                                val targetSlotOptions = if (targetInfo.currentSlot.isNotBlank()) {
                                    val s = targetInfo.currentSlot.trim().removePrefix("_")
                                    val other = if (s == "a") "b" else "a"
                                    listOf("init_boot_$s", "boot_$s", "init_boot_$other", "boot_$other")
                                } else {
                                    listOf("init_boot", "boot")
                                }
                                // Target-only partition selector chips (derived strictly from USB target slot, never host phone!)
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    targetSlotOptions.forEach { part ->
                                        FilterChip(
                                            selected = usbPartition == part,
                                            onClick = { usbPartition = part },
                                            label = { Text(part, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp) },
                                        )
                                    }
                                }
                                val patchedTargetPart = patchedImage?.let { targetInfo.targetPartitionFor(it.partitionName) }
                                val effectivePatchPart = usbPartition?.takeIf { part ->
                                    patchedImage != null && FastbootProtocolClient.basePartitionOf(part) == patchedImage!!.partitionName
                                } ?: patchedTargetPart
                                val canTempBoot = patchedImage?.info?.supportsTempBoot == true
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.UNLOCK,
                                                target = usbTarget,
                                                deviceInfo = targetInfo,
                                            )
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(t("解锁 BL", "Unlock BL")) }
                                    OutlinedButton(
                                        onClick = {
                                            val img = patchedImage ?: return@OutlinedButton
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.TEMP_BOOT,
                                                target = usbTarget,
                                                deviceInfo = targetInfo,
                                                image = img,
                                            )
                                        },
                                        enabled = !busy && canTempBoot,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(if (canTempBoot) t("⚡ 临时 Root 启动", "Temp Root Boot") else t("仅 boot 支持临时", "boot only")) }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val img = patchedImage ?: return@Button
                                            val part = effectivePatchPart ?: return@Button
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.FLASH_PATCHED,
                                                target = usbTarget,
                                                deviceInfo = targetInfo,
                                                partition = part,
                                                image = img,
                                            )
                                        },
                                        enabled = !busy && patchedImage != null && effectivePatchPart != null,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(t("刷入 ${effectivePatchPart ?: "分区"}", "Flash ${effectivePatchPart ?: "slot"}")) }
                                    OutlinedButton(
                                        onClick = {
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.REBOOT,
                                                target = usbTarget,
                                                deviceInfo = targetInfo,
                                            )
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(t("重启手机", "Reboot")) }
                                }
                                val verifiedFactoryStock = stockImage?.takeIf { it.provenance == BootImageProvenance.VERIFIED_PAYLOAD_FACTORY }
                                if (verifiedFactoryStock != null) {
                                    val stockPart = targetInfo.targetPartitionFor(verifiedFactoryStock.partitionName)
                                    TextButton(
                                        onClick = {
                                            confirmFastboot = PendingFastbootOp(
                                                action = FastbootConfirmAction.FLASH_STOCK,
                                                target = usbTarget,
                                                deviceInfo = targetInfo,
                                                partition = stockPart,
                                                image = verifiedFactoryStock,
                                            )
                                        },
                                        enabled = !busy,
                                    ) { Text(t("救砖：刷回原厂 ${verifiedFactoryStock.partitionName} 到 $stockPart", "Unbrick: Flash stock ${verifiedFactoryStock.partitionName} to $stockPart")) }
                                }
                            }

                            if (fastbootLog.isNotBlank()) {
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                ) {
                                    Text(
                                        fastbootLog,
                                        Modifier.padding(10.dp),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                        lineHeight = 17.sp,
                                    )
                                }
                            }
                        }
                    }
                    } // end USB_FASTBOOT

                    // Step 4B: Verified One-Click PC Flash + Temp-Root + Stock Unbrick Bundle Export (in PERMANENT tab)
                    if (activeTab == RootWorkbenchTab.PERMANENT && snap != null) {
                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(t("第 4 步 B · 导出电脑一键刷机 + 救砖工具包", "Step 4B · Export Verified PC Flash & Restore Bundle"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    t(
                                        "自动在 Downloads/codex-root/ 生成带 SHA-256 完整性校验、机型代号防错刷校验的 Windows (.bat) 与 macOS/Linux (.sh) 一键刷机脚本，并附带原厂救砖脚本。",
                                        "Exports SHA-256 & codename-verified Windows (.bat) and macOS/Linux (.sh) flash + stock-restore scripts to Downloads/codex-root/.",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(
                                    onClick = {
                                        val patched = patchedImage ?: return@Button
                                        busy = true
                                        scope.launch {
                                            try {
                                                exportedBundleInfo = FirmwareBootWorkbench.exportFlashBundleToDownloads(app, snap, patched, stockImage)
                                                statusBanner = t("已导出至 $exportedBundleInfo，数据线连电脑双击运行即可。", "Exported to $exportedBundleInfo")
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (e: Exception) {
                                                statusBanner = "${t("导出失败：", "Export failed: ")}${e.message}"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = patchedImage != null && !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        if (patchedImage != null) t("导出电脑一键刷机 + 救砖包", "Export PC Flash & Unbrick Scripts")
                                        else t("请先在第 3 步加载修补镜像后导出", "Load patched image in Step 3 to export"),
                                    )
                                }
                                if (exportedBundleInfo.isNotBlank()) {
                                    Text("✓ $exportedBundleInfo", style = MaterialTheme.typography.bodySmall, color = Color(0xFF1A7F37))
                                }

                                if (guidance != null && guidance.policy != UnlockPolicy.RESTRICTED && fastbootLines.isNotEmpty()) {
                                    val cmdText = fastbootLines.joinToString("\n")
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(t("手动 Fastboot 命令", "Manual Fastboot commands"), style = MaterialTheme.typography.labelLarge)
                                        TextButton(onClick = {
                                            val cm = context.getSystemService(ClipboardManager::class.java)
                                            cm?.setPrimaryClip(ClipData.newPlainText("fastboot-root", cmdText))
                                            Toast.makeText(context, t("已复制 Fastboot 命令", "Commands copied"), Toast.LENGTH_SHORT).show()
                                        }) { Text(t("复制", "Copy")) }
                                    }
                                    Surface(
                                        Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                    ) {
                                        Text(cmdText, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 17.sp)
                                    }
                                }
                            }
                        }
                    }

                    // Brand Unlock Guidance + Post-Root Audit + Codex Handoff (in OVERVIEW tab)
                    if (activeTab == RootWorkbenchTab.OVERVIEW) {
                    if (snap != null && guidance != null) {
                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    "${t("本机品牌解锁说明：", "Brand unlock policy: ")}${t(guidance.brandLabelZh, guidance.brandLabelEn)}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(t(guidance.summaryZh, guidance.summaryEn), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val unlockStepCount = maxOf(guidance.unlockStepsZh.size, guidance.unlockStepsEn.size)
                                for (idx in 0 until unlockStepCount) {
                                    val zhStep = guidance.unlockStepsZh.getOrElse(idx) { guidance.unlockStepsEn[idx] }
                                    val enStep = guidance.unlockStepsEn.getOrElse(idx) { zhStep }
                                    Text("${idx + 1}. ${t(zhStep, enStep)}", style = MaterialTheme.typography.bodySmall, lineHeight = 19.sp)
                                }
                                (guidance.officialLinks + RootGuideAdvisor.OPEN_SOURCE_TOOLS.last()).forEach { link ->
                                    OutlinedButton(
                                        onClick = { openTrustedExternalUrl(context, link.url, t("无法打开浏览器", "No browser available")) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(t(link.titleZh, link.titleEn)) }
                                }
                            }
                        }
                    }

                    // Step 5: Post-Root Verification & Diagnostics
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(t("第 5 步 · Root 授权验证与只读诊断", "Step 5 · Verify Root Access"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                when {
                                    snap == null -> t("正在检查…", "Checking…")
                                    snap.suBinaryPath != null -> t(
                                        "已检测到 su（${snap.suBinaryPath}）。点下方验证 uid=0、SELinux 状态与 Magisk / KernelSU / APatch 版本。",
                                        "Detected su (${snap.suBinaryPath}). Verify uid=0, SELinux and root framework version below.",
                                    )
                                    else -> t(
                                        "刷入重启并授予本应用 Root 权限后，点上方「重新检测」即可解锁此区域的 Root 验证与分区备份。",
                                        "After flashing, rebooting, and granting su access, tap Refresh above to verify Root.",
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (snap?.suBinaryPath != null) {
                                DeviceReading.entries.forEach { item ->
                                    OutlinedButton(
                                        onClick = { confirmReading = item },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(t(item.zh, item.en)) }
                                }
                            }
                            if (detail.isNotEmpty()) {
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (dark) Color(0xFF0D1117) else Color(0xFFF6F8FA),
                                ) {
                                    Text(detail, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }

                    // Codex AI Handoff
                    Button(
                        onClick = {
                            val current = snap ?: return@Button
                            val basePrompt = RootGuideAdvisor.buildCodexRootPrompt(current, english, stockImage, patchedImage)
                            val combined = if (detail.isNotBlank()) "$basePrompt\n\n$detail" else basePrompt
                            onDraft(combined)
                        },
                        enabled = snap != null && !busy,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(t("发给 Codex 协助排障或查找本机全量包", "Ask Codex for ROM links & troubleshooting"))
                    }
                    } // end OVERVIEW bottom
                    Spacer(Modifier.height(28.dp))
                }
            }
        }

            confirmReading?.let { action ->
                AlertDialog(
                    onDismissRequest = { confirmReading = null },
                    title = { Text(t("允许本次只读 Root 验证？", "Allow this one read-only root check?")) },
                    text = { Text("su -c '/system/bin/id -u && " + action.command + "'") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmReading = null
                            busy = true
                            scope.launch {
                                try {
                                    detail = LocalAdmin.read(action)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    detail = t("未获 Root 授权、命令不可用或已超时。", "Root denied, unavailable, or timed out.")
                                } finally {
                                    busy = false
                                }
                            }
                        }) { Text(t("允许一次", "Allow once")) }
                    },
                    dismissButton = { TextButton(onClick = { confirmReading = null }) { Text(t("取消", "Cancel")) } },
                )
            }

            confirmFastboot?.let { op ->
                val (title, body) = when (op.action) {
                    FastbootConfirmAction.UNLOCK -> t("确认解锁目标设备 Bootloader？", "Unlock target Bootloader?") to
                        t("将执行 fastboot flashing unlock。解锁 Bootloader 会清空目标手机全部数据，请确认已备份并在目标手机屏幕按音量键确认！", "Runs fastboot flashing unlock. This WIPES ALL DATA on the target phone. Confirm on target screen.")
                    FastbootConfirmAction.TEMP_BOOT -> t("确认安全临时试启动修补镜像？", "Temp-boot patched image?") to
                        t("将通过 USB-OTG 执行 fastboot boot ${op.image?.displayName}，仅加载到内存验证不改写闪存分区。", "Runs fastboot boot ${op.image?.displayName} in RAM without modifying flash.")
                    FastbootConfirmAction.FLASH_PATCHED -> t("确认刷入修补镜像到 ${op.partition}？", "Flash patched image to ${op.partition}?") to
                        t("目标设备：${op.deviceInfo?.product ?: "unknown"}\n目标分区：${op.partition}\n镜像文件：${op.image?.displayName}\nSHA-256：${op.image?.info?.sha256?.take(24)}…\n刷入过程中请勿拔掉数据线！", "Target: ${op.deviceInfo?.product}\nPartition: ${op.partition}\nImage: ${op.image?.displayName}\nDo not unplug the USB cable during flashing.")
                    FastbootConfirmAction.FLASH_STOCK -> t("确认刷回原厂镜像救砖？", "Restore stock image to ${op.partition}?") to
                        t("目标设备：${op.deviceInfo?.product ?: "unknown"}\n目标分区：${op.partition}\n原厂镜像：${op.image?.displayName}\nSHA-256：${op.image?.info?.sha256?.take(24)}…", "Flashes verified factory ${op.image?.displayName} back to ${op.partition}.")
                    FastbootConfirmAction.SET_SLOT_A -> t("切换活动槽位至 A？", "Switch active slot to A?") to
                        t("将执行 fastboot set_active a。A/B 救砖切槽后请点击重启验证是否能正常开机。", "Runs fastboot set_active a for A/B slot recovery.")
                    FastbootConfirmAction.SET_SLOT_B -> t("切换活动槽位至 B？", "Switch active slot to B?") to
                        t("将执行 fastboot set_active b。A/B 救砖切槽后请点击重启验证是否能正常开机。", "Runs fastboot set_active b for A/B slot recovery.")
                    FastbootConfirmAction.GETVAR_ALL -> t("读取目标设备全部 Fastboot 变量？", "Read all Fastboot variables?") to
                        t("将执行只读命令 fastboot getvar all，读取分区表、槽位、安全启动与硬件参数。", "Runs read-only fastboot getvar all to inspect bootloader parameters.")
                    FastbootConfirmAction.REBOOT -> t("重启目标手机？", "Reboot target phone?") to
                        t("将执行 fastboot reboot 使目标手机进入系统。", "Executes fastboot reboot.")
                    FastbootConfirmAction.REBOOT_SELF_BOOTLOADER -> t("本机重启进入 Bootloader？", "Reboot this phone to Bootloader?") to
                        t("将通过无线调试让当前手机重启进入 Fastboot / Bootloader 模式，准备连接电脑或另一台手机刷入。", "Reboots this phone into Fastboot/Bootloader mode via Wireless Debugging.")
                }
                AlertDialog(
                    onDismissRequest = { confirmFastboot = null },
                    title = { Text(title) },
                    text = { Text(body) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmFastboot = null
                            runUsbFastbootOp(op)
                        }) { Text(t("确认执行", "Confirm")) }
                    },
                    dismissButton = { TextButton(onClick = { confirmFastboot = null }) { Text(t("取消", "Cancel")) } },
                )
            }
        }
}

@Composable
private fun RootInfoRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(104.dp),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            modifier = Modifier.weight(1f),
        )
    }
}
