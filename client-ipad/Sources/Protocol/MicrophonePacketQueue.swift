import Foundation

/// One queue per input tap. A congested transport can hold at most 60 ms
/// of encoded 48 kHz audio and one pending dispatch block.
final class MicrophonePacketQueue {
    private struct Packet {
        let data: Data
        let frames: UInt16
        let rms: Float
        let receivedAt: UInt64
    }

    private static let frameLimit = 2_880
    private static let ageLimitNs: UInt64 = 60_000_000
    private let lock = NSLock()
    private let deliveryQueue: DispatchQueue
    private let now: () -> UInt64
    private let onChunk: (Data, UInt16, Float) -> Void
    private var pending = [Packet]()
    private var frames = 0
    private var scheduled = false
    private var cancelled = false

    init(deliveryQueue: DispatchQueue,
         now: @escaping () -> UInt64 = { DispatchTime.now().uptimeNanoseconds },
         onChunk: @escaping (Data, UInt16, Float) -> Void) {
        self.deliveryQueue = deliveryQueue
        self.now = now
        self.onChunk = onChunk
    }

    func enqueue(_ data: Data, frames count: UInt16, rms: Float) {
        guard !data.isEmpty, count == 480 || count == 960 else { return }
        lock.lock()
        guard !cancelled else { lock.unlock(); return }
        while frames + Int(count) > Self.frameLimit {
            frames -= Int(pending.removeFirst().frames)
        }
        pending.append(Packet(data: data, frames: count, rms: rms, receivedAt: now()))
        frames += Int(count)
        let wake = !scheduled
        scheduled = true
        lock.unlock()
        if wake { schedule() }
    }

    func cancel() {
        lock.lock()
        cancelled = true
        pending.removeAll()
        frames = 0
        lock.unlock()
    }

    private func schedule() {
        deliveryQueue.async { [weak self] in self?.deliver() }
    }

    private func deliver() {
        lock.lock()
        var next: Packet?
        let time = now()
        while !pending.isEmpty {
            let packet = pending.removeFirst()
            frames -= Int(packet.frames)
            if time &- packet.receivedAt < Self.ageLimitNs {
                next = packet
                break
            }
        }
        let more = !pending.isEmpty
        scheduled = more
        lock.unlock()

        // Never hold the capture lock over a native send. Yield after each
        // packet so mouse, keyboard and stop commands can run between sends.
        if let next { onChunk(next.data, next.frames, next.rms) }
        if more { schedule() }
    }
}
