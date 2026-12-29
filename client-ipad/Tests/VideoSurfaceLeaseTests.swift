import XCTest
@testable import LumaDeskProtocol

final class VideoSurfaceLeaseTests: XCTestCase {
    func testDelayedDismantleDoesNotClearReplacementCallbacks() {
        let first = VideoSurfaceLease()
        var owner: VideoSurfaceLease? = first
        func dispose(_ surface: VideoSurfaceLease) {
            if surface.invalidate() { owner = nil }
        }
        dispose(first)
        XCTAssertNil(owner)
        let replacement = VideoSurfaceLease()
        owner = replacement
        dispose(first)
        XCTAssertTrue(owner === replacement)
        XCTAssertTrue(replacement.isCurrent)
        XCTAssertFalse(first.isCurrent)
    }

    func testLatePresentationCannotUnlockAReplacementOnTheSameConnection() {
        var wait = FirstFrameWait(waitingSince: 10)
        let old = VideoSurfaceLease()
        let queuedPresentation = { old.isCurrent && wait.recordPresentation(at: 11) }
        XCTAssertTrue(old.invalidate())
        let replacement = VideoSurfaceLease()
        XCTAssertFalse(queuedPresentation())
        XCTAssertFalse(wait.desktopReady(connected: true, headless: false))
        XCTAssertTrue(replacement.isCurrent && wait.recordPresentation(at: 12))
        XCTAssertTrue(wait.desktopReady(connected: true, headless: false))
    }
}
