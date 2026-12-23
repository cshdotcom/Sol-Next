// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.i18n.solTr
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private const val CHATGPT_PACKAGE = "com.openai.chatgpt"
private const val DOT_ENTRY = "https://chatgpt.com/dots/"
private const val DOT_GUIDE = "https://learn.chatgpt.com/docs/dots/getting-started"
private const val REMOTE_GUIDE = "https://learn.chatgpt.com/docs/remote-connections"
private const val PLAY_PAGE = "https://play.google.com/store/apps/details?id=com.openai.chatgpt"

private enum class ConnectionHelp { FIND_DOTS, INSTALL, GUIDE }

private fun Context.openOfficialIntent(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: RuntimeException) {
    false
}

private fun officialPage(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))
    .addCategory(Intent.CATEGORY_BROWSABLE)

// All targets are fixed. Never forward a caller intent, a pairing code or any local account data.
private fun Context.openOfficialApp(dot: Boolean): ConnectionHelp? {
    if (dot && openOfficialIntent(officialPage(DOT_ENTRY).setPackage(CHATGPT_PACKAGE))) return null
    val launcher = runCatching { packageManager.getLaunchIntentForPackage(CHATGPT_PACKAGE)?.component }
        .getOrNull()?.takeIf { it.packageName == CHATGPT_PACKAGE }
    if (launcher != null && openOfficialIntent(Intent.makeMainActivity(launcher))) {
        return if (dot) ConnectionHelp.FIND_DOTS else null
    }
    val store = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.openai.chatgpt"))
        .setPackage("com.android.vending")
    if (openOfficialIntent(store) || openOfficialIntent(officialPage(PLAY_PAGE))) return null
    return ConnectionHelp.INSTALL
}

@Composable
internal fun OfficialConnectionsDialog(dot: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val guide = if (dot) DOT_GUIDE else REMOTE_GUIDE
    var help by remember(dot) { mutableStateOf<ConnectionHelp?>(null) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(16.dp).widthIn(max = 440.dp).fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = colors.surface,
            contentColor = colors.onSurface,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (dot) solTr("创建自己的 Dot", "Create your own Dot")
                        else solTr("连接电脑", "Connect a computer"),
                        modifier = Modifier.weight(1f).semantics { heading() },
                        fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(onClick = onClose) { Text(solTr("关闭", "Close")) }
                }
                Text(
                    if (dot) solTr(
                        "在官方 ChatGPT 里创建和管理 Dot。可用模型由官方决定。",
                        "Create and manage your Dot in the official ChatGPT app. ChatGPT determines which models are available.",
                    ) else solTr(
                        "从 Mac 或 Windows 电脑开始配对。远程访问可使用电脑上的文件和工具，请只授权自己的设备。",
                        "Start on your Mac or Windows PC. Remote access can use files and tools on the computer. Only authorize your own devices.",
                    ),
                    color = colors.onSurfaceVariant, fontSize = 14.sp, lineHeight = 21.sp,
                )
                if (dot) {
                    ConnectionStep(1, solTr("新建和自定义", "Create and customize"), solTr(
                        "打开官方 ChatGPT 手机 App，进入 Dots，按引导取名并自定义外观。手机网页不支持创建。",
                        "Open Dots in the ChatGPT mobile app. Follow the introduction to choose a name and appearance. Mobile web is unsupported.",
                    ))
                    ConnectionStep(2, solTr("选择工具", "Choose tools"), solTr(
                        "在 Dot 的个人资料中选择需要的插件，逐项确认权限。也可以先跳过。",
                        "Choose plugins in your Dot’s profile and review each permission. You can skip this step.",
                    ))
                    ConnectionStep(3, solTr("可选 · 授权电脑", "Optional · Connect your computer"), solTr(
                        "在电脑端 ChatGPT 里打开 Dot 的个人资料，选择连接电脑，按提示授权。使用时让电脑保持在线并打开 ChatGPT。",
                        "In the ChatGPT desktop app, open your Dot’s profile and choose to connect your computer. Review the prompts, then keep the computer online with ChatGPT open.",
                    ))
                } else {
                    ConnectionStep(1, solTr("在电脑上设置", "Set up on desktop"), solTr(
                        "在 ChatGPT 桌面版打开「设置」→「连接」→「控制这台 Mac 或 PC」，点「设置」或「添加」，完成验证并保持电脑在线。",
                        "Open ChatGPT on the computer. Go to Settings → Connections → Control this Mac or PC. Choose Set up or Add, complete verification and keep the computer online.",
                    ))
                    ConnectionStep(2, solTr("用手机扫码", "Scan with your phone"), solTr(
                        "用手机系统相机扫描桌面显示的二维码。在官方 ChatGPT 中确认使用同一个账号和工作区，完成所需的身份验证。",
                        "Scan the desktop QR code with your phone’s camera. In ChatGPT, confirm the same account and workspace and complete any requested verification.",
                    ))
                    ConnectionStep(3, solTr("选择这台电脑", "Choose the computer"), solTr(
                        "配对完成后，在手机 ChatGPT 的 Codex 或 Remote 中选择这台电脑。找不到入口时请检查应用更新和工作区权限。",
                        "After pairing, select the host in Codex or Remote in the mobile app. If neither appears, check for updates and workspace permissions.",
                    ))
                }
                HorizontalDivider(color = colors.outlineVariant)
                Text(
                    solTr(
                        "登录和授权由官方应用处理。此处不会传送模型配置、密钥、配对码或剪贴板内容。未安装 ChatGPT 时将前往 Google Play。",
                        "ChatGPT handles sign-in and authorization. This guide sends no model settings, keys, pairing codes or clipboard data. If ChatGPT is missing, the button opens Google Play.",
                    ),
                    color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 18.sp,
                )
                Button(onClick = { help = context.openOfficialApp(dot) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (dot) solTr("在 ChatGPT 中打开 Dots", "Open Dots in ChatGPT")
                        else solTr("打开官方 ChatGPT", "Open ChatGPT"))
                }
                OutlinedButton(
                    onClick = { help = if (context.openOfficialIntent(officialPage(guide))) null else ConnectionHelp.GUIDE },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(solTr("查看官方说明", "Read the official guide")) }
                help?.let { reason ->
                    Text(
                        when (reason) {
                            ConnectionHelp.FIND_DOTS -> solTr(
                                "请在 ChatGPT 中手动打开 Dots。若没有入口，请确认账号已开放该功能。",
                                "Open Dots manually in ChatGPT. If it’s missing, check availability for your account.",
                            )
                            ConnectionHelp.INSTALL -> solTr(
                                "无法打开商店或浏览器。请在其他设备上查看 OpenAI 发布的 ChatGPT 安装页。",
                                "No store or browser opened. Visit OpenAI’s ChatGPT listing on another device.",
                            ) + "\n" + PLAY_PAGE
                            ConnectionHelp.GUIDE -> solTr(
                                "无法打开浏览器。请在电脑浏览器中输入以下地址。",
                                "No browser opened. Enter this address on your computer.",
                            ) + "\n" + guide
                        },
                        color = colors.onSurface, fontSize = 13.sp, lineHeight = 20.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionStep(number: Int, title: String, description: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = CircleShape, color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
            Box(Modifier.defaultMinSize(26.dp, 26.dp).padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
                Text(number.toString(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
            Text(description, color = colors.onSurfaceVariant, fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
}
