/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 System Default Digital Assistant)
 */

package ai.sol.next.os

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-selectable launch action when Sol Next is invoked as the Android System Default Digital Assistant
 * (e.g. long-press power button, corner swipe-up, headset voice button, or Quick Settings trigger).
 */
enum class SolDefaultAssistAction(
    val id: String,
    val labelZh: String,
    val descZh: String,
    val labelEn: String = labelZh,
) {
    LIVE_VOICE("live_voice", "实时语音对话", "秒开全双工语音光球，直接说话即刻响应", "Live Voice"),
    STAR_PET("star_pet", "星光小星人阿比比", "唤起小星人陪伴与快捷互动菜单", "3D Sol Pet"),
    SCREEN_RADAR("screen_radar", "灵动识屏雷达", "智能极速读屏，一键总结、翻译、比价与提取待办", "Screen Radar"),
    CHAT_HOME("chat_home", "直达主对话", "打开 Sol Next 极速输入与任务工作台", "Chat Home"),
    ;

    companion object {
        fun fromId(raw: String?): SolDefaultAssistAction =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: LIVE_VOICE
    }
}

/**
 * Manages Android System Default Digital Assistant registration (`RoleManager.ROLE_ASSISTANT`),
 * live status detection, and user-selectable assist launch preferences.
 */
class SolDefaultAssistantManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _preferredAction = MutableStateFlow(
        SolDefaultAssistAction.fromId(prefs.getString(K_ACTION, SolDefaultAssistAction.LIVE_VOICE.id)),
    )
    val preferredAction: StateFlow<SolDefaultAssistAction> = _preferredAction.asStateFlow()

    fun setPreferredAction(action: SolDefaultAssistAction) {
        prefs.edit().putString(K_ACTION, action.id).apply()
        _preferredAction.value = action
    }

    /** Checks live whether Sol Next currently holds the system Assistant role or secure assistant slot. */
    fun isSystemDefaultAssistant(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = runCatching { appContext.getSystemService(RoleManager::class.java) }.getOrNull()
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
            }
        }
        val pkg = appContext.packageName
        val secureAssist = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "assistant")
        }.getOrNull().orEmpty()
        val secureVoice = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        val assistPkg = ComponentName.unflattenFromString(secureAssist)?.packageName
        val voicePkg = ComponentName.unflattenFromString(secureVoice)?.packageName
        return assistPkg == pkg || voicePkg == pkg
    }

    /**
     * Returns the official `RoleManager.ROLE_ASSISTANT` prompt Intent WITHOUT `FLAG_ACTIVITY_NEW_TASK`
     * so Compose / Activity callers can launch it cleanly via `ActivityResultLauncher`.
     * Returns `null` if the role is unavailable or already held by Sol Next.
     */
    fun buildRoleRequestIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val rm = runCatching { appContext.getSystemService(RoleManager::class.java) }.getOrNull() ?: return null
        if (!rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) || rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
            return null
        }
        return runCatching { rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT) }.getOrNull()
    }

    /** Fallback system settings intent: `ACTION_VOICE_INPUT_SETTINGS` -> `ACTION_MANAGE_DEFAULT_APPS_SETTINGS`. */
    fun buildFallbackAssistantSettingsIntent(): Intent {
        val voiceInput = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (voiceInput.resolveActivity(appContext.packageManager) != null) return voiceInput
        return Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Builds the best system intent to let the user pick Sol Next as their Default Digital Assistant. */
    fun buildSelectDefaultAssistantIntent(): Intent =
        buildRoleRequestIntent() ?: buildFallbackAssistantSettingsIntent()

    fun openSystemDefaultAssistantSettings(context: Context): Boolean {
        val roleIntent = buildRoleRequestIntent()
        if (roleIntent != null && context is Activity) {
            val launchedRole = runCatching {
                @Suppress("DEPRECATION")
                context.startActivityForResult(roleIntent, REQ_CODE_ROLE_ASSISTANT)
                true
            }.getOrDefault(false)
            if (launchedRole) return true
        }
        val fallback = buildFallbackAssistantSettingsIntent()
        return runCatching {
            if (context !is Activity) fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
            true
        }.getOrElse {
            runCatching {
                val defaultApps = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(defaultApps)
                true
            }.getOrDefault(false)
        }
    }

    private companion object {
        const val PREFS = "sol_next_default_assistant_v1"
        const val K_ACTION = "assist_preferred_action"
        const val REQ_CODE_ROLE_ASSISTANT = 9501
    }
}
