/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.i18n

import ai.sol.next.canvas.v8.AUTHOR_EMAIL
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Immutable

/**
 * Global multi-country friendliness, World Equality / Unity / Inclusion values,
 * UNICEF Child-Care advocacy, and Public-Welfare Quota Email Grant copy across all 36 languages.
 */
@Immutable
data class SolGlobalCopy(
    // World Equality, Unity & Inclusion
    val equalityTitle: String,
    val equalitySubtitle: String,
    // UNICEF Child Care Entry
    val unicefTitle: String,
    val unicefSubtitle: String,
    val unicefCta: String,
    val unicefUrl: String,
    // Public-Welfare Quota Email Grant (underprivileged children <16, teachers, students)
    val grantTitle: String,
    val grantSubtitle: String,
    val grantGroupChild: String,
    val grantGroupTeacher: String,
    val grantGroupStudent: String,
    val grantSendEmailBtn: String,
    val grantCopyEmailBtn: String,
    val grantCopiedToast: String,
    val grantAnyLangHint: String,
    // Login Screen i18n
    val stepLogin: String,
    val stepPermissions: String,
    val loginWelcomeTitle: String,
    val loginWelcomeSubtitle: String,
    val loginDeepseekBanner: String,
    val tabOtp: String,
    val tabPasswordLogin: String,
    val tabRegister: String,
    val identifierLabel: String,
    val identifierPlaceholder: String,
    val passwordLabel: String,
    val passwordCreateLabel: String,
    val passwordPlaceholder: String,
    val confirmPasswordLabel: String,
    val nicknameLabel: String,
    val legalPrefix: String,
    val legalTerms: String,
    val legalAnd: String,
    val legalPrivacy: String,
    val securityFooter: String,
    val languagePickerTitle: String,
    val languageSearchHint: String,
    val followSystemLang: String,
    val defaultDialCode: String,
    // Home Screen i18n
    val homeGreetingMorning: String,
    val homeGreetingNoon: String,
    val homeGreetingAfternoon: String,
    val homeGreetingEvening: String,
    val homeGreetingLate: String,
    val homeTitleTask: String,
    val homeSubtitleChat: String,
    val homeSubtitleTask: String,
    val modeChat: String,
    val modeTask: String,
    val composerHintChat: String,
    val composerHintTask: String,
    val composerHintSteer: String,
    val chipSuperHub: String,
    val chipParallel: String,
    val chipRemoteCode: String,
    val chipKnowledge: String,
    val chipTheme: String,
    val chipBuiltInApps: String,
    val chipCollapseApps: String,
    val starterChat: List<Pair<String, String>>,
    val starterTask: List<Pair<String, String>>,
) {
    fun greetingForHour(hour: Int): String = when (hour) {
        in 5..10 -> homeGreetingMorning
        in 11..13 -> homeGreetingNoon
        in 14..17 -> homeGreetingAfternoon
        in 18..22 -> homeGreetingEvening
        else -> homeGreetingLate
    }
}

object SolGlobalEqualityCopy {

    const val UNICEF_GLOBAL_URL = "https://www.unicef.org"
    const val UNICEF_CN_URL = "https://www.unicef.cn"

    private val NATIVE_COPY_LANGUAGES = setOf(
        SolLanguage.ZH_CN,
        SolLanguage.ZH_TW,
        SolLanguage.EN,
        SolLanguage.JA,
        SolLanguage.KO,
        SolLanguage.ES,
        SolLanguage.FR,
        SolLanguage.DE,
        SolLanguage.PT,
        SolLanguage.RU,
        SolLanguage.AR,
        SolLanguage.HI,
        SolLanguage.ID,
        SolLanguage.VI,
        SolLanguage.TH,
        SolLanguage.TR,
        SolLanguage.SW,
    )

    fun hasNativeEqualityCopy(lang: SolLanguage): Boolean = lang in NATIVE_COPY_LANGUAGES

    fun forLanguage(lang: SolLanguage): SolGlobalCopy = when (lang) {
        SolLanguage.ZH_CN -> ZH_CN_COPY
        SolLanguage.ZH_TW -> ZH_TW_COPY
        SolLanguage.JA -> JA_COPY
        SolLanguage.KO -> KO_COPY
        SolLanguage.ES -> ES_COPY
        SolLanguage.FR -> FR_COPY
        SolLanguage.DE -> DE_COPY
        SolLanguage.PT -> PT_COPY
        SolLanguage.RU -> RU_COPY
        SolLanguage.AR -> AR_COPY
        SolLanguage.HI -> HI_COPY
        SolLanguage.ID -> ID_COPY
        SolLanguage.VI -> VI_COPY
        SolLanguage.TH -> TH_COPY
        SolLanguage.TR -> TR_COPY
        SolLanguage.SW -> SW_COPY
        else -> EN_COPY.copy(defaultDialCode = dialCodeFor(lang))
    }

