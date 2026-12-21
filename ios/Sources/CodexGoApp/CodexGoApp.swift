import SwiftUI
import CodexGoCore

@main
struct CodexGoIOSApp: App {
    @StateObject private var store = AppStore()

    var body: some Scene {
        WindowGroup {
            MainTabView()
                .environmentObject(store)
        }
    }
}

struct MainTabView: View {
    @EnvironmentObject var store: AppStore

    var body: some View {
        TabView {
            ChatView()
                .tabItem {
                    Label("Codex Go", systemImage: "bolt.horizontal.circle.fill")
                }

            WorkspaceView()
                .tabItem {
                    Label("工作区", systemImage: "folder.fill")
                }

            SettingsView()
                .tabItem {
                    Label("模型与网络", systemImage: "slider.horizontal.3")
                }
        }
    }
}

struct ChatView: View {
    @EnvironmentObject var store: AppStore
    @State private var draft = ""
    @State private var showEffortMenu = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // Top live network + protocol telemetry strip
                HStack(spacing: 8) {
                    Circle()
                        .fill(store.networkStatus.isOnline ? Color.green : Color.orange)
                        .frame(width: 8, height: 8)
                    Text(store.networkStatus.summary)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Spacer()
                    if !store.lastMetricsText.isEmpty {
                        Text(store.lastMetricsText)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .background(Color(.secondarySystemBackground))

                if let err = store.errorBanner {
                    HStack {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                        Text(err)
                            .font(.footnote)
                        Spacer()
                        Button("关闭") { store.errorBanner = nil }
                            .font(.footnote)
                    }
                    .padding(10)
                    .background(Color.orange.opacity(0.12))
                }

                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 12) {
                            if store.messages.isEmpty && !store.isStreaming {
                                WelcomeCard()
                            }

                            ForEach(store.messages) { msg in
                                MessageRow(message: msg)
                                    .id(msg.id)
                            }

                            if store.isStreaming {
                                StreamingRow(
                                    reasoning: store.streamingReasoning,
                                    text: store.streamingText
                                )
                                .id("streaming-row")
                            }
                        }
                        .padding(14)
                    }
                    .onChange(of: store.streamingText) { _, _ in
                        withAnimation(.easeOut(duration: 0.12)) {
                            proxy.scrollTo("streaming-row", anchor: .bottom)
                        }
                    }
                }

                Divider()

                // Composer bar (input always enabled; never locks IME!)
                VStack(spacing: 8) {
                    HStack(spacing: 8) {
                        Menu {
                            ForEach(store.profiles) { p in
                                Button {
                                    store.activeProfileID = p.id
                                } label: {
                                    Label("\(p.name) · \(p.model)", systemImage: p.id == store.activeProfileID ? "checkmark" : "cpu")
                                }
                            }
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "cpu")
                                Text(store.activeProfile.model)
                                    .lineLimit(1)
                            }
                            .font(.caption)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Color(.tertiarySystemFill))
                            .clipShape(Capsule())
                        }

                        Menu {
                            ForEach(ReasoningEffort.allCases, id: \.self) { level in
                                Button {
                                    var updated = store.activeProfile
                                    updated.effort = level
                                    store.upsertProfile(updated)
                                } label: {
                                    Label(level.displayName, systemImage: store.activeProfile.effort == level ? "checkmark" : "brain")
                                }
                            }
                        } label: {
                            Text("推理：\(store.activeProfile.effort.displayName)")
                                .font(.caption)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color(.tertiarySystemFill))
                                .clipShape(Capsule())
                        }

                        Spacer()
                    }
                    .padding(.horizontal, 12)

                    HStack(alignment: .bottom, spacing: 8) {
                        TextField("输入代码、问题或本地文件任务…", text: $draft, axis: .vertical)
                            .lineLimit(1...5)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 9)
                            .background(Color(.secondarySystemBackground))
                            .clipShape(RoundedRectangle(cornerRadius: 16))

                        if store.isStreaming {
                            Button(action: { store.stopStreaming() }) {
                                Image(systemName: "stop.circle.fill")
                                    .font(.title2)
                                    .foregroundStyle(.red)
                            }
                        } else {
                            Button {
                                let text = draft
                                draft = ""
                                store.sendUserMessage(text)
                            } label: {
                                Image(systemName: "arrow.up.circle.fill")
                                    .font(.title2)
                                    .foregroundStyle(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .gray : .accentColor)
                            }
                            .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.bottom, 10)
                }
                .padding(.top, 8)
            }
            .navigationTitle("codex go")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        store.clearConversation()
                    } label: {
                        Image(systemName: "square.and.pencil")
                    }
                }
            }
        }
    }
}

private struct WelcomeCard: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Codex Go for iOS")
                .font(.title2.bold())
            Text("全协议极低延迟满血推理 · HTTP/3 QUIC 0-RTT + MPTCP 网络加速 · 本地代码工作区。")
                .font(.subheadline)
                .foregroundStyle(.secondary)
            HStack(spacing: 6) {
                Image(systemName: "info.circle")
                    .foregroundStyle(.blue)
                Text(VirtualScreenGuard.shortUnsupportedNotice)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.blue.opacity(0.08))
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .padding(16)
        .background(Color(.secondarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }
}

private struct MessageRow: View {
    let message: ChatMessage
    @State private var showThinking = false

    var body: some View {
        switch message.role {
        case .user:
            HStack {
                Spacer(minLength: 32)
                Text(message.content)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .background(Color.accentColor)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16))
            }
        case .assistant:
            VStack(alignment: .leading, spacing: 6) {
                if let r = message.reasoning, !r.isEmpty {
                    DisclosureGroup("思考过程（\(r.count) 字）", isExpanded: $showThinking) {
                        Text(r)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .font(.caption.bold())
                    .padding(8)
                    .background(Color(.tertiarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                }
                if !message.content.isEmpty {
                    Text(message.content)
                        .textSelection(.enabled)
                }
                if !message.toolCalls.isEmpty {
                    ForEach(message.toolCalls) { tc in
                        Label("调用工具：\(tc.name)", systemImage: "wrench.and.screwdriver")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(.secondarySystemBackground))
            .clipShape(RoundedRectangle(cornerRadius: 14))
        case .tool:
            Label("\(message.toolName ?? "tool") 返回 \(message.content.count) 字符", systemImage: "checkmark.circle.fill")
                .font(.caption)
                .foregroundStyle(.secondary)
        case .system:
            EmptyView()
        }
    }
}

private struct StreamingRow: View {
    let reasoning: String
    let text: String

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !reasoning.isEmpty {
                Text(reasoning)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Text(text.isEmpty ? "正在高速推理…" : text)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }
}
