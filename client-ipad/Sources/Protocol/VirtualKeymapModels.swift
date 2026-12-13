import CoreGraphics
import Foundation

/// Schema v2 cross-platform (iOS <-> Android) virtual control kinds.
enum VirtualControlKind: String, Codable, CaseIterable {
    case wasdJoystick
    case lookPad
    case keyButton
    case mouseButton
    case mobaSkillWheel
    case comboKeys
    case macroSequence
    case mouseWheel
    case crosshair
    case gamepadStick
    case gamepadButton
    case screenTap

    var displayName: String {
        switch self {
        case .wasdJoystick: return "WASD 摇杆"
        case .lookPad: return "3D 视角区"
        case .keyButton: return "PC 单键"
        case .mouseButton: return "鼠标按键"
        case .mobaSkillWheel: return "MOBA 技能轮"
        case .comboKeys: return "组合热键"
        case .macroSequence: return "一键宏序列"
        case .mouseWheel: return "滚轮键"
        case .crosshair: return "屏幕准星"
        case .gamepadStick: return "Xbox 摇杆"
        case .gamepadButton: return "Xbox 按键"
        case .screenTap: return "定点点击"
        }
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        let raw = try c.decode(String.self)
        if let parsed = Self.fromWire(raw) {
            self = parsed
        } else {
            throw DecodingError.dataCorruptedError(in: c, debugDescription: "Unknown VirtualControlKind: \(raw)")
        }
    }

    static func fromWire(_ raw: String) -> VirtualControlKind? {
        if let exact = VirtualControlKind(rawValue: raw) {
            return exact
        }
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines) {
        // v1 iOS Chinese raw values
        case "WASD 摇杆": return .wasdJoystick
        case "3D 视角区": return .lookPad
        case "单键": return .keyButton
        case "鼠标键": return .mouseButton
        case "MOBA 技能轮盘": return .mobaSkillWheel
        case "组合键": return .comboKeys
        case "一键宏序列": return .macroSequence
        case "滚轮键": return .mouseWheel
        case "屏幕准星": return .crosshair
        // v1 Android snake_case wire values
        case "wasd_joystick": return .wasdJoystick
        case "look_pad": return .lookPad
        case "key_button": return .keyButton
        case "mouse_button": return .mouseButton
        case "moba_wheel": return .mobaSkillWheel
        case "combo_keys": return .comboKeys
        case "macro_sequence": return .macroSequence
        case "mouse_wheel": return .mouseWheel
        case "gamepad_stick": return .gamepadStick
        case "gamepad_button": return .gamepadButton
        case "screen_tap": return .screenTap
        default: return nil
        }
    }
}

enum VirtualControlShape: String, Codable, CaseIterable {
    case circle
    case capsule
    case roundedRect

    var displayName: String {
        switch self {
        case .circle: return "圆"
        case .capsule: return "胶囊"
        case .roundedRect: return "方"
        }
    }
}

enum VirtualGamepadSide: String, Codable, CaseIterable {
    case left
    case right

    var displayName: String {
        switch self {
        case .left: return "左摇杆 LS"
        case .right: return "右摇杆 RS"
        }
    }

    var shortLabel: String {
        switch self {
        case .left: return "LS"
        case .right: return "RS"
        }
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        let raw = try c.decode(String.self).lowercased()
        if raw == "right" {
            self = .right
        } else {
            self = .left
        }
    }
}

enum VirtualGamepadButton: String, Codable, CaseIterable {
    case a = "A"
    case b = "B"
    case x = "X"
    case y = "Y"
    case lb = "LB"
    case rb = "RB"
    case lt = "LT"
    case rt = "RT"
    case dpadUp = "DPAD_UP"
    case dpadDown = "DPAD_DOWN"
    case dpadLeft = "DPAD_LEFT"
    case dpadRight = "DPAD_RIGHT"
    case start = "START"
    case back = "BACK"
    case l3 = "L3"
    case r3 = "R3"

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        let raw = try c.decode(String.self).uppercased()
        if let match = VirtualGamepadButton(rawValue: raw) {
            self = match
        } else {
            throw DecodingError.dataCorruptedError(in: c, debugDescription: "Unknown VirtualGamepadButton: \(raw)")
        }
    }

    var xinputBitmask: UInt16 {
        switch self {
        case .dpadUp: return 0x0001
        case .dpadDown: return 0x0002
        case .dpadLeft: return 0x0004
        case .dpadRight: return 0x0008
        case .start: return 0x0010
        case .back: return 0x0020
        case .l3: return 0x0040
        case .r3: return 0x0080
        case .lb: return 0x0100
        case .rb: return 0x0200
        case .a: return 0x1000
        case .b: return 0x2000
        case .x: return 0x4000
        case .y: return 0x8000
        case .lt, .rt: return 0
        }
    }

    var shortLabel: String {
        switch self {
        case .dpadUp: return "↑"
        case .dpadDown: return "↓"
        case .dpadLeft: return "←"
        case .dpadRight: return "→"
        case .start: return "MENU"
        case .back: return "VIEW"
        default: return rawValue
        }
    }

    var displayName: String {
        switch self {
        case .dpadUp: return "十字键 ↑"
        case .dpadDown: return "十字键 ↓"
        case .dpadLeft: return "十字键 ←"
        case .dpadRight: return "十字键 →"
        case .start: return "Menu (START)"
        case .back: return "View (BACK)"
        default: return rawValue
        }
    }
}

enum KeyTriggerMode: String, Codable, CaseIterable {
    case hold
    case toggle
    case turbo

    var displayName: String {
        switch self {
        case .hold: return "按住"
        case .toggle: return "切换锁住"
        case .turbo: return "连发(Hz)"
        }
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        let raw = try c.decode(String.self)
        switch raw {
        case "hold", "按住": self = .hold
        case "toggle", "切换锁住", "切换": self = .toggle
        case "turbo", "连发(Hz)", "连发": self = .turbo
        default: self = .hold
        }
    }
}

