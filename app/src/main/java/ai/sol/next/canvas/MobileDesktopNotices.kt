// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.R
import ai.sol.next.os.SolPermissionBootstrap
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** One private reminder per active renderer. No session data, tool approvals or routes in the intent. */
internal class MobileDesktopNotices(private val context: Context, private val english: Boolean) {
    private val manager by lazy { context.getSystemService(NotificationManager::class.java) }
    private var active: String? = null
    private var lastAt = -10_000L

    fun show(id: String): Boolean = runCatching {
        val now = SystemClock.elapsedRealtime()
        if (!VALID.matches(id) || now - lastAt < 5000L || !SolPermissionBootstrap.hasNotificationPermission(context)) return false
        val service = manager ?: return false
        if (!service.areNotificationsEnabled()) return false
        if (service.getNotificationChannel(CHANNEL) == null) {
            service.createNotificationChannel(NotificationChannel(CHANNEL,
                if (english) "Codex activity" else "Codex 对话动态", NotificationManager.IMPORTANCE_DEFAULT))
        }
        if (service.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val intent = Intent(context, SolCanvasActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle("codex go")
            .setContentText(if (english) "Open Codex to see new activity." else "对话有新动态，点按返回 Codex 查看。")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(300_000L)
            .setOnlyAlertOnce(true).build()
        service.notify(id, ID, notice)
        if (active != id) clear()
        active = id
        lastAt = now
        true
    }.getOrDefault(false)

    fun dismiss(id: String) { if (active == id) clear() }

    fun clear() {
        val id = active ?: return
        active = null
        runCatching { manager?.cancel(id, ID) }
    }

    private companion object {
        const val CHANNEL = "codex_desktop_activity"
        const val ID = 57487
        val VALID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    }
}
