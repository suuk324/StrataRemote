import XCTest
@testable import LumaDeskProtocol

final class DecodedVideoFormatTests: XCTestCase {
    func testOnlyMatchingFormatCanReuseHeaders() {
        func input(_ width: UInt32 = 1920, _ height: UInt32 = 1080,
                   codec: VideoCodecId = .hevc, full: Bool = false, hdr: Bool = false,
                   chroma: Bool = false, connection: UInt64 = 1) -> DecoderInputFormat {
            DecoderInputFormat(codec: codec, width: width, height: height, fullRange: full,
                               hdr10: hdr, yuv444: chroma, connection: connection)
        }
        XCTAssertEqual(input(), input())
        for replacement in [input(1280, 720), input(1920, 1088), input(codec: .h264),
                            input(full: true), input(hdr: true), input(chroma: true),
                            input(connection: 2)] {
            XCTAssertNotEqual(input(), replacement)
        }
    }

    func testPaddedAndOddNV12Geometry() {
        let layout = DecodedPlaneLayout(fullRange: false, tenBit: false, is444: false)
        XCTAssertTrue(layout.accepts(width: 1279, height: 719, planes: 2) {
            $0 == 0 ? (1279, 719, 1344) : (640, 360, 1344)
        })
        XCTAssertFalse(layout.accepts(width: 1279, height: 719, planes: 2) {
            $0 == 0 ? (1279, 719, 1344) : (639, 359, 1344)
        })
    }

    func testMissingAndShortChromaAreRejectedBeforeSampling() {
        let layout = DecodedPlaneLayout(fullRange: true, tenBit: false, is444: false)
        XCTAssertFalse(layout.accepts(width: 1920, height: 1080, planes: 1) { _ in
            XCTFail("cannot inspect missing planes")
            return (0, 0, 0)
        })
        XCTAssertFalse(layout.accepts(width: 1920, height: 1080, planes: 2) {
            $0 == 0 ? (1920, 1080, 2048) : (960, 540, 960)
        })
    }

    func testTenBitAndFullChromaHaveDifferentStrideRequirements() {
        let p010 = DecodedPlaneLayout(fullRange: false, tenBit: true, is444: false)
        let full = DecodedPlaneLayout(fullRange: true, tenBit: true, is444: true)
        XCTAssertTrue(p010.accepts(width: 1280, height: 720, planes: 2) {
            $0 == 0 ? (1280, 720, 2560) : (640, 360, 2560)
        })
        XCTAssertFalse(full.accepts(width: 1280, height: 720, planes: 2) { _ in (1280, 720, 2560) })
        XCTAssertTrue(full.accepts(width: 1280, height: 720, planes: 2) {
            (1280, 720, $0 == 0 ? 2560 : 5120)
        })
    }
}
