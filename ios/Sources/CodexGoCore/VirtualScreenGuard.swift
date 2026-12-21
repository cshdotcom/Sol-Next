import Foundation

/// Guard that enforces removal of virtual-screen automation on iOS & HarmonyOS
/// and returns a clear user-facing explanation whenever a virtual-screen task is requested.
public enum VirtualScreenGuard {
    public static let unsupportedMessage =
        "iOS 和鸿蒙版本暂不支持虚拟屏任务。您仍可在当前版本正常使用极速多协议对话、深度推理、代码编写、本地工作区文件操作与网页检索等完整能力。"

    public static let shortUnsupportedNotice = "iOS 和鸿蒙版本暂不支持虚拟屏任务"

    private static let blockedToolPrefixes: [String] = [
        "sol_vscreen",
        "skydive",
        "sol_task_bridge",
        "sol_device_shell",
        "virtual_screen",
        "phone_automation",
    ]

    private static let explicitVirtualScreenKeywords: [String] = [
        "虚拟屏",
        "后台虚拟屏",
        "多虚拟屏",
        "skydive",
        "vscreen",
        "virtual screen",
        "virtual display",
        "headless display",
        "sol_vscreen",
        "sol_task_bridge",
        "后台操控手机",
        "操控手机应用",
        "控制手机应用",
        "操作手机应用",
        "帮我点手机",
        "自动点击手机",
        "模拟点击",
        "无人值守刷",
        "后台刷视频",
        "帮我刷抖音",
        "帮我刷小红书",
        "帮我刷快手",
        "帮我刷b站",
        "自动操作app",
        "自动操控app",
        "control phone app",
        "operate phone app",
        "automate phone app",
        "mobile gui agent",
    ]

    private static let appActionVerbs: [String] = [
        "打开", "帮我打开", "去", "帮我去", "在", "帮我在", "用", "帮我用",
        "查一下我的", "帮我查", "帮我搜", "帮我买", "帮我订", "帮我点", "帮我发",
        "帮我领", "帮我签到", "帮我完成", "open ", "launch ", "tap ", "click ",
    ]

    private static let thirdPartyPhoneApps: [String] = [
        "微信", "wechat", "qq", "淘宝", "taobao", "京东", "拼多多", "美团", "饿了么",
        "抖音", "douyin", "tiktok", "小红书", "快手", "高德", "百度地图", "滴滴",
        "去哪儿", "携程", "12306", "支付宝", "alipay", "咸鱼", "闲鱼", "微博",
        "知乎", "b站", "哔哩哔哩", "网易云音乐", "qq音乐", "钉钉", "飞书",
    ]

    private static let conceptualExceptions: [String] = [
        "原理", "怎么实现", "如何实现", "架构", "代码", "教程", "区别", "对比", "什么是",
        "为什么", "api", "sdk", "写一个", "帮我写", "开发一个", "设计一个", "分析",
        "how does", "what is", "explain", "architecture", "write code", "implement",
    ]

    /// Returns true if the requested tool name belongs to removed virtual-screen capabilities.
    public static func isBlockedVirtualScreenTool(_ toolName: String) -> Bool {
        let lower = toolName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.isEmpty { return false }
        return blockedToolPrefixes.contains { lower.hasPrefix($0) || lower.contains("__\($0)") }
    }

    /// Detects whether a user prompt is asking to execute a virtual-screen / phone-app automation task.
    /// Conceptual coding/Q&A questions (e.g., "怎么开发微信小游戏") are NOT blocked.
    public static func isVirtualScreenTaskRequest(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        let lower = trimmed.lowercased()

        // Explicit virtual-screen requests are always caught with the clear message
        // unless the user is merely asking conceptual architecture questions without requesting execution.
        if explicitVirtualScreenKeywords.contains(where: { lower.contains($0) }) {
            let isPureQuestion = (lower.contains("为什么") || lower.contains("什么是") || lower.contains("原理")) &&
                !lower.contains("帮我") && !lower.contains("打开") && !lower.contains("执行") && !lower.contains("跑")
            if !isPureQuestion {
                return true
            }
        }

        // Catch third-party mobile app operation commands (e.g., "打开淘宝搜索耳机", "帮我完成今天的QQ等级任务")
        if conceptualExceptions.contains(where: { lower.contains($0) }) {
            return false
        }
        let hasApp = thirdPartyPhoneApps.contains(where: { lower.contains($0) })
        let hasVerb = appActionVerbs.contains(where: { lower.contains($0) })
        return hasApp && hasVerb
    }

    /// System prompt rule injected into every model turn on iOS & HarmonyOS.
    public static let systemPromptDirective =
        "Platform capability notice (iOS & HarmonyOS): Virtual-screen phone automation tasks are removed on iOS and HarmonyOS. " +
        "Never pretend to control third-party apps or operate a virtual display. " +
        "Whenever the user asks to perform a virtual-screen or phone-app automation task, clearly inform them: \"\(shortUnsupportedNotice)\"."
}
