// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.kernel.MobileDiagnostics
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun MobileDiagnosticsDialog(app: SolNextApp, uid: String?, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = solTr("诊断日志", "Diagnostics")
    val unavailable = solTr("分享未完成，请重新打开日志后再试。", "Could not share. Reopen diagnostics and try again.")
    var preview by remember(uid) { mutableStateOf<String?>(null) }
    var busy by remember(uid) { mutableStateOf(false) }
    var confirm by remember(uid) { mutableStateOf(false) }
    LaunchedEffect(uid) { preview = MobileDiagnostics.preview(app, uid) }
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text(solTr("清空本机诊断日志？", "Clear diagnostics on this device?")) },
            text = { Text(solTr("仅清空当前账号的记录，聊天内容会保留。", "Only this account’s records will be cleared. Chats are kept.")) },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    MobileDiagnostics.clear(app, uid)
                    preview = MobileDiagnostics.preview(app, uid)
                    busy = false
                    confirm = false
                }
            }) { Text(solTr("清空", "Clear")) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(solTr("取消", "Cancel")) } })
        return
    }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(solTr("最近 7 天的错误和恢复记录仅保存在本机。分享前请核对下方内容。", "Errors and recovery events from the last 7 days stay on this device. Review the contents before sharing."))
                val text = preview
                if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (text.isEmpty()) Text(solTr("暂无诊断记录", "No diagnostic records"))
                else SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !preview.isNullOrEmpty() && !busy, onClick = {
                val reviewed = preview ?: return@TextButton
                busy = true
                scope.launch {
                    try {
                        val send = MobileDiagnostics.share(app, uid, reviewed)
                        if (send == null || app.auth.account.value?.uid != uid ||
                            runCatching { context.startActivity(Intent.createChooser(send, title)) }.isFailure) {
                            Toast.makeText(context, unavailable, Toast.LENGTH_SHORT).show()
                        }
                    } finally { busy = false }
                }
            }) { Text(solTr("分享日志", "Share log")) }
        },
        dismissButton = {
            Row {
                if (!preview.isNullOrEmpty()) TextButton(onClick = { confirm = true }, enabled = !busy) {
                    Text(solTr("清空", "Clear"))
                }
                TextButton(onClick = dismiss) { Text(solTr("关闭", "Close")) }
            }
        })
}