    fun dialCodeFor(lang: SolLanguage): String = when (lang) {
        SolLanguage.ZH_CN -> "+86"
        SolLanguage.ZH_TW -> "+886"
        SolLanguage.EN -> "+1"
        SolLanguage.JA -> "+81"
        SolLanguage.KO -> "+82"
        SolLanguage.ES -> "+34"
        SolLanguage.FR -> "+33"
        SolLanguage.DE -> "+49"
        SolLanguage.PT -> "+55"
        SolLanguage.RU -> "+7"
        SolLanguage.AR -> "+966"
        SolLanguage.HI -> "+91"
        SolLanguage.ID -> "+62"
        SolLanguage.VI -> "+84"
        SolLanguage.TH -> "+66"
        SolLanguage.TR -> "+90"
        SolLanguage.IT -> "+39"
        SolLanguage.NL -> "+31"
        SolLanguage.PL -> "+48"
        SolLanguage.MS -> "+60"
        SolLanguage.UK -> "+380"
        SolLanguage.SV -> "+46"
        SolLanguage.NB -> "+47"
        SolLanguage.DA -> "+45"
        SolLanguage.FI -> "+358"
        SolLanguage.CS -> "+420"
        SolLanguage.HU -> "+36"
        SolLanguage.RO -> "+40"
        SolLanguage.EL -> "+30"
        SolLanguage.HE -> "+972"
        SolLanguage.FA -> "+98"
        SolLanguage.UR -> "+92"
        SolLanguage.BN -> "+880"
        SolLanguage.TA -> "+91"
        SolLanguage.TL -> "+63"
        SolLanguage.SW -> "+254"
    }

