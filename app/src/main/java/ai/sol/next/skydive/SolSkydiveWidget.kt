/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.R
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews

/**
 * Home Screen 1-Tap Skydive Cursor Widget (1-to-1 parity with Joyride's `StartWidget`).
 *
 * Launches live voice Skydive control straight from the home screen (auto-routing to Universal
 * Skydive for DeepSeek / free credit / BYOK or Official Skydive if signed in), hides cleanly
 * while a session is live, and supports 1-tap `requestPinAppWidget`.
 */
class SolSkydiveWidget : AppWidgetProvider() {

    companion object {
        fun isPinSupported(context: Context): Boolean = runCatching {
            AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported
        }.getOrDefault(false)

        fun requestPin(context: Context): Boolean = runCatching {
            val manager = AppWidgetManager.getInstance(context)
            manager.isRequestPinAppWidgetSupported &&
                manager.requestPinAppWidget(ComponentName(context, SolSkydiveWidget::class.java), null, null)
        }.getOrDefault(false)

        fun refresh(context: Context) {
            try {
                val provider = ComponentName(context, SolSkydiveWidget::class.java)
                val manager = AppWidgetManager.getInstance(context)
                if (manager.getAppWidgetIds(provider).isNotEmpty()) {
                    manager.updateAppWidget(provider, views(context))
                }
            } catch (e: RuntimeException) {
                Log.w("SolSkydiveWidget", "Could not update home screen widget", e)
            }
        }

        private fun startPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                action = SolSkydiveLaunchActivity.ACTION_START_SMART
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return PendingIntent.getActivity(
                context,
                4106,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        internal fun views(
            context: Context,
            live: Boolean = SolOfficialSkydiveService.active != null || SolUniversalSkydiveService.active != null,
        ): RemoteViews {
            val tap = if (live) null else startPendingIntent(context)
            return RemoteViews(context.packageName, R.layout.sol_skydive_widget).apply {
                setViewVisibility(R.id.sol_skydive_widget_root, if (live) View.INVISIBLE else View.VISIBLE)
                setContentDescription(R.id.sol_skydive_widget_root, if (live) null else "codex go 实时语音操控")
                setOnClickPendingIntent(R.id.sol_skydive_widget_root, tap)
            }
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context))
    }
}
