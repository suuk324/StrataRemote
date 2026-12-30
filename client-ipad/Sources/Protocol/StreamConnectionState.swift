enum StreamConnectionState: Equatable {
    case idle
    case connecting(String)
    case streaming
    case reconnecting(Int, String)
    case disconnecting
    case failed(String)

    // Both desktop and headless sessions enter .streaming before the first upload.
    func fileTransferGeneration(_ generation: UInt64) -> UInt64? {
        self == .streaming ? generation : nil
    }

    // A new transport can exist before the main queue replaces the previous UI.
    func operationOwner(displayed: UInt64?, transport: UInt64) -> UInt64? {
        guard displayed == transport else { return nil }
        return fileTransferGeneration(transport)
    }
}

/// Await a presentation at startup, after switching sources, or following
/// a decode failure. A static desktop needs no timer once it has presented.
struct FirstFrameWait {
    enum Action: Equatable {
        case requestKeyframe
        case offerRetry
    }

    private static let delays: [Double] = [1.5, 2.5, 4, 6]
    private var step = 0
    private var waitingSince: Double
    private(set) var presentedAt: Double?

    init(waitingSince: Double = 0) {
        self.waitingSince = waitingSince
    }

    func ready(connected: Bool, headless: Bool) -> Bool {
        connected && (headless || presentedAt != nil)
    }

    func desktopReady(connected: Bool, headless: Bool) -> Bool {
        connected && !headless && presentedAt != nil
    }

    // A new surface must present its own picture. Losing the surface while
    // still waiting must not replenish an already spent recovery budget.
    mutating func requireNewPresentation(at time: Double) {
        if presentedAt != nil { step = 0 }
        waitingSince = time
        presentedAt = nil
    }

    var nextDelay: Double? {
        guard presentedAt == nil, step < Self.delays.count else { return nil }
        return Self.delays[step]
    }

    mutating func timerFired() -> Action? {
        guard nextDelay != nil else { return nil }
        step += 1
        return step == Self.delays.count ? .offerRetry : .requestKeyframe
    }

    // A reconnect, manual retry and an early decoder error all compete
    // for the same first request. Only the timer can spend the remaining two.
    mutating func takeImmediateRequest() -> Bool {
        guard presentedAt == nil, step == 0 else { return false }
        step += 1
        return true
    }

    mutating func shouldRecoverFromDecodeError(at time: Double) -> Bool {
        if presentedAt != nil { self = FirstFrameWait(waitingSince: time) }
        return takeImmediateRequest()
    }

    mutating func recordPresentation(at time: Double) -> Bool {
        guard presentedAt == nil, time > 0, time >= waitingSince else { return false }
        presentedAt = time
        return true
    }
}

/// The foreground and Metal surface callbacks can arrive in either order.
struct DesktopPresentation {
    enum Change { case suspended, resumed, unchanged }
    private var foreground = true
    private var attached = false
    var active: Bool { foreground && attached }

    mutating func update(foreground: Bool? = nil, attached: Bool? = nil) -> Change {
        let wasActive = active
        if let foreground { self.foreground = foreground }
        if let attached { self.attached = attached }
        guard wasActive != active else { return .unchanged }
        return active ? .resumed : .suspended
    }
}
