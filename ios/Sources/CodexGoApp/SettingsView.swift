import SwiftUI
import UniformTypeIdentifiers
import CodexGoCore

struct WorkspaceView: View {
    @EnvironmentObject var store: AppStore
    @State private var files: [String] = []
    @State private var selectedFile: String? = nil
    @State private var fileContent: String = ""

    var body: some View {
        NavigationStack {
            List {
                if files.isEmpty {
                    ContentUnavailableView(
                        "本地代码工作区为空",
                        systemImage: "doc.text",
                        description: Text("在对话中让 Codex Go 创建或编辑代码文件，即可在此实时查看。")
                    )
                } else {
                    ForEach(files, id: \.self) { file in
                        Button {
                            selectedFile = file
                            Task {
                                fileContent = await store.workspace.execute(
                                    toolName: "read_file",
                                    argumentsJSON: "{\"path\":\"\(file)\"}"
                                )
                            }
                        } label: {
                            Label(file, systemImage: "doc.text.fill")
                        }
                    }
                }
            }
            .navigationTitle("本地工作区")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(action: refresh) {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
            .onAppear(perform: refresh)
            .sheet(item: Binding(
                get: { selectedFile.map(FileSelection.init) },
                set: { selectedFile = $0?.path }
            )) { item in
                NavigationStack {
                    ScrollView {
                        Text(fileContent)
                            .font(.system(.footnote, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding()
                            .textSelection(.enabled)
                    }
                    .navigationTitle(item.path)
                    .toolbar {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("完成") { selectedFile = nil }
                        }
                    }
                }
            }
        }
    }

    private func refresh() {
        Task {
            let listed = await store.workspace.execute(toolName: "list_files", argumentsJSON: "{}")
            files = listed == "(空目录)" ? [] : listed.components(separatedBy: .newlines).filter { !$0.isEmpty }
        }
    }
}

private struct FileSelection: Identifiable {
    let path: String
    var id: String { path }
}

struct SettingsView: View {
    @EnvironmentObject var store: AppStore
    @State private var editing: ProviderProfile = ProviderProfile(
        name: "DeepSeek 官方直连",
        baseURL: "https://api.deepseek.com/v1",
        apiKey: "",
        model: ProtocolGateway.deepSeekFlashModel,
        wireProtocol: .auto,
        effort: .high
    )
    @State private var importText = ""
    @State private var probeStatus = ""
    @State private var showApkPicker = false
    @State private var inspectedPackage: PackageInspection? = nil
    @State private var lanServer = LanPackageServer()
    @State private var lanServerPort: UInt16 = 0
    @State private var apkStatus = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("网络通信引擎") {
                    LabeledContent("当前链路", value: store.networkStatus.summary)
                    Button("立即预热 TLS 1.3 / HTTP/3 连接") {
                        Task {
                            await store.network.prewarmActiveEndpoints(force: true)
                            probeStatus = "已预热当前配置服务商的 TLS 1.3 / HTTP/3 通道"
                        }
                    }
                }

                Section("快捷预设（自动识别最佳协议）") {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(ProtocolGateway.presets) { preset in
                                Button {
                                    editing.name = preset.name
                                    editing.baseURL = preset.defaultBaseURL
                                    editing.model = preset.defaultModel
                                    editing.wireProtocol = .auto
                                } label: {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(preset.name).font(.caption.bold())
                                        Text(preset.badge).font(.caption2).foregroundStyle(.secondary)
                                    }
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 6)
                                    .background(Color(.tertiarySystemFill))
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }

                Section("当前模型配置") {
                    TextField("名称", text: $editing.name)
                    TextField("API Base URL", text: $editing.baseURL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("API Key（安全保存在 iOS Keychain）", text: $editing.apiKey)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("模型 ID", text: $editing.model)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Picker("协议模式", selection: $editing.wireProtocol) {
                        ForEach(WireProtocol.allCases, id: \.self) { proto in
                            Text(proto.displayName).tag(proto)
                        }
                    }
                    Picker("默认推理强度", selection: $editing.effort) {
                        ForEach(ReasoningEffort.allCases, id: \.self) { level in
                            Text(level.displayName).tag(level)
                        }
                    }
                    Button("保存并启用") {
                        store.upsertProfile(editing)
                        probeStatus = "已保存并激活 \(editing.model)（\(editing.wireProtocol.displayName)）"
                    }
                    .buttonStyle(.borderedProminent)
                    if !probeStatus.isEmpty {
                        Text(probeStatus).font(.caption).foregroundStyle(.secondary)
                    }
                }

                Section("一键导入（ccswitch:// 或 JSON）") {
                    TextField("粘贴 ccswitch://v1/import?... 或 JSON", text: $importText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("解析并导入") {
                        if let imported = ProtocolGateway.parseImport(importText) {
                            editing = imported
                            store.upsertProfile(imported)
                            importText = ""
                            probeStatus = "已导入：\(imported.name) · \(imported.model)"
                        } else {
                            probeStatus = "导入内容格式无法识别"
                        }
                    }
                }

                Section("安装包校验与局域网一键安装器") {
                    Text("选择本地 .apk / .hap / .ipa 安装包进行完整性校验（ZIP/SHA-256），或开启局域网高速安装服务，供同 Wi-Fi 下的 Android / 鸿蒙设备扫码/点开链接一键直接安装。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Button("选择本地安装包 (.apk / .hap / .ipa)") {
                        showApkPicker = true
                    }
                    if let pkg = inspectedPackage {
                        LabeledContent("文件", value: pkg.fileName)
                        LabeledContent("类型", value: pkg.kind.rawValue)
                        LabeledContent("完整性", value: pkg.isValidZipArchive ? "有效 ZIP/APK 归档" : "非标准 ZIP")
                        LabeledContent("SHA-256", value: String(pkg.sha256.prefix(16)) + "…")
                        Text(pkg.installGuidance)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        if lanServerPort > 0 {
                            let hostIP = PackageInstallerEngine.localWiFiIPv4Address() ?? "本机局域网IP"
                            Text("局域网一键安装链接：http://\(hostIP):\(lanServerPort)/\(pkg.fileName)\n同 Wi-Fi 下的 Android / 鸿蒙设备打开即可直接下载安装。")
                                .font(.caption)
                                .foregroundStyle(.green)
                                .textSelection(.enabled)
                            Button("停止局域网安装服务", role: .destructive) {
                                lanServer.stop()
                                lanServerPort = 0
                            }
                        }
                    }
                    if !apkStatus.isEmpty {
                        Text(apkStatus).font(.caption).foregroundStyle(.orange)
                    }
                }

                Section("平台说明与社区") {
                    Text(VirtualScreenGuard.shortUnsupportedNotice)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Link("⭐ 给作者点个 GitHub Star", destination: URL(string: "https://github.com/chongyangzhang92-hub/codex-go")!)
                    Link("💬 加入 X 用户交流群", destination: URL(string: "https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l")!)
                }
            }
            .navigationTitle("模型与网络")
            .onAppear {
                editing = store.activeProfile
            }
            .fileImporter(
                isPresented: $showApkPicker,
                allowedContentTypes: [.data, .archive, .zip],
                allowsMultipleSelection: false
            ) { result in
                switch result {
                case .success(let urls):
                    guard let url = urls.first else { return }
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    do {
                        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("CodexGoPackages", isDirectory: true)
                        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
                        let localCopy = tmpDir.appendingPathComponent(url.lastPathComponent)
                        try? FileManager.default.removeItem(at: localCopy)
                        try FileManager.default.copyItem(at: url, to: localCopy)
                        inspectedPackage = try PackageInstallerEngine.inspect(fileURL: localCopy)
                        lanServerPort = try lanServer.start(serving: localCopy)
                        apkStatus = ""
                    } catch {
                        apkStatus = "解析安装包失败：\(error.localizedDescription)"
                    }
                case .failure(let err):
                    apkStatus = "选择文件失败：\(err.localizedDescription)"
                }
            }
        }
    }
}
