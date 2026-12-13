import SwiftUI
import UIKit

/// V5/V2 Single-Layer UIKit 10-Finger Multi-Touch Game Keymap Overlay:
/// - Tracks EVERY active finger independently by `ObjectIdentifier(UITouch)` (true 10-finger simultaneous!).
/// - Passes untouched screen areas through to the underlying `StreamSurfaceView` (`point(inside:with:)`).
/// - Supports all 12 v2 widget kinds (`wasdJoystick`, `lookPad`, `keyButton`, `mouseButton`,
///   `mobaSkillWheel`, `comboKeys`, `macroSequence`, `mouseWheel`, `crosshair`,
///   `gamepadStick`, `gamepadButton`, `screenTap`) plus `dragToAim` & per-item shapes/opacity.
/// - Releases all held keys/buttons/gamepad states cleanly on `touchesCancelled` / editMode / view removal.
struct MultiTouchGameOverlayRepresentable: UIViewRepresentable {
    @ObservedObject var store: VirtualProfileStore
    @Binding var editMode: Bool
    @Binding var selectedItemId: String?
    var snapToGrid: Bool
    var sensitivity: Double
    let isPhoneLandscape: Bool
    var renderedDesktopRect: () -> CGRect = { CGRect(x: 0, y: 0, width: 1, height: 1) }
    let sendInput: ([InputEvent]) -> Void

    func makeUIView(context: Context) -> MultiTouchGameOverlayUIView {
        let view = MultiTouchGameOverlayUIView(sendInput: sendInput)
        view.onItemSelected = { id in
            DispatchQueue.main.async {
                selectedItemId = id
            }
        }
        return view
    }

    func updateUIView(_ uiView: MultiTouchGameOverlayUIView, context: Context) {
        uiView.renderedDesktopRect = renderedDesktopRect
        uiView.onItemMoved = { id, x, y in
            store.updateItems(forPhoneLandscape: isPhoneLandscape) { items in
                guard let index = items.firstIndex(where: { $0.id == id }) else { return }
                items[index].x = x
                items[index].y = y
            }
        }
        uiView.onItemTargetMoved = { id, tx, ty in
            store.updateItems(forPhoneLandscape: isPhoneLandscape) { items in
                guard let index = items.firstIndex(where: { $0.id == id }) else { return }
                items[index].targetXNorm = tx
                items[index].targetYNorm = ty
            }
        }
        uiView.onItemDeleteRequested = { id in
            store.updateItems(forPhoneLandscape: isPhoneLandscape) { $0.removeAll { $0.id == id } }
            if selectedItemId == id { selectedItemId = nil }
        }
        uiView.sensitivity = CGFloat(sensitivity)
        uiView.snapToGrid = snapToGrid
        uiView.editMode = editMode
        uiView.selectedEditItemId = selectedItemId
        uiView.applyProfile(store.currentProfile, isCompactPhone: isPhoneLandscape)
    }

    static func dismantleUIView(_ uiView: MultiTouchGameOverlayUIView, coordinator: ()) {
        uiView.releaseAllActiveTouches()
    }
}

final class MultiTouchGameOverlayUIView: UIView {
    private let sendInput: ([InputEvent]) -> Void
    var renderedDesktopRect: () -> CGRect = { CGRect(x: 0, y: 0, width: 1, height: 1) }
    var onItemMoved: ((String, Double, Double) -> Void)?
    var onItemTargetMoved: ((String, Double, Double) -> Void)?
    var onItemSelected: ((String?) -> Void)?
    var onItemDeleteRequested: ((String) -> Void)?

    var selectedEditItemId: String? {
        didSet { if selectedEditItemId != oldValue { setNeedsDisplay() } }
    }

    var snapToGrid: Bool = false {
        didSet { if snapToGrid != oldValue { setNeedsDisplay() } }
    }

    var editMode: Bool = false {
        didSet {
            if editMode != oldValue {
                editingItemId = nil
                editingTargetItemId = nil
                releaseAllActiveTouches()
                setNeedsDisplay()
            }
        }
    }
    var sensitivity: CGFloat = 1.65

    private var macroTasks: [ObjectIdentifier: [DispatchWorkItem]] = [:]
    private var macroHeldReleases: [ObjectIdentifier: InputEvent] = [:]
    private var items: [VirtualControlItem] = []
    private var overlayOpacity: CGFloat = 0.72

    private struct ActiveTouchState {
        let itemId: String
        let kind: VirtualControlKind
        var originPoint: CGPoint
        var currentPoint: CGPoint
        var prevPoint: CGPoint
        var aimRemX: CGFloat = 0
        var aimRemY: CGFloat = 0
        var activeW = false
        var activeA = false
        var activeS = false
        var activeD = false
        var activeSprint = false
        var skillCancelled = false
        var stickX: Int16 = 0
        var stickY: Int16 = 0
        var turboTimer: DispatchSourceTimer?
        var turboDown = false
    }

    private var activeTouches: [ObjectIdentifier: ActiveTouchState] = [:]
    private var toggledOnItems: Set<String> = []
    private var editingItemId: String?
    private var editingTargetItemId: String?
    private var lastSentGamepadState: VirtualGamepadSnapshot = .neutral
    private var hasSentNonNeutralGamepad = false
    private let haptic = UIImpactFeedbackGenerator(style: .light)

