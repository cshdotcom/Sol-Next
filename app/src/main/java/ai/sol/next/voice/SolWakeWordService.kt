/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Offline Wake-Word FGS)
 */

package ai.sol.next.voice

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * Low-power Foreground Service (`FOREGROUND_SERVICE_TYPE_MICROPHONE`) keeping offline
 * `Hi, 阿比比` voice wake-word standby active cleanly on Android 14/15/16.
 */
class SolWakeWordService : Service() {

    @Volatile private var isForegroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? SolNextApp
        val phrase = app?.realtimeVoicePrefs?.state?.value?.wakePhrase
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        val notification = buildNotificationSafe(phrase, app)

        if (intent?.action == ACTION_STOP) {
            if (!isForegroundActive && startedAsFgs) {
                promoteForegroundForShutdown(notification, hasMicPerm)
            }
            app?.realtimeVoicePrefs?.setWakeWordEnabled(false)
            app?.wakeWord?.stop()
            stopForegroundSafely()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Prevent START_STICKY restarts from creating a zombie FGS when wake word is disabled,
        // while still satisfying ServiceRecord.fgRequired before stopSelf() if launched via startForegroundService.
        if (app?.realtimeVoicePrefs?.state?.value?.wakeWordEnabled != true || !hasMicPerm) {
            if (!isForegroundActive && (startedAsFgs || intent != null)) {
                promoteForegroundForShutdown(notification, hasMicPerm)
            }
            app?.wakeWord?.stop()
            stopForegroundSafely()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val micPromoted = runCatching {
            // FOREGROUND_SERVICE_TYPE_MICROPHONE requires Android 11 (API 30 / Build.VERSION_CODES.R)+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        }.getOrDefault(false)

        if (!micPromoted) {
            // Android 12-16: attempt a fallback startForeground() before stopSelf() to avoid
            // ForegroundServiceDidNotStartInTimeException when microphone FGS is restricted.
            if (!isForegroundActive) {
                promoteForegroundForShutdown(notification, hasMicPerm = false)
            }
            app.wakeWord.stop()
            stopForegroundSafely()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        isForegroundActive = true
        activeInstance = this
        runningPhrase = phrase
        app.wakeWord.start()
        return START_STICKY
    }

    private fun promoteForegroundForShutdown(notification: Notification, hasMicPerm: Boolean) {
        if (hasMicPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ok = runCatching {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                true
            }.getOrDefault(false)
            if (ok) {
                isForegroundActive = true
                return
            }
        }
        val fallbackOk = runCatching {
            if (Build.VERSION.SDK_INT in Build.VERSION_CODES.R..Build.VERSION_CODES.TIRAMISU) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        }.getOrElse {
            runCatching {
                startForeground(NOTIF_ID, notification)
                true
            }.getOrDefault(false)
        }
        if (fallbackOk) {
            isForegroundActive = true
        }
    }

    private fun stopForegroundSafely() {
        if (isForegroundActive) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
        }
    }

    /** Updates the live foreground notification cleanly when the user edits the wake phrase. */
    fun updateNotification(phrase: String) {
        val clean = phrase.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE }
        if (clean == runningPhrase) return
        runningPhrase = clean
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotificationSafe(clean, application as? SolNextApp))
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
            runningPhrase = null
        }
        stopForegroundSafely()
        (application as? SolNextApp)?.wakeWord?.stop()
        super.onDestroy()
    }

    private fun buildNotificationSafe(phrase: String, app: SolNextApp?): Notification {
        return runCatching { buildNotification(phrase, app) }.getOrElse {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle("小星人「阿比比」语音待命中")
                .setContentText("说出「$phrase」即可唤醒")
                .setOngoing(true)
                .build()
        }
    }

    private fun buildNotification(phrase: String, app: SolNextApp?): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "语音唤醒待命（Hi, 阿比比）",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持低功耗语音唤醒待命，说出「$phrase」即可唤醒 Sol Next"
                setShowBadge(false)
            }
            nm?.createNotificationChannel(ch)
        }
        val openIntent = Intent(this, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this, 9501, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, SolWakeWordService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 9502, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val offlineReady = app != null && runCatching { SolSenseVoiceModelManager.isReady(app) }.getOrDefault(false)
        val modeLabel = if (offlineReady) "端侧离线语音监听" else "本地降噪 + 语音唤醒"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle("小星人「阿比比」语音待命中")
            .setContentText("说出「$phrase」即可随时唤醒 · $modeLabel")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "暂停唤醒", stopPi).build())
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sol_wake_word_standby_v1"
        private const val NOTIF_ID = 9509
        const val ACTION_STOP = "ai.sol.next.action.STOP_WAKE_WORD"
        private const val EXTRA_STARTED_AS_FGS = "sol_started_as_fgs"

        @Volatile private var activeInstance: SolWakeWordService? = null
        @Volatile private var runningPhrase: String? = null

        fun updateNotification(phrase: String) {
            activeInstance?.updateNotification(phrase)
        }

        fun sync(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            if (!enabled) {
                runningPhrase = null
                runCatching { appCtx.stopService(Intent(appCtx, SolWakeWordService::class.java)) }
                return
            }
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return
            }
            val solApp = appCtx as? SolNextApp
            if (solApp != null && !solApp.realtimeVoicePrefs.state.value.wakeWordEnabled) {
                return
            }
            val phrase = solApp?.realtimeVoicePrefs?.state?.value?.wakePhrase
                ?: SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE
            val existing = activeInstance
            if (existing != null) {
                if (runningPhrase != phrase) {
                    existing.updateNotification(phrase)
                }
                solApp?.wakeWord?.start()
                return
            }
            val i = Intent(appCtx, SolWakeWordService::class.java).apply {
                putExtra(EXTRA_STARTED_AS_FGS, true)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, i)
            }
        }
    }
}
