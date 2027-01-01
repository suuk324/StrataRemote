import XCTest
@testable import LumaDeskProtocol

final class VideoRecoveryPolicyTests: XCTestCase {
    private func profile(_ codec: String = "hevc", width: UInt32 = 1920, height: UInt32 = 1080,
                         fps: UInt32 = 60, kbps: UInt32 = 1800, hdr: Bool = false,
                         chroma: Bool = false) -> StartStreamRequest {
        StartStreamRequest(displayIndex: 0, codec: codec, width: width, height: height,
                           fps: fps, bitrateKbps: kbps, audioCodec: "opus", fecEnabled: true,
                           fullRangeSdr: false, hdr10: hdr, yuv444: chroma, hardwareCursor: true)
    }

    private func sample(_ policy: inout VideoRecoveryPolicy, _ t: Int, _ request: StartStreamRequest,
                        blocked: Bool = true, received: Int = 0, submitted: Int = 0,
                        repairs: UInt64? = nil) -> VideoRecoveryPolicy.Action {
        policy.sample(at: Double(t), repairs: repairs ?? UInt64(t), drops: blocked ? UInt64(t) : 0,
                      loss: 18.7, rates: FrameRates(received: received, decoded: submitted,
                                                   submitted: submitted, decodeMs: nil), request: request)
    }

    func testPersistentLossSettlesBeforeSecondReductionAndStopsAtFloor() {
        var policy = VideoRecoveryPolicy()
        let first = profile()
        let second = profile("h264", width: 1280, height: 720, fps: 30)
        let actions = (0...30).map { sample(&policy, $0, $0 <= 5 ? first : second) }
        XCTAssertEqual(actions[2], .refresh)
        XCTAssertEqual(actions[5], .reduce(.init(width: 1280, height: 720, fps: 30, kbps: 1800)))
        XCTAssertEqual(actions[12], .reduce(.init(width: 960, height: 540, fps: 24, kbps: 1600)))
        XCTAssertTrue(actions.dropFirst(13).allSatisfy { $0 == .none || $0 == .refresh })
    }

    func testIdleRepairedAndHealthyOutputDoNotReduce() {
        for mode in 0...2 {
            var p = VideoRecoveryPolicy()
            for t in 0...9 {
                let event = sample(&p, t, profile(), blocked: false, received: mode == 0 ? 0 : 30,
                                   submitted: mode == 2 ? 29 : 0, repairs: mode == 1 ? 7 : nil)
                XCTAssertEqual(event, .none)
            }
        }
    }

    func testManualHdrAndHighRefreshKeepTheirQuality() {
        for request in [profile(), profile(hdr: true), profile(chroma: true), profile(fps: 120)] {
            var p = VideoRecoveryPolicy()
            if !request.hdr10 && !request.yuv444 && request.fps == 60 { p.selectManualQuality() }
            for t in 0...12 {
                let event = sample(&p, t, request)
                if case .reduce = event { XCTFail("unexpected quality change") }
                XCTAssertEqual(p.decoderFailed(at: Double(t), request: request), .none)
            }
        }
    }

    func testDecoderFailureIsBoundedAndSeparateFromFrameLoss() {
        var p = VideoRecoveryPolicy()
        for t in [0.0, 0.05, 10.0, 11.0] {
            XCTAssertEqual(p.decoderFailed(at: t, request: profile()), .none)
        }
        XCTAssertEqual(p.decoderFailed(at: 12, request: profile()),
                       .reduce(.init(width: 1280, height: 720, fps: 30, kbps: 1800)))
        for t in 13...20 { XCTAssertEqual(p.decoderFailed(at: Double(t), request: profile()), .none) }
    }

    func testInterruptedBurstAndCounterResetRequireFreshSamples() {
        var p = VideoRecoveryPolicy()
        let req = profile()
        for t in [0, 1, 10, 11, 12, 13] {
            XCTAssertEqual(sample(&p, t, req, repairs: UInt64(t % 12)), .none)
        }
        p.interrupt()
        XCTAssertEqual(sample(&p, 14, req), .none)
        XCTAssertEqual(sample(&p, 15, req), .none)
        XCTAssertEqual(sample(&p, 16, req), .refresh)
    }

    func testSaverNeverEnlargesExistingPictureOrBitrate() {
        var p = VideoRecoveryPolicy()
        let saver = profile("h264", width: 854, height: 480, fps: 30, kbps: 900)
        let actions = (0...5).map { sample(&p, $0, saver, blocked: false, received: 4, submitted: 2) }
        XCTAssertEqual(actions[5], .reduce(.init(width: 854, height: 480, fps: 24, kbps: 900)))
    }
}
