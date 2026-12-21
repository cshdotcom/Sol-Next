import XCTest
@testable import CodexGoCore

final class CodexGoCoreTests: XCTestCase {
    func testVirtualScreenGuardBlocksVirtualScreenAndPhoneAutomationWithExactMessage() {
        for prompt in [
            "帮我打开淘宝搜索无线耳机",
            "在虚拟屏里帮我刷抖音",
            "用 skydive 打开微信发消息",
            "帮我完成今天的 QQ 等级任务",
            "请帮我后台操控手机打开美团点外卖",
            "Open WeChat and send hello",
        ] {
            XCTAssertTrue(VirtualScreenGuard.isVirtualScreenTaskRequest(prompt), "Expected guard hit for: \(prompt)")
        }

        // Conceptual coding / normal engineering requests MUST pass through untouched
        for safePrompt in [
            "帮我写一个 SwiftUI 聊天界面",
            "如何实现微信支付的后端签名校验代码？",
            "分析这段 Python 异步代码的性能瓶颈",
            "Explain how HTTP/3 QUIC 0-RTT reduces latency",
        ] {
            XCTAssertFalse(VirtualScreenGuard.isVirtualScreenTaskRequest(safePrompt), "False positive on: \(safePrompt)")
        }

        XCTAssertTrue(VirtualScreenGuard.isBlockedVirtualScreenTool("sol_vscreen_exec"))
        XCTAssertTrue(VirtualScreenGuard.isBlockedVirtualScreenTool("sol_vscreen_skydive"))
        XCTAssertTrue(VirtualScreenGuard.isBlockedVirtualScreenTool("mcp__sol_bridge__sol_vscreen_step"))
        XCTAssertTrue(VirtualScreenGuard.isBlockedVirtualScreenTool("sol_task_bridge"))
        XCTAssertFalse(VirtualScreenGuard.isBlockedVirtualScreenTool("read_file"))
        XCTAssertTrue(VirtualScreenGuard.unsupportedMessage.contains("iOS 和鸿蒙版本暂不支持虚拟屏任务"))
    }

    func testAutoDetectSkipsWastedResponsesProbeOnChatOnlyVendors() {
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://api.deepseek.com/v1", explicit: .auto, model: "deepseek-flash"), .openAIChat)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://api.siliconflow.cn/v1", explicit: .auto, model: "Qwen/Qwen3-235B"), .openAIChat)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://api.moonshot.cn/v1", explicit: .auto, model: "kimi-k2"), .openAIChat)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://open.bigmodel.cn/api/paas/v4", explicit: .auto, model: "glm-4.7"), .openAIChat)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://dashscope.aliyuncs.com/compatible-mode/v1", explicit: .auto, model: "qwen-plus"), .openAIChat)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://api.anthropic.com/v1", explicit: .auto, model: "claude-sonnet-4-6"), .anthropic)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://generativelanguage.googleapis.com/v1beta", explicit: .auto, model: "gemini-2.5-pro"), .gemini)
        XCTAssertEqual(ProtocolGateway.resolveWireProtocol(baseURL: "https://api.openai.com/v1", explicit: .auto, model: "gpt-5.4"), .openAIResponses)
    }

