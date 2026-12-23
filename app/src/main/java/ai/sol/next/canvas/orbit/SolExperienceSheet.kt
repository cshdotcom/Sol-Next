package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.frontier.SolWorldModelEngine
import ai.sol.next.i18n.solTr
import ai.sol.next.os.DeviceExecution
import ai.sol.next.os.PhoneLearningProfile
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun SolExperienceSheet(app: SolNextApp, onDismiss: () -> Unit) {
    val account by app.auth.account.collectAsState()
    key(account?.uid) {
        val profile = remember(app) { app.deviceExecution.currentProfile() }
        val ready by produceState(false, profile) {
            profile.ready.await()
            value = true
        }
        OrbitWorkSheet(onDismiss) {
            Column(
                Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    WorkHeading(solTr("影子预演与经验", "Rehearsal & experience"), OrbitIconKind.BRAIN, Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text(solTr("关闭", "Close")) }
                }
                if (ready) ExperienceContent(app.deviceExecution, profile)
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ExperienceContent(execution: DeviceExecution, profile: PhoneLearningProfile) {
    val stats by profile.model.snapshot.collectAsState()
    val error by profile.error.collectAsState()
    var selected by remember { mutableIntStateOf(0) }
    var confirming by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun update(enable: Boolean?) {
        if (updating) return
        updating = true
        scope.launch {
            try {
                if (profile === execution.currentProfile()) profile.configure(enable, clear = enable == null)
            } finally {
                updating = false
            }
        }
    }

    WorkTabs(listOf(solTr("影子预演", "Rehearsal"), solTr("操作经验", "Experience")), selected) { selected = it }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (selected == 0 && stats.enabled) RehearsalInput(execution, profile, stats)
    if (selected == 1) ExperienceStats(stats)
    WorkPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(solTr("本机操作学习", "Learn on this device"), Modifier.weight(1f))
            Switch(checked = stats.enabled, onCheckedChange = { update(it) }, enabled = !updating)
        }
        Text(if (stats.enabled)
            solTr("当前账号的页面结构摘要和操作统计在本机加密保存，不保存截图、搜索词或输入内容。",
                "Page fingerprints and action statistics are encrypted locally for this account. No screenshots, queries or field values are stored.")
        else solTr("已暂停学习和预测。重新开启后可使用之前的记录。",
            "Learning and predictions are paused. Turn learning on to use previous records."),
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { confirming = true }, enabled = !updating) {
            Text(solTr("清空操作经验", "Clear experience"), color = MaterialTheme.colorScheme.error)
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(solTr("清空这台设备上的操作经验？", "Clear experience on this device?")) },
        text = { Text(solTr("将清除当前账号的页面路径、控件偏好和已学入口。此操作无法撤销。",
            "This permanently clears page paths, control preferences and learned shortcuts for this account.")) },
        confirmButton = { TextButton(onClick = { confirming = false; update(null) }) { Text(solTr("清空", "Clear")) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(solTr("取消", "Cancel")) } },
    )
}

@Composable
private fun RehearsalInput(execution: DeviceExecution, profile: PhoneLearningProfile, stats: SolWorldModelEngine.Snapshot) {
    val example = solTr("打开日历，点击日程，确认显示已安排", "Open Calendar, tap Schedule, verify Upcoming")
    var input by remember { mutableStateOf("") }
    var request by remember { mutableStateOf("") }
    val result by produceState<DeviceExecution.Rehearsal?>(null, request, stats) {
        value = null
        if (request.isNotBlank()) value = execution.rehearse(request, profile)
    }
    WorkPanel {
        Text(solTr("只模拟路径，不会打开应用或操作屏幕。", "Simulates paths without opening apps or touching the screen."))
        OutlinedTextField(
            value = input,
            onValueChange = { input = it.take(512); request = "" },
            label = { Text(solTr("从打开一个应用开始", "Start by opening one app")) },
            placeholder = { Text(example) },
            minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth(),
        )
        WorkActions {
            Button(enabled = input.isNotBlank(), onClick = { request = input }) { Text(solTr("预演路径", "Rehearse")) }
            TextButton(onClick = { input = example; request = "" }) { Text(solTr("填入示例", "Use example")) }
        }
    }
    if (request.isNotBlank() && request == input) {
        val rehearsal = result
        if (rehearsal == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else RehearsalResult(rehearsal)
    }
}

@Composable
private fun RehearsalResult(result: DeviceExecution.Rehearsal) {
    val plan = result.plan
    if (plan == null) {
        Text(solTr("请输入单个应用的明确步骤，例如打开、点击、搜索、滚动或确认显示。敏感操作不参与预演。",
            "Specify steps in a single app, such as open, tap, search, scroll or verify. Sensitive actions are excluded."))
        return
    }
    WorkSection(solTr("待核验步骤", "Steps to verify"), plan.steps.size)
    WorkPanel {
        plan.steps.forEachIndexed { i, step ->
            val en = when (step.verb) {
                LocalScreenAgent.Verb.OPEN -> "Open"
                LocalScreenAgent.Verb.PRESS -> "Tap"
                LocalScreenAgent.Verb.SEARCH -> "Search"
                LocalScreenAgent.Verb.SCROLL -> "Scroll"
                LocalScreenAgent.Verb.BACK -> "Go back"
                LocalScreenAgent.Verb.READ -> "Read screen"
                LocalScreenAgent.Verb.CHECK -> "Verify"
                LocalScreenAgent.Verb.FIND -> "Find"
            }
            WorkStep(i + 1, solTr(LocalScreenAgent.describe(step), "$en ${step.target}".trim()))
        }
    }
    if (result.paths.isEmpty()) {
        Text(if (!result.appAvailable) solTr("未识别已安装的应用，无法匹配历史。", "No matching installed app.")
        else solTr("当前版本没有可推演的操作记录。打开、查找与读取仍需实际核验。",
            "No matching actions for this app version. Opening, finding and reading require live checks."))
        return
    }
    WorkSection(solTr("候选路径", "Candidate paths"), result.paths.size)
    Text(solTr("从同版本的历史页面出发，数字表示预计转场成功率。页面编号只用于区分布局，不能证明任务完成。",
        "These paths start on past layouts of this version. Estimates refer to transitions, not task completion."),
        style = MaterialTheme.typography.bodySmall)
    result.paths.forEachIndexed { index, path ->
        WorkPanel(toned = index == 0 && path.complete) {
            val start = path.startState.takeLast(5)
            Text(solTr("路径 ${index + 1} · 起点 $start", "Path ${index + 1} · From $start"),
                style = MaterialTheme.typography.titleSmall)
            path.steps.forEachIndexed { i, step ->
                val action = actionName(step.actionSig)
                val pct = (step.predictedSuccessProb * 100).toInt()
                val n = step.priorTrials
                val dest = step.expectedNextState.takeLast(5)
                val detail = when {
                    n == 0 -> solTr("没有记录，停止推演", "Unknown; stopping here")
                    step.coolingDown -> solTr("连续未核验，建议换入口", "Repeated misses; try another route")
                    dest.isEmpty() -> solTr("$n 次均未核验", "No verified result in $n attempts")
                    else -> solTr("→ $dest · 预计 $pct%（$n 次）", "→ $dest · est. $pct% ($n trials)")
                }
                WorkStep(i + 1, "$action  $detail")
            }
            if (path.cycle) Text(solTr("回到相同布局，停止推演。", "Repeated layout; stopping here."))
        }
    }
}

@Composable
private fun actionName(signature: String): String = when (signature.substringBefore('#')) {
    "up" -> solTr("向上滚动", "Scroll up")
    "down" -> solTr("向下滚动", "Scroll down")
    "search" -> solTr("搜索", "Search")
    "back" -> solTr("返回", "Go back")
    "press" -> solTr("点击", "Tap")
    else -> solTr("操作", "Action")
}

@Composable
private fun ExperienceStats(stats: SolWorldModelEngine.Snapshot) {
    WorkPanel(toned = true) {
        val count = stats.totalTransitions
        val pages = stats.uniqueStates
        val skills = stats.skills
        Text(solTr("$count 次观察 · $pages 个布局 · $skills 个稳定动作",
            "$count observations · $pages layouts · $skills stable actions"), style = MaterialTheme.typography.titleMedium)
        val trials = stats.predictions
        val hits = stats.hits
        val rate = if (trials > 0) "${hits * 100 / trials}%  ($hits/$trials)" else "—"
        Text(solTr("历史预测命中率  $rate", "Prediction accuracy  $rate"))
        if (trials > 0) LinearProgressIndicator(progress = { hits.toFloat() / trials }, modifier = Modifier.fillMaxWidth())
        Text(solTr("只比较操作前的预测和实际回读，首次观察和概率持平时不计分。稳定动作至少成功 3 次，且通常到达同一布局。",
            "Only pre-action predictions with live readback count. First observations and ties are excluded. Stable actions have at least three successes and a consistent destination."),
            style = MaterialTheme.typography.bodySmall)
    }
    if (stats.recent.isEmpty()) {
        Text(solTr("还没有记录。执行一次带有明确结果的导航，例如点击日程并确认显示已安排。", "No history yet. Try a navigation task with a visible result to verify."))
        return
    }
    WorkSection(solTr("最近的操作", "Recent actions"))
    WorkPanel {
        stats.recent.forEachIndexed { index, edge ->
            if (index != 0) HorizontalDivider()
            val state = if (edge.stable) solTr("稳定", "Stable")
                else if (edge.misses > 0) solTr("待复核", "Check again") else solTr("学习中", "Learning")
            val to = if (edge.successes == 0) "—" else edge.toState.takeLast(5)
            Text("${actionName(edge.actionSig)} · ${edge.fromState.takeLast(5)} → $to · $state")
            Text(solTr("${edge.successes}/${edge.totalTrials} 次核验成功 · 平均 ${edge.avgLatencyMs} 毫秒",
                "${edge.successes}/${edge.totalTrials} verified · ${edge.avgLatencyMs} ms average"),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
