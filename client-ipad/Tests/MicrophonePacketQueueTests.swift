import Foundation
import XCTest
@testable import LumaDeskProtocol

final class MicrophonePacketQueueTests: XCTestCase {
    private let delivery = DispatchQueue(label: "test.microphone.delivery")

    func testCongestionKeepsAtMostSixtyMillisecondsForBothPacketSizes() {
        for frames in [UInt16(480), UInt16(960)] {
            let limit = 2_880 / Int(frames)
            let delivered = expectation(description: "latest packets")
            delivered.expectedFulfillmentCount = limit
            var received = [UInt8]()
            let packets = MicrophonePacketQueue(deliveryQueue: delivery, now: { 100 }) { data, count, rms in
                dispatchPrecondition(condition: .onQueue(self.delivery))
                XCTAssertEqual(count, frames)
                XCTAssertEqual(rms, 0.5)
                received.append(data[0])
                delivered.fulfill()
            }
            delivery.sync {
                for index in 0..<100 {
                    packets.enqueue(Data([UInt8(index)]), frames: frames, rms: 0.5)
                }
            }
            withExtendedLifetime(packets) {
                wait(for: [delivered], timeout: 3)
                XCTAssertEqual(delivery.sync { received }, ((100 - limit)..<100).map { UInt8($0) })
            }
        }
    }

    func testExpiredPacketsAreSkippedEvenWhenNotFull() {
        var time: UInt64 = 0
        var received = [UInt8]()
        let packets = MicrophonePacketQueue(deliveryQueue: delivery, now: { time }) { data, _, _ in
            received.append(data[0])
        }
        delivery.sync {
            packets.enqueue(Data([1]), frames: 480, rms: 0)
            time = 1
            packets.enqueue(Data([2]), frames: 480, rms: 0)
            time = 60_000_000
        }
        withExtendedLifetime(packets) {
            XCTAssertEqual(delivery.sync { received }, [2])
        }
    }

    func testStoppingATapCancelsPendingAndLateSamplesAcrossRestart() {
        var received = [UInt8]()
        let old = MicrophonePacketQueue(deliveryQueue: delivery, now: { 5 }) { _, _, _ in
            XCTFail("old audio reached the new request")
        }
        let current = MicrophonePacketQueue(deliveryQueue: delivery, now: { 5 }) { data, _, _ in
            received.append(data[0])
        }
        delivery.sync {
            old.enqueue(Data([1]), frames: 480, rms: 0)
            old.cancel()
            current.enqueue(Data([2]), frames: 960, rms: 0)
            old.enqueue(Data([3]), frames: 480, rms: 0)
        }
        withExtendedLifetime((old, current)) {
            XCTAssertEqual(delivery.sync { received }, [2])
        }
    }
}
