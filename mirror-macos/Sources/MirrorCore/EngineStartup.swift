import Foundation

/// One FIFO per device. Each caller retains its original transport and verifies it inside the lane.
/// A failed initialization blocks its queued followers, but a later explicit attempt can start anew.
@MainActor
package final class EngineStartupQueue {
    private struct Lane {
        let id: UUID
        let task: Task<Bool, Never>
    }
    private var lanes: [String: Lane] = [:]
    package init() {}

    package func run(device: String, operation: @escaping @MainActor () async -> Bool) async -> Bool {
        guard !Task.isCancelled else { return false }
        let previous = lanes[device]?.task
        let id = UUID()
        let task = Task { @MainActor in
            if let previous, !(await previous.value) { return false }
            guard !Task.isCancelled else { return false }
            return await operation()
        }
        lanes[device] = Lane(id: id, task: task)
        defer { if lanes[device]?.id == id { lanes[device] = nil } }
        return await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
    }
}

/// Absence before the upload is not proof that the server has initialized. If the upload and
/// deletion fell between probes, require a new CleanUp process relative to the launch baseline.
package struct ServerHandshake {
    package struct Probe {
        package let present: Bool
        package let cleanup: Set<UInt32>
        package init?(_ output: String) {
            let parts = output.split(whereSeparator: \.isWhitespace)
            guard let first = parts.first, first == "present" || first == "absent" else { return nil }
            var pids = Set<UInt32>()
            for part in parts.dropFirst() {
                guard let pid = UInt32(part), pid > 0 else { return nil }
                pids.insert(pid)
            }
            present = first == "present"
            cleanup = pids
        }
    }
    package static func command(for phone: Phone) -> [String] {
        phone.route + ["shell", """
        [ -x /data/local/tmp ] || exit 2
        if [ -e /data/local/tmp/scrcpy-server.jar ]; then echo present; else echo absent; fi
        pidof com.genymobile.scrcpy.CleanUp 2>/dev/null || :
        """]
    }
    private let before: Set<UInt32>
    private var sawUpload = false
    package init?(baseline: Probe) {
        guard !baseline.present else { return nil }
        before = baseline.cleanup
    }
    package mutating func observe(_ probe: Probe?) -> Bool {
        guard let probe else { return false }
        if probe.present { sawUpload = true; return false }
        return sawUpload || !probe.cleanup.isSubset(of: before)
    }
}
