// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.i18n.SolI18n
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Local-only opt-in. Never replay the active notification list or pass content to a model. */
object DotAlerts {
    const val CHANNEL_ID = "codex_go_dot_alerts"
    private const val NOTICE_ID = 41387
    private const val MIN_GAP = 10 * 60_000L
    private val revision = MutableStateFlow(0L)
    val changes: StateFlow<Long> = revision.asStateFlow()
    private val watching = AtomicBoolean(false)

    private fun preferences(app: SolNextApp) = app.getSharedPreferences(CHANNEL_ID, Context.MODE_PRIVATE)
    private fun zh(app: SolNextApp) =
        SolI18n.resolveForContext(app, app.settings.appLanguage.value).code.startsWith("zh")

    private fun session(app: SolNextApp): String? {
        if (!BuildConfig.SOL_CODEX_MOBILE) return null
        val account = app.auth.account.value ?: return null
        if (account.uid.isBlank() || account.sessionToken.isBlank() || account.loggedInAtMs <= 0) return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((account.uid + "\u0000" + account.loggedInAtMs).toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun watch(app: SolNextApp) {
        if (!watching.compareAndSet(false, true)) return
        app.appScope.launch(Dispatchers.IO) {
            app.auth.account.collect {
                synchronized(this@DotAlerts) {
                    val granted = preferences(app).getString("scope", null)
                    if (granted != null && granted != session(app)) clear(app)
                }
            }
        }
    }

    private fun cancel(app: SolNextApp) {
        runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(CHANNEL_ID, NOTICE_ID) }
    }

    private fun clear(app: SolNextApp) {
        preferences(app).edit().clear().commit()
        cancel(app)
        revision.value++
    }

    @Synchronized fun enabled(app: SolNextApp): Boolean {
        val granted = preferences(app).getString("scope", null) ?: return false
        watch(app)
        return granted == session(app)
    }

    @Synchronized fun setEnabled(app: SolNextApp, value: Boolean) {
        if (!value) {
            clear(app)
            return
        }
        val owner = session(app) ?: return
        if (enabled(app)) return
        watch(app)
        cancel(app)
        preferences(app).edit().clear().putString("scope", owner)
            .putLong("since", System.currentTimeMillis()).apply()
        revision.value++
    }

    private fun records(app: SolNextApp, now: Long) =
        DotAlertRules.decode(preferences(app).getString("records", "").orEmpty(), now)

    private fun save(app: SolNextApp, records: List<DotAlertRules.Record>) {
        preferences(app).edit().putString("records", records.joinToString("\n") { it.encode() }).apply()
        revision.value++
    }

    @Synchronized fun items(app: SolNextApp): List<DotAlert> {
        if (!enabled(app)) return emptyList()
        val granted = preferences(app).getString("scope", null) ?: return emptyList()
        val chinese = zh(app)
        val visible = records(app, System.currentTimeMillis()).filterNot { it.dismissed }.map { it.display(chinese) }
        return if (session(app) == granted) visible else emptyList()
    }

    @Synchronized fun dismiss(app: SolNextApp, id: String) {
        if (!enabled(app)) return
        val existing = records(app, System.currentTimeMillis())
        if (existing.none { it.id == id && !it.dismissed }) return
        save(app, existing.map { if (it.id == id) it.copy(dismissed = true) else it })
        cancel(app)
    }

    internal fun onPosted(app: SolNextApp, sbn: StatusBarNotification, connectedAt: Long) {
        val prefs = preferences(app)
        val granted = prefs.getString("scope", null) ?: return
        val source = DotAlertRules.source(sbn.packageName) ?: return
        if (sbn.user != Process.myUserHandle() || sbn.opPkg != sbn.packageName || sbn.isOngoing) return
        val since = prefs.getLong("since", 0L)
        val now = System.currentTimeMillis()
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val component = ComponentName(app, SolNoticeListenerService::class.java)
        if (!DotAlertRules.eligible(granted, session(app), since, connectedAt, sbn.postTime, now,
                sameProfile = sbn.user == Process.myUserHandle(),
                systemAllowed = SolNoticeListenerService.connected.value &&
                    manager.isNotificationListenerAccessGranted(component))) return
        watch(app)
        val note = sbn.notification ?: return
        if (note.flags and Notification.FLAG_GROUP_SUMMARY != 0 || note.visibility == Notification.VISIBILITY_SECRET) return
        val fields = note.extras ?: return
        if (fields.containsKey(Notification.EXTRA_TEXT_LINES) || fields.containsKey(Notification.EXTRA_MESSAGES)) return
        val fact = DotAlertRules.detect(
            source, fields.getCharSequence(Notification.EXTRA_TITLE),
            { fields.getCharSequence(Notification.EXTRA_TEXT) },
            { fields.getCharSequence(Notification.EXTRA_BIG_TEXT) },
            Instant.ofEpochMilli(sbn.postTime).atZone(ZoneId.systemDefault()).toLocalDate(),
        ) ?: return

        // Nothing from StatusBarNotification crosses this boundary.
        synchronized(this) {
            if (granted != session(app) || prefs.getString("scope", null) != granted ||
                prefs.getLong("since", 0L) != since || !SolNoticeListenerService.connected.value ||
                !manager.isNotificationListenerAccessGranted(component)) return
            val existing = records(app, now)
            val updated = DotAlertRules.accept(existing, fact, now) ?: return
            save(app, updated)
            if (existing.none { now - it.created < MIN_GAP }) notify(app, manager)
        }
    }

    private fun notify(app: SolNextApp, manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        val chinese = zh(app)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            if (chinese) "Dot 提醒" else "Dot alerts", NotificationManager.IMPORTANCE_LOW).apply {
            lockscreenVisibility = Notification.VISIBILITY_SECRET
            setSound(null, null)
            enableVibration(false)
        })
        val intent = Intent(app, SolCanvasActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("codex_go_dot_alert", true)
        val open = PendingIntent.getActivity(app, NOTICE_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next).setContentTitle("Dot")
            .setContentText(if (chinese) "有一条新提醒，打开应用查看。" else "Open the app to view a new reminder.")
            .setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true)
            .setContentIntent(open).setOnlyAlertOnce(true).setAutoCancel(true)
            .setTimeoutAfter(12 * 60 * 60_000L).build()
        manager.notify(CHANNEL_ID, NOTICE_ID, notice)
    }
}
