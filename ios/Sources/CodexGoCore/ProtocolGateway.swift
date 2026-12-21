import Foundation

public enum ProtocolGateway {
    public static let deepSeekFlashModel = "deepseek-flash"

    private static let chatOnlyHosts: Set<String> = [
        "api.deepseek.com",
        "api.siliconflow.cn",
        "api.moonshot.cn",
        "api.moonshot.ai",
        "open.bigmodel.cn",
        "api.together.xyz",
        "api.perplexity.ai",
        "api.mistral.ai",
        "api.fireworks.ai",
        "api.cerebras.ai",
        "dashscope.aliyuncs.com",
        "dashscope-intl.aliyuncs.com",
    ]

    public static let presets: [ProviderPreset] = [
        ProviderPreset(
            id: "deepseek",
            name: "DeepSeek 官方直连",
            badge: "极速直连",
            defaultBaseURL: "https://api.deepseek.com/v1",
            defaultModel: "deepseek-flash",
            quickModels: ["deepseek-flash"],
            hint: "DeepSeek 官方直连通道（自动识别 Chat 协议，满血 64K 输出与深度推理）"
        ),
        ProviderPreset(
            id: "openai",
            name: "OpenAI",
            badge: "Responses",
            defaultBaseURL: "https://api.openai.com/v1",
            defaultModel: "gpt-5.4",
            quickModels: ["gpt-5.4", "gpt-5.3-codex", "o4-mini", "gpt-4o"],
            hint: "原生 OpenAI Responses API 与 Chat Completions 双协议"
        ),
        ProviderPreset(
            id: "anthropic",
            name: "Anthropic Claude",
            badge: "Prompt Cache",
            defaultBaseURL: "https://api.anthropic.com/v1",
            defaultModel: "claude-sonnet-4-6",
            quickModels: ["claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5"],
            hint: "原生 Claude /v1/messages 协议（3 断点 Prompt Caching + 扩展思考 + 64K 输出）"
        ),
        ProviderPreset(
            id: "gemini",
            name: "Google Gemini",
            badge: "1M 上下文",
            defaultBaseURL: "https://generativelanguage.googleapis.com/v1beta",
            defaultModel: "gemini-2.5-pro",
            quickModels: ["gemini-2.5-pro", "gemini-2.5-flash", "gemini-3-pro-preview"],
            hint: "原生 Gemini SSE 协议（thinkingConfig + thoughtSignature 完整续传）"
        ),
        ProviderPreset(
            id: "sub2api",
            name: "Sub2API",
            badge: "聚合网关",
            defaultBaseURL: "https://your-sub2api.example.com/v1",
            defaultModel: "claude-sonnet-4-6",
            quickModels: ["claude-sonnet-4-6", "gpt-5.4", "gemini-2.5-pro", "deepseek-flash"],
            hint: "自动识别 Responses / Chat / Claude / Gemini 协议"
        ),
        ProviderPreset(
            id: "newapi",
            name: "New API",
            badge: "聚合中转",
            defaultBaseURL: "https://your-newapi.example.com/v1",
            defaultModel: "deepseek-flash",
            quickModels: ["deepseek-flash", "claude-sonnet-4-6", "gpt-5.4", "gemini-2.5-flash"],
            hint: "一键兼容 New API / One API（自动协议识别与 /models 发现）"
        ),
        ProviderPreset(
            id: "openrouter",
            name: "OpenRouter",
            badge: "全球聚合",
            defaultBaseURL: "https://openrouter.ai/api/v1",
            defaultModel: "anthropic/claude-sonnet-4",
            quickModels: ["anthropic/claude-sonnet-4", "openai/gpt-5.4", "google/gemini-2.5-pro", "deepseek-flash"],
            hint: "全球主流旗舰模型统一入口"
        ),
        ProviderPreset(
            id: "siliconflow",
            name: "硅基流动",
            badge: "国内高速",
            defaultBaseURL: "https://api.siliconflow.cn/v1",
            defaultModel: "Qwen/Qwen3-235B-A22B",
            quickModels: ["Qwen/Qwen3-235B-A22B", "deepseek-flash"],
            hint: "国内低延迟高速直连节点"
        ),
        ProviderPreset(
            id: "qwen",
            name: "通义千问",
            badge: "阿里云",
            defaultBaseURL: "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel: "qwen-plus",
            quickModels: ["qwen-plus", "qwen3-coder-plus", "qwq-plus"],
            hint: "阿里云百炼 OpenAI 兼容接口"
        ),
        ProviderPreset(
            id: "kimi",
            name: "Kimi 月之暗面",
            badge: "长上下文",
            defaultBaseURL: "https://api.moonshot.cn/v1",
            defaultModel: "kimi-k2-0711-preview",
            quickModels: ["kimi-k2-0711-preview", "kimi-k2.5"],
            hint: "月之暗面 Kimi 官方高速通道"
        ),
        ProviderPreset(
            id: "glm",
            name: "智谱 GLM",
            badge: "国内直连",
            defaultBaseURL: "https://open.bigmodel.cn/api/paas/v4",
            defaultModel: "glm-4.7",
            quickModels: ["glm-4.7", "glm-4.5-flash"],
            hint: "智谱 BigModel 官方接口"
        ),
    ]

