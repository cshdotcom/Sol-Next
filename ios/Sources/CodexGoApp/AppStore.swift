import Foundation
import Combine
import Security
import CodexGoCore

@MainActor
public final class AppStore: ObservableObject {
    @Published public var profiles: [ProviderProfile] = []
    @Published public var activeProfileID: String = ""
    @Published public var messages: [ChatMessage] = []
    @Published public var isStreaming: Bool = false
    @Published public var streamingText: String = ""
    @Published public var streamingReasoning: String = ""
    @Published public var lastMetricsText: String = ""
    @Published public var networkStatus: CodexNetworkTurbo.TransportStatus = .detecting
    @Published public var errorBanner: String? = nil

    public let network: CodexNetworkTurbo
    public lazy var client = UnifiedModelClient(network: network)
    public let workspace: WorkspaceTools

    private let profilesDefaultsKey = "codexgo.ios.profiles.v1"
    private let activeIDDefaultsKey = "codexgo.ios.activeProfileID.v1"
    private var activeTask: Task<Void, Never>? = nil

    private var activeRequest: UUID?
    private var activeTurn: UUID?

    init(network: CodexNetworkTurbo, workspaceRoot: URL) {
        self.network = network
        self.workspace = WorkspaceTools(rootURL: workspaceRoot, network: network)
    }

    public convenience init() {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        self.init(network: CodexNetworkTurbo(), workspaceRoot: docs.appendingPathComponent("CodexGoWorkspace"))
        loadProfiles()
        startNetworkTurbo()
    }

    public var activeProfile: ProviderProfile {
        profiles.first(where: { $0.id == activeProfileID }) ?? profiles.first ?? ProviderProfile(
            name: "DeepSeek 官方直连",
            baseURL: "https://api.deepseek.com/v1",
            apiKey: "",
            model: ProtocolGateway.deepSeekFlashModel,
            wireProtocol: .auto,
            effort: .high
        )
    }

    public func startNetworkTurbo() {
        network.startMonitoring(
            warmURLsProvider: { [weak self] in
                guard let self else { return [] }
                return self.profiles.map(\.baseURL)
            },
            onStatusChange: { [weak self] status in
                Task { @MainActor in
                    self?.networkStatus = status
                }
            }
        )
        Task.detached(priority: .utility) { [network] in
            await network.prewarmActiveEndpoints(force: true)
        }
    }

    public func sendUserMessage(_ rawText: String) {
        let text = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !isStreaming else { return }
        errorBanner = nil

        messages.append(ChatMessage(role: .user, content: text))

        // Hard guard: virtual-screen tasks are removed on iOS & HarmonyOS; explain clearly without wasting API calls.
        if VirtualScreenGuard.isVirtualScreenTaskRequest(text) {
            messages.append(ChatMessage(role: .assistant, content: VirtualScreenGuard.unsupportedMessage))
            return
        }

        let profile = activeProfile
        guard !profile.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            errorBanner = "请先在「模型设置」中配置 API Base URL 与 API Key。"
            return
        }

        isStreaming = true
        streamingText = ""
        streamingReasoning = ""

