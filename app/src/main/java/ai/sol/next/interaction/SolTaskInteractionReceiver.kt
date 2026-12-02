/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.interaction

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * Non-exported receiver (`android:exported="false"`) handling direct inline replies (`RemoteInput`)
 * and quick action buttons from [SolTaskInteractionHub]'s unanswered-task escalation notification.
 */
class SolTaskInteractionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        val promptId = intent.getStringExtra(SolTaskInteractionHub.EXTRA_PROMPT_ID)
        when (act) {
            SolTaskInteractionHub.ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val replyText = results?.getCharSequence(SolTaskInteractionHub.KEY_REMOTE_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (replyText.isNotEmpty()) {
                    SolTaskInteractionHub.deliverReply(
                        text = replyText,
                        promptId = promptId,
                        cancelled = false,
                        source = "notification_reply",
                    )
                }
            }
            SolTaskInteractionHub.ACTION_OPTION -> {
                val optionText = intent.getStringExtra(SolTaskInteractionHub.EXTRA_OPTION_TEXT)
                    ?.trim()
                    .orEmpty()
                if (optionText.isNotEmpty()) {
                    SolTaskInteractionHub.deliverReply(
                        text = optionText,
                        promptId = promptId,
                        cancelled = false,
                        source = "notification_action",
                    )
                }
            }
            SolTaskInteractionHub.ACTION_STOP -> {
                val matched = SolTaskInteractionHub.cancelPrompt(
                    promptId = promptId,
                    reason = "notification_stop",
                    text = "",
                )
                if (!matched && promptId.isNullOrBlank()) {
                    SolTaskInteractionHub.cancelNotification(context)
                }
            }
        }
    }
}
