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

    // One-second windows from the in-memory v5 fixture, including a
    // rate-limited repair interval (1080p) and no complete pictures (720p).
    func testSevereLossReplays() {
        func replay(_ request: StartStreamRequest, _ repairs: [UInt64], _ drops: [UInt64],
                    _ nacks: [UInt64], _ received: [Int]) -> VideoRecoveryPolicy.Action {
            var p = VideoRecoveryPolicy()
            var action = VideoRecoveryPolicy.Action.none
            for t in repairs.indices {
                let n = received[t]
                let rates = FrameRates(received: n, decoded: n, submitted: n, decodeMs: nil)
                action = p.sample(at: Double(t), repairs: repairs[t], drops: drops[t], loss: 18,
                                  rates: rates, request: request, nacks: nacks[t])
            }
            return action
        }
        let rfi: [UInt64] = [0, 3, 4, 5, 5, 6]
        let blocked: [UInt64] = [0, 15, 25, 37, 49, 60]
        let nack: [UInt64] = [0, 35, 84, 132, 180, 227]
        let frames = [55, 5, 0, 0, 0, 0]
        XCTAssertEqual(replay(profile(), rfi, blocked, nack, frames),
                       .reduce(.init(width: 1280, height: 720, fps: 30, kbps: 1800)))
        let saver = profile("h264", width: 1280, height: 720, fps: 30)
        XCTAssertEqual(replay(saver, [0, 2, 3, 4, 5, 6], [0, 0, 0, 0, 0, 0],
                              [0, 24, 52, 81, 110, 139], [26, 4, 0, 0, 0, 0]),
                       .reduce(.init(width: 960, height: 540, fps: 24, kbps: 1600)))
        XCTAssertEqual(replay(profile(), [0, 3, 4, 4, 4, 5], blocked, nack, frames), .none)
        XCTAssertEqual(replay(profile(), rfi, blocked, [0, 35, 84, 132, 132, 227], frames), .none)
        XCTAssertEqual(replay(profile(), [0, 0, 0, 0, 0, 0], blocked, nack, frames), .none)
    }

    func testSaverNeverEnlargesExistingPictureOrBitrate() {
        var p = VideoRecoveryPolicy()
        let saver = profile("h264", width: 854, height: 480, fps: 30, kbps: 900)
        let actions = (0...5).map { sample(&p, $0, saver, blocked: false, received: 4, submitted: 2) }
        XCTAssertEqual(actions[5], .reduce(.init(width: 854, height: 480, fps: 24, kbps: 900)))
    }
}
