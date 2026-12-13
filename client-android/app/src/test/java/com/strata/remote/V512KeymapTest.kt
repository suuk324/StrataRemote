package com.strata.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class V512KeymapTest {

    @Test
    fun v2KeymapJsonRoundtripAll12WidgetKindsAndIosInterchange() {
        val profile = VirtualControlProfile(
            schemaVersion = 2,
            id = "pro-test",
            name = "全功能测试方案",
            category = "测试",
            opacity = 0.72,
            items = listOf(
                VirtualControlItem.joystick(x = 0.14, y = 0.72, size = 148.0, outerSprint = true, floating = true),
                VirtualControlItem.lookPad(x = 0.65, y = 0.44, width = 280.0, height = 210.0),
                VirtualControlItem.key(
                    "开火键",
                    scancode = 0x12,
                    x = 0.30,
                    y = 0.40,
                    size = 58.0,
                    shape = VirtualControlShape.roundedRect,
                    mode = KeyTriggerMode.turbo,
                    turboHz = 15.0,
                    dragToAim = true,
                ),
                VirtualControlItem.mouse(
                    "主武器",
                    button = 1,
                    x = 0.87,
                    y = 0.68,
                    size = 74.0,
                    shape = VirtualControlShape.circle,
                    mode = KeyTriggerMode.hold,
                    dragToAim = true,
                ).copy(itemOpacity = 0.9),
                VirtualControlItem.skillWheel("Q", scancode = 0x10, x = 0.72, y = 0.78, size = 62.0),
                VirtualControlItem.combo(
                    "切窗",
                    scancodes = listOf(0x38, 0x0F),
                    x = 0.20,
                    y = 0.20,
                    size = 60.0,
                    shape = VirtualControlShape.capsule,
                ),
                VirtualControlItem.macro(
                    "连招",
                    steps = listOf(
                        MacroStep(
                            id = "step-1",
                            label = "E",
                            scancode = 18,
                            extended = false,
                            mouseButton = 0,
                            holdMs = 45,
                            delayAfterMs = 80,
                        ),
                    ),
                    x = 0.75,
                    y = 0.60,
                    size = 60.0,
                ),
                VirtualControlItem.wheel("滚轮↑", delta = 120, x = 0.90, y = 0.40, size = 50.0),
                VirtualControlItem.crosshair(),
                VirtualControlItem.gamepadStick(side = VirtualGamepadSide.left, x = 0.16, y = 0.58, size = 132.0),
                VirtualControlItem.gamepadBtn(
                    VirtualGamepadButton.RT,
                    x = 0.90,
                    y = 0.18,
                    size = 68.0,
                    shape = VirtualControlShape.capsule,
                    mode = KeyTriggerMode.toggle,
                ),
                VirtualControlItem.screenTap(
                    "背包",
                    x = 0.50,
                    y = 0.82,
                    targetX = 0.92,
                    targetY = 0.12,
                    size = 60.0,
                    shape = VirtualControlShape.capsule,
                ),
            ),
            phoneItems = listOf(
                VirtualControlItem.gamepadBtn(VirtualGamepadButton.A, x = 0.85, y = 0.72, size = 48.0),
            ),
        )

        val json = VirtualControlPresets.toJson(profile, pretty = true)
        val obj = JSONObject(json)
        assertEquals(2, obj.getInt("schemaVersion"))
        assertEquals("pro-test", obj.getString("id"))

        val restored = VirtualControlPresets.fromJson(json)
        assertNotNull(restored)
        assertEquals(2, restored!!.schemaVersion)
        assertEquals(12, restored.items.size)
        assertEquals(1, restored.phoneItems?.size)
        assertEquals(profile, restored)
        assertEquals(VirtualControlKind.entries.size, restored.items.map { it.kind }.toSet().size)

        // Exact iOS-formatted v2 JSON sample covering all 12 widget kinds + explicit null optionals
        val iosV2Json = """
            {
              "schemaVersion": 2,
              "id": "ios-export-v2",
              "name": "iOS 导出预设",
              "category": "FPS",
              "opacity": 0.75,
              "items": [
                {
                  "id": "w1", "kind": "wasdJoystick", "label": "WASD", "x": 0.14, "y": 0.72, "size": 152,
                  "heightSize": null, "shape": "circle", "itemOpacity": null,
                  "scancode": 0, "extended": false, "mouseButton": 0, "triggerMode": "hold", "turboHz": 10.0,
                  "dragToAim": false, "outerSprintShift": true, "floatingOrigin": true,
                  "comboScancodes": [], "macroSteps": [], "wheelDelta": 0,
                  "gamepadSide": null, "gamepadButton": null, "targetXNorm": 0.5, "targetYNorm": 0.5
                },
                {
                  "id": "w2", "kind": "lookPad", "label": "视角滑动区", "x": 0.65, "y": 0.44, "size": 300,
                  "heightSize": 220, "shape": "roundedRect", "itemOpacity": null,
                  "scancode": 0, "extended": false, "mouseButton": 0, "triggerMode": "hold", "turboHz": 10.0,
                  "dragToAim": false, "outerSprintShift": true, "floatingOrigin": false,
                  "comboScancodes": [], "macroSteps": [], "wheelDelta": 0,
                  "gamepadSide": null, "gamepadButton": null, "targetXNorm": 0.5, "targetYNorm": 0.5
                },
                {
                  "id": "w3", "kind": "keyButton", "label": "R", "x": 0.73, "y": 0.82, "size": 54,
                  "heightSize": null, "shape": "circle", "itemOpacity": 0.85,
                  "scancode": 19, "extended": false, "mouseButton": 0, "triggerMode": "turbo", "turboHz": 12.0,
                  "dragToAim": true, "outerSprintShift": true, "floatingOrigin": false,
                  "comboScancodes": [], "macroSteps": [], "wheelDelta": 0,
                  "gamepadSide": null, "gamepadButton": null, "targetXNorm": 0.5, "targetYNorm": 0.5
                },
                {
                  "id": "w4", "kind": "mouseButton", "label": "开火", "x": 0.82, "y": 0.76, "size": 74,
                  "heightSize": null, "shape": "circle", "itemOpacity": null,
                  "scancode": 0, "extended": false, "mouseButton": 1, "triggerMode": "hold", "turboHz": 10.0,
                  "dragToAim": true, "outerSprintShift": true, "floatingOrigin": false,
                  "comboScancodes": [], "macroSteps": [], "wheelDelta": 0,
                  "gamepadSide": null, "gamepadButton": null, "targetXNorm": 0.5, "targetYNorm": 0.5
                },
                { "id": "w5", "kind": "mobaSkillWheel", "label": "Q", "x": 0.7, "y": 0.7, "size": 62, "scancode": 16, "extended": false },
                { "id": "w6", "kind": "comboKeys", "label": "复制", "x": 0.1, "y": 0.3, "size": 62, "shape": "capsule", "comboScancodes": [29, 46] },
                { "id": "w7", "kind": "macroSequence", "label": "连招", "x": 0.68, "y": 0.76, "size": 54, "shape": "roundedRect", "macroSteps": [{"id": "m1", "label": "轻击", "scancode": 0, "extended": false, "mouseButton": 1, "holdMs": 40, "delayAfterMs": 120}] },
                { "id": "w8", "kind": "mouseWheel", "label": "滚轮↑", "x": 0.92, "y": 0.45, "size": 54, "wheelDelta": 120 },
                { "id": "w9", "kind": "crosshair", "label": "+", "x": 0.5, "y": 0.5, "size": 26 },
                { "id": "w10", "kind": "gamepadStick", "label": "LS", "x": 0.15, "y": 0.57, "size": 132, "gamepadSide": "left" },
                { "id": "w11", "kind": "gamepadButton", "label": "A", "x": 0.86, "y": 0.7, "size": 54, "gamepadButton": "A" },
                { "id": "w12", "kind": "screenTap", "label": "商店", "x": 0.5, "y": 0.8, "size": 60, "shape": "capsule", "targetXNorm": 0.88, "targetYNorm": 0.14 }
              ],
              "phoneItems": null
            }
        """.trimIndent()
        val decodedIos = VirtualControlPresets.fromJson(iosV2Json)
        assertNotNull(decodedIos)
        assertEquals(12, decodedIos!!.items.size)
        assertNull(decodedIos.phoneItems)
        assertEquals(220.0, decodedIos.items[1].heightSize!!, 0.01)
        assertEquals(0.85, decodedIos.items[2].itemOpacity!!, 0.01)
        assertTrue(decodedIos.items[2].dragToAim)
        assertEquals(KeyTriggerMode.turbo, decodedIos.items[2].triggerMode)
        assertEquals(listOf(29, 46), decodedIos.items[5].comboScancodes)
        assertEquals(VirtualGamepadSide.left, decodedIos.items[9].gamepadSide)
        assertEquals(VirtualGamepadButton.A, decodedIos.items[10].gamepadButton)
        assertEquals(0.88, decodedIos.items[11].targetXNorm, 0.001)
        assertEquals(0.14, decodedIos.items[11].targetYNorm, 0.001)
    }

    @Test
    fun legacyV1IosAndV1AndroidJsonDecodeCleanly() {
        val legacyIosJson = """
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
                  "triggerMode": "按住"
                },
                {
                  "id": "550E8400-E29B-41D4-A716-446655440002",
                  "label": "连发E",
                  "kind": "单键",
                  "x": 0.80,
                  "y": 0.60,
                  "size": 58,
                  "scancode": 18,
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
                  "mouseButton": 2,
                  "triggerMode": "切换锁住"
                }
              ]
            }
        """.trimIndent()
        val iosDecoded = VirtualControlPresets.fromJson(legacyIosJson)!!
        assertEquals(2, iosDecoded.items.size)
        assertEquals(VirtualControlKind.wasdJoystick, iosDecoded.items[0].kind)
        assertEquals(VirtualControlKind.keyButton, iosDecoded.items[1].kind)
        assertEquals(KeyTriggerMode.turbo, iosDecoded.items[1].triggerMode)
        assertEquals(1, iosDecoded.phoneItems?.size)
        assertEquals(VirtualControlKind.mouseButton, iosDecoded.phoneItems?.first()?.kind)
        assertEquals(KeyTriggerMode.toggle, iosDecoded.phoneItems?.first()?.triggerMode)

        val reencoded = JSONObject(VirtualControlPresets.toJson(iosDecoded))
        assertEquals(2, reencoded.getInt("schemaVersion"))

        val legacyAndroidJson = """
            {
              "id": "fps",
              "name": "Android 旧版配置",
              "opacity": 0.72,
              "items": [
                { "id": "wasd", "type": "wasd_joystick", "label": "WASD", "x": 0.14, "y": 0.68, "size": 124, "vk": 0, "scan": 0, "ext": false, "mouse_btn": 1 },
                { "id": "copy", "type": "combo_keys", "label": "Ctrl+C", "x": 0.10, "y": 0.82, "size": 58, "vk": 0, "scan": 0, "ext": false, "mouse_btn": 1, "combo": [{"vk": 162, "scan": 29}, {"vk": 67, "scan": 46}] }
              ]
            }
        """.trimIndent()
        val andDecoded = VirtualControlPresets.fromJson(legacyAndroidJson)!!
        assertEquals("fps", andDecoded.id)
        assertEquals(2, andDecoded.items.size)
        assertEquals(VirtualControlKind.wasdJoystick, andDecoded.items[0].kind)
        assertEquals(VirtualControlKind.comboKeys, andDecoded.items[1].kind)
        assertEquals(listOf(29, 46), andDecoded.items[1].comboScancodes)
    }

    @Test
    fun builtInFivePresetsContainTabletAndPhoneLayouts() {
        val presets = VirtualControlPresets.builtIns
        assertEquals(
            listOf("FPS 射击", "MOBA 竞技", "动作 RPG", "原生 Xbox 手柄", "高效快捷键"),
            presets.map { it.name },
        )
        for (preset in presets) {
            assertTrue("Tablet items empty for ${preset.name}", preset.items.isNotEmpty())
            assertTrue("Phone items empty for ${preset.name}", preset.phoneItems?.isNotEmpty() == true)
        }
    }

    @Test
    fun scancodeTableRoundtripsLettersNumbersFKeysArrowsModifiers() {
        // Letters A-Z (VK 0x41..0x5A)
        for (vk in 0x41..0x5A) {
            val fromVk = ScancodeTable.fromVk(vk)
            assertNotNull("Missing mapping for VK 0x${vk.toString(16)}", fromVk)
            val roundtrip = ScancodeTable.toWinKey(fromVk!!.scan, fromVk.extended)
            assertEquals(vk, roundtrip.vk)
            assertEquals(fromVk.scan, roundtrip.scan)
            assertEquals(fromVk.extended, roundtrip.extended)
        }

        // Numbers 0-9 (VK 0x30..0x39)
        for (vk in 0x30..0x39) {
            val fromVk = ScancodeTable.fromVk(vk)!!
            val roundtrip = ScancodeTable.toWinKey(fromVk.scan, fromVk.extended)
            assertEquals(vk, roundtrip.vk)
        }

        // F1-F12 (VK 0x70..0x7B)
        for (vk in 0x70..0x7B) {
            val fromVk = ScancodeTable.fromVk(vk)!!
            val roundtrip = ScancodeTable.toWinKey(fromVk.scan, fromVk.extended)
            assertEquals(vk, roundtrip.vk)
        }

        // Arrows & Navigation (extended = true) vs Numpad (extended = false)
        val arrowsAndNav = listOf(
            0x26 to 0x48, // Up
            0x28 to 0x50, // Down
            0x25 to 0x4B, // Left
            0x27 to 0x4D, // Right
            0x2D to 0x52, // Ins
            0x2E to 0x53, // Del
            0x24 to 0x47, // Home
            0x23 to 0x4F, // End
            0x21 to 0x49, // PgUp
            0x22 to 0x51, // PgDn
        )
        for ((vk, scan) in arrowsAndNav) {
            val resolved = ScancodeTable.toWinKey(scan, extended = true)
            assertEquals(vk, resolved.vk)
            assertTrue(resolved.extended)
        }
        assertEquals(0x67, ScancodeTable.toWinKey(0x47, extended = false).vk) // Num7 vs Home

        // Modifiers + Esc/Tab/Space/Enter/Backspace
        val specials = listOf(0x1B, 0x09, 0x20, 0x0D, 0x08, 0xA0, 0xA1, 0xA2, 0xA4, 0x5B)
        for (vk in specials) {
            val m = ScancodeTable.fromVk(vk)!!
            assertEquals(vk, ScancodeTable.toWinKey(m.scan, m.extended).vk)
        }
    }

    @Test
    fun virtualGamepadAggregationAndNeutralReleaseWorkCorrectly() {
        // Screen Y negative (upward) maps to positive XInput Y (+32767)
        val (lx, ly) = VirtualGamepadAggregator.normalizeStick(dx = 0.0, dy = -50.0, maxRadius = 50.0)
        assertEquals(0, lx)
        assertEquals(32767, ly)

        // Inside deadzone stays (0, 0)
        val dead = VirtualGamepadAggregator.normalizeStick(dx = 3.0, dy = -3.0, maxRadius = 50.0)
        assertEquals(0 to 0, dead)

        val snap = VirtualGamepadAggregator.aggregate(
            sticks = listOf(
                Triple(VirtualGamepadSide.left, lx, ly),
                Triple(VirtualGamepadSide.right, -16384, -16384),
            ),
            pressedButtons = listOf(
                VirtualGamepadButton.A,
                VirtualGamepadButton.RB,
                VirtualGamepadButton.LT,
                VirtualGamepadButton.RT,
                VirtualGamepadButton.DPAD_UP,
                VirtualGamepadButton.START,
            ),
        )
        assertEquals(0x1000 or 0x0200 or 0x0001 or 0x0010, snap.buttons)
        assertEquals(255, snap.lt)
        assertEquals(255, snap.rt)
        assertEquals(0, snap.lx)
        assertEquals(32767, snap.ly)
        assertEquals(-16384, snap.rx)
        assertEquals(-16384, snap.ry)
        assertEquals(VirtualGamepadSnapshot.NEUTRAL, VirtualGamepadAggregator.aggregate(emptyList(), emptyList()))

        // Runtime controller aggregation & guaranteed neutral release even if canControl drops
        val packets = mutableListOf<ByteArray>()
        val controller = TouchAndPeripheralController(
            sendBinaryInput = { packets += it },
            onToggleKeyboard = {},
            onToggleControlCenter = {},
            onTransformChanged = { _, _, _ -> },
        ).apply { canControl = true }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = VirtualKeymapRuntimeController(controller, scope).apply {
                viewWidthPx = 1000f
                viewHeightPx = 500f
                density = 1f
                setItemsForTest(
                    listOf(
                        VirtualControlItem.gamepadStick(VirtualGamepadSide.left, x = 0.2, y = 0.5, size = 100.0).copy(id = "ls"),
                        VirtualControlItem.gamepadBtn(VirtualGamepadButton.A, x = 0.8, y = 0.7, size = 60.0).copy(id = "btn_a"),
                        VirtualControlItem.gamepadBtn(VirtualGamepadButton.RT, x = 0.8, y = 0.3, size = 60.0).copy(id = "btn_rt"),
                    ),
                )
            }

            assertTrue(runtime.onTouchDown(0, 200f, 250f))
            runtime.onTouchMove(0, 200f, 210f) // push LS up
            assertTrue(runtime.onTouchDown(1, 800f, 350f)) // press A
            assertTrue(runtime.onTouchDown(2, 800f, 150f)) // press RT

            val gpState = decodeBinaryInputBatch(packets.last()).filterIsInstance<BinaryInputItem.GamepadState>().single()
            assertEquals(GamepadBits.A, gpState.buttons)
            assertEquals(255, gpState.rt)
            assertTrue(gpState.ly > 20000)

            // Even if canControl flips to false (disconnect/background), neutral gamepad MUST still emit!
            controller.canControl = false
            runtime.releaseAllActiveTouches()
            val releasedGp = decodeBinaryInputBatch(packets.last()).filterIsInstance<BinaryInputItem.GamepadState>().single()
            assertEquals(0, releasedGp.buttons)
            assertEquals(0, releasedGp.lt)
            assertEquals(0, releasedGp.rt)
            assertEquals(0, releasedGp.lx)
            assertEquals(0, releasedGp.ly)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dragToAimAndScreenTapAndZeroStuckCleanupDispatchAccurately() {
        val packets = mutableListOf<ByteArray>()
        val reliable = mutableListOf<List<BinaryInputItem>>()
        val controller = TouchAndPeripheralController(
            sendBinaryInput = { packets += it },
            onToggleKeyboard = {},
            onToggleControlCenter = {},
            onTransformChanged = { _, _, _ -> },
            sendReliableInput = { reliable += it },
        ).apply {
            canControl = true
            gameMouseSensitivity = 1.0f
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val runtime = VirtualKeymapRuntimeController(controller, scope).apply {
                viewWidthPx = 1000f
                viewHeightPx = 500f
                density = 1f
                setItemsForTest(
                    listOf(
                        VirtualControlItem.mouse("开火", button = MouseBtn.LEFT, x = 0.85, y = 0.70, size = 70.0, dragToAim = true).copy(id = "fire"),
                        VirtualControlItem.screenTap("背包", x = 0.50, y = 0.80, targetX = 0.90, targetY = 0.20, size = 60.0).copy(id = "bag"),
                        VirtualControlItem.joystick(x = 0.15, y = 0.70, size = 100.0, outerSprint = true).copy(id = "wasd"),
                        VirtualControlItem.key("瞄准", scancode = 0x12, x = 0.35, y = 0.50, size = 56.0, mode = KeyTriggerMode.toggle).copy(id = "tgl"),
                    ),
                )
            }

            // 1. dragToAim mouse button: press -> drag -> emits MouseMoveRel -> release
            assertTrue(runtime.onTouchDown(1, 850f, 350f))
            assertTrue(decodeBinaryInputBatch(packets.last()).any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.LEFT && it.down })
            runtime.onTouchMove(1, 865f, 340f) // dx=+15, dy=-10 * 1.4 = (+21, -14)
            val rel = decodeBinaryInputBatch(packets.last()).filterIsInstance<BinaryInputItem.MouseMoveRel>().single()
            assertEquals(21, rel.dx)
            assertEquals(-14, rel.dy)
            runtime.onTouchUp(1)
            assertTrue(reliable.last().any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.LEFT && !it.down })

            // 2. screenTap: press emits MouseMoveAbs(0.90*65535, 0.20*65535) + LEFT true, release emits LEFT false
            packets.clear()
            reliable.clear()
            assertTrue(runtime.onTouchDown(2, 500f, 400f))
            val downBatch = decodeBinaryInputBatch(packets.last())
            val moveAbs = downBatch.filterIsInstance<BinaryInputItem.MouseMoveAbs>().single()
            assertEquals((0.90 * 65535.0).roundToInt(), moveAbs.xNorm)
            assertEquals((0.20 * 65535.0).roundToInt(), moveAbs.yNorm)
            assertTrue(downBatch.any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.LEFT && it.down })
            runtime.onTouchUp(2)
            assertTrue(reliable.last().any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.LEFT && !it.down })

            // 3. Multi-finger: WASD outer-sprint Shift + toggle key, then releaseAllActiveTouches releases EVERYTHING
            packets.clear()
            reliable.clear()
            assertTrue(runtime.onTouchDown(3, 150f, 350f))
            runtime.onTouchMove(3, 150f, 305f) // push up >= 88% of 42px -> W + LShift
            assertTrue(runtime.onTouchDown(4, 350f, 250f)) // latch toggle E
            runtime.onTouchUp(4) // lifting toggle finger keeps E latched
            assertTrue(runtime.isItemToggledOn("tgl"))

            runtime.releaseAllActiveTouches()
            val allReleasedKeys = reliable.flatten().filterIsInstance<BinaryInputItem.Key>().filter { !it.down }.map { it.scancode }.toSet()
            assertTrue("Expected W (0x11) released", 0x11 in allReleasedKeys)
            assertTrue("Expected LShift (0x2A) released", 0x2A in allReleasedKeys)
            assertTrue("Expected toggled E (0x12) released", 0x12 in allReleasedKeys)
            assertFalse(runtime.hasActiveTouches())

            // 4. Desktop target roundtrip with letterboxed viewport
            val rect = NormalizedDesktopRect(left = 0.25f, top = 0f, right = 0.75f, bottom = 1f)
            val (sx, sy) = VirtualKeymapRuntimeController.screenPointForDesktopTarget(0.5, 0.5, rect, 1000f, 500f)
            assertEquals(500f, sx, 0.5f)
            assertEquals(250f, sy, 0.5f)
            val (tx, ty) = VirtualKeymapRuntimeController.desktopTargetForScreenPoint(750f, 500f, rect, 1000f, 500f)
            assertEquals(1.0, tx, 0.001)
            assertEquals(1.0, ty, 0.001)

            // 5. MOBA skill wheel cancel zone releases skill key and emits RMB click
            packets.clear()
            reliable.clear()
            runtime.setItemsForTest(
                listOf(VirtualControlItem.skillWheel("Q", scancode = 0x10, x = 0.7, y = 0.7, size = 60.0).copy(id = "q")),
            )
            assertTrue(runtime.onTouchDown(5, 700f, 350f))
            runtime.onTouchMove(5, 900f, 350f) // dist=200 > 60*1.65=99 -> cancel zone
            runtime.onTouchUp(5)
            val cancelBatch = decodeBinaryInputBatch(packets.last())
            assertTrue(cancelBatch.any { it is BinaryInputItem.Key && it.scancode == 0x10 && !it.down })
            assertTrue(cancelBatch.any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.RIGHT && it.down })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun macroCancellationReleasesHeldStepImmediately() {
        val packets = mutableListOf<ByteArray>()
        val reliable = mutableListOf<List<BinaryInputItem>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downLatch = CountDownLatch(1)
            val trackingController = TouchAndPeripheralController(
                sendBinaryInput = { batch ->
                    packets += batch
                    if (decodeBinaryInputBatch(batch).any { it is BinaryInputItem.Key && it.scancode == 0x12 && it.down }) {
                        downLatch.countDown()
                    }
                },
                onToggleKeyboard = {},
                onToggleControlCenter = {},
                onTransformChanged = { _, _, _ -> },
                sendReliableInput = { reliable += it },
            ).apply { canControl = true }

            val runtime = VirtualKeymapRuntimeController(trackingController, scope).apply {
                viewWidthPx = 1000f
                viewHeightPx = 500f
                density = 1f
                setItemsForTest(
                    listOf(
                        VirtualControlItem.macro(
                            "长按宏",
                            steps = listOf(
                                MacroStep(label = "E", scancode = 0x12, extended = false, mouseButton = 0, holdMs = 500, delayAfterMs = 100),
                            ),
                            x = 0.5,
                            y = 0.5,
                            size = 60.0,
                        ).copy(id = "macro1"),
                    ),
                )
            }

            assertTrue(runtime.onTouchDown(0, 500f, 250f))
            assertTrue(downLatch.await(1, TimeUnit.SECONDS))
            // Immediately interrupt (e.g. editMode / disconnect / background) while step is held down
            runtime.releaseAllActiveTouches()
            assertTrue(reliable.flatten().any { it is BinaryInputItem.Key && it.scancode == 0x12 && !it.down })
            assertFalse(runtime.hasActiveTouches())
        } finally {
            scope.cancel()
        }
    }
}
