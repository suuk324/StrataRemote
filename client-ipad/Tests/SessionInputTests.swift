import XCTest
@testable import LumaDeskProtocol

final class SessionInputTests: XCTestCase {
    func testLossOfFocusCancelsEachHeldContactAndNeutralizesGamepadOnce() {
        var inputs = HeldInputReleases()
        inputs.record([
            .touchContact(id: 1, phase: 0, xNorm: 1, yNorm: 2),
            .touchContact(id: 1, phase: 1, xNorm: 7, yNorm: 9),
            .touchContact(id: 2, phase: 0, xNorm: 1, yNorm: 2),
            .touchContact(id: 2, phase: 2, xNorm: 5, yNorm: 6),
            .penContact(phase: 0, xNorm: 8, yNorm: 9, pressure: 1, tiltX: 0, tiltY: 1, buttons: 0),
            .gamepadState(buttons: 0, lt: 0, rt: 2, lx: 0, ly: 0, rx: 0, ry: 0),
            .mouseButton(button: 1, down: true), .mouseButton(button: 1, down: true),
            .keyEvent(vk: 3, scancode: 4, down: true, extended: true)
        ])
        let releases: Set<InputEvent> = [
            .touchContact(id: 1, phase: 3, xNorm: 7, yNorm: 9),
            .penContact(phase: 3, xNorm: 8, yNorm: 9, pressure: 0, tiltX: 0, tiltY: 0, buttons: 0),
            .gamepadState(buttons: 0, lt: 0, rt: 0, lx: 0, ly: 0, rx: 0, ry: 0),
            .mouseButton(button: 1, down: false),
            .keyEvent(vk: 3, scancode: 4, down: false, extended: true)
        ]
        XCTAssertEqual(Set(inputs.take()), releases)
        inputs.record(Array(releases))
        XCTAssertTrue(inputs.take().isEmpty)
    }

    func testQueuedMotionPreservesClicksDisplacementAndSessionBoundaries() {
        let motion = PendingPointerMotion()
        let queue = DispatchQueue(label: "test.pointer.serial")
        var output = [[InputEvent]]()
        func add(_ event: InputEvent, generation: UInt64 = 1) {
            motion.submit([event], generation: generation, to: queue) { output.append($0) }
        }
        let click = InputEvent.mouseButton(button: 1, down: true)
        queue.suspend()
        for x in 0..<1000 { add(.mouseMoveAbs(xNorm: UInt16(x), yNorm: 0)) }
        add(click)
        add(.mouseMoveRel(dx: 1, dy: -1))
        add(.mouseMoveRel(dx: 2, dy: 3))
        add(.mouseMoveRel(dx: .max, dy: 0))
        motion.seal()
        add(.mouseMoveRel(dx: -1, dy: 0))
        add(.mouseMoveRel(dx: -2, dy: 0), generation: 2)
        queue.resume()
        queue.sync {}
        XCTAssertEqual(output, [
            [.mouseMoveAbs(xNorm: 999, yNorm: 0)], [click], [.mouseMoveRel(dx: 3, dy: 2)],
            [.mouseMoveRel(dx: .max, dy: 0)], [.mouseMoveRel(dx: -1, dy: 0)], [.mouseMoveRel(dx: -2, dy: 0)]
        ])
    }
}
