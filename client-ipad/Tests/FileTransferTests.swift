import XCTest
@testable import LumaDeskProtocol

final class FileTransferTests: XCTestCase {
    func testPhotoPickerIsReadyBeforeAnyTransferAndInvalidatedOnDisconnect() {
        let ready = StreamConnectionState.streaming
        XCTAssertEqual(ready.fileTransferGeneration(1), 1)
        XCTAssertEqual(ready.fileTransferGeneration(2), 2)
        let inactive: [StreamConnectionState] = [
            .idle, .connecting("host"), .reconnecting(1, "roaming"), .disconnecting, .failed("offline")
        ]
        for state in inactive {
            XCTAssertNil(state.fileTransferGeneration(1))
        }
    }

    func testCoalescedAckAllowsNextWindowAndCompletion() {
        var acks = UploadAckWindow()
        acks.sentInit(at: 0)
        XCTAssertFalse(acks.canSendChunk)
        XCTAssertFalse(acks.acknowledge(1))
        XCTAssertTrue(acks.acknowledge(0))

        let size: UInt64 = 48 * 1024
        for index in 0..<4 {
            XCTAssertTrue(acks.canSendChunk)
            acks.sentChunk(at: UInt64(index) * size)
        }
        XCTAssertFalse(acks.canSendChunk)
        XCTAssertTrue(acks.acknowledge(3 * size))
        XCTAssertTrue(acks.canSendChunk)
        XCTAssertTrue(acks.isEmpty)

        acks.sentChunk(at: 4 * size)
        XCTAssertTrue(acks.acknowledge(4 * size))
        XCTAssertTrue(acks.isEmpty)
    }

    func testResumeAndPartialAckPreserveLaterChunks() {
        var acks = UploadAckWindow()
        acks.sentInit(at: 100)
        XCTAssertFalse(acks.acknowledge(0))
        XCTAssertFalse(acks.isEmpty)
        XCTAssertTrue(acks.acknowledge(100))
        acks.sentChunk(at: 100)
        acks.sentChunk(at: 120)
        acks.sentChunk(at: 140)
        XCTAssertTrue(acks.acknowledge(120))
        XCTAssertFalse(acks.acknowledge(100))
        XCTAssertFalse(acks.acknowledge(120))
        XCTAssertFalse(acks.acknowledge(160))
        XCTAssertFalse(acks.isEmpty)
        XCTAssertTrue(acks.acknowledge(140))
        XCTAssertTrue(acks.isEmpty)
    }
}
