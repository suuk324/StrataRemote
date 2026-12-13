package com.strata.remote

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Schema v2 cross-platform (iOS <-> Android) virtual control widget kinds.
 */
enum class VirtualControlKind(val wire: String, val displayName: String) {
    wasdJoystick("wasdJoystick", "WASD 摇杆"),
    lookPad("lookPad", "3D 视角区"),
    keyButton("keyButton", "PC 单键"),
    mouseButton("mouseButton", "鼠标按键"),
    mobaSkillWheel("mobaSkillWheel", "MOBA 技能轮"),
    comboKeys("comboKeys", "组合热键"),
    macroSequence("macroSequence", "一键宏序列"),
    mouseWheel("mouseWheel", "滚轮键"),
    crosshair("crosshair", "屏幕准星"),
    gamepadStick("gamepadStick", "Xbox 摇杆"),
    gamepadButton("gamepadButton", "Xbox 按键"),
    screenTap("screenTap", "定点点击");

    companion object {
        fun fromWire(raw: String): VirtualControlKind? {
            val trimmed = raw.trim()
            entries.firstOrNull { it.wire == trimmed }?.let { return it }
            return when (trimmed) {
                // v1 iOS Chinese wire values
                "WASD 摇杆" -> wasdJoystick
                "3D 视角区" -> lookPad
                "单键" -> keyButton
                "鼠标键" -> mouseButton
                "MOBA 技能轮盘" -> mobaSkillWheel
                "组合键" -> comboKeys
                "一键宏序列" -> macroSequence
                "滚轮键" -> mouseWheel
                "屏幕准星" -> crosshair
                // v1 Android snake_case wire values
                "wasd_joystick" -> wasdJoystick
                "look_pad" -> lookPad
                "key_button" -> keyButton
                "mouse_button" -> mouseButton
                "moba_wheel" -> mobaSkillWheel
                "combo_keys" -> comboKeys
                "macro_sequence" -> macroSequence
                "mouse_wheel" -> mouseWheel
                "crosshair" -> crosshair
                "gamepad_stick" -> gamepadStick
                "gamepad_button" -> gamepadButton
                "screen_tap" -> screenTap
                else -> null
            }
        }
    }
}

enum class VirtualControlShape(val wire: String, val displayName: String) {
    circle("circle", "圆"),
    capsule("capsule", "胶囊"),
    roundedRect("roundedRect", "方");

    companion object {
        fun fromWire(raw: String?): VirtualControlShape =
            entries.firstOrNull { it.wire == raw?.trim() } ?: circle
    }
}

enum class VirtualGamepadSide(
    val wire: String,
    val displayName: String,
    val shortLabel: String,
) {
    left("left", "左摇杆 LS", "LS"),
    right("right", "右摇杆 RS", "RS");

    companion object {
        fun fromWire(raw: String?): VirtualGamepadSide =
            if (raw?.trim()?.lowercase() == "right") right else left
    }
}

enum class VirtualGamepadButton(
    val wire: String,
    val xinputBitmask: Int,
    val shortLabel: String,
    val displayName: String,
) {
    A("A", GamepadBits.A, "A", "A"),
    B("B", GamepadBits.B, "B", "B"),
    X("X", GamepadBits.X, "X", "X"),
    Y("Y", GamepadBits.Y, "Y", "Y"),
    LB("LB", GamepadBits.LB, "LB", "LB"),
    RB("RB", GamepadBits.RB, "RB", "RB"),
    LT("LT", 0, "LT", "LT"),
    RT("RT", 0, "RT", "RT"),
    DPAD_UP("DPAD_UP", GamepadBits.DPAD_UP, "↑", "十字键 ↑"),
    DPAD_DOWN("DPAD_DOWN", GamepadBits.DPAD_DOWN, "↓", "十字键 ↓"),
    DPAD_LEFT("DPAD_LEFT", GamepadBits.DPAD_LEFT, "←", "十字键 ←"),
    DPAD_RIGHT("DPAD_RIGHT", GamepadBits.DPAD_RIGHT, "→", "十字键 →"),
    START("START", GamepadBits.START, "MENU", "Menu (START)"),
    BACK("BACK", GamepadBits.BACK, "VIEW", "View (BACK)"),
    L3("L3", GamepadBits.L_THUMB, "L3", "L3"),
    R3("R3", GamepadBits.R_THUMB, "R3", "R3");

    companion object {
        fun fromWire(raw: String?): VirtualGamepadButton? {
            val upper = raw?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.wire == upper }
        }
    }
}

enum class KeyTriggerMode(val wire: String, val displayName: String) {
    hold("hold", "按住"),
    toggle("toggle", "切换锁住"),
    turbo("turbo", "连发(Hz)");

    companion object {
        fun fromWire(raw: String?): KeyTriggerMode = when (raw?.trim()) {
            "hold", "按住" -> hold
            "toggle", "切换锁住", "切换" -> toggle
            "turbo", "连发(Hz)", "连发" -> turbo
            else -> hold
        }
    }
}

data class MacroStep(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val scancode: Int,
    val extended: Boolean = false,
    val mouseButton: Int = 0, // 0 = keyboard, 1..5 = mouse button
    val holdMs: Int = 45,
    val delayAfterMs: Int = 60,
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("scancode", scancode)
        put("extended", extended)
        put("mouseButton", mouseButton)
        put("holdMs", holdMs)
        put("delayAfterMs", delayAfterMs)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): MacroStep {
            val rawId = obj.optNonNullString("id")?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString()
            return MacroStep(
                id = rawId,
                label = obj.optNonNullString("label").orEmpty(),
                scancode = obj.optInt("scancode", 0).coerceIn(0, 65535),
                extended = obj.optBoolean("extended", false),
                mouseButton = obj.optInt("mouseButton", 0).coerceIn(0, 5),
                holdMs = obj.optInt("holdMs", 45).coerceIn(10, 5000),
                delayAfterMs = obj.optInt("delayAfterMs", 60).coerceIn(0, 10000),
            )
        }
    }
}