struct MacroStep: Codable, Equatable, Identifiable {
    var id: String = UUID().uuidString
    var label: String
    var scancode: UInt16
    var extended: Bool
    var mouseButton: UInt8 // 0 = keyboard, 1..5 = mouse button
    var holdMs: Int
    var delayAfterMs: Int

    enum CodingKeys: String, CodingKey {
        case id, label, scancode, extended, mouseButton, holdMs, delayAfterMs
    }

    init(
        id: String = UUID().uuidString,
        label: String,
        scancode: UInt16,
        extended: Bool,
        mouseButton: UInt8,
        holdMs: Int,
        delayAfterMs: Int
    ) {
        self.id = id
        self.label = label
        self.scancode = scancode
        self.extended = extended
        self.mouseButton = mouseButton
        self.holdMs = holdMs
        self.delayAfterMs = delayAfterMs
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        if let strId = try? c.decode(String.self, forKey: .id), !strId.isEmpty {
            self.id = strId
        } else if let uuidId = try? c.decode(UUID.self, forKey: .id) {
            self.id = uuidId.uuidString
        } else {
            self.id = UUID().uuidString
        }
        self.label = (try? c.decode(String.self, forKey: .label)) ?? ""
        self.scancode = (try? c.decode(UInt16.self, forKey: .scancode)) ?? 0
        self.extended = (try? c.decode(Bool.self, forKey: .extended)) ?? false
        self.mouseButton = (try? c.decode(UInt8.self, forKey: .mouseButton)) ?? 0
        self.holdMs = (try? c.decode(Int.self, forKey: .holdMs)) ?? 45
        self.delayAfterMs = (try? c.decode(Int.self, forKey: .delayAfterMs)) ?? 60
    }
}

private struct LegacyAndroidComboEntry: Decodable {
    let vk: Int?
    let scan: Int?
}

struct VirtualControlItem: Identifiable, Codable, Equatable {
    var id: String = UUID().uuidString
    var kind: VirtualControlKind
    var label: String
    /// Normalized screen center (0.0...1.0)
    var x: Double
    var y: Double
    /// Diameter (or width for pads/capsules) in points
    var size: Double
    var heightSize: Double? = nil
    var shape: VirtualControlShape = .circle
    var itemOpacity: Double? = nil
    var scancode: UInt16 = 0
    var extended: Bool = false
    var mouseButton: UInt8 = 0
    var triggerMode: KeyTriggerMode = .hold
    var turboHz: Double = 10.0
    var dragToAim: Bool = false
    /// For joystick: push > 88% radius auto-holds Shift sprint
    var outerSprintShift: Bool = true
    /// For joystick: free floating inside left zone vs fixed
    var floatingOrigin: Bool = false
    /// For comboKeys: multiple scancodes pressed together
    var comboScancodes: [UInt16] = []
    /// For macroSequence: ordered timed steps
    var macroSteps: [MacroStep] = []
    /// For mouseWheel: +120 up, -120 down
    var wheelDelta: Int16 = 0
    /// For gamepadStick: left | right
    var gamepadSide: VirtualGamepadSide? = nil
    /// For gamepadButton: A..R3
    var gamepadButton: VirtualGamepadButton? = nil
    /// For screenTap: target desktop normalized point [0..1]
    var targetXNorm: Double = 0.5
    var targetYNorm: Double = 0.5

    enum CodingKeys: String, CodingKey {
        case id, kind, label, x, y, size, heightSize, shape, itemOpacity
        case scancode, extended, mouseButton, triggerMode, turboHz, dragToAim
        case outerSprintShift, floatingOrigin, comboScancodes, macroSteps, wheelDelta
        case gamepadSide, gamepadButton, targetXNorm, targetYNorm
        // Legacy Android v1 fallback keys (decode-only)
        case type, scan, ext, mouse_btn, combo
    }

