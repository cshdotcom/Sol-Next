// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.personal.DotCheckIns
import ai.sol.next.personal.DotCheckIns.Reminder
import ai.sol.next.personal.DotCheckIns.Schedule
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.text.DateFormat
import java.time.ZoneId
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun scheduleName(item: Schedule): String = when (item) {
    Schedule.OFF -> solTr("移除提醒", "Remove reminder")
    Schedule.IN_ONE_HOUR -> solTr("一小时后提醒一次", "Once in an hour")
    Schedule.DAILY -> solTr("每天", "Daily")
    Schedule.WEEKDAYS -> solTr("周一至周五", "Weekdays")
}

private data class CheckInSnapshot(val item: Reminder?, val allowed: Boolean)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DotCheckInPicker(app: SolNextApp, task: DotItem, editable: Boolean, current: ()->Boolean) {
    if (task.state != "answered" && task.state != "pending") return
    val scope = rememberCoroutineScope()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val changes by DotCheckIns.changes.collectAsState()
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val proposed = remember(task.text) { DotFollowUp.suggest(task.text) }
    var choosing by remember { mutableStateOf(false) }
    var useSuggestion by remember(task.id) { mutableStateOf(false) }
    var editing by remember(task.id) { mutableStateOf<Schedule?>(null) }
    var asked by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { nonce++ }
    val snapshot by key(task.id) {
        produceState<CheckInSnapshot?>(null, lifecycle, changes, nonce) {
            if (lifecycle == Lifecycle.State.RESUMED && current()) {
                val info = withContext(Dispatchers.IO) {
                    runCatching {
                        CheckInSnapshot(DotCheckIns.reminders(app)[task.id], DotCheckIns.canNotify(app))
                    }.getOrNull()
                }
                if (current()) { value = info; if (info == null) failed = true }
            } else {
                choosing = false
                value = null
            }
        }
    }
    val info = snapshot
    val ready = editable && !busy && lifecycle == Lifecycle.State.RESUMED
    fun change(write: () -> Boolean) {
        if (busy || !ready || !current()) return
        busy = true
        failed = false
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { runCatching { current() && write() }.getOrDefault(false) }
                if (current()) {
                    failed = !saved
                    if (saved) editing = null
                    nonce++
                }
            } finally { busy = false }
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(solTr("跟进提醒", "Check-in reminder"), style = MaterialTheme.typography.titleSmall)
            Text(solTr("仅在本机提醒，不会执行任务或消耗额度。省电模式可能延迟通知。",
                "A local reminder only. It won’t run the task or use credits. Battery saving can delay notifications."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (info != null) {
                val item = info.item
                if (item != null) CheckInSummary(item)
                if (!info.allowed) {
                    TextButton(enabled = ready, onClick = {
                        if (!current()) return@TextButton
                        failed = runCatching {
                            if (!asked && Build.VERSION.SDK_INT >= 33 &&
                                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                asked = true
                                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else openCheckInSettings(app)
                        }.isFailure
                    }) { Text(solTr("允许显示跟进通知", "Allow check-in notifications")) }
                }
                val mode = editing
                if (mode != null && info.allowed) {
                    key(task.id, mode) {
                        CheckInTimeEditor(mode, item, ready, proposed.takeIf { useSuggestion }, onCancel = { editing = null; useSuggestion = false }) { hour, minute, zone ->
                            change { DotCheckIns.set(app, task.id, mode, hour, minute, zone, current) }
                        }
                    }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (item == null && info.allowed && proposed != null) {
                            val label = if (proposed.weekdays) Schedule.WEEKDAYS else Schedule.DAILY
                            TextButton({
                                useSuggestion = true
                                editing = label
                            }, enabled = ready) {
                                Text(solTr("核对建议 · ", "Review · ") + scheduleName(label) + " " +
                                    twoDigits(proposed.hour) + ":" + twoDigits(proposed.minute))
                            }
                        }
                        if (info.allowed) Box {
                            OutlinedButton(onClick = { choosing = true }, enabled = ready) {
                                Text(if (item == null) solTr("设置提醒", "Set reminder") else solTr("更改计划", "Edit schedule"))
                            }
                            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                                Schedule.entries.filterNot { it == Schedule.OFF }.forEach { choice ->
                                    DropdownMenuItem(text = { Text(scheduleName(choice)) }, enabled = ready, onClick = {
                                        choosing = false
                                        useSuggestion = false
                                        if (choice == Schedule.IN_ONE_HOUR) {
                                            change { DotCheckIns.set(app, task.id, choice, current = current) }
                                        } else editing = choice
                                    })
                                }
                            }
                        }
                        if (item != null) {
                            TextButton(enabled = ready && (info.allowed || !item.paused), onClick = {
                                change { DotCheckIns.setPaused(app, task.id, !item.paused, current) }
                            }) {
                                Text(if (item.paused) solTr("恢复提醒", "Resume reminder") else solTr("暂停提醒", "Pause reminder"))
                            }
                            TextButton(enabled = ready, onClick = {
                                change { DotCheckIns.set(app, task.id, Schedule.OFF, current = current) }
                            }) { Text(scheduleName(Schedule.OFF)) }
                        }
                    }
                }
            }
            if (failed) TextButton({ failed = false; nonce++ }, enabled = ready) {
                Text(solTr("跟进设置未确认，重新核对", "Could not verify. Check again"))
            }
        }
    }
}

