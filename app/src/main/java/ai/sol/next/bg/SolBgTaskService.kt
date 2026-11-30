/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import ai.sol.next.R
import ai.sol.next.canvas.SolCanvasActivity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Android 14–16 Foreground Service keep-alive for Sol Next tasks.
 *
 * Anti-interruption guarantees:
 *  - Token-scoped lifecycle (`activeToken`) prevents a cancelled older task's `finally` block
 *    from killing a newly started task's foreground service & locks.
 *  - Step updates mutate the active notification directly via [NotificationManager.notify] and
 *    renew wake locks in-process instead of re-calling `startForegroundService()` from background
 *    (avoiding Android 12–16 `ForegroundServiceStartNotAllowedException`).
 *  - Holds BOTH `PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`)
 *    so CPU + TCP/HTTP2 streams stay alive across backgrounding and screen-off.
 */
class SolBgTaskService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var foregroundStarted = false
    private var stepCounter = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        synchronized(tokenLock) { activeInstance = this }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TASK) {
            runCatching { (application as? ai.sol.next.SolNextApp)?.session?.stopCurrent() }
            synchronized(tokenLock) { activeToken = null }
            finishIfIdle()
            return START_NOT_STICKY
        }
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Sol Next 任务执行中" }
        val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "正在稳定保活运行，可自由切换应用" }
        synchronized(tokenLock) { activeInstance = this }

        // Android requires promotion even when the task finishes before this start is delivered.
        if (!foregroundStarted) {
            stepCounter = 1
            foregroundStarted = runCatching {
                val notification = buildNotification(title, status, stepCounter)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIF_ID, notification)
                }
            }.onFailure { Log.w(TAG, "startForeground failed: ${it.message}") }.isSuccess
            if (!foregroundStarted) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (finishIfIdle()) return START_NOT_STICKY
        if (token == activeToken) updateLiveNotification(title, status)
        return START_STICKY
    }

    override fun onDestroy() {
        synchronized(tokenLock) {
            if (activeInstance === this) activeInstance = null
        }
        releaseLocks()
        super.onDestroy()
    }

    internal fun updateLiveNotification(title: String, status: String) {
        acquireLocks()
        stepCounter = (stepCounter + 1).coerceAtMost(99)
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (!nm.areNotificationsEnabled()) return
            nm.notify(NOTIF_ID, buildNotification(title, status, stepCounter))
        }
    }

    private fun finishIfIdle(): Boolean = synchronized(tokenLock) {
        if (activeInstance !== this || activeToken != null || !foregroundStarted) return@synchronized false
        activeInstance = null
        foregroundStarted = false
        releaseLocks()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
        true
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return@runCatching
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SolNext:BgTaskKeepAlive").apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            // Refresh 30-minute lease on every task step so long multi-step runs never lose wake lock.
            wl.acquire(30 * 60_000L)
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return@runCatching
            val wfl = wifiLock ?: run {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wm.createWifiLock(mode, "SolNext:BgTaskWifi").apply {
                    setReferenceCounted(false)
                    wifiLock = this
                }
            }
            if (!wfl.isHeld) {
                wfl.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "后台任务防中断保活", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保障 Sol Next 任务在切后台、锁屏或网络波动时持续运行不被系统冻结"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    /**
     * Android 16 (API 36) Live Updates (`Notification.ProgressStyle` + promoted ongoing chip +
     * 1-tap `停止` action) with seamless fallback to standard progress notification on API < 36.
     */
    private fun buildNotification(title: String, status: String, step: Int): Notification {
        val openIntent = Intent(this, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            9101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, SolBgTaskService::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPi = PendingIntent.getService(
            this,
            9103,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val progressPct = (15 + step * 12).coerceIn(15, 92)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title)
            .setContentText("步骤 $step · $status")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(
                Notification.Action.Builder(null, "停止任务", stopPi).build(),
            )

        // Android 16 (API 36+) native Live Updates ProgressStyle & status-bar promoted chip
        if (Build.VERSION.SDK_INT >= 36) {
            val appliedLiveUpdate = runCatching {
                val styleCls = Class.forName("android.app.Notification\$ProgressStyle")
                val segCls = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                val style = styleCls.getConstructor().newInstance()
                val seg = segCls.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
                styleCls.getMethod("addProgressSegment", segCls).invoke(style, seg)
                styleCls.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(style, progressPct)
                styleCls.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(style, true)
                builder.setStyle(style as Notification.Style)
                runCatching {
                    val bCls = builder.javaClass
                    bCls.getMethod("setShortCriticalText", CharSequence::class.java)
                        .invoke(builder, "Sol·步$step")
                }
                true
            }.getOrDefault(false)
            if (!appliedLiveUpdate) {
                builder.setProgress(100, progressPct, false)
            }
        } else {
            builder.setProgress(100, progressPct, false)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "SolBgTaskService"
        private const val ACTION_STOP_TASK = "ai.sol.next.action.STOP_BG_TASK"
        private const val CHANNEL_ID = "sol_next_bg_task"
        private const val CONFIRM_CHANNEL_ID = "sol_next_confirm_alert"
        private const val REPORT_CHANNEL_ID = "sol_next_task_report"
        private const val NOTIF_ID = 9101
        private const val CONFIRM_NOTIF_ID = 9102
        private const val REPORT_NOTIF_ID = 9104
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_TOKEN = "token"

        /**
         * Posts an expandable BigTextStyle heads-up notification carrying the full Task Report
         * whenever a task finishes while the user is inside another app (e.g. Pinduoduo / Taobao),
         * tapping opens Sol Next straight to Screen 2 (`任务执行 · 任务报告`)!
         */
        fun notifyTaskCompleted(
            context: Context,
            taskTitle: String,
            reportText: String,
            verified: Boolean = true,
        ) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (!nm.areNotificationsEnabled()) return
                if (nm.getNotificationChannel(REPORT_CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        REPORT_CHANNEL_ID,
                        "任务完成与结果报告",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "任务执行完毕后立即展示结果摘要，点击直达完整任务报告"
                        enableVibration(true)
                    }
                    nm.createNotificationChannel(ch)
                }
                val openIntent = Intent(context, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_TASKS)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    REPORT_NOTIF_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val cleanBody = reportText
                    .replace(Regex("""[*#`_>]+"""), "")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .ifBlank { "任务已执行完成，点击查看完整报告。" }
                val header = if (verified) "✓ 任务报告：${taskTitle.take(36)}" else "任务已完成：${taskTitle.take(36)}"
                val notif = Notification.Builder(context, REPORT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_sol_next)
                    .setContentTitle(header)
                    .setContentText(cleanBody.take(120))
                    .setStyle(Notification.BigTextStyle().bigText(cleanBody.take(600)))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(REPORT_NOTIF_ID, notif)
            }
        }

        fun clearTaskReportNotice(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(REPORT_NOTIF_ID)
            }
        }

        /**
         * Posts a high-priority heads-up notification when a background task pauses for a
         * user safety confirmation so the user NEVER misses it while using another app.
         */
        fun notifyConfirmationNeeded(context: Context, title: String, detail: String) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                // POST_NOTIFICATIONS may be denied on API 33+: skip silently instead of posting.
                if (!nm.areNotificationsEnabled()) return
                if (nm.getNotificationChannel(CONFIRM_CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        CONFIRM_CHANNEL_ID,
                        "高风险操作安全确认提醒",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "后台任务遇到敏感操作等待确认时立即弹窗提醒，避免任务无声卡住"
                        enableVibration(true)
                    }
                    nm.createNotificationChannel(ch)
                }
                val openIntent = Intent(context, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    CONFIRM_NOTIF_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val body = detail.ifBlank { "点击打开 Sol Next 确认或拒绝本次敏感操作" }
                val notif = Notification.Builder(context, CONFIRM_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_sol_next)
                    .setContentTitle("⚠ 需要确认：${title.take(44)}")
                    .setContentText(body.take(120))
                    .setStyle(Notification.BigTextStyle().bigText(body.take(360)))
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setAutoCancel(true)
                    .setOngoing(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(CONFIRM_NOTIF_ID, notif)
            }
        }

        fun clearConfirmationNotice(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(CONFIRM_NOTIF_ID)
            }
        }

        @Volatile
        private var activeInstance: SolBgTaskService? = null

        @Volatile
        private var activeToken: String? = null

        private val tokenLock = Any()

        /** Starts (or takes over) foreground keep-alive for [token]. Call synchronously when a task starts. */
        fun start(context: Context, token: String, title: String, status: String) {
            val safeTitle = title.take(48).ifBlank { "Sol Next 任务执行中" }
            val safeStatus = status.take(96).ifBlank { "正在稳定保活运行…" }
            val running = synchronized(tokenLock) {
                activeToken = token
                activeInstance
            }
            if (running != null) {
                running.updateLiveNotification(safeTitle, safeStatus)
                return
            }
            runCatching {
                val intent = Intent(context, SolBgTaskService::class.java).apply {
                    putExtra(EXTRA_TOKEN, token)
                    putExtra(EXTRA_TITLE, safeTitle)
                    putExtra(EXTRA_STATUS, safeStatus)
                }
                context.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "startForegroundService failed: ${it.message}")
            }
        }

        /** Updates the live notification in-process without calling startForegroundService() from background. */
        fun update(context: Context, token: String, title: String, status: String) {
            val running = synchronized(tokenLock) {
                if (activeToken != token) return
                activeInstance
            }
            val safeTitle = title.take(48).ifBlank { "Sol Next 任务执行中" }
            val safeStatus = status.take(96)
            if (running != null) {
                running.updateLiveNotification(safeTitle, safeStatus)
                return
            }
            // Only attempt foreground service start if we don't yet have a live instance.
            runCatching {
                val intent = Intent(context, SolBgTaskService::class.java).apply {
                    putExtra(EXTRA_TOKEN, token)
                    putExtra(EXTRA_TITLE, safeTitle)
                    putExtra(EXTRA_STATUS, safeStatus)
                }
                context.startForegroundService(intent)
            }
        }

        fun startOrUpdate(context: Context, title: String, status: String) {
            val tok = activeToken ?: "legacy"
            start(context, tok, title, status)
        }

        /** Stops keep-alive ONLY if [token] still owns the active foreground session (prevents A->B race!). */
        fun stop(context: Context, token: String? = null) {
            val running = synchronized(tokenLock) {
                if (token != null && activeToken != null && activeToken != token) {
                    return
                }
                activeToken = null
                activeInstance
            }
            if (running != null) {
                context.mainExecutor.execute { running.finishIfIdle() }
            }
            // If onStartCommand has not run, it will promote and then handle the idle token.
        }
    }
}