    init(
        id: String = UUID().uuidString,
        label: String,
        kind: VirtualControlKind,
        x: Double,
        y: Double,
        size: Double,
        heightSize: Double? = nil,
        shape: VirtualControlShape = .circle,
        itemOpacity: Double? = nil,
        scancode: UInt16 = 0,
        extended: Bool = false,
        mouseButton: UInt8 = 0,
        triggerMode: KeyTriggerMode = .hold,
        turboHz: Double = 10.0,
        dragToAim: Bool = false,
        outerSprintShift: Bool = true,
        floatingOrigin: Bool = false,
        comboScancodes: [UInt16] = [],
        macroSteps: [MacroStep] = [],
        wheelDelta: Int16 = 0,
        gamepadSide: VirtualGamepadSide? = nil,
        gamepadButton: VirtualGamepadButton? = nil,
        targetXNorm: Double = 0.5,
        targetYNorm: Double = 0.5
    ) {
        self.id = id
        self.kind = kind
        self.label = label
        self.x = x
        self.y = y
        self.size = size
        self.heightSize = heightSize
        self.shape = shape
        self.itemOpacity = itemOpacity
        self.scancode = scancode
        self.extended = extended
        self.mouseButton = mouseButton
        self.triggerMode = triggerMode
        self.turboHz = turboHz
        self.dragToAim = dragToAim
        self.outerSprintShift = outerSprintShift
        self.floatingOrigin = floatingOrigin
        self.comboScancodes = comboScancodes
        self.macroSteps = macroSteps
        self.wheelDelta = wheelDelta
        self.gamepadSide = gamepadSide
        self.gamepadButton = gamepadButton
        self.targetXNorm = targetXNorm
        self.targetYNorm = targetYNorm
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        if let strId = try? c.decode(String.self, forKey: .id), !strId.isEmpty {
            self.id = strId
        } else if let uuidId = try? c.decode(UUID.self, forKey: .id) {
            self.id = uuidId.uuidString
        } else {
            self.id = UUID().uuidString
        }

        if let k = try? c.decode(VirtualControlKind.self, forKey: .kind) {
            self.kind = k
        } else if let typeStr = try? c.decode(String.self, forKey: .type),
                  let k = VirtualControlKind.fromWire(typeStr) {
            self.kind = k
        } else {
            self.kind = .keyButton
        }

        self.label = (try? c.decode(String.self, forKey: .label)) ?? ""
        self.x = (try? c.decode(Double.self, forKey: .x)) ?? 0.5
        self.y = (try? c.decode(Double.self, forKey: .y)) ?? 0.5
        self.size = (try? c.decode(Double.self, forKey: .size)) ?? 58.0
        self.heightSize = try? c.decodeIfPresent(Double.self, forKey: .heightSize)
        self.shape = (try? c.decode(VirtualControlShape.self, forKey: .shape)) ?? .circle
        self.itemOpacity = try? c.decodeIfPresent(Double.self, forKey: .itemOpacity)

        if let sc = try? c.decode(UInt16.self, forKey: .scancode) {
            self.scancode = sc
        } else if let legacyScan = try? c.decode(Int.self, forKey: .scan), legacyScan >= 0 {
            self.scancode = UInt16(clamping: legacyScan)
        } else {
            self.scancode = 0
        }

        if let ext = try? c.decode(Bool.self, forKey: .extended) {
            self.extended = ext
        } else if let legacyExt = try? c.decode(Bool.self, forKey: .ext) {
            self.extended = legacyExt
        } else {
            self.extended = false
        }

        if let mb = try? c.decode(UInt8.self, forKey: .mouseButton) {
            self.mouseButton = mb
        } else if let legacyMb = try? c.decode(Int.self, forKey: .mouse_btn), legacyMb >= 0 {
            self.mouseButton = UInt8(clamping: legacyMb)
        } else {
            self.mouseButton = 0
        }

        self.triggerMode = (try? c.decode(KeyTriggerMode.self, forKey: .triggerMode)) ?? .hold
        self.turboHz = (try? c.decode(Double.self, forKey: .turboHz)) ?? 10.0
        self.dragToAim = (try? c.decode(Bool.self, forKey: .dragToAim)) ?? false
        self.outerSprintShift = (try? c.decode(Bool.self, forKey: .outerSprintShift)) ?? true
        self.floatingOrigin = (try? c.decode(Bool.self, forKey: .floatingOrigin)) ?? false

        if let scs = try? c.decode([UInt16].self, forKey: .comboScancodes) {
            self.comboScancodes = scs
        } else if let legacyCombo = try? c.decode([LegacyAndroidComboEntry].self, forKey: .combo) {
            self.comboScancodes = legacyCombo.compactMap { entry in
                guard let scan = entry.scan, scan > 0 else { return nil }
                return UInt16(clamping: scan)
            }
        } else {
            self.comboScancodes = []
        }

        self.macroSteps = (try? c.decode([MacroStep].self, forKey: .macroSteps)) ?? []
        self.wheelDelta = (try? c.decode(Int16.self, forKey: .wheelDelta)) ?? 0
        self.gamepadSide = try? c.decodeIfPresent(VirtualGamepadSide.self, forKey: .gamepadSide)
        self.gamepadButton = try? c.decodeIfPresent(VirtualGamepadButton.self, forKey: .gamepadButton)
        self.targetXNorm = (try? c.decode(Double.self, forKey: .targetXNorm)) ?? 0.5
        self.targetYNorm = (try? c.decode(Double.self, forKey: .targetYNorm)) ?? 0.5
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(id, forKey: .id)
        try c.encode(kind, forKey: .kind)
        try c.encode(label, forKey: .label)
        try c.encode(x, forKey: .x)
        try c.encode(y, forKey: .y)
        try c.encode(size, forKey: .size)
        try c.encode(heightSize, forKey: .heightSize)
        try c.encode(shape, forKey: .shape)
        try c.encode(itemOpacity, forKey: .itemOpacity)
        try c.encode(scancode, forKey: .scancode)
        try c.encode(extended, forKey: .extended)
        try c.encode(mouseButton, forKey: .mouseButton)
        try c.encode(triggerMode, forKey: .triggerMode)
        try c.encode(turboHz, forKey: .turboHz)
        try c.encode(dragToAim, forKey: .dragToAim)
        try c.encode(outerSprintShift, forKey: .outerSprintShift)
        try c.encode(floatingOrigin, forKey: .floatingOrigin)
        try c.encode(comboScancodes, forKey: .comboScancodes)
        try c.encode(macroSteps, forKey: .macroSteps)
        try c.encode(wheelDelta, forKey: .wheelDelta)
        try c.encode(gamepadSide, forKey: .gamepadSide)
        try c.encode(gamepadButton, forKey: .gamepadButton)
        try c.encode(targetXNorm, forKey: .targetXNorm)
        try c.encode(targetYNorm, forKey: .targetYNorm)
    }

    // MARK: - Convenience Builders

