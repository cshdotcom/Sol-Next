// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.BuildConfig
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.settings.SolSettingsStore
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class ReadingState(val shown: Boolean, val read: Set<String>, val saved: Set<String>)

/** Pass the stable account uid, never a login timestamp. The app decides when onboarding is safe to show. */
@Composable
internal fun MobileTipsHost(
    accountId: String,
    isDark: Boolean,
    manualOpen: Boolean,
    autoEligible: Boolean,
    onDismiss: () -> Unit,
    onNavigate: (String) -> Unit,
) {
    if (accountId.isBlank()) return
    val context = LocalContext.current.applicationContext
    val owner = remember(accountId) { SolSettingsStore.modelReviewId(accountId) }
    val build = BuildConfig.VERSION_CODE
    key(owner, build) {
        val prefs = remember(context) { context.getSharedPreferences("mobile_tips", Context.MODE_PRIVATE) }
        val shownKey = mobileTipsShownKey(owner, build)
        val readKey = "$owner.read"
        val savedKey = "$owner.saved"
        var library by remember { mutableStateOf<ReadingState?>(null) }
        var presented by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(prefs) {
            library = withContext(Dispatchers.IO) {
                ReadingState(
                    prefs.getBoolean(shownKey, false),
                    prefs.getStringSet(readKey, emptySet()).orEmpty().toSet(),
                    prefs.getStringSet(savedKey, emptySet()).orEmpty().toSet(),
                )
            }
        }
        val state = library
        if (state != null && (presented || mobileTipsShouldOpen(owner, autoEligible, state.shown, manualOpen))) {
            fun close() {
                presented = false
                onDismiss()
            }
            val lang = LocalSolLanguage.current
            val english = lang != SolLanguage.ZH_CN && lang != SolLanguage.ZH_TW
            val articles = remember(english) { mobileTipsCatalog(english) }
            var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
            var category by rememberSaveable { mutableStateOf("all") }
            var query by rememberSaveable { mutableStateOf("") }
            val selected = articles.find { it.id == selectedId }
            val results = remember(articles, query, category, state.read, state.saved) {
                filterMobileTips(articles, query, category, state.saved, state.read)
            }
            val listState = rememberLazyListState()
            LaunchedEffect(query, category) { if (selectedId == null) listState.scrollToItem(0) }
            fun toggleSave(id: String) {
                val current = library ?: return
                val updated = if (id in current.saved) current.saved - id else current.saved + id
                library = current.copy(saved = updated)
                prefs.edit().putStringSet(savedKey, updated).apply()
            }
            Dialog(
                onDismissRequest = {
                    when {
                        selectedId != null -> selectedId = null
                        query.isNotEmpty() -> query = ""
                        else -> close()
                    }
                },
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            ) {
                // Persist only after the dialog has successfully entered composition. Opening the
                // assistant manually counts too, so it won't pop up again when setup completes.
                DisposableEffect(Unit) {
                    presented = true
                    val current = library
                    if (current != null && !current.shown) {
                        prefs.edit().putBoolean(shownKey, true).apply()
                        library = current.copy(shown = true)
                    }
                    onDispose { }
                }
                val ui = remember(english, isDark) { TipsStyle(english, isDark) }
                MaterialTheme(colorScheme = ui.scheme) {
                    Box(Modifier.fillMaxSize().background(ui.bg).windowInsetsPadding(WindowInsets.safeDrawing)
                        .imePadding().testTag("mobile-tips"), contentAlignment = Alignment.TopCenter) {
                        Column(Modifier.widthIn(max = 740.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (selected != null) {
                                    TextButton(onClick = { selectedId = null }) { Text(ui.t("返回", "Back")) }
                                    Spacer(Modifier.weight(1f))
                                    TipsBookmark(selected.id in state.saved, selected.title, ui) { toggleSave(selected.id) }
                                } else {
                                    Text(ui.t("玩机助手", "Tips"), Modifier.weight(1f).semantics { heading() },
                                        fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = ui.ink)
                                }
                                TextButton(onClick = ::close, modifier = Modifier.testTag("mobile-tips-close")) {
                                    Text(ui.t("完成", "Done"), fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (selected != null) {
                                LaunchedEffect(selected.id) {
                                    val current = library ?: return@LaunchedEffect
                                    if (selected.id !in current.read) {
                                        val updated = current.read + selected.id
                                        library = current.copy(read = updated)
                                        prefs.edit().putStringSet(readKey, updated).apply()
                                    }
                                }
                                key(selected.id) {
                                    TipsDetail(selected, ui) { close(); onNavigate(selected.action.route) }
                                }
                            } else {
                                val focus = LocalFocusManager.current
                                LazyColumn(
                                    Modifier.fillMaxSize(), state = listState,
                                    contentPadding = PaddingValues(bottom = 28.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    item("search") {
                                        TextField(
                                            value = query, onValueChange = { query = it }, singleLine = true,
                                            modifier = Modifier.fillMaxWidth().testTag("mobile-tips-search"),
                                            placeholder = { Text(ui.t("搜索技巧、功能或步骤", "Search tips and features")) },
                                            leadingIcon = { TipsSearchIcon(ui.secondary) },
                                            trailingIcon = if (query.isEmpty()) null else ({
                                                TextButton(onClick = { query = "" }) { Text(ui.t("清除", "Clear")) }
                                            }),
                                            shape = RoundedCornerShape(16.dp),
                                            colors = TextFieldDefaults.colors(
                                                focusedContainerColor = ui.card, unfocusedContainerColor = ui.card,
                                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                                                focusedTextColor = ui.ink, unfocusedTextColor = ui.ink,
                                            ),
                                        )
                                    }
                                    item("sections") {
                                        val groups = listOf(
                                            "all" to ui.t("全部", "All"), "new" to ui.t("本次更新", "What’s new"),
                                            "saved" to ui.t("收藏", "Saved"), "unread" to ui.t("未读", "Unread"),
                                        ) + TipsSection.entries.map { it.name to ui.t(it.zh, it.en) }
                                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            groups.forEach { (id, label) ->
                                                val active = id == category
                                                Box(Modifier.clip(CircleShape)
                                                    .background(if (active) ui.accent else ui.card)
                                                    .selectable(active, role = Role.Tab) {
                                                        focus.clearFocus()
                                                        category = id
                                                    }.heightIn(min = 48.dp).padding(horizontal = 17.dp),
                                                    contentAlignment = Alignment.Center) {
                                                    Text(label, fontWeight = FontWeight.Medium,
                                                        color = if (active) ui.scheme.onPrimary else ui.ink, fontSize = 14.sp)
                                                }
                                            }
                                        }
                                    }
                                    if (category == "all" && query.isBlank()) {
                                        item("featured") {
                                            TipsFeature(ui) { focus.clearFocus(); category = "new" }
                                        }
                                    }
                                    item("total") {
                                        val total = articles.count { it.id in state.read }
                                        Text(
                                            if (category == "all" && query.isBlank())
                                                ui.t("技巧集  ·  已读 $total / ${articles.size}", "Guides  ·  $total of ${articles.size} read")
                                            else ui.t("找到 ${results.size} 篇技巧", "${results.size} tips"),
                                            Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                                            color = ui.secondary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    if (results.isEmpty()) {
                                        item("empty") {
                                            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text(when {
                                                    query.isNotBlank() -> ui.t("试试缩短关键词，或切换到全部分类。", "Try a shorter search or check all categories.")
                                                    category == "saved" -> ui.t("点技巧旁的书签，稍后在这里查看。", "Tap a bookmark to save a tip here.")
                                                    else -> ui.t("你已读完所有技巧。", "You’ve read all the tips.")
                                                }, color = ui.secondary)
                                                TextButton(onClick = { focus.clearFocus(); category = "all"; query = "" }) {
                                                    Text(ui.t("查看全部", "Show all"))
                                                }
                                            }
                                        }
                                    }
                                    items(results, key = { "tip." + it.id }) { article ->
                                        TipsRow(article, ui, article.id in state.read, article.id in state.saved,
                                            onOpen = { focus.clearFocus(); selectedId = article.id },
                                            onSave = { toggleSave(article.id) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private class TipsStyle(val english: Boolean, val dark: Boolean) {
    fun t(zh: String, en: String) = if (english) en else zh
    val scheme = if (dark) darkColorScheme(primary = Color(0xFFACC7FF), onPrimary = Color(0xFF082D61))
        else lightColorScheme(primary = Color(0xFF1658C0), onPrimary = Color.White)
    val bg = if (dark) Color(0xFF101318) else Color(0xFFF2F4F8)
    val card = if (dark) Color(0xFF20252D) else Color.White
    val ink = if (dark) Color(0xFFF3F6FB) else Color(0xFF172032)
    val secondary = if (dark) Color(0xFFB3BFCE) else Color(0xFF526173)
    val accent = scheme.primary
}

@Composable
private fun TipsFeature(ui: TipsStyle, onClick: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.linearGradient(listOf(Color(0xFF102F6B), Color(0xFF234DAD), Color(0xFF3D479E))))
        .clickable(role = Role.Button, onClick = onClick).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("codex go  ·  ${BuildConfig.VERSION_NAME}", color = Color(0xFFD4E5FF), fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Text(ui.t("本次更新", "What’s new"), color = Color.White, fontSize = 26.sp,
                    lineHeight = 32.sp, fontWeight = FontWeight.Bold)
            }
            MobileTipsArt("featured", Modifier.size(92.dp))
        }
        Text(ui.t("在桌面布局里查文件、开终端。用语音继续和 Codex 聊天，或和 Skydive 一起看屏。",
            "Search files and open a terminal in desktop layout. Talk to Codex or share a screen with Skydive."),
            color = Color(0xFFE5EDFF), fontSize = 15.sp, lineHeight = 22.sp)
        Spacer(Modifier.height(14.dp))
        Text(ui.t("查看新功能  →", "Explore updates  →"), color = Color.White, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TipsRow(
    article: TipsArticle, ui: TipsStyle, read: Boolean, saved: Boolean, onOpen: () -> Unit, onSave: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(ui.card).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(role = Role.Button, onClick = onOpen)
            .testTag("mobile-tips-${article.id}").padding(start = 12.dp, top = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            MobileTipsArt(article.id, Modifier.size(56.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(ui.t(article.section.zh, article.section.en) + if (read) ui.t("  ·  已读", "  ·  Read") else "",
                    color = if (read) ui.secondary else ui.accent, fontSize = 12.sp, lineHeight = 16.sp)
                Text(article.title, color = ui.ink, fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(article.summary, color = ui.secondary, fontSize = 14.sp, lineHeight = 20.sp)
            }
        }
        TipsBookmark(saved, article.title, ui, onSave)
    }
}

@Composable
private fun TipsBookmark(saved: Boolean, title: String, ui: TipsStyle, onSave: () -> Unit) {
    val label = if (saved) ui.t("取消收藏", "Remove bookmark") else ui.t("收藏", "Bookmark")
    IconToggleButton(checked = saved, onCheckedChange = { onSave() },
        modifier = Modifier.size(48.dp).semantics { contentDescription = "$label · $title" }) {
        Canvas(Modifier.size(24.dp)) {
            val w = size.width
            val path = Path().apply {
                moveTo(.22f*w, .16f*w)
                lineTo(.78f*w, .16f*w)
                lineTo(.78f*w, .86f*w)
                lineTo(.5f*w, .67f*w)
                lineTo(.22f*w, .86f*w)
                close()
            }
            if (saved) drawPath(path, ui.accent)
            drawPath(path, if (saved) ui.accent else ui.secondary, style = Stroke(1.8.dp.toPx(), join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun TipsSearchIcon(ink: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        drawCircle(ink, .29f*w, Offset(.42f*w, .42f*w), style = Stroke(2.dp.toPx()))
        drawLine(ink, Offset(.64f*w,.64f*w), Offset(.9f*w,.9f*w), 2.dp.toPx(), StrokeCap.Round)
    }
}

@Composable
private fun TipsDetail(article: TipsArticle, ui: TipsStyle, navigate: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 28.dp)
        .semantics { paneTitle = article.title }, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(ui.card).padding(12.dp),
            contentAlignment = Alignment.Center) {
            MobileTipsArt(article.id, Modifier.size(130.dp))
        }
        Text(article.title, Modifier.semantics { heading() }, color = ui.ink, fontSize = 26.sp,
            lineHeight = 33.sp, fontWeight = FontWeight.Bold)
        Text(article.summary, fontSize = 16.sp, lineHeight = 24.sp, color = ui.secondary)
        article.steps.forEachIndexed { index, instruction ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.sizeIn(minWidth = 30.dp, minHeight = 30.dp).background(ui.accent.copy(alpha = .13f), CircleShape)
                    .padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                    Text((index+1).toString(), fontWeight = FontWeight.Bold, color = ui.accent)
                }
                Text(instruction, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 25.sp, color = ui.ink)
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(ui.card).padding(16.dp)) {
            Text(ui.t("试一试", "Try this"), color = ui.accent, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(article.example, color = ui.ink, fontSize = 16.sp, lineHeight = 24.sp)
            TextButton(onClick = { clipboard.setText(AnnotatedString(article.example)); copied = true },
                modifier = Modifier.align(Alignment.End).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(if (copied) ui.t("已复制", "Copied") else ui.t("复制示例", "Copy example"))
            }
        }
        Button(onClick = navigate, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .testTag("mobile-tips-open-${article.action.route}")) {
            Text(ui.t(article.action.zh, article.action.en), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
    }
}
