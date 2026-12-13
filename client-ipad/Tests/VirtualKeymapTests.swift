import CoreGraphics
import Foundation
import XCTest
@testable import LumaDeskProtocol

final class VirtualKeymapTests: XCTestCase {
    func testV2KeymapJsonRoundtripAll12Kinds() throws {
        let profile = VirtualControlProfile(
            schemaVersion: 2,
            id: "pro-test",
            name: "全功能测试方案",
            category: "测试",
            opacity: 0.72,
            items: [
                .joystick(x: 0.14, y: 0.72, size: 148, outerSprint: true, floating: true),
                .lookPad(x: 0.65, y: 0.44, width: 280, height: 210),
                .key("开火键", scancode: 0x12, x: 0.30, y: 0.40, size: 58, shape: .roundedRect, mode: .turbo, turboHz: 15, dragToAim: true),
                .mouse("主武器", button: 1, x: 0.87, y: 0.68, size: 74, shape: .circle, mode: .hold, dragToAim: true),
                .skillWheel("Q", scancode: 0x10, x: 0.72, y: 0.78, size: 62),
                .combo("切窗", scancodes: [0x38, 0x0F], x: 0.20, y: 0.20, size: 60, shape: .capsule),
                .macro(
                    "连招",
                    steps: [MacroStep(label: "E", scancode: 18, extended: false, mouseButton: 0, holdMs: 45, delayAfterMs: 80)],
                    x: 0.75,
                    y: 0.60,
                    size: 60
                ),
                .wheel("滚轮↑", delta: 120, x: 0.90, y: 0.40, size: 50),
                .crosshair(),
                .gamepadStick(side: .left, x: 0.16, y: 0.58, size: 132),
                .gamepadBtn(.rt, x: 0.90, y: 0.18, size: 68, shape: .capsule, mode: .toggle),
                .screenTap("背包", x: 0.50, y: 0.82, targetX: 0.92, targetY: 0.12, size: 60, shape: .capsule)
            ],
            phoneItems: [
                .gamepadBtn(.a, x: 0.85, y: 0.72, size: 48)
            ]
        )

        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        let data = try enc.encode(profile)
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(obj["schemaVersion"] as? Int, 2)
        XCTAssertEqual(obj["id"] as? String, "pro-test")

        let decoded = try JSONDecoder().decode(VirtualControlProfile.self, from: data)
        XCTAssertEqual(decoded.schemaVersion, 2)
        XCTAssertEqual(decoded.items.count, 12)
        XCTAssertEqual(decoded.phoneItems?.count, 1)
        XCTAssertEqual(decoded, profile)

        let fireItem = decoded.items[3]
        XCTAssertEqual(fireItem.kind, .mouseButton)
        XCTAssertTrue(fireItem.dragToAim)
        XCTAssertEqual(fireItem.shape, .circle)

        let tapItem = decoded.items[11]
        XCTAssertEqual(tapItem.kind, .screenTap)
        XCTAssertEqual(tapItem.targetXNorm, 0.92, accuracy: 0.001)
        XCTAssertEqual(tapItem.targetYNorm, 0.12, accuracy: 0.001)
    }

    func testV1IosBackwardCompatibilityDecode() throws {
        let legacyIosJson = """
        {
          "id": "550E8400-E29B-41D4-A716-446655440000",
          "name": "旧版 iOS 方案",
          "category": "FPS",
          "opacity": 0.66,
          "items": [
            {
              "id": "550E8400-E29B-41D4-A716-446655440001",
              "label": "WASD",
              "kind": "WASD 摇杆",
              "x": 0.14,
              "y": 0.73,
              "size": 152,
              "scancode": 0,
              "extended": false,
              "mouseButton": 0,
              "triggerMode": "按住",
              "turboHz": 10.0,
              "outerSprintShift": true,
              "floatingOrigin": false,
              "comboScancodes": [],
              "macroSteps": [],
              "wheelDelta": 0
            },
            {
              "id": "550E8400-E29B-41D4-A716-446655440002",
              "label": "连发E",
              "kind": "单键",
              "x": 0.80,
              "y": 0.60,
              "size": 58,
              "scancode": 18,
              "extended": false,
              "mouseButton": 0,
              "triggerMode": "连发(Hz)",
              "turboHz": 12.0
            }
          ],
          "iphoneLandscapeItems": [
            {
              "id": "550E8400-E29B-41D4-A716-446655440003",
              "label": "右键",
              "kind": "鼠标键",
              "x": 0.9,
              "y": 0.5,
              "size": 56,
              "scancode": 0,
              "extended": false,
              "mouseButton": 2,
              "triggerMode": "切换锁住"
            }
          ]
        }
        """

        let data = try XCTUnwrap(legacyIosJson.data(using: .utf8))
        let decoded = try JSONDecoder().decode(VirtualControlProfile.self, from: data)
        XCTAssertEqual(decoded.items.count, 2)
        XCTAssertEqual(decoded.items[0].kind, .wasdJoystick)
        XCTAssertEqual(decoded.items[1].kind, .keyButton)
        XCTAssertEqual(decoded.items[1].triggerMode, .turbo)
        XCTAssertEqual(decoded.phoneItems?.count, 1)
        XCTAssertEqual(decoded.phoneItems?[0].kind, .mouseButton)
        XCTAssertEqual(decoded.phoneItems?[0].triggerMode, .toggle)

        // Re-encoding upgrades cleanly to schemaVersion 2
        let reencoded = try JSONEncoder().encode(decoded)
        let v2Obj = try XCTUnwrap(JSONSerialization.jsonObject(with: reencoded) as? [String: Any])
        XCTAssertEqual(v2Obj["schemaVersion"] as? Int, 2)
    }

