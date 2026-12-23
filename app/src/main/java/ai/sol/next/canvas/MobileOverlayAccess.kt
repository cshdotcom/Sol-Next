// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.settings.SolSettingsStore
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState

internal enum class OverlayReturn { WAIT, DISCARD, DENIED, ENABLE }

/** Android returns no reliable result code for the overlay settings screen. */
internal fun overlayReturn(
    requestedBy: String?, currentOwner: String?, returned: Boolean, resumed: Boolean, allowed: () -> Boolean,
): OverlayReturn = when {
    requestedBy.isNullOrBlank() || requestedBy != currentOwner -> OverlayReturn.DISCARD
    !returned || !resumed -> OverlayReturn.WAIT
    allowed() -> OverlayReturn.ENABLE
    else -> OverlayReturn.DENIED
}

/** Finish just the selected action after the user returns from Android settings. */
@Composable
internal fun rememberFloatingWindowRequest(app: SolNextApp, enable: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val denied = solTr("悬浮窗未开启，仍可在应用内使用对话。", "Overlay off. You can still chat in the app.")
    val unavailable = solTr("无法打开悬浮窗设置，请在系统设置中搜索「显示在其他应用上层」。",
        "Could not open settings. Search Android settings for “Display over other apps”.")
    // A new login, including to the same account, must not inherit an unfinished action.
    fun owner() = app.auth.account.value?.takeIf { it.uid.isNotBlank() }?.let {
        SolSettingsStore.modelReviewId("${it.uid}@${it.loggedInAtMs}")
    }
    var requestedBy by rememberSaveable { mutableStateOf<String?>(null) }
    var returned by rememberSaveable { mutableStateOf(false) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (requestedBy != null) returned = true
    }
    if (requestedBy != null) {
        LaunchedEffect(requestedBy, returned, lifecycle.value) {
            val result = overlayReturn(requestedBy, owner(), returned, lifecycle.value == Lifecycle.State.RESUMED) {
                SolPermissionBootstrap.hasOverlayPermission(app)
            }
            if (result == OverlayReturn.WAIT) return@LaunchedEffect
            requestedBy = null
            returned = false
            when (result) {
                OverlayReturn.ENABLE -> enable()
                OverlayReturn.DENIED -> Toast.makeText(context, denied, Toast.LENGTH_SHORT).show()
                else -> Unit
            }
        }
    }
    return request@{
        if (requestedBy != null || lifecycle.value != Lifecycle.State.RESUMED) return@request
        val current = owner() ?: return@request
        if (SolPermissionBootstrap.hasOverlayPermission(app)) {
            enable()
            return@request
        }
        requestedBy = current
        runCatching {
            settings.launch(checkNotNull(SolPermissionBootstrap.intentForSpecial(context, "overlay")))
        }.recoverCatching {
            settings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }.onFailure {
            requestedBy = null
            Toast.makeText(context, unavailable, Toast.LENGTH_LONG).show()
        }
    }
}
