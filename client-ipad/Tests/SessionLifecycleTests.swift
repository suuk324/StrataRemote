import Foundation
import XCTest
@testable import LumaDeskProtocol

final class SessionLifecycleTests: XCTestCase {
    func testSharedTransitionMatrix() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let table = try String(contentsOf: root.appendingPathComponent("protocol/session_lifecycle.tsv"),
                               encoding: .utf8)
        var checked = Set<String>()
        for line in table.split(separator: "\n") where !line.hasPrefix("#") {
            let cols = line.split(separator: "\t").map(String.init)
            guard cols.count == 4 else { return XCTFail("Bad transition: \(line)") }
            let from = try XCTUnwrap(SessionLifecycle.Stage(rawValue: cols[0]))
            let event = try XCTUnwrap(SessionLifecycle.Event(rawValue: cols[1]))
            XCTAssertTrue(checked.insert(cols[0] + ":" + cols[1]).inserted)
            var session = SessionLifecycle()
            switch from {
            case .connecting: break
            case .online: session.receive(.ready)
            case .recovering:
                session.receive(.ready)
                session.receive(.interrupt)
            case .closing: session.receive(.close)
            case .ended: session.receive(.finish)
            }
            XCTAssertEqual(session.stage, from)
            let effect = session.receive(event)
            XCTAssertEqual(session.stage.rawValue, cols[2], String(line))
            XCTAssertEqual(effect.rawValue, cols[3], String(line))
        }
        XCTAssertEqual(checked.count, SessionLifecycle.Stage.allCases.count * SessionLifecycle.Event.allCases.count)
    }

    func testUpgradeIsNotRecoveryAndRepeatedRoutesDoNotRestartMedia() {
        var transport = SessionLifecycle()
        let wire = ["connecting_p2p", "connected_relay", "upgrading_direct", "connected_p2p",
                    "reconnecting", "reconnecting", "upgrading_direct", "unknown",
                    "connected_lan", "connecting_lan", "connected_lan"]
        let effects = wire.map { transport.receive(.init(wire: $0)) }
        XCTAssertEqual(effects, [.progress, .opened, .route, .route, .paused, .ignore, .ignore,
                                 .ignore, .resumed, .ignore, .route])
        XCTAssertEqual(transport.recoveryCount, 1)
        XCTAssertTrue(transport.online)
    }

    func testUserCloseOwnsCompletionDespiteLateTransportEvents() {
        var transport = SessionLifecycle()
        transport.receive(.ready)
        transport.receive(.interrupt)
        XCTAssertEqual(transport.receive(.close), .closing)
        for state in ["connected_p2p", "upgrading_direct", "disconnected", "failed"] {
            XCTAssertEqual(transport.receive(.init(wire: state)), .ignore)
            XCTAssertTrue(transport.stopping)
            XCTAssertFalse(transport.online)
        }
        XCTAssertEqual(transport.receive(.finish), .ended)
        XCTAssertEqual(transport.receive(.finish), .ignore)
        XCTAssertEqual(transport.receive(.ready), .ignore)
        transport = SessionLifecycle()
        XCTAssertEqual(transport.recoveryCount, 0)
        XCTAssertEqual(transport.receive(.ready), .opened)
    }

    func testReconnectedDesktopNeedsAnotherFrameButHeadlessDoesNot() {
        var transport = SessionLifecycle()
        var wait = FirstFrameWait()
        XCTAssertTrue(wait.recordPresentation(at: 1))
        XCTAssertFalse(wait.desktopReady(connected: transport.online, headless: false))
        transport.receive(.ready)
        XCTAssertTrue(wait.desktopReady(connected: transport.online, headless: false))
        transport.receive(.interrupt)
        XCTAssertFalse(wait.desktopReady(connected: transport.online, headless: false))
        transport.receive(.ready)
        wait.requireNewPresentation(at: 4)
        XCTAssertFalse(wait.recordPresentation(at: 3))
        XCTAssertTrue(wait.ready(connected: transport.online, headless: true))
        XCTAssertFalse(wait.desktopReady(connected: transport.online, headless: true))
        XCTAssertFalse(wait.desktopReady(connected: transport.online, headless: false))
        XCTAssertTrue(wait.recordPresentation(at: 5))
        XCTAssertTrue(wait.desktopReady(connected: transport.online, headless: false))
    }

    func testOwnerSnapshotIsInvalidatedBeforeReplacementAndHeadlessSurvivesRoam() {
        let owner = SessionTransport()
        XCTAssertFalse(owner.snapshot.acceptsMedia(0))
        owner.begin(headless: false)
        let first = owner.snapshot.generation
        XCTAssertTrue(owner.snapshot.acceptsMedia(first))
        XCTAssertFalse(owner.snapshot.acceptsClipboard(first))
        owner.receive(.ready)
        XCTAssertTrue(owner.snapshot.acceptsClipboard(first))
        owner.receive(.interrupt)
        XCTAssertFalse(owner.snapshot.acceptsMedia(first))
        XCTAssertFalse(owner.snapshot.acceptsClipboard(first))
        owner.receive(.ready)
        owner.setClipboard(false)
        XCTAssertFalse(owner.snapshot.acceptsClipboard(first))
        owner.receive(.close)
        XCTAssertFalse(owner.snapshot.acceptsMedia(first))
        owner.retire()
        owner.begin(headless: true)
        let second = owner.snapshot.generation
        XCTAssertNotEqual(second, first)
        owner.receive(.ready)
        owner.receive(.interrupt)
        owner.receive(.ready)
        XCTAssertFalse(owner.snapshot.acceptsMedia(second))
        XCTAssertFalse(owner.snapshot.acceptsClipboard(second))
        owner.setClipboard(true)
        XCTAssertTrue(owner.snapshot.acceptsClipboard(second))
        XCTAssertFalse(owner.snapshot.acceptsClipboard(first))
        owner.retire()
        owner.begin(headless: false)
        owner.receive(.ready)
        XCTAssertFalse(owner.snapshot.acceptsMedia(first))
        XCTAssertTrue(owner.snapshot.acceptsMedia(owner.snapshot.generation))
    }
}