    func testV1AndroidBackwardCompatibilityDecode() throws {
        let legacyAndroidJson = """
        {
          "id": "fps",
          "name": "Android 旧版配置",
          "opacity": 0.72,
          "items": [
            { "id": "wasd", "type": "wasd_joystick", "label": "WASD", "x": 0.14, "y": 0.68, "size": 124, "vk": 0, "scan": 0, "ext": false, "mouse_btn": 1 },
            { "id": "copy", "type": "combo_keys", "label": "Ctrl+C", "x": 0.10, "y": 0.82, "size": 58, "vk": 0, "scan": 0, "ext": false, "mouse_btn": 1, "combo": [{"vk": 162, "scan": 29}, {"vk": 67, "scan": 46}] }
          ]
        }
        """
        let data = try XCTUnwrap(legacyAndroidJson.data(using: .utf8))
        let decoded = try JSONDecoder().decode(VirtualControlProfile.self, from: data)
        XCTAssertEqual(decoded.id, "fps")
        XCTAssertEqual(decoded.items.count, 2)
        XCTAssertEqual(decoded.items[0].kind, .wasdJoystick)
        XCTAssertEqual(decoded.items[1].kind, .comboKeys)
        XCTAssertEqual(decoded.items[1].comboScancodes, [29, 46])
    }

    func testBuiltIn5PresetsHaveTabletAndPhoneLayouts() {
        let presets = VirtualControlProfile.allBuiltInPresets
        XCTAssertEqual(presets.map(\.name), ["FPS 射击", "MOBA 竞技", "动作 RPG", "原生 Xbox 手柄", "高效快捷键"])
        for preset in presets {
            XCTAssertFalse(preset.items.isEmpty)
            XCTAssertFalse(preset.phoneItems?.isEmpty ?? true)
        }
    }

    func testVirtualGamepadAggregatorXInputBitmasksAndSticks() {
        // Screen Y negative (upward) maps to positive XInput Y (+32767)
        let (lx, ly) = VirtualGamepadAggregator.normalizeStick(dx: 0, dy: -50, maxRadius: 50)
        XCTAssertEqual(lx, 0)
        XCTAssertEqual(ly, 32767)

        // Inside deadzone stays 0
        let dead = VirtualGamepadAggregator.normalizeStick(dx: 3, dy: -3, maxRadius: 50)
        XCTAssertEqual(dead.0, 0)
        XCTAssertEqual(dead.1, 0)

        let snap = VirtualGamepadAggregator.aggregate(
            sticks: [(side: .left, x: lx, y: ly), (side: .right, x: -16384, y: -16384)],
            pressedButtons: [.a, .rb, .lt, .rt, .dpadUp, .start]
        )
        XCTAssertEqual(snap.buttons, 0x1000 | 0x0200 | 0x0001 | 0x0010)
        XCTAssertEqual(snap.lt, 255)
        XCTAssertEqual(snap.rt, 255)
        XCTAssertEqual(snap.lx, 0)
        XCTAssertEqual(snap.ly, 32767)
        XCTAssertEqual(snap.rx, -16384)
        XCTAssertEqual(snap.ry, -16384)

        XCTAssertEqual(VirtualGamepadAggregator.aggregate(sticks: [], pressedButtons: []), .neutral)
    }
}
