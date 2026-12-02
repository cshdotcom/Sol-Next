/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallPhase
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hands-Free Notification Voice Reader (`通知语音朗读`) designed for driving, resting,
 * cooking, or busy hands when looking at the phone is inconvenient.
 *
 * Architecture:
 * - **Zero-Model-Bloat Built-In TTS**: Speaks directly via `SolVoiceSpeaker` (Android built-in
 *   `TextToSpeech` default with smart ZH/EN local voice selection, or optional BYOK Cloud TTS).
 * - **Car & Earbud Friendly**: Acquires `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` (or transient pause)
 *   to smoothly manage music/navigation during readout and immediately restore volume afterward.
 * - **Zero Interruption Guarantee**: Never speaks over an active phone call, VoIP call, or live
 *   real-time voice conversation.
 * - **Privacy & Anti-Spam**: Automatically redacts OTP verification codes / bank-card numbers
 *   when passengers may be nearby, ignores ongoing/silent/progress notifications, deduplicates
 *   rapid bursts, and keeps a bounded queue of crisp utterances.
 */
class SolNotificationVoiceReader(
    private val app: SolNextApp,
) {
    private data class QueuedAnnouncement(
        val text: String,
        val isManualSample: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager: AudioManager? = app.getSystemService(AudioManager::class.java)

    private val queueLock = Any()
    private val queue = ArrayDeque<QueuedAnnouncement>()
    @Volatile private var workerJob: Job? = null
    private val activeCancelled = AtomicBoolean(false)
    @Volatile private var activeSystemTtsLatch: java.util.concurrent.CountDownLatch? = null
    private val focusLock = Any()
    private var duckFocusRequest: AudioFocusRequest? = null

    private val spamDeduplicator = NoticeSpamDeduplicator()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _lastSpoken = MutableStateFlow("")
    val lastSpoken: StateFlow<String> = _lastSpoken.asStateFlow()

    /** Called by [SolNoticeListenerService.onNotificationPosted] for every incoming system notification. */
    fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!app.settings.notificationVoiceReadout.value) return
        if (isBusyWithCallOrVoice()) return
        if (app.settings.notificationReadoutRespectDnd.value && isSystemQuietOrDnd()) return
        if (app.settings.notificationReadoutScreenOffOnly.value && isDeviceUnlockedAndInteractive()) return
        if (app.settings.notificationReadoutHeadsetOnly.value && !isHeadsetOrCarAudioConnected()) return
        if (app.settings.notificationReadoutMediaMode.value == ai.sol.next.settings.SolSettingsStore.MEDIA_MODE_SKIP &&
            audioManager?.isMusicActive == true
        ) {
            return
        }

        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg == app.packageName) return
        val notif = sbn.notification ?: return
        if (shouldIgnoreNotification(pkg, notif, sbn.isOngoing)) return

        val readScope = app.settings.notificationReadoutScope.value
        if (!matchesScope(pkg, notif.category, readScope)) return

        val (title, text) = SolNoticeListenerService.extractNotificationTitleAndText(notif)
        if (containsBlockedKeyword(app.settings.notificationReadoutBlockedKeywords.value, title, text)) {
            return
        }
        val userHandle = runCatching { sbn.user }.getOrNull()
        val isCloneProfile = isSecondaryOrCloneUser(userHandle)
        val appLabel = resolveFriendlyAppLabel(app, pkg, userHandle, isCloneProfile)

        val spoken = formatSpokenNotice(
            appLabel = appLabel,
            title = title,
            body = text,
            hideOtp = app.settings.notificationReadoutHideOtp.value,
            privateMode = app.settings.notificationReadoutPrivateMode.value,
            maxChars = app.settings.notificationReadoutMaxChars.value,
        ) ?: return

        val now = System.currentTimeMillis()
        val profileTag = userHandle?.hashCode() ?: 0
        val senderKey = "$profileTag|$pkg|${title.lowercase()}"
        val contentSig = "$profileTag|$pkg|$title|${text.take(64)}"
        if (!spamDeduplicator.shouldAllow(senderKey = senderKey, contentSig = contentSig, nowMs = now)) {
            return
        }

        enqueueUtterance(spoken, isManualSample = false)
    }

    /** Speaks a short test announcement so the user can immediately verify speaker / car Bluetooth playback. */
    fun speakTestSample() {
        enqueueUtterance("通知语音朗读已开启。播报时摇晃手机、挥手遮挡听筒或按音量键，均可随时立刻停止。", isManualSample = true)
    }

    /** Immediately stops any active notification readout and clears pending announcements (< 5 ms). */
    fun stop() {
        activeCancelled.set(true)
        synchronized(queueLock) {
            queue.clear()
            workerJob?.cancel()
            workerJob = null
        }
        activeSystemTtsLatch?.countDown()
        app.voiceSpeaker.stop()
        _speaking.value = false
        abandonDuckFocus()
        runCatching { app.playbackStopGuard.onBroadcastStopped(STOP_GUARD_SOURCE, clearStopNotification = true) }
    }

    /** Checks whether Android's system Notification Listener access is granted for Sol Next. */
    fun isNotificationAccessEnabled(): Boolean = isNotificationListenerGranted(app)

    /** Opens Android's Notification Access settings screen so the user can enable notification reading in 1 tap. */
    fun openNotificationAccessSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
        }
    }

    private fun enqueueUtterance(spoken: String, isManualSample: Boolean = false) {
        synchronized(queueLock) {
            activeCancelled.set(false)
            while (queue.size >= MAX_QUEUE_SIZE) {
                queue.pollFirst()
            }
            queue.addLast(QueuedAnnouncement(spoken, isManualSample))
            if (workerJob?.isActive != true) {
                workerJob = scope.launch { drainQueue() }
            }
        }
    }

    private fun shouldAbortCurrentPlayback(isManualSample: Boolean): Boolean {
        if (activeCancelled.get() || isBusyWithCallOrVoice()) return true
        if (!isManualSample) {
            if (!app.settings.notificationVoiceReadout.value) return true
            if (app.settings.notificationReadoutHeadsetOnly.value && !isHeadsetOrCarAudioConnected()) return true
        }
        return false
    }

    private suspend fun drainQueue() {
        try {
            while (true) {
                val nextItem = synchronized(queueLock) { queue.pollFirst() } ?: break
                if (shouldAbortCurrentPlayback(nextItem.isManualSample)) {
                    synchronized(queueLock) { queue.clear() }
                    break
                }
                activeCancelled.set(false)
                _speaking.value = true
                _lastSpoken.value = nextItem.text
                runCatching {
                    app.playbackStopGuard.onBroadcastStarted(
                        source = STOP_GUARD_SOURCE,
                        previewText = nextItem.text,
                        showStopNotification = true,
                    )
                }
                if (!shouldAbortCurrentPlayback(nextItem.isManualSample)) {
                    speakWithSystemTtsBlocking(nextItem.text)
                }
                _speaking.value = false
            }
        } finally {
            _speaking.value = false
            runCatching { app.playbackStopGuard.onBroadcastStopped(STOP_GUARD_SOURCE, clearStopNotification = true) }
        }
    }

    private fun speakWithSystemTtsBlocking(text: String) {
        acquireDuckFocus()
        val latch = java.util.concurrent.CountDownLatch(1)
        activeSystemTtsLatch = latch
        try {
            val readoutSpeed = app.settings.notificationReadoutSpeed.value.coerceIn(0.8f, 1.6f)
            app.voiceSpeaker.speakWithRate(text, force = true, speedOverride = readoutSpeed) { latch.countDown() }
            runCatching { latch.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            if (activeSystemTtsLatch === latch) {
                activeSystemTtsLatch = null
            }
            abandonDuckFocus()
        }
    }

    private fun acquireDuckFocus() {
        synchronized(focusLock) {
            val mgr = audioManager ?: return
            if (duckFocusRequest != null) return
            val focusGain = if (app.settings.notificationReadoutMediaMode.value == ai.sol.next.settings.SolSettingsStore.MEDIA_MODE_PAUSE) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            } else {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            }
            val req = AudioFocusRequest.Builder(focusGain)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        stop()
                    }
                }
                .build()
            runCatching { mgr.requestAudioFocus(req) }
            duckFocusRequest = req
        }
    }

    private fun isSystemQuietOrDnd(): Boolean {
        val ringer = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        if (ringer == AudioManager.RINGER_MODE_SILENT) return true
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        val filter = runCatching { nm?.currentInterruptionFilter }.getOrNull()
        return filter != null &&
            filter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    private fun isDeviceUnlockedAndInteractive(): Boolean {
        val pm = app.getSystemService(android.os.PowerManager::class.java)
        val km = app.getSystemService(android.app.KeyguardManager::class.java)
        val interactive = runCatching { pm?.isInteractive == true }.getOrDefault(false)
        val locked = runCatching { km?.isKeyguardLocked == true }.getOrDefault(false)
        return interactive && !locked
    }

    private fun abandonDuckFocus() {
        synchronized(focusLock) {
            val req = duckFocusRequest ?: return
            duckFocusRequest = null
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
    }

    private fun isBusyWithCallOrVoice(): Boolean {
        if (app.calls.state.value.phase != CallPhase.IDLE) return true
        if (app.liveVoice.state.value.active) return true
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
    }

    private fun isHeadsetOrCarAudioConnected(): Boolean =
        ai.sol.next.os.SolAudioDeviceDetector.isHeadsetOrCarBluetoothConnected(app)

    /**
     * Pure deterministic anti-spam deduplicator for incoming notifications:
     * 1. Multi-entry LRU content cache ([DEDUP_WINDOW_MS] = 12s) prevents `A -> B -> A` group-summary repost ping-pong.
     * 2. Per-sender burst cap ([MAX_BURST_PER_SENDER] = 2 per [SENDER_BURST_WINDOW_MS] = 10s) prevents noisy group chats
     *    from monopolizing car/headset audio while driving.
     */
    internal class NoticeSpamDeduplicator(
        private val dedupWindowMs: Long = DEDUP_WINDOW_MS,
        private val senderBurstWindowMs: Long = SENDER_BURST_WINDOW_MS,
        private val maxBurstPerSender: Int = MAX_BURST_PER_SENDER,
    ) {
        private val lock = Any()
        private val recentContent = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 32
        }
        private val senderBursts = object : LinkedHashMap<String, ArrayDeque<Long>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Long>>?): Boolean = size > 32
        }

        fun shouldAllow(senderKey: String, contentSig: String, nowMs: Long): Boolean = synchronized(lock) {
            val prevAt = recentContent[contentSig]
            if (prevAt != null && (nowMs - prevAt) in 0L until dedupWindowMs) {
                return false
            }
            val times = senderBursts.getOrPut(senderKey) { ArrayDeque() }
            while (times.isNotEmpty() && (nowMs - times.peekFirst()!!) >= senderBurstWindowMs) {
                times.pollFirst()
            }
            if (times.size >= maxBurstPerSender) {
                return false
            }
            recentContent[contentSig] = nowMs
            times.addLast(nowMs)
            true
        }
    }

    companion object {
        private const val TAG = "SolNoticeVoiceReader"
        private const val STOP_GUARD_SOURCE = "notice_reader"
        private const val MAX_QUEUE_SIZE = 4
        private const val MAX_SPOKEN_CHARS = 86
        private const val DEDUP_WINDOW_MS = 12_000L
        private const val SENDER_BURST_WINDOW_MS = 10_000L
        private const val MAX_BURST_PER_SENDER = 2

        const val SCOPE_IMPORTANT = "important"
        const val SCOPE_MESSAGING = "messaging"
        const val SCOPE_ALL = "all"

        private val SYSTEM_NOISE_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.vending",
            "com.android.providers.downloads",
            "com.android.settings",
            "com.google.android.gms",
        )

        private val MESSAGING_PACKAGES = setOf(
            "com.tencent.mm",                  // 微信
            "com.tencent.mobileqq",            // QQ
            "com.tencent.tim",                 // TIM
            "com.tencent.wework",              // 企业微信
            "com.alibaba.android.rimet",       // 钉钉
            "com.ss.android.lark",             // 飞书
            "com.android.mms",                 // 短信
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.miui.mms",
            "com.huawei.message",
            "com.hihonor.mms",
            "com.coloros.mms",
            "com.vivo.message",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.incallui",
            "org.telegram.messenger",
            "com.whatsapp",
            "jp.naver.line.android",
            "com.Slack",
        )

        private val IMPORTANT_EXTRA_PACKAGES = setOf(
            "com.eg.android.AlipayGphone",     // 支付宝
            "com.sankuai.meituan",             // 美团
            "com.sankuai.meituan.takeoutnew",  // 美团外卖
            "me.ele",                          // 饿了么
            "com.sdu.didi.psnger",             // 滴滴出行
            "com.autonavi.minimap",            // 高德地图
            "com.baidu.BaiduMap",              // 百度地图
            "com.tencent.androidqqmail",       // QQ邮箱
            "com.netease.mobimail",            // 网易邮箱
            "com.google.android.gm",           // Gmail
            "com.microsoft.office.outlook",    // Outlook
            "com.android.calendar",            // 日历
            "com.google.android.calendar",
            "com.huawei.calendar",
            "com.xiaomi.calendar",
            "com.jingdong.app.mall",           // 京东
            "com.taobao.taobao",               // 淘宝
            "com.sf.activity",                 // 顺丰速运
            "com.cainiao.wireless",            // 菜鸟
        )

        private val FRIENDLY_APP_NAMES = mapOf(
            "com.tencent.mm" to "微信",
            "com.tencent.mobileqq" to "QQ",
            "com.tencent.tim" to "TIM",
            "com.tencent.wework" to "企业微信",
            "com.alibaba.android.rimet" to "钉钉",
            "com.ss.android.lark" to "飞书",
            "com.android.mms" to "短信",
            "com.google.android.apps.messaging" to "短信",
            "com.samsung.android.messaging" to "短信",
            "com.miui.mms" to "短信",
            "com.huawei.message" to "短信",
            "com.eg.android.AlipayGphone" to "支付宝",
            "com.sankuai.meituan" to "美团",
            "com.sankuai.meituan.takeoutnew" to "美团外卖",
            "me.ele" to "饿了么",
            "com.sdu.didi.psnger" to "滴滴出行",
            "com.autonavi.minimap" to "高德地图",
            "com.baidu.BaiduMap" to "百度地图",
            "com.tencent.androidqqmail" to "QQ邮箱",
            "com.google.android.gm" to "Gmail",
            "org.telegram.messenger" to "Telegram",
            "com.whatsapp" to "WhatsApp",
            "com.jingdong.app.mall" to "京东",
            "com.taobao.taobao" to "淘宝",
            "com.sf.activity" to "顺丰",
            "com.cainiao.wireless" to "菜鸟",
        )

        private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        private val COUNT_PREFIX_REGEX = Regex("""^\[\d+条]\s*""")
        private val SENSITIVE_DIGIT_REGEX = Regex("""((?<!\d)\d{4,19}[\dXx]?(?!\d)|(?<!\d)\d{3}[\s-]\d{3}(?!\d))""")
        private val NATIONAL_ID_OR_CARD_REGEX = Regex("""(?<!\d)(\d{17}[\dXx]|\d{16,19})(?!\d)""")
        private val SENSITIVE_PRIVACY_REGEX = Regex(
            """(验证码|校验码|动态码|确认码|安全码|登录码|取款码|交易码|支付密码|密码|银行卡|卡号|身份证|verification\s*code|security\s*code|passcode|pin\s*code|\botp\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val TRIVIAL_NOISE_REGEX = Regex(
            """^(正在运行|正在充电|已连接|正在下载|下载完成|后台运行中|USB\s*调试|充电中|正在定位).*""",
            RegexOption.IGNORE_CASE,
        )

        fun isNotificationListenerGranted(context: Context): Boolean {
            if (SolNoticeListenerService.connected.value) return true
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            return enabled.contains(context.packageName)
        }

        internal fun shouldIgnoreNotification(pkg: String, notif: Notification, isOngoing: Boolean): Boolean {
            if (pkg in SYSTEM_NOISE_PACKAGES) return true
            if (isOngoing) return true
            val flags = notif.flags
            if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return true
            if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return true
            if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
            if (notif.category == Notification.CATEGORY_PROGRESS ||
                notif.category == Notification.CATEGORY_TRANSPORT ||
                notif.category == Notification.CATEGORY_SERVICE ||
                notif.category == Notification.CATEGORY_SYSTEM
            ) {
                return true
            }
            return false
        }

        internal fun matchesScope(pkg: String, category: String?, scope: String): Boolean = when (scope) {
            SCOPE_ALL -> true
            SCOPE_MESSAGING -> pkg in MESSAGING_PACKAGES ||
                category == Notification.CATEGORY_MESSAGE ||
                category == Notification.CATEGORY_CALL
            else -> pkg in MESSAGING_PACKAGES ||
                pkg in IMPORTANT_EXTRA_PACKAGES ||
                category == Notification.CATEGORY_MESSAGE ||
                category == Notification.CATEGORY_CALL ||
                category == Notification.CATEGORY_EMAIL ||
                category == Notification.CATEGORY_EVENT ||
                category == Notification.CATEGORY_REMINDER ||
                category == Notification.CATEGORY_ALARM
        }

        internal fun containsBlockedKeyword(rawKeywords: String, title: String, body: String): Boolean {
            if (rawKeywords.isBlank()) return false
            val hay = "$title $body".lowercase()
            if (hay.isBlank()) return false
            return rawKeywords.split(',', '，', ';', '；', '\n', ' ')
                .asSequence()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .any { kw -> hay.contains(kw) }
        }

        internal fun formatSpokenNotice(
            appLabel: String,
            title: String,
            body: String,
            hideOtp: Boolean,
            privateMode: Boolean = false,
            maxChars: Int = MAX_SPOKEN_CHARS,
        ): String? {
            val cleanTitle = cleanSpeechFragment(title)
            val cleanBody = cleanSpeechFragment(body)
            if (cleanTitle.isBlank() && cleanBody.isBlank()) return null
            if (TRIVIAL_NOISE_REGEX.matches(cleanTitle) || TRIVIAL_NOISE_REGEX.matches(cleanBody)) return null

            val safeApp = appLabel.trim()
            if (privateMode) {
                val src = safeApp.ifBlank { "系统" }
                return if (cleanTitle.isNotBlank() && !cleanTitle.equals(safeApp, ignoreCase = true)) {
                    "${src}收到来自${cleanTitle.take(24)}的新消息。"
                } else {
                    "${src}收到一条新通知。"
                }
            }

            val combined = "$cleanTitle $cleanBody"
            if (hideOtp && (SolNoticeListenerService.extractOtpCode(combined) != null ||
                    NATIONAL_ID_OR_CARD_REGEX.containsMatchIn(combined) ||
                    (SENSITIVE_PRIVACY_REGEX.containsMatchIn(combined) && SENSITIVE_DIGIT_REGEX.containsMatchIn(combined)))
            ) {
                val src = safeApp.ifBlank { "系统" }
                return "${src}收到一条验证码或隐私通知，已自动隐藏具体数字。"
            }

            val messagePart = when {
                cleanTitle.isBlank() -> cleanBody
                cleanBody.isBlank() -> cleanTitle
                cleanTitle.equals(safeApp, ignoreCase = true) -> cleanBody
                cleanBody.startsWith(cleanTitle) -> cleanBody
                else -> "${cleanTitle}：${cleanBody}"
            }
            val full = if (safeApp.isNotBlank() && !messagePart.startsWith(safeApp)) {
                "${safeApp}通知，${messagePart}"
            } else {
                messagePart
            }
            return trimToSpeechBudget(full, maxChars.coerceIn(30, 220))
        }

        private fun cleanSpeechFragment(raw: String): String =
            raw.replace(URL_REGEX, "链接")
                .replace(COUNT_PREFIX_REGEX, "")
                .replace(Regex("""[*#`_>\[\]()⚡✓✕▶•🔥🎉]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()

        private fun trimToSpeechBudget(text: String, budget: Int = MAX_SPOKEN_CHARS): String {
            if (text.length <= budget) return text
            val head = text.take(budget)
            val cut = head.indexOfLast { it == '。' || it == '！' || it == '？' || it == '；' || it == '，' || it == ',' || it == ';' }
            return if (cut >= budget / 2) head.substring(0, cut + 1) else "${head}…"
        }

        internal fun isSecondaryOrCloneUser(user: UserHandle?): Boolean =
            user != null && user != Process.myUserHandle()

        internal fun formatAppLabelForProfile(baseLabel: String, isCloneProfile: Boolean): String {
            val clean = baseLabel.trim()
            if (clean.isEmpty()) return if (isCloneProfile) "分身应用" else ""
            if (!isCloneProfile) return clean
            return if (clean.contains("分身") || clean.contains("双开")) clean else "${clean}分身"
        }

        private fun resolveFriendlyAppLabel(
            context: Context,
            pkg: String,
            user: UserHandle? = null,
            isCloneProfile: Boolean = isSecondaryOrCloneUser(user),
        ): String {
            val base = FRIENDLY_APP_NAMES[pkg] ?: run {
                // Cross-profile LauncherApps lookup handles clone-only apps that User-0 PackageManager cannot query!
                val fromProfile = if (user != null && isCloneProfile) {
                    runCatching {
                        val la = context.getSystemService(LauncherApps::class.java)
                        val ai = la?.getApplicationInfo(pkg, 0, user)
                        ai?.loadLabel(context.packageManager)?.toString()?.trim().orEmpty()
                    }.getOrDefault("")
                } else {
                    ""
                }
                fromProfile.ifBlank {
                    runCatching {
                        val pm = context.packageManager
                        val ai = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(ai)?.toString()?.trim().orEmpty()
                    }.getOrDefault("")
                }.ifBlank { pkg.substringAfterLast('.') }
            }
            return formatAppLabelForProfile(base, isCloneProfile)
        }
    }
}
