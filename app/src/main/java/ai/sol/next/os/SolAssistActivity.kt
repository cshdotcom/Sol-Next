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
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Parcelable

/**
 * Zero-flash translucent Activity answering Android `ACTION_ASSIST`, `ACTION_VOICE_COMMAND`,
 * `ACTION_SEARCH`, `MEDIA_PLAY_FROM_SEARCH`, Baidu CarLife / OEM car voice assistant triggers,
 * and hardware assistant buttons.
 *
 * Security policy:
 * - Always enforces [SolPermissionBootstrap.isStartupGatePassed] before dispatching any voice command.
 * - Direct hands-free execution is ONLY allowed for verified trusted callers (own package, system UID /
 *   system assistant packages, or verified OEM car-link packages while genuinely in Car UI / car Bluetooth /
 *   external car display mode).
 * - Any untrusted or unknown external intent carrying a query NEVER executes silently; instead it opens
 *   [SolCanvasActivity] with the text prefilled in the composer for explicit user review and confirmation.
 */
class SolAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as? SolNextApp
        val spokenQuery = extractSpokenQuery(intent)
        val gatePassed = app != null && SolPermissionBootstrap.isStartupGatePassed(this, app)

        if (app != null && spokenQuery.isNotBlank()) {
            if (gatePassed && isTrustedHandsFreeCarCaller(app)) {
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
            // Untrusted/external caller or onboarding gate not yet passed: NEVER execute silently —
            // open SolCanvasActivity and prefill the composer so the user must explicitly review & tap Send.
            val prefillLaunch = Intent(this, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(SolCanvasActivity.EXTRA_INITIAL_INTENT, spokenQuery)
            }
            runCatching { startActivity(prefillLaunch) }
            finish()
            return
        }

        val action = app?.defaultAssistant?.preferredAction?.value ?: SolDefaultAssistAction.LIVE_VOICE
        val trustedSystemOrOwn = isTrustedSystemOrOwnCaller()
        val launch = Intent(this, SolCanvasActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (gatePassed) {
                when (action) {
                    SolDefaultAssistAction.LIVE_VOICE -> {
                        putExtra(SolCanvasActivity.EXTRA_OPEN_VOICE_LIVE, true)
                        if (trustedSystemOrOwn) {
                            putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                        }
                    }
                    SolDefaultAssistAction.STAR_PET -> putExtra(SolCanvasActivity.EXTRA_OPEN_STAR_PET, true)
                    SolDefaultAssistAction.SCREEN_RADAR -> {
                        putExtra(SolCanvasActivity.EXTRA_SCREEN_RADAR, true)
                        if (trustedSystemOrOwn) {
                            putExtra(SolCanvasActivity.EXTRA_INTERNAL_NONCE, SolCanvasActivity.INTERNAL_PROCESS_NONCE)
                        }
                    }
                    SolDefaultAssistAction.CHAT_HOME -> putExtra(SolCanvasActivity.EXTRA_OPEN_TAB, SolCanvasActivity.TAB_CHAT)
                }
            }
        }
        runCatching { startActivity(launch) }
        finish()
    }

    private fun resolveCallerPackage(): String? {
        val direct = callingPackage?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct

        // On Android 14+ (API 34+), use binder-verified Activity.getLaunchedFromPackage() exclusively.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching { launchedFromPackage?.trim().orEmpty() }
                .getOrDefault("")
                .takeIf { it.isNotEmpty() }
        }

        // On API < 34, Activity.getReferrer() reflects caller-supplied EXTRA_REFERRER / EXTRA_REFERRER_NAME
        // when present on the launching Intent. Treat ANY intent carrying either extra as UNTRUSTED (null).
        val incoming = intent
        val hasUntrustedReferrerExtra = incoming != null && (
            incoming.hasExtra(Intent.EXTRA_REFERRER) ||
                incoming.hasExtra(Intent.EXTRA_REFERRER_NAME) ||
                runCatching {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra<Parcelable>(Intent.EXTRA_REFERRER)
                }.getOrNull() != null ||
                runCatching { incoming.getStringExtra(Intent.EXTRA_REFERRER_NAME) }.getOrNull() != null
            )
        if (hasUntrustedReferrerExtra) return null

        val ref = runCatching { referrer }.getOrNull()
        if (ref?.scheme == "android-app") {
            return ref.host?.trim()?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    /**
     * Verifies that this trampoline Activity was launched by Android system UI / system process
     * or by Sol Next's own process with a valid internal intent token — NEVER an untrusted third-party caller.
     */
    private fun isTrustedSystemOrOwnCaller(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val uid = runCatching { launchedFromUid }.getOrDefault(-1)
            if (uid == android.os.Process.SYSTEM_UID) return true
        }
        val callerPkg = resolveCallerPackage() ?: return false
        if (callerPkg == packageName) {
            return SolCanvasActivity.verifyInternalIntentToken(this, intent)
        }
        val appInfo = runCatching { packageManager.getApplicationInfo(callerPkg, 0) }.getOrNull() ?: return false
        return (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    }

    private fun isTrustedHandsFreeCarCaller(app: SolNextApp): Boolean {
        val callerPkg = resolveCallerPackage() ?: return false
        if (callerPkg == packageName) {
            return SolCanvasActivity.verifyInternalIntentToken(this, intent)
        }

        val carState = SolCarAutoConnectEngine.state.value
        val inActiveCarContext = carState.connectedCarBluetoothName.isNotBlank() ||
            ai.sol.next.auto.SolCarExternalDisplayProjector.state.value.externalDisplays.isNotEmpty() ||
            runCatching { ai.sol.next.auto.SolCarProtocolMatrix.isInCarUiMode(app) }.getOrDefault(false)
        if (!inActiveCarContext) return false

        if (callerPkg in VERIFIED_CAR_ASSISTANT_PACKAGES) return true

        val appInfo = runCatching { packageManager.getApplicationInfo(callerPkg, 0) }.getOrNull() ?: return false
        val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        return isSystemApp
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

    private companion object {
        val VERIFIED_CAR_ASSISTANT_PACKAGES = setOf(
            "com.baidu.carlife",
            "com.baidu.carlife.xiaomi",
            "com.baidu.carlife.vivo",
            "com.baidu.carlife.oppo",
            "com.baidu.carlife.honor",
            "com.huawei.hicar",
            "com.miui.carlink",
            "com.xiaomi.carlink",
            "com.heytap.carlink",
            "com.oplus.carlink",
            "com.vivo.carlink",
            "com.vivo.car.networking",
            "com.hihonor.carlink",
            "com.google.android.projection.gearhead",
        )
    }
}