data class VirtualControlItem(
    val id: String = UUID.randomUUID().toString(),
    val kind: VirtualControlKind,
    val label: String,
    val x: Double,
    val y: Double,
    val size: Double = 58.0,
    val heightSize: Double? = null,
    val shape: VirtualControlShape = VirtualControlShape.circle,
    val itemOpacity: Double? = null,
    val scancode: Int = 0,
    val extended: Boolean = false,
    val mouseButton: Int = 0,
    val triggerMode: KeyTriggerMode = KeyTriggerMode.hold,
    val turboHz: Double = 10.0,
    val dragToAim: Boolean = false,
    val outerSprintShift: Boolean = true,
    val floatingOrigin: Boolean = false,
    val comboScancodes: List<Int> = emptyList(),
    val macroSteps: List<MacroStep> = emptyList(),
    val wheelDelta: Int = 0,
    val gamepadSide: VirtualGamepadSide? = null,
    val gamepadButton: VirtualGamepadButton? = null,
    val targetXNorm: Double = 0.5,
    val targetYNorm: Double = 0.5,
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind.wire)
        put("label", label)
        put("x", x)
        put("y", y)
        put("size", size)
        put("heightSize", heightSize ?: JSONObject.NULL)
        put("shape", shape.wire)
        put("itemOpacity", itemOpacity ?: JSONObject.NULL)
        put("scancode", scancode)
        put("extended", extended)
        put("mouseButton", mouseButton)
        put("triggerMode", triggerMode.wire)
        put("turboHz", turboHz)
        put("dragToAim", dragToAim)
        put("outerSprintShift", outerSprintShift)
        put("floatingOrigin", floatingOrigin)
        put("comboScancodes", JSONArray(comboScancodes))
        put(
            "macroSteps",
            JSONArray().apply {
                macroSteps.forEach { put(it.toJsonObject()) }
            },
        )
        put("wheelDelta", wheelDelta)
        put("gamepadSide", gamepadSide?.wire ?: JSONObject.NULL)
        put("gamepadButton", gamepadButton?.wire ?: JSONObject.NULL)
        put("targetXNorm", targetXNorm)
        put("targetYNorm", targetYNorm)
    }

    companion object {
        fun key(
            label: String,
            scancode: Int,
            extended: Boolean = false,
            x: Double,
            y: Double,
            size: Double = 58.0,
            shape: VirtualControlShape = VirtualControlShape.circle,
            mode: KeyTriggerMode = KeyTriggerMode.hold,
            turboHz: Double = 10.0,
            dragToAim: Boolean = false,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.keyButton,
            x = x,
            y = y,
            size = size,
            shape = shape,
            scancode = scancode,
            extended = extended,
            triggerMode = mode,
            turboHz = turboHz,
            dragToAim = dragToAim,
        )

        fun mouse(
            label: String,
            button: Int,
            x: Double,
            y: Double,
            size: Double = 64.0,
            shape: VirtualControlShape = VirtualControlShape.circle,
            mode: KeyTriggerMode = KeyTriggerMode.hold,
            dragToAim: Boolean = false,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.mouseButton,
            x = x,
            y = y,
            size = size,
            shape = shape,
            mouseButton = button,
            triggerMode = mode,
            dragToAim = dragToAim,
        )

        fun joystick(
            x: Double = 0.14,
            y: Double = 0.72,
            size: Double = 148.0,
            outerSprint: Boolean = true,
            floating: Boolean = false,
        ) = VirtualControlItem(
            label = "WASD",
            kind = VirtualControlKind.wasdJoystick,
            x = x,
            y = y,
            size = size,
            outerSprintShift = outerSprint,
            floatingOrigin = floating,
        )

        fun lookPad(
            x: Double = 0.66,
            y: Double = 0.44,
            width: Double = 280.0,
            height: Double = 210.0,
        ) = VirtualControlItem(
            label = "视角滑动区",
            kind = VirtualControlKind.lookPad,
            x = x,
            y = y,
            size = width,
            heightSize = height,
            shape = VirtualControlShape.roundedRect,
        )

        fun skillWheel(
            label: String,
            scancode: Int,
            x: Double,
            y: Double,
            size: Double = 62.0,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.mobaSkillWheel,
            x = x,
            y = y,
            size = size,
            scancode = scancode,
        )

        fun combo(
            label: String,
            scancodes: List<Int>,
            x: Double,
            y: Double,
            size: Double = 60.0,
            shape: VirtualControlShape = VirtualControlShape.capsule,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.comboKeys,
            x = x,
            y = y,
            size = size,
            shape = shape,
            comboScancodes = scancodes,
        )

        fun macro(
            label: String,
            steps: List<MacroStep>,
            x: Double,
            y: Double,
            size: Double = 60.0,
            shape: VirtualControlShape = VirtualControlShape.roundedRect,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.macroSequence,
            x = x,
            y = y,
            size = size,
            shape = shape,
            macroSteps = steps,
        )

        fun wheel(
            label: String,
            delta: Int,
            x: Double,
            y: Double,
            size: Double = 50.0,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.mouseWheel,
            x = x,
            y = y,
            size = size,
            shape = VirtualControlShape.roundedRect,
            wheelDelta = delta,
        )

        fun crosshair() = VirtualControlItem(
            label = "+",
            kind = VirtualControlKind.crosshair,
            x = 0.5,
            y = 0.5,
            size = 26.0,
        )

        fun gamepadStick(
            side: VirtualGamepadSide,
            x: Double,
            y: Double,
            size: Double = 132.0,
        ) = VirtualControlItem(
            label = side.shortLabel,
            kind = VirtualControlKind.gamepadStick,
            x = x,
            y = y,
            size = size,
            gamepadSide = side,
        )

        fun gamepadBtn(
            button: VirtualGamepadButton,
            label: String? = null,
            x: Double,
            y: Double,
            size: Double = 54.0,
            shape: VirtualControlShape = VirtualControlShape.circle,
            mode: KeyTriggerMode = KeyTriggerMode.hold,
        ) = VirtualControlItem(
            label = label ?: button.shortLabel,
            kind = VirtualControlKind.gamepadButton,
            x = x,
            y = y,
            size = size,
            shape = shape,
            triggerMode = mode,
            gamepadButton = button,
        )

        fun screenTap(
            label: String = "定点点击",
            x: Double = 0.5,
            y: Double = 0.72,
            targetX: Double = 0.5,
            targetY: Double = 0.5,
            size: Double = 60.0,
            shape: VirtualControlShape = VirtualControlShape.capsule,
        ) = VirtualControlItem(
            label = label,
            kind = VirtualControlKind.screenTap,
            x = x,
            y = y,
            size = size,
            shape = shape,
            targetXNorm = targetX,
            targetYNorm = targetY,
        )

        fun fromJsonObject(obj: JSONObject): VirtualControlItem {
            val id = obj.optNonNullString("id")?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString()
            val rawKind = obj.optNonNullString("kind")
                ?: obj.optNonNullString("type")
                ?: "keyButton"
            val kind = VirtualControlKind.fromWire(rawKind) ?: VirtualControlKind.keyButton

            val label = obj.optNonNullString("label").orEmpty()
            val x = obj.optFiniteDouble("x", 0.5).coerceIn(0.02, 0.98)
            val y = obj.optFiniteDouble("y", 0.5).coerceIn(0.02, 0.98)
            val size = obj.optFiniteDouble("size", 58.0).coerceIn(20.0, 480.0)
            val heightSize = obj.optNullableDouble("heightSize")?.coerceIn(20.0, 480.0)
            val shape = VirtualControlShape.fromWire(obj.optNonNullString("shape"))
            val itemOpacity = obj.optNullableDouble("itemOpacity")?.coerceIn(0.15, 1.0)

            var scancode = when {
                obj.has("scancode") && !obj.isNull("scancode") -> obj.optInt("scancode", 0)
                obj.has("scan") && !obj.isNull("scan") -> obj.optInt("scan", 0)
                else -> 0
            }.coerceIn(0, 65535)
            val legacyVk = obj.optInt("vk", 0)
            var extended = when {
                obj.has("extended") && !obj.isNull("extended") -> obj.optBoolean("extended", false)
                obj.has("ext") && !obj.isNull("ext") -> obj.optBoolean("ext", false)
                else -> false
            }
            if (scancode == 0 && legacyVk > 0) {
                ScancodeTable.fromVk(legacyVk)?.let { mapped ->
                    scancode = mapped.scan
                    extended = mapped.extended
                }
            }

            val mouseButton = when {
                obj.has("mouseButton") && !obj.isNull("mouseButton") -> obj.optInt("mouseButton", 0)
                obj.has("mouse_btn") && !obj.isNull("mouse_btn") -> obj.optInt("mouse_btn", 0)
                else -> 0
            }.coerceIn(0, 5)

            val triggerMode = KeyTriggerMode.fromWire(obj.optNonNullString("triggerMode"))
            val turboHz = obj.optFiniteDouble("turboHz", 10.0).coerceIn(1.0, 60.0)
            val dragToAim = obj.optBoolean("dragToAim", false)
            val outerSprintShift = obj.optBoolean("outerSprintShift", true)
            val floatingOrigin = obj.optBoolean("floatingOrigin", false)

            val comboScancodes = mutableListOf<Int>()
            val v2Combo = obj.optJSONArray("comboScancodes")
            if (v2Combo != null) {
                for (i in 0 until v2Combo.length()) {
                    val sc = v2Combo.optInt(i, 0)
                    if (sc > 0) comboScancodes.add(sc.coerceIn(0, 65535))
                }
            } else {
                val legacyCombo = obj.optJSONArray("combo")
                if (legacyCombo != null) {
                    for (i in 0 until legacyCombo.length()) {
                        val entry = legacyCombo.optJSONObject(i) ?: continue
                        val scan = entry.optInt("scan", 0)
                        val vk = entry.optInt("vk", 0)
                        val resolved = if (scan > 0) scan else (ScancodeTable.fromVk(vk)?.scan ?: 0)
                        if (resolved > 0) comboScancodes.add(resolved.coerceIn(0, 65535))
                    }
                }
            }

            val macroSteps = mutableListOf<MacroStep>()
            obj.optJSONArray("macroSteps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val stepObj = arr.optJSONObject(i) ?: continue
                    macroSteps.add(MacroStep.fromJsonObject(stepObj))
                }
            }

            val wheelDelta = obj.optInt("wheelDelta", 0).coerceIn(-32768, 32767)
            val gamepadSide = obj.optNonNullString("gamepadSide")?.let { VirtualGamepadSide.fromWire(it) }
            val gamepadButton = VirtualGamepadButton.fromWire(obj.optNonNullString("gamepadButton"))
            val targetXNorm = obj.optFiniteDouble("targetXNorm", 0.5).coerceIn(0.0, 1.0)
            val targetYNorm = obj.optFiniteDouble("targetYNorm", 0.5).coerceIn(0.0, 1.0)

            return VirtualControlItem(
                id = id,
                kind = kind,
                label = label,
                x = x,
                y = y,
                size = size,
                heightSize = heightSize,
                shape = shape,
                itemOpacity = itemOpacity,
                scancode = scancode,
                extended = extended,
                mouseButton = mouseButton,
                triggerMode = triggerMode,
                turboHz = turboHz,
                dragToAim = dragToAim,
                outerSprintShift = outerSprintShift,
                floatingOrigin = floatingOrigin,
                comboScancodes = comboScancodes,
                macroSteps = macroSteps,
                wheelDelta = wheelDelta,
                gamepadSide = gamepadSide,
                gamepadButton = gamepadButton,
                targetXNorm = targetXNorm,
                targetYNorm = targetYNorm,
            )
        }
    }
}

