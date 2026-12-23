/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android Quick Settings Tile (1-to-1 parity with Joyride's `StartTile`).
 *
 * Tap from the notification shade in ANY app to launch live voice Skydive control
 * (automatically using Official Skydive if signed in, or Universal Skydive for DeepSeek /
 * free trial / any BYOK model!), or tap again to stop an active session immediately.
 */
class SolSkydiveQuickTileService : TileService() {
    private val scope = MainScope()

    override fun onStartListening() {
        scope.launch {
            combine(
                SolOfficialSkydiveService.state,
                SolUniversalSkydiveService.state,
            ) { official, universal -> official.active || universal.active }.collect { live ->
                showSession(live)
            }
        }
    }

    private fun showSession(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "运行中 · 点按停止" else "实时语音操控"
        }
        tile.updateTile()
    }

    override fun onStopListening() {
        scope.coroutineContext.cancelChildren()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val official = SolOfficialSkydiveService.active
        val universal = SolUniversalSkydiveService.active
        when {
            official != null -> official.end()
            universal != null -> universal.end()
            qsTile?.state == Tile.STATE_ACTIVE -> showSession(false)
            isLocked -> unlockAndRun { launchSkydive() }
            else -> launchSkydive()
        }
    }

    private fun launchSkydive() {
        val intent = Intent(this, SolSkydiveLaunchActivity::class.java).apply {
            action = SolSkydiveLaunchActivity.ACTION_START_SMART
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                4105,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