    public static func normalizeBareModelID(_ model: String) -> String {
        let lower = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let afterSlash = lower.split(separator: "/").last.map(String.init) ?? lower
        return afterSlash.split(separator: ":").first.map(String.init) ?? afterSlash
    }

    public static func normalizeBaseURL(_ raw: String) -> String {
        var u = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while u.hasSuffix("/") { u.removeLast() }
        guard !u.isEmpty else { return "" }
        if !u.lowercased().hasPrefix("http://") && !u.lowercased().hasPrefix("https://") {
            u = "https://\(u)"
        }
        if let qIdx = u.firstIndex(of: "?") {
            u = String(u[..<qIdx])
            while u.hasSuffix("/") { u.removeLast() }
        }
        if let range = u.range(of: #"/models/[^/]+:(?:streamGenerateContent|generateContent)$"#, options: [.regularExpression, .caseInsensitive]) {
            u = String(u[..<range.lowerBound])
            while u.hasSuffix("/") { u.removeLast() }
        }
        let suffixes = [
            "/v1/chat/completions", "/chat/completions",
            "/v1/responses", "/responses",
            "/v1/messages", "/messages",
            "/v1/models", "/models",
        ]
        for suffix in suffixes {
            if u.lowercased().hasSuffix(suffix) {
                let keepV1 = suffix.hasPrefix("/v1/")
                u = String(u.dropLast(suffix.count))
                while u.hasSuffix("/") { u.removeLast() }
                if keepV1 && !u.lowercased().hasSuffix("/v1") {
                    u += "/v1"
                }
                break
            }
        }
        guard let components = URLComponents(string: u) else { return u }
        let host = (components.host ?? "").lowercased()
        var path = components.path
        while path.hasSuffix("/") { path.removeLast() }

        if path.isEmpty {
            switch host {
            case "api.perplexity.ai":
                return u
            case _ where host == "open.bigmodel.cn" || host.hasSuffix(".bigmodel.cn"):
                return "\(u)/api/paas/v4"
            case "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com":
                return "\(u)/compatible-mode/v1"
            case _ where host == "openrouter.ai" || host.hasSuffix(".openrouter.ai"):
                return "\(u)/api/v1"
            case _ where host == "ark.cn-beijing.volces.com" || (host.hasPrefix("ark.") && host.hasSuffix(".volces.com")):
                return "\(u)/api/v3"
            case "generativelanguage.googleapis.com":
                return "\(u)/v1beta"
            case "api.groq.com":
                return "\(u)/openai/v1"
            default:
                return "\(u)/v1"
            }
        }
        return u
    }

