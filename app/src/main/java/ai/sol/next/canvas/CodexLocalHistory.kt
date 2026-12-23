/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.LongTextPages
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.ui.theme.SolIcons
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class HistoryThread(
    val id: String,
    val title: String,
    val turns: List<SolConversationStore.PersistedTurn>,
)

@Composable
internal fun CodexLocalHistory(
    app: SolNextApp,
    dark: Boolean,
    onDismiss: () -> Unit,
    onQuote: (String) -> Unit,
) {
    val account by app.auth.account.collectAsState()
    val owner = remember(app, account?.uid) { app.archiveOwnerKey() }
    val threads by app.conversations.threads.collectAsState()
    val history = remember(owner, threads) {
        threads.mapNotNull { thread ->
            // One device thread can contain turns from different accounts, including its title.
            val mine = thread.turns.filter { it.ownerKey == owner &&
                (it.intentText.isNotBlank() || it.replyText.isNotBlank()) }
            val first = mine.firstOrNull() ?: return@mapNotNull null
            val title = thread.title.takeIf { mine.size == thread.turns.size && it.isNotBlank() }
                ?: first.intentText.ifBlank { first.replyText }.trim().lineSequence().first().take(48)
            HistoryThread(thread.id, title, mine)
        }.sortedByDescending { it.turns.last().createdAtMs }
    }
    var query by remember(owner) { mutableStateOf("") }
    var selected by remember(owner) { mutableStateOf<String?>(null) }
    val detail = history.firstOrNull { it.id == selected }
    val results = remember(history, query) { history.filter { it.title.contains(query.trim(), ignoreCase = true) } }
    val date = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA) }
    val listState = rememberLazyListState()
    val surface = if (dark) Color(0xFF202020) else Color.White
    val ink = if (dark) Color(0xFFF4F4F4) else Color(0xFF191919)
    val muted = ink.copy(alpha = .65f)
    val rule = ink.copy(alpha = .1f)
    Dialog(
        onDismissRequest = { if (detail == null) onDismiss() else selected = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = ink) else lightColorScheme(primary = ink)) {
            Surface(
                modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight(.9f),
                shape = RoundedCornerShape(22.dp), color = surface, contentColor = ink,
            ) {
                Column(Modifier.imePadding()) {
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (detail != null) IconButton(onClick = { selected = null }) {
                            Icon(SolIcons.Back, "返回历史列表")
                        }
                        Text(detail?.title ?: "codex go 本机历史", Modifier.weight(1f).padding(start = 8.dp),
                            fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = onDismiss) { Icon(SolIcons.Close, "关闭历史") }
                    }
                    if (detail == null) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            placeholder = { Text("搜索对话标题") }, singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            trailingIcon = {
                                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                    Icon(SolIcons.Close, "清空搜索")
                                }
                            },
                        )
                        if (results.isEmpty()) {
                            Text(if (history.isEmpty()) "当前账号暂无本机对话" else "没有匹配的对话",
                                Modifier.padding(20.dp), color = muted)
                        }
                        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState,
                            contentPadding = PaddingValues(16.dp)) {
                            items(results, key = { it.id }) { item ->
                                Row(Modifier.fillMaxWidth().clickable { selected = item.id }.padding(vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(date.format(Date(item.turns.last().createdAtMs)) + " · " + item.turns.size + " 轮",
                                            color = muted, fontSize = 12.sp)
                                    }
                                    Icon(SolIcons.Chevron, null, tint = muted)
                                }
                                HorizontalDivider(color = rule)
                            }
                        }
                    } else {
                        val messages = remember(detail) {
                            detail.turns.flatMap { listOf("我" to it.intentText, "codex go" to it.replyText) }
                                .filter { it.second.isNotBlank() }
                                .map { (role, text) -> Triple(role, text, LongTextPages(text)) }
                        }
                        HorizontalDivider(color = rule)
                        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp)) {
                            messages.forEach { (role, text, pages) ->
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(role, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = muted)
                                        TextButton(onClick = {
                                            if (app.archiveOwnerKey() == owner) onQuote(text)
                                            onDismiss()
                                        }) { Text("引用到草稿", fontSize = 13.sp) }
                                    }
                                }
                                items(pages.count) { index ->
                                    Text(pages.page(index), fontSize = 15.sp, lineHeight = 23.sp)
                                }
                                item { HorizontalDivider(Modifier.padding(top = 14.dp), color = rule) }
                            }
                        }
                    }
                }
            }
        }
    }
}