private fun openCheckInSettings(app: SolNextApp) {
    val muted = app.getSystemService(NotificationManager::class.java)?.getNotificationChannel(DotCheckIns.CHANNEL_ID)
        ?.importance == NotificationManager.IMPORTANCE_NONE
    val action = if (muted) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS
    val settings = Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (muted) settings.putExtra(Settings.EXTRA_CHANNEL_ID, DotCheckIns.CHANNEL_ID)
    runCatching { app.startActivity(settings) }.getOrElse {
        app.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", app.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun CheckInSummary(item: Reminder) {
    val label = if (item.schedule == Schedule.IN_ONE_HOUR) solTr("单次提醒", "One-time reminder")
    else scheduleName(item.schedule) + " · " + twoDigits(item.hour) + ":" + twoDigits(item.minute) +
        " · " + (item.zoneId ?: solTr("随手机时区", "Phone time zone"))
    Text(label, style = MaterialTheme.typography.bodyMedium)
    if (item.paused) {
        val minutes = item.remainingMs?.let { (it + 59_999L) / 60_000L }
        Text(if (minutes == null) solTr("已暂停，恢复后从下个时间点继续", "Paused. Resumes at the next scheduled time.")
            else solTr("已暂停，恢复后约 $minutes 分钟提醒", "Paused. About $minutes min left when resumed."),
            style = MaterialTheme.typography.bodySmall)
    } else item.nextAtMs?.let { next ->
        Text(solTr("预计下次提醒 ", "Next reminder around ") +
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(next)) +
            if (item.zoneId == null) "" else solTr("（手机时间）", " (phone time)"),
            style = MaterialTheme.typography.bodySmall)
    }
}

private fun twoDigits(value: Int) = value.toString().padStart(2, '0')

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckInTimeEditor(
    mode: Schedule, item: Reminder?, enabled: Boolean, suggested: DotFollowUp?,
    onCancel: () -> Unit, save: (Int, Int, String?) -> Unit,
) {
    val original = item?.takeUnless { it.schedule == Schedule.IN_ONE_HOUR }
    var hours by remember { mutableStateOf(twoDigits(original?.hour ?: suggested?.hour ?: 9)) }
    var minutes by remember { mutableStateOf(twoDigits(original?.minute ?: suggested?.minute ?: 0)) }
    var fixedZone by remember { mutableStateOf(original?.zoneId) }
    val zone = fixedZone ?: ZoneId.systemDefault().id
    val hour = hours.toIntOrNull()?.takeIf { it in 0..23 }
    val minute = minutes.toIntOrNull()?.takeIf { it in 0..59 }
    Text(scheduleName(mode) + solTr(" · 24 小时制", " · 24-hour time"), style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(hours, { if (it.length <= 2 && it.all(Char::isDigit)) hours = it },
            Modifier.weight(1f), enabled = enabled, singleLine = true, isError = hour == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text(solTr("时", "Hour")) }, placeholder = { Text("00–23") })
        OutlinedTextField(minutes, { if (it.length <= 2 && it.all(Char::isDigit)) minutes = it },
            Modifier.weight(1f), enabled = enabled, singleLine = true, isError = minute == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text(solTr("分", "Min")) }, placeholder = { Text("00–59") })
    }
    if (hour == null || minute == null) Text(
        solTr("小时填 00–23，分钟填 00–59。", "Use 00–23 for hours and 00–59 for minutes."),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth().toggleable(fixedZone != null, enabled, Role.Checkbox) {
        fixedZone = if (it) zone else null
    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(fixedZone != null, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(solTr("固定在 $zone", "Keep $zone time"), style = MaterialTheme.typography.bodyMedium)
    }
    Text(if (fixedZone == null) solTr("随手机时区变化", "Follows your phone’s time zone")
        else solTr("切换手机时区后仍按所选时区提醒", "Keeps this time zone when you travel"),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (item?.paused == true) Text(solTr("保存后仍为暂停状态", "Saving keeps this reminder paused."),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = enabled && hour != null && minute != null, onClick = {
            if (hour != null && minute != null) save(hour, minute, fixedZone)
        }) { Text(solTr("保存时间", "Save time")) }
        TextButton(onClick = onCancel, enabled = enabled) { Text(solTr("取消", "Cancel")) }
    }
}
