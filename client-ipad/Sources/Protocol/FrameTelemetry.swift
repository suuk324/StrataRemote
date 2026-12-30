import Foundation

/// The source advances only when a decoded image becomes the renderer's
/// current image. Pointer redraws and repeated draws of that image don't count.
struct VideoSubmissionTracker {
    private(set) var revision: UInt64 = 0
    private var committed: UInt64 = 0

    mutating func advance() { revision &+= 1 }

    mutating func commit(_ drawn: UInt64) -> Bool {
        // Ignore an older draw that returns after a newer submission.
        let advance = drawn &- committed
        guard advance > 0, advance < (UInt64(1) << 63) else { return false }
        committed = drawn
        return true
    }
}

struct FrameRates: Equatable {
    let received: Int
    let decoded: Int
    let submitted: Int
    let decodeMs: Double?

    var label: String { "接收 \(received) · 解码 \(decoded) · 提交 \(submitted) fps" }
}

/// One shared time base for transport frames, decoder output and Metal
/// command submissions. Protected by the session's decodeMetricsLock.
struct FrameRateWindow {
    enum Event { case received, decoded(Double), submitted }

    private let generation: UInt64
    private var start: Double
    private var received = 0
    private var decoded = 0
    private var submitted = 0
    private var lastDecodeMs: Double?
    private(set) var sawVideo = false

    init(generation: UInt64, start: Double) {
        self.generation = generation
        self.start = start
    }

    mutating func record(_ event: Event, generation: UInt64) {
        guard generation == self.generation else { return }
        switch event {
        case .received:
            received += 1
            sawVideo = true
        case let .decoded(ms):
            decoded += 1
            if ms.isFinite && ms >= 0 { lastDecodeMs = ms }
        case .submitted:
            submitted += 1
        }
    }

    mutating func sample(at time: Double) -> FrameRates? {
        let duration = time - start
        guard duration.isFinite, duration >= 0.25 else { return nil }
        func rate(_ count: Int) -> Int { Int((Double(count) / duration).rounded()) }
        let sample = FrameRates(received: rate(received), decoded: rate(decoded),
                                submitted: rate(submitted), decodeMs: lastDecodeMs)
        start = time
        received = 0
        decoded = 0
        submitted = 0
        lastDecodeMs = nil
        return sample
    }
}

enum StreamDiagnostic {
    /// A queued automatic paste must still refer to the exact change the
    /// watcher observed. The user can always send a new item manually.
    static func canSync(observed: Int?, current: Int) -> Bool {
        observed == nil || observed == current
    }

    // No free-form strings, IDs, device names, IP addresses or route details.
    static func json(route: String, target: UInt32?, rates: FrameRates?, rttMs: Double?) -> String {
        let kind: String
        switch route {
        case "lan", "usb", "mesh", "ipv6_direct", "p2p", "turn_udp", "turn_tcp", "turn_tls", "relay":
            kind = route
        case "upnp", "ipv4_direct", "5g_punch":
            kind = "p2p"
        default:
            kind = "unknown"
        }
        var fields: [String: Any] = [
            "schema": "strata.sample.v1", "platform": "ios", "route": kind
        ]
        if let target, target > 0 { fields["target_fps"] = Int(target) }
        if let rates {
            fields["received_fps"] = rates.received
            fields["decoded_fps"] = rates.decoded
            fields["submitted_fps"] = rates.submitted
        }
        if let rttMs, rttMs.isFinite && rttMs >= 0 { fields["rtt_ms"] = rttMs }
        guard let data = try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys]) else {
            return #"{"schema":"strata.sample.v1","platform":"ios","route":"unknown"}"#
        }
        return String(decoding: data, as: UTF8.self)
    }
}
