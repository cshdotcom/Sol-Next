/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives a 6-digit Android Wireless Debugging pairing code directly from the notification shade
 * (`RemoteInput`) so the user NEVER has to leave the Settings pairing dialog (which closes the port).
 * Holds the process awake via [goAsync] until pairing completes.
 */
class SolPairingCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(SolWirelessAdb.KEY_NOTIFY_CODE)
            ?.toString()
            ?: return
        val port = intent.getIntExtra(SolWirelessAdb.EXTRA_NOTIFY_PORT, -1).takeIf { it in 1..65535 }
        val app = context.applicationContext as? SolNextApp ?: return
        val pending = goAsync()
        val pairingJob = app.appScope.launch {
            app.wirelessAdb.handleNotificationCode(code, port)
        }
        app.appScope.launch {
            try {
                // Respect Android's 10s BroadcastReceiver budget without cancelling the in-flight pairing/connect coroutine!
                withTimeoutOrNull(8_500L) {
                    pairingJob.join()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