        let request = UUID()
        activeRequest = request
        activeTask = Task { [weak self] in
            guard let self else { return }
            await self.runAgentLoop(profile: profile, request: request)
        }
    }

    public func stopStreaming() {
        activeRequest = nil
        activeTurn = nil
        activeTask?.cancel()
        activeTask = nil
        streamingText = ""
        streamingReasoning = ""
        isStreaming = false
    }

    public func clearConversation() {
        stopStreaming()
        messages.removeAll()
        client.reasoningStore.clear()
        lastMetricsText = ""
        errorBanner = nil
    }

    private func runAgentLoop(profile: ProviderProfile, request: UUID) async {
        guard activeRequest == request, !Task.isCancelled else { return }
        defer {
            if activeRequest == request {
                activeTask = nil
                activeRequest = nil
                activeTurn = nil
                isStreaming = false
                streamingText = ""
                streamingReasoning = ""
            }
        }

        let systemMsg = ChatMessage(
            role: .system,
            content: """
            You are Codex Go running natively on iOS. You are a fast, full-strength AI coding & reasoning assistant with access to local sandboxed workspace tools (`list_files`, `read_file`, `write_file`, `search_files`, `web_fetch`).
            \(VirtualScreenGuard.systemPromptDirective)
            Answer directly and concisely for general questions; proactively use workspace tools when coding, analyzing files, or fetching docs.
            """
        )

        var step = 0
        let maxSteps = 8
        let threadCacheKey = "ios-\(profile.id)"

        while step < maxSteps && !Task.isCancelled {
            step += 1
            streamingText = ""
            streamingReasoning = ""
            let turnMessages = [systemMsg] + messages
            let turn = UUID()
            activeTurn = turn

            do {
                let result = try await client.streamTurn(
                    profile: profile,
                    messages: turnMessages,
                    tools: WorkspaceTools.definitions,
                    promptCacheKey: threadCacheKey,
                    onToken: { [weak self] delta in
                        Task { @MainActor in
                            guard let self, self.activeTurn == turn else { return }
                            self.streamingText += delta
                        }
                    },
                    onReasoning: { [weak self] delta in
                        Task { @MainActor in
                            guard let self, self.activeTurn == turn else { return }
                            self.streamingReasoning += delta
                        }
                    }
                )

                guard activeRequest == request, !Task.isCancelled else { return }
                activeTurn = nil
                lastMetricsText = "\(result.resolvedProtocol.displayName) · 首字 \(result.ttftMs)ms · 总计 \(result.totalMs)ms" +
                    (result.usage.cachedTokens > 0 ? " · 缓存命中 \(result.usage.cachedTokens)" : "")

                let assistant = ChatMessage(
                    role: .assistant,
                    content: result.text,
                    reasoning: result.reasoning.isEmpty ? nil : result.reasoning,
                    toolCalls: result.toolCalls
                )

                guard !result.toolCalls.isEmpty else {
                    messages.append(assistant)
                    return
                }
                guard step < maxSteps else {
                    errorBanner = "已达到本轮工具调用上限，请确认进度后继续。"
                    return
                }

                // Execute parallel tool calls concurrently
                let toolResults: [(ToolCallRecord, String)] = await withTaskGroup(of: (Int, ToolCallRecord, String).self) { group in
                    for (idx, tc) in result.toolCalls.enumerated() {
                        group.addTask { [workspace] in
                            guard !Task.isCancelled else { return (idx, tc, "") }
                            let output = await workspace.execute(toolName: tc.name, argumentsJSON: tc.argumentsJSON)
                            return (idx, tc, output)
                        }
                    }
                    var collected: [(Int, ToolCallRecord, String)] = []
                    for await item in group { collected.append(item) }
                    return collected.sorted(by: { $0.0 < $1.0 }).map { ($0.1, $0.2) }
                }

                guard activeRequest == request, !Task.isCancelled else { return }
                // Publish a complete tool exchange atomically, so cancelling cannot orphan a call.
                messages.append(assistant)
                for (tc, output) in toolResults {
                    messages.append(ChatMessage(role: .tool, content: output, toolCallID: tc.id, toolName: tc.name))
                }
            } catch is CancellationError {
                break
            } catch {
                guard activeRequest == request, !Task.isCancelled else { return }
                errorBanner = error.localizedDescription
                break
            }
        }
    }

    public func upsertProfile(_ profile: ProviderProfile) {
        if let idx = profiles.firstIndex(where: { $0.id == profile.id }) {
            profiles[idx] = profile
        } else {
            profiles.append(profile)
        }
        activeProfileID = profile.id
        saveProfiles()
        Task.detached(priority: .utility) { [network] in
            await network.prewarmActiveEndpoints(force: true)
        }
    }

    public func deleteProfile(_ id: String) {
        profiles.removeAll { $0.id == id }
        KeychainVault.delete(account: id)
        if activeProfileID == id { activeProfileID = profiles.first?.id ?? "" }
        saveProfiles()
    }

    private func loadProfiles() {
        if let data = UserDefaults.standard.data(forKey: profilesDefaultsKey),
           var decoded = try? JSONDecoder().decode([ProviderProfile].self, from: data),
           !decoded.isEmpty {
            for i in decoded.indices {
                if let secret = KeychainVault.load(account: decoded[i].id) {
                    decoded[i].apiKey = secret
                }
            }
            self.profiles = decoded
            self.activeProfileID = UserDefaults.standard.string(forKey: activeIDDefaultsKey) ?? decoded[0].id
        } else {
            let initial = ProviderProfile(
                name: "DeepSeek 官方直连",
                baseURL: "https://api.deepseek.com/v1",
                apiKey: "",
                model: ProtocolGateway.deepSeekFlashModel,
                wireProtocol: .auto,
                effort: .high
            )
            self.profiles = [initial]
            self.activeProfileID = initial.id
        }
    }

    private func saveProfiles() {
        var sanitized = profiles
        for i in sanitized.indices {
            if !sanitized[i].apiKey.isEmpty {
                KeychainVault.save(account: sanitized[i].id, secret: sanitized[i].apiKey)
            }
            sanitized[i].apiKey = ""
        }
        if let data = try? JSONEncoder().encode(sanitized) {
            UserDefaults.standard.set(data, forKey: profilesDefaultsKey)
        }
        UserDefaults.standard.set(activeProfileID, forKey: activeIDDefaultsKey)
    }
}

enum KeychainVault {
    private static let service = "ai.sol.codexgo.ios.apikeys"

    static func save(account: String, secret: String) {
        guard let data = secret.data(using: .utf8) else { return }
        delete(account: account)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(query as CFDictionary, nil)
    }

    static func load(account: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func delete(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
