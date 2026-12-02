/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.i18n

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale

/**
 * Global 36-language unified localization & voice engine for Sol Next (`v9.5.2`).
 *
 * Design contract:
 *  - Auto-detection (`AUTO_CODE = "auto"`) strictly follows the phone's **system UI language**
 *    (`Configuration.locales` / `Resources.getSystem().configuration.locales` / `Locale.getDefault()`).
 *  - NEVER inspects geographic region, country code, SIM MCC/MNC, timezone, or IP location.
 *  - Synchronizes ALL layers from one single setting: UI strings + RTL layout mirroring (`AR`/`HE`/`FA`/`UR`),
 *    LLM conversation & task language directive, Android/Cloud ASR speech recognition locale, and TTS voice synthesis!
 */
enum class SolLanguage(
    val code: String,
    val nativeName: String,
    val englishName: String,
    val bcp47Tag: String,
    val llmName: String,
    val isRtl: Boolean = false,
    val speechLocaleTag: String = bcp47Tag,
) {
    ZH_CN("zh-CN", "简体中文", "Chinese (Simplified)", "zh-Hans", "Simplified Chinese", speechLocaleTag = "zh-CN"),
    ZH_TW("zh-TW", "繁體中文", "Chinese (Traditional)", "zh-Hant", "Traditional Chinese", speechLocaleTag = "zh-TW"),
    EN("en", "English", "English", "en", "English", speechLocaleTag = "en-US"),
    JA("ja", "日本語", "Japanese", "ja", "Japanese", speechLocaleTag = "ja-JP"),
    KO("ko", "한국어", "Korean", "ko", "Korean", speechLocaleTag = "ko-KR"),
    ES("es", "Español", "Spanish", "es", "Spanish", speechLocaleTag = "es-ES"),
    FR("fr", "Français", "French", "fr", "French", speechLocaleTag = "fr-FR"),
    DE("de", "Deutsch", "German", "de", "German", speechLocaleTag = "de-DE"),
    PT("pt", "Português", "Portuguese", "pt", "Portuguese", speechLocaleTag = "pt-BR"),
    RU("ru", "Русский", "Russian", "ru", "Russian", speechLocaleTag = "ru-RU"),
    AR("ar", "العربية", "Arabic", "ar", "Arabic", isRtl = true, speechLocaleTag = "ar-SA"),
    HI("hi", "हिन्दी", "Hindi", "hi", "Hindi", speechLocaleTag = "hi-IN"),
    ID("id", "Bahasa Indonesia", "Indonesian", "id", "Indonesian", speechLocaleTag = "id-ID"),
    VI("vi", "Tiếng Việt", "Vietnamese", "vi", "Vietnamese", speechLocaleTag = "vi-VN"),
    TH("th", "ภาษาไทย", "Thai", "th", "Thai", speechLocaleTag = "th-TH"),
    TR("tr", "Türkçe", "Turkish", "tr", "Turkish", speechLocaleTag = "tr-TR"),
    IT("it", "Italiano", "Italian", "it", "Italian", speechLocaleTag = "it-IT"),
    NL("nl", "Nederlands", "Dutch", "nl", "Dutch", speechLocaleTag = "nl-NL"),
    PL("pl", "Polski", "Polish", "pl", "Polish", speechLocaleTag = "pl-PL"),
    MS("ms", "Bahasa Melayu", "Malay", "ms", "Malay", speechLocaleTag = "ms-MY"),
    UK("uk", "Українська", "Ukrainian", "uk", "Ukrainian", speechLocaleTag = "uk-UA"),
    SV("sv", "Svenska", "Swedish", "sv", "Swedish", speechLocaleTag = "sv-SE"),
    NB("nb", "Norsk", "Norwegian", "nb", "Norwegian", speechLocaleTag = "nb-NO"),
    DA("da", "Dansk", "Danish", "da", "Danish", speechLocaleTag = "da-DK"),
    FI("fi", "Suomi", "Finnish", "fi", "Finnish", speechLocaleTag = "fi-FI"),
    CS("cs", "Čeština", "Czech", "cs", "Czech", speechLocaleTag = "cs-CZ"),
    HU("hu", "Magyar", "Hungarian", "hu", "Hungarian", speechLocaleTag = "hu-HU"),
    RO("ro", "Română", "Romanian", "ro", "Romanian", speechLocaleTag = "ro-RO"),
    EL("el", "Ελληνικά", "Greek", "el", "Greek", speechLocaleTag = "el-GR"),
    HE("he", "עברית", "Hebrew", "he", "Hebrew", isRtl = true, speechLocaleTag = "he-IL"),
    FA("fa", "فارسی", "Persian", "fa", "Persian", isRtl = true, speechLocaleTag = "fa-IR"),
    UR("ur", "اردو", "Urdu", "ur", "Urdu", isRtl = true, speechLocaleTag = "ur-PK"),
    BN("bn", "বাংলা", "Bengali", "bn", "Bengali", speechLocaleTag = "bn-BD"),
    TA("ta", "தமிழ்", "Tamil", "ta", "Tamil", speechLocaleTag = "ta-IN"),
    TL("tl", "Filipino", "Filipino", "fil", "Filipino", speechLocaleTag = "fil-PH"),
    SW("sw", "Kiswahili", "Swahili", "sw", "Swahili", speechLocaleTag = "sw-KE"),
    ;

    fun toLocale(): Locale = Locale.forLanguageTag(bcp47Tag)

    /** Full BCP-47 speech/TTS locale (e.g. `ja-JP`, `es-ES`, `ar-SA`) for ASR & TextToSpeech engines. */
    fun toSpeechLocale(): Locale = Locale.forLanguageTag(speechLocaleTag)

    companion object {
        const val AUTO_CODE = "auto"

        fun fromCodeOrNull(raw: String?): SolLanguage? {
            val clean = raw?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT) ?: return null
            if (clean.isEmpty() || clean == AUTO_CODE) return null
            return entries.firstOrNull { it.code.equals(clean, ignoreCase = true) || it.bcp47Tag.equals(clean, ignoreCase = true) }
                ?: when (clean) {
                    "zh", "zh-hans", "zh-sg" -> ZH_CN
                    "zh-hant", "zh-hk", "zh-mo" -> ZH_TW
                    "in" -> ID
                    "iw" -> HE
                    "no" -> NB
                    "fil", "fil-ph" -> TL
                    else -> entries.firstOrNull { it.code.substringBefore('-').equals(clean.substringBefore('-'), ignoreCase = true) }
                }
        }

        /**
         * Strictly matches by **language** (and Chinese script Hans/Hant when language == `zh`),
         * NEVER by geographic region/country for any other language!
         */
        fun resolveFromLocale(locale: Locale): SolLanguage? {
            val rawLang = locale.language.lowercase(Locale.ROOT)
            val lang = when (rawLang) {
                "in" -> "id" // Java legacy code for Indonesian
                "iw" -> "he" // Java legacy code for Hebrew
                "no" -> "nb"
                "fil" -> "tl"
                else -> rawLang
            }
            return when (lang) {
                "zh" -> {
                    val script = locale.script.lowercase(Locale.ROOT)
                    val tag = locale.toLanguageTag().lowercase(Locale.ROOT)
                    when {
                        script == "hant" || tag.contains("-hant") -> ZH_TW
                        script == "hans" || tag.contains("-hans") -> ZH_CN
                        // Android ROMs that omit `Hant` script represent Traditional Chinese language as zh-TW/HK/MO
                        tag == "zh-tw" || tag == "zh-hk" || tag == "zh-mo" -> ZH_TW
                        else -> ZH_CN
                    }
                }
                "en" -> EN
                "ja" -> JA
                "ko" -> KO
                "es" -> ES
                "fr" -> FR
                "de" -> DE
                "pt" -> PT
                "ru" -> RU
                "ar" -> AR
                "hi" -> HI
                "id" -> ID
                "vi" -> VI
                "th" -> TH
                "tr" -> TR
                "it" -> IT
                "nl" -> NL
                "pl" -> PL
                "ms" -> MS
                "uk" -> UK
                "sv" -> SV
                "nb", "nn" -> NB
                "da" -> DA
                "fi" -> FI
                "cs" -> CS
                "hu" -> HU
                "ro" -> RO
                "el" -> EL
                "he" -> HE
                "fa" -> FA
                "ur" -> UR
                "bn" -> BN
                "ta" -> TA
                "tl" -> TL
                "sw" -> SW
                else -> null
            }
        }

        /** Walks the user's ordered phone system language list and returns the first supported match (fallback EN). */
        fun resolveFromLocales(locales: List<Locale>): SolLanguage {
            for (loc in locales) {
                resolveFromLocale(loc)?.let { return it }
            }
            return EN
        }

        fun resolveSystemLanguage(configuration: Configuration? = null): SolLanguage {
            val locales = mutableListOf<Locale>()
            val cfg = configuration ?: runCatching { Resources.getSystem().configuration }.getOrNull()
            if (cfg != null) {
                val list = cfg.locales
                for (i in 0 until list.size()) {
                    list.get(i)?.let { locales += it }
                }
            }
            if (locales.isEmpty()) {
                locales += Locale.getDefault()
            }
            return resolveFromLocales(locales)
        }

        fun resolve(savedCode: String?, configuration: Configuration? = null): SolLanguage {
            val clean = savedCode?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals(AUTO_CODE, ignoreCase = true)) {
                return resolveSystemLanguage(configuration)
            }
            return fromCodeOrNull(clean) ?: resolveSystemLanguage(configuration)
        }
    }
}

@Immutable
data class SolStrings(
    // Common
    val close: String,
    val cancel: String,
    val save: String,
    val confirm: String,
    val delete: String,
    val keep: String,
    val copy: String,
    val speak: String,
    val stop: String,
    val copiedToast: String,
    val collapse: String,
    // Home (Screen 1)
    val heroTagline: String,
    val authorBadge: String,
    val contactBadge: String,
    val contactCopiedToast: String,
    val inCallChip: String,
    val virtualScreenActiveChip: String,
    val taskRunningPill: String,
    val taskReadyPill: String,
    val voicePromptIdle: String,
    val inputPlaceholder: String,
    val stopVoice: String,
    val switchToText: String,
    val bargeIn: String,
    val liveTranscribing: String,
    val solSpeaking: String,
    val solThinking: String,
    val chatReply: String,
    val youBadge: String,
    val quickStarters: List<String>,
    val voiceErrorTitle: String,
    val voiceNeedApiTitle: String,
    val configureApiBtn: String,
    val retryBtn: String,
    // Drawer
    val newChat: String,
    val tabHome: String,
    val tabHomeSub: String,
    val tabTasks: String,
    val tabTasksSub: String,
    val tabTasksLive: String,
    val tabCall: String,
    val tabCallSub: String,
    val tabCallLive: String,
    val tabSettings: String,
    val tabSettingsSub: String,
    val floatingCapsule: String,
    val floatingCapsuleSub: String,
    val floatingCapsuleNeedA11y: String,
    val keepScreenOn: String,
    val keepScreenOnSub: String,
    val touchGuard: String,
    val touchGuardSub: String,
    val recentTasks: String,
    val deleteTaskTitle: String,
    val deleteTaskSub: String,
    // Task Execution (Screen 2)
    val tasksTitle: String,
    val noTasksTitle: String,
    val noTasksDesc: String,
    val goSpeakBtn: String,
    val statusRunning: String,
    val statusStopped: String,
    val statusPending: String,
    val statusPartial: String,
    val statusDone: String,
    val execProgress: String,
    val taskReport: String,
    val taskStoppedTitle: String,
    val taskErrorTitle: String,
    val copyReport: String,
    val speakReport: String,
    val pinShortcut: String,
    val pinnedShortcut: String,
    val resumeTask: String,
    val rerunTask: String,
    val stopCurrentTask: String,
    val backHome: String,
    // AI Call (Screen 3)
    val callTitle: String,
    val callHistorySettings: String,
    val callHeadlineIdle: String,
    val callHeadlineAiActive: String,
    val callHeadlineRinging: String,
    val callHeadlineDialing: String,
    val callHeadlineActive: String,
    val callSubtitleIdle: String,
    val callBubbleIdle: String,
    val callAttachAi: String,
    val callAnswerAi: String,
    val callDecline: String,
    val callHangupNow: String,
    // Settings (Screen 4)
    val settingsTitle: String,
    val sectionModel: String,
    val providerLabel: String,
    val apiLabel: String,
    val modelLabel: String,
    val providerFreeDeepSeek: String,
    val providerBuiltIn: String,
    val apiFreeBuiltIn: String,
    val apiBuiltIn: String,
    val apiNotConfigured: String,
    val sectionLanguage: String,
    val languageRowLabel: String,
    val languageAutoLabel: String,
    val languageAutoSub: String,
    val languagePickerTitle: String,
    val languagePickerSub: String,
    val sectionProtection: String,
    val keepScreenOnLabel: String,
    val keepScreenOnDesc: String,
    val touchGuardLabel: String,
    val touchGuardDesc: String,
    val allowPaymentLabel: String,
    val allowPaymentDesc: String,
    val allowWechatLabel: String,
    val allowWechatDesc: String,
    val allowSensitiveLabel: String,
    val allowSensitiveDesc: String,
    val sectionPrivacy: String,
    val localStorageLabel: String,
    val shareUsageLabel: String,
    val personalMemoryLabel: String,
    val encryptedOnDevice: String,
    val permissionsLabel: String,
    val sectionOther: String,
    val aboutSolNext: String,
    val newVersionBadgePrefix: String,
    // Quick Hub
    val quickHubTitle: String,
    val quickHubSub: String,
    val screenTranslate: String,
    val screenTranslateSub: String,
    val scheduledTasks: String,
    val scheduledTasksSub: String,
    val gameHub: String,
    val trySaying: String,
    // Onboarding
    val welcomeTitle: String,
    val onboardingSubtitle: String,
    val stepMicTitle: String,
    val stepA11yTitle: String,
    val stepKeepAliveTitle: String,
    val stepWirelessTitle: String,
    val grantedLabel: String,
    val enableAction: String,
    val onboardingReadyCta: String,
    val onboardingSkipLater: String,
    // Permissions Hub
    val permissionsTitle: String,
    val corePermissionsHeader: String,
    val micPermTitle: String,
    val a11yPermTitle: String,
    val wirelessSectionHeader: String,
    // OTA Update Popup, Release Notes & Accelerator
    val otaPopupTitlePrefix: String,
    val otaCurrentToLatest: String,
    val otaWhatsNew: String,
    val otaDefaultNotes: String,
    val otaLater: String,
    val otaUpdateNow: String,
    val otaInstallNow: String,
    val otaDownloadingBtn: String,
    val otaCheckUpdate: String,
    val otaChecking: String,
    val otaDownloadingPrefix: String,
    val otaReadyToInstall: String,
    val otaUpToDatePrefix: String,
    val otaAutoWifi: String,
    val otaStatusLabel: String,
    val otaBannerAvailable: String,
    val otaBannerDownloading: String,
    val otaBannerReady: String,
    val otaAcceleratedPrefix: String,
)

