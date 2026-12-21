import Foundation

/// Safe on-device coding workspace tools for iOS (sandboxed inside Documents/CodexGoWorkspace).
/// Virtual-screen tools are deliberately NOT registered and explicitly rejected with
/// `iOS 和鸿蒙版本暂不支持虚拟屏任务`.
public final class WorkspaceTools: @unchecked Sendable {
    public let rootURL: URL
    private let network: CodexNetworkTurbo

    public init(rootURL: URL, network: CodexNetworkTurbo = CodexNetworkTurbo()) {
        self.rootURL = rootURL.standardizedFileURL
        self.network = network
        try? FileManager.default.createDirectory(at: self.rootURL, withIntermediateDirectories: true)
    }

    public static let definitions: [ToolDefinition] = [
        ToolDefinition(
            name: "list_files",
            description: "List files and directories inside the local Codex Go workspace.",
            parameters: [
                "type": "object",
                "properties": [
                    "path": ["type": "string", "description": "Optional relative directory path (default '.')"],
                ],
            ]
        ),
        ToolDefinition(
            name: "read_file",
            description: "Read a UTF-8 text file inside the local Codex Go workspace.",
            parameters: [
                "type": "object",
                "properties": [
                    "path": ["type": "string", "description": "Relative file path"],
                ],
                "required": ["path"],
            ]
        ),
        ToolDefinition(
            name: "write_file",
            description: "Create or overwrite a UTF-8 text file inside the local Codex Go workspace.",
            parameters: [
                "type": "object",
                "properties": [
                    "path": ["type": "string", "description": "Relative file path"],
                    "content": ["type": "string", "description": "Full text contents"],
                ],
                "required": ["path", "content"],
            ]
        ),
        ToolDefinition(
            name: "search_files",
            description: "Search for a text substring across files in the local workspace.",
            parameters: [
                "type": "object",
                "properties": [
                    "query": ["type": "string", "description": "Case-insensitive search query"],
                ],
                "required": ["query"],
            ]
        ),
        ToolDefinition(
            name: "web_fetch",
            description: "Fetch readable text from a public HTTPS URL using iOS HTTP/3 turbo transport.",
            parameters: [
                "type": "object",
                "properties": [
                    "url": ["type": "string", "description": "Public https:// URL"],
                ],
                "required": ["url"],
            ]
        ),
    ]

    public func execute(toolName: String, argumentsJSON: String) async -> String {
        if VirtualScreenGuard.isBlockedVirtualScreenTool(toolName) {
            return VirtualScreenGuard.unsupportedMessage
        }
        let args = (argumentsJSON.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
        switch toolName {
        case "list_files":
            let rel = (args["path"] as? String) ?? "."
            guard let dir = resolveSafePath(rel) else { return "错误：路径超出工作区范围。" }
            guard let items = try? FileManager.default.contentsOfDirectory(atPath: dir.path) else {
                return "目录为空或不存在：\(rel)"
            }
            return items.sorted().joined(separator: "\n").ifEmpty { "(空目录)" }

        case "read_file":
            guard let rel = args["path"] as? String, let file = resolveSafePath(rel) else {
                return "错误：路径无效或超出工作区范围。"
            }
            guard let text = try? String(contentsOf: file, encoding: .utf8) else {
                return "错误：无法读取文件 \(rel)"
            }
            return String(text.prefix(48_000))

        case "write_file":
            guard let rel = args["path"] as? String, let content = args["content"] as? String,
                  let file = resolveSafePath(rel) else {
                return "错误：路径无效或超出工作区范围。"
            }
            do {
                try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
                try content.write(to: file, atomically: true, encoding: .utf8)
                return "已写入 \(rel)（\(content.utf8.count) 字节）"
            } catch {
                return "写入失败：\(error.localizedDescription)"
            }

        case "search_files":
            guard let query = (args["query"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !query.isEmpty else { return "错误：query 不能为空。" }
            let hits = searchWorkspaceFiles(query: query)
            return hits.isEmpty ? "未找到匹配内容：\(query)" : hits.joined(separator: "\n")

        case "web_fetch":
            guard let raw = args["url"] as? String,
                  let url = URL(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
                  url.scheme?.lowercased() == "https",
                  let host = url.host?.lowercased(),
                  host != "localhost", host != "127.0.0.1", !host.hasPrefix("169.254.") else {
                return "错误：仅支持公开 HTTPS URL。"
            }
            do {
                var req = network.makeLowLatencyRequest(url: url, method: "GET")
                req.setValue("text/plain, text/html, application/json", forHTTPHeaderField: "Accept")
                let (data, resp) = try await network.session.data(for: req)
                guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                    return "请求失败：HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)"
                }
                let rawText = String(data: data.prefix(64_000), encoding: .utf8) ?? ""
                let stripped = rawText.replacingOccurrences(of: #"<[^>]+>"#, with: " ", options: .regularExpression)
                    .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
                return String(stripped.prefix(16_000))
            } catch {
                return "抓取失败：\(error.localizedDescription)"
            }

        default:
            return "未知工具：\(toolName)"
        }
    }

    private func searchWorkspaceFiles(query: String) -> [String] {
        var hits: [String] = []
        guard let enumerator = FileManager.default.enumerator(at: rootURL, includingPropertiesForKeys: [.isRegularFileKey]) else {
            return hits
        }
        while let url = enumerator.nextObject() as? URL {
            if hits.count >= 40 { break }
            guard (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true,
                  let text = try? String(contentsOf: url, encoding: .utf8) else { continue }
            let rel = url.path.replacingOccurrences(of: rootURL.path + "/", with: "")
            for (idx, line) in text.components(separatedBy: .newlines).enumerated() {
                if line.localizedCaseInsensitiveContains(query) {
                    hits.append("\(rel):\(idx + 1): \(line.prefix(160))")
                    if hits.count >= 40 { break }
                }
            }
        }
        return hits
    }

    private func resolveSafePath(_ relative: String) -> URL? {
        let clean = relative.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, !clean.contains("\0") else { return nil }
        let target = rootURL.appendingPathComponent(clean).standardizedFileURL
        let rootPath = rootURL.path.hasSuffix("/") ? rootURL.path : rootURL.path + "/"
        guard target.path == rootURL.path || target.path.hasPrefix(rootPath) else { return nil }
        return target
    }
}

private extension String {
    func ifEmpty(_ fallback: () -> String) -> String {
        isEmpty ? fallback() : self
    }
}
