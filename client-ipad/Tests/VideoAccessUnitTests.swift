import Foundation
import XCTest
@testable import LumaDeskProtocol

final class VideoAccessUnitTests: XCTestCase {
    private let sync = Data([0,0,1,0x67,1, 0,0,1,0x68,2, 0,0,1,0x65,3])
    private let delta = Data([0,0,1,0x41,4])

    private func frame(_ data: Data, at time: TimeInterval, key: Bool = false,
                       owner: UInt64 = 1) -> VideoDecodeInbox.Frame {
        let format = DecoderInputFormat(codec: .h264, width: 1280, height: 720, fullRange: true,
                                        hdr10: false, yuv444: false, connection: owner)
        return .init(format: format, arrival: time, data: data, syncHint: key)
    }

    func testSharedAccessUnitVectors() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let table = try String(contentsOf: root.appendingPathComponent("protocol/video_access_units.tsv"),
                               encoding: .utf8)
        var seen = Set<String>()
        for row in table.split(separator: "\n") where !row.hasPrefix("#") {
            let cols = row.split(separator: "\t").map(String.init)
            guard cols.count == 4 else { return XCTFail("Malformed fixture") }
            XCTAssertTrue(seen.insert(cols[0]).inserted)
            let chars = Array(cols[3])
            var data = Data()
            for i in stride(from: 0, to: chars.count, by: 2) {
                data.append(try XCTUnwrap(UInt8(String(chars[i..<(i+2)]), radix: 16)))
            }
            let unit = VideoAccessUnit.parse(data, codec: cols[1] == "hevc" ? .hevc : .h264)
            var label = "invalid"
            if let unit {
                if unit.avcc.isEmpty { label = "headers" }
                else {
                    label = unit.randomAccess ? "sync" : "delta"
                    if unit.headers != nil { label += "_headers" }
                }
            }
            XCTAssertEqual(label, cols[2], cols[0])
        }
        XCTAssertEqual(seen.count, 32)
    }

    func testLengthPrefixExcludesHeadersAndPreservesSlices() throws {
        let unit = try XCTUnwrap(VideoAccessUnit.parse(sync + Data([0,0,0,1,0x65,4]), codec: .h264))
        XCTAssertEqual(unit.avcc, Data([0,0,0,2,0x65,3, 0,0,0,2,0x65,4]))
        XCTAssertEqual(unit.headers?.sps, Data([0x67,1]))
        XCTAssertEqual(unit.headers?.pps, Data([0x68,2]))
        XCTAssertTrue(unit.independent)
    }

    func testOverflowDropsDependentFramesAndCoalescesRecovery() throws {
        var inbox = VideoDecodeInbox(maxCount: 2)
        inbox.reset(connection: 1)
        let ticket = try XCTUnwrap(inbox.offer(frame(sync, at: 0, key: true)))
        for i in 1...12 { XCTAssertNil(inbox.offer(frame(delta, at: Double(i)/1000))) }
        XCTAssertTrue(inbox.awaitingSync)
        XCTAssertEqual(inbox.bytes, 0)
        guard case .requestSync(1)? = inbox.next(ticket, now: 0.02) else { return XCTFail("Missing sync request") }
        XCTAssertNil(inbox.offer(frame(Data([0,0,1,0x65,1]), at: 0.03, key: true)))
        XCTAssertTrue(inbox.awaitingSync)
        XCTAssertNil(inbox.offer(frame(sync, at: 0.04, key: true)))
        guard case .decode(let fresh)? = inbox.next(ticket, now: 0.05) else { return XCTFail("Missing picture") }
        XCTAssertTrue(fresh.parsed?.independent == true)
        XCTAssertNil(inbox.next(ticket, now: 0.05))
        XCTAssertEqual(inbox.bytes, 0)
    }

    func testOnlyIndependentSyncCanReplaceBacklog() throws {
        var inbox = VideoDecodeInbox()
        inbox.reset(connection: 1)
        let ticket = try XCTUnwrap(inbox.offer(frame(sync, at: 1, key: true)))
        XCTAssertNil(inbox.offer(frame(delta, at: 1.01, key: true)))
        XCTAssertNil(inbox.offer(frame(sync, at: 1.02, key: true)))
        guard case .decode(let picture)? = inbox.next(ticket, now: 1.03) else { return XCTFail("Missing picture") }
        XCTAssertEqual(picture.arrival, 1.02)
        XCTAssertNil(inbox.next(ticket, now: 1.04))
    }

    func testSlowDecoderDoesNotDrainObsoletePictures() throws {
        var inbox = VideoDecodeInbox()
        inbox.reset(connection: 1)
        let ticket = try XCTUnwrap(inbox.offer(frame(delta, at: 1)))
        guard case .requestSync(1)? = inbox.next(ticket, now: 1.2) else { return XCTFail("Stale picture") }
        XCTAssertEqual(inbox.bytes, 0)
        XCTAssertNil(inbox.next(ticket, now: 1.2))
    }

    func testTicketAndOwnerBothExpireOnReset() throws {
        var inbox = VideoDecodeInbox()
        inbox.reset(connection: 1)
        let old = try XCTUnwrap(inbox.offer(frame(delta, at: 0)))
        inbox.restart()
        let second = try XCTUnwrap(inbox.offer(frame(sync, at: 1, key: true)))
        XCTAssertNil(inbox.next(old, now: 1))
        inbox.reset(connection: 2)
        XCTAssertNil(inbox.offer(frame(delta, at: 2)))
        let current = try XCTUnwrap(inbox.offer(frame(sync, at: 2, key: true, owner: 2)))
        XCTAssertNil(inbox.next(second, now: 2))
        guard case .decode(let latest)? = inbox.next(current, now: 2) else { return XCTFail("Lost replacement") }
        XCTAssertEqual(latest.format.connection, 2)
    }

    func testByteAndParameterLimits() throws {
        var inbox = VideoDecodeInbox(maxBytes: 4)
        inbox.reset(connection: 1)
        let ticket = try XCTUnwrap(inbox.offer(frame(delta, at: 0)))
        guard case .requestSync(1)? = inbox.next(ticket, now: 0) else { return XCTFail("Exceeded bytes") }
        XCTAssertEqual(inbox.bytes, 0)
        let malicious = Data([0,0,1,0x67]) + Data(repeating: 1, count: 65536) + Data([0,0,1,0x68,1])
        XCTAssertNil(VideoAccessUnit.parse(malicious, codec: .h264))
    }
}
