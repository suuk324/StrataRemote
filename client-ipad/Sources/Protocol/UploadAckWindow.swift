/// Windows writes chunks in order and may return one ACK for several writes.
/// Each ACK carries the start offset of the last accepted chunk.
struct UploadAckWindow {
    private var initOffset: UInt64?
    private var chunkOffsets: [UInt64] = []

    var isEmpty: Bool { initOffset == nil && chunkOffsets.isEmpty }
    var canSendChunk: Bool { initOffset == nil && chunkOffsets.count < 4 }

    mutating func sentInit(at offset: UInt64) {
        initOffset = offset
    }

    mutating func sentChunk(at offset: UInt64) {
        chunkOffsets.append(offset)
    }

    mutating func acknowledge(_ offset: UInt64) -> Bool {
        if let expected = initOffset {
            guard offset == expected else { return false }
            initOffset = nil
            return true
        }
        guard let index = chunkOffsets.firstIndex(of: offset) else { return false }
        chunkOffsets.removeFirst(index + 1)
        return true
    }
}
