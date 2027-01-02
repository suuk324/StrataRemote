import Foundation

/// One V5 picture. Only a complete parameter group may replace the current
/// description. PiP and VideoToolbox consume the same validated sample.
struct VideoAccessUnit {
    struct Headers: Equatable {
        let vps: Data?
        let sps: Data
        let pps: Data
    }

    let headers: Headers?
    let randomAccess: Bool
    let avcc: Data
    var independent: Bool { randomAccess && headers != nil }
    static let byteLimit = 8 * 1024 * 1024

    static func parse(_ input: Data, codec: VideoCodecId) -> VideoAccessUnit? {
        guard !input.isEmpty, input.count <= byteLimit else { return nil }
        return input.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) -> VideoAccessUnit? in
            let hevc = codec == .hevc
            func start(_ offset: Int) -> (prefix: Int, body: Int)? {
                var i = offset + 2
                while i < bytes.count {
                    if bytes[i] == 1 && bytes[i-1] == 0 && bytes[i-2] == 0 {
                        let four = i >= offset + 3 && bytes[i-3] == 0
                        return (i - (four ? 3 : 2), i + 1)
                    }
                    i += 1
                }
                return nil
            }
            guard let first = start(0), bytes[..<first.prefix].allSatisfy({ $0 == 0 }) else { return nil }
            var cursor = first.body
            var params = [Data?](repeating: nil, count: 3)
            var sync: Bool?
            var avcc = Data()
            var count = 0
            while true {
                count += 1
                guard count <= 512 else { return nil }
                let next = start(cursor)
                let end = next?.prefix ?? bytes.count
                let size = end - cursor
                guard size >= (hevc ? 3 : 2), bytes[cursor] & 0x80 == 0,
                      !hevc || bytes[cursor+1] & 7 != 0 else { return nil }
                let type = Int(hevc ? (bytes[cursor] >> 1) & 63 : bytes[cursor] & 31)
                let isHeader = hevc ? (32...34).contains(type) : (7...8).contains(type)
                let picture = hevc ? type <= 31 : (1...5).contains(type)
                if isHeader {
                    guard sync == nil, size <= 64 * 1024 else { return nil }
                    let slot = type - (hevc ? 32 : 6)
                    let data = Data(bytes[cursor..<end])
                    if let prior = params[slot], prior != data { return nil }
                    params[slot] = data
                } else if picture {
                    let isSync = hevc ? (16...21).contains(type) : type == 5
                    if let previous = sync, previous != isSync { return nil }
                    if sync == nil { avcc.reserveCapacity(input.count) }
                    sync = isSync
                    var length = UInt32(size).bigEndian
                    withUnsafeBytes(of: &length) { avcc.append(contentsOf: $0) }
                    avcc.append(contentsOf: bytes[cursor..<end])
                }
                guard let next else { break }
                cursor = next.body
            }
            var headers: Headers?
            if params.contains(where: { $0 != nil }) {
                guard let sps = params[1], let pps = params[2], !hevc || params[0] != nil else { return nil }
                headers = Headers(vps: params[0], sps: sps, pps: pps)
            }
            guard headers != nil || sync != nil else { return nil }
            return VideoAccessUnit(headers: headers, randomAccess: sync == true, avcc: avcc)
        }
    }
}

/// Bound the compressed backlog independently of the number of dispatch blocks.
/// Exactly one worker drains this inbox. A new epoch retires scheduled work
/// before it can consume a picture from a replacement connection.
struct VideoDecodeInbox {
    struct Frame {
        let format: DecoderInputFormat
        let arrival: TimeInterval
        let data: Data
        let parsed: VideoAccessUnit?

        init(format: DecoderInputFormat, arrival: TimeInterval, data: Data, syncHint: Bool) {
            self.format = format
            self.arrival = arrival
            // A verified independent picture can supersede a backlog. Predicted
            // pictures stay compressed until the decoder is ready for them.
            if syncHint, let unit = VideoAccessUnit.parse(data, codec: format.codec) {
                self.parsed = unit
                self.data = Data()
            } else {
                self.parsed = nil
                self.data = data
            }
        }

        var cost: Int {
            guard let parsed else { return data.count }
            var total = parsed.avcc.count
            if let h = parsed.headers { total += (h.vps?.count ?? 0) + h.sps.count + h.pps.count }
            return total
        }
    }

    enum Work {
        case decode(Frame)
        case requestSync(UInt64)
    }

    private var connection: UInt64?
    private var epoch: UInt64 = 0
    private var frames: [Frame] = []
    private(set) var bytes = 0
    private(set) var awaitingSync = false
    private var request = false
    private var scheduled = false
    private let maxCount: Int
    private let maxBytes: Int
    private let maxAge: TimeInterval

    init(maxCount: Int = 8, maxBytes: Int = VideoAccessUnit.byteLimit, maxAge: TimeInterval = 0.15) {
        self.maxCount = maxCount
        self.maxBytes = maxBytes
        self.maxAge = maxAge
    }

    mutating func reset(connection: UInt64?) {
        self.connection = connection
        epoch &+= 1
        scheduled = false
        clear()
    }

    mutating func restart() {
        reset(connection: connection)
    }

    private mutating func clear() {
        frames.removeAll(keepingCapacity: true)
        bytes = 0
        request = false
        awaitingSync = false
    }

    private mutating func overflow() {
        clear()
        awaitingSync = true
        request = true
    }

    mutating func offer(_ frame: Frame) -> UInt64? {
        guard connection == frame.format.connection else { return nil }
        let independent = frame.parsed?.independent == true
        if independent { clear() }
        let stale = frames.first.map { frame.arrival - $0.arrival >= maxAge } ?? false
        if awaitingSync || stale || frames.count >= maxCount || frame.cost > maxBytes - bytes {
            overflow()
        } else {
            frames.append(frame)
            bytes += frame.cost
        }
        guard !scheduled else { return nil }
        scheduled = true
        return epoch
    }

    mutating func next(_ ticket: UInt64, now: TimeInterval) -> Work? {
        guard ticket == epoch, let connection else { return nil }
        if let first = frames.first, now - first.arrival >= maxAge { overflow() }
        if request {
            request = false
            return .requestSync(connection)
        }
        if !frames.isEmpty {
            let frame = frames.removeFirst()
            bytes -= frame.cost
            return .decode(frame)
        }
        scheduled = false
        return nil
    }
}
