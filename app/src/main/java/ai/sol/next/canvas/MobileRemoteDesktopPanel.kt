// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolDesktopCodingSheet
import ai.sol.next.bridge.SolDesktopWorkbench
import ai.sol.next.bridge.remoteDesktopColors
import ai.sol.next.github.SolGitHubSheet
import ai.sol.next.i18n.solTr
import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private enum class RemoteSurface { START, CONSOLE, WORKBENCH, GITHUB, CHATGPT, DOT }

/** Never instantiate the desktop bridge (which resumes saved connections)
 * when the user is only looking at the guide or opening ChatGPT. */
@Composable
internal fun MobileRemoteDesktopPanel(app: SolNextApp, dark: Boolean, paired: Boolean, close: () -> Unit) {
    // The chat appearance can differ from Android's theme. Keep the guide,
    // nested dialogs and action labels on the same surface and color scheme.
    val colors = remember(dark) { remoteDesktopColors(dark) }
    MaterialTheme(colorScheme = colors) {
        Surface(modifier = Modifier.fillMaxSize()) {
            RemoteDesktopContent(app, dark, paired, close)
        }
    }
}

@Composable
private fun RemoteDesktopContent(app: SolNextApp, dark: Boolean, paired: Boolean, close: () -> Unit) {
    var screen by remember(paired) { mutableStateOf(if (paired) RemoteSurface.CONSOLE else RemoteSurface.START) }
    var draft by remember { mutableStateOf("") }
    val home = { screen = RemoteSurface.START }
    val unavailable = solTr("无法启动系统语音输入，请使用键盘麦克风", "Voice input unavailable. Use the keyboard microphone.")
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
            if (!text.isNullOrEmpty()) {
                draft = text
                screen = RemoteSurface.WORKBENCH
            }
        }
    }
    val dictate: () -> Unit = {
        runCatching {
            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
        }.onFailure { Toast.makeText(app, unavailable, Toast.LENGTH_SHORT).show() }
    }
    BackHandler { if (screen == RemoteSurface.START) close() else home() }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = 620.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(solTr("连接电脑", "Connect a computer"), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = close) { Text(solTr("返回对话", "Back to chat")) }
        }
        Text(solTr("在 Codex Go 中工作", "Work in Codex Go"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(solTr(
            "先在自己的电脑上启动兼容的 sol-bridge v2，选定项目和允许的操作。电脑需保持在线。",
            "Start a compatible sol-bridge v2 on your own computer. Choose a project and permissions, then keep it online."
        ), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = { screen = RemoteSurface.CONSOLE }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(solTr("配对电脑与终端", "Pair or open the terminal"))
        }
        OutlinedButton(onClick = { draft = ""; screen = RemoteSurface.WORKBENCH }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(solTr("远程工作台 · 项目与 Git", "Remote workspace and Git"))
        }
        Text(solTr(
            "在配对页粘贴电脑生成的 solbridge://v2 链接，或选择二维码图片。只使用自己电脑显示的内容，不要把链接发到聊天里。已配对的设备可在终端切换或解除配对。",
            "Paste the solbridge://v2 link from your own computer or choose its QR image. Keep the link out of chat. Switch or unpair computers in the terminal."
        ), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(solTr(
            "远程操作受电脑端授权限制。配对不代表在线，请先确认目标电脑、目录和连接状态，再发送任务。",
            "Computer permissions still apply. Verify the selected computer, folder and online status before sending a task."
        ), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Text(solTr("通过官方 ChatGPT 连接", "Connect through ChatGPT"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        OutlinedButton(onClick = { screen = RemoteSurface.CHATGPT }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(solTr("ChatGPT 远程连接", "ChatGPT remote access"))
        }
        OutlinedButton(onClick = { screen = RemoteSurface.DOT }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(solTr("查看 Dot 设置", "Set up Dot"))
        }
    }
    // Handoffs open an editable draft in the reviewed workflow. No command is
    // submitted by opening a panel, importing a link, or receiving GitHub text.
    when (screen) {
        RemoteSurface.START -> Unit
        RemoteSurface.CHATGPT, RemoteSurface.DOT -> OfficialConnectionsDialog(screen == RemoteSurface.DOT, home)
        RemoteSurface.CONSOLE -> SolDesktopCodingSheet(app, dark, home,
            onOpenGitHub = { screen = RemoteSurface.GITHUB }, onStartVoiceForCode = dictate)
        RemoteSurface.WORKBENCH -> SolDesktopWorkbench(app, dark, home,
            onOpenGitHub = { screen = RemoteSurface.GITHUB }, onStartVoice = dictate, initialDraft = draft)
        RemoteSurface.GITHUB -> SolGitHubSheet(app, dark, home, onHandoffToDesktopCli = { value ->
            draft = value
            screen = RemoteSurface.WORKBENCH
        })
    }
}
