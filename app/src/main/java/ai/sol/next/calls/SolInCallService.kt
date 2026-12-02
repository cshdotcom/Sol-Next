/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.calls

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.OutcomeReceiver
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.InCallService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList

/** Non-UI companion InCallService; the user's native dialer retains call UI and ringtones. */
class SolInCallService : InCallService() {
    private val runtime get() = (application as SolNextApp).calls
    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = runtime.onCallChanged(this@SolInCallService, call)
        override fun onDetailsChanged(call: Call, details: Call.Details) = runtime.onCallChanged(this@SolInCallService, call)
    }
    private val attached = mutableSetOf<Call>()
    private val muteState = TelecomMuteState(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    internal val telecomMuted: Boolean?
        get() {
            seedMuteFromAudioStateIfUnset()
            return muteState.value
        }
    internal var muteObservationRevision: Long = 0L
        private set

    @Volatile
    private var currentEndpointType: Int = -1
    @Volatile
    private var availableEndpoints: List<CallEndpoint> = emptyList()
    @Volatile
    internal var speakerOn: Boolean = false
        private set
    private val speakerConfirmWaiters = CopyOnWriteArrayList<Pair<Boolean, CompletableDeferred<Boolean>>>()

    private fun notifySpeakerWaiters(actualSpeakerOn: Boolean) {
        for (waiter in speakerConfirmWaiters) {
            if (waiter.first == actualSpeakerOn) {
                waiter.second.complete(true)
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun seedMuteFromAudioStateIfUnset() {
        if (muteState.value != null) return
        val audio = runCatching { callAudioState }.getOrNull() ?: return
        speakerOn = (audio.route and CallAudioState.ROUTE_SPEAKER) != 0
        if (muteState.update(TelecomMuteState.Source.LEGACY_AUDIO, audio.isMuted) != TelecomMuteState.Update.IGNORED_LEGACY) {
            muteObservationRevision++
        }
    }

    @Suppress("DEPRECATION")
    internal fun tracks(call: Call): Boolean = call in attached &&
        calls.filter { it.state != Call.STATE_DISCONNECTED }.singleOrNull() === call

    @Suppress("DEPRECATION")
    internal fun requestMute(call: Call, muted: Boolean): Boolean =
        (call.state == Call.STATE_ACTIVE || (!muted && call.state == Call.STATE_HOLDING)) &&
            tracks(call) && runCatching { setMuted(muted) }.isSuccess

    /** Rejects a ringing call cleanly or disconnects an active/dialing call. */
    @Suppress("DEPRECATION")
    internal fun rejectOrDisconnect(call: Call): Boolean = runCatching {
        if (call.state == Call.STATE_RINGING) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                call.reject(Call.REJECT_REASON_DECLINED)
            } else {
                call.reject(false, null)
            }
        } else {
            call.disconnect()
        }
        true
    }.getOrElse {
        runCatching { call.disconnect(); true }.getOrDefault(false)
    }

    /**
     * Toggles speakerphone cleanly on both Android 14+ (`CallEndpoint`) and Android 12-13 (`setAudioRoute`),
     * awaiting Telecom `OutcomeReceiver` / audio-state callback confirmation before reporting `true`.
     */
    @Suppress("DEPRECATION")
    internal suspend fun setSpeakerphone(enabled: Boolean, timeoutMs: Long = 1_200L): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val curEndpoint = runCatching { currentCallEndpoint }.getOrNull()
            if (curEndpoint != null) {
                currentEndpointType = curEndpoint.endpointType
                speakerOn = curEndpoint.endpointType == CallEndpoint.TYPE_SPEAKER
                if (speakerOn == enabled) {
                    runtime.onSpeakerStateChanged(speakerOn)
                    return true
                }
            }
            val targetType = if (enabled) CallEndpoint.TYPE_SPEAKER else CallEndpoint.TYPE_EARPIECE
            val target = availableEndpoints.firstOrNull { it.endpointType == targetType }
                ?: if (!enabled) availableEndpoints.firstOrNull { it.endpointType != CallEndpoint.TYPE_SPEAKER } else null
            if (target != null) {
                val confirmation = CompletableDeferred<Boolean>()
                val waiter = enabled to confirmation
                speakerConfirmWaiters.add(waiter)
                return try {
                    val requested = runCatching {
                        requestCallEndpointChange(
                            target,
                            mainExecutor,
                            object : OutcomeReceiver<Void, CallEndpointException> {
                                override fun onResult(result: Void?) {
                                    currentEndpointType = target.endpointType
                                    val nowSpeaker = target.endpointType == CallEndpoint.TYPE_SPEAKER
                                    speakerOn = nowSpeaker
                                    runtime.onSpeakerStateChanged(nowSpeaker)
                                    notifySpeakerWaiters(nowSpeaker)
                                    confirmation.complete(nowSpeaker == enabled)
                                }

                                override fun onError(error: CallEndpointException) {
                                    val fallbackEndpoint = runCatching { currentCallEndpoint }.getOrNull()
                                    if (fallbackEndpoint != null) {
                                        currentEndpointType = fallbackEndpoint.endpointType
                                    }
                                    val actual = currentEndpointType == CallEndpoint.TYPE_SPEAKER
                                    speakerOn = actual
                                    runtime.onSpeakerStateChanged(actual)
                                    confirmation.complete(false)
                                }
                            },
                        )
                        true
                    }.getOrDefault(false)
                    if (!requested) {
                        false
                    } else {
                        val confirmed = withTimeoutOrNull(timeoutMs) { confirmation.await() }
                        if (confirmed != null) {
                            confirmed
                        } else {
                            val liveEndpoint = runCatching { currentCallEndpoint }.getOrNull()
                            if (liveEndpoint != null) {
                                currentEndpointType = liveEndpoint.endpointType
                                speakerOn = liveEndpoint.endpointType == CallEndpoint.TYPE_SPEAKER
                                runtime.onSpeakerStateChanged(speakerOn)
                            }
                            speakerOn == enabled
                        }
                    }
                } finally {
                    speakerConfirmWaiters.remove(waiter)
                }
            }
            if (availableEndpoints.isNotEmpty()) {
                return false
            }
        }
        val currentAudio = runCatching { callAudioState }.getOrNull()
        if (currentAudio != null) {
            val currentlySpeaker = (currentAudio.route and CallAudioState.ROUTE_SPEAKER) != 0
            speakerOn = currentlySpeaker
            if (currentlySpeaker == enabled) {
                runtime.onSpeakerStateChanged(speakerOn)
                return true
            }
        }
        val confirmation = CompletableDeferred<Boolean>()
        val waiter = enabled to confirmation
        speakerConfirmWaiters.add(waiter)
        return try {
            val requested = runCatching {
                setAudioRoute(if (enabled) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE)
                true
            }.getOrDefault(false)
            if (!requested) {
                false
            } else {
                val confirmed = withTimeoutOrNull(timeoutMs) { confirmation.await() }
                if (confirmed != null) {
                    confirmed
                } else {
                    val liveAudio = runCatching { callAudioState }.getOrNull()
                    if (liveAudio != null) {
                        speakerOn = (liveAudio.route and CallAudioState.ROUTE_SPEAKER) != 0
                        runtime.onSpeakerStateChanged(speakerOn)
                    }
                    speakerOn == enabled
                }
            }
        } finally {
            speakerConfirmWaiters.remove(waiter)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        speakerOn = (audioState.route and CallAudioState.ROUTE_SPEAKER) != 0
        runtime.onSpeakerStateChanged(speakerOn)
        notifySpeakerWaiters(speakerOn)
        reportMute(TelecomMuteState.Source.LEGACY_AUDIO, audioState.isMuted)
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            currentEndpointType = callEndpoint.endpointType
            speakerOn = callEndpoint.endpointType == CallEndpoint.TYPE_SPEAKER
            runtime.onSpeakerStateChanged(speakerOn)
            notifySpeakerWaiters(speakerOn)
        }
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: MutableList<CallEndpoint>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            this.availableEndpoints = availableEndpoints.toList()
        }
    }

    override fun onMuteStateChanged(isMuted: Boolean) {
        reportMute(TelecomMuteState.Source.MUTE_CALLBACK, isMuted)
    }

    private fun reportMute(source: TelecomMuteState.Source, muted: Boolean) {
        val update = muteState.update(source, muted)
        if (update != TelecomMuteState.Update.IGNORED_LEGACY) muteObservationRevision++
        if (update == TelecomMuteState.Update.CHANGED) runtime.onTelecomMuteChanged(this, muted)
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        seedMuteFromAudioStateIfUnset()
        attached.add(call)
        call.registerCallback(callback)
        runtime.onCallAdded(this, call)
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        attached.remove(call)
        runtime.onCallRemoved(this, call)
        super.onCallRemoved(call)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearCalls()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearCalls()
        super.onDestroy()
    }

    private fun clearCalls() {
        val removing = attached.toList()
        attached.clear()
        muteState.reset()
        muteObservationRevision++
        speakerOn = false
        currentEndpointType = -1
        availableEndpoints = emptyList()
        for (waiter in speakerConfirmWaiters) {
            waiter.second.complete(false)
        }
        speakerConfirmWaiters.clear()
        removing.forEach { call ->
            call.unregisterCallback(callback)
            runtime.onCallRemoved(this, call)
        }
    }
}