    static func key(
        _ label: String,
        scancode: UInt16,
        extended: Bool = false,
        x: Double,
        y: Double,
        size: Double = 58,
        shape: VirtualControlShape = .circle,
        mode: KeyTriggerMode = .hold,
        turboHz: Double = 10.0,
        dragToAim: Bool = false
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .keyButton,
            x: x,
            y: y,
            size: size,
            shape: shape,
            scancode: scancode,
            extended: extended,
            triggerMode: mode,
            turboHz: turboHz,
            dragToAim: dragToAim
        )
    }

    static func mouse(
        _ label: String,
        button: UInt8,
        x: Double,
        y: Double,
        size: Double = 64,
        shape: VirtualControlShape = .circle,
        mode: KeyTriggerMode = .hold,
        dragToAim: Bool = false
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .mouseButton,
            x: x,
            y: y,
            size: size,
            shape: shape,
            mouseButton: button,
            triggerMode: mode,
            dragToAim: dragToAim
        )
    }

    static func joystick(
        x: Double = 0.14,
        y: Double = 0.72,
        size: Double = 148,
        outerSprint: Bool = true,
        floating: Bool = false
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: "WASD",
            kind: .wasdJoystick,
            x: x,
            y: y,
            size: size,
            outerSprintShift: outerSprint,
            floatingOrigin: floating
        )
    }

    static func lookPad(x: Double = 0.66, y: Double = 0.44, width: Double = 280, height: Double = 210) -> VirtualControlItem {
        VirtualControlItem(
            label: "视角滑动区",
            kind: .lookPad,
            x: x,
            y: y,
            size: width,
            heightSize: height,
            shape: .roundedRect
        )
    }

    static func skillWheel(_ label: String, scancode: UInt16, x: Double, y: Double, size: Double = 62) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .mobaSkillWheel,
            x: x,
            y: y,
            size: size,
            scancode: scancode
        )
    }

    static func combo(
        _ label: String,
        scancodes: [UInt16],
        x: Double,
        y: Double,
        size: Double = 60,
        shape: VirtualControlShape = .capsule
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .comboKeys,
            x: x,
            y: y,
            size: size,
            shape: shape,
            comboScancodes: scancodes
        )
    }

    static func macro(
        _ label: String,
        steps: [MacroStep],
        x: Double,
        y: Double,
        size: Double = 60,
        shape: VirtualControlShape = .roundedRect
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .macroSequence,
            x: x,
            y: y,
            size: size,
            shape: shape,
            macroSteps: steps
        )
    }

    static func wheel(_ label: String, delta: Int16, x: Double, y: Double, size: Double = 50) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .mouseWheel,
            x: x,
            y: y,
            size: size,
            shape: .roundedRect,
            wheelDelta: delta
        )
    }

    static func crosshair() -> VirtualControlItem {
        VirtualControlItem(
            label: "+",
            kind: .crosshair,
            x: 0.5,
            y: 0.5,
            size: 26
        )
    }

    static func gamepadStick(
        side: VirtualGamepadSide,
        x: Double,
        y: Double,
        size: Double = 132
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: side.shortLabel,
            kind: .gamepadStick,
            x: x,
            y: y,
            size: size,
            gamepadSide: side
        )
    }

    static func gamepadBtn(
        _ button: VirtualGamepadButton,
        label: String? = nil,
        x: Double,
        y: Double,
        size: Double = 54,
        shape: VirtualControlShape = .circle,
        mode: KeyTriggerMode = .hold
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label ?? button.shortLabel,
            kind: .gamepadButton,
            x: x,
            y: y,
            size: size,
            shape: shape,
            triggerMode: mode,
            gamepadButton: button
        )
    }

    static func screenTap(
        _ label: String = "定点点击",
        x: Double = 0.5,
        y: Double = 0.72,
        targetX: Double = 0.5,
        targetY: Double = 0.5,
        size: Double = 60,
        shape: VirtualControlShape = .capsule
    ) -> VirtualControlItem {
        VirtualControlItem(
            label: label,
            kind: .screenTap,
            x: x,
            y: y,
            size: size,
            shape: shape,
            targetXNorm: targetX,
            targetYNorm: targetY
        )
    }
}

struct VirtualControlProfile: Identifiable, Codable, Equatable {
    var schemaVersion: Int = 2
    var id: String = UUID().uuidString
    var name: String
    var category: String = "游戏"
    var opacity: Double
    var items: [VirtualControlItem]
    /// Dedicated compact phone landscape items (falls back to `items` if nil)
    var phoneItems: [VirtualControlItem]?

    /// Backward-compatibility alias for callers reading `iphoneLandscapeItems`
    var iphoneLandscapeItems: [VirtualControlItem]? {
        get { phoneItems }
        set { phoneItems = newValue }
    }

    enum CodingKeys: String, CodingKey {
        case schemaVersion, id, name, category, opacity, items, phoneItems
        // Legacy v1 iOS key
        case iphoneLandscapeItems
    }

    init(
        schemaVersion: Int = 2,
        id: String = UUID().uuidString,
        name: String,
        category: String = "游戏",
        opacity: Double,
        items: [VirtualControlItem],
        phoneItems: [VirtualControlItem]? = nil
    ) {
        self.schemaVersion = schemaVersion
        self.id = id
        self.name = name
        self.category = category
        self.opacity = opacity
        self.items = items
        self.phoneItems = phoneItems
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.schemaVersion = (try? c.decode(Int.self, forKey: .schemaVersion)) ?? 1
        if let strId = try? c.decode(String.self, forKey: .id), !strId.isEmpty {
            self.id = strId
        } else if let uuidId = try? c.decode(UUID.self, forKey: .id) {
            self.id = uuidId.uuidString
        } else {
            self.id = UUID().uuidString
        }
        self.name = (try? c.decode(String.self, forKey: .name)) ?? "自定义方案"
        self.category = (try? c.decode(String.self, forKey: .category)) ?? "游戏"
        self.opacity = (try? c.decode(Double.self, forKey: .opacity)) ?? 0.72
        self.items = (try? c.decode([VirtualControlItem].self, forKey: .items)) ?? []
        if let pItems = try? c.decodeIfPresent([VirtualControlItem].self, forKey: .phoneItems) {
            self.phoneItems = pItems
        } else {
            self.phoneItems = try? c.decodeIfPresent([VirtualControlItem].self, forKey: .iphoneLandscapeItems)
        }
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(2, forKey: .schemaVersion)
        try c.encode(id, forKey: .id)
        try c.encode(name, forKey: .name)
        try c.encode(category, forKey: .category)
        try c.encode(opacity, forKey: .opacity)
        try c.encode(items, forKey: .items)
        try c.encode(phoneItems, forKey: .phoneItems)
    }

    func activeItems(isCompactPhone: Bool) -> [VirtualControlItem] {
        if isCompactPhone, let compact = phoneItems {
            return compact
        }
        return items
    }

    // MARK: - 5 Built-in Schema v2 Presets (Tablet + Phone Landscape)