object SolI18n {
    fun stringsFor(language: SolLanguage): SolStrings = when (language) {
        SolLanguage.ZH_CN -> ZH_CN_STRINGS
        SolLanguage.ZH_TW -> ZH_TW_STRINGS
        SolLanguage.EN -> EN_STRINGS
        SolLanguage.JA -> JA_STRINGS
        SolLanguage.KO -> KO_STRINGS
        SolLanguage.ES -> ES_STRINGS
        SolLanguage.FR -> FR_STRINGS
        SolLanguage.DE -> DE_STRINGS
        SolLanguage.PT -> PT_STRINGS
        SolLanguage.RU -> RU_STRINGS
        SolLanguage.AR -> AR_STRINGS
        SolLanguage.HI -> HI_STRINGS
        SolLanguage.ID -> ID_STRINGS
        SolLanguage.VI -> VI_STRINGS
        SolLanguage.TH -> TH_STRINGS
        SolLanguage.TR -> TR_STRINGS
        SolLanguage.IT -> IT_STRINGS
        SolLanguage.NL -> NL_STRINGS
        SolLanguage.PL -> PL_STRINGS
        SolLanguage.MS -> MS_STRINGS
        SolLanguage.UK -> UK_STRINGS
        SolLanguage.SV -> SV_STRINGS
        SolLanguage.NB -> NB_STRINGS
        SolLanguage.DA -> DA_STRINGS
        SolLanguage.FI -> FI_STRINGS
        SolLanguage.CS -> CS_STRINGS
        SolLanguage.HU -> HU_STRINGS
        SolLanguage.RO -> RO_STRINGS
        SolLanguage.EL -> EL_STRINGS
        SolLanguage.HE -> HE_STRINGS
        SolLanguage.FA -> FA_STRINGS
        SolLanguage.UR -> UR_STRINGS
        SolLanguage.BN -> BN_STRINGS
        SolLanguage.TA -> TA_STRINGS
        SolLanguage.TL -> TL_STRINGS
        SolLanguage.SW -> SW_STRINGS
    }

    fun resolveForContext(context: Context, savedCode: String?): SolLanguage =
        SolLanguage.resolve(savedCode, context.resources?.configuration)

    fun llmLanguageDirective(language: SolLanguage): String = when (language) {
        SolLanguage.ZH_CN -> "用户界面语言为简体中文；请默认使用自然、简洁的简体中文回复（若用户用其他语言提问则顺应用户语言）。"
        SolLanguage.ZH_TW -> "使用者介面語言為繁體中文；請預設使用自然、簡潔的繁體中文回覆（若使用者以其他語言提問則順應其語言）。"
        else -> "The user's interface language is ${language.llmName} (${language.bcp47Tag}). Always reply, explain steps, and write final reports in natural ${language.llmName}, unless the user explicitly writes in another language."
    }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return ""
        return when {
            bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
            bytesPerSec >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
            else -> "$bytesPerSec B/s"
        }
    }
}

val LocalSolLanguage = staticCompositionLocalOf { SolLanguage.ZH_CN }
val LocalSolStrings = staticCompositionLocalOf { SolI18n.stringsFor(SolLanguage.ZH_CN) }

