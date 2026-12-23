// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.*
import ai.sol.next.i18n.solTr
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private enum class KeysMessage { REFRESH, UNCERTAIN, DENIED, INVALID, CONFLICT, REMOVED, GONE, HIDDEN }

@Composable
private fun keysCopy(palette: OrbitPalette, title: String, value: String) {
    val context = LocalContext.current
    val copied = solTr("已复制", "Copied")
    val failed = solTr("复制失败，请重试。", "Could not copy. Try again.")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.ink2, fontSize = 12.sp)
            Text(value, color = palette.ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
        }
        TextButton(onClick = {
            val ok = runCatching {
                checkNotNull(context.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText(title, value))
            }.isSuccess
            if (!ok || Build.VERSION.SDK_INT < 33)
                Toast.makeText(context, if (ok) copied else failed, Toast.LENGTH_SHORT).show()
        }) { Text(solTr("复制", "Copy")) }
    }
}

@Composable
internal fun SolExternalKeysCard(app: SolNextApp, palette: OrbitPalette) {
    val account by app.auth.account.collectAsState()
    val owner = account ?: return
    val client = remember(app, owner) { SolModelServiceClient(app, owner) }
    key(client) { ExternalKeysContent(client, palette) }
}

@Composable
private fun ExternalKeysContent(client: SolModelServiceClient, palette: OrbitPalette) {
    val life = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var listing by remember { mutableStateOf<ExternalKeyList?>(null) }
    var name by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<KeysMessage?>(null) }
    var pending by remember { mutableStateOf<ExternalKeyInfo?>(null) }
    // No SavedState, automatic retries, clipboard reads or rendering secrets in the window tree.
    var issued by remember { mutableStateOf<IssuedExternalKey?>(null) }
    var copied by remember { mutableStateOf(false) }
    fun forget() {
        issued?.close()
        issued = null
        copied = false
    }
    DisposableEffect(client) { onDispose { forget(); client.close() } }
    fun query(createName: String? = null, revoke: ExternalKeyInfo? = null) {
        if (!client.current() || waiting || !expanded || issued != null) return
        waiting = true
        message = null
        pending = null
        val mutation = createName != null || revoke != null
        scope.launch {
            try {
                if (createName != null) {
                    val result = client.createExternalKey(createName)
                    if (!client.current() || !expanded || !life.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        result.close()
                        message = KeysMessage.HIDDEN
                    } else {
                        copied = false
                        issued = result
                    }
                    name = ""
                } else if (revoke != null) {
                    client.revokeExternalKey(revoke.id)
                    message = KeysMessage.REMOVED
                }
                listing = null
                val value = client.externalKeys()
                if (client.current() && expanded) listing = value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure !is ExternalKeyInvalid) listing = null
                message = when (failure) {
                    is ExternalKeyInvalid -> KeysMessage.INVALID
                    is ModelServiceDenied -> KeysMessage.DENIED
                    is ExternalKeyConflict -> KeysMessage.CONFLICT
                    is ExternalKeyNotFound -> KeysMessage.GONE
                    else -> if (mutation && issued == null && message == null) KeysMessage.UNCERTAIN else KeysMessage.REFRESH
                }
            } finally { waiting = false }
        }
    }
    DisposableEffect(life) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (issued != null) message = KeysMessage.HIDDEN
                forget()
                pending = null
            }
            if (event == Lifecycle.Event.ON_RESUME && expanded && !waiting && issued == null) {
                if (message != KeysMessage.HIDDEN) query()
            }
        }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer) }
    }
    if (!client.current()) return
    HorizontalDivider(color = palette.hairline)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(solTr("在电脑和其他应用中使用", "Use on other devices"), color = palette.ink,
                fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(solTr("一次充值，共用余额。按实际用量扣费。", "One balance across devices. Pay for what you use."),
                color = palette.ink2, fontSize = 13.sp)
        }
        TextButton(enabled = !waiting, onClick = {
            expanded = !expanded
            if (expanded) query() else {
                listing = null
                name = ""
                message = null
                pending = null
                forget()
            }
        }) { Text(if (expanded) solTr("收起", "Close") else solTr("接入 API", "Set up API")) }
    }
    if (!expanded) return
    Text(solTr(
        "在支持自定义地址的客户端选择 OpenAI Chat Completions。分别填入下面的地址、模型名和你创建的密钥。客户端自带 /v1 时只填域名。",
        "Choose OpenAI Chat Completions in a client with a custom endpoint. Enter the URL, model and your new key. If the client adds /v1, omit it here."
    ), color = palette.ink2, fontSize = 13.sp)
    keysCopy(palette, "Base URL", SolExternalKeys.BASE_URL)
    keysCopy(palette, solTr("模型名", "Model"), SolExternalKeys.MODEL)
    HorizontalDivider(color = palette.hairline)
    val current = listing
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("API Keys" + (current?.let { "   " + it.keys.size + " / " + it.limit } ?: ""),
            Modifier.weight(1f), color = palette.ink, fontWeight = FontWeight.Medium)
        TextButton(enabled = !waiting, onClick = { query() }) { Text(solTr("刷新列表", "Refresh keys")) }
    }
    if (waiting) LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue)
    message?.let {
        Text(when (it) {
            KeysMessage.DENIED -> solTr("请确认已登录并核实充值状态，再刷新列表。", "Check sign-in and top-up status, then refresh.")
            KeysMessage.INVALID -> solTr("请填写 1 至 32 个可见字符，勿粘贴密钥。", "Enter 1–32 visible characters. Never use a key as its name.")
            KeysMessage.CONFLICT -> solTr("已处理或已达上限，刷新后查看。", "Already processed or at the limit. Refresh to check.")
            KeysMessage.GONE -> solTr("该密钥已不存在，请刷新。", "This key no longer exists. Refresh to check.")
            KeysMessage.REMOVED -> solTr("密钥已撤销。", "Key revoked.")
            KeysMessage.HIDDEN -> solTr("离开页面后密钥已隐藏。未保存时请撤销并重新创建。", "The key was hidden when you left. If unsaved, revoke it and create a new one.")
            KeysMessage.UNCERTAIN -> solTr("操作结果待核实。先刷新列表，未保存的密钥请撤销后重新创建。", "Check the list before retrying. Revoke any unsaved key first.")
            KeysMessage.REFRESH -> solTr("暂时无法更新列表，请刷新。", "Could not load your keys. Refresh to try again.")
        }, color = palette.ink2, fontSize = 13.sp)
    }
    if (current != null) {
        if (!current.eligible) {
            Text(solTr("首次充值核实到账后可创建密钥。已到账可稍后刷新，体验额度可在手机内使用。",
                "Keys unlock after your first verified top-up. Refresh shortly if credited. Trial credit works in the app."),
                color = palette.ink2, fontSize = 13.sp)
        } else if (current.keys.size < current.limit) {
            OutlinedTextField(value = name, onValueChange = {
                if (it.codePointCount(0, it.length) <= 32 && it.none { ch -> ch.isISOControl() }) name = it
            }, singleLine = true, enabled = !waiting, modifier = Modifier.fillMaxWidth(),
                label = { Text(solTr("用途，例如我的电脑", "Name, e.g. My laptop")) })
            Button(modifier = Modifier.fillMaxWidth(), enabled = !waiting && name.isNotBlank() && !name.trim().startsWith("sk-"),
                onClick = { query(createName = name.trim()) }) {
                Text(solTr("创建独立密钥", "Create API key"))
            }
        } else {
            Text(solTr("已达到上限，撤销不用的密钥可腾出名额。", "Revoke an unused key to make room."),
                color = palette.ink2, fontSize = 13.sp)
        }
        current.keys.forEach { item ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.name, color = palette.ink, fontWeight = FontWeight.Medium)
                    Text("••••" + item.suffix + "  ·  " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(item.createdAtMs)),
                        color = palette.ink2, fontSize = 12.sp)
                }
                TextButton(enabled = !waiting, onClick = { pending = item }) { Text(solTr("撤销", "Revoke")) }
            }
        }
    }
    Text(solTr("每个工具单独创建密钥。它可消耗你的余额，请勿发到群聊、截图或公开仓库。",
        "Use a separate key per tool. Anyone with it can spend your balance. Keep it out of chats, screenshots and public repositories."),
        color = palette.ink2, fontSize = 12.sp)
    pending?.let { item ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(solTr("撤销此密钥？", "Revoke this key?")) },
            text = { Text(item.name + "  ••••" + item.suffix + "\n" + solTr("使用它的工具将无法发起新请求。手机对话和其他密钥不受影响。",
                "Clients with this key will lose access. Your phone and other keys will keep working.")) },
            confirmButton = { TextButton(enabled = !waiting, onClick = { query(revoke = item) }) {
                Text(solTr("确认撤销", "Revoke"), color = MaterialTheme.colorScheme.error)
            } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(solTr("取消", "Cancel")) } })
    }
    issued?.let { secret ->
        val context = LocalContext.current
        val failed = solTr("未能复制，请重新确认账号状态。", "Unable to copy. Check the account.")
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false, dismissOnBackPress = false),
            onDismissRequest = {},
            title = { Text(solTr("现在保存密钥", "Save your key now")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(secret.name + "  ••••" + secret.suffix)
                    Text(solTr("仅此一次可以复制。关闭窗口或切到后台后将无法再次查看。请粘贴到可信工具的 API Key 栏。",
                        "Copy it now. Closing or leaving the app hides the key permanently. Paste it in a trusted API Key field."))
                }
            },
            confirmButton = { Button(onClick = {
                val ok = runCatching {
                    check(client.current() && issued === secret && life.currentState == Lifecycle.State.RESUMED)
                    val clip = ClipData.newPlainText("API Key", secret.key)
                    if (Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                }.isSuccess
                if (ok) copied = true else Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
            }) { Text(if (copied) solTr("已复制，再复制", "Copy again") else solTr("复制密钥", "Copy key")) } },
            dismissButton = { TextButton(onClick = { if (!copied) message = KeysMessage.HIDDEN; forget() }) {
                Text(if (copied) solTr("完成", "Done") else solTr("放弃保存", "Discard"))
            } },
        )
    }
}
