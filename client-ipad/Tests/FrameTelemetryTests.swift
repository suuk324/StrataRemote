import Foundation
import XCTest
@testable import LumaDeskProtocol

final class FrameTelemetryTests: XCTestCase {
    func testReceivedDecodedAndCommittedRatesAreIndependent() {
        var window = FrameRateWindow(generation: 1, start: 4)
        for i in 0..<120 {
            window.record(.received, generation: 1)
            if i < 100 { window.record(.decoded(2.5), generation: 1) }
            if i < 60 { window.record(.submitted, generation: 1) }
        }
        XCTAssertNil(window.sample(at: 4.1))
        XCTAssertEqual(window.sample(at: 6), FrameRates(received: 60, decoded: 50, submitted: 30, decodeMs: 2.5))
    }

    func testStaticDesktopAndDecoderStopDoNotKeepReportingPreviousFPS() {
        var window = FrameRateWindow(generation: 2, start: 0)
        window.record(.received, generation: 2)
        window.record(.decoded(4), generation: 2)
        window.record(.submitted, generation: 2)
        XCTAssertEqual(window.sample(at: 1)?.submitted, 1)
        XCTAssertEqual(window.sample(at: 2), FrameRates(received: 0, decoded: 0, submitted: 0, decodeMs: nil))
        for _ in 0..<60 { window.record(.received, generation: 2) }
        XCTAssertEqual(window.sample(at: 3), FrameRates(received: 60, decoded: 0, submitted: 0, decodeMs: nil))
        XCTAssertTrue(window.sawVideo)
    }

    func testOldCallbacksCannotReportVideoForNewConnection() {
        var window = FrameRateWindow(generation: 7, start: 0)
        window.record(.received, generation: 6)
        window.record(.decoded(9), generation: 6)
        window.record(.submitted, generation: 6)
        XCTAssertFalse(window.sawVideo)
        XCTAssertEqual(window.sample(at: 1), FrameRates(received: 0, decoded: 0, submitted: 0, decodeMs: nil))
        window.record(.received, generation: 7)
        XCTAssertTrue(window.sawVideo)
    }

    func testMouseRedrawAndDroppedImagesDoNotInflateSubmissionRate() {
        var tracker = VideoSubmissionTracker()
        tracker.advance()
        let first = tracker.revision
        tracker.advance()
        XCTAssertTrue(tracker.commit(first))
        XCTAssertFalse(tracker.commit(first))
        tracker.advance()
        let newest = tracker.revision
        XCTAssertTrue(tracker.commit(newest))
        XCTAssertFalse(tracker.commit(first))
        for _ in 0..<120 { XCTAssertFalse(tracker.commit(newest)) }
    }

    func testDiagnosticAllowsOnlyKnownFieldsAndFiniteMeasurements() throws {
        let rates = FrameRates(received: 60, decoded: 50, submitted: 30, decodeMs: 1)
        let json = StreamDiagnostic.json(route: "lan", target: 60, rates: rates, rttMs: 12.5)
        let value = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        XCTAssertEqual(value["schema"] as? String, "strata.sample.v1")
        XCTAssertEqual(value["platform"] as? String, "ios")
        XCTAssertEqual(value["route"] as? String, "lan")
        XCTAssertEqual(value["target_fps"] as? Int, 60)
        XCTAssertEqual(value["received_fps"] as? Int, 60)
        XCTAssertEqual(value["decoded_fps"] as? Int, 50)
        XCTAssertEqual(value["submitted_fps"] as? Int, 30)
        XCTAssertEqual(value["rtt_ms"] as? Double, 12.5)
        XCTAssertFalse(json.contains("\n"))
        let dirty = StreamDiagnostic.json(route: "lan 192.0.2.1\nsensitive", target: nil, rates: nil, rttMs: .nan)
        let safe = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(dirty.utf8)) as? [String: String])
        XCTAssertEqual(safe, ["schema": "strata.sample.v1", "platform": "ios", "route": "unknown"])
    }

    func testLocalDiagnosticCannotReplaceAnAutomaticClipboardRequest() {
        XCTAssertTrue(StreamDiagnostic.canSync(observed: 8, current: 8))
        XCTAssertFalse(StreamDiagnostic.canSync(observed: 8, current: 9))
        XCTAssertTrue(StreamDiagnostic.canSync(observed: nil, current: 9))
    }

    func testToolActionsRequireDisplayedAndActualConnectionToAgree() {
        let state = StreamConnectionState.streaming
        XCTAssertNil(state.operationOwner(displayed: nil, transport: 12))
        XCTAssertNil(state.operationOwner(displayed: 11, transport: 12))
        XCTAssertEqual(state.operationOwner(displayed: 12, transport: 12), 12)
        let recovering = StreamConnectionState.reconnecting(1, "恢复中")
        XCTAssertNil(recovering.operationOwner(displayed: 12, transport: 12))
    }
}