data class VirtualControlProfile(
    val schemaVersion: Int = 2,
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val category: String = "游戏",
    val opacity: Double = 0.72,
    val items: List<VirtualControlItem> = emptyList(),
    val phoneItems: List<VirtualControlItem>? = null,
) {
    fun activeItems(isCompactPhone: Boolean): List<VirtualControlItem> {
        if (isCompactPhone && phoneItems != null) return phoneItems
        return items
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("schemaVersion", 2)
        put("id", id)
        put("name", name)
        put("category", category)
        put("opacity", opacity)
        put(
            "items",
            JSONArray().apply {
                items.forEach { put(it.toJsonObject()) }
            },
        )
        if (phoneItems != null) {
            put(
                "phoneItems",
                JSONArray().apply {
                    phoneItems.forEach { put(it.toJsonObject()) }
                },
            )
        } else {
            put("phoneItems", JSONObject.NULL)
        }
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): VirtualControlProfile {
            val schemaVersion = if (obj.has("schemaVersion") && !obj.isNull("schemaVersion")) {
                obj.optInt("schemaVersion", 1)
            } else {
                1
            }
            val id = obj.optNonNullString("id")?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString()
            val name = obj.optNonNullString("name")?.takeIf { it.isNotEmpty() } ?: "自定义方案"
            val category = obj.optNonNullString("category")?.takeIf { it.isNotEmpty() } ?: "游戏"
            val opacity = obj.optFiniteDouble("opacity", 0.72).coerceIn(0.2, 1.0)

            val items = decodeItemsArray(obj.optJSONArray("items"))
            val phoneArr = when {
                obj.has("phoneItems") && !obj.isNull("phoneItems") -> obj.optJSONArray("phoneItems")
                obj.has("iphoneLandscapeItems") && !obj.isNull("iphoneLandscapeItems") -> obj.optJSONArray("iphoneLandscapeItems")
                else -> null
            }
            val phoneItems = phoneArr?.let { decodeItemsArray(it) }

            return VirtualControlProfile(
                schemaVersion = schemaVersion,
                id = id,
                name = name,
                category = category,
                opacity = opacity,
                items = items,
                phoneItems = phoneItems,
            )
        }

        private fun decodeItemsArray(arr: JSONArray?): List<VirtualControlItem> {
            if (arr == null) return emptyList()
            val list = ArrayList<VirtualControlItem>(arr.length())
            for (i in 0 until arr.length()) {
                val itemObj = arr.optJSONObject(i) ?: continue
                list.add(VirtualControlItem.fromJsonObject(itemObj))
            }
            return list
        }
    }
}

/**
 * Bidirectional IBM Set-1 hardware scancode (+ extended bit) <-> Windows virtual-key mapping.
 */
