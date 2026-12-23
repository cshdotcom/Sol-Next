// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.i18n.SolI18n
import ai.sol.next.personal.DotCheckIns.Schedule
import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** No task content, account identifiers or notification-reading access are needed. */
object DotCheckIns {
    const val CHANNEL_ID = "codex_go_dot_checkins"
    internal const val WAKE = "ai.sol.next.personal.DOT_CHECK_IN"
    private const val NOTICE = 41388
    enum class Schedule { OFF, IN_ONE_HOUR, DAILY, WEEKDAYS }

    /** Local scheduling metadata only. A null zone follows the phone, a null nextAtMs is paused. */
    data class Reminder(
        val schedule: Schedule, val paused: Boolean, val hour: Int, val minute: Int,
        val nextAtMs: Long?, val remainingMs: Long?, val zoneId: String?,
    )

    private val revision = MutableStateFlow(0L)
    val changes: StateFlow<Long> = revision.asStateFlow()
    private val watching = AtomicBoolean(false)

    private fun prefs(app: SolNextApp) = app.getSharedPreferences(CHANNEL_ID, Context.MODE_PRIVATE)
    private fun chinese(app: SolNextApp) =
        SolI18n.resolveForContext(app, app.settings.appLanguage.value).code.startsWith("zh")

    private fun session(app: SolNextApp): String? {
        if (!BuildConfig.SOL_CODEX_MOBILE) return null
        val active = app.auth.account.value ?: return null
        if (active.uid.isBlank() || active.sessionToken.isBlank() || active.loggedInAtMs <= 0L) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(
            ("checkin\u0000" + active.uid + "\u0000" + active.loggedInAtMs).toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /** Call once on app start so a logout also clears paused reminders after a cold start. */
    fun observe(app: SolNextApp) {
        if (BuildConfig.SOL_CODEX_MOBILE) watch(app)
    }

    private fun watch(app: SolNextApp) {
        if (!watching.compareAndSet(false, true)) return
        val initial = session(app)
        app.appScope.launch(Dispatchers.IO) {
            var previous = initial
            app.auth.account.collect {
                synchronized(this@DotCheckIns) {
                    val current = session(app)
                    val bound = prefs(app).getString("scope", null)
                    // A one-shot notice can outlive its last scheduled entry.
                    if (previous != null && previous != current) cancelNotice(app)
                    if (bound != null) {
                        when {
                            current != null && current != bound -> clear(app)
                            current == null && previous != null -> clear(app)
                            current == bound && prefs(app).getInt("waiting", 0) > 0 ->
                                runCatching { restore(app, Intent.ACTION_BOOT_COMPLETED) }
                        }
                    }
                    previous = current
                }
            }
        }
    }

    fun canNotify(app: SolNextApp): Boolean = runCatching {
        if (!BuildConfig.SOL_CODEX_MOBILE || (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return false
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    private fun active(app: SolNextApp): List<CheckIn> {
        val bound = prefs(app).getString("scope", null) ?: return emptyList()
        watch(app)
        val current = session(app) ?: return emptyList()
        if (current != bound) {
            clear(app)
            return emptyList()
        }
        return DotCheckInRules.decode(prefs(app).getString("items", "").orEmpty())
    }

    /** One bounded read for the activity list. Recheck the login after reading the local snapshot. */
    @Synchronized fun reminders(app: SolNextApp): Map<String, Reminder> {
        val owner = app.auth.account.value ?: return emptyMap()
        val result = active(app).associate { it.id to it.reminder() }
        return if (app.auth.account.value === owner) result else emptyMap()
    }

    @Synchronized fun schedule(app: SolNextApp, id: String): Schedule =
        active(app).firstOrNull { it.id == id }?.schedule ?: Schedule.OFF

    @Synchronized fun nextAtMs(app: SolNextApp, id: String): Long? =
        active(app).firstOrNull { it.id == id && !it.paused }?.at

    @Synchronized fun scheduledIds(app: SolNextApp): Set<String> = active(app).map { it.id }.toSet()

    @Synchronized fun set(
        app: SolNextApp, id: String, schedule: Schedule, hour: Int = 9, minute: Int = 0,
        zoneId: String? = null, current: () -> Boolean = { true },
    ): Boolean {
        if (!DotCheckInRules.valid(id)) return false
        val scope = session(app) ?: return false
        if (!current()) return false
        watch(app)
        val old = active(app)
        val existing = old.firstOrNull { it.id == id }
        val rest = old.filterNot { it.id == id }
        if (schedule == Schedule.OFF) {
            if (existing == null) return true
            val saved = save(app, scope, rest)
            if (scope == session(app)) cancelNotice(app)
            return saved
        }
        if (rest.size >= 20 || !canNotify(app)) return false
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val zone = ZoneId.systemDefault()
        val entry = runCatching {
            DotCheckInRules.create(id, schedule, now, elapsed, zone, hour, minute, zoneId, existing)
        }.getOrNull() ?: return false
        if (save(app, scope, rest + entry)) return true
        if (scope == session(app)) save(app, scope, old)
        return false
    }

    @Synchronized fun setPaused(
        app: SolNextApp, id: String, paused: Boolean, current: () -> Boolean = { true },
    ): Boolean {
        if (!DotCheckInRules.valid(id)) return false
        val scope = session(app) ?: return false
        if (!current()) return false
        val old = active(app)
        val item = old.firstOrNull { it.id == id } ?: return false
        if (item.paused == paused) return true
        if (!paused && !canNotify(app)) return false
        val next = DotCheckInRules.pause(item, paused, System.currentTimeMillis(),
            SystemClock.elapsedRealtime(), ZoneId.systemDefault())
        val saved = save(app, scope, old.map { if (it.id == id) next else it })
        if (scope == session(app)) {
            if (paused) cancelNotice(app)
            // Never reactivate a reminder that the user just paused, even on an alarm failure.
            else if (!saved) save(app, scope, old)
        }
        return saved
    }

    /** Called only for a successful, complete task snapshot from the same login. */
    @Synchronized fun reconcile(
        app: SolNextApp, activeIds: Set<String>, snapshotIds: Set<String>, current: () -> Boolean = { true },
    ) {
        val scope = session(app) ?: return
        if (!current()) return
        val before = active(app)
        val after = DotCheckInRules.reconcile(before, activeIds, snapshotIds) ?: return
        if (before.size != after.size && current() && scope == session(app)) {
            save(app, scope, after)
            if (scope == session(app)) cancelNotice(app)
        }
    }

    private fun alarm(app: SolNextApp): PendingIntent = PendingIntent.getBroadcast(
        app, NOTICE, Intent(app, DotCheckInReceiver::class.java).setAction(WAKE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // One inexact alarm for all tasks. No exact alarm permission and no wake-up polling.
    private fun arm(app: SolNextApp, at: Long): Boolean = runCatching {
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return false
        val pending = alarm(app)
        try {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } catch (_: SecurityException) {
            alarms.set(AlarmManager.RTC_WAKEUP, at, pending)
        }
        true
    }.getOrDefault(false)

    private fun cancelNotice(app: SolNextApp) {
        runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(CHANNEL_ID, NOTICE) }
    }

    private fun clear(app: SolNextApp) {
        prefs(app).edit().clear().apply()
        runCatching { app.getSystemService(AlarmManager::class.java)?.cancel(alarm(app)) }
        cancelNotice(app)
        revision.value++
    }

    private fun save(app: SolNextApp, scope: String, items: List<CheckIn>): Boolean {
        if (scope != session(app)) return false
        if (items.isEmpty()) {
            clear(app)
            return true
        }
        prefs(app).edit().clear().putString("scope", scope)
            .putString("items", items.joinToString("\n") { it.encode() }).apply()
        revision.value++
        val at = DotCheckInRules.nextAlarm(items)
        if (at == null) {
            runCatching { app.getSystemService(AlarmManager::class.java)?.cancel(alarm(app)) }
            return true
        }
        return arm(app, at)
    }

    @Synchronized internal fun restore(app: SolNextApp, action: String) {
        if (!BuildConfig.SOL_CODEX_MOBILE) return
        val state = prefs(app)
        val scope = state.getString("scope", null) ?: return
        watch(app)
        val current = session(app)
        val now = System.currentTimeMillis()
        val waiting = state.getInt("waiting", 0)
        when (DotCheckInRules.account(scope, current, waiting)) {
            DotCheckInRules.Access.CLEAR -> return clear(app)
            DotCheckInRules.Access.WAIT -> {
                // The encrypted account may not have loaded on boot. Never deliver without a match.
                state.edit().putInt("waiting", waiting + 1).apply()
                arm(app, now + requireNotNull(DotCheckInRules.retry(waiting)))
                return
            }
            DotCheckInRules.Access.MATCH -> Unit
        }
        val rebooted = waiting > 0 || action == Intent.ACTION_BOOT_COMPLETED
        val elapsed = SystemClock.elapsedRealtime()
        val zone = ZoneId.systemDefault()
        val items = active(app)
        if (!canNotify(app)) {
            // Preserve the user's choices, but require explicit resumption after revocation.
            save(app, scope, items.map { DotCheckInRules.pause(it, true, now, elapsed, zone, rebooted) })
            cancelNotice(app)
            return
        }
        val next = DotCheckInRules.advance(items, now, elapsed, zone, rebooted,
            adjusted = action == Intent.ACTION_TIME_CHANGED, zoneChanged = action == Intent.ACTION_TIMEZONE_CHANGED)
        if (!save(app, scope, next.items) && scope == session(app)) {
            // Do not display an active schedule if Android refused to arm the next alarm.
            save(app, scope, next.items.map { DotCheckInRules.pause(it, true, now, elapsed, zone) })
        }
        if (next.notify && session(app) == scope && canNotify(app)) notifyUser(app)
    }

    private fun notifyUser(app: SolNextApp) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val zh = chinese(app)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            if (zh) "Dot 任务跟进" else "Dot check-ins", NotificationManager.IMPORTANCE_DEFAULT).apply {
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        })
        val open = PendingIntent.getActivity(app, NOTICE,
            Intent(app, SolCanvasActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("codex_go_dot_checkin", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(app, CHANNEL_ID)
            .setContentTitle("Dot").setSmallIcon(R.drawable.ic_sol_next)
            .setContentText(if (zh) "到了跟进时间，打开应用查看。" else "Time to check in. Open the app to review.")
            .setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true)
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(12 * 60 * 60_000L).build()
        manager.notify(CHANNEL_ID, NOTICE, notice)
    }
}

class DotCheckInReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.SOL_CODEX_MOBILE) return
        val action = intent.action ?: return
        if (action !in setOf(DotCheckIns.WAKE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val app = context.applicationContext as? SolNextApp ?: return
        val result = goAsync()
        app.appScope.launch(Dispatchers.IO) {
            runCatching { DotCheckIns.restore(app, action) }
        }.invokeOnCompletion { result.finish() }
    }
}

internal data class CheckIn(
    val id: String, val schedule: Schedule, val at: Long, val elapsedAt: Long = 0,
    val lastDay: Long? = null, val minuteOfDay: Int = 9 * 60, val paused: Boolean = false,
    val remainingMs: Long? = null, val zoneId: String? = null,
) {
    fun encode(): String {
        val base = listOf(id, schedule.name, at, elapsedAt, lastDay ?: "").joinToString("|")
        // Preserve the original five-field format for compatible schedules.
        if (minuteOfDay == 9 * 60 && !paused && zoneId == null) return base
        return base + "|" + listOf(minuteOfDay, if (paused) 1 else 0, remainingMs ?: "", zoneId ?: "").joinToString("|")
    }

    fun reminder() = DotCheckIns.Reminder(
        schedule, paused, minuteOfDay / 60, minuteOfDay % 60, at.takeUnless { paused }, remainingMs, zoneId,
    )
}

internal object DotCheckInRules {
    const val HOUR = 3_600_000L
    private val idFormat = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    fun valid(id: String) = idFormat.matches(id)

    fun retry(attempt: Int): Long? = listOf(120_000L, 600_000L, 1_800_000L).getOrNull(attempt)

    enum class Access { MATCH, WAIT, CLEAR }
    fun account(bound: String, active: String?, attempts: Int): Access = when {
        bound.isBlank() -> Access.CLEAR
        active == bound -> Access.MATCH
        active == null && retry(attempts) != null -> Access.WAIT
        else -> Access.CLEAR
    }

    fun decode(raw: String): List<CheckIn> = raw.lineSequence().take(20).mapNotNull { line ->
        if (line.length !in 1..256) return@mapNotNull null
        runCatching {
            val fields = line.split('|')
            require(fields.size in setOf(5, 9) && valid(fields[0]))
            val item = CheckIn(
                fields[0], Schedule.valueOf(fields[1]), fields[2].toLong(), fields[3].toLong(),
                fields[4].takeIf(String::isNotEmpty)?.toLong(), fields.getOrNull(5)?.toInt() ?: 9 * 60,
                when (fields.getOrNull(6)) { "1" -> true; null, "0" -> false; else -> error("bad status") },
                fields.getOrNull(7)?.takeIf(String::isNotEmpty)?.toLong(),
                fields.getOrNull(8)?.takeIf(String::isNotEmpty)?.also { ZoneId.of(it) },
            )
            require(item.at > 0 && item.schedule != Schedule.OFF && item.minuteOfDay in 0..1439)
            if (item.schedule == Schedule.IN_ONE_HOUR) {
                require(item.elapsedAt > 0 && item.lastDay == null && item.zoneId == null && item.minuteOfDay == 540)
                require(if (item.paused) item.remainingMs != null && item.remainingMs in 1..HOUR else item.remainingMs == null)
            } else {
                require(item.elapsedAt == 0L && item.remainingMs == null)
                item.lastDay?.let { LocalDate.ofEpochDay(it) }
            }
            item
        }.getOrNull()
    }.distinctBy { it.id }.toList()

    fun nextAlarm(items: List<CheckIn>): Long? =
        items.asSequence().filterNot { it.paused || it.schedule == Schedule.OFF }.minOfOrNull { it.at }

    fun reconcile(before: List<CheckIn>, active: Set<String>, all: Set<String>): List<CheckIn>? {
        if (all.size > 20 || !all.all(::valid) || !all.containsAll(active)) return null
        return before.filter { it.id in active }
    }

    fun create(
        id: String, schedule: Schedule, now: Long, elapsed: Long, zone: ZoneId,
        hour: Int = 9, minute: Int = 0, zoneId: String? = null, existing: CheckIn? = null,
    ): CheckIn {
        require(valid(id) && schedule != Schedule.OFF && hour in 0..23 && minute in 0..59)
        require(existing == null || existing.id == id)
        val new = if (schedule == Schedule.IN_ONE_HOUR) {
            require(zoneId == null)
            CheckIn(id, schedule, now + HOUR, elapsed + HOUR)
        } else {
            val row = CheckIn(id, schedule, now, lastDay = existing?.lastDay,
                minuteOfDay = hour * 60 + minute, zoneId = zoneId)
            row.copy(at = nextOccurrence(row, now, zone))
        }
        return if (existing?.paused == true) pause(new, true, now, elapsed, zone) else new
    }

    /** Freeze elapsed time for one-shots, or wait for the next eligible wall-clock time on resume. */
    fun pause(item: CheckIn, paused: Boolean, now: Long, elapsed: Long, zone: ZoneId,
              rebooted: Boolean = false): CheckIn {
        if (item.paused == paused) return item
        if (item.schedule != Schedule.IN_ONE_HOUR) {
            return if (paused) item.copy(paused = true)
            else item.copy(paused = false, at = nextOccurrence(item, now, zone))
        }
        if (paused) {
            return item.copy(paused = true,
                remainingMs = item.timeLeft(now, elapsed, rebooted).coerceIn(1L, HOUR))
        }
        val wait = requireNotNull(item.remainingMs)
        return item.copy(at = now + wait, elapsedAt = elapsed + wait, paused = false, remainingMs = null)
    }

    private fun CheckIn.timeLeft(now: Long, elapsed: Long, rebooted: Boolean): Long {
        // An elapsed deadline more than one hour away implies that uptime reset before the
        // boot broadcast was delivered. Never extend the wait by another full hour in that case.
        val left = elapsedAt - elapsed
        return if (rebooted || left > HOUR) at - now else left
    }

    private fun allowed(schedule: Schedule, date: LocalDate): Boolean =
        schedule == Schedule.DAILY || schedule == Schedule.WEEKDAYS && date.dayOfWeek.value <= 5

    private fun CheckIn.zone(phone: ZoneId): ZoneId = zoneId?.let(ZoneId::of) ?: phone

    private fun CheckIn.onDate(date: LocalDate, zone: ZoneId): Long =
        date.atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone).toInstant().toEpochMilli()

    private fun nextOccurrence(item: CheckIn, now: Long, phone: ZoneId): Long {
        val zone = item.zone(phone)
        var date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        while (true) {
            val at = item.onDate(date, zone)
            if (at > now && date.toEpochDay() != item.lastDay && allowed(item.schedule, date)) return at
            date = date.plusDays(1)
        }
    }

    data class Update(val items: List<CheckIn>, val notify: Boolean)

    fun advance(items: List<CheckIn>, now: Long, elapsed: Long, zone: ZoneId,
                rebooted: Boolean = false, adjusted: Boolean = false, zoneChanged: Boolean = false): Update {
        var notify = false
        val rest = items.mapNotNull { entry ->
            if (entry.paused) return@mapNotNull entry
            when (entry.schedule) {
                Schedule.OFF -> null
                Schedule.IN_ONE_HOUR -> {
                    val remaining = entry.timeLeft(now, elapsed, rebooted)
                    if (remaining <= 0) {
                        if (remaining > -24 * HOUR) notify = true
                        null
                    } else {
                        val wait = remaining.coerceAtMost(HOUR)
                        entry.copy(at = now + wait, elapsedAt = elapsed + wait)
                    }
                }
                Schedule.DAILY, Schedule.WEEKDAYS -> {
                    val here = entry.zone(zone)
                    val today = Instant.ofEpochMilli(now).atZone(here).toLocalDate()
                    val changed = adjusted || zoneChanged && entry.zoneId == null
                    // A 23:59 inexact alarm can normally arrive just past midnight. Count this
                    // against its planned day, preserving today's later reminder and weekend quiet.
                    val day = when {
                        changed || now < entry.at || !allowed(entry.schedule, today) -> null
                        now >= entry.onDate(today, here) -> today
                        now - entry.at < 6 * HOUR -> today.minusDays(1).takeIf {
                            allowed(entry.schedule, it) && entry.onDate(it, here) == entry.at
                        }
                        else -> null
                    }?.toEpochDay()
                    val updated = if (day != null && entry.lastDay != day) {
                        notify = true
                        entry.copy(lastDay = day)
                    } else entry
                    updated.copy(at = nextOccurrence(updated, now, zone))
                }
            }
        }
        return Update(rest, notify)
    }
}
