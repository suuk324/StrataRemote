// Runs on the session queue. Decoder failures and transport loss are
// independent signals: a blocked reference has never reached VideoToolbox.
struct VideoRecoveryPolicy {
    struct Limit: Equatable {
        let width: UInt32
        let height: UInt32
        let fps: UInt32
        let kbps: UInt32
    }
    enum Action: Equatable {
        case none, refresh, reduce(Limit)
    }

    private var last: (time: Double, repairs: UInt64, drops: UInt64, nacks: UInt64)?
    private var previousRepair = false
    private var streak = 0
    private var refreshed = false
    private var stage = 0
    private var settleUntil = 0.0
    private var failures: [Double] = []
    private var manual = false

    mutating func selectManualQuality() {
        manual = true
        interrupt()
    }

    mutating func interrupt() {
        last = nil
        previousRepair = false
        streak = 0
        refreshed = false
        failures.removeAll()
    }

    private mutating func step(_ request: StartStreamRequest, at time: Double) -> Action {
        guard !manual, !request.hdr10, !request.yuv444, request.fps <= 60,
              time >= settleUntil, stage < 2 else { return .none }
        let saver = request.codec == "h264" && request.fps <= 30 &&
            request.width > 0 && request.width <= 1280 && request.height > 0 && request.height <= 720
        let lastStep = stage == 1 || saver
        let width: UInt32 = lastStep ? 960 : 1280
        let height: UInt32 = lastStep ? 540 : 720
        let limit = Limit(width: request.width == 0 ? width : min(request.width, width),
                          height: request.height == 0 ? height : min(request.height, height),
                          fps: min(request.fps, lastStep ? 24 : 30),
                          kbps: min(request.bitrateKbps, lastStep ? 1600 : 4500))
        stage = lastStep ? 2 : 1
        settleUntil = time + 3
        interrupt()
        if request.codec == "h264", limit.width == request.width, limit.height == request.height,
           limit.fps == request.fps, limit.kbps == request.bitrateKbps { return .none }
        return .reduce(limit)
    }

    mutating func decoderFailed(at time: Double, request: StartStreamRequest) -> Action {
        guard !manual, request.codec == "hevc", stage == 0, time.isFinite else { return .none }
        failures.removeAll { time < $0 || time - $0 > 8 }
        if let previous = failures.last, time - previous < 0.25 { return .none }
        failures.append(time)
        guard failures.count >= 3 else { return .none }
        return step(request, at: time)
    }

    mutating func sample(at time: Double, repairs: UInt64, drops: UInt64, loss: Double,
                         rates: FrameRates?, request: StartStreamRequest, nacks: UInt64 = 0) -> Action {
        let previous = last
        last = (time, repairs, drops, nacks)
        let canBridge = previousRepair && streak > 0
        previousRepair = false
        guard let previous, let rates, (0.5...2).contains(time - previous.time),
              time >= settleUntil, repairs >= previous.repairs, drops >= previous.drops,
              nacks >= previous.nacks,
              rates.submitted <= min(15, max(8, Int(request.fps) / 4)) else {
            streak = 0
            return .none
        }
        // Missing shards can prevent a whole picture from reaching the decoder.
        // Bridge at most one rate-limited RFI interval with independent evidence.
        let blocked = drops > previous.drops
        let highLoss = (8...100).contains(loss)
        let missing = nacks > previous.nacks && highLoss
        previousRepair = repairs > previous.repairs
        guard (previousRepair && (blocked || missing || (rates.received > 0 && highLoss))) ||
              (canBridge && blocked && missing) else {
            streak = 0
            return .none
        }
        streak = min(5, streak + 1)
        if streak >= 2 && !refreshed {
            refreshed = true
            return .refresh
        }
        return streak >= 5 ? step(request, at: time) : .none
    }
}
