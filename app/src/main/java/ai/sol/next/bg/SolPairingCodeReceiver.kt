/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives a 6-digit Android Wireless Debugging pairing code directly from the notification shade
 * (`RemoteInput`) so the user NEVER has to leave the Settings pairing dialog (which closes the port).
 * Holds the process awake via [goAsync] until pairing completes.
 */
class SolPairingCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = runCatching {
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(SolWirelessAdb.KEY_NOTIFY_CODE)
                ?.takeIf { it.length in 1..32 }?.toString()
        }.getOrNull() ?: return
        val generation = runCatching {
            intent.getLongExtra(SolWirelessAdb.EXTRA_NOTIFY_GENERATION, -1L)
        }.getOrNull()?.takeIf { it > 0L } ?: return
        val port = runCatching { intent.getIntExtra(SolWirelessAdb.EXTRA_NOTIFY_PORT, -1) }
            .getOrNull()?.takeIf { it in 1..65535 }
        val app = context.applicationContext as? SolNextApp ?: return
        val pending = goAsync()
        val pairingJob = app.appScope.launch(Dispatchers.IO) {
            try {
                app.wirelessAdb.handleNotificationCode(code, port, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A malformed/expired reply must not crash the host or disclose its content.
            }
        }
        app.appScope.launch(Dispatchers.IO) {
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
