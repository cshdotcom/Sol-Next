package ai.sol.next.personal

import ai.sol.next.canvas.orbit.WorkPanel
import ai.sol.next.canvas.orbit.WorkSection
import ai.sol.next.canvas.orbit.WorkTabs
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Accepts only rule values. No live action, notification handle or save callback crosses this boundary. */
@Composable
internal fun SolDutyReplayPanel(
    saved: List<SolDutyDesk.Rule>,
    edited: List<SolDutyDesk.Rule>?,
    mine: String,
    onSamplesChanged: (String) -> Unit,
) {
    val lang = LocalSolLanguage.current.code.substringBefore('-')
    fun t(zh: String, en: String, ru: String) = when (lang) {
        "en" -> en
        "ru" -> ru
        else -> SolLabels.show(zh)
    }
    val colors = MaterialTheme.colorScheme
    val example = remember(lang) { SolDutyReplay.example(lang) }
    // Keep a pasted batch in memory while viewing the isolated demonstration.
    var demo by remember(saved, edited, lang) { mutableStateOf(false) }
    var demoSamples by remember(example) { mutableStateOf(example.samples) }
    val samples = if (demo) demoSamples else mine
    val old = if (demo) remember(example) { SolDutyDesk.parseRules(example.before) } else saved
    val new = if (demo) remember(example) { SolDutyDesk.parseRules(example.after) } else edited
    val valid = remember(samples) { SolDutyReplay.fits(samples) }
    val oldLabel = if (demo) t("示例原规则","Original example","Исходный пример")
        else t("已保存","Saved","Сохранено")
    val newLabel = if (demo) t("示例新规则","Revised example","Новый пример")
        else t("编辑中","Edited","После правки")
    val ready = valid && samples.isNotBlank() && new != null
    var report by remember(old, new, samples, demo) { mutableStateOf<SolDutyReplay.Report?>(null) }
    LaunchedEffect(old, new, samples, demo) {
        if (!ready) return@LaunchedEffect
        delay(140)
        report = withContext(Dispatchers.Default) { SolDutyReplay.compare(old, new, samples) }
    }
    WorkSection(t("批量回放","Replay messages","Проверка сообщений"), report?.rows?.size)
    WorkPanel(Modifier.testTag("sol-duty-replay")) {
        Text(t("每行一条。只在本机对照规则，不发消息，不写入会话。",
            "One message per line. Checks run offline. Nothing is sent or added to a chat.",
            "По сообщению в строке. Проверка на устройстве без отправки и записи в чат."),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        if (demo) {
            Text(t("示例独立运行，不会替换你的规则和样本。",
                "This example leaves your rules and messages intact.",
                "Пример не изменит ваши правила и сообщения."),
                style = MaterialTheme.typography.bodyMedium, color = colors.primary)
        } else {
            Text("$oldLabel  ${old.size}   →   $newLabel  ${new?.size ?: "—"}",
                style = MaterialTheme.typography.titleSmall, color = colors.primary)
        }
        OutlinedTextField(
            value = samples, onValueChange = { if (demo) demoSamples = it else onSamplesChanged(it) },
            label = { Text(t("粘贴测试消息","Paste sample messages","Вставьте сообщения")) },
            minLines = 3, maxLines = 6, shape = RoundedCornerShape(15.dp),
            isError = !valid, modifier = Modifier.fillMaxWidth().testTag("sol-duty-samples"),
        )
        if (new != null && new.isEmpty() && !demo) Text(
            t("上方没有新规则，将按空白规则对照。","No rules above. Comparing with an empty rule set.",
                "Нет новых правил. Сравнение с пустым списком."),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        if (!valid) Text(t("每批最多 200 条、32,000 字符，请分批粘贴。",
            "Up to 200 messages and 32,000 characters per batch.",
            "До 200 сообщений и 32 000 символов за раз."), color = colors.error)
        if (new == null) Text(t("请先检查规则格式。最多 50 条，每条答复不超过 500 字。",
            "Check the rules above. Use up to 50 rules and 500 characters per reply.",
            "Проверьте формат. До 50 правил и 500 символов в ответе."), color = colors.error)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = { if (!demo) demoSamples = example.samples; demo = !demo },
                modifier = Modifier.weight(1f, fill = false).testTag("sol-duty-demo"),
            ) {
                Text(if (demo) t("返回我的规则","Back to my rules","Мои правила")
                    else t("试跑 6 条示例","Try 6 examples","6 примеров"))
            }
            if (samples.isNotBlank()) TextButton(onClick = { if (demo) demoSamples = "" else onSamplesChanged("") }) {
                Text(t("清空","Clear","Очистить"))
            }
        }
        if (ready && report == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    val result = report ?: return
    val count = result.rows.size
    val drafts = result.drafts
    val changed = result.changed
    val human = result.human
    val conflicts = result.conflicts
    val unmatched = result.unmatched
    WorkPanel(Modifier.testTag("sol-duty-replay-summary"), toned = true) {
        Text(t("$count 条中有 $changed 条变化","$changed of $count changed","Изменилось $changed из $count"),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(t("新规则可拟稿 $drafts 条，未命中 $unmatched 条。$human 条需人工处理，其中 $conflicts 条冲突。",
            "New rules yield $drafts drafts and $unmatched unmatched. $human need review, including $conflicts conflicts.",
            "Черновиков — $drafts, без совпадений — $unmatched. Вручную — $human, из них конфликтов — $conflicts."),
            style = MaterialTheme.typography.bodyMedium)
    }
    var tab by remember(result) { mutableIntStateOf(0) }
    WorkTabs(listOf(t("全部","All","Все"), t("有变化","Changed","Изменения"),
        t("冲突","Conflicts","Конфликты"), t("需人工","Review","Вручную"),
        t("未命中","Unmatched","Нет совпадений")), tab) { tab = it }
    val rows = remember(result, tab) {
        result.rows.filter { when (tab) {
            1 -> it.changed
            2 -> it.conflict
            3 -> it.human
            4 -> it.unmatched
            else -> true
        } }
    }
    if (rows.isEmpty()) {
        Text(t("没有符合条件的样本。","No matching samples.","Подходящих примеров нет."),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        return
    }
    // The sheet already scrolls vertically. Bound the number of composed previews per page.
    val pageSize = 6
    var page by remember(result, tab) { mutableIntStateOf(0) }
    val pages = (rows.size + pageSize - 1) / pageSize
    if (pages > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton({ page-- }, enabled = page > 0) { Text(t("上一页","Previous","Назад")) }
        Text("${page + 1} / $pages", style = MaterialTheme.typography.labelLarge)
        TextButton({ page++ }, enabled = page + 1 < pages) { Text(t("下一页","Next","Далее")) }
    }
    rows.drop(page * pageSize).take(pageSize).forEach { row ->
        WorkPanel(Modifier.testTag("sol-duty-sample-${row.line}")) {
            Text("${row.line}  ·  " + if (row.changed) t("有变化","Changed","Изменено")
                else t("不变","Unchanged","Без изменений"),
                style = MaterialTheme.typography.labelLarge, color = if (row.changed) colors.primary else colors.onSurfaceVariant)
            Text(row.sample ?: t("敏感内容已隐藏","Sensitive sample hidden","Содержимое скрыто"),
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            listOf(oldLabel to row.saved, newLabel to row.edited).forEachIndexed { index, (label, hit) ->
                if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                val status = when (hit.preview.status) {
                    "draft" -> t("命中","Matched","Совпадение")
                    "ambiguous" -> t("规则冲突，转人工","Conflict, review required","Конфликт, проверить вручную")
                    "human" -> if (hit.blockedInput) t("转人工","Review required","Вручную")
                        else t("答复需人工核对","Review the reply","Проверить ответ")
                    else -> t("未命中","Unmatched","Нет совпадений")
                }
                val keywords = hit.keywords.joinToString(" / ")
                Text(listOf(label, status, keywords).filter { it.isNotEmpty() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        hit.preview.status in setOf("ambiguous", "human") -> colors.error
                        index == 1 -> colors.primary
                        else -> colors.onSurfaceVariant
                    })
                hit.preview.draft?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}
