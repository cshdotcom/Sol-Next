import Foundation

public struct Phone: Identifiable, Hashable, Sendable {
    public let serial, state, name, transport: String
    public var id: String { serial }
    public var ready: Bool { state == "device" && !transport.isEmpty }
    public var link: String {
        if serial.hasPrefix("emulator-") { return "AVD" }
        if serial.contains(":") || serial.contains("_adb-tls-") { return "Wi-Fi" }
        return "USB"
    }
    public var route: [String] { ["-t",transport] }
    public static func list(_ report:String) -> [Phone] {
        var seen = Set<String>()
        var collisions = Set<String>()
        let candidates:[Phone] = report.split(whereSeparator:\.isNewline).compactMap { row in
            let columns = row.split(whereSeparator:\.isWhitespace).map(String.init)
            guard columns.count >= 2, ["device","offline","unauthorized","authorizing","no","recovery","bootloader"].contains(columns[1]) else { return nil }
            guard seen.insert(columns[0]).inserted else { collisions.insert(columns[0]);return nil }
            let get: (String) -> String? = { prefix in
                columns.dropFirst(2).first { $0.hasPrefix(prefix) }.map { String($0.dropFirst(prefix.count)) }
            }
            let display = get("model:")?.replacingOccurrences(of:"_",with:" ") ?? columns[0]
            let t = get("transport_id:").flatMap(UInt64.init).flatMap { $0>0 ? String($0) : nil } ?? ""
            return Phone(serial:columns[0], state:columns[1], name:display, transport:t)
        }
        return candidates.filter { !collisions.contains($0.serial) }
    }
}

public struct Screen: Hashable, Identifiable, Sendable {
    public let id: Int
    public let label: String
    public static let main = Screen(id:0,label:"手机主屏")
    public static func owned(_ raw:String) -> [Screen] {
        var unique = Set<Int>()
        let pattern = #/^\s*Display id (\d+): DisplayInfo\{"(sol-next-(?:harmony-)?bg(?:-\d+)?)", displayId (\d+)"?,/#
        return raw.split(whereSeparator:\.isNewline).compactMap { line in
            guard let m = line.firstMatch(of:pattern), m.1 == m.3, let id = Int(m.1), id>0,
                !line.contains("isValid=false") else { return nil }
            if let owner = line.firstMatch(of:#/, owner ([^ ,]+)/#) {
                guard ["com.android.shell","ai.sol.next","ai.sol.next.beta","ai.sol.next.coretest"].contains(String(owner.1)) else { return nil }
            }
            guard unique.insert(id).inserted else {return nil}
            return Screen(id:id, label:String(m.2))
        }.sorted { $0.id < $1.id }
    }
}

public enum Panel: String, CaseIterable, Sendable {
    case desk, screens, results, followups, codex, duty
    public var title:String {
        switch self {
        case .desk: "任务进度"
        case .screens: "多屏工作台"
        case .results: "成果与版本"
        case .followups: "等待跟进"
        case .codex: "任务规划"
        case .duty: "消息值守"
        }
    }
    public var icon:String {
        switch self {
        case .desk: "checklist"
        case .screens: "rectangle.split.2x2"
        case .results: "doc.on.doc"
        case .followups: "clock.badge.checkmark"
        case .codex: "point.3.connected.trianglepath.dotted"
        case .duty: "tray.full"
        }
    }
    public func arguments(_ phone:Phone) -> [String] {
        phone.route + ["shell","am","start","-W","--display","0","-n","ai.sol.next/ai.sol.next.canvas.SolCanvasActivity","--es","sol_mirror_panel",rawValue]
    }
}

public enum Mode:Int,CaseIterable,Sendable {
    case breeze=0, desk, detail
    public var name: String { ["节能","均衡","细节"][rawValue] }
    public var fps: Int { [30,45,60][rawValue] }
    public var edge: Int { [896,1440,2160][rawValue] }
    public var bitrate:String { ["3M","8M","16M"][rawValue] }
}
public struct Profile: Sendable {
    public var mode = Mode.desk
    public var screenOff = false, clipboard = false, uhid = false, readOnly = false, sound = false, pin = false
    public init(){}
    public func stream(phone:Phone,screen:Screen,record:String?=nil) -> [String] {
        let passive = screen.id != 0 || readOnly
        let title = screen.id == 0 ? "主屏" : "虚拟屏 \(screen.id)"
        var args = ["--serial=\(phone.serial)","--display-id=\(screen.id)",
                    "--video-codec=h264", "--max-size=\(mode.edge)","--max-fps=\(mode.fps)","--video-bit-rate=\(mode.bitrate)",
                    "--window-title=Sol Next · \(phone.name) · \(phone.serial.suffix(6)) · \(title)\(passive ? " · 观察" : "")",
                    "--window-height=692","--no-power-on"]
        if !sound || passive { args.append("--no-audio") }
        if pin { args.append("--always-on-top") }
        if !clipboard || passive { args.append("--no-clipboard-autosync") }
        if passive {
            args.append("--no-control")
        } else {
            args += ["--mouse-bind=bhsn","--shortcut-mod=lalt,lsuper","--stay-awake"]
            if screenOff { args.append("--turn-screen-off") }
            if uhid { args.append("--keyboard=uhid") }
        }
        if let record { args.append("--record=\(record)") }
        return args
    }
}
public enum Network {
    public static func endpoint(_ raw:String) -> String? {
        let text = raw.trimmingCharacters(in:.whitespacesAndNewlines)
        let parts = text.split(separator:":",omittingEmptySubsequences:false)
        guard parts.count == 2, parts[1].allSatisfy({$0.isASCII && $0.isNumber}), let port=UInt16(parts[1]),port>0 else { return nil }
        let bytes=parts[0].split(separator:".",omittingEmptySubsequences:false)
        guard bytes.count == 4, bytes.allSatisfy({ UInt8($0) != nil && $0.allSatisfy(\.isNumber) }) else { return nil }
        return bytes.map { String(UInt8($0)!) }.joined(separator:".")+":\(port)"
    }
}
