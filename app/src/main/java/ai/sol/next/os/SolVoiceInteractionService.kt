/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Android System VoiceInteractionService)
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Official Android `VoiceInteractionService` so Sol Next can be selected cleanly as the phone's
 * System Default Digital Assistant (supporting power-button long-press & corner swipe-up globally).
 */
class SolVoiceInteractionService : VoiceInteractionService()

class SolVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = SolVoiceInteractionSession(this)
}

/**
 * Minimal compliant `RecognitionService` required by Android's `VoiceInteractionServiceInfo`
 * validation on Android 12–16 so Sol Next is eligible for `RoleManager.ROLE_ASSISTANT`.
 */
class SolRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onCancel(listener: Callback?) {
        // No active recognition session to cancel.
    }

    override fun onStopListening(listener: Callback?) {
        runCatching { listener?.endOfSpeech() }
    }
}

class SolVoiceInteractionSession(private val ctx: Context) : VoiceInteractionSession(ctx) {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        // Prevent an empty transparent session window from flickering above the launched Activity.
        setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val app = ctx.applicationContext as? SolNextApp
        val action = app?.defaultAssistant?.preferredAction?.value ?: SolDefaultAssistAction.LIVE_VOICE
        val launch = Intent(ctx, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            when (action) {
                SolDefaultAssistAction.LIVE_VOICE -> {
                    putExtra(SolCanvasActivity.EXTRA_OPEN_VOICE_LIVE, true)
                    putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                }
                SolDefaultAssistAction.STAR_PET -> putExtra(SolCanvasActivity.EXTRA_OPEN_STAR_PET, true)
                SolDefaultAssistAction.SCREEN_RADAR -> {
                    putExtra(SolCanvasActivity.EXTRA_SCREEN_RADAR, true)
                    putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                }
                SolDefaultAssistAction.CHAT_HOME -> putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
            }
        }
        // Prefer BAL-exempt startAssistantActivity on Android 14–16; fall back to ctx.startActivity.
        val launched = runCatching {
            startAssistantActivity(launch)
            true
        }.getOrDefault(false)
        if (!launched) {
            runCatching { ctx.startActivity(launch) }
        }
        mainHandler.postDelayed({ runCatching { finish() } }, 250L)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