    // 1. FPS 射击
    static let fpsShooter = VirtualControlProfile(
        id: "fps-default",
        name: "FPS 射击",
        category: "FPS",
        opacity: 0.72,
        items: [
            .joystick(x: 0.14, y: 0.72, size: 152, outerSprint: true),
            .lookPad(x: 0.65, y: 0.44, width: 300, height: 240),
            .crosshair(),
            .mouse("开火", button: 1, x: 0.13, y: 0.42, size: 68, dragToAim: true),
            .mouse("开火R", button: 1, x: 0.82, y: 0.76, size: 74, dragToAim: true),
            .mouse("开镜", button: 2, x: 0.90, y: 0.56, size: 62, mode: .toggle),
            .key("R换弹", scancode: 0x13, x: 0.73, y: 0.82, size: 54),
            .key("C蹲", scancode: 0x2E, x: 0.88, y: 0.84, size: 54),
            .key("跳", scancode: 0x39, x: 0.92, y: 0.70, size: 58),
            .key("Q探头", scancode: 0x10, x: 0.24, y: 0.42, size: 48),
            .key("E探头", scancode: 0x12, x: 0.31, y: 0.42, size: 48),
            .key("F互动", scancode: 0x21, x: 0.70, y: 0.61, size: 50),
            .key("Tab", scancode: 0x0F, x: 0.17, y: 0.12, size: 52, shape: .capsule),
            .key("Esc", scancode: 0x01, x: 0.08, y: 0.12, size: 48, shape: .capsule)
        ],
        phoneItems: [
            .joystick(x: 0.15, y: 0.69, size: 126, outerSprint: true),
            .lookPad(x: 0.67, y: 0.44, width: 240, height: 185),
            .crosshair(),
            .mouse("开火", button: 1, x: 0.13, y: 0.34, size: 58, dragToAim: true),
            .mouse("开火R", button: 1, x: 0.84, y: 0.71, size: 64, dragToAim: true),
            .mouse("开镜", button: 2, x: 0.90, y: 0.46, size: 54, mode: .toggle),
            .key("R", scancode: 0x13, x: 0.73, y: 0.80, size: 46),
            .key("蹲", scancode: 0x2E, x: 0.84, y: 0.87, size: 46),
            .key("跳", scancode: 0x39, x: 0.92, y: 0.62, size: 50),
            .key("Q", scancode: 0x10, x: 0.25, y: 0.32, size: 42),
            .key("E", scancode: 0x12, x: 0.32, y: 0.32, size: 42),
            .key("F", scancode: 0x21, x: 0.72, y: 0.60, size: 44),
            .key("Esc", scancode: 0x01, x: 0.10, y: 0.13, size: 44, shape: .capsule)
        ]
    )

    // 2. MOBA 竞技
    static let mobaArena = VirtualControlProfile(
        id: "moba-default",
        name: "MOBA 竞技",
        category: "MOBA",
        opacity: 0.74,
        items: [
            .mouse("右键走位", button: 2, x: 0.14, y: 0.73, size: 78),
            .key("A走A", scancode: 0x1E, x: 0.64, y: 0.84, size: 56),
            .skillWheel("Q", scancode: 0x10, x: 0.71, y: 0.79, size: 62),
            .skillWheel("W", scancode: 0x11, x: 0.78, y: 0.69, size: 62),
            .skillWheel("E", scancode: 0x12, x: 0.86, y: 0.59, size: 62),
            .skillWheel("R大招", scancode: 0x13, x: 0.91, y: 0.47, size: 66),
            .key("D", scancode: 0x20, x: 0.81, y: 0.86, size: 50),
            .key("F闪现", scancode: 0x21, x: 0.89, y: 0.84, size: 54),
            .key("B回城", scancode: 0x30, x: 0.08, y: 0.86, size: 52, shape: .capsule),
            .key("Space", scancode: 0x39, x: 0.25, y: 0.84, size: 56, shape: .capsule),
            .key("Tab", scancode: 0x0F, x: 0.10, y: 0.14, size: 48, shape: .capsule)
        ],
        phoneItems: [
            .mouse("走位", button: 2, x: 0.14, y: 0.70, size: 68),
            .key("A", scancode: 0x1E, x: 0.62, y: 0.83, size: 48),
            .skillWheel("Q", scancode: 0x10, x: 0.70, y: 0.77, size: 54),
            .skillWheel("W", scancode: 0x11, x: 0.77, y: 0.63, size: 54),
            .skillWheel("E", scancode: 0x12, x: 0.85, y: 0.49, size: 54),
            .skillWheel("R", scancode: 0x13, x: 0.90, y: 0.35, size: 58),
            .key("D", scancode: 0x20, x: 0.80, y: 0.85, size: 44),
            .key("F", scancode: 0x21, x: 0.89, y: 0.82, size: 48),
            .key("B", scancode: 0x30, x: 0.09, y: 0.86, size: 46, shape: .capsule),
            .key("视角", scancode: 0x39, x: 0.25, y: 0.84, size: 48, shape: .capsule)
        ]
    )

    // 3. 动作 RPG
    static let actionRpg = VirtualControlProfile(
        id: "arpg-default",
        name: "动作 RPG",
        category: "ARPG",
        opacity: 0.72,
        items: [
            .joystick(x: 0.14, y: 0.72, size: 150, outerSprint: true),
            .lookPad(x: 0.64, y: 0.42, width: 280, height: 210),
            .mouse("普攻", button: 1, x: 0.81, y: 0.76, size: 70, dragToAim: true),
            .mouse("重击", button: 2, x: 0.91, y: 0.62, size: 60),
            .key("闪避", scancode: 0x39, x: 0.88, y: 0.83, size: 62),
            .key("冲刺", scancode: 0x2A, x: 0.71, y: 0.83, size: 54),
            .key("E技能", scancode: 0x12, x: 0.77, y: 0.59, size: 56),
            .key("Q大招", scancode: 0x10, x: 0.88, y: 0.48, size: 58),
            .key("F交互", scancode: 0x21, x: 0.66, y: 0.66, size: 50),
            .macro(
                "轻重连招",
                steps: [
                    MacroStep(label: "轻击", scancode: 0, extended: false, mouseButton: 1, holdMs: 40, delayAfterMs: 120),
                    MacroStep(label: "重击", scancode: 0, extended: false, mouseButton: 2, holdMs: 50, delayAfterMs: 60)
                ],
                x: 0.68,
                y: 0.76,
                size: 54
            ),
            .key("1", scancode: 0x02, x: 0.94, y: 0.22, size: 44),
            .key("2", scancode: 0x03, x: 0.94, y: 0.30, size: 44),
            .key("Esc", scancode: 0x01, x: 0.08, y: 0.12, size: 46, shape: .capsule)
        ],
        phoneItems: [
            .joystick(x: 0.15, y: 0.69, size: 124, outerSprint: true),
            .lookPad(x: 0.66, y: 0.42, width: 220, height: 175),
            .mouse("普攻", button: 1, x: 0.81, y: 0.73, size: 60, dragToAim: true),
            .mouse("重击", button: 2, x: 0.91, y: 0.56, size: 52),
            .key("闪避", scancode: 0x39, x: 0.89, y: 0.82, size: 54),
            .key("冲刺", scancode: 0x2A, x: 0.71, y: 0.83, size: 46),
            .key("E", scancode: 0x12, x: 0.76, y: 0.54, size: 48),
            .key("Q", scancode: 0x10, x: 0.86, y: 0.41, size: 50),
            .key("F", scancode: 0x21, x: 0.66, y: 0.64, size: 44),
            .key("Esc", scancode: 0x01, x: 0.10, y: 0.13, size: 44, shape: .capsule)
        ]
    )