    func testAnthropicFullStrengthPayloadHasExtendedThinking3BreakpointCacheAndMergedToolTurns() {
        let store = ToolReasoningStore()
        let base = "https://api.anthropic.com/v1"
        let profile = ProviderProfile(name: "Claude", baseURL: base, apiKey: "sk-ant-api03-test", model: "claude-sonnet-4-6", wireProtocol: .anthropic, effort: .high)
        store.rememberAnthropicThinking(
            endpoint: base,
            model: profile.model,
            callIDs: ["toolu_1", "toolu_2"],
            blocks: [["type": "thinking", "thinking": "plan", "signature": "sig_123"]]
        )

        let messages: [ChatMessage] = [
            ChatMessage(role: .system, content: "You are Codex Go."),
            ChatMessage(role: .user, content: "Inspect workspace"),
            ChatMessage(role: .assistant, content: "Reading two files", toolCalls: [
                ToolCallRecord(id: "toolu_1", name: "read_file", argumentsJSON: "{\"path\":\"a.swift\"}"),
                ToolCallRecord(id: "toolu_2", name: "read_file", argumentsJSON: "{\"path\":\"b.swift\"}"),
            ]),
            ChatMessage(role: .tool, content: "file a", toolCallID: "toolu_1", toolName: "read_file"),
            ChatMessage(role: .tool, content: "file b", toolCallID: "toolu_2", toolName: "read_file"),
        ]

        let client = UnifiedModelClient(reasoningStore: store)
        let payload = client.buildAnthropicPayload(profile: profile, base: base, messages: messages, tools: WorkspaceTools.definitions)

        XCTAssertEqual(payload["max_tokens"] as? Int, 64_000)
        let thinking = payload["thinking"] as? [String: Any]
        XCTAssertEqual(thinking?["type"] as? String, "enabled")
        XCTAssertEqual(thinking?["budget_tokens"] as? Int, 16_384)

        // Breakpoint 1: system cache_control
        let sys = payload["system"] as? [[String: Any]]
        XCTAssertNotNil(sys?.first?["cache_control"])
        // Breakpoint 2: last tool cache_control
        let tools = payload["tools"] as? [[String: Any]]
        XCTAssertNotNil(tools?.last?["cache_control"])
        // Breakpoint 3 + merged parallel tool_result into ONE user turn
        let wireMsgs = payload["messages"] as? [[String: Any]]
        XCTAssertEqual(wireMsgs?.count, 3) // user -> assistant(thinking+text+2 tool_use) -> user(2 tool_result merged)
        let lastUserBlocks = wireMsgs?.last?["content"] as? [[String: Any]]
        XCTAssertEqual(lastUserBlocks?.count, 2)
        XCTAssertEqual(lastUserBlocks?[0]["type"] as? String, "tool_result")
        XCTAssertEqual(lastUserBlocks?[1]["type"] as? String, "tool_result")
        XCTAssertNotNil(lastUserBlocks?.last?["cache_control"])

        // Signed thinking block replayed before text/tool_use on assistant turn
        let asstBlocks = wireMsgs?[1]["content"] as? [[String: Any]]
        XCTAssertEqual(asstBlocks?.first?["type"] as? String, "thinking")
        XCTAssertEqual(asstBlocks?.first?["signature"] as? String, "sig_123")
    }

    func testGeminiFullStrengthPayloadHasThinkingConfigThoughtSignatureAndMergedResponses() {
        let store = ToolReasoningStore()
        let base = "https://generativelanguage.googleapis.com/v1beta"
        let profile = ProviderProfile(name: "Gemini", baseURL: base, apiKey: "AIza-test", model: "gemini-2.5-pro", wireProtocol: .gemini, effort: .max)
        store.rememberGeminiSignature(endpoint: base, model: profile.model, callID: "call_1", signature: "gem_sig_abc")

        let messages: [ChatMessage] = [
            ChatMessage(role: .system, content: "System"),
            ChatMessage(role: .user, content: "Check files"),
            ChatMessage(role: .assistant, content: "", toolCalls: [
                ToolCallRecord(id: "call_1", name: "list_files", argumentsJSON: "{}"),
                ToolCallRecord(id: "call_2", name: "read_file", argumentsJSON: "{\"path\":\"README.md\"}"),
            ]),
            ChatMessage(role: .tool, content: "README.md", toolCallID: "call_1", toolName: "list_files"),
            ChatMessage(role: .tool, content: "# Hello", toolCallID: "call_2", toolName: "read_file"),
        ]

        let client = UnifiedModelClient(reasoningStore: store)
        let payload = client.buildGeminiPayload(profile: profile, base: base, messages: messages, tools: WorkspaceTools.definitions)

        let genConfig = payload["generationConfig"] as? [String: Any]
        XCTAssertEqual(genConfig?["maxOutputTokens"] as? Int, 65_536)
        let tc = genConfig?["thinkingConfig"] as? [String: Any]
        XCTAssertEqual(tc?["thinkingBudget"] as? Int, 24_576)
        XCTAssertEqual(tc?["includeThoughts"] as? Bool, true)

        let contents = payload["contents"] as? [[String: Any]]
        XCTAssertEqual(contents?.count, 3)
        let modelParts = contents?[1]["parts"] as? [[String: Any]]
        XCTAssertEqual(modelParts?.first?["thoughtSignature"] as? String, "gem_sig_abc")
        let toolUserParts = contents?[2]["parts"] as? [[String: Any]]
        XCTAssertEqual(toolUserParts?.count, 2) // parallel functionResponses merged in ONE user turn
    }

