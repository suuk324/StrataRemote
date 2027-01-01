import Foundation

/// One transport owner on netQueue. Desktop presentation and control
/// permission remain separate gates. See protocol/session_lifecycle.tsv.
struct SessionLifecycle {
    enum Stage: String, CaseIterable {
        case connecting, online, recovering, closing, ended
    }

    enum Event: String, CaseIterable {
        case progress, ready, route, interrupt, close, closed, finish, unknown

        init(wire: String) {
            switch wire.lowercased() {
            case "connecting_lan", "connecting_p2p", "punching_5g", "relay", "connecting_relay", "turn_relay":
                self = .progress
            case "connected_lan", "connected_p2p", "connected_relay", "connected", "streaming":
                self = .ready
            case "upgrading_direct": self = .route
            case "reconnecting": self = .interrupt
            case "closed", "disconnected", "error", "failed": self = .closed
            default: self = .unknown
            }
        }
    }

    enum Effect: String {
        case ignore, progress, opened, route, paused, resumed, closing, ended
    }

    private(set) var stage: Stage = .connecting
    private(set) var recoveryCount = 0
    var online: Bool { stage == .online }
    var stopping: Bool { stage == .closing || stage == .ended }

    // A terminal transport notification is not the user's disconnect ACK.
    // While closing, the owner keeps the single completion until teardown.
    @discardableResult
    mutating func receive(_ event: Event) -> Effect {
        guard stage != .ended else { return .ignore }
        if event == .finish {
            stage = .ended
            return .ended
        }
        guard stage != .closing else { return .ignore }
        switch event {
        case .progress:
            return stage == .connecting ? .progress : .ignore
        case .ready:
            if online { return .route }
            let fresh = stage == .connecting
            stage = .online
            return fresh ? .opened : .resumed
        case .route:
            return online ? .route : .ignore
        case .interrupt where online:
            stage = .recovering
            recoveryCount += 1
            return .paused
        case .close:
            stage = .closing
            return .closing
        case .closed:
            stage = .ended
            return .ended
        default:
            return .ignore
        }
    }
}

/// netQueue owns mutations. The rendering and main queues can only observe
/// a snapshot, so a check never mixes two owners or reads partially reset state.
final class SessionTransport {
    struct Snapshot {
        fileprivate(set) var generation: UInt64 = 0
        fileprivate(set) var lifecycle = SessionLifecycle()
        fileprivate(set) var headless = false
        fileprivate(set) var clipboardEnabled = true

        func acceptsMedia(_ owner: UInt64) -> Bool {
            generation == owner && !headless &&
                (lifecycle.stage == .connecting || lifecycle.online)
        }

        func acceptsClipboard(_ owner: UInt64) -> Bool {
            generation == owner && lifecycle.online && clipboardEnabled
        }
    }

    private let lock = NSLock()
    private var value = Snapshot()

    init() { value.lifecycle.receive(.finish) }

    var snapshot: Snapshot {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func begin(headless: Bool) {
        lock.lock()
        defer { lock.unlock() }
        precondition(value.lifecycle.stage == .ended)
        value.headless = headless
        value.lifecycle = SessionLifecycle()
    }

    func retire() {
        lock.lock()
        defer { lock.unlock() }
        value.generation &+= 1
        value.lifecycle.receive(.finish)
    }

    func setClipboard(_ enabled: Bool) {
        lock.lock()
        defer { lock.unlock() }
        value.clipboardEnabled = enabled
    }

    @discardableResult
    func receive(_ event: SessionLifecycle.Event, headless: Bool = false) -> SessionLifecycle.Effect {
        lock.lock()
        defer { lock.unlock() }
        let effect = value.lifecycle.receive(event)
        if effect == .opened && headless { value.headless = true }
        return effect
    }
}
