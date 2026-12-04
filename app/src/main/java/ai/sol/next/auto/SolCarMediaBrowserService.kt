/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Android Auto MediaBrowserService)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auto

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.media.OpenMediaItem
import ai.sol.next.media.OpenMediaState
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.service.media.MediaBrowserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Zero-Extra-Dependency Standard Android `MediaBrowserService` + `MediaSession` for Android Auto,
 * Android Automotive OS, Bluetooth AVRCP, and Steering-Wheel Media/Voice Controls.
 *
 * Bridges directly to `SolNextApp.openMedia` (play/pause/next/prev/seek/library/open-source search)
 * and exposes hands-free Sol Voice wake & daily driving briefing both as browsable items and as a
 * 1-tap MediaSession custom action.
 */
class SolCarMediaBrowserService : MediaBrowserService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var lastLibrarySignature: List<String> = emptyList()

    private val solApp: SolNextApp?
        get() = applicationContext as? SolNextApp

    override fun onCreate() {
        super.onCreate()

        val session = MediaSession(this, SESSION_TAG).apply {
            setCallback(sessionCallback)
            isActive = true
        }
        mediaSession = session
        sessionToken = session.sessionToken

        val app = solApp
        if (app != null) {
            publishSessionState(app.openMedia.state.value)
            observeMediaAndVoice(app)
        } else {
            publishStoppedState()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaSession?.let { session ->
            runCatching {
                session.isActive = false
                session.setCallback(null)
                session.release()
            }
        }
        mediaSession = null
        super.onDestroy()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot? {
        if (!isTrustedClient(clientPackageName, clientUid)) {
            return null
        }
        val extras = Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
        }
        return BrowserRoot(ROOT_ID, extras)
    }

    private fun isTrustedClient(clientPackageName: String?, clientUid: Int): Boolean {
        if (clientUid == Process.myUid()) return true
        if (clientUid == 0 || clientUid == Process.SYSTEM_UID || clientUid == Process.BLUETOOTH_UID) return true

        val pkg = clientPackageName?.trim().orEmpty()
        if (pkg.isEmpty()) return false

        // Prevent package-name spoofing: clientUid must actually own clientPackageName.
        val uidPackages = runCatching { packageManager.getPackagesForUid(clientUid) }.getOrNull()
        if (uidPackages == null || pkg !in uidPackages) return false

        // Privileged system media controllers (Android Auto, SystemUI, Bluetooth AVRCP, AAOS).
        val hasMediaControl = runCatching {
            packageManager.checkPermission(PERM_MEDIA_CONTENT_CONTROL, pkg) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (hasMediaControl) return true

        val appInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(pkg, 0)
            }
        }.getOrNull() ?: return false

        val isSystemApp = (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        if (isSystemApp && (pkg in TRUSTED_SYSTEM_AND_CAR_PACKAGES || pkg.startsWith("com.android.car.") || pkg.startsWith("com.google.android.car"))) {
            return true
        }
        // Mainstream user-installed domestic car-link & head-unit voice bridges (Baidu CarLife+, CarbitLink/亿连, AutoKit, etc.)
        // Still protected above by strict UID-to-package ownership verification (zero spoofing).
        if (pkg in TRUSTED_DOMESTIC_CAR_LINK_PACKAGES || pkg.startsWith("com.baidu.carlife")) {
            return true
        }
        if (BuildConfig.DEBUG && pkg in DEBUG_ALLOWED_TEST_PACKAGES) {
            return true
        }
        return false
    }

    private fun isCurrentControllerTrusted(): Boolean {
        val info = runCatching { mediaSession?.currentControllerInfo }.getOrNull() ?: return false
        return isTrustedClient(info.packageName, info.uid)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowser.MediaItem>>,
    ) {
        val app = solApp
        if (app == null) {
            result.sendResult(mutableListOf())
            return
        }

        val library = app.openMedia.state.value.audioLibrary
        val items = mutableListOf<MediaBrowser.MediaItem>()

        when (parentId) {
            ROOT_ID -> {
                items.add(
                    buildPlayableItem(
                        mediaId = MEDIA_ID_VOICE_TRIGGER,
                        title = "🎙️ 唤醒 Sol 语音对话",
                        subtitle = "车载免提全双工对话 · 随时打断",
                    ),
                )
                items.add(
                    buildPlayableItem(
                        mediaId = MEDIA_ID_DAILY_BRIEF,
                        title = "⚡ 播报今日简报与电量",
                        subtitle = "Sol 60字驾驶语音简报",
                    ),
                )
                library.forEach { track ->
                    items.add(track.toBrowserMediaItem())
                }
            }

            else -> Unit
        }

        result.sendResult(items)
    }

    private fun observeMediaAndVoice(app: SolNextApp) {
        serviceScope.launch {
            launch {
                app.openMedia.state
                    .map { st ->
                        MediaSnapshotKey(
                            currentId = st.currentAudio?.id.orEmpty(),
                            currentTitle = st.currentAudio?.title.orEmpty(),
                            currentArtist = st.currentAudio?.artistOrSource.orEmpty(),
                            isPlaying = st.isAudioPlaying,
                            buffering = st.statusMessage.contains("正在缓冲"),
                            positionBucketSec = st.audioPositionMs / 1_000L,
                            durationMs = st.audioDurationMs,
                            speed = st.playbackSpeed,
                        )
                    }
                    .distinctUntilChanged()
                    .collect {
                        publishSessionState(app.openMedia.state.value)
                    }
            }
            launch {
                app.openMedia.state
                    .map { st -> st.audioLibrary.map { "${it.id}:${it.title}" } }
                    .distinctUntilChanged()
                    .collect { sig ->
                        if (lastLibrarySignature.isNotEmpty() && sig != lastLibrarySignature) {
                            runCatching { notifyChildrenChanged(ROOT_ID) }
                        }
                        lastLibrarySignature = sig
                    }
            }
        }
    }

    private fun publishSessionState(st: OpenMediaState) {
        val session = mediaSession ?: return
        val track = st.currentAudio

        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, track?.id ?: MEDIA_ID_VOICE_TRIGGER)
            .putString(MediaMetadata.METADATA_KEY_TITLE, track?.title ?: "Sol Next 车载开源影音")
            .putString(
                MediaMetadata.METADATA_KEY_ARTIST,
                track?.artistOrSource ?: "方向盘按播放即可开启开源电台或语音助手",
            )
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "Sol Next 车载助手")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, track?.title ?: "Sol Next 车载开源影音")
            .putString(
                MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                track?.let { "${it.artistOrSource} · ${it.licenseTag}" } ?: "免提语音 · 开源音乐电台",
            )
            .apply {
                if (st.audioDurationMs > 0L) {
                    putLong(MediaMetadata.METADATA_KEY_DURATION, st.audioDurationMs)
                }
            }
            .build()
        session.setMetadata(metadata)

        val pbState = when {
            st.isAudioPlaying -> PlaybackState.STATE_PLAYING
            track != null && st.statusMessage.contains("正在缓冲") -> PlaybackState.STATE_BUFFERING
            track != null -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }

        val speed = if (pbState == PlaybackState.STATE_PLAYING) st.playbackSpeed.coerceAtLeast(0.5f) else 0f
        val stateBuilder = PlaybackState.Builder()
            .setActions(SUPPORTED_ACTIONS)
            .setState(pbState, st.audioPositionMs.coerceAtLeast(0L), speed)
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_SOL_VOICE,
                    "唤醒 Sol 语音",
                    R.drawable.ic_sol_next,
                ).build(),
            )

        session.setPlaybackState(stateBuilder.build())
    }

    private fun publishStoppedState() {
        val session = mediaSession ?: return
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(SUPPORTED_ACTIONS)
                .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                .build(),
        )
    }

    private fun triggerHandsFreeVoice(app: SolNextApp) {
        app.openMedia.pauseAudioIfPlaying()
        app.voiceSpeaker.stop()
        if (!app.liveVoice.hasRecordAudioPermission()) {
            app.voiceSpeaker.speak("请先在手机端为 Sol Next 开启麦克风权限后再唤醒车载语音。", force = true)
            return
        }
        if (app.liveVoice.state.value.active) {
            app.liveVoice.toggleOrbVoice()
        } else {
            app.liveVoice.start(continuous = true)
        }
    }

    private fun triggerDailyBrief(app: SolNextApp) {
        app.openMedia.pauseAudioIfPlaying()
        app.session.converse(
            text = SolCarObservedBriefPrompt,
            speakReply = true,
            voiceMode = true,
            onFinished = { _, error ->
                if (!error.isNullOrBlank()) {
                    app.voiceSpeaker.speak("当前网络暂不可用，祝你一路顺风，注意驾驶安全。", force = true)
                }
            },
        )
    }

    private fun isAssistantVoiceQuery(query: String): Boolean {
        val lower = query.lowercase()
        return ASSISTANT_KEYWORDS.any { lower.contains(it) }
    }

    private val sessionCallback = object : MediaSession.Callback() {

        override fun onPlay() {
            val app = solApp ?: return
            if (!app.openMedia.state.value.isAudioPlaying) {
                app.openMedia.togglePlayPause()
            }
        }

        override fun onPause() {
            solApp?.openMedia?.pauseAudioIfPlaying()
        }

        override fun onStop() {
            solApp?.openMedia?.stopAudio()
        }

        override fun onSkipToNext() {
            solApp?.openMedia?.nextAudio()
        }

        override fun onSkipToPrevious() {
            solApp?.openMedia?.prevAudio()
        }

        override fun onSeekTo(pos: Long) {
            solApp?.openMedia?.seekAudio(pos)
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            val app = solApp ?: return
            val id = mediaId?.trim().orEmpty()
            when (id) {
                "", MEDIA_ID_VOICE_TRIGGER -> {
                    if (!isCurrentControllerTrusted()) return
                    triggerHandsFreeVoice(app)
                }
                MEDIA_ID_DAILY_BRIEF -> {
                    if (!isCurrentControllerTrusted()) return
                    triggerDailyBrief(app)
                }
                else -> {
                    val st = app.openMedia.state.value
                    val match = st.audioLibrary.firstOrNull { it.id == id }
                        ?: st.crawlResults.firstOrNull { it.id == id }
                    if (match != null) {
                        app.openMedia.playAudio(match)
                    } else if (!st.isAudioPlaying) {
                        app.openMedia.togglePlayPause()
                    }
                }
            }
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            val app = solApp ?: return
            if (!isCurrentControllerTrusted()) return
            val q = query?.trim().orEmpty()
            if (q.isEmpty()) {
                if (!app.openMedia.state.value.isAudioPlaying) {
                    app.openMedia.togglePlayPause()
                }
                return
            }

            if (isAssistantVoiceQuery(q) || SolCarAutoConnectEngine.isCarAutoConnectVoiceCommand(q)) {
                SolCarAutoConnectEngine.dispatchCarVoiceCommand(app, q, source = "车机媒体语音")
                return
            }

            val localMatch = app.openMedia.state.value.audioLibrary.firstOrNull { item ->
                item.title.contains(q, ignoreCase = true) ||
                    item.artistOrSource.contains(q, ignoreCase = true) ||
                    item.coverNote.contains(q, ignoreCase = true)
            }
            if (localMatch != null) {
                app.openMedia.playAudio(localMatch)
                return
            }

            serviceScope.launch {
                val results = runCatching { app.openMedia.searchOpenMusic(q) }.getOrDefault(emptyList())
                val first = results.firstOrNull()
                if (first != null) {
                    app.openMedia.addMediaItem(first)
                    app.openMedia.playAudio(first)
                    runCatching { notifyChildrenChanged(ROOT_ID) }
                } else {
                    app.voiceSpeaker.speak("未检索到「$q」相关开源音乐，已为你播放推荐曲目。", force = true)
                    if (!app.openMedia.state.value.isAudioPlaying) {
                        app.openMedia.togglePlayPause()
                    }
                }
            }
        }

        override fun onCustomAction(action: String, extras: Bundle?) {
            val app = solApp ?: return
            when (action) {
                ACTION_SOL_VOICE -> {
                    if (!isCurrentControllerTrusted()) return
                    triggerHandsFreeVoice(app)
                }
                ACTION_CYCLE_REPEAT -> app.openMedia.cycleRepeatMode()
            }
        }
    }

    private fun OpenMediaItem.toBrowserMediaItem(): MediaBrowser.MediaItem {
        val subtitle = buildString {
            append(artistOrSource.ifBlank { "开放源音频" })
            if (licenseTag.isNotBlank()) {
                append(" · ")
                append(licenseTag)
            }
        }
        return buildPlayableItem(
            mediaId = id,
            title = title,
            subtitle = subtitle,
        )
    }

    private fun buildPlayableItem(
        mediaId: String,
        title: String,
        subtitle: String,
    ): MediaBrowser.MediaItem {
        val desc = MediaDescription.Builder()
            .setMediaId(mediaId)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowser.MediaItem(desc, MediaBrowser.MediaItem.FLAG_PLAYABLE)
    }

    private data class MediaSnapshotKey(
        val currentId: String,
        val currentTitle: String,
        val currentArtist: String,
        val isPlaying: Boolean,
        val buffering: Boolean,
        val positionBucketSec: Long,
        val durationMs: Long,
        val speed: Float,
    )

    companion object {
        private const val SESSION_TAG = "SolCarMedia"
        private const val ROOT_ID = "root"
        const val MEDIA_ID_VOICE_TRIGGER = "sol_voice_trigger"
        const val MEDIA_ID_DAILY_BRIEF = "sol_daily_brief"
        const val ACTION_SOL_VOICE = "ai.sol.next.auto.ACTION_SOL_VOICE"
        const val ACTION_CYCLE_REPEAT = "ai.sol.next.auto.ACTION_CYCLE_REPEAT"

        private const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1

        private const val SolCarObservedBriefPrompt =
            "简短播报当前时间、今日安排与一条实用建议（60字内，适合开车听）"

        private val ASSISTANT_KEYWORDS = listOf(
            "sol",
            "阿比比",
            "索尔",
            "帮我",
            "打开",
            "发送",
            "发消息",
            "发微信",
            "打电话",
            "导航",
            "路线",
            "怎么走",
            "天气",
            "日程",
            "简报",
            "通知",
            "提醒",
            "几点",
            "总结",
            "问一下",
            "查一下",
            "搜索",
            "投屏",
            "carlife",
            "hicar",
            "carwith",
            "ask ",
            "open ",
            "send ",
            "weather",
            "navigate",
            "remind",
            "call ",
        )

        private const val PERM_MEDIA_CONTENT_CONTROL = "android.permission.MEDIA_CONTENT_CONTROL"

        private val TRUSTED_SYSTEM_AND_CAR_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.bluetooth",
            "com.google.android.bluetooth",
            "com.google.android.projection.gearhead",
            "com.google.android.gms",
            "com.google.android.googlequicksearchbox",
            "com.android.car",
            "com.android.car.media",
            "com.huawei.hicar",
            "com.huawei.ohos.car",
            "com.hihonor.hicar",
            "com.hihonor.carconnect",
            "com.hihonor.magiccar",
            "com.huawei.hms.car",
            "com.huawei.vassistant",
            "com.hihonor.vassistant",
            "com.miui.carlink",
            "com.xiaomi.carwith",
            "com.xiaomi.carlink",
            "com.miui.voiceassist",
            "com.xiaomi.voiceassistant",
            "com.oplus.carlink",
            "com.heytap.carlink",
            "com.coloros.carlink",
            "com.heytap.speechassist",
            "com.oplus.speechassist",
            "com.coloros.speechassist",
            "com.vivo.car.networking",
            "com.vivo.carlauncher",
            "com.vivo.joviincar",
            "com.vivo.agent",
            "com.vivo.aiengine",
            "com.flyme.auto.link",
            "com.flyme.link",
            "com.meizu.flymelink",
            "com.meizu.voiceassistant",
            "com.upuphone.star.launcher",
            "com.samsung.android.bixby.agent",
            "com.iccoa.carlink",
        )

        /** Mainstream domestic car-link & head-unit voice apps that may be installed in user space. */
        private val TRUSTED_DOMESTIC_CAR_LINK_PACKAGES = setOf(
            "com.baidu.carlife",
            "com.baidu.carlifevehicle",
            "com.baidu.carlife.xiaomi",
            "com.baidu.carlife.vivo",
            "com.baidu.carlife.oppo",
            "com.baidu.carlife.samsung",
            "com.baidu.carlife.honor",
            "com.baidu.carlife.meizu",
            "com.baidu.carlife.oneplus",
            "com.baidu.duer.auto",
            "com.baidu.BaiduMap",
            "net.easyconn",
            "net.easyconn.carman",
            "com.carbit.link",
            "cn.manstep.phonemirrorBox",
            "com.carlinkit.autokit",
            "com.tencent.wecar",
            "com.autonavi.amapauto",
            "com.iflytek.autofly.voiceassist",
            "com.aispeech.aios",
        )

        private val DEBUG_ALLOWED_TEST_PACKAGES = setOf(
            "com.google.android.mediasimulator",
            "com.google.android.projection.gearhead",
            "com.example.android.mediacontroller",
        )

        private const val SUPPORTED_ACTIONS =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or
                PlaybackState.ACTION_PLAY_FROM_SEARCH
    }
}