    /// Resolves optimal wire protocol with ZERO wasted probe RTTs on known vendors.
    public static func resolveWireProtocol(
        baseURL: String,
        explicit: WireProtocol = .auto,
        model: String = ""
    ) -> WireProtocol {
        switch explicit {
        case .openAIResponses, .openAIChat, .anthropic, .gemini:
            return explicit
        case .auto, .newAPI, .sub2API:
            break
        }
        let clean = normalizeBaseURL(baseURL)
        guard let components = URLComponents(string: clean) else { return .openAIChat }
        let host = (components.host ?? "").lowercased()
        var path = components.path.lowercased()
        while path.hasSuffix("/") { path.removeLast() }
        let lowerModel = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        if host == "api.anthropic.com" || host.hasSuffix(".anthropic.com") ||
            path == "/anthropic" || path.hasPrefix("/anthropic/") || path.contains("/antigravity/") ||
            ((host == "ark.cn-beijing.volces.com" || (host.hasPrefix("ark.") && host.hasSuffix(".volces.com"))) &&
                (path == "/api/coding" || path == "/api/coding/v1")) {
            return .anthropic
        }
        if (host == "generativelanguage.googleapis.com" ||
            ((path == "/v1beta" || path.hasSuffix("/v1beta")) && lowerModel.contains("gemini"))) &&
            !path.hasSuffix("/openai") && !path.contains("/openai/") {
            return .gemini
        }
        if chatOnlyHosts.contains(host) {
            return .openAIChat
        }
        if host == "generativelanguage.googleapis.com" && path.contains("/openai") {
            return .openAIChat
        }
        return .openAIResponses
    }

    public static func inferNativeFallback(model: String) -> WireProtocol? {
        let lower = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.contains("claude") { return .anthropic }
        if lower.contains("gemini") { return .gemini }
        return nil
    }

    public static func isDeepSeekTarget(model: String, baseURL: String = "") -> Bool {
        let lowModel = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let host = URLComponents(string: normalizeBaseURL(baseURL))?.host?.lowercased() ?? ""
        return host == "api.deepseek.com" || lowModel.contains("deepseek")
    }

    public static func isOpenAIReasoningModel(_ model: String) -> Bool {
        let bare = normalizeBareModelID(model)
        return bare == "o1" || bare.hasPrefix("o1-") ||
            bare == "o3" || bare.hasPrefix("o3-") ||
            bare == "o4" || bare.hasPrefix("o4-") ||
            bare.hasPrefix("gpt-5") || bare.hasPrefix("gpt-6")
    }

    public static func supportsAnthropicExtendedThinking(_ model: String) -> Bool {
        let bare = normalizeBareModelID(model)
        return bare.hasPrefix("claude-3-7") || bare.hasPrefix("claude-3.7") ||
            bare.hasPrefix("claude-sonnet-4") || bare.hasPrefix("claude-opus-4") ||
            bare.hasPrefix("claude-haiku-4-5") || bare.hasPrefix("claude-haiku-4.5") ||
            bare.hasPrefix("claude-4")
    }

    public static func anthropicLegacyMaxTokensCap(_ model: String) -> Int? {
        let bare = normalizeBareModelID(model)
        guard bare.hasPrefix("claude-") else { return nil }
        if bare.hasPrefix("claude-3-5") || bare.hasPrefix("claude-3.5") { return 8_192 }
        if bare.hasPrefix("claude-3-") && !bare.hasPrefix("claude-3-7") { return 4_096 }
        if bare.hasPrefix("claude-3.0") || bare.hasPrefix("claude-2") { return 4_096 }
        return nil
    }

    public static func isGeminiThinkingModel(_ model: String) -> Bool {
        let bare = normalizeBareModelID(model)
        return bare.hasPrefix("gemini-2.5") || bare.hasPrefix("gemini-3") || bare.hasPrefix("gemini-2.0-flash-thinking")
    }

