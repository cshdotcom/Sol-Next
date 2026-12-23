/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.R
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.os.SolAndroid17Compat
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
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Android 14–17 Foreground Service keep-alive & Live Updates promoted chip for Sol Next tasks.
 *
 * Anti-interruption guarantees:
 *  - Reference-counted token set (`activeTokens`) prevents one finishing virtual screen,
 *    routine, or task from prematurely stopping the foreground service or releasing
 *    `WakeLock`/`WifiLock` while other concurrent tokens remain active.
 *  - Always satisfies `startForeground(...)` (with safe fallback notification/type) before
 *    calling `stopSelf()` so Android 12–17 never throws `ForegroundServiceDidNotStartInTimeException`.
 *  - Step updates mutate the active notification directly via [NotificationManager.notify] and
 *    renew wake locks in-process instead of re-calling `startForegroundService()` from background
 *    (avoiding Android 12–17 `ForegroundServiceStartNotAllowedException`).
 *  - Holds BOTH `PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`)
 *    so CPU + TCP/HTTP2 streams stay alive across backgrounding and screen-off.
 */
class SolBgTaskService : Service() {
    private val lockOpsLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lockRenewalFuture: ScheduledFuture<*>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var latestStartId = 0
    private var foregroundStarted = false
    private var stepCounter = 0
    private var lastNotifyAtMs = 0L
    private var pendingNotifPayload: TokenState? = null
    private var pendingNotifFuture: ScheduledFuture<*>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        // The promotion deadline starts before onStartCommand is dispatched.
        val promoted = promoteForegroundSafely("Sol Next 任务执行中", "正在稳定保活运行，可自由切换应用")
        synchronized(tokenLock) {
            activeInstance = this
            foregroundStarted = promoted
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        ensureChannel()
        synchronized(tokenLock) { activeInstance = this }

        if (intent?.action == ACTION_STOP_TASK) {
            val promoted = promoteForegroundSafely("正在停止后台任务", "清理保活会话…")
            synchronized(tokenLock) { foregroundStarted = promoted }
            val solApp = application as? ai.sol.next.SolNextApp
            val stopping = synchronized(tokenLock) { activeTokens.toSet() }
            solApp?.stopDotReply()
            solApp?.stopCodexMobileService()
            runCatching { solApp?.session?.stopCurrent() }
            runCatching {
                solApp?.parallelTasks?.let { manager ->
                    manager.tasks.value.filter { it.status == ai.sol.next.hub.ParallelTaskStatus.RUNNING }
                        .forEach { manager.stopTask(it.id) }
                }
            }
            runCatching {
                val pool = solApp?.vscreenPool
                if (pool != null) {
                    val snap = pool.snapshot.value
                    if (snap.activeCount > 0 || snap.slots.any { it.status == "running" || it.humanTakeover }) {
                        pool.stopAllActiveTasks()
                    }
                }
            }
            synchronized(tokenLock) {
                activeTokens.removeAll(stopping)
                tokenStates.keys.removeAll(stopping)
            }
            if (finishIfIdle()) return START_NOT_STICKY
            return START_STICKY
        }

        val token = intent?.getStringExtra(EXTRA_TOKEN)
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Sol Next 任务执行中" }
        val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "正在稳定保活运行，可自由切换应用" }
        val extraCurrent = intent?.getIntExtra(EXTRA_CURRENT_STEP, -1)?.takeIf { it >= 0 }
        val extraTotal = intent?.getIntExtra(EXTRA_TOTAL_STEPS, -1)?.takeIf { it > 0 }

