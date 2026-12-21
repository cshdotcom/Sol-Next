import Foundation

public enum WireProtocol: String, Codable, CaseIterable, Sendable {
    case auto = "auto"
    case openAIResponses = "openai_responses"
    case openAIChat = "openai"
    case anthropic = "anthropic"
    case gemini = "gemini"
    case newAPI = "newapi"
    case sub2API = "sub2api"

    public var displayName: String {
        switch self {
        case .auto: return "自动识别"
        case .openAIResponses: return "Responses API"
        case .openAIChat: return "Chat Completions"
        case .anthropic: return "Claude 原生"
        case .gemini: return "Gemini 原生"
        case .newAPI: return "New API"
        case .sub2API: return "Sub2API"
        }
    }

    public static func normalize(_ raw: String?) -> WireProtocol {
        let clean = (raw ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
        switch clean {
        case "openai", "openai_chat", "openai_chat_completions", "chat", "chat_completions":
            return .openAIChat
        case "openai_responses", "responses", "codex":
            return .openAIResponses
        case "anthropic", "claude", "messages":
            return .anthropic
        case "gemini", "google", "google_gemini", "gemini_native":
            return .gemini
        case "newapi", "new_api", "oneapi", "one_api":
            return .newAPI
        case "sub2api", "sub2_api", "sub2":
            return .sub2API
        default:
            return .auto
        }
    }
}

public enum ReasoningEffort: String, Codable, CaseIterable, Sendable {
    case none = "none"
    case low = "low"
    case medium = "medium"
    case high = "high"
    case max = "max"

    public var displayName: String {
        switch self {
        case .none: return "关闭"
        case .low: return "低 · 极速"
        case .medium: return "中 · 均衡"
        case .high: return "高 · 深度"
        case .max: return "满血 · 极限"
        }
    }
}

public struct ProviderProfile: Identifiable, Codable, Equatable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var baseURL: String
    public var apiKey: String
    public var model: String
    public var wireProtocol: WireProtocol
    public var effort: ReasoningEffort

    public init(
        id: String = UUID().uuidString,
        name: String,
        baseURL: String,
        apiKey: String = "",
        model: String,
        wireProtocol: WireProtocol = .auto,
        effort: ReasoningEffort = .high
    ) {
        self.id = id
        self.name = name
        self.baseURL = baseURL
        self.apiKey = apiKey
        self.model = model
        self.wireProtocol = wireProtocol
        self.effort = effort
    }
}

public struct ProviderPreset: Identifiable, Sendable {
    public let id: String
    public let name: String
    public let badge: String
    public let defaultBaseURL: String
    public let defaultModel: String
    public let quickModels: [String]
    public let hint: String

    public init(
        id: String,
        name: String,
        badge: String,
        defaultBaseURL: String,
        defaultModel: String,
        quickModels: [String],
        hint: String
    ) {
        self.id = id
        self.name = name
        self.badge = badge
        self.defaultBaseURL = defaultBaseURL
        self.defaultModel = defaultModel
        self.quickModels = quickModels
        self.hint = hint
    }
}

public struct ToolCallRecord: Identifiable, Codable, Equatable, Sendable {
    public var id: String
    public var name: String
    public var argumentsJSON: String

    public init(id: String, name: String, argumentsJSON: String) {
        self.id = id
        self.name = name
        self.argumentsJSON = argumentsJSON
    }
}

public struct ImageAttachment: Codable, Equatable, Sendable {
    public var mimeType: String
    public var base64Data: String

    public init(mimeType: String, base64Data: String) {
        self.mimeType = mimeType
        self.base64Data = base64Data
    }
}

public struct ChatMessage: Identifiable, Codable, Equatable, Sendable {
    public enum Role: String, Codable, Sendable {
        case system
        case user
        case assistant
        case tool
    }

    public var id: String
    public var role: Role
    public var content: String
    public var reasoning: String?
    public var toolCalls: [ToolCallRecord]
    public var toolCallID: String?
    public var toolName: String?
    public var images: [ImageAttachment]
    public var timestamp: Date

    public init(
        id: String = UUID().uuidString,
        role: Role,
        content: String,
        reasoning: String? = nil,
        toolCalls: [ToolCallRecord] = [],
        toolCallID: String? = nil,
        toolName: String? = nil,
        images: [ImageAttachment] = [],
        timestamp: Date = Date()
    ) {
        self.id = id
        self.role = role
        self.content = content
        self.reasoning = reasoning
        self.toolCalls = toolCalls
        self.toolCallID = toolCallID
        self.toolName = toolName
        self.images = images
        self.timestamp = timestamp
    }
}

public struct ToolDefinition: @unchecked Sendable {
    public let name: String
    public let description: String
    public let parameters: [String: Any]

    public init(name: String, description: String, parameters: [String: Any]) {
        self.name = name
        self.description = description
        self.parameters = parameters
    }
}

public struct UsageStats: Equatable, Sendable {
    public var inputTokens: Int
    public var outputTokens: Int
    public var cachedTokens: Int
    public var reasoningTokens: Int

    public init(inputTokens: Int = 0, outputTokens: Int = 0, cachedTokens: Int = 0, reasoningTokens: Int = 0) {
        self.inputTokens = inputTokens
        self.outputTokens = outputTokens
        self.cachedTokens = cachedTokens
        self.reasoningTokens = reasoningTokens
    }
}

