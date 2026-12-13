import XCTest
@testable import MirrorCore

/// All fixtures are synthetic. Neither ADB, scrcpy nor any physical device is used.
final class RouteTests: XCTestCase {
    private func makePhone(_ serial: String = "lab-ABC123", transport: String = "73") throws -> Phone {
        try XCTUnwrap(Phone.list("\(serial) device model:Test_Phone transport_id:\(transport)").first)
    }

    // Some Android versions add a stray quote after displayId. The labels' suffixes are
    // independent of the assigned display number and must not be used as routing IDs.
    private func display(
        _ id: Int,
        _ label: String = "sol-next-bg",
        reported: String? = nil,
        owner: String? = "com.android.shell",
        quoted: Bool = true,
        valid: Bool = true
    ) -> String {
        let suffix = quoted ? "\"" : ""
        let ownerField = owner.map { ", owner \($0) (uid 12345)" } ?? ""
        return "  Display id \(id): DisplayInfo{\"\(label)\", displayId \(reported ?? String(id))\(suffix), displayGroupId 0, FLAG_TRUSTED\(ownerField)}, isValid=\(valid)"
    }

    func testAdbReportDistinguishesSimultaneousDevicesAndTransportKinds() {
        let rows = [
            "* daemon started successfully *",
            "List of devices attached",
            "lab-A\tdevice   product:sample  model:Fold_Test_One   transport_id:37",
            "192.0.2.20:47001 device transport_id:18 model:WiFi_Test",
            "adb-lab._adb-tls-connect._tcp device transport_id:25",
            "emulator-6060  device model:Virtual_Test transport_id:42",
            "unknown diagnostics ignored",
            "truncated",
            ""
        ]
        let devices = Phone.list(rows.joined(separator: "\r\n"))
        XCTAssertEqual(devices.map(\.serial), ["lab-A", "192.0.2.20:47001", "adb-lab._adb-tls-connect._tcp", "emulator-6060"])
        XCTAssertEqual(devices.map(\.name), ["Fold Test One", "WiFi Test", "adb-lab._adb-tls-connect._tcp", "Virtual Test"])
        XCTAssertEqual(devices.map(\.link), ["USB", "Wi-Fi", "Wi-Fi", "AVD"])
        XCTAssertEqual(devices.map(\.route), [["-t", "37"], ["-t", "18"], ["-t", "25"], ["-t", "42"]])
        XCTAssertTrue(devices.allSatisfy { $0.id == $0.serial && $0.ready })
        XCTAssertTrue(Phone.list("\n\t\r\n").isEmpty)
    }

    func testNonReadyDevicesRemainVisibleButCannotBeUsed() {
        let states = ["offline", "unauthorized", "authorizing", "no", "recovery", "bootloader"]
        let rows = states.enumerated().map { index, state in
            "sample-\(index) \(state) permissions transport_id:\(index + 1)"
        }
        let devices = Phone.list(rows.joined(separator: "\n"))
        XCTAssertEqual(devices.map(\.state), states)
        XCTAssertFalse(devices.contains(where: \.ready))
        XCTAssertTrue(Phone.list("unlisted disconnected transport_id:4").isEmpty)
    }

    func testMissingZeroMalformedAndOverflowTransportNeverBecomeReady() throws {
        for field in ["", "transport_id:", "transport_id:0", "transport_id:-3",
                      "transport_id:7x", "transport_id:18446744073709551616", "other_transport_id:12"] {
            let device = try XCTUnwrap(Phone.list("demo device model:Lab \(field)").first)
            XCTAssertFalse(device.ready, field)
        }
        let canonical = try makePhone(transport: "00042")
        XCTAssertTrue(canonical.ready)
        XCTAssertEqual(canonical.route, ["-t", "42"])
        let largest = try makePhone(transport: String(UInt64.max))
        XCTAssertEqual(largest.route, ["-t", String(UInt64.max)])
    }

    func testConflictingSerialIsExcludedRegardlessOfOrderOrRepeatedRows() {
        let a = "collision device model:Same_Name transport_id:21"
        let b = "collision device model:Same_Name transport_id:22"
        let good = "separate device model:Same_Name transport_id:31"
        for rows in [[a, good, b], [b, a, good], [a, b, good, a]] {
            let devices = Phone.list(rows.joined(separator: "\n"))
            XCTAssertEqual(devices.map(\.id), ["separate"])
            XCTAssertEqual(devices.map(\.route), [["-t", "31"]])
        }
    }

    func testReconnectionWithNewTransportInvalidatesPreviousDeviceValue() throws {
        let before = try makePhone(transport: "41")
        let now = try makePhone(transport: "42")
        XCTAssertEqual(before.id, now.id)
        XCTAssertNotEqual(before, now)
        XCTAssertFalse([now].contains(before))
        XCTAssertEqual(Set([before, now]).count, 2)
        XCTAssertEqual(Array(Panel.screens.arguments(now).prefix(2)), ["-t", "42"])
    }

