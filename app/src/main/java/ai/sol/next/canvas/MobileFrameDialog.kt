// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bridge.MobileFrameApproval
import ai.sol.next.i18n.solTr
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun MobileFrameDialog(approval: MobileFrameApproval, owner: String, model: String) {
    DisposableEffect(approval, owner) {
        val close = approval.bind(owner)
        onDispose { close() }
    }
    val prompt by approval.preview.collectAsState()
    val request = prompt?.takeIf { it.owner == owner } ?: return
    key(request) {
        val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, request) {
            val bitmap = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(request.jpeg, 0, request.jpeg.size,
                    BitmapFactory.Options().apply { inSampleSize = 2 })
            }
            if (bitmap == null) request.decide(false) else value = bitmap.asImageBitmap()
        }
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { request.decide(false) },
            title = { Text(solTr("分享虚拟屏 ${request.index} 的这一帧？", "Share this frame from screen ${request.index}?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(solTr("图片将进入当前 CLI 对话并发送给模型 $model。请检查隐私信息。仅分享这张图片。",
                        "This image will enter the current CLI chat and be sent to $model. Check it for private information before sharing."))
                    image?.let { Image(it, null, Modifier.fillMaxWidth().heightIn(max = 300.dp)) }
                }
            },
            confirmButton = { TextButton({ request.decide(true) }, enabled = image != null) {
                Text(solTr("仅分享这张", "Share once"))
            } },
            dismissButton = { TextButton({ request.decide(false) }) { Text(solTr("拒绝", "Decline")) } },
        )
    }
}