    public static func supportsChatReasoningEffort(_ model: String) -> Bool {
        if isDeepSeekTarget(model: model) { return true }
        let bare = normalizeBareModelID(model)
        return isOpenAIReasoningModel(bare) ||
            supportsAnthropicExtendedThinking(model) ||
            isGeminiThinkingModel(model) ||
            bare.hasPrefix("grok-3-mini") || bare.hasPrefix("grok-4") ||
            bare.hasPrefix("qwen3") || bare.hasPrefix("qwq") ||
            bare.hasPrefix("kimi-k2") ||
            bare.hasPrefix("glm-4.5") || bare.hasPrefix("glm-4.6") ||
            bare.hasPrefix("glm-4.7") || bare.hasPrefix("glm-5") || bare.hasPrefix("glm-z1")
    }

    public static func sanitizeGeminiSchema(_ value: Any) -> Any {
        if let dict = value as? [String: Any] {
            let blocked: Set<String> = [
                "additionalProperties", "$schema", "$id", "$defs",
                "strict", "default", "title", "examples",
                "exclusiveMinimum", "exclusiveMaximum",
            ]
            var out: [String: Any] = [:]
            for (k, v) in dict where !blocked.contains(k) {
                out[k] = sanitizeGeminiSchema(v)
            }
            return out
        }
        if let arr = value as? [Any] {
            return arr.map { sanitizeGeminiSchema($0) }
        }
        return value
    }

    /// Parses `ccswitch://v1/import?...` or JSON provider snippet into a `ProviderProfile`.
    public static func parseImport(_ raw: String) -> ProviderProfile? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if trimmed.hasPrefix("{"), let data = trimmed.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            var map: [String: String] = [:]
            for (k, v) in obj {
                if let s = v as? String { map[k.lowercased()] = s }
            }
            return profileFromImportMap(map)
        }

        guard let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              scheme == "ccswitch" || scheme == "solnext" else {
            return nil
        }
        var map: [String: String] = [:]
        for item in comps.queryItems ?? [] {
            if let v = item.value, !v.isEmpty {
                map[item.name.lowercased()] = v
            }
        }
        if let packed = map["config"] ?? map["data"] ?? map["payload"] {
            var b64 = packed.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            let rem = b64.count % 4
            if rem != 0 { b64 += String(repeating: "=", count: 4 - rem) }
            if let decoded = Data(base64Encoded: b64),
               let str = String(data: decoded, encoding: .utf8),
               let inner = parseImport(str) {
                return ProviderProfile(
                    name: map["name"] ?? inner.name,
                    baseURL: (map["endpoint"] ?? map["baseurl"] ?? map["url"]).map(normalizeBaseURL) ?? inner.baseURL,
                    apiKey: map["apikey"] ?? map["api_key"] ?? map["key"] ?? inner.apiKey,
                    model: map["model"] ?? inner.model,
                    wireProtocol: (map["apiformat"] ?? map["protocol"]).map { WireProtocol.normalize($0) } ?? inner.wireProtocol
                )
            }
        }
        return profileFromImportMap(map)
    }

    private static func profileFromImportMap(_ map: [String: String]) -> ProviderProfile? {
        let rawURL = (map["endpoint"]?.split(separator: ",").first.map(String.init))
            ?? map["baseurl"] ?? map["base_url"] ?? map["apiurl"] ?? map["url"] ?? ""
        let apiKey = map["apikey"] ?? map["api_key"] ?? map["key"] ?? map["token"] ?? ""
        guard !rawURL.isEmpty || !apiKey.isEmpty else { return nil }
        let cleanURL = normalizeBaseURL(rawURL)
        let model = map["model"] ?? map["modelid"] ?? map["defaultmodel"] ?? map["sonnetmodel"] ?? deepSeekFlashModel
        let proto = WireProtocol.normalize(map["apiformat"] ?? map["api_format"] ?? map["protocol"])
        let host = URLComponents(string: cleanURL)?.host ?? "导入服务商"
        return ProviderProfile(
            name: (map["name"] ?? map["title"] ?? host).trimmingCharacters(in: .whitespacesAndNewlines),
            baseURL: cleanURL,
            apiKey: apiKey.trimmingCharacters(in: .whitespacesAndNewlines),
            model: model.trimmingCharacters(in: .whitespacesAndNewlines),
            wireProtocol: proto
        )
    }
}
