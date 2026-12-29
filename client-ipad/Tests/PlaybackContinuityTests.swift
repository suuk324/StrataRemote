import XCTest
@testable import LumaDeskProtocol

final class PlaybackContinuityTests: XCTestCase {
    func testSparseFragmentsCannotKeepOldPreRollAlive() {
        var buffer = PlaybackContinuity()
        XCTAssertFalse(buffer.expired(at: 0, maxFrames: 3_360))
        buffer.pushed(at: 0, ready: false)
        buffer.pushed(at: 0.055, ready: false)
        XCTAssertFalse(buffer.expired(at: 0.069, maxFrames: 3_360))
        XCTAssertTrue(buffer.expired(at: 0.070, maxFrames: 3_360))
        XCTAssertFalse(buffer.expired(at: 0.070, maxFrames: 5_280))
        XCTAssertTrue(buffer.expired(at: 0.110, maxFrames: 5_280))
    }

    func testReadyAudioRenewsTheDeadlineButASuspendedOutputExpires() {
        var buffer = PlaybackContinuity()
        buffer.pushed(at: 0, ready: false)
        buffer.pushed(at: 0.030, ready: true)
        buffer.pushed(at: 0.060, ready: true)
        XCTAssertFalse(buffer.expired(at: 0.125, maxFrames: 3_360))
        XCTAssertTrue(buffer.expired(at: 2.0, maxFrames: 3_360))
    }

    func testEngineRestartAndBlockedDecoderRejectStalePackets() {
        XCTAssertFalse(PlaybackContinuity.acceptsPacket(receivedAt: 1, now: 1.02, resetAt: 1.01))
        XCTAssertFalse(PlaybackContinuity.acceptsPacket(receivedAt: 0, now: 0.110, resetAt: 0))
        XCTAssertTrue(PlaybackContinuity.acceptsPacket(receivedAt: 1, now: 1.01, resetAt: 1))
    }
}
