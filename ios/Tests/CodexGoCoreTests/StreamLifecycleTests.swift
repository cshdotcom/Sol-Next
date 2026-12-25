import XCTest
@testable import CodexGoCore
@testable import CodexGoState

private final class StreamFixture: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let url = request.url!
        let scenario = url.pathComponents[1]
        let header = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                     headerFields: ["Content-Type": "text/event-stream"])!
        client?.urlProtocol(self, didReceive: header, cacheStoragePolicy: .notAllowed)
        let delta = #"{"type":"response.output_text.delta","delta":"Hello"}"#
        let done = #"{"type":"response.completed","response":{"status":"completed"}}"#
        let failed = #"{"type":"response.failed","response":{"status":"failed"}}"#
        let tool = #"{"type":"response.output_item.added","item":{"type":"function_call","id":"item1","call_id":"a","name":"write_file","arguments":"{}"}}"#
        let frames: [String]
        switch scenario {
        case "ok": frames = [delta, done]
        case "failed": frames = [delta, failed]
        case "failedFirst": frames = [failed]
        case "truncated": frames = [delta]
        case "incomplete": frames = [delta, #"{"type":"response.incomplete"}"#]
        case "cancelled": frames = [delta, #"{"type":"response.cancelled"}"#]
        case "unfinishedTool": frames = [delta, tool, done]
        case "empty": frames = [done]
        case "chat": frames = [#"{"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}"#, "[DONE]"]
        case "chatCut": frames = [#"{"choices":[{"delta":{"content":"Hi"}}]}"#]
        case "anthropic": frames = [#"{"type":"content_block_delta","delta":{"type":"text_delta","text":"Hi"}}"#, #"{"type":"message_stop"}"#]
        case "anthropicCut": frames = [#"{"type":"content_block_delta","delta":{"type":"text_delta","text":"Hi"}}"#]
        case "gemini": frames = [#"{"candidates":[{"content":{"parts":[{"text":"Hi"}]},"finishReason":"STOP"}]}"#]
        case "geminiCut": frames = [#"{"candidates":[{"content":{"parts":[{"text":"Hi"}]}}]}"#]
        case "pending": frames = [delta]
        default: frames = []
        }
        let wire = frames.map { "data: " + $0 + "\n\n" }.joined()
        client?.urlProtocol(self, didLoad: Data(wire.utf8))
        if scenario != "pending" { client?.urlProtocolDidFinishLoading(self) }
    }

    override func stopLoading() {}
}

final class StreamLifecycleTests: XCTestCase {
    private func network() -> CodexNetworkTurbo {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [StreamFixture.self]
        return CodexNetworkTurbo(session: URLSession(configuration: config))
    }

    private func profile(_ scenario: String, _ wire: WireProtocol = .openAIResponses) -> ProviderProfile {
        ProviderProfile(name: scenario, baseURL: "https://offline.invalid/\(scenario)/v1", model: "fixture", wireProtocol: wire)
    }

    @MainActor
    private func waitFor(_ condition: () -> Bool) async throws {
        for _ in 0..<300 {
            if condition() { return }
            try await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTFail("The stream did not reach the expected state")
    }

    @MainActor
    func testOnlyFinishedTurnsEnterHistory() async throws {
        let app = AppStore(network: network(), workspaceRoot: FileManager.default.temporaryDirectory)
        for scenario in ["failed", "failedFirst", "incomplete", "cancelled", "truncated", "empty", "unfinishedTool"] {
            app.clearConversation()
            app.profiles = [profile(scenario)]
            app.sendUserMessage("Question")
            try await waitFor { !app.isStreaming }
            XCTAssertNotNil(app.errorBanner, scenario)
            XCTAssertEqual(app.messages.map(\.role), [.user], scenario)
        }
        app.profiles = [profile("ok")]
        app.sendUserMessage("Retry")
        try await waitFor { !app.isStreaming }
        XCTAssertNil(app.errorBanner)
        XCTAssertEqual(app.messages.last?.content, "Hello")
    }

    @MainActor
    func testOldCancellationCannotEndNewTurnOrRestoreClearedHistory() async throws {
        let app = AppStore(network: network(), workspaceRoot: FileManager.default.temporaryDirectory)
        app.profiles = [profile("pending")]
        app.sendUserMessage("A")
        try await waitFor { app.streamingText == "Hello" }
        app.stopStreaming()
        app.sendUserMessage("B")
        try await waitFor { app.streamingText == "Hello" }
        XCTAssertTrue(app.isStreaming)
        XCTAssertNil(app.errorBanner)
        XCTAssertEqual(app.messages.map(\.content), ["A", "B"])
        app.clearConversation()
        app.profiles = [profile("ok")]
        app.sendUserMessage("C")
        try await waitFor { !app.isStreaming }
        XCTAssertNil(app.errorBanner)
        XCTAssertEqual(app.messages.map(\.content), ["C", "Hello"])
        XCTAssertEqual(app.streamingText, "")
    }

    func testOtherProtocolsRequireTheirOwnTerminalEvent() async throws {
        let client = UnifiedModelClient(network: network())
        for (name, wire) in [("chat", WireProtocol.openAIChat), ("anthropic", .anthropic), ("gemini", .gemini)] {
            let result = try await client.streamTurn(profile: profile(name, wire), messages: [], onToken: { _ in })
            XCTAssertEqual(result.text, "Hi")
            do {
                _ = try await client.streamTurn(profile: profile(name + "Cut", wire), messages: [], onToken: { _ in })
                XCTFail("Accepted truncated \(name) stream")
            } catch ModelClientError.interrupted { }
        }
    }
}