    // 4. 原生 Xbox 手柄
    static let xboxGamepad = VirtualControlProfile(
        id: "xbox-gamepad-default",
        name: "原生 Xbox 手柄",
        category: "手柄",
        opacity: 0.72,
        items: [
            .gamepadBtn(.lt, x: 0.10, y: 0.18, size: 68, shape: .capsule),
            .gamepadBtn(.lb, x: 0.10, y: 0.31, size: 68, shape: .capsule),
            .gamepadBtn(.rt, x: 0.90, y: 0.18, size: 68, shape: .capsule),
            .gamepadBtn(.rb, x: 0.90, y: 0.31, size: 68, shape: .capsule),
            .gamepadStick(side: .left, x: 0.15, y: 0.57, size: 132),
            .gamepadStick(side: .right, x: 0.70, y: 0.74, size: 122),
            .gamepadBtn(.dpadUp, x: 0.25, y: 0.71, size: 46, shape: .roundedRect),
            .gamepadBtn(.dpadDown, x: 0.25, y: 0.87, size: 46, shape: .roundedRect),
            .gamepadBtn(.dpadLeft, x: 0.19, y: 0.79, size: 46, shape: .roundedRect),
            .gamepadBtn(.dpadRight, x: 0.31, y: 0.79, size: 46, shape: .roundedRect),
            .gamepadBtn(.y, x: 0.86, y: 0.48, size: 52),
            .gamepadBtn(.x, x: 0.79, y: 0.59, size: 52),
            .gamepadBtn(.b, x: 0.93, y: 0.59, size: 52),
            .gamepadBtn(.a, x: 0.86, y: 0.70, size: 54),
            .gamepadBtn(.back, x: 0.43, y: 0.86, size: 54, shape: .capsule),
            .gamepadBtn(.start, x: 0.57, y: 0.86, size: 54, shape: .capsule),
            .gamepadBtn(.l3, x: 0.35, y: 0.57, size: 44),
            .gamepadBtn(.r3, x: 0.86, y: 0.85, size: 44)
        ],
        phoneItems: [
            .gamepadBtn(.lt, x: 0.12, y: 0.16, size: 58, shape: .capsule),
            .gamepadBtn(.lb, x: 0.12, y: 0.30, size: 58, shape: .capsule),
            .gamepadBtn(.rt, x: 0.88, y: 0.16, size: 58, shape: .capsule),
            .gamepadBtn(.rb, x: 0.88, y: 0.30, size: 58, shape: .capsule),
            .gamepadStick(side: .left, x: 0.15, y: 0.58, size: 110),
            .gamepadStick(side: .right, x: 0.69, y: 0.74, size: 102),
            .gamepadBtn(.dpadUp, x: 0.27, y: 0.70, size: 40, shape: .roundedRect),
            .gamepadBtn(.dpadDown, x: 0.27, y: 0.88, size: 40, shape: .roundedRect),
            .gamepadBtn(.dpadLeft, x: 0.21, y: 0.79, size: 40, shape: .roundedRect),
            .gamepadBtn(.dpadRight, x: 0.33, y: 0.79, size: 40, shape: .roundedRect),
            .gamepadBtn(.y, x: 0.85, y: 0.47, size: 46),
            .gamepadBtn(.x, x: 0.78, y: 0.59, size: 46),
            .gamepadBtn(.b, x: 0.92, y: 0.59, size: 46),
            .gamepadBtn(.a, x: 0.85, y: 0.71, size: 48),
            .gamepadBtn(.back, x: 0.43, y: 0.88, size: 48, shape: .capsule),
            .gamepadBtn(.start, x: 0.57, y: 0.88, size: 48, shape: .capsule)
        ]
    )

