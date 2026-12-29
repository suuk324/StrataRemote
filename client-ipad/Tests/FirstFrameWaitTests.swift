import XCTest
@testable import LumaDeskProtocol

final class FirstFrameWaitTests: XCTestCase {
    func testForegroundAndSurfaceMustBothReturnBeforeResuming() {
        var presentation = DesktopPresentation()
        XCTAssertFalse(presentation.active)
        XCTAssertEqual(presentation.update(attached: true), .resumed)
        XCTAssertEqual(presentation.update(foreground: false), .suspended)
        XCTAssertEqual(presentation.update(attached: false), .unchanged)
        XCTAssertEqual(presentation.update(foreground: true), .unchanged)
        XCTAssertEqual(presentation.update(attached: true), .resumed)
        XCTAssertEqual(presentation.update(foreground: true), .unchanged)
        XCTAssertEqual(presentation.update(attached: false), .suspended)
        XCTAssertEqual(presentation.update(foreground: false), .unchanged)
        XCTAssertEqual(presentation.update(attached: true), .unchanged)
        XCTAssertEqual(presentation.update(foreground: true), .resumed)
    }

    func testResumeRejectsOldFrameAndPreservesRetryBudgetWhileWaiting() {
        var wait = FirstFrameWait()
        XCTAssertTrue(wait.recordPresentation(at: 1))
        wait.requireNewPresentation(at: 4)
        XCTAssertFalse(wait.desktopReady(connected: true, headless: false))
        XCTAssertFalse(wait.recordPresentation(at: 3))
        XCTAssertTrue(wait.takeImmediateRequest())
        wait.requireNewPresentation(at: 6)
        XCTAssertFalse(wait.takeImmediateRequest())
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .offerRetry)
        wait.requireNewPresentation(at: 20)
        XCTAssertNil(wait.nextDelay)
        XCTAssertFalse(wait.recordPresentation(at: 19))
        XCTAssertTrue(wait.recordPresentation(at: 21))
        wait.requireNewPresentation(at: 22)
        XCTAssertTrue(wait.takeImmediateRequest())
    }

    func testDesktopRequiresPresentationButHeadlessOnlyRequiresConnection() {
        var wait = FirstFrameWait()
        XCTAssertFalse(wait.ready(connected: false, headless: true))
        XCTAssertTrue(wait.ready(connected: true, headless: true))
        XCTAssertFalse(wait.desktopReady(connected: true, headless: true))
        XCTAssertFalse(wait.ready(connected: true, headless: false))
        XCTAssertFalse(wait.recordPresentation(at: 0))
        XCTAssertTrue(wait.recordPresentation(at: 1.2))
        XCTAssertTrue(wait.ready(connected: true, headless: false))
        XCTAssertTrue(wait.desktopReady(connected: true, headless: false))
        XCTAssertFalse(wait.desktopReady(connected: true, headless: true))
        XCTAssertFalse(wait.desktopReady(connected: false, headless: false))
        XCTAssertFalse(wait.recordPresentation(at: 1.3))
        XCTAssertEqual(wait.presentedAt, 1.2)
        XCTAssertNil(wait.nextDelay)
        XCTAssertNil(wait.timerFired())
    }

    func testEarlyPresentationIsRememberedUntilConnected() {
        var wait = FirstFrameWait()
        XCTAssertTrue(wait.recordPresentation(at: 0.1))
        XCTAssertFalse(wait.ready(connected: false, headless: false))
        XCTAssertTrue(wait.ready(connected: true, headless: false))
        XCTAssertNil(wait.timerFired())
    }

    func testNoVideoOffersRetryOnceAndStillAcceptsLatePresentation() {
        var wait = FirstFrameWait()
        for delay in [1.5, 2.5, 4.0] {
            XCTAssertEqual(wait.nextDelay, delay)
            XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        }
        XCTAssertEqual(wait.nextDelay, 6)
        XCTAssertEqual(wait.timerFired(), .offerRetry)
        XCTAssertNil(wait.nextDelay)
        XCTAssertNil(wait.timerFired())
        XCTAssertFalse(wait.shouldRecoverFromDecodeError(at: 14.5))
        XCTAssertTrue(wait.recordPresentation(at: 15))
        XCTAssertTrue(wait.ready(connected: true, headless: false))
    }

    func testDecoderFailuresShareRetryBudgetWithoutSuppressingLaterRecovery() {
        var wait = FirstFrameWait()
        XCTAssertTrue(wait.shouldRecoverFromDecodeError(at: 0.1))
        for _ in 0..<100 { XCTAssertFalse(wait.shouldRecoverFromDecodeError(at: 0.2)) }
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .offerRetry)
        XCTAssertTrue(wait.recordPresentation(at: 14))
        XCTAssertTrue(wait.shouldRecoverFromDecodeError(at: 15))
        XCTAssertFalse(wait.desktopReady(connected: true, headless: false))
        for _ in 0..<100 { XCTAssertFalse(wait.shouldRecoverFromDecodeError(at: 16)) }
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .offerRetry)
        XCTAssertNil(wait.timerFired())
        XCTAssertFalse(wait.shouldRecoverFromDecodeError(at: 30))
        XCTAssertTrue(wait.recordPresentation(at: 31))
        XCTAssertTrue(wait.desktopReady(connected: true, headless: false))
        XCTAssertNil(wait.nextDelay)
    }

    func testExplicitRetryAndDecoderCannotBothRequestAnImmediateKeyframe() {
        var wait = FirstFrameWait(waitingSince: 4)
        XCTAssertTrue(wait.takeImmediateRequest())
        XCTAssertFalse(wait.shouldRecoverFromDecodeError(at: 4.1))
        XCTAssertFalse(wait.takeImmediateRequest())
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .requestKeyframe)
        XCTAssertEqual(wait.timerFired(), .offerRetry)
        XCTAssertFalse(wait.takeImmediateRequest())
    }

    func testSourceChangeRequiresFreshPresentationWhileFileTransferStaysAvailable() {
        var wait = FirstFrameWait()
        XCTAssertTrue(wait.recordPresentation(at: 5))
        wait = FirstFrameWait(waitingSince: 10)
        XCTAssertFalse(wait.recordPresentation(at: 9.9))
        XCTAssertFalse(wait.desktopReady(connected: true, headless: false))
        XCTAssertEqual(StreamConnectionState.streaming.fileTransferGeneration(7), 7)
        XCTAssertTrue(wait.recordPresentation(at: 10.5))
        XCTAssertTrue(wait.desktopReady(connected: true, headless: false))
        XCTAssertNil(wait.timerFired())
    }
}