object ScancodeTable {
    private val tableEntries: List<WinKeyMapping> = listOf(
        // Esc & F1-F12
        WinKeyMapping(0x1B, 0x01, false),
        WinKeyMapping(0x70, 0x3B, false),
        WinKeyMapping(0x71, 0x3C, false),
        WinKeyMapping(0x72, 0x3D, false),
        WinKeyMapping(0x73, 0x3E, false),
        WinKeyMapping(0x74, 0x3F, false),
        WinKeyMapping(0x75, 0x40, false),
        WinKeyMapping(0x76, 0x41, false),
        WinKeyMapping(0x77, 0x42, false),
        WinKeyMapping(0x78, 0x43, false),
        WinKeyMapping(0x79, 0x44, false),
        WinKeyMapping(0x7A, 0x57, false),
        WinKeyMapping(0x7B, 0x58, false),
        // Number row
        WinKeyMapping(0xC0, 0x29, false), // `
        WinKeyMapping(0x31, 0x02, false), // 1
        WinKeyMapping(0x32, 0x03, false), // 2
        WinKeyMapping(0x33, 0x04, false), // 3
        WinKeyMapping(0x34, 0x05, false), // 4
        WinKeyMapping(0x35, 0x06, false), // 5
        WinKeyMapping(0x36, 0x07, false), // 6
        WinKeyMapping(0x37, 0x08, false), // 7
        WinKeyMapping(0x38, 0x09, false), // 8
        WinKeyMapping(0x39, 0x0A, false), // 9
        WinKeyMapping(0x30, 0x0B, false), // 0
        WinKeyMapping(0xBD, 0x0C, false), // -
        WinKeyMapping(0xBB, 0x0D, false), // =
        WinKeyMapping(0x08, 0x0E, false), // Backspace
        // QWERTY row
        WinKeyMapping(0x09, 0x0F, false), // Tab
        WinKeyMapping(0x51, 0x10, false), // Q
        WinKeyMapping(0x57, 0x11, false), // W
        WinKeyMapping(0x45, 0x12, false), // E
        WinKeyMapping(0x52, 0x13, false), // R
        WinKeyMapping(0x54, 0x14, false), // T
        WinKeyMapping(0x59, 0x15, false), // Y
        WinKeyMapping(0x55, 0x16, false), // U
        WinKeyMapping(0x49, 0x17, false), // I
        WinKeyMapping(0x4F, 0x18, false), // O
        WinKeyMapping(0x50, 0x19, false), // P
        WinKeyMapping(0xDB, 0x1A, false), // [
        WinKeyMapping(0xDD, 0x1B, false), // ]
        WinKeyMapping(0xDC, 0x2B, false), // \
        // ASDF row
        WinKeyMapping(0x14, 0x3A, false), // CapsLock
        WinKeyMapping(0x41, 0x1E, false), // A
        WinKeyMapping(0x53, 0x1F, false), // S
        WinKeyMapping(0x44, 0x20, false), // D
        WinKeyMapping(0x46, 0x21, false), // F
        WinKeyMapping(0x47, 0x22, false), // G
        WinKeyMapping(0x48, 0x23, false), // H
        WinKeyMapping(0x4A, 0x24, false), // J
        WinKeyMapping(0x4B, 0x25, false), // K
        WinKeyMapping(0x4C, 0x26, false), // L
        WinKeyMapping(0xBA, 0x27, false), // ;
        WinKeyMapping(0xDE, 0x28, false), // '
        WinKeyMapping(0x0D, 0x1C, false), // Enter
        // ZXCV row
        WinKeyMapping(0xA0, 0x2A, false), // LShift
        WinKeyMapping(0x5A, 0x2C, false), // Z
        WinKeyMapping(0x58, 0x2D, false), // X
        WinKeyMapping(0x43, 0x2E, false), // C
        WinKeyMapping(0x56, 0x2F, false), // V
        WinKeyMapping(0x42, 0x30, false), // B
        WinKeyMapping(0x4E, 0x31, false), // N
        WinKeyMapping(0x4D, 0x32, false), // M
        WinKeyMapping(0xBC, 0x33, false), // ,
        WinKeyMapping(0xBE, 0x34, false), // .
        WinKeyMapping(0xBF, 0x35, false), // /
        WinKeyMapping(0xA1, 0x36, false), // RShift
        // Bottom modifiers & Space
        WinKeyMapping(0xA2, 0x1D, false), // LCtrl
        WinKeyMapping(0x5B, 0x5B, true), // LWin
        WinKeyMapping(0x5C, 0x5C, true), // RWin
        WinKeyMapping(0xA4, 0x38, false), // LAlt
        WinKeyMapping(0x20, 0x39, false), // Space
        WinKeyMapping(0xA5, 0x38, true), // RAlt
        WinKeyMapping(0xA3, 0x1D, true), // RCtrl
        // Navigation & Arrows (extended)
        WinKeyMapping(0x26, 0x48, true), // Up
        WinKeyMapping(0x28, 0x50, true), // Down
        WinKeyMapping(0x25, 0x4B, true), // Left
        WinKeyMapping(0x27, 0x4D, true), // Right
        WinKeyMapping(0x2D, 0x52, true), // Insert
        WinKeyMapping(0x2E, 0x53, true), // Delete
        WinKeyMapping(0x24, 0x47, true), // Home
        WinKeyMapping(0x23, 0x4F, true), // End
        WinKeyMapping(0x21, 0x49, true), // PgUp
        WinKeyMapping(0x22, 0x51, true), // PgDn
        WinKeyMapping(0x2C, 0x37, true), // PrtSc
        WinKeyMapping(0x5D, 0x5D, true), // Menu / Apps
        WinKeyMapping(0x91, 0x46, false), // ScrollLock
        WinKeyMapping(0x13, 0x45, false), // Pause
        // Numpad
        WinKeyMapping(0x67, 0x47, false), // Num7
        WinKeyMapping(0x68, 0x48, false), // Num8
        WinKeyMapping(0x69, 0x49, false), // Num9
        WinKeyMapping(0x64, 0x4B, false), // Num4
        WinKeyMapping(0x65, 0x4C, false), // Num5
        WinKeyMapping(0x66, 0x4D, false), // Num6
        WinKeyMapping(0x61, 0x4F, false), // Num1
        WinKeyMapping(0x62, 0x50, false), // Num2
        WinKeyMapping(0x63, 0x51, false), // Num3
        WinKeyMapping(0x60, 0x52, false), // Num0
        WinKeyMapping(0x6E, 0x53, false), // Num.
        WinKeyMapping(0x6B, 0x4E, false), // Num+
        WinKeyMapping(0x6D, 0x4A, false), // Num-
        WinKeyMapping(0x6A, 0x37, false), // Num*
        WinKeyMapping(0x6F, 0x35, true), // Num/
        WinKeyMapping(0x0D, 0x1C, true), // NumEnter
    )

    private val byScanAndExt: Map<Pair<Int, Boolean>, WinKeyMapping> =
        tableEntries.associateBy { it.scan to it.extended }

    private val byScanFirst: Map<Int, WinKeyMapping> = buildMap {
        // Prefer standard (non-numpad) keys when extended isn't specified
        for (entry in tableEntries) {
            putIfAbsent(entry.scan, entry)
        }
    }

    private val byVk: Map<Int, WinKeyMapping> = buildMap {
        for (entry in tableEntries) {
            putIfAbsent(entry.vk, entry)
        }
        // Generic Windows modifier VKs for legacy v1 JSON compatibility
        putIfAbsent(0x10, WinKeyMapping(0xA0, 0x2A, false)) // VK_SHIFT
        putIfAbsent(0x11, WinKeyMapping(0xA2, 0x1D, false)) // VK_CONTROL
        putIfAbsent(0x12, WinKeyMapping(0xA4, 0x38, false)) // VK_MENU
    }

    fun toWinKey(scancode: Int, extended: Boolean = false): WinKeyMapping {
        byScanAndExt[scancode to extended]?.let { return it }
        byScanFirst[scancode]?.let { return it }
        return WinKeyMapping(vk = 0, scan = scancode, extended = extended)
    }

    fun fromVk(vk: Int): WinKeyMapping? = byVk[vk]
}

data class PcKeySpecEntry(
    val label: String,
    val scancode: Int,
    val extended: Boolean = false,
    val widthWeight: Float = 1.0f,
    val id: String = "${label}_${scancode}_${extended}",
)

