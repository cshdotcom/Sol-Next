import Foundation

public enum ModelClientError: Error, LocalizedError {
    case invalidEndpoint(String)
    case httpStatus(Int, String)
    case malformedStream(String)
    case emptyResponse
    case interrupted(String)

    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint(let msg): return "模型地址无效：\(msg)"
        case .httpStatus(let code, let msg): return "模型服务返回 HTTP \(code)：\(msg)"
        case .malformedStream(let msg): return "流式响应解析失败：\(msg)"
        case .emptyResponse: return "模型返回空响应"
        case .interrupted(let message): return "模型回复未完成：\(message)"
        }
    }
}

/// Ultra-low-latency, full-strength multi-protocol streaming client for iOS:
/// Supports OpenAI Responses (`/v1/responses`), OpenAI Chat Completions (`/v1/chat/completions`),
/// Anthropic Messages (`/v1/messages` with Extended Thinking + 3-breakpoint Prompt Caching + signed thinking replay),
/// Google Gemini Native (`:streamGenerateContent?alt=sse` with `thinkingConfig` + `thoughtSignature` replay),
/// and zero-wasted-RTT Auto-Detect.
public final class UnifiedModelClient: @unchecked Sendable {
    public let network: CodexNetworkTurbo
    public let capabilities: RouteCapabilityCache
    public let reasoningStore: ToolReasoningStore

    public init(
        network: CodexNetworkTurbo = CodexNetworkTurbo(),
        capabilities: RouteCapabilityCache = RouteCapabilityCache(),
        reasoningStore: ToolReasoningStore = ToolReasoningStore()
    ) {
        self.network = network
        self.capabilities = capabilities
        self.reasoningStore = reasoningStore
    }

    private func validateTurn(completed: Bool, text: String, tools: [ToolCallRecord]) throws {
        try Task.checkCancellation()
        guard completed else { throw ModelClientError.interrupted("连接提前结束") }
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !tools.isEmpty else {
            throw ModelClientError.emptyResponse
        }
        var ids: Set<String> = []
        for call in tools {
            guard !call.id.isEmpty, ids.insert(call.id).inserted, !call.name.isEmpty,
                  let args = call.argumentsJSON.data(using: .utf8),
                  (try? JSONSerialization.jsonObject(with: args)) is [String: Any] else {
                throw ModelClientError.malformedStream("工具调用不完整")
            }
        }
    }

    public func fetchModels(profile: ProviderProfile) async throws -> [String] {
        let base = ProtocolGateway.normalizeBaseURL(profile.baseURL)
        guard let url = URL(string: "\(base)/models") else {
            throw ModelClientError.invalidEndpoint(profile.baseURL)
        }
        var req = network.makeLowLatencyRequest(url: url, method: "GET")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        let key = profile.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolved = ProtocolGateway.resolveWireProtocol(baseURL: base, explicit: profile.wireProtocol, model: profile.model)
        if !key.isEmpty {
            if resolved == .gemini {
                req.setValue(key, forHTTPHeaderField: "x-goog-api-key")
            } else if resolved == .anthropic {
                req.setValue(key, forHTTPHeaderField: "x-api-key")
                req.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            } else {
                req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            }
        }
        let (data, response) = try await network.session.data(for: req)
        guard let http = response as? HTTPURLResponse else { throw ModelClientError.emptyResponse }
        guard (200...299).contains(http.statusCode) else {
            throw ModelClientError.httpStatus(http.statusCode, String(data: data.prefix(400), encoding: .utf8) ?? "")
        }
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { return [] }
        let items = (root["data"] as? [[String: Any]]) ?? (root["models"] as? [[String: Any]]) ?? []
        return items.compactMap { item -> String? in
            let raw = (item["id"] as? String) ?? (item["name"] as? String)
            return raw?.replacingOccurrences(of: "models/", with: "").trimmingCharacters(in: .whitespacesAndNewlines)
        }.filter { !$0.isEmpty }
    }

    public func streamTurn(
        profile: ProviderProfile,
        messages: [ChatMessage],
        tools: [ToolDefinition] = [],
        promptCacheKey: String? = nil,
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void = { _ in }
    ) async throws -> StreamTurnResult {
        let base = ProtocolGateway.normalizeBaseURL(profile.baseURL)
        guard !base.isEmpty else { throw ModelClientError.invalidEndpoint("Base URL 为空") }
        let cap = capabilities.entry(for: profile)
        let resolved = cap.fallbackWire ?? ProtocolGateway.resolveWireProtocol(
            baseURL: base,
            explicit: profile.wireProtocol,
            model: profile.model
        )
        let autoMode = profile.wireProtocol == .auto || profile.wireProtocol == .newAPI || profile.wireProtocol == .sub2API

        switch resolved {
        case .anthropic:
            return try await streamAnthropic(profile: profile, base: base, messages: messages, tools: tools, onToken: onToken, onReasoning: onReasoning)
        case .gemini:
            return try await streamGemini(profile: profile, base: base, messages: messages, tools: tools, onToken: onToken, onReasoning: onReasoning)
        case .openAIResponses:
            if cap.supportsResponses || !autoMode {
                do {
                    return try await streamOpenAIResponses(profile: profile, base: base, messages: messages, tools: tools, promptCacheKey: promptCacheKey, onToken: onToken, onReasoning: onReasoning)
                } catch ModelClientError.httpStatus(let code, _) where autoMode && (code == 404 || code == 405 || code == 501) {
                    capabilities.update(for: profile) { $0.supportsResponses = false }
                }
            }
            return try await streamOpenAIChatWithAutoNativeFallback(
                profile: profile, base: base, messages: messages, tools: tools,
                promptCacheKey: promptCacheKey, allowNativeFallback: autoMode,
                onToken: onToken, onReasoning: onReasoning
            )
        default:
            return try await streamOpenAIChatWithAutoNativeFallback(
                profile: profile, base: base, messages: messages, tools: tools,
                promptCacheKey: promptCacheKey, allowNativeFallback: autoMode,
                onToken: onToken, onReasoning: onReasoning
            )
        }
    }