        // Android 12–17 requires a valid startForeground() call on every startForegroundService()
        // delivery even when the task already finished or an explicit FGS type is rejected.
        val promotedNow = true
        run {
            if (stepCounter == 0) stepCounter = 1
            val promoted = promoteForegroundSafely(title, status, extraCurrent, extraTotal)
            if (!promoted) {
                synchronized(tokenLock) {
                    if (activeInstance === this) activeInstance = null
                    foregroundStarted = false
                    pendingNotifPayload = null
                    pendingNotifFuture?.cancel(false)
                    pendingNotifFuture = null
                }
                bgExecutor.execute { releaseLocks() }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            synchronized(tokenLock) {
                activeInstance = this
                foregroundStarted = true
                lastNotifyAtMs = SystemClock.uptimeMillis()
            }
        }
        if (finishIfIdle()) return START_NOT_STICKY
        val activeDisplay = synchronized(tokenLock) {
            if (token != null && token in activeTokens) {
                val st = tokenStates[token] ?: TokenState(title, status, extraCurrent, extraTotal)
                st.copy(title = formatNotificationTitle(st.title, activeTokens.size))
            } else {
                val lastTok = activeTokens.lastOrNull()
                if (lastTok != null) {
                    val st = tokenStates[lastTok] ?: TokenState(title, status, extraCurrent, extraTotal)
                    st.copy(title = formatNotificationTitle(st.title, activeTokens.size))
                } else {
                    null
                }
            }
        }
        if (promotedNow) {
            bgExecutor.execute { acquireLocks() }
        }
        if (activeDisplay != null && (!promotedNow || activeDisplay.title != title || activeDisplay.status != status)) {
            bgExecutor.execute {
                updateLiveNotification(
                    title = activeDisplay.title,
                    status = activeDisplay.status,
                    currentStep = activeDisplay.currentStep,
                    totalSteps = activeDisplay.totalSteps,
                    incrementStep = !promotedNow,
                    ensureLocks = false,
                )
            }
        }
        return START_STICKY
    }