object PcKeyCatalog {
    val functionRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Esc", 0x01, widthWeight = 1.15f),
        PcKeySpecEntry("F1", 0x3B),
        PcKeySpecEntry("F2", 0x3C),
        PcKeySpecEntry("F3", 0x3D),
        PcKeySpecEntry("F4", 0x3E),
        PcKeySpecEntry("F5", 0x3F),
        PcKeySpecEntry("F6", 0x40),
        PcKeySpecEntry("F7", 0x41),
        PcKeySpecEntry("F8", 0x42),
        PcKeySpecEntry("F9", 0x43),
        PcKeySpecEntry("F10", 0x44),
        PcKeySpecEntry("F11", 0x57),
        PcKeySpecEntry("F12", 0x58),
    )

    val numberRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("`", 0x29),
        PcKeySpecEntry("1", 0x02),
        PcKeySpecEntry("2", 0x03),
        PcKeySpecEntry("3", 0x04),
        PcKeySpecEntry("4", 0x05),
        PcKeySpecEntry("5", 0x06),
        PcKeySpecEntry("6", 0x07),
        PcKeySpecEntry("7", 0x08),
        PcKeySpecEntry("8", 0x09),
        PcKeySpecEntry("9", 0x0A),
        PcKeySpecEntry("0", 0x0B),
        PcKeySpecEntry("-", 0x0C),
        PcKeySpecEntry("=", 0x0D),
        PcKeySpecEntry("⌫", 0x0E, widthWeight = 1.65f),
    )

    val qwertyRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Tab", 0x0F, widthWeight = 1.35f),
        PcKeySpecEntry("Q", 0x10),
        PcKeySpecEntry("W", 0x11),
        PcKeySpecEntry("E", 0x12),
        PcKeySpecEntry("R", 0x13),
        PcKeySpecEntry("T", 0x14),
        PcKeySpecEntry("Y", 0x15),
        PcKeySpecEntry("U", 0x16),
        PcKeySpecEntry("I", 0x17),
        PcKeySpecEntry("O", 0x18),
        PcKeySpecEntry("P", 0x19),
        PcKeySpecEntry("[", 0x1A),
        PcKeySpecEntry("]", 0x1B),
        PcKeySpecEntry("\\", 0x2B, widthWeight = 1.2f),
    )

    val asdfRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Caps", 0x3A, widthWeight = 1.5f),
        PcKeySpecEntry("A", 0x1E),
        PcKeySpecEntry("S", 0x1F),
        PcKeySpecEntry("D", 0x20),
        PcKeySpecEntry("F", 0x21),
        PcKeySpecEntry("G", 0x22),
        PcKeySpecEntry("H", 0x23),
        PcKeySpecEntry("J", 0x24),
        PcKeySpecEntry("K", 0x25),
        PcKeySpecEntry("L", 0x26),
        PcKeySpecEntry(";", 0x27),
        PcKeySpecEntry("'", 0x28),
        PcKeySpecEntry("Enter", 0x1C, widthWeight = 1.85f),
    )

    val zxcvRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Shift", 0x2A, widthWeight = 1.9f),
        PcKeySpecEntry("Z", 0x2C),
        PcKeySpecEntry("X", 0x2D),
        PcKeySpecEntry("C", 0x2E),
        PcKeySpecEntry("V", 0x2F),
        PcKeySpecEntry("B", 0x30),
        PcKeySpecEntry("N", 0x31),
        PcKeySpecEntry("M", 0x32),
        PcKeySpecEntry(",", 0x33),
        PcKeySpecEntry(".", 0x34),
        PcKeySpecEntry("/", 0x35),
        PcKeySpecEntry("RShift", 0x36, widthWeight = 1.6f),
    )

    val bottomModifierRow: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Ctrl", 0x1D, widthWeight = 1.3f),
        PcKeySpecEntry("Win", 0x5B, extended = true, widthWeight = 1.2f),
        PcKeySpecEntry("Alt", 0x38, widthWeight = 1.2f),
        PcKeySpecEntry("Space", 0x39, widthWeight = 4.5f),
        PcKeySpecEntry("RAlt", 0x38, extended = true, widthWeight = 1.2f),
        PcKeySpecEntry("RCtrl", 0x1D, extended = true, widthWeight = 1.3f),
    )

    val navigationAndArrows: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("↑", 0x48, extended = true),
        PcKeySpecEntry("↓", 0x50, extended = true),
        PcKeySpecEntry("←", 0x4B, extended = true),
        PcKeySpecEntry("→", 0x4D, extended = true),
        PcKeySpecEntry("Ins", 0x52, extended = true),
        PcKeySpecEntry("Del", 0x53, extended = true),
        PcKeySpecEntry("Home", 0x47, extended = true),
        PcKeySpecEntry("End", 0x4F, extended = true),
        PcKeySpecEntry("PgUp", 0x49, extended = true),
        PcKeySpecEntry("PgDn", 0x51, extended = true),
        PcKeySpecEntry("PrtSc", 0x37, extended = true),
        PcKeySpecEntry("Menu", 0x5D, extended = true),
    )

    val numpadKeys: List<PcKeySpecEntry> = listOf(
        PcKeySpecEntry("Num7", 0x47),
        PcKeySpecEntry("Num8", 0x48),
        PcKeySpecEntry("Num9", 0x49),
        PcKeySpecEntry("Num4", 0x4B),
        PcKeySpecEntry("Num5", 0x4C),
        PcKeySpecEntry("Num6", 0x4D),
        PcKeySpecEntry("Num1", 0x4F),
        PcKeySpecEntry("Num2", 0x50),
        PcKeySpecEntry("Num3", 0x51),
        PcKeySpecEntry("Num0", 0x52),
        PcKeySpecEntry("Num.", 0x53),
        PcKeySpecEntry("Num+", 0x4E),
        PcKeySpecEntry("Num-", 0x4A),
        PcKeySpecEntry("Num*", 0x37),
        PcKeySpecEntry("Num/", 0x35, extended = true),
        PcKeySpecEntry("Num↵", 0x1C, extended = true),
    )

    val allKeyboardEntries: List<PcKeySpecEntry> =
        functionRow + numberRow + qwertyRow + asdfRow + zxcvRow + bottomModifierRow + navigationAndArrows + numpadKeys

    fun defaultExtended(scancode: Int): Boolean = when (scancode) {
        0x5B, 0x5C, 0x5D, 0x48, 0x50, 0x4B, 0x4D, 0x47, 0x4F, 0x49, 0x51, 0x52, 0x53 -> true
        else -> false
    }

    fun displayLabel(scancode: Int, extended: Boolean = false): String {
        allKeyboardEntries.firstOrNull { it.scancode == scancode && it.extended == extended }?.let {
            return it.label
        }
        allKeyboardEntries.firstOrNull { it.scancode == scancode }?.let {
            return it.label
        }
        return String.format("0x%02X", scancode)
    }
}

data class VirtualGamepadSnapshot(
    val buttons: Int = 0,
    val lt: Int = 0,
    val rt: Int = 0,
    val lx: Int = 0,
    val ly: Int = 0,
    val rx: Int = 0,
    val ry: Int = 0,
) {
    companion object {
        val NEUTRAL = VirtualGamepadSnapshot()
    }
}

object VirtualGamepadAggregator {
    fun normalizeStick(
        dx: Double,
        dy: Double,
        maxRadius: Double,
        deadZone: Double = 0.14,
    ): Pair<Int, Int> {
        val safeR = maxOf(maxRadius, 1.0)
        val nx = dx / safeR
        val ny = -dy / safeR // Screen Y down -> XInput Y up
        val mag = hypot(nx, ny)
        if (mag <= deadZone) return 0 to 0
        val clampedMag = min(1.0, mag)
        val scale = (clampedMag - deadZone) / ((1.0 - deadZone) * mag)
        return (
            (nx * scale * 32767.0).roundToInt().coerceIn(-32767, 32767) to
                (ny * scale * 32767.0).roundToInt().coerceIn(-32767, 32767)
            )
    }

    fun aggregate(
        sticks: List<Triple<VirtualGamepadSide, Int, Int>>,
        pressedButtons: List<VirtualGamepadButton>,
    ): VirtualGamepadSnapshot {
        var buttons = 0
        var lt = 0
        var rt = 0
        var lx = 0
        var ly = 0
        var rx = 0
        var ry = 0

        for ((side, x, y) in sticks) {
            when (side) {
                VirtualGamepadSide.left -> {
                    if (abs(x) >= abs(lx)) lx = x
                    if (abs(y) >= abs(ly)) ly = y
                }
                VirtualGamepadSide.right -> {
                    if (abs(x) >= abs(rx)) rx = x
                    if (abs(y) >= abs(ry)) ry = y
                }
            }
        }
        for (btn in pressedButtons) {
            when (btn) {
                VirtualGamepadButton.LT -> lt = 255
                VirtualGamepadButton.RT -> rt = 255
                else -> buttons = buttons or btn.xinputBitmask
            }
        }
        return VirtualGamepadSnapshot(buttons, lt, rt, lx, ly, rx, ry)
    }
}

