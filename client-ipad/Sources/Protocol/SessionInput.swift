import Foundation

/// A view can disappear before the individual UP messages arrive. Keep a
/// release for each currently held input, using the latest contact position.
struct HeldInputReleases {
    private var keys = Set<InputEvent>()
    private var touches = [UInt32: InputEvent]()
    private var pen: InputEvent?
    private var gamepad: InputEvent?

    mutating func record(_ events: [InputEvent]) {
        for event in events {
            switch event {
            case let .touchContact(id, phase, x, y):
                if phase == 0 || phase == 1 {
                    touches[id] = .touchContact(id: id, phase: 3, xNorm: x, yNorm: y)
                } else if event.isRelease {
                    touches[id] = nil
                }
            case let .penContact(phase, x, y, _, _, _, _):
                if phase == 0 || phase == 1 {
                    pen = .penContact(phase: 3, xNorm: x, yNorm: y, pressure: 0, tiltX: 0, tiltY: 0, buttons: 0)
                } else if event.isRelease {
                    pen = nil
                }
            case .gamepadState:
                gamepad = event.isRelease ? nil : .gamepadState(buttons: 0, lt: 0, rt: 0, lx: 0, ly: 0, rx: 0, ry: 0)
            default:
                guard let release = event.trackedRelease else { continue }
                if event.isRelease { keys.remove(release) } else { keys.insert(release) }
            }
        }
    }

    mutating func take() -> [InputEvent] {
        var releases = Array(keys)
        releases.append(contentsOf: touches.values)
        if let pen { releases.append(pen) }
        if let gamepad { releases.append(gamepad) }
        self = HeldInputReleases()
        return releases
    }
}

/// Only an adjacent, undelivered pointer move may be replaced. A click,
/// keyboard batch, release or change of connection closes the pending slot.
final class PendingPointerMotion {
    private final class Slot {
        let generation: UInt64
        var event: InputEvent
        init(_ event: InputEvent, generation: UInt64) {
            self.event = event
            self.generation = generation
        }
    }

    private let lock = NSLock()
    private var pending: Slot?

    func seal() {
        lock.lock()
        pending = nil
        lock.unlock()
    }

    func submit(_ events: [InputEvent], generation: UInt64, to queue: DispatchQueue,
                deliver: @escaping ([InputEvent]) -> Void) {
        guard let first = events.first else { return }
        lock.lock()
        defer { lock.unlock() }
        if events.count == 1 {
            switch first {
            case .mouseMoveAbs, .mouseMoveRel:
                if let slot = pending, slot.generation == generation {
                    switch (slot.event, first) {
                    case (.mouseMoveAbs, .mouseMoveAbs):
                        slot.event = first
                        return
                    case let (.mouseMoveRel(dx, dy), .mouseMoveRel(x, y)):
                        if let sx = Int16(exactly: Int(dx) + Int(x)), let sy = Int16(exactly: Int(dy) + Int(y)) {
                            slot.event = .mouseMoveRel(dx: sx, dy: sy)
                            return
                        }
                    default: break
                    }
                }
                let slot = Slot(first, generation: generation)
                pending = slot
                queue.async {
                    self.lock.lock()
                    if self.pending === slot { self.pending = nil }
                    let event = slot.event
                    self.lock.unlock()
                    deliver([event])
                }
                return
            default: break
            }
        }
        pending = nil
        queue.async { deliver(events) }
    }
}