    /**
     * Opens the official UNICEF website in the user's browser (Chinese localized portal for zh-CN,
     * official UNICEF global site for all other languages).
     */
    fun openUnicefPortal(context: Context, lang: SolLanguage): Boolean {
        val url = forLanguage(lang).unicefUrl
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Launches the user's mail client pre-addressed to the author (`chongyangzhang92@gmail.com`)
     * for public-welfare quota assistance supporting:
     *  - `groupIndex == 0`: Children under 16 in underprivileged regions
     *  - `groupIndex == 1`: Teachers & educators
     *  - `groupIndex == 2`: Students
     */
    fun launchWelfareGrantEmail(context: Context, lang: SolLanguage, groupIndex: Int): Boolean {
        val isZh = lang == SolLanguage.ZH_CN || lang == SolLanguage.ZH_TW
        val groupLabel = when (groupIndex) {
            0 -> if (isZh) "贫困地区16岁以下儿童" else "Child under 16 in an underprivileged region"
            1 -> if (isZh) "教师" else "Teacher / Educator"
            else -> if (isZh) "学生" else "Student"
        }
        val subject = if (isZh) {
            "[Sol Next 公益额度申请] $groupLabel"
        } else {
            "[Sol Next Public-Welfare Quota Application] $groupLabel"
        }
        val body = if (isZh) {
            """
            重阳作者您好：
            
            我希望申请 Sol Next 公益体验额度支持。
            - 申请身份：$groupLabel
            - 所在地区/学校（选填）：
            - 主要学习/教学使用场景：
            - Sol Next 账号邮箱或昵称（选填）：
            
            感谢您对教育公平与世界平等包容的公益支持！
            """.trimIndent()
        } else {
            """
            Hello Chongyang,
            
            I would like to apply for a Sol Next Public-Welfare AI Quota grant.
            - Applicant Category: $groupLabel
            - Region / School (optional):
            - How I plan to use Sol Next for learning or teaching:
            - Sol Next Account Email or Nickname (optional):
            
            Thank you for supporting equal, inclusive access to AI!
            """.trimIndent()
        }
        val uri = Uri.parse(
            "mailto:$AUTHOR_EMAIL?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}",
        )
        val launched = runCatching {
            context.startActivity(Intent(Intent.ACTION_SENDTO, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
        if (!launched) {
            copyAuthorEmail(context, lang)
        }
        return launched
    }

    fun copyAuthorEmail(context: Context, lang: SolLanguage) {
        val copy = forLanguage(lang)
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("sol_welfare_email", AUTHOR_EMAIL))
            Toast.makeText(context, copy.grantCopiedToast, Toast.LENGTH_LONG).show()
        }
    }

    private val ZH_CN_COPY = SolGlobalCopy(
        equalityTitle = "爱与和平",
        equalitySubtitle = "倡导全世界人民团结、平等、包容，跨越语言与国界，温暖相伴每一位同行者",
        unicefTitle = "联合国儿童基金会 (UNICEF)",
        unicefSubtitle = "关爱全球儿童健康、安全与受教育权利，让每一颗童心被爱与和平温柔守护",
        unicefCta = "关爱儿童",
        unicefUrl = UNICEF_CN_URL,
        grantTitle = "公益额度申请",
        grantSubtitle = "爱与和平公益算力扶持：面向贫困地区 16 岁以下儿童、教师与学生，直接邮件联系作者即可申请",
        grantGroupChild = "贫困地区16岁以下儿童",
        grantGroupTeacher = "教师",
        grantGroupStudent = "学生",
        grantSendEmailBtn = "邮件联系作者申请",
        grantCopyEmailBtn = "复制作者邮箱",
        grantCopiedToast = "已复制作者公益申请邮箱：$AUTHOR_EMAIL",
        grantAnyLangHint = "支持任意语言来信 · $AUTHOR_EMAIL",
        stepLogin = "登录账号",
        stepPermissions = "开启权限",
        loginWelcomeTitle = "Sol Next · 爱与和平",
        loginWelcomeSubtitle = "倡导全世界人民团结、平等、包容 · 36 种语言温暖相伴",
        loginDeepseekBanner = "提供 ¥5.00 公益体验额度（原生加密直连）· 极速响应开箱即用",
        tabOtp = "验证码登录",
        tabPasswordLogin = "密码登录",
        tabRegister = "注册账号",
        identifierLabel = "手机号或邮箱",
        identifierPlaceholder = "输入手机号或邮箱地址",
        passwordLabel = "登录密码",
        passwordCreateLabel = "设置登录密码（至少 6 位）",
        passwordPlaceholder = "输入账号密码",
        confirmPasswordLabel = "确认密码",
        nicknameLabel = "昵称（选填）",
        legalPrefix = "我已阅读并同意",
        legalTerms = "《用户服务协议》",
        legalAnd = "与",
        legalPrivacy = "《隐私政策》",
        securityFooter = "密码经 PBKDF2-SHA256 安全哈希校验 · 本机会话由 Android Keystore AES-256-GCM 硬件加密",
        languagePickerTitle = "选择语言 · 36 种全球语言",
        languageSearchHint = "搜索 36 种语言…",
        followSystemLang = "跟随系统语言 (Auto)",
        defaultDialCode = "+86",
        homeGreetingMorning = "早安，愿今天温柔而充实",
        homeGreetingNoon = "午安，需要我顺手办点什么？",
        homeGreetingAfternoon = "下午好，一起推进今天的心愿",
        homeGreetingEvening = "晚上好，想聊点什么或轻松收尾？",
        homeGreetingLate = "夜深了，交给我来温柔守护与整理",
        homeTitleTask = "告诉我，我来稳妥帮你办好",
        homeSubtitleChat = "温暖陪伴、多语言对话、深度研究与跨应用代办",
        homeSubtitleTask = "独立虚拟屏高清运行 · 五核并发 · 极速跨应用执行",
        modeChat = "对话",
        modeTask = "任务",
        composerHintChat = "问问 Sol Next",
        composerHintTask = "描述要执行的手机任务",
        composerHintSteer = "输入指令实时调整任务",
        chipSuperHub = "效率工坊",
        chipParallel = "并发任务",
        chipRemoteCode = "远程编程",
        chipKnowledge = "知识库",
        chipTheme = "主题工坊",
        chipBuiltInApps = "内置应用",
        chipCollapseApps = "收起工具",
        starterChat = listOf(
            "多语言互译" to "帮我用温暖友善的语气写一段多语言欢迎词",
            "高效写作" to "帮我起草一份清晰简洁的本周工作与学习计划",
            "深度思考" to "总结一下高效管理时间与保持好心情的方法",
            "灵感规划" to "为我规划一个轻松充实、充满温暖的周末行程",
        ),
        starterTask = listOf(
            "天气与状态" to "查一下今天天气与手机电量",
            "地图出行" to "打开地图搜索附近的安静书店或咖啡馆",
            "定时提醒" to "每天早上 8 点提醒我查看今日计划",
            "跨应用代办" to "帮我整理今天的重要待办与消息",
        ),
    )

    private val ZH_TW_COPY = ZH_CN_COPY.copy(
        equalityTitle = "愛與和平 · 團結 · 平等 · 包容",
        equalitySubtitle = "倡導全世界人民團結、平等、包容，跨越語言與國界，溫暖相伴每一位同行者",
        unicefTitle = "聯合國兒童基金會 (UNICEF)",
        unicefSubtitle = "關愛全球兒童健康、安全與受教育權利，讓每一顆童心被愛與和平溫柔守護",
        unicefCta = "關愛兒童",
        unicefUrl = UNICEF_GLOBAL_URL,
        grantTitle = "公益額度郵件申請通道",
        grantSubtitle = "愛與和平公益算力扶持：面向貧困地區 16 歲以下兒童、教師與學生，直接郵件聯絡作者即可申請",
        grantGroupChild = "貧困地區16歲以下兒童",
        grantGroupTeacher = "教師",
        grantGroupStudent = "學生",
        grantSendEmailBtn = "郵件聯絡作者申請",
        grantCopyEmailBtn = "複製作者信箱",
        grantCopiedToast = "已複製作者公益申請信箱：$AUTHOR_EMAIL",
        grantAnyLangHint = "支援任意語言來信 · $AUTHOR_EMAIL",
        stepLogin = "登入帳號",
        stepPermissions = "開啟權限",
        loginWelcomeTitle = "Sol Next · 愛與和平",
        loginWelcomeSubtitle = "倡導全世界人民團結、平等、包容 · 36 種語言溫暖相伴",
        loginDeepseekBanner = "提供 ¥5.00 公益體驗額度（原生加密直連）· 極速回應開箱即用",
        tabOtp = "驗證碼登入",
        tabPasswordLogin = "密碼登入",
        tabRegister = "註冊帳號",
        identifierLabel = "手機號碼或電子郵件",
        identifierPlaceholder = "輸入手機號碼或電子郵件",
        passwordLabel = "登入密碼",
        passwordCreateLabel = "設定登入密碼（至少 6 位）",
        confirmPasswordLabel = "確認密碼",
        nicknameLabel = "暱稱（選填）",
        languagePickerTitle = "選擇語言 · 36 種全球語言",
        languageSearchHint = "搜尋語言（如 English / 日本語）",
        followSystemLang = "跟隨系統語言 (Auto)",
        defaultDialCode = "+886",
        modeChat = "對話",
        modeTask = "任務",
        composerHintChat = "問問 Sol Next",
        composerHintTask = "描述要執行的手機任務",
    )

    private val EN_COPY = SolGlobalCopy(
        equalityTitle = "Love & Peace",
        equalitySubtitle = "Advocating unity, equality, and inclusion for all people of the world across every language and culture",
        unicefTitle = "UNICEF · For Every Child",
        unicefSubtitle = "Advocating love, peace, health, safety, and equal education for every child worldwide",
        unicefCta = "Care for Children",
        unicefUrl = UNICEF_GLOBAL_URL,
        grantTitle = "Welfare Quota",
        grantSubtitle = "Love & Peace free AI credits for children under 16 in underprivileged regions, teachers, and students — email the author",
        grantGroupChild = "Children <16 (Underprivileged)",
        grantGroupTeacher = "Teachers",
        grantGroupStudent = "Students",
        grantSendEmailBtn = "Email Author to Apply",
        grantCopyEmailBtn = "Copy Email",
        grantCopiedToast = "Copied author email: $AUTHOR_EMAIL",
        grantAnyLangHint = "Write in any language · $AUTHOR_EMAIL",
        stepLogin = "Sign In",
        stepPermissions = "Permissions",
        loginWelcomeTitle = "Sol Next · Love & Peace",
        loginWelcomeSubtitle = "Advocating unity, equality & inclusion for all people worldwide · 36 languages",
        loginDeepseekBanner = "Includes ¥5.00 public-welfare starter credit · Fast response out of the box",
        tabOtp = "Code Sign-In",
        tabPasswordLogin = "Password",
        tabRegister = "Sign Up",
        identifierLabel = "Phone or Email",
        identifierPlaceholder = "Enter email or phone number",
        passwordLabel = "Password",
        passwordCreateLabel = "Create Password (6+ chars)",
        passwordPlaceholder = "Enter your password",
        confirmPasswordLabel = "Confirm Password",
        nicknameLabel = "Nickname (Optional)",
        legalPrefix = "I agree to the ",
        legalTerms = "Terms",
        legalAnd = " & ",
        legalPrivacy = "Privacy Policy",
        securityFooter = "PBKDF2-SHA256 verified · Hardware Android Keystore AES-256-GCM encrypted session",
        languagePickerTitle = "Choose Language · 36 Languages",
        languageSearchHint = "Search 36 languages…",
        followSystemLang = "Follow Device Language (Auto)",
        defaultDialCode = "+1",
        homeGreetingMorning = "Good morning — wishing you a warm day",
        homeGreetingNoon = "Good afternoon — how can I help right now?",
        homeGreetingAfternoon = "Good afternoon — let's move your goals forward",
        homeGreetingEvening = "Good evening — ready to chat or wrap up?",
        homeGreetingLate = "Late night — let me gently handle things for you",
        homeTitleTask = "Tell me what you need — I'll handle it smoothly",
        homeSubtitleChat = "Warm multilingual companion · Deep research · Cross-app automation",
        homeSubtitleTask = "HD Virtual Screen · Multi-Core Parallel · Rapid cross-app execution",
        modeChat = "Chat",
        modeTask = "Task",
        composerHintChat = "Ask Sol Next anything",
        composerHintTask = "Describe a phone task to automate",
        composerHintSteer = "Send a live adjustment for this task",
        chipSuperHub = "SuperHub",
        chipParallel = "Parallel",
        chipRemoteCode = "Remote CLI",
        chipKnowledge = "Knowledge",
        chipTheme = "Themes",
        chipBuiltInApps = "Built-in Apps",
        chipCollapseApps = "Less",
        starterChat = listOf(
            "Global Greetings" to "Help me write a warm, inclusive greeting in 5 languages",
            "Clear Writing" to "Draft a concise and friendly weekly study & work plan",
            "Mindful Focus" to "Share practical tips for calm focus and time balance",
            "Weekend Ideas" to "Plan a relaxing, inspiring weekend itinerary for me",
        ),
        starterTask = listOf(
            "Weather & Device" to "Check today's weather and phone battery status",
            "Find Nearby" to "Open Maps and search for a quiet cafe or library nearby",
            "Daily Reminder" to "Remind me every morning at 8:00 AM to check my schedule",
            "Organize Tasks" to "Help summarize my important tasks and notes for today",
        ),
    )

    private val JA_COPY = EN_COPY.copy(
        equalityTitle = "平等 · 団結 · 包容",
        equalitySubtitle = "言葉や文化、国境を越えて、すべての人に温かく開かれた AI パートナー",
        unicefTitle = "ユニセフ (UNICEF) · すべての子どもに",
        unicefSubtitle = "世界中の子どもたちの健康・安全・教育の権利を温かく守りましょう",
        unicefCta = "子どもを支援",
        grantTitle = "公益クレジット申請（メール）",
        grantSubtitle = "経済的困難な地域の16歳未満の子ども・教師・学生向けに無料枠を提供。作者へ直接メールでご連絡ください",
        grantGroupChild = "困難地域の16歳未満の子ども",
        grantGroupTeacher = "教師",
        grantGroupStudent = "学生",
        grantSendEmailBtn = "作者にメールで申請",
        grantCopyEmailBtn = "メールをコピー",
        stepLogin = "ログイン",
        stepPermissions = "権限設定",
        loginWelcomeTitle = "Sol Next へようこそ",
        loginWelcomeSubtitle = "世界中のすべての人のための温かい AI · 36 言語対応",
        tabPasswordLogin = "パスワード",
        tabRegister = "新規登録",
        identifierLabel = "メールまたは電話番号",
        passwordLabel = "パスワード",
        languagePickerTitle = "言語を選択 · 36 言語",
        followSystemLang = "端末の言語に従う (自動)",
        defaultDialCode = "+81",
        homeGreetingMorning = "おはようございます。穏やかな一日を",
        homeGreetingNoon = "こんにちは。何かお手伝いしましょうか？",
        homeGreetingAfternoon = "こんにちは。今日の目標を一緒に進めましょう",
        homeGreetingEvening = "こんばんは。お話しや振り返りをしましょうか？",
        homeGreetingLate = "お疲れさまです。あとは私にお任せください",
        homeTitleTask = "やりたいことを教えてください",
        modeChat = "会話",
        modeTask = "タスク",
        composerHintChat = "Sol Next に話しかける",
        composerHintTask = "実行したいスマホ操作を入力",
    )

    private val KO_COPY = EN_COPY.copy(
        equalityTitle = "평등 · 연대 · 포용",
        equalitySubtitle = "언어와 문화, 국경을 넘어 모두에게 따뜻하고 평등하게 다가가는 AI",
        unicefTitle = "유니세프 (UNICEF) · 모든 어린이를 위해",
        unicefSubtitle = "전 세계 어린이의 건강, 안전, 교육의 권리를 함께 지켜요",
        unicefCta = "어린이 돌봄",
        grantTitle = "공익 크레딧 이메일 신청",
        grantSubtitle = "취약 지역 16세 미만 어린이, 교사, 학생을 위한 무료 AI 지원 · 개발자에게 이메일로 신청하세요",
        grantGroupChild = "취약 지역 16세 미만 어린이",
        grantGroupTeacher = "교사",
        grantGroupStudent = "학생",
        grantSendEmailBtn = "이메일로 신청하기",
        grantCopyEmailBtn = "이메일 복사",
        stepLogin = "로그인",
        stepPermissions = "권한 설정",
        loginWelcomeTitle = "Sol Next에 오신 것을 환영합니다",
        loginWelcomeSubtitle = "전 세계 모든 사용자를 위한 따뜻한 AI 동반자 · 36개 언어 지원",
        tabPasswordLogin = "비밀번호",
        tabRegister = "회원가입",
        identifierLabel = "이메일 또는 전화번호",
        passwordLabel = "비밀번호",
        languagePickerTitle = "언어 선택 · 36개 언어",
        followSystemLang = "기기 언어 따르기 (자동)",
        defaultDialCode = "+82",
        homeGreetingMorning = "좋은 아침이에요, 따뜻한 하루 보내세요",
        homeGreetingNoon = "안녕하세요, 무엇을 도와드릴까요?",
        homeGreetingAfternoon = "좋은 오후예요, 오늘의 목표를 함께해요",
        homeGreetingEvening = "좋은 저녁이에요, 편하게 이야기 나눠요",
        homeGreetingLate = "늦은 밤이에요, 제가 부드럽게 정리해 드릴게요",
        modeChat = "대화",
        modeTask = "작업",
        composerHintChat = "Sol Next에게 물어보세요",
        composerHintTask = "자동 실행할 작업을 입력해 주세요",
    )

    private val ES_COPY = EN_COPY.copy(
        equalityTitle = "Igualdad · Unidad · Inclusión",
        equalitySubtitle = "Creado con calidez para todas las personas, más allá de idiomas, culturas y fronteras",
        unicefTitle = "UNICEF · Para cada infancia",
        unicefSubtitle = "Cuidemos juntos la salud, seguridad y educación de cada niña y niño en el mundo",
        unicefCta = "Cuidar la infancia",
        grantTitle = "Solicitud de cuota solidaria por correo",
        grantSubtitle = "Cuota gratuita para menores de 16 años en regiones vulnerables, docentes y estudiantes — escribe al autor",
        grantGroupChild = "Menores de 16 (zonas vulnerables)",
        grantGroupTeacher = "Docentes",
        grantGroupStudent = "Estudiantes",
        grantSendEmailBtn = "Enviar correo al autor",
        grantCopyEmailBtn = "Copiar correo",
        stepLogin = "Iniciar sesión",
        stepPermissions = "Permisos",
        loginWelcomeTitle = "Bienvenido a Sol Next",
        loginWelcomeSubtitle = "Un compañero de IA cálido e inclusivo para todo el mundo · 36 idiomas",
        defaultDialCode = "+34",
        homeGreetingMorning = "Buenos días — que tengas un día cálido",
        homeGreetingAfternoon = "Buenas tardes — avancemos juntos hoy",
        homeGreetingEvening = "Buenas noches — ¿en qué puedo ayudarte?",
        modeChat = "Chat",
        modeTask = "Tarea",
        composerHintChat = "Pregúntale a Sol Next",
        composerHintTask = "Describe una tarea para tu teléfono",
    )

    private val FR_COPY = EN_COPY.copy(
        equalityTitle = "Égalité · Unité · Inclusion",
        equalitySubtitle = "Conçu avec bienveillance pour chacun, au-delà des langues, des cultures et des frontières",
        unicefTitle = "UNICEF · Pour chaque enfant",
        unicefSubtitle = "Protégeons ensemble la santé, la sécurité et l'éducation de chaque enfant dans le monde",
        unicefCta = "Soutenir l'enfance",
        grantTitle = "Demande de quota solidaire par e-mail",
        grantSubtitle = "Crédits gratuits pour les enfants de moins de 16 ans en zones défavorisées, enseignants et étudiants",
        grantGroupChild = "Enfants <16 ans (zones défavorisées)",
        grantGroupTeacher = "Enseignants",
        grantGroupStudent = "Étudiants",
        grantSendEmailBtn = "Écrire à l'auteur",
        grantCopyEmailBtn = "Copier l'e-mail",
        stepLogin = "Connexion",
        stepPermissions = "Autorisations",
        loginWelcomeTitle = "Bienvenue sur Sol Next",
        loginWelcomeSubtitle = "Un compagnon IA chaleureux et inclusif pour tous · 36 langues",
        defaultDialCode = "+33",
        homeGreetingMorning = "Bonjour — belle et douce journée",
        homeGreetingAfternoon = "Bon après-midi — avançons ensemble",
        homeGreetingEvening = "Bonsoir — comment puis-je vous aider ?",
        modeChat = "Discussion",
        modeTask = "Tâche",
        composerHintChat = "Demander à Sol Next",
        composerHintTask = "Décrivez une tâche sur votre téléphone",
    )

    private val DE_COPY = EN_COPY.copy(
        equalityTitle = "Gleichheit · Einheit · Inklusion",
        equalitySubtitle = "Mit Wärme für alle Menschen gestaltet — über Sprachen, Kulturen und Grenzen hinweg",
        unicefTitle = "UNICEF · Für jedes Kind",
        unicefSubtitle = "Gemeinsam für Gesundheit, Schutz und gleiche Bildungschancen aller Kinder weltweit",
        unicefCta = "Für Kinder",
        grantTitle = "Gemeinnütziges Kontingent per E-Mail",
        grantSubtitle = "Kostenlose Unterstützung für Kinder unter 16 in benachteiligten Regionen, Lehrkräfte und Studierende",
        grantGroupChild = "Kinder <16 (benachteiligte Regionen)",
        grantGroupTeacher = "Lehrkräfte",
        grantGroupStudent = "Schüler & Studierende",
        grantSendEmailBtn = "E-Mail an den Autor",
        grantCopyEmailBtn = "E-Mail kopieren",
        stepLogin = "Anmelden",
        stepPermissions = "Berechtigungen",
        loginWelcomeTitle = "Willkommen bei Sol Next",
        defaultDialCode = "+49",
        modeChat = "Chat",
        modeTask = "Aufgabe",
        composerHintChat = "Sol Next fragen",
    )

    private val PT_COPY = EN_COPY.copy(
        equalityTitle = "Igualdade · União · Inclusão",
        equalitySubtitle = "Feito com carinho para todas as pessoas, além de idiomas, culturas e fronteiras",
        unicefTitle = "UNICEF · Para cada criança",
        unicefSubtitle = "Apoiando o cuidado, a saúde e o direito à educação de todas as crianças",
        unicefCta = "Cuidar das crianças",
        grantTitle = "Solicitação de cota solidária por e-mail",
        grantSubtitle = "Apoio gratuito para crianças menores de 16 anos em regiões vulneráveis, professores e estudantes",
        grantGroupChild = "Crianças <16 (regiões vulneráveis)",
        grantGroupTeacher = "Professores",
        grantGroupStudent = "Estudantes",
        grantSendEmailBtn = "Enviar e-mail ao autor",
        defaultDialCode = "+55",
        modeChat = "Conversa",
        modeTask = "Tarefa",
    )

    private val RU_COPY = EN_COPY.copy(
        equalityTitle = "Равенство · Единство · Инклюзивность",
        equalitySubtitle = "Создано с теплом для каждого человека — вне языков, культур и границ",
        unicefTitle = "ЮНИСЕФ (UNICEF) · Для каждого ребёнка",
        unicefSubtitle = "Забота о здоровье, безопасности и праве на образование каждого ребёнка в мире",
        unicefCta = "Забота о детях",
        grantTitle = "Заявка на благотворительную квоту",
        grantSubtitle = "Бесплатная поддержка для детей до 16 лет из нуждающихся регионов, учителей и студентов — напишите автору",
        grantGroupChild = "Дети до 16 (нуждающиеся регионы)",
        grantGroupTeacher = "Учителя",
        grantGroupStudent = "Студенты и школьники",
        grantSendEmailBtn = "Написать автору",
        defaultDialCode = "+7",
        modeChat = "Чат",
        modeTask = "Задача",
    )

    private val AR_COPY = EN_COPY.copy(
        equalityTitle = "المساواة · الوحدة · الشمول",
        equalitySubtitle = "مُصمَّم بدفء واحترام للجميع، عبر كل اللغات والثقافات والحدود",
        unicefTitle = "اليونيسف (UNICEF) · لكل طفل",
        unicefSubtitle = "معًا لرعاية صحة وسلامة وحق كل طفل في التعليم حول العالم",
        unicefCta = "رعاية الأطفال",
        grantTitle = "طلب رصيد خيري عبر البريد الإلكتروني",
        grantSubtitle = "دعم مجاني للأطفال دون 16 عامًا في المناطق المحتاجة، والمعلمين، والطلاب عبر مراسلة المؤلف",
        grantGroupChild = "أطفال دون 16 في مناطق محتاجة",
        grantGroupTeacher = "المعلمون",
        grantGroupStudent = "الطلاب",
        grantSendEmailBtn = "مراسلة المؤلف",
        grantCopyEmailBtn = "نسخ البريد",
        stepLogin = "تسجيل الدخول",
        stepPermissions = "الأذونات",
        loginWelcomeTitle = "مرحبًا بك في Sol Next",
        defaultDialCode = "+966",
        modeChat = "محادثة",
        modeTask = "مهمة",
        composerHintChat = "اسأل Sol Next",
    )

    private val HI_COPY = EN_COPY.copy(
        equalityTitle = "समानता · एकता · समावेशिता",
        equalitySubtitle = "भाषा और सीमाओं से परे, हर व्यक्ति के लिए स्नेहपूर्ण और समान AI साथी",
        unicefTitle = "यूनिसेफ (UNICEF) · हर बच्चे के लिए",
        unicefSubtitle = "दुनिया के हर बच्चे के स्वास्थ्य, सुरक्षा और शिक्षा के अधिकार की देखभाल करें",
        unicefCta = "बच्चों की देखभाल",
        grantTitle = "ईमेल द्वारा निःशुल्क जनकल्याण कोटा",
        grantSubtitle = "वंचित क्षेत्रों के 16 वर्ष से कम बच्चों, शिक्षकों और विद्यार्थियों के लिए निःशुल्क सहायता",
        grantGroupChild = "वंचित क्षेत्रों के 16 वर्ष से कम बच्चे",
        grantGroupTeacher = "शिक्षक",
        grantGroupStudent = "विद्यार्थी",
        grantSendEmailBtn = "लेखक को ईमेल करें",
        defaultDialCode = "+91",
        modeChat = "चैट",
        modeTask = "कार्य",
    )

    private val ID_COPY = EN_COPY.copy(
        equalityTitle = "Kesetaraan · Persatuan · Inklusi",
        equalitySubtitle = "Dibangun dengan hangat untuk semua orang, melampaui bahasa, budaya, dan batas negara",
        unicefTitle = "UNICEF · Untuk Setiap Anak",
        unicefSubtitle = "Mari peduli pada kesehatan, keselamatan, dan hak pendidikan setiap anak di dunia",
        unicefCta = "Peduli Anak",
        grantTitle = "Permohonan Kuota Kesejahteraan via Email",
        grantSubtitle = "Bantuan gratis untuk anak di bawah 16 tahun di daerah kurang mampu, guru, dan pelajar",
        grantGroupChild = "Anak <16 (daerah kurang mampu)",
        grantGroupTeacher = "Guru",
        grantGroupStudent = "Pelajar / Mahasiswa",
        grantSendEmailBtn = "Kirim Email ke Penulis",
        defaultDialCode = "+62",
    )

    private val VI_COPY = EN_COPY.copy(
        equalityTitle = "Bình đẳng · Đoàn kết · Bao dung",
        equalitySubtitle = "Kết nối ấm áp và bình đẳng với mọi người, vượt qua rào cản ngôn ngữ và văn hóa",
        unicefTitle = "UNICEF · Vì mọi trẻ em",
        unicefSubtitle = "Chung tay chăm sóc sức khỏe, an toàn và quyền học tập của mọi trẻ em",
        unicefCta = "Chăm sóc trẻ em",
        grantTitle = "Đăng ký hạn mức thiện nguyện qua Email",
        grantSubtitle = "Hỗ trợ miễn phí cho trẻ dưới 16 tuổi vùng khó khăn, giáo viên và học sinh – sinh viên",
        grantGroupChild = "Trẻ <16 vùng khó khăn",
        grantGroupTeacher = "Giáo viên",
        grantGroupStudent = "Học sinh / Sinh viên",
        grantSendEmailBtn = "Gửi email cho tác giả",
        defaultDialCode = "+84",
    )

    private val TH_COPY = EN_COPY.copy(
        equalityTitle = "ความเท่าเทียม · ความสามัคคี · การเปิดรับ",
        equalitySubtitle = "สร้างด้วยความอบอุ่นเพื่อทุกคน ข้ามผ่านทุกภาษา วัฒนธรรม และพรมแดน",
        unicefTitle = "ยูนิเซฟ (UNICEF) · เพื่อเด็กทุกคน",
        unicefSubtitle = "ร่วมดูแลสุขภาพ ความปลอดภัย และสิทธิ์ทางการศึกษาของเด็กทุกคนบนโลก",
        unicefCta = "ดูแลเด็ก",
        grantTitle = "ขอรับโควตาสาธารณประโยชน์ทางอีเมล",
        grantSubtitle = "สนับสนุนฟรีสำหรับเด็กอายุต่ำกว่า 16 ปีในพื้นที่ขาดแคลน ครู และนักเรียนนักศึกษา",
        grantGroupChild = "เด็ก <16 ปีในพื้นที่ขาดแคลน",
        grantGroupTeacher = "ครู / อาจารย์",
        grantGroupStudent = "นักเรียน / นักศึกษา",
        grantSendEmailBtn = "ส่งอีเมลถึงผู้พัฒนา",
        defaultDialCode = "+66",
    )

    private val TR_COPY = EN_COPY.copy(
        equalityTitle = "Eşitlik · Birlik · Kapsayıcılık",
        equalitySubtitle = "Dil, kültür ve sınırları aşarak herkes için sıcak ve eşit bir yapay zekâ arkadaşı",
        unicefTitle = "UNICEF · Her Çocuk İçin",
        unicefSubtitle = "Dünyadaki her çocuğun sağlığı, güvenliği ve eğitim hakkına birlikte sahip çıkalım",
        unicefCta = "Çocuklara Destek",
        grantTitle = "E-posta ile Sosyal Destek Kotası",
        grantSubtitle = "İhtiyaç sahibi bölgelerdeki 16 yaş altı çocuklar, öğretmenler ve öğrenciler için ücretsiz destek",
        grantGroupChild = "16 yaş altı çocuklar (dezavantajlı bölgeler)",
        grantGroupTeacher = "Öğretmenler",
        grantGroupStudent = "Öğrenciler",
        grantSendEmailBtn = "Yazara E-posta Gönder",
        defaultDialCode = "+90",
    )

    private val SW_COPY = EN_COPY.copy(
        equalityTitle = "Usawa · Umoja · Ujumuishaji",
        equalitySubtitle = "Imeundwa kwa upendo kwa kila mtu — kuvuka mipaka ya lugha na tamaduni",
        unicefTitle = "UNICEF · Kwa Kila Mtoto",
        unicefSubtitle = "Tushirikiane kulinda afya, usalama na haki ya elimu ya kila mtoto duniani",
        unicefCta = "Jali Watoto",
        grantTitle = "Ombi la Msaada wa Hisani kwa Barua Pepe",
        grantSubtitle = "Msaada wa bure kwa watoto chini ya miaka 16 katika maeneo yenye uhitaji, walimu na wanafunzi",
        grantGroupChild = "Watoto <16 (maeneo yenye uhitaji)",
        grantGroupTeacher = "Walimu",
        grantGroupStudent = "Wanafunzi",
        grantSendEmailBtn = "Tuma Barua Pepe kwa Mwandishi",
        defaultDialCode = "+254",
    )
}
