package ai.sol.next.bridge

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DesktopGitReviewPanel(
    text: String, language: String, sideBySide: Boolean, canDraft: Boolean,
    onDraft: (String) -> Unit, raw: @Composable () -> Unit,
) {
    fun l(zh: String, en: String, ru: String) = when (language.substringBefore('-')) {
        "zh" -> zh
        "ru" -> ru
        else -> en
    }
    val result by produceState<DesktopGitReview.Report?>(null, text) {
        value = null
        value = withContext(Dispatchers.Default) { DesktopGitReview.parse(text) }
    }
    val report = result
    if (report == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    if (report.files.isEmpty()) { raw(); return }
    var filter by remember(text) { mutableStateOf("") }
    var fileIndex by remember(text) { mutableIntStateOf(0) }
    var showRaw by remember(text) { mutableStateOf(false) }
    val matches = remember(report, filter) { report.filter(filter) }
    val selected = if (fileIndex in matches) fileIndex else matches.firstOrNull()
    val colors = MaterialTheme.colorScheme
    val fileLabel = l("文件", "Files", "Файлы")
    val total = if (report.exact) "  +${report.added}  −${report.removed}" else ""
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("$fileLabel  ${matches.size}/${report.files.size}$total", Modifier.weight(1f),
            fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
        TextButton({ showRaw = !showRaw }) {
            Text(if (showRaw) l("按文件", "By file", "По файлам") else l("原始回执", "Raw reply", "Исходный текст"))
        }
    }
    if (showRaw) { raw(); return }
    if (report.clipped) Text(l("回执不完整，以下仅统计已收到的行。","Partial reply. Counts include received lines only.",
        "Получен неполный ответ. Учтены только видимые строки."), color=colors.error, style=MaterialTheme.typography.bodySmall)
    OutlinedTextField(filter, { filter = it }, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("git-filter"),
        label = { Text(l("按路径或状态筛选","Filter by path or status","Путь или статус")) })
    if (selected == null) {
        Text(l("没有匹配文件","No matching files","Файлов не найдено"))
        return
    }
    key(filter) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 188.dp).testTag("git-file-list")) {
            items(matches.size, key = { matches[it] }) { position ->
                val index = matches[position]
                val change = report.files[index]
                Row(Modifier.fillMaxWidth().background(if (selected == index) colors.secondaryContainer else Color.Transparent)
                    .clickable { fileIndex = index }.padding(horizontal = 10.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (change.status.isNotBlank()) Text(change.status, color = colors.primary, fontFamily = FontFamily.Monospace)
                    Text(change.path, Modifier.weight(1f), fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (change.added != null && change.removed != null)
                        Text("+${change.added}  −${change.removed}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
    key(selected, report) {
        val file = report.files[selected]
        var part by remember { mutableStateOf<Int?>(null) }
        val chosen = part?.let { file.hunks.getOrNull(it) }
        SelectionContainer { Text(file.path, fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        if (file.hunks.isNotEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { FilterChip(part == null, { part = null }, { Text(l("整个文件","Whole file","Весь файл")) }) }
                items(file.hunks.size) { number ->
                    FilterChip(part == number, { part = number },
                        { Text("#${number + 1}  ${file.hunks[number].range}") },
                        modifier = Modifier.testTag("git-hunk-$number"))
                }
            }
            val chunks = chosen?.let { listOf(it) } ?: file.hunks
            val rows = remember(chunks) { chunks.flatMap { h ->
                listOf(DesktopGitReview.Line(null, null, h.header)) + h.rows
            } }
            if (sideBySide) Row(Modifier.fillMaxWidth()) {
                Text(l("修改前","Before","До"),Modifier.weight(1f),fontWeight=FontWeight.Medium)
                Text(l("修改后","After","После"),Modifier.weight(1f),fontWeight=FontWeight.Medium)
            }
            key(part,sideBySide) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 365.dp).testTag("git-patch")) {
                    items(rows.size) { index -> DesktopReviewLine(rows[index], sideBySide) }
                }
            }
        } else {
            if (file.metadata.isNotBlank()) SelectionContainer {
                Text(file.metadata.take(1800), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
            Text(l("此回执只有文件信息。读取 Diff 可查看电脑返回的代码段。","File information only. Read diff to inspect available hunks.",
                "Получены только сведения о файле. Запросите diff для просмотра фрагментов."),
                style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
        }
        Button(enabled = canDraft, modifier = Modifier.fillMaxWidth().testTag("git-review-draft"),
            onClick = { onDraft(DesktopGitReview.brief(file,part,language)) }) {
            Text(if (part == null) l("将文件摘要加入草稿","Add file summary to draft","Добавить файл в черновик")
                 else l("将选中代码段摘要加入草稿","Add selected hunk to draft","Добавить фрагмент в черновик"))
        }
    }
}

@Composable
private fun DesktopReviewLine(row: DesktopGitReview.Line, split: Boolean) {
    val mark = row.raw.firstOrNull()
    val shade = when (mark) {
        '+' -> Color(0x2230AB77)
        '-' -> Color(0x24DB5555)
        '@' -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color.Transparent
    }
    val old = row.old?.toString().orEmpty()
    val new = row.new?.toString().orEmpty()
    val raw = row.raw.take(1600) + if (row.raw.length > 1600) "…" else ""
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace)
    Row(Modifier.fillMaxWidth().background(shade).padding(vertical = 3.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (old.isEmpty() && new.isEmpty()) Text(raw, style = style)
        else if (split) {
            Text(if (old.isBlank()) "" else "$old  ${raw.drop(1)}", Modifier.weight(1f), style = style)
            Text(if (new.isBlank()) "" else "$new  ${raw.drop(1)}", Modifier.weight(1f), style = style)
        } else {
            Text(old.padStart(3), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(new.padStart(3), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(raw, Modifier.weight(1f), style = style)
        }
    }
}
