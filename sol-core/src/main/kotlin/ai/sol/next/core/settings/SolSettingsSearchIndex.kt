/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.settings

import java.util.Locale

/**
 * Pure-JVM Cross-Page Settings Search Index for Sol Next (`设置全局搜索`).
 *
 * Indexes every concrete setting item across ALL Settings zones AND inner sub-sheets/sub-pages
 * so searching any Chinese/English/abbreviation term instantly finds exact items, opens the target
 * page or modal sheet, scrolls to it, and highlights the specific control!
 */
object SolSettingsSearchIndex {

    data class Entry(
        val id: String,
        val title: String,
        val subtitle: String,
        val pageBreadcrumb: String,
        val targetRowId: String,
        val targetSheet: String? = null,
        val targetSubHighlightId: String? = null,
        val externalAction: String? = null,
        val keywords: List<String> = emptyList(),
    )

    val ALL_ENTRIES: List<Entry> = listOf(
        // ── Zone 1: 账号与模型服务 ──────────────────────────────────────
        Entry(
            id = "account_login",
            title = "登录 / 注册与账号中心",
            subtitle = "手机验证码、邮箱密码、微信 / QQ / 飞书 / Google 账号同步",
            pageBreadcrumb = "设置 › 账号与模型服务",
            targetRowId = "row_account",
            externalAction = "login",
            keywords = listOf("登录", "注册", "账号", "微信登录", "google", "邮箱", "手机号", "login", "account"),
        ),
        Entry(
            id = "model_router",
            title = "模型与多路路由中心（品牌 Logo / 测试查余额）",
            subtitle = "管理 DeepSeek / Claude / Gemini / OpenAI / Cloudflare / Sub2API / New API / Ollama，一键测试并查余额",
            pageBreadcrumb = "设置 › 账号与模型服务",
            targetRowId = "row_model",
            targetSheet = "model",
            keywords = listOf("模型", "api", "key", "deepseek", "claude", "gemini", "openai", "sub2api", "newapi", "ollama", "openrouter", "火山", "路由", "余额", "测试", "logo", "model", "balance"),
        ),
        Entry(
            id = "hybrid_sub_api_mode",
            title = "订阅 + API 混合掺用模式（智能分流与自动兜底）",
            subtitle = "同时配置订阅路线与直连 API，支持订阅优先+API兜底、深度走订阅/极速走API智能分流",
            pageBreadcrumb = "设置 › 模型与多路路由中心 › 订阅与API掺用",
            targetRowId = "row_model",
            targetSheet = "model",
            targetSubHighlightId = "sub_hybrid_routing",
            keywords = listOf("掺用", "混用", "订阅", "api", "混合", "分流", "兜底", "故障转移", "quota", "hybrid", "subscription"),
        ),
        Entry(
            id = "cloudflare_workers_ai",
            title = "Cloudflare Workers AI 边缘模型接入",
            subtitle = "内置引导填写 Account ID 与 API Token，直连全球边缘 Llama / QwQ / DeepSeek",
            pageBreadcrumb = "设置 › 内置服务接入 › AI 云算力",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "cloudflare_workers_ai",
            keywords = listOf("cloudflare", "workers", "cf", "边缘", "免费", "llama", "qwq", "算力", "云端"),
        ),
        Entry(
            id = "guided_services_hub",
            title = "内置服务接入与官方远程授权",
            subtitle = "Notion、Sentry、GitHub、Cloudflare、Linear、Figma、Supabase、Vercel、Stripe、Slack",
            pageBreadcrumb = "设置 › 账号与模型服务",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            keywords = listOf("服务", "接入", "授权", "oauth", "mcp", "notion", "sentry", "github", "linear", "figma", "supabase", "vercel", "stripe", "slack", "cloudflare", "groq", "插件"),
        ),
        Entry(
            id = "guided_notion",
            title = "Notion 官方远程授权接入",
            subtitle = "官方 OAuth 2.1 一键连接 Notion 页面与数据库检索",
            pageBreadcrumb = "设置 › 内置服务接入 › 文档与协作",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "notion_mcp",
            keywords = listOf("notion", "笔记", "文档", "数据库", "oauth", "mcp"),
        ),
        Entry(
            id = "guided_sentry",
            title = "Sentry 官方远程授权接入",
            subtitle = "官方 OAuth 2.1 连接 Sentry 实时查崩溃堆栈与告警",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "sentry_mcp",
            keywords = listOf("sentry", "监控", "崩溃", "报错", "异常", "crash", "oauth", "mcp"),
        ),
        Entry(
            id = "guided_github_mcp",
            title = "GitHub 官方远程 MCP 授权接入",
            subtitle = "一键复用 GitHub 官方授权检索代码、管理 Issues 与 PR",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "github_mcp",
            keywords = listOf("github", "copilot", "mcp", "仓库", "代码", "pr", "issue", "oauth"),
        ),
        Entry(
            id = "guided_cloudflare_mcp",
            title = "Cloudflare 官方远程 MCP 授权接入",
            subtitle = "官方 OAuth 2.1 直接管理 Workers、KV、D1 数据库、R2 与 DNS",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "cloudflare_mcp",
            keywords = listOf("cloudflare", "workers", "kv", "d1", "r2", "dns", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_linear_mcp",
            title = "Linear 官方远程 MCP 授权接入",
            subtitle = "敏捷迭代看板、Issue 创建与研发进度追踪",
            pageBreadcrumb = "设置 › 内置服务接入 › 文档与协作",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "linear_mcp",
            keywords = listOf("linear", "看板", "项目管理", "任务", "issue", "cycle", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_figma_mcp",
            title = "Figma 官方远程 MCP 授权接入",
            subtitle = "读取设计稿节点、Token 规范并一键生成代码",
            pageBreadcrumb = "设置 › 内置服务接入 › 文档与协作",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "figma_mcp",
            keywords = listOf("figma", "设计", "ui", "设计稿", "组件", "token", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_supabase_mcp",
            title = "Supabase 官方远程 MCP 授权接入",
            subtitle = "Postgres 查询、迁移管理与 Edge Functions 诊断",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "supabase_mcp",
            keywords = listOf("supabase", "postgres", "数据库", "sql", "backend", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_vercel_mcp",
            title = "Vercel 官方远程 MCP 授权接入",
            subtitle = "部署构建监控、预览链接与环境变量排查",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "vercel_mcp",
            keywords = listOf("vercel", "部署", "前端", "nextjs", "deploy", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_stripe_mcp",
            title = "Stripe 官方远程 MCP 授权接入",
            subtitle = "账单查询、订阅统计与支付日志排障",
            pageBreadcrumb = "设置 › 内置服务接入 › 研发与运维",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "stripe_mcp",
            keywords = listOf("stripe", "支付", "账单", "订阅", "saas", "mcp", "oauth"),
        ),
        Entry(
            id = "guided_groq_cloud_ai",
            title = "Groq Cloud AI 极速云端模型接入",
            subtitle = "LPU 超低延迟云端推理与 Whisper v3 Turbo 极速语音识别",
            pageBreadcrumb = "设置 › 内置服务接入 › AI 云算力",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "groq_cloud_ai",
            keywords = listOf("groq", "lpu", "whisper", "极速", "推理", "模型", "语音识别"),
        ),
        Entry(
            id = "guided_slack_mcp",
            title = "Slack 官方远程 MCP 授权接入",
            subtitle = "频道消息检索、讨论摘要与团队协作同步",
            pageBreadcrumb = "设置 › 内置服务接入 › 文档与协作",
            targetRowId = "row_guided_services",
            targetSheet = "guided_services",
            targetSubHighlightId = "slack_mcp",
            keywords = listOf("slack", "团队", "聊天", "消息", "协作", "mcp", "oauth"),
        ),
        Entry(
            id = "media_gen",
            title = "生图与生视频模型配置",
            subtitle = "配置 GPT-Image / Flux / Gemini / 万相 / Sora 2 / Veo / 可灵",
            pageBreadcrumb = "设置 › 账号与模型服务",
            targetRowId = "row_media_gen",
            externalAction = "media_gen",
            keywords = listOf("生图", "生视频", "画图", "图片", "视频", "flux", "sora", "veo", "可灵", "万相", "小红书", "抖音"),
        ),
        Entry(
            id = "connector_plugins",
            title = "微信 / 飞书 / Telegram / WhatsApp 连接插件",
            subtitle = "扫码直连个人微信、飞书机器人与跨平台推送",
            pageBreadcrumb = "设置 › 账号与模型服务",
            targetRowId = "row_connectors",
            externalAction = "connectors",
            keywords = listOf("微信", "飞书", "telegram", "whatsapp", "扫码", "推送", "机器人", "webhook", "插件", "扩展"),
        ),

        // ── Zone 2: 开发者与效率扩展 ────────────────────────────────────
        Entry(
            id = "external_api",
            title = "外部软件调用接口（HTTP / OpenAI / 广播）",
            subtitle = "开启本机与局域网 API 端口，让电脑、脚本与第三方应用指挥 Sol",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_external_api",
            targetSheet = "external_api",
            keywords = listOf("外部", "接口", "http", "端口", "port", "api", "脚本", "局域网", "广播", "openai"),
        ),
        Entry(
            id = "software_builder",
            title = "做软件专用模型与工作台",
            subtitle = "指定开发软件最强推理模型与多模态生图/生视频联动",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_software_builder",
            targetSheet = "software_builder",
            keywords = listOf("软件", "工作台", "编程模型", "最强模型", "推理深度", "开发", "builder"),
        ),
        Entry(
            id = "desktop_cli",
            title = "电脑远程编程中枢",
            subtitle = "端到端加密配对 Mac / Linux / Windows 终端与代码仓库",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_desktop_cli",
            externalAction = "desktop_cli",
            keywords = listOf("电脑", "远程", "编程", "终端", "ssh", "mac", "pc", "配对", "cli"),
        ),
        Entry(
            id = "github_repo",
            title = "GitHub 仓库协作",
            subtitle = "关联 GitHub 账号、浏览仓库进度、提 Issue 与 PR",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_github",
            externalAction = "github",
            keywords = listOf("github", "仓库", "开源", "issue", "pr", "token", "git"),
        ),
        Entry(
            id = "knowledge_vault",
            title = "个人知识库与技能",
            subtitle = "录入工作规范、常用模板，自动提炼为按需激活轻量技能",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_knowledge",
            externalAction = "knowledge",
            keywords = listOf("知识库", "技能", "模板", "规范", "skill", "knowledge", "rag"),
        ),
        Entry(
            id = "super_hub",
            title = "Sol 效率工坊（闪念盒 / 长期目标 / 剪贴板）",
            subtitle = "12 项一键行动场景、离线灵感闪念盒、长期目标追踪与省流直达",
            pageBreadcrumb = "设置 › 开发者与效率扩展",
            targetRowId = "row_superhub",
            externalAction = "superhub",
            keywords = listOf("效率", "工坊", "闪念", "剪贴板", "目标", "省流", "superhub"),
        ),

        // ── Zone 3: 语音识别与实时语音 ──────────────────────────────────
        Entry(
            id = "voice_timbre",
            title = "神经网络音色切换与试听",
            subtitle = "自由切换自然女声、温柔女声、沉稳男声与英文 Sol 音色",
            pageBreadcrumb = "设置 › 语音识别与实时语音",
            targetRowId = "row_voice_timbre",
            keywords = listOf("音色", "声音", "女声", "男声", "kokoro", "试听", "tts", "播报声"),
        ),
        Entry(
            id = "realtime_voice_studio",
            title = "语音识别与实时语音工坊",
            subtitle = "端侧离线 SenseVoice-Small Pro、云端 BYOK ASR、云端 TTS 与离线唤醒词",
            pageBreadcrumb = "设置 › 语音识别与实时语音",
            targetRowId = "row_realtime_voice",
            targetSheet = "realtime_voice",
            keywords = listOf("语音", "实时语音", "语音识别", "asr", "sensevoice", "离线语音", "唤醒", "阿比比", "麦克风", "vad", "tts", "groq"),
        ),
        Entry(
            id = "voice_wake_word",
            title = "离线语音唤醒词（Hi, 阿比比）",
            subtitle = "开启后台低功耗语音待机唤醒与自定义唤醒词",
            pageBreadcrumb = "设置 › 语音识别与实时语音工坊 › 语音唤醒",
            targetRowId = "row_realtime_voice",
            targetSheet = "realtime_voice",
            targetSubHighlightId = "sub_wake_word",
            keywords = listOf("唤醒", "唤醒词", "阿比比", "wake", "待机", "蓝牙唤醒"),
        ),
        Entry(
            id = "voice_task_and_call",
            title = "任务播报与 AI 智能电话",
            subtitle = "设置任务执行播报范围（关闭 / 仅蓝牙耳机 / 始终播报）与 AI 代接电话",
            pageBreadcrumb = "设置 › 语音识别与实时语音",
            targetRowId = "row_voice_call",
            targetSheet = "voice",
            keywords = listOf("播报", "电话", "代接", "来电", "通话", "ai电话", "call"),
        ),
        Entry(
            id = "notify_readout",
            title = "通知语音朗读",
            subtitle = "开车、运动时自动朗读重要消息通知，摇晃手机秒停并自动隐藏验证码",
            pageBreadcrumb = "设置 › 语音识别与实时语音",
            targetRowId = "row_notify_readout",
            targetSheet = "notifications",
            keywords = listOf("通知", "朗读", "消息播报", "验证码", "摇晃", "开车"),
        ),

        // ── Zone 4: 3D 活体伴生伙伴与默认助手 ──────────────────────────────
        Entry(
            id = "star_pet",
            title = "3D 活体伴生伙伴与灵动岛装扮",
            subtitle = "切换灵宠皮肤、互动情绪反馈与今日专注时长",
            pageBreadcrumb = "设置 › 3D 活体伴生伙伴与默认助手",
            targetRowId = "row_star_pet",
            externalAction = "star_pet",
            keywords = listOf("宠物", "灵宠", "伙伴", "3d", "灵动岛", "装扮", "皮肤", "pet"),
        ),
        Entry(
            id = "gkd_adskip",
            title = "GKD 智能跳过广告与订阅规则",
            subtitle = "毫秒级自动跳过开屏广告、青少年弹窗与自定义 GKD 订阅源",
            pageBreadcrumb = "设置 › 3D 活体伴生伙伴与默认助手",
            targetRowId = "row_gkd_adskip",
            targetSheet = "gkd_adskip",
            keywords = listOf("gkd", "广告", "跳过广告", "开屏", "弹窗", "订阅", "规则", "adskip"),
        ),
        Entry(
            id = "floating_pet",
            title = "全局 3D 宠物悬浮窗开关",
            subtitle = "跨应用悬浮伴生宠物，可随时一键关闭且零后台占用",
            pageBreadcrumb = "设置 › 3D 活体伴生伙伴与默认助手",
            targetRowId = "row_floating_pet",
            keywords = listOf("悬浮窗", "悬浮宠物", "桌宠", "floating", "overlay"),
        ),
        Entry(
            id = "default_assistant",
            title = "系统默认数字助手设置",
            subtitle = "长按电源键 / 屏幕底角上滑全局秒唤 Sol Next",
            pageBreadcrumb = "设置 › 3D 活体伴生伙伴与默认助手",
            targetRowId = "row_default_assistant",
            targetSheet = "default_assistant",
            keywords = listOf("默认助手", "电源键", "底角", "上滑", "唤醒", "assistant", "语音助手"),
        ),

        // ── Zone 5: 自动化、记忆隐私与通用设置 ──────────────────────────
        Entry(
            id = "execution_vdisplay",
            title = "虚拟屏与执行加速（输入法隔离 / 零动画 0x）",
            subtitle = "开启后台独立虚拟屏防抢占豆包/讯飞输入法、任务期间静默零动画加速",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_execution",
            targetSheet = "execution",
            keywords = listOf("虚拟屏", "四屏", "多屏", "加速", "零动画", "动画", "0x", "输入法", "豆包", "讯飞", "隔离", "执行"),
        ),
        Entry(
            id = "routines_goal",
            title = "定时自动化与长期 Goal 模式",
            subtitle = "每日早报、定时打卡、价格监控与跨天长期目标静默执行",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_routines",
            externalAction = "routines",
            keywords = listOf("定时", "自动化", "例程", "打卡", "早报", "goal", "长期目标", "cron", "routine"),
        ),
        Entry(
            id = "permissions_adb",
            title = "系统权限与无线调试配对",
            subtitle = "统一管理无障碍、麦克风、悬浮窗、通知权限与无线调试 ADB 配对",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_permissions",
            externalAction = "permissions",
            keywords = listOf("权限", "无线调试", "adb", "无障碍", "配对", "悬浮窗权限", "permission", "shizuku"),
        ),
        Entry(
            id = "memory_graph",
            title = "个人记忆与知识图谱",
            subtitle = "查看、编辑或清空 Sol Next 记住的个人习惯与长期偏好",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_memory",
            externalAction = "memory",
            keywords = listOf("记忆", "图谱", "偏好", "习惯", "清空记忆", "memory"),
        ),
        Entry(
            id = "privacy_shield",
            title = "隐私防火墙与支付护盾",
            subtitle = "本机加密保护、密码框自动遮罩、敏感信息脱敏与支付二次确认",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_privacy",
            targetSheet = "privacy",
            keywords = listOf("隐私", "安全", "支付", "护盾", "脱敏", "密码", "加密", "防火墙", "privacy", "security"),
        ),
        Entry(
            id = "report_archive",
            title = "对话与任务报告归档",
            subtitle = "查看全部历史任务报告并支持 Markdown / HTML 一键导出",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_reports",
            externalAction = "reports",
            keywords = listOf("报告", "归档", "导出", "markdown", "html", "历史", "report"),
        ),
        Entry(
            id = "theme_studio",
            title = "美学与光学主题工坊",
            subtitle = "12 套原创 OKLCH 光学主题、4 种质感与 APCA 护眼色温校准",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_theme_studio",
            externalAction = "theme_studio",
            keywords = listOf("美学", "光学", "主题", "配色", "护眼", "色温", "质感", "oklch", "theme"),
        ),
        Entry(
            id = "car_driving",
            title = "多协议车机投屏与驾驶舱",
            subtitle = "Android Auto、无线局域网车机与有线双 Type-C 副屏互联",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_car",
            externalAction = "car",
            keywords = listOf("车机", "投屏", "驾驶", "汽车", "car", "android auto", "副屏"),
        ),
        Entry(
            id = "bluetooth_headset",
            title = "蓝牙耳机中心（Hi-Res 编码与调音）",
            subtitle = "LDAC / LHDC / aptX 编码监测、续航预测、硬件均衡器与寻物",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_bluetooth",
            externalAction = "bluetooth",
            keywords = listOf("蓝牙", "耳机", "ldac", "lhdc", "aptx", "均衡器", "eq", "hi-res", "寻物", "bluetooth"),
        ),
        Entry(
            id = "battery_health",
            title = "电池健康与充放电诊断",
            subtitle = "等效内阻估算、实时功率温度曲线、焦耳热损耗与延寿充电提醒",
            pageBreadcrumb = "设置 › 自动化、记忆隐私与通用设置",
            targetRowId = "row_battery",
            externalAction = "battery",
            keywords = listOf("电池", "健康", "充电", "温度", "内阻", "功耗", "battery"),
        ),
        Entry(
            id = "appearance_theme",
            title = "深色 / 浅色外观模式",
            subtitle = "切换跟随系统、浅色模式或深色模式",
            pageBreadcrumb = "设置 › 外观、多语言与关于",
            targetRowId = "row_appearance",
            targetSheet = "appearance",
            targetSubHighlightId = "sub_theme_mode",
            keywords = listOf("外观", "深色", "浅色", "夜间", "暗黑", "dark", "light", "appearance"),
        ),
        Entry(
            id = "appearance_language",
            title = "应用多语言切换（36 国语言）",
            subtitle = "跟随系统或手动切换中文、English、日本語、한국어 等 36 种语言",
            pageBreadcrumb = "设置 › 外观、多语言与关于",
            targetRowId = "row_appearance",
            targetSheet = "appearance",
            targetSubHighlightId = "sub_language",
            keywords = listOf("语言", "中文", "英文", "日文", "韩文", "english", "language", "i18n", "多语言"),
        ),
        Entry(
            id = "appearance_ota_update",
            title = "自动更新 OTA / 检查新版本",
            subtitle = "Wi-Fi 与 4G/5G 自动静默下载、多镜像兜底拉取与立即检查更新",
            pageBreadcrumb = "设置 › 外观、多语言与关于",
            targetRowId = "row_appearance",
            targetSheet = "appearance",
            targetSubHighlightId = "sub_ota_update",
            keywords = listOf("更新", "自动更新", "静默更新", "ota", "升级", "版本", "下载", "镜像", "wifi", "5g", "update"),
        ),
        Entry(
            id = "about_sol_next",
            title = "关于 Sol Next 与联系作者",
            subtitle = "查看当前版本号、开源仓库 GitHub 与创作者联系方式",
            pageBreadcrumb = "设置 › 外观、多语言与关于 › 关于",
            targetRowId = "row_appearance",
            targetSheet = "about",
            keywords = listOf("关于", "版本", "作者", "联系", "邮箱", "about", "version", "contact"),
        ),
        Entry(
            id = "open_plugin_plaza",
            title = "开源插件广场（下载 / 集成 / 开发者提交）",
            subtitle = "浏览并一键下载社区开源插件、MCP 集成与工作流，支持开发者提交 sol-plugin.json",
            pageBreadcrumb = "设置 › 开源插件生态与全球广场",
            targetRowId = "row_plugin_plaza",
            targetSheet = "plugin_plaza",
            keywords = listOf("插件", "插件广场", "开源插件", "生态", "市场", "提交插件", "plugin", "marketplace", "plaza"),
        ),
        Entry(
            id = "global_social_square",
            title = "Sol 全球广场 & 碰一碰交友（类 X 全球社区）",
            subtitle = "全球用户动态、话题讨论、插件分享、回复点赞关注与两台手机 NFC/BLE 碰一碰交友",
            pageBreadcrumb = "设置 › 开源插件生态与全球广场",
            targetRowId = "row_social_square",
            targetSheet = "social_square",
            keywords = listOf("社交", "广场", "全球广场", "碰一碰", "交友", "好友", "nfc", "社区", "x", "twitter", "发帖", "social", "bump"),
        ),
        Entry(
            id = "ai_history_migration",
            title = "主流 AI 软件历史记录一键迁移",
            subtitle = "支持 ChatGPT、Claude、DeepSeek、Kimi、豆包、Cherry Studio 等各类 AI 软件历史对话一键导入",
            pageBreadcrumb = "设置 › 效率与隐私工具箱 › AI 历史迁移",
            targetRowId = "row_power_toolbox",
            targetSheet = "power_toolbox",
            targetSubHighlightId = "tab_migrate",
            keywords = listOf("迁移", "导入", "历史记录", "聊天记录", "chatgpt", "claude", "deepseek", "kimi", "豆包", "cherry", "migrate", "import", "history"),
        ),
        Entry(
            id = "ai_token_auditor",
            title = "外部 AI 软件实际 Token 消耗检测仪",
            subtitle = "本机 127.0.0.1 透明审计代理实测真实 Token 消耗 + 导出记录上下文膨胀精算",
            pageBreadcrumb = "设置 › 效率与隐私工具箱 › Token 消耗检测",
            targetRowId = "row_power_toolbox",
            targetSheet = "power_toolbox",
            targetSubHighlightId = "tab_token_audit",
            keywords = listOf("token", "消耗", "检测", "代理", "费用", "上下文", "膨胀", "audit", "proxy", "计费"),
        ),
        Entry(
            id = "app_privacy_tracker_monitor",
            title = "全机 App 隐私记录与追踪器监测卫士",
            subtitle = "实时监测剪贴板/麦克风/定位/相册隐私读取，扫描 30+ 广告与指纹追踪器 SDK 并一键拦截",
            pageBreadcrumb = "设置 › 效率与隐私工具箱 › 隐私追踪监测",
            targetRowId = "row_power_toolbox",
            targetSheet = "power_toolbox",
            targetSubHighlightId = "tab_privacy_monitor",
            keywords = listOf("隐私", "监测", "追踪器", "窃取", "剪贴板", "友盟", "穿山甲", "广告sdk", "指纹", "appops", "tracker", "privacy", "guard"),
        ),
    )

    /**
     * Ranks matching settings entries by exact title > title prefix > title substring >
     * exact keyword > keyword substring > breadcrumb/subtitle match.
     */
    fun search(rawQuery: String, limit: Int = 18): List<Entry> {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return emptyList()
        val tokens = q.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        return ALL_ENTRIES.mapNotNull { entry ->
            val titleL = entry.title.lowercase(Locale.ROOT)
            val subL = entry.subtitle.lowercase(Locale.ROOT)
            val crumbL = entry.pageBreadcrumb.lowercase(Locale.ROOT)
            val kwL = entry.keywords.map { it.lowercase(Locale.ROOT) }

            var score = 0
            var allMatched = true
            for (tok in tokens) {
                val tokScore = when {
                    titleL == tok -> 120
                    titleL.startsWith(tok) -> 95
                    titleL.contains(tok) -> 80
                    kwL.any { it == tok } -> 72
                    kwL.any { it.startsWith(tok) } -> 60
                    kwL.any { it.contains(tok) } -> 48
                    crumbL.contains(tok) -> 36
                    subL.contains(tok) -> 28
                    else -> 0
                }
                if (tokScore == 0) {
                    allMatched = false
                    break
                }
                score += tokScore
            }
            if (allMatched && score > 0) entry to score else null
        }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }
}