object VirtualControlPresets {
    // 1. FPS 射击
    val fpsShooter = VirtualControlProfile(
        id = "fps-default",
        name = "FPS 射击",
        category = "FPS",
        opacity = 0.72,
        items = listOf(
            VirtualControlItem.joystick(x = 0.14, y = 0.72, size = 152.0, outerSprint = true),
            VirtualControlItem.lookPad(x = 0.65, y = 0.44, width = 300.0, height = 240.0),
            VirtualControlItem.crosshair(),
            VirtualControlItem.mouse("开火", button = 1, x = 0.13, y = 0.42, size = 68.0, dragToAim = true),
            VirtualControlItem.mouse("开火R", button = 1, x = 0.82, y = 0.76, size = 74.0, dragToAim = true),
            VirtualControlItem.mouse("开镜", button = 2, x = 0.90, y = 0.56, size = 62.0, mode = KeyTriggerMode.toggle),
            VirtualControlItem.key("R换弹", scancode = 0x13, x = 0.73, y = 0.82, size = 54.0),
            VirtualControlItem.key("C蹲", scancode = 0x2E, x = 0.88, y = 0.84, size = 54.0),
            VirtualControlItem.key("跳", scancode = 0x39, x = 0.92, y = 0.70, size = 58.0),
            VirtualControlItem.key("Q探头", scancode = 0x10, x = 0.24, y = 0.42, size = 48.0),
            VirtualControlItem.key("E探头", scancode = 0x12, x = 0.31, y = 0.42, size = 48.0),
            VirtualControlItem.key("F互动", scancode = 0x21, x = 0.70, y = 0.61, size = 50.0),
            VirtualControlItem.key("Tab", scancode = 0x0F, x = 0.17, y = 0.12, size = 52.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.key("Esc", scancode = 0x01, x = 0.08, y = 0.12, size = 48.0, shape = VirtualControlShape.capsule),
        ),
        phoneItems = listOf(
            VirtualControlItem.joystick(x = 0.15, y = 0.69, size = 126.0, outerSprint = true),
            VirtualControlItem.lookPad(x = 0.67, y = 0.44, width = 240.0, height = 185.0),
            VirtualControlItem.crosshair(),
            VirtualControlItem.mouse("开火", button = 1, x = 0.13, y = 0.34, size = 58.0, dragToAim = true),
            VirtualControlItem.mouse("开火R", button = 1, x = 0.84, y = 0.71, size = 64.0, dragToAim = true),
            VirtualControlItem.mouse("开镜", button = 2, x = 0.90, y = 0.46, size = 54.0, mode = KeyTriggerMode.toggle),
            VirtualControlItem.key("R", scancode = 0x13, x = 0.73, y = 0.80, size = 46.0),
            VirtualControlItem.key("蹲", scancode = 0x2E, x = 0.84, y = 0.87, size = 46.0),
            VirtualControlItem.key("跳", scancode = 0x39, x = 0.92, y = 0.62, size = 50.0),
            VirtualControlItem.key("Q", scancode = 0x10, x = 0.25, y = 0.32, size = 42.0),
            VirtualControlItem.key("E", scancode = 0x12, x = 0.32, y = 0.32, size = 42.0),
            VirtualControlItem.key("F", scancode = 0x21, x = 0.72, y = 0.60, size = 44.0),
            VirtualControlItem.key("Esc", scancode = 0x01, x = 0.10, y = 0.13, size = 44.0, shape = VirtualControlShape.capsule),
        ),
    )

    // 2. MOBA 竞技
    val mobaArena = VirtualControlProfile(
        id = "moba-default",
        name = "MOBA 竞技",
        category = "MOBA",
        opacity = 0.74,
        items = listOf(
            VirtualControlItem.mouse("右键走位", button = 2, x = 0.14, y = 0.73, size = 78.0),
            VirtualControlItem.key("A走A", scancode = 0x1E, x = 0.64, y = 0.84, size = 56.0),
            VirtualControlItem.skillWheel("Q", scancode = 0x10, x = 0.71, y = 0.79, size = 62.0),
            VirtualControlItem.skillWheel("W", scancode = 0x11, x = 0.78, y = 0.69, size = 62.0),
            VirtualControlItem.skillWheel("E", scancode = 0x12, x = 0.86, y = 0.59, size = 62.0),
            VirtualControlItem.skillWheel("R大招", scancode = 0x13, x = 0.91, y = 0.47, size = 66.0),
            VirtualControlItem.key("D", scancode = 0x20, x = 0.81, y = 0.86, size = 50.0),
            VirtualControlItem.key("F闪现", scancode = 0x21, x = 0.89, y = 0.84, size = 54.0),
            VirtualControlItem.key("B回城", scancode = 0x30, x = 0.08, y = 0.86, size = 52.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.key("Space", scancode = 0x39, x = 0.25, y = 0.84, size = 56.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.key("Tab", scancode = 0x0F, x = 0.10, y = 0.14, size = 48.0, shape = VirtualControlShape.capsule),
        ),
        phoneItems = listOf(
            VirtualControlItem.mouse("走位", button = 2, x = 0.14, y = 0.70, size = 68.0),
            VirtualControlItem.key("A", scancode = 0x1E, x = 0.62, y = 0.83, size = 48.0),
            VirtualControlItem.skillWheel("Q", scancode = 0x10, x = 0.70, y = 0.77, size = 54.0),
            VirtualControlItem.skillWheel("W", scancode = 0x11, x = 0.77, y = 0.63, size = 54.0),
            VirtualControlItem.skillWheel("E", scancode = 0x12, x = 0.85, y = 0.49, size = 54.0),
            VirtualControlItem.skillWheel("R", scancode = 0x13, x = 0.90, y = 0.35, size = 58.0),
            VirtualControlItem.key("D", scancode = 0x20, x = 0.80, y = 0.85, size = 44.0),
            VirtualControlItem.key("F", scancode = 0x21, x = 0.89, y = 0.82, size = 48.0),
            VirtualControlItem.key("B", scancode = 0x30, x = 0.09, y = 0.86, size = 46.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.key("视角", scancode = 0x39, x = 0.25, y = 0.84, size = 48.0, shape = VirtualControlShape.capsule),
        ),
    )

    // 3. 动作 RPG
    val actionRpg = VirtualControlProfile(
        id = "arpg-default",
        name = "动作 RPG",
        category = "ARPG",
        opacity = 0.72,
        items = listOf(
            VirtualControlItem.joystick(x = 0.14, y = 0.72, size = 150.0, outerSprint = true),
            VirtualControlItem.lookPad(x = 0.64, y = 0.42, width = 280.0, height = 210.0),
            VirtualControlItem.mouse("普攻", button = 1, x = 0.81, y = 0.76, size = 70.0, dragToAim = true),
            VirtualControlItem.mouse("重击", button = 2, x = 0.91, y = 0.62, size = 60.0),
            VirtualControlItem.key("闪避", scancode = 0x39, x = 0.88, y = 0.83, size = 62.0),
            VirtualControlItem.key("冲刺", scancode = 0x2A, x = 0.71, y = 0.83, size = 54.0),
            VirtualControlItem.key("E技能", scancode = 0x12, x = 0.77, y = 0.59, size = 56.0),
            VirtualControlItem.key("Q大招", scancode = 0x10, x = 0.88, y = 0.48, size = 58.0),
            VirtualControlItem.key("F交互", scancode = 0x21, x = 0.66, y = 0.66, size = 50.0),
            VirtualControlItem.macro(
                "轻重连招",
                steps = listOf(
                    MacroStep(label = "轻击", scancode = 0, extended = false, mouseButton = 1, holdMs = 40, delayAfterMs = 120),
                    MacroStep(label = "重击", scancode = 0, extended = false, mouseButton = 2, holdMs = 50, delayAfterMs = 60),
                ),
                x = 0.68,
                y = 0.76,
                size = 54.0,
            ),
            VirtualControlItem.key("1", scancode = 0x02, x = 0.94, y = 0.22, size = 44.0),
            VirtualControlItem.key("2", scancode = 0x03, x = 0.94, y = 0.30, size = 44.0),
            VirtualControlItem.key("Esc", scancode = 0x01, x = 0.08, y = 0.12, size = 46.0, shape = VirtualControlShape.capsule),
        ),
        phoneItems = listOf(
            VirtualControlItem.joystick(x = 0.15, y = 0.69, size = 124.0, outerSprint = true),
            VirtualControlItem.lookPad(x = 0.66, y = 0.42, width = 220.0, height = 175.0),
            VirtualControlItem.mouse("普攻", button = 1, x = 0.81, y = 0.73, size = 60.0, dragToAim = true),
            VirtualControlItem.mouse("重击", button = 2, x = 0.91, y = 0.56, size = 52.0),
            VirtualControlItem.key("闪避", scancode = 0x39, x = 0.89, y = 0.82, size = 54.0),
            VirtualControlItem.key("冲刺", scancode = 0x2A, x = 0.71, y = 0.83, size = 46.0),
            VirtualControlItem.key("E", scancode = 0x12, x = 0.76, y = 0.54, size = 48.0),
            VirtualControlItem.key("Q", scancode = 0x10, x = 0.86, y = 0.41, size = 50.0),
            VirtualControlItem.key("F", scancode = 0x21, x = 0.66, y = 0.64, size = 44.0),
            VirtualControlItem.key("Esc", scancode = 0x01, x = 0.10, y = 0.13, size = 44.0, shape = VirtualControlShape.capsule),
        ),
    )

    // 4. 原生 Xbox 手柄
    val xboxGamepad = VirtualControlProfile(
        id = "xbox-gamepad-default",
        name = "原生 Xbox 手柄",
        category = "手柄",
        opacity = 0.72,
        items = listOf(
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.LT, x = 0.10, y = 0.18, size = 68.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.LB, x = 0.10, y = 0.31, size = 68.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.RT, x = 0.90, y = 0.18, size = 68.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.RB, x = 0.90, y = 0.31, size = 68.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadStick(side = VirtualGamepadSide.left, x = 0.15, y = 0.57, size = 132.0),
            VirtualControlItem.gamepadStick(side = VirtualGamepadSide.right, x = 0.70, y = 0.74, size = 122.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_UP, x = 0.25, y = 0.71, size = 46.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_DOWN, x = 0.25, y = 0.87, size = 46.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_LEFT, x = 0.19, y = 0.79, size = 46.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_RIGHT, x = 0.31, y = 0.79, size = 46.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.Y, x = 0.86, y = 0.48, size = 52.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.X, x = 0.79, y = 0.59, size = 52.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.B, x = 0.93, y = 0.59, size = 52.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.A, x = 0.86, y = 0.70, size = 54.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.BACK, x = 0.43, y = 0.86, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.START, x = 0.57, y = 0.86, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.L3, x = 0.35, y = 0.57, size = 44.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.R3, x = 0.86, y = 0.85, size = 44.0),
        ),
        phoneItems = listOf(
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.LT, x = 0.12, y = 0.16, size = 58.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.LB, x = 0.12, y = 0.30, size = 58.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.RT, x = 0.88, y = 0.16, size = 58.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.RB, x = 0.88, y = 0.30, size = 58.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadStick(side = VirtualGamepadSide.left, x = 0.15, y = 0.58, size = 110.0),
            VirtualControlItem.gamepadStick(side = VirtualGamepadSide.right, x = 0.69, y = 0.74, size = 102.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_UP, x = 0.27, y = 0.70, size = 40.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_DOWN, x = 0.27, y = 0.88, size = 40.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_LEFT, x = 0.21, y = 0.79, size = 40.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.DPAD_RIGHT, x = 0.33, y = 0.79, size = 40.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.Y, x = 0.85, y = 0.47, size = 46.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.X, x = 0.78, y = 0.59, size = 46.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.B, x = 0.92, y = 0.59, size = 46.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.A, x = 0.85, y = 0.71, size = 48.0),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.BACK, x = 0.43, y = 0.88, size = 48.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.gamepadBtn(VirtualGamepadButton.START, x = 0.57, y = 0.88, size = 48.0, shape = VirtualControlShape.capsule),
        ),
    )

    // 5. 高效快捷键
    val quickShortcuts = VirtualControlProfile(
        id = "shortcuts-default",
        name = "高效快捷键",
        category = "办公",
        opacity = 0.76,
        items = listOf(
            VirtualControlItem.combo("复制", scancodes = listOf(0x1D, 0x2E), x = 0.08, y = 0.30, size = 62.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("粘贴", scancodes = listOf(0x1D, 0x2F), x = 0.08, y = 0.42, size = 62.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("撤销", scancodes = listOf(0x1D, 0x2C), x = 0.08, y = 0.54, size = 62.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("保存", scancodes = listOf(0x1D, 0x1F), x = 0.08, y = 0.66, size = 62.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("切窗", scancodes = listOf(0x38, 0x0F), x = 0.92, y = 0.30, size = 62.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.wheel("滚轮↑", delta = 120, x = 0.92, y = 0.45, size = 54.0),
            VirtualControlItem.wheel("滚轮↓", delta = -120, x = 0.92, y = 0.58, size = 54.0),
            VirtualControlItem.key("Enter", scancode = 0x1C, x = 0.92, y = 0.73, size = 60.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.key("Space", scancode = 0x39, x = 0.50, y = 0.88, size = 96.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.key("Esc", scancode = 0x01, x = 0.08, y = 0.14, size = 52.0, shape = VirtualControlShape.capsule),
        ),
        phoneItems = listOf(
            VirtualControlItem.combo("复制", scancodes = listOf(0x1D, 0x2E), x = 0.10, y = 0.28, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("粘贴", scancodes = listOf(0x1D, 0x2F), x = 0.10, y = 0.43, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("撤销", scancodes = listOf(0x1D, 0x2C), x = 0.10, y = 0.58, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("保存", scancodes = listOf(0x1D, 0x1F), x = 0.10, y = 0.73, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.combo("切窗", scancodes = listOf(0x38, 0x0F), x = 0.90, y = 0.28, size = 54.0, shape = VirtualControlShape.capsule),
            VirtualControlItem.wheel("滚轮↑", delta = 120, x = 0.90, y = 0.44, size = 48.0),
            VirtualControlItem.wheel("滚轮↓", delta = -120, x = 0.90, y = 0.59, size = 48.0),
            VirtualControlItem.key("Enter", scancode = 0x1C, x = 0.90, y = 0.75, size = 54.0, shape = VirtualControlShape.roundedRect),
            VirtualControlItem.key("Space", scancode = 0x39, x = 0.50, y = 0.88, size = 84.0, shape = VirtualControlShape.capsule),
        ),
    )

    val builtIns: List<VirtualControlProfile> = listOf(
        fpsShooter,
        mobaArena,
        actionRpg,
        xboxGamepad,
        quickShortcuts,
    )

    fun toJson(profile: VirtualControlProfile, pretty: Boolean = false): String {
        val obj = profile.toJsonObject()
        return if (pretty) obj.toString(2) else obj.toString()
    }

    fun fromJson(raw: String): VirtualControlProfile? {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
        if (!obj.has("items") && !obj.has("name")) return null
        return VirtualControlProfile.fromJsonObject(obj)
    }

    fun toJsonArray(profiles: List<VirtualControlProfile>): String =
        JSONArray().apply {
            profiles.forEach { put(it.toJsonObject()) }
        }.toString()

    fun fromJsonArray(raw: String): List<VirtualControlProfile>? {
        val arr = runCatching { JSONArray(raw.trim()) }.getOrNull() ?: return null
        val list = ArrayList<VirtualControlProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            list.add(VirtualControlProfile.fromJsonObject(obj))
        }
        return list.takeIf { it.isNotEmpty() }
    }
}

class VirtualProfileStore(
    private val prefsStore: SecurePrefsStore,
) {
    constructor(context: Context) : this(SecurePrefsStore(context))

    private val _profiles = MutableStateFlow<List<VirtualControlProfile>>(emptyList())
    val profilesFlow: StateFlow<List<VirtualControlProfile>> = _profiles.asStateFlow()

    private val _selectedIndex = MutableStateFlow(0)
    val selectedIndexFlow: StateFlow<Int> = _selectedIndex.asStateFlow()

    init {
        val savedJson = prefsStore.loadVirtualProfilesV2Json()
        val loaded = savedJson?.let { raw ->
            VirtualControlPresets.fromJsonArray(raw)
                ?: VirtualControlPresets.fromJson(raw)?.let { single ->
                    val builtIns = VirtualControlPresets.builtIns
                    if (builtIns.any { it.name == single.name }) builtIns else listOf(single) + builtIns
                }
        }
        val initialProfiles = if (!loaded.isNullOrEmpty()) {
            val existingNames = loaded.map { it.name }.toSet()
            loaded + VirtualControlPresets.builtIns.filter { it.name !in existingNames }
        } else {
            VirtualControlPresets.builtIns
        }
        _profiles.value = initialProfiles
        _selectedIndex.value = prefsStore.loadVirtualProfileSelectedIndex()
            .coerceIn(0, (initialProfiles.size - 1).coerceAtLeast(0))
    }

    val profiles: List<VirtualControlProfile>
        get() = _profiles.value

    val selectedIndex: Int
        get() = _selectedIndex.value.coerceIn(0, (_profiles.value.size - 1).coerceAtLeast(0))

    val currentProfile: VirtualControlProfile
        get() {
            val list = _profiles.value
            if (list.isEmpty()) return VirtualControlPresets.fpsShooter
            return list[selectedIndex]
        }

    val currentProfileIsBuiltIn: Boolean
        get() = VirtualControlPresets.builtIns.any { it.name == currentProfile.name }

    fun selectProfile(index: Int) {
        val list = _profiles.value
        if (list.isEmpty()) return
        val clamped = index.coerceIn(0, list.lastIndex)
        _selectedIndex.value = clamped
        prefsStore.saveVirtualProfileSelectedIndex(clamped)
    }

    fun updateCurrentProfile(updater: (VirtualControlProfile) -> VirtualControlProfile) {
        val list = _profiles.value.toMutableList()
        val idx = selectedIndex
        if (idx !in list.indices) return
        list[idx] = updater(list[idx]).copy(schemaVersion = 2)
        _profiles.value = list
        save()
    }

    fun updateItems(
        forPhoneLandscape: Boolean,
        updater: (List<VirtualControlItem>) -> List<VirtualControlItem>,
    ) {
        updateCurrentProfile { p ->
            if (forPhoneLandscape && p.phoneItems != null) {
                p.copy(phoneItems = updater(p.phoneItems))
            } else {
                p.copy(items = updater(p.items))
            }
        }
    }

    fun createProfile(copyCurrent: Boolean) {
        val cur = currentProfile
        val name = nextName(if (copyCurrent) "${cur.name} 副本" else "新建方案")
        val next = if (copyCurrent) {
            cur.copy(
                schemaVersion = 2,
                id = UUID.randomUUID().toString(),
                name = name,
            )
        } else {
            VirtualControlProfile(
                schemaVersion = 2,
                id = UUID.randomUUID().toString(),
                name = name,
                opacity = 0.72,
                items = emptyList(),
                phoneItems = emptyList(),
            )
        }
        val updated = _profiles.value + next
        _profiles.value = updated
        val nextIdx = updated.lastIndex
        _selectedIndex.value = nextIdx
        save()
    }

    fun renameCurrentProfile(newName: String): Boolean {
        val trimmed = newName.trim()
        val idx = selectedIndex
        if (currentProfileIsBuiltIn || trimmed.isEmpty() || trimmed.length > 64) return false
        val conflict = _profiles.value.withIndex().any { (i, p) -> i != idx && p.name == trimmed }
        if (conflict) return false
        updateCurrentProfile { it.copy(name = trimmed) }
        return true
    }

    fun deleteCurrentProfile() {
        if (currentProfileIsBuiltIn) return
        val list = _profiles.value.toMutableList()
        val idx = selectedIndex
        if (idx !in list.indices) return
        list.removeAt(idx)
        val nextList = if (list.isEmpty()) VirtualControlPresets.builtIns else list
        val nextIdx = idx.coerceAtMost(nextList.lastIndex)
        _profiles.value = nextList
        _selectedIndex.value = nextIdx
        save()
    }

    fun duplicateItem(id: String, forPhoneLandscape: Boolean): String? {
        var newId: String? = null
        updateItems(forPhoneLandscape) { items ->
            val source = items.firstOrNull { it.id == id } ?: return@updateItems items
            val copiedId = UUID.randomUUID().toString()
            newId = copiedId
            val copy = source.copy(
                id = copiedId,
                x = min(0.95, source.x + 0.05),
                y = min(0.92, source.y + 0.05),
                targetXNorm = if (source.kind == VirtualControlKind.screenTap) min(0.95, source.targetXNorm + 0.04) else source.targetXNorm,
                targetYNorm = if (source.kind == VirtualControlKind.screenTap) min(0.92, source.targetYNorm + 0.04) else source.targetYNorm,
            )
            items + copy
        }
        return newId
    }

    fun exportCurrentProfileJSON(): String =
        VirtualControlPresets.toJson(currentProfile, pretty = true)

    fun importProfileJSON(json: String): Boolean {
        val decoded = VirtualControlPresets.fromJson(json) ?: return false
        val uniqueName = nextName(decoded.name.ifBlank { "导入方案" })
        val normalized = decoded.copy(
            schemaVersion = 2,
            id = UUID.randomUUID().toString(),
            name = uniqueName,
        )
        val updated = listOf(normalized) + _profiles.value
        _profiles.value = updated
        _selectedIndex.value = 0
        save()
        return true
    }

    fun resetToBuiltInDefaults() {
        val builtIns = VirtualControlPresets.builtIns
        val builtInNames = builtIns.map { it.name }.toSet()
        val custom = _profiles.value.filter { it.name !in builtInNames }
        _profiles.value = builtIns + custom
        _selectedIndex.value = 0
        save()
    }

    fun save() {
        prefsStore.saveVirtualProfilesV2Json(VirtualControlPresets.toJsonArray(_profiles.value))
        prefsStore.saveVirtualProfileSelectedIndex(selectedIndex)
    }

    private fun nextName(base: String): String {
        val reserved = _profiles.value.map { it.name }.toSet()
        val title = base.take(56)
        if (title !in reserved) return title
        var suffix = 2
        while ("$title $suffix" in reserved) suffix++
        return "$title $suffix"
    }
}

private fun JSONObject.optNonNullString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key, "")
}

private fun JSONObject.optFiniteDouble(key: String, fallback: Double): Double {
    if (!has(key) || isNull(key)) return fallback
    val v = optDouble(key, fallback)
    return if (v.isFinite()) v else fallback
}

private fun JSONObject.optNullableDouble(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val v = optDouble(key, Double.NaN)
    return if (v.isFinite()) v else null
}