    // 5. 高效快捷键
    static let quickShortcuts = VirtualControlProfile(
        id: "shortcuts-default",
        name: "高效快捷键",
        category: "办公",
        opacity: 0.76,
        items: [
            .combo("复制", scancodes: [0x1D, 0x2E], x: 0.08, y: 0.30, size: 62, shape: .capsule),
            .combo("粘贴", scancodes: [0x1D, 0x2F], x: 0.08, y: 0.42, size: 62, shape: .capsule),
            .combo("撤销", scancodes: [0x1D, 0x2C], x: 0.08, y: 0.54, size: 62, shape: .capsule),
            .combo("保存", scancodes: [0x1D, 0x1F], x: 0.08, y: 0.66, size: 62, shape: .capsule),
            .combo("切窗", scancodes: [0x38, 0x0F], x: 0.92, y: 0.30, size: 62, shape: .capsule),
            .wheel("滚轮↑", delta: 120, x: 0.92, y: 0.45, size: 54),
            .wheel("滚轮↓", delta: -120, x: 0.92, y: 0.58, size: 54),
            .key("Enter", scancode: 0x1C, x: 0.92, y: 0.73, size: 60, shape: .roundedRect),
            .key("Space", scancode: 0x39, x: 0.50, y: 0.88, size: 96, shape: .capsule),
            .key("Esc", scancode: 0x01, x: 0.08, y: 0.14, size: 52, shape: .capsule)
        ],
        phoneItems: [
            .combo("复制", scancodes: [0x1D, 0x2E], x: 0.10, y: 0.28, size: 54, shape: .capsule),
            .combo("粘贴", scancodes: [0x1D, 0x2F], x: 0.10, y: 0.43, size: 54, shape: .capsule),
            .combo("撤销", scancodes: [0x1D, 0x2C], x: 0.10, y: 0.58, size: 54, shape: .capsule),
            .combo("保存", scancodes: [0x1D, 0x1F], x: 0.10, y: 0.73, size: 54, shape: .capsule),
            .combo("切窗", scancodes: [0x38, 0x0F], x: 0.90, y: 0.28, size: 54, shape: .capsule),
            .wheel("滚轮↑", delta: 120, x: 0.90, y: 0.44, size: 48),
            .wheel("滚轮↓", delta: -120, x: 0.90, y: 0.59, size: 48),
            .key("Enter", scancode: 0x1C, x: 0.90, y: 0.75, size: 54, shape: .roundedRect),
            .key("Space", scancode: 0x39, x: 0.50, y: 0.88, size: 84, shape: .capsule)
        ]
    )

    static let allBuiltInPresets: [VirtualControlProfile] = [
        .fpsShooter,
        .mobaArena,
        .actionRpg,
        .xboxGamepad,
        .quickShortcuts
    ]
}

// MARK: - Virtual Gamepad XInput Aggregator

struct VirtualGamepadSnapshot: Equatable {
    var buttons: UInt16 = 0
    var lt: UInt8 = 0
    var rt: UInt8 = 0
    var lx: Int16 = 0
    var ly: Int16 = 0
    var rx: Int16 = 0
    var ry: Int16 = 0

    static let neutral = VirtualGamepadSnapshot()
}

enum VirtualGamepadAggregator {
    /// Converts touch-space stick offset `(dx, dy)` into XInput `[-32767, 32767]` with deadzone & Y-up negation.
    static func normalizeStick(
        dx: CGFloat,
        dy: CGFloat,
        maxRadius: CGFloat,
        deadZone: CGFloat = 0.14
    ) -> (Int16, Int16) {
        let safeR = max(maxRadius, 1.0)
        let nx = dx / safeR
        let ny = -dy / safeR // Screen Y down -> XInput Y up
        let mag = hypot(nx, ny)
        guard mag > deadZone else { return (0, 0) }
        let clampedMag = min(1.0, mag)
        let scale = (clampedMag - deadZone) / ((1.0 - deadZone) * mag)
        return (
            Int16(clamping: Int((nx * scale * 32767.0).rounded())),
            Int16(clamping: Int((ny * scale * 32767.0).rounded()))
        )
    }

    static func aggregate(
        sticks: [(side: VirtualGamepadSide, x: Int16, y: Int16)],
        pressedButtons: [VirtualGamepadButton]
    ) -> VirtualGamepadSnapshot {
        var snap = VirtualGamepadSnapshot()
        for (side, x, y) in sticks {
            switch side {
            case .left:
                if abs(Int(x)) >= abs(Int(snap.lx)) { snap.lx = x }
                if abs(Int(y)) >= abs(Int(snap.ly)) { snap.ly = y }
            case .right:
                if abs(Int(x)) >= abs(Int(snap.rx)) { snap.rx = x }
                if abs(Int(y)) >= abs(Int(snap.ry)) { snap.ry = y }
            }
        }
        for btn in pressedButtons {
            switch btn {
            case .lt: snap.lt = 255
            case .rt: snap.rt = 255
            default: snap.buttons |= btn.xinputBitmask
            }
        }
        return snap
    }
}

// MARK: - Full Visual PC Keyboard & Mouse & Xbox Key Catalog

struct PcKeySpecEntry: Identifiable, Hashable {
    let id: String
    let label: String
    let scancode: UInt16
    let extended: Bool
    let widthWeight: CGFloat

    init(_ label: String, sc: UInt16, ext: Bool = false, weight: CGFloat = 1.0, id: String? = nil) {
        self.id = id ?? "\(label)_\(sc)_\(ext)"
        self.label = label
        self.scancode = sc
        self.extended = ext
        self.widthWeight = weight
    }
}