public struct StreamTurnResult: Sendable {
    public var text: String
    public var reasoning: String
    public var toolCalls: [ToolCallRecord]
    public var usage: UsageStats
    public var resolvedProtocol: WireProtocol
    public var ttftMs: Int
    public var totalMs: Int

    public init(
        text: String,
        reasoning: String = "",
        toolCalls: [ToolCallRecord] = [],
        usage: UsageStats = UsageStats(),
        resolvedProtocol: WireProtocol,
        ttftMs: Int = 0,
        totalMs: Int = 0
    ) {
        self.text = text
        self.reasoning = reasoning
        self.toolCalls = toolCalls
        self.usage = usage
        self.resolvedProtocol = resolvedProtocol
        self.ttftMs = ttftMs
        self.totalMs = totalMs
    }
}

/// Thread-safe, session-scoped cache of provider continuation tokens:
/// - DeepSeek / OpenRouter `reasoning_content`
/// - Anthropic signed `thinking` & `redacted_thinking` blocks
/// - Gemini 2.5 / 3.x `thoughtSignature` values
public final class ToolReasoningStore: @unchecked Sendable {
    private let lock = NSLock()
    private var chatReasoning: [String: String] = [:]
    private var anthropicThinking: [String: [[String: Any]]] = [:]
    private var geminiSignatures: [String: String] = [:]

    public init() {}

    private func compositeKey(endpoint: String, model: String, callID: String) -> String {
        "\(endpoint.lowercased())|\(model.lowercased())|\(callID)"
    }

    public func rememberChatReasoning(endpoint: String, model: String, callIDs: [String], reasoning: String) {
        guard !reasoning.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        for id in callIDs where !id.isEmpty {
            chatReasoning[compositeKey(endpoint: endpoint, model: model, callID: id)] = reasoning
        }
    }

    public func chatReasoning(endpoint: String, model: String, callIDs: [String]) -> String? {
        lock.lock()
        defer { lock.unlock() }
        for id in callIDs {
            if let hit = chatReasoning[compositeKey(endpoint: endpoint, model: model, callID: id)] {
                return hit
            }
        }
        return nil
    }

    public func rememberAnthropicThinking(endpoint: String, model: String, callIDs: [String], blocks: [[String: Any]]) {
        guard !blocks.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        for id in callIDs where !id.isEmpty {
            anthropicThinking[compositeKey(endpoint: endpoint, model: model, callID: id)] = blocks
        }
    }

    public func anthropicThinking(endpoint: String, model: String, callIDs: [String]) -> [[String: Any]]? {
        lock.lock()
        defer { lock.unlock() }
        for id in callIDs {
            if let hit = anthropicThinking[compositeKey(endpoint: endpoint, model: model, callID: id)] {
                return hit
            }
        }
        return nil
    }

    public func rememberGeminiSignature(endpoint: String, model: String, callID: String, signature: String) {
        guard !callID.isEmpty, !signature.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        geminiSignatures[compositeKey(endpoint: endpoint, model: model, callID: callID)] = signature
    }

    public func geminiSignature(endpoint: String, model: String, callID: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return geminiSignatures[compositeKey(endpoint: endpoint, model: model, callID: callID)]
    }

    public func clear() {
        lock.lock()
        defer { lock.unlock() }
        chatReasoning.removeAll()
        anthropicThinking.removeAll()
        geminiSignatures.removeAll()
    }
}

/// Per-route 5-minute capability cache eliminating wasted 400/404/422 retry RTTs on every turn.
public final class RouteCapabilityCache: @unchecked Sendable {
    public struct Entry {
        public var fallbackWire: WireProtocol?
        public var supportsResponses: Bool = true
        public var supportsStream: Bool = true
        public var supportsStreamUsage: Bool = true
        public var supportsReasoningEffort: Bool = true
        public var supportsPromptCacheKey: Bool = true
        public var supportsMaxTokens: Bool = true
        public var supportsAnthropicCacheControl: Bool = true
        public var supportsAnthropicThinking: Bool = true
        public var anthropicMaxTokensCap: Int?
        public var supportsGeminiThinkingConfig: Bool = true
        public var updatedAt: TimeInterval

        public init(updatedAt: TimeInterval) {
            self.updatedAt = updatedAt
        }
    }

    private let lock = NSLock()
    private var entries: [String: Entry] = [:]
    private let ttlSeconds: TimeInterval
    private let clock: () -> TimeInterval

    public init(ttlSeconds: TimeInterval = 300, clock: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }) {
        self.ttlSeconds = ttlSeconds
        self.clock = clock
    }

    private func routeKey(_ profile: ProviderProfile) -> String {
        "\(profile.baseURL.lowercased())|\(profile.model.lowercased())|\(profile.wireProtocol.rawValue)|\(profile.apiKey.hashValue)"
    }

    public func entry(for profile: ProviderProfile) -> Entry {
        lock.lock()
        defer { lock.unlock() }
        let key = routeKey(profile)
        let now = clock()
        if let existing = entries[key], now - existing.updatedAt < ttlSeconds {
            return existing
        }
        return Entry(updatedAt: now)
    }

    public func update(for profile: ProviderProfile, _ mutate: (inout Entry) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        let key = routeKey(profile)
        let now = clock()
        var current = (entries[key].flatMap { now - $0.updatedAt < ttlSeconds ? $0 : nil }) ?? Entry(updatedAt: now)
        mutate(&current)
        current.updatedAt = now
        entries[key] = current
    }

    public func clear() {
        lock.lock()
        defer { lock.unlock() }
        entries.removeAll()
    }
}
