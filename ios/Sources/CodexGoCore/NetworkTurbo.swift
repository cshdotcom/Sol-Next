import Foundation
import Network

/// Extreme low-latency iOS mobile networking engine:
/// - HTTP/3 (QUIC 0-RTT) + HTTP/2 persistent multiplexed connections
/// - Apple Multipath TCP (`interactive` Wi-Fi + 5G handoff resilience on iOS)
/// - `responsiveData` QoS marking (Wi-Fi WMM priority queue)
/// - Live `NWPathMonitor` Wi-Fi <-> 5G <-> VPN detector with debounced TLS 1.3 pre-warming
public final class CodexNetworkTurbo: @unchecked Sendable {
    public struct TransportStatus: Equatable, Sendable {
        public var summary: String
        public var isOnline: Bool
        public var isWiFi: Bool
        public var isCellular: Bool
        public var isVPN: Bool

        public static let detecting = TransportStatus(
            summary: "检测网络…",
            isOnline: true,
            isWiFi: false,
            isCellular: false,
            isVPN: false
        )
    }

    public let session: URLSession
    private let warmSession: URLSession
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "ai.sol.codexgo.net.monitor", qos: .utility)
    private let lock = NSLock()
    private var lastPathSignature = ""
    private var lastWarmAt: TimeInterval = 0
    private var onStatusChange: ((TransportStatus) -> Void)?
    private var warmURLsProvider: (() -> [String])?
    private var started = false

    init(session: URLSession) {
        self.session = session
        self.warmSession = session
    }

    public init() {
        let config = URLSessionConfiguration.ephemeral
        config.httpMaximumConnectionsPerHost = 12
        config.timeoutIntervalForRequest = 180
        config.timeoutIntervalForResource = 300
        config.waitsForConnectivity = true
        config.allowsCellularAccess = true
        config.allowsConstrainedNetworkAccess = true
        config.allowsExpensiveNetworkAccess = true
        config.tlsMinimumSupportedProtocolVersion = .TLSv12
        config.networkServiceType = .responsiveData
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        #if os(iOS)
        config.multipathServiceType = .interactive
        #endif
        self.session = URLSession(configuration: config)

        let warmConfig = URLSessionConfiguration.ephemeral
        warmConfig.httpMaximumConnectionsPerHost = 6
        warmConfig.timeoutIntervalForRequest = 2.0
        warmConfig.timeoutIntervalForResource = 2.5
        warmConfig.networkServiceType = .responsiveData
        warmConfig.urlCache = nil
        self.warmSession = URLSession(configuration: warmConfig)
    }

    /// Creates a request configured for HTTP/3 QUIC 0-RTT & zero disk-cache latency.
    public func makeLowLatencyRequest(url: URL, method: String = "POST") -> URLRequest {
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 180)
        req.httpMethod = method
        req.networkServiceType = .responsiveData
        req.assumesHTTP3Capable = true
        return req
    }

    /// Starts live network monitoring and triggers proactive TLS 1.3 + HTTP/3 pre-warming
    /// immediately on startup and after every Wi-Fi <-> 5G / VPN switch.
    public func startMonitoring(
        warmURLsProvider: @escaping () -> [String],
        onStatusChange: @escaping (TransportStatus) -> Void
    ) {
        lock.lock()
        self.warmURLsProvider = warmURLsProvider
        self.onStatusChange = onStatusChange
        let shouldStart = !started
        started = true
        lock.unlock()

        guard shouldStart else { return }

        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let isOnline = path.status == .satisfied
            let isWiFi = path.usesInterfaceType(.wifi)
            let isCellular = path.usesInterfaceType(.cellular)
            let isVPN = path.availableInterfaces.contains { $0.type == .other }
            let label: String
            if !isOnline {
                label = "离线"
            } else if isWiFi {
                label = isVPN ? "Wi-Fi + VPN (HTTP/3 · MPTCP)" : "Wi-Fi (HTTP/3 QUIC 0-RTT)"
            } else if isCellular {
                label = isVPN ? "5G + VPN (HTTP/3 · MPTCP)" : "5G/4G (HTTP/3 连接迁移)"
            } else {
                label = "高速网络 (HTTP/3 · TLS 1.3)"
            }
            let status = TransportStatus(
                summary: label,
                isOnline: isOnline,
                isWiFi: isWiFi,
                isCellular: isCellular,
                isVPN: isVPN
            )
            let sig = "\(isOnline)|\(isWiFi)|\(isCellular)|\(isVPN)|\(path.availableInterfaces.map(\.name).joined(separator: ","))"
            self.lock.lock()
            let changed = sig != self.lastPathSignature
            self.lastPathSignature = sig
            let callback = self.onStatusChange
            self.lock.unlock()

            callback?(status)
            if isOnline && changed {
                Task.detached(priority: .utility) {
                    try? await Task.sleep(nanoseconds: 350_000_000)
                    await self.prewarmActiveEndpoints(force: false)
                }
            }
        }
        monitor.start(queue: monitorQueue)
    }

    private func claimPrewarmTargets(force: Bool) -> [String]? {
        let now = Date().timeIntervalSince1970
        lock.lock()
        defer { lock.unlock() }
        if !force && now - lastWarmAt < 10 {
            return nil
        }
        lastWarmAt = now
        return warmURLsProvider?() ?? []
    }

    /// Credential-free bounded `HEAD {baseURL}/models` pre-warming so Turn 1 hits hot TLS 1.3 / HTTP/3 sockets.
    public func prewarmActiveEndpoints(force: Bool = false) async {
        guard let rawBases = claimPrewarmTargets(force: force) else { return }

        var seenHosts = Set<String>()
        var targets: [URL] = []
        for raw in rawBases {
            if targets.count >= 4 { break }
            let normalized = ProtocolGateway.normalizeBaseURL(raw)
            guard let url = URL(string: "\(normalized)/models"),
                  url.scheme?.lowercased() == "https",
                  let host = url.host?.lowercased(),
                  host != "localhost", host != "127.0.0.1" else { continue }
            let hostPort = "\(host):\(url.port ?? 443)"
            if seenHosts.insert(hostPort).inserted {
                targets.append(url)
            }
        }
        guard !targets.isEmpty else { return }

        await withTaskGroup(of: Void.self) { group in
            for url in targets {
                group.addTask {
                    var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 2.0)
                    req.httpMethod = "HEAD"
                    req.assumesHTTP3Capable = true
                    req.networkServiceType = .responsiveData
                    _ = try? await self.session.data(for: req)
                }
            }
        }
    }

    deinit {
        monitor.cancel()
    }
}
