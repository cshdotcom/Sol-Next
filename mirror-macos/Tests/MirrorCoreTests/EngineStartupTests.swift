import XCTest
@testable import MirrorCore

final class EngineStartupTests: XCTestCase {
    func testMilestonesWaitForDisappearanceAfterUpload() throws {
        let before = try XCTUnwrap(ServerHandshake.Probe("absent\n101"))
        var guardState = try XCTUnwrap(ServerHandshake(baseline: before))
        XCTAssertFalse(guardState.observe(before))
        XCTAssertFalse(guardState.observe(ServerHandshake.Probe("present\n101")))
        XCTAssertFalse(guardState.observe(ServerHandshake.Probe("present\n101 202")))
        XCTAssertFalse(guardState.observe(nil))
        XCTAssertTrue(guardState.observe(ServerHandshake.Probe("absent\n101 202")))
    }

    func testMissedUploadWindowRequiresNewCleanupProcess() throws {
        var guardState = try XCTUnwrap(ServerHandshake(baseline: .init("absent 111 222")!))
        XCTAssertFalse(guardState.observe(.init("absent 222 111")))
        XCTAssertFalse(guardState.observe(.init("absent 111")))
        XCTAssertTrue(guardState.observe(.init("absent 111 333")))
    }

    func testInvalidOrBusyProbeCannotAuthorizeLaunch() {
        XCTAssertNil(ServerHandshake.Probe(""))
        XCTAssertNil(ServerHandshake.Probe("absent failed"))
        XCTAssertNil(ServerHandshake.Probe("pending"))
        XCTAssertNil(ServerHandshake.Probe("absent 0"))
        XCTAssertNil(ServerHandshake(baseline: .init("present 11")!))
    }

    func testProbesUseSelectedTransportAndNeverMutateTheFile() throws {
        let p = try XCTUnwrap(Phone.list("demo device transport_id:23").first)
        let args = ServerHandshake.command(for: p)
        XCTAssertEqual(Array(args.prefix(3)), ["-t", "23", "shell"])
        XCTAssertEqual(args.count, 4)
        XCTAssertTrue(args[3].contains("scrcpy-server.jar"))
        XCTAssertFalse(args[3].contains("rm "))
        XCTAssertFalse(args[3].contains("kill "))
    }

    @MainActor func testSeparateDevicesMayProgressButSameDeviceWaits() async {
        let queue = EngineStartupQueue()
        var events: [String] = []
        let (signal, release) = AsyncStream<Void>.makeStream()
        let first = Task { @MainActor in
            await queue.run(device:"a") {
                events.append("first")
                for await _ in signal { break }
                events.append("ready")
                return true
            }
        }
        while events.isEmpty { await Task.yield() }
        let second = Task { @MainActor in
            await queue.run(device:"a") { events.append("second"); return true }
        }
        let other = await queue.run(device:"b") { events.append("other"); return true }
        XCTAssertTrue(other)
        XCTAssertEqual(events, ["first", "other"])
        release.yield(())
        release.finish()
        let firstOK = await first.value
        let secondOK = await second.value
        XCTAssertTrue(firstOK && secondOK)
        XCTAssertEqual(events, ["first", "other", "ready", "second"])
    }

    @MainActor func testFailedInitializationBlocksFollowersButNotManualRetry() async {
        let queue = EngineStartupQueue()
        var dispatched = 0
        let (signal, release) = AsyncStream<Void>.makeStream()
        let first = Task { @MainActor in
            await queue.run(device:"a") {
                dispatched += 1
                for await _ in signal { break }
                return false
            }
        }
        while dispatched == 0 { await Task.yield() }
        let follower = Task { @MainActor in
            await queue.run(device:"a") { dispatched += 1; return true }
        }
        // This fence runs on the main actor after the follower enqueues its lane.
        _ = await queue.run(device:"b") { true }
        release.yield(())
        release.finish()
        let initialOK = await first.value
        let followerOK = await follower.value
        XCTAssertFalse(initialOK || followerOK)
        XCTAssertEqual(dispatched, 1)
        let retry = await queue.run(device:"a") { dispatched += 1; return true }
        XCTAssertTrue(retry)
        XCTAssertEqual(dispatched, 2)
    }

    @MainActor func testCancelledWaiterCannotStartAfterTheFirstEngineReleases() async {
        let queue = EngineStartupQueue()
        var started = false
        var cancelledLaunchCount = 0
        let (signal, release) = AsyncStream<Void>.makeStream()
        let first = Task { @MainActor in
            await queue.run(device: "a") {
                started = true
                for await _ in signal { break }
                return true
            }
        }
        while !started { await Task.yield() }
        let waiting = Task { @MainActor in
            await queue.run(device: "a") { cancelledLaunchCount += 1; return true }
        }
        _ = await queue.run(device: "b") { true }
        waiting.cancel()
        release.yield(())
        release.finish()
        let firstOK = await first.value
        let cancelledOK = await waiting.value
        XCTAssertTrue(firstOK)
        XCTAssertFalse(cancelledOK)
        XCTAssertEqual(cancelledLaunchCount, 0)
    }
}