    func testOnlyRecognizedVirtualDisplaysAreReturnedSortedAndDeduplicated() {
        let lines = [
            "Displays:",
            display(40, "sol-next-harmony-bg-46", owner: "ai.sol.next.beta"),
            display(7, "sol-next-bg-345", owner: "com.android.shell"),
            display(13, "sol-next-bg", owner: "ai.sol.next.coretest", quoted: false),
            display(2, "sol-next-harmony-bg", owner: "ai.sol.next"),
            display(9, "sol-next-bg-79", owner: nil, quoted: false),
            display(7, "sol-next-bg-345", owner: "com.android.shell")
        ]
        let screens = Screen.owned(lines.joined(separator: "\r\n"))
        XCTAssertEqual(screens.map(\.id), [2, 7, 9, 13, 40])
        XCTAssertEqual(screens.map(\.label), ["sol-next-harmony-bg", "sol-next-bg-345", "sol-next-bg-79",
                                             "sol-next-bg", "sol-next-harmony-bg-46"])
        XCTAssertEqual(Screen.main.id, 0)
        XCTAssertEqual(Screen.main.label, "手机主屏")
        XCTAssertFalse(screens.contains(.main))
    }

    func testRejectsMainNegativeMismatchedInvalidAndForeignScreens() {
        let rejected = [
            display(0), display(-3), display(17, reported: "9"), display(4, valid: false),
            display(5, owner: "other.app"), display(6, owner: "ai.sol.next.fake"),
            display(7, owner: "not.ai.sol.next"), display(8, owner: "com.android.shell.fake"),
            "trace: " + display(12),
            "Display id 10: DisplayInfo{\"Public display\", displayId 10, owner ai.sol.next (uid 12345)}, isValid=true",
            "Display id 9223372036854775808: DisplayInfo{\"sol-next-bg\", displayId 9223372036854775808, displayGroupId 0}"
        ]
        for line in rejected {
            XCTAssertTrue(Screen.owned(line).isEmpty, line)
        }
        // A rejected row must not reserve the ID and obscure the later genuine report.
        let valid = display(5, "sol-next-bg-87")
        XCTAssertEqual(Screen.owned((rejected + [valid]).joined(separator: "\n")).map(\.id), [5])
    }

    func testRejectsLookalikeNamesAndPartialNumericMatches() {
        let labels = ["", "sol-next", "sol-next-bg-", "sol-next-bg-foo", "Sol-Next-bg-3",
                      "sol-next-bg-extra-12", "not-sol-next-bg", "sol-next-bg-9 (copy)",
                      "sol-next-harmony-bg-1-2", "sol-next-bg-1 ", "sol-next-bg\"suffix"]
        for label in labels {
            XCTAssertTrue(Screen.owned(display(7, label)).isEmpty, label)
        }
        for badID in ["7junk", "7.4", "7 8", "7:0", "7\"\"", "7/8"] {
            XCTAssertTrue(Screen.owned(display(7, reported: badID, quoted: false)).isEmpty, badID)
        }
        XCTAssertTrue(Screen.owned("Display id 7: DisplayInfo{\"sol-next-bg\", displayId 7").isEmpty)
    }

    func testDisplayIDReuseWithDifferentLabelIsNotTheSameTarget() throws {
        let previous = try XCTUnwrap(Screen.owned(display(11, "sol-next-bg-230")).first)
        let replaced = Screen.owned(display(11, "sol-next-bg-231"))
        XCTAssertEqual(replaced.first?.id, previous.id)
        XCTAssertFalse(replaced.contains(previous))
        XCTAssertEqual(Set(replaced + [previous]).count, 2)
    }

    func testEveryPanelTargetsOnlyTheSelectedTransportAndMainDisplay() throws {
        let panels: [(Panel, String, String, String)] = [
            (.desk, "desk", "任务进度", "checklist"),
            (.screens, "screens", "多屏工作台", "rectangle.split.2x2"),
            (.results, "results", "成果与版本", "doc.on.doc"),
            (.followups, "followups", "等待跟进", "clock.badge.checkmark"),
            (.codex, "codex", "任务规划", "point.3.connected.trianglepath.dotted"),
            (.duty, "duty", "消息值守", "tray.full")
        ]
        XCTAssertEqual(Panel.allCases.map(\.rawValue), panels.map { $0.1 })
        let targets = [try makePhone("target-one", transport: "92"), try makePhone("target-two", transport: "93")]
        for (panel, key, title, icon) in panels {
            XCTAssertEqual(panel.title, title)
            XCTAssertEqual(panel.icon, icon)
            for target in targets {
                XCTAssertEqual(panel.arguments(target), [
                    "-t", target.transport, "shell", "am", "start", "-W", "--display", "0", "-n",
                    "ai.sol.next/ai.sol.next.canvas.SolCanvasActivity", "--es", "sol_mirror_panel", key
                ])
            }
        }
    }