enum PcKeyCatalog {
    static let functionRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("Esc", sc: 0x01, weight: 1.15),
        PcKeySpecEntry("F1", sc: 0x3B), PcKeySpecEntry("F2", sc: 0x3C), PcKeySpecEntry("F3", sc: 0x3D),
        PcKeySpecEntry("F4", sc: 0x3E), PcKeySpecEntry("F5", sc: 0x3F), PcKeySpecEntry("F6", sc: 0x40),
        PcKeySpecEntry("F7", sc: 0x41), PcKeySpecEntry("F8", sc: 0x42), PcKeySpecEntry("F9", sc: 0x43),
        PcKeySpecEntry("F10", sc: 0x44), PcKeySpecEntry("F11", sc: 0x57), PcKeySpecEntry("F12", sc: 0x58),
    ]

    static let numberRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("`", sc: 0x29),
        PcKeySpecEntry("1", sc: 0x02), PcKeySpecEntry("2", sc: 0x03), PcKeySpecEntry("3", sc: 0x04),
        PcKeySpecEntry("4", sc: 0x05), PcKeySpecEntry("5", sc: 0x06), PcKeySpecEntry("6", sc: 0x07),
        PcKeySpecEntry("7", sc: 0x08), PcKeySpecEntry("8", sc: 0x09), PcKeySpecEntry("9", sc: 0x0A),
        PcKeySpecEntry("0", sc: 0x0B), PcKeySpecEntry("-", sc: 0x0C), PcKeySpecEntry("=", sc: 0x0D),
        PcKeySpecEntry("⌫", sc: 0x0E, weight: 1.65)
    ]

    static let qwertyRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("Tab", sc: 0x0F, weight: 1.35),
        PcKeySpecEntry("Q", sc: 0x10), PcKeySpecEntry("W", sc: 0x11), PcKeySpecEntry("E", sc: 0x12),
        PcKeySpecEntry("R", sc: 0x13), PcKeySpecEntry("T", sc: 0x14), PcKeySpecEntry("Y", sc: 0x15),
        PcKeySpecEntry("U", sc: 0x16), PcKeySpecEntry("I", sc: 0x17), PcKeySpecEntry("O", sc: 0x18),
        PcKeySpecEntry("P", sc: 0x19), PcKeySpecEntry("[", sc: 0x1A), PcKeySpecEntry("]", sc: 0x1B),
        PcKeySpecEntry("\\", sc: 0x2B, weight: 1.2)
    ]

    static let asdfRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("Caps", sc: 0x3A, weight: 1.5),
        PcKeySpecEntry("A", sc: 0x1E), PcKeySpecEntry("S", sc: 0x1F), PcKeySpecEntry("D", sc: 0x20),
        PcKeySpecEntry("F", sc: 0x21), PcKeySpecEntry("G", sc: 0x22), PcKeySpecEntry("H", sc: 0x23),
        PcKeySpecEntry("J", sc: 0x24), PcKeySpecEntry("K", sc: 0x25), PcKeySpecEntry("L", sc: 0x26),
        PcKeySpecEntry(";", sc: 0x27), PcKeySpecEntry("'", sc: 0x28),
        PcKeySpecEntry("Enter", sc: 0x1C, weight: 1.85)
    ]

    static let zxcvRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("Shift", sc: 0x2A, weight: 1.9),
        PcKeySpecEntry("Z", sc: 0x2C), PcKeySpecEntry("X", sc: 0x2D), PcKeySpecEntry("C", sc: 0x2E),
        PcKeySpecEntry("V", sc: 0x2F), PcKeySpecEntry("B", sc: 0x30), PcKeySpecEntry("N", sc: 0x31),
        PcKeySpecEntry("M", sc: 0x32), PcKeySpecEntry(",", sc: 0x33), PcKeySpecEntry(".", sc: 0x34),
        PcKeySpecEntry("/", sc: 0x35),
        PcKeySpecEntry("RShift", sc: 0x36, weight: 1.6)
    ]

    static let bottomModifierRow: [PcKeySpecEntry] = [
        PcKeySpecEntry("Ctrl", sc: 0x1D, weight: 1.3),
        PcKeySpecEntry("Win", sc: 0x5B, ext: true, weight: 1.2),
        PcKeySpecEntry("Alt", sc: 0x38, weight: 1.2),
        PcKeySpecEntry("Space", sc: 0x39, weight: 4.5),
        PcKeySpecEntry("RAlt", sc: 0x38, ext: true, weight: 1.2),
        PcKeySpecEntry("RCtrl", sc: 0x1D, ext: true, weight: 1.3)
    ]

    static let navigationAndArrows: [PcKeySpecEntry] = [
        PcKeySpecEntry("↑", sc: 0x48, ext: true),
        PcKeySpecEntry("↓", sc: 0x50, ext: true),
        PcKeySpecEntry("←", sc: 0x4B, ext: true),
        PcKeySpecEntry("→", sc: 0x4D, ext: true),
        PcKeySpecEntry("Ins", sc: 0x52, ext: true),
        PcKeySpecEntry("Del", sc: 0x53, ext: true),
        PcKeySpecEntry("Home", sc: 0x47, ext: true),
        PcKeySpecEntry("End", sc: 0x4F, ext: true),
        PcKeySpecEntry("PgUp", sc: 0x49, ext: true),
        PcKeySpecEntry("PgDn", sc: 0x51, ext: true),
        PcKeySpecEntry("PrtSc", sc: 0x37, ext: true),
        PcKeySpecEntry("Menu", sc: 0x5D, ext: true)
    ]

    static let numpadKeys: [PcKeySpecEntry] = [
        PcKeySpecEntry("Num7", sc: 0x47), PcKeySpecEntry("Num8", sc: 0x48), PcKeySpecEntry("Num9", sc: 0x49),
        PcKeySpecEntry("Num4", sc: 0x4B), PcKeySpecEntry("Num5", sc: 0x4C), PcKeySpecEntry("Num6", sc: 0x4D),
        PcKeySpecEntry("Num1", sc: 0x4F), PcKeySpecEntry("Num2", sc: 0x50), PcKeySpecEntry("Num3", sc: 0x51),
        PcKeySpecEntry("Num0", sc: 0x52), PcKeySpecEntry("Num.", sc: 0x53),
        PcKeySpecEntry("Num+", sc: 0x4E), PcKeySpecEntry("Num-", sc: 0x4A),
        PcKeySpecEntry("Num*", sc: 0x37), PcKeySpecEntry("Num/", sc: 0x35, ext: true),
        PcKeySpecEntry("Num↵", sc: 0x1C, ext: true)
    ]

    static let allKeyboardEntries: [PcKeySpecEntry] =
        functionRow + numberRow + qwertyRow + asdfRow + zxcvRow + bottomModifierRow + navigationAndArrows + numpadKeys

    static func defaultExtended(for scancode: UInt16) -> Bool {
        switch scancode {
        case 0x5B, 0x5C, 0x5D, 0x48, 0x50, 0x4B, 0x4D, 0x47, 0x4F, 0x49, 0x51, 0x52, 0x53:
            return true
        default:
            return false
        }
    }

    static func displayLabel(for scancode: UInt16, extended: Bool = false) -> String {
        if let exact = allKeyboardEntries.first(where: { $0.scancode == scancode && $0.extended == extended }) {
            return exact.label
        }
        if let fallback = allKeyboardEntries.first(where: { $0.scancode == scancode }) {
            return fallback.label
        }
        return String(format: "0x%02X", scancode)
    }
}
