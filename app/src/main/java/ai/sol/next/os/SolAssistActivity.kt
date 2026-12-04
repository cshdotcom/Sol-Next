/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 System Assist Trampoline Activity)
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.auto.SolCarAutoConnectEngine
import ai.sol.next.canvas.SolCanvasActivity
import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle

/**
 * Zero-flash translucent Activity answering Android `ACTION_ASSIST`, `ACTION_VOICE_COMMAND`,
 * `ACTION_SEARCH`, `MEDIA_PLAY_FROM_SEARCH`, Baidu CarLife / OEM car voice assistant triggers,
 * and hardware assistant buttons.
 *
 * When invoked with a spoken query from a car head-unit voice assistant (小度/CarLife语音, 小爱,
 * 小艺, 小布, Jovi, YOYO, 讯飞/思必驰, or steering-wheel voice), executes the command immediately
 * with hands-free Bluetooth/Car Audio TTS readback without forcing distracting phone-screen taps!
 */
class SolAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as? SolNextApp
        val spokenQuery = extractSpokenQuery(intent)

        if (app != null && spokenQuery.isNotBlank()) {
            val source = when (intent?.action.orEmpty()) {
                "com.baidu.carlife.action.VOICE_COMMAND",
                "com.baidu.carlife.ACTION_START_VOICE",
                -> "百度 CarLife 语音"
                "ai.sol.next.ACTION_CAR_VOICE" -> "车机语音助手"
                "android.media.action.MEDIA_PLAY_FROM_SEARCH" -> "车载媒体语音"
                else -> "系统/车机语音助手"
            }
            SolCarAutoConnectEngine.dispatchCarVoiceCommand(app, spokenQuery, source = source)
            finish()
            return
        }

        val action = app?.defaultAssistant?.preferredAction?.value ?: SolDefaultAssistAction.LIVE_VOICE
        val launch = Intent(this, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            when (action) {
                SolDefaultAssistAction.LIVE_VOICE -> putExtra(SolCanvasActivity.EXTRA_OPEN_VOICE_LIVE, true)
                SolDefaultAssistAction.STAR_PET -> putExtra(SolCanvasActivity.EXTRA_OPEN_STAR_PET, true)
                SolDefaultAssistAction.SCREEN_RADAR -> putExtra(SolCanvasActivity.EXTRA_SCREEN_RADAR, true)
                SolDefaultAssistAction.CHAT_HOME -> putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
            }
        }
        runCatching { startActivity(launch) }
        finish()
    }

    private fun extractSpokenQuery(intent: Intent?): String {
        if (intent == null) return ""
        val candidates = listOf(
            intent.getStringExtra(SearchManager.QUERY),
            intent.getStringExtra(Intent.EXTRA_TEXT),
            intent.getStringExtra("q"),
            intent.getStringExtra("query"),
            intent.getStringExtra("command"),
            intent.getStringExtra("prompt"),
            intent.getStringExtra("text"),
            intent.getStringExtra("android.intent.extra.PROCESS_TEXT"),
            intent.data?.getQueryParameter("q"),
            intent.data?.getQueryParameter("query"),
        )
        return candidates.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty().take(1000)
    }
}
