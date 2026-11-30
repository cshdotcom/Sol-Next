/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

/**
 * Restores user-enabled background perception / proactive assistant & standby checks on device boot
 * (after credential-encrypted storage is unlocked) or in-place app upgrade (`MY_PACKAGE_REPLACED`).
 */
class SolBootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }
        val um = runCatching { context.getSystemService(UserManager::class.java) }.getOrNull()
        if (um != null && !um.isUserUnlocked) return
        val app = context.applicationContext as? SolNextApp ?: return
        runCatching { app.personalPerception.refreshLivePerceptionAsync() }
        runCatching {
            val routines = app.routineStore.routines.value
            ai.sol.next.personal.SolRoutineScheduler.rescheduleAll(app, routines)
        }
        runCatching {
            val callCfg = app.calls.settings.state.value
            if (callCfg.enabled && callCfg.autoAnswer && callCfg.backgroundStandbyEnabled) {
                ai.sol.next.calls.SolCallStandbyService.start(app)
            }
        }
    }
}