/** Live-call, handoff, and post-call summary notification controller for Sol AI Phone Calls. */
internal class SolCallNotifications(private val context: Context) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    private fun ensureChannels() {
        val nm = manager ?: return
        runCatching {
            nm.createNotificationChannel(
                NotificationChannel(LIVE_CHANNEL, "Sol AI 实时通话控制", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(SUMMARY_CHANNEL, "Sol AI 通话摘要汇报", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
    }

    fun showLive(
        callId: String,
        title: String,
        message: String,
        ringing: Boolean,
        aiActive: Boolean,
        countdownActive: Boolean,
    ) {
        runCatching {
            val nm = manager ?: return@runCatching
            ensureChannels()
            if (!nm.areNotificationsEnabled()) return@runCatching
            val openPi = PendingIntent.getActivity(
                context,
                LIVE_NOTIF_ID,
                Intent(context, SolCanvasActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(SolCanvasActivity.EXTRA_OPEN_CALLS, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val builder = Notification.Builder(context, LIVE_CHANNEL)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle(title)
                .setContentText(message)
                .setContentIntent(openPi)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)

            when {
                ringing && !countdownActive -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            null,
                            "AI 接听",
                            actionPendingIntent(ACTION_ANSWER_AI, callId, 1),
                        ).build(),
                    )
                }
                aiActive || countdownActive -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            null,
                            if (ringing) "取消代接" else "人工接管",
                            actionPendingIntent(ACTION_TAKEOVER, callId, 2),
                        ).build(),
                    )
                }
            }
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    if (ringing) "拒接" else "挂断",
                    actionPendingIntent(ACTION_HANGUP, callId, 3),
                ).build(),
            )
            nm.notify(LIVE_NOTIF_ID, builder.build())
        }
    }

    fun showHandoff(message: String) {
        runCatching {
            val nm = manager ?: return@runCatching
            ensureChannels()
            if (!nm.areNotificationsEnabled()) return@runCatching
            nm.notify(
                LIVE_NOTIF_ID,
                Notification.Builder(context, LIVE_CHANNEL)
                    .setSmallIcon(R.drawable.ic_sol_next)
                    .setContentTitle("Sol AI 电话 · 已交还人工")
                    .setContentText(message)
                    .setAutoCancel(true)
                    .setTimeoutAfter(12_000L)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .build(),
            )
        }
    }

    fun clearLive() {
        runCatching { manager?.cancel(LIVE_NOTIF_ID) }
    }

    fun showCompleted(
        callId: String,
        number: String?,
        direction: CallDirection,
        summary: CallSummary?,
        summaryPending: Boolean = false,
        resultFallback: String = "AI 通话已结束",
    ) {
        runCatching {
            val nm = manager ?: return@runCatching
            ensureChannels()
            if (!nm.areNotificationsEnabled()) return@runCatching
            val openPi = PendingIntent.getActivity(
                context,
                completedNotifId(callId),
                Intent(context, SolCanvasActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(SolCanvasActivity.EXTRA_OPEN_CALLS, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val dirLabel = if (direction == CallDirection.INCOMING) "AI 代接完成" else "AI 拨打完成"
            val title = "$dirLabel · ${number ?: "未知号码"}"
            val body = summary?.let { s ->
                buildList {
                    s.conclusion?.takeIf(String::isNotBlank)?.let { add("结论：$it") }
                    s.highlights.take(3).forEach { add("· $it") }
                    if (s.actions.isNotEmpty()) add("待跟进：${s.actions.joinToString("；")}")
                }.joinToString("\n").take(640).ifBlank { null }
            } ?: if (summaryPending) "正在生成 AI 通话总结…" else resultFallback
            nm.notify(
                completedNotifId(callId),
                Notification.Builder(context, SUMMARY_CHANNEL)
                    .setSmallIcon(R.drawable.ic_sol_next)
                    .setContentTitle(title)
                    .setContentText(body.lineSequence().firstOrNull().orEmpty())
                    .setStyle(Notification.BigTextStyle().bigText(body))
                    .setContentIntent(openPi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .build(),
            )
        }
    }

    private fun actionPendingIntent(action: String, callId: String, reqOffset: Int): PendingIntent {
        val intent = Intent(context, SolCallNotificationReceiver::class.java)
            .setAction(action)
            .setData(Uri.fromParts(SCHEME, callId, null))
        return PendingIntent.getBroadcast(
            context,
            (callId.hashCode() and 0x0fff_ffff) + reqOffset,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val SCHEME = "sol-call"
        const val ACTION_ANSWER_AI = "ai.sol.next.calls.ACTION_ANSWER_AI"
        const val ACTION_TAKEOVER = "ai.sol.next.calls.ACTION_TAKEOVER"
        const val ACTION_HANGUP = "ai.sol.next.calls.ACTION_HANGUP"
        const val LIVE_CHANNEL = "sol_next_call_live"
        const val SUMMARY_CHANNEL = "sol_next_call_summary"
        private const val LIVE_NOTIF_ID = 90_217
        private fun completedNotifId(callId: String) = 91_200 + (callId.hashCode() and 0x7fff_ffff) % 6_000
    }
}

/** Handles 1-tap notification buttons (AI 接听 / 人工接管 / 挂断) even from the lock screen. */
class SolCallNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val uri = intent.data ?: return
        if (uri.scheme != SolCallNotifications.SCHEME) return
        val callId = uri.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
        val app = context.applicationContext as? SolNextApp ?: return
        val pending = goAsync()
        app.appScope.launch(Dispatchers.Main.immediate) {
            try {
                withTimeoutOrNull(8_000L) {
                    when (action) {
                        SolCallNotifications.ACTION_ANSWER_AI -> app.calls.answerWithAi(callId)
                        SolCallNotifications.ACTION_TAKEOVER -> app.calls.takeover(callId)
                        SolCallNotifications.ACTION_HANGUP -> app.calls.hangup(callId)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** Keeps user-enabled AI phone auto-answer standby alive across lock-screen & background states. */
class SolCallStandbyService : Service() {
    @Volatile private var isForegroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { ensureChannel(this) }
        val statusText = intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() }
            ?: "Sol AI 电话助手待命中，来电将按您的规则自动代接"
        val notification = buildStandbyNotificationSafe(statusText)

        // Promote to foreground BEFORE any early stopSelf() so Android 12-16 never throws
        // ForegroundServiceDidNotStartInTimeException when started via startForegroundService().
        val promotedStrict = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)

        if (promotedStrict) {
            isForegroundActive = true
        } else {
            val promotedFallback = runCatching {
                if (Build.VERSION.SDK_INT in Build.VERSION_CODES.R..Build.VERSION_CODES.TIRAMISU) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            }.getOrElse {
                runCatching {
                    startForeground(NOTIFICATION_ID, notification)
                    true
                }.getOrDefault(false)
            }
            if (promotedFallback) {
                isForegroundActive = true
                // Fallback only satisfied fgRequired; stop cleanly if strict specialUse FGS was denied on API 34+.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    isForegroundActive = false
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
            } else {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        if (intent?.action == ACTION_STOP) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun buildStandbyNotificationSafe(statusText: String): Notification {
        return runCatching {
            val open = PendingIntent.getActivity(
                this,
                NOTIFICATION_ID,
                Intent(this, SolCanvasActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(SolCanvasActivity.EXTRA_OPEN_CALLS, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle("Sol Next · AI 电话常驻守护")
                .setContentText(statusText)
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    }
                }
                .build()
        }.getOrElse {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sol_next)
                .setContentTitle("Sol Next · AI 电话常驻守护")
                .setContentText(statusText)
                .setOngoing(true)
                .build()
        }
    }

    override fun onDestroy() {
        isForegroundActive = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "sol_next_call_standby"
        const val ACTION_STOP = "ai.sol.next.calls.ACTION_STOP_STANDBY"
        private const val NOTIFICATION_ID = 90_218
        private const val EXTRA_STATUS = "status_text"

        fun start(context: Context, statusText: String? = null): Boolean = runCatching {
            val appCtx = context.applicationContext
            ensureChannel(appCtx)
            val intent = Intent(appCtx, SolCallStandbyService::class.java).apply {
                if (!statusText.isNullOrBlank()) putExtra(EXTRA_STATUS, statusText)
            }
            appCtx.startForegroundService(intent)
            true
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, SolCallStandbyService::class.java)) }
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI 电话接听常驻守护",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(channel)
        }
    }
}