    init(sendInput: @escaping ([InputEvent]) -> Void) {
        self.sendInput = sendInput
        super.init(frame: .zero)
        isOpaque = false
        backgroundColor = .clear
        isMultipleTouchEnabled = true
        contentMode = .redraw
        haptic.prepare()
    }

    required init?(coder: NSCoder) { fatalError() }

    deinit {
        releaseAllActiveTouches()
    }

    func applyProfile(_ profile: VirtualControlProfile, isCompactPhone: Bool) {
        let nextItems = profile.activeItems(isCompactPhone: isCompactPhone)
        let nextOp = CGFloat(profile.opacity)
        if nextItems != items || abs(nextOp - overlayOpacity) > 0.01 {
            if nextItems != items, !editMode {
                releaseAllActiveTouches()
            }
            items = nextItems
            overlayOpacity = nextOp
            setNeedsDisplay()
        }
    }

    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
        if editMode { return true }
        return hitTestItem(at: point) != nil
    }

    private func frameFor(_ item: VirtualControlItem) -> CGRect {
        let w = CGFloat(item.size)
        let h: CGFloat
        if let explicitH = item.heightSize {
            h = CGFloat(explicitH)
        } else if item.shape == .capsule
                    && item.kind != .wasdJoystick
                    && item.kind != .gamepadStick
                    && item.kind != .lookPad
                    && item.kind != .crosshair {
            h = CGFloat(item.size) * 0.62
        } else {
            h = CGFloat(item.size)
        }
        let cx = CGFloat(item.x) * bounds.width
        let cy = CGFloat(item.y) * bounds.height
        return CGRect(x: cx - w * 0.5, y: cy - h * 0.5, width: w, height: h)
    }

    private func deleteBadgeCenter(for item: VirtualControlItem) -> CGPoint {
        let r = frameFor(item)
        return CGPoint(x: r.maxX - 4, y: r.minY + 4)
    }

    private func screenPointForDesktopTarget(targetX: Double, targetY: Double) -> CGPoint {
        let rect = renderedDesktopRect()
        let vx = rect.minX + CGFloat(max(0, min(1, targetX))) * rect.width
        let vy = rect.minY + CGFloat(max(0, min(1, targetY))) * rect.height
        return CGPoint(x: vx * bounds.width, y: vy * bounds.height)
    }

    private func desktopTargetForScreenPoint(_ pt: CGPoint) -> (Double, Double) {
        let rect = renderedDesktopRect()
        let vx = pt.x / max(bounds.width, 1)
        let vy = pt.y / max(bounds.height, 1)
        let u = Double((vx - rect.minX) / max(rect.width, 0.01))
        let v = Double((vy - rect.minY) / max(rect.height, 0.01))
        return (max(0.0, min(1.0, u)), max(0.0, min(1.0, v)))
    }

    private func hitTestItem(at pt: CGPoint) -> VirtualControlItem? {
        // Prefer smaller interactive buttons over large transparent look pads
        var padFallback: VirtualControlItem?
        for item in items.reversed() {
            if item.kind == .crosshair && !editMode { continue }
            let rect = frameFor(item)
            if item.kind == .lookPad {
                if rect.contains(pt) {
                    padFallback = item
                }
            } else {
                let hitRect = rect.insetBy(dx: -8, dy: -8)
                if hitRect.contains(pt) {
                    return item
                }
            }
        }
        return padFallback
    }

    // MARK: - 10-Finger Independent Touch Tracking

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            let pt = touch.location(in: self)

            if editMode {
                for item in items.reversed() {
                    let badge = deleteBadgeCenter(for: item)
                    if hypot(pt.x - badge.x, pt.y - badge.y) <= 18 {
                        releaseAllActiveTouches()
                        onItemDeleteRequested?(item.id)
                        return
                    }
                }
                // Allow dragging `screenTap` target crosshairs directly in edit mode
                let orderedForTarget = items.sorted { lhs, rhs in
                    (lhs.id == selectedEditItemId ? 1 : 0) < (rhs.id == selectedEditItemId ? 1 : 0)
                }
                for item in orderedForTarget.reversed() where item.kind == .screenTap {
                    let targetPt = screenPointForDesktopTarget(targetX: item.targetXNorm, targetY: item.targetYNorm)
                    if hypot(pt.x - targetPt.x, pt.y - targetPt.y) <= 24 {
                        editingTargetItemId = item.id
                        editingItemId = nil
                        selectedEditItemId = item.id
                        onItemSelected?(item.id)
                        setNeedsDisplay()
                        return
                    }
                }
                if let hit = hitTestItem(at: pt) {
                    editingTargetItemId = nil
                    editingItemId = hit.id
                    selectedEditItemId = hit.id
                    onItemSelected?(hit.id)
                } else {
                    editingTargetItemId = nil
                    editingItemId = nil
                    selectedEditItemId = nil
                    onItemSelected?(nil)
                }
                setNeedsDisplay()
                continue
            }

            guard let item = hitTestItem(at: pt) else { continue }
            let tid = ObjectIdentifier(touch)
            let center = CGPoint(x: CGFloat(item.x) * bounds.width, y: CGFloat(item.y) * bounds.height)
            let origin = ((item.kind == .wasdJoystick || item.kind == .gamepadStick) && item.floatingOrigin) ? pt : center

            var st = ActiveTouchState(
                itemId: item.id,
                kind: item.kind,
                originPoint: origin,
                currentPoint: pt,
                prevPoint: pt
            )

            switch item.kind {
            case .wasdJoystick:
                updateJoystickState(&st, item: item, at: pt)
            case .gamepadStick:
                updateGamepadStickState(&st, item: item, at: pt)
            case .lookPad:
                break
            case .keyButton, .mouseButton, .gamepadButton, .screenTap:
                haptic.impactOccurred()
                handleActionTriggerBegan(tid: tid, item: item, state: &st)
            case .mobaSkillWheel:
                haptic.impactOccurred()
                sendInput([.keyEvent(vk: 0, scancode: item.scancode, down: true, extended: item.extended)])
            case .comboKeys:
                haptic.impactOccurred()
                let evs = item.comboScancodes.map {
                    InputEvent.keyEvent(vk: 0, scancode: $0, down: true, extended: PcKeyCatalog.defaultExtended(for: $0))
                }
                if !evs.isEmpty { sendInput(evs) }
            case .macroSequence:
                haptic.impactOccurred()
                executeMacro(steps: item.macroSteps, for: tid)
            case .mouseWheel:
                haptic.impactOccurred()
                sendInput([.mouseWheel(dx: 0, dy: item.wheelDelta)])
            case .crosshair:
                break
            }

            activeTouches[tid] = st
            if item.kind == .gamepadStick || item.kind == .gamepadButton {
                syncGamepadStateIfNeeded()
            }
        }
        setNeedsDisplay()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            let pt = touch.location(in: self)

            if editMode {
                if let targetItemId = editingTargetItemId {
                    let (tx, ty) = desktopTargetForScreenPoint(pt)
                    if let idx = items.firstIndex(where: { $0.id == targetItemId }) {
                        items[idx].targetXNorm = tx
                        items[idx].targetYNorm = ty
                    }
                    onItemTargetMoved?(targetItemId, tx, ty)
                } else if let eid = editingItemId {
                    var nx = Double(max(0.03, min(0.97, pt.x / max(bounds.width, 1))))
                    var ny = Double(max(0.05, min(0.95, pt.y / max(bounds.height, 1))))
                    if snapToGrid {
                        nx = max(0.025, min(0.975, (nx / 0.025).rounded() * 0.025))
                        ny = max(0.05, min(0.95, (ny / 0.025).rounded() * 0.025))
                    }
                    if let idx = items.firstIndex(where: { $0.id == eid }) {
                        items[idx].x = nx
                        items[idx].y = ny
                    }
                    onItemMoved?(eid, nx, ny)
                }
                continue
            }

            let tid = ObjectIdentifier(touch)
            guard var st = activeTouches[tid],
                  let item = items.first(where: { $0.id == st.itemId }) else { continue }

            let dx = pt.x - st.prevPoint.x
            let dy = pt.y - st.prevPoint.y
            st.prevPoint = pt
            st.currentPoint = pt

            switch st.kind {
            case .wasdJoystick:
                updateJoystickState(&st, item: item, at: pt)
            case .gamepadStick:
                updateGamepadStickState(&st, item: item, at: pt)
            case .lookPad:
                emitDragAimDelta(dx: dx, dy: dy, state: &st)
            case .keyButton, .mouseButton:
                if item.dragToAim {
                    emitDragAimDelta(dx: dx, dy: dy, state: &st)
                }
            case .mobaSkillWheel:
                let vx = pt.x - st.originPoint.x
                let vy = pt.y - st.originPoint.y
                let dist = hypot(vx, vy)
                let cancelDist = CGFloat(item.size) * 1.65
                st.skillCancelled = dist > cancelDist
                if !st.skillCancelled && dist > 8 {
                    let angle = atan2(vy, vx)
                    let aimRadius: CGFloat = 0.22
                    let nx = max(0.05, min(0.95, 0.5 + cos(angle) * aimRadius))
                    let ny = max(0.05, min(0.95, 0.5 + sin(angle) * aimRadius))
                    sendInput([.mouseMoveAbs(xNorm: UInt16(nx * 65535.0), yNorm: UInt16(ny * 65535.0))])
                }
            default:
                break
            }

            activeTouches[tid] = st
            if st.kind == .gamepadStick {
                syncGamepadStateIfNeeded()
            }
        }
        setNeedsDisplay()
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        if editMode {
            editingItemId = nil
            editingTargetItemId = nil
            setNeedsDisplay()
            return
        }
        for touch in touches {
            finishTouch(ObjectIdentifier(touch), cancelled: false)
        }
        setNeedsDisplay()
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        if editMode {
            editingItemId = nil
            editingTargetItemId = nil
            setNeedsDisplay()
            return
        }
        for touch in touches {
            finishTouch(ObjectIdentifier(touch), cancelled: true)
        }
        setNeedsDisplay()
    }

    private func finishTouch(_ tid: ObjectIdentifier, cancelled: Bool) {
        guard let st = activeTouches.removeValue(forKey: tid) else { return }
        st.turboTimer?.cancel()
        macroTasks.removeValue(forKey: tid)?.forEach { $0.cancel() }
        if let release = macroHeldReleases.removeValue(forKey: tid) { sendInput([release]) }

        guard let item = items.first(where: { $0.id == st.itemId }) else {
            if st.kind == .gamepadStick || st.kind == .gamepadButton {
                syncGamepadStateIfNeeded(forceNeutral: true)
            }
            return
        }

        switch st.kind {
        case .wasdJoystick:
            var evs: [InputEvent] = []
            if st.activeW { evs.append(.keyEvent(vk: 0, scancode: 0x11, down: false, extended: false)) }
            if st.activeA { evs.append(.keyEvent(vk: 0, scancode: 0x1E, down: false, extended: false)) }
            if st.activeS { evs.append(.keyEvent(vk: 0, scancode: 0x1F, down: false, extended: false)) }
            if st.activeD { evs.append(.keyEvent(vk: 0, scancode: 0x20, down: false, extended: false)) }
            if st.activeSprint { evs.append(.keyEvent(vk: 0, scancode: 0x2A, down: false, extended: false)) }
            if !evs.isEmpty { sendInput(evs) }

        case .gamepadStick, .gamepadButton:
            syncGamepadStateIfNeeded(forceNeutral: true)

        case .keyButton, .mouseButton, .screenTap:
            if item.triggerMode == .hold {
                emitSingleAction(item: item, down: false)
            } else if item.triggerMode == .turbo && st.turboDown {
                emitSingleAction(item: item, down: false)
            }

        case .mobaSkillWheel:
            if cancelled || st.skillCancelled {
                sendInput([
                    .keyEvent(vk: 0, scancode: item.scancode, down: false, extended: item.extended),
                    .mouseButton(button: 2, down: true),
                    .mouseButton(button: 2, down: false)
                ])
            } else {
                sendInput([
                    .mouseButton(button: 1, down: true),
                    .mouseButton(button: 1, down: false),
                    .keyEvent(vk: 0, scancode: item.scancode, down: false, extended: item.extended)
                ])
            }

        case .comboKeys:
            let evs = item.comboScancodes.reversed().map {
                InputEvent.keyEvent(vk: 0, scancode: $0, down: false, extended: PcKeyCatalog.defaultExtended(for: $0))
            }
            if !evs.isEmpty { sendInput(evs) }

        default:
            break
        }
    }

    func releaseAllActiveTouches() {
        let keys = Array(activeTouches.keys)
        for tid in keys {
            finishTouch(tid, cancelled: true)
        }
        for id in toggledOnItems {
            if let item = items.first(where: { $0.id == id }), item.kind != .gamepadButton {
                emitSingleAction(item: item, down: false)
            }
        }
        toggledOnItems.removeAll()
        syncGamepadStateIfNeeded(forceNeutral: true)
    }

    private func handleActionTriggerBegan(tid: ObjectIdentifier, item: VirtualControlItem, state: inout ActiveTouchState) {
        switch item.triggerMode {
        case .hold:
            if item.kind != .gamepadButton {
                emitSingleAction(item: item, down: true)
            }
        case .toggle:
            if toggledOnItems.contains(item.id) {
                toggledOnItems.remove(item.id)
                if item.kind != .gamepadButton {
                    emitSingleAction(item: item, down: false)
                }
            } else {
                toggledOnItems.insert(item.id)
                if item.kind != .gamepadButton {
                    emitSingleAction(item: item, down: true)
                }
            }
        case .turbo:
            let hz = max(2.0, min(30.0, item.turboHz))
            let halfPeriod = 0.5 / hz
            state.turboDown = true
            if item.kind != .gamepadButton {
                emitSingleAction(item: item, down: true)
            }
            let itemCopy = item
            let timer = DispatchSource.makeTimerSource(queue: .main)
            timer.schedule(deadline: .now() + halfPeriod, repeating: halfPeriod)
            var isDown = true
            timer.setEventHandler { [weak self] in
                guard let self, self.activeTouches[tid] != nil else { return }
                isDown.toggle()
                self.activeTouches[tid]?.turboDown = isDown
                if itemCopy.kind == .gamepadButton {
                    self.syncGamepadStateIfNeeded()
                } else {
                    self.emitSingleAction(item: itemCopy, down: isDown)
                }
            }
            timer.resume()
            state.turboTimer = timer
        }
    }

    private func emitSingleAction(item: VirtualControlItem, down: Bool) {
        switch item.kind {
        case .mouseButton:
            sendInput([.mouseButton(button: item.mouseButton, down: down)])
        case .keyButton:
            sendInput([.keyEvent(vk: 0, scancode: item.scancode, down: down, extended: item.extended)])
        case .screenTap:
            if down {
                let xNorm = UInt16((max(0.0, min(1.0, item.targetXNorm)) * 65535.0).rounded())
                let yNorm = UInt16((max(0.0, min(1.0, item.targetYNorm)) * 65535.0).rounded())
                sendInput([
                    .mouseMoveAbs(xNorm: xNorm, yNorm: yNorm),
                    .mouseButton(button: 1, down: true)
                ])
            } else {
                sendInput([.mouseButton(button: 1, down: false)])
            }
        default:
            break
        }
    }

    private func emitDragAimDelta(dx: CGFloat, dy: CGFloat, state: inout ActiveTouchState) {
        let s = sensitivity * 1.4
        let fx = dx * s + state.aimRemX
        let fy = dy * s + state.aimRemY
        let ix = Int16(clamping: Int(fx.rounded(.towardZero)))
        let iy = Int16(clamping: Int(fy.rounded(.towardZero)))
        state.aimRemX = fx - CGFloat(ix)
        state.aimRemY = fy - CGFloat(iy)
        if ix != 0 || iy != 0 {
            sendInput([.mouseMoveRel(dx: ix, dy: iy)])
        }
    }

    private func updateJoystickState(_ st: inout ActiveTouchState, item: VirtualControlItem, at pt: CGPoint) {
        let maxR = CGFloat(item.size) * 0.42
        let dx = pt.x - st.originPoint.x
        let dy = pt.y - st.originPoint.y
        let nx = dx / max(maxR, 1)
        let ny = dy / max(maxR, 1)
        let mag = hypot(nx, ny)
        let dead: CGFloat = 0.24

        let w = ny < -dead
        let s = ny > dead
        let a = nx < -dead
        let d = nx > dead
        let sprint = item.outerSprintShift && (mag >= 0.88)

        var evs: [InputEvent] = []
        if w != st.activeW { st.activeW = w; evs.append(.keyEvent(vk: 0, scancode: 0x11, down: w, extended: false)) }
        if a != st.activeA { st.activeA = a; evs.append(.keyEvent(vk: 0, scancode: 0x1E, down: a, extended: false)) }
        if s != st.activeS { st.activeS = s; evs.append(.keyEvent(vk: 0, scancode: 0x1F, down: s, extended: false)) }
        if d != st.activeD { st.activeD = d; evs.append(.keyEvent(vk: 0, scancode: 0x20, down: d, extended: false)) }
        if sprint != st.activeSprint {
            st.activeSprint = sprint
            evs.append(.keyEvent(vk: 0, scancode: 0x2A, down: sprint, extended: false))
        }
        if !evs.isEmpty {
            sendInput(evs)
        }
    }

    private func updateGamepadStickState(_ st: inout ActiveTouchState, item: VirtualControlItem, at pt: CGPoint) {
        let maxR = CGFloat(item.size) * 0.40
        let dx = pt.x - st.originPoint.x
        let dy = pt.y - st.originPoint.y
        let (sx, sy) = VirtualGamepadAggregator.normalizeStick(dx: dx, dy: dy, maxRadius: maxR)
        st.stickX = sx
        st.stickY = sy
    }

    private func syncGamepadStateIfNeeded(forceNeutral: Bool = false) {
        var sticks: [(side: VirtualGamepadSide, x: Int16, y: Int16)] = []
        var pressedButtons: [VirtualGamepadButton] = []

        for st in activeTouches.values {
            guard let item = items.first(where: { $0.id == st.itemId }) else { continue }
            if st.kind == .gamepadStick {
                sticks.append((side: item.gamepadSide ?? .left, x: st.stickX, y: st.stickY))
            } else if st.kind == .gamepadButton, let btn = item.gamepadButton {
                if item.triggerMode == .hold || (item.triggerMode == .turbo && st.turboDown) {
                    pressedButtons.append(btn)
                }
            }
        }

        for id in toggledOnItems {
            if let item = items.first(where: { $0.id == id }),
               item.kind == .gamepadButton,
               let btn = item.gamepadButton {
                pressedButtons.append(btn)
            }
        }

        let next = VirtualGamepadAggregator.aggregate(sticks: sticks, pressedButtons: pressedButtons)
        if next != lastSentGamepadState || (forceNeutral && hasSentNonNeutralGamepad && next == .neutral) {
            lastSentGamepadState = next
            hasSentNonNeutralGamepad = (next != .neutral)
            sendInput([
                .gamepadState(
                    buttons: next.buttons,
                    lt: next.lt,
                    rt: next.rt,
                    lx: next.lx,
                    ly: next.ly,
                    rx: next.rx,
                    ry: next.ry
                )
            ])
        }
    }

    private func executeMacro(steps: [MacroStep], for touch: ObjectIdentifier) {
        var offsetMs = 0
        let start = DispatchTime.now()
        for step in steps {
            let down: InputEvent = step.mouseButton > 0
                ? .mouseButton(button: step.mouseButton, down: true)
                : .keyEvent(vk: 0, scancode: step.scancode, down: true, extended: step.extended)
            guard let up = down.trackedRelease else { continue }
            let press = DispatchWorkItem { [weak self] in
                self?.macroHeldReleases[touch] = up
                self?.sendInput([down])
            }
            let release = DispatchWorkItem { [weak self] in
                self?.macroHeldReleases.removeValue(forKey: touch)
                self?.sendInput([up])
            }
            macroTasks[touch, default: []].append(contentsOf: [press, release])
            let hold = max(20, step.holdMs)
            DispatchQueue.main.asyncAfter(deadline: start + .milliseconds(offsetMs), execute: press)
            DispatchQueue.main.asyncAfter(deadline: start + .milliseconds(offsetMs + hold), execute: release)
            offsetMs += hold + max(0, step.delayAfterMs)
        }
    }

    // MARK: - Crisp CoreGraphics Vector Rendering

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }

        if editMode && snapToGrid {
            drawSnapGrid(ctx: ctx, bounds: rect)
        }

        for item in items {
            let r = frameFor(item)
            let itemAlpha: CGFloat = editMode ? 0.92 : CGFloat(max(0.15, min(1.0, item.itemOpacity ?? Double(overlayOpacity))))
            let activeState = activeTouches.values.first(where: { $0.itemId == item.id })
            let isPressed = (activeState != nil) || toggledOnItems.contains(item.id)

            switch item.kind {
            case .crosshair:
                drawCrosshair(ctx: ctx, center: CGPoint(x: r.midX, y: r.midY), size: r.width)

            case .lookPad:
                if editMode {
                    let path = UIBezierPath(roundedRect: r, cornerRadius: 18)
                    UIColor.systemCyan.withAlphaComponent(0.14).setFill()
                    path.fill()
                    UIColor.systemCyan.withAlphaComponent(0.65).setStroke()
                    path.lineWidth = 1.5
                    let dashes: [CGFloat] = [6, 4]
                    path.setLineDash(dashes, count: 2, phase: 0)
                    path.stroke()
                    drawCenteredLabel(item.label, in: r, fontSize: 12, color: .white.withAlphaComponent(0.85))
                }

            case .wasdJoystick:
                drawJoystick(ctx: ctx, rect: r, item: item, active: activeState, alpha: itemAlpha, isXboxStick: false)

            case .gamepadStick:
                drawJoystick(ctx: ctx, rect: r, item: item, active: activeState, alpha: itemAlpha, isXboxStick: true)

            case .mobaSkillWheel:
                drawStyledButton(
                    ctx: ctx,
                    rect: r,
                    shape: item.shape,
                    label: item.label,
                    pressed: isPressed,
                    accent: .systemIndigo,
                    alpha: itemAlpha,
                    badge: nil
                )
                if let st = activeState {
                    ctx.saveGState()
                    ctx.setStrokeColor((st.skillCancelled ? UIColor.systemRed : UIColor.systemCyan).withAlphaComponent(0.85).cgColor)
                    ctx.setLineWidth(3)
                    ctx.move(to: st.originPoint)
                    ctx.addLine(to: st.currentPoint)
                    ctx.strokePath()
                    if st.skillCancelled {
                        drawCenteredLabel("松手取消施法", in: CGRect(x: r.midX - 54, y: r.minY - 30, width: 108, height: 22), fontSize: 11, color: .systemRed)
                    }
                    ctx.restoreGState()
                }

            case .screenTap:
                drawStyledButton(
                    ctx: ctx,
                    rect: r,
                    shape: item.shape,
                    label: item.label,
                    pressed: isPressed,
                    accent: .systemTeal,
                    alpha: itemAlpha,
                    badge: "◎"
                )
                if editMode {
                    let targetPt = screenPointForDesktopTarget(targetX: item.targetXNorm, targetY: item.targetYNorm)
                    let isSel = (selectedEditItemId == item.id)
                    ctx.saveGState()
                    ctx.setStrokeColor((isSel ? UIColor.systemTeal : UIColor.systemCyan).withAlphaComponent(isSel ? 0.90 : 0.55).cgColor)
                    ctx.setLineWidth(isSel ? 2.0 : 1.4)
                    ctx.setLineDash(phase: 0, lengths: [5, 4])
                    ctx.move(to: CGPoint(x: r.midX, y: r.midY))
                    ctx.addLine(to: targetPt)
                    ctx.strokePath()
                    ctx.restoreGState()

                    let targetRect = CGRect(x: targetPt.x - 14, y: targetPt.y - 14, width: 28, height: 28)
                    let ring = UIBezierPath(ovalIn: targetRect)
                    UIColor.systemTeal.withAlphaComponent(isSel ? 0.34 : 0.20).setFill()
                    ring.fill()
                    UIColor.systemTeal.withAlphaComponent(isSel ? 0.98 : 0.72).setStroke()
                    ring.lineWidth = isSel ? 2.2 : 1.5
                    ring.stroke()
                    drawCrosshair(ctx: ctx, center: targetPt, size: 16, color: .white)
                }

            case .gamepadButton:
                let accent = accentColor(for: item.gamepadButton)
                drawStyledButton(
                    ctx: ctx,
                    rect: r,
                    shape: item.shape,
                    label: item.label,
                    pressed: isPressed,
                    accent: accent,
                    alpha: itemAlpha,
                    badge: nil
                )

            default:
                let accent: UIColor = (item.kind == .macroSequence) ? .systemOrange
                    : (item.kind == .comboKeys) ? .systemPurple
                    : UIColor(red: 0.09, green: 0.47, blue: 1.0, alpha: 1.0)
                let badge = item.dragToAim ? "⌖" : nil
                drawStyledButton(
                    ctx: ctx,
                    rect: r,
                    shape: item.shape,
                    label: item.label,
                    pressed: isPressed,
                    accent: accent,
                    alpha: itemAlpha,
                    badge: badge
                )
            }

            if editMode {
                if selectedEditItemId == item.id {
                    let selRect = r.insetBy(dx: -5, dy: -5)
                    let selPath = pathForShape(item.shape, in: selRect)
                    UIColor.systemCyan.withAlphaComponent(0.92).setStroke()
                    selPath.lineWidth = 2.4
                    selPath.stroke()
                }
                let badge = deleteBadgeCenter(for: item)
                let br = CGRect(x: badge.x - 10, y: badge.y - 10, width: 20, height: 20)
                UIColor.systemRed.setFill()
                UIBezierPath(ovalIn: br).fill()
                drawCenteredLabel("×", in: br, fontSize: 14, color: .white)
            }
        }
    }

    private func drawSnapGrid(ctx: CGContext, bounds: CGRect) {
        ctx.saveGState()
        let majorColor = UIColor.white.withAlphaComponent(0.11).cgColor
        ctx.setStrokeColor(majorColor)
        ctx.setLineWidth(0.75)
        for step in 1..<20 {
            let x = bounds.width * CGFloat(step) * 0.05
            ctx.move(to: CGPoint(x: x, y: 0))
            ctx.addLine(to: CGPoint(x: x, y: bounds.height))
            let y = bounds.height * CGFloat(step) * 0.05
            ctx.move(to: CGPoint(x: 0, y: y))
            ctx.addLine(to: CGPoint(x: bounds.width, y: y))
        }
        ctx.strokePath()
        ctx.restoreGState()
    }

    private func pathForShape(_ shape: VirtualControlShape, in rect: CGRect) -> UIBezierPath {
        switch shape {
        case .circle:
            return UIBezierPath(ovalIn: rect)
        case .capsule:
            return UIBezierPath(roundedRect: rect, cornerRadius: min(rect.width, rect.height) * 0.5)
        case .roundedRect:
            return UIBezierPath(roundedRect: rect, cornerRadius: min(rect.width, rect.height) * 0.24)
        }
    }

    private func accentColor(for button: VirtualGamepadButton?) -> UIColor {
        switch button {
        case .a: return .systemGreen
        case .b: return .systemRed
        case .x: return UIColor(red: 0.14, green: 0.52, blue: 1.0, alpha: 1.0)
        case .y: return .systemAmberFallback
        case .lb, .rb, .lt, .rt: return .systemIndigo
        case .dpadUp, .dpadDown, .dpadLeft, .dpadRight: return .systemTeal
        default: return UIColor(red: 0.25, green: 0.34, blue: 0.50, alpha: 1.0)
        }
    }

    private func drawJoystick(
        ctx: CGContext,
        rect: CGRect,
        item: VirtualControlItem,
        active: ActiveTouchState?,
        alpha: CGFloat,
        isXboxStick: Bool
    ) {
        let baseCenter = active?.originPoint ?? CGPoint(x: rect.midX, y: rect.midY)
        let radius = rect.width * 0.5
        let baseRect = CGRect(x: baseCenter.x - radius, y: baseCenter.y - radius, width: rect.width, height: rect.width)

        ctx.saveGState()
        UIColor(red: 0.08, green: 0.10, blue: 0.15, alpha: 0.42 * alpha).setFill()
        let basePath = UIBezierPath(ovalIn: baseRect)
        basePath.fill()

        let innerRect = baseRect.insetBy(dx: 2.5, dy: 2.5)
        UIColor.white.withAlphaComponent(0.14 * alpha).setStroke()
        let innerPath = UIBezierPath(ovalIn: innerRect)
        innerPath.lineWidth = 1.0
        innerPath.stroke()

        let ringColor: UIColor = isXboxStick
            ? (active != nil ? UIColor.systemGreen : UIColor.white.withAlphaComponent(0.46 * alpha))
            : ((active?.activeSprint == true) ? .systemOrange : .white.withAlphaComponent(0.46 * alpha))
        ringColor.setStroke()
        basePath.lineWidth = (active?.activeSprint == true || (isXboxStick && active != nil)) ? 2.4 : 1.6
        basePath.stroke()

        let lblColor = UIColor.white.withAlphaComponent(0.58 * alpha)
        if !isXboxStick {
            drawCenteredLabel("W", in: CGRect(x: baseCenter.x - 12, y: baseRect.minY + 7, width: 24, height: 16), fontSize: 10.5, color: lblColor)
            drawCenteredLabel("S", in: CGRect(x: baseCenter.x - 12, y: baseRect.maxY - 23, width: 24, height: 16), fontSize: 10.5, color: lblColor)
            drawCenteredLabel("A", in: CGRect(x: baseRect.minX + 7, y: baseCenter.y - 8, width: 20, height: 16), fontSize: 10.5, color: lblColor)
            drawCenteredLabel("D", in: CGRect(x: baseRect.maxX - 27, y: baseCenter.y - 8, width: 20, height: 16), fontSize: 10.5, color: lblColor)
        }

        var knobCenter = baseCenter
        if let st = active {
            let maxOffset = radius * 0.62
            let dx = st.currentPoint.x - baseCenter.x
            let dy = st.currentPoint.y - baseCenter.y
            let dist = hypot(dx, dy)
            let scale = dist > maxOffset ? maxOffset / max(dist, 0.001) : 1.0
            knobCenter = CGPoint(x: baseCenter.x + dx * scale, y: baseCenter.y + dy * scale)
        }
        let knobR = radius * 0.36
        let knobRect = CGRect(x: knobCenter.x - knobR, y: knobCenter.y - knobR, width: knobR * 2, height: knobR * 2)
        let knobColor: UIColor = isXboxStick
            ? .systemGreen
            : ((active?.activeSprint == true) ? .systemOrange : UIColor(red: 0.16, green: 0.52, blue: 1.0, alpha: 1.0))
        ctx.setShadow(offset: CGSize(width: 0, height: 2), blur: 10, color: knobColor.withAlphaComponent(0.55).cgColor)
        knobColor.withAlphaComponent(0.78 * alpha).setFill()
        let knobPath = UIBezierPath(ovalIn: knobRect)
        knobPath.fill()
        UIColor.white.withAlphaComponent(0.78 * alpha).setStroke()
        knobPath.lineWidth = 1.6
        knobPath.stroke()

        if isXboxStick {
            drawCenteredLabel(item.gamepadSide?.shortLabel ?? item.label, in: knobRect, fontSize: 11, color: .white)
        }
        ctx.restoreGState()
    }

    private func drawStyledButton(
        ctx: CGContext,
        rect: CGRect,
        shape: VirtualControlShape,
        label: String,
        pressed: Bool,
        accent: UIColor,
        alpha: CGFloat,
        badge: String?
    ) {
        ctx.saveGState()
        let drawRect = pressed ? rect.insetBy(dx: 2.0, dy: 2.0) : rect
        let path = pathForShape(shape, in: drawRect)

        if pressed {
            ctx.setShadow(offset: .zero, blur: 14, color: accent.withAlphaComponent(0.75).cgColor)
            accent.withAlphaComponent(0.78).setFill()
        } else {
            ctx.setShadow(offset: CGSize(width: 0, height: 3), blur: 8, color: UIColor.black.withAlphaComponent(0.32).cgColor)
            UIColor(red: 0.10, green: 0.12, blue: 0.18, alpha: 0.52 * alpha).setFill()
        }
        path.fill()

        let innerPath = pathForShape(shape, in: drawRect.insetBy(dx: 1.8, dy: 1.8))
        UIColor.white.withAlphaComponent(pressed ? 0.45 : 0.18 * alpha).setStroke()
        innerPath.lineWidth = 1.0
        innerPath.stroke()

        (pressed ? UIColor.white : accent.withAlphaComponent(0.55 * alpha)).setStroke()
        path.lineWidth = pressed ? 2.2 : 1.5
        path.stroke()
        ctx.restoreGState()

        let minDim = min(drawRect.width, drawRect.height)
        let fontSize = max(9.5, min(14.5, minDim * 0.25))
        drawCenteredLabel(label, in: drawRect.insetBy(dx: 4, dy: 3), fontSize: fontSize, color: .white.withAlphaComponent(pressed ? 1.0 : max(0.88, alpha)))

        if let badge {
            let bRect = CGRect(x: drawRect.maxX - 15, y: drawRect.maxY - 15, width: 13, height: 13)
            drawCenteredLabel(badge, in: bRect, fontSize: 9.5, color: UIColor.systemCyan.withAlphaComponent(0.9))
        }
    }

    private func drawCrosshair(ctx: CGContext, center: CGPoint, size: CGFloat, color: UIColor = .systemGreen) {
        let half = size * 0.5
        let gap: CGFloat = max(2.5, size * 0.15)
        ctx.saveGState()
        ctx.setStrokeColor(color.withAlphaComponent(0.9).cgColor)
        ctx.setLineWidth(1.8)
        ctx.move(to: CGPoint(x: center.x - half, y: center.y))
        ctx.addLine(to: CGPoint(x: center.x - gap, y: center.y))
        ctx.move(to: CGPoint(x: center.x + gap, y: center.y))
        ctx.addLine(to: CGPoint(x: center.x + half, y: center.y))
        ctx.move(to: CGPoint(x: center.x, y: center.y - half))
        ctx.addLine(to: CGPoint(x: center.x, y: center.y - gap))
        ctx.move(to: CGPoint(x: center.x, y: center.y + gap))
        ctx.addLine(to: CGPoint(x: center.x, y: center.y + half))
        ctx.strokePath()
        ctx.restoreGState()
    }

    private func drawCenteredLabel(_ text: String, in rect: CGRect, fontSize: CGFloat, color: UIColor) {
        let style = NSMutableParagraphStyle()
        style.alignment = .center
        style.lineBreakMode = .byTruncatingTail
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize, weight: .bold),
            .foregroundColor: color,
            .paragraphStyle: style
        ]
        let ns = text as NSString
        let textSz = ns.size(withAttributes: attrs)
        let drawRect = CGRect(
            x: rect.minX,
            y: rect.midY - textSz.height * 0.5,
            width: rect.width,
            height: min(rect.height, textSz.height)
        )
        ns.draw(in: drawRect, withAttributes: attrs)
    }
}

private extension UIColor {
    static let systemAmberFallback = UIColor(red: 0.96, green: 0.72, blue: 0.14, alpha: 1.0)
}