    func testQualityPresetsAndDefaultControlArguments() throws {
        let modes: [(Mode, String, Int, Int, String)] = [
            (.breeze, "节能", 30, 896, "3M"), (.desk, "均衡", 45, 1440, "8M"), (.detail, "细节", 60, 2160, "16M")
        ]
        let phone = try makePhone()
        XCTAssertEqual(Mode.allCases.map(\.rawValue), [0, 1, 2])
        XCTAssertEqual(Profile().mode, .desk)
        for (mode, name, fps, edge, bitrate) in modes {
            var profile = Profile()
            profile.mode = mode
            XCTAssertEqual(mode.name, name)
            XCTAssertEqual(mode.fps, fps)
            XCTAssertEqual(mode.edge, edge)
            XCTAssertEqual(mode.bitrate, bitrate)
            let args = profile.stream(phone: phone, screen: .main)
            XCTAssertEqual(args, [
                "--serial=lab-ABC123", "--display-id=0", "--video-codec=h264", "--max-size=\(edge)",
                "--max-fps=\(fps)", "--video-bit-rate=\(bitrate)",
                "--window-title=Sol Next · Test Phone · ABC123 · 主屏", "--window-height=692",
                "--no-power-on", "--no-audio", "--no-clipboard-autosync",
                "--mouse-bind=bhsn", "--shortcut-mod=lalt,lsuper", "--stay-awake"
            ])
            XCTAssertFalse(args.contains { $0.hasPrefix("--record=") })
        }
    }

    func testObservationAlwaysSuppressesControlAudioKeyboardAndClipboard() throws {
        let phone = try makePhone("lab")
        let virtual = try XCTUnwrap(Screen.owned(display(10, "sol-next-bg-77")).first)
        let filename = "示例 录制 (A=B).mkv"
        for (target, readOnly) in [(Screen.main, true), (virtual, false), (virtual, true)] {
            var profile = Profile()
            profile.readOnly = readOnly
            profile.screenOff = true
            profile.clipboard = true
            profile.uhid = true
            profile.sound = true
            profile.pin = true
            let args = profile.stream(phone: phone, screen: target, record: filename)
            XCTAssertEqual(args.filter { $0.hasPrefix("--serial=") }, ["--serial=lab"])
            XCTAssertEqual(args.filter { $0.hasPrefix("--display-id=") }, ["--display-id=\(target.id)"])
            XCTAssertEqual(args.filter { $0.hasPrefix("--record=") }, ["--record=\(filename)"])
            let title = target.id == 0 ? "主屏" : "虚拟屏 10"
            XCTAssertTrue(args.contains("--window-title=Sol Next · Test Phone · lab · \(title) · 观察"))
            for flag in ["--no-control", "--no-clipboard-autosync", "--no-audio", "--no-power-on", "--always-on-top"] {
                XCTAssertEqual(args.filter { $0 == flag }.count, 1, flag)
            }
            for prefix in ["--keyboard=", "--mouse-bind=", "--shortcut-mod=", "--stay-awake", "--turn-screen-off"] {
                XCTAssertFalse(args.contains { $0.hasPrefix(prefix) }, prefix)
            }
        }
    }

    func testActiveMainOptionsAreIndependentAndRecordingRemainsOneArgument() throws {
        let phone = try makePhone()
        let record = "sample --no-control recording.mp4"
        for mask in 0..<32 {
            var config = Profile()
            config.clipboard = (mask & 1) != 0
            config.uhid = (mask & 2) != 0
            config.screenOff = (mask & 4) != 0
            config.sound = (mask & 8) != 0
            config.pin = (mask & 16) != 0
            let args = config.stream(phone: phone, screen: .main, record: record)
            XCTAssertEqual(args.filter { $0.hasPrefix("--record=") }, ["--record=\(record)"])
            XCTAssertFalse(args.contains("--no-control"))
            XCTAssertEqual(args.contains("--no-clipboard-autosync"), !config.clipboard)
            XCTAssertEqual(args.contains("--keyboard=uhid"), config.uhid)
            XCTAssertEqual(args.contains("--turn-screen-off"), config.screenOff)
            XCTAssertEqual(args.contains("--no-audio"), !config.sound)
            XCTAssertEqual(args.contains("--always-on-top"), config.pin)
            XCTAssertTrue(args.contains("--stay-awake"))
        }
    }

    func testNetworkEndpointAcceptsOnlyCompleteDecimalIPv4AndPort() {
        XCTAssertEqual(Network.endpoint(" \t192.0.2.18:1\r\n"), "192.0.2.18:1")
        XCTAssertEqual(Network.endpoint("203.0.113.255:65535"), "203.0.113.255:65535")
        XCTAssertEqual(Network.endpoint("192.000.002.001:00042"), "192.0.2.1:42")
        for value in [
            "", "192.0.2.1", "192.0.2.1:", "192.0.2.1:0", "192.0.2.1:65536", "192.0.2.1:+5555",
            "192.0.2.1:-1", "192.0.2.1:8.0", "192.0.2.1:42:43", "192.0.2.1: 42", "192.0.2.1:4 2",
            "192.0.2.1:１２", "192.0.2.1:0x22", "192.0.2:42", "192.0.2.1.4:42", "192..2.1:42",
            "192.0.256.1:42", "192.0.-2.1:42", "+192.0.2.1:42", "example.invalid:42", "[::1]:42",
            "192.0.2.1:42 extra", "192.0.2.1:42\n203.0.113.1:43"
        ] {
            XCTAssertNil(Network.endpoint(value), value)
        }
    }
}