    /**
     * Promotes this service to foreground safely, falling back from SPECIAL_USE + rich Live Update
     * notification to a minimal standard foreground notification on SecurityException / OEM errors.
     */
    private fun promoteForegroundSafely(
        title: String,
        status: String,
        currentStep: Int? = null,
        totalSteps: Int? = null,
    ): Boolean {
        val primaryNotif = runCatching { buildNotification(title, status, stepCounter.coerceAtLeast(1), currentStep, totalSteps) }
            .getOrElse { buildMinimalFallbackNotification(title, status) }
        val promotedPrimary = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, primaryNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, primaryNotif)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Primary startForeground failed (${err.javaClass.simpleName}): ${err.message}")
        }.getOrDefault(false)
        if (promotedPrimary) return true

        val fallbackNotif = buildMinimalFallbackNotification(title, status)
        return runCatching {
            startForeground(NOTIF_ID, fallbackNotif)
            true
        }.onFailure { err ->
            Log.w(TAG, "Fallback startForeground failed (${err.javaClass.simpleName}): ${err.message}")
        }.getOrDefault(false)
    }

    private fun buildMinimalFallbackNotification(title: String, status: String): Notification {
        ensureChannel()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title.ifBlank { "Sol Next 后台保活" })
            .setContentText(status.ifBlank { "正在运行…" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        synchronized(tokenLock) {
            if (activeInstance === this) activeInstance = null
            foregroundStarted = false
            pendingNotifPayload = null
            pendingNotifFuture?.cancel(false)
            pendingNotifFuture = null
        }
        releaseLocks()
        super.onDestroy()
    }

    internal fun updateLiveNotification(
        title: String,
        status: String,
        currentStep: Int? = null,
        totalSteps: Int? = null,
        incrementStep: Boolean = true,
        ensureLocks: Boolean = false,
    ): Boolean {
        var shouldPostNow = false
        var notifStep = 1
        val active = synchronized(tokenLock) {
            if (activeInstance !== this || !foregroundStarted || activeTokens.isEmpty()) return@synchronized false
            if (incrementStep) {
                stepCounter = (stepCounter + 1).coerceAtMost(99)
            }
            notifStep = stepCounter.coerceAtLeast(1)
            val nowMs = SystemClock.uptimeMillis()
            val elapsed = nowMs - lastNotifyAtMs
            if (lastNotifyAtMs > 0L && elapsed in 0L until NOTIF_THROTTLE_MS) {
                // Coalesce burst updates and flush the latest status once the 250ms throttle window elapses.
                pendingNotifPayload = TokenState(title, status, currentStep, totalSteps)
                val remainingMs = (NOTIF_THROTTLE_MS - elapsed).coerceAtLeast(1L)
                if (pendingNotifFuture == null || pendingNotifFuture?.isDone == true) {
                    pendingNotifFuture = bgExecutor.schedule(
                        { flushPendingNotification() },
                        remainingMs,
                        TimeUnit.MILLISECONDS,
                    )
                }
            } else {
                lastNotifyAtMs = nowMs
                pendingNotifPayload = null
                pendingNotifFuture?.cancel(false)
                pendingNotifFuture = null
                shouldPostNow = true
            }
            true
        }
        if (!active) return false
        if (ensureLocks) {
            acquireLocks()
        }
        if (shouldPostNow) {
            postNotificationNow(title, status, notifStep, currentStep, totalSteps)
        }
        return true
    }

    private fun flushPendingNotification() {
        val (payload, step) = synchronized(tokenLock) {
            pendingNotifFuture = null
            if (activeInstance !== this || !foregroundStarted || activeTokens.isEmpty()) {
                pendingNotifPayload = null
                return
            }
            val p = pendingNotifPayload ?: return
            pendingNotifPayload = null
            lastNotifyAtMs = SystemClock.uptimeMillis()
            p to stepCounter.coerceAtLeast(1)
        }
        postNotificationNow(payload.title, payload.status, step, payload.currentStep, payload.totalSteps)
    }

    @Volatile private var lastPostedNotifKey: String = ""
    @Volatile private var lastPostedNotifAtMs: Long = 0L

    private fun postNotificationNow(
        title: String,
        status: String,
        step: Int,
        currentStep: Int?,
        totalSteps: Int?,
    ) {
        val key = "$title|$status|$currentStep|$totalSteps"
        val nowMs = SystemClock.uptimeMillis()
        if (key == lastPostedNotifKey && (nowMs - lastPostedNotifAtMs) < 1_500L) return
        lastPostedNotifKey = key
        lastPostedNotifAtMs = nowMs
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return@runCatching
            if (!nm.areNotificationsEnabled()) return@runCatching
            nm.notify(NOTIF_ID, buildNotification(title, status, step, currentStep, totalSteps))
        }
    }

    internal fun renewServiceLocks() {
        val active = synchronized(tokenLock) {
            activeInstance === this && foregroundStarted && activeTokens.isNotEmpty()
        }
        if (active) {
            acquireLocks()
        }
    }

    private fun finishIfIdle(): Boolean {
        // Token updates can originate on workers; Android service lifecycle calls must not.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { finishIfIdle() }
            return false
        }
        val shouldFinish = synchronized(tokenLock) {
            stopIdleForeground(
                current = activeInstance === this,
                activeCount = activeTokens.size,
                startId = latestStartId,
                stopLatest = { stopSelfResult(it) },
            ) {
                activeInstance = null
                foregroundStarted = false
                pendingNotifPayload = null
                pendingNotifFuture?.cancel(false)
                pendingNotifFuture = null
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
            }
        }
        if (shouldFinish) bgExecutor.execute {
            // A new delivered start can reuse the instance before onDestroy.
            if (!synchronized(tokenLock) { activeInstance === this && foregroundStarted }) releaseLocks()
        }
        return shouldFinish
    }

    private fun acquireLocks() {
        val active = synchronized(tokenLock) {
            activeInstance === this && foregroundStarted && activeTokens.isNotEmpty()
        }
        if (!active) return
        synchronized(lockOpsLock) {
            runCatching {
                val pm = getSystemService(PowerManager::class.java) ?: return@runCatching
                val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SolNext:BgTaskKeepAlive").apply {
                    setReferenceCounted(false)
                    wakeLock = this
                }
                // Refresh 30-minute lease on 0 -> 1 start and 15-minute heartbeat so long multi-screen / game runs never lose wake lock.
                wl.acquire(WAKE_LOCK_LEASE_MS)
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
            lockRenewalFuture?.cancel(false)
            lockRenewalFuture = bgExecutor.schedule(
                { renewServiceLocks() },
                WAKE_LOCK_RENEW_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun releaseLocks() {
        synchronized(lockOpsLock) {
            lockRenewalFuture?.cancel(false)
            lockRenewalFuture = null
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
            wakeLock = null
            runCatching {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            }
            wifiLock = null
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "后台任务防中断保活", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保障 Sol Next 任务在切后台、锁屏或网络波动时持续运行不被系统冻结"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        if (Build.VERSION.SDK_INT >= SolAndroid17Compat.ANDROID_16_API &&
            nm.getNotificationChannel(LIVE_UPDATE_CHANNEL_ID) == null
        ) {
            // Android 16/17 Live Updates REQUIRE IMPORTANCE_DEFAULT+ (IMPORTANCE_LOW is silently disqualified!).
            // Silence sound, vibration & lights explicitly so the promoted status-bar chip stays 100% unobtrusive.
            val liveCh = NotificationChannel(
                LIVE_UPDATE_CHANNEL_ID,
                "实时任务状态胶囊 (Live Updates)",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "在 Android 16/17 状态栏与锁屏实时显示多屏任务与后台游戏运行进度"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(liveCh)
        }
    }

    /**
     * Android 16 & Android 17 (API 36/37) Live Updates (`Notification.ProgressStyle` + promoted
     * ongoing status-bar chip + 1-tap `停止任务` action) with seamless fallback on API < 36 or
     * when promoted notifications are not granted.
     */
    private fun buildNotification(
        title: String,
        status: String,
        step: Int,
        currentStep: Int? = null,
        totalSteps: Int? = null,
    ): Notification {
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
        // Compute a real percentage ONLY when total step count is explicitly known (never fabricate fake %!).
        val parsedPair = if (currentStep == null || totalSteps == null || totalSteps <= 0) {
            extractKnownStepProgress(status)
        } else {
            null
        }
        val resolvedCurrent = currentStep ?: parsedPair?.first
        val resolvedTotal = totalSteps?.takeIf { it > 0 } ?: parsedPair?.second
        val knownPct: Int? = if (resolvedCurrent != null && resolvedTotal != null && resolvedTotal > 0 && resolvedCurrent >= 0) {
            ((resolvedCurrent.coerceAtMost(resolvedTotal) * 100) / resolvedTotal).coerceIn(0, 100)
        } else {
            null
        }
        val contentLine = if (knownPct != null) {
            "$knownPct% · $status"
        } else {
            "步骤 $step · $status"
        }
        val builder = Notification.Builder(this, activeTaskChannelId())
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title)
            .setContentText(contentLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(
                Notification.Action.Builder(null, "停止全部任务", stopPi).build(),
            )

        // Android 16 & Android 17 (API 36+) native Live Updates ProgressStyle & promoted ongoing chip
        if (Build.VERSION.SDK_INT >= SolAndroid17Compat.ANDROID_16_API) {
            val shortLabel = when {
                knownPct != null -> "$knownPct%"
                title.contains("多虚拟屏") -> "Sol多屏"
                else -> "Sol#$step"
            }
            if (SolAndroid17Compat.canPostPromotedNotifications(this)) {
                runCatching {
                    builder.extras.putBoolean(SolAndroid17Compat.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                }
                setRequestPromotedOngoingMethod?.let { m ->
                    runCatching { m.invoke(builder, true) }
                }
                setShortCriticalTextMethod?.let { m ->
                    runCatching { m.invoke(builder, shortLabel) }
                }
            }
            val appliedLiveUpdate = runCatching {
                val bridge = progressStyleBridge ?: return@runCatching false
                val style = bridge.styleCtor.newInstance()
                val seg = bridge.segmentCtor.newInstance(100)
                bridge.addSegment.invoke(style, seg)
                if (knownPct != null) {
                    bridge.setProgress.invoke(style, knownPct)
                    bridge.setStyledByProgress.invoke(style, true)
                } else {
                    val setIndet = bridge.setProgressIndeterminate ?: return@runCatching false
                    setIndet.invoke(style, true)
                }
                builder.setStyle(style as Notification.Style)
                true
            }.getOrDefault(false)
            if (!appliedLiveUpdate) {
                if (knownPct != null) {
                    builder.setProgress(100, knownPct, false)
                } else {
                    builder.setProgress(0, 0, true)
                }
            }
        } else {
            if (knownPct != null) {
                builder.setProgress(100, knownPct, false)
            } else {
                builder.setProgress(0, 0, true)
            }
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "SolBgTaskService"
        private const val ACTION_STOP_TASK = "ai.sol.next.action.STOP_BG_TASK"
        private const val CHANNEL_ID = "sol_next_bg_task"
        internal const val LIVE_UPDATE_CHANNEL_ID = "sol_next_live_update_v2"
        private const val CONFIRM_CHANNEL_ID = "sol_next_confirm_alert"
        private const val REPORT_CHANNEL_ID = "sol_next_task_report"
        private const val NOTIF_ID = 9101
        private const val CONFIRM_NOTIF_ID = 9102
        private const val REPORT_NOTIF_ID = 9104
        internal const val WAKE_LOCK_LEASE_MS = 30 * 60_000L
        internal const val WAKE_LOCK_RENEW_INTERVAL_MS = 15 * 60_000L
        internal const val NOTIF_THROTTLE_MS = 250L
        private val bgExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "sol-bg-task-worker").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_CURRENT_STEP = "current_step"
        private const val EXTRA_TOTAL_STEPS = "total_steps"

        /** Pure JVM-testable channel selector: Android 16/17 Live Updates require silent IMPORTANCE_DEFAULT+. */
        internal fun activeTaskChannelId(sdkInt: Int = Build.VERSION.SDK_INT): String =
            if (sdkInt >= SolAndroid17Compat.ANDROID_16_API) LIVE_UPDATE_CHANNEL_ID else CHANNEL_ID

        private val KNOWN_PROGRESS_REGEX = Regex("""\((\d{1,3})/(\d{1,3})\)""")

        private fun extractKnownStepProgress(status: String): Pair<Int, Int>? {
            val m = KNOWN_PROGRESS_REGEX.find(status) ?: return null
            val cur = m.groupValues[1].toIntOrNull() ?: return null
            val tot = m.groupValues[2].toIntOrNull() ?: return null
            if (tot <= 0 || cur < 0 || cur > tot) return null
            return cur to tot
        }

        private class ProgressStyleBridge(
            val styleCtor: Constructor<*>,
            val segmentCtor: Constructor<*>,
            val addSegment: Method,
            val setProgress: Method,
            val setStyledByProgress: Method,
            val setProgressIndeterminate: Method?,
        )

        private val progressStyleBridge: ProgressStyleBridge? by lazy {
            runCatching {
                val styleCls = Class.forName("android.app.Notification\$ProgressStyle")
                val segCls = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                ProgressStyleBridge(
                    styleCtor = styleCls.getConstructor(),
                    segmentCtor = segCls.getConstructor(Int::class.javaPrimitiveType),
                    addSegment = styleCls.getMethod("addProgressSegment", segCls),
                    setProgress = styleCls.getMethod("setProgress", Int::class.javaPrimitiveType),
                    setStyledByProgress = styleCls.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType),
                    setProgressIndeterminate = runCatching {
                        styleCls.getMethod("setProgressIndeterminate", Boolean::class.javaPrimitiveType)
                    }.getOrNull(),
                )
            }.getOrNull()
        }

        private val setRequestPromotedOngoingMethod: Method? by lazy {
            if (Build.VERSION.SDK_INT < SolAndroid17Compat.ANDROID_16_API) return@lazy null
            runCatching {
                Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
            }.getOrNull()
        }

        private val setShortCriticalTextMethod: Method? by lazy {
            runCatching {
                Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java)
            }.getOrNull() ?: runCatching {
                Notification.Builder::class.java.getMethod("setShortCriticalText", CharSequence::class.java)
            }.getOrNull()
        }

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

        private data class TokenState(
            val title: String,
            val status: String,
            val currentStep: Int? = null,
            val totalSteps: Int? = null,
        )

        @Volatile
        private var activeInstance: SolBgTaskService? = null

        private val activeTokens: MutableSet<String> = LinkedHashSet()
        private val tokenStates: MutableMap<String, TokenState> = LinkedHashMap()

        private val tokenLock = Any()

        private fun formatNotificationTitle(title: String, activeCount: Int): String =
            if (activeCount > 1) "${title.take(36)}（+${activeCount - 1} 项并行）" else title

        fun activeTokenCount(): Int = synchronized(tokenLock) { activeTokens.size }

        /** An Android background start can be refused between submission and the first CLI event.
         * Reuse an existing token only. Never recreate a finished task or resubmit its request. */
        internal fun restoreOnResume(context: Context) {
            val (key, state) = synchronized(tokenLock) {
                if (activeInstance != null) return
                val key = activeTokens.lastOrNull() ?: return
                key to (tokenStates[key] ?: return)
            }
            update(context, key, state.title, state.status, state.currentStep, state.totalSteps)
        }

        /** Starts (or joins) foreground keep-alive for [token]. Call synchronously when a task starts. */
        fun start(
            context: Context,
            token: String,
            title: String,
            status: String,
            currentStep: Int? = null,
            totalSteps: Int? = null,
        ) {
            val safeTitle = title.take(48).ifBlank { "Sol Next 任务执行中" }
            val safeStatus = status.take(96).ifBlank { "正在稳定保活运行…" }
            var becameActiveFromZero = false
            val (running, count) = synchronized(tokenLock) {
                becameActiveFromZero = activeTokens.isEmpty()
                activeTokens.add(token)
                tokenStates[token] = TokenState(safeTitle, safeStatus, currentStep, totalSteps)
                activeInstance to activeTokens.size
            }
            val displayTitle = formatNotificationTitle(safeTitle, count)
            if (running != null) {
                val canUpdate = synchronized(tokenLock) {
                    activeInstance === running && running.foregroundStarted && activeTokens.isNotEmpty()
                }
                if (canUpdate) {
                    val acquireNow = becameActiveFromZero
                    bgExecutor.execute {
                        running.updateLiveNotification(
                            title = displayTitle,
                            status = safeStatus,
                            currentStep = currentStep,
                            totalSteps = totalSteps,
                            ensureLocks = acquireNow,
                        )
                    }
                    return
                }
                val stillStartingOrEmpty = synchronized(tokenLock) { activeInstance != null || activeTokens.isEmpty() }
                if (stillStartingOrEmpty) return
            }
            runCatching {
                val intent = Intent(context, SolBgTaskService::class.java).apply {
                    putExtra(EXTRA_TOKEN, token)
                    putExtra(EXTRA_TITLE, displayTitle)
                    putExtra(EXTRA_STATUS, safeStatus)
                    if (currentStep != null) putExtra(EXTRA_CURRENT_STEP, currentStep)
                    if (totalSteps != null) putExtra(EXTRA_TOTAL_STEPS, totalSteps)
                }
                context.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "startForegroundService failed: ${it.message}")
            }
        }

        /** Updates the live notification in-process without calling startForegroundService() from background. */
        fun update(
            context: Context,
            token: String,
            title: String,
            status: String,
            currentStep: Int? = null,
            totalSteps: Int? = null,
        ) {
            val safeTitle = title.take(48).ifBlank { "Sol Next 任务执行中" }
            val safeStatus = status.take(96)
            val (running, count) = synchronized(tokenLock) {
                if (token !in activeTokens) return
                tokenStates[token] = TokenState(safeTitle, safeStatus, currentStep, totalSteps)
                activeInstance to activeTokens.size
            }
            val displayTitle = formatNotificationTitle(safeTitle, count)
            if (running != null) {
                bgExecutor.execute {
                    running.updateLiveNotification(
                        title = displayTitle,
                        status = safeStatus,
                        currentStep = currentStep,
                        totalSteps = totalSteps,
                        ensureLocks = false,
                    )
                }
                return
            }
            // Only attempt foreground service start if we don't yet have a live instance and are permitted.
            val appInFg = runCatching {
                (context.applicationContext as? ai.sol.next.SolNextApp)?.session?.appInForeground?.value == true
            }.getOrDefault(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !appInFg) {
                // Avoid Android 12–17 ForegroundServiceStartNotAllowedException when updating from background.
                return
            }
            val stillNeedsStart = synchronized(tokenLock) { token in activeTokens && activeInstance == null }
            if (!stillNeedsStart) return
            runCatching {
                val intent = Intent(context, SolBgTaskService::class.java).apply {
                    putExtra(EXTRA_TOKEN, token)
                    putExtra(EXTRA_TITLE, displayTitle)
                    putExtra(EXTRA_STATUS, safeStatus)
                    if (currentStep != null) putExtra(EXTRA_CURRENT_STEP, currentStep)
                    if (totalSteps != null) putExtra(EXTRA_TOTAL_STEPS, totalSteps)
                }
                context.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "startForegroundService (update) failed: ${it.message}")
            }
        }

        /** Renews the 30-min PARTIAL_WAKE_LOCK & WifiLock lease in-process for long-running mega-tasks. */
        fun renewLocks(context: Context, token: String) {
            val running = synchronized(tokenLock) {
                if (token !in activeTokens) return
                activeInstance
            }
            if (running != null) {
                bgExecutor.execute { running.renewServiceLocks() }
            }
        }

        fun startOrUpdate(context: Context, title: String, status: String) {
            val tok = synchronized(tokenLock) { activeTokens.lastOrNull() } ?: "legacy"
            start(context, tok, title, status)
        }

        /**
         * Releases [token] from the reference-counted set. Only stops the foreground service and
         * releases WakeLock/WifiLock when ALL concurrent tokens have finished (or when [token] is null).
         */
        fun stop(context: Context, token: String? = null) {
            var remainingDisplay: TokenState? = null
            var shouldStop = false
            val running = synchronized(tokenLock) {
                if (token != null) {
                    activeTokens.remove(token)
                    tokenStates.remove(token)
                } else {
                    activeTokens.clear()
                    tokenStates.clear()
                }
                if (activeTokens.isEmpty()) {
                    shouldStop = true
                } else {
                    val nextTok = activeTokens.last()
                    val st = tokenStates[nextTok] ?: TokenState("Sol Next 任务执行中", "正在稳定保活运行…")
                    remainingDisplay = st.copy(title = formatNotificationTitle(st.title, activeTokens.size))
                }
                activeInstance
            }
            if (running != null) {
                if (shouldStop) {
                    running.mainHandler.post { running.finishIfIdle() }
                } else {
                    val st = remainingDisplay ?: return
                    bgExecutor.execute {
                        running.updateLiveNotification(
                            title = st.title,
                            status = st.status,
                            currentStep = st.currentStep,
                            totalSteps = st.totalSteps,
                            incrementStep = false,
                            ensureLocks = false,
                        )
                    }
                }
            }
            // If onStartCommand has not run yet, it will promote foreground safely and then call finishIfIdle().
        }
    }
}

/** Called under tokenLock on the main thread; a pending newer start must retain foreground. */
internal fun stopIdleForeground(
    current: Boolean,
    activeCount: Int,
    startId: Int,
    stopLatest: (Int) -> Boolean,
    onStopped: () -> Unit,
): Boolean {
    if (!current || activeCount != 0 || startId <= 0) return false
    if (!stopLatest(startId)) return false
    onStopped()
    return true
}