    private func streamOpenAIChatWithAutoNativeFallback(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        promptCacheKey: String?,
        allowNativeFallback: Bool,
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void
    ) async throws -> StreamTurnResult {
        do {
            return try await streamOpenAIChat(
                profile: profile, base: base, messages: messages, tools: tools,
                promptCacheKey: promptCacheKey, onToken: onToken, onReasoning: onReasoning
            )
        } catch ModelClientError.httpStatus(let code, let body) where allowNativeFallback && (code == 404 || code == 405 || code == 501) {
            if let native = ProtocolGateway.inferNativeFallback(model: profile.model) {
                capabilities.update(for: profile) {
                    $0.fallbackWire = native
                    $0.supportsResponses = false
                }
                if native == .anthropic {
                    return try await streamAnthropic(profile: profile, base: base, messages: messages, tools: tools, onToken: onToken, onReasoning: onReasoning)
                } else {
                    return try await streamGemini(profile: profile, base: base, messages: messages, tools: tools, onToken: onToken, onReasoning: onReasoning)
                }
            }
            throw ModelClientError.httpStatus(code, body)
        }
    }

    // MARK: - 1. OpenAI Responses API (/v1/responses)

    public func buildOpenAIResponsesPayload(
        profile: ProviderProfile,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        promptCacheKey: String?,
        stream: Bool = true
    ) -> [String: Any] {
        let instructions = messages
            .filter { $0.role == .system }
            .map { $0.content.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n\n")

        var inputItems: [[String: Any]] = []
        for m in messages where m.role != .system {
            switch m.role {
            case .tool:
                inputItems.append([
                    "type": "function_call_output",
                    "call_id": m.toolCallID ?? "call_0",
                    "output": m.content,
                ])
            case .assistant:
                if !m.content.isEmpty {
                    inputItems.append(["role": "assistant", "content": m.content])
                }
                for tc in m.toolCalls {
                    inputItems.append([
                        "type": "function_call",
                        "call_id": tc.id,
                        "name": tc.name,
                        "arguments": tc.argumentsJSON.isEmpty ? "{}" : tc.argumentsJSON,
                    ])
                }
            case .user:
                if !m.images.isEmpty {
                    var parts: [[String: Any]] = []
                    if !m.content.isEmpty {
                        parts.append(["type": "input_text", "text": m.content])
                    }
                    for img in m.images {
                        parts.append([
                            "type": "input_image",
                            "image_url": "data:\(img.mimeType);base64,\(img.base64Data)",
                        ])
                    }
                    inputItems.append(["role": "user", "content": parts])
                } else {
                    inputItems.append(["role": "user", "content": m.content])
                }
            case .system:
                break
            }
        }

        var body: [String: Any] = [
            "model": profile.model,
            "stream": stream,
            "input": inputItems,
        ]
        if !instructions.isEmpty { body["instructions"] = instructions }
        if let cacheKey = promptCacheKey, !cacheKey.isEmpty { body["prompt_cache_key"] = cacheKey }
        if profile.effort != .none && ProtocolGateway.supportsChatReasoningEffort(profile.model) {
            let mapped = profile.effort == .max ? "xhigh" : profile.effort.rawValue
            body["reasoning"] = ["effort": mapped]
        }
        if !tools.isEmpty {
            body["tools"] = tools.map { tool -> [String: Any] in
                [
                    "type": "function",
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": tool.parameters,
                ]
            }
            body["parallel_tool_calls"] = true
        }
        return body
    }

    private func streamOpenAIResponses(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        promptCacheKey: String?,
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void
    ) async throws -> StreamTurnResult {
        guard let url = URL(string: "\(base)/responses") else {
            throw ModelClientError.invalidEndpoint("\(base)/responses")
        }
        let body = buildOpenAIResponsesPayload(profile: profile, messages: messages, tools: tools, promptCacheKey: promptCacheKey, stream: true)
        var req = network.makeLowLatencyRequest(url: url, method: "POST")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("text/event-stream, application/json", forHTTPHeaderField: "Accept")
        let key = profile.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        if !key.isEmpty { req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
        req.httpBody = try JSONSerialization.data(withJSONObject: body)

        let start = Date()
        var ttftMs = 0
        let (bytes, response) = try await network.session.bytes(for: req)
        guard let http = response as? HTTPURLResponse else { throw ModelClientError.emptyResponse }
        guard (200...299).contains(http.statusCode) else {
            let errText = try await collectText(from: bytes, limit: 8192)
            throw ModelClientError.httpStatus(http.statusCode, errText)
        }

        var text = ""
        var reasoning = ""
        var usage = UsageStats()
        var callByItemID: [String: (callID: String, name: String, args: String)] = [:]
        var callOrder: [String] = []
        var finishedCalls: Set<String> = []
        var completed = false

        responseLines: for try await line in bytes.lines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard trimmed.hasPrefix("data:") else { continue }
            let payload = String(trimmed.dropFirst(5)).trimmingCharacters(in: .whitespaces)
            if payload.isEmpty || payload == "[DONE]" { continue }
            guard let data = payload.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let type = obj["type"] as? String else { continue }

            switch type {
            case "response.failed", "response.incomplete", "response.cancelled", "error":
                throw ModelClientError.interrupted(type)
            case "response.output_text.delta", "response.refusal.delta":
                if let delta = obj["delta"] as? String, !delta.isEmpty {
                    if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                    text += delta
                    onToken(delta)
                }
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta":
                if let delta = obj["delta"] as? String, !delta.isEmpty {
                    if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                    reasoning += delta
                    onReasoning(delta)
                }
            case "response.output_item.added":
                if let item = obj["item"] as? [String: Any], (item["type"] as? String) == "function_call" {
                    let itemID = (item["id"] as? String) ?? UUID().uuidString
                    let callID = (item["call_id"] as? String) ?? itemID
                    let name = (item["name"] as? String) ?? ""
                    let args = (item["arguments"] as? String) ?? ""
                    if callByItemID[itemID] == nil { callOrder.append(itemID) }
                    callByItemID[itemID] = (callID, name, args)
                }
            case "response.function_call_arguments.delta":
                if let itemID = obj["item_id"] as? String, let delta = obj["delta"] as? String,
                   var entry = callByItemID[itemID] {
                    entry.args += delta
                    callByItemID[itemID] = entry
                }
            case "response.output_item.done":
                if let item = obj["item"] as? [String: Any], (item["type"] as? String) == "function_call" {
                    let itemID = (item["id"] as? String) ?? UUID().uuidString
                    let callID = (item["call_id"] as? String) ?? itemID
                    let name = (item["name"] as? String) ?? ""
                    let args = (item["arguments"] as? String) ?? callByItemID[itemID]?.args ?? ""
                    guard (item["status"] as? String ?? "completed") == "completed" else {
                        throw ModelClientError.interrupted("工具调用未完成")
                    }
                    finishedCalls.insert(itemID)
                    if callByItemID[itemID] == nil { callOrder.append(itemID) }
                    callByItemID[itemID] = (callID, name, args)
                }
            case "response.completed":
                let finalResponse = obj["response"] as? [String: Any]
                if let status = finalResponse?["status"] as? String, status != "completed" {
                    throw ModelClientError.interrupted(status)
                }
                completed = true
                if let resp = obj["response"] as? [String: Any],
                   let u = resp["usage"] as? [String: Any] {
                    usage.inputTokens = (u["input_tokens"] as? Int) ?? usage.inputTokens
                    usage.outputTokens = (u["output_tokens"] as? Int) ?? usage.outputTokens
                    if let d = u["input_tokens_details"] as? [String: Any] {
                        usage.cachedTokens = (d["cached_tokens"] as? Int) ?? usage.cachedTokens
                    }
                    if let d = u["output_tokens_details"] as? [String: Any] {
                        usage.reasoningTokens = (d["reasoning_tokens"] as? Int) ?? usage.reasoningTokens
                    }
                }
                break responseLines
            default:
                break
            }
        }

        guard finishedCalls.count == callOrder.count else {
            throw ModelClientError.interrupted("工具调用未完成")
        }
        let toolCalls = callOrder.compactMap { id -> ToolCallRecord? in
            guard let entry = callByItemID[id], !entry.name.isEmpty else { return nil }
            return ToolCallRecord(id: entry.callID, name: entry.name, argumentsJSON: entry.args.isEmpty ? "{}" : entry.args)
        }
        guard toolCalls.count == callOrder.count else { throw ModelClientError.malformedStream("缺少工具名") }
        try validateTurn(completed: completed, text: text, tools: toolCalls)
        let totalMs = max(1, Int(Date().timeIntervalSince(start) * 1000))
        return StreamTurnResult(
            text: text,
            reasoning: reasoning,
            toolCalls: toolCalls,
            usage: usage,
            resolvedProtocol: .openAIResponses,
            ttftMs: ttftMs == 0 ? totalMs : ttftMs,
            totalMs: totalMs
        )
    }

    // MARK: - 2. OpenAI Chat Completions API (/v1/chat/completions)

    public func buildOpenAIChatPayload(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        promptCacheKey: String?,
        includeEffort: Bool = true,
        includeStreamUsage: Bool = true,
        includePromptCacheKey: Bool = true,
        includeMaxTokens: Bool = true,
        stream: Bool = true
    ) -> [String: Any] {
        let isDeepSeek = ProtocolGateway.isDeepSeekTarget(model: profile.model, baseURL: base)
        let lastUserIdx = messages.lastIndex(where: { $0.role == .user }) ?? -1

        var wireMessages: [[String: Any]] = []
        for (idx, m) in messages.enumerated() {
            switch m.role {
            case .system:
                wireMessages.append(["role": "system", "content": m.content])
            case .user:
                if !m.images.isEmpty {
                    var parts: [[String: Any]] = []
                    if !m.content.isEmpty { parts.append(["type": "text", "text": m.content]) }
                    for img in m.images {
                        parts.append([
                            "type": "image_url",
                            "image_url": ["url": "data:\(img.mimeType);base64,\(img.base64Data)"],
                        ])
                    }
                    wireMessages.append(["role": "user", "content": parts])
                } else {
                    wireMessages.append(["role": "user", "content": m.content])
                }
            case .assistant:
                var msgObj: [String: Any] = ["role": "assistant", "content": m.content]
                if !m.toolCalls.isEmpty {
                    msgObj["tool_calls"] = m.toolCalls.map { tc -> [String: Any] in
                        [
                            "id": tc.id,
                            "type": "function",
                            "function": [
                                "name": tc.name,
                                "arguments": tc.argumentsJSON.isEmpty ? "{}" : tc.argumentsJSON,
                            ],
                        ]
                    }
                    if idx > lastUserIdx {
                        if let cached = reasoningStore.chatReasoning(endpoint: base, model: profile.model, callIDs: m.toolCalls.map(\.id)) {
                            msgObj["reasoning_content"] = cached
                        } else if let inlineR = m.reasoning, !inlineR.isEmpty, isDeepSeek {
                            msgObj["reasoning_content"] = inlineR
                        } else if isDeepSeek {
                            msgObj["reasoning_content"] = ""
                        }
                    }
                }
                wireMessages.append(msgObj)
            case .tool:
                var obj: [String: Any] = [
                    "role": "tool",
                    "tool_call_id": m.toolCallID ?? "call_0",
                    "content": m.content,
                ]
                if let name = m.toolName, !name.isEmpty { obj["name"] = name }
                wireMessages.append(obj)
            }
        }

        var body: [String: Any] = [
            "model": profile.model,
            "stream": stream,
            "messages": wireMessages,
        ]
        if stream && includeStreamUsage {
            body["stream_options"] = ["include_usage": true]
        }
        if includePromptCacheKey, let key = promptCacheKey, !key.isEmpty {
            body["prompt_cache_key"] = key
        }
        if includeEffort && profile.effort != .none && ProtocolGateway.supportsChatReasoningEffort(profile.model) {
            let eff = profile.effort == .max ? "high" : profile.effort.rawValue
            body["reasoning_effort"] = eff
        }
        if includeMaxTokens && isDeepSeek {
            body["max_tokens"] = 65_536
        }
        if !tools.isEmpty {
            body["tools"] = tools.map { tool -> [String: Any] in
                [
                    "type": "function",
                    "function": [
                        "name": tool.name,
                        "description": tool.description,
                        "parameters": tool.parameters,
                    ],
                ]
            }
            body["tool_choice"] = "auto"
            body["parallel_tool_calls"] = true
        }
        return body
    }

    private func streamOpenAIChat(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        promptCacheKey: String?,
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void
    ) async throws -> StreamTurnResult {
        guard let url = URL(string: "\(base)/chat/completions") else {
            throw ModelClientError.invalidEndpoint("\(base)/chat/completions")
        }
        let cap = capabilities.entry(for: profile)
        var useEffort = cap.supportsReasoningEffort
        var useStreamUsage = cap.supportsStreamUsage
        var useCacheKey = cap.supportsPromptCacheKey
        var useMaxTokens = cap.supportsMaxTokens
        var attempts = 0

        while true {
            attempts += 1
            let body = buildOpenAIChatPayload(
                profile: profile, base: base, messages: messages, tools: tools,
                promptCacheKey: promptCacheKey,
                includeEffort: useEffort, includeStreamUsage: useStreamUsage,
                includePromptCacheKey: useCacheKey, includeMaxTokens: useMaxTokens, stream: true
            )
            var req = network.makeLowLatencyRequest(url: url, method: "POST")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("text/event-stream, application/json", forHTTPHeaderField: "Accept")
            let key = profile.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
            if !key.isEmpty { req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
            req.httpBody = try JSONSerialization.data(withJSONObject: body)

            let start = Date()
            var ttftMs = 0
            let (bytes, response) = try await network.session.bytes(for: req)
            guard let http = response as? HTTPURLResponse else { throw ModelClientError.emptyResponse }

            if http.statusCode == 400 || http.statusCode == 422 {
                let errText = try await collectText(from: bytes, limit: 8192)
                let lower = errText.lowercased()
                if attempts < 4 {
                    if useStreamUsage && (lower.contains("stream_options") || lower.contains("include_usage")) {
                        useStreamUsage = false
                        capabilities.update(for: profile) { $0.supportsStreamUsage = false }
                        continue
                    }
                    if useCacheKey && lower.contains("prompt_cache_key") {
                        useCacheKey = false
                        capabilities.update(for: profile) { $0.supportsPromptCacheKey = false }
                        continue
                    }
                    if useMaxTokens && (lower.contains("max_tokens") || lower.contains("max_completion_tokens")) {
                        useMaxTokens = false
                        capabilities.update(for: profile) { $0.supportsMaxTokens = false }
                        continue
                    }
                    if useEffort && lower.contains("reasoning_effort") {
                        useEffort = false
                        capabilities.update(for: profile) { $0.supportsReasoningEffort = false }
                        continue
                    }
                }
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }
            guard (200...299).contains(http.statusCode) else {
                let errText = try await collectText(from: bytes, limit: 8192)
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }

            var text = ""
            var reasoning = ""
            var usage = UsageStats()
            var completed = false
            var tcMap: [Int: (id: String, name: String, args: String)] = [:]

            for try await line in bytes.lines {
                let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                guard trimmed.hasPrefix("data:") else { continue }
                let payload = String(trimmed.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                if payload.isEmpty { continue }
                if payload == "[DONE]" { completed = true; break }
                guard let data = payload.data(using: .utf8),
                      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { continue }

                if obj["error"] is [String: Any] { throw ModelClientError.interrupted("服务返回错误") }
                if let choice = (obj["choices"] as? [[String: Any]])?.first,
                   let reason = choice["finish_reason"] as? String, !reason.isEmpty {
                    guard ["stop","tool_calls","function_call"].contains(reason) else {
                        throw ModelClientError.interrupted(reason)
                    }
                    completed = true
                }
                if let u = obj["usage"] as? [String: Any] {
                    usage.inputTokens = (u["prompt_tokens"] as? Int) ?? usage.inputTokens
                    usage.outputTokens = (u["completion_tokens"] as? Int) ?? usage.outputTokens
                    if let d = u["prompt_tokens_details"] as? [String: Any] {
                        usage.cachedTokens = (d["cached_tokens"] as? Int) ?? usage.cachedTokens
                    } else if let hit = u["prompt_cache_hit_tokens"] as? Int {
                        usage.cachedTokens = hit
                    }
                    if let d = u["completion_tokens_details"] as? [String: Any] {
                        usage.reasoningTokens = (d["reasoning_tokens"] as? Int) ?? usage.reasoningTokens
                    }
                }
                guard let choices = obj["choices"] as? [[String: Any]], let first = choices.first,
                      let delta = first["delta"] as? [String: Any] else { continue }

                if let r = (delta["reasoning_content"] as? String) ?? (delta["reasoning"] as? String), !r.isEmpty {
                    if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                    reasoning += r
                    onReasoning(r)
                }
                if let c = delta["content"] as? String, !c.isEmpty {
                    if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                    text += c
                    onToken(c)
                }
                if let tcs = delta["tool_calls"] as? [[String: Any]] {
                    for tc in tcs {
                        let idx = (tc["index"] as? Int) ?? tcMap.count
                        var cur = tcMap[idx] ?? ("call_\(idx)", "", "")
                        if let id = tc["id"] as? String, !id.isEmpty { cur.id = id }
                        if let fn = tc["function"] as? [String: Any] {
                            if let name = fn["name"] as? String, !name.isEmpty { cur.name += name }
                            if let args = fn["arguments"] as? String { cur.args += args }
                        }
                        tcMap[idx] = cur
                    }
                }
            }

            let toolCalls = tcMap.keys.sorted().compactMap { idx -> ToolCallRecord? in
                guard let entry = tcMap[idx], !entry.name.isEmpty else { return nil }
                return ToolCallRecord(id: entry.id, name: entry.name, argumentsJSON: entry.args.isEmpty ? "{}" : entry.args)
            }
            guard toolCalls.count == tcMap.count else { throw ModelClientError.malformedStream("缺少工具名") }
            try validateTurn(completed: completed, text: text, tools: toolCalls)
            if !toolCalls.isEmpty && !reasoning.isEmpty {
                reasoningStore.rememberChatReasoning(endpoint: base, model: profile.model, callIDs: toolCalls.map(\.id), reasoning: reasoning)
            }
            let totalMs = max(1, Int(Date().timeIntervalSince(start) * 1000))
            return StreamTurnResult(
                text: text,
                reasoning: reasoning,
                toolCalls: toolCalls,
                usage: usage,
                resolvedProtocol: .openAIChat,
                ttftMs: ttftMs == 0 ? totalMs : ttftMs,
                totalMs: totalMs
            )
        }
    }

    // MARK: - 3. Anthropic Messages API (/v1/messages)

    public func buildAnthropicPayload(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        usePromptCache: Bool = true,
        allowThinking: Bool = true,
        maxTokensCapOverride: Int? = nil,
        stream: Bool = true
    ) -> [String: Any] {
        var systemParts: [String] = []
        var turns: [(role: String, blocks: [[String: Any]])] = []
        var allPriorToolTurnsSigned = true

        func appendBlock(_ role: String, _ block: [String: Any]) {
            if let last = turns.last, last.role == role {
                turns[turns.count - 1].blocks.append(block)
            } else {
                turns.append((role, [block]))
            }
        }

        for m in messages {
            switch m.role {
            case .system:
                let s = m.content.trimmingCharacters(in: .whitespacesAndNewlines)
                if !s.isEmpty { systemParts.append(s) }
            case .tool:
                let callID = m.toolCallID ?? "tool_0"
                var resultBlock: [String: Any] = [
                    "type": "tool_result",
                    "tool_use_id": callID,
                ]
                if !m.images.isEmpty {
                    var contentBlocks: [[String: Any]] = []
                    if !m.content.isEmpty { contentBlocks.append(["type": "text", "text": m.content]) }
                    for img in m.images {
                        contentBlocks.append([
                            "type": "image",
                            "source": ["type": "base64", "media_type": img.mimeType, "data": img.base64Data],
                        ])
                    }
                    resultBlock["content"] = contentBlocks
                } else {
                    resultBlock["content"] = m.content
                }
                appendBlock("user", resultBlock)
            case .assistant:
                if !m.toolCalls.isEmpty {
                    if let signed = reasoningStore.anthropicThinking(endpoint: base, model: profile.model, callIDs: m.toolCalls.map(\.id)) {
                        for blk in signed { appendBlock("assistant", blk) }
                    } else {
                        allPriorToolTurnsSigned = false
                    }
                }
                if !m.content.isEmpty {
                    appendBlock("assistant", ["type": "text", "text": m.content])
                }
                for tc in m.toolCalls {
                    let inputObj = (tc.argumentsJSON.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
                    appendBlock("assistant", [
                        "type": "tool_use",
                        "id": tc.id,
                        "name": tc.name,
                        "input": inputObj,
                    ])
                }
            case .user:
                for img in m.images {
                    appendBlock("user", [
                        "type": "image",
                        "source": ["type": "base64", "media_type": img.mimeType, "data": img.base64Data],
                    ])
                }
                if !m.content.isEmpty || m.images.isEmpty {
                    appendBlock("user", ["type": "text", "text": m.content.isEmpty ? "继续" : m.content])
                }
            }
        }

        // Anthropic schema rule: `tool_result` blocks must precede text/image blocks inside any `user` turn.
        for i in turns.indices where turns[i].role == "user" && turns[i].blocks.count > 1 {
            let results = turns[i].blocks.filter { ($0["type"] as? String) == "tool_result" }
            if !results.isEmpty && results.count < turns[i].blocks.count {
                let others = turns[i].blocks.filter { ($0["type"] as? String) != "tool_result" }
                turns[i].blocks = results + others
            }
        }
        if turns.isEmpty || turns[0].role != "user" {
            turns.insert(("user", [["type": "text", "text": "继续"]]), at: 0)
        }

        let legacyCap = ProtocolGateway.anthropicLegacyMaxTokensCap(profile.model)
        let modelSupportsThinking = ProtocolGateway.supportsAnthropicExtendedThinking(profile.model)
        var budget: Int? = nil
        if allowThinking && modelSupportsThinking && allPriorToolTurnsSigned && profile.effort != .none {
            switch profile.effort {
            case .none: budget = nil
            case .low: budget = 2_048
            case .medium: budget = 8_192
            case .high: budget = 16_384
            case .max: budget = 32_768
            }
        }
        var maxTokens = legacyCap ?? (modelSupportsThinking ? (stream ? 64_000 : 16_384) : 16_384)
        if let b = budget { maxTokens = max(maxTokens, b + 4_096) }
        if let cap = [legacyCap, maxTokensCapOverride].compactMap({ $0 }).min(), maxTokens > cap {
            maxTokens = cap
            if let b = budget {
                let maxB = cap - 1_024
                budget = maxB >= 1_024 ? min(b, maxB) : nil
            }
        }

        let ephemeral: [String: Any] = ["type": "ephemeral"]
        let lastUserIdx = (usePromptCache && turns.count >= 3) ? (turns.lastIndex(where: { $0.role == "user" }) ?? -1) : -1
        let wireMessages: [[String: Any]] = turns.enumerated().map { idx, turn in
            var blocks = turn.blocks
            if idx == lastUserIdx && !blocks.isEmpty {
                var lastBlock = blocks[blocks.count - 1]
                lastBlock["cache_control"] = ephemeral
                blocks[blocks.count - 1] = lastBlock
            }
            return ["role": turn.role, "content": blocks]
        }

        var body: [String: Any] = [
            "model": profile.model,
            "max_tokens": maxTokens,
            "stream": stream,
            "messages": wireMessages,
        ]
        if let b = budget, b >= 1_024 {
            body["thinking"] = ["type": "enabled", "budget_tokens": b]
        }
        let joinedSystem = systemParts.joined(separator: "\n\n")
        if !joinedSystem.isEmpty {
            if usePromptCache {
                body["system"] = [[
                    "type": "text",
                    "text": joinedSystem,
                    "cache_control": ephemeral,
                ]]
            } else {
                body["system"] = joinedSystem
            }
        }
        if !tools.isEmpty {
            var anthTools: [[String: Any]] = tools.map { tool in
                [
                    "name": tool.name,
                    "description": tool.description,
                    "input_schema": tool.parameters,
                ]
            }
            if usePromptCache && !anthTools.isEmpty {
                anthTools[anthTools.count - 1]["cache_control"] = ephemeral
            }
            body["tools"] = anthTools
        }
        return body
    }

    private func streamAnthropic(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void
    ) async throws -> StreamTurnResult {
        let endpoint = base.hasSuffix("/v1") ? "\(base)/messages" : "\(base)/v1/messages"
        guard let url = URL(string: endpoint) else { throw ModelClientError.invalidEndpoint(endpoint) }

        let cap = capabilities.entry(for: profile)
        var useCache = cap.supportsAnthropicCacheControl
        var useThinking = cap.supportsAnthropicThinking
        var capOverride = cap.anthropicMaxTokensCap
        let key = profile.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let isOfficial = base.lowercased().contains("api.anthropic.com") || key.lowercased().hasPrefix("sk-ant-api")
        var attempts = 0

        while true {
            attempts += 1
            let body = buildAnthropicPayload(
                profile: profile, base: base, messages: messages, tools: tools,
                usePromptCache: useCache, allowThinking: useThinking, maxTokensCapOverride: capOverride, stream: true
            )
            var req = network.makeLowLatencyRequest(url: url, method: "POST")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            req.setValue("text/event-stream, application/json", forHTTPHeaderField: "Accept")
            if !key.isEmpty {
                req.setValue(key, forHTTPHeaderField: "x-api-key")
                if !isOfficial { req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
            }
            req.httpBody = try JSONSerialization.data(withJSONObject: body)

            let start = Date()
            var ttftMs = 0
            let (bytes, response) = try await network.session.bytes(for: req)
            guard let http = response as? HTTPURLResponse else { throw ModelClientError.emptyResponse }

            if http.statusCode == 400 || http.statusCode == 422 {
                let errText = try await collectText(from: bytes, limit: 8192)
                let lower = errText.lowercased()
                if attempts < 4 {
                    if useCache && (lower.contains("cache_control") || (lower.contains("system") && lower.contains("string"))) {
                        useCache = false
                        capabilities.update(for: profile) { $0.supportsAnthropicCacheControl = false }
                        continue
                    }
                    if useThinking && (lower.contains("thinking") || lower.contains("budget_tokens")) {
                        useThinking = false
                        capabilities.update(for: profile) { $0.supportsAnthropicThinking = false }
                        continue
                    }
                    if capOverride == nil && lower.contains("max_tokens") {
                        capOverride = 8_192
                        capabilities.update(for: profile) { $0.anthropicMaxTokensCap = 8_192 }
                        continue
                    }
                }
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }
            guard (200...299).contains(http.statusCode) else {
                let errText = try await collectText(from: bytes, limit: 8192)
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }

            var text = ""
            var reasoning = ""
            var usage = UsageStats()
            var completed = false
            var currentBlockType: String?
            var currentThinkingText = ""
            var currentThinkingSig = ""
            var signedThinkingBlocks: [[String: Any]] = []
            var toolCalls: [ToolCallRecord] = []
            var activeToolID = ""
            var activeToolName = ""
            var activeToolArgs = ""

            for try await line in bytes.lines {
                let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                guard trimmed.hasPrefix("data:") else { continue }
                let payload = String(trimmed.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                if payload.isEmpty || payload == "[DONE]" { continue }
                guard let data = payload.data(using: .utf8),
                      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      let type = obj["type"] as? String else { continue }

                switch type {
                case "error":
                    throw ModelClientError.interrupted("服务返回错误")
                case "message_stop":
                    completed = true
                case "message_start":
                    if let msg = obj["message"] as? [String: Any], let u = msg["usage"] as? [String: Any] {
                        let baseIn = (u["input_tokens"] as? Int) ?? 0
                        let cacheRead = (u["cache_read_input_tokens"] as? Int) ?? 0
                        let cacheCreate = (u["cache_creation_input_tokens"] as? Int) ?? 0
                        usage.inputTokens = baseIn + cacheRead + cacheCreate
                        usage.cachedTokens = cacheRead
                    }
                case "content_block_start":
                    if let blk = obj["content_block"] as? [String: Any], let bType = blk["type"] as? String {
                        currentBlockType = bType
                        switch bType {
                        case "thinking":
                            currentThinkingText = (blk["thinking"] as? String) ?? ""
                            currentThinkingSig = (blk["signature"] as? String) ?? ""
                        case "redacted_thinking":
                            if let d = blk["data"] as? String, !d.isEmpty {
                                signedThinkingBlocks.append(["type": "redacted_thinking", "data": d])
                            }
                        case "text":
                            if let t = blk["text"] as? String, !t.isEmpty {
                                if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                                text += t
                                onToken(t)
                            }
                        case "tool_use":
                            activeToolID = (blk["id"] as? String) ?? UUID().uuidString
                            activeToolName = (blk["name"] as? String) ?? ""
                            if let initInput = blk["input"] as? [String: Any], !initInput.isEmpty,
                               let initData = try? JSONSerialization.data(withJSONObject: initInput),
                               let initStr = String(data: initData, encoding: .utf8) {
                                activeToolArgs = initStr
                            } else {
                                activeToolArgs = ""
                            }
                        default:
                            break
                        }
                    }
                case "content_block_delta":
                    if let delta = obj["delta"] as? [String: Any], let dType = delta["type"] as? String {
                        switch dType {
                        case "text_delta":
                            if let t = delta["text"] as? String, !t.isEmpty {
                                if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                                text += t
                                onToken(t)
                            }
                        case "thinking_delta":
                            if let t = delta["thinking"] as? String, !t.isEmpty {
                                if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                                currentThinkingText += t
                                reasoning += t
                                onReasoning(t)
                            }
                        case "signature_delta":
                            if let s = delta["signature"] as? String { currentThinkingSig += s }
                        case "input_json_delta":
                            if let frag = delta["partial_json"] as? String { activeToolArgs += frag }
                        default:
                            break
                        }
                    }
                case "content_block_stop":
                    if currentBlockType == "thinking" && !currentThinkingSig.isEmpty {
                        signedThinkingBlocks.append([
                            "type": "thinking",
                            "thinking": currentThinkingText,
                            "signature": currentThinkingSig,
                        ])
                    } else if currentBlockType == "tool_use" && !activeToolName.isEmpty {
                        toolCalls.append(ToolCallRecord(
                            id: activeToolID,
                            name: activeToolName,
                            argumentsJSON: activeToolArgs.isEmpty ? "{}" : activeToolArgs
                        ))
                    }
                    currentBlockType = nil
                    currentThinkingText = ""
                    currentThinkingSig = ""
                case "message_delta":
                    if let delta = obj["delta"] as? [String: Any], let reason = delta["stop_reason"] as? String,
                       ["max_tokens", "context_window_exceeded"].contains(reason) {
                        throw ModelClientError.interrupted(reason)
                    }
                    if let u = obj["usage"] as? [String: Any], let out = u["output_tokens"] as? Int {
                        usage.outputTokens = out
                    }
                default:
                    break
                }
            }

            try validateTurn(completed: completed && currentBlockType == nil, text: text, tools: toolCalls)
            if !toolCalls.isEmpty && !signedThinkingBlocks.isEmpty {
                reasoningStore.rememberAnthropicThinking(
                    endpoint: base,
                    model: profile.model,
                    callIDs: toolCalls.map(\.id),
                    blocks: signedThinkingBlocks
                )
            }
            let totalMs = max(1, Int(Date().timeIntervalSince(start) * 1000))
            return StreamTurnResult(
                text: text,
                reasoning: reasoning,
                toolCalls: toolCalls,
                usage: usage,
                resolvedProtocol: .anthropic,
                ttftMs: ttftMs == 0 ? totalMs : ttftMs,
                totalMs: totalMs
            )
        }
    }

    // MARK: - 4. Google Gemini Native API (:streamGenerateContent?alt=sse)

    public func buildGeminiPayload(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        includeThinkingConfig: Bool = true
    ) -> [String: Any] {
        var systemParts: [String] = []
        var turns: [(role: String, parts: [[String: Any]])] = []
        var callNameByID: [String: String] = [:]

        func appendPart(_ role: String, _ part: [String: Any]) {
            if let last = turns.last, last.role == role {
                turns[turns.count - 1].parts.append(part)
            } else {
                turns.append((role, [part]))
            }
        }

        for m in messages {
            switch m.role {
            case .system:
                let s = m.content.trimmingCharacters(in: .whitespacesAndNewlines)
                if !s.isEmpty { systemParts.append(s) }
            case .assistant:
                if !m.content.isEmpty {
                    appendPart("model", ["text": m.content])
                }
                for tc in m.toolCalls {
                    callNameByID[tc.id] = tc.name
                    let argsObj = (tc.argumentsJSON.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
                    var fc: [String: Any] = ["name": tc.name, "args": argsObj]
                    if !tc.id.isEmpty { fc["id"] = tc.id }
                    var part: [String: Any] = ["functionCall": fc]
                    if let sig = reasoningStore.geminiSignature(endpoint: base, model: profile.model, callID: tc.id) {
                        part["thoughtSignature"] = sig
                    }
                    appendPart("model", part)
                }
            case .tool:
                let callID = m.toolCallID ?? ""
                let fnName = m.toolName ?? callNameByID[callID] ?? "tool"
                let respObj = (m.content.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] })
                    ?? ["result": m.content.isEmpty ? "ok" : m.content]
                var fr: [String: Any] = ["name": fnName, "response": respObj]
                if !callID.isEmpty { fr["id"] = callID }
                appendPart("user", ["functionResponse": fr])
                for img in m.images {
                    appendPart("user", ["inlineData": ["mimeType": img.mimeType, "data": img.base64Data]])
                }
            case .user:
                if !m.content.isEmpty { appendPart("user", ["text": m.content]) }
                for img in m.images {
                    appendPart("user", ["inlineData": ["mimeType": img.mimeType, "data": img.base64Data]])
                }
            }
        }

        if turns.isEmpty || turns[0].role != "user" {
            turns.insert(("user", [["text": "继续"]]), at: 0)
        }

        let bare = ProtocolGateway.normalizeBareModelID(profile.model)
        let isGemini25 = bare.hasPrefix("gemini-2.5")
        let isGemini25Pro = bare.hasPrefix("gemini-2.5-pro")
        let isGemini3 = bare.hasPrefix("gemini-3")
        let isGemini3Pro = isGemini3 && bare.contains("pro")

        var genConfig: [String: Any] = [
            "maxOutputTokens": (isGemini25 || isGemini3) ? 65_536 : 8_192,
        ]
        if includeThinkingConfig && isGemini25 {
            let budget: Int
            switch profile.effort {
            case .none: budget = isGemini25Pro ? 1_024 : 0
            case .low: budget = 2_048
            case .medium: budget = 8_192
            case .high: budget = 16_384
            case .max: budget = 24_576
            }
            var tc: [String: Any] = ["thinkingBudget": budget]
            if budget > 0 { tc["includeThoughts"] = true }
            genConfig["thinkingConfig"] = tc
        } else if includeThinkingConfig && isGemini3 {
            let level: String
            switch profile.effort {
            case .none: level = isGemini3Pro ? "low" : "minimal"
            case .low: level = "low"
            case .medium: level = "medium"
            case .high, .max: level = "high"
            }
            var tc: [String: Any] = ["thinkingLevel": level]
            if level != "minimal" { tc["includeThoughts"] = true }
            genConfig["thinkingConfig"] = tc
        }

        var body: [String: Any] = [
            "contents": turns.map { ["role": $0.role, "parts": $0.parts] },
            "generationConfig": genConfig,
        ]
        let joinedSystem = systemParts.joined(separator: "\n\n")
        if !joinedSystem.isEmpty {
            body["systemInstruction"] = ["parts": [["text": joinedSystem]]]
        }
        if !tools.isEmpty {
            let decls: [[String: Any]] = tools.map { tool in
                [
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": ProtocolGateway.sanitizeGeminiSchema(tool.parameters),
                ]
            }
            body["tools"] = [["functionDeclarations": decls]]
        }
        return body
    }

    private func streamGemini(
        profile: ProviderProfile,
        base: String,
        messages: [ChatMessage],
        tools: [ToolDefinition],
        onToken: @escaping @Sendable (String) -> Void,
        onReasoning: @escaping @Sendable (String) -> Void
    ) async throws -> StreamTurnResult {
        let cleanModel = profile.model.hasPrefix("models/") ? String(profile.model.dropFirst(7)) : profile.model
        let endpoint = "\(base)/models/\(cleanModel):streamGenerateContent?alt=sse"
        guard let url = URL(string: endpoint) else { throw ModelClientError.invalidEndpoint(endpoint) }

        var useThinking = capabilities.entry(for: profile).supportsGeminiThinkingConfig
        let key = profile.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        var attempts = 0

        while true {
            attempts += 1
            let body = buildGeminiPayload(profile: profile, base: base, messages: messages, tools: tools, includeThinkingConfig: useThinking)
            var req = network.makeLowLatencyRequest(url: url, method: "POST")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("text/event-stream, application/json", forHTTPHeaderField: "Accept")
            if !key.isEmpty { req.setValue(key, forHTTPHeaderField: "x-goog-api-key") }
            req.httpBody = try JSONSerialization.data(withJSONObject: body)

            let start = Date()
            var ttftMs = 0
            let (bytes, response) = try await network.session.bytes(for: req)
            guard let http = response as? HTTPURLResponse else { throw ModelClientError.emptyResponse }

            if (http.statusCode == 400 || http.statusCode == 422) && useThinking && attempts < 2 {
                let errText = try await collectText(from: bytes, limit: 8192)
                let lower = errText.lowercased()
                if lower.contains("thinkingconfig") || lower.contains("thinkingbudget") || lower.contains("thinkinglevel") {
                    useThinking = false
                    capabilities.update(for: profile) { $0.supportsGeminiThinkingConfig = false }
                    continue
                }
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }
            guard (200...299).contains(http.statusCode) else {
                let errText = try await collectText(from: bytes, limit: 8192)
                throw ModelClientError.httpStatus(http.statusCode, errText)
            }

            var text = ""
            var reasoning = ""
            var usage = UsageStats()
            var toolCalls: [ToolCallRecord] = []
            var lastThoughtSig: String?
            var completed = false

            for try await line in bytes.lines {
                let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                guard trimmed.hasPrefix("data:") else { continue }
                let payload = String(trimmed.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                if payload.isEmpty { continue }
                guard let data = payload.data(using: .utf8),
                      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { continue }

                if obj["error"] is [String: Any] { throw ModelClientError.interrupted("服务返回错误") }
                if let candidate = (obj["candidates"] as? [[String: Any]])?.first,
                   let reason = candidate["finishReason"] as? String {
                    guard reason == "STOP" else { throw ModelClientError.interrupted(reason) }
                    completed = true
                }
                if let u = obj["usageMetadata"] as? [String: Any] {
                    usage.inputTokens = ((u["promptTokenCount"] as? Int) ?? 0) + ((u["toolUsePromptTokenCount"] as? Int) ?? 0)
                    let thoughts = (u["thoughtsTokenCount"] as? Int) ?? 0
                    usage.reasoningTokens = thoughts
                    usage.outputTokens = ((u["candidatesTokenCount"] as? Int) ?? 0) + thoughts
                    usage.cachedTokens = (u["cachedContentTokenCount"] as? Int) ?? usage.cachedTokens
                }
                guard let candidates = obj["candidates"] as? [[String: Any]],
                      let first = candidates.first,
                      let content = first["content"] as? [String: Any],
                      let parts = content["parts"] as? [[String: Any]] else { continue }

                for part in parts {
                    let sig = (part["thoughtSignature"] as? String) ?? (part["thought_signature"] as? String)
                    if let sig, !sig.isEmpty { lastThoughtSig = sig }
                    if (part["thought"] as? Bool) == true {
                        if let t = part["text"] as? String, !t.isEmpty {
                            if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                            reasoning += t
                            onReasoning(t)
                        }
                        continue
                    }
                    if let t = part["text"] as? String, !t.isEmpty {
                        if ttftMs == 0 { ttftMs = max(1, Int(Date().timeIntervalSince(start) * 1000)) }
                        text += t
                        onToken(t)
                    }
                    if let fc = part["functionCall"] as? [String: Any], let name = fc["name"] as? String, !name.isEmpty {
                        let id = (fc["id"] as? String) ?? "call_\(UUID().uuidString.prefix(8))"
                        let argsDict = (fc["args"] as? [String: Any]) ?? [:]
                        let argsData = (try? JSONSerialization.data(withJSONObject: argsObjOrEmpty(argsDict))) ?? Data("{}".utf8)
                        let argsStr = String(data: argsData, encoding: .utf8) ?? "{}"
                        if let effectiveSig = sig ?? lastThoughtSig {
                            reasoningStore.rememberGeminiSignature(endpoint: base, model: profile.model, callID: id, signature: effectiveSig)
                        }
                        toolCalls.append(ToolCallRecord(id: id, name: name, argumentsJSON: argsStr))
                    }
                }
            }

            try validateTurn(completed: completed, text: text, tools: toolCalls)
            let totalMs = max(1, Int(Date().timeIntervalSince(start) * 1000))
            return StreamTurnResult(
                text: text,
                reasoning: reasoning,
                toolCalls: toolCalls,
                usage: usage,
                resolvedProtocol: .gemini,
                ttftMs: ttftMs == 0 ? totalMs : ttftMs,
                totalMs: totalMs
            )
        }
    }

    private func argsObjOrEmpty(_ dict: [String: Any]) -> [String: Any] { dict }

    private func collectText(from bytes: URLSession.AsyncBytes, limit: Int) async throws -> String {
        var collected = Data()
        for try await byte in bytes {
            collected.append(byte)
            if collected.count >= limit { break }
        }
        return String(data: collected, encoding: .utf8) ?? ""
    }
}
