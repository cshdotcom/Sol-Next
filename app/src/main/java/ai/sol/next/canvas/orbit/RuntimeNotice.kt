// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.os.SolRuntimeInstall.Step
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun RuntimeNotice(connect: (() -> Unit)?, ink: Color) {
    val context = LocalContext.current
    val install = (context.applicationContext as SolNextApp).runtimeInstall
    val state by install.status.collectAsState()
    if (state.step == Step.HIDDEN) return
    if (ai.sol.next.os.SolRuntimeInstall.bundled) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (state.step == Step.BUSY) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(14.dp), color = ink, strokeWidth = 1.5.dp,
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(state.text, Modifier.weight(1f), color = ink, fontSize = 13.sp)
            if (state.step == Step.RETRY) TextButton(onClick = { install.prepare(manual = true) }) {
                Text(ai.sol.next.i18n.solTr("重试", "Retry"))
            }
        }
        return
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) install.prepare(source = it)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (connect == null && state.step == Step.CONNECT) "${ai.sol.next.agentDisplayName} + Termux" else state.text, Modifier.weight(1f), color = ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        when (state.step) {
            Step.CONNECT -> if (connect != null) TextButton(onClick = connect) { Text("连接 GitHub") }
            Step.RETRY, Step.WAIT -> TextButton(onClick = { install.prepare(manual = true) }) {
                Text(if (state.step == Step.WAIT) "立即下载" else "重试")
            }
            Step.READY -> TextButton(onClick = { install.requestInstall(context) }) { Text(ai.sol.next.i18n.solTr("安装组件", "Install component")) }
            else -> Unit
        }
        if (state.step in setOf(Step.CONNECT, Step.RETRY, Step.WAIT)) {
            TextButton(onClick = { open.launch(arrayOf("*/*")) }) { Text(ai.sol.next.i18n.solTr("导入组件", "Import component")) }
        }
    }
}