@Composable
fun ProvideSolI18n(
    savedLanguageCode: String,
    content: @Composable () -> Unit,
) {
    val configuration = LocalConfiguration.current
    val resolved = remember(savedLanguageCode, configuration) {
        SolLanguage.resolve(savedLanguageCode, configuration)
    }
    val strings = remember(resolved) { SolI18n.stringsFor(resolved) }
    val layoutDir = if (resolved.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(
        LocalSolLanguage provides resolved,
        LocalSolStrings provides strings,
        LocalLayoutDirection provides layoutDir,
    ) {
        content()
    }
}

private val ZH_CN_STRINGS = SolStrings(
    close = "关闭",
    cancel = "取消",
    save = "保存",
    confirm = "确认",
    delete = "删除",
    keep = "保留",
    copy = "复制",
    speak = "朗读",
    stop = "停止",
    copiedToast = "已复制到剪贴板",
    collapse = "收起",
    heroTagline = "你的  AI  行动伙伴",
    authorBadge = "作者：重阳 (Chongyang)",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · 微信/小红书 · 联系作者",
    contactCopiedToast = "已复制邮箱 chongyangzhang92@gmail.com（小红书 871348474）",
    inCallChip = "通话中",
    virtualScreenActiveChip = "虚拟屏运行中",
    taskRunningPill = "任务执行中 · 查看进度 ›",
    taskReadyPill = "任务报告已就绪 · 点击查看 ›",
    voicePromptIdle = "说出你的指令",
    inputPlaceholder = "输入文字指令或提问…",
    stopVoice = "停止语音",
    switchToText = "改用文字",
    bargeIn = "轻点打断",
    liveTranscribing = "实时语音转写",
    solSpeaking = "Sol 正在朗读",
    solThinking = "Sol 正在思考…",
    chatReply = "对话回复",
    youBadge = "你",
    quickStarters = listOf("查一下电量", "打开淘宝", "翻译当前屏幕", "今天天气怎么样"),
    voiceErrorTitle = "语音暂时没有响应",
    voiceNeedApiTitle = "还差一步：配置模型 API",
    configureApiBtn = "去配置 API",
    retryBtn = "重试",
    newChat = "新对话",
    tabHome = "首页 · 语音交互",
    tabHomeSub = "自然说话，驱动手机行动",
    tabTasks = "任务执行",
    tabTasksSub = "步骤、进度与时间线",
    tabTasksLive = "任务进行中 · 查看进度",
    tabCall = "AI 通话",
    tabCallSub = "代你拨打、沟通与确认",
    tabCallLive = "通话进行中",
    tabSettings = "设置",
    tabSettingsSub = "语言、模型配置与权限",
    floatingCapsule = "悬浮胶囊",
    floatingCapsuleSub = "在其他应用中随时呼出 Sol",
    floatingCapsuleNeedA11y = "需先开启辅助操控权限",
    keepScreenOn = "任务常亮屏",
    keepScreenOnSub = "执行任务时保持屏幕亮起",
    touchGuard = "防误触保护",
    touchGuardSub = "AI 操控主屏时防误触，长按解锁",
    recentTasks = "最近任务",
    deleteTaskTitle = "删除这条任务记录？",
    deleteTaskSub = "删除后无法恢复",
    tasksTitle = "任务执行",
    noTasksTitle = "暂无执行中的任务",
    noTasksDesc = "通过语音或文字说出你的目标，Sol Next 将自动规划步骤、操控手机并在此实时展示每步进度。",
    goSpeakBtn = "去说出指令",
    statusRunning = "执行中",
    statusStopped = "已停止",
    statusPending = "待处理",
    statusPartial = "阶段性",
    statusDone = "已完成",
    execProgress = "执行进度",
    taskReport = "任务报告",
    taskStoppedTitle = "任务已停止",
    taskErrorTitle = "执行异常报告",
    copyReport = "复制报告",
    speakReport = "语音朗读",
    pinShortcut = "存为常用",
    pinnedShortcut = "已存常用",
    resumeTask = "继续执行",
    rerunTask = "重新执行",
    stopCurrentTask = "停止当前任务",
    backHome = "返回首页",
    callTitle = "AI 通话",
    callHistorySettings = "记录/设置",
    callHeadlineIdle = "AI 通话待命",
    callHeadlineAiActive = "AI 正在通话",
    callHeadlineRinging = "来电响铃 · 等待 AI 代接",
    callHeadlineDialing = "AI 正在拨号",
    callHeadlineActive = "通话进行中",
    callSubtitleIdle = "由 AI 代你拨打电话、沟通、确认与安排",
    callBubbleIdle = "AI：点击下方电话按钮发起 AI 高清代打，或点右上角配置来电自动代接、音色与反诈守护。",
    callAttachAi = "让 AI 接管通话",
    callAnswerAi = "AI 接听",
    callDecline = "拒接",
    callHangupNow = "立即挂断",
    settingsTitle = "设置",
    sectionModel = "模型配置",
    providerLabel = "模型提供方",
    apiLabel = "API",
    modelLabel = "模型",
    providerFreeDeepSeek = "¥5.00 公益体验额度（原生加密）",
    providerBuiltIn = "内置云端（原生加密就绪）",
    apiFreeBuiltIn = "可选 ¥5.00 公益额度 · 可换 BYOK",
    apiBuiltIn = "已加密内置 · 可替换 BYOK",
    apiNotConfigured = "未配置（点此填写）",
    sectionLanguage = "语言 / Language",
    languageRowLabel = "应用语言",
    languageAutoLabel = "跟随手机语言（自动）",
    languageAutoSub = "仅根据手机系统语言自动切换，不依赖地区",
    languagePickerTitle = "选择语言 · Language",
    languagePickerSub = "自动跟随手机系统语言，也可手动固定为任意国家语言",
    sectionProtection = "执行保护与敏感操作授权",
    keepScreenOnLabel = "任务执行常亮屏",
    keepScreenOnDesc = "执行任务期间保持屏幕常亮，完成后自动恢复",
    touchGuardLabel = "防误触保护层",
    touchGuardDesc = "AI 操控主屏时拦截误触，长按底部条或点停止即可接管",
    allowPaymentLabel = "允许付款与交易操作",
    allowPaymentDesc = "关闭时，付款、转账、下单前必先弹窗询问确认",
    allowWechatLabel = "允许直接操作微信",
    allowWechatDesc = "关闭时，打开或操作微信前必先询问用户确认",
    allowSensitiveLabel = "允许支付宝 / 银行 / 删除等敏感操作",
    allowSensitiveDesc = "关闭时，涉及财务应用、删除或卸载前先询问确认",
    sectionPrivacy = "隐私与安全",
    localStorageLabel = "本地记录 (仅设备存储)",
    shareUsageLabel = "发送使用数据 (改进体验)",
    personalMemoryLabel = "个人 AI 记忆",
    encryptedOnDevice = "端侧加密",
    permissionsLabel = "权限管理",
    sectionOther = "其他",
    aboutSolNext = "关于 Sol Next",
    newVersionBadgePrefix = "有新版 v",
    quickHubTitle = "快捷中心",
    quickHubSub = "一触即达，也可以直接说出来",
    screenTranslate = "读屏翻译 · 总结",
    screenTranslateSub = "外文双语译文与要点卡",
    scheduledTasks = "定时任务",
    scheduledTasksSub = "按时自动执行任务",
    gameHub = "游戏直通舱",
    trySaying = "试试这样说",
    welcomeTitle = "欢迎使用 Sol Next",
    onboardingSubtitle = "一次配齐满血版权限：通知、电话、无障碍、悬浮保活与无线调试",
    stepMicTitle = "核心语音、通知与 AI 电话权限",
    stepA11yTitle = "开启辅助操控",
    stepKeepAliveTitle = "开启悬浮胶囊与后台保活",
    stepWirelessTitle = "开启无线调试（Shell 助手）",
    grantedLabel = "已开启",
    enableAction = "去开启",
    onboardingReadyCta = "满血版已就绪 · 进入 Sol Next",
    onboardingSkipLater = "暂不开启其余满血权限，先进入首页 ›",
    permissionsTitle = "权限管理",
    corePermissionsHeader = "核心权限（只需 2 项）",
    micPermTitle = "麦克风",
    a11yPermTitle = "辅助操控（无障碍）",
    wirelessSectionHeader = "无线调试 Shell 助手（后台虚拟屏 & AI 高清通话）",
    otaPopupTitlePrefix = "发现新版本 v",
    otaCurrentToLatest = "当前 v%s → 新版本 v%s",
    otaWhatsNew = "版本更新说明",
    otaDefaultNotes = "• 性能优化与体验升级\n• 稳定性修复与安全加固",
    otaLater = "稍后更新",
    otaUpdateNow = "立即更新",
    otaInstallNow = "立即安装",
    otaDownloadingBtn = "高速下载中…",
    otaCheckUpdate = "检查更新",
    otaChecking = "正在检查新版本…",
    otaDownloadingPrefix = "正在高速下载 v",
    otaReadyToInstall = "已校验就绪 · 点击立即安装",
    otaUpToDatePrefix = "当前已是最新版本",
    otaAutoWifi = "Wi-Fi 下自动预下载更新",
    otaStatusLabel = "更新状态",
    otaBannerAvailable = "发现新版本 v%s · 点击查看更新说明",
    otaBannerDownloading = "高速下载 v%s · %d%%",
    otaBannerReady = "新版本 v%s 已就绪 · 点击安装",
    otaAcceleratedPrefix = "极速多线程加速",
)

private val ZH_TW_STRINGS = ZH_CN_STRINGS.copy(
    close = "關閉",
    cancel = "取消",
    save = "儲存",
    confirm = "確認",
    delete = "刪除",
    keep = "保留",
    copy = "複製",
    speak = "朗讀",
    stop = "停止",
    copiedToast = "已複製到剪貼簿",
    collapse = "收合",
    heroTagline = "你的  AI  行動夥伴",
    authorBadge = "作者：重陽 (Chongyang)",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · 微信/小紅書 · 聯絡作者",
    contactCopiedToast = "已複製郵箱 chongyangzhang92@gmail.com（小紅書 871348474）",
    inCallChip = "通話中",
    virtualScreenActiveChip = "虛擬螢幕執行中",
    taskRunningPill = "任務執行中 · 查看進度 ›",
    taskReadyPill = "任務報告已就緒 · 點擊查看 ›",
    voicePromptIdle = "說出你的指令",
    inputPlaceholder = "輸入文字指令或提問…",
    stopVoice = "停止語音",
    switchToText = "改用文字",
    bargeIn = "輕點打斷",
    liveTranscribing = "即時語音轉寫",
    solSpeaking = "Sol 正在朗讀",
    solThinking = "Sol 正在思考…",
    chatReply = "對話回覆",
    quickStarters = listOf("查一下電量", "開啟設定", "翻譯目前螢幕", "今天天氣如何"),
    voiceErrorTitle = "語音暫時沒有回應",
    voiceNeedApiTitle = "還差一步：設定模型 API",
    configureApiBtn = "前往設定 API",
    retryBtn = "重試",
    newChat = "新對話",
    tabHome = "首頁 · 語音互動",
    tabHomeSub = "自然說話，驅動手機行動",
    tabTasks = "任務執行",
    tabTasksSub = "步驟、進度與時間軸",
    tabTasksLive = "任務進行中 · 查看進度",
    tabCall = "AI 通話",
    tabCallSub = "代你撥打、溝通與確認",
    tabSettings = "設定",
    tabSettingsSub = "語言、模型設定與權限",
    floatingCapsule = "懸浮膠囊",
    floatingCapsuleSub = "在其他應用程式中隨時呼出 Sol",
    floatingCapsuleNeedA11y = "需先開啟輔助操控權限",
    keepScreenOn = "任務常亮螢幕",
    keepScreenOnSub = "執行任務時保持螢幕常亮",
    touchGuard = "防誤觸保護",
    touchGuardSub = "AI 操控主螢幕時防誤觸，長按解鎖",
    recentTasks = "最近任務",
    deleteTaskTitle = "刪除這條任務紀錄？",
    deleteTaskSub = "刪除後無法復原",
    tasksTitle = "任務執行",
    noTasksTitle = "暫無執行中的任務",
    noTasksDesc = "透過語音或文字說出你的目標，Sol Next 將自動規劃步驟、操控手機並即時顯示進度。",
    goSpeakBtn = "去說出指令",
    execProgress = "執行進度",
    taskReport = "任務報告",
    copyReport = "複製報告",
    speakReport = "語音朗讀",
    pinShortcut = "存為常用",
    pinnedShortcut = "已存常用",
    resumeTask = "繼續執行",
    rerunTask = "重新執行",
    stopCurrentTask = "停止目前任務",
    backHome = "返回首頁",
    callTitle = "AI 通話",
    callHistorySettings = "紀錄/設定",
    callHeadlineIdle = "AI 通話待命",
    callHeadlineAiActive = "AI 正在通話",
    callHeadlineRinging = "來電響鈴 · 等待 AI 代接",
    callHeadlineDialing = "AI 正在撥號",
    callSubtitleIdle = "由 AI 代你撥打電話、溝通、確認與安排",
    callBubbleIdle = "AI：點擊下方按鈕發起 AI 高清代打，或點右上角設定來電自動代接與反詐守護。",
    callAttachAi = "讓 AI 接管通話",
    callAnswerAi = "AI 接聽",
    callDecline = "拒接",
    callHangupNow = "立即掛斷",
    settingsTitle = "設定",
    sectionModel = "模型設定",
    providerLabel = "模型提供方",
    modelLabel = "模型",
    providerFreeDeepSeek = "¥5.00 公益體驗額度（原生加密）",
    providerBuiltIn = "內建雲端（原生加密就緒）",
    apiFreeBuiltIn = "可選 ¥5.00 公益額度 · 可換 BYOK",
    apiBuiltIn = "已加密內建 · 可替換 BYOK",
    apiNotConfigured = "未設定（點此填寫）",
    sectionLanguage = "語言 / Language",
    languageRowLabel = "應用程式語言",
    languageAutoLabel = "跟隨手機語言（自動）",
    languageAutoSub = "僅依手機系統語言自動切換，不依賴地區",
    languagePickerTitle = "選擇語言 · Language",
    languagePickerSub = "自動跟隨手機系統語言，亦可手動固定為任意國家語言",
    sectionProtection = "執行保護與敏感操作授權",
    keepScreenOnLabel = "任務執行常亮螢幕",
    keepScreenOnDesc = "執行任務期間保持螢幕常亮，完成後自動恢復",
    touchGuardLabel = "防誤觸保護層",
    touchGuardDesc = "AI 操控主螢幕時攔截誤觸，長按底部條即可接管",
    allowPaymentLabel = "允許付款與交易操作",
    allowPaymentDesc = "關閉時，付款、轉帳、下單前必先彈窗確認",
    allowWechatLabel = "允許直接操作微信",
    allowWechatDesc = "關閉時，開啟或操作微信前必先詢問確認",
    allowSensitiveLabel = "允許支付寶 / 銀行 / 刪除等敏感操作",
    allowSensitiveDesc = "關閉時，涉及財務應用、刪除或解除安裝前先確認",
    sectionPrivacy = "隱私與安全",
    localStorageLabel = "本機紀錄 (僅裝置儲存)",
    shareUsageLabel = "傳送使用資料 (改進體驗)",
    personalMemoryLabel = "個人 AI 記憶",
    encryptedOnDevice = "端側加密",
    permissionsLabel = "權限管理",
    sectionOther = "其他",
    aboutSolNext = "關於 Sol Next",
    newVersionBadgePrefix = "有新版 v",
    quickHubTitle = "快捷中心",
    quickHubSub = "一觸即達，也可以直接說出來",
    screenTranslate = "讀屏翻譯 · 摘要",
    screenTranslateSub = "外文雙語譯文與重點卡",
    scheduledTasks = "定時任務",
    scheduledTasksSub = "按時自動執行任務",
    gameHub = "遊戲直通艙",
    trySaying = "試試這樣說",
    welcomeTitle = "歡迎使用 Sol Next",
    onboardingSubtitle = "一次配齊完整權限：通知、電話、無障礙、懸浮保活與無線偵錯",
    stepMicTitle = "核心語音、通知與 AI 電話權限",
    stepA11yTitle = "開啟輔助操控",
    stepKeepAliveTitle = "開啟懸浮膠囊與背景保活",
    stepWirelessTitle = "開啟無線偵錯（Shell 助手）",
    grantedLabel = "已開啟",
    enableAction = "去開啟",
    onboardingReadyCta = "已就緒 · 進入 Sol Next",
    onboardingSkipLater = "暫不開啟其餘權限，先進入首頁 ›",
    permissionsTitle = "權限管理",
    corePermissionsHeader = "核心權限（只需 2 項）",
    micPermTitle = "麥克風",
    a11yPermTitle = "輔助操控（無障礙）",
    wirelessSectionHeader = "無線偵錯 Shell 助手（背景虛擬螢幕 & AI 高清通話）",
    otaPopupTitlePrefix = "發現新版本 v",
    otaCurrentToLatest = "目前 v%s → 新版本 v%s",
    otaWhatsNew = "版本更新說明",
    otaDefaultNotes = "• 效能最佳化與體驗升級\n• 穩定性修復與安全加固",
    otaLater = "稍後更新",
    otaUpdateNow = "立即更新",
    otaInstallNow = "立即安裝",
    otaDownloadingBtn = "高速下載中…",
    otaCheckUpdate = "檢查更新",
    otaChecking = "正在檢查新版本…",
    otaDownloadingPrefix = "正在高速下載 v",
    otaReadyToInstall = "已校驗就緒 · 點擊立即安裝",
    otaUpToDatePrefix = "目前已是最新版本",
    otaAutoWifi = "Wi-Fi 下自動預下載更新",
    otaStatusLabel = "更新狀態",
    otaBannerAvailable = "發現新版本 v%s · 點擊查看更新說明",
    otaBannerDownloading = "高速下載 v%s · %d%%",
    otaBannerReady = "新版本 v%s 已就緒 · 點擊安裝",
    otaAcceleratedPrefix = "極速多執行緒加速",
)

private val EN_STRINGS = SolStrings(
    close = "Close",
    cancel = "Cancel",
    save = "Save",
    confirm = "Confirm",
    delete = "Delete",
    keep = "Keep",
    copy = "Copy",
    speak = "Speak",
    stop = "Stop",
    copiedToast = "Copied to clipboard",
    collapse = "Hide",
    heroTagline = "Your AI Action Partner",
    authorBadge = "Creator: Chongyang · Sol Next",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · Tap to Contact",
    contactCopiedToast = "Copied email: chongyangzhang92@gmail.com",
    inCallChip = "In Call",
    virtualScreenActiveChip = "Virtual Screen",
    taskRunningPill = "Task Running · View Progress ›",
    taskReadyPill = "Task Report Ready · View ›",
    voicePromptIdle = "Speak your command",
    inputPlaceholder = "Type a command or ask anything…",
    stopVoice = "Stop Voice",
    switchToText = "Use Text",
    bargeIn = "Tap to Interrupt",
    liveTranscribing = "Live Transcription",
    solSpeaking = "Sol is Speaking",
    solThinking = "Sol is Thinking…",
    chatReply = "Reply",
    youBadge = "You",
    quickStarters = listOf("Check battery", "Open Settings", "Translate screen", "Weather today"),
    voiceErrorTitle = "Voice temporarily unavailable",
    voiceNeedApiTitle = "One step left: Configure Model API",
    configureApiBtn = "Set API",
    retryBtn = "Retry",
    newChat = "New Chat",
    tabHome = "Home · Voice & Chat",
    tabHomeSub = "Speak naturally to drive your phone",
    tabTasks = "Tasks",
    tabTasksSub = "Live steps, progress & timeline",
    tabTasksLive = "Running · View Progress",
    tabCall = "AI Call",
    tabCallSub = "Place, screen & confirm calls for you",
    tabCallLive = "Call Active",
    tabSettings = "Settings",
    tabSettingsSub = "Language, models & permissions",
    floatingCapsule = "Floating Capsule",
    floatingCapsuleSub = "Summon Sol over any app",
    floatingCapsuleNeedA11y = "Requires Accessibility permission",
    keepScreenOn = "Keep Screen On",
    keepScreenOnSub = "Stay awake while running tasks",
    touchGuard = "Touch Guard",
    touchGuardSub = "Block accidental taps while AI acts",
    recentTasks = "Recent Tasks",
    deleteTaskTitle = "Delete this task history?",
    deleteTaskSub = "This cannot be undone",
    tasksTitle = "Task Execution",
    noTasksTitle = "No Active Tasks",
    noTasksDesc = "Speak or type a goal and Sol Next will plan steps, operate your phone, and show live progress here.",
    goSpeakBtn = "Give a Command",
    statusRunning = "Running",
    statusStopped = "Stopped",
    statusPending = "Attention",
    statusPartial = "Partial",
    statusDone = "Completed",
    execProgress = "Progress",
    taskReport = "Task Report",
    taskStoppedTitle = "Task Stopped",
    taskErrorTitle = "Execution Notice",
    copyReport = "Copy Report",
    speakReport = "Read Aloud",
    pinShortcut = "Pin Shortcut",
    pinnedShortcut = "Pinned",
    resumeTask = "Resume",
    rerunTask = "Run Again",
    stopCurrentTask = "Stop Current Task",
    backHome = "Back to Home",
    callTitle = "AI Call",
    callHistorySettings = "History / Setup",
    callHeadlineIdle = "AI Call Ready",
    callHeadlineAiActive = "AI On Call",
    callHeadlineRinging = "Incoming Call · AI Ready",
    callHeadlineDialing = "AI Dialing…",
    callHeadlineActive = "Call Active",
    callSubtitleIdle = "Let AI dial, negotiate, confirm & schedule calls",
    callBubbleIdle = "AI: Tap below to place an AI HD call, or open History/Setup for auto-answer & scam shield.",
    callAttachAi = "Let AI Take Over",
    callAnswerAi = "AI Answer",
    callDecline = "Decline",
    callHangupNow = "Hang Up Now",
    settingsTitle = "Settings",
    sectionModel = "Model Configuration",
    providerLabel = "Provider",
    apiLabel = "API",
    modelLabel = "Model",
    providerFreeDeepSeek = "¥5.00 Public-Welfare Quota (Encrypted)",
    providerBuiltIn = "Built-in Cloud (Encrypted)",
    apiFreeBuiltIn = "Optional ¥5.00 Welfare Quota · BYOK Ready",
    apiBuiltIn = "Encrypted Built-in · BYOK Ready",
    apiNotConfigured = "Not set (Tap to configure)",
    sectionLanguage = "Language",
    languageRowLabel = "App Language",
    languageAutoLabel = "Follow Phone Language (Auto)",
    languageAutoSub = "Follows your phone's system language only (ignores region)",
    languagePickerTitle = "Choose Language",
    languagePickerSub = "Automatically matches phone language, or pick any language below",
    sectionProtection = "Safety & Sensitive Actions",
    keepScreenOnLabel = "Keep Screen On During Tasks",
    keepScreenOnDesc = "Keeps screen awake while AI executes tasks",
    touchGuardLabel = "Anti-Mistouch Guard",
    touchGuardDesc = "Prevents accidental touches during automation; long-press to take over",
    allowPaymentLabel = "Allow Payments & Transactions",
    allowPaymentDesc = "When OFF, always asks before paying, transferring, or ordering",
    allowWechatLabel = "Allow Direct WeChat Actions",
    allowWechatDesc = "When OFF, asks confirmation before opening or using WeChat",
    allowSensitiveLabel = "Allow Banking / Finance / Delete Ops",
    allowSensitiveDesc = "When OFF, asks confirmation before finance, delete, or uninstall actions",
    sectionPrivacy = "Privacy & Security",
    localStorageLabel = "Local History (On-Device Only)",
    shareUsageLabel = "Share Usage Diagnostics",
    personalMemoryLabel = "Personal AI Memory",
    encryptedOnDevice = "Encrypted",
    permissionsLabel = "Permissions",
    sectionOther = "About & Updates",
    aboutSolNext = "About Sol Next",
    newVersionBadgePrefix = "New v",
    quickHubTitle = "Quick Hub",
    quickHubSub = "One tap away, or just say it aloud",
    screenTranslate = "Screen Translate & Summary",
    screenTranslateSub = "Instant bilingual translation & notes",
    scheduledTasks = "Scheduled Routines",
    scheduledTasksSub = "Run tasks automatically on time",
    gameHub = "Game Live Hub",
    trySaying = "Try Saying",
    welcomeTitle = "Welcome to Sol Next",
    onboardingSubtitle = "Enable core permissions once for voice, screen automation, virtual display & AI calls",
    stepMicTitle = "Voice, Notifications & Call Permissions",
    stepA11yTitle = "Enable Accessibility Control",
    stepKeepAliveTitle = "Floating Capsule & Keep-Alive",
    stepWirelessTitle = "Wireless Debugging (Shell Helper)",
    grantedLabel = "Enabled",
    enableAction = "Enable",
    onboardingReadyCta = "All Set · Enter Sol Next",
    onboardingSkipLater = "Skip remaining steps for now ›",
    permissionsTitle = "Permissions",
    corePermissionsHeader = "Core Permissions (2 Required)",
    micPermTitle = "Microphone",
    a11yPermTitle = "Accessibility Control",
    wirelessSectionHeader = "Wireless Debugging Shell Helper (Virtual Screen & AI Calls)",
    otaPopupTitlePrefix = "New Version v",
    otaCurrentToLatest = "Current v%s → New v%s",
    otaWhatsNew = "What's New",
    otaDefaultNotes = "• Performance improvements & refinements\n• Stability and security enhancements",
    otaLater = "Later",
    otaUpdateNow = "Update Now",
    otaInstallNow = "Install Now",
    otaDownloadingBtn = "Downloading…",
    otaCheckUpdate = "Check Updates",
    otaChecking = "Checking for updates…",
    otaDownloadingPrefix = "Fast Downloading v",
    otaReadyToInstall = "Verified & Ready · Tap to Install",
    otaUpToDatePrefix = "You're up to date",
    otaAutoWifi = "Auto pre-download over Wi-Fi",
    otaStatusLabel = "Update Status",
    otaBannerAvailable = "Update v%s available · View What's New",
    otaBannerDownloading = "Downloading v%s · %d%%",
    otaBannerReady = "v%s ready · Tap to install",
    otaAcceleratedPrefix = "Multi-Stream Boost",
)

private val JA_STRINGS = EN_STRINGS.copy(
    close = "閉じる", cancel = "キャンセル", save = "保存", confirm = "確認", delete = "削除", keep = "残す",
    copy = "コピー", speak = "読み上げ", stop = "停止", copiedToast = "クリップボードにコピーしました", collapse = "閉じる",
    heroTagline = "あなたの AI アクションパートナー",
    authorBadge = "作者：Chongyang (重陽)",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · お問い合わせ",
    inCallChip = "通話中", virtualScreenActiveChip = "仮想画面稼働中",
    taskRunningPill = "タスク実行中 · 進捗を見る ›", taskReadyPill = "タスク完了 · レポートを見る ›",
    voicePromptIdle = "話しかけて指示してください", inputPlaceholder = "コマンドや質問を入力…",
    stopVoice = "音声停止", switchToText = "テキスト入力", bargeIn = "タップで割り込み",
    liveTranscribing = "リアルタイム文字起こし", solSpeaking = "Sol が話しています", solThinking = "Sol が思考中…",
    chatReply = "返信", youBadge = "あなた",
    quickStarters = listOf("バッテリー残量を確認", "設定を開く", "画面を翻訳", "今日の天気"),
    newChat = "新しいチャット", tabHome = "ホーム · 音声操作", tabHomeSub = "自然な言葉でスマホを操作",
    tabTasks = "タスク実行", tabTasksSub = "手順・進捗・タイムライン", tabTasksLive = "実行中 · 進捗を見る",
    tabCall = "AI 通話", tabCallSub = "電話の発信・応対をAIが代行", tabCallLive = "通話中",
    tabSettings = "設定", tabSettingsSub = "言語・モデル設定・権限",
    floatingCapsule = "フローティングカプセル", keepScreenOn = "実行中は画面オン", touchGuard = "誤タッチ防止",
    recentTasks = "最近のタスク", tasksTitle = "タスク実行", noTasksTitle = "実行中のタスクはありません",
    goSpeakBtn = "話しかけて開始", statusRunning = "実行中", statusStopped = "停止", statusDone = "完了",
    execProgress = "進捗状況", taskReport = "タスクレポート", copyReport = "レポートをコピー", speakReport = "読み上げ",
    callTitle = "AI 通話", callHistorySettings = "履歴 / 設定", callHeadlineIdle = "AI 通話待機中",
    callHeadlineAiActive = "AI が通話中", callAttachAi = "AI に任せる", callAnswerAi = "AI 応答", callDecline = "拒否", callHangupNow = "すぐ切る",
    settingsTitle = "設定", sectionModel = "モデル設定", providerLabel = "プロバイダー", modelLabel = "モデル",
    sectionLanguage = "言語 / Language", languageRowLabel = "アプリ言語", languageAutoLabel = "スマホの言語に合わせる（自動）",
    languageAutoSub = "地域ではなく端末のシステム言語のみに連動します", languagePickerTitle = "言語を選択",
    languagePickerSub = "端末の言語に自動追従、または手動で固定できます",
    sectionProtection = "安全保護と重要操作の確認", sectionPrivacy = "プライバシーとセキュリティ",
    personalMemoryLabel = "パーソナル AI メモリ", permissionsLabel = "権限管理", sectionOther = "その他",
    aboutSolNext = "Sol Next について", newVersionBadgePrefix = "新版 v",
    quickHubTitle = "クイックハブ", screenTranslate = "画面翻訳 · 要約", scheduledTasks = "スケジュール実行",
    welcomeTitle = "Sol Next へようこそ", permissionsTitle = "権限管理",
    otaPopupTitlePrefix = "新バージョン v", otaCurrentToLatest = "現在 v%s → 最新 v%s",
    otaWhatsNew = "更新内容", otaLater = "後で", otaUpdateNow = "今すぐ更新", otaInstallNow = "今すぐインストール",
    otaDownloadingBtn = "高速ダウンロード中…", otaCheckUpdate = "アップデートを確認", otaChecking = "更新を確認中…",
    otaDownloadingPrefix = "高速ダウンロード中 v", otaReadyToInstall = "検証済み · タップしてインストール",
    otaUpToDatePrefix = "最新バージョンです", otaAutoWifi = "Wi-Fi 接続時に自動ダウンロード",
    otaStatusLabel = "更新状態", otaBannerAvailable = "新バージョン v%s があります · 詳細を見る",
    otaBannerDownloading = "ダウンロード中 v%s · %d%%", otaBannerReady = "v%s 準備完了 · タップしてインストール",
    otaAcceleratedPrefix = "マルチストリーム高速化",
)

private val KO_STRINGS = EN_STRINGS.copy(
    close = "닫기", cancel = "취소", save = "저장", confirm = "확인", delete = "삭제", keep = "유지",
    copy = "복사", speak = "읽기", stop = "중지", copiedToast = "클립보드에 복사되었습니다", collapse = "접기",
    heroTagline = "당신의 AI 액션 파트너",
    authorBadge = "제작: Chongyang (重阳)",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · 문의하기",
    inCallChip = "통화 중", virtualScreenActiveChip = "가상 화면 실행 중",
    taskRunningPill = "작업 실행 중 · 진행 보기 ›", taskReadyPill = "작업 보고서 준비됨 · 보기 ›",
    voicePromptIdle = "명령을 말씀해 주세요", inputPlaceholder = "명령이나 질문을 입력하세요…",
    stopVoice = "음성 중지", switchToText = "텍스트 입력", bargeIn = "탭하여 끼어들기",
    liveTranscribing = "실시간 음성 인식", solSpeaking = "Sol이 말하는 중", solThinking = "Sol이 생각 중…",
    chatReply = "답변", youBadge = "나",
    quickStarters = listOf("배터리 확인", "설정 열기", "화면 번역", "오늘 날씨"),
    newChat = "새 대화", tabHome = "홈 · 음성 대화", tabHomeSub = "자연스럽게 말해 스마트폰 제어",
    tabTasks = "작업 실행", tabTasksSub = "단계, 진행률 및 타임라인", tabTasksLive = "실행 중 · 진행 보기",
    tabCall = "AI 통화", tabCallSub = "AI가 대신 전화 걸고 응대", tabCallLive = "통화 중",
    tabSettings = "설정", tabSettingsSub = "언어, 모델 설정 및 권한",
    floatingCapsule = "플로팅 캡슐", keepScreenOn = "작업 중 화면 켜짐 유지", touchGuard = "오터치 방지",
    recentTasks = "최근 작업", tasksTitle = "작업 실행", noTasksTitle = "실행 중인 작업 없음",
    goSpeakBtn = "명령 말하기", statusRunning = "실행 중", statusStopped = "중지됨", statusDone = "완료",
    execProgress = "진행률", taskReport = "작업 보고서", copyReport = "보고서 복사", speakReport = "음성 읽기",
    callTitle = "AI 통화", callHistorySettings = "기록 / 설정", callHeadlineIdle = "AI 통화 대기 중",
    callHeadlineAiActive = "AI 통화 중", callAttachAi = "AI에게 맡기기", callAnswerAi = "AI 응답", callDecline = "거절", callHangupNow = "즉시 끊기",
    settingsTitle = "설정", sectionModel = "모델 설정", providerLabel = "모델 제공자", modelLabel = "모델",
    sectionLanguage = "언어 / Language", languageRowLabel = "앱 언어", languageAutoLabel = "휴대폰 언어 따르기 (자동)",
    languageAutoSub = "지역이 아닌 휴대폰 시스템 언어에 따라 자동 전환됩니다", languagePickerTitle = "언어 선택",
    languagePickerSub = "휴대폰 언어에 자동 연동되거나 원하는 언어를 고정할 수 있습니다",
    sectionProtection = "안전 보호 및 민감 작업 승인", sectionPrivacy = "개인정보 및 보안",
    personalMemoryLabel = "개인 AI 메모리", permissionsLabel = "권한 관리", sectionOther = "기타",
    aboutSolNext = "Sol Next 정보", newVersionBadgePrefix = "새 버전 v",
    quickHubTitle = "빠른 허브", screenTranslate = "화면 번역 · 요약", scheduledTasks = "예약 작업",
    welcomeTitle = "Sol Next에 오신 것을 환영합니다", permissionsTitle = "권한 관리",
    otaPopupTitlePrefix = "새 버전 v", otaCurrentToLatest = "현재 v%s → 새 버전 v%s",
    otaWhatsNew = "업데이트 내용", otaLater = "나중에", otaUpdateNow = "지금 업데이트", otaInstallNow = "지금 설치",
    otaDownloadingBtn = "고속 다운로드 중…", otaCheckUpdate = "업데이트 확인", otaChecking = "업데이트 확인 중…",
    otaDownloadingPrefix = "고속 다운로드 중 v", otaReadyToInstall = "검증 완료 · 탭하여 설치",
    otaUpToDatePrefix = "최신 버전입니다", otaAutoWifi = "Wi-Fi에서 자동 사전 다운로드",
    otaStatusLabel = "업데이트 상태", otaBannerAvailable = "새 버전 v%s 출시 · 업데이트 내용 보기",
    otaBannerDownloading = "다운로드 중 v%s · %d%%", otaBannerReady = "v%s 준비 완료 · 탭하여 설치",
    otaAcceleratedPrefix = "멀티 스트림 가속",
)

private val ES_STRINGS = EN_STRINGS.copy(
    close = "Cerrar", cancel = "Cancelar", save = "Guardar", confirm = "Confirmar", delete = "Eliminar", keep = "Conservar",
    copy = "Copiar", speak = "Leer", stop = "Detener", copiedToast = "Copiado al portapapeles", collapse = "Ocultar",
    heroTagline = "Tu Socio de Acción con IA",
    authorBadge = "Autor: Chongyang · Sol Next",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · Contactar",
    inCallChip = "En llamada", virtualScreenActiveChip = "Pantalla virtual",
    taskRunningPill = "Tarea en curso · Ver progreso ›", taskReadyPill = "Informe listo · Ver ›",
    voicePromptIdle = "Di tu comando", inputPlaceholder = "Escribe un comando o pregunta…",
    stopVoice = "Parar voz", switchToText = "Usar texto", bargeIn = "Tocar para interrumpir",
    liveTranscribing = "Transcripción en vivo", solSpeaking = "Sol está hablando", solThinking = "Sol está pensando…",
    chatReply = "Respuesta", youBadge = "Tú",
    quickStarters = listOf("Ver batería", "Abrir Ajustes", "Traducir pantalla", "Clima de hoy"),
    newChat = "Nuevo chat", tabHome = "Inicio · Voz y Chat", tabHomeSub = "Habla natural para controlar tu teléfono",
    tabTasks = "Tareas", tabTasksSub = "Pasos, progreso y línea de tiempo", tabTasksLive = "En curso · Ver progreso",
    tabCall = "Llamada IA", tabCallSub = "Llama, negocia y confirma por ti", tabCallLive = "Llamada activa",
    tabSettings = "Ajustes", tabSettingsSub = "Idioma, modelos y permisos",
    floatingCapsule = "Cápsula flotante", keepScreenOn = "Mantener pantalla encendida", touchGuard = "Protección táctil",
    recentTasks = "Tareas recientes", tasksTitle = "Ejecución de tareas", noTasksTitle = "Sin tareas activas",
    goSpeakBtn = "Dar un comando", statusRunning = "Ejecutando", statusStopped = "Detenido", statusDone = "Completado",
    execProgress = "Progreso", taskReport = "Informe de tarea", copyReport = "Copiar informe", speakReport = "Leer en voz alta",
    callTitle = "Llamada IA", callHistorySettings = "Historial / Ajustes", callHeadlineIdle = "Llamada IA lista",
    callHeadlineAiActive = "IA en llamada", callAttachAi = "Ceder a la IA", callAnswerAi = "Contestar IA", callDecline = "Rechazar", callHangupNow = "Colgar ya",
    settingsTitle = "Ajustes", sectionModel = "Configuración de modelo", providerLabel = "Proveedor", modelLabel = "Modelo",
    sectionLanguage = "Idioma / Language", languageRowLabel = "Idioma de la app", languageAutoLabel = "Idioma del teléfono (Auto)",
    languageAutoSub = "Solo sigue el idioma del sistema del teléfono, no la región", languagePickerTitle = "Elegir idioma",
    languagePickerSub = "Se adapta al idioma del teléfono o elige uno manualmente",
    sectionProtection = "Seguridad y acciones sensibles", sectionPrivacy = "Privacidad y seguridad",
    personalMemoryLabel = "Memoria IA personal", permissionsLabel = "Permisos", sectionOther = "Acerca de y actualizaciones",
    aboutSolNext = "Acerca de Sol Next", newVersionBadgePrefix = "Nueva v",
    quickHubTitle = "Centro rápido", screenTranslate = "Traducir pantalla", scheduledTasks = "Tareas programadas",
    welcomeTitle = "Bienvenido a Sol Next", permissionsTitle = "Permisos",
    otaPopupTitlePrefix = "Nueva versión v", otaCurrentToLatest = "Actual v%s → Nueva v%s",
    otaWhatsNew = "Novedades de la versión", otaLater = "Más tarde", otaUpdateNow = "Actualizar ahora", otaInstallNow = "Instalar ahora",
    otaDownloadingBtn = "Descargando…", otaCheckUpdate = "Buscar actualizaciones", otaChecking = "Buscando actualizaciones…",
    otaDownloadingPrefix = "Descarga rápida v", otaReadyToInstall = "Verificado · Toca para instalar",
    otaUpToDatePrefix = "Estás actualizado", otaAutoWifi = "Pre-descarga automática por Wi-Fi",
    otaStatusLabel = "Estado de actualización", otaBannerAvailable = "Nueva v%s disponible · Ver novedades",
    otaBannerDownloading = "Descargando v%s · %d%%", otaBannerReady = "v%s lista · Toca para instalar",
    otaAcceleratedPrefix = "Aceleración multiflujo",
)

private val FR_STRINGS = EN_STRINGS.copy(
    close = "Fermer", cancel = "Annuler", save = "Enregistrer", confirm = "Confirmer", delete = "Supprimer", keep = "Garder",
    copy = "Copier", speak = "Lire", stop = "Arrêter", copiedToast = "Copié dans le presse-papiers", collapse = "Réduire",
    heroTagline = "Votre Partenaire d'Action IA",
    inCallChip = "En appel", virtualScreenActiveChip = "Écran virtuel",
    taskRunningPill = "Tâche en cours · Voir ›", taskReadyPill = "Rapport prêt · Voir ›",
    voicePromptIdle = "Dites votre commande", inputPlaceholder = "Saisissez une commande ou question…",
    stopVoice = "Arrêter voix", switchToText = "Texte", bargeIn = "Interrompre",
    liveTranscribing = "Transcription en direct", solSpeaking = "Sol parle", solThinking = "Sol réfléchit…",
    chatReply = "Réponse", youBadge = "Vous",
    quickStarters = listOf("Batterie", "Ouvrir Paramètres", "Traduire l'écran", "Météo du jour"),
    newChat = "Nouveau chat", tabHome = "Accueil · Voix", tabHomeSub = "Parlez pour piloter votre téléphone",
    tabTasks = "Tâches", tabTasksSub = "Étapes, progression et chronologie", tabTasksLive = "En cours · Voir",
    tabCall = "Appel IA", tabCallSub = "L'IA appelle et confirme pour vous", tabCallLive = "Appel actif",
    tabSettings = "Paramètres", tabSettingsSub = "Langue, modèles et autorisations",
    floatingCapsule = "Capsule flottante", keepScreenOn = "Écran toujours allumé", touchGuard = "Protection tactile",
    recentTasks = "Tâches récentes", tasksTitle = "Exécution des tâches", noTasksTitle = "Aucune tâche active",
    goSpeakBtn = "Donner une commande", statusRunning = "En cours", statusStopped = "Arrêté", statusDone = "Terminé",
    execProgress = "Progression", taskReport = "Rapport de tâche", copyReport = "Copier", speakReport = "Lire",
    callTitle = "Appel IA", callHistorySettings = "Historique / Config", callHeadlineIdle = "Appel IA prêt",
    callHeadlineAiActive = "IA en appel", callAttachAi = "Confier à l'IA", callAnswerAi = "Répondre IA", callDecline = "Refuser", callHangupNow = "Raccrocher",
    settingsTitle = "Paramètres", sectionModel = "Modèle IA", providerLabel = "Fournisseur", modelLabel = "Modèle",
    sectionLanguage = "Langue / Language", languageRowLabel = "Langue de l'application", languageAutoLabel = "Langue du téléphone (Auto)",
    languageAutoSub = "Suit uniquement la langue système du téléphone (hors région)", languagePickerTitle = "Choisir la langue",
    languagePickerSub = "Suit la langue du téléphone ou sélectionnez-en une ci-dessous",
    sectionProtection = "Sécurité et actions sensibles", sectionPrivacy = "Confidentialité",
    personalMemoryLabel = "Mémoire IA personnelle", permissionsLabel = "Autorisations", sectionOther = "À propos et mises à jour",
    aboutSolNext = "À propos de Sol Next", newVersionBadgePrefix = "Nouvelle v",
    quickHubTitle = "Centre rapide", screenTranslate = "Traduire l'écran", scheduledTasks = "Tâches planifiées",
    welcomeTitle = "Bienvenue dans Sol Next", permissionsTitle = "Autorisations",
    otaPopupTitlePrefix = "Nouvelle version v", otaCurrentToLatest = "Actuelle v%s → Nouvelle v%s",
    otaWhatsNew = "Nouveautés", otaLater = "Plus tard", otaUpdateNow = "Mettre à jour", otaInstallNow = "Installer",
    otaDownloadingBtn = "Téléchargement…", otaCheckUpdate = "Vérifier les mises à jour", otaChecking = "Recherche de mises à jour…",
    otaDownloadingPrefix = "Téléchargement rapide v", otaReadyToInstall = "Vérifié · Appuyer pour installer",
    otaUpToDatePrefix = "Vous êtes à jour", otaAutoWifi = "Pré-téléchargement auto en Wi-Fi",
    otaStatusLabel = "État des mises à jour", otaBannerAvailable = "Nouvelle v%s disponible · Voir les nouveautés",
    otaBannerDownloading = "Téléchargement v%s · %d%%", otaBannerReady = "v%s prête · Appuyer pour installer",
    otaAcceleratedPrefix = "Accélération multi-flux",
)

private val DE_STRINGS = EN_STRINGS.copy(
    close = "Schließen", cancel = "Abbrechen", save = "Speichern", confirm = "Bestätigen", delete = "Löschen", keep = "Behalten",
    copy = "Kopieren", speak = "Vorlesen", stop = "Stopp", copiedToast = "In die Zwischenablage kopiert", collapse = "Ausblenden",
    heroTagline = "Dein KI-Aktionspartner",
    inCallChip = "Im Anruf", virtualScreenActiveChip = "Virtueller Bildschirm",
    taskRunningPill = "Aufgabe läuft · Fortschritt ›", taskReadyPill = "Bericht bereit · Ansehen ›",
    voicePromptIdle = "Sprich deinen Befehl", inputPlaceholder = "Befehl oder Frage eingeben…",
    stopVoice = "Sprache stoppen", switchToText = "Text nutzen", bargeIn = "Unterbrechen",
    liveTranscribing = "Live-Transkription", solSpeaking = "Sol spricht", solThinking = "Sol denkt nach…",
    chatReply = "Antwort", youBadge = "Du",
    quickStarters = listOf("Akku prüfen", "Einstellungen öffnen", "Bildschirm übersetzen", "Wetter heute"),
    newChat = "Neuer Chat", tabHome = "Start · Sprache", tabHomeSub = "Natürlich sprechen, Handy steuern",
    tabTasks = "Aufgaben", tabTasksSub = "Schritte, Fortschritt & Verlauf", tabTasksLive = "Läuft · Ansehen",
    tabCall = "KI-Anruf", tabCallSub = "KI ruft für dich an und klärt Details", tabCallLive = "Anruf aktiv",
    tabSettings = "Einstellungen", tabSettingsSub = "Sprache, Modelle & Berechtigungen",
    floatingCapsule = "Schwebekapsel", keepScreenOn = "Bildschirm wach halten", touchGuard = "Berührungsschutz",
    recentTasks = "Letzte Aufgaben", tasksTitle = "Aufgabenausführung", noTasksTitle = "Keine aktiven Aufgaben",
    goSpeakBtn = "Befehl sprechen", statusRunning = "Läuft", statusStopped = "Gestoppt", statusDone = "Fertig",
    execProgress = "Fortschritt", taskReport = "Aufgabenbericht", copyReport = "Bericht kopieren", speakReport = "Vorlesen",
    callTitle = "KI-Anruf", callHistorySettings = "Verlauf / Setup", callHeadlineIdle = "KI-Anruf bereit",
    callHeadlineAiActive = "KI im Gespräch", callAttachAi = "KI übernimmt", callAnswerAi = "KI abnehmen", callDecline = "Ablehnen", callHangupNow = "Auflegen",
    settingsTitle = "Einstellungen", sectionModel = "Modellkonfiguration", providerLabel = "Anbieter", modelLabel = "Modell",
    sectionLanguage = "Sprache / Language", languageRowLabel = "App-Sprache", languageAutoLabel = "Telefonsprache folgen (Auto)",
    languageAutoSub = "Folgt nur der Systemsprache des Telefons, nicht der Region", languagePickerTitle = "Sprache wählen",
    languagePickerSub = "Automatisch nach Systemsprache oder manuell festlegen",
    sectionProtection = "Sicherheit & sensible Aktionen", sectionPrivacy = "Datenschutz & Sicherheit",
    personalMemoryLabel = "Persönliches KI-Gedächtnis", permissionsLabel = "Berechtigungen", sectionOther = "Über & Updates",
    aboutSolNext = "Über Sol Next", newVersionBadgePrefix = "Neu v",
    quickHubTitle = "Schnellzugriff", screenTranslate = "Bildschirm übersetzen", scheduledTasks = "Zeitpläne",
    welcomeTitle = "Willkommen bei Sol Next", permissionsTitle = "Berechtigungen",
    otaPopupTitlePrefix = "Neue Version v", otaCurrentToLatest = "Aktuell v%s → Neu v%s",
    otaWhatsNew = "Neuerungen", otaLater = "Später", otaUpdateNow = "Jetzt aktualisieren", otaInstallNow = "Jetzt installieren",
    otaDownloadingBtn = "Lädt herunter…", otaCheckUpdate = "Nach Updates suchen", otaChecking = "Suche nach Updates…",
    otaDownloadingPrefix = "Schnell-Download v", otaReadyToInstall = "Geprüft · Zum Installieren tippen",
    otaUpToDatePrefix = "Auf dem neuesten Stand", otaAutoWifi = "Auto-Download im WLAN",
    otaStatusLabel = "Update-Status", otaBannerAvailable = "Update v%s verfügbar · Neuerungen ansehen",
    otaBannerDownloading = "Lade v%s · %d%%", otaBannerReady = "v%s bereit · Zum Installieren tippen",
    otaAcceleratedPrefix = "Multi-Stream-Boost",
)

private val PT_STRINGS = EN_STRINGS.copy(
    close = "Fechar", cancel = "Cancelar", save = "Salvar", confirm = "Confirmar", delete = "Excluir", keep = "Manter",
    copy = "Copiar", speak = "Ouvir", stop = "Parar", copiedToast = "Copiado para a área de transferência", collapse = "Ocultar",
    heroTagline = "Seu Parceiro de Ação com IA",
    inCallChip = "Em chamada", virtualScreenActiveChip = "Tela virtual",
    taskRunningPill = "Tarefa em execução · Ver ›", taskReadyPill = "Relatório pronto · Ver ›",
    voicePromptIdle = "Diga seu comando", inputPlaceholder = "Digite um comando ou pergunta…",
    stopVoice = "Parar voz", switchToText = "Usar texto", bargeIn = "Interromper",
    liveTranscribing = "Transcrição ao vivo", solSpeaking = "Sol falando", solThinking = "Sol pensando…",
    chatReply = "Resposta", youBadge = "Você",
    quickStarters = listOf("Ver bateria", "Abrir Configurações", "Traduzir tela", "Clima hoje"),
    newChat = "Novo chat", tabHome = "Início · Voz", tabHomeSub = "Fale naturalmente para controlar o celular",
    tabTasks = "Tarefas", tabTasksSub = "Etapas, progresso e linha do tempo", tabTasksLive = "Executando · Ver",
    tabCall = "Chamada IA", tabCallSub = "IA liga e confirma para você", tabCallLive = "Chamada ativa",
    tabSettings = "Configurações", tabSettingsSub = "Idioma, modelos e permissões",
    floatingCapsule = "Cápsula flutuante", keepScreenOn = "Manter tela ligada", touchGuard = "Proteção de toque",
    recentTasks = "Tarefas recentes", tasksTitle = "Execução de tarefas", noTasksTitle = "Nenhuma tarefa ativa",
    goSpeakBtn = "Dar comando", statusRunning = "Executando", statusStopped = "Parado", statusDone = "Concluído",
    execProgress = "Progresso", taskReport = "Relatório", copyReport = "Copiar", speakReport = "Ouvir",
    callTitle = "Chamada IA", callHistorySettings = "Histórico / Config", callHeadlineIdle = "Chamada IA pronta",
    settingsTitle = "Configurações", sectionModel = "Modelo de IA", providerLabel = "Provedor", modelLabel = "Modelo",
    sectionLanguage = "Idioma / Language", languageRowLabel = "Idioma do app", languageAutoLabel = "Idioma do celular (Auto)",
    languageAutoSub = "Segue apenas o idioma do sistema, sem usar a região", languagePickerTitle = "Escolher idioma",
    sectionProtection = "Segurança e ações sensíveis", sectionPrivacy = "Privacidade e segurança",
    personalMemoryLabel = "Memória IA pessoal", permissionsLabel = "Permissões", sectionOther = "Sobre e atualizações",
    aboutSolNext = "Sobre o Sol Next", newVersionBadgePrefix = "Nova v",
    quickHubTitle = "Central rápida", screenTranslate = "Traduzir tela", scheduledTasks = "Rotinas agendadas",
    welcomeTitle = "Bem-vindo ao Sol Next", permissionsTitle = "Permissões",
    otaPopupTitlePrefix = "Nova versão v", otaCurrentToLatest = "Atual v%s → Nova v%s",
    otaWhatsNew = "Novidades da versão", otaLater = "Depois", otaUpdateNow = "Atualizar agora", otaInstallNow = "Instalar agora",
    otaDownloadingBtn = "Baixando…", otaCheckUpdate = "Verificar atualizações", otaChecking = "Verificando atualizações…",
    otaDownloadingPrefix = "Download rápido v", otaReadyToInstall = "Verificado · Toque para instalar",
    otaUpToDatePrefix = "Versão mais recente", otaAutoWifi = "Pré-download automático no Wi-Fi",
    otaStatusLabel = "Status da atualização", otaBannerAvailable = "Nova v%s disponível · Ver novidades",
    otaBannerDownloading = "Baixando v%s · %d%%", otaBannerReady = "v%s pronta · Toque para instalar",
    otaAcceleratedPrefix = "Aceleração multifluxo",
)

private val RU_STRINGS = EN_STRINGS.copy(
    close = "Закрыть", cancel = "Отмена", save = "Сохранить", confirm = "Подтвердить", delete = "Удалить", keep = "Оставить",
    copy = "Копировать", speak = "Озвучить", stop = "Стоп", copiedToast = "Скопировано", collapse = "Скрыть",
    heroTagline = "Ваш ИИ-партнёр действий",
    inCallChip = "Звонок", virtualScreenActiveChip = "Виртуальный экран",
    taskRunningPill = "Задача выполняется · Подробнее ›", taskReadyPill = "Отчёт готов · Открыть ›",
    voicePromptIdle = "Скажите команду", inputPlaceholder = "Введите команду или вопрос…",
    stopVoice = "Стоп голос", switchToText = "Текст", bargeIn = "Прервать",
    liveTranscribing = "Распознавание речи", solSpeaking = "Sol говорит", solThinking = "Sol думает…",
    chatReply = "Ответ", youBadge = "Вы",
    quickStarters = listOf("Заряд батареи", "Открыть настройки", "Перевести экран", "Погода сегодня"),
    newChat = "Новый чат", tabHome = "Главная · Голос", tabHomeSub = "Управляйте смартфоном голосом",
    tabTasks = "Задачи", tabTasksSub = "Шаги, прогресс и история", tabTasksLive = "Выполняется · Открыть",
    tabCall = "ИИ-звонок", tabCallSub = "ИИ позвонит и договорится за вас", tabCallLive = "Идёт звонок",
    tabSettings = "Настройки", tabSettingsSub = "Язык, модели и разрешения",
    floatingCapsule = "Плавающая капсула", keepScreenOn = "Не выключать экран", touchGuard = "Защита от касаний",
    recentTasks = "Недавние задачи", tasksTitle = "Выполнение задач", noTasksTitle = "Нет активных задач",
    goSpeakBtn = "Дать команду", statusRunning = "Выполняется", statusStopped = "Остановлено", statusDone = "Готово",
    execProgress = "Прогресс", taskReport = "Отчёт по задаче", copyReport = "Копировать", speakReport = "Озвучить",
    callTitle = "ИИ-звонок", callHistorySettings = "История / Настройки", callHeadlineIdle = "ИИ-звонок готов",
    settingsTitle = "Настройки", sectionModel = "Настройка модели", providerLabel = "Провайдер", modelLabel = "Модель",
    sectionLanguage = "Язык / Language", languageRowLabel = "Язык приложения", languageAutoLabel = "Язык телефона (Авто)",
    languageAutoSub = "Зависит только от системного языка телефона, без региона", languagePickerTitle = "Выбор языка",
    sectionProtection = "Защита и важные действия", sectionPrivacy = "Приватность и безопасность",
    personalMemoryLabel = "Личная память ИИ", permissionsLabel = "Разрешения", sectionOther = "О приложении",
    aboutSolNext = "О Sol Next", newVersionBadgePrefix = "Новая v",
    quickHubTitle = "Быстрый центр", screenTranslate = "Перевод экрана", scheduledTasks = "Расписание",
    welcomeTitle = "Добро пожаловать в Sol Next", permissionsTitle = "Разрешения",
    otaPopupTitlePrefix = "Новая версия v", otaCurrentToLatest = "Текущая v%s → Новая v%s",
    otaWhatsNew = "Что нового", otaLater = "Позже", otaUpdateNow = "Обновить сейчас", otaInstallNow = "Установить",
    otaDownloadingBtn = "Загрузка…", otaCheckUpdate = "Проверить обновления", otaChecking = "Проверка обновлений…",
    otaDownloadingPrefix = "Быстрая загрузка v", otaReadyToInstall = "Проверено · Нажмите для установки",
    otaUpToDatePrefix = "Установлена последняя версия", otaAutoWifi = "Автозагрузка по Wi-Fi",
    otaStatusLabel = "Статус обновления", otaBannerAvailable = "Доступна v%s · Что нового",
    otaBannerDownloading = "Загрузка v%s · %d%%", otaBannerReady = "v%s готова · Установить",
    otaAcceleratedPrefix = "Многопоточное ускорение",
)

private val AR_STRINGS = EN_STRINGS.copy(
    close = "إغلاق", cancel = "إلغاء", save = "حفظ", confirm = "تأكيد", delete = "حذف", keep = "إبقاء",
    copy = "نسخ", speak = "قراءة", stop = "إيقاف", copiedToast = "تم النسخ إلى الحافظة", collapse = "إخفاء",
    heroTagline = "شريكك الذكي لتنفيذ المهام",
    authorBadge = "المؤلف: Chongyang · Sol Next",
    contactBadge = "chongyangzhang92@gmail.com · GitHub · تواصل",
    inCallChip = "في مكالمة", virtualScreenActiveChip = "الشاشة الافتراضية",
    taskRunningPill = "المهمة قيد التنفيذ · عرض التقدم ‹", taskReadyPill = "التقرير جاهز · عرض ‹",
    voicePromptIdle = "تحدث بأمرك", inputPlaceholder = "اكتب أمراً أو سؤالاً…",
    stopVoice = "إيقاف الصوت", switchToText = "استخدام النص", bargeIn = "مقاطعة",
    liveTranscribing = "نسخ صوتي مباشر", solSpeaking = "Sol يتحدث", solThinking = "Sol يفكر…",
    chatReply = "الرد", youBadge = "أنت",
    quickStarters = listOf("فحص البطارية", "فتح الإعدادات", "ترجمة الشاشة", "طقس اليوم"),
    newChat = "محادثة جديدة", tabHome = "الرئيسية · الصوت", tabHomeSub = "تحدث بطبيعية للتحكم بهاتفك",
    tabTasks = "المهام", tabTasksSub = "الخطوات والتقدم والجدول الزمني", tabTasksLive = "قيد التنفيذ · عرض",
    tabCall = "مكالمة ذكية", tabCallSub = "الذكاء الاصطناعي يتصل ويؤكد نيابة عنك", tabCallLive = "مكالمة نشطة",
    tabSettings = "الإعدادات", tabSettingsSub = "اللغة والنماذج والأذونات",
    floatingCapsule = "الكبسولة العائمة", keepScreenOn = "إبقاء الشاشة مضاءة", touchGuard = "حماية اللمس",
    recentTasks = "المهام الأخيرة", tasksTitle = "تنفيذ المهام", noTasksTitle = "لا توجد مهام نشطة",
    goSpeakBtn = "ابدأ بالأمر الصوتي", statusRunning = "قيد التنفيذ", statusStopped = "متوقف", statusDone = "مكتمل",
    execProgress = "التقدم", taskReport = "تقرير المهمة", copyReport = "نسخ التقرير", speakReport = "قراءة صوتية",
    callTitle = "مكالمة ذكية", callHistorySettings = "السجل / الإعدادات", callHeadlineIdle = "المكالمة الذكية جاهزة",
    settingsTitle = "الإعدادات", sectionModel = "إعدادات النموذج", providerLabel = "المزود", modelLabel = "النموذج",
    sectionLanguage = "اللغة / Language", languageRowLabel = "لغة التطبيق", languageAutoLabel = "لغة الهاتف (تلقائي)",
    languageAutoSub = "يتبع لغة نظام الهاتف فقط دون الاعتماد على المنطقة", languagePickerTitle = "اختر اللغة",
    languagePickerSub = "يتطابق تلقائياً مع لغة الهاتف أو اختر لغة يدوياً",
    sectionProtection = "الأمان والعمليات الحساسة", sectionPrivacy = "الخصوصية والأمان",
    personalMemoryLabel = "ذاكرة الذكاء الاصطناعي", permissionsLabel = "الأذونات", sectionOther = "حول والتحديثات",
    aboutSolNext = "حول Sol Next", newVersionBadgePrefix = "جديد v",
    quickHubTitle = "المركز السريع", screenTranslate = "ترجمة الشاشة", scheduledTasks = "المهام المجدولة",
    welcomeTitle = "مرحباً بك في Sol Next", permissionsTitle = "الأذونات",
    otaPopupTitlePrefix = "إصدار جديد v", otaCurrentToLatest = "الحالي v%s ← الجديد v%s",
    otaWhatsNew = "ما الجديد في هذا الإصدار", otaLater = "لاحقاً", otaUpdateNow = "تحديث الآن", otaInstallNow = "تثبيت الآن",
    otaDownloadingBtn = "جارٍ التنزيل…", otaCheckUpdate = "التحقق من التحديثات", otaChecking = "جارٍ البحث عن تحديثات…",
    otaDownloadingPrefix = "تنزيل سريع v", otaReadyToInstall = "تم التحقق · انقر للتثبيت",
    otaUpToDatePrefix = "لديك أحدث إصدار", otaAutoWifi = "تنزيل تلقائي عبر Wi-Fi",
    otaStatusLabel = "حالة التحديث", otaBannerAvailable = "يتوفر الإصدار v%s · عرض التفاصيل",
    otaBannerDownloading = "تنزيل v%s · %d%%", otaBannerReady = "الإصدار v%s جاهز · انقر للتثبيت",
    otaAcceleratedPrefix = "تسريع متعدد المسارات",
)

private val HI_STRINGS = EN_STRINGS.copy(
    close = "बंद करें", cancel = "रद्द करें", save = "सहेजें", confirm = "पुष्टि करें", delete = "हटाएं", keep = "रखें",
    copy = "कॉपी", speak = "सुनें", stop = "रोकें", copiedToast = "क्लिपबोर्ड पर कॉपी किया गया",
    heroTagline = "आपका AI एक्शन पार्टनर", voicePromptIdle = "अपना आदेश बोलें", inputPlaceholder = "कमांड या सवाल लिखें…",
    newChat = "नई चैट", tabHome = "होम · वॉइस", tabTasks = "टास्क", tabCall = "AI कॉल", tabSettings = "सेटिंग्स",
    tasksTitle = "टास्क निष्पादन", callTitle = "AI कॉल", settingsTitle = "सेटिंग्स",
    sectionLanguage = "भाषा / Language", languageRowLabel = "ऐप भाषा", languageAutoLabel = "फ़ोन की भाषा (ऑटो)",
    languageAutoSub = "केवल फ़ोन की सिस्टम भाषा का अनुसरण करता है, क्षेत्र का नहीं", languagePickerTitle = "भाषा चुनें",
    aboutSolNext = "Sol Next के बारे में", permissionsTitle = "अनुमतियाँ",
    otaPopupTitlePrefix = "नया संस्करण v", otaWhatsNew = "नए बदलाव", otaLater = "बाद में",
    otaUpdateNow = "अभी अपडेट करें", otaInstallNow = "अभी इंस्टॉल करें", otaCheckUpdate = "अपडेट जांचें",
    otaUpToDatePrefix = "नवीनतम संस्करण", otaStatusLabel = "अपडेट स्थिति", otaAcceleratedPrefix = "मल्टी-स्ट्रीम तेज़ डाउनलोड",
)

private val ID_STRINGS = EN_STRINGS.copy(
    close = "Tutup", cancel = "Batal", save = "Simpan", confirm = "Konfirmasi", delete = "Hapus", keep = "Simpan",
    copy = "Salin", speak = "Bacakan", stop = "Berhenti", copiedToast = "Disalin ke papan klip",
    heroTagline = "Mitra Aksi AI Anda", voicePromptIdle = "Ucapkan perintah Anda", inputPlaceholder = "Ketik perintah atau pertanyaan…",
    newChat = "Chat Baru", tabHome = "Beranda · Suara", tabTasks = "Tugas", tabCall = "Panggilan AI", tabSettings = "Pengaturan",
    tasksTitle = "Eksekusi Tugas", callTitle = "Panggilan AI", settingsTitle = "Pengaturan",
    sectionLanguage = "Bahasa / Language", languageRowLabel = "Bahasa Aplikasi", languageAutoLabel = "Ikuti Bahasa Ponsel (Otomatis)",
    languageAutoSub = "Hanya mengikuti bahasa sistem ponsel, bukan wilayah", languagePickerTitle = "Pilih Bahasa",
    aboutSolNext = "Tentang Sol Next", permissionsTitle = "Izin",
    otaPopupTitlePrefix = "Versi Baru v", otaWhatsNew = "Yang Baru", otaLater = "Nanti",
    otaUpdateNow = "Perbarui Sekarang", otaInstallNow = "Pasang Sekarang", otaCheckUpdate = "Periksa Pembaruan",
    otaUpToDatePrefix = "Sudah versi terbaru", otaStatusLabel = "Status Pembaruan", otaAcceleratedPrefix = "Akselerasi Multi-Stream",
)

private val VI_STRINGS = EN_STRINGS.copy(
    close = "Đóng", cancel = "Hủy", save = "Lưu", confirm = "Xác nhận", delete = "Xóa", keep = "Giữ lại",
    copy = "Sao chép", speak = "Đọc", stop = "Dừng", copiedToast = "Đã sao chép",
    heroTagline = "Trợ Lý Hành Động AI Của Bạn", voicePromptIdle = "Nói lệnh của bạn", inputPlaceholder = "Nhập lệnh hoặc câu hỏi…",
    newChat = "Trò chuyện mới", tabHome = "Trang chủ · Giọng nói", tabTasks = "Tác vụ", tabCall = "Cuộc gọi AI", tabSettings = "Cài đặt",
    tasksTitle = "Thực thi tác vụ", callTitle = "Cuộc gọi AI", settingsTitle = "Cài đặt",
    sectionLanguage = "Ngôn ngữ / Language", languageRowLabel = "Ngôn ngữ ứng dụng", languageAutoLabel = "Theo ngôn ngữ điện thoại (Tự động)",
    languageAutoSub = "Chỉ theo ngôn ngữ hệ thống điện thoại, không theo khu vực", languagePickerTitle = "Chọn ngôn ngữ",
    aboutSolNext = "Giới thiệu Sol Next", permissionsTitle = "Quyền truy cập",
    otaPopupTitlePrefix = "Phiên bản mới v", otaWhatsNew = "Có gì mới", otaLater = "Để sau",
    otaUpdateNow = "Cập nhật ngay", otaInstallNow = "Cài đặt ngay", otaCheckUpdate = "Kiểm tra cập nhật",
    otaUpToDatePrefix = "Đã là phiên bản mới nhất", otaStatusLabel = "Trạng thái cập nhật", otaAcceleratedPrefix = "Tăng tốc đa luồng",
)

private val TH_STRINGS = EN_STRINGS.copy(
    close = "ปิด", cancel = "ยกเลิก", save = "บันทึก", confirm = "ยืนยัน", delete = "ลบ", keep = "เก็บไว้",
    copy = "คัดลอก", speak = "อ่านออกเสียง", stop = "หยุด", copiedToast = "คัดลอกแล้ว",
    heroTagline = "คู่หู AI ลงมือทำเพื่อคุณ", voicePromptIdle = "พูดคำสั่งของคุณ", inputPlaceholder = "พิมพ์คำสั่งหรือคำถาม…",
    newChat = "แชทใหม่", tabHome = "หน้าแรก · เสียง", tabTasks = "งานอัตโนมัติ", tabCall = "AI โทรศัพท์", tabSettings = "การตั้งค่า",
    tasksTitle = "การทำงานอัตโนมัติ", callTitle = "AI โทรศัพท์", settingsTitle = "การตั้งค่า",
    sectionLanguage = "ภาษา / Language", languageRowLabel = "ภาษาของแอป", languageAutoLabel = "ตามภาษาโทรศัพท์ (อัตโนมัติ)",
    languageAutoSub = "เปลี่ยนตามภาษาระบบโทรศัพท์เท่านั้น ไม่ขึ้นกับภูมิภาค", languagePickerTitle = "เลือกภาษา",
    aboutSolNext = "เกี่ยวกับ Sol Next", permissionsTitle = "สิทธิ์การใช้งาน",
    otaPopupTitlePrefix = "เวอร์ชันใหม่ v", otaWhatsNew = "มีอะไรใหม่", otaLater = "ภายหลัง",
    otaUpdateNow = "อัปเดตตอนนี้", otaInstallNow = "ติดตั้งตอนนี้", otaCheckUpdate = "ตรวจสอบอัปเดต",
    otaUpToDatePrefix = "เป็นเวอร์ชันล่าสุดแล้ว", otaStatusLabel = "สถานะอัปเดต", otaAcceleratedPrefix = "เร่งความเร็วหลายช่องทาง",
)

private val TR_STRINGS = EN_STRINGS.copy(
    close = "Kapat", cancel = "İptal", save = "Kaydet", confirm = "Onayla", delete = "Sil", keep = "Koru",
    copy = "Kopyala", speak = "Oku", stop = "Durdur", copiedToast = "Panoya kopyalandı",
    heroTagline = "Yapay Zeka Eylem Ortağınız", voicePromptIdle = "Komutunuzu söyleyin", inputPlaceholder = "Bir komut veya soru yazın…",
    newChat = "Yeni Sohbet", tabHome = "Ana Sayfa · Ses", tabTasks = "Görevler", tabCall = "AI Arama", tabSettings = "Ayarlar",
    tasksTitle = "Görev Yürütme", callTitle = "AI Arama", settingsTitle = "Ayarlar",
    sectionLanguage = "Dil / Language", languageRowLabel = "Uygulama Dili", languageAutoLabel = "Telefon Dilini İzle (Oto)",
    languageAutoSub = "Bölgeye değil yalnızca telefon sistem diline göre değişir", languagePickerTitle = "Dil Seçin",
    aboutSolNext = "Sol Next Hakkında", permissionsTitle = "İzinler",
    otaPopupTitlePrefix = "Yeni Sürüm v", otaWhatsNew = "Yenilikler", otaLater = "Sonra",
    otaUpdateNow = "Şimdi Güncelle", otaInstallNow = "Şimdi Yükle", otaCheckUpdate = "Güncellemeleri Denetle",
    otaUpToDatePrefix = "En güncel sürüm", otaStatusLabel = "Güncelleme Durumu", otaAcceleratedPrefix = "Çoklu Akış Hızlandırma",
)

private val IT_STRINGS = EN_STRINGS.copy(
    close = "Chiudi", cancel = "Annulla", save = "Salva", confirm = "Conferma", delete = "Elimina", keep = "Mantieni",
    copy = "Copia", speak = "Leggi", stop = "Stop", copiedToast = "Copiato negli appunti",
    heroTagline = "Il Tuo Partner d'Azione IA", voicePromptIdle = "Pronuncia il comando", inputPlaceholder = "Scrivi un comando o domanda…",
    newChat = "Nuova chat", tabHome = "Home · Voce", tabTasks = "Attività", tabCall = "Chiamata IA", tabSettings = "Impostazioni",
    tasksTitle = "Esecuzione attività", callTitle = "Chiamata IA", settingsTitle = "Impostazioni",
    sectionLanguage = "Lingua / Language", languageRowLabel = "Lingua dell'app", languageAutoLabel = "Lingua del telefono (Auto)",
    languageAutoSub = "Segue solo la lingua di sistema del telefono, non la regione", languagePickerTitle = "Scegli lingua",
    aboutSolNext = "Info su Sol Next", permissionsTitle = "Autorizzazioni",
    otaPopupTitlePrefix = "Nuova versione v", otaWhatsNew = "Novità", otaLater = "Più tardi",
    otaUpdateNow = "Aggiorna ora", otaInstallNow = "Installa ora", otaCheckUpdate = "Verifica aggiornamenti",
    otaUpToDatePrefix = "Già aggiornato", otaStatusLabel = "Stato aggiornamento", otaAcceleratedPrefix = "Accelerazione multi-flusso",
)

private val NL_STRINGS = EN_STRINGS.copy(
    close = "Sluiten", cancel = "Annuleren", save = "Opslaan", confirm = "Bevestigen", delete = "Verwijderen", keep = "Behouden",
    copy = "Kopiëren", speak = "Voorlezen", stop = "Stoppen", copiedToast = "Gekopieerd naar klembord",
    heroTagline = "Jouw AI-Actiepartner", voicePromptIdle = "Spreek je opdracht in", inputPlaceholder = "Typ een opdracht of vraag…",
    newChat = "Nieuwe chat", tabHome = "Start · Spraak", tabTasks = "Taken", tabCall = "AI-Gesprek", tabSettings = "Instellingen",
    tasksTitle = "Taakuitvoering", callTitle = "AI-Gesprek", settingsTitle = "Instellingen",
    sectionLanguage = "Taal / Language", languageRowLabel = "App-taal", languageAutoLabel = "Telefoontaal volgen (Auto)",
    languageAutoSub = "Volgt alleen de systeemtaal van je telefoon, niet de regio", languagePickerTitle = "Kies taal",
    aboutSolNext = "Over Sol Next", permissionsTitle = "Machtigingen",
    otaPopupTitlePrefix = "Nieuwe versie v", otaWhatsNew = "Wat is er nieuw", otaLater = "Later",
    otaUpdateNow = "Nu bijwerken", otaInstallNow = "Nu installeren", otaCheckUpdate = "Controleren op updates",
    otaUpToDatePrefix = "Je bent up-to-date", otaStatusLabel = "Updatestatus", otaAcceleratedPrefix = "Multi-stream versnelling",
)

private val PL_STRINGS = EN_STRINGS.copy(
    close = "Zamknij", cancel = "Anuluj", save = "Zapisz", confirm = "Potwierdź", delete = "Usuń", keep = "Zachowaj",
    copy = "Kopiuj", speak = "Czytaj", stop = "Stop", copiedToast = "Skopiowano do schowka",
    heroTagline = "Twój Partner Działania AI", voicePromptIdle = "Powiedz polecenie", inputPlaceholder = "Wpisz polecenie lub pytanie…",
    newChat = "Nowy czat", tabHome = "Start · Głos", tabTasks = "Zadania", tabCall = "Połączenie AI", tabSettings = "Ustawienia",
    tasksTitle = "Wykonywanie zadań", callTitle = "Połączenie AI", settingsTitle = "Ustawienia",
    sectionLanguage = "Język / Language", languageRowLabel = "Język aplikacji", languageAutoLabel = "Język telefonu (Auto)",
    languageAutoSub = "Dopasowuje się wyłącznie do języka systemu, bez regionu", languagePickerTitle = "Wybierz język",
    aboutSolNext = "O Sol Next", permissionsTitle = "Uprawnienia",
    otaPopupTitlePrefix = "Nowa wersja v", otaWhatsNew = "Co nowego", otaLater = "Później",
    otaUpdateNow = "Aktualizuj teraz", otaInstallNow = "Zainstaluj teraz", otaCheckUpdate = "Sprawdź aktualizacje",
    otaUpToDatePrefix = "Masz najnowszą wersję", otaStatusLabel = "Status aktualizacji", otaAcceleratedPrefix = "Wielostrumieniowe przyspieszenie",
)

private val MS_STRINGS = EN_STRINGS.copy(
    close = "Tutup", cancel = "Batal", save = "Simpan", confirm = "Sahkan", delete = "Padam", keep = "Simpan",
    copy = "Salin", speak = "Baca", stop = "Berhenti", copiedToast = "Disalin ke papan keratan",
    heroTagline = "Rakan Tindakan AI Anda", voicePromptIdle = "Sebut arahan anda", inputPlaceholder = "Taip arahan atau soalan…",
    newChat = "Sembang Baharu", tabHome = "Utama · Suara", tabTasks = "Tugas", tabCall = "Panggilan AI", tabSettings = "Tetapan",
    tasksTitle = "Pelaksanaan Tugas", callTitle = "Panggilan AI", settingsTitle = "Tetapan",
    sectionLanguage = "Bahasa / Language", languageRowLabel = "Bahasa Aplikasi", languageAutoLabel = "Ikut Bahasa Telefon (Auto)",
    languageAutoSub = "Mengikut bahasa sistem telefon sahaja, bukan rantau", languagePickerTitle = "Pilih Bahasa",
    aboutSolNext = "Perihal Sol Next", permissionsTitle = "Kebenaran",
    otaPopupTitlePrefix = "Versi Baharu v", otaWhatsNew = "Apa yang Baharu", otaLater = "Nanti",
    otaUpdateNow = "Kemas Kini Sekarang", otaInstallNow = "Pasang Sekarang", otaCheckUpdate = "Semak Kemas Kini",
    otaUpToDatePrefix = "Versi terkini", otaStatusLabel = "Status Kemas Kini", otaAcceleratedPrefix = "Pecutan Berbilang Strim",
)

private val UK_STRINGS = EN_STRINGS.copy(
    close = "Закрити", cancel = "Скасувати", save = "Зберегти", confirm = "Підтвердити", delete = "Видалити", keep = "Залишити",
    copy = "Копіювати", speak = "Озвучити", stop = "Стоп", copiedToast = "Скопійовано",
    heroTagline = "Ваш ШІ-партнер дій", voicePromptIdle = "Промовте команду", inputPlaceholder = "Введіть команду або запитання…",
    newChat = "Новий чат", tabHome = "Головна · Голос", tabTasks = "Завдання", tabCall = "ШІ-дзвінок", tabSettings = "Налаштування",
    tasksTitle = "Виконання завдань", callTitle = "ШІ-дзвінок", settingsTitle = "Налаштування",
    sectionLanguage = "Мова / Language", languageRowLabel = "Мова додатка", languageAutoLabel = "Мова телефону (Авто)",
    languagePickerTitle = "Виберіть мову", aboutSolNext = "Про Sol Next", permissionsTitle = "Дозволи",
)

private val SV_STRINGS = EN_STRINGS.copy(
    close = "Stäng", cancel = "Avbryt", save = "Spara", confirm = "Bekräfta", delete = "Radera", keep = "Behåll",
    copy = "Kopiera", speak = "Läs upp", stop = "Stopp", copiedToast = "Kopierad",
    heroTagline = "Din AI-handlingspartner", voicePromptIdle = "Säg ditt kommando", inputPlaceholder = "Skriv ett kommando eller en fråga…",
    newChat = "Ny chatt", tabHome = "Hem · Röst", tabTasks = "Uppgifter", tabCall = "AI-samtal", tabSettings = "Inställningar",
    tasksTitle = "Uppgiftskörning", callTitle = "AI-samtal", settingsTitle = "Inställningar",
    sectionLanguage = "Språk / Language", languageRowLabel = "Appspråk", languageAutoLabel = "Följ telefonspråk (Auto)",
    languagePickerTitle = "Välj språk", aboutSolNext = "Om Sol Next", permissionsTitle = "Behörigheter",
)

private val NB_STRINGS = EN_STRINGS.copy(
    close = "Lukk", cancel = "Avbryt", save = "Lagre", confirm = "Bekreft", delete = "Slett", keep = "Behold",
    copy = "Kopier", speak = "Les opp", stop = "Stopp", copiedToast = "Kopiert",
    heroTagline = "Din AI-handlingspartner", voicePromptIdle = "Si kommandoen din", inputPlaceholder = "Skriv en kommando eller et spørsmål…",
    newChat = "Ny samtale", tabHome = "Hjem · Tale", tabTasks = "Oppgaver", tabCall = "AI-anrop", tabSettings = "Innstillinger",
    tasksTitle = "Oppgavekjøring", callTitle = "AI-anrop", settingsTitle = "Innstillinger",
    sectionLanguage = "Språk / Language", languageRowLabel = "Appspråk", languageAutoLabel = "Følg telefonspråk (Auto)",
    languagePickerTitle = "Velg språk", aboutSolNext = "Om Sol Next", permissionsTitle = "Tillatelser",
)

private val DA_STRINGS = EN_STRINGS.copy(
    close = "Luk", cancel = "Annuller", save = "Gem", confirm = "Bekræft", delete = "Slet", keep = "Behold",
    copy = "Kopiér", speak = "Læs højt", stop = "Stop", copiedToast = "Kopieret",
    heroTagline = "Din AI-handlingspartner", voicePromptIdle = "Sig din kommando", inputPlaceholder = "Skriv en kommando eller et spørgsmål…",
    newChat = "Ny chat", tabHome = "Hjem · Stemme", tabTasks = "Opgaver", tabCall = "AI-opkald", tabSettings = "Indstillinger",
    tasksTitle = "Opgaveudførelse", callTitle = "AI-opkald", settingsTitle = "Indstillinger",
    sectionLanguage = "Sprog / Language", languageRowLabel = "Appsprog", languageAutoLabel = "Følg telefonsprog (Auto)",
    languagePickerTitle = "Vælg sprog", aboutSolNext = "Om Sol Next", permissionsTitle = "Tilladelser",
)

private val FI_STRINGS = EN_STRINGS.copy(
    close = "Sulje", cancel = "Peruuta", save = "Tallenna", confirm = "Vahvista", delete = "Poista", keep = "Säilytä",
    copy = "Kopioi", speak = "Lue ääneen", stop = "Lopeta", copiedToast = "Kopioitu",
    heroTagline = "Tekoälykumppanisi", voicePromptIdle = "Sano komentosi", inputPlaceholder = "Kirjoita komento tai kysymys…",
    newChat = "Uusi keskustelu", tabHome = "Koti · Ääni", tabTasks = "Tehtävät", tabCall = "AI-puhelu", tabSettings = "Asetukset",
    tasksTitle = "Tehtävien suoritus", callTitle = "AI-puhelu", settingsTitle = "Asetukset",
    sectionLanguage = "Kieli / Language", languageRowLabel = "Sovelluksen kieli", languageAutoLabel = "Seuraa puhelimen kieltä (Auto)",
    languagePickerTitle = "Valitse kieli", aboutSolNext = "Tietoja Sol Nextistä", permissionsTitle = "Käyttöoikeudet",
)

private val CS_STRINGS = EN_STRINGS.copy(
    close = "Zavřít", cancel = "Zrušit", save = "Uložit", confirm = "Potvrdit", delete = "Smazat", keep = "Ponechat",
    copy = "Kopírovat", speak = "Přečíst", stop = "Stop", copiedToast = "Zkopírováno",
    heroTagline = "Váš AI partner", voicePromptIdle = "Vyslovte příkaz", inputPlaceholder = "Napište příkaz nebo dotaz…",
    newChat = "Nový chat", tabHome = "Domů · Hlas", tabTasks = "Úkoly", tabCall = "AI hovor", tabSettings = "Nastavení",
    tasksTitle = "Provádění úkolů", callTitle = "AI hovor", settingsTitle = "Nastavení",
    sectionLanguage = "Jazyk / Language", languageRowLabel = "Jazyk aplikace", languageAutoLabel = "Jazyk telefonu (Auto)",
    languagePickerTitle = "Vyberte jazyk", aboutSolNext = "O Sol Next", permissionsTitle = "Oprávnění",
)

private val HU_STRINGS = EN_STRINGS.copy(
    close = "Bezárás", cancel = "Mégse", save = "Mentés", confirm = "Megerősítés", delete = "Törlés", keep = "Megtartás",
    copy = "Másolás", speak = "Felolvasás", stop = "Stop", copiedToast = "Másolva",
    heroTagline = "Az Ön AI társa", voicePromptIdle = "Mondja ki a parancsot", inputPlaceholder = "Írjon parancsot vagy kérdést…",
    newChat = "Új csevegés", tabHome = "Főoldal · Hang", tabTasks = "Feladatok", tabCall = "AI hívás", tabSettings = "Beállítások",
    tasksTitle = "Feladatvégrehajtás", callTitle = "AI hívás", settingsTitle = "Beállítások",
    sectionLanguage = "Nyelv / Language", languageRowLabel = "Alkalmazás nyelve", languageAutoLabel = "Telefon nyelve (Auto)",
    languagePickerTitle = "Válasszon nyelvet", aboutSolNext = "A Sol Next névjegye", permissionsTitle = "Engedélyek",
)

private val RO_STRINGS = EN_STRINGS.copy(
    close = "Închide", cancel = "Anulează", save = "Salvează", confirm = "Confirmă", delete = "Șterge", keep = "Păstrează",
    copy = "Copiază", speak = "Citește", stop = "Stop", copiedToast = "Copiat",
    heroTagline = "Partenerul tău AI", voicePromptIdle = "Spune comanda ta", inputPlaceholder = "Scrie o comandă sau o întrebare…",
    newChat = "Chat nou", tabHome = "Acasă · Voce", tabTasks = "Sarcini", tabCall = "Apel AI", tabSettings = "Setări",
    tasksTitle = "Execuție sarcini", callTitle = "Apel AI", settingsTitle = "Setări",
    sectionLanguage = "Limbă / Language", languageRowLabel = "Limba aplicației", languageAutoLabel = "Limba telefonului (Auto)",
    languagePickerTitle = "Alege limba", aboutSolNext = "Despre Sol Next", permissionsTitle = "Permisiuni",
)

private val EL_STRINGS = EN_STRINGS.copy(
    close = "Κλείσιμο", cancel = "Ακύρωση", save = "Αποθήκευση", confirm = "Επιβεβαίωση", delete = "Διαγραφή", keep = "Διατήρηση",
    copy = "Αντιγραφή", speak = "Εκφώνηση", stop = "Διακοπή", copiedToast = "Αντιγράφηκε",
    heroTagline = "Ο συνεργάτης δράσης AI", voicePromptIdle = "Πείτε την εντολή σας", inputPlaceholder = "Πληκτρολογήστε εντολή ή ερώτηση…",
    newChat = "Νέα συνομιλία", tabHome = "Αρχική · Φωνή", tabTasks = "Εργασίες", tabCall = "Κλήση AI", tabSettings = "Ρυθμίσεις",
    tasksTitle = "Εκτέλεση εργασιών", callTitle = "Κλήση AI", settingsTitle = "Ρυθμίσεις",
    sectionLanguage = "Γλώσσα / Language", languageRowLabel = "Γλώσσα εφαρμογής", languageAutoLabel = "Γλώσσα τηλεφώνου (Αυτόματο)",
    languagePickerTitle = "Επιλογή γλώσσας", aboutSolNext = "Σχετικά με το Sol Next", permissionsTitle = "Δικαιώματα",
)

private val HE_STRINGS = EN_STRINGS.copy(
    close = "סגור", cancel = "ביטול", save = "שמור", confirm = "אשר", delete = "מחק", keep = "שמור",
    copy = "העתק", speak = "הקרא", stop = "עצור", copiedToast = "הועתק ללוח",
    heroTagline = "שותף הפעולה החכם שלך", voicePromptIdle = "אמור את הפקודה שלך", inputPlaceholder = "הקלד פקודה או שאלה…",
    newChat = "שיחה חדשה", tabHome = "בית · קול", tabTasks = "משימות", tabCall = "שיחת AI", tabSettings = "הגדרות",
    tasksTitle = "ביצוע משימות", callTitle = "שיחת AI", settingsTitle = "הגדרות",
    sectionLanguage = "שפה / Language", languageRowLabel = "שפת האפליקציה", languageAutoLabel = "לפי שפת הטלפון (אוטומטי)",
    languagePickerTitle = "בחר שפה", aboutSolNext = "אודות Sol Next", permissionsTitle = "הרשאות",
)

private val FA_STRINGS = EN_STRINGS.copy(
    close = "بستن", cancel = "لغو", save = "ذخیره", confirm = "تأیید", delete = "حذف", keep = "نگه‌داشتن",
    copy = "کپی", speak = "خواندن", stop = "توقف", copiedToast = "کپی شد",
    heroTagline = "همراه هوشمند اجرای کارها", voicePromptIdle = "فرمان خود را بگویید", inputPlaceholder = "فرمان یا پرسش خود را بنویسید…",
    newChat = "گفت‌وگوی جدید", tabHome = "خانه · صدا", tabTasks = "وظایف", tabCall = "تماس هوشمند", tabSettings = "تنظیمات",
    tasksTitle = "اجرای وظایف", callTitle = "تماس هوشمند", settingsTitle = "تنظیمات",
    sectionLanguage = "زبان / Language", languageRowLabel = "زبان برنامه", languageAutoLabel = "زبان گوشی (خودکار)",
    languagePickerTitle = "انتخاب زبان", aboutSolNext = "درباره Sol Next", permissionsTitle = "مجوزها",
)

private val UR_STRINGS = EN_STRINGS.copy(
    close = "بند کریں", cancel = "منسوخ", save = "محفوظ کریں", confirm = "تصدیق", delete = "حذف کریں", keep = "رکھیں",
    copy = "کاپی", speak = "پڑھیں", stop = "روکیں", copiedToast = "کاپی ہو گیا",
    heroTagline = "آپ کا AI عملی ساتھی", voicePromptIdle = "اپنا حکم بولیں", inputPlaceholder = "حکم یا سوال لکھیں…",
    newChat = "نئی چیٹ", tabHome = "ہوم · آواز", tabTasks = "کام", tabCall = "AI کال", tabSettings = "ترتیبات",
    tasksTitle = "کام کی انجام دہی", callTitle = "AI کال", settingsTitle = "ترتیبات",
    sectionLanguage = "زبان / Language", languageRowLabel = "ایپ کی زبان", languageAutoLabel = "فون کی زبان (آٹو)",
    languagePickerTitle = "زبان منتخب کریں", aboutSolNext = "Sol Next کے بارے میں", permissionsTitle = "اجازتیں",
)

private val BN_STRINGS = EN_STRINGS.copy(
    close = "বন্ধ করুন", cancel = "বাতিল", save = "সংরক্ষণ", confirm = "নিশ্চিত করুন", delete = "মুছুন", keep = "রাখুন",
    copy = "কপি", speak = "পড়ুন", stop = "থামান", copiedToast = "কপি হয়েছে",
    heroTagline = "আপনার এআই অ্যাকশন সঙ্গী", voicePromptIdle = "আপনার নির্দেশ বলুন", inputPlaceholder = "নির্দেশ বা প্রশ্ন লিখুন…",
    newChat = "নতুন চ্যাট", tabHome = "হোম · ভয়েস", tabTasks = "কাজ", tabCall = "এআই কল", tabSettings = "সেটিংস",
    tasksTitle = "কাজ সম্পাদন", callTitle = "এআই কল", settingsTitle = "সেটিংস",
    sectionLanguage = "ভাষা / Language", languageRowLabel = "অ্যাপের ভাষা", languageAutoLabel = "ফোনের ভাষা (স্বয়ংক্রিয়)",
    languagePickerTitle = "ভাষা নির্বাচন করুন", aboutSolNext = "Sol Next সম্পর্কে", permissionsTitle = "অনুমতিসমূহ",
)

private val TA_STRINGS = EN_STRINGS.copy(
    close = "மூடு", cancel = "ரத்துசெய்", save = "சேமி", confirm = "உறுதிசெய்", delete = "நீக்கு", keep = "வைத்திரு",
    copy = "நகலெடு", speak = "படி", stop = "நிறுத்து", copiedToast = "நகலெடுக்கப்பட்டது",
    heroTagline = "உங்கள் AI செயல் துணைவர்", voicePromptIdle = "உங்கள் கட்டளையைச் சொல்லுங்கள்", inputPlaceholder = "கட்டளை அல்லது கேள்வியை உள்ளிடவும்…",
    newChat = "புதிய உரையாடல்", tabHome = "முகப்பு · குரல்", tabTasks = "பணிகள்", tabCall = "AI அழைப்பு", tabSettings = "அமைப்புகள்",
    tasksTitle = "பணி நிறைவேற்றம்", callTitle = "AI அழைப்பு", settingsTitle = "அமைப்புகள்",
    sectionLanguage = "மொழி / Language", languageRowLabel = "செயலி மொழி", languageAutoLabel = "தொலைபேசி மொழி (தானியங்கி)",
    languagePickerTitle = "மொழியைத் தேர்ந்தெடு", aboutSolNext = "Sol Next பற்றி", permissionsTitle = "அனுமதிகள்",
)

private val TL_STRINGS = EN_STRINGS.copy(
    close = "Isara", cancel = "Kanselahin", save = "I-save", confirm = "Kumpirmahin", delete = "Burahin", keep = "Panatilihin",
    copy = "Kopyahin", speak = "Basahin", stop = "Itigil", copiedToast = "Nakopya sa clipboard",
    heroTagline = "Iyong AI Action Partner", voicePromptIdle = "Sabihin ang utos mo", inputPlaceholder = "Mag-type ng utos o tanong…",
    newChat = "Bagong chat", tabHome = "Home · Boses", tabTasks = "Mga Gawain", tabCall = "AI Tawag", tabSettings = "Mga Setting",
    tasksTitle = "Pagpapatupad ng Gawain", callTitle = "AI Tawag", settingsTitle = "Mga Setting",
    sectionLanguage = "Wika / Language", languageRowLabel = "Wika ng App", languageAutoLabel = "Wika ng Telepono (Auto)",
    languagePickerTitle = "Pumili ng Wika", aboutSolNext = "Tungkol sa Sol Next", permissionsTitle = "Mga Pahintulot",
)

private val SW_STRINGS = EN_STRINGS.copy(
    close = "Funga", cancel = "Ghairi", save = "Hifadhi", confirm = "Thibitisha", delete = "Futa", keep = "Weka",
    copy = "Nakili", speak = "Soma", stop = "Simamisha", copiedToast = "Imenakiliwa",
    heroTagline = "Mshirika Wako wa AI", voicePromptIdle = "Sema amri yako", inputPlaceholder = "Andika amri au swali…",
    newChat = "Gumzo Jipya", tabHome = "Mwanzo · Sauti", tabTasks = "Kazi", tabCall = "Simu ya AI", tabSettings = "Mipangilio",
    tasksTitle = "Utekelezaji wa Kazi", callTitle = "Simu ya AI", settingsTitle = "Mipangilio",
    sectionLanguage = "Lugha / Language", languageRowLabel = "Lugha ya Programu", languageAutoLabel = "Lugha ya Simu (Otomatiki)",
    languagePickerTitle = "Chagua Lugha", aboutSolNext = "Kuhusu Sol Next", permissionsTitle = "Ruhusa",
)