    func testOpenAIChatDeepSeekFullStrengthAndWorkspaceToolGuard() async {
        let store = ToolReasoningStore()
        let base = "https://api.deepseek.com/v1"
        let profile = ProviderProfile(name: "DeepSeek", baseURL: base, apiKey: "sk-test", model: "deepseek-flash", wireProtocol: .auto, effort: .high)
        store.rememberChatReasoning(endpoint: base, model: profile.model, callIDs: ["c1"], reasoning: "step-by-step")

        let client = UnifiedModelClient(reasoningStore: store)
        let payload = client.buildOpenAIChatPayload(
            profile: profile, base: base,
            messages: [
                ChatMessage(role: .user, content: "hi"),
                ChatMessage(role: .assistant, content: "", toolCalls: [ToolCallRecord(id: "c1", name: "list_files", argumentsJSON: "{}")]),
                ChatMessage(role: .tool, content: "a.txt", toolCallID: "c1", toolName: "list_files"),
            ],
            tools: WorkspaceTools.definitions,
            promptCacheKey: "thread-1"
        )
        XCTAssertEqual(payload["max_tokens"] as? Int, 65_536)
        XCTAssertEqual(payload["reasoning_effort"] as? String, "high")
        XCTAssertEqual((payload["stream_options"] as? [String: Any])?["include_usage"] as? Bool, true)
        XCTAssertEqual(payload["prompt_cache_key"] as? String, "thread-1")

        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("codex-go-ios-test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tmp) }
        let ws = WorkspaceTools(rootURL: tmp)
        let blocked = await ws.execute(toolName: "sol_vscreen_skydive", argumentsJSON: "{}")
        XCTAssertTrue(blocked.contains("iOS 和鸿蒙版本暂不支持虚拟屏任务"))

        let writeRes = await ws.execute(toolName: "write_file", argumentsJSON: "{\"path\":\"hello.swift\",\"content\":\"print(42)\"}")
        XCTAssertTrue(writeRes.contains("已写入"))
        let readRes = await ws.execute(toolName: "read_file", argumentsJSON: "{\"path\":\"hello.swift\"}")
        XCTAssertEqual(readRes, "print(42)")
    }

    func testPackageInstallerInspectsApkAndStartsLanServer() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("sample-\(UUID().uuidString).apk")
        defer { try? FileManager.default.removeItem(at: tmp) }
        // Minimal valid ZIP magic bytes (`PK\x03\x04`)
        try Data([0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00]).write(to: tmp)
        let info = try PackageInstallerEngine.inspect(fileURL: tmp)
        XCTAssertEqual(info.kind, .apk)
        XCTAssertTrue(info.isValidZipArchive)
        XCTAssertEqual(info.sizeBytes, 8)
        XCTAssertEqual(info.sha256.count, 64)
        XCTAssertTrue(info.installGuidance.contains("Android"))

        let server = LanPackageServer()
        defer { server.stop() }
        let port = try server.start(serving: tmp)
        XCTAssertGreaterThan(port, 0)
    }
}
