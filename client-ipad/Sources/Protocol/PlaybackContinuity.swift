/// Deadlines use the same clock on both sides of the 48 kHz playback buffer.
/// A suspended output callback must not delay expiry of an old fragment.
struct PlaybackContinuity {
    private var freshSince: Double?

    func expired(at now: Double, maxFrames: Int) -> Bool {
        guard let freshSince else { return false }
        return now >= freshSince + Double(maxFrames) / 48_000
    }

    mutating func pushed(at now: Double, ready: Bool) {
        // While priming, sparse fragments cannot extend the first deadline.
        if freshSince == nil || ready { freshSince = now }
    }

    static func acceptsPacket(receivedAt: Double, now: Double, resetAt: Double) -> Bool {
        // The longest current playback target is 110 ms on high-jitter routes.
        receivedAt >= resetAt && now < receivedAt + 0.110
    }
}
